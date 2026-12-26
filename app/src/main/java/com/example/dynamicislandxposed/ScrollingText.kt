package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/**
 * 循环跑马灯文字：文本比控件宽时按固定速度滚动，滚动完回到开头。
 */
class ScrollingText(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var text = ""
    private var offset = 0f
    private var lastTick = 0L
    private var running = false

    var textSizeSp: Float = 15f
        set(value) {
            field = value
            paint.textSize = value * resources.displayMetrics.scaledDensity
            requestLayout()
            invalidate()
        }

    var textColorInt: Int = Color.WHITE
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    var bold: Boolean = false
        set(value) {
            field = value
            paint.isFakeBoldText = value
            invalidate()
        }

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val now = android.os.SystemClock.uptimeMillis()
            val dt = if (lastTick == 0L) 0f else (now - lastTick).toFloat()
            lastTick = now
            val textWidth = paint.measureText(text)
            val viewWidth = (width - paddingLeft - paddingRight).toFloat()
            if (textWidth > viewWidth) {
                offset += 0.040f * dt * resources.displayMetrics.density // 约 40dp/s
                val cycle = textWidth + viewWidth * 0.25f
                if (offset > cycle) offset = 0f
                invalidate()
            } else {
                offset = 0f
            }
            postDelayed(this, 16)
        }
    }

    init {
        paint.color = textColorInt
        paint.textSize = textSizeSp * resources.displayMetrics.scaledDensity
    }

    fun currentText(): String = text

    fun setContent(value: String) {
        if (value == text) return
        text = value
        offset = 0f
        invalidate()
        syncTicker()
    }

    private fun syncTicker() {
        val needScroll = paint.measureText(text) > (width - paddingLeft - paddingRight)
        if (needScroll && !running) {
            running = true
            lastTick = 0L
            post(ticker)
        } else if (!needScroll && running) {
            running = false
            removeCallbacks(ticker)
            offset = 0f
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        running = false
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    /**
     * 自绘文字也要跟玻璃走：浅底换深字、深底换白字。
     *
     * `GlassStyle.walkText` 只认 TextView，这层是 Canvas.drawText 画的，扫不到，
     * 所以在这里自己采一次背景亮度。跟着快照版本号走，1.5 秒兜底一次，
     * 不会每帧都去数像素。
     */
    var autoTone: Boolean = true

    private var toneAt = 0L
    private var toneEpoch = Int.MIN_VALUE

    private fun applyAutoTone() {
        if (!autoTone) return
        // dev-935/936：经典玻璃/磨砂/快照三开关全关时，胶囊纯黑底，自绘滚动字幕固定纯白
        if (GlassStyle.forceWhiteText(context)) {
            if (paint.color != Color.WHITE) {
                paint.color = Color.WHITE
                invalidate()
            }
            return
        }
        val epoch = GlassSnapshot.epoch
        val now = android.os.SystemClock.elapsedRealtime()
        if (epoch == toneEpoch && now - toneAt < 1500L) return
        toneEpoch = epoch
        toneAt = now
        if (width <= 0 || height <= 0) return
        // dev-925：跟 TextView 同一条口径 —— 所在行采样到的实际明暗优先（没有就用快照采样），
        // 状态栏信号只兜底；否则白图标状态栏会把浅色自定义胶囊的字/图标都压成白色。
        val light = GlassStyle.resolvedLightFor(this)
        val c = if (light) 0xFF101014.toInt() else 0xFFFFFFFF.toInt()
        if (paint.color != c) {
            paint.color = c
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        applyAutoTone()
        if (text.isEmpty()) return
        val textWidth = paint.measureText(text)
        val viewWidth = width - paddingLeft - paddingRight
        val contentHeight = (height - paddingTop - paddingBottom).toFloat()
        val textHeight = paint.descent() - paint.ascent()
        val baseline = paddingTop + (contentHeight - textHeight) / 2f - paint.ascent()

        canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        if (textWidth <= viewWidth) {
            canvas.drawText(text, paddingLeft.toFloat(), baseline, paint)
        } else {
            val x = paddingLeft - offset
            canvas.drawText(text, x, baseline, paint)
            val second = x + textWidth + viewWidth * 0.25f
            if (second < width) canvas.drawText(text, second, baseline, paint)
        }
        canvas.restore()
    }
}
