package ru.efimov.weather

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class CurrentObservation(
    val temperatureC: Double,
    val lastUpdated: String?,
    val lastUpdatedEpoch: Long,
    val fetchedAt: String?,
    val source: String = "WeatherAPI",
    val feelsLikeC: Double? = null,
    val windSpeedMs: Double? = null,
    val windDirection: String? = null,
    val windGustMs: Double? = null,
    val precipitationMm: Double? = null,
    val humidityPercent: Int? = null,
    val cloudPercent: Int? = null,
    val pressureHpa: Double? = null,
    val dewpointC: Double? = null,
    val visibilityKm: Double? = null,
    val uv: Double? = null,
    val conditionText: String? = null,
    val isDay: Boolean? = null
) {
    fun isFresh(nowEpochSeconds: Long = System.currentTimeMillis() / 1000L): Boolean =
        lastUpdatedEpoch > 0L && nowEpochSeconds >= lastUpdatedEpoch &&
            nowEpochSeconds - lastUpdatedEpoch <= 90L * 60L
}

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null, val date: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>, val source: String = "") {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)

    // Берём значение, временная отметка которого ближе всего к текущему моменту.
    // Instant сравнивает абсолютное время, поэтому корректно работает для любых часовых поясов.
    fun atNearest(name: String, now: Instant = Instant.now()): WeatherPoint? =
        fields[name].orEmpty().minByOrNull { point ->
            runCatching { kotlin.math.abs(java.time.Duration.between(now, Instant.parse(point.validTime)).toMillis()) }
                .getOrDefault(Long.MAX_VALUE)
        }
}

private fun JSONObject.optionalDouble(name: String): Double? =
    if (!has(name) || isNull(name)) null else optDouble(name).takeIf { it.isFinite() }

private fun JSONObject.optionalInt(name: String): Int? =
    if (!has(name) || isNull(name)) null else optInt(name)

object WeatherApi {
    private const val TAG = "WeatherApi"
    private const val API_BASE = "https://api.bnz-gkh.ru:8443"
    private const val USER_AGENT = "WeatherApp/0.27.0 (Android)"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "humidity_percent", "precipitation_interval_mm", "precipitation_3h_mm", "precipitation_daily_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    private fun forecastUrl(lat: Double, lon: Double, country: String?): URL {
        val countryQuery = country?.takeIf { it.matches(Regex("[A-Za-z]{2}")) }
            ?.let { "&country=${java.net.URLEncoder.encode(it.uppercase(Locale.ROOT), "UTF-8")}" }.orEmpty()
        return URL("$API_BASE/forecast?lat=$lat&lon=$lon$countryQuery")
    }

    private fun openConnection(url: URL): HttpsURLConnection =
        (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }

    private data class HttpResult(
        val code: Int,
        val body: String,
        val cipherSuite: String?,
        val serverCertificates: Int,
        val elapsedMs: Long
    )

    private fun executeRequest(lat: Double, lon: Double, country: String?, activeConnection: AtomicReference<HttpsURLConnection?>? = null): HttpResult {
        val startedAt = System.nanoTime()
        val url = forecastUrl(lat, lon, country)
        WeatherDiagnostics.add("HttpsURLConnection: запрос начат: $url")
        try {
            val addresses = InetAddress.getAllByName(url.host)
            WeatherDiagnostics.add("HttpsURLConnection: DNS: ${url.host} -> ${addresses.joinToString()}")
        } catch (e: Exception) {
            WeatherDiagnostics.add("HttpsURLConnection: ошибка DNS: ${e.javaClass.name}: ${e.message}")
            throw e
        }

        val connection = openConnection(url)
        activeConnection?.set(connection)
        try {
            if (activeConnection != null && Thread.currentThread().isInterrupted) {
                connection.disconnect()
                throw IOException("Запрос прерван до подключения")
            }
            WeatherDiagnostics.add("ЭТАП 1/3: начинаем connection.connect(); ожидаем TCP и TLS handshake.")
            connection.connect()
            val cipher = connection.cipherSuite
            val certCount = connection.serverCertificates.size
            WeatherDiagnostics.add("ЭТАП 1/3 ЗАВЕРШЁН: TLS handshake установлен; cipherSuite=$cipher; serverCertificates=$certCount; время=${elapsedMs(startedAt)} мс.")

            WeatherDiagnostics.add("ЭТАП 2/3: TLS установлен; запрашиваем HTTP status и response headers.")
            val code = connection.responseCode
            WeatherDiagnostics.add("ЭТАП 2/3 ЗАВЕРШЁН: получен HTTP $code; время=${elapsedMs(startedAt)} мс.")

            WeatherDiagnostics.add("ЭТАП 3/3: начинаем чтение HTTP body.")
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val elapsed = elapsedMs(startedAt)
            WeatherDiagnostics.add("ЭТАП 3/3 ЗАВЕРШЁН: HTTP body получено; ${body.length} символов; время=${elapsed} мс.")
            if (code !in 200..299) throw IOException("HTTP $code: ${body.take(500)}")
            return HttpResult(code, body, cipher, certCount, elapsed)
        } catch (e: Exception) {
            WeatherDiagnostics.add("HttpsURLConnection: ошибка за ${elapsedMs(startedAt)} мс: ${e.javaClass.name}: ${e.message ?: "без сообщения"}")
            var cause = e.cause
            var depth = 1
            while (cause != null && depth <= 8) {
                WeatherDiagnostics.add("HttpsURLConnection: причина #$depth: ${cause.javaClass.name}: ${cause.message ?: "без сообщения"}")
                cause = cause.cause
                depth++
            }
            throw e
        } finally {
            activeConnection?.compareAndSet(connection, null)
            connection.disconnect()
            WeatherDiagnostics.add("HttpsURLConnection: соединение закрыто")
        }
    }

    // Диагностический GET использует тот же встроенный Android HTTPS-клиент, что и рабочий запрос.
    fun diagnosticHttp(lat: Double, lon: Double, country: String? = null) {
        val startedAt = System.nanoTime()
        WeatherDiagnostics.add("ДИАГНОСТИКА HTTPS: один GET через HttpsURLConnection; системная проверка TLS-сертификата включена.")
        try {
            val result = executeRequest(lat, lon, country)
            WeatherDiagnostics.add("ДИАГНОСТИКА HTTPS: успешно; HTTP ${result.code}; cipherSuite=${result.cipherSuite ?: "не определён"}; сертификатов=${result.serverCertificates}; время=${elapsedMs(startedAt)} мс.")
        } catch (e: Exception) {
            WeatherDiagnostics.add("ДИАГНОСТИКА HTTPS: ошибка: ${e.javaClass.name}: ${e.message ?: "без сообщения"}.")
        }
    }

    suspend fun fetchCurrent(lat: Double, lon: Double): CurrentObservation =
        withContext(Dispatchers.IO) {
            require(lat in -90.0..90.0) { "Invalid latitude" }
            require(lon in -180.0..180.0) { "Invalid longitude" }
            val url = URL("$API_BASE/current?lat=$lat&lon=$lon")
            WeatherDiagnostics.add("ЗАПРОС ФАКТИЧЕСКОЙ ТЕМПЕРАТУРЫ: $url")
            val connection = openConnection(url)
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) throw IOException("Current API HTTP $code: ${body.take(300)}")
                val json = JSONObject(body)
                val observation = CurrentObservation(
                    temperatureC = json.getDouble("temperature_c"),
                    lastUpdated = json.optString("last_updated").takeIf { it.isNotBlank() && it != "null" },
                    lastUpdatedEpoch = json.optLong("last_updated_epoch"),
                    fetchedAt = json.optString("fetched_at").takeIf { it.isNotBlank() && it != "null" },
                    source = json.optString("source", "WeatherAPI"),
                    feelsLikeC = json.optionalDouble("feels_like_c"),
                    windSpeedMs = json.optionalDouble("wind_speed_ms"),
                    windDirection = json.optString("wind_direction").takeIf { it.isNotBlank() && it != "null" },
                    windGustMs = json.optionalDouble("wind_gust_ms"),
                    precipitationMm = json.optionalDouble("precipitation_mm"),
                    humidityPercent = json.optionalInt("humidity_percent"),
                    cloudPercent = json.optionalInt("cloud_percent"),
                    pressureHpa = json.optionalDouble("pressure_hpa"),
                    dewpointC = json.optionalDouble("dewpoint_c"),
                    visibilityKm = json.optionalDouble("visibility_km"),
                    uv = json.optionalDouble("uv"),
                    conditionText = json.optString("condition_text").takeIf { it.isNotBlank() && it != "null" },
                    isDay = if (json.isNull("is_day") || !json.has("is_day")) null else json.optInt("is_day") == 1
                )
                WeatherDiagnostics.add(
                    "ФАКТИЧЕСКАЯ ТЕМПЕРАТУРА ПОЛУЧЕНА: ${observation.temperatureC}°C; " +
                        "наблюдение=${observation.lastUpdated ?: "время неизвестно"}; " +
                        "свежее=${observation.isFresh()}."
                )
                observation
            } finally {
                connection.disconnect()
            }
        }

    @Suppress("UNUSED_PARAMETER")
    suspend fun fetch(context: Context, lat: Double, lon: Double, country: String? = null): WeatherForecast {
        val startedAt = System.nanoTime()
        val effectiveCountry = country?.takeIf { it.matches(Regex("[A-Za-z]{2}")) }
            ?: context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
                .getString("last_gps_country_code", null)
        WeatherDiagnostics.add("Параметр страны для запроса: ${effectiveCountry ?: "не определён"}")
        val activeConnection = AtomicReference<HttpsURLConnection?>(null)
        val worker = AtomicReference<Thread?>(null)
        WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: HttpsURLConnection; системный TLS Android; без OkHttp.")
        val body = suspendCancellableCoroutine<String> { continuation ->
            val thread = Thread({
                try {
                    val result = executeRequest(lat, lon, effectiveCountry, activeConnection)
                    if (continuation.isActive) continuation.resume(result.body)
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }, "WeatherHttpsRequest")
            worker.set(thread)
            continuation.invokeOnCancellation {
                WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: отмена; закрываем активное HTTPS-соединение.")
                activeConnection.getAndSet(null)?.disconnect()
                worker.get()?.interrupt()
            }
            if (continuation.isActive) thread.start()
        }

        WeatherDiagnostics.add("ЗАПРОС ПРОГНОЗА: HTTP-тело получено, ${body.length} символов за ${elapsedMs(startedAt)} мс; разбор JSON.")
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            WeatherDiagnostics.add("ОШИБКА JSON: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        val fieldsObject = root.getJSONObject("fields")
        val fields = fieldNames.mapNotNull { name ->
            val array = fieldsObject.optJSONArray(name) ?: return@mapNotNull null
            name to (0 until array.length()).mapNotNull inner@{ i ->
                val item = array.optJSONObject(i) ?: return@inner null
                if (item.isNull("value")) return@inner null
                WeatherPoint(
                    item.optString("valid_time"),
                    item.optDouble("value"),
                    item.optString("units"),
                    item.optString("type_name").takeIf { it.isNotBlank() && it != "null" },
                    item.optString("date").takeIf { it.isNotBlank() && it != "null" }
                )
            }
        }.toMap()
        Log.i(TAG, "Forecast parsed successfully; fields=${fields.size}")
        WeatherDiagnostics.add("JSON успешно разобран. Получено погодных параметров: ${fields.size}. Прогноз готов.")
        val meta = root.optJSONObject("meta")
        val forecastSource = sequenceOf(root.optString("source"), root.optString("forecast_source"), root.optString("model"), meta?.optString("source").orEmpty(), meta?.optString("forecast_source").orEmpty(), meta?.optString("model").orEmpty()).firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
        return WeatherForecast(root.optString("generated_at"), root.optString("forecast_cycle"), fields, forecastSource)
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
