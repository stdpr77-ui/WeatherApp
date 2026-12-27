package ru.efimov.weather

import android.content.Context
import org.json.JSONObject

object WeatherCurrentCache {
    private const val PREFS = "weather_current_cache"

    fun save(context: Context, key: String, observation: CurrentObservation) {
        val json = JSONObject()
            .put("temperatureC", observation.temperatureC)
            .put("lastUpdated", observation.lastUpdated)
            .put("lastUpdatedEpoch", observation.lastUpdatedEpoch)
            .put("fetchedAt", observation.fetchedAt)
            .put("source", observation.source)
            .put("feelsLikeC", observation.feelsLikeC)
            .put("windSpeedMs", observation.windSpeedMs)
            .put("windDirection", observation.windDirection)
            .put("windGustMs", observation.windGustMs)
            .put("precipitationMm", observation.precipitationMm)
            .put("humidityPercent", observation.humidityPercent)
            .put("cloudPercent", observation.cloudPercent)
            .put("pressureHpa", observation.pressureHpa)
            .put("dewpointC", observation.dewpointC)
            .put("visibilityKm", observation.visibilityKm)
            .put("uv", observation.uv)
            .put("conditionText", observation.conditionText)
            .put("isDay", observation.isDay)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, json.toString()).apply()
    }

    private fun JSONObject.optionalDouble(name: String): Double? =
        if (!has(name) || isNull(name)) null else optDouble(name).takeIf { it.isFinite() }

    private fun JSONObject.optionalInt(name: String): Int? =
        if (!has(name) || isNull(name)) null else optInt(name)

    fun load(context: Context, key: String): CurrentObservation? {
        return try {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(key, null) ?: return null
            val json = JSONObject(raw)
            CurrentObservation(
                temperatureC = json.getDouble("temperatureC"),
                lastUpdated = json.optString("lastUpdated").takeIf { it.isNotBlank() && it != "null" },
                lastUpdatedEpoch = json.optLong("lastUpdatedEpoch"),
                fetchedAt = json.optString("fetchedAt").takeIf { it.isNotBlank() && it != "null" },
                source = json.optString("source", "WeatherAPI"),
                feelsLikeC = json.optionalDouble("feelsLikeC"),
                windSpeedMs = json.optionalDouble("windSpeedMs"),
                windDirection = json.optString("windDirection").takeIf { it.isNotBlank() && it != "null" },
                windGustMs = json.optionalDouble("windGustMs"),
                precipitationMm = json.optionalDouble("precipitationMm"),
                humidityPercent = json.optionalInt("humidityPercent"),
                cloudPercent = json.optionalInt("cloudPercent"),
                pressureHpa = json.optionalDouble("pressureHpa"),
                dewpointC = json.optionalDouble("dewpointC"),
                visibilityKm = json.optionalDouble("visibilityKm"),
                uv = json.optionalDouble("uv"),
                conditionText = json.optString("conditionText").takeIf { it.isNotBlank() && it != "null" },
                isDay = if (json.isNull("isDay") || !json.has("isDay")) null else json.optBoolean("isDay")
            )
        } catch (_: Exception) {
            null
        }
    }
}
