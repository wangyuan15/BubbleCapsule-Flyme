package com.example.dynamicislandxposed

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.min

/**
 * 液态玻璃实验台（dev-735）。
 *
 * 目的：在一个**跟 SystemUI 无关**的普通 Activity 里，把「GPU 折射」这套渲染先跑通、调到好看。
 * 参数对了再搬进胶囊，避免又一轮「装了没效果 / 卡死」。
 *
 * 技术：AGSL（Android 13+ 的 RuntimeShader）。玻璃的折射就是一条公式——
 * 边缘处按法线方向反向偏移采样，偏移量 = 厚度 × (1 - 1/折射率) × 边缘衰减，
 * RGB 三通道用略微不同的偏移量采，色散就出来了。全部在 GPU 上算，跟帧率无关。
 */
class GlassLabActivity : Activity() {

    private lateinit var labView: GlassLabView
    private lateinit var statusText: TextView
    private lateinit var widthBar: LinearLayout
    private lateinit var heightBar: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }

        val root = FrameLayout(this)
        labView = GlassLabView(this)
        root.addView(labView, FrameLayout.LayoutParams(-1, -1))

        // 顶部标题 + 状态
        statusText = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            setShadowLayer(6f, 0f, 1f, 0xCC000000.toInt())
            setPadding(dp(18), dp(40), dp(18), 0)
            text = "液态玻璃实验台 · 拖动滑块看边缘形变；按住胶囊看指尖光晕"
        }
        root.addView(statusText, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // 底部参数面板
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE6101216.toInt())
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }
        widthBar = slider("胶囊宽度 %", 12, 96, 72) { v -> labView.pillWidthPct = v.toFloat() }
        heightBar = slider("胶囊高度 dp", 24, 120, 60) { v -> labView.pillHeightDp = v.toFloat() }
        panel.addView(widthBar)
        panel.addView(heightBar)
        panel.addView(slider("折射率 n", 100, 200, 145) { v -> labView.ior = v / 100f })
        panel.addView(slider("玻璃厚度", 0, 60, 36) { v -> labView.thickDp = v.toFloat() })
        panel.addView(slider("边缘带宽", 4, 26, 20) { v -> labView.bandDp = v.toFloat() })
        panel.addView(slider("色散", 0, 60, 20) { v -> labView.disp = v / 1000f })
        panel.addView(slider("不透明度", 20, 100, 92) { v -> labView.opacity = v / 100f })
        // dev-1036 §19.197：Qyin 光感对照（清透度默认 0 = 与 1.06.08 同一弯折强度）
        panel.addView(slider("清透度", 0, 100, labView.qyinClarity) { v -> labView.qyinClarity = v })
        panel.addView(slider("光晕强度", 0, 100, labView.qyinShine) { v -> labView.qyinShine = v })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "换背景"
            setOnClickListener { labView.toggleBackdrop() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Button(this).apply {
            text = "真实尺寸"
            setOnClickListener { applyPreset(23.3f, 48f) }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val qyinBtn = Button(this).apply {
            text = if (labView.qyinOn) "光感：开" else "光感：关"
            setOnClickListener {
                labView.qyinOn = !labView.qyinOn
                text = if (labView.qyinOn) "光感：开" else "光感：关"
                labView.invalidate()
            }
        }
        row.addView(qyinBtn, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Button(this).apply {
            text = "重置"
            setOnClickListener {
                labView.ior = 1.45f
                labView.thickDp = 36f
                labView.bandDp = 20f
                labView.disp = 0.020f
                labView.opacity = 0.92f
                labView.qyinOn = GlassStyle.DEFAULT_QYIN_ON
                labView.qyinClarity = GlassStyle.DEFAULT_QYIN_CLARITY
                labView.qyinShine = GlassStyle.DEFAULT_QYIN_SHINE
                recreatePanel(this@GlassLabActivity)
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        setContentView(root)

        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, "这台设备的 Android 版本低于 13，不支持 AGSL 着色器", Toast.LENGTH_LONG).show()
        }
    }

    /** 一键把胶囊缩到真实大胶囊的尺寸（1080 屏下 252×132px），看小尺寸下折射还成不成立 */
    private fun applyPreset(widthPct: Float, heightDp: Float) {
        labView.pillWidthPct = widthPct
        labView.pillHeightDp = heightDp
        syncBar(widthBar, widthPct.toInt())
        syncBar(heightBar, heightDp.toInt())
        labView.invalidate()
    }

    private fun syncBar(box: LinearLayout, value: Int) {
        // 面板里每个 slider 的子项固定是 [标题, SeekBar]
        val bar = box.getChildAt(1) as? SeekBar ?: return
        bar.progress = (value - 12).coerceIn(0, bar.max)
        val title = box.getChildAt(0) as? TextView
        title?.text = (if (bar === (heightBar.getChildAt(1) as? SeekBar)) "胶囊高度 dp" else "胶囊宽度 %") + "  $value"
    }

    private fun recreatePanel(activity: Activity) {
        // 简单粗暴：重进页面最省事，不用维护滑块与值的双向同步
        activity.recreate()
    }

    private fun slider(
        label: String,
        minV: Int,
        maxV: Int,
        startV: Int,
        onChange: (Int) -> Unit
    ): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val title = TextView(this).apply {
            setTextColor(0xFFE8EAF0.toInt())
            textSize = 11f
            text = "$label  $startV"
        }
        box.addView(title)
        val bar = SeekBar(this).apply {
            max = maxV - minV
            progress = startV - minV
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = progress + minV
                    title.text = "$label  $v"
                    onChange(v)
                    labView.invalidate()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(bar, LinearLayout.LayoutParams(-1, dp(34)))
        return box
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}

/**
 * 演示画布：背景 + 一块玻璃胶囊。
 *
 * 玻璃用 AGSL 逐像素算折射；背景是「测试图」或当前壁纸。
 * 测试图故意画成棋盘 + 彩色斜线 + 细字：任何一点形变和色散都藏不住。
 */
class GlassLabView(context: android.content.Context) : View(context) {

    /** 胶囊宽度占屏宽百分比（真实大胶囊约 23%） */
    var pillWidthPct = 72f
    /** 胶囊高度 dp（真实胶囊 48dp ≈ 132px） */
    var pillHeightDp = 60f
    var ior = 1.45f
    var thickDp = 36f
    var bandDp = 20f
    var disp = 0.020f
    var opacity = 0.92f
    /** dev-1036 §19.197：实验台同样走 Qyin 光感层，默认跟随设置里的当前值 */
    var qyinOn = GlassStyle.qyinOn(context)
    var qyinClarity = GlassStyle.qyinClarity(context)
    var qyinShine = GlassStyle.qyinShine(context)
    private val qyinFx = QyinGlassFx()
    private val screenLoc = IntArray(2)

    private var backdrop: Bitmap? = null
    private var backdropIndex = 0
    private var renderShader: RuntimeShader? = null
    private var shaderError: String? = null

    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x40FFFFFF
    }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val pill = RectF()
    private val pillPath = Path()

    private val density get() = resources.displayMetrics.density

    // dev-1036 §19.197：按住/拖动实验台胶囊时显示指尖光晕；只观察，不拦截父容器事件
    override fun onTouchEvent(event: MotionEvent): Boolean {
        GlassTouchGlow.onTouch(event)
        removeCallbacks(glowTicker)
        postDelayed(glowTicker, 16L)
        invalidate()
        return true
    }

    private val glowTicker = object : Runnable {
        override fun run() {
            invalidate()
            if (GlassTouchGlow.animating()) postDelayed(this, 16L)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(glowTicker)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildBackdrop()
    }

    fun toggleBackdrop() {
        backdropIndex = (backdropIndex + 1) % 2
        rebuildBackdrop()
        invalidate()
    }

    private fun rebuildBackdrop() {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        backdrop = if (backdropIndex == 1) wallpaperBitmap(w, h) ?: testPattern(w, h) else testPattern(w, h)
        backdrop ?: return
        // dev-895：实验台不再维护自己的一份 AGSL，直接复用真实胶囊的 GlassGpu；
        // 两边同一套着色器，实验台看到的物理效果就是胶囊实际会画出来的效果。
    }

    /** 棋盘 + 彩线 + 细字：折射一旦有形变，格子和字立刻歪 */
    private fun testPattern(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF0E1116.toInt())
        val cell = (w / 9f).coerceAtLeast(24f)
        val light = Paint().apply { color = 0xFF1B2029.toInt() }
        var y = 0f
        var row = 0
        while (y < h) {
            var x = 0f
            var col = 0
            while (x < w) {
                if ((row + col) % 2 == 0) c.drawRect(x, y, x + cell, y + cell, light)
                x += cell
                col++
            }
            y += cell
            row++
        }
        // 彩色斜线：色散最容易被看出来
        val colors = intArrayOf(0xFFFF5A5A.toInt(), 0xFF5AFFA8.toInt(), 0xFF5AA8FF.toInt(), 0xFFFFD75A.toInt())
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = w / 180f }
        for (i in 0 until 26) {
            line.color = colors[i % colors.size]
            val x0 = i * w / 13f
            c.drawLine(x0, 0f, x0 - h * 0.45f, h.toFloat(), line)
        }
        // 细字：形变会把字拉歪，一眼就能判断折射方向对不对
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFEDEFF5.toInt()
            textSize = w / 22f
            isFakeBoldText = true
        }
        var ty = h * 0.16f
        var n = 0
        while (ty < h * 0.9f) {
            c.drawText("BUBBLE CAPSULE 0123456789", w * 0.04f, ty, text)
            ty += w / 12f
            n++
        }
        return bmp
    }

    /** 当前壁纸；拿不到就返回 null，退回测试图 */
    private fun wallpaperBitmap(w: Int, h: Int): Bitmap? = runCatching {
        val wm = android.app.WallpaperManager.getInstance(context)
        val d = wm.drawable ?: return null
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(c)
        bmp
    }.getOrNull()

    override fun onDraw(canvas: Canvas) {
        val bmp = backdrop
        if (bmp != null) canvas.drawBitmap(bmp, 0f, 0f, bgPaint)

        // 胶囊：屏幕宽 72%，高 60dp，居中
        val pw = width * (pillWidthPct.coerceIn(12f, 96f) / 100f)
        val ph = pillHeightDp.coerceIn(24f, 120f) * density
        val cx = width / 2f
        val cy = height * 0.42f
        pill.set(cx - pw / 2f, cy - ph / 2f, cx + pw / 2f, cy + ph / 2f)
        // 真实胶囊就是「圆角=半高」的胶囊形；这里限制不超过半宽，避免 SDF 越界
        val radius = min(ph / 2f, pw / 2f)

        if (bmp != null) {
            pillPath.reset()
            pillPath.addRoundRect(pill, radius, radius, Path.Direction.CW)
            val ok = runCatching {
                GlassGpu.draw(
                    canvas, pill, radius, bmp, 1f, 0f, 0f, density, glassPaint, pillPath,
                    edgeOnly = false,
                    thickDp = thickDp,
                    ior = ior,
                    bandDp = bandDp,
                    fres = 0.30f,
                    fullBand = true,
                    alpha = opacity,
                    disp = disp,
                    clarity = if (qyinOn) qyinClarity / 100f else 0f
                )
            }.getOrDefault(false)
            shaderError = if (ok) null else GlassGpu.lastError.ifBlank { "GlassGpu 不可用" }
        }

        // dev-1036 §19.197：与真实胶囊同一份 Qyin 光感层 / 指尖光晕
        if (qyinOn) {
            qyinFx.drawCoat(canvas, pill, pillPath)
            if (qyinShine > 0) {
                val gi = GlassTouchGlow.intensity()
                if (gi > 0.002f) {
                    getLocationOnScreen(screenLoc)
                    qyinFx.drawGlint(
                        canvas, pill, pillPath,
                        GlassTouchGlow.pointerX() - screenLoc[0],
                        GlassTouchGlow.pointerY() - screenLoc[1],
                        density, gi, qyinShine
                    )
                }
            }
        }

        // 描边 + 内侧亮边：让边界明确，便于判断折射范围
        stroke.strokeWidth = 1.1f * density
        canvas.drawRoundRect(pill, radius, radius, stroke)
        rim.strokeWidth = 1.4f * density
        rim.shader = LinearGradient(
            pill.left, pill.top, pill.left, pill.bottom,
            intArrayOf(0x66FFFFFF, 0x14FFFFFF, 0x0AFFFFFF, 0x1AFFFFFF, 0x4DFFFFFF),
            floatArrayOf(0f, 0.18f, 0.5f, 0.82f, 1f),
            Shader.TileMode.CLAMP
        )
        val inset = 1.6f * density
        canvas.drawRoundRect(
            RectF(pill.left + inset, pill.top + inset, pill.right - inset, pill.bottom - inset),
            (radius - inset).coerceAtLeast(0f), (radius - inset).coerceAtLeast(0f), rim
        )
        rim.shader = null

        val err = shaderError
        if (err != null) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFF6B6B.toInt()
                textSize = 12f * density
            }
            var i = 0
            err.chunked(44).take(8).forEach { chunk ->
                canvas.drawText(if (i == 0) "着色器编译失败：$chunk" else chunk,
                    20f, height * 0.55f + i * 13f * density, p)
                i++
            }
        }
    }

    companion object {
        /**
         * AGSL（Android Graphics Shading Language）。
         *
         * 物理部分只有一行是"真"的：
         *   偏移 = -法线 × 厚度 × (1 - 1/n)
         * 这是平行光穿过平板玻璃后横向位移的量级，边缘处按 1-smoothstep 衰减，
         * 就成了"边缘折射、中心不弯"的透镜感。RGB 用不同偏移量采 = 色散。
         */
        private const val AGSL = """
uniform shader content;
uniform float2 uSize;
uniform float2 uCenter;
uniform float uRadius;
uniform float uThick;
uniform float uIor;
uniform float uBand;
uniform float uDisp;
uniform float uAlpha;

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
    // 弯折带必须窄于半高，否则上下两条带在垂直中线上打架：
    // 上边往左下采、下边往右上采，交界处就是一条横着的错位接缝（字被切成两半）。
    float hb = min(hs.x, hs.y);
    float band = min(uBand, hb * 0.85);
    float t = clamp(dist / max(band, 0.001), 0.0, 1.0);
    float bend = 1.0 - smoothstep(0.0, 1.0, t);

    float2 n = nrm(lp, hs, uRadius);
    float k = uThick * (1.0 - 1.0 / max(uIor, 1.001));
    float2 off = -n * (k * bend);
    // 限幅：偏移超过半个高度就会把远处的画面拽进来，出现撕裂
    float maxOff = hb * 0.55;
    float offLen = length(off);
    if (offLen > maxOff) { off = off * (maxOff / offLen); }

    float sr = float(content.eval(p + off * (1.0 + uDisp)).r);
    float sg = float(content.eval(p + off).g);
    float sb = float(content.eval(p + off * (1.0 - uDisp)).b);

    float fres = pow(1.0 - t, 3.0);
    sr = sr + fres * 0.30 + 0.02;
    sg = sg + fres * 0.30 + 0.02;
    sb = sb + fres * 0.30 + 0.02;

    return half4(sr * uAlpha, sg * uAlpha, sb * uAlpha, uAlpha);
}
"""
    }
}