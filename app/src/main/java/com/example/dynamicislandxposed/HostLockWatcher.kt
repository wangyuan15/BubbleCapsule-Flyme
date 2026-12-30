package com.example.dynamicislandxposed

import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.HandlerThread

/**
 * dev-1115 §19.268：运行在 SystemUI 进程里的锁屏状态观察者。
 *
 * 注入生效时我们本来就在 SystemUI 进程里画锁屏通知/胶囊，从这里读 `KeyguardManager`
 * 比让 App 侧无障碍服务轮询更贴近绘制现场，而且不依赖 App 进程是否醒着。
 * 状态只负责「告诉 App 现在该读锁屏壁纸还是桌面壁纸」，壁纸解码/裁切/字色采样
 * 仍全部留在 App 进程（不在 SystemUI 主线程解大图）。
 *
 * 只读探针 `probe` 记录 SystemUI 自带的 StatusBarStateController / KeyguardStateController
 * 类是否可用，便于后续真机诊断决定要不要换成更细的 SystemUI 回调；当前先用跨 ROM 稳定的
 * `KeyguardManager.isKeyguardLocked`。
 */
object HostLockWatcher {

    private const val POLL_MS = 500L
    private const val HEARTBEAT_MS = 3_000L

    /**
     * dev-1116：绝不在 SystemUI 主线程上做 KeyguardManager binder 轮询。
     * dev-1115 用主线程 Handler 每 250ms 调 isKeyguardLocked，system_server 忙时
     * 会卡住 SystemUI 主线程，触发 ActivityManager「Can't deliver broadcast」杀进程，
     * 连续两次后被 LSPosed 判成模块故障进安全模式。改为独立 HandlerThread。
     */
    @Volatile
    private var handler: Handler? = null

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var started = false

    @Volatile
    private var lastLocked = false

    @Volatile
    private var everSent = false

    @Volatile
    private var lastKind = "未报"

    @Volatile
    private var lastSendAt = 0L

    @Volatile
    private var probe = "未探"

    fun ensure(context: Context) {
        if (appCtx == null) appCtx = context.applicationContext ?: context
        if (started) return
        started = true
        runCatching {
            val names = listOf(
                "com.android.systemui.statusbar.StatusBarStateControllerImpl",
                "com.android.systemui.statusbar.StatusBarStateController",
                "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl",
                "com.android.systemui.statusbar.policy.KeyguardStateController",
                "com.flyme.systemui.statusbar.StatusBarStateControllerImpl"
            )
            val cl = context.javaClass.classLoader
            probe = names.mapNotNull { n ->
                runCatching {
                    Class.forName(n, false, cl).simpleName
                }.getOrNull()
            }.joinToString(",").ifEmpty { "无" }
        }
        val ht = HandlerThread("bc-host-lock").apply { start() }
        val h = Handler(ht.looper)
        handler = h
        h.post(poll)
    }

    private val poll = object : Runnable {
        override fun run() {
            try {
                val c = appCtx
                if (c != null) {
                    val locked = readLocked(c)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (locked != null && (!everSent || locked != lastLocked || now - lastSendAt >= HEARTBEAT_MS)) {
                        val changed = everSent && locked != lastLocked
                        everSent = true
                        lastLocked = locked
                        lastSendAt = now
                        lastKind = if (changed) "变化" else if (lastKind == "未报") "初始" else "心跳"
                        runCatching { IslandBridge.lockState(c, locked) }
                    }
                }
            } catch (_: Throwable) {
                // 后台线程绝不能因单次异常退出循环
            }
            handler?.postDelayed(this, POLL_MS)
        }
    }

    private fun readLocked(c: Context): Boolean? = runCatching {
        val km = c.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return null
        km.isKeyguardLocked
    }.getOrNull()

    /** dev-1302：胶囊盒锁屏降亮用；只读最近一次轮询结果，不在主线程做 binder */
    fun isLocked(): Boolean = lastLocked

    /** 给宿主回传诊断用，只读字段 */
    fun diag(): String {
        if (!started) return "未启"
        val st = if (!everSent) "待" else "${if (lastLocked) "锁" else "开"}/$lastKind"
        return "$st 探针[$probe]"
    }
}