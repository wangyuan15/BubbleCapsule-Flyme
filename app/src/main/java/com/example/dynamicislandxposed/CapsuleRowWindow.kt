package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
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

    /** 入场 alpha 曲线：和 CapsuleAnimator.rowEnter 同一条 0.12 → 0.72 → 1 */
    private fun enterCurve(f: Float): Float = CapsuleAnimator.enterAlpha(f)

    /** 退场 alpha 曲线：和 CapsuleAnimator.rowsOutRight / rowSwipeOut 同一条 1 → 0.7 → 0.16 → 0 */
    /** 退场曲线统一走 CapsuleAnimator.exitAlpha：前 30% 不淡，先动后淡 */
    private fun exitCurve(f: Float): Float = CapsuleAnimator.exitAlpha(f)

    /** 诊断：独立窗几何 / 透明度 / 背景类，用来和主窗核对材质口径是否一致 */
    fun diag(): String {
        val w = dialog?.window ?: return "消息窗=无"
        val a = w.attributes
        val bg = w.decorView.background?.javaClass?.simpleName ?: "无"
        val rootAttached = host?.isAttachedToWindow == true
        return "消息窗=(${a.x},${a.y}) ${a.width}x${a.height} a=${"%.2f".format(a.alpha)} type=${a.type} flags=0x${Integer.toHexString(a.flags)} root=$rootAttached 背景=$bg"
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
        val cornerPx = rowHPx() / 2f
        val glassOn = GlassStyle.enabled(context)
        // 关键：这扇窗只有一行，材质只允许画一层。
        // 以前「行快照玻璃 + 窗快照玻璃」叠在一起，消息行会比音乐岛黑一档；
        // 现在材质统一交给窗背景：真模糊→实时 tint，兜底→快照玻璃；
        // 只有磨砂整个关掉时才给行一块纯色，因为此时窗背景是透明的。
        row.background = null
        if (!glassOn) {
            GlassStyle.applyPillBackground(row, cornerPx, blurBacked = false)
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
            alpha = p.alpha
            horizontalMargin = p.horizontalMargin
            verticalMargin = p.verticalMargin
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
                baseAlpha = w.attributes.alpha
            }
            dialog = dlg
            host = content
            this.row = row
            attachTouch(
                content, row, onTap, onSwipeUp, onSwipeHorizontal, buttonHit,
                onTouchDown, onTouchUp, swipeEnabled, onGroupDrag, onGroupDragEnd
            )
            // 独立窗同样按胶囊形状收触摸（两侧透明区不挡下面应用），口径和主窗一致
            IslandTouchRegion.attach(content)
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
        // 多扇拆窗同一次刷里新建（通话 + 下载 + 消息同时拆）时，统一按 80ms 依次左入；
        // 同一帧一起起跑会看成「整块一起闪进来」，和主窗逐行入场节奏对不上。
        if (delayMs > 0) {
            val shown = if (shownDelayMs >= 0) shownDelayMs else delayMs
            host?.postDelayed(
                { if (hasRow()) enterIn(0, alphaOverride, toXOverride, shown) },
                delayMs.toLong()
            )
            return
        }
        val w = dialog?.window ?: return
        val a = w.attributes ?: return
        enterAnimator?.cancel()
        // 整窗入场期间建出来的拆窗，show() 那一刻主窗 alpha 还是 0，克隆出来的 baseAlpha 是 0：
        // 直接用它做淡入就是「0 → 0」，看得见窗、看不见东西。这里允许显式给一个基准透明度。
        val baseAlphaUsed = if (alphaOverride >= 0f) alphaOverride else baseAlpha
        // 必须写回字段！以前 baseAlphaUsed 只当局部变量用，字段还是建窗那一刻克隆来的值，
        // 而拆窗是在主窗整窗入场之前建的、那时主窗 p.alpha 还是 0 —— 于是：
        //   跟手 alpha = baseAlpha(0) × 任何比例 = 0  → 第一次 MOVE 窗就全透明
        //   回弹 toAlpha = baseAlpha(0)              → 没过门槛松手胶囊直接不见
        // 屏上看到的就是「一划就没，没有任何淡出」，而日志里 230ms 的动画跑得好好的（0→0）。
        baseAlpha = baseAlphaUsed
        // 落点 x 必须由调用方按「当前布局位置」显式给出。建窗是从主窗 LayoutParams 克隆的，
        // 主窗整窗入场准备阶段（p.x 已被写成屏外 fromX，但还没真正起跑）克隆出来就是 -1080：
        // 这扇窗于是「从屏外飞到屏外」，320ms 里一点看不见，动画一结束又被 syncSplitWindowX
        // 一把拽到主窗 x 上 —— 就是用户看到的「除了音乐岛其他都闪现」。
        val toX = if (toXOverride != Int.MIN_VALUE) toXOverride else a.x
        if (a.x != toX) {
            a.x = toX
            baseX = toX
            runCatching { w.attributes = a }
        }
        // 从窗口左边界外起跑（整条宽度 + 16dp）：只挪 16dp 的话这 320ms 等于没动
        val fromX = toX - (a.width + dp(CapsuleSwipe.ENTER_FROM_GAP_DP))
        a.x = fromX
        a.alpha = 0f
        runCatching { w.attributes = a }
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
        val off = toX - (a.width + dp(CapsuleSwipe.ENTER_FROM_GAP_DP))
        a.x = off
        a.alpha = 0f
        host?.alpha = 1f
        baseX = off
        runCatching { w.attributes = a }
    }

    /** 把 (x, alpha) 写进这扇窗：动效层只算数值，写窗是各窗自己的事 */
    private fun applyFrame(w: Window, x: Int, alpha: Float) {
        val p = w.attributes ?: return
        p.x = x
        // 强制隐身期间不许逐帧点亮：宿主接管后这扇窗的行入场如果还在跑，
        // 每帧都会把 alpha 从 0 拉回 1 —— 屏上就是「App 一枚 + 宿主一枚」两颗一起滑进来
        p.alpha = if (forcedHidden) 0f else alpha.coerceIn(0f, 1f)
        host?.alpha = 1f
        runCatching { w.attributes = p }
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
        runCatching { w.attributes = a }
    }

    fun windowX(): Int = dialog?.window?.attributes?.x ?: 0

    /** 当前落位 y（屏幕 px）；没窗返回 Int.MIN_VALUE */
    fun yNow(): Int = dialog?.window?.attributes?.y ?: Int.MIN_VALUE

    /** 当前窗高（px）；重叠自检用，没窗返回 0 */
    fun heightNow(): Int = dialog?.window?.attributes?.height ?: 0

    /** 当前窗口透明度；没窗返回 1（当作不透明，别让调用方误判成「已经淡没了」） */
    fun alphaNow(): Float = if (forcedHidden) 0f else (dialog?.window?.attributes?.alpha ?: 1f)

    fun offsetY(y: Int) {
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        if (p.y == y) return
        p.y = y
        runCatching { w.attributes = p }
        row?.invalidate()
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
        runCatching { w.attributes = p }
        // 窗挪了，行在屏幕上的位置也跟着变：自绘玻璃必须重采样，否则糊影会粘在原处
        row?.invalidate()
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
            runCatching { w2.attributes = a2 }
            row?.invalidate()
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
                p.alpha = (fromA * (1f - f)).coerceIn(0f, 1f)
                runCatching { w.attributes = p }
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

    /**
     * 横滑收起：**原地淡出**，不做右出位移。
     *
     * 用户口径（12-07）：所有胶囊的左右划 / 上划都是淡出效果，不接右出动画；
     * 右出（230ms + 60ms 错峰）只留给整组自动收起。
     * 曲线和 fadeUpOut 同一条（默认 AccelerateDecelerate，230ms），只是不挪 y。
     */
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
        if (!CapsuleAnimator.ENABLED || fromA <= 0.01f) {
            a.alpha = 0f
            host?.alpha = 1f
            runCatching { w.attributes = a }
            onEnd()
            return
        }
        val anim = ValueAnimator.ofFloat(fromA, 0f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { va ->
                val p = w.attributes ?: return@addUpdateListener
                p.alpha = (va.animatedValue as Float).coerceIn(0f, 1f)
                host?.alpha = 1f
                runCatching { w.attributes = p }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    upAnimator = null
                    val p = w.attributes
                    if (p != null) {
                        p.alpha = 0f
                        runCatching { w.attributes = p }
                    }
                    onEnd()
                }
            })
        }
        upAnimator = anim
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
                p.alpha = (va.animatedValue as Float).coerceIn(0f, 1f)
                runCatching { w.attributes = p }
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
                p.y = yy
                baseY = yy
                runCatching { w.attributes = p }
                row?.invalidate()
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
        runCatching { w.attributes = a }
        row?.invalidate()
    }

    fun setAlpha(a: Float) {
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        val want = if (forcedHidden) 0f else a
        if (p.alpha == want) return
        p.alpha = want
        runCatching { w.attributes = p }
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
            p.x = baseX
        }
        p.alpha = if (on) 0f else baseAlpha
        val flag = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        p.flags = if (on) p.flags or flag else p.flags and flag.inv()
        runCatching { w.attributes = p }
    }

    fun setTouchable(on: Boolean) {
        val w = dialog?.window ?: return
        val p = w.attributes ?: return
        val flag = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val want = if (on) p.flags and flag.inv() else p.flags or flag
        if (want == p.flags) return
        p.flags = want
        runCatching { w.attributes = p }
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
        if (!CapsuleAnimator.ENABLED) {
            a.x = context.resources.displayMetrics.widthPixels
            a.alpha = 0f
            host?.alpha = 0f
            runCatching { w.attributes = a }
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
            }
        )
        backAnimator?.start()
    }

    /**
     * 单行横滑划走：从手指带到的位置继续飞出屏右缘。
     * 和 CapsuleAnimator.rowSwipeOut 同一条（Accelerate(1.15) + 三段 alpha × 当前透明度），
     * 不再「松手即摘窗」硬切。
     */
    fun swipeOut(onEnd: () -> Unit) {
        val w = dialog?.window ?: run { onEnd(); return }
        val a = w.attributes ?: run { onEnd(); return }
        backAnimator?.cancel()
        backAnimator = null
        enterAnimator?.cancel()
        enterAnimator = null
        val fromX = a.x
        val fromA = a.alpha.coerceIn(0f, 1f)
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        if (!CapsuleAnimator.ENABLED) {
            a.x = toX.toInt()
            a.alpha = 0f
            runCatching { w.attributes = a }
            onEnd()
            return
        }
        backAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.EXIT_MS
            interpolator = android.view.animation.AccelerateInterpolator(1.15f)
            addUpdateListener { anim ->
                val f = (anim.animatedValue as Float).coerceIn(0f, 1f)
                a.x = (fromX + (toX - fromX) * f).toInt()
                a.alpha = (fromA * exitCurve(f)).coerceIn(0f, 1f)
                host?.alpha = 1f
                runCatching { w.attributes = a }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    backAnimator = null
                    a.alpha = 0f
                    runCatching { w.attributes = a }
                    onEnd()
                }
            })
        }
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
        a.alpha = baseAlpha
        host?.alpha = 1f
        runCatching { w.attributes = a }
    }

    /** 设置里改了亮度/磨砂、或系统模糊通道中途变脸：把窗背景 + 行背景按当前判定重刷 */
    fun refreshBackground() {
        val w = dialog?.window ?: return
        val h = host ?: return
        val cornerPx = rowHPx() / 2f
        // 行背景跟着一起刷：真模糊时行透明，回退快照时必须补上，否则拆窗行只剩一层窗玻璃
        row?.let { r ->
            if (windowBlurBacked) r.background = null
            else GlassStyle.applyPillBackground(r, cornerPx, blurBacked = false)
            r.invalidate()
        }
        runCatching {
            w.setBackgroundDrawable(
                if (GlassStyle.enabled(context))
                    GlassStyle.windowPill(
                        h, cornerPx,
                        blurBacked = windowBlurBacked,
                        trackSnapshot = !windowBlurBacked
                    )
                else android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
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
                w.attributes = a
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
            toAlpha = baseAlpha.coerceIn(0f, 1f),
            horizontal = horizontal,
            onFrame = { row?.invalidate() },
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
        val density = context.resources.displayMetrics.density
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val gesture = BigCapsuleGesture(density, slop.toFloat())
        var baseX = 0
        var baseY = 0
        content.isClickable = true
        content.setOnTouchListener { _, e ->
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
                    baseX = attr.x
                    baseY = attr.y
                    DockBus.panelGroupDrag?.invoke(0)
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", tagLabel, "RowWindowCore",
                        "DOWN (${e.rawX.toInt()},${e.rawY.toInt()}) base=${"%.2f".format(baseAlpha)} " +
                            "win=${"%.2f".format(attr.alpha)}"
                    )
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gesture.move(e)) return@setOnTouchListener true
                    val dx = gesture.dx(e)
                    val dy = gesture.dy(e)
                    if (gesture.horizontal || dy < 0f) {
                        // 横滑 / 上滑：窗体跟手平移 + 淡出。比例和门槛的唯一出处是 RowGesture，
                        // 主窗、拆窗、小面板共用同一份（以前三处各乘一遍，改一处漏两处）。
                        // 透明度压在**窗口**这一层：只淡 content 的话，窗玻璃会钉在屏上。
                        RowGesture.followWindow(
                            attr, baseX, baseY, baseAlpha, gesture.horizontal, dx, dy, density
                        )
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
                        attr.y = (baseY + CapsuleSwipe.downOffset(dy)).toInt()
                        attr.alpha = baseAlpha
                        DockBus.panelGroupDrag?.invoke(attr.y - baseY)
                    }
                    content.alpha = 1f
                    runCatching { w.attributes = attr }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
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
                        "${if (cancel) "CANCEL" else "UP"} a=${"%.2f".format(attr.alpha)} " +
                            "dx=${dx.toInt()} dy=${dy.toInt()} moved=${gesture.moved}" +
                            if (phantom && cancel) "（手势被系统中断）" else ""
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

    /** 一扇已经铺好材质的胶囊窗 */
    class PillWindow(
        val dialog: Dialog,
        val realBlur: Boolean,
        val crossBlur: Boolean,
        val radiusFail: Throwable?
    )

    companion object {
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
            wantBlur: Boolean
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
                w.setBackgroundDrawable(
                    if (glassOn) GlassStyle.windowPill(
                        content, cornerPx,
                        blurBacked = realBlur,
                        trackSnapshot = !realBlur
                    ) else android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
                )
                dlg.setContentView(content)
                w.attributes = params
                if (realBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // show 前 ViewRootImpl 还没建，NPE 是预期；只看 show 后那一次
                    runCatching { w.setBackgroundBlurRadius(blurPx) }
                }
                dlg.show()
                var radiusFail: Throwable? = null
                if (realBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    runCatching { w.setBackgroundBlurRadius(blurPx) }.onFailure { radiusFail = it }
                }
                if (radiusFail != null) {
                    // 半径没设上就别硬撑真模糊：立刻切回快照玻璃
                    w.setBackgroundDrawable(
                        GlassStyle.windowPill(content, cornerPx, blurBacked = false, trackSnapshot = true)
                    )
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
