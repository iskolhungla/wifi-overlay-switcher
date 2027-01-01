package com.iskol.wifioverlay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** «Запомненные ГЕО точки»: параметры точки доступа + координаты места, где она была обнаружена. */
object GeoPoints {
    private const val PREFS = "wifi_overlay_geopoints"
    private const val KEY = "points"

    data class Point(
        val id: Long, val time: Long, val ssid: String, val bssid: String?, val secured: Boolean,
        val rssi: Int, val frequency: Int, val widthMhz: Int?, val lat: Double, val lon: Double, val note: String
    )

    @Synchronized
    fun all(context: Context): List<Point> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i ->
                val o = a.optJSONObject(i) ?: return@mapNotNull null
                Point(
                    o.getLong("id"), o.getLong("t"), o.getString("s"), o.optString("b").ifEmpty { null },
                    o.optBoolean("sec", true), o.optInt("r"), o.optInt("f"),
                    if (o.has("w")) o.getInt("w") else null, o.getDouble("la"), o.getDouble("lo"), o.optString("n")
                )
            }.sortedByDescending { it.time }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun save(context: Context, list: List<Point>) {
        val a = JSONArray()
        list.forEach { p ->
            a.put(JSONObject().apply {
                put("id", p.id); put("t", p.time); put("s", p.ssid); p.bssid?.let { put("b", it) }
                put("sec", p.secured); put("r", p.rssi); put("f", p.frequency); p.widthMhz?.let { put("w", it) }
                put("la", p.lat); put("lo", p.lon); put("n", p.note)
            })
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, a.toString()).apply()
    }

    fun add(context: Context, p: Point) = save(context, all(context) + p)
    fun remove(context: Context, id: Long) = save(context, all(context).filter { it.id != id })
    fun ssids(context: Context): Set<String> = all(context).map { it.ssid }.toSet()
}
