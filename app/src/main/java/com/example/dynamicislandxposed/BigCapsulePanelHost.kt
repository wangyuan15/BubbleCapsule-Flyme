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
}
