package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock

/**
 * 音乐行自动回缩计时的自愈检查。
 *
 * 消息行先接管整组计时、或无窗收起路径清空 action 后，音乐行可能仍在屏但没有任何到点任务。
 * 本类只按既有条件补排一次自动回缩，不改变 CapsuleCountdown 的暂停/常驻口径。
 */
internal class MediaCountdownHealer(private val host: Host) {

    interface Host {
        val context: Context
        val docked: Boolean
        val messageShowing: Boolean
        val hasRoot: Boolean
        val musicVisible: Boolean
        val callShowing: Boolean

        fun countdownPaused(): Boolean
        fun countdownPending(): Boolean
        fun scheduleAutoCollapse()
    }

    private var lastCheckAt = 0L

    fun maybeHeal() {
        if (host.docked || host.messageShowing || !host.hasRoot) return
        if (!host.musicVisible) return
        // 通话行常驻时整组本来就不回缩（设计如此），补排也只会被立刻 PAUSE 掉，
        // 之前每 2 秒刷一对 SCHED/PAUSE 把日志刷满，这里直接不补。
        if (host.callShowing) return
        if (host.countdownPaused() || host.countdownPending()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckAt < 2000L) return
        lastCheckAt = now
        IslandTapDiag.recordEvent(
            host.context, "SCHED", "音乐计时", "MediaIslandView",
            "音乐行在但没排计时，自愈补排一轮"
        )
        host.scheduleAutoCollapse()
    }
}