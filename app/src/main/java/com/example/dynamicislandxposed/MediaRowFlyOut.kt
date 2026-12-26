package com.example.dynamicislandxposed

import android.animation.ValueAnimator
import android.view.View
import android.view.WindowManager

/**
 * 音乐大胶囊单行手势后的行级动画：原地淡出、横向回弹、纵向回弹。
 *
 * 只发起既有 CapsuleAnimator 动画并把回调接回宿主；透明度基准、窗体跟随、
 * 动画时长与曲线均沿用原口径，不改变手势判定或业务状态。
 */
internal class MediaRowFlyOut(private val host: Host) {

    interface Host {
        val params: WindowManager.LayoutParams?
        val root: View?
        val windowBaseAlpha: Float
        var rowFlyAnimator: ValueAnimator?

        fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync?
        fun splitWindowOf(row: View?): CapsuleRowWindow?
        fun layoutX(xDp: Int): Int
        fun restY(yDp: Int): Int
        fun lastSnapshotX(): Int
        fun lastSnapshotY(): Int
        fun resetRow(row: View?)
        fun relayout(view: View?, p: WindowManager.LayoutParams, followSplit: Boolean)
    }

    fun fadeRowOutInPlace(row: View?, then: () -> Unit) {
        host.rowFlyAnimator?.cancel()
        if (row == null) {
            then()
            return
        }
        val sync = host.rowWindowSync(row)
        val splitWin = host.splitWindowOf(row)
        val mainWindowFollowed = sync != null && splitWin == null
        // 透明度接松手那一刻的真实值：
        // ・拆窗行：当前透明度在行自身（行先跟手变淡）或窗上，取 row.alpha；
        // ・独占主窗：跟手淡出压在 params.alpha（已乘 windowBaseAlpha，视频守护时为 30%），
        //   传给 fadeUpRow 前要除掉基准透明度，避免同步契约再乘一次变成 0.3²；
        // ・共窗行：sync 为空，直接取 row.alpha。
        val fromA = when {
            splitWin != null -> row.alpha.coerceIn(0f, 1f)
            mainWindowFollowed -> ((host.params?.alpha ?: host.windowBaseAlpha) /
                host.windowBaseAlpha.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
            else -> row.alpha.coerceIn(0f, 1f)
        }
        host.rowFlyAnimator = CapsuleAnimator.fadeUpRow(
            row, 0f, fromAlpha = fromA, sync = sync
        ) {
            row.visibility = View.GONE
            host.rowFlyAnimator = null
            if (mainWindowFollowed) {
                // 主窗被这行带着挪过：把几何和透明度拉回静止态，
                // 否则后面补位上来的行会落在一枚透明的窗里
                host.params?.let { pp ->
                    pp.x = host.layoutX(host.lastSnapshotX())
                    pp.y = host.restY(host.lastSnapshotY())
                    pp.alpha = host.windowBaseAlpha
                    host.root?.alpha = 1f
                    host.root?.let { r -> runCatching { host.relayout(r, pp, false) } }
                }
            }
            then()
        }
        host.rowFlyAnimator?.start()
    }

    /** 横向没到临界点：这一行回弹到原位并补回透明度（Overshoot，轻弹一下） */
    fun springRowBackX(row: View?) {
        if (row == null) return
        host.rowFlyAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED) {
            row.translationX = 0f
            row.alpha = 1f
            return
        }
        host.rowFlyAnimator = CapsuleAnimator.rowSwipeBack(
            row, sync = host.rowWindowSync(row)
        ) {
            host.rowFlyAnimator = null
        }
        host.rowFlyAnimator?.start()
    }

    /** 纵向没到阈值：和小面板 springPanelBack 同一条 140ms 平滑归位（位移 + 透明度一起回） */
    fun springRowBack(row: View?) {
        if (row == null) return
        row.animate().cancel()
        if (!CapsuleAnimator.ENABLED) {
            host.resetRow(row)
            return
        }
        host.rowFlyAnimator?.cancel()
        host.rowFlyAnimator = CapsuleAnimator.springBackRow(
            row, sync = host.rowWindowSync(row)
        ) { host.rowFlyAnimator = null }
        host.rowFlyAnimator?.start()
    }
}