package com.iskol.wifioverlay

import android.content.Context

object AppSettings {
    private const val PREFS = "wifi_overlay_settings"
    private const val KEY_CONNECT_MODE = "connect_mode"

    enum class ConnectMode { PRIVILEGED, SPECIFIER, SUGGESTION }

    fun getConnectMode(context: Context): ConnectMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CONNECT_MODE, null)
        return when (raw) {
            ConnectMode.SPECIFIER.name -> ConnectMode.SPECIFIER
            ConnectMode.SUGGESTION.name -> ConnectMode.SUGGESTION
            else -> ConnectMode.PRIVILEGED
        }
    }

    fun setConnectMode(context: Context, mode: ConnectMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONNECT_MODE, mode.name)
            .apply()
    }

    private const val KEY_LOG_ENABLED = "connection_log_enabled"

    fun isConnectionLogEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOG_ENABLED, false)
    }

    fun setConnectionLogEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LOG_ENABLED, enabled)
            .apply()
    }

    private const val KEY_DEBUG_DUMP_ENABLED = "debug_dump_enabled"

    fun isDebugDumpEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DEBUG_DUMP_ENABLED, true)
    }

    fun setDebugDumpEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DEBUG_DUMP_ENABLED, enabled)
            .apply()
    }

    private const val KEY_LOG_DIR = "log_directory"
    private const val KEY_WORK_DIR = "work_directory"
    const val DEFAULT_WORK_DIR = "/storage/emulated/0/Zametki_ALL/Other/WiFi_switch-overlay_WorkDir"

    /** Единая рабочая папка: логи, списки, файлы подмены (MAC, имена устройств). */
    fun getWorkDirectory(context: Context): String {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_WORK_DIR, null)
        return if (v.isNullOrBlank()) DEFAULT_WORK_DIR else v
    }

    fun getLogDirectory(context: Context): String = getWorkDirectory(context)

    fun setWorkDirectory(context: Context, path: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_WORK_DIR, path).apply()
    }

    /** Прежние пути (до единой рабочей папки) — только для переноса списков. */
    fun legacyListsDirectories(context: Context): List<String> {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return listOfNotNull(
            p.getString(KEY_LISTS_DIR, null),
            p.getString(KEY_LOG_DIR, null),
            "/storage/emulated/0/Documents"
        ).filter { it.isNotBlank() }.distinct()
    }

    private const val KEY_HISTORY_MAX = "history_max_entries"
    const val DEFAULT_HISTORY_MAX = 512
    const val HISTORY_MAX_LIMIT = 5000

    fun getHistoryMaxEntries(context: Context): Int {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_HISTORY_MAX, DEFAULT_HISTORY_MAX).coerceIn(20, HISTORY_MAX_LIMIT)
    }

    fun setHistoryMaxEntries(context: Context, value: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_HISTORY_MAX, value.coerceIn(20, HISTORY_MAX_LIMIT)).apply()
    }

    enum class ScanMode { FAST, NORMAL, DEEP }
    private const val KEY_SCAN_MODE = "scan_mode"
    private const val KEY_SCAN_WAIT = "scan_wait_seconds"

    fun getScanMode(context: Context): ScanMode {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SCAN_MODE, null)
        return ScanMode.values().firstOrNull { it.name == raw } ?: ScanMode.NORMAL
    }

    fun setScanMode(context: Context, mode: ScanMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SCAN_MODE, mode.name).apply()
    }

    /** Сколько секунд ждать результатов после запуска сканирования (Deep добавляет ещё 2 с). */
    fun getScanWaitSeconds(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SCAN_WAIT, 4).coerceIn(1, 20)

    fun setScanWaitSeconds(context: Context, value: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_SCAN_WAIT, value.coerceIn(1, 20)).apply()
    }

    private const val KEY_MAC_ENABLED = "mac_privacy_enabled"
    private const val KEY_MAC_NON_PERSISTENT = "mac_untrusted_non_persistent"

    /** Включено ли управление MAC-адресом для сетей (системный режим Android). */
    fun isMacPrivacyEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAC_ENABLED, false)

    fun setMacPrivacyEnabled(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MAC_ENABLED, value).apply()
    }

    /** true — для чужих сетей новый случайный MAC при каждом подключении; false — случайный, но постоянный для сети. */
    fun isMacUntrustedNonPersistent(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_MAC_NON_PERSISTENT, true)

    fun setMacUntrustedNonPersistent(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_MAC_NON_PERSISTENT, value).apply()
    }

    private const val KEY_ARCHIVE = "show_archive_networks"
    private const val KEY_ARCHIVE_HOURS = "archive_hours"

    fun isArchiveEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ARCHIVE, false)

    fun setArchiveEnabled(context: Context, v: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ARCHIVE, v).apply()
    }

    /** Через сколько часов «протухает» архивная точка (по умолчанию сутки). */
    fun getArchiveHours(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ARCHIVE_HOURS, 24).coerceIn(1, 720)

    fun setArchiveHours(context: Context, v: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_ARCHIVE_HOURS, v.coerceIn(1, 720)).apply()
    }

    private const val KEY_HOST_SPOOF = "host_spoof_enabled"
    private const val KEY_REAL_NAME = "real_device_name"

    fun isHostSpoofEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HOST_SPOOF, false)

    fun setHostSpoofEnabled(context: Context, v: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_HOST_SPOOF, v).apply()
    }

    /** Настоящее имя устройства: возвращается в доверенных сетях. */
    const val DEFAULT_REAL_NAME = "RedmiNote-14-Pro"

    fun getRealDeviceName(context: Context): String {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_REAL_NAME, null)
        // Не задано или осталось тестовое имя из опыта — используем настоящее по умолчанию.
        return if (v == null || v == "TestPhone-1") DEFAULT_REAL_NAME else v
    }

    fun setRealDeviceName(context: Context, v: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_REAL_NAME, v).apply()
    }

    private const val KEY_LISTS_DIR = "lists_directory"

    fun getListsDirectory(context: Context): String = getWorkDirectory(context)
}
