package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs

/**
 * 跟手与回弹的唯一出处（统一后端 · 手势层）。
 *
 * 以前同一件事写了三份：
 * - 大胶囊拆窗行：[RowWindowCore] 里自己乘 `baseAlpha × upAlpha/horizontalAlpha`
 * - 大胶囊主窗：`attachSwipeDismiss` 只淡 `root.alpha`（内容层），胶囊壳和磨砂一动不动
 * - 小面板/注入面板：又各写一遍同样的比例，退场曲线还是手写的分段直线
 *
 * 三份一起演化，就出现了「同一颗音乐岛，拆出去能淡、落回主窗不淡」这种。
 * 现在**比例、门槛、回弹**只在这里定义一次，调用方只负责把算好的值写到自己的窗上。
 *
 * 口径（和 [CapsuleSwipe] 同一批常量）：
 * - 上滑跟手：110dp 参照，最多淡到 0.1；门槛 44dp
 * - 横滑跟手：160dp 参照，最多淡到 0.5；门槛 96dp（按宽比例夹在 48–120dp）
 * - 没过门槛回弹：上滑 140ms Decelerate(1.2)，横滑 220ms Overshoot(1.1)
 * - 透明度一律压在**窗口**这一层：只淡内容的话，壳和磨砂会留在屏上
 */
object RowGesture {

    /** 跟手透明度（含 baseAlpha 之前的比例部分，0..1） */
    fun followAlpha(horizontal: Boolean, density: Float, delta: Float): Float =
        if (horizontal) CapsuleSwipe.horizontalAlpha(density, delta)
        else CapsuleSwipe.upAlpha(density, delta)

    fun upReached(density: Float, dy: Float): Boolean =
        -dy >= CapsuleSwipe.upDismissPx(density)

    fun horizontalReached(density: Float, dx: Float): Boolean =
        abs(dx) >= CapsuleSwipe.horizontalDismissPx(density)

    /**
     * 窗级跟手：横滑改 x、上滑改 y，并把 alpha 一起压在窗口上（壳 + 磨砂一起淡）。
     * 改完由调用方提交 `window.attributes = p`。
     */
    fun followWindow(
        p: WindowManager.LayoutParams,
        baseX: Int,
        baseY: Int,
        baseAlpha: Float,
        horizontal: Boolean,
        dx: Float,
        dy: Float,
        density: Float
    ) {
        if (horizontal) {
            p.x = (baseX + dx).toInt()
            p.alpha = (baseAlpha * followAlpha(true, density, dx)).coerceIn(0f, 1f)
        } else {
            // dev-883：上划位移同样套 0.7 阻尼，跟下划一致
            // dev-884：上拽不压窗口 alpha，玻璃/折射全程显示；淡出交给摘窗（Flyme 窗级模糊不跟 alpha 淡）
            p.y = (baseY + CapsuleSwipe.upOffset(dy)).toInt()
            p.alpha = baseAlpha
        }
    }

    fun springDurationMs(horizontal: Boolean): Long =
        if (horizontal) CapsuleSwipe.H_SPRING_MS else CapsuleSwipe.SPRING_BACK_MS

    fun springInterpolator(horizontal: Boolean): Interpolator =
        if (horizontal) OvershootInterpolator(1.1f) else DecelerateInterpolator(1.2f)

    /**
     * 窗级回弹：x / y / alpha 一起回到落点。主窗和拆窗行窗共用这一份。
     *
     * @param onFrame 每帧写回窗口之后调（主窗要 relayout，行窗只要重画行）
     */
    fun springWindow(
        window: Window?,
        p: WindowManager.LayoutParams?,
        toX: Int,
        toY: Int,
        toAlpha: Float,
        horizontal: Boolean,
        onFrame: () -> Unit = {},
        onEnd: () -> Unit = {}
    ): ValueAnimator? {
        if (p == null) {
            onEnd()
            return null
        }
        val fromX = p.x
        val fromY = p.y
        val fromA = p.alpha.coerceIn(0f, 1f)

        fun commit(x: Int, y: Int, a: Float) {
            p.x = x
            p.y = y
            p.alpha = a.coerceIn(0f, 1f)
            runCatching { window?.attributes = p }
            onFrame()
        }

        if (!CapsuleAnimator.ENABLED) {
            commit(toX, toY, toAlpha)
            onEnd()
            return null
        }
        var canceled = false
        return ValueAnimator.ofFloat(0f, 1f).apply {
            duration = springDurationMs(horizontal)
            interpolator = springInterpolator(horizontal)
            addUpdateListener { anim ->
                val f = (anim.animatedValue as Float).coerceIn(0f, 1f)
                commit(
                    (fromX + (toX - fromX) * f).toInt(),
                    (fromY + (toY - fromY) * f).toInt(),
                    fromA + (toAlpha - fromA) * f
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    // 被新的一轮手势顶掉：别再按终点收尾，否则先把窗拍回落点再被拽走
                    if (canceled) {
                        onEnd()
                        return
                    }
                    commit(toX, toY, toAlpha)
                    onEnd()
                }
            })
        }
    }
}