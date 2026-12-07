package com.example.dynamicislandxposed

import android.content.Context
import android.view.View

/**
 * 宿主进程里的小胶囊面板。
 *
 * 为什么非要搬进 SystemUI：`SurfaceControl.Transaction#setBlurRegions` 决定了一扇窗能不能
 * 「一行糊一枚胶囊」。App 进程被隐藏 API 拦死（`Transaction blur 方法：无`），
 * 而注入进 SystemUI 的这份代码能看见并调用它 —— 诊断里那行
 * `Transaction blur 方法：[setBackgroundBlurRadius, setBlurRegions, ...]` 就是宿主读出来的。
 *
 * 数据不共享：面板要显示的列表由 App 端序列化后推过来（宿主的 IslandInbox 只是落盘旧快照，
 * 不能当数据源）。行点击/滑动删除也只回传事件，真正的跳转、删队列、改角标仍由 App 执行，
 * 执行完再推一份新数据过来。这样宿主只负责「画 + 糊 + 手势」，不会和 App 抢权威。
 */
internal object HostInboxPanel {

    private var panel: InboxPanelView? = null
    private var ctxRef: Context? = null

    /** 当前层与作用域，回传事件时一起带上，App 不必自己再猜 */
    @Volatile
    private var layer = 0
    @Volatile
    private var scopePkg = ""
    @Volatile
    private var scopeUser = 0

    fun isShowing(): Boolean = panel?.isShowing() == true

    private fun obtain(context: Context): InboxPanelView {
        val app = context.applicationContext ?: context
        ctxRef = app
        panel?.let { return it }
        val created = InboxPanelView(app, systemWindow = true)
        panel = created
        return created
    }

    /** 宿主里跑的那份要单独告诉面板：区域模糊走 SurfaceControl，不走窗 background */
    private fun blurRegionsEnabled(context: Context): Boolean =
        GlassStyle.enabled(context) && GlassStyle.rowRegions(context)

    /**
     * 按 App 推来的行数据渲染。
     * @param rows 每行一段，字段用 \u0001 分隔（见 [encodeAppRow]/[encodeContactRow]）
     */
    fun show(
        context: Context,
        layerIn: Int,
        pkg: String,
        user: Int,
        rows: List<String>,
        yPx: Int = -1,
        widthPx: Int = -1,
        leadMs: Long = 0L
    ) {
        val p = obtain(context)
        // 入场起点由 App 的 EntryQueue 算好带过来；宿主这份 EntryQueue 永远没起跑，不能自己算
        p.setHostEntryLead(leadMs)
        // 宿主面板不自己数 5 秒：时间统一归 App 的 CapsuleCountdown，
        // 宿主只把 DOWN/UP 传过去。撤回胶囊本身仍由 showUndo 走独立本地计时。
        p.bindSharedTimer()
        p.refreshRowRegionFlag()
        // 退场时区域跟着每一行飞出去，不能在开头 clear：那会出现「胶囊还在飞、
        // 背后的磨砂先消失」的闪断。窗摘掉时 SurfaceControl 一起销毁；只有没开
        // 逐行区域的旧路径才需要在这里清一次。
        p.onExitStart = {
            if (!p.rowRegionsFollowing()) runCatching { RowBlurRegions.clearOn(p.contentRoot()) }
        }
        appCtx = context.applicationContext ?: context
        if (yPx > 0) fallbackY = yPx
        // App 的 y 是按「整块大胶囊（含拆窗消息行）」算好的，必须优先信。
        // 宿主自己的 visibleBottomPx 只看主窗，拆窗消息行不在里面；以前优先取它，
        // 就会把面板顶到拆窗消息行上，正好是「小胶囊压住黑色大胶囊」。
        val appY = if (yPx > 0) yPx else resolveY(context)
        p.setHostGeometry(appY.takeIf { it > 0 } ?: yPx, widthPx)
        layer = layerIn
        scopePkg = pkg
        scopeUser = user

        fun bindApps(list: List<IslandInbox.AppGroupInfo>) {
            if (list.isEmpty()) {
                hide("空列表")
                return
            }
            p.showApps(
                groups = list,
                onPick = { group -> emit(context, "tap_app", "${group.pkg}\u0001${group.user}") },
                onSwipeDelete = { group ->
                    emit(context, "del_app", "${group.pkg}\u0001${group.user}")
                    // 本地先摘再重排：等 App 回推会慢一拍，中间的空白位用户看得到
                    bindApps(list.filterNot { it.pkg == group.pkg && it.user == group.user })
                },
                onClearAll = { emit(context, "clear", "") }
            )
        }

        fun bindContacts(list: List<IslandInbox.IslandConversation>) {
            if (list.isEmpty()) {
                hide("空列表")
                return
            }
            p.showContacts(
                pkg = pkg,
                user = user,
                conversations = list,
                onPick = { conv -> emit(context, "tap_contact", "${conv.pkg}\u0001${conv.user}\u0001${conv.contact}") },
                onSwipeDelete = { conv ->
                    emit(context, "del_contact", "${conv.pkg}\u0001${conv.user}\u0001${conv.contact}")
                    bindContacts(list.filterNot { it.contact == conv.contact })
                },
                onClearAll = { emit(context, "clear", "") }
            )
        }

        if (layerIn == 1) {
            bindApps(rows.mapNotNull { decodeAppRow(it) })
        } else {
            bindContacts(rows.mapNotNull { decodeContactRow(it, pkg, user) })
        }
        // 行是异步量出来的：布局落定后再把「逐行模糊区域」下发到 SurfaceControl
        if (blurRegionsEnabled(context)) {
            p.postAfterLayout { pushRowRegions(context, p) }
        }
        IslandBridge.panelAck(context, true)
    }

    /**
     * 逐行区域下发。
     *
     * 这里必须"宁可多刷"：行在入场动画里会横移，原地刷新时还会上下补位，
     * 只在下发那一帧量一次，区域就会停在旧位置 —— 表现出来就是屏幕上方多出一块
     * 没有内容、只有模糊的"空玻璃板"。所以先清空、再连刷几帧，让区域始终贴着行。
     */
    private fun pushRowRegions(context: Context, p: InboxPanelView) {
        if (!p.isShowing()) return
        val rows = p.rowViews()
        if (rows.isEmpty()) return
        // 不要先 clear：setBlurRegions 是整体替换，clear 再 apply 会闪一帧空玻璃。
        // 旧位置由这一轮的新区域直接覆盖；没有行时由面板的 pre-draw 统一 clear。
        val r = RowBlurRegions.applyOn(
            p.contentRoot(), rows,
            RowBlurRegions.PANEL_RADIUS_SCALE, RowBlurRegions.PANEL_RADIUS_MAX_DP
        )
        // 宿主进程的日志/prefs App 读不到：把结果广播回去落盘，诊断页直接看
        IslandBridge.hostBlurProbe(context, "逐行区域（${rows.size} 行）：$r ｜ 面板${p.realBlurState()}")

        // 入场动画 190~280ms、补位动画 190ms，加上「面板开着时又来了新消息」会在
        // 480ms 之后才多出一行：校准窗口拉到 3 秒，行数/位置一变就补下发。
        // 只按结果去重，不按固定帧数，避免第 5 行永远漏一块。
        var lastResult = r
        for (tick in 0 until 25) {
            p.postDelayed({
                if (!p.isShowing() || p.rowsMoving()) return@postDelayed
                val now = p.rowViews()
                if (now.isEmpty()) return@postDelayed
                val again = RowBlurRegions.applyOn(p.contentRoot(), now, RowBlurRegions.PANEL_RADIUS_SCALE, RowBlurRegions.PANEL_RADIUS_MAX_DP)
                if (again != lastResult) {
                    lastResult = again
                    IslandBridge.hostBlurProbe(context, "逐行区域(补${120 + tick * 120}ms)：$again ｜ 面板${p.realBlurState()}")
                }
            }, 120L + tick * 120L)
        }
        // 布局再变（行增删/补位）也跟着重下发
        p.watchRowLayout {
            if (!p.isShowing() || p.rowsMoving()) return@watchRowLayout
            val now = p.rowViews()
            if (now.isNotEmpty()) RowBlurRegions.applyOn(p.contentRoot(), now, RowBlurRegions.PANEL_RADIUS_SCALE, RowBlurRegions.PANEL_RADIUS_MAX_DP)
        }
    }

    fun refresh(context: Context, rows: List<String>) = show(context, layer, scopePkg, scopeUser, rows)

    /** 大胶囊拆窗/让位后只挪面板位置：区域坐标是窗内坐标，窗一动区域自动跟着动 */
    private var fallbackY = -1
    private var appCtx: Context? = null

    /** 宿主里大胶囊的真实底边才是准的：App 进程看不到宿主窗，DockBus 常年是 0 */
    private fun resolveY(context: Context): Int {
        val bottom = runCatching { BigCapsulePanelHost.peek()?.visibleBottomPx() ?: 0 }.getOrDefault(0)
        if (bottom > 0) {
            val d = context.resources.displayMetrics.density
            return bottom + (8 * d).toInt()
        }
        return fallbackY
    }

    fun updateGeometry(yPx: Int, widthPx: Int) {
        if (yPx > 0) fallbackY = yPx
        val p = panel ?: return
        // App 每次都用 DockBus.bigPanelBottomPx（含拆窗行）重算并下发；
        // 只要它给了有效 y，就必须以它为准，否则面板会一直停在主窗底边。
        val y = if (yPx > 0) yPx else resolveY(appCtx ?: return)
        if (y > 0) p.setHostGeometry(y, widthPx)
        p.applyHostGeometry()
    }
    fun hide(reason: String = "宿主收起") {
        runCatching { panel?.hide(reason) }
    }

    private fun emit(context: Context, event: String, key: String) {
        IslandBridge.panelEvent(context, event, key, layer, scopePkg, scopeUser)
    }

    // ---------------------------------------------------------------- 行编解码

    fun encodeAppRow(
        pkg: String,
        user: Int,
        contacts: Int,
        count: Int,
        lastText: String,
        lastTime: Long
    ): String = listOf(
        pkg, user.toString(), contacts.toString(), count.toString(), lastText, lastTime.toString()
    ).joinToString("\u0001")

    fun encodeContactRow(
        contact: String,
        count: Int,
        lastText: String,
        lastTime: Long
    ): String = listOf(contact, count.toString(), lastText, lastTime.toString()).joinToString("\u0001")

    private fun decodeAppRow(raw: String): IslandInbox.AppGroupInfo? {
        val f = raw.split("\u0001")
        if (f.size < 6) return null
        return IslandInbox.AppGroupInfo(
            pkg = f[0],
            count = f[3].toIntOrNull() ?: 0,
            lastText = f[4],
            lastTitle = "",
            lastTime = f[5].toLongOrNull() ?: 0L,
            user = f[1].toIntOrNull() ?: 0,
            contacts = f[2].toIntOrNull() ?: 1
        )
    }

    private fun decodeContactRow(
        raw: String,
        pkg: String,
        user: Int
    ): IslandInbox.IslandConversation? {
        val f = raw.split("\u0001")
        if (f.size < 4) return null
        val msg = IslandMessage(
            pkg = pkg,
            title = f[0],
            text = f[2],
            time = f[3].toLongOrNull() ?: System.currentTimeMillis(),
            user = user
        )
        return IslandInbox.IslandConversation(
            pkg = pkg,
            contact = f[0],
            messages = listOf(msg),
            user = user
        )
    }
}
