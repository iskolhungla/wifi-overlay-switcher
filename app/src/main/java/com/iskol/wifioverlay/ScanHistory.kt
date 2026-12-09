package com.iskol.wifioverlay

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * История сканов сети: последний лежит в рабочей папке, прошлые — в подпапке logs
 * (scan-ГГГГ.ММ.ДД-ЧЧ.мм.сс-[сеть].txt). Аннотации — строки, начинающиеся с «#»; приложение пишет их
 * в начало файла, а при чтении принимает «#»-строки из любого места файла.
 */
object ScanHistory {
    data class Entry(val path: String, val time: Long, val ssid: String, val note: String?)

    private val NAME_RE = Regex("""^scan-(\d{4}\.\d{2}\.\d{2}-\d{2}\.\d{2}\.\d{2})-\[(.*)\]\.txt$""")
    private const val SEP = "@@@SEP@@@"

    private fun safe(s: String) = s.replace(Regex("[/:*?\"<>|\\\\]"), "_")

    /** Список сканов, новые сверху. ssidFilter == null — все сети. Блокирующий. */
    fun list(context: Context, ssidFilter: String?): List<Entry> {
        val dir = AppSettings.getWorkDirectory(context)
        val last = "$dir/${LanScanner.LAST_FILE}"
        val cmd = "ls -1 \"$dir/logs\" 2>/dev/null; echo $SEP; " +
            "cd \"$dir/logs\" 2>/dev/null && grep -H -m1 '^#' scan-*.txt 2>/dev/null; echo $SEP; " +
            "[ -f \"$last\" ] && echo LAST; grep -m1 '^#' \"$last\" 2>/dev/null"
        val (_, out) = RootShell.execAsRoot(cmd, 10000)
        val parts = out.split(SEP)
        val names = parts.getOrNull(0).orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }
        val notes = HashMap<String, String>()
        parts.getOrNull(1).orEmpty().lines().forEach { l ->
            val i = l.indexOf(":#")
            if (i > 0) notes[l.substring(0, i)] = l.substring(i + 1).removePrefix("#").trim()
        }
        val lastPart = parts.getOrNull(2).orEmpty().lines().map { it.trim() }
        val fmt = SimpleDateFormat("yyyy.MM.dd-HH.mm.ss", Locale.US)
        val res = ArrayList<Entry>()
        for (n in names) {
            val m = NAME_RE.find(n) ?: continue
            val t = try { fmt.parse(m.groupValues[1])?.time ?: 0L } catch (_: Exception) { 0L }
            res.add(Entry("$dir/logs/$n", t, m.groupValues[2], notes[n]))
        }
        if (lastPart.firstOrNull() == "LAST") {
            val p = context.getSharedPreferences("wifi_overlay_lanscan", Context.MODE_PRIVATE)
            val note = lastPart.getOrNull(1)?.takeIf { it.startsWith("#") }?.removePrefix("#")?.trim()
            res.add(Entry(last, p.getLong("time", 0L), p.getString("ssid", "") ?: "", note))
        }
        val f = ssidFilter?.let { safe(it) }
        return res.filter { f == null || safe(it.ssid) == f }.sortedByDescending { it.time }
    }

    fun read(path: String): String {
        val (ok, out) = RootShell.execAsRoot("cat \"$path\"", 8000)
        return if (ok) out else ""
    }

    fun noteOf(text: String): String =
        text.lines().filter { it.startsWith("#") }.joinToString("\n") { it.removePrefix("#").removePrefix(" ") }

    fun bodyOf(text: String): String =
        text.lines().filter { !it.startsWith("#") }.joinToString("\n").trimStart('\n')

    /** Записывает аннотацию (каждая строка — с «# ») в начало файла, тело скана не меняется. */
    fun saveNote(context: Context, path: String, note: String): Boolean {
        val text = read(path)
        if (text.isEmpty()) return false
        val body = bodyOf(text)
        val noteLines = note.trimEnd().lines().filter { it.isNotBlank() || note.isNotBlank() }
        val out = StringBuilder()
        if (note.isNotBlank()) {
            noteLines.forEach { out.append("# ").append(it).append('\n') }
            out.append('\n')
        }
        out.append(body)
        val tmp = File(context.filesDir, "scan_note.tmp")
        tmp.writeText(out.toString())
        val (ok, _) = RootShell.execAsRoot("cp \"${tmp.absolutePath}\" \"$path\" && chmod 666 \"$path\"", 8000)
        tmp.delete()
        return ok
    }
}
