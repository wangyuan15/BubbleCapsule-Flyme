package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * Flyme 音量条样式的细滑杆：12dp 圆角轨道 + 蓝色圆头。
 * 只有一条，不带任何标题文字；数值由调用方用气泡浮出来。
 * dev-896：用户要求滑杆统一改蓝色（不再跟开关墨绿同色）。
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
    private val sliderBlue = 0xFF2F9BFF.toInt()
    private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = sliderBlue }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = sliderBlue }
    private val thumbRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Ui.dp(context, 2).toFloat()
        color = 0xFFFFFFFF.toInt()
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
                anchorX = event.x
                anchorProgress = _progress
                dragging = false
                onStartTracking?.invoke()
                // 按下不动值：等手指真的移开再开始跟手
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    if (kotlin.math.abs(event.x - anchorX) < minStepPx) return true
                    dragging = true
                }
                updateRelative(event.x)
            }
            MotionEvent.ACTION_UP -> {
                // 没拖动 = 点按：按位置直接跳（拖过就保持相对结果，别在抬手瞬间又跳一次）
                if (!dragging) updateAbsolute(event.x) else updateRelative(event.x)
                dragging = false
                onStopTracking?.invoke()
                performClick()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                onStopTracking?.invoke()
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /**
     * 按下时的锚点。拖动走「相对锚点」，不再按手指的绝对位置算 ——
     * 以前按下就地跳值，加上 0.5dp 一档（一屏 480 格），手指一碰就窜好几档，根本对不准。
     * 现在：按住后平移多少走多少，且每格至少要走 [MIN_STEP_PX] 才动一格（抖动被吃掉）；
     * 想大范围挪就点一下轨道，点按仍然按绝对位置跳。
     */
    private var anchorX = 0f
    private var anchorProgress = 0
    private var dragging = false

    /** 一格最少要走的像素：太小会被手指抖动带着跳 */
    private val minStepPx = 3f

    private fun stepPx(): Float {
        val l = trackLeft()
        val r = trackRight()
        if (r <= l || max <= 0) return minStepPx
        val perStep = (r - l).toFloat() / max
        return kotlin.math.max(perStep, minStepPx)
    }

    /** 点按：直接跳到手指按下的位置（大范围移动用这个） */
    private fun updateAbsolute(x: Float) {
        val l = trackLeft()
        val r = trackRight()
        if (r <= l) return
        val f = ((x - l) / (r - l)).coerceIn(0f, 1f)
        val v = (f * max).toInt().coerceIn(0, max)
        if (v != _progress) {
            _progress = v
            invalidate()
            onProgressChanged?.invoke(v, true)
        }
    }

    /** 拖动：相对按下时的值加减格数 */
    private fun updateRelative(x: Float) {
        val dx = x - anchorX
        val steps = (dx / stepPx()).toInt()
        val v = (anchorProgress + steps).coerceIn(0, max)
        if (v != _progress) {
            _progress = v
            invalidate()
            onProgressChanged?.invoke(v, true)
        }
    }
}
