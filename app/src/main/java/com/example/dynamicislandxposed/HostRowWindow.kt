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

    /** 窗根：满屏宽，行在中间，横滑时行可以整条飞出屏外 */
    val root: FrameLayout = FrameLayout(context).apply {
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
    /** 拖动时窗口撑开一次、全程不动窗；行在窗内平移，磨砂按行真实位置每帧重下 */
    private var dragWinOpen = false
    private var dragWinTop = 0
    private var dragWinBottom = 0
    private var dragWinBaseY = 0
    private var dragWinBaseH = 0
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
            params.width = context.resources.displayMetrics.widthPixels
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            // addView 成功就算挂上：isAttachedToWindow 要等第一帧遍历后才为 true，
            // 用它当标志会让紧接着的回执判定成「没有窗在屏」，App 就一直等不到回执。
            attached = runCatching { wm.addView(root, params) }.isSuccess
            watchRegions()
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
            duration = durationMs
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
        beginDragWindow()
        val v = row ?: return
        // 窗一格都不动：行在窗内平移，手指相对窗口的坐标不变，输入不会被打断
        val d = dy.coerceIn(-dragWinTop, dragWinBottom)
        v.translationY = d.toFloat()
        root.alpha = fade
        if (!dragLogged) {
            dragLogged = true
            runCatching {
                IslandTapDiag.recordEvent(
                    root.context, "DRAG", "宿主行窗", "HostRowWindow",
                    "起手 上=$dragWinTop 下=$dragWinBottom 行高=${v.height}" +
                        " 窗高=${params.height}(实=${root.height}) 窗y=${params.y}" +
                        " dy=$dy→$d translation=${v.translationY}"
                )
            }
        }
        // 模糊回头跟内容：按行「此刻的真实位置」重下这一帧的区域。
        // 以前窗口动、区域相对层不变，SF 沿用上一帧的模糊采样，屏幕上就是磨砂拖在文字后面。
        syncRegions(force = true)
    }

    /** 按下时把窗口上下各撑一段余量，内容用 translationY 补回原位（屏幕上看不出） */
    private fun beginDragWindow() {
        if (dragWinOpen) return
        val dm = context.resources.displayMetrics
        val contentH = maxOf(root.height, root.measuredHeight).coerceAtLeast(1)
        val top = minOf(dp(150), params.y).coerceAtLeast(0)
        val bottom = minOf(dm.heightPixels / 2, dm.heightPixels - params.y - contentH).coerceAtLeast(0)
        if (top <= 0 && bottom <= 0) return
        dragWinOpen = true
        dragWinTop = top
        dragWinBottom = bottom
        dragWinBaseY = params.y
        dragWinBaseH = contentH
        params.y = params.y - top
        params.height = contentH + top + bottom
        root.translationY = top.toFloat()
        runCatching { relayout() }
    }

    /** 回弹结束后收窗：早收会裁到还在回弹的行 */
    private fun endDragWindow() {
        if (!dragWinOpen) return
        dragWinOpen = false
        dragWinTop = 0
        dragWinBottom = 0
        root.translationY = 0f
        params.y = dragWinBaseY
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        runCatching { relayout() }
    }

    /** 松手：窗回到落位（和大胶囊同一条 220ms 回弹） */
    fun springBack(onEnd: (() -> Unit)? = null) {
        dragging = false
        val v = row
        val fromTy = v?.translationY ?: 0f
        val fromAlpha = root.alpha
        yAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED || v == null || fromTy == 0f) {
            v?.translationY = 0f
            root.alpha = 1f
            settleDrag()
            onEnd?.invoke()
            return
        }
        yAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.H_SPRING_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                v.translationY = fromTy * (1f - f)
                root.alpha = fromAlpha + (1f - fromAlpha) * f
                syncRegions(force = true)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    yAnimator = null
                    if (!dragging) {
                        v.translationY = 0f
                        root.alpha = 1f
                        settleDrag()
                    }
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    /** 回弹落定：收窗、位置回落位、磨砂按最终位置补一次 */
    private fun settleDrag() {
        endDragWindow()
        params.y = baseY
        runCatching { relayout() }
        syncRegions(force = true)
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
        CapsuleAnimator.rowInX(v, fromX, delayMs = delayMs.coerceAtLeast(0L)) { onEnd?.invoke() }.start()
    }

    /** 退场：整行右出屏外并淡出，结束后摘窗 */
    fun exitRight(delayMs: Long, onEnd: () -> Unit) {
        val v = row ?: return
        exitAnimator?.cancel()
        val toX = (context.resources.displayMetrics.widthPixels + dp(16)).toFloat()
        exitAnimator = CapsuleAnimator.rowSwipeOut(v, toX, onEnd = onEnd)
        exitAnimator?.startDelay = delayMs.coerceAtLeast(0L)
        exitAnimator?.start()
    }

    /** 原地淡出（exitFade 口径） */
    fun exitFade(onEnd: () -> Unit) {
        val v = row ?: return
        exitAnimator?.cancel()
        exitAnimator = CapsuleAnimator.rowSwipeOut(v, v.translationX, onEnd = onEnd).also { it.start() }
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
        fadeUpAnimator = CapsuleAnimator.fadeUpRow(v, risePx) {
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
        // 划走的行不走回弹：窗口还停在撑开状态，必须收回去，否则复用时位置和高度都是错的
        dragWinOpen = false
        dragWinTop = 0
        dragWinBottom = 0
        root.translationY = 0f
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        if (dragWinBaseY > 0) params.y = dragWinBaseY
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
        if (v == null) { if (force || regionSig.isNotEmpty()) { regionSig = ""; RowBlurRegions.clearOn(root) }; return }
        val sig = "${v.translationX.toInt()},${v.translationY.toInt()},${"%.2f".format(v.alpha)},${"%.2f".format(root.alpha)},${v.width},x${v.height}"
        if (!force && sig == regionSig) return
        regionSig = sig
        val a = (v.alpha * root.alpha).coerceIn(0f, 1f)
        if (a < 0.02f || !GlassStyle.enabled(context) || !GlassStyle.rowRegions(context)) {
            // 已经清过一次就不再重复下发：拖动时这里原本每帧一次事务 apply，纯烧主线程
            if (regionSig.isNotEmpty() || force) { regionSig = ""; RowBlurRegions.clearOn(root) }
            return
        }
        RowBlurRegions.applyOn(root, listOf(v), regionAlpha = a)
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
        return "$key 窗y=${params.y} 窗高=${params.height}(实=${root.height})" +
            " 行顶=${rowTop()} 行高=${rowHeight()}(实=${v?.height ?: -1})" +
            " 上浮=${rise}px(${RISE_DP}dp) 行宽=${v?.width ?: -1} 列高=${column.height}"
    }
}
