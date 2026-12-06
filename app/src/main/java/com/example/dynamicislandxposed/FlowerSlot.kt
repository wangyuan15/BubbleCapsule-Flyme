package com.example.dynamicislandxposed

import android.content.Context
import kotlin.math.roundToInt

/**
 * 花的唯一几何口径 —— 以注入状态的实测参数为准（状态栏带中心 + 48dp 热区 + ±15dp 偏移），
 * App 本地小窗、App 灵动岛窗、宿主注入窗、位置页预览四处都用这一套。
 *
 * 以前每个宿主各写一份：App 侧按「dockYDp = 花顶边」、注入侧按「状态栏带中心 + dockYDp」，
 * 同一个 26dp 花不贴孔时会差出一两个 dp；窗口大小也各不相同（+12dp 透明边 / +30dp 触条）。
 * 统一后：热区最小 48dp、窗口等于热区、花在窗口里居中、贴孔时花心严格对孔心。
 *
 * 一律不吃实况让位——花是一个固定的点，让位只交给胶囊。
 */
internal object FlowerSlot {

    /** 触摸热区下限：和状态栏注入那条口径一致 */
    const val TOUCH_DP = 48

    /** 竖向偏移上限：注入时花必须待在状态栏带子里，只有这一条路收 ±15dp */
    const val OFFSET_Y_DP = 15

    /**
     * 不接管状态栏（花由 App 自己那扇悬浮窗画）时的向下放宽量。
     * 这扇窗不受状态栏容器裁剪，花可以压到状态栏下面去，±15dp 太窄 ——
     * 上沿仍是 -15dp（再往上就出屏了），下沿放到 +60dp。
     */
    const val OFFSET_Y_DOWN_DP = 60

    /** 找不到状态栏高度时的兜底（注入侧原来就用 30dp） */
    private const val BAND_FALLBACK_DP = 30

    /** App 本地小花窗（注入不可用）向下补的触摸带：状态栏窗口盖住的那一段收不到触摸 */
    const val FALLBACK_TOUCH_LOCAL_DP = 12

    /** App 灵动岛窗承载花时的触摸带：窗口更矮，需要更长一截伸到状态栏下面 */
    const val FALLBACK_TOUCH_ISLAND_DP = 30

    /** 花盘直径 = 设置里的滑杆值，四处一致 */
    fun sizePx(context: Context, snap: IslandPrefs.Snapshot): Int =
        dp(context, snap.dockDp.coerceIn(14, 72))

    /** 触摸热区：至少 48dp，花盘不变 */
    fun touchPx(context: Context, snap: IslandPrefs.Snapshot): Int =
        maxOf(sizePx(context, snap), dp(context, TOUCH_DP))

    /** 胶囊形态宽度 = 3.2×高；圆形 = 高 */
    fun visualWidthPx(context: Context, snap: IslandPrefs.Snapshot, pill: Boolean): Int =
        FlowerView.widthPxFor(sizePx(context, snap), pill)

    /** 一扇花窗的完整几何：宽/高/左边/顶边（px，屏幕坐标） */
    data class Box(val w: Int, val h: Int, val left: Int, val top: Int) {
        /** 给 TOP|CENTER_HORIZONTAL 的 WindowManager 用：相对屏幕中线的横向偏移 */
        fun xOffset(screenW: Int): Int = left + w / 2 - screenW / 2
    }

    /**
     * @param extraBelowPx 只在 App 侧兜底时 >0：窗口向下多留一条透明触摸带。
     *   花心仍然落在 `touch` 那一段的中心，和注入侧坐标一致；多出来的高度只用来接触摸。
     * @param injected 宿主注入窗（画在状态栏容器里）传 true：竖向严格收在 ±15dp；
     *   App 自绘窗传 false（默认）：向下放宽到 [OFFSET_Y_DOWN_DP]。
     */
    fun box(
        context: Context,
        snap: IslandPrefs.Snapshot,
        pill: Boolean,
        extraBelowPx: Int = 0,
        injected: Boolean = false
    ): Box {
        val size = sizePx(context, snap)
        val touch = maxOf(size, dp(context, TOUCH_DP))
        val visualW = FlowerView.widthPxFor(size, pill)
        val w = maxOf(visualW, touch)
        val dm = context.resources.displayMetrics
        // 偏移按 0.5dp 精度算：先转浮点再四舍五入到像素，整 dp 只是它的子集
        val offX = dpF(context, snap.dockXDp.coerceIn(-300f, 300f))
        val downMax = if (injected) OFFSET_Y_DP else OFFSET_Y_DOWN_DP
        // 实况让位只归「胶囊」，不归花：花是钉在状态栏带中心那颗，位置由用户在
        // 「胶囊盒」里拖出来的值说了算，不能再被实况条数推着走。
        // （胶囊那边在 MediaIslandView.restY() 里单独加 LiveReserve.px()。）
        val offY = dpF(
            context,
            snap.dockYDp.coerceIn(-OFFSET_Y_DP.toFloat(), downMax.toFloat())
        )
        val hole = holeOf(context, snap)
        val h = touch + extraBelowPx.coerceAtLeast(0)
        return if (hole != null) {
            Box(
                w = w,
                h = h,
                left = hole.centerX - w / 2 + offX,
                top = hole.centerY - touch / 2 + offY
            )
        } else {
            Box(
                w = w,
                h = h,
                left = dm.widthPixels / 2 + offX - w / 2,
                top = (bandPx(context) - touch) / 2 + offY
            )
        }
    }

    /**
     * 盘面（圆 / 胶囊）的上沿 y。
     *
     * 花的四类承载（App 本地小花窗、岛窗承载、位置页预览、宿主注入）窗口高度各不相同
     * （热区、加触条、加兜底条），但盘面都是「在窗口里居中」，所以上沿要单独算出来。
     * 音乐岛收起成那枚盘时也用这个数，保证「花 → 音乐盘」是同一条边、不会跳。
     */
    fun pillTop(context: Context, snap: IslandPrefs.Snapshot, injected: Boolean = false, pill: Boolean = false): Int {
        val size = sizePx(context, snap)
        val touch = maxOf(size, dp(context, TOUCH_DP))
        val g = box(context, snap, pill, 0, injected)
        return g.top + (g.h - size) / 2
    }

    /** 状态栏那条带子的高度（px）：读系统 dimen，读不到按 30dp */
    fun bandPx(context: Context): Int {
        val px = runCatching {
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) context.resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        return if (px > 0) px else dp(context, BAND_FALLBACK_DP)
    }

    /** 竖屏才贴孔；横屏孔位不成立，回到贴状态栏顶边 */
    private fun holeOf(context: Context, snap: IslandPrefs.Snapshot): CutoutHole.Hole? =
        if (snap.flowerInCutout && !IslandLayout.isLandscape(context)) {
            CutoutHole.of(context)
        } else null

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /** 浮点 dp → 像素（四舍五入）：0.5dp 的档位在 2.75 密度下是 1.375px，不能截断 */
    fun dpF(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    /** 偏移值的显示文本：整档不带小数点，半档写成 2.5dp，别出现 2.50 或 2.0 */
    fun labelDp(value: Float): String =
        if (kotlin.math.abs(value - value.roundToInt()) < 0.01f) "${value.roundToInt()}dp"
        else String.format(java.util.Locale.US, "%.1f", value) + "dp"
}
