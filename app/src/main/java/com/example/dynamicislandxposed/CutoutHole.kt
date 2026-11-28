package com.example.dynamicislandxposed

import android.content.Context
import android.os.Build
import android.view.WindowManager

/**
 * 摄像头挖孔的几何位置。抓不到挖孔信息时返回 null，调用方就退回用户设定的 dock 位置。
 *
 * Meizu 20 Pro 是居中单孔，`DisplayCutout.boundingRects` 里会有一条 90×90 左右的小矩形；
 * 花按这个矩形居中、按孔宽缩放，就能整颗落在孔里，看起来像状态栏自带的一部分。
 */
internal object CutoutHole {

    data class Hole(val centerX: Int, val centerY: Int, val sizePx: Int)

    fun of(context: Context): Hole? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return null
        val cut = runCatching { wm.currentWindowMetrics.windowInsets.displayCutout }.getOrNull()
            ?: return null
        val rects = cut.boundingRects.orEmpty()
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        val rect = rects
            .filter { it.width() > 0 && it.height() > 0 && it.top < screenH / 4 }
            .minByOrNull { kotlin.math.abs(it.centerX() - screenW / 2) }
            ?: return null
        val density = context.resources.displayMetrics.density
        val size = rect.width().coerceIn((density * 26).toInt(), (density * 56).toInt())
        return Hole(rect.centerX(), rect.centerY(), size)
    }
}
