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
        val rssi: Int? = null,
        val extIp: String? = null,
        val isp: String? = null,
        val geo: String? = null,
        val lat: Double? = null,
        val lon: Double? = null,
        val testDl: Double? = null,
        val testUl: Double? = null,
        val testPing: Double? = null,
        val testServer: String? = null,
        val devLat: Double? = null,
        val devLon: Double? = null,
        val devNote: String? = null
    )

    @Synchronized
    fun addEvent(context: Context, entry: Entry) {
        val events = readAll(context).toMutableList()
        events.add(entry)
        val max = AppSettings.getHistoryMaxEntries(context)
        while (events.size > max) {
            events.removeAt(0)
        }
        saveAll(context, events)
    }

    /** Дописывает внешний IP/провайдера/гео в запись подключения с меткой [ts]. */
    @Synchronized
    fun updateExt(context: Context, ts: Long, ssid: String, info: ExtInfo) {
        val events = readAll(context).toMutableList()
        val i = events.indexOfLast { it.timestamp == ts && it.ssid == ssid && it.eventType == TYPE_CONNECTED }
        if (i < 0) return
        events[i] = events[i].copy(extIp = info.ip, isp = info.isp, geo = info.geo, lat = info.lat, lon = info.lon)
        saveAll(context, events)
    }

    /** Результат замера скорости — в запись текущего (последнего) подключения к [ssid]. */
    @Synchronized
    fun updateSpeed(context: Context, ssid: String, ping: Double?, dl: Double?, ul: Double?, server: String?): Boolean {
        val events = readAll(context).toMutableList()
        val i = events.indexOfLast { it.ssid == ssid }
        if (i < 0 || events[i].eventType != TYPE_CONNECTED) return false // уже отключились — писать некуда
        events[i] = events[i].copy(testDl = dl, testUl = ul, testPing = ping, testServer = server)
        saveAll(context, events)
        return true
    }

    @Synchronized
    fun updateDevLoc(context: Context, ts: Long, ssid: String, fix: DeviceLocation.Fix) {
        val events = readAll(context).toMutableList()
        val i = events.indexOfLast { it.timestamp == ts && it.ssid == ssid && it.eventType == TYPE_CONNECTED }
        if (i < 0) return
        events[i] = events[i].copy(devLat = fix.lat, devLon = fix.lon, devNote = fix.note)
        saveAll(context, events)
    }

    fun lastSpeed(context: Context, ssid: String): Entry? =
        readForSsid(context, ssid).firstOrNull { it.eventType == TYPE_CONNECTED && it.testDl != null }

    /** Ближайшая к моменту [time] запись подключения к сети с координатами (для карты у истории сканов). */
    fun geoFor(context: Context, ssid: String, time: Long): Entry? {
        val l = readForSsid(context, ssid).filter { it.eventType == TYPE_CONNECTED && ((it.lat != null && it.lon != null) || it.devLat != null) }
        return l.firstOrNull { it.timestamp <= time } ?: l.lastOrNull()
    }

    /** Последняя запись подключения к сети, где известен внешний IP. */
    fun lastExt(context: Context, ssid: String): Entry? =
        readForSsid(context, ssid).firstOrNull { it.eventType == TYPE_CONNECTED && it.extIp != null }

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
                    rssi = if (o.has("r")) o.getInt("r") else null,
                    extIp = if (o.has("x")) o.getString("x") else null,
                    isp = if (o.has("p")) o.getString("p") else null,
                    geo = if (o.has("g")) o.getString("g") else null,
                    lat = if (o.has("la")) o.getDouble("la") else null,
                    lon = if (o.has("lo")) o.getDouble("lo") else null,
                    testDl = if (o.has("d")) o.getDouble("d") else null,
                    testUl = if (o.has("u")) o.getDouble("u") else null,
                    testPing = if (o.has("q")) o.getDouble("q") else null,
                    testServer = if (o.has("m")) o.getString("m") else null,
                    devLat = if (o.has("dla")) o.getDouble("dla") else null,
                    devLon = if (o.has("dlo")) o.getDouble("dlo") else null,
                    devNote = if (o.has("dn")) o.getString("dn") else null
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
            e.extIp?.let { o.put("x", it) }
            e.isp?.let { o.put("p", it) }
            e.geo?.let { o.put("g", it) }
            e.lat?.let { o.put("la", it) }
            e.lon?.let { o.put("lo", it) }
            e.testDl?.let { o.put("d", it) }
            e.testUl?.let { o.put("u", it) }
            e.testPing?.let { o.put("q", it) }
            e.testServer?.let { o.put("m", it) }
            e.devLat?.let { o.put("dla", it) }
            e.devLon?.let { o.put("dlo", it) }
            e.devNote?.let { o.put("dn", it) }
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
