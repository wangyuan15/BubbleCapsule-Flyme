package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View

/**
 * 收起后停靠在顶部中间的「转圈花朵」。
 *
 * 有应用图标时：一圈应用图标绕着花心缓慢旋转，图标数就是收纳的应用数；
 * 没有图标（拿不到）时退回 6 片花瓣。花心显示未读条数。
 */
class FlowerView(context: Context) : View(context) {

    private val petalPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    // 唱片与应用图标环反向转：唱片逆时针、图标顺时针。
    // 两个角度分开算，不能再用一个 rotation 同时驱动，否则只能同向。
    private var discAngle = 0f
    private var iconAngle = 0f
    private var spinning = false
    private var lastFrameAt = 0L

    private val petalCount = 6
    private val recordArt: Bitmap? = RecordArt.get(context)

    /** 播放器还「收在这朵花里」并且真的在放：false 时不出唱片盘（暂停/停止就不该挂一朵唱片） */
    private var mediaActive = true

    /**
     * 形态：true 画 96dp 的唱片胶囊，false 画原来的圆形花。
     * 以前形态直接等于 mediaActive，一个开关管两件事 —— 只要两处调用里有一处漏了
     * 或者宿主还跑着旧代码，屏幕上就会出现「圆盘 + 角标数字 + 唱片」这种旧样式。
     * 现在分开：形态只认这个值，调用方必须显式给。
     */
    private var pillMode = false

    fun setMediaActive(active: Boolean) {
        if (mediaActive == active) return
        mediaActive = active
        invalidate()
    }

    fun setPill(on: Boolean) {
        if (pillMode == on) return
        pillMode = on
        // 从圆变胶囊：还是那条「从中间往两边展开」；变回圆就立刻停掉
        if (on) {
            playReveal()
        } else {
            // 取消必须把缩放复位成 1：以前只 cancel，revealScale 就停在半路（最小 0.18），
            // 之后这朵花一直按那个比例横向压扁画，看着就是"花没了"、其实窗还在。
            revealAnim?.cancel()
            revealAnim = null
            revealScale = 1f
        }
        invalidate()
    }

    // 胶囊从中间往两边长出来：都没必要再开一个宽窗动画，直接按中心横向缩放
    private var revealScale = 1f

    /** 展开动画被打断后卡在中间值：花会被横向压扁画，看起来像消失 */
    fun revealStuck(): Boolean = revealScale < 0.999f

    /** 体检自愈：直接补到最终形状 */
    fun finishReveal() {
        revealAnim?.cancel()
        revealAnim = null
        revealScale = 1f
        invalidate()
    }
    private var revealAnim: android.animation.ValueAnimator? = null

    private fun playReveal() {
        revealAnim?.cancel()
        val a = android.animation.ValueAnimator.ofFloat(0.18f, 1f).apply {
            duration = CapsuleSwipe.FLOWER_REVEAL_MS
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                revealScale = it.animatedValue as Float
                invalidate()
            }
        }
        revealAnim = a
        a.start()
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // ---------------------------------------------------------------- 唱片胶囊
    // 播放器收进花里、又没有未读消息时，花是「一条胶囊」：
    // 左专辑封面 · 中唱片盘（沿用上面那套唱片画法）· 右音频跳动条。
    // 有消息就还是原来的圆形花（图标环 + 角标），所以这里只处理 badge=0 的那一种。

    private var barsPhase = 0f

    /** 诊断用：当前画的是不是胶囊形态（只认 setPill，未读与播放状态都不直接参与） */
    val isPill: Boolean get() = pillMode

    private val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val pillRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val coverRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val coverRect = RectF()
    private val pillRect = RectF()
    private val coverClip = Path()

    private var badge = 0
    private var icons: List<Drawable> = emptyList()
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // 盘面改成浅色毛玻璃后，白字看不见：角标改深色
        color = GlassPlate.badgeTextColor
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val spinLoop = object : Runnable {
        override fun run() {
            if (!spinning) return
            val now = android.os.SystemClock.uptimeMillis()
            if (lastFrameAt != 0L) {
                val dt = (now - lastFrameAt).coerceAtMost(64L)
                // 7.2s 一圈，方向相反；两者不是整数倍，避免每圈固定咬合
                discAngle = (discAngle - dt * 360f / 7200f + 360f) % 360f
                iconAngle = (iconAngle + dt * 360f / 9500f) % 360f
                // 音频条：1.35s 一个来回，四根错相位，看着像音量在跳
                barsPhase += dt * 0.0047f
            }
            lastFrameAt = now
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setBadge(count: Int) {
        badge = count.coerceIn(0, 99)
        invalidate()
    }

    /** 传进来几个应用图标，就绕着花心排几个 */
    /** 当前拿到的应用图标数，诊断用 */
    val iconCount: Int get() = icons.size

    fun setAppIcons(source: List<Drawable>) {
        icons = source.take(petalCount)
        invalidate()
    }

    fun startSpin() {
        spinning = true
        lastFrameAt = 0L
        removeCallbacks(spinLoop)
        // 花朵普遍是 GONE → VISIBLE 的切换，这里用 post 起一帧，保证重新上屏后一定在转
        post(spinLoop)
    }

    fun stopSpin() {
        spinning = false
        removeCallbacks(spinLoop)
        lastFrameAt = 0L
        discAngle = 0f
        iconAngle = 0f
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (spinning) startSpin()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && spinning) startSpin()
    }

    override fun onDetachedFromWindow() {
        stopSpin()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 胶囊形态：窗口本身已经是「3.2×高」的长条，圆形的中心/半径公式在这里不成立，先分流
        if (pillMode) {
            drawPill(canvas)
            return
        }
        val cx = width / 2f
        val cy = height / 2f
        // 盘面已透明，画布可以吃满：0.98 让图标环贴到最外缘
        val radius = minOf(width, height) / 2f * 0.98f

        val showIconRing = icons.isNotEmpty() && badge > 0
        val showRecord = mediaActive
        // 什么都没有：连花瓣都不画（窗口会被调用方收掉或留作透明热区）
        if (!showIconRing && !showRecord && badge <= 0) return

        // ① 唱片在最底层：逆时针
        if (showRecord) drawRecord(canvas, cx, cy, radius)

        // ② 应用图标环叠在唱片上：顺时针；图标自身反向抵消，保持直立
        if (showIconRing) {
            drawIconRing(canvas, cx, cy, radius, iconAngle)
        } else if (!showRecord) {
            // 没有唱片、也没有图标（取不到图标）：退回花瓣
            drawPetals(canvas, cx, cy, radius)
        }

        // ③ 中心角标固定不转
        if (badge > 0) drawCenterBadge(canvas, cx, cy, radius)
    }

    /**
     * dev-1359 §19.530：盘心未读角标（白圆底 + 淡边 + 深色数字）。
     * 有唱片时原来只在浅色应用盘上垫白圆，深色唱片上直接画深色字等于看不见；
     * 现在无论有没有唱片都垫白圆，唱片盒/音乐盒里的数字才真的看得清。
     */
    private fun drawCenterBadge(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val hubR = radius * 0.24f
        petalPaint.color = GlassPlate.hubColor
        canvas.drawCircle(cx, cy, hubR, petalPaint)
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.02f
            color = GlassPlate.hubRimColor
        }
        canvas.drawCircle(cx, cy, hubR - rim.strokeWidth / 2f, rim)
        badgePaint.textSize = hubR * 1.25f
        val baseline = cy - (badgePaint.descent() + badgePaint.ascent()) / 2f
        canvas.drawText(badge.toString(), cx, baseline, badgePaint)
    }

    /**
     * 胶囊形态：黑底长条 + 左封面 + 中唱盘 + 右音频条。
     * 宽度由调用方按 [pillWidthPx] 给（默认 3.2×高），这里只按实际宽高算比例。
     */
    private fun drawPill(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.save()
        // 入场：以胶囊中心为原点横向展开，视觉上就是「从中间往二边摊开」
        if (revealScale < 0.999f) {
            canvas.scale(revealScale, 1f, w / 2f, h / 2f)
        }
        val cy = h / 2f
        val cx = w / 2f
        // 唱盘半径与圆形应用盘对齐：应用盘是「直径 = 0.98 × 花直径」，胶囊高度又正好等于花直径，
        // 所以这里取 0.49×高 才能同大（此前 0.45 只有应用盘的 92%，看着小一圈）
        val discR = h * 0.49f

        // ① 底：黑胶囊 + 一圈极淡的描边，贴在壁纸上才有边界
        pillFill.color = Color.parseColor("#0A0A0C")
        pillRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(pillRect, h / 2f, h / 2f, pillFill)
        pillRim.strokeWidth = (h * 0.014f).coerceAtLeast(1f)
        pillRim.color = Color.parseColor("#1FFFFFFF")
        pillRect.set(
            pillRim.strokeWidth / 2f, pillRim.strokeWidth / 2f,
            w - pillRim.strokeWidth / 2f, h - pillRim.strokeWidth / 2f
        )
        canvas.drawRoundRect(pillRect, h / 2f, h / 2f, pillRim)

        // ② 左右两个等宽槽位：封面和音量条都各自居中，唱盘正好在胶囊正中
        val slot = ((w - discR * 2f) / 2f).coerceAtLeast(h * 0.20f)
        // 封面圆：0.60→0.68×高（30dp 带子里约 20.4dp 直径），上下各留 4.8dp，不上探到胶囊边
        val coverSize = minOf(h * 0.68f, slot * 0.90f)
        val coverCx = slot / 2f
        drawCover(canvas, coverCx, cy, coverSize)
        drawBars(canvas, w - slot / 2f, cy, h)

        // ③ 中：唱片盘，改用胶囊同款材质（同一块近黑 + 同一道淡白细边），
        //    唱片纹路只留很淡的一层当质感，不再是「贴上去的一块独立圆片」
        // ③ 中：唱片盘，沿用圆形花那套画法（纹槽 + 反光 + 中心孔），只是半径缩到 0.42×高
        // 画唱片期间临时把角标按 0 传：避免 drawVinylRecord 走兜底黑胶时自己再画一遍数字；
        // 未读数字统一在本函数末尾按 badge>0 画在盘心（dev-1359 §19.530）
        val savedBadge = badge
        badge = 0
        drawRecord(canvas, cx, cy, discR)
        badge = savedBadge

        // ④ dev-1359 §19.530（用户口径）：有未读消息（badge>0）时，音乐盒唱片盘上也要叠加
        // 顺时针应用图标环——逆时针唱片 + 顺时针图标环，图标自身保持直立；几何/尺寸沿用
        // 圆形应用盘同一公式（R=discR 与圆形花半径同值，iconSize=0.40R）。badge=0 仍不画，
        // 沿用 dev-1343 修「消息清空后唱片上残留旧图标」的初衷（图标列表由宿主在 badge=0 时清空）。
        if (badge > 0) {
            if (icons.isNotEmpty()) drawIconRing(canvas, cx, cy, discR, iconAngle)
            // ⑤ 盘心未读数字：同样按 badge>0 才画（drawRecord 期间临时把 badge 按 0 传，避免重画）
            drawCenterBadge(canvas, cx, cy, discR)
        }
        canvas.restore()
    }


    /**
     * 圆形应用盘上那圈图标的绝对像素尺寸，供胶囊形态对齐。
     *
     * 胶囊高度本身就等于收起的圆形花直径，所以直接按本视图高度算半径，不再去读模块偏好
     * （宿主进程里读不到模块的 SharedPreferences，会退成默认 26dp，算出来的图标偏小）。
     * 系数固定 0.40R，跟图标个数无关：以前单个给 0.50R，结果 1 个和 2 个图标大小不一样。
     */
    private fun iconSizeOfCircleFlower(): Int {
        val r = height / 2f * 0.98f
        // 0.40R 一刀切：1 个 / 2 个 / 更多个都是同一尺寸。
        // 以前单个给 0.50R「别缩成小点」，结果 1 个图标和 2 个图标大小对不上，
        // 图标个数一变就能看出跳档；用户要求统一到两个图标时的大小。
        val factor = 0.40f
        return (r * factor).toInt().coerceAtLeast(1)
    }

    /** 左格：专辑封面，圆形裁切 + 细描边；拿不到封面就画一块渐变占位 */
    private fun drawCover(canvas: Canvas, cx: Float, cy: Float, size: Float) {
        if (size <= 1f) return
        val r = size / 2f
        coverRect.set(cx - r, cy - r, cx + r, cy + r)
        val art = NowArt.bitmap
        canvas.save()
        coverClip.reset()
        coverClip.addCircle(cx, cy, r, Path.Direction.CW)
        canvas.clipPath(coverClip)
        if (art != null) {
            canvas.drawBitmap(art, null, coverRect, artPaint)
        } else {
            val ph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx - r * 0.35f, cy - r * 0.4f, r * 1.8f,
                    intArrayOf(Color.parseColor("#8FD7FF"), Color.parseColor("#7C5CFF"), Color.parseColor("#2B1E4A")),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawCircle(cx, cy, r, ph)
        }
        canvas.restore()
        coverRing.strokeWidth = (size * 0.05f).coerceAtLeast(1.2f)
        coverRing.color = Color.parseColor("#40FFFFFF")
        canvas.drawCircle(cx, cy, r - coverRing.strokeWidth / 2f, coverRing)
    }

    /**
     * 右格：5 根竖条，按频段能量上下跳；暂停时（mediaActive=false）根本不会走这条分支。
     *
     * 视觉口径（dev-4）：柱身收细到约 2.2dp，缝留得比柱宽一点，整体只占槽位的 0.7；
     * 颜色统一走银灰，靠一道自上而下的明暗渐变做出金属反光，不再按频段上色。
     */
    private fun drawBars(canvas: Canvas, cx: Float, cy: Float, h: Float) {
        val count = SpectrumTap.BANDS
        val base = cy + h * 0.20f
        val span = h * 0.40f
        // 静音（有回调但全局输出全 0）时五根一起归零：整排落到底，不再退回节拍动画。
        // 只有「根本拿不到频谱」（无权限/没起来）才走节拍兜底。
        val runningNow = SpectrumTap.running
        val muted = runningNow && SpectrumTap.silent()
        val live = runningNow && !muted
        // 细柱：宽度按高度取比例，缝略大于柱，5 根居中放在槽位里
        val barW = (h * 0.075f).coerceAtLeast(1.4f)
        val gap = (h * 0.080f).coerceAtLeast(1.4f)
        val total = barW * count + gap * (count - 1)
        // 柱身固定银白渐变：旧逻辑按底色明暗翻转，浅着色压在深色壁纸上还是暗玻璃，
        // 深灰柱身会贴进黑玻璃里看不见。细柱在浅玻璃上银灰也认得出来，不再翻深色。
        barPaint.shader = LinearGradient(
            0f, base - span, 0f, base,
            intArrayOf(
                Color.parseColor("#F2F4F7"),
                Color.parseColor("#C8CDD4"),
                Color.parseColor("#98A0AA")
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        var x = cx - total / 2f
        for (i in 0 until count) {
            val v = when {
                live -> SpectrumTap.levels[i]
                muted -> 0f
                else -> 0.62f + 0.38f * kotlin.math.sin(barsPhase + i * 1.7f)
            }
            // 静音就是 0 高度（不画），不再用 barW 兜成一个点
            val hgt = if (muted) 0f else (span * v).coerceAtLeast(barW)
            if (hgt <= 0f) {
                x += barW + gap
                continue
            }
            // 真实频谱和节拍回退同一亮度：App 进程拿不到录音时画出来的柱子和注入侧一个样
            barPaint.alpha = 245
            canvas.drawRoundRect(
                RectF(x, base - hgt, x + barW, base),
                barW / 2f, barW / 2f, barPaint
            )
            x += barW + gap
        }
        barPaint.alpha = 255
        barPaint.shader = null
    }

    /** 唱片：整圆铺满盘面，逆时针；角标由 onDraw 统一画在中心 */
    private fun drawRecord(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        canvas.save()
        canvas.rotate(discAngle, cx, cy)
        val art = recordArt
        if (art != null) {
            val dst = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawBitmap(art, null, dst, artPaint)
        } else {
            drawVinylRecord(canvas, cx, cy, radius)
        }
        canvas.restore()
        // 盘沿压一圈暗光，贴到任何底色上都不发硬
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = radius * 0.03f
            color = Color.parseColor("#44000000")
        }
        canvas.drawCircle(cx, cy, radius - rim.strokeWidth / 2f, rim)
    }

    private fun drawIconRing(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        angle: Float,
        forcedIconSize: Int = 0
    ) {
        val count = icons.size
        // 图标贴着「外盘内壁」排：环半径 = R − 图标半径 − 12% 图标尺寸，外缘压在盘沿上。
        // 应用盘和唱片盘同一条系数，且**不随图标个数变**：1 个、2 个、更多个一律 0.40R。
        val iconSize = if (forcedIconSize > 0) forcedIconSize else (radius * 0.40f).toInt()
        // 旋转半径统一口径：图标外缘离盘沿固定为图标尺寸的 12%，
        // 圆形应用盘和胶囊唱盘用同一条公式，换形态时图标不会忽远忽近
        val edgeGap = iconSize * 0.12f
        val ring = radius - iconSize / 2f - edgeGap
        for (i in 0 until count) {
            val itemAngle = angle + i * 360f / count
            val rad = Math.toRadians(itemAngle.toDouble())
            val x = cx + ring * Math.cos(rad).toFloat()
            val y = cy + ring * Math.sin(rad).toFloat()
            val d = icons[i]
            canvas.save()
            canvas.rotate(-angle, x, y) // 图标本身保持直立，只有位置顺时针绕圈
            d.setBounds(
                (x - iconSize / 2f).toInt(),
                (y - iconSize / 2f).toInt(),
                (x + iconSize / 2f).toInt(),
                (y + iconSize / 2f).toInt()
            )
            d.draw(canvas)
            canvas.restore()
        }
    }

    /** 黑胶唱片：暗盘面 + 同心纹槽 + 一道随旋转走的反光 */
    private fun drawVinylRecord(canvas: Canvas, cx: Float, cy: Float, r: Float) {
        val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        disc.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(Color.parseColor("#1C1C27"), Color.parseColor("#111118"), Color.parseColor("#050508")),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, disc)

        // 纹槽
        val groove = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = r * 0.012f
            color = Color.parseColor("#14FFFFFF")
        }
        var rr = r * 0.94f
        var i = 0
        while (rr > r * 0.34f && i < 12) {
            canvas.drawCircle(cx, cy, rr, groove)
            rr -= r * 0.055f
            i++
        }

        // 边缘压一圈深色，边界更干净
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = r * 0.02f
            color = Color.parseColor("#33000000")
        }
        canvas.drawCircle(cx, cy, r - strokeWidthHalf(edge), edge)

        // 反光：只画一道窄楔形，跟着旋转走。
        // 之前是一条铺满整盘的对角渐变，等于把整个盘面都照亮了，看不出「一道光」。
        canvas.save()
        // 外层 drawRecord 已按 discAngle 整体旋转过，这里不再重复转
        val halfDeg = 13f
        val rad = Math.toRadians(halfDeg.toDouble())// 楔形半角
        val wedge = Path().apply {
            moveTo(cx, cy)
            lineTo(cx + r * Math.cos(-rad).toFloat(), cy + r * Math.sin(-rad).toFloat())
            arcTo(RectF(cx - r, cy - r, cx + r, cy + r), -halfDeg, halfDeg * 2f, false)
            close()
        }
        val mid = r * 0.52f
        val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cx + mid * Math.cos(-rad).toFloat(), cy + mid * Math.sin(-rad).toFloat(),
                cx + mid * Math.cos(rad).toFloat(), cy + mid * Math.sin(rad).toFloat(),
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#30FFFFFF"), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(wedge, sheen)
        canvas.restore()

        // 中心孔
        val hub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0B0B10")
        }
        canvas.drawCircle(cx, cy, r * 0.30f, hub)
        val hubRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = r * 0.014f
            color = Color.parseColor("#1FFFFFFF")
        }
        canvas.drawCircle(cx, cy, r * 0.30f, hubRing)

        if (badge > 0) {
            badgePaint.textSize = r * 0.34f
            val baseline = cy - (badgePaint.descent() + badgePaint.ascent()) / 2f
            canvas.drawText(badge.toString(), cx, baseline, badgePaint)
        }
    }

    private fun strokeWidthHalf(p: Paint): Float = p.strokeWidth / 2f

    private fun drawPetals(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val petalHalfWidth = radius * 0.20f
        for (i in 0 until petalCount) {
            canvas.save()
            canvas.rotate(i * 360f / petalCount, cx, cy)
            val alpha = 0.55f + 0.45f * (i.toFloat() / petalCount)
            petalPaint.color = Color.argb((alpha * 255).toInt(), 255, 255, 255)
            rect.set(cx - petalHalfWidth, cy - radius, cx + petalHalfWidth, cy)
            canvas.drawOval(rect, petalPaint)
            canvas.restore()
        }
    }

    companion object {
        /** 胶囊宽高比：96dp / 30dp = 3.2 */
        private const val PILL_RATIO = 3.2f

        /** 窗口宽度：胶囊形态按 3.2×高，圆形花就是高本身 */
        fun widthPxFor(heightPx: Int, pill: Boolean): Int =
            if (pill && heightPx > 0) (heightPx * PILL_RATIO).toInt() else heightPx
    }
}
