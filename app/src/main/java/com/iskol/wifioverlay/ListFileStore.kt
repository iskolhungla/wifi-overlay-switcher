package com.iskol.wifioverlay

import android.content.Context
import java.io.File

/**
 * Списки, которые пользователь редактирует и в приложении, и текстовым файлом в папке из настроек
 * («Папка списков»; если пусто — папка логов): по одной записи в строке, строки с # — комментарии.
 * Пробелы внутри записи допустимы (убираются только по краям строки).
 * Источник истины — приватная копия; внешний файл читается через root, и если его правили
 * вручную — подхватывается. Файлы создаются автоматически с описанием и примерами в комментариях.
 */
object ListFileStore {
    const val TRUSTED = "trusted_networks.txt"
    const val FAKE_NAMES = "WiFi_switch-hostname-ALL.txt"
    const val LEGACY_FAKE_NAMES = "fake_device_names.txt"
    const val HOST_PREFIX = "WiFi_switch-hostname-"
    const val MAC_ADDRESSES = "mac_addresses.txt"
    const val LAN_DEVICES = "WiFi_switch-lan-devices.txt"

    private val TEMPLATES = mapOf(
        TRUSTED to """# ДОВЕРЕННЫЕ СЕТИ
# Для сетей из этого списка телефон использует НАСТОЯЩИЙ MAC-адрес.
# Для всех остальных сетей MAC скрывается (режим выбирается в настройках приложения).
# Одна сеть в строке — имя точно так, как в списке Wi-Fi (регистр важен).
# Пробелы внутри имени можно. Строки, начинающиеся с #, игнорируются.
# Примеры (уберите # перед строкой, чтобы включить):
# Home WiFi
# Gaspar
# Моя сеть 5G
""",
        LAN_DEVICES to """# СВОИ НАЗВАНИЯ УСТРОЙСТВ В СЕТИ (для сканера сети)
# Формат строки: MAC-адрес (любой регистр), пробел или TAB, ваше название.
# Названия из этого файла показываются в результатах сканера в графе «База».
# Строки, начинающиеся с #, игнорируются.
# Примеры (уберите # перед строкой, чтобы включить):
# 6c:68:a4:2f:ac:f2    Роутер (шлюз)
# 10:a5:d0:0e:05:1e    TV Box
""",
        MAC_ADDRESSES to """# ПОДМЕННЫЕ MAC-АДРЕСА СЕТЕЙ
# Для каждой сети можно задать свой постоянный подменный MAC. Формат строки:
#   имя сети = aa:bb:cc:dd:ee:ff
# Сменить MAC можно кнопкой в свойствах сети (генерирует новый случайный) или вручную здесь.
# Первый байт должен быть вида x2, x6, xA или xE (локально назначенный адрес).
# Изменения вступают в силу после «Применить ко всем сохранённым сетям» и перезагрузки телефона.
# Для доверенных сетей (trusted_networks.txt) подмена не действует — там настоящий MAC.
# Строки, начинающиеся с #, игнорируются.
# Пример:
# Home WiFi = 02:11:22:33:44:55
""",
        FAKE_NAMES to """# ФЕЙКОВЫЕ ИМЕНА УСТРОЙСТВ
# ОБЩИЙ список. Из него случайно выбирается имя телефона, которое видит роутер
# (DHCP hostname), в недоверенных сетях. Для отдельной сети можно задать свой список
# в файле WiFi_switch-hostname-<имя сети>.txt (создаётся автоматически).
# Подмена включается в настройках приложения; настоящее имя возвращается в доверенных сетях.
# Одно имя в строке. Пробелы допустимы, но в имени устройства для сети они недопустимы:
# при подмене пробелы будут заменены на дефис. Лучше: латиница, цифры, дефис.
# Строки, начинающиеся с #, игнорируются.
# Примеры (уберите # перед строкой, чтобы включить):
# DESKTOP-4F8K2LQ
# Galaxy-S21
# iPhone-Anna
"""
    )

    /** Имя файла списка имён для конкретной сети (запрещённые в имени файла символы → «_»). */
    fun hostnameFileFor(ssid: String): String =
        HOST_PREFIX + ssid.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_") + ".txt"

    private fun templateFor(name: String): String = TEMPLATES[name] ?: """# ИМЕНА УСТРОЙСТВА ДЛЯ ОДНОЙ СЕТИ
# Файл этой сети. Когда телефон подключается к ней, роутеру (DHCP hostname) показывается
# случайное имя из этого файла. Если здесь нет ни одной активной строки — берётся общий список
# (файл ${FAKE_NAMES}).
# Для доверенных сетей (trusted_networks.txt) подмена не применяется — там настоящее имя.
# Одно имя в строке. Лучше латиница, цифры и дефис; пробелы заменяются на дефис.
# Строки, начинающиеся с #, игнорируются.
# Примеры (уберите # перед строкой, чтобы включить):
# DESKTOP-4F8K2LQ
# Galaxy-S21
"""

    fun parse(text: String): List<String> =
        text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    private fun withHeader(name: String, text: String): String {
        // Старый файл без комментариев: добавляем описание сверху, записи сохраняем.
        return if (text.lines().any { it.trimStart().startsWith("#") }) text
        else templateFor(name) + text.trim().let { if (it.isEmpty()) "" else "\n$it\n" }
    }

    /** Полный текст файла (с комментариями) для редактора. Блокирующий вызов — не из главного потока. */
    fun readRaw(context: Context, name: String): String {
        val private = File(context.filesDir, name)
        val dir = AppSettings.getListsDirectory(context)
        var text: String? = null
        try {
            val (ok, out) = RootShell.execAsRoot("cat \"$dir/$name\"", 5000)
            if (ok && out.isNotBlank()) text = out
        } catch (_: Exception) {
        }
        if (text == null && private.exists()) text = private.readText()

        val result = withHeader(name, text ?: "")
        // Первое создание / добавление описания в старый файл — сразу пишем на диск.
        if (text == null || result != text) write(context, name, result)
        else if (!private.exists() || private.readText() != result) private.writeText(result)
        return result
    }

    /** Список значений без комментариев и пустых строк. */
    fun read(context: Context, name: String): List<String> = parse(readRaw(context, name))

    /** Сохраняет текст как есть (с комментариями) в приватный файл и копирует в папку списков. */
    fun write(context: Context, name: String, text: String) {
        try {
            val private = File(context.filesDir, name)
            private.writeText(text)
            val dir = AppSettings.getListsDirectory(context)
            RootShell.execAsRoot("mkdir -p \"$dir\" && cp \"${private.absolutePath}\" \"$dir/$name\" && chmod 666 \"$dir/$name\"", 8000)
        } catch (_: Exception) {
        }
    }
}
