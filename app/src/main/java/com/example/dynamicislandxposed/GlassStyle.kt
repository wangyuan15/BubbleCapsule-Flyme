package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import kotlin.math.roundToInt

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

    /**
     * dev-943：system_server 注入侧拿到的 Context 包名是 "android"，它没有 CE 数据目录，
     * getSharedPreferences 会抛 "No data directory found for package android" 把 system_server 带走。
     * 这类进程里配置读取一律安全降级为默认值；正常宿主/App 有自己的 Context 不受影响。
     */
    private fun prefs(context: Context): android.content.SharedPreferences? = runCatching {
        if (context.packageName == "android") null
        else context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()

    /** 胶囊底色 / 描边 / 着色层：音乐行、消息行、下载行、通话行同一套 */
    const val BG = "#F20A0A0C"
    const val STROKE = "#26FFFFFF"
    private const val TINT = "#6B0A0A0C"

    /** 实时模糊时压得更薄：底下是真画面，颜色层一重就把磨砂盖成黑板了 */
    private const val TINT_BLUR = "#5C0A0A0C"

    const val KEY_ENABLED = "window_blur_enabled"

    /** dev-1072 §19.235：通知中心玻璃皮肤（实验，默认关）。只作用于通知卡片背景层。 */
    const val KEY_SHADE_GLASS = "shade_glass_skin_enabled"

    /** dev-930：背景条带抓帧采样精度（50 / 75 / 100，百分比）。默认 50：性能优先。 */
    const val KEY_STRIP_SCALE_PCT = "glass_strip_scale_pct"

    fun stripScalePct(context: Context): Int {
        val v = prefs(context)?.getInt(KEY_STRIP_SCALE_PCT, 50) ?: 50
        return when {
            v >= 88 -> 100
            v >= 63 -> 75
            else -> 50
        }
    }

    /**
     * dev-867 初版为背景快照总开关；dev-1044（§19.208）起 UI 语义改为「桌面壁纸背景源」。
     * 键名保持不变以继承用户配置：true=玻璃位图使用常驻壁纸；false=不使用壁纸，
     * root/system_server 低延迟条带可按 [lowLatencyStripEnabled] 继续供折射。
     */
    const val KEY_SNAPSHOT = "glass_snapshot_enabled"

    fun snapshotEnabled(context: Context): Boolean = wallpaperSourceEnabled(context)

    /** 「折射桌面壁纸」开关：只决定壁纸背景源，不等同于透镜/磨砂/字色总闸。 */
    fun wallpaperSourceEnabled(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostSnapshotOn
        else prefs(context)?.getBoolean(KEY_SNAPSHOT, false) ?: false

    /**
     * dev-1044：system_server/root 低延迟实时条带是否允许作为玻璃帧源。
     * 壁纸源开启时优先干净壁纸并停掉实时条带，避免两套坐标/帧新鲜度互相覆盖；
     * 壁纸源关闭且透镜需要采样位图时放行。是否真的有 root/探针帧由条带新鲜度兜底。
     */
    fun lowLatencyStripEnabled(context: Context): Boolean =
        !wallpaperSourceEnabled(context) && glassPath(context)
    /** dev-1298 §19.453：大胶囊形状选项：false=胶囊（短边一半圆角），true=方形（小圆角） */
    const val KEY_CAPSULE_SQUARE = "capsule_shape_square"
    @Volatile
    private var hostCapsuleSquare = false

    fun capsuleSquare(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostCapsuleSquare
        else prefs(context)?.getBoolean(KEY_CAPSULE_SQUARE, false) ?: false

    fun setCapsuleSquare(context: Context, square: Boolean) {
        prefs(context)?.edit()?.putBoolean(KEY_CAPSULE_SQUARE, square)?.apply()
    }

    /** 大胶囊圆角：胶囊档取短边一半；方形档固定小圆角（8dp，旧横屏观感） */
    fun capsuleCornerPx(context: Context, w: Float, h: Float): Float {
        val short = minOf(w, h)
        if (short <= 0f) return 0f
        // dev-1316 §19.473：横屏下小胶囊/小面板也统一胶囊形（短边一半），忽略「胶囊形状：方形」档；
        // 方形档只在竖屏生效。
        if (context.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        ) return short / 2f
        if (!capsuleSquare(context)) return short / 2f
        val d = context.resources.displayMetrics.density
        return minOf(8f * d, short / 2f)
    }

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
    /** 选「自定义」：允许用户用取色盘写任意 RGB，样式档不再强行覆盖成固定色 */
    const val KEY_TINT_CUSTOM = "capsule_tint_custom"
    /** 最近一次自定义 RGB，只用于设置页「自定」色块回显；当前生效颜色仍存 KEY_TINT_RGB */
    const val KEY_TINT_CUSTOM_RGB = "capsule_tint_custom_rgb"
    const val DEFAULT_TINT_RGB = 0x141416
    const val DEFAULT_BRIGHTNESS = 50
    const val MIN_BRIGHTNESS = 0
    const val MAX_BRIGHTNESS = 100

    /**
     * 胶囊样式档（2026-12-14 用户要求「先出一个胶囊样式选择」）：
     * 0=A 通透（最接近系统锁屏那条）、1=B 液态、2=C 奶油、3=D 暗色。
     * 只管玻璃的质感（填充浓度/描边/高光/内阴影），底色色相仍由「底色明度」滑杆管。
     */
    const val KEY_STYLE = "glass_style_preset"
    const val DEFAULT_STYLE = 0
    private val STYLE_NAMES = arrayOf("A 通透", "B 液态", "C 奶油", "D 暗色")
    private val STYLE_FILL_ALPHA = intArrayOf(0x1A, 0x2E, 0x4D, 0x4D)

    /**
     * dev-939（§19.90）：同一配置下小胶囊比大胶囊亮一档。
     * 色相、饱和度、浓度/透明度都与大胶囊保持一致，只把底色 RGB 的 HSV 明度 V 乘这个系数（封顶 1.0）。
     */
    const val SMALL_BRIGHTEN_FACTOR = 1.08f
    fun smallBrightenPercent(): Int = ((SMALL_BRIGHTEN_FACTOR - 1f) * 100f).roundToInt()

    private fun brightenForSmall(rgb: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(rgb and 0xFFFFFF, hsv)
        hsv[2] = (hsv[2] * SMALL_BRIGHTEN_FACTOR).coerceIn(0f, 1f)
        return Color.HSVToColor(hsv) and 0xFFFFFF
    }

    private val smallViews: MutableSet<View> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    /** 标记某枚胶囊属于小胶囊：材质/字色统一走 small 口径（宿主与 App 进程各自记录 View） */
    fun markSmallCapsule(view: View) {
        synchronized(smallViews) { smallViews.add(view) }
    }

    fun isSmallCapsule(view: View?): Boolean {
        var cur = view
        while (cur != null) {
            synchronized(smallViews) { if (smallViews.contains(cur)) return true }
            cur = cur.parent as? View
        }
        return false
    }

    /** App 进程里的缓存：-1 表示还没读过 prefs（避免每帧读 SharedPreferences） */
    @Volatile
    private var appStyleCache = -1

    /** 宿主进程（SystemUI）随 CONFIG 收到的那一档 */
    @Volatile
    private var hostStyle = DEFAULT_STYLE

    fun styleName(index: Int): String = STYLE_NAMES[index.coerceIn(0, STYLE_NAMES.size - 1)]

    fun style(context: Context): Int {
        if (hostProcess && hostGlassReceived) return hostStyle
        val cached = appStyleCache
        if (cached >= 0) return cached
        val v = (prefs(context)?.getInt(KEY_STYLE, DEFAULT_STYLE) ?: DEFAULT_STYLE)
            .coerceIn(0, STYLE_NAMES.size - 1)
        appStyleCache = v
        return v
    }

    /** 设置里改完立刻生效：清缓存 + 让宿主下一份 CONFIG 换档 */
    fun setStyle(style: Int) {
        appStyleCache = style.coerceIn(0, STYLE_NAMES.size - 1)
    }

    /** 样式档给出的基础浓度（百分比 alpha），再按用户「底色浓度」滑杆整体缩放 */
    private fun styleBaseAlpha(style: Int): Int =
        STYLE_FILL_ALPHA[style.coerceIn(0, STYLE_FILL_ALPHA.size - 1)]

    private fun scaledAlpha(context: Context, style: Int, live: Boolean): Int {
        val d = density(context)
        val base = styleBaseAlpha(style) * (if (live) 0.85f else 1f)
        // dev-920：0..55 保持原缩放（默认观感不变）；55..100 继续抬到满 alpha（100%）。
        val raw = if (d <= DEFAULT_TINT_DENSITY) {
            base * d / DEFAULT_TINT_DENSITY
        } else {
            val t = (d - DEFAULT_TINT_DENSITY) / (100f - DEFAULT_TINT_DENSITY)
            base + (255f - base) * t
        }
        return raw.toInt().coerceIn(6, 255)
    }

    /** 样式档的描边：A 细白边、B 更亮、C 几乎不要边、D 冷白 */
    fun strokeColor(context: Context, styleOverride: Int = -1): Int = when (
        if (styleOverride >= 0) styleOverride.coerceIn(0, STYLE_NAMES.size - 1) else style(context)
    ) {
        0 -> 0x26FFFFFF
        1 -> 0x40FFFFFF
        2 -> 0x14FFFFFF
        else -> 0x33FFFFFF
    }

    // dev-1112 §19.265：「在屏期间实时补拍」开关已删除（KEY_LIVE=glass_live_frames）。
    // 当前帧源为 root 低延迟条带 + 壁纸帧 + 事件唤醒，不再按固定 0.65s 定时补拍。

    /** 华为/荣耀（EMUI、MagicOS）的窗级模糊通道：只在那些 ROM 上有效，Flyme 上开关不做事 */
    const val KEY_HW_BLUR = "glass_hw_window_blur"

    fun hwBlurOn(context: Context): Boolean =
        prefs(context)?.getBoolean(KEY_HW_BLUR, true) ?: true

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

    /** 滑条口径：1..100 的纯数字，没有「关闭」档（上面已有胶囊磨砂开关） */
    const val KEY_BLUR_PCT = "window_blur_pct"

    /**
     * 经典玻璃：回到 v1.05.16 正式版那套（按自己矩形截条带 → 柱面重映射 → sheen/gloss/颗粒）。
     * 和现在的 AGSL 折射并存，只切渲染路径，不动任何一项既有参数口径。
     */
    const val KEY_CLASSIC = "glass_classic"

    // ------------------------------------------------ AGSL 折射的四个手感参数（dev-769）
    //
    // 以前全写死在 GlassGpu 里，每次调都要改代码重新打包。现在收进一个打包串：
    // "厚度% , 折射率x100 , 弯折带宽dp , 边缘提亮% , 硬亮线% , 色散‰"
    // 默认值就是原来那组常量（43dp / 1.55 / 20dp / 0.22 / 硬亮0.45 / 色散0.020）。
    const val KEY_GPU = "glass_gpu_params"
    // dev-1076 §19.240：默认改成「厚玻璃」一档（厚 56dp / n1.50 / 带宽 28dp / 边缘提亮 30% / 色散 30‰），
    // 配合新版多层厚边；老默认串在 ensureSlabPreset 里一次性迁移，用户自己调过的值不动。
    const val GPU_DEFAULT = "70,150,28,30,100,30"
    /** dev-1076 之前的默认值（迁移判断用） */
    const val GPU_DEFAULT_OLD = "45,145,20,0,100,20"
    /** 硬亮线滑杆上限：100 = 0.45，对应旧版写死的 2px 硬亮线强度 */
    const val GPU_HARD_MAX = 0.45f
    /** 色散滑杆上限 60（‰ → 0.060），和实验台同口径 */
    const val GPU_DISP_MAX = 60

    /** 厚度上限：滑条 0..100 映射到 0..80dp */
    const val GPU_THICK_MAX_DP = 80f
    /** 边缘提亮上限：滑条 0..100 映射到 0..0.50 */
    const val GPU_FRES_MAX = 0.50f

    /** dev-1112 §19.265：单滑杆「玻璃厚度」→ 折射率的固定曲线（70→150，100→159） */
    fun derivedIorX100(thickPct: Int): Int {
        val s = thickPct.coerceIn(0, 100)
        return 130 + (s * 29 + 50) / 100
    }

    /** dev-1112 §19.265：单滑杆「玻璃厚度」→ 弯折带宽 = max(1, round(厚度dp × 0.5))（70→28，100→40） */
    fun derivedBandDp(thickPct: Int): Int {
        val s = thickPct.coerceIn(0, 100)
        return maxOf(1, (s * 4 + 5) / 10)
    }

    /** dev-1112 §19.265：滑杆拖动时三项一起写回，其余三项保持原值 */
    fun saveGpuForThick(sp: android.content.SharedPreferences, thickPct: Int) {
        val s = thickPct.coerceIn(0, 100)
        saveGpu(
            sp,
            thickPct = s,
            iorX100 = derivedIorX100(s),
            bandDp = derivedBandDp(s)
        )
    }

    class GpuParams(
        val thickPct: Int,
        val iorX100: Int,
        val bandDp: Int,
        val fresPct: Int,
        val hardPct: Int = 100,
        val dispVal: Int = 20
    ) {
        val thickDp: Float get() = thickPct / 100f * GPU_THICK_MAX_DP
        val ior: Float get() = iorX100 / 100f
        val band: Float get() = bandDp.toFloat()
        val fres: Float get() = fresPct / 100f * GPU_FRES_MAX
        /** 2px 硬亮线强度：0..0.45 */
        val hard: Float get() = hardPct / 100f * GPU_HARD_MAX
        /** 色散：滑杆 0..60 → 0..0.060 */
        val disp: Float get() = dispVal / 1000f
    }

    private fun parseGpu(raw: String?): GpuParams {
        val d = GPU_DEFAULT.split(",")
        val p = (raw ?: GPU_DEFAULT).split(",")
        fun pick(i: Int, lo: Int, hi: Int): Int =
            (p.getOrNull(i)?.trim()?.toIntOrNull() ?: d[i].toInt()).coerceIn(lo, hi)
        return GpuParams(
            pick(0, 0, 100), pick(1, 100, 200), pick(2, 1, 40),
            pick(3, 0, 100), pick(4, 0, 100), pick(5, 0, GPU_DISP_MAX)
        )
    }

    @Volatile
    private var hostGpuRaw: String = GPU_DEFAULT

    /** dev-1007：折射参数缓存。以前每行每帧都读 prefs + split + parse，拖动多行时热路径很脏 */
    @Volatile
    private var gpuCacheRaw: String? = null
    @Volatile
    private var gpuCacheParams: GpuParams? = null
    @Volatile
    private var gpuCacheHost = false
    @Volatile
    private var gpuCacheAt = 0L
    private const val GPU_APP_CACHE_MS = 64L

    /** 最近一次 capsulePlate / windowPill 给了什么：glass / plate(classic) / plate(无玻璃) */
    @Volatile
    var plateKind: String = ""
        private set

    fun gpuParams(context: Context): GpuParams {
        val host = hostProcess && hostGlassReceived
        val cached = gpuCacheParams
        if (cached != null && gpuCacheHost == host) {
            if (host) {
                if (gpuCacheRaw == hostGpuRaw) return cached
            } else if (SystemClock.elapsedRealtime() - gpuCacheAt < GPU_APP_CACHE_MS) {
                return cached
            }
        }
        val raw = if (host) hostGpuRaw
        else prefs(context)?.getString(KEY_GPU, GPU_DEFAULT) ?: GPU_DEFAULT
        val params = parseGpu(raw)
        gpuCacheHost = host
        gpuCacheRaw = raw
        gpuCacheParams = params
        gpuCacheAt = SystemClock.elapsedRealtime()
        return params
    }

    fun gpuRaw(context: Context): String =
        if (hostProcess && hostGlassReceived) hostGpuRaw
        else prefs(context)?.getString(KEY_GPU, GPU_DEFAULT) ?: GPU_DEFAULT

    /** 改其中一项，其余保持；写回打包串 */
    /** 实验台那套参数一次性铺到本机：只在第一次装到带这个标记的版本时写 */
    fun ensureLabPreset(context: Context) {
        val sp = prefs(context) ?: return
        if (sp.getBoolean(KEY_GPU_PRESET, false)) return
        sp.edit()
            .putString(KEY_GPU, GPU_DEFAULT)
            .putBoolean(KEY_GPU_PRESET, true)
            .apply()
    }

    private const val KEY_GPU_PRESET = "glass_gpu_preset_lab1"

    /** dev-1076 §19.240：厚玻璃默认一次性迁移——只把「没存过/还是老默认」的升级到新默认 */
    private const val KEY_GPU_VER = "glass_gpu_ver"
    private const val GPU_VER = 2

    fun ensureSlabPreset(context: Context) {
        val sp = prefs(context) ?: return
        if (sp.getInt(KEY_GPU_VER, 1) >= GPU_VER) return
        val raw = sp.getString(KEY_GPU, null)
        val ed = sp.edit().putInt(KEY_GPU_VER, GPU_VER)
        if (raw == null || raw == GPU_DEFAULT_OLD) ed.putString(KEY_GPU, GPU_DEFAULT)
        ed.apply()
    }

    fun saveGpu(
        sp: android.content.SharedPreferences,
        thickPct: Int? = null,
        iorX100: Int? = null,
        bandDp: Int? = null,
        fresPct: Int? = null,
        hardPct: Int? = null,
        dispVal: Int? = null
    ) {
        val cur = parseGpu(sp.getString(KEY_GPU, GPU_DEFAULT))
        val next = GpuParams(
            thickPct ?: cur.thickPct,
            iorX100 ?: cur.iorX100,
            bandDp ?: cur.bandDp,
            fresPct ?: cur.fresPct,
            hardPct ?: cur.hardPct,
            dispVal ?: cur.dispVal
        )
        sp.edit()
            .putString(
                KEY_GPU,
                "${next.thickPct},${next.iorX100},${next.bandDp},${next.fresPct},${next.hardPct},${next.dispVal}"
            )
            .apply()
    }
    const val MIN_RADIUS_DP = 8

    /** 先渲染后弹出：等背景快照就绪的时限（毫秒）；超时不再等，按纯色兜底弹出 */
    const val READY_WAIT_MS = 300L

    /**
     * dev-1036 §19.194：Qyin Liquid Glass 选择性移植（只取 MIT 的 Android 光学思路）。
     * 默认开：在现有 AGSL 折射/三开关语义之上叠加光感层，不改原有公式；关闭时逐像素回退。
     */
    const val KEY_QYIN = "glass_qyin_light"
    const val DEFAULT_QYIN_ON = true
    // dev-1112 §19.265：清透度/按压光晕入口删除，固定 100% + 开启 + 强度 100%，旧存档值不再生效。
    const val DEFAULT_QYIN_CLARITY = 100
    const val KEY_QYIN_CLARITY = "glass_qyin_clarity"
    const val KEY_QYIN_GLINT = "glass_qyin_glint"
    const val KEY_QYIN_SHINE = "glass_qyin_shine"
    const val DEFAULT_QYIN_SHINE = 100

    fun qyinOn(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostQyinOn
        else prefs(context)?.getBoolean(KEY_QYIN, DEFAULT_QYIN_ON) ?: DEFAULT_QYIN_ON

    /** 清透度固定 100%（旧存档里的自定义值不再读取） */
    fun qyinClarity(context: Context): Int = DEFAULT_QYIN_CLARITY

    /** 按压光晕固定开启 */
    fun qyinGlint(context: Context): Boolean = true

    /** 按压光晕强度固定 100%（旧存档里的自定义值不再读取） */
    fun qyinShine(context: Context): Int = DEFAULT_QYIN_SHINE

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
    private var hostTintCustom = false
    @Volatile
    private var hostRowRegions = true
    /** 透镜边缘（物理折射）的宿主副本：宿主读不到 App prefs，只能随 CONFIG 带过来 */
    @Volatile
    private var hostLensOn = false

    /** 经典玻璃的宿主副本：同 lensOn，宿主读不到 App prefs */
    @Volatile
    private var hostClassic = false

    /** dev-1072：通知中心玻璃皮肤（实验）的宿主副本；宿主读不到 App prefs，随 CONFIG 带过来 */
    @Volatile
    private var hostShadeGlass = false

    /** dev-1077 §19.243：玻璃质感（0=透明 1=磨砂 2=纹理）的宿主副本 */
    @Volatile
    private var hostMaterial = 0

    // dev-1195 §19.349：宿主配置到达序号/墙钟龄，用于判断 classic/lens 异常是否来自中途广播或旧拒绝计数。
    private val hostConfigSeq = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile
    private var hostConfigAt = 0L

    /** 背景快照总开关的宿主副本：宿主读不到 App prefs，不随配置带过来就会恒为 false，
     *  导致宿主行窗每帧都判「无图」、玻璃折射永远不画（dev-900 修正） */
    @Volatile
    private var hostSnapshotOn = false

    /** dev-1036 §19.194：Qyin 液态光感在宿主进程里的副本（宿主读不到 App prefs） */
    @Volatile
    private var hostQyinOn = DEFAULT_QYIN_ON
    @Volatile
    private var hostQyinClarity = DEFAULT_QYIN_CLARITY
    @Volatile
    private var hostQyinGlint = true
    @Volatile
    private var hostQyinShine = DEFAULT_QYIN_SHINE

    /** 宿主收到 App 下发的磨砂配置 */
    fun applyHostConfig(
        on: Boolean,
        radiusDp: Int,
        brightness: Int,
        rows: Boolean,
        tintRgb: Int = DEFAULT_TINT_RGB,
        tintOriginal: Boolean = false,
        tintCustom: Boolean = false,
        density: Int = DEFAULT_TINT_DENSITY,
        style: Int = DEFAULT_STYLE,
        lensOn: Boolean = false,
        classic: Boolean = false,
        gpu: String = GPU_DEFAULT,
        snapshotOn: Boolean = false,
        qyinOn: Boolean = DEFAULT_QYIN_ON,
        qyinClarity: Int = DEFAULT_QYIN_CLARITY,
        qyinGlint: Boolean = true,
        qyinShine: Int = DEFAULT_QYIN_SHINE,
        shadeGlass: Boolean = false,
        material: Int = 0,
        capsuleSquare: Boolean = false
    ) {
        val hadCfg = hostGlassReceived
        val oldForceWhite = !hostClassic && !hostGlassOn && !hostSnapshotOn &&
            hostStyle != 2 &&
            !runCatching { GlassSnapshot.stripFresh(3_000L) }.getOrDefault(false) &&
            ToneSignal.current() == null
        val oldWallpaperOn = hostSnapshotOn
        val oldLensOn = hostLensOn
        val oldGlassOn = hostGlassOn
        val oldClassic = hostClassic
        val oldTone = intArrayOf(hostStyle, hostBrightness, hostTintRgb, hostTintCustom.hashCode(),
            hostTintOriginal.hashCode(), hostDensity)
        hostStyle = style.coerceIn(0, STYLE_NAMES.size - 1)
        hostGlassOn = on
        hostRadiusDp = radiusDp.coerceIn(1, MAX_RADIUS_DP)
        hostBrightness = brightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        hostTintRgb = tintRgb and 0xFFFFFF
        hostTintOriginal = tintOriginal
        hostTintCustom = tintCustom
        hostDensity = density.coerceIn(0, 100)
        hostRowRegions = true
        hostLensOn = lensOn
        hostClassic = classic
        hostSnapshotOn = snapshotOn
        hostQyinOn = qyinOn
        // dev-1112 §19.265：清透度/按压光晕固定口径，宿主侧同样忽略旧配置值
        hostQyinClarity = DEFAULT_QYIN_CLARITY
        hostQyinGlint = true
        hostQyinShine = DEFAULT_QYIN_SHINE
        hostShadeGlass = shadeGlass
        hostMaterial = material.coerceIn(0, 2)
        hostCapsuleSquare = capsuleSquare
        hostGpuRaw = gpu
        // 实时帧不在这里自动接：连不上时会一直重试，还平白多一条后台线程。
        // 只在用户明确开了「实时背景」后由 HostBigCapsule 按需接（dev-734）。
        hostGlassReceived = true
        hostConfigAt = SystemClock.uptimeMillis()
        hostConfigSeq.incrementAndGet()
        // dev-1044：只在壁纸来源开关真正切换时清对应帧；密度/颜色等配置刷新不能反复清空玻璃。
        if (hadCfg && oldWallpaperOn != hostSnapshotOn) runCatching { GlassSnapshot.clearFrames() }
        if (hadCfg) {
            val newTone = intArrayOf(hostStyle, hostBrightness, hostTintRgb, hostTintCustom.hashCode(),
                hostTintOriginal.hashCode(), hostDensity)
            val sourceChanged = oldWallpaperOn != hostSnapshotOn || oldLensOn != hostLensOn ||
                oldGlassOn != hostGlassOn || oldClassic != hostClassic
            val newForceWhite = !hostClassic && !hostGlassOn && !hostSnapshotOn &&
                hostStyle != 2 &&
                !runCatching { GlassSnapshot.stripFresh(3_000L) }.getOrDefault(false) &&
                ToneSignal.current() == null
            if (!oldTone.contentEquals(newTone) || oldForceWhite != newForceWhite || sourceChanged) {
                forgetAllTone()
            }
        }
    }

    /**
     * 诊断用：宿主进程磨砂配置到底通没通。宿主读不到 App 的 prefs，面板行判真模糊之前，
     * 必须先看清「配置收没收到、开关实际是开是关」，否则纯色板和玻璃板分不清。
     */
    fun hostGlassDiag(context: Context): String {
        val en = enabled(context)
        val rgb = "#%06X".format(hostTintRgb and 0xFFFFFF)
        return "磨砂=$en 透镜=${if (hostLensOn) "开" else "关"} 收到配置=$hostGlassReceived " +
            "宿主开关=$hostGlassOn 浓度=$hostDensity 样式=${styleName(hostStyle)} 底色=$rgb " +
            "小胶囊提亮=+${smallBrightenPercent()}%"
    }

    /** dev-1195：QS 汇总行用的精简宿主配置时序，不改变任何门控读取口径。 */
    fun hostConfigBrief(): String {
        if (!hostProcess) return "App"
        if (!hostGlassReceived) return "默认"
        val age = (SystemClock.uptimeMillis() - hostConfigAt).coerceAtLeast(0L)
        return "#${hostConfigSeq.get()}@${age}ms" +
            "(磨${if (hostGlassOn) 1 else 0}/透${if (hostLensOn) 1 else 0}" +
            "/经${if (hostClassic) 1 else 0}/皮${if (hostShadeGlass) 1 else 0}" +
            "/材${hostMaterial.coerceIn(0, 2)})"
    }

    /** 透镜边缘（物理折射）开关：默认开，关掉就是平面玻璃（只着色，不弯折背景） */
    const val KEY_EDGE_LENS = "glass_edge_lens"
    const val DEFAULT_EDGE_LENS = false

    fun lensOn(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostLensOn
        else if (hostProcess) true
        else prefs(context)?.getBoolean(KEY_EDGE_LENS, DEFAULT_EDGE_LENS) ?: DEFAULT_EDGE_LENS

    /** 这枚胶囊是否要走「玻璃板」而不是纯色板：磨砂开，或者透镜开 */
    /**
     * 这段决定注入行画玻璃还是画一块纯色板。
     *
     * 坑：宿主是别人的进程，读不到 App 的 SharedPreferences，配置只能靠 CONFIG 广播带过去；
     * 而后台进程收广播会排队甚至丢。花走的是直连所以能到，配置走广播到不了，
     * 于是宿主那边 enabled/lensOn 都是自己沙盒里的默认 false，这里返回 false，
     * 注入行直接退成 StylePlateDrawable —— 一层纯色，连模糊都没有，更谈不上折射。
     * 用户调多少参数都不会有反应，原因就在这里。
     *
     * 所以：注入行没收到配置时，按"要玻璃"处理（这也是用户的默认用法），
     * 配置到了再按配置走。
     */
    fun glassPath(context: Context): Boolean {
        if (hostProcess && !hostGlassReceived) return true
        return enabled(context) || lensOn(context)
    }

    fun enabled(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostGlassOn
        else prefs(context)?.getBoolean(KEY_ENABLED, false) ?: false

    /** 逐行区域模糊：固定开启（dev-1112 §19.265 起设置页开关删除，忽略旧存档） */
    fun rowRegions(context: Context): Boolean = true

    fun classicGlass(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostClassic
        else prefs(context)?.getBoolean(KEY_CLASSIC, false) ?: false

    /** dev-1072 §19.235：通知中心玻璃皮肤（实验，默认关；宿主未收到配置时按关） */
    fun shadeGlassSkin(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostShadeGlass
        else prefs(context)?.getBoolean(KEY_SHADE_GLASS, false) ?: false

    /**
     * dev-1193 §19.347：通知中心/QS/滑块/编辑页不再使用「通知中心玻璃皮肤」独立实验总闸，
     * 统一跟随胶囊玻璃路径（磨砂档 [enabled] 或透镜 [lensOn] 任一可用即注入）。
     * 旧 [KEY_SHADE_GLASS] 存档、[hostShadeGlass] 下发字段与 glass_query 返回保留，
     * 仅不再作为绘制门控；调用方需要旧实验值做迁移/诊断时仍可用 [shadeGlassSkin]。
     */
    fun shadeGlassActive(context: Context): Boolean = glassPath(context)

    /** 诊断用：宿主进程里通知玻璃开关的实际状态（不依赖 Context） */
    fun hostShadeGlassOn(): Boolean = hostShadeGlass

    // ==== dev-1077 §19.243：玻璃质感三选一（透明 / 磨砂 / 纹理）====
    // KEY_GLASS_MATERIAL 存原始档位；「磨砂」与既有 KEY_ENABLED 同值（enabled 为真即磨砂档），
    // 选磨砂时把 KEY_ENABLED 置开，选透明/纹理时置关，不再新增第二个磨砂开关。
    const val KEY_GLASS_MATERIAL = "glass_material"
    const val MATERIAL_CLEAR = 0
    const val MATERIAL_FROSTED = 1
    const val MATERIAL_TEXTURE = 2

    /** 原始档位（0/1/2）：宿主用下发副本，App 用 prefs */
    fun materialRaw(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostMaterial.coerceIn(0, 2)
        else (prefs(context)?.getInt(KEY_GLASS_MATERIAL, MATERIAL_CLEAR) ?: MATERIAL_CLEAR).coerceIn(0, 2)

    /** 生效档位：磨砂开关开 -> 磨砂；否则按原始档位（纹理/透明） */
    fun material(context: Context): Int = when {
        enabled(context) -> MATERIAL_FROSTED
        materialRaw(context) == MATERIAL_TEXTURE -> MATERIAL_TEXTURE
        else -> MATERIAL_CLEAR
    }

    fun materialName(m: Int): String = when (m) {
        MATERIAL_FROSTED -> "磨砂"
        MATERIAL_TEXTURE -> "纹理"
        else -> "透明"
    }

    /** 纹理档：玻璃内流纹/水波纹（整面扭曲 + 3D 法线扰动） */
    fun rippleOn(context: Context): Boolean = material(context) == MATERIAL_TEXTURE


    fun radiusDp(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostRadiusDp
        else {
            val sp = prefs(context)
            if (sp == null) DEFAULT_RADIUS_DP
            else if (sp.contains(KEY_BLUR_PCT)) {
                val pct = sp.getInt(KEY_BLUR_PCT, 0).coerceIn(0, 100)
                (pct * MAX_RADIUS_DP / 100f).roundToInt().coerceIn(1, MAX_RADIUS_DP)
            } else {
                sp.getInt(KEY_RADIUS_DP, DEFAULT_RADIUS_DP).coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP)
            }
        }

    /** 设置页滑条位置：0..100。老库里存的是 dp，按比例折过来，不改既有换算 */
    fun blurPercent(context: Context): Int {
        if (hostProcess && hostGlassReceived) {
            return (hostRadiusDp * 100f / MAX_RADIUS_DP).roundToInt().coerceIn(1, 100)
        }
        val defPct = (DEFAULT_RADIUS_DP * 100f / MAX_RADIUS_DP).roundToInt().coerceIn(1, 100)
        val sp = prefs(context) ?: return defPct
        if (sp.contains(KEY_BLUR_PCT)) return sp.getInt(KEY_BLUR_PCT, 1).coerceIn(1, 100)
        val dp = sp.getInt(KEY_RADIUS_DP, DEFAULT_RADIUS_DP).coerceIn(1, MAX_RADIUS_DP)
        return (dp * 100f / MAX_RADIUS_DP).roundToInt().coerceIn(1, 100)
    }

    /** 底色色相：只取 RGB，alpha 一律由亮度滑杆叠加 */
    fun tintRgb(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostTintRgb
        else (prefs(context)?.getInt(KEY_TINT_RGB, DEFAULT_TINT_RGB) ?: DEFAULT_TINT_RGB) and 0xFFFFFF

    /** 底色浓度：0..100（dev-920 起最高可到 100% 不透明；0..55 保持原 25%~44% 手感） */
    fun density(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostDensity
        else (prefs(context)?.getInt(KEY_TINT_DENSITY, DEFAULT_TINT_DENSITY) ?: DEFAULT_TINT_DENSITY)
            .coerceIn(0, 100)

    /** 浓度 0..100 → 纯色兜底/底色判定的 alpha：0..55 为 25%~44%，55..100 抬到 100%（255） */
    private fun densityAlphaOf(v: Int): Int {
        val d = v.coerceIn(0, 100)
        val a = if (d <= DEFAULT_TINT_DENSITY) {
            64f + d * 0.9f
        } else {
            val base = 64f + DEFAULT_TINT_DENSITY * 0.9f
            base + (d - DEFAULT_TINT_DENSITY) / (100f - DEFAULT_TINT_DENSITY) * (255f - base)
        }
        return a.toInt().coerceIn(48, 255)
    }

    /** 彩色档的实际 alpha：浓度单独控制，最高到 100% */
    /** 给设置页滑杆显示用：把 0..100 的浓度值换算成实际显示的百分比（100 → 100%） */
    fun densityPercent(v: Int): Int = Math.round(densityAlphaOf(v) * 100f / 255f)

    /**
     * 实际用于绘制的底色：亮度改名「明度」后只调 HSV 的 V，浓度只调 alpha。
     * 初始档保持原样，不受两个滑杆影响。
     */
    fun effectiveTintRgb(context: Context, small: Boolean = false): Int {
        val raw = tintRgb(context)
        val rgb = if (tintOriginal(context)) raw else {
            val f = 0.6f + brightness(context) / 100f * 0.8f
            val hsv = FloatArray(3)
            Color.colorToHSV(raw, hsv)
            hsv[2] = (hsv[2] * f).coerceIn(0f, 1f)
            Color.HSVToColor(hsv) and 0xFFFFFF
        }
        return if (small) brightenForSmall(rgb) else rgb
    }

    /** 纯色兜底：以前固定 0xF2（95%）——彩色因此永远像实心漆，现在跟浓度走 */
    fun solidTint(context: Context, small: Boolean = false): Int {
        // 纯色兜底/快照/实时/底板统一走同一套样式浓度，不再和样式档基础 alpha 脱节
        val a = fillAlpha(context, style(context))
        return (a shl 24) or glassRgb(context, small)
    }

    /** 所有材质路径共用的底色透明度：初始档固定 0x6B，其余按样式档基础 alpha × 浓度滑杆 */
    private fun fillAlpha(context: Context, style: Int): Int =
        if (tintOriginal(context)) 0x6B else scaledAlpha(context, style, live = false)

    /** 「初始」档：固定用最早那版的旧透明度，不跟亮度滑杆 */
    fun tintOriginal(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostTintOriginal
        else prefs(context)?.getBoolean(KEY_TINT_ORIGINAL, false) ?: false

    /** 当前是否使用自定义底色（样式 D 的固定暗色、样式 C 的奶油暖白不再覆盖它） */
    fun tintCustom(context: Context): Boolean =
        if (hostProcess && hostGlassReceived) hostTintCustom
        else prefs(context)?.getBoolean(KEY_TINT_CUSTOM, false) ?: false

    /**
     * 取色盘 alpha（0..255）→ 现有「底色浓度」滑杆值（0..100）。
     * 按当前样式档 snapshotted 的缩放曲线反推，保证选完自定义颜色时实际玻璃浓度尽量贴近取色盘。
     */
    fun densityForAlpha(context: Context, alpha: Int): Int {
        val base = styleBaseAlpha(style(context)).toFloat().coerceAtLeast(1f)
        val a = alpha.coerceIn(6, 255).toFloat()
        val d = if (a <= base) {
            a / base * DEFAULT_TINT_DENSITY
        } else {
            DEFAULT_TINT_DENSITY +
                (a - base) / (255f - base) * (100f - DEFAULT_TINT_DENSITY)
        }
        return d.roundToInt().coerceIn(0, 100)
    }

    /**
     * 浅底（黄/白）时图标、描边都要换深色。
     *
     * 底色是半透明的，不能按纯色 RGB 判：白色配 16% 浓度压在深色壁纸上，视觉是暗的，
     * 但纯白 RGB 亮度 1.0 会被判成「浅底」，于是整屏黑字。这里先把底色按 alpha
     * 叠到中性灰（0.5）上，得到「玻璃实际看起来的亮度」再判。
     */
    fun light(context: Context, small: Boolean = false, styleOverride: Int = -1): Boolean {
        if (styleOverride < 0 && forceWhiteText(context)) return false
        val st = if (styleOverride >= 0) styleOverride.coerceIn(0, STYLE_NAMES.size - 1) else style(context)
        val rgb = glassRgb(context, small, st)
        val a = fillAlpha(context, st) / 255.0
        // dev-841：拿得到真实明暗（状态栏信号 / 按需截图）就把「底」按浅=1、深=0 合成，
        // 按合成后实际亮度判；拿不到才沿用中性灰 0.5 的老口径（阈值 0.62）。
        val sig = ToneSignal.current()
        val base = when {
            sig == null -> 0.5
            sig -> 1.0
            else -> 0.0
        }
        val r = (rgb ushr 16 and 255) / 255.0 * a + base * (1 - a)
        val g = (rgb ushr 8 and 255) / 255.0 * a + base * (1 - a)
        val b = (rgb and 255) / 255.0 * a + base * (1 - a)
        val lum = 0.299 * r + 0.587 * g + 0.114 * b
        return if (sig == null) lum > 0.62 else lum > 0.5
    }

    /**
     * dev-935 引入、dev-936 修正；dev-1044（§19.208）修订：壁纸开关不再是折射/自适应总闸。
     * 经典玻璃或磨砂开启、壁纸源开启、存在新鲜实时玻璃帧，或已有字色信号时恢复自适应；
     * 仅在材质本身接近实色、且没有任何可用于判色的背景/明暗信号时固定白字。
     */
    fun forceWhiteText(context: Context): Boolean {
        if (hostProcess && !hostGlassReceived) return false
        // C 奶油预设底板是暖乳白，纯黑兜底分支不能继续把字钉成白色
        if (style(context) == 2 && !tintCustom(context) && !tintOriginal(context)) return false
        if (classicGlass(context) || enabled(context)) return false
        if (wallpaperSourceEnabled(context)) return false
        if (runCatching { GlassSnapshot.stripFresh(3_000L) }.getOrDefault(false)) return false
        if (ToneSignal.current() != null) return false
        return true
    }

    fun textColor(context: Context, small: Boolean = false): Int =
        if (forceWhiteText(context) || IslandLayout.isLandscape(context)) Color.WHITE
        else if (light(context, small)) Color.parseColor("#FF101014") else Color.WHITE

    /**
     * 副标题/计数：以前是 60% 白，压在浅色玻璃上等于「跟背景一个色」。
     * 现在按底色明暗给到 92% 以上，再用反色描影把边缘从背景里拎出来。
     */
    fun subTextColor(context: Context, small: Boolean = false): Int =
        if (forceWhiteText(context) || IslandLayout.isLandscape(context)) Color.WHITE
        else if (light(context, small)) Color.parseColor("#F2101214") else Color.parseColor("#F0FFFFFF")

    /**
     * 按**胶囊底下实际的颜色**定字色（dev-750）。
     *
     * 以前只按配置底色判一次，白壁纸配薄底时字是白的，等于白压白。
     * 现在先采快照里这一行的真实颜色，再把用户选的底色 tint 合成上去 ——
     * 玻璃上看到的是「背景 × (1-a) + tint × a」，只采背景不看 tint 会判错。
     *
     * 采样不可用（快照没到 / 还没排版）就退回按配置推导，行为与旧版一致。
     */
    /** dev-841：走过 applyTextContrast 的根视图（弱引用）—— 明暗信号一变，按新信号重刷这批 */
    private val toneRoots: MutableSet<View> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    private val toneMain: android.os.Handler by lazy {
        android.os.Handler(android.os.Looper.getMainLooper())
    }

    /**
     * dev-841：明暗信号变了（状态栏切明暗 / 截图量到新值）。
     * 在屏的字已经按旧信号定过色 —— 把登记过的根视图重刷一遍，
     * 再让大胶囊重铺一次材质（它自绘的文字不走 TextView，要走自己的刷新）。
     */
    fun onToneChanged() {
        runCatching {
            toneMain.post {
                val roots = synchronized(toneRoots) { toneRoots.toList() }
                for (v in roots) {
                    runCatching { if (v.isAttachedToWindow) applyTextContrast(v) }
                }
                runCatching { BigCapsulePanelHost.peek()?.refreshMaterials() }
                runCatching { HostBigCapsule.refreshMaterials() }
            }
        }
    }

    /** dev-925：底色/样式/浓度换了一套，旧的字色滞后缓存不能留着（浅→深要 >0.63 才翻） */
    fun forgetAllTone() {
        synchronized(toneCache) { toneCache.clear() }
        synchronized(paintedLight) { paintedLight.clear() }
        runCatching {
            val roots = synchronized(toneRoots) { toneRoots.toList() }
            for (v in roots) {
                runCatching { forgetTone(v) }
            }
        }
        onToneChanged()
    }

    fun applyTextContrast(view: View) {
        runCatching { synchronized(toneRoots) { toneRoots.add(view) } }
        if (forceWhiteText(view.context)) {
            tonePending.remove(view)
            paintTextContrast(view, false)
            return
        }
        // 建行那一刻 view 还没量过尺寸，getLocationOnScreen 给的还是 0，
        // 直接采会判错（白底也可能被判成暗）。等这一帧排版完成、真正画之前再定色，
        // 用户看到的第一帧就已经是对的颜色，不会先白后黑闪一下。
        if (!view.isLaidOut || view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) {
            val tries = tonePending[view] ?: 0
            if (tries < 2) {
                tonePending[view] = tries + 1
                val vto = view.viewTreeObserver
                if (vto.isAlive) {
                    vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            runCatching { vto.removeOnPreDrawListener(this) }
                            applyTextContrast(view)
                            return true
                        }
                    })
                }
            } else {
                // 两次都没等到排版（行被立刻回收）：按配置色收尾，不留监听
                tonePending.remove(view)
                paintTextContrast(
                    view,
                    if (IslandLayout.isLandscape(view.context)) false
                    else light(view.context, isSmallCapsule(view))
                )
            }
            return
        }
        tonePending.remove(view)
        // dev-899：这块 View 自己位置上的快照采样优先，ToneSignal 只是兜底。
        // 以前 ToneSignal.current() 有效 30 秒，先拿它会把刚换页面后的旧明暗压过
        // 快照里的真实背景，行显示后才被 400ms ticker 慢慢纠回来，字色换得很慢。
        // dev-1024：横屏默认白字，只有拿到真实当前背景帧才按采样翻色。
        val sampled = sampledBackgroundLight(view)
        paintTextContrast(
            view,
            if (IslandLayout.isLandscape(view.context)) sampled ?: false
            else sampled ?: ToneSignal.current() ?: light(view.context, isSmallCapsule(view))
        )
    }

    /**
     * 建行当场定色：不依赖 View 是否已排版，用调用方算好的屏幕矩形采样。
     * 快照没到 / 矩形无效时退回配置色，之后 `GlassPillDrawable` 的版本号检查会再纠正。
     */
    fun applyTextContrastFor(view: View, left: Int, top: Int, right: Int, bottom: Int) {
        synchronized(toneRoots) { toneRoots.add(view) }
        tonePending.remove(view)
        if (forceWhiteText(view.context)) {
            paintTextContrast(view, false)
            return
        }
        val small = isSmallCapsule(view)
        val sampled = runCatching {
            sampledLightFor(view.context, view, left, top, right, bottom, small)
        }.getOrNull()
        // dev-899：建行当场优先用这一行屏幕矩形的快照采样；ToneSignal 只在没有快照时兜底
        paintTextContrast(
            view,
            if (IslandLayout.isLandscape(view.context)) sampled ?: false
            else sampled ?: ToneSignal.current() ?: light(view.context, small)
        )
    }

    /** 还没排版就被要求定色的行：记着重试次数，避免无限注册 PreDraw */
    private val tonePending = java.util.WeakHashMap<View, Int>()

    /** 图标圆底/进度条等自绘底：随所在胶囊判定的明暗自动翻深/浅色 */
    private data class ToneBgSpec(
        val view: View,
        val darkColor: Int,
        val lightColor: Int,
        /** <0 画椭圆（头像/图标圆底），>=0 按圆角矩形 */
        val radiusPx: Float,
        val strokeWidthPx: Int,
        val strokeDark: Int,
        val strokeLight: Int
    )

    private val toneBgSpecs: MutableMap<View, ToneBgSpec> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, ToneBgSpec>())

    private fun inSubtree(v: View, root: View): Boolean {
        var cur: View? = v
        while (cur != null) {
            if (cur === root) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun applyToneBg(spec: ToneBgSpec, lightMode: Boolean) {
        val gd = (spec.view.background as? android.graphics.drawable.GradientDrawable)
            ?: android.graphics.drawable.GradientDrawable().also { spec.view.background = it }
        if (spec.radiusPx < 0f) {
            gd.shape = android.graphics.drawable.GradientDrawable.OVAL
        } else {
            gd.shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            gd.cornerRadius = spec.radiusPx
        }
        gd.setColor(if (lightMode) spec.lightColor else spec.darkColor)
        if (spec.strokeWidthPx > 0) {
            gd.setStroke(spec.strokeWidthPx, if (lightMode) spec.strokeLight else spec.strokeDark)
        } else {
            gd.setStroke(0, 0)
        }
    }

    /**
     * 给图标圆底/进度条/按钮注册随字色明暗翻色的底色：
     * 深色胶囊用 [darkColor]，浅色奶油/亮底用 [lightColor]。
     * 注册后每次 applyTextContrast/paintTextContrast 会按同一判定刷新，不会残留写死的白半透明。
     */
    fun registerToneBackground(
        view: View,
        darkColor: Int,
        lightColor: Int,
        radiusPx: Float = -1f,
        strokeWidthPx: Int = 0,
        strokeDark: Int = 0,
        strokeLight: Int = 0
    ) {
        val spec = ToneBgSpec(view, darkColor, lightColor, radiusPx, strokeWidthPx, strokeDark, strokeLight)
        toneBgSpecs[view] = spec
        val forced = forceWhiteText(view.context)
        val lightMode = if (forced) false else synchronized(paintedLight) { paintedLight[view] }
            ?: if (IslandLayout.isLandscape(view.context)) false else light(view.context, isSmallCapsule(view))
        applyToneBg(spec, lightMode)
    }


    private val toneAwareCallbacks: MutableMap<View, (Boolean) -> Unit> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<View, (Boolean) -> Unit>())

    /** 进度条底色等无法用 GradientDrawable 统一刷新的元素，可注册回调按明暗切换 */
    fun registerToneAware(view: View, apply: (Boolean) -> Unit) {
        toneAwareCallbacks[view] = apply
        val forced = forceWhiteText(view.context)
        val lightMode = if (forced) false else synchronized(paintedLight) { paintedLight[view] }
            ?: if (IslandLayout.isLandscape(view.context)) false else light(view.context, isSmallCapsule(view))
        apply(lightMode)
    }

    private fun paintToneBackgrounds(root: View, lightMode: Boolean) {
        val specs = synchronized(toneBgSpecs) { toneBgSpecs.values.toList() }
        for (spec in specs) {
            if (inSubtree(spec.view, root)) runCatching { applyToneBg(spec, lightMode) }
        }
        val callbacks = synchronized(toneAwareCallbacks) { toneAwareCallbacks.entries.toList() }
        for ((v, apply) in callbacks) {
            if (inSubtree(v, root)) runCatching { apply(lightMode) }
        }
    }

    private fun paintTextContrast(view: View, lightBackground: Boolean) {
        // 描影全部取消：深底黑晕、浅底白晕铺在玻璃上都发灰，
        // 一行字看起来像蒙了层脏东西。字色只按明暗切一次，不再叠任何 halo。
        val forcedWhite = forceWhiteText(view.context)
        val landscapeWhite = IslandLayout.isLandscape(view.context) && !lightBackground
        val title = if (forcedWhite || landscapeWhite) Color.WHITE
            else if (lightBackground) Color.parseColor("#FF101014") else Color.WHITE
        val sub = if (forcedWhite || landscapeWhite) Color.WHITE
            else if (lightBackground) Color.parseColor("#F2101214") else Color.parseColor("#F0FFFFFF")
        var titleDone = false
        walkText(view) { tv ->
            tv.setShadowLayer(0f, 0f, 0f, 0)
            val want = if (!titleDone) title else sub
            if (tv.currentTextColor != want) tv.setTextColor(want)
            titleDone = true
        }
        // dev-925：自绘图标/自绘文字（播放按钮等）扫不到 TextView，单独记下这一行判定的明暗，
        // 并让子 View 重画，避免标题翻黑后图标还留在白色。
        val effectiveLight = if (forcedWhite) false else lightBackground
        synchronized(paintedLight) { paintedLight[view] = effectiveLight }
        paintToneBackgrounds(view, effectiveLight)
        invalidateNonText(view)
    }

    private val paintedLight = java.util.WeakHashMap<View, Boolean>()

    /** 给自绘元素（播放按钮/自绘文字）用：优先沿用所在行的实际采样判定 */
    fun resolvedLightFor(view: View): Boolean {
        if (forceWhiteText(view.context)) return false
        var cur: View? = view
        while (cur != null) {
            synchronized(paintedLight) { paintedLight[cur]?.let { return it } }
            cur = cur.parent as? View
        }
        val sampled = sampledBackgroundLight(view)
        if (IslandLayout.isLandscape(view.context)) return sampled ?: false
        return sampled ?: ToneSignal.current() ?: light(view.context, isSmallCapsule(view))
    }

    private fun invalidateNonText(view: View) {
        if (view !is android.widget.TextView) view.invalidate()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) invalidateNonText(view.getChildAt(i))
        }
    }

    /** 上次判定的明暗，用来做滞后，避免壁纸一抖字色就黑/白来回跳 */
    private val toneCache = java.util.WeakHashMap<Any, Boolean>()

    /**
     * 背景换了一张：这行 View 的明暗判定作废。
     *
     * 滞后阈值是给「同一张背景轻微抖动」用的。背景整个换了还带着旧判定，
     * 从深色桌面滑到浅色页面时就会出现「该翻黑却一直白」——要等到 lum>0.63 才翻，
     * 而合成底色之后经常卡在 0.6 附近，永远翻不过来。
     */
    fun forgetTone(view: View) {
        toneCache.remove(view)
    }

    /**
     * 量这一行胶囊**合成之后**的明暗。
     *
     * 取 5×3 个点就够判断，不要为了一个字色遍历整块像素。
     * 结果过滞后：浅→深要暗到 0.47 以下才翻，深→浅要亮到 0.63 以上才翻，
     * 中间这段保持原样，壁纸轻微变化不会让字色闪。
     */
    private fun sampledBackgroundLight(view: View): Boolean? {
        if (forceWhiteText(view.context)) return null
        if (view.width <= 0 || view.height <= 0 || !view.isAttachedToWindow) return null
        val loc = IntArray(2)
        runCatching { view.getLocationOnScreen(loc) }.onFailure { return null }
        return sampledLightFor(
            view.context, view,
            loc[0], loc[1], loc[0] + view.width, loc[1] + view.height,
            isSmallCapsule(view)
        )
    }

    /**
     * 按一段**屏幕矩形**量合成后的明暗（dev-752）。
     *
     * 展开胶囊盒时行还没排版，但目标位置是算得出来的（`topY + i*step`）。
     * 拿这个矩形直接采样，字色在建行那一刻就定了，动画飞过去的路上不会先白后黑。
     *
     * @param key 只用于滞后缓存（同一个 View 记住上次判定），可以传 null
     */
    fun sampledLightFor(
        context: Context,
        key: Any?,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        small: Boolean = false
    ): Boolean? {
        // dev-935/936：经典玻璃/磨砂/快照三开关同时关闭时，胶囊纯黑底配固定纯白字，直接短路不采样
        if (forceWhiteText(context)) return null
        // dev-925：优先用还在流的条带（宿主也有，5fps），没有/过期才退回玻璃快照 bitmap。
        // 以前宿主这里 bitmap 经常是空/旧，直接掉到状态栏明暗，浅色自定义胶囊被误判成深底白字。
        val tf = GlassSnapshot.toneFrame() ?: return null
        // dev-1024：横屏默认白字；桌面壁纸常驻帧在非桌面场景不是当前背景，不能用来判字色。
        if (IslandLayout.isLandscape(context) && !tf.actualScene) return null
        val bmp = tf.bitmap
        if (right - left < 4 || bottom - top < 4) return null
        val s = tf.scale.coerceAtLeast(0.0001f)
        // 快照可能只截了应用窗，原点不在屏幕 (0,0)：不减掉的话字色采样会整体偏一个状态栏
        val l = ((left - tf.originX) * s).toInt().coerceIn(0, bmp.width - 1)
        val t = ((top - tf.originY) * s).toInt().coerceIn(0, bmp.height - 1)
        val r = ((right - tf.originX) * s).toInt().coerceIn(l + 1, bmp.width)
        val b = ((bottom - tf.originY) * s).toInt().coerceIn(t + 1, bmp.height)
        var sr = 0.0
        var sg = 0.0
        var sb = 0.0
        var n = 0
        for (yi in 0 until 3) {
            val y = (t + (b - t) * (yi + 0.5f) / 3f).toInt().coerceIn(t, b - 1)
            for (xi in 0 until 5) {
                val x = (l + (r - l) * (xi + 0.5f) / 5f).toInt().coerceIn(l, r - 1)
                val c = bmp.getPixel(x, y)
                sr += (c ushr 16 and 255) / 255.0
                sg += (c ushr 8 and 255) / 255.0
                sb += (c and 255) / 255.0
                n++
            }
        }
        if (n == 0) return null
        // 合成用户的底色：玻璃上真正看到的是这一层，不是裸背景
        val tint = runCatching { liveTint(context, small) }.getOrElse { 0 }
        val ta = (tint ushr 24 and 255) / 255.0
        val tr = (tint ushr 16 and 255) / 255.0
        val tg = (tint ushr 8 and 255) / 255.0
        val tb = (tint and 255) / 255.0
        val cr = (sr / n) * (1.0 - ta) + tr * ta
        val cg = (sg / n) * (1.0 - ta) + tg * ta
        val cb = (sb / n) * (1.0 - ta) + tb * ta
        val lum = 0.299 * cr + 0.587 * cg + 0.114 * cb

        val prev = key?.let { toneCache[it] }
        val lightNow = when (prev) {
            null -> lum > 0.55
            true -> lum > 0.47
            else -> lum > 0.63
        }
        if (key != null) toneCache[key] = lightNow
        return lightNow
    }

    private fun walkText(view: View, out: (android.widget.TextView) -> Unit) {
        if (view is android.widget.TextView) out(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) walkText(view.getChildAt(i), out)
    }

    fun brightness(context: Context): Int =
        if (hostProcess && hostGlassReceived) hostBrightness
        else (prefs(context)?.getInt(KEY_BRIGHTNESS, DEFAULT_BRIGHTNESS) ?: DEFAULT_BRIGHTNESS)
            .coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)

    /** 快照/实时玻璃层的实际色相：样式 D 非自定义时固定暗色；小胶囊在此基础上再提亮一档 */
    private fun glassRgb(context: Context, small: Boolean, styleOverride: Int = -1): Int {
        val st = if (styleOverride >= 0) styleOverride.coerceIn(0, STYLE_NAMES.size - 1) else style(context)
        val custom = tintCustom(context)
        val original = tintOriginal(context)
        val base = when {
            !custom && st == 3 -> 0x0A0A0C
            !custom && !original && st == 2 -> 0xF3EADF
            else -> effectiveTintRgb(context)
        }
        return if (small) brightenForSmall(base) else base
    }

    /** 快照兜底层着色（原 TINT 42% 黑，默认档对齐 0x6B） */
    fun snapshotTint(context: Context, small: Boolean = false, styleOverride: Int = -1): Int {
        // 「初始」档仍回到最早的固定 42%；其余一律按样式档 ✕ 浓度滑杆算
        val st = if (styleOverride >= 0) styleOverride.coerceIn(0, STYLE_NAMES.size - 1) else style(context)
        val a = fillAlpha(context, st)
        return (a shl 24) or glassRgb(context, small, st)
    }

    /** 窗底/真模糊层薄着色（原 LIVE_TINT 32% 黑，默认档对齐 0x52） */
    fun liveTint(context: Context, small: Boolean = false, styleOverride: Int = -1): Int {
        // 初始档固定 0x5C（36%）；真模糊底下再薄一点
        val st = if (styleOverride >= 0) styleOverride.coerceIn(0, STYLE_NAMES.size - 1) else style(context)
        val a = if (tintOriginal(context)) 0x5C else scaledAlpha(context, st, live = true)
        return (a shl 24) or glassRgb(context, small, st)
    }

    /** 纯色底板（不做模糊）也用同一套样式浓度：StylePlateDrawable 从这里取底色 */
    fun solidPlateTint(context: Context, small: Boolean = false, styleOverride: Int = -1): Int =
        snapshotTint(context, small, styleOverride)

    /**
     * 样式档底板的实色（dev-723）：C 奶油走暖乳白 —— 三档都是同一块用户底色只换 alpha，
     * 在白底页面上四档会长得一模一样，只有 C 换色才认得出「奶油」。
     * 「初始」档（不选样式）仍沿用老底色，保持回滚口径。
     */
    fun plateTint(context: Context, small: Boolean = false, styleOverride: Int = -1): Int {
        val st = if (styleOverride >= 0) styleOverride.coerceIn(0, STYLE_NAMES.size - 1) else style(context)
        if (st == 2 && !tintOriginal(context) && !tintCustom(context)) {
            val a = scaledAlpha(context, 2, live = false)
            val rgb = if (small) brightenForSmall(0xF3EADF) else 0xF3EADF
            return (a shl 24) or rgb
        }
        return solidPlateTint(context, small, st)
    }

    /** 真正能不能画磨砂：开关开着 + 已拿到背景快照 */
    fun drawable(context: Context): Boolean = enabled(context) && GlassSnapshot.ready()

    /**
     * 给一行胶囊挂背景：磨砂开着就用 [GlassPillDrawable]（快照没就绪时它自己画纯色兜底，
     * 快照到了自动换成磨砂）；关着就退回纯色圆角 + 描边。音乐/消息/下载/通话四行统一走这里。
     */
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
    fun capsulePlate(
        host: View,
        blurBacked: Boolean = false,
        posProvider: (() -> IntArray)? = null,
        useStrip: Boolean = false,
        debugTag: String = "plate",
        small: Boolean = false,
        forceCapsule: Boolean = false
    ): Drawable {
        val ctx = host.context
        val density = ctx.resources.displayMetrics.density
        val hostH = if (host.height > 0) host.height.toFloat() else 58f * density
        // dev-1315 §19.472：横屏大胶囊行统一强制胶囊。显式嵌套判断，避免复合布尔被优化成相反结果；
        // 同时在这里兜底，任何调用方建 HostBig/Call/Download 行背景都走胶囊半径。
        var force = forceCapsule
        val landscapeNow = host.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        // dev-1316 §19.473：横屏下小胶囊/小面板（RowContent 等小胶囊底板）也统一胶囊半径，
        // 与 capsuleCornerPx 同口径，方形档只在竖屏生效。
        if (landscapeNow) force = true
        if (!force) {
            val cn = host.javaClass.simpleName
            val isBigRow = cn == "HostBigMusicRow" || cn == "HostBigMessageRow" ||
                cn == "HostBigCapsule" || cn == "CallCapsuleRow" || cn == "DownloadCapsuleRow"
            if (isBigRow) {
                if (landscapeNow) force = true
            }
        }
        val radius = if (force) {
            1000f * density
        } else {
            if (capsuleSquare(ctx)) minOf(8f * density, hostH / 2f) else 1000f * density
        }
        val strokeWidth = density.toInt()
        // 这里不再用 glassPath 当闸门。
        //
        // glassPath = 磨砂开 || 透镜开，两个值在宿主进程里都来自 CONFIG 广播：
        // 广播晚到 / 丢了，宿主就按自己沙盒里的默认 false 算，于是整行退回
        // StylePlateDrawable —— 一层纯色，连 GPU 都不会被调用（诊断里 行绘=0）。
        // 而用户在设置页明明看到「透镜=开」，两边各说各话。
        //
        // 现在只有一个开关说了算：经典玻璃。它关着（默认）就走玻璃；
        // 开了才回 v1.05.16 的条带老算法。
        val classicNow = runCatching { classicGlass(ctx) }.getOrDefault(false)
        // dev-939：经典玻璃或（磨砂/透镜都关）的纯色板分支，大小胶囊共用同一条 StylePlateDrawable；
        // 宿主未收到 CONFIG 前 glassPath 仍返回 true，不会在配置未到时误退化。
        val plateNow = classicNow || !glassPath(ctx)
        plateKind = if (plateNow) "plate(classic)" else "glass"
        if (plateNow) {
            if (small) markSmallCapsule(host)
            return StylePlateDrawable(ctx, radius, fixedRadius = true, small = small)
        }
        if (small) markSmallCapsule(host)
        return GlassPillDrawable(
            host = host,
            // dev-939：无快照兜底也走用户的底色（小胶囊提亮版），不再用透明色导致大胶囊退成 95% 纯黑
            fallbackColor = solidTint(ctx, small),
            tintColor = snapshotTint(ctx, small),
            liveTintColor = liveTint(ctx, small),
            tintProvider = { live -> if (live) liveTint(ctx, small) else snapshotTint(ctx, small) },
            strokeColor = strokeColor(ctx),
            strokeWidth = strokeWidth,
            blurBacked = blurBacked,
            fixedRadiusPx = radius,
            trackSnapshot = true,
            debugTag = debugTag,
            posProvider = posProvider,
            useStrip = useStrip
        )
    }

    /**
     * dev-1018：行窗/主窗的玻璃采样坐标必须读「实时窗口 attributes」，不能读 rootView.layoutParams。
     *
     * Window.setAttributes/updateViewLayout 只更新 Window 内部那份 mWindowAttributes，
     * DecorView.layoutParams 仍停在建窗时那一份（尤其行窗被大胶囊让位下推 352px 后），
     * GlassPillDrawable.screenPos() 退回 root.layoutParams 会一直采旧位置——
     * 现象就是「小胶囊移动了，玻璃里的折射背景停在原地」。
     */
    fun windowPillPosProvider(host: View, window: Window?): () -> IntArray {
        val out = IntArray(2)
        val loc = IntArray(2)
        return {
            val a = window?.attributes
            if (a == null) {
                out[0] = 0
                out[1] = 0
            } else {
                val dm = host.resources.displayMetrics
                val rootW = host.rootView?.width ?: host.width
                val ww = if (a.width > 0) a.width else rootW
                val left = when (a.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) {
                    Gravity.CENTER_HORIZONTAL -> (dm.widthPixels - ww) / 2 + a.x
                    Gravity.RIGHT -> dm.widthPixels - ww + a.x
                    else -> a.x
                }
                loc[0] = 0
                loc[1] = 0
                runCatching { host.getLocationInWindow(loc) }
                out[0] = left + loc[0]
                out[1] = a.y + loc[1]
            }
            out
        }
    }

    fun windowPill(
        host: View,
        radiusPx: Float,
        blurBacked: Boolean,
        trackSnapshot: Boolean,
        contentWidthPx: Float = -1f,
        /** dev-855：折射帧源优先用 system_server 直取的条带（GlassSnapshot.strip），大/小胶囊统一 */
        useStrip: Boolean = false,
        small: Boolean = false,
        /** dev-1018：实时窗口坐标；窗移动后玻璃采样跟窗走（null 时退回旧 screenPos） */
        posProvider: (() -> IntArray)? = null
    ): android.graphics.drawable.Drawable {
        val ctx = host.context
        val strokeWidth = ctx.resources.displayMetrics.density.toInt()
        val classicNow2 = runCatching { classicGlass(ctx) }.getOrDefault(false)
        val plateNow = classicNow2 || !glassPath(ctx)
        plateKind = if (plateNow) "plate(classic)" else "glass"
        if (small) markSmallCapsule(host)
        if (plateNow) {
            return StylePlateDrawable(ctx, radiusPx, fixedRadius = true, small = small)
        }
        return GlassPillDrawable(
            host = host,
            fallbackColor = solidTint(ctx, small),
            tintColor = snapshotTint(ctx, small),
            liveTintColor = liveTint(ctx, small),
            tintProvider = { live -> if (live) liveTint(ctx, small) else snapshotTint(ctx, small) },
            strokeColor = strokeColor(ctx),
            strokeWidth = strokeWidth,
            blurBacked = blurBacked,
            fixedRadiusPx = radiusPx,
            trackSnapshot = trackSnapshot,
            debugTag = "win",
            contentWidthPx = contentWidthPx,
            posProvider = posProvider,
            useStrip = useStrip
        )
    }

    fun applyPillBackground(
        view: View,
        radiusPx: Float,
        blurBacked: Boolean = false,
        useStrip: Boolean = false,
        small: Boolean = false,
        posProvider: (() -> IntArray)? = null,
        debugTag: String = "row"
    ) {
        val ctx = view.context
        val strokeWidth = ctx.resources.displayMetrics.density.toInt()
        if (small) markSmallCapsule(view)
        // dev-939：经典玻璃或磨砂/透镜都关 → 与 capsulePlate/windowPill 同一块 StylePlateDrawable；
        // 其余走 GlassPillDrawable（blurBacked 决定系统真模糊薄着色还是快照玻璃）。
        if (classicGlass(ctx) || !glassPath(ctx)) {
            view.background = StylePlateDrawable(ctx, radiusPx, fixedRadius = false, small = small)
            return
        }
        view.background = GlassPillDrawable(
            host = view,
            fallbackColor = solidTint(ctx, small),
            tintColor = snapshotTint(ctx, small),
            liveTintColor = liveTint(ctx, small),
            tintProvider = { live -> if (live) liveTint(ctx, small) else snapshotTint(ctx, small) },
            strokeColor = strokeColor(ctx),
            strokeWidth = strokeWidth,
            blurBacked = blurBacked,
            trackSnapshot = !blurBacked,
            useStrip = useStrip,
            posProvider = posProvider,
            debugTag = debugTag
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
    fun describe(context: Context): String = "样式=${styleName(style(context))}｜小胶囊提亮=+${smallBrightenPercent()}%｜" + when {
        !enabled(context) -> "关"
        BlurProbe.state == BlurProbe.WORKS ->
            "开（上次实测系统真模糊有效，半径 ${radiusDp(context)}dp）"
        BlurProbe.state == BlurProbe.BROKEN ->
            "开，实测无效，本地窗按快照兜底"
        HwBlur.available -> "开（${HwBlur.romName} 窗级模糊，${HwBlur.lastResult}）"
        !crossBlurEnabled -> "开，系统跨窗模糊未启用，快照兜底"
        GlassSnapshot.unavailable -> "开，但取不到背景快照，已回退纯色"
        else -> "开，还没实测；当前本地窗按快照兜底"
    }
}
