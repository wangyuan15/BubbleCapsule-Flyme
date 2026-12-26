package com.example.dynamicislandxposed

import android.content.Context
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.TextView

/**
 * 音乐大胶囊的行级入场/换字动画：附加行、音乐行、消息行左入与消息文字淡出淡入。
 * 只负责按既有参数起停动画；拆窗整窗入场、窗口高度与布局仍由主类状态机驱动。
 */
internal class MediaRowAnimations(private val host: Host) {

    interface Host {
        val context: Context
        val extraInAnimators: HashMap<View, android.animation.ValueAnimator>
        val musicBlock: View?
        val messageRow: View?
        val messageTitle: TextView?
        val messageSub: TextView?
        var musicRowAnimator: android.animation.ValueAnimator?
        var messageRowAnimator: android.animation.ValueAnimator?

        fun dp(value: Int): Int
        fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync?
        fun splitWindowOf(row: View?): CapsuleRowWindow?
    }

    fun animateExtraRowIn(view: View) {
        if (!CapsuleAnimator.ENABLED) {
            view.translationX = 0f
            view.alpha = 1f
            return
        }
        host.extraInAnimators.remove(view)?.cancel()
        val anim = CapsuleAnimator.rowEnter(
            view, host.dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat()
        ) { host.extraInAnimators.remove(view) }
        host.extraInAnimators[view] = anim
        anim.start()
    }

    fun animateMusicRowIn() {
        val rowView = host.musicBlock ?: return
        host.musicRowAnimator?.cancel()
        host.musicRowAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        // 起跑点 = 自身宽度再往外 16dp，和小面板 animateRowsInFromLeft 同一口径
        host.musicRowAnimator = CapsuleAnimator.rowEnter(
            rowView, host.dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat(),
            sync = host.rowWindowSync(rowView)
        ) {
            host.musicRowAnimator = null
        }
        host.musicRowAnimator?.start()
    }

    /**
     * 消息行新增：整行从左侧滑入 + alpha 0→0.12→0.72→1，时长与大胶囊入场一致，
     * 让「大胶囊新增效果」在窗口已经存在时也看得见。
     */
    fun animateMessageRowIn() {
        val rowView = host.messageRow ?: return
        host.messageRowAnimator?.cancel()
        host.messageRowAnimator = null
        // dev-1009：一行一窗模式下，前面的 reconcileSplitSlots() 已经让这扇 CapsuleRowWindow
        // 自己走 RowMotion.enter（整窗左入 260ms）。这里若再起一次 rowEnter，两个 ValueAnimator
        // 会同时改同一扇窗的 x / alpha（每个 VSYNC 写两遍 WindowManager + 重绘两次玻璃），
        // 而且 90ms 后 rowEnter 的 follow 会把窗拽回起点，表现为「新消息大胶囊入场时掉帧很多」。
        val splitWin = host.splitWindowOf(rowView)
        if (splitWin != null) {
            IslandTapDiag.recordEvent(
                host.context, "ENTRY", "消息行", "MediaIslandView",
                "已有拆窗入场，跳过行级左入（避免双动画抢同一扇窗）"
            )
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        if (!CapsuleAnimator.ENABLED) {
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        // 与大胶囊音乐行同一条入场曲线、同一个起跑点
        host.messageRowAnimator = CapsuleAnimator.rowEnter(
            rowView, host.dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat(),
            delayMs = CapsuleEntry.ENTRY_STEP_MS,
            sync = host.rowWindowSync(rowView)
        ) {
            host.messageRowAnimator = null
        }
        host.messageRowAnimator?.start()
    }

    /**
     * 消息行换字：行本身不动，只把标题/正文短促压暗 → 换字 → 回亮。
     * 连发时用它替代「重新左入」，否则行会被反复拽回左边，看起来一直在闪。
     */
    fun crossFadeMessageTexts(title: String, sub: String) {
        val t = host.messageTitle
        val s = host.messageSub
        if (t == null) return
        if (!CapsuleAnimator.ENABLED) {
            t.text = title
            s?.text = sub
            t.alpha = 1f
            s?.alpha = 1f
            return
        }
        t.animate().cancel()
        s?.animate()?.cancel()
        val out = 90L
        val back = 110L
        t.animate().alpha(0.2f).setDuration(out)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                t.text = title
                s?.text = sub
                t.animate().alpha(1f).setDuration(back).start()
                s?.animate()?.alpha(1f)?.setDuration(back)?.start()
            }.start()
        if (s != null && s !== t) {
            s.animate().alpha(0.2f).setDuration(out)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }
}