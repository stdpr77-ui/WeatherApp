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
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, json.toString()).apply()
    }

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
                source = json.optString("source", "WeatherAPI")
            )
        } catch (_: Exception) {
            null
        }
    }
}
