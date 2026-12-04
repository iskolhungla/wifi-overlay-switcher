package com.iskol.wifioverlay

import android.content.Context
import java.io.File

/**
 * Списки, которые пользователь редактирует и в приложении, и текстовым файлом в папке логов
 * (папка из настроек «Папка списков»; если пусто — папка логов): по одной записи в строке, строки с # — комментарии.
 * Источник истины — приватная копия; внешний файл читается через root, и если его правили
 * вручную (содержимое отличается) — подхватывается.
 */
object ListFileStore {
    const val TRUSTED = "trusted_networks.txt"
    const val FAKE_NAMES = "fake_device_names.txt"

    private fun parse(text: String): List<String> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    /** Читает список (блокирующий вызов — не из главного потока). */
    fun read(context: Context, name: String): List<String> {
        val private = File(context.filesDir, name)
        val dir = AppSettings.getListsDirectory(context)
        try {
            val (ok, out) = RootShell.execAsRoot("cat \"$dir/$name\"", 5000)
            if (ok && out.isNotBlank()) {
                val external = parse(out)
                if (external != parse(if (private.exists()) private.readText() else "")) {
                    private.writeText(external.joinToString("\n"))
                }
                return external
            }
        } catch (_: Exception) {
        }
        return if (private.exists()) parse(private.readText()) else emptyList()
    }

    /** Сохраняет список в приватный файл и копирует в папку логов (блокирующий вызов). */
    fun write(context: Context, name: String, text: String) {
        try {
            val lines = parse(text)
            val private = File(context.filesDir, name)
            private.writeText(lines.joinToString("\n"))
            val dir = AppSettings.getListsDirectory(context)
            RootShell.execAsRoot("mkdir -p \"$dir\" && cp \"${private.absolutePath}\" \"$dir/$name\" && chmod 666 \"$dir/$name\"", 8000)
        } catch (_: Exception) {
        }
    }
}
