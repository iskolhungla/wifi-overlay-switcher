package com.iskol.wifioverlay

import android.net.Network
import org.json.JSONArray
import java.util.Random
import java.util.concurrent.atomic.AtomicLong

/** Клиент замера скорости для серверов LibreSpeed (ping / download / upload). */
object SpeedTest {
    private const val LIST_URL = "https://librespeed.org/backend-servers/servers.php"

    data class Server(val name: String, val sponsor: String?, val ping: String, val dl: String, val ul: String)
    class Cancel { @Volatile var stop = false }

    private fun abs(base: String, path: String): String {
        var b = base
        if (b.startsWith("//")) b = "https:$b"
        if (!b.endsWith("/")) b += "/"
        return when {
            path.startsWith("http") -> path
            path.startsWith("//") -> "https:$path"
            else -> b + path.trimStart('/')
        }
    }

    private const val PREFS = "wifi_overlay_speed"
    private const val WEEK_MS = 7L * 24 * 3600 * 1000

    /** Список серверов: из кэша, пока ему меньше недели; [force] — принудительно скачать заново. */
    fun servers(context: android.content.Context, net: Network?, force: Boolean): List<Server> {
        val sp = context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE)
        val raw = sp.getString("list", null)
        val at = sp.getLong("list_at", 0)
        if (!force && raw != null && System.currentTimeMillis() - at < WEEK_MS) {
            try { return parse(raw) } catch (_: Exception) {}
        }
        return try {
            val fresh = NetUtil.getText(net, LIST_URL, 12000)
            val l = parse(fresh)
            if (l.isNotEmpty()) sp.edit().putString("list", fresh).putLong("list_at", System.currentTimeMillis()).apply()
            l
        } catch (e: Exception) {
            // нет сети/сервис недоступен — лучше устаревший кэш, чем ничего
            if (raw != null) parse(raw) else throw e
        }
    }

    fun listAge(context: android.content.Context): Long =
        context.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE).getLong("list_at", 0)

    /** Быстрый пинг для сортировки: 1 прогревочный запрос (рукопожатие) + 3 замера; (пинг, джиттер) мс. */
    fun quickPing(net: Network?, s: Server): Pair<Double, Double>? {
        val t = ArrayList<Double>()
        for (i in 0 until 4) {
            val st = System.nanoTime()
            try {
                val c = NetUtil.open(net, s.ping + "?r=" + Math.random())
                c.connectTimeout = 2500; c.readTimeout = 2500
                c.inputStream.use { it.readBytes() }
                if (i > 0) t.add((System.nanoTime() - st) / 1e6)
            } catch (_: Exception) {
                if (i == 0) return null
            }
        }
        if (t.isEmpty()) return null
        val jitter = if (t.size > 1) t.zipWithNext { a, b -> Math.abs(a - b) }.average() else 0.0
        return Pair(t.average(), jitter)
    }

    private fun parse(raw: String): List<Server> {
        val arr = JSONArray(raw)
        val out = ArrayList<Server>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val base = o.optString("server")
            if (base.isEmpty() || base.startsWith("http://")) continue // открытый http запрещён системой
            val s = Server(
                o.optString("name", base), o.optString("sponsorName").ifEmpty { null },
                abs(base, o.optString("pingURL", "backend/empty.php")),
                abs(base, o.optString("dlURL", "backend/garbage.php")),
                abs(base, o.optString("ulURL", "backend/empty.php"))
            )
            out.add(s)
        }
        return out
    }

    /** (пинг мс, джиттер мс) либо null, если сервер недоступен. */
    fun ping(net: Network?, s: Server, cancel: Cancel): Pair<Double, Double>? {
        val t = ArrayList<Double>()
        repeat(9) {
            if (cancel.stop) return@repeat
            val st = System.nanoTime()
            try {
                val c = NetUtil.open(net, s.ping + "?r=" + Math.random())
                c.connectTimeout = 5000; c.readTimeout = 5000
                c.inputStream.use { it.readBytes() }
                t.add((System.nanoTime() - st) / 1e6)
            } catch (_: Exception) {
            }
        }
        if (t.size < 3) return null
        val x = t.drop(1) // первый запрос включает TLS‑рукопожатие
        val jitter = x.zipWithNext { a, b -> Math.abs(a - b) }.average()
        return Pair(x.average(), jitter)
    }

    private const val GRACE_MS = 1500L

    /** Общий цикл: потоки качают/отдают данные, основной поток раз в 300 мс считает скорость после «разгона». */
    private fun run(seconds: Int, cancel: Cancel, worker: (AtomicLong, Long) -> Unit, onProgress: (Double) -> Unit): Double? {
        val total = AtomicLong(0)
        val start = System.currentTimeMillis()
        val end = start + seconds * 1000L
        val threads = (1..4).map { Thread { try { worker(total, end) } catch (_: Exception) {} }.apply { start() } }
        var graceBytes = -1L
        var graceTime = 0L
        var last = 0.0
        while (System.currentTimeMillis() < end && !cancel.stop) {
            Thread.sleep(300)
            val now = System.currentTimeMillis()
            if (now - start >= GRACE_MS) {
                if (graceBytes < 0) { graceBytes = total.get(); graceTime = now }
                else if (now > graceTime) {
                    last = (total.get() - graceBytes) * 8.0 / ((now - graceTime) / 1000.0) / 1e6
                    onProgress(last)
                }
            }
        }
        cancel.stop = cancel.stop // потоки сами остановятся по времени
        threads.forEach { it.join(3000) }
        return if (cancel.stop || graceBytes < 0) null else last
    }

    fun download(net: Network?, s: Server, seconds: Int, cancel: Cancel, onProgress: (Double) -> Unit): Double? =
        run(seconds, cancel, { total, end ->
            val buf = ByteArray(65536)
            while (System.currentTimeMillis() < end && !cancel.stop) {
                val c = NetUtil.open(net, s.dl + "?r=" + Math.random() + "&ckSize=100")
                c.connectTimeout = 5000; c.readTimeout = 5000
                try {
                    c.inputStream.use { ins ->
                        while (System.currentTimeMillis() < end && !cancel.stop) {
                            val n = ins.read(buf)
                            if (n < 0) break
                            total.addAndGet(n.toLong())
                        }
                    }
                } finally { c.disconnect() }
            }
        }, onProgress)

    fun upload(net: Network?, s: Server, seconds: Int, cancel: Cancel, onProgress: (Double) -> Unit): Double? {
        val chunk = ByteArray(65536).also { Random().nextBytes(it) }
        val size = 8 * 1024 * 1024
        return run(seconds, cancel, { total, end ->
            while (System.currentTimeMillis() < end && !cancel.stop) {
                val c = NetUtil.open(net, s.ul + "?r=" + Math.random())
                c.connectTimeout = 5000; c.readTimeout = 10000
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/octet-stream")
                c.setFixedLengthStreamingMode(size)
                try {
                    c.outputStream.use { out ->
                        var sent = 0
                        while (sent < size && System.currentTimeMillis() < end && !cancel.stop) {
                            out.write(chunk); sent += chunk.size
                            total.addAndGet(chunk.size.toLong())
                        }
                    }
                    if (System.currentTimeMillis() < end && !cancel.stop) c.inputStream.use { it.readBytes() }
                } finally { c.disconnect() }
            }
        }, onProgress)
    }
}
