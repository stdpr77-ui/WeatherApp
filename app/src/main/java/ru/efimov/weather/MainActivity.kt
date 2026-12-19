package ru.efimov.weather

import android.os.Bundle
import android.content.res.Configuration
import android.Manifest
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.Location
import android.location.LocationListener
import android.os.Looper
import android.location.Geocoder
import android.widget.Toast
import android.util.Log
import java.util.Locale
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
        window.setBackgroundDrawableResource(if (startDark) R.color.splash_background_dark else R.color.splash_background_light)
        setContent { WeatherApp() }
    }
}

@Composable
private fun WeatherApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var selected by remember { mutableIntStateOf(1) }
    var themeMode by remember { mutableStateOf(prefs.getString("theme_mode", "system") ?: "system") }
    var locationLabel by remember { mutableStateOf("Определяем местоположение…") }
    var locationDebug by remember { mutableStateOf("Диагностика ещё не выполнялась.") }
    var locationDebugOpen by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }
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

    suspend fun resolveCoordinates(lat: Double, lon: Double): String? = withContext(Dispatchers.IO) {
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
            val displayName = json.optString("display_name")
            val fields = listOf("suburb", "neighbourhood", "city_district", "quarter", "borough",
                "city", "town", "village", "municipality")
            val rawFields = fields.joinToString("\n") { key -> "$key = [${address?.optString(key).orEmpty()}]" }
            locationDebug = "Источник: Nominatim\nКоординаты: $lat, $lon\ndisplay_name = [$displayName]\n$rawFields"
            Log.d("WeatherLocation", "Nominatim address=${address?.toString()}; display_name=$displayName")
            if (address != null) {
                fun first(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
                    cleanPlaceName(address.optString(key).takeIf { it.isNotBlank() && it != "null" })
                }
                val district = first("suburb", "neighbourhood", "city_district", "quarter", "borough")
                val city = first("city", "town", "village", "municipality")
                // Если найден конкретный посёлок/район, не добавляем к нему
                // административный муниципалитет: он только удлиняет подпись.
                val result = district ?: city
                locationDebug += "\nВыбранный район = [$district]\nМуниципалитет/город = [$city]\nПравило подписи: район имеет приоритет; муниципалитет используется только при отсутствии района.\nРезультат = [$result]"
                Log.d("WeatherLocation", "Nominatim selected district=[$district], city=[$city], result=[$result]")
                if (result != null) return@withContext result
            }
        } catch (e: Exception) {
            locationDebug += "\nNominatim: ошибка ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            Log.w("WeatherLocation", "Nominatim failed", e)
        }

        try {
            if (!Geocoder.isPresent()) {
                locationDebug += "\nAndroid Geocoder: недоступен"
                return@withContext null
            }
            @Suppress("DEPRECATION")
            val geocoderResults = Geocoder(context, Locale("ru")).getFromLocation(lat, lon, 5)
            val fallbackLines = geocoderResults.orEmpty().mapIndexed { index, a ->
                "[$index] subLocality=[${a.subLocality}], locality=[${a.locality}], adminArea=[${a.adminArea}]"
            }
            val chosen = geocoderResults?.asSequence()?.mapNotNull { a ->
                val district = cleanPlaceName(a.subLocality)
                val city = cleanPlaceName(a.locality) ?: cleanPlaceName(a.adminArea)
                district ?: city
            }?.firstOrNull()
            locationDebug += "\nAndroid Geocoder:\n${fallbackLines.joinToString("\n")}\nВыбранный результат = [$chosen]"
            chosen
        } catch (e: Exception) {
            locationDebug += "\nAndroid Geocoder: ошибка ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            Log.w("WeatherLocation", "Android Geocoder failed", e)
            null
        }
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
                    if (continuation.isActive) continuation.resume(location)
                    try { manager.removeUpdates(this) } catch (_: Exception) {}
                }
                @Deprecated("Deprecated in Android")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            try {
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                continuation.invokeOnCancellation {
                    try { manager.removeUpdates(listener) } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    suspend fun loadPhoneLocation() {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            locationLabel = "Моё местоположение"
            return
        }
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val cached = manager.getProviders(true).mapNotNull { provider ->
            try { manager.getLastKnownLocation(provider) } catch (_: Exception) { null }
        }.maxByOrNull { it.time }

        try {
            val networkEnabled = try { manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }
            val gpsEnabled = fine && try { manager.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }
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
                // Не показываем координаты и промежуточные названия: обновляем заголовок один раз.
                val name = withTimeoutOrNull(8000L) {
                    resolveCoordinates(bestLocation.latitude, bestLocation.longitude)
                }
                val cleanedName = cleanPlaceName(name)
                locationLabel = cleanedName ?: "Моё местоположение"
                locationDebug += "\nПолученное имя = [$name]\nПосле cleanPlaceName = [$cleanedName]\nИтоговый locationLabel = [$locationLabel]"
            } else {
                locationLabel = "Моё местоположение"
                locationDebug = "Координаты не получены. Итоговый locationLabel = [$locationLabel]"
                Toast.makeText(context, "Не удалось получить координаты. Проверьте настройки геолокации.", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            if (locationLabel == "Определяем местоположение…") locationLabel = "Моё местоположение"
            locationDebug += "\nОшибка получения местоположения: ${e.javaClass.simpleName}: ${e.message.orEmpty()}\nИтоговый locationLabel = [$locationLabel]"
            Toast.makeText(context, "Не удалось обновить местоположение телефона.", Toast.LENGTH_LONG).show()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result.values.any { it }) scope.launch { loadPhoneLocation() }
        else Toast.makeText(context, "Разрешите доступ к местоположению для определения города.", Toast.LENGTH_LONG).show()
    }
    fun requestPhoneLocation() {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fine || coarse) scope.launch { loadPhoneLocation() }
        else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    LaunchedEffect(Unit) { requestPhoneLocation() }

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
                    NavigationBarItem(selected = selected == 1, onClick = { selected = 1 },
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
                        if (!refreshing) scope.launch {
                            refreshing = true
                            try { loadPhoneLocation() } finally { refreshing = false }
                        }
                    },
                    onSettingsClick = { settingsOpen = true },
                    onLocationClick = { selected = 2 },
                    onLocationLongClick = { locationDebugOpen = true }
                )
                0 -> GraphsScreen(Modifier.padding(padding))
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
                    onSelect = { place -> locationLabel = place; selected = 1 },
                    onRename = { old, new -> saveFavorites(favorites.map { if (it == old) new else it }) },
                    onDelete = { place -> saveFavorites(favorites - place) },
                    onUseGps = { requestPhoneLocation(); selected = 1 }
                )
            }
        }
        if (settingsOpen) AlertDialog(
            onDismissRequest = { settingsOpen = false }, title = { Text("Настройки") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Оформление", fontWeight = FontWeight.SemiBold)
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

        if (locationDebugOpen) {
            val debugText = locationDebug + "\n\nЗначение в заголовке сейчас = [${cleanPlaceName(locationLabel) ?: "Моё местоположение"}]"
            AlertDialog(
                onDismissRequest = { locationDebugOpen = false },
                title = { Text("Диагностика местоположения") },
                text = {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                        Text(debugText, fontSize = 12.sp)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("WeatherApp location debug", debugText))
                        Toast.makeText(context, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
                    }) { Text("Копировать") }
                },
                dismissButton = { TextButton(onClick = { locationDebugOpen = false }) { Text("Закрыть") } }
            )
        }
    }
}


@Composable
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
    onUseGps: () -> Unit
) {
    var editingPlace by remember { mutableStateOf<String?>(null) }
    var editedName by remember { mutableStateOf("") }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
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
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Сохранённые места", Modifier.weight(1f), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            Text("${favorites.size}", color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
        }
        if (favorites.isEmpty()) {
            Text("Пока здесь пусто. Найдите город или населённый пункт выше и добавьте его в избранное.",
                Modifier.padding(top = 12.dp), fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
        } else {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                favorites.forEach { place ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Row(Modifier.fillMaxWidth().padding(start = 13.dp, end = 5.dp, top = 7.dp, bottom = 7.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f).clickable { onSelect(place) }.padding(vertical = 5.dp)) {
                                Text(place, fontWeight = FontWeight.Medium)
                                Text("Нажмите, чтобы открыть", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .58f))
                            }
                            TextButton(onClick = { editingPlace = place; editedName = place }) { Text("Изменить") }
                            TextButton(onClick = { onDelete(place) }) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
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
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    onSettingsClick: () -> Unit,
    onLocationClick: () -> Unit,
    onLocationLongClick: () -> Unit
) {
    val homeScrollState = rememberScrollState()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val refreshThresholdPx = with(density) { 72.dp.toPx() }
    var pullDistance by remember { mutableFloatStateOf(0f) }
    val refreshConnection = remember(homeScrollState, refreshThresholdPx, isRefreshing, onRefresh) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (isRefreshing) return Offset.Zero
                if (available.y > 0f && homeScrollState.value == 0) {
                    val consumed = minOf(available.y, refreshThresholdPx - pullDistance)
                    if (consumed > 0f) {
                        pullDistance += consumed
                        return Offset(0f, consumed)
                    }
                } else if (available.y < 0f && pullDistance > 0f) {
                    val consumed = minOf(-available.y, pullDistance)
                    pullDistance -= consumed
                    return Offset(0f, -consumed)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                val shouldRefresh = pullDistance >= refreshThresholdPx
                pullDistance = 0f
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
            Text(cleanPlaceName(locationLabel) ?: "Моё местоположение",
                Modifier.combinedClickable(onClick = onLocationClick, onLongClick = onLocationLongClick),
                fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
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
                CurrentWeatherCard()
                Text("Демонстрационный макет · данные прогноза ещё не подключены",
                    Modifier.padding(horizontal = 5.dp),
                    color = MaterialTheme.colorScheme.onBackground.copy(alpha = .65f),
                    fontSize = 11.sp)
                SectionCard(title = "Ближайшие осадки") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("☁", fontSize = 30.sp)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("Прогноз осадков появится после подключения ICON-RU", fontWeight = FontWeight.Medium)
                            Text("Подробный прогноз", color = SkyBlue, fontSize = 13.sp)
                        }
                    }
                }
                SectionCard(title = "Почасовой прогноз") {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                        listOf("Сейчас", "03", "06", "09", "12", "15", "18", "21").forEachIndexed { i, hour ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(if (i == 0) hour else "$hour:00", fontSize = 12.sp)
                                Text(listOf("☁", "☁", "🌧", "☁", "☀", "☀", "☁", "☁")[i], fontSize = 23.sp)
                                Text("—°", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
                SectionCard(title = "Прогноз на 7 дней") {
                    listOf("Сегодня", "Сб, 20 дек.", "Вс, 21 дек.", "Пн, 22 дек.", "Вт, 23 дек.", "Ср, 24 дек.", "Чт, 25 дек.").forEachIndexed { i, day ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(day, Modifier.weight(1f), fontWeight = if (i == 0) FontWeight.Bold else FontWeight.Normal)
                            Text(listOf("☁", "🌧", "☁", "☀", "☁", "🌧", "☁")[i], fontSize = 20.sp)
                            Spacer(Modifier.width(18.dp))
                            Text("—° / —°", fontWeight = FontWeight.SemiBold)
                        }
                        if (i != 6) HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
                    }
                }
                Spacer(Modifier.height(2.dp))
            }
            if (isRefreshing || pullDistance > 0f) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp).size(20.dp),
                    strokeWidth = 2.dp
                )
            }
        }
    }
}

@Composable
private fun CurrentWeatherCard() {
    SectionCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Metric("Влажность", "— %")
                Metric("Ветер", "— м/с")
                Metric("Направление", "—")
                Metric("Давление", "— мм")
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("—°", fontSize = 54.sp, fontWeight = FontWeight.Light)
                Icon(Icons.Default.Cloud, null, tint = SkyBlue, modifier = Modifier.size(42.dp))
                Text("Нет данных", fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .08f))
        Text("Последнее обновление: ещё не выполнялось", Modifier.padding(top = 9.dp),
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
    }
}

@Composable
private fun Metric(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .68f), modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (title != null) Text(title, color = Accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun GraphsScreen(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxSize()) {
        Text("Графики", Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 12.dp), fontSize = 21.sp, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GraphCard("Температура, °C", Color(0xFFD95B55), Color(0xFF5598C8), "Максимум / минимум")
            GraphCard("Осадки, мм/12ч", SkyBlue, null, "Количество осадков")
            GraphCard("Ветер и порывы, м/с", Color(0xFF5598C8), Color(0xFF77AFC9), "Скорость / порывы")
            GraphCard("Давление, мм рт.ст.", Color(0xFF63A879), null, "Атмосферное давление")
            GraphCard("Влажность воздуха, %", Color(0xFF5598C8), null,
                "Реальные данные появятся после подключения источника прогноза", showLine = false)
            Text("Графики будут построены по проверенным данным ICON-RU после подключения источника.",
                Modifier.padding(6.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
        }
    }
}

@Composable
private fun GraphCard(title: String, first: Color, second: Color?, subtitle: String, showLine: Boolean = false) {
    SectionCard(title) {
        Text("Данные пока не загружены", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
        Canvas(Modifier.fillMaxWidth().height(100.dp)) {
            val left = 12f
            val right = size.width - 12f
            val top = 12f
            val bottom = size.height - 12f
            for (i in 0..3) {
                val y = top + (bottom - top) * i / 3
                drawLine(Color.LightGray.copy(alpha = .55f), Offset(left, y), Offset(right, y), 1f)
            }
            if (showLine) {
                val points = listOf(.68f, .43f, .58f, .27f, .38f, .18f)
                val path = Path()
                points.forEachIndexed { i, v ->
                    val p = Offset(left + (right-left)*i/(points.size-1), top+(bottom-top)*v)
                    if (i == 0) path.moveTo(p.x,p.y) else path.lineTo(p.x,p.y)
                }
                drawPath(path, first, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f))
                second?.let {
                    val p2 = Path()
                    points.reversed().forEachIndexed { i, v ->
                        val p = Offset(left + (right-left)*i/(points.size-1), top+(bottom-top)*(1f-v))
                        if (i == 0) p2.moveTo(p.x,p.y) else p2.lineTo(p.x,p.y)
                    }
                    drawPath(p2, it, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f))
                }
            }
        }
        Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
    }
}
