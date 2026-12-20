package ru.efimov.weather

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>) {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)
}

object WeatherApi {
    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    fun fetch(lat: Double, lon: Double): WeatherForecast {
        val url = URL("https://191.44.63.29/forecast?lat=$lat&lon=$lon")
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (connection.responseCode != 200) error("HTTP \${connection.responseCode}")
            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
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
            return WeatherForecast(root.optString("generated_at"), root.optString("forecast_cycle"), fields)
        } finally {
            connection.disconnect()
        }
    }
}

fun formatForecastTime(value: String): String = try {
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
} catch (_: Exception) { "--:--" }

fun formatForecastDate(value: String): String = try {
    Instant.parse(value).atZone(ZoneId.systemDefault()).toLocalDate()
        .format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale("ru")))
} catch (_: Exception) { value }
