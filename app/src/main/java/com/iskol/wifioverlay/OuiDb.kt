package com.iskol.wifioverlay

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * База производителей по MAC (OUI, формат nmap-mac-prefixes: «ПРЕФИКС Производитель»).
 * Встроена в приложение; кнопка «Обновить» скачивает свежую (GitHub/nmap) в приватную копию и в рабочую папку.
 */
object OuiDb {
    private const val URL_SRC = "https://raw.githubusercontent.com/nmap/nmap/master/nmap-mac-prefixes"
    const val WORK_FILE = "WiFi_switch-mac_vendors.txt"
    private const val PREFS = "wifi_overlay_oui"

    @Volatile private var map: HashMap<String, String>? = null

    private fun privateFile(context: Context) = File(context.filesDir, "oui.txt")

    @Synchronized
    private fun load(context: Context): HashMap<String, String> {
        map?.let { return it }
        val m = HashMap<String, String>(70000)
        fun parse(lines: Sequence<String>) {
            for (line in lines) {
                if (line.isEmpty() || line[0] == '#') continue
                val i = line.indexOf(' ')
                if (i < 6) continue
                m[line.substring(0, i).uppercase()] = line.substring(i + 1).trim()
            }
        }
        val f = privateFile(context)
        if (f.exists()) f.bufferedReader().useLines { parse(it) }
        else context.assets.open("oui.txt").bufferedReader().useLines { parse(it) }
        map = m
        return m
    }

    /** Производитель по MAC. Адрес с «локально назначенным» битом — случайный (производителя нет). */
    fun vendor(context: Context, mac: String): String {
        val hex = mac.replace(":", "").uppercase()
        if (hex.length < 6) return "?"
        val b0 = hex.substring(0, 2).toInt(16)
        if (b0 and 0x02 != 0) return "Скрыт / рандомный MAC"
        val m = load(context)
        for (len in intArrayOf(9, 7, 6)) {
            if (hex.length >= len) m[hex.substring(0, len)]?.let { return it }
        }
        return "Неизвестный производитель"
    }

    fun dateLabel(context: Context): String {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val t = p.getLong("updated", 0L)
        if (t > 0 && privateFile(context).exists()) {
            return SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(t)) + " (обновлена)"
        }
        val d = try {
            context.assets.open("oui_date.txt").bufferedReader().readText().trim()
        } catch (_: Exception) {
            "?"
        }
        val parts = d.split("-")
        val pretty = if (parts.size == 3) "${parts[2]}.${parts[1]}.${parts[0]}" else d
        return "$pretty (встроенная)"
    }

    /** Скачивает свежую базу. Блокирующий. Возвращает (успех, сообщение). */
    fun update(context: Context): Pair<Boolean, String> {
        val tmp = File(context.filesDir, "oui.tmp")
        try {
            val c = URL(URL_SRC).openConnection() as HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 30000
            if (c.responseCode != 200) return false to "сервер ответил ${c.responseCode}"
            var count = 0
            tmp.bufferedWriter().use { w ->
                c.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        if (line.isBlank() || line[0] == '#') continue
                        w.write(line); w.newLine(); count++
                    }
                }
            }
            if (count < 10000) {
                tmp.delete()
                return false to "скачано слишком мало записей ($count)"
            }
            val f = privateFile(context)
            f.delete()
            if (!tmp.renameTo(f)) return false to "не удалось сохранить файл"
            map = null
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong("updated", System.currentTimeMillis()).apply()
            val dir = AppSettings.getWorkDirectory(context)
            RootShell.execAsRoot("mkdir -p \"$dir\" && cp \"${f.absolutePath}\" \"$dir/$WORK_FILE\" && chmod 666 \"$dir/$WORK_FILE\"", 15000)
            return true to "записей: $count"
        } catch (e: Exception) {
            tmp.delete()
            return false to (e.message ?: e.javaClass.simpleName)
        }
    }
}
