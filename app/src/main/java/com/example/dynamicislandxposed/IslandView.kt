package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * 灵动岛的窗口与动效实现。
 *
 * @param systemWindow true 表示运行在 SystemUI 进程里，用 2041 / 2017 / 2040
 *        这类系统窗口类型（配合 token 与 trusted overlay），能压住状态栏；
 *        false 表示运行在 App 进程里，只能用 2038 TYPE_APPLICATION_OVERLAY，
 *        会位于状态栏之下。
 *
 * 布局用 FrameLayout：展开 / 收起只改图标 LayoutParams 的 gravity 与尺寸，
 * 收起时图标固定居中、文字容器 GONE，不会因为剩余空间参与测量而被挤偏。
 */
class IslandView(
    private val context: Context,
    private val systemWindow: Boolean = true
) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    /** 日志里别再一律叫“IslandView(旧)”：宿主这扇窗不是兜底 */
    private val windowLabel: String
        get() = if (systemWindow) "宿主岛窗" else "本地旧窗"

    private var islandView: FrameLayout? = null
    private var appIconView: ImageView? = null
    private var titleView: TextView? = null
    private var contentView: TextView? = null
    private var textContainerView: LinearLayout? = null
    private var iconLayoutParams: FrameLayout.LayoutParams? = null
    private var textLayoutParams: FrameLayout.LayoutParams? = null
    /** 统一材质底板：宿主岛窗与 App 旧兜底都走 GlassStyle.capsulePlate() */
    private var islandPlate: Drawable? = null
    /** 关掉磨砂时 capsulePlate 返回 GradientDrawable，圆角要跟着窗口高度更新 */
    private var islandPlateGradient: GradientDrawable? = null
    private var wmParams: WindowManager.LayoutParams? = null

    private var flowerView: FlowerView? = null
    private var flowerPlate: View? = null
    private var flowerHitPad: View? = null
    private val flowerCarrierKey = Any()
    /** dev-1302 §19.457：岛窗花防烧屏位移基准/偏移 */
    private var burnBaseX = 0
    private var burnBaseY = 0
    private var burnDxPx = 0
    private var burnDyPx = 0
    private var burnOrientation = -1
    private var docked = false

    /** 窗口自己已经缩成顶部那朵花（单窗口方案），此时不再另开小花窗口 */
    private var flowerMode = false
    private var localConfigHook: (() -> Unit)? = null
    private var configCtx: Context? = null

    /** 花朵被点击（由服务决定展示哪一条） */
    var onFlowerTap: (() -> Unit)? = null

    /** 窗口被滑走/移除 */
    var onDismissed: (() -> Unit)? = null

    /** 点开大胶囊（具体消息）：跳转应用并删除这条，由调用方决定 */
    var onCapsuleTap: (() -> Unit)? = null

    private var badgeCount = 0

    /** 实际用上的窗口类型，0 表示还没建窗口 */
    var chosenWindowType: Int = 0
        private set

    /** 窗口当前是否活着（胶囊态或花朵态都算） */
    val hasWindow: Boolean get() = islandView != null

    /** 承载态可见：花态/收起态不算大胶囊在屏。 */
    fun visibleForCarrier(): Boolean =
        islandView?.visibility == View.VISIBLE && !flowerMode && !docked

    /** 当前窗口实际矩形（px，左上角屏幕坐标）；窗口没挂上/没参数时返回 null。 */
    fun carrierFrame(): CarrierFrame? {
        val p = wmParams ?: return null
        val v = islandView ?: return null
        if (v.parent == null) return null
        val sw = context.resources.displayMetrics.widthPixels
        val left = (sw - p.width) / 2 + p.x
        return CarrierFrame(left, p.y, p.width, p.height)
    }

    /** 把当前矩形/可见性推给另一进程；只在关键节点调用，不能每帧广播。 */
    fun publishCarrierState() {
        val f = carrierFrame()
        publishCarrierFrame(f, f != null && visibleForCarrier())
    }

    private fun publishCarrierHidden() = publishCarrierFrame(null, false)

    /** 上一次真正发出去的承载态：同态不重发。 */
    private var lastCarrierPub: Pair<Boolean, CarrierFrame>? = null

    private fun publishCarrierFrame(frame: CarrierFrame?, visible: Boolean) {
        val f = frame ?: CarrierFrame(0, 0, 0, 0)
        // 「宿主大胶囊[island] 收起」以前每次 hide()/cleanupView() 都重发一条，注入模式下
        // 这扇窗本来就不在屏，结果每帧刷一条 visible=false，把日志淹掉。承载态没变就不发。
        if (lastCarrierPub == visible to f) return
        lastCarrierPub = visible to f
        CarrierState.publish(
            context,
            process = if (systemWindow) "HOST" else "APP",
            role = "BIG_PANEL",
            kind = if (systemWindow) "HOST_WINDOW" else "APP_LEGACY",
            owner = if (systemWindow) "宿主大胶囊" else "本地旧窗",
            tag = "island",
            frame = f,
            visible = visible
        )
    }

    /** 给探测用：我们自己的胶囊根视图。探测要把它从「系统胶囊」里排除掉 */
    fun hostRootView(): android.view.View? = islandView

    private var lastTitle = ""
    private var lastText = ""
    private var lastPkg = ""
    private var lastPending: PendingIntent? = null
    private var lastConfig = IslandPrefs.Snapshot(
        IslandPrefs.DEFAULT_Y_DP, IslandPrefs.DEFAULT_X_DP, IslandPrefs.DEFAULT_WIDTH_PERCENT
    )

    private var hideRunnable: Runnable? = null
    /** 手指正按在胶囊/花上：这时候不允许回缩倒计时把人手里的胶囊收走 */
    private var heldDown = false
    private val previewHideRunnable = Runnable { hide(animateCollapse = false) }
    private var lingerRunnable: Runnable? = null
    private var pendingAfter: (() -> Unit)? = null
    private var pendingKeepFlower = true

    private var expandAnimator: ValueAnimator? = null
    private var collapseAnimator: ValueAnimator? = null
    private var swipeAnimator: ValueAnimator? = null
    private var fadeAnimator: ValueAnimator? = null
    private var stackAnimator: ValueAnimator? = null

    private var isExpanded = false
    private var isCollapsing = false
    private var isPreview = false

    private var isSwiping = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var dragStartX = 0

    private var lastKey: String? = null
    private var lastKeyAt = 0L

    companion object {
        private const val TAG = "DynamicIsland"

        /** 本进程里当前真正 addView 成功、还没 remove 的窗口数：用来抓「重复建窗 = 双花」 */
        @Volatile
        var liveWindows = 0
            private set

        @Volatile
        var createdTotal = 0
            private set

        /** dev-1301：最近一次岛窗摘窗失败原因（非空即表示屏上可能残留旧窗） */
        @Volatile
        var lastWindowCleanupFail: String = ""

        fun windowStat(): String = "窗口=$liveWindows/共建$createdTotal"

        /** 宿主有没有一扇活着的窗口：App 靠这个决定「要不要自己画花」 */
        fun liveWindowCount(): Int = liveWindows

        fun onWindowAdded() {
            liveWindows++
            createdTotal++
        }

        fun onWindowRemoved() {
            if (liveWindows > 0) liveWindows--
        }

        /** 供诊断页读在屏实例的真实几何（同进程）；无实例时返回无窗 */
        @Volatile
        private var instanceRef: java.lang.ref.WeakReference<IslandView>? = null

        fun liveGeometry(): String =
            instanceRef?.get()?.takeIf { it.wmParams != null }?.liveGeometry() ?: "无窗"

        private const val HOLD_MS = CapsuleSwipe.AUTO_COLLAPSE_MS
        private const val LINGER_MS = 900L

        private const val CIRCLE_DP = 44          // 收起后的圆形直径
        private const val CIRCLE_ICON_DP = 22     // 收起后图标尺寸，留出黑边不顶格
        private const val ICON_DP = 32            // 展开态图标
        private const val EXPANDED_HEIGHT_DP = 62
        private const val MIN_WIDTH_DP = 130
        private const val DOCK_DP = 26            // 比摄像头略大，能看见花瓣旋转
        private const val MAX_CAPSULE_DP = 320     // 胶囊最大宽度，横竖屏物理尺寸一致
        /** 上划拖到多少 dp 完全透明 */
        private const val VERTICAL_FADE_DP = CapsuleSwipe.VERTICAL_FADE_DP
        /** 上划消失门槛 = 淡出距离的这个比例（40% ≈ 44dp）。10dp 时代手指一动就判消失 */
        private const val UP_DISMISS_RATIO = CapsuleSwipe.UP_DISMISS_RATIO
        private const val MEDIA_GAP_DP = 68        // 播放胶囊在时，消息胶囊下移一个胶囊位
    }

    /**
     * 系统窗口类型：SystemUI 里优先 2041，失败退 2017、2040，最后 2038；
     * App 里只有 2038。这几个值是 FlymeStatusBarSizer 实测可用的顺序。
     */
    private val windowTypes: IntArray = if (systemWindow) {
        // 2038 放最前：它在 SystemUI 进程里也被证明能正常显示（音乐胶囊就是这个类型，
        // 能看到、不被裁）。2041/2017 这些系统栏专用类型在 Flyme 上会被拒，
        // 而且即使能加，状态栏窗口只有 ~34dp 高，62dp 的胶囊会被窗口表面裁掉下半截。
        intArrayOf(2038, 2017, 2041, 2040, 2015)
    } else {
        intArrayOf(2038)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /** 「播放器收在花里」：宿主进程有 15 分钟时效，App 进程看 DockBus */
    private fun mediaHome(): Boolean =
        if (systemWindow) IslandSystemUiHost.mediaDockAlive() else DockBus.mediaDocked

    /** 胶囊态显示统一玻璃底板；花朵态关掉，只留小圆底板 */
    private fun setIslandPlate(visible: Boolean) {
        islandView?.background = if (visible) islandPlate else null
    }

    /** 状态栏高度（px）：本地 2038 窗口压不过状态栏，只能让出这块区域 */
    private fun statusBarHeightPx(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (resId > 0) {
            runCatching { context.resources.getDimensionPixelSize(resId) }.getOrDefault(0)
        } else 0
        return if (px > 0) px else dp(32)
    }

    /**
     * 位置完全按用户设置走，不再强行夹到状态栏下沿。
     * 之前那层夹取是为了「不被时间挡住」，但直接把用户想贴到状态栏上沿的意图抹掉了；
     * 这台机器上 2038 + LAYOUT_NO_LIMITS 实际能画到状态栏区域，交给用户自己调。
     */
    private fun safeY(requestedDp: Int): Int = dp(requestedDp.coerceIn(-60, 400))
    /** 竖屏按设置微调；横屏一律贴状态栏顶边、水平居中 */
    private fun layoutY(yDp: Int): Int = safeY(IslandLayout.capsuleYDp(context, yDp))
    private fun layoutX(xDp: Int): Int = dp(IslandLayout.xDp(context, xDp))

    private fun log(message: String) {
        Log.d(TAG, message)
    }

    // ---------------------------------------------------------------- 对外接口

    fun show(
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        config: IslandPrefs.Snapshot,
        preview: Boolean,
        animated: Boolean,
        yOverridePx: Int = -1
    ): Boolean {
        LiveReserve.observe(reserveHook)
        ConfigWatch.observe(context, configHook)
        // 横屏游戏/横屏视频：连新消息也不弹窗。消息在进这里之前已经落进队列，
        // 退出场景后花上的角标还在，点花就能看到，不会丢。
        // 大胶囊那条路在 MediaIslandView.ensureWindow 里已经被拦住，这里补的是回落的老窗口。
        if (!preview && GameGuard.isSuppressed()) {
            Log.d(TAG, "suppressed (game/video), skip message window: $pkg")
            return false
        }
        // 同一通知可能被多条 hook 路径触发，短时去重
        if (!preview && islandView != null) {
            val key = "$pkg|$title|$text"
            val now = SystemClock.elapsedRealtime()
            if (key == lastKey && now - lastKeyAt < 1500L) return true
            lastKey = key
            lastKeyAt = now
        }

        // 位置页预览不能把正在显示的真实消息顶掉
        if (preview && isExpanded && !isPreview) return true

        // 听书/音乐类 App 的通知会按进度每秒刷新一次，走的都是 show()。
        // 以前这里无条件重排计时，一条通知就把回缩往后推一轮 —— 于是永远收不掉。
        // 只有「这次是新出现的面板」或「上一轮计时已经没了」才允许重排。
        val refreshingSamePanel = islandView != null && isExpanded && lastPkg == pkg

        hideRunnable?.let { handler.removeCallbacks(it) }
        fadeAnimator?.cancel()
        fadeAnimator = null

        lastTitle = title
        lastText = text
        lastPkg = pkg
        lastPending = pendingIntent
        lastConfig = config
        exitFlower()
        // 花不隐藏：胶囊出现时花照留（花只是胶囊的入口，压在胶囊下面也认）。
        // 以前这里一句 DockBus.remove()，胶囊一弹入口就没了，收起还得等看门狗补。
        if (!preview && !IslandPrefs.hostInjected(context)) {
            val n = currentBadge()
            if (n > 0 || DockBus.mediaDocked || DockBus.musicLive) {
                DockBus.dock(context, IslandPrefs.load(context).dockDp, n, useSystemWindow = false)
            }
        }

        if (islandView == null && !createIslandView()) return false
        ensureConfigReceiver()
        val view = islandView ?: return false
        view.visibility = View.VISIBLE
        val params = wmParams ?: return false

        val appIcon = if (pkg.isNotEmpty()) {
            runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
        } else null
        if (appIcon != null) {
            appIconView?.setImageDrawable(appIcon)
            appIconView?.visibility = View.VISIBLE
        } else {
            appIconView?.visibility = View.GONE
        }

        titleView?.text = if (title.isNotEmpty()) title else pkg
        contentView?.text = text
        contentView?.visibility = if (text.isNotEmpty()) View.VISIBLE else View.GONE

        DockBus.messageTap = onFlowerTap

        view.setOnClickListener { handleWindowTap() }

        val targetX = dp(config.xDp.coerceIn(-300, 300))
        params.x = targetX
        // 顶部没有第二套胶囊要给谁让位：之前那套「系统胶囊」其实是我们自己画的，整段让位逻辑已删除
        params.y = if (yOverridePx >= 0) yOverridePx else {
            (layoutY(config.yDp) + if (DockBus.mediaExpanded) dp(MEDIA_GAP_DP) else 0) +
                LiveReserve.px(context)
        }

        // 宽度用 dp 封顶：横屏时屏宽翻倍，按百分比算会把胶囊拉成一条长带
        val screenWidth = context.resources.displayMetrics.widthPixels
        val percentWidth = (screenWidth * (config.widthPercent.coerceIn(60, 100) / 100f)).toInt()
        val targetWidth = percentWidth
            .coerceAtMost(dp(MAX_CAPSULE_DP))
            .coerceAtLeast(dp(MIN_WIDTH_DP))
        val targetHeight = dp(EXPANDED_HEIGHT_DP)
        val slideIn = animated && !isExpanded && !preview
        if (slideIn) {
            // 新窗 addView 时是 44dp 默认圆、alpha=0；先整窗搬到左侧屏外，
            // 第一帧就不在落点闪一下。
            params.x = targetX - screenWidth
            params.alpha = 0f
        } else {
            params.alpha = 1f
        }

        runCatching { wm.updateViewLayout(view, params) }

        isPreview = preview
        // 预览只是给人看的：绝不吃触摸，否则它一压在花上面，花就「点不到了」
        val noTouch = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        params.flags = if (preview) params.flags or noTouch else params.flags and noTouch.inv()
        runCatching { wm.updateViewLayout(view, params) }

        if (animated && !isExpanded) {
            // 单条大胶囊不再从圆心“涨”出来：和 App 大面板同一套左入（320ms、同一条曲线），
            // 宿主只是窗口类型不同，入场语言不再分两套。位置页预览仍保留轻量的圆形展开。
            if (preview) startExpand(params, targetWidth, targetHeight)
            else startSlideIn(params, targetX, targetWidth, targetHeight)
        } else {
            expandAnimator?.cancel()
            lingerRunnable?.let { handler.removeCallbacks(it) }
            lingerRunnable = null
            pendingAfter = null
            view.alpha = 1f
            params.alpha = 1f
            isCollapsing = false
            applyFrame(params, targetWidth, targetHeight, dp(14), dp(8), dp(12), 1f)
            isExpanded = true
        }

        IslandTapDiag.recordEvent(
            context, "SHOW", "独立大胶囊", windowLabel,
            "pkg=$pkg title=${title.take(16)} preview=$preview y=${params.y} " +
                "entry=${if (preview) "expand" else "slide"}"
        )
        if (!preview) {
            if (!refreshingSamePanel || !CapsuleCountdown.isPending()) scheduleHide()
        } else {
            // 预览也不能赖着不走：10 秒自己收，免得一直压着花
            handler.removeCallbacks(previewHideRunnable)
            handler.postDelayed(previewHideRunnable, 10_000L)
        }
        RowWindowRegistry.register(
            this,
            if (systemWindow) "宿主大胶囊" else "本地旧窗",
            "island",
            role = "BIG_PANEL",
            kind = if (systemWindow) "HOST_WINDOW" else "APP_LEGACY"
        ) { hide(animateCollapse = false) }
        publishCarrierState()
        return true
    }

    /** App 改了位置/花朵配置：宿主更新快照，花正开着就就地挪过去 */
    fun updateDock(snapshot: IslandPrefs.Snapshot) {
        lastConfig = lastConfig.copy(
            yDp = snapshot.yDp,
            xDp = snapshot.xDp,
            widthPercent = snapshot.widthPercent,
            dockDp = snapshot.dockDp,
            dockXDp = snapshot.dockXDp,
            dockYDp = snapshot.dockYDp
        )
        if (flowerMode) {
            wmParams?.let { enterFlowerMode(it) }
            log("dock updated: ${snapshot.dockDp}dp @${snapshot.dockXDp},${snapshot.dockYDp}")
        }
    }

    /** 面板开着时把消息胶囊摆到指定屏幕 Y（面板底边之下），不按默认位置走 */
    fun placeAtY(yPx: Int) {
        // 花朵态有自己的固定落位（FlowerSlot）：面板让位不能把花拽到面板底边之下，
        // 否则面板一关花就停在半空，看起来就是「花的位置一直在变」。
        if (flowerMode || docked) {
            IslandTapDiag.record(context, "让位落位被花态挡回 y=$yPx 花不动")
            repositionForReserve()
            return
        }
        val params = wmParams ?: return
        val view = islandView ?: return
        params.y = yPx
        runCatching { wm.updateViewLayout(view, params) }
    }

    /** 诊断用：本窗当前真实几何（y/x 与形态），对照 FlowerSlot 算出来的理论落点 */
    fun liveGeometry(): String {
        val p = wmParams ?: return "无窗"
        val mode = when { flowerMode -> "花"; docked -> "dock"; else -> "胶囊" }
        val shape = when {
            flowerView == null -> "无花视图"
            flowerView?.isPill == true -> "胶囊${flowerView?.width}x${flowerView?.height}"
            else -> "圆${flowerView?.width}x${flowerView?.height}"
        }
        return "y=${p.y} x=${p.x} 窗=${p.width}x${p.height} $mode $shape"
    }

    /** 队列变了之后让花朵重算图标环（不清空，能拿到几个画几个） */
    fun flowerIconCount(): Int = flowerView?.iconCount ?: 0
    /** 花实际画出来的边长（诊断用） */
    fun flowerSizePx(): Int = flowerView?.width ?: 0

    /** 这扇旧窗口现在是不是位置页预览；宿主退出预览时只收它，不动真实消息 */
    fun isPreviewShowing(): Boolean = isPreview

    fun hidePreviewIfShowing() {
        if (isPreview) hide(animateCollapse = false)
    }

    fun refreshFlowerIcons() {
        flowerView?.setAppIcons(flowerAppIcons())
    }

    /** 角标来源：系统窗口（宿主进程）听 App 下发的值，本地窗口听本进程队列 */
    /** 上划起始 y 与「完全透明」的拖动距离 */
    /** 应用图标缓存：避免每次刷新都打一轮 PackageManager */
    private var dragStartY = 0
    private var verticalSwiping = false

    private fun currentBadge(): Int =
        if (systemWindow) IslandSystemUiHost.lastBadge else IslandInbox.size

    /** 这扇窗口现在画的是不是那朵花（花态 / 收进花），给看门狗判重 */
    fun showsFlower(): Boolean = flowerMode || docked

    /** 窗口还在不在（摘掉之后是 false） */
    fun hasWindow(): Boolean = islandView != null

    fun setBadge(count: Int) {
        badgeCount = count.coerceIn(0, 99)
        flowerView?.setBadge(badgeCount)
        // 角标一变就重算图标环：有消息时花必须是「应用图标转盘」
        refreshFlowerIcons()
    }

    fun hide(animateCollapse: Boolean = true) {
        val wasPreview = isPreview
        val wasCapsule = islandView != null && !flowerMode && !wasPreview
        if (islandView != null || flowerMode) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "独立大胶囊", windowLabel,
                "flower=$flowerMode badge=$badgeCount animate=$animateCollapse"
            )
        }
        // 宿主大胶囊真正收起（不是位置页预览）→ 回告 App 收小承载。
        // 花态已经是「收起来」，不再发，避免和窗口态/注入态的重复回告叠加。
        if (systemWindow && wasCapsule) {
            IslandSystemUiHost.notifyBigClosed(context, "宿主大胶囊收起")
        }
        heldDown = false
        CapsuleCountdown.hideMessage(this)
        handler.removeCallbacks(previewHideRunnable)
        isPreview = false
        // 角标必须听 App 的：宿主进程里的 IslandInbox 是它自己那份（消息在 App 里被点掉后它不会跟着减），
        // 拿它算角标就会出现「队列 1 条、花上写 7」。
        if (!wasPreview) {
            badgeCount = currentBadge().coerceIn(0, 99)
            flowerView?.setBadge(badgeCount)
        }
        // 已经是花朵态：不再收起一次（那条动画会把窗口重摆一遍，看着像花在跑）。
        // 花该消失时也直接撤窗，不给任何淡出/缩放，避免「隐藏动画」那一帧露出来
        if (flowerMode) {
            if (badgeCount <= 0 && !mediaHome()) {
                flowerMode = false
                cleanupView()
            }
            return
        }
        if (islandView == null) {
            isExpanded = false
            return
        }
        // 有消息、或者播放器收在花里 → 缩成花朵留在原地；什么都没有 → 整窗撤掉
        val keepFlower = badgeCount > 0 || mediaHome()
        if (animateCollapse) {
            collapseWindow(keepFlower = keepFlower)
        } else {
            // 上划已经淡出到看不见了，不能再亮回来缩一次（那就是大小胶囊上划不一致的来源）
            val params = wmParams
            if (params == null) {
                cleanupView()
                return
            }
            pendingKeepFlower = keepFlower
            finishCollapse(params)
        }
    }

    /**
     * 由 [DockBus] 调用：让这扇灵动岛窗口自己充当顶部那朵花（单窗口方案）。
     * 返回 true 表示花已经由这里承载，DockBus 不需要再开一个小花窗口。
     */
    /** 花朵左右滑删除（清空收纳） */
    var onFlowerSwipe: (() -> Unit)? = null

    fun showFlower(badge: Int, keepForMedia: Boolean, force: Boolean = false): Boolean {
        // 宿主真的在画时，App 这扇窗口绝不再画花：这里多一道硬闸，
        // 不依赖调用方是否记得先判断（双花就是漏判出来的）。
        // force = 调用方已经确认「宿主这条通路不成立」（注入就绪但一扇窗都没有），
        // 这时花必须由 App 画，硬闸要让路，否则两边都不画。
        if (!force && !systemWindow && IslandPrefs.hostInjected(context)) {
            // 必须把 badge 推给宿主：宿主现在用「注入状态栏」那条画花（花是状态栏的子 View，点得到）。
            // 以前这里只是不画，等宿主自己开花；宿主没有自己的消息队列时花就永远不出来。
            FlowerCarrier.unregister(flowerCarrierKey, "花让位给宿主注入层")
            flowerMode = false
            if (islandView != null) cleanupView()
            IslandBridge.hostFlower(context, badge)
            log("flower delegated to host injection badge=$badge")
            IslandTapDiag.record(context, "花让位给宿主注入层 badge=$badge")
            return true
        }
        // 设置要求「注入失败时回落到 App 花窗」：岛窗不抢这朵花，
        // 先把自己这朵收干净再返回 false，由 DockBus 开那扇上下各 12dp 透明边的独立窗。
        // 这样花心落点和注入侧完全一致，不会被 +30dp 触条整体压低 15dp。
        // 让位给 App 花窗：DockBus 那扇窗要是已经在画，这次就是纯重排，
        // 不能连窗一起撤了再开 —— 那就是「新消息一弹、胶囊盘闪一下」。
        if (!systemWindow && IslandPrefs.flowerFallbackApp(context)) {
            if (islandView != null) dismissQuietly()
            IslandTapDiag.recordEvent(
                context, "FLOWER", "花", windowLabel,
                "岛窗让位：胶囊盒回落到 App 花窗 badge=$badge 花窗在屏=${DockBus.hasOwnWindow()}"
            )
            return false
        }
        badgeCount = badge.coerceIn(0, 99)
        if (badgeCount <= 0 && !keepForMedia) {
            // 空花没有存在意义，直接撤掉窗口
            cleanupView()
            IslandTapDiag.record(context, "空花撤窗 badge=0 media=false")
            return true
        }
        if (islandView == null && !createIslandView()) return false
        ensureConfigReceiver()
        val params = wmParams ?: return false
        params.alpha = 1f
        runCatching { wm.updateViewLayout(islandView ?: return false, params) }
        return enterFlowerMode(params)
    }

    /** 当前是不是一朵花（不是消息胶囊）：新消息进大面板时不能把它连花一起撤掉 */
    fun isFlowerMode(): Boolean = flowerMode || docked

    /** 宿主接管显示时用：安静地撤掉本地这扇窗口和它承载的花，不触发任何回退 */
    fun dismissQuietly() {
        if (islandView != null) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "独立大胶囊", windowLabel,
                "原因=dismissQuietly 让位给大面板 flower=$flowerMode"
            )
        }
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
        collapseAnimator?.cancel()
        expandAnimator?.cancel()
        fadeAnimator?.cancel()
        stackAnimator?.cancel()
        isCollapsing = false
        // 只清「岛窗承载的那朵花」。DockBus 自己那扇花窗是另一朵花的家：
        // 这朵花根本没在岛窗里时，撤它等于把屏上活着的那朵撤掉，
        // 调用方（新消息进大胶囊 / 看门狗补花 / 宿主接管）下一帧再重开 —— 就是「胶囊盘闪一下」。
        if (flowerMode || FlowerCarrier.isVisible(FlowerCarrier.KIND_ISLAND)) {
            DockBus.removeOwnWindow("岛窗退场，岛窗承载的花随窗撤")
        }
        cleanupView()
        isExpanded = false
    }

    fun destroy() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        lingerRunnable?.let { handler.removeCallbacks(it) }
        expandAnimator?.cancel()
        collapseAnimator?.cancel()
        swipeAnimator?.cancel()
        fadeAnimator?.cancel()
        localConfigHook?.let { h -> runCatching { IslandBridge.removeLocalConfigHook(h) } }
        localConfigHook = null
        configCtx = null
        DockBus.onMusicLiveChanged = null
        cleanupView()
    }

    /**
     * 设置改了（位置页松手会广播 ACTION_CONFIG）就地跟上：
     * 以前 App 进程这扇窗口收不到（只有 SystemUI 宿主会 updateDock），
     * 花就一直停在旧位置，下一朵新开的却在设置的位置 —— 看着就是「花在乱跑」。
     */
    private fun ensureConfigReceiver() {
        if (systemWindow || localConfigHook != null) return
        // dev-853：改为进程内回调。CONFIG 广播现在只发 SystemUI 宿主（见 IslandBridge.updateConfig）
        val h: () -> Unit = hook@{
            lastConfig = IslandPrefs.load(context)
            if (flowerMode) {
                val p = wmParams ?: return@hook
                enterFlowerMode(p)
            }
            repositionForReserve()
        }
        runCatching { IslandBridge.addLocalConfigHook(h) }
        localConfigHook = h
        configCtx = context.applicationContext ?: context
    }

    // ---------------------------------------------------------------- 显示 / 展开

    private fun scheduleHide() {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
        if (heldDown) return
        // 面板此刻装的是播放器就按「音乐回缩」，否则按「消息停留」：
        // 以前一律用消息停留，音乐胶囊收起时长跟设置里那根滑杆对不上
        val musicPanel = DockBus.musicLive || DockBus.mediaDocked
        val dwell = if (musicPanel) lastConfig.mediaCollapseMs else lastConfig.messageDwellMs
        // 和音乐岛共用同一个截止时间：任一边重新显示都重置整组
        CapsuleCountdown.showMessage(this, { hide() }, dwell)
        // 消息胶囊在 SystemUI、音乐岛在 App：把重置广播过去，两边用同一个 deadline
        if (systemWindow) {
            IslandBridge.capsuleTimer(
                context,
                IslandBridge.CAPSULE_EVENT_SHOW,
                lastConfig.messageDwellMs,
                false,
                CapsuleCountdown.deadlineFor(lastConfig.messageDwellMs)
            )
        }
    }

    private fun capsuleTouchDown() {
        CapsuleCountdown.touchDown()
        if (systemWindow) {
            IslandBridge.capsuleTimer(context, IslandBridge.CAPSULE_EVENT_DOWN, lastConfig.mediaCollapseMs, false)
        }
    }

    private fun capsuleTouchUp() {
        val d = lastConfig.mediaCollapseMs
        CapsuleCountdown.touchUp(d)
        if (systemWindow) {
            IslandBridge.capsuleTimer(
                context, IslandBridge.CAPSULE_EVENT_UP, d, false,
                CapsuleCountdown.deadlineFor(d)
            )
        }
    }

    /**
     * 宿主单条大胶囊的左入：窗口从屏外左侧滑到落点，alpha 走同一条入场曲线。
     * 和 App `MediaIslandView` 的整窗入场共用 [CapsuleAnimator.bulletIn] 与 [CapsuleSwipe.ENTER_MS]，
     * 不再一个从圆心涨、一个从左边滑。
     */
    private fun startSlideIn(
        params: WindowManager.LayoutParams,
        targetX: Int,
        targetWidth: Int,
        targetHeight: Int
    ) {
        expandAnimator?.cancel()
        collapseAnimator?.cancel()
        lingerRunnable?.let { handler.removeCallbacks(it) }
        lingerRunnable = null
        pendingAfter = null
        isCollapsing = false

        val view = islandView ?: return
        val fromX = targetX - context.resources.displayMetrics.widthPixels
        // 先搬到屏外，再把最终尺寸/内边距落好；applyFrame 内部的 updateViewLayout 也不会在落点闪
        params.x = fromX
        params.alpha = 0f
        applyFrame(params, targetWidth, targetHeight, dp(14), dp(8), dp(12), 1f)
        view.alpha = 1f

        expandAnimator = CapsuleAnimator.bulletIn(
            view = view,
            p = params,
            fromX = fromX,
            toX = targetX,
            windowAlpha = true,
            onFrame = { runCatching { wm.updateViewLayout(view, params) } },
            onEnd = { isExpanded = true }
        )
        expandAnimator?.start()
    }

    private fun startExpand(
        params: WindowManager.LayoutParams,
        targetWidth: Int,
        targetHeight: Int
    ) {
        expandAnimator?.cancel()
        collapseAnimator?.cancel()
        lingerRunnable?.let { handler.removeCallbacks(it) }
        lingerRunnable = null
        pendingAfter = null
        isCollapsing = false

        val startSize = if (params.width in 1 until dp(EXPANDED_HEIGHT_DP)) params.width else dp(CIRCLE_DP)
        val startIcon = (startSize * 0.5f).toInt().coerceAtLeast(dp(12))
        val endIcon = dp(ICON_DP)
        val endPadH = dp(14)
        val endPadV = dp(8)
        val endGap = dp(12)

        applyFrame(params, startSize, startSize, 0, 0, 0, 0f, startIcon)
        islandView?.alpha = 1f

        expandAnimator = CapsuleAnimator.expandFrame(
            onUpdate = { f ->
                // 文字要等胶囊铺开到一定程度再出现，避免开始就被挤成一条
                val textAlpha = ((f - 0.25f) / 0.75f).coerceIn(0f, 1f)
                applyFrame(
                    params = params,
                    width = (startSize + (targetWidth - startSize) * f).toInt(),
                    height = (startSize + (targetHeight - startSize) * f).toInt(),
                    padH = (endPadH * f).toInt(),
                    padV = (endPadV * f).toInt(),
                    iconGap = (endGap * f).toInt(),
                    textAlpha = textAlpha,
                    iconSize = (startIcon + (endIcon - startIcon) * f).toInt()
                )
            },
            onEnd = { isExpanded = true }
        )
        expandAnimator?.start()
    }

    // ---------------------------------------------------------------- 回收成圆圈

    /** 实况/转屏/设置变化：胶囊整体挪；花只跟转屏和设置（不吃实况让位） */
    private val reserveHook: () -> Unit = { repositionForReserve() }
    private val configHook: () -> Unit = { repositionForReserve() }

    /** 面板收起 / 配置变化后把在屏窗口拉回自己的落位（花走 FlowerSlot，胶囊走基准 y） */
    fun repositionForReserve() {
        val p = wmParams ?: return
        val view = islandView ?: return
        if (docked || isCollapsing) return
        val reserve = LiveReserve.px(context)
        var targetX = p.x
        val target = if (flowerMode) {
            val snap = if (systemWindow) lastConfig else IslandPrefs.load(context)
            // 花的落位和 DockBus/注入/预览走同一个 FlowerSlot：不吃实况让位
            val g = FlowerSlot.box(context, snap, DockBus.musicLive)
            targetX = g.xOffset(context.resources.displayMetrics.widthPixels)
            // 窗口比热区多一条透明触条（上下各一半），花在窗内居中 ——
            // 这里必须把那条也减回去，否则「重排一次」就把花整体推下 touchExtra/2
            // （30dp 触条 = 15dp = 41px）。展开面板 / 实况刷新都会走到这里，
            // 表现就是「面板一开，花突然掉下去一格」。
            val touchExtra = if (systemWindow) 0 else dp(FlowerSlot.FALLBACK_TOUCH_ISLAND_DP)
            g.top - touchExtra / 2
        } else {
            (layoutY(lastConfig.yDp) + if (DockBus.mediaExpanded) dp(MEDIA_GAP_DP) else 0) + reserve
        }
        if (p.y == target && p.x == targetX) return
        p.x = targetX
        stackAnimator?.cancel()
        stackAnimator = CapsuleAnimator.shiftY(
            view = view,
            p = p,
            fromY = p.y,
            toY = target,
            onFrame = { runCatching { wm.updateViewLayout(view, p) } },
            // 往上 = 卡走了回原位，要快；往下 = 来卡了让位，保持原节奏
            durationMs = if (target < p.y) CapsuleSwipe.Y_BACK_MS else CapsuleSwipe.Y_SHIFT_MS
        )
        stackAnimator?.start()
    }

    /** 音乐岛展开/收起时，消息胶囊整体下移/上移，而不是瞬间跳一格 */
    fun repositionForMedia() {
        val p = wmParams ?: return
        val view = islandView ?: return
        if (flowerMode || docked || isCollapsing) return
        val targetY = (layoutY(lastConfig.yDp) +
            if (DockBus.mediaExpanded) dp(MEDIA_GAP_DP) else 0) + LiveReserve.px(context)
        if (p.y == targetY) return
        stackAnimator?.cancel()
        stackAnimator = CapsuleAnimator.shiftY(
            view = view,
            p = p,
            fromY = p.y,
            toY = targetY,
            onFrame = { runCatching { wm.updateViewLayout(view, p) } },
            durationMs = if (targetY < p.y) CapsuleSwipe.Y_BACK_MS else CapsuleSwipe.Y_SHIFT_MS
        )
        stackAnimator?.start()
    }

    private fun collapseWindow(keepFlower: Boolean) {
        collapseTo(params = wmParams, keepFlower = keepFlower)
    }

    private fun collapseTo(params: WindowManager.LayoutParams?, keepFlower: Boolean, after: (() -> Unit)? = null) {
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null

        if (islandView == null || params == null) {
            isExpanded = false
            after?.invoke()
            return
        }
        if (isCollapsing) return
        isCollapsing = true
        pendingAfter = after
        pendingKeepFlower = keepFlower

        expandAnimator?.cancel()
        collapseAnimator?.cancel()

        val view = islandView ?: run {
            isCollapsing = false
            after?.invoke()
            return
        }
        // 回缩不再缩成圆：原地纯淡出，花已经在挖孔处，胶囊只负责消失。
        view.alpha = 1f
        collapseAnimator = CapsuleAnimator.fadeOut(
            view = view,
            onEnd = { finishCollapse(params) }
        )
        collapseAnimator?.start()
    }

    /**
     * 收起动画结束后的落点。
     *
     * 单窗口方案：这扇窗口自己缩成顶部那朵花（尺寸、位置、角标全在同一个窗口里），
     * 不再撤窗再让 DockBus 另开一个窗口——两扇窗口来回切换就是之前「花闪一下、
     * 花被主界面挡住、点花没反应」的来源。
     * 只有窗口已经没了（比如注入状态栏模式）才退回 DockBus 的小花窗口。
     */
    private fun finishCollapse(params: WindowManager.LayoutParams) {
        if (pendingKeepFlower && enterFlowerMode(params)) {
            isCollapsing = false
            isExpanded = false
            pendingAfter?.invoke()
            pendingAfter = null
            return
        }
        if (badgeCount > 0 && !isPreview) {
            DockBus.messageTap = onFlowerTap
            DockBus.dock(
                context = context,
                sizeDp = lastConfig.dockDp.coerceIn(14, 72),
                badgeCount = badgeCount,
                useSystemWindow = systemWindow
            )
            docked = true
        }
        isExpanded = false
        isCollapsing = false
        cleanupView()
        pendingAfter?.invoke()
        pendingAfter = null
    }

    /**
     * 把现有窗口就地缩成花朵：改窗口宽高 + 位置，图标/文字藏起来，露出旋转花瓣。
     * 成功返回 true；失败返回 false 交给调用方退回落。
     */
    private fun enterFlowerMode(params: WindowManager.LayoutParams): Boolean {
        // 宿主正在画（它自己有一朵花），App 进程这扇窗口就别再成花，否则屏幕上两朵
        if (!systemWindow && IslandPrefs.hostInjected(context) && IslandPrefs.systemUiHost(context)) {
            IslandBridge.hostFlower(context, badgeCount)
            flowerMode = false
            cleanupView()
            log("skip local flower: host owns it")
            return true
        }
        // SystemUI 里：花交给注入状态栏的那一份画。
        // 窗口（2038）在状态栏窗口下面，花一旦落在状态栏那条带里，触摸先被状态栏吃掉 ——
        // 表现就是「花看得见、点不动」。注入层的花是状态栏自己的子 View，点击一定到得了。
        if (systemWindow && StatusBarIsland.isReady) {
            // 一律交给注入层：它是状态栏的子 View，点得到；这扇 2038 窗口整窗隐藏。
            // badge=0 时也交（此时注入层画的是唱片花），避免「窗口一朵 + 注入一朵」两个盘。
            flowerMode = false
            StatusBarIsland.setBadge(badgeCount)
            StatusBarIsland.setMediaDocked(badgeCount <= 0 && mediaHome())
            islandView?.visibility = View.GONE
            // 大胶囊已经交给注入层的花，别再让登记表把它算成活跃大面板
            RowWindowRegistry.unregister(this)
            log("flower delegated to statusbar injection badge=$badgeCount media=${mediaHome()}")
            return true
        }
        RowWindowRegistry.unregister(this)
        publishCarrierHidden()
        val view = islandView ?: return false
        val flower = flowerView ?: return false
        // 上划淡出后窗口 alpha 是 0：变花之前必须恢复，否则花是「透明」的，看着像什么都没出现
        view.alpha = 1f
        params.alpha = 1f
        // SystemUI 进程里读不到 App 的 SharedPreferences：位置必须用 App 广播下发的快照
        // 状态机：没有未读、也没把播放器收在这里 → 花没有存在意义，直接撤窗
        if (badgeCount <= 0 && !mediaHome()) {
            flowerMode = false
            cleanupView()
            log("no flower: badge=0 and no media docked")
            return true
        }
        // 宿主进程读不到 App 的 prefs，手里那份 lastConfig 在收到 CONFIG 之前是默认值。
        // 拿默认值画出来就是「花的位置和设置不一样、还会突然跳到别处」——所以没有位置就先别画
        if (systemWindow && !IslandSystemUiHost.configReceived) {
            flowerMode = false
            cleanupView()
            IslandBridge.requestConfig(context)
            log("flower deferred: no config yet")
            return true
        }
        val snap = if (systemWindow) lastConfig else IslandPrefs.load(context)
        // 贴挖孔：按 DisplayCutout 的矩形居中、按孔宽缩放，底板给纯黑，
        // 视觉上和摄像头的黑色玻璃连成一片，就像状态栏自带的一颗小圆
        val hole = if (snap.flowerInCutout && !IslandLayout.isLandscape(context)) {
            CutoutHole.of(context)
        } else null
        // 直径永远等于滑杆数值：挖孔只负责「定心」，不再参与尺寸计算。
        val visual = FlowerSlot.sizePx(context, snap)
        // 播放中且没有未读消息：花是「左封面 · 中唱盘 · 右音频条」的胶囊，宽度 3.2×高
        val pill = DockBus.musicLive
        val visualW = FlowerSlot.visualWidthPx(context, snap, pill)
        // 窗口几何交给 FlowerSlot：注入侧是「热区即窗口」；App 侧兜底时这扇窗在状态栏下面，
        // 高度再加 30dp 触条、花在窗口里居中 —— 花心会比注入侧低 15dp，但下半朵因此露到
        // 状态栏带子下面，点得到。没有这 30dp，整朵花都落在状态栏的触摸区里，点不动。
        val touchExtra = if (systemWindow) 0 else dp(FlowerSlot.FALLBACK_TOUCH_ISLAND_DP)
        val g = FlowerSlot.box(context, snap, pill, extraBelowPx = touchExtra)
        params.width = g.w
        params.height = g.h
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.x = g.xOffset(context.resources.displayMetrics.widthPixels)
        // 触条上下各分一半：窗口照样比热区高 touchExtra，但花心不再被整条推到下面去。
        // 以前是「只加下边 + 窗口居中」，花心固定低 touchExtra/2（30dp 触条就低 15dp），
        // 于是位置页预览、本地花窗、注入花三处对得上，只有岛窗这一朵偏低。
        val baseY = g.top - touchExtra / 2
        val orientation = context.resources.configuration.orientation
        val rotated = burnOrientation != -1 && burnOrientation != orientation
        if (rotated) {
            burnOrientation = orientation
            burnDxPx = 0
            burnDyPx = 0
        } else if (burnOrientation == -1) {
            burnOrientation = orientation
        }
        burnBaseX = g.xOffset(context.resources.displayMetrics.widthPixels)
        burnBaseY = baseY
        params.x = burnBaseX + burnDxPx
        params.y = baseY + burnDyPx
        // 圆角只作用于底板那一层，窗口本身透明
        setIslandPlate(visible = false)
        view.setPadding(0, 0, 0, 0)
        appIconView?.visibility = View.GONE
        textContainerView?.visibility = View.GONE
        styleFlowerPlate(inCutout = hole != null)
        val plateW = if (hole != null) visualW + dp(2) else visualW
        // 花居中：注入侧窗口＝热区，正好是同一落点；App 兜底时窗口高 30dp，花心随之下移 15dp
        flowerPlate?.layoutParams = FrameLayout.LayoutParams(plateW, visual, Gravity.CENTER)
        flowerPlate?.visibility = View.VISIBLE
        flower.layoutParams = FrameLayout.LayoutParams(visualW, visual, Gravity.CENTER)
        // 透明热区铺满整窗：点击区域按可见子 View 并集计算，不铺这层只有小圆可点
        flowerHitPad?.visibility = View.VISIBLE
        flower.setBadge(badgeCount)
        // 播放器真的在放才画唱片盘：暂停、停止时这里给 false，花心就不会再挂一张唱片
        // 唱片层看「音乐是否在播」，不是「是否已经收进花」
        flower.setMediaActive(DockBus.musicLive)
        flower.setPill(DockBus.musicLive)
        // 应用图标环绕要画回来：有哪几个应用的消息一眼能看出来；
        // 宿主进程里包名对不上时拿不到图标，就退回花瓣
        flower.setAppIcons(flowerAppIcons())
        flower.visibility = View.VISIBLE
        flower.alpha = FlowerBurnIn.currentAlpha(context)
        flowerPlate?.alpha = FlowerBurnIn.currentAlpha(context)
        val ok = runCatching { wm.updateViewLayout(view, params) }.isSuccess
        if (!ok) {
            flower.visibility = View.GONE
            return false
        }
        flower.startSpin()
        flowerMode = true
        docked = false
        isExpanded = false
        if (!systemWindow) {
            IslandTapDiag.record(context, "花窗落位(岛窗) y=${params.y} x=${params.x} 实况=忽略")
        }
        // 花已经在这扇窗口里：把 DockBus 自己的小花窗口收掉，避免双花。
        // 是否“岛窗在开花”只看 FlowerCarrier 登记，不再另维护 islandOwnsFlower。
        DockBus.removeOwnWindow("岛窗接管这朵花，避免双花")
        FlowerCarrier.register(
            flowerCarrierKey, FlowerCarrier.KIND_ISLAND, windowLabel, context,
            visible = true,
            frame = { currentFlowerFrame() },
            dismiss = { dismissQuietly() }
        )
        FlowerBurnIn.register(
            flowerCarrierKey, context,
            move = { dx, dy -> applyBurnMove(dx, dy) },
            alpha = { a ->
                flowerView?.alpha = a
                flowerPlate?.alpha = a
            },
            pause = {
                when {
                    !flowerMode || islandView == null -> "非花态"
                    isExpanded || isPreview -> "展开"
                    docked -> "停靠"
                    else -> null
                }
            }
        )
        if (rotated) FlowerBurnIn.resetPoint()
        FlowerBurnIn.refreshAlpha(flowerCarrierKey)
        view.post { FlowerCarrier.update(flowerCarrierKey, true) }
        log("flower mode on island window size=${snap.dockDp}dp badge=$badgeCount")
        return true
    }

    /** dev-1302：防烧屏只挪窗口 x/y（基准位+微位移），不动花本身尺寸/样式 */
    private fun applyBurnMove(dxDp: Float, dyDp: Float) {
        val view = islandView ?: return
        val params = wmParams ?: return
        if (!flowerMode) return
        val d = context.resources.displayMetrics.density
        val dx = (dxDp * d).toInt()
        val dy = (dyDp * d).toInt()
        if (dx == burnDxPx && dy == burnDyPx) return
        burnDxPx = dx
        burnDyPx = dy
        params.x = burnBaseX + dx
        params.y = burnBaseY + dy
        runCatching { wm.updateViewLayout(view, params) }
    }

    /** 花朵态底板：完全透明，应用图标直接浮在壁纸/状态栏上 */
    private fun styleFlowerPlate(inCutout: Boolean) {
        flowerPlate?.background = null
    }

    /** 花心外圈的应用图标：按收纳里的应用分组取，最多 6 个 */
    private fun flowerAppIcons(): List<android.graphics.drawable.Drawable> =
        // 唯一来源：宿主用 App 随广播带下来的图标本体（没有才按包名兜底），App 用本进程那份。
        // 以前两边各查一遍 PackageManager，宿主拿不到就少位、整圈角度重排，看着就是两朵不同的花。
        if (systemWindow) IslandSystemUiHost.iconDrawables(context)
        else FlowerIcons.drawables(context, FlowerIcons.ringBitmaps(context))

    /** 从花朵态回到胶囊态：花藏起来，图标露出来 */
    private fun exitFlower() {
        styleFlowerPlate(inCutout = false)
        flowerPlate?.visibility = View.GONE
        flowerHitPad?.visibility = View.GONE
        setIslandPlate(visible = true)
        if (!flowerMode) {
            return
        }
        flowerMode = false
        FlowerBurnIn.unregister(flowerCarrierKey)
        FlowerBurnIn.setTouchActive(flowerCarrierKey, false)
        FlowerCarrier.unregister(flowerCarrierKey, "岛窗退出花态")
        flowerView?.stopSpin()
        flowerView?.visibility = View.GONE
        appIconView?.visibility = View.VISIBLE
    }

    /** 岛窗里那朵花的真实屏幕矩形；未挂载/还没量到尺寸时返回 null。 */
    private fun currentFlowerFrame(): CarrierFrame? {
        val v = islandView ?: return null
        if (!v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return null
        val loc = IntArray(2)
        runCatching { v.getLocationOnScreen(loc) }
        return CarrierFrame(loc[0], loc[1], v.width, v.height)
    }

    /** 窗口点击统一入口：花朵态与胶囊态分开走 */
    private fun handleWindowTap() {
        IslandTapDiag.record(context, "窗口点击 flower=$flowerMode docked=$docked badge=$badgeCount")
        IslandTapDiag.recordEvent(
            context, "CLICK", "独立大胶囊", windowLabel,
            "flower=$flowerMode docked=$docked badge=$badgeCount"
        )
        if (flowerMode || docked) {
            handleFlowerTap()
            return
        }
        val capsuleTap = onCapsuleTap
        if (capsuleTap != null) {
            capsuleTap()
        } else {
            IslandLaunch.open(context, lastPending, lastPkg, false)
            hide()
        }
    }

    /** 花朵点击：有消息弹面板，没人收留播放器就把它展开回来 */
    private fun handleFlowerTap() {
        IslandSystemUiHost.noteFlowerTap(badgeCount)
        val msgTap = onFlowerTap
        val mediaTap = DockBus.mediaTap
        // 以前要求 badge>0 才走面板：只有音乐收在花里（队列 0 条）时点花什么都不发生。
        // 现在统一交给 onFlowerTap（宿主转发 openInbox / App 弹面板，面板自己判断拉音乐）。
        when {
            msgTap != null -> msgTap()
            mediaTap != null -> mediaTap()
            else -> hide()
        }
    }

    /** 直接淡出撤窗（没有内容可留时用） */
    private fun fadeOutCircle() {
        val view = islandView ?: return
        val params = wmParams ?: return
        lingerRunnable?.let { handler.removeCallbacks(it) }
        lingerRunnable = null
        collapseAnimator?.cancel()

        fadeAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED) {
            view.alpha = 0f
            runCatching { wm.updateViewLayout(view, params) }
            cleanupView()
            isCollapsing = false
            pendingAfter?.invoke()
            pendingAfter = null
            return
        }
        fadeAnimator = ValueAnimator.ofFloat(view.alpha, 0f).apply {
            duration = 0L
            addUpdateListener { a ->
                view.alpha = a.animatedValue as Float
                runCatching { wm.updateViewLayout(view, params) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    cleanupView()
                    isCollapsing = false
                    pendingAfter?.invoke()
                    pendingAfter = null
                }
            })
        }
        fadeAnimator?.start()
    }

    /**
     * 统一改窗口尺寸、内边距与图标位置。
     *
     * 关键：收起状态把图标 LayoutParams.gravity 改成 CENTER 且 margin 归零，
     * 文字容器直接 GONE。这样图标是相对「整个圆」居中，不受剩余空间影响，
     * 不会再出现图标被挤到圈外或者偏大顶格的情况。
     */
    private fun applyFrame(
        params: WindowManager.LayoutParams,
        width: Int,
        height: Int,
        padH: Int,
        padV: Int,
        iconGap: Int,
        textAlpha: Float,
        iconSize: Int = dp(ICON_DP)
    ) {
        val view = islandView
        params.width = width
        params.height = height
        islandPlateGradient?.cornerRadius = height / 2f

        if (view != null) {
            view.setPadding(padH, padV, padH, padV)

            val collapsed = textAlpha <= 0.01f

            iconLayoutParams?.let { lp ->
                lp.width = iconSize
                lp.height = iconSize
                if (collapsed) {
                    lp.gravity = Gravity.CENTER
                    lp.leftMargin = 0
                    lp.rightMargin = 0
                    lp.topMargin = 0
                    lp.bottomMargin = 0
                } else {
                    lp.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    lp.leftMargin = 0
                    lp.rightMargin = 0
                    lp.topMargin = 0
                    lp.bottomMargin = 0
                }
                appIconView?.layoutParams = lp
            }
            if (!collapsed && appIconView?.drawable != null) {
                appIconView?.visibility = View.VISIBLE
            }

            textLayoutParams?.let { lp ->
                lp.leftMargin = iconSize + iconGap
                lp.rightMargin = 0
                textContainerView?.layoutParams = lp
            }

            textContainerView?.let {
                it.alpha = textAlpha
                // 必须 GONE：INVISIBLE 仍参与测量，会把图标挤出圆心
                it.visibility = if (collapsed) View.GONE else View.VISIBLE
            }

            runCatching { wm.updateViewLayout(view, params) }
        }
    }

    private fun cleanupView() {
        FlowerBurnIn.unregister(flowerCarrierKey)
        FlowerBurnIn.setTouchActive(flowerCarrierKey, false)
        FlowerCarrier.unregister(flowerCarrierKey, "岛窗 cleanupView")
        RowWindowRegistry.unregister(this)
        publishCarrierHidden()
        runCatching { LiveReserve.unobserve(reserveHook) }
        runCatching { ConfigWatch.unobserve(configHook) }
        stackAnimator?.cancel()
        val view = islandView ?: return
        val fl = flowerView
        val ctx = context
        val sys = systemWindow
        var removedHandled = false
        fun afterRemoved() {
            if (removedHandled) return
            removedHandled = true
            lastWindowCleanupFail = ""
            runCatching { onWindowRemoved() }
            if (sys) runCatching { IslandSystemUiHost.ackNow(ctx) }
        }
        fun detach() {
            // dev-1301：先隐藏再摘，摘窗失败也不能留下可见的旧花窗；
            // 以前 runCatching 失败后仍把 islandView 清空，变成诊断“无窗”但屏上仍在的孤儿窗。
            runCatching { fl?.stopSpin() }
            runCatching { fl?.visibility = View.GONE }
            runCatching { view.visibility = View.GONE }
            runCatching { view.alpha = 0f }
            val first = runCatching { wm.removeViewImmediate(view); true }.onFailure {
                log("island window removeImmediate failed: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(false)
            if (first) {
                afterRemoved()
                return
            }
            val second = runCatching { wm.removeView(view); true }.onFailure {
                log("island window removeView failed: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(false)
            if (second) {
                afterRemoved()
                return
            }
            lastWindowCleanupFail = "viewGone=${view.visibility == View.GONE} sys=$sys"
            handler.postDelayed({
                runCatching { wm.removeViewImmediate(view) }
                    .onSuccess { afterRemoved() }
            }, 120L)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) detach() else handler.postAtFrontOfQueue { detach() }
        islandView = null
        instanceRef = null
        appIconView = null
        titleView = null
        contentView = null
        textContainerView = null
        iconLayoutParams = null
        textLayoutParams = null
        flowerView = null
        flowerPlate = null
        flowerHitPad = null
        docked = false
        flowerMode = false
        DockBus.islandFlowerShow = null
        islandPlate = null
        islandPlateGradient = null
        wmParams = null
        chosenWindowType = 0
        isExpanded = false
    }

    // ---------------------------------------------------------------- 视图构建

    private fun createIslandView(): Boolean {
        val container = FrameLayout(context).apply {
            elevation = dp(12).toFloat()
        }
        // 统一底板：不再让宿主岛窗自己写死 #0A0A0C
        val plateBg = GlassStyle.capsulePlate(container, useStrip = true)
        container.background = plateBg
        islandPlateGradient = plateBg as? GradientDrawable

        val textContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tvTitle = TextView(context).apply {
            setTextColor(GlassStyle.textColor(context))
            textSize = 14f
            paint.isFakeBoldText = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val tvContent = TextView(context).apply {
            setTextColor(GlassStyle.subTextColor(context))
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(18)
            )
        }

        textContainer.addView(tvTitle)
        textContainer.addView(tvContent)

        val textParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL
        )

        val ivIcon = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(CIRCLE_ICON_DP),
                dp(CIRCLE_ICON_DP),
                Gravity.CENTER
            )
        }
        ivIcon.scaleType = ImageView.ScaleType.FIT_CENTER

        // 花朵的黑色圆底板单独一层：窗口为了触摸面积会放大到 48dp，
        // 底板仍按 dockDp 画，视觉大小不变、可点区域变大
        val plate = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                cornerRadius = Float.MAX_VALUE
            }
            layoutParams = FrameLayout.LayoutParams(dp(DOCK_DP), dp(DOCK_DP), Gravity.CENTER)
            visibility = View.GONE
        }

        val flower = FlowerView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(DOCK_DP), dp(DOCK_DP), Gravity.CENTER)
            visibility = View.GONE
        }

        // 花朵态的点击热区：透明、铺满整个窗口，把「花下面那块」也算成可点
        // （触摸区域是按可见子 View 的并集算的，没有这一层就只剩那个小圆可点）
        val hitPad = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
        }

        container.addView(hitPad)
        container.addView(plate)
        container.addView(textContainer, textParams)
        container.addView(ivIcon)
        container.addView(flower)

        // 依次尝试窗口类型，第一个成功的留用
        var addedParams: WindowManager.LayoutParams? = null
        for (type in windowTypes) {
            val params = buildParams(type)
            var error: Throwable? = null
            val ok = runCatching { wm.addView(container, params) }
                .onFailure { error = it }
                .isSuccess
            if (!ok) IslandWindowDiag.record(type, error)
            if (ok) {
                addedParams = params
                chosenWindowType = type
                log("island window added with type=$type")
                break
            }
            // 失败时可能已半附着，先摘掉再换类型重试
            runCatching { wm.removeViewImmediate(container) }
            log("island window type=$type rejected: ${error?.javaClass?.simpleName}: ${error?.message}")
        }
        val params = addedParams ?: return false
        onWindowAdded()
        if (systemWindow) runCatching { IslandSystemUiHost.ackNow(context) }
        // Stage0 探针：宿主窗口挂上后，对它的 SC 反射调一次模糊相关方法，结果进 hostDiag。
        // 只在宿主进程跑；App 进程反射本就被隐藏 API 拦，不在这里白跑。
        if (systemWindow) {
            container.post { runCatching { BlurSweep.probeHostView(container) } }
        }

        attachSwipeHandler(container, params)
        // 点击必须在这里挂：showFlower()/HOST_FLOWER 建的花不经过 show()，
        // 只在 show() 里挂监听，那条路径出来的花点了就是没反应
        container.setOnClickListener { handleWindowTap() }
        IslandTouchRegion.attach(container)
        // 让 DockBus（音乐胶囊收花）也复用这扇窗口当花
        DockBus.islandFlowerShow = { badge -> showFlower(badge, DockBus.mediaDocked) }
        // play/pause 会让花在圆形和胶囊之间换形态：这扇窗口归它画时，重进一次花态重算宽度
        DockBus.onMusicLiveChanged = {
            if (flowerMode) wmParams?.let { p -> enterFlowerMode(p) }
        }

        islandView = container
        instanceRef = java.lang.ref.WeakReference(this)
        flowerHitPad = hitPad
        flowerView = flower
        flowerPlate = plate
        appIconView = ivIcon
        titleView = tvTitle
        contentView = tvContent
        textContainerView = textContainer
        iconLayoutParams = ivIcon.layoutParams as FrameLayout.LayoutParams
        textLayoutParams = textParams
        islandPlate = plateBg
        wmParams = params
        isExpanded = false
        return true
    }

    private fun buildParams(type: Int): WindowManager.LayoutParams {
        val params = WindowManager.LayoutParams(
            dp(CIRCLE_DP),
            dp(CIRCLE_DP),
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(IslandPrefs.DEFAULT_Y_DP)
            // 新窗先透明，由 show/showFlower 决定何时亮；避免 addView 的默认圆在落点闪一帧
            alpha = 0f
            if (systemWindow) applySystemWindowHints(this)
            // 不参与系统栏 inset 计算，y 即「相对屏幕顶部的绝对坐标」
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    fitInsetsTypes = 0
                    fitInsetsSides = 0
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                @Suppress("DEPRECATION")
                params.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return params
    }

    /**
     * 系统窗口的三件套：无主窗口token时给个占位 Binder，标记 trusted overlay，
     * 并去掉私有的「必须属于应用」限制，否则 SystemUI 里也会被 WindowManager 拒。
     */
    private fun applySystemWindowHints(params: WindowManager.LayoutParams) {
        runCatching { params.token = android.os.Binder() }
        runCatching {
            val method = WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay")
            method.invoke(params)
        }
        runCatching {
            val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
            field.isAccessible = true
            field.setInt(params, field.getInt(params) or 0x01000000)
        }
    }

    // ---------------------------------------------------------------- 手势

    private fun attachSwipeHandler(view: View, params: WindowManager.LayoutParams) {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

        view.setOnTouchListener { v, event ->
            GlassTouchGlow.onTouch(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (flowerMode) FlowerBurnIn.setTouchActive(flowerCarrierKey, true)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragStartX = params.x
                    dragStartY = params.y
                    verticalSwiping = false
                    isSwiping = false
                    swipeAnimator?.cancel()
                    v.alpha = 1f
                    // 手指按住的这段时间整组暂停：消息胶囊和音乐岛都不能先收
                    heldDown = true
                    capsuleTouchDown()
                    hideRunnable?.let { handler.removeCallbacks(it) }
                    lingerRunnable?.let { handler.removeCallbacks(it) }
                    // 花朵态收到的任何按下都要留痕：区分「点击没被送达」和「送达了但状态不对」
                    if (flowerMode || docked) {
                        IslandTapDiag.record(context, "花朵触摸 down=(${event.rawX.toInt()},${event.rawY.toInt()})")
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    // 花朵态只认「横向」滑动（用来滑删），纵向位移一律忽略：
                    // 花只有 48dp，手指轻微上抬就被判成「上滑隐藏」，表现就是点了没反应
                    if (flowerMode || docked) {
                        if (!isSwiping && abs(dx) > touchSlop * 2f && abs(dx) > abs(dy) * 1.5f) {
                            isSwiping = true
                        }
                        if (isSwiping) {
                            params.x = (dragStartX + dx).toInt()
                            val progress = (abs(dx) / dismissThreshold(params)).coerceIn(0f, 1f)
                            v.alpha = 1f - progress * 0.6f
                            runCatching { wm.updateViewLayout(v, params) }
                        }
                        return@setOnTouchListener true
                    }
                    if (!isSwiping && !verticalSwiping) {
                        // 纵向门槛压到半个 touchSlop、不再要求压过横向 1.2 倍：
                        // 胶囊只有 62dp 高，手指抬 10dp 就已经离开了它，原来的门槛判不出来，
                        // 松手就落到 performClick 上——表现就是「上划变成了点」
                        val slop = touchSlop * 0.5f
                        if (abs(dy) > slop && abs(dy) >= abs(dx)) {
                            verticalSwiping = true
                            expandAnimator?.cancel()
                        } else if (abs(dx) > slop && abs(dx) > abs(dy)) {
                            isSwiping = true
                            expandAnimator?.cancel()
                        }
                    }
                    if (verticalSwiping) {
                        // 上划：跟手往上走，按拖了多少淡多少（和左右滑一样的跟手观感）
                        val up = if (dy < 0f) dy else 0f
                        params.y = (dragStartY + up).toInt()
                        v.alpha = 1f - (-up / dp(VERTICAL_FADE_DP).toFloat()).coerceIn(0f, 1f) * 0.9f
                        runCatching { wm.updateViewLayout(v, params) }
                        return@setOnTouchListener true
                    }
                    if (isSwiping) {
                        params.x = (dragStartX + dx).toInt()
                        val progress = (abs(dx) / dismissThreshold(params)).coerceIn(0f, 1f)
                        v.alpha = 1f - progress * 0.6f
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (flowerMode) FlowerBurnIn.setTouchActive(flowerCarrierKey, false)
                    if (flowerMode || docked) {
                        if (isSwiping) {
                            isSwiping = false
                            val dx = event.rawX - downRawX
                            if (abs(dx) >= dismissThreshold(params)) {
                                // 左右滑：清空收纳并撤掉花（滑删）
                                swipeOutAndRemove(params, if (dx < 0) -1 else 1)
                                onFlowerSwipe?.invoke()
                            } else {
                                springBack(params)
                            }
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            v.performClick()
                        }
                        // 花朵态这条分支以前直接 return，压根没解暂停：点一下花，整组倒计时
                        // 就永久停在 paused，之后和它一起弹出来的面板/音乐岛再也不会自动回缩。
                        heldDown = false
                        capsuleTouchUp()
                        return@setOnTouchListener true
                    }
                    if (isSwiping) {
                        val dx = event.rawX - downRawX
                        isSwiping = false
                        if (abs(dx) >= dismissThreshold(params)) {
                            swipeOutAndRemove(params, if (dx < 0) -1 else 1)
                        } else {
                            springBack(params)
                        }
                    } else if (verticalSwiping) {
                        verticalSwiping = false
                        val dy = event.rawY - downRawY
                        // 已经跟手拖起来了，松手就该按「上划」处理，不再要求额外 24dp，
                        // 否则手指在胶囊外面抬起时又被判回点击
                        if (event.actionMasked == MotionEvent.ACTION_UP &&
                            -dy >= dp(VERTICAL_FADE_DP).toFloat() * UP_DISMISS_RATIO
                        ) {
                            fadeOutUp(params, v) { hide(animateCollapse = false) }
                        } else {
                            springBackUp(params, v, dragStartY)
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val dy = event.rawY - downRawY
                        // 快速一划可能只产生一个 MOVE、还没进入跟手态就松手：
                        // 这里也按同一套阈值判，不再「抬 12dp 就消失」
                        val need = dp(VERTICAL_FADE_DP).toFloat() * UP_DISMISS_RATIO
                        if (-dy >= need) {
                            fadeOutUp(params, v) { hide(animateCollapse = false) }
                        } else if (abs(dy) > 2f || abs(event.rawX - downRawX) > 2f) {
                            // 已经动过但没到阈值：不回弹成点击，免得误开应用
                            v.alpha = 1f
                            runCatching { wm.updateViewLayout(v, params) }
                        } else {
                            v.performClick()
                        }
                    }
                    // 手已经离开胶囊：整组回缩倒计时从零开始重新数
                    heldDown = false
                    capsuleTouchUp()
                    true
                }

                else -> false
            }
        }
    }

    /** 上划淡出：窗口一边往上浮 18dp 一边透明的，结束后再交给调用方收尾 */
    private fun fadeOutUp(params: WindowManager.LayoutParams, view: View, onEnd: () -> Unit) {
        fadeAnimator?.cancel()
        val fromY = params.y
        val fromAlpha = view.alpha
        val rise = dp(28)
        fadeAnimator = CapsuleAnimator.fadeUp(
            view = view,
            p = params,
            fromY = fromY,
            toY = fromY - rise,
            fromAlpha = fromAlpha,
            onFrame = { runCatching { wm.updateViewLayout(view, params) } },
            onEnd = { onEnd() }
        )
        fadeAnimator?.start()
    }

    /** 上划没到阈值：y 与透明度动画回原位 */
    private fun springBackUp(params: WindowManager.LayoutParams, view: View, toY: Int) {
        fadeAnimator?.cancel()
        val fromY = params.y
        val fromAlpha = view.alpha
        fadeAnimator = CapsuleAnimator.springUp(
            view = view,
            p = params,
            fromY = fromY,
            toY = toY,
            fromAlpha = fromAlpha,
            onFrame = { runCatching { wm.updateViewLayout(view, params) } }
        )
        fadeAnimator?.start()
    }

    private fun dismissThreshold(params: WindowManager.LayoutParams): Float =
        (params.width * 0.35f).coerceIn(dp(48).toFloat(), dp(120).toFloat())

    private fun springBack(params: WindowManager.LayoutParams) {
        val view = islandView ?: return
        val fromX = params.x
        swipeAnimator?.cancel()
        swipeAnimator = CapsuleAnimator.springX(
            view = view,
            p = params,
            fromX = fromX,
            toX = dragStartX,
            onFrame = { runCatching { wm.updateViewLayout(view, params) } },
            onEnd = {
                params.x = dragStartX
                view.alpha = 1f
                runCatching { wm.updateViewLayout(view, params) }
                if (!isPreview) scheduleHide()
            }
        )
        swipeAnimator?.start()
    }

    private fun swipeOutAndRemove(params: WindowManager.LayoutParams, direction: Int) {
        val view = islandView ?: return
        if (!isPreview) {
            IslandSystemUiHost.notifyBigClosed(context, "宿主大胶囊横滑移除")
        }
        isCollapsing = true
        hideRunnable?.let { handler.removeCallbacks(it) }
        lingerRunnable?.let { handler.removeCallbacks(it) }
        lingerRunnable = null
        expandAnimator?.cancel()
        collapseAnimator?.cancel()

        val fromX = params.x
        val toX = dragStartX + direction.toFloat() * (context.resources.displayMetrics.widthPixels * 0.9f)

        swipeAnimator?.cancel()
        swipeAnimator = CapsuleAnimator.flyOutX(
            view = view,
            p = params,
            fromX = fromX,
            toX = toX.toInt(),
            onFrame = { runCatching { wm.updateViewLayout(view, params) } },
            onEnd = {
                cleanupView()
                isExpanded = false
                isCollapsing = false
                onDismissed?.invoke()
            }
        )
        swipeAnimator?.start()
    }
}
