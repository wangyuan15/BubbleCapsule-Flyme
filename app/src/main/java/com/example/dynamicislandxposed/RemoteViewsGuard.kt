package com.example.dynamicislandxposed

import android.content.Context
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews

/**
 * dev-956：本包实况通知的 RemoteViews 兜底。
 *
 * 现场（2026-12-18 20:04:29）：覆盖安装本模块时，SystemUI 主线程在
 * `LiveNotificationInfoExtKt.getCapsuleContentExt` → `RemoteViews.apply` 里
 * inflate 我们导航实况的 `layout/live_nav_capsule`，那一瞬间 `createPackageContext(本包)`
 * 拿不到资源，inflate 退回 SystemUI 自己的 Resources，布局 id 查不到 →
 * `Resources$NotFoundException` 没有人接，SystemUI 直接 FATAL，用户看到「systemui 无响应」。
 *
 * 这本质是「渲染这一帧失败」，不该带走整个 SystemUI。这里只对**本包**的 RemoteViews
 * 兜一层 try/catch：异常时返回一枚空 FrameLayout（这一帧没内容），其它包的异常照旧往上抛，
 * 不做全局吞异常。
 *
 * 只装在 SystemUI 进程（[DynamicIslandHook.hookSystemUi] 里 install），App 进程不挂。
 */
object RemoteViewsGuard {

    private const val TAG = "DynamicIsland"

    /** 本模块包名：只保护自己发的实况通知，别人的 RemoteViews 一律不碰 */
    private const val PKG = "io.github.wangyuan15.bubblecapsule"

    /** 兜底次数（诊断用） */
    @Volatile
    var hits = 0
        private set

    /** 最近一次兜底的异常摘要 */
    @Volatile
    var lastDiag = ""
        private set

    @Volatile
    private var installed = false

    fun install(cl: ClassLoader) {
        if (installed) return
        val cls = Hooks.findClass("android.widget.RemoteViews", cl) ?: return
        var n = 0
        for (m in runCatching { cls.declaredMethods }.getOrDefault(emptyArray())) {
            // apply(Context, ViewGroup[, Interactor]) / reapply(Context, ViewGroup)：
            // 都是「把 RemoteViews 变成一棵 View」的入口，异常就出在这条路上
            if (m.name != "apply" && m.name != "reapply") continue
            if (m.returnType != View::class.java) continue
            val ps = m.parameterTypes
            if (ps.isEmpty() || ps[0] != Context::class.java) continue
            if (Hooks.hookMethodBefore(m) { p -> guard(p) }) n++
        }
        installed = n > 0
        Log.d(TAG, "RemoteViewsGuard: hooked $n method(s)")
    }

    private fun guard(p: HookParam) {
        val rv = p.thisObject as? RemoteViews ?: return
        if (pkgOf(rv) != PKG) return
        val ctx = p.args?.firstOrNull() as? Context
        // 只对本次调用生效：原方法抛异常时不再往上抛，直接给一枚空 View
        p.catchHandler = { t ->
            hits++
            val msg = t.javaClass.simpleName + ": " + (t.message ?: "").take(120)
            lastDiag = msg
            Log.d(TAG, "LIVE 实况视图兜底：本包 RemoteViews 应用失败，跳过这一帧 err=$msg")
            runCatching {
                IslandTapDiag.recordEvent(
                    ctx, "LIVE", "实况视图兜底", "宿主",
                    "已跳过 err=${msg.take(60)}"
                )
            }
            // 没有 Context 就造不出兜底 View：这种情况不硬接，照旧抛给系统
            val fallback = emptyView(ctx) ?: throw t
            fallback
        }
    }

    /** RemoteViews.getPackage()：反射取，避免 Kotlin 里 `package` 关键字打架 */
    private fun pkgOf(rv: RemoteViews): String? = runCatching {
        RemoteViews::class.java.getMethod("getPackage").invoke(rv) as? String
    }.getOrNull()

    /** 兜底返回的空视图：尺寸 0，不加进布局也能被 inflate 流程接受 */
    private fun emptyView(ctx: Context?): View? {
        val c = ctx ?: Hooks.currentApplication() ?: return null
        val v = FrameLayout(c)
        v.layoutParams = ViewGroup.LayoutParams(0, 0)
        return v
    }
}