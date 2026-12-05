package com.example.dynamicislandxposed

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * 共用的「收纳花朵」：音乐胶囊和消息胶囊收起来时都停靠到这里，全屏只有一个花。
 *
 * 以前两个胶囊各自带一个小花窗口，两个都停在顶部正中就叠成双花、还会互相抢点击。
 * 这里把花朵独立成一个窗口，谁先停靠谁设置点击行为；点击时消息优先（有消息就弹面板），
 * 没消息才把音乐胶囊展开回来。
 */
object DockBus {

    private const val TAG = "DynamicIsland"

    private var wm: WindowManager? = null
    private var container: FrameLayout? = null
    private var flower: FlowerView? = null
    private var params: WindowManager.LayoutParams? = null
    private var systemWindow = false
    private var badge = 0

    private var previewView: View? = null
    private var previewWm: WindowManager? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 有消息时点花朵做什么（弹应用面板） */
    var messageTap: (() -> Unit)? = null

    /** 没消息时点花朵做什么（把音乐胶囊展开回来） */
    var mediaTap: (() -> Unit)? = null

    /** 播放胶囊是否展开在屏幕上：消息胶囊要往下让一个位置 */
    @Volatile
    var mediaExpanded = false

    /** 新消息大胶囊已经并进音乐岛窗口：下方应用面板再让一个胶囊位 */
    @Volatile
    var mediaMessageExpanded = false

    /** 大胶囊面板的真实高度（dp）：0=没显示；每多一行 +58+6，四行最多 250 */
    @Volatile
    var bigPanelHeightDp = 0

    /** 大胶囊整块（含拆出去的消息窗）在屏幕上的实际底边（px）。小面板落位以它为准，别只信 dp 估算 */
    var bigPanelBottomPx = 0

    /**
     * 大胶囊窗口此刻的实测底边（屏幕 px），没有窗/已停靠返回 0。
     * bigPanelBottomPx 只在窗口改高时刷新，窗口被让位、下滑、转场时是旧值，
     * 小面板照旧值落位就会压在大胶囊上，所以落位时直接问窗口拿实时值。
     */
    var liveBigBottomPx: () -> Int = { 0 }

    /** 大胶囊里正在显示下载行 / 通话行：这两行是自动常驻，不参与 3s 回缩 */
    @Volatile
    var downloadExpanded = false
    @Volatile
    var callExpanded = false

    /** 小胶囊列表（应用层/联系人层）当前是否在屏幕上：大胶囊入场要先让它下移 */
    @Volatile
    var smallPanelShowing = false

    /**
     * 大胶囊正在入场：先别让小胶囊列表让位，等大胶囊落位后再下移。
     * 优先级：大胶囊新增效果 → 小胶囊下移 → 小胶囊新增行。
     */
    @Volatile
    var holdPanelYield = false

    /**
     * 面板已经展开、又来了新消息：先让小胶囊下移，再放大胶囊入场。
     * 置 true 后大胶囊窗口照常建好（停在屏外左侧、alpha 0），但不自己起跑，
     * 由服务在小胶囊让位动画结束后调 startDeferredEnter() 放行。
     */
    @Volatile
    var deferEnter = false

    /** 大胶囊正在入场（含落点果冻）：小胶囊列表的入场要排在它后面 */
    @Volatile
    var bigCapsuleEntering = false

    /** 小胶囊列表上方是否有大胶囊：决定它是否要为大胶囊让出那 70ms 的节奏 */
    val bigCapsuleAbove: Boolean
        get() = bigPanelHeightDp > 0 ||
            (BigCapsulePanelHost.peek()?.visibleHeightDp() ?: 0) > 0

    /** 播放胶囊出现/消失时通知面板重新定位（收纳胶囊跟着上移下移） */
    var onMediaLayoutChanged: (() -> Unit)? = null

    /** 小面板收起：花朵态的旧窗要回到固定落位，别停在面板让位时挪过去的半空 */
    var onPanelClosed: (() -> Unit)? = null

    /**
     * 大胶囊被纵向拖动时，把整组偏移同步给在屏的小面板（一起下划/上移）；
     * 松手回弹也走 release。面板自己注册/注销，大胶囊不持有面板实例。
     */
    var panelGroupDrag: ((offsetPx: Int) -> Unit)? = null
    var panelGroupRelease: (() -> Unit)? = null

    /** 小面板松手/回弹结束：大胶囊被让位锁压住时，由服务在这里补一次放行 */
    var onSmallPanelIdle: (() -> Unit)? = null

    /** 播放器是否收在这朵花里：有它花就不能因为消息清零而消失 */
    @Volatile
    var mediaDocked = false

    /**
     * 是否真有音乐在播（不要求已收进花里）。
     * 唱片盘样式看这个：音乐岛展开、收起时花都该有唱片层；
     * mediaDocked 只负责「点花是展开播放器还是开面板」这类行为。
     */
    @Volatile
    var musicLive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            // 播放/暂停会让花换形态：圆形 ↔ 96dp 胶囊，窗口宽度得跟着改，不能只重绘
            val hook = onMusicLiveChanged ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { hook(value) }
            }
        }

    /** 由当前画花的那一方注册：play/pause 时重排花的窗口宽度 */
    var onMusicLiveChanged: ((Boolean) -> Unit)? = null

    /** 灵动岛窗口自己变成花时置 true：它的花也算「有花」 */
    @Volatile
    var islandOwnsFlower = false

    /** 由 IslandView 注册：把花画进它自己的窗口里，成功返回 true */
    var islandFlowerShow: ((Int) -> Boolean)? = null

    fun isShowing(): Boolean = container != null || islandOwnsFlower

    /** 诊断用：本地小花窗当前真实几何；islandOwnsFlower 时几何在 IslandView 那一侧 */
    fun liveGeometry(): String {
        val p = params ?: return if (islandOwnsFlower) "岛窗承载" else "无窗"
        val fv = flower
        val shape = if (fv == null) "无花视图" else
            "${if (fv.isPill) "胶囊" else "圆"}${fv.width}x${fv.height}"
        return "y=${p.y} x=${p.x} 窗=${p.width}x${p.height} $shape"
    }

    /**
     * 音乐已经不在播：把「收在花里」的状态和那朵只有音乐的花一起撤掉。
     * 队列里还有消息时宿主会自己把花留着（只撤音乐那一份）。
     */
    fun clearMediaDock(context: Context) {
        if (!mediaDocked) return
        mediaDocked = false
        mediaTap = null
        val ctx = context.applicationContext ?: context
        if (IslandPrefs.hostInjected(ctx)) {
            // 只撤音乐那一份：队列里还有消息就把角标继续推给宿主，
            // 以前一律 -1，宿主会把消息花也一起 hideAll，就成了「花突然没了」。
            if (badge > 0) IslandBridge.hostFlower(ctx, badge, false, false)
            else IslandBridge.hostFlower(ctx, -1, false, false)
        } else if (IslandPrefs.systemUiHost(ctx)) {
            IslandBridge.hostFlower(ctx, -1, false, false)
            // 宿主这条通路现在不成立（未注入/没窗）：也把本地这朵「唱片花」换成纯消息花
            val islandNow = islandFlowerShow
            val shown = islandNow != null && islandNow(badge)
            if (!shown) {
                if (badge > 0) dock(ctx, IslandPrefs.load(ctx).dockDp, badge, false) else remove()
            }
        } else {
            // 岛窗口承载时让它自己改形态：有消息就是图标环，没消息就撤窗
            val islandNow = islandFlowerShow
            val shown = islandNow != null && islandNow(badge)
            if (!shown) {
                // 岛窗按设置让位（回落到 App 花窗）或本来就不在：本地花窗自己接手
                if (badge > 0) dock(ctx, IslandPrefs.load(ctx).dockDp, badge, false) else remove()
            }
        }
        Log.d(TAG, "media dock cleared (nothing playing)")
    }

    fun dock(context: Context, sizeDp: Int, badgeCount: Int, useSystemWindow: Boolean) {
        badge = badgeCount.coerceIn(0, 99)
        // 单窗口方案：消息胶囊的灵动岛窗口自己缩成了花，这里绝不能再开第二个窗口。
        // 但这个标记可能是上一轮留下的：窗口早就没了、标记还是 true，
        // 那样这里 return 就会让花彻底没人画（「收起后没有唱片盘」就是这个场景）。
        if (islandOwnsFlower) {
            val islandNow = islandFlowerShow
            if (islandNow != null && islandNow(badge)) {
                Log.d(TAG, "flower hosted by island window badge=$badge")
                return
            }
            islandOwnsFlower = false
            Log.d(TAG, "stale islandOwnsFlower cleared (island window gone)")
        }
        val ctx = context.applicationContext ?: context
        // 宿主接管：花只由宿主那扇灵动岛窗口画，App 进程绝不再开第二朵（就是「两个小花」的来源）。
        // 判据只能是 hostInjected()（含 host_windows > 0）：光开了「接管状态栏」这个开关，
        // 宿主可能根本没注入成功、一扇窗都没建，这时让位就是「收起后没有唱片盘」。
        if (IslandPrefs.hostInjected(ctx)) {
            if (badge > 0 || mediaDocked) IslandBridge.hostFlower(ctx, badge)
            Log.d(TAG, "skip dock flower: host owns it")
            return
        }
        // 灵动岛窗口还在的话，让它自己变成花（单窗口），绝不再开第二个窗口
        val showInIsland = islandFlowerShow
        if (showInIsland != null && showInIsland(badge)) {
            Log.d(TAG, "flower hosted by island window badge=$badge")
            return
        }
        if (container != null) {
            flower?.setBadge(badge)
            flower?.setMediaActive(musicLive)
            flower?.setPill(musicLive)
            // 队列里的应用换了但条数没变时角标不会触发刷新，这里顺手把图标也对齐
            flower?.context?.let { flower?.setAppIcons(appIcons(it)) }
            // 花已经在屏幕上：设置改了（比如位置页拖了「胶囊盒垂直偏移」）也要就地跟上，
            // 以前这里只改角标，花就一直停在旧位置，和新开出来的花不是一个地方 —— 看着就是「花在乱跑」
            reflowForReserve()
            return
        }

        val appCtx = context.applicationContext ?: context
        val mgr = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val snap = IslandPrefs.load(appCtx)
        // 几何只认 FlowerSlot（和注入侧同一套）：窗口＝热区（≥48dp）、花在窗口正中、贴孔对孔心
        val pill = musicLive
        val sizePx = FlowerSlot.sizePx(appCtx, snap)
        val visualW = FlowerSlot.visualWidthPx(appCtx, snap, pill)
        // 注入不可用时这扇窗在状态栏下面：四周留 12dp 透明边（花仍居中，位置不变），
        // 花下面那 12dp 成为可点区，否则状态栏会把整朵花的触摸吃掉（点不动）
        val pad = dp(appCtx, FlowerSlot.FALLBACK_TOUCH_LOCAL_DP)
        val g = FlowerSlot.box(appCtx, snap, pill, extraBelowPx = pad * 2)
        flowerWidthPx = visualW
        onMusicLiveChanged = { reflowMusicShape() }
        val fv = FlowerView(appCtx).apply {
            layoutParams = FrameLayout.LayoutParams(visualW, sizePx, Gravity.CENTER)
            setBadge(badge)
            setMediaActive(musicLive)
            setPill(pill)
            setAppIcons(FlowerIcons.drawables(appCtx, FlowerIcons.ringBitmaps(appCtx)))
        }
        // 透明热区：和注入侧一样铺满整扇窗，花居中；不再额外加 12dp 透明边
        val hitBox = FrameLayout(appCtx).apply { isClickable = true }
        val view = FrameLayout(appCtx).apply { background = null }
        view.addView(fv, FrameLayout.LayoutParams(visualW, sizePx, Gravity.CENTER))
        // 花在「热区 + 上下各 12dp」的窗口里居中：花心不动，下面多出 12dp 可点
        hitBox.addView(view, FrameLayout.LayoutParams(visualW, sizePx, Gravity.CENTER))
        view.isClickable = false
        hitBox.setOnClickListener {
            Log.d(TAG, "dock flower tapped, badge=$badge mediaDocked=$mediaDocked")
            when {
                badge > 0 && messageTap != null -> messageTap?.invoke()
                mediaDocked && mediaTap != null -> mediaTap?.invoke()
                else -> remove() // 既没消息也没音乐：这朵花是残留，点一下收掉
            }
        }

        val p = WindowManager.LayoutParams(
            g.w,
            g.h,
            if (useSystemWindow) 2041 else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // 位置统一走 FlowerSlot：贴孔/不贴孔、横竖屏一套口径，且不再叠「实况让位」
            x = g.xOffset(appCtx.resources.displayMetrics.widthPixels)
            y = g.top - pad
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            if (useSystemWindow) applySystemHints(this)
        }

        var ok = runCatching { mgr.addView(hitBox, p) }.onFailure {
            Log.d(TAG, "dock flower add failed (type ${p.type}): ${it.message}")
        }.isSuccess
        if (!ok) {
            // 系统窗口类型在某些 ROM 上会被 WindowManager 拒，退回普通悬浮窗，至少花还在
            p.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            ok = runCatching { mgr.addView(hitBox, p) }.onFailure {
                Log.d(TAG, "dock flower add failed (fallback 2038): ${it.message}")
            }.isSuccess
        }
        if (!ok) return

        wm = mgr
        container = hitBox
        flower = fv
        params = p
        flowerSizePx = sizePx
        systemWindow = useSystemWindow
        ConfigWatch.observe(appCtx, reserveHook)
        registerConfigReceiver(appCtx)
        fv.startSpin()
        IslandTapDiag.record(
            context,
            "花窗落位 y=${p.y} 大小=${snap.dockDp}dp 宽=${flowerWidthPx}px 高=${p.height}px " +
                "形态=${if (pill) "胶囊" else "圆形"} 角标=$badge 图标=${fv.iconCount} " +
                "兜底透明边=${FlowerSlot.FALLBACK_TOUCH_LOCAL_DP}dp 实况=忽略"
        )
        Log.d(TAG, "dock flower shown size=${sizeDp}dp badge=$badge y=${p.y}")
    }

    /** 转屏 / 实况变化：统一重排（花不吃实况让位，这里实际只跟转屏和设置） */
    private val reserveHook: () -> Unit = { reflowForReserve() }

    private var configReceiver: android.content.BroadcastReceiver? = null
    private var configCtx: Context? = null
    private var flowerSizePx = 0
    private var flowerWidthPx = 0

    /**
     * 设置改了（位置页拖完松手会发 ACTION_CONFIG）就地重排这朵花。
     * 以前花窗只听转屏，位置改了以后老窗还停在旧地方，新开的花却在新位置 —— 就是「花一直乱跑」。
     */
    private fun registerConfigReceiver(appCtx: Context) {
        if (configReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action == IslandBridge.ACTION_CONFIG) reflowForReserve()
            }
        }
        runCatching {
            val filter = android.content.IntentFilter(IslandBridge.ACTION_CONFIG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(r, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(r, filter)
            }
            configReceiver = r
            configCtx = appCtx
        }
    }

    private fun reflowForReserve() {
        val c = container ?: return
        val p = params ?: return
        val appCtx = c.context.applicationContext ?: c.context
        val snap = IslandPrefs.load(appCtx)
        val visual = FlowerSlot.sizePx(appCtx, snap)
        // 宽度跟着形态走：播放中是 3.2×高的胶囊，暂停/有消息时收回圆形
        val w = FlowerSlot.visualWidthPx(appCtx, snap, musicLive)
        val pad = dp(appCtx, FlowerSlot.FALLBACK_TOUCH_LOCAL_DP)
        val g = FlowerSlot.box(appCtx, snap, musicLive, extraBelowPx = pad * 2)
        flowerSizePx = visual
        flowerWidthPx = w
        (flower?.parent as? View)?.layoutParams = FrameLayout.LayoutParams(w, visual, Gravity.CENTER)
        flower?.layoutParams = FrameLayout.LayoutParams(w, visual, Gravity.CENTER)
        if (p.width != g.w || p.height != g.h) {
            p.width = g.w
            p.height = g.h
        }
        p.x = g.xOffset(appCtx.resources.displayMetrics.widthPixels)
        p.y = g.top - pad
        runCatching { (wm ?: return).updateViewLayout(c, p) }
    }

    /** play/pause 换形态：本地小花窗自己重排，岛窗承载时让它重新进花态（那边会重算宽度） */
    private fun reflowMusicShape() {
        if (islandOwnsFlower) {
            islandFlowerShow?.invoke(badge)
            return
        }
        reflowForReserve()
    }

    /** 位置调整页用：把一朵花临时摆出来，看它到底落在哪（2.5 秒后自己收） */
    fun previewFlower(context: Context, sizeDp: Int, xDp: Int, yDp: Int) {
        val appCtx = context.applicationContext ?: context
        val snap = IslandPrefs.load(appCtx).let {
            it.copy(dockDp = sizeDp.coerceIn(14, 72), dockXDp = xDp, dockYDp = yDp)
        }
        // 预览就是真机那一朵：同一套几何、同一份图标、同一个形态（在放音乐就是胶囊）
        previewPlate(appCtx, snap, pill = mediaDocked && musicLive, badge = IslandInbox.size, keepMs = 2500L)
    }

    /** 设置页「预览唱片胶囊」：同一套窗口/几何，只是强制胶囊形态 */
    fun previewPill(context: Context) {
        val appCtx = context.applicationContext ?: context
        previewPlate(appCtx, IslandPrefs.load(appCtx), pill = true, badge = 0, keepMs = 4000L)
    }

    /** 预览的唯一实现：窗口、几何、图标、形态都跟真机那条路一致 */
    private fun previewPlate(context: Context, snap: IslandPrefs.Snapshot, pill: Boolean, badge: Int, keepMs: Long) {
        removePreview()
        val appCtx = context.applicationContext ?: context
        val mgr = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val size = FlowerSlot.sizePx(appCtx, snap)
        val visualW = FlowerSlot.visualWidthPx(appCtx, snap, pill)
        val g = FlowerSlot.box(appCtx, snap, pill)
        val fv = FlowerView(appCtx).apply {
            layoutParams = FrameLayout.LayoutParams(visualW, size, Gravity.CENTER)
            setBadge(badge)
            setMediaActive(pill)
            setPill(pill)
            setAppIcons(FlowerIcons.drawables(appCtx, FlowerIcons.ringBitmaps(appCtx)))
            startSpin()
        }
        val p = WindowManager.LayoutParams(
            g.w,
            g.h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = g.xOffset(appCtx.resources.displayMetrics.widthPixels)
            y = g.top
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
            }
        }
        runCatching { mgr.addView(fv, p) }.onFailure {
            Log.d(TAG, "preview plate failed: ${it.message}")
        }.onSuccess {
            previewView = fv
            previewWm = mgr
            mainHandler.postDelayed({ removePreview() }, keepMs)
        }
    }

    fun removePreview() {
        previewView?.let { v -> runCatching { previewWm?.removeView(v) } }
        previewView = null
        previewWm = null
    }

    /** 收纳里的应用图标，按最近顺序取，最多 6 个（唯一来源见 FlowerIcons） */
    private fun appIcons(context: Context): List<android.graphics.drawable.Drawable> =
        FlowerIcons.drawables(context, FlowerIcons.ringBitmaps(context))

    fun setBadge(count: Int) {
        badge = count.coerceIn(0, 99)
        if (islandOwnsFlower) return
        flower?.setBadge(badge)
        // 角标数变了不影响形态（胶囊只看有没有音乐），但窗口宽度可能刚从圆形变过来，顺手对齐一次
        if (container != null) reflowForReserve()
        val ctx = flower?.context
        if (ctx != null) flower?.setAppIcons(appIcons(ctx))
        // 没消息、也没把播放器收在这里 → 花没有存在意义，直接撤掉
        if (badge == 0 && !mediaDocked) remove()
    }

    /** 宿主回传了图标环：本地花窗按新的一份重画（App 自己队列非空时仍用自己那份） */
    fun refreshIcons(context: Context) {
        val ctx = context.applicationContext ?: context
        flower?.setAppIcons(appIcons(ctx))
    }

    fun remove() {
        mediaDocked = false
        onMusicLiveChanged = null
        removeOwnWindow()
    }

    /**
     * 设置换了胶囊盒承载方式：撤掉当前这朵，按新配置原地重开。
     * 角标和「播放器收在花里」的状态原样带过去，不然切一下设置音乐花就没了。
     */
    fun restart(context: Context) {
        val ctx = context.applicationContext ?: context
        if (badge <= 0 && !mediaDocked) return
        val b = badge
        val media = mediaDocked
        removeOwnWindow()
        mainHandler.postDelayed({
            mediaDocked = media
            dock(ctx, IslandPrefs.load(ctx).dockDp, b, false)
        }, 120L)
    }

    /** 只摘掉 DockBus 自己的小花窗口，不动灵动岛那扇窗口 */
    fun removeOwnWindow() {
        runCatching { ConfigWatch.unobserve(reserveHook) }
        configReceiver?.let { r -> runCatching { configCtx?.unregisterReceiver(r) } }
        configReceiver = null
        configCtx = null
        val view = container ?: return
        flower?.stopSpin()
        runCatching { wm?.removeView(view) }
        container = null
        flower = null
        params = null
        wm = null
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun applySystemHints(p: WindowManager.LayoutParams) {
        runCatching { p.token = android.os.Binder() }
        runCatching {
            WindowManager.LayoutParams::class.java
                .getMethod("setTrustedOverlay").invoke(p)
        }
        runCatching {
            val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
            field.isAccessible = true
            field.setInt(p, field.getInt(p) or 0x01000000)
        }
    }
}
