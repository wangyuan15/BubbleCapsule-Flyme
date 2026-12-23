package com.example.dynamicislandxposed

import android.app.Application
import android.content.Context
import java.lang.reflect.Executable
import java.lang.reflect.Method

/**
 * 现代 libxposed API（API 102）的极薄适配层。
 *
 * 以前直接用经典 Xposed API（`de.robv.android.xposed`），
 * 现在换成 `io.github.libxposed.api` 的 `XposedModule`，
 * 这里把「找类 / 挂方法」抽成几个函数，业务代码写法基本不变。
 */
class HookParam(val thisObject: Any?, val args: Array<Any?>?) {
    var result: Any? = null
    var resultSet: Boolean = false

    /**
     * dev-956：原方法抛异常时的兜底。设了它，异常不会再往上抛，
     * 而是用这里返回的值当作本次调用的结果（宿主给本包 RemoteViews 兜底用）。
     */
    var catchHandler: ((Throwable) -> Any?)? = null
}

object Hooks {

    /** 由入口类在 onModuleLoaded 时注入的两件事：日志、挂方法 */
    var hookFn: ((Executable, ((HookParam) -> Unit)?, ((HookParam) -> Unit)?) -> Unit)? = null
    var logFn: ((Int, String) -> Unit)? = null

    fun findClass(name: String, cl: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()

    fun findMethodExact(clazz: Class<*>, name: String, vararg params: Class<*>): Method? =
        runCatching { clazz.getDeclaredMethod(name, *params) }.getOrNull()

    fun hookAll(clazz: Class<*>, name: String, after: (HookParam) -> Unit): Int {
        val methods = runCatching { clazz.declaredMethods }.getOrNull() ?: return 0
        var count = 0
        for (method in methods) {
            if (method.name != name) continue
            if (hookMethod(method, after)) count++
        }
        return count
    }

    fun hookMethod(method: Method, after: (HookParam) -> Unit): Boolean =
        runCatching { hookFn?.invoke(method, null, after); hookFn != null }.getOrDefault(false)

    fun hookMethodBefore(method: Method, before: (HookParam) -> Unit): Boolean =
        runCatching { hookFn?.invoke(method, before, null); hookFn != null }.getOrDefault(false)

    fun getObjectField(obj: Any, name: String): Any? {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            val current: Class<*> = c
            val field = runCatching { current.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                return runCatching { field.get(obj) }.getOrNull()
            }
            c = current.superclass
        }
        return null
    }

    /** 现代 API 没有 AndroidAppHelper，直接从 ActivityThread 取当前 Application */
    fun currentApplication(): Context? {
        runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            return cls.getMethod("currentApplication").invoke(null) as? Context
        }
        return null
    }

    fun currentApplicationOrNull(): Application? = currentApplication() as? Application

    fun log(message: String) {
        logFn?.invoke(4, message)
    }
}
