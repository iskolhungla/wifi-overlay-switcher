package com.iskol.wifioverlay

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.net.Inet4Address

/**
 * Текущая Wi-Fi сеть без root и без сканирования — чтобы оверлей сразу показывал её при открытии.
 * Имя сети система скрывает как геоданные, поэтому запоминаем последнее известное (службой журнала
 * и приёмником событий) и берём его, пока корректное имя недоступно.
 */
object CurrentWifi {
    private const val PREFS = "wifi_overlay_current"
    private const val KEY_SSID = "ssid"

    fun remember(context: Context, ssid: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SSID, ssid).apply()
    }

    private fun cached(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SSID, "") ?: ""

    @Suppress("DEPRECATION")
    fun quickItem(context: Context, widths: Map<String, Int>): NetworkItem? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        var hasIp = false
        var ti: WifiInfo? = null
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            hasIp = cm.getLinkProperties(n)?.linkAddresses?.any { it.address is Inet4Address } == true
            ti = caps.transportInfo as? WifiInfo
            if (hasIp) break
        }
        if (!hasIp) return null
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = wm.connectionInfo

        var ssid = (info?.ssid ?: ti?.ssid ?: "").trim('"')
        if (ssid.isBlank() || ssid == "<unknown ssid>") ssid = cached(context)
        if (ssid.isBlank()) return null

        var freq = info?.frequency ?: -1
        if (freq <= 0) freq = ti?.frequency ?: -1
        var rssi = info?.rssi ?: -127
        if (rssi <= -127) rssi = ti?.rssi ?: -127
        val secured = if (Build.VERSION.SDK_INT >= 31) info?.currentSecurityType != 0 else true

        return NetworkItem(
            ssid = ssid,
            isSecured = secured,
            level = if (rssi <= -127) -70 else rssi,
            frequency = if (freq > 0) freq else 2437,
            channelWidthMhz = widths[ssid],
            isConnected = true,
            isSaved = true
        )
    }
}
