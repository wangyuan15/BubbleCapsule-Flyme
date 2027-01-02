package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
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
import java.util.concurrent.atomic.AtomicLong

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

    // dev-1182 §19.336：编辑页 AGSL 只包可见磁贴；进入/退出使用迟滞，避免边缘反复包裹
    private const val EDIT_GLASS_ENTER_FRACTION = 0.05f
    private const val EDIT_GLASS_EXIT_FRACTION = 0.02f

    // dev-1184 §19.338：编辑/添加面板期间仅降低 AGSL 输入纹理的线性采样精度，退出即恢复。
    private const val EDIT_SAMPLE_RATIO = 0.25f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clipPath = Path()
    private val loc = IntArray(2)
    // dev-1170：复用 Rect 算可见比例，避免每帧为每个磁贴新建 Rect
    private val vfRect = android.graphics.Rect()
    // dev-1170：通知中心/QS 的 Qyin 光感涂层（每个宿主一个实例，避免每帧按不同尺寸重建梯度）
    private val qyinFxByHost = WeakHashMap<View, QyinGlassFx>()
    private val coatRect = RectF()
    private val coatPath = Path()
    // dev-1170：性能只读计数（probeQs 全树扫描次数/耗时、applyQsTrans 帧数/耗时/最多块数）
    @Volatile private var qsProbeMsCnt = 0
    @Volatile private var qsProbeMsSum = 0L
    @Volatile private var qsCacheSkipCnt = 0
    @Volatile private var qsCollapseKeepCnt = 0
    @Volatile private var qsHiddenNoWrapCnt = 0
    // dev-1254 §19.411：记录系统方块磁贴换回 SmoothCorner 时的调用栈，定位换底发起路径（限流只读）。
    @Volatile private var qsSwapStackInfo = ""
    @Volatile private var qsSwapStackCnt = 0
    private var qsSwapStackAt = 0L
    // dev-1255 §19.412：系统 handleStateChanged/setClickable 写白底被截住时，让同调用栈的 after 观察钩子跳过记白帧。
    @Volatile private var qsStateKeepCnt = 0
    // dev-1256 §19.413：展开通知中心时只对顶部 compact 控制区做局部补扫（不进 9000 节点全树）。
    @Volatile private var qsCompactScanCnt = 0
    @Volatile private var qsCompactWrapCnt = 0
    private var lastQsCompactScanAt = 0L
    private val qsBgBlockedFlag = ThreadLocal<Boolean>()
    @Volatile private var qsProbeMsMax = 0L
    @Volatile private var qsTransFrames = 0
    @Volatile private var qsTransMsSum = 0L
    @Volatile private var qsTransTilesMax = 0
    // dev-1170：Qyin 光感涂层实际绘制次数（诊断）
    @Volatile private var qyinCoatCnt = 0
    // dev-1171：滚动/触摸期被合并延后的全树扫描次数
    @Volatile private var qsDeferCnt = 0
    // dev-1171：磁贴背景事件包裹 / 可见子树补包 / 滚动帧 / AGSL 绘制耗时
    @Volatile private var qsEventWrapCnt = 0
    @Volatile private var qsSweepWrapCnt = 0
    @Volatile private var qsScrollFrames = 0
    // dev-1172：滚动窗帧间隔（preDraw 墙钟），统计掉帧/最大帧间隔
    @Volatile private var qsJankFrames = 0
    @Volatile private var qsFrameMsSum = 0L
    @Volatile private var qsFrameMsMax = 0L
    private var lastQsFrameAt = 0L
    @Volatile private var qsGpuDrawCnt = 0
    @Volatile private var qsGpuDrawUsSum = 0L
    @Volatile private var qsGpuDrawUsMax = 0L
    private var lastQsSweepAt = 0L
    // dev-1373 §19.544：托管目标名单清理（移除 detached 的旧磁贴引用，防强引用累积）。
    private var lastQsPruneAt = 0L
    private val pruneDetachedCnt = AtomicLong(0L)
    @Volatile private var pruneDetachedInfo = ""
    // dev-1173：翻页方向/滚动路径与包裹时机只读统计
    // gestureMode：0=无，1=横向翻页，2=垂直滚动；gestureDir：-1=手指左滑/下一页，+1=右滑/上一页
    @Volatile private var qsGestureMode = 0
    @Volatile private var qsGestureDir = 0
    @Volatile private var qsGestureAt = 0L
    private var qsDownX = 0f
    private var qsDownY = 0f
    @Volatile private var qsFlingLeftCnt = 0
    @Volatile private var qsFlingRightCnt = 0
    @Volatile private var qsWrapHLeft = 0
    @Volatile private var qsWrapHRight = 0
    @Volatile private var qsWrapVert = 0
    @Volatile private var qsWrapIdle = 0
    @Volatile private var qsScrollXLeft = 0
    @Volatile private var qsScrollXRight = 0
    @Volatile private var qsScrollXCls: Class<*>? = null
    // dev-1174：offset 翻页/滚动时补刷新的滑块/详情 onDraw 玻璃目标次数
    @Volatile private var qsOffsetOverlayCnt = 0
    // dev-1180：页面级翻页位移/scrollTo 触发全量 QS 玻璃失效的次数与时间戳
    @Volatile private var qsMoveFullCnt = 0
    private var lastQsMoveFullAt = 0L
    // dev-1180：主 QS 被筛掉/漏包的磁贴诊断（最多 4 条）
    @Volatile private var qsMissInfo = ""
    // dev-1189：当前展开态真实可见但未包上玻璃的磁贴，以及 MediaGlassDrawable 绘制回退原因。
    @Volatile private var qsBareInfo = ""
    @Volatile private var qsGlassDrawRejectCnt = 0
    @Volatile private var qsRimDegradedCnt = 0
    @Volatile private var qsClipFullCnt = 0
    @Volatile private var qsSettleRefreshCnt = 0
    private var qsScrollBusyPrev = false
    private var qsSettleRunnable: Runnable? = null
    @Volatile private var bTintOverlayCnt = 0
    private val bTintOverlayPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    @Volatile private var qsGlassDrawFailReason = ""
    @Volatile private var qsGlassDrawFailAt = 0L
    // dev-1181：编辑页可见磁贴定向补扫节流
    private var lastEditSweepAt = 0L
    // dev-1175：滚动期原本会触发全树扫描的 staleTiles 被拦下次数（验证全树扫描只在展开时发生）
    @Volatile private var qsProbeSkipCnt = 0
    private var lastProbeSkipAt = 0L
    // dev-1209 §19.363：下拉通知中心时系统会重建紧凑 QS 磁贴宿主，旧目标失配后整片磁贴停在系统白底，
    // 直到点一下触发补扫才变玻璃。可见态若屏内没有任何已包玻璃的磁贴，则 300ms 节流补扫并立即重包。
    @Volatile private var qsTightProbeCnt = 0
    @Volatile private var qsTightWrapCnt = 0
    @Volatile private var qsTightRejectCnt = 0
    @Volatile private var qsTightInfo = ""
    @Volatile private var qsHookNewTileCnt = 0
    private var qsTightLastAt = 0L
    private var qsTightWinCnt = 0
    // dev-1213 §19.367：展开后延时补探 + 磁贴换底被拒不进玻璃的原因快照
    @Volatile private var qsPostExpandProbeAt = 0L
    // dev-1214 §19.368：展开补探分 3 段（+420/+1120/+1820ms），覆盖系统在展开动画后才绑好的新磁贴实例；并做一次连接卡实测探针
    private var qsPostExpandLeft = 0
    @Volatile private var qsConnProbeAt = 0L
    @Volatile private var qsConnProbeInfo = ""
    @Volatile private var qsParentProbeInfo = ""
    @Volatile private var qsWrapRejCnt = 0
    @Volatile private var qsWrapRejInfo = ""
    private var qsWrapRejAt = 0L
    @Volatile private var qsApplyRejCnt = 0
    @Volatile private var qsApplyRejInfo = ""
    private var qsApplyRejAt = 0L
    @Volatile private var qsBgHookEntryCnt = 0
    @Volatile private var qsDrawHookEntryCnt = 0
    @Volatile private var qsDrawRejCnt = 0
    @Volatile private var qsDrawSkipInfo = ""
    private var qsDrawSkipAt = 0L
    // dev-1210 §19.364：QS 被判不可见而整批 restoreQsTrans 时的失联快照（只读探针，1s 节流）
    @Volatile private var qsLostInfo = ""
    private var qsLostAt = 0L
    private var lastShadeRootCheckAt = 0L
    @Volatile private var qsCompactVisibleCnt = 0
    // dev-1176：滑动手势暂停详情连拍/巡检（连拍只服务长按详情，不再让普通滑动每下触发 12+ 次全树扫描）
    @Volatile private var touchGestureMoved = false
    @Volatile private var touchDownActive = false
    // dev-1307 §19.463：触摸按下时刻；普通点击（<320ms）不再触发详情连拍全树探针。
    @Volatile private var touchDownAt = 0L
    private var touchDownRawX = 0f
    private var touchDownRawY = 0f
    @Volatile private var qsBurstSkipCnt = 0
    private val tileBgHooked = java.util.concurrent.atomic.AtomicBoolean(false)
    // dev-1214 §19.368：主 QS 磁贴「重绘即补」——hook View.draw(Canvas) 前检查，命中磁贴类且仍是浅白底就当场包玻璃
    private val tileDrawHooked = java.util.concurrent.atomic.AtomicBoolean(false)
    private val qsDrawClsCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>()
    @Volatile private var qsDrawWrapCnt = 0
    // dev-1216 §19.370：隐藏态系统换底即时重包计数/快照（QS 不可见时系统 setBackground 换回原底也立刻换回玻璃）
    @Volatile private var qsHiddenWrapCnt = 0
    @Volatile private var qsHiddenRejCnt = 0
    @Volatile private var qsHiddenInfo = ""
    private var qsHiddenInfoAt = 0L
    // dev-1217 §19.371：探针孤儿清理真正还原（仅已 detach 的旧 View）计数
    @Volatile private var qsCleanRestoreCnt = 0
    @Volatile private var qsHiddenSizeSkipCnt = 0
    private val tileBgSelf =
        java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    // dev-1388 §19.559：所有曾成功包裹 QS 玻璃的宿主（含还原后仍注册在 GlassSnapshot 的旧 ImageView）
    private val qsWrappedKnown =
        java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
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
    @Volatile private var noLensAt = 0L
    @Volatile private var noLensWhy = ""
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
    // dev-1363 §19.534：模块自家注入窗（title=bubblecapsule_*，如宿主小面板 bubblecapsule_panel）
    // 的行底色不得被媒体卡玻璃包装（MediaGlassDrawable）接管，否则会走 B 模糊中心/边带路径把
    // 整颗 GlassPillDrawable 顶掉，横屏只剩顶部一条平色带。以下全是只读诊断计数/末条。
    @Volatile private var ownWrapBlockCnt = 0L
    @Volatile private var ownWrapBlockInfo = ""
    @Volatile private var ownMediaPathCnt = 0L
    @Volatile private var ownMediaPathInfo = ""
    @Volatile private var ownMediaPathAt = 0L
    @Volatile private var ownStillWrapped = 0L
    @Volatile private var ownStillWrappedInfo = ""
    @Volatile private var mediaScanRootInfo = ""
    // dev-1364 §19.535：QS 磁贴换底钩子（onTileBackgroundChanged/wrapQsTile/QS 扫描）对自家注入窗的拦截与摘除。
    // 根因：View.setBackground after 钩子把 bubblecapsule_panel 行当 QS 浅底白卡包成 MediaGlassDrawable(orig=GP)，
    // 登记进 qsTileTargets（不进 mediaWraps）后走主 QS 玻璃路径顶掉整颗 GlassPillDrawable。
    @Volatile private var ownQsSkipCnt = 0L
    @Volatile private var ownQsSkipAt = 0L
    @Volatile private var ownQsSkipInfo = ""
    @Volatile private var ownQsUnwrapCnt = 0L
    @Volatile private var ownQsUnwrapInfo = ""
    /** dev-1093：QS/控制中心只读层级探针（不改背景、不挂钩） */
    @Volatile private var qsProbeInfo = ""
    // dev-1308 §19.464：单次 probeQs 分段耗时（遍历/详窗/收集/执行），定位 30ms+ 峰值来源。
    @Volatile private var qsProbePhaseInfo = ""
    @Volatile private var qsProbeWorstInfo = ""
    // dev-1310 §19.466：主树 BFS 复用预分配环形队列，避免每次探针分配 1300+ 个 Triple/ArrayDeque 节点。
    private val qsProbeQView = arrayOfNulls<View>(9001)
    private val qsProbeQDep = IntArray(9001)
    private val qsProbeQInQs = BooleanArray(9001)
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
    // dev-1177：QS 添加磁贴面板测试——该面板磁贴不画 AGSL/边缘折射，改用 shade 窗层系统级模糊
    // dev-1179：只允许「QS 编辑态」磁贴进入；原背景可能是 MediaGlassDrawable（需原样恢复）或原系统底
    // dev-1192：bg 统一表示「编辑前原背景」（玻璃或原系统底），退出/释放直接装回 bg；
    // composite 始终是 EditAgslOverBlurDrawable（磨砂档 blur!=null，透明/纹理 blur=null 只画整面 AGSL）。
    private data class EditTileSaved(
        val bg: Drawable?,
        val raw: Drawable?,
        val nativeBlur: Drawable? = null,
        val composite: Drawable? = null,
        val frosted: Boolean = false
    )
    private val addPanelTiles = CopyOnWriteArrayList<View>()
    private val addPanelSaved = LinkedHashMap<View, EditTileSaved>()
    // dev-1185：编辑滚动中已释放的玻璃块暂存到退出，避免 release 后丢失主 QS 回迁凭据。
    private val editReleasedSaved = LinkedHashMap<View, EditTileSaved>()
    private val addPanelNativeBlur = WeakHashMap<View, Drawable>()
    // dev-1194 §19.348：目标 B 主 QS/媒体/详情/滑块磨砂的系统实时模糊中心缓存。
    // 与编辑页 addPanelNativeBlur 分开管理，不设为 View.background，只在组合绘制/滑块 before 中 draw，
    // 避免触发 setBackground 换底钩子；按屏内可见门控画，收起/恢复时统一清空。
    private val bBlurCache = WeakHashMap<View, Drawable>()
    private val bBlurColorApplied = java.util.WeakHashMap<View, Boolean>()
    private val bBlurStyleSig = WeakHashMap<View, Long>()
    private val bBlurFailUntil = WeakHashMap<View, Long>()
    // dev-1202 §19.356：记录模块创建过的系统模糊 Drawable，仅用于诊断反射聚合器时区分“模块 vs 原生”。
    private val allModuleBlurDrawables = WeakHashMap<Drawable, Boolean>()
    private val bParkCnt = AtomicLong(0L)
    private val bEditParkCnt = AtomicLong(0L)
    // dev-1219 §19.373：收起/回桌面主动停 B 模糊区（不等磁贴下一帧 draw），防桌面残留模糊
    private val bCollapseParkCnt = AtomicLong(0L)
    @Volatile private var bCollapseParkInfo = ""
    @Volatile private var moduleBlurSeen = false
    @Volatile private var lastPanelSurfAlpha = 1f
    // dev-1337：只读取证——名称含 status 的 Surface 最近一次 Transaction.setAlpha，不参与判定。
    @Volatile private var statusBarSurfName = "-"
    @Volatile private var statusBarSurfAlpha = -1f
    @Volatile private var statusBarSurfAt = 0L
    fun statusBarSurfaceProbe(): String {
        if (statusBarSurfAt <= 0L) return "-"
        val age = SystemClock.uptimeMillis() - statusBarSurfAt
        return "${statusBarSurfName}=${"%.2f".format(statusBarSurfAlpha)}@${age}ms"
    }
    // dev-1227 §19.381：可见 QS 白底现场冻结（只读）。记录最后一次可见主 QS 磁贴/滑块画玻璃失败或未包玻璃的现场，
    // 收起后仍可在 summary 查到（展开时无法点诊断入口）。
    @Volatile private var qsWhiteFreezeInfo = ""
    private val qsWhiteFreezeCnt = AtomicLong(0L)
    private val qsWhiteFreezeLogged = AtomicLong(0L)
    private var qsWhiteFreezeLastAt = 0L
    // dev-1223 §19.377：玻璃拒绝当帧同步停该 host 模糊的计数；祖先 alpha 低但在屏放行的计数
    private val bSyncParkCnt = AtomicLong(0L)
    private val bAncPassCnt = AtomicLong(0L)
    private val bOrigBlurOffPass = AtomicLong(0L)
    private val bBlurClipPath = Path()
    private val bBlurRect = android.graphics.RectF()
    // dev-1205 §19.359：模糊 Drawable 绘制前按磁贴圆角裁剪（系统 Drawable 圆角不生效时兜底）。
    private val bBlurRoundRect = android.graphics.RectF()
    private val mainQsWithdrawCnt = AtomicLong(0L)
    // dev-1206 §19.360：收起即停按命中码拆分计数（窗a/窗移/收a/收移），排查是否再次误判。
    private val mainQsWithdrawKindCnt =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder>()
    @Volatile private var mainQsWithdrawLast = ""
    // dev-1200 §19.354：横屏 QS 玻璃/模糊不超过原生左界 B；竖屏编辑玻璃/模糊按真实可见子矩形收口。
    private val landBoundDrawReject = AtomicLong(0L)
    private val landBoundBReject = AtomicLong(0L)
    private val landBoundWrapReject = AtomicLong(0L)
    private val landBoundUnwrap = AtomicLong(0L)
    private val landBClipCnt = AtomicLong(0L)
    private val editBoundClipCnt = AtomicLong(0L)
    private val editBoundEmptyCnt = AtomicLong(0L)
    @Volatile private var landBLastSubmitInfo = ""
    @Volatile private var landBLastInfoAt = 0L
    @Volatile private var landLastUnwrapAt = 0L
    @Volatile private var glassBoundBCache = -1
    @Volatile private var glassBoundBAt = 0L
    @Volatile private var editCoverSnap: List<EditCoverLayer> = emptyList()
    @Volatile private var editCoverSnapAt = 0L
    // dev-1326 §19.488：QS 编辑页收纳面板界线只读探针。只记录候选容器与越界绘制现场，不改变裁切/显隐。
    @Volatile private var editBoundarySnap: List<EditBoundary> = emptyList()
    @Volatile private var editBoundarySnapAt = 0L
    @Volatile private var editBoundaryInfo = ""
    @Volatile private var editBoundaryAt = 0L
    private val editBoundaryEvalCnt = AtomicLong(0L)
    private val editCrossCnt = AtomicLong(0L)
    private val editCrossTopCnt = AtomicLong(0L)
    private val editCrossBottomCnt = AtomicLong(0L)
    @Volatile private var editCrossAt = 0L
    @Volatile private var editCrossLast = ""
    @Volatile private var editCrossFrozen = ""
    private val editCrossHistory = ArrayDeque<String>()
    private var editCrossHistAt = 0L
    private var editBoundaryDrawThrottleAt = 0L
    // dev-1327 §19.489：按真实资源 ID 冻结收纳滚动容器/上选区，避免 dev-1326 把磁贴内分隔线误判成界线。
    @Volatile private var editPanelSnap: List<EditPanelNode> = emptyList()
    @Volatile private var editPanelInfo = ""
    @Volatile private var editPanelFrozenInfo = ""
    @Volatile private var editPanelAt = 0L
    @Volatile private var editPanelLowerRef: java.lang.ref.WeakReference<View>? = null
    @Volatile private var editPanelLowerY = -1
    @Volatile private var editPanelScrollY = Integer.MIN_VALUE
    private val editPanelScrollHistory = ArrayDeque<String>()
    private var editPanelScrollHistAt = 0L
    // dev-1328 §19.490：即使 qsEditMode 门控漏检，也直接按 tile_edit_scroll_view 做只读采样。
    @Volatile private var standalonePanelRef: java.lang.ref.WeakReference<View>? = null
    @Volatile private var standalonePanelInfo = ""
    @Volatile private var standaloneFrozenInfo = ""
    @Volatile private var standaloneAt = 0L
    @Volatile private var standaloneShownAt = 0L
    @Volatile private var standaloneWasShown = false
    @Volatile private var standaloneLowerY = -1
    @Volatile private var standaloneScrollY = Integer.MIN_VALUE
    @Volatile private var standaloneSampleAt = 0L
    @Volatile private var standaloneLocateAt = 0L
    @Volatile private var standaloneEvalCnt = 0L
    @Volatile private var standaloneCrossCnt = 0L
    @Volatile private var standaloneEscapedCnt = 0L
    @Volatile private var standaloneLast = ""
    @Volatile private var standaloneFrozen = ""
    private val standaloneScrollHistory = ArrayDeque<String>()
    private var standaloneScrollHistAt = 0L
    private val standaloneCrossHistory = ArrayDeque<String>()
    private var standaloneCrossHistAt = 0L
    private var standaloneCrossLastAt = 0L
    // dev-1329 §19.491：收纳 tile_edit_scroll_view 视口硬裁 B 模糊区与离屏 park 计数。
    private val storageClipCnt = AtomicLong(0L)
    private val storageEmptyCnt = AtomicLong(0L)
    private val storageOverflowParkCnt = AtomicLong(0L)
    private val storageInsideFastCnt = AtomicLong(0L)
    private val storageOutsideFastCnt = AtomicLong(0L)
    private val storageExactCnt = AtomicLong(0L)
    private val storageDrawSkipCnt = AtomicLong(0L)
    @Volatile private var storageLastInfo = ""
    @Volatile private var storageLastInfoAt = 0L
    @Volatile private var storageFallbackInfo = ""
    @Volatile private var storageFallbackInfoAt = 0L
    private val storageScrollListeners =
        java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    // dev-1330 §19.493：fling 时避免每块磁贴重复资源名父链、root/global 矩形与完整 miss 统计。
    private val storageOwnerCache = WeakHashMap<View, Any>()
    private val storageOwnerNone = Any()
    private var storageOwnerCacheClearAt = 0L
    private var storageVpSv: View? = null
    private var storageVpRect: android.graphics.Rect? = null
    private var storageVpAt = 0L
    // dev-1366 §19.537：QS 添加/收纳面板（tile_edit_scroll_view 内）停用 AGSL，保留系统模糊，
    // 背景改用 GlassStyle.solidTint 纯色圆角底；只影响该面板内磁贴，退出面板恢复原玻璃路径。
    private val addPanelFlatPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val addPanelFlatDrawCnt = AtomicLong(0L)
    private val addPanelFlatEditCnt = AtomicLong(0L)
    private val addPanelFlatBlurCnt = AtomicLong(0L)
    @Volatile private var addPanelFlatInfo = ""
    @Volatile private var addPanelFlatInfoAt = 0L
    // dev-1390 §19.561：编辑页材质统一实验（仅编辑/独编面板）：所有 QS 磁贴+滑块统一为
    // 「中间系统 B 模糊 + 四周 AGSL 边缘带（停用折射位移，保留 tint/高光/菲涅尔）+ Qyin 光感」。
    // 页外主 QS/通知/胶囊保持原 AGSL 折射不变。
    private const val EDIT_PAGE_UNIFIED_MAT_TEST = false
    // dev-1391 §19.562：编辑页全部 QS 磁贴+滑块统一「宿主alpha×solidTint alpha 纯色圆角底 + Qyin 主光/背光」，
    // 底色与 Qyin 合成一次绘制；滚动/fling 同样保持，不切原底直通、不暂停 Qyin。
    private const val EDIT_PAGE_FLAT_UNIFIED = true
    private val editFlatTileCnt = AtomicLong(0L)
    private val editFlatSliderCnt = AtomicLong(0L)
    private val editFlatCandCnt = AtomicLong(0L)
    private val editFlatCombinedCnt = AtomicLong(0L)
    private val editFlatFallbackCnt = AtomicLong(0L)
    private val editFlatFailCnt = AtomicLong(0L)
    // dev-1392 §19.563：滚动期也统一平涂——收纳离屏短路对编辑平涂宿主放行 + 离屏候选预包裹。
    private val editFlatRollBypassCnt = AtomicLong(0L)
    private val editFlatFarWrapCnt = AtomicLong(0L)
    @Volatile private var editFlatLastInfo = ""
    @Volatile private var editFlatLastAt = 0L
    private val editMatNoRefrCnt = AtomicLong(0L)
    private val editMatNoRefrTileCnt = AtomicLong(0L)
    private val editMatNoRefrSliderCnt = AtomicLong(0L)
    private val editMatNoRefrCandCnt = AtomicLong(0L)
    private val editMatCandBlurCnt = AtomicLong(0L)
    private val editMatFailCnt = AtomicLong(0L)
    @Volatile private var editMatLastInfo = ""
    @Volatile private var editMatLastAt = 0L
    // dev-1371 §19.542：添平面板磁贴改「模块 solidTint 纯色圆角底 + Qyin 光感」，停用整面 AGSL。
    // dev-1372 §19.543：加决定性对照——滚动/fling 中添平面板磁贴原底直通（不叠任何模块层），
    // 停稳 ≥120ms 恢复「纯色底 + 光感」；storageLastScrollAt 由收纳 ScrollView 滚动回调写入。
    @Volatile private var storageLastScrollAt = 0L
    private val addPanelRollBareCnt = AtomicLong(0L)
    // dev-1379 §19.550：滚动窗口在 drawMedia 最外层短路的次数（早于计时/几何/B/AGSL/Qyin/park）。
    private val addPanelRollEarlyCnt = AtomicLong(0L)
    // dev-1380 §19.551：收纳滚动窗口内暂停 preDraw 主扫/紧补的次数；停稳后立即补扫的次数。
    private val storageRollSweepSkipCnt = AtomicLong(0L)
    private val storageRollTightSkipCnt = AtomicLong(0L)
    private val storageRollRescanKickCnt = AtomicLong(0L)
    @Volatile private var storageRollPreSkipped = false
    // dev-1381 §19.552：滚动降载窗口内编辑态延后编扫 BFS/cover 重建与第二轮编辑态标记的次数。
    private val editRollSweepSkipCnt = AtomicLong(0L)
    private val editRollMarkSkipCnt = AtomicLong(0L)
    // dev-1374 §19.545：添加/收纳面板 fling 滚动链降载对照——只在最近一次滚动 120ms 内跳过
    // 子树/全量 invalidate 与 overflow B 模糊 park，停稳 140ms 补一次；滚链计数用于定位高频入口。
    private val addRollScrollToCnt = AtomicLong(0L)
    private val addRollOffsetSkipCnt = AtomicLong(0L)
    private val addRollInvSkipCnt = AtomicLong(0L)
    private val addRollInvViewSum = AtomicLong(0L)
    private val addRollParkSkipCnt = AtomicLong(0L)
    private val addRollSettleCnt = AtomicLong(0L)
    private val addRollKickViewSum = AtomicLong(0L)
    @Volatile private var lastStorageScrollSv: View? = null
    @Volatile private var addRollSettleSv: View? = null

    // dev-1376 §19.547：收纳/添加面板滚动窗口内，上半区 QS 磁贴/滑块只保留 B 模糊中心，
    // 临时跳过 AGSL 边缘/整面折射与 Qyin 光感；dev-1382 §19.553 起仅在 fling 窗口暂停。
    private val storageAgslPauseCnt = AtomicLong(0L)
    private val storageAgslPauseTileCnt = AtomicLong(0L)
    private val storageAgslPauseSliderCnt = AtomicLong(0L)
    private val storageAgslPauseEditCnt = AtomicLong(0L)
    private val storageAgslResumeCnt = AtomicLong(0L)
    // dev-1383 §19.554：实时条带广播在收纳滚动窗口内按 QS 宿主跳过 invalidate 的停稳补刷轮次。
    private val storageStripResumeCnt = AtomicLong(0L)
    @Volatile private var lastStripSkipSettleViews = 0L
    // dev-1384 §19.555：编辑面板静止期合并重复条带帧；进入/停稳/真实运动窗口放行。
    private val stripStaticCoalesceFrameCnt = AtomicLong(0L)
    private val stripDynamicPassFrameCnt = AtomicLong(0L)
    // dev-1386 §19.557：编辑面板活跃期条带广播中未纳入延迟过滤、仍被 invalidate 的注册宿主计数（诊断用）
    private val stripResidualPassViews = AtomicLong(0L)
    private val stripResidualPassByClass = HashMap<String, Int>()
    @Volatile private var stripResidualPassInfo = ""
    @Volatile private var stripResidualLastInfo = ""
    private var lastStripResidualInfoAt = 0L
    @Volatile private var stripCoalesceForceUntil = 0L
    @Volatile private var lastStripPolicyFrameId = -1L
    @Volatile private var storageAgslRollPaused = false
    @Volatile private var storageAgslPauseLast = ""
    @Volatile private var storageAgslPauseLastAt = 0L
    @Volatile private var storagePanelOpenCacheAt = 0L
    @Volatile private var storagePanelOpenCache = false
    // dev-1377 §19.548：底部候选 Qyin 光感在收纳面板可见期也暂停；离屏且已 park 的后代按滚动代次短路。
    private val addPanelCoatPauseCnt = AtomicLong(0L)
    private val storageQuietSkipCnt = AtomicLong(0L)
    private val storageOutsideQuietGen = java.util.WeakHashMap<View, Long>()
    @Volatile private var storageScrollGeneration = 0L

    // dev-1377 §19.548：编辑会话级计数基线与 root gfxinfo 摘要，避免被进程累计值污染归因。
    @Volatile private var editPerfBase: Map<String, Long>? = null
    private val editGfxInfo = java.util.concurrent.atomic.AtomicReference("")
    @Volatile private var editGfxResetAt = 0L
    @Volatile private var editGfxCaptureAt = 0L
    @Volatile private var editGfxResetNote = ""
    @Volatile private var editGfxLastSource = ""
    // dev-1385 §19.556：严格编辑与 Flyme 独编各自冻结会话快照，避免退出后全局增量污染。
    @Volatile private var strictSessionFrozen = false
    @Volatile private var strictFrozenKickText = ""
    @Volatile private var strictFrozenFrameText = ""
    @Volatile private var strictFrozenPerfText = ""
    @Volatile private var strictFrozenHistText = ""
    @Volatile private var strictFrozenGfx = ""
    @Volatile private var soloFrozenKickText = ""
    @Volatile private var soloFrozenFrameText = ""
    @Volatile private var soloFrozenPerfText = ""
    @Volatile private var soloFrozenHistText = ""
    @Volatile private var soloFrozenGfx = ""

    // dev-1375 §19.546：编辑转场可能短暂 detach/重挂磁贴，detached 清理给 1s 宽限，避免误还原玻璃。
    private val qsDetachedSince = java.util.WeakHashMap<View, Long>()
    private val qsDetachGraceMs = 1000L
    // dev-1375 §19.546：第一次进入编辑/独编面板时，0/120/300ms 定向补包上半区已添加磁贴并重绘滑块，
    // 并冻结进入时间线/独编滚动帧分布，解决“第一次玻璃磨砂晚叠”且收起后无法回看现场。
    private val editEnterKickCnt = AtomicLong(0L)
    private val editEnterWrapCnt = AtomicLong(0L)
    private val editEnterGlassCnt = AtomicLong(0L)
    private val editEnterHist = ArrayDeque<String>()
    @Volatile private var editEnterSessionAt = 0L
    @Volatile private var editFirstGlassLogged = false
    @Volatile private var lastAnyEditEnterAt = 0L
    private var editSessFrameN = 0L
    private var editSessFrameSum = 0L
    private var editSessFrameMax = 0L
    private var editSessJank = 0L
    private val editSessHist = IntArray(7)
    private val stripHoldRecheck = Runnable { runCatching { updateStripPublishHold() } }
    // dev-1389 §19.560：编辑/独编面板活跃 → 经 App ContentProvider 写停抓旗标，同时全程挂起条带发布。
    @Volatile private var stripCapturePauseWanted = false
    @Volatile private var stripCapturePausePushed = false
    @Volatile private var stripCapturePausePushCnt = 0L
    @Volatile private var stripCapturePauseFailCnt = 0L
    private var stripCapturePauseRetryAt = 0L
    private val addRollSettleRunnable = Runnable {
        addRollSettleCnt.incrementAndGet()
        if (storageAgslRollPaused) {
            storageAgslRollPaused = false
            storageAgslResumeCnt.incrementAndGet()
        }
        val sv = addRollSettleSv
        if (sv != null && sv.isAttachedToWindow) {
            runCatching { parkStorageOverflowBBlur(sv, "停补") }
        }
        var n = 0
        // 与滚动中被跳过的全量/子树失效对应：停稳后对四类 QS 玻璃目标补一次重绘，
        // 避免编辑容器整体位移后顶部已添加磁贴的 AGSL/模糊采样坐标停在旧位置。
        for (list in listOf(qsTileTargets, qsSliderTargets, qsDetailTargets, addPanelTiles)) {
            for (t in list) {
                if (t.isAttachedToWindow) {
                    runCatching { t.invalidate() }
                    n++
                }
            }
        }
        addRollKickViewSum.addAndGet(n.toLong())
        val stripSkippedViews = GlassSnapshot.stripNotifySkippedViewCount()
        if (stripSkippedViews != lastStripSkipSettleViews) {
            lastStripSkipSettleViews = stripSkippedViews
            storageStripResumeCnt.incrementAndGet()
        }
        // dev-1384：settle 后短时间强制接收条带帧，保证停稳材质恢复不只依赖一次显式 invalidate。
        stripCoalesceForceUntil = SystemClock.uptimeMillis() + 300L
        runCatching { updateStripPublishHold() }
        scheduleStripHoldRecheck(360L)
    }
    // dev-1367 §19.538：只读分段耗时（不改绘制/扫描规则）——定位 48ms 均帧到底花在
    // qsPreDraw 各段、drawMedia/drawBNativeBlurCenter 绘制，还是滚动回调 park 扫描；
    // 若 UI 各段合计远小于帧间隔，则剩余时间在 View 自身 draw / RenderThread / SF。
    private val pdSegSumUs = LongArray(8)
    private val pdSegMaxUs = LongArray(8)
    private val pdSegCnt = LongArray(8)
    private var pdPreN = 0L
    private var pdPreSumUs = 0L
    private var pdPreMaxUs = 0L
    private var pdBusyPreN = 0L
    private var pdBusyPreSumUs = 0L
    private var pdBusyPreMaxUs = 0L
    @Volatile private var pdFrameBusy = false
    private var pdMediaN = 0L
    private var pdMediaSumUs = 0L
    private var pdMediaMaxUs = 0L
    private var pdBBlurN = 0L
    private var pdBBlurSumUs = 0L
    private var pdBBlurMaxUs = 0L
    private var pdScrollParkN = 0L
    private var pdScrollParkSumUs = 0L
    private var pdScrollParkMaxUs = 0L
    // dev-1369 §19.540：滚动帧间隔直方图（ms 分桶）+ 最慢帧上下文——区分「普遍慢」还是「少数大卡顿」，
    // 并对照该帧 preDraw 自身耗时（预Xms）看是否为我们代码造成。只读统计，不改任何绘制/扫描。
    private val scrollHist = IntArray(7)
    @Volatile private var lastPreDrawUs = 0L
    @Volatile private var slowFrameInfo = ""
    private fun scrollHistText(): String {
        if (scrollHist.sum() <= 0) return ""
        return " 帧布[<12:${scrollHist[0]}/12-17:${scrollHist[1]}/17-24:${scrollHist[2]}" +
            "/24-34:${scrollHist[3]}/34-50:${scrollHist[4]}/50-100:${scrollHist[5]}/≥100:${scrollHist[6]}]" +
            (if (slowFrameInfo.isNotBlank()) " 慢帧末[$slowFrameInfo]" else "")
    }

    private inline fun <T> pdTime(idx: Int, block: () -> T): T {
        val tn = SystemClock.uptimeMillis()
        // 只统计触摸/滚动窗口（与 qsScrollBusy 的 500ms 同量级），避免常驻 preDraw 稀释均值。
        if (lastShadeTouchAt <= 0L || tn - lastShadeTouchAt > 600L) return block()
        val t0 = System.nanoTime()
        val r = block()
        val us = (System.nanoTime() - t0) / 1000L
        pdSegSumUs[idx] += us
        pdSegCnt[idx]++
        if (us > pdSegMaxUs[idx]) pdSegMaxUs[idx] = us
        return r
    }

    private fun pdSummaryText(): String {
        fun avg(n: Long, sum: Long): String = if (n > 0) "${sum / n}" else "-"
        val segNames = arrayOf("显包", "滞回", "编态", "编标", "过态", "编扫", "主扫", "紧补")
        val segs = (0 until segNames.size).mapNotNull { i ->
            if (pdSegCnt[i] <= 0L) null
            else "${segNames[i]}${pdSegSumUs[i] / pdSegCnt[i]}/${pdSegMaxUs[i]}µs×${pdSegCnt[i]}"
        }
        return " 耗段[预${pdPreN}次均${avg(pdPreN, pdPreSumUs)}us峰${pdPreMaxUs}us" +
            " 滚预${pdBusyPreN}次均${avg(pdBusyPreN, pdBusyPreSumUs)}us峰${pdBusyPreMaxUs}us" +
            " 玻绘${pdMediaN}次均${avg(pdMediaN, pdMediaSumUs)}us峰${pdMediaMaxUs}us" +
            " B糊${pdBBlurN}次均${avg(pdBBlurN, pdBBlurSumUs)}us峰${pdBBlurMaxUs}us" +
            " 滚停${pdScrollParkN}次均${avg(pdScrollParkN, pdScrollParkSumUs)}us峰${pdScrollParkMaxUs}us" +
            (if (segs.isNotEmpty()) " 段[${segs.joinToString(" ")}]" else "") + "]"
    }

    private fun isAddPanelFlatHost(host: View?): Boolean {
        if (host == null) return false
        return runCatching { storageScrollViewOf(host) != null }.getOrDefault(false)
    }

    /** dev-1390 §19.561：编辑页统一材质实验开关（供内部 Drawable 读取）。 */
    internal fun unifiedEditMatTestOn(): Boolean = EDIT_PAGE_UNIFIED_MAT_TEST

    /** dev-1391 §19.562：编辑页平涂统一材质范围（上部已添加磁贴/滑块/媒体卡 + 底部候选磁贴），页外不命中。 */
    internal fun isEditPageFlatHost(host: View?): Boolean {
        if (host == null) return false
        if (isBigCapsuleRowHost(host) || isDetailGlassHost(host) || isTransitGlassHost(host)) return false
        if (!qsEditMode && !standaloneWasShown) return false
        return isAddPanelFlatHost(host) || addPanelSaved.containsKey(host) ||
            addPanelTiles.any { it === host } ||
            qsTileTargets.any { it === host } || qsSliderTargets.any { it === host } ||
            isSliderBarView(host) ||
            (mediaWraps.containsKey(host) && runCatching { isInQs(host) }.getOrDefault(false))
    }

    /** dev-1391 §19.562：编辑页平涂材质命中计数（磁/滑/候 + 单次合成/回退/失败）。 */
    private fun noteEditPageFlat(host: View, combined: Boolean, coatOk: Boolean) {
        if (combined) editFlatCombinedCnt.incrementAndGet() else editFlatFallbackCnt.incrementAndGet()
        val kind = when {
            isSliderBarView(host) || qsSliderTargets.any { it === host } -> {
                editFlatSliderCnt.incrementAndGet(); "滑"
            }
            isAddPanelFlatHost(host) -> {
                editFlatCandCnt.incrementAndGet(); "候"
            }
            else -> {
                editFlatTileCnt.incrementAndGet(); "磁"
            }
        }
        if (!combined && !coatOk) editFlatFailCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        if (now - editFlatLastAt >= 250L) {
            editFlatLastAt = now
            editFlatLastInfo = "${if (combined) "合一" else "回退"}${if (coatOk) "+光" else "无色"} " +
                "$kind ${host.javaClass.simpleName.take(24)} ${host.width}x${host.height}"
        }
    }

    /** dev-1390 §19.561：当前 host 是否属于编辑/独编页内统一无折射材质的范围（不含页外主 QS/通知/胶囊）。 */
    private fun isEditPageMaterialHost(host: View?): Boolean {
        if (host == null) return false
        if (qsEditMode) {
            return addPanelSaved.containsKey(host) || addPanelTiles.any { it === host } ||
                qsTileTargets.any { it === host } || qsSliderTargets.any { it === host } ||
                isSliderBarView(host) || isAddPanelFlatHost(host)
        }
        if (!standaloneWasShown) return false
        return isAddPanelFlatHost(host) || addPanelTiles.any { it === host } ||
            qsTileTargets.any { it === host } || qsSliderTargets.any { it === host } ||
            isSliderBarView(host)
    }

    /** dev-1390 §19.561：编辑页统一材质实际完成一次无折射 AGSL 边缘/整面绘制后的计数。 */
    private fun noteEditNoRefr(host: View, edgeOnly: Boolean) {
        editMatNoRefrCnt.incrementAndGet()
        when {
            isSliderBarView(host) || qsSliderTargets.any { it === host } -> editMatNoRefrSliderCnt.incrementAndGet()
            isAddPanelFlatHost(host) -> editMatNoRefrCandCnt.incrementAndGet()
            else -> editMatNoRefrTileCnt.incrementAndGet()
        }
        val now = SystemClock.uptimeMillis()
        if (now - editMatLastAt >= 250L) {
            editMatLastAt = now
            editMatLastInfo = "无折${if (edgeOnly) "边" else "整"} " +
                "${host.javaClass.simpleName.take(24)} ${host.width}x${host.height}" +
                if (isAddPanelFlatHost(host)) " 候" else if (isSliderBarView(host)) " 滑" else " 磁"
        }
    }

    /** dev-1372 §19.543：添加/收纳面板是否处于滚动/fling 中（最近一次滚动回调 120ms 内）。 */
    private fun isAddPanelScrolling(host: View?): Boolean {
        if (EDIT_PAGE_UNIFIED_MAT_TEST || EDIT_PAGE_FLAT_UNIFIED) return false
        val sv = runCatching { storageScrollViewOf(host) }.getOrNull() ?: return false
        attachStorageScrollClipListener(sv)
        val t = storageLastScrollAt
        return t > 0L && SystemClock.uptimeMillis() - t < 120L
    }

    /** dev-1372 §19.543：滚动中原底直通计数 + 200ms 节流的末样本。 */
    private fun noteAddPanelRollBare(host: View) {
        addPanelRollBareCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        if (now - addPanelFlatInfoAt >= 200L) {
            addPanelFlatInfoAt = now
            addPanelFlatInfo = "滚直 ${host.javaClass.simpleName.take(24)} ${host.width}x${host.height}"
        }
    }

    /**
     * dev-1379 §19.550：收纳列表滚动窗口的最前置原生旁路。
     * 只使用缓存父链归属和最后滚动时间戳；不做视口几何、B 模糊状态、AGSL/Qyin、白冻诊断或 park。
     * 返回 true 后由 MediaGlassDrawable / 系统 View 原绘制链画原生背景，停稳超过 120ms 自动恢复。
     */
    private fun storageRollNativeFastReject(host: View): Boolean {
        if (EDIT_PAGE_UNIFIED_MAT_TEST || EDIT_PAGE_FLAT_UNIFIED) return false
        val sv = runCatching { storageScrollViewOf(host) }.getOrNull() ?: return false
        val now = SystemClock.uptimeMillis()
        attachStorageScrollClipListener(sv)
        val t = storageLastScrollAt
        if (t <= 0L || now - t >= 120L) return false
        addPanelRollEarlyCnt.incrementAndGet()
        if (now - addPanelFlatInfoAt >= 200L) {
            addPanelFlatInfoAt = now
            addPanelFlatInfo = "前滚 ${host.javaClass.simpleName.take(24)} ${host.width}x${host.height}"
        }
        return true
    }

    /** dev-1374 §19.545：收纳面板是否处于滚动降载窗口（已知滚动容器直接判时间戳）。 */
    private fun isStorageRollRecent(sv: View? = lastStorageScrollSv): Boolean {
        val s = sv ?: return false
        if (!s.isAttachedToWindow) return false
        val t = storageLastScrollAt
        return t > 0L && SystemClock.uptimeMillis() - t < 120L
    }

    /**
     * dev-1383 §19.554：仅推迟既有 QS/编辑玻璃目标的实时条带广播失效。
     * dev-1387 §19.558：编辑面板内的通知背景宿主也纳入延迟，媒体卡/详情外窗/宿主大胶囊行仍在外面。
     */
    private fun isStripNotificationHost(v: View): Boolean {
        val cn = v.javaClass.name
        return cn.contains("NotificationBackgroundView") || cn.contains("ExpandableNotificationRow") ||
            cn.contains("NotificationCardView")
    }

    private fun isStripDeferredQsHost(v: View): Boolean {
        if (qsTileTargets.contains(v) || qsSliderTargets.contains(v) ||
            qsDetailTargets.contains(v) || addPanelTiles.contains(v) ||
            addPanelSaved.containsKey(v) || qsWrappedKnown.contains(v)
        ) return true
        if (isStripNotificationHost(v)) return true
        // dev-1386 §19.557：身份集合漏掉的已注册 QS 磁贴/滑块/包裹层/旧宿主也纳入过滤，
        // 防止隐藏或重建后的磁贴每帧被条带唤醒重绘玻璃/B/Qyin。
        val cn = v.javaClass.name
        if (isQsTileClassName(cn) || isSliderBarView(v) || storageScrollViewOf(v) != null) return true
        return isQsTileNode(v)
    }

    /** dev-1387 §19.558：编辑/收纳面板退出时清可见缓存，并补一次通知背景宿主重绘，避免旧条带残影。 */
    private fun onStoragePanelExitRefresh() {
        storagePanelOpenCacheAt = 0L
        storagePanelOpenCache = false
        mainHandler.removeCallbacks(stripHoldRecheck)
        GlassSnapshot.setStripPublishHold(false)
        runCatching { syncStripCapturePause(false, SystemClock.uptimeMillis()) }
        runCatching { GlassSnapshot.invalidateRegisteredViews { isStripNotificationHost(it) } }
    }

    /**
     * dev-1389 §19.560：编辑/独编面板活跃期整段挂起条带发布并通知 system_server 停抓；
     * 退出/非面板立即恢复。抓帧停后没有新帧，故不再按 mode2/3 窗口放行，避免 stripFresh 过期。
     */
    private fun updateStripPublishHold(now: Long = SystemClock.uptimeMillis()) {
        val active = isStoragePanelAgslPauseActive()
        val hold = active
        if (hold != GlassSnapshot.stripPublishHold) GlassSnapshot.setStripPublishHold(hold)
        syncStripCapturePause(active, now)
    }

    private fun syncStripCapturePause(active: Boolean, now: Long) {
        if (stripCapturePauseWanted != active) {
            stripCapturePauseWanted = active
            stripCapturePauseRetryAt = 0L
        }
        if (stripCapturePausePushed == active) return
        if (now < stripCapturePauseRetryAt) return
        val ok = pushStripCapturePause(active)
        if (ok) {
            stripCapturePausePushed = active
            stripCapturePausePushCnt++
        } else {
            stripCapturePauseRetryAt = now + 500L
            stripCapturePauseFailCnt++
        }
    }

    private fun pushStripCapturePause(active: Boolean): Boolean {
        val ctx = lastUiCtx ?: Hooks.currentApplication() ?: return false
        val res = runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                CapsuleClockProvider.METHOD_PROBE_STATE,
                null,
                android.os.Bundle().apply {
                    putString(CapsuleClockProvider.EXTRA_PROBE_ROLE, "strip_panel")
                    putBoolean("active", active)
                }
            )
        }.getOrNull()
        return res?.getBoolean("ok", false) == true
    }

    private fun scheduleStripHoldRecheck(delayMs: Long) {
        mainHandler.removeCallbacks(stripHoldRecheck)
        mainHandler.postDelayed(stripHoldRecheck, delayMs)
    }

    /**
     * dev-1384 §19.555：编辑面板内条带帧策略。
     * 0=面板外放行；1=滚动窗口合并；2=背景真实运动放行；3=进出场/settle 强制放行；4=静止重复帧合并。
     */
    private fun stripCoalesceMode(now: Long): Int {
        if (!isStoragePanelAgslPauseActive()) return 0
        if (now < stripCoalesceForceUntil) return 3
        if (isStorageRollRecent()) return 1
        if (!GlassSnapshot.sceneStill()) return 2
        return 4
    }

    init {
        GlassSnapshot.stripViewInvalidateFilter = filter@{ v ->
            if (!isStoragePanelAgslPauseActive()) return@filter true
            if (!isStripDeferredQsHost(v)) {
                // dev-1386 §19.557：仍被放行的非目标宿主只记账不拦截（媒体卡/大胶囊行等保持原刷新）。
                stripResidualPassViews.incrementAndGet()
                val cn = v.javaClass.simpleName.take(24)
                stripResidualPassByClass[cn] = (stripResidualPassByClass[cn] ?: 0) + 1
                val now = SystemClock.uptimeMillis()
                if (now - lastStripResidualInfoAt >= 200L) {
                    lastStripResidualInfoAt = now
                    stripResidualPassInfo = stripResidualPassByClass.entries
                        .sortedByDescending { it.value }.take(3)
                        .joinToString(";") { "${it.key}×${it.value}" }.take(120)
                    val par = v.parent as? View
                    val pr = par?.let { runCatching { resName(it) }.getOrDefault("") }
                        ?.ifBlank { "-" } ?: "-"
                    stripResidualLastInfo = ("${v.javaClass.simpleName.take(20)}:" +
                        runCatching { resName(v) }.getOrDefault("-") +
                        " 父=${par?.javaClass?.simpleName?.take(20) ?: "-"}/$pr").take(140)
                }
                return@filter true
            }
            val now = SystemClock.uptimeMillis()
            val mode = stripCoalesceMode(now)
            val frameId = GlassSnapshot.stripNotifyFrameCount()
            if (frameId != lastStripPolicyFrameId) {
                lastStripPolicyFrameId = frameId
                when (mode) {
                    2, 3 -> stripDynamicPassFrameCnt.incrementAndGet()
                    4 -> stripStaticCoalesceFrameCnt.incrementAndGet()
                }
            }
            // 滚动窗口与静止重复帧都不逐 View invalidate；运动/强制窗口和面板外保持原广播。
            mode != 1 && mode != 4
        }
    }

    /** dev-1376 §19.547：收纳/添加面板是否可见；dev-1382 起仅作为滚动降载的面板前提。 */
    private fun isStoragePanelAgslPauseActive(): Boolean {
        val now = SystemClock.uptimeMillis()
        // 严格编辑态（MzQSCustomizer/edit_container）本身就是“上半区已添加 + 下半区候选”的编辑收纳页。
        if (qsEditMode) return true
        if (now - storagePanelOpenCacheAt < 100L) return storagePanelOpenCache
        val sv = standalonePanelRef?.get()
        val open = sv != null && sv.isAttachedToWindow && sv.visibility == View.VISIBLE &&
            sv.isShown && sv.alpha >= 0.05f && sv.width > 0 && sv.height > 0 &&
            runCatching { visibleFraction(sv) > 0.02f }.getOrDefault(false)
        storagePanelOpenCacheAt = now
        storagePanelOpenCache = open
        return open
    }

    /**
     * dev-1382 §19.553：AGSL/Qyin 只在收纳列表最近滚动 120ms 窗口内暂停。
     * 静止编辑页与停稳后的 settle 帧恢复完整折射/光感；恢复边沿由 addRollSettleRunnable 统一计数。
     */
    private fun isStorageAgslRollPauseActive(): Boolean {
        if (EDIT_PAGE_UNIFIED_MAT_TEST || EDIT_PAGE_FLAT_UNIFIED) return false
        if (!isStoragePanelAgslPauseActive() || !isStorageRollRecent()) return false
        storageAgslRollPaused = true
        return true
    }

    /**
     * dev-1376 §19.547 / dev-1382 §19.553：仅判定滚动窗口内的上半区 QS 磁贴/滑块/严格编辑托管磁贴。
     * 收纳候选列表（tile_edit_scroll_view 后代）已有独立纯色/滚动直通口径，不在此重复计数；
     * 媒体卡、详情、过渡层、宿主大胶囊行也不参与本次对照。
     */
    private fun pauseTopQsAgsl(host: View?, where: String): Boolean {
        if (host == null || !isStorageAgslRollPauseActive()) return false
        if (isAddPanelFlatHost(host)) return false
        if (isBigCapsuleRowHost(host) || mediaWraps[host] != null ||
            isDetailGlassHost(host) || isTransitGlassHost(host)
        ) {
            return false
        }
        val trackedTile = qsTileTargets.any { it === host } || addPanelSaved.containsKey(host)
        val trackedSlider = qsSliderTargets.any { it === host } ||
            (!trackedTile && runCatching { isSliderBarView(host) }.getOrDefault(false))
        if (!trackedTile && !trackedSlider) return false

        storageAgslPauseCnt.incrementAndGet()
        when (where) {
            "滑" -> storageAgslPauseSliderCnt.incrementAndGet()
            "编" -> storageAgslPauseEditCnt.incrementAndGet()
            else -> storageAgslPauseTileCnt.incrementAndGet()
        }
        val now = SystemClock.uptimeMillis()
        if (now - storageAgslPauseLastAt >= 250L) {
            storageAgslPauseLastAt = now
            storageAgslPauseLast = "$where ${host.javaClass.simpleName.take(24)} ${host.width}x${host.height}"
        }
        return true
    }

    /** dev-1374 §19.545：滚动中延后补 park/重绘，连续滚动时合并为停稳后一次。 */
    private fun scheduleAddRollSettle(sv: View?) {
        if (sv != null) addRollSettleSv = sv
        mainHandler.removeCallbacks(addRollSettleRunnable)
        mainHandler.postDelayed(addRollSettleRunnable, 140L)
    }

    private fun editEnterLog(msg: String) {
        val now = SystemClock.uptimeMillis()
        val base = if (editEnterSessionAt <= 0L) now else editEnterSessionAt
        synchronized(editEnterHist) {
            editEnterHist.addLast("+${(now - base).coerceAtLeast(0L)}ms $msg")
            while (editEnterHist.size > 28) editEnterHist.removeFirst()
        }
    }

    private fun recordEditSessionFrame(dt: Long) {
        if (dt !in 1L..500L) return
        editSessFrameN++
        editSessFrameSum += dt
        if (dt > editSessFrameMax) editSessFrameMax = dt
        if (dt > 24L) editSessJank++
        val bi = when {
            dt < 12L -> 0
            dt < 17L -> 1
            dt < 24L -> 2
            dt < 34L -> 3
            dt < 50L -> 4
            dt < 100L -> 5
            else -> 6
        }
        editSessHist[bi]++
    }

    private fun noteEditSessionGlass(host: View, mode: String) {
        if (editEnterSessionAt <= 0L || editFirstGlassLogged) return
        val tracked = qsTileTargets.any { it === host } || qsSliderTargets.any { it === host }
        if (!tracked) return
        editFirstGlassLogged = true
        editEnterLog("首玻 $mode ${host.javaClass.simpleName.take(22)}")
    }

    private fun editEnterKick(source: String, delayMs: Long) {
        val now = SystemClock.uptimeMillis()
        var visible = 0
        var wrapped = 0
        var glass = 0
        for (v in qsTileTargets.toList()) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE ||
                visibleFraction(v) <= 0.02f
            ) continue
            visible++
            val d = v.background
            if (d is MediaGlassDrawable) {
                glass++
            } else if (runCatching { wrapQsTile(v, d) }.getOrDefault(false)) {
                wrapped++
                glass++
            }
            runCatching { v.invalidate() }
        }
        for (sv in qsSliderTargets) {
            if (sv.isAttachedToWindow && sv.isShown) runCatching { sv.invalidate() }
        }
        editEnterKickCnt.incrementAndGet()
        editEnterWrapCnt.addAndGet(wrapped.toLong())
        editEnterGlassCnt.addAndGet(glass.toLong())
        editEnterLog("补$delayMs $source 显$visible 包$wrapped 玻$glass")
    }

    private fun scheduleEditEnterKicks(source: String) {
        val now = SystemClock.uptimeMillis()
        // dev-1384：进编辑转场前 500ms 不合并条带帧，保证首玻/换底动画能读到最新帧。
        stripCoalesceForceUntil = now + 500L
        runCatching { updateStripPublishHold(now) }
        scheduleStripHoldRecheck(560L)
        if (now - lastAnyEditEnterAt < 500L) return
        lastAnyEditEnterAt = now
        editEnterSessionAt = now
        editFirstGlassLogged = false
        editSessFrameN = 0L
        editSessFrameSum = 0L
        editSessFrameMax = 0L
        editSessJank = 0L
        for (i in editSessHist.indices) editSessHist[i] = 0
        storageAgslPauseCnt.set(0L)
        storageAgslPauseTileCnt.set(0L)
        storageAgslPauseSliderCnt.set(0L)
        storageAgslPauseEditCnt.set(0L)
        storageAgslResumeCnt.set(0L)
        storageStripResumeCnt.set(0L)
        lastStripSkipSettleViews = GlassSnapshot.stripNotifySkippedViewCount()
        storageAgslRollPaused = false
        storageAgslPauseLast = ""
        storagePanelOpenCacheAt = 0L
        storagePanelOpenCache = false
        addPanelCoatPauseCnt.set(0L)
        storageQuietSkipCnt.set(0L)
        storageOutsideQuietGen.clear()
        storageScrollGeneration = 0L
        storageRollPreSkipped = false
        synchronized(editEnterHist) { editEnterHist.clear() }
        captureEditPerfBase()
        requestEditGfxReset(if (source.contains("独编")) "进独编" else "进编")
        editEnterLog("进 $source 块${qsTileTargets.size} 滑${qsSliderTargets.size}")
        for (dly in longArrayOf(0L, 120L, 300L)) {
            mainHandler.postDelayed({ runCatching { editEnterKick(source, dly) } }, dly)
        }
    }

    private fun editPerfValues(): Map<String, Long> = linkedMapOf(
        "钩" to qsDrawHookEntryCnt.toLong(),
        "玻" to pdMediaN,
        "B" to pdBBlurN,
        "光" to qyinCoatCnt.toLong(),
        "空" to storageEmptyCnt.get(),
        "外" to storageOutsideFastCnt.get(),
        "跳" to storageDrawSkipCnt.get(),
        "静跳" to storageQuietSkipCnt.get(),
        "平光" to addPanelFlatBlurCnt.get(),
        "底停" to addPanelCoatPauseCnt.get(),
        "滚直" to addPanelRollBareCnt.get(),
        "前滚" to addPanelRollEarlyCnt.get(),
        "滚扫跳" to storageRollSweepSkipCnt.get(),
        "滚紧跳" to storageRollTightSkipCnt.get(),
        "滚补扫" to storageRollRescanKickCnt.get(),
        "编扫跳" to editRollSweepSkipCnt.get(),
        "编标跳" to editRollMarkSkipCnt.get(),
        "park跳" to addRollParkSkipCnt.get(),
        "补" to addRollSettleCnt.get(),
        "补块" to addRollKickViewSum.get(),
        "停折" to storageAgslPauseCnt.get(),
        "AGSL恢" to storageAgslResumeCnt.get(),
        "条收" to GlassSnapshot.stripReceivedFrameCount(),
        "条跳" to GlassSnapshot.stripNotifySkippedViewCount(),
        "条静" to stripStaticCoalesceFrameCnt.get(),
        "条放" to stripDynamicPassFrameCnt.get(),
        "条余" to stripResidualPassViews.get(),
        "条持" to GlassSnapshot.stripHeldFrameCount(),
        "条复" to GlassSnapshot.stripHoldReleaseCount(),
        "停推" to stripCapturePausePushCnt,
        "停败" to stripCapturePauseFailCnt,
        "条补" to storageStripResumeCnt.get(),
        "无折" to editMatNoRefrCnt.get(),
        "候糊" to editMatCandBlurCnt.get(),
        "材败" to editMatFailCnt.get(),
        "平合" to editFlatCombinedCnt.get(),
        "平回" to editFlatFallbackCnt.get(),
        "平磁" to editFlatTileCnt.get(),
        "平滑" to editFlatSliderCnt.get(),
        "平候" to editFlatCandCnt.get(),
        "平败" to editFlatFailCnt.get(),
        "平滚" to editFlatRollBypassCnt.get(),
        "平远" to editFlatFarWrapCnt.get()
    )

    private fun captureEditPerfBase() {
        editPerfBase = editPerfValues()
    }

    private fun editPerfDeltaText(): String {
        val base = editPerfBase ?: return ""
        val cur = editPerfValues()
        val parts = cur.entries.mapNotNull { (k, v) ->
            val old = base[k] ?: return@mapNotNull null
            val d = v - old
            if (d > 0L) "$k$d" else null
        }
        return if (parts.isEmpty()) "" else " 进耗[${parts.joinToString("/")}]"
    }

    private fun parseGfxInfo(raw: String): String {
        if (raw.isBlank()) return "无输出"
        fun num(pattern: String): String? =
            Regex(pattern, RegexOption.MULTILINE).find(raw)?.groupValues?.getOrNull(1)
        val total = num("Total frames rendered:\\s*(\\d+)")
        val jank = Regex("Janky frames:\\s*(\\d+)\\s*\\(([\\d.]+)%\\)").find(raw)
        val p50 = num("50th percentile:\\s*(\\d+)ms")
        val p90 = num("90th percentile:\\s*(\\d+)ms")
        val p95 = num("95th percentile:\\s*(\\d+)ms")
        val p99 = num("99th percentile:\\s*(\\d+)ms")
        val missed = num("Number Missed Vsync:\\s*(\\d+)")
        if (total == null && jank == null) {
            return raw.lineSequence().take(3).joinToString(" ").take(120)
        }
        return "总${total ?: "?"}/卡${jank?.groupValues?.get(1) ?: "?"}" +
            "(${jank?.groupValues?.get(2) ?: "?"}%)" +
            "/p50=${p50 ?: "?"}/p90=${p90 ?: "?"}/p95=${p95 ?: "?"}/p99=${p99 ?: "?"}" +
            "/漏V${missed ?: "?"}"
    }

    /** dev-1378 §19.549：SystemUI 进程无 su 权限；gfxinfo 优先直接调用系统 dumpsys，失败再兜底 su。 */
    private fun runDirectGfxDumpsys(extra: List<String>, timeoutMs: Long): RootShell.Result {
        return runCatching {
            val cmd = ArrayList<String>(4)
            cmd.add("/system/bin/dumpsys")
            cmd.add("gfxinfo")
            cmd.add("com.android.systemui")
            cmd.addAll(extra)
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader().use { r ->
                        r.forEachLine { line -> sb.appendLine(line) }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) runCatching { p.destroy() }
            reader.join(400L)
            val exit = runCatching { if (finished) p.exitValue() else -1 }.getOrDefault(-1)
            RootShell.Result(exit, sb.toString().trim())
        }.getOrElse { RootShell.Result(-1, "direct:${it.message ?: it.javaClass.simpleName}") }
    }

    private fun gfxDenied(r: RootShell.Result): Boolean {
        val s = r.output
        return r.exitCode != 0 || s.contains("Permission Denial", true) ||
            s.contains("requires ", true) || s.contains("Unknown", true) ||
            s.contains("Exception", true)
    }

    private fun requestEditGfxReset(reason: String) {
        val now = SystemClock.uptimeMillis()
        editGfxResetAt = now
        editGfxResetNote = "重置中"
        editGfxInfo.set("gfx重置中:$reason")
        Thread({
            val d = runDirectGfxDumpsys(listOf("reset"), 3000L)
            if (!gfxDenied(d)) {
                editGfxResetNote = "直"
                editGfxInfo.compareAndSet("gfx重置中:$reason", "gfx已重置(直):$reason")
                return@Thread
            }
            val s = runCatching {
                RootShell.run("dumpsys gfxinfo com.android.systemui reset", 3000L)
            }.getOrElse { RootShell.Result(-1, it.message ?: "su失败") }
            if (s.ok && !gfxDenied(s)) {
                editGfxResetNote = "su"
                editGfxInfo.compareAndSet("gfx重置中:$reason", "gfx已重置(su):$reason")
            } else {
                editGfxResetNote = "失"
                editGfxInfo.compareAndSet(
                    "gfx重置中:$reason",
                    "gfx重置失败:$reason 直[${d.exitCode} ${d.output.take(70)}] " +
                        "su[${s.exitCode} ${s.output.take(70)}]"
                )
            }
        }, "bubble-edit-gfx-reset").apply { isDaemon = true }.start()
    }

    private fun requestEditGfxCapture(reason: String, slot: String = "live") {
        val now = SystemClock.uptimeMillis()
        if (now - editGfxCaptureAt < 1000L) return
        editGfxCaptureAt = now
        editGfxInfo.set("gfx采集中:$reason")
        mainHandler.postDelayed({
            Thread({
                fun publish(text: String) {
                    when (slot) {
                        "strict" -> strictFrozenGfx = text
                        "solo" -> soloFrozenGfx = text
                        else -> editGfxInfo.set(text)
                    }
                }
                val d = runDirectGfxDumpsys(emptyList(), 5000L)
                val resetNote = editGfxResetNote.ifBlank { "?" }
                if (!gfxDenied(d) && (d.output.contains("Total frames") || d.output.contains("Janky frames"))) {
                    editGfxLastSource = "直"
                    publish("重置$resetNote ${reason} 直 ${parseGfxInfo(d.output)}")
                    return@Thread
                }
                val s = runCatching {
                    RootShell.run("dumpsys gfxinfo com.android.systemui", 5000L)
                }.getOrElse { RootShell.Result(-1, it.message ?: "su失败") }
                if (s.ok && !gfxDenied(s) && (s.output.contains("Total frames") || s.output.contains("Janky frames"))) {
                    editGfxLastSource = "su"
                    publish("重置$resetNote ${reason} su ${parseGfxInfo(s.output)}")
                } else {
                    publish(
                        "gfx采集失败:$reason 直[${d.exitCode} ${d.output.take(80)}] " +
                            "su[${s.exitCode} ${s.output.take(80)}]"
                    )
                }
            }, "bubble-edit-gfx-dump").apply { isDaemon = true }.start()
        }, 700L)
    }

    private fun editFrameSummaryText(): String = if (editSessFrameN > 0L) {
        " 独帧${editSessFrameN}/均${editSessFrameSum / editSessFrameN}ms" +
            "/卡${editSessJank}/峰${editSessFrameMax}ms" +
            " 布[${editSessHist.joinToString("/")}]"
    } else ""

    private fun editHistText(): String =
        synchronized(editEnterHist) { editEnterHist.joinToString("；").take(760) }

    private fun freezeStrictSessionSnapshot() {
        strictFrozenKickText = "补${editEnterKickCnt.get()}/包${editEnterWrapCnt.get()}" +
            "/玻${editEnterGlassCnt.get()}"
        strictFrozenFrameText = editFrameSummaryText()
        strictFrozenPerfText = editPerfDeltaText()
        strictFrozenHistText = editHistText()
        strictFrozenGfx = ""
        strictSessionFrozen = true
    }

    private fun freezeSoloSessionSnapshot() {
        soloFrozenKickText = "补${editEnterKickCnt.get()}/包${editEnterWrapCnt.get()}" +
            "/玻${editEnterGlassCnt.get()}"
        soloFrozenFrameText = editFrameSummaryText()
        soloFrozenPerfText = editPerfDeltaText()
        soloFrozenHistText = editHistText()
        soloFrozenGfx = ""
    }

    private fun clearSoloFrozenSnapshot() {
        soloFrozenKickText = ""
        soloFrozenFrameText = ""
        soloFrozenPerfText = ""
        soloFrozenHistText = ""
        soloFrozenGfx = ""
    }

    private fun clearStrictFrozenSnapshot() {
        strictSessionFrozen = false
        strictFrozenKickText = ""
        strictFrozenFrameText = ""
        strictFrozenPerfText = ""
        strictFrozenHistText = ""
        strictFrozenGfx = ""
    }

    private fun buildLiveEditDiag(): String {
        val hist = editHistText()
        val frame = editFrameSummaryText()
        val gfx = editGfxInfo.get().takeIf { it.isNotBlank() }?.let { " gfx[$it]" } ?: ""
        return " 进史[补${editEnterKickCnt.get()}/包${editEnterWrapCnt.get()}" +
            "/玻${editEnterGlassCnt.get()}$frame$gfx$hist]" +
            editPerfDeltaText()
    }

    private fun editEnterDiagText(): String {
        if (qsEditMode) {
            if (editEnterKickCnt.get() <= 0L && editEnterHist.isEmpty()) return ""
            return buildLiveEditDiag()
        }
        if (strictSessionFrozen) {
            val gfx = strictFrozenGfx.takeIf { it.isNotBlank() }?.let { " gfx[$it]" } ?: ""
            return " 进史[${strictFrozenKickText}${strictFrozenFrameText}$gfx${strictFrozenHistText}]" +
                strictFrozenPerfText
        }
        return ""
    }

    /**
     * dev-1371 §19.542：添平面板磁贴 Qyin 光感——在模块灰/紫纯色圆角底上叠同款 QyinGlassFx.drawCoat，
     * 强度与主 QS AGSL 光感同公式（clarity/100×0.6×aSolid，aSolid=宿主 alpha×solidTint alpha/255）。
     * 返回 true 表示光感已叠；光感关闭/透明度为 0/失败时返回 false（纯色底仍保留）。
     */
    private fun drawAddPanelCoat(host: View, canvas: Canvas, radius: Float, alpha: Float): Boolean {
        // dev-1377 §19.548 / dev-1382 §19.553：仅收纳列表滚动窗口暂停底部候选 Qyin；停稳恢复。
        if (isStorageAgslRollPauseActive()) {
            addPanelCoatPauseCnt.incrementAndGet()
            return false
        }
        val ctx = host.context ?: return false
        val solid = runCatching { GlassStyle.solidTint(ctx) }.getOrDefault(0)
        val solidA = android.graphics.Color.alpha(solid)
        if (solidA <= 0) return false
        val aSolid = (alpha.coerceIn(0f, 1f) * solidA / 255f).coerceIn(0f, 1f)
        if (aSolid <= 0.004f) return false
        return drawQyinCoatRaw(host, canvas, host.width, host.height, radius, aSolid)
    }

    /** dev-1371 §19.542：添平面板磁贴绘制分派——模块纯色圆角底 + Qyin 光感（滚动/停稳一致，不做整面 AGSL）。 */
    private fun drawAddPanelFlatAuto(host: View, canvas: Canvas, radius: Float, alpha: Float): Boolean {
        // dev-1391 §19.562：底色（宿主 alpha × solidTint alpha）与 Qyin 主光/背光合成一次 drawRoundRect；
        // RuntimeShader 不可用/失败时才回退旧两段画法。
        if (drawEditFlatCombined(host, canvas, radius, alpha)) {
            noteEditPageFlat(host, true, true)
            return true
        }
        drawAddPanelFlatFill(host, canvas, radius, alpha)
        val coatOk = drawAddPanelCoat(host, canvas, radius, alpha)
        noteEditPageFlat(host, false, coatOk)
        return coatOk
    }

    /** dev-1391 §19.562：把 solidTint 底色与 Qyin 主光/背光合成到一次 AGSL drawRoundRect。 */
    private fun drawEditFlatCombined(host: View, canvas: Canvas, radius: Float, alpha: Float): Boolean {
        val w = host.width
        val h = host.height
        val a = alpha.coerceIn(0f, 1f)
        if (w <= 0 || h <= 0 || a <= 0.004f) return false
        if (!canvas.isHardwareAccelerated) return false
        val ctx = host.context ?: return false
        val solid = runCatching { GlassStyle.solidTint(ctx) }.getOrDefault(0)
        val sa = (android.graphics.Color.alpha(solid) * a).toInt().coerceIn(0, 255)
        if (sa <= 0) return false
        val qOn = runCatching { GlassStyle.qyinOn(ctx) }.getOrDefault(false)
        val clarity = if (qOn) runCatching { GlassStyle.qyinClarity(ctx) }.getOrDefault(0) else 0
        val aSolid = sa / 255f
        val coat = (clarity / 100f * 0.6f * aSolid).coerceIn(0f, 0.8f)
        val color = (sa shl 24) or (solid and 0x00FFFFFF)
        val r = radius.coerceIn(0f, minOf(w, h) * 0.5f)
        return EditFlatQyinGpu.draw(canvas, w, h, r, color, coat)
    }

    private fun noteAddPanelFlat(host: View, edit: Boolean, agsl: Boolean) {
        if (edit) addPanelFlatEditCnt.incrementAndGet() else addPanelFlatDrawCnt.incrementAndGet()
        if (agsl) addPanelFlatBlurCnt.incrementAndGet()
        val now = SystemClock.uptimeMillis()
        if (now - addPanelFlatInfoAt < 200L) return
        addPanelFlatInfoAt = now
        addPanelFlatInfo = "${if (edit) "组" else "直"}${if (agsl) "+光" else "纯色"} " +
            "${host.javaClass.simpleName.take(24)} ${host.width}x${host.height}"
    }

    // dev-1371 §19.542：dev-1368 的「整面 AGSL + solidTint 纯色小图」与 dev-1369 的 noCoat 配置已停用，
    // 添平面板磁贴改为 drawAddPanelFlatFill 纯色圆角底 + drawAddPanelCoat Qyin 光感（不再录 RuntimeShader）。
    /** dev-1366：模块纯色兜底作背景（无 AGSL）；半径沿用磁贴当前 mediaRadius，alpha 跟随宿主淡出。 */
    private fun addPanelFlatRadius(host: View): Float =
        runCatching { mediaRadius(host, host.width, host.height) }
            .getOrElse { minOf(host.width, host.height) * 0.22f }

    private fun drawAddPanelFlatFill(host: View, canvas: Canvas, radius: Float, alpha: Float) {
        val w = host.width
        val h = host.height
        if (w <= 0 || h <= 0 || alpha <= 0.004f) return
        val ctx = host.context ?: return
        val solid = runCatching { GlassStyle.solidTint(ctx) }.getOrDefault(0)
        val a = (android.graphics.Color.alpha(solid) * alpha.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        if (a <= 0) return
        val p = addPanelFlatPaint
        p.style = android.graphics.Paint.Style.FILL
        p.color = (a shl 24) or (solid and 0x00FFFFFF)
        val r = radius.coerceIn(0f, minOf(w, h) * 0.5f)
        canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), r, r, p)
    }
    // dev-1201 §19.355：编辑边缘只裁模糊不裁折射；收起磨砂与 AGSL 同撤并回迁残留层；横屏竖帧映射恢复折射。
    private val editWithdrawSyncCnt = AtomicLong(0L)
    // dev-1205 §19.359：编辑页只读补盲探针（不改绘制行为）——定位「编采样用0/编绘0次」到底卡在哪一步。
    private val editRimMarkCnt =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder>()
    private val editRimOkCnt = AtomicLong(0L)
    private val editPlanCallCnt = AtomicLong(0L)
    private val editPlanNoFrameCnt = AtomicLong(0L)
    private val editPlanNotSavedCnt = AtomicLong(0L)
    private val editPlanSmallNullCnt = AtomicLong(0L)
    private val editForceHiddenCnt = AtomicLong(0L)
    private fun editRimMark(k: String) {
        editRimMarkCnt.getOrPut(k) { java.util.concurrent.atomic.LongAdder() }.increment()
    }
    private fun editProbeDiagText(): String {
        val marks = editRimMarkCnt.entries.joinToString("/") { "${it.key}${it.value.sum()}" }
        return "rimOk${editRimOkCnt.get()}" +
            (if (marks.isNotBlank()) " rim[$marks]" else "") +
            " plan调${editPlanCallCnt.get()}/无帧${editPlanNoFrameCnt.get()}" +
            "/未记${editPlanNotSavedCnt.get()}/缩空${editPlanSmallNullCnt.get()}" +
            " 强隐${editForceHiddenCnt.get()}"
    }
    private val editResidualReleaseCnt = AtomicLong(0L)
    private val mainQsBRejectNoAgslCnt = AtomicLong(0L)
    private val editAgslContinueCnt = AtomicLong(0L)
    private val editBlurCoverOnlyCnt = AtomicLong(0L)
    private val landFrameMapCnt = AtomicLong(0L)
    @Volatile private var editWithdrawLast = ""
    @Volatile private var landFrameMapInfo = ""
    @Volatile private var bLastMissCode = ""
    // dev-1235 §19.391：B 中心与 AGSL 边缘成套诊断（边缘成/败/整面兜底/成套撤 B）
    @Volatile private var bRimInfo = ""
    // dev-1238 §19.395：QS 磨砂中心半径改为对齐通知卡原生 Flyme 模糊（读 NBV.mBackground 实际参数）。
    @Volatile private var nativeNotifBlurRadius = 0
    @Volatile private var nativeNotifBlurInfo = ""
    private var nativeNotifBlurProbeAt = 0L
    // dev-1239 §19.396：QS 磨砂中心直接改用通知卡同款 Flyme MzBlurUtils 系统模糊 Drawable。
    @Volatile private var mzBlurMethod: java.lang.reflect.Method? = null
    @Volatile private var mzBlurTemplate: Array<Any?>? = null
    @Volatile private var inMzBlurCreate = false
    private val flymeBlurDrawables = WeakHashMap<Drawable, Boolean>()
    @Volatile private var flymeBlurInfo = ""
    // dev-1240 §19.397：退场淡出 alpha（与通知卡 mDrawableAlpha 退场对齐），以及白卡现场历史环。
    @Volatile private var qsExitFadeAlpha = 1f
    @Volatile private var qsStableSurfAlpha = 1f
    @Volatile private var qsStableSurfAt = 0L
    @Volatile private var qsShadeViewAlpha = 1f
    @Volatile private var qsVisibleAt = 0L
    // dev-1241 §19.398：通知卡 mDrawableAlpha 同步给 QS 玻璃用；同一退场帧用同一 alpha，避免时间差。
    @Volatile private var notifFadeAlpha = 1f
    @Volatile private var notifFadeAt = 0L
    @Volatile private var lastNbvDa = -1
    @Volatile private var qsWhiteFreezeHist = ""
    @Volatile private var tilePxHist = ""
    // dev-1242 §19.399：退场抓取失败排查环——记录通知行/NBV/窗口事务在收起时的真实 alpha 变化。
    @Volatile private var fadeProbeHist = ""
    @Volatile private var fadeProbeLastAt = 0L
    // dev-1236 §19.393：拖动亮度条期间，除亮度条外的 QS 磁贴/滑块随透明大面板一起隐藏（系统模糊与玻璃同收）。
    @Volatile private var brightnessDragging = false
    @Volatile private var brightnessDragSlider: View? = null
    private val brightHideSaved = WeakHashMap<View, Float>()
    // dev-1207 §19.361：anc 命中时阻断祖先只读描述。
    @Volatile private var bAncBlockerInfo = ""
    @Volatile private var editModeLastTrueAt = 0L
    @Volatile private var editResidualCleanPostedAt = 0L
    private val editResidualCleanRunnable = object : Runnable {
        override fun run() {
            editResidualCleanPostedAt = 0L
            val candidates = runCatching { addPanelSaved.keys.toList() }.getOrNull() ?: return
            var released = 0
            for (v in candidates) {
                if (!addPanelSaved.containsKey(v)) continue
                if (editCompositeWithdrawReason(v) != null) {
                    releaseEditGlassTile(v)
                    released++
                }
            }
            if (released > 0) editResidualReleaseCnt.addAndGet(released.toLong())
        }
    }
    @Volatile private var bBlurDrawCnt = 0L
    @Volatile private var bBlurFallbackCnt = 0L
    @Volatile private var bBlurLastInfo = ""
    // dev-1195 §19.349：B 原生模糊按磁贴/媒体/详情/滑块分区计数，并保留最近未命中原因与龄期。
    private val bStat =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder>()
    @Volatile private var bLastMissKey = ""
    @Volatile private var bLastMissInfo = ""
    @Volatile private var bLastMissAt = 0L

    // dev-1196 §19.350：横屏展开瞬间无法在收起/旋回竖屏后还原，冻结最后一轮宿主方向、
    // 帧方向、卡片几何与失配跳过计数；只读诊断 + 不匹配帧的 AGSL 采样保护。
    private val landPlanCnt = AtomicInteger(0)
    private val landSkipCnt = AtomicInteger(0)
    @Volatile private var landSeenAt = 0L
    @Volatile private var landSampleAt = 0L
    @Volatile private var landLastHost = ""
    @Volatile private var landLastFrame = ""
    @Volatile private var landLastView = ""
    @Volatile private var landLastMismatch = false
    @Volatile private var landOrientKey = ""
    @Volatile private var landMismatchLoggedForKey = false
    private data class LandEvent(val at: Long, val msg: String)
    private val landEvents = ArrayDeque<LandEvent>()
    private val landLock = Any()

    // dev-1197 §19.351：横屏左右分栏时冻结通知右沿、QS 容器和越界磁贴屏幕矩形；只读。
    // dev-1198 §19.352：首版把 qsTileTargets 中的宿主行误判为 QS；改为真实 QS 类名/资源名、
    // QS 父容器、分栏线、通知行树扫与 B 模糊绘制坐标共同取证。仍然只读，不裁剪/不跳过绘制。
    // dev-1199 §19.353：收起/转场后的空样本不能覆盖展开峰值；B 坐标增加左/穿/右计数和短环。
    @Volatile private var landSplitInfo = ""
    private var landSplitAt = 0L
    @Volatile private var landSplitPeakInfo = ""
    private var landSplitPeakAt = 0L
    private var landSplitPeakScore = -1
    @Volatile private var landBoundary = -1
    @Volatile private var landBoundarySrc = ""
    @Volatile private var landSplitSig = ""
    private val landBOkL = java.util.concurrent.atomic.AtomicLong(0)
    private val landBOkX = java.util.concurrent.atomic.AtomicLong(0)
    private val landBOkR = java.util.concurrent.atomic.AtomicLong(0)
    private val landBMissL = java.util.concurrent.atomic.AtomicLong(0)
    private val landBMissX = java.util.concurrent.atomic.AtomicLong(0)
    private val landBMissR = java.util.concurrent.atomic.AtomicLong(0)
    private var landBEventAt = 0L

    private data class LandBEvent(
        val at: Long,
        val ok: Boolean,
        val code: String,
        val region: Char,
        val text: String
    )
    private val landBEvents = ArrayDeque<LandBEvent>()

    private data class LandBox(
        val cls: String,
        val res: String,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val alpha: Float,
        val parentCls: String,
        val parentRes: String,
        val px: Int,
        val py: Int
    )

    private val editAnchors = ArrayList<java.lang.ref.WeakReference<View>>()
    @Volatile private var qsEditMode = false
    @Volatile private var qsEditInfo = ""
    @Volatile private var qsEditCheckAt = 0L
    @Volatile private var addPanelActive = false
    @Volatile private var addPanelBlurOn = false
    @Volatile private var addPanelNativeOn = false
    @Volatile private var addPanelBlurSig = ""
    @Volatile private var addPanelBlurInfo = ""
    @Volatile private var addPanelCapInfo = ""
    @Volatile private var addPanelApplyCnt = 0
    @Volatile private var addPanelClearCnt = 0
    @Volatile private var addPanelNativeCnt = 0
    // dev-1182：编辑页可见 AGSL 包裹数与滚出恢复数
    @Volatile private var editGlassWrapCnt = 0
    @Volatile private var editGlassReleaseCnt = 0
    // dev-1183：编辑页纵向 scrollTo 失效次数与通用候选诊断
    @Volatile private var qsScrollYCnt = 0
    @Volatile private var editCandInfo = ""
    // dev-1184：编辑态 25% 采样与编辑段性能计数；每次进入编辑页清零，退出后保留最后一局。
    @Volatile private var editSampleDrawCnt = 0
    @Volatile private var editSampleScaleMissCnt = 0
    @Volatile private var editSampleSrcInfo = ""
    @Volatile private var editScrollFrames = 0
    @Volatile private var editFrameMsSum = 0L
    @Volatile private var editJankFrames = 0
    @Volatile private var editFrameMsMax = 0L
    @Volatile private var editGpuDrawCnt = 0
    @Volatile private var editGpuDrawUsSum = 0L
    @Volatile private var editGpuDrawUsMax = 0L
    @Volatile private var editInvalidateCnt = 0
    // dev-1185：退出回迁与分段耗时；dev-1186：延长恢复窗、可见子树补包与布局帧补偿
    @Volatile private var editExitActiveCnt = 0
    @Volatile private var editExitParkedCnt = 0
    @Volatile private var editExitMigratedCnt = 0
    @Volatile private var editExitRewrapCnt = 0
    @Volatile private var editExitTreeWrapCnt = 0
    @Volatile private var editExitLayoutKickCnt = 0
    @Volatile private var editExitFinalWrapCnt = 0
    @Volatile private var editExitVerifyWrapCnt = 0
    @Volatile private var editExitStateInfo = ""
    // dev-1188：退出编辑后系统延迟 rebind 的 setBackground 事件级归因与短时保护。
    @Volatile private var editExitHookUntilAt = 0L
    @Volatile private var editExitReplaceCnt = 0
    @Volatile private var editExitHookWrapOkCnt = 0
    @Volatile private var editExitHookWrapFailCnt = 0
    @Volatile private var editExitReplaceStackCnt = 0
    @Volatile private var editExitLastStackAt = 0L
    @Volatile private var editExitHookStackInfo = ""
    private val editExitMediaReplacePending =
        java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val editExitHookReasonCnt = LinkedHashMap<String, Int>()
    @Volatile private var editSweepCnt = 0
    @Volatile private var editSweepMsSum = 0L
    @Volatile private var editSweepMsMax = 0L
    @Volatile private var editBgSetCnt = 0
    @Volatile private var editBgSetMsSum = 0L
    @Volatile private var editBgSetMsMax = 0L
    @Volatile private var editBlurMsSum = 0L
    @Volatile private var editBlurMsMax = 0L
    @Volatile private var editCoatUsSum = 0L
    @Volatile private var editCoatUsMax = 0L
    @Volatile private var editMissingInfo = ""
    // dev-1190：编辑页上划/淡出/收起时，系统模糊层未跟随父级 alpha/裁剪而留下模糊影子。
    private val editMaskedTiles =
        java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    @Volatile private var editMaskApplyCnt = 0
    @Volatile private var editMaskClearCnt = 0
    @Volatile private var editMaskAlphaNow = 0
    @Volatile private var editMaskClipNow = 0
    @Volatile private var editMaskCloseNow = 0
    @Volatile private var editMaskCoverNow = 0
    @Volatile private var editMaskHiddenNow = 0
    @Volatile private var editMaskClipTotal = 0
    @Volatile private var editMaskAlphaTotal = 0
    @Volatile private var editMaskCloseTotal = 0
    @Volatile private var editMaskCoverTotal = 0
    @Volatile private var editSessionNativeNew = 0
    @Volatile private var editEnterCnt = 0
    @Volatile private var editMatSummaryInfo = ""
    @Volatile private var editMaskHiddenTotal = 0
    @Volatile private var editMaskShadowInfo = ""
    @Volatile private var editMaskFrozenInfo = ""
    private val editMaskReasonByView = WeakHashMap<View, String>()
    private val editMaskHistory = ArrayDeque<String>()
    @Volatile private var editSessionStartAt = 0L
    @Volatile private var editLastCloseHistAt = 0L
    private class EditCoverLayer(val rect: android.graphics.Rect, val desc: String, val view: View)
    private class EditBoundary(
        val ref: java.lang.ref.WeakReference<View>,
        val y: Int,
        val kind: String,
        val score: Int,
        val desc: String
    )
    private class EditPanelNode(
        val ref: java.lang.ref.WeakReference<View>,
        val role: String,
        val desc: String,
        val lowerScroll: Boolean
    )
    private var editExitRecoveryStep = 0
    private val editExitRecoveryDelays = longArrayOf(0L, 120L, 300L, 600L, 900L, 1400L, 1500L, 1800L)
    @Volatile private var editExitUntilAt = 0L
    @Volatile private var editExitStartAt = 0L
    private var editExitLastTreePassAt = 0L
    private class EditScaledFrame(val version: Long, val srcW: Int, val srcH: Int, val bmp: Bitmap)
    private val editScaledCache = java.util.WeakHashMap<Bitmap, EditScaledFrame>()
    @Volatile private var addPanelNodeInfo = ""
    private val addPanelBgSelf = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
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
    // dev-1257 §19.414：ty2020 系统提示窗/音量保护卡白底统一改走 MediaGlassDrawable，不再用 whiteswap 染粉。
    private val dialogGlassPreDraw = java.util.WeakHashMap<View, android.view.ViewTreeObserver.OnPreDrawListener>()
    @Volatile private var detailLayerCnt = 0
    private val qsDetailKindOf = WeakHashMap<View, String>()
    @Volatile private var qsDetailProbeInfo = ""
    @Volatile private var lastDetailHitInfo = ""
    @Volatile private var lastDetailScanInfo = ""
    @Volatile private var lastDetailStructInfo = ""
    @Volatile private var qsDetailWrappedCnt = 0
    @Volatile private var qsDetailDrawnCnt = 0
    private val detailBurst = Runnable {
        // dev-1250 §19.407：只在长按按住或详情窗已实际出现时做全树连拍，滑动/抬手后的空洞全部跳过。
        // dev-1307 §19.463：普通点击/通知点按（按下不足 320ms）不触发连拍，避免一次点按引发 7+ 次全树 BFS。
        val now = SystemClock.uptimeMillis()
        val held = touchDownActive && touchDownAt > 0L && now - touchDownAt >= 320L
        val active = hasLiveDetailTarget() || hasVisibleDetailWindow() || inDetailMorphPeriod()
        if (!active && (touchGestureMoved || !held)) qsBurstSkipCnt++ else probeQsNow()
    }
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
    // dev-1231 §19.386：形变栈被改成 tint 的 Drawable 不再还原回 #AAFFFFFF（否则收起时 restore 又把白底写回来）。
    private val morphAnimKeep = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Drawable, Boolean>())
    private val ripWrapLoggedCnt = AtomicInteger(0)
    @Volatile private var inQsBgRewrap = false
    private val morphTintLogged = AtomicInteger(0)
    private val morphAnimSwapCnt = AtomicInteger(0)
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
    // dev-1218 §19.372：主 QS 磁贴只读像素探（后台单发 PixelCopy，仅抓磁贴小区域；每手势最多 1 拍、全局互斥、600ms 超时不重试）。
    @Volatile private var tilePxInfo = ""
    private val tilePxBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var tilePxLastAt = 0L
    private val tilePxExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "bc-tilepx").apply { isDaemon = true }
    }
    private val tilePxCbHandler: android.os.Handler by lazy { android.os.Handler(gapPx2Thread.looper) }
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
    // dev-1195：GhostedView 转场层 add/remove 短时间线，验证白闪是否为系统幽灵快照生命周期。
    private val ghostEvents = ArrayDeque<String>()
    private val ghostTintFilter = android.graphics.PorterDuffColorFilter(
        0x74D9A9E3.toInt(), android.graphics.PorterDuff.Mode.SRC_IN
    )
    // ===== dev-1208 §19.362：过渡玻璃接管（形变层/弹窗/QS 过渡/ghost 快照/间隙白卡统一走我们的折射玻璃 + GlassStyle 共用设置） =====
    /** 已换成 MediaGlassDrawable 的过渡宿主（形变层/系统弹窗/QS 过渡层/ghost/间隙卡），绘制时按「详」区玻璃口径处理。 */
    private val transitHostSet =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    /** 过渡宿主被包之前/弹窗原本的原背景（关窗回收/移除时还原）。 */
    private val transitBgSaved = java.util.WeakHashMap<View, Drawable?>()
    /** ghost 宿主原 WrappedDrawable 快照（remove 时还原）。 */
    private val transitGhostOrigBg = java.util.WeakHashMap<View, Drawable?>()
    @Volatile private var inTransitWrap = false
    // dev-1247 §19.404：过渡包裹重入保护收窄到具体宿主 View，避免全局拦截普通 QS 磁贴事件。
    @Volatile private var inTransitWrapHost: View? = null
    private fun isTransitWrapHost(v: View?): Boolean = inTransitWrap && v != null && inTransitWrapHost === v
    private val transitAttachCnt = AtomicInteger(0)
    private val transitRestoreCnt = AtomicInteger(0)
    private val transitFailCnt = AtomicInteger(0)
    private val transitLoggedCnt = AtomicInteger(0)
    private val transitDrawOkCnt = AtomicInteger(0)
    private val transitDrawMissCnt = AtomicInteger(0)
    // dev-1306 §19.462：系统弹窗（ty2020 音量保护等）玻璃接管后补几拍 invalidate，确保窗口已真正上屏/SF blur 可用时再提交一次 B 模糊区。
    private val dialogGlassRedrawCnt = AtomicInteger(0)
    @Volatile private var transitGlassInfo = ""
    // dev-1260 §19.417：ty2006/ty2020 独立弹窗白卡来源冻结探针（只读，窗口移除后仍保留最近一次）。
    private val dialogSrcProbed = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
    @Volatile private var dialogSrcInfo = ""
    // dev-1260 §19.417：QS 白底 Drawable 直接去白化（CustomSmoothCorner/Ripple 颜色状态改透明），冻结最近一次记录。
    private val qsWhiteReplaceCnt = AtomicInteger(0)
    @Volatile private var qsWhiteReplaceInfo = ""
    // dev-1261 §19.418：CustomSmoothCornerDrawable 字段探针（只读冻结，确认颜色状态真实存放字段）。
    @Volatile private var qsWhiteProbeInfo = ""
    // dev-1262 §19.419：外层已包玻璃但内部仍有覆盖型白底子 View（如 connectivity_tile）时的节流复扫表。
    private val qsInnerWrapAt = java.util.WeakHashMap<View, Long>()
    private var qsAncestorClearCnt = 0
    @Volatile private var qsAncestorLast: String = "-"
    private val transitDrawMissLogged = AtomicInteger(0)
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
    // dev-1195：详情玻璃层自身的创建/绘制/移除短时间线，补 dgOk 只有总数、无法看 alpha/尺寸的问题。
    private val detailLayerEvents = ArrayDeque<String>()
    @Volatile private var detailLayerFrameCnt = 0L
    @Volatile private var detailLayerLastInfo = ""
    // dev-1119 §19.272：详情面板可能是 SystemUI 独立窗口（非 NotificationShade 子节点），需跨窗扫描并巡检
    private var detailWatchPosted = false
    private var detailWatchTick = 0
    private val detailWatch = object : Runnable {
        override fun run() {
            detailWatchPosted = false
            detailWatchTick++
            val alive = hasLiveDetailTarget()
            // dev-1250 §19.407：只认真实详情 DecorView，不再把常驻全屏窗口误当详情窗导致 24 拍全树巡检。
            val extra = hasVisibleDetailWindow()
            // dev-1176：滑动/翻页判定后，无详情窗时直接停掉详情巡检（不再每 300ms 全树 probeQsNow）
            if ((touchGestureMoved || !touchDownActive) && !alive && !extra && !inDetailMorphPeriod()) {
                qsBurstSkipCnt++
                return
            }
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
                        // dev-1251 §19.408：缓存仍有效时不再因重新展开强制全树 BFS，只让 preDraw 轻量套玻璃。
                        qsNeedProbe = !qsCacheUsable()
                        if (!qsNeedProbe) qsCacheSkipCnt++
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
    /** dev-1233：滑块宿主自身背景若是浅色轨道（音量条常见），压制为透明并记原底。 */
    private val sliderBgSaved = WeakHashMap<View, Drawable>()
    /** dev-1233：最近一次 probe 的滑块现场（class/res/bg/currentDrawable 层），收起后可导出。 */
    @Volatile private var sliderDiagInfo: String = ""
    private val sliderDrawHooked = HashSet<String>()
    @Volatile private var sliderDrawHookWhat = ""
    private val sliderActiveDraw = WeakHashMap<View, Boolean>()
    @Volatile private var qsVisibleCached = false
    /** dev-1319 §19.478：隐藏态收隐只做一次（不可见分支每次 preDraw 都会进，旧代码每拍都 parkAllQsBBlur） */
    @Volatile private var qsHiddenParked = false
    private var sliderCurrentField: java.lang.reflect.Field? = null
    private var sliderCurrentFieldTried = false
    private var qsPreDrawView: View? = null
    private val qsPreDraw = ViewTreeObserver.OnPreDrawListener {
        pdFrameBusy = false
        val t0 = System.nanoTime()
        runCatching { enforceQsState() }
        val us = (System.nanoTime() - t0) / 1000L
        lastPreDrawUs = us
        runCatching { updateStripPublishHold() }
        pdPreN++
        pdPreSumUs += us
        if (us > pdPreMaxUs) pdPreMaxUs = us
        if (pdFrameBusy) {
            pdBusyPreN++
            pdBusyPreSumUs += us
            if (us > pdBusyPreMaxUs) pdBusyPreMaxUs = us
        }
        true
    }
    private val qsRescanRunnable = Runnable {
        qsRescanPosted = false
        // dev-1171：滚动/触摸进行中且详情未开时，定时全树扫描再延后一拍，避免 fling 中 BFS 尖峰
        val now = SystemClock.uptimeMillis()
        val detailOpen = qsDetailTargets.any {
            it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && it.alpha > 0.01f
        }
        if (qsScrollBusy(now, detailOpen)) {
            qsDeferCnt++
            scheduleQsRescan(300L)
            return@Runnable
        }
        val r = qsShadeRootCached ?: return@Runnable
        val sw = r.width.takeIf { it > 0 } ?: r.resources.displayMetrics.widthPixels
        val sh = r.height.takeIf { it > 0 } ?: r.resources.displayMetrics.heightPixels
        runCatching { scanMedia(r, force = true) }
    }
    // dev-1185：退出编辑后系统会在回收/退出动画中延迟重绑背景，分多拍定向补包，不做 9000 节点全树 BFS。
    private val editExitRecoveryRunnable = object : Runnable {
        override fun run() {
            val step = editExitRecoveryStep
            runCatching { recoverQsAfterEditExit(step) }
            val next = step + 1
            editExitRecoveryStep = next
            if (next < editExitRecoveryDelays.size) {
                val gap = (editExitRecoveryDelays[next] - editExitRecoveryDelays[step]).coerceAtLeast(0L)
                mainHandler.postDelayed(this, gap)
            }
        }
    }
    // dev-1186：退出动画后的 relayout/rebind 可能晚于固定节拍；preDraw 中按 120ms 合并补一次可见子树。
    private val editExitLayoutRunnable = Runnable {
        editExitLayoutKickCnt++
        runCatching { recoverQsAfterEditExit(-1, fromLayout = true) }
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
        val ripple: Float,
        val editSampled: Boolean = false,
        /** dev-1369 §19.540：true 时 draw() 不叠 Qyin 光感 coat（添加/收纳面板 AGSL 纯色底用）。 */
        val noCoat: Boolean = false
    )

    /** hookSystemUi 里调用：只记 ClassLoader，不装 hook（开关默认关，关闭时零安装） */
    fun prepare(cl: ClassLoader) {
        classLoader = cl
    }

    /**
     * CONFIG 下发时调用。
     * dev-1193 §19.347：hook 安装不再绑定旧「通知中心玻璃皮肤」开关——统一后绘制期由
     * [GlassStyle.shadeGlassActive]（磨砂或透镜）逐帧门控；非激活时只做既有包裹回收。
     */
    fun onHostConfig(active: Boolean) {
        installIfNeeded()
        if (!active) {
            restoreMediaWraps()
            return
        }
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
        clearBBlurCache()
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
        mainHandler.removeCallbacks(editExitRecoveryRunnable)
        mainHandler.removeCallbacks(editExitLayoutRunnable)
        editExitRecoveryStep = 0
        editExitUntilAt = 0L
        editExitHookUntilAt = 0L
        editExitMediaReplacePending.clear()
        editExitStateInfo = "停用"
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
        val ctx = Hooks.currentApplication()
        // dev-1193 §19.347：开关状态按统一后的胶囊玻璃路径显示；旧实验值仅诊断保留。
        val on = ctx?.let { runCatching { GlassStyle.shadeGlassActive(it) }.getOrDefault(false) }
            ?: runCatching { GlassStyle.hostShadeGlassOn() }.getOrDefault(false)
        val frosted = ctx != null && runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val lensNow = ctx != null && runCatching { GlassStyle.lensOn(ctx) }.getOrDefault(false)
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
            (if (sliderDiagInfo.isNotBlank()) " 滑诊[$sliderDiagInfo]" else "") +
            " QS耗=探${qsProbeMsCnt}次/${qsProbeMsSum}ms/最大${qsProbeMsMax}ms/缓跳${qsCacheSkipCnt}/收保${qsCollapseKeepCnt}/隐跳${qsHiddenNoWrapCnt}/态保${qsStateKeepCnt}/祖清${qsAncestorClearCnt}(${qsAncestorLast.take(40)})/白替${qsWhiteReplaceCnt.get()}/局补${qsCompactScanCnt}/局包${qsCompactWrapCnt}" +
            (if (qsProbePhaseInfo.isNotBlank()) " 探相[$qsProbePhaseInfo]" else "") +
            (if (qsProbeWorstInfo.isNotBlank()) " 最慢[$qsProbeWorstInfo]" else "") +
            " 换底栈=${qsSwapStackInfo.ifBlank { "-" }} 穿${qsTransFrames}帧/${qsTransMsSum}ms/最多${qsTransTilesMax}块 延${qsDeferCnt} 停${qsProbeSkipCnt} 拦${qsBurstSkipCnt}" +
            " 包=事${qsEventWrapCnt}/扫${qsSweepWrapCnt} 玻画成${mediaPainted.get()}/退${mediaFallback.get()}/拒${qsGlassDrawRejectCnt}/缘退${qsRimDegradedCnt}/色补${bTintOverlayCnt}/满画${qsClipFullCnt}/停整${qsSettleRefreshCnt}/详停${detailQsParkCnt}" +
            (if (qsWhiteReplaceInfo.isNotBlank()) " 白替末[${qsWhiteReplaceInfo.take(260)}]" else "") +
            (if (qsWhiteProbeInfo.isNotBlank()) " 白探[${qsWhiteProbeInfo.take(260)}]" else "") +
            (if (qsGlassDrawFailReason.isNotBlank()) {
                val age = if (qsGlassDrawFailAt <= 0L) "-" else
                    "${(SystemClock.uptimeMillis() - qsGlassDrawFailAt).coerceAtLeast(0L)}ms"
                " 玻画末[$qsGlassDrawFailReason 龄$age]"
            } else "") +
            (if (qsBareInfo.isNotBlank()) " 主裸[$qsBareInfo]" else "") +
            " 滚帧${qsScrollFrames}/均${if (qsScrollFrames > 0) qsFrameMsSum / qsScrollFrames else 0}ms/卡${qsJankFrames}/峰${qsFrameMsMax}ms 玻绘${qsGpuDrawCnt}次/${qsGpuDrawUsSum / 1000}ms/峰${qsGpuDrawUsMax}us" +
            scrollHistText() +
            pdSummaryText() +
            " 向=翻左${qsFlingLeftCnt}/右${qsFlingRightCnt} 包势左${qsWrapHLeft}/右${qsWrapHRight}/竖${qsWrapVert}/闲${qsWrapIdle} 滚X${qsScrollXLeft}/${qsScrollXRight}/Y${qsScrollYCnt}@${qsScrollXCls?.simpleName ?: "-"} 偏滑${qsOffsetOverlayCnt} 偏全${qsMoveFullCnt}" +
            " 光感=$qyinCoatCnt" +
            " 磨砂QS=${qsFrostedCnt.get()}退${qsFrostedFallbackCnt.get()}" +
            " 紧补=探${qsTightProbeCnt}/包${qsTightWrapCnt}/拒${qsTightRejectCnt}/钩新${qsHookNewTileCnt}/钩入$qsBgHookEntryCnt/紧根$qsCompactVisibleCnt/磁绘$qsDrawWrapCnt/绘进$qsDrawHookEntryCnt/绘拒$qsDrawRejCnt/匿补$qsHiddenWrapCnt/匿拒$qsHiddenRejCnt/匿跳$qsHiddenSizeSkipCnt/清退$qsCleanRestoreCnt" +
            (if (qsHiddenInfo.isNotBlank()) " 匿末[$qsHiddenInfo]" else "") +
            (if (qsApplyRejCnt > 0) " 过拒$qsApplyRejCnt" + (if (qsApplyRejInfo.isNotBlank()) " 过末[$qsApplyRejInfo]" else "") else "") +
            (if (qsDrawSkipInfo.isNotBlank()) " 绘因[$qsDrawSkipInfo]" else "") +
            (if (qsTightInfo.isNotBlank()) " 末[$qsTightInfo]" else "") +
            " 包拒${qsWrapRejCnt}" + (if (qsWrapRejInfo.isNotBlank()) " 末[$qsWrapRejInfo]" else "") +
            (if (qsLostInfo.isNotBlank()) " QS失联[${qsLostInfo.take(420)}]" else "") +
            " B糊=${bBlurDrawCnt}退${bBlurFallbackCnt}" + bStatText() + blurAggregatorDiagText() +
            (if (bBlurLastInfo.isNotBlank()) " B末[$bBlurLastInfo]" else "") +
            (if (bLastMissInfo.isNotBlank()) {
                val age = if (bLastMissAt <= 0L) "-" else
                    "${(SystemClock.uptimeMillis() - bLastMissAt).coerceAtLeast(0L)}ms"
                " B因[$bLastMissInfo 龄$age" + (if (bAncBlockerInfo.isNotBlank()) " 祖[$bAncBlockerInfo]" else "") + "]"
            } else "") +
            landSummary() +
            " 添面板=${addPanelTiles.size}(编${if (qsEditMode) 1 else 0}/开${if (addPanelActive) 1 else 0}/AGSL) 编进${editEnterCnt} 编玻包${editGlassWrapCnt}/释${editGlassReleaseCnt}" +
            (if (editCandInfo.isNotBlank()) " 编项[${editCandInfo.take(240)}]" else "") +
            " 添下${addPanelApplyCnt}/清${addPanelClearCnt}/原生${addPanelNativeCnt} 添能[${addPanelCapInfo.take(180)}] 添果=${addPanelBlurInfo.take(180)}" +
            standaloneEditSummaryText() +
            editEnterDiagText() +
            (if (editEnterCnt > 0 || editScrollFrames > 0 || editSampleDrawCnt > 0 ||
                    editExitActiveCnt > 0 || editExitParkedCnt > 0 || editExitMigratedCnt > 0 ||
                    editExitReplaceCnt > 0 || editMaskApplyCnt > 0 || editCrossCnt.get() > 0) {
                " 编采样=${(EDIT_SAMPLE_RATIO * 100).toInt()}%${if (editSampleSrcInfo.isNotBlank()) " $editSampleSrcInfo" else ""}" +
                    " 用${editSampleDrawCnt}/缩${editSampleScaleMissCnt}" +
                    " 编帧${editScrollFrames}/均${if (editScrollFrames > 0) editFrameMsSum / editScrollFrames else 0}ms" +
                    "/卡${editJankFrames}/峰${editFrameMsMax}ms" +
                    " 编绘${editGpuDrawCnt}次/${editGpuDrawUsSum / 1000}ms/峰${editGpuDrawUsMax}us" +
                    " 编失效${editInvalidateCnt}" +
                    " 编退=活${editExitActiveCnt}/停${editExitParkedCnt}/迁${editExitMigratedCnt}" +
                    "/补${editExitRewrapCnt}/树${editExitTreeWrapCnt}/布${editExitLayoutKickCnt}" +
                    "/末${editExitFinalWrapCnt}/验${editExitVerifyWrapCnt}" +
                    " 编耗=扫${editSweepCnt}次${editSweepMsSum}ms/峰${editSweepMsMax}" +
                    " 跳${editRollSweepSkipCnt.get()} 标跳${editRollMarkSkipCnt.get()}" +
                    " 编遮=藏${editMaskApplyCnt}/显${editMaskClearCnt}" +
                    "/裁${editMaskClipTotal}/祖${editMaskAlphaTotal}/收${editMaskCloseTotal}" +
                    "/板${editMaskCoverTotal}/隐${editMaskHiddenTotal}" +
                    " 编材[${editMatSummaryInfo.ifBlank { "-" }}]" +
                    editBoundarySummaryText() +
                    (if (editMaskFrozenInfo.isNotBlank()) " 编影末[${editMaskFrozenInfo.take(620)}]" else "") +
                    (if (editMaskShadowInfo.isNotBlank()) " 编影[${editMaskShadowInfo.take(360)}]" else "") +
                    (if (editMaskHistory.isNotEmpty()) " 遮史[${editMaskHistory.joinToString("；").take(520)}]" else "") +
                    " 底${editBgSetCnt}次${editBgSetMsSum}ms/峰${editBgSetMsMax}" +
                    " 糊${editBlurMsSum}ms/峰${editBlurMsMax} 光${editCoatUsSum / 1000}ms/峰${editCoatUsMax}us" +
                    " 退钩=换${editExitReplaceCnt}/成${editExitHookWrapOkCnt}/败${editExitHookWrapFailCnt}" +
                    (editExitHookReasonText().let { if (it.isNotBlank()) " 退因[$it]" else "" }) +
                    (if (editExitStateInfo.isNotBlank()) " 退态[$editExitStateInfo]" else "") +
                    (if (editMissingInfo.isNotBlank()) " 退漏[$editMissingInfo]" else "") +
                    (if (editExitHookStackInfo.isNotBlank()) " 退栈[${editExitHookStackInfo.take(420)}]" else "")
            } else "") +
            (if (editEnterCnt > 0) " 编探[${editProbeDiagText()}]" else "") +
            " 详情=${qsDetailTargets.size}包${qsDetailSaved.size}裹${qsDetailWrappedCnt}画${qsDetailDrawnCnt}败D${qsDetailDrawFailCnt}层${qsDetailLayers.size}加${detailLayerCnt}" +
            " 详情玻璃=ok${dgOkCnt.get()}/gate${dgGateCnt.get()}/gpu${dgGpuCnt.get()}/帧${dgFrameCnt.get()}/plan${dgPlanCnt.get()}/绘败${dgDrawFailCnt.get()}/兜底${dgFallbackCnt.get()}" +
            detailLayerSummary() +
            " 染底=${detailMorphSwapCnt.get()}(动${detailMorphAnimCnt.get()}/晚${detailMorphLateCnt.get()})" +
            " 隙白=${gapWhiteSwapCnt.get()}(扫${gapWhiteScanCnt.get()}/中${gapWhiteHitScanCnt.get()})" +
            " 隙探=展${gapExScanCnt.get()}/回${gapExCloseCnt.get()}/中${gapExHitCnt.get()}/满${gapExFullCnt.get()}" +
            (if (gapTreeSummary.isNotBlank()) " 白树探=${gapTreeSummary.take(520)}" else "") +
            (gapTreeHitSummary().let { if (it.isNotBlank()) " 白树中=$it" else "" }) +
            (if (qsWhiteFreezeInfo.isNotBlank()) " 白帧=${qsWhiteFreezeCnt.get()}[${qsWhiteFreezeInfo.take(240)}]" else "") +
            (if (qsWhiteFreezeHist.isNotBlank()) " 白史[${qsWhiteFreezeHist.take(360)}]" else "") +
            " 收淡=${"%.2f".format(exitFadeNow())}(窗${"%.2f".format(qsExitFadeAlpha)}/通${"%.2f".format(if (notifFadeAt > 0L && SystemClock.uptimeMillis() - notifFadeAt < 320L) notifFadeAlpha else 1f)} 基${"%.2f".format(qsStableSurfAlpha)})" +
            (if (fadeProbeHist.isNotBlank()) " 退探[${fadeProbeHist.take(900)}]" else "") +
            " nbvDA钩=${if (nbvCls?.declaredMethods?.any { it.name == "setDrawableAlpha" } == true) 1 else 0}" +
            (if (gapTreeErr.isNotBlank()) " 树异=${gapTreeErr.take(80)}" else "") +
            (if (qsConnProbeInfo.isNotBlank()) " 连接探=${qsConnProbeInfo.take(620)}" else "") +
            (if (qsParentProbeInfo.isNotBlank()) " 父链探=${qsParentProbeInfo.take(900)}" else "") +
            (if (gapMorphLayerInfo.isNotBlank()) " 形变层=${gapMorphLayerInfo.take(420)}" else "") +
            (if (gapTileProbeInfo.isNotBlank()) " 磁贴探=${gapTileProbeInfo.take(280)}" else "") +
            (if (gapPxApiTxt.isNotBlank()) " 像素探=${gapPxApiTxt.take(200)}" else "") +
            (if (tilePxInfo.isNotBlank()) " 像素磁=${tilePxInfo.take(300)}" else "") +
            (if (tilePxHist.isNotBlank()) " 像素磁史[${tilePxHist.take(520)}]" else "") +
            (if (gapPx2Summary.isNotBlank()) " 像素2=${gapPx2Summary.take(320)}" else "") +
            (if (gapPx2WinTxt.isNotBlank()) " 像素窗=${gapPx2WinTxt.take(140)}" else "") +
            (if (gapPx2WhiteTxt.isNotBlank()) " 白源=${gapPx2WhiteTxt.take(420)}" else "") +
            (if (gapOverlayTxt.isNotBlank()) " 白层=${gapOverlayTxt.take(420)}" else "") +
            (if (ghostTintTxt.isNotBlank()) " ghost=${ghostTintTxt.take(200)}" else "") +
            ghostEventSummary() +
            transitGlassSummary() +
            (if (dialogSrcInfo.isNotBlank()) " 白卡源=${dialogSrcInfo.take(520)}" else "") +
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
        val noLensAge = if (noLensAt <= 0L) "" else
            "[${noLensWhy.ifBlank { "-" }} ${(SystemClock.uptimeMillis() - noLensAt).coerceAtLeast(0L)}ms]"
        // dev-1363 §19.534：自家注入窗的媒体卡拦截计数/末条与扫描根放最前，精简诊断 300→480 字内必见
        // dev-1364 §19.535：追加 QS 换底钩子拦截/摘除计数与末条（根因修复验证字段）
        val ownTxt = "自窗[裹扫${ownWrapBlockCnt} 裹中${ownStillWrapped} 媒绘${ownMediaPathCnt} " +
            "钩拦${ownQsSkipCnt} 摘${ownQsUnwrapCnt} 扫根=${mediaScanRootInfo.take(48)} " +
            (if (ownWrapBlockInfo.isNotBlank()) "裹扫末=${ownWrapBlockInfo.take(84)} " else "") +
            (if (ownStillWrappedInfo.isNotBlank()) "裹中末=${ownStillWrappedInfo.take(72)} " else "") +
            (if (ownQsSkipInfo.isNotBlank()) "钩末=${ownQsSkipInfo.take(64)} " else "") +
            (if (ownQsUnwrapInfo.isNotBlank()) "摘末=${ownQsUnwrapInfo.take(64)} " else "") +
            (if (ownMediaPathInfo.isNotBlank()) "媒末=${ownMediaPathInfo.take(64)} " else "") + "] "
        return ownTxt + "门控=${if (on) "开" else "关"}(磨${if (frosted) 1 else 0}/透${if (lensNow) 1 else 0}) " +
            "配=${GlassStyle.hostConfigBrief()} 挂=$hookWhat 磨砂=${if (frosted) "开" else "关"} " +
            "卡=${lastCardInfo.ifBlank { "-" }} " +
            "画=${painted.get()}$mode 动帧=${movingFrames.get()} 回退=$fallback" +
            "(不可见${invisCnt.get()} 透明${translucentCnt.get()} 展开${expandingCnt.get()} " +
            "无帧${noFrame.get()} 无透镜${noLens.get()}$noLensAge 败${failed.get()})$mTxt$binfo$err"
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
            // dev-1219 §19.373：收起/回桌面主动停 B 模糊区（hook View.setAlpha/setTranslationY）
            val cpk = runCatching { hookQsCollapsePark() }.getOrDefault(0)
            // dev-1171：QS 磁贴背景重设事件钩子（滚动回收即时包玻璃）
            runCatching { installTileBackgroundHooks() }
            // dev-1214 §19.368：QS 磁贴重绘即补钩子（系统一重绘磁贴就当场包玻璃）
            val drw = runCatching { installTileDrawHooks() }.getOrDefault(0)
            if (installed) {
                var what = "onDraw"
                if (bn > 0) what += "+磨砂$bn"
                if (drw > 0) what += "+磁绘$drw"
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
                fn(m, { p -> patchBlurDrawable(p, pc, m) }, null)
                n++
            }
        }
        Hooks.log("$TAG: blurHooks=$n")
        return n
    }

    /** 只有「磨砂档」才改通知原生模糊参数；dev-1193 起不再要求旧通知皮肤实验开关。 */
    private fun blurPatchCtx(ctx: Context?): Context? {
        val c = ctx ?: return null
        if (!runCatching { GlassStyle.shadeGlassActive(c) }.getOrDefault(false)) return null
        if (!runCatching { GlassStyle.enabled(c) }.getOrDefault(false)) return null
        return c
    }

    private fun patchBlurBackground(p: HookParam) {
        val view = p.thisObject as? View ?: return
        val ctx = blurPatchCtx(view.context) ?: return
        val args = p.args ?: return
        if (args.size < 2 || args[1] !is Int) return
        // dev-1202 §19.356：尊重 Flyme 关模糊请求（布尔 false 或原色 alpha=0 时放行，不改写为 liveTint）。
        if ((args[0] as? Boolean) == false || ((args[1] as Int) ushr 24) == 0) {
            bOrigBlurOffPass.incrementAndGet()
            return
        }
        val tint = runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0)
        args[1] = tint
        noteBlurPatch(ctx, tint, -1)
    }

    private fun patchBlurDrawable(p: HookParam, argc: Int, m: java.lang.reflect.Method? = null) {
        val args = p.args ?: return
        val view = args.getOrNull(0) as? View ?: return
        // 只处理通知卡背景，不碰 QS 磁贴/媒体卡/横屏浮窗
        val nbv = nbvCls ?: return
        if (!nbv.isInstance(view)) return
        val ctx = blurPatchCtx(view.context) ?: return
        if (args.getOrNull(4) !is Int) return
        // dev-1202 §19.356：原色 alpha=0 或（10 参）原半径为 0 视为关模糊请求，不覆盖 tint/半径。
        val origColor = args[4] as Int
        if ((origColor ushr 24) == 0 || (argc == 10 && (args.getOrNull(1) as? Int ?: -1) == 0)) {
            bOrigBlurOffPass.incrementAndGet()
            return
        }
        val tint = runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0)
        args[4] = tint
        var rDp = -1
        if (argc == 10) {
            rDp = runCatching { GlassStyle.radiusDp(ctx) }.getOrDefault(20)
            if (args.getOrNull(1) is Int) args[1] = rDp * MZ_BLUR_UNIT_PER_DP
        }
        // dev-1239 §19.396：保存通知卡当前实际下发的 Flyme 模糊调用模板（去掉 View 强引用），QS 复用它建同源 Drawable。
        runCatching {
            if (m != null) {
                mzBlurMethod = m
                val tpl = arrayOfNulls<Any?>(args.size)
                for (i in 0 until args.size) tpl[i] = if (i == 0) null else args[i]
                mzBlurTemplate = tpl
            }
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
    /** dev-1237 §19.394：用通知栏窗口触摸坐标直接命中滑块矩形，不依赖叶子 dispatch（Flyme 滑块可能覆盖分发）。 */
    private fun brightnessTouchDown(rawX: Float, rawY: Float) {
        val peers = ArrayList<View>()
        for (s in qsSliderTargets) if (s.isAttachedToWindow && s.isShown) peers.add(s)
        for (s in peers) {
            val loc = IntArray(2)
            s.getLocationOnScreen(loc)
            val pad = 12f
            if (rawX >= loc[0] - pad && rawX <= loc[0] + s.width + pad &&
                rawY >= loc[1] - pad && rawY <= loc[1] + s.height + pad
            ) {
                if (sliderIsBrightness(s)) startBrightnessDrag(s)
                return
            }
        }
    }

    private fun keepBrightnessDragHidden() {
        if (!brightnessDragging) return
        val act = brightnessDragSlider
        if (act != null && act.alpha == 0f) {
            val a = brightHideSaved.remove(act)
            runCatching { act.alpha = a ?: 1f; act.invalidate() }
        }
        hideOtherQsForBrightnessDrag()
    }

    /** dev-1236 §19.393：叶子 View 的 dispatchTouchEvent 统一入口，只对亮度/音量滑块做拖拽判定。 */
    private fun onAnyTouchDispatch(v: View, action: Int) {
        val slider = findSliderTouchHost(v) ?: return
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (sliderIsBrightness(slider)) startBrightnessDrag(slider)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (brightnessDragging && brightnessDragSlider === slider) endBrightnessDrag()
            }
        }
    }

    private fun findSliderTouchHost(v: View): View? {
        if (isSliderBarView(v)) return v
        var cur: View? = v
        var g = 0
        while (cur != null && g < 3) {
            if (isSliderBarView(cur)) return cur
            cur = cur.parent as? View
            g++
        }
        return null
    }

    private fun sliderIsBrightness(v: View): Boolean {
        val cd = runCatching { v.contentDescription?.toString() ?: "" }.getOrDefault("").lowercase()
        if (cd.contains("亮度") || cd.contains("bright")) return true
        if (cd.contains("音量") || cd.contains("volume")) return false
        val rn = runCatching { resName(v) }.getOrDefault("").lowercase()
        if (rn.contains("bright")) return true
        if (rn.contains("volume")) return false
        // 兜底：同尺寸竖胶囊滑块里最左一枚是亮度（竖屏/横屏原生日布局均左亮右音）。
        val peers = ArrayList<View>()
        for (s in qsSliderTargets) {
            if (!s.isAttachedToWindow || !s.isShown) continue
            if (kotlin.math.abs(s.width - v.width) <= 90 && kotlin.math.abs(s.height - v.height) <= 90) peers.add(s)
        }
        if (peers.none { it === v }) peers.add(v)
        if (peers.size >= 2) {
            val loc = IntArray(2)
            var best: View? = null
            var bestX = Int.MAX_VALUE
            for (s in peers) {
                s.getLocationOnScreen(loc)
                if (loc[0] < bestX) { bestX = loc[0]; best = s }
            }
            if (best != null) return best === v
        }
        return false
    }

    private fun startBrightnessDrag(slider: View) {
        if (brightnessDragging && brightnessDragSlider === slider) return
        if (brightnessDragging) endBrightnessDrag()
        brightnessDragging = true
        brightnessDragSlider = slider
        if (slider.alpha == 0f) {
            runCatching { slider.alpha = brightHideSaved.remove(slider) ?: 1f; slider.invalidate() }
        }
        hideOtherQsForBrightnessDrag()
        traceKey("亮拖 始 ${viewTraceId(slider)} 隐=${brightHideSaved.size}".take(180))
    }

    private fun endBrightnessDrag() {
        val was = brightnessDragSlider
        brightnessDragging = false
        brightnessDragSlider = null
        if (was != null && was.alpha == 0f) {
            runCatching { was.alpha = brightHideSaved[was] ?: 1f }
        }
        val entries = brightHideSaved.entries.toList()
        brightHideSaved.clear()
        var restored = 0
        for ((v, a) in entries) {
            if (!v.isAttachedToWindow) continue
            runCatching {
                if (v.alpha == 0f) v.alpha = a
                v.invalidate()
                restored++
            }
        }
        runCatching { was?.invalidate() }
        traceKey("亮拖 收 复原=$restored 磁=${qsTileTargets.size} 滑=${qsSliderTargets.size}".take(180))
    }

    private fun hideViewForBrightnessDrag(v: View) {
        if (!brightnessDragging || v === brightnessDragSlider) return
        if (!v.isAttachedToWindow) return
        if (!brightHideSaved.containsKey(v)) brightHideSaved[v] = v.alpha
        parkBBlur(v)
        if (v.alpha != 0f) runCatching { v.alpha = 0f }
    }

    private fun hideOtherQsForBrightnessDrag() {
        val targets = LinkedHashSet<View>()
        targets.addAll(qsTileTargets)
        targets.addAll(qsSliderTargets)
        runCatching { synchronized(mediaWraps) { targets.addAll(mediaWraps.keys) } }
        for (t in targets) hideViewForBrightnessDrag(t)
    }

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
        var viewDisp = false
        runCatching {
            val vcls: Class<*> = Hooks.findClass("android.view.View", cl) ?: return@runCatching
            val m = Hooks.findMethodExact(vcls, "dispatchTouchEvent", MotionEvent::class.java) ?: return@runCatching
            Hooks.hookFn?.invoke(m, { p ->
                val v = p.thisObject as? View
                val ev = p.args?.getOrNull(0) as? MotionEvent
                if (v != null && ev != null) runCatching { onAnyTouchDispatch(v, ev.actionMasked) }
            }, null)
            viewDisp = true
        }
        touchHook = (if (direct) "直" else "") + (if (group) "+组" else "") + (if (viewDisp) "+叶" else "") +
            (if (!direct && !group && !viewDisp) "无" else "")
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
        if (ev != null) {
            when (act) {
                MotionEvent.ACTION_DOWN -> runCatching { brightnessTouchDown(ev.rawX, ev.rawY) }
                MotionEvent.ACTION_MOVE -> if (brightnessDragging) runCatching { keepBrightnessDragHidden() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touchDownActive = false
                    touchDownAt = 0L
                    if (brightnessDragging) runCatching { endBrightnessDrag() }
                }
            }
        }
        // dev-1176：按手势位移区分长按与滑动/翻页；滑动后取消详情连拍与巡检
        if (ev != null) {
            when (act) {
                MotionEvent.ACTION_DOWN -> {
                    touchGestureMoved = false
                    touchDownActive = true
                    touchDownAt = touchNow
                    touchDownRawX = ev.rawX
                    touchDownRawY = ev.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!touchGestureMoved) {
                        val dens = (source ?: shadeRoot ?: qsShadeRootCached)?.resources?.displayMetrics?.density ?: 3f
                        val slop = dens * 8f
                        if (kotlin.math.abs(ev.rawX - touchDownRawX) > slop ||
                            kotlin.math.abs(ev.rawY - touchDownRawY) > slop
                        ) {
                            touchGestureMoved = true
                            if (!hasLiveDetailTarget() && !inDetailMorphPeriod()) {
                                mainHandler.removeCallbacks(detailBurst)
                                mainHandler.removeCallbacks(detailWatch)
                                detailWatchPosted = false
                            }
                        }
                    }
                }
            }
        }
        runCatching { trackQsGesture(act, ev) }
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
            if (!inDetailMorphPeriod() && !closeRestorePending) {
                synchronized(morphAnimKeep) { morphAnimKeep.clear() }
            }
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
                // 关闭详情面板的回收动画同样连拍；普通滑动/翻页（touchGestureMoved）不再连拍
                if (!touchGestureMoved || hasLiveDetailTarget()) {
                    scheduleDetailBurst(true)
                } else {
                    qsBurstSkipCnt++
                }
                // 展开/滚动动画结束后再补扫一次，避免只扫到布局中间态
                mainHandler.removeCallbacks(mediaScanLater)
                mainHandler.postDelayed(mediaScanLater, 900L)
            }
        }
    }

    /** dev-1118 §19.271：触摸/长按窗口内的详情扫描连拍（主线程，只扫通知中心根，不跨进程） */
    private fun scheduleDetailBurst(up: Boolean) {
        // dev-1307 §19.463：DOWN 连拍从 360ms 起（长按门槛之后），普通点击不再触发全树探针；UP 仍需捕获详情回收。
        val delays = if (up) longArrayOf(70L, 160L, 300L, 480L, 720L)
        else longArrayOf(360L, 480L, 640L, 840L, 1060L)
        mainHandler.removeCallbacks(detailBurst)
        for (d in delays) mainHandler.postDelayed(detailBurst, d)
    }

    /** 轻量连拍只重跑 QS/详情探针并立即套玻璃，不重复扫媒体卡/全量看护 */
    private fun probeQsNow() {
        // dev-1170：只读耗时统计（全树 BFS 次数/耗时），用于判断添加磁贴面板滑动卡顿来源
        val t0 = System.nanoTime()
        try {
            probeQsNowInner()
        } finally {
            val ms = (System.nanoTime() - t0) / 1_000_000L
            qsProbeMsCnt++
            qsProbeMsSum += ms
            if (ms > qsProbeMsMax) {
                qsProbeMsMax = ms
                qsProbeWorstInfo = "探${ms}ms ${qsProbePhaseInfo.take(100)}"
            }
        }
    }

    private fun probeQsNowInner() {
        val tRoot0 = System.nanoTime()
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
        val rootMs = (System.nanoTime() - tRoot0) / 1_000_000L
        val preInfo = qsProbePhaseInfo
        runCatching { probeQs(r, sw, sh, force = true) }
        if (qsProbePhaseInfo.isNotBlank()) {
            qsProbePhaseInfo = "根${rootMs}ms ${qsProbePhaseInfo}"
        } else if (preInfo.isNotBlank()) {
            qsProbePhaseInfo = "根${rootMs}ms $preInfo"
        }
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
                        // dev-1257 §19.414：详情窗白底不再用 whiteswap 染粉；清透明后由详情玻璃层统一折射。
                        runCatching { decorWhiteProbeAndSwap(v, "addw2017", false) }
                        runCatching { whiteTreeProbe("addw2017", false) }
                        runCatching { tryClearNewDetailWindows() }
                    } else if (ty == 2020 || ty == 2006) {
                        // dev-1258 §19.415：ty2020 提示窗必须无条件玻璃化，不能依赖 isTraceInteractionWindow()；
                        // dev-1260 §19.417：Flyme 蓝牙「连接成功」等独立弹窗走 ty2006 FrameLayout 根，同样统一玻璃化。
                        // 仅对布局后达到卡片尺寸（>=500x350）的窗口挂玻璃，275x677 音量面板不受影响。
                        val tagD = if (ty == 2006) "addw2006" else "addw2020"
                        runCatching { glassifySystemDialogWindow(v, tagD) }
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
                // dev-1254 §19.411：只对系统方块磁贴换回 SmoothCorner/白卡抓调用栈，120ms 限流，记录最近一次。
                runCatching {
                    val cnS = v.javaClass.simpleName
                    val dcnS = d?.javaClass?.simpleName ?: ""
                    if (dcnS.contains("SmoothCorner") &&
                        (cnS.contains("SquareQSTile") || cnS.contains("QSTileViewImpl") ||
                            cnS.contains("ConnectivityQSTile") || cnS.contains("DeviceCenterQSTile"))
                    ) {
                        val nowS = SystemClock.uptimeMillis()
                        if (nowS - qsSwapStackAt >= 120L) {
                            qsSwapStackAt = nowS
                            qsSwapStackCnt++
                            val st = Throwable().stackTrace
                            val frames = ArrayList<String>(6)
                            for (f in st) {
                                val c = f.className ?: continue
                                if (c.contains("dynamicislandxposed") || c.contains("xposed") ||
                                    c.contains("HookedMethod") || c.contains("java.lang.Thread")
                                ) continue
                                frames.add(c.substringAfterLast('.') + "." + f.methodName + ":" + f.lineNumber)
                                if (frames.size >= 6) break
                            }
                            qsSwapStackInfo = ("${cnS}<-${dcnS} " + frames.joinToString(" <- ")).take(340)
                            if (qsSwapStackCnt <= 8) traceKey("换底栈 $qsSwapStackInfo".take(260))
                        }
                    }
                }
                runCatching { traceBackgroundChange(v, d) }
                // dev-1145：Flyme 在 inflate/状态恢复时才给 LaunchableFrame 设上 Inset+白色 Gradient，
                // 在这里第一时间解包登记，避免等 90ms 采样或 TransitionAnimator 栈识别漏帧。
                if (!inViewWhiteSwap && isDetailAncProtected(v) && isOurAncFallbackBg(v, d)) {
                    // dev-1249：任何路径想把我们的 #4F1B5E93 兜底底涂到状态栏容器上一律拦截。
                    p.resultSet = true
                    p.result = null
                    traceCapped(bgSrcLoggedCnt, "sbar-guard", 8, "sbar-guard ${viewTraceId(v)} ${bgDesc(d).take(24)}")
                    return@fn
                }
                // dev-1252 §19.409：收起动画期间系统把已包玻璃磁贴换回 CustomSmoothCorner/白卡时，
                // 直接截住写入保留现有玻璃，避免收起时重新画白卡；完全隐藏后不拦截但也不重包。
                if (!inViewWhiteSwap && !inMorphDirectApply && d != null && d !is MediaGlassDrawable &&
                    v.background is MediaGlassDrawable &&
                    (isQsTileClassName(v.javaClass.name) || qsTileTargets.contains(v) || qsSliderTargets.contains(v)) &&
                    qsCollapseGuard(v)
                ) {
                    p.resultSet = true
                    p.result = null
                    qsCollapseKeepCnt++
                    traceCapped(bgSrcLoggedCnt, "收保", 8,
                        "收保玻璃 ${viewTraceId(v)} ${bgDesc(d).take(22)} a=${"%.2f".format(qsExitFadeAlpha)}".take(160))
                    return@fn
                }
                // dev-1255 §19.412：可见态已包 MediaGlassDrawable 的 QS 方块磁贴，系统在
                // QSTileViewImpl.handleStateChanged→setClickable 里把背景写回 CustomSmoothCorner 时，
                // 直接截住原写入保留现有玻璃，避免白底瞬现与随后重包。
                // dev-1261 §19.418：首展/锁屏下拉时 qsVisibleCached 尚未翻转也会被系统重写，态保不再依赖
                // 全局可见标志与 isShown；已包玻璃的磁贴/连接卡/滑块只要 attached 且非编辑/详情/过渡宿主就拦截。
                if (!inViewWhiteSwap && !inMorphDirectApply && !isTransitWrapHost(v) && d != null &&
                    d !is MediaGlassDrawable && v.background is MediaGlassDrawable &&
                    (d is android.graphics.drawable.RippleDrawable ||
                        runCatching { d.javaClass.simpleName.contains("SmoothCorner") }.getOrDefault(false)) &&
                    (isQsTileClassName(v.javaClass.name) || qsTileTargets.contains(v) ||
                        qsSliderTargets.contains(v)) &&
                    !qsEditMode && !isDetailGlassHost(v) && !isTransitGlassHost(v) &&
                    v.isAttachedToWindow
                ) {
                    p.resultSet = true
                    p.result = null
                    qsBgBlockedFlag.set(true)
                    qsStateKeepCnt++
                    traceCapped(bgSrcLoggedCnt, "态保", 8,
                        "态保玻璃 ${viewTraceId(v)} ${bgDesc(d).take(22)}".take(160))
                    return@fn
                }
                if (!inViewWhiteSwap && !inMorphDirectApply && !isTransitWrapHost(v)) {
                    runCatching { registerDetailSubstrateBackground(v, d, "bgset") }
                    // dev-1235 §19.392：系统给可见 QS 磁贴换底（CustomSmoothCorner/Ripple 等）时独立于触摸窗口，
                    // 立即 post 重包；首展时尺寸未定也先排队，等布局完成后补玻璃，不再等详情卡/滑通知。
                    runCatching { quickRewrapQsOnBgSet(v, d) }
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

            runCatching {
                val removeDraw = android.view.ViewOverlay::class.java.getDeclaredMethod(
                    "remove", Drawable::class.java
                )
                fn(removeDraw, { p ->
                    val d = p.args?.getOrNull(0) as? Drawable ?: return@fn
                    if (isGhostBgDrawable(d)) {
                        runCatching { recordGhostEvent("ghost移D", d.javaClass.name.take(96)) }
                    }
                }, null)
                n++
            }

            runCatching {
                val removeView = android.view.ViewGroupOverlay::class.java.getDeclaredMethod(
                    "remove", View::class.java
                )
                fn(removeView, { p ->
                    val v = p.args?.getOrNull(0) as? View ?: return@fn
                    val wasGhost = isGhostBgDrawable(v.background) || isTransitGlassHost(v)
                    if (wasGhost) {
                        runCatching { recordGhostEvent("ghost移V", ghostDesc(v)) }
                        // dev-1208 §19.362：ghost 退场即还原原快照背景并摘掉过渡玻璃登记。
                        runCatching { detachTransitGlass(v, "ovl-") }
                    }
                }, null)
                n++
            }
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

    // dev-1312 §19.468：根列表不再附带 WindowManager.LayoutParams.type（原逐窗 runCatching 取 params 约 6ms/探针），
    // 调用方只需要 View 根；字段/实例仍走 WmReflect 缓存，覆盖范围不变。
    private fun systemUiWindowRoots(): List<View> {
        val inst = WmReflect.instance ?: return emptyList()
        val fv = WmReflect.viewsField ?: return emptyList()
        return runCatching {
            val views = fv.get(inst) as? ArrayList<*> ?: return emptyList()
            val n = views.size
            val out = ArrayList<View>(n)
            for (i in 0 until n) {
                val v = views[i] as? View ?: continue
                out.add(v)
            }
            out
        }.getOrDefault(emptyList())
    }

    /** dev-1212 §19.366：只从真正的窗口根里挑整窗根（优先在屏 NBW → 在窗 NBW → 在屏窗口根），绝不返回 qs 容器。 */
    private fun pickShadeWindowRoot(): View? {
        val roots = systemUiWindowRoots()
        return roots.firstOrNull {
            it.javaClass.name.contains("NotificationShadeWindowView") && it.isAttachedToWindow && it.isShown
        } ?: roots.firstOrNull {
            it.javaClass.name.contains("NotificationShadeWindowView") && it.isAttachedToWindow
        } ?: roots.firstOrNull { it.isAttachedToWindow && it.isShown && it.parent !is View }
    }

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
        // dev-1208 §19.362：兜底色改读 GlassStyle 共用设置（不再写死 #AAD9A9E3）。
        val fbColor = transitTintColor(v.context)
        val gd = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(fbColor)
            // dev-1153 §19.306：不设 alpha=255（GradientDrawable.setAlpha 会覆盖 setColor 的 alpha，变成实色）；
            // 颜色自身已带半透明。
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
            "nfallback $why ${viewTraceId(v)} ${w}x${h} r=${r.toInt()} color=#%08X".format(fbColor))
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
        // dev-1208 §19.362：通知卡平涂兜底改读 GlassStyle 共用设置（不再写死 #AAD9A9E3）。
        notifCardPaint.color = transitTintColor(v.context)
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
        if (draw(view, canvas, plan, edgeOnly = true)) {
            // dev-1170：磨砂档通知卡由原生 mBackground 画模糊中心，这里叠完边缘带再叠 Qyin 光感
            drawQyinCoat(view, canvas, plan)
        }
    }

    /**
     * dev-1193 §19.347：通知/QS/滑块/详情的统一注入门控 = 胶囊玻璃路径（磨砂或透镜）。
     * 旧 shade_glass_skin 实验总闸已取消 UI 与绘制拦截，仅保留存档与下发字段。
     */
    private fun enabled(ctx: Context): Boolean =
        runCatching { GlassStyle.shadeGlassActive(ctx) }.getOrDefault(false)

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
            noLensAt = SystemClock.uptimeMillis()
            noLensWhy = if (classic) "classic" else "lensoff"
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
        // dev-1241 §19.398：记录通知卡原生退场 alpha，QS 玻璃与 B 模糊直接复用同一值做淡出（同一帧同一条曲线）。
        if (fullCard) {
            val nfNow = SystemClock.uptimeMillis()
            if (drawableAlpha >= 250) {
                notifFadeAlpha = 1f
                notifFadeAt = nfNow
            } else {
                notifFadeAlpha = minOf(notifFadeAlpha, (drawableAlpha / 255f).coerceIn(0f, 1f))
                notifFadeAt = nfNow
            }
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
        // dev-1396 §19.568：壁纸源关闭后只允许实时条带，不再拿残留壁纸位图作兜底
        val bitmapBmp = if (wallOn) GlassSnapshot.bitmap?.takeIf { GlassSnapshot.bitmapUsable() } else null
        val snapshot = stripBmp ?: bitmapBmp
        // dev-1205：编辑页只读探针——buildPlan 是否在编辑态被调用/卡在哪一步。
        if (qsEditMode) editPlanCallCnt.incrementAndGet()
        if (snapshot == null) {
            if (qsEditMode) editPlanNoFrameCnt.incrementAndGet()
            // dev-1090：壁纸源开却无帧时向 App 索要当前壁纸帧
            if (wallOn) GlassSnapshot.requestReshareIfNeeded(view.context)
            noFrame.incrementAndGet()
            return null
        }
        var srcBit = stripBmp ?: GlassSnapshot.sharp ?: snapshot
        var texScale = (if (stripBmp != null) GlassSnapshot.stripScale else GlassSnapshot.scale)
            .coerceAtLeast(0.0001f)
        var editSampled = false
        // dev-1184：仅编辑/添加面板中已记账的 AGSL 磁贴使用 25% 输入纹理；
        // offset 仍是屏幕坐标，shader 在乘 uTexScale 前不加缩放，因此只需同步缩小 texScale。
        if (qsEditMode && addPanelSaved.containsKey(view)) {
            val small = obtainEditQuarterFrame(srcBit)
            if (small != null) {
                srcBit = small
                texScale *= EDIT_SAMPLE_RATIO
                editSampled = true
                editSampleDrawCnt++
            } else {
                editPlanSmallNullCnt.incrementAndGet()
            }
        } else if (qsEditMode) {
            editPlanNotSavedCnt.incrementAndGet()
        }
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
        val hostRot = hostRotation(view)
        if (evaluateLandFrame(
                view, hostRot, srcBit.width, srcBit.height, texScale,
                baseOx, baseOy, drawRadius, clipTop, clipBottom, glassAlpha, loc
            )
        ) {
            return null
        }
        var planTexScale = texScale
        var planOffsetX = (loc[0] - baseOx).toFloat()
        var planOffsetY = (loc[1] - baseOy).toFloat()
        // dev-1201 §19.355：横屏遇到竖向壁纸帧时，把整屏宽度等比映射到整张帧宽、纵向居中取样；
        // uOffset 用屏幕坐标（p+loc 即 screen），使左栏通知卡 x≈220 到屏幕边缘都落在壁纸帧有效范围内。
        if (isLandscapeGeometry(view) && srcBit.height > srcBit.width && stripBmp == null) {
            val rootW = runCatching { view.rootView?.width ?: 0 }.getOrDefault(0)
            val rootH = runCatching { view.rootView?.height ?: 0 }.getOrDefault(0)
            val dmW = view.resources.displayMetrics.widthPixels
            val dmH = view.resources.displayMetrics.heightPixels
            val sw = maxOf(rootW, dmW).coerceAtLeast(2)
            val sh = maxOf(rootH, dmH).coerceAtLeast(2)
            val s = (srcBit.width.toFloat() / sw.toFloat()).coerceIn(0.0001f, 10f)
            planTexScale = s
            planOffsetX = loc[0].toFloat()
            planOffsetY = (srcBit.height - sh * s) / (2f * s)
            landFrameMapCnt.incrementAndGet()
            landFrameMapInfo = "s${"%.3f".format(s)} 屏${sw}x${sh} 帧${srcBit.width}x${srcBit.height} offY${planOffsetY.toInt()}"
        }
        return Plan(
            bmp = srcBit,
            texScale = planTexScale,
            offsetX = planOffsetX,
            offsetY = planOffsetY,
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
            ripple = ripple,
            editSampled = editSampled
        )
    }

    /**
     * dev-1184：编辑态 25% 采样帧缓存。源壁纸通常是静态 Bitmap，按源对象复用；
     * 实时条带若原地覆写同一 Bitmap，则用 [GlassSnapshot.contentVersion] 让缓存失效。
     * 退出编辑时由 [restoreAddPanelTiles] 清空，不影响主 QS/通知/详情的全分辨率路径。
     */
    private fun obtainEditQuarterFrame(src: Bitmap): Bitmap? {
        if (src.isRecycled || src.width < 16 || src.height < 16) return null
        val version = GlassSnapshot.contentVersion()
        synchronized(editScaledCache) {
            val cached = editScaledCache[src]
            if (cached != null && cached.version == version &&
                cached.srcW == src.width && cached.srcH == src.height &&
                !cached.bmp.isRecycled
            ) {
                return cached.bmp
            }
            val nw = (src.width * EDIT_SAMPLE_RATIO).toInt().coerceAtLeast(1)
            val nh = (src.height * EDIT_SAMPLE_RATIO).toInt().coerceAtLeast(1)
            val scaled = runCatching {
                Bitmap.createScaledBitmap(src, nw, nh, true)
            }.getOrNull() ?: return null
            editScaledCache[src] = EditScaledFrame(version, src.width, src.height, scaled)
            editSampleScaleMissCnt++
            editSampleSrcInfo = "${src.width}x${src.height}->${nw}x${nh}"
            return scaled
        }
    }

    private fun draw(view: View, canvas: Canvas, plan: Plan, edgeOnly: Boolean): Boolean {
        // dev-1194 §19.348：AGSL RuntimeShader 不支持软件 Canvas；直接跳过让上层走非 AGSL 兜底，
        // 不抛异常、不计 failed/lastErr，避免软件采样/缓存轮次污染诊断并打断磨砂中心。
        if (!canvas.isHardwareAccelerated) return false
        // dev-1390 §19.561：编辑页统一材质只停用折射位移（ior→1.001、色散 disp→0），
        // AGSL 边缘带 tint/高光/菲涅尔与 Qyin 仍保留；页外口径不变。
        val editNoRefr = EDIT_PAGE_UNIFIED_MAT_TEST && isEditPageMaterialHost(view)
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
                val gpuT0 = System.nanoTime()
                val gpuOk = GlassGpu.draw(
                    canvas, rect, plan.radius, plan.bmp, plan.texScale,
                    plan.offsetX, plan.offsetY, plan.density, paint, clipPath,
                    edgeOnly = edgeOnly,
                    thickDp = plan.gp.thickDp,
                    ior = if (editNoRefr) 1.001f else plan.gp.ior,
                    bandDp = plan.gp.band,
                    fres = plan.gp.fres,
                    fullBand = plan.fullBand,
                    disp = if (editNoRefr) 0f else plan.gp.disp,
                    hard = plan.gp.hard,
                    alpha = plan.alpha,
                    tintColor = plan.tint,
                    clarity = plan.clarity,
                    ripple = plan.ripple
                )
                val gpuUs = (System.nanoTime() - gpuT0) / 1000L
                qsGpuDrawCnt++
                qsGpuDrawUsSum += gpuUs
                if (gpuUs > qsGpuDrawUsMax) qsGpuDrawUsMax = gpuUs
                if (plan.editSampled) {
                    editGpuDrawCnt++
                    editGpuDrawUsSum += gpuUs
                    if (gpuUs > editGpuDrawUsMax) editGpuDrawUsMax = gpuUs
                }
                gpuOk
            } finally {
                if (clipped) runCatching { canvas.restore() }
            }
        } catch (t: Throwable) {
            lastErr = t.javaClass.simpleName + ":" + (t.message ?: "")
            false
        }
        if (!ok && editNoRefr) editMatFailCnt.incrementAndGet()
        if (ok) {
            if (editNoRefr) noteEditNoRefr(view, edgeOnly)
            painted.incrementAndGet()
            if (plan.moved) movingFrames.incrementAndGet()
            lastMode = if (edgeOnly) "边缘带" else "整面"
            runCatching { GlassSnapshot.register(view) }
            // dev-1170：整面玻璃成功后叠 Qyin 液态光感（主光+背光涂层；边缘带/α<0.8 的 after 层不叠）
            if (!edgeOnly && !plan.noCoat) drawQyinCoat(view, canvas, plan)
        } else {
            failed.incrementAndGet()
            if (lastErr.isBlank()) lastErr = GlassGpu.lastError.ifBlank { "draw=false" }
        }
        return ok
    }

    /**
     * dev-1170：通知中心/QS 接入 Qyin 液态光感——只在玻璃真正画完后叠 QyinGlassFx.drawCoat
     * （主光斜向柔光带 + 右下背光冷光，不铺底色、不加柱面罩/48px 白带）。
     * 强度按 qyinClarity/100 × 0.6 缩放，通知卡尺寸大不至于被洗白；每个宿主一个 QyinGlassFx 实例缓存梯度。
     */
    private fun drawQyinCoat(view: View, canvas: Canvas, plan: Plan, force: Boolean = false): Boolean {
        if (!force && plan.alpha < 0.8f) return false
        return drawQyinCoatRaw(view, canvas, plan.w, plan.h, plan.radius, plan.alpha)
    }

    /** dev-1371 §19.542：拆出的光感绘制体（返回是否已叠光感），供 drawQyinCoat 与添平面板纯色底共用。 */
    private fun drawQyinCoatRaw(view: View, canvas: Canvas, w: Int, h: Int, radius: Float, alpha: Float): Boolean {
        val ctx = view.context ?: return false
        val on = runCatching { GlassStyle.qyinOn(ctx) }.getOrDefault(false)
        if (!on) return false
        val clarity = runCatching { GlassStyle.qyinClarity(ctx) }.getOrDefault(0)
        val a = (clarity / 100f * 0.6f).coerceIn(0f, 0.8f) * alpha.coerceIn(0f, 1f)
        if (a <= 0.01f) return false
        if (w <= 2 || h <= 2) return false
        var drawn = false
        runCatching {
            coatRect.set(0f, 0f, w.toFloat(), h.toFloat())
            coatPath.reset()
            coatPath.addRoundRect(coatRect, radius, radius, Path.Direction.CW)
            val fx = synchronized(qyinFxByHost) {
                qyinFxByHost.getOrPut(view) { QyinGlassFx() }
            }
            val coatT0 = System.nanoTime()
            fx.drawCoat(canvas, coatRect, coatPath, a)
            if (qsEditMode) {
                val coatUs = (System.nanoTime() - coatT0) / 1_000L
                editCoatUsSum += coatUs
                if (coatUs > editCoatUsMax) editCoatUsMax = coatUs
            }
            qyinCoatCnt++
            drawn = true
        }
        return drawn
    }

    /**
     * dev-1112 §19.265：QS 磁贴/滑块在磨砂档的统一画法——
     * 中间取模糊快照（hostBlur 优先，其次已模糊的 GlassSnapshot.bitmap）铺满圆角区，
     * 叠同款 liveTint 染色，四周再叠 AGSL 只画边缘带（edgeOnly=true），与胶囊/通知卡磨砂层同风格。
     * 模糊帧不可用或绘制失败返回 false，由调用方回退现有整面 AGSL，保持原有兜底。
     */
    private fun drawFrostedFace(view: View, canvas: Canvas, plan: Plan, drawRim: Boolean = true): Boolean {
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
                    val wallOn = runCatching { GlassStyle.wallpaperSourceEnabled(view.context) }.getOrDefault(false)
                    val bm = if (wallOn) GlassSnapshot.bitmap?.takeIf {
                        GlassSnapshot.bitmapUsable() && it !== GlassSnapshot.sharp
                    } else null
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
        qsFrostedCnt.incrementAndGet()
        runCatching { GlassSnapshot.register(view) }
        lastMode = "磨砂心"
        // dev-1194 §19.348 修旧隐患：旧版中心模糊已画完后，若边缘 AGSL 失败返回 false，调用方会在
        // 已画好的模糊中心上再叠整面 AGSL 或原生白底，造成双模糊/白盖。现在只要中心成立就返回 true；
        // drawRim=false 用于滑块 before 只画中心（边缘统一留给 after，避免前后画两遍边）。
        if (!drawRim || !lensRimReady(view.context)) return true
        if (draw(view, canvas, plan, edgeOnly = true)) {
            lastMode = "磨砂"
            drawQyinCoat(view, canvas, plan)
        }
        return true
    }

    private fun lensRimReady(ctx: android.content.Context?): Boolean {
        if (ctx == null) return false
        return runCatching { GlassStyle.lensOn(ctx) && !GlassStyle.classicGlass(ctx) }.getOrDefault(false)
    }

    // ===================== dev-1194 §19.348：目标 B 系统实时模糊中心 =====================

    private fun bAdd(key: String) {
        bStat.getOrPut(key) { java.util.concurrent.atomic.LongAdder() }.increment()
    }

    private fun bSum(key: String): Long = bStat[key]?.sum() ?: 0L

    private fun bMiss(zone: String, code: String, host: View): Boolean {
        // dev-1202 §19.356：所有 B 模糊不画出口统一经 bMiss 注销该 host 已缓存的模糊 Drawable。
        parkBBlur(host)
        bLastMissCode = code
        bAdd("$zone.miss")
        bAdd("m:$zone:${code.substringBefore(":").take(8)}")
        val key = "$zone:$code"
        if (bLastMissKey != key) {
            bLastMissKey = key
            bLastMissInfo = "$key ${host.javaClass.simpleName} ${host.width}x${host.height}".take(96)
        }
        bLastMissAt = SystemClock.uptimeMillis()
        landRecordBBlur(zone, code, host, ok = false)
        return false
    }

    private fun rebuildBlurPath(d: Drawable) {
        runCatching { NativePanelBlur.rebuildPath(d) }
    }

    /**
     * dev-1202 §19.356：显式停用 BackgroundBlurDrawable——同时把 mAlpha 置 0 且 setVisible(false)。
     * 注意 AOSP 未重写 getAlpha()（属性 alpha 恒为 255），因此用 isVisible 判断是否已经处于停用态。
     */
    private fun parkBlurDrawable(d: Drawable?, edit: Boolean): Boolean {
        if (d == null) return false
        // dev-1331 §19.497：BackgroundBlurDrawable 已不可见时，首停已写入 alpha=0/setVisible(false)；
        // fling 中大量重复收空帧不再每帧触发 Drawable 属性写入。
        if (!d.isVisible) return false
        runCatching { d.alpha = 0 }
        runCatching { d.setVisible(false, false) }
        if (edit) bEditParkCnt.incrementAndGet() else bParkCnt.incrementAndGet()
        return true
    }

    private fun parkBBlur(host: View): Boolean {
        val cached = runCatching { bBlurCache[host] }.getOrNull() ?: return false
        return parkBlurDrawable(cached, edit = false)
    }

    /**
     * dev-1223 §19.377-1：玻璃拒绝（anc、撤、bstop）当帧同步停掉当前 host 的 B 模糊 Drawable，
     * 保证 AGSL 与中间模糊同一帧消失，不再出现「AGSL 没了、中间模糊还挂在屏」。
     */
    private fun bSyncPark(host: View, code: String) {
        val parked = parkBBlur(host)
        if (parked) {
            bSyncParkCnt.incrementAndGet()
            if (bSyncParkCnt.get() <= 8L) traceKey("同停 ${host.javaClass.simpleName} ${host.width}x${host.height} $code".take(120))
        }
    }

    /**
     * dev-1219 §19.373：收起/回桌面时主动停所有主 QS 磁贴/滑块的 B 模糊区。
     * 原来只靠磁贴自己 draw 时走 mainQsCollapseReason/bMiss 才 park；退回桌面 Flyme 只动面板/整窗 alpha/translation，
     * 磁贴不再 draw → blur 区留在 VRI mBlurRegionAggregator（B活区 总36 模36 原0 a222）在桌面残留模糊。
     * 这里在 View.setAlpha/setTranslationY 变化到收起阈值时立刻 park（只停系统模糊，不还背景、不改玻璃）。
     */
    private fun parkAllQsBBlur(reason: String) {
        var n = 0
        var orphan = 0
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Drawable, Boolean>())
        if (bBlurCache.isNotEmpty()) {
            val hosts = runCatching { bBlurCache.keys.toList() }.getOrNull() ?: emptyList()
            for (h in hosts) {
                if (qsDetailTargets.any { it === h } || isDetailGlassHost(h)) continue
                val d = runCatching { bBlurCache[h] }.getOrNull() ?: continue
                seen.add(d)
                if (parkBlurDrawable(d, edit = false)) n++
            }
        }
        // dev-1220 §19.374：bBlurCache 是 WeakHashMap；系统回收/重建 QS 磁贴后旧 host 被 GC，旧 Drawable 仍被
        // VRI mBlurRegionAggregator 强引用（失主），按缓存 park 不到 → 桌面仍残留模糊。改同时 park 全部模块自建
        // 模糊 Drawable（allModuleBlurDrawables 带同步锁），跳过上面已处理/详情及已不可见项。
        val all = synchronized(allModuleBlurDrawables) { allModuleBlurDrawables.keys.toList() }
        for (d in all) {
            if (!seen.add(d)) continue
            if (!d.isVisible) continue
            if (parkBlurDrawable(d, edit = false)) { n++; orphan++ }
        }
        if (n > 0) {
            bCollapseParkCnt.addAndGet(n.toLong())
            bCollapseParkInfo = "$reason ${n}块(失主${orphan})".take(60)
        }
    }

    private fun isQsCollapseWatch(v: View): Boolean {
        if (v === qsShadeRootCached || v === qsRootCached) return true
        val cn = v.javaClass.name
        if (!(cn.contains("QSPanel") || cn.contains("NotificationPanel") ||
                cn.contains("NotificationShadeWindow") || cn.contains("QSContainer"))) return false
        // 只认 QS 磁贴/滑块的祖先，避免误伤无关同名面板
        val t = qsTileTargets.firstOrNull { it.isAttachedToWindow }
            ?: qsSliderTargets.firstOrNull { it.isAttachedToWindow } ?: return false
        var p: Any? = t
        var d = 0
        while (p != null && d < 48) {
            if (p === v) return true
            p = (p as? View)?.parent
            d++
        }
        return false
    }

    /** dev-1242：记录退场 alpha 来源样本（最多 12 条、40ms 节流去重）。 */
    private fun probeFade(tag: String, txt: String) {
        val now = SystemClock.uptimeMillis()
        if (now - fadeProbeLastAt < 40L) return
        fadeProbeLastAt = now
        val item = "${now % 100000} $tag $txt".take(90)
        val olds = fadeProbeHist.split(" || ").filter { it.isNotBlank() && it.take(90) != item }
        fadeProbeHist = (olds + item).takeLast(12).joinToString(" || ")
    }

    private fun onQsCollapseWatch(v: View, newAlpha: Float?, newTy: Float?) {
        if (bBlurCache.isEmpty() && !moduleBlurSeen) return
        if (!isQsCollapseWatch(v)) return
        if (newAlpha != null && qsVisibleCached) {
            val cnF = v.javaClass.name
            if (newAlpha < 0.995f && (cnF.contains("Notification") || cnF.contains("Row") ||
                    cnF.contains("Shade") || cnF.contains("QS") || cnF.contains("Panel"))) {
                probeFade("vA", "${v.javaClass.simpleName.take(22)} a=${"%.2f".format(newAlpha)}")
            }
            // dev-1241：改为取该 View 到根链 alpha 乘积，不再用单一全局 prev 跨不同 View 比较（会被不同容器互相覆盖）。
            val chain = runCatching {
                var p: View? = v
                var acc = 1f
                var d = 0
                while (p != null && d < 32) { acc *= p.alpha; p = p.parent as? View; d++ }
                acc
            }.getOrDefault(1f)
            qsShadeViewAlpha = chain
            val age = SystemClock.uptimeMillis() - qsVisibleAt
            val shadeRootA = qsShadeRootCached?.takeIf { it.isAttachedToWindow }?.alpha ?: 1f
            if (chain > 0.995f || shadeRootA > 0.985f) {
                // 紧凑通知中心里隐藏的主 QS 容器 alpha 会为 0；整窗根仍稳定在屏时不能把退场值拉到 0。
                qsExitFadeAlpha = 1f
            } else if (qsVisibleAt > 0L && age > 450L && chain > 0.02f && shadeRootA < 0.985f) {
                qsExitFadeAlpha = minOf(qsExitFadeAlpha, chain)
            }
        }
        val sh = qsShadeRootCached?.takeIf { it.isAttachedToWindow }
        val qr = qsRootCached?.takeIf { it.isAttachedToWindow }
        val vCollapsed = if (newAlpha != null) newAlpha <= 0.05f
            else v.height > 0 && kotlin.math.abs(newTy ?: 0f) >= v.height * 0.18f
        val shCollapsed = sh != null && (
            if (v === sh && newAlpha != null) newAlpha <= 0.05f
            else if (v === sh && newTy != null) sh.height > 0 && kotlin.math.abs(newTy) >= sh.height * 0.18f
            else sh.alpha <= 0.05f || (sh.height > 0 && kotlin.math.abs(sh.translationY) >= sh.height * 0.18f)
        )
        val qrCollapsed = qr != null && sh != null && sh.alpha < 0.985f && (
            qr.alpha <= 0.05f || (qr.height > 0 && kotlin.math.abs(qr.translationY) >= qr.height * 0.18f)
        )
        if (vCollapsed || shCollapsed || qrCollapsed) {
            parkAllQsBBlur("收停@${v.javaClass.simpleName.take(16)}")
        }
    }

    /** dev-1219 §19.373：收起/回桌面主动停 B 模糊区的钩子——只读判断 + park，不改绘制视觉。 */
    private fun hookQsCollapsePark(): Int {
        val fn = Hooks.hookFn ?: return 0
        var n = 0
        val ft = Float::class.javaPrimitiveType!!
        runCatching {
            val alphaM = View::class.java.getDeclaredMethod("setAlpha", ft)
            fn(alphaM, { p ->
                val v = p.thisObject as? View ?: return@fn
                if (bBlurCache.isEmpty() && !moduleBlurSeen) return@fn
                val f = p.args?.getOrNull(0) as? Float ?: return@fn
                runCatching { onQsCollapseWatch(v, f, null) }
            }, null)
            n++
            val tyM = View::class.java.getDeclaredMethod("setTranslationY", ft)
            fn(tyM, { p ->
                val v = p.thisObject as? View ?: return@fn
                if (bBlurCache.isEmpty() && !moduleBlurSeen) return@fn
                val f = p.args?.getOrNull(0) as? Float ?: return@fn
                runCatching { onQsCollapseWatch(v, null, f) }
            }, null)
            n++
            // dev-1242：探测 NBV 的 setDrawableAlpha（若存在）；抓不到说明系统不走 setter 或根本没调。
            val nbv = nbvCls
            if (nbv != null) {
                val dm = nbv.declaredMethods.firstOrNull { it.name == "setDrawableAlpha" && it.parameterTypes.size == 1 }
                if (dm != null) {
                    fn(dm, { p ->
                        val a = (p.args?.getOrNull(0) as? Int) ?: return@fn
                        probeFade("nbvDA", "${p.thisObject?.javaClass?.simpleName?.take(22)}=$a")
                        // dev-1243 §19.400：直接跟随通知卡 NBV 写入的退场 alpha（dev-1242 实测塌缩时 125→54）。
                        val now = SystemClock.uptimeMillis()
                        val prevDa = lastNbvDa
                        lastNbvDa = a
                        if (qsVisibleCached && qsVisibleAt > 0L && now - qsVisibleAt > 450L) {
                            val f = (a / 255f).coerceIn(0f, 1f)
                            if (a >= 254) {
                                notifFadeAlpha = 1f
                                notifFadeAt = now
                            } else if (a >= 24 && a < prevDa && prevDa >= 80 && f < notifFadeAlpha) {
                                // dev-1244 §19.401：只接受从高位实际下降的退场值（125→54），忽略隐藏卡初始化写 0/小值。
                                notifFadeAlpha = f
                                notifFadeAt = now
                                if (f <= 0.5f) runCatching { parkAllQsBBlur("收停@nbvDA${"%.2f".format(f)}") }
                            }
                        }
                    }, null)
                    n++
                }
            }
        }
        return n
    }

    private fun registerModuleBlur(d: Drawable?) {
        if (d == null) return
        moduleBlurSeen = true
        synchronized(allModuleBlurDrawables) { allModuleBlurDrawables[d] = true }
    }

    /** dev-1202 §19.356：只在诊断导出 summary() 调用；只读反射 mBlurRegionAggregator 的有效模糊区清单。 */
    private fun blurAggregatorDiagText(): String {
        return runCatching {
            fun fieldOf(c0: Class<*>, name: String): java.lang.reflect.Field? {
                var c: Class<*>? = c0
                var guard = 0
                while (c != null && guard < 8) {
                    val f = runCatching { c!!.getDeclaredField(name) }.getOrNull()
                    if (f != null) return f
                    c = c.superclass
                    guard++
                }
                return null
            }
            val vris = ArrayList<Any>()
            fun addVri(v: View?) {
                if (v == null) return
                val vri = BlurSweep.viewRootImplOf(v) ?: return
                if (vris.none { it === vri }) vris.add(vri)
            }
            addVri(qsShadeRootCached)
            addVri(qsRootCached)
            runCatching { bBlurCache.keys.take(4).forEach { addVri(it) } }
            if (vris.isEmpty()) return " B活区[无VRI]"
            val parts = ArrayList<String>()
            var idx = 0
            for (vri in vris) {
                if (idx >= 2) break
                idx++
                val agg = fieldOf(vri.javaClass, "mBlurRegionAggregator")?.let {
                    it.isAccessible = true
                    runCatching { it.get(vri) }.getOrNull()
                }
                if (agg == null) {
                    parts.add("窗$idx:无agg")
                    continue
                }
                val arr = fieldOf(agg.javaClass, "mDrawables")?.let {
                    it.isAccessible = true
                    runCatching { it.get(agg) }.getOrNull()
                }
                if (arr == null) {
                    parts.add("窗$idx:无arr")
                    continue
                }
                val sizeM = arr.javaClass.getMethod("size")
                val atM = arr.javaClass.getMethod("valueAt", Int::class.javaPrimitiveType!!)
                val n = (sizeM.invoke(arr) as? Int) ?: 0
                var modN = 0
                var natN = 0
                val samples = ArrayList<String>(4)
                for (i in 0 until n) {
                    val d = runCatching { atM.invoke(arr, i) as? Drawable }.getOrNull() ?: continue
                    val isMod = synchronized(allModuleBlurDrawables) { allModuleBlurDrawables.containsKey(d) }
                    if (isMod) modN++ else natN++
                    if (samples.size < 4) {
                        val aFloat = fieldOf(d.javaClass, "mAlpha")?.let {
                            it.isAccessible = true
                            runCatching { it.getFloat(d) }.getOrNull()
                        } ?: -1f
                        val rPx = fieldOf(d.javaClass, "mBlurRadius")?.let {
                            it.isAccessible = true
                            runCatching { it.getInt(d) }.getOrNull()
                        } ?: -1
                        val r = d.bounds
                        samples.add(
                            "${if (isMod) "模" else "原"}a${(aFloat * 255f).toInt()}r${rPx} ${r.width()}x${r.height()}" +
                                (if (!d.isVisible) "隐" else "")
                        )
                    }
                }
                parts.add(
                    "窗$idx:总${n} 模${modN} 原${natN}" +
                        (if (samples.isNotEmpty()) " 样[${samples.joinToString(";")}]" else "")
                )
            }
            (" B活区[" + parts.joinToString("|") + "]").take(640)
        }.getOrElse { " B活区[err:${it.javaClass.simpleName.take(18)}]" }
    }

    private fun bStatText(): String {
        fun zone(z: String): String =
            "$z${bSum("$z.ok")}/${bSum("$z.miss")}/${bSum("$z.snap")}/${bSum("$z.full")}/${bSum("$z.fail")}"
        fun missTop(z: String): String {
            val codes = listOf("界裁", "收空", "a", "anc", "att", "show", "cool", "size", "hw", "create", "param", "draw")
            return codes.map { it to bSum("m:$z:$it") }.filter { it.second > 0 }
                .sortedByDescending { it.second }.take(3)
                .joinToString(" ") { "${it.first}${it.second}" }.ifBlank { "-" }
        }
        return " B分[成/失/快/全/败 ${zone("磁")};${zone("媒")};${zone("详")};${zone("滑")}]" +
            (if (bRimInfo.isNotBlank()) " B缘[$bRimInfo]" else "") +
            (if (nativeNotifBlurInfo.isNotBlank()) " 通糊[$nativeNotifBlurInfo]" else "") +
            (if (flymeBlurInfo.isNotBlank()) " 同源糊[$flymeBlurInfo]" else "") +
            " B停消区${bParkCnt.get()}/编停消区${bEditParkCnt.get()}/原糊关放行${bOrigBlurOffPass.get()}/收停${bCollapseParkCnt.get()}" +
            (if (bCollapseParkInfo.isNotBlank()) " 收停末[$bCollapseParkInfo]" else "") +
            " 收滚裁${storageClipCnt.get()}/空停${storageEmptyCnt.get()}/滚停${storageOverflowParkCnt.get()}" +
            "/快内${storageInsideFastCnt.get()}/快外${storageOutsideFastCnt.get()}/精${storageExactCnt.get()}" +
            "/跳${storageDrawSkipCnt.get()}/静跳${storageQuietSkipCnt.get()}" +
            (if (storageLastInfo.isNotBlank()) " 收滚末[${storageLastInfo.take(180)}]" else "") +
            (if (storageFallbackInfo.isNotBlank()) " 收原末[${storageFallbackInfo.take(180)}]" else "") +
            " 添平[直${addPanelFlatDrawCnt.get()}/组${addPanelFlatEditCnt.get()}/光${addPanelFlatBlurCnt.get()}" +
            "/底停${addPanelCoatPauseCnt.get()}/滚直${addPanelRollBareCnt.get()}/前滚${addPanelRollEarlyCnt.get()}" +
            "/滚扫跳${storageRollSweepSkipCnt.get()}/滚紧跳${storageRollTightSkipCnt.get()}/滚补扫${storageRollRescanKickCnt.get()}]" +
            (if (addPanelFlatInfo.isNotBlank()) " 平末[${addPanelFlatInfo.take(120)}]" else "") +
            " 编材测[无折${editMatNoRefrCnt.get()}/磁${editMatNoRefrTileCnt.get()}" +
            "/滑${editMatNoRefrSliderCnt.get()}/候${editMatNoRefrCandCnt.get()}" +
            "/候糊${editMatCandBlurCnt.get()}/败${editMatFailCnt.get()}]" +
            (if (editMatLastInfo.isNotBlank()) " 测末[${editMatLastInfo.take(100)}]" else "") +
            " 编平[合${editFlatCombinedCnt.get()}/回${editFlatFallbackCnt.get()}" +
            "/磁${editFlatTileCnt.get()}/滑${editFlatSliderCnt.get()}/候${editFlatCandCnt.get()}" +
            "/败${editFlatFailCnt.get()}/滚放${editFlatRollBypassCnt.get()}/远包${editFlatFarWrapCnt.get()}]" +
            (if (editFlatLastInfo.isNotBlank()) " 平末[${editFlatLastInfo.take(100)}]" else "") +
            " 停折[总${storageAgslPauseCnt.get()}/磁${storageAgslPauseTileCnt.get()}" +
            "/滑${storageAgslPauseSliderCnt.get()}/编${storageAgslPauseEditCnt.get()}" +
            "/恢${storageAgslResumeCnt.get()}]" +
            " 条刷[收${GlassSnapshot.stripReceivedFrameCount()}" +
            "/跳块${GlassSnapshot.stripNotifySkippedViewCount()}" +
            "/跳帧${GlassSnapshot.stripNotifySkippedFrameCount()}" +
            "/静帧${stripStaticCoalesceFrameCnt.get()}" +
            "/放帧${stripDynamicPassFrameCnt.get()}" +
            "/余${stripResidualPassViews.get()}" +
            "/持${GlassSnapshot.stripHeldFrameCount()}" +
            "/复${GlassSnapshot.stripHoldReleaseCount()}" +
            "/停推${stripCapturePausePushCnt}/停败${stripCapturePauseFailCnt}" +
            "/补${storageStripResumeCnt.get()}]" +
            (if (stripResidualPassInfo.isNotBlank()) " 余类[${stripResidualPassInfo}]" else "") +
            (if (stripResidualLastInfo.isNotBlank()) " 余链[${stripResidualLastInfo}]" else "") +
            (if (storageAgslPauseLast.isNotBlank()) " 停折末[${storageAgslPauseLast.take(120)}]" else "") +
            " 滚链[移${addRollScrollToCnt.get()}/偏跳${addRollOffsetSkipCnt.get()}" +
            "/刷跳${addRollInvSkipCnt.get()}×${addRollInvViewSum.get()}块" +
            "/park跳${addRollParkSkipCnt.get()}/补${addRollSettleCnt.get()}×${addRollKickViewSum.get()}块]" +
            " 同停${bSyncParkCnt.get()}/祖放${bAncPassCnt.get()}" +
            " B拒因[磁:${missTop("磁")} 滑:${missTop("滑")}]"
    }

    // dev-1196 §19.350：SystemUI 宿主方向以 Display rotation / Configuration / rootView 三者互证，
    // 不使用 App 进程可能缓存为竖屏的 Configuration。
    private fun hostRotation(view: View): Int? = runCatching {
        val ctx = view.context
        val dm = ctx.getSystemService(android.content.Context.DISPLAY_SERVICE)
            as? android.hardware.display.DisplayManager
        dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
    }.getOrNull()

    private fun isLandscapeHost(view: View, rot: Int?): Boolean {
        if (rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270) return true
        val ori = runCatching { view.resources.configuration.orientation }.getOrNull()
        if (ori == android.content.res.Configuration.ORIENTATION_LANDSCAPE) return true
        val root = view.rootView
        return root != null && root.width > 0 && root.height > 0 && root.width > root.height
    }

    private fun landAddEvent(now: Long, msg: String) {
        synchronized(landLock) {
            landEvents.addLast(LandEvent(now, msg.take(80)))
            while (landEvents.size > 10) landEvents.removeFirst()
        }
    }

    private fun isLandscapeGeometry(v: View): Boolean = runCatching {
        v.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE ||
            (v.rootView?.let { it.width > 0 && it.height > 0 && it.width > it.height } == true)
    }.getOrDefault(false)

    private fun landLocation(v: View): IntArray? = runCatching {
        IntArray(2).also { v.getLocationOnScreen(it) }
    }.getOrNull()

    private fun landBoxOf(v: View, loc: IntArray? = landLocation(v)): LandBox? {
        if (loc == null || v.width <= 0 || v.height <= 0) return null
        val p = v.parent as? View
        val pLoc = p?.let { landLocation(it) }
        return LandBox(
            v.javaClass.simpleName.take(24),
            resName(v).take(36),
            loc[0], loc[1], v.width, v.height, v.alpha,
            p?.javaClass?.simpleName?.take(20) ?: "-",
            p?.let { resName(it).take(30) } ?: "-",
            pLoc?.get(0) ?: Int.MIN_VALUE,
            pLoc?.get(1) ?: Int.MIN_VALUE
        )
    }

    private fun landBoxText(b: LandBox): String {
        val p = if (b.px == Int.MIN_VALUE) "" else " 父${b.parentCls}:${b.parentRes}@${b.px},${b.py}"
        return "${b.cls}:${b.res.ifBlank { "-" }} ${b.w}x${b.h}@${b.x},${b.y} a${"%.2f".format(b.alpha)}$p"
    }

    private fun isQsPaneNode(v: View): Boolean {
        val n = v.javaClass.name.lowercase()
        val r = resName(v).lowercase()
        return n.contains("mzqscontainer") || n.contains("mzqspanel") ||
            n.contains("quicksettingscontainer") || n.contains("quicksettingspanel") ||
            n.contains("pagedunifiedtilelayout") || n.contains("unifiedtilelayout") ||
            r == "qs_frame" || r.contains("quick_settings_container") ||
            r.contains("qs_container") || r.contains("qs_panel") || r.contains("qs_root")
    }

    private fun notifColumnScore(v: View): Int {
        val n = v.javaClass.name
        val r = resName(v).lowercase()
        return when {
            n.contains("NotificationBackgroundView") -> 3
            n.contains("ExpandableNotificationRow") -> 2
            n.contains("NotificationStackScrollLayout") || r.contains("notification_stack") -> 1
            else -> 0
        }
    }

    private fun isQsTouchChain(v: View): Boolean {
        var cur: View? = v
        repeat(7) {
            val c = cur ?: return@repeat
            val n = c.javaClass.name.lowercase()
            if (isQsTileNode(c) || isQsPaneNode(c) ||
                n.contains("unifiedtilelayout") || n.contains("pagedunifiedtilelayout")
            ) return true
            cur = c.parent as? View
        }
        return false
    }

    private fun landRegionOf(host: View, loc: IntArray?): Char {
        val width = runCatching { host.resources.displayMetrics.widthPixels }.getOrDefault(0)
        val b = landBoundary.takeIf { it in 1..width } ?: (width / 2).takeIf { width > 0 } ?: return '?'
        if (loc == null || host.width <= 0) return '?'
        val left = loc[0]
        val right = left + host.width
        return when {
            right <= b -> 'L'
            left >= b -> 'R'
            else -> 'X'
        }
    }

    private fun landRecordBBlur(zone: String, code: String, host: View, ok: Boolean) {
        if (zone != "磁" || !isLandscapeGeometry(host)) return
        val now = SystemClock.elapsedRealtime()
        val loc = landLocation(host)
        val region = landRegionOf(host, loc)
        if (ok) {
            when (region) {
                'L' -> landBOkL.incrementAndGet()
                'X' -> landBOkX.incrementAndGet()
                'R' -> landBOkR.incrementAndGet()
            }
        } else {
            when (region) {
                'L' -> landBMissL.incrementAndGet()
                'X' -> landBMissX.incrementAndGet()
                'R' -> landBMissR.incrementAndGet()
            }
        }
        if (now - landBEventAt < 180L) return
        landBEventAt = now
        val pos = if (loc != null && host.width > 0) {
            "${host.javaClass.simpleName.take(18)} ${host.width}x${host.height}@${loc[0]},${loc[1]}"
        } else {
            "${host.javaClass.simpleName.take(18)} ${host.width}x${host.height}"
        }
        val anc = if (ok) " 祖${"%.2f".format(runCatching { editAncestorAlpha(host) }.getOrDefault(1f))}" else ""
        val boundary = "$landBoundary${landBoundarySrc.ifBlank { "?" }}"
        val text = (if (ok) "成" else "拒:$code") + " $pos$anc 界$boundary"
        synchronized(landLock) {
            landBEvents.addLast(LandBEvent(now, ok, code.take(18), region, text.take(130)))
            while (landBEvents.size > 10) landBEvents.removeFirst()
        }
    }

    private fun resetLandSplitSession() {
        landBoundary = -1
        landBoundarySrc = ""
        landSplitSig = ""
        landSplitInfo = ""
        landSplitAt = 0L
        landSplitPeakInfo = ""
        landSplitPeakAt = 0L
        landSplitPeakScore = -1
        landBOkL.set(0); landBOkX.set(0); landBOkR.set(0)
        landBMissL.set(0); landBMissX.set(0); landBMissR.set(0)
        landBEventAt = 0L
        synchronized(landLock) { landBEvents.clear() }
    }

    /**
     * dev-1197 §19.351 / dev-1198 §19.352：只读记录横屏通知/QS 分栏边界与真实 QS 磁贴。
     * 不裁剪、不跳过 B 模糊；先区分“QS 视图真的布局到左栏”和“左通知玻璃透出旧模糊帧”。
     * dev-1198 不再把 qsTileTargets 宽匹配到的 880x159 宿主胶囊/通知行当作 QS。
     */
    private fun recordLandSplitProbe(seedTiles: Collection<View>? = null) {
        val root = qsShadeRootCached?.takeIf { it.isAttachedToWindow }
            ?: qsRootCached?.takeIf { it.isAttachedToWindow }
            ?: seedTiles?.firstOrNull { it.isAttachedToWindow }?.rootView
            ?: return
        if (!isLandscapeGeometry(root)) return
        val now = SystemClock.elapsedRealtime()
        if (now - landSplitAt < 500L) return
        landSplitAt = now

        val wScreen = root.resources.displayMetrics.widthPixels
        val hScreen = root.resources.displayMetrics.heightPixels
        val density = root.resources.displayMetrics.density
        val tileViews = LinkedHashSet<View>()
        seedTiles?.filterTo(tileViews) {
            it.isAttachedToWindow && it.isShown && isQsTileNode(it) &&
                it.width >= 80 && it.height >= 60 && visibleFraction(it) >= 0.08f
        }

        val notifs = ArrayList<Pair<LandBox, Int>>()
        val panes = ArrayList<Triple<LandBox, Int, Boolean>>()
        var divider: LandBox? = null
        val stack = ArrayDeque<Pair<View, Int>>()
        stack.addLast(root to 0)
        var nodes = 0
        while (stack.isNotEmpty() && nodes < 2800) {
            val (v, depth) = stack.removeLast()
            nodes++
            if (depth <= 48 && v.isAttachedToWindow && v.visibility == View.VISIBLE && v.isShown && v.alpha > 0.02f) {
                val loc = landLocation(v)
                if (loc != null && v.width > 0 && v.height > 0) {
                    val onScreen = loc[0] + v.width > 0 && loc[1] + v.height > 0 &&
                        loc[0] < wScreen && loc[1] < hScreen
                    if (onScreen) {
                        if (isQsTileNode(v) && v.width >= 80 && v.height >= 60 &&
                            visibleFraction(v) >= 0.08f && tileViews.size < 80
                        ) {
                            tileViews.add(v)
                        }
                        val nScore = notifColumnScore(v)
                        if (nScore > 0 && v.width >= wScreen * 0.20f && v.height >= 40 &&
                            v.width <= wScreen * 0.78f && notifs.size < 40
                        ) {
                            landBoxOf(v, loc)?.let { notifs.add(it to nScore) }
                        }
                        if (isQsPaneNode(v) && v.width >= wScreen * 0.22f &&
                            v.height >= hScreen * 0.30f && panes.size < 30
                        ) {
                            val rightSided = loc[0] >= wScreen * 0.22f &&
                                loc[0] <= wScreen * 0.78f && v.width <= wScreen * 0.76f
                            landBoxOf(v, loc)?.let { panes.add(Triple(it, depth, rightSided)) }
                        }
                        val rn = resName(v).lowercase()
                        val cn = v.javaClass.name.lowercase()
                        val dividerWidth = (10f * density).toInt().coerceAtLeast(6)
                        if (divider == null && v.width <= dividerWidth &&
                            v.height >= hScreen * 0.35f &&
                            loc[0] in (wScreen * 0.20f).toInt()..(wScreen * 0.80f).toInt() &&
                            (rn.contains("divider") || rn.contains("split") || cn.contains("divider"))
                        ) {
                            divider = landBoxOf(v, loc)
                        }
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) {
                        val c = v.getChildAt(i)
                        if (c is View) stack.addLast(c to depth + 1)
                    }
                }
            }
        }

        val tileBoxes = tileViews.mapNotNull { landBoxOf(it) }
            .filter { it.x + it.w > 0 && it.y + it.h > 0 && it.x < wScreen && it.y < hScreen }
        val strongNotif = notifs.filter { it.second >= 2 }
        val notifPool = strongNotif.ifEmpty { notifs }
        val notifBest = notifPool.maxByOrNull { it.first.x + it.first.w }?.first
        val notifRight = notifBest?.let { it.x + it.w } ?: -1
        val dividerX = divider?.let { it.x + it.w / 2 }
            ?.takeIf { it in (wScreen * 0.20f).toInt()..(wScreen * 0.80f).toInt() }
        val paneBest = panes.filter { it.third }.maxByOrNull { it.second }?.first
            ?: panes.maxByOrNull { it.second }?.first
        val paneLeft = paneBest?.x?.takeIf { it in (wScreen * 0.20f).toInt()..(wScreen * 0.82f).toInt() }
        val boundary = dividerX ?: paneLeft
            ?: notifRight.takeIf { it in (wScreen * 0.20f).toInt()..(wScreen * 0.82f).toInt() }
            ?: wScreen / 2
        val boundarySrc = when {
            dividerX != null -> "div"
            paneLeft != null -> "qs"
            notifRight > 0 -> "通"
            else -> "半"
        }
        landBoundary = boundary
        landBoundarySrc = boundarySrc

        val crossing = tileBoxes.filter {
            it.x < boundary - 8 && it.x + it.w > boundary + 8
        }.take(5)
        val leftOnlyCount = tileBoxes.count { it.x + it.w <= boundary }
        val sample = tileBoxes.take(6)

        val qsStateRoot = qsRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: qsShadeRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
        val qsStateBox = qsStateRoot?.let { landBoxOf(it) }
        val qsState = "展=${if (qsExpandedCached) 1 else 0}" +
            (if (qsStateBox != null) " 根[${landBoxText(qsStateBox).take(190)}]" else "")

        val score = tileBoxes.size * 10 + notifPool.size * 3 +
            (if (divider != null) 20 else 0) + (if (paneBest != null) 8 else 0) +
            (if (qsExpandedCached) 15 else 0) + crossing.size * 5
        val sig = "$boundarySrc$boundary|${paneBest?.cls ?: "-"}|${tileBoxes.size}|" +
            "${crossing.size}|$leftOnlyCount|${notifPool.size}|$qsExpandedCached"
        if (score > 0 && sig != landSplitSig) {
            landSplitSig = sig
            landAddEvent(now, "分栏 $boundary$boundarySrc 磁${tileBoxes.size} 穿${crossing.size} 左$leftOnlyCount")
        }

        val info = buildString {
            append("界=$boundary($boundarySrc) 通${notifPool.size}")
            if (notifBest != null) append("[${landBoxText(notifBest).take(170)}]")
            if (divider != null) append(" 分[${landBoxText(divider).take(120)}]")
            if (paneBest != null) append(" QS[${landBoxText(paneBest).take(210)}]")
            append(" ").append(qsState)
            append(" 磁${tileBoxes.size} 穿${crossing.size} 左$leftOnlyCount")
            if (crossing.isNotEmpty()) {
                append(" 穿样[")
                append(crossing.joinToString("；") { landBoxText(it).take(150) }.take(430))
                append("]")
            } else if (sample.isNotEmpty()) {
                append(" 样[")
                append(sample.joinToString("；") { landBoxText(it).take(120) }.take(430))
                append("]")
            }
        }.take(900)
        landSplitInfo = info
        landSplitAt = now
        // dev-1199：收起/转场后的零节点样本只更新“末”，不能覆盖展开期磁贴/边界峰值。
        if (score >= landSplitPeakScore || (score > 0 && landSplitPeakInfo.isBlank())) {
            landSplitPeakScore = score
            landSplitPeakInfo = info
            landSplitPeakAt = now
        }
    }

    /**
     * 横屏且当前选中的玻璃帧仍是竖屏方向时，旧壁纸坐标没有旋转映射，继续做 AGSL 位移会在
     * CLAMP 边缘拉出条纹。这里只拒绝该帧的 AGSL/快照采样；系统 BackgroundBlurDrawable 中心、
     * 原生背景和既有兜底不受本函数影响（它们在各自调用链上独立绘制）。
     */
    private fun evaluateLandFrame(
        view: View,
        rot: Int?,
        srcW: Int,
        srcH: Int,
        texScale: Float,
        baseOx: Int,
        baseOy: Int,
        radius: Float,
        clipTop: Int,
        clipBottom: Int,
        alpha: Float,
        loc: IntArray
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        val landscape = isLandscapeHost(view, rot)
        val dmW = runCatching { view.resources.displayMetrics.widthPixels }.getOrDefault(0)
        val dmH = runCatching { view.resources.displayMetrics.heightPixels }.getOrDefault(0)
        val root = view.rootView
        val key = "r${rot ?: "?"}/o${view.resources.configuration.orientation}/" +
            "dm${dmW}x$dmH/root${root?.width ?: 0}x${root?.height ?: 0}"
        if (key != landOrientKey) {
            if (landscape) resetLandSplitSession()
            landOrientKey = key
            landMismatchLoggedForKey = false
            landAddEvent(now, if (landscape) "进横 $key" else "退横 $key")
        }
        if (!landscape) return false

        landPlanCnt.incrementAndGet()
        landSeenAt = now
        val mismatch = srcH > srcW
        landLastMismatch = mismatch
        if (mismatch) {
            if (!landMismatchLoggedForKey) {
                landMismatchLoggedForKey = true
                landAddEvent(now, "竖帧转映射 ${srcW}x$srcH")
            }
        } else {
            landLastMismatch = false
        }

        if (now - landSampleAt >= 500L || landLastHost != key) {
            landSampleAt = now
            landLastHost = key
            landLastFrame = GlassSnapshot.selectedFrameDiag().take(170) +
                " 采${srcW}x$srcH@$baseOx,$baseOy s${"%.3f".format(texScale)}"
            view.getLocationOnScreen(loc)
            landLastView = "${view.javaClass.simpleName.take(28)} " +
                "${view.width}x${view.height}@${loc[0]},${loc[1]} " +
                "r${radius.toInt()} clip$clipTop/$clipBottom a${"%.2f".format(alpha)}"
        }
        // dev-1201 §19.355：横屏竖向壁纸帧不再让 buildPlan 返回 null（保留失配标记与诊断），
        // 改由 buildPlan 做横屏整屏到竖帧的等比映射采样，使横屏通知卡也画上折射边与光感。
        return false
    }

    private fun landSummary(): String {
        if (landSeenAt <= 0L && landEvents.isEmpty()) return ""
        val now = SystemClock.elapsedRealtime()
        val age = if (landSeenAt <= 0L) -1L else (now - landSeenAt).coerceAtLeast(0L)
        val history: String
        val bHist: String
        synchronized(landLock) {
            history = landEvents.toList().takeLast(8).joinToString(";") { e ->
                "${(now - e.at).coerceAtLeast(0L)}:${e.msg}"
            }
            bHist = landBEvents.toList().takeLast(7).joinToString("；") { e ->
                "${(now - e.at).coerceAtLeast(0L)}ms${if (e.ok) "成" else "拒"}${e.region} ${e.text}"
            }
        }
        val splitText = buildString {
            if (landSplitPeakInfo.isNotBlank()) {
                val peakAge = if (landSplitPeakAt <= 0L) -1L else (now - landSplitPeakAt).coerceAtLeast(0L)
                append("峰龄${peakAge}ms ").append(landSplitPeakInfo.take(720))
            }
            if (landSplitInfo.isNotBlank() && landSplitInfo != landSplitPeakInfo) {
                val lastAge = if (landSplitAt <= 0L) -1L else (now - landSplitAt).coerceAtLeast(0L)
                if (isNotEmpty()) append("；")
                append("末龄${lastAge}ms ").append(landSplitInfo.take(300))
            }
        }
        val bRegion = "成${landBOkL.get()}/${landBOkX.get()}/${landBOkR.get()}" +
            " 拒${landBMissL.get()}/${landBMissX.get()}/${landBMissR.get()}"
        return " 横屏冻=[龄${age}ms 绘${landPlanCnt.get()} 跳${landSkipCnt.get()}" +
            " 配${if (landLastMismatch) "不配" else "配"}" +
            (if (landLastHost.isNotBlank()) " $landLastHost" else "") +
            (if (landLastFrame.isNotBlank()) " 帧[${landLastFrame.take(220)}]" else "") +
            (if (landLastView.isNotBlank()) " 末[${landLastView.take(190)}]" else "") +
            (if (splitText.isNotBlank()) " 分栏[$splitText]" else "") +
            " B区[L/X/R $bRegion]" +
            " 界拒画${landBoundDrawReject.get()}/拒B${landBoundBReject.get()}" +
            "/拒包${landBoundWrapReject.get()}/拆包${landBoundUnwrap.get()}/裁B${landBClipCnt.get()}" +
            (if (landBLastSubmitInfo.isNotBlank()) " 界B交[$landBLastSubmitInfo]" else "") +
            " 编界裁${editBoundClipCnt.get()}/空${editBoundEmptyCnt.get()}" +
            " 收同撤${editWithdrawSyncCnt.get()}/残释${editResidualReleaseCnt.get()}" +
            "/主撤${mainQsWithdrawCnt.get()}${mainQsWithdrawDiagText()}/主不补${mainQsBRejectNoAgslCnt.get()}/编AGSL续${editAgslContinueCnt.get()}" +
            "/编blur裁${editBlurCoverOnlyCnt.get()}/横帧映${landFrameMapCnt.get()}" +
            (if (editWithdrawLast.isNotBlank()) " 收末[$editWithdrawLast]" else "") +
            (if (landFrameMapInfo.isNotBlank()) " 横帧映参[$landFrameMapInfo]" else "") +
            (if (bHist.isNotBlank()) " B史[$bHist]" else "") +
            (if (history.isNotBlank()) " 史[$history]" else "") + "]"
    }

    private fun clearBBlurCache() {
        runCatching { bBlurCache.values.toList().forEach { parkBlurDrawable(it, edit = false) } }
        bBlurCache.clear()
        bBlurStyleSig.clear()
        bBlurFailUntil.clear()
    }

    /** dev-1200 §19.354：横屏主 QS 玻璃左界 B。优先近期可靠的 div/qs 左沿，回退屏宽一半，不取通知右沿，不硬编码 1200。 */
    private fun landscapeQsLeftBound(v: View): Int {
        val rootW = runCatching { v.rootView?.width ?: 0 }.getOrDefault(0)
        val dmW = runCatching { v.resources.displayMetrics.widthPixels }.getOrDefault(0)
        val sw = maxOf(rootW, dmW).coerceAtLeast(2)
        val half = sw / 2
        val now = SystemClock.elapsedRealtime()
        if (now - glassBoundBAt < 150L && glassBoundBCache in 0..sw) return glassBoundBCache
        // dev-1297 §19.452：只有实测到系统分栏线（div）或 QS 面板左沿（qs）时才按分栏边界裁切；
        // 未找到分栏时不再用屏宽一半猜 B（Flyme 横屏通知中心为单列居中布局，猜一半会把左半屏 QS 磁贴
        // 和跨中线的磁贴整块裁掉，诊断 L成0、界B交[B1200 交[1200,126 ...] 磁]）。无分栏即不设左界。
        var b = 0
        val cand = landBoundary
        if ((landBoundarySrc == "div" || landBoundarySrc == "qs") &&
            now - landSplitAt in 0L..1200L &&
            cand >= (sw * 0.30f).toInt() && cand <= (sw * 0.70f).toInt()
        ) {
            b = cand
        }
        glassBoundBCache = b
        glassBoundBAt = now
        return b
    }

    private fun isMainQsBoundaryHost(v: View): Boolean {
        if (isDetailGlassHost(v)) return false
        return isInQs(v) || qsTileTargets.contains(v) || qsSliderTargets.contains(v)
    }

    private fun mainQsWrapAllowedLand(v: View): Boolean {
        if (!isLandscapeGeometry(v) || !isMainQsBoundaryHost(v)) return true
        return moduleVisibleLocalRect(v, null, enforceLandBoundary = true, minW = 4f, minH = 4f) != null
    }

    /** dev-1204 §19.358：仅模糊引擎自身创建/参数失败时才允许补快心快照兜底；淡出/不可见/收起/界裁等一律不补。 */
    private fun bMissAllowsSnapshot(code: String): Boolean =
        code == "cool" || code.startsWith("create") || code.startsWith("param")

    /**
     * dev-1200 §19.354：计算 View 本地坐标下的有效可见子矩形（0..w,0..h 内）。
     * 同时交 Canvas 实际裁剪、getGlobalVisibleRect、屏幕范围；enforceLandBoundary 时再交 x>=B。
     */
    private fun moduleVisibleLocalRect(
        v: View,
        canvas: Canvas?,
        enforceLandBoundary: Boolean,
        minW: Float = 12f,
        minH: Float = 12f
    ): android.graphics.RectF? {
        val w = v.width
        val h = v.height
        if (w <= 0 || h <= 0 || !v.isAttachedToWindow || v.visibility != View.VISIBLE) return null
        val out = android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat())
        if (canvas != null) {
            val cb = runCatching { canvas.clipBounds }.getOrNull() ?: return null
            if (cb.isEmpty) return null
            if (!out.intersect(cb.left.toFloat(), cb.top.toFloat(), cb.right.toFloat(), cb.bottom.toFloat())) return null
        }
        // dev-1322 §19.481：宿主大胶囊行是一行一窗的独立 overlay（HostBigMusicRow 等，窗顶≈126、
        // 行高 159，窗口 root 只报 236 高）。getGlobalVisibleRect / root 视口会把它裁成 110 高，
        // 而实际行内容与 AGSL 都能完整画到 285；这里对这几类宿主大胶囊行直接按整块本地矩形返回，
        // 不再走 gr/root 裁剪，避免系统模糊中心只画上部 110（诊断 界B交 交[760,126 880x110]）。
        val clsBig = v.javaClass.simpleName
        if (clsBig == "HostBigMusicRow" || clsBig == "HostBigMessageRow" ||
            clsBig == "HostBigCapsule" || clsBig == "CallCapsuleRow" || clsBig == "DownloadCapsuleRow"
        ) {
            if (out.width() < minW || out.height() < minH) return null
            return out
        }
        val loc = runCatching { IntArray(2).also { v.getLocationOnScreen(it) } }.getOrNull() ?: return null
        val gr = android.graphics.Rect()
        if (!runCatching { v.getGlobalVisibleRect(gr) }.getOrDefault(false) || gr.isEmpty) return null
        // dev-1319 §19.477：横屏大胶囊行窗是贴着屏幕顶部的独立小窗（root=2400x236，窗顶≈126），
        // rootView 的宽高是窗口自身尺寸，不是以屏幕原点起算的屏幕范围；旧代码把 rootH 当屏幕底边，
        // 行屏幕矩形 126..285 被 min(gr.bottom=285, rootH=236) 截成 236，本地可见高只剩 110，
        // 系统模糊中心只画到屏幕 y=236（诊断 界B交 交[760,126 880x110]），行底部 49px 露底色成一刀硬线。
        // 改为用 rootView 的真实屏幕矩形（getLocationOnScreen + 宽高）与显示范围求交后再裁 gr。
        val dm = v.resources.displayMetrics
        val dmW = dm.widthPixels.coerceAtLeast(1)
        val dmH = dm.heightPixels.coerceAtLeast(1)
        val rootView = v.rootView
        val rootW = runCatching { rootView?.width ?: 0 }.getOrDefault(0)
        val rootH = runCatching { rootView?.height ?: 0 }.getOrDefault(0)
        var scrL = 0
        var scrT = 0
        var scrR = dmW
        var scrB = dmH
        if (rootView != null && rootW > 0 && rootH > 0) {
            val rl = IntArray(2)
            if (runCatching { rootView.getLocationOnScreen(rl) }.isSuccess) {
                scrL = rl[0]
                scrT = rl[1]
                scrR = rl[0] + rootW
                scrB = rl[1] + rootH
            }
        }
        // dev-1319b：getGlobalVisibleRect 会被窗口 root 视口再裁一刀（大胶囊行窗 root=2400x236，
        // 行本身布局在 126..285 且允许画到 root 外），所以 gr 下边永远到 236。凡是 gr 某条边
        // 正好贴在 root 屏幕边界上而 View 自身屏幕矩形还更大，说明是窗口视口裁的不是被遮挡，
        // 该边改用 View 的原始屏幕边（raw），其余边仍取 gr 防父容器裁切/遮挡。
        val rawL = loc[0]
        val rawT = loc[1]
        val rawR = loc[0] + w
        val rawB = loc[1] + h
        val effL = if (gr.left <= scrL && rawL < gr.left) rawL else gr.left
        val effT = if (gr.top <= scrT && rawT < gr.top) rawT else gr.top
        val effR = if (gr.right >= scrR && rawR > gr.right) rawR else gr.right
        val effB = if (gr.bottom >= scrB && rawB > gr.bottom) rawB else gr.bottom
        // 只与显示范围求交，不再用 root 矩形当屏幕范围（行允许画到窗口 root 之外）
        val gLeft = maxOf(effL, 0)
        val gTop = maxOf(effT, 0)
        val gRight = minOf(effR, dmW)
        val gBottom = minOf(effB, dmH)
        if (gRight <= gLeft || gBottom <= gTop) return null
        if (!out.intersect(
                (gLeft - loc[0]).toFloat(), (gTop - loc[1]).toFloat(),
                (gRight - loc[0]).toFloat(), (gBottom - loc[1]).toFloat()
            )) return null
        // dev-1206 §19.360：整边小裁切吸附——父容器/取整导致的 ≤6px 整边缺口吸附回整边（滑块/卡片底部被切 1~2px）。
        // 只作用于「几乎整条边都可见」的边，真正的大裁切（横屏界线/覆盖板/编辑界线）不受影响；横屏界线在吸附之后强制执行。
        if (out.left <= 6f) out.left = 0f
        if (out.top <= 6f) out.top = 0f
        if (out.right >= w - 6f) out.right = w.toFloat()
        if (out.bottom >= h - 6f) out.bottom = h.toFloat()
        if (enforceLandBoundary && isLandscapeGeometry(v)) {
            val bLocal = (landscapeQsLeftBound(v) - loc[0]).toFloat()
            if (out.left < bLocal) out.left = bLocal
        }
        if (out.width() < minW || out.height() < minH) return null
        return out
    }

    /** dev-1329 §19.491：仅识别 QS 编辑页底部收纳/可添加组件的真实滚动容器。 */
    private fun isStorageScrollView(v: View?): Boolean {
        if (v == null) return false
        val rn = runCatching { resName(v).lowercase() }.getOrDefault("")
        val cn = v.javaClass.name.lowercase()
        return rn.contains("tile_edit_scroll_view") ||
            (cn.contains("scrollview") && rn.contains("tile_edit"))
    }

    private fun findStorageScrollView(v: View?): View? {
        var cur: View? = v
        var g = 0
        while (cur != null && g < 16) {
            if (isStorageScrollView(cur)) return cur
            cur = cur.parent as? View
            g++
        }
        return null
    }

    /**
     * dev-1330：稳定编辑/收纳滚动期间缓存 host→ScrollView 归属；缓存最多 1s，
     * 面板重新显示时 resetStandaloneSession 会主动清空，避免磁贴重父化后长期误命中。
     */
    private fun storageScrollViewOf(v: View?): View? {
        if (v == null) return null
        val now = SystemClock.uptimeMillis()
        if (now - storageOwnerCacheClearAt > 1000L) {
            storageOwnerCache.clear()
            storageOwnerCacheClearAt = now
        }
        val cached = storageOwnerCache[v]
        if (cached is View) {
            if (cached.isAttachedToWindow && isStorageDescendant(cached, v)) return cached
            storageOwnerCache.remove(v)
        } else if (cached === storageOwnerNone) {
            return null
        }
        val found = findStorageScrollView(v)
        storageOwnerCache[v] = found ?: storageOwnerNone
        return found
    }

    private fun isStorageDescendant(sv: View, host: View): Boolean {
        if (sv === host) return false
        var p: ViewParent? = host.parent
        var g = 0
        while (p != null && g < 18) {
            if (p === sv) return true
            p = p.parent
            g++
        }
        return false
    }

    /** 收纳容器当前在屏幕上的内容视口（计入 padding 与祖先/窗口裁剪）；不可见时返回 null。 */
    private fun storageContentScreenRect(sv: View): android.graphics.Rect? {
        if (!sv.isAttachedToWindow || sv.visibility != View.VISIBLE || !sv.isShown ||
            sv.alpha < 0.05f || sv.width <= 0 || sv.height <= 0
        ) {
            return null
        }
        val r = android.graphics.Rect()
        if (!runCatching { sv.getGlobalVisibleRect(r) }.getOrDefault(false) || r.isEmpty) return null
        if ((sv as? ViewGroup)?.clipToPadding == true) {
            val maxX = sv.width / 2
            val maxY = sv.height / 2
            r.left += sv.paddingLeft.coerceIn(0, maxX)
            r.top += sv.paddingTop.coerceIn(0, maxY)
            r.right -= sv.paddingRight.coerceIn(0, maxX)
            r.bottom -= sv.paddingBottom.coerceIn(0, maxY)
        }
        return r.takeIf { !it.isEmpty }
    }

    private fun storageViewportRectCached(sv: View, now: Long, force: Boolean = false): android.graphics.Rect? {
        if (!force && storageVpSv === sv && storageVpRect != null && now - storageVpAt < 16L) {
            return storageVpRect
        }
        val r = storageContentScreenRect(sv)
        storageVpSv = sv
        storageVpRect = r
        storageVpAt = now
        return r
    }

    private fun storageViewportLocalRect(
        host: View,
        sv: View,
        now: Long = SystemClock.uptimeMillis()
    ): android.graphics.RectF? {
        val sr = storageViewportRectCached(sv, now) ?: return null
        val loc = IntArray(2)
        if (runCatching { host.getLocationOnScreen(loc) }.isFailure) return null
        return android.graphics.RectF(
            (sr.left - loc[0]).toFloat(),
            (sr.top - loc[1]).toFloat(),
            (sr.right - loc[0]).toFloat(),
            (sr.bottom - loc[1]).toFloat()
        )
    }

    /**
     * dev-1330：只用 host 原始屏幕边与 ScrollView 视口做竖向上的廉价分类。
     * 返回 2=完全在外，0=完全在内，1=跨界/需精确 global+Canvas 求交。
     */
    private fun storageQuickRelation(host: View, sr: android.graphics.Rect?): Int {
        if (sr == null || !host.isAttachedToWindow || host.visibility != View.VISIBLE ||
            host.width <= 0 || host.height <= 0
        ) {
            return 2
        }
        val loc = IntArray(2)
        if (runCatching { host.getLocationOnScreen(loc) }.isFailure) return 2
        val top = loc[1]
        val bottom = top + host.height
        val eps = 2
        if (bottom <= sr.top + eps || top >= sr.bottom - eps) return 2
        if (top >= sr.top - eps && bottom <= sr.bottom + eps) return 0
        return 1
    }

    /** 完全离屏的重复绘制帧只做一次可见性切换/park，不进入完整 miss 字符串与记录链。 */
    private fun rejectStorageOutside(
        host: View,
        zone: String,
        now: Long,
        reason: String
    ): Boolean {
        storageEmptyCnt.incrementAndGet()
        storageOutsideFastCnt.incrementAndGet()
        bLastMissCode = "收空"
        bAdd("$zone.miss")
        bAdd("m:$zone:收空")
        val d = runCatching { bBlurCache[host] }.getOrNull()
        if (d != null && d.isVisible) {
            parkBlurDrawable(d, edit = false)
            storageOverflowParkCnt.incrementAndGet()
            if (now - storageLastInfoAt >= 200L) {
                storageLastInfoAt = now
                storageLastInfo = "$reason ${host.javaClass.simpleName.take(24)}"
            }
        }
        return false
    }

    /** dev-1377 §19.548：滚动未发生且 B 已 park 的离屏块，连父链几何和 miss 统计都跳过。 */
    private fun storageQuietFastReject(host: View): Boolean {
        val markedGen = storageOutsideQuietGen[host] ?: return false
        // dev-1392 §19.563：编辑页平涂统一期，曾标记离屏的候选磁贴重新进入绘制/录制时不得再短路回原底。
        if (EDIT_PAGE_FLAT_UNIFIED && (qsEditMode || standaloneWasShown)) {
            storageOutsideQuietGen.remove(host)
            editFlatRollBypassCnt.incrementAndGet()
            return false
        }
        if (markedGen != storageScrollGeneration) return false
        val blurVisible = runCatching { bBlurCache[host]?.isVisible == true }.getOrDefault(false)
        if (blurVisible) return false
        storageQuietSkipCnt.incrementAndGet()
        return true
    }

    /**
     * dev-1331 §19.497：drawMedia 最外层的收纳离屏短路。
     * 只处理廉价几何已确认完全在视口外的背景绘制；跨界/在内/动画变换仍走完整链路。
     * 返回 true 表示已按“交还原生 Drawable”处理，调用方直接结束模块玻璃流程。
     */
    private fun storageEarlyOutsideReject(host: View): Boolean {
        val sv = storageScrollViewOf(host) ?: return false
        val now = SystemClock.uptimeMillis()
        attachStorageScrollClipListener(sv)
        // dev-1392 §19.563：编辑页平涂统一期不对收纳后代判离屏回原底——离屏 RenderNode 录制也必须录到平涂，
        // 否则滚动进入视口时复放旧系统原底（滚动中候选磁贴退回系统）。仅编辑/独编面板活跃时放行。
        if (EDIT_PAGE_FLAT_UNIFIED && (qsEditMode || standaloneWasShown)) {
            storageOutsideQuietGen.remove(host)
            editFlatRollBypassCnt.incrementAndGet()
            return false
        }
        val sr = storageViewportRectCached(sv, now)
        if (storageQuickRelation(host, sr) != 2) {
            storageOutsideQuietGen.remove(host)
            return false
        }
        val blurVisible = runCatching { bBlurCache[host]?.isVisible == true }.getOrDefault(false)
        if (!blurVisible && storageOutsideQuietGen[host] == storageScrollGeneration) {
            storageQuietSkipCnt.incrementAndGet()
            return true
        }
        storageDrawSkipCnt.incrementAndGet()
        noteStorageOrigFallback(host, sv, sr, now, "快外")
        rejectStorageOutside(host, "磁", now, "收跳")
        if (runCatching { bBlurCache[host]?.isVisible }.getOrDefault(false) != true) {
            storageOutsideQuietGen[host] = storageScrollGeneration
        }
        return true
    }

    /** dev-1331 §19.497：收纳收空回退系统原底的最后几何样本，200ms 全局节流。 */
    private fun noteStorageOrigFallback(
        host: View,
        sv: View,
        sr: android.graphics.Rect?,
        now: Long,
        way: String
    ) {
        if (now - storageFallbackInfoAt < 200L) return
        storageFallbackInfoAt = now
        val loc = landLocation(host)
        val l = loc?.getOrNull(0) ?: 0
        val t = loc?.getOrNull(1) ?: 0
        val sy = runCatching { sv.scrollY }.getOrDefault(0)
        storageFallbackInfo = "$way ${host.javaClass.simpleName.take(24)} sy=$sy " +
            "host=[$l,$t ${host.width}x${host.height}] vp=${sr?.toShortString() ?: "隐"}"
    }

    /**
     * dev-1329 §19.491：收纳列表后代的有效绘制矩形。
     * 在普通 global/Canvas/屏幕裁剪与横屏界线之后，再与 tile_edit_scroll_view 视口求交。
     */
    private fun storageVisibleLocalRect(
        host: View,
        canvas: Canvas?,
        minW: Float = 4f,
        minH: Float = 4f,
        now: Long = SystemClock.uptimeMillis()
    ): android.graphics.RectF? {
        val sv = storageScrollViewOf(host) ?: return null
        attachStorageScrollClipListener(sv)
        val base = moduleVisibleLocalRect(
            host, canvas,
            enforceLandBoundary = isMainQsBoundaryHost(host),
            minW = 1f, minH = 1f
        ) ?: return null
        val vp = storageViewportLocalRect(host, sv, now) ?: return null
        if (!base.intersect(vp)) return null
        if (base.width() < minW || base.height() < minH) return null
        return base
    }

    private fun attachStorageScrollClipListener(sv: View) {
        lastStorageScrollSv = sv
        if (!storageScrollListeners.add(sv)) return
        runCatching {
            sv.viewTreeObserver.addOnScrollChangedListener {
                storageLastScrollAt = SystemClock.uptimeMillis()
                storageScrollGeneration++
                // dev-1374 §19.545：fling 中不逐帧扫描子树 park 模糊区，停稳 140ms 补一次。
                addRollParkSkipCnt.incrementAndGet()
                scheduleAddRollSettle(sv)
            }
        }
    }

    /** 快速滚动后已整体滑出收纳视口、且不再触发 draw 的 host，主动撤掉跨窗模糊区，避免 SF 残留方块。 */
    private fun parkStorageOverflowBBlur(sv: View, reason: String): Int {
        val t0 = System.nanoTime()
        val r = parkStorageOverflowBBlurImpl(sv, reason)
        val us = (System.nanoTime() - t0) / 1000L
        pdScrollParkN++
        pdScrollParkSumUs += us
        if (us > pdScrollParkMaxUs) pdScrollParkMaxUs = us
        return r
    }

    private fun parkStorageOverflowBBlurImpl(sv: View, reason: String): Int {
        if (!sv.isAttachedToWindow) return 0
        val now = SystemClock.uptimeMillis()
        storageVpAt = 0L
        val sr = storageViewportRectCached(sv, now, force = true)
        val hosts = runCatching { bBlurCache.keys.toList() }.getOrNull() ?: return 0
        var n = 0
        for (h in hosts) {
            if (!isStorageDescendant(sv, h)) continue
            if (storageQuickRelation(h, sr) != 2) continue
            val d = runCatching { bBlurCache[h] }.getOrNull() ?: continue
            if (d.isVisible && parkBlurDrawable(d, edit = false)) {
                n++
                storageOverflowParkCnt.incrementAndGet()
                if (now - storageLastInfoAt >= 200L) {
                    storageLastInfoAt = now
                    val sy = runCatching { sv.scrollY }.getOrDefault(0)
                    storageLastInfo = "$reason ${h.javaClass.simpleName} sy=$sy " +
                        "sr=${sr?.toShortString() ?: "隐"}"
                }
            }
        }
        return n
    }

    /**
     * dev-1205 §19.359：主 QS 磁贴/滑块「收起即停」判定。
     * dev-1206 §19.360 修正判据：只认整窗根（NotificationShadeWindowView）`qsShadeRootCached`。
     * dev-1205 用 `qsRootCached` 判定，而通知中心紧凑态/上下滑动时 `qsRootCached.alpha` 常为 0，
     * 实测误撤 20443 次（图五顶部 QS 磁贴只剩系统白样式、滑动时一闪回退系统样式）。
     * 现在：整窗根 alpha≤0.05 → 窗a；整窗根 |translationY|≥18%窗高 → 窗移；
     * `qsRootCached` 只在整窗根也已开始淡出（alpha<0.985）时作为补充信号（收a/收移），不再单独触发。
     */
    private fun mainQsCollapseReason(v: View): String? {
        val sh = qsShadeRootCached?.takeIf { it.isAttachedToWindow }
        if (sh != null && sh !== v) {
            if (sh.alpha <= 0.05f) return "窗a"
            val shh = sh.height
            if (shh > 0 && kotlin.math.abs(sh.translationY) >= shh * 0.18f) return "窗移"
        }
        val qr = qsRootCached?.takeIf { it.isAttachedToWindow && it !== v && it !== sh }
        if (qr != null && sh != null && sh.alpha < 0.985f) {
            if (qr.alpha <= 0.05f) return "收a"
            val rh = qr.height
            if (rh > 0 && kotlin.math.abs(qr.translationY) >= rh * 0.18f) return "收移"
        }
        return null
    }

    private fun noteMainQsWithdraw(code: String) {
        mainQsWithdrawCnt.incrementAndGet()
        mainQsWithdrawKindCnt.getOrPut(code) { java.util.concurrent.atomic.LongAdder() }.increment()
        mainQsWithdrawLast = code
    }

    private fun mainQsWithdrawDiagText(): String {
        val ks = mainQsWithdrawKindCnt.entries.joinToString("/") { "${it.key}${it.value.sum()}" }
        return if (ks.isBlank()) "" else "($ks)"
    }

    /** dev-1201 §19.355：组合层收起/退出判定（不以 qsEditMode 为前置，避免退出编辑后残留层仍画 AGSL）。 */
    private fun editCompositeWithdrawReason(v: View): String? {
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || !v.isShown) return "隐"
        if (editAncestorAlpha(v) <= 0.05f) return "祖a"
        val root = qsRootCached?.takeIf { it.isAttachedToWindow }
        if (root != null) {
            if (root.alpha <= 0.05f) return "收a"
            val rh = root.height.toFloat()
            if (rh > 0f && kotlin.math.abs(root.translationY) >= rh * 0.18f) return "收移"
        }
        if (qsVisibleCached && !qsExpandedCached && !isInEditContainerHost(v)) return "收态"
        if (!qsEditMode && SystemClock.uptimeMillis() - editModeLastTrueAt > 500L) return "退编"
        return null
    }

    /** 不在 draw() 内直接换背景，投递到主线程 16ms 后统一把仍处于收起/退出态的残留组合层拆回原底。 */
    private fun scheduleResidualEditRelease() {
        val now = SystemClock.uptimeMillis()
        if (editResidualCleanPostedAt != 0L && now - editResidualCleanPostedAt < 120L) return
        editResidualCleanPostedAt = now
        mainHandler.removeCallbacks(editResidualCleanRunnable)
        mainHandler.postDelayed(editResidualCleanRunnable, 16L)
    }

    /** dev-1200：编辑页按画布真实裁剪与缓存的上方前景覆盖板交集/覆盖带裁切，不新增全树扫描。 */
    private fun editVisibleLocalRect(v: View, canvas: Canvas): android.graphics.RectF? {
        val base = moduleVisibleLocalRect(v, canvas, enforceLandBoundary = false, minW = 8f, minH = 8f) ?: return null
        val now = SystemClock.uptimeMillis()
        val covers = editCoverSnap
        if (covers.isEmpty() || now - editCoverSnapAt > 1500L) return base
        val loc = runCatching { IntArray(2).also { v.getLocationOnScreen(it) } }.getOrNull() ?: return base
        for (layer in covers) {
            val cv = layer.view
            if (cv === v || !cv.isAttachedToWindow || cv.visibility != View.VISIBLE) continue
            if (isAncestorOf(cv, v) || isAncestorOf(v, cv) || !drawOrderAbove(v, cv)) continue
            val outLeft = (loc[0] + base.left).toInt()
            val outTop = (loc[1] + base.top).toInt()
            val outRight = (loc[0] + base.right).toInt()
            val outBottom = (loc[1] + base.bottom).toInt()
            val l = maxOf(outLeft, layer.rect.left)
            val t = maxOf(outTop, layer.rect.top)
            val r = minOf(outRight, layer.rect.right)
            val b = minOf(outBottom, layer.rect.bottom)
            if (r <= l || b <= t) continue
            val ow = r - l
            val oh = b - t
            val bw = outRight - outLeft
            val bh = outBottom - outTop
            if (ow >= bw * 0.8f) {
                if (t <= outTop + bh * 0.65f && b < outBottom) {
                    base.top = (b - loc[1]).toFloat()
                } else if (b >= outBottom - bh * 0.65f && t > outTop) {
                    base.bottom = (t - loc[1]).toFloat()
                }
            } else if (oh >= bh * 0.8f) {
                if (l <= outLeft + bw * 0.65f && r < outRight) {
                    base.left = (r - loc[0]).toFloat()
                } else if (r >= outRight - bw * 0.65f && l > outLeft) {
                    base.right = (l - loc[0]).toFloat()
                }
            }
            if (base.width() < 8f || base.height() < 8f) return null
        }
        return base
    }

    /** dev-1326 §19.488：在既有编辑扫描遍历中低成本收集收纳面板/上选区/分隔线候选，不另起全树扫描。 */
    private fun collectEditBoundaryCandidate(v: View, out: MutableList<EditBoundary>) {
        if (!qsEditMode || out.size >= 6) return
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || !v.isShown || v.alpha < 0.5f) return
        val w = v.width
        val h = v.height
        if (w <= 0 || h <= 0 || w < v.resources.displayMetrics.widthPixels * 0.55f) return
        val loc = IntArray(2)
        if (runCatching { v.getLocationOnScreen(loc) }.isFailure) return
        val sh = v.resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val top = loc[1]
        val bottom = top + h
        val cn = v.javaClass.simpleName.lowercase()
        val rn = runCatching { resName(v).lowercase() }.getOrDefault("")
        val s = "$cn $rn"
        val kids = (v as? ViewGroup)?.childCount ?: 0
        val listLike = cn.contains("recyclerview") || cn.contains("listview") ||
            cn.contains("gridview") || cn.contains("viewpager") ||
            s.contains("available") || s.contains("add_tile") || s.contains("all_tile") ||
            s.contains("tile_list") || s.contains("tile_grid") || s.contains("tile_container")
        val upperLike = s.contains("tile_layout") || s.contains("qs_panel") ||
            s.contains("edit_container") || s.contains("qscustomizer") ||
            s.contains("qs_customize") || s.contains("selected") || s.contains("current_tile")
        var kind = ""
        var y = top
        var score = 0
        when {
            h in 160..(sh * 0.78f).toInt() &&
                top in (sh * 0.26f).toInt()..(sh * 0.84f).toInt() &&
                (listLike || kids >= 6) -> {
                kind = "下列"
                y = top
                score = 6 + minOf(kids, 12) / 2 + if ((v as? ViewGroup)?.clipChildren == true) 1 else 0
                if (listLike) score += 3
            }
            h >= 180 && top <= (sh * 0.22f).toInt() &&
                bottom in (sh * 0.34f).toInt()..(sh * 0.72f).toInt() &&
                (upperLike || kids >= 4) -> {
                kind = "上底"
                y = bottom
                score = 5 + minOf(kids, 12) / 2 + if ((v as? ViewGroup)?.clipChildren == true) 1 else 0
                if (upperLike) score += 2
            }
            h in 1..18 && top in (sh * 0.34f).toInt()..(sh * 0.68f).toInt() &&
                w >= v.resources.displayMetrics.widthPixels * 0.55f &&
                (s.contains("divider") || s.contains("line") || s.contains("separator") ||
                    v.background != null) -> {
                kind = "线"
                y = top + h / 2
                score = 8
            }
        }
        if (kind.isBlank() || score <= 0) return
        val vg = v as? ViewGroup
        val desc = "${v.javaClass.simpleName}:${rn.ifBlank { "-" }} ${w}x${h}@${loc[0]},$top" +
            " c=$kids clip=${vg?.clipChildren}/${vg?.clipToPadding} bg=${bgDesc(v.background).take(24)}"
        if (out.none { it.ref.get() === v }) {
            out.add(EditBoundary(java.lang.ref.WeakReference(v), y, kind, score, desc.take(150)))
        }
    }

    private fun finishEditBoundaryCandidates(candidates: List<EditBoundary>) {
        val now = SystemClock.uptimeMillis()
        editBoundarySnap = candidates
            .filter { it.ref.get() != null }
            .sortedWith(compareByDescending<EditBoundary> { it.score }.thenBy { kotlin.math.abs(it.y - 1200) })
            .take(3)
        editBoundarySnapAt = now
        editBoundaryAt = now
        editBoundaryInfo = editBoundarySnap.joinToString("；") { b ->
            val liveY = liveEditBoundaryY(b) ?: b.y
            "${b.kind}@$liveY sc${b.score}[${b.desc.take(96)}]"
        }.take(420)
    }

    private fun liveEditBoundaryY(b: EditBoundary): Int? {
        val v = b.ref.get() ?: return null
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || !v.isShown || v.alpha < 0.2f) return null
        val loc = IntArray(2)
        if (runCatching { v.getLocationOnScreen(loc) }.isFailure) return null
        return when (b.kind) {
            "上底" -> loc[1] + v.height
            "收顶" -> loc[1] + if ((v as? ViewGroup)?.clipToPadding == true) v.paddingTop else 0
            else -> loc[1]
        }
    }

    /** dev-1327：只认 Flyme 编辑页真实滚动/收纳容器；找不到时才回退 dev-1326 启发式候选。 */
    private fun exactEditBoundary(): EditBoundary? {
        val sv = editPanelLowerRef?.get() ?: return null
        if (!qsEditMode || !sv.isAttachedToWindow || sv.visibility != View.VISIBLE ||
            !sv.isShown || sv.alpha < 0.2f || sv.width <= 0 || sv.height <= 0
        ) {
            return null
        }
        val loc = IntArray(2)
        if (runCatching { sv.getLocationOnScreen(loc) }.isFailure) return null
        val pad = if ((sv as? ViewGroup)?.clipToPadding == true) sv.paddingTop else 0
        val y = loc[1] + pad
        if (y <= 0) return null
        editPanelLowerY = y
        return EditBoundary(java.lang.ref.WeakReference(sv), y, "收顶", 100, editPanelInfo.take(150))
    }

    private fun primaryEditBoundary(): EditBoundary? {
        if (!qsEditMode) return null
        exactEditBoundary()?.let { return it }
        if (SystemClock.uptimeMillis() - editBoundarySnapAt > 2500L) return null
        return editBoundarySnap.maxByOrNull { it.score }
    }

    private fun collectEditPanelNode(v: View, out: MutableList<EditPanelNode>) {
        if (!qsEditMode || out.size >= 10) return
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || !v.isShown || v.alpha < 0.35f) return
        if (v.width <= 0 || v.height <= 0 || v.width < v.resources.displayMetrics.widthPixels * 0.45f) return
        val rn = runCatching { resName(v).lowercase() }.getOrDefault("")
        val cn = v.javaClass.simpleName.lowercase()
        val role = when {
            rn == "tile_edit_scroll_view" ||
                (cn.contains("scrollview") && (rn.contains("tile_edit") || rn.contains("edit_scroll"))) -> "收滚"
            rn == "tile_edit_container" || rn.contains("tile_edit_container") -> "收容"
            rn == "edit_container" -> "编底"
            rn == "mz_qs_customize" || rn == "qs_customize" -> "定制"
            else -> return
        }
        val loc = IntArray(2)
        if (runCatching { v.getLocationOnScreen(loc) }.isFailure) return
        val vg = v as? ViewGroup
        val desc = "$role ${v.javaClass.simpleName}:${rn.ifBlank { "-" }} " +
            "${v.width}x${v.height}@${loc[0]},${loc[1]}" +
            " c=${vg?.clipChildren}/${vg?.clipToPadding}" +
            " pad=${v.paddingTop}/${v.paddingBottom} sy=${v.scrollY}" +
            " ty=${v.translationY.toInt()} a=${"%.2f".format(v.alpha)} kids=${vg?.childCount ?: 0}"
        if (out.none { it.ref.get() === v }) {
            out.add(EditPanelNode(java.lang.ref.WeakReference(v), role, desc.take(220), role == "收滚"))
        }
    }

    private fun noteEditPanelScroll(sv: View, now: Long = SystemClock.uptimeMillis()) {
        val sy = sv.scrollY
        if (editPanelScrollY == Integer.MIN_VALUE) {
            editPanelScrollY = sy
            return
        }
        if (sy == editPanelScrollY) return
        if (now - editPanelScrollHistAt >= 90L) {
            val dt = if (editSessionStartAt <= 0L) 0L else now - editSessionStartAt
            val loc = IntArray(2)
            val y = if (runCatching { sv.getLocationOnScreen(loc) }.isSuccess) loc[1] else -1
            editPanelScrollHistory.addLast("+${dt}ms sy${editPanelScrollY}->$sy y=$y")
            while (editPanelScrollHistory.size > 10) editPanelScrollHistory.removeFirst()
            editPanelScrollHistAt = now
        }
        editPanelScrollY = sy
    }

    private fun finishEditPanelNodes(nodes: List<EditPanelNode>) {
        val alive = nodes.filter { it.ref.get() != null }
        if (alive.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        editPanelSnap = alive
        editPanelAt = now
        val lower = alive.firstOrNull { it.lowerScroll }
            ?: editPanelSnap.firstOrNull { it.lowerScroll }
        val sv = lower?.ref?.get()
        var upperText = ""
        if (sv != null) {
            editPanelLowerRef = java.lang.ref.WeakReference(sv)
            val loc = IntArray(2)
            if (runCatching { sv.getLocationOnScreen(loc) }.isSuccess) {
                val pad = if ((sv as? ViewGroup)?.clipToPadding == true) sv.paddingTop else 0
                val top = loc[1] + pad
                editPanelLowerY = top
                noteEditPanelScroll(sv, now)
                val parent = sv.parent as? ViewGroup
                if (parent != null) {
                    var bestBottom = -1
                    var bestDesc = ""
                    for (i in 0 until parent.childCount) {
                        val c = parent.getChildAt(i) ?: continue
                        if (c === sv || c.visibility != View.VISIBLE || c.alpha < 0.35f || c.width < sv.width * 0.4f) continue
                        val cl = IntArray(2)
                        if (runCatching { c.getLocationOnScreen(cl) }.isFailure) continue
                        val cb = cl[1] + c.height
                        if (cb <= top + 24 && cb > bestBottom) {
                            bestBottom = cb
                            bestDesc = "${c.javaClass.simpleName}:${resName(c).ifBlank { "-" }}" +
                                " ${c.width}x${c.height}@${cl[0]},${cl[1]}"
                        }
                    }
                    if (bestBottom > 0) upperText = " 上推=$bestBottom[$bestDesc]"
                }
            }
        }
        val roleOrder = compareBy<EditPanelNode> {
            when (it.role) {
                "收滚" -> 0
                "收容" -> 1
                "编底" -> 2
                else -> 3
            }
        }
        editPanelInfo = alive.sortedWith(roleOrder).joinToString("；") { it.desc }.take(620) + upperText
        if (sv != null && editPanelLowerY > 0) editPanelFrozenInfo = editPanelInfo
    }

    private fun editParentChain(v: View, depth: Int = 6): String {
        var cur: View? = v
        val sb = StringBuilder()
        var g = 0
        while (cur != null && g < depth) {
            val c = cur
            if (g > 0) sb.append('<')
            val loc = IntArray(2)
            val pos = if (runCatching { c.getLocationOnScreen(loc) }.isSuccess) {
                "${loc[0]},${loc[1]}"
            } else {
                "?"
            }
            sb.append(c.javaClass.simpleName).append(':').append(resName(c).ifBlank { "-" })
                .append('@').append(pos).append(' ').append(c.width).append('x').append(c.height)
            if (c is ViewGroup) {
                sb.append(" c").append(c.clipChildren).append('/').append(c.clipToPadding)
            }
            if (c.scrollY != 0) sb.append(" sy").append(c.scrollY)
            if (c.translationY != 0f) sb.append(" ty").append(c.translationY.toInt())
            if (c.alpha < 0.999f) sb.append(" a").append("%.2f".format(c.alpha))
            cur = c.parent as? View
            g++
        }
        return sb.toString().take(460)
    }

    private fun editBoundarySummaryText(): String {
        if (editBoundaryAt == 0L && editCrossCnt.get() == 0L) return ""
        val now = SystemClock.uptimeMillis()
        val age = if (editBoundaryAt <= 0L) -1L else (now - editBoundaryAt).coerceAtLeast(0L)
        val crossAge = if (editCrossAt <= 0L) -1L else (now - editCrossAt).coerceAtLeast(0L)
        return " 编界[龄${age}ms ${editBoundaryInfo.ifBlank { "无" }}" +
            " 采样${editBoundaryEvalCnt.get()} 越样${editCrossCnt.get()}" +
            "(顶${editCrossTopCnt.get()}/底${editCrossBottomCnt.get()})" +
            (if (crossAge >= 0) " 越龄${crossAge}ms" else "") + "]" +
            (if (editPanelFrozenInfo.isNotBlank()) " 编树[${editPanelFrozenInfo.take(620)}]" else "") +
            (if (editPanelScrollHistory.isNotEmpty()) {
                " 滚史[${editPanelScrollHistory.joinToString("；").take(360)}]"
            } else "") +
            (if (editCrossLast.isNotBlank()) " 越末[${editCrossLast.take(760)}]" else "") +
            (if (editCrossFrozen.isNotBlank()) " 越冻[${editCrossFrozen.take(900)}]" else "") +
            (if (editCrossHistory.isNotEmpty()) " 越史[${editCrossHistory.joinToString("；").take(420)}]" else "")
    }

    private fun standalonePanelDesc(sv: View, top: Int): String {
        val locX = IntArray(2).also { runCatching { sv.getLocationOnScreen(it) } }
        val vg = sv as? ViewGroup
        return "收滚 ${sv.javaClass.simpleName}:${resName(sv).ifBlank { "-" }} " +
            "${sv.width}x${sv.height}@${locX[0]},$top" +
            " c=${vg?.clipChildren}/${vg?.clipToPadding} pad=${sv.paddingTop}/${sv.paddingBottom}" +
            " sy=${sv.scrollY} ty=${sv.translationY.toInt()} a=${"%.2f".format(sv.alpha)}" +
            " kids=${vg?.childCount ?: 0} f=${(visibleFraction(sv) * 100).toInt()}%"
    }

    private fun resetStandaloneSession(now: Long) {
        standaloneShownAt = now
        standaloneLowerY = -1
        standaloneScrollY = Integer.MIN_VALUE
        standaloneSampleAt = 0L
        standaloneEvalCnt = 0L
        standaloneCrossCnt = 0L
        standaloneEscapedCnt = 0L
        standaloneLast = ""
        standaloneFrozen = ""
        standaloneScrollHistory.clear()
        standaloneScrollHistAt = 0L
        standaloneCrossHistory.clear()
        standaloneCrossHistAt = 0L
        standaloneCrossLastAt = 0L
        storageOwnerCache.clear()
        storageOwnerCacheClearAt = now
        storageVpSv = null
        storageVpRect = null
        storageVpAt = 0L
    }

    private fun rememberStandalonePanel(sv: View, source: String, now: Long) {
        if (!sv.isAttachedToWindow || sv.visibility != View.VISIBLE || !sv.isShown ||
            sv.alpha < 0.05f || sv.width < sv.resources.displayMetrics.widthPixels * 0.45f ||
            sv.height < 240
        ) {
            return
        }
        val loc = IntArray(2)
        if (runCatching { sv.getLocationOnScreen(loc) }.isFailure) return
        val top = loc[1] + if ((sv as? ViewGroup)?.clipToPadding == true) sv.paddingTop else 0
        if (top <= 0 || top >= sv.resources.displayMetrics.heightPixels - 120) return
        if (standalonePanelRef?.get() !== sv) {
            standalonePanelRef = java.lang.ref.WeakReference(sv)
            resetStandaloneSession(now)
        }
        standaloneAt = now
        standaloneLowerY = top
        standalonePanelInfo = "$source ${standalonePanelDesc(sv, top)}".take(300)
        standaloneFrozenInfo = standalonePanelInfo
        attachStorageScrollClipListener(sv)
        noteStandaloneScroll(sv, top, now)
    }

    private fun noteStandaloneScroll(sv: View, top: Int, now: Long) {
        val sy = sv.scrollY
        if (standaloneScrollY == Integer.MIN_VALUE) {
            standaloneScrollY = sy
            return
        }
        if (sy == standaloneScrollY) return
        if (now - standaloneScrollHistAt >= 70L) {
            val dt = if (standaloneShownAt <= 0L) 0L else now - standaloneShownAt
            standaloneScrollHistory.addLast("+${dt}ms sy${standaloneScrollY}->$sy y=$top")
            while (standaloneScrollHistory.size > 12) standaloneScrollHistory.removeFirst()
            standaloneScrollHistAt = now
        }
        standaloneScrollY = sy
    }

    private fun locateStandalonePanel(root: View?, now: Long): View? {
        val cached = standalonePanelRef?.get()
        if (cached != null && cached.isAttachedToWindow && cached.visibility == View.VISIBLE &&
            cached.isShown && cached.alpha >= 0.05f && cached.width > 0 && cached.height > 0
        ) {
            return cached
        }
        if (root == null || now - standaloneLocateAt < 500L) return null
        standaloneLocateAt = now
        val res = root.resources
        val id = runCatching {
            res.getIdentifier("tile_edit_scroll_view", "id", "com.android.systemui")
        }.getOrDefault(0).takeIf { it != 0 }
            ?: runCatching { res.getIdentifier("tile_edit_scroll_view", "id", "android") }.getOrDefault(0)
        val found = id?.let { runCatching { root.findViewById<View>(it) }.getOrNull() }
        if (found != null) rememberStandalonePanel(found, "id", now)
        return found
    }

    private fun sampleStandalonePanel(now: Long, root: View?) {
        if (qsEditMode) return
        if (now - standaloneSampleAt < 32L) return
        val sv = locateStandalonePanel(root, now) ?: return
        if (!sv.isAttachedToWindow || sv.visibility != View.VISIBLE || !sv.isShown ||
            sv.alpha < 0.05f || visibleFraction(sv) <= 0.02f
        ) {
            if (standaloneWasShown) {
                editEnterLog("独编隐")
                freezeSoloSessionSnapshot()
                requestEditGfxCapture("独编隐", "solo")
                onStoragePanelExitRefresh()
            }
            standaloneWasShown = false
            return
        }
        if (!standaloneWasShown) {
            // 严格编辑退出动画未完全结束前不把残留的 tile_edit_scroll_view 当成新的独编会话。
            if (now - editModeLastTrueAt < 500L) return
            standaloneWasShown = true
            resetStandaloneSession(now)
            clearSoloFrozenSnapshot()
            scheduleEditEnterKicks("独编面板")
        }
        standaloneSampleAt = now
        val loc = IntArray(2)
        if (runCatching { sv.getLocationOnScreen(loc) }.isFailure) return
        val top = loc[1] + if ((sv as? ViewGroup)?.clipToPadding == true) sv.paddingTop else 0
        if (top <= 0) return
        standaloneAt = now
        standaloneLowerY = top
        standalonePanelInfo = "sample ${standalonePanelDesc(sv, top)}".take(300)
        standaloneFrozenInfo = standalonePanelInfo
        noteStandaloneScroll(sv, top, now)
        // dev-1374 §19.545：独编面板采样在滚动窗口内同样不做 overflow park，停稳补。
        if (isStorageRollRecent(sv)) {
            addRollParkSkipCnt.incrementAndGet()
            scheduleAddRollSettle(sv)
        } else {
            runCatching { parkStorageOverflowBBlur(sv, "采") }
        }
        standaloneEvalCnt++

        val content = (sv as? ViewGroup)?.takeIf { it.childCount > 0 }?.getChildAt(0) ?: sv
        val queue = ArrayDeque<View>()
        queue.addLast(content)
        var nodes = 0
        var recorded = 0
        while (queue.isNotEmpty() && nodes < 520 && recorded < 2) {
            val v = queue.removeFirst()
            nodes++
            val cn = v.javaClass.simpleName.lowercase()
            val rn = runCatching { resName(v).lowercase() }.getOrDefault("")
            val tileLike = isQsTileNodeLower(cn, rn) || rn.contains("qs_square_tile")
            if (tileLike && v.width >= 80 && v.height >= 60 && editAncestorAlpha(v) > 0.05f) {
                val vl = IntArray(2)
                if (runCatching { v.getLocationOnScreen(vl) }.isSuccess) {
                    val vt = vl[1]
                    val vb = vt + v.height
                    val straddle = vt < top - 2 && vb > top + 2
                    val escapedAbove = vb <= top + 2 && vb > top - 420
                    val near = vb > top - 420 && vt < top + 24
                    val gr = android.graphics.Rect()
                    val hasGr = runCatching { v.getGlobalVisibleRect(gr) }.getOrDefault(false)
                    val globalOverflow = hasGr && gr.height() > 0 &&
                        (gr.bottom > top + 2 || (escapedAbove && gr.top < top - 2))
                    if (near && (straddle || (escapedAbove && globalOverflow))) {
                        val dir = if (straddle) "下列跨顶" else "越顶仍显"
                        standaloneCrossCnt++
                        if (escapedAbove && !straddle) standaloneEscapedCnt++
                        val dt = now - standaloneShownAt
                        if (now - standaloneCrossHistAt > 250L) {
                            standaloneCrossHistAt = now
                            standaloneCrossHistory.addLast(
                                "+${dt}ms $dir ${v.javaClass.simpleName} y=$vt..$vb 界=$top gr=${gr.top}..${gr.bottom}"
                            )
                            while (standaloneCrossHistory.size > 10) standaloneCrossHistory.removeFirst()
                        }
                        if (now - standaloneCrossLastAt >= 120L) {
                            standaloneCrossLastAt = now
                            val vg = v as? ViewGroup
                            standaloneLast = "$dir ${v.javaClass.simpleName}:${rn.ifBlank { "-" }} " +
                                "${v.width}x${v.height}@${vl[0]},$vt 界=收顶@$top" +
                                " gr=${if (hasGr) "${gr.width()}x${gr.height()}@${gr.left},${gr.top}" else "无"}" +
                                " clip=${vg?.clipChildren}/${vg?.clipToPadding}" +
                                " sy=${sv.scrollY} a=${"%.2f".format(editAncestorAlpha(v))}" +
                                " 窗糊=${if (addPanelBlurOn) 1 else 0}" +
                                " Bd=${bBlurCache[v]?.let { "${it.javaClass.simpleName}:a${it.alpha}/v${it.isVisible}" } ?: "-"}" +
                                " 链=${editParentChain(v)}"
                            if (standaloneFrozen.isBlank() && hasGr && gr.height() > 0) {
                                standaloneFrozen = standaloneLast.take(900)
                            }
                        }
                        recorded++
                    }
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until minOf(v.childCount, 48)) {
                    v.getChildAt(i)?.let { queue.addLast(it) }
                }
            }
        }
    }

    private fun standaloneEditSummaryText(): String {
        if (qsEditMode) return ""
        if (standaloneAt == 0L && standaloneCrossCnt == 0L &&
            soloFrozenPerfText.isBlank() && soloFrozenFrameText.isBlank()
        ) return ""
        val now = SystemClock.uptimeMillis()
        val age = if (standaloneAt <= 0L) -1L else (now - standaloneAt).coerceAtLeast(0L)
        val frame = if (standaloneWasShown) editFrameSummaryText() else soloFrozenFrameText
        val perf = if (standaloneWasShown) editPerfDeltaText() else soloFrozenPerfText
        val perfSolo = perf.replaceFirst("进耗[", "独耗[")
        val gfxRaw = if (standaloneWasShown) editGfxInfo.get() else soloFrozenGfx
        val gfx = gfxRaw.takeIf { it.isNotBlank() }?.let { " gfx[$it]" } ?: ""
        val hist = if (standaloneWasShown) editHistText() else soloFrozenHistText
        val kick = if (standaloneWasShown) {
            "补${editEnterKickCnt.get()}/包${editEnterWrapCnt.get()}/玻${editEnterGlassCnt.get()}"
        } else {
            soloFrozenKickText
        }
        return " 独编[龄${age}ms 显$standaloneWasShown 界=$standaloneLowerY" +
            " 采样$standaloneEvalCnt 越$standaloneCrossCnt/逃$standaloneEscapedCnt]" +
            (if (frame.isNotBlank() || gfx.isNotBlank() || perfSolo.isNotBlank()) {
                " 独史[$kick$frame$gfx$hist]$perfSolo"
            } else "") +
            (if (standaloneFrozenInfo.isNotBlank()) " 编树[$standaloneFrozenInfo]" else "") +
            (if (standaloneScrollHistory.isNotEmpty()) {
                " 滚史[${standaloneScrollHistory.joinToString("；").take(360)}]"
            } else "") +
            (if (standaloneLast.isNotBlank()) " 越末[${standaloneLast.take(760)}]" else "") +
            (if (standaloneFrozen.isNotBlank()) " 越冻[${standaloneFrozen.take(900)}]" else "") +
            (if (standaloneCrossHistory.isNotEmpty()) {
                " 越史[${standaloneCrossHistory.joinToString("；").take(420)}]"
            } else "")
    }

    /** dev-1326：编辑磁贴背景每帧绘制时只读判断是否跨过收纳面板界线；不做裁切、park 或换底。 */
    private fun probeEditBoundaryCross(v: View, canvas: android.graphics.Canvas?) {
        if (!qsEditMode) return
        val now = SystemClock.uptimeMillis()
        if (now - editBoundaryDrawThrottleAt < 32L) return
        editBoundaryDrawThrottleAt = now
        val b = primaryEditBoundary() ?: return
        val by = liveEditBoundaryY(b) ?: b.y
        if (by <= 0) return
        val boundaryView = b.ref.get()
        if (b.kind == "收顶" && boundaryView != null) noteEditPanelScroll(boundaryView, now)
        editBoundaryEvalCnt.incrementAndGet()
        val loc = IntArray(2)
        if (runCatching { v.getLocationOnScreen(loc) }.isFailure) return
        val top = loc[1]
        val bottom = top + v.height
        if (top >= by - 2 || bottom <= by + 2) return

        val insideLower = boundaryView != null && isAncestorOf(boundaryView, v)
        val dir = when {
            b.kind == "收顶" && insideLower && top < by -> "下列出顶"
            b.kind == "收顶" && !insideLower && bottom > by -> "上区出底"
            insideLower && top < by -> "下列出顶"
            top < by && bottom > by -> "上区出底"
            else -> "跨线"
        }
        editCrossCnt.incrementAndGet()
        if (dir.contains("顶")) editCrossTopCnt.incrementAndGet() else editCrossBottomCnt.incrementAndGet()

        val sessionDt = if (editSessionStartAt <= 0L) 0L else now - editSessionStartAt
        if (now - editCrossHistAt > 350L) {
            editCrossHistAt = now
            editCrossHistory.addLast("+${sessionDt}ms $dir ${v.javaClass.simpleName} y=$top..$bottom 界$by")
            while (editCrossHistory.size > 10) editCrossHistory.removeFirst()
        }
        if (now - editCrossAt < 220L) return
        editCrossAt = now

        val gr = android.graphics.Rect()
        val hasGr = runCatching { v.getGlobalVisibleRect(gr) }.getOrDefault(false)
        val cb = runCatching { canvas?.clipBounds }.getOrNull()
        val cm = runCatching { canvas?.matrix?.toString() }.getOrNull()
        val p = v.parent as? View
        val pg = p as? ViewGroup
        val mask = editMaskReasonByView[v]
            ?: if ((v.background as? EditAgslOverBlurDrawable)?.forceHidden == true) "强隐" else "-"
        val bd = bBlurCache[v]
        editCrossLast = "$dir ${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
            "${v.width}x${v.height}@${loc[0]},$top 界=${b.kind}@$by" +
            " gr=${if (hasGr) "${gr.width()}x${gr.height()}@${gr.left},${gr.top}" else "无"}" +
            " cb=${cb?.let { "${it.width()}x${it.height()}@${it.left},${it.top}" } ?: "-"}" +
            " cm=${cm ?: "-"}" +
            " 父=${p?.javaClass?.simpleName ?: "-"}:${p?.let { resName(it).ifBlank { "-" } } ?: "-"}" +
            " clip=${(v as? ViewGroup)?.clipChildren}/${(v as? ViewGroup)?.clipToPadding}" +
            "/${pg?.clipChildren}/${pg?.clipToPadding}" +
            " sy=${boundaryView?.scrollY ?: editScrollY(v)} ty=${v.translationY.toInt()}" +
            " a=${"%.2f".format(editAncestorAlpha(v))}" +
            " 窗糊=${if (addPanelBlurOn) 1 else 0}" +
            " Bd=${bd?.let { "${it.javaClass.simpleName}:a${it.alpha}/v${it.isVisible}" } ?: "-"}" +
            " 遮=$mask bg=${bgDesc(v.background).take(28)}" +
            " 链=${editParentChain(v)}"
        val frozenOk = if (b.kind == "收顶") {
            hasGr && gr.height() > 0
        } else {
            hasGr && gr.width() >= v.width * 0.35f && gr.height() >= v.height * 0.35f
        }
        if (editCrossFrozen.isBlank() && frozenOk) {
            editCrossFrozen = editCrossLast.take(900)
        }
    }

    /**
     * 目标 B 磨砂中心：系统实时 BackgroundBlurDrawable（radiusDp + liveTint + 磁贴圆角）。
     * 不设为 View.background，由调用方在自己的绘制阶段直接 draw，层级与回退完全可控。
     * 返回 true 表示系统模糊中心已画出（之后只允许叠 edgeOnly 边缘，绝不再画第二份中心）。
     */
    /** dev-1239 §19.396：用通知卡同款 MzBlurUtils 调用模板给 QS 宿主创建 Flyme 系统模糊 Drawable。 */
    private fun obtainFlymeBlurDrawable(host: View): Drawable? {
        val m = mzBlurMethod ?: return null
        val tpl = mzBlurTemplate ?: return null
        val args = arrayOfNulls<Any?>(tpl.size)
        for (i in 0 until tpl.size) args[i] = if (i == 0) host else tpl[i]
        val oldBg = host.background
        var made: Drawable? = null
        inMzBlurCreate = true
        tileBgSelf.add(host)
        try {
            var invokeErr = ""
            val ret = runCatching { m.invoke(null, *args) }.getOrElse {
                invokeErr = "${it.cause?.javaClass?.simpleName ?: it.javaClass.simpleName}:${(it.cause?.message ?: it.message ?: "").take(28)}"
                null
            }
            if (ret is Drawable) made = ret
            if (made == null) {
                val nb = host.background
                if (nb != null && nb !== oldBg && nb !is MediaGlassDrawable) made = nb
            }
            if (made != null) flymeBlurDrawables[made] = true
            flymeBlurInfo = if (made != null) "同源=${made.javaClass.simpleName} 参=${tpl.size}"
            else "失败 参=${tpl.size} ${invokeErr}"
        } finally {
            runCatching {
                if (host.background !== oldBg) host.background = oldBg
            }
            tileBgSelf.remove(host)
            inMzBlurCreate = false
        }
        if (made != null) Hooks.log("$TAG: flyme blur created ${made.javaClass.name} for ${host.javaClass.simpleName}")
        return made
    }

    private fun styleFlymeBlur(d: Drawable, radiusPx: Int, color: Int, cornerPx: Float): String {
        val cls = d.javaClass
        fun setI(name: String, v: Int): String {
            val m = runCatching {
                generateSequence<Class<*>>(cls) { it.superclass }.take(6)
                    .mapNotNull { c -> c.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType } }
                    .firstOrNull()
            }.getOrNull() ?: return "缺$name"
            return runCatching { m.isAccessible = true; m.invoke(d, v); "ok" }.getOrElse { "败$name" }
        }
        fun setF(name: String, v: Float): String {
            val m = runCatching {
                generateSequence<Class<*>>(cls) { it.superclass }.take(6)
                    .mapNotNull { c -> c.declaredMethods.firstOrNull { it.name == name && it.parameterCount == 1 && it.parameterTypes[0] == Float::class.javaPrimitiveType } }
                    .firstOrNull()
            }.getOrNull() ?: return "缺$name"
            return runCatching { m.isAccessible = true; m.invoke(d, v); "ok" }.getOrElse { "败$name" }
        }
        val r = setI("setBlurRadius", radiusPx.coerceAtLeast(1))
        val c = setI("setColor", color)
        val k = setF("setCornerRadius", cornerPx.coerceAtLeast(0f))
        val k4 = runCatching { NativePanelBlur.setCornerRadii(d, cornerPx, cornerPx, cornerPx, cornerPx) }.getOrDefault(false)
        return "r$r c$c 角$k${if (k4) "4" else ""}".take(40)
    }

    /** dev-1238 §19.395：读取通知卡 NBV.mBackground 原生模糊 Drawable 的实际半径（px/原生单位）。 */
    private fun probeNativeNotifBlurRadius(force: Boolean = false): Int {
        val now = SystemClock.uptimeMillis()
        if (!force && now - nativeNotifBlurProbeAt < 500L) return nativeNotifBlurRadius
        nativeNotifBlurProbeAt = now
        val views = runCatching {
            synchronized(observedNotifBackgrounds) { observedNotifBackgrounds.toList() }
        }.getOrDefault(emptyList())
        for (v in views) {
            if (!v.isAttachedToWindow) continue
            val d = runCatching { fNbvBg?.get(v) as? Drawable }.getOrNull() ?: v.background
            if (d == null || d is MediaGlassDrawable) continue
            var radius = 0
            var color = 0
            var hasColor = false
            var c: Class<*>? = d.javaClass
            var g = 0
            while (c != null && c != Any::class.java && g < 6) {
                for (f in c.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    val n = f.name.lowercase()
                    if (f.type == Int::class.javaPrimitiveType) {
                        if (n.contains("radius") && !n.contains("corner")) {
                            runCatching {
                                f.isAccessible = true
                                val rv = f.getInt(d)
                                if (rv > 0) radius = rv
                            }
                        } else if (!hasColor && (n.contains("color") || n == "mtint")) {
                            runCatching {
                                f.isAccessible = true
                                color = f.getInt(d)
                                hasColor = true
                            }
                        }
                    }
                }
                c = c.superclass
                g++
            }
            if (radius <= 0) {
                runCatching {
                    val m = d.javaClass.methods.firstOrNull {
                        (it.name == "getBlurRadius" || it.name == "getRadius") && it.parameterCount == 0
                    }
                    val rv = (m?.invoke(d) as? Int) ?: 0
                    if (rv > 0) radius = rv
                }
            }
            if (radius > 0) {
                nativeNotifBlurRadius = radius
                nativeNotifBlurInfo = "${d.javaClass.simpleName} r=${radius} c=#${Integer.toHexString(color)}"
                return radius
            }
        }
        return nativeNotifBlurRadius
    }

    private fun drawBNativeBlurCenter(
        host: View,
        canvas: Canvas,
        cornerPx: Float,
        tint: Int,
        alpha: Float,
        minW: Int = 4,
        minH: Int = 4,
        checkShown: Boolean = true,
        zone: String = "磁"
    ): Boolean {
        val t0 = System.nanoTime()
        val r = drawBNativeBlurCenterImpl(host, canvas, cornerPx, tint, alpha, minW, minH, checkShown, zone)
        val us = (System.nanoTime() - t0) / 1000L
        pdBBlurN++
        pdBBlurSumUs += us
        if (us > pdBBlurMaxUs) pdBBlurMaxUs = us
        return r
    }

    private fun drawBNativeBlurCenterImpl(
        host: View,
        canvas: Canvas,
        cornerPx: Float,
        tint: Int,
        alpha: Float,
        minW: Int = 4,
        minH: Int = 4,
        checkShown: Boolean = true,
        zone: String = "磁"
    ): Boolean {
        val a = alpha.coerceIn(0f, 1f)
        if (a < 0.004f) return bMiss(zone, "a", host)
        if (!canvas.isHardwareAccelerated) return bMiss(zone, "hw", host)
        val w = host.width
        val h = host.height
        if (w < minW || h < minH) return bMiss(zone, "size", host)
        if (!host.isAttachedToWindow || host.visibility != View.VISIBLE || host.alpha <= 0.01f)
            return bMiss(zone, "att", host)
        if (checkShown && (!host.isShown || !parentVisible(host))) return bMiss(zone, "show", host)
        // dev-1226 §19.380：撤销 dev-1224/1225 按 lastPanelSurfAlpha<0.5 判「窗收」的门槛。
        // 实测 Flyme 展开阶段也会把 notification_panel 的 Surface alpha 设成 0.45 且之后不再 setAlpha(1.0)，
        // 按该值判收起会把整个展开期误判为「窗收」（dev-1225：磁:窗收4035、滑:窗收250，系统模糊全停）。
        // 收起防残留改由既有 parkAllQsBBlur（View alpha≤0.05 / 窗口 setAlpha<0.5 / enforceQsState 不可见分支「收隐」）兜底，
        // 动画期主 QS 继续正常下发系统模糊与 AGSL。
        // 保留非主 QS（媒/详/编辑）的祖先 alpha 0 停画口径：防淡出/收起分支留下模糊影子。
        val aa = editAncestorAlpha(host)
        val mainQsZone = zone == "磁" || zone == "滑"
        val editOwnedHost = qsEditMode && addPanelSaved.containsKey(host)
        if (aa <= 0.05f) {
            bAncBlockerInfo = editAncestorBlockerInfo(host)
            if (mainQsZone && !editOwnedHost) {
                bAncPassCnt.incrementAndGet()
            } else {
                bSyncPark(host, "anc")
                return bMiss(zone, "anc", host)
            }
        }
        val now = SystemClock.uptimeMillis()
        // dev-1200：非详情目标先按有效可见子矩形与横屏左界 B 限制模糊 bounds，界外直接不建/不交模糊。
        // dev-1329 §19.491：收纳 ScrollView 内的主 QS 磁贴/滑块不能走竖屏整块快路径，必须与滚动视口求交。
        // dev-1330 §19.493：完全在内/外先用廉价屏幕几何分流，仅跨界帧做完整 global+Canvas 求交。
        val storageSv = if (mainQsZone) storageScrollViewOf(host) else null
        if (storageSv != null) attachStorageScrollClipListener(storageSv)
        val storageSr = if (storageSv != null) storageViewportRectCached(storageSv, now) else null
        val storageRel = if (storageSv != null) storageQuickRelation(host, storageSr) else 1
        val clipRect = when {
            zone == "详" -> {
                android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat())
            }
            storageSv != null && storageRel == 2 -> {
                return rejectStorageOutside(host, zone, now, "收空")
            }
            storageSv != null && storageRel == 0 && !isLandscapeGeometry(host) -> {
                storageInsideFastCnt.incrementAndGet()
                android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat())
            }
            storageSv != null -> {
                storageExactCnt.incrementAndGet()
                storageVisibleLocalRect(
                    host, canvas,
                    minW = minW.toFloat(), minH = minH.toFloat(), now = now
                ) ?: return rejectStorageOutside(host, zone, now, "收空精裁")
            }
            mainQsZone && !isLandscapeGeometry(host) -> {
                qsClipFullCnt++
                android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat())
            }
            else -> {
                moduleVisibleLocalRect(
                    host, canvas, enforceLandBoundary = isMainQsBoundaryHost(host),
                    minW = minW.toFloat(), minH = minH.toFloat()
                ) ?: run {
                    landBoundBReject.incrementAndGet()
                    return bMiss(zone, "界裁", host)
                }
            }
        }

        var b = bBlurCache[host]
        if (b == null) {
            val failUntil = bBlurFailUntil[host] ?: 0L
            if (now < failUntil) return bMiss(zone, "cool", host)
            // dev-1239 §19.396：优先复用通知卡同款 Flyme MzBlurUtils 系统模糊，失败再退回 VRI AOSP 模糊。
            var made = if (zone == "磁" || zone == "滑" || zone == "媒") obtainFlymeBlurDrawable(host) else null
            if (made == null) made = NativePanelBlur.create(host)
            b = made
            if (b == null) {
                bBlurFailUntil[host] = now + 10_000L
                bBlurLastInfo = "建糊:${NativePanelBlur.lastResult.take(44)}"
                return bMiss(zone, "create:${NativePanelBlur.lastResult.take(24)}", host)
            }
            bBlurCache[host] = b
            registerModuleBlur(b)
        }
        val isFlymeBlur = flymeBlurDrawables.containsKey(b)

        val density = host.resources.displayMetrics.density
        val cfgDp = runCatching { GlassStyle.radiusDp(host.context) }.getOrDefault(32)
        // dev-1238 §19.395：以通知卡原生 NBV 模糊实际半径为准；还没采到通知样卡时退回通知补丁同口径 rDp*10。
        // dev-1284 §19.440：QS 模糊半径必须与通知卡补丁下发的半径完全同源，不能再采通知 Drawable 里
        // 的固定探针值 10（Flyme 单位≠AOSP px，导致 QS 模糊明显比通知卡弱）。直接用通知补丁同一口径：
        // radiusDp * MZ_BLUR_UNIT_PER_DP（如 3dp→30），诊断显示 r30px(配置)。
        val probedR = probeNativeNotifBlurRadius()
        val rPx = (cfgDp * MZ_BLUR_UNIT_PER_DP).coerceIn(1, 400)
        val cPx = cornerPx.coerceIn(0f, minOf(w, h) * 0.5f)
        // dev-1205 §19.359：撤销 dev-1203「裁切侧圆角归零」——磁贴靠近横屏界线/可见区被裁时圆角清零会变直角。
        // 四角恒用磁贴自身圆角；裁剪侧只由 canvas.clipRect 裁直，不再改模糊 Drawable 的四角参数。
        val leftCut = clipRect.left > 0.5f
        val topCut = clipRect.top > 0.5f
        val rightCut = clipRect.right < w - 0.5f
        val botCut = clipRect.bottom < h - 0.5f
        val tlR = cPx
        val trR = cPx
        val blR = cPx
        val brR = cPx
        val clipMask = (if (leftCut) 1 else 0) or (if (topCut) 2 else 0) or
            (if (rightCut) 4 else 0) or (if (botCut) 8 else 0)
        val cInt = cPx.toInt()
        val sigL = (rPx.toLong() shl 48) or ((cInt.toLong() and 0xfffL) shl 32) or
            (clipMask.toLong() shl 44) or (tint.toLong() and 0xffffffffL)
        // 跨窗口模糊区在 SurfaceFlinger 合成，不随 View RenderNode alpha 一起淡；非主 QS 显式乘祖先 alpha 防淡出影子。
        // dev-1229 §19.383：主 QS（磁/滑，非编辑归属）不乘祖先 alpha——dev-1226 只放过了上面的 aa 门槛，
        // 这里再乘一次祖先 alpha 导致展开/收起动画期（mz_qs_root a=0.00~0.08）aInt=0 全部拒 "a"
        // （02:08:30 诊断 磁:a177 滑:a174），滑块/磁贴退回原生白底；恢复路线 A 口径：动画期照常下发系统模糊。
        // dev-1285 §19.441：跨窗系统模糊区在 SurfaceFlinger 合成，不吃 View RenderNode alpha；
        // 主 QS/滑块淡入淡出时 AGSL 随 RenderNode alpha 正常消失，但这里传 1 会让模糊块残留成矩形。
        // 统一乘宿主+祖先 alpha（与 AGSL 可见曲线同源），只影响模糊区 alpha，不改 AGSL 自身 alpha；
        // alpha 降到 0 不拒画（不触发回退），只把模糊区 alpha 置 0，避免展开瞬间祖先 a≈0 误拒白底。
        // dev-1286 §19.442：锁屏媒体卡复用 QS 媒体轮播容器，首次进锁屏时其祖先链上隐藏的
        // mz_qs_root alpha=0（诊断 媒:anc ... 祖[FrameLayout:mz_qs_root a=0.00 lv7]），导致媒体卡被
        // 整卡拒画成系统白底；媒体卡自身可见时忽略隐藏 QS 根容器的 alpha。
        val ancForAlpha = if (zone == "媒") mediaAncestorAlpha(host) else editAncestorAlpha(host)
        val aInt = (255f * a * ancForAlpha).toInt().coerceIn(0, 255)
        if (aInt < 1 && !(mainQsZone && !editOwnedHost)) return bMiss(zone, "a", host)
        // dev-1203：先恢复 visible/alpha 再 apply/setBounds（AOSP updatePath 在 alpha=0 或不可见时不建路径）。
        val wasInvisible = !b.isVisible
        runCatching {
            b.setVisible(true, false)
            b.alpha = aInt
        }
        val styleChanged = bBlurStyleSig[host] != sigL
        if (styleChanged) {
            if (isFlymeBlur) {
                // Flyme 同源 Drawable 个别 setter 可能不存在/签名不同：逐个尝试，不因单一项失败丢整块模糊。
                val res = styleFlymeBlur(b, rPx, tint, cPx)
                val colorOkF = !res.contains("c缺") && !res.contains("c败")
                bBlurColorApplied[host] = colorOkF
                bBlurStyleSig[host] = sigL
                bBlurLastInfo = "同源${b.javaClass.simpleName} r${rPx}px c#${Integer.toHexString(tint)} 角$cInt [$res]"
            } else {
                // dev-1274 §19.431：AOSP BackgroundBlurDrawable 走 VRI 创建后虽然 setColor 返回成功，
                // 实测主 QS/滑块中心仍按系统默认浅白绘制（诊断 色补0、顶部仍灰米色）。这里不再依赖它的设色，
                // 统一把系统混淆色设 0，由本方法在 b.draw 后手动画模块设定色，保证与通知卡同色。
                val res = NativePanelBlur.apply(b, rPx, 0, cPx)
                bBlurColorApplied[host] = false
                if (!res.startsWith("原生模糊")) {
                    bBlurFailUntil[host] = now + 10_000L
                    bBlurStyleSig.remove(host)
                    bBlurLastInfo = "糊参:${res.take(44)}"
                    return bMiss(zone, "param:${res.take(24)}", host)
                }
                bBlurStyleSig[host] = sigL
                bBlurLastInfo = "r${rPx}px(配置${cfgDp}dp·同通知) c#${Integer.toHexString(tint)} 角$cInt"
            }
        }

        val bl = kotlin.math.floor(clipRect.left).toInt()
        val bt = kotlin.math.floor(clipRect.top).toInt()
        val br = kotlin.math.ceil(clipRect.right).toInt()
        val bb = kotlin.math.ceil(clipRect.bottom).toInt()
        val curB = b.bounds
        val boundsChanged = curB.left != bl || curB.top != bt || curB.right != br || curB.bottom != bb
        if (boundsChanged) {
            b.setBounds(bl, bt, br, bb)
        }
        // 四角 setter 内部触发 updatePath；再兜底 rebuildPath 防 park 期间被清空路径导致只画空心边缘。
        if (styleChanged || boundsChanged || wasInvisible) {
            if (!NativePanelBlur.setCornerRadii(b, tlR, trR, blR, brR)) {
                NativePanelBlur.rebuildPath(b)
            }
        }
        bBlurRect.set(clipRect)
        val storagePartial = storageSv != null && (clipRect.left > 0.5f || clipRect.top > 0.5f ||
            clipRect.right < w - 0.5f || clipRect.bottom < h - 0.5f)
        if (zone != "详" && (clipRect.left > 0.5f || clipRect.top > 0.5f ||
                clipRect.right < w - 0.5f || clipRect.bottom < h - 0.5f)) {
            landBClipCnt.incrementAndGet()
        }
        if (storagePartial) {
            storageClipCnt.incrementAndGet()
            if (now - storageLastInfoAt >= 200L) {
                storageLastInfoAt = now
                val locS = landLocation(host)
                val gL = (locS?.get(0) ?: 0) + bl
                val gT = (locS?.get(1) ?: 0) + bt
                val syS = storageSv?.scrollY ?: 0
                storageLastInfo = "交[$gL,$gT ${br - bl}x${bb - bt}] sy=$syS " +
                    host.javaClass.simpleName.take(24)
            }
        }
        // dev-1202：诊断提交串 200ms 节流拼接，不再每块磁贴每帧构造字符串。
        if (zone != "详" && now - landBLastInfoAt >= 200L) {
            landBLastInfoAt = now
            val locB = landLocation(host)
            val gL = (locB?.get(0) ?: 0) + bl
            val gT = (locB?.get(1) ?: 0) + bt
            landBLastSubmitInfo = "B${if (isMainQsBoundaryHost(host)) landscapeQsLeftBound(host) else -1} 交[$gL,$gT ${br - bl}x${bb - bt}] $zone"
        }
        canvas.save()
        try {
            canvas.clipRect(clipRect)
            // dev-1205 §19.359：系统 BackgroundBlurDrawable 的圆角在部分场景不生效（整颗画成直角方块），
            // 绘制前再按磁贴圆角裁一层，保证模糊底与 AGSL 圆角边缘同形。
            if (cPx > 0.5f) {
                bBlurRoundRect.set(0f, 0f, w.toFloat(), h.toFloat())
                bBlurClipPath.reset()
                bBlurClipPath.addRoundRect(bBlurRoundRect, cPx, cPx, Path.Direction.CW)
                canvas.clipPath(bBlurClipPath)
            }
            b.draw(canvas)
            // dev-1273 §19.430：Flyme 同源模糊若没有 setColor/设色失败，系统模糊中心会用默认白色调，
            // 导致 QS 顶部与通知卡蓝色割裂；此时在模糊中心上直接叠一层模块设定色 tint（受同圆角裁剪）。
            if (bBlurColorApplied[host] == false) {
                val tp = bTintOverlayPaint
                tp.color = tint
                if (cPx > 0.5f) canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), cPx, cPx, tp)
                else canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), tp)
                bTintOverlayCnt++
            }
            bBlurDrawCnt++
            if (storageSv != null) editMatCandBlurCnt.incrementAndGet()
            bAdd("$zone.ok")
            landRecordBBlur(zone, "ok", host, ok = true)
            return true
        } catch (t: Throwable) {
            bBlurLastInfo = "糊画:${t.javaClass.simpleName}"
            return bMiss(zone, "draw:${t.javaClass.simpleName.take(24)}", host)
        } finally {
            runCatching { canvas.restore() }
        }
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
        fun hook(name: String, offset: Boolean, vararg params: Class<*>) {
            val m = runCatching { cls.getDeclaredMethod(name, *params) }.getOrNull() ?: return
            fn(m, { p -> onViewMoved(p.thisObject as? View, offset) }, null)
            n++
        }
        runCatching {
            hook("setTranslationX", false, java.lang.Float.TYPE)
            hook("setTranslationY", false, java.lang.Float.TYPE)
            hook("offsetLeftAndRight", true, java.lang.Integer.TYPE)
            hook("offsetTopAndBottom", true, java.lang.Integer.TYPE)
        }
        // dev-1173：分页容器可能走 scrollTo（ViewPager），只读记录方向，不做失效/改绘
        runCatching {
            val sm = cls.getDeclaredMethod("scrollTo", java.lang.Integer.TYPE, java.lang.Integer.TYPE)
            fn(sm, { p ->
                runCatching {
                    onQsScrollTo(
                        p.thisObject as? View,
                        p.args?.getOrNull(0) as? Int ?: 0,
                        p.args?.getOrNull(1) as? Int ?: 0
                    )
                }
            }, null)
            n++
        }
        Hooks.log("$TAG: moveHooks=$n")
        return n
    }

    private fun onViewMoved(mover: View?, offset: Boolean = false) {
        if (mover == null) return
        val qsAlive = qsShadeRootCached?.isShown == true &&
            (qsTileTargets.isNotEmpty() || qsDetailTargets.isNotEmpty() || qsSliderTargets.isNotEmpty())
        if (!hasTargets && !qsAlive) return
        // dev-1172：垂直列表滚动时每个回收子项都会 offsetTopAndBottom；旧逻辑对每次 offset 都遍历
        // 全部 QS/通知目标并向上查父链（一帧十几次 × 近百目标）。offset 位移的玻璃只可能在被移动
        // 子树内，改为只在该子树（节点/深度双上限）找 MediaGlassDrawable 背景并 invalidate。
        if (offset && qsAlive) {
            // dev-1374 §19.545：添加/收纳面板 fling 时系统只平移 RenderNode，且滚动中磁贴原底直通，
            // 不需要逐子项做 160 节点玻璃子树 invalidate；停稳后统一补 invalidate。
            if (isAddPanelScrolling(mover)) {
                addRollOffsetSkipCnt.incrementAndGet()
                scheduleAddRollSettle(storageScrollViewOf(mover))
                return
            }
            // dev-1180：页面级容器（整页/大分页块）位移时，旧的 64 节点/每层 16 子 View
            // 子树扫描会漏掉网格后段磁贴；改为当帧（12ms 节流）全量失效存活 QS 玻璃目标。
            if (isPageLevelMover(mover)) {
                invalidateQsMoveTargetsThrottled()
            } else {
                invalidateGlassSubtree(mover)
            }
            invalidateOffsetOverlayTargets(mover)
            return
        }
        val targets = ArrayList<View>(8)
        synchronized(observed) { targets.addAll(observed.keys) }
        synchronized(mediaWraps) { targets.addAll(mediaWraps.keys) }
        if (qsAlive) {
            targets.addAll(qsTileTargets)
            targets.addAll(qsDetailTargets)
            targets.addAll(qsSliderTargets)
            targets.addAll(addPanelTiles)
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

    /** dev-1182：offset 滚动子树内的玻璃背景精确失效（最多 160 节点；含编辑组合层） */
    private fun invalidateGlassSubtree(root: View) {
        val queue = ArrayDeque<View>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 160) {
            val v = queue.removeFirst()
            visited++
            val bg = v.background
            if (bg is MediaGlassDrawable || bg is EditAgslOverBlurDrawable) runCatching { v.invalidate() }
            if (v is ViewGroup) {
                val cn = minOf(v.childCount, 48)
                for (i in 0 until cn) v.getChildAt(i)?.let { queue.add(it) }
            }
        }
    }

    /** dev-1180：页面级位移/分页滚动：mover 必须是整页大小（宽≥屏 50% 且高≥屏 25%，或高≥屏 50%）。 */
    private fun isPageLevelMover(mover: View): Boolean {
        val rw = qsShadeRootCached?.width?.takeIf { it > 0 } ?: resourcesDisplayWidth()
        val rh = qsShadeRootCached?.height?.takeIf { it > 0 }
            ?: runCatching { qsShadeRootCached?.resources?.displayMetrics?.heightPixels }.getOrNull()
            ?: 2400
        val mw = mover.width
        val mh = mover.height
        if (mw <= 0 || mh <= 0) return false
        return (mw >= rw * 0.5f && mh >= rh * 0.25f) || mh >= rh * 0.5f
    }

    /** dev-1180：一次失效全部存活 QS 玻璃目标（普通磁贴/滑块/详情/编辑磁贴），12ms 节流。 */
    private fun invalidateQsMoveTargetsThrottled() {
        val now = SystemClock.uptimeMillis()
        if (now - lastQsMoveFullAt < 12L) return
        lastQsMoveFullAt = now
        var hit = 0
        for (t in qsTileTargets) {
            runCatching { t.invalidate() }
            hit++
        }
        for (t in qsSliderTargets) {
            runCatching { t.invalidate() }
            hit++
        }
        for (t in qsDetailTargets) {
            runCatching { t.invalidate() }
            hit++
        }
        for (t in addPanelTiles) {
            runCatching { t.invalidate() }
            hit++
            if (qsEditMode) editInvalidateCnt++
        }
        if (hit > 0) qsMoveFullCnt++
    }

    /**
     * dev-1174：滑块/详情玻璃直接画在 onDraw 钩子上，背景不是 MediaGlassDrawable，
     * [invalidateGlassSubtree] 覆盖不到。它们只有数个，沿用旧的目标向上 9 层命中 mover 判断，
     * 仅在 offset 位移时补 invalidate；不恢复全量磁贴/通知目标遍历。
     */
    private fun invalidateOffsetOverlayTargets(mover: View) {
        var hit = 0
        for (t in qsSliderTargets) {
            if (isMoverInTargetChain(t, mover)) {
                runCatching { t.invalidate() }
                hit++
            }
        }
        for (t in qsDetailTargets) {
            if (isMoverInTargetChain(t, mover)) {
                runCatching { t.invalidate() }
                hit++
            }
        }
        if (hit > 0) qsOffsetOverlayCnt += hit
    }

    private fun isMoverInTargetChain(target: View, mover: View): Boolean {
        var cur: View? = target
        var guard = 0
        while (cur != null && guard < 9) {
            if (cur === mover) return true
            cur = cur.parent as? View
            guard++
        }
        return false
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
        // dev-1363 §19.534：只读记录扫描根（类名/尺寸/窗口 title），核对是否会扫进自家注入窗
        runCatching {
            mediaScanRootInfo = "${root.javaClass.simpleName} ${root.width}x${root.height}@${ownWindowTitle(root)}"
        }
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
        // dev-1175：QS 已可见后不再由媒体扫描附带全树 probeQs；展开首帧/根切换由 enforceQsState 做一次
        if (!qsVisibleCached) runCatching { probeQs(root, sw, sh, force) }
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
            // dev-1363 §19.534（只读诊断版）：自家注入窗被包成 MediaGlassDrawable 只记一笔，不拆包、不改坏包判定
            if (isOwnCapsuleWindowView(v) || (d.candidateRef?.let { isOwnCapsuleWindowView(it) } == true)) {
                ownStillWrapped++
                ownStillWrappedInfo = "裹中@${ownWindowTitle(v)} ${v.width}x${v.height} 原=${d.orig.javaClass.simpleName}"
            }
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

    // dev-1175：资源名按 view id 缓存（全树展开扫描时避免 9000 节点逐个查资源表）
    private val resNameCache = java.util.concurrent.ConcurrentHashMap<Int, String>()
    // dev-1311 §19.467：类名/资源名小写缓存，全树每节点不再分配 lowercase 字符串（约 2×1600 次/探针）。
    private val clsLowerCache = java.util.concurrent.ConcurrentHashMap<Class<*>, String>()
    private val resLowerCache = java.util.concurrent.ConcurrentHashMap<Int, String>()
    // dev-1313 §19.469：把每节点都要做的小写/包含判断按 Class 与资源 id 预计算，缓存整份元数据。
    private class ProbeClsInfo(val cn: String, val lcn: String, val editTok: Boolean, val qsCn: Boolean, val shade: Boolean)
    private class ProbeIdInfo(val rn: String, val lrn: String, val editTok: Boolean, val qsRn: Boolean)
    private val probeClsCache = java.util.concurrent.ConcurrentHashMap<Class<*>, ProbeClsInfo>()
    private val probeIdCache = java.util.concurrent.ConcurrentHashMap<Int, ProbeIdInfo>()
    private fun isQsClassCn(cn: String): Boolean {
        if (cn == "NotificationsQuickSettingsContainer") return false
        return cn.contains("MzQSContainerImpl") || cn.contains("MzQSPanel") || cn.contains("MzQQSPanel") ||
            cn == "QSPanel" || cn.contains("QSContainerImpl")
    }
    private fun isQsClassRn(rn: String): Boolean =
        rn.startsWith("mz_quick_settings") || rn == "qs_frame" || rn == "mz_qs_root" || rn.startsWith("mz_qs_")
    private fun probeClsInfo(c: Class<*>): ProbeClsInfo {
        probeClsCache[c]?.let { return it }
        val cn = runCatching { c.simpleName }.getOrDefault("")
        val lcn = cn.lowercase()
        val info = ProbeClsInfo(
            cn, lcn,
            editTok = hasAddPanelTokenLower(lcn),
            qsCn = isQsClassCn(cn),
            shade = cn.contains("NotificationShadeWindowView")
        )
        if (probeClsCache.size < 2048) probeClsCache.putIfAbsent(c, info)
        return info
    }
    private val probeEmptyIdInfo = ProbeIdInfo("", "", false, false)
    private fun probeIdInfo(v: View): ProbeIdInfo {
        val id = v.id
        if (id == View.NO_ID) return probeEmptyIdInfo
        probeIdCache[id]?.let { return it }
        val rn = resName(v)
        val l = rn.lowercase()
        val info = ProbeIdInfo(rn, l, hasAddPanelTokenLower(l), isQsClassRn(rn))
        if (probeIdCache.size < 2048) probeIdCache.putIfAbsent(id, info)
        return info
    }
    private fun classLowerName(c: Class<*>): String {
        clsLowerCache[c]?.let { return it }
        val s = runCatching { c.simpleName }.getOrDefault("").lowercase()
        if (clsLowerCache.size < 2048) clsLowerCache.putIfAbsent(c, s)
        return s
    }
    private fun resNameLower(v: View, rn: String): String {
        if (rn.isEmpty()) return ""
        val id = v.id
        if (id == View.NO_ID) return rn.lowercase()
        resLowerCache[id]?.let { return it }
        val s = rn.lowercase()
        if (resLowerCache.size < 1024) resLowerCache.putIfAbsent(id, s)
        return s
    }
    private fun resName(v: View): String {
        val id = v.id
        if (id == View.NO_ID) return ""
        resNameCache[id]?.let { return it }
        val s = runCatching { v.resources.getResourceEntryName(id) }.getOrDefault("")
        if (resNameCache.size < 512) resNameCache.putIfAbsent(id, s)
        return s
    }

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
        val tPhase0 = System.nanoTime()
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
        qsMissInfo = ""
        val addNodes = ArrayList<String>()
        var editScan = false
        val editScanAnchors = ArrayList<View>()
        // dev-1179：编辑页磁贴不按背景颜色筛——单独收集所有 tile 节点（含透明/无底），
        // 只在严格编辑态生效；普通 QS 不会用这份列表。
        val editRawTiles = ArrayList<View>()
        // dev-1118 §19.271：整棵 shade 树里的详情/过渡卡片候选（不要求 inQs；浮层与形变容器都要收）
        val detailRaw = ArrayList<View>()
        val recentTouch = now - lastShadeTouchAt < 3200L
        var gridAnchor: View? = null
        var gridBest = 0f
        var qHead = 0
        var qTail = 0
        qsProbeQView[qTail] = root
        qsProbeQDep[qTail] = 0
        qsProbeQInQs[qTail] = false
        qTail++
        var n = 0
        var wrote = 0
        while (qHead < qTail && n < 9000) {
            val v = qsProbeQView[qHead]!!
            val dep = qsProbeQDep[qHead]
            val inQsParent = qsProbeQInQs[qHead]
            qsProbeQView[qHead] = null
            qHead++
            n++
            // dev-1313 §19.469：类名/资源名及对应的包含判断按 Class/id 一次性预计算并缓存。
            val ci = probeClsInfo(v.javaClass)
            val idI = probeIdInfo(v)
            val cn = ci.cn
            val rn = idI.rn
            val lcn = ci.lcn
            val lrn = idI.lrn
            // dev-1308 §19.464：全树循环内全部复用已小写化的 lcn/lrn，避免每节点再分配 5 次 lowercase。
            val nodeEditToken = ci.editTok || idI.editTok
            if (addNodes.size < 4 && nodeEditToken) {
                addNodes.add("${cn}:${rn.ifBlank { "-" }}")
            }
            if (nodeEditToken && v.visibility == View.VISIBLE && v.isShown &&
                v.width > 0 && v.height > 0 && visibleFraction(v) > 0.02f
            ) {
                editScan = true
                if (editScanAnchors.size < 8 && editScanAnchors.none { it === v }) editScanAnchors.add(v)
            }
            // dev-1328：即使编辑态锚点过滤失败，也缓存真实收纳滚动容器。
            if (lrn == "tile_edit_scroll_view" ||
                (lcn.contains("scrollview") && lrn.contains("tile_edit"))
            ) {
                rememberStandalonePanel(v, "bfs", now)
            }
            if (ci.shade) scanShadeRoot = v
            val ownQs = cn != "NotificationsQuickSettingsContainer" && (ci.qsCn || idI.qsRn)
            val inQs = inQsParent || ownQs
            // dev-1179：收集编辑页磁贴节点（类名/资源名像磁贴，且已布局、有大有小；
            // 不要求浅色底，不要求当前在屏内，只要 attached 且 isShown）。
            if (v.visibility == View.VISIBLE && v.isShown && editRawTiles.size < 120) {
                val tileCls = (lcn.contains("qstileview") && !lcn.contains("unifiedqstileview")) ||
                    lcn.contains("qsmedia") || lcn.contains("devicecenter") ||
                    lrn.contains("qs_square_tile")
                val ew = v.width
                val eh = v.height
                if (tileCls && ew >= 80 && eh >= 60 && !lcn.contains("slider") && !lrn.contains("slider") &&
                    editAncestorAlpha(v) > 0.05f &&
                    ew.toLong() * eh.toLong() <= sw.toLong() * sh.toLong() * 24L / 100L &&
                    editRawTiles.none { it === v }
                ) {
                    editRawTiles.add(v)
                }
            }
            if (!inQs) maybeAddDetailCandidate(v, dep, sw, sh, recentTouch, detailRaw, inQs)
            // dev-1214 §19.368：连接卡等常驻磁贴的宿主（connectivity_tiles_wrapper 及其子 ConnectivityQSTileViewImpl）
            // 可能不在 QS 类名祖先（inQs）之下，旧逻辑只在 inQs 子树里收候选 → 在屏连接卡永远进不了目标名单，
            // bg 钩子又只在系统 setBackground 时才触发（常驻卡展开不再设底）→ 一直系统白底。
            // 这里只对类名/资源名明确像 QS 磁贴的节点放宽 inQs 门槛，其余可见/尺寸/非滑块/非编辑筛选不变。
            val qsTileOutside = !inQs && v.visibility == View.VISIBLE && (
                isQsTileClassNameLower(lcn) || isQsTileNodeLower(lcn, lrn) ||
                    lcn.contains("connectivityqstile") ||
                    lrn.contains("connectivity_tiles") || lrn.contains("connectivitytile") ||
                    lrn.contains("qs_square_tile")
                )
            if (v.visibility == View.VISIBLE && (inQs || qsTileOutside)) {
                val w = v.width
                val h = v.height
                if (w > 0 && h > 0 && w > sw / 2 && ownQs) {
                    var sc = h + dep
                    if (cn.contains("MzQSContainerImpl")) sc += 60
                    else if (cn.contains("MzQSPanel")) sc += 30
                    if (sc > qsScore) { qsScore = sc; qsRoot = v }
                }
                val isTileAnchor = cn.contains("SquareQSTileView") || cn.contains("UnifiedTileLayout") ||
                    cn.contains("UnifiedQSTileView") || cn.contains("PagedUnifiedTileLayout") ||
                    lrn.contains("qs_square_tile") || lrn.contains("paged_unified_tile")
                if (inQs && isTileAnchor && v.isShown) {
                    val frac = visibleFraction(v)
                    if (frac > 0.15f && frac > gridBest) { gridBest = frac; gridAnchor = v }
                }
                val sliderNode = inQs && (lcn.contains("bright") || lcn.contains("volume") || lcn.contains("slider") ||
                    lrn.contains("brightness") || lrn.contains("volume") || lrn.contains("slider"))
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
                val geomOk = w >= 80 && h >= 60 && area <= sw.toLong() * sh.toLong() * 24L / 100L
                // dev-1180：真正磁贴叶子节点哪怕 bg 透明/无底或被 containerLike 误判，也纳入候选；
                // 同时把被跳过的原因记入 qsMissInfo 供真机核对画圈磁贴。
                val tileNode = geomOk && isQsTileNodeLower(lcn, lrn)
                if ((bgShow && !containerLike && !sliderWrapper && geomOk) ||
                    (tileNode && !sliderWrapper)
                ) {
                    if (seenTiles.none { it === v }) seenTiles.add(v)
                } else if (tileNode && qsMissInfo.length < 200) {
                    val why = if (sliderWrapper) "滑块" else if (!bgShow) "透明/无底" else if (containerLike) "容器" else "超限"
                    val one = "${cn}:${rn.ifBlank { "-" }} bg=${bgDesc(bg)} 因=$why；"
                    if (!qsMissInfo.contains(one)) qsMissInfo += one
                }
                if (sliderNode && w >= 100 && h >= 60) {
                    // dev-1107：紧凑 QS（MzQQSPanel）里的滑块可能是别的自定义叶子 View 类，
                    // 不再要求类名含 ToggleSeekBar/SeekBar——名称命中 slider/bright/volume 的叶子也收
                    val leafBar = v !is ViewGroup &&
                        (cn.contains("ToggleSeekBar") || cn.contains("SeekBar") ||
                            lcn.contains("slider") || lcn.contains("seek") || lcn.contains("toggle") ||
                            lrn.contains("slider") || lrn.contains("seek") || lrn.contains("bright") || lrn.contains("volume"))
                    // dev-1233：音量条即使外层是自定义容器/不按 bright|volume 命名，只要是 SeekBar/ToggleSeekBar 也收。
                    val isBarView = cn.contains("ToggleSeekBar") || cn.contains("SeekBar") || v is android.widget.SeekBar
                    if ((isBarView || leafBar) &&
                        sliderNodes.size < 12 && sliderNodes.none { it === v }
                    ) {
                        sliderNodes.add(v)
                        runCatching { hookSliderDraw(v.javaClass) }
                    }
                }
                if (inQs && (bgShow || sliderNode) && w > 0 && h > 0 && wrote < 7) {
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
                    if (c != null && qTail < 9000) {
                        qsProbeQView[qTail] = c
                        qsProbeQDep[qTail] = dep + 1
                        qsProbeQInQs[qTail] = inQs
                        qTail++
                    }
                }
            }
        }
        val tAfterBfs = System.nanoTime()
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
        val tAfterWin = System.nanoTime()
        // dev-1120 §19.273：补扫的是独立详情窗（既没有 NotificationShadeWindowView 也没有 QS 容器）时，
// 不能把通知栏的 QS 根/磁贴目标清掉还原，否则动画切回来原磁贴会变回白底/透明
        val detailOnlyScan = qsRoot == null && scanShadeRoot == null
        // dev-1121：优先当前 attached 的 NotificationShadeWindowView，旧缓存根被摘掉时不再沿用
        // dev-1212 §19.366：只用真正的窗口根（parent 非 View），绝不把 qs 容器写进 qsShadeRootCached
        val attachedShade = pickShadeWindowRoot()
        val shRoot = attachedShade
            ?: qsShadeRootCached?.takeIf { it.isAttachedToWindow && it.parent !is View }
            ?: root
        val top = qsRoot ?: qsRootCached?.takeIf { it.isAttachedToWindow } ?: shRoot
        if (!detailOnlyScan) qsRootCached = top
        if (shRoot.parent !is View) {
            qsShadeRootCached = shRoot
            if (shRoot.javaClass.name.contains("NotificationShadeWindowView")) shadeRoot = shRoot
            attachQsPreDraw(shRoot)
        }
        qsGridAnchor = gridAnchor
        val globalEdit = updateQsEditMode(editScan, editScanAnchors)
        val editAllTiles = if (globalEdit) {
            // 去掉被另一个同类磁贴包含的重复项（真正的磁贴节点优先保留外层/大块）
            val sorted = editRawTiles.sortedByDescending { it.width.toLong() * it.height.toLong() }
            val keep = ArrayList<View>(sorted.size)
            for (ev in sorted) {
                var dup = false
                for (k in keep) {
                    val nested = isDescendantOf(ev, k) || isDescendantOf(k, ev)
                    if (!nested) continue
                    val ea = ev.width.toLong() * ev.height.toLong()
                    val ka = k.width.toLong() * k.height.toLong()
                    if (minOf(ea, ka) > 0 && minOf(ea, ka).toFloat() / maxOf(ea, ka).toFloat() >= 0.72f) {
                        dup = true
                        break
                    }
                }
                if (!dup) keep.add(ev)
            }
            keep
        } else emptyList()
        // dev-1108：任何滑块或其祖先容器都不作为卡片玻璃目标（只保留真正的磁贴/媒体格）
        val cardCandidates = seenTiles.filter { tv ->
            val tileLike = tv.javaClass.simpleName.contains("QSTile") ||
                tv.javaClass.simpleName.contains("QsMedia") || tv.javaClass.simpleName.contains("DeviceCenter")
            tileLike || sliderNodes.none { sv -> sv === tv || isDescendantOf(sv, tv) }
        }
        val freshAll = selectQsCards(cardCandidates)
        val tAfterFresh = System.nanoTime()
        // dev-1179：只有严格识别到编辑页（MzQSCustomizer/edit_container 可见）时，
        // 才把当前网格里的磁贴迁到编辑磁贴；普通 QS 绝不进入这条分支。
        val freshTiles = if (globalEdit) emptyList() else freshAll
        if (globalEdit) {
            // dev-1192：只包编辑树候选，不再把主 QS 的 freshAll 与 qsTileTargets 塞进编辑包裹。
            for (av in editAllTiles) markEditGlassTile(av)
        }
        val mergedTiles = ArrayList<View>(freshTiles.take(96))
        if (!detailOnlyScan || qsTileTargets.isEmpty()) {
            if (!detailOnlyScan && !globalEdit) {
                // dev-1189：可见比例高的旧玻璃目标不因 80/96 排序上限或去重顺序被踢出名单；
                // 否则后续清理会把它还原成白底。屏外旧目标仍按原规则保留少量供翻页复用。
                val visibleOld = ArrayList<View>()
                val parkedOld = ArrayList<View>()
                for (old in qsTileTargets.toList()) {
                    if (mergedTiles.any { it === old }) continue
                    if (!old.isAttachedToWindow || old.visibility != View.VISIBLE || !old.isShown) continue
                    if (visibleFraction(old) >= 0.02f) visibleOld.add(old) else parkedOld.add(old)
                }
                for (old in visibleOld + parkedOld) {
                    if (mergedTiles.size >= 120) break
                    mergedTiles.add(old)
                }
            }
            qsTileTargets.clear()
            qsTileTargets.addAll(mergedTiles)
        }
        // dev-1189：补齐旧版回调重插产生的孤儿 MediaGlassDrawable 原底凭据，保证收起/恢复能还原。
        if (!qsEditMode) {
            for (tv in qsTileTargets) {
                val bg = tv.background
                if (bg is MediaGlassDrawable) qsTileSaved.putIfAbsent(tv, bg.orig)
            }
        }
        // 之前误包的旧目标只在其已离屏/不可见/detach 时还原；仍在屏的可见玻璃绝不由探针刷新拆白。
        if (!detailOnlyScan || qsTileTargets.isEmpty()) {
            runCatching {
                val snapshot = HashMap(qsTileSaved)
                val removeKeys = ArrayList<View>()
                for ((key, orig) in snapshot.entries) {
                    if (qsTileTargets.any { it === key }) continue
                    val onScreen = key.isAttachedToWindow && key.isShown &&
                        key.visibility == View.VISIBLE && visibleFraction(key) >= 0.01f
                    if (onScreen) {
                        if (!qsEditMode && key.background is MediaGlassDrawable) {
                            qsTileSaved.putIfAbsent(key, (key.background as MediaGlassDrawable).orig)
                            if (qsTileTargets.none { it === key }) qsTileTargets.add(key)
                        }
                        continue
                    }
                    // dev-1216 §19.370 + dev-1217 §19.371：探针永不撤玻——不论可见/隐藏（展开动画中 qsVisibleCached 可能为 true），
                    // 只要仍在窗口树里（attached）就保留 MediaGlassDrawable 与 qsTileSaved 凭据，不再因「不在目标名单/不可见/离屏」洗回原底。
                    // 只对已 detach（被系统销毁/回收）的旧 View 照旧还原并移出保存表，避免强引用泄漏。
                    if (key.isAttachedToWindow) {
                        if (!qsEditMode && key.background is MediaGlassDrawable) {
                            qsTileSaved.putIfAbsent(key, (key.background as MediaGlassDrawable).orig)
                        }
                        continue
                    }
                    val curBg = key.background
                    if (curBg is MediaGlassDrawable) {
                        tileBgSelf.add(key)
                        try {
                            runCatching { key.background = orig ?: android.graphics.drawable.ColorDrawable(0) }
                            runCatching { key.invalidate() }
                        } finally {
                            tileBgSelf.remove(key)
                        }
                        qsCleanRestoreCnt++
                    }
                    removeKeys.add(key)
                }
                for (k in removeKeys) qsTileSaved.remove(k)
            }
        }
        // dev-1189：只记录展开态真实可见（可见面积>20%）但未呈玻璃的磁贴，避免负 x 屏外块干扰判断。
        runCatching {
            val bareSet = LinkedHashSet<View>()
            bareSet.addAll(cardCandidates)
            bareSet.addAll(qsTileTargets)
            val bareLines = ArrayList<String>()
            if (qsExpandedCached && !globalEdit) {
                for (bv in bareSet) {
                    if (bareLines.size >= 4) break
                    if (!bv.isAttachedToWindow || !bv.isShown || bv.visibility != View.VISIBLE) continue
                    if (bv.width < 120 || bv.height < 120) continue
                    val bb = bv.background
                    if (bb is MediaGlassDrawable) continue
                    val frac = visibleFraction(bv)
                    if (frac <= 0.2f) continue
                    if (!isQsTileNode(bv) && !isMainQsCoverCandidate(bv, bb)) continue
                    val pName = (bv.parent as? View)?.javaClass?.simpleName ?: "-"
                    bareLines.add(
                        "${bv.javaClass.simpleName}:${resName(bv).ifBlank { "-" }} " +
                            "${bv.width}x${bv.height} f=${(frac * 100).toInt()} p=$pName bg=${bgDesc(bb).take(34)}"
                    )
                }
            }
            qsBareInfo = bareLines.joinToString("；").take(420)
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
        val tAfterDetail = System.nanoTime()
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
        runCatching {
            val parts = ArrayList<String>(4)
            for (sv in sliderNodes.take(4)) {
                val cur = currentDrawableOf(sv)
                val layerTxt = when (cur) {
                    is android.graphics.drawable.LayerDrawable -> {
                        val ls = ArrayList<String>(4)
                        for (i in 0 until minOf(cur.numberOfLayers, 4)) {
                            val ld = cur.getDrawable(i)
                            ls.add("${ld?.javaClass?.simpleName?.take(18) ?: "-"}${if (ld != null && isWhiteTrackLayer(ld)) "*" else ""}")
                        }
                        "L${cur.numberOfLayers}[${ls.joinToString(",")}]"
                    }
                    null -> "cur=-"
                    else -> "cur=${cur.javaClass.simpleName.take(18)}${if (isWhiteTrackLayer(cur)) "*" else ""}"
                }
                parts.add("${sv.javaClass.simpleName}:${resName(sv).ifBlank { "-" }} " +
                    "${sv.width}x${sv.height} bg=${bgDesc(sv.background).take(16)} $layerTxt" +
                    "${if (sliderBgSaved.containsKey(sv)) " bg压" else ""}")
            }
            sliderDiagInfo = parts.joinToString(" | ").take(300)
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
        if (addNodes.isNotEmpty()) {
            addPanelNodeInfo = addNodes.joinToString("；").take(240)
            sb.append(" 添根[").append(addPanelNodeInfo).append("]")
        }
        if (qsEditMode || qsEditInfo.isNotBlank()) {
            sb.append(" 编辑=").append(if (qsEditMode) "开" else "关")
            if (qsEditInfo.isNotBlank()) sb.append("[").append(qsEditInfo.take(160)).append("]")
        }
        if (addPanelTiles.isNotEmpty() || addPanelActive) {
            sb.append(" 添=").append(addPanelTiles.size)
                .append(if (addPanelActive) if (qsEditMode) "(编辑)" else "(添加)" else "(关)")
        }
        if (qsMissInfo.isNotBlank()) sb.append(" QS漏[").append(qsMissInfo.take(190)).append("]")
        if (sliderFields.isNotEmpty()) sb.append(" 滑[").append(sliderFields.joinToString("+").take(190)).append("]")
        if (layers.isNotEmpty()) sb.append(" 层[").append(layers.joinToString("；").take(180)).append("]")
        runCatching { recordLandSplitProbe(qsTileTargets) }
        qsProbeInfo = sb.toString().take(900)
        Hooks.log("$TAG: qs probe $qsProbeInfo")
        val tBeforeEnforce = System.nanoTime()
        enforceQsState(forceRescan = true)
        val tEnd = System.nanoTime()
        fun msPart(a: Long, b: Long) = ((b - a) / 1_000_000L).coerceAtLeast(0L)
        qsProbePhaseInfo = "遍历${msPart(tPhase0, tAfterBfs)}ms 详窗${msPart(tAfterBfs, tAfterWin)}ms " +
            "收前${msPart(tAfterWin, tAfterFresh)}ms 选${msPart(tAfterFresh, tAfterDetail)}ms " +
            "尾${msPart(tAfterDetail, tBeforeEnforce)}ms 执${msPart(tBeforeEnforce, tEnd)}ms 节$n"
    }

    /** 可见比例：View 被父链裁剪后真正在屏幕上的面积占比（0..1） */
    private fun visibleFraction(v: View): Float {
        val w = v.width
        val h = v.height
        if (w <= 0 || h <= 0) return 0f
        val r = vfRect
        r.setEmpty()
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

    /** dev-1171：手指仍在滑动/按住（500ms 内有触摸）且详情卡未展开时，视为列表滚动忙，全树扫描应合并延后 */
    private fun qsScrollBusy(now: Long, detailAttached: Boolean): Boolean =
        !detailAttached && lastShadeTouchAt > 0L && now - lastShadeTouchAt in 0L..500L

    private fun hasLiveDetailTarget(): Boolean = qsDetailTargets.any {
        it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && it.alpha > 0.01f
    }

    /** dev-1251 §19.408：隐藏态留玻后，缓存 QS 根与至少一块在挂玻璃磁贴仍有效时不需全树重扫。 */
    private fun qsCacheUsable(): Boolean {
        val r = qsRootCached
        if (r == null || !r.isAttachedToWindow) return false
        // dev-1252 §19.409：隐藏期不再重包，展开时目标可能已是系统原底；只要 QS 根与目标实例仍挂载，
        // 直接 applyQsTrans() 就能重包，无需全树 BFS。
        return qsTileTargets.any { it.isAttachedToWindow }
    }

    /** dev-1252 §19.409：收起过程中（尚未完全隐藏）保护已有玻璃不被系统换回白卡。 */
    private fun qsCollapseGuard(v: View): Boolean {
        if (!qsVisibleCached) return false
        if (qsExitFadeAlpha < 0.98f) return true
        return runCatching { mainQsCollapseReason(v) != null }.getOrDefault(false)
    }

    /** dev-1173：只读识别 QS 横向翻页/垂直滚动方向，用于统计新磁贴包裹发生在哪种手势后 */
    private fun trackQsGesture(act: Int, ev: MotionEvent?) {
        if (ev == null || !qsVisibleCached) return
        val now = SystemClock.uptimeMillis()
        when (act) {
            MotionEvent.ACTION_DOWN -> {
                qsDownX = ev.x
                qsDownY = ev.y
                qsGestureMode = 0
                qsGestureDir = 0
                qsGestureAt = now
            }
            MotionEvent.ACTION_MOVE -> {
                qsGestureAt = now
                val dx = ev.x - qsDownX
                val dy = ev.y - qsDownY
                if (qsGestureMode == 0) {
                    if (kotlin.math.abs(dx) < 24f && kotlin.math.abs(dy) < 24f) return
                    qsGestureMode = if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) 1 else 2
                }
                if (qsGestureMode == 1 && kotlin.math.abs(dx) >= 24f) {
                    qsGestureDir = if (dx < 0f) -1 else 1
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                qsGestureAt = now
                if (qsGestureMode == 1) {
                    val dx = ev.x - qsDownX
                    if (dx <= -40f) qsFlingLeftCnt++ else if (dx >= 40f) qsFlingRightCnt++
                }
            }
        }
    }

    /** dev-1173：记录 QS 大容器 scrollTo 的横向方向；dev-1183 编辑页纵向滚动也触发玻璃重采样 */
    private fun onQsScrollTo(v: View?, newX: Int, newY: Int) {
        if (v == null) return
        if (qsTileTargets.isEmpty() && qsSliderTargets.isEmpty() && addPanelTiles.isEmpty()) return
        if (v.width <= 0 || v.width < resourcesDisplayWidth() * 0.5f) return
        val oldX = v.scrollX
        val oldY = v.scrollY
        val dx = newX - oldX
        val dy = newY - oldY
        if (dx == 0 && dy == 0) return
        qsScrollXCls = v.javaClass
        if (dx > 0) qsScrollXLeft++ else if (dx < 0) qsScrollXRight++
        if (dy != 0) qsScrollYCnt++
        // dev-1180：横向 scrollTo 不再只记录方向；当帧失效全部 QS 玻璃目标（不改滚动、不拦参数）
        // dev-1183：编辑页 ScrollView 的纵向 scrollTo 只平移 RenderNode、不重调 AGSL 绘制，
        // 导致背景采样坐标冻结、多块磁贴映像相同；编辑态纵向滚动同样失效可见组合玻璃。
        val storageRollSv = if (dy != 0) {
            if (isStorageScrollView(v)) v else storageScrollViewOf(v)
        } else null
        if (storageRollSv != null) {
            storageLastScrollAt = SystemClock.uptimeMillis()
            addRollScrollToCnt.incrementAndGet()
            scheduleAddRollSettle(storageRollSv)
        }
        val skipVerticalStorageInvalidate = storageRollSv != null && qsEditMode && dy != 0
        if (skipVerticalStorageInvalidate) {
            addRollInvSkipCnt.incrementAndGet()
            addRollInvViewSum.addAndGet(
                (qsTileTargets.size + qsSliderTargets.size + qsDetailTargets.size + addPanelTiles.size).toLong()
            )
        }
        if (dx != 0 || (qsEditMode && dy != 0 && !skipVerticalStorageInvalidate)) {
            invalidateQsMoveTargetsThrottled()
        }
    }

    private fun resourcesDisplayWidth(): Int =
        runCatching { qsShadeRootCached?.resources?.displayMetrics?.widthPixels }.getOrNull()
            ?: 1080

    /** dev-1101：每帧检查 QS 是否全展开（方块磁贴在屏或 QS 根占满屏）；展开套卡片玻璃，收起恢复 */
    private fun enforceQsState(forceRescan: Boolean = false) {
        var root0 = qsShadeRootCached ?: return
        // dev-1212 §19.366：整窗根缓存自愈校验。旧整窗根被系统摘掉、新 NotificationShadeWindowView 还没 isShown 的
        // 空档帧里，原回退链会把 qsRootCached(MzQSContainerImpl) 写进 qsShadeRootCached——之后整棵树 isShown=false、
        // qsVisible 恒 false，restoreQsTrans 整批还原后一直停系统白底直到点一下。这里只允许真正的窗口根（parent 非 View），
        // 否则重新挑 NBW；若自身是 NBW 但长期 isShown=false 而另有在屏 NBW，也切过去（500ms 节流检查）。
        if (root0.parent is View) {
            val repick = pickShadeWindowRoot()
            if (repick == null) return
            qsShadeRootCached = repick
            root0 = repick
            shadeRoot = repick
            attachQsPreDraw(repick)
            rootRebindCnt++
        } else if (root0.isAttachedToWindow && !root0.isShown &&
            root0.javaClass.name.contains("NotificationShadeWindowView")
        ) {
            val nowChk = SystemClock.uptimeMillis()
            if (nowChk - lastShadeRootCheckAt >= 500L) {
                lastShadeRootCheckAt = nowChk
                val other = pickShadeWindowRoot()
                if (other != null && other !== root0 && other.isShown) {
                    qsShadeRootCached = other
                    root0 = other
                    shadeRoot = other
                    attachQsPreDraw(other)
                    rootRebindCnt++
                    traceKey("根换 NBW#${Integer.toHexString(System.identityHashCode(other))} ${other.width}x${other.height}")
                }
            }
        }
        var root = root0
        if (!root.isAttachedToWindow) {
            // dev-1119/1120：详情面板在独立窗口时，原通知栏根可能已摘掉；详情还在就改挂详情窗口根继续维护。
            // 详情关闭返回时优先切回新挂上的 NotificationShadeWindowView，不能直接 clear 把 QS 磁贴还原成白底
            val dt = qsDetailTargets.firstOrNull {
                it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && it.alpha > 0.01f
            }
            val nr = (if (dt != null) rootOf(dt).takeIf { it.isAttachedToWindow } else null)
                ?: pickShadeWindowRoot()
            if (nr == null) {
                // dev-1212：新整窗根还没出现，保留原缓存下一帧再挑；绝不回退到 qsRootCached(qs 容器) 污染整窗根
                return
            }
            root = nr
            qsShadeRootCached = nr
            shadeRoot = nr
            attachQsPreDraw(nr)
        }
        val detailAttached = qsDetailTargets.any {
            it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && it.alpha > 0.01f
        }
        // dev-1121：详情关闭后的第一帧就要补扫 QS 磁贴（系统可能在形变期间换了 View 实例）
        if (detailWasActive && !detailAttached) {
            qsNeedProbe = true
            // dev-1292 §19.448：详情卡收起后主 QS 磁贴/滑块在详情展开期间被整体让位（不画玻璃），
            // 收起后必须主动重绘并重新下发 B 模糊，否则停在透明/系统蓝条状态（图一）。
            detailQsParkAt = 0L
            runCatching { for (tv in qsTileTargets) tv.invalidate() }
            runCatching { for (sv in qsSliderTargets) sv.invalidate() }
            mainHandler.postDelayed({
                runCatching { for (tv in qsTileTargets) tv.invalidate() }
                runCatching { for (sv in qsSliderTargets) sv.invalidate() }
            }, 120L)
        }
        detailWasActive = detailAttached
        var q = qsRootCached
        if (q == null || !q.isAttachedToWindow) {
            // dev-1118 §19.271：详情浮层显示时 QS 根可能被系统换掉/摘掉；只要详情卡片还在，
            // 就继续用 shade 根维持玻璃，不能把详情目标一起还原。dev-1120：详情关闭后 q 仍指向旧详情根时，
            // 只要新 shade 根在屏就切回去继续套，不要 clearAllQsState 还原 QS 磁贴
            if (!detailAttached && !(root.isAttachedToWindow && root.isShown)) {
                noteQsLost("清根", q, root)
                clearAllQsState()
                return
            }
            q = root
        }
        val ctx = q.context ?: return
        if (!enabled(ctx)) {
            if (qsApplied || qsTileSaved.isNotEmpty() || qsDetailSaved.isNotEmpty() ||
                qsDetailLayers.isNotEmpty() || sliderSaved.isNotEmpty() || sliderActiveDraw.isNotEmpty() ||
                addPanelSaved.isNotEmpty() || editReleasedSaved.isNotEmpty() || addPanelActive || addPanelBlurOn || addPanelNativeOn
            ) {
                noteQsLost("门控关", q, root)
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
        val anyTargetVisible = pdTime(0) {
            qsTileTargets.any {
                it.isAttachedToWindow && it.isShown && it.visibility == View.VISIBLE && visibleFraction(it) > 0.02f
            }
        } || detailAttached
        val rootVisible = q.isShown && q.visibility == View.VISIBLE && q.height >= sh * 0.12f &&
            visibleFraction(q) > 0.05f
        // dev-1210 §19.364 + dev-1211 §19.365：通知中心紧凑态下 qsRootCached(MzQSContainerImpl) 常不可见、旧目标也可能失配
        // （isShown/可见比例不过），但整窗根 NotificationShadeWindowView 在屏（未锁屏、alpha>0.05、在屏比例>0.05 或拖拽中）
        // → 仍视为 QS 可见，避免 enforceQsState 误走 else 分支整批 restoreQsTrans 把下拉动画/已包玻璃打回系统白底。
        // 收起停画仍由 mainQsCollapseReason（窗a/窗移）独立负责；拖拽中整窗根随手指平移不再按 translationY 判隐。
        val shadeCompactVisible = run {
            val sr = root
            val nowT = SystemClock.uptimeMillis()
            val dragging = lastShadeTouchAt > 0L && nowT - lastShadeTouchAt < 500L
            sr.isAttachedToWindow && sr.isShown && sr.visibility == View.VISIBLE && sr.alpha > 0.05f &&
                (visibleFraction(sr) > 0.05f || dragging)
        } && !isKeyguardLocked()
        if (shadeCompactVisible && !rootVisible && !anyTargetVisible) qsCompactVisibleCnt++
        val qsVisible = rootVisible || anyTargetVisible || shadeCompactVisible
        if (qsVisible) {
            val becameVisible = !qsVisibleCached
            val now = SystemClock.uptimeMillis()
            val rootFresh = qsRootCached == null || !qsRootCached!!.isAttachedToWindow
            if (becameVisible) {
                // dev-1225 §19.379：面板重新显示时复位窗口 Surface alpha 记录。Flyme 收起只 setAlpha 到 0.45 后直接隐藏，
                // 下次展开不再 setAlpha(1.0)，不复位会让 lastPanelSurfAlpha 永久停在 <0.5，drawBNativeBlurCenter 每帧走「窗收」
                // 回退快照磨砂（dev-1224 实测 磁快266/滑快83、B因=窗收），系统实时模糊再也不会下发。
                lastPanelSurfAlpha = 1f
                qsExitFadeAlpha = 1f
                qsStableSurfAlpha = 1f
                qsStableSurfAt = 0L
                qsShadeViewAlpha = 1f
                qsVisibleAt = now
                notifFadeAlpha = 1f
                notifFadeAt = 0L
                lastNbvDa = -1
                // dev-1213 §19.367：可见首帧 probe 常赶在面板布局完成前（候选宽高 0/尚未显示）落空，
                // 而连接卡等常驻磁贴系统不会再 setBackground（bg 钩子不触发）→ 白底常驻。
                // dev-1214 §19.368：补探分 3 段（+420/+1120/+1820ms），系统在展开动画后换绑的新实例也能被扫到；
                // 另在 +1200ms 做一次连接卡实测探针（只读，写 连接探= 诊断）。
                // dev-1230 §19.384：展开首帧 probe 常在布局前落空；原来下一次补探要等 +420ms，像素探显示展开+60ms
                // 连接卡仍是 #FFFFFFFF、+150ms 才变玻璃 → 期间露出白卡。改为 +60ms 起连续 3 次早补（+60/+180/+300），
                // 让新实例在首两帧内被包上玻璃。
                qsPostExpandProbeAt = now + 520L
                qsPostExpandLeft = 1
                qsConnProbeAt = now + 1200L
            }
            // dev-1175：全树 probeQsNow 只在面板展开/根切换/详情返回时做一次；滚动回收（旧磁贴滑出导致
            // 无可见目标）不再触发 9000 节点全树 BFS——由 background setter 事件钩子 + sweepQsVisibleTiles
            // 定向补扫负责，避免滚动期单次 277ms 的 UI 线程阻塞。
            // dev-1251 §19.408：重新展开且缓存玻璃有效时不跑全树 probeQsNow，首帧直接 applyQsTrans；
            // 新实例由 setBackground/onDraw 钩子与定向补扫接管，避免每次下拉阻塞 70~200ms。
            val cacheSkip = becameVisible && !qsNeedProbe && !rootFresh && qsCacheUsable()
            if (cacheSkip) qsCacheSkipCnt++
            if ((qsNeedProbe || (becameVisible && !cacheSkip) || rootFresh) &&
                now - lastImmediateProbeAt >= 120L
            ) {
                qsNeedProbe = false
                lastImmediateProbeAt = now
                runCatching { probeQsNow() }
            }
            if (qsPostExpandProbeAt > 0L && now >= qsPostExpandProbeAt) {
                qsPostExpandProbeAt = 0L
                if (!qsScrollBusy(now, detailAttached)) {
                    val gapOk = now - lastImmediateProbeAt >= 60L
                    if (gapOk) {
                        lastImmediateProbeAt = now
                        runCatching { probeQsNow() }
                        if (qsPostExpandLeft > 0) {
                            qsPostExpandLeft--
                            qsPostExpandProbeAt = now + 120L
                        }
                    } else {
                        qsPostExpandProbeAt = now + 120L
                    }
                } else {
                    qsPostExpandProbeAt = now + 200L
                }
            }
            if (qsConnProbeAt > 0L && now >= qsConnProbeAt) {
                qsConnProbeAt = 0L
                runCatching { connectivityDiagProbe(now) }
            }
            val staleTiles = pdTime(1) {
                qsTileTargets.none {
                    it.isAttachedToWindow && it.isShown && visibleFraction(it) > 0.02f
                }
            }
            if (staleTiles && qsScrollBusy(now, detailAttached) && now - lastProbeSkipAt >= 120L) {
                lastProbeSkipAt = now
                qsProbeSkipCnt++
            }
            qsVisibleCached = true
            qsHiddenParked = false
            val editActive = pdTime(2) { updateQsEditMode() }
            // dev-1380 §19.551：收纳列表 fling 窗口内暂停 preDraw 的主扫/紧补（保留过态 applyQsTrans），
            // 停稳首帧放开节流并立即补扫一次；底扫/包裹恢复由既有钩子与停稳 settle 保证。
            // dev-1381 §19.552：窗口取值提前到 mark 循环之前，停稳首帧同时放开编辑扫描节流。
            val storageRollPre = isStorageRollRecent() && isStoragePanelAgslPauseActive()
            if (!storageRollPre && storageRollPreSkipped) {
                storageRollPreSkipped = false
                lastQsSweepAt = 0L
                qsTightLastAt = 0L
                qsTightWinCnt = 0
                lastEditSweepAt = 0L
                storageRollRescanKickCnt.incrementAndGet()
            }
            if (storageRollPre) storageRollPreSkipped = true
            runCatching { sampleStandalonePanel(now, root) }
            if (addPanelActive && !editActive) {
                // dev-1179：退出编辑立刻装回编辑前的玻璃 Drawable；裸底磁贴由 qsNeedProbe 下一帧重包
                restoreAddPanelTiles()
            }
            // dev-1256 §19.413：展开通知中心时局部补扫顶部 compact 连接卡/紧凑滑块，补进目标后统一套玻璃；
            // 不恢复 9000 节点全树 BFS，且仍受隐藏不重包/态保/收起保玻璃约束。
            if (becameVisible) runCatching { scanCompactQsHeader(root, now) }
            if (editActive && qsTileTargets.isNotEmpty()) {
                pdTime(3) { for (tv in qsTileTargets.toList()) markEditGlassTile(tv) }
            }
            pdTime(4) { applyQsTrans() }
            if (editActive && qsTileTargets.isNotEmpty()) {
                // 防 applyQsTrans 或钩子在边界帧重新包回非可见玻璃，并补齐背景被系统替换的可见块。
                // dev-1381 §19.552：滚动降载窗口内延后到停稳首帧补做。
                if (storageRollPre) editRollMarkSkipCnt.incrementAndGet()
                else pdTime(3) { for (tv in qsTileTargets.toList()) markEditGlassTile(tv) }
            }
            if (editActive) pdTime(5) { sweepEditVisibleTiles(now, storageRollPre) }
            // dev-1209 §19.363：系统重建紧凑 QS 磁贴宿主后旧目标失配，可见但无玻璃时自动节流补扫，不等用户点一下
            if (!editActive) {
                if (storageRollPre) storageRollTightSkipCnt.incrementAndGet()
                else runCatching { pdTime(7) { tightRescanVisibleQs(now, becameVisible) } }
            }
            val sBusyNow = qsScrollBusy(now, detailAttached)
            pdFrameBusy = sBusyNow
            // dev-1280 §19.437：用户要求随拉随显示——主 QS 磁贴/滑块在竖屏始终整块绘制（见 drawMedia/滑块），
            // 不再等停稳后补刷新；这里保留忙状态给滚动统计。
            qsScrollBusyPrev = sBusyNow
            if (sBusyNow) {
                qsScrollFrames++
                val last = lastQsFrameAt
                if (last > 0L) {
                    val dt = now - last
                    if (dt in 1L..500L) {
                        qsFrameMsSum += dt
                        if (dt > qsFrameMsMax) qsFrameMsMax = dt
                        // 超过 24ms（约 60Hz 下丢 1 帧以上）记为卡帧
                        if (dt > 24L) qsJankFrames++
                        val bi = when {
                            dt < 12L -> 0
                            dt < 17L -> 1
                            dt < 24L -> 2
                            dt < 34L -> 3
                            dt < 50L -> 4
                            dt < 100L -> 5
                            else -> 6
                        }
                        scrollHist[bi]++
                        if (dt >= 50L) {
                            slowFrameInfo = "${dt}ms 预${lastPreDrawUs / 1000}ms" +
                                " 编${if (editActive) 1 else 0} 玻绘${pdMediaN} B糊${pdBBlurN}"
                        }
                        if (editActive) {
                            editScrollFrames++
                            editFrameMsSum += dt
                            if (dt > editFrameMsMax) editFrameMsMax = dt
                            if (dt > 24L) editJankFrames++
                        }
                        if (qsEditMode || standaloneWasShown) recordEditSessionFrame(dt)
                    }
                }
            }
            lastQsFrameAt = now
            if (storageRollPre) storageRollSweepSkipCnt.incrementAndGet()
            else runCatching { pdTime(6) { sweepQsVisibleTiles(now) } }
            // dev-1373 §19.544：120ms 节流清理 detached 托管目标（O(n) 轻量，只读 attached 标志）。
            if (now - lastQsPruneAt >= 120L) {
                lastQsPruneAt = now
                runCatching { pruneDetachedQsTargets("扫") }
            }
            if (editExitUntilAt > 0L && !qsEditMode) {
                runCatching { maybeKickEditExitLayoutRecovery(now) }
            }
            // dev-1110：只在隐藏→可见这一帧补一次 invalidate；不再每帧 preDraw 重绘所有滑块（之前会形成常驻重绘循环）
            if (becameVisible) {
                runCatching { firstExpandWrapSweep("首展") }
                mainHandler.postDelayed({ runCatching { firstExpandWrapSweep("首展+80") } }, 80L)
                mainHandler.postDelayed({ runCatching { firstExpandWrapSweep("首展+220") } }, 220L)
            }
            if (becameVisible) {
                for (sv in qsSliderTargets) runCatching { sv.invalidate() }
                for (dv in qsDetailTargets) runCatching { dv.invalidate() }
            }
            val touchAgo = now - lastShadeTouchAt
            val recent = lastShadeTouchAt > 0L && touchAgo < 3000L
            // dev-1170：手指按住/滑动期间不再定时全树 probeQs（原先触摸窗内每 180ms 全树 BFS 一次，
            // 「添加磁贴」这类几十块磁贴的列表上下滑动时会造成周期性卡顿）。树结构变化/新磁贴露头仍由
            // qsNeedProbe、becameVisible、staleTiles 立刻补扫；抬手 400ms 后按 900/1500ms 节奏补扫。
            val touching = lastShadeTouchAt > 0L && touchAgo in 0L..400L
            val minGap = if (recent) 900L else 1500L
            if (!touching && !forceRescan && now - lastQsProbeAt >= minGap) {
                scheduleQsRescan(if (recent) 300L else 800L)
            }
        } else {
            qsVisibleCached = false
            // dev-1225 §19.379：面板不可见后清掉收起残留的窗口 Surface alpha。
            // dev-1226 §19.380：路线A 动画期不再按窗 alpha 停模糊，这里在面板确认隐藏时统一注销主 QS 系统模糊区，
            // 避免收起后 VRI 模糊区残留（此时磁贴不再 draw，不会再重武装）。
            lastPanelSurfAlpha = 1f
            qsExitFadeAlpha = 1f
            qsStableSurfAlpha = 1f
            qsStableSurfAt = 0L
            qsShadeViewAlpha = 1f
            qsVisibleAt = 0L
            notifFadeAlpha = 1f
            notifFadeAt = 0L
            lastNbvDa = -1
            // dev-1319 §19.478：隐藏后先留玻璃口径不变，但注销主 QS 模糊区只在首次进入隐藏态执行一次；
            // 之后通知栏根每次 preDraw 再进这里只清缓存/记诊断，不再重复扫 bBlurCache + 全部模块模糊 Drawable。
            if (!qsHiddenParked) {
                qsHiddenParked = true
                runCatching { parkAllQsBBlur("收隐") }
            }
            qsNeedProbe = false
            lastQsFrameAt = 0L
            if (editExitUntilAt > 0L) {
                cancelEditExitRecovery(if (isKeyguardLocked()) "锁/收" else "收")
            }
            if (qsApplied || qsTileSaved.isNotEmpty() || qsDetailSaved.isNotEmpty() ||
                sliderSaved.isNotEmpty() || sliderActiveDraw.isNotEmpty() ||
                addPanelSaved.isNotEmpty() || editReleasedSaved.isNotEmpty() || addPanelActive || addPanelBlurOn || addPanelNativeOn
            ) {
                // dev-1215 §19.369：用户口径「隐藏后先不撤除玻璃，让系统自己隐藏」——面板收起/隐藏时保留我们的玻璃，
                // 不再 restoreQsTrans() 还原系统白底；下次下拉出现时背景已是 MediaGlassDrawable，第一帧就是玻璃，
                // 不会出现「出现瞬间还是白底再等补探才变」。仍保留 noteQsLost 快照用于诊断（因=不可见留玻）。
                // 还原只留给门控关（功能关）、清根（QS 根被销毁）、关闭开关等路径。
                runCatching { pruneDetachedQsTargets("收隐") }
                noteQsLost("不可见留玻", q, root)
            }
        }
    }

    private fun clearAllQsState() {
        // dev-1110：QS 根被系统销毁/换新时也要还原并松手，避免旧 View/Drawable 被强引用泄漏
        if (qsApplied || qsTileSaved.isNotEmpty() || qsDetailSaved.isNotEmpty() ||
            qsDetailLayers.isNotEmpty() || sliderSaved.isNotEmpty() || sliderActiveDraw.isNotEmpty() ||
            addPanelSaved.isNotEmpty() || editReleasedSaved.isNotEmpty() || addPanelActive || addPanelBlurOn || addPanelNativeOn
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
        qsHiddenParked = false
        qsTightLastAt = 0L
        qsTightWinCnt = 0
        qsTightLastAt = 0L
        qsPostExpandProbeAt = 0L
        qsPostExpandLeft = 0
        qsConnProbeAt = 0L
        detailWasActive = false
        qsNeedProbe = true
        detachQsPreDraw()
        mainHandler.removeCallbacks(detailWatch)
        detailWatchPosted = false
        mainHandler.removeCallbacks(qsRescanRunnable)
        mainHandler.removeCallbacks(editExitRecoveryRunnable)
        mainHandler.removeCallbacks(editExitLayoutRunnable)
        editExitRecoveryStep = 0
        editExitUntilAt = 0L
        editExitHookUntilAt = 0L
        editExitMediaReplacePending.clear()
        editExitStateInfo = "清根"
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
        // dev-1257 §19.414：宿主自身若仍是白底，也清透明并记账，避免盖住/透白玻璃层。
        runCatching {
            val hb = host.background
            if (hb != null && hb !is MediaGlassDrawable && !detailAncBgSaved.containsKey(host) &&
                isDetailSubstrateDrawable(hb)
            ) {
                detailAncBgSaved[host] = hb
                detailAncGlassCleared[host] = true
                host.background = android.graphics.drawable.ColorDrawable(0)
            }
        }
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
        recordDetailLayerEvent(layer, "加层")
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
            if (isLandscapeGeometry(v) && isQsTouchChain(v)) {
                landAddEvent(
                    SystemClock.elapsedRealtime(),
                    "触QS raw=${"%.0f".format(ev.rawX)},${"%.0f".format(ev.rawY)} ${v.javaClass.simpleName.take(18)}"
                )
            }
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
            // dev-1208 §19.362：回收后把已不可见的过渡玻璃宿主还原原背景（可见的保留，ghost remove 时另还原）。
            runCatching { restoreTransitGlass() }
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

    /** dev-1230 §19.385：形变 TransitionAnimator 的浅白底改为通知 tint，alpha 取原 alpha 与 tint alpha 的较小值（本次 #AAFFFFFF→#4F1B5E93）。 */
    private fun morphAnimReplacementColor(orig: Int, ctx: android.content.Context?): Int {
        val t = notifStyleTint(ctx)
        val a = minOf((orig ushr 24) and 0xFF, (t ushr 24) and 0xFF)
        return (a shl 24) or (t and 0x00FFFFFF)
    }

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

    /** dev-1207 §19.361：v 是否位于通知/Q S 主窗（NotificationShadeWindowView / qsRootCached）子树内。 */
    private fun isInShadeQsWindow(v: View): Boolean {
        val sh = qsShadeRootCached
        val qr = qsRootCached
        var cur: View? = v
        var g = 0
        while (cur != null && g < 14) {
            if (cur === sh || cur === qr) return true
            if (cur.javaClass.name.contains("NotificationShadeWindowView")) return true
            cur = cur.parent as? View
            g++
        }
        return false
    }

    /** View.setBackground 钩子入口：只处理详情形变容器，避开 QS 磁贴和按压 Ripple。 */
    private fun registerDetailSubstrateBackground(v: View, d: Drawable?, why: String) {
        if (!isDetailSubstrateView(v)) return
        if (d is MediaGlassDrawable) return
        // dev-1208 §19.362：宿主若已登记过渡玻璃、但系统又写回普通背景 → 先摘登记，下面按新背景重判。
        if (isTransitGlassHost(v)) {
            val cur0 = runCatching { v.background }.getOrNull()
            if (cur0 !is MediaGlassDrawable) {
                transitHostSet.remove(v)
                transitBgSaved.remove(v)
                transitGhostOrigBg.remove(v)
            }
        }
        // dev-1155 §19.308：关闭恢复后（whiteSwapSuppressed=true）不再接管，避免关闭还原链把原背景又包成玻璃。
        if (whiteSwapSuppressed) return
        if (!inDetailMorphPeriod() && !isTraceInteractionWindow()) return
        val bg = d ?: runCatching { v.background }.getOrNull() ?: return
        // dev-1208 §19.362：撤销 dev-1207 的 isInShadeQsWindow 早退 —— QS 整窗/桌面弹窗/详情形变层全部由
        // 过渡玻璃接管（MediaGlassDrawable + GlassStyle 共用设置），不再染紫粉、也不再露系统白底。
        if (attachTransitGlass(v, "sub:$why")) return
        // 非近白底（如已是系统透明底）：保持原样，不写颜色。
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
                val keepAnim = synchronized(morphAnimKeep) { morphAnimKeep.contains(d) }
                val stk = runCatching { traceCallerStack(14) }.getOrDefault("")
                if (!tracked && !keepAnim) {
                    if (!inDetailMorphPeriod() && !isTraceInteractionWindow()) return@beforeLbl
                    val g = gestureDownAt
                    val now = SystemClock.uptimeMillis()
                    if (g > 0L && now - g !in 120L..12000L && !inDetailMorphPeriod()) return@beforeLbl
                    if (!isDetailMorphStack(stk)) return@beforeLbl
                }
                // dev-1230 §19.385：仅放行 TransitionAnimator/AnimatedDialog 形变栈的浅白 setColor（之前 morphWriteEnabled=false 只读），
                // 其余 morphWriteEnabled=false 口径不变；写入的原色登记在 morphTintOrig，收尾照旧恢复。
                val animStack = keepAnim || ((stk.contains("TransitionAnimator") || stk.contains("AnimatedDialog")) &&
                    isDetailMorphStack(stk))
                val nc = if (animStack) morphAnimReplacementColor(c, lastUiCtx) else morphReplacementColor(c, lastUiCtx)
                if ((nc and 0x00FFFFFF) == (c and 0x00FFFFFF)) return@beforeLbl
                if (!morphWriteEnabled && !animStack) {
                    if (morphTintLogged.incrementAndGet() <= 24) {
                        traceKey("morphro frame #%08X candidate=#%08X %s tracked=%d".format(
                            c, nc, d.javaClass.simpleName, if (tracked) 1 else 0
                        ))
                    }
                    return@beforeLbl
                }
                synchronized(morphTintOrig) { if (!morphTintOrig.containsKey(d)) morphTintOrig[d] = c }
                if (animStack) synchronized(morphAnimKeep) { morphAnimKeep.add(d) }
                p.args?.let { if (it.isNotEmpty()) it[0] = nc }
                morphTintSwapCnt++
                if (animStack && !morphWriteEnabled) morphAnimSwapCnt.incrementAndGet()
                if (morphTintLogged.incrementAndGet() <= 24) {
                    traceKey("morphcolor frame #%08X->#%08X %s n=%d tracked=%d${if (animStack) " anim=1" else ""}".format(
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
     * dev-1208 §19.362：形变 substrate 层统一接管入口（替换 dev-1154 的 #74D9A9E3 换色写入）。
     * 把宿主背景换成 MediaGlassDrawable（玻璃参数全读 GlassStyle 共用设置），动画期直接画折射玻璃；
     * 只有本系统玻璃走不通时才回退原背景（由 MediaGlassDrawable.drawOrigOnly 兜底）。
     */
    private fun applyDetailMorphTree(d: Drawable?, tag: String, owner: View?): Int {
        if (owner == null) return 0
        if (!transitBgEligible(owner.background ?: d)) return 0
        val now = SystemClock.uptimeMillis()
        val phase = detailMorphPhase(tag, now)
        if (!attachTransitGlass(owner, "$tag $phase")) return 0
        val n = detailMorphSwapCnt.incrementAndGet()
        if (phase.startsWith("动画中")) detailMorphAnimCnt.incrementAndGet()
        else if (phase.startsWith("动画后")) detailMorphLateCnt.incrementAndGet()
        // dev-1165 §19.318：命中同步写 summary 配色=（保留旧字段兼容，内容为过渡玻璃挂载）。
        gapDmorphTxt = "$tag $phase 过渡玻璃 挂${transitAttachCnt.get()} ${viewTraceId(owner)} n=$n".take(150)
        if (detailMorphLoggedCnt.incrementAndGet() <= 32) {
            val o = owner
            val root = runCatching { o.rootView }.getOrNull()
            val ostate = " ${if (o.isAttachedToWindow) "att1" else "att0"} ${o.width}x${o.height}" +
                " root=${root?.javaClass?.simpleName?.take(18) ?: "-"}"
            traceKey("dmorph $tag $phase tglass ${viewTraceId(o)} n=$n$ostate")
        }
        return 1
    }

    // ===== dev-1208 §19.362：过渡玻璃统一入口（形变/弹窗/QS 过渡/ghost/间隙白卡共用） =====

    /** 过渡兜底/平涂统一读 GlassStyle 共用设置（磨砂开=liveTint，否则 snapshotTint；随浓度/清透度/自定义色变化）。 */
    private fun transitTintColor(ctx: android.content.Context?): Int = notifStyleTint(ctx)

    /** 该 View 是否已登记为过渡玻璃宿主（形变层/系统弹窗/QS 过渡层/ghost/间隙卡）。 */
    private fun isTransitGlassHost(v: View): Boolean =
        runCatching { transitHostSet.contains(v) }.getOrDefault(false)

    private fun transitTintTxt(v: View): String = "#%08X".format(transitTintColor(v.context))

    /** 背景是否是可接管的近白形变底（Gradient/Color/包装内层）；已是玻璃 / Ripple / 非近白一律不接。 */
    private fun transitBgEligible(d: Drawable?): Boolean {
        if (d == null) return false
        if (d is MediaGlassDrawable) return false
        if (d is android.graphics.drawable.RippleDrawable) return false
        var hit = false
        runCatching {
            forEachMutableColorDrawable(d) { inner ->
                val col = runCatching { collectDrawableColor(inner) }.getOrNull()
                if (col != null && isMorphSubstrateColor(col)) hit = true
            }
        }
        return hit
    }

    /**
     * dev-1208：把过渡宿主（LaunchableFrameLayout 形变层 / 系统弹窗 / QS 过渡层 / ghost 快照 / 间隙白卡）的
     * 背景换成 MediaGlassDrawable(host, orig, null)。原背景记进 transitBgSaved（ghost 走 origOverride 记 transitGhostOrigBg）。
     * 返回 true 表示已接管或已是玻璃（不重复包）。
     */
    private fun attachTransitGlass(v: View, why: String, origOverride: Drawable? = null): Boolean {
        if (inTransitWrap && inTransitWrapHost === v) return false
        if (v.javaClass.name.contains("MediaGlassLayerView")) return false
        val bgNow = runCatching { v.background }.getOrNull()
        if (bgNow is MediaGlassDrawable) return false
        val cur = origOverride ?: bgNow ?: return false
        if (cur is MediaGlassDrawable) return false
        if (origOverride == null && !transitBgEligible(cur)) return false
        inTransitWrap = true
        inTransitWrapHost = v
        try {
            val d = MediaGlassDrawable(v, cur, null, transitTintColor(v.context))
            if (origOverride == null) transitBgSaved[v] = cur
            else transitGhostOrigBg[v] = cur
            val ok = runCatching { v.background = d }.isSuccess
            if (!ok) {
                if (origOverride == null) transitBgSaved.remove(v) else transitGhostOrigBg.remove(v)
                transitFailCnt.incrementAndGet()
                return false
            }
            transitHostSet.add(v)
            val n = transitAttachCnt.incrementAndGet()
            transitGlassInfo = ("挂$n $why ${viewTraceId(v)} ${v.width}x${v.height} " +
                "原=${cur.javaClass.simpleName.take(20)} 兜=${transitTintTxt(v)}").take(160)
            if (transitLoggedCnt.incrementAndGet() <= 28) {
                traceKey("tglass 挂 $why ${viewTraceId(v)} ${v.width}x${v.height} " +
                    "原=${cur.javaClass.simpleName.take(24)} att=${if (v.isAttachedToWindow) 1 else 0} n=$n")
            }
            runCatching { v.invalidate() }
            return true
        } catch (t: Throwable) {
            transitFailCnt.incrementAndGet()
            return false
        } finally {
            inTransitWrap = false
            inTransitWrapHost = null
        }
    }

    /** 记录过渡玻璃实际绘制成功/未画（供诊断区分「挂上但没画出来」）。 */
    private fun noteTransitDraw(host: View, ok: Boolean, why: String) {
        if (ok) {
            transitDrawOkCnt.incrementAndGet()
            return
        }
        val n = transitDrawMissCnt.incrementAndGet()
        if (transitDrawMissLogged.incrementAndGet() <= 16) {
            traceKey("tglass 未画 $why ${viewTraceId(host)} ${host.width}x${host.height} n=$n")
        }
    }

    /**
     * dev-1208：关闭/回收后把仍存活但已不可见的过渡宿主还原原背景（可见的继续保留玻璃，避免收窗途中闪白）；
     * 背景已被系统换掉的宿主直接摘登记。
     */
    private fun restoreTransitGlass() {
        if (transitHostSet.isEmpty()) return
        var restored = 0
        val dead = ArrayList<View>()
        for (v in transitHostSet.toList()) {
            val cur = runCatching { v.background }.getOrNull()
            if (cur !is MediaGlassDrawable) { dead.add(v); continue }
            val alive = runCatching { v.isAttachedToWindow && v.isShown }.getOrDefault(false)
            if (alive) continue
            val orig = transitBgSaved[v] ?: transitGhostOrigBg[v]
            if (orig != null) {
                inTransitWrap = true
                inTransitWrapHost = v
                runCatching { v.background = orig; v.invalidate() }
                inTransitWrap = false
                inTransitWrapHost = null
                restored++
                transitRestoreCnt.incrementAndGet()
            }
            dead.add(v)
        }
        for (v in dead) {
            transitHostSet.remove(v)
            transitBgSaved.remove(v)
            transitGhostOrigBg.remove(v)
        }
        if (restored > 0) traceKey("tglass 释 n=$restored 留=${transitHostSet.size}")
    }

    /** ghost remove：把它从过渡宿主登记里摘掉并还原原快照背景。 */
    private fun detachTransitGlass(v: View, why: String) {
        if (!isTransitGlassHost(v)) return
        val cur = runCatching { v.background }.getOrNull()
        val orig = transitBgSaved[v] ?: transitGhostOrigBg[v]
        if (cur is MediaGlassDrawable && orig != null) {
            inTransitWrap = true
            inTransitWrapHost = v
            runCatching { v.background = orig }
            inTransitWrap = false
            inTransitWrapHost = null
        }
        transitHostSet.remove(v)
        transitBgSaved.remove(v)
        transitGhostOrigBg.remove(v)
        transitRestoreCnt.incrementAndGet()
        if (transitLoggedCnt.incrementAndGet() <= 28) {
            traceKey("tglass 释 $why ${viewTraceId(v)} ${v.width}x${v.height}")
        }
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

    /**
     * dev-1208 §19.362：间隙白卡不再平涂紫粉 → 直接把背景换成过渡玻璃（MediaGlassDrawable）。
     * 失败/非近白/已是玻璃都返回 0，保持原背景。
     */
    private fun applyGapWhiteOne(v: View, stage: String): Int {
        val bg = runCatching { v.background }.getOrNull() ?: return 0
        if (bg is MediaGlassDrawable) return 0
        if (!transitBgEligible(bg)) return 0
        if (!attachTransitGlass(v, "gap:$stage")) return 0
        val n = gapWhiteSwapCnt.incrementAndGet()
        gapWhiteInfo = "$stage ${viewTraceId(v)} ${v.width}x${v.height} 过渡玻璃".take(160)
        if (gapWhiteLoggedCnt.incrementAndGet() <= 16) {
            traceKey("gapwhite ${gapWhiteInfo.take(180)} n=$n")
        }
        return 1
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

    /** dev-1267 §19.424：只读父链探针——从连接卡磁贴/滑块向上打印最多 9 层祖先的类名、resName、尺寸、显隐、背景类型与颜色值。 */
    private fun qsParentChainTxt(start: View, maxUp: Int = 9): String {
        val sb = StringBuilder()
        var p: View? = start
        var d = 0
        while (p != null && d <= maxUp) {
            val v = p
            val bg = runCatching { v.background }.getOrNull()
            val bgTxt = when (bg) {
                null -> "null"
                is MediaGlassDrawable -> "MG"
                is android.graphics.drawable.ColorDrawable -> "Color#%08X".format(runCatching { bg.color }.getOrDefault(0))
                is android.graphics.drawable.GradientDrawable -> "Grad${runCatching { collectDrawableColor(bg) }.getOrNull()?.let { "#%08X".format(it) } ?: ""}"
                else -> bg.javaClass.simpleName.take(14)
            }
            val loc = IntArray(2)
            runCatching { v.getLocationOnScreen(loc) }
            if (d > 0) sb.append(" ^ ")
            sb.append("${v.javaClass.simpleName.take(18)}:${resName(v).ifBlank { "-" }.take(16)} ")
                .append("${v.width}x${v.height}@${loc[0]},${loc[1]} ")
                .append("sh=${if (v.isShown) 1 else 0} v=${if (v.visibility == View.VISIBLE) 1 else 0} ")
                .append("f=${(visibleFraction(v) * 100).toInt()} bg=$bgTxt")
            p = v.parent as? View
            d++
        }
        return sb.toString()
    }

    /**
     * dev-1214 §19.368：展开后只读实测探针——扫整窗根下类名/资源名含 connectivity 的节点（≤1600 节点），
     * 记录在屏连接卡真实承载层：类名/resName/矩形/isShown/scale/可见比例/背景/是否在目标名单/未包原因。
     * 只读不改任何背景、不包玻璃。
     */
    private fun connectivityDiagProbe(now: Long) {
        try {
            val sr = pickShadeWindowRoot() ?: return
            val q = ArrayDeque<Pair<View, Int>>()
            q.add(sr to 0)
            var n = 0
            val sb = StringBuilder()
            var hits = 0
            var visConnTile: View? = null
            var visConnWrap: View? = null
            while (q.isNotEmpty() && n < 1600 && hits < 6) {
                val (v, dep) = q.removeFirst()
                n++
                val cn = v.javaClass.simpleName
                val rn = runCatching { resName(v) }.getOrDefault("")
                val lcn = cn.lowercase()
                val lrn = rn.lowercase()
                if (lcn.contains("connectivity") || lrn.contains("connectivity")) {
                    val w = v.width
                    val h = v.height
                    if (w >= 80 && h >= 80) {
                        val loc = IntArray(2)
                        runCatching { v.getLocationOnScreen(loc) }
                        val cur = v.background
                        val col = runCatching { collectDrawableColor(cur) }.getOrNull()
                        val inT = qsTileTargets.any { it === v }
                        val belowGlass = qsTileTargets.any { k ->
                            k.background is MediaGlassDrawable && isDescendantOf(v, k)
                        }
                        // dev-1269 §19.426：探针+1200 时 QS 可能已收起(sh=0但f>0)，不能要求 isShown；取可见比例最高的在屏候选。
                        if (lcn.contains("connectivityqstileview") &&
                            (visConnTile == null || visibleFraction(v) > visibleFraction(visConnTile!!))) visConnTile = v
                        if (lrn.contains("connectivity_tile") &&
                            (visConnWrap == null || visibleFraction(v) > visibleFraction(visConnWrap!!))) visConnWrap = v
                        val reason = if (cur is MediaGlassDrawable) "已包" else qsWrapRejectReason(v, cur)
                        sb.append("${cn.take(20)}:${rn.ifBlank { "-" }.take(16)} ${w}x$h@${loc[0]},${loc[1]} ")
                            .append("sh=${if (v.isShown) 1 else 0} s=${"%.2f".format(v.scaleX)} f=${(visibleFraction(v) * 100).toInt()} ")
                            .append("bg=${cur?.javaClass?.simpleName?.take(14) ?: "-"}${col?.let { "#%08X".format(it) } ?: ""} ")
                            .append("目=${if (inT) 1 else 0}${if (belowGlass) "/下有玻" else ""} 拒=$reason；")
                        hits++
                    }
                }
                if (dep < 40 && v is ViewGroup) {
                    val lim = minOf(v.childCount, 32)
                    for (i in 0 until lim) (v.getChildAt(i) as? View)?.let { q.add(it to (dep + 1)) }
                }
            }
            qsConnProbeInfo = ("展开+1200 扫${n} 中${hits}: " + sb.toString()).take(620)
            if (hits == 0) qsConnProbeInfo = "展开+1200 扫${n}(含截断?) 无Connectivity节点"
            // dev-1267 §19.424：记录连接卡磁贴父链与第一条滑块父链，只读
            val pp = StringBuilder()
            // dev-1268 §19.425：改为抓扫描中实际在屏(sh=1)的 ConnectivityQSTileViewImpl 及其 connectivity_tile 祖先，避免抓到回收态旧磁贴。
            val tileRoot = visConnTile
            if (tileRoot != null) pp.append("可见连磁[").append(qsParentChainTxt(tileRoot, 6)).append("]")
            if (visConnWrap != null) pp.append(" | 可见卡片容器[").append(qsParentChainTxt(visConnWrap, 4)).append("]")
            val sliderV = qsSliderTargets.firstOrNull { it.isAttachedToWindow && it.height >= 100 }
                ?: runCatching {
                    var found: View? = null
                    val sq = ArrayDeque<View>()
                    sq.add(sr)
                    var sn = 0
                    while (sq.isNotEmpty() && sn < 800 && found == null) {
                        val x = sq.removeFirst(); sn++
                        if (x.javaClass.simpleName.contains("ToggleSeekBar")) { found = x; break }
                        if (x is ViewGroup) for (i in 0 until minOf(x.childCount, 32)) (x.getChildAt(i) as? View)?.let { sq.add(it) }
                    }
                    found
                }.getOrNull()
            if (sliderV != null) pp.append(" || 滑[").append(qsParentChainTxt(sliderV, 7)).append("]")
            qsParentProbeInfo = pp.toString()
        } catch (t: Throwable) {
            qsConnProbeInfo = "连接探异常:${t.javaClass.simpleName}"
        }
    }

    /** dev-1157/1158 §19.310/311：间隙段「含被排除子树」全树只读白底扫描。dev-1159 §19.312：每根 2000/总 6000，顺序 详情根→磁贴子树→其余，命中写 summary 白树探=，异常写 树异=。 */
    /** dev-1230 §19.384：容器子树（≤3 层）里是否已有 MediaGlassDrawable（父容器 bg=null 不算裸底）。 */
    private fun qsChildHasMediaGlass(v: View, depth: Int): Boolean {
        if (depth > 3 || v !is ViewGroup) return false
        val lim = minOf(v.childCount, 12)
        for (i in 0 until lim) {
            val c = v.getChildAt(i) ?: continue
            if (runCatching { c.background is MediaGlassDrawable }.getOrDefault(false)) return true
            if (qsChildHasMediaGlass(c, depth + 1)) return true
        }
        return false
    }

    /** dev-1231 §19.386：容器子树里是滑块（BrightnessSliderView/SeekBar，玻璃由 onDraw 钩子直接画，bg 本来为 null）。 */
    private fun qsChildHasSlider(v: View, depth: Int): Boolean {
        if (depth > 3 || v !is ViewGroup) return false
        val lim = minOf(v.childCount, 12)
        for (i in 0 until lim) {
            val c = v.getChildAt(i) ?: continue
            val cn = c.javaClass.simpleName
            if (cn.contains("BrightnessSliderView") || cn.contains("SliderView") || cn.contains("SeekBar") ||
                qsSliderTargets.any { it === c }) return true
            if (qsChildHasSlider(c, depth + 1)) return true
        }
        return false
    }

    private fun gapExcludedTreeProbe(stage: String) {
        try {
            val isClose = stage.startsWith("回收")
            val roots = collectWhiteTreeRoots()
            if (roots.isEmpty()) return
            val dm = runCatching { android.content.res.Resources.getSystem().displayMetrics }.getOrNull()
            val winArea = maxOf(1L, (dm?.widthPixels ?: 1080).toLong() * (dm?.heightPixels ?: 2400))
            val minArea = winArea * 1L / 100L
            // dev-1214 §19.368：取面积最大的 Connectivity 目标并上爬到最外层 Connectivity 宿主——
            // 旧逻辑取名单里第一个（可能是 isShown=false 的内层 ConnectivityQSTile），外层白卡 ConnectivityQSTileViewImpl 扫不到。
            val tileCand = qsTileTargets.filter {
                it.isAttachedToWindow && it.javaClass.simpleName.contains("Connectivity")
            }.maxByOrNull { it.width.toLong() * it.height.toLong() }
            var tileRoot: View? = tileCand
            if (tileCand != null) {
                var curV: View = tileCand
                var up = 0
                while (up < 4) {
                    val pv = curV.parent as? View ?: break
                    val pn = pv.javaClass.simpleName.lowercase()
                    val pr = runCatching { resName(pv) }.getOrDefault("").lowercase()
                    if (!pn.contains("connectivity") && !pr.contains("connectivity")) break
                    tileRoot = pv
                    curV = pv
                    up++
                }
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
                            // dev-1227 §19.381：可见主 QS 磁贴/滑块未包玻璃时冻结现场。
                            val cn0 = v.javaClass.simpleName
                            val qsLike = qsTileTargets.contains(v) || qsSliderTargets.contains(v) ||
                                cn0.contains("QSTile") || cn0.contains("Connectivity") ||
                                cn0.contains("SeekBar") || cn0.contains("Slider")
                            // dev-1229 §19.383：滑块玻璃由 onDraw 前后钩子直接画，不设 View.background（bg=null 正常）；
                            // 02:08:30 诊断 因=扫描:展开+260 是 BrightnessSliderView bg=null 的误报，滑块不参与该背景判定。
                            val isSliderLike = isSliderBarView(v) || qsSliderTargets.any { it === v } ||
                                cn0.contains("BrightnessSliderView") || cn0.contains("SliderView")
                            // dev-1230 §19.384：UnifiedQSTileView 等父容器 bg=null 正常（玻璃在子 SquareQSTileViewImpl 上）。
                            val childHasGlass = qsChildHasMediaGlass(v, 0)
                            val childHasSlider = qsChildHasSlider(v, 0)
                            if (qsLike && !isSliderLike && !childHasGlass && !childHasSlider && v.background !is MediaGlassDrawable) {
                                noteQsWhiteFreeze(v, null, 1f, "扫描:$stage")
                            }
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
        // dev-1227 §19.381：MediaGlassDrawable 会反射 orig 的原始白色（#FFFFFFFF）造成白树探误报，直接跳过。
        if (d is MediaGlassDrawable) return null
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
                val col = if (v.background is MediaGlassDrawable) null
                    else runCatching { collectDrawableColor(v.background) }.getOrNull()
                val bg = if (v.background is MediaGlassDrawable) "MediaGlassDrawable"
                    else if (col != null) "#%08X".format(col) else bgDesc(v.background).replace(' ', '_').take(18)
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

    /** dev-1195：记录 Flyme ghost 转场层 add/remove；只保留最近 12 条，供收起面板后导出。 */
    private fun recordGhostEvent(event: String, desc: String) {
        val line = "${traceWall()} $event ${desc.take(150)}".take(220)
        synchronized(ghostEvents) {
            ghostEvents.addLast(line)
            while (ghostEvents.size > 12) ghostEvents.removeFirst()
        }
    }

    private fun ghostEventSummary(): String {
        val hist = synchronized(ghostEvents) { ghostEvents.joinToString("｜") }
        return if (hist.isBlank()) "" else " ghost史=[${hist.take(620)}]"
    }

    /** dev-1208 §19.362：过渡玻璃接管汇总（挂/释/败/画成/未画 + 最近宿主）。 */
    private fun transitGlassSummary(): String {
        if (transitAttachCnt.get() == 0 && transitRestoreCnt.get() == 0 && transitGlassInfo.isBlank()) return ""
        return " 过渡玻璃=挂${transitAttachCnt.get()}/释${transitRestoreCnt.get()}/败${transitFailCnt.get()}" +
            "/画${transitDrawOkCnt.get()}/未${transitDrawMissCnt.get()}/重绘${dialogGlassRedrawCnt.get()}" +
            (if (transitGlassInfo.isNotBlank()) " 末[${transitGlassInfo.take(150)}]" else "") +
            " 留${transitHostSet.size}"
    }

    private fun ghostDesc(v: View?): String {
        if (v == null) return "-"
        val bg = v.background
        val loc = IntArray(2)
        runCatching { v.getLocationOnScreen(loc) }
        return "${v.javaClass.simpleName} ${v.width}x${v.height}" +
            "@${loc.getOrNull(0) ?: 0},${loc.getOrNull(1) ?: 0} a=${v.alpha}" +
            " bg=${bg?.javaClass?.simpleName ?: "-"}"
    }

    /** dev-1208 §19.362：纯 Drawable 的 overlay ghost（无 View 宿主可挂玻璃）保留滤色兜底，但颜色改读 GlassStyle 共用设置。 */
    private fun ghostTintOne(d: Drawable?, ctx: android.content.Context?): Int {
        if (d == null) return 0
        var n = 0
        runCatching {
            when (d) {
                is android.graphics.drawable.LayerDrawable ->
                    for (i in 0 until d.numberOfLayers) n += ghostTintOne(d.getDrawable(i), ctx)
                is android.graphics.drawable.DrawableWrapper -> n += ghostTintOne(d.drawable, ctx)
            }
        }
        runCatching {
            if (d.colorFilter == null) {
                d.colorFilter = android.graphics.PorterDuffColorFilter(
                    transitTintColor(ctx), android.graphics.PorterDuff.Mode.SRC_IN
                )
                synchronized(ghostTintedDrawables) { ghostTintedDrawables.add(d) }
                n++
            }
        }
        return n
    }

    private fun ghostTintDrawable(d: Drawable, where: String): Int {
        val ctx = lastUiCtx ?: Hooks.currentApplication()
        val applied = runCatching { ghostTintOne(d, ctx) }.getOrDefault(0)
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

    /**
     * dev-1231 §19.387：过渡玻璃接管 ghost 后，内层原 WrappedDrawable 仍保留 1169 §19.322 的 SRC_IN 滤色兜底；
     * 只在 MediaGlassDrawable 已挂但 drawMedia 未画成、回退 orig 时生效，正常玻璃绘制路径不受影响。
     */
    private fun ghostTintMediaOrig(d: Drawable?, where: String): Int {
        val m = d as? MediaGlassDrawable ?: return 0
        val orig = m.orig
        if (orig.colorFilter != null) return 0
        runCatching {
            val ctx = lastUiCtx ?: Hooks.currentApplication()
            orig.colorFilter = android.graphics.PorterDuffColorFilter(
                transitTintColor(ctx), android.graphics.PorterDuff.Mode.SRC_IN
            )
            traceKey("ghost兜 $where orig=${orig.javaClass.simpleName.take(24)} 色=#%08X".format(transitTintColor(ctx)))
            return 1
        }
        return 0
    }

    /**
     * dev-1208 §19.362：overlay 里的 ghost 视图（bg 类名含 GhostedViewTransition）不再染紫粉滤镜，
     * 直接把 ghost 视图背景换成我们的过渡玻璃（MediaGlassDrawable，原 WrappedDrawable 快照留作 fallback）。
     */
    private fun ghostTintUnit(v: View?, where: String): Boolean {
        val bg = v?.background ?: return false
        if (!isGhostBgDrawable(bg)) return false
        val firstSeen = synchronized(ghostSeenViews) { ghostSeenViews.add(v) }
        if (firstSeen) {
            ghostSeenCnt.incrementAndGet()
            recordGhostEvent("ghost加", "$where ${ghostDesc(v)}")
        }
        val already = isTransitGlassHost(v) && bg is MediaGlassDrawable
        val wrapped = already ||
            runCatching { attachTransitGlass(v, "ghost:$where", origOverride = bg) }.getOrDefault(false)
        if (wrapped) {
            ghostTintCnt.incrementAndGet()
            runCatching { ghostTintMediaOrig(v?.background, "ghost:$where") }
        }
        if (wrapped || firstSeen) {
            runCatching {
                val loc = IntArray(2); runCatching { v!!.getLocationOnScreen(loc) }
                val vw = v!!
                ghostTintTxt = ("见${ghostSeenCnt.get()}/玻${ghostTintCnt.get()}/${if (already) "已" else "新"} " +
                    "${bg.javaClass.name.take(48)} ${vw.width}x${vw.height}@${loc[0]},${loc[1]} $where").take(200)
                if (!already) {
                    traceKey("ghost玻 $where ${vw.width}x${vw.height}@${loc[0]},${loc[1]} " +
                        "原=${bg.javaClass.simpleName.take(24)} 兜=${transitTintTxt(vw)}")
                }
            }
        }
        return wrapped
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

    /**
     * dev-1218 §19.372：主 QS 磁贴只读像素探——只在 展开+600 一拍，后台单发 PixelCopy，
     * 只抓连接卡/方块磁贴小区域（不抓整窗），统计平均色/角点/局部标准差，判「中性灰平 / 偏设置色 / 空 / 有纹理」。
     * 安全约束沿用 §19.316 并更严：createBitmap/PixelCopy.request/统计/回收全在后台线程（bc-tilepx 执行、bc-gappx2 回调），
     * 全局互斥 + 1200ms 节流；600ms 超时只报 tmo 不 recycle、不重试；任何失败只写 tilePxInfo。
     */
    private fun gapTilePxProbe(stage: String) {
        runCatching {
            val now = SystemClock.uptimeMillis()
            if (now - tilePxLastAt < 180L) return
            val conn = qsTileTargets.firstOrNull {
                it.javaClass.simpleName.contains("Connectivity") && it.isAttachedToWindow
            }
            val tiles = ArrayList<View>()
            if (conn != null) tiles.add(conn)
            for (t in qsTileTargets) {
                if (tiles.size >= 3) break
                if (t !== conn && t.isAttachedToWindow && t.javaClass.simpleName.contains("Square")) tiles.add(t)
            }
            // dev-1241：一并采样可见通知卡 NBV 区域，主面板白卡也能被 PixelCopy 看见（仍限制小区域、后台单发）。
            val nbs = runCatching {
                synchronized(observedNotifBackgrounds) { observedNotifBackgrounds.toList() }
            }.getOrDefault(emptyList())
            for (nb in nbs) {
                if (tiles.size >= 5) break
                if (nb.isAttachedToWindow && nb.isShown && nb.width >= 150 && nb.height >= 60) tiles.add(nb)
            }
            if (tiles.isEmpty()) { tilePxInfo = "$stage skip-notile"; return }
            if (!tilePxBusy.compareAndSet(false, true)) { tilePxInfo = "$stage skip-busy"; return }
            tilePxLastAt = now
            val root = tiles[0].rootView
            val win = runCatching { findWindowOf(root) }.getOrNull()
            if (win == null) {
                tilePxBusy.set(false)
                tilePxInfo = "$stage nowin"
                return
            }
            val dec = runCatching { win.decorView }.getOrNull()
            val wloc = IntArray(2); runCatching { dec?.getLocationOnScreen(wloc) }
            val jobs = ArrayList<Array<Any>>()
            for (t in tiles) {
                val loc = IntArray(2); runCatching { t.getLocationOnScreen(loc) }
                val l = loc[0] - wloc[0]; val tp = loc[1] - wloc[1]
                val w = t.width; val h = t.height
                if (w < 120 || h < 120) continue
                val tag = when {
                    t === conn -> "连"
                    t.javaClass.name.contains("NotificationBackground") -> "通"
                    else -> "方"
                }
                jobs.add(arrayOf(tag, l, tp, l + w, tp + h))
            }
            if (jobs.isEmpty()) {
                tilePxBusy.set(false)
                tilePxInfo = "$stage skip-small"
                return
            }
            tilePxExec.execute { gapTilePxShotBg(stage, win, jobs) }
        }
    }

    /** dev-1218 §19.372：磁贴像素探后台抓图/统计（绝不回主线程；超时不 recycle 交 GC）。 */
    private fun gapTilePxShotBg(stage: String, win: android.view.Window, jobs: ArrayList<Array<Any>>) {
        val parts = ArrayList<String>()
        try {
            for (j in jobs) {
                val tag = j[0] as String
                val l = j[1] as Int; val tp = j[2] as Int; val r = j[3] as Int; val b = j[4] as Int
                val ww = r - l; val hh = b - tp
                var bmp: android.graphics.Bitmap? = null
                var recycleOk = true
                try {
                    val bm = runCatching {
                        android.graphics.Bitmap.createBitmap(ww, hh, android.graphics.Bitmap.Config.ARGB_8888)
                    }.getOrNull()
                    if (bm == null) { parts.add("$tag bmp=null"); continue }
                    bmp = bm
                    val latch = java.util.concurrent.CountDownLatch(1)
                    val codeRef = java.util.concurrent.atomic.AtomicInteger(-1)
                    var bad = false
                    runCatching {
                        android.view.PixelCopy.request(
                            win, android.graphics.Rect(l, tp, r, b), bm,
                            { code -> codeRef.set(code); latch.countDown() }, tilePxCbHandler
                        )
                    }.onFailure { e ->
                        bad = true
                        parts.add("$tag fail:${e.javaClass.simpleName}:${(e.message ?: "").take(48)}")
                    }
                    if (bad) continue
                    val arrived = runCatching { latch.await(600L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
                    if (!arrived) {
                        recycleOk = false
                        parts.add("$tag ${ww}x$hh tmo")
                        continue
                    }
                    val code = codeRef.get()
                    if (code == android.view.PixelCopy.SUCCESS) {
                        parts.add("$tag ${ww}x$hh " + gapTilePxStat(bm))
                    } else {
                        parts.add("$tag fail:code=$code")
                    }
                } finally {
                    if (recycleOk) runCatching { bmp?.recycle() }
                }
            }
            tilePxInfo = ("$stage " + parts.joinToString("; ")).take(296)
            val key = tilePxInfo.take(140)
            val olds = tilePxHist.split(" || ").filter { it.isNotBlank() && it.take(140) != key }
            tilePxHist = (olds + key).takeLast(4).joinToString(" || ")
        } catch (t: Throwable) {
            tilePxInfo = "$stage err:${t.javaClass.simpleName}".take(80)
        } finally {
            tilePxBusy.set(false)
        }
    }

    /** dev-1218 §19.372：磁贴小图统计（抽样网格，非逐行）。 */
    private fun gapTilePxStat(bmp: android.graphics.Bitmap): String {
        val w = bmp.width; val h = bmp.height
        val stepX = (w / 12).coerceAtLeast(1); val stepY = (h / 12).coerceAtLeast(1)
        var sr = 0L; var sg = 0L; var sb = 0L; var sl = 0.0; var sl2 = 0.0
        var n = 0; var nz = 0
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val c = bmp.getPixel(x, y)
                val a = c ushr 24 and 255
                if (a > 16) {
                    val r = (c ushr 16 and 255) * a / 255
                    val g = (c ushr 8 and 255) * a / 255
                    val bb = (c and 255) * a / 255
                    val lum = 0.299 * r + 0.587 * g + 0.114 * bb
                    sr += r; sg += g; sb += bb; sl += lum; sl2 += lum * lum; nz++
                }
                n++
                x += stepX
            }
            y += stepY
        }
        if (n == 0 || nz == 0) return "空(全透明)"
        val ar = (sr / nz).toInt(); val ag = (sg / nz).toInt(); val ab = (sb / nz).toInt()
        val mean = sl / nz
        val sd = kotlin.math.sqrt((sl2 / nz - mean * mean).coerceAtLeast(0.0))
        val ins = (minOf(w, h) / 8).coerceAtLeast(1)
        fun hex(px: Int, py: Int): String {
            val c = bmp.getPixel(px.coerceIn(0, w - 1), py.coerceIn(0, h - 1))
            val a = c ushr 24 and 255
            val r = (c ushr 16 and 255) * a / 255
            val g = (c ushr 8 and 255) * a / 255
            val bb = (c and 255) * a / 255
            return "#%02X%02X%02X".format(r, g, bb)
        }
        val ctr = hex(w / 2, h / 2)
        val c1 = hex(ins, ins); val c2 = hex(w - ins, ins); val c3 = hex(ins, h - ins); val c4 = hex(w - ins, h - ins)
        val nzPct = nz * 100 / n
        val judge = when {
            nzPct < 5 -> "空"
            mean > 232.0 && sd < 6.0 -> "白底"
            sd < 3.0 -> if (ar - ab >= 12) "偏设置色" else "中性灰平"
            else -> "有纹理"
        }
        return "c=#%02X%02X%02X sd=%.1f nz=%d%% 中=$ctr 角=$c1/$c2/$c3/$c4 判=$judge"
            .format(ar, ag, ab, sd, nzPct)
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
                    // dev-1241 §19.398：展开 +110/+310/+520/+600 四拍采样磁贴+通知卡区域，白卡也能留像素证据。
                    if (d == 110L || d == 310L || d == 520L || d == 600L) runCatching { gapTilePxProbe("展开+$d") }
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
        var skipAnim = 0
        inMorphDirectApply = true
        try {
            for ((d, orig) in copy) {
                // dev-1231 §19.387：形变栈改过 tint 的 Drawable 不还原白色，且保留在 keep 清单里直到下一次 DOWN；
                // 这样收起阶段系统再对该 Drawable setColor(#AAFFFFFF) 也会被 hook 改回 tint。
                if (synchronized(morphAnimKeep) { morphAnimKeep.contains(d) }) { skipAnim++; continue }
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
        traceKey("morphcolor restore n=${copy.size} ok=$ok skipAnim=$skipAnim swaps=$morphTintSwapCnt")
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
    /** dev-1235 §19.392：系统换底瞬间的 QS 磁贴独立重包入口（不等触摸窗口/诊断开关）。 */
    private fun quickRewrapQsOnBgSet(v: View, d: Drawable?) {
        if (d == null || d is MediaGlassDrawable) return
        // dev-1252 §19.409：隐藏期不重包；dev-1253 §19.410：展开首帧 qsVisibleCached 尚未翻转但磁贴已 isShown 时允许重包。
        if (!qsVisibleCached && !v.isShown) { qsHiddenNoWrapCnt++; return }
        if (inQsBgRewrap || isTransitWrapHost(v) || inViewWhiteSwap || inMorphDirectApply || inMzBlurCreate) return
        if (isDetailGlassHost(v) || isTransitGlassHost(v)) return
        val cn = v.javaClass.simpleName
        val isTileHost = cn.contains("ConnectivityQSTile") || cn.contains("QSTileViewImpl") ||
            cn.contains("SquareQSTile") || cn.contains("QsMediaView") ||
            cn.contains("DeviceCenterQSTile")
        if (!isTileHost) return
        val dcn = runCatching { d.javaClass.simpleName }.getOrDefault("")
        val rewrappable = d is android.graphics.drawable.RippleDrawable ||
            dcn.contains("SmoothCorner") || isQsLightCardDrawable(d)
        if (!rewrappable) return
        mainHandler.post {
            if (inQsBgRewrap) return@post
            inQsBgRewrap = true
            try {
                if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) return@post
                if (v.width in 1 until 120 || v.height in 1 until 120) return@post
                val cur = v.background
                if (cur is MediaGlassDrawable) return@post
                if (wrapQsTile(v, cur)) {
                    if (ripWrapLoggedCnt.incrementAndGet() <= 12) {
                        traceKey("ripwrap ${viewTraceId(v)} ${v.width}x${v.height} cur=${bgDesc(cur)}".take(200))
                    }
                } else if (v is android.view.ViewGroup) {
                    wrapCoveringLightDescendants(v)
                }
            } finally { inQsBgRewrap = false }
        }
    }

    private fun hookViewBackgroundSource(): Int {
        val fn = Hooks.hookFn ?: return 0
        return runCatching {
            val m = View::class.java.getDeclaredMethod("setBackgroundDrawable", Drawable::class.java)
            fn(m, null) { p ->
                if (qsBgBlockedFlag.get() == true) {
                    qsBgBlockedFlag.set(false)
                    return@fn
                }
                if (inViewWhiteSwap || inWinBgClear || inMzBlurCreate) return@fn
                val v = p.thisObject as? View ?: return@fn
                val d = p.args?.getOrNull(0) as? Drawable ?: return@fn
                // dev-1231 §19.386：长按详情时系统把 QS 磁贴背景换成 RippleDrawable(#FFFFFFFF)，一直没被包回，
                // 形变源磁贴/ghost 就是白卡。post 到主线程等系统写入完成后立即重包回 MediaGlassDrawable。
                runCatching {
                    if (!inQsBgRewrap && d !is MediaGlassDrawable &&
                        v.isAttachedToWindow && v.visibility == View.VISIBLE && v.isShown) {
                        val cnR = v.javaClass.simpleName
                        val isTileHost = cnR.contains("ConnectivityQSTile") || cnR.contains("QSTileViewImpl") ||
                            cnR.contains("SquareQSTile") || cnR.contains("QsMediaView") ||
                            cnR.contains("DeviceCenterQSTile")
                        val cnD = runCatching { d.javaClass.simpleName }.getOrDefault("")
                        val rewrappable = d is android.graphics.drawable.RippleDrawable ||
                            cnD.contains("SmoothCorner") || isQsLightCardDrawable(d)
                        if (isTileHost && rewrappable &&
                            !isDetailGlassHost(v) && !isTransitGlassHost(v) &&
                            v.width >= 120 && v.height >= 60
                        ) {
                            mainHandler.post {
                                if (inQsBgRewrap) return@post
                                // dev-1252 §19.409：隐藏态不再 post 重包；dev-1253 §19.410：展开首帧已 isShown 的磁贴放行重包。
                                if (!qsVisibleCached && !v.isShown) { qsHiddenNoWrapCnt++; return@post }
                                inQsBgRewrap = true
                                try {
                                    if (v.isAttachedToWindow && v.background !is MediaGlassDrawable) {
                                        val curBg = v.background
                                        if (wrapQsTile(v, curBg)) {
                                            if (ripWrapLoggedCnt.incrementAndGet() <= 12) {
                                                traceKey("ripwrap ${viewTraceId(v)} ${v.width}x${v.height} cur=${bgDesc(curBg)}".take(200))
                                            }
                                        }
                                    }
                                } finally { inQsBgRewrap = false }
                            }
                        }
                    }
                }
                // dev-1228 §19.382：可见 QS 磁贴/滑块被换成非 MediaGlass 背景（Ripple/系统原底）当场冻结。
                runCatching {
                    if (d !is MediaGlassDrawable) {
                        val cn = v.javaClass.simpleName
                        val qsLike = qsTileTargets.contains(v) || qsSliderTargets.contains(v) ||
                            cn.contains("QSTile") || cn.contains("Connectivity") || cn.contains("SeekBar") || cn.contains("Slider")
                        if (qsLike) noteQsWhiteFreeze(v, d, 1f, "换底:${bgDesc(d).take(18)}", bgOverride = d)
                    }
                }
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
                    val args = p.args ?: return@hookMethod
                    val target = args.getOrNull(0)
                    // dev-1221 §19.375：Flyme 收起/回桌面走 SurfaceControl.Transaction.setAlpha(notification_panel_di)，
                    // 不动 View.alpha → dev-1219/1220 的 View.setAlpha 钩子抓不到；这里 alpha 单调降且 <0.5 时主动停 B 模糊区。
                    if (m.name == "setAlpha" && args.size >= 2 && args[1] is Float) {
                        val scn = target?.toString() ?: ""
                        if (scn.contains("notification_panel")) {
                            val raw = args[1] as Float
                            // dev-1294 §19.449：SurfaceControl 面板 alpha 尾段接管（清洗版）
                            // 1) 按 Surface 名称字符串分槽（display/scrim 多路互不覆盖）；2) 记录系统原始前值；
                            // 3) 补尾期间系统后续下降/0 快照一律覆盖为模块当前 alpha，只有 raw 明显回升(>start+0.05)才取消。
                            val key = scn.substringBefore("/@").take(96)
                            val prevRaw = panelPrevRaw[key] ?: lastPanelSurfAlpha
                            val prev = prevRaw
                            var a = raw
                            val nowTail = SystemClock.uptimeMillis()
                            val st = panelTails[key]
                            if (st != null) {
                                if (raw > st.start + 0.05f) {
                                    panelTails.remove(key, st)
                                } else {
                                    if (target != null) st.sc = target
                                    a = st.alpha
                                    args[1] = a
                                }
                            } else if (raw < prevRaw - 0.0005f && raw <= 0.30f &&
                                prevRaw > 0.05f && prevRaw < 0.75f && target != null) {
                                val gen = panelTailSeq.incrementAndGet()
                                val ns = PanelTail(panelShortName(key), target, prevRaw, gen)
                                ns.at = nowTail
                                panelTails[key] = ns
                                a = prevRaw
                                args[1] = a
                                ensurePanelTailDriver()
                            }
                            if (kotlin.math.abs(raw - prevRaw) > 0.02f) {
                                probeFade("sc源", "${panelShortName(key)} raw=${"%.2f".format(raw)} prev=${"%.2f".format(prevRaw)}")
                            }
                            panelPrevRaw[key] = raw
                            lastPanelSurfAlpha = a
                            if (kotlin.math.abs(a - prev) > 0.001f) probeFade("scA", "a=${"%.2f".format(a)}")
                            val nowF = SystemClock.uptimeMillis()
                            if (qsVisibleCached) {
                                val age = nowF - qsVisibleAt
                                if (a > prev + 0.0005f) {
                                    // 展开方向：不复位成淡出，只把当前值记为稳定基线（Flyme 展开可能是 0.45 且不再回 1）。
                                    qsExitFadeAlpha = 1f
                                    qsStableSurfAlpha = a.coerceAtLeast(0.05f)
                                    qsStableSurfAt = nowF
                                } else if (a < prev - 0.0005f) {
                                    if (qsVisibleAt == 0L || age < 450L) {
                                        // dev-1241：展开前 450ms 内的下降只当作建立基线，不误判为退场。
                                        qsStableSurfAlpha = minOf(qsStableSurfAlpha, a).coerceAtLeast(0.05f)
                                        qsExitFadeAlpha = 1f
                                        qsStableSurfAt = nowF
                                    } else {
                                        if (qsStableSurfAlpha <= 0.05f) qsStableSurfAlpha = prev.coerceAtLeast(0.05f)
                                        val f = (a / qsStableSurfAlpha.coerceAtLeast(0.05f)).coerceIn(0f, 1f)
                                        qsExitFadeAlpha = minOf(qsExitFadeAlpha, f)
                                        qsStableSurfAt = nowF
                                    }
                                }
                            }
                            // dev-1240：退场不再在 0.5 一刀切停模糊；随 qsExitFadeAlpha 连续降，接近 0 才停。
                            if (a < 0.5f && a <= prev + 0.0005f && exitFadeNow() <= 0.06f) {
                                runCatching { parkAllQsBBlur("收停@窗a${"%.2f".format(a)}") }
                            }
                        } else if (scn.contains("status", ignoreCase = true) &&
                            !scn.contains("notification", ignoreCase = true)
                        ) {
                            // dev-1337：只读记录状态栏相关 Surface alpha，供 LiveCardProbe 的 W2000 取证引用。
                            val rawSb = args[1] as Float
                            val sn = scn.substringBefore("/@").take(48)
                            if (sn != statusBarSurfName ||
                                kotlin.math.abs(rawSb - statusBarSurfAlpha) > 0.005f
                            ) {
                                statusBarSurfName = sn
                                statusBarSurfAlpha = rawSb
                                statusBarSurfAt = SystemClock.uptimeMillis()
                            }
                        }
                    }
                    if (!isTraceInteractionWindow()) return@hookMethod
                    if (sctLoggedCnt.get() >= 24) return@hookMethod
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
        // dev-1230 §19.384：MediaGlassDrawable 反射 orig 的原始 #FFFFFFFF 是误报（与 gapWhiteishColor 同口径）。
        if (d is MediaGlassDrawable) return null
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
                val self = "${cn}:${rn.ifBlank { "-" }}#${Integer.toHexString(System.identityHashCode(v))} ${v.width}x${v.height} " +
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
        // dev-1208 §19.362：兜底平涂不再写死紫粉，统一读 GlassStyle 共用设置（浓度/清透度/自定义色）。
        val fill = transitTintColor(v.context)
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
        recordDetailLayerEvent(layer, "移除")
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

    // dev-1248 §19.405：状态栏/通知栏根容器绝不能被详情祖先染色当成普通 FrameLayout 改底。
    private fun isDetailAncProtected(v: View): Boolean {
        val cn = runCatching { v.javaClass.simpleName }.getOrDefault("").lowercase()
        val rn = runCatching { resName(v) }.getOrDefault("").lowercase()
        return cn.contains("statusbar") || cn.contains("status_bar") ||
            cn.contains("bartransitions") || cn.contains("notificationshadewindow") ||
            cn.contains("statusbarwindow") || cn.contains("mzrootcontainer") ||
            rn.contains("status_bar") || rn.contains("statusbar") || rn == "mz_root_container"
    }

    private fun isOurAncFallbackBg(v: View, d: Drawable?): Boolean {
        val gd = d as? android.graphics.drawable.GradientDrawable ?: return false
        val c = runCatching { gd.color?.defaultColor }.getOrNull() ?: return false
        return runCatching { c == transitTintColor(v.context) }.getOrDefault(false)
    }

    /** dev-1249 §19.406：自愈被旧版详情祖先染色污染的状态栏容器背景，并阻止再次写入。 */
    fun healStatusBarContainer(root: View) {
        runCatching {
            val q = ArrayDeque<View>()
            q.add(root)
            var n = 0
            while (q.isNotEmpty() && n < 80) {
                val v = q.removeFirst(); n++
                val cn = v.javaClass.simpleName.lowercase()
                val rn = runCatching { resName(v) }.getOrDefault("").lowercase()
                if ((rn.contains("status_bar") || cn.contains("statusbar")) && isOurAncFallbackBg(v, v.background)) {
                    inViewWhiteSwap = true
                    try {
                        v.background = android.graphics.drawable.ColorDrawable(0)
                        v.invalidate()
                    } finally { inViewWhiteSwap = false }
                    traceKey("heal statusbar bg ${viewTraceId(v)}")
                }
                if (v is android.view.ViewGroup && v.childCount <= 60) {
                    for (i in 0 until v.childCount) q.add(v.getChildAt(i))
                }
            }
        }
    }

    private fun restoreProtectedDetailAnc() {
        val it = detailAncBgSaved.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (!isDetailAncProtected(e.key)) continue
            runCatching {
                e.key.background = e.value
                e.key.invalidate()
            }
            detailAncGlassCleared.remove(e.key)
            it.remove()
        }
        val itf = detailAncFgSaved.entries.iterator()
        while (itf.hasNext()) {
            val e = itf.next()
            if (!isDetailAncProtected(e.key)) continue
            runCatching {
                e.key.foreground = e.value
                e.key.invalidate()
            }
            itf.remove()
        }
    }

    /**
     * dev-1257 §19.414：系统 ty2020 独立提示窗（耳机音量保护/VolumePanel 白卡）统一玻璃化。
     * addView 当刻尺寸常为 0x0，挂 preDraw 等布局到卡面尺寸后再扫；只处理大面积浅白底 View，
     * 用 MediaGlassDrawable（读 GlassStyle 共用玻璃设置，underlayTint=0）替换原白底；不再用 whiteswap 染粉。
     */
    private fun glassifySystemDialogWindow(root: View, tag: String) {
        if (root.width >= 500 && root.height >= 350) runCatching { glassifyDialogNow(root, tag) }
        if (dialogGlassPreDraw.containsKey(root)) return
        val vto = runCatching { root.viewTreeObserver }.getOrNull() ?: return
        val l = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (!root.isAttachedToWindow) {
                    runCatching { root.viewTreeObserver.removeOnPreDrawListener(this) }
                    dialogGlassPreDraw.remove(root)
                    return true
                }
                if (root.width >= 500 && root.height >= 350 && root.isShown) {
                    runCatching { glassifyDialogNow(root, tag) }
                }
                return true
            }
        }
        dialogGlassPreDraw[root] = l
        runCatching { vto.addOnPreDrawListener(l) }
    }

    /** dev-1260 §19.417：冻结 ty2006/ty2020 弹窗白卡来源：DecorView/PhoneWindow 背景 + 第一个大面积白底 View。 */
    private fun probeDialogWhiteSource(root: View, tag: String, rw: Int, rh: Int) {
        if (!dialogSrcProbed.add(root)) return
        fun fld(o: Any?, name: String): Any? = runCatching {
            var c: Class<*>? = o?.javaClass
            while (true) {
                val cc = c ?: break
                if (cc.name == "java.lang.Object") break
                val f = runCatching { cc.getDeclaredField(name) }.getOrNull()
                if (f != null) {
                    f.isAccessible = true
                    return@runCatching f.get(o)
                }
                c = cc.superclass
            }
            null
        }.getOrNull()
        fun desc(v: View?, d: Drawable?): String {
            if (d == null) return "-"
            val col = runCatching { collectDrawableColor(d) }.getOrNull()?.let { "#%08X".format(it) } ?: "-"
            return "${d.javaClass.simpleName.take(22)}($col)"
        }
        val sb = StringBuilder()
        val wlp = runCatching { root.layoutParams as? android.view.WindowManager.LayoutParams }.getOrNull()
        val wflags = wlp?.flags ?: 0
        val wBlur = (wflags and android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0
        val wBbr = runCatching {
            android.view.WindowManager.LayoutParams::class.java
                .getDeclaredField("blurBehindRadius").apply { isAccessible = true }.getInt(wlp!!)
        }.getOrNull()
        sb.append("$tag ${root.javaClass.simpleName} ${rw}x$rh ")
        sb.append("flags=0x${Integer.toHexString(wflags)} BLUR=$wBlur bbr=${wBbr ?: "-"} ")
        val decRootBg = desc(root, runCatching { root.background }.getOrNull())
        sb.append("根底=$decRootBg ")
        val win = fld(root, "mWindow")
        val winBg = if (win != null) fld(win, "mBackgroundDrawable") as? Drawable
            else fld(root, "mBackgroundDrawable") as? Drawable
        val winRes = if (win != null) fld(win, "mBackgroundResource") else null
        val fallback = fld(root, "mBackgroundFallbackDrawable") as? Drawable
        sb.append("窗底=${desc(root, winBg)} 资源=$winRes 兜=${desc(root, fallback)} ")
        val q = ArrayDeque<Pair<View, Int>>()
        q.add(root to 0)
        var n = 0
        var hits = 0
        val seen = HashSet<View>()
        while (q.isNotEmpty() && n < 180 && hits < 3) {
            val (v, dep) = q.removeFirst()
            n++
            val cn = v.javaClass.simpleName
            val rn = resName(v)
            if (v.visibility == View.VISIBLE && v.width >= rw * 45 / 100 && v.height >= rh * 25 / 100) {
                val bg = runCatching { v.background }.getOrNull()
                if (bg != null && bg !is MediaGlassDrawable && isDetailLightDrawable(bg)) {
                    if (hits < 3) {
                        if (hits > 0) sb.append("；")
                        sb.append("${cn}:${rn.ifBlank { "-" }} ${v.width}x${v.height} bg=${desc(v, bg)}")
                    }
                    hits++
                }
            }
            if (dep < 10 && v is ViewGroup) {
                for (i in 0 until minOf(v.childCount, 16)) {
                    val c = v.getChildAt(i) ?: continue
                    if (seen.add(c) && !c.javaClass.name.contains("MediaGlassLayerView")) q.add(c to dep + 1)
                }
            }
        }
        if (hits == 0) sb.append(" 未命中白底View(扫$n)")
        val line = sb.toString().take(500)
        dialogSrcInfo = line
        traceKey("wsrc $line".take(560))
    }

    private fun glassifyDialogNow(root: View, tag: String) {
        val rw = root.width
        val rh = root.height
        if (rw < 500 || rh < 350) return
        runCatching { probeDialogWhiteSource(root, tag, rw, rh) }
        var n = 0
        var changed = 0
        val q = ArrayDeque<View>()
        q.add(root)
        while (q.isNotEmpty() && n < 240) {
            val v = q.removeFirst()
            n++
            if (v.visibility == View.VISIBLE && v.width >= rw * 45 / 100 && v.height >= rh * 25 / 100) {
                val bg = runCatching { v.background }.getOrNull()
                if (bg != null && bg !is MediaGlassDrawable && !transitBgSaved.containsKey(v) &&
                    isDetailLightDrawable(bg)
                ) {
                    if (runCatching { attachDialogGlassBg(v, bg, tag) }.getOrDefault(false)) changed++
                }
            }
            if (v is ViewGroup) {
                val lim = minOf(v.childCount, 24)
                for (i in 0 until lim) {
                    val c = v.getChildAt(i) ?: continue
                    if (c.javaClass.name.contains("MediaGlassLayerView")) continue
                    q.add(c)
                }
            }
        }
        if (changed > 0) traceKey("dialogglass $tag +$changed ${rw}x${rh}".take(160))
    }

    private fun attachDialogGlassBg(v: View, orig: Drawable, tag: String): Boolean {
        if (orig is MediaGlassDrawable) return false
        if (inTransitWrap && inTransitWrapHost === v) return false
        inTransitWrap = true
        inTransitWrapHost = v
        try {
            val d = MediaGlassDrawable(v, orig, null, 0)
            transitBgSaved[v] = orig
            val ok = runCatching { v.background = d }.isSuccess
            if (!ok) {
                transitBgSaved.remove(v)
                return false
            }
            transitHostSet.add(v)
            val n = transitAttachCnt.incrementAndGet()
            transitGlassInfo = ("挂$n $tag dialog ${viewTraceId(v)} ${v.width}x${v.height} " +
                "原=${orig.javaClass.simpleName.take(20)} 玻=统一").take(160)
            traceKey("tglass 挂 $tag dialog ${viewTraceId(v)} ${v.width}x${v.height}".take(160))
            runCatching { v.invalidate() }
            // dev-1306 §19.462：addView 后的首次 preDraw 还在窗口入场/上屏前，VRI BackgroundBlurDrawable 的模糊区
            // 可能尚未被 SF 接受，背景只画这一次就会长期停在「透明+染色」；补 4 拍重绘，让窗口真正可见后重新提交 B 模糊区。
            for (dly in longArrayOf(48L, 120L, 240L, 420L)) {
                runCatching {
                    v.postDelayed({
                        if (v.isAttachedToWindow && v.background === d) {
                            dialogGlassRedrawCnt.incrementAndGet()
                            v.invalidate()
                        }
                    }, dly)
                }
            }
            return true
        } catch (_: Throwable) {
            transitBgSaved.remove(v)
            return false
        } finally {
            inTransitWrap = false
            inTransitWrapHost = null
        }
    }

    /** dev-1128：撤掉详情卡片外层 LaunchableFrameLayout 等祖先的白底/前景；系统做软件快照动画时让底下真实玻璃窗透出来 */
    private fun clearDetailAncBg(host: View) {
        restoreProtectedDetailAnc()
        var p = host.parent as? View
        var g = 0
        while (p != null && g < 4) {
            val cur = p
            val cn = cur.javaClass.simpleName
            if (isDetailAncProtected(cur)) {
                if (isOurAncFallbackBg(cur, cur.background)) {
                    runCatching {
                        cur.background = android.graphics.drawable.ColorDrawable(0)
                        cur.invalidate()
                        traceKey("heal statusbar bg ${viewTraceId(cur)}")
                    }
                }
                p = cur.parent as? View
                g++
                continue
            }
            if (!cn.contains("DecorView") && (cn.contains("LaunchableFrame") || cn == "FrameLayout" || cn.contains("ConstraintLayout"))) {
                val bg = cur.background
                if (isTransitGlassHost(cur)) {
                    // dev-1208 §19.362：祖先已由过渡玻璃接管；详情玻璃层接手后让位透明，避免两层玻璃叠加。
                    transitHostSet.remove(cur)
                    transitBgSaved.remove(cur)
                    transitGhostOrigBg.remove(cur)
                    inTransitWrap = true
                    inTransitWrapHost = cur
                    runCatching {
                        cur.background = android.graphics.drawable.ColorDrawable(0)
                        cur.invalidate()
                    }
                    inTransitWrap = false
                    inTransitWrapHost = null
                    lastAncFallbackInfo = "${cur.javaClass.simpleName}<-tglass 让位透明"
                    traceAnim("anc ${viewTraceId(cur)}<-tglass clear")
                } else if (bg != null && bg !is MediaGlassDrawable && !detailAncBgSaved.containsKey(cur)) {
                    detailAncBgSaved[cur] = bg
                    detailAncGlassCleared.remove(cur)
                    // dev-1146：暂停对系统旧 Inset/Gradient 树的直接改色，避免动画器状态与恢复链互相覆盖。
                    runCatching {
                        val oldColor = collectDrawableColor(bg)
                            ?.let { "#%08X".format(it) } ?: "-"
                        // dev-1257 §19.414：祖先白底直接清透明，交给详情 MediaGlassLayerView 折射；
                        // 不再平涂紫粉 fallback（白卡/粉卡统一走玻璃折射，不走换色垫底）。
                        detailAncGlassCleared[cur] = true
                        cur.background = android.graphics.drawable.ColorDrawable(0)
                        cur.invalidate()
                        lastAncFallbackInfo = "${cur.javaClass.simpleName}<-${bg.javaClass.simpleName} clear"
                        traceAnim(
                            "anc ${viewTraceId(cur)}<-${bg.javaClass.simpleName} " +
                                "clear oldc=$oldColor"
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
        // dev-1248 §19.405：先兜底还原任何被误登记的状态栏/通知栏根容器。
        restoreProtectedDetailAnc()
        // dev-1141 B3：关闭后延后恢复挂起期间，其它清理路径不得抢先还原，统一交给 closeRestoreRunnable。
        if (closeRestorePending && !force) return
        restoreWindowBgSaved()
        if (detailAncBgSaved.isEmpty() && detailAncFgSaved.isEmpty()) return
        for ((v, bg) in detailAncBgSaved) {
            runCatching {
                transitHostSet.remove(v)
                transitBgSaved.remove(v)
                transitGhostOrigBg.remove(v)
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

    /** dev-1171：类名像 QS 磁贴/媒体磁贴（滚动回收重绑时背景会被系统重设） */
    /** dev-1180：真正承载磁贴背景的叶子节点（排除 UnifiedQSTileView 包装容器）。 */
    private fun isQsTileNode(v: View): Boolean {
        val cn = v.javaClass.simpleName.lowercase()
        val rn = resName(v).lowercase()
        return isQsTileNodeLower(cn, rn)
    }

    private fun isQsTileNodeLower(lcn: String, lrn: String): Boolean {
        val cls = lcn.contains("qstileview") || lcn.contains("connectivityqstile") ||
            lcn.contains("devicecenterqstile") || lcn.contains("qsmediaview") ||
            lcn.endsWith("tileviewimpl")
        return (cls && !lcn.contains("unifiedqstileview")) || lrn.contains("qs_square_tile")
    }

    private fun isQsTileClassName(cn: String): Boolean {
        return isQsTileClassNameLower(cn.lowercase())
    }

    private fun isQsTileClassNameLower(s: String): Boolean {
        return s.contains("qstileview") || s.contains("qsmediaview") ||
            s.contains("connectivityqstile") || s.contains("devicecenterqstile") ||
            s.endsWith("tileviewimpl") || s.contains("qstileviewimpl")
    }

    /** dev-1179：只把真正的编辑页容器/自定义器当锚点，绝不能命中普通 QS 的编辑/完成按钮。 */
    private fun hasAddPanelToken(text: String): Boolean {
        return hasAddPanelTokenLower(text.lowercase())
    }

    private fun hasAddPanelTokenLower(s: String): Boolean {
        if (s.contains("button") || s.contains("done_bt") || s.contains("edit_bt") || s.contains("editbtn")) return false
        return s.contains("qscustomizer") || s.contains("qs_customizer") ||
            s.contains("customizer") || s == "edit_container" || s.contains("edit_container") ||
            s.contains("edit_panel") || s.contains("editpanel") ||
            s.contains("tile_edit") || s.contains("tileedit") || s.contains("tile_editor") ||
            s.contains("add_tile") || s.contains("addtile") ||
            s.contains("available_tile") || s.contains("availabletile")
    }

    /** dev-1184：每次进入编辑页重新统计本局采样/滚动/绘制开销，避免与主 QS 长会话累计混淆。 */
    private fun resetEditPerfCounters() {
        editSampleDrawCnt = 0
        editSampleScaleMissCnt = 0
        editSampleSrcInfo = ""
        editScrollFrames = 0
        editFrameMsSum = 0L
        editJankFrames = 0
        editFrameMsMax = 0L
        editGpuDrawCnt = 0
        editGpuDrawUsSum = 0L
        editGpuDrawUsMax = 0L
        editInvalidateCnt = 0
        editExitActiveCnt = 0
        editExitParkedCnt = 0
        editExitMigratedCnt = 0
        editExitRewrapCnt = 0
        editExitTreeWrapCnt = 0
        editExitLayoutKickCnt = 0
        editExitFinalWrapCnt = 0
        editExitVerifyWrapCnt = 0
        editExitStateInfo = ""
        editExitUntilAt = 0L
        editExitStartAt = 0L
        editExitLastTreePassAt = 0L
        editExitHookUntilAt = 0L
        editExitReplaceCnt = 0
        editExitHookWrapOkCnt = 0
        editExitHookWrapFailCnt = 0
        editExitReplaceStackCnt = 0
        editExitLastStackAt = 0L
        editExitHookStackInfo = ""
        editExitMediaReplacePending.clear()
        synchronized(editExitHookReasonCnt) { editExitHookReasonCnt.clear() }
        editExitRecoveryStep = 0
        mainHandler.removeCallbacks(editExitRecoveryRunnable)
        mainHandler.removeCallbacks(editExitLayoutRunnable)
        editSweepCnt = 0
        editSweepMsSum = 0L
        editSweepMsMax = 0L
        editBgSetCnt = 0
        editBgSetMsSum = 0L
        editBgSetMsMax = 0L
        editBlurMsSum = 0L
        editBlurMsMax = 0L
        editCoatUsSum = 0L
        editCoatUsMax = 0L
        editMissingInfo = ""
        editMaskedTiles.clear()
        editMaskReasonByView.clear()
        editMaskHistory.clear()
        editMaskApplyCnt = 0
        editMaskClearCnt = 0
        editMaskAlphaNow = 0
        editMaskClipNow = 0
        editMaskCloseNow = 0
        editMaskCoverNow = 0
        editMaskHiddenNow = 0
        editMaskClipTotal = 0
        editMaskAlphaTotal = 0
        editMaskCloseTotal = 0
        editMaskCoverTotal = 0
        editMaskHiddenTotal = 0
        editMaskShadowInfo = ""
        editMaskFrozenInfo = ""
        editBoundarySnap = emptyList()
        editBoundarySnapAt = 0L
        editBoundaryInfo = ""
        editBoundaryAt = 0L
        editBoundaryEvalCnt.set(0L)
        editCrossCnt.set(0L)
        editCrossTopCnt.set(0L)
        editCrossBottomCnt.set(0L)
        editCrossAt = 0L
        editCrossLast = ""
        editCrossFrozen = ""
        editCrossHistory.clear()
        editCrossHistAt = 0L
        editBoundaryDrawThrottleAt = 0L
        editPanelSnap = emptyList()
        editPanelInfo = ""
        editPanelFrozenInfo = ""
        editPanelAt = 0L
        editPanelLowerRef = null
        editPanelLowerY = -1
        editPanelScrollY = Integer.MIN_VALUE
        editPanelScrollHistory.clear()
        editPanelScrollHistAt = 0L
        editSessionStartAt = SystemClock.uptimeMillis()
        editLastCloseHistAt = 0L
        editSessionNativeNew = 0
        editEnterCnt = 0
        editMatSummaryInfo = ""
    }

    /** dev-1179：更新 Flyme QS 编辑态锚点（只认 MzQSCustomizer / edit_container）。 */
    private fun updateQsEditMode(
        scanned: Boolean = false,
        anchors: List<View>? = null
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        fun isLiveAnchor(v: View): Boolean =
            v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
                v.alpha > 0.01f && v.width > 0 && v.height > 0 && visibleFraction(v) > 0.02f
        if (scanned) {
            val wasEdit = qsEditMode
            editAnchors.clear()
            anchors.orEmpty().filter { isLiveAnchor(it) }.take(8).forEach {
                editAnchors.add(java.lang.ref.WeakReference(it))
            }
            qsEditCheckAt = now
            qsEditMode = editAnchors.isNotEmpty()
            if (qsEditMode) editModeLastTrueAt = SystemClock.uptimeMillis()
            if (!wasEdit && qsEditMode) {
                clearStrictFrozenSnapshot()
                standaloneWasShown = false
                resetEditPerfCounters()
                editEnterCnt++
                scheduleEditEnterKicks("编锚扫描")
            } else if (wasEdit && !qsEditMode) {
                editEnterLog("编退")
                freezeStrictSessionSnapshot()
                requestEditGfxCapture("编退", "strict")
                onStoragePanelExitRefresh()
            }
            qsEditInfo = editAnchors.take(3).joinToString("；") {
                val v = it.get()
                if (v == null) "" else "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }}"
            }.take(180)
            return qsEditMode
        }
        if (now - qsEditCheckAt < 100L) return qsEditMode
        qsEditCheckAt = now
        val wasEdit = qsEditMode
        val alive = ArrayList<View>(4)
        val it = editAnchors.iterator()
        while (it.hasNext()) {
            val v = it.next().get()
            if (v == null) {
                it.remove()
            } else if (isLiveAnchor(v)) {
                alive.add(v)
            }
        }
        qsEditMode = alive.isNotEmpty()
        if (qsEditMode) editModeLastTrueAt = SystemClock.uptimeMillis()
        if (!wasEdit && qsEditMode) {
            clearStrictFrozenSnapshot()
            standaloneWasShown = false
            resetEditPerfCounters()
            editEnterCnt++
            scheduleEditEnterKicks("编锚轮询")
        } else if (wasEdit && !qsEditMode) {
            editEnterLog("编退")
            freezeStrictSessionSnapshot()
            requestEditGfxCapture("编退轮询", "strict")
            onStoragePanelExitRefresh()
        }
        if (qsEditMode) {
            qsEditInfo = alive.take(3).joinToString("；") {
                "${it.javaClass.simpleName}:${resName(it).ifBlank { "-" }}"
            }.take(180)
        } else if (alive.isEmpty()) {
            qsEditInfo = ""
        }
        return qsEditMode
    }

    private fun isAddPanelBlurDrawable(d: Drawable?): Boolean {
        if (d == null) return false
        if (addPanelNativeBlur.values.any { it === d }) return true
        val n = d.javaClass.name.lowercase()
        return n.contains("backgroundblurdrawable") || n.contains("mzblur")
    }

    /** dev-1181：只有真正在屏可见的编辑磁贴才做系统模糊；屏外/不可见一律不动或恢复原底。 */
    private fun isEditBlurVisible(v: View): Boolean =
        v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
            v.alpha > 0.01f && v.width > 0 && v.height > 0 && visibleFraction(v) > 0.02f

    /** dev-1182：硬可见条件；不包含露出比例，比例由进入/退出迟滞单独判断。 */
    private fun isEditGlassHardVisible(v: View): Boolean =
        v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
            v.alpha > 0.01f && editAncestorAlpha(v) > 0.05f && v.width > 0 && v.height > 0

    /**
     * dev-1182：编辑 AGSL 可见性迟滞。
     * 未跟踪磁贴需露出 ≥5% 才进入；已包玻璃的磁贴降到 ≤2% 才释放，避免边缘滑动反复创建 Drawable。
     */
    private fun editGlassShouldBeActive(v: View): Boolean {
        if (!isEditGlassHardVisible(v)) return false
        val fraction = visibleFraction(v)
        val wasActive = addPanelSaved.containsKey(v) || addPanelTiles.contains(v)
        return if (wasActive) fraction > EDIT_GLASS_EXIT_FRACTION
        else fraction >= EDIT_GLASS_ENTER_FRACTION
    }

    /** dev-1183：编辑页滚动期间（触摸后 450ms 内）暂不阈值释放，停滚后再释放屏外块，避免反复建销。 */
    private fun editScrollTouching(now: Long = SystemClock.uptimeMillis()): Boolean =
        lastShadeTouchAt > 0L && now - lastShadeTouchAt in 0L..450L

    /** dev-1183：编辑页通用磁贴候选——除标准 QS 磁贴类外，兼容添加区/第三方快捷白底块。 */
    private fun isEditTileCandidate(v: View): Boolean {
        if (isQsTileNode(v)) return true
        if (!qsEditMode) return false
        val w = v.width
        val h = v.height
        if (w < 96 || h < 64) return false
        val sw = resourcesDisplayWidth()
        val sh = runCatching {
            qsShadeRootCached?.height?.takeIf { it > 0 }
                ?: qsShadeRootCached?.resources?.displayMetrics?.heightPixels
        }.getOrNull() ?: 2400
        if (w > sw * 0.5f || h > sh * 0.42f) return false
        if (w.toLong() * h.toLong() > sw.toLong() * sh.toLong() * 20L / 100L) return false
        val cn = v.javaClass.simpleName.lowercase()
        val rn = resName(v).lowercase()
        val blocked = arrayOf(
            "slider", "seekbar", "seek", "switch", "button", "imagebutton", "edittext",
            "textview", "remove", "delete", "minus", "close", "done", "title", "handle",
            "indicator", "pager", "divider", "scroll", "recycler"
        )
        if (blocked.any { cn.contains(it) || rn.contains(it) }) return false
        val bg = v.background ?: return false
        if (tileBgSelf.contains(v) || addPanelBgSelf.contains(v)) return false
        val namedTile = cn.contains("tile") || cn.contains("item") || cn.contains("card") ||
            rn.contains("tile") || rn.contains("item") || rn.contains("card")
        val interactive = v.isClickable || v.hasOnClickListeners()
        if (!namedTile && !interactive) return false
        // 纯 ColorDrawable 且不可点击的容器（页面灰底/遮罩）排除；圆角/State/Ripple 等卡片底允许。
        if (bg is android.graphics.drawable.ColorDrawable && !interactive) return false
        // dev-1192：排除「添加」页脚等非磁贴入口，以及装着多块子磁贴的行/网格容器（避免父容器被包后挡整行）。
        if (rn.contains("page_footer") || rn.contains("footer_add") || rn.contains("footeradd")) return false
        if (!isQsTileNode(v) && v is ViewGroup && v.childCount >= 2) {
            var tileishKids = 0
            for (i in 0 until minOf(v.childCount, 16)) {
                val c = v.getChildAt(i) ?: continue
                val ccn = c.javaClass.simpleName.lowercase()
                val crn = resName(c).lowercase()
                if (c.isClickable || crn.contains("tile") || ccn.contains("qstileview")) tileishKids++
            }
            if (tileishKids >= 2) return false
        }
        return true
    }

    /** dev-1183：避免通用候选命中已经被跟踪磁贴的内部子 View。 */
    private fun hasTrackedEditAncestor(v: View): Boolean {
        var p: ViewParent? = v.parent
        var g = 0
        while (p != null && g < 8) {
            if (p is View && (addPanelSaved.containsKey(p) || addPanelTiles.contains(p))) return true
            p = p.parent
            g++
        }
        return false
    }

    /** dev-1190：恢复组合 Drawable 向子 Drawable 写入的 alpha，避免释放/退出后原底仍透明。 */
    private fun resetEditSavedAlpha(st: EditTileSaved?, parkBlur: Boolean = true) {
        if (st == null) return
        (st.composite as? EditAgslOverBlurDrawable)?.forceHidden = false
        runCatching { st.composite?.alpha = 255 }
        runCatching { st.bg?.alpha = 255 }
        runCatching { st.raw?.alpha = 255 }
        // dev-1202 §19.356：拆背景路径绝不能把脱离 View 的 nativeBlur alpha 拉回 255；
        // 先恢复 composite/bg 后最后 park 模糊，防止 EditAgslOverBlurDrawable.setAlpha 覆盖模糊 alpha。
        // dev-1203 §19.357：即使解遮(parkBlur=false)也不直接点亮模糊；模糊保持停用，等下一帧 draw 判定该画再恢复。
        parkBlurDrawable(st.nativeBlur, edit = true)
    }

    // dev-1295：面板 Surface alpha 尾段缓动（单驱动统一 16ms tick，多 Surface 分槽）
    private class PanelTail(val key: String, var sc: Any, val start: Float, val gen: Int) {
        @Volatile var alpha: Float = start
        @Volatile var at: Long = 0L
    }
    private val panelPrevRaw = java.util.concurrent.ConcurrentHashMap<String, Float>()
    private val panelTails = java.util.concurrent.ConcurrentHashMap<String, PanelTail>()
    private val panelTailSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val panelTailDriverOn = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun panelShortName(rawname: String): String {
        val low = rawname.lowercase()
        return when {
            low.contains("dim_layer") -> "dim"
            low.contains("display") -> "display"
            low.contains("scrim") -> "scrim"
            else -> rawname.substringAfter("name=", rawname).substringBefore("#").take(24)
        }
    }

    private fun ensurePanelTailDriver() {
        if (panelTails.isEmpty()) return
        if (panelTailDriverOn.compareAndSet(false, true)) postPanelTailTick()
    }

    private fun postPanelTailTick() {
        runCatching {
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            h.postDelayed({ runCatching { panelTailTick() } }, 16L)
        }.onFailure { panelTails.clear(); panelTailDriverOn.set(false) }
    }

    private fun panelTailTick() {
        if (panelTails.isEmpty()) { panelTailDriverOn.set(false); return }
        val now = SystemClock.uptimeMillis()
        for ((k, st) in panelTails.entries.toList()) {
            val t = ((now - st.at).toFloat() / 220f).coerceIn(0f, 1f)
            val cur = (st.start * (1f - t) * (1f - t)).coerceAtLeast(0f)
            st.alpha = cur
            val ok = runCatching {
                val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
                val tx = txCls.getDeclaredConstructor().newInstance()
                txCls.getMethod("setAlpha", Class.forName("android.view.SurfaceControl"), java.lang.Float.TYPE).invoke(tx, st.sc, cur)
                txCls.getMethod("apply").invoke(tx)
            }.isSuccess
            probeFade("尾[${st.key}]", "a=${"%.2f".format(cur)} t=${"%.2f".format(t)}${if (ok) "" else " 败"}")
            if (!ok || t >= 1f || cur <= 0.002f) {
                panelTails.remove(k, st)
            }
        }
        if (panelTails.isEmpty()) { panelTailDriverOn.set(false); return }
        postPanelTailTick()
    }

    /** dev-1286：锁屏媒体卡祖先链里隐藏的 QS 根容器（mz_qs_root / mz_quick_settings_container）不计入 alpha。 */
    private fun mediaAncestorAlpha(v: View): Float {
        val ownShown = v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
            v.width > 0 && v.height > 0
        var a = 1f
        var cur: View? = v
        var g = 0
        while (cur != null && g < 14) {
            val cn = cur.javaClass.simpleName
            val skip = ownShown && cur !== v &&
                (cn.contains("mz_qs_root", true) || cn.contains("mz_quick_settings_container", true))
            if (!skip) a *= cur.alpha
            cur = cur.parent as? View
            g++
        }
        return a
    }

    private fun editAncestorAlpha(v: View): Float {
        var a = 1f
        var cur: View? = v
        var g = 0
        while (cur != null && g < 14) {
            a *= cur.alpha
            cur = cur.parent as? View
            g++
        }
        return a
    }

    /**
     * dev-1207 §19.361：v 是否位于 QS 编辑页/添加面板容器内（MzQSCustomizer / edit_container / tile_edit / qs_customize）。
     * 编辑页内磁贴不再被「收态」（qsVisibleCached && !qsExpandedCached && addPanelActive）蒙遮：
     * dev-1206 诊断 编遮 收32、编影末 … 收态 f=100 a=1.00，满可见磁贴被蒙成原生白/半透明残影（图四）。
     */
    private fun isInEditContainerHost(v: View): Boolean {
        var cur: ViewParent? = v.parent
        var g = 0
        while (cur != null && g < 14) {
            val pv = cur
            if (pv is View) {
                val cn = pv.javaClass.simpleName.lowercase()
                val rn = runCatching { resName(pv) }.getOrDefault("").lowercase()
                val s = "$cn $rn"
                if (s.contains("qscustomizer") || s.contains("qs_customize") || s.contains("edit_container") ||
                    s.contains("tile_edit") || s.contains("add_tile_panel") || s.contains("addpanel")
                ) return true
            }
            cur = pv.parent
            g++
        }
        return false
    }

    /** dev-1207 §19.361：只读探针——返回祖先链上第一个 alpha≤0.05 的 View 描述（类名/资源名/alpha/层级）。 */
    private fun editAncestorBlockerInfo(v: View): String {
        var cur: View? = v
        var g = 0
        while (cur != null && g < 14) {
            val cv = cur
            if (cv.alpha <= 0.05f) {
                val rn = runCatching { resName(cv) }.getOrDefault("")
                return "${cv.javaClass.simpleName}:${rn.ifBlank { "-" }} a=${"%.2f".format(cv.alpha)} lv$g"
            }
            cur = cv.parent as? View
            g++
        }
        return "-"
    }

    private fun editScrollY(v: View): Int {
        var cur: View? = v
        var g = 0
        while (cur != null && g < 10) {
            val cn = cur.javaClass.name.lowercase()
            if (cn.contains("scrollview") || cn.contains("recyclerview") ||
                cn.contains("viewpager") || cn.contains("unifiedtile")
            ) return cur.scrollY
            cur = cur.parent as? View
            g++
        }
        return 0
    }

    private fun isAncestorOf(ancestor: View, descendant: View): Boolean {
        var p: ViewParent? = descendant.parent
        var g = 0
        while (p != null && g < 14) {
            if (p === ancestor) return true
            p = p.parent
            g++
        }
        return false
    }

    private fun viewGlobalRect(v: View): android.graphics.Rect? {
        val r = android.graphics.Rect()
        return if (v.isAttachedToWindow && v.getGlobalVisibleRect(r) && r.width() > 0 && r.height() > 0) r else null
    }

    /** dev-1191：每轮编辑扫描限量收集可能盖住磁贴的大面板/遮罩层，不做全树高频扫描。 */
    private fun buildEditCoverLayers(): List<EditCoverLayer> {
        val roots = ArrayList<View>()
        fun addRoot(v: View?) {
            if (v == null || !v.isAttachedToWindow || v.visibility != View.VISIBLE) return
            if (roots.none { it === v }) roots.add(v)
        }
        for (ref in editAnchors) {
            val a = ref.get() ?: continue
            var chosen: View = a
            var cur: View? = a
            var g = 0
            while (cur != null && g < 7) {
                val s = (cur.javaClass.name + " " + resName(cur)).lowercase()
                if (s.contains("qs_customize") || s.contains("edit_container") ||
                    s.contains("tile_edit_scroll")
                ) chosen = cur
                cur = cur.parent as? View
                g++
            }
            addRoot(chosen)
        }
        // dev-1192：不再把主 QS 根 qsRootCached 扫进前景覆盖板（误伤 a=1 可见磁贴）。
        if (roots.isEmpty()) return emptyList()

        val out = ArrayList<EditCoverLayer>(12)
        val sw = resourcesDisplayWidth().coerceAtLeast(1)
        for (root in roots.take(3)) {
            val q = ArrayDeque<Pair<View, Int>>()
            val seen = HashSet<Int>()
            q.add(root to 0)
            var n = 0
            while (q.isNotEmpty() && n < 260 && out.size < 12) {
                val (v, dep) = q.removeFirst()
                n++
                if (v !== root && v.visibility == View.VISIBLE && editAncestorAlpha(v) >= 0.5f) {
                    val r = viewGlobalRect(v)
                    if (r != null && r.width() >= sw * 0.55f && r.height() >= 100) {
                        val cn = v.javaClass.simpleName.lowercase()
                        val rn = resName(v).lowercase()
                        val bg = bgDesc(v.background)
                        val bgSolid = !bg.startsWith("null") && !bg.contains("ColorDrawable=#0") &&
                            !bg.contains("#00000000")
                        val namedCover = cn.contains("panel") || cn.contains("sheet") || cn.contains("scrim") ||
                            cn.contains("mask") || rn.contains("panel") || rn.contains("sheet") ||
                            rn.contains("scrim") || rn.contains("mask")
                        val notList = !cn.contains("recyclerview") && !cn.contains("viewpager") &&
                            !cn.contains("unifiedtilelayout") && !rn.contains("tile_edit_scroll")
                        // dev-1192：透明容器（bg=null 且只有 childCount）不算覆盖板，只看实底或明确面板/遮罩命名。
                        if ((bgSolid || namedCover) && notList) {
                            val desc = "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                                "${r.width()}x${r.height()}@${r.left},${r.top} a=${"%.2f".format(v.alpha)} " +
                                "bg=${bg.take(20)}"
                            if (out.none { it.view === v }) out.add(EditCoverLayer(r, desc.take(180), v))
                        }
                    }
                }
                if (dep < 8 && v is ViewGroup) {
                    val cn = minOf(v.childCount, 32)
                    for (i in 0 until cn) {
                        val c = v.getChildAt(i) ?: continue
                        if (seen.add(System.identityHashCode(c))) q.add(c to dep + 1)
                    }
                }
            }
        }
        return out
    }

    private fun drawOrderAbove(tile: View, cover: View): Boolean {
        if (cover.elevation >= tile.elevation + 2f) return true
        if (tile.elevation >= cover.elevation + 2f) return false
        val tileChain = HashSet<View>()
        var p: View? = tile
        while (p != null) {
            tileChain.add(p)
            p = p.parent as? View
        }
        var common: View? = cover
        while (common != null && !tileChain.contains(common)) common = common.parent as? View
        if (common !is ViewGroup) return false
        var tileChild: View = tile
        while (tileChild.parent !== common && tileChild.parent is View) tileChild = tileChild.parent as View
        var coverChild: View = cover
        while (coverChild.parent !== common && coverChild.parent is View) coverChild = coverChild.parent as View
        val ti = common.indexOfChild(tileChild)
        val ci = common.indexOfChild(coverChild)
        return ti >= 0 && ci >= 0 && ci > ti
    }

    private fun findEditCover(v: View, covers: List<EditCoverLayer>?): EditCoverLayer? {
        if (covers.isNullOrEmpty()) return null
        val tr = viewGlobalRect(v) ?: return null
        val tileArea = tr.width().toLong() * tr.height().toLong()
        if (tileArea <= 0) return null
        var best: EditCoverLayer? = null
        var bestArea = 0L
        for (layer in covers) {
            val cv = layer.view
            if (cv === v || isAncestorOf(cv, v) || isAncestorOf(v, cv)) continue
            if (!drawOrderAbove(v, cv)) continue
            val inter = android.graphics.Rect()
            if (!inter.setIntersect(tr, layer.rect)) continue
            val area = inter.width().toLong() * inter.height().toLong()
            if (area < tileArea * 0.72f || area <= bestArea) continue
            best = layer
            bestArea = area
        }
        return best
    }

    /**
     * dev-1190：编辑页上划/父容器淡出/QS 收起时，几何上仍 attached 但视觉应被遮蔽。
     * dev-1191：增加后绘制大面板覆盖判定；只做轻量父链 alpha、裁剪、QS 根位移和限量覆盖层判断。
     * 返回原因前缀：祖a / 裁 / 收a / 收移 / 收态 / 板 / 隐。
     */
    private fun editMaskReason(v: View, covers: List<EditCoverLayer>? = null): String? {
        if (!qsEditMode) return null
        if (!v.isAttachedToWindow || v.visibility != View.VISIBLE || !v.isShown) return "隐"
        var alphaProduct = editAncestorAlpha(v)
        if (alphaProduct <= 0.02f) return "祖a"
        val frac = visibleFraction(v)
        if (v.width >= 96 && v.height >= 64 && frac <= 0.05f) return "裁"
        val root = qsRootCached?.takeIf { it.isAttachedToWindow }
        if (root != null) {
            if (root.alpha <= 0.05f) return "收a"
            val rh = root.height.toFloat()
            if (rh > 0f && kotlin.math.abs(root.translationY) >= rh * 0.18f) return "收移"
        }
        if (qsVisibleCached && !qsExpandedCached && addPanelActive && !isInEditContainerHost(v)) return "收态"
        if (frac > 0.2f) findEditCover(v, covers)?.let { return "板" }
        return null
    }

    private fun editMaskDetail(v: View, reason: String, cover: EditCoverLayer?): String {
        val root = qsRootCached
        val frac = (visibleFraction(v) * 100).toInt()
        val loc = IntArray(2)
        runCatching { v.getLocationOnScreen(loc) }
        return "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
            "${v.width}x${v.height}@${loc.getOrNull(0) ?: 0},${loc.getOrNull(1) ?: 0} f=$frac " +
            "a=${"%.2f".format(editAncestorAlpha(v))} sy=${editScrollY(v)} " +
            "rA=${root?.alpha ?: -1f} ty=${root?.translationY?.toInt() ?: 0} $reason" +
            (if (cover != null) " 盖[${cover.desc.take(120)}]" else "") +
            " bg=${bgDesc(v.background).take(18)}"
    }

    private fun addMaskHistory(line: String) {
        if (editSessionStartAt <= 0L) editSessionStartAt = SystemClock.uptimeMillis()
        val dt = SystemClock.uptimeMillis() - editSessionStartAt
        editMaskHistory.addLast("+${dt}ms $line".take(150))
        while (editMaskHistory.size > 12) editMaskHistory.removeFirst()
    }

    private fun applyEditTileMask(v: View, st: EditTileSaved?, reason: String, cover: EditCoverLayer? = null) {
        if (st?.composite == null) return
        val isNew = editMaskedTiles.add(v)
        editMaskReasonByView[v] = reason
        if (isNew) {
            editMaskApplyCnt++
            when {
                reason.startsWith("祖") -> editMaskAlphaTotal++
                reason == "裁" -> editMaskClipTotal++
                reason.startsWith("收") -> {
                    editMaskCloseTotal++
                    val now = SystemClock.uptimeMillis()
                    if (now - editLastCloseHistAt > 500L) {
                        editLastCloseHistAt = now
                        addMaskHistory("收 $reason ${v.javaClass.simpleName}")
                    }
                }
                reason == "板" -> editMaskCoverTotal++
                else -> editMaskHiddenTotal++
            }
            val frac = visibleFraction(v)
            if (reason != "裁" || frac > 0.2f) {
                addMaskHistory(
                    "藏$reason f=${(frac * 100).toInt()} ${v.javaClass.simpleName}" +
                        (if (cover != null) " 盖${cover.view.javaClass.simpleName}" else "")
                )
            }
            if (frac > 0.2f && (reason == "板" || reason.startsWith("收") || reason.startsWith("祖"))) {
                val detail = editMaskDetail(v, reason, cover)
                editMaskFrozenInfo = if (editMaskFrozenInfo.isBlank()) {
                    detail.take(620)
                } else {
                    (editMaskFrozenInfo + "；" + detail).take(620)
                }
            }
        }
        runCatching {
            (st.composite as? EditAgslOverBlurDrawable)?.forceHidden = true
            // dev-1206 §19.360：不再把 composite.alpha 压 0（否则蒙遮磁贴整块变透明洞=图四「透明残留」）；
            // 只靠 forceHidden 停模糊/停 AGSL，并由组合层改画原底随父级裁剪/覆盖板/alpha 淡出。
            st.nativeBlur?.alpha = 0
            st.nativeBlur?.setVisible(false, false)
            v.invalidate()
        }
    }

    private fun clearEditTileMask(v: View, st: EditTileSaved?) {
        val oldReason = editMaskReasonByView.remove(v)
        if (!editMaskedTiles.remove(v)) return
        editMaskClearCnt++
        if (oldReason != null && (oldReason == "板" || oldReason.startsWith("收") || oldReason.startsWith("祖"))) {
            addMaskHistory("显$oldReason ${v.javaClass.simpleName}")
        }
        resetEditSavedAlpha(st, parkBlur = false)
        runCatching { v.invalidate() }
    }

    private fun syncEditTileMask(v: View, st: EditTileSaved?) {
        if (!qsEditMode || st?.composite == null) return
        val reason = editMaskReason(v)
        if (reason != null) applyEditTileMask(v, st, reason)
        else clearEditTileMask(v, st)
    }

    /** dev-1182：滚出/不可见时恢复系统原底并释放编辑 AGSL/系统模糊记账；系统已换底则只清理记录。 */
    private fun releaseEditGlassTile(v: View) {
        val st = addPanelSaved.remove(v) ?: return
        addPanelTiles.remove(v)
        val releaseReason = editMaskReasonByView.remove(v)
        editMaskedTiles.remove(v)
        if (releaseReason != null && (releaseReason == "板" || releaseReason.startsWith("收"))) {
            addMaskHistory("释$releaseReason ${v.javaClass.simpleName}")
        }
        resetEditSavedAlpha(st)
        addPanelBlurSig = ""
        // dev-1192：按编辑前原底回迁——原底是主 QS 玻璃的恢复玻璃并回迁名单；原底为白的恢复原底且不进主 QS 名单。
        if (st.bg is MediaGlassDrawable) {
            // dev-1373 §19.544：仅仍 attached 且名单未满（128）时回插，detached 旧实例不进名单/凭据表。
            if (v.isAttachedToWindow) {
                qsTileSaved[v] = st.raw
                if (qsTileTargets.size < 128 && qsTileTargets.none { it === v }) qsTileTargets.add(v)
            }
        } else {
            qsTileSaved.remove(v)
            if (!isQsTileNode(v)) qsTileTargets.remove(v)
        }
        val restoreBg = st.bg ?: st.raw
        val ownBackground = v.background === st.composite
        if (restoreBg != null && ownBackground) {
            tileBgSelf.add(v)
            addPanelBgSelf.add(v)
            try {
                runCatching { v.background = restoreBg }
                runCatching { v.invalidate() }
                editGlassReleaseCnt++
            } finally {
                addPanelBgSelf.remove(v)
                tileBgSelf.remove(v)
            }
        }
    }

    /**
     * dev-1192：编辑页材质严格跟随「玻璃质感」（对齐通知卡/胶囊配置源）：
     * - 透明/纹理：不创建、不挂载 BackgroundBlurDrawable，组合层只画整面 AGSL（edgeOnly=false，纹理走 ripple）；
     * - 磨砂：下层 BackgroundBlurDrawable 实时系统模糊（半径 radiusDp、颜色 liveTint、圆角随磁贴），
     *   上层只画 edgeOnly=true AGSL 四周边缘带 + Qyin 光感，不铺 drawFrostedFace 快照模糊中心。
     * 切换材质档位或系统中途换底时在此重建组合层；退出/释放统一恢复 [EditTileSaved.bg]（编辑前原底）。
     */
    private fun markEditGlassTile(v: View) {
        if (!qsEditMode) return
        val ctx = v.context ?: return
        val wantFrosted = runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val existing = addPanelSaved[v]
        if (!isEditGlassHardVisible(v)) {
            if (existing != null) releaseEditGlassTile(v)
            return
        }
        if (existing == null) {
            if (!isEditTileCandidate(v)) return
            if (hasTrackedEditAncestor(v)) return
        }
        if (!editGlassShouldBeActive(v)) {
            if (!editScrollTouching()) releaseEditGlassTile(v)
            return
        }
        if (addPanelTiles.none { it === v }) addPanelTiles.add(v)
        addPanelActive = true
        val cur = v.background
        if (existing != null && existing.frosted == wantFrosted && cur === existing.composite) {
            syncEditTileMask(v, existing)
            return
        }
        if (tileBgSelf.contains(v) || addPanelBgSelf.contains(v)) return

        val parked = editReleasedSaved[v]
        var glass: MediaGlassDrawable? = when (cur) {
            is EditAgslOverBlurDrawable -> cur.glass
            is MediaGlassDrawable -> cur
            else -> null
        }
        val origBg: Drawable?
        val raw: Drawable?
        if (existing != null || parked != null) {
            val prev = existing ?: parked!!
            origBg = prev.bg
            val replacedBySystem = cur !== existing?.composite && cur != null &&
                cur !is EditAgslOverBlurDrawable && !isAddPanelBlurDrawable(cur) && prev.bg !== cur
            raw = if (replacedBySystem && prev.bg !is MediaGlassDrawable) cur else prev.raw
            if (glass == null) glass = (prev.composite as? EditAgslOverBlurDrawable)?.glass
        } else {
            origBg = cur
            raw = when {
                cur is MediaGlassDrawable -> cur.orig
                cur != null -> cur
                else -> qsTileSaved.remove(v) ?: android.graphics.drawable.ColorDrawable(0)
            }
        }
        val rawFinal = raw ?: return

        if (glass == null) {
            val ok = wrapQsTile(v, rawFinal, forceEditTile = true)
            glass = v.background as? MediaGlassDrawable
            if (!ok || glass == null) {
                tileBgSelf.add(v)
                addPanelBgSelf.add(v)
                try { runCatching { v.background = origBg ?: rawFinal } } finally {
                    addPanelBgSelf.remove(v)
                    tileBgSelf.remove(v)
                }
                return
            }
        }
        qsTileSaved.remove(v)
        runCatching { glass.alpha = 255 }

        val blurT0 = System.nanoTime()
        val blur = if (wantFrosted) {
            (existing?.nativeBlur ?: obtainNativePanelBlur(v))?.also { styleNativePanelBlur(v, it) }
        } else null
        val blurMs = (System.nanoTime() - blurT0) / 1_000_000L
        editBlurMsSum += blurMs
        if (blurMs > editBlurMsMax) editBlurMsMax = blurMs
        val composite = EditAgslOverBlurDrawable(blur, glass, wantFrosted)
        tileBgSelf.add(v)
        addPanelBgSelf.add(v)
        val bgT0 = System.nanoTime()
        try {
            if (v.background !== composite) {
                runCatching { v.background = composite }
                runCatching { v.invalidate() }
            }
        } finally {
            addPanelBgSelf.remove(v)
            tileBgSelf.remove(v)
            val bgMs = (System.nanoTime() - bgT0) / 1_000_000L
            editBgSetCnt++
            editBgSetMsSum += bgMs
            if (bgMs > editBgSetMsMax) editBgSetMsMax = bgMs
        }
        editReleasedSaved.remove(v)
        addPanelSaved[v] = EditTileSaved(origBg, rawFinal, blur, composite, wantFrosted)
        editGlassWrapCnt++
        syncEditTileMask(v, addPanelSaved[v])
        if (!isQsTileNode(v) && editCandInfo.length < 240) {
            val one = "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} ${v.width}x${v.height}"
            if (!editCandInfo.contains(one)) editCandInfo = (editCandInfo + one + "；").take(240)
        }
    }

    /** dev-1181：恢复单个磁贴并移出编辑模糊跟踪（滚出屏幕或不可见时用）。 */
    private fun restoreOneAddPanelTile(v: View) {
        val st = addPanelSaved.remove(v) ?: return
        addPanelTiles.remove(v)
        parkBlurDrawable(st.nativeBlur, edit = true)
        parkBlurDrawable(addPanelNativeBlur[v], edit = true)
        addPanelNativeBlur.remove(v)
        addPanelBlurSig = ""
        addPanelBgSelf.add(v)
        try {
            runCatching { v.background = st.bg }
            if (st.bg is MediaGlassDrawable) {
                // dev-1373 §19.544：仅仍 attached 且名单未满（128）时回插。
                if (v.isAttachedToWindow) {
                    qsTileSaved[v] = st.raw
                    if (qsTileTargets.size < 128 && qsTileTargets.none { it === v }) qsTileTargets.add(v)
                }
                qsApplied = true
            }
            runCatching { v.invalidate() }
        } finally {
            addPanelBgSelf.remove(v)
        }
    }

    /**
     * dev-1179：只把 QS 编辑态里的磁贴撤掉 AGSL，换成系统模糊背景。
     * dev-1181：只处理可见磁贴；屏外磁贴不创建原生模糊，滚出屏幕时恢复原底。
     * 如果磁贴原本是 MediaGlassDrawable，必须保存「玻璃 Drawable 本身」和其原始底层，
     * 退出编辑时原样装回，不能只退回裸 RippleDrawable 等下一次扫描碰运气。
     */
    private fun markAddPanelTile(v: View) {
        if (!isEditBlurVisible(v)) {
            if (addPanelSaved.containsKey(v)) restoreOneAddPanelTile(v)
            return
        }
        val cur = v.background
        if (addPanelSaved.containsKey(v)) {
            if (addPanelTiles.none { it === v }) addPanelTiles.add(v)
            addPanelActive = true
            // dev-1179：已切到原生模糊的磁贴不重复 setBackground/样式，避免每帧 churn
            val nd = addPanelNativeBlur[v]
            if (v.background !== nd && !isAddPanelBlurDrawable(v.background)) applyAddPanelBackground(v)
            return
        }
        val state = if (cur is MediaGlassDrawable) {
            val raw = qsTileSaved.remove(v)
            EditTileSaved(cur, raw)
        } else {
            EditTileSaved(cur, null)
        }
        addPanelSaved[v] = state
        qsTileTargets.remove(v)
        if (addPanelTiles.none { it === v }) addPanelTiles.add(v)
        addPanelActive = true
        applyAddPanelBackground(v)
    }

    private fun applyAddPanelBackground(v: View) {
        val cur = v.background
        val native = obtainNativePanelBlur(v)
        if (native != null) {
            styleNativePanelBlur(v, native)
            if (cur !== native) {
                addPanelBgSelf.add(v)
                try {
                    runCatching { v.background = native }
                    runCatching { v.invalidate() }
                } finally {
                    addPanelBgSelf.remove(v)
                }
            }
            return
        }
        if (cur !is android.graphics.drawable.ColorDrawable || cur.color != 0) {
            addPanelBgSelf.add(v)
            try {
                runCatching { v.background = android.graphics.drawable.ColorDrawable(0) }
                runCatching { v.invalidate() }
            } finally {
                addPanelBgSelf.remove(v)
            }
        }
    }

    private fun obtainNativePanelBlur(v: View): Drawable? {
        addPanelNativeBlur[v]?.let { return it }
        if (!v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return null
        val d = NativePanelBlur.create(v) ?: return null
        addPanelNativeBlur[v] = d
        registerModuleBlur(d)
        addPanelNativeCnt++
        editSessionNativeNew++
        return d
    }

    /** dev-1192：模糊半径直接跟随胶囊/通知卡配置源 GlassStyle.radiusDp，去掉编辑页私有 16～24dp 强钳。 */
    private fun editPanelBlurDp(ctx: android.content.Context?): Float {
        if (ctx == null) return GlassStyle.DEFAULT_RADIUS_DP.toFloat()
        return runCatching { GlassStyle.radiusDp(ctx).toFloat() }.getOrDefault(GlassStyle.DEFAULT_RADIUS_DP.toFloat())
    }

    private fun styleNativePanelBlur(v: View, d: Drawable) {
        if (v.width <= 0 || v.height <= 0) return
        val density = v.resources.displayMetrics.density
        val dp = editPanelBlurDp(v.context)
        val radiusPx = (dp * density).toInt().coerceIn(1, 300)
        val cornerPx = mediaRadius(v, v.width, v.height).takeIf { it > 0.5f } ?: (minOf(v.width, v.height) * 0.22f)
        val ctx = v.context
        val tint = if (ctx != null && runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)) {
            runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0x00000000)
        } else 0x00000000
        addPanelBlurInfo = NativePanelBlur.apply(d, radiusPx, tint, cornerPx).take(180)
    }

    private fun applyAddPanelSystemBlur(force: Boolean = false) {
        if (!qsEditMode) return
        // dev-1181：滚出屏幕/不可见的编辑磁贴立刻恢复原底并移出模糊跟踪，只保留可见磁贴
        for (v in addPanelTiles.toList()) {
            if (!isEditBlurVisible(v)) restoreOneAddPanelTile(v)
        }
        val live = addPanelTiles.filter { isEditBlurVisible(it) }
        if (live.isEmpty()) {
            if (addPanelBlurOn) clearAddPanelSystemBlur("无可见编辑磁贴")
            addPanelNativeOn = false
            return
        }
        val root = qsShadeRootCached?.takeIf { it.isAttachedToWindow }
            ?: qsRootCached?.takeIf { it.isAttachedToWindow }
        val loc = IntArray(2)
        val sig = StringBuilder("edit;")
        for (v in live) {
            v.getLocationInWindow(loc)
            sig.append(System.identityHashCode(v)).append(':')
                .append(loc[0]).append(',').append(loc[1]).append(',')
                .append(v.width).append('x').append(v.height).append(';')
        }
        val sigStr = sig.toString()
        // dev-1179：先比签名，再决定要不要改背景；避免每帧重设背景/重复计数。
        if (!force && addPanelBlurSig == sigStr && (addPanelBlurOn || addPanelNativeOn)) {
            // 系统偶尔会把背景改回原样，事件钩子漏掉时这里只做廉价兜底检查
            var lost = 0
            for (v in live) {
                val nd = addPanelNativeBlur[v]
                if (nd != null && v.background !== nd && !addPanelBgSelf.contains(v)) lost++
            }
            if (lost == 0) return
        }
        addPanelBlurSig = sigStr
        val ctx = root?.context ?: live.first().context
        if (addPanelCapInfo.isBlank()) addPanelCapInfo = NativePanelBlur.capability(ctx).take(180)
        var nativeN = 0
        var lastNative = ""
        for (v in live) {
            // dev-1181：已挂原生模糊的磁贴不重复反射 setBlurRadius/setColor/setCornerRadius
            val have = addPanelNativeBlur[v]
            if (have != null && v.background === have) {
                nativeN++
                lastNative = NativePanelBlur.lastResult
                continue
            }
            applyAddPanelBackground(v)
            val nd = addPanelNativeBlur[v]
            if (nd != null && v.background === nd) {
                nativeN++
                lastNative = NativePanelBlur.lastResult
            }
        }
        if (nativeN == live.size) {
            if (addPanelBlurOn) {
                RowBlurRegions.clearSystemBlurOn(root, "切换原生模糊")
                addPanelBlurOn = false
            }
            addPanelNativeOn = true
            addPanelApplyCnt++
            val rPx = (editPanelBlurDp(ctx) * live.first().resources.displayMetrics.density).toInt()
            addPanelBlurInfo = "原生${nativeN}区 r=${rPx}px；$lastNative".take(260)
            return
        }
        addPanelNativeOn = nativeN > 0
        if (root == null) {
            addPanelBlurInfo = "原生$nativeN/${live.size}；无 shade root，Surface 兜底未下发"
            return
        }
        val dp = editPanelBlurDp(root.context)
        val r = RowBlurRegions.applySystemBlurOn(root, live, dp, 24f)
        addPanelBlurInfo = ("原生$nativeN/${live.size}；Surface：$r").take(260)
        if (r.startsWith("已下发")) {
            addPanelBlurOn = true
            addPanelApplyCnt++
        }
    }

    /** dev-1182：编辑页滚动时释放屏外 AGSL，并定向发现新露出的可见磁贴（不扫全树，120ms 节流）。 */
    /** dev-1192：编辑扫尾根从各锚点向上选到编辑列表/自定义容器，避免锚点只是单块 available_tile 导致漏扫整行快捷块。 */
    private fun buildEditSweepRoots(): List<View> {
        val roots = ArrayList<View>()
        for (ref in editAnchors) {
            val a = ref.get() ?: continue
            if (!a.isAttachedToWindow || !a.isShown || a.visibility != View.VISIBLE) continue
            var chosen: View = a
            var cur: View? = a
            var g = 0
            while (cur != null && g < 10) {
                val scn = cur.javaClass.simpleName.lowercase()
                if (cur !== a && (cur === qsShadeRootCached || scn.contains("notificationshadewindow"))) break
                val s = "$scn ${resName(cur).lowercase()}"
                // 只沿编辑专属容器向上收拢，不跳到上层通用 RecyclerView，避免扫进编辑区之外的主 QS/通知树
                if (s.contains("qscustomizer") || s.contains("qs_customize") || s.contains("edit_container") ||
                    s.contains("tile_edit")
                ) {
                    chosen = cur
                }
                cur = cur.parent as? View
                g++
            }
            if (roots.none { it === chosen }) roots.add(chosen)
        }
        return roots.take(8)
    }

    private fun sweepEditVisibleTiles(now: Long, rollDefer: Boolean = false) {
        if (now - lastEditSweepAt < 120L) return
        lastEditSweepAt = now
        val sweepT0 = System.nanoTime()
        val touching = editScrollTouching(now)
        editMaskAlphaNow = 0
        editMaskClipNow = 0
        editMaskCloseNow = 0
        editMaskCoverNow = 0
        editMaskHiddenNow = 0
        val editCtx = qsShadeRootCached?.context ?: qsRootCached?.context
        val wantFrosted = editCtx?.let { runCatching { GlassStyle.enabled(it) }.getOrDefault(false) } ?: false
        if (editCtx != null) {
            val mat = runCatching { GlassStyle.material(editCtx) }.getOrDefault(0)
            val rDp = runCatching { GlassStyle.radiusDp(editCtx) }.getOrDefault(-1)
            editMatSummaryInfo = "${GlassStyle.materialName(mat)}/磨${if (wantFrosted) addPanelSaved.size else 0}" +
                "/纯${if (wantFrosted) 0 else addPanelSaved.size}/新糊$editSessionNativeNew/r${rDp}dp"
        }
        val hasHighAreaTile = addPanelSaved.keys.any {
            isEditGlassHardVisible(it) && visibleFraction(it) > 0.2f
        }
        // dev-1381 §19.552：滚动降载窗口内复用缓存的覆盖板，不重建；停稳后完整重建。
        val covers = when {
            rollDefer -> editCoverSnap
            hasHighAreaTile -> buildEditCoverLayers()
            else -> emptyList()
        }
        if (rollDefer) {
            if (covers.isNotEmpty()) editCoverSnapAt = SystemClock.uptimeMillis()
        } else {
            editCoverSnap = covers
            editCoverSnapAt = SystemClock.uptimeMillis()
        }
        val boundaryCandidates = ArrayList<EditBoundary>(6)
        val panelNodes = ArrayList<EditPanelNode>(8)
        val shadowLines = ArrayList<String>()
        for ((v, st) in addPanelSaved.entries.toList()) {
            if (!isEditGlassHardVisible(v)) {
                editMaskHiddenNow++
                releaseEditGlassTile(v)
                continue
            }
            if (!touching && !editGlassShouldBeActive(v)) {
                releaseEditGlassTile(v)
                continue
            }
            // dev-1192：材质档位切换或系统中途把背景换成别的 Drawable 时立即重建/重包组合层
            if (st.frosted != wantFrosted || v.background !== st.composite) {
                markEditGlassTile(v)
                continue
            }
            val reason = editMaskReason(v, covers)
            if (reason != null) {
                val cover = if (reason == "板") findEditCover(v, covers) else null
                when {
                    reason.startsWith("祖") -> editMaskAlphaNow++
                    reason == "裁" -> editMaskClipNow++
                    reason.startsWith("收") -> editMaskCloseNow++
                    reason == "板" -> editMaskCoverNow++
                    else -> editMaskHiddenNow++
                }
                applyEditTileMask(v, st, reason, cover)
                if (shadowLines.size < 4) shadowLines.add(editMaskDetail(v, reason, cover))
            } else if (editMaskedTiles.contains(v)) {
                clearEditTileMask(v, st)
            }
        }
        editMaskShadowInfo = shadowLines.joinToString("；").take(360)
        if (rollDefer) {
            // dev-1381 §19.552：已包磁贴的边界/遮罩判定保留，BFS 补包与覆盖板/边界/面板节点采集延后到停稳补扫。
            editRollSweepSkipCnt.incrementAndGet()
            val lower = editPanelSnap.firstOrNull { it.lowerScroll }?.ref?.get()
            if (lower != null && lower.isAttachedToWindow) runCatching { noteEditPanelScroll(lower, now) }
            recordEditSweep(sweepT0)
            return
        }
        val sweepRoots = buildEditSweepRoots()
        val q = ArrayDeque<Pair<View, Int>>()
        val seenId = HashSet<Int>()
        for (a in sweepRoots) {
            if (seenId.add(System.identityHashCode(a))) q.add(a to 0)
        }
        if (q.isEmpty()) {
            finishEditBoundaryCandidates(boundaryCandidates)
            finishEditPanelNodes(panelNodes)
            recordEditSweep(sweepT0)
            return
        }
        var n = 0
        val rootSet = HashSet<View>(sweepRoots)
        while (q.isNotEmpty() && n < 1100) {
            val (v, dep) = q.removeFirst()
            n++
            collectEditBoundaryCandidate(v, boundaryCandidates)
            collectEditPanelNode(v, panelNodes)
            // dev-1192：祖先已淡出（如主 QS 在编辑底下 alpha=0）的分支整棵跳过，不占候选名额也不包模糊
            if (!rootSet.contains(v) && editAncestorAlpha(v) <= 0.05f) continue
            if (isEditTileCandidate(v) && editGlassShouldBeActive(v) && !hasTrackedEditAncestor(v)) {
                markEditGlassTile(v)
            }
            // 已包好的编辑磁贴内部不再往下找子磁贴（图标/文字/红减号不参与，也省 BFS 预算）
            if (addPanelSaved.containsKey(v)) continue
            if (dep < 16 && v is ViewGroup) {
                val cn = minOf(v.childCount, 48)
                for (i in 0 until cn) {
                    val c = v.getChildAt(i) ?: continue
                    if (seenId.add(System.identityHashCode(c))) q.add(c to dep + 1)
                }
            }
        }
        finishEditBoundaryCandidates(boundaryCandidates)
        finishEditPanelNodes(panelNodes)
        recordEditSweep(sweepT0)
    }

    private fun recordEditSweep(startNanos: Long) {
        val ms = (System.nanoTime() - startNanos) / 1_000_000L
        editSweepCnt++
        editSweepMsSum += ms
        if (ms > editSweepMsMax) editSweepMsMax = ms
    }

    private fun clearAddPanelSystemBlur(why: String) {
        val root = qsShadeRootCached?.takeIf { it.isAttachedToWindow }
            ?: qsRootCached?.takeIf { it.isAttachedToWindow }
        if (addPanelBlurOn) {
            val r = RowBlurRegions.clearSystemBlurOn(root, why)
            addPanelBlurInfo = r.take(260)
            addPanelClearCnt++
            addPanelBlurOn = false
        }
        addPanelBlurSig = ""
    }

    private fun restoreAddPanelTiles(clearBlur: Boolean = true) {
        if (clearBlur) clearAddPanelSystemBlur("退出编辑面板")
        editExitActiveCnt = addPanelSaved.size
        editExitParkedCnt = editReleasedSaved.size
        var glassRestored = 0
        if (addPanelSaved.isNotEmpty()) {
            for ((v, st) in addPanelSaved) {
                addPanelBgSelf.add(v)
                try {
                    resetEditSavedAlpha(st)
                    runCatching { v.background = st.bg ?: st.raw }
                    if (st.bg is MediaGlassDrawable) {
                        // dev-1373 §19.544：只回插仍 attached 且名单未超上限（128）的目标，避免被系统重建的旧实例累积。
                        if (v.isAttachedToWindow) {
                            qsTileSaved[v] = st.raw
                            if (qsTileTargets.size < 128 && qsTileTargets.none { it === v }) qsTileTargets.add(v)
                        }
                        glassRestored++
                    } else if (!isQsTileNode(v)) {
                        qsTileTargets.remove(v)
                        qsTileSaved.remove(v)
                    }
                    runCatching { v.invalidate() }
                } finally {
                    addPanelBgSelf.remove(v)
                }
            }
            addPanelSaved.clear()
            addMaskHistory("退编 活${editExitActiveCnt} 停${editExitParkedCnt} 藏${editMaskApplyCnt}")
            editMaskedTiles.clear()
            editMaskReasonByView.clear()
            editMaskAlphaNow = 0
            editMaskClipNow = 0
            editMaskCloseNow = 0
            editMaskCoverNow = 0
            editMaskHiddenNow = 0
        }
        // dev-1185：滚动中释放的块没有活动组合 Drawable，但仍要重新进入主 QS 目标集合；
        // 当前系统底由下一帧 applyQsTrans/退出恢复扫描重新包成 MediaGlass。
        var parkedMigrated = 0
        if (editReleasedSaved.isNotEmpty()) {
            for ((v, st) in editReleasedSaved) {
                if (st.bg !is MediaGlassDrawable) continue
                if (!v.isAttachedToWindow || !isMainQsRecoveryNode(v)) continue
                // dev-1373 §19.544：名单上限 128，超限不再追加（attached 项仍保留原底由后续探针接管）。
                if (qsTileTargets.size >= 128 && qsTileTargets.none { it === v }) continue
                qsTileSaved.putIfAbsent(v, st.raw)
                if (qsTileTargets.none { it === v }) qsTileTargets.add(v)
                parkedMigrated++
            }
            editReleasedSaved.clear()
        }
        editExitMigratedCnt = glassRestored + parkedMigrated
        if (glassRestored > 0 || parkedMigrated > 0) qsApplied = true
        runCatching { addPanelNativeBlur.values.toList().forEach { parkBlurDrawable(it, edit = true) } }
        addPanelNativeBlur.clear()
        // dev-1184：退出编辑释放 25% 降采样位图；性能计数保留到下一次进入编辑页。
        synchronized(editScaledCache) { editScaledCache.clear() }
        addPanelTiles.clear()
        addPanelActive = false
        addPanelNativeOn = false
        addPanelBlurSig = ""
        addPanelCapInfo = ""
        qsEditMode = false
        qsEditCheckAt = 0L
        editAnchors.clear()
        qsEditInfo = ""
        // dev-1187：编辑页可能复用 Square/Unified 同名节点，退出时不能继续把编辑树当主 QS 恢复根。
        qsGridAnchor = null
        qsNeedProbe = true
        // dev-1373 §19.544：退编回插完成后清理 detached 残留，避免旧实例跨会话累积。
        runCatching { pruneDetachedQsTargets("退编") }
        if (clearBlur) scheduleEditExitRecovery()
    }

    private fun isMainQsRecoveryNode(v: View): Boolean {
        if (isQsTileNode(v)) return true
        // dev-1183 的第三方添加项在退出后若仍挂在主 QS 回收树中，也允许定向恢复。
        val cn = v.javaClass.simpleName.lowercase()
        val rn = resName(v).lowercase()
        return (cn.contains("tile") || rn.contains("tile") || cn.contains("item") || rn.contains("item")) &&
            v.width >= 120 && v.height >= 120
    }

    private fun editExitElapsedMs(now: Long): Long =
        if (editExitStartAt > 0L) (now - editExitStartAt).coerceAtLeast(0L) else -1L

    private fun scheduleEditExitRecovery() {
        val now = SystemClock.uptimeMillis()
        mainHandler.removeCallbacks(editExitRecoveryRunnable)
        mainHandler.removeCallbacks(editExitLayoutRunnable)
        editExitRecoveryStep = 0
        editExitStartAt = now
        editExitUntilAt = now + 2000L
        // dev-1188：定时/布局补扫仍在 2s 内收口；setBackground 事件保护保留到 4s，覆盖 Flyme 延迟 rebind。
        editExitHookUntilAt = now + 4000L
        editExitLastTreePassAt = 0L
        editExitStateInfo = "定时0@0ms"
        mainHandler.post(editExitRecoveryRunnable)
    }

    private fun cancelEditExitRecovery(reason: String, endHookWindow: Boolean = true) {
        val elapsed = editExitElapsedMs(SystemClock.uptimeMillis())
        mainHandler.removeCallbacks(editExitRecoveryRunnable)
        mainHandler.removeCallbacks(editExitLayoutRunnable)
        editExitRecoveryStep = 0
        editExitUntilAt = 0L
        editExitStartAt = 0L
        if (endHookWindow) {
            editExitHookUntilAt = 0L
            editExitMediaReplacePending.clear()
        }
        editExitStateInfo = if (elapsed >= 0L) "$reason@${elapsed}ms" else reason
    }

    private fun isEditExitHookActive(now: Long = SystemClock.uptimeMillis()): Boolean {
        if (editExitHookUntilAt <= 0L) return false
        if (qsEditMode || !qsVisibleCached) {
            editExitHookUntilAt = 0L
            editExitMediaReplacePending.clear()
            return false
        }
        if (now > editExitHookUntilAt) {
            editExitHookUntilAt = 0L
            editExitMediaReplacePending.clear()
            return false
        }
        return true
    }

    private fun bumpEditExitHookReason(reason: String) {
        val key = reason.take(28).ifBlank { "未知" }
        synchronized(editExitHookReasonCnt) {
            editExitHookReasonCnt[key] = (editExitHookReasonCnt[key] ?: 0) + 1
        }
    }

    private fun editExitHookReasonText(): String =
        synchronized(editExitHookReasonCnt) {
            editExitHookReasonCnt.entries.joinToString("/") { "${it.key}${it.value}" }.take(220)
        }

    private fun maybeKickEditExitLayoutRecovery(now: Long) {
        if (editExitUntilAt <= 0L) return
        if (now > editExitUntilAt) {
            cancelEditExitRecovery("结束")
            return
        }
        if (now - editExitLastTreePassAt < 120L) return
        editExitLastTreePassAt = now
        mainHandler.removeCallbacks(editExitLayoutRunnable)
        mainHandler.post(editExitLayoutRunnable)
    }

    private fun isKeyguardLocked(): Boolean = runCatching {
        val ctx = qsShadeRootCached?.context ?: shadeRoot?.context ?: return@runCatching false
        val km = ctx.getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        km?.isKeyguardLocked == true
    }.getOrDefault(false)

    private fun isEditContainerAncestor(v: View): Boolean {
        var p: View? = v
        var g = 0
        while (p != null && g < 12) {
            val cur = p
            val cn = cur.javaClass.simpleName.lowercase()
            val rn = runCatching { resName(cur).lowercase() }.getOrDefault("")
            if (cn.contains("edit_container") || cn.contains("qscustomizer") ||
                cn.contains("tile_edit_scroll") || rn.contains("edit_container") ||
                rn.contains("qs_customize") || rn.contains("tile_edit_scroll") ||
                hasAddPanelToken(cn) || hasAddPanelToken(rn)
            ) {
                return true
            }
            p = cur.parent as? View
            g++
        }
        return false
    }

    /**
     * dev-1187：优先从已登记主 QS tile 的父链找 ViewPager/RecyclerView/UnifiedTileLayout，
     * 避免退出后仍使用编辑页同名 tile 锚点；最多返回 3 个根，总节点预算由遍历函数共享。
     */
    private fun mainQsRecoveryRoots(): List<View> {
        val roots = LinkedHashSet<View>()
        for (t in qsTileTargets.toList()) {
            if (!t.isAttachedToWindow) continue
            var p: ViewParent? = t.parent
            var g = 0
            while (p != null && g < 6) {
                val parent = p
                if (parent is ViewGroup) {
                    val cn = parent.javaClass.simpleName.lowercase()
                    val rn = runCatching { resName(parent).lowercase() }.getOrDefault("")
                    val listLike = parent.childCount >= 4 ||
                        cn.contains("viewpager") || cn.contains("recyclerview") ||
                        cn.contains("unifiedtile") || cn.contains("pagedunified") ||
                        rn.contains("unified_tile") || rn.contains("tile_layout")
                    if (listLike && !isEditContainerAncestor(parent)) roots.add(parent)
                }
                p = parent.parent
                g++
            }
            if (roots.size >= 2) break
        }
        qsGridAnchor?.takeIf {
            it.isAttachedToWindow && it.isShown && !isEditContainerAncestor(it)
        }?.let { roots.add(it) }
        qsRootCached?.takeIf { it.isAttachedToWindow && it.isShown }?.let { roots.add(it) }
        qsShadeRootCached?.takeIf { it.isAttachedToWindow && it.isShown }?.let { roots.add(it) }
        return roots.filter { it.isAttachedToWindow && it.isShown }.take(3)
    }

    private fun qsWrapRejectReason(v: View, d: Drawable?, forceEditTile: Boolean = false): String {
        return when {
            d is MediaGlassDrawable -> "已包"
            isTransitWrapHost(v) || isTransitGlassHost(v) -> "过渡宿主"
            qsEditMode && !forceEditTile -> "编辑态"
            !forceEditTile && !mainQsWrapAllowedLand(v) -> "界外"
            tileBgSelf.contains(v) -> "自身钩"
            addPanelBgSelf.contains(v) -> "编辑自身钩"
            v.width in 1 until 120 || v.height in 1 until 120 -> "尺寸${v.width}x${v.height}"
            visibleFraction(v) <= 0.05f -> "低可见${(visibleFraction(v) * 100).toInt()}"
            forceEditTile && !isEditTileCandidate(v) -> "非编辑候选"
            !forceEditTile -> {
                val transparentOrEmpty = d == null || !bgVisible(d)
                when {
                    transparentOrEmpty && !isQsTileNode(v) -> "非tile"
                    transparentOrEmpty && isQsTileNode(v) && hasCoveringLightDescendant(v) -> "内层浅底"
                    !transparentOrEmpty && d != null && !isQsLightCardDrawable(d) ->
                        "底不符:${d.javaClass.simpleName}"
                    else -> "创建或设置失败"
                }
            }
            else -> "创建或设置失败"
        }
    }

    /**
     * dev-1186：退出后系统可能在 ViewPager/RecyclerView 重绑时换出新的 tile View。
     * 这里只遍历当前主 QS 网格可见子树（总计 ≤420 节点），不做 9000 节点全树 BFS，也不进入编辑容器。
     */
    private fun recoverVisibleQsTree(): Int {
        val roots = mainQsRecoveryRoots()
        if (roots.isEmpty()) return 0
        val seen = HashSet<Int>()
        val queue = ArrayDeque<Pair<View, Int>>()
        for (root in roots) {
            if (seen.add(System.identityHashCode(root))) queue.add(root to 0)
        }
        var nodes = 0
        var wrapped = 0
        while (queue.isNotEmpty() && nodes < 420 && wrapped < 80) {
            val (v, depth) = queue.removeFirst()
            nodes++
            val d = v.background
            if (v.width >= 120 && v.height >= 120 && isQsTileNode(v) &&
                visibleFraction(v) > 0.05f && d != null && d !is MediaGlassDrawable &&
                isQsLightCardDrawable(d)
            ) {
                if (runCatching { wrapQsTile(v, d) }.getOrDefault(false)) wrapped++
            }
            if (depth >= 10 || v !is ViewGroup) continue
            val childN = minOf(v.childCount, 24)
            for (i in 0 until childN) {
                val c = v.getChildAt(i) ?: continue
                if (seen.add(System.identityHashCode(c))) queue.add(c to depth + 1)
            }
        }
        return wrapped
    }

    /** dev-1237 §19.394：首次展开直接扫描 QS 根下所有磁贴宿主并当场补玻璃，不等详情卡/滑通知。 */
    private fun firstExpandWrapSweep(tag: String) {
        if (qsEditMode || brightnessDragging) return
        val roots = mainQsRecoveryRoots()
        if (roots.isEmpty()) return
        val seen = HashSet<Int>()
        val q = ArrayDeque<Pair<View, Int>>()
        for (r in roots) if (seen.add(System.identityHashCode(r))) q.add(r to 0)
        var nodes = 0
        var wrapped = 0
        var innerWrapped = 0
        var bare = ""
        while (q.isNotEmpty() && nodes < 600) {
            val (v, depth) = q.removeFirst()
            nodes++
            if (v.isShown && v.visibility == View.VISIBLE && v.width >= 120 && v.height >= 120 &&
                visibleFraction(v) > 0.02f
            ) {
                val d = v.background
                val isTile = isQsTileNode(v) || isQsTileClassName(v.javaClass.name)
                if (isTile && d !is MediaGlassDrawable) {
                    if (wrapQsTile(v, d)) wrapped++
                    else if (v is ViewGroup) innerWrapped += wrapCoveringLightDescendants(v)
                    if (bare.isBlank() && v.background !is MediaGlassDrawable) {
                        bare = "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} ${v.width}x${v.height} " +
                            "bg=${bgDesc(v.background).take(24)} 因=${qsWrapRejectReason(v, v.background)}"
                    }
                }
            }
            if (depth < 14 && v is ViewGroup) {
                val n = minOf(v.childCount, 26)
                for (i in 0 until n) {
                    val c = v.getChildAt(i) ?: continue
                    if (seen.add(System.identityHashCode(c))) q.add(c to depth + 1)
                }
            }
        }
        if (wrapped > 0 || innerWrapped > 0 || bare.isNotBlank()) {
            traceKey("初扫[$tag] 包$wrapped 内$innerWrapped 裸[${bare.take(120)}]".take(220))
        }
    }

    private fun recoverQsAfterEditExit(step: Int, fromLayout: Boolean = false) {
        if (qsEditMode) {
            cancelEditExitRecovery("进编")
            return
        }
        val now = SystemClock.uptimeMillis()
        val elapsed = editExitElapsedMs(now)
        if (!qsVisibleCached) {
            cancelEditExitRecovery(if (isKeyguardLocked()) "锁/收" else "收")
            return
        }
        if (step >= 0 && editExitUntilAt > 0L && now > editExitUntilAt) {
            cancelEditExitRecovery("定时结束", endHookWindow = false)
            return
        }
        editExitStateInfo = if (qsExpandedCached) {
            if (fromLayout) "展/布@${elapsed}ms" else "展/定$step@${elapsed}ms"
        } else {
            if (fromLayout) "过渡/布@${elapsed}ms" else "过渡/定$step@${elapsed}ms"
        }
        var wrapped = 0
        for (v in qsTileTargets.toList()) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) continue
            if (visibleFraction(v) < 0.02f) continue
            val d = v.background
            if (d is MediaGlassDrawable) continue
            if (runCatching { wrapQsTile(v, d) }.getOrDefault(false)) wrapped++
        }
        editExitRewrapCnt += wrapped
        editExitLastTreePassAt = now
        val treeWrapped = runCatching { recoverVisibleQsTree() }.getOrDefault(0)
        editExitTreeWrapCnt += treeWrapped
        if (step >= 5 || (fromLayout && elapsed >= 1400L)) {
            editExitVerifyWrapCnt += wrapped + treeWrapped
        }
        runCatching { sweepQsVisibleTiles(now) }
        if (step < 0 || step != editExitRecoveryDelays.lastIndex) return

        if (!qsExpandedCached) {
            editExitStateInfo = "过渡/末拍@${elapsed}ms"
            editExitUntilAt = 0L
            editExitStartAt = 0L
            return
        }
        val root = qsRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: qsShadeRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
        if (root == null) {
            editExitStateInfo = "根失效@${elapsed}ms"
            editExitUntilAt = 0L
            editExitStartAt = 0L
            return
        }
        val q = ArrayDeque<View>()
        val seen = HashSet<Int>()
        q.add(root)
        var n = 0
        var finalWrapped = 0
        val missing = ArrayList<String>()
        while (q.isNotEmpty() && n < 1200) {
            val v = q.removeFirst()
            n++
            val d = v.background
            val candidate = v.width >= 120 && v.height >= 120 && isQsTileNode(v) &&
                visibleFraction(v) > 0.05f && d != null && d !is MediaGlassDrawable &&
                isQsLightCardDrawable(d)
            if (candidate) {
                val ok = runCatching { wrapQsTile(v, d) }.getOrDefault(false)
                if (ok) {
                    finalWrapped++
                } else if (missing.size < 5) {
                    val parent = (v.parent as? View)?.javaClass?.simpleName ?: "-"
                    val reason = qsWrapRejectReason(v, d)
                    missing.add(
                        "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                            "${v.width}x${v.height} f=${(visibleFraction(v) * 100).toInt()} " +
                            "p=$parent=${d?.javaClass?.simpleName} 拒=$reason"
                    )
                }
            }
            if (v is ViewGroup) {
                val cn = minOf(v.childCount, 48)
                for (i in 0 until cn) {
                    val c = v.getChildAt(i) ?: continue
                    if (seen.add(System.identityHashCode(c))) q.add(c)
                }
            }
        }
        editExitFinalWrapCnt += finalWrapped
        editMissingInfo = missing.joinToString("；").take(420)
        editExitStateInfo = when {
            missing.isNotEmpty() -> "末漏${missing.size}@${elapsed}ms/补$finalWrapped"
            finalWrapped > 0 -> "末补$finalWrapped@${elapsed}ms"
            else -> "完成@${elapsed}ms"
        }
        editExitUntilAt = 0L
        editExitStartAt = 0L
        if (missing.isNotEmpty()) {
            qsNeedProbe = true
            runCatching { probeQsNow() }
        }
    }

    /**
     * dev-1260 §19.417：直接替换 Flyme QS 白底 Drawable 内的颜色数据：
     * CustomSmoothCornerDrawable / RippleDrawable 的 ColorStateList、Paint、颜色字段全部改透明，
     * 保留原圆角/Outline/按压结构；只作用于磁贴背景实例，玻璃仍由 MediaGlassDrawable 负责。
     */
    private fun sanitizeQsWhiteDrawable(d: Drawable, tag: String, replColor: Int = 0) {
        val cn = d.javaClass.simpleName
        if (!(cn.contains("SmoothCorner") || d is android.graphics.drawable.RippleDrawable ||
                cn.contains("StateList") || cn.contains("Gradient"))) return
        val sb = StringBuilder()
        var changed = 0
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        fun cslStates(csl: android.content.res.ColorStateList): Array<IntArray> {
            return runCatching {
                val m = android.content.res.ColorStateList::class.java.getMethod("getStates")
                @Suppress("UNCHECKED_CAST")
                (m.invoke(csl) as? Array<IntArray>) ?: emptyArray()
            }.getOrDefault(emptyArray())
        }
        fun isWhiteStateColor(c: Int): Boolean {
            val a = android.graphics.Color.alpha(c)
            if (a == 0) return false
            val r = android.graphics.Color.red(c)
            val g = android.graphics.Color.green(c)
            val b = android.graphics.Color.blue(c)
            // dev-1260 口径：#FF000000 激活黑、#FFFFFFFF 未激活白、#80FFFFFF 按压半透明白
            if (r >= 0xF0 && g >= 0xF0 && b >= 0xF0) return true
            if (r <= 0x10 && g <= 0x10 && b <= 0x10) return true
            return r >= 0xE0 && g >= 0xE0 && b >= 0xE0 && a >= 0x20 && a <= 0xF0
        }
        fun fmtColors(csl: android.content.res.ColorStateList): String {
            val st = cslStates(csl)
            if (st.isEmpty()) return "#%08X".format(csl.defaultColor)
            return st.take(4).joinToString("/") { stt ->
                "#%08X".format(csl.getColorForState(stt, csl.defaultColor))
            }
        }
        fun cslHasWhite(csl: android.content.res.ColorStateList): Boolean {
            val st = cslStates(csl)
            if (st.isEmpty()) return isWhiteStateColor(csl.defaultColor)
            return st.any { isWhiteStateColor(csl.getColorForState(it, csl.defaultColor)) }
        }
        fun visit(obj: Any?, depth: Int, scope: String) {
            if (obj == null || depth > 4 || seen.put(obj, true) != null) return
            // dev-1275 §19.432：RippleDrawable/LayerDrawable 的真实内容层保存在 android.* 的 LayerState 里，
            // 原实现按包名排除导致只改到 mMask/mFillPaint，内容层 CustomSmoothCornerDrawable 的白色没改，
            // 下划遮蔽后再露出走 drawOrigOnly 时白卡复现。这里通过 Drawable 公开层接口递归进每一层。
            if (obj is android.graphics.drawable.LayerDrawable) {
                val n = runCatching { obj.numberOfLayers }.getOrDefault(0).coerceAtMost(8)
                for (i in 0 until n) {
                    val ch = runCatching { obj.getDrawable(i) }.getOrNull()
                    if (ch != null) visit(ch, depth + 1, "$scope.L$i")
                }
            }
            var c: Class<*>? = obj.javaClass
            var guard = 0
            while (guard < 6) {
                val cc = c ?: break
                if (cc.name == "java.lang.Object" || cc.name.startsWith("android.graphics.drawable.Drawable")) break
                for (f in runCatching { cc.declaredFields }.getOrDefault(emptyArray())) {
                    if (f.isSynthetic || java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    val n = f.name
                    val ln = n.lowercase()
                    runCatching {
                        f.isAccessible = true
                        val fv = f.get(obj)
                        when {
                            fv is android.content.res.ColorStateList -> {
                                val old = fmtColors(fv)
                                if (cslHasWhite(fv)) {
                                    val st = cslStates(fv).takeIf { it.isNotEmpty() }
                                    val replCsl = if (st != null) {
                                        android.content.res.ColorStateList(st, IntArray(st.size) { replColor })
                                    } else android.content.res.ColorStateList.valueOf(replColor)
                                    f.set(obj, replCsl)
                                    changed++
                                    if (sb.length < 220) sb.append("${scope}.${n}[$old>#%08X] ".format(replColor))
                                }
                            }
                            fv is android.graphics.Paint -> {
                                val old = fv.color
                                if (isWhiteStateColor(old)) {
                                    fv.color = replColor
                                    changed++
                                    if (sb.length < 220) sb.append("${scope}.${n}[#%08X>#%08X] ".format(old, replColor))
                                }
                            }
                            fv is IntArray && (ln.contains("color") || ln.contains("fill") || ln.contains("solid") ||
                                ln.contains("state") || ln.contains("bg")) -> {
                                var hit = 0
                                for (i in fv.indices) if (isWhiteStateColor(fv[i])) { fv[i] = replColor; hit++ }
                                if (hit > 0) {
                                    changed += hit
                                    if (sb.length < 220) sb.append("${scope}.${n}[]改$hit ")
                                }
                            }
                            fv is Drawable && depth < 3 -> visit(fv, depth + 1, "${scope}.${n}")
                            f.type == Int::class.javaPrimitiveType && !ln.contains("alpha") && !ln.contains("height") &&
                                !ln.contains("width") && !ln.contains("size") && !ln.contains("radius") &&
                                !ln.contains("duration") && !ln.contains("index") && !ln.contains("count") &&
                                (ln.contains("color") || ln.contains("fill") || ln.contains("solid") ||
                                    ln.contains("tint") || ln.contains("bg") || ln.contains("background") ||
                                    ln.contains("surface") || ln.contains("shape")) -> {
                                val old = fv as Int
                                if (isWhiteStateColor(old)) {
                                    f.setInt(obj, replColor)
                                    changed++
                                    if (sb.length < 220) sb.append("${scope}.${n}[#%08X>#%08X] ".format(old, replColor))
                                }
                            }
                            fv != null && !f.type.isPrimitive && !f.type.isArray &&
                                !f.type.name.startsWith("android.") && !f.type.name.startsWith("java.") &&
                                !f.type.name.startsWith("kotlin.") && depth < 3 &&
                                (ln.contains("state") || ln.contains("color") || ln.contains("drawable") ||
                                    ln.contains("paint") || ln.contains("fill") || ln.contains("bg") ||
                                    f.type.name.contains("meizu") || f.type.name.contains("flyme")) -> {
                                visit(fv, depth + 1, "${scope}.${n}")
                            }
                        }
                    }
                }
                c = cc.superclass
                guard++
            }
        }
        runCatching { visit(d, 0, cn.take(16)) }
        // dev-1261 §19.418：首个 CustomSmoothCorner 字段只读冻结，供后续诊断确认颜色字段名/类型。
        if (cn.contains("SmoothCorner") && qsWhiteProbeInfo.isBlank()) {
            runCatching {
                val flds = ArrayList<String>()
                var cc: Class<*>? = d.javaClass
                var g = 0
                while (cc != null && cc.name != "java.lang.Object" && g < 4) {
                    for (f in cc.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        val valTxt = runCatching {
                            f.isAccessible = true
                            val v = f.get(d)
                            when (v) {
                                null -> "null"
                                is Int -> "#%08X".format(v)
                                is android.content.res.ColorStateList -> fmtColors(v)
                                is android.graphics.Paint -> "#%08X".format(v.color)
                                is IntArray -> v.take(6).joinToString(",") { "#%08X".format(it) }
                                else -> v.javaClass.simpleName.take(18)
                            }
                        }.getOrElse { "?" }
                        if (flds.size < 14) flds.add("${f.name}:${f.type.simpleName.take(16)}=$valTxt")
                    }
                    cc = cc.superclass; g++
                }
                qsWhiteProbeInfo = "${cn.take(24)} " + flds.joinToString(" ")
                traceKey("白探 $qsWhiteProbeInfo".take(320))
            }
        }
        if (changed > 0) {
            val total = qsWhiteReplaceCnt.incrementAndGet()
            val line = "$tag $cn 改$changed ${sb.toString().trim()}".take(260)
            qsWhiteReplaceInfo = line
            if (total <= 12) traceKey("白替 $line".take(320))
        }
    }

    /**
     * dev-1171：把一块 QS 磁贴背景包成 [MediaGlassDrawable]。
     * 调用方负责可见性/几何筛选；本方法只做背景判定、重入保护与状态登记。
     * 事件钩子与可见子树补扫共用，避免滚动中新磁贴先露系统白底。
     */
    /** dev-1278 §19.435：判断 View 是否包住亮度/音量滑块（父容器），避免把两滑块外层容器整体包成一块大玻璃底。 */
    private fun hasSliderBarDescendant(v: View): Boolean {
        val vg = v as? android.view.ViewGroup ?: return false
        val q = ArrayDeque<View>()
        for (i in 0 until vg.childCount) vg.getChildAt(i)?.let { q.add(it) }
        var n = 0
        while (q.isNotEmpty() && n < 48) {
            val ch = q.removeFirst(); n++
            if (isSliderBarView(ch) || ch.javaClass.simpleName.contains("SeekBar") ||
                ch.javaClass.simpleName.contains("ToggleSeekBar") || ch.javaClass.simpleName.contains("SliderView")
            ) return true
            if (ch is android.view.ViewGroup) for (i in 0 until ch.childCount) ch.getChildAt(i)?.let { q.add(it) }
        }
        return false
    }

    /** dev-1279 §19.436：滑块是系统自绘，不允许把滑块自身或它背后的同层背景块包成 MediaGlass 玻璃底。 */
    private fun isSliderBackdrop(v: View): Boolean {
        if (isSliderBarView(v) || v.javaClass.simpleName.let { it.contains("SeekBar") || it.contains("Slider") }) return true
        if (v is android.view.ViewGroup && hasSliderBarDescendant(v)) return true
        var p = v.parent as? android.view.ViewGroup
        var lvl = 0
        while (p != null && lvl < 3) {
            for (i in 0 until p.childCount) {
                val ch = p.getChildAt(i)
                if (ch === v) continue
                if (isSliderBarView(ch) || ch.javaClass.simpleName.let { it.contains("SeekBar") || it.contains("ToggleSeekBar") || it.contains("SliderView") } ||
                    (ch is android.view.ViewGroup && hasSliderBarDescendant(ch))) return true
            }
            p = p.parent as? android.view.ViewGroup
            lvl++
        }
        return false
    }

    private fun wrapQsTile(v: View, cur: Drawable?, forceEditTile: Boolean = false): Boolean {
        if (cur is MediaGlassDrawable) return false
        // dev-1364 §19.535：自家注入窗（bubblecapsule_*）的行底不归 QS 磁贴玻璃管，任何扫描/钩子一律不包。
        if (isOwnCapsuleWindowView(v)) {
            noteOwnQsSkip(v, "包")
            releaseOwnQsWrap(v, "包")
            return false
        }
        if (!forceEditTile && !isQsTileClassName(v.javaClass.name) && isSliderBackdrop(v)) {
            if (cur != null && bgVisible(cur)) clearAncestorCardBg(v, cur)
            return false
        }
        if (!forceEditTile && v is android.view.ViewGroup && hasSliderBarDescendant(v)) {
            // 滑块外层容器不是磁贴卡片：系统若给它写了底色，清成透明，玻璃只由滑块自身 onDraw 画。
            if (cur != null && bgVisible(cur)) clearAncestorCardBg(v, cur)
            return false
        }
        // dev-1208 §19.362：已由过渡玻璃接管的宿主（形变层/弹窗/ghost）不再包成主 QS 磁贴，避免名单互污。
        if (isTransitWrapHost(v) || isTransitGlassHost(v)) return false
        // dev-1179：仅「严格编辑态」拦截普通 AGSL 包裹；dev-1182 编辑可见组合层走 forceEditTile。
        if (qsEditMode && !forceEditTile) {
            markEditGlassTile(v)
            return false
        }
        // dev-1200：横屏有效可见区完全在左界 B 外的主 QS 磁贴不包玻璃、不改原生透明底。
        if (!forceEditTile && !mainQsWrapAllowedLand(v)) {
            landBoundWrapReject.incrementAndGet()
            return false
        }
        // dev-1180：主 QS 透明底/无底磁贴也允许包玻璃（用透明 ColorDrawable 作原底，失败回退透明）
        val tileNode = forceEditTile || cur == null || !bgVisible(cur)
        if (forceEditTile) {
            if (!isEditTileCandidate(v)) return false
        } else if (tileNode) {
            if (!isQsTileNode(v)) return false
            // dev-1189：外层只是透明壳且内部已有覆盖 >=72% 的可见浅底层时，不包透明壳，把玻璃留给内层真实白底。
            if (cur == null || !bgVisible(cur)) {
                if (hasCoveringLightDescendant(v)) {
                    // dev-1235 §19.392：外层只是透明壳时不放弃，直接把内层真正盖住磁贴的浅底子 View 包成玻璃。
                    if (v is android.view.ViewGroup) runCatching { wrapCoveringLightDescendants(v) }
                    return false
                }
            }
        } else if (!isQsLightCardDrawable(cur!!)) {
            return false
        }
        val orig = cur ?: android.graphics.drawable.ColorDrawable(0)
        // dev-1271 §19.428：把系统白底 Drawable 内的白色/黑色状态全部替换为模块当前设定色（liveTint），
        // MediaGlass 拒画回退 drawOrigOnly 时画的是我们的颜色而不是系统白卡。
        val ourTint = runCatching { GlassStyle.liveTint(v.context) }.getOrDefault(0x00000000)
        runCatching { sanitizeQsWhiteDrawable(orig, "orig", ourTint) }
        tileBgSelf.add(v)
        val d = try {
            MediaGlassDrawable(v, orig, v)
        } catch (t: Throwable) {
            tileBgSelf.remove(v)
            return false
        }
        val ok = runCatching { v.background = d }.isSuccess
        tileBgSelf.remove(v)
        if (!ok) return false
        qsWrappedKnown.add(v)
        // dev-1192：编辑态包裹不写主 QS 的 qsTileSaved / qsTileTargets，避免名单互污。
        if (!forceEditTile) {
            qsTileSaved[v] = cur
            if (qsTileTargets.none { it === v }) qsTileTargets.add(v)
        }
        runCatching { GlassSnapshot.register(v) }
        if (!forceEditTile) runCatching { ensureQsCoveringAncestorGlass(v) }
        runCatching { v.invalidate() }
        qsApplied = true
        qsApplyCnt++
        if (brightnessDragging) hideViewForBrightnessDrag(v)
        // dev-1173：按最近手势给新包裹分类（横向左/右翻页、垂直滚动、停稳/其他）
        runCatching {
            val now = SystemClock.uptimeMillis()
            if (qsGestureAt > 0L && now - qsGestureAt <= 700L) {
                when (qsGestureMode) {
                    1 -> if (qsGestureDir < 0) qsWrapHLeft++ else if (qsGestureDir > 0) qsWrapHRight++ else qsWrapIdle++
                    2 -> qsWrapVert++
                    else -> qsWrapIdle++
                }
            } else {
                qsWrapIdle++
            }
        }
        return true
    }

    /**
     * dev-1214 §19.368：主 QS 磁贴「重绘即补」钩子。
     * 用户口径：补玻璃不及时，发现系统重绘就补画，而不是等面板出现/延时探针再补。
     * hook View.draw(Canvas) 之前：若该 View 是主 QS 磁贴类（类名缓存一次性判断）且背景还不是 MediaGlassDrawable，
     * 就当场 wrapQsTile 后再让原 draw 继续 → 系统这一帧画磁贴时背景已是玻璃，不再等 +420ms probe / 手指点一下。
     * 非磁贴类在回调头部直接返回（一次类名缓存查询）；已是玻璃的磁贴一次 instanceof 即返回，开销可忽略。
     */
    private fun installTileDrawHooks(): Int {
        if (!tileDrawHooked.compareAndSet(false, true)) return 0
        val fn = Hooks.hookFn ?: return 0
        // dev-1215 §19.369：硬件加速渲染路径走的是 `View.draw(Canvas, ViewGroup, long)`（内部 drawBackground + onDraw），
        // 根本不会调用 public `View.draw(Canvas)`——dev-1214 只 hook 了单参版，所以 磁绘0。
        // 这里把三条入口都挂上（命中同一 View 时重复回调无妨：第一次包完背景已是 MediaGlassDrawable，后续 instanceof 立即返回）。
        val cands = runCatching {
            View::class.java.declaredMethods.filter { m ->
                (m.name == "draw" && (m.parameterTypes.size == 1 || m.parameterTypes.size == 3)) ||
                    (m.name == "drawBackground" && m.parameterTypes.size == 1 &&
                        m.parameterTypes[0] == Canvas::class.java)
            }
        }.getOrNull() ?: return 0
        var ok = 0
        for (m in cands) {
            runCatching {
                fn(m, { p ->
                    val v = p.thisObject as? View ?: return@fn
                    runCatching { onViewDrawCheck(v) }
                }, null)
                ok++
            }
        }
        return ok
    }

    private fun isQsTileDrawClass(cl: Class<*>): Boolean {
        qsDrawClsCache[cl]?.let { return it }
        val n = runCatching { cl.simpleName }.getOrDefault("").lowercase()
        val r = n.contains("qstileview") || n.contains("connectivityqstile") ||
            n.contains("devicecenterqstile") || n.contains("qsmediaview") ||
            n.endsWith("tileviewimpl") || n.contains("qstile")
        qsDrawClsCache[cl] = r
        return r
    }

    private fun onViewDrawCheck(v: View) {
        // dev-1233：滑块宿主背景在 View.draw 的 drawBackground 阶段先画，必须赶在它前面压成透明。
        // dev-1261 §19.418：锁屏下拉/首展期 qsVisibleCached 未翻转时滑块也会露系统白轨，改为按自身可见判断。
        if ((isSliderBarView(v) || v.javaClass.simpleName.contains("SeekBar") ||
                resName(v).lowercase().let { it.contains("slider") || it.contains("volume") || it.contains("bright") }) &&
            !qsEditMode && v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
            v.width >= 60 && v.height >= 100 && visibleFraction(v) > 0.02f
        ) {
            runCatching { suppressSliderBg(v) }
        }
        if (!isQsTileDrawClass(v.javaClass)) return
        if (brightnessDragging) {
            hideViewForBrightnessDrag(v)
            return
        }
        qsDrawHookEntryCnt++
        val cur = v.background
        if (cur is MediaGlassDrawable) {
            // dev-1263 §19.420：连接卡白底在祖先 connectivity_tile 上，外层磁贴已是玻璃也要找覆盖型祖先补包。
            if (!qsEditMode && v.isAttachedToWindow && v.isShown) {
                val nowI = SystemClock.uptimeMillis()
                val lastI = qsInnerWrapAt[v] ?: 0L
                if (nowI - lastI >= 200L) {
                    qsInnerWrapAt[v] = nowI
                    if (runCatching { ensureQsCoveringAncestorGlass(v) }.getOrDefault(false)) return
                    if (v is android.view.ViewGroup) runCatching { wrapCoveringLightDescendants(v) }
                }
            }
            return
        }
        if (!qsEditMode && runCatching { ensureQsCoveringAncestorGlass(v) }.getOrDefault(false)) {
            // 祖先白底已补包为玻璃，当前子磁贴继续按原路径处理
        }
        if (isTransitWrapHost(v)) return
        // dev-1234：首次展开/冷启动时 qsVisibleCached 可能还落后一帧；只要该磁贴已在 QS 树且实际显示，就允许当场补玻璃。
        // dev-1256 §19.413：通知中心顶部 compact 控制行（QSTileViewImpl）不在 isInQs 子树内；自身在屏、可见比例达标、
        // 非编辑态且非锁屏时放行首帧重包，避免仅因 qsVisibleCached/!isInQs 一票跳过而停在系统白底。
        // dev-1261 §19.418：锁屏下拉展开 QS 时底层仍是锁屏，不能因 isKeyguardLocked() 跳过首帧补包。
        val compactOnScreen = !qsEditMode && v.isAttachedToWindow && v.isShown &&
            v.visibility == View.VISIBLE && visibleFraction(v) > 0.02f && !isInEditContainerHost(v)
        if (qsEditMode || (!qsVisibleCached && !isInQs(v) && !compactOnScreen)) {
            noteQsDrawSkip(v, if (!qsVisibleCached) "QS未可见" else "编辑态")
            return
        }
        if (tileBgSelf.contains(v) || addPanelBgSelf.contains(v)) return
        if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) {
            noteQsDrawSkip(v, "未显示")
            return
        }
        if (v.width < 120 || v.height < 120) {
            noteQsDrawSkip(v, "尺寸${v.width}x${v.height}")
            return
        }
        if (visibleFraction(v) <= 0.02f) {
            noteQsDrawSkip(v, "低可见${(visibleFraction(v) * 100).toInt()}")
            return
        }
        val ctx = v.context ?: return
        if (!enabled(ctx)) return
        if (wrapQsTile(v, cur)) {
            qsDrawWrapCnt++
            qsHookNewTileCnt++
            runCatching { ensureQsCoveringAncestorGlass(v) }
        } else {
            qsDrawRejCnt++
            val n = if (v is android.view.ViewGroup) runCatching { wrapCoveringLightDescendants(v) }.getOrDefault(0) else 0
            if (n > 0) bAdd("磁内包$n")
            noteQsDrawSkip(v, "包败:${qsWrapRejectReason(v, cur)}")
        }
    }

    /** dev-1264 §19.421：连接卡白底在祖先 LinearLayout:connectivity_tile 上，子磁贴已是 MediaGlassDrawable 时
     *  该白底会被先画在玻璃下面把玻璃顶成白色。直接把覆盖型浅底祖先清成透明并记住原底，让子玻璃透出真实壁纸。 */
    private fun ensureQsCoveringAncestorGlass(v: View): Boolean {
        var p = v.parent as? View
        var depth = 0
        while (p != null && depth < 3) {
            if (p.width >= 60 && p.height >= 60 &&
                p.width >= (v.width * 0.8f).toInt() && p.width <= (v.width * 1.25f).toInt() &&
                p.height >= (v.height * 0.8f).toInt() && p.height <= (v.height * 1.25f).toInt()
            ) {
                val d: android.graphics.drawable.Drawable? = p.background
                if (d != null && d !is MediaGlassDrawable && d !is android.graphics.drawable.RippleDrawable &&
                    bgVisible(d) && isQsLightCardDrawable(d) && !isDetailGlassHost(p) && !isTransitGlassHost(p) &&
                    !p.javaClass.simpleName.contains("QSTileView")
                ) {
                    if (clearAncestorCardBg(p, d)) return true
                }
            }
            p = p.parent as? View
            depth++
        }
        return false
    }

    private val qsAncestorSavedBg = java.util.WeakHashMap<View, android.graphics.drawable.Drawable?>()

    private fun clearAncestorCardBg(p: View, old: android.graphics.drawable.Drawable): Boolean {
        if (p !in qsAncestorSavedBg) qsAncestorSavedBg[p] = old
        val ok = runCatching {
            tileBgSelf.add(p)
            try { p.background = android.graphics.drawable.ColorDrawable(0) } finally { tileBgSelf.remove(p) }
        }.isSuccess
        if (!ok) return false
        qsAncestorClearCnt++
        val n = qsAncestorClearCnt
        if (n <= 8 || n % 40 == 0) {
            qsAncestorLast = "${p.javaClass.simpleName}:${resName(p).ifBlank { "-" }} ${p.width}x${p.height} n=$n"
            traceKey("祖清 ${qsAncestorLast}")
        }
        runCatching { p.invalidate() }
        return true
    }

    private fun hasCoveringMediaGlassChild(p: View, d: Drawable?): Boolean {
        if (d == null || d is MediaGlassDrawable || d is android.graphics.drawable.RippleDrawable) return false
        if (!bgVisible(d) || !isQsLightCardDrawable(d)) return false
        if (p.width < 60 || p.height < 60) return false
        val vg = p as? android.view.ViewGroup ?: return false
        for (i in 0 until vg.childCount) {
            val ch = vg.getChildAt(i)
            if (ch.width >= (p.width * 0.8f).toInt() && ch.width <= (p.width * 1.25f).toInt() &&
                ch.height >= (p.height * 0.8f).toInt() && ch.height <= (p.height * 1.25f).toInt() &&
                ch.background is MediaGlassDrawable
            ) return true
            if (ch is android.view.ViewGroup && ch.width <= (p.width * 1.25f).toInt() && ch.height <= (p.height * 1.25f).toInt()) {
                for (j in 0 until ch.childCount) {
                    val g = ch.getChildAt(j)
                    if (g.width >= (p.width * 0.8f).toInt() && g.width <= (p.width * 1.25f).toInt() &&
                        g.height >= (p.height * 0.8f).toInt() && g.height <= (p.height * 1.25f).toInt() &&
                        g.background is MediaGlassDrawable
                    ) return true
                }
            }
        }
        return false
    }

    private fun noteQsApplyRej(v: View, reason: String) {
        qsApplyRejCnt++
        val now = SystemClock.uptimeMillis()
        if (now - qsApplyRejAt >= 400L) {
            qsApplyRejAt = now
            qsApplyRejInfo = ("${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} ${v.width}x${v.height} " +
                "f=${(visibleFraction(v) * 100).toInt()} bg=${bgDesc(v.background).take(24)} 因=$reason").take(200)
            traceKey("过拒 $qsApplyRejInfo".take(220))
        }
    }

    private fun noteQsDrawSkip(v: View, reason: String) {
        val now = SystemClock.uptimeMillis()
        if (now - qsDrawSkipAt >= 400L) {
            qsDrawSkipAt = now
            qsDrawSkipInfo = ("${v.javaClass.simpleName} ${v.width}x${v.height} " +
                "f=${(visibleFraction(v) * 100).toInt()} bg=${bgDesc(v.background).take(22)} 因=$reason").take(160)
        }
    }

    /** dev-1171：懒挂 View.setBackground/setBackgroundDrawable after 钩子（只挂一次，回调内快速过滤） */
    private fun installTileBackgroundHooks() {
        if (!tileBgHooked.compareAndSet(false, true)) return
        val fn = Hooks.hookFn ?: return
        for (m in View::class.java.declaredMethods) {
            val isBgSetter = (m.name == "setBackground" || m.name == "setBackgroundDrawable") &&
                m.parameterTypes.size == 1 &&
                Drawable::class.java.isAssignableFrom(m.parameterTypes[0])
            if (!isBgSetter) continue
            runCatching {
                fn(m, { p ->
                    val v = p.thisObject as? View ?: return@fn
                    val d = p.args?.getOrNull(0) as? Drawable
                    runCatching { onTileBackgroundChanging(v, d) }
                }) { p ->
                    val v = p.thisObject as? View ?: return@fn
                    runCatching { onTileBackgroundChanged(v) }
                }
            }
        }
    }

    /** dev-1188：只在退出编辑保护期记录“玻璃底被系统替换”的前态与调用栈，不拦截原方法。 */
    private fun onTileBackgroundChanging(v: View, newBg: Drawable?) {
        if (isTransitWrapHost(v) || isTransitGlassHost(v)) return
        if (!isEditExitHookActive()) return
        if (tileBgSelf.contains(v) || addPanelBgSelf.contains(v)) return
        val oldBg = v.background
        if (oldBg !is MediaGlassDrawable || newBg is MediaGlassDrawable) return
        editExitReplaceCnt++
        editExitMediaReplacePending.add(v)
        val now = SystemClock.uptimeMillis()
        if (editExitReplaceStackCnt < 4 && now - editExitLastStackAt >= 500L) {
            editExitReplaceStackCnt++
            editExitLastStackAt = now
            val line = "${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                "${v.width}x${v.height} ${bgDesc(oldBg).take(48)}>${bgDesc(newBg).take(48)} " +
                traceUsefulStack()
            editExitHookStackInfo = line.take(420)
            traceKey("退换 $line")
        }
    }

    private fun onTileBackgroundChanged(v: View) {
        // dev-1364 §19.535：自家注入窗（title=bubblecapsule_*，如宿主小面板 bubblecapsule_panel）的行底
        // 只归 GlassPillDrawable + RowBlurRegions，不进 QS 磁贴换底包裹链；若已误包 MediaGlassDrawable，
        // 当场还原原底并从 qsTileSaved/qsTileTargets 摘出（根因：通用浅底白卡分支把 GP 当白卡包了）。
        if (isOwnCapsuleWindowView(v)) {
            noteOwnQsSkip(v, "钩")
            releaseOwnQsWrap(v, "钩")
            return
        }
        // dev-1252 §19.409：QS 隐藏态不重包；dev-1253 §19.410：展开首帧已 isShown 的磁贴放行重包。
        if (!qsVisibleCached && !v.isShown) {
            qsHiddenNoWrapCnt++
            return
        }
        // dev-1208 §19.362：过渡玻璃自己的换底回调不进入 QS 磁贴包裹链，避免形变层/ghost 被误登记成主 QS 磁贴。
        // dev-1245 §19.402：过渡期系统把方块磁贴换回 CustomSmoothCornerDrawable 时，延后到过渡结束补包一次，避免 Square 白帧残留。
        if (isTransitWrapHost(v)) {
            if (!isTransitGlassHost(v) && !inMzBlurCreate && isQsTileNode(v)) {
                // dev-1246 §19.403：收起过渡可能持续约 400ms，120ms 一次常仍落在 inTransitWrap 内；
                // 分 3 拍重试到过渡结束（隐藏后也允许，只要 attached 且有尺寸），避免底部 Square 磁贴残留白底。
                for (dly in longArrayOf(120L, 320L, 600L)) {
                    mainHandler.postDelayed({
                        if (!isTransitWrapHost(v) && !inMzBlurCreate && v.isAttachedToWindow &&
                            v.width >= 120 && v.height >= 120 && v.background !is MediaGlassDrawable) {
                            runCatching { onTileBackgroundChanged(v) }
                        }
                    }, dly)
                }
            }
            return
        }
        if (isTransitGlassHost(v) || inMzBlurCreate) return
        // dev-1264 §19.421：系统把包住玻璃磁贴的祖先卡片底（connectivity_tile 等）重新写成白底时，再次清透明。
        if (!isQsTileDrawClass(v.javaClass) && hasCoveringMediaGlassChild(v, v.background)) {
            val od = v.background
            if (od != null && clearAncestorCardBg(v, od)) return
        }
        val exitReplace = isEditExitHookActive() && editExitMediaReplacePending.remove(v)
        if (tileBgSelf.contains(v) || addPanelBgSelf.contains(v)) {
            if (exitReplace) bumpEditExitHookReason("自身钩")
            return
        }
        val ctx = v.context ?: return
        if (!enabled(ctx)) {
            if (exitReplace) bumpEditExitHookReason("功能关")
            return
        }
        if (isQsTileClassName(v.javaClass.name)) qsBgHookEntryCnt++
        // dev-1182：严格编辑态下由可见性门控决定是否重建「系统磨砂 + AGSL 透明折射」组合。
        // 普通 QS 仍走原来的 AGSL 重包。
        if (qsEditMode) {
            if (exitReplace) bumpEditExitHookReason("编辑态")
            // 编辑态只对磁贴节点或已跟踪磁贴做可见性判断，不误伤其它 View；
            // dev-1183：通用候选（第三方白块）背景被系统重绑时同样接管。
            if (addPanelSaved.containsKey(v) || isQsTileNode(v) || isEditTileCandidate(v)) markEditGlassTile(v)
            return
        }
        val known = qsTileTargets.any { it === v }
        // dev-1216 §19.370：QS 隐藏态里系统 setBackground 把已包磁贴换回原底时，不受可见性门控影响，当场换回玻璃。
        val savedBefore = qsTileSaved.containsKey(v)
        val hiddenState = !qsVisibleCached
        val cur = v.background
        if (!known && !isQsTileClassName(v.javaClass.name)) {
            // dev-1189：磁贴内部的普通 FrameLayout/ViewGroup 也可能单独画浅白底；满足尺寸/浅底/非容器门槛同样即时包裹。
            // dev-1216：隐藏态下「保存表里登记过的已包节点」（如通知筛选/编辑按钮、专辑封面）被系统换底时同样放行重包。
            val hiddenTracked = hiddenState && savedBefore && v.isAttachedToWindow
            if (!hiddenTracked && (!isMainQsCoverCandidate(v, cur) || !v.isShown || visibleFraction(v) <= 0.02f)) {
                if (exitReplace) bumpEditExitHookReason("未知类非浅底候选")
                return
            }
        }
        if (v.width in 1 until 120 || v.height in 1 until 120) {
            // 尚未布局（w/h=0）允许先包；已布局但过小的不是磁贴，跳过
            if (v.width > 0 && v.height > 0) {
                if (exitReplace) bumpEditExitHookReason("尺寸${v.width}x${v.height}")
                return
            }
        }
        if (cur is MediaGlassDrawable) {
            if (exitReplace) bumpEditExitHookReason("已是玻璃")
            return
        }
        if (cur == null && !isQsTileNode(v)) {
            if (exitReplace) bumpEditExitHookReason("空底非tile")
            return
        }
        // dev-1217 §19.371：隐藏态重包收紧——0x0/过小的回收空壳不包（等真正布局/可见后由重绘钩子/换底钩子再包）
        if (hiddenState && (v.width < 120 || v.height < 120)) {
            qsHiddenSizeSkipCnt++
            if (exitReplace) bumpEditExitHookReason("匿小壳")
            return
        }
        val ok = wrapQsTile(v, cur)
        if (ok) {
            qsEventWrapCnt++
            // dev-1209：钩子命中的新实例（不在原目标名单）单独计数，供诊断核对紧凑卡重建后是否即时收口
            if (!known) qsHookNewTileCnt++
            if (exitReplace) editExitHookWrapOkCnt++
            // dev-1216 §19.370：隐藏态系统换底 → 当场重包计数/trace（节流）
            if (hiddenState) {
                qsHiddenWrapCnt++
                val nowH = SystemClock.uptimeMillis()
                if (nowH - qsHiddenInfoAt >= 200L) {
                    qsHiddenInfoAt = nowH
                    qsHiddenInfo = ("${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                        "${v.width}x${v.height} bg=${bgDesc(cur).take(24)}").take(160)
                    traceKey("匿补 $qsHiddenInfo".take(180))
                }
            }
        } else {
            // dev-1216 §19.370：隐藏态系统换底重包被拒的原因快照
            if (hiddenState) {
                qsHiddenRejCnt++
                val nowHr = SystemClock.uptimeMillis()
                if (nowHr - qsHiddenInfoAt >= 400L) {
                    qsHiddenInfoAt = nowHr
                    qsHiddenInfo = ("拒 ${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                        "${v.width}x${v.height} bg=${bgDesc(cur).take(22)} 因=${qsWrapRejectReason(v, cur)}").take(180)
                    traceKey("匿拒 $qsHiddenInfo".take(200))
                }
            }
            // dev-1213 §19.367：记录 QS 磁贴换底钩子被拒不进玻璃的原因（连接卡白底排查）
            if (isQsTileClassName(v.javaClass.name)) {
                val nowR = SystemClock.uptimeMillis()
                qsWrapRejCnt++
                if (nowR - qsWrapRejAt >= 400L) {
                    qsWrapRejAt = nowR
                    qsWrapRejInfo = ("${v.javaClass.simpleName}:${resName(v).ifBlank { "-" }} " +
                        "${v.width}x${v.height} known=${if (known) 1 else 0} " +
                        "bg=${bgDesc(cur).take(22)} 因=${qsWrapRejectReason(v, cur)}").take(200)
                    traceKey("qs拒 $qsWrapRejInfo".take(200))
                }
            }
            if (exitReplace) {
                editExitHookWrapFailCnt++
                bumpEditExitHookReason(qsWrapRejectReason(v, cur))
            }
        }
    }

    /**
     * dev-1171 / dev-1189：120ms 节流定向补扫，优先取当前真实可见比例 >0.05 的磁贴所在分页列表容器
     * （UnifiedTileLayout / PagedUnified / RecyclerView 等），不按注册先后偏向第一页。
     * 已呈玻璃的子树不再往下遍历图标/文字，把节点预算用在未包磁贴上；总节点上限 480，不做全树 BFS。
     */
    /**
     * dev-1256 §19.413：展开通知中心时只扫顶部 compact 控制区（connectivity_tiles_wrapper / QSTileViewImpl 行）
     * 和紧凑滑块宿主，补进 qsTileTargets / qsSliderTargets 当场套玻璃。节点上限 900、深度 16，不做 9000 全树 BFS。
     * 不触碰隐藏态：仅由 enforceQsState 的 becameVisible 分支调用，且仍受 qsEditMode/收起保玻璃门控。
     */
    private fun scanCompactQsHeader(root: View?, now: Long) {
        if (qsEditMode) return
        if (now - lastQsCompactScanAt < 120L) return
        val top = root?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: qsShadeRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: qsRootCached?.takeIf { it.isAttachedToWindow && it.isShown }
            ?: return
        lastQsCompactScanAt = now
        qsCompactScanCnt++
        val q = ArrayDeque<Pair<View, Int>>()
        val seen = HashSet<View>()
        q.add(top to 0)
        seen.add(top)
        var visited = 0
        var wrapped = 0
        while (q.isNotEmpty() && visited < 900) {
            val (v, dep) = q.removeFirst()
            visited++
            val cn = v.javaClass.simpleName
            val lcn = cn.lowercase()
            val lrn = runCatching { resName(v) }.getOrDefault("").lowercase()
            val visible = v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE
            if (visible && v.width > 0 && v.height > 0 && visibleFraction(v) > 0.02f) {
                val tileLike = isQsTileDrawClass(v.javaClass) || lrn.contains("qs_square_tile") ||
                    lrn.contains("connectivity_tiles") || qsTileTargets.any { it === v }
                if (tileLike && v.width >= 120 && v.height >= 120 && !isInEditContainerHost(v)) {
                    val cur = v.background
                    if (cur !is MediaGlassDrawable && wrapQsTile(v, cur)) {
                        if (qsTileTargets.none { it === v }) qsTileTargets.add(v)
                        wrapped++
                        qsCompactWrapCnt++
                    }
                }
                // dev-1279 §19.436：滑块容器（ViewGroup，如 connectivity_slider）不是滑块，不能进 qsSliderTargets 被画整块玻璃底。
                val sliderLike = isSliderBarView(v) || (v !is ViewGroup && (lcn.contains("seekbar") ||
                    lcn.contains("slider") || lrn.contains("slider") || lrn.contains("bright") ||
                    lrn.contains("volume") || lrn.contains("seekbar")))
                if (sliderLike && v.width >= 60 && v.height >= 100 && !isInEditContainerHost(v)) {
                    if (qsSliderTargets.none { it === v }) {
                        qsSliderTargets.add(v)
                        runCatching { hookSliderDraw(v.javaClass) }
                        runCatching { v.invalidate() }
                    }
                }
            }
            if (dep < 16 && v is ViewGroup) {
                val lim = minOf(v.childCount, 32)
                for (i in 0 until lim) {
                    val ch = v.getChildAt(i) ?: continue
                    val chn = ch.javaClass.simpleName.lowercase()
                    if (chn.contains("qscustomizer") || chn.contains("edittile")) continue
                    if (seen.add(ch)) q.add(ch to dep + 1)
                }
            }
        }
        if (wrapped > 0) {
            traceKey("局补 包$wrapped 扫$visited".take(120))
        }
    }

    private fun sweepQsVisibleTiles(now: Long) {
        if (qsEditMode) return // dev-1192：编辑态只走编辑包裹，主 QS 扫包让位
        if (now - lastQsSweepAt < 120L) return
        lastQsSweepAt = now
        val scoredRoots = ArrayList<Pair<Int, ViewGroup>>()
        fun consider(p: ViewParent?) {
            if (p !is ViewGroup || p.childCount <= 0 || !p.isShown) return
            val cn = p.javaClass.simpleName.lowercase()
            val score = when {
                cn.contains("unifiedtilelayout") || cn.contains("pagedunified") || cn.contains("recyclerview") -> 4
                cn.contains("viewpager") || cn.contains("pager") -> 3
                p.childCount >= 4 -> 2
                else -> 0
            }
            if (score > 0 && scoredRoots.none { it.second === p }) scoredRoots.add(score to p)
        }
        for (t in qsTileTargets) {
            if (scoredRoots.size >= 24) break
            if (!t.isShown || !t.isAttachedToWindow || visibleFraction(t) <= 0.05f) continue
            var p: ViewParent? = t.parent
            var g = 0
            while (p != null && g < 8) {
                consider(p)
                p = p.parent
                g++
            }
        }
        scoredRoots.sortWith(compareByDescending<Pair<Int, ViewGroup>> { it.first }
            .thenBy { it.second.childCount })
        val roots = ArrayList<ViewGroup>()
        for ((_, cand) in scoredRoots) {
            if (roots.size >= 3) break
            if (roots.any { isDescendantOf(cand, it) || isDescendantOf(it, cand) }) continue
            roots.add(cand)
        }
        if (roots.isEmpty()) {
            val qr = qsRootCached ?: qsShadeRootCached
            if (qr is ViewGroup && qr.isAttachedToWindow && qr.isShown) roots.add(qr)
        } else {
            // dev-1213 §19.367：连接卡（connectivity_tiles_wrapper）不在可见磁贴的列表祖先里，
            // 只按可见目标取根会永远扫不到它；补上 QS 根做定向覆盖（节点预算仍 480）。
            val qr = qsRootCached
            if (qr is ViewGroup && qr.isAttachedToWindow && qr.isShown &&
                roots.none { it === qr } && roots.size < 4
            ) roots.add(qr)
        }
        if (roots.isEmpty()) return
        val queue = ArrayDeque<Pair<View, Int>>()
        val seen = HashSet<View>()
        for (r in roots) {
            if (seen.add(r)) queue.add(r to 0)
        }
        var visited = 0
        while (queue.isNotEmpty() && visited < 480) {
            val (node, dep) = queue.removeFirst()
            visited++
            if (node !is ViewGroup) continue
            val d = node.background
            if (d is MediaGlassDrawable) continue // 已是玻璃磁贴：不再浪费预算遍历内部图标/文字
            val cnName = node.javaClass.name
            val clsMatch = isQsTileClassName(cnName)
            val coverMatch = !clsMatch && isMainQsCoverCandidate(node, d)
            if ((clsMatch || coverMatch) && (d != null || isQsTileNode(node)) &&
                node.width >= 120 && node.height >= 120 && node.isShown && visibleFraction(node) > 0.02f
            ) {
                if (wrapQsTile(node, d)) {
                    qsSweepWrapCnt++
                    if (node.background is MediaGlassDrawable) continue
                }
            }
            if (dep < 9) {
                val cn = minOf(node.childCount, 20)
                for (i in 0 until cn) {
                    val ch = node.getChildAt(i) ?: continue
                    val lcn = ch.javaClass.simpleName.lowercase()
                    if (lcn.contains("qscustomizer") || lcn.contains("edittile")) continue
                    if (seen.add(ch)) queue.add(ch to dep + 1)
                }
            }
        }
    }

    private fun applyQsTrans() {
        val t0 = System.nanoTime()
        var visited = 0
        var changed = false
        var detailChanged = false
        for (v in qsTileTargets) {
            visited++
            // dev-1364 §19.535：主 QS 名单里的自家注入窗行（被换底钩子误收）当场摘除并还原原底。
            if (isOwnCapsuleWindowView(v)) {
                releaseOwnQsWrap(v, "扫")
                continue
            }
            // dev-1182：编辑态由可见性迟滞 + 编辑组合层统一接管，主 QS 目标在编辑期不逐个重包。
            if (qsEditMode) continue
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) continue
            val cur = v.background
            // dev-1170：已包 MediaGlassDrawable 先跳过（绝大多数帧），不再每帧对每块磁贴算 getGlobalVisibleRect
            if (cur is MediaGlassDrawable) {
                // dev-1203 §19.357：取消横屏界外主动拆包（拆了重包易因背景类型被拒，导致只剩原生底）；
                // 玻璃保留，界外部分由 drawMedia 的 clipRect 严格裁在 x>=B 内。
                continue
            }
            // dev-1180：透明/无底磁贴也继续尝试包玻璃
            if (cur != null && !bgVisible(cur) && !isQsTileNode(v)) {
                noteQsApplyRej(v, "透底非tile")
                continue
            }
            // dev-1118 §19.271：长按形变开始时磁贴面积占比会瞬间低于 0.35，之前会被跳过并露出一帧白底；
            // 只要还在屏就立刻重包，缩放/位移由 View 渲染层跟着动画走
            if (visibleFraction(v) < 0.02f) {
                // dev-1392 §19.563：编辑页平涂统一期，收纳列表离屏候选也要在滚动前先包成玻璃，
                // 避免 ScrollView 复放离屏时录下的系统原底；只对 tile_edit_scroll_view 后代放行，页外主 QS 规则不变。
                if (EDIT_PAGE_FLAT_UNIFIED && (qsEditMode || standaloneWasShown) && isAddPanelFlatHost(v)) {
                    if (wrapQsTile(v, cur)) {
                        changed = true
                        editFlatFarWrapCnt.incrementAndGet()
                    } else {
                        noteQsApplyRej(v, qsWrapRejectReason(v, cur))
                    }
                    continue
                }
                noteQsApplyRej(v, "低可见${(visibleFraction(v) * 100).toInt()}")
                continue
            }
            if (wrapQsTile(v, cur)) changed = true else noteQsApplyRej(v, qsWrapRejectReason(v, cur))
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
        val ms = (System.nanoTime() - t0) / 1_000_000L
        qsTransFrames++
        qsTransMsSum += ms
        if (visited > qsTransTilesMax) qsTransTilesMax = visited
    }

    /**
     * dev-1373 §19.544：清理已 detach（被系统销毁/回收）的托管目标引用，防止 qsTileTargets/qsTileSaved
     * 强引用旧磁贴 View 累积增长。只移除 detached 项并按其原底还原（与 probeQsNow 的 detached 还原口径一致）；
     * attached（含不可见/离屏）项一律不动，保留 dev-1216/1217「永不撤玻」口径。
     */
    private fun detachGraceHold(v: View, now: Long): Boolean {
    if (v.isAttachedToWindow) {
        qsDetachedSince.remove(v)
        return false
    }
    val since = qsDetachedSince[v] ?: run {
        qsDetachedSince[v] = now
        now
    }
    return now - since < qsDetachGraceMs
}

private fun pruneDetachedQsTargets(reason: String) {
    val now = SystemClock.uptimeMillis()
    var removed = 0
    for (v in qsTileTargets.toList()) {
        if (v.isAttachedToWindow) { qsDetachedSince.remove(v); continue }
        if (detachGraceHold(v, now)) continue
        qsDetachedSince.remove(v)
        val orig = qsTileSaved.remove(v)
        val bg = v.background
        if (bg is MediaGlassDrawable) {
            tileBgSelf.add(v)
            try {
                runCatching { v.background = orig ?: android.graphics.drawable.ColorDrawable(0) }
                runCatching { v.invalidate() }
            } finally { tileBgSelf.remove(v) }
            qsCleanRestoreCnt++
        }
        if (qsTileTargets.remove(v)) removed++
    }
    for ((v, orig) in qsTileSaved.entries.toList()) {
        if (v.isAttachedToWindow) { qsDetachedSince.remove(v); continue }
        if (detachGraceHold(v, now)) continue
        qsDetachedSince.remove(v)
        val bg = v.background
        if (bg is MediaGlassDrawable) {
            tileBgSelf.add(v)
            try {
                runCatching { v.background = orig ?: android.graphics.drawable.ColorDrawable(0) }
                runCatching { v.invalidate() }
            } finally { tileBgSelf.remove(v) }
            qsCleanRestoreCnt++
        }
        if (qsTileSaved.containsKey(v)) { qsTileSaved.remove(v); removed++ }
    }
    for (sv in qsSliderTargets.toList()) {
        if (sv.isAttachedToWindow) qsDetachedSince.remove(sv)
        else if (!detachGraceHold(sv, now) && qsSliderTargets.remove(sv)) removed++
    }
    for (tv in addPanelTiles.toList()) {
        if (tv.isAttachedToWindow) qsDetachedSince.remove(tv)
        else if (!detachGraceHold(tv, now) && addPanelTiles.remove(tv)) removed++
    }
    if (removed > 0) {
        pruneDetachedCnt.addAndGet(removed.toLong())
        pruneDetachedInfo = "$reason 裁$removed"
    }
}


    /** dev-1210 §19.364：QS 被判不可见/清根/门控关而触发 restoreQsTrans 时的只读失联快照（1s 节流）。
     *  记录触发源、q 与整窗根的关键可见属性、96 个目标各可见条件通过数与 2 条样例，用于核对是哪一子条件把 QS 判否。 */
    private fun noteQsLost(why: String, q: View?, root: View?) {
        val now = SystemClock.uptimeMillis()
        if (now - qsLostAt < 3000L) return
        qsLostAt = now
        val sb = StringBuilder("因=$why")
        if (q != null) {
            sb.append(" q=${q.javaClass.simpleName}:${resName(q).ifBlank { "-" }}#${Integer.toHexString(System.identityHashCode(q))} ${q.width}x${q.height}")
                .append(" sh=").append(if (q.isShown) 1 else 0)
                .append(" vis=").append(q.visibility)
                .append(" a=").append("%.2f".format(q.alpha))
                .append(" fr=").append("%.2f".format(visibleFraction(q)))
        } else {
            sb.append(" q=null")
        }
        if (root != null) {
            sb.append(" 根[${root.javaClass.simpleName}#${Integer.toHexString(System.identityHashCode(root))}")
                .append(" wr=").append(if (root.parent is View) 0 else 1)
                .append(" att=").append(if (root.isAttachedToWindow) 1 else 0)
                .append(" sh=").append(if (root.isShown) 1 else 0)
                .append(" vis=").append(root.visibility)
                .append(" a=").append("%.2f".format(root.alpha))
                .append(" ty=").append(root.translationY.toInt())
                .append(" fr=").append("%.2f".format(visibleFraction(root)))
                .append(" key=").append(if (isKeyguardLocked()) 1 else 0).append("]")
        }
        var att = 0
        var shn = 0
        var vis = 0
        var frn = 0
        var glass = 0
        val ex = ArrayList<String>()
        for (v in qsTileTargets) {
            val a = v.isAttachedToWindow
            if (a) att++
            val s = a && v.isShown
            if (s) shn++
            if (s && v.visibility == View.VISIBLE) vis++
            val f = visibleFraction(v)
            if (s && v.visibility == View.VISIBLE && f > 0.02f) frn++
            if (v.background is MediaGlassDrawable) glass++
            if (ex.size < 2 && s) {
                ex.add("${v.javaClass.simpleName} ${v.width}x${v.height} v${v.visibility} " +
                    "f=${(f * 100).toInt()} bg=${bgDesc(v.background).take(22)}")
            }
        }
        sb.append(" 块${qsTileTargets.size}[att$att/显$shn/vis$vis/fr$frn/玻$glass]")
        sb.append(" 裁${pruneDetachedCnt.get()}/缓${qsDetachedSince.size}")
        if (ex.isNotEmpty()) sb.append(" 例[").append(ex.joinToString(";")).append("]")
        qsLostInfo = sb.toString().take(600)
        traceKey("QS失联 $qsLostInfo".take(230))
    }

    /**
     * dev-1209 §19.363：QS 已可见，但当前没有任何在屏的玻璃磁贴目标（典型：下拉通知中心动画期间系统把紧凑
     * 连接卡/磁贴宿主换成了新实例，旧实例已 detach/隐藏，applyQsTrans 每帧都在跑却永远补不到新实例）。
     * 此时按 300ms 节流自动补扫一次并立即 applyQsTrans，每个可见窗口最多 12 次；只做列表现有目标的可见性判定，
     * 不做全树遍历（BFS 只由 probeQsNow 做一次）。
     */
    private fun tightRescanVisibleQs(now: Long, becameVisible: Boolean) {
        if (becameVisible) {
            qsTightWinCnt = 0
            qsTightLastAt = 0L
            // 可见首帧 enforceQsState 自己已按 becameVisible 做过一次 probeQsNow+applyQsTrans，这里不重复探测
            return
        }
        // dev-1250 §19.407：手势刚结束的 2.5s 内不做紧补全树扫描（这段时间展开动画/滑动最敏感），
        // 每窗上限从 12 降到 4、间隔从 300ms 放宽到 600ms，避免 39 次空转探针拖垮主线程。
        if (touchGestureMoved && !hasLiveDetailTarget() &&
            now - lastShadeTouchAt < 2500L
        ) {
            qsBurstSkipCnt++
            return
        }
        if (qsTightWinCnt >= 4) return
        if (now - qsTightLastAt < 600L) return
        var glassVis = 0
        var bareVis = 0
        for (v in qsTileTargets) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) continue
            if (v.width < 120 || v.height < 120) continue
            if (visibleFraction(v) <= 0.02f) continue
            if (v.background is MediaGlassDrawable) glassVis++
            else if (v.background == null || bgVisible(v.background!!)) bareVis++
        }
        // dev-1209 §19.363 原判据：屏内没有任何玻璃磁贴才补扫。
        // dev-1213 §19.367：其它磁贴都玻璃、唯独常驻卡（连接卡等系统不重设背景的实例）仍是裸浅底时，
        // 原判据被 glassVis>0 短路永不补扫 → 该卡一直停系统白底。这里只要还有在屏裸浅底目标就补，
        // 半玻璃场景放慢到 600ms 节流，同窗口 12 次上限不变。
        if (glassVis > 0 && bareVis == 0) return
        val partialBare = glassVis > 0 && bareVis > 0
        if (partialBare && now - qsTightLastAt < 600L) return
        if (qsTileTargets.isEmpty()) return
        qsTightLastAt = now
        qsTightWinCnt++
        qsTightProbeCnt++
        val before = qsApplyCnt
        // dev-1251 §19.408：紧补不再调用全树 probeQsNow（dev-1250 实测 43 次全为空转包0，
        // 新实例已由 setBackground/onDraw 钩子包裹），只对现有目标轻量套玻璃。
        runCatching { applyQsTrans() }
        val added = qsApplyCnt - before
        var afterGlass = 0
        var bareSample: View? = null
        for (v in qsTileTargets) {
            if (!v.isAttachedToWindow || !v.isShown || v.visibility != View.VISIBLE) continue
            if (v.width < 120 || v.height < 120) continue
            if (v.background is MediaGlassDrawable) afterGlass++
            else if (bareSample == null && visibleFraction(v) > 0.02f) bareSample = v
        }
        // dev-1214 §19.368：只有真的新增包裹才算成功；旧判据 afterGlass>0 会把“屏内已有 2 块玻璃但本次包+0”
        // 的空转也记成成功（探59/包46 全是假进展）。
        if (added > 0) qsTightWrapCnt++ else qsTightRejectCnt++
        val s = bareSample?.let {
            "${it.javaClass.simpleName}:${resName(it).ifBlank { "-" }} ${it.width}x${it.height} " +
                "sh=${if (it.isShown) 1 else 0} f=${(visibleFraction(it) * 100).toInt()} bg=${bgDesc(it.background).take(30)} " +
                "因=${qsWrapRejectReason(it, it.background)}"
        } ?: "无在屏裸目标"
        // dev-1214：无裸目标的空转不再覆盖上一次“有裸目标”的样本，便于导出时看到真实被拒样本
        if (bareSample != null || qsTightInfo.isBlank()) {
            qsTightInfo = "第${qsTightWinCnt}次 包+$added 玻璃$afterGlass 裸[$s]".take(300)
        }
        traceKey("紧补 第${qsTightWinCnt}次 包+$added 玻璃$afterGlass $s".take(220))
    }

    private fun restoreQsTrans() {
        runCatching { if (brightnessDragging) endBrightnessDrag() }
        clearBBlurCache()
        restoreAllSliderLayers()
        sliderActiveDraw.clear()
        if (addPanelBlurOn || addPanelNativeOn || addPanelSaved.isNotEmpty() ||
            editReleasedSaved.isNotEmpty() || addPanelActive || addPanelTiles.isNotEmpty()
        ) {
            restoreAddPanelTiles()
        }
        if (qsTileSaved.isEmpty() && qsDetailSaved.isEmpty() && qsDetailLayers.isEmpty() &&
            detailSoftwareSaved.isEmpty() && !qsApplied
        ) return
        var n = 0
        for ((v, orig) in qsTileSaved.toList()) {
            val cur = v.background
            if (cur is MediaGlassDrawable) {
                // dev-1181：恢复必须加防重入，否则 setBackground after 钩子会立刻重包回 MediaGlassDrawable
                tileBgSelf.add(v)
                try {
                    runCatching { v.background = orig ?: android.graphics.drawable.ColorDrawable(0) }
                    runCatching { v.invalidate() }
                } finally {
                    tileBgSelf.remove(v)
                }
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

    private fun hasVisibleLightBg(v: View): Boolean {
        val d = v.background ?: return false
        return d !is MediaGlassDrawable && bgVisible(d) && isQsLightCardDrawable(d)
    }

    /** 排除 Ripple 这类“包装器透明但 opacity 报半透明”的背景，识别真正在画实色/渐变/圆角白底的节点。 */
    private fun hasSolidLightBg(v: View): Boolean {
        val d = v.background ?: return false
        if (d is MediaGlassDrawable || d is android.graphics.drawable.RippleDrawable ||
            !bgVisible(d) || !isQsLightCardDrawable(d)
        ) return false
        if (d is android.graphics.drawable.ColorDrawable) return (d.color ushr 24) >= 0x20
        return true
    }

    /** 透明外层磁贴内部若已有覆盖 >=72% 面积的可见浅底节点，让内层画玻璃，避免只包透明壳被白底盖住。 */
    private fun hasCoveringLightDescendant(v: View): Boolean {
        val va = v.width.toLong() * v.height.toLong()
        if (va <= 0L || v !is android.view.ViewGroup || v.childCount == 0) return false
        val q = ArrayDeque<Pair<android.view.ViewGroup, Int>>()
        val seen = HashSet<View>()
        q.addLast(v to 0)
        var visited = 0
        while (q.isNotEmpty() && visited < 28) {
            val (cur, depth) = q.removeFirst()
            for (i in 0 until minOf(cur.childCount, 16)) {
                val ch = cur.getChildAt(i) ?: continue
                if (!seen.add(ch)) continue
                visited++
                if (ch.width >= 60 && ch.height >= 60 && ch.isShown) {
                    val ca = ch.width.toLong() * ch.height.toLong()
                    val inner = ch.background
                    if (ca.toFloat() / va >= 0.72f && inner != null && inner !is MediaGlassDrawable &&
                        inner !is android.graphics.drawable.BitmapDrawable &&
                        inner !is android.graphics.drawable.RippleDrawable &&
                        ch !is android.widget.TextView && ch !is android.widget.ImageView &&
                        bgVisible(inner) && isQsLightCardDrawable(inner)
                    ) return true
                }
                if (depth < 3 && ch is android.view.ViewGroup && ch.childCount > 0) q.addLast(ch to (depth + 1))
            }
        }
        return false
    }

    /** dev-1235 §19.392：把磁贴内部覆盖 >=72% 面积的浅色子底逐个包成 MediaGlassDrawable。 */
    private fun wrapCoveringLightDescendants(v: View): Int {
        if (v !is android.view.ViewGroup) return 0
        val va = v.width.toLong() * v.height.toLong()
        if (va <= 0L) return 0
        val q = ArrayDeque<Pair<android.view.ViewGroup, Int>>()
        var wrapped = 0
        val seen = HashSet<View>()
        q.addLast(v to 0)
        var visited = 0
        while (q.isNotEmpty() && visited < 28) {
            val (cur, depth) = q.removeFirst()
            for (i in 0 until minOf(cur.childCount, 16)) {
                val ch = cur.getChildAt(i) ?: continue
                if (!seen.add(ch)) continue
                visited++
                val ca = ch.width.toLong() * ch.height.toLong()
                val inner = ch.background
                if (ch.width >= 60 && ch.height >= 60 && ch.isShown && ca.toFloat() / va >= 0.72f &&
                    inner != null && inner !is MediaGlassDrawable &&
                    inner !is android.graphics.drawable.BitmapDrawable &&
                    inner !is android.graphics.drawable.RippleDrawable &&
                    ch !is android.widget.TextView && ch !is android.widget.ImageView &&
                    isQsLightCardDrawable(inner)
                ) {
                    if (wrapQsTile(ch, inner)) wrapped++
                }
                if (depth < 3 && ch is android.view.ViewGroup && ch.childCount > 0) q.addLast(ch to (depth + 1))
            }
        }
        return wrapped
    }

    /**
     * dev-1189：主 QS 非 `*QSTileView*` 类名的实际浅白底承载层候选。
     * 只收 120px 以上、非图标/文字/按钮/滑块、非多磁贴容器的可见浅底 View；纯透明外层由磁贴自身规则处理。
     */
    private fun isMainQsCoverCandidate(v: View, d: Drawable? = v.background): Boolean {
        if (d == null || d is MediaGlassDrawable || !bgVisible(d) || !isQsLightCardDrawable(d)) return false
        // dev-1364 §19.535：自家注入窗（bubblecapsule_*）的视图永远不是 QS 浅底白卡候选
        // （GlassPillDrawable 类名含 Drawable 会被 isQsLightCardDrawable 放行，是本轮误包根因）。
        if (isOwnCapsuleWindowView(v)) return false
        val w = v.width
        val h = v.height
        if (w < 120 || h < 120) return false
        val sw = v.resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val sh = v.resources.displayMetrics.heightPixels.coerceAtLeast(600)
        if (w > (sw * 0.48f).toInt() || h > (sh * 0.26f).toInt()) return false
        if (v is android.widget.TextView || v is android.widget.ImageView ||
            v is android.widget.Button || v is android.widget.CompoundButton
        ) return false
        val cn = v.javaClass.simpleName.lowercase()
        val rn = resName(v).lowercase()
        val badCn = listOf(
            "slider", "seekbar", "progress", "indicator", "icon", "label", "textview", "title",
            "subtitle", "button", "switch", "remove", "minus", "done", "footer"
        )
        val badRn = listOf(
            "slider", "seekbar", "indicator", "icon", "_text", "text_", "tile_label", "label_",
            "title", "subtitle", "button", "switch", "remove", "minus", "done", "footer"
        )
        if (badCn.any { cn.contains(it) } || badRn.any { rn.contains(it) }) return false
        if (d is android.graphics.drawable.ColorDrawable && !v.isClickable) return false
        // 多磁贴的直接父容器不是一张卡（含回收态嵌套 ViewGroup）
        if (v is android.view.ViewGroup && v.childCount >= 2) {
            var tileKids = 0
            for (i in 0 until minOf(v.childCount, 16)) {
                val ch = v.getChildAt(i) ?: continue
                if (isQsTileClassName(ch.javaClass.name)) tileKids++
            }
            if (tileKids >= 2) return false
        }
        if (qsEditMode && isEditContainerAncestor(v)) return false
        return true
    }

    /**
     * 同尺寸嵌套背景去重：优先可见面积大的；同块嵌套时优先“自身正在画可见浅底”的节点，再优先磁贴节点，
     * 避免只包外层透明/薄壳，让内层白底继续盖在玻璃上面。最终上限 96，且 probe 侧另行保护在屏旧目标。
     */
    private fun selectQsCards(raw: List<View>): List<View> {
        // dev-1309 §19.465：预计算 visibleFraction/isQsTileNode，避免排序比较器里 O(n log n) 次重复
        // getGlobalVisibleRect/lowercase（探相显示「收」占 18ms 的主要候选来源之一）。
        data class ScoredCard(val v: View, val frac: Float, val tile: Boolean)
        val light = raw.filter { v ->
            val d = v.background
            val hasLight = d != null && d !is MediaGlassDrawable && isQsLightCardDrawable(d) && bgVisible(d)
            when {
                hasLight -> true
                isQsTileNode(v) -> !hasCoveringLightDescendant(v)
                else -> false
            }
        }.distinctBy { System.identityHashCode(it) }
            .map { v -> ScoredCard(v, visibleFraction(v), isQsTileNode(v)) }
            .sortedWith(
                compareByDescending<ScoredCard> { if (it.frac > 0.05f) 1 else 0 }
                    .thenByDescending { if (hasSolidLightBg(it.v)) 1 else 0 }
                    .thenByDescending { if (it.tile) 1 else 0 }
                    .thenByDescending { if (hasVisibleLightBg(it.v)) 1 else 0 }
                    .thenByDescending { it.v.width.toLong() * it.v.height.toLong() }
            ).map { it.v }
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
            if (kept.size >= 96) break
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
        v: View, dep: Int, sw: Int, sh: Int, recentTouch: Boolean, out: MutableList<View>,
        inQs: Boolean = false
    ) {
        if (dep > 30 || out.size >= 64) return
        // dev-1175：QS 子树内不找详情卡；先做宽高/面积便宜判断，最后才查可见性与背景，
        // 避免展开全树扫描时每个节点都调 isShown()/bgVisible 拖慢到百毫秒级
        if (inQs) return
        val dw = v.width
        val dh = v.height
        if (dw <= 0 || dh <= 0) return
        val bigCard = dw >= sw * 0.62f && dh >= sh * 0.20f && dh <= sh * 0.90f
        val morphSize = recentTouch && dw >= sw * 0.30f && dh >= sh * 0.075f && dh <= sh * 0.92f
        if (!bigCard && !morphSize) return
        if (v.visibility != View.VISIBLE || !v.isShown) return
        val dbg = v.background
        val dbgShow = dbg != null && bgVisible(dbg)
        val morphCard = morphSize && (dbgShow || isDetailNamed(v))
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
            (v !is ViewGroup && qsSliderTargets.any { it === v })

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

    /** dev-1260 §19.417：磁贴玻璃有效退场系数；自身在屏且整窗未收起时忽略被隐藏主 QS 容器污染的全局退场值。 */
    private fun glassEffectiveFade(v: View): Float {
        val f = exitFadeNow()
        if (f >= 0.004f) return f
        val ownVisible = v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
            v.width >= 80 && v.height >= 40 && visibleFraction(v) > 0.02f
        if (!ownVisible || qsEditMode) return f
        if (runCatching { mainQsCollapseReason(v) != null }.getOrDefault(false)) return f
        return 1f
    }

    /** dev-1256 §19.413：紧凑态滑块自身在屏且非收起退场时，不因 mz_qs_root 祖先 alpha=0 导致的退场值归零而拒画。 */
    private fun sliderEffectiveFade(v: View): Float {
        val f = exitFadeNow()
        if (f >= 0.004f) return f
        val ownVisible = v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE &&
            v.width >= 60 && v.height >= 100 && visibleFraction(v) > 0.02f
        if (!ownVisible || qsEditMode) return f
        if (runCatching { mainQsCollapseReason(v) != null }.getOrDefault(false)) return f
        return 1f
    }

    /** dev-1277 §19.434：滑块玻璃圆角取系统轮廓/原生背景圆角，不再硬编码 min(w,h)*0.5 的胶囊形。 */
    private fun sliderCornerRadius(v: View): Float {
        val half = minOf(v.width, v.height) * 0.5f
        val o = Outline()
        runCatching { v.outlineProvider?.getOutline(v, o) }
        if (o.radius > 0.5f) return minOf(o.radius, half)
        val bg = v.background
        val bgt = if (bg is MediaGlassDrawable) bg.orig else bg
        val dr = drawableRadiusOf(bgt)
        if (dr > 0.5f) return minOf(dr, half)
        // 系统滑块自身圆角（非胶囊）：优先取 systemui 尺寸资源，取不到按 24dp（约 60px）兜底。
        val res = v.resources
        for (nm in arrayOf("qs_slider_corner_radius", "qs_slider_radius", "mz_qs_slider_radius",
                "mz_slider_corner_radius", "slider_corner_radius", "control_center_slider_radius")) {
            val id = runCatching { res.getIdentifier(nm, "dimen", "com.android.systemui") }.getOrDefault(0)
            if (id != 0) {
                val px = runCatching { res.getDimension(id) }.getOrDefault(0f)
                if (px > 0.5f) return minOf(px, half)
            }
        }
        return minOf(24f * res.displayMetrics.density, half)
    }

    private fun sliderDrawBefore(v: View, cv: Canvas) {
        if (brightnessDragging && v !== brightnessDragSlider) {
            hideViewForBrightnessDrag(v)
            return
        }
        if ((v is ViewGroup && !v.javaClass.simpleName.contains("SeekBar")) ||
            !isSliderBarView(v) || !enabled(v.context) || !v.isShown ||
            v.width < 60 || v.height < 100
        ) {
            if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
            return
        }
        if (detailCoveringMainQs()) {
            parkMainQsForDetail(v)
            if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
            restoreSliderLayersIfHidden(v)
            return
        }
        val ctx = v.context
        // dev-1224 §19.378 路线A：滑块动画期同主 QS 不按窗a/收a撤画，继续画玻璃随系统 alpha 淡出；
        // 仅窗口 Surface 转场（lastPanelSurfAlpha<0.5）由 drawBNativeBlurCenter「窗收」停系统模糊并交快照/AGSL。
        // dev-1200 §19.354：滑块在横屏左界 B 外时交还原生绘制，跨界时只画有效可见子矩形。
        val sLand = isMainQsBoundaryHost(v)
        val sStorageSv = storageScrollViewOf(v)
        if (sStorageSv != null) attachStorageScrollClipListener(sStorageSv)
        val sClip = when {
            isLandscapeGeometry(v) -> {
                moduleVisibleLocalRect(v, cv, enforceLandBoundary = true, minW = 4f, minH = 4f)
            }
            sStorageSv != null -> {
                storageVisibleLocalRect(v, cv, minW = 4f, minH = 4f)
            }
            else -> {
                qsClipFullCnt++
                android.graphics.RectF(0f, 0f, v.width.toFloat(), v.height.toFloat())
            }
        }
        if (sClip == null) {
            landBoundBReject.incrementAndGet()
            if (sStorageSv != null) storageEmptyCnt.incrementAndGet()
            parkBBlur(v)
            if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
            restoreSliderLayersIfHidden(v)
            return
        }
        val sPartial = sClip.left > 0.5f || sClip.top > 0.5f ||
            sClip.right < v.width - 0.5f || sClip.bottom < v.height - 0.5f
        val frosted = runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val classic = runCatching { GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        val pauseSliderAgsl = pauseTopQsAgsl(v, "滑")
        val editFlat = EDIT_PAGE_FLAT_UNIFIED && isEditPageFlatHost(v)
        var faceClipSaved = false
        try {
            if (sPartial) {
                cv.save()
                faceClipSaved = true
                cv.clipRect(sClip)
            }
            if (editFlat) {
                // dev-1391 §19.562：编辑页滑块与磁贴统一——系统蓝条/轨道 onDraw 之前，
                // 一次合成绘制「宿主 alpha × solidTint alpha 纯色圆角底 + Qyin 主光/背光」；
                // 不再走系统 B 模糊/AGSL 边缘，滚动/fling 也不暂停。
                val pillR = sliderCornerRadius(v)
                parkBBlur(v)
                val coatOk = drawAddPanelFlatAuto(v, cv, pillR, 1f)
                bAdd(if (coatOk) "滑.平光" else "滑.平色")
            } else if (frosted && !classic) {
                // dev-1194 §19.348 目标 B：滑块磨砂中心在 onDraw 前层画系统实时模糊 + liveTint，
                // 蓝条与进度层随后由系统 onDraw 画在模糊之上，蓝条本身不被模糊/二次染色。
                val pillR = sliderCornerRadius(v)
                val tintRawS = runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0x00000000)
                val tint = ((android.graphics.Color.alpha(tintRawS) * 1.35f).toInt().coerceIn(0, 210) shl 24) or
                    (tintRawS and 0x00FFFFFF)
                // dev-1282 §19.438：与通知卡同曲线，模糊/边缘不再提前按自定义 sFade 衰减，统一由 RenderNode alpha 淡入淡出。
                val sFade = 1f
                var centerOk = drawBNativeBlurCenter(
                    v, cv, pillR, tint, sFade, minW = 4, minH = 4, zone = "滑"
                )
                if (!centerOk) {
                    // dev-1204 §19.358：只有 create/param/cool 才补旧快照磨砂；淡出/不可见/收起/界裁等直接交原生。
                    if (bMissAllowsSnapshot(bLastMissCode)) {
                        val plan = buildPlan(v, v.width, v.height, pillR, 0, 0, false, 1f)
                        if (plan != null) centerOk = drawFrostedFace(v, cv, plan, drawRim = false)
                        if (centerOk) {
                            bBlurFallbackCnt++
                            bAdd("滑.snap")
                        }
                    }
                }
                if (!centerOk) {
                    bAdd("滑.fail")
                    bSyncPark(v, "滑.${bLastMissCode.take(12)}")
                    if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
                    restoreSliderLayersIfHidden(v)
                    return
                }
            } else if (!pauseSliderAgsl) {
                // 非磨砂（透明/纹理）：仍走整面 AGSL，需透镜开启；收纳面板暂停对照期交系统原轨。
                if (!drawSliderGlass(v, cv, exitFadeNow(), edgeOnly = false)) {
                    if (sliderActiveDraw.remove(v) == true) runCatching { cv.restore() }
                    restoreSliderLayersIfHidden(v)
                    return
                }
            }
        } finally {
            if (faceClipSaved) runCatching { cv.restore() }
        }
        runCatching { ensureSliderLayers(v) }
        // dev-1109：原绘制的蓝条/白轨（已压制）可能超出胶囊圆角范围（矩形/小圆角进度层），
        // 在 onDraw 前把画布裁到整条胶囊圆角路径内，蓝条不再溢出条带底部/边角。
        // dev-1110：save/active 成对管理，clipPath 异常时立即 restore，避免 Canvas 状态失衡
        var saved = false
        try {
            val r = sliderCornerRadius(v)
            val pill = Path()
            pill.addRoundRect(0f, 0f, v.width.toFloat(), v.height.toFloat(),
                r, r, Path.Direction.CW)
            cv.save()
            saved = true
            sliderActiveDraw[v] = true
            cv.clipPath(pill)
            cv.clipRect(sClip)
        } catch (_: Throwable) {
            sliderActiveDraw.remove(v)
            if (saved) runCatching { cv.restore() }
        }
    }

    private fun sliderDrawAfter(v: View, cv: Canvas) {
        val active = sliderActiveDraw.remove(v) == true
        if (!active) return
        try {
            // dev-1235：系统可能在 onDraw 内重写轨道层，画后立即再压一次，避免下一次滑诊仍见白轨 Gradient。
            runCatching { ensureSliderLayers(v) }
            if (EDIT_PAGE_FLAT_UNIFIED && isEditPageFlatHost(v)) return
            val pauseSliderAgsl = pauseTopQsAgsl(v, "滑")
            if (enabled(v.context) && v.isShown && !pauseSliderAgsl) {
                // dev-1194：磨砂 before 只画了系统模糊中心，这里统一只画一次 edgeOnly 边缘带，
                // 蓝条不被二次染色；磨砂边缘用完整强度，透明档维持原 0.30 补边。
                val frosted = runCatching { GlassStyle.enabled(v.context) }.getOrDefault(false)
                val sFade = sliderEffectiveFade(v)
                // dev-1235 §19.391：滑块系统模糊与 AGSL 边缘必须成套；边缘失败先整面兜底，仍失败则撤 B 模糊。
                var ok = drawSliderGlass(v, cv, (if (frosted) 1f else 0.30f) * sFade, edgeOnly = true)
                if (!ok && frosted) {
                    ok = drawSliderGlass(v, cv, sFade, edgeOnly = false)
                    if (ok) bAdd("滑.rim整") else {
                        bAdd("滑.rim败")
                        parkBBlur(v)
                        bRimInfo = "${v.javaClass.simpleName}:滑块撤B".take(96)
                    }
                }
            }
        } finally {
            runCatching { cv.restore() }
        }
    }

    internal fun drawSliderGlass(host: View, canvas: Canvas, glassAlpha: Float = 1f, edgeOnly: Boolean = false): Boolean {
        val ctx = host.context ?: return false
        val alpha = glassAlpha.coerceIn(0f, 1f)
        if (alpha < 0.004f) return false
        // drawSliderGlass 是纯 AGSL 绘制（整面或边缘带），受透镜开关控制；磨砂中心不经过本函数。
        val on = enabled(ctx) &&
            runCatching { GlassStyle.lensOn(ctx) && !GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        if (!on) return false
        val w = host.width
        val h = host.height
        if (w < 60 || h < 100 || !host.isShown || !parentVisible(host)) return false
        if (!GlassGpu.available()) return false
        val r = sliderCornerRadius(host)
        val plan = buildPlan(host, w, h, r, 0, 0, false, alpha) ?: return false
        return draw(host, canvas, plan, edgeOnly = edgeOnly)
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
        // dev-1262 §19.419：Flyme 锁屏下拉控制中心的系统白轨可能是低 alpha 半透明白（如 #33FFFFFF），
        // 旧阈值 alpha>=80 会漏判导致整条轨道不压制；降到 24，仍由饱和度检查排除蓝色进度条。
        val all = allColorsOf(d).filter { android.graphics.Color.alpha(it) >= 24 }
        if (all.isEmpty()) return false
        val hasLight = all.any {
            android.graphics.Color.red(it) >= 200 && android.graphics.Color.green(it) >= 200 &&
                android.graphics.Color.blue(it) >= 200 && android.graphics.Color.alpha(it) >= 24
        }
        val hasSaturated = all.any {
            val r = android.graphics.Color.red(it)
            val g = android.graphics.Color.green(it)
            val b = android.graphics.Color.blue(it)
            (maxOf(r, g, b) - minOf(r, g, b)) > 60
        }
        return hasLight && !hasSaturated
    }

    private fun suppressSliderBg(v: View) {
        val bgNow = runCatching { v.background }.getOrNull() ?: return
        if (bgNow is MediaGlassDrawable) return
        if (sliderBgSaved.containsKey(v)) {
            if (bgNow !is android.graphics.drawable.ColorDrawable) {
                runCatching { v.background = android.graphics.drawable.ColorDrawable(0) }
            }
            return
        }
        if (isWhiteTrackLayer(bgNow)) {
            sliderBgSaved[v] = bgNow
            runCatching { v.background = android.graphics.drawable.ColorDrawable(0) }
        }
    }

    private fun ensureSliderLayers(v: View) {
        // dev-1233：音量条等滑块宿主自身带浅色轨道背景时，背景会在 onDraw 后把玻璃盖回系统灰白；压制为透明。
        suppressSliderBg(v)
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
        sliderBgSaved.remove(v)?.let { bg ->
            runCatching { if (v.background == null || v.background is android.graphics.drawable.ColorDrawable) v.background = bg }
        }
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

    /** dev-1259 §19.416：滑块短暂画失败/过渡中不还原系统白轨，只有真正隐藏后才还原；避免滚动/收起瞬间白轨回归。 */
    private fun restoreSliderLayersIfHidden(v: View) {
        val shown = runCatching {
            v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE && visibleFraction(v) > 0.02f
        }.getOrDefault(false)
        if (shown && !qsEditMode) return
        restoreSliderLayersFor(v)
    }

    private fun restoreAllSliderLayers() {
        val keys = ArrayList<View>(sliderSaved.keys)
        for (v in sliderBgSaved.keys) if (keys.none { it === v }) keys.add(v)
        for (v in keys) {
            // dev-1257 §19.414：主 QS 收起时，通知中心紧凑态仍可见的滑块不能被恢复成系统白轨；
            // 只还原已隐藏的滑块，可见的继续保留 NoDraw 玻璃轨道，避免滑块上半段发白/发灰。
            val stillShown = runCatching {
                v.isAttachedToWindow && v.isShown && v.visibility == View.VISIBLE && visibleFraction(v) > 0.02f
            }.getOrDefault(false)
            if (stillShown && !qsEditMode) continue
            restoreSliderLayersFor(v)
        }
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

    /**
     * dev-1363 §19.534：v 是否位于模块自家注入的悬浮窗里（窗口根 LayoutParams.title 以 bubblecapsule_ 开头，
     * 如宿主小面板 bubblecapsule_panel / 承载行 bubblecapsule_carrier / 花窗 bubblecapsule_flower）。
     * 这类窗里的行底色由模块自己的 GlassPillDrawable + RowBlurRegions 负责，ShadeGlassSkin 的媒体卡包装
     * 与 B 模糊路径不得接管，否则横屏只剩顶部一条平色紫带（异常截图 11:57:50/55）。
     */
    private fun isOwnCapsuleWindowView(v: View?): Boolean {
        var cur: View = v ?: return false
        var guard = 0
        while (guard < 32) {
            val p = cur.parent
            if (p is View) {
                cur = p
                guard++
                continue
            }
            break
        }
        val lp = runCatching { cur.layoutParams as? android.view.WindowManager.LayoutParams }.getOrNull()
        val title = lp?.title?.toString().orEmpty()
        return title.startsWith("bubblecapsule_")
    }

    private fun ownWindowTitle(v: View?): String {
        var cur: View = v ?: return "-"
        var guard = 0
        while (guard < 32) {
            val p = cur.parent
            if (p is View) {
                cur = p
                guard++
                continue
            }
            break
        }
        val lp = runCatching { cur.layoutParams as? android.view.WindowManager.LayoutParams }.getOrNull()
        return lp?.title?.toString().orEmpty().ifBlank { "-" }
    }

    /** dev-1363 §19.534：自家注入窗的行误入媒体卡/B 路径时记一笔只读诊断（200ms 节流）。 */
    internal fun noteOwnMediaPath(host: View, orig: Drawable?) {
        ownMediaPathCnt++
        val now = SystemClock.uptimeMillis()
        if (now - ownMediaPathAt < 200L) return
        ownMediaPathAt = now
        ownMediaPathInfo = "@${ownWindowTitle(host)} ${host.width}x${host.height} " +
            "原=${orig?.javaClass?.simpleName ?: "-"} 裹=${mediaWraps[host] != null}"
    }

    /** dev-1364 §19.535：记录一次「QS 磁贴换底链在自家注入窗上被拦」（200ms 节流末条）。 */
    private fun noteOwnQsSkip(v: View, why: String) {
        ownQsSkipCnt++
        val now = SystemClock.uptimeMillis()
        if (now - ownQsSkipAt < 200L) return
        ownQsSkipAt = now
        ownQsSkipInfo = "$why@${ownWindowTitle(v)} ${v.width}x${v.height} " +
            "底=${v.background?.javaClass?.simpleName ?: "-"}"
    }

    /**
     * dev-1364 §19.535：把被 QS 磁贴换底链误包成 MediaGlassDrawable 的自家注入窗行还原为原底（GlassPillDrawable），
     * 并摘出 qsTileSaved/qsTileTargets（含 qs 编辑名单），不再走主 QS 玻璃/B 模糊路径。
     */
    private fun releaseOwnQsWrap(v: View, why: String): Boolean {
        val cur = v.background
        val fromQs = qsTileSaved.containsKey(v) || qsTileTargets.any { it === v }
        if (cur !is MediaGlassDrawable && !fromQs) return false
        val orig = if (cur is MediaGlassDrawable) cur.orig else null
        qsTileSaved.remove(v)
        qsTileTargets.removeAll { it === v }
        if (cur is MediaGlassDrawable && orig != null) {
            tileBgSelf.add(v)
            try {
                runCatching { v.background = orig }
                runCatching { v.invalidate() }
            } finally {
                tileBgSelf.remove(v)
            }
            val n = ownQsUnwrapCnt + 1
            ownQsUnwrapCnt = n
            ownQsUnwrapInfo = "$why@${ownWindowTitle(v)} ${v.width}x${v.height} " +
                "解=${orig.javaClass.simpleName}"
        }
        return true
    }

    private fun wrapMediaView(bg: View, candidate: View) {
        // dev-1363 §19.534（只读诊断版）：只记录「自家注入窗（bubblecapsule_*）的行被媒体卡包装扫到」这一事实，
        // 不拦截、不改变任何包装/材质行为；是否禁止包装留待用户确认后另版处理。
        if (isOwnCapsuleWindowView(bg) || isOwnCapsuleWindowView(candidate)) {
            ownWrapBlockCnt++
            ownWrapBlockInfo = "${bg.javaClass.simpleName}@${ownWindowTitle(bg)} ${bg.width}x${bg.height} " +
                "bg=${bg.background?.javaClass?.simpleName ?: "-"} 候=${candidate.javaClass.simpleName}"
            if (ownWrapBlockCnt <= 3) traceKey("自窗裹到 $ownWrapBlockInfo")
        }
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

    internal fun isLandscapeMediaCapsuleHost(v: View): Boolean =
        isLandscapeGeometry(v) && synchronized(mediaWraps) { mediaWraps.containsKey(v) }

    private fun mediaRadius(view: View, w: Int, h: Int): Float {
        // dev-1315 §19.472：横屏通知中心的系统媒体卡（宽条 880x159，原生 outline 只给 22px≈8dp）
        // 与宿主行同一口径；dev-1346 §19.517 横竖屏同按「大胶囊形状」：圆形=短边一半，方形=8dp。
        if (isLandscapeMediaCapsuleHost(view)) {
            val short = minOf(w, h)
            return if (GlassStyle.capsuleSquare(view.context)) {
                minOf(8f * view.resources.displayMetrics.density, short * 0.5f)
            } else short * 0.5f
        }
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
        // dev-1208 §19.362：过渡宿主（形变层/弹窗/ghost）沿用详情大卡 0.06 短边圆角口径。
        val detail = qsDetailTargets.any { it === host } || qsDetailLayers.containsKey(host) ||
            isTransitGlassHost(host) || isTransitGlassHost(view)
        return minOf(w, h) * (if (detail) 0.06f else 0.14f)
    }

    private fun isDetailGlassHost(host: View): Boolean {
        val mapped = detailHostOf(host)
        return (host as? MediaGlassLayerView)?.detailRole == true ||
            detailLayerHost.containsKey(host) ||
            qsDetailTargets.any { it === host || it === mapped } ||
            qsDetailLayers.containsKey(host) || qsDetailLayers.containsKey(mapped)
    }

    /** dev-1195：详情玻璃层创建/绘制/移除短时间线；绘制帧只留前 12 帧和每 60 帧采样。 */
    private fun recordDetailLayerEvent(
        layer: View,
        event: String,
        ok: Boolean? = null,
        countFrame: Boolean = false
    ) {
        val frame = if (countFrame) {
            detailLayerFrameCnt++
            detailLayerFrameCnt
        } else {
            detailLayerFrameCnt
        }
        if (countFrame && frame > 12L && frame % 60L != 0L) return
        val host = detailLayerHost[layer]
        val ancA = runCatching { editAncestorAlpha(layer) }.getOrDefault(-1f)
        val line = buildString {
            append(traceWall()).append(' ').append(event)
            if (countFrame) append('#').append(frame)
            if (ok != null) append(" ok=").append(if (ok) 1 else 0)
            append(' ').append(layer.width).append('x').append(layer.height)
            append(" a=").append(layer.alpha)
            append(" anc=").append(ancA)
            append(" ha=").append(host?.alpha ?: "-")
            append(" shown=").append(if (layer.isShown) 1 else 0)
            append(" att=").append(if (layer.isAttachedToWindow) 1 else 0)
            if (host != null) append(" host=").append(viewTraceId(host).take(72))
        }.take(240)
        detailLayerLastInfo = line
        synchronized(detailLayerEvents) {
            detailLayerEvents.addLast(line)
            while (detailLayerEvents.size > 14) detailLayerEvents.removeFirst()
        }
    }

    private fun detailLayerSummary(): String {
        val hist = synchronized(detailLayerEvents) {
            detailLayerEvents.joinToString("｜")
        }
        if (detailLayerFrameCnt <= 0L && hist.isBlank()) return ""
        return " 详情层=帧$detailLayerFrameCnt" +
            (if (detailLayerLastInfo.isNotBlank()) " 末[${detailLayerLastInfo.take(220)}]" else "") +
            (if (hist.isNotBlank()) " 史[${hist.take(520)}]" else "")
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

    /** dev-1227 §19.381：冻结可见主 QS 玻璃未绘/未包现场（只读，不做任何重绘/换底）。 */
    private fun noteQsWhiteFreeze(
        host: View, orig: Drawable?, drawAlpha: Float, why: String,
        bgOverride: Drawable? = null
    ) {
        runCatching {
            if (!host.isAttachedToWindow || host.visibility != View.VISIBLE || !host.isShown) return
            if (host.alpha <= 0.05f || drawAlpha <= 0.05f) return
            val anc = editAncestorAlpha(host)
            if (anc <= 0.05f) return
            if (host.width < 80 || host.height < 40) return
            if (!isInQs(host) || isDetailGlassHost(host) || isTransitGlassHost(host)) return
            // dev-1228 §19.382：横向第二页/屏外磁贴 isShown=true 但坐标在屏外（如 @1168），
            // 会因 moduleVisibleLocalRect 返回 null 被记成"界裁"误报；要求真有屏内可见矩形。
            val gr = android.graphics.Rect()
            val gv = runCatching { host.getGlobalVisibleRect(gr) }.getOrDefault(false)
            if (!gv || gr.width() < 40 || gr.height() < 24) return
            val now = SystemClock.uptimeMillis()
            if (now - qsWhiteFreezeLastAt < 80L) return
            qsWhiteFreezeLastAt = now
            val loc = IntArray(2)
            runCatching { host.getLocationOnScreen(loc) }
            val bg = bgOverride ?: runCatching { host.background }.getOrNull()
            val rn = runCatching { resName(host) }.getOrDefault("")
            val info = (viewTraceId(host).take(24) + (if (rn.isNotEmpty()) ":$rn" else "") +
                " ${host.width}x${host.height}@${loc[0]},${loc[1]} a=${"%.2f".format(host.alpha)}" +
                " anc=${"%.2f".format(anc)} da=${"%.2f".format(drawAlpha)}" +
                " bg=${if (bg is MediaGlassDrawable) "MediaGlass" else bgDesc(bg).take(24)}" +
                " orig=${orig?.javaClass?.simpleName?.take(18) ?: "-"}" +
                " 因=$why 糊码=${bLastMissCode.ifBlank { "-" }}").take(240)
            qsWhiteFreezeInfo = info
            val n = qsWhiteFreezeCnt.incrementAndGet()
            // dev-1240：白卡现场不再只留最后一次；保留最近 4 条不同样本，收起/展开后仍一直存着。
            val key = "${info.take(110)}"
            val oldList = qsWhiteFreezeHist.split(" || ").filter { it.isNotBlank() && it.take(110) != key }
            qsWhiteFreezeHist = (oldList + key).takeLast(4).joinToString(" || ")
            if (qsWhiteFreezeLogged.incrementAndGet() <= 12) traceKey("白帧 $info n=$n")
        }
    }

    /** §19.249：媒体卡 Glass Drawable 的绘制入口（在对象内部访问私有 Plan/draw/counters） */
    /** dev-1241：当前有效退场淡出比例——通知卡 mDrawableAlpha 最近 1.2s 内有值则取它与窗口/View 退场比例的最小值。 */
    private fun exitFadeNow(): Float {
        val now = SystemClock.uptimeMillis()
        var f = qsExitFadeAlpha
        if (notifFadeAt > 0L && now - notifFadeAt < 320L && notifFadeAlpha < 0.999f) {
            f = minOf(f, notifFadeAlpha)
        }
        return f.coerceIn(0f, 1f)
    }

    /** dev-1283 §19.439：详情卡展开期间主 QS 应整体让位：胶囊不画玻璃、不留原底，并停掉独立跨窗系统模糊区。 */
    private fun detailCoveringMainQs(): Boolean = runCatching {
        // dev-1296 §19.451：findDetailDecor 会缓存 lastDetailDecor，详情窗关闭后 DecorView 仍 attached，
        // hasVisibleDetailWindow() 持续误判为 true，导致主 QS 永远走让位路径、收起详情后透明卡/蓝滑块不恢复。
        // 改为只认真正存活的详情目标或仍在屏可见的详情玻璃层。
        if (hasLiveDetailTarget()) return@runCatching true
        qsDetailLayers.any { (h, l) ->
            l.isAttachedToWindow && l.isShown && l.visibility == View.VISIBLE && l.alpha > 0.01f &&
                h.isAttachedToWindow && h.isShown
        }
    }.getOrDefault(false)

    @Volatile private var detailQsParkAt = 0L
    @Volatile private var detailQsParkCnt = 0

    private fun parkMainQsForDetail(host: View?) {
        if (host != null) runCatching { parkBBlur(host) }
        val now = SystemClock.uptimeMillis()
        if (now - detailQsParkAt >= 120L) {
            detailQsParkAt = now
            detailQsParkCnt++
            runCatching { parkAllQsBBlur("详开") }
        }
    }

    internal fun drawMedia(
        host: View,
        canvas: Canvas,
        orig: Drawable,
        drawAlpha: Float = 1f
    ): Boolean {
        // dev-1379 §19.550：收纳 fling 最前置原生旁路，必须早于静块、计时、几何、B/AGSL/Qyin 与 park。
        if (storageRollNativeFastReject(host)) return false
        // dev-1377 §19.548：已 park 且滚动代次未变的收纳离屏块，在计时/GlassStyle/B 统计前直接交原 Drawable。
        if (storageQuietFastReject(host)) return false
        val t0 = System.nanoTime()
        val r = drawMediaImpl(host, canvas, orig, drawAlpha)
        val us = (System.nanoTime() - t0) / 1000L
        pdMediaN++
        pdMediaSumUs += us
        if (us > pdMediaMaxUs) pdMediaMaxUs = us
        return r
    }

    private fun drawMediaImpl(
        host: View,
        canvas: Canvas,
        orig: Drawable,
        drawAlpha: Float = 1f
    ): Boolean {
        // dev-1200 §19.354：主 QS 玻璃按有效可见子矩形绘制；横屏左界 B 之外直接交还原生背景兜底。
        // dev-1208 §19.362：过渡玻璃宿主（形变层/弹窗/QS 过渡/ghost）同详情口径整面绘制，不按主 QS 子矩形裁。
        val isDetail = isDetailGlassHost(host) || isTransitGlassHost(host)
        if (!isDetail && detailCoveringMainQs() && (
                isQsTileClassName(host.javaClass.name) || isSliderBarView(host) ||
                    qsTileTargets.any { it === host } || qsSliderTargets.any { it === host } || isQsTileNode(host))) {
            parkMainQsForDetail(host)
            return true
        }
        // dev-1331 §19.497：收纳 fling 中完全离屏的背景绘制不再进入 QS 扫描、GlassStyle、
        // plan/AGSL、白冻记录与重复 park；仍返回 false，由 MediaGlassDrawable 画系统原底并受原生裁剪。
        if (!isDetail && storageEarlyOutsideReject(host)) return false
        // dev-1276 §19.433：通知卡上划遮挡顶部 QS 时，主 QS 磁贴/滑块 getGlobalVisibleRect 会变空，
        // 原逻辑判「界裁」拒画并交原底，缓存下来后下划露出就变白/非玻璃。主 QS 控件不再因暂时被遮挡而拒画：
        // 改画整块本地区域，真实可见裁剪交给上游 Canvas/RenderNode；仅非主 QS 详情/媒体等仍按原门槛。
        val mainQsSoft = !isDetail && host.width > 0 && host.height > 0 && (
            isQsTileClassName(host.javaClass.name) || isSliderBarView(host) ||
                qsTileTargets.any { it === host } || qsSliderTargets.any { it === host } ||
                isQsTileNode(host))
        val clip = if (isDetail) {
            android.graphics.RectF(0f, 0f, host.width.toFloat(), host.height.toFloat())
        } else if (mainQsSoft && !isLandscapeGeometry(host)) {
            // dev-1281 §19.437：竖屏主 QS 始终整块绘制，随拉随显示；横屏不走近路，仍按横屏左界裁切。
            qsClipFullCnt++
            android.graphics.RectF(0f, 0f, host.width.toFloat(), host.height.toFloat())
        } else {
            moduleVisibleLocalRect(
                host, canvas, enforceLandBoundary = isMainQsBoundaryHost(host), minW = 4f, minH = 4f
            )
        }
        if (clip == null) {
            landBoundDrawReject.incrementAndGet()
            qsGlassDrawRejectCnt++
            noteQsWhiteFreeze(host, orig, drawAlpha, "界裁")
            parkBBlur(host)
            return false
        }
        val full = clip.left <= 0.5f && clip.top <= 0.5f &&
            clip.right >= host.width - 0.5f && clip.bottom >= host.height - 0.5f
        // dev-1260 §19.417：可见且整窗未在收起的 QS 磁贴不再被残留 qsExitFadeAlpha=0 判成透明画空；
        // 只按整窗收起（窗a/窗移/收a/收移）或真实退场 alpha 淡出，避免紧凑态主 QS 容器 alpha=0 污染全局值。
        // dev-1282 §19.438：主 QS 磁贴/滑块不再叠乘自定义 qsExitFadeAlpha/glassEffectiveFade，
        // 否则淡入淡出曲线与通知卡（系统 View/RenderNode alpha）不一致；统一只由 RenderNode alpha 淡入淡出。
        val mainQsHost = !isDetail && (
            isQsTileClassName(host.javaClass.name) || isSliderBarView(host) ||
                qsTileTargets.any { it === host } || qsSliderTargets.any { it === host } || isQsTileNode(host))
        val hostFade = if (!isDetail && !mainQsHost) glassEffectiveFade(host) else 1f
        val effAlpha = (drawAlpha.coerceIn(0f, 1f) * hostFade).coerceIn(0f, 1f)
        // dev-1243 §19.400：主 QS 退到极低 alpha 时不回退原底（原底是系统白/透明 Ripple），直接画空避免退场闪白。
        if (!isDetail && effAlpha <= 0.006f) {
            parkBBlur(host)
            return true
        }
        val drawn = if (full) drawMediaInner(host, canvas, orig, effAlpha) else try {
            canvas.save()
            canvas.clipRect(clip)
            drawMediaInner(host, canvas, orig, effAlpha)
        } finally {
            runCatching { canvas.restore() }
        }
        // dev-1202：drawMedia 最终未画玻璃（走原底/快照兜底外）时确保本 host 的旧 B 模糊区已注销。
        if (!drawn) {
            // dev-1331 §19.497：收纳空裁剪是高频几何拒绝，getGlobalVisibleRect 已为空，
            // 不再进入白冻父链诊断；只做去重 park，原底仍由外层 Drawable 正常绘制。
            val emptySv = if (bLastMissCode == "收空") storageScrollViewOf(host) else null
            if (emptySv != null) {
                storageDrawSkipCnt.incrementAndGet()
                val nowEmpty = SystemClock.uptimeMillis()
                noteStorageOrigFallback(
                    host,
                    emptySv,
                    storageViewportRectCached(emptySv, nowEmpty),
                    nowEmpty,
                    "精空"
                )
            }
            if (emptySv == null) noteQsWhiteFreeze(host, orig, drawAlpha, "未画")
            parkBBlur(host)
        }
        return drawn
    }

    private fun drawMediaInner(
        host: View,
        canvas: Canvas,
        orig: Drawable,
        drawAlpha: Float = 1f
    ): Boolean {
        val ctx = host.context ?: return false
        val detailGlass = isDetailGlassHost(host)
        // dev-1208 §19.362：过渡玻璃宿主（形变层/系统弹窗/QS 过渡/ghost）共用同一套玻璃绘制与 GlassStyle 设置。
        val transitGlass = isTransitGlassHost(host)
        val specialGlass = detailGlass || transitGlass
        val glassEnabled = runCatching { GlassStyle.enabled(ctx) }.getOrDefault(false)
        val lensOn = runCatching { GlassStyle.lensOn(ctx) }.getOrDefault(false)
        val classic = runCatching { GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        val wallOn = runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false)
        val stripOn = runCatching { GlassStyle.lowLatencyStripEnabled(ctx) }.getOrDefault(false)
        val shadeOn = enabled(ctx)
        val editOwned = qsEditMode && addPanelSaved.containsKey(host)
        val alpha = drawAlpha.coerceIn(0f, 1f)
        if (alpha < 0.004f) return false
        // dev-1194 §19.348：目标 B 覆盖主 QS 磁贴、系统媒体卡、详情；磨砂模糊中心不再要求 lensOn，
        // lensOn 只控上层 AGSL 折射与 edgeOnly 边缘。非磨砂（透明/纹理）仍走整面 AGSL（需 lensOn）。
        val targetB = isQsFrostedHost(host) || mediaWraps[host] != null || transitGlass ||
            (EDIT_PAGE_UNIFIED_MAT_TEST && isAddPanelFlatHost(host))
        val frostedB = targetB && glassEnabled
        if (brightnessDragging && host !== brightnessDragSlider) {
            parkBBlur(host)
            return false
        }
        val on = (shadeOn || editOwned) && !classic && (lensOn || frostedB)
        if (!on) {
            if (detailGlass) {
                recordDetailGlass(
                    "gate",
                    "shade=${if (shadeOn) 1 else 0} frost=${if (glassEnabled) 1 else 0} " +
                        "lens=${if (lensOn) 1 else 0} wall=${if (wallOn) 1 else 0} " +
                        "strip=${if (stripOn) 1 else 0} classic=${if (classic) 1 else 0}"
                )
            }
            noteQsGlassReject(host, "gate shade=$shadeOn lens=$lensOn classic=$classic")
            return false
        }
        val w = host.width
        val h = host.height
        if (w < 80 || h < 40) {
            if (detailGlass) recordDetailGlass("size", "${w}x$h")
            noteQsGlassReject(host, "size ${w}x${h}")
            return false
        }
        if (!specialGlass && (!host.isShown || !parentVisible(host))) {
            if (transitGlass) noteTransitDraw(host, false, "hidden")
            noteQsGlassReject(host, "hidden")
            return false
        }

        val r = mediaRadius(host, w, h)
        val tintRaw = runCatching { GlassStyle.liveTint(ctx) }.getOrDefault(0)
        val dHost = detailHostOf(host)
        val bZone = when {
            specialGlass || qsDetailTargets.any { it === dHost } || detailLayerHost.containsKey(host) -> "详"
            mediaWraps[host] != null -> "媒"
            else -> "磁"
        }
        // dev-1270 §19.427：主 QS 磁贴/滑块在浅色壁纸下玻璃被洗白；把模块设定色的 alpha 提高 1.35 倍让设定色更明显，
        // 仅影响主 QS 目标 B 中心模糊着色，不动通知卡/媒体卡/详情与 AGSL 边缘带。
        // dev-1324 §19.483：宿主大胶囊行虽落在 QS 磁贴包装路径里，但不是 QS 磁贴，不做 1.35 倍深色提浓；
        // 否则 tint 从 0x66 提到 0x8b，整行发灰发暗。
        val tint = if ((bZone == "磁" || bZone == "滑") && !isBigCapsuleRowHost(host)) {
            val a0 = android.graphics.Color.alpha(tintRaw)
            val a1 = (a0 * 1.35f).toInt().coerceIn(0, 210)
            (a1 shl 24) or (tintRaw and 0x00FFFFFF)
        } else tintRaw
        val pauseQsAgsl = pauseTopQsAgsl(
            host,
            if (qsSliderTargets.any { it === host }) "滑" else "磁"
        )
        if (pauseQsAgsl && !frostedB) {
            // 非磨砂档没有 B 中心可保留；本次对照不画整面 AGSL/Qyin，交系统原底，避免透明空洞。
            bAdd("$bZone.停折原底")
            return false
        }
        // dev-1224 §19.378 路线A：撤销 dev-1205/1206 主 QS「窗a/收a/窗移/收移」撤画口径。
        // 收起/展开动画期继续画玻璃，alpha 由系统 RenderNode/Surface 乘算淡出；系统模糊仅在窗口 Surface 转场
        // （lastPanelSurfAlpha<0.5，见 drawBNativeBlurCenter 的「窗收」分支）时停，不再提前交原底白。

        // dev-1391 §19.562：编辑页全部 QS 磁贴（上部已添加/媒体卡 + 底部候选）统一平涂：
        // 宿主 alpha × solidTint alpha 圆角底 + Qyin 主光/背光合成一次绘制；无系统 B 模糊/无 AGSL 折射，
        // 滚动/fling 同样走这里（不切原底直通、不暂停 Qyin）。
        if (EDIT_PAGE_FLAT_UNIFIED && isEditPageFlatHost(host)) {
            bLastMissCode = ""
            parkBBlur(host)
            val coatOk = drawAddPanelFlatAuto(host, canvas, r, alpha)
            noteAddPanelFlat(host, edit = false, agsl = coatOk)
            bAdd(if (coatOk) "$bZone.平光" else "$bZone.平色")
            mediaPainted.incrementAndGet()
            return true
        }
        // dev-1366 §19.537：QS 添加/收纳面板（tile_edit_scroll_view）内磁贴停用原 AGSL 全链。
        // dev-1368 §19.539：按用户确认改为「停系统 B 模糊，改整面 AGSL + 模块纯色底（Qyin 光感保留）」；
        // AGSL 的 content 输入是 solidTint 纯色小图，不读壁纸/条带快照；失败退回纯色圆角填充。
        if (!EDIT_PAGE_FLAT_UNIFIED && !EDIT_PAGE_UNIFIED_MAT_TEST && isAddPanelFlatHost(host)) {
            // dev-1372 §19.543 对照：滚动/fling 中原底直通——不 park B 模糊、不画纯色/光感，
            // 直接交系统原绘制（此前已 park 的模糊区保持停用态，不会在此帧复活）。
            if (isAddPanelScrolling(host)) {
                noteAddPanelRollBare(host)
                bAdd("$bZone.平滚直")
                return false
            }
            bLastMissCode = ""
            parkBBlur(host)
            // dev-1371 §19.542：停稳后模块纯色圆角底 + Qyin 光感（整面 AGSL 停用）。
            val coatOk = drawAddPanelFlatAuto(host, canvas, r, alpha)
            noteAddPanelFlat(host, edit = false, agsl = coatOk)
            bAdd(if (coatOk) "$bZone.平光" else "$bZone.平色")
            mediaPainted.incrementAndGet()
            return true
        }
        if (frostedB) {
            // B 主路：系统实时模糊中心（不依赖快照 plan 是否存在，壁纸模式 plan=null 也能画磨砂中心）。
            var centerMode = "B糊"
            bLastMissCode = ""
            var centerOk = drawBNativeBlurCenter(
                host, canvas, r, tint, alpha,
                minW = 4, minH = 4, checkShown = !specialGlass, zone = bZone
            )
            if (!centerOk) {
                // dev-1204 §19.358：除模糊引擎自身 create/param/cool 失败外，淡出/不可见/收起/界裁/尺寸等
                // 一律不补快照磨砂、不画空心边缘与整面 AGSL，直接返回 false 交原底随 View alpha 同步淡出。
                if (!bMissAllowsSnapshot(bLastMissCode)) {
                    mainQsBRejectNoAgslCnt.incrementAndGet()
                    bBlurFallbackCnt++
                    bAdd("$bZone.noAgsl")
                    if (EDIT_PAGE_UNIFIED_MAT_TEST && isAddPanelFlatHost(host)) editMatFailCnt.incrementAndGet()
                    noteQsGlassReject(host, "bstop $bLastMissCode")
                    bSyncPark(host, "bstop:$bLastMissCode")
                    return false
                }
                bBlurFallbackCnt++
                // 回退 1：旧快照模糊中心 + 染色（可选边缘），drawFrostedFace 返回 true 即中心已成立，不再叠整面。
                val plan = buildPlan(host, w, h, r, 0, 0, false, alpha)
                if (plan != null && drawFrostedFace(host, canvas, plan, drawRim = lensOn && !pauseQsAgsl)) {
                    centerOk = true
                    centerMode = "快心"
                    qsFrostedFallbackCnt.incrementAndGet()
                    bAdd("$bZone.snap")
                }
            } else if (lensOn && !classic && !pauseQsAgsl) {
                // dev-1235 §19.391：系统模糊与 AGSL 玻璃折射是一套组件，同进同退。
                // 中心已画后必须确认边缘带（或整面 AGSL）真的画成；画不成则撤掉 B 模糊并交原底，
                // 绝不允许只留系统模糊、玻璃折射单独消失。
                var rimOk = false
                var rimHow = "none"
                if (GlassGpu.available() && canvas.isHardwareAccelerated) {
                    val plan = buildPlan(host, w, h, r, 0, 0, false, alpha)
                    if (plan != null && draw(host, canvas, plan, edgeOnly = true)) {
                        rimOk = true
                        rimHow = "边"
                        drawQyinCoat(host, canvas, plan)
                    } else if (plan != null && draw(host, canvas, plan, edgeOnly = false)) {
                        rimOk = true
                        rimHow = "整"
                    } else {
                        rimHow = if (plan == null) "无帧" else "绘败"
                    }
                } else {
                    rimHow = "无GPU"
                }
                bRimInfo = "${host.javaClass.simpleName}:$rimHow".take(96)
                if (rimOk) {
                    bAdd("$bZone.rim$rimHow")
                    if (rimHow == "整") {
                        centerMode = "全玻"
                        qsFrostedFallbackCnt.incrementAndGet()
                    }
                } else if (bZone == "磁" || bZone == "滑") {
                    // dev-1282 §19.438：用户要求模糊与折射必须在一起；主 QS/滑块边缘带失败时整套撤掉 B 中心，
                    // 不再留“只有模糊没有折射”的半套状态。
                    qsRimDegradedCnt++
                    parkBBlur(host)
                    bSyncPark(host, "缘失:$rimHow")
                    noteQsGlassReject(host, "缘失 $rimHow")
                    return false
                } else {
                    qsRimDegradedCnt++
                    centerMode = "B中"
                    bAdd("$bZone.缘退留中")
                    bRimInfo = "${host.javaClass.simpleName}:留中退缘($rimHow)".take(96)
                }
            }
            // 回退 2：原生与快照中心都失败，但透镜可用时回退整面 AGSL；再不行返回 false 交 orig/详情兜底色。
            if (!centerOk && !pauseQsAgsl && lensOn && GlassGpu.available() && canvas.isHardwareAccelerated) {
                val plan = buildPlan(host, w, h, r, 0, 0, false, alpha)
                if (plan != null && draw(host, canvas, plan, edgeOnly = false)) {
                    centerOk = true
                    centerMode = "全玻"
                    qsFrostedFallbackCnt.incrementAndGet()
                    bAdd("$bZone.full")
                }
            }
            if (centerOk) {
                lastMode = centerMode
                noteEditSessionGlass(host, centerMode)
                mediaPainted.incrementAndGet()
                if (qsDetailTargets.any { it === dHost }) qsDetailDrawnCnt++
                if (detailGlass) recordDetailGlass("ok", "$centerMode ${w}x${h} a=$alpha")
                if (transitGlass) noteTransitDraw(host, true, centerMode)
                return true
            }
            mediaFallback.incrementAndGet()
            bAdd("$bZone.fail")
            if (EDIT_PAGE_UNIFIED_MAT_TEST && isAddPanelFlatHost(host)) editMatFailCnt.incrementAndGet()
            if (qsDetailTargets.any { it === dHost }) qsDetailDrawFailCnt++
            if (detailGlass) recordDetailGlass("draw")
            if (transitGlass) noteTransitDraw(host, false, "B末${bLastMissCode.ifBlank { "-" }}")
            noteQsGlassReject(host, "drawB")
            return false
        }

        // 非磨砂（透明/纹理）：原整面 AGSL 路径。
        if (!GlassGpu.available()) {
            mediaFallback.incrementAndGet()
            if (detailGlass) recordDetailGlass("gpu")
            noteQsGlassReject(host, "gpu")
            return false
        }
        val plan = buildPlan(host, w, h, r, 0, 0, false, alpha)
        if (plan == null) {
            if (detailGlass) recordDetailGlass("frame", "wall=${if (wallOn) 1 else 0} strip=${if (stripOn) 1 else 0}")
            noteQsGlassReject(host, "plan wall=$wallOn strip=$stripOn")
            return false
        }
        val ok = draw(host, canvas, plan, edgeOnly = false)
        if (ok) {
            mediaPainted.incrementAndGet()
            if (qsDetailTargets.any { it === dHost }) qsDetailDrawnCnt++
            if (detailGlass) {
                recordDetailGlass("ok", "整玻 ${w}x${h} tint=#${"%08X".format(plan.tint)}")
            }
            if (transitGlass) noteTransitDraw(host, true, "整玻")
        } else {
            mediaFallback.incrementAndGet()
            if (qsDetailTargets.any { it === dHost }) qsDetailDrawFailCnt++
            if (detailGlass) recordDetailGlass("draw")
            if (transitGlass) noteTransitDraw(host, false, "draw")
            noteQsGlassReject(host, "draw")
        }
        return ok
    }

    /**
     * dev-1192：编辑页磨砂档上层只画四周边缘带（edgeOnly=true）+ Qyin 光感，
     * 与通知卡 afterOnDraw「原生模糊中心在下 + 边缘带 + 光感」同源；不铺 drawFrostedFace 模糊快照中心。
     */
    private fun drawEditFrostedRim(host: View, canvas: Canvas, alpha: Float = 1f): Boolean {
        val ctx = host.context ?: return false
        val a = alpha.coerceIn(0f, 1f)
        if (a < 0.004f) { editRimMark("a"); return false }
        // dev-1376 §19.547：收纳/编辑面板期间保留外层 B 模糊，仅跳过编辑组合层 AGSL 边带与 Qyin。
        if (pauseTopQsAgsl(host, "编")) return true
        if (!host.isShown || !parentVisible(host)) { editRimMark("show"); return false }
        val lensOn = runCatching { GlassStyle.lensOn(ctx) }.getOrDefault(false)
        val classic = runCatching { GlassStyle.classicGlass(ctx) }.getOrDefault(false)
        if (!lensOn || classic || !GlassGpu.available()) { editRimMark("lens"); return false }
        val w = host.width
        val h = host.height
        if (w < 80 || h < 40) { editRimMark("size"); return false }
        val r = mediaRadius(host, w, h)
        val plan = buildPlan(host, w, h, r, 0, 0, false, a) ?: run { editRimMark("plan"); return false }
        if (!draw(host, canvas, plan, edgeOnly = true)) { editRimMark("draw"); return false }
        editRimOkCnt.incrementAndGet()
        drawQyinCoat(host, canvas, plan)
        return true
    }

    private fun noteQsGlassReject(host: View, reason: String) {
        val isQs = qsTileTargets.any { it === host } || isQsTileClassName(host.javaClass.name) ||
            isQsFrostedHost(host)
        if (!isQs) return
        qsGlassDrawRejectCnt++
        if (qsGlassDrawRejectCnt <= 16 || qsGlassDrawRejectCnt % 32 == 0) {
            qsGlassDrawFailAt = SystemClock.uptimeMillis()
            qsGlassDrawFailReason = "${host.javaClass.simpleName} $reason ${host.width}x${host.height}".take(96)
        }
    }

    /** dev-1118 §19.271：普通 QS 磁贴 + 蓝牙/无线详情卡片在磨砂档共用「模糊中心+染色+四边折射」 */
    private fun isQsFrostedHost(host: View): Boolean =
        qsTileTargets.any { it === host } || qsDetailTargets.any { it === host } ||
            detailLayerHost.containsKey(host)

    /** dev-1323 §19.482：宿主大胶囊行只由自己的 GlassPillDrawable 画玻璃，不走 QS 磁贴/媒体卡 B 模糊路径 */
    private fun isBigCapsuleRowHost(v: View?): Boolean {
        if (v == null) return false
        return when (v.javaClass.simpleName) {
            "HostBigMusicRow", "HostBigMessageRow", "HostBigCapsule",
            "CallCapsuleRow", "DownloadCapsuleRow" -> true
            else -> false
        }
    }

    /** dev-1088：媒体卡玻璃底层子 View（只画整面 AGSL 玻璃，不拦触摸、不画内容） */
    private class MediaGlassLayerView(context: Context) : View(context) {
        var drewOnce = false
        var diagDrawCount = 0L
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
            diagDrawCount++
            val drawn = ShadeGlassSkin.drawMedia(this, canvas, fallback)
            ShadeGlassSkin.recordDetailLayerEvent(this, "绘", drawn, countFrame = true)
            if (drawn) {
                val dh = ShadeGlassSkin.detailLayerHost[this]
                if (dh != null) ShadeGlassSkin.clearAncBackingAfterGlass(dh)
            }
            if (!drawn) {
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
        // dev-1208 §19.362：详情 AGSL 失败兜底改读 GlassStyle 共用设置（不再固定 #74D9A9E3）。
        detailFallbackPaint.color = transitTintColor(layer.context)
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
        @Volatile var candidateRef: View? = null,
        /** dev-1232 §19.388：过渡/形变宿主在玻璃下面垫一层 1169 口径的半透明 tint，玻璃透明帧也不会露系统白底。 */
        @Volatile var underlayTint: Int = 0
    ) : Drawable(), SceneAlphaScalable {
        @Volatile private var ownAlpha: Int = 255
        @Volatile private var sceneAlphaScale: Float = 1f

        override fun setSceneAlphaScale(scale: Float) {
            val s = scale.coerceIn(0f, 1f)
            if (kotlin.math.abs(sceneAlphaScale - s) < 0.0005f) return
            sceneAlphaScale = s
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            // dev-1364 §19.535：自家注入窗的行本不该被任何链路包成 MediaGlassDrawable（dev-1363 只读诊断
            // 证实有 1439 次误包绘制）。万一有漏网实例：记一笔并当场还原原底（GlassPillDrawable），
            // 本帧直接按原底画，绝不走 QS/媒体玻璃 B 路径顶掉整颗 GP。
            if (ShadeGlassSkin.isOwnCapsuleWindowView(host)) {
                ShadeGlassSkin.noteOwnMediaPath(host, orig)
                ShadeGlassSkin.releaseOwnQsWrap(host, "绘")
                drawOrigOnly(canvas)
                return
            }
            // dev-1102：轮播页滚动时由本 Drawable 按自身屏幕坐标自绘玻璃，跟着页面一起滑动；
            // 根钩子只在该页没有在屏玻璃包装背景时才兜底画整面（hasLiveMediaWrap=false），不会叠两层。
            val c = candidateRef
            if (c != null && ShadeGlassSkin.lastHookPainted === c && !host.isAttachedToWindow) return
            val tint = underlayTint
            if (tint != 0) drawUnderlay(canvas, tint)
            // dev-1194：把自身 Drawable alpha 传进玻璃绘制；不在 Canvas 外再叠乘一次，避免 alpha 平方。
            // dev-1324 §19.483：再乘宿主大胶囊行的背景分层系数（横屏 B：30/70）。
            if (ShadeGlassSkin.drawMedia(host, canvas, orig, ownAlpha / 255f * sceneAlphaScale)) return
            // dev-1232：过渡宿主有 tint 垫底时，未画成玻璃也不回退白色原底（否则仍露白卡）。
            if (tint != 0) return
            drawOrigOnly(canvas)
        }

        private fun drawUnderlay(canvas: Canvas, tint: Int) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            runCatching {
                val r = ShadeGlassSkin.defaultCardRadius(host, b.width(), b.height())
                val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                p.color = tint
                canvas.drawRoundRect(
                    b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), r, r, p
                )
            }
        }

        fun drawOrigOnly(canvas: Canvas) {
            val b = bounds
            runCatching { orig.setBounds(b.left, b.top, b.right, b.bottom) }
            orig.draw(canvas)
        }

        override fun getOutline(outline: Outline) {
            val b = bounds
            // dev-1315 §19.472：横屏媒体卡（被包装的媒体背景 View）直接给胶囊轮廓，
            // 避免系统原 outline 的 8dp 小圆角把背景/子内容裁成方形观感。
            if (b.width() > 0 && b.height() > 0 && ShadeGlassSkin.isLandscapeMediaCapsuleHost(host)) {
                runCatching {
                    val short = minOf(b.width(), b.height())
                    val r = if (GlassStyle.capsuleSquare(host.context)) {
                        minOf(8f * host.resources.displayMetrics.density, short * 0.5f)
                    } else short * 0.5f
                    outline.setRoundRect(b, r)
                }
                return
            }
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
            val a = alpha.coerceIn(0, 255)
            ownAlpha = a
            orig.alpha = a
        }

        override fun getAlpha(): Int = ownAlpha

        override fun getOpacity(): Int =
            runCatching { orig.opacity }.getOrDefault(android.graphics.PixelFormat.TRANSLUCENT)

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            orig.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getColorFilter(): android.graphics.ColorFilter? = null

        override fun getPadding(padding: android.graphics.Rect): Boolean = orig.getPadding(padding)
    }

    /**
     * dev-1192：编辑页组合背景——frosted=true 时先画系统 BackgroundBlurDrawable 磨砂底，
     * 再画 edgeOnly=true AGSL 边缘带 + Qyin 光感；frosted=false（透明/纹理）时 blur 为 null，直接画整面 AGSL。
     * 退出编辑时统一拆下并恢复编辑前原背景。
     */
    private class EditAgslOverBlurDrawable(
        val blur: Drawable?,
        val glass: MediaGlassDrawable,
        val frosted: Boolean = true
    ) : Drawable() {
        @Volatile
        var forceHidden: Boolean = false

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            val bl = blur
            if (bl != null && bl.bounds != bounds) bl.bounds = bounds
            glass.bounds = bounds
        }

        override fun draw(canvas: Canvas) {
            val addPanelFlat = ShadeGlassSkin.isEditPageFlatHost(glass.host)
            if (!addPanelFlat) ShadeGlassSkin.probeEditBoundaryCross(glass.host, canvas)
            // dev-1201 §19.355：收起/退出态磨砂与 AGSL 一起停，立即画原底并异步回迁残留组合层。
            val withdraw = ShadeGlassSkin.editCompositeWithdrawReason(glass.host)
            if (withdraw != null) {
                ShadeGlassSkin.editWithdrawSyncCnt.incrementAndGet()
                ShadeGlassSkin.editWithdrawLast = "$withdraw ${glass.host.width}x${glass.host.height}"
                ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
                glass.drawOrigOnly(canvas)
                ShadeGlassSkin.scheduleResidualEditRelease()
                return
            }
            if (forceHidden) {
                ShadeGlassSkin.editForceHiddenCnt.incrementAndGet()
                ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
                // dev-1206 §19.360：蒙遮磁贴改画系统原底（随画布裁剪/覆盖板/祖先 alpha 自然消隐），不再留透明洞。
                glass.drawOrigOnly(canvas)
                return
            }
            // dev-1372 §19.543 对照：添加面板滚动/fling 中组合层也原底直通（停稳后再走纯色+光感）。
            if (addPanelFlat && ShadeGlassSkin.isAddPanelScrolling(glass.host)) {
                ShadeGlassSkin.noteAddPanelRollBare(glass.host)
                ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
                glass.drawOrigOnly(canvas)
                return
            }
            // dev-1201 §19.355：AGSL 折射/光感只看普通可见区（不扣覆盖板），不在边缘把折射一并裁掉。
            val clip = ShadeGlassSkin.moduleVisibleLocalRect(
                glass.host, canvas, enforceLandBoundary = false, minW = 8f, minH = 8f
            )
            if (clip == null) {
                ShadeGlassSkin.editBoundEmptyCnt.incrementAndGet()
                ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
                glass.drawOrigOnly(canvas)
                return
            }
            val full = clip.left <= 0.5f && clip.top <= 0.5f &&
                clip.right >= glass.host.width - 0.5f && clip.bottom >= glass.host.height - 0.5f
            if (!full) ShadeGlassSkin.editBoundClipCnt.incrementAndGet()

            // 1) 跨窗口系统模糊仍严格按含覆盖板的模糊矩形 setBounds + clipRect，绝不越过模糊界线。
            var blurDrawn = false
            var blurSubRect = false
            if (addPanelFlat) {
                // dev-1368 §19.539：添加/收纳面板磁贴停系统 B 模糊（由整面 AGSL 纯色底接管），
                // 把编辑组合层里原有的 BackgroundBlurDrawable 停掉，不再每帧 setBounds/draw。
                ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
            } else if (frosted && blur != null) {
                val bClip = ShadeGlassSkin.editVisibleLocalRect(glass.host, canvas)
                val blurA = glass.alpha.coerceIn(0, 255)
                if (bClip != null && blurA > 0) {
                    blurSubRect = clip.left < bClip.left - 0.5f || clip.top < bClip.top - 0.5f ||
                        clip.right > bClip.right + 0.5f || clip.bottom > bClip.bottom + 0.5f
                    if (blurSubRect) ShadeGlassSkin.editBlurCoverOnlyCnt.incrementAndGet()
                    blurDrawn = try {
                        // dev-1202：正常画模糊前恢复 visible 与有效 alpha（先前 park/mask 停用的在此复活）。
                        val blurWasInvisible = !blur.isVisible
                        blur.setVisible(true, false)
                        blur.alpha = blurA
                        val blL = kotlin.math.floor(bClip.left).toInt()
                        val blT = kotlin.math.floor(bClip.top).toInt()
                        val blR = kotlin.math.ceil(bClip.right).toInt()
                        val blB = kotlin.math.ceil(bClip.bottom).toInt()
                        val ob = blur.bounds
                        if (ob.left != blL || ob.top != blT || ob.right != blR || ob.bottom != blB) {
                            blur.setBounds(blL, blT, blR, blB)
                        }
                        if (blurWasInvisible) ShadeGlassSkin.rebuildBlurPath(blur)
                        canvas.save()
                        canvas.clipRect(bClip)
                        blur.draw(canvas)
                        true
                    } catch (t: Throwable) {
                        false
                    } finally {
                        runCatching { canvas.restore() }
                    }
                    if (!blurDrawn) ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
                } else {
                    // 模糊矩形被覆盖带完全吃掉或 alpha 为 0：注销模糊区，AGSL 仍按普通可见区继续折射。
                    blurSubRect = true
                    ShadeGlassSkin.editBlurCoverOnlyCnt.incrementAndGet()
                    ShadeGlassSkin.parkBlurDrawable(blur, edit = true)
                }
            }

            // 2) AGSL 边缘折射 + Qyin 光感 / 非磨砂整面玻璃：用不扣覆盖板的 clip 画，不被模糊裁切带截断。
            canvas.save()
            try {
                canvas.clipRect(clip)
                if (addPanelFlat) {
                    // dev-1368 §19.539：添加/收纳面板磁贴不再画系统模糊，改整面 AGSL + 模块纯色底
                    // （Qyin 光感保留，参数/着色器沿用主 QS 同一 GlassGpu）；无 GPU/绘制失败退回纯色圆角填充。
                    val rAp = ShadeGlassSkin.addPanelFlatRadius(glass.host)
                    val aAp = glass.alpha / 255f
                    // dev-1371 §19.542：模块纯色圆角底 + Qyin 光感（滚动/停稳一致，整面 AGSL 停用）。
                    val coatOk = ShadeGlassSkin.drawAddPanelFlatAuto(glass.host, canvas, rAp, aAp)
                    ShadeGlassSkin.noteAddPanelFlat(glass.host, edit = true, agsl = coatOk)
                } else if (frosted) {
                    if (blurDrawn || blur != null) {
                        if (blurSubRect) ShadeGlassSkin.editAgslContinueCnt.incrementAndGet()
                        ShadeGlassSkin.drawEditFrostedRim(glass.host, canvas, glass.alpha / 255f)
                    } else {
                        glass.draw(canvas)
                    }
                } else {
                    glass.draw(canvas)
                }
            } finally {
                runCatching { canvas.restore() }
            }
        }

        override fun setAlpha(alpha: Int) {
            blur?.alpha = alpha
            glass.alpha = alpha
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getAlpha(): Int = glass.alpha

        override fun setColorFilter(colorFilter: ColorFilter?) {
            blur?.colorFilter = colorFilter
            glass.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getColorFilter(): ColorFilter? = null

        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

        override fun getOutline(outline: Outline) {
            glass.getOutline(outline)
        }

        override fun getPadding(padding: android.graphics.Rect): Boolean {
            val g = glass.getPadding(padding)
            val b = blur?.getPadding(padding) == true
            return g || b
        }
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
        // dev-1298 §19.453：宿主注入的大胶囊行（音乐/消息/通话/下载）本身就是胶囊形，
        // 系统 Outline/圆角字段在横屏下会给出 22px 左右的小圆角，AGSL/模糊按 22px 画出来就是方形。
        // 这些行统一按短边一半（高度一半）画胶囊圆角。
        // dev-1305 §19.461：拆成显式分支。dev-1304 的复合条件在打包产物里被编译成相反结果：
        // 方=false 反而走 fClipRadius(22.3)，方=true 才返回短边一半，导致诊断 方=false 仍 r=22.3。
        val cls = view.javaClass.simpleName
        val half = minOf(w, h) * 0.5f
        val isBigRow = cls == "HostBigMusicRow" || cls == "HostBigMessageRow" ||
            cls == "HostBigCapsule" || cls == "CallCapsuleRow" || cls == "DownloadCapsuleRow"
        if (isBigRow) {
            // dev-1346 §19.517：横竖屏统一按「大胶囊形状」设置：圆形=短边一半，方形=8dp。
            if (!GlassStyle.capsuleSquare(view.context)) return half
            val d = view.resources.displayMetrics.density
            return minOf(8f * d, half)
        }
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