package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * 所有顶部胶囊共用的动画原语。
 *
 * 以前 `IslandView` / `MediaIslandView` / `StatusBarIsland`
 * 各写一份 ValueAnimator，时长和曲线看着一样，实际改一处漏三处。
 * 这里只负责“怎么动”，不负责窗口业务；业务仍由各 View 决定何时调用。
 */
internal object CapsuleAnimator {

    /** 动画总开关。运行时可变，设置页关掉后所有原语立即到位。 */
    val ENABLED: Boolean get() = CapsuleSwipe.animationsEnabled

    /**
     * 窗体同步回调：行 View 每帧的位移 / 透明度，原样推给它所属的那扇窗。
     * 独占一扇窗的行（拆窗后的音乐行 / 消息行）才挂；共用主窗的行返回 null，
     * 窗体不能跟着某一行飞，否则背景板会和其它行分家。
     */
    fun interface RowWindowSync {
        fun apply(translationX: Float, translationY: Float, alpha: Float)
    }

    /**
     * 入场的统一透明度曲线：**0.18 起步**，不是 0。
     * 以前 0 起步，前 42%（260ms 里的 109ms）几乎全透明 —— 位移做得再大也看不见，
     * 最后一眼的观感就是"凭空淡入"，方向白做。
     * 0.18 → 0.62（30%）→ 0.94（75%）→ 1。
     */
    fun enterAlpha(f: Float): Float = when {
        f < 0.30f -> 0.18f + 0.44f * (f / 0.30f)
        f < 0.75f -> 0.62f + 0.32f * ((f - 0.30f) / 0.45f)
        else -> 0.94f + 0.06f * ((f - 0.75f) / 0.25f)
    }.coerceIn(0f, 1f)

    /**
     * 入场的统一起点：**从窗口左边界外滑进来**（位移 = 自身宽度 + 16dp 余量）。
     * 以前只有 16dp：320dp 宽的胶囊在 260ms 里只挪 16dp ≈ 0.06dp/ms，
     * 再加上起点透明，肉眼基本看不出"左入"。给整条宽度才看得见。
     */
    fun enterFromPx(view: View, gapPx: Float): Float {
        val w = when {
            view.width > 0 -> view.width
            view.measuredWidth > 0 -> view.measuredWidth
            else -> (view.resources.displayMetrics.widthPixels * 0.6f).toInt()
        }
        return -(w.toFloat() + gapPx)
    }

    /** 立即执行，返回一个不会跑帧的 animator，调用方的 start()/cancel() 仍有对象可接 */
    private fun instant(onUpdate: () -> Unit = {}, onEnd: () -> Unit = {}): ValueAnimator {
        onUpdate()
        onEnd()
        return ValueAnimator.ofFloat(0f, 1f).apply { duration = 0L }
    }

    /** 消息胶囊：从停靠圆按窗口宽高展开 */
    fun expandFrame(
        onUpdate: (Float) -> Unit,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) return instant({ onUpdate(1f) }, onEnd)
        return ValueAnimator.ofFloat(0f, 1f).apply {
        duration = CapsuleSwipe.EXPAND_MS
        interpolator = OvershootInterpolator(1.15f)
        addUpdateListener { onUpdate(it.animatedValue as Float) }
        addListener(endListener(onEnd))
        }
    }

    /** 音乐岛：整体缩放展开，内容 30% 后淡入 */
    fun expandScale(
        view: View,
        content: View?,
        startScaleX: Float,
        startScaleY: Float,
        pivotX: Float = view.width / 2f,
        pivotY: Float = 0f,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.pivotX = pivotX
            view.pivotY = pivotY
            view.scaleX = 1f
            view.scaleY = 1f
            view.alpha = 1f
            content?.alpha = 1f
            return instant(onEnd = onEnd)
        }
        view.pivotX = pivotX
        view.pivotY = pivotY
        view.scaleX = startScaleX
        view.scaleY = startScaleY
        view.alpha = 0f
        content?.alpha = 0f
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXPAND_MS
            interpolator = OvershootInterpolator(1.15f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                view.alpha = f.coerceIn(0f, 1f)
                view.scaleX = startScaleX + (1f - startScaleX) * f
                view.scaleY = startScaleY + (1f - startScaleY) * f
                content?.alpha = ((f - 0.30f) / 0.70f).coerceIn(0f, 1f)
            }
            addListener(endListener {
                view.scaleX = 1f
                view.scaleY = 1f
                view.alpha = 1f
                content?.alpha = 1f
                onEnd()
            })
        }
    }

    /**
     * 子弹入场：窗口从左侧屏外横向切入，同时做明显的淡入。
     * 直接移动 WindowManager.LayoutParams.x，避免 view translation 被 Overlay 窗口裁掉。
     */
    fun bulletIn(
        view: View,
        p: WindowManager.LayoutParams,
        fromX: Int,
        toX: Int,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {},
        /**
         * 透明度落到哪一层。玻璃是**窗背景**（`setBackgroundDrawable(windowPill)`），
         * 只淡 view 的话壳会先停在落点、内容后淡进来 —— 屏上就是一层空壳。
         * 传 `windowAlpha = true` 让 p.alpha（整窗，含背景）跟曲线走。
         */
        windowAlpha: Boolean = false,
        /** dev-843：入场帧探针。不为 null 时回报「首帧 / 末帧（取消与否、总帧数）」 */
        onTrace: ((String) -> Unit)? = null
    ): ValueAnimator {
        if (!ENABLED) {
            p.x = toX
            if (windowAlpha) p.alpha = 1f else view.alpha = 1f
            onFrame()
            onTrace?.invoke("开关=关 直接落位 x=$toX")
            return instant(onEnd = onEnd)
        }
        var frames = 0
        var traceCancelled = false
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.ENTER_MS
            interpolator = DecelerateInterpolator(1.55f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                frames++
                if (frames == 1) onTrace?.invoke("首帧 f=${"%.2f".format(f)} x=$fromX→${(fromX + (toX - fromX) * f).toInt()}")
                p.x = (fromX + (toX - fromX) * f).toInt()
                // 0.18 → 0.62（30%）→ 0.94（75%）→ 1，壳和内容同一条曲线
                val a = CapsuleAnimator.enterAlpha(f)
                if (windowAlpha) p.alpha = a else view.alpha = a
                onFrame()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) { traceCancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    onTrace?.invoke("末帧 ${if (traceCancelled) "取消" else "结束"} 帧=$frames x=${p.x}")
                    p.x = toX
                    if (windowAlpha) p.alpha = 1f else view.alpha = 1f
                    onFrame()
                    onEnd()
                }
            })
        }
    }

    /**
     * 右出退场：窗口向右飞出屏幕，同时 1 → 0.7 → 0.16 → 0 淡出。
     * 与入场共用同一套横向位移，让“新从左来、旧往右走”看起来是一条时间线。
     */
    /**
     * 普通 View（不是独立窗）的统一入场：左入 —— 位移从 fromX 到 toX，alpha 走 [enterAlpha]。
     * 注入胶囊（StatusBarIsland）这类画在宿主视图树里的胶囊用它，
     * 免得又手写一份「时长/曲线各写一版」。
     */
    fun viewIn(
        view: View,
        fromX: Float,
        toX: Float = 0f,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.translationX = toX
            view.alpha = 1f
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.ENTER_MS
            interpolator = DecelerateInterpolator(1.55f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX + (toX - fromX) * f
                view.alpha = enterAlpha(f)
            }
            addListener(endListener {
                view.translationX = toX
                view.alpha = 1f
                onEnd()
            })
        }
    }

    /**
     * 普通 View 的统一退场：右出 —— 先位移、后变淡（[exitAlpha] 前 30% 不淡），
     * 和大胶囊/小胶囊同一条口径。
     */
    fun viewOut(
        view: View,
        fromX: Float,
        toX: Float,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.translationX = toX
            view.alpha = 0f
            return instant(onEnd = onEnd)
        }
        val startA = if (view.alpha <= 0.02f) 1f else view.alpha
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXIT_MS
            // 线性时间：默认 AccelDecel 前 1/4 几乎不动，看着像"只淡不动"
            interpolator = null
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX + (toX - fromX) * f
                view.alpha = startA * exitAlpha(f)
            }
            addListener(endListener {
                view.alpha = 0f
                onEnd()
            })
        }
    }

    /**
     * 退场透明度统一曲线：**前 30% 完全不淡**，之后才 1 → 0。
     * 以前是「一有 f 就开始掉」，位移还在起步（前几帧几乎没挪）、颜色已经暗了一截，
     * 观感就是「先闪一下再滑走」。位移和变淡必须错开：先动、后淡。
     */
    fun exitAlpha(f: Float): Float {
        val x = f.coerceIn(0f, 1f)
        if (x <= 0.30f) return 1f
        val g = (x - 0.30f) / 0.70f
        return (1f - g) * (1f - g * 0.35f)
    }

    fun bulletOut(
        view: View,
        p: WindowManager.LayoutParams,
        fromX: Int,
        toX: Int,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            p.x = toX
            view.alpha = 0f
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXIT_MS
            interpolator = AccelerateInterpolator(1.15f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                p.x = (fromX + (toX - fromX) * f).toInt()
                view.alpha = when {
                    f < 0.35f -> 1f - 0.30f * (f / 0.35f)
                    f < 0.72f -> 0.70f - 0.54f * ((f - 0.35f) / 0.37f)
                    else -> 0.16f * (1f - ((f - 0.72f) / 0.28f))
                }.coerceIn(0f, 1f)
                onFrame()
            }
            addListener(endListener {
                p.x = toX
                view.alpha = 0f
                onFrame()
                onEnd()
            })
        }
    }

    /**
     * 单条小胶囊的子弹入场（view 级位移，窗口本身不动）：
     * 从左侧屏外滑到原位，alpha 走 0→0.12→0.72→1，和大胶囊同一条曲线。
     */
    fun rowInX(
        view: View,
        fromX: Float,
        sync: RowWindowSync? = null,
        delayMs: Long = 0L,
        startFraction: Float = 0f,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        val from = startFraction.coerceIn(0f, 1f)
        if (!ENABLED || from >= 1f) {
            view.translationX = 0f
            view.alpha = 1f
            sync?.apply(0f, 0f, 1f)
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(from, 1f).apply {
            startDelay = delayMs
            duration = ((1f - from) * CapsuleSwipe.ENTER_MS).toLong().coerceAtLeast(1L)
            interpolator = DecelerateInterpolator(1.55f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX * (1f - f)
                view.alpha = CapsuleAnimator.enterAlpha(f)
                sync?.apply(view.translationX, view.translationY, view.alpha)
            }
            addListener(endListener {
                view.translationX = 0f
                view.alpha = 1f
                sync?.apply(0f, 0f, 1f)
                onEnd()
            })
        }
    }

    /**
     * 横向划走（统一口径）：从手指带到的位置继续飞出，
     * **透明度接当前值往下走到 0**，不再像 rowOutX 那样从 1 重新开始淡——
     * 否则松手那一刻胶囊会突然「恢复颜色」再消失。
     */
    fun rowSwipeOut(
        view: View,
        toX: Float,
        fromX: Float = view.translationX,
        fromAlpha: Float = view.alpha,
        durationMs: Long = CapsuleSwipe.EXIT_MS,
        sync: RowWindowSync? = null,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.translationX = toX
            view.alpha = 0f
            sync?.apply(toX, view.translationY, 0f)
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateInterpolator(1.15f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX + (toX - fromX) * f
                // 曲线形状不变（1→0.7→0.16→0），整体乘上手指松开时的透明度
                val curve = when {
                    f < 0.35f -> 1f - 0.30f * (f / 0.35f)
                    f < 0.72f -> 0.70f - 0.54f * ((f - 0.35f) / 0.37f)
                    else -> 0.16f * (1f - ((f - 0.72f) / 0.28f))
                }
                view.alpha = (fromAlpha * curve).coerceIn(0f, 1f)
                sync?.apply(view.translationX, view.translationY, view.alpha)
            }
            addListener(endListener {
                view.alpha = 0f
                sync?.apply(view.translationX, view.translationY, 0f)
                onEnd()
            })
        }
    }

    /** 横向没到阈值：回弹回原位，透明度补回 1（轻 Overshoot，不硬跳） */
    fun rowSwipeBack(
        view: View,
        fromX: Float = view.translationX,
        fromAlpha: Float = view.alpha,
        durationMs: Long = CapsuleSwipe.H_SPRING_MS,
        sync: RowWindowSync? = null,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.translationX = 0f
            view.alpha = 1f
            sync?.apply(0f, 0f, 1f)
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX * (1f - f)
                view.alpha = fromAlpha + (1f - fromAlpha) * f.coerceIn(0f, 1f)
                sync?.apply(view.translationX, view.translationY, view.alpha)
            }
            addListener(endListener {
                view.translationX = 0f
                view.alpha = 1f
                sync?.apply(0f, 0f, 1f)
                onEnd()
            })
        }
    }

    /**
     * 单条胶囊横向划出：从「手指带到的位置」继续飞出屏外，alpha 1→0.7→0.16→0。
     * 以前内部固定 `translationX = toX * f`，起点被写死成 0，松手瞬间会先弹回原位再飞，
     * 看起来就是「横滑划走要回弹一下」。fromX 默认取当前 translationX，接着飞。
     */
    fun rowOutX(
        view: View,
        toX: Float,
        fromX: Float = view.translationX,
        durationMs: Long = CapsuleSwipe.EXIT_MS,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.translationX = toX
            view.alpha = 0f
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateInterpolator(1.15f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX + (toX - fromX) * f
                view.alpha = when {
                    f < 0.35f -> 1f - 0.30f * (f / 0.35f)
                    f < 0.72f -> 0.70f - 0.54f * ((f - 0.35f) / 0.37f)
                    else -> 0.16f * (1f - ((f - 0.72f) / 0.28f))
                }.coerceIn(0f, 1f)
            }
            addListener(endListener {
                view.alpha = 0f
                onEnd()
            })
        }
    }

    /** 落点果冻：内容 1 → 1.025 → 0.982 → 1.006 → 1，轻微回弹不裁边 */
    fun jelly(
        content: View,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            content.scaleX = 1f
            content.scaleY = 1f
            return instant(onEnd = onEnd)
        }
        content.pivotX = content.width / 2f
        content.pivotY = content.height / 2f
        val keys = floatArrayOf(0f, 0.22f, 0.50f, 0.76f, 1f)
        val scales = floatArrayOf(1f, 1.025f, 0.982f, 1.006f, 1f)
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.JELLY_MS
            interpolator = DecelerateInterpolator(1.1f)
            addUpdateListener { a ->
                val t = (a.animatedValue as Float).coerceIn(0f, 1f)
                var s = 1f
                for (i in keys.indices) {
                    if (t <= keys[i]) {
                        val prev = if (i == 0) 0f else keys[i - 1]
                        val prevS = if (i == 0) 1f else scales[i - 1]
                        val f = if (i == 0 || keys[i] == prev) 1f else (t - prev) / (keys[i] - prev)
                        s = prevS + (scales[i] - prevS) * f
                        break
                    }
                }
                content.scaleX = s
                content.scaleY = s
            }
            addListener(endListener {
                content.scaleX = 1f
                content.scaleY = 1f
                onEnd()
            })
        }
    }

    /** 回缩：原地纯 alpha 淡出，不缩圆 */
    fun fadeOut(        view: View,
        fromAlpha: Float = view.alpha,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            view.alpha = 0f
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(fromAlpha, 0f).apply {
        duration = CapsuleSwipe.COLLAPSE_MS
        interpolator = AccelerateInterpolator(1.4f)
        addUpdateListener { view.alpha = it.animatedValue as Float }
        addListener(endListener(onEnd))
        }
    }

    /** 上滑收起：向上浮 28dp，同时淡出 */
    fun fadeUp(
        view: View,
        p: WindowManager.LayoutParams,
        fromY: Int,
        toY: Int,
        fromAlpha: Float = view.alpha,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            p.y = toY
            view.alpha = 0f
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.y = (fromY + (toY - fromY) * f).toInt()
                view.alpha = fromAlpha * (1f - f)
                onFrame()
            }
            addListener(endListener(onEnd))
        }
    }

    /** 上滑没到阈值：回弹到原位并恢复 alpha */
    fun springUp(
        view: View,
        p: WindowManager.LayoutParams,
        fromY: Int,
        toY: Int,
        fromAlpha: Float,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            p.y = toY
            view.alpha = 1f
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            // 上滑没到门槛的回弹：140ms Decelerate(1.2)，和 rowSwipeBack/springBackRow 同一口径。
            // 以前这里借的是横滑的 H_SPRING_MS（220ms）而且没设插值器，主窗松手比拆窗行慢一档。
            duration = CapsuleSwipe.SPRING_BACK_MS
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.y = (fromY + (toY - fromY) * f).toInt()
                view.alpha = fromAlpha + (1f - fromAlpha) * f
                onFrame()
            }
            addListener(endListener(onEnd))
        }
    }

    /** 左右滑过阈值：飞出去 0.9 屏宽并淡出 */
    fun flyOutX(
        view: View,
        p: WindowManager.LayoutParams,
        fromX: Int,
        toX: Int,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            p.x = toX
            view.alpha = 0f
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.H_SWIPE_MS
            interpolator = AccelerateInterpolator(1.2f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.x = (fromX + (toX - fromX) * f).toInt()
                view.alpha = 1f - f
                onFrame()
            }
            addListener(endListener(onEnd))
        }
    }

    /** 左右滑没到阈值：回弹 */
    fun springX(
        view: View,
        p: WindowManager.LayoutParams,
        fromX: Int,
        toX: Int,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            p.x = toX
            view.alpha = 1f
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.H_SPRING_MS
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.x = (fromX + (toX - fromX) * f).toInt()
                view.alpha = 1f
                onFrame()
            }
            addListener(endListener(onEnd))
        }
    }

    /** 消息胶囊给音乐岛让位：纵向平移一格 */
    fun shiftY(
        view: View,
        p: WindowManager.LayoutParams,
        fromY: Int,
        toY: Int,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {},
        durationMs: Long = CapsuleSwipe.Y_SHIFT_MS
    ): ValueAnimator {
        if (!ENABLED) {
            p.y = toY
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.y = (fromY + (toY - fromY) * f).toInt()
                onFrame()
            }
            addListener(endListener(onEnd))
        }
    }

    /** 从花朵圆展开成整条胶囊：同时改宽高、x/y */
    fun resizeWindow(
        view: View,
        p: WindowManager.LayoutParams,
        fromW: Int,
        fromH: Int,
        toW: Int,
        toH: Int,
        fromX: Int,
        toX: Int,
        fromY: Int,
        toY: Int,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (!ENABLED) {
            p.width = toW
            p.height = toH
            p.x = toX
            p.y = toY
            (view.background as? android.graphics.drawable.GradientDrawable)?.cornerRadius = p.height / 2f
            onFrame()
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXPAND_MS
            interpolator = OvershootInterpolator(1.15f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.width = (fromW + (toW - fromW) * f).toInt()
                p.height = (fromH + (toH - fromH) * f).toInt()
                p.x = (fromX + (toX - fromX) * f).toInt()
                p.y = (fromY + (toY - fromY) * f).toInt()
                (view.background as? android.graphics.drawable.GradientDrawable)?.cornerRadius = p.height / 2f
                onFrame()
            }
            addListener(endListener(onEnd))
        }
    }

    /**
     * 划走某一行：从「此刻手指带到的位置」继续飞出去并淡出。
     * 以前划走是 resetRow() 先瞬移回原位再收，肉眼就是「松手后弹回原地消失」。
     */
    fun rowFlyOut(
        view: View,
        toX: Float,
        toY: Float,
        durationMs: Long = 210L,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        val fromX = view.translationX
        val fromY = view.translationY
        val fromAlpha = view.alpha
        if (!ENABLED) {
            view.translationX = toX
            view.translationY = toY
            view.alpha = 0f
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = AccelerateInterpolator(1.3f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX + (toX - fromX) * f
                view.translationY = fromY + (toY - fromY) * f
                view.alpha = (fromAlpha * (1f - f)).coerceIn(0f, 1f)
            }
            addListener(endListener { onEnd() })
        }
    }

    /**
     * 单行上划收起：和小面板 [InboxPanelView] 的 fadePanelUp 同一条曲线——
     * 从当前位置再往上浮 28dp 的同时 alpha 线性到 0（230ms），落点不弹回。
     */
    fun fadeUpRow(
        view: View,
        riseDp: Float,
        fromAlpha: Float = view.alpha,
        sync: RowWindowSync? = null,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        val fromY = view.translationY
        if (!ENABLED) {
            view.translationY = fromY - riseDp
            view.alpha = 0f
            sync?.apply(view.translationX, view.translationY, 0f)
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                view.translationY = fromY - riseDp * f
                view.alpha = fromAlpha * (1f - f)
                sync?.apply(view.translationX, view.translationY, view.alpha)
            }
            addListener(endListener {
                sync?.apply(view.translationX, view.translationY, 0f)
                onEnd()
            })
        }
    }

    /**
     * 单行入场（统一口径）：从「自身宽度再往外 gapPx」处切进来，260ms + 同一条 alpha 曲线。
     * 以前大胶囊从 -整屏宽起、小面板从 -胶囊宽起，同样 260ms 一个跑 1080px、一个跑 720px，
     * 观感就是「大胶囊嗖一下、小胶囊慢慢挪」。现在两边都按自身宽度算起跑点。
     */
    fun rowEnter(
        view: View,
        gapPx: Float,
        sync: RowWindowSync? = null,
        delayMs: Long = 0L,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        val w = when {
            view.width > 0 -> view.width
            view.measuredWidth > 0 -> view.measuredWidth
            // 还没量过尺寸（刚 addView 就动画）：用整屏宽兜底，别让起跑点缩成 16dp
            else -> view.resources.displayMetrics.widthPixels
        }
        // 整条从窗口左边界外滑进来；以前 -gap 再按 25% 宽封顶，实际只有 16dp
        val fromX = -(w.toFloat() + gapPx)
        view.translationX = fromX
        view.alpha = 0f
        return rowInX(view, fromX, sync, delayMs, onEnd = onEnd)
    }

    /**
     * 逐行右出（整组收起共用）：rows 自上而下按 stagger 错峰，每行自己跑 EXIT_MS 的右出曲线。
     * 以前大胶囊是「音乐行飞完再飞消息行」串行 460ms，小面板是 70ms 错峰并行，
     * 同一次收起的节奏两边对不上。
     *
     * [syncOf] 给「独占一扇窗」的行用：位移和透明度整份交给窗体，行自身保持不动。
     * 以前只推行的 translationX，窗那层胶囊壳留在原地不跟 —— 观感就是「消息先飞走、
     * 壳后知后觉地留在原位再消失」。交给窗体后壳和内容是一块走的。
     */
    fun rowsOutRight(
        rows: List<View>,
        baseDelayMs: Long,
        toX: Float,
        // 退场步长是 EXIT_STEP_MS（60ms）：以前默认拿入场的 80ms 顶替，主窗多行退场比拆窗行慢一倍
        staggerMs: Long = CapsuleSwipe.EXIT_STEP_MS,
        syncOf: ((View) -> RowWindowSync?)? = null,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        if (rows.isEmpty()) return instant(onEnd = onEnd)
        val syncs = rows.map { row -> syncOf?.invoke(row) }
        if (!ENABLED) {
            rows.forEachIndexed { i, row ->
                val sync = syncs[i]
                if (sync != null) {
                    row.translationX = 0f
                    row.alpha = 1f
                    sync.apply(toX, 0f, 0f)
                } else {
                    row.translationX = toX
                    row.alpha = 0f
                }
            }
            return instant(onEnd = onEnd)
        }
        val total = baseDelayMs + (rows.size - 1).coerceAtLeast(0) * staggerMs + CapsuleSwipe.EXIT_MS
        var cancelled = false
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = null
            addUpdateListener { a ->
                val elapsed = (a.animatedValue as Float) * total
                rows.forEachIndexed { i, row ->
                    val f = ((elapsed - baseDelayMs - i * staggerMs) / CapsuleSwipe.EXIT_MS)
                        .coerceIn(0f, 1f)
                    val alpha = exitAlpha(f)
                    val sync = syncs[i]
                    if (sync != null) {
                        row.translationX = 0f
                        row.alpha = 1f
                        sync.apply(toX * f, 0f, alpha)
                    } else {
                        row.translationX = toX * f
                        row.alpha = alpha
                    }
                }
            }
        }
        var done = false
        anim.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: Animator) {
                if (!cancelled && !done) {
                    done = true
                    onEnd()
                }
            }
        })
        return anim
    }

    /**
     * 单行没到阈值回原位：140ms，位移与透明度一起归零/归满（无 overshoot）。
     * 上划不到 44dp、横滑不到 96dp 都走这条，大胶囊和小胶囊同一套。
     */
    fun springBackRow(
        view: View,
        durationMs: Long = CapsuleSwipe.SPRING_BACK_MS,
        sync: RowWindowSync? = null,
        onEnd: () -> Unit = {}
    ): ValueAnimator {
        val fromX = view.translationX
        val fromY = view.translationY
        val fromAlpha = view.alpha
        if (!ENABLED) {
            view.translationX = 0f
            view.translationY = 0f
            view.alpha = 1f
            sync?.apply(0f, 0f, 1f)
            return instant(onEnd = onEnd)
        }
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                view.translationX = fromX * (1f - f)
                view.translationY = fromY * (1f - f)
                view.alpha = fromAlpha + (1f - fromAlpha) * f
                sync?.apply(view.translationX, view.translationY, view.alpha)
            }
            addListener(endListener {
                view.translationX = 0f
                view.translationY = 0f
                view.alpha = 1f
                sync?.apply(0f, 0f, 1f)
                onEnd()
            })
        }
    }

    private fun endListener(onEnd: () -> Unit) = object : AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: Animator) = onEnd()
    }
}
