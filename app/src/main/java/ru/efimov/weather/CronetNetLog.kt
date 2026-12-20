package ru.efimov.weather

import android.content.Context
import java.io.File

/**
 * Управляет ограниченным по смыслу пользовательским захватом Chromium NetLog.
 * logAll=false: записываются базовые сетевые события, без содержимого трафика,
 * cookies и credentials.
 */
object CronetNetLog {
    private const val FILE_NAME = "cronet-netlog.json"
    @Volatile private var recording = false
    @Volatile private var activeFile: File? = null

    fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    @Synchronized
    fun start(context: Context): File? {
        return try {
            val target = file(context)
            if (recording) {
                WeatherDiagnostics.add("CHROMIUM NETLOG: захват уже выполняется.")
                return target
            }
            if (target.exists() && !target.delete()) {
                WeatherDiagnostics.add("CHROMIUM NETLOG: не удалось удалить предыдущий файл журнала.")
                return null
            }
            val engine = WeatherApi.cronetEngine(context)
            engine.startNetLogToFile(target.absolutePath, false)
            activeFile = target
            recording = true
            WeatherDiagnostics.add("CHROMIUM NETLOG: запись начата в app-private файл; режим без cookies, паролей и содержимого передаваемых данных.")
            WeatherDiagnostics.add("CHROMIUM NETLOG: файл будет сформирован после остановки записи.")
            target
        } catch (e: Exception) {
            WeatherDiagnostics.add("CHROMIUM NETLOG: ошибка запуска: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    @Synchronized
    fun stop(): File? {
        if (!recording) return null
        return try {
            WeatherApi.cronetEngineOrNull()?.stopNetLog()
            recording = false
            val target = activeFile
            activeFile = null
            if (target != null && target.exists()) {
                WeatherDiagnostics.add("CHROMIUM NETLOG: запись остановлена; размер файла=${target.length()} байт.")
                target
            } else {
                WeatherDiagnostics.add("CHROMIUM NETLOG: запись остановлена, но итоговый файл пока не найден.")
                target
            }
        } catch (e: Exception) {
            recording = false
            WeatherDiagnostics.add("CHROMIUM NETLOG: ошибка остановки: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
}
