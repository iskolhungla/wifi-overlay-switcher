package com.iskol.wifioverlay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Полная история подключений/отключений по всем сетям — не только через наше
 * приложение, ловится фоновым WifiStateReceiver для любого источника
 * переключения. Размер ограничен настройкой (по умолчанию 512, старые вытесняются новыми).
 */
object ConnectionEventLog {
    private const val PREFS = "wifi_overlay_event_log"
    private const val KEY_EVENTS = "events"
    private const val KEY_LAST_SSID = "last_connected_ssid"

    const val TYPE_CONNECTED = "connected"
    const val TYPE_DISCONNECTED = "disconnected"

    data class Entry(
        val timestamp: Long,
        val ssid: String,
        val eventType: String,
        val frequency: Int?,
        val channelWidthMhz: Int?,
        val ip: String? = null,
        val speedMbps: Int? = null,
        val rssi: Int? = null
    )

    fun addEvent(context: Context, entry: Entry) {
        val events = readAll(context).toMutableList()
        events.add(entry)
        val max = AppSettings.getHistoryMaxEntries(context)
        while (events.size > max) {
            events.removeAt(0)
        }
        saveAll(context, events)
    }

    fun readAll(context: Context): List<Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_EVENTS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Entry(
                    timestamp = o.optLong("t"),
                    ssid = o.optString("s"),
                    eventType = o.optString("e"),
                    frequency = if (o.has("f")) o.getInt("f") else null,
                    channelWidthMhz = if (o.has("w")) o.getInt("w") else null,
                    ip = if (o.has("i")) o.getString("i") else null,
                    speedMbps = if (o.has("v")) o.getInt("v") else null,
                    rssi = if (o.has("r")) o.getInt("r") else null
                )
            }
        } catch (ex: Exception) {
            emptyList()
        }
    }

    fun readForSsid(context: Context, ssid: String): List<Entry> =
        readAll(context).filter { it.ssid == ssid }.sortedByDescending { it.timestamp }

    private fun saveAll(context: Context, events: List<Entry>) {
        val arr = JSONArray()
        events.forEach { e ->
            val o = JSONObject()
            o.put("t", e.timestamp)
            o.put("s", e.ssid)
            o.put("e", e.eventType)
            e.frequency?.let { o.put("f", it) }
            e.channelWidthMhz?.let { o.put("w", it) }
            e.ip?.let { o.put("i", it) }
            e.speedMbps?.let { o.put("v", it) }
            e.rssi?.let { o.put("r", it) }
            arr.put(o)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_EVENTS, arr.toString())
            .apply()
    }

    fun setLastConnectedSsid(context: Context, ssid: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_SSID, ssid)
            .apply()
    }

    fun getLastConnectedSsid(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SSID, null)
    }
}
