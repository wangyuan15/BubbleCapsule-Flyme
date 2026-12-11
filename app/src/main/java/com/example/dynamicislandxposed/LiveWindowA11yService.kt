package com.example.dynamicislandxposed

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 实况胶囊有没有展开 —— 用无障碍的窗口表来判断。
 *
 * 为什么绕到这条路：
 * - SystemUI 进程的 `WindowManagerGlobal` 只能看自己的窗，实况卡片不在里面（dev-448 栏树历史全程没变化）；
 * - `dumpsys window windows` 在 Flyme 上被裁到只剩 `mAttrs`，连 `mFrame` 都不打（dev-455/456 实测）；
 * - `WindowInsets` 也不变，展开的卡片是浮在状态栏下面的，不撑状态栏。
 *
 * `AccessibilityService.getWindows()` 是系统级窗口列表，能拿到别进程的 overlay，
 * 而且只给 `getBoundsInScreen()`，不需要读节点内容。判据就是一条几何：
 * **有一扇窗够宽、贴顶、底边压过状态栏基线 16dp 以上 → 实况展开了**。
 *
 * 服务没开时 [LiveReserve.a11yReported] 一直是 false，让位退回旧的口径，不影响现有行为。
 */
class LiveWindowA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 只要窗口变化事件，不要文字变化：这里只量几何
        runCatching {
            serviceInfo = serviceInfo.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                notificationTimeout = 80
                // 关键：没有这个 flag，getWindows() 只给有限的几扇（当前焦点链），
                // 别的进程建的浮层一律看不到。XML 里也写了，这里再显式补一道，
                // 防止 apply 改写 serviceInfo 时把它冲掉。
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }
        A11yWindows.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 事件当节拍用，真正的数据在 tick 里轮询（窗口尺寸变化不一定发事件），
        // 但事件内容本身也是线索：点开实况那一刻系统发了什么，历史里留得下。
        if (event != null) {
            A11yWindows.recordEvent(event)
            // 事件带了 windowId 就直接单取那一扇：比全表快照稳，也不会被别的窗盖掉
            val id = runCatching { event.windowId }.getOrDefault(-1)
            val hint = runCatching { event.source?.window }.getOrNull()
            A11yWindows.sampleWindow(id, hint)
        }
        A11yWindows.kick()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        A11yWindows.detach("服务已关闭")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        A11yWindows.detach("服务已销毁")
        super.onDestroy()
    }
}

/** 无障碍窗口表的采样器：700ms 一轮，变化才回调重排 */
object A11yWindows {

    private const val POLL_MS = 250L

    /** 事件触发采样的最小间隔：实况展开动画期间窗口事件会连发，不节流会狂扫窗口表 */
    private const val MIN_GAP_MS = 50L

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var service: AccessibilityService? = null

    /** 兜底轮询：窗口尺寸渐变时不一定有事件，250ms 扫一遍 */
    private val poller = object : Runnable {
        override fun run() {
            runCatching { tick() }
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** 事件触发的即时采样（只排一次，新事件会把它顶掉） */
    private val oneShot = Runnable { runCatching { tick() } }

    /** 上一次真正采样完成的时间（节流用） */
    private var lastTickAt = 0L

    /** 诊断：上一轮看到几扇窗、最高压到多少 */
    @Volatile
    var lastDump: String = "还没跑"
        private set

    @Volatile
    var lastExtra: Int = -1
        private set

    /** 窗口表签名（可见性 + 尺寸），变了记一条历史：展开那几秒的窗口表靠它留下 */
    private var lastSig = ""

    /**
     * 窗口 id → 上一拍的 [top, height]。
     *
     * 用途是把「我们自己画的大胶囊承接窗」从实况卡片里摘出去：两者的形状、
     * 宽度、贴顶程度完全一样（1080 通栏、236 高），唯一的区别是承接窗会跟着
     * 让位一起平移，而系统画的实况卡片位置固定。
     */
    private val geoHist = HashMap<Int, IntArray>()

    /** 已确认是承接窗的 id：永久排除，直到该窗口消失（id 会被系统复用，消失就解封） */
    private val followerIds = HashSet<Int>()

    private const val HIST_MAX = 8
    private const val HIST_KEEP_MS = 120_000L
    private val winHist = ArrayList<String>(HIST_MAX)
    private val winHistAt = ArrayList<Long>(HIST_MAX)

    /** 事件流历史：点开实况那一刻系统发了什么事件 */
    private const val EV_MAX = 10
    private val evHist = ArrayList<String>(EV_MAX)
    private var lastEvKey = ""

    /** 让位值历史：展开那一下到底让了多少 */
    private const val HIT_MAX = 12
    private val hitHist = ArrayList<String>(HIT_MAX)
    private val hitHistAt = ArrayList<Long>(HIT_MAX)
    private var lastHitExtra = -1

    /** 稳定化：最近见到的正值样本（值 + 时刻），用来算中位数和「多久没见到」 */
    private val hitSamples = ArrayList<Int>(8)
    private val hitSampleAt = ArrayList<Long>(8)
    private var lastHitAt = 0L

    /**
     * 最近一次见到正值后，保持多久才认「已收起」。
     *
     * 12-11 09:05 实测：实况卡片刷文案时，状态栏窗口在 84px 和 2400px 之间来回跳，
     * 卡片窗口只在拉满的那一拍可见（215px），收回那拍就合成掉了。
     * 空窗实测最长 2.9 秒（09:05:50 → 09:05:52），2.6 秒刚好漏过去，所以取 3 秒。
     *
     * 这条只决定「多久没见到才算收起」。真正的收起有更硬的信号：
     * 通知里没有实况了（见 [feed] 里的 rows 门控），那一刻立刻归零，不用等。
     */
    private const val HOLD_MS = 3000L

    /**
     * 中位数/最大值样本的保留时长。
     *
     * **必须 ≥ [HOLD_MS]**。12-11 09:18 的坑：把 HOLD_MS 提到 3 秒，这里却还是 1.5 秒，
     * 结果 1.5 秒后样本被清空，`fresh && hitSamples.isNotEmpty()` 的前半段成立、
     * 后半段失败，直接落到 else 归零——屏上就是 215→430→0 每 3 秒一轮的循环。
     */
    private const val SAMPLE_KEEP_MS = HOLD_MS + 500L

    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    /**
     * 记一条无障碍事件。
     *
     * 实况卡片如果不在窗口表里，那它展开时一定还是会发 `TYPE_WINDOW_STATE_CHANGED`
     * （或者 `TYPE_WINDOWS_CHANGED`）。把「谁发的、什么类、多大」记下来，
     * 下次点开实况再回来后翻历史，就知道该盯哪个类了。
     */
    fun recordEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString().orEmpty()
        val cls = e.className?.toString().orEmpty()
        val key = "$pkg|$cls|${e.eventType}"
        if (key == lastEvKey) return
        lastEvKey = key
        val r = Rect()
        // AccessibilityEvent 自己不带 bounds，得问它的 source 节点
        runCatching { e.source?.getBoundsInScreen(r) }
        val ty = when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WSC"
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "WC"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "WCC"
            else -> "ty${e.eventType}"
        }
        val short = cls.substringAfterLast('.')
        evHist.add(
            "${fmt.format(java.util.Date())} $ty ${pkg.substringAfterLast('.')}/$short" +
                " [${r.left},${r.top}][${r.right},${r.bottom}]"
        )
        while (evHist.size > EV_MAX) evHist.removeAt(0)
    }

    /** 诊断：窗口表变化历史 + 事件流，展开那几秒的样子留在这里 */
    fun historyText(): String {
        val now = android.os.SystemClock.uptimeMillis()
        while (winHistAt.isNotEmpty() && now - winHistAt.first() > HIST_KEEP_MS) {
            winHist.removeAt(0)
            winHistAt.removeAt(0)
        }
        while (hitHistAt.isNotEmpty() && now - hitHistAt.first() > HIST_KEEP_MS) {
            hitHist.removeAt(0)
            hitHistAt.removeAt(0)
        }
        val h = if (hitHist.isEmpty()) "无" else hitHist.joinToString(" ； ")
        val w = if (winHist.isEmpty()) "无" else winHist.joinToString(" ； ")
        val e = if (evHist.isEmpty()) "无" else evHist.joinToString(" ； ")
        return "让位史：$h\n窗史：$w\n事件史：$e"
    }

    fun attach(s: AccessibilityService) {
        service = s
        handler.removeCallbacks(poller)
        handler.post(poller)
    }

    fun detach(reason: String) {
        service = null
        handler.removeCallbacks(poller)
        handler.removeCallbacks(oneShot)
        LiveReserve.onA11yState(0, reason, lastDump)
    }

    /**
     * 事件一来说明实况正在动，必须马上量。
     *
     * 之前是 `schedule(120)`：事件到了还要再等 120ms，加上 700ms 轮询，
     * 实况展开到判出来最坏接近 1 秒，胶囊明显「慢半拍」。现在事件直接触发采样，
     * 只留 [MIN_GAP_MS] 的最小间隔——`TYPE_WINDOWS_CHANGED` 在动画期间会连发，
     * 不节流会一秒扫几十次窗口表。
     */
    fun kick() {
        handler.removeCallbacks(oneShot)
        val since = android.os.SystemClock.uptimeMillis() - lastTickAt
        handler.postDelayed(oneShot, if (since >= MIN_GAP_MS) 0L else MIN_GAP_MS - since)
    }

    fun isRunning(): Boolean = service != null

    private fun tick() {
        val s = service ?: return
        val base = LiveReserve.baseStatusBarPx(s)
        if (base <= 0) return
        lastTickAt = android.os.SystemClock.uptimeMillis()
        val dm = s.resources.displayMetrics

        val list = runCatching { s.windows }.getOrNull().orEmpty()
        val hits = ArrayList<String>(4)
        val all = ArrayList<String>(list.size)
        var best = 0
        var bestName = ""
        var bestTop = -1
        val alive = HashSet<Int>(list.size)
        // 第一遍：只记账，把「被我们推动的承接窗」先认出来。
        // 必须在判定之前，否则第一次平移那一拍还会被当成实况卡片用一次
        // （09:53:39 的 274/489 就是这么来的）。
        for (w in list) {
            val wid = runCatching { w.id }.getOrDefault(-1)
            if (wid < 0) continue
            val r = Rect()
            if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) continue
            alive += wid
            val prev = geoHist[wid]
            if (prev != null && !followerIds.contains(wid)) {
                val dTop = kotlin.math.abs(r.top - prev[0])
                val dH = kotlin.math.abs(r.height() - prev[1])
                // 整体平移、高度不变 = 被我们推动的承接窗。
                // 12-11 09:53 实测：宿主大胶囊窗 [0,63][1080,299] → [0,337][1080,573]
                // → [0,552][1080,788]，高度恒 236、top 每次 +215，底边正好等于宿主自己的 788。
                // 它被当成实况卡片后：让位→它跟着跑→跑过 top 上限判「离顶远」归零
                // →弹回原位→再命中，无限震荡。真卡片是系统画的，位置不动，不会被这条命中。
                if (dTop > 100 && dH < 20) followerIds += wid
            }
            geoHist[wid] = intArrayOf(r.top, r.height())
        }
        // 第二遍：正式判定
        for (w in list) {
            val v = judge(w, base, dm)
            if (v.tag.isBlank()) continue
            all += if (v.why == null) "${v.tag}√" else "${v.tag}·${v.why}"
            if (v.why != null) continue
            hits += "${v.name} [${v.bounds}]"
            // 取**最贴顶**的那扇，不取 extra 最大的。
            // 09:18 实测同一拍能命中两扇（215px 和 430px），取最大会把胶囊推到
            // 430 的位置，比卡片实际底边低一大截。实况卡片一定紧贴状态栏，
            // 别的浮层 top 更靠下，按 top 最小来选才认得住是它。
            if (bestTop < 0 || v.top < bestTop) {
                bestTop = v.top
                best = v.extra
                bestName = v.name
            }
        }
        // 窗口消失就解封：id 会被系统复用，留着会把新的真卡片也一起拉黑
        if (geoHist.isNotEmpty()) {
            geoHist.keys.retainAll(alive)
            followerIds.retainAll(alive)
        }
        // 窗口表签名变了就留一笔：用户点开实况再收起，回来翻历史能看见展开那一刻的表
        val sig = all.joinToString(" ")
        if (sig != lastSig) {
            lastSig = sig
            val now = android.os.SystemClock.uptimeMillis()
            winHist.add("${fmt.format(java.util.Date())} $sig")
            winHistAt.add(now)
            while (winHist.size > HIST_MAX) {
                winHist.removeAt(0)
                winHistAt.removeAt(0)
            }
        }
        val dump = if (hits.isEmpty()) {
            "窗=${list.size}，没有压过基线的：$sig"
        } else {
            "窗=${list.size} ｜ 命中 " + hits.joinToString(" ｜ ") + " ‖ $sig"
        }
        feed(best, bestName, dump)
    }

    /**
     * 单窗精取：事件里带了 `windowId`，直接问系统「就是这扇，它现在在哪」。
     *
     * 全表 `getWindows()` 在实况卡片上是会漏的（08:47 实测同一秒内 0/215/359 乱跳），
     * 而事件流本身一直在报这扇窗的变化。按 id 单取，拿的是系统刚刚通知过的那一扇，
     * 不受全表快照抖动影响。
     */
    fun sampleWindow(id: Int, hint: AccessibilityWindowInfo?) {
        val s = service ?: return
        // 首选事件自己的 source 节点所属的窗：这是系统刚通知过的那一扇，最准
        val w = hint
            ?: runCatching { s.windows.firstOrNull { it.id == id } }.getOrNull()
            ?: return
        val base = LiveReserve.baseStatusBarPx(s)
        if (base <= 0) return
        val v = judge(w, base, s.resources.displayMetrics)
        if (v.tag.isBlank()) return
        val note = "事件窗${v.tag}·${v.why ?: "√"}"
        feed(if (v.why == null) v.extra else 0, v.name, note)
    }

    /** 单扇窗的判据：返回它压过基线多少、以及不命中时的原因（诊断用） */
    private class Verdict(
        val extra: Int,
        val why: String?,
        val tag: String,
        val name: String,
        val bounds: String,
        val top: Int,
        val height: Int
    )

    private fun judge(w: AccessibilityWindowInfo, base: Int, dm: DisplayMetrics): Verdict {
        val r = Rect()
        if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) {
            return Verdict(0, "取不到", "", "", "", 0, 0)
        }
        // title 是窗口自报的名字：自家承接窗建窗时设成 bubblecapsule_carrier，
        // 实况卡片则是空的或系统类名。先取出来，两条身份判定都要用。
        val title = runCatching { w.title?.toString() }.getOrNull().orEmpty()
        val tShort = title.substringAfterLast('.').take(24)
        // 换身份：自家承接窗把 title 设成 bubblecapsule_carrier（HostRowWindow /
        // MediaIslandView 建窗处），这里直接认名字，比任何几何推测都硬。
        // 12-11 10:00 实测：自己的窗是 type=2038、1080 通栏、236 高、贴顶，
        // 和实况卡片在几何上完全一样，只能靠身份区分。
        if (title.contains("bubblecapsule", ignoreCase = true)) {
            return Verdict(
                0, "自家窗", "ty${w.type}[${r.left},${r.top}][${r.right},${r.bottom}]«$tShort»",
                "", "${r.left},${r.top}][${r.right},${r.bottom}", r.top, r.height()
            )
        }
        // 跟随窗：位置跟着我们的让位一起走的那一扇，是自己画的大胶囊承接窗，
        // 不是实况卡片（见 tick() 第一遍的识别说明）。
        val wid = runCatching { w.id }.getOrDefault(-1)
        if (wid >= 0 && followerIds.contains(wid)) {
            return Verdict(
                0, "跟随窗", "ty${w.type}[${r.left},${r.top}][${r.right},${r.bottom}]",
                "", "${r.left},${r.top}][${r.right},${r.bottom}", r.top, r.height()
            )
        }
        // 活动标记只作诊断：无障碍窗口表没有「可见」这一个查询，能拿到的只有 isActive
        val act = runCatching { w.isActive() }.getOrDefault(false)
        val tag = "ty${w.type}${if (act) "A" else ""}[${r.left},${r.top}][${r.right},${r.bottom}]" +
            if (tShort.isNotEmpty()) "«$tShort»" else ""
        val minExtra = (16 * dm.density).toInt()
        val wideMin = (dm.widthPixels * 0.5f).toInt()
        val topMax = base + (120 * dm.density).toInt()
        // 满屏装饰层（通知面板 NotificationShade、手势区 EdgeBackView、状态栏容器）也是
        // 「贴顶 + 够宽 + 底边远在基线之下」。08:10 实测：无障碍报了 ty3 [0,0][1080,2400]，
        // 2316px 让位把胶囊推到屏幕中间。实况卡片是贴在状态栏下面的一条，不可能占满屏。
        val fullWinH = (dm.heightPixels * 0.4f).toInt()
        // 实况卡片再高也就两三百 dp。09:14:58 抓到过 [0,239][1080,475]（extra 391px = 142dp），
        // 之前卡在 140dp 会把这种更高的展开态判成"太高"漏掉，放到 220dp。
        // 更主要的防呆在"通栏"那条：自己的大胶囊是 880 宽居中，过不了通栏。
        val maxExtra = (220 * dm.density).toInt()
        // 实况卡片是**通栏**的：08:21 唯一一次命中是 [0,63][1080,299]，左右各占满屏宽。
        // 而大胶囊自己是 880 宽居中（[100,…][980,…]），它也是 ty3、也贴顶、高度也过得了
        // maxExtra（常态底边 320 → extra 236px）。不加这道通栏条件就会「自己顶自己」。
        val barLeftMax = (dm.widthPixels * 0.04f).toInt()
        val barRightMin = (dm.widthPixels * 0.96f).toInt()
        val extra = (r.bottom - base).coerceAtLeast(0)
        val why = when {
            r.width() < wideMin || r.height() <= 0 -> "窄"
            r.height() > fullWinH -> "满屏"
            r.left > barLeftMax || r.right < barRightMin -> "不通栏"
            r.top > topMax -> "离顶远"
            extra < minExtra -> "没压基线"
            extra > maxExtra -> "太高"
            else -> null
        }
        val name = "ty${w.type}" + if (tShort.isNotEmpty()) "/$tShort" else ""
        return Verdict(
            extra, why, tag, name,
            "${r.left},${r.top}][${r.right},${r.bottom}", r.top, r.height()
        )
    }

    /**
     * 稳定化 + 对外回调。全表轮询和单窗精取都走这一个出口。
     *
     * 12-11 08:47 实测窗口表每 250ms 采样一次，结果在 0/215/216/217/359 之间乱跳
     * （同一秒四个不同值），实况卡片明明在屏上十来秒。直接跟着 raw 走，胶囊会原地抽动。
     * 这里改成「见到就不轻易丢 + 取中位数」：
     *   - 只要最近 600ms 内见过正值，就继续认为展开；
     *   - 采用最近 1.5 秒内所有正样本的中位数，滤掉 359 这种单次异常；
     *   - 连续 600ms 一次正值都没有，才归零（收起）。
     */
    private fun feed(raw: Int, name: String, dump: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (raw > 0) {
            lastHitAt = now
            hitSamples += raw
            hitSampleAt += now
        }
        while (hitSampleAt.isNotEmpty() && now - hitSampleAt.first() > SAMPLE_KEEP_MS) {
            hitSamples.removeAt(0)
            hitSampleAt.removeAt(0)
        }
        val fresh = lastHitAt > 0L && now - lastHitAt <= HOLD_MS
        var settled: Int
        if (fresh && hitSamples.isNotEmpty()) {
            // 取最大值而不是中位数：实况卡片展开有动画，同一秒能抓到 215/234/272 三个高度
            // （09:14:58 实测）。中位数会在动画中途给出偏小的值，胶囊让位不够、被卡片压住。
            // 宁多不少——多让一点顶多多留一点缝，少让就是直接盖上去。
            settled = hitSamples.max()
        } else {
            settled = 0
            hitSamples.clear()
            hitSampleAt.clear()
        }
        // 注意：这里刻意不再用「通知里没有实况」当硬门控。
        // 09:14:28 实测通知会在一秒内连报 两次「有实况 / 无实况」，
        // 拿它当立刻归零的依据，等于把 3 秒保持整个绕过，让位史又变成 215/0 交替。
        lastExtra = settled
        // 让位值一变就记一行：用户点开实况再收起，回来能看见「展开那一下让了多少」
        if (settled != lastHitExtra) {
            lastHitExtra = settled
            hitHist.add(
                "${fmt.format(java.util.Date())} ${settled}px" +
                    if (settled > 0) "（$name）" else "（无）"
            )
            hitHistAt.add(now)
            while (hitHist.size > HIT_MAX) {
                hitHist.removeAt(0)
                hitHistAt.removeAt(0)
            }
            while (hitHistAt.isNotEmpty() && now - hitHistAt.first() > HIST_KEEP_MS) {
                hitHist.removeAt(0)
                hitHistAt.removeAt(0)
            }
        }
        lastDump = dump
        LiveReserve.onA11yState(
            settled,
            if (settled > 0) name else "无障碍：没有展开的实况卡片",
            dump + if (raw != settled) " ｜稳=${settled}px(原$raw)" else ""
        )
    }

    /** 服务是不是在系统设置里被勾上了（没勾时 attach 永远不会来） */
    fun isEnabled(context: Context): Boolean {
        if (service != null) return true
        val expected = "${context.packageName}/${LiveWindowA11yService::class.java.name}"
        val enabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()
        return enabled.split(':').any { it.equals(expected, true) }
    }

    /** 跳到系统无障碍设置，让用户自己勾 */
    fun openSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
