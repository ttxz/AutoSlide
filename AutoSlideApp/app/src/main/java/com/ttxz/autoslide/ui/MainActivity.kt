package com.ttxz.autoslide.ui

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.slider.RangeSlider
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.AppCatalog
import com.ttxz.autoslide.core.AppEntry
import com.ttxz.autoslide.core.Backup
import com.ttxz.autoslide.core.FeatureFlags
import com.ttxz.autoslide.core.Macro
import com.ttxz.autoslide.core.MacroAction
import com.ttxz.autoslide.core.MacroStep
import com.ttxz.autoslide.core.OcrSelfTest
import com.ttxz.autoslide.core.PauseMode
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.UpdateManager
import com.ttxz.autoslide.core.dpInt
import com.ttxz.autoslide.service.A11yController
import com.ttxz.autoslide.service.AppExit
import com.ttxz.autoslide.service.SlideAccessibilityService
import com.ttxz.autoslide.service.StatusService
import kotlinx.coroutines.launch

/** 主界面：权限自检 + 滑动设置 + 关键词检测 + 自动点击 + 录制回放 + 统计 */
class MainActivity : AppCompatActivity() {

    private var suppress = false

    private lateinit var tvVersion: TextView
    private lateinit var tvA11yState: TextView
    private lateinit var btnA11y: TextView
    private lateinit var tvRunState: TextView
    private lateinit var tvRunSignal: TextView
    private lateinit var tvRunTip: TextView
    private lateinit var btnRunToggle: MaterialButton
    private lateinit var tvOverlayState: TextView
    private lateinit var switchStatus: SwitchMaterial
    private lateinit var tvBatteryState: TextView

    private lateinit var modeGroup: MaterialButtonToggleGroup
    private lateinit var tvModeDesc: TextView
    private lateinit var sliderSpeed: Slider
    private lateinit var tvSpeedValue: TextView
    private lateinit var tvSpeedCapHint: TextView
    private lateinit var boxPauseFixed: View
    private lateinit var boxPauseRandom: View
    private lateinit var boxAdKeywords: View
    private lateinit var editAdKeywords: EditText
    private lateinit var switchAdStrict: SwitchMaterial
    private lateinit var sliderPause: Slider
    private lateinit var tvPauseValue: TextView
    private lateinit var rangePause: RangeSlider
    private lateinit var tvRangeValue: TextView
    private lateinit var switchAutoplay: SwitchMaterial
    private lateinit var switchAppFilter: SwitchMaterial
    private lateinit var tvAppFilterSummary: TextView

    private lateinit var switchKeyword: SwitchMaterial
    private lateinit var editKeywords: EditText
    private lateinit var boxKeywordParams: View
    private lateinit var sliderInterval: Slider
    private lateinit var sliderCooldown: Slider
    private lateinit var sliderMaxTriggers: Slider
    private lateinit var switchIgnoreCase: SwitchMaterial

    private lateinit var switchAutotap: SwitchMaterial
    private lateinit var editSkipKeywords: EditText

    private lateinit var listMacros: LinearLayout
    private lateinit var tvMacroEmpty: TextView
    private lateinit var btnRecord: TextView
    private lateinit var btnPlay: TextView

    private lateinit var tvStatSwipes: TextView
    private lateinit var tvStatKeywords: TextView
    private lateinit var tvStatSkips: TextView
    private lateinit var tvStatDistance: TextView

    private val handler = Handler(Looper.getMainLooper())

    private var checkingUpdate = false

    // ---- 更新下载 / 安装界面状态 ----
    private var pendingUpdateInfo: UpdateManager.ReleaseInfo? = null
    private var pendingInstallId: Long = -1L
    private var updateProgressDialog: androidx.appcompat.app.AlertDialog? = null
    private var updateProgressBar: ProgressBar? = null
    private var updateProgressText: TextView? = null
    private var updatePollingId: Long = -1L
    private var installDialog: androidx.appcompat.app.AlertDialog? = null

    private val updateProgressPoller = object : Runnable {
        override fun run() = pollUpdateDownload()
    }

    /** 从「允许安装未知应用」系统设置页返回后自动继续下载或安装 */
    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (canInstallUnknownApps()) {
            resumeUnknownSourceAction()
        } else {
            toastShort(getString(R.string.check_update_unknown_source))
        }
    }

    private val downloadCompleteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id != Prefs.pendingUpdateId(this@MainActivity)) return
            when (UpdateManager.downloadStatus(this@MainActivity, id)) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    dismissUpdateProgress()
                    showInstallDialog(id)
                }
                DownloadManager.STATUS_FAILED -> {
                    dismissUpdateProgress()
                    handleUpdateDownloadFailed()
                }
            }
        }
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(Backup.export(this).toByteArray()) }
            toastShort(getString(R.string.macro_export_done))
        } catch (t: Throwable) {
            toastShort(getString(R.string.macro_export_failed))
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) toastShort(getString(R.string.notif_permission_denied))
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (text != null && Backup.import(this, text)) {
                refreshUi()
                refreshMacros()
                refreshStats()
                toastShort(getString(R.string.macro_import_success))
            } else {
                toastShort(getString(R.string.macro_import_failed))
            }
        } catch (t: Throwable) {
            toastShort(getString(R.string.macro_import_failed))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        setupRunControl()
        setupPermissions()
        setupSlideSettings()
        setupAppFilterCard()
        setupKeywordCard()
        setupOcrStatus()
        setupAutoTapCard()
        setupPanelButtons()
        setupMacroCard()
        setupStatsCard()
        setupMisc()

        if (!Prefs.termsAccepted(this)) {
            showTermsDialog()
        } else {
            if (Prefs.statusNotification(this)) {
                // 已同意协议：进入即申请通知权限
                ensureNotifPermission()
            }
            maybeAutoCheckUpdate()
        }

        ContextCompat.registerReceiver(
            this,
            downloadCompleteReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    override fun onDestroy() {
        dismissUpdateProgress()
        runCatching { unregisterReceiver(downloadCompleteReceiver) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        restoreAfterExit()
        refreshUi()
        refreshMacros()
        refreshStats()
        refreshPermissions()
        // 状态栏常驻开关是持久化的：回到前台时确保服务状态与配置一致
        if (Prefs.termsAccepted(this)) {
            if (Prefs.statusNotification(this)) StatusService.start(this) else StatusService.stop(this)
        }
        // 从「允许安装未知应用」设置页返回后自动继续下载 / 安装
        resumeUnknownSourceActionIfAllowed()
        if (pendingUpdateInfo == null && pendingInstallId < 0) {
            // 补一次下载状态检查：已完成则提示安装，下载中则恢复进度弹窗
            handlePendingDownload(quiet = true)
        }
    }

    override fun onPause() {
        super.onPause()
        // 输入框内容在离开界面时统一落盘
        Prefs.setKeywords(this, editKeywords.text.toString())
        Prefs.setSkipKeywords(this, editSkipKeywords.text.toString())
        Prefs.setAdMarkers(this, editAdKeywords.text.toString())
    }

    /**
     * 上一次是"彻底退出"的话，用户现在又打开了 App：
     *  - 清掉退出标记，让常驻通知/自启恢复正常；
     *  - 无障碍开关当时被关掉了，有 ADB 授权（WRITE_SECURE_SETTINGS）就自动恢复，
     *    没有就提示用户去设置里重新打开。
     */
    private fun restoreAfterExit() {
        if (!Prefs.exited(this)) return
        Prefs.setExited(this, false)
        if (SlideAccessibilityService.instance != null) return
        if (!Prefs.termsAccepted(this)) return
        if (A11yController.canWriteSecureSettings(this) && A11yController.trySelfEnable(this)) {
            toastShort(getString(R.string.exit_a11y_restored))
        } else if (A11yController.isEnabled(this)) {
            // 无障碍开关还开着，等系统连接即可，不用打扰用户
        } else {
            toastShort(getString(R.string.exit_a11y_need_manual))
        }
    }

    // ------------------------------------------------------------------ 初始化

    private fun bindViews() {
        tvVersion = findViewById(R.id.tv_version)
        tvRunState = findViewById(R.id.tv_run_state)
        tvRunSignal = findViewById(R.id.tv_run_signal)
        tvRunTip = findViewById(R.id.tv_run_tip)
        btnRunToggle = findViewById(R.id.btn_run_toggle)
        tvA11yState = findViewById(R.id.tv_a11y_state)
        btnA11y = findViewById(R.id.btn_a11y)
        tvOverlayState = findViewById(R.id.tv_overlay_state)
        switchStatus = findViewById(R.id.switch_status)
        tvBatteryState = findViewById(R.id.tv_battery_state)

        modeGroup = findViewById(R.id.mode_group)
        tvModeDesc = findViewById(R.id.tv_mode_desc)
        sliderSpeed = findViewById(R.id.slider_speed)
        tvSpeedValue = findViewById(R.id.tv_speed_value)
        tvSpeedCapHint = findViewById(R.id.tv_speed_cap_hint)
        boxPauseFixed = findViewById(R.id.box_pause_fixed)
        boxPauseRandom = findViewById(R.id.box_pause_random)
        boxAdKeywords = findViewById(R.id.box_ad_keywords)
        editAdKeywords = findViewById(R.id.edit_ad_keywords)
        switchAdStrict = findViewById(R.id.switch_ad_strict)
        sliderPause = findViewById(R.id.slider_pause)
        tvPauseValue = findViewById(R.id.tv_pause_value)
        rangePause = findViewById(R.id.range_pause)
        tvRangeValue = findViewById(R.id.tv_range_value)
        switchAutoplay = findViewById(R.id.switch_autoplay)
        switchAppFilter = findViewById(R.id.switch_app_filter)
        tvAppFilterSummary = findViewById(R.id.tv_app_filter_summary)

        switchKeyword = findViewById(R.id.switch_keyword)
        editKeywords = findViewById(R.id.edit_keywords)
        boxKeywordParams = findViewById(R.id.box_keyword_params)
        sliderInterval = findViewById(R.id.slider_interval)
        sliderCooldown = findViewById(R.id.slider_cooldown)
        sliderMaxTriggers = findViewById(R.id.slider_max_triggers)
        switchIgnoreCase = findViewById(R.id.switch_ignore_case)

        switchAutotap = findViewById(R.id.switch_autotap)
        editSkipKeywords = findViewById(R.id.edit_skip_keywords)

        listMacros = findViewById(R.id.list_macros)
        tvMacroEmpty = findViewById(R.id.tv_macro_empty)
        btnRecord = findViewById(R.id.btn_record)
        btnPlay = findViewById(R.id.btn_play)

        tvStatSwipes = findViewById(R.id.tv_stat_swipes)
        tvStatKeywords = findViewById(R.id.tv_stat_keywords)
        tvStatSkips = findViewById(R.id.tv_stat_skips)
        tvStatDistance = findViewById(R.id.tv_stat_distance)
    }

    // ------------------------------------------------------------------ 运行控制

    private fun setupRunControl() {
        btnRunToggle.setOnClickListener {
            val svc = SlideAccessibilityService.instance
            if (svc == null) {
                toastShort(getString(R.string.run_need_a11y))
                A11yController.openSettings(this)
                return@setOnClickListener
            }
            if (SlideAccessibilityService.runStatus.value.running) {
                svc.stopSlide(reason = "手动停止")
                toastShort(getString(R.string.run_stopped))
            } else {
                if (Prefs.automationPaused(this)) Prefs.setAutomationPaused(this, false)
                svc.startSlide()
                toastShort(getString(R.string.run_started))
            }
            refreshRunUi(SlideAccessibilityService.runStatus.value)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                SlideAccessibilityService.runStatus.collect { refreshRunUi(it) }
            }
        }
    }

    private fun refreshRunUi(status: SlideAccessibilityService.RunStatus) {
        val svcOn = SlideAccessibilityService.instance != null
        val paused = Prefs.automationPaused(this)
        val running = status.running && svcOn

        val stopText = status.text.takeIf { it.isNotBlank() && it != "已停止" }
        tvRunState.text = when {
            !svcOn -> getString(R.string.status_a11y_disabled)
            paused -> getString(R.string.automation_paused)
            running -> status.text
            stopText != null -> stopText
            else -> getString(R.string.run_state_stopped)
        }
        val color = when {
            !svcOn || !running -> 0xFFE53935.toInt()
            paused -> 0xFFF57C00.toInt()
            else -> 0xFF2E7D32.toInt()
        }
        tvRunState.setTextColor(color)
        tvRunSignal.text = if (status.lastSignal.isBlank()) {
            getString(R.string.run_never_signal)
        } else {
            getString(R.string.run_last_signal_format, status.lastSignal)
        }
        tvRunTip.text = if (Prefs.pauseMode(this) == PauseMode.AD_END) {
            getString(R.string.run_tip_ad_end)
        } else {
            getString(R.string.run_tip_normal)
        }
        btnRunToggle.text = getString(if (running) R.string.btn_run_stop else R.string.btn_run_start)
        btnRunToggle.backgroundTintList = ColorStateList.valueOf(
            if (running) 0xFFE53935.toInt() else 0xFF1565C0.toInt(),
        )
    }

    private fun setupPermissions() {
        btnA11y.setOnClickListener {
            if (SlideAccessibilityService.instance != null) {
                toastShort(getString(R.string.status_a11y_running))
            } else if (A11yController.isEnabled(this)) {
                A11yController.openSettings(this)
            } else {
                // 无障碍未开启：先看分品牌指南（含受限设置解法），弹窗内一键跳转系统设置
                PermissionHelp.show(this)
            }
        }
        findViewById<View>(R.id.btn_a11y_help).setOnClickListener {
            PermissionHelp.show(this)
        }
        findViewById<View>(R.id.btn_overlay).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                )
            } else {
                toastShort(getString(R.string.perm_granted))
            }
        }
        switchStatus.setOnCheckedChangeListener { _, checked ->
            // suppress 阶段是代码回填状态，不是用户操作：不能在这里弹权限框/起服务
            if (suppress) return@setOnCheckedChangeListener
            Prefs.setStatusNotification(this, checked)
            if (checked) {
                ensureNotifPermission()
                StatusService.start(this)
            } else {
                StatusService.stop(this)
            }
        }
        findViewById<View>(R.id.btn_battery).setOnClickListener {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            } catch (t: Throwable) {
                toastShort("无法打开电池优化设置：${t.message}")
            }
        }
    }

    /** Android 13+ 的常驻通知需要运行时权限：没授权时通知不显示（服务本身仍会运行） */
    private fun ensureNotifPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notifPermLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun setupSlideSettings() {
        modeGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || suppress) return@addOnButtonCheckedListener
            val mode = when (checkedId) {
                R.id.btn_mode_keyword -> PauseMode.KEYWORD
                R.id.btn_mode_none -> PauseMode.NONE
                R.id.btn_mode_fixed -> PauseMode.FIXED
                R.id.btn_mode_ad_end -> PauseMode.AD_END
                else -> PauseMode.RANDOM
            }
            Prefs.setPauseMode(this, mode)
            updateModeUi()
            refreshRunUi(SlideAccessibilityService.runStatus.value)
        }

        sliderSpeed.addOnChangeListener { _, value, fromUser ->
            val v = value.toInt()
            tvSpeedValue.text = speedLabel(v)
            if (fromUser) Prefs.setSpeed(this, v)
        }

        sliderPause.addOnChangeListener { _, value, fromUser ->
            val v = value.toInt()
            tvPauseValue.text = getString(R.string.seconds_value, v)
            if (fromUser) Prefs.setPauseTime(this, v)
        }

        rangePause.addOnChangeListener { slider, _, fromUser ->
            val values = slider.values
            if (values.size < 2) return@addOnChangeListener
            val min = values[0].toInt()
            val max = values[1].toInt()
            tvRangeValue.text = getString(R.string.seconds_range_value, min, max)
            if (fromUser) Prefs.setPauseRange(this, min, max)
        }

        switchAutoplay.setOnCheckedChangeListener { _, checked ->
            if (!suppress) Prefs.setAutoplay(this, checked)
        }

        switchAdStrict.setOnCheckedChangeListener { _, checked ->
            if (!suppress) Prefs.setAdStrict(this, checked)
        }
    }

    // ------------------------------------------------------------------ 应用范围

    private fun setupAppFilterCard() {
        switchAppFilter.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            Prefs.setAppFilterEnabled(this, checked)
            refreshAppFilterUi()
        }
        findViewById<View>(R.id.btn_pick_apps).setOnClickListener { showAppPickerDialog() }
        refreshAppFilterUi()
    }

    private fun refreshAppFilterUi() {
        val enabled = Prefs.appFilterEnabled(this)
        val pkgs = Prefs.appWhitelist(this)
        when {
            !enabled -> {
                tvAppFilterSummary.text = getString(R.string.app_filter_summary_off)
                tvAppFilterSummary.setTextColor(0xFF333333.toInt())
            }

            pkgs.isEmpty() -> {
                tvAppFilterSummary.text = getString(R.string.app_filter_summary_on_none)
                tvAppFilterSummary.setTextColor(0xFFE65100.toInt())
            }

            else -> {
                val labels = pkgs.sorted().map { AppCatalog.labelOf(this, it) }
                val preview = if (labels.size <= 6) {
                    labels.joinToString("、")
                } else {
                    labels.take(6).joinToString("、") + " 等 ${labels.size} 个"
                }
                tvAppFilterSummary.text = getString(R.string.app_filter_summary_on_format, pkgs.size, preview)
                tvAppFilterSummary.setTextColor(0xFF333333.toInt())
            }
        }
    }

    /** 弹出应用选择列表：支持搜索，勾选后保存为生效应用白名单 */
    private fun showAppPickerDialog() {
        val apps = AppCatalog.loadLauncherApps(this)
        val selected = Prefs.appWhitelist(this).toMutableSet()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(16f), dpInt(8f), dpInt(16f), dpInt(4f))
        }
        if (apps.isEmpty()) {
            container.addView(
                TextView(this).apply {
                    text = getString(R.string.app_pick_empty)
                    textSize = 14f
                    setPadding(0, dpInt(16f), 0, dpInt(16f))
                },
            )
            AlertDialog.Builder(this)
                .setTitle(R.string.app_pick_title)
                .setView(container)
                .setPositiveButton(R.string.confirm, null)
                .show()
            return
        }

        val editSearch = EditText(this).apply {
            hint = getString(R.string.app_pick_search_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 14f
            setSingleLine()
        }
        container.addView(editSearch)
        container.addView(
            TextView(this).apply {
                text = getString(R.string.app_pick_hint)
                textSize = 11f
                setTextColor(0xFF888888.toInt())
                setPadding(0, dpInt(4f), 0, dpInt(6f))
            },
        )

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(list) }
        val rows = ArrayList<Pair<View, AppEntry>>(apps.size)
        for (app in apps) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cb = CheckBox(this).apply {
                text = app.label
                textSize = 14f
                isChecked = app.pkg in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(app.pkg) else selected.remove(app.pkg)
                }
            }
            row.addView(cb, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val tvPkg = TextView(this).apply {
                text = app.pkg
                textSize = 10f
                setTextColor(0xFF999999.toInt())
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                gravity = Gravity.END
            }
            row.addView(tvPkg, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.75f))
            list.addView(row)
            rows.add(row to app)
        }
        val scrollHeight = (resources.displayMetrics.heightPixels * 0.52f).toInt()
            .coerceAtLeast(dpInt(220f))
        container.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, scrollHeight),
        )

        editSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim()?.lowercase().orEmpty()
                for ((row, app) in rows) {
                    row.visibility = if (q.isEmpty() ||
                        app.label.lowercase().contains(q) ||
                        app.pkg.lowercase().contains(q)
                    ) {
                        View.VISIBLE
                    } else {
                        View.GONE
                    }
                }
            }
        })

        AlertDialog.Builder(this)
            .setTitle(R.string.app_pick_title)
            .setView(container)
            .setPositiveButton(R.string.confirm) { _, _ ->
                Prefs.setAppWhitelist(this, selected)
                refreshAppFilterUi()
                toastShort(getString(R.string.app_pick_saved, selected.size))
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
            .show()
    }

    private fun setupKeywordCard() {
        switchKeyword.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            Prefs.setPauseMode(this, if (checked) PauseMode.KEYWORD else PauseMode.FIXED)
            updateModeUi()
        }
        findViewById<View>(R.id.tv_keyword_more).setOnClickListener {
            boxKeywordParams.visibility =
                if (boxKeywordParams.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        sliderInterval.addOnChangeListener { _, value, fromUser ->
            if (fromUser) Prefs.setKeywordIntervalSec(this, value.toInt())
            updateKeywordLabels()
        }
        sliderCooldown.addOnChangeListener { _, value, fromUser ->
            if (fromUser) Prefs.setKeywordCooldownSec(this, value.toInt())
            updateKeywordLabels()
        }
        sliderMaxTriggers.addOnChangeListener { _, value, fromUser ->
            if (fromUser) Prefs.setKeywordMaxTriggers(this, value.toInt())
            updateKeywordLabels()
        }
        switchIgnoreCase.setOnCheckedChangeListener { _, checked ->
            if (!suppress) Prefs.setKeywordIgnoreCase(this, checked)
            updateKeywordLabels()
        }
    }

    /**
     * OCR 模型状态 + 自检。
     *
     * 模型是编译进 APK 的（不是下载下来的），所以界面上本来"看不到"任何模型文件。
     * 这里直接把模型跑一次：画一张写着「跳过广告」的图，交给 ML Kit 识别，
     * 识别成功就把结果显示出来 —— 用户能肉眼确认模型可用。
     */
    private fun setupOcrStatus() {
        val btnTest = findViewById<TextView>(R.id.btn_ocr_test)
        btnTest.setOnClickListener { runOcrSelfTest(showResult = true) }

        OcrSelfTest.cached?.let { showOcrStatus(it) } ?: runOcrSelfTest(showResult = false)
    }

    private fun showOcrStatus(result: OcrSelfTest.Result) {
        val tvStatus = findViewById<TextView>(R.id.tv_ocr_status)
        tvStatus.text = if (result.ok) {
            getString(R.string.ocr_status_ok)
        } else {
            getString(R.string.ocr_status_fail, result.error ?: "unknown")
        }
    }

    private fun runOcrSelfTest(showResult: Boolean) {
        val tvStatus = findViewById<TextView>(R.id.tv_ocr_status)
        val btnTest = findViewById<TextView>(R.id.btn_ocr_test)
        tvStatus.text = getString(R.string.ocr_status_checking)
        btnTest.isEnabled = false
        lifecycleScope.launch {
            val result = OcrSelfTest.run(force = showResult)
            btnTest.isEnabled = true
            showOcrStatus(result)
            if (showResult) {
                val message = if (result.ok) {
                    getString(R.string.ocr_selftest_ok, result.text)
                } else {
                    getString(R.string.ocr_selftest_fail, result.error ?: "unknown")
                }
                OverlayDialogs.show(
                    this@MainActivity,
                    getString(R.string.ocr_selftest_title),
                    message = message,
                    positive = getString(R.string.got_it),
                    negative = null,
                )
            }
        }
    }

    private fun setupAutoTapCard() {
        switchAutotap.setOnCheckedChangeListener { _, checked ->
            if (!suppress) Prefs.setAutoTap(this, checked)
        }
    }

    private fun setupPanelButtons() {
        findViewById<View>(R.id.btn_show_panel).setOnClickListener {
            val svc = SlideAccessibilityService.instance
            if (svc == null) {
                toastShort(getString(R.string.tile_permission_toast))
                A11yController.openSettings(this)
                return@setOnClickListener
            }
            if (svc.showPanel()) {
                toastShort(getString(R.string.toast_floating_shown))
            } else {
                toastShort(getString(R.string.overlay_permission_required))
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                )
            }
        }
        findViewById<View>(R.id.btn_hide_panel).setOnClickListener {
            SlideAccessibilityService.instance?.hidePanel()
            toastShort(getString(R.string.toast_floating_closed))
        }
        findViewById<View>(R.id.btn_home).setOnClickListener {
            startActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun setupMacroCard() {
        if (!FeatureFlags.MACRO_UI) {
            // 录制回放/导入导出这块整体隐藏：入口不可见，也就不会误触
            findViewById<View>(R.id.card_macro).visibility = View.GONE
            return
        }
        btnRecord.setOnClickListener { startRecordFlow() }
        btnPlay.setOnClickListener { startPlayFlow() }
        findViewById<View>(R.id.btn_export).setOnClickListener {
            exportLauncher.launch("autoslide_backup.json")
        }
        findViewById<View>(R.id.btn_import).setOnClickListener {
            OverlayDialogs.show(
                this,
                getString(R.string.macro_import),
                message = getString(R.string.macro_import_confirm),
                onPositive = { importLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) },
            )
        }
    }

    private fun setupStatsCard() {
        findViewById<View>(R.id.btn_reset_stats).setOnClickListener {
            Prefs.resetStats(this)
            refreshStats()
        }
    }

    private fun setupMisc() {
        findViewById<View>(R.id.btn_tutorial).setOnClickListener {
            startActivity(Intent(this, TutorialActivity::class.java))
        }
        findViewById<View>(R.id.btn_check_update).setOnClickListener {
            checkForUpdate(manual = true)
        }
        findViewById<View>(R.id.btn_keepalive).setOnClickListener {
            OverlayDialogs.show(
                this,
                getString(R.string.keep_alive_hint_title),
                message = getString(R.string.keep_alive_hint_message),
                negative = null,
            )
        }
        findViewById<View>(R.id.btn_exit).setOnClickListener {
            OverlayDialogs.show(
                this,
                getString(R.string.exit_app_confirm_title),
                message = getString(R.string.exit_app_confirm_message),
                positive = getString(R.string.exit_app_confirm_ok),
                onPositive = { exitApp() },
            )
        }
    }

    /** 彻底退出：停滑动 → 移除悬浮球 → 关常驻通知 → 关无障碍 → 结束进程 */
    private fun exitApp() {
        toastShort(getString(R.string.exit_app_progress))
        AppExit.exit(this, reason = "settings")
        // 进程会在几百毫秒内结束；这里兜底把界面收起来，避免结束前还停在首页
        handler.postDelayed({ finishAffinity() }, 150)
    }

    // ------------------------------------------------------------------ 检查更新

    /** 启动时自动检查，24 小时内最多请求一次 GitHub API，避免触发未认证限流 */
    private fun maybeAutoCheckUpdate() {
        val now = System.currentTimeMillis()
        if (now - Prefs.lastUpdateCheckMs(this) < 24L * 60 * 60 * 1000) return
        Prefs.setLastUpdateCheckMs(this, now)
        checkForUpdate(manual = false)
    }

    private fun checkForUpdate(manual: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        val btn = findViewById<TextView>(R.id.btn_check_update)
        btn.isEnabled = false
        btn.text = getString(R.string.check_update_checking)
        lifecycleScope.launch {
            try {
                val info = UpdateManager.checkLatestRelease(this@MainActivity, versionCode(), versionName())
                if (info == null) {
                    if (manual) toastShort(getString(R.string.check_update_latest, versionName()))
                } else {
                    showUpdateDialog(info)
                }
            } catch (t: Throwable) {
                // 自动检查失败保持静默，不打扰使用；手动检查才提示原因
                if (manual) {
                    toastShort(getString(R.string.check_update_failed, t.message ?: "unknown"))
                }
            } finally {
                checkingUpdate = false
                btn.isEnabled = true
                btn.text = getString(R.string.check_update)
            }
        }
    }

    private fun showUpdateDialog(info: UpdateManager.ReleaseInfo) {
        val tvNotes = TextView(this).apply {
            text = buildString {
                val notes = info.notes.trim()
                if (notes.isNotEmpty()) {
                    append(notes.take(2000))
                    if (notes.length > 2000) append("\n…")
                    append("\n\n")
                }
                if (info.apkSize > 0) {
                    append(getString(R.string.check_update_size, UpdateManager.formatSize(info.apkSize)))
                    append("\n")
                }
                append(getString(R.string.check_update_source, info.source))
                info.speedText?.takeIf { it.isNotBlank() }?.let { speed ->
                    append(getString(R.string.check_update_source_speed, speed))
                }
            }.trim()
            textSize = 14f
            setPadding(dpInt(20f), dpInt(4f), dpInt(20f), dpInt(4f))
        }
        val scroll = ScrollView(this).apply {
            val maxHeight = (resources.displayMetrics.heightPixels * 0.5f).toInt()
                .coerceAtLeast(dpInt(180f))
            addView(
                tvNotes,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    maxHeight,
                ),
            )
        }
        OverlayDialogs.show(
            this,
            getString(R.string.check_update_found_title, info.versionName),
            view = scroll,
            positive = getString(R.string.check_update_download),
            negative = getString(R.string.check_update_later),
            onPositive = { startUpdateDownload(info) },
        )
    }

    private fun startUpdateDownload(info: UpdateManager.ReleaseInfo) {
        if (!canInstallUnknownApps()) {
            pendingUpdateInfo = info
            pendingInstallId = -1L
            showUnknownSourceDialog()
            return
        }
        beginUpdateDownload(info)
    }

    private fun showUnknownSourceDialog() {
        OverlayDialogs.show(
            this,
            getString(R.string.check_update_need_permission_title),
            message = getString(R.string.check_update_need_permission_message),
            positive = getString(R.string.check_update_go_settings),
            negative = getString(R.string.cancel),
            onPositive = { openUnknownAppsSettings() },
        )
    }

    /** 从系统设置页回到前台时：若已授权，自动继续之前被权限拦下的下载 / 安装 */
    private fun resumeUnknownSourceActionIfAllowed() {
        if (!canInstallUnknownApps()) return
        if (pendingUpdateInfo != null || pendingInstallId >= 0) {
            resumeUnknownSourceAction()
        }
    }

    private fun resumeUnknownSourceAction() {
        if (!canInstallUnknownApps()) return
        val info = pendingUpdateInfo
        if (info != null) {
            pendingUpdateInfo = null
            beginUpdateDownload(info)
            return
        }
        val id = pendingInstallId
        if (id >= 0) {
            pendingInstallId = -1L
            launchInstaller(id)
        }
    }

    private fun beginUpdateDownload(info: UpdateManager.ReleaseInfo) {
        val id = try {
            UpdateManager.enqueueDownload(this, info)
        } catch (t: Throwable) {
            android.util.Log.w("AutoSlideUpdate", "enqueue download failed", t)
            UpdateManager.clearPending(this)
            toastShort(getString(R.string.check_update_download_failed))
            return
        }
        toastShort(getString(R.string.check_update_downloading))
        showUpdateProgress(id)
    }

    /** 下载进度弹窗：不依赖通知栏，App 在前台时能明确看到进度 / 取消 / 完成后安装 */
    private fun showUpdateProgress(id: Long) {
        if (isFinishing || isDestroyed) return
        if (updateProgressDialog?.isShowing == true && updatePollingId == id) return
        dismissUpdateProgress()
        val pad = dpInt(20f)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dpInt(12f), pad, dpInt(4f))
        }
        val tv = TextView(this).apply {
            text = getString(R.string.check_update_downloading)
            textSize = 14f
        }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        container.addView(tv)
        container.addView(
            pb,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dpInt(10f) },
        )
        val dialog = OverlayDialogs.show(
            this,
            getString(R.string.check_update_downloading_title),
            view = container,
            positive = getString(R.string.check_update_download_background),
            negative = getString(R.string.check_update_cancel_download),
        )
        dialog.setCancelable(false)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
            UpdateManager.cancelDownload(this, id)
            dismissUpdateProgress()
            toastShort(getString(R.string.check_update_cancelled))
        }
        dialog.setOnDismissListener {
            if (updateProgressDialog === dialog) {
                handleProgressDialogDismissed()
            }
        }
        updateProgressDialog = dialog
        updateProgressBar = pb
        updateProgressText = tv
        updatePollingId = id
        pollUpdateDownload()
    }

    private fun handleProgressDialogDismissed() {
        handler.removeCallbacks(updateProgressPoller)
        updatePollingId = -1L
        updateProgressDialog = null
        updateProgressBar = null
        updateProgressText = null
    }

    private fun dismissUpdateProgress() {
        val d = updateProgressDialog
        handleProgressDialogDismissed()
        if (d != null) runCatching { d.dismiss() }
    }

    private fun pollUpdateDownload() {
        val id = updatePollingId
        if (id < 0) return
        val p = try {
            UpdateManager.queryDownload(this, id)
        } catch (_: Throwable) {
            null
        }
        if (p == null) {
            dismissUpdateProgress()
            UpdateManager.clearPending(this)
            toastShort(getString(R.string.check_update_download_failed))
            return
        }
        when (p.status) {
            DownloadManager.STATUS_SUCCESSFUL -> {
                dismissUpdateProgress()
                showInstallDialog(id)
            }

            DownloadManager.STATUS_FAILED -> {
                dismissUpdateProgress()
                handleUpdateDownloadFailed()
            }

            else -> {
                val done = p.downloaded.coerceAtLeast(0L)
                if (p.total > 0) {
                    val pct = ((done * 100L) / p.total).toInt().coerceIn(0, 100)
                    updateProgressBar?.isIndeterminate = false
                    updateProgressBar?.progress = pct
                    updateProgressText?.text = getString(
                        R.string.check_update_download_progress,
                        UpdateManager.formatSize(done),
                        UpdateManager.formatSize(p.total),
                        pct,
                    )
                } else {
                    updateProgressBar?.isIndeterminate = true
                    updateProgressText?.text = if (done > 0) {
                        getString(R.string.check_update_download_unknown_size, UpdateManager.formatSize(done))
                    } else {
                        getString(R.string.check_update_downloading)
                    }
                }
                handler.postDelayed(updateProgressPoller, 300L)
            }
        }
    }

    /** 主下载源失败：优先自动切到备用源重试；没有备用源或再次失败才提示下载失败 */
    private fun handleUpdateDownloadFailed(notify: Boolean = true) {
        val retry = try {
            UpdateManager.retryWithFallback(this)
        } catch (t: Throwable) {
            android.util.Log.w("AutoSlideUpdate", "retryWithFallback failed", t)
            null
        }
        if (retry != null) {
            toastShort(getString(R.string.check_update_switch_source, retry.source))
            showUpdateProgress(retry.id)
        } else {
            UpdateManager.clearPending(this)
            if (notify) toastShort(getString(R.string.check_update_download_failed))
        }
    }

    private fun handlePendingDownload(quiet: Boolean) {
        val id = Prefs.pendingUpdateId(this)
        if (id < 0) return
        val p = try {
            UpdateManager.queryDownload(this, id)
        } catch (_: Throwable) {
            null
        }
        if (p == null) {
            UpdateManager.clearPending(this)
            if (!quiet) toastShort(getString(R.string.check_update_download_failed))
            return
        }
        when (p.status) {
            DownloadManager.STATUS_SUCCESSFUL -> showInstallDialog(id)
            DownloadManager.STATUS_FAILED -> {
                handleUpdateDownloadFailed(notify = !quiet)
            }

            else -> showUpdateProgress(id)
        }
    }

    private fun showInstallDialog(id: Long) {
        if (isFinishing || isDestroyed) return
        if (installDialog?.isShowing == true) return
        val dialog = OverlayDialogs.show(
            this,
            getString(R.string.app_name),
            message = getString(R.string.check_update_install_ready),
            positive = getString(R.string.check_update_install),
            negative = getString(R.string.cancel),
            onPositive = { promptInstall(id) },
        )
        installDialog = dialog
        dialog.setOnDismissListener {
            if (installDialog === dialog) installDialog = null
        }
    }

    private fun promptInstall(id: Long) {
        if (!canInstallUnknownApps()) {
            pendingInstallId = id
            pendingUpdateInfo = null
            showUnknownSourceDialog()
            return
        }
        launchInstaller(id)
    }

    private fun launchInstaller(id: Long) {
        if (UpdateManager.installDownloaded(this, id)) {
            // 安装器已拉起，清掉待安装标记；用户取消安装也不会反复弹窗
            UpdateManager.clearPending(this)
        } else {
            toastShort(getString(R.string.check_update_open_downloads))
            runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
        }
    }

    private fun canInstallUnknownApps(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

    private fun openUnknownAppsSettings() {
        val pkgUri = Uri.parse("package:$packageName")
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri),
        )
        for (intent in intents) {
            try {
                unknownSourcesLauncher.launch(intent)
                return
            } catch (_: Throwable) {
            }
        }
        toastShort(getString(R.string.check_update_settings_unavailable))
    }

    private fun showTermsDialog() {
        val dialog = OverlayDialogs.show(
            this,
            getString(R.string.about_terms_title),
            message = getString(R.string.about_terms_message),
            positive = getString(R.string.about_terms_agree),
            negative = getString(R.string.about_terms_exit),
            onPositive = {
                Prefs.setTermsAccepted(this, true)
                // 协议同意后再申请通知权限，避免两个弹窗叠加
                if (Prefs.statusNotification(this)) ensureNotifPermission()
            },
        )
        dialog.setCancelable(false)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener {
            finishAffinity()
        }
    }

    // ------------------------------------------------------------------ 刷新

    private fun refreshPermissions() {
        val running = SlideAccessibilityService.instance != null
        val enabled = A11yController.isEnabled(this)
        tvA11yState.text = when {
            running -> getString(R.string.status_a11y_running)
            enabled -> getString(R.string.status_a11y_broken)
            else -> getString(R.string.perm_denied)
        }
        tvA11yState.setTextColor(getColor(if (running) R.color.state_ok else R.color.state_bad))
        btnA11y.text = getString(if (running) R.string.perm_granted else R.string.go_to_open)

        val overlay = Settings.canDrawOverlays(this)
        tvOverlayState.text = getString(if (overlay) R.string.perm_granted else R.string.perm_denied)
        tvOverlayState.setTextColor(getColor(if (overlay) R.color.state_ok else R.color.state_bad))

        val battery = isIgnoringBatteryOptimizations()
        tvBatteryState.text = getString(if (battery) R.string.perm_granted else R.string.perm_battery_desc)
        tvBatteryState.setTextColor(getColor(if (battery) R.color.state_ok else R.color.state_warn))

        suppress = true
        switchStatus.isChecked = Prefs.statusNotification(this)
        suppress = false

        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            tvBatteryState.append("（通知权限未开启）")
        }
    }

    private fun refreshUi() {
        suppress = true
        try {
            tvVersion.text = getString(R.string.mine_version_format, versionName())

            val mode = Prefs.pauseMode(this)
            modeGroup.check(
                when (mode) {
                    PauseMode.KEYWORD -> R.id.btn_mode_keyword
                    PauseMode.NONE -> R.id.btn_mode_none
                    PauseMode.FIXED -> R.id.btn_mode_fixed
                    PauseMode.RANDOM -> R.id.btn_mode_random
                    PauseMode.AD_END -> R.id.btn_mode_ad_end
                },
            )
            switchKeyword.isChecked = mode == PauseMode.KEYWORD

            val speed = Prefs.speed(this)
            sliderSpeed.value = speed.toFloat()
            tvSpeedValue.text = speedLabel(speed)

            val pause = Prefs.pauseTime(this)
            sliderPause.value = pause.toFloat()
            tvPauseValue.text = getString(R.string.seconds_value, pause)

            val min = Prefs.minPause(this)
            val max = Prefs.maxPause(this)
            rangePause.values = listOf(min.toFloat(), max.toFloat())
            tvRangeValue.text = getString(R.string.seconds_range_value, min, max)

            switchAutoplay.isChecked = Prefs.autoplayEnabled(this)
            switchAppFilter.isChecked = Prefs.appFilterEnabled(this)

            editKeywords.setText(Prefs.keywordsRaw(this))
            sliderInterval.value = Prefs.keywordIntervalMs(this).toInt() / 1000f
            sliderCooldown.value = Prefs.keywordCooldownMs(this).toInt() / 1000f
            sliderMaxTriggers.value = Prefs.keywordMaxTriggers(this).toFloat()
            switchIgnoreCase.isChecked = Prefs.keywordIgnoreCase(this)

            switchAutotap.isChecked = Prefs.autoTapEnabled(this)
            editSkipKeywords.setText(Prefs.skipKeywordsRaw(this))
            editAdKeywords.setText(Prefs.adMarkersRaw(this))
            switchAdStrict.isChecked = Prefs.adStrict(this)
        } finally {
            suppress = false
        }
        updateModeUi()
        updateKeywordLabels()
        refreshAppFilterUi()
        refreshRunUi(SlideAccessibilityService.runStatus.value)
    }

    private fun updateModeUi() {
        val mode = Prefs.pauseMode(this)
        suppress = true
        modeGroup.check(
            when (mode) {
                PauseMode.KEYWORD -> R.id.btn_mode_keyword
                PauseMode.NONE -> R.id.btn_mode_none
                PauseMode.FIXED -> R.id.btn_mode_fixed
                PauseMode.RANDOM -> R.id.btn_mode_random
                PauseMode.AD_END -> R.id.btn_mode_ad_end
            },
        )
        switchKeyword.isChecked = mode == PauseMode.KEYWORD
        suppress = false

        tvModeDesc.text = getString(
            when (mode) {
                PauseMode.KEYWORD -> R.string.mode_keyword_desc
                PauseMode.NONE -> R.string.mode_none_desc
                PauseMode.FIXED -> R.string.mode_fixed_desc
                PauseMode.RANDOM -> R.string.mode_random_desc
                PauseMode.AD_END -> R.string.mode_ad_end_desc
            },
        )
        boxPauseFixed.visibility = if (mode == PauseMode.FIXED) View.VISIBLE else View.GONE
        boxPauseRandom.visibility = if (mode == PauseMode.RANDOM) View.VISIBLE else View.GONE
        boxAdKeywords.visibility = if (mode == PauseMode.AD_END) View.VISIBLE else View.GONE
        // 换了模式，速度显示里的"上限提示"也要跟着变
        tvSpeedValue.text = speedLabel(Prefs.speed(this))
        val cappedMode = mode == PauseMode.AD_END || mode == PauseMode.KEYWORD
        tvSpeedCapHint.visibility = if (cappedMode) View.VISIBLE else View.GONE
        if (cappedMode) {
            tvSpeedCapHint.text = getString(
                com.ttxz.autoslide.R.string.speed_capped_hint,
                SlideAccessibilityService.SAFE_SPEED_CAP,
            )
        }
    }

    /**
     * 速度显示：只有「识别到才滑一次」的两种模式会把手势时长钳在
     * [SlideAccessibilityService.SAFE_MIN_GESTURE_MS]，速度超过有效上限时如实说明，
     * 避免用户以为滑块没生效。
     */
    private fun speedLabel(speed: Int): String {
        val mode = Prefs.pauseMode(this)
        val capped = (mode == PauseMode.AD_END || mode == PauseMode.KEYWORD) &&
            speed > SlideAccessibilityService.SAFE_SPEED_CAP
        return if (capped) {
            getString(
                com.ttxz.autoslide.R.string.speed_capped,
                speed,
                SlideAccessibilityService.SAFE_SPEED_CAP,
            )
        } else {
            speed.toString()
        }
    }

    private fun updateKeywordLabels() {
        findViewById<TextView>(R.id.tv_interval_label).text =
            getString(R.string.label_with_seconds, getString(R.string.keyword_interval), sliderInterval.value.toInt())
        findViewById<TextView>(R.id.tv_cooldown_label).text =
            getString(R.string.label_with_seconds, getString(R.string.keyword_cooldown), sliderCooldown.value.toInt())
        findViewById<TextView>(R.id.tv_max_triggers_label).text =
            getString(R.string.label_with_times, getString(R.string.keyword_max_triggers), sliderMaxTriggers.value.toInt())
    }

    private fun refreshStats() {
        tvStatSwipes.text = Prefs.statsSwipes(this).toString()
        tvStatKeywords.text = Prefs.statsKeywords(this).toString()
        tvStatSkips.text = Prefs.statsSkips(this).toString()
        val cm = Prefs.statsDistance(this)
        tvStatDistance.text = if (cm >= 100) {
            String.format("%.1f %s", cm / 100f, getString(R.string.distance_unit))
        } else {
            getString(R.string.distance_cm_format, cm)
        }
    }

    private fun refreshMacros() {
        if (!FeatureFlags.MACRO_UI) return
        val names = Prefs.macroNames(this)
        listMacros.removeAllViews()
        tvMacroEmpty.visibility = if (names.isEmpty()) View.VISIBLE else View.GONE
        for (name in names) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dpInt(6f), 0, dpInt(6f))
            }
            val steps = Prefs.loadMacro(this, name)?.steps?.size ?: 0
            row.addView(
                TextView(this).apply {
                    text = getString(R.string.macro_row_format, name, steps)
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            row.addView(smallButton(getString(R.string.macro_insert_step)) { insertStepDialog(name) })
            row.addView(smallButton(getString(R.string.macro_clear)) { confirmDelete(name) })
            listMacros.addView(row)
        }
    }

    private fun smallButton(text: String, onClick: () -> Unit): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(getColor(R.color.brand))
        setPadding(dpInt(8f), dpInt(6f), dpInt(8f), dpInt(6f))
        setOnClickListener { onClick() }
    }

    private fun confirmDelete(name: String) {
        OverlayDialogs.show(
            this,
            getString(R.string.macro_delete_title),
            message = getString(R.string.macro_delete_message, name),
            onPositive = {
                Prefs.deleteMacro(this, name)
                refreshMacros()
                toastShort(getString(R.string.macro_deleted))
            },
        )
    }

    // ------------------------------------------------------------------ 录制 / 回放

    private fun startRecordFlow() {
        val svc = SlideAccessibilityService.instance
        if (svc == null) {
            toastShort(getString(R.string.tile_permission_toast))
            A11yController.openSettings(this)
            return
        }
        if (svc.macros.isPlaying) {
            svc.macros.stopPlay()
            toastShort(getString(R.string.playback_finished))
            return
        }
        val input = EditText(this).apply { hint = getString(R.string.record_name_hint) }
        OverlayDialogs.show(
            this,
            getString(R.string.record_name_title),
            view = input,
            onPositive = {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    toastShort(getString(R.string.record_name_empty))
                    return@show
                }
                val name = Prefs.uniqueMacroName(this, raw)
                // 先退到后台，给用户时间切到要录制操作的应用，倒计时结束再开始录制
                moveTaskToBack(true)
                toastShort(getString(R.string.record_countdown, 5))
                handler.postDelayed({
                    svc.macros.beginRecord(name) { macro ->
                        toastShort(
                            getString(
                                if (macro != null) R.string.macro_saved else R.string.record_cancelled,
                            ),
                        )
                        svc.panel.refresh()
                    }
                }, 5000)
            },
        )
    }

    private fun startPlayFlow() {
        val svc = SlideAccessibilityService.instance
        if (svc == null) {
            toastShort(getString(R.string.tile_permission_toast))
            A11yController.openSettings(this)
            return
        }
        if (svc.macros.isPlaying) {
            svc.macros.stopPlay()
            refreshMacros()
            return
        }
        val names = Prefs.macroNames(this)
        if (names.isEmpty()) {
            toastShort(getString(R.string.macro_not_found))
            return
        }
        val labels = names.map { getString(R.string.macro_row_format, it, Prefs.loadMacro(this, it)?.steps?.size ?: 0) }
        OverlayDialogs.showList(this, getString(R.string.macro_list_title), labels) { index ->
            val loopsInput = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                hint = getString(R.string.macro_loop_hint)
                setText(Prefs.macroLastLoop(this@MainActivity).toString())
            }
            OverlayDialogs.show(
                this,
                getString(R.string.macro_loop_title),
                view = loopsInput,
                onPositive = {
                    val loops = loopsInput.text.toString().trim().toIntOrNull()
                    if (loops == null || loops !in 1..99) {
                        toastShort(getString(R.string.macro_loop_invalid))
                        return@show
                    }
                    moveTaskToBack(true)
                    svc.macros.play(names[index], loops) { message ->
                        toastShort(message ?: getString(R.string.playback_finished))
                    }
                },
            )
        }
    }

    // ------------------------------------------------------------------ 插入步骤

    private fun insertStepDialog(name: String) {
        val macro = Prefs.loadMacro(this, name) ?: return
        val options = ArrayList<String>()
        options.add(getString(R.string.macro_insert_at_top))
        macro.steps.forEachIndexed { index, step ->
            options.add(getString(R.string.macro_insert_after, index + 1, describeStep(step)))
        }
        OverlayDialogs.showList(this, getString(R.string.macro_insert_position), options) { which ->
            chooseStepType(name, which)
        }
    }

    private fun chooseStepType(name: String, position: Int) {
        val items = listOf(
            getString(R.string.wait_for_title),
            getString(R.string.tap_text_title),
            getString(R.string.step_back_title),
        )
        OverlayDialogs.showList(this, getString(R.string.macro_step_type), items) { which ->
            when (which) {
                0 -> waitForDialog(name, position)
                1 -> findAndTapDialog(name, position)
                else -> insertStep(
                    name,
                    position,
                    MacroStep(action = MacroAction.BACK, delayMs = 300L),
                )
            }
        }
    }

    private fun waitForDialog(name: String, position: Int) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpInt(16f), dpInt(4f), dpInt(16f), dpInt(4f))
        }
        val input = EditText(this).apply { hint = getString(R.string.wait_for_text_hint) }
        val disappear = SwitchMaterial(this).apply { text = getString(R.string.wait_for_disappear) }
        val continueOnTimeout = SwitchMaterial(this).apply {
            text = getString(R.string.wait_for_continue_on_timeout)
            isChecked = true
        }
        box.addView(input)
        box.addView(disappear)
        box.addView(continueOnTimeout)
        OverlayDialogs.show(this, getString(R.string.wait_for_title), view = box, onPositive = {
            val text = input.text.toString().trim()
            if (text.isEmpty()) {
                toastShort(getString(R.string.wait_for_empty))
                return@show
            }
            insertStep(
                name,
                position,
                MacroStep(
                    action = MacroAction.WAIT_FOR,
                    waitText = text,
                    waitDisappear = disappear.isChecked,
                    waitContinueOnTimeout = continueOnTimeout.isChecked,
                    waitTimeoutMs = 30_000L,
                ),
            )
        })
    }

    private fun findAndTapDialog(name: String, position: Int) {
        val input = EditText(this).apply { hint = getString(R.string.tap_text_hint) }
        OverlayDialogs.show(this, getString(R.string.tap_text_title), view = input, onPositive = {
            val text = input.text.toString().trim()
            if (text.isEmpty()) {
                toastShort(getString(R.string.tap_text_empty))
                return@show
            }
            insertStep(
                name,
                position,
                MacroStep(
                    action = MacroAction.FIND_AND_TAP,
                    targetText = text,
                    waitTimeoutMs = 15_000L,
                ),
            )
        })
    }

    private fun insertStep(name: String, position: Int, step: MacroStep) {
        val macro = Prefs.loadMacro(this, name) ?: return
        val list = ArrayList(macro.steps)
        list.add(position.coerceIn(0, list.size), step)
        Prefs.saveMacro(this, Macro(name, list))
        refreshMacros()
        toastShort(getString(R.string.macro_step_inserted))
    }

    private fun describeStep(step: MacroStep): String = when (step.action) {
        MacroAction.TAP -> getString(R.string.step_tap)
        MacroAction.LONG_PRESS -> getString(R.string.step_long_press)
        MacroAction.SWIPE -> getString(R.string.step_swipe)
        MacroAction.BACK -> getString(R.string.step_back)
        MacroAction.WAIT_FOR -> getString(R.string.step_wait_for, step.waitText)
        MacroAction.FIND_AND_TAP -> getString(R.string.step_find_and_tap, step.targetText)
    }

    // ------------------------------------------------------------------ 杂项

    private fun versionCode(): Int = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionCode
    } catch (t: Throwable) {
        0
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (t: Throwable) {
        "?"
    }

    private fun isIgnoringBatteryOptimizations(): Boolean = try {
        val pm = getSystemService(POWER_SERVICE) as android.os.PowerManager
        pm.isIgnoringBatteryOptimizations(packageName)
    } catch (t: Throwable) {
        false
    }

    @Suppress("unused")
    private fun apiLevel() = Build.VERSION.SDK_INT
}
