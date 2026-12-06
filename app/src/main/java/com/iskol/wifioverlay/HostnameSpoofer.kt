package com.iskol.wifioverlay

import android.content.Context
import android.provider.Settings
import java.util.concurrent.ConcurrentHashMap

/**
 * Подмена имени устройства, которое телефон сообщает роутеру по DHCP (hostname).
 * Проверено на этом телефоне: `settings put global device_name X` → роутер показывает X.
 * Логика:
 *  - пока ни к чему не подключены (и по умолчанию) в device_name стоит случайное «фейковое» имя из общего списка:
 *    настоящее имя никогда не уйдёт в чужую сеть;
 *  - при начале подключения система присылает BSSID — по нему (BssidStore) узнаём сеть и до DHCP ставим:
 *    доверенная → настоящее имя; иначе → случайное из файла этой сети, а если его нет — из общего списка.
 * Имя меняется глобально (видно и в Bluetooth/точке доступа).
 */
object HostnameSpoofer {
    private const val KEY = "device_name"

    @Volatile private var fakePool: List<String> = emptyList()
    @Volatile private var trusted: Set<String> = emptySet()
    @Volatile private var loaded = false
    private val perNet = ConcurrentHashMap<String, List<String>>()
    private val chosen = ConcurrentHashMap<String, Pair<String, Long>>()
    private val rnd = java.security.SecureRandom()

    fun sanitize(n: String): String =
        n.trim().replace(Regex("\\s+"), "-").replace(Regex("[^A-Za-z0-9-]"), "").trim('-').take(63)

    private fun parseNames(list: List<String>) = list.map { sanitize(it) }.filter { it.isNotEmpty() }

    /** Блокирующая перезагрузка списков (читает файлы через root; создаёт файлы сетей). */
    fun reload(context: Context) {
        try {
            fakePool = parseNames(ListFileStore.read(context, ListFileStore.FAKE_NAMES))
            trusted = ListFileStore.read(context, ListFileStore.TRUSTED).toSet()
            chosen.clear()
            perNet.clear()
            // Файлы для сохранённых недоверенных сетей создаются автоматически.
            RootWifiControl.listSavedNetworkNames().filter { it !in trusted }.forEach { ssid ->
                perNet[ssid] = parseNames(ListFileStore.read(context, ListFileStore.hostnameFileFor(ssid)))
            }
            loaded = true
            RootShell.timingLog("[host] reload pool=${fakePool.size} trusted=${trusted.size} nets=${perNet.size}")
        } catch (e: Throwable) {
            RootShell.timingLog("[host] reload error ${e.message}")
        }
    }

    private fun current(context: Context): String? = try {
        Settings.Global.getString(context.contentResolver, KEY)
    } catch (_: Throwable) {
        null
    }

    private fun setName(context: Context, name: String): Boolean {
        if (current(context) == name) return true
        try {
            if (Settings.Global.putString(context.contentResolver, KEY, name)) return true
        } catch (_: Throwable) {
        }
        // Нет WRITE_SECURE_SETTINGS — через shell (медленнее).
        val q = name.replace("'", "'\\''")
        RootShell.execAsUid(2000, "settings put global $KEY '$q'", 4000, retryOnEmpty = false)
        return current(context) == name
    }

    private fun pick(list: List<String>): String? = if (list.isEmpty()) null else list[rnd.nextInt(list.size)]

    /** Имя для сети (null — ничего не менять). */
    private fun desiredFor(context: Context, ssid: String): String? {
        if (ssid in trusted) return AppSettings.getRealDeviceName(context).trim().ifEmpty { null }
        val now = System.currentTimeMillis()
        chosen[ssid]?.let { if (now - it.second < 120_000) return it.first }
        val name = pick(perNet[ssid].orEmpty().ifEmpty { fakePool }) ?: return null
        chosen[ssid] = name to now
        return name
    }

    /** Безопасное состояние «ни к чему не подключены»: фейковое имя. */
    fun baseline(context: Context) {
        if (!AppSettings.isHostSpoofEnabled(context) || !loaded) return
        val cur = current(context)
        if (cur != null && cur in fakePool) return
        pick(fakePool)?.let { setName(context, it); RootShell.timingLog("[host] baseline=$it") }
    }

    /** Перед подключением из нашего приложения. */
    fun prepareForConnect(context: Context, ssid: String) {
        if (!AppSettings.isHostSpoofEnabled(context)) return
        if (!loaded) reload(context)
        desiredFor(context, ssid)?.let { setName(context, it); RootShell.timingLog("[host] connect ssid=$ssid name=$it") }
    }

    /** Системное событие «подключаемся» (BSSID известен из рассылки). Быстрый путь без root. */
    fun onConnecting(context: Context, bssid: String?) {
        if (!AppSettings.isHostSpoofEnabled(context) || !loaded) return
        val ssid = BssidStore.get(context, bssid)
        if (ssid == null) {
            baseline(context)
            RootShell.timingLog("[host] connecting bssid=$bssid unknown → baseline")
            return
        }
        desiredFor(context, ssid)?.let { setName(context, it); RootShell.timingLog("[host] connecting ssid=$ssid name=$it") }
    }

    fun onConnected(context: Context, bssid: String?, ssid: String) {
        if (!bssid.isNullOrBlank()) BssidStore.learn(context, listOf(bssid to ssid))
        if (!AppSettings.isHostSpoofEnabled(context) || !loaded) return
        desiredFor(context, ssid)?.let { setName(context, it) }
    }

    fun onDisconnected(context: Context) = baseline(context)

    /** При старте службы: подгрузить списки и привести имя в соответствие с текущим состоянием. */
    fun start(context: Context) {
        if (!AppSettings.isHostSpoofEnabled(context)) return
        Thread {
            reload(context)
            val ssid = RootWifiControl.currentSsid()
            if (ssid == null) baseline(context) else desiredFor(context, ssid)?.let { setName(context, it) }
        }.start()
    }
}
