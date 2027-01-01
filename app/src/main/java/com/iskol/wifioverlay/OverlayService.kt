package com.iskol.wifioverlay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.format.Formatter
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class OverlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "wifi_overlay_channel"
        private const val NOTIF_ID = 1
        private const val OVERLAY_WIDTH_FRACTION = 0.8

        fun show(context: Context) {
            val intent = Intent(context, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, OverlayService::class.java))
        }
    }

    private lateinit var windowManager: WindowManager
    private lateinit var wifiManager: WifiManager
    private lateinit var adapter: NetworkAdapter
    private var overlayView: View? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val scanReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Пока идёт «выдержка» после запуска сканирования — не обновляем раньше времени,
            // итоговый опрос выполнится по её окончании.
            if (System.currentTimeMillis() < settleUntil) return
            refreshNetworks()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        RootShell.init(this)
        WorkDir.migrateOnce(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        startForegroundNotification()
        registerReceiver(scanReceiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        showOverlay()
        // Сканирование запускает onStartCommand (он вызывается сразу после onCreate) — дубль не нужен.
        Thread { importSystemSavedPasswords() }.start()
    }

    private fun importSystemSavedPasswords() {
        val passwords = try {
            WifiConfigStoreReader.readSavedPasswords()
        } catch (e: Exception) {
            emptyMap()
        }
        passwords.forEach { (ssid, password) ->
            if (PasswordStore.get(this, ssid) == null) {
                PasswordStore.put(this, ssid, password)
            }
        }
        writeImportDebugFile(passwords.keys)
    }

    /** Копирует журнал таймингов su в папку логов из настроек (только при включённом отладочном дампе). */
    private fun syncTimingLog() {
        try {
            if (!AppSettings.isDebugDumpEnabled(this)) return
            val f = java.io.File(filesDir, "root_timing.txt")
            if (!f.exists()) return
            val dir = AppSettings.getLogDirectory(this)
            RootShell.execAsRoot("mkdir -p \"$dir\" && cp \"${f.absolutePath}\" \"$dir/root_timing.txt\" && chmod 666 \"$dir/root_timing.txt\"")
        } catch (_: Exception) {
        }
    }

    private fun writeImportDebugFile(importedSsids: Set<String>) {
        if (!AppSettings.isDebugDumpEnabled(this)) return
        try {
            val redacted = WifiConfigStoreReader.readRawRedacted()
            val content = "Импортировано паролей: ${importedSsids.size}\n" +
                "SSID с найденным паролем: $importedSsids\n\n" +
                "=== WifiConfigStore.xml (пароли замаскированы) ===\n" +
                redacted

            // Пишем сначала в приватную папку приложения (туда всегда можно писать
            // без доп. прав), а затем через root копируем в папку из настроек —
            // прямая запись туда невозможна из-за scoped storage.
            val privateFile = java.io.File(filesDir, "wifi_debug.txt")
            privateFile.writeText(content)

            val dir = AppSettings.getLogDirectory(this)
            RootShell.execAsRoot("mkdir -p \"$dir\"")
            RootShell.execAsRoot("cp \"${privateFile.absolutePath}\" \"$dir/wifi_debug.txt\"")
            RootShell.execAsRoot("chmod 666 \"$dir/wifi_debug.txt\"")
        } catch (e: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (overlayView == null) {
            showOverlay()
            // Текущая сеть уже известна — показываем её сразу, остальные появятся после сканирования.
            try {
                CurrentWifi.quickItem(this, loadWidthCache())?.let { adapter.submit(listOf(it)) }
            } catch (_: Throwable) {
            }
        }
        triggerScan()
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_MIN
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setSmallIcon(R.drawable.ic_wifi_tile)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun showOverlay() {
        if (overlayView != null) return

        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_wifi_list, null)
        overlayView = view

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val overlayWidth = (resources.displayMetrics.widthPixels * OVERLAY_WIDTH_FRACTION).toInt()

        val params = WindowManager.LayoutParams(
            overlayWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = 100

        val recycler = view.findViewById<RecyclerView>(R.id.recyclerNetworks)
        recycler.layoutManager = LinearLayoutManager(this)
        adapter = NetworkAdapter(
            onNetworkClick = { network -> onNetworkSelected(network) },
            onNetworkLongClick = { network -> showNetworkDetail(network) }
        )
        recycler.adapter = adapter
        adapter.geoSaved = GeoPoints.ssids(this)

        view.findViewById<View>(R.id.btnClose).setOnClickListener { dismissOverlay() }
        view.findViewById<View>(R.id.btnRefresh).setOnClickListener { triggerScan() }
        view.findViewById<View>(R.id.btnDetailClose).setOnClickListener { hideNetworkDetail() }
        view.findViewById<View>(R.id.btnDetailBack).setOnClickListener { hideNetworkDetail() }
        view.findViewById<View>(R.id.btnDetailCopyAll).setOnClickListener { copyAllDetailFields() }
        view.findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        view.findViewById<View>(R.id.btnHistory).setOnClickListener { showHistory(null) }
        view.findViewById<View>(R.id.btnSpeed).setOnClickListener { showSpeed() }
        view.findViewById<View>(R.id.btnSpeedBack).setOnClickListener { hideSpeed() }
        view.findViewById<View>(R.id.btnSpeedStop).setOnClickListener { speedCancel?.stop = true }
        view.findViewById<View>(R.id.btnSpeedSort).setOnClickListener { sortSpeedServers() }
        view.findViewById<View>(R.id.btnSpeedRefresh).setOnClickListener { loadSpeedServers(true) }
        applyScanUiVisibility()
        view.findViewById<View>(R.id.btnScanFast).setOnClickListener { triggerScan(AppSettings.ScanMode.FAST) }
        view.findViewById<View>(R.id.btnScanNormal).setOnClickListener { triggerScan(AppSettings.ScanMode.NORMAL) }
        view.findViewById<View>(R.id.btnScanDeep).setOnClickListener { triggerScan(AppSettings.ScanMode.DEEP) }
        view.findViewById<View>(R.id.btnHistoryBack).setOnClickListener { hideHistory() }
        try { WifiLogService.start(this) } catch (_: Exception) {}
        view.findViewById<View>(R.id.btnSettingsClose).setOnClickListener { hideSettings() }
        view.findViewById<View>(R.id.btnSettingsBack).setOnClickListener { hideSettings() }
        view.findViewById<MaxHeightScrollView>(R.id.scannerScroll).maxHeightPx =
            (resources.displayMetrics.heightPixels * 0.5f).toInt()
        view.findViewById<View>(R.id.btnScannerBack).setOnClickListener { hideScanner() }
        view.findViewById<View>(R.id.btnScanListBack).setOnClickListener { hideScanList() }
        view.findViewById<View>(R.id.btnScanViewBack).setOnClickListener { showScanList(scanListSsid, scanListFromDetail) }
        view.findViewById<View>(R.id.btnScanNoteSave).setOnClickListener { saveScanNote() }
        view.findViewById<View>(R.id.btnHistoryScans).setOnClickListener { showScanList(null, false) }
        view.findViewById<View>(R.id.btnHistoryGeo).setOnClickListener { showGeoPoints(null, false) }
        view.findViewById<View>(R.id.btnGeoBack).setOnClickListener { hideGeoPoints() }
        view.findViewById<EditText>(R.id.etGeoSearch).addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) { renderGeoPoints() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        view.findViewById<View>(R.id.btnOpenLists).setOnClickListener { showLists() }
        view.findViewById<View>(R.id.btnListsBack).setOnClickListener { hideLists() }
        view.findViewById<MaxHeightScrollView>(R.id.listsScroll).maxHeightPx =
            (resources.displayMetrics.heightPixels * 0.62f).toInt()
        // EditText внутри ScrollView: пока поле само может прокручиваться, не отдаём жест родителю.
        listOf(R.id.etTrusted, R.id.etFakeNames, R.id.etLanDevices).forEach { id ->
            view.findViewById<EditText>(id).setOnTouchListener { v, ev ->
                if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (ev.action == android.view.MotionEvent.ACTION_UP) v.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
        }
        setupSettingsControls(view)

        windowManager.addView(view, params)
    }

    private fun setupSettingsControls(view: View) {
        view.findViewById<TextView>(R.id.tvBuildVersion).text = getString(
            R.string.build_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE
        )

        val rgConnectMode = view.findViewById<RadioGroup>(R.id.rgConnectMode)
        val rbPrivileged = view.findViewById<RadioButton>(R.id.rbPrivileged)
        val rbSpecifier = view.findViewById<RadioButton>(R.id.rbSpecifier)
        val rbSuggestion = view.findViewById<RadioButton>(R.id.rbSuggestion)
        val warning = view.findViewById<TextView>(R.id.tvPrivilegedWarning)

        when (AppSettings.getConnectMode(this)) {
            AppSettings.ConnectMode.PRIVILEGED -> rbPrivileged.isChecked = true
            AppSettings.ConnectMode.SPECIFIER -> rbSpecifier.isChecked = true
            AppSettings.ConnectMode.SUGGESTION -> rbSuggestion.isChecked = true
        }

        fun updateWarning() {
            val isPrivilegedInstall = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            warning.visibility = if (rbPrivileged.isChecked && !isPrivilegedInstall) View.VISIBLE else View.GONE
        }
        updateWarning()

        rgConnectMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbSuggestion -> AppSettings.ConnectMode.SUGGESTION
                R.id.rbSpecifier -> AppSettings.ConnectMode.SPECIFIER
                else -> AppSettings.ConnectMode.PRIVILEGED
            }
            AppSettings.setConnectMode(this, mode)
            updateWarning()
            applyScanUiVisibility()
        }

        val cbConnectionLog = view.findViewById<android.widget.CheckBox>(R.id.cbConnectionLog)
        cbConnectionLog.isChecked = AppSettings.isConnectionLogEnabled(this)
        cbConnectionLog.setOnCheckedChangeListener { _, checked ->
            AppSettings.setConnectionLogEnabled(this, checked)
        }

        val cbDebugDump = view.findViewById<android.widget.CheckBox>(R.id.cbDebugDump)
        cbDebugDump.isChecked = AppSettings.isDebugDumpEnabled(this)
        cbDebugDump.setOnCheckedChangeListener { _, checked ->
            AppSettings.setDebugDumpEnabled(this, checked)
        }

        val etLogDir = view.findViewById<EditText>(R.id.etLogDir)
        etLogDir.setText(AppSettings.getLogDirectory(this))
        etLogDir.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val path = s?.toString()?.trim().orEmpty()
                if (path.isNotEmpty()) {
                    AppSettings.setWorkDirectory(this@OverlayService, path)
                }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        setupMacControls(view)
        setupHostControls(view)
        setupArchiveControls(view)

        val rgScanMode = view.findViewById<RadioGroup>(R.id.rgScanMode)
        when (AppSettings.getScanMode(this)) {
            AppSettings.ScanMode.FAST -> view.findViewById<RadioButton>(R.id.rbScanFast).isChecked = true
            AppSettings.ScanMode.DEEP -> view.findViewById<RadioButton>(R.id.rbScanDeep).isChecked = true
            else -> view.findViewById<RadioButton>(R.id.rbScanNormal).isChecked = true
        }
        rgScanMode.setOnCheckedChangeListener { _, id ->
            AppSettings.setScanMode(
                this,
                when (id) {
                    R.id.rbScanFast -> AppSettings.ScanMode.FAST
                    R.id.rbScanDeep -> AppSettings.ScanMode.DEEP
                    else -> AppSettings.ScanMode.NORMAL
                }
            )
        }
        val etScanWait = view.findViewById<EditText>(R.id.etScanWait)
        etScanWait.setText(AppSettings.getScanWaitSeconds(this).toString())
        etScanWait.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val n = s?.toString()?.toIntOrNull() ?: return
                AppSettings.setScanWaitSeconds(this@OverlayService, n)
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        val etHistoryMax = view.findViewById<EditText>(R.id.etHistoryMax)
        etHistoryMax.setText(AppSettings.getHistoryMaxEntries(this).toString())
        etHistoryMax.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                val n = s?.toString()?.toIntOrNull() ?: return
                AppSettings.setHistoryMaxEntries(this@OverlayService, n)
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        val tvAdapter = view.findViewById<TextView>(R.id.tvAdapterCapability)
        tvAdapter.text = "…"
        Thread {
            val cap = IwPhyReader.readCapability()
            mainHandler.post {
                tvAdapter.text = if (cap.band24MaxWidthMhz != null && cap.band5MaxWidthMhz != null && cap.vhtHighestMbps != null) {
                    getString(R.string.adapter_capability_format, cap.band24MaxWidthMhz, cap.band5MaxWidthMhz, cap.vhtHighestMbps)
                } else {
                    getString(R.string.adapter_capability_unknown)
                }
            }
        }.start()

        setupHtFixControls(view)
    }

    private var knownSaved: Set<String> = emptySet()
    private var archiveExpanded = false

    private fun setupArchiveControls(view: View) {
        val cb = view.findViewById<CheckBox>(R.id.cbArchive)
        val et = view.findViewById<EditText>(R.id.etArchiveHours)
        cb.isChecked = AppSettings.isArchiveEnabled(this)
        et.setText(AppSettings.getArchiveHours(this).toString())
        cb.setOnCheckedChangeListener { _, checked ->
            AppSettings.setArchiveEnabled(this, checked)
            updateArchive()
        }
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                s?.toString()?.toIntOrNull()?.let { AppSettings.setArchiveHours(this@OverlayService, it); updateArchive() }
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        view.findViewById<View>(R.id.tvArchiveHeader).setOnClickListener {
            archiveExpanded = !archiveExpanded
            updateArchive()
        }
    }

    private fun ageText(ms: Long): String {
        val min = (ms / 60000).coerceAtLeast(0)
        return if (min < 60) "$min мин назад" else "${min / 60} ч ${min % 60} мин назад"
    }

    /** Архивный блок внизу списка: точки из прошлых сканов, которых нет в текущем списке. */
    private fun updateArchive() {
        val view = overlayView ?: return
        val box = view.findViewById<View>(R.id.archiveContainer)
        if (!AppSettings.isArchiveEnabled(this)) { box.visibility = View.GONE; return }
        val current = adapter.current().map { it.ssid }.toSet()
        val list = SeenNetworks.recent(this, AppSettings.getArchiveHours(this), current)
        if (list.isEmpty()) { box.visibility = View.GONE; return }
        box.visibility = View.VISIBLE
        val header = view.findViewById<TextView>(R.id.tvArchiveHeader)
        header.text = getString(if (archiveExpanded) R.string.archive_header_expanded else R.string.archive_header_collapsed, list.size)
        val scroll = view.findViewById<MaxHeightScrollView>(R.id.archiveScroll)
        scroll.maxHeightPx = (resources.displayMetrics.heightPixels * 0.28f).toInt()
        val items = view.findViewById<LinearLayout>(R.id.archiveItems)
        items.removeAllViews()
        if (!archiveExpanded) { scroll.visibility = View.GONE; return }
        scroll.visibility = View.VISIBLE
        val now = System.currentTimeMillis()
        list.forEach { s ->
            val item = NetworkItem(s.ssid, s.secured, s.rssi, s.frequency, s.widthMhz, false, knownSaved.contains(s.ssid), true)
            val ch = if (s.frequency > 0) "канал ${NetworkAdapter.frequencyToChannel(s.frequency)}" else ""
            val w = s.widthMhz?.let { ", $it МГц" } ?: ""
            items.addView(TextView(this).apply {
                text = s.ssid + (if (s.secured) "  \uD83D\uDD12" else "") + (if (knownSaved.contains(s.ssid)) "  ★" else "") +
                    "\n  ${ageText(now - s.time)} · ${s.rssi} дБм · $ch$w"
                textSize = 13f
                setTextColor(0xFFB0BEC5.toInt())
                setPadding(8, 10, 8, 10)
                setOnClickListener { onNetworkSelected(item) }
                setOnLongClickListener { showNetworkDetail(item); true }
            })
        }
    }

    private fun setupHostControls(view: View) {
        val cb = view.findViewById<CheckBox>(R.id.cbHostSpoof)
        val et = view.findViewById<EditText>(R.id.etRealName)
        val tv = view.findViewById<TextView>(R.id.tvHostStatus)
        et.setText(AppSettings.getRealDeviceName(this))
        cb.isChecked = AppSettings.isHostSpoofEnabled(this)
        fun status() {
            tv.text = when {
                !cb.isChecked -> ""
                AppSettings.getRealDeviceName(this).isBlank() ->
                    "Укажи настоящее имя — оно возвращается в доверенных сетях. Иначе там останется фейковое."
                else -> "Активно. Сейчас имя устройства: ${android.provider.Settings.Global.getString(contentResolver, "device_name")}"
            }
        }
        status()
        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                AppSettings.setRealDeviceName(this@OverlayService, s?.toString()?.trim().orEmpty())
                status()
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        cb.setOnCheckedChangeListener { _, checked ->
            AppSettings.setHostSpoofEnabled(this, checked)
            if (checked) {
                // Если настоящее имя ещё не задано — подставляем текущее имя устройства (если оно не фейковое из списка).
                if (AppSettings.getRealDeviceName(this).isBlank()) {
                    val cur = android.provider.Settings.Global.getString(contentResolver, "device_name").orEmpty()
                    if (cur.isNotBlank()) et.setText(cur)
                }
                Thread {
                    HostnameSpoofer.reload(this)
                    val ssid = RootWifiControl.currentSsid()
                    if (ssid == null) HostnameSpoofer.baseline(this) else HostnameSpoofer.prepareForConnect(this, ssid)
                    mainHandler.post { status() }
                }.start()
            }
            status()
        }
    }

    private fun setupMacControls(view: View) {
        val rgMode = view.findViewById<RadioGroup>(R.id.rgMacMode)
        val etTrusted = view.findViewById<EditText>(R.id.etTrusted)
        val etNames = view.findViewById<EditText>(R.id.etFakeNames)
        val etLan = view.findViewById<EditText>(R.id.etLanDevices)
        val status = view.findViewById<TextView>(R.id.tvMacStatus)

        // Один выбор из трёх: выключено / новый MAC при каждом подключении / постоянный случайный для сети.
        when {
            !AppSettings.isMacPrivacyEnabled(this) -> view.findViewById<RadioButton>(R.id.rbMacOff).isChecked = true
            AppSettings.isMacUntrustedNonPersistent(this) -> view.findViewById<RadioButton>(R.id.rbMacNonPersistent).isChecked = true
            else -> view.findViewById<RadioButton>(R.id.rbMacPersistent).isChecked = true
        }
        rgMode.setOnCheckedChangeListener { _, id ->
            AppSettings.setMacPrivacyEnabled(this, id != R.id.rbMacOff)
            if (id != R.id.rbMacOff) AppSettings.setMacUntrustedNonPersistent(this, id == R.id.rbMacNonPersistent)
        }

        // Списки читаем в фоне (там вызов root), правки сохраняем с задержкой, чтобы не писать на каждую букву.
        var loading = true
        Thread {
            val trusted = ListFileStore.readRaw(this, ListFileStore.TRUSTED)
            val names = ListFileStore.readRaw(this, ListFileStore.FAKE_NAMES)
            val lan = ListFileStore.readRaw(this, ListFileStore.LAN_DEVICES)
            mainHandler.post {
                etTrusted.setText(trusted)
                etNames.setText(names)
                etLan.setText(lan)
                loading = false
            }
        }.start()

        fun watch(et: EditText, file: String) {
            val saveRunnable = Runnable {
                val t = et.text.toString()
                Thread { ListFileStore.write(this, file, t) }.start()
            }
            et.addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) {
                    if (loading) return
                    mainHandler.removeCallbacks(saveRunnable)
                    mainHandler.postDelayed(saveRunnable, 1000)
                }
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            })
        }
        watch(etTrusted, ListFileStore.TRUSTED)
        watch(etNames, ListFileStore.FAKE_NAMES)
        watch(etLan, ListFileStore.LAN_DEVICES)

        // Смена рабочей папки: пишем списки в новую папку, чтобы файлы там появились.
        val etWorkDir = view.findViewById<EditText>(R.id.etLogDir)
        val moveRunnable = Runnable {
            val t1 = etTrusted.text.toString()
            val t2 = etNames.text.toString()
            Thread {
                ListFileStore.write(this, ListFileStore.TRUSTED, t1)
                ListFileStore.write(this, ListFileStore.FAKE_NAMES, t2)
            }.start()
        }
        etWorkDir.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {
                if (loading) return
                mainHandler.removeCallbacks(moveRunnable)
                mainHandler.postDelayed(moveRunnable, 1500)
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        view.findViewById<View>(R.id.btnMacApply).setOnClickListener {
            status.text = "Применяю…"
            val trustedText = etTrusted.text.toString()
            Thread {
                // Сначала сохраняем список из поля, потом применяем политику.
                ListFileStore.write(this, ListFileStore.TRUSTED, trustedText)
                val r = MacPrivacy.applyToSaved(this)
                val msg = if (!AppSettings.isMacPrivacyEnabled(this)) "Режим «Выключено» — менять нечего"
                else if (r.note.isNotEmpty()) r.note
                else "Политика записана (доверенных в списке: ${r.trusted}). После перезагрузки доверенные сети получат настоящий MAC, " +
                    "остальные — «авто» системы (случайный, постоянный для сети). Для подключений через приложение действует сразу."
                mainHandler.post { status.text = msg }
            }.start()
        }
    }

    private fun setupHtFixControls(view: View) {
        val tvStatus = view.findViewById<TextView>(R.id.tvHtFixStatus)
        val btnDiagnose = view.findViewById<Button>(R.id.btnHtDiagnose)
        val btnInstall = view.findViewById<Button>(R.id.btnHtInstall)

        btnDiagnose.setOnClickListener {
            tvStatus.text = "…"
            btnInstall.visibility = View.GONE
            Thread {
                val d = HtFixManager.diagnose()
                mainHandler.post {
                    val lines = StringBuilder()
                    if (!d.driverPresent) {
                        lines.append("Драйвер MTK gen4m (/proc/net/wlan/cfg) не найден — этот фикс не подходит для твоего устройства.")
                    } else {
                        lines.append("Драйвер найден. Sta2gBw=${d.currentSta2gBw ?: "?"}, Sta5gBw=${d.currentSta5gBw ?: "?"}\n")
                        lines.append("Текущая скорость: ${d.currentLinkSpeed ?: "?"}\n")
                        if (d.scriptExists && !d.scriptIsOurs) {
                            lines.append("⚠ Найден ЧУЖОЙ скрипт по этому пути — устанавливать НЕ будем, чтобы не создать конфликт.")
                        } else if (d.scriptExists) {
                            lines.append("Наш скрипт уже установлен ранее — можно переустановить/применить заново.")
                            btnInstall.visibility = View.VISIBLE
                        } else {
                            lines.append("Скрипта ещё нет — можно установить.")
                            btnInstall.visibility = View.VISIBLE
                        }
                    }
                    tvStatus.text = lines.toString()
                }
            }.start()
        }

        btnInstall.setOnClickListener {
            tvStatus.text = "Применяю…"
            Thread {
                val scriptOk = HtFixManager.installScript()
                val appliedOk = HtFixManager.applyNow(wifiManager)
                mainHandler.post {
                    tvStatus.text = if (scriptOk && appliedOk) {
                        "Готово: скрипт установлен (применится и на будущих загрузках), параметры применены сейчас. Проверь скорость через минуту."
                    } else {
                        "Что-то пошло не так (скрипт: $scriptOk, применение: $appliedOk) — попробуй ещё раз или сообщи детали."
                    }
                }
            }.start()
        }
    }

    private fun showSettings() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.geoContainer).visibility = View.GONE
        view.findViewById<View>(R.id.speedContainer).visibility = View.GONE
        view.findViewById<View>(R.id.recyclerNetworks).visibility = View.GONE
        view.findViewById<View>(R.id.scannerContainer).visibility = View.GONE
        view.findViewById<View>(R.id.networkDetailContainer).visibility = View.GONE
        hideScanPanels(view)
        val sc = view.findViewById<MaxHeightScrollView>(R.id.settingsContainer)
        sc.maxHeightPx = (resources.displayMetrics.heightPixels * 0.72).toInt()
        sc.scrollTo(0, 0)
        sc.visibility = View.VISIBLE
    }

    // ---- Сканер сети ----

    private var scanning = false

    private fun showScanner(ssid: String) {
        val view = overlayView ?: return
        view.findViewById<TextView>(R.id.tvScannerTitle).text = getString(R.string.scanner_title) + ": " + ssid
        view.findViewById<TextView>(R.id.tvScannerOui).text = OuiDb.dateLabel(this)
        view.findViewById<View>(R.id.btnScannerRun).setOnClickListener { runScan(ssid) }
        view.findViewById<View>(R.id.btnScannerOui).setOnClickListener { updateOui() }
        view.findViewById<View>(R.id.recyclerNetworks).visibility = View.GONE
        view.findViewById<View>(R.id.networkDetailContainer).visibility = View.GONE
        view.findViewById<View>(R.id.settingsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.listsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.historyContainer).visibility = View.GONE
        hideScanPanels(view)
        view.findViewById<View>(R.id.scannerEdit).visibility = View.GONE
        view.findViewById<View>(R.id.scannerContainer).visibility = View.VISIBLE
        runScan(ssid)
    }

    private fun hideScanner() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.scannerContainer).visibility = View.GONE
        view.findViewById<View>(R.id.networkDetailContainer).visibility = View.VISIBLE
    }

    private fun runScan(ssid: String) {
        val view = overlayView ?: return
        if (scanning) return
        scanning = true
        val status = view.findViewById<TextView>(R.id.tvScannerStatus)
        val results = view.findViewById<LinearLayout>(R.id.scannerResults)
        results.removeAllViews()
        status.text = "Сканирование…"
        setBusy(true)
        Thread {
            try {
                val r = LanScanner.scan(this, ssid) { msg -> mainHandler.post { status.text = msg } }
                LanScanner.save(this, r)
                mainHandler.post {
                    status.text = "Найдено устройств: ${r.rows.size} (${r.cidr})" +
                        (if (r.note.isNotEmpty()) "\n${r.note}" else "") +
                        "\nСохранено: ${LanScanner.LAST_FILE} (старые — в папке logs)"
                    lastScanRows = r.rows
                    renderScanRows()
                }
            } catch (e: Throwable) {
                mainHandler.post { status.text = "Ошибка сканирования: ${e.message}" }
            } finally {
                scanning = false
                mainHandler.post { setBusy(false) }
            }
        }.start()
    }

    private var lastScanRows: List<LanScanner.Row> = emptyList()

    private fun renderScanRows() {
        val view = overlayView ?: return
        val results = view.findViewById<LinearLayout>(R.id.scannerResults)
        results.removeAllViews()
        lastScanRows.forEach { row ->
            val sb = StringBuilder()
            sb.append(row.ip).append("  ").append(row.mac).append(if (row.own) "  ← этот девайс" else "")
            sb.append("\n  База: ").append(row.custom ?: "-")
            sb.append("\n  Хост: ").append(row.host ?: "-")
            sb.append("\n  Вендор: ").append(row.vendor)
            results.addView(TextView(this).apply {
                text = sb.toString()
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 12f
                setTextColor(
                    when {
                        row.own -> 0xFF81C784.toInt()
                        row.custom != null -> 0xFFFFD54F.toInt()
                        else -> 0xFFFFFFFF.toInt()
                    }
                )
                setPadding(0, 6, 0, 6)
                setOnClickListener { showNameEditor(row) }
                setOnLongClickListener {
                    copyToClipboard("${row.ip} ${row.mac} ${row.host ?: ""} ${row.custom ?: ""}".trim()); true
                }
            })
        }
    }

    private fun showNameEditor(row: LanScanner.Row) {
        val view = overlayView ?: return
        view.findViewById<TextView>(R.id.tvEditMac).text = "${row.ip}  ${row.mac}  (${row.host ?: row.vendor})"
        val et = view.findViewById<EditText>(R.id.etEditName)
        et.setText(row.custom ?: "")
        et.setSelection(et.text.length)
        view.findViewById<View>(R.id.scannerEdit).visibility = View.VISIBLE
        view.findViewById<View>(R.id.btnEditCancel).setOnClickListener {
            view.findViewById<View>(R.id.scannerEdit).visibility = View.GONE
        }
        view.findViewById<View>(R.id.btnEditSave).setOnClickListener {
            val name = et.text.toString().trim()
            view.findViewById<View>(R.id.scannerEdit).visibility = View.GONE
            Thread {
                LanScanner.setCustomName(this, row.mac, name)
                mainHandler.post {
                    lastScanRows = lastScanRows.map {
                        if (it.mac == row.mac) it.copy(custom = name.ifEmpty { null }) else it
                    }
                    renderScanRows()
                }
            }.start()
        }
    }

    // ---- История сканирований ----

    private var scanListSsid: String? = null
    private var scanListFromDetail = false
    private var scanViewPath: String? = null
    private val scanDateFmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())

    private fun hideScanPanels(view: View) {
        view.findViewById<View>(R.id.scanListContainer).visibility = View.GONE
        view.findViewById<View>(R.id.scanViewContainer).visibility = View.GONE
    }

    private fun showScanList(ssid: String?, fromDetail: Boolean) {
        val view = overlayView ?: return
        scanListSsid = ssid
        scanListFromDetail = fromDetail
        view.findViewById<TextView>(R.id.tvScanListTitle).text =
            if (ssid == null) getString(R.string.scan_history_title_all) else getString(R.string.scan_history_title_net, ssid)
        view.findViewById<MaxHeightScrollView>(R.id.scanListScroll).maxHeightPx =
            (resources.displayMetrics.heightPixels * 0.55f).toInt()
        listOf(R.id.recyclerNetworks, R.id.networkDetailContainer, R.id.settingsContainer, R.id.listsContainer,
            R.id.historyContainer, R.id.scannerContainer).forEach { view.findViewById<View>(it).visibility = View.GONE }
        view.findViewById<View>(R.id.scanViewContainer).visibility = View.GONE
        view.findViewById<View>(R.id.scanListContainer).visibility = View.VISIBLE
        val items = view.findViewById<LinearLayout>(R.id.scanListItems)
        items.removeAllViews()
        items.addView(TextView(this).apply { text = "…"; setTextColor(0x80FFFFFF.toInt()) })
        Thread {
            val list = ScanHistory.list(this, ssid)
            mainHandler.post {
                items.removeAllViews()
                if (list.isEmpty()) {
                    items.addView(TextView(this).apply {
                        text = getString(R.string.scan_history_empty)
                        setTextColor(0x80FFFFFF.toInt()); textSize = 13f
                    })
                }
                list.forEach { e ->
                    val sb = StringBuilder()
                    sb.append(if (e.time > 0) scanDateFmt.format(java.util.Date(e.time)) else "?")
                    if (ssid == null) sb.append("  ").append(e.ssid)
                    e.note?.let { sb.append("\n# ").append(it) }
                    items.addView(TextView(this).apply {
                        text = sb.toString()
                        textSize = 13f
                        setTextColor(if (e.note != null) 0xFFFFD54F.toInt() else 0xFFFFFFFF.toInt())
                        setPadding(0, 10, 0, 10)
                        setOnClickListener { showScanView(e) }
                    })
                }
            }
        }.start()
    }

    private fun hideScanList() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.scanListContainer).visibility = View.GONE
        if (scanListFromDetail) view.findViewById<View>(R.id.networkDetailContainer).visibility = View.VISIBLE
        else view.findViewById<View>(R.id.historyContainer).visibility = View.VISIBLE
    }

    private fun showScanView(e: ScanHistory.Entry) {
        val view = overlayView ?: return
        scanViewPath = e.path
        view.findViewById<TextView>(R.id.tvScanViewTitle).text =
            (if (e.time > 0) scanDateFmt.format(java.util.Date(e.time)) else "?") + "  " + e.ssid
        view.findViewById<MaxHeightScrollView>(R.id.scanViewScroll).maxHeightPx =
            (resources.displayMetrics.heightPixels * 0.38f).toInt()
        val tv = view.findViewById<TextView>(R.id.tvScanView)
        val et = view.findViewById<EditText>(R.id.etScanNote)
        val st = view.findViewById<TextView>(R.id.tvScanNoteStatus)
        tv.text = "…"; et.setText(""); st.text = ""
        val mapBtn = view.findViewById<Button>(R.id.btnScanViewMap)
        val g = ConnectionEventLog.geoFor(this, e.ssid, e.time)
        if (g?.devLat != null && g.devLon != null) {
            mapBtn.visibility = View.VISIBLE
            mapBtn.text = getString(R.string.open_on_map_device)
            mapBtn.setOnClickListener { openMap(g.devLat, g.devLon, e.ssid) }
        } else if (g?.lat != null && g.lon != null) {
            mapBtn.visibility = View.VISIBLE
            mapBtn.text = getString(R.string.open_on_map_ip)
            mapBtn.setOnClickListener { openMap(g.lat, g.lon, e.ssid) }
        } else mapBtn.visibility = View.GONE
        view.findViewById<View>(R.id.scanListContainer).visibility = View.GONE
        view.findViewById<View>(R.id.scanViewContainer).visibility = View.VISIBLE
        Thread {
            val text = ScanHistory.read(e.path)
            mainHandler.post {
                tv.text = ScanHistory.bodyOf(text)
                et.setText(ScanHistory.noteOf(text))
            }
        }.start()
    }

    private fun saveScanNote() {
        val view = overlayView ?: return
        val path = scanViewPath ?: return
        val note = view.findViewById<EditText>(R.id.etScanNote).text.toString()
        val st = view.findViewById<TextView>(R.id.tvScanNoteStatus)
        st.text = "…"
        Thread {
            val ok = ScanHistory.saveNote(this, path, note)
            mainHandler.post { st.text = if (ok) "Сохранено в файл" else "Не удалось сохранить" }
        }.start()
    }

    private fun updateOui() {
        val view = overlayView ?: return
        val tv = view.findViewById<TextView>(R.id.tvScannerOui)
        tv.text = "Скачиваю…"
        Thread {
            val (ok, msg) = OuiDb.update(this)
            mainHandler.post { tv.text = if (ok) OuiDb.dateLabel(this) + " — " + msg else "Не удалось: $msg" }
        }.start()
    }

    private fun showLists() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.settingsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.listsContainer).visibility = View.VISIBLE
    }

    private fun hideLists() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.listsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.settingsContainer).visibility = View.VISIBLE
    }

    private fun hideSettings() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.listsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.settingsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.recyclerNetworks).visibility = View.VISIBLE
    }

    private fun dismissOverlay() {
        speedCancel?.stop = true
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        stopSelf()
    }

    private fun setBusy(busy: Boolean) {
        if (!busy) stopCountdown()
        overlayView?.findViewById<ProgressBar>(R.id.scanProgress)?.visibility =
            if (busy) View.VISIBLE else View.GONE
    }

    // ---- Обратный отсчёт и прогресс сканирования ----
    // Драйвер не сообщает реальный прогресс сканирования, поэтому полоса — по времени ожидания
    // (оно известно заранее). Таймер тикает 4 раза в секунду и только пока идёт сканирование.
    private var countdownEnd = 0L
    private var countdownTotal = 1L

    private val countdownRunnable = object : Runnable {
        override fun run() {
            val bar = overlayView?.findViewById<ProgressBar>(R.id.scanProgress) ?: return
            val left = countdownEnd - System.currentTimeMillis()
            if (left <= 0) {
                // Время ожидания вышло — идёт итоговый опрос (быстрый), полоса снова «бегающая».
                bar.isIndeterminate = true
                setStatus(getString(R.string.scanning))
                return
            }
            bar.isIndeterminate = false
            bar.max = 1000
            bar.progress = ((countdownTotal - left) * 1000 / countdownTotal).toInt()
            setStatus(getString(R.string.scanning_countdown, ((left + 999) / 1000).toInt()))
            mainHandler.postDelayed(this, 250)
        }
    }

    private fun startCountdown(totalMs: Long) {
        countdownTotal = totalMs.coerceAtLeast(1)
        countdownEnd = System.currentTimeMillis() + totalMs
        mainHandler.removeCallbacks(countdownRunnable)
        mainHandler.post(countdownRunnable)
    }

    private fun stopCountdown() {
        mainHandler.removeCallbacks(countdownRunnable)
        overlayView?.findViewById<ProgressBar>(R.id.scanProgress)?.isIndeterminate = true
    }

    @Volatile
    private var settleUntil = 0L

    /** Подсвечивает кнопку режима сканирования, который запущен (или запускался последним). */
    private fun highlightScanMode(mode: AppSettings.ScanMode) {
        val view = overlayView ?: return
        listOf(
            R.id.btnScanFast to AppSettings.ScanMode.FAST,
            R.id.btnScanNormal to AppSettings.ScanMode.NORMAL,
            R.id.btnScanDeep to AppSettings.ScanMode.DEEP
        ).forEach { (id, m) ->
            val b = view.findViewById<Button>(id)
            val active = m == mode
            b.setBackgroundColor(if (active) 0x55FFFFFF else 0x00000000)
            b.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    /**
     * Режимы сканирования (start-scan, iw) работают только с root/привилегированной установкой.
     * В безрутовых режимах подключения кнопки и их настройки скрываем.
     */
    private fun applyScanUiVisibility() {
        val view = overlayView ?: return
        val rootMode = AppSettings.getConnectMode(this) == AppSettings.ConnectMode.PRIVILEGED
        view.findViewById<View>(R.id.scanModeRow).visibility = if (rootMode) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.scanSettingsGroup).visibility = if (rootMode) View.VISIBLE else View.GONE
    }

    private fun triggerScan(mode: AppSettings.ScanMode = AppSettings.getScanMode(this)) {
        highlightScanMode(mode)
        setStatus(getString(R.string.scanning))
        setBusy(true)
        mainHandler.removeCallbacks(fallbackRefreshRunnable)
        mainHandler.removeCallbacks(progressiveRunnable)

        if (mode == AppSettings.ScanMode.FAST) {
            // Быстро: только то, что уже есть в кэше системы и драйвера.
            stopCountdown()
            settleUntil = 0L
            refreshNetworks()
            return
        }

        val waitMs = AppSettings.getScanWaitSeconds(this) * 1000L +
            if (mode == AppSettings.ScanMode.DEEP) 3000L else 0L
        settleUntil = System.currentTimeMillis() + waitMs
        startCountdown(waitMs)

        // Эксперимент: процессный wifiManager.startScan() убран (гипотеза «залипания» клиента сканирования).
        Thread { RootWifiControl.startScanShell() }.start()
        if (mode == AppSettings.ScanMode.DEEP) {
            // Глубоко: второй проход напрямую через драйвер — ПОСЛЕ окончания системного (≈2,5 с),
            // иначе два скана мешают друг другу (iw отвечает «busy» или обрывает первый).
            mainHandler.postDelayed({ Thread { IwScanReader.trigger() }.start() }, 2500)
        }

        mainHandler.postDelayed(fallbackRefreshRunnable, waitMs)
        // Пока идёт сканирование — раз в ~1,2 с подбираем найденные сети и показываем их сразу.
        mainHandler.postDelayed(progressiveRunnable, 1000)
    }

    private val progressiveRunnable = object : Runnable {
        override fun run() {
            if (overlayView == null) return
            if (System.currentTimeMillis() >= settleUntil - 400) return // дальше — итоговый опрос
            if (!refreshing.get()) refreshNetworks(progressive = true)
            mainHandler.postDelayed(this, 1200)
        }
    }

    // Итоговый опрос после выдержки; если предыдущий ещё идёт — чуть подождать и повторить.
    private val fallbackRefreshRunnable = object : Runnable {
        override fun run() {
            if (refreshing.get()) mainHandler.postDelayed(this, 700) else refreshNetworks()
        }
    }

    private fun loadWidthCache(): MutableMap<String, Int> {
        val map = mutableMapOf<String, Int>()
        try {
            val o = org.json.JSONObject(getSharedPreferences("wifi_overlay_widths", MODE_PRIVATE).getString("cache", "{}") ?: "{}")
            o.keys().forEach { k -> map[k] = o.getInt(k) }
        } catch (_: Exception) {
        }
        return map
    }

    private fun saveWidthCache(map: Map<String, Int>) {
        try {
            val o = org.json.JSONObject()
            map.forEach { (k, v) -> o.put(k, v) }
            getSharedPreferences("wifi_overlay_widths", MODE_PRIVATE).edit().putString("cache", o.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun setStatus(text: String) {
        overlayView?.findViewById<TextView>(R.id.tvStatus)?.text = text
    }

    /**
     * Ширина канала есть только в стандартном ScanResult (WifiManager.getScanResults()),
     * не в текстовом выводе `cmd wifi list-scan-results`. Раньше этот метод был
     * пуст для сторонних приложений на этой прошивке — теперь, когда мы
     * привилегированное системное приложение, пробуем его напрямую; если вдруг
     * всё равно пусто, просто не показываем ширину канала (не критично).
     */
    /**
     * Ширина канала: раньше пробовали через WifiManager.scanResults(), но даже
     * под привилегиями он оказался пуст на этой прошивке (проверено). Источник —
     * `iw dev wlan0 scan` напрямую (см. IwScanReader).
     */
    private fun fetchChannelWidths(): Map<String, Int> {
        return try {
            IwScanReader.readChannelWidths()
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Дополняет уже показанный список найденными сетями (во время сканирования сети появляются по мере нахождения). */
    private fun publishMerged(newList: List<NetworkItem>) {
        val map = LinkedHashMap<String, NetworkItem>()
        adapter.current().forEach { map[it.ssid] = it }
        newList.forEach { map[it.ssid] = it }
        adapter.submit(
            map.values.sortedWith(
                compareByDescending<NetworkItem> { it.isConnected }.thenByDescending { it.level }
            )
        )
    }

    private fun refreshNetworks(progressive: Boolean = false) {
        if (!progressive) mainHandler.removeCallbacks(fallbackRefreshRunnable)
        // Не запускаем второй параллельный опрос поверх идущего.
        if (!refreshing.compareAndSet(false, true)) return
        Thread {
          try {
            val scanEntries = RootWifiControl.scanNetworks()
            BssidStore.learn(this, scanEntries.map { it.bssid to it.ssid })
            val currentSsid = RootWifiControl.currentSsid()
            val savedNames = RootWifiControl.listSavedNetworkNames()
            knownSaved = savedNames.toSet()
            val widthCache = loadWidthCache()

            // Объединяем системный список и кэш драйвера (iw): сеть, пропавшая из одного, может быть в другом.
            fun build(iw: List<IwScanReader.IwNet>): List<NetworkItem> {
                val sys = scanEntries.groupBy { it.ssid }.mapValues { e -> e.value.maxByOrNull { it.rssi }!! }
                val iwBy = iw.associateBy { it.ssid }
                return (sys.keys + iwBy.keys).map { ssid ->
                    val s = sys[ssid]
                    val i = iwBy[ssid]
                    val useIw = i != null && (s == null || i.rssi > s.rssi)
                    NetworkItem(
                        ssid = ssid,
                        isSecured = s?.secured ?: i!!.secured,
                        level = if (useIw) i!!.rssi else s!!.rssi,
                        frequency = if (useIw) i!!.frequency else s!!.frequency,
                        channelWidthMhz = i?.widthMhz ?: widthCache[ssid],
                        isConnected = ssid == currentSsid,
                        isSaved = savedNames.contains(ssid)
                    )
                }.sortedWith(
                    compareByDescending<NetworkItem> { it.isConnected }
                        .thenByDescending { it.level }
                )
            }

            // Сначала сразу показываем системный список, индикатор гасим — дальше ничего не блокирует.
            val quick = build(emptyList())
            mainHandler.post {
                if (progressive) {
                    if (quick.isNotEmpty()) publishMerged(quick)
                } else {
                    adapter.submit(quick)
                    SeenNetworks.record(this, quick)
                    updateArchive()
                    setBusy(false)
                    setStatus(
                        if (quick.isEmpty()) getString(R.string.no_networks)
                        else getString(R.string.networks_found, quick.size)
                    )
                }
            }

            // Затем (с таймаутом) читаем кэш драйвера, объединяем и запоминаем ширину каналов.
            val iwNets = try { IwScanReader.readNetworks() } catch (e: Exception) { emptyList() }
            val upMin = (android.os.SystemClock.elapsedRealtime() -
                android.os.Process.getStartElapsedRealtime()) / 60000
            RootShell.timingLog("[scan] sys=${scanEntries.size} iw=${iwNets.size} merged=${build(iwNets).size} proc_uptime_min=$upMin")
            if (iwNets.isNotEmpty()) {
                iwNets.forEach { widthCache[it.ssid] = it.widthMhz }
                saveWidthCache(widthCache)
                val full = build(iwNets)
                mainHandler.post {
                    if (progressive) {
                        publishMerged(full)
                    } else {
                        adapter.submit(full)
                        SeenNetworks.record(this, full)
                        updateArchive()
                        setStatus(getString(R.string.networks_found, full.size))
                    }
                }
            }
          } catch (e: Throwable) {
            if (!progressive) mainHandler.post {
                setBusy(false)
                setStatus(getString(R.string.no_networks))
            }
          } finally {
            refreshing.set(false)
            syncTimingLog()
          }
        }.start()
    }

    private fun onNetworkSelected(network: NetworkItem) {
        if (network.isConnected) return
        if (!network.isSecured) {
            connectAndReport(network, null)
            return
        }
        val cached = PasswordStore.get(this, network.ssid)
        if (cached != null) {
            connectAndReport(network, cached)
        } else {
            showPasswordPrompt(network)
        }
    }

    private fun showPasswordPrompt(network: NetworkItem) {
        val view = overlayView ?: return
        val promptContainer = view.findViewById<View>(R.id.passwordPromptContainer)
        val recycler = view.findViewById<View>(R.id.recyclerNetworks)
        val ssidLabel = view.findViewById<TextView>(R.id.tvPasswordSsid)
        val input = view.findViewById<EditText>(R.id.etPassword)

        ssidLabel.text = network.ssid
        input.setText("")
        input.hint = if (network.isSaved) {
            getString(R.string.password_hint_saved)
        } else {
            getString(R.string.password_hint)
        }
        promptContainer.visibility = View.VISIBLE
        recycler.visibility = View.GONE

        view.findViewById<View>(R.id.btnPasswordCancel).setOnClickListener {
            promptContainer.visibility = View.GONE
            recycler.visibility = View.VISIBLE
        }
        view.findViewById<View>(R.id.btnPasswordConnect).setOnClickListener {
            val pass = input.text.toString().ifBlank { null }
            if (pass == null) {
                input.error = getString(R.string.password_required)
                return@setOnClickListener
            }
            promptContainer.visibility = View.GONE
            recycler.visibility = View.VISIBLE
            connectAndReport(network, pass)
        }
    }

    private fun connectAndReport(network: NetworkItem, password: String?) {
        setStatus(getString(R.string.connecting, network.ssid))
        setBusy(true)
        Thread {
            try { HostnameSpoofer.prepareForConnect(this, network.ssid) } catch (_: Throwable) {}
            val ok = when (AppSettings.getConnectMode(this)) {
                AppSettings.ConnectMode.PRIVILEGED ->
                    WifiPrivilegedConnector.connect(this, network.ssid, password, network.isSecured)
                AppSettings.ConnectMode.SUGGESTION ->
                    WifiSuggestionConnector.connect(this, network.ssid, password, network.isSecured)
                AppSettings.ConnectMode.SPECIFIER ->
                    WifiConnector.connect(this, network.ssid, password, network.isSecured)
            }
            if (ok && !password.isNullOrEmpty()) {
                PasswordStore.put(this, network.ssid, password)
            }
            mainHandler.post {
                setStatus(
                    if (ok) getString(R.string.connected, network.ssid)
                    else getString(R.string.connect_failed, network.ssid)
                )
                mainHandler.postDelayed({ triggerScan() }, 2000)
            }
        }.start()
    }

    // ---- Детали сети (долгий тап) ----

    private fun showNetworkDetail(network: NetworkItem) {
        val view = overlayView ?: return
        val detailContainer = view.findViewById<LinearLayout>(R.id.networkDetailContainer)
        val recycler = view.findViewById<View>(R.id.recyclerNetworks)
        val fieldsContainer = view.findViewById<LinearLayout>(R.id.detailFieldsContainer)
        val title = view.findViewById<TextView>(R.id.tvDetailTitle)

        title.text = network.ssid
        fieldsContainer.removeAllViews()
        addGeoRows(fieldsContainer, network)

        when {
            network.isConnected -> {
                addScanButtons(fieldsContainer, network.ssid, true)
                collectLiveConnectionInfo().forEach { (label, value) ->
                    addDetailRow(fieldsContainer, label, value)
                }
                addConnectionDurationRow(fieldsContainer, network.ssid)
                addExtInfoRows(fieldsContainer, network.ssid, true)
            }
            network.isSaved -> {
                addScanButtons(fieldsContainer, network.ssid, false)
                val history = SystemConnectionHistory.historyFor(network.ssid)
                val snapshot = NetworkSnapshotStore.get(this, network.ssid)
                if (history != null || snapshot != null) {
                    val connectedAt = history?.lastConnectedAt ?: snapshot?.connectedAt
                    if (connectedAt != null) {
                        addDetailRow(fieldsContainer, getString(R.string.detail_last_connected), formatDateTime(connectedAt))
                            .setOnClickListener { showHistory(network.ssid) }
                    }
                    if (history?.lastDisconnectedAt != null) {
                        addDetailRow(fieldsContainer, getString(R.string.detail_last_disconnected), formatDateTime(history.lastDisconnectedAt))
                    }
                    val freq = snapshot?.frequency ?: history?.frequency
                    freq?.let {
                        val widthText = snapshot?.channelWidthMhz?.let { w -> ", $w МГц" } ?: ""
                        addDetailRow(fieldsContainer, getString(R.string.detail_network_params), "${it} МГц, канал ${NetworkAdapter.frequencyToChannel(it)}$widthText")
                    }
                    snapshot?.ip?.let { addDetailRow(fieldsContainer, getString(R.string.detail_ip), it) }
                    snapshot?.gateway?.let { addDetailRow(fieldsContainer, getString(R.string.detail_gateway), it) }
                    snapshot?.dns1?.let { addDetailRow(fieldsContainer, getString(R.string.detail_dns1), it) }
                    snapshot?.dns2?.let { addDetailRow(fieldsContainer, getString(R.string.detail_dns2), it) }
                    snapshot?.linkSpeedMbps?.let { addDetailRow(fieldsContainer, getString(R.string.detail_speed), "$it Мбит/с") }
                    addExtInfoRows(fieldsContainer, network.ssid, false)
                    addDetailRow(fieldsContainer, getString(R.string.detail_archived_title), getString(R.string.detail_archived_note))
                } else {
                    addDetailRow(fieldsContainer, getString(R.string.detail_archived_title), getString(R.string.detail_archived_body))
                }
            }
            else -> {
                addDetailRow(fieldsContainer, getString(R.string.detail_unknown_title), getString(R.string.detail_unknown_body))
            }
        }

        if (network.isSaved || network.isConnected) addMacRow(fieldsContainer, network.ssid)
        setupDetailButtons(view, network)
        recycler.visibility = View.GONE
        detailContainer.visibility = View.VISIBLE
    }

    /** Кнопки сканера: «Запустить сканер» (только для подключённой сети) и «Прошлые сканы». */
    private fun addScanButtons(container: LinearLayout, ssid: String, canScan: Boolean) {
        val row = LayoutInflater.from(this).inflate(R.layout.item_scan_buttons, container, false)
        val run = row.findViewById<Button>(R.id.btnRunScanner)
        if (canScan) run.setOnClickListener { showScanner(ssid) } else run.visibility = View.GONE
        row.findViewById<Button>(R.id.btnScanHistory).setOnClickListener { showScanList(ssid, true) }
        container.addView(row)
    }

    /** Строка «MAC сети»: показывает подменный MAC из mac_addresses.txt; нажатие — сгенерировать новый. */
    private fun addMacRow(container: LinearLayout, ssid: String) {
        val row = addDetailRow(container, getString(R.string.detail_mac), "…")
        val tv = row.findViewById<TextView>(R.id.tvValue)
        Thread {
            val trusted = ListFileStore.read(this, ListFileStore.TRUSTED).contains(ssid)
            val mac = MacPrivacy.macEntries(this)[ssid]
            mainHandler.post {
                if (trusted) {
                    tv.text = getString(R.string.detail_mac_trusted)
                    return@post
                }
                tv.text = mac?.let { "$it\n" + getString(R.string.detail_mac_tap) } ?: getString(R.string.detail_mac_auto)
                row.setOnClickListener {
                    tv.text = "…"
                    Thread {
                        val newMac = MacPrivacy.setNetworkMac(this, ssid)
                        MacPrivacy.applyToSaved(this)
                        mainHandler.post { tv.text = getString(R.string.detail_mac_new, newMac) }
                    }.start()
                }
            }
        }.start()
    }

    private fun setupDetailButtons(view: View, network: NetworkItem) {
        val btnHist = view.findViewById<Button>(R.id.btnDetailHistory)
        val hasHistory = ConnectionEventLog.readForSsid(this, network.ssid).isNotEmpty()
        btnHist.isEnabled = hasHistory
        btnHist.alpha = if (hasHistory) 1f else 0.35f
        btnHist.setOnClickListener { showHistory(network.ssid) }

        val btnForget = view.findViewById<Button>(R.id.btnDetailForget)
        btnForget.text = getString(R.string.detail_forget)
        btnForget.visibility = if (network.isSaved) View.VISIBLE else View.GONE
        var armed = false
        btnForget.setOnClickListener {
            if (!armed) {
                armed = true
                btnForget.text = getString(R.string.detail_forget_confirm)
                mainHandler.postDelayed({
                    armed = false
                    btnForget.text = getString(R.string.detail_forget)
                }, 4000)
                return@setOnClickListener
            }
            btnForget.isEnabled = false
            Thread {
                val ok = forgetNetwork(network.ssid)
                mainHandler.post {
                    btnForget.isEnabled = true
                    if (ok) {
                        hideNetworkDetail()
                        setStatus(getString(R.string.forgot_ok, network.ssid))
                    } else {
                        setStatus(getString(R.string.forgot_fail, network.ssid))
                    }
                }
            }.start()
        }
    }

    /**
     * Забыть сеть. Прямой WifiManager.removeNetwork не работает (нет NETWORK_SETTINGS), поэтому
     * сеть ставится в очередь, а модуль удалит её из WifiConfigStore.xml при загрузке.
     * Возвращает true, если очередь записана.
     */
    private fun forgetNetwork(ssid: String): Boolean {
        val ok = MacPrivacy.queueForget(this, ssid)
        if (ok) PasswordStore.remove(this, ssid)
        return ok
    }

    private fun hideNetworkDetail() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.networkDetailContainer).visibility = View.GONE
        view.findViewById<View>(R.id.recyclerNetworks).visibility = View.VISIBLE
    }

    private fun collectLiveConnectionInfo(): List<Pair<String, String>> {
        @Suppress("DEPRECATION")
        val dhcp = wifiManager.dhcpInfo ?: return emptyList()
        fun fmt(ip: Int): String = Formatter.formatIpAddress(ip)

        val list = mutableListOf<Pair<String, String>>()
        list.add(getString(R.string.detail_ip) to fmt(dhcp.ipAddress))
        list.add(getString(R.string.detail_gateway) to fmt(dhcp.gateway))
        list.add(getString(R.string.detail_netmask) to fmt(dhcp.netmask))
        if (dhcp.dns1 != 0) list.add(getString(R.string.detail_dns1) to fmt(dhcp.dns1))
        if (dhcp.dns2 != 0) list.add(getString(R.string.detail_dns2) to fmt(dhcp.dns2))
        if (dhcp.serverAddress != 0) list.add(getString(R.string.detail_dhcp_server) to fmt(dhcp.serverAddress))

        @Suppress("DEPRECATION")
        val info = wifiManager.connectionInfo
        if (info != null) {
            val speedText = if (Build.VERSION.SDK_INT >= 29) {
                val tx = info.txLinkSpeedMbps
                val rx = info.rxLinkSpeedMbps
                "↑${if (tx > 0) tx else "?"} / ↓${if (rx > 0) rx else "?"} Мбит/с"
            } else {
                "${info.linkSpeed} Мбит/с"
            }
            list.add(getString(R.string.detail_speed) to speedText)
        }
        return list
    }

    private fun addConnectionDurationRow(container: LinearLayout, ssid: String) {
        val connectedAt = SystemConnectionHistory.historyFor(ssid)?.lastConnectedAt ?: return
        addDetailRow(container, getString(R.string.detail_connected_since), formatDateTime(connectedAt))
            .setOnClickListener { showHistory(ssid) }
        addDetailRow(container, getString(R.string.detail_duration), formatDuration(System.currentTimeMillis() - connectedAt))
    }

    private fun formatDateTime(millis: Long): String {
        val fmt = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault())
        return fmt.format(java.util.Date(millis))
    }

    private fun formatDuration(millis: Long): String {
        val totalSeconds = millis / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> "${hours} ч ${minutes} мин"
            minutes > 0 -> "${minutes} мин ${seconds} сек"
            else -> "${seconds} сек"
        }
    }

    private fun addDetailRow(container: LinearLayout, label: String, value: String): View {
        val row = LayoutInflater.from(this).inflate(R.layout.item_detail_row, container, false)
        row.findViewById<TextView>(R.id.tvLabel).text = label
        row.findViewById<TextView>(R.id.tvValue).text = value
        row.findViewById<View>(R.id.btnCopy).setOnClickListener {
            copyToClipboard(value)
        }
        container.addView(row)
        return row
    }

    // ---- История подключений ----

    /** Откуда открыли историю: true — из деталей сети (назад вернёт к ним). */
    private var historyFromDetail = false

    private var speedCancel: SpeedTest.Cancel? = null
    private var speedRunning = false
    private var speedServers: List<SpeedTest.Server>? = null

    private fun addExtInfoRows(container: LinearLayout, ssid: String, connected: Boolean) {
        val e = ConnectionEventLog.lastExt(this, ssid)
        if (e?.extIp == null) {
            if (connected) addDetailRow(container, getString(R.string.detail_ext_ip), getString(R.string.detail_ext_pending))
        } else {
            addDetailRow(container, getString(R.string.detail_ext_ip),
                e.extIp + if (connected) "" else "  (" + formatDateTime(e.timestamp) + ")")
            e.isp?.let { addDetailRow(container, getString(R.string.detail_ext_isp), it) }
            if (e.geo != null || e.lat != null) {
                val hasMap = e.lat != null && e.lon != null
                val row = addDetailRow(container, getString(R.string.detail_ext_geo) + " (по IP)",
                    (e.geo ?: "%.4f, %.4f".format(e.lat, e.lon)) + if (hasMap) "\n" + getString(R.string.open_on_map_ip) else "")
                if (hasMap) row.setOnClickListener { openMap(e.lat!!, e.lon!!, ssid) }
            }
        }
        ConnectionEventLog.readForSsid(this, ssid).firstOrNull { it.eventType == ConnectionEventLog.TYPE_CONNECTED && it.devLat != null }?.let { d ->
            val row = addDetailRow(container, getString(R.string.detail_devloc),
                "%.5f, %.5f (%s)\n".format(d.devLat, d.devLon, d.devNote ?: "") + getString(R.string.open_on_map_device))
            row.setOnClickListener { openMap(d.devLat!!, d.devLon!!, ssid) }
        }
        ConnectionEventLog.lastSpeed(this, ssid)?.let { addDetailRow(container, getString(R.string.detail_speedtest), speedText(it) + "  (" + formatDateTime(it.timestamp) + ")") }
    }

    private fun speedText(e: ConnectionEventLog.Entry): String {
        val p = mutableListOf<String>()
        e.testDl?.let { p.add("↓ %.1f".format(it)) }
        e.testUl?.let { p.add("↑ %.1f".format(it)) }
        var s = p.joinToString(" ") + " Мбит/с"
        e.testPing?.let { s += ", пинг %.0f мс".format(it) }
        e.testServer?.let { s += " · $it" }
        return s
    }

    /** Открывает точку в любом приложении карт (geo:-интент); оверлей закрываем, чтобы не перекрывал карту. */
    private fun openMap(lat: Double, lon: Double, label: String) {
        val uri = android.net.Uri.parse("geo:$lat,$lon?q=$lat,$lon(" + android.net.Uri.encode(label) + ")")
        try {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            dismissOverlay()
        } catch (_: Exception) {
            // нет приложения карт — открываем точку в браузере
            try {
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://www.google.com/maps/search/?api=1&query=$lat,$lon"))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                dismissOverlay()
            } catch (_: Exception) {
                android.widget.Toast.makeText(this, getString(R.string.no_map_app), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------- «Запомнить ГЕО точки» ----------
    private var geoFilterSsid: String? = null
    private var geoFromDetail = false

    private fun addGeoRows(container: LinearLayout, network: NetworkItem) {
        val mine = GeoPoints.all(this).filter { it.ssid == network.ssid }
        if (mine.isNotEmpty()) {
            addDetailRow(container, "Сохранённые точки (гео)",
                "${mine.size}, последняя " + formatDateTime(mine.first().time)).setOnClickListener {
                showGeoPoints(network.ssid, true)
            }
        }
        if (network.isArchive) return // запоминаем только сети, обнаруженные прямо сейчас
        val btn = Button(this).apply {
            text = "📍 Запомнить ГЕО точки"
            isAllCaps = false
            setTextColor(0xFFFFD54F.toInt())
            background = androidx.core.content.ContextCompat.getDrawable(this@OverlayService, R.drawable.bg_btn_yellow)
        }
        btn.setOnClickListener {
            btn.isEnabled = false
            btn.text = "Определяю место…"
            Thread {
                val fix = try { DeviceLocation.get(this) } catch (_: Throwable) { null }
                val bssid = try {
                    RootWifiControl.scanNetworks().filter { it.ssid == network.ssid }.maxByOrNull { it.rssi }?.bssid
                        ?.takeIf { it.isNotEmpty() }
                } catch (_: Throwable) { null }
                if (fix != null) {
                    val now = System.currentTimeMillis()
                    GeoPoints.add(this, GeoPoints.Point(now, now, network.ssid, bssid, network.isSecured, network.level,
                        network.frequency, network.channelWidthMhz, fix.lat, fix.lon, fix.note))
                }
                mainHandler.post {
                    adapter.geoSaved = GeoPoints.ssids(this)
                    adapter.notifyDataSetChanged()
                    btn.isEnabled = true
                    btn.text = if (fix != null) "✓ Запомнено (${fix.note}). Запомнить ещё раз" else "Место не определено — повторить"
                }
            }.start()
        }
        container.addView(btn)
    }

    private fun showGeoPoints(ssid: String?, fromDetail: Boolean) {
        val view = overlayView ?: return
        geoFilterSsid = ssid
        geoFromDetail = fromDetail
        view.findViewById<TextView>(R.id.tvGeoTitle).text =
            if (ssid == null) "Сохранённые точки (гео)" else "Точки (гео): $ssid"
        view.findViewById<EditText>(R.id.etGeoSearch).setText("")
        view.findViewById<MaxHeightScrollView>(R.id.geoScroll).maxHeightPx =
            (resources.displayMetrics.heightPixels * 0.45f).toInt()
        listOf(R.id.recyclerNetworks, R.id.archiveContainer, R.id.networkDetailContainer, R.id.settingsContainer,
            R.id.listsContainer, R.id.historyContainer, R.id.scannerContainer, R.id.scanListContainer,
            R.id.scanViewContainer, R.id.speedContainer).forEach { view.findViewById<View>(it).visibility = View.GONE }
        view.findViewById<View>(R.id.geoContainer).visibility = View.VISIBLE
        renderGeoPoints()
    }

    private fun hideGeoPoints() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.geoContainer).visibility = View.GONE
        if (geoFromDetail) view.findViewById<View>(R.id.networkDetailContainer).visibility = View.VISIBLE
        else view.findViewById<View>(R.id.historyContainer).visibility = View.VISIBLE
    }

    private fun renderGeoPoints() {
        val view = overlayView ?: return
        val items = view.findViewById<LinearLayout>(R.id.geoItems)
        val q = view.findViewById<EditText>(R.id.etGeoSearch).text.toString().trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        items.removeAllViews()
        val list = GeoPoints.all(this).filter { p ->
            (geoFilterSsid == null || p.ssid == geoFilterSsid) && run {
                val hay = (p.ssid + " " + (p.bssid ?: "") + " " + p.note + " %.5f %.5f ".format(p.lat, p.lon) +
                    formatDateTime(p.time) + " " + p.frequency + " " + (if (p.secured) "защищена" else "открытая")).lowercase()
                q.all { hay.contains(it) }
            }
        }
        if (list.isEmpty()) {
            items.addView(TextView(this).apply {
                text = "Нет сохранённых точек. Долгое нажатие на сеть → «Запомнить ГЕО точки»."
                setTextColor(0x80FFFFFF.toInt()); textSize = 13f
            })
        }
        list.forEach { p ->
            val ch = if (p.frequency > 0) "канал ${NetworkAdapter.frequencyToChannel(p.frequency)}" else ""
            val w = p.widthMhz?.let { ", $it МГц" } ?: ""
            items.addView(TextView(this).apply {
                text = "📍 ${p.ssid}  ·  " + formatDateTime(p.time) + "\n" +
                    (p.bssid?.let { "$it · " } ?: "") + (if (p.secured) "защищена" else "открытая") + " · ${p.rssi} дБм · $ch$w\n" +
                    "%.5f, %.5f (%s)".format(p.lat, p.lon, p.note)
                textSize = 13f
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(0, 10, 0, 2)
            })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, 8) }
            actions.addView(TextView(this).apply {
                text = "📍 На карте"
                setTextColor(0xFF4FC3F7.toInt()); textSize = 13f
                setPadding(0, 4, 24, 4)
                setOnClickListener { openMap(p.lat, p.lon, p.ssid) }
            })
            var armed = false
            actions.addView(TextView(this).apply {
                text = "🗑 Удалить"
                setTextColor(0xFFE57373.toInt()); textSize = 13f
                setPadding(0, 4, 0, 4)
                setOnClickListener {
                    if (!armed) {
                        armed = true; text = "Точно удалить?"
                        mainHandler.postDelayed({ armed = false; text = "🗑 Удалить" }, 3000)
                    } else {
                        GeoPoints.remove(this@OverlayService, p.id)
                        adapter.geoSaved = GeoPoints.ssids(this@OverlayService)
                        adapter.notifyDataSetChanged()
                        renderGeoPoints()
                    }
                }
            })
            items.addView(actions)
        }
    }

    private fun showSpeed() {
        val view = overlayView ?: return
        listOf(R.id.recyclerNetworks, R.id.archiveContainer, R.id.networkDetailContainer, R.id.settingsContainer,
            R.id.listsContainer, R.id.historyContainer, R.id.scannerContainer, R.id.scanListContainer,
            R.id.scanViewContainer, R.id.geoContainer).forEach { view.findViewById<View>(it).visibility = View.GONE }
        view.findViewById<View>(R.id.speedContainer).visibility = View.VISIBLE
        view.findViewById<MaxHeightScrollView>(R.id.speedScroll).maxHeightPx =
            (resources.displayMetrics.heightPixels * 0.35f).toInt()
        val info = view.findViewById<TextView>(R.id.tvSpeedInfo)
        val status = view.findViewById<TextView>(R.id.tvSpeedStatus)
        val list = view.findViewById<LinearLayout>(R.id.speedServers)
        if (!speedRunning) view.findViewById<TextView>(R.id.tvSpeedResult).text = ""
        list.removeAllViews()
        status.text = ""
        val wifi = NetUtil.wifiNetwork(this)
        if (wifi == null) { // не подключены — не пытаемся измерять «в пустоту»
            info.text = getString(R.string.speed_no_wifi)
            return
        }
        info.text = getString(R.string.speed_info_loading)
        Thread {
            val x = ExtInfoFetcher.fetch(wifi)
            mainHandler.post {
                info.text = if (x == null) getString(R.string.speed_info_fail) else
                    getString(R.string.detail_ext_ip) + ": " + x.ip + "\n" + getString(R.string.detail_ext_isp) + ": " +
                        (x.isp ?: "?") + "\n" + getString(R.string.detail_ext_geo) + ": " + (x.geo ?: "?")
            }
        }.start()
        loadSpeedServers(false)
    }

    private val speedPings = HashMap<String, Pair<Double, Double>?>()
    private var speedSorted = false
    private var pingGen = 0

    private fun loadSpeedServers(force: Boolean) {
        val view = overlayView ?: return
        val status = view.findViewById<TextView>(R.id.tvSpeedStatus)
        val wifi = NetUtil.wifiNetwork(this)
        if (wifi == null) { status.text = getString(R.string.speed_no_wifi); return }
        if (!force) speedServers?.let { renderSpeedServers(it); return }
        pingGen++
        status.text = getString(R.string.speed_servers_loading)
        Thread {
            val l = try { SpeedTest.servers(this, wifi, force) } catch (_: Exception) { null }
            mainHandler.post {
                if (l == null || l.isEmpty()) status.text = getString(R.string.speed_servers_fail)
                else {
                    speedServers = l
                    if (force) { speedPings.clear(); speedSorted = false }
                    renderSpeedServers(l)
                }
            }
        }.start()
    }

    /** Пингует все серверы параллельно (4 коротких запроса каждый), затем сортирует по пингу. */
    private fun sortSpeedServers() {
        val view = overlayView ?: return
        val l = speedServers ?: return
        if (speedRunning) return
        val net = NetUtil.wifiNetwork(this) ?: return
        val g = ++pingGen
        val status = view.findViewById<TextView>(R.id.tvSpeedStatus)
        speedPings.clear()
        speedSorted = false
        Thread {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(12)
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            l.forEach { s ->
                pool.execute {
                    if (g != pingGen) return@execute
                    val r = try { SpeedTest.quickPing(net, s) } catch (_: Exception) { null }
                    val n = done.incrementAndGet()
                    mainHandler.post {
                        if (g != pingGen) return@post
                        speedPings[s.ping] = r
                        status.text = "Проверка пинга: $n/${l.size}"
                        if (n == l.size) { speedSorted = true; status.text = getString(R.string.speed_pick); renderSpeedServers(l) }
                    }
                }
            }
            pool.shutdown()
        }.start()
    }

    private fun renderSpeedServers(l0: List<SpeedTest.Server>) {
        val view = overlayView ?: return
        if (view.findViewById<TextView>(R.id.tvSpeedStatus).text.toString().startsWith("Проверка").not())
            view.findViewById<TextView>(R.id.tvSpeedStatus).text = getString(R.string.speed_pick)
        val list = view.findViewById<LinearLayout>(R.id.speedServers)
        list.removeAllViews()
        val l = if (speedSorted) l0.sortedBy { speedPings[it.ping]?.first ?: Double.MAX_VALUE } else l0
        l.forEach { s ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(8, 12, 8, 12)
                setOnClickListener { startSpeedTest(s) }
            }
            row.addView(TextView(this).apply {
                text = s.name + (s.sponsor?.let { "\n  $it" } ?: "")
                textSize = 13f
                setTextColor(0xFFFFFFFF.toInt())
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (speedPings.containsKey(s.ping)) {
                val p = speedPings[s.ping]
                row.addView(TextView(this).apply {
                    text = if (p == null) "—" else "%.0f мс (±%.0f)".format(p.first, p.second)
                    textSize = 12f
                    setTextColor(if (p == null) 0x80FFFFFF.toInt() else 0xFF81C784.toInt())
                })
            }
            list.addView(row)
        }
    }

    private fun startSpeedTest(s: SpeedTest.Server) {
        val view = overlayView ?: return
        if (speedRunning) return
        val status = view.findViewById<TextView>(R.id.tvSpeedStatus)
        val result = view.findViewById<TextView>(R.id.tvSpeedResult)
        val stop = view.findViewById<View>(R.id.btnSpeedStop)
        val net = NetUtil.wifiNetwork(this)
        if (net == null) { status.text = getString(R.string.speed_no_wifi); return }
        val cancel = SpeedTest.Cancel()
        speedCancel = cancel
        speedRunning = true
        stop.visibility = View.VISIBLE
        result.text = s.name
        Thread {
            fun ui(t: String) = mainHandler.post { status.text = t }
            fun res(t: String) = mainHandler.post { result.text = t }
            try {
                ui("Пинг…")
                val p = SpeedTest.ping(net, s, cancel)
                if (p == null) { ui(if (cancel.stop) "Остановлено" else "Сервер недоступен"); return@Thread }
                val head = s.name + "\nПинг %.0f мс · джиттер %.1f мс".format(p.first, p.second)
                res(head)
                ui("Загрузка…")
                val d = SpeedTest.download(net, s, 10, cancel) { v -> res(head + "\n↓ %.1f Мбит/с".format(v)) }
                if (d == null) { ui("Остановлено или нет данных"); return@Thread }
                val h2 = head + "\n↓ %.1f Мбит/с".format(d)
                res(h2)
                val ssidNow = ConnectionEventLog.getLastConnectedSsid(this)
                if (ssidNow != null) ConnectionEventLog.updateSpeed(this, ssidNow, p.first, d, null, s.name)
                ui("Отдача…")
                val u = SpeedTest.upload(net, s, 10, cancel) { v -> res(h2 + "\n↑ %.1f Мбит/с…".format(v)) }
                if (u == null) { ui("Отдача: остановлено или нет данных"); return@Thread }
                res(h2 + "\n↑ %.1f Мбит/с".format(u))
                if (ssidNow != null && ConnectionEventLog.updateSpeed(this, ssidNow, p.first, d, u, s.name) &&
                    AppSettings.isConnectionLogEnabled(this)) {
                    val ts = java.text.SimpleDateFormat("yyyy.MM.dd HH:mm:ss", java.util.Locale.getDefault()).format(System.currentTimeMillis())
                    ConnectionLogFile.appendLine(this, "$ts - $ssidNow - замер скорости: ↓ %.1f ↑ %.1f Мбит/с, пинг %.0f мс, сервер ${s.name}".format(d, u, p.first))
                }
                ui("Готово")
            } catch (e: Exception) {
                ui("Ошибка: ${e.message}")
            } finally {
                mainHandler.post { speedRunning = false; stop.visibility = View.GONE }
            }
        }.start()
    }

    private fun hideSpeed() {
        val view = overlayView ?: return
        pingGen++
        speedCancel?.stop = true
        view.findViewById<View>(R.id.speedContainer).visibility = View.GONE
        view.findViewById<View>(R.id.recyclerNetworks).visibility = View.VISIBLE
        updateArchive()
    }

    private fun showHistory(ssid: String?) {
        val view = overlayView ?: return
        val container = view.findViewById<LinearLayout>(R.id.historyContainer)
        val list = view.findViewById<LinearLayout>(R.id.historyListContainer)
        view.findViewById<TextView>(R.id.tvHistoryTitle).text =
            if (ssid == null) getString(R.string.history_title_global) else getString(R.string.history_title_network, ssid)

        historyFromDetail = ssid != null
        list.removeAllViews()
        val entries = if (ssid == null) ConnectionEventLog.readAll(this).sortedByDescending { it.timestamp }
        else ConnectionEventLog.readForSsid(this, ssid)

        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = getString(R.string.history_empty)
                setTextColor(0x80FFFFFF.toInt())
                textSize = 13f
            })
        }
        val geoSet = GeoPoints.ssids(this)
        entries.forEach { e ->
            val connected = e.eventType == ConnectionEventLog.TYPE_CONNECTED
            val sb = StringBuilder()
            sb.append(if (connected) "▲ " else "▼ ")
            sb.append(formatDateTime(e.timestamp))
            if (ssid == null) sb.append("  ").append(if (geoSet.contains(e.ssid)) "📍 " else "").append(e.ssid)
            if (connected) {
                val parts = mutableListOf<String>()
                e.ip?.let { parts.add("IP $it") }
                e.frequency?.let { parts.add("канал ${NetworkAdapter.frequencyToChannel(it)}") }
                e.channelWidthMhz?.let { parts.add("$it МГц") }
                e.rssi?.let { parts.add("$it дБм") }
                e.speedMbps?.let { parts.add("$it Мбит/с") }
                if (parts.isNotEmpty()) sb.append("\n").append(parts.joinToString(", "))
                e.extIp?.let {
                    sb.append("\nвнешний IP ").append(it)
                    e.isp?.let { p -> sb.append(" · ").append(p) }
                    e.geo?.let { g -> sb.append(" · ").append(g) }
                }
                if (e.testDl != null) sb.append("\nскорость: ").append(speedText(e))
            }
            list.addView(TextView(this).apply {
                text = sb.toString()
                setTextColor(if (connected) 0xFF81C784.toInt() else 0xFFE57373.toInt())
                textSize = 13f
                setPadding(0, 6, 0, 6)
            })
            if (connected && e.devLat != null && e.devLon != null) {
                list.addView(TextView(this).apply {
                    text = getString(R.string.open_on_map_device) + (e.devNote?.let { " ($it)" } ?: "")
                    setTextColor(0xFF4FC3F7.toInt())
                    textSize = 13f
                    setPadding(0, 0, 0, 6)
                    setOnClickListener { openMap(e.devLat, e.devLon, e.ssid) }
                })
            }
            if (connected && e.lat != null && e.lon != null) {
                list.addView(TextView(this).apply {
                    text = getString(R.string.open_on_map_ip)
                    setTextColor(0xFF4FC3F7.toInt())
                    textSize = 13f
                    setPadding(0, 0, 0, 8)
                    setOnClickListener { openMap(e.lat, e.lon, e.ssid) }
                })
            }
        }

        view.findViewById<View>(R.id.geoContainer).visibility = View.GONE
        view.findViewById<View>(R.id.speedContainer).visibility = View.GONE
        view.findViewById<View>(R.id.recyclerNetworks).visibility = View.GONE
        view.findViewById<View>(R.id.networkDetailContainer).visibility = View.GONE
        view.findViewById<View>(R.id.settingsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.listsContainer).visibility = View.GONE
        view.findViewById<View>(R.id.scannerContainer).visibility = View.GONE
        hideScanPanels(view)
        view.findViewById<View>(R.id.btnHistoryScans).visibility = if (ssid == null) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.btnHistoryGeo).visibility = if (ssid == null) View.VISIBLE else View.GONE
        view.findViewById<View>(R.id.geoContainer).visibility = View.GONE
        container.visibility = View.VISIBLE
    }

    private fun hideHistory() {
        val view = overlayView ?: return
        view.findViewById<View>(R.id.historyContainer).visibility = View.GONE
        if (historyFromDetail) {
            view.findViewById<View>(R.id.networkDetailContainer).visibility = View.VISIBLE
        } else {
            view.findViewById<View>(R.id.recyclerNetworks).visibility = View.VISIBLE
        }
    }

    private fun copyAllDetailFields() {
        val view = overlayView ?: return
        val fieldsContainer = view.findViewById<LinearLayout>(R.id.detailFieldsContainer)
        val builder = StringBuilder()
        for (i in 0 until fieldsContainer.childCount) {
            val row = fieldsContainer.getChildAt(i)
            val label = row.findViewById<TextView>(R.id.tvLabel).text
            val value = row.findViewById<TextView>(R.id.tvValue).text
            builder.append(label).append(": ").append(value).append('\n')
        }
        copyToClipboard(builder.toString().trim())
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("wifi-overlay", text))
        setStatus(getString(R.string.copied))
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(scanReceiver)
        } catch (_: Exception) {
        }
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
    }
}
