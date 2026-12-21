package ru.efimov.weather

import android.content.Context
import android.util.Log
import org.chromium.net.CronetEngine
import org.chromium.net.RequestFinishedInfo
import org.json.JSONObject
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>) {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)
}

object WeatherApi {
    private const val TAG = "WeatherApi"
    private const val API_BASE = "https://api.bnz-gkh.ru"
    private const val USER_AGENT = "WeatherApp/0.23.0 (Android)"

    @Volatile
    private var cronetEngine: CronetEngine? = null

    private val callbackExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WeatherCronet").apply { isDaemon = true }
    }

    // Один общий клиент для прогноза и диагностики. Не фиксируем один cipher suite:
    // Android/Conscrypt выбирает совместимый набор из полного стандартного списка.
    // Принудительный ECDSA-only cipher исключал серверы с RSA-сертификатами.
    // HTTP/1.1 оставлен намеренно; TLS 1.2/1.3 и проверка сертификата штатные.
    private val httpClient: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
            .eventListenerFactory {
                object : EventListener() {
                    override fun callStart(call: okhttp3.Call) {
                        WeatherDiagnostics.add("HTTP: вызов начат; URL=§{call.request().url}")
                    }
                    override fun dnsStart(call: okhttp3.Call, domainName: String) {
                        WeatherDiagnostics.add("HTTP/DNS: поиск §{domainName}.")
                    }
                    override fun dnsEnd(call: okhttp3.Call, domainName: String, inetAddressList: List<java.net.InetAddress>) {
                        WeatherDiagnostics.add("HTTP/DNS: §{domainName} → §{inetAddressList.joinToString { it.hostAddress ?: "?" }}.")
                    }
                    override fun connectStart(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                        WeatherDiagnostics.add("HTTP/TCP: подключение к §{inetSocketAddress}; proxy=§{proxy.type()}.")
                    }
                    override fun secureConnectStart(call: okhttp3.Call) {
                        WeatherDiagnostics.add("HTTP/TLS: начато TLS-рукопожатие; согласование версии и cipher suite.")
                    }
                    override fun secureConnectEnd(call: okhttp3.Call, handshake: okhttp3.Handshake?) {
                        WeatherDiagnostics.add("HTTP/TLS: рукопожатие завершено; TLS=§{handshake?.tlsVersion}; cipher=§{handshake?.cipherSuite}.")
                    }
                    override fun connectEnd(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: Protocol?) {
                        WeatherDiagnostics.add("HTTP/TCP: соединение установлено; протокол=§{protocol ?: "не согласован"}.")
                    }
                    override fun connectFailed(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy, protocol: Protocol?, ioe: IOException) {
                        WeatherDiagnostics.add("HTTP/TCP/TLS: ошибка подключения к §{inetSocketAddress}: §{ioe.javaClass.simpleName}: §{ioe.message}.")
                    }
                    override fun requestHeadersStart(call: okhttp3.Call) {
                        WeatherDiagnostics.add("HTTP: TLS готов; начинается отправка HTTP-заголовков.")
                    }
                    override fun requestHeadersEnd(call: okhttp3.Call, request: Request) {
                        WeatherDiagnostics.add("HTTP: заголовки GET отправлены.")
                    }
                    override fun responseHeadersStart(call: okhttp3.Call) {
                        WeatherDiagnostics.add("HTTP: получены первые заголовки ответа.")
                    }
                    override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) {
                        WeatherDiagnostics.add("HTTP: заголовки ответа получены; статус=§{response.code}; протокол=§{response.protocol}.")
                    }
                    override fun callEnd(call: okhttp3.Call) {
                        WeatherDiagnostics.add("HTTP: запрос полностью завершён.")
                    }
                    override fun callFailed(call: okhttp3.Call, ioe: IOException) {
                        WeatherDiagnostics.add("HTTP: запрос завершился ошибкой: §{ioe.javaClass.name}: §{ioe.message ?: "без сообщения"}.")
                    }
                }
            }
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json")
                        .header("Cache-Control", "no-cache")
                        .build()
                )
            }
            .build()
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
                            WeatherDiagnostics.add("ОТЧЁТ Cronet/NetLog: запрос завершён; повторное использование соединения=§{m.socketReused}")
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
                            WeatherDiagnostics.add("Байты HTTP-обмена Cronet: отправлено=§{m.sentByteCount}, получено=§{m.receivedByteCount}")
                        }
                    })
                    cronetEngine = engine
                }
        }
    }

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    private fun forecastRequest(lat: Double, lon: Double): Request =
        Request.Builder()
            .url("$API_BASE/forecast?lat=$lat&lon=$lon")
            .get()
            .build()

    // Диагностика использует тот же клиент и тот же TLS, что и рабочий запрос.
    fun diagnosticOkHttpTls12(lat: Double, lon: Double) {
        val startedAt = System.nanoTime()
        WeatherDiagnostics.add("ДИАГНОСТИКА HTTP: один GET через общий OkHttp-клиент; штатные TLS 1.2/1.3 и cipher suites; HTTP/1.1.")
        try {
            httpClient.newCall(forecastRequest(lat, lon)).execute().use { response ->
                val bytes = response.body?.bytes()?.size ?: 0
                WeatherDiagnostics.add(
                    "ДИАГНОСТИКА HTTP: HTTP §{response.code}; protocol=§{response.protocol}; " +
                        "TLS=§{response.handshake?.tlsVersion ?: "не определён"}; " +
                        "cipher=§{response.handshake?.cipherSuite ?: "не определён"}; " +
                        "body=§{bytes} байт; время=§{elapsedMs(startedAt)} мс."
                )
            }
        } catch (e: Exception) {
            WeatherDiagnostics.add("ДИАГНОСТИКА HTTP: ошибка за §{elapsedMs(startedAt)} мс: §{e.javaClass.name}: §{e.message ?: "без сообщения"}.")
            var cause = e.cause
            var depth = 1
            while (cause != null && depth <= 8) {
                WeatherDiagnostics.add("Причина #$depth: §{cause.javaClass.name}: §{cause.message ?: "без сообщения"}.")
                cause = cause.cause
                depth++
            }
        }
    }

    suspend fun fetch(context: Context, lat: Double, lon: Double): WeatherForecast {
        val startedAt = System.nanoTime()
        val request = forecastRequest(lat, lon)
        Log.i(TAG, "Starting shared OkHttp request: §{request.url}")
        WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: передача общему OkHttp-клиенту; штатное TLS-согласование, HTTP/1.1.")
        val body = suspendCancellableCoroutine<String> { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation {
                WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: корутина отменена; активный HTTP-вызов отменяется.")
                call.cancel()
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    Log.e(TAG, "Forecast HTTP request failed", e)
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        response.use {
                            val responseText = it.body?.string().orEmpty()
                            if (!it.isSuccessful) throw IOException("HTTP §{it.code}: §{responseText.take(500)}")
                            if (continuation.isActive) continuation.resume(responseText)
                        }
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }

        WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: HTTP-тело получено, §{body.length} символов за §{elapsedMs(startedAt)} мс; разбор JSON.")
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            WeatherDiagnostics.add("ОШИБКА JSON: §{e.javaClass.simpleName}: §{e.message}")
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
        Log.i(TAG, "Forecast parsed successfully; fields=§{fields.size}")
        WeatherDiagnostics.add("JSON успешно разобран. Получено погодных параметров: §{fields.size}. Прогноз готов.")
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
