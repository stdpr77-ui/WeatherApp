package ru.efimov.weather

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.SSLContext

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>) {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)
}

object WeatherApi {
    private const val TAG = "WeatherApi"

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    fun fetch(lat: Double, lon: Double): WeatherForecast {
        val url = URL("https://191.44.63.29/forecast?lat=$lat&lon=$lon")
        val startedAt = System.nanoTime()
        var stage = "openConnection"
        Log.i(TAG, "Request started: $url")

        val connection = try {
            // Work around TLS 1.3 handshake stalls seen on some Android/network paths.
            // Keep the platform default trust managers and hostname verification.
            val tls12SocketFactory = SSLContext.getInstance("TLSv1.2").apply {
                init(null, null, null)
            }.socketFactory

            (url.openConnection() as javax.net.ssl.HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 20000
                sslSocketFactory = tls12SocketFactory
                setRequestProperty("Accept", "application/json")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed at stage=$stage after ${elapsedMs(startedAt)} ms", e)
            throw e
        }

        try {
            stage = "connect"
            Log.i(TAG, "Connecting (TLS 1.2 only): timeout=15000 ms")
            connection.connect()
            Log.i(TAG, "Connect completed after ${elapsedMs(startedAt)} ms")

            stage = "responseCode"
            Log.i(TAG, "Waiting for HTTP response")
            val responseCode = connection.responseCode
            Log.i(TAG, "HTTP response received: code=$responseCode after ${elapsedMs(startedAt)} ms")
            if (responseCode != 200) error("HTTP $responseCode")

            stage = "readBody"
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            Log.i(TAG, "Response body read: ${body.length} chars after ${elapsedMs(startedAt)} ms")

            stage = "parseJson"
            val root = JSONObject(body)
            val source = root.getJSONObject("fields")
            val fields = fieldNames.mapNotNull { name ->
                val array = source.optJSONArray(name) ?: return@mapNotNull null
                name to (0 until array.length()).mapNotNull inner@{ i ->
                    val item = array.optJSONObject(i) ?: return@inner null
                    if (item.isNull("value")) return@inner null
                    WeatherPoint(
                        item.optString("valid_time"), item.optDouble("value"), item.optString("units"),
                        item.optString("type_name").takeIf { it.isNotBlank() && it != "null" }
                    )
                }
            }.toMap()
            Log.i(TAG, "Forecast parsed successfully; fields=${fields.size}")
            return WeatherForecast(root.optString("generated_at"), root.optString("forecast_cycle"), fields)
        } catch (e: Exception) {
            Log.e(TAG, "Request failed at stage=$stage after ${elapsedMs(startedAt)} ms: ${e.javaClass.name}: ${e.message}", e)
            throw e
        } finally {
            connection.disconnect()
            Log.i(TAG, "Connection disconnected; total elapsed=${elapsedMs(startedAt)} ms")
        }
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
