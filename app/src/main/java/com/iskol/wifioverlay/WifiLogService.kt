package com.iskol.wifioverlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.SupplicantState
import android.net.wifi.WifiInfo
import java.net.Inet4Address
import android.os.Handler
import android.os.Looper
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Держит подписку на смену состояния WiFi живой постоянно. Для этого действия
 * (android.net.wifi.STATE_CHANGE) статическая регистрация в манифесте не
 * работает начиная с Android 8 — доставляется только динамически
 * зарегистрированным приёмникам из живого процесса. Поэтому нужен отдельный
 * постоянно работающий сервис, не связанный с показом самого оверлея.
 *
 * Работает всегда (история подключений), автозапуск при перезагрузке (см. BootReceiver).
 *
 * Уведомление показывает текущую сеть: заголовок «WiFi overlay - <сеть>», вторая строка —
 * «IP, channel N, скорость». Обновляется ТОЛЬКО по событиям (смена состояния WiFi, включение
 * экрана) с задержкой на «устаканивание» — никакого опроса по таймеру, батарею не тратит.
 * Нажатие на уведомление открывает оверлей.
 */
class WifiLogService : Service() {

    companion object {
        private const val CHANNEL_ID = "wifi_log_channel"
        private const val NOTIF_ID = 2

        fun start(context: Context) {
            val intent = Intent(context, WifiLogService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WifiLogService::class.java))
        }
    }

    private val receiver = WifiStateReceiver()
    private val handler = Handler(Looper.getMainLooper())
    private val updateRunnable = Runnable { Thread { updateNotification() }.start() }

    private val infoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            scheduleUpdate()
        }
    }

    /** Два обновления: быстрое (после смены сети) и повторное — скорость линка устанавливается не сразу. */
    private fun scheduleUpdate() {
        handler.removeCallbacks(updateRunnable)
        handler.postDelayed(updateRunnable, 1500)
        handler.postDelayed(updateRunnable, 6000)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RootShell.init(this)
        startForegroundNotification()
        registerReceiver(receiver, IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION))
        registerReceiver(infoReceiver, IntentFilter().apply {
            addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(Intent.ACTION_SCREEN_ON)
        })
        scheduleUpdate()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.log_channel_name),
                NotificationManager.IMPORTANCE_MIN
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val tap = PendingIntent.getActivity(
            this, 1,
            Intent(this, ShowOverlayActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_wifi_tile)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(tap)
            .build()
    }

    private fun startForegroundNotification() {
        ensureChannel()
        val notification = buildNotification(getString(R.string.app_name), "…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun updateNotification() {
        // Название приложения система и так показывает строкой выше — в заголовке только сеть.
        var title = getString(R.string.notif_not_connected_title)
        var text = ""
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo
            val connected = info != null && info.networkId != -1 &&
                info.supplicantState == SupplicantState.COMPLETED
            if (connected) {
                var ssid = info.ssid?.trim('"') ?: ""
                if (ssid.isBlank() || ssid == "<unknown ssid>") {
                    ssid = RootWifiControl.currentSsid() ?: ""
                }
                title = ssid.ifBlank { getString(R.string.notif_unknown_network) }

                // Основной источник — WifiInfo; запасной — ConnectivityManager (LinkProperties и
                // WifiInfo из NetworkCapabilities), если система отдала нули.
                var ipStr: String? = null
                var freq = info.frequency
                var speed = info.linkSpeed
                val ipInt = info.ipAddress
                if (ipInt != 0) {
                    ipStr = "${ipInt and 0xff}.${(ipInt shr 8) and 0xff}.${(ipInt shr 16) and 0xff}.${(ipInt shr 24) and 0xff}"
                }
                try {
                    val cm = getSystemService(ConnectivityManager::class.java)
                    for (n in cm.allNetworks) {
                        val caps = cm.getNetworkCapabilities(n) ?: continue
                        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                        if (ipStr == null) {
                            ipStr = cm.getLinkProperties(n)?.linkAddresses
                                ?.firstOrNull { it.address is Inet4Address }?.address?.hostAddress
                        }
                        val ti = caps.transportInfo as? WifiInfo
                        if (ti != null) {
                            if (freq <= 0) freq = ti.frequency
                            if (speed <= 0) speed = ti.linkSpeed
                        }
                        break
                    }
                } catch (_: Exception) {
                }

                val parts = mutableListOf<String>()
                ipStr?.let { parts += it }
                if (freq > 0) parts += "channel ${NetworkAdapter.frequencyToChannel(freq)}"
                if (speed > 0) parts += "$speed Мбит/с"
                text = parts.joinToString(", ")
                RootShell.timingLog("[notif] ssid=$ssid ip=$ipStr freq=$freq speed=$speed")
            }
        } catch (_: Exception) {
        }
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(title, text))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(updateRunnable)
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(infoReceiver)
        } catch (_: Exception) {
        }
    }
}
