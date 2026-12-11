package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View

/**
 * 宿主大胶囊的数据快照。POC 阶段只由测试台合成，后续再接真实通知/音乐/通话/下载。
 */
internal data class HostBigSnapshot(
    val revision: Long,
    val visible: Boolean,
    val yPx: Int,
    val widthPx: Int,
    val rows: List<HostBigRowState>,
    val badge: Int = 0,
    val mediaDocked: Boolean = false,
    val mediaLive: Boolean = false,
    val deadlineUptimeMs: Long = 0L,
    /** true：这次收起由手势触发，宿主整扇窗原地淡出，不右出 */
    val exitFade: Boolean = false,
    /**
     * App 这一局的整窗入场起跑时刻（SystemClock.uptimeMillis）。
     * 宿主首次接画面时按"已经跑了多少毫秒"续上，避免 App 已经飞了 80ms、交接后又从屏外重飞一遍。
     */
    val enterAtUptimeMs: Long = 0L,
    /** 位置/尺寸调整页的示例：配置每变一格就立刻落到新位，不走 220ms 补位动画 */
    val adjust: Boolean = false
)

internal data class HostBigRowState(
    val key: String,
    val type: String,
    val pkg: String = "",
    val title: String = "",
    val subtitle: String = "",
    val trailing: String = "",
    val count: Int = 0,
    val icon: Bitmap? = null,
    val art: Bitmap? = null,
    val playing: Boolean = false,
    val canPrev: Boolean = false,
    val canNext: Boolean = false,
    val progress: Int = -1,
    val answered: Boolean = true,
    val speakerOn: Boolean = false,
    val startedAtUptime: Long = 0L,
    val status: String = "",
    val canAnswer: Boolean = false,
    val canEnd: Boolean = false,
    /**
     * 通话计时文字（"通话中 · 00:12"），由 App 的 callTimerText 算好带过来。
     * 宿主不再自己按 startedAtUptime 算秒：App 用 elapsedRealtime（含深睡），
     * 宿主用 uptimeMillis（不含），睡一觉就对不上。
     */
    val timerText: String = ""
) {
    fun toBundle(): Bundle = Bundle().apply {
        putString("key", key)
        putString("type", type)
        putString("pkg", pkg)
        putString("title", title)
        putString("subtitle", subtitle)
        putString("trailing", trailing)
        putInt("count", count)
        putParcelable("icon", icon)
        putParcelable("art", art)
        putBoolean("playing", playing)
        putBoolean("canPrev", canPrev)
        putBoolean("canNext", canNext)
        putInt("progress", progress)
        putBoolean("answered", answered)
        putBoolean("speakerOn", speakerOn)
        putLong("startedAtUptime", startedAtUptime)
        putString("status", status)
        putBoolean("canAnswer", canAnswer)
        putBoolean("canEnd", canEnd)
        putString("timerText", timerText)
    }

    companion object {
        fun fromBundle(b: Bundle): HostBigRowState = HostBigRowState(
            key = b.getString("key").orEmpty(),
            type = b.getString("type").orEmpty(),
            pkg = b.getString("pkg").orEmpty(),
            title = b.getString("title").orEmpty(),
            subtitle = b.getString("subtitle").orEmpty(),
            trailing = b.getString("trailing").orEmpty(),
            count = b.getInt("count", 0),
            icon = @Suppress("DEPRECATION") (b.getParcelable("icon") as? Bitmap),
            art = @Suppress("DEPRECATION") (b.getParcelable("art") as? Bitmap),
            playing = b.getBoolean("playing", false),
            canPrev = b.getBoolean("canPrev", false),
            canNext = b.getBoolean("canNext", false),
            progress = b.getInt("progress", -1),
            answered = b.getBoolean("answered", true),
            speakerOn = b.getBoolean("speakerOn", false),
            startedAtUptime = b.getLong("startedAtUptime", 0L),
            status = b.getString("status").orEmpty(),
            canAnswer = b.getBoolean("canAnswer", false),
            canEnd = b.getBoolean("canEnd", false),
            timerText = b.getString("timerText").orEmpty()
        )
    }
}

/**
 * SystemUI 进程里的宿主大胶囊控制器（一行一窗，2026-12-08 起对齐正式版 1.03.70 的口径）。
 *
 * 只做「每行一扇窗 + 行 View 缓存 + carrier 发布」；队列、计时、跳转仍在 App。
 * 行窗由 [HostRowWindow] 承载，行由 [HostBigRowFactory] 创建。
 *
 * 手势（用户 12-07 / 12-08 口径）：
 * - 横滑：只动被划的那一扇窗里的行；
 * - 上划：只有被按住的那一扇窗跟着手上移并变淡，过门槛上浮淡出收行；
 * - 下划：被按住的行及其下方的行各自整窗下移（0.7 阻尼），小胶囊一起下移，松手一起回弹。
 */
internal object HostBigCapsule {

    private var context: Context? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    /** key → 行窗，LinkedHashMap 保持屏上自上而下的顺序 */
    private val windows = LinkedHashMap<String, HostRowWindow>()
    private val rowViews = HashMap<String, View>()
    private var lastFrame: CarrierFrame? = null
    private var lastRevision: Long = -1L
    private var lastSnapshot: HostBigSnapshot? = null
    private var lastOrder: List<String> = emptyList()
    private var deadlineRunnable: Runnable? = null
    private var topY = 0
    private var capsuleWidth = 0
    private var hiddenAt = 0L
    /** 手势划走的行（上浮淡出 / 原地淡出）：补位时不再右出，直接摘窗 */
    private val gestureExit = java.util.WeakHashMap<View, Boolean>()
    /** 正在右出的行窗：此时不再算「在屏」，但仍挂在屏幕上 */
    private val exiting = HashMap<String, HostRowWindow>()

    /**
     * App ← 宿主 的画布入口。宿主建窗时把自己的 Handler 包成 Messenger 交给 App，
     * 之后 App 的每一帧快照直接 send 过来，不再走广播。
     * 注册失败（App 进程还没起来）不缓存，下次建窗再试。
     */
    private var sink: android.os.Messenger? = null

    fun invalidateSink() { sink = null }

    fun ensureSink(ctx: Context) {
        if (sink != null) return
        val h = android.os.Handler(android.os.Looper.getMainLooper()) { msg ->
            if (msg.what == HostBigDirect.MSG_COMMAND) {
                val d = msg.data
                if (d != null) {
                    val target = d.getInt(HostBigDirect.KEY_COMMAND_TARGET, 0)
                    val reason = d.getString(HostBigDirect.KEY_COMMAND_REASON).orEmpty()
                    val cmdId = d.getString(HostBigDirect.KEY_COMMAND_ID).orEmpty()
                    handler.post {
                        if (cmdId.isBlank() || CapsuleCommandBus.accept(cmdId, CapsuleCommandBus.CMD_CLOSE)) {
                            runCatching { IslandSystemUiHost.runCloseCommand(ctx, cmdId, target, reason) }
                        }
                    }
                }
                return@Handler true
            }
            if (msg.what == HostBigDirect.MSG_SNAPSHOT) {
                val data = msg.data
                if (data != null) {
                    val snap = runCatching {
                        IslandBridge.readHostBigSnapshot(android.content.Intent().putExtras(data))
                    }.getOrNull()
                    if (snap != null) {
                        handler.post {
                            runCatching { IslandSystemUiHost.applyHostBigSnapshot(ctx, snap) }
                        }
                    }
                }
            }
            true
        }
        val m = android.os.Messenger(h)
        val ret = runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                CapsuleClockProvider.METHOD_REGISTER_SINK,
                null,
                Bundle().apply { putParcelable(HostBigDirect.EXTRA_SINK, m) }
            )
        }.getOrNull()
        if (ret?.getBoolean("ok") == true) sink = m
    }

    fun isShowing(): Boolean = windows.values.any { it.isAttached() }

    /** 最近一次真正收起宿主大胶囊的时刻：小面板用它判断"这是换手的一拍，还是真没了" */
    fun lastHiddenAt(): Long = hiddenAt

    fun rowCount(): Int = windows.size

    /** 正被手指竖向拖动：此刻大胶囊底边不可信，小面板不要按它贴边 */
    @Volatile private var dragging = false
    fun isDragging(): Boolean = dragging
    fun setDragging(on: Boolean) { dragging = on }
    private val dragEnd = Runnable { dragging = false }

    fun snapshot(): HostBigSnapshot? = lastSnapshot

    /** 整块大胶囊在屏幕上的矩形（所有行窗的并集，不含上浮余量） */
    fun frame(): CarrierFrame? {
        val live = windows.values.filter { it.isAttached() }
        if (live.isEmpty()) return null
        val top = live.first().rowTop()
        val bottom = live.last().rowTop() + live.last().rowHeight()
        val w = if (capsuleWidth > 0) capsuleWidth else live.first().rowWidth()
        val sw = context?.resources?.displayMetrics?.widthPixels ?: w
        return CarrierFrame((sw - w) / 2, top, w, bottom - top)
    }

    fun show(ctx: Context, snapshot: HostBigSnapshot): Boolean {
        cancelPendingHide()
        if (!snapshot.visible || snapshot.rows.isEmpty()) {
            hide(ctx, "空快照", snapshot.exitFade)
            return false
        }
        // revision 只增不减；迟到的旧快照不能把新画面顶掉。但面板已经收了、revision 反而更小，
        // 是 App 那边计数器重开了一轮，这一版必须接。
        if (snapshot.revision < lastRevision) {
            if (isShowing()) return true
            lastRevision = snapshot.revision
        }
        val appCtx = ctx.applicationContext ?: ctx
        context = appCtx
        lastRevision = snapshot.revision
        lastSnapshot = snapshot
        topY = snapshot.yPx
        if (snapshot.widthPx > 0) capsuleWidth = snapshot.widthPx

        val order = snapshot.rows.map { it.key }
        val views = ArrayList<View>(order.size)
        snapshot.rows.forEach { state ->
            val v = rowViews[state.key]
                ?: HostBigRowFactory.create(appCtx, state) { key, event -> emit(key, event) }
                    .also { rowViews[state.key] = it }
            HostBigRowFactory.bind(v, state) { key, event -> emit(key, event) }
            views += v
        }
        val firstShow = lastOrder.isEmpty() || windows.values.none { it.isAttached() }
        if (firstShow) {
            // 首帧落位打一条：这一版之后要能一眼看出宿主第一帧落在哪、和后面几帧差多少
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigCapsule",
                "首帧落位 y=$topY w=$capsuleWidth 行=${order.size} rev=${snapshot.revision} " +
                    "adjust=${snapshot.adjust} enterAt=${snapshot.enterAtUptimeMs}"
            )
        }
        val orderedWin = ArrayList<HostRowWindow>(order.size)
        order.forEachIndexed { i, key ->
            val w = windows[key] ?: HostRowWindow(appCtx)
            // 先同步宽度再挂行：横竖屏切换后同一行 View 会被复用，attach 不会重跑
            w.setCapsuleWidth(capsuleWidth)
            if (w.row !== views[i]) w.attach(views[i], key, capsuleWidth)
            orderedWin += w
        }
        // 被删掉的行窗：补位期间还留在屏上右出
        val removed = windows.entries.filter { it.key !in order }.map { it.key to it.value }
        windows.clear()
        order.forEachIndexed { i, key -> windows[key] = orderedWin[i] }
        removed.forEach { (k, w) -> exiting[k] = w }

        orderedWin.forEachIndexed { i, w ->
            HostBigGesture.attach(w, views[i], order[i]) { k, e -> emit(k, e) }
            val retained = !firstShow && order[i] in lastOrder
            // 调整页的示例：滑杆每 140ms 改一次配置，这里必须当场落到位；
            // 再叠 220ms 补位动画，拖动时看到的永远是上一格的位置。
            // 右出→上移的闸门（用户定）：补位第一帧就进右出那行的槽位，必撞；
            // 有行在右出时，等它出屏（230ms + 错峰）再起补位。
            // 手势划走的行不走右出，它们是原地淡出，补位不用等 230ms；只有真正右出的行才要等。
            val rightOutCount = removed.count { (_, w) ->
                w.row?.let { HostBigCapsule.isGestureExiting(it) } != true
            }
            val backfillDelay = if (rightOutCount == 0) 0L
                else CapsuleSwipe.EXIT_STEP_MS * (rightOutCount - 1) + CapsuleSwipe.EXIT_MS
            w.place(topY + i * step(), animate = retained && !snapshot.adjust, delayMs = backfillDelay)
        }
        // 旧状态栏注入那颗如果先一步冒出来（窗口还没建好时的兜底），这里收掉，
        // 只留窗口这一颗；花（胶囊盒）不动。
        if (firstShow) runCatching { StatusBarIsland.hide() }
        scheduleDeadline(appCtx, snapshot)
        val enterCount = if (firstShow) order.size else order.count { it !in lastOrder }
        if (firstShow) {
            // App 那边整窗入场已经跑了多久：交接时从这一段续上，别从屏外重飞一遍
            val elapsed = if (snapshot.enterAtUptimeMs > 0L) {
                android.os.SystemClock.uptimeMillis() - snapshot.enterAtUptimeMs
            } else 0L
            orderedWin.forEachIndexed { i, w -> w.enter(i * CapsuleSwipe.CASCADE_STAGGER_MS - elapsed) }
        } else {
            var k = 0
            orderedWin.forEachIndexed { i, w ->
                if (order[i] !in lastOrder) w.enter(k++ * CapsuleSwipe.CASCADE_STAGGER_MS)
            }
            removed.forEachIndexed { idx, (key, w) ->
                val v = w.row
                if (v != null && gestureExit.remove(v) != null) {
                    // 手势已经把它淡掉了：不再右出，等淡出播完再摘
                    w.finishGestureExit {
                        w.dismiss()
                        exiting.remove(key)
                        if (key !in windows) rowViews.remove(key)
                    }
                } else {
                    w.exitRight(idx * CapsuleSwipe.EXIT_STEP_MS) {
                        w.dismiss()
                        exiting.remove(key)
                        if (key !in windows) rowViews.remove(key)
                    }
                }
            }
        }
        val settleMs = maxOf(
            CapsuleSwipe.ENTER_MS + (enterCount - 1).coerceAtLeast(0) * CapsuleSwipe.CASCADE_STAGGER_MS,
            CapsuleSwipe.Y_SHIFT_MS,
            CapsuleSwipe.EXIT_STEP_MS * (removed.size - 1).coerceAtLeast(0) + CapsuleSwipe.EXIT_MS
        )
        handler.postDelayed({ settle(appCtx, snapshot) }, settleMs + 40L)
        // 回执不等入场动画：第一帧画出来就告诉 App「我在画了」，App 早点隐身，
        // 中途新增一行时宿主也不会多等 300 多毫秒才算到位。落定后的 settle 仍负责
        // 磨砂区域复核和承载态发布，两件事分开。
        if (snapshot.revision != ackedRevision) {
            orderedWin.firstOrNull()?.onFirstFrame { ackFirstFrame(appCtx, snapshot.revision) }
            // 兜底：新一局四行同时建窗时 pre-draw 偶发不回调（05:42 rev=9 等到 635ms 落定才回执），
            // 50ms 后主动补一次；两路谁先到谁算，ackedRevision 保证同一版只回一次
            val rev = snapshot.revision
            handler.postDelayed({ ackFirstFrame(appCtx, rev) }, 50L)
        }
        lastOrder = order
        return true
    }

    /** 已经按首帧回执过的快照版本：同一版不重复回 */
    private var ackedRevision = -1L

    private fun ackFirstFrame(ctx: Context, rev: Long) {
        if (rev != lastRevision || ackedRevision == rev) return
        // 先判「窗挂上了没有」再记账：以前先写 ackedRevision 再 return，
        // 50ms 兜底那一次碰上窗还没 attach，这一版就永远不会再回执 ——
        // App 那边就当成「1.2s 无回执」，还连累小面板读不到新底边（14:10 那一局）。
        if (windows.values.none { it.isAttached() }) return
        ackedRevision = rev
        runCatching { publish(ctx, true) }
        runCatching {
            IslandBridge.hostBigAck(ctx, rev, true, windows.size, frame(), "host_big", "shown", blur = "首帧")
        }
    }

    private fun step(): Int = ((CapsuleSwipe.ROW_H_DP + CapsuleSwipe.ROW_GAP_DP) * density()).toInt()

    /** 落定后：回执 + 发布承载态 */
    private fun settle(ctx: Context, snapshot: HostBigSnapshot) {
        if (lastRevision != snapshot.revision) return
        if (windows.values.none { it.isAttached() }) return
        windows.values.forEach { it.syncRegions(force = true) }
        // 行几何探针：对照「设置里的行高（58dp）」和宿主真实窗口/行尺寸。
        // 一局里每次落定都打一行，方便和 App 侧「行几何参考」对时间戳。
        runCatching {
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主行几何", "HostBigCapsule",
                "n=${windows.size} 密度=${density()} " +
                    "｜" + windows.values.joinToString(" ｜ ") { it.geo() }
            )
        }
        // 每次快照落定都查一次「暂停还挂着但手指早走了」：漏 UP 的整组计时在这里救回来
        windows.values.forEach { runCatching { it.resumeIfStaleTouch() } }
        publish(ctx, true)
        runCatching {
            IslandBridge.hostBigAck(
                ctx, snapshot.revision, true, windows.size, frame(), "host_big", "shown",
                blur = "行区域=" + RowBlurRegions.lastResult.take(30) + "｜" +
                    (windows.values.firstOrNull()?.realBlurState() ?: "").substringBefore("（")
            )
        }
    }

    fun refreshMaterials() {
        val ctx = context ?: return
        windows.values.forEach { w ->
            w.row?.let { row ->
                row.background = GlassStyle.capsulePlate(row)
                GlassStyle.applyTextContrast(row)
            }
            w.syncRegions(force = true)
        }
        handler.postDelayed({ publish(ctx, true) }, 80L)
    }

    /** 手指还按在大胶囊上时收到收起：先记着，松手后再收（最多等 2.5 秒） */
    private var pendingHide: Runnable? = null
    private var pendingHideSince = 0L

    private fun cancelPendingHide() {
        pendingHide?.let(handler::removeCallbacks)
        pendingHide = null
    }

    fun hide(ctx: Context, reason: String = "宿主大胶囊收起", fade: Boolean = false) {
        // 1.03.70 的 CapsuleRowWindow 就是这么做的：窗在手指底下消失，系统会把剩下的手势
        // 重新分发给下面那扇窗（小面板），变成一次新的按下。整段收起推迟到松手之后。
        if (HostBigGesture.isTouching()) {
            val now = android.os.SystemClock.uptimeMillis()
            if (pendingHide == null) pendingHideSince = now
            if (now - pendingHideSince < 2500L) {
                cancelPendingHide()
                val r = Runnable { pendingHide = null; hide(ctx, reason, fade) }
                pendingHide = r
                handler.postDelayed(r, 60L)
                return
            }
            pendingHide = null
        }
        deadlineRunnable?.let(handler::removeCallbacks)
        deadlineRunnable = null
        val all = (windows.values.toList() + exiting.values.toList()).distinct()
        val old = frame() ?: lastFrame
        all.forEachIndexed { i, w ->
            val v = w.row
            if (v != null && gestureExit.remove(v) != null) {
                w.finishGestureExit { w.dismiss() }
            } else if (fade) {
                w.exitFade { w.dismiss() }
            } else {
                // 整组收起：自上而下依次右出（60ms 错峰），全部右出完窗再摘
                w.exitRight(i * CapsuleSwipe.EXIT_STEP_MS) { w.dismiss() }
            }
        }
        if (old != null) {
            CarrierState.publish(
                ctx, "HOST", "BIG_PANEL", "HOST_WINDOW",
                "宿主大胶囊", "host_big", old, false
            )
        }
        runCatching {
            IslandBridge.hostBigAck(ctx, lastRevision, false, 0, null, "host_big", "hidden")
        }
        hiddenAt = android.os.SystemClock.uptimeMillis()
        lastFrame = null
        lastSnapshot = null
        lastOrder = emptyList()
        windows.clear()
        exiting.clear()
        // 行 View 留着：下一局直接复用，首帧不用再 inflate（和 App 自绘的行常驻同一思路）
        ackedRevision = -1L
        dragging = false
    }

    /** 宿主就绪时先把四种行各建一份：真正来消息时首帧只剩绑定和挂窗 */
    fun prewarm(ctx: Context) {
        val appCtx = ctx.applicationContext ?: ctx
        context = appCtx
        listOf("call", "music", "download", "message").forEach { type ->
            if (rowViews.containsKey(type)) return@forEach
            runCatching {
                rowViews[type] = HostBigRowFactory.create(
                    appCtx, HostBigRowState(key = type, type = type)
                ) { key, event -> emit(key, event) }
            }
        }
    }

    /** 行被手势划走：登记后退场，不再右出 */
    fun markGestureExit(w: HostRowWindow, fadeUp: Boolean) {
        w.row?.let { gestureExit[it] = fadeUp }
    }

    /** 这一行是不是已经被手势划走（上浮淡出中）：别再把它按回原位复亮 */
    fun isGestureExiting(v: View?): Boolean = v != null && gestureExit.containsKey(v)

    /** 竖向拖动（由行窗转来）：上划只动这一扇窗；下划带动它下面的行窗和小胶囊 */
    fun dragRow(w: HostRowWindow, row: View, dyPx: Int) {
        setDragging(true)
        handler.removeCallbacks(dragEnd)
        handler.postDelayed(dragEnd, 120L)
        if (dyPx < 0) {
            // 上划：只有被按住的那一扇窗跟手，淡出曲线读 CapsuleSwipe.upAlpha（和自绘同一条）
            w.dragTo(dyPx, CapsuleSwipe.upAlpha(density(), dyPx.toFloat()))
        } else {
            // 下划统一 0.7 阻尼，跟手行按 CapsuleSwipe.rowFollows 的唯一口径判：
            // 被按住的行及其下方的行整窗下移，小面板走和 App 自绘完全同一条 DockBus 通道
            val damped = CapsuleSwipe.downOffset(dyPx.toFloat()).toInt()
            val touched = windows.values.indexOf(w)
            windows.values.forEachIndexed { i, ew ->
                if (CapsuleSwipe.rowFollows(touched, i, dyPx)) ew.dragTo(damped, 1f)
            }
            applyPanelGroupDrag(damped)
        }
    }

    private var lastGroupDragSentAt = 0L

    /**
     * 下划带动小面板。
     * 面板在宿主进程画（HostInboxPanel）时本地回调就在，直接调用；
     * 面板在 App 进程画（API 回落）时，DockBus 这份静态在宿主进程里是空的 ——
     * 以前这里就断了，大胶囊往下拖，面板一动不动。现在改走显式广播送给 App，
     * 按 16ms 节流（手指一帧一次已经够，广播再密也只是排队）。
     */
    private fun applyPanelGroupDrag(offsetPx: Int) {
        val local = DockBus.panelGroupDrag
        if (local != null) { local.invoke(offsetPx); return }
        val ctx = context ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastGroupDragSentAt < 16L) return
        // 每轮拖动只记一条：验证「面板在 App 画」时到底是本地调的还是走了广播
        if (lastGroupDragSentAt == 0L) {
            IslandTapDiag.recordEvent(
                ctx, "HOST", "小面板", "HostBigCapsule",
                "本进程无面板回调，下划转直连（首帧 offset=${offsetPx}px）"
            )
        }
        lastGroupDragSentAt = now
        IslandBridge.panelGroupDrag(ctx, offsetPx)
    }

    private fun applyPanelGroupRelease() {
        val local = DockBus.panelGroupRelease
        if (local != null) { local.invoke(); return }
        context?.let { IslandBridge.panelGroupRelease(it) }
        lastGroupDragSentAt = 0L
    }

    /** 竖向松手：所有跟手的行窗和小胶囊一起回弹 */
    fun releaseRow(w: HostRowWindow, row: View, spring: Boolean = true) {
        // spring=false 表示这一行已经被上滑/横滑划走，别再拉回原位
        val swiped: HostRowWindow? = if (spring) null else w
        handler.removeCallbacks(dragEnd)
        handler.postDelayed(dragEnd, CapsuleSwipe.H_SPRING_MS + 60L)
        // 划走的行不回弹：它已经在往上浮 + 淡出了，springBack 会把它拽回原位再淡一遍
        //（用户看到的就是「上滑动画走了两遍、中间还闪一下」）
        windows.values.forEach { if (spring || it !== swiped) it.springBack() }
        applyPanelGroupRelease()
        // 回弹落定后按行窗的真实位置再发一帧：App 拿到正确底边，
        // 小面板才有正确的贴边依据（拖动期间不发，避免把手指位置当落点）
        // 划走的行不做 snapToBase：那一步会把行 alpha 复位成 1（淡完闪一下）。
        val ctx = context
        handler.postDelayed({
            windows.values.forEach { if (spring || it !== swiped) it.snapToBase() }
            if (ctx != null && isShowing()) publish(ctx, true)
            else if (ctx != null) publish(ctx, false)
        }, CapsuleSwipe.H_SPRING_MS + 90L)
    }

    private fun scheduleDeadline(ctx: Context, snapshot: HostBigSnapshot) {
        deadlineRunnable?.let(handler::removeCallbacks)
        deadlineRunnable = null
        val deadline = snapshot.deadlineUptimeMs
        if (deadline <= 0L) return
        val delay = (deadline - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L)
        val rev = snapshot.revision
        val runnable = Runnable {
            // 手指还按在胶囊上（拖动中）：这一拍不许收。松手后 App 会重置整组并重新下发
            // 新 deadline，这里不重排，否则松手立刻把胶囊收走（用户口径 12-09：
            // 拖动胶囊时不收胶囊，松手重置时间）
            if (HostBigGesture.isTouching()) {
                IslandTapDiag.recordEvent(
                    ctx, "SKIP", "宿主大胶囊", "HostBigCapsule",
                    "手指按住/拖动中，跳到点不收（等松手重置）"
                )
                return@Runnable
            }
            // 到点不能静默摘窗：走和手动收起同一条路，花要回来，App 也要收到回告。
            if (lastRevision == rev && isShowing()) {
                IslandSystemUiHost.hideHostBig(ctx, "停留到点", keepFlower = true)
            }
        }
        deadlineRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    private fun emit(key: String, event: String) {
        val ctx = context ?: return
        IslandBridge.hostBigEvent(ctx, lastRevision, key, event)
    }

    private fun publish(ctx: Context, visible: Boolean) {
        if (visible && windows.values.none { it.isAttached() }) return
        val f = frame() ?: return
        lastFrame = f
        CarrierState.publish(
            ctx, "HOST", "BIG_PANEL", "HOST_WINDOW",
            "宿主大胶囊", "host_big", f, visible
        )
        IslandSystemUiHost.syncHostPanelGeometry()
    }

    private fun density(): Float = context?.resources?.displayMetrics?.density ?: 2.75f
}
