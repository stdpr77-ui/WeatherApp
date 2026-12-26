package ru.efimov.weather

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class WeatherWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { updateOne(context, manager, it) }
    }

    companion object {
        fun updateAll(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, WeatherWidgetProvider::class.java)
            manager.getAppWidgetIds(component).forEach { updateOne(context, manager, it) }
        }

        private fun updateOne(context: Context, manager: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.weather_widget)
            val prefs = context.getSharedPreferences("weather_settings", Context.MODE_PRIVATE)
            val forecast = WeatherCache.load(context, "gps")
            val place = prefs.getString("last_location_label", "Моё местоположение") ?: "Моё местоположение"
            val temp = forecast?.at("temperature_2m")
            views.setTextViewText(R.id.widget_location, place)
            views.setTextViewText(R.id.widget_temperature, temp?.let { "${it.value.toInt()}°" } ?: "—°")
            val wind = forecast?.at("wind_speed_10m")
            val rain = forecast?.at("precipitation_3h_mm")
            views.setTextViewText(
                R.id.widget_conditions,
                if (temp == null) "Откройте приложение для загрузки прогноза"
                else "Ветер ${wind?.let { "%.1f".format(it.value) } ?: "—"} м/с · Осадки ${rain?.let { "%.1f".format(it.value) } ?: "—"} мм/3 ч"
            )
            val temperatures = forecast?.fields?.get("temperature_2m").orEmpty()
            val dailyRain = forecast?.fields?.get("precipitation_daily_mm").orEmpty()
                .associateBy { it.date ?: it.validTime.take(10) }
            val days = temperatures.groupBy { it.validTime.take(10) }.entries.take(4)
            val summary = days.mapIndexed { index, entry ->
                val values = entry.value.map { it.value }
                val rainValue = dailyRain[entry.key]?.value
                val day = if (index == 0) "Сегодня" else formatForecastDate(entry.value.first().validTime)
                "$day  ${values.maxOrNull()?.toInt() ?: "—"}°/${values.minOrNull()?.toInt() ?: "—"}°  ·  ${rainValue?.let { "%.1f мм".format(it) } ?: "осадки —"}"
            }.joinToString("\n")
            views.setTextViewText(R.id.widget_days, summary.ifBlank { "Прогноз на ближайшие дни появится после обновления" })
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (intent != null) {
                val pending = PendingIntent.getActivity(
                    context, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.weather_widget_root, pending)
            }
            manager.updateAppWidget(id, views)
        }
    }
}
