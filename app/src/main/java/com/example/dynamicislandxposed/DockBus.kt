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
import android.os.SystemClock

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
    private var previewBox: FrameLayout? = null
    private var previewFlowerView: FlowerView? = null
    private val flowerCarrierKey = Any()
    private val previewCarrierKey = Any()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 点这朵花要做什么：唯一入口，由服务挂上，不再按形态分情况 */
    var onTap: (() -> Unit)? = null

    /** 遗留字段：仍有人在写，但点击已不看它们（只作为「音乐是否停靠在花里」的状态位） */
    var messageTap: (() -> Unit)? = null
    var mediaTap: (() -> Unit)? = null

    /**
     * 用户最后一次「自己动手把胶囊拉出来」的时刻（点花 / 点胶囊盒）。
     * 用来区分「用户要看」和「新消息自动弹」：前者才把收起的下载行挂回去。
     */
    var userOpenAt = 0L
    var onMediaTapFallback: (() -> Unit)? = null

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

    /**
     * 小胶囊列表是否在屏（用户定 2026-12-09，统一管理）：**一份状态、一个写入口**。
     * 以前有三份（DockBus 的静态、hostPanelActive、跨进程承载），每条路径各写各的，
     * 换一个入口就有一份没人写——14:29、16:45 两次「让位锁=直接起跑」都是这么来的。
     * 现在只按 owner 分槽，App 侧由命令层（panelShow/panelHide）写，宿主只读。
     */
    @Volatile private var smallHost = false
    @Volatile private var smallApi = false
    /** 宿主进程自己那份（同一个类在 SystemUI 里跑，只影响宿主内部判断，不跨进程） */
    @Volatile private var smallHostView = false

    val smallPanelShowing: Boolean get() = smallHost || smallApi || smallHostView

    fun isSmallPanelOn(owner: String): Boolean = when (owner) {
        "host" -> smallHost
        "api" -> smallApi
        "hostview" -> smallHostView
        else -> smallPanelShowing
    }

    /** 唯一写入口：owner=host（App 的宿主面板）/ api（App 的 API 面板）/ hostview（宿主进程内） */
    fun setSmallPanelVisible(visible: Boolean, owner: String) {
        when (owner) {
            "host" -> smallHost = visible
            "api" -> smallApi = visible
            "hostview" -> smallHostView = visible
            else -> return
        }
    }

    /**
     * 大胶囊正在入场：先别让小胶囊列表让位，等大胶囊落位后再下移。
     * 优先级：大胶囊新增效果 → 小胶囊下移 → 小胶囊新增行。
     *
     * 真身放在 [CapsuleEntry]：那边置真时会挂 700ms 超时，到点强制放行。
     * 以前这几个标记散在三处互相等，一次回调没回来就是永久卡死（胶囊不弹 / 面板不动），
     * 这里只保留读写入口，方便老的判断点不用改。
     */
    /**
     * 小面板行入场的起跑延时：点花时设成大胶囊落定的时刻（`ENTER_MS + GAP_MS`），
     * 面板可以立刻建窗（建窗有 ~300ms 成本），但行的左入要等大胶囊落定。
     * 以前是「等大胶囊播完 → 再建面板 → 再等 90ms 预备拍」，中间硬生生空出一拍。
     * 读完即清零，别影响后续所有普通新增行。
     */
    @Volatile
    var panelEntryDelayMs: Long = 0L

    /**
     * 大胶囊正在排队入场（收批 32ms 窗口里，窗口已建、还没起跑）。
     * 小面板新增行要靠它决定「等大胶囊落位再进来」，否则下排会抢在上排前面动
     * （21:18 日志：小面板 45.404 起跑，大胶囊 45.521 才起跑）。
     */
    @Volatile
    var bigCapsuleEnterQueued: Boolean = false

    var holdPanelYield: Boolean
        get() = CapsuleEntry.holdPanelYield
        set(value) { CapsuleEntry.holdPanelYield = value }

    /**
     * 面板已经展开、又来了新消息：先让小胶囊下移，再放大胶囊入场。
     * 置 true 后大胶囊窗口照常建好（停在屏外左侧、alpha 0），但不自己起跑，
     * 由服务在小胶囊让位动画结束后调 startDeferredEnter() 放行。超时同样由 [CapsuleEntry] 兜。
     */
    var deferEnter: Boolean
        get() = CapsuleEntry.deferEnter
        set(value) { CapsuleEntry.deferEnter = value }

    /** 大胶囊正在入场（含落点果冻）：小胶囊列表的入场要排在它后面 */
    var bigCapsuleEntering: Boolean
        get() = CapsuleEntry.bigCapsuleEntering
        set(value) { CapsuleEntry.bigCapsuleEntering = value }

    /** 大胶囊整窗起跑的时刻（uptime）与这一组的颗数：小面板据此对齐流水 */
    @Volatile
    var bigEnterStartedAt: Long = 0L

    @Volatile
    var bigEnterRowCount: Int = 0

    /**
     * 小面板第一条应该比「大胶囊这一刻」晚多少毫秒：
     * 大胶囊 N 颗按 0/90/…/(N-1)*90 起跑，小面板第一条接在第 N*90，
     * 正好接在最后一颗后面 90ms，整条流水自上而下不断档。
     * 还没起跑（收批里）时返回 0，由调用方按「等起跑」处理。
     */
    fun bigEnterLeadMs(): Long = EntryQueue.panelLeadMs()

    /** 小胶囊列表上方是否有大胶囊：决定它是否要为大胶囊让出那 70ms 的节奏 */
    val bigCapsuleAbove: Boolean
        get() = bigPanelHeightDp > 0 ||
            (BigCapsulePanelHost.peek()?.visibleHeightDp() ?: 0) > 0

    /** 播放胶囊出现/消失时通知面板重新定位（收纳胶囊跟着上移下移） */
    var onMediaLayoutChanged: (() -> Unit)? = null

    /** 小面板收起：花朵态的旧窗要回到固定落位，别停在面板让位时挪过去的半空 */
    var onPanelClosed: (() -> Unit)? = null

    /** 大胶囊面板整块收起：小面板/API 行面板/宿主面板统一从这里收，不再各自等超时 */
    var onBigPanelClosed: (() -> Unit)? = null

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
     * 大胶囊（音乐岛/消息）最近一次收起的时间。
     *
     * 轮询那条「补显示音乐岛」只看「没在显示、也没被手动关掉」，可自动回缩之后这两个条件
     * 恰好都成立 —— 收紧 1.2 秒后它就又弹一次，再超时收起，看起来就是「收不完的音乐岛」。
     * 这里记一个冷却窗口，刚收起的不允许被轮询立刻补回来。
     */
    @Volatile
    private var hiddenAtMs = 0L

    @Volatile
    private var hiddenPkg = ""

    fun noteCapsuleHidden(pkg: String) {
        hiddenAtMs = android.os.SystemClock.uptimeMillis()
        hiddenPkg = pkg
    }

    /** @param windowMs 冷却窗口：这段时间内同一来源的音岛不允许被轮询补显示 */
    fun capsuleHiddenRecently(pkg: String, windowMs: Long): Boolean {
        val at = hiddenAtMs
        if (at <= 0L) return false
        if (android.os.SystemClock.uptimeMillis() - at >= windowMs) return false
        return hiddenPkg.isEmpty() || pkg.isEmpty() || hiddenPkg == pkg
    }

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

    /** 最近一次「点花打开小面板」的 uptime：大胶囊在退场时用它判断面板是不是刚开、别被旧的一次收起带走 */
    @Volatile
    var lastPanelOpenAt: Long = 0L

    /** 由 IslandView 注册：把花画进它自己的窗口里，成功返回 true */
    var islandFlowerShow: ((Int) -> Boolean)? = null

    fun isShowing(): Boolean = container != null ||
        FlowerCarrier.isRegistered(FlowerCarrier.KIND_ISLAND)

    /** 花是不是画在 DockBus 自己这扇小窗里（岛窗承载时为 false，那一份由岛窗自己收） */
    fun hasOwnWindow(): Boolean = container != null

    /**
     * 位置页正在「直接拖这朵真花」。
     * 这时候花是给人当标尺看的，不接点击（否则它会吃掉调整页顶部那几个按钮的触摸），
     * 也不能因为角标为 0 被 setBadge / remove 顺手收掉。
     */
    @Volatile
    private var adjustMode = false

    /** 这朵花是调整页临时开出来的（本来没有消息也没在播）：退出页面要收回去 */
    private var adjustTemp = false

    fun isAdjusting(): Boolean = adjustMode

    /** 展开层（大胶囊 / 小面板）在屏期间把花留起来：撤窗但不动 badge / mediaDocked */
    @Volatile
    private var suppressed = false

    /** 恢复时重建窗口要用它，removeOwnWindow 不会清 */
    private var lastCtx: android.content.Context? = null

    fun isSuppressed(): Boolean = suppressed

    /**
     * 展开层占屏时花要让位，收起后再按原状态接回来。
     * 以前播放中（mediaDocked=true）花永远留着，于是「正在放歌 + 有消息」展开胶囊时，
     * 花和展开的胶囊同时在屏上叠着。
     */
    fun setSuppressed(on: Boolean) {
        if (suppressed == on) return
        suppressed = on
        if (on) {
            removeOwnWindow("展开层让位（抑制态）")
        } else {
            val ctx = lastCtx ?: return
            if (badge > 0 || mediaDocked) dock(ctx, IslandPrefs.load(ctx).dockDp, badge, false)
        }
    }

    /** 诊断用：本地小花窗当前真实几何；岛窗开花时几何在 IslandView 那一侧 */
    fun liveGeometry(): String {
        val p = params ?: return if (FlowerCarrier.isVisible(FlowerCarrier.KIND_ISLAND)) "岛窗承载" else "无窗"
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
        // 只撤音乐那一份：有消息就换成纯消息花，没消息就收花。
        // 开还是收交给 FlowerCarrier 的同一个判据，不再在这里重写分支。
        DockBus.musicLive = false
        FlowerCarrier.refresh(ctx, "媒体停")
        Log.d(TAG, "media dock cleared (nothing playing)")
    }

    fun dock(context: Context, sizeDp: Int, badgeCount: Int, useSystemWindow: Boolean) {
        badge = badgeCount.coerceIn(0, 99)
        lastCtx = context.applicationContext ?: context
        // 展开层还在屏上：只记状态，不开窗；收起时 setSuppressed(false) 会来接
        if (suppressed) {
            Log.d(TAG, "skip dock flower: expanded layer holds it, badge=$badge media=$mediaDocked")
            IslandTapDiag.recordEvent(lastCtx, "FLOWER", "花", "DockBus", "落花跳过：抑制中 badge=$badge")
            return
        }
        // 单窗口方案：消息胶囊的灵动岛窗口自己缩成了花，这里绝不能再开第二个窗口。
        // 是否在屏只认 FlowerCarrier 的登记事实，不再维护第二份布尔标记。
        if (FlowerCarrier.isRegistered(FlowerCarrier.KIND_ISLAND)) {
            val islandNow = islandFlowerShow
            if (islandNow != null && islandNow(badge)) {
                Log.d(TAG, "flower hosted by island window badge=$badge")
                IslandTapDiag.recordEvent(lastCtx, "FLOWER", "花", "DockBus", "落花交给岛窗 badge=$badge")
                return
            }
            FlowerCarrier.unregisterKind(FlowerCarrier.KIND_ISLAND, "岛窗承载已失效")
            Log.d(TAG, "stale island flower carrier cleared (renderer missing)")
        }
        val ctx = context.applicationContext ?: context
        // 宿主接管：花只由宿主那扇灵动岛窗口画，App 进程绝不再开第二朵（就是「两个小花」的来源）。
        // 判据只能是 hostInjected()（含 host_windows > 0）：光开了「接管状态栏」这个开关，
        // 宿主可能根本没注入成功、一扇窗都没建，这时让位就是「收起后没有唱片盘」。
        if (IslandPrefs.hostInjected(ctx)) {
            if (badge > 0 || mediaDocked) IslandBridge.hostFlower(ctx, badge)
            Log.d(TAG, "skip dock flower: host owns it")
            IslandTapDiag.recordEvent(ctx, "FLOWER", "花", "DockBus", "落花跳过：宿主接管 badge=$badge")
            return
        }
        // 灵动岛窗口还在的话，让它自己变成花（单窗口），绝不再开第二个窗口
        val showInIsland = islandFlowerShow
        if (showInIsland != null && showInIsland(badge)) {
            Log.d(TAG, "flower hosted by island window badge=$badge")
            IslandTapDiag.recordEvent(ctx, "FLOWER", "花", "DockBus", "落花交给岛窗 badge=$badge")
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
            FlowerCarrier.update(flowerCarrierKey, true)
            // 这条以前是静默的：链路里看不到「该落花」却没落花记录，会被误读成花丢了
            IslandTapDiag.recordEvent(lastCtx, "FLOWER", "花", "DockBus", "花已在屏，就地重排 badge=$badge")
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
        // 点花只有一件事：把胶囊弹出来。这里不再按 badge / mediaDocked / mediaTap 分情况——
        // 那些判据说的是「哪条路给变量赋过值」，不是「现在屏幕上有什么」，
        // 漏一条就会掉进 else，表现是「点一下盘没了、胶囊也没出来」。
        // 具体弹哪一层由服务按真实状态决定（[DockBus.onTap]）。
        hitBox.setOnClickListener {
            Log.d(TAG, "dock flower tapped, badge=$badge musicLive=$musicLive")
            onTap?.invoke()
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
        if (!ok) {
            IslandTapDiag.recordEvent(lastCtx, "FLOWER", "花", "DockBus", "落花失败：加窗被拒 badge=$badge")
            return
        }

        wm = mgr
        container = hitBox
        flower = fv
        params = p
        flowerSizePx = sizePx
        systemWindow = useSystemWindow
        ConfigWatch.observe(appCtx, reserveHook)
        registerConfigReceiver(appCtx)
        fv.startSpin()
        FlowerCarrier.register(
            flowerCarrierKey, FlowerCarrier.KIND_DOCK, "App花窗", appCtx,
            visible = true,
            frame = { currentFrame() },
            dismiss = { removeOwnWindow("FlowerCarrier 统一清退") }
        )
        hitBox.post { FlowerCarrier.update(flowerCarrierKey, true) }
        // 以前这里是 record()（只留最后一句人话），链路里根本看不到落花，
        // 「该落花没落花」和「花丢了」就分不清了。
        IslandTapDiag.recordEvent(
            context, "FLOWER", "花", "DockBus",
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
        FlowerCarrier.update(flowerCarrierKey, true)
    }

    /** 花窗在屏幕上的真实矩形；还没量到尺寸时返回 null，别把 0x0 当在屏。 */
    private fun currentFrame(): CarrierFrame? {
        val c = container ?: return null
        if (!c.isAttachedToWindow || c.width <= 0 || c.height <= 0) return null
        val loc = IntArray(2)
        runCatching { c.getLocationOnScreen(loc) }
        if (loc[0] == 0 && loc[1] == 0 && c.width <= 0) return null
        return CarrierFrame(loc[0], loc[1], c.width, c.height)
    }

    /** play/pause 换形态：本地小花窗自己重排，岛窗承载时让它重新进花态（那边会重算宽度） */
    private fun reflowMusicShape() {
        if (FlowerCarrier.isRegistered(FlowerCarrier.KIND_ISLAND)) {
            val render = islandFlowerShow
            if (render != null && render(badge)) return
            // 表里说在屏、渲染回调却没了：先把陈旧承载注销，再让 DockBus 自己接住。
            FlowerCarrier.unregisterKind(FlowerCarrier.KIND_ISLAND, "岛窗渲染回调丢失")
        }
        reflowForReserve()
    }

    /**
     * 位置页早就不开预览窗了（dev-220：直接拖真花），这朵花不会再被预览顶掉，
     * 保留这个判据只是让看门狗那段代码不用改分支。
     */
    fun isPreviewHolding(): Boolean = false

    /** 设置页「预览唱片胶囊」：同一套窗口/几何，只是强制胶囊形态 */
    fun previewPill(context: Context) {
        val appCtx = context.applicationContext ?: context
        previewPlate(appCtx, IslandPrefs.load(appCtx), pill = true, badge = 0, keepMs = 4000L)
    }

    /** 预览的唯一实现：窗口、几何、图标、形态都跟真机那条路一致 */
    private var previewToken = 0

    private fun previewPlate(context: Context, snap: IslandPrefs.Snapshot, pill: Boolean, badge: Int, keepMs: Long) {
        val appCtx = context.applicationContext ?: context
        val mgr = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val g = FlowerSlot.box(appCtx, snap, pill)
        val size = FlowerSlot.sizePx(appCtx, snap)
        val visualW = FlowerSlot.visualWidthPx(appCtx, snap, pill)
        val token = ++previewToken

        // 花必须套在一层容器里居中摆（真机 dock() 就是这么做的）。
        // 以前直接把 FlowerView 当窗内容 addView，它的尺寸就等于整扇窗 ——
        // 窗高是热区 48dp=132px，于是胶囊被拉成 132px 高，
        // 而真机那朵是直径 32dp=88px。同一个 3.2× 比例，一个 281×132、一个 281×88，
        // 看上去就是「一个预览一个真实，两个盘完全不一样」。
        val box = previewBox
        val fv = previewFlowerView
        if (box != null && fv != null && previewWm === mgr && box.isAttachedToWindow) {
            fv.layoutParams = FrameLayout.LayoutParams(visualW, size, Gravity.CENTER)
            fv.setBadge(badge)
            fv.setMediaActive(pill)
            fv.setPill(pill)
            val p = box.layoutParams as? WindowManager.LayoutParams
            if (p != null) {
                p.width = g.w
                p.height = g.h
                p.x = g.xOffset(appCtx.resources.displayMetrics.widthPixels)
                p.y = g.top
                runCatching { mgr.updateViewLayout(box, p) }
            }
            FlowerCarrier.update(previewCarrierKey, true)
            // 拖动滑杆时每 140ms 进来一次：几何原地改，绝不重开窗。
            // 重开窗等于换一块 Surface，旧的那块要等合成器收，连起来就是残影。
            mainHandler.postDelayed({ if (token == previewToken) removePreview() }, keepMs)
            return
        }
        removePreview()

        val nf = FlowerView(appCtx).apply {
            setBadge(badge)
            setMediaActive(pill)
            setPill(pill)
            setAppIcons(FlowerIcons.drawables(appCtx, FlowerIcons.ringBitmaps(appCtx)))
            startSpin()
        }
        val nbox = FrameLayout(appCtx).apply {
            addView(nf, FrameLayout.LayoutParams(visualW, size, Gravity.CENTER))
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
        runCatching { mgr.addView(nbox, p) }.onFailure {
            Log.d(TAG, "preview plate failed: ${it.message}")
        }.onSuccess {
            previewView = nbox
            previewBox = nbox
            previewFlowerView = nf
            previewWm = mgr
            FlowerCarrier.register(
                previewCarrierKey, FlowerCarrier.KIND_PREVIEW, "设置页预览", appCtx,
                visible = true,
                frame = { currentPreviewFrame() },
                dismiss = { removePreview() }
            )
            nbox.post { FlowerCarrier.update(previewCarrierKey, true) }
            // 只认最后一次的计时：以前每拖一下都挂一个 2.5 秒的 remove，先到的那次会把
            // 后面新开的预览一起撤掉，看着就是「花闪一下没了」
            mainHandler.postDelayed({ if (token == previewToken) removePreview() }, keepMs)
        }
    }

    /** 设置页预览花的真实屏幕矩形；未挂载/未量到尺寸时返回 null。 */
    private fun currentPreviewFrame(): CarrierFrame? {
        val v = previewView ?: return null
        if (!v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return null
        val loc = IntArray(2)
        runCatching { v.getLocationOnScreen(loc) }
        return CarrierFrame(loc[0], loc[1], v.width, v.height)
    }

    fun removePreview() {
        previewToken++
        FlowerCarrier.unregister(previewCarrierKey, "设置页预览收窗")
        previewView?.let { v -> runCatching { previewWm?.removeView(v) } }
        previewView = null
        previewBox = null
        previewFlowerView = null
        previewWm = null
    }

    /** 收纳里的应用图标，按最近顺序取，最多 6 个（唯一来源见 FlowerIcons） */
    private fun appIcons(context: Context): List<android.graphics.drawable.Drawable> =
        FlowerIcons.drawables(context, FlowerIcons.ringBitmaps(context))

    fun setBadge(count: Int) {
        badge = count.coerceIn(0, 99)
        if (FlowerCarrier.isRegistered(FlowerCarrier.KIND_ISLAND)) return
        flower?.setBadge(badge)
        // 角标数变了不影响形态（胶囊只看有没有音乐），但窗口宽度可能刚从圆形变过来，顺手对齐一次
        if (container != null) reflowForReserve()
        val ctx = flower?.context
        if (ctx != null) flower?.setAppIcons(appIcons(ctx))
        // 没消息、也没把播放器收在这里 → 花没有存在意义，直接撤掉
        // （位置页调整期间例外：那时候这朵花是给人对着拖的标尺）
        if (badge == 0 && !mediaDocked && !adjustMode) remove()
    }

    /** 宿主回传了图标环：本地花窗按新的一份重画（App 自己队列非空时仍用自己那份） */
    fun refreshIcons(context: Context) {
        val ctx = context.applicationContext ?: context
        flower?.setAppIcons(appIcons(ctx))
    }

    /**
     * 位置页进入「胶囊盒」：把**真实的这朵花**摆到屏上，让用户边拖边看。
     * 以前页面里另开一朵预览、把真花收起来 —— 预览和真花是两扇窗，
     * 落点稍有差别就变成「预览在这、真机在那」，不如直接拖真的。
     */
    fun beginAdjust(context: Context) {
        val ctx = context.applicationContext ?: context
        adjustMode = true
        // 宿主在画的时候 App 不能开第二朵：那朵会跟着配置广播自己挪，这里只留状态
        if (IslandPrefs.hostInjected(ctx)) return
        if (container == null) adjustTemp = true
        dock(ctx, IslandPrefs.load(ctx).dockDp, maxOf(badge, IslandInbox.size), useSystemWindow = false)
        applyAdjustTouchable(false)
    }

    /** 位置页退出：临时那朵收掉；本来就有消息 / 在播的那朵原样留着 */
    fun endAdjust(context: Context) {
        val wasTemp = adjustTemp
        adjustMode = false
        adjustTemp = false
        applyAdjustTouchable(true)
        if (wasTemp && IslandInbox.size == 0 && !mediaDocked) {
            remove()
        } else if (container != null) {
            reflowForReserve()
        }
    }

    /** 位置页每拖一格：真花就地重排（没窗就补一扇），拖动时看到的就是真实落点 */
    fun refreshAdjust() {
        if (!adjustMode) return
        val ctx = lastCtx ?: return
        if (container == null) {
            dock(ctx, IslandPrefs.load(ctx).dockDp, badge, useSystemWindow = false)
            applyAdjustTouchable(false)
        } else {
            reflowForReserve()
        }
    }

    /**
     * 自愈：花窗还挂着 `FLAG_NOT_TOUCHABLE`（调整页异常退出 / 进程被打断留下的）
     * 就把它清掉。表现是「花看得见、点不动」，比没花更难受。
     * 由看门狗每 2.5s 兜一次；调整页正在用的时候（adjustMode）不动它。
     */
    /** 状态栏高度（px）：2038 悬浮窗画在这一带里就会被状态栏窗口盖住 */
    private fun statusBarHeightPx(ctx: Context): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        if (id > 0) {
            val v = runCatching { ctx.resources.getDimensionPixelSize(id) }.getOrDefault(0)
            if (v > 0) return v
        }
        return (28 * ctx.resources.displayMetrics.density).toInt()
    }

    /**
     * 花体检：窗在、但屏上看不见的三种成因一次说清 —— 被状态栏压住 / alpha 掉了 / 窗没挂住。
     * 只在不健康时写链路，正常不刷屏。返回是否健康。
     */
    fun ensureFlowerVisible(): Boolean {
        val c = container ?: return true
        val p = params ?: return true
        val ctx = lastCtx ?: return true
        val dm = ctx.resources.displayMetrics
        var bad = false
        val notes = StringBuilder()
        if (!c.isAttachedToWindow) {
            bad = true
            notes.append("窗未挂住;")
        }
        if (p.alpha < 0.99f || c.alpha < 0.99f) {
            bad = true
            notes.append("alpha=窗${"%.2f".format(p.alpha)}/视图${"%.2f".format(c.alpha)};")
            // 自己修：花不该是半透明的
            p.alpha = 1f
            c.alpha = 1f
            runCatching { wm?.updateViewLayout(c, p) }
        }
        val centerY = p.y + p.height / 2
        val bar = statusBarHeightPx(ctx)
        if (centerY + p.height / 2 <= bar) {
            bad = true
            notes.append("整朵在状态栏带内(花心y=${centerY}px 状态栏=${bar}px);")
        }
        if (p.y + p.height <= 0 || p.y >= dm.heightPixels) {
            bad = true
            notes.append("窗在屏幕外(y=${p.y} h=${p.height} 屏高=${dm.heightPixels});")
        }
        if (flower?.revealStuck() == true) {
            bad = true
            notes.append("展开动画卡在半路（花被横向压扁）;")
            flower?.finishReveal()
        }
        if (c.visibility != android.view.View.VISIBLE) {
            bad = true
            notes.append("visibility=${c.visibility};")
        }
        if (bad) {
            IslandTapDiag.recordEvent(
                ctx, "FLOWER", "花", "DockBus",
                "花在屏上但看不见：$notes 位置=(${p.x},${p.y}) ${p.width}x${p.height} "
                    + "角标=$badge 音乐=$mediaDocked 接管状态栏=${IslandPrefs.hostInjected(ctx)}"
            )
        }
        return !bad
    }

    fun ensureFlowerTouchable(): Boolean {
        if (adjustMode) return false
        val c = container ?: return false
        val p = params ?: return false
        if (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0) return false
        applyAdjustTouchable(true)
        IslandTapDiag.recordEvent(
            lastCtx, "FLOWER", "花", "DockBus", "花窗不可点：清掉 NOT_TOUCHABLE"
        )
        return true
    }

    /** 调整期间这扇窗不吃触摸：它压在调整页顶部，会挡住返回和滑杆起点 */
    private fun applyAdjustTouchable(touchable: Boolean) {
        val c = container ?: return
        val p = params ?: return
        p.flags = if (touchable) (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv())
        else (p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        runCatching { wm?.updateViewLayout(c, p) }
    }

    fun remove() {
        mediaDocked = false
        onMusicLiveChanged = null
        removeOwnWindow("remove() 清花")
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
        removeOwnWindow("设置切换，原地重开")
        mainHandler.postDelayed({
            mediaDocked = media
            dock(ctx, IslandPrefs.load(ctx).dockDp, b, false)
        }, 120L)
    }

    /** 只摘掉 DockBus 自己的小花窗口，不动灵动岛那扇窗口。why 会进链路，撤花窗一律留痕 */
    fun removeOwnWindow(why: String = "") {
        FlowerCarrier.unregister(flowerCarrierKey, why.ifBlank { "removeOwnWindow" })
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
        IslandTapDiag.recordEvent(
            lastCtx, "REMOVE", "花窗", "DockBus",
            "撤本地花窗 why=${why.ifBlank { "未注明" }} badge=$badge"
        )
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
