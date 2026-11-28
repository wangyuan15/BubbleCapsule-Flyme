package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * 收起后停靠在顶部中间的「转圈花朵」。
 *
 * 有应用图标时：一圈应用图标绕着花心缓慢旋转，图标数就是收纳的应用数；
 * 没有图标（拿不到）时退回 6 片花瓣。花心显示未读条数。
 */
class FlowerView(context: Context) : View(context) {

    private val petalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    // 唱片与应用图标环反向转：唱片逆时针、图标顺时针。
    // 两个角度分开算，不能再用一个 rotation 同时驱动，否则只能同向。
    private var discAngle = 0f
    private var iconAngle = 0f
    private var spinning = false
    private var lastFrameAt = 0L

    private val petalCount = 6
    private val recordArt: Bitmap? = RecordArt.get(context)

    /** 播放器还「收在这朵花里」并且真的在放：false 时不出唱片盘（暂停/停止就不该挂一朵唱片） */
    private var mediaActive = true

    fun setMediaActive(active: Boolean) {
        if (mediaActive == active) return
        mediaActive = active
        invalidate()
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var badge = 0
    private var icons: List<Drawable> = emptyList()
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // 盘面改成浅色毛玻璃后，白字看不见：角标改深色
        color = GlassPlate.badgeTextColor
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val spinLoop = object : Runnable {
        override fun run() {
            if (!spinning) return
            val now = android.os.SystemClock.uptimeMillis()
            if (lastFrameAt != 0L) {
                val dt = (now - lastFrameAt).coerceAtMost(64L)
                // 7.2s 一圈，方向相反；两者不是整数倍，避免每圈固定咬合
                discAngle = (discAngle - dt * 360f / 7200f + 360f) % 360f
                iconAngle = (iconAngle + dt * 360f / 9500f) % 360f
            }
            lastFrameAt = now
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setBadge(count: Int) {
        badge = count.coerceIn(0, 99)
        invalidate()
    }

    /** 传进来几个应用图标，就绕着花心排几个 */
    /** 当前拿到的应用图标数，诊断用 */
    val iconCount: Int get() = icons.size

    fun setAppIcons(source: List<Drawable>) {
        icons = source.take(petalCount)
        invalidate()
    }

    fun startSpin() {
        spinning = true
        lastFrameAt = 0L
        removeCallbacks(spinLoop)
        // 花朵普遍是 GONE → VISIBLE 的切换，这里用 post 起一帧，保证重新上屏后一定在转
        post(spinLoop)
    }

    fun stopSpin() {
        spinning = false
        removeCallbacks(spinLoop)
        lastFrameAt = 0L
        discAngle = 0f
        iconAngle = 0f
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (spinning) startSpin()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && spinning) startSpin()
    }

    override fun onDetachedFromWindow() {
        stopSpin()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        // 盘面已透明，画布可以吃满：0.98 让图标环贴到最外缘
        val radius = minOf(width, height) / 2f * 0.98f

        val showIconRing = icons.isNotEmpty() && badge > 0
        val showRecord = mediaActive
        // 什么都没有：连花瓣都不画（窗口会被调用方收掉或留作透明热区）
        if (!showIconRing && !showRecord && badge <= 0) return

        // ① 唱片在最底层：逆时针
        if (showRecord) drawRecord(canvas, cx, cy, radius)

        // ② 应用图标环叠在唱片上：顺时针；图标自身反向抵消，保持直立
        if (showIconRing) {
            drawIconRing(canvas, cx, cy, radius, iconAngle)
        } else if (!showRecord) {
            // 没有唱片、也没有图标（取不到图标）：退回花瓣
            drawPetals(canvas, cx, cy, radius)
        }

        // ③ 中心角标固定不转
        if (badge > 0) {
            val hubR = radius * 0.24f
            if (!showRecord) {
                // 浅色盘上角标压一个白圆 + 一圈淡边，深色数字才清楚
                petalPaint.color = GlassPlate.hubColor
                canvas.drawCircle(cx, cy, hubR, petalPaint)
                val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = radius * 0.02f
                    color = GlassPlate.hubRimColor
                }
                canvas.drawCircle(cx, cy, hubR - rim.strokeWidth / 2f, rim)
            }
            badgePaint.textSize = hubR * 1.25f
            val baseline = cy - (badgePaint.descent() + badgePaint.ascent()) / 2f
            canvas.drawText(badge.toString(), cx, baseline, badgePaint)
        }
    }

    /** 唱片：整圆铺满盘面，逆时针；角标由 onDraw 统一画在中心 */
    private fun drawRecord(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        canvas.save()
        canvas.rotate(discAngle, cx, cy)
        val art = recordArt
        if (art != null) {
            val dst = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawBitmap(art, null, dst, artPaint)
        } else {
            drawVinylRecord(canvas, cx, cy, radius)
        }
        canvas.restore()
        // 盘沿压一圈暗光，贴到任何底色上都不发硬
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.03f
            color = Color.parseColor("#44000000")
        }
        canvas.drawCircle(cx, cy, radius - rim.strokeWidth / 2f, rim)
    }

    private fun drawIconRing(canvas: Canvas, cx: Float, cy: Float, radius: Float, angle: Float) {
        val count = icons.size
        // 图标贴着「外盘内壁」排：环半径 = R − 图标半径，圆环外缘正好压在盘沿上。
        // 尺寸也放大（0.38R → 0.50R）：盘面透明后不需要留底盘边距，图标能占满一圈。
        val hasRecord = mediaActive
        val iconSize = (radius * when {
            count <= 1 -> 0.56f          // 只有一个：直接放到中间偏外，别缩成小点
            hasRecord -> 0.34f           // 叠在唱片上：略收，避免挡住唱片纹路
            else -> 0.50f
        }).toInt()
        val ring = if (hasRecord) radius - iconSize / 2f - radius * 0.04f
        else radius - iconSize / 2f
        for (i in 0 until count) {
            val itemAngle = angle + i * 360f / count
            val rad = Math.toRadians(itemAngle.toDouble())
            val x = cx + ring * Math.cos(rad).toFloat()
            val y = cy + ring * Math.sin(rad).toFloat()
            val d = icons[i]
            canvas.save()
            canvas.rotate(-angle, x, y) // 图标本身保持直立，只有位置顺时针绕圈
            d.setBounds(
                (x - iconSize / 2f).toInt(),
                (y - iconSize / 2f).toInt(),
                (x + iconSize / 2f).toInt(),
                (y + iconSize / 2f).toInt()
            )
            d.draw(canvas)
            canvas.restore()
        }
    }

    /** 黑胶唱片：暗盘面 + 同心纹槽 + 一道随旋转走的反光 */
    private fun drawVinylRecord(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        disc.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(Color.parseColor("#1C1C27"), Color.parseColor("#111118"), Color.parseColor("#050508")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, disc)

        // 纹槽
        val groove = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = r * 0.012f
            color = Color.parseColor("#14FFFFFF")
        }
        var rr = r * 0.94f
        var i = 0
        while (rr > r * 0.34f && i < 12) {
            canvas.drawCircle(cx, cy, rr, groove)
            rr -= r * 0.055f
            i++
        }

        // 边缘压一圈深色，边界更干净
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = r * 0.02f
            color = Color.parseColor("#33000000")
        }
        canvas.drawCircle(cx, cy, r - strokeWidthHalf(edge), edge)

        // 反光：只画一道窄楔形，跟着旋转走。
        // 之前是一条铺满整盘的对角渐变，等于把整个盘面都照亮了，看不出「一道光」。
        canvas.save()
        // 外层 drawRecord 已按 discAngle 整体旋转过，这里不再重复转
        val halfDeg = 13f
        val rad = Math.toRadians(halfDeg.toDouble())// 楔形半角
        val wedge = Path().apply {
            moveTo(cx, cy)
            lineTo(cx + r * Math.cos(-rad).toFloat(), cy + r * Math.sin(-rad).toFloat())
            arcTo(RectF(cx - r, cy - r, cx + r, cy + r), -halfDeg, halfDeg * 2f, false)
            close()
        }
        val mid = r * 0.52f
        val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx + mid * Math.cos(-rad).toFloat(), cy + mid * Math.sin(-rad).toFloat(),
                cx + mid * Math.cos(rad).toFloat(), cy + mid * Math.sin(rad).toFloat(),
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#30FFFFFF"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(wedge, sheen)
        canvas.restore()

        // 中心孔
        val hub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0B0B10")
        }
        canvas.drawCircle(cx, cy, r * 0.30f, hub)
        val hubRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = r * 0.014f
            color = Color.parseColor("#1FFFFFFF")
        }
        canvas.drawCircle(cx, cy, r * 0.30f, hubRing)

        if (badge > 0) {
            badgePaint.textSize = r * 0.34f
            val baseline = cy - (badgePaint.descent() + badgePaint.ascent()) / 2f
            canvas.drawText(badge.toString(), cx, baseline, badgePaint)
        }
    }

    private fun strokeWidthHalf(p: Paint): Float = p.strokeWidth / 2f

    private fun drawPetals(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val petalHalfWidth = radius * 0.20f
        for (i in 0 until petalCount) {
            canvas.save()
            canvas.rotate(i * 360f / petalCount, cx, cy)
            val alpha = 0.55f + 0.45f * (i.toFloat() / petalCount)
            petalPaint.color = Color.argb((alpha * 255).toInt(), 255, 255, 255)
            rect.set(cx - petalHalfWidth, cy - radius, cx + petalHalfWidth, cy)
            canvas.drawOval(rect, petalPaint)
            canvas.restore()
        }
    }
}
