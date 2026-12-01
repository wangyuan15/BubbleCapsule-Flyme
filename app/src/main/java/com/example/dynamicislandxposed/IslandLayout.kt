package com.example.dynamicislandxposed

import android.content.Context
import android.content.res.Configuration
import android.view.Surface
import android.view.WindowManager

/**
 * 横竖屏落位口径。
 *
 * 竖屏：完全按设置页里的 x / y 微调走（用户会把它调到状态栏下沿）。
 * 横屏（尤其全屏游戏）：那套竖屏偏移没有参照物，胶囊会掉到画面中间、也不在正中间。
 * 这里统一改成「贴状态栏那条」——水平居中、y = 0，跟系统胶囊在横屏时贴着顶边的表现一致。
 */
object IslandLayout {

    /** 当前是不是横屏：优先看屏幕旋转角，读不到再退回 Configuration */
    fun isLandscape(context: Context): Boolean {
        val rotation = runCatching {
            (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
        }.getOrNull()
        if (rotation != null) {
            return rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        }
        return context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    /** 横屏时忽略竖屏的 Y 微调，直接贴顶边（状态栏那条） */
    fun yDp(context: Context, configured: Int): Int = if (isLandscape(context)) 0 else configured

    /** 状态栏高度（dp），读不到按 28dp */
    fun statusBarDp(context: Context): Int {
        val px = runCatching {
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) context.resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
        return if (px > 0) (px / context.resources.displayMetrics.density).toInt() else 28
    }

    /** 唱片胶囊那条带子：30dp 胶囊 + 4dp 缝，消息胶囊必须让开这么多 */
    private const val MUSIC_BAND_DP = 34

    /**
     * 消息胶囊的横屏落位：不再贴 y = 0。
     * 横屏时状态栏默认不显示，唱片胶囊占着那条带子，消息大胶囊要空开一条状态栏的高度，
     * 落在那条带子下面 —— 既不会盖住唱片盘，也不会顶到画面最上沿。
     */
    fun capsuleYDp(context: Context, configured: Int): Int =
        if (isLandscape(context)) maxOf(statusBarDp(context), MUSIC_BAND_DP) else configured

    /** 横屏时忽略竖屏的 X 微调，回到屏幕正中间 */
    fun xDp(context: Context, configured: Int): Int = if (isLandscape(context)) 0 else configured
}
