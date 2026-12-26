package com.example.dynamicislandxposed

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.abs

/**
 * dev-1036 §19.194：Qyin Liquid Glass 选择性移植（只取 MIT 的 Android 光学思路，独立 Kotlin 实现）。
 *
 * 只负责「光感层」：
 * - 定向主高光：光源默认从左上方来，顶部偏左一团柔和亮区；
 * - 背光侧次级反光：右下缘一条很淡的冷色反射；
 * - 指尖光晕：按住时跟随手指的柔和径向高光（由 [GlassTouchGlow] 驱动）。
 *
 * 不改折射位移、不改磨砂/透镜/快照三开关，也不替换 [GlassGpu] 主着色器。
 * 所有 shader 只在几何变化时重建，拖动/按压期间不产生新对象。
 */
internal class QyinGlassFx {

    private val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var coatLeft = Float.NaN
    private var coatTop = Float.NaN
    private var coatW = Float.NaN
    private var coatH = Float.NaN
    private var mainShader: LinearGradient? = null
    private var backShader: LinearGradient? = null

    private var glintX = Float.NaN
    private var glintY = Float.NaN
    private var glintR = Float.NaN
    private var glintShader: RadialGradient? = null

    /**
     * 画 Qyin 光感涂层。调用方必须已经准备好 [pillPath]（胶囊轮廓），
     * 且只在非经典玻璃、玻璃路径真正绘制时调用。
     */
    fun drawCoat(canvas: Canvas, r: RectF, pillPath: Path, alphaScale: Float = 1f) {
        val w = r.width()
        val h = r.height()
        if (w <= 2f || h <= 2f) return
        if (coatLeft != r.left || coatTop != r.top || coatW != w || coatH != h) {
            coatLeft = r.left
            coatTop = r.top
            coatW = w
            coatH = h
            // 主光：左上方斜向掠过的一条柔光带；用线性渐变避免在宽胶囊上出现大圆斑边。
            mainShader = LinearGradient(
                r.left + w * 0.04f, r.top,
                r.left + w * 0.72f, r.bottom,
                intArrayOf(
                    0x00FFFFFF, 0x4DFFFFFF, 0x30FFFFFF, 0x14FFFFFF,
                    0x00FFFFFF, 0x00FFFFFF, 0x12D4ECFF, 0x00D4ECFF
                ),
                floatArrayOf(0f, 0.10f, 0.25f, 0.47f, 0.65f, 0.76f, 0.92f, 1f),
                Shader.TileMode.CLAMP
            )
            // 次级反光：右下背光侧的窄冷光，比主光淡得多，只负责勾出玻璃厚度。
            backShader = LinearGradient(
                r.left + w * 0.32f, r.bottom,
                r.right, r.bottom - h * 0.35f,
                intArrayOf(0x00D8EEFF, 0x1FD8EEFF, 0x33D8EEFF, 0x00D8EEFF),
                floatArrayOf(0f, 0.32f, 0.80f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val save = canvas.save()
        val aMul = alphaScale.coerceIn(0f, 1f)
        try {
            canvas.clipPath(pillPath)
            mainPaint.shader = mainShader
            mainPaint.alpha = (255f * aMul).toInt().coerceIn(0, 255)
            canvas.drawRect(r, mainPaint)
            backPaint.shader = backShader
            backPaint.alpha = (255f * aMul).toInt().coerceIn(0, 255)
            canvas.drawRect(r, backPaint)
        } finally {
            mainPaint.shader = null
            backPaint.shader = null
            canvas.restoreToCount(save)
        }
    }

    /**
     * 指尖光晕：局部坐标 (localX, localY) 来自屏幕 rawX/rawY 减去本胶囊屏幕原点。
     * dev-1040 §19.204：只保留指尖冷蓝光晕（白芯→冷蓝→透明），不再铺整面柔光或内缘亮边。
     * [intensity] 0..1 由 [GlassTouchGlow] 的渐变提供；[shine] 0..100 来自设置滑杆。
     * 只画在 [pillPath] 内部，且仅当触点在本胶囊 [r] 内时才绘制（只有被按的那一颗亮）。
     */
    fun drawGlint(
        canvas: Canvas,
        r: RectF,
        pillPath: Path,
        localX: Float,
        localY: Float,
        density: Float,
        intensity: Float,
        shine: Int
    ) {
        if (intensity <= 0.002f || shine <= 0) return
        if (localX < r.left || localX > r.right || localY < r.top || localY > r.bottom) return
        val rad = 96f * density
        if (glintX.isNaN() || glintY.isNaN() || glintR != rad ||
            abs(glintX - localX) > 0.35f || abs(glintY - localY) > 0.35f
        ) {
            glintX = localX
            glintY = localY
            glintR = rad
            glintShader = RadialGradient(
                localX, localY, rad,
                intArrayOf(0xE6FFFFFF.toInt(), 0x6686D7FF, 0x00A8E4FF),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val scale = (intensity * (shine.coerceIn(0, 100) / 100f)).coerceIn(0f, 1f)
        if (scale <= 0.002f) return
        val save = canvas.save()
        try {
            canvas.clipPath(pillPath)
            glintPaint.shader = glintShader
            glintPaint.alpha = (255f * scale).toInt().coerceIn(0, 255)
            canvas.drawCircle(localX, localY, rad, glintPaint)
        } finally {
            glintPaint.shader = null
            canvas.restoreToCount(save)
        }
    }
}