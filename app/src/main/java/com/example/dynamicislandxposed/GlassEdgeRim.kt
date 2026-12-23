package com.example.dynamicislandxposed

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.os.Build

/**
 * 系统模糊版的玻璃边缘（dev-748）。
 *
 * 背景是系统跨窗模糊（`Window#setBackgroundBlurRadius`），那层糊由 SurfaceFlinger 在合成时
 * 直接铺在窗口背后 —— 它**不产生可读纹理**，所以这里不采样任何像素，只做几何。
 *
 * 能画对的东西有三样，都是靠法线算出来的，不是贴一圈固定白边：
 *   1. 倒角亮线：贴轮廓极薄的一圈，强度随法线与「朝上」的分量变化 → 上壁亮、下壁暗；
 *   2. 弯折带体积：20dp 带宽内按 `pow(1-t, 2.2)` 衰减，让边缘到中段之间有个过渡，不是一刀切；
 *   3. 侧壁色散：左右两端法线偏水平，按左右分别偏暖/偏冷，模拟棱镜把光分开。
 *
 * 相比老的 `drawLiquidEdge`（几根写死颜色的描边），这里是连续场，带宽能真正填满；
 * 但它仍然不知道背景是什么颜色，所以亮度是「照明」而不是「折射」。
 */
internal object GlassEdgeRim {

    /** 弯折带宽：跟实验台里调的那组对齐，20dp */
    private const val BAND_DP = 20f

    private var shader: RuntimeShader? = null

    @Volatile
    private var failed = false

    @Volatile
    var lastError = ""
        private set

    fun available(): Boolean = Build.VERSION.SDK_INT >= 33 && !failed

    fun diagText(): String = when {
        Build.VERSION.SDK_INT < 33 -> "边缘=不支持(API<33)"
        failed -> "边缘=编译失败(${lastError.take(50)})"
        shader != null -> "边缘=就绪"
        else -> "边缘=未用"
    }

    fun draw(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        density: Float,
        paint: Paint,
        clip: Path
    ): Boolean {
        if (!available()) return false
        val rs = ensure() ?: return false
        var ok = false
        canvas.save()
        try {
            rs.setFloatUniform("uSize", floatArrayOf(rect.width(), rect.height()))
            rs.setFloatUniform("uCenter", floatArrayOf(rect.centerX(), rect.centerY()))
            rs.setFloatUniform("uRadius", radius)
            rs.setFloatUniform("uBand", BAND_DP * density)
            paint.shader = rs
            paint.alpha = 255
            canvas.clipPath(clip)
            canvas.drawRect(rect, paint)
            ok = true
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
            ok = false
        } finally {
            paint.shader = null
            runCatching { canvas.restore() }
        }
        return ok
    }

    private fun ensure(): RuntimeShader? {
        if (failed) return null
        shader?.let { return it }
        return runCatching {
            RuntimeShader(AGSL).also { shader = it }
        }.onFailure {
            failed = true
            lastError = it.message ?: it.javaClass.simpleName
        }.getOrNull()
    }

    private const val AGSL = """
uniform float2 uSize;
uniform float2 uCenter;
uniform float uRadius;
uniform float uBand;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0, 0.0))) - r;
}

float2 nrm(float2 lp, float2 hs, float r) {
    float e = 1.2;
    float dx = sdRoundBox(lp + float2(e, 0.0), hs, r) - sdRoundBox(lp - float2(e, 0.0), hs, r);
    float dy = sdRoundBox(lp + float2(0.0, e), hs, r) - sdRoundBox(lp - float2(0.0, e), hs, r);
    float2 g = float2(dx, dy);
    float l = length(g);
    if (l < 0.00001) { return float2(0.0, -1.0); }
    return g / l;
}

half4 main(float2 p) {
    float2 hs = uSize * 0.5;
    float2 lp = p - uCenter;
    float d = sdRoundBox(lp, hs, uRadius);
    if (d > 0.5) { return half4(0.0); }

    float dist = max(-d, 0.0);
    float hb = min(hs.x, hs.y);
    float band = min(uBand, hb * 0.9);
    float t = clamp(dist / max(band, 0.001), 0.0, 1.0);
    // 中段交给系统模糊，这里必须是全透明，否则会盖住糊出来的画面
    if (t >= 1.0) { return half4(0.0); }

    float2 n = nrm(lp, hs, uRadius);
    float up = clamp(-n.y, 0.0, 1.0);
    float down = clamp(n.y, 0.0, 1.0);
    float side = abs(n.x);
    // 左右两端（法线朝左右）整段不出高光。
    // 那里原本靠 side 补亮度再叠一道色散，横向长条胶囊上就变成两根竖直亮边，
    // 看着像胶囊被切开。端部直接淡出，只留上下壁的倒角。
    float endFade = 1.0 - smoothstep(0.40, 0.80, side);
    if (endFade <= 0.001) { return half4(0.0); }

    // 贴轮廓的极薄亮线（倒角反光）
    float rim = pow(1.0 - t, 16.0);
    // 弯折带体积：靠近边缘强，到带宽尽头收干净
    float body = pow(1.0 - t, 2.2) * (1.0 - smoothstep(0.78, 1.0, t));

    // 上壁迎光、下壁背光；侧面靠 side 补一点，让它「站」起来
    float lit = 0.28 + 0.72 * up;
    float albedo = 0.10 + 0.20 * up;

    float3 col = mix(float3(0.03, 0.03, 0.04), float3(1.0), clamp(0.20 + 0.80 * up, 0.0, 1.0));
    float a = body * albedo + rim * (0.14 + 0.34 * lit);

    // 下壁压一点暗，做出玻璃壁的吸收，别让底边发白
    a += down * body * 0.10;
    col = mix(col, float3(0.02, 0.02, 0.03), down * body * 0.45);

    a *= endFade;
    a = clamp(a, 0.0, 0.85);
    return half4(col * a, a);
}
"""
}