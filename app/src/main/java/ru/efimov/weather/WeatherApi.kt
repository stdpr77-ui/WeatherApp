package ru.efimov.weather

import android.content.Context
import android.util.Log
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WeatherPoint(val validTime: String, val value: Double, val units: String, val typeName: String? = null)
data class WeatherForecast(val generatedAt: String, val cycle: String, val fields: Map<String, List<WeatherPoint>>) {
    fun at(name: String, index: Int = 0): WeatherPoint? = fields[name]?.getOrNull(index)
}

object WeatherApi {
    private const val TAG = "WeatherApi"
    private const val REQUEST_TIMEOUT_MS = 30_000L
    private const val READ_BUFFER_SIZE = 16 * 1024

    @Volatile
    private var cronetEngine: CronetEngine? = null

    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "WeatherCronet").apply { isDaemon = true }
    }

    private fun engine(context: Context): CronetEngine {
        cronetEngine?.let { return it }
        return synchronized(this) {
            cronetEngine ?: CronetEngine.Builder(context.applicationContext)
                .enableHttp2(true)
                .enableQuic(false)
                .enableBrotli(true)
                .build()
                .also { cronetEngine = it }
        }
    }

    private val fieldNames = listOf(
        "cloud_cover", "dewpoint_2m", "precipitation_3h_mm", "precipitation_type",
        "pressure_msl", "temperature_2m", "temperature_max_2m", "temperature_min_2m",
        "wind_gust_10m", "wind_u_10m", "wind_v_10m", "wind_speed_10m", "wind_direction_10m"
    )

    suspend fun fetch(context: Context, lat: Double, lon: Double): WeatherForecast {
        val url = "https://api.bnz-gkh.ru/forecast?lat=$lat&lon=$lon"
        val startedAt = System.nanoTime()
        Log.i(TAG, "Starting bundled Chromium Cronet request: $url")

        val body = withTimeout(REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val responseBytes = ByteArrayOutputStream()
                var statusCode = -1

                val callback = object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        request: UrlRequest?,
                        info: UrlResponseInfo?,
                        newLocationUrl: String?
                    ) {
                        Log.i(TAG, "Cronet redirect: $newLocationUrl")
                        request?.followRedirect()
                    }

                    override fun onResponseStarted(request: UrlRequest?, info: UrlResponseInfo?) {
                        statusCode = info?.httpStatusCode ?: -1
                        Log.i(TAG, "Cronet response headers received: HTTP $statusCode")
                        request?.read(ByteBuffer.allocateDirect(READ_BUFFER_SIZE))
                    }

                    override fun onReadCompleted(
                        request: UrlRequest?,
                        info: UrlResponseInfo?,
                        byteBuffer: ByteBuffer?
                    ) {
                        val buffer = byteBuffer
                        if (buffer == null) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("Cronet returned an empty read buffer"))
                            }
                            request?.cancel()
                            return
                        }

                        buffer.flip()
                        if (buffer.hasRemaining()) {
                            val chunk = ByteArray(buffer.remaining())
                            buffer.get(chunk)
                            responseBytes.write(chunk)
                        }
                        buffer.clear()
                        request?.read(buffer)
                    }

                    override fun onSucceeded(request: UrlRequest?, info: UrlResponseInfo?) {
                        if (!continuation.isActive) return
                        val responseText = String(responseBytes.toByteArray(), Charsets.UTF_8)
                        if (statusCode !in 200..299) {
                            continuation.resumeWithException(IOException("HTTP $statusCode: $responseText"))
                        } else {
                            Log.i(TAG, "Cronet response completed: HTTP $statusCode, bytes=${responseBytes.size()}")
                            continuation.resume(responseText)
                        }
                    }

                    override fun onFailed(
                        request: UrlRequest?,
                        info: UrlResponseInfo?,
                        error: CronetException?
                    ) {
                        Log.e(TAG, "Cronet network request failed", error)
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IOException("Cronet request failed: ${error?.message ?: error?.javaClass?.simpleName}", error)
                            )
                        }
                    }

                    override fun onCanceled(request: UrlRequest?, info: UrlResponseInfo?) {
                        Log.i(TAG, "Cronet request canceled")
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException("Cronet request canceled"))
                        }
                    }
                }

                val request = try {
                    engine(context).newUrlRequestBuilder(url, callback, callbackExecutor)
                        .setHttpMethod("GET")
                        .addHeader("Accept", "application/json")
                        .addHeader("Cache-Control", "no-cache")
                        .build()
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                    return@suspendCancellableCoroutine
                }

                continuation.invokeOnCancellation {
                    request.cancel()
                }
                request.start()
            }
        }

        Log.i(TAG, "Cronet body received: ${body.length} chars after ${elapsedMs(startedAt)} ms")
        val root = JSONObject(body)
        val source = root.getJSONObject("fields")
        val fields = fieldNames.mapNotNull { name ->
            val array = source.optJSONArray(name) ?: return@mapNotNull null
            name to (0 until array.length()).mapNotNull inner@{ i ->
                val item = array.optJSONObject(i) ?: return@inner null
                if (item.isNull("value")) return@inner null
                WeatherPoint(
                    item.optString("valid_time"),
                    item.optDouble("value"),
                    item.optString("units"),
                    item.optString("type_name").takeIf { it.isNotBlank() && it != "null" }
                )
            }
        }.toMap()
        Log.i(TAG, "Forecast parsed successfully; fields=${fields.size}")
        return WeatherForecast(root.optString("generated_at"), root.optString("forecast_cycle"), fields)
    }

    private fun elapsedMs(startedAt: Long): Long =
        (System.nanoTime() - startedAt) / 1_000_000
}

fun formatForecastTime(value: String): String = try {
    DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(value))
} catch (_: Exception) { "--:--" }

fun formatForecastDate(value: String): String = try {
    Instant.parse(value).atZone(ZoneId.systemDefault()).toLocalDate()
        .format(DateTimeFormatter.ofPattern("EEE, d MMM", Locale("ru")))
} catch (_: Exception) { value }
