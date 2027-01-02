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

    /** 手指是不是正按在这块小面板上（拖动/按住期间整组不许到点收） */
    fun isTouching(): Boolean = panel?.isPausedByTouch() == true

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
            if (!p.rowRegionsFollowing()) runCatching { RowBlurRegions.clearOn(p.contentRoot(), "宿主未接管退场") }
        }
        appCtx = context.applicationContext ?: context
        if (yPx > 0) fallbackY = yPx
        // 宿主几何接管：宿主大胶囊就在本进程，直接读它的真实底边/宽度；
        // App 传来的 yPx 只作为「宿主还没建窗/正在花态」时的兜底，不再反客为主。
        val hostBottom = hostCapsuleBottom()
        val hostWidth = IslandSystemUiHost.capsuleWidthPx()
        val hostY = if (hostBottom > 0) hostBottom + dp(context, 8) else -1
        val appY = when {
            hostY > 0 -> hostY
            yPx > 0 -> yPx
            else -> resolveY(context)
        }
        p.setHostGeometry(appY.takeIf { it > 0 } ?: yPx, if (hostWidth > 0) hostWidth else widthPx)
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
                onPick = { group ->
                    // 不等 App 回话：点下去这一列立刻退。App 收到后要么开聊天、要么换层，
                    // 但「点完没反应」这半秒（宿主→App 的广播被系统延后）不能留给用户看。
                    runCatching { p.beginRowTapExit() }
                    emit(context, "tap_app", "${group.pkg}\u0001${group.user}")
                },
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
        p.postAfterLayout { publishCarrier(p, true) }
        // 回执不在里面发：由宿主接收处统一发，顺带带上「排队 / 建面板」两段耗时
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
            RowBlurRegions.PANEL_RADIUS_SCALE, RowBlurRegions.PANEL_RADIUS_MAX_DP,
            traceTag = "push",
            reason = "宿主推数据",
            bigCapsule = false
        )
        p.setSystemRegionBlur(r.startsWith("已下发"))
        // 宿主进程的日志/prefs App 读不到：把结果广播回去落盘，诊断页直接看
        IslandBridge.hostBlurProbe(context, "逐行区域（${rows.size} 行）：$r ｜ 面板${p.realBlurState()}")

        // 入场动画 190~280ms、补位动画 190ms，加上「面板开着时又来了新消息」会在
        // 480ms 之后才多出一行：校准窗口拉到 3 秒，行数/位置一变就补下发。
        // 只按结果去重，不按固定帧数，避免第 5 行永远漏一块。
        var lastResult = r
        for (tick in 0 until 25) {
            p.postDelayed({
                if (!p.isShowing()) return@postDelayed
                if (p.rowsMoving()) {
                    RowBlurRegions.recordEvent("skip", "retry t=$tick ms=${120 + tick * 120} rowsMoving")
                    return@postDelayed
                }
                val now = p.rowViews()
                if (now.isEmpty()) {
                    RowBlurRegions.recordEvent("skip", "retry t=$tick ms=${120 + tick * 120} empty")
                    return@postDelayed
                }
                val again = RowBlurRegions.applyOn(
                    p.contentRoot(), now,
                    RowBlurRegions.PANEL_RADIUS_SCALE, RowBlurRegions.PANEL_RADIUS_MAX_DP,
                    traceTag = "retry",
                    reason = "宿主补刷",
                    bigCapsule = false
                )
                p.setSystemRegionBlur(again.startsWith("已下发"))
                if (again != lastResult) {
                    lastResult = again
                    IslandBridge.hostBlurProbe(context, "逐行区域(补${120 + tick * 120}ms)：$again ｜ 面板${p.realBlurState()}")
                }
            }, 120L + tick * 120L)
        }
        // dev-1353：每次新数据推送后安排稳定期只读心跳；不改下发时序。
        p.scheduleBlurHeartbeat("push${rows.size}")
        // 布局再变（行增删/补位）也跟着重下发
        var lastLayoutRes = ""
        p.watchRowLayout {
            if (!p.isShowing()) return@watchRowLayout
            if (p.rowsMoving()) {
                RowBlurRegions.recordEvent("skip", "layout rowsMoving")
                return@watchRowLayout
            }
            val now = p.rowViews()
            if (now.isNotEmpty()) {
                val res = RowBlurRegions.applyOn(
                    p.contentRoot(), now,
                    RowBlurRegions.PANEL_RADIUS_SCALE, RowBlurRegions.PANEL_RADIUS_MAX_DP,
                    traceTag = "layout",
                    reason = "宿主布局变",
                    bigCapsule = false
                )
                p.setSystemRegionBlur(res.startsWith("已下发"))
                if (res != lastLayoutRes) {
                    lastLayoutRes = res
                    runCatching {
                        IslandBridge.hostBlurProbe(context, "逐行区域(layout落定)：$res ｜ 面板${p.realBlurState()}")
                    }
                }
            }
        }
    }

    fun refresh(context: Context, rows: List<String>) = show(context, layer, scopePkg, scopeUser, rows)

    /** 大胶囊拆窗/让位后只挪面板位置：区域坐标是窗内坐标，窗一动区域自动跟着动 */
    private var fallbackY = -1
    private var appCtx: Context? = null

    /** 宿主里大胶囊的真实底边才是准的：App 进程看不到宿主窗，DockBus 常年是 0 */
    private fun resolveY(context: Context): Int {
        val hostBottom = hostCapsuleBottom()
        if (hostBottom > 0) return hostBottom + dp(context, 8)
        // App 大面板（单条消息现在也画在这里）通过 CarrierState 上报真实底边。
        val appBottom = CarrierState.appBigBottom()
        if (appBottom > 0) return appBottom + dp(context, 8)
        val bottom = runCatching { BigCapsulePanelHost.peek()?.visibleBottomPx() ?: 0 }.getOrDefault(0)
        if (bottom > 0) {
            val d = context.resources.displayMetrics.density
            return bottom + (8 * d).toInt()
        }
        return fallbackY
    }

    /** 最近一次 App 推来的几何目标与时间：宿主大胶囊收起后优先认它，缺失时退回配置基位 */
    private var lastGeomY = -1
    private var lastGeomAt = 0L

    fun updateGeometry(yPx: Int, widthPx: Int) {
        if (yPx > 0) {
            fallbackY = yPx
            lastGeomY = yPx
            lastGeomAt = android.os.SystemClock.uptimeMillis()
        }
        val p = panel ?: return
        // 面板已经在收起动画里：迟到的 panelGeom / 宿主胶囊让位不能再把它报成“在屏”，
        // 否则日志会出现 54.548 收起、54.806 又“在屏”，屏上也会多一帧透明残影。
        if (p.isHiding() || !p.isShowing()) return
        val hostBottom = hostCapsuleBottom()
        val appBottom = CarrierState.appBigBottom()
        val hostWidth = IslandSystemUiHost.capsuleWidthPx()
        val appWidth = CarrierState.appBigWidth()
        val y = when {
            hostBottom > 0 -> hostBottom + dp(appCtx ?: return, 8)
            appBottom > 0 -> appBottom + dp(appCtx ?: return, 8)
            yPx > 0 -> yPx
            else -> resolveY(appCtx ?: return)
        }
        val w = when {
            hostWidth > 0 -> hostWidth
            appWidth > 0 -> appWidth
            else -> widthPx
        }
        if (y > 0) p.setHostGeometry(y, w)
        p.applyHostGeometry()
        publishCarrier(p, true)
    }

    /** 上一次跟过去的落点：同一落点不再重复推事件（拖动时会一帧一次，日志和 IPC 都受不了） */
    private var lastFollowY = -1
    private var lastFollowW = -1

    /**
     * 宿主大胶囊换位/换高后，面板按真实底边跟过去；没有宿主大胶囊时不动。
     * @return true = 面板确实在往下让位（宿主大胶囊的新行要等这段让位走完再左入）
     */
    fun followHostCapsule(): Boolean {
        val ctx = appCtx ?: return false
        val p = panel ?: return false
        // 已经在退场的小面板不再接受几何更新：
        // 18:40:37.293 小面板带着 3 行开始退（delay=180ms），同一时间大胶囊从 3 行收到 1 行。
        // 旧代码把新底边（406+8）塞给它，它一边淡出一边往上钻，
        // 正好穿过还在 934 底边的大胶囊——用户看到的就是「大小胶囊叠在一起」。
        if (p.isHiding() || !p.isShowing()) return false
        val hostBottom = hostCapsuleBottom()
        if (hostBottom < 0) return false
        val bottom = if (hostBottom > 0) hostBottom else CarrierState.appBigBottom()
        if (bottom <= 0) return false
        val hostWidth = IslandSystemUiHost.capsuleWidthPx()
        val width = when {
            hostWidth > 0 -> hostWidth
            hostBottom > 0 -> CarrierState.hostBigWidth()
            else -> CarrierState.appBigWidth()
        }
        val y = bottom + dp(ctx, 8)
        // 同一个落点（同一底边、同一宽度）不重复启动动画：否则 ackFirstFrame 的 publish
        // 会在让位动画中途把它 cancel 重跑，大胶囊按旧时长起跑又撞上还没让完的面板。
        if (y == lastFollowY && width == lastFollowW) return false
        val moved = p.hostYNow() != y
        p.setHostGeometry(y, width)
        p.applyHostGeometry()
        lastFollowY = y
        lastFollowW = width
        publishCarrier(p, true)
        // 诊断：小面板每次贴底都回传 App，拖大胶囊时看它有没有被带着走
        runCatching {
            IslandBridge.hostBigEvent(
                ctx, 0, "panel",
                "follow y=$y src=${if (hostBottom > 0) "宿主大胶囊" else "App"} dragging=${HostBigCapsule.isDragging()}"
            )
        }
        return moved
    }


    private fun hostCapsuleBottom(): Int {
        // 大胶囊正被竖向拖动（窗口跟手中）：它的底边此刻是手指位置，不是落位点。
        // 拿它贴边，小面板会跟着手指一起走、松手又留在错位上（21:07 截图）。
        // 拖动中：不认宿主行窗的瞬时位置，改用宿主最后一次落定的底边，
        // 这样松手时小面板有正确的回位目标，不会停在手指带到的位置
        if (HostBigCapsule.isDragging()) {
            val settled = CarrierState.hostBigBottom()
            return if (settled > 0) settled else -1
        }
        val live = runCatching { IslandSystemUiHost.capsuleBottomPx() }.getOrDefault(0)
        if (live > 0) return live
        // 大胶囊 400ms 内才收过：这多半是换手里的空拍（18:40:37.36 收起、37.417 又在屏），
        // 此刻它的记录已经清成 0x0，回落到旧记录会把小面板一路拽到状态栏底下，
        // 正好压进还在屏上的大胶囊里——「大小胶囊叠在一起」。
        // 这种一拍就让小面板原地不动，等真收干净（>400ms）再顶上。
        val sinceHide = android.os.SystemClock.uptimeMillis() -
            runCatching { HostBigCapsule.lastHiddenAt() }.getOrDefault(0L)
        if (sinceHide in 1..400) return -1
        // 宿主窗口没建起来时大胶囊可能在状态栏注入层；不要只认 window 态返回 0。
        return CarrierState.hostBigBottom()
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /**
     * 宿主大胶囊收起后的自主回位兜底（dev-1048）。
     *
     * 暂停即收时小面板可能刚好在退场 230ms 内新开，首帧按旧底边落到大胶囊下方；
     * 若 App 的 panelGeom 没跟上（或抢在 panelShow 之前），面板会一直停在旧位留一行空槽。
     * 宿主自己知道大胶囊已收，按 App 新鲜推来的几何目标或配置基位把面板挪上去。
     */
    fun rebaseAfterHostBigHidden(ctx: Context) {
        val p = panel ?: return
        if (!p.isShowing() || p.isHiding()) return
        if (HostBigCapsule.isShowing()) return
        if (CarrierState.appBigBottom() > 0) return
        // 400ms 内 hostCapsuleBottom() 返回 -1 是故意不跟手的换手保护；这里只看正值
        val hostBottom = hostCapsuleBottom()
        if (hostBottom > 0) return
        val cur = p.hostYNow()
        if (cur <= 0) return
        val hiddenAt = HostBigCapsule.lastHiddenAt()
        val fresh = if (lastGeomAt >= hiddenAt && lastGeomY > 0) lastGeomY else -1
        val base = IslandSystemUiHost.hostPanelBaseY(ctx)
        // 优先用 App 新鲜的、确实更靠上的落点（可能含实况让位）；
        // 若新鲜值仍等于旧位（App 还没清掉旧底边），退回配置基位。
        val target = when {
            fresh in 1 until cur -> fresh
            base in 1 until cur -> base
            else -> -1
        }
        if (target <= 0 || target == cur) return
        p.setHostGeometry(target, -1)
        // dev-1348 §19.519：窗口移完落定后再强制重贴一次逐行区域，并回传宿主诊断。
        p.applyHostGeometry(onEnd = {
            val res = runCatching { p.forceRowRegionsNow("宿主移窗后重贴", "rebase") }.getOrDefault("")
            runCatching {
                IslandBridge.hostBlurProbe(ctx, "逐行区域(rebase落定)：$res ｜ 面板${p.realBlurState()}")
            }
        })
        runCatching {
            IslandBridge.hostBigEvent(
                ctx, 0, "panel",
                "rebase y=$cur→$target src=${if (fresh in 1 until cur) "App" else "配置基位"} hiddenAt=$hiddenAt"
            )
        }
    }

    private fun publishCarrier(p: InboxPanelView, visible: Boolean) {
        val ctx = appCtx ?: return
        // 收起动画期间任何迟到的 publishCarrier(true) 都必须作废；
        // 唯一允许的“在屏”是 show() 完成后的那一次。
        if (visible && (p.isHiding() || !p.isShowing())) return
        val f = p.carrierFrame() ?: return
        CarrierState.publish(
            ctx, "HOST", "INJECT_PANEL", "HOST_PANEL",
            "宿主小面板", "layer=$layer", f, visible
        )
    }
    fun hide(reason: String = "宿主收起") {
        lastFollowY = -1
        lastFollowW = -1
        val was = panel?.isShowing() == true
        panel?.let { publishCarrier(it, false) }
        runCatching { panel?.hide(reason) }
        if (was) reportSelfHide(reason)
    }

    /** 大胶囊接管时要立即让位，不能留小面板在下面演 200ms 的右出。 */
    fun forceHide(reason: String = "宿主强制收起") {
        lastFollowY = -1
        lastFollowW = -1
        val was = panel?.isShowing() == true
        panel?.let { publishCarrier(it, false) }
        runCatching { panel?.forceHide(reason) }
        if (was) reportSelfHide(reason)
    }

    /**
     * 宿主自己把面板收掉时回告 App：App 那边整组计时里还挂着 hostPanelOwner 的 action，
     * 不摘掉的话下一次点花会沿用已经到点的旧 deadline，面板刚展开就被收。
     * 只回「清计时」这一条，不触发 App 再发 panelHide，避免两边回声。
     */
    private fun reportSelfHide(reason: String) {
        val c = ctxRef ?: return
        runCatching { emit(c, "panel_hide", reason.take(40)) }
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
