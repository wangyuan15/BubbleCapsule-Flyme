package com.example.dynamicislandxposed

import android.os.Handler
import android.os.Looper
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.ArrayDeque

/**
 * 用 LSPosed 官方服务读写「本模块自己的作用域」。
 *
 * 以前让用户自己去 LSPosed 里勾「系统框架」，实际上大多数人根本不知道要勾，
 * 于是 WmFrameProbe（跑在 system_server 里的窗探针）永远显示「没装载」。
 * libxposed 的 XposedService 提供了 requestScope / removeScope：模块可以在自己的界面里
 * 发起勾选，LSPosed 会弹确认框，用户点一下就行。
 *
 * dev-566 起：requestScope 改成**单飞 + 排队**。LSPosed 同一时刻只受理一条作用域请求，
 * 后到的会把前一条顶掉，前一条的回调就收到「Superseded by a newer scope request」。
 * 以前一帧里连发两条（系统框架 + Aicy）必然撞车，弹一个假的「加作用域失败」。
 */
object ScopeBridge {

    // dev-1395 §19.566：LSPosed 实际把 system_server 归到 `system` 作用域；勾 android 不会触发 onSystemServerStarting。
    const val FRAMEWORK = "system"

    /** 实况卡是 Aicy 建议自己用 SurfaceControlViewHost 画的：不在它的进程里就永远看不到卡的高度 */
    const val AICY = "com.meizu.suggestion"

    @Volatile
    private var service: XposedService? = null

    @Volatile
    private var registered = false

    @Volatile
    var lastError: String = ""
        private set

    @Volatile
    var lastEvent: String = ""
        private set

    /** 一条待发的作用域请求；retried 表示已经因为「被顶掉」重排过一次（防死循环） */
    private class Req(
        val pkgs: List<String>,
        val onDone: (Boolean, String) -> Unit,
        val retried: Boolean = false
    )

    private val lock = Any()
    private val queue = ArrayDeque<Req>()
    private var inFlight = false
    private val main = Handler(Looper.getMainLooper())

    /** 只在 App 进程注册一次；绑不上（LSPosed 没装/版本旧）就保持 null */
    fun init() {
        if (registered) return
        registered = true
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(s: XposedService) {
                    service = s
                    lastError = ""
                    // 服务迟到也能把排队的请求补发出去
                    main.post { pump() }
                }

                override fun onServiceDied(s: XposedService) {
                    if (service === s) service = null
                }
            })
        }.onFailure {
            lastError = it.message ?: it.toString()
        }
    }

    fun available(): Boolean = service != null

    /** 当前已勾选的作用域；服务没绑上时返回 null（跟「空了」区分开） */
    fun scope(): List<String>? = runCatching { service?.scope }.getOrNull()

    fun frameworkInScope(): Boolean? = scope()?.contains(FRAMEWORK)

    fun aicyInScope(): Boolean? = scope()?.contains(AICY)

    /** 有没有请求正在飞（界面据此禁用开关，避免连点） */
    fun busy(): Boolean = synchronized(lock) { inFlight || queue.isNotEmpty() }

    fun stateText(): String {
        init()
        val s = service ?: return "LSPosed 服务不可用" + if (lastError.isBlank()) "" else "（$lastError）"
        val list = runCatching { s.scope }.getOrNull() ?: return "读取作用域失败"
        return if (list.contains(FRAMEWORK)) "已勾选（${list.size} 项）" else "未勾选（${list.size} 项）"
    }

    /** 诊断：把作用域里的包名列出来。只给「4 项」看不出 Aicy 到底在不在里面 */
    fun listText(): String {
        init()
        val list = scope() ?: return "读不到"
        return if (list.isEmpty()) "空" else list.joinToString("、")
    }

    /** 请求把「系统框架」加进作用域 */
    fun requestFramework(onDone: (Boolean, String) -> Unit) {
        enqueue(listOf(FRAMEWORK), onDone)
    }

    /** 请求把指定包加进作用域 */
    fun requestPkg(pkg: String, onDone: (Boolean, String) -> Unit) {
        enqueue(listOf(pkg), onDone)
    }

    private fun enqueue(pkgs: List<String>, onDone: (Boolean, String) -> Unit) {
        init()
        if (service == null) {
            onDone(false, "LSPosed 服务不可用，只能去 LSPosed 里手动勾「${pkgs.joinToString("、")}」")
            return
        }
        synchronized(lock) { queue.addLast(Req(pkgs, onDone)) }
        pump()
    }

    private fun pump() {
        val next: Req
        synchronized(lock) {
            if (inFlight) return
            next = queue.pollFirst() ?: return
            inFlight = true
        }
        dispatch(next)
    }

    private fun dispatch(req: Req) {
        val s = service
        if (s == null) {
            finish(req, false, "LSPosed 服务不可用，只能去 LSPosed 里手动勾")
            return
        }
        val target = req.pkgs.firstOrNull().orEmpty()
        val thrown = runCatching {
            s.requestScope(req.pkgs, object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    lastEvent = "已加作用域：${approved.joinToString(",")}"
                    finish(req, true, "已加入作用域：${approved.joinToString("、")}\n重启作用域后生效")
                }

                override fun onScopeRequestFailed(message: String) {
                    if (isSuperseded(message)) {
                        // 被后来的请求顶掉：回读真实作用域，已经进去了就算成功，不算失败
                        if (scope()?.contains(target) == true) {
                            lastEvent = "作用域已含 $target（被后来的请求接管）"
                            finish(req, true, "作用域已包含 $target（被后来的请求接管，状态是对的）\n重启作用域后生效")
                            return
                        }
                        if (!req.retried) {
                            requeue(req)
                            return
                        }
                    }
                    lastEvent = "加作用域失败：$message"
                    finish(req, false, "加作用域失败：$message")
                }
            })
        }.exceptionOrNull()

        if (thrown != null) {
            lastEvent = "发起失败：${thrown.message ?: thrown}"
            finish(req, false, "发起失败：${thrown.message ?: thrown}")
        }
    }

    private fun finish(req: Req, ok: Boolean, msg: String) {
        synchronized(lock) { inFlight = false }
        runCatching { req.onDone(ok, msg) }
        pump()
    }

    /** 被顶掉且确实没写进去：排回队首，等 400ms 再发，避免和刚那条撞在一起 */
    private fun requeue(req: Req) {
        synchronized(lock) {
            queue.addFirst(Req(req.pkgs, req.onDone, true))
            inFlight = false
        }
        main.postDelayed({ pump() }, 400L)
    }

    private fun isSuperseded(message: String): Boolean {
        val m = message.lowercase()
        return m.contains("superseded") || m.contains("newer scope") ||
            message.contains("被新的作用域请求") || message.contains("新的作用域请求")
    }

    fun removePkg(pkg: String, onDone: (Boolean) -> Unit) {
        init()
        val s = service ?: run { onDone(false); return }
        runCatching {
            s.removeScope(listOf(pkg))
            lastEvent = "已移除作用域：$pkg"
            onDone(true)
        }.onFailure { onDone(false) }
    }

    fun removeFramework(onDone: (Boolean) -> Unit) {
        init()
        val s = service ?: run { onDone(false); return }
        runCatching {
            s.removeScope(listOf(FRAMEWORK))
            lastEvent = "已移除系统框架作用域"
            onDone(true)
        }.onFailure { onDone(false) }
    }
}
