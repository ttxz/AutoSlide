package com.ttxz.autoslide.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.Gestures
import com.ttxz.autoslide.core.PauseMode
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.core.SwipeDirection
import com.ttxz.autoslide.core.bounds
import com.ttxz.autoslide.core.containsLoose
import com.ttxz.autoslide.core.density
import com.ttxz.autoslide.core.dp
import com.ttxz.autoslide.core.findClickableAncestor
import com.ttxz.autoslide.core.nodeDesc
import com.ttxz.autoslide.core.nodeText
import com.ttxz.autoslide.core.nowMs
import com.ttxz.autoslide.core.randomBetween
import com.ttxz.autoslide.core.screenHeightPx
import com.ttxz.autoslide.core.screenWidthPx
import com.ttxz.autoslide.core.textSimilarity
import com.ttxz.autoslide.macro.MacroController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无障碍服务：全部自动化能力的地基。
 *
 * 三套叠加的"广告自动上滑"：
 *  ① 自动点击"跳过"——节点树优先，OCR 兜底（主力，见 [SkipFinder] / [checkAndTapSkipOnce]）
 *  ② 定时 / 随机 / 不停顿滑动（见 [runSlideLoop]）
 *  ③ 关键词检测——截图 OCR，识别到关键词才滑一次（默认模式，见 [awaitKeyword]）
 */
class SlideAccessibilityService : AccessibilityService() {

    /** 运行状态：主界面 / 悬浮窗 / 通知栏共用，用户随时能看到"到底有没有在跑" */
    data class RunStatus(
        val running: Boolean = false,
        val adActive: Boolean = false,
        val text: String = "已停止",
        val lastSignal: String = "",
    )

    companion object {
        private const val TAG = "AutoSlideA11y"

        /** 全局运行状态（与实例解耦，界面可稳定观察） */
        val runStatus = MutableStateFlow(RunStatus())

        /** 更新状态并同步刷新常驻通知 */
        internal fun setRunStatus(s: RunStatus) {
            if (runStatus.value == s) return
            runStatus.value = s
            // 正在退出：不要再把常驻通知服务拉起来，否则刚停掉又被自己唤起
            if (shuttingDown) return
            instance?.let { svc ->
                runCatching { svc.panel.refresh() }
                if (Prefs.statusNotification(svc)) {
                    runCatching { StatusService.start(svc) }
                }
            }
        }

        /** 正在执行"彻底退出"流程（停滑动 → 关悬浮窗 → 关无障碍 → 杀进程） */
        @Volatile
        var shuttingDown = false
            private set

        @Volatile
        var instance: SlideAccessibilityService? = null
            private set

        /** 不停顿模式的两次滑动间隔 */
        const val NO_PAUSE_GAP_MS = 80L

        /** 两次"跳过"点击之间的冷却 */
        const val SKIP_TAP_COOLDOWN_MS = 1500L

        /** 两次 OCR 之间的最短间隔 */
        const val OCR_MIN_INTERVAL_MS = 2000L

        /** 事件去抖 */
        const val EVENT_DEBOUNCE_MS = 150L

        /** 自动连播动作的冷却 */
        const val AUTOPLAY_COOLDOWN_MS = 5000L

        /** 「广告结束才滑动」模式的轮询间隔 */
        const val AD_CHECK_INTERVAL_MS = 400L

        /** 广告标记至少持续这么久才认为是真广告（防止界面文字闪一下就误判） */
        const val AD_MIN_VISIBLE_MS = 3000L

        /** 广告标记消失后，需要稳定这么久才触发滑动 */
        const val AD_END_CONFIRM_MS = 900L

        /** 广告识别的 OCR 最小间隔（节点树查不到时才截图兜底） */
        const val AD_OCR_INTERVAL_MS = 1500L

        /**
         * 广告证据"安静"这么久之后，才认为下一次证据属于**新的一段广告**。
         * 这是"同一段广告只滑一次"的核心：滑完之后如果提示/标记又出现，
         * 只能算刚才那一段的残留，不会再滑第二下。
         */
        const val AD_EPISODE_QUIET_MS = 3000L

        /** 任意两次「广告后」滑动之间的硬性最小间隔：任何理由都不允许更密 */
        const val AD_MIN_SWIPE_INTERVAL_MS = 2500L

        /**
         * 手势派发后，在**手势时长之外**再等页面稳定这么久才开始下一轮探测。
         * 手势本身要 duration 毫秒才结束，提前探测会读到"广告页/提示还没走"的中间态。
         */
        const val AD_POST_SWIPE_SETTLE_MS = 1000L

        /**
         * 同一段广告最多尝试滑几次（含首次）。
         * 首次滑完会核对"提示还在 / 页面文字变没变"：确认没生效才允许补滑，
         * 最多补到 [AD_EPISODE_MAX_SWIPES] 次仍无效就放弃本段（不再一直滑）。
         * 只要验证为"已生效"，本段就结束，绝不会再滑第二下。
         */
        const val AD_EPISODE_MAX_SWIPES = 3

        /**
         * 连续多少次「系统取消手势 / 手势派发失败」才暂停并提示用户重新定位窗口。
         * 只使用系统返回的硬证据，不通过页面文字或无障碍事件去猜"滑动有没有生效"：
         * 视频 App 的画面、进度条、弹幕、动画每时每刻都在变，任何基于内容变化的推断
         * 都会在"误停"和"无限空滑"之间摇摆，代价（打断看剧）远大于收益。
         */
        const val HARD_SWIPE_FAIL_LIMIT = 5

        /**
         * 手势时长之外再留这么久给系统回调（`onCancelled`），然后才判定本次手势有没有被取消。
         */
        const val GESTURE_CALLBACK_GRACE_MS = 200L

        /**
         * 关键词模式滑完后，在手势时长之外再等页面稳定这么久才允许下一次截图。
         * 防止下一次 OCR 截到过渡中间态、关键词还在屏上 → 同一画面重复计数再滑一次。
         */
        const val KEYWORD_POST_SWIPE_SETTLE_MS = 600L

        /**
         * 小窗 / 分屏 / 画中画窗口至少占屏幕这么大才作为滑动目标。
         * 16:9 的 PiP 在全面屏手机上高度可能只有屏高 8%~10%，阈值过高会把它整个过滤掉，
         * 结果退回全屏坐标、怎么滑都落不到窗口里；0.08 既能排除 1px 浮层，也能容纳矮小窗。
         */
        private const val MIN_TARGET_FRACTION = 0.08f

        /**
         * 「识别到之后才滑一次」的两种模式（AD_END / KEYWORD）共用的手势**最短**时长。
         *
         * 速度曲线最大能把时长压到 100ms，位移却有半个屏幕，系统会按 fling 处理，
         * 一次越过两页——表现就是"滑过广告后，把下一个短剧也滑上去了"。
         * 钳到 800ms 后，等于把这两种模式的有效速度上限压到约 70：
         *   · 速度 ≤ 70  → 按用户设置走（默认 50 约 1360ms，完全不受影响）；
         *   · 速度 > 70  → 一律按 800ms 派发，不再更快。
         */
        const val SAFE_MIN_GESTURE_MS = 800L

        /** 由 [SAFE_MIN_GESTURE_MS] 反推出的有效速度上限（仅用于界面/日志说明） */
        const val SAFE_SPEED_CAP = 70

        /**
         * “强”广告词：出现在屏幕任何位置都判定为广告。
         * 真实视频广告几乎一定带「跳过 / 关闭广告 / 广告剩余」或倒计时。
         */
        private val AD_STRONG_WORDS = listOf("跳过", "关闭广告", "广告剩余", "跳过此广告")

        /**
         * “弱”广告词（如单纯的「广告 / 赞助 / 推广」）：只有出现在屏幕上方 [AD_WEAK_MAX_Y] 区域才算。
         * 刻意排除正文、卡片标题里出现的“广告”字样，避免没有广告时也误判、乱滑。
         */
        const val AD_WEAK_MAX_Y = 0.35f

        /** 倒计时只认右上角这块区域（避免把正文里的「30秒」当成广告倒计时） */
        const val AD_COUNTDOWN_MAX_Y = 0.30f
        const val AD_COUNTDOWN_MIN_X = 0.60f

        /**
         * 红果等短剧 App 的「互动广告结束、等待用户上滑继续」提示。
         * 出现这段文字时广告本身已经播完，只差用户上滑：
         * 稳定 [AD_HINT_CONFIRM_MS] 后直接滑一次即可，不需要再等标记消失。
         */
        private val AD_CONTINUE_HINTS = listOf(
            "上滑继续看短剧",
            "上滑继续观看",
            "上滑继续看剧",
            "上滑继续看视频",
        )

        /** 「上滑继续…」提示需要连续可见这么久才触发，避免闪屏/误识别 */
        const val AD_HINT_CONFIRM_MS = 1000L

        /** 滑动起点/终点距屏幕边缘的比例与抖动 */
        private const val EDGE_INSET_RATIO = 0.25f
        private const val JITTER_START_DP = 10f
        private const val JITTER_CONTROL_DP = 15f

        val PUSH_DIALOG_TEXTS = listOf("推送通知", "推送提醒")
        val PUSH_IGNORE_TEXTS = listOf("忽略", "取消")

        /** 短视频 / 短剧类应用的"自动连播 / 自动上滑"入口 */
        private val AUTOPLAY_LABELS = mapOf(
            "com.ss.android.ugc.aweme" to listOf("自动连播", "自动播放"),
            "com.ss.android.ugc.aweme.lite" to listOf("自动连播", "自动播放"), // 抖音极速版
            "com.smile.gifmaker" to listOf("自动上滑", "自动连播"),
            "com.kuaishou.nebula" to listOf("自动上滑", "自动连播"),
            "com.phoenix.read" to listOf("自动连播", "自动播放"), // 红果免费短剧
            "com.ss.android.ugc.ixigua" to listOf("自动连播", "自动播放下一集"), // 西瓜视频
        )

        /** 不在这些包名里做自动点击（避免点到自己 / 系统界面） */
        private val IGNORE_PACKAGES = setOf(
            "com.ttxz.autoslide",
            "com.android.systemui",
            "android",
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val autoTapChecking = AtomicBoolean(false)

    @Volatile
    private var slideJob: Job? = null

    /** 每次启动滑动都会 +1；旧协程发现代次不匹配就自行退出，避免"旧任务复活" */
    @Volatile
    private var runGeneration = 0

    @Volatile
    private var lastSkipTapAt = 0L

    @Volatile
    private var lastOcrAt = 0L

    @Volatile
    private var lastEventAt = 0L

    @Volatile
    private var lastAutoplayAt = 0L

    @Volatile
    private var lastAdOcrAt = 0L

    /** 应用白名单拦截日志限频，避免每 400ms 刷一条 */
    @Volatile
    private var lastFilterLogAt = 0L

    @Volatile
    private var screenOn = true

    private fun isInteractiveNow(): Boolean = try {
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        pm.isInteractive
    } catch (_: Throwable) {
        true
    }

    private var configJob: Job? = null
    private var eventJob: Job? = null

    lateinit var ocr: ScreenOcr
        private set

    lateinit var skips: SkipFinder
        private set

    lateinit var macros: MacroController
        private set

    lateinit var panel: FloatingPanel
        private set

    val isSliding: Boolean get() = slideJob?.isActive == true

    /** 最后触发关键词时的画面文字指纹，用于判断"还在同一屏" */
    private var lastKeywordScreen: String = ""
    private var sameScreenTriggers = 0

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    // 息屏只是暂停，不再永久停掉：亮屏解锁后自动继续
                    Log.i(TAG, "屏幕熄灭，暂停滑动（亮屏后自动恢复）")
                    if (runStatus.value.running) {
                        setRunStatus(
                            RunStatus(
                                running = true,
                                adActive = false,
                                text = "已暂停 · 屏幕已熄灭（亮屏自动恢复）",
                                lastSignal = runStatus.value.lastSignal,
                            ),
                        )
                    }
                }

                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    screenOn = true
                    if (runStatus.value.running && runStatus.value.text.contains("屏幕已熄灭")) {
                        val mode = Prefs.pauseMode(this@SlideAccessibilityService)
                        setRunStatus(
                            RunStatus(
                                running = true,
                                adActive = false,
                                text = if (mode == PauseMode.AD_END) "运行中 · 等待广告" else "运行中",
                                lastSignal = runStatus.value.lastSignal,
                            ),
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ 生命周期

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 服务重新连上：清掉上一次"退出中"的标记，否则常驻通知不会恢复
        shuttingDown = false
        instance = this
        ocr = ScreenOcr(this)
        skips = SkipFinder(this)
        macros = MacroController(this)
        panel = FloatingPanel(this)

        applyServiceInfo()
        screenOn = isInteractiveNow()
        registerScreenReceiver()

        // 配置热重载：任何一处改了设置，滑动循环立刻按新参数走
        configJob?.cancel()
        configJob = scope.launch {
            Prefs.revision.collect {
                Log.v(TAG, "配置已更新：speed=${Prefs.speed(this@SlideAccessibilityService)} mode=${Prefs.pauseMode(this@SlideAccessibilityService)}")
                if (panel.isShowing) panel.refresh()
            }
        }

        if (Prefs.statusNotification(this)) StatusService.start(this)
        if (Prefs.floatingDesired(this)) showPanel()

        // 系统杀掉/重绑定无障碍服务后自动恢复：只有用户主动停止或暂停才不恢复
        if (Prefs.runDesired(this) && !Prefs.automationPaused(this) && screenOn && !shuttingDown) {
            Log.i(TAG, "检测到上次处于运行中，自动恢复滑动")
            startSlide(announce = false)
        }

        Log.i(TAG, "无障碍服务已连接（gen=$runGeneration）")
    }

    override fun onDestroy() {
        Log.i(TAG, "无障碍服务已销毁")
        // 保留 runDesired：系统重连后自动恢复；用户主动停止已经在 stopSlide() 里清零
        stopSlide(reason = "无障碍服务被系统关闭（重连后自动恢复）", preserveDesired = true)
        macros.release()
        panel.hide()
        scope.cancel()
        unregisterScreenReceiver()
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        Log.w(TAG, "无障碍服务被系统中断")
    }

    private fun applyServiceInfo() {
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        info.notificationTimeout = 100
        info.flags = info.flags or
            AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
            AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
            AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        serviceInfo = info
    }

    private fun registerScreenReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenOffReceiver, filter)
        }
    }

    private fun unregisterScreenReceiver() {
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 事件

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        val pkg = e.packageName?.toString()
        val cls = e.className?.toString()

        if (Prefs.automationPaused(this)) return
        if (!screenOn) return

        // 切到抖音 / 快手时，尝试打开"自动连播 / 自动上滑"
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (pkg != null && AUTOPLAY_LABELS.containsKey(pkg) && Prefs.isAppAllowed(this, pkg)) {
                scope.launch { maybeEnableAutoplay(pkg, cls) }
            }
        }

        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return

        if (!Prefs.autoTapEnabled(this)) return
        if (pkg != null && IGNORE_PACKAGES.contains(pkg)) return
        if (macros.isPlaying) return

        // 去抖：内容变化事件非常密集，150ms 内的只处理最后一次
        lastEventAt = nowMs()
        eventJob?.cancel()
        eventJob = scope.launch {
            delay(EVENT_DEBOUNCE_MS)
            if (nowMs() - lastEventAt < EVENT_DEBOUNCE_MS) return@launch
            checkAndTapSkipOnce()
        }
    }

    // ------------------------------------------------------------------ 跳过广告

    /**
     * 一次完整的"找跳过并点击"：
     * 节点树 → 等 500ms 再试一次节点树 → OCR 兜底。
     * 用 CAS 保证同一时刻只有一次在跑。
     */
    suspend fun checkAndTapSkipOnce() {
        if (Prefs.automationPaused(this)) return
        if (!Prefs.autoTapEnabled(this)) return
        if (macros.isPlaying || macros.isRecording) return
        // 「广告结束才滑动」模式：不点跳过，安静等广告自然播完
        if (Prefs.pauseMode(this) == PauseMode.AD_END) return
        // 「仅在选中的应用内生效」：当前目标应用不在名单里时不点任何东西
        if (!isForegroundAllowed()) return
        if (!autoTapChecking.compareAndSet(false, true)) return
        try {
            // 节点树 / OCR 兜底都限定在当前目标窗口内：小窗播放时不点到身后桌面或另一个应用
            val target = currentSwipeBounds()
            dismissPushDialog()
            if (Prefs.autoTapEnabled(this) && tryTree(target)) return
            delay(500)
            if (tryTree(target)) return
            tryOcrFallback(target)
        } catch (c: CancellationException) {
            // 事件去抖/停止滑动时的正常取消，不当作异常
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "自动点击流程异常: ${t.message}")
        } finally {
            autoTapChecking.set(false)
        }
    }

    private fun tryTree(target: Rect): Boolean {
        val result = skips.scanAllWindows(requireVisible = true, within = target)
        val node = result.node ?: return false
        if (nowMs() - lastSkipTapAt < 600L) return false
        val ok = skips.click(node)
        Log.i(TAG, "节点树命中跳过按钮 kind=${result.matchKind} 点击=$ok 目标=$target")
        if (ok) {
            lastSkipTapAt = nowMs()
            Prefs.addStats(this, skips = 1)
            vibrateClick()
        }
        return ok
    }

    private suspend fun tryOcrFallback(target: Rect) {
        if (nowMs() - lastOcrAt < OCR_MIN_INTERVAL_MS) return
        lastOcrAt = nowMs()
        val snap = ocr.snapshot(maxAgeMs = 0L) ?: return
        val keywords = Prefs.skipKeywords(this)
        val sx = screenWidthPx.toFloat() / snap.width.coerceAtLeast(1f)
        val sy = screenHeightPx.toFloat() / snap.height.coerceAtLeast(1f)
        val self = if (::panel.isInitialized) panel.frameInScreen() else null
        val hits = snap.hitsOnScreen(keywords, sx, sy, within = target, exclude = self)
        if (hits.isEmpty()) return
        if (nowMs() - lastSkipTapAt < SKIP_TAP_COOLDOWN_MS) return
        val (x, y) = hits.first()
        Log.i(TAG, "OCR 兜底命中跳过关键词，点击 $x,$y（目标窗口=$target）")
        if (skips.tap(x, y)) {
            lastSkipTapAt = nowMs()
            Prefs.addStats(this, skips = 1)
            vibrateClick()
        }
    }

    /** 顺手关掉"推送通知"弹窗 */
    private suspend fun dismissPushDialog() {
        val root = rootInActiveWindow ?: return
        var label: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.removeFirst()
            visited++
            val t = n.nodeText() + n.nodeDesc()
            if (t.isNotEmpty() && PUSH_DIALOG_TEXTS.any { t.contains(it) }) {
                label = n
                break
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        val anchor = label ?: return
        // 找出同屏的"忽略 / 取消"按钮
        val rowRoot = anchor.parent ?: root
        val found = findTextNode(rowRoot, PUSH_IGNORE_TEXTS) ?: return
        val clickable = found.findClickableAncestor() ?: found
        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.i(TAG, "已关闭推送通知弹窗")
        }
    }

    private fun findTextNode(root: AccessibilityNodeInfo, texts: List<String>): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 500) {
            val n = queue.removeFirst()
            visited++
            val t = n.nodeText()
            if (t.isNotEmpty() && texts.any { t.contains(it) }) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private fun vibrateClick() {
        // 轻微反馈，让用户知道"跳过"被点了；用系统 haptic 常量，避免额外权限依赖
        try {
            val v = getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                v.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_TICK))
            }
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ 广告状态（仅广告结束后滑动模式）

    /** 形如「3s」「5S」「3秒」「3秒后」的倒计时（0s 不算，避免误判） */
    private val adCountdownRegex = Regex("""^[1-9]\d{0,2}\s*(?:s|S|秒|秒后)$""")

    private fun currentTopPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
            ?: windows?.firstOrNull { it.isActive }?.root?.packageName?.toString()
    } catch (t: Throwable) {
        null
    }

    private fun isStrongAdText(s: String): Boolean =
        AD_STRONG_WORDS.any { s.contains(it, true) }

    /** 命中「上滑继续看短剧」这类"广告已播完、等待继续"的提示时返回提示词 */
    private fun adContinueHint(s: String): String? {
        // 去掉空白再比，避免 OCR 在字间插空格导致漏判
        val compact = s.replace(" ", "").replace("\u3000", "").replace("\u00A0", "")
        AD_CONTINUE_HINTS.firstOrNull { compact.contains(it, true) }?.let { return it }
        // OCR 偶尔认错个别字（比如"短剧"认成"短刷"）：短语结构还在也算
        if (compact.length <= 16 && compact.contains("上滑") &&
            (compact.contains("继续") || compact.contains("接着")) &&
            (compact.contains("短剧") || compact.contains("看剧") ||
                compact.contains("观看") || compact.contains("看视频"))
        ) {
            return compact
        }
        return null
    }

    /**
     * 本应用自身界面里的说明文字（例如「只把『跳过 / 关闭广告』当作广告」）不能被当成广告，
     * 否则从首页点「开始」的一瞬间就会误判、随后误滑。
     */
    private val SELF_UI_MARKERS = listOf(
        "自动滑屏",
        "只把",
        "当作广告",
        "广告识别词",
        "严格识别",
        "命中即视为",
        "不会触发滑动",
        "广告剩余 /",
    )

    private fun isSelfUiText(s: String): Boolean =
        SELF_UI_MARKERS.any { s.contains(it, true) }

    /**
     * 判断一条屏幕文字能否作为广告证据。
     * @param xNorm 文字中心相对屏幕的横向位置（0=左）
     * @param yNorm 文字中心相对屏幕的纵向位置（0=上）
     */
    private fun adTextEvidence(
        text: String,
        xNorm: Float,
        yNorm: Float,
        markers: List<String>,
    ): Boolean {
        if (text.length > 14) return false
        // “跳过片头/片尾”是播放器按钮，不是广告
        if (text.contains("跳过片")) return false
        val strong = isStrongAdText(text)
        val matched = markers.firstOrNull { text.contains(it, true) }
        if (!strong && matched == null) return false
        // 严格模式：只认强信号（跳过 / 关闭广告 / 广告剩余），
        // 「广告 / 赞助 / 推广」这类正文里也可能出现的弱词一律不算，避免没广告时误滑。
        if (Prefs.adStrict(this) && !strong) return false
        if (strong) return true
        // 宽松模式：弱词只认屏幕上方角落，排除正文/底部里的“广告”字样。
        return yNorm <= AD_WEAK_MAX_Y && (xNorm <= 0.32f || xNorm >= 0.68f)
    }

    /** 探测命中的广告信号；若是「上滑继续…」提示，额外带上它的中心点（屏幕坐标） */
    private data class AdSignal(val signal: String, val hintPoint: Pair<Float, Float>? = null)

    private fun treeAdSignal(): AdSignal? {
        val markers = Prefs.adMarkers(this)
        // 只认目标窗口（小窗 / 分屏时就是那个小窗口）里的文字，坐标也按目标窗口归一化
        val tb = currentSwipeBounds()
        val tw = tb.width().coerceAtLeast(1).toFloat()
        val th = tb.height().coerceAtLeast(1).toFloat()
        for (item in skips.visibleTextItems(within = tb)) {
            val t = item.text
            if (t.contains("自动滑屏")) continue // 自身悬浮窗残留，绝不当作广告
            if (isSelfUiText(t)) continue
            val cx = (item.centerXPx - tb.left) / tw
            val cy = (item.centerYPx - tb.top) / th
            if (adContinueHint(t) != null) return AdSignal("继续:$t", item.centerXPx to item.centerYPx)
            if (adTextEvidence(t, cx, cy, markers)) return AdSignal("文字:$t")
            if (t.length <= 8 && adCountdownRegex.matches(t) &&
                cx > AD_COUNTDOWN_MIN_X && cy < AD_COUNTDOWN_MAX_Y
            ) {
                return AdSignal("倒计时:$t")
            }
        }
        return null
    }

    private suspend fun ocrAdSignal(): AdSignal? {
        val snap = ocr.snapshot(maxAgeMs = 0L) ?: return null
        val markers = Prefs.adMarkers(this)
        // 截图坐标系 → 屏幕坐标系（通常 1:1），再相对目标窗口归一化
        val sx = screenWidthPx.toFloat() / snap.width.coerceAtLeast(1f)
        val sy = screenHeightPx.toFloat() / snap.height.coerceAtLeast(1f)
        val tb = currentSwipeBounds()
        val tw = tb.width().coerceAtLeast(1).toFloat()
        val th = tb.height().coerceAtLeast(1).toFloat()
        // 排除自身悬浮窗覆盖的区域：面板标题含“广告”，不排除会永远判成广告中
        val self = if (::panel.isInitialized) panel.frameInScreen() else null
        for (line in snap.lines) {
            val t = line.text.trim()
            if (t.isEmpty()) continue
            if (t.contains("自动滑屏")) continue // 自身悬浮窗标题残留
            if (isSelfUiText(t)) continue
            val lcx = (line.left + line.right) / 2f * sx
            val lcy = (line.top + line.bottom) / 2f * sy
            if (self != null && lcx >= self.left && lcx <= self.right &&
                lcy >= self.top && lcy <= self.bottom
            ) {
                continue
            }
            // 只要落在目标窗口里的文字（小窗模式下别把身后桌面/其它窗口的 OCR 结果算进来）
            if (!tb.contains(lcx.toInt(), lcy.toInt())) continue
            val cx = (lcx - tb.left) / tw
            val cy = (lcy - tb.top) / th
            if (adContinueHint(t) != null) return AdSignal("OCR继续:$t", lcx to lcy)
            if (adTextEvidence(t, cx, cy, markers)) return AdSignal("OCR:$t")
            if (t.length <= 8 && adCountdownRegex.matches(t) &&
                cx > AD_COUNTDOWN_MIN_X && cy < AD_COUNTDOWN_MAX_Y
            ) {
                return AdSignal("OCR倒计时:$t")
            }
        }
        return null
    }

    private data class AdProbe(
        val ad: Boolean?,
        val fromTree: Boolean,
        val signal: String?,
        val hint: String? = null,
        /** 「上滑继续…」提示的中心点（屏幕坐标），滑动时从这里贴底起手 */
        val hintPoint: Pair<Float, Float>? = null,
        /** true = 当前顶层页面是自己的界面/系统界面，既不算广告也不算"广告结束" */
        val ignored: Boolean = false,
    )

    // ---------------------------------------------------------------- 广告事件（跨轮次）
    //
    // 「广告后」模式有两条触发路径：① 广告标记消失 ② 出现「上滑继续看短剧」提示。
    // 它们描述的是**同一段广告**的两个阶段，如果各自独立触发，就会出现
    // “广告页滑一次 → 落到刚续播的短剧页又滑一次”的双滑。
    // 下面这套状态把它们收拢成"一段广告 = 最多一次滑动"。

    /** 本段广告是否已经滑过（两条路径共用） */
    @Volatile
    private var adEpisodeSwiped = false

    /** 最近一次看到任何广告证据（标记 / 倒计时 / 上滑提示）的时间 */
    @Volatile
    private var adEvidenceAt = 0L

    /** 最近一次「广告后」滑动的时间 */
    @Volatile
    private var lastAdSwipeAt = 0L

    /** 本段广告已经滑了几次 */
    @Volatile
    private var adEpisodeSwipes = 0

    /** 0=还没比对 1=页面已切换 2=页面几乎没变（手势被吞） */
    @Volatile
    private var adEpisodePageChanged = 0

    /** 滑动前记下的这一屏文字指纹 */
    @Volatile
    private var preSwipeFingerprint = ""

    /** 本段广告已确认多次尝试都不生效，不再自动补滑（等提示消失/下一段广告再恢复） */
    @Volatile
    private var adEpisodeGaveUp = false

    /** 最近一次「上滑继续…」提示的中心点（屏幕坐标），用于从提示处贴底起手滑动 */
    @Volatile
    private var lastHintPoint: Pair<Float, Float>? = null

    /** 本轮 awaitAdEnd 是否由「上滑继续…」提示触发（决定滑动是否采用贴底起手策略） */
    @Volatile
    private var adSwipeFromHint = false

    // ---- 滑动硬失败兜底（只认系统证据：手势取消 / 派发失败） ----

    /** 上一次打日志的滑动目标区域，用于区域变化时打一条日志 */
    @Volatile
    private var lastLoggedTarget: Rect? = null

    /** 连续多少次「系统取消手势 / 派发失败」 */
    @Volatile
    private var consecutiveHardFailures = 0

    /** 每次成功派发的手势序号；取消回调只在序号仍属于当前手势时才记账 */
    private var gestureSeq = 0L

    @Volatile
    private var cancelledGestureSeq = -1L

    /**
     * 一次滑动派发的结果：durationMs=0 表示没有派发成功；seq 用于匹配系统取消回调。
     * blocked=true 表示「被应用白名单主动拦下」，不是系统手势失败，不计入硬失败计数。
     */
    private data class SlideOutcome(
        val durationMs: Long,
        val seq: Long = -1L,
        val blocked: Boolean = false,
    )

    private fun gestureCancelled(seq: Long): Boolean = seq > 0 && cancelledGestureSeq == seq

    private fun hintOf(signal: String?): String? = when {
        signal == null -> null
        signal.startsWith("OCR继续:") -> signal.removePrefix("OCR继续:")
        signal.startsWith("继续:") -> signal.removePrefix("继续:")
        else -> null
    }

    // ------------------------------------------------------------------ 广告事件状态机

    /**
     * 当前这一屏的文字指纹（只读节点树，零截图开销）。
     * 「广告后」模式用它来判断"滑了一下之后页面到底有没有换"：
     * 换了 → 这一滑生效；没换 → 手势被吞/回弹，才允许补滑。
     */
    private fun pageFingerprintItems(): List<String> {
        // 只取目标窗口内的文字：小窗模式下身后桌面的文字不能混进来，否则页面变了也看不出来
        val target = currentSwipeBounds()
        val out = ArrayList<String>(32)
        for (item in skips.visibleTextItems(limit = 200, within = target)) {
            val t = item.text.trim()
            if (t.isEmpty() || isSelfUiText(t)) continue
            out.add(t)
        }
        return out
    }

    private fun pageFingerprint(): String = pageFingerprintItems().joinToString("|")

    /** 本段广告证据安静够久了 → 认为已进入"下一段广告"的可能状态 */
    private fun expireAdEpisode(now: Long) {
        if (!adEpisodeSwiped) return
        if (now - lastAdSwipeAt < AD_MIN_SWIPE_INTERVAL_MS) return
        if (now - adEvidenceAt < AD_EPISODE_QUIET_MS) return
        adEpisodeSwiped = false
        adEpisodeSwipes = 0
        adEpisodePageChanged = 0
        adEpisodeGaveUp = false
        preSwipeFingerprint = ""
        lastHintPoint = null
        adSwipeFromHint = false
        Log.i(TAG, "广告证据已安静 ${now - adEvidenceAt}ms，允许识别下一段广告")
    }

    /**
     * 本段广告还能不能再滑一次。
     *
     * 这是"广告后滑两次"的直接防线：
     *  · 距上次滑动不足 [AD_MIN_SWIPE_INTERVAL_MS] → 一律不许（不管检测到什么）；
     *  · 上一次滑动还没校验完（pageChanged == 0）→ 不许；
     *  · 上一次滑动校验为已生效（pageChanged == 1）→ 不许（提示残留 / 标记闪回都不再算）；
     *  · 只有"还没滑过"，或"确认上一次没生效且还没到尝试上限"才允许（有限次补滑）。
     */
    private fun canSwipeThisEpisode(now: Long): Boolean {
        if (now - lastAdSwipeAt < AD_MIN_SWIPE_INTERVAL_MS) return false
        if (!adEpisodeSwiped) return true
        return adEpisodePageChanged == 2 && !adEpisodeGaveUp && adEpisodeSwipes < AD_EPISODE_MAX_SWIPES
    }

    /**
     * 每次「广告后」滑动之后（已等完手势 + 稳定时间），判定这一滑到底有没有生效：
     *  · 提示仍在 / 广告标记仍在，且页面文字几乎没变（或节点树读不到文字）→ 没生效，允许有限次补滑；
     *  · 页面文字已变化，或提示/标记已消失 → 生效，本段广告结束，绝不再滑第二下。
     */
    private fun verifyPendingAdSwipe(probe: AdProbe) {
        if (!adEpisodeSwiped || adEpisodePageChanged != 0) return
        val pre = preSwipeFingerprint
        val cur = pageFingerprint()
        val fpUsable = pre.isNotEmpty() && cur.isNotEmpty()
        val pageSame = fpUsable && textSimilarity(pre, cur) >= 0.95
        val hintStill = probe.hint != null
        val adStill = probe.ad == true
        val ineffective = when {
            hintStill -> !fpUsable || pageSame
            adStill -> !fpUsable || pageSame
            else -> false
        }
        if (!ineffective) {
            adEpisodePageChanged = 1
            Log.i(
                TAG,
                "滑前/滑后校验：已生效（提示${if (hintStill) "仍在" else "已消失"}，" +
                    "文字指纹${if (!fpUsable) "不可用" else if (pageSame) "未变" else "已变化"}）",
            )
        } else {
            adEpisodePageChanged = 2
            Log.i(
                TAG,
                "滑前/滑后校验：未生效（第 $adEpisodeSwipes/$AD_EPISODE_MAX_SWIPES 次尝试，" +
                    "文字指纹${if (!fpUsable) "不可用" else "几乎没变"}）",
            )
            if (adEpisodeSwipes >= AD_EPISODE_MAX_SWIPES) {
                adEpisodeGaveUp = true
                Log.i(TAG, "连续 $adEpisodeSwipes 次滑动都没生效，本段广告不再自动补滑")
            }
        }
    }

    /** 记一次「广告后」滑动：指纹、时间、次数一起落账 */
    private fun beginAdEpisodeSwipe() {
        val now = nowMs()
        preSwipeFingerprint = pageFingerprint()
        adEpisodePageChanged = 0
        adEpisodeSwiped = true
        adEpisodeSwipes++
        adEvidenceAt = now
        lastAdSwipeAt = now
        Log.i(TAG, "广告后滑动：本段第 ${adEpisodeSwipes} 次（上限 $AD_EPISODE_MAX_SWIPES）")
    }

    /**
     * 手势根本没派发出去（无障碍通道被占用 / gen 已变）时回滚，
     * 否则本段会被误记为"已滑过"，只能干等证据安静 3s 才能重试。
     */
    private fun rollbackAdEpisodeSwipe() {
        adEpisodeSwiped = false
        adEpisodeSwipes = (adEpisodeSwipes - 1).coerceAtLeast(0)
        adEpisodePageChanged = 0
        preSwipeFingerprint = ""
        lastAdSwipeAt = 0L
        adSwipeFromHint = false
        Log.w(TAG, "广告后滑动未生效，已回滚本段状态（不算滑过）")
    }

    /**
     * 探测当前是否广告：
     * ad=true 广告中；ad=false 明确不是广告；ad=null 本轮无法判断（节点树没结果且 OCR 被限流）。
     * [treeAuthoritative] 表示上一次命中的是节点树，此时"节点树看不到"就可以直接判定广告结束；
     * 若上一次命中来自 OCR，则必须等下一次 OCR 结果才能下结论，避免限流窗口里误判。
     */
    private suspend fun adProbe(treeAuthoritative: Boolean, forceOcr: Boolean = false): AdProbe {
        val pkg = currentTopPackage()
        if (pkg != null && IGNORE_PACKAGES.contains(pkg)) {
            return AdProbe(false, false, null, ignored = true)
        }
        treeAdSignal()?.let {
            return AdProbe(true, true, it.signal, hintOf(it.signal), it.hintPoint)
        }
        if (treeAuthoritative) return AdProbe(false, true, null)
        val now = nowMs()
        if (!forceOcr && now - lastAdOcrAt < AD_OCR_INTERVAL_MS) return AdProbe(null, false, null)
        lastAdOcrAt = now
        val hit = ocrAdSignal()
        return if (hit != null) {
            AdProbe(true, false, hit.signal, hintOf(hit.signal), hit.hintPoint)
        } else {
            AdProbe(false, false, null)
        }
    }

    /**
     * 等到广告播放结束：
     * 检测到广告标记 → 一直等待（不滑动）→ 标记消失并稳定 [AD_END_CONFIRM_MS] → 返回 true。
     * 没有广告时永远等待，不做任何滑动。
     */
    private suspend fun awaitAdEnd(gen: Int): Boolean {
        var firstSeenAt = 0L
        var lastSeenAt = 0L
        var lastSignal = ""
        var fromTree = false
        var hintSince = 0L
        setRunStatus(RunStatus(running = true, adActive = false, text = "运行中 · 等待广告"))
        while (scope.isActive && runGeneration == gen) {
            if (Prefs.automationPaused(this) || !screenOn) {
                firstSeenAt = 0L
                hintSince = 0L
                setRunStatus(RunStatus(running = true, adActive = false, text = "已暂停"))
                delay(500)
                continue
            }
            // 「仅在选中的应用内生效」：切到其它应用期间不探测、不滑动。
            // 清掉本屏的临时计时，回到已选应用后重新开始识别，避免把离开前看到的广告当成刚出现。
            if (!isForegroundAllowed()) {
                firstSeenAt = 0L
                hintSince = 0L
                // 不在生效应用内只暂停操作，不改变通知栏状态（避免系统界面/切换应用时刷屏）
                delay(AD_CHECK_INTERVAL_MS)
                continue
            }
            // 先探测当前状态：上一滑的校验要依赖"提示是否还在"
            // （校验时会绕过 OCR 限流做一次新鲜探测，保证判断准）
            val verifying = adEpisodeSwiped && adEpisodePageChanged == 0
            val probe = adProbe(treeAuthoritative = if (verifying) false else fromTree, forceOcr = verifying)
            val now = nowMs()
            if (probe.ignored) {
                // 当前顶层是自己的界面 / 系统界面：既不算广告，也不该"广告结束"
                firstSeenAt = 0L
                hintSince = 0L
                delay(AD_CHECK_INTERVAL_MS)
                continue
            }
            // 先校验上一滑是否生效，再 expire（低速档手势长，先 expire 会把状态提前清掉）
            verifyPendingAdSwipe(probe)
            val hint = probe.hint
            if (probe.ad == true || hint != null) adEvidenceAt = now
            // 本段广告证据安静够久 → 才允许把它当成"下一段广告"
            expireAdEpisode(now)
            if (hint != null) {
                // 记下提示所在位置：触发滑动时从这里贴底起手（互动广告内容区会吃掉触摸）
                probe.hintPoint?.let { lastHintPoint = it }
                if (adEpisodeGaveUp) {
                    // 多次滑动都没生效：不再自动补滑，避免"一直滑不过去还在一直滑"
                    hintSince = 0L
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = true,
                            text = "广告已播完 · 多次滑动未生效，已停止自动上滑（请手动上滑）",
                            lastSignal = hint,
                        ),
                    )
                    delay(300)
                    continue
                }
                // 红果式「上滑继续看短剧」：广告已播完，只差上滑；稳定 1s 就滑一次。
                // 若本段广告已确认滑过（页面已切换），这里绝对不能再来第二下；
                // 只有上一次滑动被判定"没生效"且还没到尝试上限，才允许补滑。
                if (!canSwipeThisEpisode(now)) {
                    hintSince = now
                    val failedBefore = adEpisodeSwiped && adEpisodePageChanged == 2
                    val stuck = now - lastAdSwipeAt >= 3000L
                    val statusText = when {
                        failedBefore -> "广告已播完 · 这一次没滑动，准备重试（第 ${adEpisodeSwipes + 1}/$AD_EPISODE_MAX_SWIPES 次）"
                        stuck -> "广告已播完 · 已滑过（若未翻页请手动上滑一次）"
                        else -> "广告已播完 · 本轮已滑过，等待页面切换"
                    }
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = true,
                            text = statusText,
                            lastSignal = hint,
                        ),
                    )
                    delay(200)
                    continue
                }
                if (hintSince == 0L) {
                    hintSince = now
                    if (adEpisodeSwiped) {
                        Log.i(TAG, "提示仍在，准备第 ${adEpisodeSwipes + 1} 次补滑：「$hint」（${probe.signal}）")
                    } else {
                        Log.i(TAG, "检测到广告播完提示「$hint」（${probe.signal}），等待稳定后滑动")
                    }
                }
                setRunStatus(
                    RunStatus(
                        running = true,
                        adActive = true,
                        text = if (adEpisodeSwiped) "广告已播完 · 准备重试滑动" else "广告已播完 · 即将滑动",
                        lastSignal = hint,
                    ),
                )
                if (now - hintSince >= AD_HINT_CONFIRM_MS) {
                    Log.i(TAG, "广告播完提示稳定 ${now - hintSince}ms，触发滑动（第 ${adEpisodeSwipes + 1} 次）")
                    adSwipeFromHint = true
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = false,
                            text = if (adEpisodeSwiped) "广告已播完 · 重新滑动" else "广告已结束 · 已滑动",
                            lastSignal = hint,
                        ),
                    )
                    delay(250)
                    return true
                }
                delay(200)
                continue
            }
            when (probe.ad) {
                true -> {
                    hintSince = 0L
                    val signal = probe.signal ?: ""
                    if (firstSeenAt == 0L) {
                        firstSeenAt = now
                        lastSignal = signal
                        Log.i(TAG, "检测到广告（$signal），暂停滑动")
                        setRunStatus(
                            RunStatus(
                                running = true,
                                adActive = true,
                                text = "检测到广告 · 等待播完",
                                lastSignal = signal,
                            ),
                        )
                    }
                    fromTree = probe.fromTree
                    lastSeenAt = now
                    delay(AD_CHECK_INTERVAL_MS)
                }

                false -> {
                    hintSince = 0L
                    if (firstSeenAt == 0L) {
                        delay(AD_CHECK_INTERVAL_MS)
                        continue
                    }
                    // 刚看到过广告，等它稳定消失，避免标记闪一下就误滑
                    if (now - lastSeenAt < AD_END_CONFIRM_MS) {
                        delay(200)
                        continue
                    }
                    if (lastSeenAt - firstSeenAt < AD_MIN_VISIBLE_MS) {
                        Log.d(TAG, "广告标记仅出现 ${lastSeenAt - firstSeenAt}ms，按误判忽略")
                        firstSeenAt = 0L
                        setRunStatus(RunStatus(running = true, adActive = false, text = "运行中 · 等待广告"))
                        delay(AD_CHECK_INTERVAL_MS)
                        continue
                    }
                    // 这一段广告已经滑过了：本次"标记消失"只是滑动之后的页面变化，
                    // 再滑一次就会把刚续播的短剧也滑走（本轮主诉）。
                    if (!canSwipeThisEpisode(now)) {
                        Log.i(TAG, "广告标记消失，但本段广告已滑过（${adEpisodeSwipes} 次），忽略本次触发")
                        firstSeenAt = 0L
                        setRunStatus(
                            RunStatus(
                                running = true,
                                adActive = false,
                                text = if (adEpisodeGaveUp) "多次滑动未生效，已跳过本段广告" else "运行中 · 等待下一段广告",
                            ),
                        )
                        delay(AD_CHECK_INTERVAL_MS)
                        continue
                    }
                    Log.i(TAG, "广告结束（$lastSignal 已消失），触发滑动（第 ${adEpisodeSwipes + 1} 次）")
                    adSwipeFromHint = false
                    setRunStatus(
                        RunStatus(
                            running = true,
                            adActive = false,
                            text = "广告已结束 · 已滑动",
                            lastSignal = lastSignal,
                        ),
                    )
                    delay(250)
                    return true
                }

                null -> {
                    // 节点树没结果、OCR 又被限流：保持现状继续等
                    delay(200)
                }
            }
        }
        return false
    }

    // ------------------------------------------------------------------ 滑动

    /** 开始按当前配置持续滑动 */
    fun startSlide(
        direction: SwipeDirection? = null,
        announce: Boolean = true,
        fromNotification: Boolean = false,
    ) {
        val dir = direction ?: Prefs.direction(this)
        val mode = Prefs.pauseMode(this)
        Prefs.setRunDesired(this, true)
        if (announce && mode == PauseMode.AD_END) {
            // 明确提示：该模式没有广告时不会滑动，避免误以为没生效
            runCatching {
                android.widget.Toast.makeText(
                    this,
                    getString(com.ttxz.autoslide.R.string.mode_ad_end_start_toast),
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        val gen = ++runGeneration
        // 新一轮开始：清掉上一轮"本段广告已滑过"的抑制状态
        adEpisodeSwiped = false
        adEpisodeSwipes = 0
        adEpisodePageChanged = 0
        adEpisodeGaveUp = false
        preSwipeFingerprint = ""
        lastHintPoint = null
        adSwipeFromHint = false
        lastAdSwipeAt = 0L
        adEvidenceAt = 0L
        // 硬失败计数归零：新一轮开始重新统计
        consecutiveHardFailures = 0
        cancelledGestureSeq = -1L
        slideJob?.cancel()
        slideJob = scope.launch {
            Log.i(TAG, "开始滑动 gen=$gen dir=${dir.id} mode=$mode")
            if (fromNotification && !awaitNotificationClose()) {
                stopSlide(reason = getString(R.string.status_no_target), toast = true)
                return@launch
            }
            runSlideLoop(gen, dir)
        }
        setRunStatus(
            RunStatus(
                running = true,
                adActive = false,
                text = if (mode == PauseMode.AD_END) "运行中 · 等待广告" else "运行中",
            ),
        )
        if (::panel.isInitialized) panel.refresh()
    }

    /**
     * 停止滑动。
     * @param reason 停止原因，会显示在通知栏 / 主界面 / 悬浮面板，并打日志；
     *               为空时保持旧文案「已停止」。
     * @param preserveDesired 是否保留「上次处于运行中」标记（仅服务销毁重连场景为 true）。
     * @param toast 是否同时 Toast 提示停止原因。
     */
    fun stopSlide(
        reason: String = "",
        preserveDesired: Boolean = false,
        toast: Boolean = false,
    ) {
        runGeneration++
        slideJob?.cancel()
        slideJob = null
        if (!preserveDesired) Prefs.setRunDesired(this, false)
        val text = if (reason.isBlank()) "已停止" else "已停止 · $reason"
        Log.i(TAG, "停止滑动：$text（preserveDesired=$preserveDesired）")
        setRunStatus(RunStatus(running = false, adActive = false, text = text))
        if (toast && reason.isNotBlank()) {
            runCatching {
                android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        if (::panel.isInitialized) panel.refresh()
    }

    /**
     * 彻底退出：把服务自己从系统无障碍名单里摘掉，进程才可能真正结束。
     *
     * 只调 [stopSlide] 是不够的——无障碍服务是系统绑定的组件，只要开关还开着，
     * 进程就会被系统一直持有（最近任务里划掉也会立刻被拉回来）。
     * [disableSelf] 是系统提供的"自己关掉自己"的官方方式，不需要任何额外权限。
     *
     * 代价：无障碍开关会变成关闭状态，下次使用需要重新开启
     * （若用 ADB 授过 WRITE_SECURE_SETTINGS，[A11yController.trySelfEnable] 可自动恢复）。
     */
    fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        Log.i(TAG, "收到退出指令：停滑动 / 关悬浮窗 / 关闭无障碍服务")
        runCatching { stopSlide(reason = "退出应用") }
        runCatching { if (::macros.isInitialized) { macros.stopPlay(); macros.release() } }
        runCatching { if (::panel.isInitialized) panel.hide() }
        runCatching { disableSelf() }
            .onFailure { Log.w(TAG, "disableSelf 失败: ${it.message}") }
    }

    // 通知按钮不会自动收栏。首个手势必须等前台应用重新可见，等待也随 slideJob 取消。
    private suspend fun awaitNotificationClose(): Boolean {
        val dismissed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        if (!dismissed) {
            android.widget.Toast.makeText(this, R.string.status_close_shade, android.widget.Toast.LENGTH_SHORT).show()
        }
        val keyguard = getSystemService(KeyguardManager::class.java)
        delay(450)
        repeat(24) {
            val pkg = currentTopPackage()
            if (screenOn && !keyguard.isKeyguardLocked && !pkg.isNullOrBlank() &&
                pkg != "com.android.systemui" && pkg != "android"
            ) return true
            delay(200)
        }
        return false
    }

    private suspend fun runSlideLoop(gen: Int, initialDirection: SwipeDirection) {
        var direction = initialDirection
        while (scope.isActive && runGeneration == gen) {
            if (Prefs.automationPaused(this)) {
                consecutiveHardFailures = 0
                delay(500)
                continue
            }
            if (!screenOn) {
                consecutiveHardFailures = 0
                delay(500)
                continue
            }
            // 「仅在选中的应用内生效」：当前目标应用（含小窗播放的应用）不在名单里就什么都不做
            if (!isForegroundAllowed()) {
                consecutiveHardFailures = 0
                delay(AD_CHECK_INTERVAL_MS)
                continue
            }

            val mode = Prefs.pauseMode(this)
            when (mode) {
                PauseMode.KEYWORD -> {
                    // 关键词模式：先识别，命中才滑
                    val direction2 = Prefs.keywordDirection(this)
                    val hit = awaitKeyword(gen)
                    if (!hit) break
                    direction = direction2
                    val out = dispatchSlide(direction, gen, SAFE_MIN_GESTURE_MS)
                    if (out.blocked) {
                        delay(600)
                        continue
                    }
                    if (out.durationMs == 0L) {
                        if (noteHardSwipeFailure("关键词模式派发失败")) {
                            pauseOnHardSwipeFailure("关键词模式")
                            break
                        }
                        delay(600)
                        continue
                    }
                    // 冷却必须覆盖"手势走完 + 页面稳定"：否则下一次截图落在过渡中间态，
                    // 关键词还在屏上，同一画面计数 +1 → 再滑一次（关键词模式的"滑两个"）
                    val settle = out.durationMs + KEYWORD_POST_SWIPE_SETTLE_MS
                    delay(settle)
                    // 必须在取消判定之后再清零：否则每轮派发成功就把上一轮的取消计数抹掉，
                    // 连续取消永远停在 1，达不到上限，仍会一直空滑。
                    if (gestureCancelled(out.seq)) {
                        if (noteHardSwipeFailure("关键词模式系统取消手势")) {
                            pauseOnHardSwipeFailure("关键词模式")
                            break
                        }
                    } else {
                        clearHardSwipeFailures()
                    }
                    val rest = Prefs.keywordCooldownMs(this) - settle
                    if (rest > 0) delay(rest)
                }

                PauseMode.NONE,
                PauseMode.FIXED,
                PauseMode.RANDOM -> {
                    direction = Prefs.direction(this)
                    val pauseMs = when (mode) {
                        PauseMode.FIXED -> Prefs.pauseTime(this) * 1000L
                        PauseMode.RANDOM -> randomBetween(Prefs.minPause(this), Prefs.maxPause(this)) * 1000L
                        else -> NO_PAUSE_GAP_MS
                    }
                    if (periodicSwipeCycle(direction, gen, pauseMs)) {
                        pauseOnHardSwipeFailure(modeLabel(mode))
                        break
                    }
                }

                PauseMode.AD_END -> {
                    // 没有广告就一直等；广告结束才滑一次
                    val finished = awaitAdEnd(gen)
                    if (!finished) break
                    direction = Prefs.direction(this)
                    // 滑之前记下这一屏的文字指纹，滑完用它判断"到底有没有翻页"
                    beginAdEpisodeSwipe()
                    // 由「上滑继续看短剧」提示触发时，带上提示位置，采用贴底起手策略
                    val hintAnchor = if (adSwipeFromHint) lastHintPoint else null
                    val out = dispatchSlide(
                        direction,
                        gen,
                        SAFE_MIN_GESTURE_MS,
                        hintPoint = hintAnchor,
                        attempt = adEpisodeSwipes,
                    )
                    if (out.durationMs == 0L) {
                        // 手势没派发出去（被占用 / 已换轮次）：回滚，否则本段会被当成"已滑过"而卡住
                        rollbackAdEpisodeSwipe()
                        delay(600)
                        continue
                    }
                    // 手势本身要 gestureMs 才结束，结束后页面还要切换/渲染：
                    // 必须等够了再开始下一轮探测，否则读到的是过渡中间态，容易连滑两次
                    delay(out.durationMs + AD_POST_SWIPE_SETTLE_MS)
                    if (gestureCancelled(out.seq)) {
                        if (noteHardSwipeFailure("广告后滑动被系统取消")) {
                            pauseOnHardSwipeFailure("广告后模式")
                            break
                        }
                        Log.w(TAG, "广告后滑动被系统取消，回滚本段状态以允许重试")
                        rollbackAdEpisodeSwipe()
                        delay(600)
                        continue
                    }
                    clearHardSwipeFailures()
                }
            }
        }
        Log.i(TAG, "滑动循环退出 gen=$gen (当前 gen=$runGeneration)")
        if (runGeneration == gen) {
            if (::panel.isInitialized) panel.refresh()
        }
    }

    private fun modeLabel(mode: PauseMode): String = when (mode) {
        PauseMode.KEYWORD -> "关键词模式"
        PauseMode.NONE -> "不定时模式"
        PauseMode.FIXED -> "固定间隔模式"
        PauseMode.RANDOM -> "随机间隔模式"
        PauseMode.AD_END -> "广告后模式"
    }

    /**
     * 连续硬失败达到上限：只停止滑动循环并提示用户重新定位窗口。
     * 不设置 [Prefs.automationPaused]（那是「暂停所有自动功能」的全局开关），
     * 避免把自动跳过广告、自动连播等与滑动无关的通道一起关掉。
     */
    private fun pauseOnHardSwipeFailure(modeName: String) {
        val reason = "连续 $HARD_SWIPE_FAIL_LIMIT 次手势被取消或派发失败（$modeName），可点悬浮窗 ◎ 重新定位后继续"
        Log.w(TAG, reason)
        stopSlide(reason = reason, toast = true)
    }

    /**
     * 悬浮窗「◎ 重新定位窗口」入口：重新锁定当前目标窗口、清掉失败计数并恢复滑动。
     * 小窗被拖动、窗口消失后重新出现、或系统无障碍通道短暂异常后，用这个手动重来一次。
     * 若用户处于全局暂停，只重新定位、不启动滑动循环（也不会污染 runDesired / runStatus）。
     */
    fun relocateTarget() {
        consecutiveHardFailures = 0
        cancelledGestureSeq = -1L
        val win = currentTargetWindow()
        lastLoggedTarget = Rect(win.bounds)
        logSwipeTargetIfChanged(win.bounds)
        val wasPaused = Prefs.automationPaused(this)
        if (wasPaused) {
            setRunStatus(
                RunStatus(
                    running = false,
                    adActive = false,
                    text = "已暂停",
                    lastSignal = runStatus.value.lastSignal,
                ),
            )
        } else {
            startSlide(announce = false)
        }
        val small = win.bounds.width() < screenWidthPx * 0.9f ||
            win.bounds.height() < screenHeightPx * 0.9f
        val where = if (small) "到窗口 ${win.bounds}" else ""
        val msg = if (wasPaused) {
            "已重新定位$where（当前处于全局暂停，点 ▶ 解除暂停后再点开始滑动）"
        } else {
            "已重新定位$where 并恢复滑动"
        }
        Log.i(TAG, msg)
        runCatching {
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
        if (::panel.isInitialized) panel.refresh()
    }

    /** 一次硬失败（派发失败 / 系统取消手势）计数；达到 [HARD_SWIPE_FAIL_LIMIT] 返回 true */
    private fun noteHardSwipeFailure(reason: String): Boolean {
        consecutiveHardFailures++
        Log.w(TAG, "滑动硬失败：$reason（连续第 $consecutiveHardFailures/$HARD_SWIPE_FAIL_LIMIT 次，目标=$lastLoggedTarget）")
        return consecutiveHardFailures >= HARD_SWIPE_FAIL_LIMIT
    }

    private fun clearHardSwipeFailures() {
        if (consecutiveHardFailures > 0) {
            Log.i(TAG, "滑动已正常派发，清零硬失败计数")
            consecutiveHardFailures = 0
        }
    }

    /**
     * 周期性模式的一次完整滑动周期：派发 → 等手势走完 + 回调余量 → 看系统有没有取消手势
     * → 再补等用户配置的剩余间隔。
     * 返回 true 表示连续 [HARD_SWIPE_FAIL_LIMIT] 次硬失败，应暂停并提示用户重新定位窗口。
     *
     * 不做「页面文字有没有变 / 应用有没有发事件」这类内容推断：视频画面、进度条、弹幕、
     * 动画持续变化，都无法可靠区分「翻页成功」与「手势落空」，只会误停或漏停。
     */
    private suspend fun periodicSwipeCycle(
        direction: SwipeDirection,
        gen: Int,
        pauseMs: Long,
    ): Boolean {
        val out = dispatchSlide(direction, gen)
        if (out.blocked) {
            delay(600)
            return false
        }
        if (out.durationMs == 0L) {
            if (noteHardSwipeFailure("手势派发失败")) return true
            delay(120)
            return false
        }
        // 回调余量只给 GESTURE_CALLBACK_GRACE_MS，不等完整段用户间隔：
        // 固定 30s 间隔时也要在手势结束后立刻判定，不能拖 30s。
        val settle = out.durationMs + GESTURE_CALLBACK_GRACE_MS
        delay(settle)
        if (gestureCancelled(out.seq)) {
            if (noteHardSwipeFailure("系统取消手势")) return true
        } else {
            // 只有系统确认本次手势未被取消，才清零连续失败计数
            clearHardSwipeFailures()
        }
        val rest = pauseMs - settle
        if (rest > 0) delay(rest)
        return false
    }

    /**
     * 关键词模式的等待：每 [Prefs.keywordIntervalMs] 秒截一次屏做 OCR，
     * 命中关键词且"同一画面触发次数"未超限时返回 true（触发一次滑动）。
     */
    private suspend fun awaitKeyword(gen: Int): Boolean {
        var lastCheckAt = 0L
        while (scope.isActive && runGeneration == gen) {
            if (Prefs.automationPaused(this)) {
                delay(300)
                continue
            }
            // 「仅在选中的应用内生效」：不在名单里时不截图、不识别、不滑动
            if (!isForegroundAllowed()) {
                lastKeywordScreen = ""
                sameScreenTriggers = 0
                delay(AD_CHECK_INTERVAL_MS)
                continue
            }
            val interval = Prefs.keywordIntervalMs(this)
            val since = nowMs() - lastCheckAt
            if (since < interval) {
                delay(interval - since)
                continue
            }
            lastCheckAt = nowMs()

            val keywords = Prefs.keywords(this)
            if (keywords.isEmpty()) {
                delay(interval)
                continue
            }
            val snap = ocr.snapshot(maxAgeMs = 0L)
            if (snap == null) {
                delay(1000)
                continue
            }
            val matched = snap.lines.any { line ->
                keywords.any { line.text.containsLoose(it, Prefs.keywordIgnoreCase(this)) }
            }
            if (!matched) {
                sameScreenTriggers = 0
                lastKeywordScreen = ""
                continue
            }

            // 同一画面限制触发次数，避免关键词常驻时无限滑动
            val sim = textSimilarity(snap.fullText, lastKeywordScreen)
            if (sim >= 0.85) {
                sameScreenTriggers++
            } else {
                sameScreenTriggers = 1
                lastKeywordScreen = snap.fullText
            }
            if (sameScreenTriggers > Prefs.keywordMaxTriggers(this)) {
                Log.i(TAG, "同一画面已触发 $sameScreenTriggers 次，暂停触发")
                continue
            }

            Prefs.addStats(this, keywords = 1)
            Log.i(TAG, "关键词命中，触发滑动（第 $sameScreenTriggers 次）")
            lastOcrAt = nowMs()
            return true
        }
        return false
    }

    /**
     * 派发一次滑动，返回 [SlideOutcome]（durationMs=0 表示派发失败）。
     * 调用方需要时长：手势在 duration 毫秒内一直是"进行中"，
     * 这段时间里探测到的页面状态都是中间态，不能据此再滑一次；
     * 还需要 seq：等手势结束后查看系统有没有通过 [Gestures.dispatch] 的回调取消它。
     *
     * @param hintPoint 「上滑继续看短剧」提示中心点（屏幕坐标）；非空时 AD_END 用贴底起手策略
     * @param attempt 本段广告的第几次尝试（1 起），用来切换起手位置做容错
     */
    private fun dispatchSlide(
        direction: SwipeDirection,
        gen: Int,
        minDurationMs: Long = 0L,
        hintPoint: Pair<Float, Float>? = null,
        attempt: Int = 1,
    ): SlideOutcome {
        if (runGeneration != gen) return SlideOutcome(0L)
        // 最后一道门禁：任何滑动派发前都再确认一次，避免窗口切换瞬间把滑动派发到未选应用
        if (!isForegroundAllowed()) {
            Log.i(TAG, "当前应用不在生效列表，取消本次滑动派发")
            return SlideOutcome(0L, blocked = true)
        }
        val speed = Prefs.speed(this)
        var duration = Gestures.durationForSpeed(speed)
        if (minDurationMs > 0L && duration < minDurationMs) {
            // 速度调高时手势只有 100~300ms，系统会按 fling 处理、一次越过两页；
            // 「识别后滑一次」的模式只该翻一页，宁可慢一点（有效速度上限约 70）。
            Log.d(TAG, "手势时长 ${duration}ms 偏短，按 ${minDurationMs}ms 派发以避免 fling 连翻")
            duration = minDurationMs
        }
        // 全屏时目标就是整块屏幕；小米小窗 / 分屏 / 画中画时取应用窗口自己的 bounds，
        // 滑动位置和距离都按这个区域自适应，避免滑在窗口外面没反应
        val targetWin = currentTargetWindow()
        val target = targetWin.bounds
        logSwipeTargetIfChanged(target)
        val points = buildSlidePoints(direction, target, hintPoint, attempt)
        val gesture = Gestures.buildGesture(points, duration)
        val seq = ++gestureSeq
        cancelledGestureSeq = -1L
        val ok = Gestures.dispatch(this, gesture) {
            // 只有仍属于当前手势时才记账，避免上一次迟到的取消回调污染这一次
            if (seq == gestureSeq) {
                cancelledGestureSeq = seq
                Log.w(TAG, "系统取消手势 seq=$seq（目标=$lastLoggedTarget）")
            }
        }
        if (!ok) {
            Log.w(TAG, "滑动派发失败 direction=${direction.id}")
            return SlideOutcome(0L)
        }
        Prefs.addStats(this, swipes = 1, distance = swipeDistanceCm(target))
        return SlideOutcome(duration, seq)
    }

    private data class TargetWindow(val bounds: Rect, val pkg: String?)

    /**
     * 当前操作目标窗口：屏幕区域 + 所属应用包名。
     * 正常全屏时就是整块屏幕；小米小窗 / 分屏 / 画中画时，应用窗口只占屏幕一小块，
     * 此时必须按窗口自己的 bounds 计算滑动位置和距离，否则手指落在窗口外，怎么滑都没反应。
     * 取 windows 里最靠前的"非自身/非系统"应用窗口；拿不到就退回活动窗口根节点，再退回全屏。
     * 包名取自同一个窗口（而不是 rootInActiveWindow）：小窗播放时活动窗口可能是桌面，
     * 只有窗口列表里的根节点包名才是正在播放视频的应用。
     */
    private fun currentTargetWindow(): TargetWindow {
        val full = Rect(0, 0, screenWidthPx, screenHeightPx)
        try {
            val wins = windows
            if (wins != null) {
                for (w in wins) {
                    val type = try {
                        w.type
                    } catch (t: Throwable) {
                        -1
                    }
                    if (type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = try {
                        w.root
                    } catch (t: Throwable) {
                        null
                    } ?: continue
                    val pkg = try {
                        root.packageName?.toString()
                    } catch (t: Throwable) {
                        null
                    }
                    if (pkg != null && pkg in IGNORE_PACKAGES) continue
                    val wr = Rect()
                    try {
                        w.getBoundsInScreen(wr)
                    } catch (t: Throwable) {
                        wr.setEmpty()
                    }
                    val rr = Rect()
                    try {
                        root.getBoundsInScreen(rr)
                    } catch (t: Throwable) {
                        rr.setEmpty()
                    }
                    val b = pickWindowBounds(wr, rr, full) ?: continue
                    // 过滤掉不可见的微型窗口，免得把 1px 的浮层当成目标
                    if (b.width() < screenWidthPx * MIN_TARGET_FRACTION ||
                        b.height() < screenHeightPx * MIN_TARGET_FRACTION
                    ) {
                        continue
                    }
                    return TargetWindow(b, pkg)
                }
            }
        } catch (t: Throwable) {
            Log.v(TAG, "读取窗口 bounds 失败: ${t.message}")
        }
        // 回退：活动窗口根节点 bounds
        try {
            val r = rootInActiveWindow
            if (r != null) {
                val pkg = r.packageName?.toString()
                if (pkg == null || pkg !in IGNORE_PACKAGES) {
                    val rb = Rect()
                    r.getBoundsInScreen(rb)
                    val b = pickWindowBounds(Rect(), rb, full)
                    if (b != null && b.width() >= screenWidthPx * MIN_TARGET_FRACTION &&
                        b.height() >= screenHeightPx * MIN_TARGET_FRACTION
                    ) {
                        return TargetWindow(b, pkg)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return TargetWindow(full, currentTopPackage())
    }

    private fun currentSwipeBounds(): Rect = currentTargetWindow().bounds

    /**
     * 应用白名单门禁：未开启「仅在选中的应用内生效」时一律放行；
     * 开启后只有目标窗口所属应用在勾选列表里才允许滑动/点击。
     * 目标包名优先取窗口列表里真正的目标窗口（小窗播放时就是小窗里的视频应用），
     * 拿不到再退回活动窗口包名；仍然拿不到按"不允许"处理，宁可不操作也不误操作。
     */
    private fun isForegroundAllowed(): Boolean {
        if (!Prefs.appFilterEnabled(this)) return true
        val pkg = currentTargetWindow().pkg ?: currentTopPackage()
        val ok = Prefs.isAppAllowed(this, pkg)
        if (!ok) {
            val now = nowMs()
            if (now - lastFilterLogAt >= 5000L) {
                lastFilterLogAt = now
                Log.i(TAG, "当前目标应用 ${pkg ?: "未知"} 不在生效应用列表，暂停操作")
            }
        }
        return ok
    }

    /** 在窗口框与根节点框之间选出合理的目标区域：两者都有效时取交集（小窗场景交集就是内容区） */
    private fun pickWindowBounds(windowRect: Rect, rootRect: Rect, full: Rect): Rect? {
        val hasWin = !windowRect.isEmpty() && windowRect.width() > 0 && windowRect.height() > 0
        val hasRoot = !rootRect.isEmpty() && rootRect.width() > 0 && rootRect.height() > 0
        val out = Rect()
        when {
            hasWin && hasRoot -> {
                val smaller = if (windowRect.width().toLong() * windowRect.height() <=
                    rootRect.width().toLong() * rootRect.height()
                ) {
                    windowRect
                } else {
                    rootRect
                }
                if (!out.setIntersect(windowRect, rootRect) ||
                    out.width() < smaller.width() / 2 ||
                    out.height() < smaller.height() / 2
                ) {
                    out.set(smaller)
                }
            }
            hasWin -> out.set(windowRect)
            hasRoot -> out.set(rootRect)
            else -> return null
        }
        if (!out.intersect(full) || out.width() <= 0 || out.height() <= 0) return null
        return out
    }

    private fun logSwipeTargetIfChanged(target: Rect) {
        val prev = lastLoggedTarget
        if (prev != null && prev == target) return
        lastLoggedTarget = Rect(target)
        val small = target.width() < screenWidthPx * 0.9f || target.height() < screenHeightPx * 0.9f
        if (small) {
            Log.i(TAG, "检测到小窗/分屏窗口，滑动目标区域=$target（按窗口大小自适应位置与距离）")
        } else {
            Log.i(TAG, "滑动目标区域=$target")
        }
    }

    /**
     * 方向命名 = 手指移动方向；起止点 / 距离按 [target]（全屏或小窗窗口）自适应。
     *
     * 三种起手策略：
     *  · hintUp 且 attempt=1：从「上滑继续看短剧」提示中心贴底起手向上滑——
     *    互动广告的内容区（带「点击进入游戏」等按钮）会把触摸吃掉，必须从底部提示带起手；
     *  · hintUp 且 attempt=2：兜底从窗口底部 10% 处起手、长距离上滑（换个位置/行程再试一次）；
     *  · 其他情况（含 attempt>=3）：目标区域正中间按比例滑（正常 25%↔75%，小窗则为小窗高度的 25%↔75%）。
     */
    private fun buildSlidePoints(
        direction: SwipeDirection,
        target: Rect = currentSwipeBounds(),
        hintPoint: Pair<Float, Float>? = null,
        attempt: Int = 1,
    ): List<Pair<Float, Float>> {
        val tw = target.width().toFloat().coerceAtLeast(1f)
        val th = target.height().toFloat().coerceAtLeast(1f)
        val short = minOf(tw, th)
        val baseStartJitter = minOf(dp(JITTER_START_DP), short * 0.03f)
        val ctrlJitter = minOf(dp(JITTER_CONTROL_DP), short * 0.04f)
        val inset = EDGE_INSET_RATIO
        val hintUp = direction == SwipeDirection.UP && hintPoint != null
        var startJitter = baseStartJitter

        var sx: Float
        var sy: Float
        var ex: Float
        var ey: Float
        when {
            hintUp && attempt <= 1 -> {
                sx = hintPoint!!.first
                sy = hintPoint.second
                ex = sx
                ey = maxOf(target.top + th * 0.15f, sy - th * 0.42f)
                startJitter = minOf(baseStartJitter, th * 0.012f)
            }

            hintUp && attempt == 2 -> {
                sx = target.left + tw * 0.5f
                sy = target.top + th * 0.90f
                ex = sx
                ey = target.top + th * 0.12f
                startJitter = minOf(baseStartJitter, th * 0.012f)
            }

            else -> when (direction) {
                SwipeDirection.UP -> {
                    sx = target.left + tw * 0.5f
                    sy = target.top + th * (1f - inset)
                    ex = sx
                    ey = target.top + th * inset
                }

                SwipeDirection.DOWN -> {
                    sx = target.left + tw * 0.5f
                    sy = target.top + th * inset
                    ex = sx
                    ey = target.top + th * (1f - inset)
                }

                SwipeDirection.LEFT -> {
                    sx = target.left + tw * (1f - inset)
                    sy = target.top + th * 0.5f
                    ex = target.left + tw * inset
                    ey = sy
                }

                SwipeDirection.RIGHT -> {
                    sx = target.left + tw * inset
                    sy = target.top + th * 0.5f
                    ex = target.left + tw * (1f - inset)
                    ey = sy
                }
            }
        }

        // 起手点千万不能落在自己的悬浮球/面板上（否则手势会被自己的窗口接走）
        if (::panel.isInitialized) {
            val f = panel.frameInScreen()
            if (f != null) {
                val margin = dp(8f)
                if (sx >= f.left - margin && sx <= f.right + margin &&
                    sy >= f.top - margin && sy <= f.bottom + margin
                ) {
                    val candidates = listOf(
                        target.left + tw * 0.2f,
                        target.left + tw * 0.8f,
                        target.left + tw * 0.5f,
                    )
                    val safeX = candidates.firstOrNull { it < f.left - margin || it > f.right + margin }
                    if (safeX != null) {
                        val dx = safeX - sx
                        sx += dx
                        ex += dx
                    }
                }
            }
        }

        val minX = target.left + tw * 0.04f
        val maxX = target.right - tw * 0.04f
        val minY = target.top + th * 0.04f
        val maxY = target.bottom - th * 0.04f
        val jx1 = rndSigned(startJitter)
        val jy1 = rndSigned(startJitter)
        val jx2 = rndSigned(startJitter)
        val jy2 = rndSigned(startJitter)

        sx = (sx + jx1).coerceIn(minX, maxX)
        sy = (sy + jy1).coerceIn(minY, maxY)
        ex = (ex + jx2).coerceIn(minX, maxX)
        ey = (ey + jy2).coerceIn(minY, maxY)

        // 控制点：中点 + 垂直方向抖动，让轨迹不是完美直线
        val cx = ((sx + ex) / 2f + rndSigned(ctrlJitter)).coerceIn(minX, maxX)
        val cy = ((sy + ey) / 2f + rndSigned(ctrlJitter)).coerceIn(minY, maxY)

        val points = ArrayList<Pair<Float, Float>>(14)
        val steps = 12
        // 起点 → 控制点 → 终点，二次贝塞尔采样
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val mt = 1f - t
            val x = mt * mt * sx + 2 * mt * t * cx + t * t * ex
            val y = mt * mt * sy + 2 * mt * t * cy + t * t * ey
            points.add(x to y)
        }
        return points
    }

    private fun rndSigned(amplitude: Float): Float =
        (Math.random().toFloat() * 2f - 1f) * amplitude

    /** 一次滑动约"目标区域半个高"的行程（小窗时按小窗高度折算），换算成厘米用于统计 */
    private fun swipeDistanceCm(target: Rect): Int {
        val hDp = target.height() / density
        val traveledDp = hDp * 0.5f
        val inches = traveledDp / 160f
        return (inches * 2.54f * 100f).toInt()
    }

    // ------------------------------------------------------------------ 自动连播

    private suspend fun maybeEnableAutoplay(pkg: String, cls: String?) {
        if (!Prefs.autoplayEnabled(this)) return
        if (Prefs.automationPaused(this)) return
        if (!Prefs.isAppAllowed(this, pkg)) return
        if (nowMs() - lastAutoplayAt < AUTOPLAY_COOLDOWN_MS) return
        val labels = AUTOPLAY_LABELS[pkg] ?: return
        delay(600)

        val root = rootInActiveWindow ?: return
        val label = findTextNode(root, labels) ?: run {
            Log.v(TAG, "未找到自动连播入口（$pkg / $cls）")
            return
        }
        val row = label.findClickableAncestor() ?: label.parent ?: label
        val state = readSwitchState(row)
        Log.i(TAG, "自动连播开关状态=$state 包名=$pkg 页面=$cls")
        if (state == null) {
            // 读不出来就不要乱点，避免把已开启的开关关掉
            Log.w(TAG, "无法判断自动连播开关状态，跳过（可在目标 App 里手动开启一次）")
            return
        }
        if (state) {
            lastAutoplayAt = nowMs()
            return
        }
        val clickable = label.findClickableAncestor() ?: row
        val ok = if (clickable.isClickable) {
            clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            val r = clickable.bounds()
            skips.tap(r.centerX().toFloat(), r.centerY().toFloat())
        }
        if (ok) {
            lastAutoplayAt = nowMs()
            Log.i(TAG, "已打开自动连播")
        }
    }

    /**
     * 读开关状态：
     *  1) 子树里有 isCheckable 的节点 → 直接用 isChecked
     *  2) 退化为几何判断：找"轨道"（宽 ≥ 2×高），再找轨道内的小方块（滑块），
     *     滑块中心相对轨道中心偏移 ≤ -8% 视为关，≥ 8% 视为开
     *  读不出来返回 null。
     */
    private fun readSwitchState(row: AccessibilityNodeInfo): Boolean? {
        val nodes = ArrayList<AccessibilityNodeInfo>(32)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(row)
        var visited = 0
        while (queue.isNotEmpty() && visited < 120) {
            val n = queue.removeFirst()
            visited++
            nodes.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }

        // 1) 标准开关
        for (n in nodes) {
            if (n.isCheckable) return n.isChecked
        }

        // 2) 几何判断
        var track: Rect? = null
        var trackNode: AccessibilityNodeInfo? = null
        for (n in nodes) {
            val r = n.bounds()
            val w = r.width()
            val h = r.height()
            if (w in 40..420 && h in 10..140 && w >= h * 2) {
                track = r
                trackNode = n
                break
            }
        }
        val t = track ?: return null
        val tn = trackNode ?: return null
        var thumb: Rect? = null
        for (i in 0 until tn.childCount) {
            val c = tn.getChild(i) ?: continue
            val r = c.bounds()
            if (r.width() > 0 && r.width() <= t.width() * 0.7f && r.height() > 0) {
                thumb = r
                break
            }
        }
        val th = thumb ?: return null
        val ratio = (th.centerX() - t.centerX()).toFloat() / t.width().toFloat()
        return when {
            ratio <= -0.08f -> false
            ratio >= 0.08f -> true
            else -> null
        }
    }

    // ------------------------------------------------------------------ 供悬浮窗 / 磁贴调用

    /** 显示悬浮球；没有悬浮窗权限时返回 false 并复位开关 */
    fun showPanel(): Boolean {
        val ok = panel.show()
        if (ok) {
            Prefs.setFloatingDesired(this, true)
        } else {
            Prefs.setFloatingDesired(this, false)
        }
        return ok
    }

    fun hidePanel() {
        panel.hide()
        Prefs.setFloatingDesired(this, false)
    }

    fun togglePanel(): Boolean {
        if (panel.isShowing) {
            hidePanel()
            return false
        }
        return showPanel()
    }

    fun refreshPanel() {
        if (panel.isShowing) panel.refresh()
    }

    fun togglePause(): Boolean {
        val paused = !Prefs.automationPaused(this)
        Prefs.setAutomationPaused(this, paused)
        if (paused) stopSlide(reason = "已暂停所有自动功能")
        return paused
    }

    fun activePackageName(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (t: Throwable) {
        null
    }

    /** 供宏回放取屏幕尺寸 */
    fun screenSize(): Pair<Int, Int> = screenWidthPx to screenHeightPx
}
