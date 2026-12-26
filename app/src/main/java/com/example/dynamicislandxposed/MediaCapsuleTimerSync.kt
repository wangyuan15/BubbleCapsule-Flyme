package com.example.dynamicislandxposed

import android.content.Context

/**
 * 音乐胶囊倒计时与宿主进程的跨进程同步。
 *
 * App 面板和 SystemUI 小胶囊可能运行在不同进程；SHOW/UP 必须广播同一个绝对 deadline，
 * 不能由接收端重新按当前时间加时长，否则面板创建延迟会让宿主计时整体偏移。
 */
object MediaCapsuleTimerSync {

    fun show(context: Context, durationMs: Long) {
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_SHOW,
            durationMs,
            true,
            CapsuleCountdown.deadlineFor(durationMs)
        )
    }

    fun touchDown(context: Context, durationMs: Long) {
        CapsuleCountdown.touchDown()
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_DOWN,
            durationMs,
            true
        )
    }

    fun touchUp(context: Context, durationMs: Long) {
        CapsuleCountdown.touchUp(durationMs)
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_UP,
            durationMs,
            true,
            CapsuleCountdown.deadlineFor(durationMs)
        )
    }
}
