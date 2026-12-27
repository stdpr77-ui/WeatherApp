package ru.efimov.weather

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WeatherWidgetProvider : AppWidgetProvider() {
    override fun onEnabled(context: Context) {
        WeatherDiagnostics.initialize(context)
        WeatherDiagnostics.add("Виджет: Android сообщил о добавлении первого экземпляра на рабочий стол.")
        super.onEnabled(context)
    }

    override fun onDisabled(context: Context) {
        WeatherDiagnostics.initialize(context)
        WeatherDiagnostics.add("Виджет: удалён последний экземпляр с рабочего стола.")
        super.onDisabled(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        WeatherDiagnostics.initialize(context)
        WeatherDiagnostics.add("Виджет: удалены экземпляры; IDs=${appWidgetIds.joinToString()}.")
        super.onDeleted(context, appWidgetIds)
    }

    override fun onReceive(context: Context, intent: Intent?) {
        WeatherDiagnostics.initialize(context)
        WeatherDiagnostics.add("Виджет: получено системное событие action=${intent?.action ?: "null"}.")
        super.onReceive(context, intent)
        if (intent?.action == ACTION_REFRESH) {
            WeatherDiagnostics.add("Виджет: нажатие кнопки обновления; запускаем ручную задачу WorkManager.")
            showRefreshPressed(context)
            WeatherRefreshScheduler.refreshNow(context)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WeatherDiagnostics.initialize(context)
        WeatherDiagnostics.add("Виджет: onUpdate; Android запросил обновление экземпляров IDs=${ids.joinToString()}.")
        ids.forEach { updateOne(context, manager, it) }
    }

    companion object {
        const val ACTION_REFRESH = "ru.efimov.weather.ACTION_WIDGET_REFRESH"

        fun updateAll(context: Context) {
            WeatherDiagnostics.initialize(context)
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, WeatherWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            WeatherDiagnostics.add("Виджет: updateAll вызван; найдено экземпляров=${ids.size}, IDs=${ids.joinToString()}.")
            ids.forEach { updateOne(context, manager, it) }
        }

        private fun showRefreshPressed(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, WeatherWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            val pressed = RemoteViews(context.packageName, R.layout.weather_widget).apply {
                setInt(R.id.widget_refresh, "setBackgroundColor", 0x554DA3FF)
                setTextColor(R.id.widget_refresh, 0xFF4DA3FF.toInt())
            }
            ids.forEach { id ->
                runCatching { manager.partiallyUpdateAppWidget(id, pressed) }
                    .onSuccess { WeatherDiagnostics.add("Виджет #$id: визуально отмечено нажатие кнопки обновления.") }
                    .onFailure { WeatherDiagnostics.add("ОШИБКА виджета #$id: не удалось показать нажатие кнопки: ${it.javaClass.simpleName}: ${it.message}") }
            }

            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val normal = RemoteViews(context.packageName, R.layout.weather_widget).apply {
                    setInt(R.id.widget_refresh, "setBackgroundColor", android.graphics.Color.TRANSPARENT)
                    val prefs = context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
                    val tone = prefs.getInt("widget_background_tone", 200).coerceIn(0, 200)
                    setTextColor(
                        R.id.widget_refresh,
                        if (tone < 50) android.graphics.Color.BLACK else android.graphics.Color.WHITE
                    )
                }
                ids.forEach { manager.partiallyUpdateAppWidget(it, normal) }
            }, 650L)
        }

        private fun widgetWindDirection(code: String): String = when (code.uppercase(Locale.ROOT)) {
            "N" -> "С"; "NNE" -> "ССВ"; "NE" -> "СВ"; "ENE" -> "ВСВ"
            "E" -> "В"; "ESE" -> "ВЮВ"; "SE" -> "ЮВ"; "SSE" -> "ЮЮВ"
            "S" -> "Ю"; "SSW" -> "ЮЮЗ"; "SW" -> "ЮЗ"; "WSW" -> "ЗЮЗ"
            "W" -> "З"; "WNW" -> "ЗСЗ"; "NW" -> "СЗ"; "NNW" -> "ССЗ"
            else -> code
        }

        private fun updateOne(context: Context, manager: AppWidgetManager, id: Int) {
            WeatherDiagnostics.initialize(context)
            WeatherDiagnostics.add("Виджет #$id: начало формирования RemoteViews.")
            try {
            val views = RemoteViews(context.packageName, R.layout.weather_widget)
            val prefs = context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
            val forecast = WeatherCache.load(context, "gps")
            WeatherDiagnostics.add("Виджет #$id: кэш GPS-прогноза ${if (forecast == null) "пуст" else "найден"}; источник=${forecast?.source ?: "нет данных"}.")
            // Виджет всегда показывает GPS-прогноз, поэтому и подпись берём только из GPS-названия.
            // last_location_label может временно содержать название открытого избранного города.
            val place = prefs.getString("gps_location_label", null)
                ?: prefs.getString("last_location_label", "Моё местоположение")
                ?: "Моё местоположение"
            val widgetTone = prefs.getInt("widget_background_tone", 200).coerceIn(0, 200)
            val backgroundColor = when {
                widgetTone <= 100 -> android.graphics.Color.argb(
                    (255 * (100 - widgetTone) / 100f).roundToInt(), 255, 255, 255
                )
                else -> android.graphics.Color.argb(
                    (255 * (widgetTone - 100) / 100f).roundToInt(), 0, 0, 0
                )
            }
            val primaryText = if (widgetTone < 50) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            val secondaryText = if (widgetTone < 50) 0xFF424B55.toInt() else 0xFFC8D1DA.toInt()
            views.setInt(R.id.weather_widget_root, "setBackgroundColor", backgroundColor)
            views.setTextColor(R.id.widget_location, primaryText)
            views.setTextColor(R.id.widget_refresh, primaryText)
            views.setTextColor(R.id.widget_temperature, primaryText)
            views.setTextColor(R.id.widget_conditions, secondaryText)
            views.setInt(R.id.widget_divider, "setBackgroundColor", if (widgetTone < 50) 0xFFB7BEC5.toInt() else 0xFF42464D.toInt())
            val temp = forecast?.atNearest("temperature_2m")
            val current = WeatherCurrentCache.load(context, "gps")?.takeIf { it.isFresh() }
            views.setTextViewText(R.id.widget_location, place)
            views.setTextViewText(R.id.widget_updated_at, SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
            views.setTextViewText(
                R.id.widget_temperature,
                current?.let { "${it.temperatureC.roundToInt()}°" }
                    ?: temp?.let { "${it.value.roundToInt()}°" } ?: "—°"
            )
            val wind = forecast?.at("wind_speed_10m")
            val rain = forecast?.at("precipitation_3h_mm")
            val shownWind = current?.windSpeedMs ?: wind?.value
            val shownDirection = current?.windDirection?.let { widgetWindDirection(it) }
            val shownRain = current?.precipitationMm ?: rain?.value
            val shownHumidity = current?.humidityPercent ?: forecast?.at("humidity_percent")?.value?.toInt()
            val currentConditions = buildList {
                if (shownWind != null) add("Ветер ${shownDirection?.plus(" ") ?: ""}${"%.1f".format(shownWind)} м/с")
                if (shownRain != null) add("Осадки ${"%.1f".format(shownRain)} мм")
                if (shownHumidity != null) add("Влажность ${shownHumidity}%")
            }.joinToString(" · ")
            views.setTextViewText(
                R.id.widget_conditions,
                if (temp == null && current == null) "Откройте приложение для загрузки прогноза"
                else currentConditions.ifBlank { "Данные о ветре и осадках пока недоступны" }
            )

            views.removeAllViews(R.id.widget_days_container)
            val temperatures = forecast?.fields?.get("temperature_2m").orEmpty()
            val now = java.time.Instant.now()
            val limit = now.plusSeconds(24 * 60 * 60L)
            val hourlyPoints = temperatures.withIndex().filter { (_, point) ->
                runCatching {
                    val instant = java.time.Instant.parse(point.validTime)
                    !instant.isBefore(now.minusSeconds(3 * 60 * 60L)) && !instant.isAfter(limit)
                }.getOrDefault(false)
            }.take(6)

            hourlyPoints.forEach { indexed ->
                val point = indexed.value
                val index = indexed.index
                val hourViews = RemoteViews(context.packageName, R.layout.weather_widget_day)
                hourViews.setTextColor(R.id.widget_day_name, secondaryText)
                hourViews.setTextColor(R.id.widget_day_high, primaryText)
                hourViews.setTextColor(R.id.widget_day_rain, if (widgetTone < 50) 0xFF176B91.toInt() else 0xFF8CCBE5.toInt())
                hourViews.setViewVisibility(R.id.widget_day_low, android.view.View.GONE)
                val rain = forecast?.at("precipitation_3h_mm", index)?.value
                val precipType = forecast?.at("precipitation_type", index)?.typeName.orEmpty().lowercase(Locale("ru"))
                val precipMark = when {
                    precipType.contains("снег") -> "❄️"
                    precipType.contains("град") -> "🧊"
                    precipType.contains("дожд") || precipType.contains("лив") || precipType.contains("морос") -> "🌧️"
                    else -> "💧"
                }
                val cloud = forecast?.at("cloud_cover", index)?.value ?: 60.0
                val weatherIcon = when {
                    precipType.contains("снег") -> "❄️"
                    precipType.contains("дожд") || precipType.contains("лив") || (rain ?: 0.0) >= 0.1 -> "🌧️"
                    cloud <= 25.0 -> "☀️"
                    cloud <= 65.0 -> "⛅"
                    else -> "☁️"
                }
                hourViews.setTextViewText(R.id.widget_day_name, formatForecastTime(point.validTime))
                hourViews.setTextViewText(R.id.widget_day_high, "${point.value.roundToInt()}°")
                hourViews.setTextViewText(R.id.widget_day_icon, weatherIcon)
                hourViews.setTextViewText(
                    R.id.widget_day_rain,
                    "$precipMark " + (rain?.let { if (it < 0.05) "0 мм" else "%.1f мм".format(it) } ?: "—")
                )
                views.addView(R.id.widget_days_container, hourViews)
            }

            if (hourlyPoints.isEmpty()) {
                val empty = RemoteViews(context.packageName, R.layout.weather_widget_day)
                empty.setTextColor(R.id.widget_day_name, secondaryText)
                empty.setTextColor(R.id.widget_day_high, primaryText)
                empty.setTextColor(R.id.widget_day_rain, if (widgetTone < 50) 0xFF176B91.toInt() else 0xFF8CCBE5.toInt())
                empty.setViewVisibility(R.id.widget_day_low, android.view.View.GONE)
                empty.setTextViewText(R.id.widget_day_name, "—:—")
                empty.setTextViewText(R.id.widget_day_high, "—°")
                empty.setTextViewText(R.id.widget_day_icon, "☁️")
                empty.setTextViewText(R.id.widget_day_rain, "—")
                views.addView(R.id.widget_days_container, empty)
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_OPEN_GPS_FROM_WIDGET
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pending = PendingIntent.getActivity(
                context, id, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.weather_widget_root, pending)
            val refreshIntent = Intent(context, WeatherWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPending = PendingIntent.getBroadcast(
                context, id + 100_000, refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_refresh, refreshPending)
            views.setContentDescription(R.id.widget_refresh, "Обновить погоду")
            WeatherDiagnostics.add("Виджет #$id: отправляем RemoteViews в AppWidgetManager; прогноз ${if (forecast == null) "неполный/отсутствует" else "есть"}, часов=${hourlyPoints.size}.")
            manager.updateAppWidget(id, views)
            WeatherDiagnostics.add("Виджет #$id: updateAppWidget выполнен без исключения.")
            } catch (e: Exception) {
                WeatherDiagnostics.add("ОШИБКА виджета #$id при создании/отправке RemoteViews: ${e.javaClass.name}: ${e.message ?: "без сообщения"}")
                android.util.Log.e("WeatherWidget", "Ошибка обновления виджета #$id", e)
            } catch (e: LinkageError) {
                WeatherDiagnostics.add("КРИТИЧЕСКАЯ ОШИБКА виджета #$id: ${e.javaClass.name}: ${e.message ?: "без сообщения"}")
                android.util.Log.e("WeatherWidget", "Критическая ошибка виджета #$id", e)
            }
        }
    }
}
