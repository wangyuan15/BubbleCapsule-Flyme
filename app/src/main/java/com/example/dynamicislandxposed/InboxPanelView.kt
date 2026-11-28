package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * 点花朵后弹出的收纳面板。
 *
 * 第一层：应用（应用名 ×N ｜ 最后一条）→ 轻点进第二层，左右滑删除整个应用。
 * 第二层：联系人（首字头像 + 时间 + 最后一条 ×N）→ 轻点跳应用并清空该人，左右滑只删除。
 *
 * 窗口做成「屏幕宽、内容居中」：这样每枚胶囊左右划时能像播放胶囊一样整条滑出屏幕再消失，
 * 而不会被窗口边界裁掉。面板已经显示时用 [present] 原地换内容，不重建窗口。
 */
class InboxPanelView(private val context: Context, private val systemWindow: Boolean = false) {

    private companion object {
        const val KIND_APP = 0
        const val KIND_CONTACT = 1
        const val APP_BG = "#F2121A27"
        // 只装一个联系人的应用行（点一下直达聊天）：底色在 APP_BG 基础上压暗 10%
        const val APP_BG_DARK = "#F2101723"
        const val APP_STROKE = "#405AC8FA"
        const val APP_STRIP = "#FF5AC8FA"
        const val CONTACT_BG = "#F2221622"
        const val CONTACT_STROKE = "#40FF9FB0"
        const val CONTACT_STRIP = "#FFFF7A8C"
        const val CAPSULE_H = 58
        const val GAP = 6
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
    private var autoHideRunnable: Runnable? = null
    /** 共享整组计时期间，面板自己不再挂 5 秒 autoHide */
    private var sharedTimer = false
    private var hiding = false
    /** 诊断：当前内容层与上次写链路时的层，避免每刷新一次都记一行 */
    private var layerLabel = "面板"
    private var lastLoggedLayer = ""
    private var pausedByTouch = false
    /** 手指正按在某条胶囊上：这时新消息刷新会换掉整列，DOWN/UP 被拆成 CANCEL，点击就丢了 */
    private var touchActive = false
    private var pendingColumn: LinearLayout? = null
    private var pendingLayerLabel = ""
    /** 面板第一次出现的时间：新消息刷新可以重置计时，但不能无限往后拖 */
    private var shownAt = 0L
    /** 所有还挂在 WindowManager 上的窗口：即使某次 remove 失败也能在下一次 hide 时清干净 */
    private val liveWindows = ArrayList<Pair<View, WindowManager.LayoutParams>>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    fun isShowing(): Boolean = root != null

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
        sharedTimer = true
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        autoHideRunnable = null
    }

    /** 和播放胶囊同一个宽度口径：屏幕宽 × widthPercent，封顶 320dp */
    private fun capsuleWidth(): Int {
        val percent = IslandPrefs.load(context).widthPercent.coerceIn(60, 100)
        val w = (context.resources.displayMetrics.widthPixels * (percent / 100f)).toInt()
        return w.coerceAtMost(dp(320))
    }

    private fun panelY(): Int {
        val snap = IslandPrefs.load(context)
        // 不再写死 68/64：大胶囊面板（音乐/消息/音乐+消息）把实测高度写进 DockBus，
        // 小胶囊面板永远贴在它底边下 8dp；大胶囊以后加第三行也不用改这里。
        val appBig = BigCapsulePanelHost.peek()?.visibleHeightDp() ?: 0
        val big = maxOf(DockBus.bigPanelHeightDp, appBig)
        val offset = if (big > 0) big + 8 else 0
        // 横屏时贴状态栏顶边（竖屏的 y 微调没有参照物）
        // 再加实况占位：状态栏那条实况胶囊不吃 window inset，只能自己让
        return dp(IslandLayout.yDp(context, snap.yDp) + offset) + LiveReserve.px(context)
    }

    /** 面板窗口底边的屏幕坐标：新消息胶囊要排在它下面，不能盖住 */
    fun bottomPx(): Int? {
        val p = params ?: return null
        val h = maxOf(root?.height ?: 0, root?.measuredHeight ?: 0)
        return p.y + h
    }

    /** 播放胶囊出现/消失时重新定位：它在上面就让位，它没了就顶上去 */
    fun reposition() = reposition(animated = false)

    /** 实况胶囊出现/消失：小胶囊面板整列跟着让位/回位 */
    private val reserveHook: () -> Unit = { reposition(animated = true) }

    /**
     * 让位/回位。面板已展开时新消息的顺序是「小胶囊下移 → 大胶囊入场 → 小胶囊新增」：
     * 大胶囊窗口先停在屏外，等这里的下移动画结束再通过 onEnd 放行。
     */
    fun reposition(animated: Boolean, onEnd: (() -> Unit)? = null) {
        val c = root ?: return
        val p = params ?: return
        val target = panelY()
        // groupDragActive：大胶囊正被手拖，面板这时不能被让位动画抢走 p.y
        if (groupDragActive) return
        if (!animated || !CapsuleAnimator.ENABLED || hiding || touchActive || p.y == target) {
            panelAnimator?.cancel()
            panelAnimator = null
            p.y = target
            runCatching { wm.updateViewLayout(c, p) }
            onEnd?.invoke()
            return
        }
        panelAnimator?.cancel()
        panelAnimator = CapsuleAnimator.shiftY(
            view = c,
            p = p,
            fromY = p.y,
            toY = target,
            onFrame = { runCatching { wm.updateViewLayout(c, p) } },
            onEnd = {
                panelAnimator = null
                onEnd?.invoke()
            }
        )
        panelAnimator?.start()
    }

    // ---------------------------------------------------------------- 三层内容

    /** 第一层：按应用（应用名 + 联系人个数 + 最后一条内容） */
    fun showApps(
        groups: List<IslandInbox.AppGroupInfo>,
        onPick: (IslandInbox.AppGroupInfo) -> Unit,
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit = {}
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
            updateAppRowsInPlace(ordered, onPick, onSwipeDelete)
            return
        }
        val col = column()
        for (group in ordered) col.addView(appRowView(col, group, onPick, onSwipeDelete))
        appRowKeys = ordered.map { "${it.pkg}|${it.user}" }.toMutableList()
        columnLayer = "应用层"
        present(col)
        refreshSharedTimer()
    }

    /** 应用层原地刷新：按 key 复用旧行，只有新出现的应用才新建（并在尾部播一次新增动画） */
    private fun updateAppRowsInPlace(
        ordered: List<IslandInbox.AppGroupInfo>,
        onPick: (IslandInbox.AppGroupInfo) -> Unit,
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit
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
            attachPillGestures(col, row, onTap = { onPick(group) }, onSwipeDelete = { onSwipeDelete(group); true })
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
        root?.let { r -> params?.let { runCatching { wm.updateViewLayout(r, it) } } }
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
                    root?.let { r -> params?.let { runCatching { wm.updateViewLayout(r, it) } } }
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
        onSwipeDelete: (IslandInbox.AppGroupInfo) -> Unit
    ): LinearLayout {
        val row = pill(KIND_APP, darker = group.contacts <= 1)
        fillAppRow(row, group)
        attachPillGestures(col, row, onTap = { onPick(group) }, onSwipeDelete = { onSwipeDelete(group); true })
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
        row.background = pillBackground(KIND_APP, darker = single)
        val icon = iconView(group.pkg).apply { layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)) }
        row.addView(icon)
        val texts = textColumn()
        texts.addView(titleText(appLabel(group.pkg) + if (group.user != 0) " · 分身" else "", bold = true))
        texts.addView(subText(group.lastText))
        row.addView(texts)
        // 数字是「展开后有几个联系人胶囊」，不是消息条数
        val count = countText("×${group.contacts.coerceAtLeast(1)}")
        val chev = chevronText()
        count.visibility = if (single) View.GONE else View.VISIBLE
        chev.visibility = if (single) View.GONE else View.VISIBLE
        row.addView(count)
        row.addView(chev)
    }

    /** 第二层：某个应用下的联系人胶囊（姓名 + 条数 + 最后一条内容） */
    fun showContacts(
        pkg: String,
        user: Int = 0,
        conversations: List<IslandInbox.IslandConversation>,
        onPick: (IslandInbox.IslandConversation) -> Unit,
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit = {}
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
            updateContactRowsInPlace(pkg, user, ordered, onPick, onSwipeDelete)
            return
        }
        val col = column()
        for (conv in ordered) col.addView(contactRowView(col, pkg, user, conv, onPick, onSwipeDelete))
        contactRowKeys = ordered.map { "${it.pkg}|${it.user}|${it.contact}" }.toMutableList()
        columnLayer = "联系人层"
        present(col)
        refreshSharedTimer()
    }

    private fun updateContactRowsInPlace(
        pkg: String,
        user: Int,
        ordered: List<IslandInbox.IslandConversation>,
        onPick: (IslandInbox.IslandConversation) -> Unit,
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit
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
            attachPillGestures(col, row, onTap = { hide(); onPick(conv) }, onSwipeDelete = { onSwipeDelete(conv); true })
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
        onSwipeDelete: (IslandInbox.IslandConversation) -> Unit
    ): LinearLayout {
        val row = pill(KIND_CONTACT)
        fillContactRow(row, pkg, user, conv)
        attachPillGestures(col, row, onTap = { hide(); onPick(conv) }, onSwipeDelete = { onSwipeDelete(conv); true })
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
        row.background = pillBackground(KIND_CONTACT)
        row.addView(avatarView(name, conv))
        val texts = textColumn()
        texts.addView(titleText(name, bold = false))
        // 联系人行的数字是消息条数（和应用行的「联系人个数」不是一个口径）
        texts.addView(subText(timeText(conv.last.time) + "  " +
            (conv.last.text.takeIf { it.isNotBlank() } ?: conv.last.title)))
        row.addView(texts)
        row.addView(countText("×${conv.count.coerceAtLeast(1)}"))
    }

    /** 原地刷新后：窗口按新行数重排；只有本次新加的行才走「新增」动画 */
    private fun afterInPlaceChange(addedRow: View?) {
        root?.let { r -> params?.let { p -> runCatching { wm.updateViewLayout(r, p) } } }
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
            background = pillBackground(KIND_APP)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(CAPSULE_H)
            ).apply { bottomMargin = dp(GAP) }
            isClickable = true
            setOnClickListener { hide(); onClearAll() }
        }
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

    private fun pillBackground(kind: Int, darker: Boolean = false): GradientDrawable = GradientDrawable().apply {
        val base = if (kind == KIND_APP) (if (darker) APP_BG_DARK else APP_BG) else CONTACT_BG
        setColor(Color.parseColor(base))
        cornerRadius = dp(CAPSULE_H / 2).toFloat()
        setStroke(dp(1), Color.parseColor(if (kind == KIND_APP) APP_STROKE else CONTACT_STROKE))
    }

    private fun pill(kind: Int, darker: Boolean = false): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(14), 0)
        background = pillBackground(kind, darker)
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
        textSize = 12.5f
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun subText(value: String): TextView = TextView(context).apply {
        text = value
        setTextColor(Color.parseColor("#99FFFFFF"))
        textSize = 10.5f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun countText(value: String): TextView = TextView(context).apply {
        text = value
        setTextColor(Color.parseColor("#99FFFFFF"))
        textSize = 11f
        setPadding(dp(4), 0, dp(4), 0)
    }

    private fun chevronText(): TextView = TextView(context).apply {
        text = "›"
        setTextColor(Color.parseColor("#B35AC8FA"))
        textSize = 14f
        setPadding(dp(4), 0, 0, 0)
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
            textSize = 12.5f
            if (boldTitle) setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(context).apply {
            text = subtitle
            setTextColor(Color.parseColor("#99FFFFFF"))
            textSize = 10.5f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val count = TextView(context).apply {
            text = right
            setTextColor(Color.parseColor("#99FFFFFF"))
            textSize = 11f
            setPadding(dp(4), 0, dp(4), 0)
        }
        return texts to count
    }

    // ---------------------------------------------------------------- 窗口

    /** 面板已经在显示：只换内容，不重建窗口（否则一帧内两窗并存会叠在一起） */
    private fun present(newColumn: LinearLayout) {
        if (touchActive) {
            pendingColumn = newColumn
            pendingLayerLabel = layerLabel
            IslandTapDiag.recordEvent(
                context, "DEFER", "小胶囊面板", "InboxPanelView",
                "手指按住胶囊，暂不换列 层=$layerLabel 行=${newColumn.childCount}"
            )
            return
        }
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
        params?.let { runCatching { wm.updateViewLayout(r, it) } }

        if (!CapsuleAnimator.ENABLED) {
            // 动画关闭：新列直接可见，旧列直接摘掉，不留交叉淡变
            runCatching { r.removeView(c) }
            newColumn.alpha = 1f
            contentAnimator = null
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
        cancelHideAnimation()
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
            if (systemWindow) 2041 else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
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

        val ok = runCatching { wm.addView(container, p) }.isSuccess
        if (!ok) return
        liveWindows.add(container to p)
        root = container
        LiveReserve.observe(reserveHook)
        ConfigWatch.observe(context, reserveHook)
        DockBus.smallPanelShowing = true
        sharedTimer = sharedBefore
        IslandTouchRegion.attach(container)
        column = newColumn
        params = p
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
            last.translationY = 0f
            return
        }
        // 新行从下方 54dp 补进来：窗口底边原本只到上一行，直接下移会被底边裁掉，
        // 先给列补 54dp 底边占位把手伸出去，跑完再收掉。
        val rise = dp(54)
        c.setPadding(c.paddingLeft, c.paddingTop, c.paddingRight, rise)
        root?.let { r -> params?.let { runCatching { wm.updateViewLayout(r, it) } } }
        last.alpha = 0f
        last.translationY = rise.toFloat()
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = android.view.animation.DecelerateInterpolator(1.4f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                last.alpha = when {
                    f < 0.18f -> 0.15f * (f / 0.18f)
                    else -> 0.15f + 0.85f * ((f - 0.18f) / 0.82f)
                }.coerceIn(0f, 1f)
                last.translationY = rise * (1f - f)
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    last.alpha = 1f
                    last.translationY = 0f
                    c.setPadding(c.paddingLeft, c.paddingTop, c.paddingRight, 0)
                    root?.let { r -> params?.let { runCatching { wm.updateViewLayout(r, it) } } }
                }
            })
            start()
        }
    }

    /** 面板换层（应用层→联系人层/新消息刷新）后，把 action 重新挂回共享计时 */
    private fun refreshSharedTimer() {        if (!sharedTimer || !isShowing()) return
        CapsuleCountdown.showPanel(
            this,
            { hide("计时") },
            IslandPrefs.load(context).mediaCollapseMs
        )
    }

    private fun resetAutoHide() {
        // B：整组已经由 CapsuleCountdown 管，面板不再自己排 5 秒
        if (sharedTimer) {
            autoHideRunnable?.let { handler.removeCallbacks(it) }
            autoHideRunnable = null
            return
        }
        if (shownAt == 0L) shownAt = android.os.SystemClock.uptimeMillis()
        autoHideRunnable?.let { handler.removeCallbacks(it) }
        // 导航这种每秒刷一条的，不能每来一条就重新数 5 秒，否则面板永远不收
        val elapsed = android.os.SystemClock.uptimeMillis() - shownAt
        val delay = (5000L - elapsed).coerceIn(1200L, 5000L)
        autoHideRunnable = Runnable { hide("5秒自动") }
        handler.postDelayed(autoHideRunnable!!, delay)
    }

    fun hide(reason: String = "手动") = hide(animate = true, reason = reason)

    /**
     * 收起口径：所有小胶囊从上到下依次右出（上面有大胶囊时晚 70ms 起跑），
     * 全部出完再摘窗。手动切换内容（attach）用 animate=false，避免切一层也闪一下。
     */
    fun hide(animate: Boolean, reason: String = if (animate) "手动" else "换层") {
        if (hiding) return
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
        if (!animate || root == null) {
            hideNow()
            return
        }
        // 收起的口径：所有小胶囊从上到下依次右出，上面有大胶囊时它先走
        animateRowsOutToRight()
    }

    private fun cancelHideAnimation() {
        val anim = hideAnimator
        hideAnimator = null
        // 先清 hiding 再 cancel：ValueAnimator.cancel 也会回调 onAnimationEnd
        hiding = false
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
        runCatching { LiveReserve.unobserve(reserveHook) }
        runCatching { ConfigWatch.unobserve(reserveHook) }
        // 被 cancelHideAnimation() 取消的淡出不能顺手把面板摘掉
        if (!hiding) {
            hideAnimator = null
            return
        }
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
        root = null
        column = null
        columnLayer = ""
        appRowKeys.clear()
        contactRowKeys.clear()
        params = null
        shownAt = 0L
        sharedTimer = false
        DockBus.smallPanelShowing = false
        DockBus.panelGroupDrag = null
        DockBus.panelGroupRelease = null
        groupDragActive = false
        hiding = false
        pausedByTouch = false
        touchActive = false
        pendingColumn = null
        pendingLayerLabel = ""
        if (failed > 0) {
            IslandTapDiag.record(context, "面板收起 remove 失败=$failed")
        }
    }

    /** 面板展开：所有小胶囊从上到下依次左入；大胶囊在上面就先走，这里晚 90ms 起跑 */
    fun animateRowsInFromLeft() {
        val c = column ?: return
        val rows = (0 until c.childCount).map { c.getChildAt(it) }
        if (rows.isEmpty()) return
        groupAnimator?.cancel()
        groupAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            for (r in rows) {
                r.alpha = 1f
                r.translationX = 0f
            }
            return
        }
        // 固定晚 90ms 起跑：展开时大胶囊永远排第一，小胶囊列表跟在它后面；
        // 面板有可能是先于大胶囊建窗的，靠固定延时不靠建窗顺序。
        val lead = CapsuleSwipe.CASCADE_LEAD_MS
        // 起跑点 = 自身宽度再往外 16dp，和大胶囊 rowEnter 同一口径
        val fromX = -(capsuleWidth() + dp(CapsuleSwipe.ENTER_FROM_GAP_DP)).toFloat()
        groupAnimator = cascade(
            rows = rows,
            baseDelay = lead,
            rowMs = CapsuleSwipe.ENTER_MS,
            onRow = { row, f ->
                row.translationX = fromX * (1f - f)
                row.alpha = when {
                    f < 0.42f -> 0.12f * (f / 0.42f)
                    f < 0.78f -> 0.12f + 0.60f * ((f - 0.42f) / 0.36f)
                    else -> 0.72f + 0.28f * ((f - 0.78f) / 0.22f)
                }.coerceIn(0f, 1f)
            },
            onEnd = {
                for (r in rows) {
                    r.alpha = 1f
                    r.translationX = 0f
                }
                groupAnimator = null
            }
        )
        for (r in rows) {
            r.alpha = 0f
            r.translationX = fromX
        }
        groupAnimator?.start()
    }

    /**
     * 面板收起：所有小胶囊从上到下依次右出，全部出完再摘窗。
     * 上面还有大胶囊时晚 70ms 起跑，于是整组看起来是大胶囊领头的自上而下波。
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
        val base = if (DockBus.bigCapsuleAbove) CapsuleSwipe.CASCADE_STAGGER_MS else 0L
        // 一步挪到屏幕右边界之外，中途被窗口裁掉才像「飞出屏幕」
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        groupAnimator = cascade(
            rows = rows,
            baseDelay = base,
            rowMs = CapsuleSwipe.EXIT_MS,
            onRow = { row, f ->
                row.translationX = toX * f
                row.alpha = when {
                    f < 0.35f -> 1f - 0.30f * (f / 0.35f)
                    f < 0.72f -> 0.70f - 0.54f * ((f - 0.35f) / 0.37f)
                    else -> 0.16f * (1f - ((f - 0.72f) / 0.28f))
                }.coerceIn(0f, 1f)
            },
            onEnd = { hideNow() }
        )
        groupAnimator?.start()
    }

    /**
     * 一条时间轴驱动整列：每行错开 stagger，行内各自跑一条曲线。
     * 用一个 ValueAnimator 而不是 N 个，收起时可以整体 cancel，不会留下孤儿动画。
     */
    private fun cascade(
        rows: List<View>,
        baseDelay: Long,
        rowMs: Long,
        onRow: (View, Float) -> Unit,
        onEnd: () -> Unit
    ): android.animation.ValueAnimator {
        val stagger = CapsuleSwipe.CASCADE_STAGGER_MS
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
        onSwipeDelete: (() -> Boolean)? = null
    ) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        // 和播放胶囊共用同一个「上滑回缩 / 左右滑」开关
        val swipeEnabled = IslandPrefs.load(context).mediaSwipe
        var downX = 0f
        var downY = 0f
        var moved = false
        var horizontal = false
        var vertical = false
        pill.setOnTouchListener { v, event ->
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
                    panelDragStartY = p?.y ?: 0
                    // 和音乐岛一样：按住任意一条胶囊都暂停整组，松手从零重数
                    if (sharedTimer && root != null) {
                        CapsuleCountdown.touchDown()
                        pausedByTouch = true
                        // 宿主那边的消息胶囊也暂停，别只停 App 这一组
                        IslandBridge.capsuleTimer(
                            context,
                            IslandBridge.CAPSULE_EVENT_DOWN,
                            IslandPrefs.load(context).mediaCollapseMs,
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
                        if (swipeEnabled) {
                            horizontal = abs(dx) > abs(dy)
                            vertical = !horizontal
                        }
                    }
                    if (moved && horizontal) {
                        // 跟手：位置跟随手指，透明度按 160dp 参照最多淡一半（大小胶囊同一口径）
                        v.translationX = dx
                        v.alpha = 1f -
                            (abs(dx) / dp(CapsuleSwipe.H_FOLLOW_FADE_DP)).coerceIn(0f, 1f) * 0.5f
                    } else if (moved && vertical && p != null && r != null) {
                        // 下划加阻尼，上划完整跟手；淡出比例和位移一起走，和大胶囊一致
                        val eff = if (dy > 0f) dy * 0.7f else dy
                        p.y = (panelDragStartY + eff).toInt()
                        val up = if (dy < 0f) dy else 0f
                        r.alpha = 1f - (-up / dp(VERTICAL_FADE_DP).toFloat()).coerceIn(0f, 1f) * 0.9f
                        runCatching { wm.updateViewLayout(r, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    touchActive = false
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "小胶囊面板", "InboxPanelView",
                        "UP cancel=$cancel moved=$moved 层=$layerLabel"
                    )
                    if (pausedByTouch) {
                        pausedByTouch = false
                        CapsuleCountdown.touchUp()
                        val d = IslandPrefs.load(context).mediaCollapseMs
                        IslandBridge.capsuleTimer(
                            context,
                            IslandBridge.CAPSULE_EVENT_UP,
                            d,
                            true,
                            CapsuleCountdown.deadlineFor(d)
                        )
                    }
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
                            // 先让这一行飞出去，动画结束再删数据。
                            // 以前是先删数据再飞：删数据会触发整列收起/刷新，刚划走的行被复位，
                            // 观感就是「松手先弹回去一下，再飞出去」。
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
                        if (!cancel && -dy >= need) fadePanelUp { hide() } else springPanelBack()
                    } else {
                        v.translationX = 0f
                        v.alpha = 1f
                    }
                    if (root != null) resetAutoHide()
                    applyPendingColumn()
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
        panelAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED) {
            p.y = targetY
            r.alpha = 1f
            runCatching { wm.updateViewLayout(r, p) }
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
                runCatching { wm.updateViewLayout(r, p) }
            }
            start()
        }
    }

    /** 大胶囊整组拖动：面板跟同一偏移平移；自己正按着行时不介入 */
    fun applyGroupDrag(offsetPx: Int) {
        val r = root ?: return
        val p = params ?: return
        if (touchActive || hiding) return
        if (!groupDragActive) {
            groupDragActive = true
            groupDragStartY = p.y
            // 正在走让位动画时被手按住：停掉，否则两条动画抢 p.y
            panelAnimator?.cancel()
            panelAnimator = null
        }
        p.y = groupDragStartY + offsetPx
        runCatching { wm.updateViewLayout(r, p) }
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
        val target = panelY()
        val p = params
        if (p != null && abs(target - groupDragStartY) > dp(2)) {
            // 布局已经变了：按新的让位目标走，不要在旧位置停一下
            reposition(animated = true)
        } else {
            springPanelBackTo(groupDragStartY)
        }
    }

    /** 过阈值：从当前位置再往上浮 28dp 并淡出，结束后收起面板 */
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
            runCatching { wm.updateViewLayout(r, p) }
            onEnd()
            return
        }
        panelAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                r.alpha = fromAlpha * (1f - f)
                p.y = (fromY - rise * f).toInt()
                runCatching { wm.updateViewLayout(r, p) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onEnd() }
            })
            start()
        }
    }

    /** 横滑没到临界点：回弹到原位并补回透明度（和大胶囊同一条 220ms Overshoot） */
    private fun swipeBackPill(pill: View) {
        if (!CapsuleAnimator.ENABLED) {
            pill.translationX = 0f
            pill.alpha = 1f
            return
        }
        CapsuleAnimator.rowSwipeBack(pill).start()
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
