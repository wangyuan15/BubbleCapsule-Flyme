package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * dev-1072 §19.235：Flyme 通知卡片背景层 AGSL 玻璃（实验，默认关）。
 *
 * 只挂 `com.android.systemui.statusbar.notification.row.NotificationBackgroundView` 的 `onDraw`，
 * 把胶囊同款 [GlassGpu] 折射层按卡片自己的圆角/屏幕位置画在背景层：
 * - 磨砂开：原生 `mBackground`（含 Flyme 系统模糊）照常画，`onDraw` 之后叠四周 AGSL 边缘折射带；
 * - 磨砂关：`onDraw` 之前画整面 AGSL 玻璃，画成功才跳过原生 `onDraw`（`mBackground` 不再画）；
 *   没帧/没透镜/画失败都照走原生，不会出现空白卡片。
 *
 * 不改通知文字/图标/按钮颜色、点击、布局、动画与字色规则。
 * dev-1074 §19.237：拖动/滑动通知卡片时不再回退——去掉 260ms 触摸门控、位置变化改为按当前屏幕坐标跟着画、
 * 裁剪态按原生可见范围 clipRect 后照画。
 * dev-1075 §19.238：透明/淡入淡出不再回退——View/父链 alpha 交给系统渲染层统一乘算，NBV 的 mDrawableAlpha
 * 按比例传给 GlassGpu.draw(alpha=...)；只有不可见 / 展开动画中 / mDrawableAlpha<8 仍回退原生。
 * dev-1076 §19.239：磨砂开时改写 Flyme 原生通知卡的磨砂着色/模糊半径——原生固定 70%(0xB2) + 固定大半径，
 * 不读我们的「底色浓度」「模糊半径」；这里 hook NBV#setBlurBackground / MzBlurUtils#setBackgroundBlurDrawable 的入参，
 * 颜色换成 liveTint、半径换成 radiusDp（10 参版），只对 NotificationBackgroundView 生效。
 */
internal object ShadeGlassSkin {

    private const val TAG = "ShadeGlassSkin"
    private const val NBV_CLASS =
        "com.android.systemui.statusbar.notification.row.NotificationBackgroundView"
    private const val SHADE_WINDOW_CLASS =
        "com.android.systemui.shade.NotificationShadeWindowView"
    /** dev-1076 §19.239：Flyme 系统模糊入口（7 参版改颜色；10 参版改半径+颜色） */
    private const val MZBLUR_CLASS = "com.flyme.systemui.utils.MzBlurUtils"
    /** 10 参版 blur 半径入参单位 = 0.1dp（flyme-mod 同口径 BLUR_SCALE=10） */
    private const val MZ_BLUR_UNIT_PER_DP = 10

    /** 抬手后延迟这段时间补一帧重画（§19.237：触摸/拖动中不再回退原生，这里只负责补帧） */
    private const val RESTORE_DELAY_MS = 280L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clipPath = Path()
    private val loc = IntArray(2)
    // dev-1112 §19.265：QS 磨砂样式——模糊中心层 + 染色 + AGSL 边缘折射带
    private val frostedPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val frostedTintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frostedSrc = android.graphics.Rect()
    private val frostedDst = RectF()
    private val frostedClip = Path()
    private val qsFrostedCnt = AtomicInteger(0)
    private val qsFrostedFallbackCnt = AtomicInteger(0)

    @Volatile private var classLoader: ClassLoader? = null
    @Volatile private var installed = false
    @Volatile private var hookWhat = "未装"

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val touchRestore = Runnable { invalidateObserved() }

    private var fClipRadius: Field? = null
    private var fRadii: Field? = null
    private var fDrawableAlpha: Field? = null
    private var fClipTop: Field? = null
    private var fClipBottom: Field? = null
    // dev-1113 §19.266：通知收起/展开时 View 高度仍是整行高，原生背景按 mActualHeight 画可见高度
    private var fActualHeight: Field? = null
    private var actualRowClass: Class<*>? = null
    private var actualRowField: Field? = null
    private var actualRowMethod: java.lang.reflect.Method? = null
    private var fExpanding: Field? = null
    // dev-1118 §19.271：锁屏点亮瞬间 NBV.mBackground 可能还是白底/无模糊兜底；读它判断原生模糊是否就绪
    private var fNbvBg: Field? = null

    /** 见过的通知背景 View（弱引用）：开关切换时用来立即重画在屏卡片 */
    private val observed = WeakHashMap<View, Boolean>()

    /** 每个 View 上一次看到的屏幕几何；变了就认为在滑动/动画，回退原生 */
    private val lastGeom = WeakHashMap<View, Long>()

    private val painted = AtomicInteger(0)
    private val invisCnt = AtomicInteger(0)
    private val translucentCnt = AtomicInteger(0)
    private val expandingCnt = AtomicInteger(0)
    private val movingFrames = AtomicInteger(0)
    private val noFrame = AtomicInteger(0)
    private val noLens = AtomicInteger(0)
    private val failed = AtomicInteger(0)
    private val lockWhiteCnt = AtomicInteger(0)
    private val lockNoFrameCnt = AtomicInteger(0)
    private val lockAlphaCnt = AtomicInteger(0)

    @Volatile private var nbvCls: Class<*>? = null
    private val blurPatched = AtomicInteger(0)
    @Volatile private var blurTintUsed = 0
    @Volatile private var blurRadiusDpUsed = 0
    @Volatile private var lastBlurInfo = ""

    @Volatile private var lastErr = ""
    @Volatile private var lastMode = ""
    // dev-1112 §19.265：最近一张通知卡的实测尺寸/裁剪量/实际绘制方式（诊断用）
    @Volatile private var lastCardInfo = ""
    private var lastCardInfoAt = 0L

    /** §19.248：已观察目标非空才在 View 位移热路径里干活 */
    @Volatile private var hasTargets = false

    /** §19.249：系统媒体卡片（非 NBV）包装记录与诊断 */
    private val mediaWraps = WeakHashMap<View, MediaGlassDrawable>()
    /** dev-1088：媒体卡根容器里垫在内容下方的整面玻璃子 View（覆盖原生 onDraw/父层白底） */
    private val mediaLayers = WeakHashMap<View, View>()
    private val mediaPainted = AtomicInteger(0)
    private val mediaFallback = AtomicInteger(0)
    @Volatile private var mediaInfo = ""
    // dev-1101：媒体卡是否有可见内容（空态不包玻璃）与候选子树诊断
    @Volatile private var mediaContentOk = true
    @Volatile private var mediaKidsInfo = ""
    @Volatile private var mediaWrapInfo = ""
    @Volatile private var mediaCandInfo = ""
    /** dev-1093：QS/控制中心只读层级探针（不改背景、不挂钩） */
    @Volatile private var qsProbeInfo = ""
    @Volatile private var lastQsProbeAt = 0L
    // dev-1096 §19.252：QS 全展开时透明化（遮罩容器 alpha=0 + 磁贴/滑块卡片背景透明），收起即恢复
    @Volatile private var qsRootCached: View? = null
    @Volatile private var qsShadeRootCached: View? = null
    @Volatile private var qsBackdrop: View? = null
    @Volatile private var qsBackdropUsable = false
    private var qsBackdropOrigAlpha: Float? = null
    // dev-1098：NotificationPanelView 自身背景（外层灰底/遮罩色）；QS 全展开时一并透明
    @Volatile private var qsPanelView: View? = null
    private var qsPanelOrigBg: Drawable? = null
    private var qsPanelTouched = false
    @Volatile private var qsPanelBgDesc = ""
    // dev-1099：全展开判据（底部方块磁贴可见 = 控制中心全展开，不再只靠 QS 根高度）
    @Volatile private var qsGridAnchor: View? = null
    private var qsApplied = false
    @Volatile private var qsApplyCnt = 0
    private var qsExpandedCached = false
    private var qsRescanPosted = false
    private val qsTileTargets = CopyOnWriteArrayList<View>()
    private val qsTileSaved = LinkedHashMap<View, Drawable?>()
    // dev-1118 §19.271：长按蓝牙/无线磁贴后的详情面板与过渡形变卡片（独立于普通 QS 磁贴目标）
    private val qsDetailTargets = CopyOnWriteArrayList<View>()
    private val qsDetailSaved = LinkedHashMap<View, Drawable?>()
    // dev-1120 §19.273：详情卡在其顶层插一层玻璃子 View（index 0，位于文字/列表下方、原生 onDraw 白底上方），
    // 避免卡片自身 onDraw/内层白底盖住背景玻璃；同时记录 layer→host 供圆角/磨砂/计数识别
    private val qsDetailLayers = LinkedHashMap<View, MediaGlassLayerView>()
    private val detailLayerHost = WeakHashMap<View, View>()
    /** dev-1124：详情卡若被 Flyme 设成软件层（RuntimeShader 不支持），临时改回硬件渲染并在关闭时恢复 */
    private val detailSoftwareSaved = LinkedHashMap<View, Int>()
    @Volatile private var qsDetailDrawFailCnt = 0
    /** dev-1123：详情卡首个大子 View 画白底但没有背景 Drawable 时，玻璃层插到它之后的兄弟位置 */
    private val detailLayerAnchor = WeakHashMap<View, View>()
    private val qsDetailFgSaved = WeakHashMap<View, Drawable?>()
    /** dev-1128：详情卡片祖先 LaunchableFrameLayout 的白底/前景在弹出动画期间暂时撤掉，避免软件快照里白底盖住玻璃 */
    private val detailAncBgSaved = LinkedHashMap<View, Drawable?>()
    private val detailAncFgSaved = LinkedHashMap<View, Drawable?>()
    @Volatile private var detailLayerCnt = 0
    private val qsDetailKindOf = WeakHashMap<View, String>()
    @Volatile private var qsDetailProbeInfo = ""
    @Volatile private var lastDetailHitInfo = ""
    @Volatile private var lastDetailScanInfo = ""
    @Volatile private var lastDetailStructInfo = ""
    @Volatile private var qsDetailWrappedCnt = 0
    @Volatile private var qsDetailDrawnCnt = 0
    private val detailBurst = Runnable { probeQsNow() }
    // dev-1127 §19.280：详情大卡弹出/形变动画期间提前在独立详情窗「首帧 preDraw」套玻璃，
    // 抢在系统取动画快照/首帧绘制之前；窗口新增用 WindowManagerGlobal.addView 钩子，已存在窗口由 rootWatch 补挂
    private val earlyWatches = WeakHashMap<View, Pair<ViewTreeObserver, ViewTreeObserver.OnPreDrawListener>>()
    @Volatile private var earlyProbeCnt = 0
    @Volatile private var earlyHitCnt = 0
    @Volatile private var lastEarlyInfo = ""
    @Volatile private var lastEarlyHitInfo = ""
    @Volatile private var lastAncFallbackInfo = ""
    private var lastEarlyScanAt = 0L
    // dev-1130/1132/1133：详情动画诊断。关键环不随 DOWN 清空，避免触摸钩子漏 DOWN 时丢失开窗前事件；
    // 普通过程/周期采样仍按最近手势清空，避免无关 QS 扫描长期堆积。
    private val traceKeyEvents = ArrayDeque<String>()
    private val traceProcEvents = ArrayDeque<String>()
    private val traceSamples = ArrayDeque<String>()
    private val traceTimeFmt = ThreadLocal<java.text.SimpleDateFormat>()
    @Volatile private var gestureDownAt = 0L
    private var lastTraceDownAt = 0L
    private var traceGestureSeq = 0
    private var traceScanInGesture = 0
    private val traceHosts = HashSet<Int>()
    private var lastQsTraceSig = ""
    private var lastDetailTraceSig = ""
    private var lastBgTraceKey = ""
    private var lastBgTraceAt = 0L
    private var lastStateTraceKey = ""
    private var lastStateTraceAt = 0L
    private var lastDrawableTraceKey = ""
    private var lastDrawableTraceAt = 0L
    private var lastHotspotTraceKey = ""
    private var lastHotspotTraceAt = 0L
    private var lastFgTraceKey = ""
    private var lastFgTraceAt = 0L
    private var lastOverlayTraceKey = ""
    private var lastOverlayTraceAt = 0L
    private var lastBgStackAt = 0L
    private val lastDscPressAct = WeakHashMap<View, String>()
    private val overlayHosts = WeakHashMap<Any, View>()
    private val touchTargetCnt = AtomicInteger(0)
    private val stateGateCnt = AtomicInteger(0)
    private val stateHitCnt = AtomicInteger(0)
    private val drawGateCnt = AtomicInteger(0)
    private val drawHitCnt = AtomicInteger(0)
    private val hotGateCnt = AtomicInteger(0)
    private val hotHitCnt = AtomicInteger(0)
    private val dscGateCnt = AtomicInteger(0)
    private val dscHitCnt = AtomicInteger(0)
    private val fgCnt = AtomicInteger(0)
    private val overlayCnt = AtomicInteger(0)
    // dev-1136：高频状态事件按手势限条，避免布局期 dsc 把 touch/addView 等关键环挤出。
    private val stateLoggedCnt = AtomicInteger(0)
    private val drawableLoggedCnt = AtomicInteger(0)
    private val hotspotLoggedCnt = AtomicInteger(0)
    private val dscLoggedCnt = AtomicInteger(0)
    @Volatile private var traceGestureHolding = false
    @Volatile private var lastTouchTraceInfo = ""
    // dev-1137：UP/CANCEL 去重、背景重建分级与“最近一次成功详情长按”独立留存。
    private val bgSkippedCnt = AtomicInteger(0)
    private var lastTraceEndAt = 0L
    private val currentGestureEvents = ArrayList<String>()
    @Volatile private var currentGestureHadDetail = false
    @Volatile private var lastGoodDetailTrace = ""
    // dev-1138：真实触摸消费、属性/揭示动画、浅色 Canvas 聚合与窗口首帧探针。
    private val realHitCnt = AtomicInteger(0)
    private val animHitCnt = AtomicInteger(0)
    private val paintHitCnt = AtomicInteger(0)
    private val frameHitCnt = AtomicInteger(0)
    private val animLoggedCnt = AtomicInteger(0)
    private val paintWindowCnt = AtomicInteger(0)
    @Volatile private var lastRealTouchInfo = ""
    @Volatile private var lastRealTouchEventTime = -1L
    private val paintAgg = LinkedHashMap<String, Int>()
    private var lastRelayoutKey = ""
    private var lastRelayoutAt = 0L
    // dev-1139 §19.292：A 只读补盲 + B1 Window/DecorView 透明试验 + B2 不透明兜底（恢复统一走 restoreWindowBgSaved）。
    private val xfLoggedCnt = AtomicInteger(0)
    private val surfColorCnt = AtomicInteger(0)
    private val surfColorLoggedCnt = AtomicInteger(0)
    private val winBgClearCnt = AtomicInteger(0)
    private val winBgViewSaved = java.util.IdentityHashMap<View, android.graphics.drawable.Drawable?>()
    private val windowBgWinSaved = java.util.IdentityHashMap<android.view.Window, android.graphics.drawable.Drawable?>()
    private val windowBgFallbackSaved = java.util.IdentityHashMap<android.view.Window, android.graphics.drawable.Drawable?>()
    private val windowBgFallbackFields = java.util.IdentityHashMap<android.view.Window, java.lang.reflect.Field>()
    @Volatile private var inWinBgClear = false
    // dev-1140：首个详情事件出现前的 DOWN/real/pressed 独立首段，避免被探针日志挤出主时间线。
    // dev-1141 §19.294：不再随 DOWN 清空，改为独立成功首段缓存。
    @Volatile private var firstSegmentAtDetail = ""
    // dev-1141 §19.294：DecorView/Window 白色字段枚举、B4 换色（#FF6E6B）、B3 延迟恢复、形变采样圈。
    private val decorfLoggedCnt = AtomicInteger(0)
    private val decorfAllLoggedCnt = AtomicInteger(0)
    private val whiteSwapLoggedCnt = AtomicInteger(0)
    private val whiteDrawLoggedCnt = AtomicInteger(0)
    private val animStkLoggedCnt = AtomicInteger(0)
    private val addwLoggedCnt = AtomicInteger(0)
    private val remwLoggedCnt = AtomicInteger(0)
    private val closeSnapLoggedCnt = AtomicInteger(0)
    private val uwlLoggedCnt = AtomicInteger(0)
    private val decorWhiteSwaps = ArrayList<Triple<Any, Field, Drawable?>>()
    private val decorWhiteSwapKeys = HashSet<String>()
    private val closeSampleTasks = ArrayList<Runnable>()
    private val closeSampleToken = AtomicInteger(0)
    private var lastCloseSnapAt = 0L
    private var lastUwlKey = ""
    private var lastUwlAt = 0L
    private var lastDecorSig = ""
    private var lastDecorAt = 0L
    private var lastDecorAllSig = ""
    private var lastDecorAllAt = 0L
    @Volatile private var closeRestorePending = false
    // dev-1150 §19.303：换色目标改为通知玻璃同源紫粉 #AAD9A9E3（用户口径「玻璃色」），不再用珊瑚 #FF6E6B。
    private val whiteSwapColor: Int = 0xAAD9A9E3.toInt()
    // dev-1150：关闭恢复后本轮交互内禁止 B4/B4′ 再换色（旧版恢复后 0.25s 又被染回）。
    @Volatile private var whiteSwapSuppressed = false
    // dev-1142 §19.295：子树白底换色（B4′）、白树采样、bgsrc、animdump、sct、降噪。
    private val bgSrcLoggedCnt = AtomicInteger(0)
    private val viewWhiteSwapLoggedCnt = AtomicInteger(0)
    private val whiteTreeLoggedCnt = AtomicInteger(0)
    private val animDumpLoggedCnt = AtomicInteger(0)
    private val sctLoggedCnt = AtomicInteger(0)
    private val viewWhiteBgSwaps = java.util.IdentityHashMap<View, Drawable?>()
    private val viewWhiteFgSwaps = java.util.IdentityHashMap<View, Drawable?>()
    private val gestureScanRoots = CopyOnWriteArrayList<View>()
    @Volatile private var inViewWhiteSwap = false
    private var lastWhiteTreeSig = ""
    private var lastBgSrcKey = ""
    private var lastBgSrcAt = 0L
    // dev-1143 §19.296：修探测缺陷 + 形变预览定位（wtree 统计/形变控/大视/View setter/Paint.setColor/早期珊瑚）。
    @Volatile private var lastDetailDecor: View? = null
    @Volatile private var lastDetailDecorAt = 0L
    private val wTreeScanCnt = AtomicInteger(0)
    private val wTreeNodeCnt = AtomicInteger(0)
    private val wTreeHitCnt = AtomicInteger(0)
    @Volatile private var wTreeErrText = ""
    private val vsetLoggedCnt = AtomicInteger(0)
    private val pcolorLoggedCnt = AtomicInteger(0)
    private val pcolorSeenKeys = HashSet<String>()
    private val vsetSeenKeys = HashSet<String>()
    @Volatile private var morphDumpText = ""
    @Volatile private var morphDumpAt = 0L
    private val bigViewLoggedCnt = AtomicInteger(0)
    private var lastBigViewSig = ""
    private val earlyCoralDecor = java.util.IdentityHashMap<View, Drawable?>()
    private val earlyCoralLogged = AtomicInteger(0)
    // dev-1144 §19.297：形变动画颜色统一通知玻璃 tint、详情玻璃主显、QS 误换修复、通知背景丢失恢复。
    private val morphTintOrig = java.util.IdentityHashMap<Drawable, Int>()
    private val morphTintLogged = AtomicInteger(0)
    @Volatile private var morphTintSwapCnt = 0
    private val lowAlphaSince = java.util.WeakHashMap<View, Long>()
    private val notifCheckTasks = ArrayList<Runnable>()
    private var notifCheckToken = 0
    @Volatile private var notifRepairInfo = ""
    @Volatile private var earlyTintInfo = ""
    @Volatile private var lastUiCtx: android.content.Context? = null
    // dev-1146 §19.299：止血开关——Drawable 形变直接写入暂停，仅保留只读候选日志。
    private val morphWriteEnabled = false
    @Volatile private var lastDetailCloseAt = 0L
    private val closeLowAlphaSince = java.util.WeakHashMap<View, Long>()
    // dev-1149：关闭后低 alpha 通知在绘制路径命中时，若尚未满 500ms 持续门槛，延后一拍复核触发恢复。
    private val stuckNotifRecheck = java.util.WeakHashMap<View, Boolean>()
    // dev-1147：NBV onDraw 是最可靠的通知背景实例来源；关闭后窗口根可能已切换，窗口树扫描会 rows=0。
    private val observedNotifBackgrounds =
        java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>()))
    // dev-1151 §19.304：通知卡玻璃色兜底（AGSL 画不了时 NBV.mBackground 用 #AAD9A9E3 同圆角底，避免回收后卡片发透）。
    private val notifFallbackSaved = java.util.WeakHashMap<View, Drawable?>()
    private val notifFallbackActive =
        java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>()))
    private val notifFallbackCnt = AtomicInteger(0)
    private val notifFallbackLoggedCnt = AtomicInteger(0)
    @Volatile private var notifFallbackInfo = ""
    // dev-1151：玻璃卡上的通知标题/正文统一浅色字（原文颜色可恢复）。
    private val notifTextOrig = java.util.WeakHashMap<android.widget.TextView, android.content.res.ColorStateList?>()
    private val notifRowTextDone = java.util.WeakHashMap<View, Boolean>()
    private val notifTextCnt = AtomicInteger(0)
    // dev-1152 §19.305：通知卡直接自绘紫粉玻璃色底（不依赖 AGSL 是否“假成功”/mDrawableAlpha 是否卡 0），再叠 AGSL 折射。
    private val notifCardCnt = AtomicInteger(0)
    private val notifCardLogged = AtomicInteger(0)
    private val notifRowFoundCnt = AtomicInteger(0)
    private val notifCardLowAlphaCnt = AtomicInteger(0)
    @Volatile private var notifCardInfo = ""
    private val notifCardPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    // dev-1145 §19.298：Inset/Layer 内层形变色、早期遍历调度、详情 AGSL 玻璃可用性统计。
    @Volatile private var inMorphDirectApply = false
    private val substrateTasks = ArrayList<Runnable>()
    private var substrateToken = 0
    // dev-1154 §19.307：只对详情 Launchable/Inset/Gradient 底层做精确玻璃色写入（用户选定 B=#74D9A9E3）。
    // 不再启用 dev-1142 B4′ 的整棵白树换色，避免晚采样误染 QS 磁贴。
    private val detailMorphColor: Int = 0x74D9A9E3.toInt()
    private val broadWhiteTreeSwapEnabled = false
    private val detailMorphSwapCnt = AtomicInteger(0)
    private val detailMorphAnimCnt = AtomicInteger(0)
    private val detailMorphLateCnt = AtomicInteger(0)
    private val detailMorphLoggedCnt = AtomicInteger(0)
    private val detailMorphTasks = ArrayList<Runnable>()
    private var detailMorphToken = 0
    // dev-1155 §19.308：只替换两段间隙白卡（展开前 DOWN→addView、回收 removeView→closeRestore）为详情玻璃色 #74D9A9E3。
    private val gapWhiteSwapCnt = AtomicInteger(0)
    private val gapWhiteScanCnt = AtomicInteger(0)
    private val gapWhiteHitScanCnt = AtomicInteger(0)
    private val gapWhiteLoggedCnt = AtomicInteger(0)
    private val gapWhiteMissLogged = AtomicInteger(0)
    @Volatile private var gapWhiteInfo = ""
    private val gapWhiteTasks = ArrayList<Runnable>()
    private var gapWhiteToken = 0
    // dev-1156 §19.309：间隙白卡系统侧只读探针（窗口表含背景/兜底描述、转场图层创建栈与位移缩放轨迹）。
    private val gapProbeLoggedCnt = AtomicInteger(0)
    private val gapLyrLoggedCnt = AtomicInteger(0)
    private val gapPosLoggedCnt = AtomicInteger(0)
    @Volatile private var lastGapWinSig = ""
    // dev-1157 §19.310：间隙白卡载体只读追查——排除子树只读白树 / Connectivity 磁贴子树结构 / 屏幕像素采样。
    private val gapExTreeLoggedCnt = AtomicInteger(0)
    private val gapTileDumpLoggedCnt = AtomicInteger(0)
    private val gapPxLoggedCnt = AtomicInteger(0)
    @Volatile private var lastGapExTreeSig = ""
    @Volatile private var lastGapTileSig = ""
    @Volatile private var lastGapPxTxt = ""
    // dev-1158 §19.311：gaptree 计数（进 summary）、大视签名、gappx api 描述、Shell 转场只读 dump。
    private val gapExScanCnt = AtomicInteger(0)
    private val gapExCloseCnt = AtomicInteger(0)
    private val gapExHitCnt = AtomicInteger(0)
    private val gapExFullCnt = AtomicInteger(0)
    private val gapBigLoggedCnt = AtomicInteger(0)
    @Volatile private var lastGapBigSig = ""
    @Volatile private var gapPxApiTxt = ""
    private val shellTransitLoggedCnt = AtomicInteger(0)
    private val shellTransitHookedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
    // dev-1159 §19.312：间隙白卡只读追查三——可用像素采样（screencap raw）、白树预算/摘要、形变层与磁贴逐拍探针。
    @Volatile private var gapTreeSummary = ""
    @Volatile private var gapTreeErr = ""
    @Volatile private var gapMorphLayerInfo = ""
    @Volatile private var gapTileProbeInfo = ""
    private val gapPxExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "bc-gappx").apply { isDaemon = true }
    }
    private val gapPxBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val gapMorphLayerLoggedCnt = AtomicInteger(0)
    private val gapTileProbeLoggedCnt = AtomicInteger(0)
    @Volatile private var lastGapMorphLayerSig = ""
    @Volatile private var lastGapTileProbeSig = ""
    // dev-1160 §19.313：addView 后 350ms 形变窗补拍、PixelCopy 进程内像素采样、白树命中共存。
    @Volatile private var gapTreeLastHit = ""
    @Volatile private var gapPx2Summary = ""
    @Volatile private var lastGapPx2Txt = ""
    private val gapPx2LoggedCnt = AtomicInteger(0)
    // dev-1161 §19.314：关键段白树命中留 3 条、专用选窗日志、每手势只探一次 direct screencap、回收时序。
    private val gapTreeHitList = java.util.ArrayDeque<String>()
    private val gapPx2WinLogged = AtomicInteger(0)
    @Volatile private var lastGapPx2Win = ""
    @Volatile private var gapPxDirectTriedSeq = -1
    @Volatile private var gapCloseTimelineTxt = ""
    @Volatile private var gapCloseUpAt = 0L
    // dev-1163 §19.316：后台单发 PixelCopy（全局互斥/每手势一次/回调线程） + 回收时序按手势序号对齐 + ccr 打点。
    private val gapPx2Busy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var gapPx2ShotSeq = -1
    @Volatile private var gapCloseUpSeq = -1
    private val gapPx2Thread: android.os.HandlerThread by lazy {
        android.os.HandlerThread("bc-gappx2").apply { isDaemon = true; start() }
    }
    private val gapPx2CbHandler: android.os.Handler by lazy { android.os.Handler(gapPx2Thread.looper) }
    // dev-1165 §19.318：每手势最多 3 拍（展后 +60/+150/+260）、像素窗串/白块找源/配色 同步进 summary。
    private val gapPx2ShotCnt = AtomicInteger(0)
    private val gapPx2Entries = java.util.ArrayDeque<String>()
    private var gapPx2EntriesSeq = -1
    @Volatile private var gapPx2WinTxt = ""
    @Volatile private var gapPx2WhiteTxt = ""
    private val gapPx2WhiteEntries = java.util.ArrayDeque<String>()
    private var gapPx2WhiteSeq = -1
    // dev-1168 §19.321：ViewOverlay（GhostView/共享元素快照）探针——白块不在 View 树，查 DecorView 的 overlay 里画了什么。
    @Volatile private var gapOverlayTxt = ""
    private val gapOverlayEntries = java.util.ArrayDeque<String>()
    private var gapOverlaySeq = -1
    // dev-1169 §19.322：ghost 快照改色——Flyme GhostedViewTransitionAnimator 把 QS 磁贴白快照 ghost（FrameLayout，bg=GhostedViewTransition*）
    // add 进详情 DecorView 的 ViewOverlay；给该 bg 设 PorterDuffColorFilter(#74D9A9E3, SRC_IN)，白卡换玻璃紫。
    private val ghostSeenCnt = AtomicInteger(0)
    private val ghostTintCnt = AtomicInteger(0)
    @Volatile private var ghostTintTxt = ""
    private val ghostSeenViews =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    private val ghostTintedDrawables =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Drawable, Boolean>())
    private val ghostTintFilter = android.graphics.PorterDuffColorFilter(
        0x74D9A9E3.toInt(), android.graphics.PorterDuff.Mode.SRC_IN
    )
    @Volatile private var gapDmorphTxt = ""
    private val detailAncGlassCleared = java.util.IdentityHashMap<View, Boolean>()
    private val dgOkCnt = AtomicInteger(0)
    private val dgGateCnt = AtomicInteger(0)
    private val dgGpuCnt = AtomicInteger(0)
    private val dgFrameCnt = AtomicInteger(0)
    private val dgPlanCnt = AtomicInteger(0)
    private val dgDrawFailCnt = AtomicInteger(0)
    private val dgLogCnt = AtomicInteger(0)
    // dev-1151：详情玻璃未画出时用同色玻璃底兜底（不再露白色替底）。
    private val dgFallbackCnt = AtomicInteger(0)
    private val dgFallbackLogged = AtomicInteger(0)
    private val detailFallbackPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    // dev-1150：详情玻璃层创建后到移除前从未走 onDraw（诊断“详情玻璃=ok0/gate0”到底卡在哪）。
    private val dgNoDrawCnt = AtomicInteger(0)
    @Volatile private var dgNoDrawInfo = ""
    @Volatile private var dgLastReason = ""
    @Volatile private var detailGlassInfo = ""
    // dev-1119 §19.272：详情面板可能是 SystemUI 独立窗口（非 NotificationShade 子节点），需跨窗扫描并巡检
    private var detailWatchPosted = false
    private var detailWatchTick = 0
    private val detailWatch = object : Runnable {
        override fun run() {
            detailWatchPosted = false
            detailWatchTick++
            val alive = qsDetailTargets.any { it.isAttachedToWindow && it.isShown && it.alpha > 0.01f }
            val extra = hasExtraDetailWindow()
            if (alive && detailWatchTick % 4 != 0) {
                runCatching { enforceQsState(forceRescan = true) }
            } else {
                probeQsNow()
            }
            val aliveAfter = qsDetailTargets.any { it.isAttachedToWindow && it.isShown && it.alpha > 0.01f }
            val extraAfter = hasExtraDetailWindow()
            // 只要详情窗口还在（ty2017 DecorView / 其它全屏 DecorView）或已有目标，就持续巡检；
            // 首次触屏后前 4 拍即使暂时没扫到也继续等一拍，接住「形变层刚拆、最终详情层还没挂好」的空档
            // dev-1122：ty2017 可能长期常驻；无详情目标时最多靠 extra 窗口等 24 拍（约 7s），
            // 防止巡检无限空转反复全树扫窗
            if (aliveAfter || (extraAfter && detailWatchTick < 24)) {
                ensureDetailWatch()
            } else if (detailWatchTick < 4 && SystemClock.uptimeMillis() - lastShadeTouchAt < 3200L) {
                ensureDetailWatch()
            }
        }
    }
    // dev-1121 §19.274：常驻根看护——系统界面重建通知栏根或详情返回后，确保 QS 预绘制回调始终绑在
    // 当前在屏的 NotificationShadeWindowView 上；根变化/详情关闭/重新展开时立即补扫并套玻璃，
    // 避免连接组磁贴/媒体卡停在原生白底（仅触摸时才能恢复的老问题）
    private var rootWatchPosted = false
    private var lastRootWatchShown = false
    @Volatile private var rootRebindCnt = 0
    @Volatile private var qsNeedProbe = false
    private var detailWasActive = false
    private var lastImmediateProbeAt = 0L
    private val rootWatch = object : Runnable {
        override fun run() {
            rootWatchPosted = false
            if (!installed) return
            val roots = systemUiWindowRoots()
            attachEarlyWatches()
            val nbv = roots.firstOrNull {
                it.javaClass.name.contains("NotificationShadeWindowView") && it.isAttachedToWindow && it.isShown
            } ?: roots.firstOrNull {
                it.javaClass.name.contains("NotificationShadeWindowView") && it.isAttachedToWindow
            }
            var shown = false
            if (nbv != null) {
                val ctx = nbv.context
                if (ctx != null && enabled(ctx)) {
                    var rebound = false
                    if (shadeRoot !== nbv) { shadeRoot = nbv; rebound = true }
                    if (qsShadeRootCached !== nbv) { qsShadeRootCached = nbv; rebound = true }
                    if (qsPreDrawView !== nbv) { attachQsPreDraw(nbv); rebound = true }
                    if (rebound) {
                        rootRebindCnt++
                        qsNeedProbe = true
                    }
                    shown = nbv.isShown && nbv.visibility == View.VISIBLE
                    if (shown && !lastRootWatchShown) {
                        qsNeedProbe = true
                        mainHandler.removeCallbacks(mediaScan)
                        mainHandler.postDelayed(mediaScan, 60L)
                        // dev-1150：通知面板从不可见→可见时，立刻做一轮 nopen 采样（旧版只在关闭后 0~1800ms 采样，面板已收起）。
                        runCatching { onShadeReopened() }
                    }
                    if (shown && (qsNeedProbe || qsRootCached?.isAttachedToWindow != true)) {
                        qsNeedProbe = false
                        runCatching { probeQsNow() }
                        runCatching { enforceQsState(forceRescan = true) }
                        runCatching { nbv.invalidate() }
                    }
                }
            }
            lastRootWatchShown = shown
            mainHandler.removeCallbacks(this)
            mainHandler.postDelayed(this, if (shown) 300L else 800L)
            rootWatchPosted = true
        }
    }
    private fun startRootWatch(delayMs: Long = 200L) {
        if (rootWatchPosted) return
        mainHandler.removeCallbacks(rootWatch)
        mainHandler.postDelayed(rootWatch, delayMs)
        rootWatchPosted = true
    }
    private fun stopRootWatch() {
        mainHandler.removeCallbacks(rootWatch)
        rootWatchPosted = false
        lastRootWatchShown = false
        detailWasActive = false
    }
    // 点亮/切锁屏首帧还没有可用壁纸帧时，暂不画原生白底，最多等 2.5s 让帧到达后自动重画
    private val noFrameWait = WeakHashMap<View, Long>()
    // dev-1104：QS 亮度/音量 ToggleSeekBar 整条玻璃化（白轨层压制，蓝色进度层保留不透明）
    private val qsSliderTargets = CopyOnWriteArrayList<View>()
    private val sliderSaved = WeakHashMap<View, MutableList<Triple<android.graphics.drawable.LayerDrawable, Int, Drawable>>>()
    private val sliderDrawHooked = HashSet<String>()
    @Volatile private var sliderDrawHookWhat = ""
    private val sliderActiveDraw = WeakHashMap<View, Boolean>()
    @Volatile private var qsVisibleCached = false
    private var sliderCurrentField: java.lang.reflect.Field? = null
    private var sliderCurrentFieldTried = false
    private var qsPreDrawView: View? = null
    private val qsPreDraw = ViewTreeObserver.OnPreDrawListener {
        runCatching { enforceQsState() }
        true
    }
    private val qsRescanRunnable = Runnable {
        qsRescanPosted = false
        val r = qsShadeRootCached ?: return@Runnable
        val sw = r.width.takeIf { it > 0 } ?: r.resources.displayMetrics.widthPixels
        val sh = r.height.takeIf { it > 0 } ?: r.resources.displayMetrics.heightPixels
        runCatching { scanMedia(r, force = true) }
    }
    @Volatile private var shadeRoot: View? = null
    @Volatile private var lastMediaScanAt = 0L
    @Volatile private var lastMediaScanQueuedAt = 0L
    private val scanCnt = AtomicInteger(0)
    private val touchCnt = AtomicInteger(0)
    @Volatile private var touchHook = "无"
    @Volatile private var mediaDrawHookWhat = ""
    @Volatile private var lastShadeTouchAt = 0L
    private val mediaDrawHooked = HashSet<String>()
    // dev-1091：当前正在保护的媒体卡（候选根 + 被包装背景），用于常驻看护与逐帧重包
    private class MediaTarget(val candidate: View, val bg: View)
    /** dev-1118 §19.271：识别到的详情/过渡卡片（背景 View + 面板类型 + 文本摘要，诊断用） */
    private class DetailPick(val bg: View, val kind: String, val label: String)
    /** dev-1092：整卡内所有被包的目标（主背景 + 内层白盒/模糊盒），全部持续看护 */
    private val mediaTargets = CopyOnWriteArrayList<MediaTarget>()
    @Volatile private var mediaTargetBg: View? = null
    @Volatile private var mediaTargetCand: View? = null
    @Volatile private var lastHookPainted: View? = null
    @Volatile private var mediaRewrapCnt = 0
    @Volatile private var mediaLastScanAt = 0L
    @Volatile private var rewrapPosted = false
    private var preDrawView: View? = null
    private val mediaRewrapPost = Runnable {
        rewrapPosted = false
        ensureMediaTarget()
    }
    private val mediaPreDraw = ViewTreeObserver.OnPreDrawListener {
        // 系统每帧/每次状态变化可能把背景改回原生白底；在绘制前同步换回我们的玻璃包装，
        // 这样不会出现“白一帧再变玻璃”的闪动，也避免背景被改回后长期退回白卡。
        ensureMediaTarget()
        true
    }
    private val mediaWatch: Runnable = object : Runnable {
        override fun run() {
            val r = shadeRoot ?: return
            if (!r.isShown) return
            val ctx = r.context ?: return
            if (!enabled(ctx)) return
            // dev-1091：看护不再只持续抬手后 15 秒——通知面板在屏期间常驻。
            // 每拍先做极轻量的「背景是否被改回」检查；目标失效时低频全树重扫重新定位。
            mediaTargetCand?.let { c -> if (c.isAttachedToWindow) mediaContentOk = mediaHasContent(c) }
            ensureMediaTarget()
            val now = SystemClock.uptimeMillis()
            val cand = mediaTargetCand
            val bg = mediaTargetBg
            val targetAlive = cand != null && bg != null &&
                cand.isAttachedToWindow && bg.isAttachedToWindow && cand.isShown && bg.isShown
            if (!targetAlive && now - mediaLastScanAt >= 1200L) {
                scanMedia(r, force = true)
            }
            mainHandler.removeCallbacks(this)
            mainHandler.postDelayed(this, 320L)
        }
    }
    private val mediaScan = Runnable { shadeRoot?.let { scanMedia(it) } }
    private val mediaScanLater = Runnable { shadeRoot?.let { scanMedia(it) } }

    private class Plan(
        val bmp: Bitmap,
        val texScale: Float,
        val offsetX: Float,
        val offsetY: Float,
        val radius: Float,
        val tint: Int,
        val fullBand: Boolean,
        val clarity: Float,
        val gp: GlassStyle.GpuParams,
        val density: Float,
        val w: Int,
        val h: Int,
        val clipTop: Int,
        val clipBottom: Int,
        val moved: Boolean,
        val alpha: Float,
        val ripple: Float
    )

    /** hookSystemUi 里调用：只记 ClassLoader，不装 hook（开关默认关，关闭时零安装） */
    fun prepare(cl: ClassLoader) {
        classLoader = cl
    }

    /** CONFIG 下发时调用：开关打开才真正挂 hook */
    fun onHostConfig(enabled: Boolean) {
        if (!enabled) {
            restoreMediaWraps()
            return
        }
        installIfNeeded()
        startRootWatch(150L)
        mainHandler.removeCallbacks(mediaScan)
        mainHandler.postDelayed(mediaScan, 500L)
    }

    /** 开关切换后立即重画在屏的通知卡片（让玻璃即时出现/消失） */
    fun invalidateObserved() {
        val list = synchronized(observed) { observed.keys.toList() }
        for (v in list) runCatching { v.invalidate() }
        val media = synchronized(mediaWraps) { mediaWraps.keys.toList() }
        for (v in media) runCatching { v.invalidate() }
        for (v in qsTileTargets) runCatching { v.invalidate() }
        for (v in qsDetailTargets) runCatching { v.invalidate() }
        for (v in qsSliderTargets) runCatching { v.invalidate() }
    }

    private fun updateHasTargets() {
        val obs = synchronized(observed) { observed.isNotEmpty() }
        val med = synchronized(mediaWraps) { mediaWraps.isNotEmpty() }
        hasTargets = obs || med
    }

    private fun restoreMediaWraps() {
        restoreQsTrans()
        qsTileTargets.clear()
        qsDetailTargets.clear()
        qsDetailKindOf.clear()
        qsDetailProbeInfo = ""
        qsSliderTargets.clear()
        qsVisibleCached = false
        sliderActiveDraw.clear()
        stopRootWatch()
        qsNeedProbe = false
        detachQsPreDraw()
        mainHandler.removeCallbacks(mediaScan)
        mainHandler.removeCallbacks(mediaScanLater)
        mainHandler.removeCallbacks(detailBurst)
        mainHandler.removeCallbacks(detailWatch)
        detailWatchPosted = false
        mainHandler.removeCallbacks(qsRescanRunnable)
        qsRescanPosted = false
        qsExpandedCached = false
        qsRootCached = null
        qsShadeRootCached = null
        qsBackdrop = null
        qsBackdropUsable = false
        qsPanelView = null
        qsPanelOrigBg = null
        qsPanelTouched = false
        qsPanelBgDesc = ""
        qsGridAnchor = null
        detachMediaPreDraw()
        mediaTargetBg = null
        mediaTargetCand = null
        mediaTargets.clear()
        lastHookPainted = null
        mainHandler.removeCallbacks(mediaWatch)
        mainHandler.removeCallbacks(mediaRewrapPost)
        rewrapPosted = false
        val entries = synchronized(mediaWraps) { mediaWraps.entries.map { it.key to it.value } }
        for ((v, d) in entries) runCatching { if (v.background === d) v.background = d.orig }
        synchronized(mediaWraps) { mediaWraps.clear() }
        val layers = synchronized(mediaLayers) { mediaLayers.entries.map { it.key to it.value } }
        for ((parent, layer) in layers) runCatching { (parent as? ViewGroup)?.removeView(layer) }
        synchronized(mediaLayers) { mediaLayers.clear() }
        mediaInfo = ""
        mediaKidsInfo = ""
        mediaContentOk = true
        updateHasTargets()
    }

    fun summary(): String {
        val on = runCatching { GlassStyle.hostShadeGlassOn() }.getOrDefault(false)
        val ctx = Hooks.currentApplication()
        val frosted = ctx != null && runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val fallback = invisCnt.get() + translucentCnt.get() + expandingCnt.get() +
            noFrame.get() + noLens.get() + failed.get()
        val err = lastErr.takeIf { it.isNotBlank() }?.let { " err=${it.take(40)}" } ?: ""
        val mode = if (lastMode.isBlank()) "" else "($lastMode)"
        val binfo = if (blurPatched.get() <= 0) " 磨砂改=0"
        else " 磨砂改=${blurPatched.get()} ${lastBlurInfo.takeIf { it.isNotBlank() } ?: ""}".trimEnd()
        val mCnt = synchronized(mediaWraps) { mediaWraps.size }
        val lCnt = synchronized(mediaLayers) { mediaLayers.size }
        val mTxt = " 媒体卡=${if (mCnt > 0) "裹$mCnt 层$lCnt 画${mediaPainted.get()} 退${mediaFallback.get()}" else "0"}" +
            (if (mediaInfo.isNotBlank()) "(${mediaInfo.take(110)})" else "") +
            " 扫=${scanCnt.get()} 触=${touchCnt.get()} 触钩=${touchHook} 根换=${rootRebindCnt}" +
            " 探针计=触${touchTargetCnt.get()} " +
            "态${stateHitCnt.get()}/${stateGateCnt.get()} " +
            "绘${drawHitCnt.get()}/${drawGateCnt.get()} " +
            "热${hotHitCnt.get()}/${hotGateCnt.get()} " +
            "变${dscHitCnt.get()}/${dscGateCnt.get()} " +
            "前${fgCnt.get()} 覆${overlayCnt.get()} 换底略${bgSkippedCnt.get()} " +
            "达${realHitCnt.get()} 动${animHitCnt.get()} 白绘${paintHitCnt.get()} 帧${frameHitCnt.get()} 窗背${winBgClearCnt.get()} 色${surfColorCnt.get()}" +
            (if (lastTouchTraceInfo.isNotBlank()) " 最近触=${lastTouchTraceInfo.take(420)}" else "") +
            (if (lastRealTouchInfo.isNotBlank()) " 最近达=${lastRealTouchInfo.take(300)}" else "") +
            (if (mediaWrapInfo.isNotBlank()) " 裹详=${mediaWrapInfo.take(420)}" else "") +
            (if (mediaKidsInfo.isNotBlank()) " 孩[${mediaKidsInfo.take(360)}]" else "") +
            (if (mediaDrawHookWhat.isNotBlank()) " 绘钩=$mediaDrawHookWhat" else "") +
            (if (mediaRewrapCnt > 0) " 重裹=${mediaRewrapCnt}" else "") +
            (if (mediaTargets.size > 1) " 盯${mediaTargets.size}" else "") +
            (if (qsProbeInfo.isNotBlank()) " QS探=${qsProbeInfo.take(620)}" else "") +
            " 透=${if (qsApplied) "开" else "关"} 透过=$qsApplyCnt 块=${qsTileTargets.size} 滑=${qsSliderTargets.size}" +
            " 磨砂QS=${qsFrostedCnt.get()}退${qsFrostedFallbackCnt.get()}" +
            " 详情=${qsDetailTargets.size}包${qsDetailSaved.size}裹${qsDetailWrappedCnt}画${qsDetailDrawnCnt}败D${qsDetailDrawFailCnt}层${qsDetailLayers.size}加${detailLayerCnt}" +
            " 详情玻璃=ok${dgOkCnt.get()}/gate${dgGateCnt.get()}/gpu${dgGpuCnt.get()}/帧${dgFrameCnt.get()}/plan${dgPlanCnt.get()}/绘败${dgDrawFailCnt.get()}/兜底${dgFallbackCnt.get()}" +
            " 染底=${detailMorphSwapCnt.get()}(动${detailMorphAnimCnt.get()}/晚${detailMorphLateCnt.get()})" +
            " 隙白=${gapWhiteSwapCnt.get()}(扫${gapWhiteScanCnt.get()}/中${gapWhiteHitScanCnt.get()})" +
            " 隙探=展${gapExScanCnt.get()}/回${gapExCloseCnt.get()}/中${gapExHitCnt.get()}/满${gapExFullCnt.get()}" +
            (if (gapTreeSummary.isNotBlank()) " 白树探=${gapTreeSummary.take(520)}" else "") +
            (gapTreeHitSummary().let { if (it.isNotBlank()) " 白树中=$it" else "" }) +
            (if (gapTreeErr.isNotBlank()) " 树异=${gapTreeErr.take(80)}" else "") +
            (if (gapMorphLayerInfo.isNotBlank()) " 形变层=${gapMorphLayerInfo.take(420)}" else "") +
            (if (gapTileProbeInfo.isNotBlank()) " 磁贴探=${gapTileProbeInfo.take(280)}" else "") +
            (if (gapPxApiTxt.isNotBlank()) " 像素探=${gapPxApiTxt.take(200)}" else "") +
            (if (gapPx2Summary.isNotBlank()) " 像素2=${gapPx2Summary.take(320)}" else "") +
            (if (gapPx2WinTxt.isNotBlank()) " 像素窗=${gapPx2WinTxt.take(140)}" else "") +
            (if (gapPx2WhiteTxt.isNotBlank()) " 白源=${gapPx2WhiteTxt.take(420)}" else "") +
            (if (gapOverlayTxt.isNotBlank()) " 白层=${gapOverlayTxt.take(420)}" else "") +
            (if (ghostTintTxt.isNotBlank()) " ghost=${ghostTintTxt.take(200)}" else "") +
            (if (gapDmorphTxt.isNotBlank()) " 配色=${gapDmorphTxt.take(160)}" else "") +
            (if (gapCloseTimelineTxt.isNotBlank()) " 回收时序=${gapCloseTimelineTxt.take(220)}" else "") +
            (if (gapWhiteInfo.isNotBlank()) "($gapWhiteInfo)" else "") +
            (if (dgNoDrawInfo.isNotBlank()) "(${dgNoDrawInfo.take(80)})" else "") +
            (if (detailGlassInfo.isNotBlank()) "($detailGlassInfo)" else "") +
            (if (lastEarlyInfo.isNotBlank()) " 早=" + earlyProbeCnt + "中" + earlyHitCnt + " " +
                (lastEarlyHitInfo.ifBlank { lastEarlyInfo }).take(210) else "") +
            " 锁白遮=${lockWhiteCnt.get()} 无帧遮=${lockNoFrameCnt.get()} 透明遮=${lockAlphaCnt.get()}" +
            (if (lastDetailScanInfo.isNotBlank()) " 详情扫=${lastDetailScanInfo.take(160)}" else "") +
            (if (qsDetailProbeInfo.isNotBlank()) " 详情探=${qsDetailProbeInfo.take(360)}" else "") +
            (if (lastDetailHitInfo.isNotBlank() && qsDetailTargets.isEmpty())
                " 详情末=${lastDetailHitInfo.take(220)}" else "") +
            (if (lastDetailStructInfo.isNotBlank() && qsDetailTargets.isEmpty())
                " 详情构=${lastDetailStructInfo.take(420)}" else "") +
            (if (firstSegmentAtDetail.isNotBlank()) " 详情首段=${firstSegmentAtDetail}" else "") +
            " wtree计=扫${wTreeScanCnt.get()} 点${wTreeNodeCnt.get()} 中${wTreeHitCnt.get()}" +
            (if (wTreeErrText.isNotBlank()) " 异=${wTreeErrText.take(60)}" else "") +
            (if (morphDumpText.isNotBlank()) " 形变控=${morphDumpText.take(1500)}" else "") +
            (if (earlyTintInfo.isNotBlank()) " 早色=${earlyTintInfo.take(140)}" else "") +
            (if (notifRepairInfo.isNotBlank()) " 修通=${notifRepairInfo.take(160)}" else "") +
            (if (notifFallbackInfo.isNotBlank()) " 兜底=${notifFallbackInfo.take(100)} 白字=${notifTextCnt.get()}" else "") +
            (if (notifCardInfo.isNotBlank() || notifCardCnt.get() > 0) " 通知卡=$notifCardInfo 低a叠=${notifCardLowAlphaCnt.get()}" else "") +
            (if (lastGoodDetailTrace.isNotBlank()) " 详情成史=${lastGoodDetailTrace}" else "") +
            (if (hasAnimTrace()) " 动画史=${animTraceText()}" else "")
        return "开关=${if (on) "开" else "关"} 挂=$hookWhat 磨砂=${if (frosted) "开" else "关"} " +
            "卡=${lastCardInfo.ifBlank { "-" }} " +
            "画=${painted.get()}$mode 动帧=${movingFrames.get()} 回退=$fallback" +
            "(不可见${invisCnt.get()} 透明${translucentCnt.get()} 展开${expandingCnt.get()} " +
            "无帧${noFrame.get()} 无透镜${noLens.get()} 败${failed.get()})$mTxt$binfo$err"
    }

    private fun installIfNeeded() {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val cl = classLoader
            if (cl == null) {
                hookWhat = "无ClassLoader"
                return
            }
            val cls = Hooks.findClass(NBV_CLASS, cl)
            if (cls == null) {
                hookWhat = "无类"
                Hooks.log("$TAG: $NBV_CLASS not found")
                return
            }
            grabFields(cls)
            nbvCls = cls
            val m = Hooks.findMethodExact(cls, "onDraw", Canvas::class.java)
            val fn = Hooks.hookFn
            if (m != null && fn != null) {
                fn(m, { p -> beforeOnDraw(p) }, { p -> afterOnDraw(p) })
                installed = true
                hookWhat = "onDraw"
            } else {
                hookWhat = "无方法"
            }
            hookTouch(cl)
            val wa = hookDetailWindowAdd(cl)
            val bg = hookBackgroundTrace()
            val st = hookViewStateTrace()
            val ds = hookDrawableStateTrace()
            val fg = hookForegroundTrace()
            val ov = hookOverlayTrace()
            val an = hookAnimationTrace()
            val cp = hookCanvasPaintTrace()
            val wr = hookRelayoutTrace()
            val wb = hookWindowBgTrace()
            val sc = hookSurfaceColorTrace()
            val wdr = runCatching { hookWhiteDrawableTrace() + hookViewBackgroundSource() }.getOrDefault(0)
            val sct = runCatching { hookSurfaceTransactionTrace() }.getOrDefault(0)
            val vst = runCatching { hookMorphViewSetterTrace() }.getOrDefault(0)
            val pcl = runCatching { hookMorphPaintColorTrace() }.getOrDefault(0)
            val mcs = runCatching { hookMorphColorSwap() }.getOrDefault(0)
            val trs = runCatching { hookShellTransitionTrace(cl) }.getOrDefault(0)
            if (trs == 0) runCatching { traceKey("transit nohook") }
            attachEarlyWatches()
            val bn = hookNativeBlur(cls, cl)
            val mv = hookMoves()
            if (installed) {
                var what = "onDraw"
                if (bn > 0) what += "+磨砂$bn"
                if (mv > 0) what += "+滑$mv"
                if (wa > 0) what += "+窗$wa"
                if (bg > 0) what += "+底$bg"
                if (st > 0) what += "+态$st"
                if (ds > 0) what += "+绘$ds"
                if (fg > 0) what += "+前$fg"
                if (ov > 0) what += "+覆$ov"
                if (an > 0) what += "+动$an"
                if (cp > 0) what += "+白$cp"
                if (wr > 0) what += "+帧$wr"
                if (wb > 0) what += "+窗背$wb"
                if (sc > 0) what += "+色$sc"
                if (wdr > 0) what += "+白设$wdr"
                if (sct > 0) what += "+事务$sct"
                if (vst > 0) what += "+设定$vst"
                if (pcl > 0) what += "+绘色$pcl"
                if (mcs > 0) what += "+换色$mcs"
                if (trs > 0) what += "+转场$trs"
                hookWhat = what
            }
            Hooks.log("$TAG: install=$hookWhat")
        }
    }

    /**
     * dev-1076 §19.239：磨砂开时把 Flyme 原生通知卡的磨砂入参换成我们的口径。
     * 只挂不替换原方法：改完参数继续 proceed；开关关/磨砂关时原样放行。
     */
    private fun hookNativeBlur(nbv: Class<*>, cl: ClassLoader): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        runCatching {
            for (m in nbv.declaredMethods) {
                if (m.name != "setBlurBackground") continue
                val pt = m.parameterTypes
                if (pt.size != 3) continue
                if (pt[0] != Boolean::class.javaPrimitiveType && pt[0] != java.lang.Boolean::class.java) continue
                if (pt[1] != java.lang.Integer.TYPE && pt[1] != Integer::class.java) continue
                fn(m, { p -> patchBlurBackground(p) }, null)
                n++
            }
        }
        runCatching {
            val mz = Hooks.findClass(MZBLUR_CLASS, cl) ?: return@runCatching
            for (m in mz.declaredMethods) {
                if (m.name != "setBackgroundBlurDrawable") continue
                val pc = m.parameterCount
                if (pc != 10 && pc != 7) continue
                fn(m, { p -> patchBlurDrawable(p, pc) }, null)
                n++
            }
        }
        Hooks.log("$TAG: blurHooks=$n")
        return n
    }

    /** 只有「通知玻璃开 + 磨砂开」才改原生参数 */
    private fun blurPatchCtx(ctx: Context?): Context? {
        val c = ctx ?: return null
        if (!runCatching { GlassStyle.shadeGlassSkin(c) }.getOrDefault(false)) return null
        if (!runCatching { GlassStyle.enabled(c) }.getOrDefault(false)) return null
        return c
    }

    private fun patchBlurBackground(p: HookParam) {
        val view = p.thisObject as? View ?: return
        val ctx = blurPatchCtx(view.context) ?: return
        val args = p.args ?: return
        if (args.size < 2 || args[1] !is Int) return
        val tint = runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0)
        args[1] = tint
        noteBlurPatch(ctx, tint, -1)
    }

    private fun patchBlurDrawable(p: HookParam, argc: Int) {
        val args = p.args ?: return
        val view = args.getOrNull(0) as? View ?: return
        // 只处理通知卡背景，不碰 QS 磁贴/媒体卡/横屏浮窗
        val nbv = nbvCls ?: return
        if (!nbv.isInstance(view)) return
        val ctx = blurPatchCtx(view.context) ?: return
        if (args.getOrNull(4) !is Int) return
        val tint = runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0)
        args[4] = tint
        var rDp = -1
        if (argc == 10) {
            rDp = runCatching { GlassStyle.radiusDp(ctx) }.getOrDefault(20)
            if (args.getOrNull(1) is Int) args[1] = rDp * MZ_BLUR_UNIT_PER_DP
        }
        noteBlurPatch(ctx, tint, rDp)
    }

    private fun noteBlurPatch(ctx: Context, tint: Int, radiusDp: Int) {
        blurPatched.incrementAndGet()
        val r = if (radiusDp > 0) radiusDp else blurRadiusDpUsed
        if (tint != blurTintUsed || r != blurRadiusDpUsed) {
            blurTintUsed = tint
            blurRadiusDpUsed = r
            val rTxt = if (r > 0) "半径=${r}dp " else ""
            lastBlurInfo = "${rTxt}色=#%08X".format(tint)
        }
    }

    /**
     * 通知面板触摸（§19.237）：触摸/拖动期间不再回退原生，这里只在抬手/取消后延迟补一帧重画，
     * 避免卡片停在最后一帧裁剪/位置状态上。
     */
    private fun hookTouch(cl: ClassLoader) {
        // dev-1085：Flyme 12.6 的 NotificationShadeWindowView 不一定自己覆盖 dispatchTouchEvent，
        // findMethodExact 找不到就会静默 return，导致 media 扫描从来没被触发。
        // 这里除保留原直挂外，再挂框架 ViewGroup#dispatchTouchEvent，从触摸到的子 View 向上认通知根。
        var direct = false
        runCatching {
            val shade = Hooks.findClass(SHADE_WINDOW_CLASS, cl)
            val m = shade?.let { Hooks.findMethodExact(it, "dispatchTouchEvent", MotionEvent::class.java) }
            if (m != null) {
                val before: (HookParam) -> Unit = { p ->
                    (p.thisObject as? View)?.let { shadeRoot = it }
                    val ev = p.args?.getOrNull(0) as? MotionEvent
                    if (ev != null) onShadeTouch(ev.actionMasked, p.thisObject as? View, ev)
                }
                val after: (HookParam) -> Unit = { p -> traceRealDispatchedTouch(p) }
                Hooks.hookFn?.invoke(m, before, after)
                direct = true
            }
        }
        var group = false
        runCatching {
            val vg = Hooks.findClass("android.view.ViewGroup", cl) ?: return@runCatching
            val m = Hooks.findMethodExact(vg, "dispatchTouchEvent", MotionEvent::class.java) ?: return@runCatching
            val before: (HookParam) -> Unit = { p ->
                val ev = p.args?.getOrNull(0) as? MotionEvent
                if (ev != null) {
                    val act = ev.actionMasked
                    if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_UP ||
                        act == MotionEvent.ACTION_CANCEL
                    ) {
                        val source = p.thisObject as? View
                        val root = findShadeRoot(source)
                        if (root != null) {
                            shadeRoot = root
                            onShadeTouch(act, source, ev)
                        }
                    }
                }
            }
            val after: (HookParam) -> Unit = { p -> traceRealDispatchedTouch(p) }
            Hooks.hookFn?.invoke(m, before, after)
            group = true
        }
        touchHook = (if (direct) "直" else "") + (if (group) "+组" else "") + (if (!direct && !group) "无" else "")
        Hooks.log("$TAG: touchHook=$touchHook")
    }

    /** 从触摸到的子 View 向上找通知面板根（仅认类名，不做跨进程/反射取值） */
    private fun findShadeRoot(v: View?): View? {
        var cur: View? = v
        var guard = 0
        while (cur != null && guard < 24) {
            if (cur.javaClass.name == SHADE_WINDOW_CLASS) return cur
            cur = cur.parent as? View
            guard++
        }
        return null
    }

    private fun onShadeTouch(act: Int, source: View? = null, ev: MotionEvent? = null) {
        val touchNow = SystemClock.uptimeMillis()
        lastShadeTouchAt = touchNow
        if (act == MotionEvent.ACTION_DOWN && touchNow - lastTraceDownAt > 300L) {
            lastTraceDownAt = touchNow
            gestureDownAt = touchNow
            traceGestureSeq++
            val seq = traceGestureSeq
            traceScanInGesture = 0
            traceHosts.clear()
            lastQsTraceSig = ""
            lastDetailTraceSig = ""
            lastBgTraceKey = ""
            lastBgTraceAt = 0L
            lastStateTraceKey = ""
            lastStateTraceAt = 0L
            lastDrawableTraceKey = ""
            lastDrawableTraceAt = 0L
            lastHotspotTraceKey = ""
            lastHotspotTraceAt = 0L
            lastFgTraceKey = ""
            lastFgTraceAt = 0L
            lastOverlayTraceKey = ""
            lastOverlayTraceAt = 0L
            lastBgStackAt = 0L
            stateLoggedCnt.set(0)
            drawableLoggedCnt.set(0)
            hotspotLoggedCnt.set(0)
            dscLoggedCnt.set(0)
            animLoggedCnt.set(0)
            xfLoggedCnt.set(0)
            surfColorLoggedCnt.set(0)
            winBgSetLogged.set(0)
            decorfLoggedCnt.set(0)
            decorfAllLoggedCnt.set(0)
            whiteSwapLoggedCnt.set(0)
            whiteDrawLoggedCnt.set(0)
            animStkLoggedCnt.set(0)
            addwLoggedCnt.set(0)
            remwLoggedCnt.set(0)
            closeSnapLoggedCnt.set(0)
            uwlLoggedCnt.set(0)
            bgSrcLoggedCnt.set(0)
            viewWhiteSwapLoggedCnt.set(0)
            whiteTreeLoggedCnt.set(0)
            gapWhiteLoggedCnt.set(0)
            gapWhiteMissLogged.set(0)
            gapWhiteInfo = ""
            gapProbeLoggedCnt.set(0)
            gapLyrLoggedCnt.set(0)
            gapPosLoggedCnt.set(0)
            lastGapWinSig = ""
            gapExTreeLoggedCnt.set(0)
            gapTileDumpLoggedCnt.set(0)
            gapPxLoggedCnt.set(0)
            lastGapExTreeSig = ""
            lastGapTileSig = ""
            lastGapPxTxt = ""
            lastGapBigSig = ""
            gapBigLoggedCnt.set(0)
            gapTileDumpLoggedCnt.set(0)
            gapMorphLayerLoggedCnt.set(0)
            gapTileProbeLoggedCnt.set(0)
            lastGapMorphLayerSig = ""
            lastGapTileProbeSig = ""
            animDumpLoggedCnt.set(0)
            sctLoggedCnt.set(0)
            lastWhiteTreeSig = ""
            lastBgSrcKey = ""
            wTreeScanCnt.set(0)
            wTreeNodeCnt.set(0)
            wTreeHitCnt.set(0)
            wTreeErrText = ""
            vsetLoggedCnt.set(0)
            pcolorLoggedCnt.set(0)
            synchronized(pcolorSeenKeys) { pcolorSeenKeys.clear() }
            synchronized(vsetSeenKeys) { vsetSeenKeys.clear() }
            morphDumpText = ""
            bigViewLoggedCnt.set(0)
            lastBigViewSig = ""
            lastDecorSig = ""
            lastDecorAllSig = ""
            lastDetailDecor = null
            lastDetailDecorAt = 0L
            whiteSwapSuppressed = false
            runCatching { gestureScanRoots.clear() }
            runCatching { cancelCloseSampling() }
            // dev-1155 §19.308：展开前间隙白卡扫描（DOWN 起加密拍点，addView 后停）。
            runCatching { cancelGapWhiteTasks() }
            runCatching { scheduleGapWhiteOpen() }
            // dev-1163 §19.316：新手势只清时序串；UP 基准按手势序号（gapCloseUpSeq）比对，不再在 DOWN 清 gapCloseUpAt。
            gapCloseTimelineTxt = ""
            traceGestureHolding = true
            lastTraceEndAt = 0L
            currentGestureHadDetail = false
            lastRealTouchInfo = ""
            lastRealTouchEventTime = -1L
            synchronized(paintAgg) { paintAgg.clear() }
            paintWindowCnt.set(0)
            synchronized(currentGestureEvents) { currentGestureEvents.clear() }
            runCatching { SurfaceLayerProbe.clearTransitionEvents() }
            synchronized(traceProcEvents) { traceProcEvents.clear() }
            synchronized(traceSamples) { traceSamples.clear() }
            traceKey("DOWN")
            traceTouchTarget(source, ev)
            mainHandler.postDelayed({
                if (seq == traceGestureSeq) flushPaintTrace()
            }, 980L)
            // Flyme 长按详情约在按下后 350~700ms 触发，主线程动画繁忙时回调会延后；只读快照，不改背景。
            mainHandler.postDelayed({
                if (seq == traceGestureSeq && traceGestureHolding) traceKey("longhold")
            }, 450L)
            longArrayOf(250L, 380L, 520L, 600L, 680L, 860L, 1050L, 1300L).forEach { d ->
                mainHandler.postDelayed({
                    if (seq == traceGestureSeq) runCatching { traceAnimSnapshot() }
                }, d)
            }
        } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            // dev-1137：根直钩与多层 ViewGroup 组钩会重复回调同一物理 UP，只记首条（或 CANCEL 后 >500ms 的真 UP）。
            val shouldLogEnd = traceGestureHolding || touchNow - lastTraceEndAt > 500L
            traceGestureHolding = false
            if (shouldLogEnd) {
                lastTraceEndAt = touchNow
                traceKey(if (act == MotionEvent.ACTION_UP) "UP" else "CANCEL")
                // dev-1161 §19.314：回收时序基准（UP→removeView→wbg restore→morphcolor restore）。
                if (act == MotionEvent.ACTION_UP) {
                    gapCloseUpAt = touchNow
                    gapCloseUpSeq = traceGestureSeq
                    gapCloseTimelineTxt = ""
                }
            }
        }
        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            mainHandler.removeCallbacks(mediaWatch)
            mainHandler.postDelayed(mediaWatch, 450L)
        }
        when (act) {
            MotionEvent.ACTION_DOWN -> {
                touchCnt.incrementAndGet()
                scheduleMediaScan()
                // dev-1118 §19.271：长按磁贴到详情面板的形变动画在白底出现后的 100~300ms 内完成，
                // 单次延迟扫描追不上；按下后连拍几次，趁过渡卡片刚建出来就把玻璃包上
                scheduleDetailBurst(false)
                // dev-1120 §19.273：常驻巡检在按下时就开始，详情窗出现后即使形变层换了一次也不断档
                mainHandler.removeCallbacks(detailWatch)
                detailWatchPosted = false
                detailWatchTick = 0
                ensureDetailWatch()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(touchRestore)
                mainHandler.postDelayed(touchRestore, RESTORE_DELAY_MS)
                scheduleMediaScan()
                // 关闭详情面板的回收动画同样连拍，避免返回 QS 时磁贴白一帧
                scheduleDetailBurst(true)
                // 展开/滚动动画结束后再补扫一次，避免只扫到布局中间态
                mainHandler.removeCallbacks(mediaScanLater)
                mainHandler.postDelayed(mediaScanLater, 900L)
            }
        }
    }

    /** dev-1118 §19.271：触摸/长按窗口内的详情扫描连拍（主线程，只扫通知中心根，不跨进程） */
    private fun scheduleDetailBurst(up: Boolean) {
        val delays = if (up) longArrayOf(70L, 160L, 300L, 480L, 720L)
        else longArrayOf(120L, 240L, 380L, 520L, 680L, 860L, 1100L)
        mainHandler.removeCallbacks(detailBurst)
        for (d in delays) mainHandler.postDelayed(detailBurst, d)
    }

    /** 轻量连拍只重跑 QS/详情探针并立即套玻璃，不重复扫媒体卡/全量看护 */
    private fun probeQsNow() {
        val roots = systemUiWindowRoots()
        val shown = roots.filter { it.isAttachedToWindow && it.isShown }
        val r = shown.firstOrNull {
            it.javaClass.name.contains("NotificationShadeWindowView")
        } ?: shadeRoot?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: qsShadeRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
            // dev-1122：详情面板单独成窗时 NBV 可能已隐藏/摘掉；优先选全屏 DecorView/最大窗口，
            // 不能随手取 roots 里第一个小浮窗（否则 sw/sh 门槛失真、详情窗被漏扫）
            ?: shown.maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: return
        val ctx = r.context ?: return
        if (!enabled(ctx)) return
        val dm = r.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(r.width)
        val sh = dm.heightPixels.coerceAtLeast(r.height)
        runCatching { probeQs(r, sw, sh, force = true) }
        if (qsDetailTargets.any { it.isAttachedToWindow && it.isShown && it.alpha > 0.01f }) {
            ensureDetailWatch()
        }
    }

    /** dev-1119 §19.272：详情面板开启期间每 260ms 轻量巡检一次，管住分窗/背景被系统改回 */
    private fun ensureDetailWatch() {
        if (detailWatchPosted) return
        detailWatchPosted = true
        mainHandler.removeCallbacks(detailWatch)
        mainHandler.postDelayed(detailWatch, 300L)
    }

    /** dev-1127 §19.280：只给独立详情窗口（Flyme ty2017 DecorView）挂首帧 preDraw 监听，避免扫到状态栏等其它 DecorView */
    private fun attachEarlyWatch(root: View, ty: Int) {
        if (ty != 2017) return
        if (root.javaClass.name.contains("NotificationShadeWindowView")) return
        if (root.javaClass.simpleName.contains("DecorView")) {
            lastDetailDecor = root
            lastDetailDecorAt = SystemClock.uptimeMillis()
        }
        // dev-1143：只有已保存过“decorView===root 的 Window”才跳过重试；addView 时窗口未 install 找不到 Window 的首次尝试不能挡住后续重试。
        val winDone = synchronized(windowBgWinSaved) {
            windowBgWinSaved.keys.any { w -> runCatching { w.decorView === root }.getOrDefault(false) }
        }
        if (!winDone) runCatching { applyWindowBgTransparent(root) }
        val vto = runCatching { root.viewTreeObserver }.getOrNull() ?: return
        val old = earlyWatches[root]
        if (old != null && old.first === vto && old.first.isAlive) return
        traceKey("watch2017 ${viewTraceId(root)} ${root.width}x${root.height}")
        val listener = ViewTreeObserver.OnPreDrawListener {
            runCatching { earlyDetailProbe(root) }
            true
        }
        val drawn = java.util.concurrent.atomic.AtomicBoolean(false)
        val drawListener = object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                if (drawn.compareAndSet(false, true)) {
                    traceKey("firstdraw ${viewTraceId(root)} ${root.width}x${root.height}")
                }
                mainHandler.post {
                    runCatching { root.viewTreeObserver.removeOnDrawListener(this) }
                }
            }
        }
        runCatching {
            vto.addOnPreDrawListener(listener)
            vto.addOnDrawListener(drawListener)
            earlyWatches[root] = vto to listener
        }
    }

    private fun attachEarlyWatches() {
        for ((wr, ty) in systemUiWindowInfos()) {
            if (ty == 2017) runCatching { attachEarlyWatch(wr, ty) }
        }
    }

    private fun hookDetailWindowAdd(cl: ClassLoader): Int {
        val wmg = Hooks.findClass("android.view.WindowManagerGlobal", cl) ?: return 0
        val ms = runCatching { wmg.declaredMethods }.getOrNull() ?: return 0
        var n = 0
        for (m in ms) {
            if (m.name == "addView") {
                val fn = Hooks.hookFn
                val after: (HookParam) -> Unit = afterLbl@{ p ->
                    val v = p.args?.getOrNull(0) as? View ?: return@afterLbl
                    runCatching { lastUiCtx = v.context }
                    val lp = p.args?.getOrNull(1)
                    val ty = runCatching {
                        lp?.javaClass?.getField("type")?.getInt(lp) ?: -1
                    }.getOrDefault(-1)
                    val title = runCatching {
                        lp?.javaClass?.getField("title")?.get(lp) as? CharSequence
                    }.getOrNull()?.toString() ?: "-"
                    // dev-1141 §19.294：交互窗口内不按 ty/尺寸过滤，记录所有新增窗口，找形变预览窗。
                    if (isTraceInteractionWindow()) {
                        traceCapped(addwLoggedCnt, "addw", 24,
                            "addw ty=$ty title=${title.take(24)} ${viewTraceId(v)} ${v.width}x${v.height}")
                        // dev-1142：记录手势期间新增窗口根，供白树遍历/B4′子树换色（排除 QS 遮盖窗与系统栏）。
                        if (ty != 2040 && ty != 2024 && ty != 2019 && ty != 2000 && gestureScanRoots.size < 8) {
                            runCatching { gestureScanRoots.add(v) }
                        }
                    }
                    if (ty == 2017 || (v.width >= 500 && v.height >= 700)) {
                        traceKey("addView ty=$ty ${viewTraceId(v)} ${v.width}x${v.height}")
                    }
                    if (ty == 2017) {
                        // dev-1150：新详情开窗，解除关闭恢复后的换色抑制。
                        whiteSwapSuppressed = false
                        // dev-1143：直接记住新加的详情 DecorView 引用，后续采样/恢复都认它，不再取“第一个 ty2017”。
                        if (v.javaClass.simpleName.contains("DecorView")) {
                            lastDetailDecor = v
                            lastDetailDecorAt = SystemClock.uptimeMillis()
                        }
                        lastDetailCloseAt = 0L
                        synchronized(closeLowAlphaSince) { closeLowAlphaSince.clear() }
                        // dev-1155 §19.308：详情窗已挂，展开前间隙扫描到此结束。
                        runCatching { cancelGapWhiteTasks() }
                        // dev-1157 §19.310：addView 当下补记一次窗口表（含新详情窗），补全 1156 被截断证据。
                        runCatching { gapWindowProbe("addw") }
                        runCatching { gapExcludedTreeProbe("addw") }
                        // dev-1160 §19.313：addView 后 350ms 形变窗（展后 +40..+460ms）只读补拍。
                        runCatching { scheduleGapWhiteOpenAfterAdd() }
                        // dev-1141 B3：新详情开窗，撤销上一轮挂起的延后恢复，先把遗留对象还原再清。
                        if (closeRestorePending) {
                            closeRestorePending = false
                            lastDetailCloseAt = 0L
                            synchronized(closeLowAlphaSince) { closeLowAlphaSince.clear() }
                            mainHandler.removeCallbacks(closeRestoreRunnable)
                            runCatching { cancelDetailMorphTasks() }
                            runCatching { restoreWindowBgSaved() }
                            runCatching { restoreDecorWhiteSwaps() }
                            runCatching { restoreViewWhiteSwaps() }
                            runCatching { restoreMorphTint() }
                            runCatching { restoreEarlyCoralDecor() }
                        }
                        runCatching { attachEarlyWatch(v, ty) }
                        // dev-1144：详情窗刚挂就找 LaunchableFrameLayout 等浅白 GradientDrawable 底层，直接换成通知玻璃 tint（保留原 alpha）。
                        runCatching { recolorDetailSubstrate("addw2017") }
                        // dev-1145：内容在 addView 后才 inflate，补几拍解包登记，覆盖构造期/首帧白色。
                        runCatching { scheduleSubstrateRecolor("add2017") }
                        // dev-1143：addView 当刻不等 rootWatch，直接枚举 DecorView/Window 字段、扫白树并清详情窗。
                        runCatching { decorWhiteProbeAndSwap(v, "addw2017", true) }
                        runCatching { whiteTreeProbe("addw2017", true) }
                        runCatching { tryClearNewDetailWindows() }
                    } else if (isTraceInteractionWindow() && ty > 0 && ty != 2040) {
                        // dev-1141 B4：长按期间新增的其它窗口若也带 #AAFFFFFF 白底，同样枚举并换色。
                        runCatching { decorWhiteProbeAndSwap(v, "addw$ty", true) }
                    }
                }
                val before: (HookParam) -> Unit = beforeLbl@{ p ->
                    runCatching {
                        val v = p.args?.getOrNull(0) as? View
                        val lp = p.args?.getOrNull(1)
                        val ty = runCatching { lp?.javaClass?.getField("type")?.getInt(lp) }.getOrNull() ?: -1
                        if (v != null && ty == 2017 && isTraceInteractionWindow()) {
                            lastUiCtx = v.context
                            earlyCoralBeforeAdd(v)
                        } else if (isTraceInteractionWindow()) {
                            earlyTintInfo = "skip ty=$ty cls=${v?.javaClass?.simpleName ?: "-"}"
                        }
                    }.onFailure {
                        earlyTintInfo = "ERR before:${it.javaClass.simpleName}:${it.message?.take(60)}"
                    }
                }
                if (fn != null) {
                    runCatching { fn(m, before, after) }
                    n++
                } else if (Hooks.hookMethod(m, after)) {
                    n++
                }
            } else if (m.name == "removeView" || m.name == "removeViewImmediate") {
                // dev-1162 §19.315：撤掉 dev-1161 的 before 钩子（双钩子 + 拆除瞬间抓帧），恢复只挂 after 单钩子；
                // 回收时序 rmv 打点挪到 after 开头（gapCloseMark 只写字符串）。
                if (Hooks.hookMethod(m) { p ->
                        val v = p.args?.getOrNull(0) as? View ?: return@hookMethod
                        val ty = runCatching {
                            (v.layoutParams as? android.view.WindowManager.LayoutParams)?.type ?: -1
                        }.getOrDefault(-1)
                        if (isTraceInteractionWindow()) {
                            traceCapped(remwLoggedCnt, "remw", 12,
                                "remw ty=$ty ${viewTraceId(v)} ${v.width}x${v.height}")
                        }
                        if (ty == 2017 || (v.width >= 500 && v.height >= 700)) {
                            traceKey("removeView ty=$ty ${viewTraceId(v)} ${v.width}x${v.height}")
                        }
                        // dev-1144：removal 时 layoutParams 可能已为 null（ty=-1），改为按 lastDetailDecor 身份/DecorView 兜底识别详情窗。
                        // dev-1148：不再把交互期间任意 DecorView 移除都当详情关闭（会重复重置 lastDetailCloseAt，挡住 alpha 修复门槛）。
                        // dev-1150：只认 DecorView 形态的详情窗移除，避免 ty2017 常驻拦截窗或非详情 DecorView 二次触发关闭恢复。
                        val isDetailWin = v.javaClass.simpleName.contains("DecorView") &&
                            (ty == 2017 || lastDetailDecor === v || looksLikeDetailDecor(v))
                        if (isDetailWin) {
                            runCatching { gapCloseMark("rmv") }
                            // dev-1141 B3：回收阶段延长保持透明/通知 tint，避免退出形变撞上白底恢复。
                            runCatching { scheduleCloseRestore(900L) }
                            runCatching { scheduleCloseSampling("rm2017") }
                            // dev-1154 §19.307：回收动画前 260ms 对详情 substrate 补几拍精确玻璃色。
                            runCatching { scheduleCloseDetailMorph() }
                            // dev-1155 §19.308：回收间隙（removeView→closeRestore）白卡换玻璃色。
                            runCatching { scheduleGapWhiteClose() }
                            runCatching { scheduleNotifRestoreCheck() }
                        }
                    }
                ) n++
            } else if (m.name == "updateViewLayout") {
                if (Hooks.hookMethod(m) { p ->
                        if (!isTraceInteractionWindow()) return@hookMethod
                        val v = p.args?.getOrNull(0) as? View ?: return@hookMethod
                        val lp = p.args?.getOrNull(1) as? android.view.WindowManager.LayoutParams
                        runCatching { logUwl(v, lp) }
                    }
                ) n++
            }
        }
        return n
    }

    /** dev-1141 §19.294：只读记录 ty2017 窗口 LayoutParams 变化，判断形变是否改窗口矩形。 */
    private fun logUwl(v: View, lp: android.view.WindowManager.LayoutParams?) {
        val ty = lp?.type ?: -1
        if (ty != 2017) return
        val key = "${lp?.width}x${lp?.height}@${lp?.x},${lp?.y}|a${lp?.alpha}"
        val now = SystemClock.uptimeMillis()
        if (key == lastUwlKey && now - lastUwlAt < 120L) return
        lastUwlKey = key
        lastUwlAt = now
        traceCapped(uwlLoggedCnt, "uwl", 16,
            "uwl ty=$ty ${viewTraceId(v)} w=${lp?.width} h=${lp?.height} x=${lp?.x} y=${lp?.y} " +
                "a=${lp?.alpha} t=${lp?.title ?: "-"}".take(300))
    }

    /**
     * dev-1132：只读记录长按开窗期间 QS 源层/详情结构层的背景替换。
     * 不拦截方法、不改 Drawable；过滤在回调最前面，非手势窗口不做资源名查询。
     */
    private fun hookBackgroundTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        return runCatching {
            val m = View::class.java.getDeclaredMethod(
                "setBackgroundDrawable",
                android.graphics.drawable.Drawable::class.java
            )
            fn(m, { p ->
                val v = p.thisObject as? View ?: return@fn
                val d = p.args?.getOrNull(0) as? android.graphics.drawable.Drawable
                runCatching { traceBackgroundChange(v, d) }
                // dev-1145：Flyme 在 inflate/状态恢复时才给 LaunchableFrame 设上 Inset+白色 Gradient，
                // 在这里第一时间解包登记，避免等 90ms 采样或 TransitionAnimator 栈识别漏帧。
                if (!inViewWhiteSwap && !inMorphDirectApply) {
                    runCatching { registerDetailSubstrateBackground(v, d, "bgset") }
                }
            }, null)
            1
        }.getOrDefault(0)
    }

    /**
     * dev-1133：同一个 RippleDrawable 可能不替换对象，只在 pressed/activated 状态间切换。
     * 只读记录相关 QS/详情 View 的状态变化，不拦截、不改状态、不改 Drawable。
     */
    private fun hookViewStateTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        runCatching {
            for (name in arrayOf("setPressed", "setActivated")) {
                val m = View::class.java.getDeclaredMethod(name, Boolean::class.javaPrimitiveType)
                // dev-1134：before 直接读入参，避免 after + 空 before 在部分 Hook 封装下不回调。
                fn(m, { p ->
                    val v = p.thisObject as? View ?: return@fn
                    val on = p.args?.getOrNull(0) as? Boolean ?: return@fn
                    runCatching { traceViewStateChange(v, name.removePrefix("set").lowercase(), on) }
                }, null)
                n++
            }
            // dev-1135：Flyme 自定义触摸可能不调用 setPressed，但 View 状态下发仍会走这里。
            findTraceMethodDeep(View::class.java, "drawableStateChanged")?.let { m ->
                fn(m, { p ->
                    val v = p.thisObject as? View ?: return@fn
                    runCatching { traceDrawableStateChanged(v) }
                }, null)
                n++
            }
        }
        return n
    }

    /**
     * dev-1134/1135：补挂 Drawable.setState 与 Ripple hotspot；除基类外直接挂常见重写实现，
     * 避免子类不调 super 或 Hook 精确方法分派导致漏事件。全部只读。
     */
    private fun hookDrawableStateTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        runCatching {
            val stateClasses = listOfNotNull(
                Drawable::class.java,
                runCatching { Class.forName("android.graphics.drawable.RippleDrawable") }.getOrNull(),
                runCatching { Class.forName("android.graphics.drawable.StateListDrawable") }.getOrNull(),
                runCatching { Class.forName("android.graphics.drawable.DrawableContainer") }.getOrNull()
            ).distinct()
            val stateMethods = stateClasses.mapNotNull {
                findTraceMethodDeep(it, "setState", IntArray::class.java)
            }.distinct()
            for (m in stateMethods) {
                fn(m, { p ->
                    val d = p.thisObject as? Drawable ?: return@fn
                    val state = p.args?.getOrNull(0) as? IntArray ?: return@fn
                    runCatching { traceDrawableStateChange(d, state) }
                }, null)
                n++
            }

            val hotspotClasses = listOfNotNull(
                Drawable::class.java,
                runCatching { Class.forName("android.graphics.drawable.RippleDrawable") }.getOrNull()
            ).distinct()
            val hotspotMethods = hotspotClasses.mapNotNull {
                findTraceMethodDeep(
                    it, "setHotspot",
                    java.lang.Float.TYPE, java.lang.Float.TYPE
                )
            }.distinct()
            for (m in hotspotMethods) {
                fn(m, { p ->
                    val d = p.thisObject as? Drawable ?: return@fn
                    val x = (p.args?.getOrNull(0) as? Float) ?: return@fn
                    val y = (p.args?.getOrNull(1) as? Float) ?: return@fn
                    runCatching { traceHotspot(d, x, y) }
                }, null)
                n++
            }
        }
        return n
    }

    /** dev-1135：Flyme 可能用 foreground 或 ViewOverlay 画按压白光；只读记录新增/替换。 */
    private fun hookForegroundTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        return runCatching {
            val m = View::class.java.getDeclaredMethod("setForeground", Drawable::class.java)
            fn(m, { p ->
                val v = p.thisObject as? View ?: return@fn
                val d = p.args?.getOrNull(0) as? Drawable?
                runCatching { traceForegroundChange(v, d) }
            }, null)
            1
        }.getOrDefault(0)
    }

    /** dev-1135：把 View.getOverlay() 返回的覆盖层实例弱映射回宿主，再记录 Overlay 增层。 */
    private fun hookOverlayTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        runCatching {
            val getOverlay = View::class.java.getDeclaredMethod("getOverlay")
            fn(getOverlay, null) { p ->
                val v = p.thisObject as? View ?: return@fn
                val ov = p.result ?: return@fn
                overlayHosts[ov] = v
            }
            n++

            val addDrawable = android.view.ViewOverlay::class.java.getDeclaredMethod(
                "add", Drawable::class.java
            )
            fn(addDrawable, { p ->
                val ov = p.thisObject ?: return@fn
                val d = p.args?.getOrNull(0) as? Drawable ?: return@fn
                val host = overlayHosts[ov]
                if (host != null) runCatching { traceOverlayAdd(host, d, "D") }
            }, { p ->
                // dev-1169：ghost 快照 drawable 若直接 add 到 overlay，也上色
                val d = p.args?.getOrNull(0) as? Drawable ?: return@fn
                runCatching { if (isGhostBgDrawable(d)) ghostTintDrawable(d, "ovlD+") }
            })
            n++

            val addView = android.view.ViewGroupOverlay::class.java.getDeclaredMethod(
                "add", View::class.java
            )
            fn(addView, { p ->
                val ov = p.thisObject ?: return@fn
                val v = p.args?.getOrNull(0) as? View ?: return@fn
                val host = overlayHosts[ov]
                if (host != null) runCatching { traceOverlayAdd(host, v, "V") }
            }, { p ->
                // dev-1169 §19.322：GhostedViewTransitionAnimator 的 ghost 一进 DecorView overlay 就立刻上色（首帧生效）
                val v = p.args?.getOrNull(0) as? View ?: return@fn
                runCatching { ghostTintUnit(v, "ovl+") }
            })
            n++
        }
        return n
    }

    private fun findTraceMethodDeep(
        start: Class<*>,
        name: String,
        vararg params: Class<*>
    ): Method? {
        var c: Class<*>? = start
        while (c != null) {
            val current = c
            val m = runCatching { current.getDeclaredMethod(name, *params) }.getOrNull()
            if (m != null) {
                m.isAccessible = true
                return m
            }
            c = current.superclass
        }
        return null
    }

    /**
     * dev-1127 §19.280：详情大卡从磁贴形变弹出时，系统首帧/动画快照里原生卡还是白底；
     * 在详情窗口本帧 preDraw（绘制前）扫一次并把玻璃层插好、立即 measure/layout 好，
     * 让第一帧就画玻璃，而不是等 120~300ms 连拍。已套好玻璃的窗口直接跳过，只读不循环。
     */
    private fun earlyDetailProbe(root: View) {
        val ctx = root.context ?: return
        if (!enabled(ctx)) return
        if (!root.isAttachedToWindow || !root.isShown || root.visibility != View.VISIBLE) return
        if (root.width < 80 || root.height < 80) return
        val now = SystemClock.uptimeMillis()
        val targetInRoot = qsDetailTargets.any { it.isAttachedToWindow && it.isShown && rootOf(it) === root }
        if (now - lastShadeTouchAt > 3200L && !targetInRoot) return
        if (qsDetailLayers.any { (host, layer) ->
                layer.parent === host && layer.width > 0 && host.isAttachedToWindow && host.isShown && rootOf(host) === root
            }
        ) return
        if (now - lastEarlyScanAt < 24L) return
        lastEarlyScanAt = now
        val dm = root.resources.displayMetrics
        val sw = dm.widthPixels.coerceAtLeast(root.width)
        val sh = dm.heightPixels.coerceAtLeast(root.height)
        val recent = now - lastShadeTouchAt < 3200L || targetInRoot
        val raw = ArrayList<View>()
        val namedRoots = ArrayList<View>()
        val bigSeen = ArrayList<String>()
        val q = ArrayDeque<Pair<View, Int>>()
        q.add(root to 0)
        var n = 0
        while (q.isNotEmpty() && n < 3000 && raw.size < 64) {
            val (v, dep) = q.removeFirst()
            n++
            if (bigSeen.size < 3 && v.width >= sw * 0.30f && v.height >= sh * 0.05f) {
                bigSeen.add("${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} ${v.width}x${v.height} " +
                    "显=${v.isShown} 可=${if (v.visibility == View.VISIBLE) 1 else 0} a=${"%.2f".format(v.alpha)} bg=${bgDesc(v.background)}")
            }
            // dev-1129：共享元素动画首帧目标可能 INVISIBLE/alpha=0，不能依赖 isShown 候选；
            // 只在 ty2017 详情窗 + 触摸窗口内按 Flyme 详情结构名直取大容器。
            val cn0 = v.javaClass.simpleName
            val rn0 = runCatching { resName(v) }.getOrDefault("")
            val namedHit = v.width >= sw * 0.30f && v.height >= sh * 0.05f && (
                cn0.contains("LaunchableFrame") ||
                    rn0.contains("root_tile_dialog") || rn0.contains("tile_detail") ||
                    (cn0.contains("ConstraintLayout") && v.width.toLong() * v.height >= sw.toLong() * sh * 40L / 100L)
                )
            if (namedHit && namedRoots.none { it === v }) namedRoots.add(v)
            maybeAddDetailCandidate(v, dep, sw, sh, recent, raw)
            if (dep < 28 && v is ViewGroup) {
                val lim = minOf(v.childCount, 36)
                for (i in 0 until lim) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(c to (dep + 1))
                }
            }
        }
        val extra = HashSet<Int>()
        for (v in raw) extra.add(System.identityHashCode(v))
        val picks = ArrayList(selectQsDetailTargets(raw, sw, sh, extra))
        val pickHosts = HashSet<Int>()
        for (p in picks) pickHosts.add(System.identityHashCode(p.bg))
        for (nr in namedRoots.take(4)) {
            // root_tile_dialog 是 dev-1125 已验证的完整卡片宿主，避免再钻到内容子布局导致尺寸不全；
            // LaunchableFrame/tile_detail 等过渡容器仍交给 findDetailBgView 下钻到真实白底卡。
            val nrRes = runCatching { resName(nr) }.getOrDefault("")
            val bg = if (nrRes.contains("root_tile_dialog")) nr
                else runCatching { findDetailBgView(nr) }.getOrNull() ?: nr
            if (bg.width < 80 || bg.height < 40) continue
            if (pickHosts.add(System.identityHashCode(bg))) {
                picks.add(DetailPick(bg, "详情", "早:${bg.javaClass.simpleName}:${resName(bg).ifBlank { "-" }}"))
            }
        }
        var acted = 0
        for (p in picks) {
            val host = p.bg
            if (qsDetailTargets.none { it === host }) {
                qsDetailTargets.add(host)
                qsDetailKindOf[host] = p.kind
            }
            val had = qsDetailLayers[host]?.parent === host
            if (!had && ensureDetailLayer(host)) {
                acted++
                val layer = qsDetailLayers[host]
                if (layer != null && layer.width == 0 && host.width > 0 && host.height > 0) {
                    runCatching {
                        layer.measure(
                            View.MeasureSpec.makeMeasureSpec(host.width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(host.height, View.MeasureSpec.EXACTLY)
                        )
                        layer.layout(0, 0, host.width, host.height)
                        layer.invalidate()
                    }
                }
            } else if (had) {
                acted++
            }
        }
        if (picks.isNotEmpty() && acted > 0) {
            qsApplied = true
            ensureDetailWatch()
            runCatching { GlassSnapshot.register(picks[0].bg) }
            runCatching { applyQsTrans() }
        }
        earlyProbeCnt++
        if (acted > 0) {
            earlyHitCnt++
            lastEarlyHitInfo = "命中 " + picks.take(2).joinToString(";") {
                "${it.kind}:${it.bg.javaClass.simpleName}:${resName(it.bg).ifBlank { "-" }} " +
                    "${it.bg.width}x${it.bg.height} 可=${if (it.bg.visibility == View.VISIBLE) 1 else 0} " +
                    "a=${"%.2f".format(it.bg.alpha)}"
            } + (if (lastAncFallbackInfo.isNotBlank()) " 替底=$lastAncFallbackInfo" else "")
        }
        traceScanInGesture++
        if (traceScanInGesture <= 14 && (traceScanInGesture <= 4 || namedRoots.isNotEmpty() || picks.isNotEmpty() || acted > 0)) {
            traceAnim("pre ${root.javaClass.simpleName} ${root.width}x${root.height} " +
                "候${raw.size}名${namedRoots.size}选${picks.size}画$acted")
        }
        val cand = raw.take(3).joinToString(";") {
            "${it.javaClass.simpleName}:${resName(it).ifBlank { "-" }} ${it.width}x${it.height} " +
                "bg=${bgDesc(it.background)} a=${"%.2f".format(it.alpha)}"
        }
        lastEarlyInfo = "${root.javaClass.simpleName} 候${raw.size}选${picks.size}画$acted " +
            (picks.joinToString(";") { "${it.kind}:${it.bg.javaClass.simpleName}:${resName(it.bg).ifBlank { "-" }} ${it.bg.width}x${it.bg.height}" }
                .ifBlank { if (raw.isEmpty()) "大[" + bigSeen.joinToString("；").take(130) + "]" else cand }).take(190)
    }

    /** 是否有独立的详情窗口（dev-1119 实测蓝牙详情为 ty2017 DecorView；ty3 FrameLayout 是常驻窗口不算） */
    private fun hasExtraDetailWindow(): Boolean {
        val base = qsShadeRootCached ?: shadeRoot
        val dm = base?.resources?.displayMetrics ?: return false
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        for ((v, ty) in systemUiWindowInfos()) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) continue
            if (v === base || v === shadeRoot) continue
            if (v.javaClass.name.contains("NotificationShadeWindowView")) continue
            if (v.width < sw * 0.55f || v.height < sh * 0.20f) continue
            if (ty == 2017 || v.javaClass.simpleName.contains("DecorView")) return true
        }
        return false
    }

    /** 详情宿主对应的真实卡片 View（layer 子 View 映射回宿主；其它类型原样返回） */
    private fun detailHostOf(v: View): View = detailLayerHost[v] ?: v

    /** 当前 SystemUI 进程内所有窗口根（含独立详情窗口；WindowManagerGlobal 反射，参考 LiveCardProbe.WmReflect） */
    private object WmReflect {
        val instance: Any? by lazy {
            runCatching {
                Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            }.getOrNull()
        }
        val viewsField: Field? by lazy {
            runCatching {
                Class.forName("android.view.WindowManagerGlobal")
                    .getDeclaredField("mViews").apply { isAccessible = true }
            }.getOrNull()
        }
        val paramsField: Field? by lazy {
            runCatching {
                Class.forName("android.view.WindowManagerGlobal")
                    .getDeclaredField("mParams").apply { isAccessible = true }
            }.getOrNull()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun systemUiWindowInfos(): List<Pair<View, Int>> {
        val inst = WmReflect.instance ?: return emptyList()
        val fv = WmReflect.viewsField ?: return emptyList()
        val fp = WmReflect.paramsField
        return runCatching {
            val views = fv.get(inst) as? ArrayList<*> ?: return emptyList()
            val params = fp?.let { runCatching { it.get(inst) as? ArrayList<*> }.getOrNull() }
            val n = views.size
            val out = ArrayList<Pair<View, Int>>(n)
            for (i in 0 until n) {
                val v = runCatching { views[i] as? View }.getOrNull() ?: continue
                val ty = runCatching {
                    (params?.let { if (i < it.size) it[i] else null } as? android.view.WindowManager.LayoutParams)?.type
                }.getOrNull() ?: 0
                out.add(v to ty)
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun systemUiWindowRoots(): List<View> = systemUiWindowInfos().map { it.first }

    private fun rootOf(v: View): View {
        var cur: View = v
        var g = 0
        while (g < 30) {
            val p = cur.parent as? View ?: break
            cur = p
            g++
        }
        return cur
    }

    private fun grabFields(cls: Class<*>) {
        fClipRadius = fieldOf(cls, "mClipCornerRadius")
        fRadii = fieldOf(cls, "mCornerRadii")
        fDrawableAlpha = fieldOf(cls, "mDrawableAlpha")
        fClipTop = fieldOf(cls, "mClipTopAmount")
        fClipBottom = fieldOf(cls, "mClipBottomAmount")
        fActualHeight = fieldOf(cls, "mActualHeight")
        fExpanding = fieldOf(cls, "mExpandAnimationRunning")
        fNbvBg = fieldOf(cls, "mBackground")
    }

    private fun declaredMethodOf(cls: Class<*>, name: String): java.lang.reflect.Method? {
        var c: Class<*>? = cls
        var guard = 0
        while (c != null && c != Any::class.java && guard < 8) {
            val cur = c
            val m = runCatching { cur.getDeclaredMethod(name) }.getOrNull()
            if (m != null) {
                runCatching { m.isAccessible = true }
                return m
            }
            c = cur.superclass
            guard++
        }
        return null
    }

    /** 通知背景实际可见高度：优先 NBV.mActualHeight，其次 ExpandableNotificationRow.mActualHeight/getActualHeight */
    private fun actualHeightOf(v: View, viewH: Int): Int {
        var ah = if (fActualHeight != null) intOf(v, fActualHeight, 0) else 0
        if (ah <= 0) {
            val p = v.parent as? View
            if (p != null) {
                if (actualRowClass !== p.javaClass) {
                    actualRowClass = p.javaClass
                    actualRowField = fieldOf(p.javaClass, "mActualHeight")
                    actualRowMethod = declaredMethodOf(p.javaClass, "getActualHeight")
                }
                ah = actualRowField?.let { intOf(p, it, 0) } ?: 0
                if (ah <= 0) {
                    ah = runCatching { actualRowMethod?.invoke(p) as? Int ?: 0 }.getOrDefault(0)
                }
            }
        }
        if (ah <= 0) return viewH
        return ah.coerceIn(1, maxOf(1, viewH))
    }

    private fun fieldOf(cls: Class<*>, name: String): Field? {
        var c: Class<*>? = cls
        var guard = 0
        while (c != null && c != Any::class.java && guard < 8) {
            val cur = c
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f
            }
            c = cur.superclass
            guard++
        }
        return null
    }

    private fun beforeOnDraw(p: HookParam) {
        val view = p.thisObject as? View ?: return
        val canvas = p.args?.getOrNull(0) as? Canvas ?: return
        noteObserved(view)
        if (nbvCls?.isInstance(view) == true) observedNotifBackgrounds.add(view)
        val ctx = view.context ?: return
        if (!enabled(ctx)) return
        // 磨砂开：中间交给原生 mBackground（含系统模糊），after 里再叠边缘带
        if (runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)) {
            // dev-1118 §19.271：锁屏点亮瞬间 Flyme 还没把 NBV.mBackground 换成模糊 Drawable，
            // 原生会先画一帧白底/无模糊浅色兜底再恢复透明。这里只在原生模糊尚未就绪且底色发白时，
            // 临时用我们自己的磨砂面（模糊壁纸+染色+四边折射）顶替并跳过原生 onDraw；
            // 原生模糊一就绪立刻回到原路径（不改正常通知卡口径）
            if (shouldCoverWhiteFallback(view)) {
                val plan = prepare(view, ctx, fullCard = true)
                if (plan != null) {
                    val ok = drawFrostedFace(view, canvas, plan) ||
                        draw(view, canvas, plan, edgeOnly = false)
                    if (ok) {
                        p.result = null
                        p.resultSet = true
                        lockWhiteCnt.incrementAndGet()
                    }
                }
            }
            return
        }
        // 磨砂关：整面 AGSL 折射；画成功才跳过原生 onDraw（mBackground 不再画）
        // dev-1152 §19.305：通知卡（NBV）稳定可见时自己铺紫粉玻璃色圆角底，再尽量叠 AGSL 折射。
        // 不看 prepare()/draw() 的成功与否：Flyme 会把 NBV.mDrawableAlpha 置 0/很小（锁屏/收起态），
        // AGSL 按 alpha≈0 画出来等于看不见（10:52 日志 画=2029 却无底），1151 的失败兜底分支永远进不去。
        val isNbv = nbvCls?.isInstance(view) == true
        if (isNbv && view.isShown && view.isAttachedToWindow && parentVisible(view) &&
            view.width >= 80 && view.height >= 40 && !boolOf(view, fExpanding, false)
        ) {
            val baseDrawn = runCatching { drawNotifCardBase(view, canvas) }.getOrDefault(false)
            if (baseDrawn) {
                val pn = runCatching { prepare(view, ctx, ignoreLowAlpha = true) }.getOrNull()
                if (pn != null) {
                    noFrameWait.remove(view)
                    if (intOf(view, fDrawableAlpha, 255) < 8) notifCardLowAlphaCnt.incrementAndGet()
                    runCatching { draw(view, canvas, pn, edgeOnly = false) }
                }
                p.result = null
                p.resultSet = true
                notifCardCnt.incrementAndGet()
                runCatching { lightenNotifRowText(view) }
                if (notifCardLogged.incrementAndGet() <= 12) {
                    traceKey(
                        "ncard draw ${viewTraceId(view)} ${view.width}x${view.height} da=${intOf(view, fDrawableAlpha, 255)} " +
                            "agsl=${if (pn != null) 1 else 0} r=${radiusOf(view, view.width, actualHeightOf(view, view.height).coerceIn(1, view.height)).toInt()}"
                    )
                }
                return
            }
        }
        val plan = prepare(view, ctx)
        if (plan != null) {
            noFrameWait.remove(view)
            if (draw(view, canvas, plan, edgeOnly = false)) {
                p.result = null
                p.resultSet = true
                if (nbvCls?.isInstance(view) == true) runCatching { lightenNotifRowText(view) }
            }
            return
        }
        // dev-1119 §19.272：透明档在点亮锁屏/切换壁纸的首帧，有两种情况会让 prepare 返回 null 并放原生 onDraw
        // 画出白色面板：① mDrawableAlpha 正在 0→255 淡入（<8，原生若没按 alpha 画就是一整块白）；
        // ② 帧源已开但壁纸帧还没到（App 刚重启的 0.5~1.6s）。这里确认是玻璃透明档的暂时态时先跳过原生，
        // 只留内容层；帧到达后 notifyViews 自动重画；无帧最多等 2.5s 防永久透明（超时恢复原生）。
        if (transparentGlassActive(view, ctx)) {
            if (intOf(view, fDrawableAlpha, 255) < 8) {
                // dev-1146 §19.299：绘制帧内不再强制写回 alpha。详情展开/QS 联动时 alpha=3 可能是正常淡出，
                // dev-1145 在展开过程中 nfix 4 个通知背景属于误判；统一交给关闭后的 notifRestoreSample 持续判定。
                val now = SystemClock.uptimeMillis()
                synchronized(lowAlphaSince) {
                    if (!lowAlphaSince.containsKey(view)) lowAlphaSince[view] = now
                }
                if (runCatching { maybeRepairStuckNotifAfterClose(view, "draw", now) }.getOrDefault(false)) {
                    return
                }
                // dev-1149：关闭已满 900ms 且详情已关时，延后 560ms 复核；通知面板重新打开后常只画一两帧，不能只靠下一帧 onDraw。
                runCatching { scheduleStuckNotifRecheck(view, now) }
                p.result = null
                p.resultSet = true
                lockAlphaCnt.incrementAndGet()
                return
            }
            if (frameMissingForGlass(view, ctx)) {
                val now = SystemClock.uptimeMillis()
                val first = noFrameWait[view]
                if (first == null) {
                    noFrameWait[view] = now
                    runCatching { GlassSnapshot.register(view) }
                    runCatching { GlassSnapshot.requestReshareIfNeeded(ctx) }
                    mainHandler.removeCallbacks(noFrameTimeout)
                    mainHandler.postDelayed(noFrameTimeout, 2600L)
                } else if (now - first > 2500L) {
                    // 超时仍无帧：不再退回空白/白底，改用玻璃色兜底（dev-1151）
                    noFrameWait.remove(view)
                    if (nbvCls?.isInstance(view) == true && applyNotifGlassFallback(view, "noframe")) return
                    return
                }
                p.result = null
                p.resultSet = true
                lockNoFrameCnt.incrementAndGet()
                return
            }
            // 其余 prepare 返回 null（尺寸尚未落定 / 裁剪后可见高度<8）：原生同样可能画出一块白，跳过等下一帧
            p.result = null
            p.resultSet = true
            lockAlphaCnt.incrementAndGet()
            return
        }
        // dev-1151：玻璃门控走不通（无透镜/经典/无 GPU/无帧源等）时，通知卡用同圆角玻璃色兜底，不让卡片变白/透明。
        if (nbvCls?.isInstance(view) == true && view.isShown && view.isAttachedToWindow && parentVisible(view) &&
            view.width >= 80 && view.height >= 40 && !boolOf(view, fExpanding, false)
        ) {
            runCatching { applyNotifGlassFallback(view, "gate") }
        }
    }

    /**
     * dev-1151：通知卡玻璃色兜底。把 NBV.mBackground 换成同圆角半透明玻璃色 #AAD9A9E3 并把 mDrawableAlpha 置 255，
     * 原生 onDraw 直接画这块玻璃色底；AGSL 恢复后照常跳过原生绘制走折射玻璃。仅作用于 NotificationBackgroundView。
     */
    private fun applyNotifGlassFallback(v: View, why: String): Boolean {
        val f = fNbvBg ?: return false
        val w = v.width
        val h = v.height
        if (w < 80 || h < 40) return false
        val isFb = synchronized(notifFallbackActive) { notifFallbackActive.contains(v) }
        val cur = runCatching { f.isAccessible = true; f.get(v) as? Drawable }.getOrNull()
        if (isFb && cur != null && intOf(v, fDrawableAlpha, 255) >= 8) return false
        val cardH = actualHeightOf(v, h).coerceIn(1, h)
        val r = radiusOf(v, w, cardH).coerceAtLeast(1f)
        val gd = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(whiteSwapColor)
            // dev-1153 §19.306：不设 alpha=255（GradientDrawable.setAlpha 会覆盖 setColor 的 alpha，变成实色）；
            // 颜色自身已带 0xAA 半透明。
        }
        if (cur !is android.graphics.drawable.GradientDrawable || !isFb) {
            synchronized(notifFallbackSaved) {
                if (!notifFallbackSaved.containsKey(v)) notifFallbackSaved[v] = cur
            }
        }
        inViewWhiteSwap = true
        val ok = runCatching {
            f.isAccessible = true
            f.set(v, gd)
            fDrawableAlpha?.let { it.isAccessible = true; it.setInt(v, 255) }
            true
        }.getOrDefault(false)
        inViewWhiteSwap = false
        if (!ok) return false
        synchronized(notifFallbackActive) { notifFallbackActive.add(v) }
        notifFallbackCnt.incrementAndGet()
        notifFallbackInfo = "兜底${notifFallbackCnt.get()} $why ${viewTraceId(v)} ${w}x$h r=${r.toInt()}"
        traceCapped(notifFallbackLoggedCnt, "nfallback", 12,
            "nfallback $why ${viewTraceId(v)} ${w}x${h} r=${r.toInt()} color=#%08X".format(whiteSwapColor))
        runCatching { lightenNotifRowText(v) }
        runCatching { v.invalidate() }
        runCatching { (v.parent as? View)?.invalidate() }
        return true
    }

    /**
     * dev-1151：通知标题/正文/时间在玻璃色卡上统一浅色字（白/近白），只处理 ExpandableNotificationRow 子树里的 TextView，
     * 原颜色保存在 notifTextOrig；同一行只处理一次。
     */
    // dev-1152 §19.305：在 NBV 的 Canvas 上直接铺紫粉玻璃色圆角底（#AAD9A9E3），裁掉上下 clip 区，按实际卡高画圆角。
    private fun drawNotifCardBase(v: View, canvas: Canvas): Boolean {
        val w = v.width
        val h = v.height
        if (w < 80 || h < 40) return false
        val clipTop = intOf(v, fClipTop, 0).coerceAtLeast(0)
        val clipBottom = intOf(v, fClipBottom, 0).coerceAtLeast(0)
        val cardH = actualHeightOf(v, h).coerceIn(1, h)
        val visH = cardH - clipTop - clipBottom
        if (visH < 8) return false
        val r = radiusOf(v, w, cardH)
        val drawR = if (visH < r * 2f) visH / 2f else r
        notifCardPaint.color = whiteSwapColor
        // dev-1153 §19.306：不能在这里调 notifCardPaint.alpha=255 —— Paint.setAlpha 会改写 color 的 alpha 位，
        // 把半透明 #AAD9A9E3 变成不透明 #FFD9A9E3（11:50 截图实色紫板的根因）。
        canvas.save()
        try {
            if (clipTop > 0 || clipBottom > 0) {
                canvas.clipRect(0f, clipTop.toFloat(), w.toFloat(), (cardH - clipBottom).toFloat())
            }
            canvas.drawRoundRect(0f, 0f, w.toFloat(), cardH.toFloat(), drawR, drawR, notifCardPaint)
        } finally {
            runCatching { canvas.restore() }
        }
        return true
    }

    /** dev-1152：从 NBV 向上找整行容器（ExpandableNotificationRow 或通知栈直接子节点），最多 14 层。 */
    private fun findNotifRow(nbv: View): View? {
        var cur: View = nbv
        var g = 0
        while (g < 14) {
            val cn = cur.javaClass.simpleName
            if (cn.contains("ExpandableNotificationRow") || cn.contains("NotificationRow")) return cur
            val p = cur.parent as? View ?: return null
            val pcn = p.javaClass.simpleName
            if (pcn.contains("NotificationStackScrollLayout") || pcn.contains("StackScroll") || pcn.contains("NotificationList")) return cur
            cur = p
            g++
        }
        return null
    }

    private fun lightenNotifRowText(nbv: View) {
        val root = findNotifRow(nbv) ?: return
        if (synchronized(notifRowTextDone) { notifRowTextDone.containsKey(root) }) return
        if (notifRowFoundCnt.incrementAndGet() <= 6) traceKey("nrow ${viewTraceId(root)} ${root.javaClass.simpleName}")
        var changed = 0
        val q = ArrayDeque<View>()
        q.add(root)
        var n = 0
        while (q.isNotEmpty() && n < 320) {
            val v = q.removeFirst()
            n++
            if (v is android.widget.TextView) {
                val txt = runCatching { v.text?.toString() ?: "" }.getOrDefault("")
                if (txt.isNotBlank()) {
                    val white = if (v.textSize >= 28f) 0xFFFFFFFF.toInt() else 0xE6FFFFFF.toInt()
                    runCatching {
                        synchronized(notifTextOrig) {
                            if (!notifTextOrig.containsKey(v)) notifTextOrig[v] = v.textColors
                        }
                        v.setTextColor(white)
                        changed++
                    }
                }
            }
            if (v is android.view.ViewGroup) {
                val lim = minOf(v.childCount, 48)
                for (i in 0 until lim) q.add(v.getChildAt(i))
            }
        }
        if (changed > 0) {
            synchronized(notifRowTextDone) {
                if (notifRowTextDone.size > 96) notifRowTextDone.clear()
                notifRowTextDone[root] = true
            }
            notifTextCnt.addAndGet(changed)
            notifCardInfo = "绘${notifCardCnt.get()} 行${notifRowFoundCnt.get()} 文${notifTextCnt.get()} @${root.javaClass.simpleName.take(24)}"
            traceCapped(notifFallbackLoggedCnt, "ntext", 12, "ntext ${viewTraceId(root)} n=$changed")
        }
    }

    /** 透明档（磨砂关 + 透镜开 + 帧源开）下玻璃路径是否处于可工作的配置 */
    private fun transparentGlassActive(view: View, ctx: Context): Boolean {
        if (runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)) return false
        if (runCatching { GlassStyle.classicGlass(ctx) || !GlassStyle.lensOn(ctx) }.getOrDefault(false)) return false
        if (!GlassGpu.available()) return false
        val stripOn = runCatching { GlassStyle.lowLatencyStripEnabled(ctx) }.getOrDefault(false)
        val wallOn = runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false)
        if (!wallOn && !stripOn) return false
        if (!view.isShown || !view.isAttachedToWindow || !parentVisible(view)) return false
        if (boolOf(view, fExpanding, false)) return false
        return true
    }

    /** 透明档当前是否属于「帧源开启但暂时没有可用壁纸帧」的等待态（此时不画原生白底） */
    private fun frameMissingForGlass(view: View, ctx: Context): Boolean {
        val stripOn = runCatching { GlassStyle.lowLatencyStripEnabled(ctx) }.getOrDefault(false)
        val wallOn = runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false)
        val stripBmp = if (stripOn) GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() } else null
        val bitmapBmp = if (wallOn) GlassSnapshot.bitmap?.takeIf { GlassSnapshot.bitmapUsable() } else null
        return stripBmp == null && bitmapBmp == null
    }

    /** 2.5s 超时兜底：让等待中的卡片重画一次，走回原生白底，避免永久透明 */
    private val noFrameTimeout = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            for (v in noFrameWait.keys.toList()) {
                val t = noFrameWait[v] ?: continue
                if (now - t >= 2400L) runCatching { v.invalidate() }
            }
        }
    }

    /** dev-1118 §19.271：NBV 原生背景是否已经是模糊 Drawable（Flyme BackgroundBlurDrawable 等） */
    private fun isNativeBlurBg(d: Drawable?, depth: Int = 0): Boolean {
        if (d == null || depth > 3) return false
        val cn = d.javaClass.simpleName.lowercase()
        if (cn.contains("blur")) return true
        return when (d) {
            is android.graphics.drawable.LayerDrawable -> (0 until d.numberOfLayers).any {
                isNativeBlurBg(runCatching { d.getDrawable(it) }.getOrNull(), depth + 1)
            }
            is android.graphics.drawable.RippleDrawable -> (0 until d.numberOfLayers).any {
                isNativeBlurBg(runCatching { d.getDrawable(it) }.getOrNull(), depth + 1)
            }
            is android.graphics.drawable.DrawableWrapper ->
                isNativeBlurBg(runCatching { d.drawable }.getOrNull(), depth + 1)
            else -> false
        }
    }

    /** 原生 NBV.mBackground 处于「无模糊的浅/白兜底」状态时返回 true */
    private fun shouldCoverWhiteFallback(view: View): Boolean {
        val d = fNbvBg?.let { runCatching { it.get(view) as? Drawable }.getOrNull() } ?: return false
        if (d is MediaGlassDrawable || isNativeBlurBg(d)) return false
        val cols = allColorsOf(d).filter { android.graphics.Color.alpha(it) >= 90 }
        if (cols.isEmpty()) return false
        val light = cols.any {
            android.graphics.Color.alpha(it) >= 140 &&
                android.graphics.Color.red(it) >= 185 &&
                android.graphics.Color.green(it) >= 185 &&
                android.graphics.Color.blue(it) >= 185
        }
        val saturated = cols.any {
            android.graphics.Color.alpha(it) >= 140 &&
                (maxOf(
                    android.graphics.Color.red(it), android.graphics.Color.green(it), android.graphics.Color.blue(it)
                ) - minOf(
                    android.graphics.Color.red(it), android.graphics.Color.green(it), android.graphics.Color.blue(it)
                )) > 65
        }
        return light && !saturated
    }

    private fun afterOnDraw(p: HookParam) {
        val view = p.thisObject as? View ?: return
        val canvas = p.args?.getOrNull(0) as? Canvas ?: return
        noteObserved(view)
        val ctx = view.context ?: return
        if (!enabled(ctx)) return
        // 磨砂关已在 before 处理（成功则原生 onDraw 已跳过，进不到这里；失败则原生照画）
        if (!runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)) return
        // dev-1112 §19.265：磨砂开时原生背景已经画出整张圆角卡；边缘带必须按整卡画四边，
        // 不受 mClipTopAmount/mClipBottomAmount 裁剪，否则 Flyme 非 0 的底部裁剪量会把下半圈折射边裁掉。
        val plan = prepare(view, ctx, fullCard = true) ?: return
        draw(view, canvas, plan, edgeOnly = true)
    }

    private fun enabled(ctx: Context): Boolean =
        runCatching { GlassStyle.shadeGlassSkin(ctx) }.getOrDefault(false)

    private fun noteObserved(view: View) {
        synchronized(observed) { observed[view] = true }
        if (!hasTargets) updateHasTargets()
    }

    /** 所有回退门控 + 帧源/材质参数；返回 null 表示这次不画（已计数） */
    private fun prepare(view: View, ctx: Context, fullCard: Boolean = false, ignoreLowAlpha: Boolean = false): Plan? {
        val w = view.width
        val h = view.height
        if (w < 80 || h < 40) return null
        if (!view.isShown) {
            invisCnt.incrementAndGet()
            return null
        }
        val classic = runCatching { GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        val lensOn = runCatching { GlassStyle.lensOn(ctx) }.getOrDefault(false)
        if (classic || !lensOn) {
            noLens.incrementAndGet()
            return null
        }
        if (!GlassGpu.available()) {
            failed.incrementAndGet()
            lastErr = "GPU不可用"
            return null
        }
        // §19.238：父链不可见（visibility!=VISIBLE）仍回退；alpha<1 不再回退（系统渲染层会对整张 View 乘 alpha）
        if (!parentVisible(view)) {
            invisCnt.incrementAndGet()
            return null
        }

        // §19.237：裁剪量不再回退，按原生可见范围 clipRect 后照画；展开动画仍回退原生
        val rawClipTop = intOf(view, fClipTop, 0).coerceAtLeast(0)
        val rawClipBottom = intOf(view, fClipBottom, 0).coerceAtLeast(0)
        val clipTop = if (fullCard) 0 else rawClipTop
        val clipBottom = if (fullCard) 0 else rawClipBottom
        val expanding = boolOf(view, fExpanding, false)
        val drawableAlpha = intOf(view, fDrawableAlpha, 255)
        if (expanding) {
            expandingCnt.incrementAndGet()
            return null
        }
        // §19.238：mDrawableAlpha 按比例传给着色器（原生只把它乘给 mBackground）；几乎全透明时不画
        // dev-1153 §19.306：通知卡自绘底成立时 ignoreLowAlpha=true，详情回收瞬间 Flyme 把 mDrawableAlpha 压到
        // <8 的 ~0.5s 里也照常叠 AGSL 折射（否则只剩纯色底，半秒后才“恢复成玻璃”）；其他视图仍走原 alpha 门控。
        if (!ignoreLowAlpha && drawableAlpha < 8) {
            translucentCnt.incrementAndGet()
            return null
        }
        if (drawableAlpha >= 8) {
            synchronized(lowAlphaSince) { lowAlphaSince.remove(view) }
            synchronized(closeLowAlphaSince) { closeLowAlphaSince.remove(view) }
        }
        val glassAlpha = if (ignoreLowAlpha) 1f else (drawableAlpha / 255f).coerceIn(0f, 1f)
        // dev-1113 §19.266：收起态 ExpandableNotificationRow 仍是整行高（426），原生背景按
        // mActualHeight（收起 241 / 展开 426）画圆角卡；玻璃也按实际可见高度画，底边圆角和
        // 折射带才不会被系统裁成一条平线。磨砂模式忽略 clip 量，按 actualH 画整张卡。
        val rawActualH = actualHeightOf(view, h)
        val cardH = rawActualH.coerceIn(1, h)
        val visH = cardH - clipTop - clipBottom
        if (visH < 8) return null

        // §19.237：位置/尺寸变化不再回退——每帧按 getLocationOnScreen 重算偏移，玻璃跟着卡片走
        view.getLocationOnScreen(loc)
        val geom = ((loc[0].toLong() and 0xFFFF) shl 48) or
            ((loc[1].toLong() and 0xFFFF) shl 32) or
            ((w.toLong() and 0xFFFF) shl 16) or
            (cardH.toLong() and 0xFFFF)
        val moved = synchronized(lastGeom) {
            val prev = lastGeom[view]
            lastGeom[view] = geom
            prev != null && prev != geom
        }
        val cardRadius = radiusOf(view, w, cardH)
        val drawRadius = if (visH < cardRadius * 2f) visH / 2f else cardRadius
        val nowDiagCard = SystemClock.elapsedRealtime()
        if (nowDiagCard - lastCardInfoAt >= 500L) {
            lastCardInfoAt = nowDiagCard
            lastCardInfo = "${w}x${cardH}(视${h}) clip=${rawClipTop}/${rawClipBottom} " +
                "实高=${rawActualH} 绘=${if (fullCard) "整卡" else "裁"} r=${drawRadius.toInt()}"
        }

        return buildPlan(view, w, cardH, drawRadius, clipTop, clipBottom, moved, glassAlpha)
    }

    /** 按当前屏幕坐标/帧源/材质参数生成一次绘制计划（NBV 与 §19.249 媒体卡共用） */
    private fun buildPlan(
        view: View,
        w: Int,
        h: Int,
        drawRadius: Float,
        clipTop: Int,
        clipBottom: Int,
        moved: Boolean,
        glassAlpha: Float
    ): Plan? {
        val ctx = view.context ?: return null
        // 帧源：与胶囊同一份 GlassSnapshot / 同一套新鲜度门槛
        val stripOn = runCatching { GlassStyle.lowLatencyStripEnabled(ctx) }.getOrDefault(false)
        val wallOn = runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false)
        val frameSource = wallOn || stripOn
        // dev-1080 §19.246：通知中心与胶囊同源——只有低延迟实时条带启用（壁纸源关）时才用条带；
        // 壁纸源开时只用壁纸帧，不再混用背后的实时条带（§19.241 的优先条带口径已回退）
        val stripBmp = if (stripOn) GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() } else null
        val bitmapBmp = if (frameSource) GlassSnapshot.bitmap?.takeIf { GlassSnapshot.bitmapUsable() } else null
        val snapshot = stripBmp ?: bitmapBmp
        if (snapshot == null) {
            // dev-1090：壁纸源开却无帧时向 App 索要当前壁纸帧
            if (wallOn) GlassSnapshot.requestReshareIfNeeded(view.context)
            noFrame.incrementAndGet()
            return null
        }
        val srcBit = stripBmp ?: GlassSnapshot.sharp ?: snapshot
        val texScale = (if (stripBmp != null) GlassSnapshot.stripScale else GlassSnapshot.scale)
            .coerceAtLeast(0.0001f)
        val baseOx = if (stripBmp != null) GlassSnapshot.stripOriginX else GlassSnapshot.originX
        val baseOy = if (stripBmp != null) GlassSnapshot.stripOriginY else GlassSnapshot.originY
        val fullBand = stripBmp == null && GlassSnapshot.cleanFrame
        val frosted = runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val tint = runCatching {
            if (frosted) GlassStyle.liveTint(ctx) else GlassStyle.snapshotTint(ctx)
        }.getOrDefault(0)
        val gp = runCatching { GlassStyle.gpuParams(ctx) }
            .getOrDefault(GlassStyle.GpuParams(45, 145, 20, 0))
        val clarity = runCatching {
            if (GlassStyle.qyinOn(ctx)) GlassStyle.qyinClarity(ctx) / 100f else 0f
        }.getOrDefault(0f)
        val ripple = if (runCatching { GlassStyle.rippleOn(ctx) }.getOrDefault(false)) 1f else 0f
        view.getLocationOnScreen(loc)
        return Plan(
            bmp = srcBit,
            texScale = texScale,
            offsetX = (loc[0] - baseOx).toFloat(),
            offsetY = (loc[1] - baseOy).toFloat(),
            radius = drawRadius,
            tint = tint,
            fullBand = fullBand,
            clarity = clarity,
            gp = gp,
            density = view.resources.displayMetrics.density,
            w = w,
            h = h,
            clipTop = clipTop,
            clipBottom = clipBottom,
            moved = moved,
            alpha = glassAlpha,
            ripple = ripple
        )
    }

    private fun draw(view: View, canvas: Canvas, plan: Plan, edgeOnly: Boolean): Boolean {
        rect.set(0f, 0f, plan.w.toFloat(), plan.h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rect, plan.radius, plan.radius, Path.Direction.CW)
        val clipped = plan.clipTop > 0 || plan.clipBottom > 0
        val ok = try {
            if (clipped) {
                // §19.237：卡片被裁剪（滑动/挤压缩放）时按原生可见范围裁完再画
                canvas.save()
                canvas.clipRect(
                    0f, plan.clipTop.toFloat(),
                    plan.w.toFloat(), (plan.h - plan.clipBottom).toFloat()
                )
            }
            try {
                GlassGpu.draw(
                    canvas, rect, plan.radius, plan.bmp, plan.texScale,
                    plan.offsetX, plan.offsetY, plan.density, paint, clipPath,
                    edgeOnly = edgeOnly,
                    thickDp = plan.gp.thickDp,
                    ior = plan.gp.ior,
                    bandDp = plan.gp.band,
                    fres = plan.gp.fres,
                    fullBand = plan.fullBand,
                    disp = plan.gp.disp,
                    hard = plan.gp.hard,
                    alpha = plan.alpha,
                    tintColor = plan.tint,
                    clarity = plan.clarity,
                    ripple = plan.ripple
                )
            } finally {
                if (clipped) runCatching { canvas.restore() }
            }
        } catch (t: Throwable) {
            lastErr = t.javaClass.simpleName + ":" + (t.message ?: "")
            false
        }
        if (ok) {
            painted.incrementAndGet()
            if (plan.moved) movingFrames.incrementAndGet()
            lastMode = if (edgeOnly) "边缘带" else "整面"
            runCatching { GlassSnapshot.register(view) }
        } else {
            failed.incrementAndGet()
            if (lastErr.isBlank()) lastErr = GlassGpu.lastError.ifBlank { "draw=false" }
        }
        return ok
    }

    /**
     * dev-1112 §19.265：QS 磁贴/滑块在磨砂档的统一画法——
     * 中间取模糊快照（hostBlur 优先，其次已模糊的 GlassSnapshot.bitmap）铺满圆角区，
     * 叠同款 liveTint 染色，四周再叠 AGSL 只画边缘带（edgeOnly=true），与胶囊/通知卡磨砂层同风格。
     * 模糊帧不可用或绘制失败返回 false，由调用方回退现有整面 AGSL，保持原有兜底。
     */
    private fun drawFrostedFace(view: View, canvas: Canvas, plan: Plan): Boolean {
        val a = plan.alpha.coerceIn(0f, 1f)
        if (a < 0.004f) return false
        val dst = frostedDst
        dst.set(0f, 0f, plan.w.toFloat(), plan.h.toFloat())
        frostedClip.reset()
        frostedClip.addRoundRect(dst, plan.radius, plan.radius, Path.Direction.CW)
        val paintAlpha = (255f * a).toInt().coerceIn(0, 255)
        frostedPaint.alpha = paintAlpha
        frostedPaint.colorFilter = null
        var drewBlur = false
        try {
            canvas.save()
            try {
                if (plan.clipTop > 0 || plan.clipBottom > 0) {
                    canvas.clipRect(
                        0f, plan.clipTop.toFloat(),
                        plan.w.toFloat(), (plan.h - plan.clipBottom).toFloat()
                    )
                }
                canvas.clipPath(frostedClip)
                // 模糊中心层按自身屏幕坐标+保存帧原点定位，不沿用可能来自条带的 Plan.offset
                view.getLocationOnScreen(loc)
                val vox = (loc[0] - GlassSnapshot.originX).toFloat()
                val voy = (loc[1] - GlassSnapshot.originY).toFloat()
                if (!GlassSnapshot.hostBlurUsable()) {
                    runCatching { GlassSnapshot.ensureHostBlur(view.context) }
                }
                val hb = GlassSnapshot.hostBlurFrame()?.takeIf { GlassSnapshot.hostBlurUsable() }
                if (hb != null) {
                    drewBlur = GlassSnapshot.drawHostBlurFrame(
                        canvas, vox, voy, dst, frostedPaint
                    )
                }
                if (!drewBlur) {
                    val bm = GlassSnapshot.bitmap?.takeIf {
                        GlassSnapshot.bitmapUsable() && it !== GlassSnapshot.sharp
                    }
                    if (bm != null) {
                        val s = GlassSnapshot.scale.coerceAtLeast(0.0001f)
                        val sl = (vox * s).toInt().coerceIn(0, bm.width - 1)
                        val st = (voy * s).toInt().coerceIn(0, bm.height - 1)
                        val sr = ((vox + plan.w) * s).toInt().coerceIn(sl + 1, bm.width)
                        val sb = ((voy + plan.h) * s).toInt().coerceIn(st + 1, bm.height)
                        frostedSrc.set(sl, st, sr, sb)
                        canvas.drawBitmap(bm, frostedSrc, dst, frostedPaint)
                        drewBlur = true
                    }
                }
                if (drewBlur) {
                    val tint = plan.tint
                    val tintA = ((tint ushr 24) and 255) / 255f
                    val ta = (tintA * a * 255f).toInt().coerceIn(0, 255)
                    if (ta > 0) {
                        frostedTintPaint.color = (ta shl 24) or (tint and 0xFFFFFF)
                        canvas.drawRoundRect(dst, plan.radius, plan.radius, frostedTintPaint)
                    }
                }
            } finally {
                runCatching { canvas.restore() }
            }
        } catch (t: Throwable) {
            lastErr = "frosted:" + t.javaClass.simpleName
            drewBlur = false
        }
        if (!drewBlur) return false
        // 四周边缘带：与胶囊/通知同一个 GlassGpu、同一份 gpuParams、同一个 edgeOnly 公式
        rect.set(0f, 0f, plan.w.toFloat(), plan.h.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(rect, plan.radius, plan.radius, Path.Direction.CW)
        val clipped = plan.clipTop > 0 || plan.clipBottom > 0
        val ok = try {
            if (clipped) {
                canvas.save()
                canvas.clipRect(
                    0f, plan.clipTop.toFloat(),
                    plan.w.toFloat(), (plan.h - plan.clipBottom).toFloat()
                )
            }
            try {
                GlassGpu.draw(
                    canvas, rect, plan.radius, plan.bmp, plan.texScale,
                    plan.offsetX, plan.offsetY, plan.density, paint, clipPath,
                    edgeOnly = true,
                    thickDp = plan.gp.thickDp,
                    ior = plan.gp.ior,
                    bandDp = plan.gp.band,
                    fres = plan.gp.fres,
                    fullBand = plan.fullBand,
                    disp = plan.gp.disp,
                    hard = plan.gp.hard,
                    alpha = a,
                    tintColor = plan.tint,
                    clarity = plan.clarity,
                    ripple = plan.ripple
                )
            } finally {
                if (clipped) runCatching { canvas.restore() }
            }
        } catch (t: Throwable) {
            lastErr = t.javaClass.simpleName + ":" + (t.message ?: "")
            false
        }
        if (ok) {
            painted.incrementAndGet()
            if (plan.moved) movingFrames.incrementAndGet()
            lastMode = "磨砂"
            qsFrostedCnt.incrementAndGet()
            runCatching { GlassSnapshot.register(view) }
        } else {
            failed.incrementAndGet()
            if (lastErr.isBlank()) lastErr = GlassGpu.lastError.ifBlank { "draw=false" }
        }
        return ok
    }

    /**
     * §19.248：Flyme 左右滑通知卡用 translationX / offsetLeftAndRight 等渲染层位移，
     * NBV 的 onDraw 不会重调 → 玻璃按旧坐标整块平移。挂位移入口，命中已观察目标
     * 的自身/祖先时 invalidate，下一帧按新屏幕坐标重采样。
     * §19.249：媒体卡包装后的 View 也在同一份目标里，一起刷新。
     */
    private fun hookMoves(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        val cls = View::class.java
        fun hook(name: String, vararg params: Class<*>) {
            val m = runCatching { cls.getDeclaredMethod(name, *params) }.getOrNull() ?: return
            fn(m, { p -> onViewMoved(p.thisObject as? View) }, null)
            n++
        }
        runCatching {
            hook("setTranslationX", java.lang.Float.TYPE)
            hook("setTranslationY", java.lang.Float.TYPE)
            hook("offsetLeftAndRight", java.lang.Integer.TYPE)
            hook("offsetTopAndBottom", java.lang.Integer.TYPE)
        }
        Hooks.log("$TAG: moveHooks=$n")
        return n
    }

    private fun onViewMoved(mover: View?) {
        if (mover == null) return
        val qsAlive = qsShadeRootCached?.isShown == true &&
            (qsTileTargets.isNotEmpty() || qsDetailTargets.isNotEmpty() || qsSliderTargets.isNotEmpty())
        if (!hasTargets && !qsAlive) return
        val targets = ArrayList<View>(8)
        synchronized(observed) { targets.addAll(observed.keys) }
        synchronized(mediaWraps) { targets.addAll(mediaWraps.keys) }
        if (qsAlive) {
            targets.addAll(qsTileTargets)
            targets.addAll(qsDetailTargets)
            targets.addAll(qsSliderTargets)
        }
        for (t in targets) {
            var cur: View? = t
            var guard = 0
            while (cur != null && guard < 9) {
                if (cur === mover) {
                    runCatching { t.invalidate() }
                    break
                }
                cur = cur.parent as? View
                guard++
            }
        }
    }

    private fun scheduleMediaScan() {
        val root = shadeRoot ?: return
        val ctx = root.context ?: return
        if (!enabled(ctx)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastMediaScanQueuedAt < 250L) return
        lastMediaScanQueuedAt = now
        mainHandler.removeCallbacks(mediaScan)
        mainHandler.postDelayed(mediaScan, 320L)
    }

    /**
     * §19.249：Flyme 通知中心的「系统媒体卡片」（带进度条+播放列表/上一首/暂停/下一首/关闭的整宽白卡）
     * 不是 ExpandableNotificationRow + NotificationBackgroundView，而是 SystemUI 自己的媒体卡 View。
     * 这里不猜厂商类名：按「整宽卡片 + 进度条/媒体类名 + 不在 QS 区域」找候选，
     * 把它覆盖整卡大小的背景 Drawable 换成 [MediaGlassDrawable]，复用 NBV 同一套 AGSL 玻璃；
     * 找不到或没有背景 Drawable 就原样不动。
     */
    private fun scanMedia(root: View, force: Boolean = false) {
        val ctx = root.context ?: return
        if (!enabled(ctx)) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastMediaScanAt < 500L) return
        lastMediaScanAt = now
        mediaLastScanAt = now
        restoreBadMediaWraps()
        scanCnt.incrementAndGet()
        val dm = root.resources.displayMetrics
        val sw = root.width.takeIf { it > 0 } ?: dm.widthPixels
        val sh = root.height.takeIf { it > 0 } ?: dm.heightPixels
        val d = dm.density
        val minH = (96f * d).toInt()
        val maxH = (300f * d).toInt()
        val stack = ArrayList<Pair<View, Int>>()
        stack.add(root to 0)
        var nodes = 0
        var found = ""
        val geoHit = StringBuilder()
        while (stack.isNotEmpty() && nodes < 1800) {
            val (v, depth) = stack.removeAt(stack.size - 1)
            nodes++
            if (v.visibility != View.VISIBLE) continue
            val w = v.width
            val h = v.height
            if (w >= sw * 0.78f && w <= sw * 0.99f && h >= minH && h <= maxH &&
                !(nbvCls?.isInstance(v) ?: false) && !isInQs(v) && !isInNotificationRow(v)
            ) {
                v.getLocationOnScreen(loc)
                val yy = loc[1]
                if (yy >= sh * 0.20f && yy <= sh * 0.85f) {
                    val cn = v.javaClass.simpleName
                    val rn = resName(v)
                    if (geoHit.length < 140) geoHit.append(cn).append(':').append(rn).append(' ')
                    if (mediaNamed(v, cn, rn) || containsSeek(v)) {
                        if (mediaCandInfo.isBlank()) mediaCandInfo = describeView(v)
                        // dev-1101：媒体卡处于空态（没有任何可见文字/图片）时不要包成空玻璃壳
                        if (!mediaHasContent(v)) {
                            if (found.isEmpty()) found = "空:$cn"
                        } else {
                            runCatching { hookMediaDraw(v.javaClass) }
                            val bg = findBgView(v)
                            if (bg != null) {
                                // dev-1092：整卡内所有大面积背景（主背景 + 内层白盒）一起包
                                val bgs = collectMediaBgViews(v, bg)
                                for (b in bgs) runCatching { wrapMediaView(b, v) }
                                mediaContentOk = true
                                mediaKidsInfo = candidateKids(v)
                                if (found.isEmpty() || !found.startsWith("无背景") && !found.startsWith("空:")) found = cn
                            } else if (found.isEmpty()) {
                                found = "无背景:$cn"
                            }
                        }
                    }
                }
            }
            if (depth < 30 && v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View && c.visibility == View.VISIBLE) stack.add(c to depth + 1)
                }
            }
        }
        if (found.isNotEmpty()) mediaInfo = found
        else if (geoHit.isNotEmpty()) mediaInfo = "未配:${geoHit.toString().take(140)}"
        else mediaInfo = "无候选"
        Hooks.log("$TAG: media scan nodes=$nodes info=$mediaInfo")
        runCatching { probeQs(root, sw, sh, force) }
        if (found.isNotEmpty()) {
            // dev-1091：看护循环常驻（通知面板在屏期间），不再限制在抬手后 15 秒
            mainHandler.removeCallbacks(mediaWatch)
            mainHandler.postDelayed(mediaWatch, 320L)
        }
    }

    /** dev-1113 §19.266：通知行内部（含可展开/分组的 Guts View）绝不当作系统媒体卡包玻璃 */
    private fun isInNotificationRow(v: View): Boolean {
        var cur: View? = v
        var guard = 0
        while (cur != null && guard < 14) {
            val node: View = cur
            val cn = node.javaClass.simpleName
            if (cn.contains("ExpandableNotificationRow") || cn.contains("NotificationBackgroundView")) return true
            val rn = runCatching { resName(node) }.getOrDefault("")
            if (rn.contains("expandableNotificationRow")) return true
            cur = node.parent as? View
            guard++
        }
        return false
    }

    /** 清掉历史上误包在通知行内的媒体玻璃背景/插入层，恢复原背景，避免展开/收起继续出现叠层 */
    private fun restoreBadMediaWraps() {
        if (synchronized(mediaWraps) { mediaWraps.isEmpty() } &&
            synchronized(mediaLayers) { mediaLayers.isEmpty() }
        ) return
        val entries = synchronized(mediaWraps) { mediaWraps.entries.map { it.key to it.value } }
        var changed = false
        for ((v, d) in entries) {
            val bad = isInNotificationRow(v) || (d.candidateRef?.let { isInNotificationRow(it) } == true)
            if (!bad) continue
            changed = true
            runCatching { if (v.background === d) v.background = d.orig }
            runCatching { v.invalidate() }
            synchronized(mediaWraps) { mediaWraps.remove(v) }
            mediaTargets.removeAll { it.bg === v }
            val cand = d.candidateRef
            if (cand != null) {
                val layer = synchronized(mediaLayers) { mediaLayers.remove(cand) }
                if (layer != null) runCatching { (cand as? ViewGroup)?.removeView(layer) }
                mediaTargets.removeAll { it.candidate === cand }
            }
        }
        val layers = synchronized(mediaLayers) { mediaLayers.entries.map { it.key to it.value } }
        for ((parent, layer) in layers) {
            if (!isInNotificationRow(parent)) continue
            changed = true
            runCatching { (parent as? ViewGroup)?.removeView(layer) }
            synchronized(mediaLayers) { mediaLayers.remove(parent) }
            mediaTargets.removeAll { it.candidate === parent }
        }
        if (changed) {
            if (mediaTargets.isEmpty()) {
                mediaTargetBg = null
                mediaTargetCand = null
            } else if (mediaTargets.none { it.bg === mediaTargetBg }) {
                mediaTargetBg = mediaTargets[0].bg
                mediaTargetCand = mediaTargets[0].candidate
            }
            mediaContentOk = mediaTargets.isNotEmpty()
            updateHasTargets()
        }
    }

    /** dev-1092：把所有目标背景保持在玻璃包装上；系统改回白底/原生模糊时立即重包 */
    private fun ensureMediaTarget() {
        restoreBadMediaWraps()
        if (mediaTargets.isNotEmpty()) {
            mediaTargets.removeAll { !it.bg.isAttachedToWindow || !it.candidate.isAttachedToWindow }
            if (mediaTargets.isEmpty()) {
                mediaTargetBg = null
                mediaTargetCand = null
            } else if (mediaTargets.none { it.bg === mediaTargetBg }) {
                mediaTargetBg = mediaTargets[0].bg
                mediaTargetCand = mediaTargets[0].candidate
            }
        }
        val list = ArrayList<MediaTarget>()
        if (mediaTargets.isNotEmpty()) list.addAll(mediaTargets)
        if (list.isEmpty()) {
            val bg = mediaTargetBg ?: return
            val cand = mediaTargetCand ?: return
            list.add(MediaTarget(cand, bg))
        }
        for (t in list) ensureOneTarget(t)
    }

    private fun ensureOneTarget(t: MediaTarget) {
        val bg = t.bg
        val cand = t.candidate
        if (!bg.isAttachedToWindow || !cand.isAttachedToWindow || !cand.isShown) return
        val ctx = bg.context ?: return
        if (!enabled(ctx)) return
        val cur = bg.background
        val ours = synchronized(mediaWraps) { mediaWraps[bg] }
        if (!mediaContentOk) {
            // dev-1101：媒体卡空态（无文字/图片）→ 撤掉玻璃包装，恢复原底，避免出现空玻璃壳
            if (ours != null && cur === ours) {
                runCatching { bg.background = ours.orig }
                runCatching { bg.invalidate() }
            }
            if (ours != null) synchronized(mediaWraps) { mediaWraps.remove(bg) }
            return
        }
        if (ours != null && cur === ours) return
        if (cur is MediaGlassDrawable) {
            cur.candidateRef = cand
            synchronized(mediaWraps) { mediaWraps[bg] = cur }
            return
        }
        val orig = cur ?: transparentForLayer
        val d = MediaGlassDrawable(bg, orig, cand)
        val ok = runCatching { bg.background = d }.isSuccess
        if (!ok) return
        synchronized(mediaWraps) { mediaWraps[bg] = d }
        val n = mediaRewrapCnt + 1
        mediaRewrapCnt = n
        runCatching { bg.invalidate() }
        if (n <= 3 || n % 8 == 0) {
            Hooks.log("$TAG: media rewrap #$n bg=${bg.javaClass.simpleName} orig=${orig.javaClass.simpleName}")
        }
    }

    private fun scheduleMediaRewrap() {
        if (rewrapPosted) return
        rewrapPosted = true
        mainHandler.post(mediaRewrapPost)
    }

    private fun attachMediaPreDraw(v: View) {
        if (preDrawView === v) return
        detachMediaPreDraw()
        runCatching {
            v.viewTreeObserver.addOnPreDrawListener(mediaPreDraw)
            preDrawView = v
        }
    }

    private fun detachMediaPreDraw() {
        val old = preDrawView ?: return
        preDrawView = null
        runCatching {
            if (old.viewTreeObserver.isAlive) old.viewTreeObserver.removeOnPreDrawListener(mediaPreDraw)
        }
    }

    private fun resName(v: View): String =
        runCatching {
            if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else ""
        }.getOrDefault("")

    private fun looksMedia(s: String): Boolean {
        val l = s.lowercase()
        return l.contains("media") || l.contains("music") || l.contains("player") ||
            l.contains("audio") || l.contains("lyric")
    }

    private fun mediaNamed(v: View, cn: String, rn: String): Boolean {
        if (looksMedia(cn) || looksMedia(rn)) return true
        var p: ViewParent? = v.parent
        var guard = 0
        while (p != null && guard < 8) {
            if (p is View && (looksMedia(p.javaClass.simpleName) || looksMedia(resName(p)))) return true
            p = p.parent
            guard++
        }
        return false
    }

    /**
     * dev-1093/1094 §19.251 + dev-1096 §19.252：QS 层级探针与全展开透明化。
     * - 探针只读部分记录 MzQSContainerImpl 子树与 shade 外层背景容器；
     * - 全展开（QS 根高度 ≥ 屏幕 80%）时：mz_background_container alpha→0 去掉系统模糊灰底，
     *   磁贴/亮度/音量卡片背景换成透明 ColorDrawable；内容、点击、布局、动画都不动；
     * - 收起到通知中心/关闭时恢复原状；每帧 preDraw + 看护保持，防系统动画改回。
     */
    /**
     * dev-1101：QS 白底卡片玻璃化（只在全展开时生效）。
     * - 从 shade 整棵树里找 QS 面板内的节点（不依赖单个 MzQSContainerImpl 的高度/实例）；
     * - 识别方块磁贴/PagedUnifiedTileLayout 是否在屏（>=15% 可见）作为展开锚点；
     * - 收集 QS 内浅色背景卡片，展开时包成 MediaGlassDrawable，收起/关闭恢复。
     */
    private fun probeQs(root: View, sw: Int, sh: Int, force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastQsProbeAt < 400L) return
        lastQsProbeAt = now
        fun locY(v: View): Int {
            val p = IntArray(2)
            runCatching { v.getLocationOnScreen(p) }
            return p[1]
        }
        fun isQsClass(cn: String, rn: String): Boolean {
            if (cn == "NotificationsQuickSettingsContainer") return false
            return cn.contains("MzQSContainerImpl") || cn.contains("MzQSPanel") || cn.contains("MzQQSPanel") ||
                cn == "QSPanel" || cn.contains("QSContainerImpl") ||
                rn.startsWith("mz_quick_settings") || rn == "qs_frame" || rn == "mz_qs_root" ||
                rn.startsWith("mz_qs_")
        }
        var qsRoot: View? = null
        var qsScore = -1
        var scanShadeRoot: View? = null
        val layers = ArrayList<String>()
        val sliderNodes = ArrayList<View>()
        val seenTiles = ArrayList<View>()
        // dev-1118 §19.271：整棵 shade 树里的详情/过渡卡片候选（不要求 inQs；浮层与形变容器都要收）
        val detailRaw = ArrayList<View>()
        val recentTouch = now - lastShadeTouchAt < 3200L
        var gridAnchor: View? = null
        var gridBest = 0f
        val q = ArrayDeque<Triple<View, Int, Boolean>>()
        q.add(Triple(root, 0, false))
        var n = 0
        var wrote = 0
        while (q.isNotEmpty() && n < 9000) {
            val (v, dep, inQsParent) = q.removeFirst()
            n++
            val cn = v.javaClass.simpleName
            val rn = resName(v)
            if (cn.contains("NotificationShadeWindowView")) scanShadeRoot = v
            val ownQs = isQsClass(cn, rn)
            val inQs = inQsParent || ownQs
            maybeAddDetailCandidate(v, dep, sw, sh, recentTouch, detailRaw)
            if (v.visibility == View.VISIBLE && inQs) {
                val w = v.width
                val h = v.height
                if (w > 0 && h > 0 && w > sw / 2 && ownQs) {
                    var sc = h + dep
                    if (cn.contains("MzQSContainerImpl")) sc += 60
                    else if (cn.contains("MzQSPanel")) sc += 30
                    if (sc > qsScore) { qsScore = sc; qsRoot = v }
                }
                val lcn = cn.lowercase()
                val lrn = rn.lowercase()
                val isTileAnchor = cn.contains("SquareQSTileView") || cn.contains("UnifiedTileLayout") ||
                    cn.contains("UnifiedQSTileView") || cn.contains("PagedUnifiedTileLayout") ||
                    lrn.contains("qs_square_tile") || lrn.contains("paged_unified_tile")
                if (isTileAnchor && v.isShown) {
                    val frac = visibleFraction(v)
                    if (frac > 0.15f && frac > gridBest) { gridBest = frac; gridAnchor = v }
                }
                val sliderNode = lcn.contains("bright") || lcn.contains("volume") || lcn.contains("slider") ||
                    lrn.contains("brightness") || lrn.contains("volume") || lrn.contains("slider")
                val containerLike = cn.contains("Container") || cn.contains("Panel") ||
                    rn.contains("container") || rn.endsWith("_root") || rn.endsWith("_frame") ||
                    rn == "mz_background_container" || rn.startsWith("mz_quick_settings")
                val bg = v.background
                val bgShow = bg != null && bgVisible(bg)
                val area = w.toLong() * h.toLong()
                // dev-1108：折叠 QS 里亮度/音量条外层包裹容器（slider_wrapper/BrightnessSliderView 等）
                // 带浅色/渐变底，不能当卡片包玻璃，否则两条带下面会多出一整块背景板；滑块本体由 slider 钩子处理
                val sliderWrapper = lcn.contains("slider") || lrn.contains("slider") ||
                    lcn.contains("bright") || lcn.contains("volume") ||
                    lrn.contains("bright") || lrn.contains("volume")
                if (bgShow && !containerLike && !sliderWrapper && w >= 80 && h >= 60 &&
                    area <= sw.toLong() * sh.toLong() * 24L / 100L
                ) {
                    if (seenTiles.none { it === v }) seenTiles.add(v)
                }
                if (sliderNode && w >= 100 && h >= 60) {
                    // dev-1107：紧凑 QS（MzQQSPanel）里的滑块可能是别的自定义叶子 View 类，
                    // 不再要求类名含 ToggleSeekBar/SeekBar——名称命中 slider/bright/volume 的叶子也收
                    val leafBar = v !is ViewGroup &&
                        (cn.contains("ToggleSeekBar") || cn.contains("SeekBar") ||
                            lcn.contains("slider") || lcn.contains("seek") || lcn.contains("toggle") ||
                            lrn.contains("slider") || lrn.contains("seek") || lrn.contains("bright") || lrn.contains("volume"))
                    if ((cn.contains("ToggleSeekBar") || cn.contains("SeekBar") || leafBar) &&
                        sliderNodes.size < 12 && sliderNodes.none { it === v }
                    ) {
                        sliderNodes.add(v)
                        runCatching { hookSliderDraw(v.javaClass) }
                    }
                }
                if ((bgShow || sliderNode) && w > 0 && h > 0 && wrote < 7) {
                    layers.add(
                        "${if (dep > 9) "" else dep}${cn}:${rn.ifBlank { "-" }} ${w}x${h}@${locY(v)} " +
                            "bg=${bgDesc(bg)}" + (if (sliderNode) "~" else "")
                    )
                    wrote++
                }
            }
            if (dep < 44 && v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(Triple(c, dep + 1, inQs))
                }
            }
        }
        // dev-1119 §19.272：蓝牙/无线详情页在 SystemUI 里可能是独立窗口（不在 NotificationShade 子树），
        // 从 WindowManagerGlobal.mViews 补扫其它 SystemUI 窗口根，只收详情卡片候选，不动 QS 目标扫描
        var detailWinN = 0
        val detailWinDesc = StringBuilder()
        val extraDetailIds = HashSet<Int>()
        for ((wr, wrTy) in systemUiWindowInfos()) {
            if (wr === root || !wr.isAttachedToWindow || !wr.isShown || wr.visibility != View.VISIBLE) continue
            if (wr.width < sw * 0.55f || wr.height < sh * 0.20f) continue
            // dev-1128：ty2038 SwipeFrame 是气泡胶囊宿主面板窗，不是系统详情卡，不能被当作详情目标
            if (wrTy == 2038 || wr.javaClass.simpleName.contains("SwipeFrame")) continue
            detailWinN++
            if (detailWinDesc.length < 150) {
                detailWinDesc.append(wr.javaClass.simpleName).append('#').append(wrTy).append(' ')
                    .append(wr.width).append('x').append(wr.height).append(';')
            }
            val before = detailRaw.size
            val wq = ArrayDeque<Pair<View, Int>>()
            wq.add(wr to 0)
            var wn = 0
            while (wq.isNotEmpty() && wn < 3200 && detailRaw.size < 64) {
                val (wv, wd) = wq.removeFirst()
                wn++
                val prev = detailRaw.size
                maybeAddDetailCandidate(wv, wd, sw, sh, recentTouch, detailRaw)
                if (detailRaw.size > prev) extraDetailIds.add(System.identityHashCode(detailRaw[detailRaw.size - 1]))
                if (wd < 26 && wv is ViewGroup) {
                    val lim = minOf(wv.childCount, 48)
                    for (i in 0 until lim) {
                        val c = wv.getChildAt(i)
                        if (c is View) wq.add(c to (wd + 1))
                    }
                }
            }
            if (detailRaw.size > before) { /* scanned detail window candidates */ }
        }
        if (detailWinN > 0 || detailRaw.isNotEmpty()) {
            lastDetailScanInfo = ("根=${root.javaClass.simpleName}/${root.width}x${root.height} 窗$detailWinN[${detailWinDesc}] 候${detailRaw.size}").take(200)
        }
        // dev-1120 §19.273：补扫的是独立详情窗（既没有 NotificationShadeWindowView 也没有 QS 容器）时，
// 不能把通知栏的 QS 根/磁贴目标清掉还原，否则动画切回来原磁贴会变回白底/透明
        val detailOnlyScan = qsRoot == null && scanShadeRoot == null
        val attachedShade = systemUiWindowRoots().firstOrNull {
            it.javaClass.name.contains("NotificationShadeWindowView") && it.isAttachedToWindow
        }
        // dev-1121：优先当前 attached 的 NotificationShadeWindowView，旧缓存根被摘掉时不再沿用
        val shRoot = attachedShade
            ?: shadeRoot?.takeIf { it.isAttachedToWindow }
            ?: qsShadeRootCached?.takeIf { it.isAttachedToWindow }
            ?: root
        val top = qsRoot ?: qsRootCached?.takeIf { it.isAttachedToWindow } ?: shRoot
        if (!detailOnlyScan) qsRootCached = top
        qsShadeRootCached = shRoot
        if (shRoot.javaClass.name.contains("NotificationShadeWindowView")) shadeRoot = shRoot
        qsGridAnchor = gridAnchor
        attachQsPreDraw(shRoot)
        // dev-1108：任何滑块或其祖先容器都不作为卡片玻璃目标（只保留真正的磁贴/媒体格）
        val cardCandidates = seenTiles.filter { tv ->
            val tileLike = tv.javaClass.simpleName.contains("QSTile") ||
                tv.javaClass.simpleName.contains("QsMedia") || tv.javaClass.simpleName.contains("DeviceCenter")
            tileLike || sliderNodes.none { sv -> sv === tv || isDescendantOf(sv, tv) }
        }
        val freshTiles = selectQsCards(cardCandidates)
        val mergedTiles = ArrayList<View>(freshTiles)
        if (!detailOnlyScan || qsTileTargets.isEmpty()) {
            if (!detailOnlyScan) {
                // 详情形变期间原 QS 磁贴可能暂时从树里摘掉或不可见：仍 attached 的旧目标先保留，避免还原白底
                for (old in qsTileTargets) {
                    if (mergedTiles.any { it === old }) continue
                    if (!old.isAttachedToWindow || old.visibility != View.VISIBLE) continue
                    if (mergedTiles.size >= 80) break
                    mergedTiles.add(old)
                }
            }
            qsTileTargets.clear()
            qsTileTargets.addAll(mergedTiles)
        }
        // 之前误包的旧目标（如 slider_wrapper）从新目标移除后立即还原原底
        if (!detailOnlyScan || qsTileTargets.isEmpty()) {
            runCatching {
                val it = qsTileSaved.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (qsTileTargets.none { it === e.key }) {
                        if (e.key.background is MediaGlassDrawable) {
                            runCatching { e.key.background = e.value ?: android.graphics.drawable.ColorDrawable(0) }
                            runCatching { e.key.invalidate() }
                        }
                        it.remove()
                    }
                }
            }
        }
        // dev-1118 §19.271：长按蓝牙/无线后的详情卡片 + 形变中间层；与普通 QS 磁贴分开记账
        val detailFresh = selectQsDetailTargets(detailRaw, sw, sh, extraDetailIds)
        // 过渡动画里文字可能晚一两帧才挂上、或形变尺寸暂时掉出大卡片门槛；
        // 旧目标只要仍在屏就不丢，避免中间漏扫一拍把已套好的玻璃还原成白底
        val detailPicks = ArrayList<DetailPick>(detailFresh)
        for (old in qsDetailTargets) {
            if (detailPicks.any { it.bg === old }) continue
            if (!old.isAttachedToWindow || !old.isShown || old.visibility != View.VISIBLE || old.alpha <= 0.01f) continue
            if (visibleFraction(old) < 0.01f) continue
            if (detailPicks.any { isDescendantOf(old, it.bg) || isDescendantOf(it.bg, old) }) continue
            if (detailPicks.size >= 4) break
            detailPicks.add(
                DetailPick(
                    old, qsDetailKindOf[old] ?: "详情",
                    "续:${old.javaClass.simpleName}:${resName(old).ifBlank { "-" }} ${old.width}x${old.height}"
                )
            )
        }
        qsDetailTargets.clear()
        qsDetailKindOf.clear()
        for (dp in detailPicks) {
            qsDetailTargets.add(dp.bg)
            qsDetailKindOf[dp.bg] = dp.kind
        }
        runCatching {
            val it = qsDetailSaved.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (qsDetailTargets.none { it === e.key }) {
                    removeDetailLayer(e.key)
                    if (e.key.background is MediaGlassDrawable) {
                        runCatching { e.key.background = e.value ?: android.graphics.drawable.ColorDrawable(0) }
                        runCatching { e.key.invalidate() }
                    }
                    it.remove()
                }
            }
        }
        val probeBase = buildDetailProbeInfo(detailPicks, detailRaw) +
            (if (detailWinN > 0) " 扫窗$detailWinN[${detailWinDesc.toString().take(110)}]" else "")
        qsDetailProbeInfo = probeBase.take(420)
        if (detailPicks.isNotEmpty()) {
            lastDetailHitInfo = probeBase.take(240)
            lastDetailStructInfo = buildDetailStruct(detailPicks[0].bg)
        }
        val oldSliders = ArrayList(qsSliderTargets)
        qsSliderTargets.clear()
        qsSliderTargets.addAll(sliderNodes)
        for (sv in oldSliders) {
            if (qsSliderTargets.none { it === sv }) {
                restoreSliderLayersFor(sv)
                sliderActiveDraw.remove(sv)
            }
        }
        for (sv in sliderNodes) {
            if (oldSliders.none { it === sv }) runCatching { sv.invalidate() }
        }
        updateHasTargets()
        val pick = ArrayList<String>()
        val pickKeys = HashSet<String>()
        for (tv in qsTileTargets) {
            if (pick.size >= 6) break
            val bgNow = tv.background
            val key = "${tv.javaClass.simpleName}:${bgNow?.javaClass?.simpleName ?: "null"}"
            if (!pickKeys.add(key)) continue
            val rc = bgNow?.let { allColorsOf(it).take(3) } ?: emptyList()
            pick.add(key + "=" + (if (rc.isEmpty()) "?" else rc.joinToString(",") { "#${Integer.toHexString(it)}" }))
        }
        val sliderFields = ArrayList<String>()
        for (sv in sliderNodes) {
            if (sliderFields.size >= 2) break
            runCatching { sliderFields.add(dumpSliderFields(sv)) }
        }
        val sb = StringBuilder()
        sb.append("根=${top.javaClass.simpleName}:${resName(top).ifBlank { "-" }} ${top.width}x${top.height}@${locY(top)}")
            .append(" 格=").append(if (gridAnchor != null) "有" else "无")
            .append(" 展=").append(if (qsExpandedCached) "是" else "否")
            .append(" 块=").append(qsTileTargets.size)
            .append(" 透=").append(if (qsApplied) "开" else "关")
            .append(" 过=").append(qsApplyCnt)
            .append(" 节=").append(n)
        if (pick.isNotEmpty()) sb.append(" 选[").append(pick.joinToString("；").take(190)).append("]")
        if (sliderFields.isNotEmpty()) sb.append(" 滑[").append(sliderFields.joinToString("+").take(190)).append("]")
        if (layers.isNotEmpty()) sb.append(" 层[").append(layers.joinToString("；").take(180)).append("]")
        qsProbeInfo = sb.toString().take(900)
        Hooks.log("$TAG: qs probe $qsProbeInfo")
        enforceQsState(forceRescan = true)
    }

    /** 可见比例：View 被父链裁剪后真正在屏幕上的面积占比（0..1） */
    private fun visibleFraction(v: View): Float {
        val w = v.width
        val h = v.height
        if (w <= 0 || h <= 0) return 0f
        val r = android.graphics.Rect()
        val ok = runCatching { v.getGlobalVisibleRect(r) }.getOrDefault(false)
        if (!ok) return 0f
        return (r.width().toFloat() * r.height()) / (w.toFloat() * h)
    }

    private fun isDescendantOf(v: View, ancestor: View): Boolean {
        var p: ViewParent? = v.parent
        var guard = 0
        while (p != null && guard < 40) {
            if (p === ancestor) return true
            p = p.parent
            guard++
        }
        return false
    }

    private fun attachQsPreDraw(v: View) {
        if (qsPreDrawView === v) return
        detachQsPreDraw()
        runCatching {
            v.viewTreeObserver.addOnPreDrawListener(qsPreDraw)
            qsPreDrawView = v
            qsNeedProbe = true
        }
    }

    private fun detachQsPreDraw() {
        val old = qsPreDrawView ?: return
        qsPreDrawView = null
        runCatching {
            if (old.viewTreeObserver.isAlive) old.viewTreeObserver.removeOnPreDrawListener(qsPreDraw)
        }
    }

    private fun scheduleQsRescan(delayMs: Long = 550L) {
        if (qsRescanPosted) return
        qsRescanPosted = true
        mainHandler.removeCallbacks(qsRescanRunnable)
        mainHandler.postDelayed(qsRescanRunnable, delayMs)
    }

    /** dev-1101：每帧检查 QS 是否全展开（方块磁贴在屏或 QS 根占满屏）；展开套卡片玻璃，收起恢复 */
    private fun enforceQsState(forceRescan: Boolean = false) {
        val root0 = qsShadeRootCached ?: return
        var root = root0
        if (!root.isAttachedToWindow) {
            // dev-1119/1120：详情面板在独立窗口时，原通知栏根可能已摘掉；详情还在就改挂详情窗口根继续维护。
            // 详情关闭返回时优先切回新挂上的 NotificationShadeWindowView，不能直接 clear 把 QS 磁贴还原成白底
            val dt = qsDetailTargets.firstOrNull {
                it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && it.alpha > 0.01f
            }
            val shadeNow = systemUiWindowRoots().firstOrNull {
                it.javaClass.name.contains("NotificationShadeWindowView") && it.isAttachedToWindow
            }
            val nr = (if (dt != null) rootOf(dt).takeIf { it.isAttachedToWindow } else null)
                ?: shadeNow?.takeIf { it.isShown }
                ?: qsRootCached?.takeIf { it.isAttachedToWindow }
                ?: shadeNow
                ?: systemUiWindowRoots().firstOrNull { it.isAttachedToWindow && it.isShown }
            if (nr == null) {
                clearAllQsState()
                return
            }
            root = nr
            qsShadeRootCached = nr
            attachQsPreDraw(nr)
        }
        val detailAttached = qsDetailTargets.any {
            it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && it.alpha > 0.01f
        }
        // dev-1121：详情关闭后的第一帧就要补扫 QS 磁贴（系统可能在形变期间换了 View 实例）
        if (detailWasActive && !detailAttached) qsNeedProbe = true
        detailWasActive = detailAttached
        var q = qsRootCached
        if (q == null || !q.isAttachedToWindow) {
            // dev-1118 §19.271：详情浮层显示时 QS 根可能被系统换掉/摘掉；只要详情卡片还在，
            // 就继续用 shade 根维持玻璃，不能把详情目标一起还原。dev-1120：详情关闭后 q 仍指向旧详情根时，
            // 只要新 shade 根在屏就切回去继续套，不要 clearAllQsState 还原 QS 磁贴
            if (!detailAttached && !(root.isAttachedToWindow && root.isShown)) {
                clearAllQsState()
                return
            }
            q = root
        }
        val ctx = q.context ?: return
        if (!enabled(ctx)) {
            if (qsApplied || qsTileSaved.isNotEmpty() || qsDetailSaved.isNotEmpty() ||
                qsDetailLayers.isNotEmpty() || sliderSaved.isNotEmpty() || sliderActiveDraw.isNotEmpty()
            ) {
                restoreQsTrans()
            }
            qsVisibleCached = false
            return
        }
        val sh = root.height.takeIf { it > 0 } ?: root.resources.displayMetrics.heightPixels
        val gridAlive = qsGridAnchor?.let {
            it.isAttachedToWindow && it.isShown && visibleFraction(it) > 0.15f
        } == true
        val tall = q.isShown && q.visibility == View.VISIBLE && q.height >= sh * 0.80f
        val expanded = gridAlive || tall
        qsExpandedCached = expanded
        // dev-1103：通知中心顶部紧凑 QS 实际用的是 MzQQSPanel（可能是 MzQSContainerImpl 的兄弟节点），
        // 只判断 qsRoot 是否可见会把紧凑态漏掉；改为「QS 卡片候选里有任一在屏」也算 QS 可见。
        val anyTargetVisible = qsTileTargets.any {
            it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && visibleFraction(it) > 0.02f
        } || detailAttached
        val rootVisible = q.isShown && q.visibility == View.VISIBLE && q.height >= sh * 0.12f &&
            visibleFraction(q) > 0.05f
        val qsVisible = rootVisible || anyTargetVisible
        if (qsVisible) {
            val becameVisible = !qsVisibleCached
            val now = SystemClock.uptimeMillis()
            val rootFresh = qsRootCached == null || !qsRootCached!!.isAttachedToWindow
            val staleTiles = qsTileTargets.none {
                it.isAttachedToWindow && it.isShown && visibleFraction(it) > 0.02f
            }
            // dev-1121：展开/根切换/详情返回的第一帧同步补扫一次，赶在本帧绘制前把新磁贴实例套上玻璃；
            // 节流 120ms，防止尚未扫到候选时每帧全树扫描
            if ((qsNeedProbe || becameVisible || rootFresh || (staleTiles && !detailAttached)) &&
                now - lastImmediateProbeAt >= 120L
            ) {
                qsNeedProbe = false
                lastImmediateProbeAt = now
                runCatching { probeQsNow() }
            }
            qsVisibleCached = true
            applyQsTrans()
            // dev-1110：只在隐藏→可见这一帧补一次 invalidate；不再每帧 preDraw 重绘所有滑块（之前会形成常驻重绘循环）
            if (becameVisible) {
                for (sv in qsSliderTargets) runCatching { sv.invalidate() }
                for (dv in qsDetailTargets) runCatching { dv.invalidate() }
            }
            val recent = now - lastShadeTouchAt < 3000L
            // dev-1118 §19.271：触摸/长按窗口内加快全树重扫，及时接住形变中间层，不让白底停留超过一拍
            val minGap = if (recent) 180L else 700L
            if (!forceRescan && now - lastQsProbeAt >= minGap) {
                scheduleQsRescan(if (recent) 130L else 550L)
            }
        } else {
            qsVisibleCached = false
            qsNeedProbe = false
            if (qsApplied || qsTileSaved.isNotEmpty() || qsDetailSaved.isNotEmpty() ||
                sliderSaved.isNotEmpty() || sliderActiveDraw.isNotEmpty()
            ) {
                restoreQsTrans()
            }
        }
    }

    private fun clearAllQsState() {
        // dev-1110：QS 根被系统销毁/换新时也要还原并松手，避免旧 View/Drawable 被强引用泄漏
        if (qsApplied || qsTileSaved.isNotEmpty() || qsDetailSaved.isNotEmpty() ||
            qsDetailLayers.isNotEmpty() || sliderSaved.isNotEmpty() || sliderActiveDraw.isNotEmpty()
        ) {
            restoreQsTrans()
        }
        qsTileTargets.clear()
        qsDetailTargets.clear()
        qsDetailKindOf.clear()
        qsSliderTargets.clear()
        qsRootCached = null
        qsShadeRootCached = null
        qsGridAnchor = null
        qsVisibleCached = false
        detailWasActive = false
        qsNeedProbe = true
        detachQsPreDraw()
        mainHandler.removeCallbacks(detailWatch)
        detailWatchPosted = false
        mainHandler.removeCallbacks(qsRescanRunnable)
        qsRescanPosted = false
        updateHasTargets()
    }

    /** dev-1120 §19.273：给 FrameLayout 类详情卡片顶部插一层玻璃子 View（index 0）
     *  位于卡片背景/onDraw 白底之上、列表与文字子 View 之下，避免玻璃被原生白底盖住 */
    private fun ensureDetailLayer(host: View): Boolean {
        val isCl = host.javaClass.simpleName.contains("ConstraintLayout")
        if (host !is android.widget.FrameLayout && !isCl) return false
        val old = qsDetailLayers[host]
        val hostTraceId = System.identityHashCode(host)
        val firstHostTrace = traceHosts.add(hostTraceId)
        if (old != null) {
            if (old.parent === host) return true
            removeDetailLayer(host)
        }
        if (host.width < 80 || host.height < 40) {
            if (firstHostTrace) traceAnim("ensureSmall ${viewTraceId(host)} ${host.width}x${host.height}")
            return false
        }
        if (firstHostTrace) traceAnim("ensure ${viewTraceId(host)} ${host.width}x${host.height}")
        val ctx = host.context ?: return false
        val layer = MediaGlassLayerView(ctx)
        layer.detailRole = true
        val lp: android.view.ViewGroup.LayoutParams = if (host is android.widget.FrameLayout) {
            val flp = android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT
            )
            flp.setMargins(-host.paddingLeft, -host.paddingTop, -host.paddingRight, -host.paddingBottom)
            flp
        } else {
            // dev-1125：ConstraintLayout 卡片根（root_tile_dialog）：建原生 LayoutParams 并四边钉到父容器
            val clp = runCatching {
                val m = android.view.ViewGroup::class.java.getDeclaredMethod(
                    "generateLayoutParams", android.view.ViewGroup.LayoutParams::class.java
                )
                m.isAccessible = true
                m.invoke(
                    host,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                ) as android.view.ViewGroup.LayoutParams
            }.getOrNull() ?: return false
            runCatching {
                val cls = clp.javaClass
                // MATCH_CONSTRAINT(0) + 四边约束 parent(id=0) 才能铺满且不挤动已有子 View
                cls.getField("width").setInt(clp, 0)
                cls.getField("height").setInt(clp, 0)
                for (fn in arrayOf("leftToLeft", "rightToRight", "topToTop", "bottomToBottom")) {
                    runCatching { cls.getField(fn).setInt(clp, 0) }
                }
            }
            clp
        }
        // dev-1124：Flyme 详情卡若挂了 LAYER_TYPE_SOFTWARE，AGSL RuntimeShader 会直接抛
        // "Software rendering doesn't support RuntimeShader"；沿宿主/父链把软件层临时改成硬件层，关闭时恢复
        upgradeDetailHardware(host)
        clearDetailAncBg(host)
        val vg = host as? android.view.ViewGroup ?: return false
        var atIdx = 0
        detailLayerAnchor[host]?.let { anchor ->
            val ai = runCatching { vg.indexOfChild(anchor) }.getOrDefault(-1)
            if (ai >= 0) atIdx = ai + 1
        }
        val ok = runCatching { vg.addView(layer, atIdx, lp); true }.getOrDefault(false)
        if (!ok) {
            if (firstHostTrace) traceAnim("addViewFail ${viewTraceId(host)} idx=$atIdx")
            return false
        }
        if (firstHostTrace) traceAnim("layerOK ${viewTraceId(host)} idx=$atIdx")
        // dev-1145：宿主布局/祖先 Inset 底色可能在插层后才完成 state 刷新，补几拍解包换色。
        runCatching { scheduleSubstrateRecolor("layerOK") }
        // dev-1123：详情卡的白底可能在自定义 foreground（在子 View 之后绘制，会盖住玻璃层），
        // 不再只认颜色可读的 foreground，凡是 foreground 非空都先撤掉，关闭时恢复
        val fg = host.foreground
        if (fg != null) {
            qsDetailFgSaved[host] = fg
            runCatching { host.foreground = null }
        }
        detailLayerHost[layer] = host
        qsDetailLayers[host] = layer
        detailLayerCnt++
        runCatching { GlassSnapshot.register(layer) }
        return true
    }

    private fun traceElapsed(gestureOnly: Boolean = false): Long? {
        val base = if (gestureOnly) gestureDownAt
        else if (gestureDownAt > 0L) gestureDownAt else lastShadeTouchAt
        if (base <= 0L) return null
        val dt = SystemClock.uptimeMillis() - base
        if (dt < -500L || dt > 12000L) return null
        return dt
    }

    private fun traceWall(): String {
        val fmt = traceTimeFmt.get()
            ?: java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .also { traceTimeFmt.set(it) }
        return fmt.format(java.util.Date())
    }

    private fun traceStamp(): String {
        val dt = traceElapsed(true)
        return if (dt != null) "${traceWall()}(+${dt}ms)" else traceWall()
    }

    private fun traceKey(msg: String) {
        val line = "${traceStamp()} ${msg.take(420)}"
        synchronized(traceKeyEvents) {
            traceKeyEvents.addLast(line)
            // dev-1159 §19.312：260 → 400，减少关键拍点被挤掉。
            while (traceKeyEvents.size > 400) traceKeyEvents.removeFirst()
        }
        var startDetailCapture = false
        synchronized(currentGestureEvents) {
            currentGestureEvents.add(line)
            while (currentGestureEvents.size > 120) currentGestureEvents.removeAt(0)
            if (!currentGestureHadDetail &&
                (msg.startsWith("addView ty=2017") || msg.startsWith("layerOK "))
            ) {
                // dev-1140：把首个详情事件之前（含本条）的手势事件独立截存，防止首段被尾部预算淘汰。
                val segText = joinLatestBudget(currentGestureEvents.toList(), 2800)
                if (segText.isNotBlank()) firstSegmentAtDetail = segText
                currentGestureHadDetail = true
                startDetailCapture = true
            }
        }
        if (startDetailCapture) {
            captureCurrentGoodDetail()
            mainHandler.postDelayed({ captureCurrentGoodDetail() }, 1600L)
        }
    }

    /** dev-1137：成功详情长按单独留存，后续短按/错按不会覆盖；本手势最多取最新 4200 字。 */
    private fun captureCurrentGoodDetail() {
        val snap = synchronized(currentGestureEvents) {
            if (!currentGestureHadDetail || currentGestureEvents.isEmpty()) return
            currentGestureEvents.toList()
        }
        val text = joinLatestBudget(snap, 5400)
        if (text.isNotBlank()) lastGoodDetailTrace = text
    }

    /** 从最新事件往回装入预算，再按时间正序输出，避免正序 take 砍掉最新尾部。 */
    private fun joinLatestBudget(events: List<String>, budget: Int): String {
        if (events.isEmpty()) return ""
        val picked = ArrayList<String>()
        var used = 0
        for (e in events.asReversed()) {
            val cost = e.length + if (picked.isEmpty()) 0 else 1
            if (picked.isNotEmpty() && used + cost > budget) break
            picked.add(e)
            used += cost
            if (used >= budget) break
        }
        val out = picked.asReversed().joinToString("｜")
        return if (out.length > budget) out.takeLast(budget) else out
    }

    /** dev-1136：高频状态探针按手势限条；门控/命中计数仍保留在汇总行。 */
    private fun traceCapped(counter: AtomicInteger, category: String, limit: Int, msg: String) {
        val n = counter.incrementAndGet()
        when {
            n <= limit -> traceKey(msg)
            n == limit + 1 -> traceKey("$category-cap 每手势最多记录${limit}条，后续仅累计探针计")
        }
    }

    private fun traceAnim(msg: String) {
        // dev-1137：周期性的 detail ty2017 结构长串改走 48 条过程缓冲，不再占 260 条关键环。
        val key = msg.startsWith("DOWN") || msg.startsWith("UP") || msg.startsWith("CANCEL") ||
            msg.startsWith("addView") || msg.startsWith("removeView") || msg.startsWith("watch") ||
            msg.startsWith("ensure") || msg.startsWith("layerOK") ||
            msg.startsWith("addViewFail") || msg.startsWith("anc") ||
            msg.startsWith("state ")
        if (key) {
            traceKey(msg)
            return
        }
        val dt = traceElapsed() ?: return
        synchronized(traceProcEvents) {
            traceProcEvents.addLast("+${dt}ms ${msg.take(180)}")
            while (traceProcEvents.size > 48) traceProcEvents.removeFirst()
        }
    }

    private fun traceSample(msg: String) {
        val dt = traceElapsed(true) ?: return
        synchronized(traceSamples) {
            traceSamples.addLast("+${dt}ms ${msg.take(260)}")
            while (traceSamples.size > 60) traceSamples.removeFirst()
        }
    }

    private fun hasAnimTrace(): Boolean =
        traceKeyEvents.isNotEmpty() || traceProcEvents.isNotEmpty() || traceSamples.isNotEmpty()

    private fun animTraceText(): String {
        val k = synchronized(traceKeyEvents) { joinLatestBudget(traceKeyEvents, 18000) }
        val p = synchronized(traceProcEvents) { joinLatestBudget(traceProcEvents, 900) }
        val s = synchronized(traceSamples) { joinLatestBudget(traceSamples, 2400) }
        return buildString {
            if (k.isNotBlank()) append("要=").append(k)
            if (p.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append("程=").append(p)
            }
            if (s.isNotBlank()) {
                if (isNotEmpty()) append(" ")
                append("样=").append(s)
            }
        }
    }

    private fun isTraceInteractionWindow(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (gestureDownAt > 0L && now - gestureDownAt in -500L..12000L) return true
        if (lastShadeTouchAt > 0L && now - lastShadeTouchAt in 0L..12000L) return true
        return qsDetailTargets.any { it.isAttachedToWindow }
    }

    private fun viewTraceId(v: View): String {
        val rn = runCatching { resName(v) }.getOrDefault("")
        return "${v.javaClass.simpleName}:${rn.ifBlank { "-" }}" +
            "#${Integer.toHexString(System.identityHashCode(v))}"
    }

    private fun traceParent(v: View): String =
        (v.parent as? View)?.let { p ->
            val rn = runCatching { resName(p) }.getOrDefault("")
            "${p.javaClass.simpleName}:${rn.ifBlank { "-" }}" +
                "#${Integer.toHexString(System.identityHashCode(p))}"
        } ?: "-"

    private fun isTraceBackgroundView(v: View, rn: String): Boolean {
        val cn = v.javaClass.simpleName
        return cn.contains("ConnectivityQS") || cn.contains("UnifiedQSTile") ||
            cn.contains("LaunchableFrame") ||
            rn.contains("connectivity") || rn.contains("tile_detail") ||
            rn.contains("root_tile_dialog") || rn.contains("dialog_layout")
    }

    /**
     * dev-1135：按压状态可能落在 QS 包装层/实际子 View，而不是 ConnectivityQSTile 自身。
     * 在原详情/连接组精确口径外，向上查 8 层 QS 类名/资源名。
     * dev-1136：编辑页、页脚、亮度/音量滑块等布局同样带 qs_/tile 资源名，需在宽匹配前排除。
     */
    private fun isTraceStateTarget(v: View): Boolean {
        var cur: View? = v
        var guard = 0
        while (cur != null && guard < 8) {
            val current = cur
            val cn = current.javaClass.simpleName
            val crn = runCatching { resName(current) }.getOrDefault("")
            if (isTraceBackgroundView(current, crn)) return true
            if (isTraceNoiseStateName(cn, crn)) return false
            val hit = cn.contains("QSTile") || cn.contains("QsMedia") ||
                cn.contains("UnifiedTile") || cn.contains("Connectivity") ||
                cn.contains("QuickSettings") || cn.contains("QSContainer") ||
                cn.contains("QSPanel") || crn.contains("connectivity") ||
                crn.contains("quick_settings") || crn.contains("qs_") ||
                crn.contains("tile") || crn.contains("media_tile")
            if (hit) return true
            cur = current.parent as? View
            guard++
        }
        return false
    }

    private fun isTraceNoiseStateName(cn: String, rn: String): Boolean {
        val text = "$cn $rn".lowercase()
        return text.contains("qscustomizer") || text.contains("qs_customizer") ||
            text.contains("tile_edit") || text.contains("edit_container") ||
            text.contains("qs_edit") || text.contains("edit_done") ||
            text.contains("qs_footer") || text.contains("footer") ||
            text.contains("page_indicator") || text.contains("brightness") ||
            text.contains("volume") || text.contains("slider") ||
            text.contains("seekbar")
    }

    private fun traceBackgroundChange(v: View, newBg: Drawable?) {
        if (inViewWhiteSwap) return
        if (!isTraceInteractionWindow()) return
        if (!isTraceStateTarget(v)) return
        val oldBg = v.background
        if (oldBg === newBg) return
        val oldD = bgDesc(oldBg).take(72)
        val newD = bgDesc(newBg).take(72)
        val now = SystemClock.uptimeMillis()
        val id = Integer.toHexString(System.identityHashCode(v))
        val key = "$id|$oldD>$newD"
        if (key == lastBgTraceKey && now - lastBgTraceAt < 150L) return
        lastBgTraceKey = key
        lastBgTraceAt = now
        val direction = when {
            detailAncBgSaved[v] === newBg -> "恢复"
            detailAncBgSaved.containsKey(v) && newBg is android.graphics.drawable.GradientDrawable &&
                oldBg !is android.graphics.drawable.GradientDrawable -> "兜底"
            v.javaClass.simpleName.contains("ConnectivityQS") -> "QS背景"
            else -> "换底"
        }
        // dev-1137：兜底/恢复、MediaGlass 切换、非零尺寸连接磁贴换底进关键环；
        // 其余 0x0 布局重建或普通自定义圆角背景轮换只累计“换底略”，不挤占关键预算。
        val importantBg = direction == "兜底" || direction == "恢复" ||
            oldD.contains("MediaGlass") || newD.contains("MediaGlass") ||
            (direction == "QS背景" && v.width >= 300 && v.height >= 300)
        if (importantBg) {
            traceKey("bg ${viewTraceId(v)} ${v.width}x${v.height} 父=${traceParent(v)} " +
                "$oldD>$newD [$direction]")
        } else {
            bgSkippedCnt.incrementAndGet()
        }
        if (direction == "QS背景" && oldD.contains("MediaGlass") &&
            newD.contains("Ripple") && now - lastBgStackAt > 1200L
        ) {
            lastBgStackAt = now
            traceKey("bgstack ${viewTraceId(v)} ${traceUsefulStack()}")
        }
    }

    private fun traceUsefulStack(): String = runCatching {
        Throwable().stackTrace
            .dropWhile { it.className.contains("Xposed") || it.className.contains("libxposed") }
            .filter {
                it.className.startsWith("com.android.systemui") ||
                    it.className.startsWith("com.flyme") ||
                    it.className.startsWith("com.example.dynamicislandxposed") ||
                    (it.className.startsWith("android.") && !it.className.contains("View"))
            }
            .take(7)
            .joinToString("<-") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            .take(240)
    }.getOrDefault("")

    private fun traceViewStateChange(v: View, kind: String, on: Boolean) {
        if (!isTraceInteractionWindow()) return
        stateGateCnt.incrementAndGet()
        if (!isTraceStateTarget(v)) return
        stateHitCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        val id = Integer.toHexString(System.identityHashCode(v))
        val key = "$id|$kind=$on"
        if (key == lastStateTraceKey && now - lastStateTraceAt < 120L) return
        lastStateTraceKey = key
        lastStateTraceAt = now
        traceCapped(stateLoggedCnt, "state", 24,
            "state ${viewTraceId(v)} ${v.width}x${v.height} $kind=$on " +
                "bg=${bgDesc(v.background).take(72)}")
    }

    private fun drawableStateFlags(state: IntArray?): String {
        if (state == null) return "?"
        val flags = ArrayList<String>(4)
        if (state.contains(android.R.attr.state_pressed)) flags.add("P")
        if (state.contains(android.R.attr.state_activated)) flags.add("A")
        if (state.contains(android.R.attr.state_selected)) flags.add("S")
        if (state.contains(android.R.attr.state_enabled)) flags.add("E")
        return if (flags.isEmpty()) "-" else flags.joinToString("")
    }

    private fun traceDrawableStateChange(d: Drawable, newState: IntArray) {
        if (!isTraceInteractionWindow()) return
        drawGateCnt.incrementAndGet()
        val cn = d.javaClass.simpleName
        if (!cn.contains("Ripple") && !cn.contains("StateList") &&
            !cn.contains("DrawableContainer")
        ) return
        val v = d.callback as? View ?: return
        if (!isTraceStateTarget(v)) return
        drawHitCnt.incrementAndGet()
        val oldState = runCatching { d.state }.getOrNull()
        val oldFlags = drawableStateFlags(oldState)
        val newFlags = drawableStateFlags(newState)
        if (oldFlags == newFlags) return
        // 只关心按压/激活位，enabled/selected 组合变化不单独刷屏。
        val oldPress = oldState?.contains(android.R.attr.state_pressed) == true
        val newPress = newState.contains(android.R.attr.state_pressed)
        val oldAct = oldState?.contains(android.R.attr.state_activated) == true
        val newAct = newState.contains(android.R.attr.state_activated)
        if (oldPress == newPress && oldAct == newAct) return
        val now = SystemClock.uptimeMillis()
        val id = Integer.toHexString(System.identityHashCode(d))
        val key = "${viewTraceId(v)}#$id|$oldFlags>$newFlags"
        if (key == lastDrawableTraceKey && now - lastDrawableTraceAt < 120L) return
        lastDrawableTraceKey = key
        lastDrawableTraceAt = now
        traceCapped(drawableLoggedCnt, "dstate", 32,
            "dstate ${viewTraceId(v)} $cn#$id $oldFlags>$newFlags " +
                "bg=${bgDesc(v.background).take(56)}")
    }

    private fun traceHotspot(d: Drawable, x: Float, y: Float) {
        if (!isTraceInteractionWindow()) return
        hotGateCnt.incrementAndGet()
        if (!d.javaClass.simpleName.contains("Ripple")) return
        val v = d.callback as? View ?: return
        if (!isTraceStateTarget(v)) return
        hotHitCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        val id = Integer.toHexString(System.identityHashCode(d))
        val key = "${viewTraceId(v)}#$id"
        if (key == lastHotspotTraceKey && now - lastHotspotTraceAt < 250L) return
        lastHotspotTraceKey = key
        lastHotspotTraceAt = now
        traceCapped(hotspotLoggedCnt, "hot", 24,
            "hot ${viewTraceId(v)} ${"%.0f".format(x)},${"%.0f".format(y)}")
    }

    private fun traceDrawableStateChanged(v: View) {
        if (!isTraceInteractionWindow()) return
        dscGateCnt.incrementAndGet()
        if (!isTraceStateTarget(v)) return
        dscHitCnt.incrementAndGet()
        val state = runCatching { v.drawableState }.getOrNull()
        val press = state?.contains(android.R.attr.state_pressed) == true
        val activated = state?.contains(android.R.attr.state_activated) == true
        val key = "P=$press|A=$activated"
        val previous = lastDscPressAct[v]
        if (previous == key) return
        lastDscPressAct[v] = key
        // dev-1136：新 View 首次布局通常只带 E/S，不写环；若首次观察到 P/A=true 仍保留。
        if (previous == null && !press && !activated) return
        traceCapped(dscLoggedCnt, "dsc", 24,
            "dsc ${viewTraceId(v)} ${v.width}x${v.height} " +
                "${drawableStateFlags(state)} bg=${bgDesc(v.background).take(56)}")
    }

    private fun traceForegroundChange(v: View, newFg: Drawable?) {
        if (inViewWhiteSwap) return
        if (!isTraceInteractionWindow()) return
        if (!isTraceStateTarget(v)) return
        val oldFg = runCatching { v.foreground }.getOrNull()
        if (oldFg === newFg) return
        fgCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        val id = Integer.toHexString(System.identityHashCode(v))
        val key = "$id|${bgDesc(oldFg).take(56)}>${bgDesc(newFg).take(56)}"
        if (key == lastFgTraceKey && now - lastFgTraceAt < 150L) return
        lastFgTraceKey = key
        lastFgTraceAt = now
        traceKey("fg ${viewTraceId(v)} ${v.width}x${v.height} " +
            "${bgDesc(oldFg).take(64)}>${bgDesc(newFg).take(64)}")
    }

    private fun traceOverlayAdd(host: View, item: Any, kind: String) {
        if (!isTraceInteractionWindow()) return
        if (!isTraceStateTarget(host)) return
        overlayCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        val id = Integer.toHexString(System.identityHashCode(item))
        val desc = when (item) {
            is Drawable -> bgDesc(item).take(72)
            is View -> viewTraceId(item)
            else -> item.javaClass.simpleName
        }
        val key = "${viewTraceId(host)}|$kind|$id|$desc"
        if (key == lastOverlayTraceKey && now - lastOverlayTraceAt < 250L) return
        lastOverlayTraceKey = key
        lastOverlayTraceAt = now
        traceKey("ovl+$kind ${viewTraceId(host)} ${host.width}x${host.height} $desc")
    }

    private fun traceTouchTarget(source: View?, ev: MotionEvent?) {
        if (source == null || ev == null) return
        touchTargetCnt.incrementAndGet()
        val hit = runCatching {
            findTouchTargetAt(source, ev.x, ev.y) ?: source
        }.getOrDefault(source)
        val detail = "local=${"%.0f".format(ev.x)},${"%.0f".format(ev.y)} " +
            "raw=${"%.0f".format(ev.rawX)},${"%.0f".format(ev.rawY)} " +
            "src=${viewTraceId(source)} ${source.width}x${source.height} " +
            "hit=${viewTraceId(hit)} ${hit.width}x${hit.height} " +
            "chain=${traceShortChain(hit).take(110)}"
        lastTouchTraceInfo = "${traceStamp()} $detail"
        traceKey("touch $detail")
    }

    private fun findTouchTargetAt(v: View, x: Float, y: Float): View? {
        if (v.visibility != View.VISIBLE || x < 0f || y < 0f ||
            x > v.width.toFloat() || y > v.height.toFloat()
        ) {
            return null
        }
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i) ?: continue
                if (c.visibility != View.VISIBLE) continue
                val cx = x - c.left - c.translationX
                val cy = y - c.top - c.translationY
                val hit = findTouchTargetAt(c, cx, cy)
                if (hit != null) return hit
            }
        }
        return v
    }

    private fun traceShortChain(v: View): String {
        val parts = ArrayList<String>(4)
        var cur: View? = v
        var guard = 0
        while (cur != null && guard < 4) {
            val current = cur
            val rn = runCatching { resName(current) }.getOrDefault("")
            parts.add(current.javaClass.simpleName + if (rn.isBlank()) "" else ":$rn")
            cur = cur.parent as? View
            guard++
        }
        return parts.joinToString(">").take(150)
    }

    /** dev-1138：读取 dispatchTouchEvent after 结果，找真正消费 DOWN 的 QS/详情 View。 */
    private fun traceRealDispatchedTouch(p: HookParam) {
        runCatching {
            val v = p.thisObject as? View ?: return
            val ev = p.args?.getOrNull(0) as? MotionEvent ?: return
            if (ev.actionMasked != MotionEvent.ACTION_DOWN || p.result != true) return
            if (findShadeRoot(v) == null || !isTraceStateTarget(v)) return
            val eventTime = ev.eventTime
            if (eventTime == lastRealTouchEventTime) return
            lastRealTouchEventTime = eventTime
            realHitCnt.incrementAndGet()
            val detail = "real ${viewTraceId(v)} " +
                "local=${"%.0f".format(ev.x)},${"%.0f".format(ev.y)} " +
                "chain=${traceShortChain(v).take(110)}"
            lastRealTouchInfo = "${traceStamp()} $detail"
            traceKey(detail)
        }
    }

    /** dev-1138：只读记录 QS/详情链路上的属性动画、VPA 与圆形揭示。 */
    private fun hookAnimationTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        runCatching {
            val m = android.animation.ValueAnimator::class.java
                .getDeclaredMethod("start")
            fn(m, { p -> traceAnimatorStart(p.thisObject) }, null)
            n++
        }
        runCatching {
            val cls = android.view.ViewPropertyAnimator::class.java
            val m = cls.getDeclaredMethod("start")
            fn(m, { p -> traceVpaStart(p.thisObject) }, null)
            n++
        }
        runCatching {
            val cls = android.view.ViewAnimationUtils::class.java
            val m = cls.getDeclaredMethod(
                "createCircularReveal",
                View::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            fn(m, { p -> traceCircularReveal(p.args) }, null)
            n++
        }
        return n
    }

    private fun traceAnimatorStart(anim: Any?) {
        if (!isTraceInteractionWindow()) return
        val va = anim as? android.animation.ValueAnimator ?: return
        val interp = runCatching { va.interpolator?.javaClass?.simpleName }.getOrNull() ?: "-"
        val vals = runCatching {
            va.values?.take(3)?.joinToString(",") { it?.propertyName ?: "-" } ?: "-"
        }.getOrDefault("-")
        val target = (va as? android.animation.ObjectAnimator)?.target ?: runCatching {
            Hooks.getObjectField(va, "mTarget")
        }.getOrNull()
        if (target is View) {
            if (!isTraceStateTarget(target)) return
            animHitCnt.incrementAndGet()
            traceCapped(animLoggedCnt, "anim", 32,
                "anim ${viewTraceId(target)} prop=$vals dur=${va.duration} i=$interp")
        } else {
            // dev-1139 A：普通 ValueAnimator/updateListener 或非 View target 自定义形变。
            animHitCnt.incrementAndGet()
            val tn = target?.javaClass?.simpleName ?: "none"
            traceCapped(animLoggedCnt, "anim", 32,
                "anim-nv target=$tn prop=$vals dur=${va.duration} i=$interp")
            // dev-1141 §19.294：350ms 左右的形变动画记录堆栈/监听器/首值，并开启形变采样圈（展开+回收）。
            // dev-1142：采样圈只跟这一次手势的详情形变（300~450ms 且本手势已出现详情窗、DOWN 后 4.5s 内），
            // 不再被 QS 收起 500ms、指示条 500ms 等无关动画触发刷屏。
            if (va.duration >= 300L) {
                runCatching { traceAnimStk(va, tn, interp) }
                val g = gestureDownAt
                val active = currentGestureHadDetail && g > 0L &&
                    SystemClock.uptimeMillis() - g <= 4500L && va.duration <= 450L
                if (active) runCatching { scheduleCloseSampling("anim${va.duration}") }
            }
        }
    }

    /** dev-1142 §19.295：只保留真实调用帧（跳过本模块/Xposed），给 wdraw/bgsrc/sct 用。 */
    private fun traceCallerStack(maxFrames: Int = 5): String = Throwable().stackTrace
        .filter { st ->
            val cn = st.className
            !cn.contains("ShadeGlassSkin") && !cn.contains("Xposed") && !cn.contains("libxposed") &&
                !cn.startsWith("java.lang.Thread") && !cn.startsWith("android.os.Handler")
        }
        .take(maxFrames)
        .joinToString("<-") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    /** dev-1142 §19.295：递归 dump 动画器/监听器/controller 捕获字段（只读），找 TransitionAnimator 驱动的对象。 */
    private fun dumpFields(obj: Any?, depth: Int, prefix: String, out: MutableList<String>, max: Int) {
        if (obj == null || depth < 0 || out.size >= max) return
        var c: Class<*>? = obj.javaClass
        var g = 0
        while (c != null && c.name != "java.lang.Object" && g < 4 && out.size < max) {
            val cur = c
            val fs = runCatching { cur.declaredFields }.getOrDefault(emptyArray())
                .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name != "\$stable" && it.name != "\$changed" }
                .sortedBy { if (it.name == "this\$0") 1 else 0 }
            for (f in fs) {
                if (out.size >= max) break
                val fv = runCatching {
                    f.isAccessible = true
                    f.get(obj)
                }.getOrNull() ?: continue
                val pn = prefix + f.name
                when (fv) {
                    is Boolean, is Number, is CharSequence -> out.add("$pn=${fv.toString().take(24)}")
                    is View -> out.add(
                        "$pn=V:${fv.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(fv))} " +
                            "${fv.width}x${fv.height} a=${"%.2f".format(fv.alpha)} bg=${bgDesc(fv.background).take(14)}"
                    )
                    is Drawable -> out.add(
                        "$pn=D:${fv.javaClass.simpleName}(" +
                            (runCatching { collectDrawableColor(fv)?.let { "#%08X".format(it) } }.getOrNull() ?: "-") + ")"
                    )
                    is android.graphics.Rect, is android.graphics.RectF -> out.add("$pn=$fv")
                    is IntArray, is FloatArray -> out.add("$pn=${fv.toString().take(28)}")
                    is Array<*> -> out.add("$pn=${fv.toString().take(28)}")
                    else -> {
                        val ecn = fv.javaClass.name
                        if (ecn.startsWith("java.") || ecn.startsWith("kotlin.")) continue
                        if (ecn.contains("SurfaceControl") || ecn.startsWith("android.view.Surface")) {
                            out.add("$pn=${fv.javaClass.simpleName}:${fv.toString().take(30)}")
                            continue
                        }
                        out.add("$pn=${fv.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(fv))}")
                        if (depth > 0) dumpFields(fv, depth - 1, "$pn.", out, max)
                    }
                }
            }
            c = cur.superclass
            g++
        }
    }

    /** dev-1143：定向字段 dump（优先 controller/view/surface/window/dialog/drawable/color/alpha/rect 相关，跳过 pool/sync/handler/thread）。 */
    private fun dumpFieldsFocused(
        obj: Any?,
        depth: Int,
        prefix: String,
        out: MutableList<String>,
        max: Int,
        seen: MutableSet<Int>
    ) {
        if (obj == null || depth < 0 || out.size >= max) return
        if (!seen.add(System.identityHashCode(obj))) return
        var c: Class<*>? = obj.javaClass
        var g = 0
        while (c != null && c.name != "java.lang.Object" && g < 5 && out.size < max) {
            val cur = c
            val fs = runCatching { cur.declaredFields }.getOrDefault(emptyArray())
                .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name != "\$stable" && it.name != "\$changed" }
                .sortedBy {
                    val ln = it.name.lowercase()
                    when {
                        ln.contains("controller") || ln == "this\$0" -> 0
                        ln.contains("view") || ln.contains("surface") || ln.contains("window") || ln.contains("dialog") -> 1
                        ln.contains("drawable") || ln.contains("color") || ln.contains("alpha") || ln.contains("rect") || ln.contains("bounds") -> 2
                        else -> 3
                    }
                }
            for (f in fs) {
                if (out.size >= max) break
                val fn = f.name.lowercase()
                if (fn.contains("pool") || fn.contains("sync") || fn.contains("handler") ||
                    fn.contains("thread") || fn.contains("choreographer") || fn.contains("lock")) continue
                val fv = runCatching {
                    f.isAccessible = true
                    f.get(obj)
                }.getOrNull() ?: continue
                val pn = prefix + f.name
                when (fv) {
                    is Boolean -> out.add("$pn=$fv")
                    is Number -> out.add("$pn=${fv.toString().take(16)}")
                    is CharSequence -> out.add("$pn=${fv.toString().take(32)}")
                    is View -> {
                        out.add(
                            "$pn=V:${viewTraceId(fv)} ${fv.width}x${fv.height} a=${"%.2f".format(fv.alpha)} " +
                                "s=${"%.2f".format(fv.scaleX)}/${"%.2f".format(fv.scaleY)} vis=${fv.visibility} " +
                                "bg=${bgDesc(fv.background).take(26)} fg=${bgDesc(fv.foreground).take(18)}"
                        )
                        val par = fv.parent as? View
                        if (par != null) {
                            out.add("$pn.parent=${par.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(par))} " +
                                "${par.width}x${par.height} bg=${bgDesc(par.background).take(18)}")
                        }
                    }
                    is Drawable -> out.add(
                        "$pn=D:${fv.javaClass.simpleName}(" +
                            (runCatching { collectDrawableColor(fv)?.let { "#%08X".format(it) } }.getOrNull() ?: "-") +
                            (if (fv is android.graphics.drawable.BitmapDrawable) " bmp" else "") + ")"
                    )
                    is android.graphics.Rect, is android.graphics.RectF -> out.add("$pn=$fv")
                    is IntArray, is FloatArray -> out.add("$pn=${fv.toString().take(24)}")
                    is Array<*> -> out.add("$pn=[${fv.size}]")
                    else -> {
                        val cn = fv.javaClass.name
                        if (cn.startsWith("java.") || cn.startsWith("kotlin.")) continue
                        if (cn.contains("SurfaceControl") || cn.startsWith("android.view.Surface")) {
                            out.add("$pn=${fv.javaClass.simpleName}:${fv.toString().take(48)}")
                            continue
                        }
                        val relevant = fn.contains("controller") || fn.contains("view") || fn.contains("surface") ||
                            fn.contains("window") || fn.contains("dialog") || fn.contains("drawable") ||
                            fn.contains("color") || fn.contains("anim") || fn.contains("preview") ||
                            fn.contains("target") || fn.contains("decor") || fn.contains("bounds") ||
                            fn.contains("matrix") || fn.contains("alpha") || fn.contains("radius")
                        if (!relevant) continue
                        out.add("$pn=${fv.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(fv))}")
                        if (depth > 0) dumpFieldsFocused(fv, depth - 1, "$pn.", out, max, seen)
                    }
                }
            }
            c = cur.superclass
            g++
        }
    }

    /** dev-1143：是否在形变候选时段（DOWN 后 250~1900ms）。 */
    private fun inMorphWindow(): Boolean {
        val g = gestureDownAt
        if (g <= 0L) return false
        val dt = SystemClock.uptimeMillis() - g
        return dt in 250L..1900L && isTraceInteractionWindow()
    }

    /** dev-1143：形变时段只读记录被改 scale/alpha/translation 的 View（不走 ObjectAnimator/VPA 的预览层也能抓到）。 */
    private fun hookMorphViewSetterTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        val specs = listOf(
            "setScaleX" to "sx", "setScaleY" to "sy", "setAlpha" to "a",
            "setTranslationX" to "tx", "setTranslationY" to "ty"
        )
        for ((name, tag) in specs) {
            runCatching {
                val m = View::class.java.getDeclaredMethod(name, Float::class.javaPrimitiveType)
                fn(m, { p ->
                    if (vsetLoggedCnt.get() < 28 && inMorphWindow()) {
                        val v = p.thisObject as? View
                        val fv = p.args?.getOrNull(0) as? Float
                        if (v != null && fv != null) {
                            val cn = v.javaClass.name
                            if (!cn.contains("ShadeGlassSkin") && !cn.contains("MediaGlassLayer")) {
                                val neutral = if (tag == "a" || tag == "sx" || tag == "sy") 1f else 0f
                                if (kotlin.math.abs(fv - neutral) >= 0.002f) {
                                    val key = "${System.identityHashCode(v)}:$tag:${(fv * 100).toInt()}"
                                    val fresh = synchronized(vsetSeenKeys) {
                                        if (vsetSeenKeys.size >= 160) false else vsetSeenKeys.add(key)
                                    }
                                    if (fresh) {
                                        vsetLoggedCnt.incrementAndGet()
                                        traceKey(
                                            ("vset $tag ${viewTraceId(v)} ${v.width}x${v.height} val=${"%.2f".format(fv)} " +
                                                "a=${"%.2f".format(v.alpha)} s=${"%.2f".format(v.scaleX)}/${"%.2f".format(v.scaleY)} " +
                                                "旧根=${rootOf(v).javaClass.simpleName} 父=${traceParent(v).take(46)}").take(250)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }, null)
                n++
            }
        }
        return n
    }

    /** dev-1143：形变时段只读记录浅色 Paint.setColor 调用（按调用点去重），抓自定义 onDraw 画白占位层的人。 */
    private fun hookMorphPaintColorTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        return runCatching {
            val m = android.graphics.Paint::class.java.getDeclaredMethod("setColor", Int::class.javaPrimitiveType)
            fn(m, { p ->
                if (pcolorLoggedCnt.get() < 40 && inMorphWindow()) {
                    val c = p.args?.getOrNull(0) as? Int
                    if (c != null && isLightTraceColor(c)) {
                        val stk = traceCallerStack(4)
                        if (stk.isNotBlank()) {
                            val k = stk.take(100)
                            val fresh = synchronized(pcolorSeenKeys) {
                                if (pcolorSeenKeys.size >= 140) false else pcolorSeenKeys.add(k)
                            }
                            if (fresh) {
                                pcolorLoggedCnt.incrementAndGet()
                                traceKey("pcolor=#%08X stk=%s".format(c, stk.take(160)))
                            }
                        }
                    }
                }
            }, null)
            1
        }.getOrDefault(0)
    }

    /** dev-1141 §19.294：非 View 长动画（形变）的创建堆栈、监听器、controller 字段与首个数值。 */
    private fun traceAnimStk(va: android.animation.ValueAnimator, tn: String, interp: String) {
        // dev-1143：形变候选（300~450ms）不受 8 条上限影响（≤14 条），保证能拿到形变 listener/controller。
        val durMorph = va.duration in 300L..450L
        val stkNo = animStkLoggedCnt.incrementAndGet()
        if (stkNo > 8 && !(durMorph && stkNo <= 14)) return
        val stk = Throwable().stackTrace
            .filter { st ->
                val cn = st.className
                !cn.contains("ShadeGlassSkin") && !cn.contains("Xposed") && !cn.contains("libxposed") &&
                    !cn.startsWith("android.animation") && !cn.startsWith("android.os.Handler") &&
                    !cn.startsWith("java.lang.Thread")
            }
            .take(5)
            .joinToString("<-") { "${it.className}.${it.methodName}:${it.lineNumber}" }
            .take(250)
        val lsn = ArrayList<String>(4)
        runCatching {
            @Suppress("UNCHECKED_CAST")
            val ls = va.listeners as? List<Any?>
            ls?.take(2)?.forEach { lsn.add("L:" + (it?.javaClass?.simpleName ?: "-")) }
        }
        runCatching {
            val up = Hooks.getObjectField(va, "mUpdateListeners") as? List<*> ?: return@runCatching
            up.take(3).forEach { l ->
                if (l == null) return@forEach
                val cn = l.javaClass.simpleName
                val caps = ArrayList<String>(2)
                for (f in l.javaClass.declaredFields.take(5)) {
                    runCatching {
                        f.isAccessible = true
                        val v = f.get(l)
                        when (v) {
                            is View -> caps.add("${f.name}=${viewTraceId(v)}")
                            null -> {}
                            else -> {
                                if (!v.javaClass.name.startsWith("java") && !v.javaClass.name.startsWith("kotlin")) {
                                    caps.add("${f.name}=${v.javaClass.simpleName}")
                                } else {
                                }
                            }
                        }
                    }
                }
                lsn.add("U:$cn" + if (caps.isEmpty()) "" else "(${caps.joinToString(",").take(90)})")
            }
        }
        traceKey("anim-stk target=$tn dur=${va.duration} i=$interp lsn=${lsn.joinToString(";").take(130)} stk=$stk".take(420))
        // dev-1142 animdump / dev-1143 形变控：形变候选或 TransitionAnimator 相关时定向 dump 到独立字段（不进事件环，不会被预算挤掉）。
        val isMorphCand = durMorph || lsn.any { it.contains("TransitionAnimator") || it.contains("AnimatedDialog") }
        if (isMorphCand) {
            try {
                val out = ArrayList<String>(40)
                val seen = HashSet<Int>()
                val ls = va.listeners
                ls?.take(2)?.forEach { l ->
                    if (l != null) {
                        out.add("L=${l.javaClass.name}")
                        dumpFieldsFocused(l, 4, "", out, 40, seen)
                    }
                }
                runCatching {
                    val up = Hooks.getObjectField(va, "mUpdateListeners") as? List<*>
                    up?.take(2)?.forEach { l ->
                        if (l != null) {
                            out.add("U=${l.javaClass.name}")
                            dumpFieldsFocused(l, 4, "", out, 40, seen)
                        }
                    }
                }
                if (out.size <= 2) dumpFieldsFocused(va, 2, "", out, 40, seen)
                val text = "dur=${va.duration} i=$interp " + out.joinToString(";")
                if (morphDumpText.isBlank() || va.duration in 300L..450L) morphDumpText = text.take(1500)
                morphDumpAt = SystemClock.uptimeMillis()
                if (animDumpLoggedCnt.incrementAndGet() <= 6) {
                    traceKey("animdump dur=${va.duration} ${out.joinToString(";").take(340)}")
                }
            } catch (e: Throwable) {
                morphDumpText = "ERR:${e.javaClass.simpleName}:${e.message?.take(80)}"
                morphDumpAt = SystemClock.uptimeMillis()
            }
        }
        // 首个采样值（动画已 start，补挂 update 监听拿首/第三帧）
        runCatching {
            val cnt = intArrayOf(0)
            va.addUpdateListener { animation ->
                val c = ++cnt[0]
                if (c == 1 || c == 3) {
                    val v = animation.animatedValue?.let {
                        if (it is Float) "%.3f".format(it) else it.toString().take(16)
                    } ?: "-"
                    traceKey("anim-val dur=${va.duration} #$c v=$v")
                }
            }
        }
    }

    /** dev-1139 A：采样详情窗根与 LaunchableFrameLayout 的真实形变参数，写入关键环避免被过程预算截断。 */
    private fun traceDetailTransforms(infos: List<Pair<View, Int>>) {
        val roots = ArrayList<View>()
        for ((r, ty) in infos) if (ty == 2017) roots.add(r)
        for (h in qsDetailTargets) {
            if (!h.isAttachedToWindow) continue
            var cur: View? = h
            var g = 0
            while (cur != null && g < 10) {
                if (cur.javaClass.simpleName.contains("DecorView")) { roots.add(cur); break }
                cur = cur.parent as? View
                g++
            }
        }
        val uniq = roots.distinctBy { System.identityHashCode(it) }.take(2)
        for (r in uniq) {
            traceCapped(xfLoggedCnt, "xf", 24,
                "xf ${viewTraceId(r)} ${r.width}x${r.height} a=${"%.2f".format(r.alpha)} " +
                    "s=${"%.2f".format(r.scaleX)}/${"%.2f".format(r.scaleY)} " +
                    "t=${r.translationX.toInt()},${r.translationY.toInt()}")
            if (r !is ViewGroup) continue
            val q = ArrayDeque<View>()
            q.add(r)
            var n = 0
            var found = false
            while (q.isNotEmpty() && n < 400 && !found) {
                val v = q.removeFirst()
                n++
                if (v.javaClass.simpleName.contains("LaunchableFrame")) {
                    traceCapped(xfLoggedCnt, "xf", 24,
                        "xf ${viewTraceId(v)} ${v.width}x${v.height} a=${"%.2f".format(v.alpha)} " +
                            "s=${"%.2f".format(v.scaleX)}/${"%.2f".format(v.scaleY)} " +
                            "t=${v.translationX.toInt()},${v.translationY.toInt()}")
                    found = true
                    break
                }
                if (v is ViewGroup) {
                    for (i in 0 until minOf(v.childCount, 24)) v.getChildAt(i)?.let { q.add(it) }
                }
            }
        }
    }

    private fun isTransparentColorDrawable(d: android.graphics.drawable.Drawable?): Boolean {
        return d is android.graphics.drawable.ColorDrawable &&
            android.graphics.Color.alpha(d.color) == 0
    }

    private fun findWindowOf(root: View): android.view.Window? {
        val candidates = ArrayList<android.view.Window>()
        val visited = HashSet<Class<*>>()
        fun scan(obj: Any?) {
            if (obj == null) return
            var c: Class<*>? = obj.javaClass
            var depth = 0
            while (c != null && depth < 10) {
                val cNow = c ?: break
                if (!visited.add(cNow)) break
                for (f in runCatching { cNow.declaredFields }.getOrDefault(emptyArray())) {
                    if (!android.view.Window::class.java.isAssignableFrom(f.type)) continue
                    val w = runCatching {
                        f.isAccessible = true
                        f.get(obj) as? android.view.Window
                    }.getOrNull() ?: continue
                    candidates.add(w)
                }
                c = c.superclass
                depth++
            }
        }
        scan(root)
        scan(root.context)
        return candidates.firstOrNull {
            runCatching { it.decorView === root }.getOrDefault(false)
        } ?: candidates.firstOrNull()
    }

    /** dev-1139 B1：ty2017 详情存活期临时透明 Window 与 DecorView 背景，关闭/移除统一恢复。 */
    private fun applyWindowBgTransparent(decor: View) {
        // 先保存 DecorView 原 View.background，避免 Window.setBackgroundDrawable 改动后再读到透明值。
        // dev-1143：若 before-add 已把 DecorView 背景置成珊瑚（earlyCoralDecor），保存它的原始背景而不是珊瑚。
        synchronized(winBgViewSaved) {
            if (!winBgViewSaved.containsKey(decor)) {
                val early = synchronized(earlyCoralDecor) {
                    if (earlyCoralDecor.containsKey(decor)) {
                        val o = earlyCoralDecor[decor]
                        earlyCoralDecor.remove(decor)
                        Pair(true, o)
                    } else Pair(false, null)
                }
                winBgViewSaved[decor] = if (early.first) early.second else runCatching { decor.background }.getOrNull()
            }
        }
        val w = findWindowOf(decor)
        var winOldDesc = "no-win"
        var fieldsDesc = "-"
        var didWin = false
        var fallbackOldDesc = "-"
        var fallbackClearOk = false
        var fallbackFieldRef: java.lang.reflect.Field? = null
        synchronized(windowBgWinSaved) {
            if (w != null && !windowBgWinSaved.containsKey(w)) {
                val fieldBg = Hooks.getObjectField(w, "mBackgroundDrawable") as? android.graphics.drawable.Drawable
                val origWinBg = fieldBg ?: runCatching { w.decorView?.background }.getOrNull()
                windowBgWinSaved[w] = origWinBg
                val col = collectDrawableColor(fieldBg)?.let { "#%08X".format(it) } ?: "-"
                winOldDesc = "${bgDesc(fieldBg)}($col)"
                val fList = ArrayList<String>()
                var fc: Class<*>? = w.javaClass
                var fd = 0
                while (fc != null && fd < 8 && fList.size < 3) {
                    val fcNow = fc ?: break
                    for (f in runCatching { fcNow.declaredFields }.getOrDefault(emptyArray())) {
                        if (fList.size >= 3) break
                        if (!android.graphics.drawable.Drawable::class.java.isAssignableFrom(f.type)) continue
                        val fv = runCatching {
                            f.isAccessible = true
                            f.get(w) as? android.graphics.drawable.Drawable
                        }.getOrNull() ?: continue
                        val fcCol = collectDrawableColor(fv)?.let { "#%08X".format(it) } ?: "-"
                        fList.add("${f.name}:${bgDesc(fv).take(24)}($fcCol)")
                    }
                    fc = fc.superclass
                    fd++
                }
                if (fList.isNotEmpty()) fieldsDesc = fList.joinToString(",")
                // dev-1140 B1′：主背景/DecorView 已证实透明，真正白底是 mBackgroundFallbackDrawable(#AAFFFFFF)。
                var c: Class<*>? = w.javaClass
                var dep = 0
                while (c != null && dep < 10) {
                    val cur = c ?: break
                    val f = runCatching { cur.getDeclaredField("mBackgroundFallbackDrawable") }.getOrNull()
                    if (f != null) {
                        val old = runCatching {
                            f.isAccessible = true
                            f.get(w) as? android.graphics.drawable.Drawable
                        }.getOrNull()
                        val col = collectDrawableColor(old)?.let { "#%08X".format(it) } ?: "-"
                        fallbackOldDesc = "${bgDesc(old)}($col)"
                        fallbackClearOk = runCatching {
                            f.isAccessible = true
                            f.set(w, null)
                            true
                        }.getOrDefault(false)
                        fallbackFieldRef = f
                        break
                    }
                    c = cur.superclass
                    dep++
                }
                didWin = true
            }
        }
        val fbField = fallbackFieldRef
        if (didWin && w != null) {
            inWinBgClear = true
            try {
                if (fbField != null) {
                    synchronized(windowBgFallbackSaved) {
                        if (!windowBgFallbackSaved.containsKey(w)) {
                            windowBgFallbackSaved[w] = runCatching {
                                fbField.isAccessible = true
                                fbField.get(w) as? android.graphics.drawable.Drawable
                            }.getOrNull()
                            windowBgFallbackFields[w] = fbField
                        }
                    }
                }
                runCatching {
                    w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                }
            } finally { inWinBgClear = false }
        }
        val decorOld = bgDesc(decor.background)
        inWinBgClear = true
        try {
            decor.background = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            decor.invalidate()
        } catch (_: Throwable) {} finally { inWinBgClear = false }
        if (didWin) {
            winBgClearCnt.incrementAndGet()
            traceKey("wbg ty2017 decorOld=$decorOld winOld=$winOldDesc fallbackOld=$fallbackOldDesc clear=${if (fallbackClearOk) "ok" else "fail"} fields=$fieldsDesc")
        }
        // dev-1141 B4/decorf：清掉 Window fallback 后，再枚举 DecorView/Window 上其余白色 Drawable 字段并换色。
        runCatching { decorWhiteProbeAndSwap(decor, "wbg2017", true) }
        // dev-1142 B4′：同时扫该窗口子树里的浅白背景/前景 View 并换珊瑚红。
        runCatching { whiteTreeProbe("wbg2017", true) }
    }

    private fun restoreWindowBgSaved() {
        val winCopy: List<Pair<android.view.Window, android.graphics.drawable.Drawable?>>
        val viewCopy: List<Pair<View, android.graphics.drawable.Drawable?>>
        val fbCopy: List<Triple<android.view.Window, android.graphics.drawable.Drawable?, java.lang.reflect.Field>>
        synchronized(windowBgWinSaved) {
            if (windowBgWinSaved.isEmpty() && winBgViewSaved.isEmpty() && windowBgFallbackSaved.isEmpty()) return
            winCopy = windowBgWinSaved.entries.toList().map { it.key to it.value }
            windowBgWinSaved.clear()
        }
        synchronized(windowBgFallbackSaved) {
            fbCopy = windowBgFallbackSaved.entries.toList().mapNotNull { e ->
                windowBgFallbackFields[e.key]?.let { Triple(e.key, e.value, it) }
            }
            windowBgFallbackSaved.clear()
            windowBgFallbackFields.clear()
        }
        synchronized(winBgViewSaved) {
            viewCopy = winBgViewSaved.entries.toList().map { it.key to it.value }
            winBgViewSaved.clear()
        }
        inWinBgClear = true
        try {
            // 先还原 fallback，再还原主背景；顺序错误时 setBackgroundDrawable 会重建 fallback。
            for ((w, orig, f) in fbCopy) {
                runCatching {
                    f.isAccessible = true
                    f.set(w, orig)
                }
            }
            for ((w, orig) in winCopy) {
                runCatching { w.setBackgroundDrawable(orig) }
            }
            for ((v, origBg) in viewCopy) {
                runCatching { v.background = origBg; v.invalidate() }
            }
        } finally { inWinBgClear = false }
        traceKey("wbg restore n=${winCopy.size} fb=${fbCopy.size}")
        gapCloseMark("wbg")
    }

    // ===================== dev-1141 §19.294：白色形变层定位 + B3 延迟恢复 + B4 白层换色（#FF6E6B） =====================

    /** dev-1141 B3：removeView 后延后恢复透明/珊瑚，期间若详情窗又可见则继续顺延。 */
    private val closeRestoreRunnable = object : Runnable {
        override fun run() {
            if (closeRestorePending && hasVisibleDetailWindow()) {
                mainHandler.postDelayed(this, 200L)
                return
            }
            closeRestorePending = false
            runCatching { cancelDetailMorphTasks() }
            runCatching { cancelGapWhiteTasks() }
            runCatching { restoreWindowBgSaved() }
            runCatching { restoreDecorWhiteSwaps() }
            runCatching { restoreViewWhiteSwaps() }
            // dev-1150：本轮交互到此为止，抑制 B4/B4′ 在交互窗内再次把白底染回；下次 DOWN/新详情开窗才解禁。
            whiteSwapSuppressed = true
            runCatching { restoreMorphTint() }
            runCatching { restoreEarlyCoralDecor() }
            runCatching { restoreDetailAncBg(true) }
            // dev-1148：恢复后主动触发通知区重绘（只 invalidate，不改 alpha/颜色/动画）
            runCatching { invalidateNotifAreaOnClose("close") }
            runCatching { scheduleNotifRestoreCheck() }
        }
    }

    private fun scheduleCloseRestore(delayMs: Long) {
        runCatching { gapCloseMark("ccr") }
        closeRestorePending = true
        lastDetailCloseAt = SystemClock.uptimeMillis()
        synchronized(closeLowAlphaSince) { closeLowAlphaSince.clear() }
        mainHandler.removeCallbacks(closeRestoreRunnable)
        mainHandler.postDelayed(closeRestoreRunnable, delayMs)
        // dev-1156 §19.309：收起整栏/面板收起走 removeDetailLayer→scheduleCloseRestore，不经 removeView，
        // 这里补挂回收间隙扫描与探针（closeRestorePending 已置 true，scanGapWhite 的回收门槛满足）。
        runCatching { scheduleGapWhiteClose() }
    }

    /** dev-1149：只把真正的详情 DecorView 当作“详情窗仍可见”，不再把常驻 ty2017 RegionInterceptingFrameLayout 算进去。 */
    private fun hasVisibleDetailWindow(): Boolean {
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        val dec = findDetailDecor(infos) ?: return false
        return dec.isAttachedToWindow && dec.isShown && dec.visibility == View.VISIBLE &&
            dec.width > 0 && dec.height > 0
    }

    /** 收集对象自身及其父类声明的所有 Drawable 类型字段值（跳过 static）。 */
    private fun ownerDrawableFields(owner: Any?, maxN: Int): List<Pair<Field, Drawable>> {
        if (owner == null) return emptyList()
        val out = ArrayList<Pair<Field, Drawable>>()
        var c: Class<*>? = owner.javaClass
        var g = 0
        while (c != null && c.name != "java.lang.Object" && g < 8 && out.size < maxN) {
            val cur = c
            for (f in runCatching { cur.declaredFields }.getOrDefault(emptyArray())) {
                if (out.size >= maxN) break
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                if (!Drawable::class.java.isAssignableFrom(f.type)) continue
                val d = runCatching {
                    f.isAccessible = true
                    f.get(owner) as? Drawable
                }.getOrNull() ?: continue
                out.add(f to d)
            }
            c = cur.superclass
            g++
        }
        return out
    }

    /** dev-1141 B4：白色/浅色承载层换珊瑚红（#FF6E6B），保留圆角/形状（Gradient 克隆改色，其它用同圆角兜底）。 */
    private fun coralReplacementFor(d: Drawable, root: View): Drawable {
        val color = whiteSwapColor
        return when (d) {
            is android.graphics.drawable.ColorDrawable -> android.graphics.drawable.ColorDrawable(color)
            is android.graphics.drawable.GradientDrawable -> {
                val clone = runCatching {
                    d.constantState?.newDrawable()?.mutate() as? android.graphics.drawable.GradientDrawable
                }.getOrNull()
                if (clone != null) {
                    runCatching { clone.setColor(color) }
                    clone
                } else {
                    android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                        cornerRadius = minOf(root.width, root.height).coerceAtLeast(1) * 0.06f
                        setColor(color)
                    }
                }
            }
            else -> android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = minOf(root.width, root.height).coerceAtLeast(1) * 0.06f
                setColor(color)
            }
        }
    }

    /**
     * dev-1141 A1+A3+B4：枚举 DecorView 与对应 Window 上所有 Drawable 字段的取值/颜色并记 `decorf`；
     * swapEnabled 且命中 #AAFFFFFF 等浅白层时，B4 临时替换为珊瑚红 #FF6E6B 并保存原对象，关闭后恢复。
     */
    private fun decorWhiteProbeAndSwap(root: View, tag: String, swapEnabled: Boolean) {
        val win = runCatching { findWindowOf(root) }.getOrNull()
        val entries = ArrayList<String>(8)
        val owners = ArrayList<Pair<String, Any>>(2)
        owners.add("D" to root)
        if (win != null && win !== root) owners.add("W" to win)
        for ((prefix, owner) in owners) {
            val fs = ownerDrawableFields(owner, 10)
            for ((f, d) in fs) {
                val col = runCatching { collectDrawableColor(d) }.getOrNull()
                val colTxt = col?.let { "#%08X".format(it) } ?: "-"
                val label = "$prefix.${owner.javaClass.simpleName}.${f.name}"
                if (entries.size < 8) entries.add("$label=${bgDesc(d).take(18)}($colTxt)")
                if (!swapEnabled || whiteSwapSuppressed || col == null) continue
                if (!isLightTraceColor(col)) continue
                if ((col and 0x00FFFFFF) == (whiteSwapColor and 0x00FFFFFF)) continue
                val key = "${System.identityHashCode(owner)}:${f.name}"
                val dup = synchronized(decorWhiteSwaps) { decorWhiteSwapKeys.contains(key) }
                if (dup) continue
                val rep = coralReplacementFor(d, root)
                val ok = runCatching {
                    f.isAccessible = true
                    f.set(owner, rep)
                    true
                }.getOrDefault(false)
                if (ok) {
                    synchronized(decorWhiteSwaps) {
                        decorWhiteSwaps.add(Triple(owner, f, d))
                        decorWhiteSwapKeys.add(key)
                    }
                    traceCapped(whiteSwapLoggedCnt, "whiteswap", 12,
                        "whiteswap $tag $prefix.${owner.javaClass.simpleName}.${f.name} from=$colTxt to=#%08X".format(whiteSwapColor))
                }
            }
        }
        if (entries.isEmpty()) return
        val sig = "${System.identityHashCode(root)}|" + entries.joinToString("|")
        // dev-1142 降噪：签名不变不再重复写（旧逻辑 400ms 重写一次把关键环/导出挤爆）。
        if (sig != lastDecorSig) {
            lastDecorSig = sig
            lastDecorAt = SystemClock.uptimeMillis()
            traceCapped(decorfLoggedCnt, "decorf", 20, "decorf $tag ${viewTraceId(root)} $sig".take(420))
        }
    }

    /** 恢复 B4 替换过的 DecorView/Window Drawable 字段。 */
    private fun restoreDecorWhiteSwaps() {
        val copy: List<Triple<Any, Field, Drawable?>>
        synchronized(decorWhiteSwaps) {
            if (decorWhiteSwaps.isEmpty()) return
            copy = decorWhiteSwaps.toList()
            decorWhiteSwaps.clear()
            decorWhiteSwapKeys.clear()
        }
        var ok = 0
        for ((owner, f, orig) in copy) {
            runCatching {
                f.isAccessible = true
                f.set(owner, orig)
                ok++
            }
        }
        traceKey("whiteswap restore n=${copy.size} ok=$ok")
    }

    /**
     * dev-1145 §19.298：DecorView 自身背景是 ColorDrawable(#0)，不是 Flyme 形变白卡载体；
     * dev-1144 在这里 setBackground 还会触发 IllegalArgumentException。改为只记录，
     * 真正的 LaunchableFrameLayout/InsetDrawable 内层由背景 hook + 早期遍历登记换色。
     */
    private fun earlyCoralBeforeAdd(v: View) {
        earlyTintInfo = "decor-skip ${viewTraceId(v)} bg=${bgDesc(v.background).take(24)}"
    }

    /** 恢复 before-add 置上的珊瑚 DecorView 背景（未被 applyWindowBgTransparent 接管的残留）。 */
    private fun restoreEarlyCoralDecor() {
        val copy: List<Pair<View, Drawable?>>
        synchronized(earlyCoralDecor) {
            if (earlyCoralDecor.isEmpty()) return
            copy = earlyCoralDecor.entries.map { it.key to it.value }
            earlyCoralDecor.clear()
        }
        var ok = 0
        inViewWhiteSwap = true
        try {
            for ((v, orig) in copy) runCatching { v.background = orig; v.invalidate(); ok++ }
        } finally { inViewWhiteSwap = false }
        traceKey("earlytint restore n=${copy.size} ok=$ok")
    }

    /** 取当前详情 DecorView：优先 addView 抓到的引用，其次窗口列表里 ty2017 的 DecorView（排除常驻 RegionIntercepting 拦截窗）。 */
    private fun findDetailDecor(infos: List<Pair<View, Int>>): View? {
        val ld = lastDetailDecor
        if (ld != null && ld.isAttachedToWindow) return ld
        // dev-1149：兜底也只认带详情对话框特征的 ty2017 DecorView，排除常驻拦截窗。
        return infos.firstOrNull {
            it.second == 2017 && it.first.javaClass.simpleName.contains("DecorView") && looksLikeDetailDecor(it.first)
        }?.first
    }

    /** dev-1141 A1：采样时枚举 SystemUI 进程内所有窗口 DecorView/Window 上的浅白 Drawable 字段（只读）。 */
    private fun decorfAllWindows(tag: String) {
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        val sb = StringBuilder()
        for ((v, ty) in infos.take(6)) {
            val win = runCatching { findWindowOf(v) }.getOrNull()
            val parts = ArrayList<String>(4)
            for ((f, d) in ownerDrawableFields(v, 6)) {
                val c = runCatching { collectDrawableColor(d) }.getOrNull()
                if (c != null && isLightTraceColor(c)) parts.add("D.${f.name}=#${"%08X".format(c)}")
            }
            if (win != null) {
                for ((f, d) in ownerDrawableFields(win, 6)) {
                    val c = runCatching { collectDrawableColor(d) }.getOrNull()
                    if (c != null && isLightTraceColor(c)) parts.add("W.${f.name}=#${"%08X".format(c)}")
                }
            }
            sb.append("$ty#${Integer.toHexString(System.identityHashCode(v))}")
                .append(if (parts.isEmpty()) "" else "{${parts.joinToString(",")}}").append(" ")
        }
        val body = sb.toString().ifBlank { "无窗口" }
        // dev-1142 降噪：只在窗口/白色字段签名变化时写一次。
        if (body == lastDecorAllSig) return
        lastDecorAllSig = body
        lastDecorAllAt = SystemClock.uptimeMillis()
        traceCapped(decorfAllLoggedCnt, "decorfall", 14, "decorfall $tag $body".take(420))
    }

    /** 取消形变采样圈（DOWN 重置 / 新圈替换时）。 */
    private fun cancelCloseSampling() {
        closeSampleToken.incrementAndGet()
        synchronized(closeSampleTasks) {
            for (r in closeSampleTasks) mainHandler.removeCallbacks(r)
            closeSampleTasks.clear()
        }
    }

    /** dev-1141 A4/B3：dur≥300 形变动画或 removeView ty2017 后，每 90ms 采样约 900ms（含回收段）。 */
    private fun scheduleCloseSampling(tag: String) {
        val seq = closeSampleToken.incrementAndGet()
        synchronized(closeSampleTasks) {
            for (r in closeSampleTasks) mainHandler.removeCallbacks(r)
            closeSampleTasks.clear()
            for (i in 0..10) {
                val r = Runnable {
                    if (seq == closeSampleToken.get()) runCatching { closeSample(tag, i) }
                }
                closeSampleTasks.add(r)
                mainHandler.postDelayed(r, i * 90L)
            }
        }
    }

    private fun closeSample(tag: String, i: Int) {
        if (closeSnapLoggedCnt.get() > 40) return
        runCatching { traceSurfaceTransitions() }
        val now = SystemClock.uptimeMillis()
        if (now - lastCloseSnapAt < 40L) return
        lastCloseSnapAt = now
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        val wins = ArrayList<String>(10)
        for ((v, ty) in infos.take(12)) {
            wins.add("$ty:${v.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(v))}")
        }
        // dev-1143：详情窗认 DecorView（新加的 Dialog），不再误取常驻 RegionIntercepting 拦截窗。
        val dec = findDetailDecor(infos)
        val detailTxt = if (dec != null) {
            "${dec.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(dec))} " +
                "${dec.width}x${dec.height} 附着=${if (dec.isAttachedToWindow) 1 else 0} " +
                "显=${if (dec.isShown) 1 else 0} a=${"%.2f".format(dec.alpha)} s=${"%.2f".format(dec.scaleX)}"
        } else "无"
        val tile = qsTileTargets.firstOrNull {
            it.isAttachedToWindow && it.javaClass.simpleName.contains("Connectivity")
        }
        val tileTxt = tile?.let {
            "tile a=${"%.2f".format(it.alpha)} s=${"%.2f".format(it.scaleX)} ${it.width}x${it.height} " +
                "bg=${bgDesc(it.background).take(20)}"
        } ?: "tile -"
        val la = qsDetailTargets.firstOrNull { it.isAttachedToWindow }
        val laTxt = la?.let {
            "la ${it.width}x${it.height} a=${"%.2f".format(it.alpha)} s=${"%.2f".format(it.scaleX)}"
        } ?: "la -"
        closeSnapLoggedCnt.incrementAndGet()
        traceKey("形变[$tag+${i * 90}ms] 详=$detailTxt $tileTxt $laTxt".take(420))
        traceKey("形变窗[$tag+${i * 90}ms] [${wins.joinToString(",")}]".take(420))
        runCatching { tryClearNewDetailWindows() }
        runCatching { recolorDetailSubstrate("形变$tag+${i * 90}") }
        runCatching { whiteTreeProbe("形变$tag+${i * 90}", true) }
        if (i == 0 || i == 3 || i == 6 || i == 10) runCatching { decorfAllWindows("形变$tag+${i * 90}") }
    }

    /** dev-1143：目标改为 addView 抓到的详情 DecorView 引用；该 DecorView 的 Window 尚未保存则补清底（不再遍历“第一个 ty2017”）。 */
    private fun tryClearNewDetailWindows() {
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        val d = findDetailDecor(infos) ?: return
        if (!d.isAttachedToWindow) return
        val saved = synchronized(windowBgWinSaved) {
            windowBgWinSaved.keys.any { w -> runCatching { w.decorView === d }.getOrDefault(false) }
        }
        if (!saved) runCatching { applyWindowBgTransparent(d) }
    }

    // ===================== dev-1144 §19.297：形变色调统一 / 详情玻璃 / QS 误换修复 / 通知背景恢复 =====================

    /** 通知中心消息卡玻璃同源 tint（磨砂开=liveTint，否则 snapshotTint），与 buildPlan 口径一致。 */
    private fun notifStyleTint(ctx: android.content.Context?): Int {
        val c = ctx ?: lastUiCtx ?: Hooks.currentApplication() ?: return 0xFF141416.toInt()
        return runCatching {
            if (GlassStyle.enabled(c)) GlassStyle.liveTint(c) else GlassStyle.snapshotTint(c)
        }.getOrDefault(0xFF141416.toInt())
    }

    /** 保留原帧 alpha，只把 RGB 换成通知玻璃 tint。 */
    private fun morphReplacementColor(orig: Int, ctx: android.content.Context?): Int =
        (orig and 0xFF000000.toInt()) or (notifStyleTint(ctx) and 0x00FFFFFF)

    /** 形变底层近白判定：比普通探针更宽，允许动画淡出阶段的低 alpha 帧。 */
    private fun isMorphSubstrateColor(c: Int): Boolean {
        val a = (c ushr 24) and 0xFF
        if (a < 4) return false
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val mn = minOf(r, g, b)
        val mx = maxOf(r, g, b)
        return mn >= 182 && mx - mn <= 52
    }

    /** 解包 Inset/Layer/DrawableWrapper；Ripple/StateList 属于按压反馈，不进入形变底色替换。 */
    private fun forEachMutableColorDrawable(d: Drawable?, depth: Int = 0, out: (Drawable) -> Unit) {
        if (d == null || depth > 5) return
        when (d) {
            is android.graphics.drawable.GradientDrawable,
            is android.graphics.drawable.ColorDrawable -> out(d)
            is android.graphics.drawable.LayerDrawable -> {
                if (d is android.graphics.drawable.RippleDrawable) return
                for (i in 0 until d.numberOfLayers) {
                    runCatching { forEachMutableColorDrawable(d.getDrawable(i), depth + 1, out) }
                }
            }
            else -> {
                val inner = runCatching {
                    val m = d.javaClass.methods.firstOrNull {
                        it.name == "getDrawable" && it.parameterTypes.isEmpty()
                    }
                    m?.isAccessible = true
                    m?.invoke(d) as? Drawable
                }.getOrNull()
                if (inner != null && inner !== d) forEachMutableColorDrawable(inner, depth + 1, out)
            }
        }
    }

    private fun isDetailSubstrateView(v: View): Boolean {
        val cn = v.javaClass.simpleName
        if (cn.contains("QSTile") || cn.contains("ConnectivityQSTile") || cn.contains("QsMedia") ||
            cn.contains("UnifiedQSTile")
        ) {
            return false
        }
        val rn = runCatching { resName(v) }.getOrDefault("")
        return cn.contains("LaunchableFrame") ||
            rn.contains("root_tile_dialog") || rn.contains("tile_detail") ||
            rn.contains("dialog_layout")
    }

    /** dev-1148：只有子树里确有详情对话框特征（LaunchableFrameLayout / root_tile_dialog / tile_detail）的 DecorView 才算详情窗。 */
    private fun looksLikeDetailDecor(v: View): Boolean {
        if (!v.javaClass.simpleName.contains("DecorView")) return false
        val q = ArrayDeque<View>()
        q.add(v)
        var n = 0
        while (q.isNotEmpty() && n < 300) {
            val cur = q.removeFirst()
            n++
            if (cur !== v && isDetailSubstrateView(cur)) return true
            if (cur is ViewGroup) {
                val lim = minOf(cur.childCount, 24)
                for (i in 0 until lim) q.add(cur.getChildAt(i))
            }
        }
        return false
    }

    /** 详情开窗/动画/关闭恢复窗口；关闭后最多延续 1.8s，覆盖 removeView 后的回收形变。 */
    private fun inDetailMorphPeriod(): Boolean {
        if (closeRestorePending) return true
        if (lastDetailDecor?.isAttachedToWindow == true) return true
        if (qsDetailTargets.any { it.isAttachedToWindow }) return true
        val at = lastDetailDecorAt
        return at > 0L && SystemClock.uptimeMillis() - at in 0L..1800L && isTraceInteractionWindow()
    }

    private fun isDetailMorphStack(stk: String): Boolean {
        if (stk.isBlank()) return false
        val positive = stk.contains("TransitionAnimator") || stk.contains("AnimatedDialog") ||
            stk.contains("LaunchableFrame") || stk.contains("root_tile_dialog") ||
            stk.contains("tile_detail") || stk.contains("DetailDialog")
        if (!positive) return false
        val excluded = stk.contains("Switch") || stk.contains("SeekBar") ||
            stk.contains("PageIndicator") || stk.contains("LoadingView") ||
            stk.contains("EdgeEffect") || stk.contains("FlowerView") ||
            stk.contains("ConnectionRate") || stk.contains("QSTile") ||
            stk.contains("ConnectivityQSTile") || stk.contains("QsMedia")
        return !excluded
    }

    /** 直接改某个内层 GD/CD 为通知 tint，并把原色登记给后续动画帧 hook。 */
    private fun tintOneSubstrateDrawable(
        d: Drawable,
        ctx: android.content.Context?,
        tag: String,
        owner: View?
    ): Int {
        val col = runCatching { collectDrawableColor(d) }.getOrNull() ?: return 0
        if (!isMorphSubstrateColor(col)) return 0
        val nc = morphReplacementColor(col, ctx)
        if ((nc and 0x00FFFFFF) == (col and 0x00FFFFFF)) return 0
        if (!morphWriteEnabled) {
            if (morphTintLogged.incrementAndGet() <= 24) {
                val who = owner?.let { " ${viewTraceId(it)}" } ?: ""
                traceKey("morphro substrate$who #%08X candidate=#%08X tag=$tag".format(col, nc))
            }
            return 0
        }
        synchronized(morphTintOrig) { if (!morphTintOrig.containsKey(d)) morphTintOrig[d] = col }
        inMorphDirectApply = true
        try {
            runCatching {
                when (d) {
                    is android.graphics.drawable.GradientDrawable -> d.setColor(nc)
                    is android.graphics.drawable.ColorDrawable -> d.setColor(nc)
                }
                d.invalidateSelf()
                owner?.invalidate()
            }
        } finally {
            inMorphDirectApply = false
        }
        morphTintSwapCnt++
        if (morphTintLogged.incrementAndGet() <= 24) {
            val who = owner?.let { " ${viewTraceId(it)}" } ?: ""
            traceKey("morphcolor $tag$who #%08X->#%08X n=$morphTintSwapCnt".format(col, nc))
        }
        return 1
    }

    private fun recolorDrawableTree(
        d: Drawable?,
        ctx: android.content.Context?,
        tag: String,
        owner: View? = null
    ): Int {
        var changed = 0
        forEachMutableColorDrawable(d) { inner ->
            changed += tintOneSubstrateDrawable(inner, ctx, tag, owner)
        }
        return changed
    }

    /** View.setBackground 钩子入口：只处理详情形变容器，避开 QS 磁贴和按压 Ripple。 */
    private fun registerDetailSubstrateBackground(v: View, d: Drawable?, why: String) {
        if (!isDetailSubstrateView(v)) return
        // dev-1155 §19.308：关闭恢复后（whiteSwapSuppressed=true）不再重染，避免 restoreDetailAncBg 换回原背景时被立刻写回玻璃色。
        if (whiteSwapSuppressed) return
        if (!inDetailMorphPeriod() && !isTraceInteractionWindow()) return
        val bg = d ?: runCatching { v.background }.getOrNull() ?: return
        // dev-1154 §19.307：背景替换事件直接走精确 #74D9A9E3 写入；旧 recolorDrawableTree 仍受 morphWriteEnabled 止血开关约束。
        val n = applyDetailMorphTree(bg, why, v)
        if (n > 0 && morphTintLogged.get() <= 24) {
            traceKey("morphreg $why ${viewTraceId(v)} layers=$n")
        }
    }

    /** addView/inflate 后内容才逐步就绪，补几拍遍历，避免只在 90ms 采样点处理。 */
    private fun scheduleSubstrateRecolor(tag: String) {
        val seq = ++substrateToken
        synchronized(substrateTasks) {
            for (r in substrateTasks) mainHandler.removeCallbacks(r)
            substrateTasks.clear()
            // dev-1154 §19.307：补 32/80/160/260ms 形变早拍，接住 Flyme inflate 与 TransitionAnimator 晚写色。
            for (delay in longArrayOf(0L, 16L, 32L, 50L, 80L, 120L, 160L, 250L, 260L, 450L)) {
                val r = Runnable {
                    if (seq == substrateToken) {
                        runCatching { recolorDetailSubstrate("$tag+$delay") }
                    }
                }
                substrateTasks.add(r)
                mainHandler.postDelayed(r, delay)
            }
        }
    }

    /**
     * dev-1144：形变动画层着色换通知玻璃 tint（before 改入参，保留原 alpha）。
     * 命中条件：交互窗口 + DOWN 后 150~5200ms + 原色浅白 +（该 drawable 已登记为形变底层，或调用栈含 TransitionAnimator/AnimatedDialog）。
     * 开关滑块/PageIndicator/Ripple 栈不含这两个类名，天然不命中。
     */
    private fun hookMorphColorSwap(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        val beforeColor: (HookParam) -> Unit = beforeLbl@{ p ->
            try {
                if (inMorphDirectApply) return@beforeLbl
                val c = p.args?.getOrNull(0) as? Int ?: return@beforeLbl
                val d = p.thisObject as? Drawable ?: return@beforeLbl
                if (!isMorphSubstrateColor(c)) return@beforeLbl
                val tracked = synchronized(morphTintOrig) { morphTintOrig.containsKey(d) }
                if (!tracked) {
                    if (!inDetailMorphPeriod() && !isTraceInteractionWindow()) return@beforeLbl
                    val g = gestureDownAt
                    val now = SystemClock.uptimeMillis()
                    if (g > 0L && now - g !in 120L..12000L && !inDetailMorphPeriod()) return@beforeLbl
                    val stk = runCatching { traceCallerStack(14) }.getOrDefault("")
                    if (!isDetailMorphStack(stk)) return@beforeLbl
                }
                val nc = morphReplacementColor(c, lastUiCtx)
                if ((nc and 0x00FFFFFF) == (c and 0x00FFFFFF)) return@beforeLbl
                if (!morphWriteEnabled) {
                    if (morphTintLogged.incrementAndGet() <= 24) {
                        traceKey("morphro frame #%08X candidate=#%08X %s tracked=%d".format(
                            c, nc, d.javaClass.simpleName, if (tracked) 1 else 0
                        ))
                    }
                    return@beforeLbl
                }
                synchronized(morphTintOrig) { if (!morphTintOrig.containsKey(d)) morphTintOrig[d] = c }
                p.args?.let { if (it.isNotEmpty()) it[0] = nc }
                morphTintSwapCnt++
                if (morphTintLogged.incrementAndGet() <= 24) {
                    traceKey("morphcolor frame #%08X->#%08X %s n=%d tracked=%d".format(
                        c, nc, d.javaClass.simpleName, morphTintSwapCnt, if (tracked) 1 else 0
                    ))
                }
            } catch (_: Throwable) {
            }
        }
        runCatching {
            val m = android.graphics.drawable.ColorDrawable::class.java
                .getDeclaredMethod("setColor", Int::class.javaPrimitiveType)
            fn(m, beforeColor, null)
            n++
        }
        runCatching {
            val gd = android.graphics.drawable.GradientDrawable::class.java
            for (m in gd.declaredMethods) {
                if (m.name != "setColor" || m.parameterTypes.size != 1 ||
                    m.parameterTypes[0] != Int::class.javaPrimitiveType) continue
                fn(m, beforeColor, null)
                n++
            }
        }
        return n
    }

    /**
     * dev-1144：详情窗子树里 LaunchableFrameLayout / root_tile_dialog 的浅白 Gradient/Color 底层 → 通知玻璃 tint（保留 alpha）。
     * 覆盖 addView 之前构造函数里已写死 #AAFFFFFF 的形变底层（无 TransitionAnimator 栈可认）。
     */
    private fun recolorDetailSubstrate(tag: String) {
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        val dec = lastDetailDecor?.takeIf { it.isAttachedToWindow } ?: findDetailDecor(infos)
        val roots = LinkedHashSet<View>()
        if (dec != null && dec.isAttachedToWindow) roots.add(dec)
        for (h in qsDetailTargets) {
            if (!h.isAttachedToWindow) continue
            var cur: View? = h
            var g = 0
            while (cur != null && g < 6) {
                roots.add(cur)
                cur = cur.parent as? View
                g++
            }
        }
        if (roots.isEmpty()) return
        var changed = 0
        for (root in roots) {
            val q = ArrayDeque<View>()
            q.add(root)
            var n = 0
            while (q.isNotEmpty() && n < 800) {
                val v = q.removeFirst()
                n++
                if (isDetailSubstrateView(v)) {
                    changed += applyDetailMorphTree(v.background, tag, v)
                }
                if (v is ViewGroup) {
                    val lim = minOf(v.childCount, 30)
                    for (i in 0 until lim) q.add(v.getChildAt(i))
                }
            }
        }
        if (changed > 0 && morphTintLogged.get() <= 24) {
            traceKey("morphcolor $tag layers=$changed")
        }
    }

    /** dev-1154：回收/展开采样相对动画起点的阶段，只用于诊断区分动画中命中与动画后晚命中。 */
    private fun detailMorphPhase(tag: String, now: Long): String {
        val closeLike = tag.contains("rm", ignoreCase = true) ||
            tag.contains("close", ignoreCase = true) ||
            tag.contains("closeMorph", ignoreCase = true) ||
            closeRestorePending
        // dev-1155 §19.308：展开参考点改用 gestureDownAt（addView 前的首次命中不再落「未知」）。
        val ref = if (closeLike) lastDetailCloseAt
        else if (gestureDownAt > 0L) gestureDownAt else lastDetailDecorAt
        if (ref <= 0L) return "未知"
        val delta = now - ref
        val window = if (closeLike) 520L else 700L
        return if (delta in 0L..window) "动画中+${delta}ms" else "动画后+${delta}ms"
    }

    /**
     * dev-1154 §19.307：把详情 substrate 内层浅白 GD/CD 改成用户选定的 #74D9A9E3。
     * 若系统动画正在把 alpha 往下压，则保留更低的原 alpha，避免回收淡出段被重新提亮。
     * 原色登记进既有 morphTintOrig，由 closeRestoreRunnable/新开窗统一恢复。
     */
    private fun applyDetailMorphOne(d: Drawable, tag: String, owner: View?, phase: String): Int {
        val col = runCatching { collectDrawableColor(d) }.getOrNull() ?: return 0
        if (!isMorphSubstrateColor(col)) return 0
        val srcA = (col ushr 24) and 0xFF
        val targetA = minOf((detailMorphColor ushr 24) and 0xFF, srcA)
        val nc = (targetA shl 24) or (detailMorphColor and 0x00FFFFFF)
        if (nc == col) return 0
        synchronized(morphTintOrig) {
            if (!morphTintOrig.containsKey(d)) morphTintOrig[d] = col
        }
        inMorphDirectApply = true
        val ok = runCatching {
            when (d) {
                is android.graphics.drawable.GradientDrawable -> d.setColor(nc)
                is android.graphics.drawable.ColorDrawable -> d.setColor(nc)
            }
            d.invalidateSelf()
            owner?.invalidate()
            true
        }.getOrDefault(false)
        inMorphDirectApply = false
        if (!ok) return 0
        val n = detailMorphSwapCnt.incrementAndGet()
        if (phase.startsWith("动画中")) detailMorphAnimCnt.incrementAndGet()
        else if (phase.startsWith("动画后")) detailMorphLateCnt.incrementAndGet()
        // dev-1165 §19.318：换色命中同步写 summary 配色=（不求进事件环也能看到 dmorph 的 n）。
        gapDmorphTxt = "$tag $phase ${d.javaClass.simpleName} #%08X->#%08X n=$n".format(col, nc)
        if (detailMorphLoggedCnt.incrementAndGet() <= 32) {
            // dev-1159 §19.312：补 owner 的附着/尺寸/窗口根，确认展开前 #AAFFFFFF 阶段该 View 是否已挂树。
            val ostate = owner?.let { o ->
                val root = runCatching { o.rootView }.getOrNull()
                " ${if (o.isAttachedToWindow) "att1" else "att0"} ${o.width}x${o.height} root=${root?.javaClass?.simpleName?.take(18) ?: "-"}"
            } ?: ""
            traceKey(
                "dmorph $tag $phase ${owner?.let { viewTraceId(it) } ?: "-"} " +
                    "${d.javaClass.simpleName} #%08X->#%08X n=$n".format(col, nc) + ostate
            )
        }
        return 1
    }

    private fun applyDetailMorphTree(d: Drawable?, tag: String, owner: View?): Int {
        var changed = 0
        val now = SystemClock.uptimeMillis()
        val phase = detailMorphPhase(tag, now)
        forEachMutableColorDrawable(d) { inner ->
            changed += applyDetailMorphOne(inner, tag, owner, phase)
        }
        return changed
    }

    /** dev-1154：详情 removeView 后回收形变的前 260ms 补拍；900ms B3 恢复前停止。 */
    private fun scheduleCloseDetailMorph() {
        val seq = ++detailMorphToken
        synchronized(detailMorphTasks) {
            for (r in detailMorphTasks) mainHandler.removeCallbacks(r)
            detailMorphTasks.clear()
            for (delay in longArrayOf(0L, 32L, 80L, 160L, 260L)) {
                val r = Runnable {
                    if (seq == detailMorphToken) {
                        runCatching { recolorDetailSubstrate("closeMorph+$delay") }
                    }
                }
                detailMorphTasks.add(r)
                mainHandler.postDelayed(r, delay)
            }
        }
    }

    private fun cancelDetailMorphTasks() {
        detailMorphToken++
        synchronized(detailMorphTasks) {
            for (r in detailMorphTasks) mainHandler.removeCallbacks(r)
            detailMorphTasks.clear()
        }
    }

    // ===================== dev-1155 §19.308：两段间隙白卡 → 详情玻璃色 #74D9A9E3 =====================

    /** 间隙白卡排除项：QS 磁贴/滑块/媒体卡/滚动容器/通知行/自家玻璃层，避免 dev-1143 式误染。 */
    private fun isGapWhiteExcluded(v: View): Boolean {
        val cn = v.javaClass.simpleName
        if (cn.contains("QSTile") || cn.contains("Connectivity") || cn.contains("QsMedia") ||
            cn.contains("UnifiedQSTile") || cn.contains("TileView") || cn.contains("SeekBar") ||
            cn.contains("Slider") || cn.contains("PageIndicator") || cn.contains("LoadingView") ||
            cn.contains("MediaGlassLayerView") || cn.contains("Flower") || cn.contains("EdgeBack") ||
            cn.contains("Scroll") || cn.contains("Recycler") || cn.contains("Notification")
        ) return true
        val rn = runCatching { resName(v) }.getOrDefault("")
        if (rn.contains("connectivity") || rn.contains("qs_tile") || rn.contains("slider") ||
            rn.contains("seekbar") || rn.contains("notification")
        ) return true
        val nbv = nbvCls
        if (nbv != null && nbv.isInstance(v)) return true
        var p = v.parent as? View
        var g = 0
        while (p != null && g < 4) {
            val pcn = p.javaClass.simpleName
            if (pcn.contains("QSTile") || pcn.contains("Connectivity") || pcn.contains("QsMedia") ||
                pcn.contains("SeekBar") || pcn.contains("ConnectivityQSTile") ||
                (nbv != null && nbv.isInstance(p))
            ) return true
            p = p.parent as? View
            g++
        }
        return false
    }

    /** 把单个 View 背景里层浅白 Gradient/Color 写成详情玻璃色（alpha 取 min(0x74, 原alpha)），原色进 morphTintOrig 统一还原。 */
    private fun applyGapWhiteOne(v: View, stage: String): Int {
        val bg = runCatching { v.background }.getOrNull() ?: return 0
        if (bg is android.graphics.drawable.RippleDrawable) return 0
        var changed = 0
        forEachMutableColorDrawable(bg) { inner ->
            val col = runCatching { collectDrawableColor(inner) }.getOrNull()
                ?: return@forEachMutableColorDrawable
            if (!isMorphSubstrateColor(col)) return@forEachMutableColorDrawable
            val srcA = (col ushr 24) and 0xFF
            val targetA = minOf((detailMorphColor ushr 24) and 0xFF, srcA)
            val nc = (targetA shl 24) or (detailMorphColor and 0x00FFFFFF)
            if (nc == col) return@forEachMutableColorDrawable
            synchronized(morphTintOrig) { if (!morphTintOrig.containsKey(inner)) morphTintOrig[inner] = col }
            inMorphDirectApply = true
            val ok = runCatching {
                when (inner) {
                    is android.graphics.drawable.GradientDrawable -> inner.setColor(nc)
                    is android.graphics.drawable.ColorDrawable -> inner.setColor(nc)
                }
                inner.invalidateSelf()
                v.invalidate()
                true
            }.getOrDefault(false)
            inMorphDirectApply = false
            if (!ok) return@forEachMutableColorDrawable
            changed++
            val n = gapWhiteSwapCnt.incrementAndGet()
            gapWhiteInfo = "$stage ${viewTraceId(v)} ${v.width}x${v.height} #%08X->#%08X".format(col, nc)
            if (gapWhiteLoggedCnt.incrementAndGet() <= 16) {
                traceKey("gapwhite ${gapWhiteInfo.take(180)} n=$n")
            }
        }
        return changed
    }

    /**
     * 只在两段间隙里扫描：展开前（DOWN~addView 前，DOWN+900ms 内）与回收（removeView~closeRestore）。
     * 候选：可见尺寸宽/高≥300 且面积≥全屏 5% 的浅白背景卡；排除 QS 磁贴/滑块/通知行/详情 substrate（后者由 dmorph 负责）。
     */
    private fun scanGapWhite(stage: String) {
        val now = SystemClock.uptimeMillis()
        val isClose = stage.startsWith("回收")
        if (isClose) {
            if (!closeRestorePending) return
        } else {
            if (lastDetailDecor != null) return
            if (gestureDownAt <= 0L || now - gestureDownAt !in 0L..900L) return
        }
        val roots = collectWhiteTreeRoots()
        if (roots.isEmpty()) return
        gapWhiteScanCnt.incrementAndGet()
        val dm = runCatching { android.content.res.Resources.getSystem().displayMetrics }.getOrNull()
        val winArea = maxOf(1L, (dm?.widthPixels ?: 1080).toLong() * (dm?.heightPixels ?: 2400))
        val minArea = (winArea * 5L / 100L).coerceAtLeast(1L)
        var changed = 0
        var visited = 0
        for (root in roots) {
            if (root.javaClass.name.contains("MediaGlassLayerView")) continue
            val q = ArrayDeque<View>()
            q.add(root)
            var n = 0
            while (q.isNotEmpty() && n < 1400) {
                val v = q.removeFirst()
                n++
                visited++
                if (v.javaClass.name.contains("MediaGlassLayerView")) continue
                // 根（NotificationShadeWindowView 等）本身不按排除名单处理，只对子树节点排除。
                if (v !== root && isGapWhiteExcluded(v)) continue
                val w = v.width
                val h = v.height
                if (w >= 300 && h >= 300) {
                    val sw = (w * kotlin.math.max(1f, v.scaleX)).toLong()
                    val sh = (h * kotlin.math.max(1f, v.scaleY)).toLong()
                    val area = maxOf(w.toLong() * h, sw * sh)
                    if (area >= minArea && !isDetailSubstrateView(v)) {
                        changed += runCatching { applyGapWhiteOne(v, stage) }.getOrDefault(0)
                    }
                }
                if (v is ViewGroup) {
                    val lim = minOf(v.childCount, 36)
                    for (i in 0 until lim) {
                        val c = v.getChildAt(i) ?: continue
                        q.add(c)
                    }
                }
            }
        }
        if (changed > 0) {
            gapWhiteHitScanCnt.incrementAndGet()
        } else if (gapWhiteMissLogged.incrementAndGet() <= 8) {
            traceKey("gapwhite miss $stage 扫=$visited")
        }
    }

    /** dev-1156 §19.309：间隙只读探针——SystemUI 窗口表（含 ty/类名/尺寸/可见/DecorView 背景/Window 兜底底图），签名变化才记。dev-1157 压缩到 420 字内不截断。 */
    private fun gapWindowProbe(stage: String) {
        runCatching {
            val infos = systemUiWindowInfos()
            if (infos.isEmpty()) return
            val sb = StringBuilder()
            sb.append("n=${infos.size} ")
            for ((v, ty) in infos.take(8)) {
                val bg = bgDesc(v.background).replace(' ', '_').take(20)
                val fb = runCatching {
                    val w = findWindowOf(v)
                    if (w == null) null else (Hooks.getObjectField(w, "mBackgroundFallbackDrawable") as? Drawable)?.let { bgDesc(it) }
                }.getOrNull()?.replace(' ', '_')?.take(10) ?: "-"
                sb.append("$ty:${v.javaClass.simpleName.take(12)}#${Integer.toHexString(System.identityHashCode(v)).take(5)} ")
                sb.append("${v.width}x${v.height} v=${if (v.isShown) 1 else 0} bg=$bg fb=$fb ; ")
            }
            val sig = sb.toString()
            if (sig == lastGapWinSig) return
            lastGapWinSig = sig
            if (gapProbeLoggedCnt.incrementAndGet() <= 14) {
                traceKey(("gapwin $stage " + sig).take(420))
            }
        }
    }

    /** dev-1157/1158 §19.310/311：间隙段「含被排除子树」全树只读白底扫描。dev-1159 §19.312：每根 2000/总 6000，顺序 详情根→磁贴子树→其余，命中写 summary 白树探=，异常写 树异=。 */
    private fun gapExcludedTreeProbe(stage: String) {
        try {
            val isClose = stage.startsWith("回收")
            val roots = collectWhiteTreeRoots()
            if (roots.isEmpty()) return
            val dm = runCatching { android.content.res.Resources.getSystem().displayMetrics }.getOrNull()
            val winArea = maxOf(1L, (dm?.widthPixels ?: 1080).toLong() * (dm?.heightPixels ?: 2400))
            val minArea = winArea * 1L / 100L
            val tileRoot = qsTileTargets.firstOrNull {
                it.isAttachedToWindow && it.javaClass.simpleName.contains("Connectivity")
            }
            val detailRoot = lastDetailDecor?.takeIf { it.isAttachedToWindow }
            val order = ArrayList<View>(roots.size + 2)
            val addedRoots = java.util.IdentityHashMap<View, Boolean>()
            fun addRoot(r: View?) {
                if (r == null) return
                if (addedRoots.put(r, true) == null) order.add(r)
            }
            // dev-1159：详情窗根最可疑，先扫；再扫磁贴子树；再扫 2040 等其余窗口根。
            addRoot(detailRoot)
            addRoot(tileRoot)
            for (r in roots) addRoot(r)
            val hits = ArrayList<String>(10)
            val seenHit = HashSet<Int>()
            val big = ArrayList<Triple<Long, View, IntArray>>(64)
            var visited = 0
            var full = false
            val rootStats = StringBuilder()
            for (root in order) {
                if (root.javaClass.name.contains("MediaGlassLayerView")) continue
                val q = ArrayDeque<View>()
                q.add(root)
                var rv = 0
                while (q.isNotEmpty() && rv < 2000 && visited < 6000) {
                    val v = q.removeFirst()
                    rv++
                    visited++
                    val w = v.width
                    val h = v.height
                    if (w >= 120 && h >= 120 && v.isShown && v.alpha > 0.05f) {
                        val sw = (w * kotlin.math.max(1f, v.scaleX)).toLong()
                        val sh = (h * kotlin.math.max(1f, v.scaleY)).toLong()
                        val area = maxOf(w.toLong() * h, sw * sh)
                        if (area >= minArea) {
                            if (big.size < 64) {
                                val loc0 = IntArray(2)
                                runCatching { v.getLocationOnScreen(loc0) }
                                big.add(Triple(area, v, loc0))
                            }
                            if (hits.size < 10) {
                                val bgCol = gapWhiteishColor(v.background)
                                val fgCol = gapWhiteishColor(v.foreground)
                                if ((bgCol != null || fgCol != null) && seenHit.add(System.identityHashCode(v))) {
                                    val loc = IntArray(2)
                                    runCatching { v.getLocationOnScreen(loc) }
                                    val rn = runCatching { resName(v) }.getOrDefault("")
                                    hits.add("${viewTraceId(v).take(26)}${if (rn.isNotEmpty()) ":$rn" else ""} ${w}x$h@${loc[0]},${loc[1]} " +
                                        "s=${"%.2f".format(v.scaleX)}/${"%.2f".format(v.scaleY)} a=${"%.2f".format(v.alpha)}" +
                                        (bgCol?.let { " bg=#%08X".format(it) } ?: "") +
                                        (fgCol?.let { " fg=#%08X".format(it) } ?: ""))
                                }
                            }
                        }
                    }
                    if (v is ViewGroup) {
                        val lim = minOf(v.childCount, 36)
                        for (i in 0 until lim) {
                            val c = v.getChildAt(i) ?: continue
                            q.add(c)
                        }
                    }
                }
                if (q.isNotEmpty()) full = true
                if (rootStats.length < 150) {
                    val tag = when (root) {
                        tileRoot -> "T"
                        detailRoot -> "D"
                        else -> root.javaClass.simpleName.take(9)
                    }
                    rootStats.append(tag).append("=").append(rv).append(",")
                }
            }
            if (visited >= 6000) full = true
            if (isClose) gapExCloseCnt.incrementAndGet() else gapExScanCnt.incrementAndGet()
            if (hits.isNotEmpty()) gapExHitCnt.incrementAndGet()
            if (full) gapExFullCnt.incrementAndGet()
            val sig = "hit=${hits.size}/$visited${if (full) "!" else ""} r[$rootStats] " + hits.joinToString(" ; ")
            gapTreeSummary = "$stage $sig"
            // dev-1160 §19.313：命中内容常驻，避免后续 0 命中扫描覆盖、导出截断又看不到。
            // dev-1161 §19.314：只留关键段（展后/回收/addw/remw）且留最近 3 条，展开前段的 QS 磁贴白底不再覆盖。
            if (hits.isNotEmpty()) {
                gapTreeLastHit = ("$stage $sig").take(420)
                if (stage.startsWith("展后") || stage.startsWith("回收") || stage.startsWith("addw") || stage.startsWith("remw")) {
                    val line = "$stage $sig"
                    synchronized(gapTreeHitList) {
                        gapTreeHitList.addLast(line)
                        while (gapTreeHitList.size > 3) gapTreeHitList.removeFirst()
                    }
                }
            }
            if (sig != lastGapExTreeSig) {
                lastGapExTreeSig = sig
                if (gapExTreeLoggedCnt.incrementAndGet() <= 12) traceKey(("gaptree $stage " + sig).take(420))
            }
            val bigTop = big.sortedByDescending { it.first }.take(6).joinToString(" ; ") { (_, v, loc) ->
                val col = gapWhiteishColor(v.background)?.let { "#%08X".format(it) } ?: bgDesc(v.background).replace(' ', '_').take(16)
                "${v.javaClass.simpleName.take(16)} ${v.width}x${v.height}@${loc[0]},${loc[1]} s=${"%.2f".format(v.scaleX)} a=${"%.2f".format(v.alpha)} bg=$col"
            }
            val bsig = "$isClose|$bigTop"
            if (bsig != lastGapBigSig) {
                lastGapBigSig = bsig
                if (gapBigLoggedCnt.incrementAndGet() <= 8) traceKey(("gaptree big $stage " + bigTop).take(420))
            }
        } catch (e: Throwable) {
            gapTreeErr = "$stage:${e.javaClass.simpleName}:${(e.message ?: "").take(40)}"
        }
    }

    /** 浅白/半透明白（含 #AAFFFFFF、#40FFFFFF 等），供间隙只读扫描用；不改色。 */
    private fun gapWhiteishColor(d: Drawable?): Int? {
        if (d == null) return null
        val c = runCatching {
            if (d is android.graphics.drawable.BitmapDrawable) avgBitmapColor(d)
            else collectDrawableColor(d)
        }.getOrNull() ?: return null
        val a = (c ushr 24) and 0xFF
        if (a < 8) return null
        val r = (c ushr 16) and 0xFF
        val g = (c ushr 8) and 0xFF
        val b = c and 0xFF
        val mn = minOf(r, g, b)
        val mx = maxOf(r, g, b)
        return if (mn >= 170 && mx - mn <= 70) c else null
    }

    /** dev-1157 §19.310：间隙段只读 dump Connectivity 磁贴子树（类名/resName/屏幕坐标/尺寸/scale/alpha/可见/bg 色），看长按期间是否有白预览层。 */
    private fun gapTileSubtreeDump(stage: String) {
        runCatching {
            val tile = qsTileTargets.firstOrNull {
                it.isAttachedToWindow && it.javaClass.simpleName.contains("Connectivity")
            } ?: return
            fun desc(v: View): String {
                val loc = IntArray(2)
                runCatching { v.getLocationOnScreen(loc) }
                val col = runCatching { collectDrawableColor(v.background) }.getOrNull()
                val bg = if (col != null) "#%08X".format(col) else bgDesc(v.background).replace(' ', '_').take(18)
                val rn = runCatching { resName(v) }.getOrDefault("")
                return "${v.javaClass.simpleName.take(18)}${if (rn.isNotEmpty()) ":" + rn.take(14) else ""} " +
                    "${v.width}x${v.height}@${loc[0]},${loc[1]} s=${"%.2f".format(v.scaleX)} a=${"%.2f".format(v.alpha)} " +
                    "${if (v.isShown) "v1" else "v0"} bg=$bg"
            }
            val sb = StringBuilder()
            sb.append("tile=").append(desc(tile)).append(" | ^")
            var p = tile.parent as? View
            var g = 0
            while (p != null && g < 3) {
                sb.append(p.javaClass.simpleName.take(14)).append("$")
                p = p.parent as? View
                g++
            }
            sb.append(" | ch=")
            val q = ArrayDeque<Pair<View, Int>>()
            q.add(tile to 0)
            var n = 0
            while (q.isNotEmpty() && n < 10) {
                val (v, d) = q.removeFirst()
                if (v !== tile) {
                    sb.append("$d>").append(desc(v)).append(" ; ")
                    n++
                }
                if (v is ViewGroup && d < 3) {
                    for (i in 0 until minOf(v.childCount, 8)) {
                        val c = v.getChildAt(i) ?: continue
                        q.add(c to d + 1)
                    }
                }
            }
            val sig = sb.toString()
            if (sig == lastGapTileSig) return
            lastGapTileSig = sig
            if (gapTileDumpLoggedCnt.incrementAndGet() <= 6) {
                traceKey(("gaptile $stage " + sig).take(420))
            }
        }
    }

    /** dev-1159 §19.312：间隙段只读屏幕像素采样——独立线程跑 screencap raw（先直连 /system/bin/screencap，失败回退 su -c screencap），不落盘，解析 RGBA 统计均色/浅白占比/浅白网格外接框/详情卡区均色。 */
    private fun gapPixelProbe(stage: String) {
        // dev-1161 §19.314：su 已确认 EACCES；每手势只探一次 direct screencap。
        val seq = traceGestureSeq
        if (gapPxDirectTriedSeq == seq) return
        gapPxDirectTriedSeq = seq
        if (!gapPxBusy.compareAndSet(false, true)) return
        runCatching {
            gapPxExec.execute {
                try {
                    if (seq == traceGestureSeq) runCatching { gapScreenCaptureSample(stage) }
                } finally {
                    gapPxBusy.set(false)
                }
            }
        }.onFailure { gapPxBusy.set(false) }
    }

    /** 跑一次 `screencap`（raw RGBA），返回 (bytes|null, via)。带 2 秒看门狗，防止子进程卡死。 */
    private fun gapExecRaw(cmd: Array<String>): Pair<ByteArray?, String> {
        var proc: Process? = null
        try {
            val pb = ProcessBuilder(*cmd)
            proc = pb.start()
            val p = proc
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            Thread {
                val until = SystemClock.uptimeMillis() + 2000L
                while (!finished.get() && SystemClock.uptimeMillis() < until) {
                    runCatching { Thread.sleep(40) }
                }
                if (!finished.get()) runCatching { p.destroyForcibly() }
            }.apply { isDaemon = true; start() }
            val inp = p.inputStream
            val bos = java.io.ByteArrayOutputStream(1024 * 1024)
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                bos.write(buf, 0, n)
                if (bos.size() > 40 * 1024 * 1024) break
            }
            finished.set(true)
            val rc = runCatching { p.waitFor(600, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
            val bytes = bos.toByteArray()
            if (bytes.size > 4096) return bytes to "rc=$rc size=${bytes.size}"
            return null to "small(${bytes.size})"
        } catch (e: Throwable) {
            // dev-1160：把异常 message 带出来，区分“找不到 su/权限拒绝/其它”。
            return null to "ERR:${e.javaClass.simpleName}:${(e.message ?: "").take(36)}"
        } finally {
            runCatching { proc?.destroyForcibly() }
        }
    }

    /** 解析 screencap raw 头（w,h,format[,…]），头长由总长度反推；返回 (w,h,format,headerBytes) 或 null。 */
    private fun gapParseRawHeader(raw: ByteArray): IntArray? {
        if (raw.size < 64) return null
        fun le(i: Int) = (raw[i].toInt() and 0xFF) or ((raw[i + 1].toInt() and 0xFF) shl 8) or
            ((raw[i + 2].toInt() and 0xFF) shl 16) or ((raw[i + 3].toInt() and 0xFF) shl 24)
        val w = le(0)
        val h = le(4)
        val fmt = le(8)
        if (w < 100 || w > 5000 || h < 100 || h > 8000) return null
        val hdr = raw.size - w * h * 4
        if (hdr < 12 || hdr > 64) return null
        return intArrayOf(w, h, fmt, hdr)
    }

    private fun gapScreenCaptureSample(stage: String) {
        val t0 = SystemClock.uptimeMillis()
        var raw: ByteArray? = null
        var via = ""
        val fail = StringBuilder()
        // dev-1161 §19.314：su 已确认 EACCES（error=13 Permission denied），只保留 direct 一次探测。
        val (b, info) = gapExecRaw(arrayOf("/system/bin/screencap"))
        if (b != null) {
            raw = b; via = "direct($info)"
        } else {
            fail.append("direct:$info")
        }
        if (raw == null) {
            val f = "fail $stage ${fail.toString().take(150)}"
            gapPxApiTxt = f.take(300)
            if (gapPxLoggedCnt.incrementAndGet() <= 8) traceKey(("gappx " + f).take(200))
            return
        }
        val hd = gapParseRawHeader(raw)
        if (hd == null) {
            val f = "fail parse size=${raw.size}"
            gapPxApiTxt = f
            if (gapPxLoggedCnt.incrementAndGet() <= 8) traceKey(("gappx $stage " + f).take(200))
            return
        }
        val w = hd[0]; val h = hd[1]; val fmt = hd[2]; val hdr = hd[3]
        // RGBA_8888=1 → R,G,B,A；BGRA_8888(5)/RGBX(2) 按 B,G,R,A；其余按 RGBA
        val bgra = fmt == 2 || fmt == 5
        val oR = if (bgra) 2 else 0
        val oB = if (bgra) 0 else 2
        // 网格 40px；统计全屏均色、浅白占比、浅白格外接框、详情卡区（居中 980x1408 比例）均色
        val cell = 40
        val cols = (w + cell - 1) / cell
        val rows = (h + cell - 1) / cell
        val cellLight = IntArray(cols * rows)
        val cellTot = IntArray(cols * rows)
        val cardL = w * 50 / 1080; val cardR = w * 1030 / 1080
        val cardT = h * 496 / 2400; val cardB = h * 1904 / 2400
        var sr = 0L; var sg = 0L; var sb = 0L; var cnt = 0L; var light = 0L
        var cr = 0L; var cg = 0L; var cb = 0L; var ccnt = 0L
        var center = 0
        var y = 0
        while (y < h) {
            val rowBase = hdr + y * w * 4
            var x = 0
            while (x < w) {
                val i = rowBase + x * 4
                val r = raw[i + oR].toInt() and 0xFF
                val g = raw[i + 1].toInt() and 0xFF
                val b = raw[i + oB].toInt() and 0xFF
                sr += r; sg += g; sb += b; cnt++
                val isLight = minOf(r, g, b) >= 200
                if (isLight) light++
                val ci = (y / cell) * cols + (x / cell)
                cellTot[ci]++
                if (isLight) cellLight[ci]++
                if (x >= cardL && x < cardR && y >= cardT && y < cardB) {
                    cr += r; cg += g; cb += b; ccnt++
                }
                if (x == w / 2 && y == h / 2) center = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                x++
            }
            y++
        }
        // 浅白格：格内 ≥50% 浅白像素；外接框
        var bx0 = Int.MAX_VALUE; var by0 = Int.MAX_VALUE; var bx1 = -1; var by1 = -1; var lc = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            val ci = r * cols + c
            val t = cellTot[ci]
            if (t > 0 && cellLight[ci] * 2 >= t) {
                lc++
                if (c < bx0) bx0 = c
                if (c > bx1) bx1 = c
                if (r < by0) by0 = r
                if (r > by1) by1 = r
            }
        }
        val bbox = if (lc > 0) "${bx0 * cell},${by0 * cell}-${(bx1 + 1) * cell},${(by1 + 1) * cell}" else "-"
        val dt = if (gestureDownAt > 0L) SystemClock.uptimeMillis() - gestureDownAt else -1L
        val ms = SystemClock.uptimeMillis() - t0
        val txt = "gappx $stage ${w}x$h via=$via at=+${dt}ms t=${ms}ms " +
            "avg=${"%.0f".format(sr.toDouble() / cnt)},${"%.0f".format(sg.toDouble() / cnt)},${"%.0f".format(sb.toDouble() / cnt)} lt=${light * 100 / cnt}% " +
            "card=${if (ccnt > 0) "${"%.0f".format(cr.toDouble() / ccnt)},${"%.0f".format(cg.toDouble() / ccnt)},${"%.0f".format(cb.toDouble() / ccnt)}" else "-"} " +
            "ctr=" + "#%08X".format(center) + " lcells=$lc bbox=$bbox"
        gapPxApiTxt = "ok $stage via=$via t=${ms}ms lcells=$lc bbox=$bbox"
        if (txt != lastGapPxTxt) {
            lastGapPxTxt = txt
            if (gapPxLoggedCnt.incrementAndGet() <= 16) traceKey(txt.take(230))
        }
    }

    /**
     * dev-1163 §19.316：后台单发只读 PixelCopy——只在「展后+150ms」一拍、只抓详情窗(D)。
     * 整条链路（createBitmap / PixelCopy.request / gapPx2Stat / recycle）都在后台线程（bc-gappx 执行、bc-gappx2 回调），
     * 全局 gapPx2Busy 互斥（同一时刻最多 1 张）、每手势最多 1 张；600ms 超时只报 tmo600、不 recycle。
     */
    private fun gapPixelCopyProbe(stage: String) {
        runCatching {
            // dev-1165 §19.318：每手势最多 3 拍，拍点 展后+60/+150/+260（仅 D 详情窗）。
            if (stage != "展后+60" && stage != "展后+150" && stage != "展后+260") return
            val seq = traceGestureSeq
            if (gapPx2ShotSeq != seq) {
                gapPx2ShotSeq = seq
                gapPx2ShotCnt.set(0)
            }
            if (gapPx2ShotCnt.get() >= 3) return
            if (!gapPx2Busy.compareAndSet(false, true)) {
                // dev-1166 §19.319：上一张还没回来 → 记一笔 skip-busy，便于判断 3 拍是否被挤掉。
                gapPx2Emit(stage, "S", "skip-busy")
                return
            }
            val root = lastDetailDecor
            if (root == null || !root.isAttachedToWindow) {
                gapPx2Busy.set(false)
                gapPx2Emit(stage, "S", "skip-noroot")
                return
            }
            gapPx2ShotCnt.incrementAndGet()
            gapPxExec.execute { gapPx2ShotBg(stage, root) }
        }
    }

    /** dev-1163：bc-gappx 后台线程执行单发 PixelCopy（回调落在 bc-gappx2 只做计数，统计/回收回本线程）。 */
    private fun gapPx2ShotBg(stage: String, root: View) {
        var bmp: android.graphics.Bitmap? = null
        try {
            val ww = root.width; val wh = root.height
            val win = gapPx2ResolveWindow(root)
            val wi = gapPx2WinInfo(root, win)
            val wkey = "D $wi"
            gapPx2WinTxt = "$stage $wi"
            if (wkey != lastGapPx2Win) {
                lastGapPx2Win = wkey
                if (gapPx2WinLogged.incrementAndGet() <= 8) traceKey("px2win $stage $wkey".take(300))
            }
            if (win == null || ww < 100 || wh < 100) {
                gapPx2Emit(stage, "D", "D nowin(${ww}x$wh) $wi")
                return
            }
            val b = runCatching {
                android.graphics.Bitmap.createBitmap(ww, wh, android.graphics.Bitmap.Config.ARGB_8888)
            }.getOrNull()
            if (b == null) {
                gapPx2Emit(stage, "D", "D bmp=null")
                return
            }
            bmp = b
            val latch = java.util.concurrent.CountDownLatch(1)
            val codeRef = java.util.concurrent.atomic.AtomicInteger(-1)
            var bad = false
            runCatching {
                android.view.PixelCopy.request(win, android.graphics.Rect(0, 0, ww, wh), b,
                    { code ->
                        codeRef.set(code)
                        latch.countDown()
                    }, gapPx2CbHandler)
            }.onFailure { e ->
                bad = true
                gapPx2Emit(stage, "D", "D fail:${e.javaClass.simpleName}:${(e.message ?: "").take(120)}")
            }
            if (bad) {
                runCatching { b.recycle() }
                return
            }
            val arrived = runCatching { latch.await(600L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!arrived) {
                // 超时不 recycle（渲染线程可能仍在写位图），交给 GC。
                gapPx2Emit(stage, "D", "D $ww x $wh tmo600")
                return
            }
            val code = codeRef.get()
            if (code == android.view.PixelCopy.SUCCESS) {
                val r = gapPx2Stat(b)
                gapPx2Emit(stage, "D", "D $ww x $wh $r")
                // dev-1165 §19.318：该拍出现浅白块（lc>0）→ 立刻在主线程只读扫详情 DecorView 树里的白底/白前景 View（白源=）。
                if (!r.contains(" lc=0 ")) {
                    // dev-1167 §19.320：带精确白块包围盒（pb=）→ 扫与该白块相交的详情窗内 View（含 bgDesc/ImageView.drawable），找是谁在画白。
                    val pb = runCatching {
                        java.util.regex.Pattern.compile("pb=(\\d+),(\\d+)-(\\d+),(\\d+)").matcher(r).let { m ->
                            if (m.find()) intArrayOf(m.group(1)!!.toInt(), m.group(2)!!.toInt(), m.group(3)!!.toInt(), m.group(4)!!.toInt()) else null
                        }
                    }.getOrNull()
                    val rt = root
                    runCatching { mainHandler.post { runCatching { gapPx2WhiteFinder(stage, rt, pb) } } }
                    runCatching { mainHandler.post { runCatching { gapOverlayProbe("$stage 后", rt) } } }
                }
            } else {
                gapPx2Emit(stage, "D", "D $ww x $wh fail:code=$code")
            }
            runCatching { b.recycle() }
        } catch (t: Throwable) {
            gapPx2Emit(stage, "D", "D err:${t.javaClass.simpleName}:${(t.message ?: "").take(60)}")
        } finally {
            gapPx2Busy.set(false)
        }
    }

    /** dev-1161：专用选窗——先从 DecorView(root) 自身字段找 decorView===root 的 Window，找不到再退回 findWindowOf。 */
    private fun gapPx2ResolveWindow(root: View): android.view.Window? {
        var c: Class<*>? = root.javaClass
        var depth = 0
        while (c != null && c != Any::class.java && depth < 8) {
            val fs = runCatching { c!!.declaredFields }.getOrDefault(emptyArray())
            for (f in fs) {
                if (!android.view.Window::class.java.isAssignableFrom(f.type)) continue
                val w = runCatching { f.isAccessible = true; f.get(root) as? android.view.Window }.getOrNull() ?: continue
                if (runCatching { w.decorView === root }.getOrDefault(false)) return w
            }
            c = c.superclass
            depth++
        }
        return runCatching { findWindowOf(root) }.getOrNull()
    }

    /** dev-1161：选窗诊断串（类名 / decorView 一致 / viewRootImpl / 硬件加速 / 已附着）。 */
    private fun gapPx2WinInfo(root: View, win: android.view.Window?): String {
        val cls = win?.javaClass?.simpleName ?: "-"
        val dec = if (win != null && runCatching { win.decorView === root }.getOrDefault(false)) 1 else 0
        val vri = if (runCatching { root.javaClass.getMethod("getViewRootImpl").invoke(root) != null }.getOrDefault(false)) 1 else 0
        val hw = if (runCatching { root.isHardwareAccelerated }.getOrDefault(false)) 1 else 0
        val att = if (root.isAttachedToWindow) 1 else 0
        return "win=$cls dec=$dec vri=$vri hw=$hw att=$att"
    }

    /** dev-1161：单个窗口采样结果落事件环（≤40 条）与 summary 像素2=（同 stage 多窗拼接）。 */
    private fun gapPx2Emit(stage: String, tag: String, text: String) {
        runCatching {
            // dev-1165 §19.318：同一手势内 3 拍（展后+60/+150/+260）累加，不再按 stage 覆盖；换手势清空，总长 300。
            synchronized(gapPx2Entries) {
                if (gapPx2EntriesSeq != traceGestureSeq) {
                    gapPx2EntriesSeq = traceGestureSeq
                    gapPx2Entries.clear()
                }
                gapPx2Entries.addLast("$stage ${text.take(150)}")
                while (gapPx2Entries.size > 4) gapPx2Entries.removeFirst()
                gapPx2Summary = gapPx2Entries.joinToString(" ; ").take(300)
            }
            val txt = "px2 $stage $text"
            if (txt != lastGapPx2Txt) {
                lastGapPx2Txt = txt
                if (gapPx2LoggedCnt.incrementAndGet() <= 60) traceKey(txt.take(420))
            }
        }
    }

    /**
     * dev-1165 §19.318 / dev-1167 §19.320：白块找源——在详情窗 DecorView 树内只读扫描（只写 summary 白源=）。
     * region==null：可见且 bg/fg 为白系（gapWhiteishColor）的大 View（≥120）。
     * region!=null（像素级白块包围盒 x0,y0-x1,y1）：列出**与该白块相交**的可见 View（≥80）及其 bgDesc / ImageView.drawable，用来找是谁在画白（bg null 的自绘/位图/ImageView 都在列）。
     */
    private fun gapPx2WhiteFinder(stage: String, root: View, region: IntArray? = null) {
        runCatching {
            val out = ArrayList<String>(5)
            val q = ArrayDeque<View>()
            q.add(root)
            var n = 0
            var total = 0
            while (q.isNotEmpty() && n < 1200 && total < 2400 && out.size < 5) {
                val v = q.removeFirst()
                n++
                total++
                if (v.javaClass.name.contains("MediaGlassLayerView")) continue
                if (v.isShown) {
                    val w = v.width; val h = v.height
                    if (w >= 80 && h >= 80) {
                        val loc = IntArray(2); runCatching { v.getLocationOnScreen(loc) }
                        if (region == null) {
                            if (w >= 120 && h >= 120) {
                                val bgCol = gapWhiteishColor(v.background)
                                val fgCol = gapWhiteishColor(v.foreground)
                                if (bgCol != null || fgCol != null) {
                                    val rn = runCatching { resName(v) }.getOrDefault("")
                                    out.add("${v.javaClass.simpleName.take(20)}${if (rn.isNotEmpty()) ":$rn" else ""} ${w}x$h@${loc[0]},${loc[1]} " +
                                        "a=${"%.2f".format(v.alpha)}" +
                                        (bgCol?.let { " bg=#%08X".format(it) } ?: "") +
                                        (fgCol?.let { " fg=#%08X".format(it) } ?: ""))
                                }
                            }
                        } else if (loc[0] < region[2] && loc[0] + w > region[0] && loc[1] < region[3] && loc[1] + h > region[1]) {
                            val rn = runCatching { resName(v) }.getOrDefault("")
                            val bd = bgDesc(v.background).replace(' ', '_').take(22)
                            var dr = ""
                            if (v is android.widget.ImageView) {
                                val d = v.drawable
                                val dc = runCatching { collectDrawableColor(d) }.getOrNull()
                                dr = " dr=" + (d?.javaClass?.simpleName?.take(16) ?: "null") + (dc?.let { "#%08X".format(it) } ?: "")
                            }
                            val wf = if (gapWhiteishColor(v.background) != null || gapWhiteishColor(v.foreground) != null ||
                                (v is android.widget.ImageView && gapWhiteishColor(v.drawable) != null)) " 白" else ""
                            out.add("${v.javaClass.simpleName.take(18)}${if (rn.isNotEmpty()) ":$rn" else ""} ${w}x$h@${loc[0]},${loc[1]} " +
                                "s=${"%.2f".format(v.scaleX)} a=${"%.2f".format(v.alpha)} bg=$bd$dr$wf")
                        }
                    }
                }
                if (v is ViewGroup) {
                    val lim = minOf(v.childCount, 36)
                    for (i in 0 until lim) q.add(v.getChildAt(i))
                }
            }
            // dev-1166 §19.319：同手势最多留 3 条，换手势清空。
            val entry = "$stage hit=${out.size}/$total ${if (out.isEmpty()) "无" else out.joinToString(" ; ")}"
            synchronized(gapPx2WhiteEntries) {
                if (gapPx2WhiteSeq != traceGestureSeq) {
                    gapPx2WhiteSeq = traceGestureSeq
                    gapPx2WhiteEntries.clear()
                }
                gapPx2WhiteEntries.addLast(entry.take(240))
                while (gapPx2WhiteEntries.size > 3) gapPx2WhiteEntries.removeFirst()
                gapPx2WhiteTxt = gapPx2WhiteEntries.joinToString(" ‖ ").take(420)
            }
        }
    }

    /** dev-1169 §19.322：判断 drawable 是否是 Flyme 转场 ghost 的 bg（类名含 GhostedViewTransition）。 */
    private fun isGhostBgDrawable(d: Drawable?): Boolean {
        if (d == null) return false
        val sn = d.javaClass.simpleName
        val fn = d.javaClass.name
        return sn.contains("GhostedViewTransition") || fn.contains("GhostedViewTransition")
    }

    /** dev-1169：递归给 drawable（LayerDrawable/DrawableWrapper 内层 + 自身）设 #74D9A9E3 SRC_IN 滤色；返回新设个数。 */
    private fun ghostTintOne(d: Drawable?): Int {
        if (d == null) return 0
        var n = 0
        runCatching {
            when (d) {
                is android.graphics.drawable.LayerDrawable ->
                    for (i in 0 until d.numberOfLayers) n += ghostTintOne(d.getDrawable(i))
                is android.graphics.drawable.DrawableWrapper -> n += ghostTintOne(d.drawable)
            }
        }
        runCatching {
            if (d.colorFilter == null) {
                d.colorFilter = ghostTintFilter
                synchronized(ghostTintedDrawables) { ghostTintedDrawables.add(d) }
                n++
            }
        }
        return n
    }

    private fun ghostTintDrawable(d: Drawable, where: String): Int {
        val applied = runCatching { ghostTintOne(d) }.getOrDefault(0)
        if (applied > 0) {
            ghostTintCnt.incrementAndGet()
            runCatching {
                ghostTintTxt = ("改${ghostTintCnt.get()}/见${ghostSeenCnt.get()} 色$applied " +
                    "${d.javaClass.name.take(56)} $where").take(200)
                traceKey("ghost改D $where 色=$applied ${d.javaClass.name.take(48)}")
            }
        }
        return applied
    }

    /** dev-1169：overlay 里的 ghost 视图（bg 类名含 GhostedViewTransition）→ bg 设滤色；首次见到/改色写 ghostTintTxt+trace。 */
    private fun ghostTintUnit(v: View?, where: String): Boolean {
        val bg = v?.background ?: return false
        if (!isGhostBgDrawable(bg)) return false
        val firstSeen = synchronized(ghostSeenViews) { ghostSeenViews.add(v) }
        if (firstSeen) ghostSeenCnt.incrementAndGet()
        val applied = runCatching { ghostTintOne(bg) }.getOrDefault(0)
        if (applied > 0) ghostTintCnt.incrementAndGet()
        if (applied > 0 || firstSeen) {
            runCatching {
                val loc = IntArray(2); runCatching { v.getLocationOnScreen(loc) }
                ghostTintTxt = ("见${ghostSeenCnt.get()}/改${ghostTintCnt.get()} 色$applied " +
                    "${bg.javaClass.name.take(56)} ${v.width}x${v.height}@${loc[0]},${loc[1]} $where").take(200)
                traceKey("ghost改 $where 色=$applied ${bg.javaClass.name.take(48)} ${v.width}x${v.height}@${loc[0]},${loc[1]}")
            }
        }
        return applied > 0
    }

    /**
     * dev-1168 §19.321：只读 ViewOverlay 探针——Android 共享元素转场的 GhostView 是 add 到 DecorView 的 ViewOverlay 里（不在 View 树），
     * 若白块是磁贴快照的 GhostView，就会在这里现形。遍历 D 树每个 View 的 getOverlay()（反射 mOverlayViewGroup 的 children），列非空 overlay 条目。
     */
    private fun gapOverlayProbe(stage: String, root: View) {
        runCatching {
            val out = ArrayList<String>(4)
            val q = ArrayDeque<View>()
            q.add(root)
            var n = 0
            var ovHit = 0
            while (q.isNotEmpty() && n < 300 && out.size < 5) {
                val v = q.removeFirst()
                n++
                if (v is ViewGroup) {
                    val lim = minOf(v.childCount, 36)
                    for (i in 0 until lim) q.add(v.getChildAt(i))
                }
                val ov = runCatching { v.overlay }.getOrNull() ?: continue
                val vg = runCatching {
                    var f: java.lang.reflect.Field? = null
                    var c: Class<*>? = ov.javaClass
                    while (c != null && c != Any::class.java && f == null) {
                        f = runCatching { c!!.getDeclaredField("mOverlayViewGroup") }.getOrNull()
                        c = c.superclass
                    }
                    if (f != null) { f.isAccessible = true; f.get(ov) as? ViewGroup } else null
                }.getOrNull() ?: continue
                val cnt = runCatching { vg.childCount }.getOrDefault(0)
                if (cnt > 0) {
                    ovHit += cnt
                    for (i in 0 until minOf(cnt, 4)) {
                        val ch = runCatching { vg.getChildAt(i) }.getOrNull() ?: continue
                        // dev-1169：兜底——拍点时还见到没上色的 ghost 就补上色
                        runCatching { ghostTintUnit(ch, "ov:$stage") }
                        val loc = IntArray(2); runCatching { ch.getLocationOnScreen(loc) }
                        out.add("${v.javaClass.simpleName.take(12)}.ov[${ch.javaClass.name.take(34)}] ${ch.width}x${ch.height}@${loc[0]},${loc[1]} " +
                            "a=${"%.2f".format(ch.alpha)} s=${"%.2f".format(ch.scaleX)} v=${ch.visibility} bg=${bgDesc(ch.background).replace(' ', '_').take(56)}")
                    }
                }
            }
            val entry = "$stage n=$n ov=$ovHit ${if (out.isEmpty()) "无" else out.joinToString(" ; ")}"
            synchronized(gapOverlayEntries) {
                if (gapOverlaySeq != traceGestureSeq) {
                    gapOverlaySeq = traceGestureSeq
                    gapOverlayEntries.clear()
                }
                gapOverlayEntries.addLast(entry.take(240))
                while (gapOverlayEntries.size > 3) gapOverlayEntries.removeFirst()
                gapOverlayTxt = gapOverlayEntries.joinToString(" ‖ ").take(420)
            }
        }
    }

    /** dev-1161：关键段白树命中拼 summary（最近 2 条，≤420 字）。 */
    private fun gapTreeHitSummary(): String {
        val list = synchronized(gapTreeHitList) { gapTreeHitList.toList() }
        if (list.isEmpty()) return ""
        return list.takeLast(2).joinToString(" ‖ ").take(420)
    }

    /** dev-1161：回收时序打点（相对 UP 毫秒）：rmv=removeView / wbg=windowBg 还原 / mint=morphTint 还原。 */
    private fun gapCloseMark(tag: String) {
        val up = gapCloseUpAt
        if (up <= 0L) return
        // dev-1163 §19.316：只认同一次手势的 UP 基准，避免下一次触摸/上一手势残留污染。
        if (gapCloseUpSeq != traceGestureSeq) return
        val dt = SystemClock.uptimeMillis() - up
        if (dt !in 0L..4000L) return
        gapCloseTimelineTxt = (gapCloseTimelineTxt + "$tag=+${dt}ms ").take(220)
    }

    /** dev-1160：按 ≤180×240 网格抽样统计位图：avg=r,g,b / lt=浅白% / lc=浅白格数 / bbox / ctr。 */
    private fun gapPx2Stat(bmp: android.graphics.Bitmap): String {
        val w = bmp.width; val h = bmp.height
        val stepX = maxOf(1, w / 180)
        val stepY = maxOf(1, h / 240)
        val cols = 18; val rows = 24
        val cellTot = IntArray(cols * rows); val cellLight = IntArray(cols * rows)
        val row = IntArray(w)
        var sr = 0L; var sg = 0L; var sb2 = 0L; var cnt = 0L; var light = 0L
        var lr = 0L; var lg = 0L; var lb = 0L
        // dev-1167 §19.320：浅白像素的精确包围盒（像素级，非网格量化）。
        var lminx = Int.MAX_VALUE; var lminy = Int.MAX_VALUE; var lmaxx = -1; var lmaxy = -1
        var center = 0
        var y = 0
        while (y < h) {
            val ok = runCatching { bmp.getPixels(row, 0, w, 0, y, w, 1); true }.getOrDefault(false)
            if (!ok) break
            if (center == 0 && kotlin.math.abs(y - h / 2) <= stepY) center = (0xFF shl 24) or (row[w / 2] and 0xFFFFFF)
            var x = 0
            while (x < w) {
                val p = row[x]
                val r = (p ushr 16) and 0xFF; val g = (p ushr 8) and 0xFF; val b = p and 0xFF
                sr += r; sg += g; sb2 += b; cnt++
                val isLight = minOf(r, g, b) >= 200
                if (isLight) {
                    light++; lr += r; lg += g; lb += b
                    if (x < lminx) lminx = x
                    if (x > lmaxx) lmaxx = x
                    if (y < lminy) lminy = y
                    if (y > lmaxy) lmaxy = y
                }
                val ci = (y * rows / h) * cols + (x * cols / w)
                cellTot[ci]++
                if (isLight) cellLight[ci]++
                x += stepX
            }
            y += stepY
        }
        if (cnt <= 0) return "empty"
        var bx0 = Int.MAX_VALUE; var by0 = Int.MAX_VALUE; var bx1 = -1; var by1 = -1; var lc = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            val ci = r * cols + c
            val t = cellTot[ci]
            if (t > 0 && cellLight[ci] * 2 >= t) {
                lc++
                if (c < bx0) bx0 = c
                if (c > bx1) bx1 = c
                if (r < by0) by0 = r
                if (r > by1) by1 = r
            }
        }
        val bbox = if (lc > 0) "${bx0 * w / cols},${by0 * h / rows}-${(bx1 + 1) * w / cols},${(by1 + 1) * h / rows}" else "-"
        // dev-1164 §19.317：修 dev-1160 遗留的 format 串——"lt=…% lc=" 里的裸 % 被当成转换符（UnknownFormatConversionException: 'l'），
        // 改为分段 format，不再把含 % 的整句丢给 String.format。
        val avgTxt = "%.0f,%.0f,%.0f".format(sr.toDouble() / cnt, sg.toDouble() / cnt, sb2.toDouble() / cnt)
        val ctrTxt = "#%08X".format(center)
        // dev-1166 §19.319：浅白像素的平均色（lrgb）与 bbox 中心实际像素（bc），用来区分 #FFFFFFFF/#AAFFFFFF/#D9A9E3。
        val lrgbTxt = if (light > 0) " lrgb=${"%.0f".format(lr.toDouble() / light)},${"%.0f".format(lg.toDouble() / light)},${"%.0f".format(lb.toDouble() / light)}" else ""
        val bcTxt = if (lc > 0) {
            val px = runCatching {
                val bx = ((bx0 + bx1 + 1) * w / (2 * cols)).coerceIn(0, w - 1)
                val by = ((by0 + by1 + 1) * h / (2 * rows)).coerceIn(0, h - 1)
                (0xFF shl 24) or (bmp.getPixel(bx, by) and 0xFFFFFF)
            }.getOrDefault(0)
            " bc=#%08X".format(px)
        } else ""
        val pbTxt = if (lc > 0 && lmaxx >= 0) " pb=$lminx,$lminy-$lmaxx,$lmaxy" else ""
        return "avg=$avgTxt lt=${light * 100 / cnt}% lc=$lc bbox=$bbox ctr=$ctrTxt$lrgbTxt$bcTxt$pbTxt"
    }

    /** dev-1159 §19.312 / dev-1160 §19.313：间隙每拍只读——列「详情窗根 D / 遮罩根 S / 手势新增根 G」子树内被缩放/半透的可见大 View（找“放大中的那张卡”），结果只写 summary 形变层=（不再逐拍进事件环）。 */
    private fun gapMorphLayerProbe(stage: String) {
        runCatching {
            val dm = android.content.res.Resources.getSystem().displayMetrics
            val winArea = maxOf(1L, (dm?.widthPixels ?: 1080).toLong() * (dm?.heightPixels ?: 2400))
            val minArea = winArea * 1L / 100L
            val roots = ArrayList<Pair<String, View>>(3)
            val seenRoots = java.util.IdentityHashMap<View, Boolean>()
            fun addRoot(tag: String, r: View?) {
                if (r == null || !r.isAttachedToWindow) return
                if (seenRoots.put(r, true) == null) roots.add(tag to r)
            }
            addRoot("D", lastDetailDecor)
            addRoot("S", shadeRoot ?: qsShadeRootCached)
            for (g in gestureScanRoots) addRoot("G", g)
            if (roots.isEmpty()) return
            val out = ArrayList<String>(10)
            val seen = HashSet<String>()
            var n = 0
            var total = 0
            for ((rtag, base) in roots) {
                if (base.javaClass.name.contains("MediaGlassLayerView")) continue
                val rw = base.width; val rh = base.height
                if (rw >= 100 && rh >= 100) {
                    val rsx = base.scaleX; val rsy = base.scaleY
                    val rScaled = kotlin.math.abs(rsx - 1f) > 0.02f || kotlin.math.abs(rsy - 1f) > 0.02f
                    val rSemi = base.alpha < 0.95f || !base.isShown
                    if (rScaled || rSemi) {
                        if (seen.add("$rtag:ROOT")) out.add("$rtag:ROOT:${base.javaClass.simpleName.take(18)} ${rw}x$rh " +
                            "s=${"%.2f".format(rsx)}/${"%.2f".format(rsy)} a=${"%.2f".format(base.alpha)} ${if (base.isShown) "v1" else "v0"}")
                    }
                }
                val q = ArrayDeque<View>()
                q.add(base)
                while (q.isNotEmpty() && n < 1200 && total < 2400 && out.size < 8) {
                    val v = q.removeFirst()
                    n++
                    total++
                    if (v.javaClass.name.contains("MediaGlassLayerView")) continue
                    if (v !== base && v.isShown && v.alpha > 0.05f) {
                        val w = v.width; val h = v.height
                        if (w >= 100 && h >= 100 && w.toLong() * h >= minArea) {
                            val sx = v.scaleX; val sy = v.scaleY
                            val scaled = kotlin.math.abs(sx - 1f) > 0.02f || kotlin.math.abs(sy - 1f) > 0.02f
                            val semi = v.alpha < 0.95f
                            if (scaled || semi) {
                                val loc = IntArray(2); runCatching { v.getLocationOnScreen(loc) }
                                val rn = runCatching { resName(v) }.getOrDefault("")
                                val cn = v.javaClass.simpleName.take(18)
                                if (seen.add("$rtag:$cn:$rn:${w}x$h")) {
                                    val col = gapWhiteishColor(v.background)?.let { "#%08X".format(it) }
                                        ?: bgDesc(v.background).replace(' ', '_').take(14)
                                    out.add("$rtag:$cn${if (rn.isNotEmpty()) ":$rn" else ""} ${w}x$h@${loc[0]},${loc[1]} " +
                                        "s=${"%.2f".format(sx)}/${"%.2f".format(sy)} a=${"%.2f".format(v.alpha)} bg=$col")
                                }
                            }
                        }
                    }
                    if (v is ViewGroup) {
                        val lim = minOf(v.childCount, 36)
                        for (i in 0 until lim) { q.add(v.getChildAt(i)) }
                    }
                }
            }
            gapMorphLayerInfo = "$stage n=$total ${out.joinToString(" ; ")}"
        }.onFailure {
            gapMorphLayerInfo = "$stage ERR:${it.javaClass.simpleName}"
        }
    }

    /** dev-1159 §19.312 / dev-1160 §19.313：间隙每拍只读——Connectivity 磁贴自身姿态与背景（验证“白卡=被放大的磁贴白底”），只写 summary 磁贴探=（不再逐拍进事件环）。 */
    private fun gapTilePoseProbe(stage: String) {
        runCatching {
            val tile = qsTileTargets.firstOrNull { it.javaClass.simpleName.contains("Connectivity") } ?: return
            val loc = IntArray(2); runCatching { tile.getLocationOnScreen(loc) }
            val bg = tile.background
            val col = runCatching { collectDrawableColor(bg) }.getOrNull()
            val txt = "$stage ${tile.javaClass.simpleName.take(18)} ${tile.width}x${tile.height}@${loc[0]},${loc[1]} " +
                "s=${"%.2f".format(tile.scaleX)}/${"%.2f".format(tile.scaleY)} a=${"%.2f".format(tile.alpha)} " +
                "t=${"%.0f".format(tile.translationX)},${"%.0f".format(tile.translationY)} " +
                "${if (tile.isShown) "v1" else "v0"} ${if (tile.isAttachedToWindow) "att1" else "att0"} " +
                "bg=${bg?.javaClass?.simpleName?.take(16) ?: "-"}${col?.let { "#%08X".format(it) } ?: ""}"
            gapTileProbeInfo = txt
        }
    }

    /** dev-1158 §19.311：WM Shell 转场只读 dump（DefaultTransitionHandler.startAnimation 入参 TransitionInfo：type/changes：leash 名/尺寸/mode/snapshot）。 */
    private fun hookShellTransitionTrace(cl: ClassLoader): Int {
        val fn = Hooks.hookFn ?: return 0
        val cn = "com.android.wm.shell.transition.DefaultTransitionHandler"
        val cls = Hooks.findClass(cn, cl) ?: runCatching { Class.forName(cn, false, javaClass.classLoader) }.getOrNull() ?: return 0
        val ms = runCatching { cls.declaredMethods }.getOrNull() ?: return 0
        var n = 0
        for (m in ms) {
            if (m.name != "startAnimation") continue
            val before: (HookParam) -> Unit = lbl@{ p ->
                runCatching {
                    if (shellTransitLoggedCnt.get() >= 6) return@lbl
                    val info = p.args?.firstOrNull { it != null && it.javaClass.name.contains("TransitionInfo") } ?: return@lbl
                    val ic = info.javaClass
                    val sb = StringBuilder()
                    val type = runCatching { ic.getMethod("getType").invoke(info) }.getOrNull()
                    sb.append("type=").append(type).append(" ")
                    val changesRaw = runCatching { ic.getMethod("getChanges").invoke(info) }.getOrNull()
                        ?: runCatching { Hooks.getObjectField(info, "mChanges") }.getOrNull()
                    val changes = ArrayList<Any?>()
                    when (changesRaw) {
                        is Iterable<*> -> for (x in changesRaw) changes.add(x)
                        is Array<*> -> for (x in changesRaw) changes.add(x)
                        else -> runCatching {
                            val sz = changesRaw!!.javaClass.getMethod("size").invoke(changesRaw) as Int
                            val get = changesRaw.javaClass.getMethod("get", Int::class.javaPrimitiveType)
                            for (i in 0 until sz) changes.add(get.invoke(changesRaw, i))
                        }
                    }
                    sb.append("ch=").append(changes.size).append(" ")
                    var i = 0
                    for (ch in changes) {
                        if (ch == null || i >= 4) break
                        i++
                        val cc = ch.javaClass
                        val mode = runCatching { cc.getMethod("getMode").invoke(ch) }.getOrNull()
                        val leap = runCatching { cc.getMethod("getLeash").invoke(ch) as? android.view.SurfaceControl }.getOrNull()
                        val lname = leap?.let { sc -> runCatching { sc.toString().substringAfter("name=").substringBefore(" ").take(28) }.getOrDefault("?") } ?: "-"
                        val snap = runCatching { cc.getMethod("isSnapshot").invoke(ch) }.getOrNull() ?: runCatching { Hooks.getObjectField(ch, "mSnapshot") != null }.getOrNull()
                        val rect = runCatching { cc.getMethod("getEndAbsFrameRect").invoke(ch) }.getOrNull()
                            ?: runCatching { cc.getMethod("getEndAbsBounds").invoke(ch) }.getOrNull()
                        sb.append("[").append(i).append(" m=").append(mode).append(" ").append(lname)
                        if (rect != null) sb.append(" ").append(rect.toString().replace(" ", ""))
                        if (snap == true) sb.append(" snap")
                        sb.append("] ")
                    }
                    shellTransitLoggedCnt.incrementAndGet()
                    traceKey(("transit " + sb.toString()).take(420))
                }.onFailure {
                    if (shellTransitLoggedCnt.incrementAndGet() <= 6) traceKey("transit err:" + it.javaClass.simpleName)
                }
            }
            val ok = runCatching { fn(m, before, null); true }.getOrDefault(false)
            if (ok) n++
        }
        if (n > 0 && shellTransitLoggedCnt.get() == 0 && shellTransitHookedOnce.compareAndSet(false, true)) {
            traceKey("transit hooked=$n")
        }
        return n
    }

    /** dev-1156 §19.309：间隙只读探针——转场图层（starting/snapshot/leash）创建事件（带创建栈）与位移/缩放轨迹。 */
    private fun gapLayerProbe(stage: String) {
        runCatching {
            val ev = SurfaceLayerProbe.drainTransitionEvents()
            if (ev.isNotEmpty() && gapLyrLoggedCnt.incrementAndGet() <= 10) {
                traceKey(("gaplyr $stage " + ev.joinToString(" ｜ ")).take(420))
            }
            val geo = SurfaceLayerProbe.drainTransGeo()
            if (geo.isNotEmpty() && gapPosLoggedCnt.incrementAndGet() <= 12) {
                traceKey(("gaptgeo $stage " + geo.joinToString(" ｜ ")).take(420))
            }
        }
    }

    /** dev-1155：展开间隙（DOWN 起 0~600ms）加密拍点，addView 后自动停。 */
    private fun scheduleGapWhiteOpen() {
        val seq = ++gapWhiteToken
        synchronized(gapWhiteTasks) {
            for (r in gapWhiteTasks) mainHandler.removeCallbacks(r)
            gapWhiteTasks.clear()
        }
        for (d in longArrayOf(60L, 110L, 160L, 210L, 260L, 310L, 350L, 390L, 420L, 460L, 520L, 600L)) {
            val r = Runnable {
                if (seq == gapWhiteToken) {
                    runCatching { gapWindowProbe("展开+$d") }
                    runCatching { gapLayerProbe("展开+$d") }
                    runCatching { gapExcludedTreeProbe("展开+$d") }
                    runCatching { gapTileSubtreeDump("展开+$d") }
                    runCatching { gapTilePoseProbe("展开+$d") }
                    runCatching { gapMorphLayerProbe("展开+$d") }
                    if (d == 110L || d == 310L || d == 520L) runCatching { gapPixelProbe("展开+$d") }
                    runCatching { scanGapWhite("展开+$d") }
                }
            }
            synchronized(gapWhiteTasks) { gapWhiteTasks.add(r) }
            mainHandler.postDelayed(r, d)
        }
    }

    /** dev-1160 §19.313：addView(ty2017) 之后 350ms 形变窗补拍（只读）——展后 +40..+460ms；与前段共用 gapWhiteToken，回收/取消时一并停。 */
    private fun scheduleGapWhiteOpenAfterAdd() {
        val seq = ++gapWhiteToken
        synchronized(gapWhiteTasks) {
            for (r in gapWhiteTasks) mainHandler.removeCallbacks(r)
            gapWhiteTasks.clear()
        }
        // dev-1166 §19.319：补上 +60/+260 两个像素拍点（dev-1165 延迟表漏了 60/260 导致只跑到 +150）；+60/+260 只跑像素拍不重复跑重探针。
        for (d in longArrayOf(40L, 60L, 90L, 150L, 220L, 260L, 300L, 380L, 460L)) {
            val r = Runnable {
                if (seq == gapWhiteToken) {
                    if (d == 60L || d == 260L) {
                        // dev-1167 §19.320：撤掉同拍白源扫描（dev-1166 三次都 hit=0/79，改由拍后带 pb 包围盒的相交扫描给出信息）。
                        runCatching { lastDetailDecor?.let { gapOverlayProbe("展后+$d", it) } }
                        runCatching { gapPixelCopyProbe("展后+$d") }
                    } else {
                        runCatching { gapWindowProbe("展后+$d") }
                        runCatching { gapExcludedTreeProbe("展后+$d") }
                        runCatching { gapTilePoseProbe("展后+$d") }
                        runCatching { gapMorphLayerProbe("展后+$d") }
                        // dev-1163 §19.316：只在展后 +150ms 一拍后台单发 PixelCopy（仅 D 详情窗）。
                        // dev-1165 §19.318：加密为 展后 +60/+150/+260 三拍（每手势最多 3 张，仍后台单发+全局互斥）。
                        if (d == 150L) {
                            runCatching { lastDetailDecor?.let { gapOverlayProbe("展后+150", it) } }
                            runCatching { gapPixelCopyProbe("展后+150") }
                        }
                    }
                }
            }
            synchronized(gapWhiteTasks) { gapWhiteTasks.add(r) }
            mainHandler.postDelayed(r, d)
        }
    }

    /** dev-1155：回收间隙（removeView 起 0~860ms）拍点，closeRestore 后自动停。 */
    private fun scheduleGapWhiteClose() {
        val seq = ++gapWhiteToken
        synchronized(gapWhiteTasks) {
            for (r in gapWhiteTasks) mainHandler.removeCallbacks(r)
            gapWhiteTasks.clear()
        }
        for (d in longArrayOf(32L, 80L, 130L, 190L, 250L, 320L, 400L, 480L, 560L, 660L, 760L, 860L)) {
            val r = Runnable {
                if (seq == gapWhiteToken) {
                    runCatching { gapWindowProbe("回收+$d") }
                    runCatching { gapLayerProbe("回收+$d") }
                    runCatching { gapExcludedTreeProbe("回收+$d") }
                    runCatching { gapTileSubtreeDump("回收+$d") }
                    runCatching { gapTilePoseProbe("回收+$d") }
                    runCatching { gapMorphLayerProbe("回收+$d") }
                    if (d == 80L || d == 250L || d == 400L) {
                        runCatching { gapPixelProbe("回收+$d") }
                        // dev-1162 §19.315：停用 PixelCopy 采样（dev-1161 触发 SystemUI 卡死重启），不再调度。
                    }
                    runCatching { scanGapWhite("回收+$d") }
                }
            }
            synchronized(gapWhiteTasks) { gapWhiteTasks.add(r) }
            mainHandler.postDelayed(r, d)
        }
    }

    private fun cancelGapWhiteTasks() {
        gapWhiteToken++
        synchronized(gapWhiteTasks) {
            for (r in gapWhiteTasks) mainHandler.removeCallbacks(r)
            gapWhiteTasks.clear()
        }
    }

    /** 恢复形变底层原始颜色（关闭/新开详情时统一还原，避免改到系统下一轮动画口径）。 */
    private fun restoreMorphTint() {
        val copy: List<Pair<Drawable, Int>>
        synchronized(morphTintOrig) {
            if (morphTintOrig.isEmpty()) return
            copy = morphTintOrig.entries.map { it.key to it.value }
            morphTintOrig.clear()
        }
        var ok = 0
        inMorphDirectApply = true
        try {
            for ((d, orig) in copy) {
                runCatching {
                    when (d) {
                        is android.graphics.drawable.GradientDrawable -> d.setColor(orig)
                        is android.graphics.drawable.ColorDrawable -> d.setColor(orig)
                    }
                    d.invalidateSelf()
                    ok++
                }
            }
        } finally {
            inMorphDirectApply = false
        }
        traceKey("morphcolor restore n=${copy.size} ok=$ok swaps=$morphTintSwapCnt")
        gapCloseMark("mint")
    }

    /** dev-1144：QS 磁贴/滑块/媒体卡/ghost 共享元素禁止 B4′ 换色（防止把重建后的磁贴白底换珊瑚）。 */
    private fun isQsSwapForbidden(v: View): Boolean {
        var cur: View? = v
        var g = 0
        while (cur != null && g < 5) {
            val current: View = cur
            val cn = current.javaClass.simpleName
            val rn = runCatching { resName(current) }.getOrDefault("")
            if (cn.contains("Connectivity") || cn.contains("QSTile") || cn.contains("QsMedia") ||
                cn.contains("TileView") || cn.contains("LaunchableLinearLayout") ||
                rn.contains("connectivity") || rn.contains("qs_") || rn.contains("quick_settings")
            ) return true
            cur = current.parent as? View
            g++
        }
        return false
    }

    /** dev-1149：关闭已满 900ms、恢复不挂起、且没有真正可见的详情 DecorView 时，才允许做低 alpha 修复。 */
    private fun notifRepairEligible(now: Long): Boolean {
        val closeAt = lastDetailCloseAt
        return closeAt > 0L && now - closeAt >= 900L && !closeRestorePending && !hasVisibleDetailWindow()
    }

    /**
     * dev-1149：绘制路径命中低 alpha 且当前有修复资格时，延后 560ms 复核一次（覆盖面板重开后不再继续绘制的情况）。
     * dev-1150：复核若首次建立 closeLowAlphaSince 而不足 500ms，会自动再排一拍，避免永远差 500ms 直接退出。
     */
    private fun scheduleStuckNotifRecheck(v: View, now: Long) {
        if (!notifRepairEligible(now)) return
        synchronized(stuckNotifRecheck) {
            if (stuckNotifRecheck.containsKey(v)) return
            stuckNotifRecheck[v] = true
        }
        mainHandler.postDelayed({
            synchronized(stuckNotifRecheck) { stuckNotifRecheck.remove(v) }
            val n2 = SystemClock.uptimeMillis()
            if (!notifRepairEligible(n2)) return@postDelayed
            runCatching { maybeRepairStuckNotifAfterClose(v, "follow", n2) }
        }, 560L)
    }

    /**
     * dev-1147：只在详情关闭动画结束后，对持续低 alpha 的通知背景做恢复。
     * dev-1149：资格判定改用 notifRepairEligible（排除常驻 ty2017 拦截窗）。
     */
    private fun maybeRepairStuckNotifAfterClose(v: View, why: String, now: Long): Boolean {
        if (!notifRepairEligible(now)) return false
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE ||
            v.width < 80 || v.height < 40 || !parentVisible(v)
        ) {
            return false
        }
        val first = synchronized(closeLowAlphaSince) {
            closeLowAlphaSince[v] ?: now.also { closeLowAlphaSince[v] = now }
        }
        if (now - first < 500L) {
            // dev-1150：从 0 建立计时或中途重新命中时补排下一拍，满足 500ms 持续门槛后即可恢复。
            scheduleStuckNotifRecheck(v, now)
            return false
        }
        val ok = restoreStuckNotifAlpha(v, why)
        if (ok) synchronized(closeLowAlphaSince) { closeLowAlphaSince.remove(v) }
        return ok
    }

    /** dev-1144：修复卡在低位的通知背景 alpha（mDrawableAlpha / mBackground.alpha），返回是否执行过。 */
    private fun restoreStuckNotifAlpha(v: View, why: String): Boolean {
        val f = fDrawableAlpha ?: return false
        val before = intOf(v, fDrawableAlpha, 255)
        val fOk = runCatching { f.isAccessible = true; f.setInt(v, 255); true }.getOrDefault(false)
        var bgBefore = -1
        val bg = runCatching {
            fNbvBg?.let { it.isAccessible = true; it.get(v) as? Drawable }
        }.getOrNull()
        if (bg != null) {
            bgBefore = runCatching { bg.alpha }.getOrDefault(-1)
            runCatching { bg.alpha = 255 }
        }
        runCatching { v.invalidate() }
        runCatching { (v.parent as? View)?.invalidate() }
        notifRepairInfo = "fix[$why] ${viewTraceId(v)} ${v.width}x${v.height} da=$before->255 fOk=$fOk bgA=$bgBefore->255"
        traceKey("nfix ${notifRepairInfo.take(200)}")
        return fOk
    }

    /** dev-1144：详情收回后 0/150/400/800/1300ms 采样通知行 NBV，卡低 alpha 的立即修复并记日志。 */
    private fun scheduleNotifRestoreCheck() {
        val seq = ++notifCheckToken
        synchronized(notifCheckTasks) {
            for (r in notifCheckTasks) mainHandler.removeCallbacks(r)
            notifCheckTasks.clear()
        }
        for (d in longArrayOf(0L, 150L, 400L, 800L, 1300L, 1800L)) {
            val r = Runnable {
                if (seq != notifCheckToken) return@Runnable
                runCatching { notifRestoreSample(d) }
            }
            synchronized(notifCheckTasks) { notifCheckTasks.add(r) }
            mainHandler.postDelayed(r, d)
        }
    }

    /**
     * dev-1148：从 2040 通知面板窗口树收集 NBV 候选。
     * 不设 1200 节点硬截断（旧值在深层 QS 分支就耗尽，走不到通知区）；跳过 QS 大批量子树，输出节点数与截断标记。
     */
    private fun collectNotifTargetsFromWindows(nbv: Class<*>, out: MutableSet<View>): Pair<Int, Boolean> {
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        val roots = infos.filter { it.second == 2040 }.map { it.first }
            .ifEmpty { listOfNotNull(shadeRoot) }
        var nodes = 0
        var trunc = false
        for (root in roots) {
            val q = ArrayDeque<View>()
            q.add(root)
            while (q.isNotEmpty()) {
                if (nodes >= 12000) { trunc = true; break }
                val v = q.removeFirst()
                nodes++
                if (nbv.isInstance(v)) out.add(v)
                if (v is ViewGroup) {
                    if (isQsBulkSubtree(v)) continue
                    val lim = minOf(v.childCount, 64)
                    for (i in 0 until lim) q.add(v.getChildAt(i))
                }
            }
            if (trunc) break
        }
        return nodes to trunc
    }

    /** dev-1148：QS 顶层大分支（不是通知列表），扫描时整枝跳过，避免耗尽节点预算。 */
    private fun isQsBulkSubtree(v: View): Boolean {
        val rn = runCatching { resName(v) }.getOrDefault("")
        return rn == "mz_qs_root" || rn == "mz_quick_settings_container"
    }

    /** dev-1148：关闭恢复后只 invalidate 通知背景与父容器，触发重新 onDraw 走 AGSL 玻璃；不写 alpha、不改颜色/动画。 */
    private fun invalidateNotifAreaOnClose(why: String): Int {
        val nbv = nbvCls ?: return 0
        val targets = LinkedHashSet<View>()
        synchronized(observedNotifBackgrounds) {
            observedNotifBackgrounds.forEach { v ->
                if (v.isAttachedToWindow) targets.add(v)
            }
        }
        val (nodes, trunc) = collectNotifTargetsFromWindows(nbv, targets)
        var n = 0
        for (v in targets) {
            if (!v.isAttachedToWindow) continue
            runCatching { v.invalidate() }
            runCatching { (v.parent as? View)?.invalidate() }
            n++
        }
        traceKey("ninv $why n=$n tree=$nodes trunc=$trunc")
        return n
    }

    /** dev-1150：通知面板重开（rootWatch 检测到 2040 由不可见→可见）时采样一次并排后续采样，补上“面板可见”时段的证据。 */
    private fun onShadeReopened() {
        val closeAt = lastDetailCloseAt
        if (closeAt <= 0L) return
        val now = SystemClock.uptimeMillis()
        val pending = closeRestorePending
        traceKey("nopen closeAgo=${now - closeAt}ms pending=$pending")
        runCatching { notifRestoreSample(-1L) }
        runCatching { scheduleNotifRestoreCheck() }
    }

    private fun notifRestoreSample(delay: Long) {
        val nbv = nbvCls ?: return
        val now = SystemClock.uptimeMillis()
        val targets = LinkedHashSet<View>()
        var obsSize = 0
        var obsAttach = 0
        var obsValid = 0
        val visDas = ArrayList<Int>()
        // dev-1147：优先使用 onDraw 直接登记的 NBV，避免详情窗移除后 WindowManager 根列表只剩 ty2017。
        synchronized(observedNotifBackgrounds) {
            obsSize = observedNotifBackgrounds.size
            observedNotifBackgrounds.forEach { v ->
                if (v.isAttachedToWindow) {
                    obsAttach++
                    if (v.isShown && v.width >= 80 && v.height >= 40) {
                        obsValid++
                        targets.add(v)
                    }
                    // dev-1150：只按 attached+可见（不看窗口 isShown）另记一份 alpha 分布，区分“面板收起导致的 isShown=false”与“alpha 卡低”。
                    if (v.width >= 80 && v.height >= 40 && v.visibility == View.VISIBLE && parentVisible(v) && visDas.size < 8) {
                        runCatching { visDas.add(intOf(v, fDrawableAlpha, 255)) }
                    }
                }
            }
        }
        val (treeNodes, treeTrunc) = collectNotifTargetsFromWindows(nbv, targets)
        var rows = 0
        var low = 0
        var fixed = 0
        var nullBg = 0
        val das = ArrayList<Int>()
        for (v in targets) {
            if (!v.isAttachedToWindow || !v.isShown || v.width < 80 || v.height < 40) continue
            rows++
            val a = intOf(v, fDrawableAlpha, 255)
            if (das.size < 8) das.add(a)
            val bg = runCatching { fNbvBg?.let { it.isAccessible = true; it.get(v) } }.getOrNull()
            if (bg == null) nullBg++
            if (a < 8) {
                low++
                if (runCatching { maybeRepairStuckNotifAfterClose(v, "scan${if (delay < 0L) "open" else delay.toString()}", now) }.getOrDefault(false)) {
                    fixed++
                }
            } else {
                synchronized(closeLowAlphaSince) { closeLowAlphaSince.remove(v) }
            }
        }
        val dtag = if (delay < 0L) "open" else "${delay}ms"
        notifRepairInfo = "rows=$rows low=$low nullBg=$nullBg fix=$fixed obs=$obsSize/$obsAttach/$obsValid " +
            "da=[${das.joinToString(",")}] visDa=[${visDas.joinToString(",")}] " +
            "tree=$treeNodes${if (treeTrunc) "!" else ""}@$dtag"
        traceKey("nrest ${notifRepairInfo}")
    }

    /** dev-1141 extra / dev-1142：长按期间浅白 Drawable 被设色时的真实调用栈（跳过本模块帧）。 */
    private fun hookWhiteDrawableTrace(): Int {
        val res = ArrayList<String>()
        runCatching {
            val m = android.graphics.drawable.ColorDrawable::class.java
                .getDeclaredMethod("setColor", Int::class.javaPrimitiveType)
            res.add("ColorDrawable.setColor")
            Hooks.hookMethod(m) { p ->
                if (!isTraceInteractionWindow()) return@hookMethod
                val c = p.args?.getOrNull(0) as? Int ?: return@hookMethod
                if (!isLightTraceColor(c)) return@hookMethod
                traceCapped(whiteDrawLoggedCnt, "wdraw", 12,
                    "wdraw ColorDrawable=#%08X stk=%s".format(c, traceCallerStack(6).take(230)))
            }
        }
        runCatching {
            val gd = android.graphics.drawable.GradientDrawable::class.java
            for (m in gd.declaredMethods) {
                if (m.name != "setColor" || m.parameterTypes.size != 1 ||
                    m.parameterTypes[0] != Int::class.javaPrimitiveType) continue
                res.add("GradientDrawable.setColor")
                Hooks.hookMethod(m) { p ->
                    if (!isTraceInteractionWindow()) return@hookMethod
                    val c = p.args?.getOrNull(0) as? Int ?: return@hookMethod
                    if (!isLightTraceColor(c)) return@hookMethod
                    traceCapped(whiteDrawLoggedCnt, "wdraw", 12,
                        "wdraw GradientDrawable=#%08X stk=%s".format(c, traceCallerStack(6).take(230)))
                }
            }
        }
        return res.size
    }

    /** dev-1142 bgsrc：交互窗口内浅白 Gradient/Color 背景落到哪个 View、由谁设置（只读，排除 Ripple）。 */
    private fun hookViewBackgroundSource(): Int {
        val fn = Hooks.hookFn ?: return 0
        return runCatching {
            val m = View::class.java.getDeclaredMethod("setBackgroundDrawable", Drawable::class.java)
            fn(m, null) { p ->
                if (inViewWhiteSwap || inWinBgClear) return@fn
                if (!isTraceInteractionWindow()) return@fn
                val v = p.thisObject as? View ?: return@fn
                val d = p.args?.getOrNull(0) as? Drawable ?: return@fn
                if (d is android.graphics.drawable.RippleDrawable) return@fn
                if (!(d is android.graphics.drawable.GradientDrawable || d is android.graphics.drawable.ColorDrawable)) return@fn
                val c = runCatching { collectDrawableColor(d) }.getOrNull() ?: return@fn
                if (!isLightTraceColor(c)) return@fn
                val key = "${System.identityHashCode(v)}:${Integer.toHexString(System.identityHashCode(d))}:$c"
                val now = SystemClock.uptimeMillis()
                if (key == lastBgSrcKey && now - lastBgSrcAt < 200L) return@fn
                lastBgSrcKey = key
                lastBgSrcAt = now
                traceCapped(bgSrcLoggedCnt, "bgsrc", 16,
                    "bgsrc ${viewTraceId(v)} ${v.width}x${v.height} bg=${bgDesc(d).take(26)}" +
                        "#${Integer.toHexString(System.identityHashCode(d))} root=${rootOf(v).javaClass.simpleName}" +
                        "#${Integer.toHexString(System.identityHashCode(rootOf(v)))} stk=${traceCallerStack(5).take(140)}".take(420))
            }
            1
        }.getOrDefault(0)
    }

    /** dev-1142 sct：只读挂钩 SurfaceControl.Transaction 的形变相关方法，判断 TransitionAnimator 是否在动 Surface。 */
    private fun hookSurfaceTransactionTrace(): Int {
        val cn = runCatching { Class.forName("android.view.SurfaceControl\$Transaction") }.getOrNull()
            ?: runCatching { Hooks.findClass("android.view.SurfaceControl\$Transaction", classLoader ?: return 0) }.getOrNull()
            ?: return 0
        val want = setOf("setMatrix", "setAlpha", "setCornerRadius", "setPosition", "setCrop", "setScale")
        var n = 0
        for (m in runCatching { cn.declaredMethods }.getOrDefault(emptyArray())) {
            if (m.name !in want || m.parameterTypes.isEmpty()) continue
            if (Hooks.hookMethod(m) { p ->
                    if (!isTraceInteractionWindow()) return@hookMethod
                    if (sctLoggedCnt.get() >= 24) return@hookMethod
                    val args = p.args ?: return@hookMethod
                    val target = args.getOrNull(0)
                    val desc = buildString {
                        for (k in 1 until minOf(args.size, 4)) {
                            val a = args[k]
                            when (a) {
                                is FloatArray -> append(a.joinToString(",") { "%.3f".format(it) }.take(70))
                                is android.graphics.Matrix -> append(a.toString().take(40))
                                else -> append(a?.toString()?.take(24) ?: "-")
                            }
                            if (k < minOf(args.size, 4) - 1) append(",")
                        }
                    }
                    traceCapped(sctLoggedCnt, "sct", 24,
                        "sct ${m.name} sc=${target?.toString()?.take(34) ?: "-"} args=$desc stk=${traceCallerStack(4).take(110)}".take(420))
                }
            ) n++
        }
        return n
    }

    /** dev-1142/1143：判定 Drawable 是否浅白承载层（排除 Ripple/Mask）；位图取缩放平均色，支持后续 SRC_IN 染珊瑚。 */
    private fun whiteBgColorOf(d: Drawable?): Int? {
        if (d == null) return null
        if (d is android.graphics.drawable.RippleDrawable) return null
        val cn = d.javaClass.name
        if (cn.contains("Ripple") || cn.contains("Mask")) return null
        if (d is android.graphics.drawable.BitmapDrawable) {
            val avg = avgBitmapColor(d) ?: return null
            return if (isLightTraceColor(avg)) avg else null
        }
        val c = runCatching { collectDrawableColor(d) }.getOrNull() ?: return null
        return if (isLightTraceColor(c)) c else null
    }

    /** 位图缩到 1x1 取平均色（硬件/已回收位图返回 null）。 */
    private fun avgBitmapColor(d: android.graphics.drawable.BitmapDrawable): Int? = runCatching {
        val bmp = d.bitmap ?: return null
        if (bmp.width <= 0 || bmp.height <= 0 || bmp.width > 4096 || bmp.height > 4096) return null
        if (bmp.config == android.graphics.Bitmap.Config.HARDWARE) return null
        val one = android.graphics.Bitmap.createScaledBitmap(bmp, 1, 1, true)
        val px = one.getPixel(0, 0)
        if (one !== bmp) one.recycle()
        px
    }.getOrNull()

    /** 位图克隆 + 珊瑚 SRC_IN 着色（白/浅白位图整体染 #FF6E6B，保留原 alpha 形状）。 */
    private fun tintedBitmapReplacement(d: Drawable, res: android.content.res.Resources?): Drawable? = runCatching {
        val nd = d.constantState?.newDrawable(res)?.mutate() ?: return null
        nd.colorFilter = android.graphics.PorterDuffColorFilter(whiteSwapColor, android.graphics.PorterDuff.Mode.SRC_IN)
        nd
    }.getOrNull()

    /** dev-1142/1143 白树根：全部交互窗根（含 2040 QS 主窗，不再跳过 NotificationShadeWindowView）+ 手势新增根 + 详情 DecorView。 */
    private fun collectWhiteTreeRoots(): List<View> {
        val out = ArrayList<View>(10)
        val seen = HashSet<Int>()
        fun add(v: View?) {
            if (v == null) return
            if (v.javaClass.name.contains("MediaGlassLayerView")) return
            if (seen.add(System.identityHashCode(v))) out.add(v)
        }
        for ((v, ty) in runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())) {
            if (ty == 2017 || ty == 2040 || ty == 2024 || ty == 2038) add(v)
        }
        lastDetailDecor?.let { add(it) }
        for (v in gestureScanRoots) add(v)
        return out
    }

    /** dev-1142 B4′：View 子树内浅白 background/foreground → 珊瑚红 #FF6E6B（可逆）；位图走 SRC_IN 着色。 */
    private fun swapViewWhiteBg(v: View, orig: Drawable, col: Int, kind: String) {
        val map = if (kind == "fg") viewWhiteFgSwaps else viewWhiteBgSwaps
        val already = synchronized(map) { map.containsKey(v) }
        if (already) return
        if ((col and 0x00FFFFFF) == (whiteSwapColor and 0x00FFFFFF)) return
        val rep = if (orig is android.graphics.drawable.BitmapDrawable)
            (runCatching { tintedBitmapReplacement(orig, v.resources) }.getOrNull() ?: coralReplacementFor(orig, v))
        else coralReplacementFor(orig, v)
        inViewWhiteSwap = true
        val ok = runCatching {
            if (kind == "fg") v.foreground = rep else v.background = rep
            v.invalidate()
            true
        }.getOrDefault(false)
        inViewWhiteSwap = false
        if (!ok) return
        synchronized(map) { map[v] = orig }
        traceCapped(viewWhiteSwapLoggedCnt, "vwhiteswap", 16,
            "vwhiteswap $kind ${viewTraceId(v)} ${v.width}x${v.height} from=#%08X to=#%08X ${if (orig is android.graphics.drawable.BitmapDrawable) "bmp" else ""}".format(col, whiteSwapColor))
    }

    /** 恢复 B4′ 替换过的 View background/foreground。 */
    private fun restoreViewWhiteSwaps() {
        val bgCopy: List<Pair<View, Drawable?>>
        val fgCopy: List<Pair<View, Drawable?>>
        synchronized(viewWhiteBgSwaps) {
            if (viewWhiteBgSwaps.isEmpty()) bgCopy = emptyList()
            else {
                bgCopy = viewWhiteBgSwaps.entries.map { it.key to it.value }
                viewWhiteBgSwaps.clear()
            }
        }
        synchronized(viewWhiteFgSwaps) {
            if (viewWhiteFgSwaps.isEmpty()) fgCopy = emptyList()
            else {
                fgCopy = viewWhiteFgSwaps.entries.map { it.key to it.value }
                viewWhiteFgSwaps.clear()
            }
        }
        if (bgCopy.isEmpty() && fgCopy.isEmpty()) return
        var ok = 0
        inViewWhiteSwap = true
        try {
            for ((v, orig) in bgCopy) runCatching { v.background = orig; v.invalidate(); ok++ }
            for ((v, orig) in fgCopy) runCatching { v.foreground = orig; v.invalidate(); ok++ }
        } finally { inViewWhiteSwap = false }
        traceKey("vwhiteswap restore n=${bgCopy.size + fgCopy.size} ok=$ok")
    }

    /**
     * dev-1142/1143 白树：遍历全部交互窗子树（含 2040 QS 主窗、排除自家 MediaGlassLayerView，≤1400 节点/根、子节点≤36），
     * 面积按 max(w*h, w*scaleX*h*scaleY) 计且 ≥ 全屏 2%：
     * - 浅白 bg/fg（含 BitmapDrawable 平均色）记 `白树 ...`（签名变化才写，≤10 条），allowSwap 时执行 B4′ 换珊瑚红；
     * - 同时把面积前 8 的背景类名列 `大视 ...`（自绘/位图/自定义 Drawable 都可见），覆盖白树颜色解析不到的情况；
     * - 统计次数/节点/命中/异常写入 summary（wtree计=）。
     */
    private fun whiteTreeProbe(tag: String, allowSwap: Boolean) {
        runCatching {
            wTreeScanCnt.incrementAndGet()
            val roots = collectWhiteTreeRoots()
            if (roots.isEmpty()) return
            val dm = runCatching { android.content.res.Resources.getSystem().displayMetrics }.getOrNull()
            val winArea = maxOf(1L, (dm?.widthPixels ?: 1080).toLong() * (dm?.heightPixels ?: 2400))
            val minArea = (winArea * 2L / 100L).coerceAtLeast(1L)
            val hits = ArrayList<String>(8)
            val bigViews = ArrayList<Triple<Long, String, String>>(32)
            var visited = 0
            for (root in roots) {
                if (root.javaClass.name.contains("MediaGlassLayerView")) continue
                // dev-1144：2040 通知/Q S 主窗整树只做只读日志，绝不做 B4′ 换色（dev-1143 把重建后的 QS 磁贴误换成珊瑚）。
                val rootIsShade = root.javaClass.name.contains("NotificationShadeWindowView") ||
                    runCatching { resName(root) }.getOrDefault("").contains("NotificationShade")
                val allowSwapRoot = allowSwap && !rootIsShade && !whiteSwapSuppressed
                val q = ArrayDeque<View>()
                q.add(root)
                var n = 0
                while (q.isNotEmpty() && n < 1400) {
                    val v = q.removeFirst()
                    n++
                    visited++
                    if (v.javaClass.name.contains("MediaGlassLayerView")) continue
                    val w = v.width.toLong()
                    val h = v.height.toLong()
                    val sw = (w * kotlin.math.max(1f, v.scaleX)).toLong()
                    val sh = (h * kotlin.math.max(1f, v.scaleY)).toLong()
                    val area = if (w > 0 && h > 0) maxOf(w * h, sw * sh) else 0L
                    if (area >= minArea) {
                        val bg = runCatching { v.background }.getOrNull()
                        val fg = runCatching { v.foreground }.getOrNull()
                        val bgCol = whiteBgColorOf(bg)
                        val fgCol = whiteBgColorOf(fg)
                        if (bigViews.size < 48) {
                            val bgCls = if (bg == null) "-" else bg.javaClass.simpleName +
                                (runCatching { collectDrawableColor(bg) }.getOrNull()?.let { "#%04X".format(it ushr 16) } ?: "")
                            val fgCls = if (fg == null) "" else " fg=${fg.javaClass.simpleName}"
                            bigViews.add(
                                Triple(
                                    area,
                                    "${viewTraceId(v)} ${w}x${h} s=${"%.2f".format(v.scaleX)}/${"%.2f".format(v.scaleY)} a=${"%.2f".format(v.alpha)}",
                                    "bg=$bgCls$fgCls"
                                )
                            )
                        }
                        if (bgCol != null || fgCol != null) {
                            if (hits.size < 8) {
                                val part = "${viewTraceId(v)} ${w}x${h}" +
                                    (bgCol?.let { " bg=#%08X".format(it) } ?: "") +
                                    (fgCol?.let { " fg=#%08X".format(it) } ?: "")
                                hits.add(part)
                            }
                            // dev-1154 §19.307：停用 B4′ 整树 View 换色；详情白底层只由
                            // applyDetailMorphTree() 精确处理，QS/重建磁贴不再被晚采样误染。
                            if (broadWhiteTreeSwapEnabled && allowSwapRoot && !isQsSwapForbidden(v)) {
                                if (bgCol != null && bg != null) runCatching { swapViewWhiteBg(v, bg, bgCol, "bg") }
                                if (fgCol != null && fg != null) runCatching { swapViewWhiteBg(v, fg, fgCol, "fg") }
                            }
                        }
                    }
                    if (v is ViewGroup) {
                        val lim = minOf(v.childCount, 36)
                        for (i in 0 until lim) {
                            val c = v.getChildAt(i) ?: continue
                            q.add(c)
                        }
                    }
                }
            }
            wTreeNodeCnt.addAndGet(visited)
            if (bigViews.isNotEmpty()) {
                val top = bigViews.sortedByDescending { it.first }.take(8)
                val bsig = top.joinToString("|") { "${it.second}:${it.third}" }
                if (bsig != lastBigViewSig && bigViewLoggedCnt.get() < 8) {
                    lastBigViewSig = bsig
                    bigViewLoggedCnt.incrementAndGet()
                    traceKey(("大视 $tag " + top.joinToString(" ; ") { "${it.second} ${it.third}" }).take(400))
                }
            }
            if (hits.isEmpty()) return
            wTreeHitCnt.addAndGet(hits.size)
            val sig = hits.joinToString("｜")
            if (sig == lastWhiteTreeSig) return
            lastWhiteTreeSig = sig
            traceCapped(whiteTreeLoggedCnt, "白树", 10, "白树 $tag $sig".take(420))
        }.onFailure { e ->
            wTreeErrText = "${e.javaClass.simpleName}:${e.message?.take(60)}"
        }
    }

    private val winBgSetLogged = AtomicInteger(0)

    /** dev-1140 B1′ 防护：外部资源背景调用重建 fallback 时，存活期再清一次，仍用最初保存对象恢复。 */
    private fun maybeReClearFallback(w: android.view.Window, rid: Int) {
        if (inWinBgClear) return
        val f = synchronized(windowBgFallbackFields) { windowBgFallbackFields[w] } ?: return
        val tracked = synchronized(windowBgFallbackSaved) { windowBgFallbackSaved.containsKey(w) }
        if (!tracked) return
        val curFb = runCatching {
            f.isAccessible = true
            f.get(w) as? android.graphics.drawable.Drawable
        }.getOrNull() ?: return
        if (isTransparentColorDrawable(curFb)) return
        inWinBgClear = true
        try {
            runCatching { f.set(w, null) }
        } finally { inWinBgClear = false }
        winBgClearCnt.incrementAndGet()
        traceCapped(winBgSetLogged, "wbg-fb", 8,
            "wbg fallback re-clear was=${bgDesc(curFb)} rid=$rid")
    }

    private fun hookWindowBgTrace(): Int {
        var n = 0
        val wcls = android.view.Window::class.java
        for (m in runCatching { wcls.declaredMethods }.getOrDefault(emptyArray())) {
            if (m.name == "setBackgroundDrawable" && m.parameterTypes.size == 1 &&
                android.graphics.drawable.Drawable::class.java.isAssignableFrom(m.parameterTypes[0])
            ) {
                if (Hooks.hookMethod(m) { p ->
                        val w = p.thisObject as? android.view.Window ?: return@hookMethod
                        if (!isTraceInteractionWindow()) return@hookMethod
                        val d = p.args?.getOrNull(0) as? android.graphics.drawable.Drawable
                        val tracked = synchronized(windowBgWinSaved) { windowBgWinSaved.containsKey(w) }
                        if (!inWinBgClear && tracked && !isTransparentColorDrawable(d)) {
                            inWinBgClear = true
                            try {
                                runCatching {
                                    w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                                }
                            } finally { inWinBgClear = false }
                            winBgClearCnt.incrementAndGet()
                            traceCapped(winBgSetLogged, "wbg-re", 8,
                                "wbg re-clear was=${bgDesc(d)}")
                        } else if (!inWinBgClear) {
                            val ty = runCatching {
                                (w.decorView?.layoutParams as? android.view.WindowManager.LayoutParams)?.type
                            }.getOrNull()
                            if (ty == 2017) {
                                traceCapped(winBgSetLogged, "wbg-set", 8,
                                    "wbg set ty2017 ${bgDesc(d)} c=${collectDrawableColor(d)?.let { "#%08X".format(it) } ?: "-"}")
                            }
                        }
                    }
                ) n++
            } else if (m.name == "setBackgroundDrawableResource" && m.parameterTypes.size == 1) {
                if (Hooks.hookMethod(m) { p ->
                        if (!isTraceInteractionWindow()) return@hookMethod
                        val rid = p.args?.getOrNull(0) as? Int ?: return@hookMethod
                        val w = p.thisObject as? android.view.Window ?: return@hookMethod
                        maybeReClearFallback(w, rid)
                    }
                ) n++
            }
        }
        // PhoneWindow 覆写 setBackgroundDrawable 时，抽象基类钩子收不到，补挂 PhoneWindow 自身实现。
        val cl = classLoader ?: return n
        val pcls = Hooks.findClass("com.android.internal.policy.PhoneWindow", cl)
        if (pcls != null && pcls != wcls) {
            for (m in runCatching { pcls.declaredMethods }.getOrDefault(emptyArray())) {
                if (m.name == "setBackgroundDrawable" && m.parameterTypes.size == 1) {
                    if (Hooks.hookMethod(m) { p ->
                            val w = p.thisObject as? android.view.Window ?: return@hookMethod
                            if (!isTraceInteractionWindow()) return@hookMethod
                            val d = p.args?.getOrNull(0) as? android.graphics.drawable.Drawable
                            val tracked = synchronized(windowBgWinSaved) { windowBgWinSaved.containsKey(w) }
                            if (!inWinBgClear && tracked && !isTransparentColorDrawable(d)) {
                                inWinBgClear = true
                                try {
                                    runCatching {
                                        w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                                    }
                                } finally { inWinBgClear = false }
                                winBgClearCnt.incrementAndGet()
                                traceCapped(winBgSetLogged, "wbg-re", 8, "wbg re-clear-p was=${bgDesc(d)}")
                            }
                        }
                    ) n++
                } else if (m.name == "setBackgroundDrawableResource" && m.parameterTypes.size == 1) {
                    if (Hooks.hookMethod(m) { p ->
                            if (!isTraceInteractionWindow()) return@hookMethod
                            val rid = p.args?.getOrNull(0) as? Int ?: return@hookMethod
                            val w = p.thisObject as? android.view.Window ?: return@hookMethod
                            maybeReClearFallback(w, rid)
                        }
                    ) n++
                }
            }
        }
        return n
    }

    private fun hookSurfaceColorTrace(): Int {
        val txCls = runCatching { Class.forName("android.view.SurfaceControl\$Transaction") }.getOrNull() ?: return 0
        val ms = runCatching { txCls.declaredMethods.filter { it.name == "setColor" } }.getOrDefault(emptyList())
        var n = 0
        for (m in ms) {
            if (Hooks.hookMethod(m) { p ->
                    if (!isTraceInteractionWindow()) return@hookMethod
                    val rgba = p.args?.getOrNull(1) as? FloatArray ?: return@hookMethod
                    if (rgba.size < 4 || rgba[0] < 0.8f || rgba[1] < 0.8f || rgba[2] < 0.8f || rgba[3] < 0.5f) {
                        return@hookMethod
                    }
                    surfColorCnt.incrementAndGet()
                    val scId = p.args.getOrNull(0)?.let { Integer.toHexString(System.identityHashCode(it)) } ?: "-"
                    traceCapped(surfColorLoggedCnt, "scolor", 16,
                        "scolor #$scId rgba=${"%.2f".format(rgba[0])},${"%.2f".format(rgba[1])},${"%.2f".format(rgba[2])},${"%.2f".format(rgba[3])}")
                }
            ) n++
        }
        return n
    }

    private fun traceVpaStart(obj: Any?) {
        if (!isTraceInteractionWindow()) return
        val vpa = obj as? android.view.ViewPropertyAnimator ?: return
        val v = Hooks.getObjectField(vpa, "mView") as? View ?: return
        if (!isTraceStateTarget(v)) return
        animHitCnt.incrementAndGet()
        traceCapped(animLoggedCnt, "vpa", 24,
            "vpa ${viewTraceId(v)} dur=${vpa.duration}")
    }

    private fun traceCircularReveal(args: Array<Any?>?) {
        if (!isTraceInteractionWindow()) return
        val v = args?.getOrNull(0) as? View ?: return
        if (!isTraceStateTarget(v)) return
        animHitCnt.incrementAndGet()
        val cx = args.getOrNull(1)
        val cy = args.getOrNull(2)
        val r0 = (args.getOrNull(3) as? Float)?.toInt()
        val r1 = (args.getOrNull(4) as? Float)?.toInt()
        traceCapped(animLoggedCnt, "reveal", 16,
            "reveal ${viewTraceId(v)} center=$cx,$cy r=$r0>$r1")
    }

    /** dev-1138：DOWN 后 950ms 内聚合浅色 Canvas 绘制，不修改 Paint/Canvas。 */
    private fun hookCanvasPaintTrace(): Int {
        var n = 0
        val names = arrayOf("drawColor", "drawPaint", "drawPath", "drawRect", "drawRoundRect")
        for (name in names) {
            val ms = runCatching {
                Canvas::class.java.declaredMethods.filter { it.name == name }
            }.getOrDefault(emptyList())
            for (m in ms) {
                val ok = Hooks.hookMethod(m) { p ->
                    runCatching { traceCanvasDraw(name, p.args) }
                }
                if (ok) n++
            }
        }
        return n
    }

    private fun paintProbeActive(): Boolean {
        val base = gestureDownAt
        if (base <= 0L) return false
        val dt = SystemClock.uptimeMillis() - base
        return dt in 0L..950L
    }

    private fun isLightTraceColor(color: Int): Boolean {
        if (android.graphics.Color.alpha(color) < 48) return false
        val r = android.graphics.Color.red(color)
        val g = android.graphics.Color.green(color)
        val b = android.graphics.Color.blue(color)
        val mn = minOf(r, g, b)
        val mx = maxOf(r, g, b)
        return mn >= 200 && mx - mn <= 34
    }

    private fun canvasCallerDesc(): String = runCatching {
        Throwable().stackTrace.firstOrNull { st ->
            val cn = st.className
            cn != "android.graphics.Canvas" &&
                !cn.contains("Xposed") && !cn.contains("libxposed") &&
                !cn.contains("Hooks") && !cn.contains("IslandXposedEntry") &&
                !(cn.contains("ShadeGlassSkin") &&
                    (st.methodName.startsWith("traceCanvas") || st.methodName == "canvasCallerDesc"))
        }?.let {
            "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
        }?.take(88) ?: "-"
    }.getOrDefault("-")

    private fun traceCanvasDraw(method: String, args: Array<Any?>?) {
        if (!paintProbeActive() || args == null) return
        var color: Int? = null
        for (a in args) {
            when (a) {
                is Int -> if (method == "drawColor") color = a
                is Paint -> color = a.color
            }
        }
        val c = color ?: return
        if (!isLightTraceColor(c)) return
        paintHitCnt.incrementAndGet()
        paintWindowCnt.incrementAndGet()
        val key = "$method#${"%08X".format(c)}|${canvasCallerDesc()}"
        synchronized(paintAgg) {
            paintAgg[key] = (paintAgg[key] ?: 0) + 1
            if (paintAgg.size > 24) {
                val first = paintAgg.keys.firstOrNull()
                if (first != null) paintAgg.remove(first)
            }
        }
    }

    private fun flushPaintTrace() {
        val total = paintWindowCnt.get()
        val top = synchronized(paintAgg) {
            if (paintAgg.isEmpty()) return
            paintAgg.entries.sortedByDescending { it.value }.take(6)
                .joinToString(";") { "${it.key}×${it.value}" }
        }
        paintWindowCnt.set(0)
        synchronized(paintAgg) { paintAgg.clear() }
        if (total <= 0) return
        traceKey("paint 白绘$total $top".take(420))
    }

    /** dev-1138：记录 ty2017 新窗 relayout 请求尺寸，区分 addView 0x0 与首帧布局。 */
    private fun hookRelayoutTrace(): Int {
        val fn = Hooks.hookFn ?: return 0
        val cl = classLoader ?: return 0
        val vri = Hooks.findClass("android.view.ViewRootImpl", cl) ?: return 0
        var n = 0
        for (m in vri.declaredMethods) {
            if (m.name != "relayoutWindow") continue
            fn(m, { p -> traceRelayout(p.thisObject, p.args) }, null)
            n++
        }
        return n
    }

    private fun traceRelayout(vri: Any?, args: Array<Any?>?) {
        if (!isTraceInteractionWindow() || vri == null) return
        val view = Hooks.getObjectField(vri, "mView") as? View
        var lp = args?.firstOrNull { it is android.view.WindowManager.LayoutParams }
            as? android.view.WindowManager.LayoutParams
        if (lp == null) {
            lp = Hooks.getObjectField(vri, "mWindowAttributes")
                as? android.view.WindowManager.LayoutParams
        }
        val ty = lp?.type ?: -1
        val big = view != null && view.width >= 500 && view.height >= 700
        if (ty != 2017 && !big) return
        val id = Integer.toHexString(System.identityHashCode(view ?: vri))
        val key = "$id|$ty|${lp?.width}x${lp?.height}"
        val now = SystemClock.uptimeMillis()
        if (key == lastRelayoutKey && now - lastRelayoutAt < 250L) return
        lastRelayoutKey = key
        lastRelayoutAt = now
        frameHitCnt.incrementAndGet()
        val target = view?.let { viewTraceId(it) } ?: vri.javaClass.simpleName
        traceKey("relayout ty=$ty $target req=${lp?.width}x${lp?.height} title=${lp?.title ?: "-"}")
    }

    private fun traceSurfaceTransitions() {
        if (!isTraceInteractionWindow()) return
        val events = runCatching { SurfaceLayerProbe.drainTransitionEvents() }.getOrDefault(emptyList())
        for (e in events.take(12)) traceKey("surf $e")
    }

    /** dev-1132：周期快照只在 QS/详情结构或背景签名变化时落一条，避免重复长文本挤掉关键事件 */
    private fun traceAnimSnapshot() {
        if (gestureDownAt <= 0L || SystemClock.uptimeMillis() - gestureDownAt > 2400L) return
        traceSurfaceTransitions()
        val infos = runCatching { systemUiWindowInfos() }.getOrDefault(emptyList())
        traceQsSource(infos)
        traceDetailWindows(infos)
        runCatching { traceDetailTransforms(infos) }
    }

    private fun traceQsSource(infos: List<Pair<View, Int>>) {
        val root = infos.firstOrNull { (v, _) ->
            v.isAttachedToWindow && v.isShown && v.javaClass.name.contains("NotificationShadeWindowView")
        }?.first ?: shadeRoot?.takeIf { it.isAttachedToWindow }
        if (root == null) {
            if (lastQsTraceSig != "no-root") {
                lastQsTraceSig = "no-root"
                traceSample("QS无根")
            }
            return
        }
        val tiles = ArrayList<String>()
        val q = ArrayDeque<View>()
        q.add(root)
        var n = 0
        while (q.isNotEmpty() && n < 900 && tiles.size < 3) {
            val v = q.removeFirst()
            n++
            val cn = v.javaClass.simpleName
            if (cn.contains("ConnectivityQSTile")) {
                val rn = runCatching { resName(v) }.getOrDefault("")
                val self = "${cn}:${rn.ifBlank { "-" }} ${v.width}x${v.height} " +
                    "v${v.visibility} ${bgDesc(v.background).take(80)}"
                val parent = (v.parent as? View)?.let { p ->
                    val prn = runCatching { resName(p) }.getOrDefault("")
                    "<${p.javaClass.simpleName}:${prn.ifBlank { "-" }} " +
                        "${bgDesc(p.background).take(60)}"
                } ?: ""
                val kids = (v as? ViewGroup)?.let { vg ->
                    (0 until minOf(vg.childCount, 4)).mapNotNull { i ->
                        val c = vg.getChildAt(i) ?: return@mapNotNull null
                        val crn = runCatching { resName(c) }.getOrDefault("")
                        "${c.javaClass.simpleName}:${crn.ifBlank { "-" }} ${bgDesc(c.background).take(48)}"
                    }.joinToString(",")
                } ?: ""
                tiles.add(self + parent + if (kids.isBlank()) "" else " 子[$kids]")
            }
            if (n < 900 && v is ViewGroup) {
                for (i in 0 until minOf(v.childCount, 24)) v.getChildAt(i)?.let { q.add(it) }
            }
        }
        val sig = if (tiles.isEmpty()) "none" else tiles.joinToString("；")
        if (sig != lastQsTraceSig) {
            lastQsTraceSig = sig
            traceSample("QS${if (tiles.isEmpty()) "无磁" else tiles.size} $sig")
        }
    }

    private fun traceDetailWindows(infos: List<Pair<View, Int>>) {
        val parts = ArrayList<String>()
        for ((root, ty) in infos) {
            if (root.width < 500 || root.height < 700) continue
            if (root.javaClass.name.contains("NotificationShadeWindowView")) continue
            val named = ArrayList<String>()
            val lights = ArrayList<String>()
            val q = ArrayDeque<Pair<View, Int>>()
            q.add(root to 0)
            var n = 0
            while (q.isNotEmpty() && n < 700 && (named.size < 3 || lights.size < 2)) {
                val (v, dep) = q.removeFirst()
                n++
                val cn = v.javaClass.simpleName
                val rn = runCatching { resName(v) }.getOrDefault("")
                val structural = cn.contains("LaunchableFrame") ||
                    rn.contains("root_tile_dialog") || rn.contains("tile_detail") ||
                    rn.contains("dialog_layout")
                if (named.size < 3 && structural && v.width >= 200 && v.height >= 120) {
                    named.add("${cn}:${rn.ifBlank { "-" }} ${v.width}x${v.height} " +
                        "v${v.visibility} ${bgDesc(v.background).take(70)}/" +
                        "${bgDesc(v.foreground).take(48)}")
                }
                if (lights.size < 2 && v.width >= 300 && v.height >= 180 && v.alpha > 0.2f &&
                    v.background != null &&
                    (isDetailLightDrawable(v.background) ||
                        v.background?.javaClass?.simpleName?.contains("Ripple") == true)
                ) {
                    lights.add("${cn}:${rn.ifBlank { "-" }} ${bgDesc(v.background).take(70)}")
                }
                if (dep < 20 && v is ViewGroup) {
                    for (i in 0 until minOf(v.childCount, 24)) {
                        v.getChildAt(i)?.let { q.add(it to dep + 1) }
                    }
                }
            }
            if (named.isNotEmpty() || lights.isNotEmpty() || ty == 2017) {
                parts.add("ty$ty:${root.javaClass.simpleName} ${root.width}x${root.height} " +
                    "结[${named.joinToString(";")}] 白[${lights.joinToString(";")}]")
            }
        }
        val sig = parts.joinToString("；").take(1200)
        if (sig != lastDetailTraceSig) {
            lastDetailTraceSig = sig
            if (sig.isNotBlank()) {
                traceSample("详情 $sig")
                traceAnim("detail ${sig.take(280)}")
            }
        }
    }

    /**
     * dev-1129 §19.282：系统共享元素/形变动画可能用软件 Canvas 拍目标卡快照，
     * RuntimeShader 玻璃层在软件 Canvas 上不绘制。祖先白底若直接清空，快照会发空/透底；
     * 动画存活期临时换成与当前玻璃 tint 同源的 70% 圆角底色，关闭/移除时恢复原背景。
     * 真实窗口走硬件 Canvas 时，index=0 的 AGSL 玻璃层仍覆盖在该兜底底之上。
     */
    private fun detailSnapshotFallback(v: View): Drawable {
        // dev-1144 §19.297：详情卡底层不再用不透明珊瑚兜底；dev-1154 §19.307 按用户选定 B 固定为
        // #74D9A9E3（与详情 AGSL tint、dmorph 精确换色同源），让 MediaGlassLayerView 折射成为主体。
        val fill = detailMorphColor
        // 这里处理的是详情卡外层祖先；defaultCardRadius 按宿主自身记账，祖先会误走普通卡 0.14 圆角，
        // 详情大卡固定沿用 0.06 短边半径（与 defaultCardRadius 的 detail 口径一致）。
        val r = (minOf(v.width, v.height).coerceAtLeast(1) * 0.06f)
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(fill)
        }
    }

    private fun upgradeDetailHardware(host: View) {
        var lv: View? = host
        var lg = 0
        while (lv != null && lg < 8) {
            val cur = lv as View
            if (cur.layerType == View.LAYER_TYPE_SOFTWARE) {
                if (!detailSoftwareSaved.containsKey(cur)) detailSoftwareSaved[cur] = cur.layerType
                runCatching { cur.setLayerType(View.LAYER_TYPE_HARDWARE, null) }
            }
            lv = cur.parent as? View
            lg++
        }
    }

    private fun restoreDetailHardware() {
        restoreDetailAncBg()
        if (detailSoftwareSaved.isEmpty()) return
        for ((v, lt) in detailSoftwareSaved.entries.toList()) {
            runCatching { v.setLayerType(lt, null) }
        }
        detailSoftwareSaved.clear()
    }

    private fun removeDetailLayer(host: View) {
        val fg = qsDetailFgSaved.remove(host)
        if (fg != null) runCatching { host.foreground = fg }
        val layer = qsDetailLayers.remove(host) ?: return
        if (!layer.drewOnce) {
            val n = dgNoDrawCnt.incrementAndGet()
            dgNoDrawInfo = "未绘$n ${viewTraceId(layer)} ${layer.width}x${layer.height} host=${viewTraceId(host)}"
            if (n <= 8) traceKey("dglass nodraw ${viewTraceId(layer)} ${layer.width}x${layer.height} host=${viewTraceId(host)} shown=${layer.isShown} attached=${layer.isAttachedToWindow}")
        }
        detailLayerHost.remove(layer)
        runCatching { (layer.parent as? android.view.ViewGroup)?.removeView(layer) }
        runCatching { layer.invalidate() }
        if (qsDetailLayers.isEmpty()) {
            // dev-1144：详情收回时可能还没走到 removeView（或 lp 已被清空），不能立刻还原祖先白底，统一延后 900ms。
            if (closeRestorePending || isTraceInteractionWindow() || hasVisibleDetailWindow()) {
                scheduleCloseRestore(900L)
            } else {
                restoreDetailAncBg()
            }
        }
    }

    /** dev-1128：撤掉详情卡片外层 LaunchableFrameLayout 等祖先的白底/前景；系统做软件快照动画时让底下真实玻璃窗透出来 */
    private fun clearDetailAncBg(host: View) {
        var p = host.parent as? View
        var g = 0
        while (p != null && g < 4) {
            val cur = p
            val cn = cur.javaClass.simpleName
            if (!cn.contains("DecorView") && (cn.contains("LaunchableFrame") || cn == "FrameLayout" || cn.contains("ConstraintLayout"))) {
                val bg = cur.background
                if (bg != null && bg !is MediaGlassDrawable && !detailAncBgSaved.containsKey(cur)) {
                    detailAncBgSaved[cur] = bg
                    detailAncGlassCleared.remove(cur)
                    // dev-1146：暂停对系统旧 Inset/Gradient 树的直接改色，避免动画器状态与恢复链互相覆盖。
                    runCatching {
                        val oldColor = collectDrawableColor(bg)
                            ?.let { "#%08X".format(it) } ?: "-"
                        val fallback = detailSnapshotFallback(cur)
                        val fillColor = (fallback as? android.graphics.drawable.GradientDrawable)
                            ?.color?.defaultColor
                        cur.background = fallback
                        cur.invalidate()
                        lastAncFallbackInfo = "${cur.javaClass.simpleName}<-${bg.javaClass.simpleName} " +
                            bgDesc(cur.background)
                        traceAnim(
                            "anc ${viewTraceId(cur)}<-${bg.javaClass.simpleName} " +
                                "fill=${fillColor?.let { "#%08X".format(it) } ?: "-"} oldc=$oldColor"
                        )
                    }
                }
                val fg = cur.foreground
                if (fg != null && !detailAncFgSaved.containsKey(cur)) {
                    detailAncFgSaved[cur] = fg
                    runCatching {
                        cur.foreground = null
                        cur.invalidate()
                    }
                }
            }
            p = cur.parent as? View
            g++
        }
        // B1：若 addView 早挂点未拿到 DecorView，详情宿主就绪时再沿父链向上找一次补齐。
        var dp: View? = host.parent as? View
        var dg = 0
        while (dp != null && dg < 12) {
            val curDp = dp
            if (curDp.javaClass.simpleName.contains("DecorView")) {
                runCatching { applyWindowBgTransparent(curDp) }
                break
            }
            dp = curDp.parent as? View
            dg++
        }
    }

    private fun restoreDetailAncBg(force: Boolean = false) {
        // dev-1141 B3：关闭后延后恢复挂起期间，其它清理路径不得抢先还原，统一交给 closeRestoreRunnable。
        if (closeRestorePending && !force) return
        restoreWindowBgSaved()
        if (detailAncBgSaved.isEmpty() && detailAncFgSaved.isEmpty()) return
        for ((v, bg) in detailAncBgSaved) {
            runCatching {
                v.background = bg
                v.invalidate()
            }
        }
        detailAncBgSaved.clear()
        detailAncGlassCleared.clear()
        for ((v, fg) in detailAncFgSaved) {
            runCatching {
                v.foreground = fg
                v.invalidate()
            }
        }
        detailAncFgSaved.clear()
    }

    private fun applyQsTrans() {
        var changed = false
        var detailChanged = false
        for (v in qsTileTargets) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) continue
            // dev-1118 §19.271：长按形变开始时磁贴面积占比会瞬间低于 0.35，之前会被跳过并露出一帧白底；
            // 只要还在屏就立刻重包，缩放/位移由 View 渲染层跟着动画走
            if (visibleFraction(v) < 0.02f) continue
            val cur = v.background ?: continue
            if (cur is MediaGlassDrawable) continue
            if (!isQsLightCardDrawable(cur)) continue
            val d = MediaGlassDrawable(v, cur, v)
            val ok = runCatching { v.background = d }.isSuccess
            if (!ok) continue
            qsTileSaved[v] = cur
            runCatching { GlassSnapshot.register(v) }
            runCatching { v.invalidate() }
            qsApplied = true
            qsApplyCnt++
            changed = true
        }
        for (v in qsDetailTargets) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE || v.alpha <= 0.01f) continue
            if (visibleFraction(v) < 0.015f) continue
            val cur = v.background
            // 优先在 FrameLayout 类详情卡顶部插玻璃子 View（原生白底在其下、文字列表在其上）；
            // 透明档/磨砂档都走 drawMedia 既有材质。非 FrameLayout 宿主仍用包装背景兜底。
            if (cur !is MediaGlassDrawable) {
                val hadLayer = qsDetailLayers.containsKey(v)
                if (ensureDetailLayer(v)) {
                    qsApplied = true
                    if (!hadLayer) detailChanged = true
                    continue
                }
            }
            if (cur == null) continue
            if (cur is MediaGlassDrawable) continue
            // dev-1123：Flyme 自定义圆角底认不出颜色，只要是可见背景就允许包玻璃；
            // 绘制失败时 MediaGlassDrawable 会回退原 Drawable，不空卡
            if (!isDetailSubstrateDrawable(cur)) continue
            val fg = v.foreground
            if (fg != null) {
                qsDetailFgSaved[v] = fg
                runCatching { v.foreground = null }
            }
            upgradeDetailHardware(v)
            val d = MediaGlassDrawable(v, cur, v)
            val ok = runCatching { v.background = d }.isSuccess
            if (!ok) continue
            qsDetailSaved[v] = cur
            runCatching { GlassSnapshot.register(v) }
            runCatching { v.invalidate() }
            qsApplied = true
            qsDetailWrappedCnt++
            detailChanged = true
        }
        if (changed) {
            Hooks.log("$TAG: qs card glass applied targets=${qsTileTargets.size} saved=${qsTileSaved.size}")
        }
        if (detailChanged) {
            val desc = qsDetailTargets.joinToString("；") { v ->
                "${qsDetailKindOf[v] ?: "?"}:${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                    "${v.width}x${v.height}"
            }
            Hooks.log("$TAG: qs detail glass applied n=${qsDetailSaved.size} $desc")
            ensureDetailWatch()
        } else if (qsDetailTargets.any { it.isAttachedToWindow && it.isShown }) {
            ensureDetailWatch()
        }
    }

    private fun restoreQsTrans() {
        restoreAllSliderLayers()
        sliderActiveDraw.clear()
        if (qsTileSaved.isEmpty() && qsDetailSaved.isEmpty() && qsDetailLayers.isEmpty() &&
            detailSoftwareSaved.isEmpty() && !qsApplied
        ) return
        var n = 0
        for ((v, orig) in qsTileSaved) {
            val cur = v.background
            if (cur is MediaGlassDrawable) {
                runCatching { v.background = orig ?: android.graphics.drawable.ColorDrawable(0) }
                runCatching { v.invalidate() }
                n++
            }
        }
        qsTileSaved.clear()
        for ((v, orig) in qsDetailSaved) {
            removeDetailLayer(v)
            val cur = v.background
            if (cur is MediaGlassDrawable) {
                runCatching { v.background = orig ?: android.graphics.drawable.ColorDrawable(0) }
                runCatching { v.invalidate() }
                n++
            }
        }
        for (v in qsDetailLayers.keys.toList()) removeDetailLayer(v)
        restoreDetailHardware()
        qsDetailSaved.clear()
        qsApplied = false
        if (n > 0) Hooks.log("$TAG: qs card glass restored n=$n")
    }

    /** dev-1101：QS 白底卡片筛选——浅色实底/已知圆角卡片；蓝色激活态、纯 ripple mask 不处理 */
    private fun isQsLightColor(c: Int): Boolean {
        return android.graphics.Color.alpha(c) >= 170 &&
            android.graphics.Color.red(c) >= 200 &&
            android.graphics.Color.green(c) >= 200 &&
            android.graphics.Color.blue(c) >= 200
    }

    /** dev-1101：通用取色——ColorDrawable / GradientDrawable(ColorStateList) / Ripple / Layer / State / 反射字段 */
    private fun collectDrawableColor(d: Drawable?, depth: Int = 0): Int? {
        if (d == null || depth > 3) return null
        when (d) {
            is android.graphics.drawable.ColorDrawable ->
                return d.color.takeIf { android.graphics.Color.alpha(it) > 0 }
            is android.graphics.drawable.GradientDrawable -> {
                val c0 = runCatching { d.color?.defaultColor }.getOrNull()
                if (c0 != null && android.graphics.Color.alpha(c0) > 0) return c0
                val c1 = reflectColorInObject(d, 0, HashSet())
                if (c1 != null) return c1
            }
            is android.graphics.drawable.RippleDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    val ld = d.getDrawable(i) ?: continue
                    val lcn = ld.javaClass.simpleName.lowercase()
                    if (lcn.contains("mask") || lcn.contains("ripple")) continue
                    val c = collectDrawableColor(ld, depth + 1)
                    if (c != null) return c
                }
            }
            is android.graphics.drawable.StateListDrawable -> {
                val c = collectDrawableColor(runCatching { d.current }.getOrNull(), depth + 1)
                if (c != null) return c
            }
            is android.graphics.drawable.LayerDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    val c = collectDrawableColor(d.getDrawable(i), depth + 1)
                    if (c != null) return c
                }
            }
            is android.graphics.drawable.InsetDrawable -> {
                val c = collectDrawableColor(runCatching { d.drawable }.getOrNull(), depth + 1)
                if (c != null) return c
            }
        }
        return reflectColorInObject(d, 0, HashSet())
    }

    private fun reflectColorInObject(start: Any?, depth: Int, seen: MutableSet<Int>): Int? {
        if (start == null || depth > 3) return null
        if (!seen.add(System.identityHashCode(start))) return null
        var cl: Class<*>? = start.javaClass
        var g = 0
        while (cl != null && cl.name != "java.lang.Object" && g < 5) {
            for (f in cl.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val t = f.type
                val n = f.name.lowercase()
                val isInt = t == Int::class.javaPrimitiveType || t == Integer::class.java
                val col: Int? = try {
                    f.isAccessible = true
                    val v = f.get(start)
                    when {
                        t == android.content.res.ColorStateList::class.java ->
                            (v as? android.content.res.ColorStateList)?.defaultColor
                        t == android.graphics.Paint::class.java ->
                            (v as? android.graphics.Paint)?.color
                        isInt && (n.contains("color") || n.contains("fill") || n.contains("tint") || n.contains("solid")) ->
                            v as? Int
                        Drawable::class.java.isAssignableFrom(t) && v is Drawable && v !== start ->
                            collectDrawableColor(v, depth + 1)
                        v != null && !t.isPrimitive && !t.name.startsWith("android.") && !t.name.startsWith("java.") &&
                            (n.contains("state") || n.contains("drawable") || n.contains("paint") || n.contains("color")) ->
                            reflectColorInObject(v, depth + 1, seen)
                        else -> null
                    }
                } catch (_: Throwable) { null }
                if (col != null && android.graphics.Color.alpha(col) > 0) return col
            }
            cl = cl.superclass
            g++
        }
        return null
    }

    /** dev-1102：收集对象里所有候选颜色（反射），供 Flyme 自定义圆角 Drawable 判浅色 */
    private fun allColorsOf(start: Any?, depth: Int = 0, seen: MutableSet<Int> = HashSet()): List<Int> {
        val out = ArrayList<Int>()
        if (start == null || depth > 4) return out
        if (!seen.add(System.identityHashCode(start))) return out
        val d = start as? Drawable
        if (d != null) {
            when (d) {
                is android.graphics.drawable.ColorDrawable -> { out.add(d.color); return out }
                is android.graphics.drawable.GradientDrawable -> {
                    runCatching { d.color?.defaultColor }.getOrNull()?.let { out.add(it) }
                    runCatching { d.colors }.getOrNull()?.forEach { out.add(it) }
                }
                // dev-1110：Layer/Ripple/State/Inset 这类容器 Drawable 直接递归子层，别只靠反射（android.* 字段会被跳过）
                is android.graphics.drawable.LayerDrawable -> {
                    for (i in 0 until d.numberOfLayers) {
                        allColorsOf(runCatching { d.getDrawable(i) }.getOrNull(), depth + 1, seen).forEach { out.add(it) }
                    }
                }
                is android.graphics.drawable.RippleDrawable -> {
                    for (i in 0 until d.numberOfLayers) {
                        allColorsOf(runCatching { d.getDrawable(i) }.getOrNull(), depth + 1, seen).forEach { out.add(it) }
                    }
                }
                is android.graphics.drawable.StateListDrawable -> {
                    allColorsOf(runCatching { d.current }.getOrNull(), depth + 1, seen).forEach { out.add(it) }
                }
                is android.graphics.drawable.InsetDrawable -> {
                    allColorsOf(runCatching { d.drawable }.getOrNull(), depth + 1, seen).forEach { out.add(it) }
                }
                is android.graphics.drawable.DrawableWrapper -> {
                    allColorsOf(runCatching { d.drawable }.getOrNull(), depth + 1, seen).forEach { out.add(it) }
                }
            }
        }
        var cl: Class<*>? = start.javaClass
        var g = 0
        while (cl != null && cl.name != "java.lang.Object" && g < 4) {
            for (f in cl.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val n = f.name.lowercase()
                val t = f.type
                val vo = runCatching { f.isAccessible = true; f.get(start) }.getOrNull() ?: continue
                when {
                    t == android.content.res.ColorStateList::class.java ->
                        (vo as? android.content.res.ColorStateList)?.defaultColor?.let { out.add(it) }
                    t == android.graphics.Paint::class.java ->
                        (vo as? android.graphics.Paint)?.let { out.add(it.color) }
                    (t == Int::class.javaPrimitiveType || t == Integer::class.java) &&
                        (n.contains("color") || n.contains("fill") || n.contains("tint") || n.contains("solid") || n.contains("bg")) ->
                        (vo as? Int)?.let { out.add(it) }
                    t == IntArray::class.java && n.contains("color") ->
                        (vo as? IntArray)?.forEach { out.add(it) }
                    Drawable::class.java.isAssignableFrom(t) && vo is Drawable && vo !== start ->
                        out.addAll(allColorsOf(vo, depth + 1, seen))
                    !t.isPrimitive && !t.name.startsWith("android.") && !t.name.startsWith("java.") &&
                        (n.contains("state") || n.contains("drawable") || n.contains("paint") || n.contains("color")) ->
                        out.addAll(allColorsOf(vo, depth + 1, seen))
                }
            }
            cl = cl.superclass
            g++
        }
        return out
    }

    /** dev-1104：QS 所有磁贴背景都透明玻璃化（含激活态蓝/橙底），文字颜色仍由系统按激活态白/黑切换 */
    private fun isQsLightCardDrawable(d: Drawable): Boolean {
        if (d is MediaGlassDrawable) return true
        if (!bgVisible(d)) return false
        val cn = d.javaClass.simpleName
        return d is android.graphics.drawable.ColorDrawable ||
            d is android.graphics.drawable.GradientDrawable ||
            d is android.graphics.drawable.RippleDrawable ||
            d is android.graphics.drawable.LayerDrawable ||
            d is android.graphics.drawable.StateListDrawable ||
            d is android.graphics.drawable.InsetDrawable ||
            cn.contains("SmoothCorner") || cn.contains("BackgroundBlur") || cn.contains("Drawable")
    }

    /** 同尺寸嵌套背景（外层 GradientDrawable + 内层 Ripple）只保留面积最大的一个 */
    private fun selectQsCards(raw: List<View>): List<View> {
        val light = raw.filter { v ->
            val d = v.background
            d != null && isQsLightCardDrawable(d)
        }.distinctBy { System.identityHashCode(it) }
            .sortedWith(compareByDescending<View> { if (visibleFraction(it) > 0.05f) 1 else 0 }
                .thenByDescending { it.width.toLong() * it.height.toLong() })
        val kept = ArrayList<View>()
        for (v in light) {
            val area = v.width.toLong() * v.height.toLong()
            var duplicate = false
            for (k in kept) {
                val nested = isDescendantOf(v, k) || isDescendantOf(k, v)
                if (!nested) continue
                val ka = k.width.toLong() * k.height.toLong()
                val small = minOf(area, ka).toFloat()
                val big = maxOf(area, ka).toFloat()
                if (big > 0 && small / big >= 0.72f) {
                    duplicate = true
                    break
                }
            }
            if (!duplicate) kept.add(v)
            if (kept.size >= 44) break
        }
        return kept
    }

    // ===== dev-1118 §19.271：长按蓝牙/无线后的详情面板与过渡形变卡片 =====

    /** 详情面板文案识别：必须同时出现面板主题（蓝牙/无线）与详情页证据（更多设置/已配对/可用网络…），
     *  普通 QS 磁贴组的「无线网络 未连接 / 蓝牙 未连接」没有证据词，不会被误收。 */
    private fun detailKindFromText(raw: String): String? {
        if (raw.isBlank()) return null
        val t = raw.lowercase()
            .replace(" ", "").replace("\u00A0", "").replace("|", "")
            .replace("\u2011", "-").replace("\u2013", "-")
        val bt = t.contains("蓝牙") || t.contains("bluetooth")
        val wifi = t.contains("无线网络") || t.contains("wlan") ||
            t.contains("wi-fi") || t.contains("wifi")
        val evidence = t.contains("更多设置") || t.contains("已配对") || t.contains("可用网络") ||
            t.contains("已保存") || t.contains("扫描") ||
            t.contains("moresettings") || t.contains("paired") || t.contains("available") ||
            t.contains("saved")
        if (!evidence) return null
        if (bt) return "蓝牙"
        if (wifi) return "无线网络"
        return null
    }

    private fun isDetailNamed(v: View): Boolean {
        var cur: View? = v
        var g = 0
        while (cur != null && g < 3) {
            val s = (cur.javaClass.simpleName + "|" + resName(cur)).lowercase()
            if (s.contains("detail") || s.contains("bluetooth") || s.contains("wifi") ||
                s.contains("wlan") || s.contains("morph") || s.contains("transition") ||
                s.contains("unfold") || s.contains("expand")
            ) return true
            cur = cur.parent as? View
            g++
        }
        return false
    }

    /** 排除通知中心/QS 整块容器与遮罩，只把详情浮层卡片当作目标 */
    private fun isDetailChrome(v: View): Boolean {
        val s = (v.javaClass.simpleName + "|" + resName(v)).lowercase()
        return s.contains("notificationshadewindow") || s.contains("notificationpanel") ||
            s.contains("notificationshade") || s.contains("notificationstack") ||
            s.contains("notificationsquick") || s.contains("stackscroll") ||
            s.contains("mzqscontainer") || s.contains("mzqspanel") ||
            s.contains("mzqqspanel") || s.contains("qscontainer") ||
            s.contains("qspanel") || s.contains("scrim") || s.contains("backdrop") ||
            s.contains("mediacontainer") || s.contains("mediacarousel") ||
            s.contains("media_carousel") || s.contains("qs_media_controls")
    }

    /** 轻量收集可见文字/无障描述，最多 140 个节点 */
    private fun collectDetailText(root: View): String {
        val sb = StringBuilder()
        val queue = ArrayDeque<View>()
        queue.add(root)
        var cnt = 0
        while (queue.isNotEmpty() && cnt < 140 && sb.length < 520) {
            val cur = queue.removeFirst()
            cnt++
            if (cur.visibility != View.VISIBLE) continue
            var own = ""
            if (cur is android.widget.TextView) {
                val tx = runCatching { cur.text?.toString() ?: "" }.getOrDefault("")
                if (tx.isNotBlank()) {
                    sb.append(tx).append('|')
                    own = tx
                }
            }
            val cd = runCatching { cur.contentDescription?.toString() ?: "" }.getOrDefault("")
            if (cd.isNotBlank() && cd != own) sb.append(cd).append('|')
            if (cur is ViewGroup) {
                val lim = minOf(cur.childCount, 48)
                for (i in 0 until lim) {
                    val c = cur.getChildAt(i)
                    if (c is View) queue.add(c)
                }
            }
        }
        return sb.toString()
    }

    /** dev-1125：详情卡底可能是 Flyme 自定义 Drawable 且 opacity 误报 TRANSPARENT，
     *  这里除透明 ColorDrawable / Ripple / 已包玻璃外一律视为可承载玻璃的底 */
    private fun isDetailSubstrateDrawable(d: Drawable?): Boolean {
        if (d == null || d is MediaGlassDrawable) return false
        if (d is android.graphics.drawable.ColorDrawable) {
            return (d.color ushr 24) != 0
        }
        if (d is android.graphics.drawable.RippleDrawable) return false
        return true
    }

    /** 浅色/白底圆角卡片 Drawable（含 Flyme 自定义圆角底）；透明、深色、已包玻璃都不算 */
    private fun isDetailLightDrawable(d: Drawable?): Boolean {
        if (d == null || d is MediaGlassDrawable) return false
        if (!bgVisible(d)) return false
        val cols = allColorsOf(d).filter { android.graphics.Color.alpha(it) >= 120 }
        val light = cols.any {
            android.graphics.Color.alpha(it) >= 160 &&
                android.graphics.Color.red(it) >= 185 &&
                android.graphics.Color.green(it) >= 185 &&
                android.graphics.Color.blue(it) >= 185
        }
        if (light) return true
        if (cols.isNotEmpty()) return false
        val cn = d.javaClass.simpleName.lowercase()
        return cn.contains("smoothcorner") || cn.contains("round") || cn.contains("background")
    }

    private fun isDetailBgCandidate(v: View): Boolean {
        if (v.visibility != View.VISIBLE) return false
        if (isDetailChrome(v) || isInNotificationRow(v)) return false
        if (nbvCls?.isInstance(v) ?: false) return false
        val d = v.background ?: return false
        return isDetailLightDrawable(d)
    }

    /** 详情卡片真正的白底 View：优先“最上层”覆盖整卡的浅色底（子层盖住父层时包子层），
     *  dev-1123：Flyme 圆角底常是自定义 Drawable 认不出颜色，降级为“任意覆盖整卡的可见背景层”，
     *  再不行找覆盖卡片的大子容器/背景子 View，避免把玻璃层插在整卡最底部却被内层白底盖住 */
    private fun findDetailBgView(cand: View): View? {
        val cb = cand.background
        if (cb is MediaGlassDrawable) {
            return if (qsDetailSaved.containsKey(cand) || qsDetailTargets.any { it === cand }) cand else null
        }
        val cw = cand.width
        val ch = cand.height
        if (cw <= 0 || ch <= 0) return null
        val full = cw.toLong() * ch.toLong()
        val lights = ArrayList<Pair<View, Int>>()
        val soft = ArrayList<Pair<View, Int>>()
        var seen = 0
        val queue = ArrayDeque<Pair<View, Int>>()
        queue.add(cand to 0)
        while (queue.isNotEmpty() && seen < 300) {
            val (cur, dep) = queue.removeFirst()
            seen++
            if (cur !== cand && (isDetailChrome(cur) || isInNotificationRow(cur))) continue
            val a = cur.width.toLong() * cur.height.toLong()
            if (a >= full * 60L / 100L) {
                val dbg = cur.background
                if (isDetailSubstrateDrawable(dbg)) {
                    soft.add(cur to dep)
                    if (isDetailLightDrawable(dbg)) lights.add(cur to dep)
                }
            }
            if (dep < 10 && cur is ViewGroup) {
                val lim = minOf(cur.childCount, 32)
                for (i in 0 until lim) {
                    val c = cur.getChildAt(i)
                    if (c is View && c.visibility == View.VISIBLE) queue.add(c to (dep + 1))
                }
            }
        }
        fun pick(list: List<Pair<View, Int>>): View? {
            var best: View? = null
            var bestArea = 0L
            var bestDepth = -1
            for ((a, dep) in list) {
                val aArea = a.width.toLong() * a.height.toLong()
                val coveredByChild = list.any { (b, _) ->
                    b !== a && isDescendantOf(b, a) &&
                        b.width.toLong() * b.height.toLong() >= aArea * 80L / 100L
                }
                if (coveredByChild) continue
                if (aArea > bestArea || (aArea == bestArea && dep > bestDepth)) {
                    best = a
                    bestArea = aArea
                    bestDepth = dep
                }
            }
            return best
        }
        var surface: View = pick(lights) ?: pick(soft) ?: cand
        // dev-1124：选中的可能是 LaunchableFrameLayout（bg=InsetDrawable），而真正整卡白底/内容在
        // 100% 面积的透明子容器里。逐层钻入占满父容器的 ViewGroup，把玻璃层插到最内层卡片容器顶部；
        // 若大子 View 是无背景的叶子（自己 onDraw 画白底），则记 anchor，玻璃层插到它之后的兄弟位置
        var guard = 0
        while (surface is ViewGroup && guard < 6) {
            guard++
            val sg = surface as ViewGroup
            val sArea = surface.width.toLong() * surface.height.toLong()
            if (sArea <= 0) break
            var big: View? = null
            var bigArea = 0L
            for (i in 0 until minOf(sg.childCount, 24)) {
                val c = sg.getChildAt(i)
                if (c.visibility != View.VISIBLE) continue
                val a = c.width.toLong() * c.height.toLong()
                if (a >= sArea * 80L / 100L && a > bigArea) {
                    big = c
                    bigArea = a
                }
            }
            val bc = big ?: break
            if (bc is android.widget.FrameLayout || bc.javaClass.simpleName.contains("ConstraintLayout")) {
                surface = bc
                continue
            }
            val idx = sg.indexOfChild(bc)
            if (idx >= 0 && idx < sg.childCount - 1) detailLayerAnchor[surface] = bc
            break
        }
        if (surface === cand) {
            // 无背景的大子 View 直接作为目标（只可能是前面 pick/钻取都没拿到的情况）
            var bigChild: View? = null
            var bigArea = 0L
            if (surface is ViewGroup) {
                for (i in 0 until minOf(surface.childCount, 16)) {
                    val c = surface.getChildAt(i)
                    if (c.visibility != View.VISIBLE) continue
                    val a = c.width.toLong() * c.height.toLong()
                    if (a >= full * 60L / 100L && a > bigArea) {
                        bigChild = c
                        bigArea = a
                    }
                }
            }
            if (bigChild is ViewGroup) return bigChild
            if (bigChild != null) {
                val idx = (surface as ViewGroup).indexOfChild(bigChild)
                if (idx >= 0 && idx < surface.childCount - 1) detailLayerAnchor[surface] = bigChild
            }
        }
        return surface
    }

    /** dev-1118 §19.271 / dev-1119 §19.272：详情卡片候选的几何与属性门槛（QS 根树与其它 SystemUI 窗口共用） */
    private fun maybeAddDetailCandidate(
        v: View, dep: Int, sw: Int, sh: Int, recentTouch: Boolean, out: MutableList<View>
    ) {
        if (dep > 30 || out.size >= 64) return
        if (v.visibility != View.VISIBLE || !v.isShown) return
        val dw = v.width
        val dh = v.height
        if (dw <= 0 || dh <= 0) return
        val dbg = v.background
        val dbgShow = dbg != null && bgVisible(dbg)
        val bigCard = dw >= sw * 0.62f && dh >= sh * 0.20f && dh <= sh * 0.90f
        // dev-1122：形变候选必须排除 QS 子树并抬高最小高度，避免连接组各行（bluetooth_container 430x129）
        // 和普通磁贴在触摸 3.2s 内被误当详情卡片，把 detailRaw 占满 48 个名额导致真正的详情窗漏扫
        val morphCard = recentTouch && dw >= sw * 0.30f && dh >= sh * 0.075f &&
            dh <= sh * 0.92f && (dbgShow || isDetailNamed(v))
        if ((bigCard || morphCard) && !isDetailChrome(v) && !isInNotificationRow(v) &&
            !isInQs(v) && !(nbvCls?.isInstance(v) ?: false)
        ) {
            out.add(v)
        }
    }

    /** 选出详情卡片目标：大卡片（整宽浮层）或长按窗口内的形变中间层；同一卡片只保留最外一层 */
    private fun selectQsDetailTargets(
        raw: List<View>, sw: Int, sh: Int, extraIds: Set<Int> = emptySet()
    ): List<DetailPick> {
        val now = SystemClock.uptimeMillis()
        val recent = now - lastShadeTouchAt < 3200L
        val out = ArrayList<DetailPick>()
        val seen = HashSet<Int>()
        val sorted = raw.filter { it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE }
            .sortedByDescending { it.width.toLong() * it.height.toLong() }
            .take(24)
        for (v in sorted) {
            if (out.size >= 3) break
            val w = v.width
            val h = v.height
            if (w < 60 || h < 40) continue
            if (isInQs(v)) continue
            val text = collectDetailText(v)
            var kind = detailKindFromText(text)
            val big = w >= sw * 0.62f && h >= sh * 0.20f && h <= sh * 0.90f
            val fromExtra = extraIds.contains(System.identityHashCode(v))
            if (kind == null) {
                val t = text.lowercase().replace(" ", "")
                val hasTopic = t.contains("蓝牙") || t.contains("bluetooth") ||
                    t.contains("无线网络") || t.contains("wlan") || t.contains("wifi") || t.contains("wi-fi")
                val named = isDetailNamed(v) || v.javaClass.simpleName.contains("LaunchableFrame")
                // 独立详情窗里的大卡片：即使文案还没加载出「更多设置/已配对」也认；
                // 主树形变候选必须不位于 QS 子树且满足尺寸门槛（见 maybeAddDetailCandidate）
                if (hasTopic && ((fromExtra && big) ||
                        (recent && named && !isInQs(v) && w >= sw * 0.30f && h >= sh * 0.075f))) {
                    kind = if (t.contains("蓝牙") || t.contains("bluetooth")) "蓝牙" else "无线网络"
                }
            }
            if (kind == null && fromExtra && big) kind = "详情"
            if (kind == null) continue
            val bg = findDetailBgView(v) ?: continue
            if (qsTileTargets.any { it === bg }) continue
            if (!seen.add(System.identityHashCode(bg))) continue
            if (out.any { isDescendantOf(bg, it.bg) || isDescendantOf(it.bg, bg) }) continue
            val label = "${kind}:${bg.javaClass.simpleName}:${resName(bg).ifBlank { "-" }} " +
                "${bg.width}x${bg.height} 文=${text.replace('\n', ' ').take(34)}"
            out.add(DetailPick(bg, kind, label))
        }
        return out
    }

    /** dev-1123：详情目标结构诊断，记录宿主自身与占面积 ≥18% 的大子 View 的 bg/fg，定位白底层在哪一层 */
    private fun buildDetailStruct(host: View): String {
        val full = host.width.toLong() * host.height.toLong()
        val sb = StringBuilder()
        sb.append("宿=").append(host.javaClass.simpleName).append(':').append(resName(host).ifBlank { "-" })
            .append(' ').append(host.width).append('x').append(host.height)
            .append(" lt=").append(host.layerType)
            .append(" bg=").append(bgDesc(host.background))
            .append(" fg=").append(bgDesc(host.foreground))
        var pv = host.parent as? View
        var pg = 0
        sb.append(" 父lt=")
        while (pv != null && pg < 4) {
            sb.append(pv.javaClass.simpleName).append(':').append(pv.layerType)
            if (pg < 3) sb.append('>')
            pv = pv.parent as? View
            pg++
        }
        if (host is ViewGroup) {
            var cnt = 0
            for (i in 0 until minOf(host.childCount, 16)) {
                val c = host.getChildAt(i) ?: continue
                if (c.visibility != View.VISIBLE) continue
                val a = c.width.toLong() * c.height.toLong()
                if (full <= 0 || a < full * 18L / 100L) continue
                if (cnt >= 6) break
                sb.append(" [").append(i).append(']').append(c.javaClass.simpleName).append(':')
                    .append(resName(c).ifBlank { "-" })
                    .append(' ').append(c.width).append('x').append(c.height)
                    .append('(').append(a * 100L / full).append("%)")
                    .append(" bg=").append(bgDesc(c.background))
                    .append(" fg=").append(bgDesc(c.foreground))
                    .append(';')
                cnt++
            }
            // dev-1125：再列一层大孙 View，直接看白底画在哪个子层
            var gc = 0
            if (host is ViewGroup) {
                for (i in 0 until minOf(host.childCount, 16)) {
                    val c = host.getChildAt(i) as? ViewGroup ?: continue
                    if (c.visibility != View.VISIBLE) continue
                    val ca = c.width.toLong() * c.height.toLong()
                    if (full <= 0 || ca < full * 40L / 100L) continue
                    for (j in 0 until minOf(c.childCount, 12)) {
                        val g = c.getChildAt(j) ?: continue
                        if (g.visibility != View.VISIBLE) continue
                        val ga = g.width.toLong() * g.height.toLong()
                        if (ga < full * 25L / 100L) continue
                        if (gc >= 4) break
                        sb.append(" >").append(i).append('.').append(j).append(' ')
                            .append(g.javaClass.simpleName).append(':').append(resName(g).ifBlank { "-" })
                            .append(' ').append(g.width).append('x').append(g.height)
                            .append('(').append(ga * 100L / full).append("%)")
                            .append(" bg=").append(bgDesc(g.background))
                            .append(" fg=").append(bgDesc(g.foreground)).append(';')
                        gc++
                    }
                    if (gc >= 4) break
                }
            }
        }
        return sb.toString().take(420)
    }

    private fun buildDetailProbeInfo(picks: List<DetailPick>, raw: List<View>): String {
        if (picks.isNotEmpty()) {
            return picks.joinToString("；") { it.label }.take(320)
        }
        val near = ArrayList<String>()
        for (v in raw.sortedByDescending { it.width.toLong() * it.height.toLong() }) {
            if (near.size >= 2) break
            if (v.background == null) continue
            val t = collectDetailText(v).replace('\n', ' ').take(28)
            if (t.isBlank()) continue
            near.add("${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} ${v.width}x${v.height} " +
                "bg=${v.background?.javaClass?.simpleName ?: "null"} 文=$t")
        }
        return if (near.isEmpty()) "无候选" else "未配[${near.joinToString("；")}]".take(320)
    }

    /** dev-1104：ToggleSeekBar 整条玻璃绘制（onDraw before）；白色轨道层压制，蓝色进度层保留不透明 */
    private fun appendHookWhat(cur: String, add: String, cap: Int = 96): String =
        if (cur.isBlank()) add.take(cap) else (cur + "+" + add).take(cap)

    private fun isSliderBarView(v: View): Boolean =
        v.javaClass.simpleName.contains("ToggleSeekBar") ||
            v.javaClass.simpleName.contains("SeekBar") ||
            qsSliderTargets.any { it === v }

    private fun hookSliderDraw(cls: Class<*>) {
        val fn = Hooks.hookFn ?: return
        var c: Class<*>? = cls
        var guard = 0
        while (c != null && guard < 6) {
            val n = c.name
            if (n == "android.view.View" || n == "android.view.ViewGroup") break
            val key = n
            // dev-1110：按类去重，不再用全局 sliderDrawHookWhat 提前 return——否则只挂到第一个 slider 类，
            // 折叠/展开若用不同类（或自定义叶子）后续类永远挂不上
            if (sliderDrawHooked.contains(key)) return
            val od = c.declaredMethods.firstOrNull {
                it.name == "onDraw" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Canvas::class.java
            }
            if (od != null) {
                val clsSimpleName = c.simpleName
                val clsFullName = c.name
                val ok = runCatching {
                    fn(od, { p ->
                        val v = p.thisObject as? View ?: return@fn
                        val cv = p.args?.getOrNull(0) as? Canvas ?: return@fn
                        runCatching { sliderDrawBefore(v, cv) }
                    }, { p ->
                        val v = p.thisObject as? View ?: return@fn
                        val cv = p.args?.getOrNull(0) as? Canvas ?: return@fn
                        runCatching { sliderDrawAfter(v, cv) }
                    })
                    true
                }.getOrDefault(false)
                if (ok) {
                    sliderDrawHooked.add(key)
                    sliderDrawHookWhat = appendHookWhat(sliderDrawHookWhat, "od:$clsSimpleName")
                    Hooks.log("$TAG: slider draw hook onDraw(before) on $clsFullName")
                    return
                }
            }
            c = c.superclass
            guard++
        }
    }

    private fun sliderDrawBefore(v: View, cv: Canvas) {
        if (!isSliderBarView(v) || !enabled(v.context) || !v.isShown ||
            v.width < 60 || v.height < 100
        ) {
            if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
            return
        }
        if (!drawSliderGlass(v, cv, 1f)) {
            if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
            restoreSliderLayersFor(v)
            return
        }
        runCatching { ensureSliderLayers(v) }
        // dev-1109：原绘制的蓝条/白轨（已压制）可能超出胶囊圆角范围（矩形/小圆角进度层），
        // 在 onDraw 前把画布裁到整条胶囊圆角路径内，蓝条不再溢出条带底部/边角。
        // dev-1110：save/active 成对管理，clipPath 异常时立即 restore，避免 Canvas 状态失衡
        var saved = false
        try {
            val r = minOf(v.width, v.height) * 0.5f
            val pill = Path()
            pill.addRoundRect(0f, 0f, v.width.toFloat(), v.height.toFloat(),
                r, r, Path.Direction.CW)
            cv.save()
            saved = true
            sliderActiveDraw[v] = true
            cv.clipPath(pill)
        } catch (_: Throwable) {
            sliderActiveDraw.remove(v)
            if (saved) runCatching { cv.restore() }
        }
    }

    private fun sliderDrawAfter(v: View, cv: Canvas) {
        val active = sliderActiveDraw.remove(v) == true
        if (!active) return
        try {
            if (enabled(v.context) && v.isShown) {
                drawSliderGlass(v, cv, 0.30f)
            }
        } finally {
            runCatching { cv.restore() }
        }
    }

    internal fun drawSliderGlass(host: View, canvas: Canvas, glassAlpha: Float = 1f): Boolean {
        val ctx = host.context ?: return false
        val on = enabled(ctx) &&
            runCatching { GlassStyle.lensOn(ctx) && !GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        if (!on) return false
        val w = host.width
        val h = host.height
        if (w < 60 || h < 100 || !host.isShown || !parentVisible(host)) return false
        if (!GlassGpu.available()) return false
        val r = minOf(w, h) * 0.5f
        val plan = buildPlan(host, w, h, r, 0, 0, false, glassAlpha.coerceIn(0.05f, 1f)) ?: return false
        // dev-1112 §19.265：磨砂开时 4 条亮度/音量滑块统一为「模糊中心+染色+AGSL边缘带」；
        // before 画底层、after 以 0.30 同款磨砂面盖在蓝条上；无模糊帧回退整面 AGSL。
        val frostedQs = runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        if (frostedQs) {
            if (drawFrostedFace(host, canvas, plan)) return true
            qsFrostedFallbackCnt.incrementAndGet()
        }
        return draw(host, canvas, plan, edgeOnly = false)
    }

    private fun currentDrawableOf(v: View): Drawable? {
        if (!sliderCurrentFieldTried) {
            sliderCurrentFieldTried = true
            var c: Class<*>? = v.javaClass
            while (c != null && c.name != "java.lang.Object") {
                val cc = c
                val f = runCatching { cc.getDeclaredField("mCurrentDrawable") }.getOrNull()
                if (f != null) {
                    runCatching { f.isAccessible = true }
                    sliderCurrentField = f
                    break
                }
                c = c.superclass
            }
        }
        return runCatching { sliderCurrentField?.get(v) as? Drawable }.getOrNull()
    }

    private class NoDrawTrackDrawable(private val src: Drawable) : Drawable() {
        private val pad = android.graphics.Rect()
        private val hasPad: Boolean = runCatching { src.getPadding(pad) }.getOrDefault(false)
        override fun draw(canvas: Canvas) {}
        override fun getIntrinsicWidth(): Int = src.intrinsicWidth
        override fun getIntrinsicHeight(): Int = src.intrinsicHeight
        override fun getPadding(padding: android.graphics.Rect): Boolean {
            if (!hasPad) return false
            padding.set(pad)
            return true
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSPARENT
    }

    private fun isWhiteTrackLayer(d: Drawable): Boolean {
        if (d is NoDrawTrackDrawable) return false
        val cn = d.javaClass.simpleName
        val candidate = d is android.graphics.drawable.ColorDrawable ||
            d is android.graphics.drawable.GradientDrawable ||
            cn.contains("Gradient") || cn.contains("SmoothCorner") || cn.contains("Color") ||
            cn.contains("Round") || cn.contains("Background") || cn.contains("Track")
        if (!candidate) return false
        // dev-1106：紧凑态白轨可能是半透明白（如 #CCFFFFFF/#B3FFFFFF），放宽 alpha 门槛，
        // 只要存在足够亮的浅色且没有饱和彩色就按白轨处理
        val all = allColorsOf(d).filter { android.graphics.Color.alpha(it) >= 80 }
        if (all.isEmpty()) return false
        val hasLight = all.any {
            android.graphics.Color.red(it) >= 200 && android.graphics.Color.green(it) >= 200 &&
                android.graphics.Color.blue(it) >= 200 && android.graphics.Color.alpha(it) >= 80
        }
        val hasSaturated = all.any {
            val r = android.graphics.Color.red(it)
            val g = android.graphics.Color.green(it)
            val b = android.graphics.Color.blue(it)
            (maxOf(r, g, b) - minOf(r, g, b)) > 60
        }
        return hasLight && !hasSaturated
    }

    private fun ensureSliderLayers(v: View) {
        val d = currentDrawableOf(v) as? android.graphics.drawable.LayerDrawable ?: return
        val old = sliderSaved[v]
        if (old != null && old.isNotEmpty()) {
            val first = old[0].first
            if (first === d) {
                // dev-1110：同一 LayerDrawable 可能被系统把层换回白轨；确认每个压制位仍是 NoDraw 才跳过
                val intact = old.all { (ld, idx, _) ->
                    runCatching {
                        idx >= 0 && idx < ld.numberOfLayers && ld.getDrawable(idx) is NoDrawTrackDrawable
                    }.getOrDefault(false)
                }
                if (intact) return
            }
            restoreSliderLayersFor(v)
        }
        val list = ArrayList<Triple<android.graphics.drawable.LayerDrawable, Int, Drawable>>()
        for (i in 0 until d.numberOfLayers) {
            val ld = runCatching { d.getDrawable(i) }.getOrNull() ?: continue
            if (isWhiteTrackLayer(ld)) {
                val ok = runCatching { d.setDrawable(i, NoDrawTrackDrawable(ld)) }.isSuccess
                if (ok) list.add(Triple(d, i, ld))
            }
        }
        if (list.isNotEmpty()) sliderSaved[v] = list
    }

    private fun restoreSliderLayersFor(v: View) {
        val list = sliderSaved.remove(v) ?: return
        for ((ld, idx, orig) in list.reversed()) {
            runCatching {
                // dev-1110：只还原仍被我们压制成 NoDraw 的层；系统若已自行换层，不覆盖系统新 Drawable
                if (idx >= 0 && idx < ld.numberOfLayers && ld.getDrawable(idx) is NoDrawTrackDrawable) {
                    ld.setDrawable(idx, orig)
                }
            }
        }
        runCatching { v.invalidate() }
    }

    private fun restoreAllSliderLayers() {
        val keys = ArrayList(sliderSaved.keys)
        for (v in keys) restoreSliderLayersFor(v)
    }

    /** dev-1097：转储滑块自定义 View 与背景/颜色/绘制相关的字段，便于定位 ToggleSeekBar 自绘底色 */
    private fun dumpSliderFields(v: View): String {
        val sb = StringBuilder("${v.javaClass.simpleName}{")
        var c: Class<*>? = v.javaClass
        var g = 0
        var cnt = 0
        val allow = arrayOf("paint", "color", "drawable", "track", "thumb", "bg", "background", "tint", "radius", "progress", "level", "unchecked", "checked", "seek", "bar")
        while (c != null && c.name != "android.view.View" && g < 4 && cnt < 12) {
            for (f in c.declaredFields) {
                if (f.isSynthetic || java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val n = f.name.lowercase()
                val wanted = allow.any { n.contains(it) } ||
                    Drawable::class.java.isAssignableFrom(f.type) ||
                    f.type == android.graphics.Paint::class.java ||
                    f.type == android.content.res.ColorStateList::class.java
                if (!wanted) continue
                runCatching { f.isAccessible = true }.getOrNull()
                val vo = runCatching { f.get(v) }.getOrNull()
                val desc = when (vo) {
                    null -> "null"
                    is android.graphics.drawable.ColorDrawable -> "#${Integer.toHexString(vo.color)}"
                    is android.graphics.drawable.LayerDrawable -> {
                        val parts = ArrayList<String>()
                        for (li in 0 until vo.numberOfLayers) {
                            if (parts.size >= 4) break
                            val c = vo.getDrawable(li)
                            val cs = allColorsOf(c).filter { android.graphics.Color.alpha(it) > 0 }.take(2)
                                .joinToString(",") { "#${Integer.toHexString(it)}" }
                            parts.add("${c?.javaClass?.simpleName ?: "null"}$cs")
                        }
                        "LD[" + parts.joinToString(";") + "]"
                    }
                    is Drawable -> vo.javaClass.simpleName
                    is android.graphics.Paint -> "Paint(c=${Integer.toHexString(vo.color)},a=${vo.alpha})"
                    is Int -> "0x${Integer.toHexString(vo)}"
                    is Float -> "%.2f".format(vo)
                    is Boolean -> vo.toString()
                    else -> vo.javaClass.simpleName
                }
                if (cnt < 12) {
                    if (cnt > 0) sb.append(',')
                    sb.append(f.name).append('=').append(desc)
                    cnt++
                }
            }
            c = c.superclass
            g++
        }
        return sb.append('}').toString()
    }

    private fun bgDesc(d: Drawable?): String {
        if (d == null) return "null"
        val cn = d.javaClass.simpleName
        if (d is android.graphics.drawable.ColorDrawable) return "${cn}=#${Integer.toHexString(d.color)}"
        val op = runCatching { d.opacity }.getOrNull() ?: -9
        return "${cn}($op)"
    }

    /**
     * 排除顶部小 QS 面板（控制中心媒体播放器不在本版范围）。
     * dev-1084：不能按祖先含 QuickSettings/ControlCenter 排除——通知面板根容器就是
     * NotificationsQuickSettingsContainer，会把通知中心里的媒体卡也整个排除掉。
     */
    private fun isInQs(v: View): Boolean {
        var p: ViewParent? = v.parent
        var guard = 0
        while (p != null && guard < 28) {
            if (p is View) {
                val n = p.javaClass.simpleName
                if (n == "QSPanel" || n == "MzQSPanel" || n == "MzQQSPanel" ||
                    n == "MzQSContainerImpl" || n == "QSContainerImpl"
                ) return true
            }
            p = p.parent
            guard++
        }
        return false
    }

    private fun containsSeek(v: View): Boolean {
        val q = ArrayDeque<View>()
        q.add(v)
        var n = 0
        while (q.isNotEmpty() && n < 160) {
            val cur = q.removeFirst()
            n++
            val cn = cur.javaClass.simpleName
            if (cn.contains("SeekBar") || cn.contains("Progress") || cn.contains("Slider")) return true
            val rn = resName(cur)
            if (rn.contains("progress") || rn.contains("seek")) return true
            if (cur is ViewGroup) {
                for (i in 0 until cur.childCount) {
                    val c = cur.getChildAt(i)
                    if (c is View) q.add(c)
                }
            }
        }
        return false
    }

    /** 背景 Drawable 是否真的会画出东西（透明 ColorDrawable 不算，dev-1086） */
    private fun bgVisible(d: Drawable): Boolean {
        if (d is android.graphics.drawable.ColorDrawable) {
            return (d.color ushr 24) != 0
        }
        return runCatching { d.opacity != PixelFormat.TRANSPARENT }.getOrDefault(true)
    }

    /** 在候选子树（含往上 3 层外框）里找覆盖整卡、带可见背景 Drawable 的那个 View */
    private fun findBgView(candidate: View): View? {
        val cw = candidate.width
        val ch = candidate.height
        var best: View? = null
        var bestArea = 0
        var bestDep = -99
        fun consider(v: View, dep: Int) {
            if (v.visibility != View.VISIBLE) return
            if (nbvCls?.isInstance(v) ?: false) return
            val d = v.background ?: return
            if (d is MediaGlassDrawable || !bgVisible(d)) return
            if (v.width >= cw * 0.85f && v.height >= ch * 0.85f) {
                val area = v.width * v.height
                // dev-1087：同样覆盖整卡时优先更内层的背景（外层容器往往只是透明/模糊底，
                // 真正白底在里层子 View 上；之前按面积最大会一直选到外层 MediaCarouseTransitionLayout）
                if (area > bestArea * 1.15f || (area >= bestArea * 0.85f && dep > bestDep)) {
                    bestArea = area
                    best = v
                    bestDep = dep
                }
            }
        }
        // 候选 + 往上 3 层外框（尺寸不能明显超出卡片），深度记为负
        var up: View? = candidate
        var ug = 0
        while (up != null && ug <= 3) {
            if (up.width <= (cw * 1.12f).toInt() && up.height <= (ch * 1.25f).toInt()) consider(up, -1 - ug)
            up = up.parent as? View
            ug++
        }
        val q = ArrayDeque<Pair<View, Int>>()
        q.add(candidate to 0)
        var n = 0
        while (q.isNotEmpty() && n < 360) {
            val (v, dep) = q.removeFirst()
            n++
            consider(v, dep)
            if (dep < 6 && v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(c to dep + 1)
                }
            }
        }
        return best
    }

    /** dev-1101：媒体卡是否有可见内容；空态（无文字/无图/无描述）不包玻璃，避免空玻璃壳 */
    private fun mediaHasContent(candidate: View): Boolean {
        val q = ArrayDeque<View>()
        q.add(candidate)
        var n = 0
        while (q.isNotEmpty() && n < 240) {
            val v = q.removeFirst()
            n++
            if (v.visibility != View.VISIBLE) continue
            if (v is android.widget.TextView) {
                if (!v.text.isNullOrBlank()) return true
            } else if (v is android.widget.ImageView) {
                if (v.drawable != null) return true
            }
            if (!v.contentDescription.isNullOrBlank()) return true
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(c)
                }
            }
        }
        return false
    }

    /** dev-1101：媒体卡候选子树诊断（深度 ≤8，含文字/图片/可见性） */
    private fun candidateKids(candidate: View): String {
        val sb = StringBuilder()
        val q = ArrayDeque<Pair<View, Int>>()
        q.add(candidate to 0)
        var n = 0
        var out = 0
        while (q.isNotEmpty() && n < 300 && out < 12) {
            val (v, dep) = q.removeFirst()
            n++
            if (dep > 0) {
                val txt = (v as? android.widget.TextView)?.text?.toString()?.trim()?.take(10)
                val hasImg = (v as? android.widget.ImageView)?.drawable != null
                val bgd = v.background
                if ((txt != null && txt.isNotEmpty()) || hasImg || bgd != null) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(dep).append(v.javaClass.simpleName)
                    if (txt != null && txt.isNotEmpty()) sb.append('『').append(txt).append('』')
                    sb.append(' ').append(v.width).append('x').append(v.height)
                    if (v.visibility != View.VISIBLE) sb.append("!v")
                    if (v.alpha < 0.99f) sb.append(" a=").append("%.2f".format(v.alpha))
                    if (bgd != null) sb.append(" bg=").append(bgd.javaClass.simpleName)
                    out++
                }
            }
            if (dep < 8 && v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(c to dep + 1)
                }
            }
        }
        return sb.toString()
    }

    /** dev-1101：记录 view 轮廓（圆形/空？）用于诊断 clipToOutline 是否可能裁掉子内容 */
    private fun outlineDesc(v: View): String {
        val o = Outline()
        val ok = runCatching { v.outlineProvider?.getOutline(v, o) }.isSuccess
        val bg = v.background
        val origOk = if (bg != null) runCatching { bg.getOutline(o) }.isSuccess else false
        return "r${"%.0f".format(o.radius)}" + (if (o.isEmpty) "空" else "") +
            (if (ok) "" else "!op") + (if (origOk) "" else "!bg")
    }

    /** dev-1087：排查媒体卡层级，记录覆盖 80% 卡片或带背景的子 View（限 8 个） */
    private fun candidateTree(candidate: View): String {
        val cw = candidate.width
        val ch = candidate.height
        val sb = StringBuilder()
        val q = ArrayDeque<Pair<View, Int>>()
        q.add(candidate to 0)
        var n = 0
        var out = 0
        while (q.isNotEmpty() && n < 160 && out < 8) {
            val (v, dep) = q.removeFirst()
            n++
            val bg = v.background
            val big = v.width >= cw * 0.80f && v.height >= ch * 0.80f
            if (v.visibility == View.VISIBLE && (big || bg != null) && !(nbvCls?.isInstance(v) ?: false)) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(dep).append(v.javaClass.simpleName).append(':').append(resName(v))
                    .append(' ').append(v.width).append('x').append(v.height)
                    .append(" bg=").append(bg?.javaClass?.simpleName ?: "null")
                out++
            }
            if (dep < 5 && v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(c to dep + 1)
                }
            }
        }
        return sb.toString()
    }

    private fun describeView(v: View): String {
        val bg = v.background
        return "${v.javaClass.simpleName}:${resName(v)}@${v.width}x${v.height}" +
            " bg=${bg?.javaClass?.simpleName ?: "null"}" +
            " op=${runCatching { bg?.opacity }.getOrNull() ?: "-"}" +
            " el=${v.elevation.toInt()}"
    }

    /**
     * dev-1092：收集媒体卡子树内所有大面积可见背景 View。
     * 17:29 截图出现「玻璃底 + 白色圆角内盒」两层：外层 MediaCarouseTransitionLayout 已被包，
     * 内层内容盒仍带白底/模糊底盖在上面；只包一个背景盖不住它，必须全收掉（≤8 个）。
     */
    private fun collectMediaBgViews(candidate: View, primary: View): List<View> {
        val out = ArrayList<View>()
        if (primary.isAttachedToWindow) out.add(primary)
        val cw = candidate.width.coerceAtLeast(1)
        val ch = candidate.height.coerceAtLeast(1)
        val q = ArrayDeque<Pair<View, Int>>()
        q.add(candidate to 0)
        var n = 0
        while (q.isNotEmpty() && n < 300 && out.size < 8) {
            val (v, dep) = q.removeFirst()
            n++
            if (v.visibility != View.VISIBLE) continue
            if (v !== primary && !(nbvCls?.isInstance(v) ?: false)) {
                val bg = v.background
                val w = v.width
                val h = v.height
                if (bg != null && bg !is MediaGlassDrawable && bgVisible(bg) &&
                    w >= cw * 0.30f && h >= ch * 0.45f && w * h >= cw * ch * 0.18f
                ) {
                    if (out.none { it === v }) out.add(v)
                }
            }
            if (dep < 10 && v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i)
                    if (c is View) q.add(c to (dep + 1))
                }
            }
        }
        return out
    }

    private fun addMediaTarget(candidate: View, bg: View) {
        if (mediaTargets.none { it.bg === bg }) mediaTargets.add(MediaTarget(candidate, bg))
        if (mediaTargetBg == null || mediaTargetBg === bg) {
            mediaTargetBg = bg
            mediaTargetCand = candidate
        }
    }

    private fun wrapMediaView(bg: View, candidate: View) {
        synchronized(mediaWraps) {
            val old = mediaWraps[bg]
            // dev-1089：系统把背景改回 BackgroundBlurDrawable 时要能重包；仍是我们的才跳过
            if (old != null && bg.background === old) {
                // 背景还在，但底层子 View 可能被系统摘了：补回/重挂
                if (!isMediaDrawClassHooked(candidate.javaClass)) runCatching { addGlassLayer(candidate) }
                addMediaTarget(candidate, bg)
                attachMediaPreDraw(bg)
                return
            }
        }
        val orig = bg.background ?: return
        if (orig is MediaGlassDrawable) {
            orig.candidateRef = candidate
            addMediaTarget(candidate, bg)
            attachMediaPreDraw(bg)
            return
        }
        val d = MediaGlassDrawable(bg, orig, candidate)
        val info = "${bg.javaClass.simpleName}:${resName(bg)} bg=${orig.javaClass.simpleName} " +
            "op=${runCatching { orig.opacity }.getOrDefault(-1)} " +
            "轮=${outlineDesc(bg)} " +
            "父=${parentNames(bg)} 候=${candidate.javaClass.simpleName} " +
            "树[${candidateTree(candidate)}]"
        runCatching { bg.background = d }
        synchronized(mediaWraps) { mediaWraps[bg] = d }
        addMediaTarget(candidate, bg)
        attachMediaPreDraw(bg)
        // 优先用绘制钩子（类级、跟着 View 走）；没挂上才回退插底层子 View
        if (!isMediaDrawClassHooked(candidate.javaClass)) runCatching { addGlassLayer(candidate) }
        val pInfo = runCatching { " 祖=${candidateParents(candidate)}" }.getOrDefault("")
        mediaWrapInfo = info + pInfo
        updateHasTargets()
        runCatching { GlassSnapshot.register(bg) }
        runCatching { bg.invalidate() }
        Hooks.log("$TAG: media wrapped $info")
    }

    /** dev-1088：在媒体卡候选根（FrameLayout）最底层插入一个整面玻璃子 View，内容照常画在它上面 */
    private fun addGlassLayer(candidate: View) {
        if (candidate !is FrameLayout) return
        val existing = synchronized(mediaLayers) { mediaLayers[candidate] }
        if (existing != null) {
            // 被系统 removeAllViews/addView 摘掉时补回 index 0
            if (existing.parent == null) {
                val lp = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                runCatching { candidate.addView(existing, 0, lp) }
                runCatching { existing.invalidate() }
            }
            return
        }
        val layer = MediaGlassLayerView(candidate.context)
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        val ok = runCatching { candidate.addView(layer, 0, lp) }.isSuccess
        if (ok) {
            synchronized(mediaLayers) { mediaLayers[candidate] = layer }
            runCatching { layer.invalidate() }
            Hooks.log("$TAG: media glass layer added to ${candidate.javaClass.simpleName} ${candidate.width}x${candidate.height}")
        }
    }

    /**
     * dev-1089：媒体卡容器（MediaContainerView 等）自己会重排/重建子 View，插进去的层会被摘掉。
     * 直接给它类上声明的 onDraw/dispatchDraw 挂钩子，每帧在白底之后、子内容之前画玻璃，跟着类走。
     * 只挂自定义类自己声明的方法，碰到 FrameLayout/ViewGroup 即停，避免挂钩框架绘制热路径。
     */
    /** dev-1102：候选卡内已有在屏的玻璃包装背景（轮播页等）时，根钩子让位，让背景 Drawable 跟着页面滚动自绘 */
    private fun hasLiveMediaWrap(candidate: View): Boolean {
        val list = ArrayList<Pair<View, MediaGlassDrawable>>()
        synchronized(mediaWraps) {
            for ((v, d) in mediaWraps) {
                val same = d.candidateRef === candidate || mediaTargets.any { it.candidate === candidate && it.bg === v }
                if (same) list.add(v to d)
            }
        }
        for ((v, d) in list) {
            if (v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
                v.width >= candidate.width * 0.60 && v.height >= candidate.height * 0.60 &&
                v.background === d
            ) return true
        }
        return false
    }

    private fun isMediaDrawHost(v: View): Boolean {
        if (mediaTargetCand === v) return true
        return mediaTargets.any { it.candidate === v }
    }

    private fun isMediaDrawClassHooked(cls: Class<*>): Boolean {
        var c: Class<*>? = cls
        var g = 0
        while (c != null && g < 6) {
            if (mediaDrawHooked.contains(c.name)) return true
            c = c.superclass
            g++
        }
        return false
    }

    private fun hookMediaDraw(cls: Class<*>) {
        val fn = Hooks.hookFn ?: return
        var c: Class<*>? = cls
        var guard = 0
        while (c != null && guard < 4) {
            val n = c.name
            if (n == "android.widget.FrameLayout" || n == "android.view.ViewGroup" ||
                n == "android.view.View" || n == "android.widget.LinearLayout"
            ) break
            val key = c.name
            if (mediaDrawHooked.contains(key)) return
            // 优先 dispatchDraw before（根容器 onDraw/背景之后、子内容之前）
            val dd = c.declaredMethods.firstOrNull {
                it.name == "dispatchDraw" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Canvas::class.java
            }
            val od = c.declaredMethods.firstOrNull {
                it.name == "onDraw" && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == Canvas::class.java
            }
            if (dd != null) {
                val ok = runCatching {
                    fn(dd, { p ->
                        val v = p.thisObject as? View
                        val cv = p.args?.getOrNull(0) as? Canvas
                        if (v != null && cv != null && enabled(v.context) && isMediaDrawHost(v)) {
                            if (hasLiveMediaWrap(v)) {
                                if (lastHookPainted === v) lastHookPainted = null
                            } else {
                                val ok = drawMedia(v, cv, transparentForLayer)
                                if (ok) lastHookPainted = v else if (lastHookPainted === v) lastHookPainted = null
                            }
                            if (mediaTargets.any { it.candidate === v } || v === mediaTargetCand) scheduleMediaRewrap()
                        }
                    }, null)
                    true
                }.getOrDefault(false)
                if (ok) {
                    mediaDrawHooked.add(key)
                    mediaDrawHookWhat = appendHookWhat(mediaDrawHookWhat, "dp:${c.simpleName}")
                    removeMediaLayers()
                    Hooks.log("$TAG: media draw hook dispatchDraw on ${c.name}")
                    return
                }
            }
            if (od != null) {
                val ok = runCatching {
                    fn(od, null, { p ->
                        val v = p.thisObject as? View
                        val cv = p.args?.getOrNull(0) as? Canvas
                        if (v != null && cv != null && enabled(v.context) && isMediaDrawHost(v)) {
                            if (hasLiveMediaWrap(v)) {
                                if (lastHookPainted === v) lastHookPainted = null
                            } else {
                                val ok = drawMedia(v, cv, transparentForLayer)
                                if (ok) lastHookPainted = v else if (lastHookPainted === v) lastHookPainted = null
                            }
                            // dev-1092：钩子每次画完顺带检查目标背景是否被系统改回，改回就尽快重包
                            if (mediaTargets.any { it.candidate === v } || v === mediaTargetCand) scheduleMediaRewrap()
                        }
                    })
                    true
                }.getOrDefault(false)
                if (ok) {
                    mediaDrawHooked.add(key)
                    mediaDrawHookWhat = appendHookWhat(mediaDrawHookWhat, "od:${c.simpleName}")
                    removeMediaLayers()
                    Hooks.log("$TAG: media draw hook onDraw on ${c.name}")
                    return
                }
            }
            c = c.superclass
            guard++
        }
    }

    private fun removeMediaLayers() {
        val layers = synchronized(mediaLayers) { mediaLayers.entries.map { it.key to it.value } }
        for ((parent, layer) in layers) runCatching { (parent as? ViewGroup)?.removeView(layer) }
        synchronized(mediaLayers) { mediaLayers.clear() }
    }

    private val transparentForLayer = android.graphics.drawable.ColorDrawable(0)

    private fun candidateParents(v: View): String {
        val sb = StringBuilder()
        var cur: View? = v.parent as? View
        var g = 0
        while (cur != null && g < 4) {
            if (sb.isNotEmpty()) sb.append('<')
            sb.append(cur.javaClass.simpleName).append(':').append(resName(cur))
            val b = cur.background
            if (b != null) sb.append('(').append(b.javaClass.simpleName).append(')')
            cur = cur.parent as? View
            g++
        }
        return sb.toString()
    }

    private fun parentNames(v: View): String {
        val sb = StringBuilder()
        var p: ViewParent? = v.parent
        var g = 0
        while (p != null && g < 5) {
            if (p is View) {
                if (sb.isNotEmpty()) sb.append('<')
                sb.append(p.javaClass.simpleName)
                val bg = p.background
                if (bg != null) sb.append("(").append(bg.javaClass.simpleName).append(')')
            }
            p = p.parent
            g++
        }
        return sb.toString()
    }

    private fun mediaRadius(view: View, w: Int, h: Int): Float {
        val target = detailHostOf(view)
        val o = Outline()
        runCatching { target.outlineProvider?.getOutline(target, o) }
        val r = o.radius
        if (r > 0.5f) return r
        val bg = target.background
        val bgTarget = if (bg is MediaGlassDrawable) bg.orig else bg
        val guessed = drawableRadiusOf(bgTarget)
        if (guessed > 0.5f) return guessed
        return defaultCardRadius(target, w, h)
    }

    /** dev-1118 §19.271：从原生 Drawable（含 Layer/Ripple/Inset/包装层与反射字段）取实际圆角；
     *  详情卡片比媒体卡高得多，不能再拿 min(w,h)*0.14 猜一个过圆的角 */
    private fun drawableRadiusOf(d: Drawable?, depth: Int = 0): Float {
        if (d == null || depth > 3) return -1f
        when (d) {
            is android.graphics.drawable.GradientDrawable -> {
                val r = runCatching { d.cornerRadius }.getOrDefault(-1f)
                if (r > 0.5f) return r
                val radii = runCatching { d.cornerRadii }.getOrNull()
                if (radii != null && radii.isNotEmpty()) {
                    val m = maxOf(radii[0], radii.getOrElse(2) { 0f }, radii.getOrElse(4) { 0f }, radii.getOrElse(6) { 0f })
                    if (m > 0.5f) return m
                }
            }
            is android.graphics.drawable.LayerDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    val r = drawableRadiusOf(runCatching { d.getDrawable(i) }.getOrNull(), depth + 1)
                    if (r > 0.5f) return r
                }
            }
            is android.graphics.drawable.RippleDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    val r = drawableRadiusOf(runCatching { d.getDrawable(i) }.getOrNull(), depth + 1)
                    if (r > 0.5f) return r
                }
            }
            is android.graphics.drawable.DrawableWrapper -> {
                val r = drawableRadiusOf(runCatching { d.drawable }.getOrNull(), depth + 1)
                if (r > 0.5f) return r
            }
        }
        val byMethod = runCatching {
            val m = d.javaClass.getMethod("getCornerRadius")
            (m.invoke(d) as? Float) ?: -1f
        }.getOrDefault(-1f)
        if (byMethod > 0.5f) return byMethod
        // Flyme 自定义圆角 Drawable 常见字段名 radius / cornerRadius / mRadius / mCornerRadius
        var cl: Class<*>? = d.javaClass
        var g = 0
        while (cl != null && cl.name != "java.lang.Object" && g < 3) {
            for (f in cl.declaredFields) {
                val n = f.name.lowercase()
                if ((f.type == java.lang.Float.TYPE || f.type == Int::class.javaPrimitiveType) &&
                    (n == "radius" || n == "cornerradius" || n == "mradius" || n == "mcornerradius" ||
                        n.contains("corner") && n.contains("radius"))
                ) {
                    val v = runCatching { f.isAccessible = true; f.get(d) }.getOrNull()
                    val rv = when (v) {
                        is Float -> v
                        is Int -> v.toFloat()
                        else -> -1f
                    }
                    if (rv > 0.5f) return rv
                }
            }
            cl = cl.superclass
            g++
        }
        return -1f
    }

    private fun defaultCardRadius(view: View, w: Int, h: Int): Float {
        val host = detailHostOf(view)
        val detail = qsDetailTargets.any { it === host } || qsDetailLayers.containsKey(host)
        return minOf(w, h) * (if (detail) 0.06f else 0.14f)
    }

    private fun isDetailGlassHost(host: View): Boolean {
        val mapped = detailHostOf(host)
        return (host as? MediaGlassLayerView)?.detailRole == true ||
            detailLayerHost.containsKey(host) ||
            qsDetailTargets.any { it === host || it === mapped } ||
            qsDetailLayers.containsKey(host) || qsDetailLayers.containsKey(mapped)
    }

    /** dev-1145：详情玻璃每帧失败原因计数；原因切换时写一条关键日志，避免刷屏。 */
    private fun recordDetailGlass(reason: String, extra: String = "") {
        when (reason) {
            "ok" -> dgOkCnt.incrementAndGet()
            "gate" -> dgGateCnt.incrementAndGet()
            "gpu" -> dgGpuCnt.incrementAndGet()
            "frame" -> dgFrameCnt.incrementAndGet()
            "plan" -> dgPlanCnt.incrementAndGet()
            "draw" -> dgDrawFailCnt.incrementAndGet()
        }
        if (reason != dgLastReason) {
            dgLastReason = reason
            detailGlassInfo = if (extra.isBlank()) reason else "$reason $extra"
            if (dgLogCnt.incrementAndGet() <= 24) traceKey("dglass $reason $extra".take(300))
        }
    }

    /** AGSL 详情玻璃真正画出后，把 clearDetailAncBg 临时替换的祖先 tint 撤成透明，避免纯色板盖住折射。 */
    private fun clearAncBackingAfterGlass(host: View) {
        for (v in detailAncBgSaved.keys.toList()) {
            if (detailAncGlassCleared[v] == true) continue
            var p: View? = host
            var match = false
            var g = 0
            while (p != null && g < 8) {
                if (p === v) { match = true; break }
                p = p.parent as? View
                g++
            }
            if (!match) continue
            detailAncGlassCleared[v] = true
            inViewWhiteSwap = true
            try {
                v.background = android.graphics.drawable.ColorDrawable(0)
                v.invalidate()
            } finally {
                inViewWhiteSwap = false
            }
            traceKey("anc glass-clear ${viewTraceId(v)}")
        }
    }

    /** §19.249：媒体卡 Glass Drawable 的绘制入口（在对象内部访问私有 Plan/draw/counters） */
    internal fun drawMedia(host: View, canvas: Canvas, orig: Drawable): Boolean {
        val ctx = host.context ?: return false
        val detailGlass = isDetailGlassHost(host)
        val glassEnabled = runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val lensOn = runCatching { GlassStyle.lensOn(ctx) }.getOrDefault(false)
        val classic = runCatching { GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        val wallOn = runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false)
        val stripOn = runCatching { GlassStyle.lowLatencyStripEnabled(ctx) }.getOrDefault(false)
        // dev-1146 §19.299：QS/媒体/详情统一先回到 dev-1143 已验证门控。
        // 注意：本类 enabled(ctx) 是“通知中心玻璃皮肤”总开关 shadeGlassSkin，不是磨砂材质 GlassStyle.enabled。
        val shadeOn = enabled(ctx)
        val on = shadeOn && lensOn && !classic
        if (!on) {
            if (detailGlass) {
                recordDetailGlass(
                    "gate",
                    "shade=${if (shadeOn) 1 else 0} frost=${if (glassEnabled) 1 else 0} " +
                        "lens=${if (lensOn) 1 else 0} wall=${if (wallOn) 1 else 0} " +
                        "strip=${if (stripOn) 1 else 0} classic=${if (classic) 1 else 0}"
                )
            }
            return false
        }
        val w = host.width
        val h = host.height
        if (w < 80 || h < 40) {
            if (detailGlass) recordDetailGlass("size", "${w}x$h")
            return false
        }
        // dev-1152 §19.305：详情层在 onDraw 里被调到就说明已经在画了，不再用 isShown/parentVisible 二次拦截
        // （10:52 日志 详情玻璃=ok0/gate0/…/兜底5：全部计数为 0 且在静默返回，详情透明玻璃退回 1126 前的问题）。
        if (!detailGlass && (!host.isShown || !parentVisible(host))) return false
        if (!GlassGpu.available()) {
            mediaFallback.incrementAndGet()
            if (detailGlass) recordDetailGlass("gpu")
            return false
        }
        val r = mediaRadius(host, w, h)
        val plan = buildPlan(host, w, h, r, 0, 0, false, 1f)
        if (plan == null) {
            if (detailGlass) recordDetailGlass("frame", "wall=${if (wallOn) 1 else 0} strip=${if (stripOn) 1 else 0}")
            return false
        }
        // dev-1112 §19.265：QS 磁贴在磨砂档统一切到磨砂样式；dev-1118 §19.271 蓝牙/无线详情卡片沿用同一磨砂口径；
        // 系统媒体卡保持原整面玻璃口径。
        val qsTile = isQsFrostedHost(host)
        val frostedQs = qsTile && glassEnabled
        var ok = frostedQs && drawFrostedFace(host, canvas, plan)
        if (!ok) {
            if (frostedQs) qsFrostedFallbackCnt.incrementAndGet()
            ok = draw(host, canvas, plan, edgeOnly = false)
        }
        val dHost = detailHostOf(host)
        if (ok) {
            mediaPainted.incrementAndGet()
            if (qsDetailTargets.any { it === dHost }) qsDetailDrawnCnt++
            if (detailGlass) {
                // dev-1146：止血版只记录 AGSL 成功，不额外撤离祖先兜底底色，避免与恢复链交叉。
                recordDetailGlass("ok", "${w}x${h} tint=#${"%08X".format(plan.tint)}")
            }
        } else {
            mediaFallback.incrementAndGet()
            if (qsDetailTargets.any { it === dHost }) qsDetailDrawFailCnt++
            if (detailGlass) recordDetailGlass("draw")
        }
        return ok
    }

    /** dev-1118 §19.271：普通 QS 磁贴 + 蓝牙/无线详情卡片在磨砂档共用「模糊中心+染色+四边折射」 */
    private fun isQsFrostedHost(host: View): Boolean =
        qsTileTargets.any { it === host } || qsDetailTargets.any { it === host } ||
            detailLayerHost.containsKey(host)

    /** dev-1088：媒体卡玻璃底层子 View（只画整面 AGSL 玻璃，不拦触摸、不画内容） */
    private class MediaGlassLayerView(context: Context) : View(context) {
        var drewOnce = false
        /** dev-1152 §19.305：详情卡专用的玻璃层（ensureDetailLayer 创建），即使映射表被清也能认出是详情玻璃。 */
        var detailRole = false
        private val fallback = android.graphics.drawable.ColorDrawable(0)
        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            drewOnce = true
            if (!ShadeGlassSkin.drawMedia(this, canvas, fallback)) {
                // dev-1151：AGSL 详情玻璃没画出来时，至少铺一块同圆角玻璃色底，避免露出白色替底。
                ShadeGlassSkin.drawDetailGlassFallback(this, canvas)
            }
        }
    }

    private fun drawDetailGlassFallback(layer: View, canvas: Canvas) {
        val w = layer.width
        val h = layer.height
        if (w <= 0 || h <= 0) return
        val r = minOf(w, h) * 0.06f
        // dev-1154 §19.307：详情 AGSL 失败兜底与形变 substrate 同色 #74D9A9E3，不用通知卡的 #AAD9A9E3。
        detailFallbackPaint.color = detailMorphColor
        canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), r, r, detailFallbackPaint)
        dgFallbackCnt.incrementAndGet()
        val n = dgFallbackLogged.incrementAndGet()
        if (n <= 8) traceKey("dglass fallback ${viewTraceId(layer)} ${w}x${h} r=${r.toInt()}")
    }

    /**
     * §19.249：包住系统媒体卡原生背景 Drawable。玻璃可用时整面画 AGSL 玻璃并跳过原生白底；
     * 关开关/无透镜/无帧/绘制失败一律回退原生 Drawable，不出现空白卡片。
     */
    private class MediaGlassDrawable(
        val host: View,
        val orig: Drawable,
        @Volatile var candidateRef: View? = null
    ) : Drawable() {
        override fun draw(canvas: Canvas) {
            // dev-1102：轮播页滚动时由本 Drawable 按自身屏幕坐标自绘玻璃，跟着页面一起滑动；
            // 根钩子只在该页没有在屏玻璃包装背景时才兜底画整面（hasLiveMediaWrap=false），不会叠两层。
            val c = candidateRef
            if (c != null && ShadeGlassSkin.lastHookPainted === c && !host.isAttachedToWindow) return
            if (ShadeGlassSkin.drawMedia(host, canvas, orig)) return
            val b = bounds
            runCatching { orig.setBounds(b.left, b.top, b.right, b.bottom) }
            orig.draw(canvas)
        }

        override fun getOutline(outline: Outline) {
            runCatching { orig.getOutline(outline) }
            // dev-1101：原底（Flyme BackgroundBlurDrawable 等）不给轮廓时回退圆角矩形，
            // 避免 clipToOutline 拿到空 Outline 把子内容整块裁掉（表现为空玻璃壳）
            if (outline.isEmpty) {
                val b = bounds
                if (b.width() > 0 && b.height() > 0) {
                    val r = ShadeGlassSkin.defaultCardRadius(host, b.width(), b.height())
                    runCatching { outline.setRoundRect(b, r) }
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            orig.alpha = alpha
        }

        override fun getOpacity(): Int =
            runCatching { orig.opacity }.getOrDefault(android.graphics.PixelFormat.TRANSLUCENT)

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            orig.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getColorFilter(): android.graphics.ColorFilter? = null

        override fun getPadding(padding: android.graphics.Rect): Boolean = orig.getPadding(padding)
    }

    /** §19.238：父链上有 View 不可见才回退；alpha 不再看（淡入淡出由系统渲染层统一乘算） */
    private fun parentVisible(view: View): Boolean {
        var cur: ViewParent? = view.parent
        var guard = 0
        while (cur != null && guard < 10) {
            if (cur is View && cur.visibility != View.VISIBLE) return false
            cur = cur.parent
            guard++
        }
        return true
    }

    private fun radiusOf(view: View, w: Int, h: Int): Float {
        val clip = intOf(view, fClipRadius, -1)
        if (clip > 0) return clip.toFloat()
        val f = fRadii
        val radii = if (f == null) null else runCatching { f.get(view) as? FloatArray }.getOrNull()
        if (radii != null && radii.isNotEmpty()) {
            val r = maxOf(
                radii[0],
                radii.getOrElse(2) { 0f },
                radii.getOrElse(4) { 0f },
                radii.getOrElse(6) { 0f }
            )
            if (r > 0.5f) return r
        }
        return minOf(w, h) * 0.20f
    }

    private fun intOf(view: View, f: Field?, def: Int): Int =
        if (f == null) def else runCatching { f.getInt(view) }.getOrDefault(def)

    private fun boolOf(view: View, f: Field?, def: Boolean): Boolean =
        if (f == null) def else runCatching { f.getBoolean(view) }.getOrDefault(def)
}