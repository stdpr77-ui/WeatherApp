package ru.efimov.weather

import android.os.Bundle
import android.content.res.Configuration
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.Location
import android.location.LocationListener
import android.os.Looper
import android.location.Geocoder
import android.widget.Toast
import android.util.Log
import java.util.Locale
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val SkyBlue = Color(0xFF62AFCF)
private val Accent = Color(0xFF9B554B)
private val PageLight = Color(0xFFF0F1F2)

private fun cleanPlaceName(value: String?): String? {
    var text = value?.trim() ?: return null
    text = text.replace(Regex("[,;:，、]+(?=[\"»”])"), "")
    text = text.trimEnd { ch ->
        ch.isWhitespace() || ch == ',' || ch == ';' || ch == ':' ||
            ch == '，' || ch == '、' || ch == '\u200B' || ch == '\uFEFF'
    }
    return text.takeIf { it.isNotBlank() }
}

class MainActivity : ComponentActivity() {
    companion object {
        const val ACTION_OPEN_GPS_FROM_WIDGET = "ru.efimov.weather.OPEN_GPS_FROM_WIDGET"
    }

    var widgetGpsOpenRequest by mutableIntStateOf(0)
        private set

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_OPEN_GPS_FROM_WIDGET) widgetGpsOpenRequest++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val startupPrefs = getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
        val savedMode = startupPrefs.getString("theme_mode", "system") ?: "system"
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val startDark = when (savedMode) {
            "dark" -> true
            "light" -> false
            else -> systemDark
        }
        setTheme(if (startDark) R.style.AppTheme_Dark else R.style.AppTheme_Light)
        super.onCreate(savedInstanceState)
        if (intent?.action == ACTION_OPEN_GPS_FROM_WIDGET) widgetGpsOpenRequest = 1
        window.setBackgroundDrawableResource(if (startDark) R.color.splash_background_dark else R.color.splash_background_light)
        setContent { WeatherApp() }
    }
}

@Composable
private fun WeatherApp() {
    val context = LocalContext.current
    val activity = context as? MainActivity
    val prefs = remember { context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var selected by remember { mutableIntStateOf(1) }
    var themeMode by remember { mutableStateOf(prefs.getString("theme_mode", "system") ?: "system") }
    var widgetTone by remember { mutableIntStateOf(prefs.getInt("widget_background_tone", 200).coerceIn(0, 200)) }
    var locationLabel by remember { mutableStateOf(prefs.getString("last_location_label", null) ?: "Определяем местоположение…") }
    var gpsCountryCode by remember { mutableStateOf(prefs.getString("last_gps_country_code", null)) }
    var selectedCountryCode by remember { mutableStateOf(gpsCountryCode ?: prefs.getString("last_country_code", null)) }
    var selectedCoordinates by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var gpsCoordinates by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var gpsForecast by remember { mutableStateOf<WeatherForecast?>(null) }
    var gpsCurrent by remember { mutableStateOf(WeatherCurrentCache.load(context, "gps")) }
    val favoriteCurrents = remember {
        mutableStateMapOf<String, CurrentObservation>().apply {
            prefs.getStringSet("favorite_places", emptySet()).orEmpty().forEach { place ->
                WeatherCurrentCache.load(context, "favorite:$place")?.let { put(place, it) }
            }
        }
    }
    var gpsLocationLabel by remember { mutableStateOf(prefs.getString("last_location_label", null) ?: "Моё местоположение") }
    var activeFavorite by remember { mutableStateOf<String?>(null) }
    var skipNextForecastFetch by remember { mutableStateOf(false) }
    val favoriteForecasts = remember { mutableStateMapOf<String, WeatherForecast>() }
    var forecastRefreshToken by remember { mutableIntStateOf(0) }
    var forecast by remember { mutableStateOf<WeatherForecast?>(null) }
    var forecastLoading by remember { mutableStateOf(false) }
    var diagnosticRunning by remember { mutableStateOf(false) }
    var forecastError by remember { mutableStateOf<String?>(null) }
    var settingsOpen by remember { mutableStateOf(false) }
    var diagnosticsOpen by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var favoriteSearch by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<String>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var favorites by remember { mutableStateOf(prefs.getStringSet("favorite_places", emptySet())?.toList() ?: emptyList()) }
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    val dark = when (themeMode) { "light" -> false; "dark" -> true; else -> systemDark }
    val scheme = if (dark) darkColorScheme(
        primary = Color(0xFF8CCBE5), background = Color(0xFF000000),
        surface = Color(0xFF121212), surfaceVariant = Color(0xFF1C1C1C),
        onBackground = Color(0xFFF2F2F2), onSurface = Color(0xFFF2F2F2)
    ) else lightColorScheme(
        primary = SkyBlue, background = PageLight, surface = Color.White,
        onBackground = Color(0xFF30343A), onSurface = Color(0xFF30343A)
    )

    fun saveFavorites(items: List<String>) {
        favorites = items.distinct()
        prefs.edit().putStringSet("favorite_places", favorites.toSet()).apply()
    }

    // GPS может колебаться в радиусе 1 км. В этом случае сохраняем выбранную точку
    // прогноза и текущий forecast-кэш, не инициируя новый запрос к серверу.
    fun updatePhoneCoordinates(lat: Double, lon: Double, source: String) {
        val previous = selectedCoordinates
        if (previous != null) {
            val distance = FloatArray(1)
            Location.distanceBetween(previous.first, previous.second, lat, lon, distance)
            if (distance[0] < 1_000f) {
                WeatherDiagnostics.add(
                    "Геолокация: координаты от $source отличаются на ${distance[0].toInt()} м; " +
                        "порог 1000 м не достигнут. Оставляем прежние координаты и используем текущий кэш прогноза."
                )
                return
            }
        }
        WeatherDiagnostics.add("Геолокация: координаты от $source приняты; широта=$lat, долгота=$lon.")
        selectedCoordinates = lat to lon
        gpsCoordinates = lat to lon
        prefs.edit().putLong("last_lat_bits", java.lang.Double.doubleToRawLongBits(lat))
            .putLong("last_lon_bits", java.lang.Double.doubleToRawLongBits(lon)).apply()
    }

    suspend fun resolveCoordinates(lat: Double, lon: Double): Pair<String?, String?> = withContext(Dispatchers.IO) {
        // OpenStreetMap обычно знает район/микрорайон точнее системного Android Geocoder.
        try {
            val url = java.net.URL(
                "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=$lat&lon=$lon&zoom=16&addressdetails=1&accept-language=ru"
            )
            val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("User-Agent", "WeatherApp Android weather app")
            }
            val json = connection.inputStream.bufferedReader().use { org.json.JSONObject(it.readText()) }
            connection.disconnect()
            val address = json.optJSONObject("address")
            
            if (address != null) {
                fun first(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
                    cleanPlaceName(address.optString(key).takeIf { it.isNotBlank() && it != "null" })
                }
                val district = first("suburb", "neighbourhood", "city_district", "quarter", "borough")
                val city = first("city", "town", "village", "municipality")
                // Показываем полное название: конкретный населённый пункт/район
                // и административную территорию, если оба значения доступны.
                val result = listOfNotNull(district, city).distinct().joinToString(", ").takeIf { it.isNotBlank() }
                if (result != null) return@withContext result to address.optString("country_code").takeIf { it.isNotBlank() }?.uppercase(Locale.ROOT)
            }
        } catch (_: Exception) {
        }

        try {
            if (!Geocoder.isPresent()) return@withContext null to null
            @Suppress("DEPRECATION")
            val geocoderResults = Geocoder(context, Locale("ru")).getFromLocation(lat, lon, 5)
            val chosen = geocoderResults?.asSequence()?.mapNotNull { a ->
                val district = cleanPlaceName(a.subLocality)
                val city = cleanPlaceName(a.locality) ?: cleanPlaceName(a.adminArea)
                listOfNotNull(district, city).distinct().joinToString(", ").takeIf { it.isNotBlank() }
            }?.firstOrNull()
            chosen to geocoderResults?.firstOrNull()?.countryCode
        } catch (_: Exception) {
            null to null
        }
    }

    suspend fun geocodePlace(place: String): Location? = withContext(Dispatchers.IO) {
        try {
            if (!Geocoder.isPresent()) return@withContext null
            @Suppress("DEPRECATION")
            Geocoder(context, Locale.getDefault()).getFromLocationName(place, 1)?.firstOrNull()?.let { address ->
                Location("geocoder").apply { latitude = address.latitude; longitude = address.longitude }
            }
        } catch (_: Exception) { null }
    }

    suspend fun coordinatesForFavorite(place: String): Location? {
        val storedGps = prefs.getString("favorite_gps_coords:$place", null)?.split(",")
        if (storedGps?.size == 2) {
            return runCatching {
                Location("favorite").apply {
                    latitude = storedGps[0].toDouble()
                    longitude = storedGps[1].toDouble()
                }
            }.getOrNull()
        }
        return geocodePlace(place)
    }

    suspend fun findPlaces(query: String): List<String> = withContext(Dispatchers.IO) {
        try {
            if (!Geocoder.isPresent()) return@withContext emptyList()
            @Suppress("DEPRECATION")
            Geocoder(context, Locale.getDefault()).getFromLocationName(query, 8)
                ?.mapNotNull { a ->
                    val name = cleanPlaceName(a.locality ?: a.subAdminArea ?: a.subLocality ?: a.adminArea)
                    name?.let {
                        val region = cleanPlaceName(a.adminArea)
                        if (region != null && !region.equals(it, true)) "$it, $region" else it
                    }
                }?.distinct() ?: emptyList()
        } catch (_: Exception) { emptyList() }
    }

    @Suppress("DEPRECATION")
    suspend fun requestFreshLocation(
        manager: LocationManager,
        provider: String,
        timeoutMs: Long
    ): Location? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { continuation ->
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    Log.i("WeatherLocation", "Получены координаты от $provider; ageMs=${System.currentTimeMillis() - location.time}")
                    if (continuation.isActive) continuation.resume(location)
                    try { manager.removeUpdates(this) } catch (_: Exception) {}
                }
                @Deprecated("Deprecated in Android")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            try {
                Log.i("WeatherLocation", "Запрос координат: provider=$provider timeoutMs=$timeoutMs")
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                continuation.invokeOnCancellation {
                    try { manager.removeUpdates(listener) } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.e("WeatherLocation", "Не удалось запросить координаты через $provider", e)
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    suspend fun loadPhoneLocation() {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        Log.i("WeatherLocation", "Старт определения местоположения: fine=$fine coarse=$coarse")
        if (!fine && !coarse) {
            locationLabel = "Моё местоположение"
            forecastError = "Нет доступа к геолокации. Выберите населённый пункт во вкладке «Избранное»."
            Log.w("WeatherLocation", "Нет разрешения на геолокацию; запрос прогноза по координатам невозможен")
            return
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val cached = try {
            manager.getProviders(true).mapNotNull { provider ->
                try { manager.getLastKnownLocation(provider) } catch (e: Exception) {
                    Log.w("WeatherLocation", "Не удалось получить lastKnown для $provider", e)
                    null
                }
            }.maxByOrNull { it.time }
        } catch (e: Exception) {
            Log.e("WeatherLocation", "Ошибка чтения последнего местоположения", e)
            null
        }

        // Не ждём reverse-geocoding: если Android уже знает координаты, прогноз запрашивается сразу.
        if (cached != null) {
            Log.i("WeatherLocation", "Используем сохранённые координаты сразу; provider=${cached.provider}, ageMs=${System.currentTimeMillis() - cached.time}")
            updatePhoneCoordinates(cached.latitude, cached.longitude, "кэш Android")
            forecastError = null
        } else {
            Log.i("WeatherLocation", "Сохранённых координат нет; запрашиваем актуальные")
        }

        try {
            val networkEnabled = try { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
            val gpsEnabled = fine && try { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
            Log.i("WeatherLocation", "Провайдеры: networkEnabled=$networkEnabled gpsEnabled=$gpsEnabled")
            val networkTask = if (networkEnabled) scope.async {
                requestFreshLocation(manager, LocationManager.NETWORK_PROVIDER, 4500L)
            } else null
            val gpsTask = if (gpsEnabled) scope.async {
                requestFreshLocation(manager, LocationManager.GPS_PROVIDER, 5500L)
            } else null

            val networkLocation = networkTask?.await()
            val gpsLocation = gpsTask?.await()
            val bestLocation = listOfNotNull(cached, networkLocation, gpsLocation)
                .maxByOrNull { it.time }

            if (bestLocation != null) {
                Log.i("WeatherLocation", "Выбраны координаты: provider=${bestLocation.provider}, ageMs=${System.currentTimeMillis() - bestLocation.time}")
                // Сначала запускаем прогноз; определение названия места не должно задерживать API.
                updatePhoneCoordinates(bestLocation.latitude, bestLocation.longitude, "актуальный ${bestLocation.provider}")
                forecastError = null
                val resolved = withTimeoutOrNull(8000L) {
                    resolveCoordinates(bestLocation.latitude, bestLocation.longitude)
                }
                val cleanedName = cleanPlaceName(resolved?.first)
                resolved?.second?.uppercase(Locale.ROOT)?.takeIf { it.matches(Regex("[A-Z]{2}")) }?.let { code ->
                    gpsCountryCode = code
                    prefs.edit().putString("last_gps_country_code", code).apply()
                    if (code != selectedCountryCode) {
                        selectedCountryCode = code
                        prefs.edit().putString("last_country_code", code).apply()
                        forecastRefreshToken++
                    }
                }
                locationLabel = cleanedName ?: "Моё местоположение"
                gpsLocationLabel = locationLabel
                prefs.edit()
                    .putString("last_location_label", locationLabel)
                    .putString("gps_location_label", locationLabel)
                    .apply()
                WeatherDiagnostics.add("Геолокация: сохранено GPS-название для виджета «$locationLabel»; обновляем виджет.")
                WeatherWidgetProvider.updateAll(context)
                Log.i("WeatherLocation", "Определение названия завершено: ${locationLabel}")
            } else {
                locationLabel = "Моё местоположение"
                gpsLocationLabel = locationLabel
                prefs.edit().putString("gps_location_label", locationLabel).apply()
                WeatherWidgetProvider.updateAll(context)
                forecastError = "Не удалось определить координаты. Разрешите геолокацию или выберите город во вкладке «Избранное»."
                Log.e("WeatherLocation", "Координаты не получены: cached=null, networkEnabled=$networkEnabled, gpsEnabled=$gpsEnabled")
                Toast.makeText(context, "Не удалось получить координаты. Выберите город во вкладке «Избранное».", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e("WeatherLocation", "Ошибка при определении местоположения", e)
            if (locationLabel == "Определяем местоположение…") locationLabel = "Моё местоположение"
            if (selectedCoordinates == null) {
                forecastError = "Ошибка геолокации: ${e.message ?: e.javaClass.simpleName}. Выберите город во вкладке «Избранное»."
            }
            Toast.makeText(context, "Не удалось обновить местоположение телефона.", Toast.LENGTH_LONG).show()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) {
            Log.i("WeatherLocation", "Пользователь выдал разрешение на геолокацию")
            scope.launch { loadPhoneLocation() }
        } else {
            Log.w("WeatherLocation", "Пользователь не выдал разрешение на геолокацию")
            forecastError = "Нет доступа к геолокации. Откройте «Избранное» и выберите город вручную."
            Toast.makeText(context, "Разрешите доступ к местоположению или выберите город вручную.", Toast.LENGTH_LONG).show()
        }
    }
    fun requestPhoneLocation() {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) scope.launch { loadPhoneLocation() }
        else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    DisposableEffect(context) {
        WeatherDiagnostics.initialize(context)
        NetworkDiagnostics.start(context)
        onDispose { NetworkDiagnostics.stop() }
    }

    LaunchedEffect(activity?.widgetGpsOpenRequest) {
        if ((activity?.widgetGpsOpenRequest ?: 0) > 0) {
            WeatherDiagnostics.add("Виджет: открытие приложения с принудительным переходом на актуальное GPS-местоположение.")
            activeFavorite = null
            selected = 1
            selectedCoordinates = gpsCoordinates
            forecast = gpsForecast ?: WeatherCache.load(context, "gps")
            locationLabel = gpsLocationLabel
            selectedCountryCode = gpsCountryCode ?: prefs.getString("last_gps_country_code", null)
            forecastError = null
            skipNextForecastFetch = false
            requestPhoneLocation()
        }
    }

    LaunchedEffect(Unit) {
        // При каждом запуске начинаем с главной и GPS, а не с ранее открытого избранного места.
        activeFavorite = null
        selected = 1
        selectedCoordinates = null
        forecast = gpsForecast ?: WeatherCache.load(context, "gps")
        locationLabel = gpsLocationLabel
        selectedCountryCode = gpsCountryCode ?: prefs.getString("last_gps_country_code", null)
        forecastError = null
        WeatherRefreshScheduler.ensure(context)
        WeatherWidgetProvider.updateAll(context)
        requestPhoneLocation()
    }

    LaunchedEffect(selectedCoordinates, forecastRefreshToken) {
        if (skipNextForecastFetch) { skipNextForecastFetch = false; refreshing = false; return@LaunchedEffect }
        val coordinates = selectedCoordinates
        if (coordinates != null) {
            val (lat, lon) = coordinates
            // Ждём, пока Android закончит серию близких GPS-уточнений.
            delay(1_200L)
            if (selectedCoordinates != coordinates) {
                WeatherDiagnostics.add("Загрузка отложена: за время стабилизации GPS координаты снова изменились.")
                return@LaunchedEffect
            }

            if (forecast == null) {
                val cacheKey = activeFavorite?.let { "favorite:$it" } ?: "gps"
                WeatherCache.load(context, cacheKey)?.let { cached ->
                    forecast = cached
                    if (activeFavorite != null) favoriteForecasts[activeFavorite!!] = cached else gpsForecast = cached
                    WeatherDiagnostics.add("Показан сохранённый прогноз из локального кэша до сетевого обновления.")
                }
            }
            WeatherDiagnostics.add("Запуск загрузки прогноза для стабильных координат: широта=$lat, долгота=$lon")
            NetworkDiagnostics.logCurrent(context, "непосредственно перед запросом прогноза")
            Log.i("WeatherForecast", "Запуск загрузки прогноза: lat=$lat lon=$lon country=${selectedCountryCode ?: "не определена"}")
            forecastLoading = true
            forecastError = null
            try {
                var loaded: WeatherForecast? = null
                var lastError: Exception? = null
                var attemptsUsed = 0
                for (attempt in 1..3) {
                    attemptsUsed = attempt
                    try {
                        WeatherDiagnostics.add("Попытка загрузки прогноза: $attempt из 3.")
                        loaded = WeatherApi.fetch(context, lat, lon, selectedCountryCode)
                        lastError = null
                        break
                    } catch (e: IOException) {
                        // HTTP 4xx — ошибка параметров/запроса; повтор с теми же данными бесполезен.
                        lastError = e
                        if (e.message?.startsWith("HTTP 4") == true) {
                            WeatherDiagnostics.add("ПОВТОР НЕ ВЫПОЛНЯЕТСЯ: сервер вернул клиентскую ошибку ${e.message}.")
                            break
                        }
                        // Сетевые ошибки и временные HTTP-ошибки повторяем ограниченно.
                        if (attempt == 3) break
                        val waitMs = 1_500L * attempt
                        WeatherDiagnostics.add("СЕТЕВАЯ ОШИБКА: ${e.javaClass.simpleName}: ${e.message ?: "без сообщения"}. Повтор через ${waitMs} мс; попытка $attempt из 3.")
                        delay(waitMs)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        // Real parent cancellation (coordinates changed / screen closed).
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                        val networkChanged = (e.message + " " + e.cause?.message).contains("ERR_NETWORK_CHANGED", ignoreCase = true)
                        if (!networkChanged || attempt == 3) break
                        val waitMs = 1_500L * attempt
                        WeatherDiagnostics.add("Сеть изменилась во время запроса (ERR_NETWORK_CHANGED). Повтор через ${waitMs} мс; попытка $attempt из 3.")
                        delay(waitMs)
                    }
                }
                val successfulForecast = loaded
                if (successfulForecast != null) {
                    forecast = successfulForecast
                    val favoriteName = activeFavorite
                    if (favoriteName != null) {
                        favoriteForecasts[favoriteName] = successfulForecast
                        WeatherCache.save(context, "favorite:$favoriteName", successfulForecast)
                    } else if (selectedCoordinates == gpsCoordinates) {
                        gpsForecast = successfulForecast
                        WeatherCache.save(context, "gps", successfulForecast)
                        WeatherWidgetProvider.updateAll(context)
                    }
                    WeatherDiagnostics.add("ИТОГ: прогноз успешно загружен. Число попыток: $attemptsUsed.")
                    Log.i("WeatherForecast", "Прогноз загружен: fields=${successfulForecast.fields.size}, source=${successfulForecast.source}")
                } else {
                    val e = lastError ?: IOException("Не удалось загрузить прогноз")
                    forecastError = e.message ?: "Не удалось загрузить прогноз"
                    WeatherDiagnostics.add("ИТОГ: прогноз не загружен после 3 попыток. " + e.javaClass.simpleName + ": " + (e.message ?: "причина не указана"))
                    Log.e("WeatherForecast", "Ошибка OkHttp-запроса: ${e.javaClass.name}: ${e.message}", e)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                WeatherDiagnostics.add("Запрос отменён приложением: координаты действительно изменились или экран/задача был закрыт.")
                Log.i("WeatherForecast", "Предыдущий запрос прогноза отменён")
                throw e
            } finally {
                forecastLoading = false
                refreshing = false
            }
        } else {
            refreshing = false
            Log.w("WeatherForecast", "Загрузка не запущена: координаты отсутствуют")
        }
    }

    LaunchedEffect(selectedCoordinates, activeFavorite, forecastRefreshToken) {
        val favoriteName = activeFavorite
        val coordinates = if (favoriteName != null) {
            val favoriteLocation = coordinatesForFavorite(favoriteName) ?: return@LaunchedEffect
            favoriteLocation.latitude to favoriteLocation.longitude
        } else {
            selectedCoordinates ?: return@LaunchedEffect
        }
        val (lat, lon) = coordinates
        val cacheKey = favoriteName?.let { "favorite:$it" } ?: "gps"
        WeatherCurrentCache.load(context, cacheKey)?.let { cached ->
            if (favoriteName != null) favoriteCurrents[favoriteName] = cached else gpsCurrent = cached
        }
        try {
            val current = WeatherApi.fetchCurrent(lat, lon)
            WeatherCurrentCache.save(context, cacheKey, current)
            if (favoriteName != null) {
                favoriteCurrents[favoriteName] = current
            } else {
                gpsCurrent = current
                WeatherWidgetProvider.updateAll(context)
            }
            WeatherDiagnostics.add("Текущая температура обновлена из WeatherAPI для ${favoriteName ?: "GPS"}; свежесть=${current.isFresh()}.")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            WeatherDiagnostics.add("WeatherAPI current недоступен для ${favoriteName ?: "GPS"}; используем ICON-RU/ECMWF: ${e.message}")
            Log.w("WeatherCurrent", "Не удалось получить фактическую температуру: ${e.message}")
        }
    }

    LaunchedEffect(favorites) {
        // Заполняем температуры в списке избранного в фоне; активный экран и GPS не переключаем.
        for (place in favorites) {
            val cachedCurrent = favoriteCurrents[place]
                ?: WeatherCurrentCache.load(context, "favorite:$place")
            if (cachedCurrent != null) favoriteCurrents[place] = cachedCurrent
            if (cachedCurrent == null || !cachedCurrent.isFresh()) {
                try {
                    val currentCoords = coordinatesForFavorite(place)
                    if (currentCoords != null) {
                        val current = WeatherApi.fetchCurrent(currentCoords.latitude, currentCoords.longitude)
                        WeatherCurrentCache.save(context, "favorite:$place", current)
                        favoriteCurrents[place] = current
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("WeatherFavorites", "Не удалось обновить фактическую температуру для «$place»: ${e.message}")
                }
            }
            if (favoriteForecasts[place] == null) {
                WeatherCache.load(context, "favorite:$place")?.let { favoriteForecasts[place] = it }
            }
            if (favoriteForecasts[place] != null) continue
            try {
                val coords = coordinatesForFavorite(place) ?: continue
                val country = withTimeoutOrNull(8000L) { resolveCoordinates(coords.latitude, coords.longitude) }?.second
                val result = WeatherApi.fetch(context, coords.latitude, coords.longitude, country)
                favoriteForecasts[place] = result
                WeatherCache.save(context, "favorite:$place", result)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("WeatherFavorites", "Не удалось обновить температуру для «" + place + "»: " + e.message)
            }
        }
    }

    LaunchedEffect(favoriteSearch) {
        val query = favoriteSearch.trim()
        if (query.length < 2) {
            searchResults = emptyList()
            searching = false
        } else {
            delay(350)
            searching = true
            searchResults = findPlaces(query)
            searching = false
        }
    }

    MaterialTheme(colorScheme = scheme) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(selected = selected == 0, onClick = { selected = 0 },
                        icon = { Text("▥", fontSize = 21.sp) }, label = { Text("Графики") })
                    NavigationBarItem(selected = selected == 1, onClick = {
                        if (selected != 1) {
                            activeFavorite = null
                            if (gpsCoordinates != null) {
                                selectedCoordinates = gpsCoordinates
                                skipNextForecastFetch = true
                                forecast = gpsForecast
                                locationLabel = gpsLocationLabel
                                selectedCountryCode = gpsCountryCode ?: prefs.getString("last_gps_country_code", null)
                                forecastError = null
                                selected = 1
                            } else { selected = 1; requestPhoneLocation() }
                        }
                    },
                        icon = { Text("⌂", fontSize = 23.sp) }, label = { Text("Главная") })
                    NavigationBarItem(selected = selected == 2, onClick = { selected = 2 },
                        icon = { Text("☆", fontSize = 22.sp) }, label = { Text("Избранное") })
                }
            }
        ) { padding ->
            when (selected) {
                1 -> HomeScreen(
                    Modifier.padding(padding), locationLabel = locationLabel,
                    isRefreshing = refreshing,
                    onRefresh = {
                        if (!refreshing) {
                            refreshing = true
                            forecastRefreshToken++
                            if (selectedCoordinates == null) refreshing = false
                        }
                    },
                    onSettingsClick = { settingsOpen = true },
                    onLocationClick = { selected = 2 },
                    onDiagnosticsClick = { diagnosticsOpen = true },
                    forecast = forecast,
                    currentObservation = gpsCurrent,
                    forecastLoading = forecastLoading,
                    forecastError = forecastError,
                    isCurrentLocationFavorite = gpsLocationLabel in favorites || (gpsLocationLabel + " · GPS") in favorites,
                    onAddCurrentLocation = {
                        val coordinates = gpsCoordinates ?: selectedCoordinates
                        if (coordinates != null) {
                            val baseName = cleanPlaceName(gpsLocationLabel) ?: cleanPlaceName(locationLabel) ?: "Моё местоположение"
                            val place = if (baseName in favorites) "$baseName · GPS" else baseName
                            if (place !in favorites) {
                                prefs.edit()
                                    .putString("favorite_gps_coords:$place", "${coordinates.first},${coordinates.second}")
                                    .putString("favorite_gps_country:$place", gpsCountryCode ?: selectedCountryCode)
                                    .apply()
                                saveFavorites(favorites + place)
                                gpsForecast?.let {
                                    favoriteForecasts[place] = it
                                    WeatherCache.save(context, "favorite:$place", it)
                                }
                                Toast.makeText(context, "Добавлено в избранное: $place", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Toast.makeText(context, "Сначала дождитесь определения местоположения", Toast.LENGTH_SHORT).show()
                        }
                    }
                )
                0 -> GraphsScreen(Modifier.padding(padding), forecast)
                else -> FavoritesScreen(
                    modifier = Modifier.padding(padding),
                    query = favoriteSearch,
                    onQueryChange = { favoriteSearch = it },
                    results = searchResults,
                    searching = searching,
                    favorites = favorites,
                    onAdd = { place ->
                        saveFavorites(favorites + place)
                        favoriteSearch = ""
                        searchResults = emptyList()
                    },
                    activeFavorite = activeFavorite,
                    activeForecasts = favoriteForecasts,
                    activeCurrents = favoriteCurrents,
                    onCloseDetail = { activeFavorite = null },
                    onSwipe = { delta ->
                        val current = favorites.indexOf(activeFavorite)
                        val next = (current + delta).coerceIn(0, favorites.lastIndex)
                        if (next != current && next >= 0) {
                            val place = favorites[next]
                            activeFavorite = place
                            scope.launch {
                                val coords = coordinatesForFavorite(place)
                                if (coords != null) {
                                    val resolved = withTimeoutOrNull(8000L) { resolveCoordinates(coords.latitude, coords.longitude) }
                                    selectedCountryCode = resolved?.second?.uppercase(Locale.ROOT)
                                    selectedCoordinates = coords.latitude to coords.longitude
                                    if (favoriteForecasts[place] != null) skipNextForecastFetch = true
                                    forecast = favoriteForecasts[place]
                                    forecastRefreshToken++
                                }
                            }
                        }
                    },
                    onSelect = { place ->
                        if (gpsCoordinates == null && selectedCoordinates != null && activeFavorite == null) {
                            gpsCoordinates = selectedCoordinates; gpsForecast = forecast; gpsLocationLabel = locationLabel
                        }
                        activeFavorite = place
                        locationLabel = place
                        prefs.edit().putString("last_location_label", place).apply()
                        scope.launch {
                            val coords = coordinatesForFavorite(place)
                            if (coords != null) {
                                Log.i("WeatherLocation", "Выбрано сохранённое место «$place»: lat=${coords.latitude} lon=${coords.longitude}")
                                val resolved = withTimeoutOrNull(8000L) { resolveCoordinates(coords.latitude, coords.longitude) }
                                selectedCountryCode = resolved?.second?.uppercase(Locale.ROOT)
                                prefs.edit().putString("last_country_code", selectedCountryCode).apply()
                                selectedCoordinates = coords.latitude to coords.longitude
                                if (favoriteForecasts[place] != null) skipNextForecastFetch = true
                                forecast = favoriteForecasts[place]
                                forecastRefreshToken++
                                forecastError = null
                            } else {
                                Log.e("WeatherLocation", "Не удалось геокодировать выбранное место «$place»")
                                forecastError = "Не удалось определить координаты места «$place». Попробуйте другое название."
                                Toast.makeText(context, "Не удалось определить координаты этого места", Toast.LENGTH_LONG).show()
                            }
                        }
                    },
                    onRename = { old, new -> saveFavorites(favorites.map { if (it == old) new else it }) },
                    onDelete = { place -> saveFavorites(favorites - place) },
                    onUseGps = {
                        // Явный возврат к GPS должен переключить даже если телефон рядом с избранным городом.
                        activeFavorite = null
                        selectedCoordinates = null
                        selectedCountryCode = gpsCountryCode ?: prefs.getString("last_gps_country_code", null)
                        locationLabel = "Определяем местоположение…"
                        selected = 1
                        requestPhoneLocation()
                    }
                )
            }
        }
        if (diagnosticsOpen) DiagnosticsDialog(
            running = diagnosticRunning,
            onDismiss = { diagnosticsOpen = false },
            onCaptureRetry = {
                val coordinates = selectedCoordinates
                if (coordinates == null) {
                    WeatherDiagnostics.add("ДИАГНОСТИЧЕСКИЙ ЗАПРОС НЕ ЗАПУЩЕН: координаты отсутствуют.")
                } else if (diagnosticRunning || forecastLoading) {
                    WeatherDiagnostics.add("ДИАГНОСТИЧЕСКИЙ ЗАПРОС ПРОПУЩЕН: другой запрос уже выполняется.")
                } else {
                    diagnosticRunning = true
                    diagnosticsOpen = false
                    scope.launch {
                        forecastLoading = true
                        forecastError = null
                        NetworkDiagnostics.logCurrent(context, "перед диагностическим запросом OkHttp")
                        WeatherDiagnostics.add("ДИАГНОСТИКА: повторяем реальный запрос прогноза через тот же OkHttp-клиент.")
                        try {
                            val result = WeatherApi.fetch(context, coordinates.first, coordinates.second, selectedCountryCode ?: gpsCountryCode)
                            forecast = result
                            WeatherDiagnostics.add("ДИАГНОСТИКА: прогноз успешно получен через OkHttp.")
                        } catch (e: Exception) {
                            forecastError = e.message ?: e.javaClass.simpleName
                            WeatherDiagnostics.add("ДИАГНОСТИКА: ошибка ${e.javaClass.name}: ${e.message ?: "без сообщения"}")
                        } finally {
                            forecastLoading = false
                            diagnosticRunning = false
                            diagnosticsOpen = true
                        }
                    }
                }
            },
            onRunOkHttpTls12 = {
                val coordinates = selectedCoordinates
                if (coordinates == null) {
                    WeatherDiagnostics.add("ТЕСТ HTTP НЕ ЗАПУЩЕН: координаты отсутствуют.")
                } else if (diagnosticRunning || forecastLoading) {
                    WeatherDiagnostics.add("ТЕСТ HTTP ПРОПУЩЕН: другой запрос уже выполняется.")
                } else {
                    diagnosticRunning = true
                    scope.launch {
                        try {
                            NetworkDiagnostics.logCurrent(context, "перед тестом общего OkHttp")
                            withContext(Dispatchers.IO) {
                                WeatherApi.diagnosticHttp(coordinates.first, coordinates.second, selectedCountryCode ?: gpsCountryCode)
                            }
                        } finally {
                            diagnosticRunning = false
                        }
                    }
                }
            }
        )
        if (settingsOpen) AlertDialog(
            onDismissRequest = { settingsOpen = false }, title = { Text("Настройки") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Оформление", fontWeight = FontWeight.SemiBold)
                    Text("Фон виджета", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
                    Text(
                        when {
                            widgetTone < 5 -> "Белый"
                            widgetTone > 195 -> "Чёрный"
                            widgetTone in 95..105 -> "Прозрачный"
                            widgetTone < 100 -> "Светлый"
                            else -> "Тёмный"
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .7f)
                    )
                    Slider(
                        value = widgetTone.toFloat(),
                        onValueChange = { value ->
                            widgetTone = value.roundToInt()
                            prefs.edit().putInt("widget_background_tone", widgetTone).apply()
                            WeatherWidgetProvider.updateAll(context)
                        },
                        valueRange = 0f..200f,
                        steps = 0
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Белый", fontSize = 11.sp)
                        Text("Прозрачный", fontSize = 11.sp)
                        Text("Чёрный", fontSize = 11.sp)
                    }
                    Text("Фоновое местоположение", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
                    Text(
                        "Чтобы виджет сам переключался на другой город, разрешите приложению доступ к местоположению «Всегда». Проверка выполняется примерно раз в час одним коротким запросом, без постоянного отслеживания.",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .7f)
                    )
                    TextButton(onClick = {
                        val intent = android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    }) { Text("Настроить разрешение") }
                    listOf("system" to "Как в системе", "light" to "Светлая", "dark" to "Тёмная").forEach { option ->
                        Row(Modifier.fillMaxWidth().clickable {
                            themeMode = option.first; prefs.edit().putString("theme_mode", option.first).apply()
                        }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = themeMode == option.first, onClick = {
                                themeMode = option.first; prefs.edit().putString("theme_mode", option.first).apply()
                            })
                            Text(option.second)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { settingsOpen = false }) { Text("Готово") } }
        )

    }
}


@Composable
private fun DiagnosticsDialog(running: Boolean, onDismiss: () -> Unit, onCaptureRetry: () -> Unit, onRunOkHttpTls12: () -> Unit) {
    val scroll = rememberScrollState()
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.90f), shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Text("Диагностика соединения и виджета", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("Журнал сохраняется между запусками приложения. Здесь фиксируются DNS, TCP, TLS, загрузка прогноза, создание и обновление виджета, RemoteViews и ошибки Android.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .7f), modifier = Modifier.padding(top = 5.dp, bottom = 8.dp))
                HorizontalDivider()
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).padding(vertical = 8.dp)) {
                    if (WeatherDiagnostics.entries.isEmpty()) Text("Событий пока нет. Обновите прогноз и откройте журнал снова.")
                    else WeatherDiagnostics.entries.forEach { line -> Text(line, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(vertical = 2.dp)) }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !running, onClick = onCaptureRetry) { Text(if (running) "Запрос выполняется…" else "Повторить прогноз с журналом") }
                    TextButton(enabled = !running, onClick = onRunOkHttpTls12) { Text("Отдельный тест HTTP") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = {
                        val logText = WeatherDiagnostics.snapshot()
                        if (logText.isNotBlank()) {
                            clipboardManager.setText(AnnotatedString(logText))
                            Toast.makeText(context, "Логи скопированы: ${WeatherDiagnostics.entries.size} строк", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Журнал пуст", Toast.LENGTH_SHORT).show()
                        }
                    }) { Text("Копировать логи") }
                    TextButton(onClick = { WeatherDiagnostics.clear() }) { Text("Очистить") }
                    TextButton(onClick = onDismiss) { Text("Закрыть") }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun FavoritesScreen(
    modifier: Modifier = Modifier,
    query: String,
    onQueryChange: (String) -> Unit,
    results: List<String>,
    searching: Boolean,
    favorites: List<String>,
    onAdd: (String) -> Unit,
    onSelect: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onUseGps: () -> Unit,
    activeFavorite: String?,
    activeForecasts: Map<String, WeatherForecast>,
    activeCurrents: Map<String, CurrentObservation>,
    onCloseDetail: () -> Unit,
    onSwipe: (Int) -> Unit
) {
    var editingPlace by remember { mutableStateOf<String?>(null) }
    var editedName by remember { mutableStateOf("") }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (activeFavorite != null) {
            val cached = activeForecasts[activeFavorite]
            var dragTotal by remember(activeFavorite) { mutableFloatStateOf(0f) }
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onCloseDetail) { Text("К списку городов") }
                Spacer(Modifier.weight(1f))
                Text(
                    "${(favorites.indexOf(activeFavorite) + 1).coerceAtLeast(1)} из ${favorites.size}",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f)
                )
            }
            Column(
                Modifier.weight(1f).fillMaxWidth()
                    .pointerInput(activeFavorite, favorites) {
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { _, amount -> dragTotal += amount },
                            onDragEnd = {
                                if (dragTotal < -55f) onSwipe(1)
                                else if (dragTotal > 55f) onSwipe(-1)
                                dragTotal = 0f
                            },
                            onDragCancel = { dragTotal = 0f }
                        )
                    }
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(activeFavorite, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                CurrentWeatherCard(cached, cached == null, null, currentObservation = activeCurrents[activeFavorite])
                HourlyForecastCard(cached, loading = cached == null)
                SectionCard(title = "Прогноз на 10 дней") {
                    DailyForecastStrip(cached, loading = cached == null)
                }
                Text(
                    "Смахните влево или вправо для другого города",
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f)
                )
            }
        } else {
            Text("Избранные населённые пункты", Modifier.padding(top = 6.dp, bottom = 10.dp),
                fontSize = 21.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = query, onValueChange = onQueryChange, modifier = Modifier.fillMaxWidth(),
                singleLine = true, label = { Text("Найти населённый пункт") },
                placeholder = { Text("Начните вводить название…") },
                leadingIcon = { Icon(Icons.Default.LocationOn, contentDescription = null) }
            )
            Text("Подсказки из базы геокодера появятся автоматически после ввода двух букв.",
                Modifier.padding(top = 5.dp, bottom = 8.dp), fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .62f))
            if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (results.isNotEmpty()) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column {
                        results.forEach { place ->
                            Row(Modifier.fillMaxWidth().clickable { onAdd(place) }.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(place, Modifier.weight(1f))
                                TextButton(onClick = { onAdd(place) }) { Text("Добавить") }
                            }
                        }
                    }
                }
            } else if (query.trim().length >= 2 && !searching) {
                Text("Ничего не найдено. Попробуйте уточнить название.", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Сохранённые места", Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text("${favorites.size}", color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
            }
            if (favorites.isEmpty()) {
                Text("Пока здесь пусто. Найдите город или населённый пункт выше и добавьте его в избранное.",
                    Modifier.padding(top = 12.dp), fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
            } else {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    favorites.forEach { place ->
                        var swipeOffset by remember(place) { mutableFloatStateOf(0f) }
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        Box(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = { onDelete(place) },
                                    modifier = Modifier.width(104.dp).height(66.dp),
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                                ) { Text("Удалить", fontWeight = FontWeight.Bold) }
                            }
                            Card(
                                modifier = Modifier.fillMaxWidth()
                                    .border(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = .18f), RoundedCornerShape(12.dp))
                                    .graphicsLayer { translationX = swipeOffset }
                                    .pointerInput(place) {
                                        detectHorizontalDragGestures(
                                            onHorizontalDrag = { _, amount ->
                                                val limit = with(density) { 104.dp.toPx() }
                                                swipeOffset = (swipeOffset + amount).coerceIn(-limit, 0f)
                                            },
                                            onDragEnd = {
                                                val threshold = with(density) { 52.dp.toPx() }
                                                swipeOffset = if (swipeOffset < -threshold) -with(density) { 104.dp.toPx() } else 0f
                                            },
                                            onDragCancel = { swipeOffset = 0f }
                                        )
                                    },
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().clickable { onSelect(place) }
                                        .padding(horizontal = 16.dp, vertical = 19.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        place,
                                        modifier = Modifier.weight(1f),
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1
                                    )
                                    Text(
                                        activeCurrents[place]?.takeIf { it.isFresh() }?.let { it.temperatureC.roundToInt().toString() + "°" }
                                            ?: activeForecasts[place]?.atNearest("temperature_2m")?.let { it.value.roundToInt().toString() + "°" } ?: "—°",
                                        fontSize = 32.sp,
                                        fontWeight = FontWeight.Light,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.End
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedButton(onClick = onUseGps, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.LocationOn, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Вернуться к местоположению телефона")
            }
            Spacer(Modifier.height(12.dp))
        }
    }
    if (editingPlace != null) {
        AlertDialog(
            onDismissRequest = { editingPlace = null },
            title = { Text("Изменить название") },
            text = { OutlinedTextField(value = editedName, onValueChange = { editedName = it },
                singleLine = true, label = { Text("Название") }) },
            confirmButton = {
                TextButton(onClick = {
                    val old = editingPlace
                    val new = editedName.trim()
                    if (old != null && new.isNotBlank()) onRename(old, new)
                    editingPlace = null
                }, enabled = editedName.isNotBlank()) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { editingPlace = null }) { Text("Отмена") } }
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
private fun HomeScreen(
    modifier: Modifier = Modifier,
    locationLabel: String,
    isCurrentLocationFavorite: Boolean = false,
    onAddCurrentLocation: () -> Unit = {},
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onSettingsClick: () -> Unit,
    onLocationClick: () -> Unit,
    onDiagnosticsClick: () -> Unit,
    forecast: WeatherForecast?,
    currentObservation: CurrentObservation? = null,
    forecastLoading: Boolean,
    forecastError: String?
) {
    val homeScrollState = rememberScrollState()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val refreshThresholdPx = with(density) { 72.dp.toPx() }
    val pullDistance = remember { floatArrayOf(0f) }
    val refreshConnection = remember(homeScrollState, refreshThresholdPx, isRefreshing, onRefresh) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (isRefreshing) return Offset.Zero
                if (available.y > 0f && homeScrollState.value == 0) {
                    val consumed = minOf(available.y, refreshThresholdPx - pullDistance[0])
                    if (consumed > 0f) {
                        pullDistance[0] += consumed
                        return Offset(0f, consumed)
                    }
                } else if (available.y < 0f && pullDistance[0] > 0f) {
                    val consumed = minOf(-available.y, pullDistance[0])
                    pullDistance[0] -= consumed
                    return Offset(0f, -consumed)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val shouldRefresh = pullDistance[0] >= refreshThresholdPx
                pullDistance[0] = 0f
                if (shouldRefresh && !isRefreshing) {
                    onRefresh()
                    return Velocity(0f, available.y)
                }
                return Velocity.Zero
            }
        }
    }
    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = onSettingsClick) { Icon(Icons.Default.Settings, "Настройки") }
            Text(
                cleanPlaceName(locationLabel) ?: "Моё местоположение",
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp).combinedClickable(onClick = onLocationClick, onLongClick = onDiagnosticsClick),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            IconButton(onClick = onLocationClick) { Icon(Icons.Default.LocationOn, "Определить местоположение") }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                modifier = Modifier.fillMaxSize()
                    .nestedScroll(refreshConnection)
                    .verticalScroll(homeScrollState)
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CurrentWeatherCard(
                    forecast, forecastLoading, forecastError,
                    currentObservation = currentObservation,
                    isFavorite = isCurrentLocationFavorite,
                    onAddToFavorites = onAddCurrentLocation
                )
                HourlyForecastCard(forecast, loading = forecast == null && forecastLoading)
                SectionCard(title = "Прогноз на 10 дней") {
                    DailyForecastStrip(forecast, loading = forecast == null && forecastLoading)
                }
                Spacer(Modifier.height(2.dp))
            }
            if (isRefreshing) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(20.dp),
                    strokeWidth = 2.dp
                )
            }
        }
    }
}


private fun precipitationMark(typeName: String?): String {
    val type = typeName.orEmpty().lowercase(Locale("ru"))
    return when {
        type.contains("снег") -> "❄️"
        type.contains("град") -> "🧊"
        type.contains("дожд") || type.contains("лив") || type.contains("морос") -> "🌧️"
        else -> "💧"
    }
}

// Compact 10-day grid with daily precipitation totals.
@Composable
private fun DailyForecastStrip(forecast: WeatherForecast?, loading: Boolean) {
    val temperatures = forecast?.fields?.get("temperature_2m").orEmpty()
    val zone = java.time.ZoneId.systemDefault()
    val today = java.time.LocalDate.now(zone)
    val earliest = java.time.Instant.now().minusSeconds(3 * 60 * 60L)
    fun localDate(validTime: String): String? = runCatching {
        java.time.Instant.parse(validTime).atZone(zone).toLocalDate().toString()
    }.getOrNull()
    val days = temperatures.indices
        .filter { i -> runCatching { !java.time.Instant.parse(temperatures[i].validTime).isBefore(earliest) }.getOrDefault(false) }
        .groupBy { localDate(temperatures[it].validTime) ?: "" }
        .filterKeys { it.isNotBlank() }
        .toSortedMap()
        .entries.take(10)
    val dailyRain = forecast?.fields?.get("precipitation_daily_mm").orEmpty()
        .flatMap { point -> listOfNotNull(point.date, localDate(point.validTime)).distinct().map { it to point } }
        .toMap()
    val clouds = forecast?.fields?.get("cloud_cover").orEmpty()
    val rain3h = forecast?.fields?.get("precipitation_3h_mm").orEmpty()
    val rainByTime = rain3h.associateBy { it.validTime }
    val types = forecast?.fields?.get("precipitation_type").orEmpty()
    if (days.isEmpty()) { Text(if (loading) "Загружаем прогноз…" else "Нет данных"); return }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        days.chunked(5).forEachIndexed { rowIndex, rowDays ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                rowDays.forEachIndexed { columnIndex, entry ->
                    val indices = entry.value
                    val daytime = indices.filter { i -> runCatching { java.time.Instant.parse(temperatures[i].validTime).atZone(java.time.ZoneId.systemDefault()).hour in 6..17 }.getOrDefault(false) }
                    val nighttime = indices.filter { i -> runCatching { java.time.Instant.parse(temperatures[i].validTime).atZone(java.time.ZoneId.systemDefault()).hour !in 6..17 }.getOrDefault(false) }
                    val daySet = daytime.ifEmpty { indices }
                    val nightSet = nighttime.ifEmpty { indices }
                    val cloud = daySet.mapNotNull { clouds.getOrNull(it)?.value }.average().takeIf { it.isFinite() } ?: 60.0
                    val kind = indices.mapNotNull { types.getOrNull(it)?.typeName }.joinToString(" ").lowercase()
                    val intervalValues = indices.mapNotNull { rainByTime[temperatures[it].validTime]?.value }
                    val dailyFromIntervals = intervalValues.sum().takeIf { intervalValues.isNotEmpty() }
                    val precipitation = dailyRain[entry.key]?.value ?: dailyFromIntervals
                    val wet = kind.contains("дожд") || kind.contains("лив") || kind.contains("снег") || (precipitation ?: 0.0) >= 0.1
                    val icon = when { kind.contains("снег") -> "❄️"; wet -> "🌧️"; cloud <= 25.0 -> "☀️"; cloud <= 65.0 -> "🌤️"; else -> "☁️" }
                    val max = daySet.map { temperatures[it].value }.maxOrNull()?.roundToInt()
                    val min = nightSet.map { temperatures[it].value }.minOrNull()?.roundToInt()
                    val date = runCatching { java.time.LocalDate.parse(entry.key) }.getOrNull()
                    val weekday = date?.format(java.time.format.DateTimeFormatter.ofPattern("EEE", Locale("ru")))?.replaceFirstChar { it.uppercase(Locale("ru")) } ?: "—"
                    val dateLabel = date?.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", Locale("ru"))) ?: entry.key
                    Column(
                        Modifier.weight(1f).height(136.dp)
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(11.dp))
                            .padding(horizontal = 1.dp, vertical = 3.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        Text(if (date == today) "Сегодня" else weekday, fontSize = 11.sp, lineHeight = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(dateLabel, fontSize = 10.sp, lineHeight = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .68f), maxLines = 1)
                        Text(icon, fontSize = 26.sp, lineHeight = 28.sp, maxLines = 1)
                        Text(max?.let { "$it°" } ?: "—°", fontSize = 15.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(min?.let { "$it°" } ?: "—°", fontSize = 13.sp, lineHeight = 14.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .68f), maxLines = 1)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                            Text(precipitationMark(types.firstOrNull { it.validTime.take(10) == entry.key }?.typeName), fontSize = 10.sp, lineHeight = 11.sp, maxLines = 1)
                            Text(precipitation?.let { "%.1f".format(it) + " мм" } ?: "— мм", fontSize = 10.sp, lineHeight = 11.sp, color = SkyBlue, maxLines = 1)
                        }
                    }
                }
                repeat(5 - rowDays.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}
@Composable
private fun CurrentWeatherCard(
    forecast: WeatherForecast?,
    loading: Boolean,
    error: String?,
    isFavorite: Boolean = false,
    onAddToFavorites: (() -> Unit)? = null,
    currentObservation: CurrentObservation? = null
) {
    val temp = forecast?.atNearest("temperature_2m")
    val freshCurrent = currentObservation?.takeIf { it.isFresh() }
    val displayedTemperature = freshCurrent?.temperatureC ?: temp?.value
    val wind = forecast?.at("wind_speed_10m")
    val direction = forecast?.at("wind_direction_10m")
    val pressure = forecast?.at("pressure_msl")
    val cloud = forecast?.at("cloud_cover")
    val dew = forecast?.at("dewpoint_2m")
    val humidity = forecast?.at("humidity_percent")
    val gust = forecast?.at("wind_gust_10m")
    val rain = forecast?.at("precipitation_3h_mm")
    val currentWind = freshCurrent?.windSpeedMs
    val currentDirection = freshCurrent?.windDirection?.let { localizedWindDirection(it) }
    val currentPressure = freshCurrent?.pressureHpa
    val currentCloud = freshCurrent?.cloudPercent
    val currentDew = freshCurrent?.dewpointC
    val currentHumidity = freshCurrent?.humidityPercent
    val currentGust = freshCurrent?.windGustMs
    val currentRain = freshCurrent?.precipitationMm
    val currentFeelsLike = freshCurrent?.feelsLikeC
    val cloudValue = (currentCloud?.toDouble() ?: cloud?.value) ?: 60.0
    val type = forecast?.at("precipitation_type")?.typeName.orEmpty().lowercase()
    val icon = when {
        type.contains("снег") -> "❄️"
        type.contains("дожд") || type.contains("лив") || (rain?.value ?: 0.0) >= 0.1 -> "🌧️"
        cloudValue <= 25.0 -> "☀️"
        cloudValue <= 65.0 -> "🌤️"
        else -> "☁️"
    }
    val description = when {
        loading -> "Загрузка…"
        error != null -> "Нет данных"
        type.contains("снег") -> "Снег"
        type.contains("дожд") || type.contains("лив") -> "Дождь"
        cloudValue <= 25.0 -> "Ясно"
        cloudValue <= 65.0 -> "Переменная\nоблачность"
        else -> "Облачно"
    }
    val directionText = currentDirection ?: direction?.let { windDirectionName(it.value) } ?: "—"
    val source = when {
        forecast?.source?.contains("icon", true) == true && forecast.source.contains("ecmwf", true) -> "ICON-RU + ECMWF"
        forecast?.source?.contains("ecmwf", true) == true -> "ECMWF"
        forecast?.source?.contains("icon", true) == true -> "ICON-RU"
        else -> "Прогноз"
    }
    SectionCard {
        Row(Modifier.fillMaxWidth().heightIn(min = 158.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(0.92f).padding(end = 10.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(displayedTemperature?.roundToInt()?.let { "$it°" } ?: "—°", fontSize = 54.sp, fontWeight = FontWeight.Light, maxLines = 1)
                Text(icon, fontSize = 58.sp)
                Text(description, fontSize = 13.sp, lineHeight = 16.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, fontWeight = FontWeight.Medium)
            }
            Box(Modifier.width(1.dp).height(178.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .22f)))
            Column(Modifier.weight(1.28f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Metric("Влажность", (currentHumidity?.toString()?.plus("%")) ?: humidity?.let { it.value.toInt().toString() + "%" } ?: "—")
                Metric("Облачность", (currentCloud?.toString()?.plus("%")) ?: cloud?.let { it.value.toInt().toString() + "%" } ?: "—")
                Metric("Ветер", (currentWind ?: wind?.value)?.let { directionText + ", " + "%.1f".format(it) + " м/с" } ?: "—")
                Metric("Порывы", (currentGust ?: gust?.value)?.let { "%.1f".format(it) + " м/с" } ?: "—")
                Metric("Осадки", currentRain?.let { "%.1f".format(it) + " мм" } ?: rain?.let { "%.1f".format(it.value) + " мм/3 ч" } ?: "—")
                Metric("Давление", (currentPressure ?: pressure?.value)?.let { it.toInt().toString() + " гПа" } ?: "—")
                Metric("Точка росы", (currentDew ?: dew?.value)?.let { it.toInt().toString() + "°" } ?: "—")
                if (currentFeelsLike != null) Metric("Ощущается", currentFeelsLike.roundToInt().toString() + "°")
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
        Row(Modifier.fillMaxWidth().padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onAddToFavorites != null) {
                TextButton(
                    onClick = onAddToFavorites,
                    enabled = !isFavorite,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                ) {
                    Text(if (isFavorite) "✓ В избранном" else "☆ Добавить в избранное", fontSize = 10.sp, maxLines = 1)
                }
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (error != null) "Не удалось загрузить: " + error
                else if (freshCurrent != null) "WeatherAPI · наблюдение " + (freshCurrent.lastUpdated?.takeLast(5) ?: "—:—")
                else if (forecast != null) source + " · прогноз " + formatForecastTime(temp?.validTime ?: forecast.generatedAt)
                else "Ожидание координат и загрузка прогноза",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f),
                textAlign = androidx.compose.ui.text.style.TextAlign.End
            )
        }
    }
}

@Composable
private fun HourlyForecastCard(forecast: WeatherForecast?, loading: Boolean) {
    val temperatures = forecast?.fields?.get("temperature_2m").orEmpty()
    val now = java.time.Instant.now()
    val limit = now.plusSeconds(72 * 60 * 60L)
    val points = temperatures.withIndex().filter { (_, point) -> runCatching { val instant = java.time.Instant.parse(point.validTime); !instant.isBefore(now.minusSeconds(3 * 60 * 60L)) && !instant.isAfter(limit) }.getOrDefault(false) }
    SectionCard(title = "Почасовой прогноз") {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(0.dp), verticalAlignment = Alignment.CenterVertically) {
            points.forEachIndexed { displayIndex, indexed ->
                val index = indexed.index
                val point = indexed.value
                val rainPoint = forecast?.fields?.get("precipitation_3h_mm")?.firstOrNull { it.validTime == point.validTime }
                    ?: forecast?.fields?.get("precipitation_3h_mm")?.getOrNull(index)
                val rain = rainPoint?.value
                val kind = forecast?.at("precipitation_type", index)?.typeName.orEmpty().lowercase()
                val clouds = forecast?.at("cloud_cover", index)?.value ?: 60.0
                val icon = when { kind.contains("снег") -> "❄️"; kind.contains("дожд") || kind.contains("лив") || (rain ?: 0.0) >= 0.1 -> "🌧️"; clouds <= 25.0 -> "☀️"; clouds <= 65.0 -> "🌤️"; else -> "☁️" }
                Column(Modifier.width(76.dp).height(128.dp).padding(horizontal = 3.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(formatForecastTime(point.validTime), fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    Text(icon, fontSize = 30.sp)
                    Text(point.value.roundToInt().toString() + "°", fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Text(precipitationMark(kind), fontSize = 13.sp)
                        Text(rain?.let { if (it >= 0.1) "%.1f".format(it) + " мм" else "0,0 мм" } ?: "—", fontSize = 11.sp, color = if ((rain ?: 0.0) >= 0.1) SkyBlue else MaterialTheme.colorScheme.onSurface.copy(alpha = .5f), maxLines = 1)
                    }
                }
                if (displayIndex < points.lastIndex) Box(Modifier.width(1.dp).height(108.dp).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .13f)))
            }
            if (points.isEmpty()) Text(if (loading) "Загружаем прогноз…" else "Нет данных")
        }
    }
}
@Composable
private fun Metric(label: String, value: String) {
    val symbol = when (label) {
        "Влажность" -> "💧"
        "Облачность" -> "☁️"
        "Ветер" -> "〰️"
        "Порывы" -> "⚑"
        "Давление" -> "◉"
        "Точка росы" -> "💧"
        else -> "•"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(symbol, fontSize = 15.sp, modifier = Modifier.width(25.dp))
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f), modifier = Modifier.weight(1f), maxLines = 1)
        Text(value, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
@Composable
private fun SectionCard(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (title != null) Text(title, color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

private fun formatGraphAxisTime(value: String, useDates: Boolean): String = try {
    val instant = java.time.Instant.parse(value)
    val zoned = instant.atZone(java.time.ZoneId.systemDefault())
    if (useDates) zoned.format(java.time.format.DateTimeFormatter.ofPattern("d MMM", Locale("ru")))
    else zoned.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", Locale("ru")))
} catch (_: Exception) { value }

private fun windDirectionName(degrees: Double): String {
    val names = listOf("С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ")
    val normalized = ((degrees % 360.0) + 360.0) % 360.0
    return names[((normalized + 22.5) / 45.0).toInt() % 8]
}

private fun localizedWindDirection(code: String): String = when (code.uppercase(Locale.ROOT)) {
    "N" -> "С"; "NNE" -> "ССВ"; "NE" -> "СВ"; "ENE" -> "ВСВ"
    "E" -> "В"; "ESE" -> "ВЮВ"; "SE" -> "ЮВ"; "SSE" -> "ЮЮВ"
    "S" -> "Ю"; "SSW" -> "ЮЮЗ"; "SW" -> "ЮЗ"; "WSW" -> "ЗЮЗ"
    "W" -> "З"; "WNW" -> "ЗСЗ"; "NW" -> "СЗ"; "NNW" -> "ССЗ"
    else -> code
}

@Composable
private fun GraphsScreen(modifier: Modifier = Modifier, forecast: WeatherForecast?) {
    Column(modifier.fillMaxSize()) {
        Text("Графики", Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 12.dp), fontSize = 21.sp, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GraphCard("Температура, °C", forecast?.fields?.get("temperature_2m").orEmpty(), Color(0xFFD95B55), "Температура воздуха")
            GraphCard("Осадки, мм", forecast?.fields?.get("precipitation_3h_mm").orEmpty(), SkyBlue, "Осадки за 3 часа")
            GraphCard("Ветер, м/с", forecast?.fields?.get("wind_speed_10m").orEmpty(), Color(0xFF5598C8), "Скорость ветра")
            GraphCard("Давление, гПа", forecast?.fields?.get("pressure_msl").orEmpty(), Color(0xFF63A879), "Давление на уровне моря")
            GraphCard("Влажность воздуха, %", forecast?.fields?.get("humidity_percent").orEmpty(), Color(0xFF5598C8), "Относительная влажность")
            if (forecast == null) Text("Графики появятся после загрузки прогноза.",
                Modifier.padding(6.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
        }
    }
}

@Composable
private fun GraphCard(title: String, points: List<WeatherPoint>, lineColor: Color, subtitle: String) {
    SectionCard(title) {
        Text(if (points.isEmpty()) "Нет данных" else "${points.size} значений · ${formatForecastDate(points.first().validTime)} — ${formatForecastDate(points.last().validTime)}",
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(38.dp).height(112.dp), verticalArrangement = Arrangement.SpaceBetween) {
            val minV = points.minOfOrNull { it.value } ?: 0.0
            val maxV = points.maxOfOrNull { it.value } ?: 0.0
            for (i in 0..4) Text("%.1f".format(maxV - (maxV - minV) * i / 4), fontSize = 9.sp, maxLines = 1)
        }
        Canvas(Modifier.weight(1f).height(112.dp)) {
            val left = 12f
            val right = size.width - 12f
            val top = 12f
            val bottom = size.height - 12f
            for (i in 0..4) {
                val y = top + (bottom - top) * i / 4
                drawLine(Color.LightGray.copy(alpha = .55f), Offset(left, y), Offset(right, y), 1f)
            }
            if (points.size >= 2) {
                val values = points.map { it.value }
                val minValue = values.minOrNull() ?: 0.0
                val maxValue = values.maxOrNull() ?: 1.0
                val range = (maxValue - minValue).takeIf { it > 0.0001 } ?: 1.0
                val path = Path()
                values.forEachIndexed { i, value ->
                    val x = left + (right - left) * i / (values.size - 1)
                    val y = bottom - ((value - minValue) / range).toFloat() * (bottom - top)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, lineColor, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f))
                values.forEachIndexed { i, value ->
                    val x = left + (right - left) * i / (values.size - 1)
                    val y = bottom - ((value - minValue) / range).toFloat() * (bottom - top)
                    drawCircle(Color.White, radius = 5.5f, center = Offset(x, y))
                    drawCircle(lineColor, radius = 3.2f, center = Offset(x, y))
                }
            }
        }
        }
        if (points.isNotEmpty()) {
            val first = points.first().value
            val last = points.last().value
            Text("$subtitle · ${"%.1f".format(first)} → ${"%.1f".format(last)} ${points.first().units}",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
            val axisIndices = remember(points) {
                if (points.size <= 1) listOf(0) else
                    listOf(0, points.size / 4, points.size / 2, (points.size * 3) / 4, points.lastIndex).distinct()
            }
            val useDates = remember(points) {
                try {
                    val firstTime = java.time.Instant.parse(points.first().validTime)
                    val lastTime = java.time.Instant.parse(points.last().validTime)
                    java.time.Duration.between(firstTime, lastTime).toHours() > 24
                } catch (_: Exception) { false }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                axisIndices.forEach { index ->
                    Text(
                        formatGraphAxisTime(points[index].validTime, useDates),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = .62f)
                    )
                }
            }
        } else Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
    }
}
