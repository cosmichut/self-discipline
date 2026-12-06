package io.github.cosmichut

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.doOnLayout

/**
 * 锁定执行器 + 前台应用监控。
 *
 * 三种锁定形态：
 * - 手动锁定：非白名单应用前台时拉回 LockActivity
 * - 行走锁定：无障碍悬浮层覆盖（不受后台启动 Activity 限制）
 * - 应用限额：跟踪限额应用的前台时长，达到每日上限后悬浮层覆盖
 *
 * 白名单（手动锁定期间允许前台）：本应用、各厂商通话界面（来电豁免）、systemui。
 */
class LockAccessibilityService : AccessibilityService() {

    companion object {
        private val ALLOWED_PACKAGES = setOf(
            "io.github.cosmichut",
            // 通话界面（来电豁免）：AOSP / Google / 三星
            "com.android.incallui",
            "com.android.dialer",
            "com.android.phone",
            "com.google.android.dialer",
            "com.samsung.android.incallui",
            "com.samsung.android.dialer",
            "com.android.server.telecom",
            "com.android.systemui",
            "android",
        )

        // 紧急解除长按：行走 1 秒（真实行走场景可能需要紧急用手机）；
        // 专注 20 秒；应用限额 2 分钟（放弃成本递增）
        private const val EXIT_HOLD_WALKING_MS = 1000L
        private const val EXIT_HOLD_MS = 20000L
        private const val EXIT_HOLD_LIMIT_MS = 120_000L

        /** 行走检测看门狗间隔：无障碍服务是系统级常驻的，借它做巡检 */
        private const val WATCHDOG_INTERVAL_MS = 2 * 60_000L

        /** 用户是否已在系统设置中启用本服务 */
        fun isEnabled(ctx: Context): Boolean {
            val enabled = android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            // 不同 ROM 存储格式不同：完整包名或短格式（pkg/.ServiceName），统一用类名匹配
            return enabled.split(':').any { it.contains("LockAccessibilityService") }
        }

        /**
         * 系统界面包名（侧边栏/通知栏/导航/分屏选择器等）。
         * 这些界面出现≠用户切换应用，且它们关闭后底层应用往往不再发
         * 窗口事件——限额覆盖层显示期间若据此更新归属，覆盖层会撤销后
         * 永不恢复（荣耀折叠屏"拖侧边栏再撤回"绕过正是这条链路）
         */
        fun isSystemSurfacePkg(pkg: String?): Boolean =
            pkg != null && (pkg == "android" || pkg.endsWith(".systemui"))
    }

    private val handler = Handler(Looper.getMainLooper())
    // 悬浮层按 display 分别挂载：折叠屏内外屏、MagicOS 分屏/悬浮窗可能位于
    // 不同 display，只挂默认屏幕会留下覆盖盲区（应用可在未覆盖的屏幕上绕过）
    private val overlayViews = mutableMapOf<Int, Pair<View, WindowManager>>() // displayId → view + 该屏的窗口管理器
    private var overlayMode: String = ""   // "" / "walking" / "limit"
    private var overlayPkg: String? = null
    private var watchdogRunning = false

    /** 折叠/展开时内外屏作为 display 增减，悬浮层活动期间需动态补挂/回收 */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {
            if (overlayMode.isNotEmpty()) {
                addOverlayToDisplay(displayId, overlayMode, overlayPkg)
            }
        }

        override fun onDisplayRemoved(displayId: Int) {
            overlayViews.remove(displayId)?.let { (view, wm) ->
                try {
                    wm.removeView(view)
                } catch (_: Exception) {}
            }
        }

        override fun onDisplayChanged(displayId: Int) {}
    }

    // 前台应用跟踪（悬浮层判定用，粘性：自己的窗口事件被忽略以防闪烁）
    private var fgPkg: String? = null
    // 使用情况统计推断的前台应用（真值，缓存最后一次 ACTIVITY_RESUMED）。
    // resume 事件只在切换时产生，应用久留前台不再发事件，必须跨轮询缓存；
    // 它能纠正无障碍事件缺失的场景（折叠屏分屏/手势快速切换/悬浮窗）
    private var statsFg: String? = null
    private var statsFgTime = 0L
    private var statsQuerySince = 0L
    // 使用时长归属（应用限额计时）：与 fgPkg 分离。
    // null = 暂停计时（自己的锁定界面/悬浮层、息屏、未知前台），避免给
    // 最后一个限额应用虚增时间。fgPkg 粘性是防闪烁需要，不能直接复用。
    private var usagePkg: String? = null
    private var fgSince = 0L
    // 限额悬浮层被紧急解除后，本次会话不再覆盖该应用（直到前台切换）
    private var limitDismissedFor: String? = null

    /**
     * 息屏/亮屏：使用时长只在真实亮屏使用期间累计。
     * - SCREEN_OFF：结算当前时段并暂停归属。若不处理，fgSince 停在熄屏前，
     *   亮屏瞬间会把整段息屏时间一次性记给最后一个限额应用（严重虚增）
     * - USER_PRESENT：解锁后按最近已知前台应用恢复归属（指纹直进桌面的
     *   场景可能没有窗口事件，不恢复会漏计）
     */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = System.currentTimeMillis()
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> if (usagePkg != null) setUsagePkg(null, now)
                Intent.ACTION_USER_PRESENT -> setUsagePkg(fgPkg, now)
            }
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshWatchdog()
            syncOverlay()
            if (LockManager.getLockType(this@LockAccessibilityService) == LockManager.TYPE_MANUAL) {
                LockActivity.start(context)
            }
        }
    }

    /**
     * 行走检测看门狗：心跳超时说明服务被 ROM 清理，自动拉起。
     * 在行走检测启用或存在应用限额时运行（都依赖进程存活）。
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (LockManager.isWalkingEnabled(this@LockAccessibilityService) &&
                !LockManager.isWalkingServiceAlive(this@LockAccessibilityService)
            ) {
                WalkingService.start(this@LockAccessibilityService)
            }
            if (LockManager.hasAppLimits(this@LockAccessibilityService) &&
                !LockManager.isGuardianAlive(this@LockAccessibilityService)
            ) {
                try {
                    GuardianService.start(this@LockAccessibilityService)
                } catch (_: Exception) {}
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    private fun refreshWatchdog() {
        val needed = LockManager.isWalkingEnabled(this) || LockManager.hasAppLimits(this)
        if (needed && !watchdogRunning) {
            watchdogRunning = true
            handler.post(watchdog)
        } else if (!needed && watchdogRunning) {
            watchdogRunning = false
            handler.removeCallbacks(watchdog)
        }
    }

    override fun onServiceConnected() {
        val filter = IntentFilter(LockManager.ACTION_LOCK_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stateReceiver, filter)
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, screenFilter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, screenFilter)
        }
        refreshWatchdog()
        (getSystemService(DISPLAY_SERVICE) as DisplayManager)
            .registerDisplayListener(displayListener, handler)
        // 使用情况统计冷启动：回溯 30 分钟找到当前前台应用，
        // 否则服务刚连接时（如重启后）真值缓存为空，统计/覆盖判定会盲走
        statsQuerySince = System.currentTimeMillis() - 30 * 60_000L
        handler.post(fgPoller)
        syncOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val pkg = event.packageName?.toString() ?: return
        val now = System.currentTimeMillis()

        // 自己的窗口事件（悬浮层/LockActivity）：
        // 1. 不更新 fgPkg —— 否则悬浮层抢焦点 → 前台包名变成自己 → 判定
        //    "限额应用不在前台" → 撤销悬浮层 → 焦点还给目标应用 → 再盖
        //    悬浮层……无限循环造成高频闪烁
        // 2. 暂停使用时长归属 —— 锁定界面/悬浮层显示期间用户并未使用
        //    任何限额应用，继续归属会虚增（如整个专注会话都记给微博）
        if (pkg == packageName) {
            if (usagePkg != null) setUsagePkg(null, now)
            return
        }

        // 限额覆盖层显示期间，系统界面（侧边栏/通知栏/分屏选择器等）事件
        // 不改变前台归属：这些界面关闭后底层应用通常不再发窗口事件，归属
        // 一旦被带偏，覆盖层就撤销后永不恢复（侧边栏拖拽绕过的根因）
        if (overlayMode == "limit" && isSystemSurfacePkg(pkg)) return

        // 息屏期间收到的窗口事件不可信（亮屏瞬间可能先派发系统窗口事件），
        // 息屏时段由 SCREEN_OFF 接收器统一结算，这里只重置基线
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isInteractive) {
            if (usagePkg != null) setUsagePkg(null, now)
            return
        }

        // 事件驱动的前台更新（快速通道；轮询 fgPoller 是可靠基准）
        if (pkg != fgPkg) {
            // 离开被解除的应用后，恢复其覆盖
            if (limitDismissedFor != null && pkg != limitDismissedFor) {
                limitDismissedFor = null
            }
            fgPkg = pkg
        }
        // 使用时长归属（setUsagePkg 内部会先结算上一个应用）
        if (pkg != usagePkg) setUsagePkg(pkg, now)
        syncOverlay()

        // 手动锁定：拉回非白名单应用
        if (LockManager.getLockType(this) != LockManager.TYPE_MANUAL) return
        if (pkg in ALLOWED_PACKAGES) return
        if (LockManager.isCallActive(this)) return
        LockActivity.start(this)
    }

    /**
     * 前台轮询器：每秒查询窗口栈获取真实前台应用。
     * 手势快速切换（左滑切走再滑回）可能不产生 WINDOW_STATE_CHANGED 事件，
     * 纯事件驱动会丢失状态导致悬浮层"消失不回来了"；轮询是可靠基准。
     */
    private val fgPoller = object : Runnable {
        override fun run() {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isInteractive) {
                val now = System.currentTimeMillis()
                // 前台识别优先级：使用情况统计真值 > 无障碍窗口查询 > 事件驱动缓存。
                // 统计真值能纠正分屏/手势切换等事件缺失场景，修复限额悬浮层被绕过
                val detected = refreshStatsFg() ?: currentForegroundPkg()
                // 与事件路径同规则：限额覆盖层期间忽略系统界面判定
                val pkg = if (overlayMode == "limit" && isSystemSurfacePkg(detected)) null else detected
                if (pkg != null && pkg != packageName && pkg != fgPkg) {
                    fgPkg = pkg
                    // 离开被解除的应用后，恢复其覆盖
                    if (limitDismissedFor != null && pkg != limitDismissedFor) {
                        limitDismissedFor = null
                    }
                }
                // 使用时长归属：能识别前台身份时以轮询结果为准；
                // 无法识别时沿用事件驱动归属
                when {
                    pkg != null && pkg != packageName ->
                        if (pkg != usagePkg) setUsagePkg(pkg, now)
                    pkg == packageName ->
                        if (usagePkg != null) setUsagePkg(null, now)
                    else -> accumulateUsage(now)   // 身份未知：按现有归属累计 1 秒
                }
                syncOverlay()
            }
            handler.postDelayed(this, 1000)
        }
    }

    /**
     * 增量查询使用事件，更新前台真值缓存并返回。
     * 无权限时返回 null（调用方退回无障碍窗口/事件驱动）。
     * probe.pkg == null（前台应用已退到后台且无新前台）时清空缓存，
     * 让调用方退回事件驱动归属，避免沿用已离开的应用。
     */
    private fun refreshStatsFg(): String? {
        if (!UsageTracker.hasPermission(this)) return null
        if (statsQuerySince == 0L) {
            // 首次查询（服务重建等）：回溯 30 分钟
            statsQuerySince = System.currentTimeMillis() - 30 * 60_000L
        }
        val now = System.currentTimeMillis()
        val probe = UsageTracker.latestEvent(this, statsQuerySince, now)
        if (probe != null && probe.ts >= statsFgTime) {
            statsFg = probe.pkg
            statsFgTime = probe.ts
        }
        // 查询窗口重叠 2 秒，避免事件落在两次查询间隙被漏掉
        statsQuerySince = now - 2000
        return statsFg
    }

    /**
     * 当前前台应用包名：取活跃的 TYPE_APPLICATION 窗口（不读窗口内容）。
     * 注意 canRetrieveWindowContent=false 时 root 恒为 null，多数设备上
     * 本方法返回 null，归属退化为事件驱动；在允许读取窗口包名的 ROM 上
     * 可纠正手势切换漏事件的问题。
     */
    private fun currentForegroundPkg(): String? {
        return try {
            var fallback: String? = null
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val pkg = w.root?.packageName?.toString() ?: continue
                if (w.isActive) return pkg
                if (fallback == null) fallback = pkg
            }
            fallback
        } catch (_: Exception) {
            null
        }
    }

    // ---------- 应用限额：前台时长计时 ----------

    private fun isLimitedApp(pkg: String?): Boolean =
        pkg != null && LockManager.getAppLimits(this).containsKey(pkg)

    /** 切换时长归属：先结算上一个应用，再开启新归属（null = 暂停计时） */
    private fun setUsagePkg(pkg: String?, now: Long) {
        accumulateUsage(now)
        usagePkg = pkg
    }

    private fun accumulateUsage(now: Long) {
        val pkg = usagePkg
        // 锁定（手动/行走）期间一律不计：正常情况下归属已被自身界面事件
        // 暂停，这里兜底防止漏掉的事件导致锁定时段被计入限额应用
        if (pkg == null || !isLimitedApp(pkg) ||
            LockManager.getLockType(this) != LockManager.TYPE_NONE
        ) {
            fgSince = now
            return
        }
        val elapsed = ((now - fgSince) / 1000).toInt()
        if (elapsed > 0) {
            LockManager.addUsageSeconds(this, pkg, elapsed)
        }
        fgSince = now
    }

    // ---------- 悬浮层（行走锁定 / 应用限额共用） ----------

    private fun syncOverlay() {
        when (LockManager.getLockType(this)) {
            LockManager.TYPE_WALKING -> ensureOverlay("walking", null)
            LockManager.TYPE_NONE -> {
                // 限额应用超额且正在前台 → 限额悬浮层
                // （紧急解除过的应用本次会话跳过，切换前台后恢复覆盖）
                val pkg = fgPkg
                if (pkg != null && pkg != limitDismissedFor &&
                    LockManager.isOverLimit(this, pkg)
                ) {
                    ensureOverlay("limit", pkg)
                } else {
                    hideOverlay()
                }
            }
            else -> hideOverlay() // 手动锁定走 LockActivity
        }
    }

    private fun ensureOverlay(mode: String, pkg: String?) {
        if (overlayMode == mode && overlayViews.isNotEmpty()) return
        hideOverlay()

        overlayMode = mode
        overlayPkg = pkg
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        for (display in dm.displays) {
            addOverlayToDisplay(display.displayId, mode, pkg)
        }
    }

    /** 把悬浮层挂到指定 display（每个屏幕独立的窗口管理器） */
    private fun addOverlayToDisplay(displayId: Int, mode: String, pkg: String?) {
        if (overlayViews.containsKey(displayId)) return
        val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(displayId) ?: return
        val displayCtx = createDisplayContext(display)
        val wm = displayCtx.getSystemService(WindowManager::class.java)
        val view = buildOverlayView(displayCtx, mode, pkg)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // NOT_FOCUSABLE：不抢窗口焦点——避免系统为悬浮层产生前台切换事件
            //（焦点切换会让前台包名变成我们自己，触发"盖上→撤销→盖上"闪烁循环）
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        try {
            wm.addView(view, params)
            overlayViews[displayId] = view to wm
        } catch (_: Exception) {}
    }

    private fun hideOverlay() {
        overlayViews.values.forEach { (view, wm) ->
            try {
                wm.removeView(view)
            } catch (_: Exception) {}
        }
        overlayViews.clear()
        overlayMode = ""
        overlayPkg = null
    }

    private fun buildOverlayView(ctx: Context, mode: String, pkg: String?): View {
        val l10n = LockManager.localized(ctx)   // 应用内语言覆盖
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#F2102027"))
            // 消费触摸事件，阻止操作下层应用（不抢焦点，焦点由窗口标志控制）
            isClickable = true
        }
        // 边缘手势屏蔽：不聚焦的悬浮层默认不拦截系统返回手势，折叠屏上
        // "边缘左滑/右滑松开"会触发下层应用的返回导航从而绕过覆盖。
        // 申请左右边缘排除区后，系统把边缘滑动手势当普通触摸交给本层消费。
        // 系统对单侧排除区总高有上限（200dp），超出部分被截断属预期
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            root.doOnLayout { v ->
                val edge = (32 * v.resources.displayMetrics.density).toInt()
                v.systemGestureExclusionRects = listOf(
                    Rect(0, 0, edge, v.height),
                    Rect(v.width - edge, 0, v.width, v.height)
                )
            }
        }

        if (mode == "walking") {
            val emoji = TextView(ctx).apply {
                text = "🚶"
                textSize = 96f
                gravity = Gravity.CENTER
            }
            root.addView(emoji)
            val title = TextView(ctx).apply {
                text = l10n.getString(R.string.lock_title_walking)
                textSize = 28f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(0, 32, 0, 0)
            }
            root.addView(title)
        } else {
            val appName = try {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(pkg ?: "", 0)
                ).toString()
            } catch (_: Exception) {
                pkg ?: ""
            }
            val limitMin = LockManager.getAppLimits(ctx)[pkg] ?: 0
            val emoji = TextView(ctx).apply {
                text = "⏰"
                textSize = 96f
                gravity = Gravity.CENTER
            }
            root.addView(emoji)
            val title = TextView(ctx).apply {
                text = l10n.getString(R.string.limit_overlay_title, appName)
                textSize = 26f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(64, 32, 64, 0)
            }
            root.addView(title)
            val sub = TextView(ctx).apply {
                text = l10n.getString(R.string.limit_overlay_subtitle, limitMin)
                textSize = 16f
                setTextColor(Color.parseColor("#B0BEC5"))
                gravity = Gravity.CENTER
                setPadding(0, 16, 0, 0)
            }
            root.addView(sub)
        }

        val progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            this.progress = 0
            visibility = View.GONE
        }
        root.addView(progress, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 8
        ).apply {
            setMargins(96, 0, 96, 0)
            topMargin = 96
        })

        // 紧急解除：底部提示文字即触控区（长按 20 秒/限额 2 分钟）。
        // 悬浮层是自动触发的，一旦误触发或卡死用户必须知道如何自救，
        // 因此提示可见（摩擦来自长按时长，而非隐藏方法）
        val hintRes =
            if (mode == "limit") R.string.overlay_exit_hint_limit
            else R.string.overlay_exit_hint_walking
        val exitZone = TextView(ctx).apply {
            text = l10n.getString(hintRes)
            textSize = 11f
            setTextColor(Color.parseColor("#4A5A63"))
            gravity = Gravity.CENTER
            setPadding(48, 40, 48, 40)
        }
        // 每个屏幕的悬浮层独立计时（多 display 后不再共享进度条/起点）
        var holdStart = 0L
        val holdTick = object : Runnable {
            override fun run() {
                // 解除时长分档：限额 2 分钟 / 专注 20 秒 / 行走 1 秒
                val holdMs = when (overlayMode) {
                    "limit" -> EXIT_HOLD_LIMIT_MS
                    "walking" -> EXIT_HOLD_WALKING_MS
                    else -> EXIT_HOLD_MS
                }
                val held = System.currentTimeMillis() - holdStart
                progress.progress = (held * 100 / holdMs).toInt().coerceAtMost(100)
                if (held >= holdMs) {
                    handler.removeCallbacks(this)
                    dismissOverlayForHold()
                } else {
                    handler.postDelayed(this, 50)
                }
            }
        }
        exitZone.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    holdStart = System.currentTimeMillis()
                    progress.visibility = View.VISIBLE
                    handler.post(holdTick)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(holdTick)
                    progress.progress = 0
                    progress.visibility = View.GONE
                }
            }
            true
        }
        root.addView(exitZone)

        return root
    }

    /** 悬浮层长按达到时长后的解除：行走=解除锁定，限额=本次会话放行 */
    private fun dismissOverlayForHold() {
        if (overlayMode == "walking") {
            // 行走锁定不计成功/失败，直接解除
            LockManager.completeLock(this@LockAccessibilityService, success = true)
        } else {
            // 限额锁定：本次会话解除（切换前台后重新覆盖）
            limitDismissedFor = fgPkg
            hideOverlay()
        }
        // 悬浮层消失后底层应用回到前台，此时往往没有新的窗口事件，
        // 立即恢复时长归属，避免解除后到下一个事件之间漏计
        setUsagePkg(fgPkg, System.currentTimeMillis())
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        hideOverlay()
        handler.removeCallbacksAndMessages(null)
        try {
            (getSystemService(DISPLAY_SERVICE) as DisplayManager)
                .unregisterDisplayListener(displayListener)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: Exception) {}
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
