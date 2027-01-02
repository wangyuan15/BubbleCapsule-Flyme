package com.example.dynamicislandxposed

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

/**
 * 兜底宿主：当 SystemUI 里创建系统窗口失败（无系统窗口权限）时，
 * 由 SystemUI 通过 startService 拉起本服务，用 TYPE_APPLICATION_OVERLAY 渲染。
 *
 * 正常路径下灵动岛画在 SystemUI 进程里（见 [IslandView]），本服务不会被用到；
 * 该路径能显示，但受系统限制会位于状态栏之下。
 */
class IslandOverlayService : Service() {

    /** A=false：点花只弹最新消息胶囊，不弹收纳面板；B=true：弹面板，并把面板接进 3 秒计时 */
    private val flowerPanelMode = true

    /** 测120 临时强制：小面板回 SystemUI 注入路径。测123 起恢复由「小胶囊走公开 API」开关决定 */
    private val forceHostPanel = false

    private fun useApiPanel(): Boolean = !forceHostPanel

    private lateinit var island: IslandView
    private var panel: InboxPanelView? = null
    /** 小胶囊 API 版：一行一窗，走公开 Window#setBackgroundBlurRadius */
    private var rowPanel: AppRowPanel? = null
    /** dev-1024：转屏时小面板行窗同步 30%/100% 透明基准，并按横屏/竖屏重新落位与取色 */
    private val rowPanelConfigHook: () -> Unit = {
        val rp = rowPanel
        if (rp?.isShowing() == true) {
            runCatching { rp.onSceneChanged() }
            handler.postDelayed({
                val rp2 = rowPanel
                if (rp2?.isShowing() == true) {
                    runCatching {
                        rp2.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = false)
                        rp2.reposition(animated = false)
                        rp2.onSceneChanged()
                    }
                }
            }, 80L)
        }
    }
    private var rowApiActive = false
    /** API 小面板刚展开的时刻：头 320ms 的几何修正直接落位，不播 210ms 补位动画 */
    private var rowPanelShownAt = 0L
    private var rowGeomRunnable: Runnable? = null
    /** 上一次真正应用给行窗的落点：没变就不动窗，避免每 120ms 重排一次 */
    private var lastRowGeomY = -1
    private var lastRowGeomW = -1
    private val rowPanelOwner = Any()
    /** 最近一次清空的快照：撤回用，5 秒后随撤回胶囊一起过期 */
    private var lastCleared: List<IslandMessage> = emptyList()
    private var lastClearedAt = 0L
    /** 单行撤回的延时露脸：连续划几行时只保留最后一次，别叠出一排撤回胶囊 */
    private var undoShowRunnable: Runnable? = null
    /** 清空发生时所在的层：撤回后要回到这一层（1 应用层 / 2 联系人层） */
    private var lastScopeLayer = 0
    private var lastScopePkg = ""
    private var lastScopeUser = 0

    /** 大胶囊当前展示的是哪一条（点它时跳转并删这条） */
    private var shown: IslandMessage? = null

    private val handler = Handler(Looper.getMainLooper())

    /** dev-1032：root/Shizuku 下拉临时唤出 5 秒到点恢复守隐的定时器 */
    private var guardPeekExpire: Runnable? = null

    /** dev-1338：守护期只接受“收起后重新展开”的 shade 原始沿；进守护时已展开则等一次收起。 */
    private var guardShadeCanArm = true

    /** SystemUI 宿主的回执时间，用于判断要不要退回本地渲染 */
    @Volatile
    private var hostAckAt = 0L
    /** dev-1319 §19.478：9999 ACK/PONG 触发「宿主心跳自愈」刷花的节流（防窗口增删 ACK ↔ hostFlower 闭环每 3 秒一轮） */
    @Volatile
    private var lastHealRefreshAt = 0L
    private var lastHealRefreshKey = ""
    /** 宿主消息「真的画出来了」的专用回执，和心跳/存活回执分开 */
    @Volatile
    private var hostShowAckAt = 0L
    private var hostShowSeq = 0L
    @Volatile
    private var pendingHostSeq = 0L

    private var ackReceiver: BroadcastReceiver? = null

    companion object {
        /** dev-819：前台服务通知（IMPORTANCE_MIN，折叠到「其他」里，不打扰） */
        private const val FGS_ID = 0x1510
        private const val FGS_CHANNEL = "island_fgs2"

        private const val ACTION_HEAL = "com.example.dynamicislandxposed.action.HEAL"
        private const val HEAL_REQ = 0x1512
        // dev-842：冻结又回来了（诊断里上次退出=freezer，保活无障碍被关掉了）——
        // dev-840 的 20 分钟太久，改回 5 分钟自愈，被冻后尽快把前台服务重新顶上
        private const val HEAL_MS = 5 * 60 * 1000L

        @Volatile private var healAt = 0L
        @Volatile private var firstFgsAt = 0L

        /** dev-835：保活链路一眼看全 —— 无障碍挂上了没、自愈排上了没 */
        fun keepText(ctx: Context): String {
            val ago = if (healAt <= 0) -1 else
                (android.os.SystemClock.elapsedRealtime() - healAt) / 1000
            // 空窗有多长：从进程起来到前台服务真正立住，这段时间最容易被冻
            val gap = if (firstFgsAt > 0 && App.startAt > 0)
                (firstFgsAt - App.startAt) / 1000 else -1
            return "保活无障碍=${KeeperA11yService.text()} ｜ " +
                "自愈=${if (ago >= 0) "已排@${ago}s前" else "未排"} ｜ " +
                "启动→前台=${if (gap >= 0) "${gap}s" else "?"}"
        }

        @Volatile private var fgsOk = false
        @Volatile private var fgsErr: String? = null
        @Volatile private var fgsAt = 0L

        /** dev-834：前台服务到底立没立住 —— 之前 startForeground 的异常被 runCatching 吞了，等于瞎猜 */
        fun fgsText(ctx: Context): String {
            val nm = runCatching {
                ctx.getSystemService(android.app.NotificationManager::class.java)
            }.getOrNull()
            val imp = runCatching { nm?.getNotificationChannel(FGS_CHANNEL)?.importance }.getOrNull()
            val impText = when (imp) {
                null -> "未建"
                android.app.NotificationManager.IMPORTANCE_NONE -> "NONE(被关)"
                android.app.NotificationManager.IMPORTANCE_MIN -> "MIN(静默)"
                android.app.NotificationManager.IMPORTANCE_LOW -> "LOW"
                android.app.NotificationManager.IMPORTANCE_DEFAULT -> "DEFAULT"
                android.app.NotificationManager.IMPORTANCE_HIGH -> "HIGH"
                else -> "其它($imp)"
            }
            val ago = if (fgsAt <= 0) -1 else (android.os.SystemClock.elapsedRealtime() - fgsAt) / 1000
            return "前台服务=${if (fgsOk) "已立住" else "没立住"} ｜ 渠道=$impText ｜ " +
                "上次声明=${fgsErr ?: "成功"}${if (ago >= 0) "@${ago}s前" else ""}"
        }

        /** 撤回诊断一句话：弹没弹、点没点、恢复了几条（诊断页直接读它） */
        @Volatile var undoDiag: String = "还没弹过"

        internal fun stamp(): String =
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
                .format(java.util.Date())

        /** 当前活着的服务实例：Provider 直连进来的事件往它身上投 */
        @Volatile private var self: IslandOverlayService? = null

        /**
         * Provider 直连投递。宿主点一下 → binder 直接进来，绕开被系统延后的广播队列；
         * 服务没起来就返回 false，宿主那边退回广播。
         */
        fun dispatchPanelEvent(
            event: String, key: String, layer: Int, pkg: String, user: Int, sentAt: Long, via: String
        ): Boolean {
            val svc = self ?: return false
            svc.handler.post { svc.handlePanelEvent(event, key, layer, pkg, user, sentAt, via) }
            return true
        }

        /**
         * dev-854：Provider 直连进来的宿主动作 → 和广播接收器同一个入口（handleAckIntent）。
         * 服务不在（还没起/正在销毁）返回 false，宿主那边退回广播兜底。
         */
        fun dispatchHostAction(intent: Intent, callerUid: Int = -1): Boolean {
            val svc = self ?: return false
            svc.handler.post { svc.handleAckIntent(intent, callerUid) }
            return true
        }

        /** 上一次打过的模糊状态：直连/广播两条路共用，别重复刷屏 */
        @Volatile private var lastHostBigBlurText = ""

        /**
         * 宿主大胶囊回执的唯一落地口：直连（binder）和广播兜底都走这里。
         * 以前只有广播一条路，后台 App 被系统排队 ~500ms，甚至整版丢（14:10 rev=21），
         * 回执就既判不准故障，也让小面板读不到新底边。
         */
        /** 拖动中的 drag_v 每帧一条：只留起手和每 200ms 一条，别把日志区刷爆、也别每帧都写盘 */
        @Volatile private var lastDragLogAt = 0L

        /**
         * 宿主大胶囊的手势事件入口（直连和广播共用）。
         * 拖动帧只做业务分发，日志降频；其余事件照旧一条一记。
         */
        fun dispatchHostBigEvent(ctx: Context, rev: Long, row: String, event: String, via: String) {
            if (event.startsWith("blur=")) {
                IslandTapDiag.recordEvent(ctx, "BLUR", "宿主大胶囊", "HostBigCapsule", event.removePrefix("blur="))
                return
            }
            if (event.startsWith("row_exit_start:")) {
                val parts = event.split(':')
                val startAt = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                val count = parts.getOrNull(2)?.toIntOrNull() ?: 0
                val handled = self?.onHostBigRowExitStart(startAt, count) == true
                IslandTapDiag.recordEvent(
                    ctx, "BIGINJ", "宿主大胶囊", "HostBigCapsule",
                    "EVENT rev=$rev row=panel event=row_exit_start 行=$count via=$via 已执行=$handled"
                )
                return
            }
            val handled = HostBigMirror.dispatch(row, event)
            val noisy = event.startsWith("drag_v")
            val now = android.os.SystemClock.uptimeMillis()
            if (noisy && now - lastDragLogAt < 200L) return
            if (noisy) lastDragLogAt = now
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigCapsule",
                "EVENT rev=$rev row=$row event=$event 已执行=$handled via=$via"
            )
        }

        fun dispatchHostBigAck(
            ctx: Context,
            rev: Long,
            shown: Boolean,
            path: String,
            reason: String,
            frame: CarrierFrame?,
            rowCount: Int,
            blur: String,
            via: String
        ): Boolean {
            HostBigMirror.noteAck(rev, shown, reason, path)
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigCapsule",
                "ACK rev=$rev +${HostBigMirror.sinceLastSendMs()}ms shown=$shown rows=$rowCount " +
                    "path=${path.ifBlank { "none" }} frame=${frame?.short() ?: "无"} " +
                    "reason=$reason via=$via 距发快照=${HostBigMirror.sinceLastSendMs()}ms blur=$blur"
            )
            if (blur.isNotBlank() && blur != lastHostBigBlurText) {
                lastHostBigBlurText = blur
                IslandTapDiag.recordEvent(ctx, "BLUR", "宿主大胶囊", "HostBigCapsule", blur)
            }
            return true
        }
        const val ACTION_SHOW_ISLAND = "com.example.dynamicislandxposed.SHOW_ISLAND_FALLBACK"
        const val ACTION_HIDE_ISLAND = "com.example.dynamicislandxposed.HIDE_ISLAND_FALLBACK"
        /** 只收位置页预览；真实消息和收纳面板保持不动 */
        const val ACTION_HIDE_PREVIEW = "com.example.dynamicislandxposed.HIDE_PREVIEW_FALLBACK"

        /** 宿主画出消息的等待上限；到点没回执就按 UI注入→API→旧岛窗 往下落 */
        private const val HOST_SHOW_ACK_MS = 1200L

        /** 测试台：一个 kind 一步，全部走真实渲染链路，不另铺一套假窗 */
        const val ACTION_TEST_CAPSULE = "com.example.dynamicislandxposed.TEST_CAPSULE"
        const val EXTRA_TEST_KIND = "test_kind"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_PKG = "extra_pkg"
        const val EXTRA_PENDING_INTENT = "extra_pending_intent"
        const val EXTRA_Y_DP = "extra_y_dp"
        const val EXTRA_X_DP = "extra_x_dp"
        const val EXTRA_WIDTH_PERCENT = "extra_width_percent"
        const val EXTRA_DOCK_DP = "extra_dock_dp"
        const val EXTRA_DOCK_X_DP = "extra_dock_x_dp"
        const val EXTRA_DOCK_Y_DP = "extra_dock_y_dp"
        /** 半 dp（Int，值=dp×2）：0.5dp 一档 */
        const val EXTRA_DOCK_X_HALF = "extra_dock_x_half"
        const val EXTRA_DOCK_Y_HALF = "extra_dock_y_half"
        const val EXTRA_PREVIEW = "extra_preview"
        const val EXTRA_USER = "extra_user"
        const val EXTRA_NAV = "extra_nav"
        const val EXTRA_PUSH = "extra_push"
        const val EXTRA_NOTIF_KEY = "extra_notif_key"
        const val EXTRA_CODE = "extra_code"
        const val EXTRA_AVATAR = "extra_avatar"

        /** hook（system_server 侧）转发的副本：不带用户空间、key、PendingIntent */
        const val EXTRA_FROM_HOOK = "extra_from_hook"
        /** 只弹一次大胶囊，不进收纳队列（VPN / 代理这类状态通知用） */
        const val EXTRA_NO_INBOX = "extra_no_inbox"
        /** VPN / 代理状态行：和下载行同一个槽位，原地换字，不重建窗 */
        const val ACTION_VPN_STATE = "com.example.dynamicislandxposed.VPN_STATE"
        /** VPN / 代理断开：把状态行彻底收掉 */
        const val ACTION_VPN_GONE = "com.example.dynamicislandxposed.VPN_GONE"
        /** 只清收纳队列里的 VPN 残留，不隐藏当前状态行（VPN 仍连接时用） */
        const val EXTRA_VPN_KEEP_ROW = "extra_vpn_keep_row"
    }

    /**
     * dev-819：把服务升为前台。
     *
     * 原来这是个普通后台服务，Android 8+ 退到后台随时被回收，Flyme 更紧。
     * 诊断已经排除 ANR 和 OOM（堆 5MB、主线程 0 卡顿、无 trim），
     * 所以「点一下就重启」就是被当成普通后台进程清掉了。
     *
     * Android 12+ 在后台启动前台服务会抛 ForegroundServiceStartNotAllowedException，
     * 这里吞掉：能升就升，升不了至少不崩，原来怎么跑还怎么跑。
     */
    /**
     * dev-835：自愈。
     *
     * 被冻/被杀以后，进程不会自己回来 —— START_STICKY 在国产 ROM 上并不可靠。
     * 这里每 5 分钟给自己排一次唤醒，到点就把前台服务重新声明一遍并续上下一轮。
     * 用 setAndAllowWhileIdle，Doze 下也能醒。
     */
    private fun scheduleHeal() {
        runCatching {
            val am = getSystemService(android.app.AlarmManager::class.java) ?: return
            val pi = android.app.PendingIntent.getService(
                this, HEAL_REQ,
                Intent(this, IslandOverlayService::class.java).apply { action = ACTION_HEAL },
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    if (android.os.Build.VERSION.SDK_INT >= 23)
                        android.app.PendingIntent.FLAG_IMMUTABLE else 0
            )
            val at = android.os.SystemClock.elapsedRealtime() + HEAL_MS
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
            healAt = android.os.SystemClock.elapsedRealtime()
        }
    }

    /**
     * 亮屏和解锁是最需要胶囊在场的两个时刻。
     * 冻结中的进程收不到广播，但只要它被解冻了，这一次就能把前台服务和自愈链重新接上。
     */
    private fun watchScreenOn() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: android.content.Context?, i: Intent?) {
                runCatching { startForegroundSafely() }
                runCatching { scheduleHeal() }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(r, f, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(r, f)
        }
    }

    private fun startForegroundSafely() {
        val r = runCatching {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            if (nm.getNotificationChannel(FGS_CHANNEL) == null) {
                // dev-834：IMPORTANCE_MIN 的说法是「完全静默」，但在 Android 14 上
                // 一个用户看不见的前台通知，系统会当成「没有前台服务」处理，
                // 进程照样进 cached 队列 —— 然后被 freezer 冻住（诊断里 reason=13）。
                // 渠道建成之后 importance 只能由用户在系统设置里改，代码再调无效，
                // 所以直接换一个新 ID 重建，旧的留着不碍事。
                val ch = android.app.NotificationChannel(
                    FGS_CHANNEL, "后台常驻", android.app.NotificationManager.IMPORTANCE_LOW
                ).apply {
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                }
                nm.createNotificationChannel(ch)
            }
            val n = android.app.Notification.Builder(this, FGS_CHANNEL)
                .setSmallIcon(R.drawable.ic_island)
                .setContentTitle("气泡胶囊")
                .setContentText("胶囊与花朵正在后台显示")
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(android.app.Notification.PRIORITY_LOW)
                .build()
            startForeground(FGS_ID, n)
        }
        fgsOk = r.isSuccess
        fgsErr = r.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
        fgsAt = android.os.SystemClock.elapsedRealtime()
        // dev-837：fgsAt 每次自愈都会刷新，拿它算「启动→前台」等于算成进程存活时长。
        // 真正的空窗只能看第一次声明。
        if (fgsOk && firstFgsAt == 0L) firstFgsAt = fgsAt
        runCatching {
            IslandTapDiag.recordEvent(
                this, "FGS", "前台服务", "App",
                "ok=$fgsOk err=${fgsErr ?: "无"}"
            )
        }
    }

    /**
     * dev-834：任务被划掉时把自己拉回来。
     *
     * 这个进程一旦不再持有前台服务，就会掉进 cached 队列，
     * 接着被系统 freeze（诊断里那条 reason=13 就是它），胶囊和花一起消失。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        runCatching {
            val i = Intent(this, IslandOverlayService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i)
            else startService(i)
        }
    }

    override fun onCreate() {
        self = this
        // dev-835：先排一次自愈，再谈别的 —— 万一下面某步抛异常，至少还有人兜底
        runCatching { scheduleHeal() }
        runCatching { watchScreenOn() }
        // dev-819：先把自己变成前台服务再干别的。
        // 顺序很重要 —— 系统给的 5 秒窗口是从服务被拉起时算的，
        // 中间那些初始化（崩溃记录、探针、计时器接线）随便哪一步慢一点都可能超时。
        startForegroundSafely()
        runCatching {
            val on = IslandPrefs.load(this).hostBigInject
            IslandTapDiag.recordEvent(
                this, "SELF", "注入自检", "IslandOverlayService",
                "开关=${if (on) "开" else "关"} 宿主=${if (hostPanelAvailable()) "可用" else "未就绪"} " +
                    "画法=${if (on) "宿主" else "API自绘"} 回落=API"
            )
        }
        CrashLog.install(this)
        CapsuleOverlapProbe.install(this)
        LiveReserve.observe(liveReserveHook)
        // dev-1032：横屏/全屏守护期间默认仍守隐；仅 root/Shizuku 可用时，
        // 下拉状态栏允许临时唤出胶囊盒 5 秒，自动消息弹出/视频 30% 规则不变。
        LiveReserve.onPullWindowArmed = {
            runCatching {
                if (GameGuard.isSuppressed()) {
                    IslandTapDiag.recordEvent(
                        this, "FLOWER", "花", "LiveReserve",
                        "守护中状态栏下拉：由 onTopPulledChanged 按 root/Shizuku 决定是否临时唤出"
                    )
                }
            }
        }
        LiveReserve.onTopPulledChanged = { pulled, staleHeartbeatRise ->
            handler.post {
                runCatching {
                    if (!GameGuard.isSuppressed()) {
                        DockBus.reflowForStatusBar()
                    } else if (pulled) {
                        if (staleHeartbeatRise) {
                            PullDiag.event(
                                "App", "GuardPull",
                                "ignore=stale-sb-heartbeat guard=1",
                                dedupeMs = 200L
                            )
                            return@runCatching
                        }
                        PullDiag.event(
                            "App", "GuardPull",
                            "src=top-edge pulled=1 guard=1 priv=${GameGuard.privilegedPullAvailable()} → armRootPeek",
                            dedupeMs = 80L
                        )
                        if (GameGuard.privilegedPullAvailable()) {
                            armGuardRootPeek("top-edge")
                        } else {
                            IslandTapDiag.recordEvent(
                                this, "GUARD", "守护临时唤出", "LiveReserve",
                                "守护中状态栏下拉：root/Shizuku 不可用，花保持隐藏"
                            )
                        }
                    } else {
                        PullDiag.event(
                            "App", "GuardPull",
                            "pulled=0 guard=1 keep hidden",
                            dedupeMs = 80L
                        )
                    }
                }
            }
        }
        // dev-1338：游戏内 sb/top 常驻不翻沿时，用 ty2040/shade 原始 false→true 作为真实下拉沿。
        LiveReserve.onShadeRawChanged = { open ->
            handler.post {
                runCatching {
                    if (!open) {
                        guardShadeCanArm = true
                        return@runCatching
                    }
                    if (!GameGuard.isSuppressed() || !guardShadeCanArm) return@runCatching
                    guardShadeCanArm = false
                    PullDiag.event(
                        "App", "GuardPull",
                        "src=shade-edge shade=1 guard=1 priv=${GameGuard.privilegedPullAvailable()} → armRootPeek",
                        dedupeMs = 80L
                    )
                    if (GameGuard.privilegedPullAvailable()) {
                        armGuardRootPeek("shade-edge")
                    } else {
                        IslandTapDiag.recordEvent(
                            this, "GUARD", "守护临时唤出", "LiveReserve",
                            "守护中顶部下拉窗展开：root/Shizuku 不可用，花保持隐藏"
                        )
                    }
                }
            }
        }
        // dev-1341：轻拉状态栏（主 SystemUI showTransient statusBars）→ 守护 rootPeek。
        // 不限横竖屏，也不额外要求 App 自判游戏；host/external/视频等守护态统一以
        // GameGuard.isSuppressed() 为准。appGame/land 仅保留在诊断日志中。
        LiveReserve.onTransientStatusBarEdge = { seq ->
            handler.post {
                runCatching {
                    val inGuard = GameGuard.isSuppressed()
                    val appGame = GameGuard.appGameActive()
                    val land = GameGuard.isLandscape(this)
                    val priv = GameGuard.privilegedPullAvailable()
                    PullDiag.event(
                        "App", "TransientGate",
                        "seq=$seq guard=${if (inGuard) "1" else "0"} appGame=${if (appGame) "1" else "0"} " +
                            "land=${if (land) "1" else "0"} priv=${if (priv) "1" else "0"} " +
                            "allow=${if (inGuard && priv) "1" else "0"}",
                        dedupeMs = 80L,
                        key = "trGate:$seq"
                    )
                    if (!inGuard) return@runCatching
                    if (priv) {
                        PullDiag.event(
                            "App", "GuardPull",
                            "src=transient-edge seq=$seq guard=1 appGame=${if (appGame) "1" else "0"} " +
                                "land=${if (land) "1" else "0"} → armRootPeek",
                            dedupeMs = 80L
                        )
                        armGuardRootPeek("transient-edge")
                    } else {
                        IslandTapDiag.recordEvent(
                            this, "GUARD", "守护临时唤出", "LiveReserve",
                            "守护中轻拉状态栏：root/Shizuku 不可用，花保持隐藏"
                        )
                    }
                }
            }
        }
        // dev-1299：面板下拉 / 实况展开 → 所有展开的大小胶囊立即右出退场（花/胶囊盒不动）
        LiveReserve.onShadeExpandedChanged = { open ->
            handler.post { runCatching { onInterruptPanelExpanded(open) } }
        }
        LiveReserve.onLiveExpandedChanged = { open ->
            handler.post { runCatching { onInterruptLiveExpanded(open) } }
        }
        super.onCreate()
        registerAckReceiver()
        // 计时到点后主动通知宿主，保证消息胶囊和音乐岛同一帧收起
        CapsuleCountdown.fireRelay = {
            // 通话这类常驻行还在时，App 大面板不会整块收；这时绝不能通知宿主把
            // 小面板一起收掉（16:46:45 日志：TIMER 一响，宿主面板先没了，大面板
            // 还留着通话/音乐，后面只能靠 PAUSE 重新计时，屏上少了一整块）。
            val bigPanel = BigCapsulePanelHost.peek()
            if (bigPanel?.holdsAutoCollapse() == true) {
                IslandTapDiag.recordEvent(
                    this, "TIMER", "整组", "CapsuleCountdown",
                    "常驻行仍在，跳过宿主整组收"
                )
            } else {
                IslandTapDiag.recordEvent(
                    this, "TIMER", "整组", "CapsuleCountdown",
                    "到点通知宿主一起收"
                )
                IslandBridge.capsuleTimer(
                    this, IslandBridge.CAPSULE_EVENT_COLLAPSE, CapsuleSwipe.AUTO_COLLAPSE_MS, true
                )
            }
        }
        CapsuleCountdown.closeVisible = {
            closeVisibleCarriers("到点兜底")
        }
        island = IslandView(this, systemWindow = false)
        FlowerCarrier.bindIsland(island)
        runCatching { ConfigWatch.observe(this, rowPanelConfigHook) }
        // 日志自报家门：所有测包 versionCode 都是 337，光看日志分不清装的是哪一版
        EntryQueue.ctx = applicationContext
        IslandTapDiag.recordEvent(
            this, "BUILD", "版本", "App",
            "测${BuildConfig.VERSION_CODE} / dev-${BuildConfig.VERSION_CODE} / vc${BuildConfig.VERSION_CODE}"
        )
        IslandInbox.restore(this)
        CapsuleSwipe.animationsEnabled = IslandPrefs.animationsEnabled(this)
        IslandTapDiag.recordEvent(
            this, "RESTORE", "收纳队列", "App",
            "进程启动恢复 ${IslandInbox.size} 条旧消息（不代表新弹窗）"
        )
        // 服务一起来就把位置/花朵配置推一次：宿主那边可能刚重启，手里是默认值
        IslandBridge.updateConfig(this, IslandPrefs.load(this))

        DockBus.onMediaLayoutChanged = {
            val p = panel
            val rp = rowPanel
            if (rp?.isShowing() == true) {
                // 大胶囊入场时 holdPanelYield 会挡住“小胶囊让位”，但不能连面板自己的
                // 重新落位一起挡掉：否则面板永远停在大胶囊下面，计时到了直接消失。
                rp.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = false)
                rp.reposition(animated = true)
                scheduleRowPanelGeometry()
                if (!DockBus.holdPanelYield) placeCapsuleBelowPanel()
            } else if (DockBus.holdPanelYield) {
                // 大胶囊还在入场：先别让列表下移，等它落位后再走“下移 → 新增小胶囊”
                if (::island.isInitialized) island.repositionForMedia()
            } else if (p?.isShowing() == true && !p.isHiding()) {
                // 面板 + 新消息胶囊同屏时，消息胶囊要跟着面板底边走，不能回到固定 y
                p.reposition(animated = true)
                placeCapsuleBelowPanel()
            } else if (p?.isShowing() != true) {
                if (::island.isInitialized) island.repositionForMedia()
            }
            // 音乐岛在 App、宿主消息胶囊在 SystemUI：把展开态广播过去一起让位
            IslandBridge.mediaLayout(this, DockBus.mediaExpanded)
            // 宿主面板读不到 App 的 DockBus：大胶囊出现/长高/收起后，必须由 App 把新的落点推过去，
            // 否则面板永远停在第一次 show 时的 y（压住大胶囊 / 大胶囊走了也不上移）。
            syncHostPanelGeometry()
            // 大胶囊刚收（高/底清零）：宿主承载撤离比 App 晚几拍，这一拍拿到的还是旧底边，
            // 面板会被钉在原地（17:25:05 划走唯一一行，小面板停在 351 不上移）。
            // 等承载真的撤了再补两次，App 这边已经知道「没有大胶囊了」。
            if (DockBus.bigPanelHeightDp <= 0 && DockBus.bigPanelBottomPx <= 0) {
                handler.postDelayed({ runCatching { syncHostPanelGeometry() } }, 160L)
                handler.postDelayed({ runCatching { syncHostPanelGeometry() } }, 360L)
            }
        }

        DockBus.onSmallPanelIdle = {
            val bp = BigCapsulePanelHost.peek()
            if (bp?.hasPendingEnter() == true) {
                when {
                    rowPanel?.isShowing() == true -> rowPanel?.reposition(animated = true) {
                        bp.startDeferredEnter()
                    }
                    panel?.isShowing() == true -> panel?.reposition(animated = true) {
                        bp.startDeferredEnter()
                    }
                    else -> bp.startDeferredEnter()
                }
            }
        }

        // 新消息那条路是"大胶囊先停在屏外、等面板让位再放行"，靠回调放行；
        // 回调没回来的话胶囊会一直冻在屏外 —— 闸门超时就让 CapsuleEntry 兜。
        CapsuleEntry.onDeferTimeout = {
            IslandTapDiag.recordEvent(
                this, "ENTRY", "入场闸门", "CapsuleEntry", "deferEnter 超时，替它放行大胶囊"
            )
            runCatching { BigCapsulePanelHost.peek()?.startDeferredEnter() }
        }
        DockBus.onBigPanelClosed = {
            closeSmallCarriers("大面板收起")
            // App 大面板收起也要把宿主那条大胶囊一起收：两边现在共用同一条
            // 生命周期，不能只收 App 小面板、让宿主单条还挂在屏上。
            // 宿主发来的 CLOSE 已在收自己那一份，不能再回发；抑制窗口盖住 230ms 退场回调。
            if (!hostEchoSuppressed()) {
                runCatching { IslandBridge.hideCapsule(this) }
            }
        }
        DockBus.onPanelClosed = {
            // 面板一收，入场时间轴上还没跑的那几步立刻作废：否则会对着已经关掉的窗继续入场
            CapsuleEntry.cancel("小面板收起")
            if (::island.isInitialized) island.repositionForReserve()
        }

        // 点音乐盘（队列里没有消息）时也要能把音乐岛展开回来
        DockBus.onMediaTapFallback = {
            IslandTapDiag.record(this, "点音乐盘→展开音乐岛")
            runCatching { IslandNotificationListener.ensureMediaVisible() }
                .onFailure { IslandTapDiag.record(this, "展开音乐岛失败：${it.javaClass.simpleName}") }
        }
        // 点花唯一入口：不论有没有消息、有没有音乐，都是「把胶囊弹出来」。
        // 弹哪一层、要不要顺带展开播放器，由 openPanelFromFlower 自己按真实状态定；
        // 这里既不再按形态分支，也不会为了弹胶囊把这朵盘收掉。
        DockBus.onTap = { openPanelFromFlower() }
        island.onFlowerTap = { openPanelFromFlower() }
        island.onCapsuleTap = { onBigCapsuleTap() }
        island.onFlowerSwipe = {
            IslandTapDiag.record(this, "花上滑删：清空收纳")
            cancelSourceNotificationsNow("花上滑删")
            IslandInbox.wipe(this)
            FlowerCarrier.refresh(this, "花上滑清空收纳")
        }

        island.onDismissed = {
            // 左右划走大胶囊 = 用户销毁这些消息：原通知一起撤
            cancelSourceNotificationsNow("大胶囊划走")
            IslandInbox.wipe(this)
            // 钉住的验证码可能还在队列里，角标要按剩下的条数走，不能一律清零
            val left = IslandInbox.size
            island.setBadge(left)
            DockBus.setBadge(left)
            panel?.hide()
        }

        // 进程重建后如果队列里还有消息，先用新的统一大胶囊弹一下再收进花朵。
        // 宿主已接管时绝不能再走 App 本地旧窗：那扇窗不知道宿主小面板的落点，
        // 会直接压在小面板第一行上。
        IslandInbox.current()?.let { message ->
            if (IslandPrefs.hostInjected(this)) {
                IslandTapDiag.recordEvent(
                    this, "RESTORE", "大胶囊", "App",
                    "宿主已接管，跳过旧岛窗恢复预览 pkg=${message.pkg}"
                )
            } else if (!showBigMessage(message)) {
                showMessage(message, preview = false)
            }
        }

        // 进程被重装 / 被系统杀掉再起来时，收纳队列是从磁盘恢复的（诊断里那 16 条），
        // 但「花」没有任何东西去建 —— 以前只有新消息到达或音乐收起才会 dock，
        // 于是「有消息收纳、没有胶囊盒」。这里进程一起来就把花按队列落回去
        // （大胶囊正在弹的时候先不落，收起那条路会自己接上）。
        handler.postDelayed({
            if (BigCapsulePanelHost.peek()?.hasWindow() != true) syncHostFlower()
        }, 500L)
        startFlowerWatchdog()
        startAppGuardLoop()
    }

    /**
     * 花的看门狗：队列里有消息（或播放器收在花里），但屏上确实没有那朵 —— 补一次。
     *
     * 管的是三种「花自己没了」：
     *  - 进程重启后没人触发 dock（有消息没胶囊盒）；
     *  - 转屏 / 分屏 / 折叠展开后窗口被系统收掉，配置回调只负责重排已有那扇窗；
     *  - 撤窗与重建之间被打断（计时、展开层让位、设置切换），标志位回不来。
     * 判定故意写得保守：只要有展开层 / 预览 / 抑制态，一律不动，避免和它们抢窗口。
     */
    /**
     * dev-1032：root/Shizuku 可用且守护命中时，下拉状态栏临时唤出胶囊盒 5 秒。
     * 只在本地 GameGuard 与宿主 GameGuard 各开一个 5 秒展示窗口，不改 isSuppressed()。
     */
    private fun armGuardRootPeek(src: String = "top-edge") {
        // dev-1334：sbVis 跨进程抖动会在几百毫秒内反复产生假边沿。已有有效 peek 窗口时，
        // 不重复续期、不重复刷 Carrier/宿主；真正收起后再次下拉形成的新 false→true 仍会重新 arm。
        if (GameGuard.rootPeekActive()) {
            val leftMs = (GameGuard.rootPeekRemainingMs()).coerceAtLeast(0L)
            PullDiag.event(
                "App", "RootPeek",
                "coalesce src=$src left=${leftMs}ms top=${if (LiveReserve.topPulled()) "1" else "0"} " +
                    "guard=${if (GameGuard.isSuppressed()) "1" else "0"}",
                dedupeMs = 500L,
                key = "root-peek-coalesce:$src"
            )
            return
        }
        val ms = 5000L
        GameGuard.armRootPeek(ms)
        PullDiag.event(
            "App", "RootPeek",
            "arm src=$src ${ms}ms top=${if (LiveReserve.topPulled()) "1" else "0"} " +
                "guard=${if (GameGuard.isSuppressed()) "1" else "0"}",
            dedupeMs = 80L
        )
        runCatching { IslandBridge.guardPeek(this, ms) }
        guardPeekExpire?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            guardPeekExpire = null
            val active = GameGuard.rootPeekActive()
            PullDiag.event(
                "App", "RootPeek",
                "expire active=$active top=${if (LiveReserve.topPulled()) "1" else "0"} " +
                    "guard=${if (GameGuard.isSuppressed()) "1" else "0"}",
                dedupeMs = 80L
            )
            if (!active) {
                runCatching { FlowerCarrier.refresh(this, "root守护临时唤出到期") }
                IslandTapDiag.recordEvent(
                    this, "GUARD", "守护临时唤出", "LiveReserve",
                    "临时唤出 5 秒到点，恢复守隐"
                )
            }
        }
        guardPeekExpire = r
        handler.postDelayed(r, ms + 120L)
        runCatching { FlowerCarrier.refresh(this, "root守护下拉临时唤出") }
        IslandTapDiag.recordEvent(
            this, "GUARD", "守护临时唤出", "LiveReserve",
            "root/Shizuku 可用：下拉状态栏临时唤出胶囊盒 5 秒（自动消息规则不变）"
        )
    }

    /** dev-1338：守护进入/重入时，不把已经展开的 shade 当成新下拉；等一次收起后再接受展开沿。 */
    private fun resetGuardPullBaseline(src: String) {
        val rawOpen = LiveReserve.isShadeRawOpen()
        guardShadeCanArm = !rawOpen
        PullDiag.event(
            "App", "GuardArmBase",
            "src=$src canArm=${if (guardShadeCanArm) "1" else "0"} raw=${if (rawOpen) "1" else "0"}",
            dedupeMs = 200L
        )
    }

    private var flowerWatchdog: Runnable? = null

    private fun startFlowerWatchdog() {
        if (flowerWatchdog != null) return
        val r = object : Runnable {
            override fun run() {
                runCatching {
                    // 先自愈「花在屏上但不可点」：看门狗原来只看"在不在屏上"，
                    // 花带 NOT_TOUCHABLE 躺着的时候它认为一切正常，点什么都没反应。
                    DockBus.ensureFlowerTouchable()
                    // 花体检：窗在但被状态栏压住 / alpha 掉了 / 没挂住，写一条链路说明白
                    DockBus.ensureFlowerVisible()
                    // dev-977：同窗守隐——窗存在但守隐时不算在屏；只要不是大胶囊占屏且有内容，窗就该在（可能守隐）。
                    val capsuleOn = BigCapsulePanelHost.peek()?.hasWindow() == true
                    val content = (IslandInbox.size > 0 || DockBus.mediaDocked || DockBus.musicLive)
                    val allowShow = !GameGuard.isSuppressed() || GameGuard.rootPeekActive()
                    val hostVisible = IslandPrefs.hostFlowerVisible(this@IslandOverlayService)
                    val islandShowing = (::island.isInitialized && island.showsFlower())
                    val anyWindow = hostVisible || DockBus.hasOwnWindow() ||
                        FlowerCarrier.isVisible(FlowerCarrier.KIND_ISLAND) || islandShowing
                    val visibleOnScreen = hostVisible || DockBus.hasVisibleWindow() ||
                        FlowerCarrier.isVisible(FlowerCarrier.KIND_ISLAND) || islandShowing
                    if (!capsuleOn && content && !DockBus.isPreviewHolding()) {
                        if (!anyWindow) {
                            if (DockBus.isSuppressed()) DockBus.setSuppressed(false)
                            IslandTapDiag.recordEvent(
                                this@IslandOverlayService, "RESTORE", "花看门狗", "App",
                                "应有花但屏上没有，重新落位/建窗 角标=${IslandInbox.size} 收花=${DockBus.mediaDocked} 在播=${DockBus.musicLive}"
                            )
                            syncHostFlower()
                        } else if (allowShow && !visibleOnScreen) {
                            if (DockBus.isSuppressed()) DockBus.setSuppressed(false)
                            if (DockBus.hasOwnWindow()) {
                                DockBus.applyGuardVisibility()
                            } else {
                                IslandTapDiag.recordEvent(
                                    this@IslandOverlayService, "RESTORE", "花看门狗", "App",
                                    "应有花但屏上没有，重新落位 角标=${IslandInbox.size} 收花=${DockBus.mediaDocked} 在播=${DockBus.musicLive}"
                                )
                                syncHostFlower()
                            }
                        } else if (!allowShow && DockBus.hasOwnWindow() && !DockBus.isGuardHidden()) {
                            DockBus.applyGuardVisibility()
                        }
                    }
                }
                handler.postDelayed(this, 2500L)
            }
        }
        flowerWatchdog = r
        handler.postDelayed(r, 2500L)
    }

    // ---------------------------------------------------------------- dev-961 App 自判兜底

    /**
     * 宿主信号没到时 App 自己判「横屏看视频」。
     *
     * 判据（零新权限，用的都是已有能力）：
     *   · 屏幕旋转角 90/270（GameGuard.isLandscape）
     *   · 通知使用权拿到的 MediaSession 里，有名单内视频 App 的会话在 PLAYING/BUFFERING/CONNECTING
     * 命中 → GameGuard.evaluateAppVideo 置 appVideo（和宿主广播的 external 同为 OR 的一路），
     * 进入时做和宿主 ACTION_GAME_SUPPRESS 同一套收起；退出（含 1.6s 防抖）后刷一次花恢复。
     * 只兜「视频」这一路；游戏仍靠宿主判定。
     */
    private var appGuardLoop: Runnable? = null



    private fun startAppGuardLoop() {
        if (appGuardLoop != null) return
        val r = object : Runnable {
            override fun run() {
                runCatching { appGuardTick() }
                handler.postDelayed(this, 1000L)
            }
        }
        appGuardLoop = r
        handler.postDelayed(r, 1200L)
    }

    private fun appGuardTick() {
        val now = android.os.SystemClock.elapsedRealtime()
        val pkg = if (GameGuard.videoEnabled(this) && GameGuard.isLandscape(this)) {
            IslandNotificationListener.playingVideoSessionPackage(this)
        } else null
        val wasSuppressed = GameGuard.isSuppressed()
        val wasAppGame = GameGuard.appGameActive()
        GameGuard.evaluateAppVideo(now, pkg)
        // dev-1006：App 侧也自判游戏（宿主旧 dev-962 抓不到 QQ 飞车前台）
        runCatching { GameGuard.setWhitelist(IslandPrefs.gameWhitelistAll(this)) }
        val winPkg = A11yWindows.appWindowPkg
        val evtPkg = A11yWindows.lastEventPkg
        val fgPkg = winPkg.ifEmpty { evtPkg }
        val fgCls = if (winPkg.isNotEmpty()) "" else A11yWindows.lastEventCls
        // 横屏 + 拿不到包名/标题的满屏应用窗（游戏 SurfaceView 常见）→ 当游戏兜底
        val unknownLandscape = A11yWindows.appWindowId > 0 && winPkg.isEmpty() &&
            A11yWindows.appWindowTitle.isEmpty() && GameGuard.isLandscape(this)
        val panelGestureActive = GameGuard.rootPeekActive() ||
            LiveReserve.guardPanelGestureActive(now)
        val deferPanelExit = panelGestureActive && GameGuard.isPanelOverlayPackage(fgPkg)
        GameGuard.evaluateAppGame(
            this, now, fgPkg, fgCls, unknownLandscape,
            deferPanelOverlayExit = deferPanelExit
        )
        val nowSuppressed = GameGuard.isSuppressed()
        if (!wasAppGame && GameGuard.appGameActive() && wasSuppressed && nowSuppressed) {
            // dev-1336：external/host 已让整体守护保持时，App 自判游戏 false→true 不会走下方进入边沿；
            // 只补一条基线，确认重入时 sb/top/几何是否陈旧，不触发收起、rootPeek 或刷新。
            resetGuardPullBaseline("app-reeval")
            PullDiag.event(
                "App", "GuardBase",
                "src=app-reeval r=${GameGuard.report.take(48)} " +
                    "peek=${if (GameGuard.rootPeekActive()) "1" else "0"} " +
                    "rem=${GameGuard.rootPeekRemainingMs()} ${LiveReserve.pullBaselineText()}",
                dedupeMs = 500L
            )
        }
        if (wasSuppressed == nowSuppressed) return
        if (nowSuppressed) {
            resetGuardPullBaseline("app-enter")
            PullDiag.event(
                "App", "GuardBase",
                "src=app r=${GameGuard.report.take(48)} " +
                    "peek=${if (GameGuard.rootPeekActive()) "1" else "0"} " +
                    "rem=${GameGuard.rootPeekRemainingMs()} ${LiveReserve.pullBaselineText()}",
                dedupeMs = 100L
            )
            // 和宿主 ACTION_GAME_SUPPRESS enter 分支同一套动作
            runCatching { island.hide() }
            panel?.let { runCatching { it.hide("横屏游戏") } }
            runCatching { BigCapsulePanelHost.peek()?.hide() }
            controlPanel?.let { runCatching { it.hide() } }
            IslandTapDiag.recordEvent(
                this, "GUARD", "横屏守护", "GameGuard",
                "App自判 进入：${GameGuard.report} → 整套收起（新消息按 30% 弹；守护期间花常隐）"
            )
            runCatching { FlowerCarrier.refresh(this, "进入横屏守护(App自判)") }
        } else {
            IslandTapDiag.recordEvent(
                this, "GUARD", "横屏守护", "GameGuard",
                "App自判 退出：${GameGuard.report} → 恢复"
            )
            runCatching { FlowerCarrier.refresh(this, "退出横屏守护(App自判)") }
        }
    }

    // ---------------------------------------------------------------- 收纳面板

    /** 1=应用层 2=联系人层；有新消息时按这一层原地重建，不关面板 */
    private var panelMode = 0
    private var panelPkg = ""
    private var panelUser = 0
    private var pendingRefresh = false

    private var lastPanelOpenAt = 0L
    /** 同一朵花的同一次点击会同时走 broadcast 和 startService，用 tapAt 去重 */
    private var lastFlowerTapAt = 0L

    /**
     * 撤掉 App 自己那扇窗口。
     * 宿主接管时必须整窗撤掉：让它在本地缩成花的话，屏幕上会多出一朵「残影小花」
     * （还会按 App 自己那份配置往另一个位置跑一下，看起来像来回窜）。
     */
    private fun abandonLocalWindow() {
        if (IslandPrefs.hostInjected(this)) island.dismissQuietly() else island.hide()
    }

    /** 展开层（大胶囊 / 小面板 / 宿主面板）是不是还在屏上 */
    private fun expandedAnywhere(): Boolean {
        val big = BigCapsulePanelHost.peek()?.hasWindow() == true
        val rowApi = rowApiActive || rowPanel?.isShowing() == true
        val inbox = panel?.isShowing() == true
        return big || rowApi || inbox || hostPanelActive
    }

    private var flowerHold: Runnable? = null

    /**
     * 展开胶囊期间让花让位。
     * 「正在放歌 + 有消息」时花是两个理由同时成立（mediaDocked 与 badge），
     * 以前谁都不撤它，展开的胶囊和花就在屏上叠着；
     * 这里统一把 DockBus 那扇花窗收起，等所有展开层都收干净了再按原状态落回去。
     */
    private fun holdFlowerWhileExpanded() {
        // 口径（dev-210）：花不隐藏。它是胶囊的入口，胶囊叠在它上面就行，
        // 不再为了「别叠着」把花压住——那样收胶囊时入口会空一拍。
        if (true) return
        if (!DockBus.hasOwnWindow()) return   // 岛窗承载：那边自己会收，不归这里管
        DockBus.setSuppressed(true)
        if (flowerHold != null) return
        val deadline = android.os.SystemClock.uptimeMillis() + 20_000L   // 兜底：最迟 20 秒一定把花放回来
        val r = object : Runnable {
            override fun run() {
                if (expandedAnywhere() && android.os.SystemClock.uptimeMillis() < deadline) {
                    handler.postDelayed(this, 180L)
                    return
                }
                flowerHold = null
                IslandTapDiag.recordEvent(
                    this@IslandOverlayService, "FLOWER", "花窗", "App",
                    "展开层已收，花重新落位 badge=${IslandInbox.size} media=${DockBus.mediaDocked}"
                )
                DockBus.setSuppressed(false)
            }
        }
        flowerHold = r
        handler.postDelayed(r, 180L)
    }

    private fun openPanelFromFlower(
        tapAt: Long = android.os.SystemClock.uptimeMillis(),
        durationMs: Long = IslandPrefs.load(this).mediaCollapseMs
    ) {
        // 广播和 startService 两条路都会进来，去抖避免面板连开两次
        val now = android.os.SystemClock.elapsedRealtime()
        // 同一次点花可能被广播 + startService 各送一次，媒体同 tapAt；按 tapAt 去重，
        // 只放大 280ms 的 lastPanelOpenAt 挡不住 500ms 后才到的重复 startService。
        if (tapAt > 0L && kotlin.math.abs(tapAt - lastFlowerTapAt) < 700L) {
            IslandTapDiag.recordEvent(
                this, "CLICK", "花", "App",
                "点花被去重丢弃（距上次 ${kotlin.math.abs(tapAt - lastFlowerTapAt)}ms，阈值 700ms）"
            )
            return
        }
        if (tapAt > 0L) lastFlowerTapAt = tapAt
        if (now - lastPanelOpenAt < 280L) {
            IslandTapDiag.recordEvent(
                this, "CLICK", "花", "App",
                "点花被 280ms 去抖丢弃（距上次 ${now - lastPanelOpenAt}ms）"
            )
            return
        }
        lastPanelOpenAt = now
        // 用户自己点的：允许把收起的下载行挂回来（新消息自动弹不算）
        DockBus.userOpenAt = android.os.SystemClock.uptimeMillis()
        // 同进程给大胶囊退场用：面板是这次点花之后才开的，别让正在退场的那一次收起把它带走
        DockBus.lastPanelOpenAt = android.os.SystemClock.uptimeMillis()
        // 和宿主用同一个点花时间戳：面板/消息胶囊和音乐岛都排到同一截止时间
        CapsuleCountdown.beginSession(tapAt + durationMs, tapAt + 1500L)
        IslandTapDiag.record(this, "收到开花请求")
        IslandTapDiag.recordEvent(
            this, "CLICK", "花", "App",
            "打开小胶囊面板 队列=${IslandInbox.size} 会话截止=${tapAt + durationMs}"
        )
        // dev-899：点花后先按最新快照把界面明暗刷出来，再开始建行，行从一开始就是正确字色
        runCatching { ToneSignal.prefetchNow(this) }
        val hasMessages = IslandInbox.size > 0
        // 大胶囊这一步到底有没有内容：没有的话小面板不该等它（否则空等 360ms）
        var bigEntered = false
        // 一条时间轴，从上到下：先上面那枚大胶囊（音乐岛 / 最新消息）左入，
        // 再下面的小面板下移展开。以前两边各自起跑、同时从右边滑进来，
        // 谁压谁全看时序，看着就是一坨。现在节奏、顺序、作废都归 CapsuleEntry 管。
        CapsuleEntry.play(
            this,
            if (hasMessages) "点花展开（带消息）" else "点花展开（只音乐）",
            // 第一步不等：小面板的建窗立刻并行开始（建窗有 ~300ms 成本），
            // 行的左入由 panelEntryDelayMs 压到"大胶囊落定那一刻"，中间不留空拍。
            CapsuleEntry.Step(
                "大胶囊左入", 0L,
                // 这一步只负责建窗：真正起跑要等收批（32ms 起步，08:30 实测 223ms）。
                // 不等就会走到下一步 —— 小面板 15.581 先飞、大胶囊 15.736 才飞，
                // 整条流水从下往上。等 entering 起来再放行，顺序才是自上而下。
                waitFor = { DockBus.bigCapsuleEntering || !DockBus.bigCapsuleEnterQueued }
            ) {
                val t0 = android.os.SystemClock.elapsedRealtime()
                val mediaShown = runCatching { IslandNotificationListener.ensureMediaVisible() }
                    .getOrDefault(false)
                val cost = android.os.SystemClock.elapsedRealtime() - t0
                IslandTapDiag.record(
                    this,
                    if (mediaShown) "点花→已展开播放器（${cost}ms）"
                    else "点花→没东西可展开（队列 ${IslandInbox.size} 条、也没有播放器会话，${cost}ms）"
                )
                IslandTapDiag.recordEvent(
                    this, "SHOW", "音乐盘", "CapsuleEntry",
                    if (mediaShown) "点花→已展开播放器（${cost}ms）"
                    else "点花→未展开播放器（队列 ${IslandInbox.size} 条 ${cost}ms）"
                )
                if (!hasMessages && IslandInbox.size == 0 && !mediaShown) {
                    // 什么都开不出来时别把花也撤了：花在至少说明这里还有入口，
                    // 「点一下花就消失」比「点了没反应」更让人以为坏了
                    island.setBadge(0)
                    DockBus.setBadge(0)
                }
                // 没有大胶囊这一步就是空的：立刻跳下一步，别给面板凭空加 300ms
                bigEntered = mediaShown
                // 用户主动点的：下载行如果被收起了，这一步挂回来（窗已存在时也走这条）
                runCatching {
                    // 窗已经被整组收掉时 peek() 是 null，以前这一句就什么也没做，
                    // 点花自然看不到被收起的下载/VPN 行。这里拿同一份进程级实例兜底。
                    (BigCapsulePanelHost.peek() ?: BigCapsulePanelHost.obtain(this))
                        .restoreDownloadForUser()
                }
                mediaShown
            },
            CapsuleEntry.Step("小面板逐行左入", CapsuleEntry.ENTER_MS) {
                if (!hasMessages) return@Step false
                // 上面真有东西才对齐它的落定时刻；没有就立刻起跑
                // 统一间隔：大胶囊 N 颗按 0/90/… 起跑，小面板第一条接在第 N*90，
                // 正好压在最后一颗后面 90ms。大胶囊已起跑时这里算的是「还差多少毫秒」；
                // 这轮没有大胶囊就是 0，面板立刻走。
                val bigNow = bigEntered || DockBus.bigCapsuleEntering
                DockBus.panelEntryDelayMs = if (bigNow) {
                    DockBus.bigEnterLeadMs().coerceAtLeast(CapsuleEntry.ENTRY_STEP_MS)
                } else 0L
                // 应用盘和音乐盘一个待遇：展开期间不撤，留在屏上。
                // 以前这里一句 abandonLocalWindow()，点一下花就没了，面板关掉才由看门狗补回来，
                // 看起来像「点一下花就消失了」。音乐盘之所以一直在，是因为它画在胶囊自己那一行里。
                IslandTapDiag.recordEvent(
                    this, "FLOWER", "花", "App",
                    "展开期间保留 承载=${if (DockBus.hasOwnWindow()) "App窗" else "岛窗"} badge=${IslandInbox.size}"
                )
                when {
                    hostPanelAvailable() -> {
                        if (!showAppPanelPreferred()) {
                            val p = panel ?: InboxPanelView(this).also { panel = it }
                            IslandTapDiag.recordEvent(this, "FALLBACK", "小面板", "InboxPanel", "宿主/API 都没起来")
                            showAppLayer(p)
                            p.bindSharedTimer()
                            if (p.isShowing()) {
                                CapsuleCountdown.showPanel(p, { p.hide("计时") }, durationMs)
                            }
                        }
                    }
                    useApiPanel() -> {
                        // API 版：不注入、不广播，App 自己一行一窗，每扇窗用公开接口糊
                        if (showAppLayerApi()) {
                            IslandTapDiag.record(this, "面板走公开 API groups=${IslandInbox.appGroups().size}")
                        } else {
                            // API 没起来（悬浮窗权限被撤 / 加窗被拒 / 组同时被删光）：
                            // 以前这里一个 else 都没有，点花就是纯静默 —— 看起来像坏了。
                            // 回落到 App 自己那扇整块面板窗，能力弱一点但至少能看见、能点。
                            val p = panel ?: InboxPanelView(this).also { panel = it }
                            IslandTapDiag.record(this, "API 面板没起来，回落 App 面板 groups=${IslandInbox.appGroups().size}")
                            showAppLayer(p)
                            p.bindSharedTimer()
                            if (p.isShowing()) {
                                CapsuleCountdown.showPanel(p, { p.hide("计时") }, durationMs)
                            }
                        }
                    }
                    flowerPanelMode -> {
                        // 宿主在画：面板推给 SystemUI，那边才能用 SurfaceControl 逐行下发模糊区域
                        if (showAppLayerOnHost(resetTimer = true)) {
                            IslandTapDiag.record(this, "面板交给宿主 groups=${IslandInbox.appGroups().size}")
                        } else {
                            val p = panel ?: InboxPanelView(this).also { panel = it }
                            IslandTapDiag.record(this, "弹面板 groups=${IslandInbox.appGroups().size}")
                            showAppLayer(p)
                            // B：面板本身接进整组 3 秒计时；自己那套 5 秒 autoHide 关掉
                            p.bindSharedTimer()
                            if (p.isShowing()) {
                                CapsuleCountdown.showPanel(p, { p.hide("计时") }, durationMs)
                            }
                        }
                    }
                    else -> {
                        // A：不弹收纳面板，只把最新一条消息胶囊弹出来，和音乐岛同一组
                        panel?.hide()
                        showLatestMessageForFlower()
                    }
                }
                true
            }
        )
        // 只有「没消息、单纯展开音乐」那一路还需要让位（音乐岛和花共用同一个带位）；
        // 有消息的面板是另一层，花留在原地不打架。
        if (!hasMessages) holdFlowerWhileExpanded()
    }

    private fun showLatestMessageForFlower() {
        val msg = IslandInbox.current() ?: return
        island.setBadge(IslandInbox.size)
        if (CapsuleRouter.hostAvailable(this)) {
            // 统一承载：先归 App 大面板，API 失败才回落宿主/旧岛窗。
            showMessageOnHostFirst(msg)
            holdFlowerWhileExpanded()
            return
        }
        if (showBigMessage(msg)) {
            // 大胶囊统一走公开 API：和正常消息同一条承载，按住/松手也归同一个计时
            holdFlowerWhileExpanded()
            return
        }
        // 最后一级兜底：旧岛窗。Flyme 上 showMessage 会直接跳过。
        showMessage(msg, preview = false)
    }

    // ------------------------------------------------------- 宿主面板（SystemUI 进程）
    //
    // 面板搬进宿主只为一件事：SurfaceControl#setBlurRegions 在 App 进程被隐藏 API 拦，
    // 只有 SystemUI 里能调，调通了才能「一行一枚胶囊」各自糊。数据仍归 App：
    // 宿主只收行快照负责画，点击/滑动删/清空回传事件，App 执行完再推新的一份。

    /** 宿主在画、且这条通路可用 */
    private fun hostPanelAvailable(): Boolean = CapsuleRouter.hostAvailable(this)

    private fun appRows(): List<String> = IslandInbox.appGroups().map { g ->
        HostInboxPanel.encodeAppRow(
            pkg = g.pkg,
            user = g.user,
            contacts = g.contacts,
            count = g.count,
            lastText = g.lastText,
            lastTime = g.lastTime
        )
    }

    private fun contactRows(pkg: String, user: Int): List<String> =
        IslandInbox.conversationsOf(pkg, user).map { c ->
            HostInboxPanel.encodeContactRow(
                contact = c.contact,
                count = c.count,
                lastText = c.last.text.ifBlank { c.last.title },
                lastTime = c.last.time
            )
        }

    /**
     * 宿主小面板的最终位置 = 底边推导值，再抬到「实况卡片底边 + 8dp」这条地板之上。
     *
     * 大胶囊自己在让位时，它的底边本来就比这条地板低，`max` 不会把它再往下推；
     * 只有「大胶囊整块收着、卡片却展开」这种时候，面板才会被卡片压住 —— 11:51 那次
     * 面板在 y=140、卡片占到 300，就是这条路。
     */
    /** 上一次记录过的抬位目标，防每帧刷屏 */
    private var lastRaiseLogged = -1

    private fun hostPanelY(): Int {
        val y = computeHostPanelY()
        // 「够低就不让」（用户 2026-12-12 定）：面板自己算出来的位置已经在「卡片底 + 8dp」之下，
        // 就原地不动，绝不叠加让位。16:16 那次 542 = 基 360 又加 182，就是叠了两遍。
        if (!LiveReserve.hasLive()) return y
        val target = LiveReserve.cardBottomPx() + dp(8)
        val out = maxOf(y, target)
        // 只在「抬到哪儿」变了的时候记一条：computeHostPanelY 每帧都回 231，
        // 每帧都抬到 360 会把诊断刷成 ×9 的重复行（16:37 那次）。
        if (out != y && out != lastRaiseLogged) {
            lastRaiseLogged = out
            IslandTapDiag.recordEvent(
                this, "抬位", "y=$y→$out", "LiveReserve",
                "面板在卡片下方就抬到 ${target}px"
            )
        }
        return out
    }

    /** 宿主面板的几何：宿主读不到 App 的 prefs，位置和宽度只能 App 算好带过去 */
    private fun computeHostPanelY(): Int {
        // 注入模式下大胶囊由宿主画：它的真实底边只有宿主的行窗知道，
        // App 这边量到的 liveBigBottomPx 是 App 自己那扇隐身窗的旧高度（收行后会长时间偏大）。
        // 直接信宿主，小面板才不会停在被拖下去的位置（23:03 日志 y=956 而记录底只有 582）。
        val hostBottomNow = CarrierState.hostBigBottom()
        // 宿主这版回执旧了（划走一行 / 补位时新快照还没回）：它上报的底边还停在上一个高度，
        // 小面板就会留在旧位置，和大胶囊之间空出一整行（14:10:15 y=527 而大胶囊实际底是 329）。
        // 这时用 App 自己按行数记的底边兜底——App 是权威，行数变了它立刻知道。
        val recordedBottom = DockBus.bigPanelBottomPx
        if (HostBigMirror.liveDrawPath() == "host_big" && hostBottomNow > 0) {
            // 回执过旧时 App 记录底边是权威：既可能是新增行（记录值更大），
            // 也可能是划走一行（记录值更小），双向都用记录值纠正，避免小面板压住新行或悬空
            if (HostBigMirror.lastAckAgoMs() > 500L && recordedBottom > 0) {
                return recordedBottom + dp(8)
            }
            return hostBottomNow + dp(8)
        }
        // 统一承载后单条也画在 App 大面板里：小面板先贴 App 大面板实际底边。
        // 但不能只信 carrier：行收起/补位动画期间 carrier 已经先报目标底边（406），
        // 窗口实测底边还在旧位置（582），小面板会先跳上去再被下面行补位顶回来。
        // 两个来源取最大，等窗口真的收上去再跟着上移。
        val appBottom = CarrierState.appBigBottom()
        val liveBottom = runCatching { DockBus.liveBigBottomPx() }.getOrDefault(0)
        val bottomNow = maxOf(appBottom, liveBottom)
        if (bottomNow > 0) return bottomNow + dp(8)
        // 没走 App 大面板时，再用宿主大胶囊自己上报的实际底边。
        val hostBottom = CarrierState.hostBigBottom()
        if (hostBottom > 0) return hostBottom + dp(8)
        val snap = IslandPrefs.load(this)
        val appBig = BigCapsulePanelHost.peek()?.visibleHeightDp() ?: 0
        val big = maxOf(DockBus.bigPanelHeightDp, appBig)
        val offset = if (big > 0) big + 8 else 0
        val byDp = dp(IslandLayout.capsuleYDp(this, snap.yDp) + offset) + LiveReserve.px(this)
        // 实测底边优先：拆窗/让位后 dp 估算会滞后一帧，面板就会压到消息胶囊上。
        // 三个来源取最大：窗口实时底边（最准）、改高时记录的底边、旧 dp 估算
        val live = runCatching { DockBus.liveBigBottomPx() }.getOrDefault(0)
        // 实测优先，记录值只当兜底：拆窗收掉一行时，记录底边是「上一拍」的值（比实际大），
        // 取 max 会把面板钉在原地，大胶囊和小面板之间空出一整行（22:10:43 实测底 758 / 记录底 934）
        val bottom = if (live > 0) live else DockBus.bigPanelBottomPx
        val byBottom = if (bottom > 0) bottom + dp(8) else 0
        // 实测底边优先：dp 估算（设置里的 y + 高度）在拆窗/收行那一拍必然滞后，
        // 以前取 max，滞后值反而把面板顶到更低处 → 大胶囊和小面板之间空出一大截。
        return if (byBottom > 0) byBottom else byDp
    }

    private fun hostPanelWidth(): Int {
        val appWidth = CarrierState.appBigWidth()
        if (appWidth > 0) return appWidth.coerceAtMost(dp(320))
        val hostWidth = CarrierState.hostBigWidth()
        if (hostWidth > 0) return hostWidth.coerceAtMost(dp(320))
        val percent = IslandPrefs.load(this).widthPercent.coerceIn(60, 100)
        val w = (resources.displayMetrics.widthPixels * (percent / 100f)).toInt()
        return w.coerceAtMost(dp(320))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 推应用层给宿主；不可用/空列表返回 false，调用方退回本地面板 */
    /** 面板此刻到底谁在画：宿主画=true。删除/清空后决定「收谁的面板」「撤回交给谁」全靠它 */
    /**
     * 宿主小面板是否在屏：只是 DockBus「host」槽的视图，不再另存一份。
     * 写还是走 DockBus.setSmallPanelVisible(_, "host") 这一个入口。
     */
    /** 宿主回执说「没画出来」时挂起的回落任务：宽限期内宿主画成了就撤 */
    private var pendingHostFallback: Runnable? = null

    /**
     * 「已经请宿主画、但宿主一直不回话」的兜底。
     *
     * 旧逻辑只在收到 `shown=false` 回执时才排回落。宿主整个不在时（LSPosed 掉了、SystemUI 重启中）
     * 一条回执都不会来，于是 `panelShow` 发出去就当成功，API 这条路被自己堵死 —— 用户看到的就是
     * 「小胶囊没了，但也没回落成大面板」。这里改成发出去就开始计时，一条回执都没收到也照样回落。
     */
    private var hostAckWatchdog: Runnable? = null

    private var hostPanelActive: Boolean
        get() = DockBus.isSmallPanelOn("host")
        set(value) { DockBus.setSmallPanelVisible(value, "host") }

    /**
     * 让位值一变，服务里的两样东西都要重新对位：
     * - 宿主小面板（[hostPanelY] 里取的那些底边可能已经变了）
     * - 宿主大胶囊（App 窗隐身时它是唯一画手，得让 HostBigMirror 重推一版模型）
     * 11:51 的链条里 236px 之后既没有「采用」也没有「落位」，就是这一段没人接。
     */
    private val liveReserveHook: () -> Unit = {
        runCatching {
            // 诊断：让位值变了，到底有没有人去搬面板。15:47 那次 182px 已经算出来，
            // 但链路上一条 GEOM 都没有，说明要么面板没开着，要么根本没进消费端。
            val pxNow = LiveReserve.px(this)
            IslandTapDiag.recordEvent(
                this, "让位", "消费", "LiveReserve",
                "值=${pxNow}px 面板=${if (hostPanelActive) "开" else "关"} y=${if (hostPanelActive) hostPanelY() else -1}"
            )
            if (hostPanelActive) syncHostPanelGeometry()
            // 面板刚起来那几十毫秒里 updateGeometry 会被入场动画吃掉，补两次
            if (hostPanelActive) {
                handler.postDelayed({ runCatching { if (hostPanelActive) syncHostPanelGeometry() } }, 130L)
                handler.postDelayed({ runCatching { if (hostPanelActive) syncHostPanelGeometry() } }, 420L)
            }
            // 关键：宿主大胶囊的位置是拿 App 这扇（隐身）窗的 p.y 发的。
            // 只 poke 不重排，p.y 还是建窗时那个不含实况让位的旧值，
            // 宿主就一直按旧位画 —— 表现就是「卡片开了，胶囊不动」。
            if (::island.isInitialized) island.repositionForReserve()
            if (HostBigMirror.bound()) HostBigMirror.poke(this)
        }
    }
    /** 小面板每次新露面/重推都递增：延迟收起只能收发起时那一代，不能误伤延迟窗口内新来的面板 */
    private var hostPanelEpoch = 0

    /** 等宿主回报真实退场起点的待收起记录（整组到点错峰收小面板用） */
    private class PendingPanelExit(
        val epoch: Int,
        val reason: String,
        val exitRows: Int,
        val hideNow: (Long, String) -> Unit
    )
    private var pendingPanelExit: PendingPanelExit? = null
    private var pendingPanelExitFallback: Runnable? = null

    private fun cancelPendingPanelExit() {
        pendingPanelExitFallback?.let { handler.removeCallbacks(it) }
        pendingPanelExitFallback = null
        pendingPanelExit = null
    }

    /**
     * 宿主大胶囊真正开始逐行右出的时刻（宿主 uptimeMillis）。
     * 小面板以它为锚点：最后一行起跑 + PANEL_EXIT_GAP_MS 再收，避免宿主主线程忙时小面板先消失。
     */
    private fun onHostBigRowExitStart(startAtUptime: Long, count: Int): Boolean {
        val p = pendingPanelExit ?: return false
        if (p.epoch != hostPanelEpoch) return false
        cancelPendingPanelExit()
        val rows = if (count > 0) count else p.exitRows
        val anchorAt = startAtUptime +
            (rows - 1).coerceAtLeast(0) * CapsuleSwipe.EXIT_STEP_MS +
            CapsuleSwipe.PANEL_EXIT_GAP_MS
        val remain = (anchorAt - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
        IslandTapDiag.recordEvent(
            this, "EXIT", "宿主小面板", "CapsuleLifecycle",
            "退场锚点=宿主退场 行数=$rows 起点=$startAtUptime 剩余=${remain}ms reason=${p.reason}"
        )
        handler.postDelayed({
            if (hostPanelEpoch == p.epoch && hostPanelActive) p.hideNow(remain, "宿主退场")
        }, remain)
        return true
    }
    /**
     * 处理宿主发来的 CLOSE 时，禁止 App 再把 panelHide/hideCapsule 发回宿主。
     * 大面板收起回调可能晚于 closeBigCarriers() 返回，所以用时间窗而不是一次性布尔。
     */
    private var hostEchoSuppressedUntil = 0L

    /** 上一次真正推给宿主的面板几何：只在 y/w 变化时发，避免重复广播/直连 */
    private var lastHostGeomY = -1
    private var lastHostGeomW = -1
    /** 宿主大胶囊收起后的几何重推：可取消合并，只保留最后一轮 0/140/420ms 检查 */
    private val hostResyncRunnable = Runnable { resyncHostPanelGeometry() }
    private val carrierSeenAt = HashMap<String, Long>()

    private fun scheduleHostPanelResync() {
        handler.removeCallbacks(hostResyncRunnable)
        resyncHostPanelGeometry()
        handler.postDelayed(hostResyncRunnable, 140L)
        handler.postDelayed(hostResyncRunnable, 420L)
    }

    private fun resyncHostPanelGeometry() {
        // 不再依赖 hostPanelActive：面板由宿主画时 App 这份标记可能没跟上，
        // 直接推 panelGeom；宿主 HostInboxPanel 自己会按在屏面板消费或存兜底。
        // pushHostPanelGeometry 会按 y/w 去重，连续 3 拍拿到同一几何只实际发 1 次。
        pushHostPanelGeometry(hostPanelY(), hostPanelWidth(), "宿大收后重推")
        if (rowPanel?.isShowing() == true) {
            lastRowGeomY = -1
            scheduleRowPanelGeometry()
        }
    }

    private fun pushHostPanelGeometry(y: Int, w: Int, source: String) {
        if (y <= 0 || w <= 0) return
        if (y == lastHostGeomY && w == lastHostGeomW) return
        lastHostGeomY = y
        lastHostGeomW = w
        IslandTapDiag.recordEvent(
            this, "GEOM", "宿主小面板", source,
            "y=$y w=$w active=$hostPanelActive 大高=${DockBus.bigPanelHeightDp}dp " +
                "记录底=${DockBus.bigPanelBottomPx} 实底=${runCatching { DockBus.liveBigBottomPx() }.getOrDefault(0)}"
        )
        IslandBridge.panelGeom(this, y, w)
    }

    /** 大胶囊几何一变就推一次；宿主拿到后把面板窗平滑挪到新位置 */
    private fun syncHostPanelGeometry() {
        if (!hostPanelActive) return
        pushHostPanelGeometry(hostPanelY(), hostPanelWidth(), "IslandOverlayService")
    }

    private var panelGeomTicksLeft = 0
    private val panelGeomTickRunnable = object : Runnable {
        override fun run() {
            if (!hostPanelActive || panelGeomTicksLeft <= 0) return
            panelGeomTicksLeft--
            pushHostPanelGeometry(hostPanelY(), hostPanelWidth(), "补对齐")
            if (panelGeomTicksLeft > 0) handler.postDelayed(this, 150L)
        }
    }

    /** 拆窗/让位后大胶囊高度会变，面板要在几个时间点重新对齐，不能压住消息胶囊 */
    private fun scheduleHostPanelGeom() {
        if (!hostPanelActive) return
        // 面板开着的时候大胶囊还可能拆窗/让位（消息晚到、音乐收起），所以持续对齐一小段时间；
        // 同一时刻只保留一条自驱链，旧的待跑补对齐先取消，避免多次 panelShow 叠加出重复 GEOM
        handler.removeCallbacks(panelGeomTickRunnable)
        panelGeomTicksLeft = 10
        handler.postDelayed(panelGeomTickRunnable, 120L)
    }

    /**
     * 注入面板的入场起点：宿主进程读不到 App 的 EntryQueue，
     * 必须由 App 在 panelShow 那一刻把"还差多少毫秒"算好带过去。
     * 大胶囊没在入场（running=false）时给 0，让宿主退回固定 90ms。
     */
    private fun hostPanelLeadMs(): Long =
        // 收批中（queued）也要算：小面板的 panelShow 经常在大胶囊 EntryQueue.start
        // 之前几毫秒发出，只看 running 会拿到 0，面板就按固定 90ms 抢跑。
        if (EntryQueue.running || EntryQueue.queued) EntryQueue.panelLeadMs() else 0L

    /** 请宿主画之后立刻上表：900ms 内一条回执都没收到，就当宿主不在，直接落 API */
    private fun armHostAckWatchdog() {
        hostAckWatchdog?.let { handler.removeCallbacks(it) }
        val wd = Runnable {
            hostAckWatchdog = null
            if (!hostPanelActive) return@Runnable
            IslandTapDiag.recordEvent(
                this, "FALLBACK", "小面板", "HostInboxPanel",
                "900ms 没有回执（宿主不在），回落公开 API"
            )
            hostPanelActive = false
            val apiOk = when (panelMode) {
                2 -> showContactLayerApi(panelPkg, panelUser)
                else -> showAppLayerApi()
            }
            if (!apiOk) {
                val p = panel ?: InboxPanelView(this).also { panel = it }
                showAppLayer(p)
                p.bindSharedTimer()
                if (p.isShowing()) {
                    CapsuleCountdown.showPanel(
                        p, { p.hide("计时") }, IslandPrefs.load(this).messageDwellMs
                    )
                }
            }
        }
        hostAckWatchdog = wd
        handler.postDelayed(wd, 900L)
    }

    private fun showAppLayerOnHost(resetTimer: Boolean = false): Boolean {
        // 强制 API / APP 时不许再碰宿主承载（接管状态栏关掉也进不来）
        if (!IslandPrefs.uiCarrierAllowed(this)) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "小面板", "HostInboxPanel",
                "承载模式=${IslandPrefs.carrierMode(this)}，不走 UI 注入"
            )
            return false
        }
        if (!hostPanelAvailable()) return false
        val rows = appRows()
        if (rows.isEmpty()) return false
        panelMode = 1
        panelPkg = ""
        panelUser = 0
        val gy = hostPanelY()
        val gw = hostPanelWidth()
        val lead = hostPanelLeadMs()
        IslandTapDiag.recordEvent(
            this, "ENTRY", "宿主小面板", "App",
            "panelShow lead=${lead}ms rows=${rows.size} 几何 y=$gy w=$gw"
        )
        IslandBridge.panelShow(this, 1, "", 0, rows, gy, gw, lead)
        lastHostGeomY = gy
        lastHostGeomW = gw
        // 先记「已让宿主画」，再让闸门算入场：顺序不能反，反了这一拍宿主快照会读到 false
        hostPanelActive = true
        hostPanelEpoch++
        cancelPendingPanelExit()
        // 新开一层必须重排 5s；只有队列变化后的原地重推才沿用原 deadline。
        // 以前 app_rows 在收到新消息后 2s 就关，就是继承了上一条消息大胶囊的倒计时。
        resumeSharedTimerForHost(fresh = resetTimer)
        scheduleHostPanelGeom()
        armHostAckWatchdog()
        return true
    }

    private fun showContactLayerOnHost(pkg: String, user: Int): Boolean {
        if (!hostPanelAvailable()) return false
        val rows = contactRows(pkg, user)
        if (rows.isEmpty()) return false
        panelMode = 2
        panelPkg = pkg
        panelUser = user
        val gy = hostPanelY()
        val gw = hostPanelWidth()
        val lead = hostPanelLeadMs()
        IslandTapDiag.recordEvent(
            this, "ENTRY", "宿主小面板", "App",
            "panelShow lead=${lead}ms rows=${rows.size} 联系人层 y=$gy w=$gw"
        )
        IslandBridge.panelShow(this, 2, pkg, user, rows, gy, gw, lead)
        lastHostGeomY = gy
        lastHostGeomW = gw
        hostPanelActive = true
        hostPanelEpoch++
        cancelPendingPanelExit()
        // 联系人层和撤回恢复都算一次新露面：旧 owner 的 panelAction 可能还在
        // （清空时只收了宿主窗，没撤整组计时），showPanel 会判定“原地刷新”而沿用旧 deadline。
        resumeSharedTimerForHost(fresh = true)
        scheduleHostPanelGeom()
        armHostAckWatchdog()
        return true
    }

    /**
     * 小面板统一入口：UI 注入（宿主）→ 公开 API。
     * 以前 useApiPanel() 恒 true，直接把宿主小面板绕过去了；现在先看宿主。
     */
    private fun showAppPanelPreferred(): Boolean {
        if (hostPanelAvailable()) {
            if (showAppLayerOnHost(resetTimer = true)) {
                IslandTapDiag.recordEvent(
                    this, "SHOW", "小面板", "HostInboxPanel",
                    "走 UI 注入 groups=${IslandInbox.appGroups().size}"
                )
                return true
            }
            IslandTapDiag.recordEvent(
                this, "FALLBACK", "小面板", "HostInboxPanel",
                "宿主小面板没起来，回落公开 API groups=${IslandInbox.appGroups().size}"
            )
        }
        if (showAppLayerApi()) {
            IslandTapDiag.recordEvent(
                this, "SHOW", "小面板", "AppRowPanel",
                "走公开 API groups=${IslandInbox.appGroups().size}"
            )
            return true
        }
        return false
    }

    // ------------------------------------------------------------ 小胶囊 API 版
    //
    // 一行一窗：每行自己的 Window + 公开 setBackgroundBlurRadius。不再依赖注入，
    // 也不再逐行下发 blur region；窗口圆角由 windowPill 画，行间 6dp 是真缝。

    private fun ensureRowPanel(): AppRowPanel =
        // 和音乐岛同源：MediaIslandView 用的是 applicationContext 建 Dialog。
        // 用 Service 上下文建出来的行窗在 Flyme 上能 show() 成功、但整扇窗不出图，
        // 现象就是链路里有 topY / n，屏上却什么都没有。
        rowPanel ?: AppRowPanel(applicationContext ?: this).also {
            rowPanel = it
            it.onHidden = {
                rowApiActive = false
                CapsuleCountdown.hidePanel(rowPanelOwner)
            }
        }

    private fun showAppLayerApi(resetTimer: Boolean = true): Boolean {
        val modeNow = IslandPrefs.carrierMode(this)
        // 只有「强制 UI 且宿主真的在」才挡 API。以前只看配置不看运行时：
        // 用户选了强制 UI、LSPosed 又掉了，这里直接 SKIP，App 单窗也被 showAppLayer 同样挡掉，
        // 结果点花什么都不出来，诊断里只有一句「API 面板没起来」。
        val uiLive = modeNow == IslandPrefs.CARRIER_UI && hostPanelAvailable()
        if (modeNow == IslandPrefs.CARRIER_APP || uiLive) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "小面板", "AppRowPanel",
                if (modeNow == IslandPrefs.CARRIER_APP) "承载模式=强制 App，不走公开 API"
                else "承载模式=强制 UI 且宿主在，不走公开 API"
            )
            return false
        }
        // dev-966：若上一轮下划清空还在碎纸（数据未删），先按原作用域结清再取队列（口径 a）
        settleRowPanelPendingClear("应用层展开")
        val groups = IslandInbox.appGroups()
        if (groups.isEmpty()) return false
        runCatching { ToneSignal.prefetchNow(this) }
        panelMode = 1
        panelPkg = ""
        panelUser = 0
        val rp = ensureRowPanel()
        if (!rowApiActive) rowPanelShownAt = android.os.SystemClock.elapsedRealtime()
        rp.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = true)
        rp.onHidden = {
            rowApiActive = false
            CapsuleCountdown.hidePanel(rowPanelOwner)
        }
        rp.showApps(
            groups = groups,
            onPick = { group ->
                IslandTapDiag.recordEvent(
                    this, "CLICK", "应用行", "AppRowPanel",
                    "pkg=${group.pkg} user=${group.user} 会话=${IslandInbox.conversationsOf(group.pkg, group.user).size}"
                )
                val conversations = IslandInbox.conversationsOf(group.pkg, group.user)
                if (conversations.size == 1) {
                    rp.hide("点应用直达")
                    openConversation(conversations.first(), "API 应用行直达")
                } else if (!showContactLayerApi(group.pkg, group.user)) {
                    // 并发删到空：层开不出来就把面板收掉，别留一块旧应用层
                    rp.hide("联系人层空")
                }
            },
            onSwipeDelete = { group ->
                // 划走一行只删这一行：面板继续开着，其余行在碎纸结束后补位
                InboxMutation.deleteApp(
                    inboxSink, group.pkg, group.user,
                    InboxMutation.Surface.API_PANEL, "API 应用行划走"
                )
            },
            onClearAll = { clearLayerScope(1, "", 0) }
        )
        rowApiActive = true
        scheduleRowPanelGeometry()
        if (resetTimer) {
            CapsuleCountdown.showPanel(
                rowPanelOwner,
                { rp.hide("计时") },
                IslandPrefs.load(this).messageDwellMs
            )
        }
        return true
    }

    private fun showContactLayerApi(pkg: String, user: Int = 0, resetTimer: Boolean = true): Boolean {
        // dev-966：同应用层——先结清未完成的上一轮下划清空再取队列
        settleRowPanelPendingClear("联系人层展开")
        val convs = IslandInbox.conversationsOf(pkg, user)
        if (convs.isEmpty()) return false
        panelMode = 2
        panelPkg = pkg
        panelUser = user
        val rp = ensureRowPanel()
        if (!rowApiActive) rowPanelShownAt = android.os.SystemClock.elapsedRealtime()
        rp.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = true)
        rp.onHidden = {
            rowApiActive = false
            CapsuleCountdown.hidePanel(rowPanelOwner)
        }
        rp.showContacts(
            pkgIn = pkg,
            userIn = user,
            conversations = convs,
            onPick = { conv -> openConversation(conv, "API 联系人行") },
            onSwipeDelete = { conv ->
                // 同应用层：只摘这一行，面板不收起，下面几行补位
                InboxMutation.deleteConversation(
                    inboxSink, conv,
                    InboxMutation.Surface.API_PANEL, "API 联系人行划走"
                )
            },
            onClearAll = { clearLayerScope(2, pkg, user) }
        )
        rowApiActive = true
        scheduleRowPanelGeometry()
        if (resetTimer) {
            CapsuleCountdown.showPanel(
                rowPanelOwner,
                { rp.hide("计时") },
                IslandPrefs.load(this).messageDwellMs
            )
        }
        return true
    }

    /** 队列变了但面板还开着：原地重放当前层，不动倒计时 */
    private fun refreshApiPanel() {
        if (!rowApiActive) return
        when (panelMode) {
            2 -> if (!showContactLayerApi(panelPkg, panelUser, resetTimer = false)) hideApiPanel("层空")
            else -> if (!showAppLayerApi(resetTimer = false)) hideApiPanel("层空")
        }
    }

    private fun hideApiPanel(reason: String) {
        rowApiActive = false
        rowGeomRunnable?.let { handler.removeCallbacks(it) }
        rowGeomRunnable = null
        rowPanel?.hide(reason)
    }

    /**
     * 点花会顺带展开音乐岛，面板先按展开前的高度落位就容易被大胶囊盖住；
     * 这里像宿主版一样连续对齐一段时间，等大胶囊落位后再把行窗滑到它下面。
     */
    private fun scheduleRowPanelGeometry() {
        rowGeomRunnable?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            private var tick = 0
            override fun run() {
                val rp = rowPanel
                if (!rowApiActive || rp == null || !rp.isShowing()) {
                    rowGeomRunnable = null
                    return
                }
                val y = hostPanelY()
                val w = hostPanelWidth()
                // 只在落点真的变了才动窗：面板在屏期间大胶囊随时会新增一行 / 让位 / 收起，
                // 以前只盯 32 拍就收工，3.8s 后大胶囊长高面板就不再跟随，直接叠上去
                if (y != lastRowGeomY || w != lastRowGeomW) {
                    // 第一次落点修正直接从错误位置跳到最终位置：点花瞬间大胶囊还没量完高，
                    // 面板先按 134px 建窗、随后才变 316px；这段如果也走 210ms 补位动画，
                    // 手指按在 316px 时窗还在半路，表现就是“点不动”。首帧直接落位，之后再平滑。
                    val settling = android.os.SystemClock.elapsedRealtime() - rowPanelShownAt < 320L
                    val firstGeom = lastRowGeomY == -1 || settling
                    rp.setGeometry(y, w, repositionNow = firstGeom)
                    if (!firstGeom) rp.reposition(animated = true)
                    if (y != lastRowGeomY) {
                        val live = runCatching { DockBus.liveBigBottomPx() }.getOrDefault(0)
                        IslandTapDiag.recordEvent(
                            this@IslandOverlayService, "GEOM", "小面板", "AppRowPanel",
                            "顶=${y}px 宽=${w} 大胶囊高=${DockBus.bigPanelHeightDp}dp " +
                                "记录底=${DockBus.bigPanelBottomPx} 实测底=$live"
                        )
                    }
                    lastRowGeomY = y
                    lastRowGeomW = w
                }
                tick++
                // 点花后音乐岛常常 1.5~2s 才真正展开：前 32 拍密跟，之后 200ms 长盯
                handler.postDelayed(this, if (tick < 32) 120L else 200L)
            }
        }
        rowGeomRunnable = r
        lastRowGeomY = -1
        lastRowGeomW = -1
        handler.postDelayed(r, 80L)
    }

    /** 面板在宿主里时，App 这边的整组计时仍要管着：到点让宿主收 */
    private fun resumeSharedTimerForHost(fresh: Boolean = false) {
        val p = panel
        if (p != null && (p.isShowing() || p.hasWindowLeft())) {
            // 上一轮本地面板（或它漏下的窗）必须先摘干净：普通 hide 会被撤回保护期挡住，
            // 留在屏上的就是一整块没有内容的浅色玻璃板，正好压在面板第一条位置。
            runCatching { p.forceHide("交给宿主") }
        }
        val action = {
            // 小面板不是通话胶囊：到 5s 就收，不管大面板里还有没有通话常驻。
            // 通话常驻只挡大面板整块回缩，不能把小面板一起续命。
            requestHostPanelHide("整组到点")
        }
        val duration = IslandPrefs.load(this).messageDwellMs
        if (fresh) {
            CapsuleCountdown.showPanelFresh(hostPanelOwner, action, duration)
        } else {
            CapsuleCountdown.showPanel(hostPanelOwner, action, duration)
        }
    }

    /** 宿主面板的计时归属标记：CapsuleCountdown 只认 owner 身份，不需要真的面板实例 */
    private val hostPanelOwner = Any()

    /**
     * 小面板 5s 到点统一入口：通话常驻只挡大面板，不挡小面板。
     * 大面板提前收起时由 onBigPanelClosed 直接收，不等自己的 5s。
     */
    private fun requestHostPanelHide(reason: String) {
        // 手指正按在小面板上（按住/拖动中）：这一拍不许收。把 action 重新挂回去，
        // 松手时 touchUp 会从头重数一整段（用户口径 12-09：拖动胶囊时不收胶囊，松手重置）
        if (HostInboxPanel.isTouching()) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "宿主小面板", "CapsuleLifecycle",
                "手指按住/拖动中，跳到点不收 reason=$reason（松手后重数）"
            )
            CapsuleCountdown.showPanel(
                hostPanelOwner,
                { requestHostPanelHide("整组到点（触摸后重排）") },
                IslandPrefs.load(this).messageDwellMs
            )
            return
        }
        // 小面板在整栈最底：大胶囊逐行右出时，不能和大面板同一拍立刻消失。
        // 延迟 = 最后一行的起跑时刻 + 60ms；也就是最后一颗大胶囊刚开始回缩，
        // 再等 60ms 就让第一颗小胶囊起跑，不等它 230ms 退完。
        // 通话常驻不参与这个行数，不能为了等它把已到点的小面板一直挂在屏上。
        // 大面板已经不在（onBigPanelClosed 等）时立即收，不额外拖。
        val exitRows = CapsuleCountdown.autoExitRowsForPanel.coerceAtLeast(0)
        val delay = if (hostPanelActive &&
            BigCapsulePanelHost.peek()?.hasWindow() == true &&
            exitRows > 0
        ) {
            (exitRows - 1).toLong() * CapsuleSwipe.EXIT_STEP_MS +
                CapsuleSwipe.PANEL_EXIT_GAP_MS
        } else 0L
        val epoch = hostPanelEpoch
        val hideNow: (Long, String) -> Unit = { usedDelay, anchor ->
            // 延迟窗口内可能来新通知并重新 panelShow：旧一代的延迟收起不能把新面板收掉。
            if (hostPanelActive && hostPanelEpoch == epoch) {
                IslandTapDiag.recordEvent(
                    this, "HIDE", "宿主小面板", "CapsuleLifecycle",
                    "统一收起 reason=$reason exitRows=$exitRows delay=${usedDelay}ms 锚点=$anchor"
                )
                IslandBridge.panelHide(this)
                hostPanelActive = false
            } else if (hostPanelEpoch != epoch) {
                IslandTapDiag.recordEvent(
                    this, "SKIP", "宿主小面板", "CapsuleLifecycle",
                    "延迟收起已过期｜epoch=$epoch→$hostPanelEpoch reason=$reason"
                )
            }
        }
        if (delay > 0L) {
            // 正常路径等宿主回报真实退场起点后再按剩余时间排；宿主未回/旧链路时按原 180ms 兜底。
            cancelPendingPanelExit()
            pendingPanelExit = PendingPanelExit(epoch, reason, exitRows, hideNow)
            val fallback = Runnable {
                val p = pendingPanelExit
                if (p != null && p.epoch == epoch && hostPanelEpoch == epoch) {
                    pendingPanelExit = null
                    pendingPanelExitFallback = null
                    p.hideNow(delay, "请求兜底")
                }
            }
            pendingPanelExitFallback = fallback
            handler.postDelayed(fallback, delay)
        } else {
            hideNow(0L, "立即")
        }
        CapsuleCountdown.hidePanel(hostPanelOwner)
    }

    /** 宿主面板事件：真正改数据的还是 App */
    private fun onHostPanelEvent(intent: Intent) {
        handlePanelEvent(
            intent.getStringExtra(IslandBridge.EXTRA_PANEL_EVENT).orEmpty(),
            intent.getStringExtra(IslandBridge.EXTRA_PANEL_KEY).orEmpty(),
            intent.getIntExtra(IslandBridge.EXTRA_PANEL_LAYER, 1),
            intent.getStringExtra(IslandBridge.EXTRA_PANEL_PKG).orEmpty(),
            intent.getIntExtra(IslandBridge.EXTRA_PANEL_USER, 0),
            intent.getLongExtra(IslandBridge.EXTRA_PANEL_EVENT_SENT_AT, 0L),
            "广播" + intent.getStringExtra(IslandBridge.EXTRA_PANEL_DIRECT_ERR)
                ?.let { "（直连失败:$it）" }.orEmpty()
        )
    }

    /** 宿主面板事件统一入口：广播和 Provider 直连共用这一份，行为不分叉 */
    // 同一次点按可能被「直连 + 超时补发的广播」送到两遍：按 sentAt 去重
    private var lastPanelEventSentAt = 0L
    private var lastPanelEventAt = 0L

    fun handlePanelEvent(
        event: String,
        key: String,
        layer: Int,
        pkg: String,
        user: Int,
        sentAt: Long,
        via: String
    ) {
        val nowMs = android.os.SystemClock.uptimeMillis()
        if (sentAt > 0L && sentAt == lastPanelEventSentAt && nowMs - lastPanelEventAt < 2500L) {
            IslandTapDiag.recordEvent(
                this, "CLICK", "宿主面板", "HostInboxPanel",
                "去重：同一次点按重复到达 event=$event via=$via"
            )
            return
        }
        lastPanelEventSentAt = sentAt
        lastPanelEventAt = nowMs
        val lag = if (sentAt > 0L) android.os.SystemClock.uptimeMillis() - sentAt else -1L
        IslandTapDiag.recordEvent(
            this, "CLICK", "宿主面板", "HostInboxPanel",
            "event=$event 宿主发出→收到=${lag}ms via=$via key=${key.take(20)} 层=$layer"
        )
        when (event) {
            "tap_app" -> {
                val f = key.split("\u0001")
                val p = f.getOrNull(0).orEmpty()
                val u = f.getOrNull(1)?.toIntOrNull() ?: 0
                val convs = IslandInbox.conversationsOf(p, u)
                if (convs.size == 1) {
                    openConversation(convs.first(), "宿主应用行直达")
                } else {
                    showContactLayerOnHost(p, u)
                }
            }
            "tap_contact" -> {
                val f = key.split("\u0001")
                val p = f.getOrNull(0).orEmpty()
                val u = f.getOrNull(1)?.toIntOrNull() ?: 0
                val contact = f.getOrNull(2).orEmpty()
                val conv = IslandInbox.conversationsOf(p, u).firstOrNull { it.contact == contact }
                if (conv != null) openConversation(conv, "宿主联系人行")
            }
            "del_app" -> {
                val f = key.split("\u0001")
                val p = f.getOrNull(0).orEmpty()
                val u = f.getOrNull(1)?.toIntOrNull() ?: 0
                // 宿主里划掉一行也要有撤回胶囊：快照与撤回都由统一入口处理
                InboxMutation.deleteApp(
                    inboxSink, p, u,
                    InboxMutation.Surface.HOST_PANEL, "宿主应用行划走"
                )
            }
            "del_contact" -> {
                val f = key.split("\u0001")
                val p = f.getOrNull(0).orEmpty()
                val u = f.getOrNull(1)?.toIntOrNull() ?: 0
                val contact = f.getOrNull(2).orEmpty()
                val conv = IslandInbox.conversationsOf(p, u).firstOrNull { it.contact == contact }
                if (conv != null) {
                    InboxMutation.deleteConversation(
                        inboxSink, conv,
                        InboxMutation.Surface.HOST_PANEL, "宿主联系人行划走"
                    )
                } else {
                    afterHostPanelChange()
                }
            }
            "clear" -> clearAllMessages()
            "hide" -> {
                IslandBridge.panelHide(this)
                hostPanelActive = false
                // 宿主自己收的面板也要把整组计时里那条 action 摘掉：留着它，
                // 下一次点花 showPanel 会判「原地刷新」沿用已经到点的旧 deadline，
                // 面板刚展开就被收（用户看到的「展开后马上收」）
                CapsuleCountdown.hidePanel(hostPanelOwner)
            }
            "panel_hide" -> {
                // 宿主侧任何路径把面板收掉（大胶囊到点、宿主自己收）都回报一条：
                // 只清计时归属，不再回发 panelHide，避免两边互相回声
                hostPanelActive = false
                CapsuleCountdown.hidePanel(hostPanelOwner)
                IslandTapDiag.recordEvent(
                    this, "SKIP", "宿主小面板", "CapsuleLifecycle",
                    "宿主回报 panel_hide，清整组里面板那条 action"
                )
            }
        }
    }

    /** 队列变了但面板还在：按当前层重推一份，让宿主原地刷新 */
    private fun afterHostPanelChange() {
        val left = IslandInbox.size
        island.setBadge(left)
        DockBus.setBadge(left)
        if (left == 0) {
            IslandBridge.panelHide(this)
            hostPanelActive = false
            afterInboxChanged()
            return
        }
        val ok = when (panelMode) {
            2 -> showContactLayerOnHost(panelPkg, panelUser)
            else -> showAppLayerOnHost()
        }
        if (!ok) IslandBridge.panelHide(this)
        syncHostFlower()
    }

    private fun showAppLayer(p: InboxPanelView) {
        // 强制 UI（且 UI 在）/ API 时 App 单窗只是兜底残留，不许再起。
        // 强制 UI 但接管关掉时例外：没有 UI 承载，允许 API → App 这条链走到底。
        val m = IslandPrefs.carrierMode(this)
        // 同 showAppLayerApi：强制 UI 也要宿主真的在才拦。宿主不在时这条如果继续拦，
        // 前后两级一起失效，点花就是完全静默 —— 连兜底面板都没有。
        val uiLive = m == IslandPrefs.CARRIER_UI && hostPanelAvailable()
        if (uiLive || m == IslandPrefs.CARRIER_API) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "小面板", "InboxPanelView",
                "承载模式=$m，不回落 App 单窗"
            )
            return
        }
        settleRowPanelPendingClear("App 应用层展开")
        panelMode = 1
        p.bindSharedTimer()
        p.showApps(
            groups = IslandInbox.appGroups(),
            onPick = { group ->
                IslandTapDiag.record(this, "面板点应用 ${group.pkg}")
                val conversations = IslandInbox.conversationsOf(group.pkg, group.user)
                // 这个应用只剩一个会话时，点应用行就是要进这个聊天；
                // 以前一律先切联系人层，看起来像「点了没反应」，还得再点一次。
                if (conversations.size == 1) {
                    openConversation(conversations.first(), "应用行直达")
                } else {
                    IslandTapDiag.recordEvent(
                        this, "CLICK", "应用行", "InboxPanel",
                        "进入联系人层 pkg=${group.pkg} user=${group.user} 会话=${conversations.size}"
                    )
                    showContactLayer(p, group.pkg, group.user)
                }
            },
            onSwipeDelete = { group ->
                // 左右滑删除整个应用（含分身）的消息，不跳转
                InboxMutation.deleteApp(
                    inboxSink, group.pkg, group.user,
                    InboxMutation.Surface.LOCAL_PANEL, "本地应用行划走"
                )
            },
            onClearAll = { clearLayerScope(1, "", 0) }
        )
    }

    /**
     * 统一删除入口的 UI 侧实现（dev-715）。
     * 六处删除调用点只报「在哪一面、从哪来、删了什么」，五步顺序由 [InboxMutation] 固定；
     * 面板怎么重推、撤回胶囊用哪套实现，只在这里分一次，不再各处各写一套。
     */
    private val inboxSink = object : InboxMutation.Sink {
        override val ctx: Context get() = this@IslandOverlayService

        override fun persist() {
            IslandInbox.persist(this@IslandOverlayService)
        }

        override fun scheduleNotifyClear(messages: List<IslandMessage>) {
            // 开关、撤回窗口、延迟撤都在 clearSourceNotification 那一份实现里
            messages.forEach { clearSourceNotification(it) }
        }

        override fun afterQueueChanged(
            surface: InboxMutation.Surface, layer: Int, pkg: String, user: Int, left: Int
        ) {
            // 角标是这四个分支的共同前置：以前每个调用点各写一遍，收口时漏了就会「胶囊删了、角标和花不动」
            island.setBadge(left)
            DockBus.setBadge(left)
            when (surface) {
                // API 小面板：行逐扇窗，删完让剩下的补位，空了才整块收
                InboxMutation.Surface.API_PANEL ->
                    if (left == 0) afterInboxChanged() else refreshApiPanel()
                // 宿主画的小面板：数据变了重推一份，让宿主原地刷新
                InboxMutation.Surface.HOST_PANEL -> afterHostPanelChange()
                // App 自绘小面板：留在屏上继续显示，空了才收
                InboxMutation.Surface.LOCAL_PANEL ->
                    if (left == 0) afterInboxChanged() else syncHostFlower()
                // 不在面板上（点会话/点消息）：直接按队列变化收尾
                InboxMutation.Surface.NONE -> afterInboxChanged()
            }
        }

        override fun afterClear(mode: Int, snapshot: List<IslandMessage>, left: Int) {
            lastCleared = snapshot
            lastClearedAt = android.os.SystemClock.uptimeMillis()
            lastScopeLayer = mode
            lastScopePkg = panelPkg
            lastScopeUser = panelUser
            island.setBadge(left)
            DockBus.setBadge(left)
            syncHostFlower()
            val apiWasVisible = rowApiActive || rowPanel?.isShowing() == true
            if (apiWasVisible) hideApiPanel("清空")
            // 宿主路径：先把宿主面板收掉（空了），但绝不能走 afterInboxChanged —— 那里会 panel.hide()，
            // 刚弹出来的撤回胶囊会被自己顺手摘掉，看起来就是「清空后没有撤回胶囊」
            if (hostPanelActive) {
                IslandBridge.panelHide(this@IslandOverlayService)
                hostPanelActive = false
                // 只收窗不够：整组计时里可能还挂着 hostPanelOwner 的旧 action。
                // 撤回后 showPanel 会因为 owner 相同而走“原地刷新”，沿用已经到点的旧 deadline。
                CapsuleCountdown.hidePanel(hostPanelOwner)
            }
            // 开关关掉：删除即最终，不再建撤回窗（快照也就不用留）
            if (!IslandPrefs.load(this@IslandOverlayService).undoCapsule) return
            // 宿主模式下面板一直由宿主画，App 这边面板可能压根没建过 —— 撤回胶囊还是得在 App 画
            val undoPanel = panel ?: InboxPanelView(this@IslandOverlayService).also { panel = it }
            // API 面板的行是逐扇窗右出的，等它们走完再露撤回，避免两层叠在同一格
            handler.postDelayed({
                undoPanel.showUndo(snapshot.size, { undoClearAll() }, mode)
            }, if (apiWasVisible) 280L else 0L)
        }

        override fun showUndo(
            surface: InboxMutation.Surface, layer: Int, pkg: String, user: Int,
            snapshot: List<IslandMessage>
        ) {
            // 撤回仍按原来的两套实现走（本次只收「删什么 + 撤通知」，不合并撤回）
            when (surface) {
                InboxMutation.Surface.HOST_PANEL -> showHostUndo(snapshot, layer)
                InboxMutation.Surface.API_PANEL -> showRowUndo(snapshot, layer, pkg, user)
                // 本地面板划走与点会话/点消息本来就没有撤回胶囊，维持现状
                else -> Unit
            }
        }

        override fun record(source: String, layer: Int, pkg: String, count: Int, left: Int) {
            IslandTapDiag.recordEvent(
                this@IslandOverlayService, "REMOVE", "删除", "InboxMutation",
                "src=$source 层=$layer pkg=$pkg 条=$count 剩=$left"
            )
        }
    }

    /**
     * 一键清空：只清当前层，不清别的层——
     * 应用层清空这几个应用的消息；联系人层只清当前这个应用（分身）下的会话；
     * 撤回胶囊层不响应清空。碎纸动画和撤回胶囊由 InboxPanelView 负责。
     */
    private fun clearAllMessages() {
        InboxMutation.clearLayer(inboxSink, panelMode, panelPkg, panelUser, "面板清空")
    }

    /**
     * dev-966：下划清空的作用域在**行构建时**就捕获（层/包/用户），碎纸结束才执行也不会被后续
     * 点花重开面板改写过的 panelMode 带偏——下划联系人层只清那个应用（分身）的会话。
     * 同时先把 panelMode 对齐到被清这层：afterClear 记撤回作用域仍读这三个全局量。
     */
    private fun clearLayerScope(mode: Int, pkg: String, user: Int) {
        panelMode = mode
        panelPkg = pkg
        panelUser = user
        InboxMutation.clearLayer(inboxSink, mode, pkg, user, "面板清空")
    }

    /**
     * dev-966（口径 a）：小面板还有没结清的下划清空（碎纸动画中，数据尚未删）时，
     * 在展开/重建读队列之前先按原作用域立即结清——节拍不丢，新面板按结清后的队列重建。
     */
    private fun settleRowPanelPendingClear(reason: String) {
        val rp = rowPanel ?: return
        if (!rp.hasPendingClear()) return
        IslandTapDiag.recordEvent(
            this, "SWEEP", "小面板", "CapsuleLifecycle",
            "展开前先结清上轮下划清空（$reason）"
        )
        rp.settlePendingClear(reason)
    }

    private fun showRowUndo(snapshot: List<IslandMessage>, layer: Int, pkg: String, user: Int) {
        if (snapshot.isEmpty() || !IslandPrefs.load(this).undoCapsule) return
        undoDiag = "显示${snapshot.size}条@${stamp()} 面=API 未点"
        lastCleared = snapshot
        lastClearedAt = android.os.SystemClock.uptimeMillis()
        lastScopeLayer = layer
        lastScopePkg = pkg
        lastScopeUser = user
        val undoPanel = panel ?: InboxPanelView(this).also { panel = it }
        // 等被划走那行的退场动画跑完再露，避免两层叠在同一格；
        // 连续划行时取消上一条待露，只按最后一份快照弹一次
        undoShowRunnable?.let { handler.removeCallbacks(it) }
        val showIt = Runnable {
            undoShowRunnable = null
            undoPanel.showUndo(snapshot.size, { undoClearAll() }, layer)
        }
        undoShowRunnable = showIt
        handler.postDelayed(showIt, 260L)
    }

    /** 宿主面板上删掉一层：撤回胶囊仍由 App 侧画（宿主只负责行，不碰数据） */
    private fun showHostUndo(snapshot: List<IslandMessage>, layer: Int) {
        if (!IslandPrefs.load(this).undoCapsule) return
        val p = panel ?: InboxPanelView(this).also { panel = it }
        undoDiag = "显示${snapshot.size}条@${stamp()} 面=宿主 未点"
        p.showUndo(snapshot.size, {
            undoDiag = "显示${snapshot.size}条→已点@${stamp()}"
            try {
                cancelPendingNotifyClear("划走撤回")
                IslandInbox.restoreAll(snapshot)
                IslandInbox.persist(this)
                val left = IslandInbox.size
                island.setBadge(left)
                DockBus.setBadge(left)
                syncHostFlower()
                undoDiag = "显示${snapshot.size}条→已点@${stamp()} 恢复=$left 条"
                IslandTapDiag.recordEvent(this, "CLICK", "撤回（宿主删除）", "InboxPanel", "恢复 $left 条")
                val hostOk = if (hostPanelAvailable()) {
                    runCatching { p.forceHide("撤回后交给宿主") }
                    if (layer == 2 && panelPkg.isNotEmpty()) showContactLayerOnHost(panelPkg, panelUser)
                    else showAppLayerOnHost(resetTimer = true)
                } else false
                if (!hostOk && useApiPanel()) {
                    runCatching { p.forceHide("撤回后换 API 面板") }
                    if (layer == 2 && panelPkg.isNotEmpty()) showContactLayerApi(panelPkg, panelUser)
                    else showAppLayerApi()
                } else if (!hostOk) {
                    showAppLayer(p)
                }
            } catch (e: Throwable) {
                undoDiag = "显示${snapshot.size}条→已点@${stamp()} 恢复失败=${e.javaClass.simpleName}:${e.message}"
                IslandTapDiag.recordEvent(
                    this, "CLICK", "撤回（宿主删除）", "InboxPanel",
                    "异常 ${e.javaClass.simpleName}:${e.message} 队列=${IslandInbox.size}"
                )
            }
        }, layer)
    }

    /** 撤回：把清空前的消息塞回收纳，回到清空前那一层，角标和花跟着回来 */
    private fun undoClearAll() {
        val snapshot = lastCleared
        // 撤回胶囊 5 秒超时后，快照必须一起作废；否则迟到的点击/第二次清空
        // 会拿旧快照把已经删掉的消息又塞回来。
        if (snapshot.isEmpty() ||
            android.os.SystemClock.uptimeMillis() - lastClearedAt > 6000L
        ) {
            undoDiag = "已点@${stamp()} 但快照已作废（空=${snapshot.isEmpty()} 超时=${android.os.SystemClock.uptimeMillis() - lastClearedAt}ms）"
            lastCleared = emptyList()
            lastClearedAt = 0L
            return
        }
        undoDiag = "显示${snapshot.size}条→已点@${stamp()}"
        lastCleared = emptyList()
        lastClearedAt = 0L
        cancelPendingNotifyClear("清空撤回")
        val scopeLayer = lastScopeLayer
        val scopePkg = lastScopePkg
        val scopeUser = lastScopeUser
        lastScopeLayer = 0
        lastScopePkg = ""
        lastScopeUser = 0
        IslandInbox.restoreAll(snapshot)
        IslandInbox.persist(this)
        val left = IslandInbox.size
        undoDiag = "显示${snapshot.size}条→已点@${stamp()} 恢复=$left 条"
        island.setBadge(left)
        DockBus.setBadge(left)
        IslandTapDiag.recordEvent(this, "CLICK", "撤回", "InboxPanel", "恢复 $left 条")
        syncHostFlower()
        // 宿主在画面板：撤回后把面板交回宿主，App 这边一块窗都不留
        if (hostPanelAvailable()) {
            runCatching { panel?.forceHide("撤回后交给宿主") }
            hostPanelActive = false
            val ok = when (scopeLayer) {
                2 -> showContactLayerOnHost(scopePkg, scopeUser)
                else -> showAppLayerOnHost(resetTimer = true)
            }
            if (ok) return
        }
        if (useApiPanel()) {
            runCatching { panel?.forceHide("撤回后换 API 面板") }
            val ok = when (scopeLayer) {
                2 -> showContactLayerApi(scopePkg, scopeUser)
                else -> showAppLayerApi()
            }
            if (ok) return
        }
        panel?.let { p ->
            if (!p.isShowing()) return@let
            when (scopeLayer) {
                1 -> showAppLayer(p)
                2 -> showContactLayer(p, scopePkg, scopeUser)
            }
            // 撤回是一次新露面：不能沿用上一轮的硬顶/截止时间，否则刚上移到位就被收走
            p.restartSharedTimerFresh()
        }
        runCatching {
            android.widget.Toast.makeText(this, "已恢复 $left 条消息", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** 点会话：只保留一条跳转实现，应用行直达和联系人行共用，顺带把跳转结果写进时间链路 */
    private fun openConversation(conv: IslandInbox.IslandConversation, source: String) {
        IslandTapDiag.record(this, "面板点会话 ${conv.pkg}/${conv.contact.take(6)}")
        val pi = conv.last.pending
            ?: IslandNotificationListener.livePending(conv.last.notifKey, conv.last.pkg)
        IslandTapDiag.record(this, "取到 pending=${pi != null}")
        IslandTapDiag.recordEvent(
            this, "JUMP", "会话", "InboxPanel",
            "$source pkg=${conv.pkg} user=${conv.user} pending=${pi != null}"
        )
        val opened = IslandLaunch.open(this, pi, conv.last.pkg, conv.last.push)
        IslandTapDiag.recordEvent(
            this, "JUMP", "会话", "InboxPanel",
            "$source 结果=${if (opened) "成功" else "失败"} pkg=${conv.pkg}"
        )
        // 跳走之后面板该跟着收：宿主面板不在 App 这棵视图树里，只能广播过去
        if (IslandPrefs.hostInjected(this)) runCatching { IslandBridge.panelHide(this) }
        InboxMutation.deleteConversation(
            inboxSink, conv,
            InboxMutation.Surface.NONE, "点会话直达"
        )
    }

    /**
     * 胶囊里点掉/划走一条时，按开关决定要不要把通知栏那条原通知也撤掉。
     *
     * 这一下不能立刻撤：撤了通知就撤不回（系统通知被撤后没法由第三方原样重发），
     * 用户点「撤回」时胶囊回来了、通知栏却空着。所以先记进待撤表，
     * 等撤回窗口（和撤回胶囊同一段 6 秒）过去再真撤；撤回就把待撤表清空。
     */
    private val pendingCancel = LinkedHashSet<String>()
    private var pendingCancelRunnable: Runnable? = null

    private val CANCEL_GRACE_MS = 6500L

    private fun clearSourceNotification(message: IslandMessage) {
        if (message.notifKey.isBlank()) return
        if (!IslandPrefs.load(this).clearNotifOnDismiss) return
        // 「删除即最终」不保留撤回：那就立刻撤，不用等撤回窗口
        if (!IslandPrefs.load(this).undoCapsule) {
            IslandNotificationListener.cancelFrom(this, message.notifKey)
            return
        }
        pendingCancel.add(message.notifKey)
        pendingCancelRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            pendingCancelRunnable = null
            pendingCancel.forEach { k -> runCatching { IslandNotificationListener.cancelFrom(this, k) } }
            IslandTapDiag.recordEvent(
                this, "CLICK", "清通知", "App",
                "撤回窗口结束，撤掉 ${pendingCancel.size} 条原通知"
            )
            pendingCancel.clear()
        }
        pendingCancelRunnable = r
        handler.postDelayed(r, CANCEL_GRACE_MS)
    }

    /**
     * 用户主动销毁（左右划走大胶囊 / 花上滑删 / 宿主那侧划走）：
     * 这些路径没有撤回胶囊，所以立刻撤原通知，不进待撤表。
     */
    private fun cancelSourceNotificationsNow(reason: String) {
        if (!IslandPrefs.load(this).clearNotifOnDismiss) return
        val keys = IslandInbox.all()
            .filter { !it.pinned }
            .mapNotNull { it.notifKey.takeIf { k -> k.isNotBlank() } }
        if (pendingCancel.isNotEmpty()) {
            pendingCancelRunnable?.let { handler.removeCallbacks(it) }
            pendingCancelRunnable = null
            pendingCancel.clear()
        }
        keys.forEach { runCatching { IslandNotificationListener.cancelFrom(this, it) } }
        IslandTapDiag.recordEvent(
            this, "CLICK", "清通知", "App",
            "主动销毁（$reason）撤原通知 ${keys.size} 条"
        )
    }

    /** 撤回：胶囊回来了，原通知一条都不能撤 */
    private fun cancelPendingNotifyClear(reason: String) {
        if (pendingCancel.isEmpty()) return
        pendingCancelRunnable?.let { handler.removeCallbacks(it) }
        pendingCancelRunnable = null
        val n = pendingCancel.size
        pendingCancel.clear()
        IslandTapDiag.recordEvent(this, "CLICK", "清通知", "App", "撤回，保留 $n 条原通知（$reason）")
    }

    private fun showContactLayer(p: InboxPanelView, pkg: String, user: Int = 0) {
        settleRowPanelPendingClear("App 联系人层展开")
        panelMode = 2
        panelPkg = pkg
        panelUser = user
        p.bindSharedTimer()
        p.showContacts(
            pkg = pkg,
            user = user,
            conversations = IslandInbox.conversationsOf(pkg, user),
            onPick = { conv ->
                openConversation(conv, "联系人行")
            },
            onSwipeDelete = { conv ->
                InboxMutation.deleteConversation(
                    inboxSink, conv,
                    InboxMutation.Surface.LOCAL_PANEL, "本地联系人行划走"
                )
            },
            onClearAll = { clearLayerScope(2, pkg, user) }
        )
    }

    /** 面板开着时来了新消息：400ms 合并一次，原地重建这一层（新胶囊自动排进来） */
    private fun schedulePanelRefresh() {
        if (pendingRefresh) return
        pendingRefresh = true
        handler.postDelayed({
            pendingRefresh = false
            if (rowApiActive) {
                refreshApiPanel()
                return@postDelayed
            }
            val p = panel ?: return@postDelayed
            if (!p.isShowing()) return@postDelayed
            when (panelMode) {
                1 -> showAppLayer(p)
                2 -> showContactLayer(p, panelPkg, panelUser)
                else -> {}
            }
        }, 400L)
    }

    private fun appLabelOf(pkg: String): String = runCatching {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** 点列表里的某一条：跳应用 + 删这一条 */
    private fun openAndRemove(message: IslandMessage) {
        IslandLaunch.open(this, message.pending, message.pkg, message.push)
        shown = null
        InboxMutation.deleteMessage(
            inboxSink, message,
            InboxMutation.Surface.NONE, 1, "点列表消息"
        )
    }

    /**
     * dev-927：把 VPN 状态通知误收进收纳队列的旧胶囊清掉（不撤系统通知，也不弹撤回）。
     * 清完按当前承载面刷新：空了走整组收尾，宿主面板/API 小面板/本地小面板各自原地刷新，
     * 避免旧 VPN 胶囊继续留在花轮播或胶囊盒里飘来飘去。
     */
    private fun cleanVpnInboxEntries(pkg: String, source: String) {
        val removed = IslandInbox.removeVpnEntries(pkg)
        if (removed <= 0) return
        IslandInbox.persist(this)
        val left = IslandInbox.size
        island.setBadge(left)
        DockBus.setBadge(left)
        if (left == 0) {
            afterInboxChanged()
        } else {
            if (hostPanelActive) afterHostPanelChange()
            else schedulePanelRefresh()
            syncHostFlower()
        }
        IslandTapDiag.recordEvent(
            this, "REMOVE", "VPN残留胶囊", "VPNClean",
            "src=$source pkg=$pkg 清理=$removed 剩=$left"
        )
    }

    /** 队列变了：角标重算、花跟着收或留 */
    private fun afterInboxChanged() {
        val left = IslandInbox.size
        island.setBadge(left)
        DockBus.setBadge(left)
        panel?.hide()
        if (rowApiActive || rowPanel?.isShowing() == true) hideApiPanel("队列变化")
        abandonLocalWindow()
        syncHostFlower()
    }

    /**
     * 花的刷新请求入口。谁在屏、开还是收、角标几条，全部交给 [FlowerCarrier.refresh] 决定，
     * 这里只负责把「点花」和「点唱片」的回调挂上（回调依赖本服务的方法，不能下放）。
     */
    private fun syncHostFlower() {
        if (IslandInbox.size > 0 || DockBus.mediaDocked || DockBus.musicLive) {
            DockBus.messageTap = { openPanelFromFlower() }
            if (DockBus.mediaDocked || DockBus.musicLive) {
                DockBus.mediaTap = { openPanelFromFlower() }
            }
        }
        FlowerCarrier.refresh(this, "队列/播放态")
    }

    /**
     * 点「大胶囊」：跳转应用 → 删掉这条 → 同应用还有就接着显示下一条，没有就收成小花。
     */
    private fun onBigCapsuleTap() {
        IslandTapDiag.record(this, "点消息胶囊")
        val message = shown ?: return
        IslandTapDiag.recordEvent(
            this, "CLICK", "大胶囊", "App",
            "点消息 pkg=${message.pkg} user=${message.user} 音乐=${DockBus.mediaExpanded}"
        )
        val pi = message.pending
            ?: IslandNotificationListener.livePending(message.notifKey, message.pkg)
        val opened = IslandLaunch.open(this, pi, message.pkg, message.push)
        IslandTapDiag.recordEvent(
            this, "JUMP", "大胶囊会话", "App",
            "结果=${if (opened) "成功" else "失败"} pkg=${message.pkg} user=${message.user} pending=${pi != null}"
        )
        clearSourceNotification(message)
        IslandInbox.removeMessage(message)
        IslandInbox.persist(this)
        DockBus.setBadge(IslandInbox.size)
        shown = null
        IslandTapDiag.recordEvent(
            this, "REMOVE", "大胶囊消息", "App",
            "点击删除 pkg=${message.pkg} 队列=${IslandInbox.size}"
        )

        // 大胶囊不是队列：点掉当前这一条后只收当前，不自动换下一条。
        // 队列仍保留在小胶囊面板里，下一条新消息再来时才会重新进入这个单槽。
        IslandTapDiag.recordEvent(
            this, "HIDE", "大胶囊", "App",
            "点击删除后只收当前消息，不取下一条 队列=${IslandInbox.size}"
        )
        // 动画和小胶囊面板点击后一致：行依次右出 + 淡出，再摘窗收花。
        // 并且音乐岛不留在屏幕上——以前只收消息行，音乐还展开着，跟面板点击后的动作不一样。
        val big = BigCapsulePanelHost.peek()
        if (big?.hasWindow() == true) {
            big.collapseForJump()
        } else {
            IslandNotificationListener.hideMessageOnMedia()
        }
        abandonLocalWindow()
        syncHostFlower()
    }

    /** 把消息胶囊摆到收纳面板底边之下；面板刚显示时高度还没量出来，推迟一帧再校正 */
    private fun placeCapsuleBelowPanel() {
        // 已经收成花的旧窗不动：花走固定落位（FlowerSlot），让位只属于展开的消息胶囊。
        if (island.isFlowerMode()) return
        val gap = (8 * resources.displayMetrics.density).toInt()
        fun applyNow() {
            if (island.isFlowerMode()) return
            val below = rowPanel?.takeIf { it.isShowing() }?.bottomPx()
                ?: panel?.bottomPx() ?: return
            island.placeAtY(below + gap)
        }
        applyNow()
        handler.postDelayed(::applyNow, 60L)
        handler.postDelayed(::applyNow, 200L)
    }

    /**
     * 消息统一承载：App 大面板 → 宿主 2038 → 旧岛窗自绘（非魅族）。
     *
     * 单条消息不再特例走宿主：`showBigMessage` 先建一块只有一行的 MediaIslandView，
     * 和音乐/多行共用 CapsuleEntry、CapsuleLayoutArbiter、CapsuleCountdown。
     * 只有 App API 建窗失败才回到宿主广播；宿主回执超时再走旧岛窗。
     * 函数名保留，调用方不用跟着改。
     */
    private fun showMessageOnHostFirst(
        message: IslandMessage,
        onApiShown: (() -> Unit)? = null
    ) {
        val mode = IslandPrefs.carrierMode(this)
        // 强制 App 自绘：不走 API 主窗、不碰宿主，直接旧岛窗
        if (mode == IslandPrefs.CARRIER_APP) {
            IslandTapDiag.recordEvent(
                this, "ROUTE", "大胶囊", "CapsuleRouter",
                "承载模式=强制 App，直接旧岛窗 pkg=${message.pkg}"
            )
            showMessage(message, preview = false)
            return
        }
        // 统一路由：已经有一组大面板时，先追加行，不再另开宿主单条窗。
        // 点花、测试台、无面板新消息都从这里过，避免只有通知入口修了、别的入口还另开。
        if (CapsuleRouter.shouldAppendBigPanel()) {
            IslandTapDiag.recordEvent(
                this, "ROUTE", "大胶囊", "CapsuleRouter",
                "宿主优先前发现 App 大面板，追加消息行 pkg=${message.pkg}"
            )
            if (showBigMessage(message, onApiShown)) return
            IslandTapDiag.recordEvent(
                this, "ROUTE", "大胶囊", "CapsuleRouter",
                "追加失败，继续宿主回落 pkg=${message.pkg}"
            )
        }
        // 统一承载：单条也先归 App 大面板，不再因为只有一条就另开宿主 2038。
        if (CapsuleRouter.preferUnifiedBigPanelForMessage()) {
            IslandTapDiag.recordEvent(
                this, "ROUTE", "大胶囊", "CapsuleRouter",
                "统一大面板优先，单条也进同一块面板（画手按注入开关定）pkg=${message.pkg}"
            )
            if (showBigMessage(message, onApiShown)) {
                // 宿主旧单条如果还挂着，收掉，避免屏上同时两枚。
                // 注入模式下不能发：这条 CLOSE target=BIG 会连"正在给 App 镜像用的宿主大胶囊"
                // 一起收掉。17:20:49.676 一发送，49.700 刚在屏的宿主大胶囊 49.704 就被收起，
                // 49.767 才重新在屏——4ms 的闪断；50.76 那次同样。
                // 单条注入由宿主大胶囊负责，旧单条根本不存在，这条命令纯属误伤。
                if (CapsuleRouter.hostAvailable(this) && !IslandPrefs.load(this).hostBigInject) {
                    IslandTapDiag.recordEvent(
                        this, "ROUTE", "大胶囊", "CapsuleRouter",
                        "统一大面板已起，撤宿主单条 pkg=${message.pkg}"
                    )
                    // 只撤宿主胶囊，宿主小面板若开着要保留；整扇 hide 会连面板一起收掉。
                    runCatching { IslandBridge.hideCapsule(this) }
                }
                return
            }
            IslandTapDiag.recordEvent(
                this, "ROUTE", "大胶囊", "CapsuleRouter",
                "App 大面板失败，准备回落 pkg=${message.pkg}"
            )
            // 强制模式下不回落：这一级起不来就留花，等下一局再试
            if (mode != IslandPrefs.CARRIER_AUTO) {
                // dev-1365 §19.536：强制不回落时把建窗失败原因直接带进测试台记录。
                val why = BigCapsulePanelHost.lastFailReason?.take(160) ?: "未知"
                IslandTapDiag.recordEvent(
                    this, "ROUTE", "大胶囊", "CapsuleRouter",
                    "承载模式=$mode 强制不回落，本次不换承载 pkg=${message.pkg} 因=$why"
                )
                return
            }
            // APP_LEGACY 还在屏时，真正的回落目标是旧岛窗，不是再开一扇宿主 2038。
            // 旧岛窗只能显示当前一条，不能追加行；这里先把新消息更新进去。
            if (CapsuleRouter.legacyBigActive() && legacyFallbackAllowed()) {
                IslandTapDiag.recordEvent(
                    this, "ROUTE", "大胶囊", "CapsuleRouter",
                    "APP_LEGACY 仍在，更新旧岛窗，不再另开宿主 pkg=${message.pkg}"
                )
                showMessage(message, preview = false)
                return
            }
            if (CapsuleRouter.legacyBigActive()) {
                IslandTapDiag.recordEvent(
                    this, "ROUTE", "大胶囊", "CapsuleRouter",
                    "APP_LEGACY 仍在但本机禁用旧窗，保持 App 承载 pkg=${message.pkg}"
                )
                return
            }
        }
        val seq = ++hostShowSeq
        pendingHostSeq = seq
        hostShowAckAt = 0L
        val prefs = IslandPrefs.load(this)
        IslandTapDiag.recordEvent(
            this, "HOST", "大胶囊", "App",
            "先交宿主注入 seq=$seq pkg=${message.pkg}"
        )
        IslandBridge.showToHost(
            this, message.title, message.text, message.pkg, message.pending,
            preview = false, snapshot = prefs, seq = seq, badge = IslandInbox.size
        )
        handler.postDelayed({
            if (pendingHostSeq != seq || hostShowAckAt != 0L) return@postDelayed
            pendingHostSeq = 0L
            IslandTapDiag.recordEvent(
                this, "HOST", "大胶囊", "App",
                "${HOST_SHOW_ACK_MS}ms 没等到宿主回执，回落 API pkg=${message.pkg}"
            )
            if (!showBigMessage(message, onApiShown)) {
                if (legacyFallbackAllowed()) {
                    IslandTapDiag.recordEvent(
                        this, "HOST", "大胶囊", "App",
                        "API 也没画出来，回落旧岛窗 pkg=${message.pkg}"
                    )
                    showMessage(message, preview = false)
                } else {
                    IslandTapDiag.recordEvent(
                        this, "HOST", "大胶囊", "App",
                        "API 也没画出来，Flyme 不落旧岛窗 pkg=${message.pkg}"
                    )
                }
            }
        }, HOST_SHOW_ACK_MS)
    }

    /**
     * 大胶囊统一入口：音乐在时消息挂在音乐下面，音乐不在时消息自己占一行；
     * 两条都收在同一扇大胶囊面板里。成功时静默撤掉旧的独立消息窗口。
     */
    private fun showBigMessage(
        message: IslandMessage,
        onEntered: (() -> Unit)? = null
    ): Boolean {
        // 强制 App 自绘：大胶囊走旧岛窗，不建 API 主窗
        if (IslandPrefs.carrierMode(this) == IslandPrefs.CARRIER_APP) return false
        if (showBigMessageAttempt(message, onEntered)) return true
        // API 是 Flyme 上 UI 注入失败后的唯一承载：一次失败先重建实例再试，
        // 不能直接落到旧岛窗（那扇窗在 Flyme 上已经禁用）。
        IslandTapDiag.recordEvent(
            this, "RECOVER", "大胶囊", "App",
            "API 首次建窗失败，重建实例重试 pkg=${message.pkg} " +
                "因=${BigCapsulePanelHost.lastFailReason?.take(140) ?: "未知"}"
        )
        BigCapsulePanelHost.reset()
        return showBigMessageAttempt(message, onEntered)
    }

    private fun showBigMessageAttempt(
        message: IslandMessage,
        onEntered: (() -> Unit)? = null
    ): Boolean {
        // 大胶囊面板是进程级唯一实例：监听器没连上也能由服务建，
        // 之后监听器接入音乐时复用同一块 rootStack，不再另开一扇消息窗。
        runCatching { ToneSignal.prefetchNow(this) }
        val bigPanel = BigCapsulePanelHost.obtain(this)
        val snapshot = IslandPrefs.load(this)
        val count = IslandInbox.countFor(message.pkg, message.user)
        val hadWindow = bigPanel.hasWindow()
        // 建窗这一段是整条消息链路里最容易把服务带走的：任何异常都吞掉并落链路，
        // 别让「一条通知」变成「整块胶囊盘没了、点什么都没反应」。
        IslandTapDiag.recordEvent(
            this, "STAGE", "大胶囊", "App",
            "建窗开始 hadWindow=$hadWindow count=$count user=${message.user}"
        )
        val ok = runCatching {
            if (hadWindow) {
                bigPanel.showMessage(message, count, { onBigCapsuleTap() }, snapshot.messageDwellMs)
            } else {
                bigPanel.showMessageOnly(
                    message, count, { onBigCapsuleTap() }, snapshot.messageDwellMs,
                    snapshot, onEntered
                )
            }
        }.onFailure {
            val err = "建窗抛异常 ${it.javaClass.simpleName}: ${it.message?.take(100)}"
            // dev-1365 §19.536：异常原因同步给测试台失败结论。
            BigCapsulePanelHost.lastFailReason = err
            IslandTapDiag.recordEvent(
                this, "CRASH", "大胶囊", "App",
                err
            )
        }.getOrDefault(false)
        IslandTapDiag.recordEvent(this, "STAGE", "大胶囊", "App", "建窗返回 ok=$ok")
        if (!ok) {
            val why = BigCapsulePanelHost.lastFailReason?.take(160) ?: "未知（无分支记录）"
            IslandTapDiag.recordEvent(
                this, "FALLBACK", "大胶囊", "App",
                "大面板失败 pkg=${message.pkg} 因=$why"
            )
            return false
        }
        if (hadWindow) {
            // 窗口本来就在：大胶囊只是新增一行，这一行自己左入 260ms，
            // 小胶囊的下移/新增要等它落位，不能同一帧一起动。
            onEntered?.let { handler.postDelayed(it, CapsuleSwipe.ENTER_MS + 40L) }
        }
        IslandTapDiag.recordEvent(
            this, "SCHED", "大胶囊面板", "BigCapsulePanelHost",
            "调度成功 pkg=${message.pkg} user=${message.user} ×${count}"
        )
        // 大面板自己持有当前消息；点它时 onBigCapsuleTap 读的就是这一条
        shown = message
        // 旧窗口如果已经收成花，就留着这朵花；只撤还挂着的独立消息大胶囊。
        // 旧岛窗压根没开的时候什么都不用撤：以前这里无条件调 dismissQuietly()，
        // 它会把 DockBus 那扇活着的花窗一起摘掉，2.5 秒后看门狗再补 —— 就是「新消息一弹、胶囊盘闪一下」。
        if (island.hasWindow() && !island.isFlowerMode()) island.dismissQuietly()
        return true
    }

    /**
     * 旧岛窗兜底只在非 Flyme 机型保留。
     * Flyme 上 UI 注入/API 都能接住，本地旧窗一旦画出来又会被宿主心跳 ACK 撤掉，
     * 表现就是「实心胶囊一闪而过」；所以这里直接禁掉，不再让它上屏。
     */
    private fun legacyFallbackAllowed(): Boolean =
        !RomCompat.isFlyme || IslandPrefs.carrierMode(this) == IslandPrefs.CARRIER_APP

    private fun showMessage(message: IslandMessage, preview: Boolean) {
        if (!legacyFallbackAllowed()) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "独立大胶囊", "本地旧窗",
                "Flyme 禁用旧岛窗兜底 pkg=${message.pkg}"
            )
            return
        }
        shown = message
        val prefs = IslandPrefs.load(this)
        island.setBadge(IslandInbox.size)
        island.show(
            title = message.title,
            text = message.text,
            pkg = message.pkg,
            pendingIntent = message.pending,
            config = prefs,
            preview = preview,
            animated = true
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 每次启动留一条：谁把它拉起来的，诊断里能直接看到，不用再靠猜
        // dev-843：带上「进程存活 + pid」——点击时刻→冻结时刻→这次 BOOT 时刻要能对着看：
        // 进程存活只有几秒 = 新拉起的进程；存活很久 = 还是同一进程被 startService 叫醒
        IslandTapDiag.recordEvent(
            this, "BOOT", "服务启动", "App",
            (if (intent == null) "系统复活（无 intent）"
            else "action=${intent.action?.substringAfterLast('.') ?: "?"}") +
                " ｜ 进程存活=${App.aliveSeconds()}s pid=${android.os.Process.myPid()}"
        )
        // dev-850：只要 onStartCommand 被送到（包括 onTaskRemoved 里 startForegroundService 的
        // 空 action），就必须在时限内再调一次 startForeground，否则系统抛
        // ForegroundServiceDidNotStartInTimeException 直接崩掉进程。
        // 10:19:54 那次就是这样死的：10:19:52 划掉任务 → onTaskRemoved → startForegroundService
        // → 空 action 没进任何分支、也没调 startForeground → 2.7 秒后 RemoteServiceException
        // 崩溃（退出原因 4=REASON_CRASH）。
        runCatching { startForegroundSafely() }
        if (intent?.action == ACTION_HEAL) {
            // 只看一件事：服务还活着没有。活着就把下次自愈排上，死了这条根本不会跑到
            startForegroundSafely()
            scheduleHeal()
            return START_STICKY
        }
        scheduleHeal()
        when (intent?.action) {
            // dev-850：系统复活的空 intent / onTaskRemoved 的自拉都走这里。
            // 以前落到最后的 START_NOT_STICKY：等于告诉系统「下次别再拉我」。
            null -> return START_STICKY
            IslandBridge.ACTION_OPEN_INBOX -> {
                val tapAt = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_TAP_AT, 0L)
                val duration = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_COLLAPSE_MS, 0L)
                openPanelFromFlower(
                    if (tapAt > 0L) tapAt else android.os.SystemClock.uptimeMillis(),
                    if (duration > 0L) duration else IslandPrefs.load(this).mediaCollapseMs
                )
                return START_STICKY
            }
            ACTION_VPN_STATE -> {
                // VPN / 代理：算大胶囊的一种，和下载胶囊同一个行槽。
                // showDownload 自带「已收起就只更新留存、不再自己弹回来」的状态机，
                // 所以每秒的速率刷新不会把胶囊一直顶出来。
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val pi = readPendingIntent(intent)
                val host = BigCapsulePanelHost.obtain(this)
                val ok = host.showDownload(
                    key = "vpn:$pkg",
                    pkg = pkg,
                    line1 = title.ifBlank { "VPN" },
                    line2 = text,
                    pct = -1,
                    onOpen = {
                        IslandLaunch.open(this@IslandOverlayService, pi, pkg, false)
                    }
                )
                IslandTapDiag.recordEvent(
                    this, "VPN", "大胶囊", "App",
                    "状态行 ok=$ok pkg=$pkg 文案=${text.take(18)}"
                )
                cleanVpnInboxEntries(pkg, "VPN 状态")
                return START_STICKY
            }
            ACTION_VPN_GONE -> {
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                if (!intent.getBooleanExtra(EXTRA_VPN_KEEP_ROW, false)) {
                    (BigCapsulePanelHost.peek() ?: BigCapsulePanelHost.obtain(this))
                        .hideVpnRow(pkg)
                }
                cleanVpnInboxEntries(pkg, "VPN 断开")
                IslandTapDiag.recordEvent(
                    this, "VPN", "大胶囊", "App", "断开，收掉状态行 pkg=$pkg"
                )
                return START_STICKY
            }
            ACTION_SHOW_ISLAND -> {
                // hook 转发的副本不带用户空间（默认算机主），分身通知会因此多出一条「微信」。
                // 监听器已连着时一律丢掉副本：它带 userId / key / PendingIntent，信息更全。
                if (intent.getBooleanExtra(EXTRA_FROM_HOOK, false) &&
                    IslandNotificationListener.connected
                ) {
                    IslandTapDiag.record(this, "忽略 hook 副本（监听器已在收）")
                    return START_STICKY
                }
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                val preview = intent.getBooleanExtra(EXTRA_PREVIEW, false)
                val user = intent.getIntExtra(EXTRA_USER, 0)
                val nav = intent.getBooleanExtra(EXTRA_NAV, false)
                val fromPush = intent.getBooleanExtra(EXTRA_PUSH, false)
                val notifKey = intent.getStringExtra(EXTRA_NOTIF_KEY).orEmpty()
                val noInbox = intent.getBooleanExtra(EXTRA_NO_INBOX, false)
                if (!preview) {
                    IslandTapDiag.recordEvent(
                        this, "RECV", "通知", "App",
                        "收到 pkg=$pkg user=$user key=${notifKey.take(18)} title=${title.take(14)}"
                    )
                }

                val pendingForInbox = readPendingIntent(intent)
                val code = intent.getStringExtra(EXTRA_CODE)
                val avatarBytes = intent.getByteArrayExtra(EXTRA_AVATAR)
                if (!preview) {
                    if (avatarBytes != null && avatarBytes.isNotEmpty()) {
                        runCatching {
                            val bmp = android.graphics.BitmapFactory
                                .decodeByteArray(avatarBytes, 0, avatarBytes.size)
                            if (bmp != null) {
                                IslandAvatarCache.put(
                                    IslandAvatarCache.key(pkg, user, title), bmp
                                )
                            }
                        }
                    }
                    val message = IslandMessage(
                        pkg, title, text, System.currentTimeMillis(),
                        pendingForInbox, pinned = !code.isNullOrBlank(), user = user,
                        notifKey = notifKey, nav = nav, push = fromPush
                    )
                    shown = message
                    if (noInbox) {
                        // VPN / 代理的状态通知：只弹一次，不进收纳。
                        // 不给角标、不落盘，5 秒自动收起后连小胶囊都不会留。
                        IslandTapDiag.recordEvent(
                            this, "ROUTE", "大胶囊", "VpnState",
                            "状态通知只弹不收纳 pkg=$pkg title=${title.take(14)}"
                        )
                        showBigMessage(message)
                        return START_STICKY
                    }
                    IslandInbox.add(message)
                    IslandInbox.persist(this)
                    // 统一路由：App 大面板已经开着时，新消息必须追加成一行，
                    // 不能另开宿主 2038。大面板只认 BigCapsulePanelHost 根窗，
                    // 不再靠 panel / rowPanel 两套局部状态拼判断。
                    if (!preview && CapsuleRouter.shouldAppendBigPanel()) {
                        island.setBadge(IslandInbox.size)
                        DockBus.setBadge(IslandInbox.size)
                        IslandTapDiag.recordEvent(
                            this, "ROUTE", "大胶囊", "CapsuleRouter",
                            "已有 App 大面板，追加消息行 pkg=$pkg 登记=${CapsuleRouter.registrySummary()}"
                        )
                        if (showBigMessage(message)) return START_STICKY
                        IslandTapDiag.recordEvent(
                            this, "ROUTE", "大胶囊", "CapsuleRouter",
                            "追加失败，继续走回落 pkg=$pkg"
                        )
                    }
                    // B：面板开着时，先把当前层刷成最新（可能多出一行蓝色胶囊），
                    // 等这一帧量完新高度，再把新消息大胶囊放到面板下面，避免它按旧底边落位后
                    // 被新补上来的那一行叠住。
                    val p = panel
                    val hostShowing = p?.isShowing() == true
                    // dev-872：小面板在屏就按 API 小面板走让位链路。rowApiActive 在大胶囊手势收起
                    // 「小胶囊保留」后可能已经是 false，再要求它 && 会把在屏的 AppRowPanel 当成
                    // 不存在：跳过「小胶囊先下移→大胶囊再入场」，新消息大胶囊直接压在没下移的小胶囊上。
                    val apiShowing = rowPanel?.isShowing() == true
                    if ((hostShowing || apiShowing) && !preview) {
                        // 面板展开时也遵守同一顺序：宿主在就先交宿主；宿主 500ms 没回执，
                        // 再由 showMessageOnHostFirst 落 API，并把面板重新让位。
                        if (CapsuleRouter.hostAvailable(this)) {
                            // 宿主胶囊画在状态栏，面板里的行/角标仍归 App：
                            // 先把这条刷新进面板，再交宿主，避免「胶囊有了、面板还是旧的三行」。
                            island.setBadge(IslandInbox.size)
                            DockBus.setBadge(IslandInbox.size)
                            if (hostShowing && p != null) {
                                p.cancelHideForNewMessage()
                                when (panelMode) {
                                    2 -> showContactLayer(p, panelPkg, panelUser)
                                    else -> showAppLayer(p)
                                }
                                p.postAfterLayout { if (p.isShowing()) p.reposition() }
                            }
                            if (apiShowing) {
                                refreshApiPanel()
                                rowPanel?.let { rp ->
                                    rp.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = false)
                                    rp.reposition(animated = true)
                                }
                                scheduleRowPanelGeometry()
                            }
                            showMessageOnHostFirst(message) {
                                // 宿主失败落 API 时行已经刷过，这里只补让位
                                if (hostShowing) {
                                    p?.postAfterLayout { if (p.isShowing()) p.reposition() }
                                }
                                if (apiShowing) {
                                    rowPanel?.let { rp ->
                                        rp.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = false)
                                        rp.reposition(animated = true)
                                    }
                                }
                            }
                            return START_STICKY
                        }
                        island.setBadge(IslandInbox.size)
                        DockBus.setBadge(IslandInbox.size)
                        // 已经在下移/收起的途中又来了新消息：先把收起撤掉，
                        // 否则会看到「小胶囊先右出、大胶囊后左入」。
                        if (hostShowing) p?.cancelHideForNewMessage()
                        // 已展开时的口径：小胶囊先下移让位 → 大胶囊入场 → 最后补这一行。
                        // 大胶囊窗口先建好停在屏外（deferEnter），等让位动画结束再放行。
                        val bigPanel = BigCapsulePanelHost.obtain(this)
                        val newWindow = !bigPanel.hasWindow()
                        if (newWindow) DockBus.deferEnter = true
                        // API 面板没有 InboxPanelView 的 holdPanel 标记，手动把让位锁住；
                        // 大胶囊入场的 watchdog 会等这个锁，避免面板还没下移就压上来。
                        if (apiShowing && newWindow) DockBus.holdPanelYield = true
                        val entered = showBigMessage(message) {
                            when {
                                hostShowing && p?.isShowing() == true -> {
                                    // 大胶囊已经落位：最后才把这一行刷新进列表。
                                    // 原地更新自己做「新增行」动画，这里不再重复播一次。
                                    when (panelMode) {
                                        2 -> showContactLayer(p, panelPkg, panelUser)
                                        else -> showAppLayer(p)
                                    }
                                    p.postAfterLayout { if (p.isShowing()) p.reposition() }
                                }
                                apiShowing && rowPanel?.isShowing() == true -> {
                                    // API 面板同理：大胶囊落位后再补新行，避免先补行把面板撑高
                                    refreshApiPanel()
                                    rowPanel?.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = false)
                                    rowPanel?.reposition(animated = true)
                                    scheduleRowPanelGeometry()
                                }
                            }
                        }
                        if (entered) {
                            if (newWindow) {
                                when {
                                    apiShowing -> {
                                        rowPanel?.let { rp ->
                                            rp.setGeometry(hostPanelY(), hostPanelWidth(), repositionNow = false)
                                            rp.reposition(animated = true) { bigPanel.startDeferredEnter() }
                                        } ?: bigPanel.startDeferredEnter()
                                    }
                                    hostShowing -> p?.reposition(animated = true) {
                                        bigPanel.startDeferredEnter()
                                    }
                                    else -> {
                                        // 注入+宿主小面板：面板的下移是宿主侧自己跑的 220ms，
                                        // 这里等它走完再放行大胶囊，顺序才是「先让位、后入场」。
                                        if (hostPanelActive) {
                                            handler.postDelayed({ bigPanel.startDeferredEnter() }, 220L)
                                        } else {
                                            bigPanel.startDeferredEnter()
                                        }
                                    }
                                }
                            }
                            return START_STICKY
                        }
                        DockBus.deferEnter = false
                        DockBus.holdPanelYield = false
                        p?.postAfterLayout {
                            if (!p.isShowing()) return@postAfterLayout
                            val below = p.bottomPx()?.plus((8 * resources.displayMetrics.density).toInt()) ?: -1
                            if (!legacyFallbackAllowed()) {
                                IslandTapDiag.recordEvent(
                                    this, "SKIP", "独立大胶囊", "本地旧窗",
                                    "Flyme 禁用旧岛窗兜底（面板下方）pkg=$pkg"
                                )
                                return@postAfterLayout
                            }
                            val prefs = IslandPrefs.load(this)
                            island.show(
                                title = title,
                                text = text,
                                pkg = pkg,
                                pendingIntent = pendingForInbox,
                                config = prefs,
                                preview = false,
                                animated = true,
                                yOverridePx = below
                            )
                            placeCapsuleBelowPanel()
                        }
                        return START_STICKY
                    }

                    // 没有面板时：宿主注入在就先交宿主，失败再 API，最后旧岛窗。
                    if (CapsuleRouter.hostAvailable(this)) {
                        showMessageOnHostFirst(message)
                        return START_STICKY
                    }
                    // 没有面板时也一样：消息进大胶囊面板，不再另开一扇消息窗口。
                    // 监听器没起来时才继续走宿主/本地旧路径。
                    if (showBigMessage(message)) return START_STICKY
                }

                code?.takeIf { it.isNotBlank() }?.let { copyCode(it) }

                val prefs = IslandPrefs.load(this)
                val config = IslandPrefs.Snapshot(
                    yDp = intent.getIntExtra(EXTRA_Y_DP, prefs.yDp),
                    xDp = intent.getIntExtra(EXTRA_X_DP, prefs.xDp),
                    widthPercent = intent.getIntExtra(EXTRA_WIDTH_PERCENT, prefs.widthPercent),
                    dockDp = intent.getIntExtra(EXTRA_DOCK_DP, prefs.dockDp),
                    dockXDp = IslandBridge.dockXExtra(intent, prefs.dockXDp),
                    dockYDp = IslandBridge.dockYExtra(intent, prefs.dockYDp),
                    messageDwellMs = prefs.messageDwellMs,
                    mediaCollapseMs = prefs.mediaCollapseMs,
                    animationsEnabled = prefs.animationsEnabled
                )
                val pending = readPendingIntent(intent)

                if (IslandPrefs.systemUiHost(this)) {
                    IslandTapDiag.recordEvent(
                        this, "SHOW", "宿主大胶囊", "StatusBarIsland/宿主",
                        "pkg=$pkg preview=$preview 走宿主"
                    )
                    // 先请 SystemUI 进程渲染（系统窗口类型，能压住状态栏）。
                    // 曾经收到过类型 >2000 的回执，就不再本地补渲染：两边同时画会叠出双花、闪一下又消失。
                    val trusted = isHostTrusted()
                    hostAckAt = 0L
                    IslandBridge.showToHost(this, title, text, pkg, pending, preview, config)
                    if (!trusted) {
                        handler.postDelayed({
                            if (hostAckAt == 0L) {
                                Log.d("DynamicIsland", "host ack timeout, fallback to local window")
                                renderLocal(title, text, pkg, pending, config, preview)
                            }
                        }, 500L)
                    }
                } else {
                    renderLocal(title, text, pkg, pending, config, preview)
                }
            }
            ACTION_HIDE_PREVIEW -> {
                island.hidePreviewIfShowing()
            }
            ACTION_TEST_CAPSULE -> {
                runCatching { handleTestCapsule(intent.getStringExtra(EXTRA_TEST_KIND).orEmpty()) }
                return START_STICKY
            }
            ACTION_HIDE_ISLAND -> {
                panel?.hide()
                island.hide()
                DockBus.messageTap = { openPanelFromFlower() }
                FlowerCarrier.refresh(this, "隐藏岛")
            }
            IslandBridge.ACTION_OPEN_PANEL -> toggleControlPanel()
            IslandBridge.ACTION_SHOW_FLOWER -> {
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                val pending = readPendingIntent(intent)
                if (title.isNotBlank() || text.isNotBlank()) {
                    IslandInbox.add(
                        IslandMessage(pkg, title, text, System.currentTimeMillis(), pending)
                    )
                    IslandInbox.persist(this)
                }
                val snapshot = IslandPrefs.load(this)
                DockBus.messageTap = { openPanelFromFlower() }
                FlowerCarrier.refresh(this, "测试开花")
            }
        }
        return START_NOT_STICKY
    }

    /**
     * 宿主此刻是否真的在画：窗口类型 >2000、回执 10 分钟内、自报活窗数 > 0。
     * 只要不满足就当注入失败——消息不再干等一个不会应答的宿主，直接由 App 自己画。
     */
    private fun isHostTrusted(): Boolean = IslandPrefs.hostInjected(this)

    /** 记下宿主回执：谁应答、用的哪个窗口类型，主界面直接读出来给用户看 */
    private fun saveHostState(windowType: Int) {
        if (windowType == 0) return
        getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
            .putLong(IslandPrefs.KEY_HOST_ACK_AT, System.currentTimeMillis())
            .putInt(IslandPrefs.KEY_HOST_WINDOW_TYPE, windowType)
            .apply()
    }

    /** 验证码自动进剪贴板；系统限制后台写剪贴板时只提示，不阻断收纳 */
    private fun copyCode(code: String) {
        val ok = runCatching {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("验证码", code))
        }.isSuccess
        runCatching {
            android.widget.Toast.makeText(
                this,
                if (ok) "验证码 $code 已复制" else "验证码 $code（复制被系统拦，请手动记）",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    // ------------------------------------------------------------- 测试台
    //
    // 六个键 + 一个「4 大 + 4 小同拍」：全部调真实渲染器（MediaIslandView /
    // AppRowPanel / DockBus），不另造一套测试窗 —— 要测的就是线上那一套。

    /** 测试通话的自动挂断：常驻行=通话会把整组回缩全挡住，测别的胶囊时就成了死结 */
    private var testCallHangup: Runnable? = null
    /** 宿主大胶囊 POC：测试快照的单调 revision */
    private var hostBigRevision = 0L
    /** 上一次回传的逐行模糊状态：只在变化时单独记一行，免得 ACK 太长被截断 */
    private var lastHostBigBlur = ""
    private var lastHostBlurProbeEvent = ""

    /**
     * dev-1352 §19.523：测试台时间线只显示 detail 前 46 字，原始回传前缀
     * （“逐行区域(layout落定)：已下发 3 区（成功(SurfaceControl,float[][])）”）会把
     * 根屏/区数组全部截掉。这里压成坐标优先短行：[tag] N区✓ 根x,y [首区] 因。
     */
    private fun compactBlurProbeForTimeline(raw: String): String {
        if (raw.contains("逐行心跳")) {
            val tick = Regex("""心跳[（(](\d+)ms""").find(raw)?.groupValues?.get(1)
            val rows = Regex("""(\d+)行""").find(raw)?.groupValues?.get(1)
            val move = Regex("""移=(\d)""").find(raw)?.groupValues?.get(1)
            val age = Regex("""下发龄=(-?\d+)ms""").find(raw)?.groupValues?.get(1)
            val sig = Regex("(同签|变签|空签|空行)").find(raw)?.value
            val bg = Regex("""bg=([^| ]+)""").find(raw)?.groupValues?.get(1)
                ?.replace("GlassPill", "GP")?.take(12)
            val parts = ArrayList<String>()
            if (tick != null) parts += "心${tick}ms"
            if (rows != null) parts += "${rows}行"
            if (move != null) parts += "移$move"
            if (age != null) parts += "龄${age}"
            if (sig != null) parts += sig
            if (bg != null) parts += bg
            return parts.joinToString(" ").take(46)
        }
        val tag = Regex("逐行(?:区域|心跳)[（(]([^）)]*)[）)]").find(raw)?.groupValues?.get(1)?.trim()
            ?.replace("宿主", "")?.replace("落定", "")?.take(10)
        val n = Regex("""已下发\s*(\d+)\s*区""").find(raw)?.groupValues?.get(1)
        val ok = if (raw.contains("成功")) "✓" else if (raw.contains("失败")) "✗" else "?"
        val root = Regex("""根屏=(-?\d+),(-?\d+)""").find(raw)?.let { "${it.groupValues[1]},${it.groupValues[2]}" }
        val firstRect = Regex("""区=\[([^\]]+)\]""").find(raw)?.groupValues?.get(1)
            ?.replace(" ", "")?.take(23)
        val reason = Regex("""因=(.*?)(?:\s+(?:半径|高|区)=|$)""").find(raw)?.groupValues?.get(1)
            ?.trim()?.take(8)
        val parts = ArrayList<String>()
        if (!tag.isNullOrBlank()) parts += "[$tag]"
        if (n != null) parts += "${n}区$ok" else parts += ok
        if (root != null) parts += "根$root"
        if (firstRect != null) parts += "[$firstRect]"
        if (!reason.isNullOrBlank()) parts += "因$reason"
        if (parts.size <= 1) return raw.take(46)
        return parts.joinToString(" ").take(46)
    }

    private fun scheduleTestCallHangup(ms: Long = 12_000L) {
        testCallHangup?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            testCallHangup = null
            val shown = runCatching { BigCapsulePanelHost.peek()?.hideCall("测试自动挂断") }.getOrDefault(null)
            IslandTapDiag.recordEvent(
                this, "TEST", "电话胶囊", "CapsuleTest",
                "12s 自动挂断 callShowing=${shown != null}"
            )
        }
        testCallHangup = r
        handler.postDelayed(r, ms)
    }

    private fun handleTestCapsule(kind: String) {
        val snap = IslandPrefs.load(this)
        val big = runCatching { BigCapsulePanelHost.obtain(this) }.getOrNull()
        val testLabel = when (kind) {
            "music" -> "大胶囊·音乐岛"
            "download" -> "大胶囊·下载"
            "message" -> "大胶囊·新消息"
            "call" -> "大胶囊·电话"
            "app_rows" -> "应用小胶囊"
            "contact_rows" -> "联系人小胶囊"
            "burst" -> "4大+4小同拍"
            "clear" -> "复位"
            else -> kind
        }
        IslandTapDiag.recordEvent(this, "TEST", "测试台", "CapsuleTest", "执行：$testLabel")
        when (kind) {
            "clear" -> {
                // 测试台「复位」：只清测试假数据和测试胶囊，真实通知/真实音乐会话不删。
                // 顺序：先结束可能常驻拦截整块收起的测试通话，并清掉“收起后留存”的测试下载，
                // 再停假音乐、删测试消息，最后统一收大/小/宿主/拆窗承载并兜底清登记表。
                testCallHangup?.let { handler.removeCallbacks(it) }
                testCallHangup = null
                val beforeCount = IslandInbox.size
                val bigForReset = BigCapsulePanelHost.peek()
                runCatching { bigForReset?.hideCall("测试复位") }
                val downloadCleared = runCatching { bigForReset?.clearTestDownload() }.getOrDefault(false)
                CapsuleTest.stopMusic()
                BigCapsulePanelHost.clearFailReason()
                val remaining = CapsuleTest.clearSeed(this)
                CapsuleCountdown.cancelAll()
                closeBigCarriers("测试复位")
                closeSmallCarriers("测试复位", force = true)
                val swept = RowWindowRegistry.dismissAll()
                // 宿主大胶囊不经过 App 行窗登记表：再显式发一帧空快照，避免宿主残留。
                hostBigRevision += 1
                runCatching {
                    IslandBridge.hostBigSnapshot(
                        this,
                        HostBigSnapshot(
                            revision = hostBigRevision,
                            visible = false,
                            yPx = -1,
                            widthPx = -1,
                            rows = emptyList()
                        )
                    )
                }
                runCatching { IslandBridge.panelHide(this) }
                runCatching { IslandBridge.hideCapsule(this) }
                island.setBadge(remaining)
                DockBus.setBadge(remaining)
                FlowerCarrier.refresh(this, "测试复位")
                IslandTapDiag.recordEvent(
                    this, "TEST", "测试台", "CapsuleTest",
                    "复位：测试消息=${beforeCount - remaining} 剩余队列=$remaining " +
                        "测试下载=$downloadCleared 兜底清窗=$swept 大/小/宿主承载已收"
                )
            }
            "music" -> {
                val ctrl = CapsuleTest.startMusic(this)
                val ok = ctrl != null && big?.showBest(
                    ctrl, null, ctrl.packageName ?: packageName, snap, force = true
                ) == true
                if (!ok) testBigMessage()
            }
            "download" -> {
                val (pkg, name) = CapsuleTest.appPool(this).random()
                big?.showDownload(
                    key = "test-dl-${System.currentTimeMillis()}",
                    pkg = pkg,
                    line1 = "$name 正在下载",
                    line2 = "${CapsuleTest.TAG}${CapsuleTest.digits5()}",
                    pct = (5..95).random(),
                    onOpen = null
                )
            }
            "message" -> testBigMessage()
            "call" -> {
                val (pkg, name) = CapsuleTest.appPool(this).random()
                big?.showCall(
                    key = "test-call-${System.currentTimeMillis()}",
                    pkg = pkg,
                    caller = "$name · ${CapsuleTest.randomContact()}",
                    status = "来电",
                    canAnswer = true,
                    canEnd = true,
                    answered = false,
                    onAnswer = null,
                    onEnd = { runCatching { big.hideCall("测试挂断") } },
                    onOpen = null,
                    onSpeaker = null
                )
                scheduleTestCallHangup()
            }
            // 单行同样走 App 真实链路：直塞快照 App 没有这局模型，行内按钮/计时/收起全测不到
            "host_big_1" -> testBigMessage()
            // 二行必须走 App 的真实链路：以前 here 直塞 hostBigSnapshot，App 没有这局的模型，
            // 划走一行只有事件回来、没人改行序，宿主永远等不到「剩几行、在哪」的新快照 ——
            // 看起来就是「上方收走、下方不补位」（17:34 那局）。
            "host_big_2" -> {
                val (pkg, name) = CapsuleTest.appPool(this).random()
                big?.showDownload(
                    key = "test-dl-${System.currentTimeMillis()}",
                    pkg = pkg,
                    line1 = "$name 正在下载",
                    line2 = "${CapsuleTest.TAG}${CapsuleTest.digits5()}",
                    pct = (5..95).random(),
                    onOpen = null
                )
                testBigMessage()
            }
            // 四行也走 App 真实链路（和 host_big_2 同一个理由）：直塞快照 App 没有这局模型，
            // 划走一行只回来事件、没人改行序，四行满载的补位/计时永远测不到。
            // 顺序按 App 的行序建：通话 → 音乐 → 下载 → 消息。
            "host_big_4" -> {
                val (pkg, name) = CapsuleTest.appPool(this).random()
                val ctrl = CapsuleTest.startMusic(this)
                if (ctrl != null) {
                    big?.showBest(ctrl, null, ctrl.packageName ?: packageName, snap, force = true)
                }
                big?.showDownload(
                    key = "test-dl-${System.currentTimeMillis()}",
                    pkg = pkg,
                    line1 = "$name 正在下载",
                    line2 = "${CapsuleTest.TAG}${CapsuleTest.digits5()}",
                    pct = (5..95).random(),
                    onOpen = null
                )
                big?.showCall(
                    key = "test-call-${System.currentTimeMillis()}",
                    pkg = pkg,
                    caller = "$name · ${CapsuleTest.randomContact()}",
                    status = "来电",
                    canAnswer = true,
                    canEnd = true,
                    answered = false,
                    onAnswer = null,
                    onEnd = { runCatching { big?.hideCall("测试挂断") } },
                    onOpen = null,
                    onSpeaker = null
                )
                // 不自动挂断：四行要能停在屏上让你慢慢划，测完点「清空」收
                testBigMessage()
            }
            "host_big_off" -> {
                hostBigRevision += 1
                IslandBridge.hostBigSnapshot(
                    this,
                    HostBigSnapshot(
                        revision = hostBigRevision,
                        visible = false,
                        yPx = -1,
                        widthPx = -1,
                        rows = emptyList()
                    )
                )
                IslandTapDiag.recordEvent(this, "TEST", "宿主大胶囊", "CapsuleTest", "发送收起")
            }
            "app_rows" -> {
                CapsuleTest.seedApps(this, apps = 4, perApp = 4)
                openTestPanel(layer = 1)
            }
            "contact_rows" -> {
                val pool = CapsuleTest.seedContacts(this, apps = 1, perApp = 4)
                openTestPanel(layer = 2, pkg = pool.firstOrNull()?.first.orEmpty())
            }
            "burst" -> testBurst(sequential = false)
            "burst_seq" -> testBurst(sequential = true)
            "tap_pill" -> {
                // 只用 root 点一下状态栏那颗胶囊，不自己发实况 ——
                // 胶囊由百度地图等真实 App 生成，模块只负责代手点开。
                runCatching { tapLivePill() }
                handler.postDelayed({
                    runCatching { LiveReserve.sampleInsets(this) }
                    IslandTapDiag.recordEvent(
                        this, "TEST", "实况自测", "CapsuleTest",
                        "6s后 ${LiveReserve.heightDiag(this)} ｜ 行底=${LiveReserve.rowDiagText()}"
                    )
                }, 6000L)
            }
            "live_auto" -> {
                // 发一条实况，然后自己把这颗胶囊点开 —— 卡展开会吃掉触摸，
                // 所以这一步只能由 root 代劳，人只需要按一次按钮。
                val sent = runCatching { FlymeLiveCapsule.postRows(this, 1) }.getOrDefault(0)
                IslandTapDiag.recordEvent(this, "TEST", "实况自测", "CapsuleTest", "自动点开 发=${sent > 0}")
                handler.postDelayed({ runCatching { tapLivePill() } }, 1400L)
                handler.postDelayed({
                    runCatching { LiveReserve.sampleInsets(this) }
                    IslandTapDiag.recordEvent(
                        this, "TEST", "实况自测", "CapsuleTest",
                        "8s后 ${LiveReserve.heightDiag(this)} ｜ 行底=${LiveReserve.rowDiagText()}"
                    )
                }, 8000L)
            }
            "live", "live_1", "live_2" -> {
                val rows = if (kind == "live_2") 2 else 1
                val sent = runCatching { FlymeLiveCapsule.postRows(this, rows) }.getOrDefault(0)
                val ok = sent > 0
                IslandTapDiag.recordEvent(this, "TEST", "实况自测", "CapsuleTest", "发=$ok")
                handler.postDelayed({
                    runCatching { LiveReserve.sampleInsets(this) }
                    IslandTapDiag.recordEvent(
                        this, "TEST", "实况自测", "CapsuleTest", "2s后 ${LiveReserve.heightDiag(this)}"
                    )
                    IslandTapDiag.recordEvent(
                        this, "TEST", "实况自测", "CapsuleTest",
                        "行数=${LiveReserve.rows} ｜ 自检 ${FlymeLiveCapsule.selfCheck(this)}"
                    )
                }, 2000L)
            }
            "live_off" -> runCatching { FlymeLiveCapsule.cancel(this) }
            "download_off" -> {
                val cleared = runCatching { big?.clearTestDownload() == true }.getOrDefault(false)
                IslandTapDiag.recordEvent(this, "TEST", "下载行", "CapsuleTest", "测试清除=$cleared")
            }
            "host_close_small", "host_close_all" -> {
                // 模拟宿主来源的 CLOSE：广播仍发到模块包，由 App 自己的命令入口处理。
                // 这不是实际宿主操作，只验证“App 收到 from=HOST CLOSE 后不回发”的 366 分支。
                val target = if (kind == "host_close_small") {
                    CapsuleCommandBus.TARGET_SMALL
                } else {
                    CapsuleCommandBus.TARGET_ALL
                }
                // 两步：先让真实宿主收掉自己那份（App→HOST，origin=APP），
                // 再模拟宿主把 CLOSE 回执到 App（origin=HOST），验证 366 的 App 侧不回发。
                val hostId = CapsuleCommandBus.send(
                    this,
                    toSystemUi = true,
                    origin = CapsuleCommandBus.ORIGIN_APP,
                    target = target,
                    command = CapsuleCommandBus.CMD_CLOSE,
                    reason = "测试台先让宿主收 $kind"
                )
                val appId = CapsuleCommandBus.send(
                    this,
                    toSystemUi = false,
                    origin = CapsuleCommandBus.ORIGIN_HOST,
                    target = target,
                    command = CapsuleCommandBus.CMD_CLOSE,
                    reason = "测试台模拟宿主回执 $kind"
                )
                IslandTapDiag.recordEvent(
                    this, "TEST", "测试台", "CapsuleCommand",
                    "模拟宿主 CLOSE target=${CapsuleCommandBus.targetName(target)} " +
                        "hostId=$hostId appId=$appId"
                )
            }
        }
    }

    /** 测试台发一条真消息：走 App 统一链路（宿主优先，API 失败再回落） */
    private fun testBigMessage() {
        val msg = CapsuleTest.newBigMessage(this)
        shown = msg
        IslandInbox.add(msg)
        IslandInbox.persist(this)
        island.setBadge(IslandInbox.size)
        DockBus.setBadge(IslandInbox.size)
        // 测试台也走真实统一链：单条先归 App 大面板，API 失败才回落宿主。
        if (CapsuleRouter.hostAvailable(this)) {
            showMessageOnHostFirst(msg)
        } else if (!showBigMessage(msg)) {
            showMessage(msg, preview = false)
        }
    }

    /** 只开小面板，不动大胶囊（单键测应用行 / 联系人行） */
    private fun openTestPanel(layer: Int, pkg: String = "") {
        val n = IslandInbox.size
        island.setBadge(n)
        DockBus.setBadge(n)
        val ok = if (layer == 2) {
            (hostPanelAvailable() && showContactLayerOnHost(pkg, 0)) ||
                (useApiPanel() && showContactLayerApi(pkg)) ||
                run {
                    val p = panel ?: InboxPanelView(this).also { panel = it }
                    showContactLayer(p, pkg)
                    true
                }
        } else {
            showAppPanelPreferred() || run {
                val p = panel ?: InboxPanelView(this).also { panel = it }
                showAppLayer(p)
                true
            }
        }
        // 测试记录直接显示在测试台窗口里：成功/失败都记一条，不静默。
        IslandTapDiag.recordEvent(
            this, "TEST",
            if (layer == 2) "联系人小胶囊" else "应用小胶囊", "CapsuleTest",
            "${if (ok) "展开成功" else "展开失败"} layer=$layer pkg=$pkg 队列=$n"
        )
    }

    /**
     * 一屏满载：音乐 / 通话 / 下载 / 消息 四行大胶囊 + 4 个应用行小胶囊。
     *
     * sequential=false：大、小面板同拍起跑，验统一左入。
     * sequential=true：先让大面板四行跑起来，1.6s 后再把小面板接上，
     * 验“后到的小面板”是否仍按统一几何贴在大胶囊下面，而不是抢跑/压上去。
     */
    private fun testBurst(sequential: Boolean = false) {
        val snap = IslandPrefs.load(this)
        val big = runCatching { BigCapsulePanelHost.obtain(this) }.getOrNull()
        runCatching {
            CapsuleTest.startMusic(this)?.let { ctrl ->
                big?.showBest(ctrl, null, ctrl.packageName ?: packageName, snap, force = true)
            }
            val (callPkg, callName) = CapsuleTest.appPool(this).random()
            big?.showCall(
                key = "test-call-${System.currentTimeMillis()}",
                pkg = callPkg,
                caller = "$callName · ${CapsuleTest.randomContact()}",
                status = "来电",
                canAnswer = true,
                canEnd = true,
                answered = false,
                onAnswer = null,
                onEnd = { runCatching { big.hideCall("测试挂断") } },
                onOpen = null,
                onSpeaker = null
            )
            scheduleTestCallHangup(15_000L)
            val (dlPkg, dlName) = CapsuleTest.appPool(this).random()
            big?.showDownload(
                key = "test-dl-${System.currentTimeMillis()}",
                pkg = dlPkg,
                line1 = "$dlName 正在下载",
                line2 = "${CapsuleTest.TAG}${CapsuleTest.digits5()}",
                pct = 37,
                onOpen = null
            )
            val msg = CapsuleTest.newBigMessage(this)
            IslandInbox.add(msg)
            IslandInbox.persist(this)
            big?.showMessage(msg, IslandInbox.size, {}, snap.messageDwellMs)
        }
        // 小面板：4 个应用 × 每个 4 个联系人，行的入场延迟压到 0。
        // 接续模式不在这里立刻跑，等大面板四行落位后再挂。
        val openSmall = {
            val pool = CapsuleTest.seedApps(this, apps = 4, perApp = 4)
            val n = IslandInbox.size
            island.setBadge(n)
            DockBus.setBadge(n)
            DockBus.panelEntryDelayMs = 0L
            val ok = if (useApiPanel()) showAppPanelPreferred() else {
                val p = panel ?: InboxPanelView(this).also { panel = it }
                showAppLayer(p)
                true
            }
            IslandTapDiag.recordEvent(
                this, "TEST", "满载", "CapsuleTest",
                "${if (sequential) "4大→4小接续" else "4大 + 4小同拍"} " +
                    "应用数=${pool.size} 队列=$n 面板=$ok"
            )
        }
        if (sequential) {
            val delay = 1600L
            IslandTapDiag.recordEvent(
                this, "TEST", "满载", "CapsuleTest",
                "先跑大面板四行，${delay}ms 后接小面板四行"
            )
            handler.postDelayed({ openSmall() }, delay)
        } else {
            openSmall()
        }
    }

    private fun renderLocal(
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        config: IslandPrefs.Snapshot,
        preview: Boolean
    ) {
        if (!legacyFallbackAllowed()) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "本地兜底胶囊", "本地旧窗",
                "Flyme 禁用旧岛窗兜底 pkg=$pkg preview=$preview"
            )
            return
        }
        // 最后一级兜底：旧岛窗，固定接，不再看开关。
        island.setBadge(IslandInbox.size)
        island.show(
            title = title,
            text = text,
            pkg = pkg,
            pendingIntent = pendingIntent,
            config = config,
            preview = preview,
            animated = true
        )
    }

    private var controlPanel: ControlPanelView? = null

    /** 宿主广播过来的游戏/视频隐藏态：只在 0→1 的那一刻收窗，重复广播不动 */
    private var gameSuppressExternal = false

    /** 点状态栏时间 → 弹出控制面板（消息 + 状态栏开关） */
    fun toggleControlPanel() {
        if (!IslandPrefs.controlPanelEnabled(this)) {
            IslandTapDiag.record(this, "控制面板已关闭，忽略这次弹出")
            controlPanel?.hide()
            return
        }
        controlPanel = controlPanel ?: ControlPanelView(this, systemWindow = false)
        controlPanel?.toggle()
    }

    /** 接收 SystemUI 宿主的回执，确认「接管状态栏」这条路真的有人接 */
    private fun onRemoteCapsuleTimer(intent: Intent) {
        val event = intent.getIntExtra(IslandBridge.EXTRA_CAPSULE_EVENT, 0)
        val duration = intent.getLongExtra(IslandBridge.EXTRA_CAPSULE_DURATION, CapsuleSwipe.AUTO_COLLAPSE_MS)
        val deadline = intent.getLongExtra(IslandBridge.EXTRA_CAPSULE_DEADLINE, 0L)
        when (event) {
            IslandBridge.CAPSULE_EVENT_SHOW -> CapsuleCountdown.remoteShow(duration, deadline)
            IslandBridge.CAPSULE_EVENT_DOWN -> CapsuleCountdown.remoteTouchDown()
            IslandBridge.CAPSULE_EVENT_UP -> CapsuleCountdown.remoteTouchUp(duration, deadline)
            IslandBridge.CAPSULE_EVENT_COLLAPSE -> CapsuleCountdown.remoteCollapse()
        }
    }

    /**
     * dev-854：宿主 → App 动作的统一入口。
     * 广播接收器（旧宿主走广播兜底）和 CapsuleClockProvider 的 binder 直连都调这里，
     * action/extras 跟原来广播完全一致。
     */
    private fun handleAckIntent(intent: Intent?, sentFromUid: Int = -1) {
        val action = intent?.action ?: return
        if (action == IslandBridge.ACTION_CAPSULE_TIMER) {
            onRemoteCapsuleTimer(intent)
            return
        }
        if (action == CapsuleCommandBus.ACTION) {
            onCapsuleCommand(intent)
            return
        }
        if (action == IslandBridge.ACTION_CARRIER_STATE) {
            val snapshot = CarrierSnapshot.fromIntent(intent) ?: return
            // 接收端按发布时间戳丢弃过期/重复帧：直连与广播兜底可能乱序到达，
            // 旧帧（例如大胶囊收起前的 y=920）绝不能把新帧盖回去
            val ck = "${snapshot.process}/${snapshot.role}/${snapshot.kind}/${snapshot.owner}/${snapshot.tag}"
            val seenAt = carrierSeenAt[ck]
            if (seenAt != null && snapshot.at > 0L && snapshot.at <= seenAt) return
            if (carrierSeenAt.size > 32) carrierSeenAt.clear()
            if (snapshot.at > 0L) carrierSeenAt[ck] = snapshot.at
            CarrierState.update(snapshot)
            // dev-844：这份快照是「发布那一刻」的矩形，广播可能迟到几百毫秒
            // （进程在后台时 BroadcastQueue 会排队）。迟到 >100ms 单独记一条，
            // 免得把「发布时的旧帧」当成「收到时这一刻的帧」读（09:24:06.787 那次）。
            val lag = android.os.SystemClock.uptimeMillis() - snapshot.at
            if (lag > 100L) {
                IslandTapDiag.recordEvent(
                    this@IslandOverlayService, "CARRIER", "跨进程承载", "CarrierState",
                    "广播迟到 ${lag}ms ${snapshot.owner}[${snapshot.tag}]"
                )
            }
            IslandTapDiag.recordEvent(
                this@IslandOverlayService, "CARRIER", "跨进程承载", "CarrierState",
                snapshot.summary()
            )
            if (snapshot.process == "APP" && snapshot.role == "BIG_PANEL") {
                scheduleRowPanelGeometry()
            }
            if (snapshot.process == "HOST" && snapshot.role == "BIG_PANEL" && !snapshot.visible) {
                // 宿主大胶囊收起后 CarrierState 才清掉旧底边。若小面板恰好在退场 230ms 里
                // 刚打开（或此前的补对齐已经用完），onMediaLayoutChanged 那几拍会拿到旧底边，
                // 面板就停在原大胶囊下方空出一整行。收到收起快照立刻按新底边再推一次几何，
                // 并在宿主真正摘完退场窗后补推两拍（合并可取消，按 y/w 去重）
                scheduleHostPanelResync()
            }
            return
        }
        if (action == IslandBridge.ACTION_HOST_BIG_CLOSED) {
            // 旧宿主（升级期）仍走旧 action；与 command 走同一个处理函数，避免两套逻辑。
            handleHostBigClosed(
                intent.getStringExtra(IslandBridge.EXTRA_REASON).orEmpty(),
                notifyHost = false
            )
            return
        }
        if (action == IslandBridge.ACTION_GLASS_REQUEST) {
            runCatching { GlassSnapshot.reshareToHost(this@IslandOverlayService) }
            return
        }
        if (action == IslandBridge.ACTION_LOCK_STATE) {
            val locked = intent.getBooleanExtra(IslandBridge.EXTRA_LOCKED, false)
            runCatching { GlassSnapshot.onLockState(locked, "SystemUI", this@IslandOverlayService) }
            return
        }
        if (action == IslandBridge.ACTION_HOST_BLUR_PROBE) {
            val text = intent.getStringExtra(IslandBridge.EXTRA_HOST_BLUR_PROBE)
            if (!text.isNullOrBlank()) {
                getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(IslandPrefs.KEY_HOST_BLUR_PROBE, text).apply()
                // dev-1351 §19.522：宿主逐行模糊回传同步进链路时间线（同值不重复记，避免补刷刷屏），
                // 测试台实时窗口里就能看到 根屏/区数组/因/补拍结果，不必再等完整诊断导出。
                if (text != lastHostBlurProbeEvent) {
                    lastHostBlurProbeEvent = text
                    runCatching {
                        IslandTapDiag.recordEvent(
                            this, "BLUR", "宿主逐行模糊", "RowBlurRegions",
                            compactBlurProbeForTimeline(text)
                        )
                    }
                }
                // dev-1358 §19.529：宿主心跳到达时，去 SF 侧核对一次「系统实际持有的模糊区域」
                // dev-1360 §19.531：改为任意逐行心跳都触发（内部 5s 冷却），面板刚展开也能抓一帧
                // dev-1361 §19.532：把宿主心跳原文带过去（App 进程 RowBlurRegions 计数恒为 0）
                if (text.contains("逐行心跳(")) {
                    // dev-1362 §19.533：区分定时心跳与删行/移窗运动帧触发（App 内仍 5s 冷却）
                    val probeReason = if (text.contains("运动帧")) "运动帧" else "逐行心跳"
                    runCatching { SfBlurProbe.request(this, probeReason, text) }
                }
            }
            return
        }
        if (action == IslandBridge.ACTION_STACK_PROBE) {
            val text = intent.getStringExtra(IslandBridge.EXTRA_STACK_PROBE)
            if (!text.isNullOrBlank()) {
                val key = if (intent.getBooleanExtra(IslandBridge.EXTRA_STACK_PROBE_BEST, false))
                    IslandPrefs.KEY_STACK_PROBE_BEST else IslandPrefs.KEY_STACK_PROBE
                val editor = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(key, text)
                editor.apply()
            }
            return
        }
        if (action == IslandBridge.ACTION_CONFIG) {
            // 底色/亮度在屏上被改：大胶囊和小面板都重刷一遍背景与文字对比度
            handler.post {
                runCatching { BigCapsulePanelHost.peek()?.refreshMaterials() }
                runCatching { panel?.refreshMaterials() }
                runCatching { rowPanel?.refreshMaterials() }
            }
            return
        }
        if (action == IslandBridge.ACTION_PANEL_EVENT) {
            onHostPanelEvent(intent)
            return
        }
        if (action == IslandBridge.ACTION_HOST_BIG_ACK) {
            val rev = intent.getLongExtra(IslandBridge.EXTRA_HOST_BIG_REVISION, 0L)
            val shown = intent.getBooleanExtra(IslandBridge.EXTRA_HOST_BIG_SHOWN, false)
            val path = intent.getStringExtra(IslandBridge.EXTRA_HOST_BIG_DRAW_PATH).orEmpty()
            val reason = intent.getStringExtra(IslandBridge.EXTRA_HOST_BIG_REASON).orEmpty()
            val f = CarrierFrame(
                intent.getIntExtra(IslandBridge.EXTRA_HOST_BIG_X, 0),
                intent.getIntExtra(IslandBridge.EXTRA_HOST_BIG_RECT_Y, 0),
                intent.getIntExtra(IslandBridge.EXTRA_HOST_BIG_W, 0),
                intent.getIntExtra(IslandBridge.EXTRA_HOST_BIG_H, 0)
            )
            val blur = intent.getStringExtra(IslandBridge.EXTRA_HOST_BIG_BLUR).orEmpty()
            dispatchHostBigAck(
                this@IslandOverlayService, rev, shown, path, reason, f,
                intent.getIntExtra(IslandBridge.EXTRA_HOST_BIG_ROW_COUNT, 0), blur, "广播"
            )
            return
        }
        if (action == IslandBridge.ACTION_PANEL_GROUP_DRAG) {
            // 宿主画的大胶囊在下划，小面板在 App 进程画：DockBus 那份静态跨不了进程，
            // 只能由这条广播把累计位移接过来（本进程没有面板时回调是 null，空转即可）
            DockBus.panelGroupDrag?.invoke(
                intent.getIntExtra(IslandBridge.EXTRA_PANEL_GROUP_OFFSET, 0)
            )
            return
        }
        if (action == IslandBridge.ACTION_PANEL_GROUP_RELEASE) {
            DockBus.panelGroupRelease?.invoke()
            return
        }
        if (action == IslandBridge.ACTION_HOST_BIG_EVENT) {
            dispatchHostBigEvent(
                this@IslandOverlayService,
                intent.getLongExtra(IslandBridge.EXTRA_HOST_BIG_REVISION, 0L),
                intent.getStringExtra(IslandBridge.EXTRA_HOST_BIG_ROW).orEmpty(),
                intent.getStringExtra(IslandBridge.EXTRA_HOST_BIG_EVENT).orEmpty(),
                "广播"
            )
            return
        }
        if (action == IslandBridge.ACTION_PANEL_ACK) {
            val svc = this@IslandOverlayService
            // 宿主回话了，不管画没画出来都先撤掉「没人应答」的兜底；
            // 画不出来由下面的 pendingHostFallback 走 600ms 宽限
            svc.hostAckWatchdog?.let { svc.handler.removeCallbacks(it) }
            svc.hostAckWatchdog = null
            val shown = intent.getBooleanExtra(IslandBridge.EXTRA_PANEL_SHOWN, false)
            val q = intent.getLongExtra(IslandBridge.EXTRA_PANEL_QUEUE_MS, -1L)
            val b = intent.getLongExtra(IslandBridge.EXTRA_PANEL_BUILD_MS, -1L)
            val backAt = intent.getLongExtra(IslandBridge.EXTRA_PANEL_SENT_AT, 0L)
            val back = if (backAt > 0L) android.os.SystemClock.uptimeMillis() - backAt else -1L
            // 宿主实测的「指令→首帧上屏」：单独一条回执带回来，只记日志不动状态
            IslandTapDiag.recordEvent(
                svc, "GLASS", "宿主小面板", "HostInboxPanel",
                (if (shown) "已画出" else "没画出来") +
                    " 排队=${q}ms 建=${b}ms 回传=${back}ms"
            )
            if (!shown) {
                // 宿主会先回一条「还没建」（排队/建/回传 都是 -1），紧接着才回真正的结果。
                // 以前把这条当失败，立刻落 API —— 结果宿主随后画成，屏上就是
                // 宿主面板 + API 行窗两层胶囊（11:44:07 那一局）。
                // 现在给 600ms 宽限：期间来一条 shown=true 就撤掉回落。
                svc.pendingHostFallback?.let { svc.handler.removeCallbacks(it) }
                val r = Runnable {
                    svc.pendingHostFallback = null
                    svc.hostPanelActive = false
                    IslandTapDiag.recordEvent(
                        svc, "FALLBACK", "小面板", "HostInboxPanel",
                        "宿主 600ms 内没画出来，回落公开 API"
                    )
                    val apiOk = when (svc.panelMode) {
                        2 -> svc.showContactLayerApi(svc.panelPkg, svc.panelUser)
                        else -> svc.showAppLayerApi()
                    }
                    if (!apiOk) {
                        val p = svc.panel ?: InboxPanelView(svc).also { svc.panel = it }
                        svc.showAppLayer(p)
                        p.bindSharedTimer()
                        if (p.isShowing()) {
                            CapsuleCountdown.showPanel(
                                p, { p.hide("计时") }, IslandPrefs.load(svc).messageDwellMs
                            )
                        }
                    }
                }
                svc.pendingHostFallback = r
                svc.handler.postDelayed(r, 600L)
            } else {
                // 宿主真的画成了：撤掉待定的回落，别让它 600ms 后再补一层 API
                svc.pendingHostFallback?.let { svc.handler.removeCallbacks(it) }
                svc.pendingHostFallback = null
            }
            return
        }
        if (action == IslandBridge.ACTION_HOST_SHOW_ACK) {
            val seq = intent.getLongExtra(IslandBridge.EXTRA_HOST_SHOW_SEQ, 0L)
            if (seq != 0L && seq == pendingHostSeq) {
                hostShowAckAt = System.currentTimeMillis()
                pendingHostSeq = 0L
                val drawPath = intent.getStringExtra(IslandBridge.EXTRA_HOST_DRAW_PATH).orEmpty()
                val drawType = intent.getIntExtra(IslandBridge.EXTRA_HOST_DRAW_TYPE, 0)
                IslandTapDiag.recordEvent(
                    this@IslandOverlayService, "HOST", "大胶囊", "宿主",
                    "宿主已画出，停止回落 seq=$seq 画法=${drawPath.ifBlank { "未上报" }} type=$drawType"
                )
            }
            return
        }
        if (action == IslandBridge.ACTION_HOST_ACK ||
            action == IslandBridge.ACTION_PONG
        ) {
            val prevAckAt = hostAckAt
            val nowWall = System.currentTimeMillis()
            hostAckAt = nowWall
            val type = if (action == IslandBridge.ACTION_PONG ||
                action == IslandBridge.ACTION_HOST_ACK
            ) {
                intent.getIntExtra(IslandBridge.EXTRA_WINDOW_TYPE, 0)
            } else 0
            if (action == IslandBridge.ACTION_PONG) {
                val diag = intent.getStringExtra(IslandBridge.EXTRA_HOST_DIAG)
                if (!diag.isNullOrBlank()) {
                    getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(IslandPrefs.KEY_HOST_DIAG, diag).apply()
                }
            }
            saveHostState(type)
            // 宿主自报活窗数：0 就不许 App 让位，否则屏幕上会一朵花都没有
            val hostWindows = intent.getIntExtra(IslandBridge.EXTRA_HOST_WINDOWS, -1)
            if (hostWindows >= 0) {
                getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                    .putInt(IslandPrefs.KEY_HOST_WINDOWS, hostWindows).apply()
            }
            // 通路二选一：宿主有活窗/注入层在画 → 本地撤干净；
            // 只有宿主真的没有画花的能力（既没窗、也不是 9999 注入）才允许 App 补花。
            // 之前只看 host_windows：宿主撤掉大胶囊窗口时回一条 0，App 就以为没人画，
            // 自己又开一朵 2038 花 —— 那朵在状态栏下面点不动，还会和注入花叠在一起。
            // dev-959：这一切都以「UI 注入这一级在不在」为前提（§18.10：接管状态栏 && 自动/强制UI）。
            // 关掉接管状态栏 / 切强制 API、强制 App 后，宿主可能还活着继续回 9999 心跳，
            // 那是旧口径的「宿主在画」——再 dismissQuietly 会把刚补上的本地花收掉。
            val uiAllowed = IslandPrefs.uiCarrierAllowed(this@IslandOverlayService)
            val want = IslandInbox.size > 0 || DockBus.mediaDocked || DockBus.musicLive
            val hostDrawsNow = type == 9999 || IslandPrefs.hostInjected(this@IslandOverlayService)
            if (uiAllowed && (hostWindows > 0 || hostDrawsNow)) {
                island.dismissQuietly()
                // 心跳自愈：宿主每 2 分钟回一条 ACK，这里把 App 的真实队列/音乐态
                // 重新推给它。宿主进程被重启、上一次 -1 把 lastBadge 清掉、
                // 或者收花广播丢了，都能靠这条把「16 条消息却没花 / 在播却没唱片」补回来。
                // dev-1319 §19.478：宿主开/收花窗都会回 ACK，旧代码收到就无脑 refresh → 又发 hostFlower →
                // 宿主再回 ACK，形成约 3 秒一轮「开花直连/画布注册」。改为只在三种情况补一次：
                // 宿主沉默 >5s 后重新回话（重启/心跳）、队列或播放态变化、或距上次自愈 ≥30s。
                if (type == 9999) {
                    val nowMono = android.os.SystemClock.elapsedRealtime()
                    val healExtra = ExtraRowApps.any()
                    val healKey = "${IslandInbox.size}|${DockBus.mediaDocked}|${DockBus.musicLive}|$healExtra"
                    val hostQuiet = prevAckAt == 0L || nowWall - prevAckAt > 5000L
                    if (hostQuiet || healKey != lastHealRefreshKey || nowMono - lastHealRefreshAt >= 30_000L) {
                        FlowerLoopDiag.event(
                            "Ack", "心跳自愈",
                            "quiet=$hostQuiet keyChange=${healKey != lastHealRefreshKey} age=${nowMono - lastHealRefreshAt} key=$healKey",
                            dedupeMs = 1000L
                        )
                        lastHealRefreshKey = healKey
                        lastHealRefreshAt = nowMono
                        FlowerCarrier.refresh(this@IslandOverlayService, "宿主心跳自愈")
                    }
                }
            } else if (uiAllowed && hostWindows == 0) {
                IslandTapDiag.record(this@IslandOverlayService, "宿主无活窗且非注入，App 补花")
                if (want) {
                    FlowerCarrier.refresh(this@IslandOverlayService, "宿主无活窗，App 补花")
                }
            }
            Log.d("DynamicIsland", "host ${if (action == IslandBridge.ACTION_PONG) "pong" else "ack"} type=$type")
        } else if (action == IslandBridge.ACTION_HOST_FLOWER_STATE) {
            intent.getStringExtra(IslandBridge.EXTRA_FLOWER_DIAG)
                ?.takeIf { it.isNotEmpty() }
                ?.let { DockBus.hostFlowerDiag = it }
            IslandPrefs.setHostFlowerVisible(
                this@IslandOverlayService,
                intent.getBooleanExtra(IslandBridge.EXTRA_HOST_FLOWER, false)
            )
            // 反向图标同步：宿主把它手里那份图标环带回来了。
            // 只有 App 自己的队列为空（ringBitmaps 取不到自有图标）时才会真的用上它。
            val hostIcons: ArrayList<android.graphics.Bitmap>? =
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra(IslandBridge.EXTRA_TOP_ICONS)
            if (hostIcons != null) {
                FlowerIcons.adoptHostFallback(hostIcons)
                DockBus.refreshIcons(this@IslandOverlayService)
            }
        } else if (action == IslandBridge.ACTION_CLEAR_INBOX) {
            // 宿主那边滑删了花：把队列一起清掉，别让角标和内容各说一套
            cancelSourceNotificationsNow("宿主划走")
            IslandInbox.wipe(this@IslandOverlayService)
            island.setBadge(0)
            DockBus.setBadge(0)
            island.dismissQuietly()
            IslandTapDiag.record(this@IslandOverlayService, "收到宿主滑删，已清空收纳")
        } else if (action == IslandBridge.ACTION_GAME_SUPPRESS) {
            // 宿主判定横屏游戏：App 这边的大面板、花、收纳面板一起收，
            // App 进程自己拿不到前台包名，只能听宿主的
            val on = intent.getBooleanExtra(IslandBridge.EXTRA_GAME_SUPPRESS, false)
            val video = intent.getBooleanExtra(IslandBridge.EXTRA_GAME_SUPPRESS_VIDEO, false)
            // 宿主在隐藏期间每 10s 补发一次（给半路起来的 App 进程对口径），
            // 重复的 on=true 只更新来源，不能再 hide 一遍——否则视频里那条 30% 胶囊会被打死
            val enter = on && !gameSuppressExternal
            gameSuppressExternal = on
            GameGuard.setExternal(on, video)
            IslandTapDiag.record(
                this@IslandOverlayService,
                when {
                    !on -> "退出横屏游戏/视频：恢复"
                    video -> "横屏视频：整套收起，新消息按 30% 透明度弹（花常隐）"
                    else -> "横屏游戏：整套收起，新消息不弹（花常隐）"
                }
            )
            if (enter) {
                resetGuardPullBaseline("host-enter")
                PullDiag.event(
                    "App", "GuardBase",
                    "src=host video=${if (video) "1" else "0"} " +
                        "peek=${if (GameGuard.rootPeekActive()) "1" else "0"} " +
                        "rem=${GameGuard.rootPeekRemainingMs()} ${LiveReserve.pullBaselineText()}",
                    dedupeMs = 100L
                )
                runCatching { island.hide() }
                panel?.let { runCatching { it.hide("横屏游戏") } }
                runCatching { BigCapsulePanelHost.peek()?.hide() }
                controlPanel?.let { runCatching { it.hide() } }
                // dev-960：非注入时胶囊盒是 DockBus 本地花窗，以前这个分支漏收它。
                // 统一走 FlowerCarrier.refresh：此刻 GameGuard.isSuppressed() 已为真 → 本地花一起收。
                runCatching { FlowerCarrier.refresh(this@IslandOverlayService, "进入横屏守护") }
            } else if (!on) {
                // dev-960：退出横屏守护，本地胶囊盒按队列/播放态当场恢复（以前要等下一条消息才回来）。
                runCatching { FlowerCarrier.refresh(this@IslandOverlayService, "退出横屏守护") }
            }
        } else if (action == IslandBridge.ACTION_REQUEST_CONFIG) {
            // 宿主刚起来、手里没有配置：把当前位置/尺寸补给它，花才不会按默认值画
            IslandBridge.updateConfig(this@IslandOverlayService, IslandPrefs.load(this@IslandOverlayService))
            IslandTapDiag.record(this@IslandOverlayService, "宿主索要配置，已补发")
        } else if (action == IslandBridge.ACTION_OPEN_PANEL) {
            toggleControlPanel()
        } else if (action == IslandBridge.ACTION_OPEN_INBOX) {
            val tapAt = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_TAP_AT, 0L)
            val duration = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_COLLAPSE_MS, 0L)
            openPanelFromFlower(
                if (tapAt > 0L) tapAt else android.os.SystemClock.uptimeMillis(),
                if (duration > 0L) duration else IslandPrefs.load(this@IslandOverlayService).mediaCollapseMs
            )
        } else if (action == IslandBridge.ACTION_MINI_JUMP_ACK) {
            // 只信系统进程的应答，别的应用发来的 ACK 不能把我们的小窗兜底吞掉
            val sender = sentFromUid
            val system = sender == 1000 || sender == 0
            if (system || sender == -1) {
                IslandLaunch.markMiniAck(
                    started = intent.getBooleanExtra(IslandBridge.EXTRA_STARTED, true),
                    reason = intent.getStringExtra(IslandBridge.EXTRA_REASON).orEmpty()
                )
            }
        }
    }

    private fun registerAckReceiver() {
        if (ackReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val sentFromUid = if (android.os.Build.VERSION.SDK_INT >= 34) {
                    runCatching { getSentFromUid() }.getOrDefault(-1)
                } else -1
                handleAckIntent(intent, sentFromUid)
            }
        }
        ackReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(IslandBridge.ACTION_HOST_ACK)
            addAction(IslandBridge.ACTION_HOST_SHOW_ACK)
            addAction(IslandBridge.ACTION_CARRIER_STATE)
            addAction(IslandBridge.ACTION_HOST_BIG_CLOSED)
            addAction(CapsuleCommandBus.ACTION)
            addAction(IslandBridge.ACTION_PONG)
            addAction(IslandBridge.ACTION_CAPSULE_TIMER)
            addAction(IslandBridge.ACTION_STACK_PROBE)
            addAction(IslandBridge.ACTION_HOST_BLUR_PROBE)
            addAction(IslandBridge.ACTION_PANEL_EVENT)
            addAction(IslandBridge.ACTION_PANEL_ACK)
            addAction(IslandBridge.ACTION_HOST_BIG_ACK)
            addAction(IslandBridge.ACTION_HOST_BIG_EVENT)
            addAction(IslandBridge.ACTION_PANEL_GROUP_DRAG)
            addAction(IslandBridge.ACTION_PANEL_GROUP_RELEASE)
            addAction(IslandBridge.ACTION_OPEN_PANEL)
            addAction(IslandBridge.ACTION_OPEN_INBOX)
            addAction(IslandBridge.ACTION_MINI_JUMP_ACK)
            addAction(IslandBridge.ACTION_HOST_FLOWER_STATE)
            addAction(IslandBridge.ACTION_LOCK_STATE)
            addAction(IslandBridge.ACTION_REQUEST_CONFIG)
            addAction(IslandBridge.ACTION_CLEAR_INBOX)
            addAction(IslandBridge.ACTION_GAME_SUPPRESS)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        }.onFailure { Log.d("DynamicIsland", "ack register failed: ${it.message}") }
    }

    private fun readPendingIntent(intent: Intent): PendingIntent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_PENDING_INTENT, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_PENDING_INTENT)
        }

    /**
     * 统一命令入口：宿主 → App 的 CLOSE/ACK，或 App 自己的回声 ACK。
     * 只有 CLOSE 会真正收承载，ACK 只记账，不会再反向触发第二笔 close。
     */
    private fun onCapsuleCommand(intent: Intent) {
        val id = intent.getStringExtra(CapsuleCommandBus.EXTRA_ID).orEmpty()
        val command = intent.getIntExtra(CapsuleCommandBus.EXTRA_COMMAND, 0)
        if (!CapsuleCommandBus.accept(id, command)) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "跨进程命令", "CapsuleCommand",
                "重复 command=$command id=$id"
            )
            return
        }
        val origin = intent.getStringExtra(CapsuleCommandBus.EXTRA_ORIGIN).orEmpty()
        val target = intent.getIntExtra(CapsuleCommandBus.EXTRA_TARGET, 0)
        val reason = intent.getStringExtra(CapsuleCommandBus.EXTRA_REASON).orEmpty()
        IslandTapDiag.recordEvent(
            this, "CMD", "跨进程命令", "CapsuleCommand",
            "收到 from=$origin ${CapsuleCommandBus.commandName(command)}" +
                " target=${CapsuleCommandBus.targetName(target)} id=$id reason=$reason"
        )
        if (command == CapsuleCommandBus.CMD_ACK) return
        if (command != CapsuleCommandBus.CMD_CLOSE) return
        when (target) {
            CapsuleCommandBus.TARGET_SMALL ->
                closeSmallCarriers(
                    "命令收起小面板[$reason]",
                    notifyHost = origin != CapsuleCommandBus.ORIGIN_HOST
                )
            CapsuleCommandBus.TARGET_BIG -> {
                if (CapsuleRouter.appBigCarrierActive()) {
                    IslandTapDiag.recordEvent(
                        this, "SKIP", "跨进程命令", "CapsuleCommand",
                        "CLOSE BIG reason=$reason，App 大面板仍在，保留"
                    )
                } else {
                    closeBigCarriers(
                        "命令收起大承载[$reason]",
                        notifyHost = origin != CapsuleCommandBus.ORIGIN_HOST
                    )
                }
            }
            CapsuleCommandBus.TARGET_ALL ->
                handleHostBigClosed(
                    reason,
                    notifyHost = origin != CapsuleCommandBus.ORIGIN_HOST
                )
        }
        // 回执用同一个 id、同一个 target；接收端按 (id, ACK) 去重，不会和 CLOSE 撞。
        CapsuleCommandBus.send(
            this, toSystemUi = true, origin = CapsuleCommandBus.ORIGIN_APP,
            target = target, command = CapsuleCommandBus.CMD_ACK,
            reason = "ack:$reason", commandId = id
        )
    }

    /** 宿主大胶囊/注入胶囊收起：App 小承载和本地旧大承载按同一生命周期收。 */
    private fun handleHostBigClosed(reason: String, notifyHost: Boolean = false) {
        // App 侧大承载还在时，宿主那条只是并存的单条；不能拿它的生命周期
        // 把 App 大面板/旧岛窗下面的小承载一起收掉。
        if (CapsuleRouter.appBigCarrierActive()) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "宿主大胶囊", "CapsuleLifecycle",
                "收起回告 reason=$reason，但 App 大面板仍在，保留小承载"
            )
            return
        }
        IslandTapDiag.recordEvent(
            this, "HOST", "宿主大胶囊", "CapsuleLifecycle",
            "收起回告 reason=$reason → 收小承载"
        )
        closeSmallCarriers("宿主大胶囊收起[$reason]", notifyHost = notifyHost)
        // 宿主收起时 App 没有 APP_API 大面板；如果还有本地旧岛窗，也走统一大承载入口收掉。
        closeBigCarriers("宿主大胶囊收起[$reason]", notifyHost = notifyHost)
    }

    private fun suppressHostEchoFor(ms: Long = 800L) {
        hostEchoSuppressedUntil = android.os.SystemClock.uptimeMillis() + ms
    }

    private fun hostEchoSuppressed(): Boolean =
        android.os.SystemClock.uptimeMillis() < hostEchoSuppressedUntil

    // ---------------- dev-1299：面板下拉 / 实况展开时展开胶囊全部右出 ----------------
    private var interruptPanelOpen = false
    private var interruptLiveOpen = false

    private fun onInterruptPanelExpanded(open: Boolean) {
        interruptPanelOpen = open
        CapsuleInterruptHold.setPanel(open)
        if (open) {
            dismissExpandedCapsulesForInterrupt("面板下拉")
        } else {
            IslandTapDiag.recordEvent(
                this, "INTERRUPT", "展开胶囊", "CapsuleInterrupt",
                "面板收起，解除保持（${CapsuleInterruptHold.stateText()}）"
            )
        }
    }

    private fun onInterruptLiveExpanded(open: Boolean) {
        interruptLiveOpen = open
        CapsuleInterruptHold.setLive(open)
        if (open) {
            dismissExpandedCapsulesForInterrupt("实况展开")
        } else {
            IslandTapDiag.recordEvent(
                this, "INTERRUPT", "展开胶囊", "CapsuleInterrupt",
                "实况收起，解除保持（${CapsuleInterruptHold.stateText()}）"
            )
        }
    }

    /** 所有展开的大/小胶囊统一右出；花与胶囊盒保持原样 */
    private fun dismissExpandedCapsulesForInterrupt(reason: String) {
        IslandTapDiag.recordEvent(
            this, "HIDE", "整组退出", "CapsuleInterrupt",
            "触发=$reason 保持=${CapsuleInterruptHold.stateText()} 登记=${CapsuleRouter.registrySummary()}"
        )
        CapsuleCountdown.cancelAll()
        // App 大胶囊（含通话常驻）：强制右出
        runCatching { BigCapsulePanelHost.peek()?.exitAllRightForInterrupt(reason) }
        // 旧独立大胶囊窗（非花态）按原收起
        runCatching {
            if (::island.isInitialized && island.hasWindow() && !island.isFlowerMode()) island.hide()
        }
        // App 小胶囊面板/行面板：既有 hide 即逐行右出
        runCatching { panel?.hide(reason) }
        runCatching { rowPanel?.hide(reason) }
        // 宿主注入的大胶囊/小面板：宿主侧既有右出收起
        runCatching { IslandBridge.hideCapsule(this) }
        runCatching { IslandBridge.panelHide(this) }
    }

    /**
     * 整组计时到点的统一兜底：不再直接 island.hide() / panel.hide() 各收各的。
     * 先收 App API 大面板，再收旧岛窗展开态（花态保留），小承载走 closeSmallCarriers，
     * 宿主那份只发一条 hideCapsule/panelHide，避免和各 action 的收起路径重复。
     */
    private fun closeVisibleCarriers(reason: String) {
        IslandTapDiag.recordEvent(
            this, "TIMER", "整组", "CapsuleLifecycle",
            "到点统一兜底 reason=$reason 登记=${CapsuleRouter.registrySummary()}"
        )
        val big = BigCapsulePanelHost.peek()
        if (big?.holdsAutoCollapse() == true) {
            // 通话这类常驻行还在：到点兜底只能收小面板，不能把整块大胶囊带走。
            IslandTapDiag.recordEvent(
                this, "TIMER", "整组", "CapsuleLifecycle",
                "常驻行仍在，跳过 App 大面板兜底"
            )
        } else if (big?.hasWindow() == true) {
            runCatching { big.dismissAll() }
        }
        if (::island.isInitialized && island.hasWindow() && !island.isFlowerMode()) {
            runCatching { island.hide() }
        }
        // 小面板/行面板/INJECT_PANEL 统一入口；到点兜底不向宿主回声。
        closeSmallCarriers(reason, notifyHost = false)
        if (IslandPrefs.hostInjected(this)) {
            runCatching { IslandBridge.hideCapsule(this) }
            runCatching { IslandBridge.panelHide(this) }
        }
    }

    /**
     * 小承载统一收起入口：App 小面板、行面板、登记表里的 SMALL_ROW/INJECT_PANEL、宿主小面板。
     * 所有“大面板收起/测试清空/服务销毁”都从这里走，不再各自拼 panelHide/dismiss。
     *
     * notifyHost=false 用于处理宿主发来的 CLOSE：宿主已经收过自己那一份，不能再回发一条
     * CLOSE SMALL，否则每次收起都会多一轮 command/ACK 回声。
     */
    private fun closeSmallCarriers(
        reason: String,
        notifyHost: Boolean = true,
        // 测试清空/服务销毁：撤回胶囊的 5 秒保护期也要一起作废，否则“清空”了它还挂在屏上
        force: Boolean = false
    ) {
        // 幂等：小面板在整组 5s 已经收过一次后，大面板再收起时不能又打一条 HIDE、
        // 再发一遍 panelHide。当前没有任何小承载就只清计时，不再制造假收起日志。
        val live = hostPanelActive ||
            panel?.isShowing() == true ||
            panel?.hasWindowLeft() == true ||
            rowPanel?.isShowing() == true ||
            RowWindowRegistry.count("SMALL_ROW", "APP_API") > 0 ||
            RowWindowRegistry.count("INJECT_PANEL", "HOST_PANEL") > 0 ||
            RowWindowRegistry.count("INJECT_PANEL", "APP_PANEL") > 0
        if (!live) {
            IslandTapDiag.recordEvent(
                this, "SKIP", "小胶囊面板", "CapsuleLifecycle",
                "已无小承载，忽略 reason=$reason"
            )
            CapsuleCountdown.hidePanel(hostPanelOwner)
            hostPanelActive = false
            return
        }
        IslandTapDiag.recordEvent(
            this, "HIDE", "小胶囊面板", "CapsuleLifecycle",
            "统一收起 reason=$reason"
        )
        runCatching { if (force) panel?.forceHide(reason) else panel?.hide(reason) }
        runCatching { if (force) rowPanel?.forceHide(reason) else rowPanel?.hide(reason) }
        // dev-1012：App 小面板（SMALL_ROW/APP_API）收起后，各行的 230ms 右出还挂在
        // 每扇窗自己的 ValueAnimator 上，收尾由 AppRowPanel.hide() 的 last 定时器和每行
        // onEnd 负责。大面板 teardown 这时紧跟着调 closeSmallCarriers，若在这里把
        // SMALL_ROW 一起 dismissRoles，会把还在错峰等待/半空中的行窗直接摘掉，看起来就
        // 只剩最前一颗（或前两颗）在右出。非强制收起只清 INJECT_PANEL 兜底，App 行窗
        // 等自己的动画收完；清空/强制收起仍全部连带清退。
        val apiRowsInFlight = if (!force) RowWindowRegistry.count("SMALL_ROW", "APP_API") else 0
        val swept = if (force) {
            RowWindowRegistry.dismissRoles(setOf("SMALL_ROW", "INJECT_PANEL"))
        } else {
            RowWindowRegistry.dismissRoles(setOf("INJECT_PANEL"))
        }
        if (swept > 0) {
            IslandTapDiag.recordEvent(
                this, "REG", "小胶囊", "CapsuleLifecycle",
                "登记表连带清退 $swept 扇"
            )
        }
        if (apiRowsInFlight > 0) {
            IslandTapDiag.recordEvent(
                this, "WAIT", "小胶囊", "CapsuleLifecycle",
                "App 行窗退场中，保留 $apiRowsInFlight 扇等各自右出收尾"
            )
        }
        // 宿主面板不在 App 登记表里：统一用广播收；宿主发来的 CLOSE 不再回发。
        if (notifyHost && !hostEchoSuppressed()) {
            runCatching { IslandBridge.panelHide(this) }
        } else if (notifyHost) {
            IslandTapDiag.recordEvent(
                this, "CMD", "跨进程命令", "CapsuleCommand",
                "抑制回发 CLOSE SMALL reason=$reason（宿主回声窗口）"
            )
        }
        CapsuleCountdown.hidePanel(hostPanelOwner)
        hostPanelActive = false
    }

    /**
     * 大承载统一收起入口：App 大面板、本地旧岛窗、宿主大胶囊。
     * 先取消整组计时，再交给各自窗口收尾；小面板由 onBigPanelClosed 回调统一接住。
     */
    private fun closeBigCarriers(reason: String, notifyHost: Boolean = true) {
        IslandTapDiag.recordEvent(
            this, "HIDE", "大胶囊", "CapsuleLifecycle",
            "统一收起 reason=$reason" + if (notifyHost) "" else "｜宿主来源，不回发"
        )
        if (!notifyHost) suppressHostEchoFor()
        CapsuleCountdown.cancelAll()
        runCatching { BigCapsulePanelHost.peek()?.dismissAll() }
        runCatching { island.dismissQuietly() }
        if (notifyHost && !hostEchoSuppressed()) {
            runCatching { IslandBridge.hideCapsule(this) }
        }
    }

    override fun onDestroy() {
        runCatching { GuardProbeWindows.hide(this, "服务销毁") }
        runCatching { ConfigWatch.unobserve(rowPanelConfigHook) }
        runCatching { LiveReserve.unobserve(liveReserveHook) }
        runCatching { LiveReserve.onTopPulledChanged = null }
        runCatching { LiveReserve.onShadeRawChanged = null }
        runCatching { LiveReserve.onTransientStatusBarEdge = null }
        runCatching { LiveReserve.onShadeExpandedChanged = null }
        runCatching { LiveReserve.onLiveExpandedChanged = null }
        runCatching { LiveReserve.onPullWindowArmed = null }
        CapsuleInterruptHold.reset()
        guardPeekExpire?.let { handler.removeCallbacks(it) }
        guardPeekExpire = null
        GameGuard.clearRootPeek()
        appGuardLoop?.let { handler.removeCallbacks(it) }
        appGuardLoop = null
        CapsuleCountdown.cancelAll()
        runCatching { IslandBridge.panelHide(this) }
        runCatching { IslandBridge.hideCapsule(this) }
        DockBus.onBigPanelClosed = null
        ackReceiver?.let { runCatching { unregisterReceiver(it) } }
        ackReceiver = null
        panel?.destroy()
        panel = null
        rowPanel?.destroy()
        rowPanel = null
        controlPanel?.destroy()
        controlPanel = null
        FlowerCarrier.bindIsland(null)
        FlowerCarrier.hideAll(this, "Service onDestroy")
        island.destroy()
        // 登记表兜底：destroy 之后还挂着的窗（收尾没回来的）统一清一遍，
        // 否则服务重启时它们会变成没人认领的透明壳
        val left = RowWindowRegistry.dismissAll()
        if (left > 0) {
            IslandTapDiag.recordEvent(this, "REG", "窗口清退", "Service", "onDestroy 兜底清退=$left")
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 用 root 点一下状态栏里的实况胶囊，让卡片展开。
     * 位置取实测：胶囊 211x61 @ (158,15) —— 中心 (263,45)。取不到就按屏幕中上兜一下。
     */
    private fun tapLivePill() {
        val dm = resources.displayMetrics
        val c = LiveReserve.pillCenter()
        val x = c?.get(0) ?: 263
        val y = c?.get(1) ?: 45
        val cmd = "input tap $x $y"
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        p.errorStream?.close()
        p.inputStream?.close()
        p.waitFor()
        IslandTapDiag.recordEvent(this, "TEST", "实况自测", "CapsuleTest", "点胶囊 ($x,$y) 屏=${dm.widthPixels}x${dm.heightPixels}")
    }
}
