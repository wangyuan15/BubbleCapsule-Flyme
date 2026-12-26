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
    val adjust: Boolean = false,
    /** 横屏视频守护：整组大胶囊按 30% 呈现但保持可点击 */
    val dim: Boolean = false,
    /** dev-1114：App 进程发出这一帧快照时的 uptime，用于在宿主侧拆出跨进程投递耗时 */
    val sentAtUptimeMs: Long = 0L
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
    /** sink 注册失败时短重试：App 可能还没起或被重启，注册成功后首帧就能走直连 */
    private var sinkRetry: Runnable? = null
    private var sinkRetryCount = 0

    fun invalidateSink() {
        sink = null
        cancelSinkRetry()
    }

    private fun cancelSinkRetry() {
        sinkRetry?.let(handler::removeCallbacks)
        sinkRetry = null
    }

    private fun scheduleSinkRetry(ctx: Context) {
        if (sinkRetry != null || sinkRetryCount >= 6) return
        val appCtx = ctx.applicationContext ?: ctx
        sinkRetryCount++
        val r = Runnable {
            sinkRetry = null
            runCatching { ensureSink(appCtx) }
        }
        sinkRetry = r
        handler.postDelayed(r, 700L)
    }

    /** dev-899：低延时帧通道的宿主侧解码队列（单线程 + 最新帧覆盖） */
    private class GlassPacket(
        val fd: android.os.ParcelFileDescriptor?,
        val bytes: ByteArray?,
        val scale: Float, val ox: Int, val oy: Int, val ctx: Context
    )
    private val glassLock = Any()
    private var glassPending: GlassPacket? = null
    private var glassWorkerRunning = false
    private var hostGlassDecoded = 0L
    private var hostGlassDropped = 0L

    private fun enqueueGlass(
        fd: android.os.ParcelFileDescriptor?,
        bytes: ByteArray?,
        scale: Float, ox: Int, oy: Int, ctx: Context
    ) {
        synchronized(glassLock) {
            // 新帧覆盖旧帧时，旧帧 fd 还没解完也要关闭，避免 fd 泄漏
            glassPending?.fd?.let { runCatching { it.close() } }
            if (glassPending != null) hostGlassDropped++
            glassPending = GlassPacket(fd, bytes, scale, ox, oy, ctx)
            if (glassWorkerRunning) return
            glassWorkerRunning = true
        }
        Thread {
            while (true) {
                val p = synchronized(glassLock) {
                    val x = glassPending
                    glassPending = null
                    if (x == null) glassWorkerRunning = false
                    x
                } ?: return@Thread
                val ok = runCatching {
                    if (p.fd != null) {
                        GlassSnapshot.adoptBitmapFd(p.fd, p.scale, p.ox, p.oy, p.ctx)
                    } else if (p.bytes != null) {
                        GlassSnapshot.adoptBitmapBytes(p.bytes, p.scale, p.ox, p.oy, p.ctx)
                        true
                    } else {
                        false
                    }
                }.getOrDefault(false)
                if (ok) {
                    hostGlassDecoded++
                    handler.post { runCatching { refreshAfterSnapshot() } }
                }
            }
        }.apply { isDaemon = true; name = "bc-host-glass"; priority = Thread.MIN_PRIORITY }.start()
    }

    fun glassChannelDiag(): String = synchronized(glassLock) {
        val a = GlassSnapshot.ageMs()
        val age = if (a >= 0L) "${a}ms" else "-"
        "收=$hostGlassDecoded 丢=$hostGlassDropped 帧龄=$age " + GlassSnapshot.stripDiag()
    }

    /** 快照到货：让在屏各行重画一帧（玻璃要换成有折射的那张） */
    fun refreshAfterSnapshot() {
        windows.values.forEach { w -> runCatching { w.refreshGlass() } }
    }

    fun ensureSink(ctx: Context, force: Boolean = false) {
        // dev-948：system_server 的 android 上下文没有数据目录，也不该承载宿主窗口/直连 sink
        if (ctx.packageName == "android") return
        if (sink != null && !force) return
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
            if (msg.what == HostBigDirect.MSG_FLOWER) {
                val d = msg.data
                if (d != null) {
                    val badge = d.getInt(HostBigDirect.KEY_FLOWER_BADGE, -1)
                    val docked = d.getBoolean(HostBigDirect.KEY_FLOWER_DOCKED, false)
                    val live = d.getBoolean(HostBigDirect.KEY_FLOWER_LIVE, false)
                    val extra = d.getBoolean(HostBigDirect.KEY_FLOWER_EXTRA, false)
                    val pkgs = runCatching {
                        @Suppress("DEPRECATION")
                        d.getStringArray(IslandBridge.EXTRA_TOP_PKGS)?.toList().orEmpty()
                    }.getOrDefault(emptyList())
                    val icons = runCatching {
                        @Suppress("DEPRECATION")
                        d.getParcelableArrayList<android.graphics.Bitmap>(IslandBridge.EXTRA_TOP_ICONS)
                            .orEmpty()
                    }.getOrDefault(emptyList())
                    handler.post {
                        runCatching {
                            // 位置/尺寸和开花是同一条消息带下来的：先落地配置，再开花，
                            // 免得花先按旧位置画一帧再跳过去
                            val intent = android.content.Intent().putExtras(d)
                            IslandSystemUiHost.applySnapshotExtras(intent, pkgs, icons)
                            IslandSystemUiHost.showFlowerOnly(ctx, badge, docked, live, extra)
                        }
                    }
                }
                return@Handler true
            }
            if (msg.what == HostBigDirect.MSG_TONE) {
                val light = msg.data?.getBoolean(HostBigDirect.KEY_TONE_LIGHT, false) ?: false
                handler.post { runCatching { ToneSignal.setShot(light) } }
                return@Handler true
            }
            if (msg.what == HostBigDirect.MSG_ACTION) {
                // dev-854：App → 宿主的动作直连：还原成 Intent，交给广播接收器同一套分发
                val d = msg.data
                val action = d?.getString(HostBigDirect.KEY_ACTION).orEmpty()
                if (d != null && action.isNotEmpty()) {
                    val intent = android.content.Intent(action).putExtras(d)
                    val ok = runCatching { DynamicIslandHook.dispatchFromDirect(ctx, intent) }
                        .getOrDefault(false)
                    if (!ok) {
                        // 宿主还没挂好接收器（极早期）→ 退广播兜底，别把这一条吞了
                        runCatching {
                            intent.addFlags(0x01000000)
                            intent.setPackage(ctx.packageName)
                            ctx.sendBroadcast(intent)
                        }
                    }
                }
                return@Handler true
            }
            if (msg.what == HostBigDirect.MSG_GLASS_FRAME) {
                val d = msg.data
                val bytes = d?.getByteArray(HostBigDirect.KEY_GLASS_BYTES)
                @Suppress("DEPRECATION")
                val fd = runCatching {
                    d?.getParcelable<android.os.ParcelFileDescriptor>(HostBigDirect.KEY_GLASS_FD)
                }.getOrNull()
                if (bytes != null || fd != null) {
                    val sc = d.getFloat(HostBigDirect.KEY_GLASS_SCALE, 1f)
                    val ox = d.getInt(HostBigDirect.KEY_GLASS_OX)
                    val oy = d.getInt(HostBigDirect.KEY_GLASS_OY)
                    // dev-899：低延时帧通道。以前每来一帧就新建一个线程解码，
                    // 高频推帧时线程堆叠、旧帧还会后解完把新帧盖回去。
                    // 改成单个解码线程 + 只保留最新一帧（中间帧直接丢）。
                    // dev-1117 §19.270：优先 fd 解码（大图不再过 Binder），旧字节格式保留兼容。
                    enqueueGlass(fd, bytes, sc, ox, oy, ctx.applicationContext ?: ctx)
                }
                return@Handler true
            }
            // dev-855：条带帧（管道 fd）→ 宿主进程的 GlassSnapshot.strip，宿主这边的大/小胶囊折射都用它
            if (msg.what == HostBigDirect.MSG_STRIP) {
                val d = msg.data
                if (d != null) {
                    val fd = runCatching {
                        @Suppress("DEPRECATION")
                        d.getParcelable<android.os.ParcelFileDescriptor>(HostBigDirect.KEY_STRIP_FD)
                    }.getOrNull()
                    if (fd != null) {
                        // dev-943：system_server 注入侧的 Context 是 package=android，没有 CE 数据目录；
                        // 配置读取异常必须在这里兜住，绝不能让 RuntimeException 逃出主线程 Handler
                        // 把 system_server 带走（12-18 11:00 软重启就是 adoptStrip→snapshotEnabled 抛的）。
                        runCatching {
                            GlassSnapshot.adoptStrip(
                                fd,
                                d.getInt(HostBigDirect.KEY_STRIP_W),
                                d.getInt(HostBigDirect.KEY_STRIP_H),
                                d.getInt(HostBigDirect.KEY_STRIP_OX),
                                d.getInt(HostBigDirect.KEY_STRIP_OY),
                                d.getFloat(HostBigDirect.KEY_STRIP_SCALE, 0.5f),
                                ctx.applicationContext ?: ctx
                            )
                        }.onFailure { runCatching { fd.close() } }
                    }
                }
                return@Handler true
            }
            if (msg.what == HostBigDirect.MSG_SNAPSHOT) {
                val data = msg.data
                if (data != null) {
                    val read = runCatching {
                        IslandBridge.readHostBigSnapshot(android.content.Intent().putExtras(data))
                    }
                    val snap = read.getOrNull()
                    if (snap != null) {
                        handler.post {
                            // dev-958：处理失败不再静默吞掉——回传一条失败诊断到 App 链路
                            runCatching { IslandSystemUiHost.applyHostBigSnapshot(ctx, snap) }.onFailure { e ->
                                runCatching {
                                    IslandBridge.hostBigEvent(
                                        ctx, snap.revision, "diag",
                                        "直连快照处理失败：${e.javaClass.simpleName}:${e.message.orEmpty().take(40)}"
                                    )
                                }
                            }
                        }
                    } else {
                        // dev-958：解析失败以前静默 return，App 侧只看见「发了没人回」
                        runCatching {
                            IslandBridge.hostBigEvent(
                                ctx, 0L, "diag",
                                "直连快照解析失败：" +
                                    (read.exceptionOrNull()?.let { it.javaClass.simpleName + ":" + it.message.orEmpty().take(30) }
                                        ?: "readHostBigSnapshot=null")
                            )
                        }
                    }
                }
            }
            true
        }
        val m = android.os.Messenger(h)
        val call = runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                CapsuleClockProvider.METHOD_REGISTER_SINK,
                null,
                Bundle().apply { putParcelable(HostBigDirect.EXTRA_SINK, m) }
            )
        }
        val ret = call.getOrNull()
        if (ret?.getBoolean("ok") == true) {
            sink = m
            sinkRetryCount = 0
            cancelSinkRetry()
        } else {
            // dev-958：注册没成功以前完全静默（ret=null/ok=false 都没有痕迹）；
            // 首次失败记一条即可，自动重试不再刷屏，重试耗尽前由周期重试接回
            if (sinkRetryCount == 0) {
                runCatching {
                    IslandBridge.hostBigEvent(
                        ctx, 0L, "diag",
                        "直连sink注册未成功：" + (call.exceptionOrNull()?.let { it.javaClass.simpleName + ":" + it.message.orEmpty().take(30) }
                            ?: if (ret == null) "call返回null(App未起?)" else "ok=false")
                    )
                }
            }
            scheduleSinkRetry(ctx)
        }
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
        // dev-948：宿主大胶囊只能由 SystemUI 画，system_server 拿 android Context 一律拒绝
        if (ctx.packageName == "android") return false
        // 透镜开 = 要真实时背景：宿主作为客户端连 App 的帧通道（App 持有 MediaProjection）。
        // 没开投影时连不上，客户端会自己退避重试，不会拖慢主流程。
        cancelPendingHide()
        // dev-922：宿主侧再兜一层——App 偶发发来的空消息行（只有占位圆、无标题/副标题）
        // 不能单独撑起一颗空白大胶囊
        if (!snapshot.visible || snapshot.rows.isEmpty() ||
            snapshot.rows.all {
                it.type == "message" && it.title.isBlank() && it.subtitle.isBlank() && it.pkg.isBlank()
            }
        ) {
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
        // 建行当场定字色：此刻行还没排版（width=0），但目标矩形是算得出来的，
        // 拿它直接采样，胶囊飞过去的路上字色就已经是对的。
        val screenW = appCtx.resources.displayMetrics.widthPixels
        val rowLeft = ((screenW - capsuleWidth) / 2f).toInt()
        val rowH = (CapsuleSwipe.ROW_H_DP * density()).toInt()
        snapshot.rows.forEachIndexed { i, state ->
            val blurB = windows[state.key]?.blurBacked == true
            val v = rowViews[state.key]
                ?: HostBigRowFactory.create(appCtx, state, blurB) { key, event -> emit(key, event) }
                    .also { rowViews[state.key] = it }
            HostBigRowFactory.bind(v, state, blurB) { key, event -> emit(key, event) }
            val rowTop = topY + i * step()
            runCatching {
                GlassStyle.applyTextContrastFor(
                    v, rowLeft, rowTop, rowLeft + capsuleWidth, rowTop + rowH
                )
            }
            views += v
        }
        val firstShow = lastOrder.isEmpty() || windows.values.none { it.isAttached() }
        if (firstShow) {
            // 首帧落位打一条：这一版之后要能一眼看出宿主第一帧落在哪、和后面几帧差多少
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigCapsule",
                "首帧落位 y=$topY w=$capsuleWidth 行=${order.size} rev=${snapshot.revision} " +
                    "adjust=${snapshot.adjust} enterAt=${snapshot.enterAtUptimeMs} " +
                    "投递=${if (snapshot.sentAtUptimeMs > 0L)
                        (android.os.SystemClock.uptimeMillis() - snapshot.sentAtUptimeMs).coerceAtLeast(0)
                    else -1}ms"
            )
        }
        val orderedWin = ArrayList<HostRowWindow>(order.size)
        order.forEachIndexed { i, key ->
            // dev-927：同一 key 还在右出就复用原窗并取消旧退场；否则新建窗会抢走同一个
            // 行 View，旧退场动画继续拖着它跑，屏上就多出一枚飘来飘去的残影胶囊。
            val oldExiting = exiting.remove(key)
            val w = windows[key]
                ?: oldExiting?.takeIf { it.isAttached() }?.also {
                    it.cancelExit()
                    it.row?.let { v -> gestureExit.remove(v) }
                }
                ?: run {
                    oldExiting?.let { runCatching { it.dismiss() } }
                    HostRowWindow(appCtx)
                }
            // 先同步宽度再挂行：横竖屏切换后同一行 View 会被复用，attach 不会重跑
            w.setCapsuleWidth(capsuleWidth)
            w.setDim(snapshot.dim)
            if (w.row !== views[i]) w.attach(views[i], key, capsuleWidth)
            else w.applyBackdrop()   // bind 会重设背景（丢 posProvider），复用窗重新钉回带坐标的玻璃底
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
        // 只留窗口这一颗；花（胶囊盒）不动。每拍都清：注入兜底若在宿主窗口之后
        // 才冒头，会变成同一消息的第二个胶囊在屏上叠着飘。
        runCatching { StatusBarIsland.hide() }
        scheduleDeadline(appCtx, snapshot)
        val enterCount = if (firstShow) order.size else order.count { it !in lastOrder }
        // dev-944：大胶囊窗已按新底边落位，立刻让小面板往下让位；新行先停在屏外，
        // 等让位让出纵向带之后再左入，避免「大胶囊左入」和「下方小胶囊」撞在一起。
        val panelYielded = if (enterCount > 0) runCatching {
            if (HostInboxPanel.isShowing()) HostInboxPanel.followHostCapsule() else false
        }.getOrDefault(false) else false
        val yieldLead = if (panelYielded) CapsuleSwipe.yieldClearMs(frame()?.height ?: 0) else 0L
        // App 那边整窗入场已经跑了多久：交接时从这一段续上，别从屏外重飞一遍
        val elapsed = if (snapshot.enterAtUptimeMs > 0L) {
            android.os.SystemClock.uptimeMillis() - snapshot.enterAtUptimeMs
        } else 0L
        val maxEnterDelay = if (firstShow) {
            (yieldLead + (orderedWin.size - 1).coerceAtLeast(0) * CapsuleSwipe.CASCADE_STAGGER_MS - elapsed)
                .coerceAtLeast(0L)
        } else if (enterCount > 0) {
            (yieldLead + (enterCount - 1).coerceAtLeast(0) * CapsuleSwipe.CASCADE_STAGGER_MS)
                .coerceAtLeast(0L)
        } else 0L
        if (firstShow) {
            orderedWin.forEachIndexed { i, w ->
                w.enter(yieldLead + i * CapsuleSwipe.CASCADE_STAGGER_MS - elapsed)
            }
        } else {
            var k = 0
            orderedWin.forEachIndexed { i, w ->
                if (order[i] !in lastOrder) w.enter(yieldLead + k++ * CapsuleSwipe.CASCADE_STAGGER_MS)
            }
            if (removed.isNotEmpty()) {
                // 退场时序锚点：宿主从这一拍真正开始逐行右出（首行 0ms、之后每行 EXIT_STEP_MS）。
                // App 侧小面板收起按这个时刻对齐，不再按超时判定时刻盲等固定 180ms，
                // 避免宿主主线程忙、快照晚到时小面板先跑掉。
                runCatching {
                    IslandBridge.hostBigEvent(
                        ctx, snapshot.revision, "panel",
                        "row_exit_start:${android.os.SystemClock.uptimeMillis()}:${removed.size}"
                    )
                }
            }
            removed.forEachIndexed { idx, (key, w) ->
                val v = w.row
                if (v != null && gestureExit.remove(v) != null) {
                    // 手势已经把它淡掉了：不再右出，等淡出播完再摘
                    w.finishGestureExit {
                        w.dismiss()
                        if (exiting[key] === w) exiting.remove(key)
                        if (key !in windows) rowViews.remove(key)
                    }
                } else {
                    w.exitRight(idx * CapsuleSwipe.EXIT_STEP_MS) {
                        w.dismiss()
                        if (exiting[key] === w) exiting.remove(key)
                        if (key !in windows) rowViews.remove(key)
                    }
                }
            }
        }
        val settleMs = maxOf(
            CapsuleSwipe.ENTER_MS + maxEnterDelay,
            CapsuleSwipe.Y_SHIFT_MS,
            CapsuleSwipe.EXIT_STEP_MS * (removed.size - 1).coerceAtLeast(0) + CapsuleSwipe.EXIT_MS
        )
        handler.postDelayed({ settle(appCtx, snapshot) }, settleMs + 40L)
        // 回执不等入场动画：第一帧画出来就告诉 App「我在画了」，App 早点隐身，
        // 中途新增一行时宿主也不会多等 300 多毫秒才算到位。落定后的 settle 仍负责
        // 磨砂区域复核和承载态发布，两件事分开。
        if (snapshot.revision != ackedRevision) {
            val rev = snapshot.revision
            orderedWin.firstOrNull()?.onFirstFrame { ackFirstFrame(appCtx, rev) }
            // 兜底重试：多行同时建窗时 pre-draw 首次回调可能晚/漏，单次 50ms 兜底撞上未 attach 就再没人补，
            // 只能等到 settle（近 600ms）才回执。按短周期递进补，谁先到谁记账，ackedRevision 保证同一版只回一次
            listOf(50L, 150L, 320L, 600L).forEach { delay ->
                handler.postDelayed({ ackFirstFrame(appCtx, rev) }, delay)
            }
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
        // 签名未变时不强制重推：endLive 已经按末态下发过一次，再 force 只会多一条完全相同的 BLUR/区域下发
        windows.values.forEach { it.syncRegions(force = false) }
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
        // 同一版只回执一次：首帧 ACK 已经到达时，落定不再重复发同 rev 的 ACK（18:38 日志 rev=25 +84/+482 两条）
        val needAck = ackedRevision != snapshot.revision
        if (needAck) ackedRevision = snapshot.revision
        publish(ctx, true)
        val blurText = (windows.values.firstOrNull()?.diagTail() ?: "-") +
            "｜行区域=" + RowBlurRegions.lastResult.take(30) + "｜" +
            (windows.values.firstOrNull()?.realBlurState() ?: "").substringBefore("（") +
            "｜折=${GlassPillDrawable.lastPath.ifBlank { "-" }} " +
            GlassGpu.diagText() +
            " snap=${GlassSnapshot.sharp != null} s=${"%.3f".format(GlassSnapshot.scale)}" +
            " o=${GlassSnapshot.originX},${GlassSnapshot.originY}" +
            " gp=" + runCatching { GlassStyle.gpuRaw(ctx) }.getOrDefault("?") +
            " " + GlassGpu.lastUniforms
        if (needAck) runCatching {
            IslandBridge.hostBigAck(
                ctx, snapshot.revision, true, windows.size, frame(), "host_big", "shown",
                blur = blurText
            )
        } else if (blurText != lastSettleBlurDiag) {
            // 首帧 ACK 已经在途：落定不再重复回执，只把落定后的完整模糊诊断作为事件补一条
            lastSettleBlurDiag = blurText
            runCatching { IslandBridge.hostBigEvent(ctx, snapshot.revision, "blur", "blur=$blurText") }
        }
    }

    private var lastSettleBlurDiag = ""

    fun refreshMaterials() {
        val ctx = context ?: return
        windows.values.forEach { w ->
            w.row?.let {
                w.applyWindowBlur()
                w.applyBackdrop()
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
        // 把 windows 和 exiting 合成一份待退场表：退场中的窗继续留在 exiting 里，
        // 直到动画结束回调摘窗；这样新快照突然回来时还能取消退场、复用原窗。
        val all = LinkedHashMap<String, HostRowWindow>()
        windows.forEach { (k, w) -> if (w.isAttached()) all[k] = w }
        exiting.forEach { (k, w) -> if (w.isAttached() && k !in all) all[k] = w }
        val old = frame() ?: lastFrame
        windows.clear()
        exiting.clear()
        all.forEach { (k, w) -> exiting[k] = w }
        all.entries.forEachIndexed { i, (key, w) ->
            val v = w.row
            val done = {
                w.dismiss()
                if (exiting[key] === w) exiting.remove(key)
                if (key !in windows) rowViews.remove(key)
            }
            if (v != null && gestureExit.remove(v) != null) {
                w.finishGestureExit(done)
            } else if (v == null) {
                done()
            } else if (fade) {
                w.exitFade(done)
            } else {
                // 整组收起：自上而下依次右出（60ms 错峰），全部右出完窗再摘
                w.exitRight(i * CapsuleSwipe.EXIT_STEP_MS, done)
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
        // 行 View 留着：下一局直接复用，首帧不用再 inflate（和 App 自绘的行常驻同一思路）
        ackedRevision = -1L
        lastSettleBlurDiag = ""
        dragging = false
        // 宿主大胶囊收起后小面板必须回落到无大胶囊基位：App 的 panelGeom 可能没赶上，
        // 宿主按自己的退场节奏补几拍自主回位（面板已收/又有大胶囊时该函数自行跳过）。
        val ctxRef = ctx.applicationContext ?: ctx
        listOf(260L, 560L, 900L, 1500L).forEach { d ->
            handler.postDelayed({ runCatching { HostInboxPanel.rebaseAfterHostBigHidden(ctxRef) } }, d)
        }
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
        // 通知行是在宿主 App 进程里画的，它得自己注册一次直连接收端，
        // 才能收到 App 推来的玻璃快照（MSG_GLASS_FRAME）。
        // 以前只有 IslandSystemUiHost 调 ensureSink，SystemUI 那条链有图，
        // 宿主 App 这条链永远空 -> 行胶囊只能画纯色板，怎么调参都不折。
        runCatching { ensureSink(ctx) }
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
