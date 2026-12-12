package com.example.dynamicislandxposed

import kotlin.math.abs

/**
 * 三种胶囊（消息 / 音乐 / 通话）和收纳面板共用的上划口径。
 * 以前每个文件各写一份 110 / 0.4，改一处就容易只剩一处生效，这里统一成一个来源。
 *
 * 净上滑门槛 = VERTICAL_FADE_DP × UP_DISMISS_RATIO ≈ 44dp：
 * 不到就回弹，到了才淡出收起。
 */
internal object CapsuleSwipe {
    const val VERTICAL_FADE_DP = 110
    const val UP_DISMISS_RATIO = 0.4f

    /** 动画总开关：设置页可以关掉；运行时由配置广播/SharedPreferences 同步到各进程 */
    @Volatile
    var animationsEnabled = true

    @Suppress("unused")
    val ANIMATIONS_ENABLED: Boolean get() = animationsEnabled

    /** 展开 / 回缩：消息胶囊和音乐岛用同一组时长与曲线 */
    const val EXPAND_MS = 260L
    const val COLLAPSE_MS = 230L
    /** 子弹入场横向位移 */
    // 入场时长：位移放大到整条宽度后，260ms 会滑得太急（320dp 的胶囊 ≈ 1.2dp/ms），
    // 拉到 320ms 才看得清"从左边进来"这一段
    const val ENTER_MS = 320L
    /** 右出退场横向位移 */
    const val EXIT_MS = 230L
    /**
     * 整组退场时相邻两颗的起跑间隔。
     *
     * 入场 90ms（[CapsuleEntry.ENTRY_STEP_MS]）、退场 60ms，是刻意不对称的：
     * 入场要「一颗一颗长出来」，退场要「一起收走但仍看得出先后」，60ms 有先后又不拖沓。
     * 退场也按视觉顺序自上而下（顶上一颗先走），和入场方向一致，不再自下而上。
     */
    const val EXIT_STEP_MS = 60L
    /** 大胶囊最后一行开始回缩后，小面板再等这么久才开始回缩（用户口径：60ms） */
    const val PANEL_EXIT_GAP_MS = 60L
    /** 花朵展开（胶囊从中间往两边长） */
    const val FLOWER_REVEAL_MS = 240L

    /** 落点果冻回弹 */
    const val JELLY_MS = 230L
    /** 小胶囊给大胶囊让位 */
    const val Y_SHIFT_MS = 190L

    /** 让位归零（往上回原位）专用：比下移快得多，卡一收就走完 */
    const val Y_BACK_MS = 90L
    /** 让位与大胶囊入场的衔接提前量：面板先动这么久，大胶囊随即起跑，空档压到一两帧 */
    const val ENTER_LEAD_MS = 80L
    /**
     * 下移→左入的闸门（用户定，2026-12-09）：先算小面板让位多久才让出大胶囊那条纵向带，
     * 大胶囊到那个时刻才起跑；面板没显示就不推。面板让位是 Y_SHIFT_MS 的减速曲线，
     * 要走的距离 = 大胶囊整块高，总位移 = 大胶囊高 + 8dp 间距。
     */
    fun yieldClearMs(bigHeightPx: Int): Long {
        val gap = 8 * 2.75
        if (bigHeightPx <= 0) return 0L
        val remain = (gap / (bigHeightPx + gap)).coerceIn(0.01, 1.0)
        val t = 1.0 - Math.pow(remain, 1.0 / 2.5)
        return (Y_SHIFT_MS * t).toLong().coerceAtLeast(ENTER_LEAD_MS)
    }

    /**
     * 整组胶囊的逐一入场/退场节奏：从上到下每颗错开 90ms。
     * 展开时大胶囊在最上面先走，小胶囊列表按同样步长跟上；
     * 收起时按 60ms 步长自上而下依次右出。
     */
    // 逐行错峰的间隔统一由 [CapsuleEntry] 管，这里只做转发，别再各写一份
    const val CASCADE_STAGGER_MS = CapsuleEntry.ROW_STAGGER_MS
    /**
     * 小面板自己的入场三个数（展开、换层共用；API 自绘和宿主是同一段代码，改这里两条一起变）。
     * 原来 90ms 领跑 + 320ms 行程 + 90ms 错峰，4 行要 590ms 才到位，点完花像是「等了一下」。
     */
    const val PANEL_LEAD_MS = 0L
    const val PANEL_ENTER_MS = 210L
    const val PANEL_STAGGER_MS = 35L
    /** 换层时旧列右出的行程：整面板收起仍走 EXIT_MS 230，这里只给「换层」用 */
    const val PANEL_EXIT_MS = 170L
    /** 小胶囊列表比它上面的大胶囊晚这么多久开始，保证「先大后小」 */
    const val CASCADE_LEAD_MS = 90L

    /** 展开后自动回缩的倒计时：默认 3 秒，两边共用同一个配置值 */
    /**
     * 大胶囊默认停留时长：和设置里的「大胶囊停留」默认值同一个数（5 秒）。
     * 以前这里是 3 秒，于是没带 snapshot 的调用点（宿主兜底、旧岛窗）会比 App 侧早 2 秒收。
     */
    const val AUTO_COLLAPSE_MS = 5000L

    /** 左右滑统一口径：跟手淡出参照 160dp、划走临界点 96dp（大小胶囊同一套） */
    const val H_FOLLOW_FADE_DP = 160
    const val H_DISMISS_DP = 96

    /** 左右滑：阈值按胶囊宽比例，夹在 48–120dp */
    const val H_DISMISS_FRACTION = 0.35f
    const val H_DISMISS_MIN_DP = 48
    const val H_DISMISS_MAX_DP = 120
    const val H_SWIPE_MS = 280L
    const val H_SPRING_MS = 220L
    const val H_EXIT_FRACTION = 0.9f

    /** 上划没到阈值 / 横滑没到临界点回原位：统一 140ms 平滑归位，不弹过头 */
    const val SPRING_BACK_MS = 140L

    /** 入场起跑点：从自身宽度再往外这么多，保证是「从屏外切进来」；大小胶囊同一口径 */
    const val ENTER_FROM_GAP_DP = 16

    /** 下划阻尼：只回弹不划走，大胶囊主窗 / 消息独立窗 / 小面板同一套 0.7 */
    const val DOWN_DAMP = 0.7f

    /** 大胶囊行高 / 行距 / 拖动时窗顶留的上浮余量（dp）：App 自绘与宿主注入共用这一处 */
    const val ROW_H_DP = 58
    const val ROW_GAP_DP = 6
    const val ROW_RISE_DP = 28

    /**
     * 竖向拖动时哪些行跟手（唯一口径，App 自绘和宿主注入都读这里）：
     * 上划只有被按住的那一行；下划是被按住的那一行及其下方的行。
     */
    fun rowFollows(touchedIndex: Int, index: Int, dy: Int): Boolean =
        if (dy < 0) index == touchedIndex else index >= touchedIndex

    /** 上滑收起门槛（px）：VERTICAL_FADE_DP × UP_DISMISS_RATIO */
    fun upDismissPx(density: Float): Int =
        (VERTICAL_FADE_DP * UP_DISMISS_RATIO * density).toInt()

    /** 横滑划走临界点（px） */
    fun horizontalDismissPx(density: Float): Int = (H_DISMISS_DP * density).toInt()

    /** 横滑跟手透明度：160dp 参照，最多淡一半 */
    fun horizontalAlpha(density: Float, dx: Float): Float =
        1f - (abs(dx) / (H_FOLLOW_FADE_DP * density)).coerceIn(0f, 1f) * 0.5f

    /** 上滑跟手透明度：110dp 参照，最多淡到 0.1 */
    fun upAlpha(density: Float, dy: Float): Float =
        1f - (-dy / (VERTICAL_FADE_DP * density)).coerceIn(0f, 1f) * 0.9f

    /** 下划跟手位移：0.7 阻尼 */
    fun downOffset(dy: Float): Float = dy * DOWN_DAMP
}
