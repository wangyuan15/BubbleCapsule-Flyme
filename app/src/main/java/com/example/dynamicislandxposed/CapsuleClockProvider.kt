package com.example.dynamicislandxposed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * SystemUI → App 的计时事件通道。
 *
 * 普通广播从 SystemUI 发到 App 时，App 在后台/服务空闲态可能收不到；系统配置那条
 * 广播能到，但胶囊计时这种必须准点的事件不能赌。Provider 是 binder 调用，只要进程
 * 能起来就一定执行，而且和 App 里的音乐岛共用同一个 CapsuleCountdown.class。
 */
class CapsuleClockProvider : ContentProvider() {

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        when (method) {
            // 宿主面板上的点按：广播到 App 会被系统延后 ~500ms（后台进程的广播排队），
            // 换层/开聊天全卡在这半秒上。这里走 binder 直投，进来就执行。
            METHOD_PANEL_EVENT -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                // 系统进程/自己放行。Flyme 上 SystemUI 的 uid 不一定是 1000，
                // 所以不能只认 1000：按包名认 com.android.systemui 更稳。
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) {
                    IslandTapDiag.recordEvent(
                        ctx, "CMD", "直连", "CapsuleClockProvider",
                        "拒绝 uid=$uid pkgs=${pkgs.joinToString(",")}"
                    )
                    return Bundle.EMPTY
                }
                val event = extras?.getString(IslandBridge.EXTRA_PANEL_EVENT).orEmpty()
                val key = extras?.getString(IslandBridge.EXTRA_PANEL_KEY).orEmpty()
                val layer = extras?.getInt(IslandBridge.EXTRA_PANEL_LAYER, 1) ?: 1
                val pkg = extras?.getString(IslandBridge.EXTRA_PANEL_PKG).orEmpty()
                val user = extras?.getInt(IslandBridge.EXTRA_PANEL_USER, 0) ?: 0
                val sentAt = extras?.getLong(IslandBridge.EXTRA_PANEL_EVENT_SENT_AT, 0L) ?: 0L
                val ok = IslandOverlayService.dispatchPanelEvent(
                    event, key, layer, pkg, user, sentAt, "直连"
                )
                IslandTapDiag.recordEvent(
                    ctx, "CMD", "直连", "CapsuleClockProvider",
                    "到达 uid=$uid event=$event 投递=$ok 服务=${if (ok) "在" else "不在"}"
                )
                return Bundle().apply { putBoolean("ok", ok) }
            }
            // 宿主把「画布入口」交给 App：App → 宿主的快照原来只能广播，
            // 这里换成宿主注册一个 Messenger，之后 App 直接 send。
            // 只在宿主建窗时调一次，不参与每帧。
            METHOD_REGISTER_SINK -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) {
                    IslandTapDiag.recordEvent(
                        ctx, "CMD", "直连", "CapsuleClockProvider",
                        "拒绝注册画布 uid=$uid pkgs=${pkgs.joinToString(",")}"
                    )
                    return Bundle.EMPTY
                }
                @Suppress("DEPRECATION")
                val sink = extras?.getParcelable(HostBigDirect.EXTRA_SINK) as? android.os.Messenger
                val pid = android.os.Binder.getCallingPid()
                // dev-949：按宿主进程（uid:pid）替换旧 sink，避免同一宿主重复注册把直连变成多发
                val ok = HostBigDirect.install(sink, "$uid:$pid")
                IslandTapDiag.recordEvent(
                    ctx, "CMD", "直连", "CapsuleClockProvider",
                    "画布注册=$ok uid=$uid pid=$pid"
                )
                return Bundle().apply { putBoolean("ok", ok) }
            }
            // 宿主大胶囊回执：宿主 → App 的这一跳原来是广播（后台排队 ~500ms、还会丢），
            // 改成和点按同一条 binder 通道，回执 1ms 到，600ms 的故障判定才算得准。
            METHOD_HOST_BIG_ACK -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) return Bundle.EMPTY
                val rev = extras?.getLong(IslandBridge.EXTRA_HOST_BIG_REVISION, 0L) ?: 0L
                val shown = extras?.getBoolean(IslandBridge.EXTRA_HOST_BIG_SHOWN, false) ?: false
                val path = extras?.getString(IslandBridge.EXTRA_HOST_BIG_DRAW_PATH).orEmpty()
                val reason = extras?.getString(IslandBridge.EXTRA_HOST_BIG_REASON).orEmpty()
                val rows = extras?.getInt(IslandBridge.EXTRA_HOST_BIG_ROW_COUNT, 0) ?: 0
                val blur = extras?.getString(IslandBridge.EXTRA_HOST_BIG_BLUR).orEmpty()
                val f = CarrierFrame(
                    extras?.getInt(IslandBridge.EXTRA_HOST_BIG_X, 0) ?: 0,
                    extras?.getInt(IslandBridge.EXTRA_HOST_BIG_RECT_Y, 0) ?: 0,
                    extras?.getInt(IslandBridge.EXTRA_HOST_BIG_W, 0) ?: 0,
                    extras?.getInt(IslandBridge.EXTRA_HOST_BIG_H, 0) ?: 0
                )
                main.post {
                    IslandOverlayService.dispatchHostBigAck(
                        ctx, rev, shown, path, reason, f, rows, blur, "直连"
                    )
                }
                return Bundle().apply { putBoolean("ok", true) }
            }
            // 宿主大胶囊的手势事件：拖动时每帧一条，走广播会排在后台队列里，
            // 位移更新被它挡在后面，屏上就是「手在动、胶囊不动」。
            METHOD_HOST_BIG_EVENT -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) return Bundle.EMPTY
                val rev = extras?.getLong(IslandBridge.EXTRA_HOST_BIG_REVISION, 0L) ?: 0L
                val row = extras?.getString(IslandBridge.EXTRA_HOST_BIG_ROW).orEmpty()
                val event = extras?.getString(IslandBridge.EXTRA_HOST_BIG_EVENT).orEmpty()
                main.post { IslandOverlayService.dispatchHostBigEvent(ctx, rev, row, event, "直连") }
                return Bundle().apply { putBoolean("ok", true) }
            }
            // 宿主大胶囊下划带动小面板：每帧一条，必须直连。
            // 面板在 App 进程画时 DockBus 回调就在本进程，收到直接调；
            // 面板在宿主画时宿主那边有本地回调，压根不会走到这里。
            METHOD_PANEL_GROUP_DRAG -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) return Bundle.EMPTY
                val off = extras?.getInt(IslandBridge.EXTRA_PANEL_GROUP_OFFSET, 0) ?: 0
                main.post { DockBus.panelGroupDrag?.invoke(off) }
                return Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_PANEL_GROUP_RELEASE -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) return Bundle.EMPTY
                main.post { DockBus.panelGroupRelease?.invoke() }
                return Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_PROBE_STATE -> {
                val ctx = context ?: return Bundle.EMPTY
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any {
                        it == "com.android.systemui" || it == "android" ||
                            // Aicy 建议：桌面那张实况卡可能是它画的，探针要在它进程里报数
                            it == "com.meizu.suggestion" ||
                            // 系统界面工具：窗口表里 `Quick App Window` 的宿主，实况卡另一个候选
                            it == "com.flyme.systemuitools"
                    }
                if (!allowed) return Bundle.EMPTY
                val role = extras?.getString(EXTRA_PROBE_ROLE).orEmpty()
                // 行底专用通道：只有这一个字段，不参与任何 bottom 计算
                if (role == "row") {
                    val rb = extras?.getInt("rowBottom", 0) ?: 0
                    val bh = extras?.getInt("barH", 0) ?: 0
                    val sv = if (extras?.containsKey("shadeVis") == true)
                        (if (extras.getBoolean("shadeVis")) 1 else 0) else -1
                    val off = extras?.getLong("shadeOffAt", 0L) ?: 0L
                    val hpx = extras?.getInt("hostPx", -1) ?: -1
                    if (hpx >= 0) main.post { LiveReserve.onHostSidePx(hpx) }
                    if (rb > 0 || bh > 0 || sv >= 0) main.post { LiveReserve.onCardRow(rb, bh, sv, off) }
                    // dev-964：root 侧状态栏窗（ty2000）可见性 → App 侧 topPulled() 的 OR 来源之一。
                    // dev-1334：sbVis 必须带来源；只有 SystemUI 状态栏专用 row 通道可写该判定。
                    if (extras?.containsKey("sbVis") == true) {
                        val sbv = extras.getBoolean("sbVis")
                        val source = "row/${pkgs.firstOrNull() ?: "uid=$uid"}"
                        logSbSource("accept", "row", uid, pkgs, sbv)
                        main.post { LiveReserve.onSbProbeVisible(sbv, source) }
                    }
                    val gone = extras?.getLong("rowGoneMs", 0L) ?: 0L
                    if (gone > 0L) main.post { LiveReserve.onRowGone(gone) }
                    val geo2000 = extras?.getString("geo2000")
                    val geo2040 = extras?.getString("geo2040")
                    if (!geo2000.isNullOrBlank() || !geo2040.isNullOrBlank()) {
                        main.post { LiveReserve.onHostGeo(geo2000, geo2040) }
                    }
                    extras?.getString("sbC")?.takeIf { it.isNotBlank() }?.let { sc ->
                        main.post { LiveReserve.onSbContent(sc) }
                    }
                    // dev-1339：主 SystemUI showTransient(statusBars) 序号递增 → 一次性下拉沿
                    // dev-1341：带宿主进程代次 trGen，App 侧据此区分重启后的新序号
                    val trSeq = extras?.getLong("trSeq", 0L) ?: 0L
                    val trGen = extras?.getLong("trGen", 0L) ?: 0L
                    if (trSeq > 0L) main.post { LiveReserve.onTransientStatusBar(trGen, trSeq) }
                    return Bundle().apply { putBoolean("ok", true) }
                }
                if (role == "card_hello") {
                    main.post { LiveReserve.onCardProbeHello() }
                    return Bundle().apply { putBoolean("ok", true) }
                }
                if (role == "glass_query") {
                    return Bundle().apply {
                        putBoolean("ok", true)
                        putInt("strip_scale_pct", GlassStyle.stripScalePct(ctx))
                        // dev-1044：壁纸源与低延迟实时条带分开；旧 system_server 探针只认 snapshot_enabled，
                        // 因此旧字段返回“是否允许任一新旧玻璃帧源”，避免旧探针在实时模式被误停。
                        val wallpaperOn = runCatching {
                            GlassStyle.wallpaperSourceEnabled(ctx)
                        }.getOrDefault(false)
                        val liveStripOn = runCatching {
                            GlassStyle.lowLatencyStripEnabled(ctx)
                        }.getOrDefault(false)
                        putBoolean("wallpaper_enabled", wallpaperOn)
                        putBoolean("live_strip_enabled", liveStripOn)
                        putBoolean("snapshot_enabled", wallpaperOn || liveStripOn)
                        // dev-1193 §19.347：字段名保留，语义改为胶囊玻璃路径（磨砂或透镜），
                        // 供 WmFrameProbe 判断通知面板在屏时是否需要条带抓帧。
                        putBoolean(
                            "shade_glass_enabled",
                            runCatching { GlassStyle.shadeGlassActive(ctx) }.getOrDefault(false)
                        )
                        // dev-1389 §19.560：编辑/独编面板活跃 → system_server 行探针停抓条带。
                        putBoolean("strip_capture_pause", GlassSnapshot.editPanelCapturePause)
                    }
                }
                if (role == "strip_panel") {
                    val active = extras?.getBoolean("active", false) ?: false
                    GlassSnapshot.setEditPanelCapturePause(active)
                    return Bundle().apply {
                        putBoolean("ok", true)
                        putBoolean("active", active)
                    }
                }
                if (role == "glass_strip") {
                    val fd = runCatching {
                        @Suppress("DEPRECATION")
                        extras?.getParcelable<android.os.ParcelFileDescriptor>("fd")
                    }.getOrNull()
                    if (fd != null) {
                        val w = extras?.getInt("sw", 0) ?: 0
                        val h = extras?.getInt("sh", 0) ?: 0
                        val ox = extras?.getInt("ox", 0) ?: 0
                        val oy = extras?.getInt("oy", 0) ?: 0
                        val sc = extras?.getFloat("scale", 0.5f) ?: 0.5f
                        GlassSnapshot.adoptStrip(fd, w, h, ox, oy, sc, ctx)
                    }
                    return Bundle().apply { putBoolean("ok", true) }
                }
                if (role == "wm_hello") {
                    main.post { LiveReserve.onWmProbeHello() }
                    return Bundle().apply { putBoolean("ok", true) }
                }
                // dev-906：只有 system_server 的 wm 探针才能写 wmNote。以前无条件把 note 写进
// LiveReserve.onWmNote，com.flyme.systemuitools / Aicy 的 card 探针每 500ms 一次
// 把 system_server 的抓窗诊断整行盖掉，导致诊断里永远看不到「抓窗=… 注=失败…」
                if (role == "wm") {
                    extras?.getString("note")?.let { n -> main.post { LiveReserve.onWmNote(n) } }
                }
                extras?.getBoolean("shade", false)?.let { sv -> main.post { LiveReserve.onWmShade(sv) } }
                // dev-964：publish(role=bar) 心跳里若带状态栏窗可见性也转过去（row 分支已单独处理）。
                // dev-1334：card/wm/cardwin 等进程不拥有 ty2000，其默认 sbVis=false 不能覆盖
                // SystemUI row/bar 通道；只保留主 SystemUI 的 bar publish 作为旧心跳兜底。
                if (role != "row" && extras?.containsKey("sbVis") == true) {
                    val sbv = extras.getBoolean("sbVis")
                    val source = "$role/${pkgs.firstOrNull() ?: "uid=$uid"}"
                    if (role == "bar") {
                        logSbSource("accept", "bar", uid, pkgs, sbv)
                        main.post { LiveReserve.onSbProbeVisible(sbv, source) }
                    } else {
                        logSbSource("ignore", role.ifEmpty { "unknown" }, uid, pkgs, sbv)
                    }
                }
                // 2005 卡窗底边：测试台上探针每 500ms 心跳带一次，App 用它判断「卡还在屏」
                extras?.getInt("card2005", -1)?.takeIf { it >= 0 }?.let { b5 ->
                    main.post { LiveReserve.onCard2005(b5) }
                }
                // 通知行实测底边：这是「卡到底压到哪」的直接测量值，优先级高于一切旁证
                extras?.getInt("rowBottom", 0)?.takeIf { it > 0 }?.let { rb ->
                    main.post { LiveReserve.onCardRow(rb) }
                }
                val px = extras?.getInt("pillX", 0) ?: 0
                val py = extras?.getInt("pillY", 0) ?: 0
                if (px > 0 && py > 0) main.post { LiveReserve.onPillCenter(px, py) }
                // 卡片进程里的「顶部文字」：SystemUI 那边已证明看不到卡，
                // 只剩 Aicy / 系统界面工具 / 桌面这三个进程可能画它。
                if (role == "card") {
                    extras?.getString("note")?.takeIf { it.isNotBlank() }?.let { t ->
                        main.post { LiveReserve.onCardProbeText(t) }
                    }
                }
                val bottom = extras?.getInt(EXTRA_PROBE_BOTTOM, 0) ?: 0
                val base = LiveReserve.baseStatusBarPx(ctx)
                val margin = (8 * ctx.resources.displayMetrics.density).toInt()
                val extra = if (bottom <= 0) 0
                else ((bottom - base + margin).coerceAtLeast(0))
                // 探针在 binder 线程：让位订阅者里有 View 操作，统一扔回主线程
                val src = when (role) {
                    "card" -> "Aicy 探针"
                    "wm" -> "系统框架窗探针"
                    else -> "SystemUI 探针"
                }
                main.post {
                    when (role) {
                        // card = Aicy/SystemUI 那条卡通道；wm = system_server 的窗通道。
                        // 以前两个都往卡通道里写，wm 每 800ms 发一次 bottom=0，把 SystemUI 量到的
                        // 330 反复清成 0（10:43:27 采用 268 → 10:43:30 被清 0 就是这么来的）。
                        "card" -> LiveReserve.onCardProbeState(extra, bottom, src)
                        "wm" -> LiveReserve.onWmCardBottom(bottom)
                    // 系统界面探针从窗口表里直接认出来的实况卡窗（2005 浮层），
                    // 和卡片同生共死，不跟通知栏联动。
                    // 让位是加在大面板静止顶上的，不是加在状态栏基线上：
                    // 15:36 截图实测 面板顶 178 + 313 = 491，与首行 490 对得上。
                    // 卡窗那 2005 浮层比卡片可见底边低 37px（窗底 375 / 可见 338），先扣掉。
                    // 数值不再拿窗口底边算：那条 2005 浮层的 params 底边在动画里会飘（375/338/301 都见过），
                    // 直接钉死截图量到的可见卡底 338，稳定可比。
                    "cardwin" -> {
                        // bottom 传进来时已经是「卡片可视底」（探针那边减过 37）。
                        // 以前这里用死常数 338，两行卡（底更靠下）就压不住；
                        // 19:07 实测 2005 窗活在 193..375，可视底 338 —— 跟常数一致，改回用实测量。
                        val v = if (bottom <= 0) 0
                        else (bottom - PANEL_REST_TOP_PX + margin).coerceAtLeast(0)
                        val hgt = extras?.getInt("hgt", 0) ?: 0
                        LiveReserve.onCardWinState(v, bottom, hgt)
                    }
                        else -> LiveReserve.onProbeState(extra, bottom, src)
                    }
                }
                return Bundle().apply { putInt("extra", extra) }
            }
            METHOD_LIVE_STATE -> {
                val extra = extras?.getInt(EXTRA_LIVE_EXTRA, 0) ?: 0
                val source = extras?.getString(EXTRA_LIVE_SOURCE).orEmpty()
                val dump = extras?.getString(EXTRA_LIVE_DUMP).orEmpty()
                main.post { LiveReserve.onHostLiveState(extra, source, dump) }
            }
            // dev-841：宿主 → App 直连推「状态栏明暗」（字色信号）。
            // 不改广播：后台广播会被排队/吞掉，binder 进来就落地。
            METHOD_TONE -> {
                val light = extras?.getBoolean(EXTRA_TONE_LIGHT, false) ?: false
                ToneSignal.setBar(light, "宿主直连")
                return Bundle().apply { putBoolean("ok", true) }
            }
            METHOD_EVENT -> {
                val event = extras?.getInt(EXTRA_EVENT, 0) ?: 0
                val duration = extras?.getLong(EXTRA_DURATION, 3000L) ?: 3000L
                val deadline = extras?.getLong(EXTRA_DEADLINE, 0L) ?: 0L
                // Provider.call 跑在 binder 线程，view 的 hide/动画必须回主线程
                main.post {
                    when (event) {
                        IslandBridge.CAPSULE_EVENT_SHOW -> CapsuleCountdown.remoteShow(duration, deadline)
                        IslandBridge.CAPSULE_EVENT_DOWN -> CapsuleCountdown.remoteTouchDown()
                        IslandBridge.CAPSULE_EVENT_UP -> CapsuleCountdown.remoteTouchUp(duration, deadline)
                        IslandBridge.CAPSULE_EVENT_COLLAPSE -> CapsuleCountdown.remoteCollapse()
                    }
                }
            }
            // dev-854：宿主 → App 的所有动作（同 action + 同 extras）走这条 binder 直连，
            // 由 IslandOverlayService 的 ack 分发入口执行（跟广播接收器同一个函数）；广播只做兜底。
            METHOD_ACTION -> {
                val uid = android.os.Binder.getCallingUid()
                val mine = android.os.Process.myUid()
                val ctx = context ?: return Bundle.EMPTY
                val pkgs = runCatching { ctx.packageManager.getPackagesForUid(uid) }
                    .getOrNull().orEmpty()
                val allowed = uid == mine || uid == 0 || uid == 1000 ||
                    pkgs.any { it == "com.android.systemui" || it == "android" }
                if (!allowed) return Bundle.EMPTY
                val ex = extras
                val action = ex?.getString(EXTRA_ACTION).orEmpty()
                if (ex == null || action.isEmpty()) return Bundle().apply { putBoolean("ok", false) }
                val intent = android.content.Intent(action).apply { putExtras(ex) }
                // 调用方已经过 allowed 校验（系统/自己）：按「可信系统来源」投递
                // （handleAckIntent 的 MINI_JUMP_ACK 分支按 sentFromUid==1000 放行）
                val ok = IslandOverlayService.dispatchHostAction(intent, 1000)
                return Bundle().apply { putBoolean("ok", ok) }
            }
        }
        return Bundle.EMPTY
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        val AUTHORITY: String = BuildConfig.APPLICATION_ID + ".capsuletimer"
        const val PATH = "event"
        const val METHOD_EVENT = "event"
        const val METHOD_LIVE_STATE = "live_state"

        /** 宿主探针 → App：实况卡片底边（0 = 没有展开的卡片）。binder 直连，同帧到。 */
        /** 大面板静止时的屏幕顶（px）：让位是在这个顶上叠加的 */
        private const val PANEL_REST_TOP_PX = 178

        /** 实况卡可见底边（15:36 截图实测 338），卡窗 params 底边不可靠，用它定值 */
        private const val CARD_VISUAL_BOTTOM_PX = 338

        const val METHOD_PROBE_STATE = "probe_state"
        const val EXTRA_PROBE_BOTTOM = "bottom"

        /** 探针角色：bar = SystemUI 状态栏窗；card = 卡片进程（Aicy）自己的窗 */
        const val EXTRA_PROBE_ROLE = "role"
        const val EXTRA_LIVE_EXTRA = "live_extra"
        const val EXTRA_LIVE_SOURCE = "live_source"
        const val EXTRA_LIVE_DUMP = "live_dump"
        const val METHOD_PANEL_EVENT = "panel_event"
        const val METHOD_REGISTER_SINK = "register_sink"
        const val METHOD_HOST_BIG_ACK = "host_big_ack"
        const val METHOD_HOST_BIG_EVENT = "host_big_event"
        const val METHOD_PANEL_GROUP_DRAG = "panel_group_drag"
        const val METHOD_PANEL_GROUP_RELEASE = "panel_group_release"
        /** dev-841：宿主 → App 直连推状态栏明暗（字色信号），不走广播 */
        const val METHOD_TONE = "tone"
        const val EXTRA_TONE_LIGHT = "tone_light"
        const val EXTRA_EVENT = "event"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_DEADLINE = "deadline"
        /** dev-854：宿主 → App 任意动作直连（同 action + 同 extras） */
        const val METHOD_ACTION = "action"
        const val EXTRA_ACTION = "__bridge_action"

        val URI: Uri = Uri.parse("content://$AUTHORITY")

        // dev-1335：SbSrc 心跳约每 200ms 一次，逐拍入环会冲掉进守护瞬间。
        // 这里只保留“首次/值变化”事件，并按 5s 输出分来源计数；不参与 sbVis 判定。
        private val sbLastValue =
            java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        private val sbIntervalCount =
            java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
        private val sbPidCmdline =
            java.util.concurrent.ConcurrentHashMap<Int, String>()
        private val sbAggLock = Any()
        private var sbAggAt = 0L

        private fun sbPkg(uid: Int, pkgs: Array<out String>?): String =
            pkgs?.firstOrNull() ?: "uid=$uid"

        private fun sbCmdline(pid: Int): String {
            if (pid <= 0) return ""
            sbPidCmdline[pid]?.let { return it }
            val cmd = runCatching {
                java.io.File("/proc/$pid/cmdline").readBytes()
                    .toString(Charsets.UTF_8)
                    .trimEnd('\u0000')
                    .replace('\u0000', ':')
                    .take(80)
            }.getOrDefault("")
            if (cmd.isNotBlank()) sbPidCmdline[pid] = cmd
            return cmd
        }

        fun logSbSource(
            decision: String,
            role: String,
            uid: Int,
            pkgs: Array<out String>?,
            visible: Boolean
        ) {
            val pkg = sbPkg(uid, pkgs)
            val pid = android.os.Binder.getCallingPid()
            val cmd = sbCmdline(pid)
            val detail = if (cmd.isNotBlank() && cmd != pkg) {
                "$role/$pkg|pid=$pid|$cmd"
            } else {
                "$role/$pkg|pid=$pid"
            }
            val stateKey = "$decision/$detail"
            val countKey = "$decision $role/$pkg"
            val prev = sbLastValue.put(stateKey, visible)
            sbIntervalCount.computeIfAbsent(countKey) {
                java.util.concurrent.atomic.AtomicLong(0)
            }.incrementAndGet()

            if (prev == null || prev != visible) {
                PullDiag.event(
                    "App", "SbSrc",
                    "$decision src=$detail sb=${if (visible) "1" else "0"}" +
                        if (prev == null) " first=1" else " change=1",
                    dedupeMs = 0L,
                    key = "sb-src-state:$stateKey:$visible"
                )
            }

            val now = android.os.SystemClock.elapsedRealtime()
            val agg = synchronized(sbAggLock) {
                if (now - sbAggAt >= 5000L) {
                    sbAggAt = now
                    sbIntervalCount.entries
                        .sortedBy { it.key }
                        .joinToString(" ") { "${it.key}=${it.value.getAndSet(0)}" }
                } else {
                    null
                }
            }
            if (!agg.isNullOrBlank()) {
                PullDiag.event("App", "SbCnt", "5s $agg", dedupeMs = 0L)
            }
        }
    }
}
