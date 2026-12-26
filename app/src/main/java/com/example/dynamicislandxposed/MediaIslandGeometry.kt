package com.example.dynamicislandxposed

import android.content.Context
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * 音乐大胶囊的屏幕落位与宽度几何计算。
 *
 * 从 [MediaIslandView] 抽出的纯尺寸/坐标口径：状态栏高度、安全 y、横竖屏落位、
 * 实况让位与花对齐、窗口宽度、目标宽度和 stack 宽度。不建窗、不动画、不改状态。
 */
internal class MediaIslandGeometry(private val host: Host) {

    interface Host {
        val context: Context
        val stack: LinearLayout?
        val lastSnapshot: IslandPrefs.Snapshot
        val messageShowing: Boolean

        fun musicRowVisible(): Boolean
        fun panelRowsEmpty(): Boolean
    }

    fun dp(value: Int): Int = (value * host.context.resources.displayMetrics.density).toInt()

    fun statusBarHeightPx(): Int {
        val resId = host.context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (resId > 0) runCatching { host.context.resources.getDimensionPixelSize(resId) }.getOrDefault(0) else 0
        return if (px > 0) px else dp(32)
    }

    /** 位置按用户设置走，允许贴到状态栏甚至更上面（2038 + NO_LIMITS 在目标机上能画上去） */
    fun safeY(requestedDp: Int): Int = dp(requestedDp.coerceIn(-60, 400))

    /** 落位：竖屏按设置微调，横屏一律贴状态栏顶边、水平居中 */
    fun layoutY(yDp: Int): Int = safeY(IslandLayout.yDp(host.context, yDp))

    fun layoutX(xDp: Int): Int = dp(IslandLayout.xDp(host.context, xDp))

    fun screenW(): Int = host.context.resources.displayMetrics.widthPixels

    /**
     * 窗口宽度 = 胶囊宽度 + 两侧各 12dp，**不再铺满屏宽**。
     *
     * 以前铺满屏宽是为了让行从侧面飞入不被 surface 裁掉，代价是整条横带都吃触摸：
     * 横屏游戏里胶囊两侧点不动下面的按钮（用户反复反馈的那块死区），
     * 指望 `setTouchableRegion` / 内部 insets 把可点区域收回来，实测都不进输入路由。
     * 现在窗口本身就窄，两侧根本不属于这扇窗 —— 触摸天然透给下面，
     * 行飞入时被窗口左/右边缘裁一刀，观感就是「从胶囊边缘滑进来」，不影响结果。
     * 宽度只跟设置里的胶囊宽度走，不随消息条数/文字长度变，所以不会有改窗宽导致的抖动。
     */
    fun windowWidth(snap: IslandPrefs.Snapshot): Int = targetWidth(snap) + dp(MediaIslandView.WIN_PAD_DP)

    fun slackPx(): Int = dp(MediaIslandView.SLACK_DP)

    /** 可见胶囊宽度收在内层 stack 上；窗口本身铺满屏宽，行横向飞出不被 surface 裁住 */
    fun applyStackWidth(snap: IslandPrefs.Snapshot) {
        val st = host.stack ?: return
        val lp = st.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.width = targetWidth(snap)
        st.layoutParams = lp
    }

    /** 落位 y：设置的 y + 实况占位（状态栏那条实况胶囊会把我们的胶囊压住，整体往下让） */
    fun restY(yDp: Int): Int {
        // dev-1024：横屏下所有首个胶囊（含纯音乐）都从状态栏/音乐带下方 12dp 开始，
        // 不再贴 y=0（否则音乐盘整块落在状态栏和花窗热区里，点击收不到）。
        // 注意 capsuleYDp 返回 dp，这里必须乘 density 才是窗口 px；旧代码漏乘，34dp 被当成 34px。
        val context = host.context
        val reserve = LiveReserve.px(context)
        if (IslandLayout.isLandscape(context)) {
            val base = dp(IslandLayout.capsuleYDp(context, yDp))
            return if (reserve > 0) base + reserve + dp(8) else base
        }
        // 只有音乐行、没有消息行时，这枚盘就是「花」的那一枚（只是宽成 3.2×）。
        // 它的上沿必须和花对齐 —— 以前这里用「胶囊」页的 yDp（默认 8dp）+ 实况让位，
        // 花用的是「胶囊盒」口径（状态栏带中心 + 垂直偏移），同一枚盘换承载就上下跳 15dp：
        // 有消息时由花画（贴状态栏带），放歌时由音乐岛画（掉到带子下面）。
        if (host.musicRowVisible() && !host.messageShowing && host.panelRowsEmpty()) {
            val snap = host.lastSnapshot
            // 上沿跟花对齐（同一枚盘换承载不跳），但**让位仍归胶囊**：
            // 状态栏那条实况胶囊会把这枚盘压住，这里自己往下让，不去动花。
            return FlowerSlot.pillTop(context, snap) + reserve
        }
        val base = layoutY(yDp)
        // 让位时必须补上状态栏上浮余量，否则永远差一截贴不齐：
        // 无障碍给的 extra 是从基线（84px）算到卡片底边的距离，
        // 而胶囊的落位基准是 base - slack（84 - 22 = 62）。
        // 12-11 10:26 实测：卡片底 299、extra 215，直接让 215 之后胶囊顶只到 278，
        // 还是压在卡片下面 21px（窗口表里那扇 [0,278][1080,514] 就是它）。
        // 让位时改成 base + px + 8dp：84 + 215 + 22 = 321，刚好落在卡片底边下 22px。
        return if (reserve > 0) {
            base + reserve + dp(8)
        } else {
            base - slackPx()
        }
    }

    fun targetWidth(snapshot: IslandPrefs.Snapshot): Int {
        val screenWidth = host.context.resources.displayMetrics.widthPixels
        return (screenWidth * (snapshot.widthPercent.coerceIn(60, 100) / 100f))
            .toInt()
            .coerceAtMost(dp(MediaIslandView.MAX_CAPSULE_DP))
    }
}