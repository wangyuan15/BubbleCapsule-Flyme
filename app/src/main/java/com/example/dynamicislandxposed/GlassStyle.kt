package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup

/**
 * 「胶囊磨砂」配置。
 *
 * 早期这一项是把 `FLAG_BLUR_BEHIND` 挂到窗口上，实测在 Flyme 上会糊掉**整屏背景**
 * （窗口矩形 + ROM 直接糊整层），胶囊本身还是那块深色板，观感和预期完全相反。
 * 现在改成自绘磨砂：背景快照见 [GlassSnapshot]，按胶囊形状裁切见 [GlassPillDrawable]，
 * 这里只留开关与强度。
 *
 * 保留旧的 key 名 `window_blur_enabled`，老用户升级后开关状态不丢。
 */
object GlassStyle {

    /** 胶囊底色 / 描边 / 着色层：音乐行、消息行、下载行、通话行同一套 */
    const val BG = "#F20A0A0C"
    const val STROKE = "#26FFFFFF"
    private const val TINT = "#6B0A0A0C"

    /** 实时模糊时压得更薄：底下是真画面，颜色层一重就把磨砂盖成黑板了 */
    private const val TINT_BLUR = "#5C0A0A0C"

    const val KEY_ENABLED = "window_blur_enabled"
    /** 逐行圆角模糊区域：一扇窗里把每行各糊成一枚胶囊（需要宿主进程里的 setBlurRegions） */
    const val KEY_ROW_REGIONS = "row_blur_regions"
    const val KEY_RADIUS_DP = "window_blur_radius_dp"
    /** 胶囊亮度：0..100，默认 50；越亮黑着色层越薄 */
    const val KEY_BRIGHTNESS = "capsule_brightness"
    /** 底色浓度：只控制 alpha，0..100 映射到约 25%~60%，不再和明度绑在一起 */
    const val KEY_TINT_DENSITY = "capsule_tint_density"
    const val DEFAULT_TINT_DENSITY = 55
    /** 胶囊底色的 RGB（不含 alpha，alpha 由亮度滑杆算）。默认近黑 */
    const val KEY_TINT_RGB = "capsule_tint_rgb"
    /** 选「初始」：回到最早那版半透明深色，固定低透明度，不再跟亮度滑杆走 */
    const val KEY_TINT_ORIGINAL = "capsule_tint_original"
    const val DEFAULT_TINT_RGB = 0x141416
    const val DEFAULT_BRIGHTNESS = 50
    const val MIN_BRIGHTNESS = 0
    const val MAX_BRIGHTNESS = 100

    /** 实时通道：胶囊在屏时每 0.8 秒重拍一次顶部条带（关掉就退回「弹一次拍一张」） */
    const val KEY_LIVE = "glass_live_frames"

    /** 华为/荣耀（EMUI、MagicOS）的窗级模糊通道：只在那些 ROM 上有效，Flyme 上开关不做事 */
    const val KEY_HW_BLUR = "glass_hw_window_blur"

    fun hwBlurOn(context: Context): Boolean =
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HW_BLUR, true)

    /** 这扇胶囊窗自己就是带背景模糊的 Dialog（由 MediaIslandView.attachWindow 置位） */
    @Volatile
    var nativeBlur = false

    /**
     * 系统当前是否启用跨窗模糊。attach 时查一次，运行时由
     * [android.view.WindowManager.addCrossWindowBlurEnabledListener] 回写。
     *
     * 注意：`nativeBlur` 只代表「我们这侧判定真模糊在跑」，这一个字段才是
     * 系统侧的总开关——省电模式、视频隧道、ROM 关闭时会是 false，此时即便
     * 半径设置不抛异常，底层也不会真被糊。
     */
    @Volatile
    var crossBlurEnabled = false

    /** attachWindow 失败原因（诊断用）：分步记下来，别再被 runCatching 吞掉 */
    @Volatile
    var attachFail: String = ""

    /** 默认模糊强度（映射到窗口系统模糊半径 dp） */
    const val DEFAULT_RADIUS_DP = 32
    const val MAX_RADIUS_DP = 60
    const val MIN_RADIUS_DP = 8

    /** 先渲染后弹出：等背景快照就绪的时限（毫秒）；超时不再等，按纯色兜底弹出 */
    const val READY_WAIT_MS = 300L

    /**
     * 宿主进程（SystemUI）里读不到 App 的 SharedPreferences：这三项由 App 随 CONFIG 广播带过来，
     * 否则宿主画面板时 enabled() 恒为 false，逐行模糊区域直接被门禁挡掉。
     */
    @Volatile
    var hostProcess = false
    @Volatile
    private var hostGlassOn = false
    @Volatile
    private var hostGlassReceived = false
    @Volatile
    private var hostRadiusDp = DEFAULT_RADIUS_DP
    @Volatile
    private var hostBrightness = DEFAULT_BRIGHTNESS
    @Volatile
    private var hostDensity = DEFAULT_TINT_DENSITY
    @Volatile
    private var hostTintRgb = DEFAULT_TINT_RGB
    @Volatile
    private var hostTintOriginal = false
    @Volatile
    private var hostRowRegions = true

    /** 宿主收到 App 下发的磨砂配置 */
    fun applyHostConfig(
        on: Boolean,
        radiusDp: Int,
        brightness: Int,
        rows: Boolean,
        tintRgb: Int = DEFAULT_TINT_RGB,
        tintOriginal: Boolean = false,
        density: Int = DEFAULT_TINT_DENSITY
    ) {
        hostGlassOn = on
        hostRadiusDp = radiusDp.coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)
        hostBrightness = brightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        hostTintRgb = tintRgb and 0xFFFFFF
        hostTintOriginal = tintOriginal
        hostDensity = density.coerceIn(0, 100)
        hostRowRegions = rows
        hostGlassReceived = true
    }

    /**
     * 诊断用：宿主进程磨砂配置到底通没通。宿主读不到 App 的 prefs，面板行判真模糊之前，
     * 必须先看清「配置收没收到、开关实际是开是关」，否则纯色板和玻璃板分不清。
     */
    fun hostGlassDiag(context: Context): String {
        val en = enabled(context)
        val rgb = "#%06X".format(hostTintRgb and 0xFFFFFF)
        return "磨砂=$en 收到配置=$hostGlassReceived 宿主开关=$hostGlassOn 浓度=$hostDensity 底色=$rgb"
    }

    fun enabled(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostGlassOn
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    /** 逐行区域模糊：默认开；失败会退回整窗模糊，观感上最多是「又变回一块板」 */
    fun rowRegions(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostRowRegions
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ROW_REGIONS, true)

    fun radiusDp(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostRadiusDp
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_RADIUS_DP, DEFAULT_RADIUS_DP)
            .coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)

    /** 底色色相：只取 RGB，alpha 一律由亮度滑杆叠加 */
    fun tintRgb(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostTintRgb
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_TINT_RGB, DEFAULT_TINT_RGB) and 0xFFFFFF

    /** 底色浓度：0..100，映射到 25%~60% alpha */
    fun density(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostDensity
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_TINT_DENSITY, DEFAULT_TINT_DENSITY)
            .coerceIn(0, 100)

    /** 彩色档的实际 alpha：浓度单独控制，封顶 60% */
    private fun densityAlpha(context: Context): Int =
        (64 + density(context) * 0.9f).toInt().coerceIn(48, 156)

    /**
     * 实际用于绘制的底色：亮度改名「明度」后只调 HSV 的 V，浓度只调 alpha。
     * 初始档保持原样，不受两个滑杆影响。
     */
    fun effectiveTintRgb(context: Context): Int {
        val raw = tintRgb(context)
        if (tintOriginal(context)) return raw
        val f = 0.6f + brightness(context) / 100f * 0.8f
        val hsv = FloatArray(3)
        Color.colorToHSV(raw, hsv)
        hsv[2] = (hsv[2] * f).coerceIn(0f, 1f)
        return Color.HSVToColor(hsv) and 0xFFFFFF
    }

    /** 纯色兜底：以前固定 0xF2（95%）——彩色因此永远像实心漆，现在跟浓度走 */
    fun solidTint(context: Context): Int {
        val a = if (tintOriginal(context)) 0x6B else densityAlpha(context)
        return (a shl 24) or effectiveTintRgb(context)
    }

    /** 「初始」档：固定用最早那版的旧透明度，不跟亮度滑杆 */
    fun tintOriginal(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostTintOriginal
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_TINT_ORIGINAL, false)

    /** 底色亮度（相对亮度 0..1）：浅底配深字，深底配白字 */
    private fun luminance(rgb: Int): Double {
        val r = (rgb ushr 16 and 255) / 255.0
        val g = (rgb ushr 8 and 255) / 255.0
        val b = (rgb and 255) / 255.0
        return 0.299 * r + 0.587 * g + 0.114 * b
    }

    /** 浅底（黄/白）时图标、描边都要换深色 */
    fun light(context: Context): Boolean = luminance(effectiveTintRgb(context)) > 0.62

    fun textColor(context: Context): Int =
        if (light(context)) Color.parseColor("#FF101014") else Color.WHITE

    /**
     * 副标题/计数：以前是 60% 白，压在浅色玻璃上等于「跟背景一个色」。
     * 现在按底色明暗给到 92% 以上，再用反色描影把边缘从背景里拎出来。
     */
    fun subTextColor(context: Context): Int =
        if (light(context)) Color.parseColor("#F2101214") else Color.parseColor("#F0FFFFFF")

    fun applyTextContrast(view: View) {
        // 先按当前配置给一版；窗口挂上后再按真实背景快照采一次。
        // 只看 tint 的 RGB 不够：默认近黑底 + 低浓度叠在白壁纸上，实际是一块浅灰，
        // 再配白字就会“字和底一个亮度”（小胶囊在白色背景上看不清就是这个场景）。
        paintTextContrast(view, light(view.context))
        view.post {
            if (!view.isAttachedToWindow) return@post
            val sampled = sampledBackgroundLight(view)
            if (sampled != null && sampled != light(view.context)) {
                paintTextContrast(view, sampled)
            }
        }
    }

    private fun paintTextContrast(view: View, lightBackground: Boolean) {
        val ctx = view.context
        val density = ctx.resources.displayMetrics.density
        // 深底白字配黑影、浅底深字配白影：两种底都能把字从背景里分出来
        val halo = if (lightBackground) 0xB0FFFFFF.toInt() else 0xB0000000.toInt()
        val title = if (lightBackground) Color.parseColor("#FF101014") else Color.WHITE
        val sub = if (lightBackground) Color.parseColor("#F2101214") else Color.parseColor("#F0FFFFFF")
        var titleDone = false
        walkText(view) { tv ->
            tv.setShadowLayer(2.4f * density, 0f, 1f * density, halo)
            if (!titleDone) {
                tv.setTextColor(title)
                titleDone = true
            } else {
                tv.setTextColor(sub)
            }
        }
    }

    /**
     * 从磨砂快照里量这行胶囊背后的真实明暗。
     * 不依赖 tint RGB：白壁纸 + 低浓度深色底的实际合成色可能很浅。
     * 快照不可用 / 还没排版时返回 null，保留配置推导出的颜色。
     */
    private fun sampledBackgroundLight(view: View): Boolean? {
        val bmp = GlassSnapshot.bitmap ?: return null
        if (view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return null
        val loc = IntArray(2)
        runCatching { view.getLocationOnScreen(loc) }.onFailure { return null }
        val s = GlassSnapshot.scale.coerceAtLeast(0.0001f)
        val l = (loc[0] * s).toInt().coerceIn(0, bmp.width - 1)
        val t = (loc[1] * s).toInt().coerceIn(0, bmp.height - 1)
        val r = ((loc[0] + view.width) * s).toInt().coerceIn(l + 1, bmp.width)
        val b = ((loc[1] + view.height) * s).toInt().coerceIn(t + 1, bmp.height)
        // 只取 5×3 个点：足够判断明暗，不要为了一个字色把整行像素遍历一遍。
        var sum = 0.0
        var n = 0
        for (yi in 0 until 3) {
            val y = (t + (b - t) * (yi + 0.5f) / 3f).toInt().coerceIn(t, b - 1)
            for (xi in 0 until 5) {
                val x = (l + (r - l) * (xi + 0.5f) / 5f).toInt().coerceIn(l, r - 1)
                val c = bmp.getPixel(x, y)
                val rr = (c ushr 16 and 255) / 255.0
                val gg = (c ushr 8 and 255) / 255.0
                val bb = (c and 255) / 255.0
                sum += 0.299 * rr + 0.587 * gg + 0.114 * bb
                n++
            }
        }
        return if (n == 0) null else (sum / n) > 0.62
    }

    private fun walkText(view: View, out: (android.widget.TextView) -> Unit) {
        if (view is android.widget.TextView) out(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) walkText(view.getChildAt(i), out)
    }

    fun brightness(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostBrightness
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_BRIGHTNESS, DEFAULT_BRIGHTNESS)
            .coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)

    /** 亮度 0..100 → 黑着色层 alpha；越亮黑越薄。dark/light 在 50 档还原现有默认值 */
    private fun tintAlpha(dark: Int, light: Int, b: Int): Int {
        val f = b / 100f
        return (dark + (light - dark) * f).toInt().coerceIn(20, 252)
    }

    /** 快照兜底层着色（原 TINT 42% 黑，默认档对齐 0x6B） */
    fun snapshotTint(context: Context): Int {
        // 初始档固定 0x6B（42%）；彩色档只由浓度控制，封顶 60%，不再跟明度绑
        val a = if (tintOriginal(context)) 0x6B else densityAlpha(context)
        return (a shl 24) or effectiveTintRgb(context)
    }

    /** 窗底/真模糊层薄着色（原 LIVE_TINT 32% 黑，默认档对齐 0x52） */
    fun liveTint(context: Context): Int {
        // 初始档固定 0x5C（36%）；真模糊底下再薄一点
        val a = if (tintOriginal(context)) 0x5C else (densityAlpha(context) * 0.85f).toInt()
        return (a shl 24) or effectiveTintRgb(context)
    }

    /**
     * 宿主小面板真模糊层的着色：行矮、模糊区小，同样浓度会比大胶囊显得更「实」，
     * 再压薄一档让底图透出来，玻璃感才对得上。
     */
    fun panelLiveTint(context: Context): Int {
        val base = liveTint(context)
        val a = ((base ushr 24) * 0.72f).toInt().coerceIn(0, 255)
        return (a shl 24) or (base and 0xFFFFFF)
    }

    /** 真正能不能画磨砂：开关开着 + 已拿到背景快照 */
    fun drawable(context: Context): Boolean = enabled(context) && GlassSnapshot.ready()

    /**
     * 给一行胶囊挂背景：磨砂开着就用 [GlassPillDrawable]（快照没就绪时它自己画纯色兜底，
     * 快照到了自动换成磨砂）；关着就退回纯色圆角 + 描边。音乐/消息/下载/通话四行统一走这里。
     */
    /**
     * 窗口级材质：整扇窗只有这一层。
     *
     * 行不再各画一块底色 —— 那样「窗一块、行一块」看着像叠了两层。
     * 单行时这块就是胶囊本身；多行连成一条长胶囊，圆角固定 [radiusPx]，不按 h/2 撑成椭圆。
     */
    /**
     * 窗口只负责「形状」：自身一个像素都不画，只把 outline 设成胶囊圆角。
     *
     * 系统模糊区域按背景 Drawable 的 outline 裁切，所以这层还得留着；但着色、玻璃高光、
     * 颗粒、描边全部交给每一行自己画（[applyPillBackground] 的 blurBacked 分支）。
     * 这样同一扇窗里 N 行就是 N 枚独立胶囊，深浅由同一套常量算出来，
     * 不会出现「窗一块、行一块」叠两层，也不会出现两扇窗深浅对不上。
     */
    fun windowBlurOutline(radiusPx: Float): android.graphics.drawable.Drawable =
        BlurOutlineDrawable(radiusPx)

    /**
     * 整块轮廓：按传进来的行矩形取**外接矩形**（横向收到胶囊宽度，纵向覆盖首行到末行）。
     *
     * 为什么不是「一行一枚」：`Outline` 只认凸形状，把 N 个分离圆角矩形塞进 Path 后，
     * 系统取的仍是它们的外接矩形 —— 真机实测会出现一条比胶囊更宽的模糊带。
     * 所以这里干脆就按一块来算，至少区域和胶囊严丝合缝，不多糊一条边。
     */
    fun blockOutline(
        radiusPx: Float,
        bands: () -> List<android.graphics.RectF>
    ): android.graphics.drawable.Drawable = BlockOutlineDrawable(radiusPx, bands)

    private class BlockOutlineDrawable(
        private val radiusPx: Float,
        private val bands: () -> List<android.graphics.RectF>
    ) : android.graphics.drawable.Drawable() {

        private val rect = android.graphics.RectF()

        override fun draw(canvas: android.graphics.Canvas) {
            // 透明：颜色/高光/描边都由每一行自己画
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

        override fun getOutline(outline: android.graphics.Outline) {
            val rows = bands()
            if (rows.isEmpty()) {
                // 行还没量完：先按整块 bounds 走，别让模糊在这一帧整个消失
                val r = rect.also { it.set(bounds) }
                if (r.width() <= 0f || r.height() <= 0f) {
                    outline.setEmpty()
                    return
                }
                outline.setRoundRect(bounds, radiusPx.coerceAtMost(minOf(r.width(), r.height()) / 2f))
                return
            }
            var l = Float.MAX_VALUE
            var t = Float.MAX_VALUE
            var rr = -Float.MAX_VALUE
            var b = -Float.MAX_VALUE
            for (row in rows) {
                if (row.width() <= 0f || row.height() <= 0f) continue
                if (row.left < l) l = row.left
                if (row.top < t) t = row.top
                if (row.right > rr) rr = row.right
                if (row.bottom > b) b = row.bottom
            }
            if (l >= rr || t >= b) {
                outline.setEmpty()
                return
            }
            val h = b - t
            val w = rr - l
            val rad = radiusPx.coerceAtMost(minOf(w, h) / 2f)
            outline.setRoundRect(l.toInt(), t.toInt(), rr.toInt(), b.toInt(), rad)
        }
    }

    private class BlurOutlineDrawable(private val radiusPx: Float) :
        android.graphics.drawable.Drawable() {

        override fun draw(canvas: android.graphics.Canvas) {
            // 透明：模糊在窗户层面算，着色在行层面画，这层不留任何颜色
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

        override fun getOutline(outline: android.graphics.Outline) {
            val r = android.graphics.RectF(bounds)
            if (r.width() <= 0f || r.height() <= 0f) {
                outline.setEmpty()
                return
            }
            outline.setRoundRect(bounds, radiusPx.coerceAtMost(minOf(r.width(), r.height()) / 2f))
        }
    }

    /**
     * 统一大胶囊底板：宿主 IslandView、App 旧兜底、状态栏注入都从这里取材质。
     *
     * 不再让任何一个渲染器自己写死 #0A0A0C。没有快照时走半透明着色 + 高光，
     * 有快照时自动切成磨砂；关掉磨砂则退回纯色圆角 + 描边。
     */
    fun capsulePlate(host: View): Drawable {
        val ctx = host.context
        val density = ctx.resources.displayMetrics.density
        val radius = 1000f * density
        val strokeWidth = density.toInt()
        if (!enabled(ctx)) {
            return GradientDrawable().apply {
                setColor(solidTint(ctx))
                cornerRadius = radius
                setStroke(strokeWidth, Color.parseColor(STROKE))
            }
        }
        return GlassPillDrawable(
            host = host,
            // 没有快照时不要先铺一块实心底：只留一层薄着色，才是玻璃而不是黑板
            fallbackColor = Color.TRANSPARENT,
            tintColor = snapshotTint(ctx),
            liveTintColor = liveTint(ctx),
            tintProvider = { live -> if (live) liveTint(ctx) else snapshotTint(ctx) },
            strokeColor = Color.parseColor(STROKE),
            strokeWidth = strokeWidth,
            blurBacked = false,
            fixedRadiusPx = radius,
            trackSnapshot = true
        )
    }

    fun windowPill(
        host: View,
        radiusPx: Float,
        blurBacked: Boolean,
        trackSnapshot: Boolean
    ): android.graphics.drawable.Drawable {
        val ctx = host.context
        val strokeWidth = ctx.resources.displayMetrics.density.toInt()
        if (!enabled(ctx)) {
            return GradientDrawable().apply {
                setColor(solidTint(ctx))
                cornerRadius = radiusPx
                setStroke(strokeWidth, Color.parseColor(STROKE))
            }
        }
        return GlassPillDrawable(
            host = host,
            fallbackColor = solidTint(ctx),
            tintColor = snapshotTint(ctx),
            liveTintColor = liveTint(ctx),
            tintProvider = { live -> if (live) liveTint(ctx) else snapshotTint(ctx) },
            strokeColor = Color.parseColor(STROKE),
            strokeWidth = strokeWidth,
            blurBacked = blurBacked,
            fixedRadiusPx = radiusPx,
            trackSnapshot = trackSnapshot
        )
    }

    /**
     * 行级材质（dev-54 起的主路）：**挂在行 View 自己身上**，不再挂窗口。
     *
     * 这样做的三个好处，正好对应前面几轮的老问题：
     *  1. 形状由 View 决定，圆角是画出来的，不靠窗口 outline 裁 —— 四角不会再被系统糊成方形；
     *  2. 多行在同一扇窗里也各自一枚胶囊，中间那道 6dp 的缝天然是透明的，不会粘连；
     *  3. 行做 translation / alpha 动画时，背景跟它同一个 View，天然一起动、一起淡出。
     *
     * 关掉磨砂时返回 null，调用方自己给纯色，别在这里偷偷塞一块黑板。
     */
    fun rowPill(host: View, radiusPx: Float): android.graphics.drawable.Drawable? {
        val ctx = host.context
        if (!enabled(ctx)) return null
        return GlassPillDrawable(
            host = host,
            fallbackColor = solidTint(ctx),
            tintColor = snapshotTint(ctx),
            liveTintColor = liveTint(ctx),
            tintProvider = { live -> if (live) liveTint(ctx) else snapshotTint(ctx) },
            strokeColor = Color.parseColor(STROKE),
            strokeWidth = ctx.resources.displayMetrics.density.toInt(),
            blurBacked = false,
            fixedRadiusPx = radiusPx,
            trackSnapshot = true
        )
    }

    fun applyPillBackground(view: View, radiusPx: Float, blurBacked: Boolean = false) {        val ctx = view.context
        val strokeWidth = ctx.resources.displayMetrics.density.toInt()
        // 关掉 / 没有系统模糊：一块不透明纯色，最简单也最稳
        if (!enabled(ctx) || !blurBacked) {
            if (enabled(ctx)) {
                // 磨砂开着但没有真模糊（Dialog 没建起来）：退回快照磨砂
                view.background = GlassPillDrawable(
                    host = view,
                    fallbackColor = solidTint(ctx),
                    tintColor = snapshotTint(ctx),
                    liveTintColor = liveTint(ctx),
            tintProvider = { live -> if (live) liveTint(ctx) else snapshotTint(ctx) },
                    strokeColor = Color.parseColor(STROKE),
                    strokeWidth = strokeWidth,
                    blurBacked = false
                )
                return
            }
            view.background = GradientDrawable().apply {
                setColor(solidTint(ctx))
                cornerRadius = radiusPx
                setStroke(strokeWidth, Color.parseColor(STROKE))
            }
            return
        }
        // 真模糊：底下由窗口自己糊，这里只留一层薄着色 + 高光 + 颗粒
        view.background = GlassPillDrawable(
            host = view,
            fallbackColor = solidTint(ctx),
            tintColor = snapshotTint(ctx),
            liveTintColor = liveTint(ctx),
            tintProvider = { live -> if (live) liveTint(ctx) else snapshotTint(ctx) },
            strokeColor = Color.parseColor(STROKE),
            strokeWidth = strokeWidth,
            blurBacked = true,
            trackSnapshot = false
        )
    }

    /**
     * 诊断里的一行状态。
     *
     * 注意：[nativeBlur] 是进程态，胶囊收起（detachWindow）时会被复位成 false，
     * 拿它当「模糊通没接通」的依据会在收起后误报。这里只按持久化的探针结论
     * （[BlurProbe.state]）和系统跨窗模糊总开关说；当前在屏窗的材质另由诊断页
     * 「当前窗材质」行结合在屏状态给出。
     */
    fun describe(context: Context): String = when {
        !enabled(context) -> "关"
        BlurProbe.state == BlurProbe.WORKS ->
            "开（上次实测系统真模糊有效，半径 ${radiusDp(context)}dp）"
        BlurProbe.state == BlurProbe.BROKEN ->
            "开，实测无效，本地窗按快照兜底"
        HwBlur.available -> "开（${HwBlur.romName} 窗级模糊，${HwBlur.lastResult}）"
        HwBlur.available && hwBlurOn(context) ->
            "开（${HwBlur.romName} 窗级模糊通道，${HwBlur.lastResult}，半径 ${radiusDp(context)}dp）"
        !crossBlurEnabled -> "开，系统跨窗模糊未启用，快照兜底"
        GlassSnapshot.unavailable -> "开，但取不到背景快照，已回退纯色"
        else -> "开，还没实测；当前本地窗按快照兜底"
    }
}
