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
import okhttp3.OkHttpClient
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

        val tls12Spec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_2)
            .build()
        val client = OkHttpClient.Builder()
            .connectionSpecs(listOf(tls12Spec))
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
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
                    "OKHTTP TLS 1.2: получен HTTP \${response.code}; протокол=\${response.protocol}; " +
                        "TLS=\${response.handshake?.tlsVersion ?: "не определён"}; " +
                        "шифр=\${response.handshake?.cipherSuite ?: "не определён"}; " +
                        "тело=\${responseBytes} байт; время=\${elapsed} мс."
                )
                if (!response.isSuccessful) {
                    WeatherDiagnostics.add("OKHTTP TLS 1.2: сервер вернул неуспешный HTTP-код \${response.code}.")
                } else {
                    WeatherDiagnostics.add("OKHTTP TLS 1.2: диагностический запрос завершился успешно.")
                }
            }
        } catch (e: Exception) {
            val elapsed = (System.nanoTime() - startedAt) / 1_000_000
            WeatherDiagnostics.add(
                "ОШИБКА OKHTTP TLS 1.2 за \${elapsed} мс: \${e.javaClass.name}: \${e.message ?: "без сообщения"}"
            )
            var cause = e.cause
            var depth = 1
            while (cause != null && depth <= 8) {
                WeatherDiagnostics.add(
                    "Причина OKHTTP #\${depth}: \${cause.javaClass.name}: \${cause.message ?: "без сообщения"}"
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
        Log.i(TAG, "Starting bundled Chromium Cronet request: $url")
        WeatherDiagnostics.add("Начат запрос прогноза. Адрес: " + url)
        WeatherDiagnostics.add("Создаётся GET-запрос; заголовки: Accept=application/json, Cache-Control=no-cache")
        WeatherDiagnostics.add("Сетевой стек: Cronet (Chromium/BoringSSL); QUIC выключен, HTTP/2 включён; штатная проверка TLS-сертификата.")

        val body = withTimeout(REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val responseBytes = ByteArrayOutputStream()
                var statusCode = -1

                val callback = object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        request: UrlRequest?,
                        info: UrlResponseInfo?,
                        newLocationUrl: String?
                    ) {
                        Log.i(TAG, "Cronet redirect: $newLocationUrl")
                        WeatherDiagnostics.add("Перенаправление сервера: " + newLocationUrl)
                        request?.followRedirect()
                    }

                    override fun onResponseStarted(request: UrlRequest?, info: UrlResponseInfo?) {
                        statusCode = info?.httpStatusCode ?: -1
                        Log.i(TAG, "Cronet response headers received: HTTP $statusCode")
                        WeatherDiagnostics.add("Получены HTTP-заголовки. Код ответа: " + statusCode)
                        WeatherDiagnostics.add("Адрес ответа: " + (info?.url ?: "неизвестен") + "; протокол: " + (info?.negotiatedProtocol ?: "не определён"))
                        WeatherDiagnostics.add("Начато чтение тела ответа.")
                        request?.read(ByteBuffer.allocateDirect(READ_BUFFER_SIZE))
                    }

                    override fun onReadCompleted(
                        request: UrlRequest?,
                        info: UrlResponseInfo?,
                        byteBuffer: ByteBuffer?
                    ) {
                        val buffer = byteBuffer
                        if (buffer == null) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("Cronet returned an empty read buffer"))
                            }
                            request?.cancel()
                            return
                        }

                        buffer.flip()
                        if (buffer.hasRemaining()) {
                            val chunk = ByteArray(buffer.remaining())
                            buffer.get(chunk)
                            responseBytes.write(chunk)
                            WeatherDiagnostics.add("Получена часть ответа: " + chunk.size + " байт; всего: " + responseBytes.size() + " байт.")
                        }
                        buffer.clear()
                        request?.read(buffer)
                    }

                    override fun onSucceeded(request: UrlRequest?, info: UrlResponseInfo?) {
                        if (!continuation.isActive) return
                        val responseText = String(responseBytes.toByteArray(), Charsets.UTF_8)
                        if (statusCode !in 200..299) {
                            continuation.resumeWithException(IOException("HTTP $statusCode: $responseText"))
                        } else {
                            Log.i(TAG, "Cronet response completed: HTTP $statusCode, bytes=${responseBytes.size()}")
                            WeatherDiagnostics.add("Передача ответа завершена. HTTP " + statusCode + ", получено " + responseBytes.size() + " байт.")
                            continuation.resume(responseText)
                        }
                    }

                    override fun onFailed(
                        request: UrlRequest?,
                        info: UrlResponseInfo?,
                        error: CronetException?
                    ) {
                        Log.e(TAG, "Cronet network request failed", error)
                        WeatherDiagnostics.add("ОШИБКА СЕТИ Cronet: " + (error?.javaClass?.simpleName ?: "неизвестная ошибка") + ": " + (error?.message ?: "причина не указана"))
                        error?.cause?.let { WeatherDiagnostics.add("Внутренняя причина: " + it.javaClass.simpleName + ": " + it.message) }
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IOException("Cronet request failed: ${error?.message ?: error?.javaClass?.simpleName}", error)
                            )
                        }
                    }

                    override fun onCanceled(request: UrlRequest?, info: UrlResponseInfo?) {
                        Log.i(TAG, "Cronet request canceled")
                        WeatherDiagnostics.add("Запрос отменён Cronet или приложением.")
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException("Cronet request canceled"))
                        }
                    }
                }

                val request = try {
                    engine(context).newUrlRequestBuilder(url, callback, callbackExecutor)
                        .setHttpMethod("GET")
                        .addHeader("Accept", "application/json")
                        .addHeader("Cache-Control", "no-cache")
                        .build()
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return@suspendCancellableCoroutine
                }

                continuation.invokeOnCancellation {
                    request.cancel()
                }
                WeatherDiagnostics.add("Запрос передан Cronet. Начинается обработка DNS, TCP и TLS.")
                request.start()
                WeatherDiagnostics.add("Вызван start(): Cronet начал обработку запроса.")
            }
        }

        Log.i(TAG, "Cronet body received: ${body.length} chars after ${elapsedMs(startedAt)} ms")
        WeatherDiagnostics.add("Тело ответа получено: " + body.length + " символов за " + elapsedMs(startedAt) + " мс. Начинается разбор JSON.")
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
