package com.example.dynamicislandxposed

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build

/**
 * dev-1391 §19.562：编辑页统一平涂材质的单次绘制 AGSL。
 *
 * 一次 drawRoundRect 同时输出：
 *  - solidTint 底色（alpha 已由调用方按 宿主 alpha × solidTint alpha 预乘）；
 *  - Qyin 主光（左上→右下斜向柔光带）；
 *  - Qyin 背光冷光（右下背光侧窄冷光）。
 *
 * 结果与旧「先 fill 纯色、再 drawCoat 主光+背光」逐层 SRC_OVER 等价，但只发一次绘制。
 * 若 RuntimeShader 不可用或编译失败，调用方回退旧两段绘制。
 */
internal object EditFlatQyinGpu {

    @Volatile
    private var failed = false
    @Volatile
    var lastError: String = ""
        private set

    private var shader: RuntimeShader? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var initTried = false

    fun available(): Boolean = Build.VERSION.SDK_INT >= 33 && !failed

    private fun ensureShader(): RuntimeShader? {
        if (Build.VERSION.SDK_INT < 33 || failed) return null
        shader?.let { return it }
        if (initTried) return null
        initTried = true
        return try {
            val rs = RuntimeShader(SHADER)
            shader = rs
            rs
        } catch (t: Throwable) {
            failed = true
            lastError = (t.message ?: t.javaClass.simpleName).take(80)
            null
        }
    }

    /**
     * @param solidColor 已预乘宿主 alpha 的 ARGB 底色（alpha 分量已是最终有效 alpha）
     * @param coatAlpha  Qyin 光感强度（clarity/100 × 0.6 × 有效底色 alpha）
     */
    fun draw(
        canvas: Canvas,
        w: Int,
        h: Int,
        radius: Float,
        solidColor: Int,
        coatAlpha: Float
    ): Boolean {
        if (w <= 0 || h <= 0) return false
        val rs = ensureShader() ?: return false
        return try {
            val a = ((solidColor ushr 24) and 255) / 255f
            if (a <= 0.004f) return false
            val r = ((solidColor ushr 16) and 255) / 255f
            val g = ((solidColor ushr 8) and 255) / 255f
            val b = (solidColor and 255) / 255f
            rs.setFloatUniform("uSize", w.toFloat(), h.toFloat())
            rs.setFloatUniform("uSolid", r, g, b, a)
            rs.setFloatUniform("uCoat", coatAlpha.coerceIn(0f, 1f))
            paint.shader = rs
            paint.alpha = 255
            paint.colorFilter = null
            val rr = radius.coerceIn(0f, minOf(w, h) * 0.5f)
            canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), rr, rr, paint)
            true
        } catch (t: Throwable) {
            failed = true
            lastError = (t.message ?: t.javaClass.simpleName).take(80)
            runCatching { paint.shader = null }
            false
        } finally {
            runCatching { paint.shader = null }
        }
    }

    private const val SHADER = """
uniform float2 uSize;
uniform float4 uSolid;
uniform float uCoat;

float4 over(float4 src, float4 dst) {
    float a = src.a + dst.a * (1.0 - src.a);
    float3 rgb = (src.rgb * src.a + dst.rgb * dst.a * (1.0 - src.a)) / max(a, 0.00001);
    return float4(rgb, a);
}

float4 mainGrad(float t) {
    float4 c0 = float4(1.0, 1.0, 1.0, 0.0);
    float4 c1 = float4(1.0, 1.0, 1.0, 0.30196);
    float4 c2 = float4(1.0, 1.0, 1.0, 0.18824);
    float4 c3 = float4(1.0, 1.0, 1.0, 0.07843);
    float4 c4 = float4(1.0, 1.0, 1.0, 0.0);
    float4 c5 = float4(1.0, 1.0, 1.0, 0.0);
    float4 c6 = float4(0.83137, 0.92549, 1.0, 0.07059);
    float4 c7 = float4(0.83137, 0.92549, 1.0, 0.0);
    if (t < 0.10) { return mix(c0, c1, t / 0.10); }
    if (t < 0.25) { return mix(c1, c2, (t - 0.10) / 0.15); }
    if (t < 0.47) { return mix(c2, c3, (t - 0.25) / 0.22); }
    if (t < 0.65) { return mix(c3, c4, (t - 0.47) / 0.18); }
    if (t < 0.76) { return mix(c4, c5, (t - 0.65) / 0.11); }
    if (t < 0.92) { return mix(c5, c6, (t - 0.76) / 0.16); }
    return mix(c6, c7, (t - 0.92) / 0.08);
}

float4 backGrad(float t) {
    float4 b0 = float4(0.84706, 0.93333, 1.0, 0.0);
    float4 b1 = float4(0.84706, 0.93333, 1.0, 0.12157);
    float4 b2 = float4(0.84706, 0.93333, 1.0, 0.2);
    float4 b3 = float4(0.84706, 0.93333, 1.0, 0.0);
    if (t < 0.32) { return mix(b0, b1, t / 0.32); }
    if (t < 0.80) { return mix(b1, b2, (t - 0.32) / 0.48); }
    return mix(b2, b3, (t - 0.80) / 0.20);
}

half4 main(float2 p) {
    float w = uSize.x;
    float h = uSize.y;
    // 主光：从 (w*0.04, 0) 到 (w*0.72, h) 的线性渐变。
    float2 a1 = float2(w * 0.04, 0.0);
    float2 b1 = float2(w * 0.72, h);
    float2 d1 = b1 - a1;
    float t1 = clamp(dot(p - a1, d1) / max(dot(d1, d1), 0.0001), 0.0, 1.0);
    // 背光：从 (w*0.32, h) 到 (w, h*0.65) 的线性渐变。
    float2 a2 = float2(w * 0.32, h);
    float2 b2 = float2(w, h * 0.65);
    float2 d2 = b2 - a2;
    float t2 = clamp(dot(p - a2, d2) / max(dot(d2, d2), 0.0001), 0.0, 1.0);

    float4 base = float4(uSolid.rgb, uSolid.a);
    float4 m = mainGrad(t1);
    m.a = m.a * uCoat;
    float4 bk = backGrad(t2);
    bk.a = bk.a * uCoat;

    float4 res = over(m, base);
    res = over(bk, res);
    return half4(res.rgb * res.a, res.a);
}
"""
}
