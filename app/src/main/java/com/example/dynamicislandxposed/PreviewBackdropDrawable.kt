package com.example.dynamicislandxposed

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 位置页的「壁纸样张」底板（dev-723）。
 *
 * 预览胶囊是真实悬浮窗，浮在设置页上；页面原本是纯白，30% 黑的暗玻璃压上去就是一块灰，
 * 四档玻璃都没有背景可透，用户看不出任何差别。这里在页面顶部铺一条带色调的渐变带
 * （下沿淡回原底色），预览胶囊压上去才有东西可透，四档的浓淡/高光/乳白才看得见。
 */
class PreviewBackdropDrawable : Drawable() {

    private val base = Paint().apply { color = 0xFFF4F5F9.toInt() }
    private val band = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        canvas.drawRect(b, base)

        val bandH = b.height() * 0.30f
        band.shader = LinearGradient(
            0f, b.top.toFloat(), 0f, b.top + bandH,
            intArrayOf(
                0xFF7FA6CD.toInt(), 0xFF9C97BE.toInt(), 0xFFD9BCB6.toInt(),
                0xFFF1E6DC.toInt(), 0xFFF4F5F9.toInt()
            ),
            floatArrayOf(0f, 0.34f, 0.66f, 0.86f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + bandH, band)
        band.shader = null

        // 两块柔光斑：让玻璃后面不是一条死渐变，透过 A/B 能看出「背后有东西」
        glow.shader = RadialGradient(
            b.left + b.width() * 0.78f, b.top + bandH * 0.22f, bandH * 0.62f,
            0x59FFB48F, 0x00FFB48F, Shader.TileMode.CLAMP
        )
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + bandH, glow)
        glow.shader = RadialGradient(
            b.left + b.width() * 0.18f, b.top + bandH * 0.55f, bandH * 0.5f,
            0x4D8FE0FF, 0x008FE0FF, Shader.TileMode.CLAMP
        )
        canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + bandH, glow)
        glow.shader = null
    }

    override fun setAlpha(alpha: Int) {
        base.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        base.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
}
