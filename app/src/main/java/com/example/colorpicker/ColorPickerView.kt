package com.example.colorpicker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.ComposeShader
import android.graphics.PorterDuff
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 颜色值：Alpha + RGB 四通道。
 *
 * 输出示例：
 *   hex      -> "#FF2684CE"（#AARRGGBB）
 *   hexRgb   -> "#2684CE"
 *   rgb      -> "rgb(38, 132, 206)"
 *   rgba     -> "rgba(38, 132, 206, 1.00)"
 */
data class ColorValue(
    val alpha: Int,
    val red: Int,
    val green: Int,
    val blue: Int
) {
    val argb: Int
        get() = Color.argb(alpha, red, green, blue)

    /** #AARRGGBB */
    val hex: String
        get() = "#${hex2(alpha)}${hex2(red)}${hex2(green)}${hex2(blue)}"

    /** #RRGGBB */
    val hexRgb: String
        get() = "#${hex2(red)}${hex2(green)}${hex2(blue)}"

    val rgb: String
        get() = "rgb($red, $green, $blue)"

    val rgba: String
        get() {
            val hundred = (alpha * 100 + 127) / 255
            return "rgba($red, $green, $blue, ${hundred / 100}.${(hundred % 100).toString().padStart(2, '0')})"
        }

    private fun hex2(v: Int): String {
        val h = Integer.toHexString(v and 0xFF)
        return (if (h.length == 1) "0$h" else h).uppercase()
    }

    companion object {
        fun from(color: Int): ColorValue = ColorValue(
            alpha = Color.alpha(color),
            red = Color.red(color),
            green = Color.green(color),
            blue = Color.blue(color)
        )
    }
}

/**
 * 一体化取色器（纯代码，无 XML 依赖，直接 new 或放进任意容器即可）。
 *
 * 结构：
 *   ┌───────────────────────────────┐
 *   │  预览色块（棋盘格 + 十六进制/RGB） │
 *   ├───────────────────────┬───────┤
 *   │                       │ 深浅条 │
 *   │       HSV 色盘         │ 亮→暗 │
 *   │                       │       │
 *   ├───────────────────────┴───────┤
 *   │ A  ─────────────── 255         │
 *   │ R  ─────────────── 255         │
 *   │ G  ─────────────── 255         │
 *   │ B  ─────────────── 255         │
 *   └───────────────────────────────┘
 *
 * 使用：
 *   val picker = ColorPickerView(this)
 *   picker.setColor(0xFF2684CE.toInt())
 *   picker.onColorChangeListener = ColorPickerView.OnColorChangeListener { value ->
 *       // value.hex / value.hexRgb / value.rgb / value.rgba / value.argb
 *   }
 *   container.addView(picker)
 */
class ColorPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    fun interface OnColorChangeListener {
        fun onColorChanged(color: ColorValue)
    }

    /** 颜色变化回调（拖动色盘/深浅条/任一通道滑杆时实时触发） */
    var onColorChangeListener: OnColorChangeListener? = null

    private val preview = PreviewView(context)
    private val wheelBar = WheelBarView(context)
    private val sliders = arrayOfNulls<SeekBar>(4)        // 0=A, 1=R, 2=G, 3=B
    private val valueLabels = arrayOfNulls<TextView>(4)
    private val channelLabels = arrayOf("A", "R", "G", "B")

    private var hue = 0f              // 0..360
    private var saturation = 0f       // 0..1
    private var value = 1f            // 0..1，深浅条控制的明度
    private var alpha = 255           // 0..255
    private var currentColor: Int = 0xFF3F51B5.toInt()
    private var updatingUi = false

    /** 当前颜色（ARGB int） */
    val selectedColor: Int
        get() = currentColor

    /** 当前颜色（四通道封装，带十六进制/RGB 输出） */
    val colorValue: ColorValue
        get() = ColorValue.from(currentColor)

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))

        addView(
            preview,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(64)
            ).apply { bottomMargin = dp(10) }
        )

        addView(
            wheelBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(260)
            ).apply { bottomMargin = dp(6) }
        )

        for (i in 0..3) addChannelRow(i)

        wheelBar.onHsvChanged = { h, s, v ->
            hue = h
            saturation = s
            value = v
            currentColor = Color.HSVToColor(alpha, floatArrayOf(hue, saturation, value))
            preview.setColor(currentColor)
            syncChannelBars()
            notifyChanged()
        }

        setColor(0xFF3F51B5.toInt(), notify = false)
    }

    /** 设置颜色（ARGB int）。notify=false 用于初始化，不触发回调。 */
    fun setColor(color: Int, notify: Boolean = false) {
        applyColor(color, notify)
    }

    /** 设置颜色（ColorValue 四通道对象）。 */
    fun setColor(value: ColorValue, notify: Boolean = false) {
        applyColor(value.argb, notify)
    }

    fun setAlpha(alpha: Int, notify: Boolean = true) {
        val c = currentColor
        applyColor(Color.argb(alpha.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c)), notify)
    }

    fun setRed(red: Int, notify: Boolean = true) {
        val c = currentColor
        applyColor(Color.argb(Color.alpha(c), red.coerceIn(0, 255), Color.green(c), Color.blue(c)), notify)
    }

    fun setGreen(green: Int, notify: Boolean = true) {
        val c = currentColor
        applyColor(Color.argb(Color.alpha(c), Color.red(c), green.coerceIn(0, 255), Color.blue(c)), notify)
    }

    fun setBlue(blue: Int, notify: Boolean = true) {
        val c = currentColor
        applyColor(Color.argb(Color.alpha(c), Color.red(c), Color.green(c), blue.coerceIn(0, 255)), notify)
    }

    private fun applyColor(color: Int, notify: Boolean) {
        currentColor = color
        alpha = Color.alpha(color)

        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        // 灰色/黑色/白色没有色调：保留上一次 hue，避免色盘指示点突然跳回红色
        if (hsv[1] > 0.0001f) hue = hsv[0]
        saturation = hsv[1]
        value = hsv[2]

        wheelBar.setHsv(hue, saturation, value)
        preview.setColor(color)
        syncChannelBars()
        if (notify) notifyChanged()
    }

    private fun notifyChanged() {
        onColorChangeListener?.onColorChanged(ColorValue.from(currentColor))
    }

    private fun syncChannelBars() {
        updatingUi = true
        val values = intArrayOf(
            Color.alpha(currentColor),
            Color.red(currentColor),
            Color.green(currentColor),
            Color.blue(currentColor)
        )
        for (i in 0..3) {
            sliders[i]?.progress = values[i]
            valueLabels[i]?.text = values[i].toString()
        }
        updatingUi = false
    }

    private fun onSliderChanged() {
        val a = sliders[0]?.progress ?: 255
        val r = sliders[1]?.progress ?: 0
        val g = sliders[2]?.progress ?: 0
        val b = sliders[3]?.progress ?: 0
        applyColor(Color.argb(a, r, g, b), notify = true)
    }

    private fun addChannelRow(index: Int) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
        }

        val name = TextView(context).apply {
            text = channelLabels[index]
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        row.addView(name, LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT))

        val seek = SeekBar(context).apply {
            max = 255
            splitTrack = false
        }
        row.addView(
            seek,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        val valueText = TextView(context).apply {
            textSize = 13f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minWidth = dp(38)
        }
        row.addView(
            valueText,
            LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        sliders[index] = seek
        valueLabels[index] = valueText

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                valueLabels[index]?.text = progress.toString()
                if (!fromUser || updatingUi) return
                onSliderChanged()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        addView(row, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ---------------------------------------------------------------------
    // 色盘 + 右侧深浅竖条
    // ---------------------------------------------------------------------
    private class WheelBarView(context: Context) : View(context) {

        var onHsvChanged: ((Float, Float, Float) -> Unit)? = null

        private val density = resources.displayMetrics.density
        private val barWidth = 28f * density
        private val gap = 16f * density
        private val pad = 4f * density

        private var cx = 0f
        private var cy = 0f
        private var radius = 0f

        private var barLeft = 0f
        private var barRight = 0f
        private var barTop = 0f
        private var barBottom = 0f

        private var hue = 0f
        private var saturation = 0f
        private var value = 1f

        private var dragMode = 0 // 0=无，1=色盘，2=明度条

        private val wheelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.BLACK
        }
        private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val barRect = RectF()
        private val clipPath = Path()
        private var barShader: Shader? = null

        fun setHsv(h: Float, s: Float, v: Float) {
            val hsChanged = h != hue || s != saturation
            hue = h
            saturation = s
            value = v
            if (hsChanged) rebuildBarShader()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            if (w <= 0 || h <= 0) return

            val availW = (w - paddingLeft - paddingRight).toFloat() - barWidth - gap
            val availH = (h - paddingTop - paddingBottom).toFloat()
            val diameter = min(availW, availH).coerceAtLeast(1f)

            radius = (diameter / 2f - pad).coerceAtLeast(1f)
            cx = paddingLeft + availW / 2f
            cy = paddingTop + availH / 2f

            barRight = w - paddingRight.toFloat()
            barLeft = barRight - barWidth
            val barH = (radius * 2f).coerceAtMost(availH)
            barTop = cy - barH / 2f
            barBottom = cy + barH / 2f

            buildWheelShader()
            rebuildBarShader()
        }

        private fun buildWheelShader() {
            if (radius <= 0f) return
            val hueColors = intArrayOf(
                Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN,
                Color.BLUE, Color.MAGENTA, Color.RED
            )
            val sweep = SweepGradient(cx, cy, hueColors, null)
            // 圆心白色 → 边缘透明：半径方向降低饱和度
            val radial = RadialGradient(
                cx, cy, radius, Color.WHITE, Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            @Suppress("DEPRECATION")
            wheelPaint.shader = ComposeShader(sweep, radial, PorterDuff.Mode.SRC_OVER)
        }

        private fun rebuildBarShader() {
            if (barBottom <= barTop) return
            val topColor = Color.HSVToColor(floatArrayOf(hue, saturation, 1f))
            barShader = LinearGradient(
                barLeft, barTop, barLeft, barBottom,
                topColor, Color.BLACK, Shader.TileMode.CLAMP
            )
            barPaint.shader = barShader
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (radius <= 0f) return

            // 1. 色盘（V=1 的 HSV 圆盘）
            canvas.drawCircle(cx, cy, radius, wheelPaint)

            // 2. 用黑色蒙层体现当前明度 V（0 → 全黑，1 → 原始色盘）
            if (value < 0.999f) {
                clipPath.reset()
                clipPath.addCircle(cx, cy, radius, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(clipPath)
                overlayPaint.color = Color.argb(
                    ((1f - value) * 255f).toInt().coerceIn(0, 255), 0, 0, 0
                )
                canvas.drawCircle(cx, cy, radius, overlayPaint)
                canvas.restore()
            }

            // 3. 色盘当前选点
            val angle = Math.toRadians(hue.toDouble())
            val ix = cx + cos(angle).toFloat() * saturation * radius
            val iy = cy + sin(angle).toFloat() * saturation * radius
            drawHandle(canvas, ix, iy, 7f * density)

            // 4. 右侧深浅竖条（顶部当前色，底部黑色）
            barRect.set(barLeft, barTop, barRight, barBottom)
            val barRadius = barWidth / 2f
            canvas.drawRoundRect(barRect, barRadius, barRadius, barPaint)

            val by = barTop + (1f - value) * (barBottom - barTop)
            drawHandle(canvas, (barLeft + barRight) / 2f, by, barWidth * 0.36f)
        }

        private fun drawHandle(canvas: Canvas, x: Float, y: Float, r: Float) {
            indicatorPaint.color = 0x66000000
            indicatorPaint.strokeWidth = 4f * density
            canvas.drawCircle(x, y, r, indicatorPaint)

            indicatorPaint.color = Color.WHITE
            indicatorPaint.strokeWidth = 2f * density
            canvas.drawCircle(x, y, r, indicatorPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val x = event.x
                    val y = event.y
                    if (inWheel(x, y)) {
                        dragMode = 1
                        parent?.requestDisallowInterceptTouchEvent(true)
                        updateWheel(x, y)
                        return true
                    }
                    if (inBar(x, y)) {
                        dragMode = 2
                        parent?.requestDisallowInterceptTouchEvent(true)
                        updateBar(y)
                        return true
                    }
                    return false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (dragMode == 1) {
                        updateWheel(event.x, event.y)
                        return true
                    }
                    if (dragMode == 2) {
                        updateBar(event.y)
                        return true
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragMode != 0) {
                        dragMode = 0
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return true
                    }
                }
            }
            return dragMode != 0
        }

        private fun inWheel(x: Float, y: Float): Boolean {
            val dx = x - cx
            val dy = y - cy
            val max = radius + 12f * density
            return dx * dx + dy * dy <= max * max
        }

        private fun inBar(x: Float, y: Float): Boolean {
            val margin = 8f * density
            return x >= barLeft - margin && x <= barRight + margin &&
                y >= barTop - margin && y <= barBottom + margin
        }

        private fun updateWheel(x: Float, y: Float) {
            val dx = x - cx
            val dy = y - cy
            var h = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            if (h < 0f) h += 360f
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            val s = (dist / radius).coerceIn(0f, 1f)

            hue = h
            saturation = s
            rebuildBarShader()
            invalidate()
            onHsvChanged?.invoke(hue, saturation, value)
        }

        private fun updateBar(y: Float) {
            val span = (barBottom - barTop).coerceAtLeast(1f)
            value = (1f - (y - barTop) / span).coerceIn(0f, 1f)
            invalidate()
            onHsvChanged?.invoke(hue, saturation, value)
        }
    }

    // ---------------------------------------------------------------------
    // 实时预览 + 十六进制 / RGB 文本
    // ---------------------------------------------------------------------
    private class PreviewView(context: Context) : View(context) {

        private val density = resources.displayMetrics.density
        private val scaledDensity = density * resources.configuration.fontScale

        private var color = Color.BLUE
        private val checkerPaint = Paint()
        private val colorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
            color = 0x22000000
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 15f * scaledDensity
            typeface = Typeface.DEFAULT_BOLD
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 11f * scaledDensity
        }
        private val rect = RectF()
        private val clipPath = Path()

        fun setColor(c: Int) {
            color = c
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            rect.set(0f, 0f, w, h)
            val corner = 14f * density
            clipPath.reset()
            clipPath.addRoundRect(rect, corner, corner, Path.Direction.CW)

            canvas.save()
            canvas.clipPath(clipPath)

            // 棋盘格：让半透明颜色也有直观预览
            val tile = 8f * density
            var y = 0f
            var row = 0
            while (y < h) {
                var x = 0f
                var col = 0
                while (x < w) {
                    checkerPaint.color = if ((row + col) % 2 == 0) 0xFFFFFFFF.toInt() else 0xFFE2E2E2.toInt()
                    canvas.drawRect(x, y, min(x + tile, w), min(y + tile, h), checkerPaint)
                    x += tile
                    col++
                }
                y += tile
                row++
            }

            // 当前颜色（ARGB）叠在棋盘格上
            colorPaint.color = color
            canvas.drawRect(rect, colorPaint)
            canvas.restore()

            canvas.drawRoundRect(rect, corner, corner, borderPaint)

            val v = ColorValue.from(color)
            val alphaRatio = v.alpha / 255f
            val brightness = (0.299f * v.red + 0.587f * v.green + 0.114f * v.blue) * alphaRatio +
                195f * (1f - alphaRatio)
            val ink = if (brightness > 150f) 0xFF101010.toInt() else Color.WHITE
            titlePaint.color = ink
            subPaint.color = ink

            val left = 14f * density
            val centerY = h / 2f
            val titleBase = centerY - 2f * density
            val subBase = centerY + subPaint.textSize + 2f * density
            canvas.drawText(v.hex, left, titleBase, titlePaint)
            canvas.drawText(
                "RGB(${v.red}, ${v.green}, ${v.blue})  A=${v.alpha}  ${v.hexRgb}",
                left, subBase, subPaint
            )
        }
    }
}