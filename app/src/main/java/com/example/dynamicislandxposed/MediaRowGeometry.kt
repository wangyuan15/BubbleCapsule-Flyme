package com.example.dynamicislandxposed

import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout

/**
 * 音乐大胶囊的行集合与纵向几何计算。
 *
 * 只负责：当前真正可见且未拆窗的行、行间距/堆叠高度、对小面板暴露的可见高度与底边。
 * 不负责窗高动画和拆窗移动；那些仍由 MediaIslandView 的窗口/动画流程驱动。
 */
internal class MediaRowGeometry(private val host: Host) {

    interface Host {
        val callShowing: Boolean
        val callRow: View?
        val musicBlock: View?
        val downloadShowing: Boolean
        val downloadRow: View?
        val messageShowing: Boolean
        val messageRow: View?
        val docked: Boolean
        val params: WindowManager.LayoutParams?

        fun dp(value: Int): Int
        fun hasWindow(): Boolean
        fun panelHeightDp(): Int
        fun splitAttachedRows(): Set<View>
        fun splitBottomPx(): List<Int>
    }

    /** 当前主窗 stack 里真正在显示的行（拆进独立窗的行不计入主窗），顺序：通话 → 音乐 → 下载 → 消息 */
    fun visibleRows(): List<View> {
        val list = ArrayList<View>(4)
        // 一句 "Showing" 不够：行可能已经 GONE、但业务标记还没落（退场那一帧），
        // 只按标记算就会把一条看不见的行也算进窗高 —— 主窗底部就空出一条带状留白。
        host.callRow?.takeIf { host.callShowing && it.visibility == View.VISIBLE }?.let { list.add(it) }
        host.musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { list.add(it) }
        host.downloadRow?.takeIf { host.downloadShowing && it.visibility == View.VISIBLE }?.let { list.add(it) }
        host.messageRow?.takeIf { host.messageShowing && it.visibility == View.VISIBLE }?.let { list.add(it) }
        // 已拆进独立窗的行不占主窗高度，否则主窗会多算一条 58dp，底部留空槽。
        val splitRows = host.splitAttachedRows()
        return list.filter { it !in splitRows }
    }

    /** 行尾缝：统一口径恒为 6dp（与大胶囊/小面板/宿主几何一致） */
    fun gapDp(): Int = CapsuleSwipe.ROW_GAP_DP

    /** n 行 = n×58dp + (n-1)×行尾缝 */
    fun stackHeightDp(): Int {
        val n = visibleRows().size
        return if (n == 0) 0 else n * RowMetrics.ROW_H_DP + (n - 1) * gapDp()
    }

    /** 间距只加在「不是第一行」的行上：中间那行被收掉后，后面的行自动贴上去 */
    fun applyGaps() {
        val rows = visibleRows()
        rows.forEachIndexed { i, v ->
            val lp = v.layoutParams as? LinearLayout.LayoutParams ?: return@forEachIndexed
            val want = if (i == 0) 0 else host.dp(gapDp())
            if (lp.topMargin != want) {
                lp.topMargin = want
                v.requestLayout()
            }
        }
    }

    /** 给 InboxPanelView 的兜底：DockBus 被旧计时清零时，仍用当前在屏窗口的真实高度让位 */
    fun visibleHeightDp(): Int {
        // 退场动画（closing）期间窗口还在屏上飞，仍然要占位：
        // 以前这里直接返回 0，小面板会提前顶上来和飞出的岛重叠。
        if (!host.hasWindow() || host.docked) return 0
        val current = DockBus.bigPanelHeightDp
        // 收批/入场阶段：DockBus 还是上一块面板的旧高度，先按当前真实行数给目标高度。
        // 17:16:52 日志里宿主面板先拿到 58dp（旧值）贴到 y=429，28ms 后才改 122dp/y=604，
        // 就是这里过早返回了旧值。
        if (DockBus.bigCapsuleEnterQueued || DockBus.bigCapsuleEntering) {
            return maxOf(current, host.panelHeightDp())
        }
        if (current > 0) return current
        // 兜底也必须按整块算：拆到独立窗的消息行不在 stackHeightDp 里
        return host.panelHeightDp()
    }

    /** 整块大胶囊（含拆窗行）在屏幕上的实际底边；宿主里小面板靠它让位 */
    fun visibleBottomPx(): Int {
        val p = host.params ?: return 0
        if (!host.hasWindow() || host.docked) return 0
        // 必须按整块面板算：拆到独立窗的消息行不占主窗 stack 高度，
        // 只算 stackHeightDp 会把底边报短，小面板正好压在那条消息行上。
        val targetBottom = p.y + host.dp(host.panelHeightDp())
        // 行退场后的 230ms 里，窗口还停在旧高度，但 panelRows() 已经按“还活着的行”变少：
        // 只报 targetBottom 会让小面板提前上跳（17:56:39 日志里 实测底=934 / 报 758，
        // 小面板先贴到 y=780，等消息行收完再跳到 y=604）。实际窗口底边和拆窗底边取最大，
        // 让面板先留在真实底边，等窗真的收上去再跟着走。
        val actualMainBottom = p.y + p.height
        val actualSplitBottom = host.splitBottomPx()
            .filter { it > 0 }.maxOrNull() ?: Int.MIN_VALUE
        val actualBottom = maxOf(actualMainBottom, actualSplitBottom)
        return maxOf(targetBottom, actualBottom)
    }

    fun musicVisible(): Boolean = host.musicBlock?.visibility == View.VISIBLE
}