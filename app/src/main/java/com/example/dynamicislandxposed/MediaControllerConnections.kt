package com.example.dynamicislandxposed

import android.media.session.MediaController

/**
 * MediaController.Callback 注册/反注册的安全入口。
 *
 * 播放器会话重建或窗口退场时，旧 controller/callback 可能已经失效；
 * 统一 runCatching，避免反注册异常打断隐藏和清理流程。
 */
object MediaControllerConnections {

    fun unregister(controller: MediaController?, callback: MediaController.Callback?) {
        if (controller == null || callback == null) return
        runCatching { controller.unregisterCallback(callback) }
    }

    fun register(controller: MediaController?, callback: MediaController.Callback?) {
        if (controller == null || callback == null) return
        runCatching { controller.registerCallback(callback) }
    }
}
