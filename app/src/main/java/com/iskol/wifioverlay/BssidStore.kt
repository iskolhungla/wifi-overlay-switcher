package com.iskol.wifioverlay

import android.content.Context
import org.json.JSONObject

/** Соответствие BSSID точки доступа → имя сети. Нужно, чтобы по BSSID из события подключения сразу знать сеть. */
object BssidStore {
    private const val PREFS = "wifi_overlay_bssid"
    private const val KEY = "map"
    private const val MAX = 800

    @Volatile private var cache: MutableMap<String, String>? = null

    private fun load(context: Context): MutableMap<String, String> {
        cache?.let { return it }
        val m = linkedMapOf<String, String>()
        try {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            if (raw != null) {
                val o = JSONObject(raw)
                o.keys().forEach { m[it] = o.getString(it) }
            }
        } catch (_: Exception) {
        }
        cache = m
        return m
    }

    fun get(context: Context, bssid: String?): String? =
        if (bssid.isNullOrBlank()) null else synchronized(this) { load(context)[bssid.lowercase()] }

    fun learn(context: Context, pairs: List<Pair<String, String>>) {
        if (pairs.isEmpty()) return
        synchronized(this) {
            val m = load(context)
            var changed = false
            for ((b, s) in pairs) {
                if (b.isBlank() || s.isBlank()) continue
                val key = b.lowercase()
                if (m[key] != s) { m.remove(key); m[key] = s; changed = true }
            }
            if (!changed) return
            while (m.size > MAX) m.remove(m.keys.first())
            val o = JSONObject()
            m.forEach { (k, v) -> o.put(k, v) }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
        }
    }
}
