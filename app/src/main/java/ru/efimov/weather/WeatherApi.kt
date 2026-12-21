package ru.efimov.weather

import android.content.Context
import android.util.Log
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.RequestFinishedInfo
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.json.JSONObject
import okhttp3.ConnectionSpec
import okhttp3.CipherSuite
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.TlsVersion
import java.util.concurrent.TimeUnit
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>) {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)
}

object WeatherApi {
    private const val TAG = "WeatherApi"
    private const val REQUEST_TIMEOUT_MS = 30_000L
    private const val READ_BUFFER_SIZE = 16 * 1024

    @Volatile
    private var cronetEngine: CronetEngine? = null

    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WeatherCronet").apply { isDaemon = true }
    }

    internal fun cronetEngine(context: Context): CronetEngine = engine(context)

    internal fun cronetEngineOrNull(): CronetEngine? = cronetEngine

    private fun engine(context: Context): CronetEngine {
        cronetEngine?.let { return it }
        return synchronized(this) {
            cronetEngine ?: CronetEngine.Builder(context.applicationContext)
                .enableHttp2(true)
                .enableQuic(false)
                .enableBrotli(true)
                .build()
                .also { engine ->
                    engine.addRequestFinishedListener(object : RequestFinishedInfo.Listener(callbackExecutor) {
                        override fun onRequestFinished(info: RequestFinishedInfo) {
                            if (!info.url.contains("/forecast")) return
                            val m = info.metrics
                            WeatherDiagnostics.add("СЕТЕВОЙ ОТЧЁТ Cronet: запрос завершён; повторное использование соединения=" + m.socketReused)
                            fun elapsed(label: String, start: java.util.Date?, end: java.util.Date?) {
                                if (start != null && end != null) WeatherDiagnostics.add(label + ": " + (end.time - start.time) + " мс")
                                else if (start != null) WeatherDiagnostics.add(label + ": начат, завершение не зафиксировано")
                            }
                            elapsed("DNS — поиск адреса сервера", m.dnsStart, m.dnsEnd)
                            elapsed("TCP — установка соединения", m.connectStart, m.connectEnd)
                            elapsed("TLS — рукопожатие и проверка сертификата", m.sslStart, m.sslEnd)
                            elapsed("Отправка HTTP-запроса", m.sendingStart, m.sendingEnd)
                            elapsed("Ожидание первого ответа сервера", m.requestStart, m.responseStart)
                            elapsed("Получение ответа", m.responseStart, m.requestEnd)
                            WeatherDiagnostics.add("Байты HTTP-обмена по данным Cronet: отправлено=" + m.sentByteCount + ", получено=" + m.receivedByteCount)
                        }
                    })
                    cronetEngine = engine
                }
        }
    }

    /**
     * Отдельный диагностический запрос через OkHttp с TLS 1.2.
     * Не используется основным загрузчиком прогноза: Cronet остаётся без изменений.
     * Вызывать только с фонового потока.
     */
    fun diagnosticOkHttpTls12(lat: Double, lon: Double) {
        val url = "https://api.bnz-gkh.ru/forecast?lat=$lat&lon=$lon"
        val startedAt = System.nanoTime()
        WeatherDiagnostics.add("OKHTTP TLS 1.2: начало отдельного диагностического GET-запроса.")
        WeatherDiagnostics.add("OKHTTP TLS 1.2: ограничена только версия TLS; набор шифров оставлен стандартным для OkHttp.")

        val connectionSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_2)
            .cipherSuites(CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256)
            .build()
        val client = OkHttpClient.Builder()
            .connectionSpecs(listOf(connectionSpec))
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/91.0 Mobile Safari/537.36")
                        .build()
                )
            }
            .build()
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/json")
            .header("Cache-Control", "no-cache")
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val responseBytes = response.body?.bytes()?.size ?: 0
                val elapsed = (System.nanoTime() - startedAt) / 1_000_000
                WeatherDiagnostics.add(
                    "OKHTTP TLS 1.2: получен HTTP ${response.code}; протокол=${response.protocol}; " +
                        "TLS=${response.handshake?.tlsVersion ?: "не определён"}; " +
                        "шифр=${response.handshake?.cipherSuite ?: "не определён"}; " +
                        "тело=${responseBytes} байт; время=${elapsed} мс."
                )
                if (!response.isSuccessful) {
                    WeatherDiagnostics.add("OKHTTP TLS 1.2: сервер вернул неуспешный HTTP-код ${response.code}.")
                } else {
                    WeatherDiagnostics.add("OKHTTP TLS 1.2: диагностический запрос завершился успешно.")
                }
            }
        } catch (e: Exception) {
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000
            WeatherDiagnostics.add(
                "ОШИБКА OKHTTP TLS 1.2 за ${elapsed} мс: ${e.javaClass.name}: ${e.message ?: "без сообщения"}"
            )
            var cause = e.cause
            var depth = 1
            while (cause != null && depth <= 8) {
                WeatherDiagnostics.add(
                    "Причина OKHTTP #${depth}: ${cause.javaClass.name}: ${cause.message ?: "без сообщения"}"
                )
                cause = cause.cause
                depth++
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    suspend fun fetch(context: Context, lat: Double, lon: Double): WeatherForecast {
        val url = "https://api.bnz-gkh.ru/forecast?lat=$lat&lon=$lon"
        val startedAt = System.nanoTime()
        Log.i(TAG, "Starting OkHttp TLS 1.2 request: $url")
        WeatherDiagnostics.add("Начат запрос прогноза. Адрес: " + url)
        WeatherDiagnostics.add("Сетевой стек прогноза: OkHttp; разрешён только TLS 1.2; TLS 1.3 отключён для основного запроса; стандартные наборы шифров; проверка сертификата включена.")

        val body = withTimeout(REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val connectionSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                    .tlsVersions(TlsVersion.TLS_1_2)
                    .cipherSuites(CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256)
                    .build()
                val client = OkHttpClient.Builder()
                    .connectionSpecs(listOf(connectionSpec))
                    .protocols(listOf(Protocol.HTTP_1_1))
                    .connectTimeout(60, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .writeTimeout(60, TimeUnit.SECONDS)
                    .callTimeout(60, TimeUnit.SECONDS)
                    .addInterceptor { chain ->
                        chain.proceed(
                            chain.request().newBuilder()
                                .header("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/91.0 Mobile Safari/537.36")
                                .build()
                        )
                    }
                    .build()
                val request = Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .build()
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                WeatherDiagnostics.add("Запрос передан OkHttp. Начинается DNS, TCP и TLS 1.2.")
                call.enqueue(object : okhttp3.Callback {
                    override fun onFailure(call: okhttp3.Call, e: IOException) {
                        Log.e(TAG, "OkHttp TLS 1.2 request failed", e)
                        WeatherDiagnostics.add("ОШИБКА СЕТИ OkHttp TLS 1.2: " + e.javaClass.simpleName + ": " + (e.message ?: "причина не указана"))
                        var cause = e.cause
                        var depth = 1
                        while (cause != null && depth <= 8) {
                            WeatherDiagnostics.add("Причина OkHttp #$depth: " + cause.javaClass.name + ": " + (cause.message ?: "без сообщения"))
                            cause = cause.cause
                            depth++
                        }
                        if (continuation.isActive) continuation.resumeWithException(e)
                        client.connectionPool.evictAll()
                        client.dispatcher.executorService.shutdown()
                    }

                    override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                        try {
                            response.use {
                                val handshake = it.handshake
                                WeatherDiagnostics.add(
                                    "OkHttp TLS: HTTP ${it.code}; протокол=${it.protocol}; " +
                                        "версия TLS=${handshake?.tlsVersion ?: "не определена"}; " +
                                        "шифр=${handshake?.cipherSuite ?: "не определён"}."
                                )
                                val responseText = it.body?.string().orEmpty()
                                if (!it.isSuccessful) throw IOException("HTTP ${it.code}: $responseText")
                                if (continuation.isActive) continuation.resume(responseText)
                            }
                        } catch (e: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                        } finally {
                            client.connectionPool.evictAll()
                            client.dispatcher.executorService.shutdown()
                        }
                    }
                })
            }
        }

        Log.i(TAG, "OkHttp TLS 1.2 forecast received: ${body.length} chars after ${elapsedMs(startedAt)} ms")
        WeatherDiagnostics.add("Тело ответа получено через OkHttp TLS 1.2: " + body.length + " символов за " + elapsedMs(startedAt) + " мс. Начинается разбор JSON.")
        val root = try { JSONObject(body) } catch (e: Exception) {
            WeatherDiagnostics.add("ОШИБКА JSON: " + e.javaClass.simpleName + ": " + e.message)
            throw e
        }
        val source = root.getJSONObject("fields")
        val fields = fieldNames.mapNotNull { name ->
            val array = source.optJSONArray(name) ?: return@mapNotNull null
            name to (0 until array.length()).mapNotNull inner@{ i ->
                val item = array.optJSONObject(i) ?: return@inner null
                if (item.isNull("value")) return@inner null
                WeatherPoint(
                    item.optString("valid_time"),
                    item.optDouble("value"),
                    item.optString("units"),
                    item.optString("type_name").takeIf { it.isNotBlank() && it != "null" }
                )
            }
        }.toMap()
        Log.i(TAG, "Forecast parsed successfully; fields=${fields.size}")
        WeatherDiagnostics.add("JSON успешно разобран. Получено погодных параметров: " + fields.size + ". Прогноз готов.")
        return WeatherForecast(root.optString("generated_at"), root.optString("forecast_cycle"), fields)
    }

    private fun elapsedMs(startedAt: Long): Long =
        (System.nanoTime() - startedAt) / 1_000_000
}

fun formatForecastTime(value: String): String = try {
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
} catch (_: Exception) { "--:--" }

fun formatForecastDate(value: String): String = try {
    Instant.parse(value).atZone(ZoneId.systemDefault()).toLocalDate()
        .format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale("ru")))
} catch (_: Exception) { value }
