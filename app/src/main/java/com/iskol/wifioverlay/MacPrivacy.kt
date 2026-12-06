package com.iskol.wifioverlay

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Управление MAC-адресом, который телефон показывает сети, средствами Android (без root-команд
 * и без вмешательства в драйвер). Приложение привилегированное, поэтому может менять режим
 * рандомизации MAC для каждой сохранённой сети (WifiConfiguration.macRandomizationSetting):
 *   NONE            — настоящий MAC устройства (для доверенных сетей)
 *   PERSISTENT      — случайный, но постоянный для сети (поведение Android по умолчанию)
 *   NON_PERSISTENT  — новый случайный MAC при каждом подключении (Android 13+)
 * Аналог скрипта для Raspberry: доверенные сети — одно поведение, чужие — другое.
 * Изменение вступает в силу при следующем подключении к сети.
 */
object MacPrivacy {
    const val NONE = 0
    const val PERSISTENT = 1
    const val NON_PERSISTENT = 2

    data class Result(val total: Int, val updated: Int, val failed: Int, val trusted: Int, val note: String)

    private const val FIELD = "macRandomizationSetting"

    @Volatile
    private var bypassDone = false

    private fun ensureBypass() {
        if (bypassDone) return
        try {
            HiddenApiBypass.addHiddenApiExemptions("Landroid/net/wifi/")
        } catch (_: Throwable) {
        }
        bypassDone = true
    }

    /**
     * Сохранённые сети из системы. Сначала скрытый getPrivilegedConfiguredNetworks()
     * (для приложений с NETWORK_SETTINGS), затем обычный getConfiguredNetworks().
     * Подробности пишет в timing-лог — на HyperOS обычный метод отдаёт пустой список.
     */
    @Suppress("DEPRECATION")
    fun savedConfigs(context: Context, wm: WifiManager): List<WifiConfiguration> {
        ensureBypass()
        val perms = listOf(
            "android.permission.NETWORK_SETTINGS",
            "android.permission.NETWORK_SETUP_WIZARD",
            "android.permission.OVERRIDE_WIFI_CONFIG",
            "android.permission.ACCESS_FINE_LOCATION"
        ).joinToString(" ") {
            "${it.substringAfterLast('.')}=" +
                (context.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        var priv: List<WifiConfiguration>? = null
        var privErr: String? = null
        try {
            val m = WifiManager::class.java.getMethod("getPrivilegedConfiguredNetworks")
            @Suppress("UNCHECKED_CAST")
            priv = m.invoke(wm) as? List<WifiConfiguration>
        } catch (e: Throwable) {
            privErr = (e.cause ?: e).toString()
        }
        var plain: List<WifiConfiguration>? = null
        var plainErr: String? = null
        try {
            plain = wm.configuredNetworks
        } catch (e: Throwable) {
            plainErr = e.toString()
        }
        RootShell.timingLog(
            "[mac] list perms: $perms | privileged=${priv?.size} ${privErr ?: ""} | plain=${plain?.size} ${plainErr ?: ""}"
        )
        return when {
            !priv.isNullOrEmpty() -> priv
            !plain.isNullOrEmpty() -> plain
            else -> emptyList()
        }
    }

    fun desiredSetting(context: Context, ssid: String, trusted: Set<String>): Int = when {
        ssid in trusted -> NONE
        AppSettings.isMacUntrustedNonPersistent(context) -> NON_PERSISTENT
        else -> PERSISTENT
    }

    private fun readSetting(cfg: WifiConfiguration): Int? = try {
        cfg.javaClass.getField(FIELD).getInt(cfg)
    } catch (_: Throwable) {
        null
    }

    private fun writeSetting(cfg: WifiConfiguration, value: Int): Boolean = try {
        cfg.javaClass.getField(FIELD).setInt(cfg, value)
        true
    } catch (_: Throwable) {
        false
    }

    /** Для новой конфигурации при подключении через наше приложение (блокирующий: читает файл списка). */
    fun applyToConfig(context: Context, cfg: WifiConfiguration, ssid: String) {
        if (!AppSettings.isMacPrivacyEnabled(context)) return
        ensureBypass()
        val trusted = ListFileStore.read(context, ListFileStore.TRUSTED).toSet()
        val want = desiredSetting(context, ssid, trusted)
        val ok = writeSetting(cfg, want)
        RootShell.timingLog("[mac] connect ssid=$ssid want=$want applied=$ok")
    }

    private const val POLICY_DIR = "/data/adb/wifioverlay"
    private const val POLICY_FILE = "$POLICY_DIR/mac_policy.txt"

    private fun xmlEscape(v: String) = v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun readPolicyLines(): List<String> {
        val (ok, out) = RootShell.execAsRoot("cat $POLICY_FILE", 5000)
        return if (ok) out.lines().filter { it.isNotBlank() } else emptyList()
    }

    private fun writePolicyLines(context: Context, lines: List<String>): Boolean {
        val tmp = java.io.File(context.filesDir, "mac_policy.tmp")
        tmp.writeText(lines.joinToString("\n") + "\n")
        val (ok, _) = RootShell.execAsRoot(
            "mkdir -p $POLICY_DIR && cp \"${tmp.absolutePath}\" $POLICY_FILE && chmod 600 $POLICY_FILE", 8000
        )
        tmp.delete()
        return ok
    }

    /**
     * Записывает файл политики для post-fs-data.sh модуля: он при следующей загрузке правит
     * WifiConfigStore.xml до старта системы (приложению система не даёт менять чужие сохранённые
     * сети: нет права NETWORK_SETTINGS). Строки «F» (забыть сеть) сохраняются.
     */
    fun applyToSaved(context: Context): Result {
        val trusted = ListFileStore.read(context, ListFileStore.TRUSTED)
        // Система при загрузке сохраняет только значение 0 («настоящий MAC»); 1 и 2 сбрасывает в 3 («авто»).
        // Поэтому в файле: доверенные → 0, остальные → 3 (авто: случайный MAC, постоянный для сети).
        val mode = if (AppSettings.isMacPrivacyEnabled(context)) "3" else "keep"
        val forgets = readPolicyLines().filter { it.startsWith("F\t") }
        val lines = mutableListOf("default=$mode")
        trusted.forEach { lines.add("T\t" + xmlEscape(it)) }
        macEntries(context).forEach { (ssid, mac) -> lines.add("M\t" + xmlEscape(ssid) + "\t" + mac) }
        lines.addAll(forgets)
        val ok = writePolicyLines(context, lines)
        RootShell.timingLog("[mac] policy written ok=$ok mode=$mode trusted=${trusted.size} forget=${forgets.size}")
        return Result(0, 0, if (ok) 0 else 1, trusted.size, if (ok) "" else "не удалось записать файл политики (root)")
    }

    private val MAC_RE = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

    /** Подменные MAC из mac_addresses.txt: имя сети → MAC (только корректные, не multicast). */
    fun macEntries(context: Context): Map<String, String> {
        val out = linkedMapOf<String, String>()
        ListFileStore.read(context, ListFileStore.MAC_ADDRESSES).forEach { line ->
            val i = line.lastIndexOf('=')
            if (i <= 0) return@forEach
            val ssid = line.substring(0, i).trim()
            val mac = line.substring(i + 1).trim().lowercase()
            if (ssid.isNotEmpty() && MAC_RE.matches(mac) && (mac.substring(0, 2).toInt(16) and 1) == 0) out[ssid] = mac
        }
        return out
    }

    /** Новый случайный MAC: одноадресный, локально назначенный. */
    fun generateMac(): String {
        val b = ByteArray(6)
        java.security.SecureRandom().nextBytes(b)
        b[0] = ((b[0].toInt() and 0xFE) or 0x02).toByte()
        return b.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Записывает/заменяет MAC сети в mac_addresses.txt и возвращает его. Блокирующий. */
    fun setNetworkMac(context: Context, ssid: String, mac: String = generateMac()): String {
        val raw = ListFileStore.readRaw(context, ListFileStore.MAC_ADDRESSES)
        val kept = raw.lines().filter { l ->
            val t = l.trim()
            t.startsWith("#") || t.isEmpty() || t.lastIndexOf('=').let { i -> i <= 0 || t.substring(0, i).trim() != ssid }
        }
        val text = kept.joinToString("\n").trimEnd() + "\n$ssid = $mac\n"
        ListFileStore.write(context, ListFileStore.MAC_ADDRESSES, text)
        return mac
    }

    /** Ставит сеть в очередь на удаление при следующей загрузке (см. [applyToSaved]). */
    fun queueForget(context: Context, ssid: String): Boolean {
        val lines = readPolicyLines().toMutableList()
        val entry = "F\t" + xmlEscape(ssid)
        if (lines.none { it.startsWith("default=") }) lines.add(0, "default=keep")
        if (entry !in lines) lines.add(entry)
        val ok = writePolicyLines(context, lines)
        RootShell.timingLog("[forget] queued ssid=$ssid ok=$ok")
        return ok
    }
}
