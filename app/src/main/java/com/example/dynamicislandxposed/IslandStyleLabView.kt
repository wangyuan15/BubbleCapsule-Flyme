package com.example.dynamicislandxposed

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * dev-1070 §19.233：多系统灵动岛样式实验台画布。
 *
 * 仅在测试台内绘制静态样张，不接真实通知/音乐/宿主窗口，也不读取或修改
 * GlassStyle/GlassGpu 的真实胶囊参数。Liquid 样张使用本文件独立的 AGSL
 * 预览着色器，用于和现有 GlassGpu 相机材做视觉对比。
 */
class IslandStyleLabView(context: Context) : View(context) {

    /** 0 当前基准 / 1 HyperOS / 2 iOS / 3 Material / 4 ColorOS / 5 Liquid */
    var styleIndex = 0
        set(v) { field = v; invalidate() }

    /** 0 双态 / 1 仅收起 / 2 仅展开 */
    var showMode = 0
        set(v) { field = v; invalidate() }

    /** 0 棋盘测试图 / 1 当前壁纸 */
    var backdropIndex = 0

    var reservedTop = 0f
    var reservedBottom = 0f

    var liquidRefractHeightDp = 24f
    var liquidRefractAmountDp = 24f
    var liquidDispersion = 0.55f
    var liquidHighlight = 0.70f
    var liquidSevenTap = true

    private var backdrop: Bitmap? = null
    private var liquidShader: RuntimeShader? = null
    private var liquidBitmapShader: BitmapShader? = null
    private var liquidShaderBitmap: Bitmap? = null
    private var liquidShaderFailed = false
    private var liquidShaderError = ""

    private val density get() = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * resources.displayMetrics.scaledDensity
    private fun color(hex: Long): Int = hex.toInt()

    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val iconPath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildBackdrop()
    }

    fun rebuildBackdrop() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        backdrop = if (backdropIndex == 1) wallpaperBitmap(w, h) ?: testPattern(w, h) else testPattern(w, h)
        liquidShader = null
        liquidBitmapShader = null
        liquidShaderBitmap = null
        invalidate()
    }

    private fun testPattern(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bg = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(color(0xFF0A1020), color(0xFF121A2D), color(0xFF1B1330)),
            null, Shader.TileMode.CLAMP
        )
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = bg
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null

        val cell = (w / 10f).coerceAtLeast(28f)
        val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = color(0x1FFFFFFF)
            strokeWidth = 1.2f
        }
        var x = 0f
        while (x < w) {
            c.drawLine(x, 0f, x, h.toFloat(), grid)
            x += cell
        }
        var y = 0f
        while (y < h) {
            c.drawLine(0f, y, w.toFloat(), y, grid)
            y += cell
        }

        val colors = intArrayOf(
            color(0xFFFF5A5A), color(0xFF5AFFA8), color(0xFF5AA8FF), color(0xFFFFD75A)
        )
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = (w / 150f).coerceAtLeast(2f) }
        for (i in 0 until 18) {
            line.color = colors[i % colors.size]
            val x0 = i * w / 9f
            c.drawLine(x0, 0f, x0 - h * 0.45f, h.toFloat(), line)
        }

        val bubbles = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        bubbles.color = color(0x335AC8FA)
        c.drawCircle(w * 0.78f, h * 0.20f, w * 0.16f, bubbles)
        bubbles.color = color(0x33FF5C8A)
        c.drawCircle(w * 0.18f, h * 0.34f, w * 0.13f, bubbles)
        bubbles.color = color(0x336750A4)
        c.drawCircle(w * 0.62f, h * 0.55f, w * 0.20f, bubbles)

        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = color(0xDDEDEFF5)
            textSize = w / 21f
            isFakeBoldText = true
        }
        var ty = h * 0.12f
        while (ty < h * 0.95f) {
            c.drawText("BUBBLE CAPSULE 0123456789", w * 0.04f, ty, tp)
            ty += w / 10.5f
        }
        return bmp
    }

    private fun wallpaperBitmap(w: Int, h: Int): Bitmap? = runCatching {
        val wm = WallpaperManager.getInstance(context)
        val d = wm.drawable ?: return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(c)
        bmp
    }.getOrNull()

    override fun onDraw(canvas: Canvas) {
        val bmp = backdrop
        if (bmp != null) canvas.drawBitmap(bmp, 0f, 0f, bgPaint)
        if (width <= 0 || height <= 0) return

        val areaTop = reservedTop.coerceAtLeast(dp(128f))
        val areaBottom = (height - reservedBottom).coerceAtLeast(areaTop + dp(110f))
        val areaH = areaBottom - areaTop
        val cx = width / 2f
        val maxW = width - dp(30f)

        val labelH = dp(18f)
        val compactH = dp(58f)
        val gap = dp(20f)
        val preferredExpH = dp(156f)
        val minExpH = dp(112f)

        when (showMode) {
            1 -> {
                val total = labelH + compactH
                val top = areaTop + max(0f, (areaH - total) / 2f)
                drawStateLabel(canvas, "收起态", cx, top)
                drawStyleCompact(canvas, compactRect(cx, top + labelH, compactH, maxW))
            }
            2 -> {
                val h = preferredExpH.coerceAtMost((areaH - labelH).coerceAtLeast(minExpH))
                val top = areaTop + max(0f, (areaH - labelH - h) / 2f)
                drawStateLabel(canvas, "展开态", cx, top)
                drawStyleExpanded(canvas, expandedRect(cx, top + labelH, h, maxW))
            }
            else -> {
                val fixed = labelH * 2 + compactH + gap
                val expH = preferredExpH.coerceAtMost((areaH - fixed).coerceAtLeast(minExpH))
                val total = fixed + expH
                val start = areaTop + max(0f, (areaH - total) / 2f)
                drawStateLabel(canvas, "收起态", cx, start)
                drawStyleCompact(canvas, compactRect(cx, start + labelH, compactH, maxW))
                val expTop = start + labelH + compactH + gap
                drawStateLabel(canvas, "展开态", cx, expTop)
                drawStyleExpanded(canvas, expandedRect(cx, expTop + labelH, expH, maxW))
            }
        }
    }

    private fun compactRect(cx: Float, top: Float, h: Float, maxW: Float): RectF {
        val w = when (styleIndex) {
            0 -> min(maxW, dp(300f))
            1 -> min(maxW, dp(320f))
            2 -> min(maxW, dp(238f))
            3 -> min(maxW, dp(310f))
            4 -> min(maxW, dp(276f))
            else -> min(maxW, dp(306f))
        }
        return RectF(cx - w / 2f, top, cx + w / 2f, top + h)
    }

    private fun expandedRect(cx: Float, top: Float, h: Float, maxW: Float): RectF {
        val w = when (styleIndex) {
            0 -> min(maxW, dp(336f))
            1 -> min(maxW, dp(376f))
            2 -> min(maxW, dp(350f))
            3 -> min(maxW, dp(376f))
            4 -> min(maxW, dp(346f))
            else -> min(maxW, dp(354f))
        }
        return RectF(cx - w / 2f, top, cx + w / 2f, top + h)
    }

    private fun drawStateLabel(canvas: Canvas, label: String, cx: Float, top: Float) {
        drawText(canvas, label, cx, top + dp(12f), 10.5f, color(0xCCFFFFFF), align = Paint.Align.CENTER)
    }

    private fun drawStyleCompact(canvas: Canvas, r: RectF) {
        val radius = r.height() / 2f
        when (styleIndex) {
            0 -> compactBase(canvas, r, radius)
            1 -> compactHyperOs(canvas, r, radius)
            2 -> compactIos(canvas, r, radius)
            3 -> compactMaterial(canvas, r, radius)
            4 -> compactColorOs(canvas, r, radius)
            else -> compactLiquid(canvas, r, radius)
        }
    }

    private fun drawStyleExpanded(canvas: Canvas, r: RectF) {
        val radius = dp(27f)
        when (styleIndex) {
            0 -> expandedBase(canvas, r, radius)
            1 -> expandedHyperOs(canvas, r, radius)
            2 -> expandedIos(canvas, r, radius)
            3 -> expandedMaterial(canvas, r, radius)
            4 -> expandedColorOs(canvas, r, radius)
            else -> expandedLiquid(canvas, r, radius)
        }
    }

    // ---------------------------------------------------------------------
    // 0 当前基准
    // ---------------------------------------------------------------------

    private fun compactBase(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xC010141B)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val cy = r.centerY()
            val art = RectF(r.left + dp(11f), cy - dp(18f), r.left + dp(47f), cy + dp(18f))
            drawAlbumArt(canvas, art, dp(10f), color(0xFF7C4DFF), color(0xFFFF5C8A))
            drawText(canvas, "夜曲", art.right + dp(10f), cy - dp(1f), 14f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "周杰伦", art.right + dp(10f), cy + dp(14f), 10.5f, color(0xB3FFFFFF))
            drawRing(
                canvas, r.right - dp(29f), cy, dp(13f), dp(2.4f), 0.42f,
                color(0xFFFF5C8A), color(0x33FFFFFF)
            )
            drawText(canvas, "42%", r.right - dp(29f), cy + dp(2.7f), 7.5f, color(0xFFFFFFFF), align = Paint.Align.CENTER, bold = true)
        }
        drawGlassRim(canvas, r, radius)
    }

    private fun expandedBase(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xC40E1218)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val art = RectF(r.left + dp(16f), r.top + dp(14f), r.left + dp(68f), r.top + dp(66f))
            drawAlbumArt(canvas, art, dp(14f), color(0xFF7C4DFF), color(0xFFFF5C8A))
            drawText(canvas, "夜曲", art.right + dp(12f), r.top + dp(36f), 16f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "专辑 · 范特西", art.right + dp(12f), r.top + dp(55f), 11f, color(0xB3FFFFFF))
            val barY = r.top + dp(83f)
            drawProgressBar(canvas, r.left + dp(16f), r.right - dp(16f), barY, dp(3.5f), 0.42f, color(0x33FFFFFF), color(0xFFFFFFFF))
            drawText(canvas, "01:42", r.left + dp(16f), r.top + dp(101f), 10f, color(0x99FFFFFF))
            drawText(canvas, "-02:23", r.right - dp(16f), r.top + dp(101f), 10f, color(0x99FFFFFF), align = Paint.Align.RIGHT)
            val cy = r.top + dp(128f)
            drawSkip(canvas, r.centerX() - dp(50f), cy, dp(9f), color(0xD9FFFFFF), false)
            drawCircleButton(canvas, r.centerX(), cy, dp(17f), color(0x29FFFFFF), color(0xFFFFFFFF), true, dp(10f))
            drawSkip(canvas, r.centerX() + dp(50f), cy, dp(9f), color(0xD9FFFFFF), true)
        }
        drawGlassRim(canvas, r, radius)
    }

    // ---------------------------------------------------------------------
    // 1 HyperOS
    // ---------------------------------------------------------------------

    private fun compactHyperOs(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xF20B0C0F)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val cy = r.centerY()
            val art = RectF(r.left + dp(10f), cy - dp(18f), r.left + dp(46f), cy + dp(18f))
            drawAlbumArt(canvas, art, dp(10f), color(0xFF3857FF), color(0xFFFF7A45))
            drawText(canvas, "夜曲", art.right + dp(10f), cy - dp(1f), 13.5f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "周杰伦", art.right + dp(10f), cy + dp(14f), 10f, color(0xB3FFFFFF))
            drawRing(
                canvas, r.right - dp(29f), cy, dp(13f), dp(2.6f), 0.42f,
                color(0xFFFF9F0A), color(0x26FFFFFF)
            )
            drawText(canvas, "42%", r.right - dp(29f), cy + dp(2.6f), 7.5f, color(0xFFFFFFFF), align = Paint.Align.CENTER, bold = true)
        }
        drawStroke(canvas, r, radius, color(0x24FFFFFF), 1f)
    }

    private fun expandedHyperOs(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xF20B0C0F)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val art = RectF(r.left + dp(14f), r.top + dp(12f), r.left + dp(58f), r.top + dp(56f))
            drawAlbumArt(canvas, art, dp(12f), color(0xFF3857FF), color(0xFFFF7A45))
            drawText(canvas, "夜曲", art.right + dp(10f), r.top + dp(31f), 15f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "周杰伦 · 正在播放", art.right + dp(10f), r.top + dp(48f), 10.5f, color(0xA6FFFFFF))
            drawCircleButton(canvas, r.right - dp(30f), r.top + dp(34f), dp(16f), color(0x24FFFFFF), color(0xFFFFFFFF), true, dp(9f))

            drawProgressBar(
                canvas, r.left + dp(14f), r.right - dp(14f), r.top + dp(68f), dp(4f),
                0.42f, color(0x26FFFFFF), color(0xFFFF9F0A)
            )
            drawText(canvas, "01:42", r.left + dp(14f), r.top + dp(88f), 9.5f, color(0x99FFFFFF))
            drawText(canvas, "-02:23", r.right - dp(14f), r.top + dp(88f), 9.5f, color(0x99FFFFFF), align = Paint.Align.RIGHT)

            strokePaint.strokeWidth = dp(1f)
            strokePaint.color = color(0x1AFFFFFF)
            canvas.drawLine(r.left + dp(14f), r.top + dp(101f), r.right - dp(14f), r.top + dp(101f), strokePaint)

            drawDownloadIcon(canvas, r.left + dp(22f), r.top + dp(123f), dp(7f), color(0xFFFF9F0A))
            drawText(canvas, "下载中 · 更新包", r.left + dp(34f), r.top + dp(127f), 11.5f, color(0xE6FFFFFF))
            drawText(canvas, "62%", r.right - dp(14f), r.top + dp(127f), 10.5f, color(0xFFFF9F0A), align = Paint.Align.RIGHT, bold = true)
            drawProgressBar(
                canvas, r.left + dp(14f), r.right - dp(14f), r.top + dp(137f), dp(3f),
                0.62f, color(0x1FFFFFFF), color(0xFFFF9F0A)
            )
        }
        drawStroke(canvas, r, radius, color(0x24FFFFFF), 1f)
    }

    // ---------------------------------------------------------------------
    // 2 iOS
    // ---------------------------------------------------------------------

    private fun compactIos(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xFF000000)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val cy = r.centerY()
            val art = RectF(r.left + dp(10f), cy - dp(18f), r.left + dp(46f), cy + dp(18f))
            drawAlbumArt(canvas, art, dp(10f), color(0xFF3E4BFF), color(0xFFFF2D55))
            drawWaveform(canvas, r.right - dp(66f), cy, dp(46f), dp(26f), color(0xF2FFFFFF))
        }
        drawStroke(canvas, r, radius, color(0x16FFFFFF), 1f)
    }

    private fun expandedIos(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xFF000000)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val art = RectF(r.left + dp(16f), r.top + dp(14f), r.left + dp(74f), r.top + dp(72f))
            drawAlbumArt(canvas, art, dp(16f), color(0xFF3E4BFF), color(0xFFFF2D55))
            drawText(canvas, "夜曲", art.right + dp(14f), r.top + dp(37f), 18f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "周杰伦", art.right + dp(14f), r.top + dp(57f), 12f, color(0xA6FFFFFF))
            drawProgressBar(
                canvas, r.left + dp(16f), r.right - dp(16f), r.top + dp(84f), dp(3.5f),
                0.42f, color(0x33FFFFFF), color(0xF2FFFFFF)
            )
            drawText(canvas, "01:42", r.left + dp(16f), r.top + dp(102f), 10f, color(0x99FFFFFF))
            drawText(canvas, "-02:23", r.right - dp(16f), r.top + dp(102f), 10f, color(0x99FFFFFF), align = Paint.Align.RIGHT)
            val cy = r.top + dp(128f)
            drawSkip(canvas, r.centerX() - dp(52f), cy, dp(9f), color(0xD9FFFFFF), false)
            drawCircleButton(canvas, r.centerX(), cy, dp(18f), color(0xFFFFFFFF), color(0xFF000000), true, dp(10.5f))
            drawSkip(canvas, r.centerX() + dp(52f), cy, dp(9f), color(0xD9FFFFFF), true)
        }
        drawStroke(canvas, r, radius, color(0x1FFFFFFF), 1f)
    }

    // ---------------------------------------------------------------------
    // 3 Material Expressive
    // ---------------------------------------------------------------------

    private fun compactMaterial(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xFFF7EEFC)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val cy = r.centerY()
            val art = RectF(r.left + dp(10f), cy - dp(18f), r.left + dp(46f), cy + dp(18f))
            drawAlbumArt(canvas, art, dp(11f), color(0xFF6750A4), color(0xFFD0BCFF))
            drawText(canvas, "夜曲", art.right + dp(10f), cy - dp(1f), 14f, color(0xFF1D1B20), bold = true)
            drawText(canvas, "周杰伦", art.right + dp(10f), cy + dp(14f), 10f, color(0xFF49454F))
            drawRing(
                canvas, r.right - dp(29f), cy, dp(13f), dp(2.8f), 0.42f,
                color(0xFF6750A4), color(0xFFE3D5F4)
            )
            drawText(canvas, "42%", r.right - dp(29f), cy + dp(2.6f), 7.5f, color(0xFF1D1B20), align = Paint.Align.CENTER, bold = true)
        }
        drawStroke(canvas, r, radius, color(0x1F6750A4), 1f)
    }

    private fun expandedMaterial(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xFFF7EEFC)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val art = RectF(r.left + dp(16f), r.top + dp(14f), r.left + dp(66f), r.top + dp(64f))
            drawAlbumArt(canvas, art, dp(14f), color(0xFF6750A4), color(0xFFD0BCFF))
            drawText(canvas, "夜曲", art.right + dp(12f), r.top + dp(35f), 17f, color(0xFF1D1B20), bold = true)
            drawText(canvas, "周杰伦", art.right + dp(12f), r.top + dp(54f), 11f, color(0xFF49454F))

            val pill = RectF(r.right - dp(102f), r.top + dp(22f), r.right - dp(16f), r.top + dp(54f))
            fillPaint.color = color(0xFFE8DEF8)
            canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, fillPaint)
            drawPauseIcon(canvas, pill.left + dp(18f), pill.centerY(), dp(5.5f), color(0xFF6750A4))
            drawText(canvas, "播放中", pill.left + dp(29f), pill.centerY() + dp(4f), 10.5f, color(0xFF1D192B), bold = true)

            val barY = r.top + dp(80f)
            drawProgressBar(
                canvas, r.left + dp(16f), r.right - dp(16f), barY, dp(6f),
                0.42f, color(0xFFE7D8F4), color(0xFF6750A4)
            )
            val knobX = r.left + dp(16f) + (r.width() - dp(32f)) * 0.42f
            fillPaint.color = color(0xFF6750A4)
            canvas.drawCircle(knobX, barY + dp(3f), dp(7f), fillPaint)
            drawText(canvas, "01:42", r.left + dp(16f), r.top + dp(102f), 10f, color(0xFF625B71))
            drawText(canvas, "-02:23", r.right - dp(16f), r.top + dp(102f), 10f, color(0xFF625B71), align = Paint.Align.RIGHT)

            val cy = r.top + dp(125f)
            val leftPill = RectF(r.left + dp(16f), cy - dp(15f), r.left + dp(88f), cy + dp(15f))
            val rightPill = RectF(r.right - dp(88f), cy - dp(15f), r.right - dp(16f), cy + dp(15f))
            fillPaint.color = color(0xFFE8DEF8)
            canvas.drawRoundRect(leftPill, leftPill.height() / 2f, leftPill.height() / 2f, fillPaint)
            canvas.drawRoundRect(rightPill, rightPill.height() / 2f, rightPill.height() / 2f, fillPaint)
            drawText(canvas, "上一首", leftPill.centerX(), leftPill.centerY() + dp(3.6f), 10f, color(0xFF1D192B), align = Paint.Align.CENTER, bold = true)
            drawText(canvas, "下一首", rightPill.centerX(), rightPill.centerY() + dp(3.6f), 10f, color(0xFF1D192B), align = Paint.Align.CENTER, bold = true)
            drawCircleButton(canvas, r.centerX(), cy, dp(18f), color(0xFF6750A4), color(0xFFFFFFFF), true, dp(10.5f))
        }
        drawStroke(canvas, r, radius, color(0x246750A4), 1f)
    }

    // ---------------------------------------------------------------------
    // 4 ColorOS
    // ---------------------------------------------------------------------

    private fun compactColorOs(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xF00A0C10)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            val cy = r.centerY()
            fillPaint.color = color(0x265AC8FA)
            canvas.drawCircle(r.left + dp(23f), cy, dp(11f), fillPaint)
            fillPaint.color = color(0xFF5AC8FA)
            canvas.drawCircle(r.left + dp(23f), cy, dp(4.5f), fillPaint)
            drawText(canvas, "音乐播放中", r.left + dp(40f), cy + dp(4.5f), 13f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "01:42", r.right - dp(16f), cy + dp(4f), 11f, color(0xB3FFFFFF), align = Paint.Align.RIGHT)
        }
        drawGlassRim(canvas, r, radius)
    }

    private fun expandedColorOs(canvas: Canvas, r: RectF, radius: Float) {
        drawSoftShadow(canvas, r, radius)
        fillPaint.color = color(0xF20A0C10)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
        clipRound(canvas, r, radius) {
            fillPaint.color = color(0x265AC8FA)
            canvas.drawCircle(r.left + dp(22f), r.top + dp(24f), dp(9f), fillPaint)
            fillPaint.color = color(0xFF5AC8FA)
            canvas.drawCircle(r.left + dp(22f), r.top + dp(24f), dp(3.8f), fillPaint)
            drawText(canvas, "音乐播放中", r.left + dp(37f), r.top + dp(28.5f), 13f, color(0xFFFFFFFF), bold = true)
            drawText(canvas, "42%", r.right - dp(16f), r.top + dp(28.5f), 11f, color(0xFF5AC8FA), align = Paint.Align.RIGHT, bold = true)
            drawText(canvas, "夜曲 · 周杰伦", r.left + dp(16f), r.top + dp(63f), 15f, color(0xE6FFFFFF), bold = true)
            drawProgressBar(
                canvas, r.left + dp(16f), r.right - dp(16f), r.top + dp(81f), dp(4f),
                0.42f, color(0x26FFFFFF), color(0xFF5AC8FA)
            )
            drawText(canvas, "01:42", r.left + dp(16f), r.top + dp(101f), 10f, color(0x99FFFFFF))
            drawText(canvas, "-02:23", r.right - dp(16f), r.top + dp(101f), 10f, color(0x99FFFFFF), align = Paint.Align.RIGHT)
            val cy = r.top + dp(127f)
            drawSkip(canvas, r.centerX() - dp(48f), cy, dp(8.5f), color(0xD9FFFFFF), false)
            drawCircleButton(canvas, r.centerX(), cy, dp(16f), color(0x265AC8FA), color(0xFF5AC8FA), true, dp(9.5f))
            drawSkip(canvas, r.centerX() + dp(48f), cy, dp(8.5f), color(0xD9FFFFFF), true)
        }
        drawGlassRim(canvas, r, radius)
    }

    // ---------------------------------------------------------------------
    // 5 Liquid Glass 预览（独立 AGSL）
    // ---------------------------------------------------------------------

    private fun compactLiquid(canvas: Canvas, r: RectF, radius: Float) {
        val glassOk = drawLiquidGlass(canvas, r, radius)
        if (!glassOk) drawLiquidFallback(canvas, r, radius)
        clipRound(canvas, r, radius) {
            val cy = r.centerY()
            val art = RectF(r.left + dp(10f), cy - dp(18f), r.left + dp(46f), cy + dp(18f))
            drawAlbumArt(canvas, art, dp(10f), color(0xFF00C2FF), color(0xFF7C4DFF))
            drawText(canvas, "液态玻璃", art.right + dp(10f), cy - dp(1f), 13.5f, color(0xFFFFFFFF), bold = true, shadow = true)
            drawText(canvas, "Liquid Preview", art.right + dp(10f), cy + dp(14f), 9.5f, color(0xCCFFFFFF), shadow = true)
            drawRing(
                canvas, r.right - dp(29f), cy, dp(13f), dp(2.4f), 0.42f,
                color(0xFFFFFFFF), color(0x40FFFFFF)
            )
            drawText(canvas, "42%", r.right - dp(29f), cy + dp(2.6f), 7.5f, color(0xFFFFFFFF), align = Paint.Align.CENTER, bold = true, shadow = true)
        }
        drawGlassRim(canvas, r, radius)
    }

    private fun expandedLiquid(canvas: Canvas, r: RectF, radius: Float) {
        val glassOk = drawLiquidGlass(canvas, r, radius)
        if (!glassOk) drawLiquidFallback(canvas, r, radius)
        clipRound(canvas, r, radius) {
            val art = RectF(r.left + dp(16f), r.top + dp(14f), r.left + dp(64f), r.top + dp(62f))
            drawAlbumArt(canvas, art, dp(14f), color(0xFF00C2FF), color(0xFF7C4DFF))
            drawText(canvas, "液态玻璃", art.right + dp(12f), r.top + dp(35f), 16f, color(0xFFFFFFFF), bold = true, shadow = true)
            drawText(canvas, "Liquid Preview", art.right + dp(12f), r.top + dp(54f), 10.5f, color(0xCCFFFFFF), shadow = true)
            drawText(
                canvas, if (liquidSevenTap) "7-TAP" else "3-TAP",
                r.right - dp(16f), r.top + dp(30f), 9f, color(0xB3FFFFFF),
                align = Paint.Align.RIGHT, bold = true, shadow = true
            )
            drawProgressBar(
                canvas, r.left + dp(16f), r.right - dp(16f), r.top + dp(82f), dp(4f),
                0.42f, color(0x3DFFFFFF), color(0xFFFFFFFF)
            )
            drawText(canvas, "01:42", r.left + dp(16f), r.top + dp(101f), 10f, color(0xCCFFFFFF), shadow = true)
            drawText(canvas, "-02:23", r.right - dp(16f), r.top + dp(101f), 10f, color(0xCCFFFFFF), align = Paint.Align.RIGHT, shadow = true)
            val cy = r.top + dp(128f)
            drawSkip(canvas, r.centerX() - dp(50f), cy, dp(9f), color(0xE6FFFFFF), false)
            drawCircleButton(canvas, r.centerX(), cy, dp(17f), color(0x33FFFFFF), color(0xFFFFFFFF), true, dp(10f))
            drawSkip(canvas, r.centerX() + dp(50f), cy, dp(9f), color(0xE6FFFFFF), true)
        }
        drawGlassRim(canvas, r, radius)
        if (!glassOk) {
            drawText(
                canvas, liquidShaderError.ifBlank { "Liquid AGSL 不可用" },
                r.centerX(), r.bottom + dp(14f), 9f, color(0xFFFF8080),
                align = Paint.Align.CENTER
            )
        }
    }

    private fun drawLiquidFallback(canvas: Canvas, r: RectF, radius: Float) {
        fillPaint.color = color(0xB80B1220)
        canvas.drawRoundRect(r, radius, radius, fillPaint)
    }

    private fun drawLiquidGlass(canvas: Canvas, r: RectF, radius: Float): Boolean {
        val bmp = backdrop ?: return false
        val shader = ensureLiquidShader(bmp) ?: return false
        shader.setFloatUniform("uSize", r.width(), r.height())
        shader.setFloatUniform("uCenter", r.centerX(), r.centerY())
        shader.setFloatUniform("uRadius", radius)
        shader.setFloatUniform("uBendHeight", liquidRefractHeightDp * density)
        shader.setFloatUniform("uBendAmount", liquidRefractAmountDp * density)
        shader.setFloatUniform("uDispersion", liquidDispersion.coerceIn(0f, 1f))
        shader.setFloatUniform("uHighlight", liquidHighlight.coerceIn(0f, 1f))
        shader.setFloatUniform("uSevenTap", if (liquidSevenTap) 1f else 0f)
        shader.setFloatUniform("uTint", 0.06f, 0.08f, 0.12f)
        shader.setFloatUniform("uTintAmount", 0.28f)
        clipPath.reset()
        clipPath.addRoundRect(r, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        glassPaint.shader = shader
        glassPaint.alpha = 255
        canvas.drawRect(r, glassPaint)
        glassPaint.shader = null
        canvas.restore()
        return true
    }

    private fun ensureLiquidShader(bmp: Bitmap): RuntimeShader? {
        if (liquidShaderFailed) return null
        if (liquidShaderBitmap === bmp && liquidShader != null) return liquidShader
        return runCatching {
            val bs = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            runCatching {
                val modeCls = Class.forName("android.graphics.Shader\$FilterMode")
                val linear = modeCls.getField("LINEAR").get(null)
                BitmapShader::class.java.getMethod("setFilterMode", modeCls).invoke(bs, linear)
            }
            val rs = RuntimeShader(LIQUID_AGSL)
            rs.setInputBuffer("content", bs)
            liquidBitmapShader = bs
            liquidShaderBitmap = bmp
            liquidShader = rs
            liquidShaderError = ""
            rs
        }.onFailure {
            liquidShaderFailed = true
            liquidShaderError = "Liquid AGSL: ${it.message ?: it.javaClass.simpleName}"
            liquidShader = null
        }.getOrNull()
    }

    // ---------------------------------------------------------------------
    // Drawing primitives
    // ---------------------------------------------------------------------

    private inline fun clipRound(canvas: Canvas, r: RectF, radius: Float, block: () -> Unit) {
        clipPath.reset()
        clipPath.addRoundRect(r, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        block()
        canvas.restore()
    }

    private fun drawSoftShadow(canvas: Canvas, r: RectF, radius: Float) {
        fillPaint.color = color(0x33000000)
        canvas.drawRoundRect(
            r.left + dp(3f), r.top + dp(5f), r.right - dp(3f), r.bottom + dp(8f),
            radius, radius, fillPaint
        )
        fillPaint.color = color(0x1F000000)
        canvas.drawRoundRect(
            r.left - dp(2f), r.top + dp(2f), r.right + dp(2f), r.bottom + dp(4f),
            radius + dp(2f), radius + dp(2f), fillPaint
        )
    }

    private fun drawStroke(canvas: Canvas, r: RectF, radius: Float, c: Int, widthDp: Float) {
        strokePaint.strokeWidth = dp(widthDp)
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.shader = null
        strokePaint.color = c
        canvas.drawRoundRect(r, radius, radius, strokePaint)
    }

    private fun drawGlassRim(canvas: Canvas, r: RectF, radius: Float) {
        strokePaint.strokeWidth = dp(1.1f)
        strokePaint.strokeCap = Paint.Cap.BUTT
        strokePaint.shader = LinearGradient(
            r.left, r.top, r.left, r.bottom,
            intArrayOf(color(0x66FFFFFF), color(0x16FFFFFF), color(0x0AFFFFFF), color(0x26FFFFFF)),
            floatArrayOf(0f, 0.32f, 0.72f, 1f), Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(r, radius, radius, strokePaint)
        strokePaint.shader = null
    }

    private fun drawAlbumArt(canvas: Canvas, r: RectF, radius: Float, c1: Int, c2: Int) {
        gradPaint.shader = LinearGradient(
            r.left, r.top, r.right, r.bottom, intArrayOf(c1, c2), null, Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(r, radius, radius, gradPaint)
        gradPaint.shader = null
        drawNoteIcon(canvas, r.centerX(), r.centerY(), r.width() * 0.46f, color(0xF2FFFFFF))
    }

    private fun drawNoteIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, c: Int) {
        fillPaint.color = c
        val stemX = cx + size * 0.18f
        canvas.drawRoundRect(
            stemX - size * 0.07f, cy - size * 0.58f, stemX + size * 0.07f, cy + size * 0.30f,
            size * 0.07f, size * 0.07f, fillPaint
        )
        canvas.drawOval(
            cx - size * 0.48f, cy + size * 0.02f, cx - size * 0.02f, cy + size * 0.42f, fillPaint
        )
        iconPath.reset()
        iconPath.moveTo(stemX, cy - size * 0.58f)
        iconPath.quadTo(cx + size * 0.68f, cy - size * 0.42f, cx + size * 0.52f, cy - size * 0.08f)
        iconPath.lineTo(stemX, cy - size * 0.24f)
        iconPath.close()
        canvas.drawPath(iconPath, fillPaint)
    }

    private fun drawWaveform(canvas: Canvas, left: Float, centerY: Float, width: Float, height: Float, c: Int) {
        val bars = floatArrayOf(0.42f, 0.72f, 1f, 0.62f, 0.86f)
        val barW = width / 8.2f
        val gap = (width - barW * bars.size) / (bars.size - 1)
        fillPaint.color = c
        for (i in bars.indices) {
            val bh = height * bars[i]
            val x = left + i * (barW + gap)
            canvas.drawRoundRect(
                x, centerY - bh / 2f, x + barW, centerY + bh / 2f,
                barW / 2f, barW / 2f, fillPaint
            )
        }
    }

    private fun drawRing(
        canvas: Canvas, cx: Float, cy: Float, radius: Float, strokeW: Float,
        progress: Float, c: Int, track: Int
    ) {
        val rect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
        strokePaint.strokeWidth = strokeW
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.shader = null
        strokePaint.color = track
        canvas.drawArc(rect, -90f, 360f, false, strokePaint)
        strokePaint.color = c
        canvas.drawArc(rect, -90f, 360f * progress.coerceIn(0f, 1f), false, strokePaint)
        strokePaint.strokeCap = Paint.Cap.BUTT
    }

    private fun drawProgressBar(
        canvas: Canvas, left: Float, right: Float, y: Float, height: Float,
        progress: Float, track: Int, fillColor: Int
    ) {
        val r = height / 2f
        fillPaint.color = track
        canvas.drawRoundRect(left, y, right, y + height, r, r, fillPaint)
        val w = max(height, (right - left) * progress.coerceIn(0f, 1f))
        fillPaint.color = fillColor
        canvas.drawRoundRect(left, y, left + w, y + height, r, r, fillPaint)
    }

    private fun drawCircleButton(
        canvas: Canvas, cx: Float, cy: Float, radius: Float, bg: Int, icon: Int,
        playing: Boolean, iconSize: Float
    ) {
        fillPaint.color = bg
        canvas.drawCircle(cx, cy, radius, fillPaint)
        if (playing) drawPauseIcon(canvas, cx, cy, iconSize, icon)
        else drawPlayIcon(canvas, cx, cy, iconSize, icon)
    }

    private fun drawPlayIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, c: Int) {
        fillPaint.color = c
        iconPath.reset()
        iconPath.moveTo(cx - size * 0.34f, cy - size * 0.62f)
        iconPath.lineTo(cx + size * 0.66f, cy)
        iconPath.lineTo(cx - size * 0.34f, cy + size * 0.62f)
        iconPath.close()
        canvas.drawPath(iconPath, fillPaint)
    }

    private fun drawPauseIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, c: Int) {
        fillPaint.color = c
        val barW = size * 0.36f
        val gap = size * 0.22f
        canvas.drawRoundRect(
            cx - gap - barW, cy - size * 0.62f, cx - gap, cy + size * 0.62f,
            barW * 0.3f, barW * 0.3f, fillPaint
        )
        canvas.drawRoundRect(
            cx + gap, cy - size * 0.62f, cx + gap + barW, cy + size * 0.62f,
            barW * 0.3f, barW * 0.3f, fillPaint
        )
    }

    private fun drawSkip(canvas: Canvas, cx: Float, cy: Float, size: Float, c: Int, next: Boolean) {
        fillPaint.color = c
        val dir = if (next) 1f else -1f
        iconPath.reset()
        iconPath.moveTo(cx - dir * size * 0.65f, cy - size * 0.58f)
        iconPath.lineTo(cx + dir * size * 0.22f, cy)
        iconPath.lineTo(cx - dir * size * 0.65f, cy + size * 0.58f)
        iconPath.close()
        canvas.drawPath(iconPath, fillPaint)
        val barX = cx + dir * size * 0.62f
        canvas.drawRoundRect(
            barX - size * 0.12f, cy - size * 0.58f, barX + size * 0.12f, cy + size * 0.58f,
            size * 0.08f, size * 0.08f, fillPaint
        )
    }

    private fun drawDownloadIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, c: Int) {
        fillPaint.color = c
        canvas.drawRoundRect(
            cx - size * 0.16f, cy - size * 0.75f, cx + size * 0.16f, cy + size * 0.18f,
            size * 0.12f, size * 0.12f, fillPaint
        )
        iconPath.reset()
        iconPath.moveTo(cx - size * 0.55f, cy - size * 0.02f)
        iconPath.lineTo(cx, cy + size * 0.52f)
        iconPath.lineTo(cx + size * 0.55f, cy - size * 0.02f)
        iconPath.lineTo(cx + size * 0.30f, cy - size * 0.24f)
        iconPath.lineTo(cx, cy + size * 0.10f)
        iconPath.lineTo(cx - size * 0.30f, cy - size * 0.24f)
        iconPath.close()
        canvas.drawPath(iconPath, fillPaint)
        canvas.drawRoundRect(
            cx - size * 0.62f, cy + size * 0.58f, cx + size * 0.62f, cy + size * 0.78f,
            size * 0.1f, size * 0.1f, fillPaint
        )
    }

    private fun drawText(
        canvas: Canvas, s: String, x: Float, baseline: Float, sizeSp: Float, c: Int,
        bold: Boolean = false, align: Paint.Align = Paint.Align.LEFT, shadow: Boolean = false
    ) {
        val tf = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        if (shadow) {
            shadowTextPaint.textSize = sp(sizeSp)
            shadowTextPaint.typeface = tf
            shadowTextPaint.textAlign = align
            shadowTextPaint.color = color(0x99000000)
            canvas.drawText(s, x, baseline + dp(1.2f), shadowTextPaint)
        }
        textPaint.textSize = sp(sizeSp)
        textPaint.typeface = tf
        textPaint.textAlign = align
        textPaint.color = c
        canvas.drawText(s, x, baseline, textPaint)
    }

    companion object {
        /**
         * 独立预览 AGSL：圆角 SDF + 边缘弯折带 + 法线位移 + 双光源边缘高光。
         * 色散支持三通道 / 七通道对比。仅测试台使用，不参与真实胶囊渲染。
         */
        private const val LIQUID_AGSL = """
uniform shader content;
uniform float2 uSize;
uniform float2 uCenter;
uniform float uRadius;
uniform float uBendHeight;
uniform float uBendAmount;
uniform float uDispersion;
uniform float uHighlight;
uniform float uSevenTap;
uniform float3 uTint;
uniform float uTintAmount;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0, 0.0))) - r;
}

float2 boxNormal(float2 p, float2 b, float r) {
    float2 q = abs(p) - (b - float2(r));
    if (q.x > 0.0 && q.y > 0.0) {
        float2 n = normalize(max(q, float2(0.0)) * sign(p));
        return n;
    }
    if (q.x > q.y) return float2(sign(p.x), 0.0);
    return float2(0.0, sign(p.y));
}

half4 sampleThree(float2 base, float2 dir) {
    float d = uDispersion * 0.075;
    half4 cr = content.eval(base + dir * (1.0 + d));
    half4 cg = content.eval(base + dir);
    half4 cb = content.eval(base + dir * (1.0 - d));
    return half4(cr.r, cg.g, cb.b, max(max(cr.a, cg.a), cb.a));
}

half4 sampleSeven(float2 base, float2 dir) {
    float d = uDispersion * 0.16;
    float2 v = dir * d;
    half4 s0 = content.eval(base + v);
    half4 s1 = content.eval(base + v * 0.66);
    half4 s2 = content.eval(base + v * 0.33);
    half4 s3 = content.eval(base);
    half4 s4 = content.eval(base - v * 0.33);
    half4 s5 = content.eval(base - v * 0.66);
    half4 s6 = content.eval(base - v);
    float rr = s0.r * 0.22 + s1.r * 0.20 + s2.r * 0.18 + s3.r * 0.16 + s4.r * 0.11 + s5.r * 0.08 + s6.r * 0.05;
    float gg = s0.g * 0.08 + s1.g * 0.12 + s2.g * 0.17 + s3.g * 0.24 + s4.g * 0.19 + s5.g * 0.13 + s6.g * 0.07;
    float bb = s0.b * 0.05 + s1.b * 0.08 + s2.b * 0.12 + s3.b * 0.16 + s4.b * 0.22 + s5.b * 0.21 + s6.b * 0.16;
    float aa = (s0.a + s1.a + s2.a + s3.a + s4.a + s5.a + s6.a) / 7.0;
    return half4(rr, gg, bb, aa);
}

half4 main(float2 fragCoord) {
    float2 halfSize = uSize * 0.5;
    float2 local = fragCoord - uCenter;
    float sd = sdRoundBox(local, halfSize, uRadius);
    if (sd > 0.0) return half4(0.0, 0.0, 0.0, 0.0);

    float dist = max(-sd, 0.0);
    float h = max(min(uBendHeight, min(halfSize.x, halfSize.y) * 0.85), 0.001);
    float edgeT = clamp(dist / h, 0.0, 1.0);
    float x = 1.0 - edgeT;
    float bend = 1.0 - sqrt(max(0.0, 1.0 - x * x));

    float2 n = boxNormal(local, halfSize, uRadius);
    float2 off = -n * (uBendAmount * bend);
    float maxOff = min(halfSize.x, halfSize.y) * 0.55;
    float offLen = length(off);
    if (offLen > 0.00001) {
        off *= min(1.0, maxOff / offLen);
    }

    half4 col;
    if (uSevenTap > 0.5) {
        col = sampleSeven(fragCoord, off);
    } else {
        col = sampleThree(fragCoord, off);
    }

    float edge = 1.0 - edgeT;
    float2 l1 = normalize(float2(-0.62, -0.78));
    float2 l2 = normalize(float2(0.68, 0.74));
    float rim1 = pow(max(dot(n, l1), 0.0), 3.0) * edge * uHighlight;
    float rim2 = pow(max(dot(n, l2), 0.0), 4.0) * edge * uHighlight * 0.45;
    float3 light = float3(1.0, 0.98, 0.94) * (rim1 * 0.30) + float3(0.68, 0.84, 1.0) * (rim2 * 0.22);

    float3 rgb = mix(col.rgb, uTint, uTintAmount) + light;
    rgb = clamp(rgb, 0.0, 1.0);
    return half4(rgb * 0.96, 0.97);
}
"""
    }
}