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
    private val pxFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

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
        if (value != lastPx) {
            lastPx = value
            lastPxAt = System.currentTimeMillis()
            synchronized(pxHist) {
                val who = if (rawValue > cap) "超上限" else tag
                pxHist.add("${pxFmt.format(java.util.Date(lastPxAt))} ${value}px${if (who.isBlank()) "" else " $who"}")
                while (pxHist.size > 8) pxHist.removeAt(0)
            }
        }
        return value
    }

    /** 诊断：最近一次让位变化「值@时刻」，从没变过就写无记录 */
    fun lastChangeText(): String {
        if (lastPxAt <= 0L) return "无记录"
        val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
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
        return "$wmNote（%.1fs 前）".format(age)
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

    /** 状态栏窗里那个 495 高子 View 的高度（卡片在屏的唯一标志；两行时应更长） */
    @Volatile var cardTallUp: Int = 0
        private set

    fun onCardWinState(extraPx: Int, bottomPx: Int = 0, tallPx: Int = 0) {
        cardWinBottom = bottomPx
        // 高窗降到 84 就代表卡片真的收起来了，必须当场清掉：
        // 只认「有值才写」的话，收起后这个数会一直停在 495，让位就永远不回来。
        cardTallUp = if (tallPx >= 300) tallPx else 0
        val next = extraPx.coerceAtLeast(0)
        if (next > 0) cardWinKnown = true
        cardWinAt = android.os.SystemClock.elapsedRealtime()
        if (next != cardWinPx) {
            cardWinPx = next
            notifyChanged()
        }
    }

    fun onCardProbeState(extraPx: Int, bottomPx: Int, source: String) {
        cardBottomPx = bottomPx
        cardAt = android.os.SystemClock.elapsedRealtime()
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

    /** 无占位要持续这么久才认，短暂断档维持上一拍（Aicy 每秒撤一次通知，立刻归零就是全屏跳） */
    private const val NO_LIVE_HOLD_MS = 900L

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

    fun hasLive(): Boolean = touchExpanded

    /** 卡片此刻在不在屏（诊断用，只看高窗，不参与决策） */
    fun cardOnScreen(): Boolean = cardTallUp >= 300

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
        val dm = context.resources.displayMetrics
        val base = baseStatusBarPx(context)
        val margin = (8 * dm.density).toInt()
        // 实况卡本身最高 120dp（330px）。任何一路量出比它还高的数，量的都不是卡片：
        // 13:40 那串 528 / 253 就是「压根没有实况通知」时，宿主窗树扫到动画中的组算出来的。
        val cardCap = (120f * dm.density).toInt()

        // 存在性只认一条：还有没有实况在占位（refresh() 里按包锁存，通知还在就算在）。
        // 没有就直接 0 —— 探针、宿主、insets 一律不许翻案，这是「收起立刻回位」的唯一出口。
        if (rows <= 0 || lastLive.isEmpty()) {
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
        return "卡片探针：$probe\n层探针：$layer\n" +
            "insets=${if (insetsPx < 0) "未取到" else "${insetsPx}px"} ｜ 基线=${base}px ｜ " +
            "采样=$at ｜ 采用=${lastPx}px（${lastSource}）｜ 最近让位=${lastChangeText()} ｜ 让位史=${changeHistoryText()}\n实况弹窗：$host\n" +
            "卡片进程探针：${if (cardAt > 0L) "${cardExtraPx}px 底=${cardBottomPx} ${cardSource} 新鲜=${cardFresh()}"
            else if (cardProbeAlive) "已装载，但一次都没量到卡片窗"
            else "没装载（作用域里没勾「Aicy 建议 / 系统界面工具」或模块没重启作用域）"}\n" +
            "系统框架窗探针：${wmDiagText()}\n" +
            "窗探针史：${wmHistText()}\n" +
            "无障碍：${if (a11yReported) "${a11yExtraPx}px ｜ ${a11ySource} ｜ ${a11yDump}"
            else "未开启（探针只看得见 SystemUI 自己的窗，桌面实况卡在别的进程，量不到）"}" +
            " ｜ 消费者=${consumerCount()}\n" +
            A11yWindows.historyText() + "\n" +
            A11yWindows.contentText() + "\n" +
            "时间链（实况→让位→采用→落位）：\n" +
            IslandTapDiag.formatCompact(context, 14) + "\n" +
            "实况窗候选：$hostDump"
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
