package com.example.dynamicislandxposed

import android.content.Context

/**
 * 大胶囊面板的唯一持有者。
 *
 * 音乐岛和新消息都画在同一个 [MediaIslandView] 的 rootStack 里；这扇窗口以前只由
 * 通知监听器创建，监听器没连上时服务只能退回旧的独立大胶囊。这里把实例放到进程级，
 * 服务先建、监听器后连，也复用同一块面板，避免屏幕上出现两块大胶囊。
 */
internal object BigCapsulePanelHost {
    @Volatile
    private var view: MediaIslandView? = null

    /**
     * dev-1365 §19.536：最近一次大面板建窗/展示失败的具体原因（守护拦截/保持/窗口异常/视图未就绪），
     * 供测试台「新消息大胶囊」失败时直接显示；成功建窗或手动复位时清空。只做诊断记录，不参与路由。
     */
    @Volatile
    var lastFailReason: String? = null

    fun obtain(context: Context): MediaIslandView {
        view?.let { return it }
        synchronized(this) {
            view?.let { return it }
            val created = MediaIslandView(context.applicationContext ?: context)
            // 宿主进程（SystemUI）也要读一次实测结论，否则每次起胶囊都会重跑一遍像素实测
            runCatching { BlurProbe.load(context) }
            view = created
            return created
        }
    }

    fun peek(): MediaIslandView? = view

    /** API 建窗失败后的兜底重建：丢掉旧实例，下一次 obtain 重新建。 */
    fun reset() {
        synchronized(this) {
            runCatching { view?.destroy() }
            view = null
        }
    }

    /** 测试台复位/承载切换时清掉上一局失败原因，避免下次成功前读到旧异常。 */
    fun clearFailReason() {
        lastFailReason = null
    }
}