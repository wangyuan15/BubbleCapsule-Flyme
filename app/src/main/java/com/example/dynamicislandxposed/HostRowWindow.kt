package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.util.WeakHashMap

/**
 * 宿主大胶囊的「一行一窗」（2026-12-08 用户口径，对齐正式版 1.03.70 的 CapsuleRowWindow）。
 *
 * 一扇窗只装一行，窗高 = 行高 + 上浮余量；手势时整扇窗跟着手走：
 * - 行永远在窗内，不会被窗口边界裁掉，也不需要「扩窗 / 其余行反向抵消」；
 * - 磨砂是这扇窗自己的区域，窗动区域就动，拖动过程中不用重算。
 * 队列、计时、跳转仍在 App，这里只负责画、位置和手势跟手。
 */
internal class HostRowWindow(private val context: Context) {

    companion object {
        /** 窗顶留的上浮余量：和其他两条路径同一个常量 */
        const val RISE_DP = CapsuleSwipe.ROW_RISE_DP
        /** 行 View 的类型标记，同 InboxPanelView.KIND_BIG */
        private const val KIND_BIG_TAG = 2

        /** 注入行到底有没有吃到系统模糊，进诊断 */
        @Volatile
        var lastBlurDiag = "未建行"

        /** overlay 窗（type 2038）在 Flyme 12 上吃不了系统模糊：会全屏糊 + 吃触摸 */
        private const val OVERLAY_BLUR_WORKS = false

        /** 当前有几扇宿主行窗的 setBlurRegions 处于生效态（诊断用） */
        @Volatile
        var systemActiveCount = 0
            private set

        /** 宿主大胶囊行窗最近一次区域模糊流转（诊断用，摘窗后仍保留） */
        @Volatile
        var lastRegionDiag = "无"

        /** dev-1042：最近一次挪窗后的目标 y 与该次重绘后的行玻璃采样坐标（诊断用） */
        @Volatile
        var lastMoveDiag = "未动"
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    /** 手势回调（由 HostBigGesture.attach 注入，窗口根的 dispatch 用它回传事件） */
    internal var gestureEmit: ((String, String) -> Unit)? = null

    /**
     * 窗根：满屏宽，行在中间，横滑时行可以整条飞出屏外。
     *
     * dispatchTouchEvent 是所有触摸的必经入口 —— 子 View（播放键、封面、标题）再怎么
     * 消费事件，也拦不住这里先看一眼。拖动判定挂这儿，才不会出现「点按钮上起手划不动」。
     */
    val root: FrameLayout = object : FrameLayout(context) {
        override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
            GlassTouchGlow.onTouch(ev)
            if (HostBigGesture.dispatch(this@HostRowWindow, ev)) return true
            return super.dispatchTouchEvent(ev)
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            // dev-951：全屏展开/收窄时窗口左沿与 root 宽度重排如果跨帧，靠父布局居中会让
            // 胶囊列跟着旧根宽在屏上左右跳一段。每次布局都按屏幕中心反算列平移，钉死列左沿。
            anchorColumnToScreen()
        }
    }.apply {
        clipChildren = false
        clipToPadding = false
    }
    private val column = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(0, dp(RISE_DP), 0, 0)
    }
    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        2038,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        // 身份标记：无障碍窗口表里靠 title 认自己。
        // 12-11 10:00 实测自己的承接窗是 type=2038、1080 通栏、236 高、贴顶，
        // 和实况卡片一模一样，几何上完全分不开 —— 结果被自己的让位逻辑推着跑，
        // 推出 top 上限后判「离顶远」归零，弹回原位再被命中，无限震荡。
        title = "bubblecapsule_carrier"
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        x = 0
        y = 0
        runCatching { token = android.os.Binder() }
        runCatching {
            WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(this)
        }
        runCatching {
            val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
            field.isAccessible = true
            field.setInt(this, field.getInt(this) or 0x01000000)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
        }
    }

    /**
     * dev-1302 §19.458：压暗改到内层 column 的绘制 alpha，窗口表面 alpha 恒为 1。
     * Flyme 低 alpha overlay 窗不路由触摸（dev-1027 已验证），params.alpha=0.30 会让
     * 音乐行既发暗又点不动；横屏场景已取消压暗，竖屏视频守护也保留可点击。
     */
    private var dimAlpha = 1f
    private var dimOn = false
    private var dimBgScale = 1f

    fun setDim(on: Boolean) {
        val land = IslandLayout.isLandscape(context)
        // dev-1321 §19.480：横屏选 B 口径——内容层 70%（column alpha），玻璃背景再乘 30/70 落到 30%；
        // 竖屏视频守护保持旧的列 30% 压暗；窗口表面 alpha 始终 1，避免 Flyme 低 alpha 失触。
        val want = when {
            land -> if (on) IslandLayout.LANDSCAPE_FOREGROUND_ALPHA else 1f
            else -> if (on) 0.30f else 1f
        }
        val bgScale = if (land && on && IslandLayout.LANDSCAPE_FOREGROUND_ALPHA > 0.001f)
            IslandLayout.LANDSCAPE_BACKGROUND_ALPHA / IslandLayout.LANDSCAPE_FOREGROUND_ALPHA else 1f
        if (dimOn == on && dimAlpha == want && dimBgScale == bgScale) return
        dimOn = on
        dimAlpha = want
        dimBgScale = bgScale
        column.alpha = want
        row?.let { v -> IslandLayout.applyDrawableScale(v.background, bgScale) }
        params.alpha = 1f
        relayout()
    }

    private fun applyDimToRow(v: View) {
        IslandLayout.applyDrawableScale(v.background, dimBgScale)
    }

    var row: View? = null
        private set
    var key: String = ""
        private set
    /** 这一行的落位（窗顶 y，已扣掉上浮余量），拖动结束后回到这里 */
    var baseY = 0
        private set
    private var attached = false
    /** 入场/右出动画期间窗口临时铺满屏宽；到位后必须收窄回胶囊宽，两侧空白区才不挡触摸 */
    private var fullScreenWindow = false
    private var dragging = false
    private var pausedByTouch = false
    private var yAnimator: android.animation.ValueAnimator? = null
    private var exitAnimator: android.animation.ValueAnimator? = null
    /** 退场动画代号：取消/重启动画时不触发旧 onEnd（否则旧回调会把刚接回来的窗 dismiss 掉） */
    private var exitToken = 0L
    /** 上滑那一遍本地动画（跟手先起跑）：要能被 finishGestureExit 等，不能叠第二段 */
    private var fadeUpAnimator: android.animation.ValueAnimator? = null
    private var fadeUpEnd: (() -> Unit)? = null
    private var preDraw: ViewTreeObserver.OnPreDrawListener? = null
    /** dev-952：宿主侧入场/收窄几何，随 settle ACK 的 blur 字段回传 App 诊断（宿主本进程日志 App 看不到） */
    @Volatile private var enterDiag: String = ""
    @Volatile private var narrowDiag: String = "未收窄"
    private var regionSig = ""
    private var dragLogged = false

    /** 这扇窗有没有正下发着区域 / 本轮重下发了几次（只用于收尾那条日志） */
    private var regionsOn = false
    private var regionPushes = 0

    /** 区域没下发成功时的自驱重试（不依赖重绘：窗口刚建好、画面静止时压根没有下一帧绘制） */
    private var retryScheduled = false
    private var regionRetry = 0

    private fun scheduleRegionRetry() {
        if (retryScheduled || regionRetry >= 60) return
        retryScheduled = true
        regionRetry++
        root.postOnAnimation {
            retryScheduled = false
            syncRegions()
        }
    }

    /** 入场/出场/拖动期间：签名之外每帧都推，帧内属性变化一律不落 */
    private var liveRegions = false
    private var liveTag = ""
    private var livePushes = 0

    private fun beginLive(tag: String) {
        liveRegions = true
        liveTag = tag
        livePushes = 0
    }

    private fun endLive() {
        if (!liveRegions) return
        liveRegions = false
        syncRegions(force = true)
        val n = livePushes
        val tag = liveTag
        livePushes = 0
        liveTag = ""
        runCatching {
            IslandTapDiag.recordEvent(
                root.context, "BLUR", "宿主大胶囊", "HostRowWindow",
                "$tag 跟随结束 重下发=$n 次 末态=${RowBlurRegions.lastResult}"
            )
        }
    }
    private val realBlur: Boolean

    init {
        root.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT
        ))
        val glassOn = GlassStyle.enabled(context)
        val crossBlur = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled()
        }.getOrElse { false }
        realBlur = glassOn && crossBlur && BlurProbe.state != BlurProbe.BROKEN
        lastBlurDiag = "真模糊=$realBlur cross=$crossBlur probe=${BlurProbe.state}"
    }

    /**
     * 窗口背后有没有系统实时模糊（dev-931）。
     *
     * OVERLAY_BLUR_WORKS=false 只是为避开 FLAG_BLUR_BEHIND 把整屏糊掉；
     * 逐行 `SurfaceControl#setBlurRegions` 是另一条路。这里以区域模糊真实回执为准：
     * 下发成功=true（磨砂开 → 系统磨砂中间 + AGSL 边缘），失败/关闭=false（回落快照玻璃）。
     */
    @Volatile private var systemBlurActive = false
    val blurBacked: Boolean get() = systemBlurActive

    private fun setSystemBlurActive(on: Boolean) {
        if (systemBlurActive == on) return
        systemBlurActive = on
        if (on) systemActiveCount++ else systemActiveCount = (systemActiveCount - 1).coerceAtLeast(0)
        runCatching { if (row != null) applyBackdrop() }
    }

    private fun releaseSystemBlur() {
        if (!systemBlurActive) return
        systemBlurActive = false
        systemActiveCount = (systemActiveCount - 1).coerceAtLeast(0)
    }

    /**
     * 给 overlay 窗打开系统模糊。
     *
     * 2038 这种自建窗拿不到 `Window` 对象，只能走 `LayoutParams`：
     * `FLAG_BLUR_BEHIND` + `setBlurBehindRadius`。设了不等于一定生效（ROM 会拦），
     * 所以外面还要 [blurBacked] 一起判，被拦就退回整块快照折射。
     */
    fun applyWindowBlur(): Boolean {
        // dev-764 实测：给 2038 overlay 窗加 FLAG_BLUR_BEHIND，Flyme 12 会把**整个屏幕**
        // 当成模糊层铺上去——整界面发糊，而且那层把触摸全吃了，桌面都点不动。
        // 这条路在 overlay 上不成立，只能等换承载方式（Dialog）再说，先整体关掉。
        if (!OVERLAY_BLUR_WORKS) {
            lastBlurDiag = "overlay不吃系统模糊(已关)"
            return false
        }
        if (!realBlur) return false
        val ok = runCatching {
            val px = (GlassStyle.radiusDp(context) * context.resources.displayMetrics.density)
                .toInt().coerceIn(1, 120)
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) params.setBlurBehindRadius(px)
            true
        }.getOrElse { false }
        if (ok && attached) relayout()
        lastBlurDiag = "真模糊=$realBlur 设置=$ok"
        return ok
    }

    /** 快照到货后让行背景重画（GlassPillDrawable 的缓存条带要按新图重建） */
    fun refreshGlass() {
        row?.let { v ->
            v.background?.invalidateSelf()
            v.invalidate()
        }
        root.invalidate()
    }

    fun realBlurState(): String =
        "系统区域=${if (systemBlurActive) "开" else "关"} 行区域=${RowBlurRegions.lastResult.take(48)}" +
            "｜真模糊=$realBlur｜${GlassStyle.hostGlassDiag(context)}"

    private fun screenWidthPx(): Int = context.resources.displayMetrics.widthPixels

    /**
     * dev-951：把胶囊列钉在屏幕横向中心。
     *
     * 窗口全屏展开 / 收窄时，WM 的窗口左沿和 ViewRoot 的 root 宽度不是同一帧在所有 ROM 上
     * 一起生效；列继续用 Gravity.CENTER_HORIZONTAL 会在过渡帧按旧根宽居中，屏上就是
     * 「到位后又横向回跳一截再回中」。这里列固定 TOP|LEFT，每帧按 root 当前在屏左沿反算
     * translationX，使 列屏幕左沿 = (屏宽 - 列宽)/2 始终成立，不依赖父布局宽度。
     */
    private fun anchorColumnToScreen() {
        val lp = column.layoutParams as? FrameLayout.LayoutParams ?: return
        val cw = if (lp.width > 0) lp.width else column.width
        val sw = screenWidthPx()
        if (cw <= 0 || sw <= 0) return
        val loc = IntArray(2)
        runCatching { root.getLocationOnScreen(loc) }.getOrElse { loc[0] = 0 }
        val tx = ((sw - cw) / 2).toFloat() - loc[0]
        if (kotlin.math.abs(column.translationX - tx) > 0.5f) column.translationX = tx
    }

    /** 胶囊自身的宽度（不是临时铺满屏宽的窗口宽） */
    private fun capsuleWidthPx(): Int {
        val lp = column.layoutParams as? FrameLayout.LayoutParams
        val fromLp = lp?.width ?: 0
        if (fromLp > 0) return fromLp
        val fromRow = row?.width ?: 0
        if (fromRow > 0) return fromRow
        return params.width
    }

    /**
     * dev-954：宿主行窗改为「满屏宽常驻」，不再在入场/右出期间铺满、到位再收窄。
     * 与小面板 / App 大胶囊同一口径：窗口宽不变，两侧触摸由 IslandTouchRegion 按行矩形单独收，
     * 彻底避开 Flyme 上全屏→胶囊宽 resize 的瞬态横向回跳。
     */
    private fun expandWindowFull() {
        val sw = screenWidthPx()
        if (sw <= 0) return
        fullScreenWindow = true
        if (!attached || params.width == sw) return
        params.width = sw
        relayout()
        invalidateGlassForMove()
        syncRegions(force = true)
    }

    /**
     * dev-913：行背景统一从这里取。refreshMaterials() 以前直接调 capsulePlate 没带 posProvider，
     * 配置一到就把正确的窗口坐标/上浮补偿覆盖掉，玻璃采样退回到 overlay 下不可靠的
     * getLocationInWindow 推算（dev-912 诊断出现 off=100,1267）。
     */
    fun applyBackdrop() {
        val v = row ?: return
        val posOut = IntArray(2)
        // dev-1315 §19.472：横屏下所有大胶囊行（音乐/消息/通话/下载）统一固定胶囊形（短边一半），
        // 不再只处理音乐行；竖屏仍按「胶囊形状：方形」设置。
        val landscapeCapsule = v.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        runCatching {
            v.background = GlassStyle.capsulePlate(
                v, blurBacked,
                posProvider = {
                    // 透明动画期窗口会临时铺满屏宽，不能拿窗口宽当胶囊宽；
                    // 胶囊始终在屏幕横向居中，再叠加行自己的跟手/入场位移。
                    val dm = v.resources.displayMetrics
                    val wpx = capsuleWidthPx().takeIf { it > 0 } ?: dm.widthPixels
                    val left = (dm.widthPixels - wpx) / 2 + v.translationX.toInt()
                    // 窗口顶上留了 RISE_DP 的上浮余量（padding），行 View 是从那之下开始的。
                    // 只报 params.y 会少掉这段，玻璃整体往上采约 70px —— 屏上就是胶囊里
                    // 重复出现它自己上方那行字的重影。rowTop() 也是这么算的。
                    posOut[0] = left
                    posOut[1] = rowTop() + v.translationY.toInt()
                    posOut
                },
                useStrip = true,
                debugTag = "bigrow",
                forceCapsule = landscapeCapsule
            )
            applyDimToRow(v)
            // dev-925：overlay 窗的 getLocationOnScreen 不可靠，用本窗自己的屏幕矩形采字色；
            // 这样浅色自定义底色在宿主、App 两边都能同步换深字。
            val dm = v.resources.displayMetrics
            val wpx = capsuleWidthPx().takeIf { it > 0 } ?: dm.widthPixels
            val left = (dm.widthPixels - wpx) / 2 + v.translationX.toInt()
            val top = rowTop() + v.translationY.toInt()
            val hpx = if (v.height > 0) v.height else dp(CapsuleSwipe.ROW_H_DP)
            GlassStyle.applyTextContrastFor(v, left, top, left + wpx, top + hpx)
        }
    }

    /** 把一行挂进这扇窗。row 的高度按 58dp 固定（和单窗时同一口径） */
    fun attach(view: View, key: String, capsuleWidth: Int) {
        applyWindowBlur()
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        view.tag = KIND_BIG_TAG
        column.removeAllViews()
        column.layoutParams = (column.layoutParams as FrameLayout.LayoutParams).apply { width = capsuleWidth }
        view.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(CapsuleSwipe.ROW_H_DP))
        column.addView(view)
        // 上滑划走的行是复用同一个 View 的：那条 fadeUpRow 会留下 translationY=-28dp、alpha=0，
        // 新消息挂进来如果不复位，入场只动 x/alpha，纵向偏移会一路带着走 ——
        // 屏上就是「新大胶囊比正常位置高一截、还往上跑」（17:02 那局，也是之前「这么高」的来源）。
        view.translationX = 0f
        view.translationY = 0f
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        row = view
        this.key = key
        // dev-932：先挂 row 再 applyBackdrop，否则新窗这里直接 return，背景会退回 bind 里
        // 没带 posProvider 的那枚，而且要等 syncRegions 第一次成功才补回坐标。
        applyBackdrop()
        if (!attached) {
            root.alpha = 1f
            // dev-954：窗口常驻满屏宽，行在窗口内左入/右出；两侧透明区不靠缩窗让触摸，
            // 由 IslandTouchRegion 按 row 的实际矩形下发 touchableRegion（和小面板同一条路）。
            val sw = screenWidthPx().takeIf { it > 0 } ?: capsuleWidth
            params.width = sw
            params.x = 0
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            params.alpha = 1f
            column.alpha = dimAlpha
            fullScreenWindow = true
            // addView 成功就算挂上：isAttachedToWindow 要等第一帧遍历后才为 true，
            // 用它当标志会让紧接着的回执判定成「没有窗在屏」，App 就一直等不到回执。
            attached = runCatching { wm.addView(root, params) }.isSuccess
            if (attached) {
                watchRegions()
                IslandTouchRegion.attach(root, view)
            }
        } else {
            val sw = screenWidthPx()
            if (sw > 0 && params.width != sw) {
                params.width = sw
                relayout()
            }
            IslandTouchRegion.attach(root, view)
            syncRegions(force = true)
        }
    }

    /**
     * 胶囊宽度变了（改设置 / 横竖屏切换）：窗宽跟着改。
     * 窗现在只有胶囊那么宽，宽度不跟就会「胶囊变宽被窗裁掉」或者「窗比胶囊宽、两侧又吃触摸」。
     */
    fun setCapsuleWidth(width: Int) {
        if (width <= 0) return
        val clp = column.layoutParams as? FrameLayout.LayoutParams
        if (clp != null && clp.width != width) {
            clp.width = width
            column.layoutParams = clp
        }
        if (attached) {
            val sw = screenWidthPx()
            if (sw > 0 && params.width != sw) {
                params.width = sw
                relayout()
            }
            anchorColumnToScreen()
            invalidateGlassForMove()
            syncRegions(force = true)
        }
    }

    /** 松手 / 补位结束后的落位；拖动中调它只改落点，不动当前窗位 */
    fun place(
        y: Int,
        animate: Boolean = false,
        durationMs: Long = CapsuleSwipe.Y_SHIFT_MS,
        delayMs: Long = 0L
    ) {
        // 传进来的是「行的顶边」；窗顶要比它高出一段上浮余量（行在窗里带 RISE 上边距）。
        // 落位一律用 baseY：和拖动的起点、松手回弹的终点必须是同一个值，
        // 否则静止时行比 API 自绘低 28dp，一按下/一回弹就往上跳这一截（23:21 截图）。
        baseY = y - dp(RISE_DP)
        if (dragging) return
        yAnimator?.cancel()
        yAnimator = null
        if (!animate || !attached || !CapsuleAnimator.ENABLED || params.y == baseY) {
            params.y = baseY
            relayout()
            invalidateGlassForMove()
            return
        }
        val from = params.y
        yAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            // 往上是「卡走了、回原位」，比往下让位快得多；调用方不传 durationMs 也生效
            duration = if (baseY < from) minOf(durationMs, CapsuleSwipe.Y_BACK_MS) else durationMs
            startDelay = delayMs.coerceAtLeast(0L)
            addUpdateListener { a ->
                params.y = (from + (baseY - from) * (a.animatedValue as Float)).toInt()
                relayout()
                invalidateGlassForMove()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    yAnimator = null
                    if (!dragging) { params.y = baseY; relayout(); invalidateGlassForMove() }
                }
            })
            start()
        }
    }

    /** 当前行的屏幕矩形（不含上浮余量） */
    fun rowTop(): Int = params.y + dp(RISE_DP)
    fun rowHeight(): Int = dp(CapsuleSwipe.ROW_H_DP)
    fun rowWidth(): Int = column.width.takeIf { it > 0 } ?: (column.layoutParams as FrameLayout.LayoutParams).width

    /** 竖向拖动：这一扇窗整体跟手 */
    fun dragTo(dy: Int, fade: Float) {
        dragging = true
        yAnimator?.cancel()
        yAnimator = null
        val target = baseY + dy
        if (!dragLogged) {
            dragLogged = true
            runCatching {
                IslandTapDiag.recordEvent(
                    root.context, "DRAG", "宿主行窗", "HostRowWindow",
                    "起手 baseY=$baseY dy=$dy→窗y=$target 原窗y=${params.y}" +
                        " 挂=$attached 行高=${row?.height ?: -1} 窗高=${params.height}"
                )
            }
        }
        params.y = target
        root.alpha = fade
        relayout()
        invalidateGlassForMove()
        // 同一帧把区域跟着窗口推下去：等 predraw 会晚一帧，快速拖动时就是肉眼可见的滞后
        syncRegions()
    }

    /** 松手：窗回到落位（和大胶囊同一条 220ms 回弹） */
    fun springBack(onEnd: (() -> Unit)? = null) {
        dragging = false
        val target = baseY
        val from = params.y
        val fromAlpha = root.alpha
        yAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED || from == target) {
            params.y = target
            root.alpha = 1f
            relayout()
            invalidateGlassForMove()
            syncRegions(force = true)
            regionPushes = 0
            onEnd?.invoke()
            return
        }
        yAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.H_SPRING_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                params.y = (from + (target - from) * f).toInt()
                root.alpha = fromAlpha + (1f - fromAlpha) * f
                relayout()
                invalidateGlassForMove()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    yAnimator = null
                    if (!dragging) { params.y = target; root.alpha = 1f; relayout(); invalidateGlassForMove() }
                    // 落位这一帧再强推一次区域，收尾不会停在半路
                    syncRegions(force = true)
                    runCatching {
                        IslandTapDiag.recordEvent(
                            root.context, "DRAG", "宿主行窗", "HostRowWindow",
                            "回弹落定 窗y=${params.y} baseY=$baseY 挂=$attached 区域重下发=$regionPushes 次"
                        )
                    }
                    regionPushes = 0
                    dragLogged = false
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    /** 回弹动画结束后强制落到落点：防止中途被新快照的补位动画停在半路 */
    fun snapToBase() {
        if (dragging) return
        yAnimator?.cancel()
        yAnimator = null
        params.y = baseY
        // 已经被上滑划走的行：这一帧不能把它按回原位复亮，否则就是「淡完闪一下」
        val exiting = row?.let { HostBigCapsule.isGestureExiting(it) } == true
        if (!exiting) {
            root.alpha = 1f
            row?.let { it.alpha = 1f; it.translationY = 0f }
        }
        relayout()
        invalidateGlassForMove()
        syncRegions(force = true)
    }

    /** 入场：整行从屏幕左边缘外滑入（全屏宽窗口，到位后收窄回胶囊宽） */
    fun enter(delayMs: Long, onEnd: (() -> Unit)? = null) {
        val v = row ?: return
        root.alpha = 1f
        val sw = screenWidthPx()
        val rowW = rowWidth().takeIf { it > 0 } ?: capsuleWidthPx()
        val restLeft = ((sw - rowW) / 2).coerceAtLeast(0)
        // 从真正屏外左边缘起跑：行最终居中在 restLeft，起点右沿要到 -16px 才算完全离开屏幕
        val fromX = -(restLeft + rowW + dp(16)).toFloat()
        // dev-951：负延迟表示「App 那边已经跑过这段了」。以前直接 coerce 成 0，
        // 宿主晚到超过 ENTER_MS 会从屏外重飞一遍（屏上就是到位后又来一次）。
        // 这里按已过时间换算进度续播；已过期直接落位，不再重播入场。
        if (delayMs <= -CapsuleSwipe.ENTER_MS) {
            enterDiag = "已过期直接落位 原延迟=${delayMs}ms"
            v.translationX = 0f
            v.translationY = 0f
            v.alpha = 1f
            anchorColumnToScreen()
            invalidateGlassForMove()
            syncRegions(force = true)
            runCatching { IslandTouchRegion.refresh(root) }
            runCatching {
                IslandTapDiag.recordEvent(
                    root.context, "ENTRY", "宿主大胶囊", "HostRowWindow",
                    "入场已过期直接落位 原延迟=${delayMs}ms"
                )
            }
            onEnd?.invoke()
            return
        }
        val startFraction = if (delayMs < 0L) {
            (-delayMs.toFloat() / CapsuleSwipe.ENTER_MS.toFloat()).coerceIn(0f, 1f)
        } else 0f
        val delay = if (delayMs > 0L) delayMs else 0L
        enterDiag = if (delayMs < 0L) {
            "续播 原延迟=${delayMs}ms 进度=${"%.2f".format(startFraction)}"
        } else if (delayMs > 0L) {
            "延迟=${delayMs}ms"
        } else {
            ""
        }
        narrowDiag = "无收窄（满屏常驻）"
        // 窗口从建窗起就是满屏宽，这里只确保宽度没被意外改小；不再做全屏→胶囊宽收窄
        expandWindowFull()
        // 有延迟时先把行摆到屏外、全透明：rowInX 在 startDelay 里不会写 view，
        // 不这么做那一百多毫秒里行已经站在落点上（alpha=1），看着就是「先出现在终点、再缩回左边飞一遍」。
        // 续播时首帧直接摆到对应进度，不从 0 闪一下。
        v.translationX = fromX * (1f - startFraction)
        v.alpha = if (startFraction > 0f) CapsuleAnimator.enterAlpha(startFraction) else 0f
        beginLive("入场")
        if (delayMs < 0L) {
            runCatching {
                IslandTapDiag.recordEvent(
                    root.context, "ENTRY", "宿主大胶囊", "HostRowWindow",
                    "入场续播 原延迟=${delayMs}ms 起播进度=${"%.2f".format(startFraction)}"
                )
            }
        }
        // 起点这一帧先摆一次：上一局残留的区域不清，入场第一帧就是一块糊在终点
        syncRegions(force = true)
        CapsuleAnimator.rowInX(
            v, fromX, delayMs = delay, startFraction = startFraction
        ) {
            // dev-954：到位后窗口保持满屏宽，不再收窄；触摸区由 IslandTouchRegion 按行矩形跟随
            endLive()
            runCatching { IslandTouchRegion.refresh(root) }
            onEnd?.invoke()
        }.start()
    }

    /** 退场：整行横跨屏幕右出屏外并淡出，结束后摘窗 */
    fun exitRight(delayMs: Long, onEnd: () -> Unit) {
        val v = row
        if (v == null) { onEnd(); return }
        exitToken++
        val tok = exitToken
        exitAnimator?.cancel()
        val sw = screenWidthPx()
        val rowW = rowWidth().takeIf { it > 0 } ?: capsuleWidthPx()
        val restLeft = ((sw - rowW) / 2).coerceAtLeast(0)
        // 行最终左沿在 restLeft，要一直滑到屏幕右边缘外（左沿 ≥ sw + 16）
        val toX = (sw + dp(16) - restLeft).toFloat()
        // 窗口常驻满屏宽，直接行内右出；到位后不缩窗
        expandWindowFull()
        beginLive("右出")
        syncRegions(force = true)
        exitAnimator = CapsuleAnimator.rowSwipeOut(v, toX, onEnd = {
            if (tok == exitToken) {
                endLive()
                runCatching { IslandTouchRegion.refresh(root) }
                onEnd()
            }
        })
        exitAnimator?.startDelay = delayMs.coerceAtLeast(0L)
        exitAnimator?.start()
    }

    /** 原地淡出（exitFade / 横滑口径）：不位移、不右出，结束后摘窗 */
    fun exitFade(onEnd: () -> Unit) {
        startFadeExit(onEnd)
    }

    /** 横滑划走：原地淡出，和上滑同一条 fadeUpRow 曲线（上浮距离 0） */
    fun startFadeExit(onEnd: (() -> Unit)? = null) {
        val v = row ?: run { onEnd?.invoke(); return }
        if (!CapsuleAnimator.ENABLED) {
            v.alpha = 0f
            onEnd?.invoke()
            return
        }
        fadeUpAnimator?.cancel()
        fadeUpNextEnd = null
        beginLive("淡出")
        syncRegions(force = true)
        if (onEnd != null) fadeUpNextEnd = onEnd
        fadeUpAnimator = CapsuleAnimator.fadeUpRow(v, 0f) {
            endLive()
            fadeUpAnimator = null
            val next = fadeUpNextEnd
            fadeUpNextEnd = null
            next?.invoke()
        }
        fadeUpAnimator?.start()
    }

    /** 上滑跟手：本地先起跑（不等 App 那 24ms 的快照），跑完由 [finishGestureExit] 接摘窗 */
    fun startRiseExit(risePx: Float) {
        val v = row ?: return
        if (!CapsuleAnimator.ENABLED) {
            v.translationY = -risePx
            v.alpha = 0f
            return
        }
        fadeUpAnimator?.cancel()
        fadeUpNextEnd = null
        beginLive("上浮")
        syncRegions(force = true)
        fadeUpAnimator = CapsuleAnimator.fadeUpRow(v, risePx) {
            endLive()
            fadeUpAnimator = null
            val next = fadeUpNextEnd
            fadeUpNextEnd = null
            next?.invoke()
        }
        fadeUpAnimator?.start()
    }

    private var fadeUpNextEnd: (() -> Unit)? = null

    /** 手势划走的行：上浮淡出还没播完就收到了新快照，等它淡完再摘，别突然消失 */
    fun finishGestureExit(onEnd: () -> Unit) {
        val v = row
        if (v == null || !CapsuleAnimator.ENABLED) {
            onEnd()
            return
        }
        // 本地那一遍上浮淡出还在跑：让它跑完再摘，绝不再叠第二段（否则就是「走两遍上滑」）
        if (fadeUpAnimator != null) {
            fadeUpNextEnd = onEnd
            return
        }
        if (v.alpha < 0.05f) {
            onEnd()
            return
        }
        startFadeExit(onEnd)
    }

    /**
     * dev-927：这一行退场还没播完，新快照又把它要回来了。
     * 取消旧退场并复位，复用同一扇窗和同一个行 View；不取消的话旧退场的
     * 动画会继续作用在刚挂回新窗的同一个 View 上，看起来就是旧胶囊在屏上飘来飘去。
     */
    fun cancelExit() {
        exitToken++
        exitAnimator?.cancel(); exitAnimator = null
        fadeUpNextEnd = null
        fadeUpAnimator?.cancel(); fadeUpAnimator = null
        yAnimator?.cancel(); yAnimator = null
        liveRegions = false
        livePushes = 0
        root.alpha = 1f
        row?.let {
            it.translationX = 0f
            it.translationY = 0f
            it.alpha = 1f
            it.scaleX = 1f
            it.scaleY = 1f
        }
        // 右出中途被新快照取消复用：行复位后窗口仍保持满屏常驻，重下发区域与触摸区
        syncRegions(force = true)
        runCatching { IslandTouchRegion.refresh(root) }
    }

    /** 行自己淡完后的收尾：摘窗 */
    fun dismiss() {
        // 摘窗前先释放手势暂停：窗口先于 UP 消失时系统不会补 CANCEL，整组计时会永久暂停
        runCatching { HostBigGesture.onPanelDismissed(this) }
        liveRegions = false
        livePushes = 0
        exitToken++
        preDraw?.let { runCatching { root.viewTreeObserver.removeOnPreDrawListener(it) } }
        preDraw = null
        yAnimator?.cancel(); yAnimator = null
        exitAnimator?.cancel(); exitAnimator = null
        fadeUpNextEnd = null
        fadeUpAnimator?.cancel(); fadeUpAnimator = null
        if (attached) {
            runCatching { RowBlurRegions.clearOn(root) }
            runCatching { wm.removeViewImmediate(root) }
        }
        // dev-933：摘窗必须把生效计数退掉，不然收起后在诊断里会一直残留「系统区域=1」，
        // 复用同一扇窗再 attach 时计数也会累计错。
        releaseSystemBlur()
        if (regionsOn) { regionsOn = false }
        lastBlurDiag = "系统区域=关 行窗已摘"
        attached = false
        row = null
        regionSig = ""
    }

    fun isAttached(): Boolean = attached

    private fun relayout() {
        if (!attached) return
        runCatching { wm.updateViewLayout(root, params) }
    }

    /** dev-954：给 settle ACK 透传的短摘要（诊断页 detail 只保留 46 字） */
    fun diagTail(): String =
        "入场=${enterDiag.ifEmpty { "正常" }} 无收窄(满屏常驻) x=${params.x} y=${params.y}"

    /**
     * dev-929：窗纵向移动后必须让行背景重画。
     * updateViewLayout 只挪 Surface，不会重跑 GlassPillDrawable.draw；背景不重画，
     * AGSL 着色器里的 uOffset/坐标还是旧位置的，拖动时胶囊就会失去随位置变化的折射
     *（看起来像「一拽就不折射」）。每帧重画后 posProvider 读到新 params.y，边缘才跟着背景走。
     */
    private var moveInvalidatePosted = false

    private fun invalidateGlassForMove() {
        val v = row ?: return
        // dev-1042：宿主行窗在 Flyme 上 updateViewLayout 后只 invalidate 行 View 时，
        // 行背景的 GlassPillDrawable 仍可能不重录；refreshGlass() 同款补 root.invalidate()，
        // 强制这一帧重新 draw 行背景，AGSL 的 uOffset 才会跟着新 params.y 走。
        // 仅宿主注入行窗，不涉及 App 自绘（API）大胶囊的采样与背景链路。
        v.background?.invalidateSelf()
        v.invalidate()
        root.invalidate()
        lastMoveDiag = "窗y=${params.y} 行顶=${rowTop()} 采=" +
            GlassPillDrawable.bigRowLastDrawPos + "(" + GlassPillDrawable.bigRowLastPosSrc + ")"
        // dev-1043：同一帧 updateViewLayout + invalidate 在 Flyme 上仍可能被 WM transaction
        // 吞掉，下一帧再补一次重画（每帧最多补一次），确保窗口挪动后的第一帧就采新坐标。
        if (!moveInvalidatePosted) {
            moveInvalidatePosted = true
            root.post {
                moveInvalidatePosted = false
                row?.let { rv ->
                    rv.background?.invalidateSelf()
                    rv.invalidate()
                    root.invalidate()
                }
            }
        }
    }

    /** 这一窗第一帧真正画出来时回调一次（还没挂上窗就先登记，挂上后首帧触发） */
    fun onFirstFrame(r: Runnable) {
        val l = object : ViewTreeObserver.OnPreDrawListener {
            var done = false
            override fun onPreDraw(): Boolean {
                if (done) return true
                done = true
                root.viewTreeObserver.removeOnPreDrawListener(this)
                r.run()
                return true
            }
        }
        root.viewTreeObserver.addOnPreDrawListener(l)
        // 已挂上、内容又没变的窗（比如常驻的通话行）这一帧本来不会重画，pre-draw 永远不触发；
        // 登记后主动请求一次重绘，首帧回调才能按时来（05:39 日志 rev=28 等了 719ms 才回执）
        root.invalidate()
    }

    fun postDelayed(r: Runnable, ms: Long) = handler.postDelayed(r, ms)
    fun removeCallbacks(r: Runnable) = handler.removeCallbacks(r)

    // ---------- 手势宿主要实现的几个口（HostBigGesture 调） ----------

    fun isPausedByTouch(): Boolean = pausedByTouch

    /**
     * 暂停看门狗：手指不可能按着一颗胶囊十几秒。宿主快照每次落定都查一遍，
     * 发现「暂停还挂着、但当前没有任何手势」就补一次松手，把整组计时救回来。
     */
    fun resumeIfStaleTouch() {
        if (!pausedByTouch) return
        // 只认「这扇窗上真的还按着」；别被别的窗或已经摘掉的窗遗留的全局 touching 卡死
        if (HostBigGesture.isTouching(this)) return
        val held = android.os.SystemClock.uptimeMillis() - touchPausedAt
        if (touchPausedAt <= 0L || held < 12_000L) return
        IslandTapDiag.recordEvent(
            context, "TIMER", "整组", "HostRowWindow",
            "拖动暂停超时 ${held}ms（漏了 UP），补一次松手"
        )
        resumeGroupByTouch()
    }

    /** 按住开始的时刻：超过 12 秒还挂着「按住」，一定是漏了 UP，看门狗要补一次松手 */
    private var touchPausedAt = 0L

    /** 按下：让 App 的整组计时停表（App 窗在注入模式下碰不到手指，只能由这里代发） */
    fun pauseGroupByTouch() {
        // 不再因为「已经暂停」就跳过：重复的 DOWN 对计时器是幂等的，
        // 但跳过会让上一次漏下的暂停状态永远留着
        pausedByTouch = true
        touchPausedAt = android.os.SystemClock.uptimeMillis()
        CapsuleCountdown.touchDown()
        IslandBridge.capsuleTimer(
            context, IslandBridge.CAPSULE_EVENT_DOWN, IslandPrefs.load(context).messageDwellMs, true
        )
    }

    /** 松手：解除暂停、从零重数（无条件发，重复 UP 对 App 也是幂等的空操作） */
    fun resumeGroupByTouch() {
        pausedByTouch = false
        touchPausedAt = 0L
        val d = IslandPrefs.load(context).messageDwellMs
        CapsuleCountdown.touchUp(d)
        IslandBridge.capsuleTimer(
            context, IslandBridge.CAPSULE_EVENT_UP, d, true, CapsuleCountdown.deadlineFor(d)
        )
    }

    fun gestureRoot(): View = root

    fun applyRowDrag(row: View, dyPx: Int) {
        HostBigCapsule.dragRow(this, row, dyPx)
    }

    fun releaseRowDrag(row: View, spring: Boolean = true) {
        HostBigCapsule.releaseRow(this, row, spring)
    }

    fun markGestureExit(row: View, fadeUp: Boolean) {
        HostBigCapsule.markGestureExit(this, fadeUp)
    }

    // ---------- 磨砂区域：每帧核对一次，行位置/透明度变了才重下 ----------

    private fun watchRegions() {
        if (preDraw != null) return
        val l = ViewTreeObserver.OnPreDrawListener {
            anchorColumnToScreen()
            syncRegions()
            true
        }
        preDraw = l
        root.viewTreeObserver.addOnPreDrawListener(l)
    }

    fun syncRegions(force: Boolean = false) {
        val v = row
        if (v == null) {
            if (force || regionSig.isNotEmpty()) {
                regionSig = ""
                if (regionsOn) { regionsOn = false; RowBlurRegions.clearOn(root) }
            }
            releaseSystemBlur()
            return
        }
        // 窗口位置也算进签名：拖动是整扇窗在动（params.y 每帧变），区域虽是层本地坐标、
        // 数值不变，但 SF 那边窗口几何一改就要重新 apply 才认这组区域 —— 不补这一下，
        // 模糊块会留在起手处、行已经走了，屏上就是拖影。
        val sig = "${v.translationX.toInt()},${v.translationY.toInt()}," +
            "${(v.alpha * 100).toInt()},${(root.alpha * 100).toInt()}," +
            "${v.width}x${v.height},${params.x},${params.y},${params.width},${root.width}"
        if (!force && !liveRegions && sig == regionSig) return
        val a = (v.alpha * root.alpha).coerceIn(0f, 1f)
        // 磨砂总开关/逐行开关还没就绪（宿主进程刚起、配置还在路上）：这里绝不能把签名记死。
        // 记住了就只在「画面属性再变」时才重试，而入场动画一停属性就不再变 ——
        // 21:17 那局就是窗口出现后空了 650ms，落定那一下才突然糊上。
        if (!GlassStyle.enabled(context) || !GlassStyle.rowRegions(context)) {
            if (regionsOn) { regionsOn = false; RowBlurRegions.clearOn(root) }
            if (systemBlurActive) { releaseSystemBlur(); runCatching { if (row != null) applyBackdrop() } }
            lastRegionDiag = "关闭 磨砂关/无逐行区域"
            lastBlurDiag = "系统区域=关 磨砂关/无逐行区域"
            regionSig = ""
            scheduleRegionRetry()
            return
        }
        // 行几乎全透明时本来就不该糊，签名照记（变化少，不必每帧清）
        if (a < 0.02f) {
            if (regionsOn) { regionsOn = false; RowBlurRegions.clearOn(root) }
            releaseSystemBlur()
            lastRegionDiag = "透明暂不糊 a=${"%.2f".format(a)}"
            lastBlurDiag = "系统区域=关 行透明暂不糊"
            regionSig = sig
            return
        }
        regionsOn = true
        regionPushes++
        if (liveRegions) livePushes++
        val r = RowBlurRegions.applyOn(root, listOf(v), regionAlpha = a)
        // 下发改失败（窗还没量出尺寸 / SC 取不到）也留空，自己排下一帧接着试
        if (r.startsWith("已下发")) {
            lastRegionDiag = r.take(90)
            lastBlurDiag = "系统区域=开 行区域=${r.take(42)}"
            setSystemBlurActive(true)
            regionSig = sig
            regionRetry = 0
        } else {
            lastRegionDiag = "失败 ${r.take(90)}"
            lastBlurDiag = "系统区域=关 行区域=${r.take(42)}"
            setSystemBlurActive(false)
            regionSig = ""
            scheduleRegionRetry()
        }
    }

    fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    /**
     * 诊断：这扇行窗的真实几何（窗口 vs 行）。
     *
     * 出现「注入的胶囊和设置不一样高」时先看这一行：
     * 窗高 = 行高 + 上浮余量（拖动要留空间），行的可见高度仍是 58dp。
     */
    fun geo(): String {
        val v = row
        val rise = dp(RISE_DP)
        return "$key 窗y=${params.y} 窗宽=${params.width}(实=${root.width}) 窗高=${params.height}(实=${root.height})" +
            " 行顶=${rowTop()} 行高=${rowHeight()}(实=${v?.height ?: -1})" +
            " 上浮=${rise}px(${RISE_DP}dp) 行宽=${v?.width ?: -1} 列高=${column.height}" +
            " 满屏常驻=${if (params.width == screenWidthPx()) "是" else "否"}"
    }
}
