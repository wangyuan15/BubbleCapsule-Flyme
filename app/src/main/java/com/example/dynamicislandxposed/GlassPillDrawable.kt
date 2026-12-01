package com.example.dynamicislandxposed

import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * 胶囊形状的磨砂背景。
 *
 * 做法：从 [GlassSnapshot] 那张全屏快照里，按这个 View 当前在屏幕上的真实位置取样，
 * 用胶囊的圆角矩形裁切，再叠一层半透明色（保留各层原有的蓝 / 红倾向与描边）。
 * 因此模糊只出现在胶囊内部，胶囊之间、胶囊外面仍然是清晰的原画面。
 *
 * 快照还没到时先画原来的纯色，快照就绪后 [GlassSnapshot] 会 invalidate，自动换成磨砂。
 */
class GlassPillDrawable(
    private val host: View,
    /** 取不到快照时的兜底颜色（就是原来的胶囊底色，完全不透明） */
    private val fallbackColor: Int,
    /** 快照上面的着色层（半透明，保留层级色） */
    private val tintColor: Int,
    private val strokeColor: Int,
    private val strokeWidth: Int
) : Drawable() {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glass = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth.toFloat()
        color = strokeColor
    }
    private val rect = RectF()
    private val loc = IntArray(2)

    private var shader: BitmapShader? = null
    private var shaderSource: android.graphics.Bitmap? = null

    init {
        GlassSnapshot.register(host)
    }

    override fun draw(canvas: Canvas) {
        val r = rect
        r.set(bounds)
        if (r.width() <= 0f || r.height() <= 0f) return
        val radius = (r.height() / 2f).coerceAtMost(r.width() / 2f)

        // 系统背景模糊生效时，底层画面由 SurfaceFlinger 糊，这里不再叠快照，避免双重模糊把颜色压死
        val snapshot = if (WindowBlur.active) null else GlassSnapshot.bitmap
        if (snapshot != null) {
            val sh = shaderFor(snapshot)
            host.getLocationOnScreen(loc)
            val s = GlassSnapshot.scale.coerceAtLeast(0.0001f)
            val m = Matrix()
            // 快照是缩小过的：先放大回去，再平移到「以本 View 左上角为原点」的坐标系
            m.setScale(1f / s, 1f / s)
            m.postTranslate(-loc[0].toFloat(), -loc[1].toFloat())
            sh.setLocalMatrix(m)
            glass.shader = sh
            glass.alpha = 255
            canvas.drawRoundRect(r, radius, radius, glass)
        } else {
            fill.color = fallbackColor
            canvas.drawRoundRect(r, radius, radius, fill)
        }

        // 层级色：磨砂上只留一层薄薄的颜色倾向，别把底下糊出来的层次再盖死
        fill.color = tintColor
        canvas.drawRoundRect(r, radius, radius, fill)

        if (strokeWidth > 0) canvas.drawRoundRect(r, radius, radius, stroke)
    }

    private fun shaderFor(bitmap: android.graphics.Bitmap): BitmapShader {
        val cached = shader
        if (cached != null && shaderSource === bitmap) return cached
        val created = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader = created
        shaderSource = bitmap
        return created
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        glass.alpha = alpha
        stroke.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        glass.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
