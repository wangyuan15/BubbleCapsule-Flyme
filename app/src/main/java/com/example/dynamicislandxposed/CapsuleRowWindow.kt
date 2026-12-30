package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * 单独一行的胶囊窗（dev-49）。
 *
 * 系统的窗级模糊只能糊「这一扇窗」的整块表面，所以「每行各一枚胶囊」只能真拆成多扇窗：
 * 一扇窗就是一行，窗高 = 行高（58dp），圆角用 `Window#setRoundedCorners` 交回系统裁，
 * 模糊盘就跟着窗变成一枚胶囊，而不是一块矩形板。
 *
 * 只做「一行一窗」这件小事：不碰行内容、不碰让位，位置由 MediaIslandView 给。
 * 按住/松手通过 [show] 的 onTouchDown/onTouchUp 交给 MediaIslandView 的整组计时。
 */
open class RowWindowCore(private val context: Context) {

    /**
     * dev-832：把自己登记进「在屏行窗」名单。
     *
     * 以前设置页拖滑杆能立刻看到变化，不是因为那段代码做对了，
     * 而是因为抓帧循环每 0.65s 触发一次全量重绘，把新参数顺带刷了出来。
     * 抓帧停掉之后这条"巧合"没了 —— 滑杆只写 pref，屏上的胶囊一动不动，
     * 看起来就是「调了没反应」。所以这里补一条真正的刷新通路。
     */
    init {
        @Suppress("LeakingThis")
        runCatching { synchronized(allRowsLock) { allRows.add(java.lang.ref.WeakReference(this)) } }
    }

    /**
     * 这扇窗在日志里怎么称呼自己（大胶囊的行 / 小面板的行）。
     * 两个面板共用同一套窗后端，日志里靠这个字段区分是谁家的窗。
     */
    protected open val tagLabel: String = "消息行独立窗"

    /**
     * 这扇窗装一行时的高度（dp）。
     * 大胶囊的行是 58dp；小面板的行更高（图标 + 两行字），由子类或 [rowHeightPxDp] 指定。
     */
    protected open val rowHeightDp: Int = MediaIslandView.HEIGHT_DP

    /** 显式覆盖行高（px）；<= 0 表示用 [rowHeightDp] */
    var rowHeightPxOverride: Int = -1

    /** 这扇窗装一行时实际用的高度（px） */
    private fun rowHPx(): Int =
        if (rowHeightPxOverride > 0) rowHeightPxOverride else dp(rowHeightDp)

    /** 这扇窗是否走公开的 Window#setBackgroundBlurRadius（小面板 API 版会显式传 true） */
    private var windowBlurBacked = false

    private var dialog: Dialog? = null
    private var host: FrameLayout? = null
    private var row: View? = null
    private var baseX = 0
    private var baseY = 0
    /** 窗初始透明度（回弹要回到这个值，不能只回 1） */
    private var baseAlpha = 1f
    /** 宿主接管期：这扇窗一律不可见、不吃触摸，任何入场/跟手动画都别把它点亮 */
    private var forcedHidden = false
    /** 这扇窗正被手指按着 */
    private var touching = false
    /** 这扇窗按住期间是否已经接管整组计时（API 大胶囊拆出的行窗也必须暂停 CapsuleCountdown） */
    private var timerHeld = false
    private var timerUp: (() -> Unit)? = null
    /** 手指还按着时收到的撤窗请求：先透明留着，等 UP/CANCEL 再真撤 */
    private var pendingDismiss = false
    /** 未过阈值回弹动画 */
    private var backAnimator: ValueAnimator? = null
    /** 新建行窗的入场动画 */
    private var enterAnimator: ValueAnimator? = null
    /** 自己那段左入动画在跑：外面的整窗 x/alpha 同步要跳过这扇窗 */
    @Volatile var selfEntering = false

    fun window(): Window? = dialog?.window

    /** 这扇窗当前在屏上的底边（y + 高）：大胶囊拿它算"最后一行到底在哪" */
    fun bottomPx(): Int {
        val a = dialog?.window?.attributes ?: return Int.MIN_VALUE
        if (a.height <= 0) return Int.MIN_VALUE
        return a.y + a.height
    }

    /** 退场 alpha 曲线：和 CapsuleAnimator.rowsOutRight / rowSwipeOut 同一条 1 → 0.7 → 0.16 → 0 */
    /** 诊断：独立窗几何 / 透明度 / 背景类，用来和主窗核对材质口径是否一致 */
    fun diag(): String {
        val w = dialog?.window ?: return "消息窗=无"
        val a = w.attributes
        val bg = w.decorView.background?.javaClass?.simpleName ?: "无"
        val rootAttached = host?.isAttachedToWindow == true
        val touchDiag = host?.let { IslandTouchRegion.regionDiag(it) } ?: "无host"
        val decorAlpha = runCatching { w.decorView.alpha }.getOrDefault(1f)
        return "消息窗=(${a.x},${a.y}) ${a.width}x${a.height} a=${"%.2f".format(a.alpha)}/d=${"%.2f".format(decorAlpha)} type=${a.type} flags=0x${Integer.toHexString(a.flags)} root=$rootAttached 背景=$bg 内容=$touchDiag"
    }

    /**
     * 把一行挂进自己的一扇窗。
     *
     * @param p   主窗的 LayoutParams（类型/flag/重力/x 直接沿用，保证横向对齐）
     * @param y   这扇窗的绝对 y（和主窗同一套屏幕坐标）
     */
    fun show(
        row: View,
        p: WindowManager.LayoutParams,
        y: Int,
        onTap: (() -> Unit)? = null,
        onSwipeUp: (() -> Unit)? = null,
        onSwipeHorizontal: (() -> Unit)? = null,
        buttonHit: ((Float, Float) -> Boolean)? = null,
        onTouchDown: (() -> Unit)? = null,
        onTouchUp: (() -> Unit)? = null,
        useWindowBlur: Boolean = GlassStyle.nativeBlur,
        swipeEnabled: Boolean = true,
        onGroupDrag: ((Int) -> Unit)? = null,
        onGroupDragEnd: (() -> Unit)? = null
    ): Boolean {
        windowBlurBacked = useWindowBlur
        // 复用同一实例时先无条件拆掉上一扇（哪怕它还在等手势结束）：
        // 推迟撤窗只能有一扇，不能把旧窗留成透明幽灵吃触摸
        forceDismiss()
        (row.parent as? ViewGroup)?.removeView(row)
        row.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        row.visibility = View.VISIBLE
        row.translationX = 0f
        row.translationY = 0f
        row.alpha = 1f

        val content = FrameLayout(context).apply {
            // 和主窗 container 同一口径：圆角裁剪交给窗背景 Drawable 的 outline，
            // 这里不另套一层默认矩形裁剪，避免独立窗和主窗圆角观感不一致。
            clipChildren = false
            addView(row)
        }
        // 一行一窗：这扇窗的模糊区域就是这一枚胶囊，所以圆角固定按行高一半，
        // 模糊强度才用设置里的滑杆值（两者解耦，滑杆调小不会把胶囊调成方角）。
        val cornerPx = GlassStyle.capsuleCornerPx(context, rowHPx().toFloat(), rowHPx().toFloat())
        val glassOn = GlassStyle.enabled(context)
        // 关键：这扇窗只有一行，材质只允许画一层。
        // 以前「行快照玻璃 + 窗快照玻璃」叠在一起，消息行会比音乐岛黑一档；
        // 现在材质统一交给窗背景：真模糊→实时 tint，兜底→快照玻璃；
        // 只有磨砂整个关掉时才给行一块纯色，因为此时窗背景是透明的。
        row.background = null
        if (!glassOn) {
            GlassStyle.applyPillBackground(row, cornerPx, blurBacked = false, useStrip = true)
        }

        // 和主窗同一条判据：只有「磨砂开 + 系统跨窗模糊真的启用 + 主窗实测有效」才走窗级真模糊。
        // 少任何一个条件，这扇独立窗都会只剩一层薄 tint，看起来就是一块黑板。
        // 这个判据现在收在 openPillWindow 里：这里只把「主窗实测有效 + 原生模糊开」两个前提交进去，
        // 真正的 realBlur 由它回传（含半径是否真的设上去了）。
        // 建窗走共用后端（和大胶囊/小面板同一份实现）：Dialog + 胶囊窗背景 + 真实时模糊 + 失败回退
        val lp = WindowManager.LayoutParams(
            p.width,
            rowHPx(),
            p.type,
            p.flags,
            p.format
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = p.x
            this.y = y
            alpha = if (forcedHidden) 0f else p.alpha
            horizontalMargin = p.horizontalMargin
            verticalMargin = p.verticalMargin
            // dev-1022：和主窗同一套「不因系统栏让出窗口框架」口径；主窗 p 显式 fitInsetsTypes=0，
            // 拆窗以前用构造默认值（systemBars），横屏时可能被系统按挖孔/系统栏再 inset 一次。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = p.fitInsetsTypes; fitInsetsSides = p.fitInsetsSides }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { layoutInDisplayCutoutMode = p.layoutInDisplayCutoutMode }
            }
        }
        val opened = openPillWindow(
            context, lp, content, cornerPx,
            wantBlur = windowBlurBacked && GlassStyle.nativeBlur
        )
        val ok = opened != null
        if (ok) {
            val dlg = opened!!.dialog
            val w = dlg.window
            windowBlurBacked = opened.realBlur
            if (w != null) {
                baseX = w.attributes.x
                baseY = w.attributes.y
                // forcedHidden 时窗上写的是 0，恢复可见该回到主窗原本的基准透明度
                baseAlpha = if (forcedHidden && p.alpha > 0f) p.alpha else w.attributes.alpha
            }
            dialog = dlg
            host = content
            this.row = row
            // dev-826：先试着让这扇窗在系统截图里直接不存在。
            // 成了就完全不用抹（也就不存在「从邻居取色」的重影）；不成再退回登记矩形。
            content.post {
                if (SkipScreenshot.apply(content)) clearSelfRect() else syncSelfRect(lp)
            }
            attachTouch(
                content, row, onTap, onSwipeUp, onSwipeHorizontal, buttonHit,
                onTouchDown, onTouchUp, swipeEnabled, onGroupDrag, onGroupDragEnd
            )
            // 独立窗同样按胶囊形状收触摸（两侧透明区不挡下面应用），口径和主窗一致
            IslandTouchRegion.attach(content)
            // dev-1025：在 Window.Callback 层留痕。若这里都没有 DOWN，说明输入系统没把事件路由给本窗，
            // 问题在遮挡/触摸区域/系统分发，而不是 onTap 或手势判定。
            runCatching {
                w?.let { win ->
                    val cb = win.callback
                    if (cb != null && cb !is TouchDispatchCallback) {
                        win.callback = TouchDispatchCallback(cb, tagLabel, context)
                    }
                }
            }
            IslandTapDiag.recordEvent(
                context, "GLASS", tagLabel, "RowWindowCore",
                "realBlur=${opened.realBlur} cross=${opened.crossBlur} " +
                    "native=${GlassStyle.nativeBlur} radiusFail=${opened.radiusFail != null}"
            )
        }

        if (!ok) {
            // 建不起来就把行还回去，别让行悬空消失
            (content.parent as? ViewGroup)?.removeView(content)
            content.removeView(row)
            GlassStyle.attachFail = "行窗建不起来（${row.javaClass.simpleName}）"
            return false
        }
        // 317 的登记表当时只接了注销，没接登记；这里补回来，大胶囊行窗才是真在账上
        RowWindowRegistry.register(
            this, "大胶囊", tagLabel,
            role = "BIG_ROW", kind = "APP_API"
        ) { forceDismiss() }
        return true
    }

    /** 整组拖动：只挪窗，不改回弹基准（baseY 留给松开后归位） */
    /**
     * 新建行窗入场：从左侧 16dp 处滑到落点 + 同一条 0.12→0.72→1 的 alpha 曲线，
     * 和主窗里新增一行（CapsuleAnimator.rowEnter）同一口径。
     * 以前独立窗 show 完就硬出现，新消息比主窗那条少了一整段入场。
     */
    fun enterIn(
        delayMs: Int = 0,
        alphaOverride: Float = -1f,
        toXOverride: Int = Int.MIN_VALUE,
        shownDelayMs: Int = -1
    ) {
        if (!CapsuleAnimator.ENABLED) {
            if (alphaOverride >= 0f) setAlpha(alphaOverride)
            CapsuleOverlapProbe.report("大胶囊", tagLabel, yNow(), heightNow())
            return
        }
        CapsuleOverlapProbe.report("大胶囊", tagLabel, yNow(), heightNow())
        // 自己正在入场：这段时间窗口的 x / alpha 归动画管，外面的「抄主窗 x」必须让路，
        // 否则整窗入场时每帧被抄一次，320ms 的滑动会被拍回主窗当前位置。
        selfEntering = true
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        enterAnimator?.cancel()
        enterAnimator = null
        // 整窗入场期间建出来的拆窗，show() 那一刻主窗 alpha 还是 0，克隆出来的 baseAlpha 是 0：
        // 直接用它做淡入就是「0 → 0」，看得见窗、看不见东西。这里允许显式给一个基准透明度。
        val baseAlphaUsed = if (alphaOverride >= 0f) alphaOverride else baseAlpha
        baseAlpha = baseAlphaUsed
        // 落点 x 必须由调用方按「当前布局位置」显式给出，并覆盖掉从主窗克隆来的屏外值。
        val toX = if (toXOverride != Int.MIN_VALUE) toXOverride else a.x
        baseX = toX
        // 完整屏外起点：包含 CENTER_HORIZONTAL 的居中偏置，不能只减窗宽 + 16dp，
        // 否则 1080 屏、880 窗时右缘还会露出 52px，入场第一帧就是一条闪边。
        val fromX = RowMotion.enterStartX(
            a.width, context.resources.displayMetrics.widthPixels, toX,
            dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
        )
        // 有延迟的窗也必须当场停在屏外 + alpha=0，不能先落点亮着等 90/180ms；
        // 同时 baseX 归位到落点，等真正起跑时不要再回写一次落点。
        a.x = fromX
        a.alpha = 0f
        pushWindowAttributes(w, a)
        invalidateRowGlass()
        if (delayMs > 0) {
            val shown = if (shownDelayMs >= 0) shownDelayMs else delayMs
            host?.postDelayed(
                { if (hasRow()) enterIn(0, alphaOverride, toXOverride, shown) },
                delayMs.toLong()
            )
            return
        }
        // 时间轴和曲线在 RowMotion 里：和小面板的行窗共用同一份
        enterAnimator = RowMotion.enter(
            fromX = fromX,
            toX = toX,
            baseAlpha = baseAlphaUsed,
            delayMs = 0L,
            apply = { x, alpha -> applyFrame(w, x, alpha) },
            onEnd = {
                enterAnimator = null
                selfEntering = false
            },
            onPerf = { frames, elapsedMs, maxGapMs, canceled ->
                IslandTapDiag.recordEvent(
                    context, "PERF", "大胶囊入场", "CapsuleRowWindow",
                    "行=${rowLabel()} 帧=$frames 时长=${elapsedMs}ms " +
                        "最大帧隔=${maxGapMs}ms 平均=${if (frames > 1) elapsedMs / (frames - 1) else 0}ms " +
                        "帧率=${RowMotion.frameRateText(frames, elapsedMs)}fps" +
                        if (canceled) " 取消=是" else ""
                )
            }
        )
        enterAnimator?.start()
        IslandTapDiag.recordEvent(
            context, "ENTRY", "行窗入场", "CapsuleRowWindow",
            "${rowLabel()} 起跑=${if (shownDelayMs >= 0) shownDelayMs else 0}ms " +
                "from=$fromX → $toX 时长=${CapsuleSwipe.ENTER_MS} " +
                "alpha=$baseAlphaUsed y=$(w.attributes?.y ?: -1)"
        )
    }

    /**
     * 整窗入场还没真正起跑（收批那 30~200ms）时建出来的拆窗：先停在屏外、全透明，
     * 等主窗真的开始飞了再按序号左入。
     *
     * 以前这几十毫秒里建出来的窗直接就起跑了，比主窗还早到位 —— 四颗看着像一起冒出来，
     * 而不是依次左入。停在这里时 selfEntering=true，syncSplitWindowX 不会把它提前拖出来。
     */
    fun parkOffscreen(toX: Int) {
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        enterAnimator?.cancel()
        enterAnimator = null
        selfEntering = true
        val off = RowMotion.enterStartX(
            a.width, context.resources.displayMetrics.widthPixels, toX,
            dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
        )
        a.x = off
        a.alpha = 0f
        host?.alpha = 1f
        baseX = toX
        pushWindowAttributes(w, a)
        invalidateRowGlass()
    }

    /** 把 (x, alpha) 写进这扇窗：动效层只算数值，写窗是各窗自己的事 */
    private fun applyFrame(w: Window, x: Int, alpha: Float) {
        val p = w.attributes ?: return
        p.x = x
        // 强制隐身期间不许逐帧点亮：宿主接管后这扇窗的行入场如果还在跑，
        // 每帧都会把 alpha 从 0 拉回 1 —— 屏上就是「App 一枚 + 宿主一枚」两颗一起滑进来
        p.alpha = if (forcedHidden) 0f else alpha.coerceIn(0f, 1f)
        host?.alpha = 1f
        pushWindowAttributes(w, p)
        invalidateRowGlass()
    }

    /** 日志里认人用：这扇窗装的是哪一行 */
    private fun rowLabel(): String {
        val r = row ?: return "无行"
        return r.javaClass.simpleName
    }

    /**
     * 只动 x：整块胶囊做「整窗左入 / 右出」时，主窗的 p.x 每帧在变，
     * 拆出去的独立窗却各自停在建窗那一刻的 x 上 —— 建窗时主窗还在屏外，
     * 于是这几扇窗永远留在 x≈-900 的屏幕左侧外：**看得见日志、看不见胶囊**。
     * 由主窗入场帧回调统一驱动，整组当一块刚体滑。
     */
    fun setWindowX(x: Int) {
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        if (a.x == x) return
        a.x = x
        baseX = x
        pushWindowAttributes(w, a)
        invalidateRowGlass()
    }

    /** dev-1022：转屏/改宽度后把拆窗宽度同步成主窗当前宽度（同宽时直接跳过，不触发 relayout） */
    fun setWindowWidth(width: Int) {
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        if (width <= 0 || a.width == width) return
        a.width = width
        pushWindowAttributes(w, a)
        invalidateRowGlass()
    }

    /** 当前落位 y（屏幕 px）；没窗返回 Int.MIN_VALUE */
    fun yNow(): Int = dialog?.window?.attributes?.y ?: Int.MIN_VALUE

    /** 当前窗高（px）；重叠自检用，没窗返回 0 */
    fun heightNow(): Int = dialog?.window?.attributes?.height ?: 0

    /** 当前窗口透明度；没窗返回 1（当作不透明，别让调用方误判成「已经淡没了」） */
    fun alphaNow(): Float = if (forcedHidden) 0f else (dialog?.window?.attributes?.alpha ?: 1f)

    /**
     * dev-825：把这一行窗口在屏幕上的真实矩形报给快照链路（抓帧时要把自己抹掉）。
     *
     * 不能靠 View.getLocationOnScreen：这些行是 Dialog/overlay 窗，拖动时动的是窗口，
     * View 内容不变、onDraw 不一定跑；而且 overlay 窗里读出来的坐标不可靠（实测）。
     * 这里直接用窗口参数算：gravity = TOP|CENTER_HORIZONTAL，所以 left = (屏宽-窗宽)/2 + x。
     */
    private val selfRectKey = Any()

    private fun syncSelfRect(p: WindowManager.LayoutParams) {
        runCatching {
            val dm = context.resources.displayMetrics
            val screenW = dm.widthPixels
            val screenH = dm.heightPixels
            val left = (screenW - p.width) / 2 + p.x
            val right = left + p.width
            val top = p.y
            val bottom = p.y + p.height
            // dev-833：整块在屏外就别登记。
            // 收起动画会把窗推到 x=-980，那一瞬间记下来的全是废矩形 ——
            // 诊断里「固定矩形=9 个」有一半是这种，白占名单还越攒越多。
            if (right <= 0 || left >= screenW || bottom <= 0 || top >= screenH) {
                GlassSnapshot.clearSelfRect(selfRectKey)
                return@runCatching
            }
            GlassSnapshot.setSelfRect(selfRectKey, left, top, right, bottom)
        }
    }

    private fun clearSelfRect() {
        runCatching { GlassSnapshot.clearSelfRect(selfRectKey) }
    }

    /** dev-870：窗体平移/改属性后强制玻璃按新屏幕位置重采样（大/小胶囊统一入口） */
    fun invalidateRowGlass() {
        // dev-1009：胶囊玻璃挂在窗口背景（decorView）上，逐帧只需重画 decorView。
        // 以前同时 invalidate host 和 row，等于每帧让整行文字/图标也重新录制显示列表；
        // 4 扇窗同时动时这部分白白占满主线程。decorView 拿不到时才退回子层重绘。
        val decor = dialog?.window?.decorView
        if (decor != null) {
            runCatching { decor.invalidate() }
        } else {
            runCatching { host?.invalidate() }
            runCatching { row?.invalidate() }
        }
    }

    fun offsetY(y: Int) {
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        if (p.y == y) return
        p.y = y
        pushWindowAttributes(w, p)
        syncSelfRect(p)
        invalidateRowGlass()
    }

    /** 只动 y：窗口位置跟着主窗让位/回弹 */
    fun moveTo(y: Int) {
        // 正在朝这个目标做补位动画：别硬落位把它打断（主窗高度动画每帧都会
        // 调 relayout → moveTo，不拦的话补位永远是瞬移）
        if (moveAnimator?.isRunning == true && moveTargetY == y) return
        moveAnimator?.cancel()
        moveAnimator = null
        moveTargetY = -1
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        if (p.y == y) return
        p.y = y
        baseY = y
        pushWindowAttributes(w, p)
        syncSelfRect(p)
        // 窗挪了，行在屏幕上的位置也跟着变：自绘玻璃必须重采样，否则糊影会粘在原处
        invalidateRowGlass()
        // 重叠自检：把这次落位的真实 y/高报进去（只观测，不改位置）
        CapsuleOverlapProbe.report("大胶囊", tagLabel, y, heightNow())
        // 回读校验：通话刚摘窗那一拍，系统正在重新布局这批窗，写入偶尔不生效
        //（06:14 / 06:36 两次日志都撞到 `槽位重排 第0槽 423 → 247（回读=423 未生效）`）。
        // 这一拍丢了就意味着消息行永远停在通话的槽位上，所以补写，最多补 4 次、逐帧退避，
        // 每次补完都回读，成功/放弃都写日志——不再有「补了但不知道有没有补上」。
        if (runCatching { w.attributes.y }.getOrNull() != y) {
            moveToken++
            retryMoveY(y, moveToken, attempt = 1)
        }
    }

    /**
     * 槽位 y 补写：系统正在重排这批窗时，第一次写入可能被吞。
     * 逐帧重试（16ms 起，第 n 次退避 n 帧），每次写完回读；目标变了就立刻放弃，避免和新目标打架。
     */
    private fun retryMoveY(targetY: Int, token: Int, attempt: Int) {
        if (attempt > 4) {
            IslandTapDiag.recordEvent(
                context, "STACK", tagLabel, "RowWindowCore",
                "槽位重排 补写放弃 y=$targetY 回读=${runCatching { dialog?.window?.attributes?.y }.getOrNull()}"
            )
            return
        }
        host?.postDelayed({
            if (token != moveToken) return@postDelayed
            val w2 = dialog?.window
            val a2 = w2?.attributes
            if (w2 == null || a2 == null) {
                retryMoveY(targetY, token, attempt + 1)
                return@postDelayed
            }
            if (a2.y == targetY) {
                IslandTapDiag.recordEvent(
                    context, "STACK", tagLabel, "RowWindowCore",
                    "槽位重排 补写生效 y=$targetY 第${attempt}次"
                )
                return@postDelayed
            }
            a2.y = targetY
            baseY = targetY
            pushWindowAttributes(w2, a2)
            invalidateRowGlass()
            retryMoveY(targetY, token, attempt + 1)
        }, 16L * attempt)
    }

    private var upAnimator: ValueAnimator? = null

    /** 上滑收起：整扇窗上浮 28dp 淡出（和主窗 fadeUpRow / fadeUp 同一口径），结束后回调收行 */
    fun fadeUpOut(dpUp: Float = 28f, onEnd: () -> Unit) {
        val w = dialog?.window ?: run { onEnd(); return }
        val fromY = w.attributes?.y ?: run { onEnd(); return }
        val fromA = w.attributes?.alpha ?: 1f
        val upPx = dpUp * context.resources.displayMetrics.density
        moveAnimator?.cancel()
        moveAnimator = null
        moveTargetY = -1
        enterAnimator?.cancel()
        enterAnimator = null
        upAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            // 以前是 200ms Decelerate(1.2)：比主窗行短 30ms、曲线也不同，
            // 同一场收起里独立行先到黑。改成和 fadeUpRow 完全一致的 230ms 默认加减速。
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                val p = w.attributes ?: return@addUpdateListener
                p.y = (fromY - upPx * f).toInt()
                p.alpha = if (forcedHidden) 0f else (fromA * (1f - f)).coerceIn(0f, 1f)
                pushWindowAttributes(w, p)
                invalidateRowGlass()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    upAnimator = null
                    onEnd()
                }
            })
        }
        upAnimator = anim
        anim.start()
    }

    /** 横滑收起：停在当前位移原地纯 alpha 淡出（不接右出动画） */
    fun fadeOut(onEnd: () -> Unit) {
        val w = dialog?.window ?: run { onEnd(); return }
        val a = w.attributes ?: run { onEnd(); return }
        val fromA = a.alpha.coerceIn(0f, 1f)
        enterAnimator?.cancel()
        enterAnimator = null
        backAnimator?.cancel()
        backAnimator = null
        moveAnimator?.cancel()
        moveAnimator = null
        moveTargetY = -1
        upAnimator?.cancel()
        upAnimator = null
        if (!CapsuleAnimator.ENABLED || fromA <= 0.01f) {
            a.alpha = 0f
            pushWindowAttributes(w, a)
            invalidateRowGlass()
            onEnd()
            return
        }
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXIT_MS
            addUpdateListener { va ->
                val f = (va.animatedValue as Float).coerceIn(0f, 1f)
                val p = w.attributes ?: return@addUpdateListener
                p.alpha = if (forcedHidden) 0f else (fromA * (1f - f)).coerceIn(0f, 1f)
                pushWindowAttributes(w, p)
                invalidateRowGlass()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    backAnimator = null
                    onEnd()
                }
            })
        }
        backAnimator = anim
        anim.start()
    }

    /**
     * 手动上滑 / 横滑收起整块：和主窗 [MediaIslandView.fadeOutPanel] 同一条 230ms Accelerate(1.4)，
     * 只动窗口 alpha、不做位移。以前主窗淡出时独立窗原地不动，最后一起被摘掉，
     * 观感是「主胶囊没了，下面几枚还亮着突然消失」。
     */
    fun fadeOutWithPanel(onEnd: (() -> Unit)? = null) {
        val w = dialog?.window ?: run { onEnd?.invoke(); return }
        val a = w.attributes ?: run { onEnd?.invoke(); return }
        val fromA = a.alpha.coerceIn(0f, 1f)
        if (fromA <= 0.01f) {
            onEnd?.invoke()
            return
        }
        enterAnimator?.cancel()
        enterAnimator = null
        upAnimator?.cancel()
        upAnimator = null
        backAnimator?.cancel()
        backAnimator = null
        val anim = ValueAnimator.ofFloat(fromA, 0f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            interpolator = android.view.animation.AccelerateInterpolator(1.4f)
            addUpdateListener { va ->
                val p = w.attributes ?: return@addUpdateListener
                p.alpha = if (forcedHidden) 0f else (va.animatedValue as Float).coerceIn(0f, 1f)
                pushWindowAttributes(w, p)
                invalidateRowGlass()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    onEnd?.invoke()
                }
            })
        }
        anim.start()
    }

    private var moveAnimator: ValueAnimator? = null
    private var moveTargetY = -1

    /** 槽位补写令牌：每次新的 moveTo 自增，旧的补写任务看到令牌变了就退出 */
    private var moveToken = 0

    /** 补位：整扇窗按行高平滑上移（和主窗收缩同一条 190ms 减速曲线） */
    fun moveToAnimated(y: Int, durationMs: Long = CapsuleSwipe.Y_SHIFT_MS.toLong()) {
        val w = dialog?.window ?: return
        val from = w.attributes?.y ?: return
        if (from == y) return
        if (moveAnimator?.isRunning == true && moveTargetY == y) return
        if (!CapsuleAnimator.ENABLED) { moveTo(y); return }
        moveAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(from.toFloat(), y.toFloat()).apply {
            this.duration = durationMs
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val yy = (a.animatedValue as Float).toInt()
                val p = w.attributes ?: return@addUpdateListener
                if (p.y == yy) return@addUpdateListener
                p.y = yy
                baseY = yy
                pushWindowAttributes(w, p)
                invalidateRowGlass()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    moveAnimator = null
                    moveTargetY = -1
                    baseY = y
                }
            })
        }
        moveTargetY = y
        moveAnimator = anim
        anim.start()
    }

    /** 行级动画每帧：窗体跟手平移到 base + 行位移，透明度和行一致 */
    fun follow(tx: Float, ty: Float, alpha: Float) {
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        a.x = (baseX + tx).toInt()
        a.y = (baseY + ty).toInt()
        // 乘上窗的基准透明度（横屏视频 30%）：直接写 a 会让暗窗在动画第一帧跳亮
        // 宿主接管期直接写 0：入场动画每帧 follow() 都会重写 alpha，
        // 只靠 setAlpha(0) 会被下一帧还原成 1——18:01 那次拆窗右出起点 alpha=1 就是这么来的
        a.alpha = if (forcedHidden) 0f else (baseAlpha * alpha).coerceIn(0f, 1f)
        host?.alpha = 1f
        pushWindowAttributes(w, a)
        invalidateRowGlass()
    }

    /**
     * dev-1027 §19.184：正常显示态不再把场景透明度写到 WindowManager alpha。
     * Flyme 12 上横屏窗口 alpha=0.3 后输入事件不路由；应用内 decor alpha 只影响绘制，
     * 不改变窗口触摸区域。宿主强制隐藏仍走窗口表面 alpha=0 + NOT_TOUCHABLE。
     */
    private fun pushWindowAttributes(
        w: android.view.Window,
        p: android.view.WindowManager.LayoutParams
    ) {
        val logicalAlpha = p.alpha.coerceIn(0f, 1f)
        if (forcedHidden) {
            w.decorView.alpha = 1f
            IslandLayout.applyWindowBackgroundScale(w, context)
            IslandLayout.applyBackgroundScale(row, context)
            p.alpha = 0f
            runCatching { w.attributes = p }
            return
        }
        // dev-1029 §19.186：横屏拆窗也按内容 70% / 背景 30% 分层，窗口表面 alpha 保持 1。
        w.decorView.alpha = IslandLayout.foregroundAlpha(context, logicalAlpha)
        IslandLayout.applyWindowBackgroundScale(w, context)
        IslandLayout.applyBackgroundScale(row, context)
        p.alpha = 1f
        runCatching { w.attributes = p }
        // p 常是调用方持有的 attributes 副本；保留逻辑 alpha，供动画归一化和诊断继续读取。
        p.alpha = logicalAlpha
    }

    fun setAlpha(a: Float) {
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        val want = if (forcedHidden) 0f else a
        val wantDecor = if (forcedHidden) 1f else IslandLayout.foregroundAlpha(context, want)
        if (p.alpha == want && kotlin.math.abs(w.decorView.alpha - wantDecor) < 0.001f) return
        p.alpha = want
        pushWindowAttributes(w, p)
        invalidateRowGlass()
    }

    /** 场景基准透明度（横屏视频 30%）变化：同步修改 baseAlpha，避免跟手/回弹又跳回 1 */
    fun setBaseAlpha(a: Float) {
        val want = a.coerceIn(0f, 1f)
        if (baseAlpha == want) return
        baseAlpha = want
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        p.alpha = if (forcedHidden) 0f else baseAlpha
        pushWindowAttributes(w, p)
        invalidateRowGlass()
    }

    /**
     * 宿主接管时这扇独立窗既不该露脸，也不该吃触摸。
     * alpha=0 的窗照样能收到 DOWN，17:20:50.466 那次横滑就是 App 的拆窗接走的——
     * 宿主手势根本没拿到，两边各有一套手势，迟早打架。
     */
    /**
     * 宿主接管 / 交还：一扇窗级的"彻底隐身"开关。
     * 比 setAlpha(0) 强的地方是它能在入场 follow() 每帧里继续压住 alpha，
     * 新建窗、补位动画、行入场都不会把它点亮。
     */
    fun setForcedHidden(on: Boolean) {
        if (forcedHidden == on) return
        forcedHidden = on
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        if (on) {
            // 正在跑的行入场动画每帧都会 applyFrame：只把 alpha 设成 0 会被下一帧点亮，
            // 而且窗会继续「隐身地」滑到落点。这里直接掐掉，把 x 落回静止位。
            enterAnimator?.cancel()
            enterAnimator = null
            selfEntering = false
            backAnimator?.cancel()
            backAnimator = null
            upAnimator?.cancel()
            upAnimator = null
            moveAnimator?.cancel()
            moveAnimator = null
            moveTargetY = -1
            p.x = baseX
        }
        p.alpha = if (on) 0f else baseAlpha
        val flag = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        p.flags = if (on) p.flags or flag else p.flags and flag.inv()
        pushWindowAttributes(w, p)
        invalidateRowGlass()
    }

    fun setTouchable(on: Boolean) {
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        val flag = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val want = if (on) p.flags and flag.inv() else p.flags or flag
        if (want == p.flags) return
        p.flags = want
        pushWindowAttributes(w, p)
        invalidateRowGlass()
    }

    /**
     * 整块自动回缩 / 点按跳转时，这扇独立窗跟着主窗逐行右出：
     * 窗 x 滑出屏右缘 + alpha 走到 0，结束后真撤窗。不走原地淡出。
     */
    fun exitRight(onEnd: () -> Unit, delayMs: Long = 0L) {
        val w = dialog?.window
        val a = w?.attributes
        if (w == null || a == null) {
            onEnd()
            return
        }
        backAnimator?.cancel()
        backAnimator = null
        // 和大胶囊行窗同口径：右出前先停掉还在跑的入场/上移/纵移，避免两条动画同时
        // 往同一扇窗写 x / alpha，起飞第一帧被旧动画拉回去（视觉上就是一次小跳）。
        enterAnimator?.cancel()
        enterAnimator = null
        moveAnimator?.cancel()
        moveAnimator = null
        upAnimator?.cancel()
        upAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            a.x = context.resources.displayMetrics.widthPixels
            a.alpha = 0f
            host?.alpha = 0f
            pushWindowAttributes(w, a)
            invalidateRowGlass()
            // 不在这里撤窗：交给随后的 hide() 统一摘（退场途中可能被新消息撤销，
            // 提前撤窗会把这一行摘出窗，撤销后主窗就留一条空槽）
            onEnd()
            return
        }
        val fromX = a.x
        val startA = a.alpha.coerceIn(0f, 1f)
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        IslandTapDiag.recordEvent(
            context, "EXIT", tagLabel, "CapsuleRowWindow",
            "拆窗右出 延迟=${delayMs}ms 时长=${CapsuleSwipe.EXIT_MS}ms " +
                "fromX=$fromX → $toX alpha=${"%.2f".format(startA)}"
        )
        // 时间和 alpha 曲线都在 RowMotion：时间线性（AccelDecel 会让前 1/4 只淡不动），
        // alpha 前 30% 保持 1 再淡 —— 和主窗 rowsOutRight、小面板行窗完全同一条
        backAnimator = RowMotion.exit(
            fromX = fromX,
            fromAlpha = startA,
            toX = toX.toInt(),
            delayMs = delayMs,
            apply = { x, alpha -> applyFrame(w, x, alpha) },
            onEnd = {
                backAnimator = null
                onEnd()
            },
            onPerf = { frames, elapsedMs, maxGapMs, canceled ->
                IslandTapDiag.recordEvent(
                    context, "PERF", "大胶囊退场", "CapsuleRowWindow",
                    "行=${rowLabel()} 延迟=${delayMs}ms 帧=$frames 时长=${elapsedMs}ms " +
                        "最大帧隔=${maxGapMs}ms 平均=${if (frames > 1) elapsedMs / (frames - 1) else 0}ms " +
                        "帧率=${RowMotion.frameRateText(frames, elapsedMs)}fps" +
                        if (canceled) " 取消=是" else ""
                )
            }
        )
        backAnimator?.start()
    }

    /** 退场途中被撤销（新消息到达）：把已飞出/已透明的窗拉回静止位 */
    fun cancelExit() {
        backAnimator?.cancel()
        backAnimator = null
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        a.x = baseX
        a.y = baseY
        // 宿主接管期拆窗是强制隐身态：撤销退场也必须保持透明，不能把 alpha 还原成 1 露出来
        a.alpha = if (forcedHidden) 0f else baseAlpha
        host?.alpha = 1f
        pushWindowAttributes(w, a)
        invalidateRowGlass()
    }

    /** 设置里改了亮度/磨砂、或系统模糊通道中途变脸：把窗背景 + 行背景按当前判定重刷 */
    fun refreshBackground() {
        val w = dialog?.window ?: return
        val h = host ?: return
        val cornerPx = GlassStyle.capsuleCornerPx(context, rowHPx().toFloat(), rowHPx().toFloat())
        val glassOn = GlassStyle.enabled(context)
        // 与 show() 同一口径：磨砂开着时材质只给窗背景一层，行必须透明，
        // 否则「窗快照玻璃 + 行快照玻璃」两层叠色，同组行会一行深一行浅。
        row?.let { r ->
            if (glassOn) r.background = null
            else GlassStyle.applyPillBackground(r, cornerPx, blurBacked = false, useStrip = true)
            IslandLayout.applyBackgroundScale(r, context)
            r.invalidate()
        }
        runCatching {
            w.setBackgroundDrawable(
                if (glassOn)
                    GlassStyle.windowPill(
                        h, cornerPx,
                        blurBacked = windowBlurBacked,
                        trackSnapshot = !windowBlurBacked,
                        useStrip = true,
                        posProvider = GlassStyle.windowPillPosProvider(h, w)
                    )
                else android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            IslandLayout.applyWindowBackgroundScale(w, context)
            // 模糊半径滑杆也走这条：改了要立刻按新半径糊，别等胶囊下次弹出
            if (windowBlurBacked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val px = (GlassStyle.radiusDp(context) * context.resources.displayMetrics.density).toInt()
                runCatching { w.setBackgroundBlurRadius(px) }
            }
            h.invalidate()
        }
    }

    /** 窗被强摘时手指可能还没收到 UP：补一次解除整组暂停，避免计时永久停住 */
    private fun releaseTimerIfHeld() {
        if (!timerHeld) return
        timerHeld = false
        val up = timerUp
        timerUp = null
        up?.invoke()
    }

    fun dismiss() {
        if (GameGuard.isLandscape(context)) {
            IslandTapDiag.noteLandEvent(context, "消息窗收 ${diag()}")
        }
        CapsuleOverlapProbe.forget("大胶囊", tagLabel)
        CapsuleLayoutArbiter.forget(tagLabel)
        upAnimator?.cancel()
        upAnimator = null
        enterAnimator?.cancel()
        enterAnimator = null
        moveAnimator?.cancel()
        moveAnimator = null
        moveTargetY = -1
        row?.let { r -> (r.parent as? ViewGroup)?.removeView(r) }
        row = null
        // 手指还按在屏上时先不撤窗：窗一消失，系统会把余下的手势重新分发成
        // 主窗（音乐岛）的一个新 DOWN，表现就是「上滑消息胶囊把音乐岛一起带走」。
        // 这里先把窗透明留着，等这一轮手势结束（UP/CANCEL）再真正撤掉。
        if (touching) {
            pendingDismiss = true
            host?.alpha = 0f
            runCatching {
                val w = dialog?.window ?: return@runCatching
                val a = w.attributes ?: return@runCatching
                a.alpha = 0f
                pushWindowAttributes(w, a)
                invalidateRowGlass()
            }
            return
        }
        runCatching { dialog?.dismiss() }
        dialog = null
        host = null
        // 真正撤掉才注销。以前这里只 dismiss 不注销，登记表里的旧实例永远不会消失，
        // 每次 reconcile 都会把它们当孤儿重新“拆”一遍，日志里刷几十条，
        // 也让 oldestAgeMs 一直虚高。
        RowWindowRegistry.unregister(this)
    }

    /** 手势结束后补撤被推迟的窗 */
    private fun finishPendingDismiss() {
        if (!pendingDismiss) return
        pendingDismiss = false
        releaseTimerIfHeld()
        runCatching { dialog?.dismiss() }
        dialog = null
        host = null
        RowWindowRegistry.unregister(this)
    }

    /** 无条件撤窗（show 复用实例前用）：不能用会推迟的那条路，否则旧窗留成透明幽灵 */
    private fun forceDismiss() {
        if (GameGuard.isLandscape(context)) {
            IslandTapDiag.noteLandEvent(context, "消息窗强拆 ${diag()}")
        }
        // 窗口没了就把登记撤掉，否则快照会一直抹一块已经不存在的地方
        clearSelfRect()
        releaseTimerIfHeld()
        upAnimator?.cancel()
        upAnimator = null
        enterAnimator?.cancel()
        enterAnimator = null
        moveAnimator?.cancel()
        moveAnimator = null
        moveTargetY = -1
        backAnimator?.cancel()
        backAnimator = null
        row?.let { r -> (r.parent as? ViewGroup)?.removeView(r) }
        row = null
        pendingDismiss = false
        touching = false
        runCatching { dialog?.dismiss() }
        dialog = null
        host = null
        RowWindowRegistry.unregister(this)
    }

    /** 未过阈值：窗带着行平滑回到拖拽起点（x/y/透明度一起收），和主窗同一口径 */
    private fun springBack(toX: Int, toY: Int, horizontal: Boolean) {
        backAnimator?.cancel()
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        host?.alpha = 1f
        // 时长/插值器/收尾全在 RowGesture：和主窗 springWindowBack 是同一份实现
        backAnimator = RowGesture.springWindow(
            window = w,
            p = a,
            toX = toX,
            toY = toY,
            toAlpha = (if (forcedHidden) 0f else baseAlpha).coerceIn(0f, 1f),
            horizontal = horizontal,
            onFrame = { invalidateRowGlass() },
            onEnd = { backAnimator = null }
        )
        backAnimator?.start()
    }

    fun hasRow(): Boolean = row != null

    /** 一行一窗时手势只认这一行：点一下（打开应用）、横滑/上滑（收起这一行），窗体跟手。 */
    private fun attachTouch(
        content: View,
        row: View,
        onTap: (() -> Unit)?,
        onSwipeUp: (() -> Unit)?,
        onSwipeHorizontal: (() -> Unit)? = null,
        buttonHit: ((Float, Float) -> Boolean)? = null,
        onTouchDown: (() -> Unit)? = null,
        onTouchUp: (() -> Unit)? = null,
        swipeEnabled: Boolean = true,
        onGroupDrag: ((Int) -> Unit)? = null,
        onGroupDragEnd: (() -> Unit)? = null
    ) {
        // 按住任意一行下划：整组（主窗 + 所有拆窗行 + 小面板）一起走。
        // 以前这里只改自己那扇窗的 y，其余行按槽位留在原地 —— 四颗胶囊被拖成一串散开的珠子。
        var groupDragStarted = false
        // dev-842：多指/换手时不能拿别的手指的坐标当滑动；主指针抬起即作废本轮手势
        var abortedByPointer = false
        var moveLogged = false
        // dev-1007：拆窗行自己跟手时也按 VSYNC 合并，一帧最多写一次窗口位置
        val moveCoalescer = VsyncCoalescer()
        var moveEventCount = 0
        var downAt = 0L
        var touchTrace = ""
        val density = context.resources.displayMetrics.density
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val gesture = BigCapsuleGesture(density, slop.toFloat())
        var baseX = 0
        var baseY = 0
        content.isClickable = true
        content.setOnTouchListener { _, e ->
            GlassTouchGlow.onTouch(e)
            val w = dialog?.window ?: return@setOnTouchListener true
            val attr = w.attributes ?: return@setOnTouchListener true
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 正在上浮淡出（这一行已经在走退场）：别再把它拉回手势
                    if (upAnimator?.isRunning == true) return@setOnTouchListener true
                    // 通话行的接听/挂断圆钮：命中就把手势让给按钮自己点，不抢横滑。
                    // 注意「让出去」意味着这一整条手势都不再归这扇窗 —— 如果按钮其实在
                    // 另一扇窗里/已经不可见，事件就没人接，表现是「点了完全没反应」。
                    // 所以命中时记一条，别让它变成静默丢事件。
                    if (buttonHit != null && buttonHit(e.rawX, e.rawY)) {
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", tagLabel, "RowWindowCore",
                            "DOWN (${e.rawX.toInt()},${e.rawY.toInt()}) 命中按钮→让出"
                        )
                        return@setOnTouchListener false
                    }
                    backAnimator?.cancel()
                    backAnimator = null
                    // 入场还没跑完就按住：立刻停，别让两种动画同时改 x
                    enterAnimator?.cancel()
                    enterAnimator = null
                    touching = true
                    timerUp = onTouchUp
                    if (onTouchDown != null || onTouchUp != null) {
                        timerHeld = true
                        onTouchDown?.invoke()
                    }
                    gesture.down(e)
                    abortedByPointer = false
                    moveLogged = false
                    moveCoalescer.cancel()
                    moveCoalescer.resetStats()
                    moveEventCount = 0
                    downAt = SystemClock.uptimeMillis()
                    baseX = attr.x
                    baseY = attr.y
                    DockBus.panelGroupDrag?.invoke(0)
                    val rawDownX = e.rawX.toInt()
                    val rawDownY = e.rawY.toInt()
                    touchTrace = "DOWN raw=($rawDownX,$rawDownY) local=(${e.x.toInt()},${e.y.toInt()}) " +
                        "win=(${attr.x},${attr.y}) a=${"%.2f".format(attr.alpha)}"
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", tagLabel, "RowWindowCore",
                        "DOWN (${e.rawX.toInt()},${e.rawY.toInt()}) base=${"%.2f".format(baseAlpha)} " +
                            "win=${"%.2f".format(attr.alpha)}" +
                            if (e.pointerCount > 1) " 指=${e.pointerCount}" else ""
                    )
                    IslandTapDiag.noteTouch(context, tagLabel, touchTrace)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abortedByPointer) return@setOnTouchListener true
                    if (!gesture.move(e)) return@setOnTouchListener true
                    val dx = gesture.dx(e)
                    val dy = gesture.dy(e)
                    if (!moveLogged) {
                        moveLogged = true
                        touchTrace += " → MOVE raw=(${e.rawX.toInt()},${e.rawY.toInt()}) " +
                            "local=(${e.x.toInt()},${e.y.toInt()}) win=(${attr.x},${attr.y}) " +
                            "dx=${dx.toInt()} dy=${dy.toInt()}"
                        IslandTapDiag.noteTouch(context, tagLabel, touchTrace)
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", tagLabel, "RowWindowCore",
                            "MOVE起手 raw=(${e.rawX.toInt()},${e.rawY.toInt()}) " +
                                "dx=${dx.toInt()} dy=${dy.toInt()} 指=${e.pointerCount} " +
                                "t=${SystemClock.uptimeMillis() - downAt}ms"
                        )
                    }
                    moveEventCount++
                    if (gesture.horizontal || dy < 0f) {
                        // 横滑 / 上滑：窗体跟手平移 + 淡出。比例和门槛的唯一出处是 RowGesture，
                        // 主窗、拆窗、小面板共用同一份（以前三处各乘一遍，改一处漏两处）。
                        // 透明度压在**窗口**这一层：只淡 content 的话，窗玻璃会钉在屏上。
                        val tx = if (gesture.horizontal) (baseX + dx).toInt() else attr.x
                        val ty = if (gesture.horizontal) attr.y
                        else (baseY + CapsuleSwipe.upOffset(dy)).toInt()
                        val ta = if (gesture.horizontal) {
                            (baseAlpha * RowGesture.followAlpha(true, density, dx)).coerceIn(0f, 1f)
                        } else {
                            baseAlpha
                        }
                        moveCoalescer.schedule {
                            if (dialog?.window !== w) return@schedule
                            val pNow = w.attributes ?: return@schedule
                            if (pNow.x == tx && pNow.y == ty && pNow.alpha == ta) return@schedule
                            pNow.x = tx
                            pNow.y = ty
                            pNow.alpha = ta
                            pushWindowAttributes(w, pNow)
                            invalidateRowGlass()
                        }
                    } else {
                        // 下划：0.7 阻尼跟随（和主窗同一口径），整组一起下移；不淡出。
                        // 交给宿主统一挪主窗 p.y，再靠 followSplit 把每扇拆窗按槽位带走，
                        // 所以这一支**不能**回写 attr（否则会把刚被带走的窗拍回旧 y）。
                        if (onGroupDrag != null) {
                            groupDragStarted = true
                            onGroupDrag.invoke(CapsuleSwipe.downOffset(dy).toInt())
                            content.alpha = 1f
                            return@setOnTouchListener true
                        }
                        val ty = (baseY + CapsuleSwipe.downOffset(dy)).toInt()
                        val delta = ty - baseY
                        moveCoalescer.schedule {
                            if (dialog?.window !== w) return@schedule
                            val pNow = w.attributes ?: return@schedule
                            if (pNow.y != ty) {
                                pNow.y = ty
                                pNow.alpha = baseAlpha
                                pushWindowAttributes(w, pNow)
                                invalidateRowGlass()
                            }
                            DockBus.panelGroupDrag?.invoke(delta)
                        }
                    }
                    content.alpha = 1f
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", tagLabel, "RowWindowCore",
                        "POINTER_DOWN 多指=${e.pointerCount} 主id=${gesture.pointerId}（忽略）"
                    )
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upId = e.getPointerId(e.actionIndex)
                    if (upId == gesture.pointerId) {
                        // dev-842：按下那根手指先抬起 → 这一轮手势作废。
                        // 以前落到后面的 MOVE/UP 分支：pointer 0 换成剩下那根手指，
                        // dx/dy 一次跳几百像素，被当成上滑 →「点一下胶囊就关了」。
                        abortedByPointer = true
                        touching = false
                        if (timerHeld) {
                            timerHeld = false
                            val up = timerUp
                            timerUp = null
                            up?.invoke()
                        }
                        DockBus.panelGroupRelease?.invoke()
                        moveCoalescer.flush()
                        if (gesture.moved) springBack(baseX, baseY, gesture.horizontal)
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", tagLabel, "RowWindowCore",
                            "POINTER_UP 主指针抬起→本轮手势作废 剩${e.pointerCount - 1}指 " +
                                "moved=${gesture.moved} dx=${gesture.dx(e).toInt()} dy=${gesture.dy(e).toInt()}"
                        )
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", tagLabel, "RowWindowCore",
                            "POINTER_UP 副指抬起 id=$upId（忽略）"
                        )
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (abortedByPointer) {
                        // 主指针那一下已经作废并收过尾：剩下的 UP 只清标记，不判 TAP 也不判 SWIPE
                        abortedByPointer = false
                        touching = false
                        moveCoalescer.cancel()
                        content.post { finishPendingDismiss() }
                        return@setOnTouchListener true
                    }
                    moveCoalescer.flush()
                    if (moveEventCount > 0) {
                        IslandTapDiag.recordEvent(
                            context, "PERF", "拆窗拖动", "RowWindowCore",
                            "触点=$moveEventCount 提交帧=${moveCoalescer.appliedCount} " +
                                "最大帧隔=${moveCoalescer.maxIntervalMs}ms"
                        )
                    }
                    if (timerHeld) {
                        timerHeld = false
                        val up = timerUp
                        timerUp = null
                        up?.invoke()
                    }
                    val dx = gesture.dx(e)
                    val dy = gesture.dy(e)
                    val cancel = e.actionMasked == MotionEvent.ACTION_CANCEL
                    // 坐标 (0,0) 的“UP”是窗被撤掉后系统补发的清理事件，不是真松手：
                    // 以前它把链路刷成「UP dx=-311 dy=-394」，掩盖了“窗在手势中途被移除”。
                    val phantom = cancel || (e.rawX == 0f && e.rawY == 0f && gesture.moved)
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", tagLabel, "RowWindowCore",
                        // alpha 放最前面：这行在状态栏里会被按宽度截断，放末尾等于没打
                        "${if (cancel) "CANCEL" else "UP"} a=${"%.2f".format(w.attributes?.alpha ?: 0f)} " +
                            "dx=${dx.toInt()} dy=${dy.toInt()} moved=${gesture.moved} " +
                            "t=${SystemClock.uptimeMillis() - downAt}ms" +
                            if (phantom && cancel) "（手势被系统中断）" else ""
                    )
                    IslandTapDiag.noteTouch(
                        context,
                        tagLabel,
                        "$touchTrace → ${if (cancel) "CANCEL" else "UP"} " +
                            "raw=(${e.rawX.toInt()},${e.rawY.toInt()}) local=(${e.x.toInt()},${e.y.toInt()}) " +
                            "win=(${attr.x},${attr.y}) dx=${dx.toInt()} dy=${dy.toInt()} " +
                            "moved=${gesture.moved} t=${SystemClock.uptimeMillis() - downAt}ms"
                    )
                    touching = false
                    DockBus.panelGroupRelease?.invoke()
                    if (gesture.moved && !cancel && !phantom) {
                        val horizontalAction = onSwipeHorizontal ?: onSwipeUp
                        // 设置里关掉「允许手势」后，和主窗一样：跟手照旧，但不划走，松手回弹
                        val upOk = swipeEnabled && gesture.upReached(e) && onSwipeUp != null
                        val horizontalOk = swipeEnabled && gesture.horizontalReached(e) &&
                            horizontalAction != null
                        if (upOk) {
                            if (!gesture.swipeFired) {
                                gesture.markSwipeFired()
                                IslandTapDiag.recordEvent(
                                    context, "SWIPE", tagLabel, "RowWindowCore",
                                    "上滑 dx=${dx.toInt()} dy=${dy.toInt()}"
                                )
                                onSwipeUp?.invoke()
                            }
                        } else if (horizontalOk) {
                            if (!gesture.swipeFired) {
                                gesture.markSwipeFired()
                                IslandTapDiag.recordEvent(
                                    context, "SWIPE", tagLabel, "RowWindowCore",
                                    "横滑 dx=${dx.toInt()} dy=${dy.toInt()}"
                                )
                                horizontalAction?.invoke()
                            }
                        } else if (groupDragStarted) {
                            // 下划没到「划走」的语义：整组回弹到动手前的位置
                            groupDragStarted = false
                            onGroupDragEnd?.invoke()
                        } else {
                            // 没过阈值：整窗（x/y/透明度）平滑回拖拽起点，不能硬落——
                            // 上划后回下划时硬复位会显得卡在半空
                            springBack(baseX, baseY, gesture.horizontal)
                        }
                    } else if (!gesture.moved && !cancel) {
                        IslandTapDiag.recordEvent(
                            context, "TAP", tagLabel, "RowWindowCore", "点按打开应用"
                        )
                        IslandTapDiag.noteTouch(context, tagLabel, "TAP 点按打开应用｜$touchTrace")
                        onTap?.invoke()
                    }
                    // 推迟到这一轮事件分发之后再真撤窗：在 UP 回调里同步 dismiss，
                    // 系统会把它当“手势中断”再给主窗补一个 DOWN。
                    content.post { finishPendingDismiss() }
                }
            }
            true
        }
        row.isClickable = false
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    /** dev-1025：只记录 Window 层是否收到输入，不消费、不改变原有分发。 */
    private class TouchDispatchCallback(
        private val delegate: Window.Callback,
        private val label: String,
        context: Context
    ) : Window.Callback by delegate {

        private val appContext: Context = context.applicationContext ?: context

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            if (event != null) {
                // dev-1036 §19.196：窗口级兜底追踪，子按钮消费事件时也能拿到指尖光晕坐标
                GlassTouchGlow.onTouch(event)
                val action = when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> "DOWN"
                    MotionEvent.ACTION_UP -> "UP"
                    MotionEvent.ACTION_CANCEL -> "CANCEL"
                    else -> null
                }
                if (action != null) {
                    runCatching {
                        IslandTapDiag.noteTouch(
                            appContext, label,
                            "WIN $action raw=(${event.rawX.toInt()},${event.rawY.toInt()})"
                        )
                    }
                }
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    /** 一扇已经铺好材质的胶囊窗 */
    class PillWindow(
        val dialog: Dialog,
        val realBlur: Boolean,
        val crossBlur: Boolean,
        val radiusFail: Throwable?
    )

    companion object {
        /** dev-1041 §19.205：用加锁的弱引用列表替代 WeakHashMap 迭代，避免 GC 清理弱键时 toList() 抛 NoSuchElementException */
        private val allRowsLock = Any()
        private val allRows = ArrayList<java.lang.ref.WeakReference<RowWindowCore>>()

        /** 设置页改完参数立刻让所有在屏胶囊重画一遍（锁内只取快照，刷新回调在锁外执行） */
        fun refreshAll() {
            val snapshot = synchronized(allRowsLock) {
                allRows.removeAll { it.get() == null }
                allRows.mapNotNull { it.get() }
            }
            snapshot.forEach { runCatching { it.refreshBackground() } }
        }

        /**
         * 建一扇「胶囊窗」：Dialog 承载 + 窗级背景 Drawable + 真实时模糊半径。
         *
         * 这是两个面板里最容易走偏的一段 —— 半径什么时候设（show 前 ViewRootImpl 还没建，
         * 抛 NPE 是预期）、设失败怎么回退（立刻换回快照玻璃，否则窗里只剩一层薄 tint）、
         * 圆角给谁（窗背景的 outline）—— 以前大胶囊和小面板各写一遍，
         * 修了一边另一边就悄悄落后。现在只有这一份。
         *
         * @param params 调用方自己算好的最终 LayoutParams（宽/高/x/y/type/flags 全部以它为准）
         * @param wantBlur 调用方按自己的判据算出的「这扇窗配不配走真模糊」
         */
        fun openPillWindow(
            context: Context,
            params: WindowManager.LayoutParams,
            content: View,
            cornerPx: Float,
            wantBlur: Boolean,
            livePosProvider: (() -> IntArray)? = null
        ): PillWindow? {
            val glassOn = GlassStyle.enabled(context)
            val density = context.resources.displayMetrics.density
            val blurPx = (GlassStyle.radiusDp(context) * density).toInt()
            val wm = context.getSystemService(WindowManager::class.java)
            val crossBlur = runCatching {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled()
            }.getOrElse { false }
            val realBlur = glassOn && wantBlur && crossBlur
            return runCatching {
                val dlg = Dialog(context, R.style.CapsuleDialog)
                dlg.setCancelable(false)
                dlg.setCanceledOnTouchOutside(false)
                val w = dlg.window ?: return@runCatching null
                w.setType(params.type)
                w.addFlags(params.flags)
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                w.setDimAmount(0f)
                w.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                val posProvider = livePosProvider ?: GlassStyle.windowPillPosProvider(content, w)
                w.setBackgroundDrawable(
                    if (glassOn) GlassStyle.windowPill(
                        content, cornerPx,
                        blurBacked = realBlur,
                        trackSnapshot = !realBlur,
                        useStrip = true,
                        posProvider = posProvider
                    ) else android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                )
                dlg.setContentView(content)
                // dev-1027：首帧也把逻辑 alpha 放到 decor，WMS 窗口表面 alpha 保持 1。
                // dev-1029 §19.186：横屏拆窗首帧同样按内容 70% / 玻璃 30% 分层。
                val initialAlpha = params.alpha
                w.decorView.alpha = IslandLayout.foregroundAlpha(context, initialAlpha)
                IslandLayout.applyWindowBackgroundScale(w, context)
                params.alpha = 1f
                w.attributes = params
                params.alpha = initialAlpha
                if (realBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // show 前 ViewRootImpl 还没建，NPE 是预期；只看 show 后那一次
                    runCatching { w.setBackgroundBlurRadius(blurPx) }
                }
                dlg.show()
                if (GameGuard.isLandscape(context)) {
                    val la = w.attributes
                    IslandTapDiag.noteLandEvent(
                        context,
                        "消息窗展 (${la.x},${la.y}) ${la.width}x${la.height}" +
                            " a=${"%.2f".format(la.alpha)}/d=${"%.2f".format(w.decorView.alpha)}"
                    )
                }
                var radiusFail: Throwable? = null
                if (realBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { w.setBackgroundBlurRadius(blurPx) }.onFailure { radiusFail = it }
                }
                if (radiusFail != null) {
                    // 半径没设上就别硬撑真模糊：立刻切回快照玻璃
                    w.setBackgroundDrawable(
                        GlassStyle.windowPill(
                            content, cornerPx, blurBacked = false, trackSnapshot = true,
                            useStrip = true, posProvider = posProvider
                        )
                    )
                    IslandLayout.applyWindowBackgroundScale(w, context)
                }
                PillWindow(dlg, realBlur && radiusFail == null, crossBlur, radiusFail)
            }.getOrElse { null }
        }
    }
}

/**
 * 大胶囊的一行一扇窗。
 *
 * 结构上它现在只是一层壳：[RowWindowCore] 是**两个面板共用的行窗后端**（建窗、窗级真模糊、
 * 左入 / 泊位放行 / 右出 / 上滑淡出 / 补位 / 跟手全部在里面），大胶囊和小面板都挂这一份。
 * 以前小面板另有一套 `AppRowPanel.RowWindow`，两边各自实现同一件事，动效一改就要改两处，
 * 「两个写入方抢同一个 y」那类 bug 也是这么来的。
 */
/**
 * 大胶囊的一行一窗。
 *
 * [label] 是这扇窗在日志里的名字（音乐行独立窗 / 通话行独立窗 / 下载行独立窗 / 消息行独立窗）。
 * 以前不传，全部落回基类默认值「消息行独立窗」—— 日志里四扇窗长得一模一样，
 * 排查「点音乐岛没反应」时看不出那条 TOUCH 到底是谁收到的。
 */
class CapsuleRowWindow(context: Context, private val label: String = "行独立窗") : RowWindowCore(context) {
    override val tagLabel: String get() = label
}
