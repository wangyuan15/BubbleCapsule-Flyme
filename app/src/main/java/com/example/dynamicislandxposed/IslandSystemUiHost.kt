package com.example.dynamicislandxposed

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 运行在 SystemUI 进程里的灵动岛宿主。
 *
 * 只有 SystemUI 进程里的窗口能拿到「状态栏之上」的窗口类型（2041 / 2017 / 2040），
 * 参考 FlymeStatusBarSizer 的做法：窗口类型 + token=new Binder() + setTrustedOverlay()，
 * 这样灵动岛才能压住状态栏，而不是像 2038 那样被状态栏盖住。
 */
object IslandSystemUiHost {

    private const val TAG = "DynamicIsland"

    private var context: Context? = null
    private var island: IslandView? = null
    private var panel: InboxPanelView? = null
    private var miniReceiver: android.content.BroadcastReceiver? = null

    /** 最近一次由 App 下发的位置配置，点花朵展开时沿用 */
    /** 大胶囊当前展示的那一条 */
    private var shown: IslandMessage? = null

    /** 是否真的收到过 App 的 CONFIG 快照（SystemUI 进程读不到 App 的 SharedPreferences） */
    @Volatile
    var configReceived = false

    private var lastSnapshot = IslandPrefs.Snapshot(
        IslandPrefs.DEFAULT_Y_DP, IslandPrefs.DEFAULT_X_DP, IslandPrefs.DEFAULT_WIDTH_PERCENT
    )

    val isReady: Boolean get() = island != null

    /** 我们自己在宿主里画的那颗胶囊的根视图 */
    fun islandRootView(): android.view.View? = island?.hostRootView()

    /** 最近一次 show 实际用了哪条画法：host_window / statusbar_injection / none / suppressed */
    @Volatile
    var lastDrawPath: String = "none"
        private set

    /** 最近一次实际画出来的窗口类型：宿主窗口为 20xx，状态栏注入为 9999 */
    @Volatile
    var lastDrawWindowType: Int = 0
        private set

    /** 这轮进程里窗口是否成功建起来过（哪怕已经收掉）：一旦建过，注入层的花永久让位 */
    private var windowEverCreated = false

    /** 窗口是否真的建起来了：窗口态下花长在窗口里，注入状态栏那条不许再画一朵 */
    private fun windowActive(): Boolean = island?.hasWindow == true

    /** 注入层那朵花还有没有资格出现 */
    private fun injectedFlowerAllowed(): Boolean = StatusBarIsland.isReady

    /** 实际用上的窗口类型（0 = 还没建过窗口；9999 = 直接注入状态栏视图，不需要窗口） */
    fun windowType(): Int {
        val t = island?.chosenWindowType ?: 0
        return if (t >= 2000) t else if (StatusBarIsland.isReady) 9999 else 0
    }

    /** 宿主大胶囊的实际底边；窗口态优先，没有窗口时回落到状态栏注入胶囊。 */
    fun capsuleBottomPx(): Int {
        HostBigCapsule.frame()?.bottom?.let { if (it > 0) return it }
        val v = island
        if (v != null && v.visibleForCarrier()) {
            val bottom = v.carrierFrame()?.bottom ?: 0
            if (bottom > 0) return bottom
        }
        return CarrierState.hostBigBottom()
    }

    /** 宿主大胶囊的实际宽度；窗口态优先，没有窗口时回落到状态栏注入胶囊。 */
    fun capsuleWidthPx(): Int {
        HostBigCapsule.frame()?.width?.let { if (it > 0) return it }
        val v = island
        if (v != null && v.visibleForCarrier()) {
            val width = v.carrierFrame()?.width ?: 0
            if (width > 0) return width
        }
        return CarrierState.hostBigWidth()
    }

    /** 让宿主面板按宿主大胶囊的真实底边重新贴一次。 */
    fun syncHostPanelGeometry() {
        HostInboxPanel.followHostCapsule()
    }

    /** 无大胶囊时宿主小面板的配置基位（竖屏 = 用户设置的 yDp；横屏按布局换算）。 */
    fun hostPanelBaseY(context: Context): Int {
        if (!configReceived) return -1
        val yDp = IslandLayout.capsuleYDp(context, lastSnapshot.yDp)
        return (yDp * context.resources.displayMetrics.density).toInt()
    }

    /**
     * 宿主进程的到点统一兜底：窗口态胶囊走淡出/入花，注入态胶囊由 StatusBarIsland 收。
     * 以前两个 closeVisible 各写一遍，宿主侧没有和 App 对称的收口点。
     */
    private fun closeVisibleHostCarriers(reason: String) {
        IslandTapDiag.recordEvent(
            context ?: return, "TIMER", "整组", "CapsuleLifecycle",
            "宿主到点统一兜底 reason=$reason 窗口=${island?.hasWindow == true} 注入=${StatusBarIsland.isReady}"
        )
        // 到点不是“啪一下摘窗”：走和手动收起同一条淡出/入花动画，
        // 单条宿主大胶囊才不会在 5 秒时像闪一下消失。
        if (HostBigCapsule.isShowing()) {
            val c = context
            // notifyApp=false：这次到点是 App 的计时器推过来的（remoteCollapse），
            // App 自己已经收过一遍了。再回一条 CLOSE 过去，它会把统一收起又跑一遍——
            // 17:13:29.094 App CLOSE BIG 之后，29.262 又收到 HOST CLOSE ALL，就是这条回声。
            if (c != null) runCatching { hideHostBig(c, reason, keepFlower = true, notifyApp = false) }
        }
        island?.let { runCatching { it.hide(animateCollapse = true) } }
        if (StatusBarIsland.isReady) runCatching { StatusBarIsland.hide() }
    }

    /** 状态栏视图树挂好之后，把三层收纳的回调绑到注入模式上 */
    fun bindStatusBarIsland(ctx: Context) {
        val appCtx = ctx.applicationContext ?: ctx
        context = appCtx
        CapsuleCountdown.fireRelay = {
            IslandBridge.capsuleTimer(appCtx, IslandBridge.CAPSULE_EVENT_COLLAPSE, CapsuleSwipe.AUTO_COLLAPSE_MS, false)
        }
        CapsuleCountdown.closeVisible = {
            closeVisibleHostCarriers("宿主到点兜底")
        }
        StatusBarIsland.onFlowerTap = {
            noteStatusBarFlowerTap()
            // 队列在 App 进程里：SystemUI 自己这份 IslandInbox 永远是空的，
            // 以前先判 size==0 就只 hide()，表现就是「点在盘面上一点反应没有」。
            // 这里无条件转发，开面板/开播放器/提示没东西，都交给 App 决定。
            StatusBarIsland.hide()
            IslandBridge.openInbox(
                appCtx,
                android.os.SystemClock.uptimeMillis(),
                lastSnapshot.messageDwellMs
            )
        }
        StatusBarIsland.onCapsuleTap = { onBigCapsuleTap(appCtx) }
        StatusBarIsland.onDismissed = {
            IslandInbox.clear()
            panel?.hide()
            StatusBarIsland.setBadge(0)
            DockBus.remove()
        }
        startInjectionHeartbeat(appCtx)
        runCatching { HostLockWatcher.ensure(appCtx) }
        Log.d(TAG, "statusbar island callbacks bound")
    }

    /**
     * 所有宿主回执统一走这里：注入模式没有自己的窗口，不能把 liveWindows=0 报给 App。
     * App 收到 0 会以为「宿主没在画」，回头用 2038 自己画一朵 —— 那朵在状态栏下面，点不动，
     * 还会和注入花叠在一起。注入就绪时一律报 1 个「逻辑窗口」+ 9999。
     */
    fun ackNow(ctx: Context) {
        val injected = StatusBarIsland.isReady
        runCatching {
            IslandBridge.hostAck(
                ctx,
                if (injected) 1 else IslandView.liveWindowCount(),
                if (injected) 9999 else 0
            )
        }
    }

    /**
     * App 判断「宿主在画」靠的是 host_window_type=9999 + 10 分钟内的回执。
     * 注入模式没有自己的窗口，不会在 make window 时顺手回执，所以必须自己心跳：
     * 否则装完 10 分钟一到，App 就以为宿主死了，回头自己画一朵 2038 花 —— 那朵点不动。
     */
    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private var heartbeatRunning = false
    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            val c = context
            if (c != null) {
                ackNow(c)
                if (!configReceived) maybeRequestConfig(c)
                heartbeatHandler.postDelayed(this, 2 * 60 * 1000L)
            } else {
                heartbeatRunning = false
            }
        }
    }

    private fun startInjectionHeartbeat(ctx: Context) {
        if (heartbeatRunning) return
        heartbeatRunning = true
        // 立刻回一条：App 可能刚打开页面，正是它读 hostInjected 的时刻
        ackNow(ctx)
        runCatching { HostBigCapsule.prewarm(ctx) }
        // 预先登记 App→宿主 的画布直连 sink：首帧大胶囊不必再退广播兜底（23:38 首帧广播迟到 700ms+）
        runCatching { HostBigCapsule.ensureSink(ctx) }
        heartbeatHandler.postDelayed(heartbeatRunnable, 2 * 60 * 1000L)
    }

    private fun stopInjectionHeartbeat() {
        heartbeatRunning = false
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
    }

    @Volatile
    private var configReqAt = 0L

    /** dev-901：SystemUI 重启后可能错过 App 的 CONFIG 广播；没收到完整配置就重试索要 */
    internal fun maybeRequestConfig(ctx: Context) {
        if (configReceived) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - configReqAt < 1500L) return
        configReqAt = now
        runCatching { IslandBridge.requestConfig(ctx.applicationContext ?: ctx) }
    }

    fun ensure(ctx: Context): IslandView {
        island?.let { return it }
        val appCtx = ctx.applicationContext ?: ctx
        CapsuleCountdown.fireRelay = {
            IslandBridge.capsuleTimer(appCtx, IslandBridge.CAPSULE_EVENT_COLLAPSE, CapsuleSwipe.AUTO_COLLAPSE_MS, false)
        }
        CapsuleCountdown.closeVisible = {
            closeVisibleHostCarriers("宿主到点兜底")
        }
        // 这一进程还没收到过 CONFIG：花/胶囊只能按默认值画（「初始状态没读取设置」就是这个）
        maybeRequestConfig(appCtx)
        val view = IslandView(appCtx, systemWindow = true)
        view.onFlowerTap = {
            // 队列为空也要转发：这时花里装的是播放器，点花应该把音乐岛拉回来，
            // 以前这里直接 view.hide()，表现就是「点小花没有任何反应」
            view.hide()
            IslandBridge.openInbox(
                appCtx,
                android.os.SystemClock.uptimeMillis(),
                lastSnapshot.messageDwellMs
            )
        }
        view.onCapsuleTap = { onBigCapsuleTap(appCtx) }
        // 花上左右滑：清空收纳 + 撤花
        view.onFlowerSwipe = {
            IslandInbox.clear()
            lastBadge = 0
            IslandBridge.clearInbox(appCtx)
            sendFlowerState(appCtx, false)
        }

        view.onDismissed = {
            IslandInbox.clear()
            view.setBadge(0)
            panel?.hide()
            DockBus.remove()
        }
        context = appCtx
        island = view
        runCatching { HostLockWatcher.ensure(appCtx) }
        // 宿主窗口级模糊实测：注入模式下我们没有自己的窗口，先建一扇 1dp 透明窗试
        // setBlurRegions 到底调不调得通（结论回传 App 落盘，诊断页可看）
        runCatching { HostBlurProbe.runOnce(appCtx) }
        // 窗口一建成，注入状态栏那条就永久停用：它自己还有一个 2.2s 的收起定时器，
        // 不关掉就会在窗口的花旁边再摆一朵（双花的另一个来源）
        if (StatusBarIsland.isReady) runCatching { StatusBarIsland.hideAll() }
        Log.d(TAG, "systemui host created")
        return view
    }

    /**
     * 小窗跳转只在这个进程里才成立：Flyme 的 `WindowManagerExt` 要求调用方持有
     * `START_TASKS_FROM_RECENTS`（只有 SystemUI 有），App 进程调了不生效。
     * flymebobo-next / FlymeIsland 都是在 SystemUI 里调，原因就在这里。
     */
    /** 小窗请求最近一次的处置结果，给诊断页看 */
    @Volatile
    private var miniLast = "小窗=还没收到请求"

    fun miniDiag(): String = miniLast

    @Volatile
    private var flowerLast = "点花=还没有"

    fun flowerDiag(): String =
        // 配置是否已从 App 同步过来：没同步就会按默认位置画（花往摄像头那边跑）
        (if (configReceived) "配置=已同步 ${FlowerSlot.labelDp(lastSnapshot.dockXDp)}," +
            "${FlowerSlot.labelDp(lastSnapshot.dockYDp)} ${lastSnapshot.dockDp}dp"
        else "配置=默认（还没收到 App 的 CONFIG）") +
            "｜图标=${island?.flowerIconCount() ?: 0}个/包名=${lastIconPkgs.size}个/图=${lastIcons.size}张｜" +
            StatusBarIsland.styleDiag() + "｜" + NowArt.diag() +
            "｜岛计时=" + CapsuleCountdown.diagText() +
            "｜" + SpectrumTap.diag() +
            "｜游戏守护=" + GameGuard.diag() + "｜触摸区=" + IslandTouchRegion.mode + "｜" + flowerLast +
            "｜花环=" + FlowerLoopDiag.summary(10) +
            "｜下拉探环H=" + PullDiag.summary(120)

    /** IslandView 的花被点到了（用来区分“没点到花”还是“点到了但面板没开”） */
    fun noteStatusBarFlowerTap() {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        flowerLast = "注入花点击=$t"
        Log.d(TAG, "statusbar flower tapped")
    }

    fun noteFlowerTap(badge: Int) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        flowerLast = "点花=$t badge=$badge"
        Log.d(TAG, "flower tapped badge=$badge")
    }

    private fun stamp(message: String) {
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        miniLast = "小窗=$t $message"
        Log.d(TAG, "mini $message")
    }

    /**
     * 小窗请求统一走 DynamicIslandHook 的**主接收器**转进来。
     * 之前单独 registerReceiver 那份在 SystemUI 里收不到广播（PING/PONG 用主接收器就是好的），
     * 表现就是 App 侧永远“宿主无回执”。
     */
    fun handleMiniJump(ctx: Context, intent: Intent, senderUid: Int, senderPackage: String? = null) {
        // 校验发送方，但不能只靠 sentFromUid：实测这台 Flyme 上它恒为 -1（系统没回填），
        // 一拒了之就等于把自己的请求也拒掉。顺序：UID 对得上 → 放行；系统给了包名且是本模块 → 放行；
        // UID 未知(-1) → 放行但在诊断里留痕；UID 明确是别人 → 拒绝。
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            val expected = runCatching {
                ctx.packageManager.getPackageUid(com.example.dynamicislandxposed.IslandBridge.MODULE_PACKAGE, 0)
            }.getOrDefault(android.os.Process.INVALID_UID)
            val unknown = senderUid == android.os.Process.INVALID_UID || senderUid == -1
            val byPackage = senderPackage == com.example.dynamicislandxposed.IslandBridge.MODULE_PACKAGE
            when {
                senderUid == expected -> Unit
                byPackage -> Unit
                unknown -> stamp("UID 未知(sender=-1)，按包名=${senderPackage ?: "系统未回填"} 放行")
                else -> {
                    stamp("UID 不符 sender=$senderUid expected=$expected pkg=$senderPackage，已拒绝")
                    return
                }
            }
        }
        val pkg = intent.getStringExtra("extra_pkg").orEmpty()
        @Suppress("DEPRECATION")
        val pi = intent.getParcelableExtra<android.app.PendingIntent>("extra_pending_intent")
        stamp("收到 $pkg pending=${pi != null}")
        var reason = ""
        val ok = runCatching { launchMini(ctx, pkg, pi) }
            .onFailure { reason = "${it.javaClass.simpleName}:${it.message}" }
            .getOrDefault(false)
        if (!ok && reason.isEmpty()) {
            reason = if (pkg.isBlank() && pi == null) "没有包名也没有 PendingIntent" else "startActivity 被拒"
        }
        stamp("pkg=$pkg ok=$ok reason=$reason")
        // 成败都要回执：失败也必须让 App 知道，否则它要白等 600ms
        // dev-854：回执改走 Provider 直连（sendToApp 内部直连不通才退广播）
        runCatching {
            IslandBridge.sendToApp(ctx, Intent(IslandBridge.ACTION_MINI_JUMP_ACK).apply {
                putExtra(IslandBridge.EXTRA_STARTED, ok)
                putExtra(IslandBridge.EXTRA_REASON, reason)
                putExtra(IslandBridge.EXTRA_PKG, pkg)
            })
        }
    }

    private fun launchMini(ctx: Context, pkg: String, pi: android.app.PendingIntent?): Boolean {
        if (pkg.isBlank() && pi == null) return false
        val modeClass = runCatching { Class.forName("flyme.view.WindowManagerExt") }.getOrNull()
        val prepared = if (modeClass != null) runCatching {
            val inst = modeClass.getMethod("getInstance", Context::class.java)
                .invoke(null, ctx.applicationContext ?: ctx)
            if (inst == null) false else {
                modeClass.getMethod("setStartWindowMode", String::class.java).invoke(inst, pkg)
                true
            }
        }.getOrDefault(false) else false

        val opts = android.app.ActivityOptions.makeBasic()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            runCatching { opts.setPendingIntentBackgroundActivityStartMode(1) }
        }
        val bundle = opts.toBundle()
        if (prepared) bundle.putBoolean("start_windowmode", true)

        if (pi != null) {
            return runCatching {
                pi.send(ctx, 0, null, null, null, null, bundle)
                true
            }.getOrElse {
                Log.d(TAG, "mini pending rejected: ${it.javaClass.simpleName}")
                runCatching { pi.send(); true }.getOrDefault(false)
            }
        }
        val launch = runCatching { ctx.packageManager.getLaunchIntentForPackage(pkg) }
            .getOrNull() ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return runCatching {
            ctx.startActivity(launch, bundle)
            true
        }.getOrElse {
            Log.d(TAG, "mini start failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * 音乐胶囊收花：消息队列为空也得有一朵花当落点，不然收起来就再也点不开。
     * badge<0 表示撤掉（音乐重新展开，且没有消息）。
     */
    /** 「播放器收在花里」不能当成永真：宿主重启后没人来通知，花就永远撤不掉 */
    fun mediaDockAlive(): Boolean = DockBus.mediaDocked

    /** App 下发的角标（宿主进程不能拿自己的队列算，那份不会跟着 App 的删除变） */
    @Volatile
    var lastBadge = 0
    /** 本轮大胶囊展示已经做过一次「收旧小承载」，收过就不再重复 */
    private var bigTakeoverDone = false

    /** App 下发的收纳应用包名：宿主进程画图标环绕要用 */
    @Volatile
    var lastIconPkgs: List<String> = emptyList()

    /** App 下发的应用图标本体：图标环直接用它，和 App 侧逐个像素同源 */
    @Volatile
    var lastIcons: List<android.graphics.Bitmap> = emptyList()

    /**
     * 回传状态时带一份宿主手里的图标环：App 队列为空时用它兜底（空图标 → 注入同步到 App），
     * 其它情况 App 自己的图标仍会覆盖这一份（App → 注入那条链不变）。
     */
    /** 宿主这一拍到底收到/画成什么样，跟着花状态一起回传给 App 进诊断 */
    @Volatile private var flowerRxDiag: String = "还没收过开花请求"

    private fun sendFlowerState(ctx: Context, visible: Boolean) {
        val icons = if (lastIcons.isNotEmpty()) lastIcons
        else runCatching { FlowerIcons.fromPkgs(ctx, lastIconPkgs) }.getOrDefault(emptyList())
        // 宿主这一侧的真实状态：走的是 GPU 还是条带兜底、有没有图、采样倍率对不对。
        // 这些值只在宿主进程里成立，App 那边的 "GPU=就绪" 说的是另一个进程，不能拿来判断。
        val drawDiag = "折=" + (GlassPillDrawable.lastPath.ifBlank { "-" }) +
            " " + GlassGpu.diagText() +
            " snap=" + (GlassSnapshot.sharp != null) +
            " wp=" + runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false) +
            " 锁=" + runCatching { HostLockWatcher.diag() }.getOrDefault("-") +
            " live=" + runCatching { GlassStyle.lowLatencyStripEnabled(ctx) }.getOrDefault(false) +
            " 玻璃帧:" + HostBigCapsule.glassChannelDiag() +
            " 磨砂层=" + GlassPillDrawable.lastFrostedMode.ifBlank { "-" } +
            " 板膜=" + GlassPillDrawable.lastPlateFrostedMode.ifBlank { "-" } +
            " 行膜=" + GlassPillDrawable.lastBigRowFrostedMode.ifBlank { "-" } +
            " 行板绘=" + GlassPillDrawable.bigRowDrawCount +
            "(" + "%.0f".format(GlassPillDrawable.bigRowLastW) + "x" + "%.0f".format(GlassPillDrawable.bigRowLastH) + ")" +
            " 行采=" + GlassPillDrawable.bigRowLastDrawPos + "(" + GlassPillDrawable.bigRowLastPosSrc + ")" +
            " 行移=" + HostRowWindow.lastMoveDiag +
            " 系统区域=" + HostRowWindow.systemActiveCount +
            " 行区域=" + HostRowWindow.lastRegionDiag.take(90) +
            " s=" + "%.3f".format(GlassSnapshot.scale) +
            " o=" + GlassSnapshot.originX + "," + GlassSnapshot.originY +
            " gp=" + runCatching { GlassStyle.gpuRaw(ctx) }.getOrDefault("?") +
            " cls=" + runCatching { GlassStyle.classicGlass(ctx) }.getOrDefault(false) +
            " lens=" + runCatching { GlassStyle.lensOn(ctx) }.getOrDefault(false) +
            " 大:" + GlassGpu.lastUniforms +
            " 行:" + GlassGpu.lastRowUniforms +
            " 行绘=" + GlassPillDrawable.rowDrawCount +
            " 缺图=" + GlassPillDrawable.rowSnapMissing +
            " 盘=" + GlassStyle.plateKind.ifBlank { "-" } +
            " 窗绘=" + GlassPillDrawable.winDrawCount +
            "(" + "%.0f".format(GlassPillDrawable.winLastW) + "x" +
            "%.0f".format(GlassPillDrawable.winLastH) + ")" +
            " 窗缺=" + GlassPillDrawable.winSnapMissing +
            " 板绘=" + GlassPillDrawable.plateDrawCount +
            " 窗参:" + GlassPillDrawable.winUniforms
        val diag = "收:$flowerRxDiag ｜ 注模:${HostRowWindow.lastBlurDiag} ｜ $drawDiag ｜ 画:" +
            (runCatching { StatusBarIsland.diagText() }.getOrElse { "取不到(${it.javaClass.simpleName})" })
        IslandBridge.hostFlowerState(ctx, visible, lastIconPkgs, icons, diag)
    }

    private fun stamp(): String =
        java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA).format(java.util.Date())

    /** 图标环的唯一取法：先 App 下发的位图 → 再按包名自查 → 最后系统默认图标 */
    fun iconDrawables(ctx: Context): List<android.graphics.drawable.Drawable> {
        val fromApp = FlowerIcons.drawables(ctx, lastIcons)
        if (fromApp.isNotEmpty()) return fromApp
        return FlowerIcons.drawablesFromPkgs(ctx, lastIconPkgs)
    }

    fun showFlowerOnly(
        ctx: Context,
        badge: Int,
        mediaDocked: Boolean = false,
        mediaLive: Boolean = false,
        extraRows: Boolean = false
    ) {
        if (badge >= 0) lastBadge = badge
        flowerRxDiag = "${stamp()} badge=$badge docked=$mediaDocked live=$mediaLive extra=$extraRows"
        FlowerLoopDiag.event(
            "HostCmd", "花指令",
            "b=$badge d=$mediaDocked l=$mediaLive x=$extraRows",
            dedupeMs = 250L,
            dedupeKey = "cmd:$badge:$mediaDocked:$mediaLive:$extraRows"
        )
        // dev-901：每次开花前若还没收到完整配置就再要一次（首次索要可能早于 App 接收器就绪）
        maybeRequestConfig(ctx)
        // 这一拍没走直连（广播兜底）说明 sink 还没建：顺手登记一次，下一拍起改走直连
        runCatching { HostBigCapsule.ensureSink(ctx) }
        // 音乐在播就有音柱要看：在宿主进程（system uid）里试着绑全局输出，
        // 起不来只写诊断，FlowerView 会自己退回节拍动画
        if (mediaLive) runCatching { SpectrumTap.start(ctx) }
        else if (SpectrumTap.running) runCatching { SpectrumTap.stop() }
        // 这两个是两回事：mediaDocked 只影响点击行为；mediaLive 决定花上有没有唱片层
        if (StatusBarIsland.isReady) StatusBarIsland.setMediaDocked(mediaDocked)
        // badge 清空就顺手把图标环清空：不然盘上会挂着上一轮的应用图标
        if (badge == 0) runCatching { island?.refreshFlowerIcons() }
        // 计时只由「这次开花有没有含着播放器」决定：
        // 之前 badge>=0 就重置成 now，导致队列 0 条、也没在播时 keepForMedia 仍为 true，花删不掉
        // 不再用 15 分钟时间窗判断「音乐还在」：歌停了窗口还留着一朵空花，
        // 点它又没东西可展开。现在直接看 App 下发的 mediaDocked。
        if (badge < 0) {
            DockBus.mediaDocked = false
            DockBus.mediaTap = null
            // 撤花请求（队列已清空 / 播放器走了）。以前这里拿 lastBadge 又 showFlower 一遍，
            // 结果队列 0 条时屏幕上的花还顶着上一轮的角标（截图上那个「2」就是这么来的），
            // 点它又没东西可展开 —— 成了死活都点不掉的一朵。现在真撤：角标清零，
            // 只有播放器确实还在放才留一朵「唱片花」。
            lastBadge = 0
            StatusBarIsland.setBadge(0)
            StatusBarIsland.setMediaDocked(mediaDocked)
            StatusBarIsland.setMediaLive(mediaLive)
            val v = island
            if (v != null && v.hasWindow) {
                v.setBadge(0)
                if (mediaDockAlive()) {
                    v.showFlower(0, keepForMedia = true)
                } else {
                    runCatching { v.hide(animateCollapse = false) }
                }
            }
            FlowerLoopDiag.event(
                "HostCmd", "撤花分支",
                "l=$mediaLive d=$mediaDocked 旧窗=${v != null && v.hasWindow} dockAlive=${mediaDockAlive()}",
                dedupeMs = 250L
            )
            sendFlowerState(ctx, mediaLive || badge > 0)
            return
        }
        // 宿主侧这份状态只用于「点花/保留」判断，别无条件写成 true
        DockBus.mediaDocked = mediaDocked
        DockBus.musicLive = mediaLive
        // 点花：有消息走消息面板；只有音乐时让 App 把播放器展开回来
        DockBus.mediaTap = {
            IslandBridge.openInbox(
                ctx,
                android.os.SystemClock.uptimeMillis(),
                lastSnapshot.messageDwellMs
            )
        }
        // 注入状态栏就绪时，花只由注入层画：宿主这扇窗口在状态栏下面，
        // 再画一朵既会「多一个唱片盘」，又因为被状态栏挡着点不动。
        if (StatusBarIsland.isReady) {
            StatusBarIsland.setBadge(badge)
            StatusBarIsland.setMediaDocked(mediaDocked)
            StatusBarIsland.setMediaLive(mediaLive)
            // 只有下载 / VPN 行：让注入花按「应用盘」露出来，图标环里是那个应用自己
            StatusBarIsland.setExtraRow(extraRows)
            FlowerLoopDiag.event(
                "HostCmd", "注入展",
                "b=$badge d=$mediaDocked l=$mediaLive x=$extraRows",
                dedupeMs = 250L
            )
            // 位置页正在预览胶囊时不能收这扇窗：ACk/心跳会把 App 的通路再走一遍
            // （App 收 ACK 就补发一次 hostFlower），以前这里无条件 hide，
            // 表现出来就是「胶囊刚出现就被收起」，位置根本拖不了。
            island?.let { v ->
                if (!v.isPreviewShowing()) runCatching { v.hide(animateCollapse = false) }
            }
            sendFlowerState(ctx, badge > 0 || mediaLive || extraRows)
            return
        }
        val view = ensure(ctx)
        view.setBadge(badge.coerceAtLeast(0))
        // 图标环要在每次开花时重算：第一朵花开的时候队列可能还是空的
        view.refreshFlowerIcons()
        Log.d("DynamicIsland", "host flower badge=$badge icons=${view.flowerIconCount()} pkgs=${lastIconPkgs}")
        // 走「只开花、没走大胶囊」这条路时 show() 的 disabled 设不到，这里补一次
        if (StatusBarIsland.isReady) runCatching { StatusBarIsland.hideAll() }
        // 保留条件：确实有播放器收在这里才留花；否则队列 0 条就该整朵撤掉
        // keepForMedia 只看「这次有没有把播放器收进来」，不再用 15 分钟时间窗：
        // 那个窗口会让「队列 0 条、音乐早停了」也留着一朵唱片花
        val ok = view.showFlower(
            badge.coerceAtLeast(0), keepForMedia = mediaDocked || extraRows
        )
        sendFlowerState(ctx, ok)
    }

    /** App 的位置/花朵配置变更：存快照 + 让岛上的花立刻挪过去 */
    /**
     * 直连开花带下来的位置/尺寸：解析成快照并落地。
     * 宿主进程读不到 App 的 prefs，这几项只能随指令一起过来；缺省沿用当前那份。
     */
    fun applySnapshotExtras(intent: android.content.Intent, pkgs: List<String>, icons: List<android.graphics.Bitmap>) {
        val base = lastSnapshot
        val snap = IslandPrefs.Snapshot(
            yDp = intent.getIntExtra(IslandBridge.EXTRA_Y_DP, base.yDp),
            xDp = intent.getIntExtra(IslandBridge.EXTRA_X_DP, base.xDp),
            widthPercent = intent.getIntExtra(IslandBridge.EXTRA_WIDTH_PERCENT, base.widthPercent),
            dockDp = intent.getIntExtra(IslandBridge.EXTRA_DOCK_DP, base.dockDp),
            dockXDp = IslandBridge.dockXExtra(intent, base.dockXDp),
            dockYDp = IslandBridge.dockYExtra(intent, base.dockYDp),
            flowerInCutout = intent.getBooleanExtra(IslandBridge.EXTRA_FLOWER_CUTOUT, base.flowerInCutout),
            animationsEnabled = intent.getBooleanExtra(IslandBridge.EXTRA_ANIMATIONS_ENABLED, base.animationsEnabled),
            carrierMode = intent.getIntExtra(IslandBridge.EXTRA_CARRIER_MODE, base.carrierMode),
            hostBigInject = intent.getBooleanExtra(IslandBridge.EXTRA_HOST_BIG_INJECT, base.hostBigInject),
            messageDwellMs = intent.getLongExtra(IslandBridge.EXTRA_MESSAGE_DWELL_MS, base.messageDwellMs),
            mediaCollapseMs = intent.getLongExtra(IslandBridge.EXTRA_MEDIA_COLLAPSE_MS, base.mediaCollapseMs)
        )
        updateConfig(snap, pkgs, icons)
    }

    fun updateConfig(
        snapshot: IslandPrefs.Snapshot,
        pkgs: List<String> = emptyList(),
        icons: List<android.graphics.Bitmap> = emptyList(),
        /** true = 完整 ACTION_CONFIG（含玻璃/快照开关）；false = 只带位置的花指令 */
        full: Boolean = false
    ) {
        val first = !configReceived
        if (full) configReceived = true
        lastSnapshot = snapshot
        CapsuleSwipe.animationsEnabled = snapshot.animationsEnabled
        StatusBarIsland.setConfig(snapshot)
        // 必须无条件覆盖：只在非空时才写，会出现「队列 0 条但图标=1 个」的僵尸包名
        lastIconPkgs = pkgs
        lastIcons = icons
        island?.updateDock(snapshot)
        // 亮度/磨砂等外观配置变更：在屏的大面板按新值重刷一遍背景
        BigCapsulePanelHost.peek()?.refreshMaterials()
        HostBigCapsule.refreshMaterials()
        // App 每次发 CONFIG 都是活的：顺手刷新画布直连 sink（App 重启/宿主早于 App 启动时把首帧直连接回来）
        context?.let { runCatching { HostBigCapsule.ensureSink(it, force = true) } }
        // 之前因为没有位置信息而没画的花，配置到手后补上
        if (first) {
            val ctx = context
            val v = island
            if (ctx != null && v != null && v.hasWindow) {
                v.setBadge(lastBadge)
                if (lastBadge > 0 || mediaDockAlive()) v.showFlower(lastBadge, mediaDockAlive())
                else v.dismissQuietly()
                sendFlowerState(ctx, lastBadge > 0)
            }
        }
    }

    /**
     * 宿主大胶囊 POC：单窗四行。和 IslandView/StatusBarIsland 互斥，
     * 先安静收掉旧单条和注入层，再交给 HostBigCapsule 画。
     */
    /**
     * 一帧快照的统一落点：广播（兜底）/ App 直连（Messenger）两条路都走这里，
     * 免得以后加通道时又各写一份 show/hide 判断。
     */
    /**
     * 收起命令的唯一执行点：广播（兜底）和 Messenger 直连都落到这里。
     * 执行完按原协议回一条 ACK（宿主 → App 仍走广播，App 侧原本就只认这条）。
     */
    internal fun runCloseCommand(ctx: Context, commandId: String, target: Int, reason: String) {
        // 去重由调用方做：广播入口已经在 handleCapsuleCommand 里 accept 过，
        // 这里再 accept 一次会把自己判成重复，命令直接不执行
        runCatching {
            when (target) {
                CapsuleCommandBus.TARGET_BIG -> hideCapsuleOnly()
                CapsuleCommandBus.TARGET_SMALL -> HostInboxPanel.hide("命令收起小面板[$reason]")
                CapsuleCommandBus.TARGET_ALL -> {
                    hideCapsuleOnly()
                    HostInboxPanel.hide("命令收起全部[$reason]")
                }
            }
        }
        CapsuleCommandBus.send(
            ctx, toSystemUi = false, origin = CapsuleCommandBus.ORIGIN_HOST,
            target = target, command = CapsuleCommandBus.CMD_ACK,
            reason = "ack:$reason", commandId = commandId
        )
    }

    internal fun applyHostBigSnapshot(ctx: Context, snapshot: HostBigSnapshot) {
        // dev-948：宿主大胶囊只在 SystemUI 进程画；system_server 的 android 上下文不建窗
        if (ctx.packageName == "android") return
        if (!snapshot.visible || snapshot.rows.isEmpty()) {
            // App 主动发的空快照：只收，不回告，避免 App 再跑一遍统一收起
            hideHostBig(
                ctx, "App 空快照", keepFlower = true, notifyApp = false,
                fade = snapshot.exitFade,
                badge = snapshot.badge,
                docked = snapshot.mediaDocked,
                live = snapshot.mediaLive
            )
        } else {
            showHostBig(ctx, snapshot)
        }
    }

    internal fun showHostBig(ctx: Context, snapshot: HostBigSnapshot): Boolean {
        // dev-948：system_server 里不建宿主大胶囊、不注册直连 sink，避免双窗与 prefs 崩溃
        if (ctx.packageName == "android") return false
        // 建窗这一拍把反向通道建起来：成功之后 App 的帧直接投，不再进广播队列
        runCatching { HostBigCapsule.ensureSink(ctx) }
        // 旧单条/注入花必须先让位：否则同一帧会出现「四行大胶囊 + 一朵花/一条单行」。
        // 只在「从没有到有」这一拍做：P1 每 1 秒都会推一次歌词/进度快照，
        // 每次都去 hideAll/forceHide 会把宿主自己的小面板反复掐掉。
        // 空快照是「收窗」：花要先放开，再交给 hider 处理
        if (!snapshot.visible || snapshot.rows.isEmpty()) {
            runCatching { StatusBarIsland.setHostBigCovered(false) }
        } else {
            // 用户口径：大胶囊在屏时花不用让位，胶囊压在花上面就行。
            // 只把花的视图盖掉，角标/计时/花的窗口都不动，收窗时原样露出来。
            runCatching { StatusBarIsland.setHostBigCovered(true) }
        }
        // 「接管」只在一次展示里做一次。以前这里判的是 !isShowing()，可大胶囊入场要 200 多 ms，
        // 这期间每一帧快照都满足条件，于是刚按队列开出来的宿主小面板（y=956，正好在大胶囊
        // 底下 934 之后）会被连拍三刀 forceHide——15:53:16.841 在屏 → 16.855 收起，只活 14ms。
        // 大胶囊和小面板上下叠着本来就能共存，这一刀只该砍「上一轮漏下的旧单条」。
        if (!bigTakeoverDone) {
            bigTakeoverDone = true
            val oldSuppress = suppressCloseNotify
            suppressCloseNotify = true
            runCatching { island?.dismissQuietly() }
            // 只收小胶囊本体，花留着：hideAll() 会把花和角标一起清掉（25.437 那次闪花）
            runCatching { StatusBarIsland.hide() }
            suppressCloseNotify = oldSuppress
            // 这里以前还有一句 HostInboxPanel.forceHide("宿主大胶囊接管")：
            // 它收的是「小胶囊面板」，不是上一轮的旧单条。19:11:31.905 小面板刚画出，
            // 31.968 就被这一刀收掉，正是「4 大 4 小接续」里小胶囊整组不见了的原因。
            // 大胶囊和小面板本来就上下共存，这一刀只该砍旧单条/旧花，已经由上面两行完成。
        }
        lastBadge = snapshot.badge
        // 宿主进程自己那份 DockBus 只能靠快照续命：不续，收窗那一刻它会用过期值把花判成「没音乐」
        DockBus.mediaDocked = snapshot.mediaDocked
        DockBus.musicLive = snapshot.mediaLive
        val ok = runCatching { HostBigCapsule.show(ctx, snapshot) }.getOrDefault(false)
        if (ok) {
            lastDrawPath = "host_big"
            lastDrawWindowType = 2038
        } else {
            IslandBridge.hostBigAck(ctx, snapshot.revision, false, 0, null, "none", "show_failed")
        }
        return ok
    }

    /**
     * 收起宿主大胶囊；keepFlower=true 时按 App 当前角标/音乐状态开一朵花。
     *
     * notifyApp=false 用于「App 自己发空快照让我收」：此时 App 本来就知道收过了，
     * 再回一条 CLOSE 会让它把统一收起又跑一遍，日志里就是一串没有意义的来回。
     */
    fun hideHostBig(
        ctx: Context,
        reason: String,
        keepFlower: Boolean = true,
        notifyApp: Boolean = true,
        /** 手势收起：整扇窗原地淡出，不做右出 */
        fade: Boolean = false,
        /** App 空快照会带上它此刻真实的花状态；不传就用宿主自己那份 */
        badge: Int? = null,
        docked: Boolean? = null,
        live: Boolean? = null
    ) {
        bigTakeoverDone = false
        HostBigCapsule.hide(ctx, reason, fade)
        runCatching { StatusBarIsland.setHostBigCovered(false) }
        if (keepFlower) {
            runCatching {
                showFlowerOnly(
                    ctx,
                    badge ?: lastBadge,
                    docked ?: DockBus.mediaDocked,
                    live ?: DockBus.musicLive
                )
            }
        }
        if (notifyApp) {
            // 回告的是 CLOSE ALL = "宿主这边全收了"。App 收到 from=HOST 的 CLOSE 按不回声规则
            // 不会再叫宿主收小面板，所以这里必须先把宿主自己的小面板收掉。
            // 19:57:46 宿主大胶囊「停留到点」回告后，44.8 开的联系人层一直留在屏上
            // （46.912 仍报 layer=2 在屏，直到 56.6 下一个测试才被顶掉）。
            runCatching { HostInboxPanel.hide("宿主大胶囊收起[$reason]") }
            notifyBigClosed(ctx, reason)
        }
    }

    fun isHostBigShowing(): Boolean = HostBigCapsule.isShowing()

    fun show(
        ctx: Context,
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        preview: Boolean,
        snapshot: IslandPrefs.Snapshot,
        badge: Int = -1
    ): Boolean {
        lastSnapshot = snapshot
        CapsuleSwipe.animationsEnabled = snapshot.animationsEnabled
        val message = IslandMessage(pkg, title, text, System.currentTimeMillis(), pendingIntent)
        if (!preview) {
            IslandInbox.add(message)
            shown = message
        }

        // 横屏游戏 / 横屏视频：只入队、不建窗。窗口建起来再被 hideAll 收掉会闪一下，
        // 所以在这一步就断掉；退出场景后花上的角标照旧能点开看。
        if (!preview && GameGuard.isSuppressed()) {
            lastDrawPath = "suppressed"
            lastDrawWindowType = 0
            Log.d(TAG, "host suppressed (game/video), queue only: $pkg")
            return false
        }

        // 自建窗口优先。状态栏注入只能画进状态栏那条 ~34dp 高的窗口表面，
        // 62dp 的胶囊下半截会被裁掉（就是「小花被主界面遮住」的样子）。
        val view = ensure(ctx)
        // 宿主自己的 IslandInbox 只有它收到的那几条；面板/花上的总数必须用 App 带过来的。
        val badgeCount = if (badge >= 0) badge else IslandInbox.size
        // 预览不要带角标：宿主自己那份队列是落盘旧快照，预览上顶个「×N」很怪
        view.setBadge(if (preview) 0 else badgeCount)
        if (view.show(title, text, pkg, pendingIntent, snapshot, preview, animated = true)) {
            windowEverCreated = true
            lastDrawPath = "host_window"
            lastDrawWindowType = view.chosenWindowType
            // 窗口接管了显示就不要再让注入层留花，一朵就够；
            // 预览例外：位置页要同时看见花和胶囊，不能把注入花收掉
            if (!preview && StatusBarIsland.isReady) StatusBarIsland.hideAll()
            // 宿主大胶囊换位置/高度后，已经开着的小面板按宿主真实底边跟过去
            syncHostPanelGeometry()
            return true
        }
        Log.d(TAG, "host window show failed, fallback to statusbar injection")
        // 统一管理（用户定 2026-12-09）：大胶囊归 App 快照驱动宿主窗口画，旧状态栏注入这条不许再补一朵。
        // 状态栏那条只有 ~34dp 高，62dp 的胶囊下半截被裁掉、位置还贴在状态栏上，
        // 于是屏上同时出现「很高的一颗」（注入）和正常位置的一颗（窗口）——16:57 那局的重复就是它。
        // 只有「自动」模式才允许退回状态栏注入这条老路。
        // 强制 UI 时交给 HOST_WINDOW（hostBigInject 已为真）；强制 API / APP 时老路也不许补画。
        if (!preview && (snapshot.hostBigInject || snapshot.carrierMode != IslandPrefs.CARRIER_AUTO)) {
            lastDrawPath = "skip_legacy_inject"
            lastDrawWindowType = 0
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "状态栏注入", "IslandSystemUiHost",
                "注入开着，旧注入路径不再画大胶囊（交给 App 快照→HOST_WINDOW）"
            )
            return false
        }

        if (StatusBarIsland.isReady) {
            bindStatusBarIsland(ctx)
            StatusBarIsland.setBadge(badgeCount)
            if (StatusBarIsland.show(ctx, title, text, pkg, pendingIntent, preview, snapshot)) {
                lastDrawPath = "statusbar_injection"
                lastDrawWindowType = 9999
                return true
            }
            Log.d(TAG, "statusbar injection show failed too")
        }
        lastDrawPath = "none"
        lastDrawWindowType = 0
        return false
    }

    /** 点大胶囊：跳转 → 删这条 → 同应用还有就显示下一条，否则收花 */
    private fun onBigCapsuleTap(context: Context) {
        val message = shown ?: return
        IslandLaunch.open(context, message.pending, message.pkg, message.push)
        IslandInbox.removeMessage(message)
        shown = null
        val next = IslandInbox.newestOf(message.pkg)
        if (next != null) showMessage(context, next, preview = false) else hide()
    }

    fun showMessage(ctx: Context, message: IslandMessage, preview: Boolean) {
        shown = message
        val view = ensure(ctx)
        view.setBadge(IslandInbox.size)
        if (view.show(
                title = message.title,
                text = message.text,
                pkg = message.pkg,
                pendingIntent = message.pending,
                config = lastSnapshot,
                preview = preview,
                animated = true
            )
        ) return
        Log.d(TAG, "host window showMessage failed, fallback to statusbar injection")
        if (!preview && (lastSnapshot.hostBigInject ||
                lastSnapshot.carrierMode != IslandPrefs.CARRIER_AUTO)
        ) {
            // 同上：老路径不许再画一颗，否则和 App 快照驱动的宿主窗口重复。
            return
        }
        if (StatusBarIsland.isReady) {
            StatusBarIsland.setBadge(IslandInbox.size)
            if (StatusBarIsland.show(
                    ctx, message.title, message.text, message.pkg, message.pending, preview, lastSnapshot
                )
            ) return
        }
    }

    fun removeMessage(pkg: String, text: String?) {
        val left = IslandInbox.remove(pkg, text)
        if (left <= 0) {
            hide()
            island?.setBadge(0)
        } else {
            island?.setBadge(left)
            if (injectedFlowerAllowed()) StatusBarIsland.setBadge(left)
        }
    }

    /** 音乐岛在 App 里展开/收起：宿主消息胶囊同步让位，避免两个窗口压在同一个 y */
    fun onMediaLayout(expanded: Boolean) {
        DockBus.mediaExpanded = expanded
        island?.let { runCatching { it.repositionForMedia() } }
        island?.let { runCatching { it.publishCarrierState() } }
        syncHostPanelGeometry()
        if (StatusBarIsland.isReady) {
            runCatching { StatusBarIsland.setMediaExpanded(expanded) }
        }
    }

    /** 只收位置页预览：真实消息胶囊、未读花和音乐岛都不动 */
    fun hidePreview() {
        island?.hidePreviewIfShowing()
        StatusBarIsland.hidePreview()
    }

    fun hide() = hide(keepPanel = false)

    /** App 主动发的「只收宿主胶囊」：这是接管，不是宿主生命周期结束，不能再回告 App 收小面板。 */
    private var suppressCloseNotify = false

    /** 统一大面板接管单条时只收宿主胶囊，宿主小面板还开着就留着。 */
    fun hideCapsuleOnly() {
        suppressCloseNotify = true
        try {
            hide(keepPanel = true)
        } finally {
            suppressCloseNotify = false
        }
    }

    @Volatile
    private var lastBigClosedAt = 0L

    /**
     * 宿主大胶囊（窗口态/状态栏注入态）真正收起时回告 App。
     * 以前只有 App→宿主方向的 HIDE_CAPSULE；宿主自己 5s 到点、上划/横滑、点掉最后一条时，
     * App 的小承载完全不知道，仍按旧 carrier 贴在屏上。
     */
    fun notifyBigClosed(ctx: Context?, reason: String) {
        if (suppressCloseNotify) return
        val now = android.os.SystemClock.uptimeMillis()
        // 窗口态和注入态可能在同一轮 closeVisible 里先后各收一次，250ms 内只发一条。
        if (now - lastBigClosedAt < 250L) return
        lastBigClosedAt = now
        val c = ctx ?: context ?: return
        Log.d(TAG, "host big closed -> app: $reason")
        IslandBridge.hostBigClosed(c, reason)
    }

    private fun hide(keepPanel: Boolean) {
        if (!keepPanel) panel?.hide()
        // 关键：角标以 App 下发的 lastBadge 为准。
        // 宿主自己的 IslandInbox 只有「这次经宿主显示的那条」，拿它判 0 会把 App 里
        // 16 条消息的花当成空花 hideAll 掉 —— 表现就是「点一次花之后花再也没回来」。
        val badgeNow = maxOf(lastBadge, IslandInbox.size)
        // 「还在播」也算要留花：面板展开时 mediaDocked 是 false，以前只判 docked，
        // 一收胶囊就把花整朵 hideAll 掉，屏上空 1 秒后才被 App 看门狗补回来
        //（10:04:18.086 花收起 → 19.119 RESTOR 重新落位）。
        val keepFlower = badgeNow > 0 || mediaDockAlive() || DockBus.musicLive
        context?.let { sendFlowerState(it, keepFlower) }
        // 一次只留一朵花。窗口态花朵在窗口里（island.hide() 会把窗口缩成花），
        // 再顺手让注入状态栏也画一朵，就是屏幕上上下两朵花的来源。
        if (injectedFlowerAllowed()) {
            StatusBarIsland.setBadge(badgeNow)
            if (!keepFlower) StatusBarIsland.hideAll() else StatusBarIsland.hide()
        }
        island?.hide()
        if (!injectedFlowerAllowed()) StatusBarIsland.hideAll()
    }

    fun destroy() {
        stopInjectionHeartbeat()
        context?.let { runCatching { HostBigCapsule.hide(it, "宿主销毁") } }
        StatusBarIsland.destroy()
        panel?.destroy()
        panel = null
        island?.destroy()
        island = null
        context = null
    }
}
