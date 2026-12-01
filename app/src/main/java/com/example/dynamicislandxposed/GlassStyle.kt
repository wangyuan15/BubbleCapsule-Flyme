package com.example.dynamicislandxposed

import android.content.Context
import android.os.Build

/**
 * 「胶囊磨砂」配置。
 *
 * 早期这一项是把 `FLAG_BLUR_BEHIND` 挂到窗口上，实测在 Flyme 上会糊掉**整屏背景**
 * （窗口矩形 + ROM 直接糊整层），胶囊本身还是那块深色板，观感和预期完全相反。
 * 现在改成自绘磨砂：背景快照见 [GlassSnapshot]，按胶囊形状裁切见 [GlassPillDrawable]，
 * 这里只留开关与强度。
 *
 * 保留旧的 key 名 `window_blur_enabled`，老用户升级后开关状态不丢。
 */
object GlassStyle {

    const val KEY_ENABLED = "window_blur_enabled"
    const val KEY_RADIUS_DP = "window_blur_radius_dp"

    /** 默认模糊强度（映射到快照模糊半径） */
    const val DEFAULT_RADIUS_DP = 24
    const val MAX_RADIUS_DP = 60
    const val MIN_RADIUS_DP = 8

    /** 先渲染后弹出：等背景快照就绪的时限（毫秒）；超时不再等，按纯色兜底弹出 */
    const val READY_WAIT_MS = 300L

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun radiusDp(context: Context): Int =
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_RADIUS_DP, DEFAULT_RADIUS_DP)
            .coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)

    /** 真正能不能画磨砂：开关开着 + 已拿到背景快照 */
    fun drawable(context: Context): Boolean = enabled(context) && GlassSnapshot.ready()

    /** 诊断里的一行状态 */
    fun describe(context: Context): String = when {
        !enabled(context) -> "关"
        GlassSnapshot.unavailable -> "开，但取不到背景（需要 root 截屏），已回退纯色"
        !GlassSnapshot.ready() -> "开，正在取背景"
        else -> "开（强度 ${radiusDp(context)}dp，背景快照 ${if (GlassSnapshot.bitmap != null) "就绪" else "未就绪"}）"
    }
}
