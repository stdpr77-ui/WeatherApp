package ru.efimov.weather

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.Geocoder
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class WeatherRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    @Suppress("DEPRECATION")
    private suspend fun requestOneShotLocation(manager: LocationManager, provider: String): Location? =
        withTimeoutOrNull(18_000L) {
            suspendCancellableCoroutine { continuation ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (continuation.isActive) continuation.resume(location)
                        runCatching { manager.removeUpdates(this) }
                    }
                    @Deprecated("Deprecated in Android")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                try {
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    continuation.invokeOnCancellation { runCatching { manager.removeUpdates(listener) } }
                } catch (e: Exception) {
                    Log.w(TAG, "Не удалось запросить разовую геопозицию через $provider: ${e.message}")
                    if (continuation.isActive) continuation.resume(null)
                }
            }
        }

    private fun reverseGeocode(location: Location): Pair<String?, String?> {
        // Используем тот же приоритет, что и на главном экране:
        // Nominatim точнее определяет микрорайоны и небольшие населённые пункты,
        // Android Geocoder оставляем резервным источником.
        try {
            val url = java.net.URL(
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=${location.latitude}&lon=${location.longitude}&zoom=16&addressdetails=1&accept-language=ru"
            )
            val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7_000
                readTimeout = 7_000
                setRequestProperty("User-Agent", "WeatherApp Android weather app")
            }
            try {
                val status = connection.responseCode
                if (status == java.net.HttpURLConnection.HTTP_OK) {
                    val json = connection.inputStream.bufferedReader().use {
                        org.json.JSONObject(it.readText())
                    }
                    val address = json.optJSONObject("address")
                    if (address != null) {
                        fun first(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
                            address.optString(key).takeIf { it.isNotBlank() && it != "null" }
                                ?.trim()?.takeIf { it.isNotBlank() }
                        }
                        val district = first("suburb", "neighbourhood", "city_district", "quarter", "borough")
                        val city = first("city", "town", "village", "municipality")
                        val label = listOfNotNull(district, city).distinct()
                            .joinToString(", ").takeIf { it.isNotBlank() }
                        if (label != null) {
                            val country = address.optString("country_code")
                                .takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
                            WeatherDiagnostics.add("Фоновая геолокация: название места получено через Nominatim: $label.")
                            return label to country
                        }
                    }
                    WeatherDiagnostics.add("Фоновая геолокация: Nominatim не вернул название района/населённого пункта; пробуем Android Geocoder.")
                } else {
                    WeatherDiagnostics.add("Фоновая геолокация: Nominatim HTTP $status; пробуем Android Geocoder.")
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            WeatherDiagnostics.add("Фоновая геолокация: Nominatim недоступен (${e.javaClass.simpleName}); пробуем Android Geocoder.")
            Log.w(TAG, "Nominatim reverse geocoding недоступен: ${e.message}")
        }

        return try {
            if (!Geocoder.isPresent()) return null to null
            @Suppress("DEPRECATION")
            val addresses = Geocoder(applicationContext, Locale("ru"))
                .getFromLocation(location.latitude, location.longitude, 5)
            val chosen = addresses?.asSequence()?.mapNotNull { address ->
                // Не используем adminArea/subAdminArea: это часто округ или область,
                // а не конкретный район/населённый пункт.
                val district = address.subLocality?.takeIf { it.isNotBlank() }
                val city = address.locality?.takeIf { it.isNotBlank() }
                listOfNotNull(district, city).distinct().joinToString(", ")
                    .takeIf { it.isNotBlank() }
            }?.firstOrNull()
            if (chosen != null) {
                WeatherDiagnostics.add("Фоновая геолокация: название места получено через Android Geocoder: $chosen.")
            } else {
                WeatherDiagnostics.add("Фоновая геолокация: точное название места не найдено; сохраняем прежнее название.")
            }
            chosen to addresses?.firstOrNull()?.countryCode
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось определить название нового места: ${e.message}")
            WeatherDiagnostics.add("Фоновая геолокация: Android Geocoder не смог определить название; сохраняем прежнее.")
            null to null
        }
    }

    override suspend fun doWork(): Result {
        val context = applicationContext
        WeatherDiagnostics.initialize(context)
        WeatherDiagnostics.add("Фоновое обновление: старт задачи WorkManager; runAttemptCount=$runAttemptCount.")
        val prefs = context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
        val oldLat = java.lang.Double.longBitsToDouble(prefs.getLong("last_lat_bits", 0L))
        val oldLon = java.lang.Double.longBitsToDouble(prefs.getLong("last_lon_bits", 0L))
        val hasOldCoordinates = oldLat.isFinite() && oldLon.isFinite() && !(oldLat == 0.0 && oldLon == 0.0)
        if (!hasOldCoordinates) {
            Log.i(TAG, "Нет сохранённых координат; откройте приложение для первоначального определения места.")
            return Result.success()
        }

        return try {
            var lat = oldLat
            var lon = oldLon
            var country = prefs.getString("last_gps_country_code", null)
                ?: prefs.getString("last_country_code", null)
            var placeLabel: String? = null
            var geocodeLocation: Location? = null
            val foregroundGranted =
                context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val backgroundGranted = android.os.Build.VERSION.SDK_INT < 29 ||
                context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

            if (foregroundGranted && backgroundGranted) {
                val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val providers = manager.getProviders(true)
                val candidates = mutableListOf<Location>()
                for (provider in providers) {
                    try {
                        manager.getLastKnownLocation(provider)?.let { candidates.add(it) }
                    } catch (e: SecurityException) {
                        Log.w(TAG, "Нет доступа к lastKnownLocation/$provider", e)
                    }
                }
                // Разовый запрос, а не подписка на постоянные обновления GPS.
                for (provider in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
                    if (provider in providers) {
                        requestOneShotLocation(manager, provider)?.let { candidates.add(it) }
                    }
                }
                val now = System.currentTimeMillis()
                val current = candidates
                    .filter { now - it.time in 0..7_200_000L }
                    .maxByOrNull { it.time }
                if (current != null) {
                    geocodeLocation = current
                    val distance = FloatArray(1)
                    Location.distanceBetween(oldLat, oldLon, current.latitude, current.longitude, distance)
                    if (distance[0] >= MOVE_THRESHOLD_METERS) {
                        lat = current.latitude
                        lon = current.longitude
                        Log.i(TAG, "Обнаружено перемещение ${distance[0].toInt()} м; новый прогноз: $lat,$lon")
                    } else {
                        Log.i(TAG, "Местоположение не изменилось существенно: ${distance[0].toInt()} м; оставляем прежнюю точку.")
                    }
                } else {
                    Log.i(TAG, "Свежая геопозиция не получена; используем сохранённые координаты.")
                }
            } else {
                Log.w(TAG, "Нет разрешения «Разрешить всегда»; фоновая геолокация пропущена, используем сохранённое место.")
            }

            // Название района обновляем независимо от перемещения. Иначе виджет
            // может сохранять старый район, пока пользователь не откроет приложение.
            // Не чаще одного раза в час, чтобы не создавать лишние запросы к Nominatim.
            val geocodeNow = System.currentTimeMillis()
            val lastGeocodeAttempt = prefs.getLong(KEY_LAST_GPS_GEOCODE_ATTEMPT, 0L)
            if (geocodeNow - lastGeocodeAttempt >= GPS_GEOCODE_INTERVAL_MS) {
                val point = geocodeLocation ?: Location("saved-gps").apply {
                    latitude = lat
                    longitude = lon
                }
                WeatherDiagnostics.add("Фоновая геолокация: обновляем название района независимо от перемещения; lat=${point.latitude} lon=${point.longitude}.")
                val resolved = reverseGeocode(point)
                placeLabel = resolved.first
                resolved.second?.uppercase(Locale.ROOT)?.takeIf { it.matches(Regex("[A-Z]{2}")) }?.let {
                    country = it
                    prefs.edit().putString("last_gps_country_code", it).apply()
                }
                // Фиксируем и неудачные попытки, чтобы при сбое сервиса не обращаться к нему
                // при каждом повторном запуске фоновой задачи.
                prefs.edit().putLong(KEY_LAST_GPS_GEOCODE_ATTEMPT, geocodeNow).apply()
                if (placeLabel != null) {
                    WeatherDiagnostics.add("Фоновая геолокация: новое GPS-название района подготовлено: $placeLabel.")
                }
            } else {
                WeatherDiagnostics.add("Фоновая геолокация: название района ещё актуально; повторная проверка позже.")
            }

            WeatherDiagnostics.add("Фоновое обновление: начинаем загрузку прогноза по GPS; lat=$lat lon=$lon.")
            val forecast = WeatherApi.fetch(context, lat, lon, country)
            WeatherDiagnostics.add("Фоновое обновление: прогноз получен; source=${forecast.source}.")
            WeatherCache.save(context, "gps", forecast)
            WeatherDiagnostics.add("Фоновое обновление: прогноз сохранён в локальный GPS-кэш.")
            try {
                val current = WeatherApi.fetchCurrent(lat, lon)
                WeatherCurrentCache.save(context, "gps", current)
                WeatherDiagnostics.add("Фоновое обновление: фактическая GPS-температура сохранена; свежесть=${current.isFresh()}.")
            } catch (e: Exception) {
                WeatherDiagnostics.add("Фоновое обновление: WeatherAPI GPS недоступен; сохранённый результат/прогноз остаётся резервом: ${e.message}")
                Log.w(TAG, "Не удалось обновить фактическую GPS-температуру: ${e.message}")
            }
            if (lat != oldLat || lon != oldLon) {
                prefs.edit()
                    .putLong("last_lat_bits", java.lang.Double.doubleToRawLongBits(lat))
                    .putLong("last_lon_bits", java.lang.Double.doubleToRawLongBits(lon))
                    .putString("last_country_code", country)
                    .apply()
            }
            // Название GPS сохраняем отдельно от координат: оно должно обновляться
            // даже при перемещении меньше порога обновления прогноза.
            placeLabel?.let { label ->
                val previousLabel = prefs.getString("gps_location_label", null)
                if (label != previousLabel) {
                    prefs.edit()
                        .putString("last_location_label", label)
                        .putString("gps_location_label", label)
                        .apply()
                    WeatherDiagnostics.add("Фоновая геолокация: GPS-название обновлено «$previousLabel» → «$label»; виджет получит новое название.")
                } else {
                    WeatherDiagnostics.add("Фоновая геолокация: GPS-название не изменилось: «$label».")
                }
            }
            // Обновляем все избранные города независимо от того, открыто ли приложение.
            // Каждый город сохраняется в собственный кэш и не затрагивает GPS-кэш/виджет.
            val favoritePlaces = prefs.getStringSet("favorite_places", emptySet()).orEmpty().toList()
            WeatherDiagnostics.add("Фоновое обновление: найдено избранных городов=${favoritePlaces.size}.")
            if (Geocoder.isPresent()) {
                val geocoder = Geocoder(context, Locale("ru"))
                for (place in favoritePlaces) {
                    try {
                        val storedGps = prefs.getString("favorite_gps_coords:$place", null)?.split(",")
                        val gpsCoordinates = if (storedGps?.size == 2) {
                            runCatching { storedGps[0].toDouble() to storedGps[1].toDouble() }.getOrNull()
                        } else null
                        val address = if (gpsCoordinates == null) {
                            @Suppress("DEPRECATION")
                            geocoder.getFromLocationName(place, 1)?.firstOrNull()
                        } else null
                        if (gpsCoordinates == null && address == null) {
                            WeatherDiagnostics.add("Избранное «$place»: не удалось определить координаты; оставляем прежний кэш.")
                            continue
                        }
                        val favoriteLat = gpsCoordinates?.first ?: address!!.latitude
                        val favoriteLon = gpsCoordinates?.second ?: address!!.longitude
                        val favoriteCountry = (prefs.getString("favorite_gps_country:$place", null) ?: address?.countryCode)
                            ?.uppercase(Locale.ROOT)?.takeIf { it.matches(Regex("[A-Z]{2}")) }
                        val favoriteForecast = WeatherApi.fetch(context, favoriteLat, favoriteLon, favoriteCountry)
                        WeatherCache.save(context, "favorite:$place", favoriteForecast)
                        try {
                            val current = WeatherApi.fetchCurrent(favoriteLat, favoriteLon)
                            WeatherCurrentCache.save(context, "favorite:$place", current)
                            WeatherDiagnostics.add("Избранное «$place»: фактическая температура сохранена; свежесть=${current.isFresh()}.")
                        } catch (currentError: Exception) {
                            WeatherDiagnostics.add("Избранное «$place»: WeatherAPI недоступен; используем сохранённое значение/прогноз: ${currentError.message}")
                        }
                        WeatherDiagnostics.add("Избранное «$place»: прогноз обновлён; source=${favoriteForecast.source}.")
                    } catch (e: Exception) {
                        WeatherDiagnostics.add("Избранное «$place»: ошибка обновления ${e.javaClass.simpleName}: ${e.message ?: "без сообщения"}; прежний кэш сохранён.")
                        Log.w(TAG, "Не удалось обновить избранное «$place»: ${e.message}", e)
                    }
                }
            } else {
                WeatherDiagnostics.add("Фоновое обновление избранного пропущено: Geocoder недоступен.")
            }
            WeatherDiagnostics.add("Фоновое обновление: передаём обновлённый прогноз виджету.")
            WeatherWidgetProvider.updateAll(context)
            WeatherDiagnostics.add("Фоновое обновление завершено; перемещение=${lat != oldLat || lon != oldLon}; source=${forecast.source}.")
            Log.i(TAG, "Фоновый прогноз обновлён; перемещение=${lat != oldLat || lon != oldLon}; source=${forecast.source}")
            Result.success()
        } catch (e: Exception) {
            WeatherDiagnostics.add("ОШИБКА фонового обновления: ${e.javaClass.name}: ${e.message ?: "без сообщения"}; попытка=$runAttemptCount.")
            Log.w(TAG, "Фоновое обновление не удалось: ${e.message}", e)
            if (runAttemptCount < 3) Result.retry() else Result.success()
        }
    }

    companion object {
        private const val TAG = "WeatherRefreshWorker"
        private const val MOVE_THRESHOLD_METERS = 5_000f
        private const val KEY_LAST_GPS_GEOCODE_ATTEMPT = "last_gps_geocode_attempt_ms"
        private const val GPS_GEOCODE_INTERVAL_MS = 60 * 60 * 1000L
    }
}

object WeatherRefreshScheduler {
    private const val UNIQUE_WORK = "weather-hourly-refresh"
    private const val MANUAL_WORK = "weather-manual-refresh"

    fun refreshNow(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<WeatherRefreshWorker>()
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            MANUAL_WORK, ExistingWorkPolicy.KEEP, request
        )
    }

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
