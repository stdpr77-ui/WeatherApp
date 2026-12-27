package ru.efimov.weather

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build

/**
 * Журналирует состояние сети Android и изменения сети по умолчанию.
 * Не читает трафик и не меняет выбранную Android сеть.
 */
object NetworkDiagnostics {
    @Volatile private var connectivityManager: ConnectivityManager? = null
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun start(context: Context) {
        if (callback != null) return
        val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivityManager = manager

        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                WeatherDiagnostics.add("ANDROID СЕТЬ: система объявила сеть доступной: $network")
                logSnapshot(manager, network, "onAvailable")
            }

            override fun onLost(network: Network) {
                WeatherDiagnostics.add("ANDROID СЕТЬ: система потеряла сеть: $network")
                val active = manager.activeNetwork
                if (active == null) WeatherDiagnostics.add("ANDROID СЕТЬ: активная сеть по умолчанию отсутствует.")
                else logSnapshot(manager, active, "после потери предыдущей сети")
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                WeatherDiagnostics.add("ANDROID СЕТЬ: изменились возможности $network: ${describeCapabilities(caps)}")
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                WeatherDiagnostics.add("ANDROID СЕТЬ: изменились параметры канала $network: ${describeLink(linkProperties)}")
            }

            override fun onUnavailable() {
                WeatherDiagnostics.add("ANDROID СЕТЬ: система не смогла найти доступную сеть по умолчанию.")
            }
        }

        try {
            manager.registerDefaultNetworkCallback(networkCallback)
            callback = networkCallback
            WeatherDiagnostics.add("ANDROID СЕТЬ: наблюдение за сетью по умолчанию включено.")
            val active = manager.activeNetwork
            if (active == null) {
                WeatherDiagnostics.add("ANDROID СЕТЬ: активная сеть по умолчанию сейчас отсутствует.")
            } else {
                logSnapshot(manager, active, "начальный снимок")
            }
        } catch (e: Exception) {
            WeatherDiagnostics.add("ANDROID СЕТЬ: не удалось включить наблюдение: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @Synchronized
    fun stop() {
        val manager = connectivityManager
        val current = callback
        if (manager != null && current != null) {
            try {
                manager.unregisterNetworkCallback(current)
                WeatherDiagnostics.add("ANDROID СЕТЬ: наблюдение остановлено.")
            } catch (e: Exception) {
                WeatherDiagnostics.add("ANDROID СЕТЬ: ошибка остановки наблюдения: ${e.message}")
            }
        }
        callback = null
        connectivityManager = null
    }

    fun logCurrent(context: Context, reason: String) {
        val manager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = manager.activeNetwork
        if (active == null) {
            WeatherDiagnostics.add("ANDROID СЕТЬ ($reason): активная сеть отсутствует.")
        } else {
            logSnapshot(manager, active, reason)
        }
    }

    private fun logSnapshot(manager: ConnectivityManager, network: Network, reason: String) {
        val caps = manager.getNetworkCapabilities(network)
        val links = manager.getLinkProperties(network)
        WeatherDiagnostics.add("ANDROID СЕТЬ ($reason): сеть=$network")
        WeatherDiagnostics.add("ANDROID СЕТЬ: ${caps?.let(::describeCapabilities) ?: "сведения о возможностях пока недоступны"}")
        WeatherDiagnostics.add("ANDROID СЕТЬ: ${links?.let(::describeLink) ?: "параметры канала пока недоступны"}")
    }

    private fun describeCapabilities(caps: NetworkCapabilities): String {
        val transports = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("мобильная")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi‑Fi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("Ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("Bluetooth")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) add("USB")
        }.ifEmpty { listOf("тип не определён") }
        return "тип=${transports.joinToString("/")}; интернет=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}; " +
            "интернет проверен Android=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}; " +
            "без тарификации=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}; " +
            "ограниченная сеть=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED).not()}"
    }

    private fun describeLink(links: LinkProperties): String {
        val dns = links.dnsServers.joinToString(", ") { it.hostAddress ?: "?" }
        val defaultRoute = links.routes.any { it.isDefaultRoute }
        val privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            "Private DNS активен=${links.isPrivateDnsActive}; имя=${links.privateDnsServerName ?: "не задано"}"
        } else {
            "Private DNS: API Android не предоставляет сведения на этой версии"
        }
        return "интерфейс=${links.interfaceName ?: "неизвестен"}; DNS=[${dns.ifBlank { "нет данных" }}]; " +
            "маршрут по умолчанию=$defaultRoute; $privateDns"
    }
}
