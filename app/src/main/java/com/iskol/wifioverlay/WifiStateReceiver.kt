package com.iskol.wifioverlay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.text.format.Formatter
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Ловит переключение WiFi-сети от кого угодно — системных настроек, другого
 * приложения, авто-переключения, Magisk-модуля — не только от нашего оверлея.
 * Android сам не хранит историю IP/канала/скорости по сетям, поэтому фиксируем
 * это сами при каждом подключении.
 */
class WifiStateReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "WifiOverlayConnect"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WifiManager.NETWORK_STATE_CHANGED_ACTION) return

        @Suppress("DEPRECATION")
        val networkInfo = intent.getParcelableExtra<NetworkInfo>(WifiManager.EXTRA_NETWORK_INFO)
        val state = networkInfo?.state
        val bssid = intent.getStringExtra(WifiManager.EXTRA_BSSID)
        if (state == NetworkInfo.State.CONNECTING) {
            try { HostnameSpoofer.onConnecting(context.applicationContext, bssid) } catch (_: Throwable) {}
            return
        }
        if (state != NetworkInfo.State.CONNECTED && state != NetworkInfo.State.DISCONNECTED) return

        val pendingResult = goAsync()
        Thread {
            try {
                if (state == NetworkInfo.State.CONNECTED) {
                    recordConnection(context.applicationContext, bssid)
                } else {
                    recordDisconnection(context.applicationContext)
                }
            } catch (e: Exception) {
                Log.e(TAG, "WifiStateReceiver failed: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private fun recordDisconnection(context: Context) {
        ExtInfoTracker.cancel()
        try { HostnameSpoofer.onDisconnected(context) } catch (_: Throwable) {}
        val ssid = ConnectionEventLog.getLastConnectedSsid(context) ?: return
        val last = ConnectionEventLog.readAll(context).lastOrNull()
        // Не дублируем: система шлёт DISCONNECTED несколько раз подряд.
        if (last != null && last.ssid == ssid && last.eventType == ConnectionEventLog.TYPE_DISCONNECTED) return
        ConnectionEventLog.addEvent(
            context,
            ConnectionEventLog.Entry(System.currentTimeMillis(), ssid, ConnectionEventLog.TYPE_DISCONNECTED, null, null)
        )
    }

    private fun recordConnection(context: Context, bssid: String?) {
        val ssid = RootWifiControl.currentSsid() ?: return
        CurrentWifi.remember(context, ssid)
        try { HostnameSpoofer.onConnected(context, bssid, ssid) } catch (_: Throwable) {}
        val now = System.currentTimeMillis()
        val lastEvent = ConnectionEventLog.readAll(context).lastOrNull()
        val isDuplicate = lastEvent != null && lastEvent.ssid == ssid &&
            lastEvent.eventType == ConnectionEventLog.TYPE_CONNECTED

        val scanEntry = RootWifiControl.scanNetworks().firstOrNull { it.ssid == ssid }
        val width = IwScanReader.readChannelWidths()[ssid]

        val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val dhcp = wifiManager.dhcpInfo
        @Suppress("DEPRECATION")
        val linkSpeed = wifiManager.connectionInfo?.linkSpeed
        @Suppress("DEPRECATION")
        val rssi = scanEntry?.rssi ?: wifiManager.connectionInfo?.rssi?.takeIf { it > -127 }

        fun fmt(ip: Int?): String? = if (ip != null && ip != 0) Formatter.formatIpAddress(ip) else null
        val localIp = NetUtil.wifiIpv4(context) ?: fmt(dhcp?.ipAddress)

        NetworkSnapshotStore.save(
            context, ssid,
            NetworkSnapshotStore.Snapshot(
                connectedAt = now,
                ip = localIp,
                gateway = fmt(dhcp?.gateway),
                dns1 = fmt(dhcp?.dns1),
                dns2 = fmt(dhcp?.dns2),
                netmask = fmt(dhcp?.netmask),
                frequency = scanEntry?.frequency,
                channelWidthMhz = width,
                linkSpeedMbps = linkSpeed
            )
        )

        if (!isDuplicate) {
            ConnectionEventLog.addEvent(
                context,
                ConnectionEventLog.Entry(now, ssid, ConnectionEventLog.TYPE_CONNECTED, scanEntry?.frequency, width,
                    localIp, linkSpeed?.takeIf { it > 0 }, rssi)
            )
        }
        ConnectionEventLog.setLastConnectedSsid(context, ssid)
        if (!isDuplicate) DeviceLocation.captureAsync(context, ssid, now)
        ExtInfoTracker.onConnected(context, ssid, if (isDuplicate) lastEvent!!.timestamp else now)

        if (AppSettings.isConnectionLogEnabled(context) && !isDuplicate) {
            val timestamp = SimpleDateFormat("yyyy.MM.dd HH:mm:ss", Locale.getDefault()).format(now)
            val widthText = width?.let { "${it}МГц" } ?: "?МГц"
            val channelText = scanEntry?.frequency?.let { NetworkAdapter.frequencyToChannel(it) } ?: "?"
            val speedText = linkSpeed?.let { "${it}Мбит/с" } ?: "?Мбит/с"
            ConnectionLogFile.appendLine(context, "$timestamp - $ssid - $widthText канал $channelText $speedText")
        }
    }
}
