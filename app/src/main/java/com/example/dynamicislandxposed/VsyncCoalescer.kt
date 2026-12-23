package com.example.dynamicislandxposed

import android.os.SystemClock
import android.view.Choreographer

/**
 * dev-1007：拖动跟手按屏幕 VSYNC 合并。
 *
 * 高采样率触控屏一帧内会来多个 ACTION_MOVE；每个触点都同步写 WindowManager
 * 属性会在一帧里排多次 relayout，叠加多行玻璃重绘就容易掉帧。这里只保留最新一次
 * 待执行动作，每帧最多提交一次；松手前 flush() 保证动画从最后位置起跑。
 */
internal class VsyncCoalescer {

    private val choreographer = Choreographer.getInstance()
    private var pending: (() -> Unit)? = null
    private var posted = false

    /** 诊断：schedule 收到的原始更新次数 / 真正提交的帧数 / 连续帧最大间隔 */
    var scheduledCount = 0
        private set
    var appliedCount = 0
        private set
    var maxIntervalMs = 0L
        private set
    private var lastApplyAt = 0L

    private val frameCallback = Choreographer.FrameCallback {
        runPending()
    }

    fun schedule(action: () -> Unit) {
        scheduledCount++
        pending = action
        if (!posted) {
            posted = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    /** 立即提交最新待执行动作（手势结束/回弹起跑前用），并撤掉已排的帧回调。 */
    fun flush() {
        if (!posted && pending == null) return
        if (posted) {
            choreographer.removeFrameCallback(frameCallback)
            posted = false
        }
        runPending()
    }

    /** 丢弃未提交动作（新一轮手势按下/窗收起时用）。 */
    fun cancel() {
        if (posted) {
            choreographer.removeFrameCallback(frameCallback)
            posted = false
        }
        pending = null
    }

    fun resetStats() {
        scheduledCount = 0
        appliedCount = 0
        maxIntervalMs = 0L
        lastApplyAt = 0L
    }

    private fun runPending() {
        posted = false
        val action = pending ?: return
        pending = null
        val now = SystemClock.uptimeMillis()
        if (lastApplyAt > 0L) {
            val gap = now - lastApplyAt
            // 手指中途停住再动会有长空档，不计入连续帧最大间隔
            if (gap in 1L..200L && gap > maxIntervalMs) maxIntervalMs = gap
        }
        lastApplyAt = now
        appliedCount++
        action.invoke()
    }
}