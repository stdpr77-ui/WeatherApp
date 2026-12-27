package ru.efimov.weather

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object WeatherDiagnostics {
    private const val PREFS = "weather_diagnostics"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 500
    private var appContext: Context? = null
    val entries = mutableStateListOf<String>()

    @Synchronized
    fun initialize(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val saved = appContext!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ENTRIES, null)
        if (!saved.isNullOrBlank()) {
            entries.clear()
            entries.addAll(saved.lineSequence().takeLast(MAX_ENTRIES).toList())
        }
    }

    @Synchronized
    fun add(message: String) {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale("ru")).format(Date())
        entries.add("[$time] $message")
        while (entries.size > MAX_ENTRIES) entries.removeAt(0)
        persist()
    }

    @Synchronized
    private fun persist() {
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            ?.edit()?.putString(KEY_ENTRIES, entries.joinToString("\n"))?.apply()
    }

    @Synchronized
    fun clear() {
        entries.clear()
        add("Журнал очищен")
    }

    @Synchronized
    fun snapshot(): String = entries.joinToString("\n")
}
