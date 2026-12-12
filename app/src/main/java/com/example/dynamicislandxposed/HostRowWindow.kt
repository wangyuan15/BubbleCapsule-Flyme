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
            if (HostBigGesture.dispatch(this@HostRowWindow, ev)) return true
            return super.dispatchTouchEvent(ev)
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

    var row: View? = null
        private set
    var key: String = ""
        private set
    /** 这一行的落位（窗顶 y，已扣掉上浮余量），拖动结束后回到这里 */
    var baseY = 0
        private set
    private var attached = false
    private var dragging = false
    private var pausedByTouch = false
    private var yAnimator: android.animation.ValueAnimator? = null
    private var exitAnimator: android.animation.ValueAnimator? = null
    /** 上滑那一遍本地动画（跟手先起跑）：要能被 finishGestureExit 等，不能叠第二段 */
    private var fadeUpAnimator: android.animation.ValueAnimator? = null
    private var fadeUpEnd: (() -> Unit)? = null
    private var preDraw: ViewTreeObserver.OnPreDrawListener? = null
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
            Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ))
        val glassOn = GlassStyle.enabled(context)
        val crossBlur = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled()
        }.getOrElse { false }
        realBlur = glassOn && crossBlur && BlurProbe.state != BlurProbe.BROKEN
    }

    fun realBlurState(): String = "真模糊=$realBlur｜${GlassStyle.hostGlassDiag(context)}"

    /** 把一行挂进这扇窗。row 的高度按 58dp 固定（和单窗时同一口径） */
    fun attach(view: View, key: String, capsuleWidth: Int) {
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
        if (!attached) {
            root.alpha = 1f
            // 窗宽只跟胶囊一样宽，不再铺满屏宽：铺满时整条横带都吃触摸，
            // 横屏（2400 宽 vs 880 胶囊）两侧各有七百多像素点不动下面的游戏按钮。
            // 行飞入/右出会被窗边裁一刀，观感和 App 自绘那条路一致（从胶囊边缘滑进来/出去）。
            params.width = if (capsuleWidth > 0) capsuleWidth else context.resources.displayMetrics.widthPixels
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            // addView 成功就算挂上：isAttachedToWindow 要等第一帧遍历后才为 true，
            // 用它当标志会让紧接着的回执判定成「没有窗在屏」，App 就一直等不到回执。
            attached = runCatching { wm.addView(root, params) }.isSuccess
            watchRegions()
        } else if (capsuleWidth > 0 && params.width != capsuleWidth) {
            // 胶囊宽度跟着设置变（横竖屏切换 / 改宽度）：窗一起改，别让旧窗宽继续吃触摸
            params.width = capsuleWidth
            relayout()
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
        if (attached && params.width != width) {
            params.width = width
            relayout()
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
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    yAnimator = null
                    if (!dragging) { params.y = baseY; relayout() }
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
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    yAnimator = null
                    if (!dragging) { params.y = target; root.alpha = 1f; relayout() }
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
        syncRegions(force = true)
    }

    /** 入场：整行从左边屏外滑入（行位移，窗口不动） */
    fun enter(delayMs: Long, onEnd: (() -> Unit)? = null) {
        val v = row ?: return
        root.alpha = 1f
        val fromX = -(rowWidth() + dp(16)).toFloat()
        // 有延迟时先把行摆到屏外、全透明：rowInX 在 startDelay 里不会写 view，
        // 不这么做那一百多毫秒里行已经站在落点上（alpha=1），看着就是「先出现在终点、再缩回左边飞一遍」。
        v.translationX = fromX
        v.alpha = 0f
        beginLive("入场")
        // 起点这一帧先摆一次：上一局残留的区域不清，入场第一帧就是一块糊在终点
        syncRegions(force = true)
        CapsuleAnimator.rowInX(v, fromX, delayMs = delayMs.coerceAtLeast(0L)) {
            endLive()
            onEnd?.invoke()
        }.start()
    }

    /** 退场：整行右出屏外并淡出，结束后摘窗 */
    fun exitRight(delayMs: Long, onEnd: () -> Unit) {
        val v = row ?: return
        exitAnimator?.cancel()
        // 窗只有胶囊宽：右出到窗右沿外就够，按屏宽算等于立刻被裁掉、看不出滑动
        val toX = (params.width + dp(16)).toFloat()
        beginLive("右出")
        syncRegions(force = true)
        exitAnimator = CapsuleAnimator.rowSwipeOut(v, toX, onEnd = { endLive(); onEnd() })
        exitAnimator?.startDelay = delayMs.coerceAtLeast(0L)
        exitAnimator?.start()
    }

    /** 原地淡出（exitFade 口径） */
    fun exitFade(onEnd: () -> Unit) {
        val v = row ?: return
        exitAnimator?.cancel()
        beginLive("淡出")
        syncRegions(force = true)
        exitAnimator = CapsuleAnimator.rowSwipeOut(v, v.translationX, onEnd = { endLive(); onEnd() }).also { it.start() }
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
        exitAnimator?.cancel()
        exitAnimator = CapsuleAnimator.rowSwipeOut(v, v.translationX, durationMs = CapsuleSwipe.COLLAPSE_MS, onEnd = onEnd)
        exitAnimator?.start()
    }

    /** 行自己淡完后的收尾：摘窗 */
    fun dismiss() {
        liveRegions = false
        livePushes = 0
        preDraw?.let { runCatching { root.viewTreeObserver.removeOnPreDrawListener(it) } }
        preDraw = null
        yAnimator?.cancel(); yAnimator = null
        exitAnimator?.cancel(); exitAnimator = null
        fadeUpAnimator?.cancel(); fadeUpAnimator = null
        fadeUpNextEnd = null
        if (attached) runCatching { wm.removeViewImmediate(root) }
        attached = false
        row = null
        regionSig = ""
    }

    fun isAttached(): Boolean = attached

    private fun relayout() {
        if (!attached) return
        runCatching { wm.updateViewLayout(root, params) }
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
        if (HostBigGesture.isTouching()) return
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
            return
        }
        // 窗口位置也算进签名：拖动是整扇窗在动（params.y 每帧变），区域虽是层本地坐标、
        // 数值不变，但 SF 那边窗口几何一改就要重新 apply 才认这组区域 —— 不补这一下，
        // 模糊块会留在起手处、行已经走了，屏上就是拖影。
        val sig = "${v.translationX.toInt()},${v.translationY.toInt()}," +
            "${(v.alpha * 100).toInt()},${(root.alpha * 100).toInt()}," +
            "${v.width}x${v.height},${params.x},${params.y}"
        if (!force && !liveRegions && sig == regionSig) return
        val a = (v.alpha * root.alpha).coerceIn(0f, 1f)
        // 磨砂总开关/逐行开关还没就绪（宿主进程刚起、配置还在路上）：这里绝不能把签名记死。
        // 记住了就只在「画面属性再变」时才重试，而入场动画一停属性就不再变 ——
        // 21:17 那局就是窗口出现后空了 650ms，落定那一下才突然糊上。
        if (!GlassStyle.enabled(context) || !GlassStyle.rowRegions(context)) {
            if (regionsOn) { regionsOn = false; RowBlurRegions.clearOn(root) }
            regionSig = ""
            scheduleRegionRetry()
            return
        }
        // 行几乎全透明时本来就不该糊，签名照记（变化少，不必每帧清）
        if (a < 0.02f) {
            if (regionsOn) { regionsOn = false; RowBlurRegions.clearOn(root) }
            regionSig = sig
            return
        }
        regionsOn = true
        regionPushes++
        if (liveRegions) livePushes++
        val r = RowBlurRegions.applyOn(root, listOf(v), regionAlpha = a)
        // 下发改失败（窗还没量出尺寸 / SC 取不到）也留空，自己排下一帧接着试
        if (r.startsWith("已下发")) {
            regionSig = sig
            regionRetry = 0
        } else {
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
            " 上浮=${rise}px(${RISE_DP}dp) 行宽=${v?.width ?: -1} 列高=${column.height}"
    }
}
