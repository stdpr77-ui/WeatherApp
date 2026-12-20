package ru.efimov.weather

import androidx.compose.runtime.mutableStateListOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object WeatherDiagnostics {
    val entries = mutableStateListOf<String>()

    @Synchronized
    fun add(message: String) {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale("ru")).format(Date())
        entries.add("[$time] $message")
        while (entries.size > 500) entries.removeAt(0)
    }

    @Synchronized
    fun clear() {
        entries.clear()
        add("Журнал очищен")
    }

    @Synchronized
    fun snapshot(): String = entries.joinToString("\n")
}
