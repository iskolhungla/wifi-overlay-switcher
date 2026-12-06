package com.iskol.wifioverlay

import android.content.Context

/** Перенос файлов в единую рабочую папку (один раз). */
object WorkDir {
    private const val PREFS = "wifi_overlay_workdir"
    private val MIGRATE = listOf(ListFileStore.TRUSTED, ListFileStore.FAKE_NAMES)

    fun migrateOnce(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (p.getBoolean("migrated_v2", false)) return
        Thread {
            try {
                val dst = AppSettings.getWorkDirectory(context)
                RootShell.execAsRoot("mkdir -p \"$dst\" && chmod 777 \"$dst\"", 8000)
                for (old in AppSettings.legacyListsDirectories(context)) {
                    if (old == dst) continue
                    for (f in MIGRATE) {
                        RootShell.execAsRoot(
                            "[ -f \"$old/$f\" ] && [ ! -f \"$dst/$f\" ] && cp \"$old/$f\" \"$dst/$f\" && chmod 666 \"$dst/$f\"", 8000
                        )
                    }
                }
                // v2: fake_device_names.txt → WiFi_switch-hostname-ALL.txt
                for (dir in listOf(dst) + AppSettings.legacyListsDirectories(context)) {
                    RootShell.execAsRoot(
                        "[ -f \"$dir/${ListFileStore.LEGACY_FAKE_NAMES}\" ] && [ ! -f \"$dst/${ListFileStore.FAKE_NAMES}\" ] && " +
                            "cp \"$dir/${ListFileStore.LEGACY_FAKE_NAMES}\" \"$dst/${ListFileStore.FAKE_NAMES}\" && chmod 666 \"$dst/${ListFileStore.FAKE_NAMES}\"", 8000
                    )
                }
                p.edit().putBoolean("migrated_v2", true).apply()
            } catch (_: Exception) {
            }
        }.start()
    }
}
