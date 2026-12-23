package com.example.dynamicislandxposed

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * 现代 libxposed API（API 102）入口，替换原来的经典 Xposed `assets/xposed_init` 入口。
 *
 * 换成它的原因：`onPackageLoaded` 是框架保证的进程级回调，
 * 不依赖模块自己去猜厂商类名；LSPosed 也能明确报出模块加载失败，
 * 而不是像 legacy 那样静默什么都不做。
 */
class IslandXposedEntry : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        Hooks.logFn = { priority, message -> log(priority, "DynamicIsland", message) }
        Hooks.hookFn = { executable, before, after ->
            hook(executable).intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val args = chain.args.toTypedArray()
                    val p = HookParam(chain.thisObject, args)
                    before?.invoke(p)
                    if (p.resultSet) return p.result
                    // dev-956：设了 catchHandler 的钩子自己决定异常怎么兜；没设就照旧往上抛
                    val result = try {
                        chain.proceed(args)
                    } catch (t: Throwable) {
                        val handler = p.catchHandler ?: throw t
                        handler(t).also {
                            p.result = it
                            p.resultSet = true
                        }
                    }
                    p.result = result
                    p.resultSet = true
                    after?.invoke(p)
                    return result
                }
            })
        }
        Hooks.log("module loaded, api=$apiVersion framework=$frameworkName")
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        // 3.x 起 LSPosed 对 system_server 走这个专用回调；只靠 onPackageLoaded("android") 收不到。
        // 我们勾了「系统框架」却一直「没装载」，就是因为缺这一条。
        Hooks.log("system_server starting, cl=${param.classLoader.javaClass.simpleName}")
        DynamicIslandHook().onSystemServerStarting(param.classLoader)
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        DynamicIslandHook().onPackageLoaded(param.packageName, param.defaultClassLoader)
    }
}
