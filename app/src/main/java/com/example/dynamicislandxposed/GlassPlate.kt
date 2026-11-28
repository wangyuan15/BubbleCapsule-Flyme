package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * 圆形「毛玻璃」底盘。
 *
 * 以前花盘是纯黑 `#0A0A0C`，贴在壁纸/图标列表上像一块黑胶布。
 * 现在改成半透明的浅色盘：三层竖向渐变（上亮下暗）+ 一圈 1dp 的高光描边，
 * 模仿 Flyme 列表里那种「白色磨砂 + 细亮边」的观感。
 *
 * 说明：悬浮窗做不了真正的背景模糊（Android 的 blur-behind 只对同任务窗口生效），
 * 所以这是「毛玻璃观感」而不是真模糊：透出底下的东西，但不会被模糊。
 */
object GlassPlate {

    /** 底色：偏冷的白，和 Flyme 列表选中态同一路子 */
    private const val TOP = 0x99FFFFFF.toInt()      // 60% 白
    private const val MID = 0x73DCE4EE.toInt()      // 45% 冷白
    private const val BOTTOM = 0x66C9D4E2.toInt()   // 40% 冷灰蓝
    /** 描边：上缘更亮，模拟玻璃棱边 */
    private const val STROKE = 0x99FFFFFF.toInt()

    fun round(context: Context): GradientDrawable {
        val d = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(TOP, MID, BOTTOM)
        )
        d.shape = GradientDrawable.OVAL
        d.setStroke(dp(context, 1), STROKE)
        return d
    }

    /** 角标小圆：浅色盘上用白底 + 深字 */
    val hubColor: Int = 0xE6FFFFFF.toInt()
    val hubRimColor: Int = 0x26000000
    val badgeTextColor: Int = Color.parseColor("#1A1C22")

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()
}
