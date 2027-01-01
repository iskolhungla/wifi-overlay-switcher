package com.iskol.wifioverlay

import android.content.Context
import android.net.Network
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Внешний IP, провайдер и география — как их видит интернет из текущей Wi‑Fi сети. */
data class ExtInfo(val ip: String, val isp: String?, val geo: String?, val lat: Double? = null, val lon: Double? = null)

object ExtInfoFetcher {
    private fun geo(vararg p: String?): String? =
        p.filterNotNull().map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ").ifEmpty { null }

    /** Пробуем несколько публичных HTTPS‑сервисов по очереди. null — интернета нет/все сервисы недоступны. */
    /**
     * Внешний IPv4 (у двойного стека обычные сервисы отвечают по IPv6). Эти хосты имеют только IPv4‑адреса.
     * null — IPv4 нет (сеть только с IPv6) или сервисы недоступны.
     */
    private fun ipv4(net: Network?): String? =
        listOf("https://api.ipify.org", "https://ipv4.icanhazip.com", "https://v4.ident.me").firstNotNullOfOrNull { u ->
            try {
                NetUtil.getText(net, u, 6000).trim().takeIf { Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(it) }
            } catch (_: Exception) {
                null
            }
        }

    /** Пробуем несколько публичных HTTPS‑сервисов по очереди; адрес предпочитаем IPv4. */
    fun fetch(net: Network?): ExtInfo? {
        val v4 = ipv4(net)
        val p = v4?.let { "$it/" } ?: ""
        try {
            val o = JSONObject(NetUtil.getText(net, "https://ipwho.is/" + p))
            if (o.optBoolean("success", true) && o.optString("ip").isNotEmpty()) {
                val c = o.optJSONObject("connection")
                return ExtInfo(
                    o.getString("ip"),
                    c?.optString("isp")?.takeIf { it.isNotEmpty() } ?: c?.optString("org")?.takeIf { it.isNotEmpty() },
                    geo(o.optString("city"), o.optString("region"), o.optString("country")),
                    o.optDouble("latitude").takeIf { !it.isNaN() }, o.optDouble("longitude").takeIf { !it.isNaN() }
                )
            }
        } catch (_: Exception) {
        }
        try {
            val o = JSONObject(NetUtil.getText(net, "https://ipinfo.io/" + p + "json"))
            if (o.optString("ip").isNotEmpty()) {
                return ExtInfo(
                    o.getString("ip"), o.optString("org").takeIf { it.isNotEmpty() },
                    geo(o.optString("city"), o.optString("region"), o.optString("country")),
                    o.optString("loc").split(",").getOrNull(0)?.toDoubleOrNull(),
                    o.optString("loc").split(",").getOrNull(1)?.toDoubleOrNull()
                )
            }
        } catch (_: Exception) {
        }
        try {
            val o = JSONObject(NetUtil.getText(net, "https://ipapi.co/" + p + "json/"))
            if (o.optString("ip").isNotEmpty()) {
                return ExtInfo(
                    o.getString("ip"), o.optString("org").takeIf { it.isNotEmpty() },
                    geo(o.optString("city"), o.optString("region"), o.optString("country_name")),
                    o.optDouble("latitude").takeIf { !it.isNaN() }, o.optDouble("longitude").takeIf { !it.isNaN() }
                )
            }
        } catch (_: Exception) {
        }
        return null
    }
}

/**
 * При подключении к Wi‑Fi определяет внешний IP/провайдера/гео и дописывает в запись истории.
 * Нет интернета — повторы через 30 с, 1 мин, 5 мин, дальше каждые 10 мин (отсчёт от момента подключения).
 * Смена сети или отключение сбрасывают попытки; без Wi‑Fi ничего не измеряется.
 */
object ExtInfoTracker {
    private val pool = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "extinfo").apply { isDaemon = true } }
    private var future: ScheduledFuture<*>? = null
    private var gen = 0
    private var trackedSsid: String? = null

    private fun offsetSec(n: Int): Long = when (n) {
        0 -> 3; 1 -> 30; 2 -> 60; 3 -> 300; else -> 300L + 600L * (n - 3)
    }

    @Synchronized
    fun onConnected(context: Context, ssid: String, connectedAt: Long) {
        // Та же сеть уже отслеживается (повторное событие) — не сбрасываем счётчик попыток.
        if (trackedSsid == ssid && future != null) return
        cancelLocked()
        trackedSsid = ssid
        val g = gen
        schedule(context.applicationContext, ssid, connectedAt, 0, g)
    }

    @Synchronized
    fun cancel() = cancelLocked()

    private fun cancelLocked() {
        gen++
        future?.cancel(false)
        future = null
        trackedSsid = null
    }

    @Synchronized
    private fun schedule(ctx: Context, ssid: String, at: Long, n: Int, g: Int) {
        if (g != gen) return
        val delay = (at + offsetSec(n) * 1000 - System.currentTimeMillis()).coerceAtLeast(0)
        future = pool.schedule({ attempt(ctx, ssid, at, n, g) }, delay, TimeUnit.MILLISECONDS)
    }

    private fun attempt(ctx: Context, ssid: String, at: Long, n: Int, g: Int) {
        synchronized(this) { if (g != gen) return }
        val net = NetUtil.wifiNetwork(ctx)
        if (net == null) { // Wi‑Fi пропал — измерять не во что
            synchronized(this) { if (g == gen) cancelLocked() }
            return
        }
        val fetched = try { ExtInfoFetcher.fetch(net) } catch (_: Exception) { null }
        var stale = false
        synchronized(this) {
            if (g != gen) stale = true // за время запроса сеть сменилась — результат чужой, выбрасываем
            else if (fetched == null) schedule(ctx, ssid, at, n + 1, g)
            else future = null
        }
        if (stale || fetched == null) return
        val info: ExtInfo = fetched
        ConnectionEventLog.updateExt(ctx, at, ssid, info)
        if (AppSettings.isConnectionLogEnabled(ctx)) {
            val ts = SimpleDateFormat("yyyy.MM.dd HH:mm:ss", Locale.getDefault()).format(System.currentTimeMillis())
            ConnectionLogFile.appendLine(
                ctx, "$ts - $ssid - внешний IP ${info.ip}, ${info.isp ?: "провайдер ?"}, ${info.geo ?: "гео ?"}"
            )
        }
    }
}
