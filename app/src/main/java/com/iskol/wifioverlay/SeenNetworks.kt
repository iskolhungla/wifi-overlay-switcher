package com.iskol.wifioverlay

import android.content.Context
import org.json.JSONObject

/**
 * Сети, найденные прошлыми сканами: последнее время, сигнал, частота, ширина. Нужны, чтобы показывать
 * «архивные» точки, которые редко шлют маяки и не попали в текущий скан (можно попробовать подключиться).
 */
object SeenNetworks {
    private const val PREFS = "wifi_overlay_seen"
    private const val KEY = "seen"
    private const val KEEP_MS = 30L * 24 * 3600 * 1000
    private const val MAX = 600

    data class Seen(
        val ssid: String, val time: Long, val rssi: Int, val frequency: Int,
        val widthMhz: Int?, val secured: Boolean
    )

    @Synchronized
    private fun load(context: Context): MutableMap<String, Seen> {
        val m = linkedMapOf<String, Seen>()
        try {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return m
            val o = JSONObject(raw)
            o.keys().forEach { ssid ->
                val e = o.getJSONObject(ssid)
                m[ssid] = Seen(
                    ssid, e.getLong("t"), e.getInt("r"), e.getInt("f"),
                    if (e.has("w")) e.getInt("w") else null, e.optBoolean("s", true)
                )
            }
        } catch (_: Exception) {
        }
        return m
    }

    @Synchronized
    fun record(context: Context, items: List<NetworkItem>) {
        if (items.isEmpty()) return
        val m = load(context)
        val now = System.currentTimeMillis()
        items.forEach { m[it.ssid] = Seen(it.ssid, now, it.level, it.frequency, it.channelWidthMhz, it.isSecured) }
        val fresh = m.values.filter { now - it.time < KEEP_MS }.sortedByDescending { it.time }.take(MAX)
        val o = JSONObject()
        fresh.forEach { s ->
            val e = JSONObject()
            e.put("t", s.time); e.put("r", s.rssi); e.put("f", s.frequency); e.put("s", s.secured)
            s.widthMhz?.let { e.put("w", it) }
            o.put(s.ssid, e)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
    }

    /** Сети, виденные за последние [hours] часов и не входящие в [exclude]; свежие сверху. */
    fun recent(context: Context, hours: Int, exclude: Set<String>): List<Seen> {
        val limit = System.currentTimeMillis() - hours * 3600_000L
        return load(context).values.filter { it.time >= limit && it.ssid !in exclude }.sortedByDescending { it.time }
    }
}
