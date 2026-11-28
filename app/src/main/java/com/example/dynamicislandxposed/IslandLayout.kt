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

    /** 横屏时忽略竖屏的 X 微调，回到屏幕正中间 */
    fun xDp(context: Context, configured: Int): Int = if (isLandscape(context)) 0 else configured
}
