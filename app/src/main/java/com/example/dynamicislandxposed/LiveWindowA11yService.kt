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
            }
        }
        A11yWindows.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 事件当节拍用，真正的数据在 tick 里轮询（窗口尺寸变化不一定发事件）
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

    private const val POLL_MS = 700L

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var service: AccessibilityService? = null

    private var scheduled = false

    /** 诊断：上一轮看到几扇窗、最高压到多少 */
    @Volatile
    var lastDump: String = "还没跑"
        private set

    @Volatile
    var lastExtra: Int = -1
        private set

    fun attach(s: AccessibilityService) {
        service = s
        schedule(0L)
    }

    fun detach(reason: String) {
        service = null
        LiveReserve.onA11yState(0, reason, lastDump)
    }

    fun kick() = schedule(120L)

    fun isRunning(): Boolean = service != null

    private fun schedule(delay: Long) {
        if (scheduled) return
        scheduled = true
        handler.postDelayed({
            scheduled = false
            runCatching { tick() }
            schedule(POLL_MS)
        }, delay)
    }

    private fun tick() {
        val s = service ?: return
        val base = LiveReserve.baseStatusBarPx(s)
        if (base <= 0) return
        val dm = s.resources.displayMetrics
        val minExtra = (16 * dm.density).toInt()
        val wideMin = (dm.widthPixels * 0.5f).toInt()
        val topMax = base + (120 * dm.density).toInt()

        val list = runCatching { s.windows }.getOrNull().orEmpty()
        val hits = ArrayList<String>(4)
        var best = 0
        var bestName = ""
        for (w in list) {
            val r = Rect()
            if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) continue
            if (r.width() < wideMin || r.height() <= 0) continue
            // 只认贴顶的：底部导航栏、键盘的底边也在屏底，不设这个条件会被它们顶满
            if (r.top > topMax) continue
            val extra = (r.bottom - base).coerceAtLeast(0)
            if (extra < minExtra) continue
            val nm = "ty${w.type}"
            hits += "$nm [${r.left},${r.top}][${r.right},${r.bottom}]"
            if (extra > best) {
                best = extra
                bestName = nm
            }
        }
        lastExtra = best
        lastDump = if (hits.isEmpty()) {
            "窗=${list.size}，没有压过基线的"
        } else {
            "窗=${list.size} ｜ " + hits.joinToString(" ｜ ")
        }
        LiveReserve.onA11yState(
            best,
            bestName.ifBlank { "无障碍：没有展开的实况卡片" },
            lastDump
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
