package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * P1：把 App 里真实的大胶囊行镜像到 SystemUI 宿主。
 *
 * 分工：
 *  - App 仍是权威：谁上屏、停多久、点了干什么、通知撤没撤，全在这里；
 *  - 宿主只负责画：一扇窗、1~4 行、逐行模糊、入场/退场/补位，手势和按钮回事件；
 *  - 注入开启且宿主确实在画时，App 那扇主窗会被调成不可见 + 不吃触摸，
 *    只留下量位、计时、状态机的作用（见 MediaIslandView.applyMirrorVisual）。
 *
 * 这里只做「攒一拍再发」：一次 show 里 syncWindowHeight 会被叫十几次，
 * 逐次发广播既浪费又能让宿主来回补位，所以统一 post 到下一帧、比签名、相同的丢掉。
 */
internal object HostBigMirror {

    data class Model(
        val yPx: Int,
        val widthPx: Int,
        val rows: List<HostBigRowState>,
        val badge: Int = 0,
        val mediaDocked: Boolean = false,
        val mediaLive: Boolean = false,
        /** App 整窗入场真正起跑的时刻（uptime）：宿主接过画面时按这个时刻续跑，而不是从 0 重播 */
        val enterAt: Long = 0L,
        /** 位置/尺寸调整页的示例：每拖一格都要立刻到位，不走 220ms 补位动画 */
        val adjust: Boolean = false,
        /** 横屏视频守护：宿主整组大胶囊按 30% 呈现且保持可点击 */
        val dim: Boolean = false,
        /** 这一拍的落位从哪来：实测窗 / 窗参数 / 配置直算——建窗那一拍是直算，最容易出跳 */
        val ySource: String = ""
    )

    private val handler = Handler(Looper.getMainLooper())
    private var revision = 0L
    private var lastSig = ""
    /** 上一拍打过的几何（yPx/宽），用于「行几何参考」去重 */
    private var lastGeoY = -1
    private var lastGeoW = -1
    private var posted = false
    private var hidePending: Runnable? = null
    /** 模型暂时为空（建窗/让位锁还没放行）时的短重试：每 48ms 补一拍，最多约 1.5 秒 */
    private var modelRetry: Runnable? = null
    private var modelRetryCount = 0
    private const val MODEL_RETRY_MS = 48L
    private const val MODEL_RETRY_MAX = 30
    /** dev-958：静默分支（为什么没发快照）的节流，1 秒最多记一条，别把 24 条链路刷满 */
    private var quietLogAt = 0L
    /** dev-958：模型空补拍耗尽只记一次（cancelModelRetry 时复位） */
    private var retryExhaustedLogged = false
    private var appContext: Context? = null
    private var provider: (() -> Model?)? = null
    /** 当前 provider 属于哪一个 MediaIslandView：重建实例后旧 provider 不能继续为宿主供数 */
    private var boundOwner: Any? = null
    /** 面板本身还开着吗（窗口在、没在收）：行级换手不该把宿主窗关掉 */
    private var stillOpen: (() -> Boolean)? = null
    private var dispatcher: ((String, String) -> Boolean)? = null

    private var failed = false
    /** 失败次数与时刻：一次抖动不该把注入判死；真画不出来就隔 3 秒再试一次 */
    private var failCount = 0
    private var failedAt = 0L
    /** 最近一帧真实模型：收窗的空快照要带上它的花状态，否则宿主会按自己那份过期 DockBus 判「没音乐」把花收掉 */
    private var lastModel: Model? = null
    private var lastAckRev = 0L
    private var lastAckAt = 0L
    private var lastAckPath = ""
    private var lastAckShown = false

    /** 宿主真在画 + 用户开了注入，两条都满足才算「接管」；宿主画不出来时自动退回 App 自绘 */
    fun active(context: Context): Boolean {
        // 注意：这里不再做「3 秒后自动重试」。那个重试会在一次展示的中途把写手从 App 切回宿主，
        // 15:59:31.23 App 已经拆出 3 个行窗，31.254 又「交给宿主画」，行窗只能右出再回主窗。
        // 退不退回只在「一局」的边界上定：这一局开始前失败过就整局交给 App，下一局（hideNow）再试。
        return !failed && runCatching {
            IslandPrefs.load(context).hostBigInject && IslandPrefs.hostInjected(context)
        }.getOrDefault(false)
    }

    /** 宿主回执：连续发了几版都没人认领，说明这层画不出来，赶紧退回 App 自绘 */
    fun noteAck(rev: Long, shown: Boolean, reason: String = "", path: String = "") {
        // 「宿主此刻在画」用的是记账前的旧回执：这一条要是 shown=false，它就是那个要防的假回执
        val hostOnScreen = liveDrawPath() == "host_big"
        lastAckRev = rev
        lastAckAt = SystemClock.uptimeMillis()
        lastAckPath = path
        lastAckShown = shown
        // "hidden" 是收起时主动回的正常回执，不是画不出来。
        // 以前把它当成失败，每次正常收窗都会把 P1 判死（07:15:40.100 那次）。
        if (shown) {
            // 有一次成功就立刻恢复：宿主能画，之前的失败只是抖动
            failCount = 0
            failed = false
            // dev-1114 §19.267：ACK 到达后立刻驱动一次 App 隐身/拆窗清理，
            // 不再等 App 自己 320ms 入场加果冻结束后的 mirrorTick，避免两套入场重叠。
            if (path == "host_big") {
                handler.post {
                    runCatching { BigCapsulePanelHost.peek()?.refreshHostMirror() }
                }
            }
            return
        }
        if (reason == "hidden") return
        // 1) 旧版本的回执不改判。中间已经发过更新的一版、宿主也回执过 shown=true，
        //    这时一条 rev 更小的 shown=false 晚到，不代表「宿主没画」。
        //    15:59:28.489/28.491 rev=7、rev=8 都 shown=true，紧接着 App 面板就整块亮起来，
        //    就是被这种迟到回执打回去的。
        if (rev < revision) return
        // 2) 宿主这一拍明确在屏上（1.6 秒内 shown=true path=host_big）：
        //    这条 shown=false 只可能是退场/重排途中打的，不能据此把写手抢回 App。
        if (hostOnScreen) return
        // 3) 真正的「没人认领」：连续两版才退回，单次多半是错位的一拍
        failCount += 1
        if (failCount >= 2) fail("宿主回执 shown=false reason=$reason ×$failCount")
    }

    fun isFailed(): Boolean = failed

    /** 最近一次回执距今多少毫秒；从没回过返回 Long.MAX_VALUE */
    fun lastAckAgoMs(): Long =
        if (lastAckAt <= 0L) Long.MAX_VALUE else SystemClock.uptimeMillis() - lastAckAt

    /**
     * 这一局（[since] 之后）宿主有没有真的画出来过。
     * App 只在它返回 true 时才把自己隐身——没有回执就保持可见，
     * 宿主挂了也不会出现「先空白 1.2 秒再弹回来」。
     */
    fun confirmedSince(since: Long): Boolean {
        if (!lastAckShown || lastAckPath != "host_big") return false
        if (lastAckAt < since) return false
        return SystemClock.uptimeMillis() - lastAckAt <= 1600L
    }

    private const val RETRY_MS = 3000L

    /**
     * 此刻这一屏是谁在画：只有「1.6 秒内收到 shown=true 且 path=host_big 的回执」才算宿主在画。
     * 其余一律算 App 自绘——包括开关开着但宿主没认领、回执失败退回、以及两次快照之间的空档。
     */
    fun liveDrawPath(): String {
        val fresh = SystemClock.uptimeMillis() - lastAckAt <= 1600L
        return if (fresh && lastAckShown && lastAckPath == "host_big") "host_big" else ""
    }

    /**
     * 诊断文本：画法 + 最近一次回执时间，测试台直接显示。
     * [mirroring] 是 App 主窗当前的隐身态：隐身了就算宿主通路，只是回执还没到，
     * 不能再报「App 在画」——那时 App 窗是透明的，屏上那枚只可能是宿主画的。
     */
    fun drawPathText(mirroring: Boolean): String {
        val path = liveDrawPath()
        val ago = if (lastAckAt > 0L) (SystemClock.uptimeMillis() - lastAckAt).toString() + "ms 前" else "无回执"
        return when {
            path == "host_big" -> "UI 注入（宿主在画）｜回执 $ago"
            mirroring -> "UI 注入（等回执 / App 窗已隐身）｜回执 $ago"
            else -> "API 自绘（App 在画）｜回执 $ago"
        }
    }

    fun resetFailure() {
        failed = false
        failCount = 0
        lastAckRev = 0L
        lastAckAt = 0L
    }

    private fun fail(reason: String) {
        if (failed) return
        failed = true
        failedAt = SystemClock.uptimeMillis()
        val ctx = appContext ?: return
        IslandTapDiag.recordEvent(ctx, "BIGINJ", "宿主大胶囊", "HostBigMirror", "退回 App 自绘：$reason")
        // 真失败：这一局改由 App 画，宿主那几扇行窗必须当场收掉。
        // 以前这里只把 failed 置真、刷一遍 App 面板，一句收窗的话都没给宿主：
        // 宿主窗原样停在屏上，App 又被 mirrorTick 的「保持宿主画」拦住，
        // 结果失败之后两边都不画（或两套像素叠在同一排）。poke 在 !active 时发的就是空快照收窗。
        runCatching { poke(ctx) }
        // 让正在屏上的大胶囊当场换回可见，别留一扇透明的空窗
        runCatching { BigCapsulePanelHost.peek()?.refreshHostMirror() }
    }

    fun bind(
        owner: Any,
        ctx: Context,
        provider: () -> Model?,
        stillOpen: (() -> Boolean)? = null,
        dispatcher: (String, String) -> Boolean
    ) {
        boundOwner = owner
        this.stillOpen = stillOpen
        appContext = ctx.applicationContext ?: ctx
        this.provider = provider
        this.dispatcher = dispatcher
    }

    fun isBoundTo(owner: Any): Boolean = boundOwner === owner && provider != null

    /** 旧实例销毁时解绑：避免 HostBigMirror.poke 仍调用已销毁实例的模型提供者 */
    fun unbind(owner: Any) {
        if (boundOwner !== owner) return
        boundOwner = null
        provider = null
        stillOpen = null
        dispatcher = null
        cancelPendingHide()
        cancelModelRetry()
    }

    /** 状态变了：下一帧统一发一次（同一帧内多次调用只发一条） */
    /** 有没有人绑过模型提供者（没有大胶囊窗时 poke 会发空快照，必须拦住） */
    fun bound(): Boolean = provider != null

    fun poke(context: Context) {
        // dev-1299：面板下拉/实况展开期间不让宿主镜像把大胶囊重新推回屏上
        if (CapsuleInterruptHold.active()) {
            cancelPendingHide()
            cancelModelRetry()
            if (lastSig.isNotEmpty() || hidePending != null) {
                lastSig = ""
                postHide(context)
            }
            quietNote(context, "poke 未发：面板/实况展开保持退场（${CapsuleInterruptHold.stateText()}）")
            return
        }
        if (!active(context)) {
            // 关掉开关时要把宿主那扇窗收掉，否则它会一直停在屏上
            cancelModelRetry()
            if (lastSig.isNotEmpty()) {
                lastSig = ""
                postHide(context)
            }
            // dev-958：以前这里静默返回，诊断里看不出「poke 了但没发」
            quietNote(context, "poke 未发：active=false（${inactiveWhy(context)}）")
            return
        }
        appContext = context.applicationContext ?: context
        if (posted) return
        // 这一局宿主还一帧没画过：立刻发，不等 24ms 合批（合批是给"同一帧改十次"用的，
        // 首帧多等一拍纯属浪费）。发过之后 lastSig 非空，后续更新照旧合批。
        if (lastSig.isEmpty() && hidePending == null) {
            flush()
            return
        }
        posted = true
        handler.postDelayed({ posted = false; flush() }, 24L)
    }

    fun dispatch(row: String, event: String): Boolean =
        // dev-958：row=diag 是宿主回传的失败诊断（不是行事件），不进行点击分发，只留链路记录
        if (row == "diag") false
        else runCatching { dispatcher?.invoke(row, event) == true }.getOrDefault(false)

    /** dev-958：诊断用——为什么 active=false（开关关 / 宿主没接管 / 已判失败） */
    private fun inactiveWhy(context: Context): String {
        val pref = runCatching { IslandPrefs.load(context).hostBigInject }.getOrDefault(false)
        val host = runCatching { IslandPrefs.hostInjected(context) }.getOrDefault(false)
        return "开关=${if (pref) "开" else "关"} 宿主接管=$host 已判失败=$failed"
    }

    /** dev-958：静默分支的链路记录，带 1 秒节流 */
    private fun quietNote(ctx: Context, msg: String) {
        val now = SystemClock.uptimeMillis()
        if (now - quietLogAt < 1000L) return
        quietLogAt = now
        runCatching {
            IslandTapDiag.recordEvent(ctx, "BIGINJ", "宿主大胶囊", "HostBigMirror", msg)
        }
    }

    private fun postHide(context: Context, fade: Boolean = false) {
        cancelModelRetry()
        val ctx = appContext ?: context.applicationContext ?: context
        val m = lastModel
        // 收起快照里的媒体态取当下 DockBus，而不是上一帧展示模型：横滑暂停先清了 DockBus，
        // 若仍带旧 live=true，宿主 showFlowerOnly 会把花重画回音乐盒，拖到下一次轮询才切应用盒。
        val snap = HostBigSnapshot(
            ++revision, false, 0, 0, emptyList(),
            badge = m?.badge ?: 0,
            mediaDocked = DockBus.mediaDocked,
            mediaLive = DockBus.musicLive,
            exitFade = fade
        )
        // 收起也是一帧：发送时刻要跟着刷新，否则 ACK 日志会拿上一帧的时刻算，
        // 出现「收起回执 +9973ms」这种假延迟
        lastSendAt = SystemClock.uptimeMillis()
        FlowerLoopDiag.event(
            "Big", "发收起",
            "rev=${snap.revision} fade=$fade b=${snap.badge} d=${snap.mediaDocked} l=${snap.mediaLive}",
            dedupeMs = 300L
        )
        runCatching { IslandBridge.hostBigSnapshot(ctx, snap) }
    }

    /** 明确要收（用户收起 / 整组到点 / 点开播放器）：立刻发，不等那 220ms 观察窗 */
    fun hideNow(context: Context, fade: Boolean = false) {
        cancelPendingHide()
        cancelModelRetry()
        if (lastSig.isEmpty() && hidePending == null) {
            // 这一局本来就是 App 在画（宿主一次都没接过）：没有快照可收，但一局结束同样要清失败标记，
            // 否则 failed 一直挂着，下一局永远不会再试宿主，注入就变成永久关闭。
            failed = false
            failCount = 0
            return
        }
        failed = false
        failCount = 0
        lastSig = ""
        postHide(context, fade)
    }

    /** 空模型不立刻收窗，留 220ms 观察窗；行回来就把这次收窗撤掉 */
    private fun scheduleHide(ctx: Context) {
        if (hidePending != null) return
        val r = Runnable {
            hidePending = null
            val again = runCatching { provider?.invoke() }.getOrNull()
            if (again != null && again.rows.isNotEmpty()) {
                // 假空：行又回来了，按新模型正常发
                FlowerLoopDiag.event("Big", "假空恢复", "rows=${again.rows.size}", dedupeMs = 300L)
                flushModel(ctx, again)
                return@Runnable
            }
            if (lastSig.isNotEmpty()) {
                FlowerLoopDiag.event("Big", "空模计时收", "220ms", dedupeMs = 300L)
                lastSig = ""
                postHide(ctx)
            }
        }
        hidePending = r
        handler.postDelayed(r, 220L)
    }

    private fun cancelPendingHide() {
        hidePending?.let { handler.removeCallbacks(it) }
        hidePending = null
    }

    private fun cancelModelRetry() {
        modelRetry?.let { handler.removeCallbacks(it) }
        modelRetry = null
        modelRetryCount = 0
        retryExhaustedLogged = false
    }

    private fun scheduleModelRetry(ctx: Context) {
        if (modelRetry != null) return
        if (modelRetryCount >= MODEL_RETRY_MAX) {
            // dev-958：以前耗尽后静默停掉，诊断里什么都没有；这里补一条
            if (!retryExhaustedLogged) {
                retryExhaustedLogged = true
                quietNote(ctx, "模型空补拍耗尽：$MODEL_RETRY_MAX 次（约 ${MODEL_RETRY_MAX * MODEL_RETRY_MS}ms）仍未发快照")
            }
            return
        }
        modelRetryCount++
        val r = Runnable {
            modelRetry = null
            if (hidePending == null) flush()
        }
        modelRetry = r
        handler.postDelayed(r, MODEL_RETRY_MS)
    }

    private fun flush() {
        val ctx = appContext ?: return
        if (!active(ctx)) {
            cancelModelRetry()
            if (lastSig.isNotEmpty()) {
                lastSig = ""
                postHide(ctx)
            }
            // dev-958：以前静默返回
            quietNote(ctx, "flush 未发：active=false（${inactiveWhy(ctx)}）")
            return
        }
        val model = runCatching { provider?.invoke() }.getOrNull()
        if (model == null) {
            // 面板还开着（只是这一拍在摘行/补位/切窗，行暂时是空的）：
            // 绝不能据此给宿主发空快照。18:08:30.765 摘掉音乐行那一拍模型为空，
            // 787 宿主就收到空快照收起、829 又因为下载行回来重新在屏——
            // 42ms 里一次"收起→弹出"，肉眼就是闪一下，而且回执 shown=false 会把 App 面板点亮。
            // 整块收窗有 hideNow()，不必靠空模型兜底。
            // 但也不能只等下一次外部 poke：15:18:34 首拍落在建窗中途/让位锁上，
            // 之后没有新刷新就永远不会再发，宿主一直空着。这里短重试补拍。
            if (runCatching { stillOpen?.invoke() == true }.getOrDefault(false)) {
                // dev-958：开始补拍记一条（整串补拍只记第一次）
                if (modelRetry == null && modelRetryCount == 0) {
                    quietNote(ctx, "模型为空→开始补拍 ${MODEL_RETRY_MS}ms×$MODEL_RETRY_MAX")
                }
                scheduleModelRetry(ctx)
                return
            }
            // 面板已关：清掉任何残余补拍，避免关闭后还空转（45.172 flush 未发…补拍=…）
            val retried = modelRetryCount
            cancelModelRetry()
            // 已经发过空快照（hideNow 会把 lastSig 清空），或这一局曾经发过真实模型后收窗：
            // 后续迟到的 poke 直接静默返回，不再刷「flush 未发」也不再排补拍
            if (lastSig.isEmpty()) {
                if (lastModel == null) {
                    // dev-958：这条以前静默 return——「模型空 + 面板已关 + 从没发过」= 宿主这边永远空白
                    quietNote(ctx, "flush 未发：模型为空且面板已关（stillOpen=false lastSig=空 补拍=${retried}次）")
                }
                return
            }
            // 行全没了 = 面板整块收掉，但先等 220ms 再收：
            // 补位/切行/下载挂回的瞬间会有一拍「一行都没有」，立刻发空快照
            // 宿主就会「收起 → 58ms 后又弹出」（07:09:48.430→48.488 那一闪）。
            scheduleHide(ctx)
            return
        }
        cancelPendingHide()
        flushModel(ctx, model)
    }

    private fun flushModel(ctx: Context, model: Model) {
        cancelModelRetry()
        lastModel = model
        // 行几何参考：App 这一侧认的行高/落位，和宿主「宿主行几何」那条对着看。
        // 只在 y 或宽变化时打，避免每帧刷屏。
        if (model.yPx != lastGeoY || model.widthPx != lastGeoW) {
            lastGeoY = model.yPx
            lastGeoW = model.widthPx
            val d = ctx.resources.displayMetrics.density
            runCatching {
                IslandTapDiag.recordEvent(
                    ctx, "BIGINJ", "行几何参考", "HostBigMirror",
                    "yPx=${model.yPx} 宽=${model.widthPx} 源=${model.ySource} 行高=" +
                        "${(CapsuleSwipe.ROW_H_DP * d).toInt()}px(${CapsuleSwipe.ROW_H_DP}dp) " +
                        "槽距=${(RowMetrics.SLOT_DP * d).toInt()}px(${RowMetrics.SLOT_DP}dp) 密度=$d"
                )
            }
        }
        val snap = HostBigSnapshot(
            revision = ++revision,
            visible = true,
            yPx = model.yPx,
            widthPx = model.widthPx,
            rows = model.rows,
            badge = model.badge,
            mediaDocked = model.mediaDocked,
            mediaLive = model.mediaLive,
            enterAtUptimeMs = model.enterAt,
            adjust = model.adjust,
            dim = model.dim,
            // P1 不给宿主到点兜底：收窗只由 App 的 CapsuleCountdown 决定，
            // 宿主再按自己那套 5 秒收一次会和 App 的整组计时错开，出现「App 以为还在、宿主已经飞走」。
            deadlineUptimeMs = 0L
        )
        val sig = buildString {
            append(model.yPx).append('/').append(model.widthPx).append('/').append(model.badge)
            append('/').append(model.mediaDocked).append('/').append(model.mediaLive)
            append('/').append(if (model.adjust) "adj" else "")
            append('/').append(if (model.dim) "dim" else "")
            model.rows.forEach { r ->
                append('|').append(r.key).append(',').append(r.type).append(',')
                append(r.pkg).append(',').append(r.title).append(',').append(r.subtitle).append(',')
                append(r.trailing).append(',').append(r.count).append(',').append(r.playing)
                append(',').append(r.canPrev).append(',').append(r.canNext)
                append(',').append(r.progress).append(',').append(r.answered)
                append(',').append(r.speakerOn).append(',').append(r.startedAtUptime)
                append(',').append(r.status).append(',').append(r.canAnswer).append(',').append(r.canEnd)
                append(',').append(r.timerText)
                append(',').append(System.identityHashCode(r.art))
            }
        }
        if (sig == lastSig) return
        if (lastSig.isEmpty()) {
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigMirror",
                "首帧快照 rev=$revision 行=${model.rows.size} " +
                    "通道=${if (HostBigDirect.available()) "直连" else "广播兜底"} " +
                    "入场推迟=${(model.enterAt - SystemClock.uptimeMillis()).coerceAtLeast(0L)}ms " +
                    "App侧=${if (arriveAt > 0L) SystemClock.uptimeMillis() - arriveAt else -1}ms"
            )
        }
        lastSig = sig
        lastSendAt = SystemClock.uptimeMillis()
        lastSentRevision = snap.revision
        lastRowCount = model.rows.size
        FlowerLoopDiag.event(
            "Big", "发展开",
            "rev=${snap.revision} rows=${model.rows.size} y=${model.yPx} w=${model.widthPx} b=${model.badge} d=${snap.mediaDocked} l=${snap.mediaLive}",
            dedupeMs = 300L,
            dedupeKey = "show:${model.rows.size}:${model.badge}:${snap.mediaDocked}:${snap.mediaLive}:${model.yPx}:${model.widthPx}"
        )
        runCatching { IslandBridge.hostBigSnapshot(ctx, snap) }.onFailure {
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigMirror",
                "发快照失败 rev=${snap.revision} 行=${model.rows.size}：${it.message.orEmpty().take(40)}"
            )
        }
        // 1.2 秒内没人回执：这条链是断的（宿主没注入 / 广播被拦），别让屏幕空着。
        // 只对「在屏」快照做这个判定：收起快照（visible=false）宿主按约定不回 ACK，
        // 拿它去判会把每一次正常收起都误判成注入失败，P1 直接永久失效。
        lastSnapVisible = snap.visible
        if (snap.visible) startAckWatch()
    }

    /**
     * 回执看门狗（用户定，2026-12-09）：回执只用来判断故障。
     * 600ms 没回执算失败一次，连续两次（共 1.2 秒）才回落 App 自绘。
     * 同一时刻只挂一个计时：几版快照连着发时不能各挂各的，否则两个失败会在几十毫秒内叠满，
     * 实际不到 1.3 秒就回落，和「失败两次」对不上。
     */
    private var ackWatchRunning = false
    private var ackWatchBaseRev = 0L
    /** 最近一次真正发出去的 revision：revision 在去重时也会自增，不能拿它当判据 */
    private var lastSentRevision = 0L
    /** 最近一次发出的快照是不是「在屏」：收起之后不再计时，正常收窗不能被判成故障 */
    private var lastSnapVisible = false

    private fun startAckWatch(delayMs: Long = 600L) {
        if (ackWatchRunning) return
        ackWatchRunning = true
        ackWatchBaseRev = lastAckRev
        handler.postDelayed({ checkAckWatch() }, delayMs)
    }

    private fun checkAckWatch() {
        ackWatchRunning = false
        if (!lastSnapVisible) return
        // 计时期间又发了新一版：从那一版起重新给足 600ms
        val remain = 600L - (SystemClock.uptimeMillis() - lastSendAt)
        if (remain > 0L) {
            startAckWatch(remain)
            return
        }
        // 判据用「真正发出去的那一版」：lastAckRev 覆盖它才算有回执。
        // 以前比的是 ackWatchBaseRev，赶上回执先到、计时后挂，同一版会被判成两次无回执。
        if (lastAckRev >= lastSentRevision) return
        failCount += 1
        // 用户定：600ms 判一次，连续两次（1.2 秒）才回落 App 自绘
        if (failCount >= 2) {
            fail("连续 $failCount 次 600ms 无回执（共 1.2s）已发=$revision 最近回执=${lastAckRev}")
            return
        }
        val ctx = appContext
        if (ctx != null) runCatching {
            IslandTapDiag.recordEvent(
                ctx, "BIGINJ", "宿主大胶囊", "HostBigMirror",
                "600ms 无回执 第 $failCount 次（再有一次、共 1.2s 回落 App 自绘）已发=$revision 最近回执=${lastAckRev}"
            )
        }
        startAckWatch()
    }

    private var lastSendAt = 0L
    private var lastRowCount = 0

    fun stats(): String = "rev=$revision 行=$lastRowCount 最近=${lastSendAt}"

    /**
     * dev-958：诊断串——「写手=宿主、App 隐身、宿主没画」时看这一行就能定位卡在哪一步：
     * 武装/隐身态、绑定、失败、lastSig 空否、最近一次发送的 rev 与距今、最近 ACK 的 rev/shown/path/距今、
     * 模型空补拍次数、有没有待发的 hide/pending。
     */
    fun diagText(armed: Boolean, mode: Boolean): String {
        val now = SystemClock.uptimeMillis()
        val ack = if (lastAckAt <= 0L) "从未回执"
        else "rev=$lastAckRev shown=$lastAckShown path=${lastAckPath.ifBlank { "none" }} ${now - lastAckAt}ms前"
        val send = if (lastSendAt <= 0L) "未发过"
        else "rev=$lastSentRevision ${now - lastSendAt}ms前 visible=$lastSnapVisible"
        return buildString {
            append("写手=").append(
                when {
                    mode -> "宿主(App隐身中)"
                    armed -> "宿主(已武装未隐身)"
                    else -> "App"
                }
            )
            append(" ｜ 已判失败=").append(failed).append("(失败次=$failCount)")
            append(" ｜ 绑定=").append(if (provider != null) "是" else "否")
            append(" ｜ 归属=").append(when {
                boundOwner == null -> "无"
                boundOwner === BigCapsulePanelHost.peek() -> "当前实例"
                else -> "旧实例"
            })
            append(" ｜ lastSig=").append(if (lastSig.isEmpty()) "空" else "有(${lastSig.length}字)")
            append(" ｜ 最近发送=").append(send)
            append(" ｜ 最近ACK=").append(ack)
            append(" ｜ 补拍=").append(modelRetryCount).append("/").append(MODEL_RETRY_MAX)
            append(" ｜ 待收=").append(if (hidePending != null) "有" else "无")
            append(" ｜ pending=").append(if (posted) "有" else "无")
        }
    }

    /** 这一局第一条消息到达 App 的时刻：用来量 App 侧"建窗 + 攒模型"花了多久 */
    private var arriveAt = 0L

    /** 消息/通话/下载进 App 的入口打点：一局只记第一次 */
    fun arrive() {
        if (lastSig.isEmpty() && hidePending == null) arriveAt = SystemClock.uptimeMillis()
    }

    /** 距最近一次发快照过了多少毫秒：回执日志用它算"宿主多快画出来" */
    fun sinceLastSendMs(): Long =
        if (lastSendAt <= 0L) -1L else SystemClock.uptimeMillis() - lastSendAt
}
