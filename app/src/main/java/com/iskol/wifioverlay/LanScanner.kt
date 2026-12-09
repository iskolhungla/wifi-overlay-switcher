package com.iskol.wifioverlay

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Сканер локальной сети без внешних утилит (всё на Kotlin, ничего не нужно класть в модуль):
 * 1) «будим» все адреса подсети UDP-запросом NetBIOS (ядро делает ARP, а Windows-устройства отвечают именем);
 * 2) читаем таблицу соседей (`ip neigh`, через root) — оттуда MAC-адреса живых устройств;
 * 3) недостающие имена — mDNS (unicast PTR) и обратный DNS;
 * 4) производитель — по базе OUI, своё название — из файла WiFi_switch-lan-devices.txt.
 */
object LanScanner {
    data class Row(
        val ip: String, val mac: String, val custom: String?, val host: String?,
        val vendor: String, val own: Boolean
    )

    data class Result(val ssid: String, val cidr: String, val rows: List<Row>, val note: String, val time: Long)

    private const val PREFS = "wifi_overlay_lanscan"
    const val LAST_FILE = "WiFi_switch-lan-last_scan.txt"

    private fun ipToLong(ip: String): Long =
        ip.split(".").fold(0L) { acc, p -> (acc shl 8) or p.toLong() }

    private fun longToIp(v: Long) = "${(v shr 24) and 255}.${(v shr 16) and 255}.${(v shr 8) and 255}.${v and 255}"

    // ---- NetBIOS (UDP 137) ----
    private val NB_QUERY: ByteArray = run {
        val b = ArrayList<Byte>()
        listOf(0x13, 0x37, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0).forEach { b.add(it.toByte()) }
        b.add(0x20)
        "CK".forEach { b.add(it.code.toByte()) }
        repeat(30) { b.add('A'.code.toByte()) }
        b.add(0)
        listOf(0, 0x21, 0, 1).forEach { b.add(it.toByte()) }
        b.toByteArray()
    }

    private fun parseNetbios(d: ByteArray, len: Int): String? {
        if (len < 58) return null
        val n = d[56].toInt() and 0xFF
        for (i in 0 until n) {
            val base = 57 + i * 18
            if (base + 18 > len) break
            val type = d[base + 15].toInt() and 0xFF
            val flags = ((d[base + 16].toInt() and 0xFF) shl 8) or (d[base + 17].toInt() and 0xFF)
            if (type == 0 && flags and 0x8000 == 0) {
                val name = String(d, base, 15, Charsets.ISO_8859_1).trim()
                if (name.isNotEmpty()) return name
            }
        }
        return null
    }

    private fun netbios(ip: String): String? = try {
        DatagramSocket().use { s ->
            s.soTimeout = 900
            s.send(DatagramPacket(NB_QUERY, NB_QUERY.size, InetAddress.getByName(ip), 137))
            val buf = ByteArray(600)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            parseNetbios(buf, p.length)
        }
    } catch (_: SocketTimeoutException) {
        null
    } catch (_: Exception) {
        null
    }

    // ---- mDNS unicast PTR (UDP 5353) ----
    private fun mdnsQuery(ip: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        listOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0).forEach { out.write(it) }
        ip.split(".").reversed().forEach { part -> out.write(part.length); out.write(part.toByteArray()) }
        out.write(7); out.write("in-addr".toByteArray())
        out.write(4); out.write("arpa".toByteArray())
        out.write(0)
        listOf(0, 12, 0x80, 1).forEach { out.write(it) }
        return out.toByteArray()
    }

    /** Читает DNS-имя с поддержкой сжатия; возвращает (имя, смещение после имени). */
    private fun readName(b: ByteArray, start: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var pos = start
        var end = -1
        var hops = 0
        while (pos < b.size && hops < 20) {
            val l = b[pos].toInt() and 0xFF
            if (l == 0) { if (end < 0) end = pos + 1; break }
            if (l and 0xC0 == 0xC0) {
                if (pos + 1 >= b.size) break
                if (end < 0) end = pos + 2
                pos = ((l and 0x3F) shl 8) or (b[pos + 1].toInt() and 0xFF)
                hops++
                continue
            }
            if (pos + 1 + l > b.size) break
            sb.append(String(b, pos + 1, l, Charsets.UTF_8)).append('.')
            pos += 1 + l
        }
        return sb.toString().trimEnd('.') to (if (end < 0) pos else end)
    }

    private fun mdns(ip: String): String? = try {
        DatagramSocket().use { s ->
            s.soTimeout = 800
            val q = mdnsQuery(ip)
            s.send(DatagramPacket(q, q.size, InetAddress.getByName(ip), 5353))
            val buf = ByteArray(1500)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            val d = buf.copyOf(p.length)
            val an = ((d[6].toInt() and 0xFF) shl 8) or (d[7].toInt() and 0xFF)
            val qd = ((d[4].toInt() and 0xFF) shl 8) or (d[5].toInt() and 0xFF)
            var pos = 12
            repeat(qd) { pos = readName(d, pos).second + 4 }
            var res: String? = null
            for (i in 0 until an) {
                if (pos >= d.size) break
                pos = readName(d, pos).second
                if (pos + 10 > d.size) break
                val type = ((d[pos].toInt() and 0xFF) shl 8) or (d[pos + 1].toInt() and 0xFF)
                val rdlen = ((d[pos + 8].toInt() and 0xFF) shl 8) or (d[pos + 9].toInt() and 0xFF)
                pos += 10
                if (type == 12) { res = readName(d, pos).first; break }
                pos += rdlen
            }
            res?.removeSuffix(".local")?.ifBlank { null }
        }
    } catch (_: Exception) {
        null
    }

    private fun parseCustom(context: Context): Map<String, String> {
        val out = HashMap<String, String>()
        ListFileStore.read(context, ListFileStore.LAN_DEVICES).forEach { line ->
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size == 2) out[parts[0].lowercase()] = parts[1].trim()
        }
        return out
    }

    private data class Wifi(val ip: String, val prefix: Int)

    private fun currentWifi(context: Context): Wifi? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val la = cm.getLinkProperties(n)?.linkAddresses?.firstOrNull { it.address is Inet4Address } ?: continue
            return Wifi(la.address.hostAddress ?: continue, la.prefixLength)
        }
        return null
    }

    /** Полное сканирование. Блокирующий (10–20 с); progress вызывается из рабочего потока. */
    fun scan(context: Context, ssid: String, progress: (String) -> Unit): Result {
        val w = currentWifi(context) ?: return Result(ssid, "", emptyList(), "нет подключения к Wi-Fi с IPv4-адресом", System.currentTimeMillis())
        val ownIp = w.ip
        var prefix = w.prefix
        var note = ""
        if (prefix < 24) { prefix = 24; note = "подсеть больше /24 — просканирован только /24 вокруг твоего адреса" }
        if (prefix > 30) prefix = 30
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val net = ipToLong(ownIp) and mask
        val bcast = net or (mask.inv() and 0xFFFFFFFFL)
        val cidr = "${longToIp(net)}/$prefix"
        val targets = (net + 1 until bcast).map { longToIp(it) }.filter { it != ownIp }

        // 1) будим + NetBIOS
        progress("Будим устройства (${targets.size} адресов)…")
        val pool = Executors.newFixedThreadPool(64)
        val nbNames = java.util.concurrent.ConcurrentHashMap<String, String>()
        try {
            val futures = targets.map { ip -> pool.submit(Runnable { netbios(ip)?.let { nbNames[ip] = it } }) }
            futures.forEach { try { it.get(20, TimeUnit.SECONDS) } catch (_: Exception) {} }

            // 2) таблица соседей
            progress("Читаю таблицу соседей…")
            val neigh = LinkedHashMap<String, String>()
            val (ok, out) = RootShell.execAsRoot("ip neigh show", 6000)
            if (ok) {
                val re = Regex("""^(\d+\.\d+\.\d+\.\d+)\s+.*lladdr\s+([0-9a-fA-F:]{17})\s+(\S+)""")
                for (line in out.lines()) {
                    val m = re.find(line.trim()) ?: continue
                    val ip = m.groupValues[1]
                    val st = m.groupValues[3]
                    if (st == "FAILED" || st == "INCOMPLETE") continue
                    val l = ipToLong(ip)
                    if (l <= net || l >= bcast || ip == ownIp) continue
                    neigh[ip] = m.groupValues[2].lowercase()
                }
            }

            // 3) имена: NetBIOS → mDNS → обратный DNS
            progress("Определяю имена (${neigh.size} устройств)…")
            val names = HashMap<String, String>(nbNames)
            val need = neigh.keys.filter { it !in names }
            val nf = need.map { ip ->
                ip to pool.submit(Callable {
                    mdns(ip) ?: run {
                        val f = Executors.newSingleThreadExecutor()
                        try {
                            val h = f.submit(Callable { InetAddress.getByName(ip).canonicalHostName }).get(1500, TimeUnit.MILLISECONDS)
                            if (h != null && h != ip) h.substringBefore('.') else null
                        } catch (_: Exception) {
                            null
                        } finally {
                            f.shutdownNow()
                        }
                    }
                })
            }
            nf.forEach { (ip, f) -> try { f.get(5, TimeUnit.SECONDS)?.let { names[ip] = it } } catch (_: Exception) {} }

            // 4) сборка
            val custom = parseCustom(context)
            val rows = ArrayList<Row>()
            val ownMac = readOwnMac()
            val ownHost = try { Settings.Global.getString(context.contentResolver, "device_name") } catch (_: Exception) { null }
            rows.add(Row(ownIp, ownMac, custom[ownMac], ownHost, "Этот девайс", true))
            neigh.entries.sortedBy { ipToLong(it.key) }.forEach { (ip, mac) ->
                rows.add(Row(ip, mac, custom[mac], names[ip], OuiDb.vendor(context, mac), false))
            }
            return Result(ssid, cidr, rows, note, System.currentTimeMillis())
        } finally {
            pool.shutdownNow()
        }
    }

    /** Задаёт (или удаляет, если имя пустое) своё название устройства в WiFi_switch-lan-devices.txt. Блокирующий. */
    fun setCustomName(context: Context, mac: String, name: String) {
        val m = mac.lowercase()
        val raw = ListFileStore.readRaw(context, ListFileStore.LAN_DEVICES)
        val kept = raw.lines().filter { l ->
            val t = l.trim()
            t.isEmpty() || t.startsWith("#") || t.split(Regex("\\s+"))[0].lowercase() != m
        }
        var text = kept.joinToString("\n").trimEnd() + "\n"
        if (name.isNotBlank()) text += "$m    ${name.trim()}\n"
        ListFileStore.write(context, ListFileStore.LAN_DEVICES, text)
    }

    private fun readOwnMac(): String {
        val (ok, out) = RootShell.execAsRoot("cat /sys/class/net/wlan0/address", 3000)
        return if (ok && out.trim().length == 17) out.trim().lowercase() else "?"
    }

    private fun safe(s: String) = s.replace(Regex("[/:*?\"<>|\\\\]"), "_")

    /** Текст результата (для файла и копирования). */
    fun format(r: Result): String {
        val sb = StringBuilder()
        val bar = "=".repeat(60)
        sb.append(bar).append('\n')
        sb.append("ДАТА СКАНА: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(r.time))).append('\n')
        sb.append("WI-FI СЕТЬ: ").append(r.ssid).append(" (").append(r.cidr).append(")\n")
        if (r.note.isNotEmpty()) sb.append("Примечание: ").append(r.note).append('\n')
        sb.append("Найдено устройств: ").append(r.rows.size).append('\n')
        sb.append(bar).append("\n\n")
        r.rows.forEach { row ->
            sb.append(row.ip).append("  ").append(row.mac).append(if (row.own) "  (этот девайс)" else "").append('\n')
            sb.append("  База:    ").append(row.custom ?: "-").append('\n')
            sb.append("  Хост:    ").append(row.host ?: "-").append('\n')
            sb.append("  Вендор:  ").append(row.vendor).append("\n\n")
        }
        return sb.toString()
    }

    /**
     * Сохраняет результат: предыдущий «последний скан» уходит в подпапку logs
     * (scan-ДАТА-[сеть].txt), новый ложится в рабочую папку. Блокирующий.
     */
    fun save(context: Context, r: Result) {
        try {
            val dir = AppSettings.getWorkDirectory(context)
            val last = "$dir/$LAST_FILE"
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val prevTime = p.getLong("time", 0L)
            val prevSsid = p.getString("ssid", null)
            val archive = if (prevTime > 0 && prevSsid != null) {
                "scan-" + SimpleDateFormat("yyyy.MM.dd-HH.mm.ss", Locale.getDefault()).format(Date(prevTime)) + "-[" + safe(prevSsid) + "].txt"
            } else {
                "scan-" + SimpleDateFormat("yyyy.MM.dd-HH.mm.ss", Locale.getDefault()).format(Date()) + "-[previous].txt"
            }
            RootShell.execAsRoot(
                "mkdir -p \"$dir/logs\" && [ -f \"$last\" ] && mv \"$last\" \"$dir/logs/$archive\" && chmod 666 \"$dir/logs/$archive\"", 8000
            )
            val tmp = java.io.File(context.filesDir, "lan_last.tmp")
            tmp.writeText(format(r))
            RootShell.execAsRoot("mkdir -p \"$dir\" && cp \"${tmp.absolutePath}\" \"$last\" && chmod 666 \"$last\"", 8000)
            tmp.delete()
            p.edit().putLong("time", r.time).putString("ssid", r.ssid).apply()
        } catch (_: Exception) {
        }
    }
}
