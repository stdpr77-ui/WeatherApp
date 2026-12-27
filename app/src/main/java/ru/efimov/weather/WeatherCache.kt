package ru.efimov.weather

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object WeatherCache {
    private const val PREFS = "weather_forecast_cache"

    fun save(context: Context, key: String, forecast: WeatherForecast) {
        val root = JSONObject()
            .put("generatedAt", forecast.generatedAt)
            .put("cycle", forecast.cycle)
            .put("source", forecast.source)
        val fields = JSONObject()
        forecast.fields.forEach { (name, points) ->
            val array = JSONArray()
            points.forEach { point ->
                val item = JSONObject()
                    .put("validTime", point.validTime)
                    .put("value", point.value)
                    .put("units", point.units)
                point.typeName?.let { item.put("typeName", it) }
                point.date?.let { item.put("date", it) }
                array.put(item)
            }
            fields.put(name, array)
        }
        root.put("fields", fields)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, root.toString()).apply()
    }

    fun load(context: Context, key: String): WeatherForecast? {
        return try {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key, null)
            ?: return null
        val root = JSONObject(raw)
        val fieldsObject = root.getJSONObject("fields")
        val fields = mutableMapOf<String, List<WeatherPoint>>()
        val names = fieldsObject.keys()
        while (names.hasNext()) {
            val name = names.next()
            val array = fieldsObject.getJSONArray(name)
            fields[name] = (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                WeatherPoint(
                    item.optString("validTime"),
                    item.optDouble("value"),
                    item.optString("units"),
                    item.optString("typeName").takeIf { it.isNotBlank() },
                    item.optString("date").takeIf { it.isNotBlank() }
                )
            }
        }
        WeatherForecast(root.optString("generatedAt"), root.optString("cycle"), fields, root.optString("source"))
        } catch (_: Exception) { null }
    }
}
