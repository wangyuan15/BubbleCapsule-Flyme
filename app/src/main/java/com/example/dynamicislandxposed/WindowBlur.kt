package com.example.dynamicislandxposed

import android.view.SurfaceControl
import android.view.View

/**
 * 系统级「背景模糊」（background blur），由 SurfaceFlinger 在窗口边界内糊底层画面，
 * 圆角跟着窗口背景 drawable 走，正好贴胶囊形状。
 *
 * 注意和「blur behind」区分：
 *  - blur behind：把窗口后方**整屏**都糊掉，早期在 Flyme 上实测会整屏发虚，不是我们要的；
 *  - background blur：只糊窗口自身范围，是胶囊磨砂应该走的系统路径。
 *
 * 前置条件：窗口半透明 + 设备开启跨窗模糊（cross-window blur）。任一不满足时
 * [apply] 会把原因写进 [report]，上层继续用 [GlassSnapshot] 截图磨砂兜底。
 *
 * 只对「自己有独立 SurfaceControl」的悬浮窗有效；注入进 SystemUI 状态栏视图的子视图
 * 与父窗口共享一块 Surface，没法单独开背景模糊，那条路径不在本类处理。
 *
 * 实现细节：`setBackgroundBlurRadius` 在 SDK 里是隐藏 API，这里走反射调用，
 * 编译不过也能在运行时解析到。
 */
object WindowBlur {

    @Volatile
    var active = false
        private set

    /** 最近一次尝试的结果，供诊断行直接引用 */
    @Volatile
    var report = "未尝试"
        private set

    private val applyMethod: java.lang.reflect.Method? by lazy {
        runCatching {
            SurfaceControl.Transaction::class.java.getMethod(
                "setBackgroundBlurRadius",
                SurfaceControl::class.java,
                Int::class.javaPrimitiveType
            )
        }.getOrNull()
    }

    /** 取视图所在窗口的根 SurfaceControl（隐藏接口，反射） */
    private fun rootSurface(view: View): SurfaceControl? = runCatching {
        val m = View::class.java.getMethod("getRootSurfaceControl")
        m.isAccessible = true
        m.invoke(view) as? SurfaceControl
    }.getOrNull()

    /**
     * 在视图成功附着到悬浮窗之后调用。
     * @param radiusPx 背景模糊半径，单位 px；0 表示关闭
     */
    fun apply(view: View, radiusPx: Int) {
        active = false
        if (radiusPx <= 0) {
            report = "半径=0，未开"
            return
        }
        val method = applyMethod
        if (method == null) {
            report = "Transaction 无 setBackgroundBlurRadius（系统未暴露）"
            return
        }
        val sc = rootSurface(view)
        if (sc == null) {
            report = "无 RootSurfaceControl（子视图与父窗共享 Surface）"
            return
        }
        runCatching {
            val tx = SurfaceControl.Transaction()
            method.invoke(tx, sc, radiusPx)
            tx.javaClass.getMethod("apply").invoke(tx)
            active = true
            report = "背景模糊 半径=${radiusPx}px（SurfaceControl）"
        }.onFailure {
            report = "setBackgroundBlurRadius 失败：${it.javaClass.simpleName} ${it.message}"
        }
    }

    /** 窗口摘掉时把半径归零，避免残留 */
    fun clear(view: View) {
        active = false
        val method = applyMethod ?: return
        runCatching {
            val sc = rootSurface(view) ?: return@runCatching
            val tx = SurfaceControl.Transaction()
            method.invoke(tx, sc, 0)
            tx.javaClass.getMethod("apply").invoke(tx)
            report = "已清除"
        }
    }
}
