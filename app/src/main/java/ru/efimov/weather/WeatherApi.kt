package ru.efimov.weather

import android.util.Log
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>) {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)
}

object WeatherApi {
    private const val TAG = "WeatherApi"

    // Use an explicit OkHttp transport and HTTP/1.1 to avoid the platform
    // HttpsURLConnection/ALPN path implicated in the Android TLS handshake stalls.
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .build()
    }

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    fun fetch(lat: Double, lon: Double): WeatherForecast {
        val url = URL("https://api.bnz-gkh.ru/forecast?lat=$lat&lon=$lon")
        val startedAt = System.nanoTime()
        var stage = "buildRequest"
        Log.i(TAG, "Request started: $url")

        val request = try {
            Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "Failed at stage=$stage after ${elapsedMs(startedAt)} ms", e)
            throw e
        }

        try {
            stage = "okhttpExecute"
            Log.i(TAG, "Executing OkHttp request (TLS modern, HTTP/1.1)")
            httpClient.newCall(request).execute().use { response ->
                Log.i(TAG, "HTTP response received: code=${response.code} after ${elapsedMs(startedAt)} ms")
                if (!response.isSuccessful) error("HTTP ${response.code}")

                stage = "readBody"
                val body = response.body?.string() ?: error("Empty response body")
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
            }
        } catch (e: Exception) {
            Log.e(TAG, "Request failed at stage=$stage after ${elapsedMs(startedAt)} ms: ${e.javaClass.name}: ${e.message}", e)
            throw e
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
