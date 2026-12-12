package com.example.dynamicislandxposed

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

enum class InboxPanelPurpose { SMALL, BIG }

/**
 * 点花朵后弹出的收纳面板。
 *
 * 第一层：应用（应用名 ×N ｜ 最后一条）→ 轻点进第二层，左右滑删除整个应用。
 * 第二层：联系人（首字头像 + 时间 + 最后一条 ×N）→ 轻点跳应用并清空该人，左右滑只删除。
 *
 * 窗口做成「屏幕宽、内容居中」：这样每枚胶囊左右划时能像播放胶囊一样整条滑出屏幕再消失，
 * 而不会被窗口边界裁掉。面板已经显示时用 [present] 原地换内容，不重建窗口。
 */
class InboxPanelView(
    private val context: Context,
    private val systemWindow: Boolean = false,
    private val purpose: InboxPanelPurpose = InboxPanelPurpose.SMALL
) {

    private val bigMode = purpose == InboxPanelPurpose.BIG

    private companion object {
        const val KIND_APP = 0
        const val KIND_CONTACT = 1
        const val KIND_BIG = 2
        const val APP_BG = "#F2121A27"
        // 只装一个联系人的应用行（点一下直达聊天）：底色在 APP_BG 基础上压暗 10%
        const val APP_BG_DARK = "#F2101723"
        const val APP_STROKE = "#405AC8FA"
        const val APP_STRIP = "#FF5AC8FA"
        const val CONTACT_BG = "#F2221622"
        const val CONTACT_STROKE = "#40FF9FB0"
        const val CONTACT_STRIP = "#FFFF7A8C"
        const val CAPSULE_H = CapsuleSwipe.ROW_H_DP
        const val GAP = CapsuleSwipe.ROW_GAP_DP
        /** 撤回胶囊固定在列表第 6 个槽位（大概屏幕正中），清了几条都不挪 */
        const val UNDO_SLOT = 6
        // 和播放胶囊同一套上划口径：跟手拖动、回弹、只有净上滑过 110dp×0.4 才消失
        const val VERTICAL_FADE_DP = CapsuleSwipe.VERTICAL_FADE_DP
        const val UP_DISMISS_RATIO = CapsuleSwipe.UP_DISMISS_RATIO
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    /** 收纳条拖动时面板窗口的起始 y 与回弹动画 */
    private var panelDragStartY = 0
    /** 被大胶囊整组拖动时的起始 y；独立于自己的手势拖动 */
    private var groupDragStartY = 0
    private var groupDragActive = false
    private var panelAnimator: android.animation.ValueAnimator? = null
    /** 撤回胶囊专用：原地淡入/淡出，不做右出、也不做左入 */
    private var undoFadeAnimator: android.animation.ValueAnimator? = null
    private var enterAnimator: android.animation.ValueAnimator? = null
    private var contentAnimator: android.animation.ValueAnimator? = null
    private var hideAnimator: android.animation.ValueAnimator? = null
    /** 当前列展示的是哪一层：应用层 / 联系人层。刷新时同层走原地更新，不重建列 */
    private var columnLayer = ""
    /** 与已建行一一对应的 key，用来在刷新时按同一个应用/同一个联系人复用旧行 */
    private var appRowKeys = mutableListOf<String>()
    private var contactRowKeys = mutableListOf<String>()

    /** 整列小胶囊「从上到下依次左入 / 依次右出」的时间轴 */
    private var groupAnimator: android.animation.ValueAnimator? = null
    private var root: SwipeFrame? = null
    private var column: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    /** 面板走 Dialog 承载时持有的真 Window（公开的 setBackgroundBlurRadius 挂在上面）；null = 退回 WM 悬浮窗 */
    private var dialog: Dialog? = null
    /** 本面板这一轮是否走系统真模糊：和大胶囊同一套判定口径，只决定行背景薄着色还是叠快照 */
    private var panelRealBlur = false
    /** 真模糊判定的拆项（磨砂/跨窗/探针），宿主回传诊断用 */
    private var blurWhy = ""
    /** 上一次下发的逐行轮廓签名：行集合/位置没变就不重复重挂窗背景 */
    private var outlineSig = ""
    /** 上一次下发的逐行模糊区域签名：行/窗在动时每帧对一次，位置没变就不碰 SurfaceControl */
    private var rowRegionSig = ""
    /** 逐行区域开关的缓存：onPreDraw 每帧都会跑，不能每帧读 SharedPreferences */
    private var rowRegionsOn = false
    private var autoHideRunnable: Runnable? = null
    /** 共享整组计时期间，面板自己不再挂 5 秒 autoHide */
    private var sharedTimer = false
    /**
     * 宿主进程专用的入场起点：App 侧 EntryQueue 的"还差多少毫秒"随 panelShow 带过来。
     * 宿主自己那份 EntryQueue 永远不会 start，读出来恒 0；这里用完即清，避免下次刷新复用旧值。
     */
    private var hostEntryLeadMs = 0L

    fun setHostEntryLead(ms: Long) {
        hostEntryLeadMs = ms.coerceAtLeast(0L)
    }
    private var hiding = false
    /** 诊断：当前内容层与上次写链路时的层，避免每刷新一次都记一行 */
    private var layerLabel = "面板"
    private var lastLoggedLayer = ""
    private var pausedByTouch = false
    /** 正在放碎纸动画：这期间不接受第二次清空 */
    private var shredding = false
    /** 碎纸期间面板窗被临时撑成满屏（碎片画在这扇窗里），收尾要还原几何 */
    private var shredWindowExpanded = false
    /**
     * 手势已越过清空阈值（下划 72dp）：从这一刻到碎纸接手，面板窗只跟手，
     * 换列 / 避让 / 回弹 / 松手补位全部让路，否则窗会先弹回面板顶再开始碎。
     */
    private var clearPending = false
    /** 碎片动画句柄：收尾 / 收起时统一 cancel，避免窗口摘了动画还在跑 */
    private val shredAnimators = mutableListOf<android.animation.ValueAnimator>()
    /** 碎纸收尾回调句柄：面板中途收起时一并取消，避免残留窗口被延后摘除 */
    private var shredFinishRunnable: Runnable? = null
    /**
     * 碎纸超时守护：收尾回调被打断/卡住时也要把窗几何还原、碎片清掉、shredding 归位。
     * 不归位的话 hide() 会永远被「碎纸中挡住收起」挡住，下一次 attach 还会多挂一扇窗。
     */
    private var shredGuard: Runnable? = null
    /** 首帧交接兜底回调句柄 */
    private var shredHandOffRunnable: Runnable? = null
    /** 单行碎纸：正在碎的那一行 + 画在窗里的碎片 View（收尾只摘这些，不能动整列） */
    private var shredTargetRow: View? = null
    private val shredPieces = mutableListOf<View>()
    /** 当前是不是撤回胶囊行：位置按固定槽位算，底边高度不能拿整扇窗算 */
    private var undoMode = false
    /** 碎纸期间攒下的让位回调：碎完再统一放行，避免窗口被拉走 */
    private val pendingYieldOnEnd = mutableListOf<() -> Unit>()
    /**
     * 撤回胶囊在屏期间的保护截止时间。
     * 整组倒计时（音乐那边的、宿主中继的）到点会走 closeVisible 把面板一起收，
     * 会把 5 秒的撤回窗口随机截断——这段时间内除了用户主动关，一律不收。
     */
    private var undoGuardUntil = 0L
    /** 手指正按在某条胶囊上：这时新消息刷新会换掉整列，DOWN/UP 被拆成 CANCEL，点击就丢了 */
    private var touchActive = false
    /**
     * 宿主大胶囊正被手拖（SystemUI 里画的那扇窗自己接手势）。
     * 和 [touchActive] 分开：touchActive 会让 applyGroupDrag 直接返回（那是给小面板行内拖动用的），
     * 宿主这边恰恰要的就是整组联动，只能用独立标记挡住 App 快照推来的几何。
     */
    private var hostGestureActive = false
    /** 上划淡出离场：淡出后直接摘窗，不再补一列右出动画 */
    private var fadeOnlyOut = false
    private var pendingColumn: LinearLayout? = null
    private var pendingLayerLabel = ""
    /** 面板第一次出现的时间：新消息刷新可以重置计时，但不能无限往后拖 */
    private var shownAt = 0L
    /** 所有还挂在 WindowManager 上的窗口：即使某次 remove 失败也能在下一次 hide 时清干净 */
    private val liveWindows = ArrayList<Pair<View, WindowManager.LayoutParams>>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /** 统一刷新窗几何：Dialog 路径改 window.attributes，WM 路径走 updateViewLayout */
    private fun relayout() {
        val r = root ?: return
        val p = params ?: return
        runCatching {
            val w = dialog?.window
            if (w != null) w.attributes = p else wm.updateViewLayout(r, p)
        }
        // 窗顶变化不需要清区域：区域坐标是窗内坐标，SurfaceControl 和窗口一起移动。
        // 只在真正有行在动时让下一帧重新对位置，避免空刷。
        if (systemWindow && p.y != lastRelayoutY) {
            lastRelayoutY = p.y
            noteRowsMotion()
        }
    }

    private var lastRelayoutY = Int.MIN_VALUE
    private var rowsMotionEnd: Runnable? = null

    /**
     * 逐行模糊区域是否由本面板自己跟：
     * 只有宿主注入的小面板走 SurfaceControl.setBlurRegions；App 本地面板走窗级
     * setBackgroundBlurRadius，不走这条。
     */
    private fun rowRegionsEnabled(): Boolean = rowRegionsOn

    /** 每帧按行真实位置算签名；签名不变就不重复反射调 SurfaceControl。 */
    private fun rowRegionSignature(rows: List<View>): String {
        val r = root ?: return ""
        val base = IntArray(2)
        val loc = IntArray(2)
        r.getLocationInWindow(base)
        val sb = StringBuilder(rows.size * 40)
        rows.forEach { row ->
            row.getLocationInWindow(loc)
            sb.append(System.identityHashCode(row)).append(':')
                .append(loc[0] - base[0]).append(',')
                .append(loc[1] - base[1]).append(',')
                .append(row.width).append(',')
                .append(row.height).append(',')
                .append((row.alpha * 100).toInt()).append(';')
        }
        return sb.toString()
    }

    /**
     * 把逐行模糊区域对齐到当前行位置。
     *
     * 这里不能“先 clear 再等停稳”：clear 会让动画开头出现一块没磨砂的空洞，
     * 停稳再贴又会在动画结尾闪一下。正确做法是每帧用新区域整体替换旧区域
     * （setBlurRegions 是原子替换），行飞到哪，磨砂就贴到哪。
     */
    private fun syncRowRegions(force: Boolean = false) {
        val r = root ?: return
        // 撤回胶囊是实心救命按钮，不能挂磨砂；从普通面板切到撤回时把旧区域撤掉。
        if (!rowRegionsEnabled() || undoMode) {
            if (force || rowRegionSig.isNotEmpty()) {
                rowRegionSig = ""
                runCatching { RowBlurRegions.clearOn(r) }
            }
            return
        }
        // 淡出中的行（手势淡出 / 右出收尾 / 整块淡出）不能继续挂磨砂区域：
        // 区域是 SurfaceControl 上的矩形，没有 alpha 跟着 View 走，文字淡到 0 它还是一整块，
        // 屏上就是「磨砂层遗留」。这类行换成 App 自绘同款的快照底，随行一起淡；
        // 淡回 1（回弹、行复用）时再把真模糊底换回来。
        val rootAlpha = r.alpha
        val colAlpha = column?.alpha ?: 1f
        val rows = ArrayList<View>()
        val alphas = ArrayList<Float>()
        rowViews().forEach { row ->
            val a = row.alpha * colAlpha * rootAlpha
            // 只有真在退场的行（打了退出标记，或已经淡得几乎看不见）才换成实色快照底。
            // 以前阈值是 0.985：只要手指一划、行走 0.9/0.5 的跟手淡出，这一行就被踢出
            // 区域列表并换上实色板 —— 屏上就是「一按小胶囊颜色就变了」。
            // 其余的行照旧挂真模糊，透明度靠每区自己的 alpha 跟着淡。
            if (row.getTag(TAG_EXIT) == true || a < 0.05f) {
                rowFadePlate(row, on = true)
            } else {
                rowFadePlate(row, on = false)
                rows.add(row)
                alphas.add(a.coerceIn(0f, 1f))
            }
        }
        if (rows.isEmpty()) {
            if (force || rowRegionSig.isNotEmpty()) {
                rowRegionSig = ""
                runCatching { RowBlurRegions.clearOn(r) }
            }
            return
        }
        val sig = rowRegionSignature(rows)
        if (!force && sig == rowRegionSig) return
        rowRegionSig = sig
        runCatching {
            RowBlurRegions.applyOn(
                r, rows,
                RowBlurRegions.PANEL_RADIUS_SCALE,
                RowBlurRegions.PANEL_RADIUS_MAX_DP,
                rowAlphas = alphas
            )
        }
    }

    /** 淡出中换上的快照底；原底色存在 tag 里，淡回 1 时原样换回 */
    private fun rowFadePlate(row: View, on: Boolean) {
        val TAG_ORIGIN = 0x7f0f0001
        val TAG_FADE = 0x7f0f0002
        if (on) {
            if (row.getTag(TAG_FADE) == true) return
            row.setTag(TAG_FADE, true)
            row.setTag(TAG_ORIGIN, row.background)
            if (!rowRegionsEnabled()) return
            val radius = if (row.height > 0) row.height / 2f else dp(CAPSULE_H / 2).toFloat()
            row.background = GlassStyle.windowPill(row, radius, blurBacked = false, trackSnapshot = true)
            row.invalidate()
        } else {
            if (row.getTag(TAG_FADE) != true) return
            row.setTag(TAG_FADE, null)
            @Suppress("UNCHECKED_CAST")
            val origin = row.getTag(TAG_ORIGIN) as? android.graphics.drawable.Drawable
            row.setTag(TAG_ORIGIN, null)
            if (origin != null) row.background = origin
            row.invalidate()
        }
        // 退场中的行从第 0 帧起就用快照底：真模糊的磨砂块是 SurfaceControl 上的矩形，
        // 要靠每帧一笔事务才追得上行；行已经飞出去了、磨砂块还钉在原地半秒，
        // 看着就是「点完半天不退」。快照底是行自己画的，和文字同一帧动。
    }

    /** 点宿主行即退：不等 App 回话，先把这一列送出去（行留在列里，窗高不变） */
    private var tapExitStarted = false

    fun beginRowTapExit() {
        if (!isShowing() || tapExitStarted) return
        val c = column ?: return
        val rows = (0 until c.childCount).map { c.getChildAt(it) }
        if (rows.isEmpty()) return
        tapExitStarted = true
        markExiting(rows)
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        val anim = cascade(
            rows = rows,
            baseDelay = 0L,
            rowMs = CapsuleSwipe.PANEL_EXIT_MS,
            onRow = { row, f ->
                row.translationX = toX * f
                row.alpha = CapsuleAnimator.exitAlpha(f)
            },
            onEnd = {}
        )
        contentAnimator = anim
        anim.start()
        IslandTapDiag.recordEvent(
            context, "ENTRY", "宿主小面板", "InboxPanelView",
            "点行即退 行=${rows.size} 行程=${CapsuleSwipe.PANEL_EXIT_MS}ms"
        )
    }

    /** 退场行标记：带它的行一律走快照底，不进真模糊区域（换层右出、整面板右出共用） */
    private val TAG_EXIT = 0x7f0f0003

    private fun markExiting(rows: List<View>) {
        for (r in rows) {
            r.setTag(TAG_EXIT, true)
            rowFadePlate(r, on = true)
        }
        root?.invalidate()
    }

    /**
     * 宿主回执前强制重贴一次行区域。
     *
     * 08:14:02.403 的 ACK 写着 rows=2、行区域=已下发 1 区：区域是 pre-draw 里算的，
     * 补位那一帧行还没落到新位置，回执先拿到的就是上一帧的区域。回执里这两个数必须同源，
     * 否则「行区域」这条诊断永远比真实行数少一格。
     */
    fun syncRowRegionsNow() = syncRowRegions(force = true)

    /** 绘制前对一次：入场/退场/横滑/补位/碎纸全都走这同一帧，不再为每种动画单独补区域。 */
    private val rowRegionPreDraw = ViewTreeObserver.OnPreDrawListener {
        syncRowRegions()
        true
    }

    /**
     * 前景在动：只让下一帧 pre-draw 重新量一次，不先清空区域。
     * 行 translation/位置没变时签名相同，不会重复调 SurfaceControl；
     * 窗整体移动时区域是窗内坐标，本来就跟着 SurfaceControl 走。
     */
    private fun noteRowsMotion() {
        root?.invalidate()
        rowsMotionEnd?.let { handler.removeCallbacks(it) }
        val end = Runnable {
            rowsMotionEnd = null
            if (isShowing() && !hiding) {
                root?.invalidate()
                runCatching { regionWatcher?.invoke() }
            }
        }
        rowsMotionEnd = end
        handler.postDelayed(end, 120L)
    }

    /** 行自己飞出去/回弹的动画（窗没动，但行在动） */
    private var swipeAnimating = false

    /** 宿主下发区域前先问一句：面板/行还在动就先别贴磨砂，等停稳 */
    fun rowsMoving(): Boolean = rowsMotionEnd != null || swipeAnimating

    /** 给宿主诊断用：逐行区域是否由本面板接管 */
    fun rowRegionsFollowing(): Boolean = rowRegionsEnabled()

    /** 宿主每次推数据时同步一次开关：注入侧的玻璃配置可能比面板建窗晚到。 */
    fun refreshRowRegionFlag() {
        rowRegionsOn = systemWindow && GlassStyle.enabled(context) && GlassStyle.rowRegions(context)
        if (!rowRegionsOn) {
            rowRegionSig = ""
            root?.let { runCatching { RowBlurRegions.clearOn(it) } }
        } else {
            root?.invalidate()
        }
    }

    /** 摘窗前最后清一次：SurfaceControl 区域不能跟着已销毁的窗留下。 */
    private fun stopRowRegions() {
        val r = root ?: return
        runCatching { r.viewTreeObserver.removeOnPreDrawListener(rowRegionPreDraw) }
        rowRegionSig = ""
        if (systemWindow) runCatching { RowBlurRegions.clearOn(r) }
    }

    /**
     * 逐行模糊轮廓：每行在窗口坐标系里的矩形。
     * 行做入场/退场动画时有 translation，轮廓追不上也只在动画那几百毫秒里差一点，可接受。
     */
    private fun panelBands(): List<android.graphics.RectF> {
        val r = root ?: return emptyList()
        val c = column ?: return emptyList()
        val base = IntArray(2)
        val loc = IntArray(2)
        r.getLocationOnScreen(base)
        val out = ArrayList<android.graphics.RectF>(c.childCount)
        for (i in 0 until c.childCount) {
            val row = c.getChildAt(i)
            if (row.visibility != View.VISIBLE || row.height <= 0) continue
            row.getLocationOnScreen(loc)
            val left = (loc[0] - base[0]).toFloat()
            val top = (loc[1] - base[1]).toFloat()
            out.add(android.graphics.RectF(left, top, left + row.width, top + row.height))
        }
        return out
    }

    /** 行集合 / 位置变了就重挂一次窗背景，让系统重算模糊区域 */
    private fun applyPanelOutline(force: Boolean = false) {
        if (!panelRealBlur) return
        // 宿主走逐行 setBlurRegions，窗背景必须是透明的：再挂一次 outline 就会糊出一整块板
        if (systemWindow) return
        val w = dialog?.window ?: return
        val bands = panelBands()
        if (bands.isEmpty()) return
        val sig = buildString {
            for (b in bands) append(b.left.toInt()).append(',').append(b.top.toInt())
                .append(',').append(b.width().toInt()).append(';')
        }
        if (!force && sig == outlineSig) return
        outlineSig = sig
        runCatching {
            w.setBackgroundDrawable(GlassStyle.blockOutline(dp(CAPSULE_H) / 2f) { panelBands() })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val px = (GlassStyle.radiusDp(context) * context.resources.displayMetrics.density).toInt()
                w.setBackgroundBlurRadius(px)
            }
        }
    }

    fun isShowing(): Boolean = root != null

    /** 还有窗挂在 WindowManager/Dialog 上（行已经没了但窗没摘的那种残留也算） */
    fun hasWindowLeft(): Boolean = root != null || liveWindows.isNotEmpty() || dialog != null

    /** 宿主侧逐行区域模糊要拿到真实的行 View 与窗口 */
    /**
     * 行的底是建列时按**当时**的 [panelRealBlur] 画的，而这个值要到 attach() 里才第一次算出来。
     * 首次建列时它还是 false → 每一行都被画成一整块纯色深板；随后 attach 把真模糊接通了，
     * 却没有谁去重刷行底，深板就把底下的模糊全盖住 —— 注入态新消息胶囊「是黑的」正是这条。
     */
    private fun repaintColumnRows(col: LinearLayout) {
        for (i in 0 until col.childCount) {
            val v = col.getChildAt(i)
            val kind = (v.tag as? Int) ?: continue
            applyPillBackground(v, kind)
        }
    }

    /** 配置（底色/亮度）变了：在屏面板逐行重挂背景并校正文字对比度 */
    fun refreshMaterials() {
        rowRegionsOn = systemWindow && GlassStyle.enabled(context) && GlassStyle.rowRegions(context)
        rowRegionSig = ""
        root?.invalidate()
        rowViews().forEach { v ->
            val kind = (v.tag as? Int) ?: KIND_APP
            applyPillBackground(v, kind)
        }
    }

    /** 面板内容根：宿主拿它当区域坐标系，不需要 Window */
    fun contentRoot(): View? = root

    fun rowViews(): List<View> {
        val c = column ?: return emptyList()
        val out = ArrayList<View>(c.childCount)
        for (i in 0 until c.childCount) {
            val row = c.getChildAt(i)
            if (row.visibility == View.VISIBLE && row.width > 0 && row.height > 0) out.add(row)
        }
        return out
    }

    /** 宿主模式下的延时回调（宿主没有 Service 的 handler） */
    fun postDelayed(action: () -> Unit, delayMs: Long) {
        handler.postDelayed(action, delayMs)
    }

    /** 可撤销的延时（到点兜底要能被下一条快照撤掉，lambda 包装没法 remove） */
    fun postDelayed(runnable: Runnable, delayMs: Long) {
        handler.postDelayed(runnable, delayMs)
    }

    fun removeCallbacks(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }

    private var regionWatcher: (() -> Unit)? = null
    private var regionWatcherColumn: LinearLayout? = null

    /**
     * 监听行布局变化（增删行、补位、入场动画落定）。
     * 每根新列只挂一次，避免每次刷新都叠一个监听器。
     */
    fun watchRowLayout(action: () -> Unit) {
        regionWatcher = action
        val c = column ?: return
        if (regionWatcherColumn === c) return
        regionWatcherColumn = c
        c.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (rowsMotionEnd == null) regionWatcher?.invoke()
        }
    }

    fun windowOf(): Window? = dialog?.window

    /** 等这一帧内容量完高度再回调：新消息大胶囊要按「刷新后的面板底边」落位 */
    fun postAfterLayout(action: () -> Unit) {
        val r = root
        if (r == null) action() else r.post(action)
    }

    /** 正在淡出：这期间不要因为音乐布局变化再推它一把，否则会抖一下 */
    fun isHiding(): Boolean = hiding

    /**
     * 面板正在「依次右出」时又来了新消息：把这次收起撤掉，
     * 让面板留在原地走「下移 → 大胶囊入场 → 新增行」，而不是先整列右出再重新弹一个。
     */
    fun cancelHideForNewMessage() {
        if (!hiding) return
        cancelHideAnimation()
        resetAutoHide()
        IslandTapDiag.recordEvent(
            context, "REVIVE", "小胶囊面板", "InboxPanelView",
            "新消息打断收起 层=$layerLabel"
        )
    }

    /** B 方案：面板接入消息胶囊/音乐岛共用的 CapsuleCountdown，关掉自己的 5 秒自收 */
    fun bindSharedTimer() {
        undoGuardUntil = 0L
        sharedTimer = true
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
    }

    /**
     * 这块面板的回缩时间归谁：普通面板一律归 CapsuleCountdown（App/注入共用同一套状态）；
     * 只有撤回胶囊是独立的 5 秒本地计时，不参与整组。
     */
    private fun usesSharedTimer(): Boolean = !undoMode && (sharedTimer || systemWindow)

    /** 面板在手指按住期间被收起/摘窗：统一在这里解暂停，别让整组计时永久停住 */
    private fun releasePausedTouchIfNeeded() {
        // 无条件发 UP：没暂停时接收端会直接忽略，漏 UP 的场景靠它兜回来
        pausedByTouch = false
        val d = IslandPrefs.load(context).messageDwellMs
        CapsuleCountdown.touchUp(d)
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_UP,
            d,
            true,
            CapsuleCountdown.deadlineFor(d)
        )
    }

    /**
     * 宿主大胶囊按下：暂停整组计时。
     * 宿主窗口才是手指真正按到的那扇窗，App 窗在注入模式下是 NOT_TOUCHABLE，
     * 所以 DOWN/UP 只能由这里代发；协议和 App 小胶囊同一条（CAPSULE_EVENT_DOWN / UP）。
     */
    fun pauseGroupByTouch() {
        if (hostGestureActive) return
        hostGestureActive = true
        if (!usesSharedTimer() || root == null) return
        // 和宿主行窗同一条口径：重复 DOWN 是幂等的，跳过反而会把漏 UP 的暂停状态留死
        CapsuleCountdown.touchDown()
        pausedByTouch = true
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_DOWN,
            IslandPrefs.load(context).messageDwellMs,
            true
        )
    }

    fun isPausedByTouch(): Boolean = pausedByTouch

    /** 宿主大胶囊松手：解除暂停、从零重数（和 App 侧 capsuleTouchUp 同一条口径） */
    fun resumeGroupByTouch() {
        if (!hostGestureActive) return
        hostGestureActive = false
        releasePausedTouchIfNeeded()
    }

    /** 宿主大胶囊的整窗内容层：横滑跟手直接挪它（连背景板一起走，只挪行会留下半块板） */
    fun gestureRoot(): View? = root

    /**
     * 上滑手势划走的行：退场必须是「上浮 28dp + 淡出」，不能走补位那条右出。
     * 带时间戳是为了防呆：App 若没回快照，标记不会留到下一次无关的删行上。
     */
    private val gestureExitRows = java.util.WeakHashMap<View, Long>()
    /** false=上浮淡出，true=原地淡出（横滑） */
    private val gestureExitInPlace = java.util.WeakHashMap<View, Boolean>()

    /** [fadeUp] true：上滑（上浮 28dp + 淡出）；false：横滑（原地淡出，不做右出位移） */
    fun markGestureExit(row: View, fadeUp: Boolean) {
        gestureExitRows[row] = android.os.SystemClock.uptimeMillis()
        gestureExitInPlace[row] = !fadeUp
    }

    private fun consumeGestureExit(row: View): Boolean? {
        val at = gestureExitRows.remove(row) ?: return null
        val inPlace = gestureExitInPlace.remove(row) ?: false
        if (android.os.SystemClock.uptimeMillis() - at > 1200L) return null
        return inPlace
    }

    /** 宿主模式下的几何覆盖：宿主读不到 App 的 SharedPreferences，y/宽度由 App 算好带过来 */
    private var hostY = -1
    private var hostWidth = -1

    fun setHostGeometry(yPx: Int, widthPx: Int) {
        if (yPx >= 0) hostY = yPx
        if (widthPx > 0) hostWidth = widthPx
    }

    private var hostGeomAnimator: android.animation.ValueAnimator? = null

    /** 宿主里只挪窗（大胶囊拆窗后让位），行和区域都跟着窗走，不用重建 */
    fun applyHostGeometry(animated: Boolean = true) {
        // 手指正拖着宿主大胶囊：App 每 24ms 一帧快照都把 y 推回来，手感会变成「拖不动」
        if (hostGestureActive) return
        // 退场中的面板只做淡出/行退，不改窗位：边退边挪会撞进还在收高的大胶囊里
        if (isHiding()) return
        // 正跟着大胶囊下划整组跟手 / 窗还撑着拖动余量：App 推来的落点先不认，
        // 否则每帧都被拽回原位，松手收窗时又会跳一下
        if (groupDragActive || dragWinOpen) return
        val p = params ?: return
        val y = panelY()
        if (p.y == y) return
        hostGeomAnimator?.cancel()
        hostGeomAnimator = null
        if (!animated || !CapsuleAnimator.ENABLED) {
            p.y = y
            relayout()
            return
        }
        // 大胶囊入场/收起是 190~280ms，面板跟着滑过去，别硬跳一格
        val from = p.y
        hostGeomAnimator = android.animation.ValueAnimator.ofInt(from, y).apply {
            duration = CapsuleSwipe.Y_SHIFT_MS
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val cur = a.animatedValue as Int
                if (p.y != cur) {
                    p.y = cur
                    relayout()
                }
            }
            start()
        }
    }

    /** 和播放胶囊同一个宽度口径：屏幕宽 × widthPercent，封顶 320dp */
    private fun capsuleWidth(): Int {
        if (systemWindow && hostWidth > 0) return hostWidth
        val percent = IslandPrefs.load(context).widthPercent.coerceIn(60, 100)
        val w = (context.resources.displayMetrics.widthPixels * (percent / 100f)).toInt()
        return w.coerceAtMost(dp(320))
    }

    private fun panelY(): Int {
        if (systemWindow && hostY >= 0) return hostY
        val snap = IslandPrefs.load(context)
        // 不再写死 68/64：大胶囊面板（音乐/消息/音乐+消息）把实测高度写进 DockBus，
        // 小胶囊面板永远贴在它底边下 8dp；大胶囊以后加第三行也不用改这里。
        val appBig = BigCapsulePanelHost.peek()?.visibleHeightDp() ?: 0
        val big = maxOf(DockBus.bigPanelHeightDp, appBig)
        val offset = if (big > 0) big + 8 else 0
        // 横屏时贴状态栏顶边（竖屏的 y 微调没有参照物）
        // 再加实况占位：状态栏那条实况胶囊不吃 window inset，只能自己让
        val byDp = dp(IslandLayout.capsuleYDp(context, snap.yDp) + offset) + LiveReserve.px(context)
        // 大胶囊被拖动/拆窗时 dp 估算会滞后：和 API 面板用同一条实测底边兜底，
        // 否则大胶囊下滑途中，小面板还停在旧高度上被压住。
        val live = runCatching { DockBus.liveBigBottomPx() }.getOrDefault(0)
        val bottom = maxOf(DockBus.bigPanelBottomPx, live)
        val byBottom = if (bottom > 0) bottom + dp(8) else 0
        return maxOf(byDp, byBottom)
    }

    /**
     * 撤回胶囊固定贴屏幕正中：行中心对齐屏幕中线，不跟面板顶、也不跟大胶囊高度走。
     * 之前用「第 6 槽 = 面板顶 + 320dp」，面板一让位（音乐/新消息）它也跟着跑，位置飘。
     */
    private fun undoY(): Int {
        val rowH = dp(CAPSULE_H + GAP)
        val screenH = context.resources.displayMetrics.heightPixels
        return ((screenH - rowH) / 2).coerceAtLeast(0)
    }

    /** 面板窗口底边的屏幕坐标：新消息胶囊要排在它下面，不能盖住 */
    fun bottomPx(): Int? {
        if (bigMode) return carrierFrame()?.bottom
        val p = params ?: return null
        val h = maxOf(root?.height ?: 0, root?.measuredHeight ?: 0)
        return p.y + h
    }

    /** 宿主面板实际矩形：给跨进程 carrier state 用；没挂上/没参数返回 null。 */
    fun carrierFrame(): CarrierFrame? {
        val p = params ?: return null
        if (root == null || !isShowing()) return null
        if (bigMode) {
            val c = column ?: return null
            if (c.width <= 0 || c.height <= 0) return null
            // 根窗是满屏宽的，carrier 必须报内层列的矩形，否则小面板会按整屏宽去贴。
            return CarrierFrame(
                x = p.x + c.left,
                y = p.y + c.top,
                width = c.width,
                height = c.height
            )
        }
        val h = maxOf(root?.height ?: 0, root?.measuredHeight ?: 0)
        return CarrierFrame(0, p.y, p.width, h)
    }

    /** 播放胶囊出现/消失时重新定位：它在上面就让位，它没了就顶上去 */
    fun reposition() = reposition(animated = false)

    /** 实况胶囊出现/消失：小胶囊面板整列跟着让位/回位 */
    private val reserveHook: () -> Unit = { reposition(animated = true) }

    /** 窗顶 y 变动追踪：排查「松手后自动下沉/上弹」时，看链路里 Y 事件就知道是谁改的 */
    private fun traceY(tag: String, from: Int, to: Int) {
        if (from == to) return
        IslandTapDiag.recordEvent(context, "Y", tag, "InboxPanel", "y $from → $to")
    }

    /**
     * 让位/回位。面板已展开时新消息的顺序是「小胶囊下移 → 大胶囊入场 → 小胶囊新增」：
     * 大胶囊窗口先停在屏外，等这里的下移动画结束再通过 onEnd 放行。
     */
    fun reposition(animated: Boolean, onEnd: (() -> Unit)? = null) {
        val c = root ?: return
        val p = params ?: return
        // 碎纸进行中：窗顶必须停在手指拖到的位置，碎片才不会和面板分离
        // （以前音乐/实况高度一变就 reposition，把面板拉回顶部，看起来就是「先回弹再碎」）
        if (shredding) {
            onEnd?.let { pendingYieldOnEnd.add(it) }
            return
        }
        val target = if (undoMode) undoY() else panelY()
        // groupDragActive：大胶囊正被手拖，面板这时不能被让位动画抢走 p.y
        if (groupDragActive) return
        // clearPending：手势已越过清空阈值，窗顶必须留在手指位置交给碎纸
        if (clearPending) return
        // touchActive：手指正按在某一行上，避让链（音乐岛/实况高度变化）也不许挪面板，
        // 否则按住这 480ms 里面板自己被推下移一截，松手进碎纸就像「先下沉再碎」。
        if (touchActive || hostGestureActive) return
        if (!animated || !CapsuleAnimator.ENABLED || hiding || p.y == target) {
            panelAnimator?.cancel()
            panelAnimator = null
            traceY("避让吸附", p.y, target)
            p.y = target
            runCatching { relayout() }
            onEnd?.invoke()
            return
        }
        panelAnimator?.cancel()
        traceY("避让动画", p.y, target)
        panelAnimator = CapsuleAnimator.shiftY(
            view = c,
            p = p,
            fromY = p.y,
            toY = target,
            onFrame = { runCatching { relayout() } },
            onEnd = {
                panelAnimator = null
                onEnd?.invoke()
            },
            // 往上（让位归零）是「躲开的东西走了」，要立刻回；往下（来卡了）才用标准时长。
            durationMs = if (target < p.y) CapsuleSwipe.Y_BACK_MS else CapsuleSwipe.Y_SHIFT_MS
        )
        panelAnimator?.start()
    }

    // ---------------------------------------------------------------- 三层内容

    /** 第一层：按应用（应用名 + 联系人个数 + 最后一条内容） */
    fun showApps(
        groups: List<IslandInbox.AppGroupInfo>,
        onPick: (IslandInbox.AppGroupInfo) -> Unit,
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit = {},
        /** 一键清空：下划超过 72dp 或长按任意一条时回调（数据由调用方清） */
        onClearAll: (() -> Unit)? = null
    ) {
        if (groups.isEmpty()) {
            hide()
            return
        }
        layerLabel = "应用层"
        // 新的排最下面：按最后时间正序
        val ordered = groups.sortedBy { it.lastTime }.takeLast(8)
        // 面板已经在显示、而且就是应用层：原地更新，不整列换掉。
        // 以前每次刷新都新建整列再交叉淡出，看起来像「旧胶囊先右出、再在下方新增一条」。
        if (root != null && column != null && columnLayer == "应用层") {
            updateAppRowsInPlace(ordered, onPick, onSwipeDelete, onClearAll)
            return
        }
        val switched = column != null && columnLayer != "应用层"
        val col = column()
        for (group in ordered) col.addView(appRowView(col, group, onPick, onSwipeDelete, onClearAll))
        appRowKeys = ordered.map { "${it.pkg}|${it.user}" }.toMutableList()
        columnLayer = "应用层"
        present(col, switched)
        refreshSharedTimer()
    }

    /**
     * 宿主大胶囊：一扇窗里装 1~4 行。行 View 由 HostBigRowFactory 建好，
     * 面板只负责竖排、窗几何和逐行模糊；业务仍然由 App 决定。
     *
     * POC 阶段先整列换；行更新（通话计时、下载进度）会复用 HostBigCapsule
     * 里的同一批 View，不重新创建行。
     */
    /** 宿主接画面时，App 的入场已经跑到第几毫秒：首帧就从这里续跑 */
    private var hostEnterStartElapsed = 0L

    fun showHostRows(rows: List<View>, startElapsedMs: Long = 0L) {
        if (!bigMode) return
        hostEnterStartElapsed = startElapsedMs.coerceAtLeast(0L)
        if (rows.isEmpty()) {
            hide("宿主大胶囊空快照")
            return
        }
        layerLabel = "宿主大胶囊"
        val col = column()
        rows.forEachIndexed { index, row ->
            // 行 View 会在 1/2/4 行之间复用；换列时它可能还挂在旧列上，
            // 不先摘父直接 addView 会抛 "already has a parent"。
            (row.parent as? android.view.ViewGroup)?.removeView(row)
            row.tag = KIND_BIG
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(CAPSULE_H)
            ).apply {
                bottomMargin = if (index == rows.lastIndex) 0 else dp(GAP)
            }
            col.addView(row)
        }
        columnLayer = "宿主大胶囊"
        present(col)
        // present() 在已经显示时会走交叉淡变；大胶囊的行是同一批 View，
        // 换列后要让新列接上自己的行，不能沿用旧列的行引用。
        column = col
        refreshSharedTimer()
    }

    /**
     * 宿主大胶囊行集合变化：统一走「补位」，不再整列交叉淡变。
     *
     * - 新增的行：从左侧 16dp 滑入（0/90/180…）；
     * - 保留的行：先把 translationY 设成旧位置，再 190ms 滑到新位置；
     * - 删掉的行：60ms 间隔依次右出，出完再让剩下的行补位；
     * - 动画期间窗高取新旧最大值，避免下移中的行被窗口下沿裁掉。
     */
    fun reflowHostRows(
        ordered: List<View>,
        entering: Set<View>,
        removed: List<View>,
        onSettled: () -> Unit = {}
    ) {
        if (!bigMode) return
        if (ordered.isEmpty()) {
            hide("宿主大胶囊空快照")
            return
        }
        val col = column
        if (col == null || root == null) {
            showHostRows(ordered)
            onSettled()
            return
        }
        val oldTops = HashMap<View, Int>(col.childCount)
        for (i in 0 until col.childCount) {
            val v = col.getChildAt(i)
            oldTops[v] = v.top
        }
        val oldHeight = col.height
        val step = dp(CAPSULE_H + GAP)

        fun install() {
            col.removeAllViews()
            ordered.forEachIndexed { i, row ->
                (row.parent as? ViewGroup)?.removeView(row)
                row.tag = KIND_BIG
                row.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(CAPSULE_H)
                ).apply {
                    bottomMargin = if (i == ordered.lastIndex) 0 else dp(GAP)
                }
                col.addView(row)
            }
            layerLabel = "宿主大胶囊"
        }

        fun settleLater() {
            col.minimumHeight = 0
            root?.requestLayout()
            if (!col.isAttachedToWindow) {
                onSettled()
                return
            }
            col.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    runCatching { col.viewTreeObserver.removeOnPreDrawListener(this) }
                    syncRowRegions(force = true)
                    onSettled()
                    return true
                }
            })
        }

        if (!CapsuleAnimator.ENABLED) {
            install()
            trimLastMargin(col)
            root?.requestLayout()
            syncRowRegions(force = true)
            onSettled()
            return
        }

        val grow = {
            install()
            // 旧窗更高时先撑住，别让滑到一半的行被窗口下沿切掉
            col.minimumHeight = maxOf(oldHeight, oldTops.size * step)
            ordered.forEachIndexed { i, row ->
                if (row !in entering) {
                    val delta = (oldTops[row] ?: (i * step)) - i * step
                    row.translationY = 0f
                    if (delta != 0) {
                        row.translationY = delta.toFloat()
                        row.animate().translationY(0f)
                            .setDuration(CapsuleSwipe.Y_SHIFT_MS)
                            .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
                            .start()
                    }
                }
            }
            runRowEnter(entering.toList(), lead = 0L)
            root?.requestLayout()
            syncRowRegions(force = true)
            // 只有新增行时要等左入跑完；纯收缩 190ms 的补位滑完就可以收值
            val wait = if (entering.isEmpty()) CapsuleSwipe.Y_SHIFT_MS + 24L
            else CapsuleSwipe.ENTER_MS + 24L
            handler.postDelayed({ settleLater() }, wait)
        }

        if (removed.isEmpty()) {
            grow()
            return
        }
        groupAnimator?.cancel()
        groupAnimator = null
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        // 两种退场分开：手势上滑划走的行走「上浮淡出」（和 App 手势同一条 fadeUpRow），
        // 超时/清空这种非手势删行才继续右出。以前一律右出，上滑就是「明明往上划，行却往右飞」。
        // 先摘标记再分流：标记是一次性的，摘晚了会被下一次无关删行吃掉
        val fadeRows = removed.mapNotNull { row -> consumeGestureExit(row)?.let { row to it } }
        val cascadeRows = removed.filter { r -> fadeRows.none { it.first === r } }
        if (cascadeRows.isNotEmpty()) {
            groupAnimator = cascade(
                rows = cascadeRows,
                baseDelay = 0L,
                rowMs = CapsuleSwipe.EXIT_MS,
                staggerMs = CapsuleSwipe.EXIT_STEP_MS,
                onRow = { row, f ->
                    row.translationX = toX * f
                    row.alpha = CapsuleAnimator.exitAlpha(f)
                },
                onEnd = {}
            )
            groupAnimator?.start()
        }
        fadeRows.forEach { (row, inPlace) ->
            if (inPlace) {
                // 横滑：原地淡出，位置不动
                row.animate().alpha(0f).setDuration(160L).start()
            } else {
                CapsuleAnimator.fadeUpRow(row, dp(28).toFloat()).start()
            }
        }
        // 补位要等两种退场都跑完：右出按颗数错峰，淡出固定 230ms
        val waitMs = when {
            cascadeRows.isNotEmpty() ->
                CapsuleSwipe.EXIT_MS + 16L + (cascadeRows.size - 1).coerceAtLeast(0) * CapsuleSwipe.EXIT_STEP_MS
            fadeRows.isNotEmpty() -> CapsuleSwipe.COLLAPSE_MS + 16L
            else -> 16L
        }
        handler.postDelayed({ grow() }, waitMs)
    }

    /** 缩完行数后新的末行不再需要 6dp 缝 */
    private fun trimLastMargin(col: LinearLayout) {
        if (col.childCount == 0) return
        val last = col.getChildAt(col.childCount - 1)
        (last.layoutParams as? LinearLayout.LayoutParams)?.let {
            it.bottomMargin = 0
            last.layoutParams = it
        }
    }

    /** 行内容原地刷新：不换列、不动窗，只让当前行重新量一次背景/文字。 */
    fun refreshHostRows() {
        if (!bigMode) return
        rowViews().forEach { row ->
            row.background = GlassStyle.capsulePlate(row)
            GlassStyle.applyTextContrast(row)
        }
        root?.requestLayout()
        syncRowRegions(force = true)
    }

    /** 宿主大胶囊的行是否已经挂上（给 HostBigCapsule 判首帧）。 */
    fun hasHostRows(): Boolean = bigMode && rowViews().isNotEmpty()

    /** 应用层原地刷新：按 key 复用旧行，只有新出现的应用才新建（并在尾部播一次新增动画） */
    private fun updateAppRowsInPlace(
        ordered: List<IslandInbox.AppGroupInfo>,
        onPick: (IslandInbox.AppGroupInfo) -> Unit,
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit,
        onClearAll: (() -> Unit)?
    ) {
        val col = column ?: return
        val oldRows = (0 until col.childCount).map { col.getChildAt(it) }
        val oldKeys = appRowKeys
        // 记下重排前的 top：行的位置会变，但补位动画要从旧位置起跑
        val oldTops = oldRows.associateWith { it.top }
        var added = false
        col.removeAllViews()
        val newKeys = ArrayList<String>(ordered.size)
        for (group in ordered) {
            val key = "${group.pkg}|${group.user}"
            newKeys.add(key)
            val idx = oldKeys.indexOf(key)
            val reused = if (idx in oldRows.indices) oldRows[idx] as? LinearLayout else null
            val row = reused ?: run {
                added = true
                pill(KIND_APP, darker = group.contacts <= 1)
            }
            fillAppRow(row, group)
            attachPillGestures(col, row, onTap = { onPick(group) }, onSwipeDelete = { onSwipeDelete(group); true }, onClearAll = onClearAll)
            col.addView(row)
        }
        appRowKeys = newKeys
        // 有整组被删掉（例如超时/清空）：剩下的行从旧位置上滑补位，不做硬跳
        val removed = oldKeys.count { it !in newKeys }
        if (removed > 0) reflowRows(col, oldTops, removed * rowSlotPx())
        afterInPlaceChange(if (added && col.childCount > 0) col.getChildAt(col.childCount - 1) else null)
    }

    /** 小胶囊一行占的高度：胶囊高 + 间距 */
    private fun rowSlotPx(): Int = dp(CAPSULE_H) + dp(GAP)

    /**
     * 小胶囊的补位：先在列底部撑出 padPx 的占位（窗口因此仍保持旧高度），
     * 等重排生效后把上移过的行压回旧位置，再用 190ms 滑到位，最后收掉占位。
     *
     * 以前是「删完再读 top 补位移」：窗口已经矮了一格，压回去的行直接落在窗口外面，
     * 被窗口底边裁成一条直边，看起来就是从黑边里往上钻。
     */
    private fun reflowRows(col: LinearLayout, oldTops: Map<View, Int>, padPx: Int) {
        if (padPx <= 0 || oldTops.isEmpty()) return
        col.setPadding(col.paddingLeft, col.paddingTop, col.paddingRight, padPx)
        relayout()
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                col.removeOnLayoutChangeListener(this)
                val moved = ArrayList<Pair<View, Float>>()
                for (i in 0 until col.childCount) {
                    val row = col.getChildAt(i)
                    val old = oldTops[row] ?: continue
                    val d = (old - row.top).toFloat()
                    if (d > 1f) moved.add(row to d)
                }
                val release = {
                    col.setPadding(col.paddingLeft, col.paddingTop, col.paddingRight, 0)
                    relayout()
                }
                if (!CapsuleAnimator.ENABLED || moved.isEmpty()) {
                    release()
                    return
                }
                moved.forEach { (row, d) -> row.translationY = d }
                android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = CapsuleSwipe.Y_SHIFT_MS
                    interpolator = android.view.animation.DecelerateInterpolator(1.5f)
                    addUpdateListener { a ->
                        val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                        moved.forEach { (row, d) -> row.translationY = d * (1f - f) }
                    }
                    addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: android.animation.Animator) {
                            moved.forEach { (row, _) -> row.translationY = 0f }
                            release()
                        }
                    })
                }.start()
            }
        }
        col.addOnLayoutChangeListener(listener)
    }

    private fun appRowView(
        col: LinearLayout,
        group: IslandInbox.AppGroupInfo,
        onPick: (IslandInbox.AppGroupInfo) -> Unit,
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit,
        onClearAll: (() -> Unit)?
    ): LinearLayout {
        val row = pill(KIND_APP, darker = group.contacts <= 1)
        fillAppRow(row, group)
        attachPillGestures(col, row, onTap = { onPick(group) }, onSwipeDelete = { onSwipeDelete(group); true }, onClearAll = onClearAll)
        return row
    }

    /**
     * 画应用行内容。只装一个联系人时点它就是直达聊天：
     * 不画「×1」、不画「›」，底板再压深一点做区分。
     */
    private fun fillAppRow(row: LinearLayout, group: IslandInbox.AppGroupInfo) {
        val single = group.contacts <= 1
        row.removeAllViews()
        // removeAllViews 会把 pill() 里加的左侧色条一起删掉，这里补回来，
        // 否则刷新/原地更新一次之后蓝色竖条就没了。
        row.addView(strip(APP_STRIP))
        applyPillBackground(row, KIND_APP, darker = single)
        val icon = iconView(group.pkg).apply { layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)) }
        row.addView(icon)
        val texts = textColumn()
        texts.addView(titleText(appLabel(group.pkg) + if (group.user != 0) " · 分身" else "", bold = true))
        texts.addView(subText(group.lastText))
        row.addView(texts)
        // 数字是「展开后有几个联系人胶囊」，不是消息条数；右侧不再画 ›
        val count = countText("×${group.contacts.coerceAtLeast(1)}")
        count.visibility = if (single) View.GONE else View.VISIBLE
        row.addView(count)
        // 背景是在加文字之前挂的，那时 applyTextContrast 看不到任何 TextView；
        // 这里补一次，否则浅色底下应用行（微信/安装程序）仍是白字。
        GlassStyle.applyTextContrast(row)
    }

    /** 第二层：某个应用下的联系人胶囊（姓名 + 条数 + 最后一条内容） */
    fun showContacts(
        pkg: String,
        user: Int = 0,
        conversations: List<IslandInbox.IslandConversation>,
        onPick: (IslandInbox.IslandConversation) -> Unit,
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit = {},
        onClearAll: (() -> Unit)? = null
    ) {
        if (conversations.isEmpty()) {
            hide()
            return
        }
        layerLabel = "联系人层"
        val ordered = conversations.sortedBy { it.last.time }.takeLast(8)
        // 联系人层已经在显示：原地更新这一行（数字+1、换成最新一条），
        // 不新建整列，避免「旧胶囊先右出、新胶囊在下面新增」的错觉。
        if (root != null && column != null && columnLayer == "联系人层") {
            updateContactRowsInPlace(pkg, user, ordered, onPick, onSwipeDelete, onClearAll)
            return
        }
        val switched = column != null && columnLayer != "联系人层"
        val col = column()
        for (conv in ordered) col.addView(contactRowView(col, pkg, user, conv, onPick, onSwipeDelete, onClearAll))
        contactRowKeys = ordered.map { "${it.pkg}|${it.user}|${it.contact}" }.toMutableList()
        columnLayer = "联系人层"
        present(col, switched)
        refreshSharedTimer()
    }

    private fun updateContactRowsInPlace(
        pkg: String,
        user: Int,
        ordered: List<IslandInbox.IslandConversation>,
        onPick: (IslandInbox.IslandConversation) -> Unit,
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit,
        onClearAll: (() -> Unit)?
    ) {
        val col = column ?: return
        val oldRows = (0 until col.childCount).map { col.getChildAt(it) }
        val oldKeys = contactRowKeys
        var added = false
        col.removeAllViews()
        val newKeys = ArrayList<String>(ordered.size)
        for (conv in ordered) {
            val key = "${conv.pkg}|${conv.user}|${conv.contact}"
            newKeys.add(key)
            val idx = oldKeys.indexOf(key)
            val reused = if (idx in oldRows.indices) oldRows[idx] as? LinearLayout else null
            val row = reused ?: run {
                added = true
                pill(KIND_CONTACT)
            }
            fillContactRow(row, pkg, user, conv)
            attachPillGestures(col, row, onTap = { hide(); onPick(conv) }, onSwipeDelete = { onSwipeDelete(conv); true }, onClearAll = onClearAll)
            col.addView(row)
        }
        contactRowKeys = newKeys
        afterInPlaceChange(if (added && col.childCount > 0) col.getChildAt(col.childCount - 1) else null)
    }

    private fun contactRowView(
        col: LinearLayout,
        pkg: String,
        user: Int,
        conv: IslandInbox.IslandConversation,
        onPick: (IslandInbox.IslandConversation) -> Unit,
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit,
        onClearAll: (() -> Unit)?
    ): LinearLayout {
        val row = pill(KIND_CONTACT)
        fillContactRow(row, pkg, user, conv)
        attachPillGestures(col, row, onTap = { hide(); onPick(conv) }, onSwipeDelete = { onSwipeDelete(conv); true }, onClearAll = onClearAll)
        return row
    }

    private fun fillContactRow(
        row: LinearLayout,
        pkg: String,
        user: Int,
        conv: IslandInbox.IslandConversation
    ) {
        val name = conv.contact.ifBlank {
            appLabel(pkg) + if (user != 0) " · 分身" else ""
        }
        row.removeAllViews()
        row.addView(strip(CONTACT_STRIP))
        applyPillBackground(row, KIND_CONTACT)
        row.addView(avatarView(name, conv))
        val texts = textColumn()
        texts.addView(titleText(name, bold = false))
        // 联系人行的数字是消息条数（和应用行的「联系人个数」不是一个口径）
        texts.addView(subText(timeText(conv.last.time) + "  " +
            (conv.last.text.takeIf { it.isNotBlank() } ?: conv.last.title)))
        row.addView(texts)
        row.addView(countText("×${conv.count.coerceAtLeast(1)}"))
        // 同上：背景先于文字挂，补一次对比度
        GlassStyle.applyTextContrast(row)
    }

    /** 原地刷新后：窗口按新行数重排；只有本次新加的行才走「新增」动画 */
    private fun afterInPlaceChange(addedRow: View?) {
        relayout()
        if (addedRow != null) animateBottomRowIn()
        resetAutoHide()
    }

    /** 兼容旧调用：整列会话（注入宿主用） */
    fun showConversations(
        conversations: List<IslandInbox.IslandConversation>,
        onPick: (IslandInbox.IslandConversation) -> Unit
    ) {
        if (conversations.isEmpty()) {
            hide()
            return
        }
        layerLabel = "会话层"
        val col = column()
        for (conv in conversations.sortedBy { it.last.time }.takeLast(8)) {
            val name = conv.contact.ifBlank { appLabel(conv.pkg) }
            val pill = pill(KIND_CONTACT)
            val texts = twoLineTexts(
                title = name,
                subtitle = conv.last.text.ifBlank { conv.last.title },
                right = "×${conv.count.coerceAtLeast(1)}"
            )
            pill.addView(avatarView(name, conv))
            pill.addView(texts.first)
            pill.addView(texts.second)
            attachPillGestures(col, pill, onTap = { hide(); onPick(conv) }, onSwipeDelete = null)
            col.addView(pill)
        }
        present(col)
    }

    /** 兼容旧调用：单个人的消息详情（宿主 ensure 路径里还会用到） */
    fun showMessages(
        title: String,
        messages: List<IslandMessage>,
        onPickMessage: (IslandMessage) -> Unit,
        onClearAll: () -> Unit
    ) {
        layerLabel = "消息层"
        val col = column()
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(CAPSULE_H)
            ).apply { bottomMargin = dp(GAP) }
            isClickable = true
            setOnClickListener { hide(); onClearAll() }
        }
        applyPillBackground(header, KIND_APP)
        header.addView(TextView(context).apply {
            text = "$title · ${messages.size} 条"
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "清空全部"
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 12f
        })
        GlassStyle.applyTextContrast(header)
        col.addView(header)
        for (msg in messages.takeLast(6).reversed()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#CC141418"))
                    cornerRadius = dp(14).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
                isClickable = true
                setOnClickListener { hide(); onPickMessage(msg) }
            }
            row.addView(TextView(context).apply {
                text = msg.text.ifBlank { msg.title }
                setTextColor(Color.WHITE)
                textSize = 12.5f
                maxLines = 2
            })
            row.addView(TextView(context).apply {
                text = timeText(msg.time)
                setTextColor(Color.parseColor("#66FFFFFF"))
                textSize = 10f
                setPadding(0, dp(2), 0, 0)
            })
            col.addView(row)
        }
        present(col)
    }

    // ---------------------------------------------------------------- 视图

    private fun column(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        clipToPadding = false
    }

    private fun pillBackground(kind: Int, darker: Boolean = false): android.graphics.drawable.Drawable = GradientDrawable().apply {
        // 底色一律跟「底色 + 浓度」走：撤回胶囊不再单开一套固定不透明度的漆色，
        // 否则它和小胶囊永远是两个颜色（浅底时尤其明显：撤回偏白、小胶囊是玻璃灰）
        setColor(GlassStyle.solidTint(context))
        cornerRadius = dp(CAPSULE_H / 2).toFloat()
        setStroke(dp(1), Color.parseColor(if (kind == KIND_APP) APP_STROKE else CONTACT_STROKE))
    }

    /**
     * 胶囊底色：开了「胶囊磨砂」且已经拿到背景快照时，换成形状裁切的磨砂背景；
     * 否则还是原来那块纯色。磨砂层的着色保留层级蓝 / 红，只是把不透明度压下来。
     */
    /** 匀出真模糊状态给宿主面板/诊断：宿主进程的日志 App 读不到，只能靠这行回传 */
    fun realBlurState(): String = "真模糊=$panelRealBlur（$blurWhy）｜${GlassStyle.hostGlassDiag(context)}"

    private fun applyPillBackground(view: android.view.View, kind: Int, darker: Boolean = false) {
        // 宿主大胶囊的行是独立 View（通话/音乐/下载/消息各一套），
        // 材质由 HostBigRowFactory 自己挂，不能用小面板的层级色条规则覆盖。
        if (kind == KIND_BIG) {
            GlassStyle.applyTextContrast(view)
            return
        }
        // 撤回胶囊以前单开一套「实心救命按钮」：固定 0xF2 不透明度、不叠模糊不叠快照，
        // 结果和小胶囊是两个颜色（浅底上撤回发白、正文白字糊成一片）。
        // 现在它和普通行走**完全同一条材质链路**：能糊就糊、能取样就取样、只能纯色就纯色，
        // 颜色/透明度都由 GlassStyle 统一换算；可读性交给 applyTextContrast（浅底自动换深字）。
        if (!GlassStyle.enabled(context)) {
            view.background = pillBackground(kind, darker)
            // 纯色板也要按底色明暗换字色：浅底白字等于没字
            GlassStyle.applyTextContrast(view)
            return
        }
        // 宿主进程不跑 screencap：没有真模糊时直接用纯色板，别注册整屏快照
        if (systemWindow && !panelRealBlur) {
            view.background = pillBackground(kind, darker)
            GlassStyle.applyTextContrast(view)
            return
        }
        // 兜底色也跟「胶囊底色」走；层级差异留给左侧竖条和描边，不靠底色区分
        val solid = GlassStyle.solidTint(context)
        val stroke = Color.parseColor(if (kind == KIND_APP) APP_STROKE else CONTACT_STROKE)
        if (panelRealBlur) {
            // 真模糊：底下由窗自己糊，行只叠一层薄着色 + 高光/颗粒，不再注册整屏快照
            view.background = GlassPillDrawable(
                host = view,
                fallbackColor = solid,
                tintColor = GlassStyle.snapshotTint(context),
                liveTintColor = GlassStyle.panelLiveTint(context),
                tintProvider = { live -> if (live) GlassStyle.panelLiveTint(context) else GlassStyle.snapshotTint(context) },
                strokeColor = stroke,
                strokeWidth = dp(1),
                blurBacked = true,
                trackSnapshot = false
            )
            GlassStyle.applyTextContrast(view)
            return
        }
        view.background = GlassPillDrawable(
            host = view,
            fallbackColor = solid,
            tintColor = GlassStyle.snapshotTint(context),
            tintProvider = { live -> if (live) GlassStyle.liveTint(context) else GlassStyle.snapshotTint(context) },
            strokeColor = stroke,
            strokeWidth = dp(1)
        )
        GlassStyle.applyTextContrast(view)
    }

    private fun pill(kind: Int, darker: Boolean = false): LinearLayout = LinearLayout(context).apply {
        tag = kind
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(14), 0)
        applyPillBackground(this, kind, darker)
        addView(strip(if (kind == KIND_APP) APP_STRIP else CONTACT_STRIP))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(CAPSULE_H)
        ).apply { bottomMargin = dp(GAP) }
        isClickable = true
    }

    private fun strip(color: String): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(3), dp(36)).apply { marginEnd = dp(9) }
        background = GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp(2).toFloat()
        }
    }

    private val avatarPalette = intArrayOf(
        0xFF5AC8FA.toInt(), 0xFFFF7A8C.toInt(), 0xFF8E7CFF.toInt(),
        0xFF4CD1A0.toInt(), 0xFFFFB45A.toInt(), 0xFF63D8E8.toInt()
    )

    /**
     * 联系人胶囊左侧头像：优先用通知里带回来的会话头像，取不到才画首字母圆点。
     * 头像只在内存里缓存（[IslandAvatarCache]），不写盘。
     */
    private fun avatarView(name: String, conv: IslandInbox.IslandConversation? = null): android.view.View {
        val key = conv?.let {
            IslandAvatarCache.key(it.pkg, it.user, it.contact.ifBlank { it.last.title })
        }
        val avatar = key?.let { IslandAvatarCache.get(it) }
        if (avatar != null) {
            return ImageView(context).apply {
                setImageBitmap(avatar)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                    rightMargin = dp(8)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                }
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: android.view.View, outline: android.graphics.Outline) {
                        outline.setOval(0, 0, v.width, v.height)
                    }
                }
            }
        }
        return TextView(context).apply {
            text = name.take(1).ifBlank { "?" }
            setTextColor(Color.WHITE)
            textSize = 12.5f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                rightMargin = dp(8)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(avatarPalette[abs(name.hashCode()) % avatarPalette.size])
            }
        }
    }

    private fun iconView(pkg: String): ImageView = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        scaleType = ImageView.ScaleType.CENTER_CROP
        runCatching { context.packageManager.getApplicationIcon(pkg) }
            .getOrNull()?.let { setImageDrawable(it) }
    }

    /** 行内两行文字的容器（标题 / 副标题），占满剩余宽度 */
    private fun textColumn(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), 0, dp(6), 0)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun titleText(value: String, bold: Boolean): TextView = TextView(context).apply {
        text = value
        setTextColor(Color.WHITE)
        // 与 RowContent/Preset 同一档 16sp：注入时宿主面板用的就是这套 titleText
        textSize = RowMetrics.TITLE_SP
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun subText(value: String): TextView = TextView(context).apply {
        text = value
        setTextColor(Color.parseColor("#99FFFFFF"))
        textSize = 12.5f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun countText(value: String): TextView = TextView(context).apply {
        text = value
        setTextColor(Color.parseColor("#99FFFFFF"))
        textSize = 12.5f
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun twoLineTexts(
        title: String,
        subtitle: String,
        right: String,
        boldTitle: Boolean = false
    ): Pair<LinearLayout, TextView> {
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(context).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = RowMetrics.TITLE_SP
            if (boldTitle) setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#99FFFFFF"))
            textSize = 12.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val count = TextView(context).apply {
            text = right
            setTextColor(Color.parseColor("#99FFFFFF"))
            textSize = 12.5f
            setPadding(dp(4), 0, dp(4), 0)
        }
        return texts to count
    }

    // ---------------------------------------------------------------- 窗口

    /** 面板已经在显示：只换内容，不重建窗口（否则一帧内两窗并存会叠在一起） */
    private fun present(newColumn: LinearLayout, layerSwitch: Boolean = false) {
        // 撤回胶囊已经被换掉（点了撤回 / 来了新消息），保护期必须同时失效，
        // 否则后面整组到点想收，会被这里的保护挡回去，面板就再也不收了
        undoGuardUntil = 0L
        // 碎纸进行中：新列先挂起，等碎完、撤回胶囊挂上之后再按需换层
        if (touchActive || clearPending || shredding) {
            undoMode = false
            pendingColumn = newColumn
            pendingLayerLabel = layerLabel
            IslandTapDiag.recordEvent(
                context, "DEFER", "小胶囊面板", "InboxPanelView",
                "碎纸/按住中，暂不换列 层=$layerLabel 行=${newColumn.childCount}"
            )
            return
        }
        undoMode = false
        val wasShowing = root != null
        if (!wasShowing || lastLoggedLayer != layerLabel) {
            IslandTapDiag.recordEvent(
                context, "SHOW", "小胶囊面板", "InboxPanelView",
                "层=$layerLabel 行=${newColumn.childCount} 大面板=${DockBus.bigPanelHeightDp}dp"
            )
            lastLoggedLayer = layerLabel
        } else {
            IslandTapDiag.recordEvent(
                context, "REFRESH", "小胶囊面板", "InboxPanelView",
                "层=$layerLabel 行=${newColumn.childCount} 大面板=${DockBus.bigPanelHeightDp}dp"
            )
        }
        // 上一次的淡出还没结束又来了新内容：撤销淡出，沿用这扇窗
        cancelHideAnimation()
        val c = column
        val r = root
        if (c == null || r == null) {
            attach(newColumn)
            return
        }
        // 不再「清空旧列 → 瞬间塞新列」：新消息刷新时旧胶囊会直接消失一下。
        // 这里让旧列 280ms 淡出，新列叠在同一位置 280ms 淡入，消掉那一帧闪动。
        contentAnimator?.cancel()
        contentAnimator = null
        val lp = (c.layoutParams as? FrameLayout.LayoutParams)?.let {
            FrameLayout.LayoutParams(it)
        } ?: FrameLayout.LayoutParams(
            capsuleWidth(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )
        newColumn.alpha = 0f
        r.addView(newColumn, lp)
        column = newColumn
        params?.let {
            // 撤回行在屏幕正中，换回正常层时必须归位到面板顶，
            // 否则恢复出来的小胶囊整列停在屏幕中间（1.03.34 里没有这段偏移）
            if (!shredding) it.y = panelY()
            runCatching { relayout() }
        }

        if (!CapsuleAnimator.ENABLED) {
            // 动画关闭：新列直接可见，旧列直接摘掉，不留交叉淡变
            runCatching { r.removeView(c) }
            newColumn.alpha = 1f
            contentAnimator = null
            resetAutoHide()
            tapExitStarted = false
            return
        }

        if (layerSwitch) {
            // 层切换（应用↔联系人）：旧列逐行右出飞出，新列晚半拍从屏外左入，轻微叠化。
            // 普通新消息刷新仍走下面的交叉淡变，不重播这套横向进出。
            // 注意：newColumn 在上一段被置成了 alpha=0（给交叉淡变用的），这里必须放开，
            // 否则行都动完了整个列还是透明的——表现就是「只剩一层空白模糊，没有内容」。
            newColumn.alpha = 1f
            val oldRows = (0 until c.childCount).map { c.getChildAt(it) }
            val newRows = (0 until newColumn.childCount).map { newColumn.getChildAt(it) }
            val toX = context.resources.displayMetrics.widthPixels.toFloat()
            val fromX = -(capsuleWidth() + dp(CapsuleSwipe.ENTER_FROM_GAP_DP)).toFloat()
            for (nr in newRows) { nr.alpha = 0f; nr.translationX = fromX }
            // 旧列从第 0 帧起走快照底，不再每帧给移动中的行下发磨砂区域
            markExiting(oldRows)
            val outAnim = cascade(
                rows = oldRows,
                baseDelay = 0L,
                rowMs = CapsuleSwipe.PANEL_EXIT_MS,
                onRow = { row, f ->
                    row.translationX = toX * f
                    // 退场曲线统一到 CapsuleAnimator.exitAlpha（前 30% 不淡、再二次缓出）：
                    // 以前这里是手写的 1→0.70→0.16→0 三段直线，和拆窗行同屏就是两套淡法。
                    row.alpha = CapsuleAnimator.exitAlpha(f)
                },
                onEnd = { runCatching { r.removeView(c) } }
            )
            // 新列不再等旧列飞出半拍（115ms）才起跑，错峰也从 90ms 收到 45ms：
            // 4 行换层从 705ms 缩到 455ms。旧列照旧右出，新旧在同一位置叠化。
            val inAnim = cascade(
                rows = newRows,
                baseDelay = 0L,
                rowMs = CapsuleSwipe.PANEL_ENTER_MS,
                staggerMs = CapsuleSwipe.PANEL_STAGGER_MS,
                onRow = { row, f ->
                    row.translationX = fromX * (1f - f)
                    row.alpha = CapsuleAnimator.enterAlpha(f)
                },
                onEnd = {
                    for (nr in newRows) { nr.alpha = 1f; nr.translationX = 0f }
                    contentAnimator = null
                }
            )
            contentAnimator = inAnim
            outAnim.start()
            inAnim.start()
            resetAutoHide()
            return
        }

        val fadeOut = CapsuleAnimator.fadeOut(
            view = c,
            fromAlpha = 1f,
            onEnd = { runCatching { r.removeView(c) } }
        )
        val fadeIn = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            interpolator = android.view.animation.DecelerateInterpolator(1.4f)
            addUpdateListener { newColumn.alpha = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    newColumn.alpha = 1f
                    contentAnimator = null
                }
            })
        }
        contentAnimator = fadeIn
        fadeOut.start()
        fadeIn.start()
        resetAutoHide()
    }

    private fun attach(newColumn: LinearLayout) {
        // 上一轮碎纸没归位（窗被摘/换层打断）：先强制收尾再挂新窗，
        // 否则 hide() 会被「碎纸中」挡住，旧窗留在屏上、新窗再挂一层。
        forceDropShred("attach 前")
        sweepPanelWindows("attach 前")
        cancelHideAnimation()
        detachShredOverlay()
        // hide(animate=false) 在 root 为空时会把 sharedTimer 清成 false；
        // 先记住，attach 完成后恢复，否则首帧面板会退回自己的 5 秒计时，
        // 和大胶囊不在同一个 CapsuleCountdown 组里。
        val sharedBefore = sharedTimer
        hide(animate = false)
        val container = SwipeFrame(context).apply {
            clipChildren = false
            clipToPadding = false
        }
        container.addView(newColumn, FrameLayout.LayoutParams(
            capsuleWidth(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        ))
        val p = WindowManager.LayoutParams(
            context.resources.displayMetrics.widthPixels,   // 满屏宽：胶囊才能整条滑出去
            WindowManager.LayoutParams.WRAP_CONTENT,
            // 2038 在 SystemUI 里被证明能加（音乐胶囊就是这个类型）；2041 等系统栏专用类型
            // 在 Flyme 上会被拒，宿主画面板时不能拿它当首选
            if (systemWindow) 2038 else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 身份标记：无障碍窗口表靠 title 认自己（见 HostRowWindow 同名改动）。
            // 面板是满屏宽的，形状同样能骗过实况判据，必须打标。
            title = "bubblecapsule_panel"
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = panelY()
            if (systemWindow) {
                runCatching { token = android.os.Binder() }
                runCatching {
                    WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(this)
                }
                runCatching {
                    val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
                    field.isAccessible = true
                    field.setInt(this, field.getInt(this) or 0x01000000)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
            }
        }

        // 撤回胶囊不要窗级模糊：一整块糊底会把文字压得看不清，还留一圈光晕
        val plainWindow = undoMode
        // 真模糊判定口径和大胶囊一致：磨砂开关开 + 系统跨窗模糊启用 + 探针没判死
        val glassOn = !plainWindow && GlassStyle.enabled(context)
        val crossBlur = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled()
        }.getOrElse { false }
        // App 本地面板一扇 Dialog 装多行，窗级模糊只认窗口整体轮廓：
        // 把 N 个圆角矩形塞进一个 Path，系统会并成一整块矩形 —— 屏上就是「一大块磨砂背景盘」，
        // 行间的 6dp 缝和圆角外全被糊进去。所以本地面板不再用窗级真模糊，
        // 逐行改走快照玻璃（和大胶囊自绘同一套材质，每行一枚独立胶囊）。
        panelRealBlur = false
        blurWhy = "本地面板不用窗级模糊（多行会并成一块板）；磨砂=$glassOn 跨窗=$crossBlur 探针=${BlurProbe.state}"
        // 开关只在这里读一次：宿主 onPreDraw 每帧都会过，不能每帧读 SharedPreferences。
        rowRegionsOn = systemWindow && GlassStyle.enabled(context) && GlassStyle.rowRegions(context)
        val blurPx = (GlassStyle.radiusDp(context) * context.resources.displayMetrics.density).toInt()

        // App 本地面板走 Dialog：只有真 Window 能挂 setBackgroundBlurRadius。
        // 宿主**不走 Dialog**：Dialog 的 decor 会带主题底，真机上就是顶上一条白带 + 底部一块黑；
        // 宿主的逐行区域改从内容根 View 反查 SurfaceControl（见 RowBlurRegions.applyOn）。
        val dlg = if (systemWindow || plainWindow) null else runCatching {
            val d = Dialog(context, R.style.CapsuleDialog)
            val w = d.window ?: return@runCatching null
            w.setType(p.type)
            w.addFlags(p.flags)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
            w.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            // 真模糊：窗背景只给轮廓（透明，不填色），模糊区域按这些轮廓裁；着色归各行自己画。
            // 轮廓逐行给（N 个圆角矩形塞一个 Path），行间那 6dp 缝就不进模糊区。
            // 兜底：窗背景透明，行背景自己叠快照/纯色，和旧 WM 路径一致。
            // 宿主承载时**不要**挂 blockOutline：那是「一窗一个凸轮廓」的老路，糊出来就是
            // 一整块板，还会跟逐行 setBlurRegions 抢。宿主只留透明窗底，模糊完全交给区域。
            w.setBackgroundDrawable(
                if (systemWindow) ColorDrawable(Color.TRANSPARENT)
                else if (panelRealBlur) GlassStyle.blockOutline(dp(CAPSULE_H) / 2f) { panelBands() }
                else ColorDrawable(Color.TRANSPARENT)
            )
            if (!systemWindow && panelRealBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // show 前 ViewRootImpl 没就绪：抛 NPE 属预期，show 后再设一次才是判定依据
                runCatching { w.setBackgroundBlurRadius(blurPx) }
            }
            d.setContentView(container)
            w.attributes = p
            d.show()
            if (!systemWindow && panelRealBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { w.setBackgroundBlurRadius(blurPx) }
            }
            d
        }.getOrElse { null }

        var ok = false
        if (dlg != null) {
            dialog = dlg
            ok = true
        } else {
            ok = runCatching { wm.addView(container, p) }.isSuccess
        }
        if (!ok) return
        // 两种建窗方式都要登记：Dialog 失败回退 wm.addView 时也不能漏账
        RowWindowRegistry.register(
            this,
            if (bigMode) "宿主大胶囊" else "注入面板",
            if (bigMode) "big_panel" else "面板",
            role = if (bigMode) "BIG_PANEL" else "INJECT_PANEL",
            kind = if (bigMode) "HOST_WINDOW" else if (systemWindow) "HOST_PANEL" else "APP_PANEL"
        ) {
            hide(animate = false, reason = "登记表清退")
        }
        liveWindows.add(container to p)
        root = container
        IslandTapDiag.recordEvent(
            context, "GLASS", if (bigMode) "宿主大胶囊" else "小面板", "InboxPanel",
            "承载=${if (dialog != null) "Dialog" else "WM悬浮窗"} 真模糊=${panelRealBlur} 跨窗=$crossBlur" +
                if (bigMode) " 行=${newColumn.childCount}" else ""
        )
        LiveReserve.observe(reserveHook)
        ConfigWatch.observe(context, reserveHook)
        if (!bigMode) DockBus.setSmallPanelVisible(true, "hostview")
        // 行是异步量出来的：布局一落定就按真实行位重挂轮廓（签名没变时是空转）
        container.viewTreeObserver.addOnGlobalLayoutListener { applyPanelOutline() }
        container.post { applyPanelOutline(force = true) }
        sharedTimer = sharedBefore
        IslandTouchRegion.attach(container)
        column = newColumn
        params = p
        // 真模糊状态到这里才确定：按它把这一列的行底重刷一遍，别让首帧那块纯色深板留在屏上
        repaintColumnRows(newColumn)
        // 宿主逐行区域：每帧绘制前用行的真实位置重下。入场、退场、横滑、补位
        // 共用这一条，不再为每种动画单独 clear/重贴，避免漏一帧就留残影。
        container.viewTreeObserver.addOnPreDrawListener(rowRegionPreDraw)
        container.post { syncRowRegions(force = true) }
        // 大胶囊纵向拖动时整组联动：面板跟着同一偏移平移，松手一起回弹
        DockBus.panelGroupDrag = { applyGroupDrag(it) }
        DockBus.panelGroupRelease = { releaseGroupDrag() }
        resetAutoHide()
        // 展开口径：所有小胶囊从上到下依次左入；大胶囊在上面时它会先走 90ms
        animateRowsInFromLeft()
    }

    /**
     * 联系人层来了本应用的新消息：大胶囊先入场，随后在最底部新增这一行。
     * 只动最后一行，不把整列重新闪一遍。
     */
    fun animateBottomRowIn() {
        val c = column ?: return
        val last = if (c.childCount > 0) c.getChildAt(c.childCount - 1) else null
        if (last == null) return
        if (!CapsuleAnimator.ENABLED) {
            last.alpha = 1f
            last.translationX = 0f
            last.translationY = 0f
            return
        }
        // 面板在屏时新来一行：和大胶囊新增行完全同一条入场（左侧 16dp + 同一段 alpha 曲线）。
        // 以前这里是「从下方 54dp 上浮 + 先给列补底边占位」——同一个事件在大胶囊是左入、
        // 在小面板是上浮，两条承载看起来不是一个动画。窗口是 wrap_content，行加进列里
        // 下一帧就会把窗撑高，头几帧 alpha 还在 0.1 以下，裁不到看得见的部分。
        val fromX = -(capsuleWidth() + dp(CapsuleSwipe.ENTER_FROM_GAP_DP)).toFloat()
        last.translationX = fromX
        last.translationY = 0f
        last.alpha = 0f
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.ENTER_MS
            interpolator = android.view.animation.DecelerateInterpolator(1.55f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                last.translationX = fromX * (1f - f)
                last.alpha = CapsuleAnimator.enterAlpha(f)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    last.alpha = 1f
                    last.translationX = 0f
                }
            })
            start()
        }
    }

    /** 面板换层（应用层→联系人层/新消息刷新）后，把 action 重新挂回共享计时 */
    private fun refreshSharedTimer() {
        // 宿主面板的时钟在 App 进程，宿主自己绝不能注册 panelAction：
        // 否则同一块面板会有两把闸门，按住只停得住其中一把。
        if (systemWindow || !sharedTimer || !isShowing()) return
        CapsuleCountdown.showPanel(
            this,
            { hide("计时") },
            IslandPrefs.load(context).messageDwellMs
        )
    }

    /** 撤回恢复后：把共享计时当成全新一次露面，清掉旧 session/硬顶，重新数满整段 */
    fun restartSharedTimerFresh() {
        // 宿主面板的 action 在 App 进程注册，这里同样不能生成第二把闸门。
        if (systemWindow || !isShowing()) return
        sharedTimer = true
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
        CapsuleCountdown.showPanelFresh(
            this,
            { hide("计时") },
            IslandPrefs.load(context).messageDwellMs
        )
    }

    private fun resetAutoHide(fresh: Boolean = false) {
        // B：整组已经由 CapsuleCountdown 管，面板不再自己排 5 秒；
        // 注入面板即使 bind 漏了，也不允许再起第二把本地闸门。
        if (usesSharedTimer()) {
            autoHideRunnable?.let { handler.removeCallbacks(it) }
            autoHideRunnable = null
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        // 手指按住再松手 = 从零重新数满，和共享计时 touchUp 同一语义；
        // 普通内容刷新仍沿用原 5 秒窗口，避免导航每秒一条把面板永远顶住
        if (fresh || shownAt == 0L) shownAt = now
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        val elapsed = now - shownAt
        val delay = if (fresh) 5000L else (5000L - elapsed).coerceIn(1200L, 5000L)
        autoHideRunnable = Runnable { hide("5秒自动") }
        handler.postDelayed(autoHideRunnable!!, delay)
    }

    fun hide(reason: String = "手动") = hide(animate = true, reason = reason)

    /**
     * 强制摘窗：把撤回保护期一起清掉，再走同步摘窗。
     *
     * 交给宿主时用的就是这个 —— 以前用的是普通 hide("交给宿主")，只要上一轮刚清空过
     * （undoGuardUntil 还在 5 秒保护期里），hide 会被保护直接挡回去，本地面板那扇窗
     * 就留在屏上；里面的行已经没了，只剩窗级模糊那块底色，看着就是面板第一条位置
     * 一条没有内容的浅色板。
     */
    fun forceHide(reason: String = "强制摘窗") {
        undoGuardUntil = 0L
        if (root == null && liveWindows.isEmpty() && dialog == null) return
        hiding = false
        hide(animate = false, reason = reason)
    }

    /**
     * 收起口径：所有小胶囊从上到下依次右出（上面有大胶囊时晚 70ms 起跑），
     * 全部出完再摘窗。手动切换内容（attach）用 animate=false，避免切一层也闪一下。
     */
    /** 面板开始收起（行要右出）前回调：只在逐行区域未接管时由宿主兜底清理 */
    var onExitStart: (() -> Unit)? = null

    fun hide(animate: Boolean, reason: String = if (animate) "手动" else "换层", fadeOut: Boolean = false) {
        if (hiding) return
        // 拖动中被收起：先把撑大的窗缩回去，别留一扇半屏高的透明窗挡触摸
        handler.removeCallbacks(dragSettle)
        HostBigCapsule.setDragging(false)
        endDragWindow()
        // 碎纸进行中：整组到点也不许收，否则窗户被摘掉、碎片跟着一起没了
        if (shredding) {
            IslandTapDiag.recordEvent(context, "SKIP", "小胶囊面板", "InboxPanel", "碎纸中挡住收起 原因=$reason")
            return
        }
        // 撤回胶囊在屏的 5 秒里，别被整组倒计时/宿主中继顺手收掉（用户自己关的不挡）
        if (undoGuardUntil > 0L &&
            android.os.SystemClock.uptimeMillis() < undoGuardUntil &&
            reason != "撤回超时" && reason != "手动" && reason != "清空"
        ) {
            IslandTapDiag.recordEvent(context, "SKIP", "撤回胶囊", "InboxPanel", "挡住收起 原因=$reason")
            // 防护期一过自动补收：万一换层没走到 present，也不会一直挂在屏上
            val wait = (undoGuardUntil - android.os.SystemClock.uptimeMillis()).coerceAtLeast(120L)
            handler.postDelayed({ if (root != null && !hiding) hide(animate, reason) }, wait + 60L)
            return
        }
        releasePausedTouchIfNeeded()
        CapsuleCountdown.hidePanel(this)
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
        panelAnimator?.cancel()
        panelAnimator = null
        enterAnimator?.cancel()
        enterAnimator = null
        contentAnimator?.cancel()
        contentAnimator = null
        val targets = liveWindows.toList()
        if (targets.isEmpty() && root == null) {
            shownAt = 0L
            sharedTimer = false
            return
        }
        IslandTapDiag.recordEvent(
            context, "HIDE", "小胶囊面板", "InboxPanelView",
            "原因=$reason 层=$layerLabel"
        )
        hiding = true
        // 正常路径由 pre-draw 把区域跟着行一起带出去；这里只给未接管区域的老路径兜底。
        runCatching { onExitStart?.invoke() }
        // 手势收起：整扇窗原地淡出（用户口径 12-07：手势一律淡出，不接右出）
        if (fadeOut) {
            fadeOutPanel()
            return
        }
        if (!animate || root == null || fadeOnlyOut) {
            hideNow()
            return
        }
        // 撤回胶囊独立成层：只做原地淡出（12-07 口径），不参与小面板的自上而下右出
        if (undoMode) {
            fadeOutUndo()
            return
        }
        // 收起的口径：所有小胶囊从上到下依次右出，上面有大胶囊时它先走
        animateRowsOutToRight()
    }

    /** 撤回胶囊原地淡入：不左入、不位移，只把 alpha 从 0 拉满 */
    private fun fadeInUndo() {
        val r = root ?: return
        undoFadeAnimator?.cancel()
        undoFadeAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            r.alpha = 1f
            return
        }
        r.alpha = 0f
        undoFadeAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXIT_MS
            addUpdateListener { a -> r.alpha = (a.animatedValue as Float).coerceIn(0f, 1f) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    undoFadeAnimator = null
                    r.alpha = 1f
                }
            })
            start()
        }
    }

    /** 撤回胶囊原地淡出：跑完才摘窗，不做右出位移 */
    private fun fadeOutUndo() {
        val r = root
        undoFadeAnimator?.cancel()
        undoFadeAnimator = null
        if (r == null || !CapsuleAnimator.ENABLED) {
            hideNow()
            return
        }
        val from = if (r.alpha > 0f) r.alpha else 1f
        undoFadeAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXIT_MS
            addUpdateListener { a ->
                r.alpha = (from * (1f - (a.animatedValue as Float))).coerceIn(0f, 1f)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    undoFadeAnimator = null
                    hideNow()
                }
            })
            start()
        }
    }

    private var panelFadeAnimator: android.animation.ValueAnimator? = null

    /** 手势收起：整扇窗原地淡出 + 上浮 28dp，跑完再摘窗，不做右出位移 */
    private fun fadeOutPanel() {
        val r = root
        if (r == null || !CapsuleAnimator.ENABLED) {
            hideNow()
            return
        }
        val from = if (r.alpha > 0.02f) r.alpha else 1f
        panelFadeAnimator?.cancel()
        panelFadeAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                r.alpha = (from * (1f - f)).coerceIn(0f, 1f)
                r.translationY = -dp(28) * f
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    panelFadeAnimator = null
                    r.alpha = 0f
                    hideNow()
                }
            })
            start()
        }
    }

    private fun cancelHideAnimation() {
        // 先清 hiding 再 cancel：ValueAnimator.cancel 也会回调 onAnimationEnd，
        // 而 fadeOutPanel 的 onEnd 会去 hideNow()；顺序反了就会把窗直接摘掉
        hiding = false
        undoFadeAnimator?.cancel()
        undoFadeAnimator = null
        panelFadeAnimator?.cancel()
        panelFadeAnimator = null
        root?.translationY = 0f
        val anim = hideAnimator
        hideAnimator = null
        fadeOnlyOut = false
        groupAnimator?.cancel()
        groupAnimator = null
        column?.let { col ->
            for (i in 0 until col.childCount) {
                col.getChildAt(i).translationX = 0f
                col.getChildAt(i).alpha = 1f
            }
        }
        anim?.cancel()
        root?.alpha = 1f
    }

    private fun hideNow() {
        undoFadeAnimator?.cancel()
        undoFadeAnimator = null
        detachShredOverlay()
        runCatching { LiveReserve.unobserve(reserveHook) }
        runCatching { ConfigWatch.unobserve(reserveHook) }
        // 被 cancelHideAnimation() 取消的淡出不能顺手把面板摘掉
        if (!hiding) {
            hideAnimator = null
            return
        }
        // 摘窗前收掉最后的逐行区域；退场过程中由 pre-draw 跟着行飞，不提前清。
        stopRowRegions()
        hideAnimator = null
        enterAnimator?.cancel()
        enterAnimator = null
        contentAnimator?.cancel()
        contentAnimator = null
        panelAnimator?.cancel()
        panelAnimator = null
        groupAnimator?.cancel()
        groupAnimator = null
        val targets = liveWindows.toList()
        liveWindows.clear()
        var failed = 0
        if (dialog != null) {
            // Dialog 路径：直接 dismiss 摘窗，不走 WM removeView
            val d = dialog
            val decor = d?.window?.decorView
            // 先撤窗级模糊与轮廓底：BlurredBackgroundDrawable 持有自己的表面，
            // 不随 Dialog 销毁时会在屏上留一块糊板（宿主/本地路径都可能中）
            runCatching { d?.window?.setBackgroundBlurRadius(0) }
            runCatching { d?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
            val ok = runCatching { d?.dismiss() }.isSuccess
            if (!ok && decor != null) {
                runCatching { wm.removeViewImmediate(decor) }
            } else if (decor != null) {
                // dismiss 只是排了移除任务：晚一拍复查，表面还挂载就强摘
                handler.postDelayed({
                    if (decor.isAttachedToWindow) {
                        IslandTapDiag.recordEvent(
                            context, "SWEEP", "面板表面强摘", "InboxPanel",
                            "decor 仍挂载 → removeViewImmediate"
                        )
                        runCatching { wm.removeViewImmediate(decor) }
                    }
                }, 400L)
            }
            dialog = null
            RowWindowRegistry.unregister(this)
        } else {
            for ((view, p) in targets) {
                // 先压成 1px、透明、不可触摸：万一 removeView 被系统拒绝，也不会再盖着应用留残影
                runCatching {
                    p.alpha = 0f
                    p.width = 1
                    p.height = 1
                    p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    wm.updateViewLayout(view, p)
                }
                if (!runCatching { wm.removeViewImmediate(view) }.isSuccess) failed++
            }
        }
        root = null
        column = null
        columnLayer = ""
        appRowKeys.clear()
        contactRowKeys.clear()
        params = null
        shownAt = 0L
        sharedTimer = false
        DockBus.setSmallPanelVisible(false, "hostview")
        DockBus.panelGroupDrag = null
        DockBus.panelGroupRelease = null
        // 面板收起：花朵态旧窗回到固定落位（防止它停在让位时挪过去的半空）
        DockBus.onPanelClosed?.invoke()
        groupDragActive = false
        hiding = false
        releasePausedTouchIfNeeded()
        pausedByTouch = false
        touchActive = false
        fadeOnlyOut = false
        undoMode = false
        clearPending = false
        pendingColumn = null
        pendingLayerLabel = ""
        outlineSig = ""
        if (failed > 0) {
            IslandTapDiag.record(context, "面板收起 remove 失败=$failed")
        }
        IslandTapDiag.recordEvent(
            context, "SWEEP", "窗清点", "InboxPanel",
            "reason=收起后 活窗=${liveWindows.size} remove失败=$failed"
        )
        // 我们的窗口已经摘掉了，这时候截屏才不会把胶囊自己拍进快照里
        // 系统真模糊实测可用时不抓：胶囊不吃快照，这一张纯浪费
        if (GlassStyle.enabled(context) && BlurProbe.state != BlurProbe.WORKS) {
            GlassSnapshot.refreshAfterHide(context)
        }
    }

    /** 面板展开：所有小胶囊从上到下依次左入；大胶囊在上面就先走，这里晚 90ms 起跑 */
    fun animateRowsInFromLeft() {
        val c = column ?: return
        val rows = (0 until c.childCount).map { c.getChildAt(it) }
        if (rows.isEmpty()) return
        if (undoMode) {
            for (r in rows) { r.alpha = 1f; r.translationX = 0f }
            return
        }
        // 起跑点统一问 EntryQueue：大胶囊这一波 N 颗，面板第一条接在第 N*90 之后；
        // 没有大胶囊时退回固定 90ms。以前读一次性的 panelEntryDelayMs，谁先写谁生效。
        val hostLead = hostEntryLeadMs
        hostEntryLeadMs = 0L
        // 大胶囊四行是同一个窗口里的第一层，不应该再等小面板的 90ms 级联；
        // 首行 0ms 起跑，后面按 90ms 递进。
        // 没有大胶囊要排队（点花直接展面板）就不再空等一拍：以前固定等 45~90ms，
        // 屏上什么都没有，看着像「点完没反应」。真有大胶囊入场时 hostLead/EntryQueue 会给正数。
        val lead = if (bigMode) 0L else hostLead.takeIf { it > 0L }
            ?: EntryQueue.panelLeadMs().takeIf { it > 0L }
            ?: CapsuleSwipe.PANEL_LEAD_MS
        val startElapsed = if (bigMode) hostEnterStartElapsed.also { hostEnterStartElapsed = 0L } else 0L
        android.util.Log.d(
            "DynamicIsland",
            "链路 HOSTENTRY 面板级联 lead=${lead}ms 宿主带=${hostLead}ms 行=${rows.size}"
        )
        IslandTapDiag.recordEvent(
            context, "ENTRY", if (bigMode) "宿主大胶囊" else "宿主小面板", "InboxPanelView",
            "逐行左入 lead=${lead}ms 行=${rows.size} 间隔=${CapsuleSwipe.CASCADE_STAGGER_MS}ms " +
                "方向=左入"
        )
        runRowEnter(rows, lead, startElapsed)
    }

    /** 逐行左入：入场 alpha 走 CapsuleAnimator.enterAlpha（0.18 起步，不从 0 黑一下）。 */
    private fun runRowEnter(rows: List<View>, lead: Long, startElapsedMs: Long = 0L) {
        if (rows.isEmpty()) return
        // 上一波还没跑完：先把在屏行拍回终态，避免 addView 后停在半透明
        groupAnimator?.cancel()
        groupAnimator = null
        column?.let { c ->
            for (i in 0 until c.childCount) {
                val r = c.getChildAt(i)
                r.alpha = 1f
                r.translationX = 0f
            }
        }
        if (!CapsuleAnimator.ENABLED) {
            for (r in rows) { r.alpha = 1f; r.translationX = 0f }
            return
        }
        // 起跑点 = 左侧 16dp，和大胶囊 rowEnter / CapsuleRowWindow.enterIn /
        // API 行窗 enterIn 完全同一口径
        val fromX = -(capsuleWidth() + dp(CapsuleSwipe.ENTER_FROM_GAP_DP)).toFloat()
        for (r in rows) {
            r.alpha = 0f
            r.translationX = fromX
        }
        // 总时长：最后一颗起跑 + 一颗的行程。交接时如果 App 已经跑完了，就直接落到终态，别再补一遍
        val rowMs = if (bigMode) CapsuleSwipe.ENTER_MS else CapsuleSwipe.PANEL_ENTER_MS
        val stagger = if (bigMode) CapsuleSwipe.CASCADE_STAGGER_MS else CapsuleSwipe.PANEL_STAGGER_MS
        val total = lead + (rows.size - 1).coerceAtLeast(0) * stagger + rowMs
        if (startElapsedMs >= total) {
            for (r in rows) { r.alpha = 1f; r.translationX = 0f }
            groupAnimator = null
            root?.invalidate()
            return
        }
        groupAnimator = cascade(
            rows = rows,
            baseDelay = lead,
            rowMs = rowMs,
            staggerMs = stagger,
            onRow = { row, f ->
                row.translationX = fromX * (1f - f)
                row.alpha = CapsuleAnimator.enterAlpha(f)
            },
            onEnd = {
                for (r in rows) {
                    r.alpha = 1f
                    r.translationX = 0f
                }
                groupAnimator = null
                root?.invalidate()
            }
        )
        groupAnimator?.start()
        if (startElapsedMs > 0L) {
            // 从 App 已经演到的那一帧接着跑：两边曲线、时长、间隔都是同一套，这一帧画面对得上
            groupAnimator?.currentPlayTime = startElapsedMs.coerceIn(0L, total)
        }
    }

    /**
     * 面板收起：所有胶囊从上到下依次右出，全部出完再摘窗。
     * 宿主大胶囊四行按 0/60/120/180ms；小面板仍然「上面有大胶囊时晚 70ms」。
     */
    private fun animateRowsOutToRight() {
        val c = column
        if (c == null || root == null) {
            hideNow()
            return
        }
        val rows = (0 until c.childCount).map { c.getChildAt(it) }
        if (rows.isEmpty()) {
            hideNow()
            return
        }
        groupAnimator?.cancel()
        groupAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            hideNow()
            return
        }
        // 宿主大胶囊四行：0 / 60 / 120 / 180ms 依次右出，不跟小面板的 70ms 领跑；
        // 小面板仍然保持原来「上面有大胶囊时晚 70ms」的口径。
        val base = if (bigMode) 0L
        else if (DockBus.bigCapsuleAbove) CapsuleSwipe.CASCADE_STAGGER_MS else 0L
        // 一步挪到屏幕右边界之外，中途被窗口裁掉才像「飞出屏幕」
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        // 整面板右出同理：退场行从第 0 帧起走快照底（见 markExiting）
        if (systemWindow) markExiting(rows)
        groupAnimator = cascade(
            rows = rows,
            baseDelay = base,
            rowMs = CapsuleSwipe.EXIT_MS,
            staggerMs = if (bigMode) 60L else CapsuleSwipe.CASCADE_STAGGER_MS,
            onRow = { row, f ->
                row.translationX = toX * f
                row.alpha = CapsuleAnimator.exitAlpha(f)
            },
            onEnd = { hideNow() }
        )
        groupAnimator?.start()
    }

    private fun cascade(
        rows: List<View>,
        baseDelay: Long,
        rowMs: Long,
        onRow: (View, Float) -> Unit,
        onEnd: () -> Unit,
        // 入场 90ms（CASCADE_STAGGER_MS）、退场 60ms（EXIT_STEP_MS）：以前内部写死 80，
        // 注入面板的退场比拆窗行慢一倍
        staggerMs: Long = CapsuleSwipe.EXIT_STEP_MS
    ): android.animation.ValueAnimator {
        val stagger = staggerMs
        val total = baseDelay + (rows.size - 1).coerceAtLeast(0) * stagger + rowMs
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = total
            interpolator = null
            addUpdateListener { a ->
                val elapsed = (a.animatedValue as Float) * total
                rows.forEachIndexed { i, row ->
                    val local = ((elapsed - baseDelay - i * stagger) / rowMs).coerceIn(0f, 1f)
                    onRow(row, local)
                }
            }
        }
        var cancelled = false
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationCancel(animation: android.animation.Animator) {
                cancelled = true
            }

            // cancel() 也会回调 onAnimationEnd：被打断的右出不能顺手把窗口摘掉
            override fun onAnimationEnd(animation: android.animation.Animator) {
                if (!cancelled) onEnd()
            }
        })
        return anim
    }

    fun destroy() = hide()

    // ---------------------------------------------------------------- 手势

    /** 只作为布局容器：纵向手势在每条收纳条自己身上处理 */
    private inner class SwipeFrame(ctx: Context) : FrameLayout(ctx)

    /**
     * 单枚收纳条 = 大胶囊同一套手感：
     * 上划整个面板跟手往上走 + 同步淡出，松手净上滑过 110dp×0.4（≈44dp）才收起；
     * 没到阈值、或划上去又划回来，140ms 弹回原位；下划带阻尼。
     * 轻点＝点击行为；左右滑＝删除那一条（滑出屏幕 + 淡出，下面的补位）。
     */
    private fun attachPillGestures(
        col: LinearLayout,
        pill: View,
        onTap: () -> Unit,
        onSwipeDelete: (() -> Boolean)? = null,
        onClearAll: (() -> Unit)? = null,
        /** false：这一行钉在原地，上划/下划都不许带走窗口（撤回胶囊用） */
        movable: Boolean = true
    ) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val clearAll = onClearAll
        // 和播放胶囊共用同一个「上滑回缩 / 左右滑」开关
        val swipeEnabled = IslandPrefs.load(context).mediaSwipe
        var downX = 0f
        var downY = 0f
        var moved = false

        var horizontal = false
        var vertical = false
        var clearArmed = false
        var longPress: Runnable? = null
        pill.setOnTouchListener touch@{ v, event ->
            val p = params
            val r = root
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchActive = true
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "小胶囊面板", "InboxPanelView",
                        "DOWN 层=$layerLabel"
                    )
                    downX = event.rawX
                    downY = event.rawY
                    moved = false
                    horizontal = false
                    vertical = false
                    clearArmed = false
                    clearPending = false
                    longPress?.let { handler.removeCallbacks(it) }
                    longPress = null
                    // 长按清空已去掉：按住不动和单点太容易混淆，删除只走「左右划一行 / 下划清空」
                    panelDragStartY = p?.y ?: 0
                    // 和音乐岛一样：按住任意一条胶囊都暂停整组，松手从零重数
                    if (usesSharedTimer() && root != null) {
                        CapsuleCountdown.touchDown()
                        pausedByTouch = true
                        // 宿主那边的消息胶囊也暂停，别只停 App 这一组
                        IslandBridge.capsuleTimer(
                            context,
                            IslandBridge.CAPSULE_EVENT_DOWN,
                            IslandPrefs.load(context).messageDwellMs,
                            true
                        )
                    }
                    // 按住收纳条时不跑 5 秒自动收，松手再重新计时
                    autoHideRunnable?.let { handler.removeCallbacks(it) }
                    panelAnimator?.cancel()
                    r?.alpha = 1f
                    v.translationX = 0f
                    v.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    // 纵向门槛 2dp：快速一划也能马上进入跟手态，不会「还没跟上就已经消失」
                    if (!moved && (abs(dx) > slop || abs(dy) > dp(2).toFloat())) {
                        moved = true
                        longPress?.let { handler.removeCallbacks(it) }
                        longPress = null
                        if (swipeEnabled) {
                            horizontal = abs(dx) > abs(dy)
                            vertical = movable && !horizontal
                        }
                    }
                    if (moved && horizontal) {
                        // 行在窗内横移，模糊区域不会跟：先撤磨砂层，停稳再重下
                        noteRowsMotion()
                        // 跟手：位置跟随手指，透明度按 160dp 参照最多淡一半（大小胶囊同一口径）
                        v.translationX = dx
                        // 比例在 RowGesture（和大胶囊/小面板同一份），别再手写一遍 160dp × 0.5
                        v.alpha = RowGesture.followAlpha(true, context.resources.displayMetrics.density, dx)
                    } else if (moved && vertical && p != null && r != null) {
                        // 下划加阻尼，上划完整跟手；淡出比例和位移一起走，和大胶囊一致
                        val eff = if (dy > 0f) dy * 0.7f else dy
                        val nextY = (panelDragStartY + eff).toInt()
                        if (abs(nextY - p.y) > dp(40)) traceY("手势跟手", p.y, nextY)
                        p.y = nextY
                        val up = if (dy < 0f) dy else 0f
                        r.alpha = if (dy > 0f) {
                            // 下划是「扔掉」方向：跟着淡一点，过了 72dp 给一次震动再松手就清空
                            val f = (dy / clearDownPx().toFloat()).coerceIn(0f, 1f)
                            if (f >= 1f && !clearArmed && clearAll != null) {
                                clearArmed = true
                                // 过阈值这一刻就锁定：之后任何换列/避让/回弹都不许把窗从手指位置挪走
                                clearPending = true
                                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                                val rows = column?.childCount ?: 0
                                runCatching {
                                    android.widget.Toast.makeText(
                                        context, "松手清空 $rows 条消息",
                                        android.widget.Toast.LENGTH_SHORT
                                    ).show()
                                }
                                IslandTapDiag.recordEvent(
                                    context, "CLICK", "下划到位", "InboxPanel",
                                    "行=$rows 阈值=${clearDownPx()}"
                                )
                            } else if (f < 0.8f && clearArmed) {
                                // 又划回去了：下一次过线重新提示，同时解除锁定
                                clearArmed = false
                                clearPending = false
                            }
                            1f - f * 0.35f
                        } else {
                            RowGesture.followAlpha(false, context.resources.displayMetrics.density, up)
                        }
                        runCatching { relayout() }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    touchActive = false
                    // 解暂停必须放在所有 return 之前：碎纸、长按清空这两条分支都是直接 return，
                    // 放在后面就会留下 paused=true，整组从此不再自动回缩。
                    if (pausedByTouch) {
                        pausedByTouch = false
                        val d = IslandPrefs.load(context).messageDwellMs
                        CapsuleCountdown.touchUp(d)
                        IslandBridge.capsuleTimer(
                            context,
                            IslandBridge.CAPSULE_EVENT_UP,
                            d,
                            true,
                            CapsuleCountdown.deadlineFor(d)
                        )
                    }
                    longPress?.let { handler.removeCallbacks(it) }
                    longPress = null
                    // 碎纸已启动：窗已经被撑成满屏、旧列已摘，
                    // 这时任何回弹/点击处理都会把满屏窗拖走，碎片跟着整体位移
                    if (shredding) return@touch true
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "小胶囊面板", "InboxPanelView",
                        "UP cancel=$cancel moved=$moved 层=$layerLabel"
                    )
                    if (!moved && !cancel) {
                        // 用户点的是当前这一条：丢掉等会儿要换的新列，交给 onTap 决定下一层。
                        // onTap 会换列/关窗，不能在 ACTION_UP 的派发过程中直接改 View 树，
                        // 否则旧列被移除时系统会补一个 ACTION_CANCEL，看起来像多点了一次。
                        pendingColumn = null
                        pendingLayerLabel = ""
                        val tap = onTap
                        handler.post { tap() }
                    } else if (moved && horizontal) {
                        // 过了临界点：从当前位置继续飞出去（透明度接当前值），不回弹；
                        // 没过：原地回弹并补回透明度。
                        // 系统取消（例如宿主窗口重建）只回弹，不能当成划走
                        if (!cancel && onSwipeDelete != null &&
                            abs(dx) > dp(CapsuleSwipe.H_DISMISS_DP)
                        ) {
                            // 左右划删一行：按划动方向飞出淡出（不碎纸），动画结束再摘行 + 删数据
                            swipeOutPill(
                                col, v, if (dx < 0) -1 else 1,
                                onDeleted = { onSwipeDelete() }
                            )
                        } else {
                            swipeBackPill(v)
                        }
                    } else if (moved && vertical) {
                        val need = dp(VERTICAL_FADE_DP).toFloat() * UP_DISMISS_RATIO
                        IslandTapDiag.record(
                            context,
                            "收纳条 dy=${dy.toInt()} 阈值=${need.toInt()} ${if (cancel) "CANCEL" else "UP"}"
                        )
                        if (!cancel && clearAll != null && dy >= clearDownPx().toFloat()) {
                            IslandTapDiag.recordEvent(
                                context, "CLICK", "下划清空", "InboxPanel",
                                "dy=${dy.toInt()} 层=$layerLabel"
                            )
                            // 出派发再碎：摘列/改窗口几何会让系统立刻补一个 CANCEL，
                            // 在派发中改 View 树正是那个补发事件的来源
                            clearPending = true
                            val fire = clearAll
                            handler.post { clearAllWithShred(fire) }
                        } else if (!cancel && -dy >= need) {
                            // 上划只做淡出 + 轻微上移，收尾直接摘窗，不再补右出
                            fadeOnlyOut = true
                            fadePanelUp { hide("上划淡出") }
                        } else springPanelBack()
                    } else {
                        v.translationX = 0f
                        v.alpha = 1f
                    }
                    if (!clearPending && root != null) resetAutoHide(fresh = !sharedTimer)
                    if (!clearPending) applyPendingColumn()
                    // 按住期间避让链被 touchActive 挡住没挪面板；松手后补一次位，
                    // 避免大胶囊/实况高度在这期间变过、面板停在旧 y 上。
                    // clearPending：这一次松手是要清空，窗顶必须留在手指拖到的位置，
                    // 先补位会把窗拉回面板顶，碎片再从这个已回弹的位置开始。
                    if (root != null && !clearPending && !shredding && !hiding && !undoMode) {
                        reposition(animated = true)
                    }
                    // 让被压住的大胶囊知道小面板已经松手，可以补让位后放行
                    DockBus.onSmallPanelIdle?.invoke()
                    true
                }
                else -> false
            }
        }
    }

    /** 手指抬起后，如果当前层没被点击切走，再把挂起的新消息列换上去 */
    private fun applyPendingColumn() {
        val pending = pendingColumn ?: return
        pendingColumn = null
        val layer = pendingLayerLabel
        pendingLayerLabel = ""
        if (root == null || layerLabel != layer || isHiding()) return
        present(pending)
    }

    /** 没到阈值 / 中途划回来：y 与透明度 140ms 弹回（和大胶囊 springRowBack 同一条曲线） */
    private fun springPanelBack() =
        springPanelBackTo(panelDragStartY, CapsuleSwipe.SPRING_BACK_MS)

    /** 回弹到指定 y（自己手势拖动用 panelDragStartY；整组联动拖动用 groupDragStartY） */
    private fun springPanelBackTo(targetY: Int, durationMs: Long = CapsuleSwipe.H_SPRING_MS) {
        val r = root ?: return
        val p = params ?: return
        // 碎纸期间窗顶必须钉在屏幕原点（碎片按屏幕坐标摆放），回弹会把整窗拖走
        if (shredding) return
        traceY("回弹", p.y, targetY)
        panelAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED) {
            p.y = targetY
            r.alpha = 1f
            runCatching { relayout() }
            return
        }
        val fromY = p.y
        val fromAlpha = r.alpha
        panelAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                p.y = (fromY + (targetY - fromY) * f).toInt()
                r.alpha = fromAlpha + (1f - fromAlpha) * f
                if (f >= 1f) r.alpha = 1f
                runCatching { relayout() }
            }
            start()
        }
    }

    /** 大胶囊整组拖动：面板跟同一偏移平移；自己正按着行时不介入 */
    fun applyGroupDrag(offsetPx: Int) {
        val r = root ?: return
        val p = params ?: return
        if (touchActive || hiding || shredding) return
        if (!groupDragActive) {
            groupDragActive = true
            groupDragStartY = p.y
            // 正在走让位动画时被手按住：停掉，否则两条动画抢 p.y
            panelAnimator?.cancel()
            panelAnimator = null
        }
        traceY("整组联动", p.y, groupDragStartY + offsetPx)
        p.y = groupDragStartY + offsetPx
        runCatching { relayout() }
    }

    /**
     * 宿主大胶囊竖向拖动（按行，不按整组）：
     * - 上划：只有手指按住的这一行跟手，其余行视觉上留在原地；
     * - 下划：这一行和它下面的行跟手（0.7 阻尼），上面的行留在原地，松手回弹。
     * 窗口在按下时已向上/向下撑开一段余量并保持不动（见 [beginDragWindow]），
     * 所以只平移该跟手的行，不会出现「行伸出窗外被裁掉」，也不会带动其他行。
     */
    fun applyRowDrag(row: View, dyPx: Int) {
        if (touchActive || hiding || shredding) return
        val c = column ?: return
        var idx = -1
        for (i in 0 until c.childCount) if (c.getChildAt(i) === row) { idx = i; break }
        if (idx < 0) return
        // 拖动期间窗口在跟手：告诉宿主小面板「此刻的大胶囊底边不可信」，别按落点贴边
        HostBigCapsule.setDragging(true)
        handler.removeCallbacks(dragEnd)
        handler.removeCallbacks(dragSettle)
        // 按下时没撑上（例如窗口还没量出高度）：这一帧补一次，后面就不再动窗
        beginDragWindow()
        val up = dyPx < 0
        val limit = if (up) dragWinTop else dragWinBottom
        val dy = dyPx.coerceIn(-limit, limit).toFloat()
        for (i in 0 until c.childCount) {
            val v = c.getChildAt(i)
            val follow = CapsuleSwipe.rowFollows(idx, i, dyPx)
            v.translationY = if (follow) dy else 0f
        }
        if (up) {
            // 上划：行随手指越走越淡，松手过门槛接着淡到 0；没过则弹回 1
            val dismiss = CapsuleSwipe.upDismissPx(context.resources.displayMetrics.density)
            row.alpha = (1f + dy / dismiss).coerceIn(0.15f, 1f)
        } else {
            // 下划：大胶囊和它下面的小胶囊一起下移（1.03.70 口径，用户 12-08 再次确认）。
            DockBus.panelGroupDrag?.invoke(dy.toInt())
        }
        noteRowsMotion()
    }

    /**
     * 竖向拖动的前后余量：窗顶先上移 [dragWinTop]（内容用 translationY 补回来，屏幕上看不出），
     * 窗底再加长 [dragWinBottom]，这样行上下平移时不会被窗口边界裁掉（用户 12-08 口径）。
     *
     * 只在按下时做一次、松手回弹结束后撤销；拖动过程中窗格一点不动，
     * 避免「扩窗 + 平移行」在同一帧里各走一半造成的跳动。
     */
    private var dragWinOpen = false
    private var dragWinTop = 0
    private var dragWinBottom = 0
    private var dragWinBaseY = 0
    private var dragWinBaseH = 0

    fun beginDragWindow() {
        if (dragWinOpen || hiding || shredding) return
        val r = root ?: return
        val p = params ?: return
        val dm = context.resources.displayMetrics
        val contentH = maxOf(r.height, r.measuredHeight).coerceAtLeast(1)
        val top = minOf(dp(150), p.y).coerceAtLeast(0)
        val bottom = minOf(dm.heightPixels / 2, dm.heightPixels - p.y - contentH).coerceAtLeast(0)
        if (top <= 0 && bottom <= 0) return
        dragWinOpen = true
        dragWinTop = top
        dragWinBottom = bottom
        dragWinBaseY = p.y
        dragWinBaseH = contentH
        p.y = p.y - top
        p.height = contentH + top + bottom
        // 窗顶抬高 top、内容原地不动：位移补在根视图上，不碰子视图布局，也就不会重排
        r.translationY = top.toFloat()
        runCatching { relayout() }
        runCatching {
            IslandBridge.hostBigEvent(context, 0, "win", "on top=$top 底=$bottom h=$contentH y=${p.y}")
        }
    }

    fun endDragWindow() {
        if (!dragWinOpen) return
        dragWinOpen = false
        val r = root
        val p = params
        if (r != null) r.translationY = 0f
        if (p != null) {
            p.y = dragWinBaseY
            p.height = WindowManager.LayoutParams.WRAP_CONTENT
            runCatching { relayout() }
        }
        runCatching {
            IslandBridge.hostBigEvent(context, 0, "win", "off y=${p?.y ?: 0}")
        }
    }

    /** 手指停住不动也解除「拖动中」（窗保持撑开，等松手再收，收早了会跳） */
    private val dragEnd = Runnable { HostBigCapsule.setDragging(false) }

    /** 松手回弹结束后才收窗 */
    private val dragSettle = Runnable {
        HostBigCapsule.setDragging(false)
        endDragWindow()
    }

    /** 竖向拖动松手：窗口和被反向平移的行一起回原位 */
    fun releaseRowDrag(row: View) {
        handler.removeCallbacks(dragEnd)
        handler.removeCallbacks(dragSettle)
        // 回弹走完再收窗、再让小面板按真实底边贴：早收会裁到还在回弹的行
        handler.postDelayed(dragSettle, CapsuleSwipe.H_SPRING_MS + 60L)
        val c = column
        if (c != null) {
            for (i in 0 until c.childCount) {
                val v = c.getChildAt(i)
                if (v === row) continue
                if (v.translationY != 0f) {
                    v.animate().translationY(0f).setDuration(CapsuleSwipe.H_SPRING_MS).start()
                }
            }
        }
        releaseGroupDrag()
        DockBus.panelGroupRelease?.invoke()
    }

    /**
     * 大胶囊松手：面板一起回弹。
     * 关键：这一手势期间可能刚有大胶囊被划走，让位高度变了，
     * 不能一律弹回拖动前抓的那个 y —— 否则面板会先向下掉一个胶囊的空，再被
     * onMediaLayoutChanged 推回来（就是「先下移一格再补位」那个抖）。
     */
    fun releaseGroupDrag() {
        if (!groupDragActive) return
        groupDragActive = false
        val target = if (undoMode) undoY() else panelY()
        val p = params
        if (p != null && abs(target - groupDragStartY) > dp(2)) {
            // 布局已经变了：按新的让位目标走，不要在旧位置停一下
            reposition(animated = true)
        } else {
            springPanelBackTo(groupDragStartY)
        }
    }

    /** 过阈值：从当前位置再往上浮 28dp 并淡出，结束后收起面板 */
    /**
     * 下划清空的阈值：72dp。
     * 必须严格大于回弹/收起阈值（上划收起 ≈ 44dp），并且松手时先判删除再判回弹，
     * 否则会「先把面板弹回原位，才开始碎纸」。
     */
    private fun clearDownPx(): Int = dp(72)

    /**
     * 清掉上一轮碎纸残留：重复碎纸 / 面板重建 / 收起时都要先清干净。
     * 碎片现在画在面板窗里（不再另开覆盖层窗口），所以这里就是「清子 View + 还原窗口」。
     */
    private fun detachShredOverlay() {
        shredFinishRunnable?.let { handler.removeCallbacks(it) }; shredFinishRunnable = null
        shredHandOffRunnable?.let { handler.removeCallbacks(it) }; shredHandOffRunnable = null
        shredGuard?.let { handler.removeCallbacks(it) }; shredGuard = null
        shredAnimators.forEach { runCatching { it.cancel() } }
        shredAnimators.clear()
        root?.let { r ->
            if (shredWindowExpanded) runCatching { r.removeAllViews() }
        }
        restorePanelWindowGeometry()
    }

    /**
     * 碎纸状态强制归位：收尾回调没回来（窗被摘/换层/宿主重建）时用它兜底。
     *
     * 注入版是**单窗多行**：没有「一行一扇窗」的活窗清单问题，但碎纸会把窗撑成满屏、
     * 把行藏成 INVISIBLE。状态不归位就会连锁出两个后果：`hide()` 永远被挡住、
     * 下一次 attach 又挂一扇新窗，旧窗留成透明白板。所以这里只做三件事：
     * 撤碎片、还窗几何、把 shredding/目标行归位，不动数据、不动其他胶囊。
     */
    private fun forceDropShred(reason: String) {
        if (!shredding && !shredWindowExpanded) return
        IslandTapDiag.recordEvent(
            context, "SHRED", "碎纸强制收尾", "InboxPanel",
            "reason=$reason 撑窗=$shredWindowExpanded 层=$layerLabel"
        )
        shredFinishRunnable?.let { handler.removeCallbacks(it) }; shredFinishRunnable = null
        shredHandOffRunnable?.let { handler.removeCallbacks(it) }; shredHandOffRunnable = null
        shredGuard?.let { handler.removeCallbacks(it) }; shredGuard = null
        shredAnimators.forEach { runCatching { it.cancel() } }
        shredAnimators.clear()
        val r = root
        if (r != null) shredPieces.forEach { runCatching { r.removeView(it) } }
        shredPieces.clear()
        shredTargetRow?.let { runCatching { it.visibility = View.VISIBLE; it.alpha = 1f } }
        shredTargetRow = null
        restorePanelWindowGeometry()
        shredding = false
    }

    /**
     * 面板窗清扫：把「登记过但已经不挂在屏上/不是当前 root」的墙摘掉。
     * 只处理本面板自己 addView 的那几扇墙，大胶囊、音乐岛、状态栏岛不在这个清单里。
     */
    private fun sweepPanelWindows(reason: String) {
        if (liveWindows.isEmpty()) {
            IslandTapDiag.recordEvent(
                context, "SWEEP", "窗清点", "InboxPanel", "reason=$reason 活窗=0 孤儿=0"
            )
            return
        }
        val stale = liveWindows.filter { it.first !== root }
        if (stale.isEmpty()) {
            IslandTapDiag.recordEvent(
                context, "SWEEP", "窗清点", "InboxPanel",
                "reason=$reason 活窗=${liveWindows.size} 孤儿=0"
            )
            return
        }
        stale.forEach { (view, p) ->
            IslandTapDiag.recordEvent(
                context, "SWEEP", "孤儿面板窗", "InboxPanel",
                "reason=$reason loc=(${p.x},${p.y}) ${p.width}x${p.height} → 摘窗"
            )
            runCatching {
                p.alpha = 0f
                p.width = 1
                p.height = 1
                p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                wm.updateViewLayout(view, p)
            }
            runCatching { wm.removeViewImmediate(view) }
            liveWindows.removeAll { it.first === view }
        }
        IslandTapDiag.recordEvent(
            context, "SWEEP", "窗清点", "InboxPanel",
            "reason=$reason 活窗=${liveWindows.size} 孤儿=${stale.size} 已摘"
        )
    }

    /** 碎纸期间面板窗被临时撑成满屏：还原成正常的面板窗（贴着大胶囊下方） */
    private fun restorePanelWindowGeometry() {
        if (!shredWindowExpanded) return
        shredWindowExpanded = false
        val r = root ?: return
        val p = params ?: return
        p.x = 0
        p.width = context.resources.displayMetrics.widthPixels
        p.height = WindowManager.LayoutParams.WRAP_CONTENT
        p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        // 碎纸期间窗顶没动过，这里也不再改 y：改 y 就是那一下「上弹」的来源。
        // 需要回位时由调用方（finishShred 的 reposition / showUndo）单独走动画。
        IslandTapDiag.recordEvent(
            context, "Y", "碎纸还原", "InboxPanel",
            "窗y=${p.y} 保持 高→WRAP"
        )
        runCatching { relayout() }
    }

    /**
     * 清空入口（下划过 72dp / 长按）：先把整列切成碎片往下掉，掉完再删数据，
     * 删完由服务层把「撤回」胶囊挂到这扇窗上。
     */
    private fun clearAllWithShred(clear: () -> Unit) {
        if (shredding) return
        releasePausedTouchIfNeeded()
        val r = root
        val col = column
        if (r == null || col == null || col.childCount == 0) {
            clearPending = false
            runCatching { clear() }
            return
        }
        shredding = true
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
        pendingColumn = null
        pendingLayerLabel = ""
        CapsuleCountdown.hidePanel(this)
        shredColumn(clear)
    }

    /**
     * 碎纸：每行按 16dp 竖条切片（6–12 片），片与片错开 8ms、行与行再 26ms，
     * 加速下落＋轻微横漂＋旋转，后半程淡掉，整列像被撕碎后被风吹散。
     *
     * 碎片直接画在面板窗里：把窗口临时撑成满屏、挪到屏幕原点（碎片坐标就是行的屏幕坐标），
     * 期间把窗口设成不可触摸，不挡前台操作。这样收尾只要清子 View，
     * 不会再出现「独立覆盖层窗口摘不掉、最后一帧冻在别人 App 上」的残留。
     */
    /**
     * 左右划删一行：和「下划清空」同一条碎纸观感，只碎被划走的那一行。
     *
     * 碎片画在面板窗里（窗顶不动、只往下撑到屏底），其余行原地不动；碎完再摘这一行 + 补位 + 删数据。
     * 撑不起窗 / 位图拿不到时退回原来的飞出，保证这一行一定删得掉。
     */
    private fun shredPill(
        col: LinearLayout,
        pill: View,
        direction: Int,
        onDeleted: (() -> Unit)? = null
    ) {
        val r = root
        val p = params
        val bmp = rowBitmap(pill)
        if (r == null || p == null || bmp == null || shredding || !CapsuleAnimator.ENABLED) {
            val bail = when {
                r == null -> "noRoot"
                p == null -> "noParams"
                bmp == null -> "bmpNull ${pill.width}x${pill.height}"
                shredding -> "alreadyShredding"
                !CapsuleAnimator.ENABLED -> "disabled"
                else -> ""
            }
            IslandTapDiag.recordEvent(
                context, "SHRED", "横滑碎纸跳过", "InboxPanel",
                "原因=$bail 层=$layerLabel"
            )
            runCatching { bmp?.recycle() }
            swipeOutPill(col, pill, direction, onDeleted)
            return
        }
        releasePausedTouchIfNeeded()
        shredding = true
        shredTargetRow = pill
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
        pendingColumn = null
        pendingLayerLabel = ""
        CapsuleCountdown.hidePanel(this)
        cancelHideAnimation()
        enterAnimator?.cancel(); enterAnimator = null
        contentAnimator?.cancel(); contentAnimator = null
        panelAnimator?.cancel(); panelAnimator = null
        hideAnimator?.cancel(); hideAnimator = null
        detachShredOverlay()
        // 碎片首帧继承松手那一刻的透明度（横滑时行已经淡了一半），别先跳回实心
        val startAlpha = (r.alpha.coerceIn(0f, 1f) * p.alpha.coerceIn(0f, 1f)
            * pill.alpha.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        r.alpha = 1f
        p.alpha = 1f
        pill.alpha = 1f
        pill.translationX = 0f
        val loc = IntArray(2)
        runCatching { pill.getLocationOnScreen(loc) }
        // 原行先藏起来：碎片在它上面落，底下不能还透出一枚实心胶囊
        pill.visibility = View.INVISIBLE
        IslandTapDiag.recordEvent(
            context, "SHRED", "单行碎纸", "InboxPanel",
            "loc=(${loc[0]},${loc[1]}) 行=${pill.width}x${pill.height} 层=$layerLabel"
        )
        val dm = context.resources.displayMetrics
        val baseY = p.y
        p.width = dm.widthPixels
        p.x = 0
        p.height = (dm.heightPixels - baseY).coerceIn(1, dm.heightPixels)
        p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        shredWindowExpanded = true
        val relayoutOk = runCatching { relayout() }.isSuccess
        if (!relayoutOk) {
            // 撑不起来：不做假动画，退回飞出
            IslandTapDiag.recordEvent(
                context, "SHRED", "碎纸扩窗失败", "InboxPanel",
                "relayout 异常 窗y=$baseY 高→${p.height} 层=$layerLabel"
            )
            restorePanelWindowGeometry()
            shredding = false
            shredTargetRow = null
            pill.visibility = View.VISIBLE
            runCatching { bmp.recycle() }
            swipeOutPill(col, pill, direction, onDeleted)
            return
        }
        shredPieces.forEach { runCatching { r.removeView(it) } }
        shredPieces.clear()
        shredAnimators.clear()
        var handedOff = false
        val handoff: () -> Unit = {
            if (!handedOff) {
                handedOff = true
                shredAnimators.forEach { runCatching { it.start() } }
            }
        }
        val rowW = bmp.width
        val rowH = bmp.height
        val strips = (rowW / dp(16)).coerceIn(6, 12)
        val stripW = kotlin.math.ceil(rowW / strips.toFloat()).toInt()
        var total = 0L
        for (i in 0 until strips) {
            val left = i * stripW
            val w = kotlin.math.min(stripW, rowW - left)
            if (w <= 0) continue
            val piece = runCatching {
                val sub = android.graphics.Bitmap.createBitmap(bmp, left, 0, w, rowH)
                sub.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            }.getOrNull() ?: continue
            val iv = ImageView(context).apply {
                setImageBitmap(piece)
                scaleType = ImageView.ScaleType.FIT_XY
                pivotX = w / 2f
                pivotY = rowH / 2f
                isClickable = false
                isFocusable = false
                alpha = startAlpha
            }
            r.addView(iv, FrameLayout.LayoutParams(w, rowH).apply {
                // 窗顶还在 baseY：屏幕坐标减掉它换成窗内坐标
                leftMargin = loc[0] + left
                topMargin = loc[1] - baseY
            })
            shredPieces.add(iv)
            val seed = i * 17
            val delay = i * 8L
            val dur = 620L + (seed % 180).toLong()
            val drop = dp(170 + seed % 130)
            val drift = if (seed % 2 == 0) dp(10 + seed % 22) else -dp(10 + seed % 22)
            val rot = if (seed % 3 == 0) 18f + (seed % 12) else -(12f + (seed % 14))
            val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = delay
                duration = dur
                interpolator = android.view.animation.AccelerateInterpolator(1.25f)
                addUpdateListener { a ->
                    val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                    iv.translationY = drop * f
                    iv.translationX = drift * f
                    iv.rotation = rot * f
                    iv.alpha = startAlpha * ((0.62f - f) / 0.34f).coerceIn(0f, 1f)
                }
            }
            shredAnimators.add(animator)
            total = maxOf(total, delay + dur)
        }
        if (shredAnimators.isEmpty()) {
            IslandTapDiag.recordEvent(
                context, "SHRED", "碎片数=0", "InboxPanel",
                "行=${rowW}x${rowH} 层=$layerLabel"
            )
            restorePanelWindowGeometry()
            shredding = false
            shredTargetRow = null
            pill.visibility = View.VISIBLE
            runCatching { bmp.recycle() }
            swipeOutPill(col, pill, direction, onDeleted)
            return
        }
        IslandTapDiag.recordEvent(
            context, "SHRED", "单行碎片", "InboxPanel",
            "碎片=${shredAnimators.size} 行=${rowW}x${rowH} 层=$layerLabel"
        )
        runCatching { bmp.recycle() }
        val vto = r.viewTreeObserver
        vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                runCatching { vto.removeOnPreDrawListener(this) }
                handoff()
                return true
            }
        })
        shredHandOffRunnable = Runnable { handoff() }
        handler.postDelayed(shredHandOffRunnable!!, 120L)
        shredFinishRunnable = Runnable { finishRowShred(pill, onDeleted) }
        handler.postDelayed(shredFinishRunnable!!, total + 60L)
        // 守护：收尾回调被打断（窗被摘/换层/宿主重建）时强制归位，别把窗留在满屏撑开态
        shredGuard?.let { handler.removeCallbacks(it) }
        val guard = Runnable { forceDropShred("单行碎纸守护超时") }
        shredGuard = guard
        handler.postDelayed(guard, total + 2500L)
    }

    /** 单行碎纸收尾：摘碎片、还窗几何、摘这一行、其余行补位，最后才删数据 */
    private fun finishRowShred(target: View, onDeleted: (() -> Unit)?) {
        shredFinishRunnable = null
        shredHandOffRunnable = null
        shredGuard?.let { handler.removeCallbacks(it) }; shredGuard = null
        shredAnimators.forEach { runCatching { it.cancel() } }
        shredAnimators.clear()
        root?.let { r ->
            shredPieces.forEach { runCatching { r.removeView(it) } }
            r.alpha = 1f
        }
        shredPieces.clear()
        params?.alpha = 1f
        restorePanelWindowGeometry()
        shredding = false
        shredTargetRow = null
        val col = column
        if (col != null && target.parent === col) {
            val gap = dp(GAP)
            val rowHeight = if (target.height > 0) target.height else dp(CAPSULE_H)
            val oldTops = (0 until col.childCount).mapNotNull { col.getChildAt(it) }
                .filter { it !== target }.associateWith { it.top }
            runCatching { col.removeView(target) }
            if (col.childCount == 0) hide() else reflowRows(col, oldTops, rowHeight + gap)
        } else {
            runCatching { (target.parent as? ViewGroup)?.removeView(target) }
        }
        onDeleted?.invoke()
        if (!undoMode && root != null) reposition(animated = false)
        val waits = pendingYieldOnEnd.toList()
        pendingYieldOnEnd.clear()
        waits.forEach { runCatching { it() } }
    }

    private fun shredColumn(clear: () -> Unit) {
        val r = root ?: return
        val p = params ?: return
        val col = column ?: return
        // 整组计时可能正好在这一刻到点，面板正在「右出」：
        // 不撤销的话碎纸会演在一扇正在被摘掉的窗里，撤回胶囊也跟着一起没了。
        cancelHideAnimation()
        enterAnimator?.cancel(); enterAnimator = null
        contentAnimator?.cancel(); contentAnimator = null
        panelAnimator?.cancel(); panelAnimator = null
        hideAnimator?.cancel(); hideAnimator = null
        detachShredOverlay()
        val rows = (0 until col.childCount).map { col.getChildAt(it) }
        // 碎片首帧要继承松手那一刻的真实透明度：下划越接近阈值，根视图越淡，
        // 不能碎纸前先把 alpha 拉回 1，否则第一片会比原胶囊亮一截。
        val startAlpha = (r.alpha.coerceIn(0f, 1f) * p.alpha.coerceIn(0f, 1f)
            * rows.fold(1f) { acc, v -> acc * v.alpha.coerceIn(0f, 1f) }).coerceIn(0f, 1f)
        r.alpha = 1f
        p.alpha = 1f
        rows.forEach {
            it.alpha = 1f
            it.translationX = 0f
            it.translationY = 0f
            it.rotation = 0f
        }
        // 松手这一刻每行在屏幕上的真实位置：直接问 View 要，不自己算 p.y + top
        val snaps = rows.map { row ->
            val loc = IntArray(2)
            runCatching { row.getLocationOnScreen(loc) }
            Triple(row, rowBitmap(row), loc)
        }
        val originY = snaps.firstOrNull()?.third?.get(1) ?: p.y
        val rowPos = snaps.mapIndexed { i, snap ->
            "r$i:y=${snap.third[1]},h=${snap.first.height}"
        }.joinToString(" ")
        IslandTapDiag.recordEvent(
            context, "CLICK", "碎纸清空", "InboxPanel",
            "行=${rows.size} 层=$layerLabel 窗y=${p.y} 原点y=$originY $rowPos"
        )

        // 先把旧列从窗里摘掉：必须在改窗口几何之前做完。
        // 否则窗口坐标归零、旧列还挂在窗里，它会先跟着跳回窗顶——
        // 松手后看到的「先上弹一下、再碎」就是这一帧。
        runCatching { r.removeAllViews() }
        column = null
        columnLayer = ""
        appRowKeys.clear()
        contactRowKeys.clear()

        // 窗口临时撑成满屏、对齐屏幕原点：碎片按屏幕坐标摆放就不会错位，
        // 也不会因为「窗口比屏幕矮一截」被 ROM 夹回去。
        // 只往下长高，窗顶一动不动：位置和尺寸同时变，ROM 会让内容先按新高度重排、
        // 再按新位置落位，中间那一帧就是「下沉一格再上弹」。
        val dm = context.resources.displayMetrics
        val baseY = p.y
        p.width = dm.widthPixels
        p.x = 0
        p.height = (dm.heightPixels - baseY).coerceIn(1, dm.heightPixels)
        p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        shredWindowExpanded = true
        IslandTapDiag.recordEvent(
            context, "Y", "碎纸扩窗", "InboxPanel",
            "窗y=$baseY 保持 高→${p.height} 首行=${snaps.firstOrNull()?.third?.get(1)}"
        )
        if (!runCatching { relayout() }.isSuccess) {
            // 撑不起来：不做假动画，直接删数据挂撤回胶囊
            restorePanelWindowGeometry()
            shredding = false
            clearPending = false
            runCatching { clear() }
            return
        }

        var handedOff = false
        shredAnimators.clear()
        val handoff: () -> Unit = {
            if (!handedOff) {
                handedOff = true
                // 只在这里启动一次；兜底回调若晚到，不能二次 start 把已跑的进度打回起点
                shredAnimators.forEach { runCatching { it.start() } }
            }
        }

        var total = 0L
        val durBase = 620L
        snaps.forEachIndexed { rowIndex, snap ->
            val bmp = snap.second
            val rowLoc = snap.third
            if (bmp == null) return@forEachIndexed
            val strips = (bmp.width / dp(16)).coerceIn(6, 12)
            val stripW = kotlin.math.ceil(bmp.width / strips.toFloat()).toInt()
            for (i in 0 until strips) {
                val left = i * stripW
                val w = kotlin.math.min(stripW, bmp.width - left)
                if (w <= 0) continue
                val piece = runCatching {
                    val sub = android.graphics.Bitmap.createBitmap(bmp, left, 0, w, bmp.height)
                    sub.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                }.getOrNull() ?: continue
                val iv = ImageView(context).apply {
                    setImageBitmap(piece)
                    scaleType = ImageView.ScaleType.FIT_XY
                    pivotX = w / 2f
                    pivotY = bmp.height / 2f
                    isClickable = false
                    isFocusable = false
                    // 首帧透明度和松手时的原胶囊一致，之后再在这个基础上淡出
                    alpha = startAlpha
                }
                r.addView(iv, FrameLayout.LayoutParams(w, bmp.height).apply {
                    // 窗口顶还在 baseY，碎片用屏幕坐标减掉它换算成窗内坐标
                    leftMargin = rowLoc[0] + left
                    topMargin = rowLoc[1] - baseY
                })
                val seed = rowIndex * 131 + i * 17
                val delay = rowIndex * 26L + i * 8L
                val dur = durBase + (seed % 180).toLong()
                val drop = dp(170 + seed % 130)
                val drift = if (seed % 2 == 0) dp(10 + seed % 22) else -dp(10 + seed % 22)
                val rot = if (seed % 3 == 0) 18f + (seed % 12) else -(12f + (seed % 14))
                val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = delay
                    duration = dur
                    interpolator = android.view.animation.AccelerateInterpolator(1.25f)
                    addUpdateListener { a ->
                        val f = a.animatedValue as Float
                        iv.translationY = drop * f
                        iv.translationX = drift * f
                        iv.rotation = rot * f
                        // 前 62% 保持原透明度，之后一路淡掉
                        val fade = ((0.62f - f) / 0.34f).coerceIn(0f, 1f)
                        iv.alpha = startAlpha * fade
                    }
                }
                shredAnimators.add(animator)
                total = maxOf(total, delay + dur)
            }
            runCatching { bmp.recycle() }
        }

        // 面板窗真正画出来的第一帧：同帧撤掉旧列并启动碎片，视觉上「原胶囊 → 碎片」无缝
        val vto = r.viewTreeObserver
        vto.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                runCatching { vto.removeOnPreDrawListener(this) }
                handoff()
                return true
            }
        })
        // 兜底：某种 ROM 上首帧回调没来，120ms 后照常交接
        shredHandOffRunnable = Runnable { handoff() }
        handler.postDelayed(shredHandOffRunnable!!, 120L)

        // 收尾再留 60ms 余量，保证最后一片的淡出真的走完
        shredFinishRunnable = Runnable { finishShred(clear) }
        handler.postDelayed(shredFinishRunnable!!, total + 60L)
        // 守护：整列碎纸的收尾没回来时强制归位（还窗几何 + 清碎片 + shredding=false）
        shredGuard?.let { handler.removeCallbacks(it) }
        val guard = Runnable { forceDropShred("整列碎纸守护超时") }
        shredGuard = guard
        handler.postDelayed(guard, total + 2500L)
    }

    /** 碎纸收尾：停碎片、清子 View、还原窗口几何、恢复面板，再删数据挂撤回胶囊 */
    private fun finishShred(clear: () -> Unit) {
        shredFinishRunnable = null
        shredHandOffRunnable = null
        shredGuard?.let { handler.removeCallbacks(it) }; shredGuard = null
        shredAnimators.forEach { runCatching { it.cancel() } }
        shredAnimators.clear()
        root?.let { r ->
            // 碎片是这扇窗的子 View，清掉就一定没有残留
            runCatching { r.removeAllViews() }
            r.alpha = 1f
        }
        shredPieces.clear()
        shredTargetRow = null
        params?.alpha = 1f
        restorePanelWindowGeometry()
        column = null
        columnLayer = ""
        appRowKeys.clear()
        contactRowKeys.clear()
        shredding = false
        // 碎纸结束，解除手势锁定：撤回行定位、恢复后的换列/让位都要能正常改 y
        clearPending = false
        runCatching { clear() }
        if (!undoMode && root != null) reposition(animated = false)
        val waits = pendingYieldOnEnd.toList()
        pendingYieldOnEnd.clear()
        waits.forEach { runCatching { it() } }
    }

    private fun rowBitmap(row: View): android.graphics.Bitmap? {
        var w = row.width
        var h = row.height
        if (w <= 0 || h <= 0) {
            runCatching {
                row.measure(
                    View.MeasureSpec.makeMeasureSpec(context.resources.displayMetrics.widthPixels, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(dp(CAPSULE_H), View.MeasureSpec.EXACTLY)
                )
                w = row.measuredWidth
                h = row.measuredHeight
            }
        }
        if (w <= 0 || h <= 0) return null
        return runCatching {
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            row.draw(android.graphics.Canvas(bmp))
            bmp
        }.getOrNull()
    }

    /**
     * 清空后的撤回胶囊：直接占用原窗口，只剩一行，
     * 5 秒内点一下把消息塞回去，超时或划走就不再打扰。
     */
    fun showUndo(count: Int, onUndo: () -> Unit, layer: Int = 1) {
        IslandTapDiag.recordEvent(
            context, "SHOW", "撤回胶囊", "InboxPanel",
            "条数=$count 层=$layer 已有窗=${root != null} 宿主=${systemWindow}"
        )
        cancelHideAnimation()
        layerLabel = "撤回"
        val col = column()
        // 配色跟被清掉的那一层走：应用层蓝、联系人层红，不能一律画成应用胶囊
        val kind = if (layer == 2) KIND_CONTACT else KIND_APP
        undoMode = true
        // 撤回不用窗级模糊（下面会主动把窗底摘掉），所以材质必须按「行自带玻璃」这一档来建：
        // 否则行按 blurBacked 只画一层薄着色，窗底又被撤成透明 → 整枚胶囊几乎看不见
        panelRealBlur = false
        val row = pill(kind)
        // 撤回是一条独立小胶囊，不用铺满整条面板宽：240dp 够放两行字，也不至于糊成一条灰带
        row.layoutParams = LinearLayout.LayoutParams(
            minOf(capsuleWidth(), dp(240)), dp(CAPSULE_H)
        ).apply { bottomMargin = dp(GAP) }
        val texts = textColumn()
        texts.addView(titleText("已移除 $count 条消息", bold = false))
        texts.addView(subText("点这里撤回"))
        row.addView(texts)
        // 文字是建完行之后才挂上去的，材质建行时还扫不到：这里补一次对比度换算，
        // 浅底自动换深字、深底留白字，别让白字压在浅玻璃上
        GlassStyle.applyTextContrast(row)
        attachPillGestures(
            col, row,
            onTap = { detachShredOverlay(); onUndo() },
            onSwipeDelete = null,
            onClearAll = null,
            movable = false
        )
        col.addView(row)
        // 下划过程中根视图被减淡过（越接近阈值越淡），撤回这一行必须回到满不透明，
        // 否则看起来就跟别的胶囊不是一个颜色
        root?.alpha = 1f
        params?.alpha = 1f
        if (root == null) {
            attach(col)
        } else {
            // 复用的是上一位面板的窗：先把窗级模糊/轮廓摘掉，否则撤回行外面还罩一圈糊光
            panelRealBlur = false
            runCatching { dialog?.window?.setBackgroundBlurRadius(0) }
            runCatching {
                dialog?.window?.setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                )
            }
            replaceColumn(col)
        }
        // 必须在换列之后置位：replaceColumn/attach 都会把槽位标记清掉，
        // 之前漏了这一步，撤回行实际落在第 1 槽（窗口顶），不是第 6 槽
        undoMode = true
        // 材质收口（三条承载统一）：窗底一律透明、不走窗级模糊，胶囊玻璃由行自己画。
        // attach() 会重算 panelRealBlur 并把行重铺成 blurBacked 薄着色，
        // 那样窗底一撤行就几乎看不见 —— 这里再压回 false 并整列重铺一次。
        panelRealBlur = false
        runCatching { dialog?.window?.setBackgroundBlurRadius(0) }
        runCatching {
            dialog?.window?.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
        }
        repaintColumnRows(col)
        // 撤回层不再用逐行磨砂区域：一行胶囊的糊底已经烘在行背景里，再糊一层会发灰
        rowRegionSig = ""
        root?.let { runCatching { RowBlurRegions.clearOn(it) } }
        // 撤回行必须满不透明：上次是面板，行可能停在入场动画的半透明中间帧
        groupAnimator?.cancel()
        groupAnimator = null
        root?.alpha = 1f
        for (i in 0 until (column?.childCount ?: 0)) {
            val r = column?.getChildAt(i) ?: continue
            r.alpha = 1f
            r.translationX = 0f
            r.translationY = 0f
        }
        // 撤回行只跑自己的 5 秒计时：把面板从整组倒计时里摘干净，
        // 旧闸门/硬顶到点也不能再 closeVisible 兜底收它或通知宿主一起收。
        CapsuleCountdown.detachPanelForUndo(this)
        sharedTimer = false
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
        shownAt = android.os.SystemClock.uptimeMillis()
        // 撤回胶囊自己的计时（12-07 口径）：保护期 = 3s，到点就走「撤回超时」收起。
        // 以前是 5000+800 的宽限，撤回按钮会比其他胶囊多赖 0.8 秒。
        val guardMs = 3000L
        // 固定贴屏幕正中：清几条、面板原来在哪都不影响它的位置
        params?.let { p ->
            p.y = undoY()
            relayout()
        }
        undoGuardUntil = android.os.SystemClock.uptimeMillis() + guardMs
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = Runnable { hide("撤回超时") }
        handler.postDelayed(autoHideRunnable!!, guardMs)
        IslandTapDiag.recordEvent(context, "SHOW", "撤回胶囊", "InboxPanel", "条数=$count")
        fadeInUndo()
    }

    /** 碎纸之后整扇窗直接换内容：旧列已经碎掉，不能再走交叉淡变 */
    private fun replaceColumn(newColumn: LinearLayout) {
        undoGuardUntil = 0L
        undoMode = false
        val r = root ?: return
        runCatching { r.removeAllViews() }
        r.addView(newColumn, FrameLayout.LayoutParams(
            capsuleWidth(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        ))
        newColumn.alpha = 1f
        column = newColumn
        columnLayer = layerLabel
        appRowKeys.clear()
        contactRowKeys.clear()
        runCatching { relayout() }
    }

    private fun fadePanelUp(onEnd: () -> Unit) {
        val r = root ?: return
        val p = params ?: return
        panelAnimator?.cancel()
        val fromY = p.y
        val fromAlpha = r.alpha
        val rise = dp(28)
        if (!CapsuleAnimator.ENABLED) {
            r.alpha = 0f
            p.y = fromY - rise
            runCatching { relayout() }
            onEnd()
            return
        }
        panelAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                r.alpha = fromAlpha * (1f - f)
                p.y = (fromY - rise * f).toInt()
                runCatching { relayout() }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onEnd() }
            })
            start()
        }
    }

    /** 横滑没到临界点：回弹到原位并补回透明度（和大胶囊同一条 220ms Overshoot） */
    private fun swipeBackPill(pill: View) {
        noteRowsMotion()
        if (!CapsuleAnimator.ENABLED) {
            pill.translationX = 0f
            pill.alpha = 1f
            return
        }
        swipeAnimating = true
        CapsuleAnimator.rowSwipeBack(pill, onEnd = { swipeAnimating = false }).start()
    }

    /**
     * 横滑划走一条：从手指带到的位置继续飞出屏外 + 淡出（EXIT_MS 曲线，和大胶囊同一条）。
     * 以前这里 duration 写成了 0，位移和 alpha 一帧到位，看起来就是「划走后突然卡一下」。
     */
    private fun swipeOutPill(
        col: LinearLayout,
        pill: View,
        direction: Int,
        onDeleted: (() -> Unit)? = null
    ) {
        val to = direction * (context.resources.displayMetrics.widthPixels.toFloat())
        val gap = dp(GAP)
        val finish: () -> Unit = {
            swipeAnimating = false
            val rowHeight = if (pill.height > 0) pill.height else dp(CAPSULE_H)
            // 删之前先把还在场的各行 top 记下来（补位要按旧位置起跑）
            val oldTops = (0 until col.childCount)
                .mapNotNull { col.getChildAt(it) }
                .filter { it !== pill }
                .associateWith { it.top }
            runCatching { col.removeView(pill) }
            if (col.childCount == 0) {
                hide()
            } else {
                // 底边先撑住一格占位，窗口高度不跟着塌，下面的行才不会被底边裁掉
                reflowRows(col, oldTops, rowHeight + gap)
            }
            onDeleted?.invoke()
        }
        if (!CapsuleAnimator.ENABLED) {
            finish()
            return
        }
        // 从当前位移/透明度继续：松手那一刻不再闪回不透明
        noteRowsMotion()
        swipeAnimating = true
        val anim = CapsuleAnimator.rowSwipeOut(pill, to, onEnd = finish)
        anim.start()
    }

    private fun timeText(time: Long): String =
        if (time <= 0L) "" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(time))

    private fun appLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}
