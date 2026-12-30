package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import android.os.SystemClock

/**
 * 小胶囊面板的公开 API 承载（一行一窗，不再注入 SystemUI）。
 *
 * 承载方式：每行一扇 Dialog 窗（TYPE_APPLICATION_OVERLAY）。为什么不用 wm.addView：
 * 只有 Window 才有 `setBackgroundBlurRadius`，裸 addView 的窗拿不到它，
 * 小胶囊就只能吃 root screencap 的秒级快照，背景永远不会跟着画面实时动。
 *
 * 测112 的教训：行窗曾被「建好就拆」——`showApps` 先在 map 里 buildItem()（其中就 addView），
 * 随后 rebuild() 又无条件 dismiss 掉所有 items，等于同一帧挂上又摘掉，真机表现就是
 * 「小胶囊闪一下」（诊断里 `vis=false loc=(0,0)` 就是这个状态）。现在改成两段式：
 * 先量行、摘旧窗，最后才挂新窗。
 */
class AppRowPanel(private val context: Context) {

    companion object {
        /** dev-1020：最近一条小面板位移/玻璃采样诊断，供导出报告在窗已收起后查看 */
        @Volatile
        var lastMoveDiag: String = "无位移记录"
            private set

        fun moveDiagText(): String = lastMoveDiag

        private fun recordMoveDiag(text: String) {
            lastMoveDiag = text
        }

        const val APP_STRIP = "#FF5AC8FA"
        const val CONTACT_STRIP = "#FFFF7A8C"
        const val CAPSULE_H = RowMetrics.ROW_H_DP
        const val GAP = 6
        const val KIND_SPRING = "回弹"
        const val KIND_FADE_UP = "上滑淡出"
        /** 整列碎纸兜底守护：单行碎片最长约 800ms，留足余量后强制摘窗，防止回调卡死留下表面 */
        const val SHRED_CLEAR_GUARD_MS = 3200L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private val items = ArrayList<RowItem>()
    /**
     * 建过窗、还没确认摘掉的行窗全量清单。
     *
     * 对账（rebuild）会把「正在碎纸」的旧行从 items 里摘掉且不摘窗（等它自己收尾），
     * 一旦它的收尾回调没回来，这扇窗就既不在 items 里、也没人再认得它 —— 屏上留下一枚
     * 58dp 的空玻璃胶囊，就是用户看到的「碎纸后残影」。这份清单用来兜底清扫。
     */
    private val liveWindows = LinkedHashSet<RowWindow>()
    private var topY = 0
    private var widthPx = 0
    private var visible = false
    private var layer = 0
    private var pkg = ""
    private var user = 0

    /** 有手指正按在某一行上：期间补位/让位动画一律停手，避免跟手位移被动画盖回去（旧面板 touchActive 同口径） */
    private var touchActive = false
    private var touchedWin: RowWindow? = null

    /**
     * 整组纵向跟手：口径对齐注入版 InboxPanelView ——
     * 按下时记下每行窗的 y / alpha，移动时整组写同一组目标值，松手整组回弹或一起淡出。
     * API 版一行一扇窗，注入版的「整窗跟手」只能逐窗复刻成同一组目标值。
     */
    private var groupDrag: GroupDrag? = null
    /** dev-1007：小面板整组跟手按 VSYNC 合并，一帧最多挪一次每行窗 */
    private val groupDragCoalescer = VsyncCoalescer()
    /** 整组动画（140ms 回弹 / 230ms 上滑淡出）同一时刻只允许一条，防止两条曲线同时写窗口 y */
    private var groupAnim: ValueAnimator? = null
    /** 正在跑的是哪条（诊断「动画同时执行」用） */
    private var groupAnimKind = ""
    /** 上滑淡出已经开始：期间定时器再喊 hide 不再插一次右出 */
    private var closingUp = false
    /** 按住期间到达的刷新先挂起，松手后再对账，避免拖拽中窗口被重建/补位动画抢走 */
    private var pendingRebuild: List<RowSpec>? = null
    /** 挂起的对账是不是层切换（应用↔联系人）：跟着 pendingRebuild 一起存，别在延迟里丢掉 */
    private var pendingLayerSwitch = false
    /**
     * 被大胶囊整组带下移的偏移（px）：松手要按它回弹，对账时也要按它落位。
     * 非 0 即「外部拖动中」：这期间 topY/restY 冻结，geom 让位轮询不许把含偏移的实时底边写回基准，
     * 否则基准被抬高一次、dragOffset 再叠一次，小胶囊就走出两倍距离。
     */
    private var dragOffset = 0
    /** 下划过清空门槛的那一下只提示一次 */
    private var groupClearArmed = false

    /**
     * dev-966：正在进行的「下划清空」批次（碎纸动画跑完才删数据）。
     * 碎纸途中用户又点花展开新面板时，必须先把这一批按**原作用域**结清（或作废），
     * 否则迟到的 finishAll 会把刚重开的面板 forceHide 掉，还会按已被改写的 panelMode 删错层。
     */
    private var pendingClear: PendingClear? = null
    private var pendingClearGuard: Runnable? = null
    private var pendingClearSweep: Runnable? = null

    private class PendingClear(
        val wins: List<RowWindow>,
        val clear: () -> Unit
    )

    fun hasPendingClear(): Boolean = pendingClear != null

    /**
     * dev-966（口径 a）：把还没结清的下划清空**立即按原作用域结清**——摘掉旧碎纸窗、删数据（clear 闭包已绑定
     * 手势时的层/包/用户）、刷角标。调用方（点花展开新层前）随后按更新后的队列重建面板。
     */
    fun settlePendingClear(reason: String = "展开前结清") {
        val batch = pendingClear ?: return
        IslandTapDiag.recordEvent(
            context, "SWEEP", "小面板", "AppRowPanel",
            "下划清空提前结清（$reason） 行=${batch.wins.size}"
        )
        finishClearBatch(batch, reason, hideCurrent = true)
    }

    private fun finishClearBatch(batch: PendingClear, reason: String, hideCurrent: Boolean) {
        // 代次校验：已经结清/作废的旧批次回调直接丢弃，绝不碰当前面板
        if (pendingClear !== batch) return
        pendingClear = null
        pendingClearGuard?.let { handler.removeCallbacks(it) }
        pendingClearSweep?.let { handler.removeCallbacks(it) }
        pendingClearGuard = null
        pendingClearSweep = null
        // 只摘这一批捕获的旧窗
        batch.wins.forEach { runCatching { it.dismiss() } }
        if (hideCurrent) {
            forceHide("下划清空/$reason")
        } else {
            sweepOrphans("下划清空/$reason", includeShredding = true)
        }
        // clear 闭包绑定的是手势时捕获的作用域 (layer/pkg/user)，不读运行时 panelMode
        batch.clear()
    }

    private fun touchStart(win: RowWindow) {
        touchActive = true
        touchedWin = win
    }

    private fun touchEnd() {
        val had = touchActive
        touchActive = false
        touchedWin = null
        if (had) notifyTouchUp()
        // 大胶囊可能正被 holdPanelYield 压住等这次松手：通知服务补让位/放行
        DockBus.onSmallPanelIdle?.invoke()
        // 回弹/淡出由手势分支自己收尾；这里只排一次对账，真到点时动画没停会自己顺延
        if (pendingRebuild != null) handler.postDelayed({ flushPendingRebuild() }, 320L)
    }

    private fun notifyTouchDown() {
        CapsuleCountdown.touchDown()
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_DOWN,
            IslandPrefs.load(context).messageDwellMs,
            true
        )
    }

    private fun notifyTouchUp() {
        val dwell = IslandPrefs.load(context).messageDwellMs
        CapsuleCountdown.touchUp(dwell)
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_UP,
            dwell,
            true,
            CapsuleCountdown.deadlineFor(dwell)
        )
    }

    /** 面板被收起/强摘时手指可能还没收到 UP：统一在这里解暂停，避免整组计时永久停住 */
    private fun releaseTouchIfHeld() {
        if (!touchActive) return
        touchActive = false
        touchedWin = null
        notifyTouchUp()
    }

    private fun clearDownPx(): Int = dp(72)

    /**
     * 纵向手势开始：把当前所有行的 y/alpha 定格成基准，并停掉各自还在跑的补位动画。
     * 注入版是整窗一起动，API 版一行一窗，只能逐窗写同一组目标值来复刻。
     */
    private fun beginGroupDrag() {
        val by = HashMap<RowWindow, Int>(items.size)
        val ba = HashMap<RowWindow, Float>(items.size)
        items.forEach { item ->
            val w = item.win
            w.freezeForGroupDrag()
            by[w] = w.yNow()
            ba[w] = w.alphaNow()
        }
        groupDrag = GroupDrag(by, ba)
        groupClearArmed = false
    }

    private fun applyGroupDrag(dy: Float) {
        val g = groupDrag ?: run {
            beginGroupDrag()
            groupDrag ?: return
        }
        val down = dy > 0f
        val offset = if (down) CapsuleSwipe.downOffset(dy) else CapsuleSwipe.upOffset(dy)
        val factor = if (down) {
            1f - (dy / clearDownPx().toFloat()).coerceIn(0f, 1f) * 0.35f
        } else {
            // dev-884：上拽不压窗口 alpha，保持整窗磨砂+边缘折射一直显示；
            // Flyme 窗级模糊不跟随窗口 alpha 淡出，压了会只剩一层磨砂
            1f
        }
        g.baseY.forEach { (w, y) ->
            w.dragY((y + offset).toInt(), (g.baseA[w] ?: w.sceneRestAlpha()) * factor)
        }
        if (down && touchedWin?.clearEnabled() == true) {
            val f = (dy / clearDownPx().toFloat()).coerceIn(0f, 1f)
            if (f >= 1f && !groupClearArmed) {
                groupClearArmed = true
                touchedWin?.hapticLong()
                runCatching {
                    android.widget.Toast.makeText(
                        context, "松手清空 ${items.size} 条消息",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
                IslandTapDiag.recordEvent(
                    context, "CLICK", "下划到位", "AppRowPanel",
                    "dy=${dy.toInt()} 阈值=${clearDownPx()}"
                )
            } else if (f < 0.8f && groupClearArmed) {
                groupClearArmed = false
            }
        }
    }

    /** @return true 表示这次是纵向手势，UP 分支不要再走单行回弹/右出 */
    private fun endGroupDrag(dy: Float, cancel: Boolean, win: RowWindow): Boolean {
        val g = groupDrag ?: return false
        groupDragCoalescer.flush()
        IslandTapDiag.recordEvent(
            context, "PERF", "小面板拖动", "AppRowPanel",
            "触点=${groupDragCoalescer.scheduledCount} 提交帧=${groupDragCoalescer.appliedCount} " +
                "最大帧隔=${groupDragCoalescer.maxIntervalMs}ms"
        )
        groupDrag = null
        // 和注入版一致：只要松手时 dy 过 72dp 就清空，不依赖 MOVE 阶段是否来得及置 clearArmed
        val clear = !cancel && win.clearEnabled() && dy >= clearDownPx()
        groupClearArmed = false
        if (clear) {
            // 下划清空也统一走碎纸：整列一起碎，全部碎完再删数据（不再整组右出）
            val fire = win.clearAction()
            handler.post { shredAllThen(fire) }
            return true
        }
        if (!cancel &&
            -dy >= CapsuleSwipe.upDismissPx(context.resources.displayMetrics.density)
        ) {
            // 注入版 fadePanelUp：整组一起上浮 28dp + 淡到 0，230ms；结束后整块收起
            closingUp = true
            fadeGroupUpThen {
                closingUp = false
                hide("上滑", skipExit = true)
            }
            return true
        }
        springGroupToRest()
        return true
    }

    /**
     * 未过门槛：整组回弹，和注入版 springPanelBackTo 同一条曲线（默认加速减速）。
     *
     * 自己手指的 140ms 不变；被大胶囊「带着下移」松手时传 H_SPRING_MS（220ms），
     * 和大胶囊整窗回弹同一条时长，两块才会同时落回原位，不会小胶囊先到、大胶囊还在路上。
     */
    private fun springGroupToRest(durationMs: Long = CapsuleSwipe.SPRING_BACK_MS) {
        cancelGroupAnim()
        if (items.isEmpty()) {
            flushPendingRebuild()
            return
        }
        val fromY = HashMap<RowWindow, Int>(items.size)
        val fromA = HashMap<RowWindow, Float>(items.size)
        val targetY = HashMap<RowWindow, Int>(items.size)
        items.forEachIndexed { i, item ->
            val w = item.win
            fromY[w] = w.yNow()
            fromA[w] = w.alphaNow()
            targetY[w] = topY + i * slotPx()
        }
        if (!CapsuleAnimator.ENABLED) {
            fromY.keys.forEach { w ->
                val ty = targetY[w] ?: w.yNow()
                w.dragY(ty, w.sceneRestAlpha())
                w.applyRestY(ty)
            }
            flushPendingRebuild()
            return
        }
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            addUpdateListener { va ->
                val f = (va.animatedValue as Float).coerceIn(0f, 1f)
                fromY.forEach { (w, fy) ->
                    val ty = targetY[w] ?: fy
                    val fa = fromA[w] ?: w.sceneRestAlpha()
                    val ta = w.sceneRestAlpha()
                    w.dragY((fy + (ty - fy) * f).toInt(), fa + (ta - fa) * f)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    fromY.keys.forEach { w ->
                        val ty = targetY[w] ?: w.yNow()
                        w.dragY(ty, w.sceneRestAlpha())
                        w.applyRestY(ty)
                    }
                    groupAnim = null
                    groupAnimKind = ""
                    flushPendingRebuild()
                    DockBus.onSmallPanelIdle?.invoke()
                }
            })
        }
        groupAnim = anim
        groupAnimKind = KIND_SPRING
        anim.start()
    }

    /** 手指只是轻微漂移就抬起（< slop）：先把整组归位，再按点按处理 */
    private fun snapGroupToRest() {
        cancelGroupAnim()
        items.forEachIndexed { i, item ->
            val ty = topY + i * slotPx()
            item.win.dragY(ty, item.win.sceneRestAlpha())
            item.win.applyRestY(ty)
        }
    }

    private fun flushPendingRebuild() {
        val pending = pendingRebuild ?: return
        // 还在手势里/整组动画里就先别对账：这时候重建会把跟手位置抢回去
        if (touchActive || groupDrag != null || groupAnim != null || closingUp) return
        val switch = pendingLayerSwitch
        pendingRebuild = null
        pendingLayerSwitch = false
        rebuild(pending, switch)
    }

    /** 面板要收起时停掉整组动画：保留手指拖到的位置直接右出，不要先弹回原位再飞 */
    private fun cancelGroupAnim() {
        val anim = groupAnim ?: return
        groupAnim = null
        // 只记「上滑淡出被别的动作打断」：回弹被下一次按下接管是正常路径，不刷屏
        if (groupAnimKind == KIND_FADE_UP) {
            IslandTapDiag.recordEvent(
                context, "ANIM", "小面板", "AppRowPanel",
                "整组动画被接管：取消「上滑淡出」"
            )
        }
        groupAnimKind = ""
        anim.removeAllUpdateListeners()
        anim.removeAllListeners()
        anim.cancel()
    }

    /** 面板自己收起来时通知服务，服务据此停计时/改状态 */
    var onHidden: (() -> Unit)? = null

    /** 一行的「配方」：只描述内容与回调，不持有窗；挂窗由 rebuild 统一做 */
    private class RowSpec(
        val key: String,
        val row: View,
        val group: IslandInbox.AppGroupInfo? = null,
        val conv: IslandInbox.IslandConversation? = null,
        val onTap: () -> Unit,
        val onDelete: () -> Unit,
        val onClearAll: () -> Unit = {}
    )

    private data class RowItem(
        val key: String,
        val row: View,
        val win: RowWindow,
        var restY: Int,
        val group: IslandInbox.AppGroupInfo? = null,
        val conv: IslandInbox.IslandConversation? = null
    )

    /** 一次纵向手势的整组基准：每行按下时的窗口 y 与容器 alpha */
    private class GroupDrag(
        val baseY: HashMap<RowWindow, Int>,
        val baseA: HashMap<RowWindow, Float>
    )

    private inner class RowWindow(
        val container: FrameLayout,
        var row: View,
        val lp: WindowManager.LayoutParams,
        var restY: Int,
        var index: Int,
        var onTap: () -> Unit,
        var onClearAll: () -> Unit,
        val clearAllEnabled: Boolean = true,
        var onSwipeDeleteAction: () -> Unit = {}
    ) {
        /** 重叠自检用的稳定 key（= item key），空表示不参与 */
        var probeKey: String = ""
        /** 行被划走/删掉后通知面板把它从 items 里摘掉并补位 */
        var onRemoved: (RowWindow) -> Unit = {}
        /** 窗已确认摘掉：面板据此把这一行从「活窗清单」里划掉（孤儿清扫靠它判断） */
        var onDismissed: (RowWindow) -> Unit = {}
        private var added = false
        private var touching = false
        private var pendingDismiss = false
        private var clearPending = false
        private var baseX = 0
        private var baseY = 0
        /** dev-1024：静止基准透明度（横屏 0.30，其余 1.0），入场/退场/回弹都按它缩放 */
        private var sceneRest = IslandLayout.capsuleAlpha(context)
        private var moveAnimator: ValueAnimator? = null
        private var moveTargetY = -1
        private var backAnimator: ValueAnimator? = null
        private var enterAnimator: ValueAnimator? = null

        /** 等大胶囊起跑的轮询令牌：窗被复用/摘掉后旧轮询要立刻失效 */
        private var bigWaitToken = 0
        private var longPress: Runnable? = null
        private val density = context.resources.displayMetrics.density
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private val gesture = BigCapsuleGesture(density, touchSlop, touchSlop)
        private val swipeEnabled = IslandPrefs.load(context).mediaSwipe

        /** 这行现在由 Dialog 承载：只有 Dialog 的 Window 才能调 setBackgroundBlurRadius（真实时模糊） */
        private var dialog: Dialog? = null
        /** 这扇窗是否走窗口级真模糊（false = 窗背景按快照玻璃兜底） */
        private var windowBlur = false

        init {
            // dev-939：小面板行统一走小胶囊材质/字色口径
            GlassStyle.markSmallCapsule(row)
            // 材质统一交给窗背景（和大胶囊/拆窗行一个口径）：行自己再画一层快照玻璃
            // 会和窗背景叠成两层，消息行比音乐岛黑一档，而且窗级真模糊也白设。
            // 只有磨砂整个关掉时窗背景是透明的，这时才给行一块纯色。
            if (!GlassStyle.enabled(context)) {
                GlassStyle.applyPillBackground(
                    row, dp(CAPSULE_H) / 2f, false, useStrip = true, small = true,
                    posProvider = { liveGlassPos(row) }, debugTag = "small-row"
                )
            }
            row.layoutParams = FrameLayout.LayoutParams(
                widthPx.coerceAtLeast(dp(200)),
                dp(CAPSULE_H),
                Gravity.CENTER_HORIZONTAL
            )
            container.addView(row)
            container.isClickable = true
            container.setOnTouchListener { _, e -> onTouch(e) }
            // 行本身不设 clickable：任何 clickable 又没有 OnClickListener 的子 View
            // 都会把 DOWN 吃掉，容器上的手势 listener 就永远收不到事件。
            row.isClickable = false
            row.setOnTouchListener { _, e -> onTouch(e) }
        }

        /**
         * 透明度统一走**窗口 alpha**（和大胶囊的行、拆窗行同一个口径）。
         *
         * 以前这里用的是容器 alpha：内容淡了、玻璃壳不动；而入场那条路径写的是 `lp.alpha`（整窗）。
         * 结果同一行在入场时是整窗淡、退场时是内容淡，观感不一致；
         * 更糟的是退场读 `container.alpha`（入场期间它一直是 1），
         * 入场没跑完就被收起时，透明度会先跳到全不透明再飞出去 —— 屏上就是「顿一下」。
         *
         * 现在只写 `lp.alpha`，容器恒为 1；两处同时非 1 才会出现 α²，这里从根上避免。
         */
        private fun setAlpha(a: Float) {
            lp.alpha = a.coerceIn(0f, 1f)
            if (container.alpha != 1f) container.alpha = 1f
        }

        /**
         * dev-1027 §19.184：小胶囊同样不把横屏低透明度写到 WindowManager。
         * 逻辑动画仍读写 [lp.alpha]（0.3/淡入淡出），真正提交给系统的窗口 alpha 恒为 1，
         * 透明度由 decorView 绘制层承载；避免 Flyme 低 alpha overlay 不路由触摸。
         */
        private fun pushWindowAttributes(w: android.view.Window) {
            val logicalAlpha = lp.alpha
            runCatching {
                // dev-1029 §19.186：横屏小面板同样按内容 70% / 玻璃 30% 分层，窗口表面 alpha 恒 1。
                w.decorView.alpha = IslandLayout.foregroundAlpha(context, logicalAlpha)
                IslandLayout.applyWindowBackgroundScale(w, context)
                IslandLayout.applyBackgroundScale(row, context)
                lp.alpha = 1f
                w.attributes = lp
            }
            lp.alpha = logicalAlpha
        }

        /**
         * 退场/淡出后若被原地复用或复活，必须恢复触摸命中，避免留下看得见但点不到的空壳。
         *
         * 关键：行 View 必须保持 `isClickable = false`。
         * 触摸判定的 OnTouchListener 挂在容器上，而 ViewGroup 只会把没被子 View 消费的事件
         * 交给自己的 listener —— 行一旦 clickable，又没人给它设 OnClickListener，
         * 它就会把 ACTION_DOWN 吃掉然后什么也不做：既没有点按，也没有跟手，
         * 连 TOUCH 诊断都不会出现。之前「小胶囊看得见、点不动」就是这么来的。
         */
        private fun restoreTouchable() {
            row.isClickable = false
            row.setOnTouchListener { _, e -> onTouch(e) }
            container.isClickable = true
            container.setOnTouchListener { _, e -> onTouch(e) }
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }

        /** 窗当前真实 y：落位校验/重叠自检读它，别读 lp.y（那是我们希望的值，不是系统的） */
        fun yNow(): Int = dialog?.window?.attributes?.y ?: lp.y

        fun alphaNow(): Float = lp.alpha.coerceIn(0f, 1f)

        private fun restAlpha(): Float = IslandLayout.capsuleAlpha(context)

        /** 当前方向下这扇小胶囊行窗的静止透明度（横屏 0.30） */
        fun sceneRestAlpha(): Float = restAlpha()

        /** 转屏后按新旧基准等比缩放当前 alpha，正在动画中的帧会由各自 apply 再按新基准乘回去 */
        fun syncSceneAlpha() {
            val newRest = restAlpha()
            if (kotlin.math.abs(sceneRest - newRest) < 0.001f) return
            val oldRest = sceneRest
            sceneRest = newRest
            if (shredding) return
            val norm = if (oldRest > 0.001f) {
                (alphaNow() / oldRest).coerceIn(0f, 1f)
            } else 0f
            setAlpha(norm * newRest)
            update()
        }

        fun applyRestY(y: Int) {
            restY = y
        }

        fun clearEnabled(): Boolean = clearAllEnabled

        fun clearAction(): () -> Unit = onClearAll

        fun hapticLong() {
            row.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        }

        /**
         * 纵向跟手开始前定格：停掉补位/回弹，正在左侧入场的行先落到终点，
         * 否则整组 alpha 接管时会出现半透明跳变。
         */
        fun freezeForGroupDrag() {
            moveAnimator?.cancel()
            moveAnimator = null
            moveTargetY = -1
            backAnimator?.cancel()
            backAnimator = null
            enterAnimator?.cancel()
            enterAnimator = null
            lp.x = 0
            row.translationX = 0f
            setAlpha(restAlpha())
            update()
        }

        /** 整组跟手的一帧：窗口 y 与容器 alpha 都由面板统一算好再写进来 */
        fun dragY(y: Int, alpha: Float) {
            lp.y = y
            setAlpha(alpha)
            update()
        }

        /** 原地刷新同一行：换内容、换回调，窗不重挂，所以不会重播入场动画 */
        fun rebind(spec: RowSpec) {
            if (row !== spec.row) {
                container.removeView(row)
                row = spec.row
                row.background = null
                if (!GlassStyle.enabled(context)) {
                    GlassStyle.applyPillBackground(
                        row, dp(CAPSULE_H) / 2f, false, useStrip = true, small = true,
                        posProvider = { liveGlassPos(row) }, debugTag = "small-row"
                    )
                }
                row.layoutParams = FrameLayout.LayoutParams(
                    widthPx.coerceAtLeast(dp(200)),
                    dp(CAPSULE_H),
                    Gravity.CENTER_HORIZONTAL
                )
                container.addView(row)
            }
            onTap = spec.onTap
            onClearAll = spec.onClearAll
            restoreTouchable()
            update()
            onSwipeDeleteAction = {
                // 横滑删除：原地淡出（不右出），退场动画结束再摘窗 + 删数据，其余行补位
                fadeOutInPlace {
                    onRemoved(this)
                    spec.onDelete()
                }
            }
        }

        fun add(): Boolean {
            return runCatching {
                // 建窗这段现在走共用后端：Dialog 承载 + 胶囊窗背景 + 真实时模糊半径 + 设失败回退，
                // 两个面板只有这一份实现（以前大胶囊和小面板各写一遍，修一边另一边会悄悄落后）。
                val cornerPx = dp(CAPSULE_H) / 2f
                val density = context.resources.displayMetrics.density
                val blurPx = (GlassStyle.radiusDp(context) * density).toInt()
                // dev-865（用户定「大小胶囊统一：中间磨砂，四周折射」）：
                // 小面板行窗恢复窗级真模糊，不再因 dev-862 的临时口径强行关掉；
                // 是否真糊由 openPillWindow 按 glassOn && crossBlur 判定，失败自动回退快照玻璃。
                val wantBlur = true
                val opened = RowWindowCore.openPillWindow(
                    context, lp, container, cornerPx, wantBlur,
                    livePosProvider = { liveGlassPos() }
                ) ?: return@runCatching false
                val dlg = opened.dialog
                val w = dlg.window ?: return@runCatching false
                windowBlur = opened.realBlur
                dialog = dlg
                added = true
                IslandLayout.applyWindowBackgroundScale(w, context)
                IslandLayout.applyBackgroundScale(row, context)
                // dev-879：行窗在系统截图里直接隐藏，玻璃不再折射到自己的旧内容
                runCatching { SkipScreenshot.apply(container) }
                // 还没全局结论（UNKNOWN）时，在本扇行窗上顺手实测一次；已有 WORKS/BROKEN
                // 结论则沿用，不重复截屏。实测判死就当场切回快照玻璃，别只留一层薄 tint。
                if (opened.realBlur && BlurProbe.state == BlurProbe.UNKNOWN) {
                    BlurProbe.ensure(context, w, container, blurPx) { works ->
                        if (!added) return@ensure
                        if (!works) {
                            windowBlur = false
                            w.setBackgroundDrawable(
                                GlassStyle.windowPill(
                                    container, cornerPx,
                                    blurBacked = false,
                                    trackSnapshot = true,
                                    contentWidthPx = widthPx.toFloat(),
                                    useStrip = true,
                                    small = true,
                                    posProvider = { liveGlassPos() }
                                )
                            )
                            IslandLayout.applyWindowBackgroundScale(w, context)
                        }
                    }
                }
                IslandTapDiag.recordEvent(
                    context, "GLASS", "小面板行窗", "AppRowPanel",
                    "realBlur=${opened.realBlur} cross=${opened.crossBlur} probe=${BlurProbe.state} " +
                        "radiusFail=${opened.radiusFail?.let { it.javaClass.simpleName + ":" + it.message?.take(40) } ?: "无"}"
                )
                true
            }.getOrElse { t ->
                IslandTapDiag.recordEvent(
                    context, "API", "小面板行窗", "AppRowPanel",
                    "add 失败 ${t.javaClass.simpleName}: ${t.message?.take(40)}"
                )
                false
            }
        }

        /** 挂上之后回报一帧真实状态：vis=false / loc=(0,0) 就说明这扇窗没真正进屏 */
        fun report(label: String) {
            if (!added) return
            row.post {
                val loc = IntArray(2)
                row.getLocationOnScreen(loc)
                IslandTapDiag.recordEvent(
                    context, "API", "小面板行窗", "AppRowPanel",
                    "$label row=${row.width}x${row.height} loc=(${loc[0]},${loc[1]}) " +
                        "vis=${row.isShown} click=${row.isClickable}/${container.isClickable} " +
                        "a=${"%.2f".format(alphaNow())} " +
                        "tx=${row.translationX.toInt()} " +
                        "rest=${restY} win=${lp.width}x${lp.height}@${lp.x},${lp.y}"
                )
            }
        }

        /** 亮度/模糊滑杆改动后按当前口径重铺窗材质（真模糊切薄着色，否则快照玻璃） */
        fun refreshGlass() {
            // 碎纸中不重铺窗底：碎片自带糊底，窗底再挂回来就会在屏上留一枚空玻璃胶囊
            if (shredding) return
            val w = dialog?.window ?: return
            val glassOn = GlassStyle.enabled(context)
            val density = context.resources.displayMetrics.density
            val blurPx = (GlassStyle.radiusDp(context) * density).toInt()
            val cornerPx = dp(CAPSULE_H) / 2f
            if (!glassOn) {
                // 玻璃关掉：窗透明，行自己一块纯色
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                if (row.background == null) {
                    GlassStyle.applyPillBackground(
                        row, cornerPx, false, useStrip = true, small = true,
                        posProvider = { liveGlassPos(row) }, debugTag = "small-row"
                    )
                }
                (row.background as? GlassPillDrawable)?.invalidateSelf()
                IslandLayout.applyWindowBackgroundScale(w, context)
                IslandLayout.applyBackgroundScale(row, context)
                row.invalidate()
                return
            }
            row.background = null
            val crossBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { wm.isCrossWindowBlurEnabled() }.getOrDefault(false)
            // dev-865：与大胶囊统一——中间走窗级系统模糊（磨砂），四周由 GlassPillDrawable
            // 的 live 分支做 AGSL 清晰边缘折射；实测判死才退回快照玻璃。
            val realBlur = crossBlur && BlurProbe.state != BlurProbe.BROKEN
            windowBlur = realBlur
            val posProvider = { liveGlassPos() }
            w.setBackgroundDrawable(
                GlassStyle.windowPill(
                    container, cornerPx,
                    blurBacked = realBlur,
                    trackSnapshot = !realBlur,
                    contentWidthPx = widthPx.toFloat(),
                    useStrip = true,
                    small = true,
                    posProvider = posProvider
                )
            )
            IslandLayout.applyWindowBackgroundScale(w, context)
            IslandLayout.applyBackgroundScale(row, context)
            if (realBlur) {
                runCatching { w.setBackgroundBlurRadius(blurPx) }.onFailure {
                    // 半径没设上就退回快照玻璃，别只留一层薄 tint
                    windowBlur = false
                    w.setBackgroundDrawable(
                        GlassStyle.windowPill(
                            container, cornerPx,
                            blurBacked = false,
                            trackSnapshot = true,
                            contentWidthPx = widthPx.toFloat(),
                            useStrip = true,
                            small = true,
                            posProvider = posProvider
                        )
                    )
                    IslandLayout.applyWindowBackgroundScale(w, context)
                }
                // 真模糊不采样快照，但这扇窗还是要登记进「挖空清单」：
                // 否则面板在屏时拍的快照会把我们自己这枚胶囊拍进去，碎纸碎片里就出现自己的鬼影
                runCatching { GlassSnapshot.register(container) }
            } else {
                runCatching { w.setBackgroundBlurRadius(0) }
            }
            container.invalidate()
        }

        /** dev-1019：直接用本窗自己维护的 lp 算实时屏幕左上角（不经过 Window.attributes / rootView.layoutParams） */
        private val glassPosOut = IntArray(2)
        private val glassLocScratch = IntArray(2)
        private fun liveGlassPos(target: View = container): IntArray {
            val dm = context.resources.displayMetrics
            val ww = if (lp.width > 0) lp.width else dm.widthPixels
            val left = when (lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) {
                Gravity.CENTER_HORIZONTAL -> (dm.widthPixels - ww) / 2 + lp.x
                Gravity.RIGHT -> dm.widthPixels - ww + lp.x
                else -> lp.x
            }
            glassLocScratch[0] = 0
            glassLocScratch[1] = 0
            runCatching { target.getLocationInWindow(glassLocScratch) }
            glassPosOut[0] = left + glassLocScratch[0]
            glassPosOut[1] = lp.y + glassLocScratch[1]
            return glassPosOut
        }

        /**
         * 窗被挪动后让玻璃按新屏幕位置重新采样（dev-856 统一，dev-1019 加直接通知背景 Drawable）。
         *
         * 对齐大胶囊 MediaIslandView.relayout() 末尾的 invalidateRowGlass()：
         * 改 lp 只是挪窗口表面，View 内容（窗背景里的 GlassPillDrawable）不会重画，
         * 玻璃采样用的屏幕坐标会停在上一帧的旧位置 —— 拖动/让位/补位时边缘折射发僵。
         */
        private fun invalidateRowGlass() {
            // dev-1009：同大胶囊行窗——玻璃在窗口背景 decorView 上，只重画背景，不逐帧重录文字/图标。
            val decor = dialog?.window?.decorView
            // dev-1021：磨砂总开关关闭时，小面板走的是 row 自身背景（窗背景为透明 ColorDrawable），
            // 不能只 invalidate decor；否则行内 GlassPillDrawable 仍可能保留旧采样坐标对应的画面。
            runCatching { (row.background as? GlassPillDrawable)?.invalidateSelf() }
            if (decor != null) {
                // dev-1019：Flyme 上 decor.invalidate() 偶尔不驱动 window background 重绘，
                // 这里再直接对装饰层背景 Drawable 调一次 invalidateSelf()（回调仍是 decor）。
                runCatching { (decor.background as? GlassPillDrawable)?.invalidateSelf() }
                runCatching { decor.invalidate() }
            }
            runCatching { row.invalidate() }
        }

        private var lastMoveDiagAt = 0L
        private var lastMoveDiagY = Int.MIN_VALUE

        /** dev-1020：拖动/回弹/补位/让位都经过 update()，在这里统一记录真实 lp/attr/采样/最近 draw。 */
        private fun recordMoveDiagIfNeeded(force: Boolean = false) {
            val now = SystemClock.uptimeMillis()
            if (!force && lp.y == lastMoveDiagY && now - lastMoveDiagAt < 500L) return
            if (!force && now - lastMoveDiagAt < 100L) return
            lastMoveDiagAt = now
            lastMoveDiagY = lp.y
            runCatching {
                val w = dialog?.window
                val decorBg = w?.decorView?.background
                val rowBg = row.background
                val glassBg = rowBg as? GlassPillDrawable ?: decorBg as? GlassPillDrawable
                val drawPos = glassBg?.lastDrawPos
                    ?: (rowBg ?: decorBg)?.javaClass?.simpleName?.ifBlank { "空背景" }
                    ?: "无背景"
                recordMoveDiag(
                    "${probeKey.ifEmpty { "第${index + 1}行" }} " +
                        "lpY=${lp.y} attrY=${w?.attributes?.y} " +
                        "采样Y=${liveGlassPos()[1]} 最近绘制=$drawPos"
                )
            }
        }

        fun update() {
            if (!added) return
            // Dialog 的属性和我们维护的 lp 是两份：每次改完 lp 都要整体写回去，
            // y/x/height/flags 才会真的落到窗上（逐帧跟手也走这条路）
            val w = dialog?.window ?: return
            pushWindowAttributes(w)
            // dev-856：挪窗后重画玻璃，跟大胶囊一致
            invalidateRowGlass()
            recordMoveDiagIfNeeded()
            // 重叠自检：只观测。只报「停稳」的窗——入场左入、右出、补位滑动这几段
            // 本来就会短暂压在一起（09:36 层切换时 159px、补位时 27/38px 全是动画中间态），
            // 把这些算成交叠，真正的静止重叠就被淹了。三个动画器都空 + 窗已在落点 + 不透明才报。
            val settledNow = enterAnimator == null && backAnimator == null && moveAnimator == null &&
                !shredding && kotlin.math.abs(lp.x) < 2 && alphaNow() >= sceneRestAlpha() - 0.015f
            if (probeKey.isNotEmpty() && settledNow) {
                CapsuleOverlapProbe.report("小面板", probeKey, lp.y, lp.height)
            }
        }

        fun moveTo(y: Int) {
            if (moveAnimator?.isRunning == true && moveTargetY == y) return
            moveAnimator?.cancel()
            moveAnimator = null
            moveTargetY = -1
            restY = y
            lp.y = y
            update()
        }

        fun moveToAnimated(y: Int) {
            if (moveAnimator?.isRunning == true && moveTargetY == y) return
            if (!CapsuleAnimator.ENABLED) { moveTo(y); return }
            moveAnimator?.cancel()
            val from = lp.y
            if (from == y) return
            val anim = ValueAnimator.ofFloat(from.toFloat(), y.toFloat()).apply {
                // 回位（往上）比让位（往下）更快：用户要的是「卡一走立刻归位」
                duration = if (y < from) CapsuleSwipe.Y_BACK_MS else CapsuleSwipe.Y_SHIFT_MS
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener {
                    val yy = it.animatedValue as Float
                    lp.y = yy.toInt()
                    restY = lp.y
                    update()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (moveAnimator !== animation) return
                        runCatching {
                            val w2 = dialog?.window
                            val bg = w2?.decorView?.background as? GlassPillDrawable
                            IslandTapDiag.recordEvent(
                                context, "GLASS", "小面板位移", "RowWindow",
                                "行=${probeKey.ifEmpty { "第${index + 1}行" }} y=$from→$y " +
                                    "lpY=${lp.y} attrY=${w2?.attributes?.y} " +
                                    "采样Y=${liveGlassPos()[1]} 最近绘制=${bg?.lastDrawPos ?: "无背景"}"
                            )
                            recordMoveDiagIfNeeded(true)
                            w2?.decorView?.postOnAnimation { recordMoveDiagIfNeeded(true) }
                        }
                    }
                })
            }
            moveTargetY = y
            moveAnimator = anim
            anim.start()
        }

        fun offsetY(y: Int) {
            lp.y = y
            update()
        }

        /**
         * 入场：层切换时整扇窗从屏外左侧飞入（和右出对称）；普通新增行只做轻微左入。
         *
         * 为什么普通入场只动行、不动窗：窗还在屏外时手指点到的是空桌面，
         * 视觉上胶囊已在入场、触摸目标却在左边屏外，表现就是「点小胶囊没反应」。
         * 层切换是用户主动点出来的、只在切换瞬间跑一次，整窗飞入的观感更接近注入版；
         * 而且窗宽 = 胶囊宽，只挪行的话会被窗边界裁成「内容在框内滑」，飞不出屏。
         *
         * @param offScreen true = 整窗从屏外左侧飞入（层切换用）；
         *                  false = 窗不动，行做 24dp 的轻微滑入（普通新增行用）
         */
        fun enterIn(
            leadMs: Long = CapsuleSwipe.CASCADE_LEAD_MS,
            order: Int = index,
            offScreen: Boolean = false
        ) {
            if (!added) return
            // 大胶囊还在建窗（收批几十到两百多毫秒）：这一行先停在屏外，
            // 等它真起跑再按「第 N*90ms」接上 —— 否则下排会抢在上排前面飞，
            // 08:34 日志里小面板 15.306 起跑、大胶囊 15.485 才起跑就是这么来的。
            if (EntryQueue.queued && !EntryQueue.running) {
                // 先压到完全屏外：等的时候不能让它以 x=0 亮在落点上；
                // 起点要把 CENTER_HORIZONTAL 的居中偏置算进去，否则屏左会剩一截。
                val parkX = RowMotion.enterStartX(
                    lp.width, context.resources.displayMetrics.widthPixels,
                    0, dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
                )
                lp.x = parkX
                lp.alpha = 0f
                container.alpha = 1f
                row.translationX = 0f
                update()
                waitForBigThenEnter(order, offScreen)
                return
            }
            // 大胶囊已经起跑但还在收批/飞行中：小面板新增行按剩余队列延时接在后面；
            // 不能因为调用方传了 0（测试台/新行）就抢跑，否则上下两排同时从左边飞。
            val effectiveLead = if (EntryQueue.running) {
                maxOf(leadMs, EntryQueue.panelLeadMs())
            } else leadMs
            startEnter(effectiveLead, order, offScreen)
        }

        /** 等大胶囊真起跑，再把这一行接在第 N*90 之后（队列回调，700ms 兜底，不再 16ms 轮询） */
        private fun waitForBigThenEnter(order: Int, offScreen: Boolean) {
            val token = ++bigWaitToken
            EntryQueue.whenStarted(700L) { lead ->
                if (token != bigWaitToken || !added) return@whenStarted
                startEnter(lead, order, offScreen)
            }
        }

        private fun startEnter(
            leadMs: Long,
            order: Int,
            offScreen: Boolean
        ) {
            if (!added) return
            restoreTouchable()
            // 入场链路：顺序（第几行）、起跑时刻、方向都记下来。
            // 以前只有"对账 n=5 新=5"，看不出一行是左入还是硬出现、是依次还是齐发。
            IslandTapDiag.recordEvent(
                context, "ENTRY", "行入场", "RowWindow",
                "第${order + 1}行 y=${lp.y} 起跑=${leadMs + order * CapsuleSwipe.CASCADE_STAGGER_MS}ms " +
                    "方向=左入 位移=整窗 ${if (offScreen) "整窗飞入" else "${lp.width + dp(CapsuleSwipe.ENTER_FROM_GAP_DP)}px"} " +
                    "时长=${CapsuleSwipe.ENTER_MS}ms" +
                    if (CapsuleAnimator.ENABLED) "" else "（动画已关：直接到位）"
            )
            if (!CapsuleAnimator.ENABLED) {
                lp.x = 0
                row.translationX = 0f
                setAlpha(restAlpha())
                update()
                return
            }
            val enterDelayMs = leadMs + order * CapsuleSwipe.CASCADE_STAGGER_MS
            val perfCb: (Int, Long, Long, Boolean) -> Unit = { frames, elapsedMs, maxGapMs, canceled ->
                IslandTapDiag.recordEvent(
                    context, "PERF", "小面板入场", "RowWindow",
                    "行=${probeKey.ifEmpty { "第${order + 1}行" }} 延迟=${enterDelayMs}ms 帧=$frames " +
                        "时长=${elapsedMs}ms 最大帧隔=${maxGapMs}ms " +
                        "平均=${if (frames > 1) elapsedMs / (frames - 1) else 0}ms " +
                        "帧率=${RowMotion.frameRateText(frames, elapsedMs)}fps" +
                        if (canceled) " 取消=是" else ""
                )
            }
            if (offScreen) {
                // 整窗飞入：起点用窗宽 + 16dp 的余量，保证第一帧完全在屏外，
                // 和注入版层切换的 fromX = -(胶囊宽 + 16dp) 对齐
                val offX = RowMotion.enterStartX(
                    lp.width, context.resources.displayMetrics.widthPixels,
                    0, dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
                ).toFloat()
                lp.x = offX.toInt()
                lp.alpha = 0f
                container.alpha = 1f
                row.translationX = 0f
                update()
                // 时间和曲线交给 RowMotion：和拆窗行、主窗行完全同一份
                enterAnimator = RowMotion.enter(
                    fromX = offX.toInt(),
                    toX = 0,
                    baseAlpha = 1f,
                    delayMs = enterDelayMs,
                    apply = { x, alpha ->
                        lp.x = x
                        // RowMotion 传入归一化透明度；乘当前场景基准，转屏途中也能立刻跟上 0.30/1.0
                        lp.alpha = (alpha * restAlpha()).coerceIn(0f, 1f)
                        container.alpha = 1f
                        update()
                    },
                    onEnd = { row.translationX = 0f },
                    onPerf = perfCb
                )
                enterAnimator?.start()
                return
            }
            // **整窗**一起动：窗背景就是那块玻璃（`w.setBackgroundDrawable(windowPill)`），
            // 只推内容会让玻璃壳先停在落点、内容后淡进来 —— 屏上就是几个空壳。
            // 所以位移走 `lp.x`、透明度走 `lp.alpha`（整窗），容器 alpha 固定 1，曲线共用一份。
            val rowW = (if (lp.width > 0) lp.width else row.width)
            val fromX = RowMotion.enterStartX(
                rowW, context.resources.displayMetrics.widthPixels,
                0, dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
            ).toFloat()
            lp.x = fromX.toInt()
            lp.alpha = 0f
            container.alpha = 1f
            row.translationX = 0f
            update()
            enterAnimator = RowMotion.enter(
                fromX = fromX.toInt(),
                toX = 0,
                baseAlpha = 1f,
                delayMs = enterDelayMs,
                apply = { x, alpha ->
                    lp.x = x
                    lp.alpha = (alpha * restAlpha()).coerceIn(0f, 1f)
                    container.alpha = 1f
                    update()
                },
                onEnd = { row.translationX = 0f },
                onPerf = perfCb
            )
            enterAnimator?.start()
        }

        /** 横滑划走：停在松手位置原地纯 alpha 淡出（不接右出） */
        fun fadeOutInPlace(onEnd: () -> Unit) {
            backAnimator?.cancel()
            moveAnimator?.cancel()
            enterAnimator?.cancel()
            enterAnimator = null
            row.isClickable = false
            container.isClickable = false
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            update()
            val fromA = alphaNow()
            if (!CapsuleAnimator.ENABLED || fromA <= 0.01f) {
                setAlpha(0f)
                update()
                onEnd()
                return
            }
            backAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CapsuleSwipe.EXIT_MS
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { va ->
                    val f = (va.animatedValue as Float).coerceIn(0f, 1f)
                    setAlpha(fromA * (1f - f))
                    update()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) { onEnd() }
                })
                start()
            }
        }

        /** 右出退场：从手指带到的位置继续飞出屏右缘，透明度接当前值走到 0（统一 bullet-out 曲线） */
        fun exitRight(onEnd: () -> Unit, delayMs: Long = 0L) {
            backAnimator?.cancel()
            moveAnimator?.cancel()
            enterAnimator?.cancel()
            enterAnimator = null
            // 已经在飞走的行不再吃触摸，避免切换层时旧行和新行同时可点。
            // 注意：这里不能提前 update() / 只改 FLAG_NOT_TOUCHABLE 重排——
            // 带 startDelay 的行还没起跑就重排一次，Flyme 会把窗级模糊基底刷新掉，
            // 玻璃瞬间变薄，看着像右出开始就淡了 30%。触摸改为摘掉 View 层监听，
            // NOT_TOUCHABLE 随第一帧动画写 lp.x/lp.alpha 时一起落到窗口上。
            row.isClickable = false
            container.isClickable = false
            row.setOnTouchListener(null)
            container.setOnTouchListener(null)
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            val fromX = lp.x
            // 读窗口 alpha：入场没跑完就退场时，这里才是屏上真正的透明度
            val fromA = alphaNow()
            val toX = context.resources.displayMetrics.widthPixels
            if (!CapsuleAnimator.ENABLED) {
                lp.x = toX
                setAlpha(0f)
                update()
                onEnd()
                return
            }
            backAnimator = RowMotion.exit(
                fromX = fromX,
                fromAlpha = fromA,
                toX = toX,
                delayMs = delayMs,
                apply = { x, alpha ->
                    lp.x = x
                    setAlpha(alpha)
                    update()
                },
                onEnd = onEnd,
                onPerf = { frames, elapsedMs, maxGapMs, canceled ->
                    IslandTapDiag.recordEvent(
                        context, "PERF", "小面板退场", "RowWindow",
                        "行=${probeKey.ifEmpty { "第${index + 1}行" }} 延迟=${delayMs}ms 帧=$frames " +
                            "时长=${elapsedMs}ms 最大帧隔=${maxGapMs}ms " +
                            "平均=${if (frames > 1) elapsedMs / (frames - 1) else 0}ms " +
                            "帧率=${RowMotion.frameRateText(frames, elapsedMs)}fps" +
                            if (canceled) " 取消=是" else ""
                    )
                }
            )
            backAnimator?.start()
        }

        fun dismiss() {
            RowWindowRegistry.unregister(this)
            if (probeKey.isNotEmpty()) {
                CapsuleOverlapProbe.forget("小面板", probeKey)
                CapsuleLayoutArbiter.forget(probeKey)
            }
            moveAnimator?.cancel()
            backAnimator?.cancel()
            enterAnimator?.cancel()
            // 先拷一份：cancel 会同步触发 onEnd，onEnd 里可能又清这张表
            shredAnimators.toList().forEach { runCatching { it.cancel() } }
            shredAnimators.clear()
            shredFinish?.let { handler.removeCallbacks(it) }
            shredFinish = null
            shredGuard?.let { handler.removeCallbacks(it) }
            shredGuard = null
            // 覆盖层先于数据收尾销毁：行窗被外部摘掉时，碎片不能留在屏上
            closeShredOverlay()
            // 碎纸被强制打断（整组到点/清空）：数据还是要删，不然被删的行会带着内容复活
            if (shredding) finishShredOnce(pendingShredEnd ?: {})
            longPress?.let { handler.removeCallbacks(it) }
            longPress = null
            moveAnimator = null
            backAnimator = null
            // 面板收起/被外部摘行时手指可能还没抬：不能把窗留成等 UP 的 pendingDismiss，
            // 否则 hide 之后再没人来摘它，会留一层看不见的壳在屏上
            if (touching) {
                touching = false
                pendingDismiss = false
            }
            if (added) {
                val d = dialog
                val decor = d?.window?.decorView
                // 摘窗前先撤掉窗级模糊与背景：BlurredBackgroundDrawable 持有自己的表面，
                // 不随 Dialog 一起销毁时容易留下一块糊板残影
                runCatching { d?.window?.setBackgroundBlurRadius(0) }
                runCatching { d?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
                var dismissed = runCatching { d?.dismiss() }.isSuccess
                if (!dismissed && decor != null) {
                    // token 已失效导致 dismiss 抛异常：直接从 WMS 摘掉 decor，避免 SurfaceControl 留在屏上
                    runCatching { wm.removeViewImmediate(decor) }
                } else if (decor != null) {
                    // dismiss 只是把移除任务排进队列：真机上出现过「任务排了、表面没摘」，
                    // 屏上留一枚空玻璃胶囊。这里晚一拍复查，decor 还挂着就强摘。
                    handler.postDelayed({
                        if (decor.isAttachedToWindow) {
                            IslandTapDiag.recordEvent(
                                context, "SHRED", "表面残留强摘", "AppRowPanel",
                                "decor 仍挂载 → removeViewImmediate"
                            )
                            runCatching { wm.removeViewImmediate(decor) }
                        }
                    }, 400L)
                }
            }
            dialog = null
            added = false
            runCatching { onDismissed(this) }
        }

        /** 正在放碎纸：rebuild 对账时要跳过这扇窗，不能让它再走一次右出 */
        var shredding = false
            private set

        private val shredAnimators = mutableListOf<ValueAnimator>()
        private var shredFinish: Runnable? = null
        private var pendingShredEnd: (() -> Unit)? = null
        /** 碎纸收尾只允许跑一次：守护回调/中断/异常可能同时触达，重复 onEnd 会把清空调度跑两遍 */
        private var shredFinished = false
        /** 碎纸覆盖层：全屏透明、不可触摸，只装碎片；原行窗保持原尺寸原材质 */
        private var shredOverlay: Dialog? = null
        private var shredOverlayRoot: FrameLayout? = null
        /** 覆盖层超时守护：动画回调被卡住时也要把残影收掉 */
        private var shredGuard: Runnable? = null

        /**
         * 单行原地碎纸：把这一行切成 16dp 竖条往下掉。
         *
         * dev-146（方案 B）：碎片改画在一扇**独立的全屏透明覆盖窗**里，原行窗不再往下拉长、
         * 也不再摘窗材质 —— 窗还是那枚 58dp 高的玻璃胶囊，系统真模糊 / 快照玻璃继续糊着，
         * 碎片从原胶囊的屏幕位置起飞，落出窗边界也不会被裁。
         * 覆盖窗只画碎片、全程不可触摸；收尾一律 removeAllViews + dismiss，并带超时守护，不留残影。
         */
        fun shredThen(onEnd: () -> Unit) {
            if (shredding) return
            val rowW = if (row.width > 0) row.width else widthPx.coerceAtLeast(dp(200))
            val rowH = if (row.height > 0) row.height else dp(CAPSULE_H)
            // 碎片要连窗底那层玻璃一起碎：抓「整枚胶囊」而不是只抓行内容
            val bmp = capsuleBitmap(row, rowW, rowH)
            if (bmp == null || rowW <= 0 || !CapsuleAnimator.ENABLED) {
                IslandTapDiag.recordEvent(
                    context, "SHRED", "横滑碎纸跳过", "AppRowPanel",
                    "enabled=${CapsuleAnimator.ENABLED} 行=${row.width}x${row.height} " +
                        "bmpNull=${bmp == null} rowW=$rowW rowH=$rowH 层=$layer"
                )
                onEnd()
                return
            }
            val loc = IntArray(2)
            row.getLocationOnScreen(loc)
            val screenX = loc[0]
            val screenY = loc[1]
            shredding = true
            shredFinished = false
            pendingShredEnd = onEnd
            // 横滑到阈值时容器已经淡了一半，碎片首帧要接着这个透明度，不能先跳回实心
            val startAlpha = alphaNow()
            moveAnimator?.cancel()
            backAnimator?.cancel()
            enterAnimator?.cancel()
            // 窗高/材质都不动：只把它设成不可触摸，别挡住下面还在响应的前台
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            setAlpha(restAlpha())
            // 行内容藏掉但留在原位：窗里那枚玻璃胶囊要保持原尺寸，摘掉行会让容器塌成 0 高，
            // 窗背景（windowPill 的圆角轮廓）跟着画不出来，碎纸期间的虚化就又没了
            row.alpha = 0f
            row.isClickable = false
            update()
            // 碎片已经自带糊底：把窗底那层玻璃撤掉，否则碎纸期间屏上会留一枚不动的空胶囊
            if (windowBlur) {
                runCatching { dialog?.window?.setBackgroundBlurRadius(0) }
                windowBlur = false
            }
            runCatching { dialog?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
            val stripsRoot = openShredOverlay()
            if (stripsRoot == null) {
                // 覆盖窗建不起来（窗口数满/权限异常）：退回旧的窗内碎纸，别让这一行删不掉
                shredInsideWindow(bmp, rowW, rowH, startAlpha, onEnd)
                return
            }
            IslandTapDiag.recordEvent(
                context, "SHRED", "小面板行", "AppRowPanel",
                "覆盖层 loc=($screenX,$screenY) 行=${rowW}x${rowH} 窗高保持=${lp.height}"
            )
            val strips = (rowW / dp(16)).coerceIn(6, 12)
            val stripW = kotlin.math.ceil(rowW / strips.toFloat()).toInt()
            var total = 0L
            shredAnimators.clear()
            try {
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
                    stripsRoot.addView(iv, FrameLayout.LayoutParams(w, rowH).apply {
                        leftMargin = screenX + left
                        topMargin = screenY
                    })
                    val seed = i * 17
                    val delay = i * 8L
                    val dur = 620L + (seed % 180).toLong()
                    val drop = dp(170 + seed % 130)
                    val drift = if (seed % 2 == 0) dp(10 + seed % 22) else -dp(10 + seed % 22)
                    val rot = if (seed % 3 == 0) 18f + (seed % 12) else -(12f + (seed % 14))
                    val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                        startDelay = delay
                        duration = dur
                        interpolator = AccelerateInterpolator(1.25f)
                        addUpdateListener { a ->
                            val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                            iv.translationY = drop * f
                            iv.translationX = drift * f
                            iv.rotation = rot * f
                            iv.alpha = startAlpha * ((0.62f - f) / 0.34f).coerceIn(0f, 1f)
                        }
                    }
                    shredAnimators.add(animator)
                    animator.start()
                    total = maxOf(total, delay + dur)
                }
            } catch (t: Throwable) {
                abortShred(onEnd, "覆盖层碎片构建异常 ${t.javaClass.simpleName}: ${t.message?.take(40)}")
                return
            }
            if (shredAnimators.isEmpty()) {
                abortShred(onEnd, "覆盖层碎片数=0 行=${rowW}x${rowH}")
                return
            }
            runCatching { bmp.recycle() }
            IslandTapDiag.recordEvent(
                context, "SHRED", "覆盖层碎片", "AppRowPanel",
                "碎片=${shredAnimators.size} 行=${rowW}x${rowH} 层=$layer"
            )
            val finish = Runnable { finishShredOnce(onEnd) }
            shredFinish = finish
            handler.postDelayed(finish, total + 60L)
            // 守护：动画/回调被系统卡住时也要把覆盖层收掉（dev-26 的残影就是这么来的）
            val guard = Runnable {
                if (shredding) {
                    IslandTapDiag.recordEvent(
                        context, "SHRED", "覆盖层守护", "AppRowPanel", "超时强制收尾"
                    )
                    finish.run()
                }
            }
            shredGuard = guard
            handler.postDelayed(guard, total + 2500L)
        }

        /** 碎纸收尾只跑一次：清动画/覆盖层/状态后再回调 onEnd，重复触达不会摘两遍窗 */
        private fun finishShredOnce(onEnd: () -> Unit) {
            if (shredFinished) return
            shredFinished = true
            // 先拷一份：cancel 会同步触发 onEnd，onEnd 里可能又清这张表
            shredAnimators.toList().forEach { runCatching { it.cancel() } }
            shredAnimators.clear()
            shredGuard?.let { handler.removeCallbacks(it) }
            shredGuard = null
            closeShredOverlay()
            shredding = false
            shredFinish = null
            pendingShredEnd = null
            runCatching { onEnd() }
        }

        private fun abortShred(onEnd: () -> Unit, reason: String) {
            IslandTapDiag.recordEvent(context, "SHRED", "碎纸异常收尾", "AppRowPanel", reason)
            finishShredOnce(onEnd)
        }

        /** 打开碎纸覆盖窗：全屏、透明、不可触摸，只当碎片画布用 */
        private fun openShredOverlay(): FrameLayout? {
            closeShredOverlay()
            val root = FrameLayout(context)
            val ok = runCatching {
                val d = Dialog(context, R.style.CapsuleDialog)
                d.setCancelable(false)
                d.setCanceledOnTouchOutside(false)
                val w = d.window ?: return@runCatching false
                w.setType(lp.type)
                w.addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                )
                w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                w.setDimAmount(0f)
                w.setGravity(Gravity.TOP or Gravity.START)
                w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { w.setDecorFitsSystemWindows(false) }
                }
                d.setContentView(
                    root,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                val p = w.attributes
                p.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                p.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
                p.x = 0
                p.y = 0
                w.attributes = p
                d.show()
                shredOverlay = d
                shredOverlayRoot = root
                true
            }.getOrElse { t ->
                IslandTapDiag.recordEvent(
                    context, "SHRED", "覆盖层", "AppRowPanel",
                    "建窗失败 ${t.javaClass.simpleName}: ${t.message?.take(40)}"
                )
                false
            }
            if (!ok) {
                closeShredOverlay()
                return null
            }
            return root
        }

        private fun closeShredOverlay() {
            val root = shredOverlayRoot
            shredOverlayRoot = null
            if (root != null) runCatching { root.removeAllViews() }
            val d = shredOverlay
            shredOverlay = null
            if (d != null) {
                val decor = d.window?.decorView
                var dismissed = runCatching { d.dismiss() }.isSuccess
                if (!dismissed) {
                    // 覆盖窗 token 失效时 dismiss 抛异常：直接摘 decor，避免全屏透明表面残留
                    if (decor != null) runCatching { wm.removeViewImmediate(decor) }
                } else if (decor != null) {
                    // 同上：dismiss 排了任务但表面没摘时，晚一拍强摘，别留一块空玻璃板
                    handler.postDelayed({
                        if (decor.isAttachedToWindow) runCatching { wm.removeViewImmediate(decor) }
                    }, 400L)
                }
            }
        }

        /**
         * 兜底：覆盖窗建不起来时，仍按老办法把窗拉长、摘材质、碎片画在窗内。
         * 这条路径会牺牲碎纸期间的背景虚化，但至少行能删掉、不会有覆盖层残留。
         */
        private fun shredInsideWindow(
            bmp: android.graphics.Bitmap,
            rowW: Int,
            rowH: Int,
            startAlpha: Float,
            onEnd: () -> Unit
        ) {
            val dm = context.resources.displayMetrics
            val baseY = lp.y
            lp.height = (dm.heightPixels - baseY).coerceIn(dp(CAPSULE_H), dm.heightPixels)
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            setAlpha(restAlpha())
            container.removeView(row)
            if (windowBlur) runCatching { dialog?.window?.setBackgroundBlurRadius(0) }
            runCatching { dialog?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
            windowBlur = false
            update()
            IslandTapDiag.recordEvent(
                context, "SHRED", "小面板行", "AppRowPanel",
                "窗内兜底 y=$baseY 高→${lp.height} 行=${rowW}x${rowH}"
            )
            val strips = (rowW / dp(16)).coerceIn(6, 12)
            val stripW = kotlin.math.ceil(rowW / strips.toFloat()).toInt()
            // 行已摘掉，容器可能塌；用窗宽算居中起点，别指望 container.width
            val baseLeft = ((lp.width - rowW) / 2).coerceAtLeast(0)
            var total = 0L
            shredAnimators.clear()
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
                container.addView(iv, FrameLayout.LayoutParams(w, rowH).apply {
                    leftMargin = baseLeft + left
                    topMargin = 0
                })
                val seed = i * 17
                val delay = i * 8L
                val dur = 620L + (seed % 180).toLong()
                val drop = dp(170 + seed % 130)
                val drift = if (seed % 2 == 0) dp(10 + seed % 22) else -dp(10 + seed % 22)
                val rot = if (seed % 3 == 0) 18f + (seed % 12) else -(12f + (seed % 14))
                val animator = ValueAnimator.ofFloat(0f, 1f).apply {
                    startDelay = delay
                    duration = dur
                    interpolator = AccelerateInterpolator(1.25f)
                    addUpdateListener { a ->
                        val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                        iv.translationY = drop * f
                        iv.translationX = drift * f
                        iv.rotation = rot * f
                        iv.alpha = startAlpha * ((0.62f - f) / 0.34f).coerceIn(0f, 1f)
                    }
                }
                shredAnimators.add(animator)
                animator.start()
                total = maxOf(total, delay + dur)
            }
            runCatching { bmp.recycle() }
            val finish = Runnable {
                runCatching { container.removeAllViews() }
                finishShredOnce(onEnd)
            }
            shredFinish = finish
            handler.postDelayed(finish, total + 60L)
        }

        private fun rowBitmap(view: View): android.graphics.Bitmap? {
            var w = view.width
            var h = view.height
            if (w <= 0 || h <= 0) {
                // 松手那一刻行还没走完布局（刚入场/刚补位）：先按面板宽/胶囊高强制量一次，
                // 别因为零尺寸直接退回无动画删除。
                runCatching {
                    view.measure(
                        View.MeasureSpec.makeMeasureSpec(widthPx.coerceAtLeast(dp(200)), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(dp(CAPSULE_H), View.MeasureSpec.EXACTLY)
                    )
                    w = view.measuredWidth
                    h = view.measuredHeight
                }
            }
            if (w <= 0 || h <= 0) return null
            return runCatching {
                val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                view.draw(android.graphics.Canvas(bmp))
                bmp
            }.getOrNull()
        }

        /**
         * 碎纸用「整枚胶囊」位图：**窗底那层玻璃 + 行内容**画在同一张图上。
         *
         * 以前碎片只抓 `row.draw()`（纯内容），窗底那层磨砂留在窗上不动，观感就是
         * 「view 层碎了、背景没碎」，碎完屏上还留一枚空玻璃胶囊。
         * 现在先把同一套 `windowPill` 玻璃画进碎片底（带全屏快照取样，含折射/着色/描边），
         * 再叠行内容；碎纸开始时把窗底撤成透明，碎片自己就是完整的一枚胶囊。
         */
        private fun capsuleBitmap(view: View, w: Int, h: Int): android.graphics.Bitmap? {
            if (w <= 0 || h <= 0) return null
            return runCatching {
                val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(bmp)
                if (GlassStyle.enabled(context)) {
                    // blurBacked=false：碎片里要带上「糊过的背景像素」，不能只留一层薄着色；
                    // trackSnapshot=false：这里只借它画一次，别再多注册一个生命周期观察者
                    val pill = GlassStyle.windowPill(
                        view,
                        dp(CAPSULE_H) / 2f,
                        blurBacked = false,
                        trackSnapshot = false,
                        useStrip = true,
                        small = true
                    )
                    pill.setBounds(0, 0, w, h)
                    runCatching { pill.draw(canvas) }
                }
                runCatching { view.draw(canvas) }
                bmp
            }.getOrNull()
        }

        private fun finishPendingDismiss() {
            // 只有真的在等「手指抬起后摘窗」才动手；普通松手由面板 hide/补位统一收尾，
            // 否则上滑淡出刚起步，被按的那一行就被这里提前摘掉了
            if (!pendingDismiss) return
            pendingDismiss = false
            touching = false
            if (added) runCatching { dialog?.dismiss() }
            dialog = null
            added = false
        }

        private fun onTouch(e: MotionEvent): Boolean {
            GlassTouchGlow.onTouch(e)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // 整组回弹 / 上滑淡出途中又被按住：先停掉那条整组动画并复活整组
                    if (closingUp) {
                        closingUp = false
                        cancelGroupAnim()
                    }
                    cancelGroupAnim()
                    // 上一轮若因为摘窗丢了 UP，这里先清掉半截的跟手基准，别拿旧基准起算
                    groupDrag = null
                    groupDragCoalescer.cancel()
                    groupDragCoalescer.resetStats()
                    // 逐行停掉入场/补位/回弹，并把透明度拉回 1；
                    // 窗口 y 保持当前值，手指从这里起算（注入版 DOWN 也不把整窗吸回原位）
                    items.forEach { if (!it.win.shredding) it.win.freezeForGroupDrag() }
                    lp.x = 0
                    row.translationX = 0f
                    setAlpha(restAlpha())
                    update()
                    touching = true
                    touchStart(this)
                    clearPending = false
                    gesture.down(e)
                    baseX = lp.x
                    baseY = lp.y
                    restY = baseY
                    row.translationX = 0f
                    row.alpha = 1f
                    DockBus.panelGroupDrag?.invoke(0)
                    // 按住任意一行都暂停整组倒计时，并把事件同步给宿主消息胶囊
                    notifyTouchDown()
                    // 长按清空已去掉：按住不动和单点太容易混淆，删除只走「左右划一行 / 下划清空」
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "小面板行窗", "AppRowPanel",
                        "DOWN (${e.rawX.toInt()},${e.rawY.toInt()}) 层=$layer"
                    )
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!gesture.move(e)) return true
                    longPress?.let { handler.removeCallbacks(it) }
                    longPress = null
                    if (!swipeEnabled) return true
                    val dx = gesture.dx(e)
                    val dy = gesture.dy(e)
                    when {
                        gesture.horizontal -> {
                            // 横滑仍是「被按的那一行自己走」，不牵动整组
                            moveAnimator?.cancel()
                            moveAnimator = null
                            moveTargetY = -1
                            lp.x = (baseX + dx).toInt()
                            val a = CapsuleSwipe.horizontalAlpha(density, dx)
                            setAlpha(a)
                            update()
                        }
                        gesture.vertical -> {
                            // 上下划按 UI 注入版：整组一起位移，透明度也一起走
                            if (groupDrag == null) beginGroupDrag()
                            val dyNow = dy
                            groupDragCoalescer.schedule { applyGroupDrag(dyNow) }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = gesture.dx(e)
                    val dy = gesture.dy(e)
                    val cancel = e.actionMasked == MotionEvent.ACTION_CANCEL
                    groupDragCoalescer.flush()
                    touching = false
                    longPress?.let { handler.removeCallbacks(it) }
                    longPress = null
                    val verticalHandled = endGroupDrag(dy, cancel, this)
                    touchEnd()
                    if (!verticalHandled) DockBus.panelGroupRelease?.invoke()
                    // 点按判据按「总位移 < slop」算：2dp 只是开始跟手的门槛，
                    // 手指自然漂移不该把点按吞掉（注入版同样是低门槛跟手 + 宽容点按）
                    // raw 全 0 的幽灵 UP 在小面板上出现过：这时 dx/dy 是假的，
                    // 只要整轮没跟手过，就按点按处理，别再把它判成划走。
                    val phantomUp = e.rawX == 0f && e.rawY == 0f
                    val tapNow = !cancel && (
                        (kotlin.math.abs(dx) < touchSlop && kotlin.math.abs(dy) < touchSlop) ||
                            (phantomUp && !gesture.moved)
                        )
                    val phantom = cancel || (e.rawX == 0f && e.rawY == 0f && gesture.moved)
                    val loc = IntArray(2)
                    row.getLocationOnScreen(loc)
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "小面板行窗", "AppRowPanel",
                        "${if (cancel) "CANCEL" else "UP"} dx=${dx.toInt()} dy=${dy.toInt()} " +
                            "moved=${gesture.moved} vHandled=$verticalHandled tap=$tapNow " +
                            // 必须印 lp.alpha：容器 alpha 从 dev-293 起恒 1，只印它的话
                            // 任何「跟手淡到一半」都会显示成 a=1.00，看着像完全没淡
                            "loc=(${loc[0]},${loc[1]}) a=${"%.2f".format(lp.alpha)}" +
                            "/c${"%.2f".format(container.alpha)} " +
                            "flags=0x${Integer.toHexString(lp.flags)} 层=$layer"
                    )
                    if (clearPending) {
                        val fire = onClearAll
                        handler.post { fire() }
                    } else if (tapNow) {
                        // 跟手过一小段也要先归位：不能让下一次点花时面板还半透明地悬着
                        if (verticalHandled) snapGroupToRest()
                        setAlpha(restAlpha())
                        update()
                        IslandTapDiag.recordEvent(
                            context, "TAP", "小面板行窗", "AppRowPanel",
                            "点按打开 dx=${dx.toInt()} dy=${dy.toInt()}"
                        )
                        handler.post { onTap() }
                    } else if (gesture.moved && !cancel && !phantom) {
                        when {
                            verticalHandled -> Unit
                            gesture.horizontalReached(e) && !gesture.swipeFired -> {
                                gesture.markSwipeFired()
                                IslandTapDiag.recordEvent(
                                    context, "SWIPE", "小面板行窗", "AppRowPanel",
                                    "横滑 dx=${dx.toInt()} dy=${dy.toInt()}"
                                )
                                onSwipeDeleteAction()
                            }
                            else -> springBack(baseX, baseY)
                        }
                    } else if (!verticalHandled) {
                        springBack(baseX, baseY)
                    }
                }
            }
            return true
        }

        private fun springBack(toX: Int, toY: Int) {
            backAnimator?.cancel()
            val fromX = lp.x
            val fromY = lp.y
            val fromA = alphaNow()
            if (!CapsuleAnimator.ENABLED) {
                lp.x = toX
                lp.y = toY
                setAlpha(restAlpha())
                update()
                return
            }
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = CapsuleSwipe.SPRING_BACK_MS
                interpolator = DecelerateInterpolator(1.2f)
                addUpdateListener { a ->
                    val f = a.animatedValue as Float
                    lp.x = (fromX + (toX - fromX) * f).toInt()
                    lp.y = (fromY + (toY - fromY) * f).toInt()
                    setAlpha(fromA + (restAlpha() - fromA) * f)
                    update()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        lp.x = toX
                        lp.y = toY
                        setAlpha(restAlpha())
                        update()
                    }
                })
            }
            backAnimator = anim
            anim.start()
        }
    }

    private class LayerCallbacks(
        val groups: List<IslandInbox.AppGroupInfo> = emptyList(),
        val convs: List<IslandInbox.IslandConversation> = emptyList(),
        val onPick: (Any) -> Unit = {},
        val onDelete: (Any) -> Unit = {},
        val onClear: () -> Unit = {}
    )

    private var currentCallbacks: LayerCallbacks? = null

    fun isShowing(): Boolean = visible || items.isNotEmpty()

    /** dev-1024：转屏后把每行小胶囊的静止透明度基准切到横屏 0.30 / 竖屏 1.0 */
    fun syncSceneAlpha() {
        items.forEach { it.win.syncSceneAlpha() }
    }

    /** dev-1024：方向/场景变化后重算小面板行字色（横屏默认白字，真实背景帧采样到浅底才翻黑） */
    fun onSceneChanged() {
        syncSceneAlpha()
        val snap = items.toList()
        snap.forEach { runCatching { GlassStyle.forgetTone(it.row) } }
        snap.forEach { runCatching { toneRow(it.row, it.win) } }
    }

    /** 面板可见底边（屏幕 y），给消息大胶囊让位用 */
    fun bottomPx(): Int {
        if (items.isEmpty()) return topY
        return topY + items.size * slotPx() - dp(GAP)
    }

    fun setGeometry(yPx: Int, width: Int, repositionNow: Boolean = false) {
        // 外部（大胶囊）下划期间冻结基准：hostPanelY() 取的实时底边含本次拖动偏移，
        // 这时候把被抬高的 topY 写回来，layoutRows 再套一次 dragOffset，基准与偏移就叠成两倍距离。
        if (dragOffset != 0) return
        if (yPx > 0) topY = yPx
        if (width > 0 && width != widthPx) {
            widthPx = width
            if (items.isNotEmpty()) relayoutAll()
            return
        }
        if (repositionNow) layoutRows(animated = false)
    }

    private fun slotPx(): Int = dp(CAPSULE_H) + dp(GAP)

    /**
     * 上一次按哪一版快照定的字色。
     *
     * 行字色原来只在「行落位 / 建行」那一刻算一次：从深色桌面滑到浅色页面，
     * 背景换了但没有任何人重算，白字就一直压在浅底上。这里盯 GlassSnapshot.epoch，
     * 背景换一张就重算一遍，背景不动时一次都不算。
     */
    private var toneEpoch = -1
    private val toneTicker = object : Runnable {
        override fun run() {
            if (items.isEmpty()) return
            val e = GlassSnapshot.epoch
            if (e != toneEpoch) {
                toneEpoch = e
                val snap = items.toList()
                snap.forEach { runCatching { GlassStyle.forgetTone(it.row) } }
                snap.forEach { runCatching { toneRow(it.row, it.win) } }
            }
            handler.postDelayed(this, 400L)
        }
    }

    private fun startToneTicker() {
        handler.removeCallbacks(toneTicker)
        handler.postDelayed(toneTicker, 250L)
    }

    private fun stopToneTicker() {
        handler.removeCallbacks(toneTicker)
    }

    /**
     * 按行窗在屏幕上的真实矩形给标题/副标题定色。
     *
     * 不能用 `View.getLocationOnScreen`：overlay 窗里它返回的不是屏幕坐标
     * （实测返回 536,211，真实落点 y≈619），几行会拿到同一个错值，一起采到屏幕中部的亮区，
     * 于是整片面「深色壁纸 + 黑字」。行窗是 TOP|CENTER_HORIZONTAL，矩形只能从 lp 反推。
     */
    private fun toneRow(row: View, win: RowWindow) {
        val w = if (win.lp.width > 0) win.lp.width else row.width
        if (w <= 0) return
        val h = if (win.lp.height > 0) win.lp.height else dp(CAPSULE_H)
        val left = (context.resources.displayMetrics.widthPixels - w) / 2 + win.lp.x
        val top = win.restY
        GlassStyle.applyTextContrastFor(row, left, top, left + w, top + h)
    }

    private fun layoutRows(animated: Boolean) {
        if (touchActive || groupDrag != null || groupAnim != null || closingUp) return
        items.forEachIndexed { i, it ->
            val target = topY + i * slotPx()
            if (dragOffset != 0) {
                // 外部拖动中：基准 restY 保持冻结（被抬高的 topY 已在 setGeometry 挡住），
                // 只在现有基准上套整组偏移；不能再 moveTo(target) 重写 restY，否则偏移会被算进基准叠两次。
                if (!it.win.shredding) it.win.offsetY(it.restY + dragOffset)
                return@forEachIndexed
            }
            it.restY = target
            it.win.restY = target
            toneRow(it.row, it.win)
            if (!animated) {
                it.win.moveTo(target)
            } else {
                it.win.moveToAnimated(target)
            }
        }
        startToneTicker()
    }

    /** 宽度变了：按同一层重排（先量行，再换窗） */
    private fun relayoutAll() {
        val callbacks = currentCallbacks
        when (layer) {
            2 -> callbacks?.let { showContacts(pkg, user, it.convs, it.onPick, it.onDelete, it.onClear) }
            else -> callbacks?.let { showApps(it.groups, it.onPick, it.onDelete, it.onClear) }
        }
    }

    fun showApps(
        groups: List<IslandInbox.AppGroupInfo>,
        onPick: (IslandInbox.AppGroupInfo) -> Unit,
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit,
        onClearAll: () -> Unit
    ) {
        if (CapsuleInterruptHold.active()) {
            IslandTapDiag.recordEvent(
                context, "SKIP", "小胶囊面板", "CapsuleInterrupt",
                "面板/实况展开期间不弹回（${CapsuleInterruptHold.stateText()}）"
            )
            return
        }
        val switched = layer == 2
        layer = 1
        bindGroupDrag()
        currentCallbacks = LayerCallbacks(
            groups = groups,
            onPick = { onPick(it as IslandInbox.AppGroupInfo) },
            onDelete = { onSwipeDelete(it as IslandInbox.AppGroupInfo) },
            onClear = onClearAll
        )
        val ordered = groups.sortedBy { it.lastTime }.takeLast(8)
        rebuild(ordered.map { g ->
            RowSpec(
                key = "app:${g.pkg}:${g.user}",
                row = appRow(g),
                group = g,
                // 多会话应用不先 hide：让 showContacts 在同一块面板上做「旧行右出 + 新行左入」；
                // 只有单会话直达聊天时才需要先把面板收掉
                onTap = {
                    if (g.contacts <= 1) hide("点应用")
                    onPick(g)
                },
                onDelete = { onSwipeDelete(g) },
                onClearAll = onClearAll
            )
        }, switched)
    }

    fun showContacts(
        pkgIn: String,
        userIn: Int,
        conversations: List<IslandInbox.IslandConversation>,
        onPick: (IslandInbox.IslandConversation) -> Unit,
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit,
        onClearAll: () -> Unit
    ) {
        if (CapsuleInterruptHold.active()) {
            IslandTapDiag.recordEvent(
                context, "SKIP", "小胶囊面板", "CapsuleInterrupt",
                "面板/实况展开期间不弹回（${CapsuleInterruptHold.stateText()}）"
            )
            return
        }
        val switched = layer == 1
        layer = 2
        bindGroupDrag()
        pkg = pkgIn
        user = userIn
        currentCallbacks = LayerCallbacks(
            convs = conversations,
            onPick = { onPick(it as IslandInbox.IslandConversation) },
            onDelete = { onSwipeDelete(it as IslandInbox.IslandConversation) },
            onClear = onClearAll
        )
        val ordered = conversations.sortedBy { it.last.time }.takeLast(8)
        rebuild(ordered.map { c ->
            RowSpec(
                key = "conv:${c.pkg}:${c.user}:${c.contact}",
                row = contactRow(c),
                conv = c,
                onTap = { hide("点会话"); onPick(c) },
                onDelete = { onSwipeDelete(c) },
                onClearAll = onClearAll
            )
        }, switched)
    }

    /** 整组纵向拖动：所有行跟手，松手各自回位（被按住的那扇窗自己先回弹） */
    private fun bindGroupDrag() {
        DockBus.panelGroupDrag = { offset -> if (visible) offsetRows(offset) }
        DockBus.panelGroupRelease = { if (visible) releaseRows() }
    }

    private fun makeParams(y: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            // 窗宽 = 胶囊宽（不是整屏宽）。窗级模糊的糊区就是整扇窗，
            // 还按屏宽建窗的话糊出来的是一条横贯全屏的矩形光板，不是一枚胶囊。
            widthPx.coerceAtLeast(dp(200)),
            dp(CAPSULE_H),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            this.y = y
            alpha = IslandLayout.capsuleAlpha(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
                runCatching {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
        }

    /**
     * 换一批行 = **按 key 原地对账**，不是整块重建。
     *
     * 旧实现每次 refresh 都摘掉全部窗再挂回来，于是「来一条新消息」会把整个面板
     * 重播一遍入场动画（注入版是原地补一行，所以两边手感完全对不上）。
     * 现在的规则：
     * - key 还在：只换内容 + 回调，窗不重挂，位置用小位移动画补；
     * - key 新增：只这一行左入（面板已在屏时不重播 90ms 领跑）；
     * - key 消失：只这一行右出，其余行补位。
     */
    private fun rebuild(specs: List<RowSpec>, layerSwitch: Boolean = false) {
        // 面板在屏期间留一张新鲜快照：碎纸碎片要靠它烘出「糊过的背景」，
        // 30 秒 TTL 内不重复拍，平时几乎零开销
        if (specs.isNotEmpty() && GlassStyle.glassPath(context)) {
            runCatching { GlassSnapshot.ensureFresh(context) }
        }
        if (closingUp) {
            // 上滑淡出途中来了新内容：撤销这次淡出，整组先回到基准位再对账
            closingUp = false
            cancelGroupAnim()
            snapGroupToRest()
        }
        if (touchActive || groupDrag != null || groupAnim != null) {
            // 手指还在拖/整组动画还没结束：不要在这时候摘窗重建，否则整组位移会被补位动画抢回去。
            // 层切换标记必须一起挂起，否则延迟到 320ms 后对账时就退化成普通滑入（只剩右出、没有左入）。
            pendingRebuild = specs
            pendingLayerSwitch = layerSwitch
            return
        }
        // 这一轮是最新数据：作废按住期间挂起的旧对账，避免 320ms 后旧 specs 把删掉的行复活
        pendingRebuild = null
        pendingLayerSwitch = false
        if (specs.isEmpty()) {
            items.toList().forEach { it.win.dismiss() }
            items.clear()
            visible = false
            notePanelGone()
            onHidden?.invoke()
            return
        }
        val wasVisible = visible
        // 点花这一次的"等大胶囊落定"延时：**整轮只读一次**。
        // 以前写在每行的 enterIn 里、读完即清零，结果只有第 0 行拿到 300ms，
        // 第 1 行反而只有 70ms —— 起跑顺序直接从第 2 行开始，最上面那行最后才出来。
        val entryLead = DockBus.panelEntryDelayMs.also { DockBus.panelEntryDelayMs = 0L }
        val kept = HashMap<String, RowItem>(items.size)
        items.forEach { kept[it.key] = it }
        val next = ArrayList<RowItem>(specs.size)
        var freshOrder = 0
        specs.forEachIndexed { i, spec ->
            val y = topY + i * slotPx()
            val reuse = kept.remove(spec.key)
            if (reuse != null && reuse.win.shredding) {
                // 这一行正在碎纸（数据还没删）：内容/位置都别动，等它自己收尾
                next.add(reuse)
            } else if (reuse != null) {
                reuse.win.rebind(spec)
                // 宽度改过（设置里改宽度百分比）时复用的窗还是旧宽：窗级模糊的糊区就是这扇窗，
                // 不同步宽会让窗比内容窄/宽，一眼看得出来。
                val wantW = widthPx.coerceAtLeast(dp(200))
                if (reuse.win.lp.width != wantW) reuse.win.lp.width = wantW
                reuse.restY = y
                reuse.win.restY = y
                reuse.win.index = i
                reuse.win.moveToAnimated(y)
                // 补位动画 190ms 跑完再校验：动画途中读到的都是中间值。
                // 被系统吞掉（08:49 那类）就由仲裁器补写，最多 3 轮。
                CapsuleLayoutArbiter.verifyLater(
                    "小面板", spec.key, y,
                    apply = { yy -> reuse.win.moveTo(yy) },
                    read = { reuse.win.yNow() },
                    delayMs = CapsuleSwipe.Y_SHIFT_MS + 60L
                )
                next.add(reuse)
            } else {
                val container = FrameLayout(context).apply {
                    clipChildren = false
                    clipToPadding = false
                }
                // dev-1014：新行窗挂上之前就先停到屏外并置 alpha=0。
                // 以前 makeParams 是 x=0/alpha=1，等 add()（dlg.show）之后的 enterIn 才拨到屏外；
                // 首次展开时第一扇窗偶尔会在落点闪一帧——还没等 update 生效就先画了初始窗。
                // 把起点直接写进初始 LayoutParams，show() 的第一帧就在屏外且全透明。
                val initialLp = makeParams(y).apply {
                    if (CapsuleAnimator.ENABLED) {
                        x = RowMotion.enterStartX(
                            width, context.resources.displayMetrics.widthPixels,
                            0, dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
                        )
                        alpha = 0f
                    }
                }
                val win = RowWindow(
                    container = container,
                    row = spec.row,
                    lp = initialLp,
                    restY = y,
                    index = i,
                    onTap = spec.onTap,
                    onClearAll = spec.onClearAll
                ).also { it.probeKey = spec.key }
                win.onRemoved = { w -> removeWindow(w) }
                win.onDismissed = { w -> liveWindows.remove(w) }
                win.onSwipeDeleteAction = {
                    win.fadeOutInPlace {
                        win.onRemoved(win)
                        spec.onDelete()
                    }
                }
                if (win.add()) {
                    liveWindows.add(win)
                    RowWindowRegistry.register(win, "小面板", spec.key, role = "SMALL_ROW", kind = "APP_API") { win.dismiss() }
                    next.add(RowItem(spec.key, spec.row, win, y, spec.group, spec.conv))
                    // 首次入场就走一次：layoutRows 在触摸/动画期间会整段跳过，字色不能等
                    toneRow(spec.row, win)
                    CapsuleLayoutArbiter.verifyLater(
                        "小面板", spec.key, y,
                        apply = { yy -> win.moveTo(yy) },
                        read = { win.yNow() },
                        delayMs = CapsuleSwipe.ENTER_MS + 80L
                    )
                    // 面板本来就在屏上：新行自己滑进来，别把整组重播一遍。
                    // 层切换（应用↔联系人）：旧行右出飞出，新行晚半拍从屏外左入，轻微叠化。
                    if (wasVisible) {
                        // 面板已经在屏上、又正好赶上大胶囊在排队/在飞：下排要等上排落位，
                        // 否则「先动的是下面那排」——和「大胶囊先落位，随后小胶囊」的口径相反。
                        // 和大胶囊这条流水对齐：等它 N 颗跑完，新行接在第 N*90。
                        // 排队中由 enterIn 自己 park 等 EntryQueue 起跑；已起跑取剩余队列时间。
                        // 以前排队时硬写 ENTER_MS+CASCADE_LEAD_MS=410ms，4 大时比实际 360ms 晚、
                        // 2 大时又晚 230ms，和上排脱节。
                        val bigWait = DockBus.bigEnterLeadMs()
                        win.enterIn(
                            leadMs = if (layerSwitch) CapsuleSwipe.EXIT_MS / 2 else bigWait,
                            order = freshOrder,
                            offScreen = layerSwitch
                        )
                    } else {
                        // 首次展开：起跑时刻对齐"大胶囊落定"（entryLead），面板窗提前建好等着；
                        // 第 0 行就是 entryLead，往下每行 +70ms，严格从上到下。
                        win.enterIn(leadMs = entryLead, order = freshOrder)
                    }
                    freshOrder++
                } else win.dismiss()
            }
        }
        // 这一轮没对上的旧行：各自右出，动画结束自己摘窗；碎纸中的行不动
        // 同样先拷一份：exitRight 在动画关闭时会同步收尾，收尾里可能再动这张表
        kept.values.toList().forEach { if (!it.win.shredding) it.win.exitRight({ it.win.dismiss() }) }
        items.clear()
        items.addAll(next)
        if (dragOffset != 0) {
            // 拖拽中大胶囊还没松手：对账出来的新行也要留在被带下去的位置
            next.forEach {
                it.win.moveTo(it.restY)
                it.win.offsetY(it.restY + dragOffset)
            }
        }
        visible = items.isNotEmpty()
        DockBus.setSmallPanelVisible(visible, "api")
        IslandTapDiag.recordEvent(
            context, "API", "小面板行窗", "AppRowPanel",
            "对账 n=${items.size} 新=${freshOrder} 旧=${kept.size} topY=$topY w=$widthPx"
        )
        items.firstOrNull()?.win?.report("挂窗后")
        // 这一轮被摘出 items 的碎纸行要等它自己收尾；收尾没回来就成孤儿窗，
        // 3.6s（碎纸守护之后）清点一次，把没人认领的窗摘掉
        if (kept.values.toList().any { it.win.shredding }) {
            handler.postDelayed({ sweepOrphans("对账后碎纸窗", includeShredding = true) }, SHRED_CLEAR_GUARD_MS + 400L)
        }
    }

    /**
     * 整组上滑淡出：所有行一起上浮 28dp 淡出，230ms，出完再收起。
     * 和注入版 fadePanelUp 同一口径；一次只跑这一条，避免和回弹/补位同时改窗 y。
     */
    private fun fadeGroupUpThen(then: () -> Unit) {
        cancelGroupAnim()
        val list = items.toList()
        if (list.isEmpty() || !CapsuleAnimator.ENABLED) {
            list.forEach { it.win.dismiss() }
            then()
            return
        }
        val rise = dp(28)
        val fromY = HashMap<RowWindow, Int>(list.size)
        val fromA = HashMap<RowWindow, Float>(list.size)
        list.forEach { item ->
            item.win.freezeForGroupDrag()
            fromY[item.win] = item.win.yNow()
            fromA[item.win] = item.win.alphaNow()
        }
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { va ->
                val f = (va.animatedValue as Float).coerceIn(0f, 1f)
                fromY.forEach { (w, y0) ->
                    // dev-884：上浮淡出期间保持场景基准 alpha（横屏 0.30，其余 1.0），
                    // 折射/磨砂一直显示到摘窗，不提前淡成磨砂层
                    if (!w.shredding) w.dragY((y0 - rise * f).toInt(), w.sceneRestAlpha())
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    groupAnim = null
                    groupAnimKind = ""
                    list.forEach { if (!it.win.shredding) it.win.dragY(it.win.yNow(), 0f) }
                    then()
                }
            })
        }
        groupAnim = anim
        groupAnimKind = KIND_FADE_UP
        anim.start()
    }

    /** 面板真的空了：清显示标记并让花朵/岛窗回到固定落位 */
    private fun notePanelGone() {
        if (isShowing()) return
        DockBus.setSmallPanelVisible(false, "api")
        DockBus.onPanelClosed?.invoke()
        // 面板摘干净后补一张无自己的快照：碎纸碎片拿它当糊底，玻璃里不会出现自己的鬼影
        if (GlassStyle.enabled(context)) runCatching { GlassSnapshot.refreshAfterHide(context) }
    }

    /** 某一行被划走：摘窗 + 其余行补位 */
    private fun removeWindow(win: RowWindow) {
        if (touchActive && touchedWin === win) releaseTouchIfHeld()
        val idx = items.indexOfFirst { it.win === win }
        // 面板整组已经收过一轮（items 已清空）时也要把窗摘掉，否则碎纸窗会留在屏上
        if (idx >= 0) items.removeAt(idx)
        win.dismiss()
        if (items.isEmpty()) {
            visible = false
            notePanelGone()
            onHidden?.invoke()
            return
        }
        items.forEachIndexed { i, it ->
            val target = topY + i * slotPx()
            it.restY = target
            it.win.restY = target
            it.win.index = i
            if (dragOffset != 0) {
                it.win.moveTo(target)
                it.win.offsetY(target + dragOffset)
            } else {
                it.win.moveToAnimated(target)
            }
        }
    }

    /**
     * 孤儿窗清扫：把「建过窗但已经不在 items 里」的行窗一律摘掉。
     *
     * 碎纸 + 对账交叉时会出现这种窗：rebuild 跳过正在碎纸的旧行（等它收尾），
     * 但收尾回调一旦没回来，这扇窗就再没人认领，屏上留一枚 58dp 的空玻璃胶囊。
     * 每次碎纸收尾/收起/对账后各扫一遍，并把人话写进诊断（含坐标与尺寸），
     * 下次再有残影，看时间线就能分清是「我们的孤儿窗」还是别人的界面。
     */
    fun sweepOrphans(reason: String, includeShredding: Boolean = false) {
        val alive = items.map { it.win }.toHashSet()
        val orphans = liveWindows.filter { w -> w !in alive && (includeShredding || !w.shredding) }
        if (orphans.isEmpty()) {
            IslandTapDiag.recordEvent(
                context, "SWEEP", "窗清点", "AppRowPanel",
                "reason=$reason 活窗=${liveWindows.size} 项=${alive.size} 孤儿=0 " +
                    "登记[${RowWindowRegistry.summary()}] " +
                        "角色[${RowWindowRegistry.roleSummary()}] " +
                        "跨进程[${CarrierState.summary()}] " +
                        "最久=${RowWindowRegistry.oldestAgeMs()}ms"
            )
            // 空跑这一拍也顺手比一次交叠：窗静止时不会再报到，靠这里补心跳
            CapsuleOverlapProbe.check("清扫:$reason")
            val regN = RowWindowRegistry.count("小面板")
            if (regN != liveWindows.size) {
                IslandTapDiag.recordEvent(
                    context, "REG", "对账不一致", "小面板",
                    "reason=$reason 登记=$regN 活窗=${liveWindows.size} 明明[${
                        liveWindows.joinToString(",") { RowWindowRegistry.tagOf(it) }
                    }]"
                )
            }
            return
        }
        orphans.forEach { w ->
            IslandTapDiag.recordEvent(
                context, "SWEEP", "孤儿行窗", "AppRowPanel",
                "reason=$reason loc=(${w.lp.x},${w.lp.y}) ${w.lp.width}x${w.lp.height} → 摘窗"
            )
            runCatching { w.dismiss() }
            liveWindows.remove(w)
        }
        IslandTapDiag.recordEvent(
            context, "SWEEP", "窗清点", "AppRowPanel",
            "reason=$reason 活窗=${liveWindows.size} 项=${alive.size} 孤儿=${orphans.size} 已摘"
        )
    }

    /**
     * 下划清空：整列各行一起碎纸，全部碎完再删数据。
     *
     * 碎纸期间每扇行窗自己撑一扇全屏覆盖层画碎片（dev-146），所以这里只要把倒计时对齐：
     * 最后一行报完成时才 `forceHide` + 清队列，中间不能提前摘窗，否则碎片跟着窗一起没了。
     */
    private fun shredAllThen(clear: () -> Unit) {
        // dev-966：上一批还没结清又来了新的一批（极少见）：先按原作用域结清
        pendingClear?.let { settlePendingClear("新清空插入") }
        val wins = items.toList().map { it.win }.filter { !it.shredding }
        if (wins.isEmpty() || !CapsuleAnimator.ENABLED) {
            clear()
            return
        }
        val captured = wins.toList()
        val batch = PendingClear(captured, clear)
        pendingClear = batch
        var left = captured.size
        val lock = Any()
        captured.forEach { w ->
            w.shredThen {
                val done = synchronized(lock) {
                    left -= 1
                    left <= 0
                }
                if (done) finishClearBatch(batch, "全部碎完", hideCurrent = true)
            }
        }
        // 守护：有一行碎纸回调卡住没回来，也必须把这批窗摘掉，不能留表面在屏上
        val guard = Runnable { finishClearBatch(batch, "守护超时", hideCurrent = true) }
        pendingClearGuard = guard
        handler.postDelayed(guard, SHRED_CLEAR_GUARD_MS)
        // 碎纸结束后再清点一次：对账把碎纸行摘出 items 的、回调没回来的，全在这里兜底摘掉
        val sweep = Runnable { sweepOrphans("下划清空碎纸后", includeShredding = true) }
        pendingClearSweep = sweep
        handler.postDelayed(sweep, SHRED_CLEAR_GUARD_MS + 400L)
    }

    fun refreshMaterials() {
        // 材质在窗背景上（行自己不再画玻璃），这里必须让每扇窗按当前滑杆重铺一次：
        // 以前只刷 row 的背景，改成窗级材质后那颗逻辑就成了空转。
        items.forEach { it.win.refreshGlass() }
    }

    fun reposition(animated: Boolean = true, onEnd: (() -> Unit)? = null) {
        if (items.isEmpty()) {
            onEnd?.invoke()
            return
        }
        if (touchActive || groupDrag != null || groupAnim != null || closingUp) return
        layoutRows(animated)
        onEnd?.let { done ->
            if (!animated || !CapsuleAnimator.ENABLED) done()
            else handler.postDelayed(done, CapsuleSwipe.Y_SHIFT_MS + 20L)
        }
    }

    /**
     * 大胶囊纵向拖动时，整组跟着走（不改变每行的回落基准）。
     *
     * 之前这里有三道早退（`groupAnim != null` 等）和松手后 210ms 再动，实际表现是
     * 「偶尔不跟」和「松手停在下边回不来」——回弹被跳过一次就再没人把它拉回去。
     * 现在把外部偏移记成 [dragOffset]：偏移本身随时可以改，松手一律立刻起一条回弹；
     * 中途重建（新消息对账）也会按 dragOffset 落在同一个位置，不会突然跳回原位。
     */
    fun offsetRows(offsetPx: Int) {
        if (!visible || items.isEmpty() || closingUp) return
        if (offsetPx == 0 && dragOffset == 0) return   // 大胶囊只是按下：别动已经在跑的回弹
        if (groupDrag != null) return          // 自己的整组手势优先级更高
        if (groupAnim != null) cancelGroupAnim()  // 回弹/淡出在跑就先停，避免两条曲线抢 y
        dragOffset = offsetPx
        items.forEach {
            if (!it.win.shredding) it.win.offsetY(it.restY + offsetPx)
        }
    }

    fun releaseRows() {
        if (!visible || items.isEmpty()) return
        val had = dragOffset
        dragOffset = 0
        if (had == 0) return
        if (groupDrag != null || closingUp) return
        IslandTapDiag.recordEvent(
            context, "SPRING", "小面板", "AppRowPanel",
            "外部拖动松手回弹 offset=${had}px"
        )
        // 和大胶囊整窗回弹同一条 220ms 曲线：松手两块一起落回，不会一前一后
        springGroupToRest(CapsuleSwipe.H_SPRING_MS)
    }

    fun hide(reason: String = "收起", skipExit: Boolean = false) {
        if (!visible && items.isEmpty()) return
        // 面板开始收就作废入场时间轴：等到 onPanelClosed 收尾再作废会晚 ~700ms，
        // 这中间用户又点一次花，新时间轴会被这条迟到的作废杀掉（表现是"点了没反应"）。
        CapsuleEntry.cancel("小面板收起")
        // 上滑淡出还没走完时，定时器再喊一次 hide 不能插进来再演一遍右出
        if (closingUp && !skipExit) return
        releaseTouchIfHeld()
        groupDragCoalescer.cancel()
        groupDrag = null
        pendingRebuild = null
        dragOffset = 0
        cancelGroupAnim()
        groupClearArmed = false
        visible = false
        stopToneTicker()
        val snapshot = items.toList()
        items.clear()
        IslandTapDiag.recordEvent(context, "API", "小面板", "AppRowPanel", "收起（$reason）")
        if (skipExit) {
            // 上滑的 230ms 淡出已经演完，这里只负责摘窗，不再补一次右出
            snapshot.forEach { runCatching { it.win.dismiss() } }
            closingUp = false
            notePanelGone()
            onHidden?.invoke()
            sweepOrphans("收起/跳过退场", includeShredding = true)
            return
        }
        closingUp = false
        // 右出时序和大胶囊对齐（和 IslandOverlayService.requestHostPanelHide 同一口径）：
        // 大胶囊按 0/60/120…ms 逐行起跑，小面板第一行 = 最后一颗大胶囊起跑 + 60ms。
        // 不能再用 DockBus.bigCapsuleAbove 的固定 90ms 布尔判断：单颗大胶囊时会晚 30ms，
        // 多颗大胶囊时甚至会早于最后一颗大胶囊起跑，整栈看起来像两块各飞各的。
        // 计时器动作内 CapsuleCountdown.autoExitRowsForPanel 已拍下本轮随整组退出的行数；
        // 大面板已经不在或用户手动收小面板时为 0，立即起跑。
        val exitRows = CapsuleCountdown.autoExitRowsForPanel.coerceAtLeast(0)
        val baseExit = if (exitRows > 0) {
            (exitRows - 1).toLong() * CapsuleSwipe.EXIT_STEP_MS + CapsuleSwipe.PANEL_EXIT_GAP_MS
        } else 0L
        IslandTapDiag.recordEvent(
            context, "API", "小面板", "AppRowPanel",
            "右出时序 行数=${snapshot.size} 大胶囊退出=$exitRows 首行延迟=${baseExit}ms 步进=${CapsuleSwipe.EXIT_STEP_MS}ms"
        )
        snapshot.forEachIndexed { i, it ->
            // 碎纸中的行不参与右出：让它把自己的碎片放完，收尾时自己摘窗
            if (it.win.shredding) return@forEachIndexed
            val delay = baseExit + i * CapsuleSwipe.EXIT_STEP_MS
            it.win.exitRight(onEnd = { it.win.dismiss() }, delayMs = delay)
        }
        // 按行数算收尾时刻：固定 420ms 会把第 4 行以后的退场从中间掐断
        val last = baseExit + (snapshot.size - 1).coerceAtLeast(0) * CapsuleSwipe.EXIT_STEP_MS +
            CapsuleSwipe.EXIT_MS + 120L
        handler.postDelayed({
            snapshot.forEach { runCatching { it.win.dismiss() } }
            notePanelGone()
            sweepOrphans("收起后退场", includeShredding = true)
            // 窗口摘干净了补一张：下次碎纸碎片直接拿这张没有自己的快照当糊底
            if (GlassStyle.enabled(context)) runCatching { GlassSnapshot.refreshAfterHide(context) }
        }, last)
        onHidden?.invoke()
    }

    fun forceHide(reason: String = "强制收起") {
        releaseTouchIfHeld()
        groupDragCoalescer.cancel()
        groupDrag = null
        pendingRebuild = null
        dragOffset = 0
        cancelGroupAnim()
        groupClearArmed = false
        closingUp = false
        visible = false
        items.toList().forEach { runCatching { it.win.dismiss() } }
        items.clear()
        notePanelGone()
        onHidden?.invoke()
        sweepOrphans("强制收起/$reason", includeShredding = true)
    }

    fun destroy() {
        forceHide("销毁")
        sweepOrphans("销毁", includeShredding = true)
        onHidden = null
    }

    // ---------------------------------------------------------------- 行内容

    private fun appRow(g: IslandInbox.AppGroupInfo): LinearLayout {
        val single = g.contacts <= 1
        // dev-940：小胶囊行整体改用大胶囊 Preset.CAPSULE；dev-941 恢复左侧层级色条
        val row = RowContent(context, RowContent.Preset.CAPSULE)
        row.addLeading(strip(APP_STRIP))
        val icon = row.capsuleIcon(26)
        runCatching { context.packageManager.getApplicationIcon(g.pkg) }
            .getOrNull()?.let { icon.setImageDrawable(it) }
        row.setContent(
            title = appLabel(g.pkg) + if (g.user != 0) " · 分身" else "",
            subtitle = g.lastText,
            trailing = if (single) null else "×${g.contacts.coerceAtLeast(1)}"
        )
        // 字色不在这里定：此刻行没有宽高，采样必然失败，只能退回配置色判错一整屏。
        // 统一在行窗落位后走 toneRow()，用窗口 lp 算屏幕矩形。
        return row
    }

    private fun contactRow(c: IslandInbox.IslandConversation): LinearLayout {
        val name = c.contact.ifBlank {
            appLabel(c.pkg) + if (c.user != 0) " · 分身" else ""
        }
        val row = RowContent(context, RowContent.Preset.CAPSULE)
            .addLeading(strip(CONTACT_STRIP))
            .addLeading(avatarView(name, c))
            .setContent(
                title = name,
                subtitle = timeText(c.last.time) + "  " +
                    (c.last.text.takeIf { it.isNotBlank() } ?: c.last.title),
                trailing = "×${c.count.coerceAtLeast(1)}"
            )
        // 同上：建行时无宽高，定色交给 toneRow()
        return row
    }

    private fun strip(color: String): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(3), dp(36)).apply {
            marginEnd = dp(9)
            gravity = Gravity.CENTER_VERTICAL
        }
        background = GradientDrawable().apply {
            setColor(Color.parseColor(color))
            cornerRadius = dp(2).toFloat()
        }
    }

    private val avatarPalette = intArrayOf(
        0xFF5AC8FA.toInt(), 0xFF34C759.toInt(), 0xFFFF9F0A.toInt(),
        0xFFFF375F.toInt(), 0xFFAF52DE.toInt(), 0xFF30D158.toInt()
    )

    private fun avatarView(name: String, conv: IslandInbox.IslandConversation? = null): View {
        val key = conv?.let { IslandAvatarCache.key(it.pkg, it.user, it.contact.ifBlank { it.last.title }) }
        val avatar = key?.let { IslandAvatarCache.get(it) }
        if (avatar != null) {
            return ImageView(context).apply {
                setImageBitmap(avatar)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) }
                scaleType = ImageView.ScaleType.CENTER_CROP
                GlassStyle.registerToneBackground(
                    this, darkColor = 0x1FFFFFFF, lightColor = 0x14000000, radiusPx = -1f
                )
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: android.graphics.Outline) {
                        outline.setOval(0, 0, v.width, v.height)
                    }
                }
            }
        }
        return TextView(context).apply {
            text = name.take(1).ifBlank { "?" }
            setTextColor(Color.WHITE)
            textSize = 12.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { rightMargin = dp(8) }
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

    private fun textColumn(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), 0, dp(6), 0)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private fun titleText(value: String, bold: Boolean): TextView = TextView(context).apply {
        text = value
        setTextColor(Color.WHITE)
        textSize = 15f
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

    private fun timeText(time: Long): String =
        if (time <= 0L) "" else java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(time))

    private fun appLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
