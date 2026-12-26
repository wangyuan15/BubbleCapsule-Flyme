package com.example.dynamicislandxposed

import android.app.Dialog
import android.view.View
import android.view.WindowManager

/**
 * 音乐大胶囊整窗手势的跟手透明度复位与回弹动画。
 *
 * 只负责按既有参数起 RowGesture 回弹、把窗体 x/y/alpha 落回拖拽起点；
 * 触发条件、跟手状态和手势判定仍由 MediaIslandView 的手势分发器决定。
 */
internal class MediaWindowSpring(private val host: Host) {

    interface Host {
        val root: View?
        val dialog: Dialog?
        val params: WindowManager.LayoutParams?
        val windowBaseAlpha: Float
        val pendingReflow: Boolean
        val lastSnapshot: IslandPrefs.Snapshot
        var animator: android.animation.ValueAnimator?

        fun restY(yDp: Int): Int
        fun relayout(view: View?, p: WindowManager.LayoutParams)
    }

    fun springWindowBack(p: WindowManager.LayoutParams, v: View, toY: Int) {
        host.animator?.cancel()
        // 拖拽期间实况条数变了：回弹直接落到新落位，别先回旧位再挪一次
        val targetY = if (host.pendingReflow) host.restY(host.lastSnapshot.yDp) else toY
        resetFollowAlpha()
        host.animator = RowGesture.springWindow(
            window = host.dialog?.window,
            p = p,
            toX = p.x,
            toY = targetY,
            toAlpha = host.windowBaseAlpha,
            horizontal = false,
            onFrame = { runCatching { host.relayout(v, p) } }
        )
        host.animator?.start()
    }

    /**
     * 跟手淡出可能同时压过内容层和窗口层（老路径只压前者）：复位必须两层一起回，
     * 只回一层就留下「淡到一半回不去」。
     */
    fun resetFollowAlpha() {
        host.root?.alpha = 1f
        host.params?.let { if (it.alpha != host.windowBaseAlpha) it.alpha = host.windowBaseAlpha }
    }

    /** 独占窗体手势没到临界点：把窗体 x/y、透明度一次性落回拖拽起点 */
    fun resetWindowFollow(v: View?, p: WindowManager.LayoutParams, toX: Int, toY: Int) {
        if (p.x != toX) p.x = toX
        if (p.y != toY) p.y = toY
        // 跟手阶段窗口 alpha 可能被同步压过，回弹要连同透明度一起回到基准，否则会偏灰
        p.alpha = host.windowBaseAlpha
        v?.translationX = 0f
        v?.translationY = 0f
        v?.alpha = 1f
        runCatching { host.relayout(v, p) }
    }

    /**
     * 独占窗体没到临界点：窗带着行一起平滑回到拖拽起点（x / y / 透明度同时收）。
     *
     * 不能走 springRowBack：那条路把位移记在行上、窗口固定 base，
     * 而跟手阶段位移全在窗口上（行 translation 已归零），回弹会被算成「窗留在半空」，
     * 再被 resetWindowFollow 硬拉一次，观感就是卡在半路。
     */
    fun springWindowFollowBack(
        p: WindowManager.LayoutParams,
        v: View,
        toX: Int,
        toY: Int,
        horizontal: Boolean = true
    ) {
        host.animator?.cancel()
        resetFollowAlpha()
        host.animator = RowGesture.springWindow(
            window = host.dialog?.window,
            p = p,
            toX = toX,
            toY = toY,
            toAlpha = host.windowBaseAlpha,
            horizontal = horizontal,
            onFrame = { runCatching { host.relayout(v, p) } }
        )
        host.animator?.start()
    }
}