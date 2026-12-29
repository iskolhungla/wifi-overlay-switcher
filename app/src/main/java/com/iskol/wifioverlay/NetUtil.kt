package com.iskol.wifioverlay

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

object NetUtil {
    /** Текущая Wi‑Fi сеть (если есть) — запросы привязываем именно к ней, а не к мобильным данным. */
    @Suppress("DEPRECATION")
    fun wifiNetwork(context: Context): Network? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return try {
            cm.allNetworks.firstOrNull { n -> cm.getNetworkCapabilities(n)?.let { isRealWifi(it) } == true }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Настоящая Wi‑Fi сеть. У VPN‑сети в capabilities тоже стоит TRANSPORT_WIFI (наследуется от нижележащей),
     * поэтому без проверки на VPN можно взять её — отсюда был чужой IP/гео и адрес туннеля 172.19.0.1.
     */
    fun isRealWifi(caps: NetworkCapabilities): Boolean =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

    /** Локальный IPv4 именно Wi‑Fi интерфейса (не туннеля). */
    fun wifiIpv4(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val n = wifiNetwork(context) ?: return null
        return cm.getLinkProperties(n)?.linkAddresses
            ?.firstOrNull { it.address is java.net.Inet4Address }?.address?.hostAddress
    }

    fun open(net: Network?, url: String): HttpURLConnection =
        (net?.openConnection(URL(url)) ?: URL(url).openConnection()) as HttpURLConnection

    fun getText(net: Network?, url: String, timeoutMs: Int = 8000): String {
        val c = open(net, url)
        try {
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", "WifiOverlay")
            c.setRequestProperty("Accept", "application/json")
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }
}
