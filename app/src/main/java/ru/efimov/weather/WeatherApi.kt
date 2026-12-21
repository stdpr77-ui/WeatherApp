package ru.efimov.weather

import android.content.Context
import android.util.Log
import org.json.JSONObject
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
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

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .eventListener(object : EventListener() {
                override fun callStart(call: Call) {
                    WeatherDiagnostics.add("OkHttp: вызов начат: ${call.request().url}")
                }

                override fun dnsStart(call: Call, domainName: String) {
                    WeatherDiagnostics.add("OkHttp: DNS start: $domainName")
                }

                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                    WeatherDiagnostics.add("OkHttp: DNS end: $domainName -> ${inetAddressList.joinToString()}")
                }

                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    WeatherDiagnostics.add("OkHttp: TCP connect start: $inetSocketAddress; proxy=$proxy")
                }

                override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
                    WeatherDiagnostics.add("OkHttp: TCP connect end: $inetSocketAddress; protocol=$protocol")
                }

                override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
                    WeatherDiagnostics.add("OkHttp: TCP connect failed: $inetSocketAddress; ${ioe.javaClass.simpleName}: ${ioe.message}")
                }

                override fun secureConnectStart(call: Call) {
                    WeatherDiagnostics.add("OkHttp: TLS handshake start")
                }

                override fun secureConnectEnd(call: Call, handshake: Handshake?) {
                    WeatherDiagnostics.add("OkHttp: TLS handshake end: version=${handshake?.tlsVersion}; cipher=${handshake?.cipherSuite}")
                }

                override fun requestHeadersStart(call: Call) {
                    WeatherDiagnostics.add("OkHttp: отправка HTTP-заголовков")
                }

                override fun responseHeadersStart(call: Call) {
                    WeatherDiagnostics.add("OkHttp: ожидание HTTP-заголовков ответа завершено, получен старт ответа")
                }

                override fun callEnd(call: Call) {
                    WeatherDiagnostics.add("OkHttp: вызов завершён успешно")
                }

                override fun callFailed(call: Call, ioe: IOException) {
                    WeatherDiagnostics.add("OkHttp: вызов завершился ошибкой: ${ioe.javaClass.name}: ${ioe.message}")
                }
            })
            .build()
    }

    private fun forecastRequest(lat: Double, lon: Double): Request =
        Request.Builder()
            .url("$API_BASE/forecast?lat=$lat&lon=$lon")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

    // Диагностика использует тот же клиент и тот же TLS, что и рабочий запрос.
    fun diagnosticHttp(lat: Double, lon: Double) {
        val startedAt = System.nanoTime()
        WeatherDiagnostics.add("ДИАГНОСТИКА HTTP: один GET через общий OkHttp-клиент; штатное согласование TLS и cipher suites; HTTP/1.1.")
        try {
            httpClient.newCall(forecastRequest(lat, lon)).execute().use { response ->
                val bytes = response.body?.bytes()?.size ?: 0
                WeatherDiagnostics.add(
                    "ДИАГНОСТИКА HTTP: HTTP ${response.code}; protocol=${response.protocol}; " +
                        "TLS=${response.handshake?.tlsVersion ?: "не определён"}; " +
                        "cipher=${response.handshake?.cipherSuite ?: "не определён"}; " +
                        "body=$bytes байт; время=${elapsedMs(startedAt)} мс."
                )
            }
        } catch (e: Exception) {
            WeatherDiagnostics.add("ДИАГНОСТИКА HTTP: ошибка за ${elapsedMs(startedAt)} мс: ${e.javaClass.name}: ${e.message ?: "без сообщения"}.")
            var cause = e.cause
            var depth = 1
            while (cause != null && depth <= 8) {
                WeatherDiagnostics.add("Причина #$depth: ${cause.javaClass.name}: ${cause.message ?: "без сообщения"}.")
                cause = cause.cause
                depth++
            }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun fetch(context: Context, lat: Double, lon: Double): WeatherForecast {
        val startedAt = System.nanoTime()
        val request = forecastRequest(lat, lon)
        Log.i(TAG, "Starting shared OkHttp request: ${request.url}")
        WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: передача общему OkHttp-клиенту; штатное TLS-согласование, HTTP/1.1.")
        val body = suspendCancellableCoroutine<String> { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation {
                WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: корутина отменена; активный HTTP-вызов отменяется.")
                call.cancel()
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Log.e(TAG, "Forecast HTTP request failed", e)
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val responseText = it.body?.string().orEmpty()
                            if (!it.isSuccessful) throw IOException("HTTP ${it.code}: ${responseText.take(500)}")
                            if (continuation.isActive) continuation.resume(responseText)
                        }
                    } catch (e: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            })
        }

        WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: HTTP-тело получено, ${body.length} символов за ${elapsedMs(startedAt)} мс; разбор JSON.")
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            WeatherDiagnostics.add("ОШИБКА JSON: ${e.javaClass.simpleName}: ${e.message}")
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
        WeatherDiagnostics.add("JSON успешно разобран. Получено погодных параметров: ${fields.size}. Прогноз готов.")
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
