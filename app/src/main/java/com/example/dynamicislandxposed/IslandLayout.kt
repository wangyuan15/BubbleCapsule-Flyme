package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import android.view.Window

/**
 * 横竖屏落位口径。
 *
 * 竖屏：完全按设置页里的 x / y 微调走（用户会把它调到状态栏下沿）。
 * 横屏（尤其全屏游戏）：那套竖屏偏移没有参照物，胶囊会掉到画面中间、也不在正中间。
 * 这里统一改成「贴状态栏那条」——水平居中、y = 0，跟系统胶囊在横屏时贴着顶边的表现一致。
 */
object IslandLayout {

    /**
     * 当前是不是横屏。
     *
     * dev-1022：与 [GameGuard.isLandscape] 同一口径（旋转角或资源方向任一为横屏即算横屏）。
     * Flyme 横屏全屏视频里曾出现 `WindowManager.defaultDisplay.rotation` 仍报 0、
     * 资源方向已是横屏的情况：以前这里优先信旋转角并直接 return false，导致横屏落位
     * 退回竖屏 y（落进顶部状态条带里），与守护判定的「横屏」自相矛盾。
     */
    fun isLandscape(context: Context): Boolean = GameGuard.isLandscape(context)

    /** 横屏时忽略竖屏的 Y 微调；由 [capsuleYDp] 统一算到状态栏下方并留出间距 */
    fun yDp(context: Context, configured: Int): Int = if (isLandscape(context)) 0 else configured

    /** 状态栏高度（dp），读不到按 28dp */
    fun statusBarDp(context: Context): Int {
        val px = runCatching {
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) context.resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        return if (px > 0) (px / context.resources.displayMetrics.density).toInt() else 28
    }

    /** 唱片胶囊那条带子：30dp 胶囊 + 4dp 缝，消息胶囊至少让开这么多 */
    private const val MUSIC_BAND_DP = 34

    /** dev-1024：横屏首个胶囊在状态栏/音乐带下方再留的间距 */
    const val LANDSCAPE_TOP_GAP_DP = 12

    /**
     * 横屏胶囊视觉透明度目标。
     * dev-1027 §19.184 起这是应用内绘制层的逻辑 alpha；窗口表面 alpha 提交时保持 1.0。
     * dev-1028 §19.185 按真机观感从 0.30 调到 0.50。
     */
    // dev-1321 §19.480：恢复横屏分层透明（用户选 B：背景 30% / 内容 70%），窗口表面 alpha 恒 1.0
    const val LANDSCAPE_CAPSULE_ALPHA = 0.50f

    /** dev-1321 §19.480：横屏分层透明度——玻璃背景 30%，文字/图标/按钮等内容层 70% */
    const val LANDSCAPE_BACKGROUND_ALPHA = 0.30f
    const val LANDSCAPE_FOREGROUND_ALPHA = 0.70f

    /**
     * 横屏首个胶囊的落位：状态栏/音乐带下方再留 12dp。
     * 以前只给「纯消息行」用 `max(statusBarDp, 34)`，而且 MediaIslandView 还漏乘 density，
     * 实际落在 34px 的状态栏里面，点击会被系统状态栏/花窗截走；现在统一从状态栏下方开始。
     */
    fun capsuleYDp(context: Context, configured: Int): Int =
        if (isLandscape(context)) {
            maxOf(statusBarDp(context), MUSIC_BAND_DP) + LANDSCAPE_TOP_GAP_DP
        } else {
            configured
        }

    /**
     * 当前方向下胶囊的逻辑静止透明度基准。
     * 横屏为 0.50，但调用方不能直接把它提交给 WindowManager；应由窗口承载层转到 View 绘制 alpha。
     */
    fun capsuleAlpha(context: Context): Float =
        if (isLandscape(context)) LANDSCAPE_CAPSULE_ALPHA else 1f

    /**
     * dev-1029 §19.186：把逻辑 alpha（0..场景基准）换算成横屏内容层 alpha。
     * 横屏静止时内容层 0.70；动画进度 / 跟手比例按比例缩放；竖屏保持原逻辑 alpha 不变。
     */
    fun foregroundAlpha(context: Context, logicalAlpha: Float): Float {
        val clamped = logicalAlpha.coerceIn(0f, 1f)
        if (!isLandscape(context)) return clamped
        val base = LANDSCAPE_CAPSULE_ALPHA
        val factor = if (base > 0.001f) (clamped / base).coerceIn(0f, 1f) else 0f
        return LANDSCAPE_FOREGROUND_ALPHA * factor
    }

    /**
     * 横屏玻璃 Drawable 需要再乘的系数：decor 内容层已是 0.70，玻璃层要落到 0.30，
     * 所以背景 Drawable 自身乘 0.30 / 0.70。竖屏为 1，不改原玻璃。
     */
    fun backgroundDrawableScale(context: Context): Float =
        if (isLandscape(context)) LANDSCAPE_BACKGROUND_ALPHA / LANDSCAPE_FOREGROUND_ALPHA else 1f

    fun applyBackgroundScale(view: View?, context: Context) {
        val scale = backgroundDrawableScale(context)
        (view?.background as? GlassPillDrawable)?.setSceneAlphaScale(scale)
    }

    fun applyDrawableScale(d: Drawable?, context: Context) {
        applyDrawableScale(d, backgroundDrawableScale(context))
    }

    fun applyDrawableScale(d: Drawable?, scale: Float) {
        (d as? SceneAlphaScalable)?.setSceneAlphaScale(scale)
    }

    fun applyWindowBackgroundScale(w: Window?, context: Context) {
        runCatching { applyDrawableScale(w?.decorView?.background, context) }
    }

    /** 横屏时忽略竖屏的 X 微调，回到屏幕正中间 */
    fun xDp(context: Context, configured: Int): Int = if (isLandscape(context)) 0 else configured
}


/** dev-1324 §19.483：可乘背景场景透明度的 Drawable（GlassPillDrawable / MediaGlassDrawable 共用） */
internal interface SceneAlphaScalable {
    fun setSceneAlphaScale(scale: Float)
}
