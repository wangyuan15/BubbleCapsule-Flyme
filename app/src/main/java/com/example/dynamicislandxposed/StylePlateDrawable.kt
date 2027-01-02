package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 不依赖背景快照的「样式档底板」（dev-722，dev-723 补 C/D 的质感层）。
 *
 * 之前四档样式只挂在磨砂玻璃上：磨砂开关关着时走的是 GradientDrawable 纯色，
 * 切档完全看不出变化（用户实测「没有效果」就是这个）。这里把四档做成一块自己会画的底板：
 * 半透明填充 + 顶部高光带 + 底部内阴影 + 描边，磨砂关着也有玻璃观感，只是背后不模糊。
 *
 * dev-723：C 从「只换 alpha」改成暖乳白实色 + 乳白高光 + 底部奶油暖光；D 补一条窄的冷白高光
 * 和顶边冷光，否则这两档在白底页面上跟旧纯色板几乎分不出来（用户第二次报「没有效果」）。
 */
class StylePlateDrawable(
    private val ctx: Context,
    private val radiusPx: Float,
    /** 窗口级底板：true 时圆角用传入值；行级传 -1 就按高度一半 */
    private val fixedRadius: Boolean = true,
    /** 设置页「四档样张」用：>=0 时强制画这一档，不再读全局当前档 */
    private val styleOverride: Int = -1,
    /** dev-939：小胶囊底板走同一套样式，只把底色提亮 SMALL_BRIGHTEN_FACTOR */
    private val small: Boolean = false
) : Drawable() {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val band = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgeDark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgeLight = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wall = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chroma = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgeRect = RectF()
    private val edgeClip = android.graphics.Path()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
    }

    private val rect = RectF()
    private var cBand: LinearGradient? = null
    private var bandKeyH = -1f
    private var bandKeyFrac = -1f
    private var bandKeyColor = 0
    private var bandKeyTop = -1f
    private var cShadow: LinearGradient? = null
    private var shadowKeyH = -1f
    private var shadowKeyFrac = -1f
    private var shadowKeyColor = 0
    private var shadowKeyBottom = -1f

    /** dev-1345 §19.516：逐行模糊区跟随纯色底板的真实圆角。 */
    fun actualCornerRadius(fallbackWidth: Float = -1f, fallbackHeight: Float = -1f): Float {
        val w = if (bounds.width() > 0) bounds.width().toFloat() else fallbackWidth
        val h = if (bounds.height() > 0) bounds.height().toFloat() else fallbackHeight
        if (w <= 0f || h <= 0f) return 0f
        return if (fixedRadius) {
            radiusPx.coerceAtMost(minOf(w, h) / 2f)
        } else {
            minOf(w, h) / 2f
        }
    }

    override fun draw(canvas: Canvas) {
        val r = rect.also { it.set(bounds) }
        if (r.width() <= 0f || r.height() <= 0f) return
        val rad = actualCornerRadius(r.width(), r.height())
        val style = if (styleOverride >= 0) styleOverride else GlassStyle.style(ctx)
        val unit = ctx.resources.displayMetrics.density.coerceAtLeast(1f)

        fill.color = GlassStyle.plateTint(ctx, small, style)
        canvas.drawRoundRect(r, rad, rad, fill)

        when (style) {
            0 -> {   // A 通透：一条很淡的顶部高光，剩下全交给背后的画面
                paintBand(canvas, r, rad, 0x14FFFFFF, 0.42f)
            }
            1 -> {   // B 液态：更亮的高光带 + 底部内阴影，看着有厚度
                paintBand(canvas, r, rad, 0x33FFFFFF, 0.42f)
                paintShadow(canvas, r, rad, 0x14000000, 0.32f)
            }
            2 -> {   // C 奶油：乳白高光 + 底部奶油暖光（暖色不能用白，白高光压不出奶感）
                paintBand(canvas, r, rad, 0x2AFFFFFF, 0.36f)
                paintShadow(canvas, r, rad, 0x14FFE2BE, 0.34f)
            }
            3 -> {   // D 暗色：窄而冷的顶部高光 + 顶边一条冷光线
                paintBand(canvas, r, rad, 0x1AFFFFFF, 0.24f)
                edge.color = 0x66FFFFFF
                canvas.drawRoundRect(
                    r.left + rad * 0.35f, r.top + unit * 0.5f,
                    r.right - rad * 0.35f, r.top + unit * 1.5f,
                    unit * 0.5f, unit * 0.5f, edge
                )
            }
        }

        stroke.color = GlassStyle.strokeColor(ctx, style)
        canvas.drawRoundRect(r, rad, rad, stroke)

        // 液态玻璃边缘（dev-730）：同 GlassPillDrawable 的一套，纯绘制、实时。
        // 磨砂关着的这档本来只有一块纯色，加上边缘四层才看得出是玻璃。
        if (GlassStyle.lensOn(ctx)) drawLiquidEdge(canvas, r, rad)
    }

    private fun drawLiquidEdge(canvas: Canvas, r: RectF, rad: Float) {
        val d = ctx.resources.displayMetrics.density
        val h = r.height()
        // 裁进轮廓，否则竖亮带会戳到圆角外
        edgeClip.reset()
        edgeClip.addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW)
        canvas.save()
        canvas.clipPath(edgeClip)
        edgeDark.style = Paint.Style.STROKE
        edgeDark.strokeWidth = 1.1f * d
        edgeDark.color = 0x24000000
        canvas.drawRoundRect(r, rad, rad, edgeDark)

        val inset = 1.6f * d
        edgeRect.set(r)
        edgeRect.inset(inset, inset)
        val ir = (rad - inset).coerceAtLeast(0f)
        edgeLight.style = Paint.Style.STROKE
        edgeLight.strokeWidth = 1.3f * d
        edgeLight.shader = LinearGradient(
            0f, edgeRect.top, 0f, edgeRect.bottom,
            intArrayOf(0x4DFFFFFF, 0x14FFFFFF, 0x0AFFFFFF, 0x1AFFFFFF, 0x3DFFFFFF),
            floatArrayOf(0f, 0.16f, 0.5f, 0.84f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(edgeRect, ir, ir, edgeLight)
        edgeLight.shader = null

        val wallW = 1.8f * d
        val wallInset = 2.0f * d
        wall.shader = LinearGradient(
            0f, edgeRect.top, 0f, edgeRect.bottom,
            intArrayOf(0x00FFFFFF, 0x24FFFFFF, 0x4DFFFFFF, 0x24FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.2f, 0.5f, 0.8f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(
            r.left + wallInset, r.top + h * 0.16f,
            r.left + wallInset + wallW, r.bottom - h * 0.16f,
            wallW / 2f, wallW / 2f, wall
        )
        canvas.drawRoundRect(
            r.right - wallInset - wallW, r.top + h * 0.16f,
            r.right - wallInset, r.bottom - h * 0.16f,
            wallW / 2f, wallW / 2f, wall
        )
        wall.shader = null

        val seg = h * 0.26f
        chroma.style = Paint.Style.STROKE
        chroma.strokeWidth = 1.2f * d
        chroma.color = 0x1FFF7A7A
        canvas.drawRoundRect(
            r.left + inset, r.centerY() - seg / 2f,
            r.left + inset + 0.9f, r.centerY() + seg / 2f, 1.2f * d, 1.2f * d, chroma
        )
        chroma.color = 0x1F7A9BFF
        canvas.drawRoundRect(
            r.right - inset - 0.9f, r.centerY() - seg / 2f,
            r.right - inset, r.centerY() + seg / 2f, 1.2f * d, 1.2f * d, chroma
        )
        chroma.style = Paint.Style.FILL
        canvas.restore()
    }

    private fun paintBand(canvas: Canvas, r: RectF, rad: Float, color: Int, frac: Float) {
        band.shader = bandGradient(r, color, frac)
        canvas.drawRoundRect(r, rad, rad, band)
        band.shader = null
    }

    private fun paintShadow(canvas: Canvas, r: RectF, rad: Float, color: Int, frac: Float) {
        shadow.shader = shadowGradient(r, color, frac)
        canvas.drawRoundRect(r, rad, rad, shadow)
        shadow.shader = null
    }

    private fun bandGradient(r: RectF, color: Int, frac: Float): LinearGradient {
        cBand?.let {
            if (r.height() == bandKeyH && frac == bandKeyFrac &&
                color == bandKeyColor && r.top == bandKeyTop) return it
        }
        val g = LinearGradient(
            0f, r.top, 0f, r.top + r.height() * frac,
            color, color and 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        cBand = g
        bandKeyH = r.height()
        bandKeyFrac = frac
        bandKeyColor = color
        bandKeyTop = r.top
        return g
    }

    private fun shadowGradient(r: RectF, color: Int, frac: Float): LinearGradient {
        cShadow?.let {
            if (r.height() == shadowKeyH && frac == shadowKeyFrac &&
                color == shadowKeyColor && r.bottom == shadowKeyBottom) return it
        }
        val g = LinearGradient(
            0f, r.bottom, 0f, r.bottom - r.height() * frac,
            color, color and 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        cShadow = g
        shadowKeyH = r.height()
        shadowKeyFrac = frac
        shadowKeyColor = color
        shadowKeyBottom = r.bottom
        return g
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getOutline(outline: android.graphics.Outline) {
        val r = RectF(bounds)
        if (r.width() <= 0f || r.height() <= 0f) {
            outline.setEmpty()
            return
        }
        val rad = if (fixedRadius) radiusPx else minOf(r.width(), r.height()) / 2f
        outline.setRoundRect(bounds, rad.coerceAtMost(minOf(r.width(), r.height()) / 2f))
    }
}
