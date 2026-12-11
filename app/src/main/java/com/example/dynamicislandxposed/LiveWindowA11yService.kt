package com.example.dynamicislandxposed

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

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
        if (event != null) A11yWindows.recordEvent(event)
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

    /** 最近一次见到正值后，保持多久才认「已收起」 */
    private const val HOLD_MS = 600L

    /** 中位数只取这段时间内的样本，滤掉很久以前的旧值 */
    private const val SAMPLE_KEEP_MS = 1500L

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
        val minExtra = (16 * dm.density).toInt()
        val wideMin = (dm.widthPixels * 0.5f).toInt()
        val topMax = base + (120 * dm.density).toInt()
        // 满屏装饰层（通知面板 NotificationShade、手势区 EdgeBackView、状态栏容器）也是
        // 「贴顶 + 够宽 + 底边远在基线之下」。08:10 实测：无障碍报了 ty3 [0,0][1080,2400]，
        // 2316px 让位把胶囊推到屏幕中间。实况卡片是贴在状态栏下面的一条，不可能占满屏。
        val fullWinH = (dm.heightPixels * 0.4f).toInt()
        // 实况卡片再高也就百来 dp，超过这个数一律不是它
        val maxExtra = (140 * dm.density).toInt()
        // 实况卡片是**通栏**的：08:21 唯一一次命中是 [0,63][1080,299]，左右各占满屏宽。
        // 而大胶囊自己是 880 宽居中（[100,…][980,…]），它也是 ty3、也贴顶、高度也过得了
        // maxExtra（常态底边 320 → extra 236px）。不加这道通栏条件就会「自己顶自己」，
        // 胶囊被自己判成实况，无限抖。
        val barLeftMax = (dm.widthPixels * 0.04f).toInt()
        val barRightMin = (dm.widthPixels * 0.96f).toInt()

        val list = runCatching { s.windows }.getOrNull().orEmpty()
        val hits = ArrayList<String>(4)
        val all = ArrayList<String>(list.size)
        var best = 0
        var bestName = ""
        for (w in list) {
            val r = Rect()
            if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) continue
            // 活动标记只作诊断：无障碍窗口表没有「可见」这一个查询，能拿到的只有 isActive
            val act = runCatching { w.isActive() }.getOrDefault(false)
            // title 是窗口自报的名字（通常是对应的 View/Activity 类），认卡片身份靠它
            val title = runCatching { w.title?.toString() }.getOrNull().orEmpty()
            val tShort = title.substringAfterLast('.').take(24)
            val tag = "ty${w.type}${if (act) "A" else ""}[${r.left},${r.top}][${r.right},${r.bottom}]" +
                if (tShort.isNotEmpty()) "«$tShort»" else ""
            // 全窗都记：下一轮要靠这份列表判断「实况展开时窗口表里到底多没多东西」
            var why: String? = null
            val extra = (r.bottom - base).coerceAtLeast(0)
            when {
                r.width() < wideMin || r.height() <= 0 -> why = "窄"
                r.height() > fullWinH -> why = "满屏"
                r.left > barLeftMax || r.right < barRightMin -> why = "不通栏"
                r.top > topMax -> why = "离顶远"
                extra < minExtra -> why = "没压基线"
                extra > maxExtra -> why = "太高"
            }
            all += if (why == null) "$tag√" else "$tag·$why"
            if (why != null) continue
            val nm = "ty${w.type}" + if (tShort.isNotEmpty()) "/$tShort" else ""
            hits += "$nm [${r.left},${r.top}][${r.right},${r.bottom}]"
            if (extra > best) {
                best = extra
                bestName = nm
            }
        }
        // 稳定化：12-11 08:47 实测窗口表每 250ms 采样一次，结果在 0/215/216/217/359 之间
        // 乱跳（同一秒四个不同值），实况卡片明明在屏上十来秒。直接跟着 raw 走，
        // 胶囊会原地抽动。这里改成「见到就不轻易丢 + 取中位数」：
        //   - 只要最近 600ms 内见过正值，就继续认为展开；
        //   - 采用最近 1.5 秒内所有正样本的中位数，滤掉 359 这种单次异常；
        //   - 连续 600ms 一次正值都没有，才归零（收起）。
        val now = android.os.SystemClock.uptimeMillis()
        if (best > 0) {
            lastHitAt = now
            hitSamples += best
            hitSampleAt += now
        }
        while (hitSampleAt.isNotEmpty() && now - hitSampleAt.first() > SAMPLE_KEEP_MS) {
            hitSamples.removeAt(0)
            hitSampleAt.removeAt(0)
        }
        val fresh = lastHitAt > 0L && now - lastHitAt <= HOLD_MS
        val settled: Int
        if (fresh && hitSamples.isNotEmpty()) {
            val sorted = hitSamples.sorted()
            settled = sorted[sorted.size / 2]
        } else {
            settled = 0
            hitSamples.clear()
            hitSampleAt.clear()
        }
        lastExtra = settled
        // 让位值一变就记一行：用户点开实况再收起，回来能看见「展开那一下让了多少」
        if (settled != lastHitExtra) {
            lastHitExtra = settled
            hitHist.add(
                "${fmt.format(java.util.Date())} ${settled}px" +
                    if (settled > 0) "（${bestName}）" else "（无）"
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
        lastDump = if (hits.isEmpty()) {
            "窗=${list.size}，没有压过基线的：${all.joinToString(" ")}"
        } else {
            "窗=${list.size} ｜ 命中 " + hits.joinToString(" ｜ ") + " ‖ " + all.joinToString(" ")
        }
        // 窗口表签名变了就留一笔：用户点开实况再收起，回来翻历史能看见展开那一刻的表
        if (all.joinToString(" ") != lastSig) {
            lastSig = all.joinToString(" ")
            val now = android.os.SystemClock.uptimeMillis()
            winHist.add("${fmt.format(java.util.Date())} $lastSig")
            winHistAt.add(now)
            while (winHist.size > HIST_MAX) {
                winHist.removeAt(0)
                winHistAt.removeAt(0)
            }
        }
        LiveReserve.onA11yState(
            settled,
            if (settled > 0) bestName else "无障碍：没有展开的实况卡片",
            lastDump + if (best != settled) " ｜稳=${settled}px(原${best})" else ""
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
