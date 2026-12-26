package com.example.dynamicislandxposed

import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout

/**
 * 音乐大胶囊的手势命中与行/窗归属判定。
 *
 * 只决定「这一下落在哪一行」以及行动画该把位移/透明度推给拆窗、主窗还是行自身，
 * 不启动动画、不改变手势阈值或业务状态。
 */
internal class MediaRowRouting(private val host: Host) {

    interface Host {
        val callRow: View?
        val callShowing: Boolean
        val musicBlock: View?
        val downloadRow: View?
        val downloadShowing: Boolean
        val messageRow: View?
        val messageShowing: Boolean
        val navRow: View?
        val navShowing: Boolean
        val stack: LinearLayout?
        val params: WindowManager.LayoutParams?
        val root: View?
        val windowBaseAlpha: Float

        fun dp(value: Int): Int
        fun gapDp(): Int
        fun visibleRowList(): List<View>
        fun splitWindowOf(row: View?): CapsuleRowWindow?
        fun resetFollowAlpha()
        fun relayout(view: View?, p: WindowManager.LayoutParams, followSplit: Boolean)
    }

    fun resolveRowAt(rawY: Float): Pair<View?, Int> {
        val rows = ArrayList<Pair<View, Int>>(5)
        host.callRow?.takeIf { host.callShowing }?.let { rows.add(it to MediaIslandView.EXTRA_CALL) }
        host.musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { rows.add(it to MediaIslandView.EXTRA_NONE) }
        host.downloadRow?.takeIf { host.downloadShowing }?.let { rows.add(it to MediaIslandView.EXTRA_DOWNLOAD) }
        host.messageRow?.takeIf { host.messageShowing }?.let { rows.add(it to MediaIslandView.EXTRA_NONE) }
        host.navRow?.takeIf { host.navShowing }?.let { rows.add(it to MediaIslandView.EXTRA_NAV) }
        val st = host.stack ?: return null to MediaIslandView.EXTRA_NONE
        if (rows.isEmpty()) return null to MediaIslandView.EXTRA_NONE
        val loc = IntArray(2)
        st.getLocationOnScreen(loc)
        val rowH = host.dp(MediaIslandView.HEIGHT_DP).toFloat()
        val step = rowH + host.dp(host.gapDp()).toFloat()
        var best: View? = null
        var bestTap = MediaIslandView.EXTRA_NONE
        var bestDist = Float.MAX_VALUE
        rows.forEachIndexed { i, (row, tap) ->
            // 行自己还在做入场/补位位移时把它算进来，但只用 translationY，不用旧 top
            val top = loc[1] + i * step + row.translationY
            val d = when {
                rawY < top -> top - rawY
                rawY > top + rowH -> rawY - (top + rowH)
                else -> 0f
            }
            if (d < bestDist) {
                bestDist = d
                best = row
                bestTap = tap
            }
        }
        // 离得再远（超过一整行）就不算命中：留给窗口拖拽，别硬塞给某一行
        if (best == null || bestDist > rowH) return null to MediaIslandView.EXTRA_NONE
        return best to bestTap
    }

    /**
     * 这一行是否独占主窗（独占时横滑 / 上滑要连窗体一起跟手，否则只平移行内容会留下空背景板）。
     * 消息行在自己的 [CapsuleRowWindow] 里，不走这里。
     */
    fun rowOwnsWindow(row: View?): Boolean {
        row ?: return false
        val mainRows = host.visibleRowList()
        return mainRows.size == 1 && mainRows[0] === row
    }

    /** 这一行是否已经拆进自己的独立窗（不占主窗手势/窗体） */
    fun isSplitRow(row: View?): Boolean = host.splitWindowOf(row) != null

    /**
     * 行级动画的窗体同步：独占窗的行把每帧位移 / 透明度推给所属窗体；
     * 共用主窗的行返回 null，窗体不能跟着某一行飞。
     *
     * 注意这里是**二选一**：位移要么给窗、要么给 View。以前两处都写，
     * 窗移到 base+tx、行在窗里又偏 tx，实际是两倍位移；自绘材质挂在行上之后，
     * 「窗带着行整体走」才是一次干净的位移，行自己的 translation 必须归零。
     */
    fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync? {
        row ?: return null
        val p = host.params ?: return null
        val splitWin = host.splitWindowOf(row)
        if (splitWin != null) {
            return CapsuleAnimator.RowWindowSync { tx, ty, a ->
                row.translationX = 0f
                row.translationY = 0f
                row.alpha = 1f
                host.resetFollowAlpha()
                splitWin.follow(tx, ty, a)
            }
        }
        if (rowOwnsWindow(row)) {
            val baseX = p.x
            val baseY = p.y
            return CapsuleAnimator.RowWindowSync { tx, ty, a ->
                row.translationX = 0f
                row.translationY = 0f
                row.alpha = 1f
                // 跟手阶段根 View 的 alpha 被压低过；同步一旦接管，透明度只由窗口承担，
                // 否则 View 和窗口两层各压一次，第一帧会先暗一截
                host.resetFollowAlpha()
                p.x = (baseX + tx).toInt()
                p.y = (baseY + ty).toInt()
                // 窗自身的静止透明度（横屏视频 30%）要乘进来：直接写 a 会让暗窗在动画第一帧跳亮
                p.alpha = (host.windowBaseAlpha * a).coerceIn(0f, 1f)
                // 音乐行离场动画：消息独立窗不跟着音乐一起上浮淡出
                host.root?.let { runCatching { host.relayout(it, p, followSplit = false) } }
            }
        }
        return null
    }
}