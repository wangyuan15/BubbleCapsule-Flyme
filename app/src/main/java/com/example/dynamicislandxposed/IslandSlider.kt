package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * Flyme 音量条样式的细滑杆：12dp 圆角轨道 + 白色圆头，填充色与开关同为 Ui.ACCENT。
 * 只有一条，不带任何标题文字；数值由调用方用气泡浮出来。
 */
class IslandSlider(context: Context) : View(context) {

    var max: Int = 100
        set(value) {
            field = value.coerceAtLeast(1)
            if (_progress > field) _progress = field
            invalidate()
        }

    private var _progress = 0
    var progress: Int
        get() = _progress
        set(value) {
            val v = value.coerceIn(0, max)
            if (v == _progress) return
            _progress = v
            invalidate()
        }

    /** (value, fromUser) */
    var onProgressChanged: ((Int, Boolean) -> Unit)? = null
    var onStartTracking: (() -> Unit)? = null
    var onStopTracking: (() -> Unit)? = null

    private val trackH = Ui.dp(context, 12).toFloat()
    private val thumbR = Ui.dp(context, 11).toFloat()
    private val padH = Ui.dp(context, 14).toFloat()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEDEFF4.toInt() }
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.ACCENT }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val thumbRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ui.dp(context, 2).toFloat()
        color = Ui.ACCENT
    }
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (thumbR * 2 + Ui.dp(context, 12)).toInt()
        setMeasuredDimension(w, resolveSize(h, heightMeasureSpec))
    }

    private fun trackLeft() = padH
    private fun trackRight() = width - padH
    private fun fraction() = if (max <= 0) 0f else _progress.toFloat() / max

    override fun onDraw(canvas: Canvas) {
        if (width == 0) return
        val cy = height / 2f
        val l = trackLeft()
        val r = trackRight()
        rect.set(l, cy - trackH / 2f, r, cy + trackH / 2f)
        canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, bgPaint)
        val x = l + (r - l) * fraction()
        if (x > l + 0.5f) {
            rect.set(l, cy - trackH / 2f, x, cy + trackH / 2f)
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, fgPaint)
        }
        canvas.drawCircle(x, cy, thumbR, thumbPaint)
        canvas.drawCircle(x, cy, thumbR - thumbRing.strokeWidth / 2f, thumbRing)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onStartTracking?.invoke()
                update(event.x, true)
            }
            MotionEvent.ACTION_MOVE -> update(event.x, true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                update(event.x, true)
                onStopTracking?.invoke()
                performClick()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun update(x: Float, fromUser: Boolean) {
        val l = trackLeft()
        val r = trackRight()
        if (r <= l) return
        val f = ((x - l) / (r - l)).coerceIn(0f, 1f)
        val v = (f * max).toInt().coerceIn(0, max)
        if (v != _progress) {
            _progress = v
            invalidate()
            onProgressChanged?.invoke(v, fromUser)
        } else if (fromUser) {
            onProgressChanged?.invoke(v, fromUser)
        }
    }
}
