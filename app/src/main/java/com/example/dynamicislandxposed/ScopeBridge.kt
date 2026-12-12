package com.example.dynamicislandxposed

import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/**
 * 用 LSPosed 官方服务读写「本模块自己的作用域」。
 *
 * 以前让用户自己去 LSPosed 里勾「系统框架」，实际上大多数人根本不知道要勾，
 * 于是 WmFrameProbe（跑在 system_server 里的窗探针）永远显示「没装载」。
 * libxposed 的 XposedService 提供了 requestScope / removeScope：模块可以在自己的界面里
 * 发起勾选，LSPosed 会弹确认框，用户点一下就行。
 *
 * 只用于「系统框架（android）」这一项，不碰别的包。
 */
object ScopeBridge {

    const val FRAMEWORK = "android"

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

    /** 只在 App 进程注册一次；绑不上（LSPosed 没装/版本旧）就保持 null */
    fun init() {
        if (registered) return
        registered = true
        runCatching {
            XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
                override fun onServiceBind(s: XposedService) {
                    service = s
                    lastError = ""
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

    fun stateText(): String {
        init()
        val s = service ?: return "LSPosed 服务不可用" + if (lastError.isBlank()) "" else "（$lastError）"
        val list = runCatching { s.scope }.getOrNull() ?: return "读取作用域失败"
        return if (list.contains(FRAMEWORK)) "已勾选（${list.size} 项）" else "未勾选（${list.size} 项）"
    }

    /** 请求把「系统框架」加进作用域：LSPosed 会弹窗让用户确认 */
    fun requestFramework(onDone: (Boolean, String) -> Unit) {
        init()
        val s = service
        if (s == null) {
            onDone(false, "LSPosed 服务不可用，只能去 LSPosed 里手动勾「系统框架」")
            return
        }
        runCatching {
            s.requestScope(listOf(FRAMEWORK), object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    lastEvent = "已加作用域：${approved.joinToString(",")}"
                    onDone(true, "已加入作用域：${approved.joinToString("、")}\n重启作用域后生效")
                }

                override fun onScopeRequestFailed(message: String) {
                    lastEvent = "加作用域失败：$message"
                    onDone(false, "加作用域失败：$message")
                }
            })
        }.onFailure { onDone(false, "发起失败：${it.message ?: it}") }
    }

    fun aicyInScope(): Boolean? = scope()?.contains(AICY)

    /** 请求把指定包加进作用域（LSPosed 弹确认） */
    fun requestPkg(pkg: String, onDone: (Boolean, String) -> Unit) {
        init()
        val s = service
        if (s == null) {
            onDone(false, "LSPosed 服务不可用，只能去 LSPosed 里手动勾「$pkg」")
            return
        }
        runCatching {
            s.requestScope(listOf(pkg), object : XposedService.OnScopeEventListener {
                override fun onScopeRequestApproved(approved: List<String>) {
                    lastEvent = "已加作用域：${approved.joinToString(",")}"
                    onDone(true, "已加入作用域：${approved.joinToString("、")}\n重启作用域后生效")
                }

                override fun onScopeRequestFailed(message: String) {
                    lastEvent = "加作用域失败：$message"
                    onDone(false, "加作用域失败：$message")
                }
            })
        }.onFailure { onDone(false, "发起失败：${it.message ?: it}") }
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
