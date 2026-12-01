package com.example.dynamicislandxposed

import android.content.Context

/**
 * 花的唯一落位口径。
 *
 * 花（胶囊盒）在三个地方画：DockBus 自己的小窗、IslandView 收起来的窗口、位置页预览。
 * 以前三处各写一套公式，还都叠了「实况让位」：状态栏实况条数一变（默认 78dp/条），
 * 花就整朵上下跳几百像素，看起来像花自己在乱跑。
 *
 * 现在统一走这里：
 *  · 贴挖孔：花心对孔心，再叠设置里的水平/垂直偏移；
 *  · 不贴孔：直接按设置的位置（横屏贴顶边、居中）；
 *  · 一律不吃实况让位——花是一个固定的点，让位只交给胶囊。
 */
internal object FlowerSlot {

    fun sizePx(context: Context, snap: IslandPrefs.Snapshot): Int =
        dp(context, snap.dockDp.coerceIn(14, 72))

    /** 花窗顶边（px，相对屏幕顶）。窗口比花大一圈时，由调用方再扣 pad */
    fun topPx(context: Context, snap: IslandPrefs.Snapshot, visualPx: Int): Int {
        val hole = holeOf(context, snap)
        return if (hole != null) {
            hole.centerY - visualPx / 2 + dp(context, snap.dockYDp.coerceIn(-120, 300))
        } else {
            dp(context, IslandLayout.yDp(context, snap.dockYDp.coerceIn(-120, 300)))
        }
    }

    /** 窗口 x：TOP|CENTER_HORIZONTAL 下相对屏幕中线的偏移 */
    fun xOffsetPx(context: Context, snap: IslandPrefs.Snapshot): Int {
        val hole = holeOf(context, snap)
        return if (hole != null) {
            hole.centerX - context.resources.displayMetrics.widthPixels / 2 +
                dp(context, snap.dockXDp.coerceIn(-300, 300))
        } else {
            dp(context, IslandLayout.xDp(context, snap.dockXDp.coerceIn(-300, 300)))
        }
    }

    /** 竖屏才贴孔；横屏孔位不成立，回到贴状态栏顶边 */
    private fun holeOf(context: Context, snap: IslandPrefs.Snapshot): CutoutHole.Hole? =
        if (snap.flowerInCutout && !IslandLayout.isLandscape(context)) {
            CutoutHole.of(context)
        } else null

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
