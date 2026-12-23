package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator

/**
 * 行窗动效的唯一出处（统一后端 · 动效层）。
 *
 * 大胶囊的行窗（[RowWindowCore]）和小面板的行窗（`AppRowPanel.RowWindow`）以前各写一份
 * 「左入 / 右出」的曲线：时长、插值器、alpha 曲线、起点余量都靠人工对齐，改一边另一边就悄悄落后。
 * 现在时间轴、曲线、参数只在这里定义一次，两边只负责「把算好的 x / alpha 写到自己的窗上」。
 *
 * 口径（和主窗、小面板同一条时间轴）：
 * - 入场：[CapsuleSwipe.ENTER_MS] = 320ms，每颗错开 [CapsuleEntry.ROW_STAGGER_MS] = 90ms，左入
 * - 退场：[CapsuleSwipe.EXIT_MS] = 230ms，同一拍内每颗错开 [CapsuleSwipe.EXIT_STEP_MS] = 60ms，右出
 * - 起点：落点左移「整窗宽 + 16dp」，保证第一帧完全在屏外
 * - alpha：入场走 [CapsuleAnimator.enterAlpha]（0.12 → 0.72 → 1），退场走 [CapsuleAnimator.exitAlpha]（前 30% 不淡）
 */
object RowMotion {

    /** 入场起点的额外余量（dp）：起点 = 落点 - 窗宽 - 这么宽，第一帧才真正在屏外 */
    const val ENTER_GAP_DP = CapsuleSwipe.ENTER_FROM_GAP_DP

    /**
     * 独立行窗（gravity=TOP|CENTER_HORIZONTAL）的完整屏外起点 x。
     *
     * 以前写的是 `toX - 窗宽 - 16dp`，忘了 CENTER_HORIZONTAL 还会把窗居中到
     * `(屏宽-窗宽)/2`；1080 屏、880 窗时窗口右缘仍停在 52px，入场第一帧 alpha=0.18
     * 会直接在屏幕左缘闪出一条 52px 的玻璃边。必须把居中左偏移一起算进去。
     */
    fun enterStartX(windowWidthPx: Int, screenWidthPx: Int, toX: Int = 0, gapPx: Int): Int {
        val centeredLeft = ((screenWidthPx - windowWidthPx) / 2).coerceAtLeast(0)
        return toX - centeredLeft - windowWidthPx - gapPx
    }

    /** 由 RowMotion 统计出的动画回调帧率（(帧数-1)*1000/实际跨度）；采样不足时返回 "-" */
    fun frameRateText(frames: Int, elapsedMs: Long): String =
        if (frames > 1 && elapsedMs > 0) "%.1f".format((frames - 1) * 1000f / elapsedMs) else "-"

    /**
     * 左入：从 [fromX] 滑到 [toX]，alpha 从 0 走到 [baseAlpha]。
     *
     * @param apply 每帧把算好的 (x, alpha) 写进自己的窗（大胶囊写 window.attributes，小面板写 lp）
     */
    fun enter(
        fromX: Int,
        toX: Int,
        baseAlpha: Float,
        delayMs: Long,
        apply: (x: Int, alpha: Float) -> Unit,
        onEnd: () -> Unit,
        /** dev-1009：入场帧耗时统计（帧数 / 实际跨度 / 最大帧隔 / 是否被取消），用于诊断真机掉帧 */
        onPerf: ((frames: Int, elapsedMs: Long, maxGapMs: Long, canceled: Boolean) -> Unit)? = null
    ): ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        startDelay = delayMs.coerceAtLeast(0L)
        duration = CapsuleSwipe.ENTER_MS.toLong()
        interpolator = DecelerateInterpolator(1.55f)
        var frames = 0
        var firstAt = 0L
        var lastAt = 0L
        var maxGap = 0L
        addUpdateListener { a ->
            val now = android.os.SystemClock.uptimeMillis()
            if (frames == 0) {
                firstAt = now
                lastAt = now
            } else {
                maxGap = maxOf(maxGap, now - lastAt)
                lastAt = now
            }
            frames++
            val f = (a.animatedValue as Float).coerceIn(0f, 1f)
            apply(
                (fromX + (toX - fromX) * f).toInt(),
                (baseAlpha * CapsuleAnimator.enterAlpha(f)).coerceIn(0f, 1f)
            )
        }
        var canceled = false
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                canceled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (onPerf != null && frames > 0) {
                    onPerf(frames, lastAt - firstAt, maxGap, canceled)
                }
                // 被后一条动画打断：别再按终点收尾，否则会先把窗拍到位再被新动画拽走
                if (canceled) return
                // 收尾必须压在终点值上：320ms 里被别处打断过一次也不会停在半路
                apply(toX, baseAlpha)
                onEnd()
            }
        })
    }

    /**
     * 右出：从当前 (x, alpha) 飞到屏右缘并淡到 0。
     *
     * @param fromX   起飞时的 x（能从半路起飞的场景直接传当前值，别传理论落点）
     * @param fromAlpha 起飞时的 alpha
     */
    fun exit(
        fromX: Int,
        fromAlpha: Float,
        toX: Int,
        delayMs: Long,
        apply: (x: Int, alpha: Float) -> Unit,
        onEnd: () -> Unit,
        /** dev-1013：退场帧耗时统计（和入场同一口径，用于诊断真机右出掉帧） */
        onPerf: ((frames: Int, elapsedMs: Long, maxGapMs: Long, canceled: Boolean) -> Unit)? = null
    ): ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        startDelay = delayMs.coerceAtLeast(0L)
        duration = CapsuleSwipe.EXIT_MS.toLong()
        interpolator = null
        var frames = 0
        var firstAt = 0L
        var lastAt = 0L
        var maxGap = 0L
        addUpdateListener { a ->
            val now = android.os.SystemClock.uptimeMillis()
            if (frames == 0) {
                firstAt = now
                lastAt = now
            } else {
                maxGap = maxOf(maxGap, now - lastAt)
                lastAt = now
            }
            frames++
            val f = (a.animatedValue as Float).coerceIn(0f, 1f)
            apply(
                (fromX + (toX - fromX) * f).toInt(),
                (fromAlpha * CapsuleAnimator.exitAlpha(f)).coerceIn(0f, 1f)
            )
        }
        var canceled = false
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: Animator) {
                canceled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (onPerf != null && frames > 0) {
                    onPerf(frames, lastAt - firstAt, maxGap, canceled)
                }
                // 取消（换一条退场 / 被撤销）不回调：调用方本来就不该收到两次「飞完了」
                if (canceled) return
                apply(toX, 0f)
                onEnd()
            }
        })
    }

    /** 入场第 N 颗的延迟：自上而下的 0 / 80 / 160 / 240 */
    fun enterDelay(index: Int): Long =
        (index.coerceAtLeast(0) * CapsuleEntry.ROW_STAGGER_MS).toLong()
}