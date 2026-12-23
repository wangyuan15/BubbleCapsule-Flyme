package com.example.dynamicislandxposed

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.os.Build
import android.os.SystemClock

/**
 * GPU 折射（AGSL，API 33+）。
 *
 * 有像素的时候用它：把背景纹理按「圆角矩形距离场 + 法线 + 弯折带」做真实位移，
 * 玻璃里看到的是被弯折过的背景，不是一张贴图。
 *
 * 像素来源现在是**静态快照**（`GlassSnapshot`），不再依赖录屏。
 * 没有快照时（纯系统模糊）走 [GlassEdgeRim]，那里不采样任何纹理。
 *
 * 几条踩过的坑都写在下面：
 * - 作为 `Paint.setShader` 编译等于 shader 阶段，**不允许 discard**，出界要返回全透明；
 * - `setInputBuffer` 要求 BitmapShader 是 CLAMP 且没有 localMatrix，采样坐标自己换算；
 * - 弯折带必须窄于半高的 0.85，否则上下两条带在垂直中线打架，出现横向错位接缝。
 */
internal object GlassGpu {

    /** 折射率：玻璃 1.5 左右，取偏实的一档 */
    private const val IOR = 1.55f

    /** 玻璃厚度（dp）：决定边缘位移的量级 */
    private const val THICK_DP = 43f

    /** 弯折带宽（dp）：贴边多宽的范围内开始弯 */
    private const val BAND_DP = 20f

    /** 采样前先低通的半径（屏幕像素）：快照本身已经糊过，这里只要抹掉色带 */
    private const val BLUR_PX = 4f

    /** 边缘菲涅尔提亮强度（可被设置页覆盖） */
    private const val FRES = 0.22f

    private var shader: RuntimeShader? = null
    private var bitmapShader: BitmapShader? = null
    private var boundBitmap: Bitmap? = null
    /** dev-880：双缓冲 A/B 两张图各自保一份 RuntimeShader，避免每次截帧切图都 setInputBuffer 导致一帧抖 */
    private val shaderCache = ArrayList<Pair<Bitmap, RuntimeShader>>()

    @Volatile
    private var failed = false

    @Volatile
    var lastError = ""
        private set

    /** 最近一次真正喂给 shader 的常量，只给诊断看：位移为 0 时一眼能看出是哪一项归零 */
    @Volatile
    var lastUniforms = ""
        private set

    /** 窄的那类（注入行）单独记一份，跟音乐胶囊那种宽的分开，才好对比差在哪 */
    @Volatile
    var lastRowUniforms = ""
        private set

    /** dev-1007：诊断串不再每行每帧 String.format，最多 5 次/秒 */
    private var lastDiagAt = 0L

    fun available(): Boolean = Build.VERSION.SDK_INT >= 33 && !failed

    fun diagText(): String = when {
        Build.VERSION.SDK_INT < 33 -> "GPU=不支持(API<33)"
        failed -> "GPU=编译失败(${lastError.take(50)})"
        shader != null || shaderCache.isNotEmpty() -> "GPU=就绪"
        else -> "GPU=未用"
    }

    /**
     * 画一块折射玻璃。返回 false 表示没画，调用方退回条带/仿射。
     *
     * @param texScale 纹理像素 / 屏幕像素
     * @param offsetX  胶囊左上角在屏幕上的 X
     */
    fun draw(
        canvas: Canvas,
        rect: RectF,
        radius: Float,
        bmp: Bitmap,
        texScale: Float,
        offsetX: Float,
        offsetY: Float,
        density: Float,
        paint: Paint,
        clip: Path,
        edgeOnly: Boolean = false,
        thickDp: Float = THICK_DP,
        ior: Float = IOR,
        bandDp: Float = BAND_DP,
        fres: Float = FRES,
        fullBand: Boolean = false,
        alpha: Float = 1f,
        disp: Float = 0.020f,
        hard: Float = 0f,
        tintColor: Int = 0
    ): Boolean {
        if (!available()) return false
        val rs = ensureShader(bmp) ?: return false
        var ok = false
        canvas.save()
        try {
            // 圆角半径必须夹到半高以内。
            // 调用方为了「整颗都是胶囊形」传的是 1000*density（2750px），
            // 而一行胶囊半高只有 66px —— 半径大过半高时 sdRoundBox 会算出一个
            // 恒为正的距离，shader 从头到尾 return 透明，等于这层根本没画。
            val rClamped = radius.coerceAtMost(minOf(rect.width(), rect.height()) * 0.5f)
            // dev-1007：用基础类型重载，不再每行每帧 new 多个 floatArrayOf
            rs.setFloatUniform("uSize", rect.width(), rect.height())
            rs.setFloatUniform("uCenter", rect.centerX(), rect.centerY())
            rs.setFloatUniform("uRadius", rClamped)
            rs.setFloatUniform("uThick", thickDp * density)
            rs.setFloatUniform("uIor", ior)
            rs.setFloatUniform("uBand", bandDp * density)
            rs.setFloatUniform("uFres", fres)
            rs.setFloatUniform("uAlpha", alpha)
            rs.setFloatUniform("uDisp", disp)
            rs.setFloatUniform("uHard", hard)
            rs.setFloatUniform("uOffset", offsetX, offsetY)
            rs.setFloatUniform("uTexScale", texScale)
            rs.setFloatUniform("uEdgeOnly", if (edgeOnly) 1f else 0f)
            rs.setFloatUniform("uFullBand", if (fullBand) 1f else 0f)
            val tintA = ((tintColor ushr 24) and 255) / 255f
            val tintR = ((tintColor ushr 16) and 255) / 255f
            val tintG = ((tintColor ushr 8) and 255) / 255f
            val tintB = (tintColor and 255) / 255f
            rs.setFloatUniform("uTint", tintR, tintG, tintB, tintA)

            val nowDiag = SystemClock.elapsedRealtime()
            if (lastUniforms.isEmpty() || nowDiag - lastDiagAt >= 200L) {
                lastDiagAt = nowDiag
                val kNow = (thickDp * density) * (1f - 1f / ior.coerceAtLeast(1.001f))
                val uni = "sz=${"%.0f".format(rect.width())}x${"%.0f".format(rect.height())}" +
                    " fb=${if (fullBand) 1 else 0}" +
                    " r=${"%.1f".format(rClamped)}" +
                    " th=${"%.1f".format(thickDp * density)}" +
                    " n=${"%.2f".format(ior)}" +
                    " k=${"%.1f".format(kNow)}" +
                    " band=${"%.1f".format(bandDp * density)}" +
                    " den=${"%.2f".format(density)}" +
                    " off=${"%.0f".format(offsetX)},${"%.0f".format(offsetY)}" +
                    " tint=#${"%06X".format(tintColor and 0xFFFFFF)}@${"%.2f".format(tintA)}"
                lastUniforms = uni
                if (rect.width() < 400f) lastRowUniforms = uni
            }
            paint.shader = rs
            paint.alpha = 255
            paint.colorFilter = null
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

    private fun ensureShader(bmp: Bitmap): RuntimeShader? {
        if (failed) return null
        // dev-880：按 bitmap 身份缓存（sharp 双缓冲 A/B 两张），不每次换图都重绑输入
        for ((b, rs) in shaderCache) if (b === bmp) {
            boundBitmap = b; shader = rs
            return rs
        }
        if (shader != null && boundBitmap === bmp) return shader
        return runCatching {
            val bs = BitmapShader(bmp, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
            // 帧是缩放过的，采样必须双线性，否则玻璃里的字边缘全是台阶。
            // Shader.FilterMode 是 API 34 才有的，走反射，编译期不挑 SDK。
            runCatching {
                val modeCls = Class.forName("android.graphics.Shader\$FilterMode")
                val linear = modeCls.getField("LINEAR").get(null)
                BitmapShader::class.java.getMethod("setFilterMode", modeCls).invoke(bs, linear)
            }
            val rs = RuntimeShader(AGSL)
            rs.setInputBuffer("content", bs)
            if (shaderCache.size >= 4) shaderCache.removeAt(0)
            shaderCache.add(bmp to rs)
            bitmapShader = bs
            boundBitmap = bmp
            shader = rs
            lastError = ""
            rs
        }.onFailure {
            failed = true
            lastError = it.message ?: it.javaClass.simpleName
        }.getOrNull()
    }

    private const val AGSL = """
uniform shader content;
uniform float2 uSize;
uniform float2 uCenter;
uniform float uRadius;
uniform float uThick;
uniform float uIor;
uniform float uBand;
uniform float uFres;
uniform float uAlpha;
uniform float uDisp;
uniform float uHard;
uniform float2 uOffset;
uniform float uTexScale;
uniform float uEdgeOnly;
uniform float uFullBand;
uniform float4 uTint;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, float2(0.0, 0.0))) - r;
}

float2 nrm(float2 lp, float2 hs, float r) {
    float e = 1.5;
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
    if (d > 0.0) {
        return half4(0.0, 0.0, 0.0, 0.0);
    }

    float dist = max(-d, 0.0);
    // dev-895：和「液态玻璃实验台」物理胶囊（GlassLabView）完全同一套公式：
    // 弯折带从胶囊边缘起算，带宽不超过半高的 0.85；偏移 = -法线 × 厚度 × (1 - 1/n)，
    // 沿内法线向胶囊内侧取样（只取胶囊压住的背景），边缘最强、带尾衰减到 0；
    // RGB 用 +uDisp / 0 / -uDisp 三个偏移分开采样做出色散。
    // 之前 dev-888~894 的「sampleDepth = edgeDist*(1-m)」是向边缘方向采样，
    // 方向反了且没有色散，结果像把被压住的背景放大贴回边缘，形变很弱；
    // 实验台那颗是经典的边缘压缩式液态弯折，这里直接对齐它。
    float hb = min(hs.x, hs.y);
    float band = min(uBand, hb * 0.85);
    float t = clamp(dist / max(band, 0.001), 0.0, 1.0);
    float bend = 1.0 - smoothstep(0.0, 1.0, t);

    float2 n = nrm(lp, hs, uRadius);
    float kRaw = uThick * (1.0 - 1.0 / max(uIor, 1.001));
    // dev-929：防止采样映射折叠。位移长度 = k*bend(dist/band)，smoothstep 的最大斜率是 1.5/band，
    // 当 k*1.5/band > 1 时采样坐标随屏幕坐标反向，边缘文字会突然左右/上下镜像（约 10dp 带宽、
    // 折射率 1.4 上下正好跨过这个临界点，表现为阈值两侧字方向不一样）。
    // 把 k 限到 0.55*band：最大导数 0.825<1，任何折射率/厚度/带宽下都保持单调，不再翻字；
    // 折射强度到顶后饱和，只增强高光/色散，不越过折叠临界点。
    float k = min(kRaw, band * 0.55);
    float2 off = -n * (k * bend);
    float maxOff = hb * 0.55;
    float offLen = length(off);
    if (offLen > maxOff) { off = off * (maxOff / offLen); }

    // 实验台口径：中心 a=1（整面玻璃，透明度由 uAlpha 给）；磨砂开时只画边缘带，
    // 用 bend 做透明衰减，让中间透出系统的实时模糊。
    float a = 1.0;
    if (uEdgeOnly > 0.5) {
        float fade = bend;
        a = (uFullBand > 0.5) ? (fade * 0.92) : (fade * fade);
        if (a <= 0.004) { return half4(0.0, 0.0, 0.0, 0.0); }
    }

    float2 base = p + uOffset;
    half4 cr = content.eval((base + off * (1.0 + uDisp)) * uTexScale);
    half4 cg = content.eval((base + off) * uTexScale);
    half4 cb = content.eval((base + off * (1.0 - uDisp)) * uTexScale);
    float sr = float(cr.r);
    float sg = float(cg.g);
    float sb = float(cb.b);

    // dev-916：折射采样之后按胶囊当前底色染色（uTint = 底色 RGB + 浓度 alpha），
    // 边缘带与整块折射都使用与胶囊 fill 完全一致的 tint 颜色和透明度
    float tintA = clamp(uTint.a, 0.0, 1.0);
    // dev-921：高浓度（尤其 100%）时如果直接把采样色替换成纯底色，AGSL 折射纹理就会被抹平
    // 成一块纯色板。浓度 >55% 后逐步改成「有色玻璃」：保留采样亮度明暗关系，只把色相/饱和
    // 换成底色，这样 100% 浓度仍能看到弯折后的背景纹路和半圆柱明暗。
    float sampleLum = dot(float3(sr, sg, sb), float3(0.299, 0.587, 0.114));
    float tintMod = clamp(0.55 + sampleLum * 0.90, 0.30, 1.45);
    float tintLiveR = clamp(uTint.r * tintMod, 0.0, 1.0);
    float tintLiveG = clamp(uTint.g * tintMod, 0.0, 1.0);
    float tintLiveB = clamp(uTint.b * tintMod, 0.0, 1.0);
    float tintPreserve = smoothstep(0.55, 1.0, tintA);
    float tintR = mix(uTint.r, tintLiveR, tintPreserve);
    float tintG = mix(uTint.g, tintLiveG, tintPreserve);
    float tintB = mix(uTint.b, tintLiveB, tintPreserve);
    sr = sr * (1.0 - tintA) + tintR * tintA;
    sg = sg * (1.0 - tintA) + tintG * tintA;
    sb = sb * (1.0 - tintA) + tintB * tintA;

    // dev-917：半圆柱玻璃的立体明暗 —— 上半部受光提亮、中部柔和高光带、下半部压暗
    float ny = clamp(lp.y / max(hs.y, 1.0), -1.0, 1.0);
    float topLit = smoothstep(0.15, -1.0, ny);
    float bottomDark = smoothstep(0.12, 1.0, ny);
    float domeSpec = exp(-pow((ny + 0.58) / 0.17, 2.0));
    float domeK = 1.0 + 0.10 * topLit - 0.15 * bottomDark;
    sr = clamp(sr * domeK + 0.05 * domeSpec, 0.0, 1.0);
    sg = clamp(sg * domeK + 0.05 * domeSpec, 0.0, 1.0);
    sb = clamp(sb * domeK + 0.05 * domeSpec, 0.0, 1.0);

    float fres = pow(1.0 - t, 3.0);
    sr = sr + fres * uFres + 0.02;
    sg = sg + fres * uFres + 0.02;
    sb = sb + fres * uFres + 0.02;
    // dev-896：最外 2px 硬亮线强度由 uHard 控制（0 = 完全去掉，外侧字与带内折射字无缝拼接）
    float rim = (1.0 - smoothstep(0.0, 2.0, dist)) * uHard;
    sr = sr + rim;
    sg = sg + rim;
    sb = sb + rim;

    return half4(sr * uAlpha * a, sg * uAlpha * a, sb * uAlpha * a, uAlpha * a);
}
"""
}