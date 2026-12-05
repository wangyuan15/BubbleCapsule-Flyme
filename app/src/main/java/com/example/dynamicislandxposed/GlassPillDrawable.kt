package com.example.dynamicislandxposed

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.random.Random

/**
 * 胶囊形状的磨砂背景。
 *
 * 做法：从 [GlassSnapshot] 那张全屏快照里，按这个 View 当前在屏幕上的真实位置取样，
 * 用胶囊的圆角矩形裁切，再叠一层半透明色（保留各层原有的蓝 / 红倾向与描边）。
 * 因此模糊只出现在胶囊内部，胶囊之间、胶囊外面仍然是清晰的原画面。
 *
 * 快照还没到时先画原来的纯色，快照就绪后 [GlassSnapshot] 会 invalidate，自动换成磨砂。
 */
class GlassPillDrawable(
    private val host: View,
    /** 取不到快照时的兜底颜色（就是原来的胶囊底色，完全不透明） */
    private val fallbackColor: Int,
    /** 快照上面的着色层（半透明，保留层级色） */
    private val tintColor: Int,
    private val strokeColor: Int,
    private val strokeWidth: Int,
    /** true = 窗外已经有系统真模糊，这里只画薄着色，不再叠快照 */
    val blurBacked: Boolean = false,
    /** > 0 时用固定圆角：窗口级材质是一整块（单行胶囊 / 多行连成的长胶囊），不能用 h/2 */
    private val fixedRadiusPx: Float = -1f,
    /** 窗口级真模糊不采样快照，别去注册整屏快照 */
    private val trackSnapshot: Boolean = true,
    /** 真模糊时的薄着色（默认 32% 近黑；亮度滑杆在 GlassStyle 里换算好传入） */
    private val liveTintColor: Int = 0x520A0A0C,
    private val tintProvider: ((live: Boolean) -> Int)? = null
) : Drawable() {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glass = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 顶上那层高光：玻璃感来自「上亮下暗」，不是一块均匀的黑 */
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 斜向反光带：一条从左上压到右下的冷光，玻璃才有厚度 */
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 细颗粒：磨砂玻璃不是纯色，颗粒能破掉色带和死板 */
    private val grain = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grainShader: BitmapShader? by lazy { noiseShader() }
    private val saturate = ColorMatrixColorFilter(
        ColorMatrix().apply {
            // 透过玻璃看，颜色通常更浓一点：饱和度 1.18，亮度轻微上提
            setSaturation(1.18f)
        }
    )
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth.toFloat()
        color = strokeColor
    }
    /** 真模糊时的着色层：32% 近黑（原 24%，白底上偏白雾，压深一档更像玻璃）；默认值，实际取构造传入 */

    private val rect = RectF()
    private val loc = IntArray(2)

    /** 玻璃折射率 n（Demo 范围 1.05–2.0；胶囊玻璃取偏实的一档） */
    private val refrN = 1.45f
    private val pillPath = Path()

    /** 折射重映射后的窄条缓存：只在快照身份/条带几何变化时重建，不在 60fps 上搬像素 */
    private var remapBmp: Bitmap? = null
    private var remapSrcId = 0
    private var remapL = -1
    private var remapT = -1
    private var remapR = -1
    private var remapB = -1
    private val stripRect = Rect()

    private var shader: BitmapShader? = null
    private var shaderSource: android.graphics.Bitmap? = null

    init {
        if (trackSnapshot) GlassSnapshot.register(host)
    }

    override fun draw(canvas: Canvas) {
        val r = rect
        r.set(bounds)
        if (r.width() <= 0f || r.height() <= 0f) return
        val radius = if (fixedRadiusPx > 0f) {
            fixedRadiusPx.coerceAtMost(minOf(r.width(), r.height()) / 2f)
        } else {
            (r.height() / 2f).coerceAtMost(r.width() / 2f)
        }

        // 窗外是真模糊时不再叠快照：两层糊打架，颜色会被压死
        val live = blurBacked
        val snapshot = if (live) null else GlassSnapshot.bitmap
        if (snapshot != null) {
            host.getLocationOnScreen(loc)
            val s = GlassSnapshot.scale.coerceAtLeast(0.0001f)
            val tx = translationSum(host, true)
            val ty = translationSum(host, false)
            // 胶囊在屏幕上的真实矩形（含父链 translation）→ 快照坐标系条带
            val scrL = loc[0] + tx
            val scrT = loc[1] + ty
            val srcBit = GlassSnapshot.sharp ?: snapshot
            val fullW = srcBit.width
            val fullH = srcBit.height
            val sl = (scrL * s).toInt().coerceIn(0, fullW - 1)
            val st = (scrT * s).toInt().coerceIn(0, fullH - 1)
            val sr = ((scrL + r.width()) * s).toInt().coerceIn(sl + 1, fullW)
            val sb = ((scrT + r.height()) * s).toInt().coerceIn(st + 1, fullH)
            val stripW = sr - sl
            val stripH = sb - st

            pillPath.reset()
            pillPath.addRoundRect(r, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(pillPath)

            if (stripW >= 2 && stripH >= 2) {
                // 路线A：按条带逐列做柱面透镜重映射（traceRay 同 Demo），未模糊底图取样后再轻糊一遍
                val strip = obtainStrip(srcBit, sl, st, sr, sb)
                glass.shader = null
                glass.alpha = 255
                glass.colorFilter = saturate
                stripRect.set(0, 0, stripW, stripH)
                canvas.drawBitmap(strip, stripRect, r, glass)
            } else {
                // 条带太小/异常：退回整张快照的仿射取样，别把玻璃画没
                val sh = shaderFor(snapshot)
                val m = Matrix()
                m.setScale(1f / s, 1f / s)
                m.postTranslate(-scrL, -scrT)
                sh.setLocalMatrix(m)
                glass.shader = sh
                glass.alpha = 255
                glass.colorFilter = saturate
                canvas.drawRoundRect(r, radius, radius, glass)
            }
            canvas.restore()
            glass.colorFilter = null

            // 上亮下暗的薄渐变：同样的取色，观感从「色块」变成「玻璃」
            sheen.shader = sheenGradient(r)
            canvas.drawRoundRect(r, radius, radius, sheen)
            sheen.shader = null

            // 斜向反光：从左上掠过的一条冷光，比纯纵向渐变更像一块玻璃
            gloss.shader = glossGradient(r)
            canvas.drawRoundRect(r, radius, radius, gloss)
            gloss.shader = null

            // 颗粒：3% 左右的噪点，压住盒式模糊留下的色带
            grainShader?.let {
                grain.shader = it
                grain.alpha = 255
                canvas.drawRoundRect(r, radius, radius, grain)
                grain.shader = null
            }
        } else if (!live) {
            // 快照还没到：先给一块同样形状的半透明玻璃，别弹出时突然从黑变亮
            fill.color = fallbackColor
            canvas.drawRoundRect(r, radius, radius, fill)
            sheen.shader = fallbackSheenGradient(r)
            canvas.drawRoundRect(r, radius, radius, sheen)
            sheen.shader = null
        }

        // 层级色：磨砂上只留一层薄薄的颜色倾向，别把底下糊出来的层次再盖死
        // 真模糊时再压薄一档，让底下的画面透出来
        fill.color = tintProvider?.invoke(live) ?: (if (live) liveTintColor else tintColor)
        canvas.drawRoundRect(r, radius, radius, fill)

        if (strokeWidth > 0) canvas.drawRoundRect(r, radius, radius, stroke)

        // 内侧一圈极淡的高光，只在描边里面，模拟玻璃边缘的反光
        if (strokeWidth > 0) {
            val inset = strokeWidth + 1f
            val inner = innerRect
            inner.set(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset)
            val innerRadius = (radius - inset).coerceAtLeast(0f)
            sheen.shader = innerHighlightGradient(inner)
            sheen.style = Paint.Style.STROKE
            sheen.strokeWidth = 1.2f
            canvas.drawRoundRect(inner, innerRadius, innerRadius, sheen)
            sheen.style = Paint.Style.FILL
            sheen.shader = null
        }
    }

    /** 内侧高光复用的矩形与渐变，别在 onDraw 里 new */
    private val innerRect = RectF()
    private var cInner: LinearGradient? = null
    private var innerKeyTop = Float.NaN
    private var innerKeyH = -1f

    private fun innerHighlightGradient(inner: RectF): LinearGradient {
        val cached = cInner
        if (cached != null && inner.top == innerKeyTop && inner.height() == innerKeyH) return cached
        val g = LinearGradient(
            0f, inner.top, 0f, inner.top + inner.height() * 0.5f,
            0x1FFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        cInner = g
        innerKeyTop = inner.top
        innerKeyH = inner.height()
        return g
    }

    /** getLocationOnScreen 不含 translation，父链上的也要补上，否则动画中的玻璃会「透」错位置 */
    private fun translationSum(v: View, horizontal: Boolean): Float {
        var sum = 0f
        var cur: View? = v
        while (cur != null) {
            sum += if (horizontal) cur.translationX else cur.translationY
            cur = cur.parent as? View
        }
        return sum
    }

    /**
     * 柱面透镜逐列映射（与附件 HTML 的 traceRay 同一套公式）：
     * 输入归一化屏幕位置 x0∈[-1,1]，输出纸面上被看见的归一化位置 xp；柱外原样返回。
     */
    private fun traceRay(x0: Float, n: Float): Float {
        if (x0 <= -1f) return -1f
        if (x0 >= 1f) return 1f
        val z0 = Math.sqrt((1f - x0 * x0).coerceAtLeast(0f).toDouble()).toFloat()
        val cosI = z0
        val eta = 1f / n
        val sinT2 = eta * eta * (1f - cosI * cosI)
        if (sinT2 >= 1f) return x0
        val cosT = Math.sqrt((1f - sinT2).toDouble()).toFloat()
        val k = eta * cosI - cosT
        val dtX = k * x0
        val dtZ = -eta + k * z0
        if (Math.abs(dtZ) < 1e-9f) return x0
        val t = -z0 / dtZ
        return x0 + t * dtX
    }

    /**
     * 取（并缓存）一条已做透镜重映射的窄条：从快照条带逐列按 traceRay 算源列，
     * 水平双线性采样、竖直直通；重映射在未模糊底图上做，完成后再按设置半径轻糊一遍。
     * 只在快照身份或条带几何变化时重建，静态面板不会每帧搬像素。
     */
    private fun obtainStrip(src: Bitmap, sl: Int, st: Int, sr: Int, sb: Int): Bitmap {
        val w = sr - sl
        val h = sb - st
        val srcId = System.identityHashCode(src)
        val cached = remapBmp
        if (cached != null && remapSrcId == srcId && remapL == sl && remapT == st &&
            remapR == sr && remapB == sb && cached.width == w && cached.height == h
        ) return cached

        val srcPx = IntArray(w * h)
        src.getPixels(srcPx, 0, w, sl, st, w, h)
        val dstPx = IntArray(w * h)
        val half = w / 2f
        for (y in 0 until h) {
            val row = y * w
            for (xd in 0 until w) {
                val x0 = ((xd - half) / half).coerceIn(-1f, 1f)
                val xp = traceRay(x0, refrN)
                var xs = half + xp * half
                xs = xs.coerceIn(0f, (w - 1).toFloat() - 0.001f)
                val i0 = xs.toInt()
                val i1 = (i0 + 1).coerceAtMost(w - 1)
                val f = xs - i0
                dstPx[row + xd] = lerpColor(srcPx[row + i0], srcPx[row + i1], f)
            }
        }
        var bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(dstPx, 0, w, 0, 0, w, h)

        val density = host.resources.displayMetrics.density
        val screenW = host.resources.displayMetrics.widthPixels
        val radiusStrip = (GlassStyle.radiusDp(host.context) * density * w / screenW)
            .toInt().coerceIn(2, 30)
        bmp = SeparableBlur.blur(bmp, radiusStrip)

        remapBmp?.recycle()
        remapBmp = bmp
        remapSrcId = srcId
        remapL = sl; remapT = st; remapR = sr; remapB = sb
        return bmp
    }

    private fun lerpColor(a: Int, b: Int, f: Float): Int {
        val inv = 1f - f
        val al = ((a ushr 24) and 0xFF) * inv + ((b ushr 24) and 0xFF) * f
        val r = ((a ushr 16) and 0xFF) * inv + ((b ushr 16) and 0xFF) * f
        val g = ((a ushr 8) and 0xFF) * inv + ((b ushr 8) and 0xFF) * f
        val bl = (a and 0xFF) * inv + (b and 0xFF) * f
        return (al.toInt() shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or bl.toInt()
    }

    // ---- 渐变对象缓存 ----
    // 以前每次 onDraw 都 new 三四个 LinearGradient：60fps 下每秒上百个对象进垃圾堆，
    // 绘制本身没变快、GC 却一直在跑。尺寸没变时直接复用，观感一个像素都不动。
    private var gradW = -1f
    private var gradH = -1f
    private var gradTop = Float.NaN
    private var cSheen: LinearGradient? = null
    private var cGloss: LinearGradient? = null
    private var cFallbackSheen: LinearGradient? = null

    private fun geomChanged(r: RectF): Boolean =
        r.width() != gradW || r.height() != gradH || r.top != gradTop

    private fun remember(r: RectF) {
        gradW = r.width()
        gradH = r.height()
        gradTop = r.top
    }

    private fun sheenGradient(r: RectF): LinearGradient {
        val cached = cSheen
        if (cached != null && !geomChanged(r)) return cached
        val g = LinearGradient(
            0f, r.top, 0f, r.bottom,
            intArrayOf(0x24FFFFFF, 0x0DFFFFFF, 0x1A000000, 0x33000000),
            floatArrayOf(0f, 0.42f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        cSheen = g
        remember(r)
        return g
    }

    private fun glossGradient(r: RectF): LinearGradient {
        val cached = cGloss
        if (cached != null && !geomChanged(r)) return cached
        val g = LinearGradient(
            r.left, r.top, r.right, r.bottom,
            intArrayOf(0x1FFFFFFF, 0x0BFFFFFF, 0x00FFFFFF, 0x08FFFFFF),
            floatArrayOf(0f, 0.30f, 0.66f, 1f),
            Shader.TileMode.CLAMP
        )
        cGloss = g
        remember(r)
        return g
    }

    private fun fallbackSheenGradient(r: RectF): LinearGradient {
        val cached = cFallbackSheen
        if (cached != null && r.height() == gradH && r.top == gradTop) return cached
        val g = LinearGradient(
            0f, r.top, 0f, r.bottom,
            intArrayOf(0x1FFFFFFF, 0x08FFFFFF, 0x1A000000, 0x2E000000),
            floatArrayOf(0f, 0.45f, 0.75f, 1f),
            Shader.TileMode.CLAMP
        )
        cFallbackSheen = g
        return g
    }

    /** 96×96 静态噪点，给磨砂一点颗粒感；只造一次，之后重复平铺 */    private fun noiseShader(): BitmapShader? = runCatching {
        val n = 96
        val px = IntArray(n * n)
        val rnd = Random(7)
        for (i in px.indices) {
            val v = 128 + rnd.nextInt(-26, 27)
            // alpha 单独留小：叠上去只是细颗粒，不会把画面弄脏
            px[i] = (0x1A000000.toInt()) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, n, 0, 0, n, n)
        BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }.getOrNull()

    private fun shaderFor(bitmap: android.graphics.Bitmap): BitmapShader {
        val cached = shader
        if (cached != null && shaderSource === bitmap) return cached
        val created = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader = created
        shaderSource = bitmap
        return created
    }

    /**
     * 窗口背景模糊区域按背景 Drawable 的 outline 裁切（AOSP 约定）。
     * 默认 outline 是矩形，于是四角会露出一块方形模糊板；把 outline 设成和绘制一致的胶囊圆角，
     * 系统就会沿胶囊弧面裁掉四角。
     */
    override fun getOutline(outline: android.graphics.Outline) {
        val r = RectF(bounds)
        if (r.width() <= 0f || r.height() <= 0f) {
            outline.setEmpty()
            return
        }
        val radius = if (fixedRadiusPx > 0f) {
            fixedRadiusPx.coerceAtMost(minOf(r.width(), r.height()) / 2f)
        } else {
            (r.height() / 2f).coerceAtMost(r.width() / 2f)
        }
        outline.setRoundRect(bounds, radius)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        glass.alpha = alpha
        stroke.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        glass.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
