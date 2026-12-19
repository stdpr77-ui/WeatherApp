package ru.efimov.weather

import android.os.Bundle
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.Geocoder
import android.widget.Toast
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val SkyBlue = Color(0xFF62AFCF)
private val Accent = Color(0xFF9B554B)
private val PageLight = Color(0xFFF0F1F2)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
    var settingsOpen by remember { mutableStateOf(false) }
    var placesOpen by remember { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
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
        try {
            if (!Geocoder.isPresent()) return@withContext null
            @Suppress("DEPRECATION")
            Geocoder(context, Locale.getDefault()).getFromLocation(lat, lon, 1)
                ?.firstOrNull()?.let { address ->
                    address.locality ?: address.subAdminArea ?: address.subLocality ?: address.adminArea
                }
        } catch (_: Exception) { null }
    }

    suspend fun findPlaces(query: String): List<String> = withContext(Dispatchers.IO) {
        try {
            if (!Geocoder.isPresent()) return@withContext emptyList()
            @Suppress("DEPRECATION")
            Geocoder(context, Locale.getDefault()).getFromLocationName(query, 8)
                ?.mapNotNull { a ->
                    val name = a.locality ?: a.subAdminArea ?: a.subLocality ?: a.adminArea
                    name?.let { if (a.adminArea != null && a.adminArea != it) "$it, ${a.adminArea}" else it }
                }?.distinct() ?: emptyList()
        } catch (_: Exception) { emptyList() }
    }

    suspend fun loadPhoneLocation() {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            locationLabel = "Моё местоположение"
            return
        }
        try {
            val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val last = manager.getProviders(true).mapNotNull { provider ->
                try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
            }.maxByOrNull { it.time }
            if (last != null) {
                val name = resolveCoordinates(last.latitude, last.longitude)
                locationLabel = name ?: String.format(Locale.getDefault(), "%.4f, %.4f", last.latitude, last.longitude)
            } else {
                locationLabel = "Моё местоположение"
                Toast.makeText(context, "Нет сохранённого GPS-местоположения. Включите геолокацию.", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) {
            locationLabel = "Моё местоположение"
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

    MaterialTheme(colorScheme = scheme) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(selected = selected == 0, onClick = { selected = 0 },
                        icon = { Text("▥", fontSize = 21.sp) }, label = { Text("Графики") })
                    NavigationBarItem(selected = selected == 1, onClick = { selected = 1 },
                        icon = { Text("⌂", fontSize = 23.sp) }, label = { Text("Главная") })
                }
            }
        ) { padding ->
            if (selected == 1) HomeScreen(
                Modifier.padding(padding), locationLabel = locationLabel,
                onSettingsClick = { settingsOpen = true },
                onLocationClick = { placesOpen = true }
            ) else GraphsScreen(Modifier.padding(padding))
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
        if ( placesOpen ) AlertDialog(
            onDismissRequest = { placesOpen = false },
            title = { Text("Местоположение") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = searchText, onValueChange = { searchText = it },
                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Населённый пункт") },
                        trailingIcon = {
                            TextButton(enabled = searchText.isNotBlank() && !searching, onClick = {
                                scope.launch {
                                    searching = true
                                    searchResults = findPlaces(searchText.trim())
                                    searching = false
                                }
                            }) { Text("Найти") }
                        })
                    if (searching) CircularProgressIndicator(Modifier.size(24.dp))
                    searchResults.forEach { place ->
                        Row(Modifier.fillMaxWidth().clickable {
                            locationLabel = place
                            placesOpen = false
                            searchText = ""
                            searchResults = emptyList()
                        }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(place, Modifier.weight(1f))
                            TextButton(onClick = { saveFavorites(favorites + place) }) { Text("☆") }
                        }
                    }
                    if (favorites.isNotEmpty()) {
                        HorizontalDivider()
                        Text("Избранное", fontWeight = FontWeight.SemiBold)
                        favorites.forEach { place ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(place, Modifier.weight(1f).clickable {
                                    locationLabel = place; placesOpen = false
                                }.padding(vertical = 7.dp))
                                TextButton(onClick = { saveFavorites(favorites - place) }) { Text("Убрать") }
                            }
                        }
                    }
                    HorizontalDivider()
                    TextButton(onClick = { placesOpen = false; requestPhoneLocation() }) {
                        Text("Вернуться к GPS телефона")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { placesOpen = false }) { Text("Закрыть") } }
        )
    }
}

@Composable
private fun HomeScreen(
    modifier: Modifier = Modifier,
    locationLabel: String,
    onSettingsClick: () -> Unit,
    onLocationClick: () -> Unit
) {
    Column(
        modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = onSettingsClick) { Icon(Icons.Default.Settings, "Настройки") }
            Text(locationLabel, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            IconButton(onClick = onLocationClick) { Icon(Icons.Default.LocationOn, "Определить местоположение") }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            CurrentWeatherCard()
            Text("Демонстрационный макет · данные прогноза ещё не подключены",
                Modifier.padding(horizontal = 5.dp), color = MaterialTheme.colorScheme.onBackground.copy(alpha = .65f),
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
            Spacer(Modifier.height(8.dp))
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
    Column(modifier.fillMaxSize().statusBarsPadding()) {
        Text("Графики", Modifier.fillMaxWidth().padding(18.dp), fontSize = 21.sp, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            GraphCard("Температура, °C", Color(0xFFD95B55), Color(0xFF5598C8), "Максимум / минимум")
            GraphCard("Осадки, мм/12ч", SkyBlue, null, "Количество осадков")
            GraphCard("Ветер и порывы, м/с", Color(0xFF5598C8), Color(0xFF77AFC9), "Скорость / порывы")
            GraphCard("Давление, мм рт.ст.", Color(0xFF63A879), null, "Атмосферное давление")
            Text("Графики будут построены по проверенным данным ICON-RU после подключения источника.",
                Modifier.padding(6.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .65f))
        }
    }
}

@Composable
private fun GraphCard(title: String, first: Color, second: Color?, subtitle: String) {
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
        Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .6f))
    }
}
