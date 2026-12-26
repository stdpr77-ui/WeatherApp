package ru.efimov.weather

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class WeatherRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
        val lat = java.lang.Double.longBitsToDouble(prefs.getLong("last_lat_bits", 0L))
        val lon = java.lang.Double.longBitsToDouble(prefs.getLong("last_lon_bits", 0L))
        if (!lat.isFinite() || !lon.isFinite() || (lat == 0.0 && lon == 0.0)) return Result.success()
        val country = prefs.getString("last_country_code", null)
        return try {
            val forecast = WeatherApi.fetch(applicationContext, lat, lon, country)
            WeatherCache.save(applicationContext, "gps", forecast)
            WeatherWidgetProvider.updateAll(applicationContext)
            Log.i("WeatherRefreshWorker", "Фоновый прогноз обновлён; source=${forecast.source}")
            Result.success()
        } catch (e: Exception) {
            Log.w("WeatherRefreshWorker", "Фоновое обновление не удалось: ${e.message}", e)
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }
}

object WeatherRefreshScheduler {
    private const val UNIQUE_WORK = "weather-hourly-refresh"

    fun ensure(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<WeatherRefreshWorker>(1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            UNIQUE_WORK, ExistingPeriodicWorkPolicy.KEEP, request
        )
    }
}
