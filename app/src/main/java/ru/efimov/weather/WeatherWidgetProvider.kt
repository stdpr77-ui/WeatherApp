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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class WeatherWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent?) {
        super.onReceive(context, intent)
        if (intent?.action == ACTION_REFRESH) {
            showRefreshPressed(context)
            WeatherRefreshScheduler.refreshNow(context)
        }
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { updateOne(context, manager, it) }
    }

    companion object {
        const val ACTION_REFRESH = "ru.efimov.weather.ACTION_WIDGET_REFRESH"

        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, WeatherWidgetProvider::class.java)
            manager.getAppWidgetIds(component).forEach { updateOne(context, manager, it) }
        }

        private fun showRefreshPressed(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, WeatherWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            val pressed = RemoteViews(context.packageName, R.layout.weather_widget).apply {
                setInt(R.id.widget_refresh, "setBackgroundColor", 0x554DA3FF)
                setTextColor(R.id.widget_refresh, 0xFF4DA3FF.toInt())
            }
            ids.forEach { manager.partiallyUpdateAppWidget(it, pressed) }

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

        private fun updateOne(context: Context, manager: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.weather_widget)
            val prefs = context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
            val forecast = WeatherCache.load(context, "gps")
            val place = prefs.getString("last_location_label", "Моё местоположение") ?: "Моё местоположение"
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
            val temp = forecast?.at("temperature_2m")
            views.setTextViewText(R.id.widget_location, place)
            views.setTextViewText(R.id.widget_updated_at, SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
            views.setTextViewText(R.id.widget_updated_at, SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()))
            views.setTextViewText(R.id.widget_temperature, temp?.let { "${it.value.roundToInt()}°" } ?: "—°")
            val wind = forecast?.at("wind_speed_10m")
            val rain = forecast?.at("precipitation_3h_mm")
            views.setTextViewText(
                R.id.widget_conditions,
                if (temp == null) "Откройте приложение для загрузки прогноза"
                else "Ветер ${wind?.let { "%.1f".format(it.value) } ?: "—"} м/с · Осадки ${rain?.let { "%.1f".format(it.value) } ?: "—"} мм/3 ч"
            )

            views.removeAllViews(R.id.widget_days_container)
            val temperatures = forecast?.fields?.get("temperature_2m").orEmpty()
            val dailyRain = forecast?.fields?.get("precipitation_daily_mm").orEmpty()
                .associateBy { it.date ?: it.validTime.take(10) }
            val clouds = forecast?.fields?.get("cloud_cover").orEmpty()
                .groupBy { it.validTime.take(10) }
                .mapValues { (_, points) -> points.map { it.value }.average() }
            val precipTypes = forecast?.fields?.get("precipitation_type").orEmpty()
                .associateBy { it.date ?: it.validTime.take(10) }
            val days = temperatures.groupBy { it.validTime.take(10) }.entries.take(5)

            days.forEachIndexed { index, entry ->
                val dayViews = RemoteViews(context.packageName, R.layout.weather_widget_day)
                dayViews.setTextColor(R.id.widget_day_name, secondaryText)
                dayViews.setTextColor(R.id.widget_day_high, primaryText)
                dayViews.setTextColor(R.id.widget_day_low, secondaryText)
                dayViews.setTextColor(R.id.widget_day_rain, if (widgetTone < 50) 0xFF176B91.toInt() else 0xFF8CCBE5.toInt())
                val values = entry.value.map { it.value }
                val high = values.maxOrNull()
                val low = values.minOrNull()
                val rainValue = dailyRain[entry.key]?.value
                val cloudValue = clouds[entry.key]
                val precipType = precipTypes[entry.key]?.typeName.orEmpty().lowercase()
                val icon = when {
                    (rainValue ?: 0.0) >= 0.1 || precipType.contains("дожд") ->
                        if (precipType.contains("снег")) "❄️" else "🌧️"
                    (cloudValue ?: 100.0) <= 25.0 -> "☀️"
                    (cloudValue ?: 100.0) <= 65.0 -> "⛅"
                    else -> "☁️"
                }
                val dateLabel = if (index == 0) "Сегодня"
                    else formatForecastDate(entry.value.first().validTime)
                dayViews.setTextViewText(R.id.widget_day_name, dateLabel)
                dayViews.setTextViewText(R.id.widget_day_high, high?.let { "${it.roundToInt()}°" } ?: "—°")
                dayViews.setTextViewText(R.id.widget_day_low, low?.let { "${it.roundToInt()}°" } ?: "—°")
                dayViews.setTextViewText(R.id.widget_day_icon, icon)
                dayViews.setTextViewText(
                    R.id.widget_day_rain,
                    rainValue?.let { if (it < 0.05) "0 мм" else "%.1f мм".format(it) } ?: "—"
                )
                views.addView(R.id.widget_days_container, dayViews)
            }

            if (days.isEmpty()) {
                val empty = RemoteViews(context.packageName, R.layout.weather_widget_day)
                empty.setTextColor(R.id.widget_day_name, secondaryText)
                empty.setTextColor(R.id.widget_day_high, primaryText)
                empty.setTextColor(R.id.widget_day_low, secondaryText)
                empty.setTextColor(R.id.widget_day_rain, if (widgetTone < 50) 0xFF176B91.toInt() else 0xFF8CCBE5.toInt())
                empty.setTextViewText(R.id.widget_day_name, "Прогноз")
                empty.setTextViewText(R.id.widget_day_high, "—°")
                empty.setTextViewText(R.id.widget_day_low, "—°")
                empty.setTextViewText(R.id.widget_day_icon, "☁️")
                empty.setTextViewText(R.id.widget_day_rain, "ожидается")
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
            manager.updateAppWidget(id, views)
        }
    }
}
