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
            cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (_: Exception) {
            null
        }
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
