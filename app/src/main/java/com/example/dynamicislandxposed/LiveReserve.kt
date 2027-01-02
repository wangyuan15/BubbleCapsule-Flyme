package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.view.WindowManager
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 实况通知占用高度统计。
 *
 * 问题：Flyme 的实况胶囊画在状态栏那一条，而我们的自绘胶囊默认 `y = 8dp`（也在状态栏里），
 * 两者直接叠在一起——实况卡上的「右转 61 米」会被我们的胶囊压住一半。
 *
 * 做法：我们是 NotificationListener，手里有全量 `activeNotifications`，
 * 数一下「真正画着」的实况条数（`notification.live.capsuleStatus == 1`），
 * 折算成像素交给 [MediaIslandView]，落位时整体下移这么多。
 *
 * 为什么不用「我们发了实况」来当开关：外卖、计时器、别的音乐 App 的实况一样会占位置，
 * 按通知统计才不会被别的应用挤到。
 */
object LiveReserve {

    private const val TAG = "DynamicIsland"

    /**
     * 让位高度硬上限（dp）。实况卡片是贴在状态栏下面的一条，实测约 78dp 一行，
     * 展开态撑死两三行。超过这个数说明量到的不是卡片而是满屏装饰层（通知面板、手势区），
     * 必须拦下来——08:10 那次 2316px 的误判把胶囊推到了屏幕中间。
     */
    private const val MAX_AVOID_DP = 220

    /** 当前实况条数（0 = 没有实况，按用户设置的原位落） */
    @Volatile
    var rows: Int = 0
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** 诊断用的应用上下文（记时间链用；只在 refresh/px 被调用时更新） */
    @Volatile
    private var appCtx: android.content.Context? = null

    /** 「让位值没订阅者」这条最多 3 秒记一次 */
    private var lastOrphanAt = 0L

    fun observe(block: () -> Unit) {
        if (!listeners.contains(block)) listeners.add(block)
    }

    fun unobserve(block: () -> Unit) {
        listeners.remove(block)
    }

    /** 诊断：当前有几个消费者。0 = 没人取，让位再多也不会动 */
    fun consumerCount(): Int = listeners.size

    /** 最近一次状态栏实测高度（px）= `currentWindowMetrics` 的 statusBars inset */
    @Volatile
    var insetsPx: Int = -1
        private set

    /** 最近一次采样时间，诊断里标「什么时候量的」 */
    @Volatile
    var insetsAt: Long = 0L
        private set

    /** 最近一次让位实际取了哪个值 / 从哪来（诊断用） */
    @Volatile
    var lastSource: String = "还没算"
        private set

    @Volatile
    var lastPx: Int = 0

    /** 让位测试：非 0 时直接用它当让位值，用来单独验证「消费端会不会动」 */
    @Volatile var forcedPx: Int = 0

    fun setForced(px: Int) {
        forcedPx = px
        notifyChanged()
    }

    /** 无占位起点（elapsedRealtime），用来做断档退避 */
    private var noLiveSince: Long = 0L

    /** 宿主回告的待定值：连续两次一致且站稳 250ms 才认 */
    private var hostPending: Int = -1
    private var hostPendingAt: Long = 0L
        private set

    /**
     * 最近一次让位值**变化**的时刻（墙钟）。
     *
     * 卡片经常只亮一两秒，等用户腾出手去抓诊断，值早就归零了，只能看到「采用=0px」。
     * 记下最后一次变化的时间，事后抓也能对账：卡片那几秒到底让了没有。
     */
    @Volatile
    var lastPxAt: Long = 0L
        private set

    /** 让位变化史：每次真的变了记一条「HH:mm:ss 值 来源」，收起时能回看展开那几秒到底给了多少 */
    private val pxHist = ArrayList<String>(10)
    private val pxFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    fun changeHistoryText(): String = synchronized(pxHist) {
        if (pxHist.isEmpty()) "无" else pxHist.joinToString(" ； ")
    }

    /** 所有改让位值的唯一入口：只有真的变了才盖时间戳；tag 是「谁算出来的」，让位史里带出来 */
    private fun assignPx(rawValue: Int, tag: String = ""): Int {
        // 最后一道闸：实况卡最高也就 330px，超过 220dp 的让位一定是量错了
        // （13:10 实测冒出过 1325px，胶囊直接被推到屏幕中间）。
        val d = appCtx?.resources?.displayMetrics?.density ?: 2.75f
        val cap = (MAX_AVOID_DP * d).toInt()
        val value = if (rawValue > cap) {
            lastSource = "量到 ${rawValue}px 超过上限 ${cap}px，判为满屏/误测，不让位"
            0
        } else rawValue.coerceAtLeast(0)
        if (value == 0 && lastPx != 0 && probeShadeOffAt > 0L) {
            lastBackDetectMs = android.os.SystemClock.elapsedRealtime() - probeShadeOffAt
            probeShadeOffAt = 0L
        }
        val wasPositive = lastPx > 0
        if (value != lastPx) {
            lastPx = value
            lastPxAt = System.currentTimeMillis()
            synchronized(pxHist) {
                val who = if (rawValue > cap) "超上限" else tag
                pxHist.add("${pxFmt.format(java.util.Date(lastPxAt))} ${value}px${if (who.isBlank()) "" else " $who"}")
                while (pxHist.size > 8) pxHist.removeAt(0)
            }
        }
        val nowPositive = value > 0
        if (wasPositive != nowPositive) {
            val cb = onLiveExpandedChanged
            if (cb != null) rowHandler.post { runCatching { cb(nowPositive) } }
        }
        return value
    }

    /** 诊断：最近一次让位变化「值@时刻」，从没变过就写无记录 */
    fun lastChangeText(): String {
        if (lastPxAt <= 0L) return "无记录"
        val t = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(lastPxAt))
        return "${lastPx}px@$t"
    }

    /** 宿主要不要按「实况弹窗」量（SystemUI 里的 LiveWindows 回过话就是 true） */
    @Volatile
    var hostReported: Boolean = false
        private set

    /** 宿主量到的弹窗压下来多少 px：0 = 实况没展开（只有状态栏里那颗胶囊） */
    @Volatile
    var hostExtraPx: Int = 0
        private set

    /** 宿主判断的「实况是否展开」：高度超过状态栏即算展开 */
    @Volatile
    var hostExpanded: Boolean = false
        private set

    /** 量的是哪扇窗（诊断用） */
    @Volatile
    var hostSource: String = "还没回"
        private set

    /** 宿主看到的候选窗列表（诊断用，一次列清） */
    @Volatile
    var hostDump: String = "还没回"
        private set

    /** 无障碍窗口表有没有在工作（服务没勾上时一直 false） */
    @Volatile
    var a11yReported: Boolean = false
        private set

    /** 无障碍量到的「实况卡片压下来多少 px」：0 = 没有这个卡片 */
    @Volatile
    var a11yExtraPx: Int = 0
        private set

    @Volatile
    var a11ySource: String = "还没跑"
        private set

    @Volatile
    var a11yDump: String = "还没跑"
        private set

    /**
     * 「卡片进程」探针：桌面那张实况卡不在 SystemUI 的窗里
     *（12-12 07:41 截图：980×208 @(50,122)，SystemUI 那 25 扇窗一扇都对不上），
     * 所以另外在画它的进程（Aicy 建议）里装一份同样的量法。
     * 两边各报各的，取大的：谁真看见卡听谁的，不会被另一边的 0 清掉。
     */
    @Volatile
    private var cardExtraPx = -1
    @Volatile
    private var cardBottomPx = -1
    @Volatile
    private var cardAt = 0L
    @Volatile
    private var cardSource = "还没回"

    fun cardFresh(): Boolean =
        cardAt > 0L && android.os.SystemClock.elapsedRealtime() - cardAt < 1500L

    /** Aicy 那条探针有没有活着（发过 hello 就算活） */
    @Volatile private var cardBottomSeenAt = 0L

    /** Aicy 那条通道到底量到过正值没有：只报 0 的话不能让它挡住 SystemUI 的判据 */
    @Volatile private var cardEverMeasured = false

    /**
     * 卡片在不在屏：只认 Aicy 自己报的「卡片底 > 0」。
     *
     * 20:00 全窗实测把载体钉死了：点开实况中心时多出来的那扇窗叫
     * `com.meizu.suggestion_floatball`，19:19:38 没有、19:19:43 有 —— 卡片是 Aicy
     * 用 SurfaceControlViewHost 托管的浮窗，压根不在 SystemUI 的进程里，
     * 所以之前所有在 SystemUI 侧量的高窗、视层、触层都对不上。
     * 心跳 500ms 一次，800ms 没量到就归零，这里再留 900ms 余量防抖。
     */
    fun aicyCardOnScreen(): Boolean {
        if (cardBottomPx > 0) return true
        return cardBottomSeenAt > 0L &&
            android.os.SystemClock.elapsedRealtime() - cardBottomSeenAt < NO_LIVE_HOLD_MS
    }

    /** Aicy 进程里的探针装上了没有（装载时发一次回执） */
    @Volatile
    var cardProbeAlive: Boolean = false
        private set

    fun onCardProbeHello() {
        cardProbeAlive = true
    }

    /** 系统框架里的 WindowState 探针装上了没有 */
    @Volatile
    var wmProbeAlive: Boolean = false
        private set

    @Volatile
    private var wmNote = "还没回"

    @Volatile
    private var wmNoteAt = 0L

    fun onWmProbeHello() {
        wmProbeAlive = true
    }

    // ── 2005 卡窗：SystemUI 自己那扇 ty2005（小卡 395x119、导航提示 880x182 都是它）。
    // 通知会每秒撤了重发、还会断 6 秒，但卡要是还在屏上，让位就不能回零 —— 这条比通知硬。
    @Volatile
    private var win2005Bottom = 0

    @Volatile
    private var win2005At = 0L

    /** SystemUI 实测到的通知行底边（卡的真实可视底），0=这一拍没有卡 */
    @Volatile
    private var cardRowBottom = 0

    @Volatile
    private var cardRowAt = 0L

    private val rowHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** 状态栏窗高度：卡在屏时 2400/495，收起回 84。屏幕信号，不受 2040 副本重建影响 */
    @Volatile
    private var cardRowBarH = 0

    /** 栏窗这一局里撑高过（>200）。撑高过才允许用「落回 84」当收起信号
     *  —— 06:07 实测证伪：栏窗撑高发生在卡出现前 12 秒（是大面板/胶囊动画容器撑的），
     *  跟卡收起不是同一件事，这条判据已撤出主链路，字段只留诊断。 */
    @Volatile
    private var barWasHigh = false

    /** 栏窗第一次掉到 ≤200 的时刻。收起动画里栏窗会在 2400/84 之间跳，
     *  必须连续 300ms（≈两拍推送）都在低位才算真收起，否则让位一秒翻四次。 */
    @Volatile
    private var barLowAt = 0L

    /** 通知面板窗(ty2040)最后一次上报：1=在屏 0=不在屏 -1=没报过。卡就画在这扇窗里 */
    @Volatile
    private var cardRowShade = -1

    @Volatile
    private var cardRowShadeAt = 0L

    private fun shadeFresh(): Boolean =
        cardRowShadeAt > 0 && android.os.SystemClock.elapsedRealtime() - cardRowShadeAt < 1500L

    private fun shadeOn(): Boolean = cardRowShade == 1

    /**
     * dev-960：状态栏/通知面板此刻是不是被下拉展开（ty2040 面板窗在屏）。
     * 和实况卡片让位读的是同一份状态（SystemUI 进程 LiveCardProbe 的 shadeVis）。
     * dev-963：放行判据带 2.5s 新鲜期——探针在屏期间每 500ms 推心跳续命（下拉停着时一直为真）；
     * 收起翻转必推（scanShadeRow / shadeTick 都会推）；信号断更或卡在旧值 → 过期自动不再放行。
     * 下方 cardGone 等读 cardRowShade 的持久语义不受影响（它们直接读 cardRowShade）。
     */
    fun shadeExpanded(): Boolean =
        cardRowShade == 1 &&
            android.os.SystemClock.elapsedRealtime() - cardRowShadeAt < 2500L

    /** dev-1338：宿主最近一次推送的 shade 原始电平；-1=未知，0=窗不在屏，1=窗在屏。 */
    fun isShadeRawOpen(): Boolean = cardRowShade == 1

    /**
     * dev-1338：面板系统进程前台保持用的宽限判断。
     * 展开中持续为真；收起动画/最后一拍后的 1.8s 内也允许 systemuitools 不扣退出计时。
     */
    fun guardPanelGestureActive(
        now: Long = android.os.SystemClock.elapsedRealtime(),
        closeGraceMs: Long = 1800L
    ): Boolean {
        val at = cardRowShadeAt
        if (at <= 0L) return false
        return when (cardRowShade) {
            1 -> true
            0 -> now >= at && now - at <= closeGraceMs
            else -> false
        }
    }

    // ---------------------------------------------------------------- dev-964：非 root 的「状态栏出来」信号
    //
    // 两个来源取 OR（都带 2.5s 新鲜期）：
    //   · statusBarShown：App 侧 WindowInsets 探针（StatusBarProbe，非 root 也走）报的 statusBars 可见；
    //   · sbProbeShown：root 时 SystemUI 探针（LiveCardProbe）报的 ty2000 状态栏窗可见。
    // 全屏沉浸态下拉状态栏条 / 通知面板时任一为真 → topPulled() → 守护放行显示胶囊盒。

    @Volatile
    private var statusBarShown = false

    @Volatile
    private var statusBarAt = 0L

    @Volatile
    private var sbProbeShown = false

    @Volatile
    private var sbProbeAt = 0L

    // dev-1336：宿主 ty2000/ty2040 几何摘要只用于 GuardBase 取证，不参与 topPulled 判定。
    @Volatile
    private var hostGeo2000 = "-"

    @Volatile
    private var hostGeo2040 = "-"

    @Volatile
    private var hostGeoAt = 0L

    // dev-1337：宿主 ty2000 状态栏内容链只读摘要，仅进 GuardBase/SbP 日志，不参与判定。
    @Volatile
    private var hostSbContent = "-"

    // dev-1339：SystemUI showTransient(statusBars) 递增序号；只产生一次性沿，不参与 topPulled 电平。
    @Volatile
    private var transientSbLastSeq = 0L

    // dev-1341：记录上一份 transient 序号所属的宿主进程代次；代次变了就允许序号从头计数。
    @Volatile
    private var transientSbLastGen = 0L

    @Volatile
    private var transientSbAt = 0L

    // dev-968：把「横屏那段到底有没有见过状态栏可见 / top 翻转」留下来，退出横屏后诊断也看得到
    @Volatile private var statusOnCount = 0
    @Volatile private var statusOffCount = 0
    @Volatile private var lastStatusOnElapsed = 0L
    @Volatile private var lastStatusOffElapsed = 0L
    @Volatile private var topFlipCount = 0
    @Volatile private var lastTopFlipElapsed = 0L
    @Volatile private var lastTopFlipOn = false

    private fun wallText(at: Long): String {
        if (at <= 0L) return "-"
        val wall = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() + at
        return java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(wall))
    }

    private fun ynPull(b: Boolean): String = if (b) "1" else "0"

    fun onStatusBarVisible(visible: Boolean) {
        val before = topPulled()
        val was = statusBarShown
        val now = android.os.SystemClock.elapsedRealtime()
        statusBarShown = visible
        statusBarAt = now
        if (visible && !was) {
            statusOnCount++
            lastStatusOnElapsed = now
        } else if (!visible && was) {
            statusOffCount++
            lastStatusOffElapsed = now
        }
        val after = topPulled()
        if (was != visible || before != after) {
            PullDiag.event(
                "App", "Ins",
                "vis=${ynPull(was)}→${ynPull(visible)} shade=${ynPull(shadeOn())} " +
                    "sb=${ynPull(sbProbeVisible())} top=${ynPull(before)}→${ynPull(after)}",
                dedupeMs = 60L,
                key = "ins:$was:$visible:$before:$after"
            )
        }
        if (before != after) {
            topFlipCount++
            lastTopFlipElapsed = now
            lastTopFlipOn = after
            onTopPulledFlip(after)
        }
    }

    fun onSbProbeVisible(visible: Boolean, source: String = "unknown") {
        val before = topPulled()
        val shadeBefore = shadeExpanded()
        val insBefore = statusBarVisible()
        val was = sbProbeShown
        val nowAt = android.os.SystemClock.elapsedRealtime()
        val prevAt = sbProbeAt
        val gapMs = if (prevAt > 0L) nowAt - prevAt else -1L
        sbProbeShown = visible
        sbProbeAt = nowAt
        val after = topPulled()
        val shadeAfter = shadeExpanded()
        val insAfter = statusBarVisible()
        // dev-1338：sb 电平没有 false→true，只是超过 2.5s 新鲜期后同值心跳续命，
        // 会让 topPulled() 先因过期变 false、再因续命变 true。守护侧不得把它当真实下拉沿。
        val staleHeartbeatRise = before == false && after == true &&
            was && visible && prevAt > 0L && nowAt - prevAt >= 2500L &&
            shadeBefore == shadeAfter && insBefore == insAfter &&
            !shadeAfter && !insAfter
        if (was != visible || before != after) {
            PullDiag.event(
                "App", "SbP",
                "src=$source vis=${ynPull(was)}→${ynPull(visible)} shade=${ynPull(shadeAfter)} " +
                    "ins=${ynPull(insAfter)} top=${ynPull(before)}→${ynPull(after)} " +
                    "gap=${gapMs}ms stale=${if (staleHeartbeatRise) "1" else "0"} " +
                    "sbC=[${hostSbContent}]",
                dedupeMs = 60L,
                key = "sbp:$source:$was:$visible:$before:$after:$staleHeartbeatRise"
            )
        }
        if (before != after) {
            topFlipCount++
            lastTopFlipElapsed = sbProbeAt
            lastTopFlipOn = after
            onTopPulledFlip(after, staleHeartbeatRise)
        }
    }

    fun onHostGeo(geo2000: String?, geo2040: String?) {
        val g0 = geo2000?.trim().orEmpty().take(70)
        val g4 = geo2040?.trim().orEmpty().take(70)
        if (g0.isEmpty() && g4.isEmpty()) return
        if (g0.isNotEmpty()) hostGeo2000 = g0
        if (g4.isNotEmpty()) hostGeo2040 = g4
        hostGeoAt = android.os.SystemClock.elapsedRealtime()
    }

    /** dev-1337：记录宿主状态栏内容链只读摘要（C/B 的 sh/a/ty/h），不参与判定。 */
    fun onSbContent(text: String?) {
        val t = text?.trim().orEmpty()
        if (t.isNotEmpty()) hostSbContent = t.take(54)
    }

    /**
     * dev-1339：主 SystemUI showTransient(statusBars) 递增序号到达。
     * 每次新序号视为一次新的轻拉状态栏手势；与 shade/top 电平无关，不要求先有收起沿。
     * dev-1341：gen 为宿主进程代次；重启后序号重新从小计数，代次变化即重置上一轮序号。
     */
    fun onTransientStatusBar(gen: Long, seq: Long) {
        if (gen != 0L && gen != transientSbLastGen) {
            transientSbLastGen = gen
            transientSbLastSeq = 0L
        }
        if (seq <= transientSbLastSeq) return
        transientSbLastSeq = seq
        transientSbAt = android.os.SystemClock.elapsedRealtime()
        PullDiag.event(
            "App", "TransientEdge",
            "gen=$gen seq=$seq top=${ynPull(topPulled())} shadeRaw=$cardRowShade " +
                "guard=${if (GameGuard.isSuppressed()) "1" else "0"}",
            dedupeMs = 60L,
            key = "trEdge:$gen:$seq"
        )
        val cb = onTransientStatusBarEdge
        if (cb != null) rowHandler.post { runCatching { cb(seq) } }
    }

    // ---------------- dev-969/971/973：下拉状态栏触发「可展示后显示胶囊盒 5 秒再自动隐藏」窗口 ----------------
    // 口径（§19.126，dev-978 修订）：状态栏条本身不算遮挡——只有通知面板完全展开或大胶囊在屏才暂停；
    //   · topPulled() 由假翻真（一次下拉动作）→ 进入「待展」态；
    //   · 只有「状态栏已收起(topPulled=false) 且 大胶囊不在屏」→ 才开始完整 5000ms 倒计时并刷新显示；
    //   · 倒计时中任意时刻被状态栏盖住或大胶囊让位 → 暂停扣时，条件恢复后续扣剩余；
    //   · 待展/暂停期间再次下拉 → 不叠加、不重置剩余；
    //   · 5000ms 可展示时间耗尽 → 关窗并通知隐藏；之后要先收起再下拉才会再次触发。
    private const val PULL_WINDOW_MS = 5000L
    // dev-983：状态栏可见/收起翻转后先等 500ms 稳定，再开始 5 秒倒计时并首次显示，
    // 避开下拉切换动画瞬间 Flyme 不提交 2038 可见性（仅首次起算前等，计时中翻转不暂停）
    private const val TOP_PULL_SETTLE_MS = 500L
    @Volatile private var pullWindowPending = false
    @Volatile private var pullWindowCounting = false
    @Volatile private var pullWindowPaused = false
    @Volatile private var pullWindowRemainMs = 0L
    @Volatile private var pullWindowLastTick = 0L
    @Volatile private var pullWindowTriggers = 0
    @Volatile private var lastPullWindowStart = 0L
    private val pullWindowHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun bigCapsuleOnScreen(): Boolean =
        runCatching { BigCapsulePanelHost.peek()?.hasWindow() == true }.getOrDefault(false)

    /** dev-978/dev-982：状态栏条可见不算遮挡；仅通知面板完全展开或大胶囊在屏时不可展示 */
    private fun pullDisplayable(): Boolean =
        !shadeExpanded() && !sbProbeVisible() && !bigCapsuleOnScreen()

    /** dev-983：距最近一次状态栏下拉/收起翻转是否已稳定（首次起算前等 500ms，避开切换动画） */
    private fun topPullSettled(): Boolean {
        val at = lastTopFlipElapsed
        return at <= 0L ||
            android.os.SystemClock.elapsedRealtime() - at >= TOP_PULL_SETTLE_MS
    }

    private val pullWindowTick = object : Runnable {
        override fun run() {
            if (!pullWindowPending) return
            val now = android.os.SystemClock.elapsedRealtime()
            val dt = if (pullWindowLastTick > 0L) (now - pullWindowLastTick).coerceAtLeast(0L) else 0L
            pullWindowLastTick = now
            if (!pullDisplayable()) {
                // 通知面板完全展开或大胶囊让位：不扣时；dev-977 同时通知守隐（同窗切透明，不撤窗）
                if (pullWindowCounting && !pullWindowPaused) {
                    pullWindowPaused = true
                }
            } else if (!pullWindowCounting) {
                // dev-983：首次可展示还要等状态栏状态稳定 500ms，避免下拉切换瞬间送显失败
                if (topPullSettled()) {
                    // 第一次满足「真正可展示」：完整 5 秒从这一刻起算，刷花显示
                    pullWindowCounting = true
                    pullWindowPaused = false
                    pullWindowRemainMs = PULL_WINDOW_MS
                }
            } else if (pullWindowPaused) {
                // 从暂停恢复，本拍不扣，下一拍开始扣；通知恢复显示（同窗切回可见）
                pullWindowPaused = false
            } else {
                pullWindowRemainMs -= dt
                if (pullWindowRemainMs <= 0L) {
                    expirePullWindow()
                    return
                }
            }
            pullWindowHandler.postDelayed(this, 100L)
        }
    }

    private fun armPullWindow(now: Long) {
        pullWindowPending = true
        pullWindowCounting = false
        pullWindowPaused = false
        pullWindowRemainMs = PULL_WINDOW_MS
        pullWindowLastTick = now
        pullWindowTriggers++
        lastPullWindowStart = now
        PullDiag.event(
            "App", "PullWin",
            "arm n=$pullWindowTriggers shade=${ynPull(shadeExpanded())} " +
                "ins=${ynPull(statusBarVisible())} sb=${ynPull(sbProbeVisible())}",
            dedupeMs = 100L
        )
        pullWindowHandler.removeCallbacks(pullWindowTick)
        pullWindowHandler.postDelayed(pullWindowTick, 100L)
        runCatching { onPullWindowArmed?.invoke() }
    }

    private fun expirePullWindow() {
        if (!pullWindowPending) return
        pullWindowPending = false
        pullWindowCounting = false
        pullWindowPaused = false
        pullWindowRemainMs = 0L
        pullWindowLastTick = 0L
        PullDiag.event("App", "PullWin", "expire", dedupeMs = 100L)
        pullWindowHandler.removeCallbacks(pullWindowTick)
    }

    private fun onTopPulledFlip(nowOn: Boolean, staleSbHeartbeatRise: Boolean = false) {
        val staleRise = staleSbHeartbeatRise && nowOn
        val now = android.os.SystemClock.elapsedRealtime()
        PullDiag.event(
            "App", "Top",
            "→${ynPull(nowOn)} shade=${ynPull(shadeExpanded())} ins=${ynPull(statusBarVisible())} " +
                "sb=${ynPull(sbProbeVisible())} shadeRaw=$cardRowShade barH=$cardRowBarH",
            dedupeMs = 60L,
            key = "top:$nowOn:$cardRowShade:$cardRowBarH"
        )
        if (nowOn && !pullWindowPending) {
            // 新一次下拉触发：进入待展态；dev-978 状态栏条本身可展示，除非面板完全展开/大胶囊在屏
            armPullWindow(now)
        }
        // 已有窗再次下拉：不重置、不叠加；ticker 视作不可展示自动暂停扣时
        // 实际 topPulled 翻转（下拉/收起）都要就地重排花窗避让
        runCatching { onTopPulledChanged?.invoke(nowOn, staleRise) }
    }

    /** dev-970：最近一次下拉触发时刻（wall 毫秒，给诊断筛该时段链路用；没触发过返回 0） */
    fun lastPullWallMs(): Long =
        if (lastPullWindowStart > 0L)
            System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() + lastPullWindowStart
        else 0L

    /** dev-969/971/973：5 秒窗诊断文本 */
    fun pullWindowDiag(): String {
        val state = when {
            !pullWindowPending -> "关"
            !pullWindowCounting -> {
                val shadeOpen = shadeExpanded() || sbProbeVisible()
                val waitStable = !topPullSettled()
                val why = when {
                    shadeOpen && waitStable -> "等通知面板收起+状态栏稳定"
                    shadeOpen -> "等通知面板收起"
                    bigCapsuleOnScreen() -> "等大胶囊收起"
                    waitStable -> "等状态栏稳定"
                    else -> "待启"
                }
                "待展($why)"
            }
            pullWindowPaused || !pullDisplayable() -> "暂停(剩${(pullWindowRemainMs.coerceAtLeast(0L) + 999) / 1000}s)"
            else -> "计时(剩${(pullWindowRemainMs.coerceAtLeast(0L) + 999) / 1000}s)"
        }
        return "$state 触发=${pullWindowTriggers}次" +
            (if (lastPullWindowStart > 0L) " 最近=${wallText(lastPullWindowStart)}" else "")
    }

    /** dev-968：探针统计（诊断用）——可见命中共几次、最近一次何时；topPulled 翻转次数与最近一次 */
    fun statusBarStatsText(): String =
        "可见命中=${statusOnCount}次/关=${statusOffCount}次" +
            (if (lastStatusOnElapsed > 0L) " 最近可见=${wallText(lastStatusOnElapsed)}" else "") +
            (if (lastStatusOffElapsed > 0L) " 最近关=${wallText(lastStatusOffElapsed)}" else "") +
            " ｜ top翻转=${topFlipCount}次" +
            (if (lastTopFlipElapsed > 0L)
                " 最近=${wallText(lastTopFlipElapsed)}(${if (lastTopFlipOn) "放行" else "收起"})"
            else "")

    private fun freshAt(at: Long): Boolean =
        at > 0L && android.os.SystemClock.elapsedRealtime() - at < 2500L

    fun statusBarVisible(): Boolean = statusBarShown && freshAt(statusBarAt)

    fun sbProbeVisible(): Boolean = sbProbeShown && freshAt(sbProbeAt)

    fun statusBarAgoMs(): Long =
        if (statusBarAt > 0L) android.os.SystemClock.elapsedRealtime() - statusBarAt else -1L

    /** 守护中「顶部被下拉」的统一放行信号：通知面板 2040 在屏 ‖ 状态栏可见（Insets / 探针） */
    fun topPulled(): Boolean = shadeExpanded() || statusBarVisible() || sbProbeVisible()

    /** dev-1335：进入守护瞬间的只读基线，用来区分“守护中新下拉”和“进游戏前状态栏已常驻”。 */
    fun pullBaselineText(): String {
        val geoAge = if (hostGeoAt <= 0L) -1L else
            android.os.SystemClock.elapsedRealtime() - hostGeoAt
        return "shade=${ynPull(shadeExpanded())} raw=$cardRowShade " +
            "ins=${ynPull(statusBarVisible())} sb=${ynPull(sbProbeVisible())} " +
            "top=${ynPull(topPulled())} barH=$cardRowBarH " +
            "g2000=[$hostGeo2000] g2040=[$hostGeo2040] geoAge=${geoAge}ms " +
            "sbC=[$hostSbContent]"
    }

    /**
     * dev-965：放行只来自「状态栏条（Insets 探针）可见」，没有 2040 面板、没有 root 状态栏窗探针。
     * 此时非 root 的 App 花窗（2038）会被系统状态栏窗压住 → DockBus 用它决定把花窗下移到条下方避让。
     */
    fun statusBarOnly(): Boolean = statusBarVisible() && !shadeExpanded() && !sbProbeVisible()

    /** dev-973：下拉触发「5 秒窗待展」时回调（诊断记录用，不负责显示） */
    @Volatile
    var onPullWindowArmed: (() -> Unit)? = null

    /** dev-969：topPulled 实际翻转（下拉/收起）时回调，用于花窗避让就地重排。
     *  dev-1338：第二个参数表示该上升沿是否仅由 sb 新鲜度过期后的同值心跳续命产生。 */
    @Volatile
    var onTopPulledChanged: ((pulled: Boolean, staleSbHeartbeatRise: Boolean) -> Unit)? = null

    /** dev-1299：通知面板/控制中心开始下拉（ty2040 在屏）与收起时翻转 */
    @Volatile
    var onShadeExpandedChanged: ((Boolean) -> Unit)? = null

    /**
     * dev-1338：ty2040/shade 原始电平翻转（不经过 2.5s 新鲜期）。
     * 守护 rootPeek 用它识别真实的“收起后重新下拉”，普通面板联动仍走 [onShadeExpandedChanged]。
     */
    @Volatile
    var onShadeRawChanged: ((Boolean) -> Unit)? = null

    /** dev-1339：轻拉状态栏（showTransient statusBars）一次性沿，仅守护 rootPeek 订阅使用。 */
    @Volatile
    var onTransientStatusBarEdge: ((Long) -> Unit)? = null

    /** dev-1299：实况卡片展开（让位 >0）与收起时翻转 */
    @Volatile
    var onLiveExpandedChanged: ((Boolean) -> Unit)? = null

    /**
     * 卡到底还在不在屏上 —— 唯一负责回答这个问题的函数。
     * 面板窗的可见性是硬信号：副本重建时窗「在屏 行=无」，真收起时窗「不在屏 行=无」。
     * 栏窗高只能当旁证（它撑到 2400 是胶囊动画容器撑的，不是卡），行扫不到更不能当收起。
     */
    private fun cardGone(): Boolean {
        if (collapsedActive()) return true
        // 最快的一条：实况卡缩成状态栏那颗小胶囊时，2040 里的行会先被移除，
        // 整扇窗要再晚 400~500ms 才隐藏（06:07 实测：行 58.657 就没了，窗 59.193 才隐藏）。
        // 等窗等于白等半秒 —— 用户逐帧看到的「卡变胶囊了我们才回」就是这段。
        // 行没了也可能只是副本重建，所以要求「这一局采到过行」+ 连续 200ms 都拿不到。
        if (cardRowAt > 0L && rowEmptySince > 0L && lastPx != 0 &&
            android.os.SystemClock.elapsedRealtime() - rowEmptySince >= ROW_GONE_MS
        ) return true
        // 面板窗最近一次报的是「不在屏」→ 收起。这个状态是持久的：
        // 探针只在变化时推，卡收起后就没消息了，不能因为 1.5 秒没推送就作废，
        // 否则收起判定失效，只能等 px() 里 2 秒时间保鲜（卡走了还让着 2 秒）。
        if (cardRowShadeAt > 0L && cardRowShade == 0) return true
        if (cardRowShadeAt > 0L && cardRowShade == 1) return false
        // 没收到过面板窗状态时，栏窗撑着就能证明没走
        if (barFresh() && cardRowBarH > 200) return false
        return false
    }

    /** 栏窗高最后一次上报的时刻。太旧（>3s）就不能拿它判「卡在不在」 */
    @Volatile
    private var cardRowBarAt = 0L

    private fun barFresh(): Boolean =
        cardRowBarAt > 0 && android.os.SystemClock.elapsedRealtime() - cardRowBarAt < 3000L

    /** 栏窗已稳定回落：连续 200ms（约 3 拍快判）都在 ≤200 */
    private fun barSettledLow(): Boolean {
        if (cardRowBarH !in 1..200) return false
        val t = barLowAt
        return t > 0 && android.os.SystemClock.elapsedRealtime() - t >= 200L
    }

    /** 探针报「这一拍读不到行」的起算时刻。探针 60ms 一拍，卡缩成小胶囊时行会被
     *  从树上摘掉，连续几拍都读不到 —— 这比面板窗隐藏早 400~500ms。
     *  （不用探针跨进程传的毫秒数：实测那条字段会被「上一拍的旧行底」反复打断，
     *   App 侧自己按拍数计最稳，探针只要老实推 bottom=0） */
    @Volatile
    private var rowEmptySince = 0L

    /** 这一局见过「卡完全展开」的稳态。
     *  门槛从 380 降到 300：380 是照自造实况卡（行底 393）定的，而真实百度地图导航卡
     *  展开底只有 337（12:02 截图逐像素量到 338），380 让真卡永远不算展开、让位恒 0。
     *  缩成胶囊贴顶是 284，300 正好卡在真卡与贴顶之间。 */
    @Volatile
    private var rowSawFull = false

    /** 行缩回贴顶（底 ≤290，对应让位 ≤128px）的起算时刻 */
    @Volatile
    private var rowShrunkAt = 0L

    /** 见过展开态、之后持续多久贴顶，就算卡已经缩成小胶囊。 */
    private const val SHRUNK_MS = 0L

    /** 这一局已经判定「卡缩成小胶囊」并回位。粘住，直到下一张卡重新完全展开才解锁 ——
     *  否则探针还会继续推 284（行贴顶但留在树里），把让位一路拉回 128，就是用户看到的
     *  「128→0→128→0」来回抖，最后才稳住。 */
    @Volatile
    private var cardCollapsed = false

    /** 上锁时刻。锁最多保持 1.2 秒 —— 卡收起后 2040 在 500ms 内必定隐藏，
     *  再往后就是新的一张卡了。之前用「行底回到 380」当唯一解锁条件，
     *  结果快判在 alpha<0.9 时给的是真实 y（底 309 而不是 393），永远到不了 380，锁死。 */
    @Volatile
    private var collapsedAt = 0L

    private const val COLLAPSED_HOLD_MS = 1200L

    /** 「卡已经缩回去」的行底上限。展开稳态是 393，收尾时行底会停在 284~360 这一带
     *  （点通知跳转应用走的是另一条动画，常停在 311/359）。取 320：
     *  - 311 命中，359 不命中，避免正常展开路上的短暂回落被误判收起
     *  - 入场段行底从 284 升起时不判，因为这时还没见过展开态 */
    private const val SHRUNK_TOP_PX = 290

    /** 让位门槛：卡底低于这个值就不值得躲（用户定 280）。和上面的收起门槛是两件事，
     *  不要合并 —— 贴顶实测是 284，若共用一个 280，284 就卡在中间收不了、只能等窗隐藏。 */
    private const val MIN_AVOID_BOTTOM_PX = 280

    // ── 让位只走两个固定档，不跟行底连续变 ──
    // 一张卡让 86dp（实测 237px，对应卡底 393），两张卡让 174dp（实测 478px，对应卡底 634）。
    // 行底一旦超过一张卡的底，就按两张卡那一档算 —— 中间值统一往高靠，宁可多躲，不留半截。
    private const val TIER_ONE_DP = 86
    private const val TIER_TWO_DP = 174
    private const val ONE_CARD_BOTTOM_PX = 396

    /** 「这一拍算是展开态」的行底下限。真卡 337 / 自造卡 393 / 缩成胶囊 284 */
    private const val EXPAND_BOTTOM_PX = 300

    /** 解锁要求行底回到展开态（不是 284 那种贴顶残留），且距上锁至少 400ms */
    private const val UNLOCK_TOP_PX = 300

    /** 行底多久没刷新就不再认「卡还在屏」。探针 500ms 一次心跳，正常不会触发；
     *  跳转应用 / 探针停摆时才靠它兜住，让让位自动归零 */
    private const val ROW_KEEP_MS = 2000L
    private const val UNLOCK_HOLD_MS = 400L

    /** 这一局已经回位过了。行底 284 在收起动画里会来回出现几帧，不锁住就会 128↔0 抖 */
    @Volatile
    private var collapsedRound = false

    /** 行连续读不到多久才当收起。不是越快越好：Flyme 每秒刷新实况通知，
     *  刷新时行会被摘掉重建，探针会连续十几拍读不到（实测 0*17 ≈ 1 秒）。
     *  取 1200ms 覆盖整个刷新周期 —— 卡真收起时靠「窗隐藏」那条判，约 500ms 就归零，不受这里影响。 */
    private const val ROW_GONE_MS = 1200L

    /** 探针报「窗刚没了」的时刻（elapsedRealtime），用来量收起检测耗时 */
    @Volatile
    private var probeShadeOffAt = 0L

    /** 最近一次归零：从探针发现窗消失到 App 改值，用了多少 ms */
    @Volatile
    var lastBackDetectMs = -1L
        private set

    /** SystemUI 进程自己算出来的让位值：屏幕上那颗胶囊若由宿主画，用的就是这个数 */
    @Volatile
    var hostSidePx = -1
        private set

    fun onHostSidePx(v: Int) {
        if (v != hostSidePx) hostSidePx = v
    }

    /** 探针报「这一拍读不到行」。ms>0 = 已经连续读不到多久，用来提前起算 */
    fun onRowGone(ms: Long) {
        if (ms <= 0L) return
        if (rowEmptySince == 0L && cardRowAt > 0L) {
            rowEmptySince = android.os.SystemClock.elapsedRealtime() - ms
        }
    }

    /** 折叠锁是否仍在有效期内。锁最多 1.2 秒，到期自动失效 ——
     *  不能只靠 onCardRow 里那段解锁：新卡到来时 cardGone() 会先被调用，
     *  它一看到 cardCollapsed 就直接判「已收起」并返回，让位永远等不到（10:41 实测卡在 393 却不让位）。 */
    private fun collapsedActive(): Boolean =
        cardCollapsed && collapsedAt > 0L &&
            android.os.SystemClock.elapsedRealtime() - collapsedAt < COLLAPSED_HOLD_MS

    /** 固定的两档让位：行底超过一张卡的底就往高档靠 */
    private fun tierFor(bottom: Int, density: Float): Int =
        if (bottom > ONE_CARD_BOTTOM_PX) (TIER_TWO_DP * density).toInt()
        else (TIER_ONE_DP * density).toInt()

    fun onCardRow(bottom: Int, barH: Int = 0, shade: Int = -1, shadeOffAt: Long = 0L) {
        if (shade >= 0) {
            val before = topPulled()
            val shadeBefore = shadeExpanded()
            val shadePrevRaw = cardRowShade
            cardRowShade = shade
            cardRowShadeAt = android.os.SystemClock.elapsedRealtime()
            // 窗没了 = 这一局彻底结束，下一张卡要从头认展开态
            if (shade == 0) { rowSawFull = false; rowShrunkAt = 0L; collapsedRound = false }
            if (shadeOffAt > 0L) probeShadeOffAt = shadeOffAt
            val shadeAfter = shadeExpanded()
            if (shadeBefore != shadeAfter) {
                val cb = onShadeExpandedChanged
                if (cb != null) rowHandler.post { runCatching { cb(shadeAfter) } }
            }
            // dev-960：面板窗在屏态翻转（下拉 / 收起）→ 通知 App 侧（守护中按它落花 / 收花）
            // dev-964：统一成 topPulled() 的前后对比（状态栏可见 / 探针任一来源翻转都算）
            val after = topPulled()
            if (shadePrevRaw != shade || before != after) {
                PullDiag.event(
                    "App", "Card",
                    "shade=$shadePrevRaw→$shade barH=$barH ins=${ynPull(statusBarVisible())} " +
                        "sb=${ynPull(sbProbeVisible())} top=${ynPull(before)}→${ynPull(after)}",
                    dedupeMs = 60L,
                    key = "card:$shadePrevRaw:$shade:$barH:$before:$after"
                )
            }
            if (before != after) {
                topFlipCount++
                lastTopFlipElapsed = android.os.SystemClock.elapsedRealtime()
                lastTopFlipOn = after
                onTopPulledFlip(after)
            }
            if (shadePrevRaw != shade) {
                val rawOpen = shade == 1
                val rawCb = onShadeRawChanged
                if (rawCb != null) {
                    rowHandler.post { runCatching { rawCb(rawOpen) } }
                }
            }
        }
        if (barH > 0) {
            cardRowBarH = barH
            cardRowBarAt = android.os.SystemClock.elapsedRealtime()
            if (barH in 1..200) {
                if (barLowAt == 0L) barLowAt = android.os.SystemClock.elapsedRealtime()
            } else {
                barLowAt = 0L
                if (barH > 200) barWasHigh = true
            }
        }
        // 0 = 这一拍没扫到。但「没扫到」有两种：副本在重建（栏窗仍 2400），
        // 和卡真的收起了（栏窗回 84）。后者要立刻回位 —— 实测 04:11:02 收起、
        // 04:11:07 才回，中间 4.3 秒没人重算，只能等兜底定时器。
        // 上锁期间先看能不能解锁 —— 必须放在所有 return 之前。
        // 以前放在 cardGone() 之后，而 cardGone() 里 `if (cardCollapsed) return true`
        // 会先 return，解锁代码永远不可达，锁一上就再也打不开（10:41 实测：卡在屏 a=1.00
        // 底 394 却完全不让位）。
        if (cardCollapsed) {
            val now0 = android.os.SystemClock.elapsedRealtime()
            val hold = if (collapsedAt > 0L) now0 - collapsedAt else 0L
            val expired = collapsedAt > 0L && hold >= COLLAPSED_HOLD_MS
            val fresh = bottom >= UNLOCK_TOP_PX && hold >= UNLOCK_HOLD_MS
            if (fresh || expired) {
                cardCollapsed = false
                collapsedAt = 0L
                rowSawFull = false
                rowShrunkAt = 0L
            } else {
                return
            }
        }
        if (bottom <= 0) {
            // 探针这一拍读不到行。卡缩成小胶囊时行会被摘掉，连续几拍都读不到；
            // 副本重建只是零星一两拍。攒够 200ms 才认，就是「卡已经变成那颗小胶囊」。
            if (cardRowAt > 0L && lastPx != 0) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (rowEmptySince == 0L) rowEmptySince = now
                if (now - rowEmptySince >= ROW_GONE_MS) {
                    assignPx(0, "行=无")
                    lastSource = "卡片缩成胶囊（行已移除），立即回原位"
                    notifyChanged()
                }
            }
            return
        }
        // 有效行到了就是「翻篇」：先把行缺失计时清掉再判收起。
        // 否则上一局的 rowEmptySince 会留着一个老值，新卡一来就被 cardGone 当成
        // 「已经收起」直接吞掉 —— 表现就是时好时坏、有时完全没反应（11:03 实测）。
        rowEmptySince = 0L
        if (cardGone()) {
            if (lastPx != 0) {
                assignPx(0, "行=无")
                lastSource = "卡片收起（面板窗不在屏），立即回原位"
                notifyChanged()
            }
            return
        }
        cardRowBottom = bottom
        cardRowAt = android.os.SystemClock.elapsedRealtime()
        rowEmptySince = 0L
        // 用让位自己的行底判「卡缩回小胶囊」：393 → 284 就是它被推回状态栏贴顶停住。
        // 必须见过展开态（>300）才认，否则入场动画那几帧（同样从 284 长出来）会误判。
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (bottom > EXPAND_BOTTOM_PX) { rowSawFull = true; collapsedRound = false; rowShrunkAt = 0L }
        if (collapsedRound) return
        if (rowSawFull && bottom <= SHRUNK_TOP_PX) {
            if (rowShrunkAt == 0L) rowShrunkAt = nowMs
            if (nowMs - rowShrunkAt >= SHRUNK_MS) {
                collapsedRound = true
                rowShrunkAt = 0L
                if (lastPx != 0) {
                    assignPx(0, "行=无")
                    lastSource = "卡片缩成胶囊（行底回到284贴顶），立即回原位"
                    notifyChanged()
                }
                return
            }
        } else {
            rowShrunkAt = 0L
        }
        // 只把数字存下来没用：px() 平时没人调用，面板和大胶囊都是被动等通知。
        // 卡展开那几秒没有任何其它事件，所以必须在这里主动喊一嗓子。
        val ctx = appCtx
        if (ctx != null) {
            val dm = ctx.resources.displayMetrics
            val v = tierFor(bottom, dm.density)
            if (kotlin.math.abs(v - lastPx) >= 4 || lastPx == 0) notifyChanged()
        }
        // 卡收起后行不再上报，1.7 秒后没有新值就触发一次回位
        rowHandler.postDelayed({
            if (!cardRowHold() && lastPx != 0) notifyChanged()
        }, 1000L)
    }

    @Volatile
    private var pillCx = 0

    @Volatile
    private var pillCy = 0

    @Volatile
    private var pillAt = 0L

    fun onPillCenter(x: Int, y: Int) {
        pillCx = x
        pillCy = y
        pillAt = android.os.SystemClock.elapsedRealtime()
    }

    /** 实况胶囊中心（5 秒内有效），自动点开用 */
    fun pillCenter(): IntArray? =
        if (pillCx > 0 && android.os.SystemClock.elapsedRealtime() - pillAt < 5000L)
            intArrayOf(pillCx, pillCy) else null

    fun rowDiagText(): String {
        val sh = when {
            !shadeFresh() -> "未知"
            shadeOn() -> "在屏"
            else -> "不在屏"
        }
        val hp = if (hostSidePx >= 0) " ｜ 宿主侧=${hostSidePx}px" else ""
        val ge0 = (if (rowSawFull) " ｜ 展=是" else "") +
            (if (rowShrunkAt > 0L)
                " ｜ 缩=${android.os.SystemClock.elapsedRealtime() - rowShrunkAt}ms" else "")
        val ge = if (rowEmptySince > 0L)
            " ｜ 行缺失=${android.os.SystemClock.elapsedRealtime() - rowEmptySince}ms" else ""
        return if (cardRowAt > 0L) "${cardRowBottom}px 新鲜=${cardRowHold()} ｜ 面板窗=$sh$hp$ge0$ge"
        else "还没量到 ｜ 面板窗=$sh$hp"
    }

    /** 行底够新才认：1.2 秒没刷新就当卡已经收了 */
    // 700ms 是这套判据的硬伤：行每 400ms 才采一次，Flyme 又把通知每秒撤回重发，
    // 撤回时行往上滑走（实测 @55,125 → @99,106 → @124,73 → @140,51，约 126ms 消失）。
    // 一拍错过(400) + 滑走空档(200) 就到 600，再加点延迟就跨过 700 → 判成「卡没了」，
    // 让位每秒归零一次（03:37 让位史 181/0 交替）。取 1000 = 400 + 200 + 余量。
    private fun cardRowHold(): Boolean {
        if (collapsedActive() || collapsedRound) return false
        // 没见过「卡完全展开」（行底 >300）就不让位。这条挡住两类误判：
        // ① 收起后残留的行还挂在树里（底 284/303），锁过期后又被当成「卡在屏」；
        // ② 入场动画里行底从 284 往上爬的那几帧（09:48 实测就抖在这）。
        if (!rowSawFull) return false
        if (cardRowAt <= 0 || cardRowBottom < 240) return false
        // 面板窗可见性是主判据（它消失才是真收起）；同理，报过就持久有效
        if (cardRowShadeAt > 0L && cardRowShade == 0) return false
        if (cardRowShadeAt > 0L && cardRowShade == 1) {
            // 但「窗还在」不等于「卡还在」：点实况卡跳转应用后，卡没了，
            // 2040 那扇窗在转场动画里还会在屏 1~2 秒，这里若无条件 true，
            // 让位就永久挂在 237/155，胶囊浮在通知面板上把通知压住（用户 09:35 截图）。
            // 行底 2 秒没刷新就不再让它保持；探针 500ms 补一次心跳，正常在屏不会误伤。
            return android.os.SystemClock.elapsedRealtime() - cardRowAt < ROW_KEEP_MS
        }
        // 面板窗没报过：栏窗撑着就算在屏
        if (barFresh() && cardRowBarH > 200) return true
        // 从没量过栏窗高时才退回时间保鲜
        return android.os.SystemClock.elapsedRealtime() - cardRowAt < 1500L
    }

    fun onCard2005(bottom: Int) {
        win2005Bottom = bottom
        win2005At = android.os.SystemClock.elapsedRealtime()
    }

    /** 卡片进程（Aicy / 系统界面工具 / 桌面）自己扫到的「屏幕上部的文字」 */
    private val cardTexts = ArrayDeque<String>(6)

    fun onCardProbeText(t: String) {
        val hms = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        synchronized(cardTexts) {
            if (cardTexts.firstOrNull()?.substringAfter(' ') == t) return
            cardTexts.addFirst("$hms $t")
            while (cardTexts.size > 6) cardTexts.removeLast()
        }
    }

    fun cardTextsText(): String = synchronized(cardTexts) {
        if (cardTexts.isEmpty()) "无（三个进程一次都没报上来）" else cardTexts.joinToString(" ‖ ")
    }

    /** 2005 卡窗此刻还在不在屏：3 秒内刷新过，而且底边落在「真能压到胶囊」的范围内 */
    private fun win2005Hold(): Boolean =
        win2005At > 0 && android.os.SystemClock.elapsedRealtime() - win2005At < 3000L &&
            win2005Bottom >= 240

    /** 系统框架侧看到的通知栏窗（ty2040）是否在屏：实况卡展开时它在屏，收起后不可见 */
    @Volatile
    private var wmShadeVisible = false

    @Volatile
    private var wmShadeAt = 0L

    /** system_server 侧的卡底：只在自己量到（>0）时参与，0 不代表「卡没了」 */
    @Volatile
    private var wmCardBottom = 0

    @Volatile
    private var wmCardAt = 0L

    fun onWmCardBottom(bottom: Int) {
        if (bottom <= 0) return
        wmCardBottom = bottom
        wmCardAt = android.os.SystemClock.elapsedRealtime()
    }

    fun onWmShade(visible: Boolean) {
        wmShadeVisible = visible
        wmShadeAt = android.os.SystemClock.elapsedRealtime()
    }

    private fun wmShadeFresh(): Boolean =
        wmShadeAt > 0 && android.os.SystemClock.elapsedRealtime() - wmShadeAt < 1600L

    /** 窗探针史：卡片整屏挡着时人点不到诊断，只能靠探针自己记，事后翻 */
    private val wmHist = ArrayDeque<String>(8)

    fun onWmNote(note: String) {
        wmProbeAlive = true
        wmNote = note
        wmNoteAt = android.os.SystemClock.elapsedRealtime()
        if (wmHist.firstOrNull()?.substringAfter(' ') == note) return
        val hhmmss = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())
        wmHist.addFirst("$hhmmss $note")
        while (wmHist.size > 6) wmHist.removeLast()
    }

    fun wmHistText(): String = if (wmHist.isEmpty()) "无" else wmHist.joinToString(" ‖ ")

    fun wmDiagText(): String {
        if (!wmProbeAlive) return "没装载（作用域里没勾「系统框架」或模块没重启）"
        if (wmNoteAt <= 0L) return "已装载，心跳还没来"
        val age = (android.os.SystemClock.elapsedRealtime() - wmNoteAt) / 1000.0
        // 一条窗探针的 note 本来就带了十来个窗，整段原文没必要全留在诊断里
        val n = if (wmNote.length <= 600) wmNote else wmNote.take(600) + "…+" + (wmNote.length - 600)
        return "$n（%.1fs 前）".format(age)
    }

    /** 卡窗判据：SystemUI 窗口表里那张实况卡浮层还在不在，extraPx 已换算成让位像素（0 = 不在屏） */
    @Volatile var cardWinKnown: Boolean = false
        private set
    @Volatile var cardWinPx: Int = 0
        private set
    @Volatile var cardWinAt: Long = 0L
        private set

    @Volatile var cardWinBottom: Int = 0
        private set

    /** 最后一次「卡窗在屏」的时刻：导航每次更新会把这扇窗收掉再弹，中间有断档 */
    @Volatile private var cardWinNonZeroAt: Long = 0L

    /** 状态栏窗里那个 495 高子 View 的高度（卡片在屏的唯一标志；两行时应更长） */
    @Volatile var cardTallUp: Int = 0
        private set

    fun onCardWinState(extraPx: Int, bottomPx: Int = 0, tallPx: Int = 0) {
        cardWinBottom = bottomPx
        // 高窗降到 84 就代表卡片真的收起来了，必须当场清掉：
        // 只认「有值才写」的话，收起后这个数会一直停在 495，让位就永远不回来。
        cardTallUp = if (tallPx >= 300) tallPx else 0
        val next = extraPx.coerceAtLeast(0)
        if (next > 0) {
            cardWinKnown = true
            cardWinNonZeroAt = android.os.SystemClock.elapsedRealtime()
        }
        cardWinAt = android.os.SystemClock.elapsedRealtime()
        if (next != cardWinPx) {
            cardWinPx = next
            notifyChanged()
        }
        // 卡片一露头就抓一次全系统窗口：本进程只能看见 SystemUI 自己的窗，
        // 可见的「实况中心」活了 5 秒多、这里却一条都对不上，说明它画在别的进程里。
        if (next > 0) captureAllWindows()
    }

    // ── 全窗抓取（root）：跨进程看清到底谁画了那张卡 ──
    private val allWinHist = ArrayList<String>()
    @Volatile private var lastAllWinCap = 0L

    /**
     * 诊断正文里的全窗只用得着「最新一拍、前几扇窗」：整块三拍 ×1600 字会把推送内容撑到几十 KB，
     * 手机上粘出来连尾巴都截没了。全量仍在 [allWinHist] 里，「复制抓窗」能取。
     */
    fun allWinText(): String = synchronized(allWinHist) {
        if (allWinHist.isEmpty()) "还没抓过（要等实况卡出现一次）"
        else "共${allWinHist.size}拍·只显最后一拍·" + allWinHist.last().take(420)
    }

    /**
     * 卡片出现后连抓三拍（+0.2s / +1.6s / +4.2s），覆盖「刚弹出 / 展开中 / 停稳」三个阶段。
     * 白名单只留窗口头、位置、类型、包名，一行一扇窗，避免整份 dumpsys 撑爆诊断。
     */
    private fun captureAllWindows() {
        val nowU = android.os.SystemClock.elapsedRealtime()
        if (nowU - lastAllWinCap < 4000L) return
        lastAllWinCap = nowU
        Thread {
            val cmd = "dumpsys window windows | grep -E 'Window #|mFrame=|ty=|package=' | head -150"
            val delays = longArrayOf(200L, 1600L, 4200L)
            for ((idx, d) in delays.withIndex()) {
                runCatching { if (d > 0) Thread.sleep(d) }
                val r = runCatching { RootShell.run(cmd, 10_000L) }.getOrNull() ?: continue
                if (r.output.isBlank()) continue
                val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date())
                val line = "${t}·${idx + 1} " + r.output.replace("\n", " ").replace("  ", " ").trim()
                synchronized(allWinHist) {
                    allWinHist.add(line.take(1600))
                    while (allWinHist.size > 3) allWinHist.removeAt(0)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun onCardProbeState(extraPx: Int, bottomPx: Int, source: String) {
        cardAt = android.os.SystemClock.elapsedRealtime()
        // 0 不能覆盖别人量到的值：Aicy 那条心跳是 500ms 一次的「现在没有」，它和 SystemUI
        // 量到的 330 写的是同一组字段，谁后到谁算 —— 19:30 那串「119px → 0px 卡窗=无」来回跳
        // 就是这个互相覆盖。没有正值就只当「活着」，不动数值。
        if (bottomPx > 0) {
            cardBottomPx = bottomPx
            cardBottomSeenAt = cardAt
        }
        if (bottomPx > 0 || extraPx > 0) cardEverMeasured = true
        cardSource = source.ifBlank { "卡片进程探针" }
        val next = extraPx.coerceAtLeast(0)
        if (next > 0) {
            cardZeroSince = 0L
            cardZeroUi.removeCallbacks(cardZeroCommit)
            if (next != cardExtraPx) {
                cardExtraPx = next
                notifyChanged()
            }
            return
        }
        if (cardExtraPx == 0) {
            cardZeroSince = 0L
            return
        }
        if (cardZeroSince == 0L) {
            cardZeroSince = android.os.SystemClock.elapsedRealtime()
            cardZeroUi.postDelayed(cardZeroCommit, PROBE_ZERO_MS)
        }
    }

    private var cardZeroSince = 0L
    private val cardZeroUi = android.os.Handler(android.os.Looper.getMainLooper())
    private val cardZeroCommit = Runnable {
        if (cardZeroSince > 0L &&
            android.os.SystemClock.elapsedRealtime() - cardZeroSince >= PROBE_ZERO_MS &&
            cardExtraPx != 0
        ) {
            cardZeroSince = 0L
            cardExtraPx = 0
            notifyChanged()
        }
    }

    /** 探针报上来的让位（SystemUI 进程每帧量卡片底边，binder 直连过来的） */
    @Volatile
    var probeExtraPx: Int = -1
        private set

    @Volatile
    var probeBottomPx: Int = -1
        private set

    @Volatile
    private var probeAt: Long = 0L

    /**
     * 探针采样回调：只在卡片底边真的变了（>4px）或心跳时进来。
     * 它是整条链路里唯一「和卡片同一帧」的信号，所以优先级最高；
     * 1.5 秒没心跳就认为探针不在了，退回无障碍。
     */
    /**
     * 「展开」立刻生效，「收起」必须稳定 150ms。
     *
     * 21:27 的展开抖动：SystemUI 那边每帧在 337 和 0 之间翻（两扇同类型窗抢一个槽），
     * 探针侧的 stage 只挡 8px 变化、拦不住这种整值来回，App 侧再兜一道：
     * 有高度直接认（展开要跟手），清零要连续 150ms 没有更高的值来打断才认。
     */
    fun onProbeState(extraPx: Int, bottomPx: Int, source: String) {
        probeBottomPx = bottomPx
        probeAt = android.os.SystemClock.elapsedRealtime()
        val next = extraPx.coerceAtLeast(0)
        if (next > 0) {
            probeZeroSince = 0L
            probeZeroUi.removeCallbacks(probeZeroCommit)
            if (next != probeExtraPx) {
                probeExtraPx = next
                notifyChanged()
            }
            return
        }
        if (probeExtraPx == 0) {
            probeZeroSince = 0L
            return
        }
        if (probeZeroSince == 0L) {
            probeZeroSince = android.os.SystemClock.elapsedRealtime()
            probeZeroUi.postDelayed(probeZeroCommit, PROBE_ZERO_MS)
        }
    }

    /** 收起去抖窗口：这段时间里没有更高的值来打断，才认「没卡片」 */
    private const val PROBE_ZERO_MS = 150L
    private var probeZeroSince = 0L
    private val probeZeroUi = android.os.Handler(android.os.Looper.getMainLooper())
    private val probeZeroCommit = Runnable {
        if (probeZeroSince > 0L &&
            android.os.SystemClock.elapsedRealtime() - probeZeroSince >= PROBE_ZERO_MS &&
            probeExtraPx != 0
        ) {
            probeZeroSince = 0L
            probeExtraPx = 0
            notifyChanged()
        }
    }

    /** 探针是否还活着（1.5 秒内有心跳） */
    fun probeFresh(): Boolean =
        probeAt > 0L && android.os.SystemClock.elapsedRealtime() - probeAt < 1500L

    /** 无障碍采样回调：它是全窗口视角，比宿主那份「只认名字」的窗表可信 */
    fun onA11yState(extraPx: Int, source: String, dump: String) {
        a11yReported = true
        a11ySource = source.ifBlank { "无障碍" }
        a11yDump = dump
        val next = extraPx.coerceAtLeast(0)
        if (next != a11yExtraPx) {
            a11yExtraPx = next
            notifyChanged()
        }
    }

    /** 宿主回告：实况弹窗展开/收起了多少像素（毫秒级轮询，变了才通知重排） */
    fun onHostLiveState(extraPx: Int, source: String, dump: String) {
        hostReported = true
        hostSource = source.ifBlank { "未命名窗" }
        hostDump = dump
        val next = extraPx.coerceAtLeast(0)
        // 宿主靠窗名扫子树，动画期间会 253↔0 乱报（15:16:42-47 让位史里那串就是）。
        // 同一个值必须连续站稳 250ms 才采用，抖的样本一律丢掉。
        val nowU = android.os.SystemClock.elapsedRealtime()
        if (next != hostPending) {
            hostPending = next
            hostPendingAt = nowU
            return
        }
        if (nowU - hostPendingAt < 250L) return
        hostExpanded = next > 0
        if (kotlin.math.abs(next - hostExtraPx) >= 4) {
            hostExtraPx = next
            notifyChanged()
        } else {
            hostExtraPx = next
        }
    }

    /** `status_bar_height` 基线缓存：这是「没有实况时」状态栏该有的高度 */
    private var basePx = -1

    /** 状态栏基线高度（px） */
    fun baseStatusBarPx(context: Context): Int {
        if (basePx > 0) return basePx
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (id > 0) {
            runCatching { context.resources.getDimensionPixelSize(id) }.getOrDefault(0)
        } else 0
        if (px > 0) basePx = px
        return px
    }

    /**
     * 采一次状态栏实测高度。
     *
     * 纯 API 能拿到的「系统实况到底占了多高」只有这一条：实况胶囊画在状态栏那条里，
     * 它一旦变高，`WindowMetrics` 的 statusBars inset 会跟着变。拿它减基线就是实测让位。
     * 取不到（老系统 / 拿不到 WindowMetrics）就保持 -1，让位退回「按条数 × 设置 dp」。
     */
    fun sampleInsets(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val wm = runCatching {
            context.getSystemService(WindowManager::class.java)
        }.getOrNull() ?: return
        val px = runCatching {
            wm.currentWindowMetrics.windowInsets
                .getInsets(WindowInsets.Type.statusBars()).top
        }.getOrNull() ?: return
        insetsPx = px
        insetsAt = System.currentTimeMillis()
    }

    /**
     * 让位高度：实测优先，猜兜底。
     *
     * 1) 状态栏实测比基线高出来 → 那就是系统实况真占掉的高度，直接采用；
     * 2) 否则按「条数 × 单条让位 dp」（设置里可调，0 表示不让位）。
     *
     * 实测只在「比基线高 2px 以上」才认，避免状态栏高度取整误差把胶囊多推一格。
     */
    /** 探针是否驱动让位。关着的时候只测量、不参与落位 */
    private const val PROBE_DRIVES_RESERVE = false

    /**
     * 卡窗判据是否驱动让位（dev-578 先关）。
     *
     * 15:16 那轮实况一直没展开，`卡窗` 从头到尾是「无」，但 14:51 抓到的 `2005:880x182@0,193`
     * 和我们自己那块 880x159@0,178 的大胶囊窗尺寸太接近，得先排除「认成自家窗」再开。
     * 关着的时候只进诊断，不参与落位。
     */
    private const val CARDWIN_DRIVES_RESERVE = true

    /**
     * 断档粘滞时长：没有实况占位要持续这么久才认，中途断档一律维持上一拍。
     *
     * 21:26 实测：导航中 Aicy 那条「导航中」通知断了 11 秒（55 有 → 56 无 → 07 有），
     * 6 秒兜底在 21:27:03 到期，胶囊弹回静止位，4 秒后又让下去 —— 用户看到的就是上下跳。
     * 那 11 秒里 ty2005 卡窗也不存在（导航卡只在路线更新时画三秒），
     * 「卡在屏就不回零」帮不上忙。
     *
     * 但靠加时间只是糊，不是解。真实锚点是状态栏树里那块 495 容器（见诊断「495子树」）：
     * 它下面必定有一层在「卡在屏」时才显形，找到它，这条兜底就该退回纯保险。
     */
    private const val NO_LIVE_HOLD_MS = 6000L

    /**
     * 卡窗消失后的维持时长。
     * 用户 19:07 实测：可见的实况中心在屏幕上撑了 5 秒以上，而 ty2005 那扇窗只活了 3 秒，
     * 说明「窗在」比「卡在」短。在没找到真正载体之前，宁可多维持，不能让面板提前弹回去
     * 又被卡压住。等全窗抓取把真正的窗找出来，这个值再收紧。
     */
    private const val CARD_WIN_HOLD_MS = 3000L

    /**
     * 实况在时面板该下移的量上限（叠在面板静止顶上；本机实测 338 + 22 − 178）。
     * 2026-12-12 起它只是「缺口算不出来时的兜底」，正常走 [reserveForBase] 按实际缺口补。
     */
    private const val LIVE_SHIFT_PX = 182

    /** 面板静止顶：卡片没来时面板停在这里（与 CapsuleClockProvider.PANEL_REST_TOP_PX 同一个数） */
    private const val REST_TOP_PX = 178

    /** 实况卡的可视底边：15:36 截图量得 338；卡窗量到真值时按「窗底 − 37」换算 */
    private const val CARD_BOTTOM_PX = 338
    private const val CARD_WIN_TO_VISUAL = 37

    /**
     * 高窗（状态栏窗里那个 495 的子 View）→ 卡片可视底的换算余量。
     * 单行卡实测：高窗 495、可视底 338，差 157。两张实况叠两行时高窗会长高，
     * 这个换算让卡底跟着长，不再死钉 338（还没两行样本，等实测校正）。
     */
    private const val TALL_TO_VISUAL = 157

    /**
     * 多一行实况，卡片底往下多压多少。
     * 单行卡可视区 126..338 ≈ 212 高，两行就是 338 + 212 = 550（还没拿到两行实测，先按行高等）。
     */
    private const val CARD_ROW_STEP_PX = 212

    /**
     * 现在该不该让位：通知在占位 **而且** 卡片真的画在屏上（高窗 495）。
     *
     * 2026-12-12 之前只认通知，结果「通知还在、卡片已经收了」时也让位，胶囊赖在下面回不来。
     * 高窗 84↔495 与卡片同帧（16:45:00.438 84 → 16:45:01.453 495），拿它当在屏判据。
     */
    /**
     * 该不该让位：只要有实况在占位就让。
     *
     * 不拿「高窗 495」当门槛：那个子 View 的取数路径换过几次，每次判错的结果都是
     * 实况明明在屏、胶囊却纹丝不动（16:53 就是这样）。占位是唯一稳定信号；
     * 高窗只用来决定「让多少」，不用来决定「让不让」。
     */
    /** 触摸板 isShown：展开 = 实况通知在（用户 2026-12-12 定），收起 = 没了 */
    @Volatile private var touchExpanded = false

    fun onTouchShown(shown: Boolean) {
        if (shown == touchExpanded) return
        touchExpanded = shown
        notifyChanged()
    }

    fun touchExpandedNow(): Boolean = touchExpanded

    /**
     * 卡片此刻在不在屏。
     *
     * 19:07 实测把这件事定死了：点小胶囊后冒出来的是**一扇独立的 ty2005 浮窗**
     * （880x182 @ y=193，可视底 338），3 秒后自己收掉；状态栏窗里那只 495 的盒子
     * 从始至终是 0x0 的空模板，跟卡片无关。触摸层的 isShown 也会被抽屉和卡展开同时
     * 点亮，不能当判据。
     * 所以只认这一扇窗，其它信号全部退出。
     */
    fun cardWinOnScreen(): Boolean {
        if (cardWinPx > 0) return true
        // 断档 900ms 维持：导航每几秒更新一次，窗会被收掉再弹，不能让面板跟着跳
        return cardWinNonZeroAt > 0L &&
            android.os.SystemClock.elapsedRealtime() - cardWinNonZeroAt < CARD_WIN_HOLD_MS
    }

    fun hasLive(): Boolean = when {
        // 通知行是唯一硬判据（px() 里已经这么定），这里必须同口径：
        // 不然「抬到卡底以下」那道 clamp 永远不会执行，面板就停在 基位+让位 处，
        // 2026-12-13 00:31 实测 101+181=282 而卡底 337，压住 55px 就是这个原因。
        cardRowAt > 0L -> cardRowHold()
        // 只有 Aicy 真报过正值才让它接管；只报 0 的时候继续看 SystemUI 的宿主判据
        cardEverMeasured -> aicyCardOnScreen()
        cardWinKnown -> cardWinOnScreen()
        else -> touchExpanded
    }

    /** 卡片此刻在不在屏（诊断用） */
    fun cardOnScreen(): Boolean = when {
        cardEverMeasured -> aicyCardOnScreen()
        cardWinKnown -> cardWinOnScreen()
        else -> cardTallUp >= 300
    }

    /**
     * 卡片可视底。三个来源按可信度排：
     * 1. 高窗高度（卡片在屏的直接标志）− 157：单行 495→338，两行跟着变长；
     * 2. 卡窗实测底 − 37（只在卡窗真的出来时才有）；
     * 3. 都没有就用截图量的 338。
     */
    fun cardBottomPx(): Int {
        // 取最大：两行卡时卡窗会更高（底边更靠下），任一来源量出更低的底就按它走，
        // 宁可多让一点也不压住。16:45 实测高窗在卡片窗口消失后仍是 495 —— 它是
        // 「有实况就预留」的固定高度，只回答有没有，不回答几行，所以不能只认它。
        // 用户 2026-12-12 定：不管实况是谁发的，只要在屏就得算高度 —— 它都会压住胶囊。
        // 每一行实况就是一张卡，第二张卡会再往下压一行，所以按「行数 − 1」累加。
        // 实测优先：SystemUI 直接量了那颗实况胶囊 View 的屏幕底边（卡片就是它原地长大的），
        // 有这一条就不需要任何常数或猜行数。20 秒抓窗实测：栏 84 → 2400 那一拍就是卡展开。
        val nowU = android.os.SystemClock.elapsedRealtime()
        // 最硬的一条：SystemUI 里通知行的实测底边。百度导航卡 337、自造实况卡 394，
        // 都在同一扇窗同一行上，只有高度不同 —— 常数永远只能对一张卡。
        if (cardRowHold()) return cardRowBottom
        if (probeBottomPx > 240 && probeAt > 0 && nowU - probeAt < 1200L) {
            return probeBottomPx
        }
        var bottom = CARD_BOTTOM_PX + (rows - 1).coerceAtLeast(0) * CARD_ROW_STEP_PX
        val tall = cardTallUp
        if (tall >= 300) bottom = maxOf(bottom, tall - TALL_TO_VISUAL)
        val raw = cardWinBottom
        if (raw > CARD_WIN_TO_VISUAL) bottom = maxOf(bottom, raw - CARD_WIN_TO_VISUAL)
        return bottom
    }

    /**
     * 让位 = 缺口补足，不叠固定值（用户 2026-12-12 定）。
     *
     * 目标位 = 卡片可视底 + 8dp，减去「胶囊自己的静止位」；已经比目标位低（缺口 ≤ 0）就返回 0，
     * 不再往下推。基准必须是静止位，不能是「已经让过之后的位置」——否则让一下发现自己够低了、
     * 归零、又被压住、再让，来回抖。
     */
    fun reserveForBase(context: Context, baseY: Int): Int {
        if (!hasLive()) return 0
        val dm = context.resources.displayMetrics
        val target = cardBottomPx() + (8 * dm.density).toInt()
        val gap = target - baseY
        if (gap <= 0) return 0
        // 上限按「一张卡最高 120dp + 8dp」放，不能用 182 卡死：
        // 两行卡卡底会到 550 左右，让位需要 390，卡在 182 就压住了。
        val maxGap = (MAX_AVOID_DP * dm.density).toInt()
        return gap.coerceAtMost(maxGap)
    }

    /**
     * 探针让位的独立上限（dp）。
     *
     * 不共用 [MAX_AVOID_DP]（220dp）：那个数是为了兜住「满屏装饰层」的极端误判，
     * 对探针来说太松了——万一量到自己的窗，胶囊会被一路推下去。实况卡片最高也就两行，
     * 160dp 够用，超过就判为异常直接不让位。
     */
    private const val PROBE_MAX_DP = 160

    private fun probeReserve(context: Context): Int {
        val barOk = probeFresh()
        val cardOk = cardFresh()
        val shadeOk = wmShadeFresh()
        // 遮罩可见性实测在无卡片时也在显/隐之间跳（10:39:40~46 六拍里三显三隐），
        // 拿它当状态会自己给自己让位，先只记录不参与。等找到稳定窗级信号再启用。
        if (false && shadeOk && wmShadeVisible) {
            val dm = context.resources.displayMetrics
            val value = (97.5f * dm.density).toInt()   // 卡底 330 − 状态栏 84 + 8dp ≈ 268px @2.75
            if (value != lastPx) {
                IslandTapDiag.recordEvent(context, "采用", "${value}px", "LiveReserve", "系统框架：通知栏窗在屏 → 让位 ${value}px")
            }
            assignPx(value, "遮罩")
            lastSource = "系统框架：通知栏窗（ty2040）在屏 → 让位 ${value}px"
            return value
        }
        // 没有实况占位就没有卡可压：不管探针上一拍看到过什么，这里一律归零。
        // 13:02 实测导航结束后 probe 还留着 268，胶囊一直悬在下面。
        if (rows <= 0 && lastLive.isEmpty()) {
            assignPx(0, "探针无占位")
            lastSource = "没有实况占位，不让位"
            return 0
        }
        // 兜底方案（设置里默认开）：只要有导航类实况在占位，就始终把胶囊放在卡片下方。
        // Flyme 的实况卡在稳定展开态没有任何可用的视图/窗口状态（组 INVISIBLE、遮罩自己跳显隐），
        // 与其猜动画帧，不如按「导航实况存在即下移」来保证不被压住。
        if (IslandPrefs.liveReserveAlways(context) && rows > 0 && lastLive.any { it.contains("type10") }) {
            val dm = context.resources.displayMetrics
            val base = baseStatusBarPx(context)
            val margin = (8 * dm.density).toInt()
            val value = ((120f * dm.density).toInt() - base + margin).coerceAtLeast(0)
            if (value != lastPx) {
                IslandTapDiag.recordEvent(context, "采用", "${value}px", "LiveReserve", "导航实况常驻让位（设置开启）")
            }
            assignPx(value, "探针常驻")
            lastSource = "导航实况常驻让位：${value}px（设置开启，不依赖卡片展开）"
            return value
        }
        if (!barOk && !cardOk) return -1
        // 两个进程各报各的，取大的：卡片进程量到就是它，SystemUI 那边说 0 也不会把它清掉。
        val barVal = if (barOk) probeExtraPx.coerceAtLeast(0) else -1
        val cardVal = if (cardOk) cardExtraPx.coerceAtLeast(0) else -1
        val raw = maxOf(barVal, cardVal).coerceAtLeast(0)
        val bottom = if (cardVal >= barVal) cardBottomPx else probeBottomPx
        val from = if (cardVal >= barVal) cardSource else "SystemUI 探针"
        val cap = (PROBE_MAX_DP * context.resources.displayMetrics.density).toInt()
        val value = if (raw > cap) 0 else raw
        if (value != lastPx) {
            IslandTapDiag.recordEvent(context, "采用", "${value}px", "LiveReserve", "$from：卡底 ${bottom}px")
        }
        assignPx(value, "探针卡底")
        lastSource = if (value > 0) "$from：卡片底边 ${bottom}px → 让位 ${value}px"
        else "$from：没有展开的卡片（底=${bottom}px）"
        return value
    }

    fun px(context: Context): Int {
        appCtx = context.applicationContext ?: context
        // 实况让位是 Flyme 实况胶囊专有的东西：卡片画在状态栏那一条里，
        // 我们不躲就会被盖住。别的 ROM（Honor/鸿蒙/AOSP）没有这套实况，
        // 让位只会白把胶囊推下去，所以直接不启用。
        if (!RomCompat.isFlyme) {
            assignPx(0, "非Flyme")
            lastSource = "非 Flyme 系统（${RomCompat.flymeVersion ?: Build.DISPLAY}），不启用实况让位"
            return 0
        }
        // 测试通道：直接把让位钉死，绕开一切判据，只验证「谁去搬面板」
        if (forcedPx > 0) {
            assignPx(forcedPx, "强制")
            lastSource = "让位测试：固定 ${forcedPx}px"
            return forcedPx
        }
        // ── 唯一硬判据：SystemUI 里那条通知行 ──
        // 卡就是通知面板窗里的 ExpandableNotificationRow（截图逐像素：导航卡 125..337、
        // 自造卡 125..394，同一扇窗同一行，只有高度不同）。这一路量到过之后，
        // 让位就只由它决定：行在屏按实测底边让，行不在屏立刻回原位 ——
        // 有实况不再等于要让位（用户 2026-12-12 定：能准确判断了就别一直让）。
        if (cardRowAt > 0L) {
            val dmR = context.resources.displayMetrics
            // 收起判定必须在让位判定之前：卡已经缩成小胶囊时，2040 那份副本还挂着
            // shade=1，cardRowHold 会一直返回 true，回位就永远等不到。
            if (cardGone()) {
                assignPx(0, "行=无")
                // 文案要说清是哪条判据让它归位的。旧文案写死「栏窗落回或面板窗不在屏」，
                // 栏窗那条判据早撤了，连续三轮排查都拿这句话当「新逻辑已生效」的证据。
                val nowG = android.os.SystemClock.elapsedRealtime()
                val why = when {
                    collapsedActive() -> "折叠锁未过期 ${nowG - collapsedAt}ms"
                    cardRowShadeAt > 0L && cardRowShade == 0 -> "面板窗2040不在屏"
                    rowEmptySince > 0L && nowG - rowEmptySince >= ROW_GONE_MS ->
                        "行缺失 ${nowG - rowEmptySince}ms"
                    else -> "已判收起"
                }
                lastSource = "卡片收起（$why），回原位"
                return 0
            }
            if (cardRowHold()) {
                val v = tierFor(cardRowBottom, dmR.density)
                if (lastPx > 0 && kotlin.math.abs(v - lastPx) < 4) return lastPx
                val tier = if (cardRowBottom > ONE_CARD_BOTTOM_PX) "两张卡档" else "一张卡档"
                assignPx(v, "通知行")
                lastSource = "卡片在屏：行底 ${cardRowBottom}px → $tier ${v}px"
                return v
            }
            // 行每 400ms 采一次，中间那一拍没采到不算「卡没了」，短暂维持上一拍，避免上下抽
            val age = android.os.SystemClock.elapsedRealtime() - cardRowAt
            if (age < 2000L && lastPx > 0) {
                lastSource = "通知行短暂断拍 ${age}ms，维持 ${lastPx}px"
                return lastPx
            }
            assignPx(0, "行=无")
            lastSource = "卡片不在屏（通知行 ${age}ms 未见），回原位"
            return 0
        }
        // Aicy 探针优先：卡是它画的（SurfaceControlViewHost 托管的
        // com.meizu.suggestion_floatball 浮窗），底边由它自己报，比任何旁证都准。
        if (cardEverMeasured) {
            val dmA = context.resources.displayMetrics
            if (aicyCardOnScreen() && cardBottomPx > 0) {
                val target = cardBottomPx + (8 * dmA.density).toInt()
                val v = (target - REST_TOP_PX)
                    .coerceIn(0, (MAX_AVOID_DP * dmA.density).toInt())
                assignPx(v, "Aicy卡")
                lastSource = "Aicy 自报：卡底 ${cardBottomPx}px → 让位 ${v}px"
                return v
            }
            assignPx(0, "Aicy卡=无")
            lastSource = "Aicy 探针在线：卡片不在屏，不让位"
            return 0
        }
        // 卡窗判据优先：19:07 实测卡片就是那扇独立 ty2005 浮窗（880x182@193，可视底 338）。
        // 一旦这扇窗被看见过一次，让位就只由它决定 —— 通知在不在、触层「示」都不再参与。
        // 这正是「实况通知在、卡片没在屏也让 182」的病根：老逻辑第一道门只查通知有无。
        if (cardWinKnown) {
            if (cardWinPx > 0 && cardWinOnScreen()) {
                assignPx(cardWinPx, "卡窗")
                lastSource = "卡片在屏：让位 ${cardWinPx}px（卡底 ${cardWinBottom}）"
                return cardWinPx
            }
            // 卡窗只活约 3 秒，一消失就归 0 会让胶囊「让一下又弹回」（20:38:08 182 → 20:38:19 0）。
            // 实况还在占位时不要归零，直接落到下面「有实况就让」的恒定 182 去，稳定不抖。
            if (rows > 0 && lastLive.isNotEmpty()) {
                lastSource = "卡窗刚消失但实况还在，落到恒定让位"
            } else {
                assignPx(0, "卡窗=无")
                lastSource = "卡窗判据在线：卡片不在屏，不让位"
                return 0
            }
        }
        val dm = context.resources.displayMetrics
        val base = baseStatusBarPx(context)

        val margin = (8 * dm.density).toInt()
        // 实况卡本身最高 120dp（330px）。任何一路量出比它还高的数，量的都不是卡片：
        // 13:40 那串 528 / 253 就是「压根没有实况通知」时，宿主窗树扫到动画中的组算出来的。
        val cardCap = (120f * dm.density).toInt()

        // 存在性：实况通知还在占位（refresh() 里按包锁存），或者 2005 卡窗此刻还在屏。
        // 后者是 21:14 那一晚补的：Aicy 的通知每秒撤了重发、还会整段断 6 秒，
        // 只认通知的话导航途中胶囊会弹回去压住卡片；卡还在屏就不该回位。
        val cardHold = win2005Hold()
        // 两条都没有才回 0 —— 探针、宿主、insets 一律不许翻案，这是「收起立刻回位」的唯一出口。
        if ((rows <= 0 || lastLive.isEmpty()) && !cardHold) {
            // 无障碍开着的时候，它比「有没有通知」更可信：Aicy 那条通知会每秒撤了重发，
            // 而窗口表说的是卡片此刻到底展没展开。
            if (a11yReported && a11yExtraPx > 0) {
                assignPx(a11yExtraPx, "无障碍")
                lastSource = "无障碍：${a11ySource} → 让位 ${a11yExtraPx}px（通知已撤，卡还在）"
                return a11yExtraPx
            }
            // 15:16 实测：Aicy 那条约每秒被撤一次再重发（removed reason=10，渠道 importance=none），
            // 一断就归零 = 胶囊上下每秒跳一次。断档 900ms 以内维持上一拍，真的没了再回位。
            val nowU = android.os.SystemClock.elapsedRealtime()
            if (noLiveSince == 0L) noLiveSince = nowU
            val gap = nowU - noLiveSince
            if (gap < NO_LIVE_HOLD_MS && lastPx > 0) {
                lastSource = "实况短暂断档 ${gap}ms，维持 ${lastPx}px"
                return lastPx
            }
            assignPx(0, "无占位")
            lastSource = "没有实况占位，不让位"
            return 0
        }
        noLiveSince = 0L

        // 卡窗判据（dev-577）：SystemUI 直接从窗口表里看到那张 880x182 的实况卡浮层，
        // 它和卡片同生共死、和通知栏无关（14:51 实测：出现 3.16 秒，栏全程 84）。
        // 一旦这一路报过一次真值，就以它为准：在屏按底边让，不在屏立刻归 0。
        // 卡窗只留观测：2005:880x182 是导航更新时弹的瞬时提示（3 秒），不是卡片本体。
        // 卡片本体常驻在状态栏那扇窗里（ty2000 84→495），所以这里不再拿它当 0 的依据。
        if (CARDWIN_DRIVES_RESERVE && cardWinKnown && false) {
            if (cardWinPx > 0) {
                assignPx(cardWinPx, "卡窗")
                lastSource = "卡窗在屏：让位 ${cardWinPx}px（卡窗底 ${cardWinBottom}）"
                return cardWinPx
            }
            if (!IslandPrefs.liveReserveAlways(context)) {
                assignPx(0, "卡窗=无")
                lastSource = "卡窗判据在线：卡片不在屏，不让位"
                return 0
            }
            lastSource = "卡窗判据在线：卡片不在屏，常驻让位兜底"
        }

        // 无障碍一旦开着就是唯一凭据：它读的是系统窗口表 + 状态栏树里的文字，
        // 给的是「确认展开 / 确认收起」的离散状态，比「有没有通知」准得多。
        // 以前这一支排在固定 182 后面，被 if (true) 直接短路掉，从来没跑过。
        if (a11yReported) {
            val rawA = a11yExtraPx.coerceAtLeast(0)
            val capA = (MAX_AVOID_DP * dm.density).toInt()
            if (rawA > capA) {
                assignPx(0, "无障碍超限")
                lastSource = "无障碍报了 ${rawA}px > 上限 ${capA}px，判为满屏装饰层（${a11yDump}）"
                return 0
            }
            assignPx(rawA, "无障碍")
            lastSource = "无障碍：${a11ySource} → 让位 ${rawA}px"
            return rawA
        }

        // 「有实况就让」：导航在就固定 268，导航没了上面那条已经回了 0，中间不猜状态、不抖。
        // 以用户实际看到为准：导航一开，卡片就一直挂在面板上方，不存在「收起态」。
        // 所以有实况就固定让 182，不再看开关、不再猜窗口。
        if (true) {
            // 缺口补足口径：目标位 = 卡片可视底 338 + 8dp = 360，减去面板静止顶 178 仍是 182；
            // 胶囊本身已经低到目标位以下时这里是 0，不再往下推。「够低就不让」。
            val target = cardBottomPx() + margin
            val maxGap = (128 * dm.density).toInt()
            val value0 = (target - REST_TOP_PX).coerceIn(0, maxGap)
            if (value0 != lastPx) {
                IslandTapDiag.recordEvent(
                    context, "采用", "${value0}px", "LiveReserve",
                    "实况在占位 → 缺口让位 ${value0}px（目标 ${target} − 静止 ${REST_TOP_PX}）"
                )
            }
            assignPx(value0, "缺口")
            lastSource = "实况在占位：缺口让位 ${value0}px（目标位 ${target}px，静止位 ${REST_TOP_PX}px）"
            return value0
        }

        // 探针接管先关掉：16:56 实测卡片窗在展开瞬间会 236↔0 连翻，直接把让位推成跳。
        // 探针继续量、继续进诊断，等去抖验证过再打开这一支。
        if (PROBE_DRIVES_RESERVE) {
            val probePx = probeReserve(context)
            // 探针量到高度：直接采用，它和卡片同一帧。
            if (probePx > 0) return probePx
            // 探针说 0 且无障碍也没开：认 0
            if (probePx == 0 && !a11yReported) return 0
        }

        // 无障碍排在最先：它看的是全系统窗口表，别的进程建的 overlay 也在里面，
        // 而且能给出真实 bounds。它说没有卡片压下来，那就是真没有。
        if (a11yReported) {
            val raw = a11yExtraPx.coerceAtLeast(0)
            // 熔断：满屏装饰层（通知面板 / 手势区）会被「贴顶 + 够宽」误命中。
            val cap = (MAX_AVOID_DP * dm.density).toInt()
            if (raw > cap) {
                assignPx(0, "无障碍超限")
                lastSource = "无障碍报了 ${raw}px > 上限 ${cap}px，判为满屏装饰层，不让位（${a11yDump}）"
                Log.w(TAG, "A11Y 让位异常 $raw px > $cap px，已丢弃：${a11yDump}")
                return 0
            }
            if (raw != lastPx) {
                IslandTapDiag.recordEvent(context, "采用", "${raw}px", "LiveReserve", a11ySource)
            }
            assignPx(raw, "无障碍")
            lastSource = if (raw > 0) {
                "无障碍实测：实况卡片压下来 ${raw}px（${a11ySource}）"
            } else {
                "无障碍：没有展开的实况卡片，不让位（${a11yDump}）"
            }
            return raw
        }

        // 宿主实测：只有「量到了，而且不超过一张卡」才认。
        // 它靠窗名扫子树，没有实况时也会扫到正在做动画的那一层，报出 528 这种数。
        if (hostReported && hostExtraPx > 0) {
            val measured = hostExtraPx
            if (measured <= cardCap) {
                assignPx(measured, "宿主")
                lastSource = "宿主实测：实况弹窗压下来 ${measured}px（${hostSource}）"
                return measured
            }
            lastSource = "宿主报了 ${measured}px > 一张卡 ${cardCap}px，判为动画中的组，忽略"
        }

        val n = rows
        // 宿主没回（模块没进 SystemUI / 旧内核）：退回实测 insets，同样不许超一张卡
        val ins = insetsPx
        if (base > 0 && ins > base + 2) {
            val raw = ins - base
            if (raw <= cardCap) {
                assignPx(raw, "insets")
                lastSource = "实测 insets ${ins}px − 基线 ${base}px"
                return lastPx
            }
            lastSource = "insets ${ins}px 超出卡高 ${cardCap}px，判为状态栏抖动，忽略"
        }
        val perDp = IslandPrefs.liveAvoidDp(context)
        if (perDp <= 0) {
            assignPx(0, "条数=0")
            lastSource = "按条数 ${n}×${perDp}dp（设置 0 = 不让位）"
            return 0
        }
        val px = (perDp * n * dm.density).toInt()
        assignPx(px, "条数")
        lastSource = if (hostReported) {
            "按条数 ${n}×${perDp}dp（宿主没认出实况窗）"
        } else {
            "按条数 ${n}×${perDp}dp"
        }
        return px
    }

    /** 诊断：让位高度到底怎么来的 */
    fun heightDiag(context: Context): String {
        val base = baseStatusBarPx(context)
        val at = if (insetsAt > 0L) {
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(insetsAt))
        } else "未采"
        val host = if (!hostReported) "还没回"
        else "${hostExtraPx}px 展开=${if (hostExpanded) "是" else "否"}（${hostSource}）"
        // 卡片探针那一段放在最前面：诊断文本很长，复制时常被从尾巴截掉，
        // 而这段是现在唯一能定位「卡片 View 叫什么、多高」的东西，不能被截。
        val segs = hostDump.split("‖").map { it.trim() }
        val probe = segs.firstOrNull { it.startsWith("卡片探针") }
            ?: "未上报（探针要重启作用域才装得上）"
        val layer = segs.firstOrNull { it.startsWith("层：") } ?: "无（宿主 dump 还是旧格式）"
        // 窗探针（system_server 侧）放最前：它现在带着「自定义窗 u/s/p」，是唯一能指名道姓
        // 「这扇 2005 是谁开的」的东西，排在后面必然被复制截断。
        val blk = "行底：${rowDiagText()} ｜ 采用=${lastPx}px（${lastSource}）\n" +
            "卡片进程文字：${cardTextsText()}\n" +
            "系统框架窗探针：${wmDiagText()}\n" +
            "卡片探针：$probe\n层探针：$layer\n" +
            "insets=${if (insetsPx < 0) "未取到" else "${insetsPx}px"} ｜ 基线=${base}px ｜ " +
            "采样=$at ｜ 采用=${lastPx}px（${lastSource}）｜ 最近让位=${lastChangeText()}" +
            "${if (lastBackDetectMs >= 0) "（收起检测 ${lastBackDetectMs}ms）" else ""} ｜ 让位史=${changeHistoryText()}\n实况弹窗：$host\n" +
            "通知行底：${rowDiagText()}\n" +
            "卡片进程探针：${if (cardAt > 0L) "${cardExtraPx}px 底=${cardBottomPx} ${cardSource} 新鲜=${cardFresh()}"
            else if (cardProbeAlive) "已装载，但一次都没量到卡片窗"
            else "没装载（作用域里没勾「Aicy 建议 / 系统界面工具」或模块没重启作用域）"}\n" +
            "截图测卡：${ScreenProbe.text} ｜ 图层差异：${SfDiff.text}\n" +
            "窗探针史：${wmHistText()}\n" +
            "无障碍：${if (a11yReported) "${a11yExtraPx}px ｜ ${a11ySource} ｜ ${a11yDump}"
            else "未开启（探针只看得见 SystemUI 自己的窗，桌面实况卡在别的进程，量不到）"}" +
            " ｜ 消费者=${consumerCount()}\n" +
            A11yWindows.historyText() + "\n" +
            A11yWindows.contentText() + "\n" +
            "时间链（实况→让位→采用→落位）：\n" +
            IslandTapDiag.formatCompact(context, 14) + "\n" +
            "实况窗候选：$hostDump"
        // 硬顶：这一整块曾经涨到 8 万字，手机端粘不全还看不出重点。核心项排在最前，
        // 超了就截尾巴并标出总字数，不静默丢。
        return if (blk.length <= 4000) blk else blk.take(4000) + "…[共${blk.length}字，已截断]"
    }

    /**
     * 精简诊断：只留定位让位问题必看的两行 —— 行底/采用值，以及卡片探针的关键段。
     * 用户长期抱怨完整诊断太长（复制一次两三千字），默认走这一条；完整版在诊断页切。
     */
    fun briefDiag(context: Context): String {
        val full = heightDiag(context)
        val first = full.lineSequence().firstOrNull { it.startsWith("行底：") }.orEmpty()
        val probe = full.lineSequence().firstOrNull { it.startsWith("卡片探针：") }.orEmpty()
        // 探针一行十几段，只留前 8 段：探针版本 / 胶囊View / 组视 / 495底 / 卡行 / 行频 / 行态 / 栏窗高
        val probeShort = probe.split("｜").take(8).joinToString("｜").trim()
        return buildString {
            if (first.isNotBlank()) appendLine(first)
            if (probeShort.isNotBlank()) appendLine(probeShort)
            // dev-905：精简诊断也带上 system_server 抓窗状态（构建号 + 抓窗源/成败/失败注），
            // 否则条带=无时看不到到底是旧 system_server、待机还是 fallback 抛错
            append("系统框架：" + wmStripBrief())
        }
    }

    /** dev-905：精简版 system_server 抓窗摘要（wm note 的 候选= 之前那段） */
    fun wmStripBrief(): String {
        if (!wmProbeAlive) return "没装载（作用域里没勾「系统框架」或没重启手机）"
        if (wmNoteAt <= 0L) return "已装载，心跳还没来"
        val end = wmNote.indexOf(" 候选=")
        val part = if (end > 0) wmNote.substring(0, end) else wmNote.take(220)
        val age = (android.os.SystemClock.elapsedRealtime() - wmNoteAt) / 1000.0
        return "$part（%.1fs 前）".format(age)
    }

    /**
     * 实况字段全量快照。
     *
     * Flyme 16 上 `LiveReserve.rows` 一直是 0，两种可能：系统真没画实况，或者键名变了。
     * 这条 dump 直接摊开「通知里到底给了什么键、什么值」，一次就能分清是哪种 ——
     * 不用再靠猜键名改 `FlymeLive.parse`。
     */
    fun dumpActive(active: Array<StatusBarNotification>?): String {
        val list = active ?: return "拿不到 activeNotifications"
        val out = ArrayList<String>(3)
        for (sbn in list) {
            val n = sbn.notification ?: continue
            val ex = n.extras ?: continue
            val keys = ex.keySet()
            val liveLike = keys.any { it.contains("live", true) } ||
                sbn.packageName in DOUBLE_ROW_PKGS
            if (!liveLike) continue
            val sb = StringBuilder()
            sb.append(sbn.packageName).append(" id=").append(sbn.id)
            sb.append(" flags=0x").append(Integer.toHexString(n.flags))
            for (k in keys) {
                val v = runCatching { ex.get(k) }.getOrNull()
                if (v is Bundle) {
                    sb.append(" 【").append(k).append("={")
                    v.keySet().forEach { k2 ->
                        sb.append(k2).append('=')
                            .append(shortVal(runCatching { v.get(k2) }.getOrNull())).append(' ')
                    }
                    sb.append("}】")
                } else {
                    sb.append(' ').append(k).append('=').append(shortVal(v))
                }
            }
            out.add(sb.toString())
            if (out.size >= 3) break
        }
        return if (out.isEmpty()) "没有带 live 字段的通知" else out.joinToString("\n")
    }

    /** 值太长会撑爆诊断页，截断到 46 字 */
    private fun shortVal(v: Any?): String {
        val one = (v?.toString() ?: "null").replace('\n', ' ')
        return if (one.length <= 46) one else one.take(46) + "…"
    }

    /** 位置设置变了（用户拖动 y 或改让位 dp）：只通知，不改条数 */
    fun notifyChanged() {
        // 时间链：没有消费者就是「判了但没人动」——11:51 那次 236px 之后就断在这里
        if (listeners.isEmpty()) {
            val ctx = appCtx
            val now = android.os.SystemClock.uptimeMillis()
            if (ctx != null && now - lastOrphanAt > 3000L) {
                lastOrphanAt = now
                IslandTapDiag.recordEvent(
                    ctx, "让位", "悬空", "LiveReserve",
                    "值=${a11yExtraPx.coerceAtLeast(0)}px，但没有大胶囊窗订阅，没人消费"
                )
            }
        }
        for (l in listeners) runCatching { l() }
    }

    /**
     * 双行实况包名：这些 App 的在途卡片（外卖进度 / 驾车导航）比普通实况高一行，
     * 一条占**两个实况位**，胶囊按 2× 每条让位高度下移。
     */
    private val DOUBLE_ROW_PKGS = setOf(
        "com.sankuai.meituan",                 // 美团
        "com.sankuai.meituan.takeoutnew",     // 美团外卖
        "com.baidu.BaiduMap",                  // 百度地图
        "com.meizu.suggestion"                // 魅族系统生成的实况建议卡
    )

    /**
     * 兜底识别：这些包没按 Flyme 实况 extras 发通知，但常驻（在途）通知本身就是
     * 状态栏那张卡片 —— 导航中 / 配送中一直在，结束后通知撤掉。
     */
    private fun fallbackLive(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName !in DOUBLE_ROW_PKGS) return false
        val n = sbn.notification ?: return false
        return (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
    }

    /** 一条实况占几个位：双行包 ×2，其余 ×1 */
    private fun weight(pkg: String?): Int = when {
        // 魅族系统生成的实况卡（导航 / 卫星信号 / 骑行中…）实测只有一行、约 78dp，
        // 06:33 那颗「卫星信号弱」在屏上量出来 ~200px。跟着 DOUBLE_ROW_PKGS 算 2 位，
        // 让位会翻成 156dp，把下面小面板顶出屏幕。外卖那种带进度条的另算，先只认双行包。
        pkg == "com.meizu.suggestion" -> 1
        pkg in DOUBLE_ROW_PKGS -> 2
        else -> 1
    }

    /** 最近一次实况占用的逐条快照（诊断用）：包名 / 位 / 文案 */
    @Volatile
    private var lastLive: List<String> = emptyList()

    /**
     * 见过的实况包 → 最后一次「确实带实况字段」的时刻。
     *
     * Flyme 的导航通知每秒重发一次，其中一部分更新不带 `notification.live.capsuleStatus`；
     * 按「这一拍带没带字段」算条数，会让 rows 1↔0 每秒翻（13:36 让位史里 214/0 交替就是这么来的）。
     * 改成按包锁存：见过一次就记下，只要这个包还有活动通知就一直算占位；
     * 通知真被撤了（导航结束）包从活动列表里消失，立刻释放 —— 这也是「收起马上回位」的唯一依据。
     */
    private val latchedPkg = HashMap<String, Long>()
    private val latchedWhy = HashMap<String, String>()

    /**
     * 实况操作态的时间线。
     *
     * 用户没法在展开时看诊断——一点 App 实况就收。所以 `op` / `capsuleStatus` 一变就记一条，
     * 展开那几秒的值留在历史里，收起后再翻。
     */
    private val opHist = ArrayList<String>(8)
    private val opHistAt = ArrayList<Long>(8)
    private var lastOpKey = ""
    private val opFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
    private const val OP_MAX = 8
    private const val OP_KEEP_MS = 180_000L

    private fun recordOp(occupants: List<String>) {
        val key = if (occupants.isEmpty()) "无实况" else occupants.joinToString(" ｜ ")
        if (key == lastOpKey) return
        lastOpKey = key
        val now = android.os.SystemClock.uptimeMillis()
        opHist.add("${opFmt.format(java.util.Date())} $key")
        opHistAt.add(now)
        while (opHist.size > OP_MAX) {
            opHist.removeAt(0)
            opHistAt.removeAt(0)
        }
        while (opHistAt.isNotEmpty() && now - opHistAt.first() > OP_KEEP_MS) {
            opHist.removeAt(0)
            opHistAt.removeAt(0)
        }
    }

    /** 诊断：当前是谁在占实况位（逐条包名 + 位数 + 文案），没有就写无 */
    fun diagText(): String {
        val list = lastLive
        val head = if (list.isEmpty()) {
            "无实况占用（命中键=${FlymeLive.lastCapsuleKey}）"
        } else {
            "命中键=${FlymeLive.lastCapsuleKey} ｜ " + list.joinToString(" ｜ ")
        }
        val hist = if (opHist.isEmpty()) "无" else opHist.joinToString(" ； ")
        return "$head\n操作态历史：$hist"
    }

    /** 按当前活动通知重算条数；条数变了才回调（避免每秒 notify 触发无意义重排） */
    fun refresh(context: Context, active: Array<StatusBarNotification>?) {
        appCtx = context.applicationContext ?: context
        val list = active ?: return
        val now = System.currentTimeMillis()
        val activePkgs = HashSet<String>()
        for (sbn in list) {
            val pkg = sbn.packageName ?: continue
            activePkgs.add(pkg)
            val live = isLiveCapsule(sbn.notification)
            val fallback = !live && fallbackLive(sbn)
            if (!live && !fallback) continue
            // 一见到就锁存：中间态不带字段也不会被当成「收起」
            latchedPkg[pkg] = now
            latchedWhy[pkg] = if (live) liveLabel(sbn.notification) else "常驻在途卡片"
        }
        // 包没有活动通知了（导航结束 / 卡片被撤）立刻释放
        latchedPkg.keys.retainAll(activePkgs)
        latchedWhy.keys.retainAll(latchedPkg.keys)

        var n = 0
        val occupants = ArrayList<String>(4)
        for (pkg in latchedPkg.keys) {
            val w = weight(pkg)
            n += w
            occupants.add("$pkg（${latchedWhy[pkg] ?: "实况"}）×$w")
        }
        lastLive = occupants
        recordOp(occupants)
        if (n == rows) return
        Log.d(TAG, "live reserve rows: $rows -> $n（锁存 ${latchedPkg.size} 包）")
        rows = n
        notifyChanged()
    }

    /** 诊断用的短标签：实况类型 + 操作态 + 文案前几个字，够认出是哪张卡片 */
    private fun liveLabel(n: Notification?): String {
        val info = FlymeLive.parse(n) ?: return "实况"
        val content = info.content?.replace('\n', ' ')?.take(14)
        // operation 是 Flyme 给的「操作态」，展不展开只能指望它（capsuleStatus 只有 0/1）
        val type = info.liveType?.let { "type$it" } ?: "实况"
        val op = info.operation?.let { "/op$it" }.orEmpty()
        return if (content.isNullOrBlank()) "$type$op" else "$type$op $content"
    }

    fun isLiveCapsule(n: Notification?): Boolean =
        FlymeLive.parse(n)?.drawn == true

    /** 诊断：把当前占位的实况逐条列出来，方便对上「到底是谁在挤位置」 */
    fun describe(context: Context, active: Array<StatusBarNotification>?): String {
        val list = active.orEmpty()
        val items = list.mapNotNull { sbn ->
            describeLive(sbn)?.let { "${sbn.packageName}：$it" }
        }
        if (items.isEmpty()) return "无实况通知"
        return items.joinToString("\n")
    }

    /** 单条实况的诊断描述（含兜底双行卡片）；不是实况返回 null */
    fun describeLive(sbn: StatusBarNotification): String? {
        val d = FlymeLive.describe(sbn.notification)
        if (d != null) return d
        if (fallbackLive(sbn)) return "常驻在途卡片 ×2位"
        return null
    }
}
