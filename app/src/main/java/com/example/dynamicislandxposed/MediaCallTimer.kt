package com.example.dynamicislandxposed

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.view.View

/**
 * 通话行计时文本与每秒刷新。
 *
 * 只负责从接通起点生成 `状态 · mm:ss`、在主线程每秒刷新通话行，并在宿主镜像模式下
 * 补推一帧；通话状态、动作和窗口仍由 MediaIslandView 管理。
 */
internal class MediaCallTimer(private val host: Host) {

    interface Host {
        val context: Context
        val handler: Handler
        val active: Boolean
        val mirrorMode: Boolean
        val baseSub: String
        var startedAt: Long
        val callRow: View?

        fun pokeMirror()
    }

    private var tick: Runnable? = null

    fun timerText(status: String): String {
        val sec = ((SystemClock.elapsedRealtime() - host.startedAt) / 1000).toInt()
        return "%s · %02d:%02d".format(status, sec / 60, sec % 60)
    }

    fun start() {
        if (host.startedAt == 0L) host.startedAt = SystemClock.elapsedRealtime()
        if (tick != null) return
        val r = object : Runnable {
            override fun run() {
                if (!host.active) return
                (host.callRow as? CallCapsuleRow)?.setTimer(timerText(host.baseSub))
                // 注入模式屏上是宿主画的那一行：每秒把新文字推一帧，秒数和 App 同步
                if (host.mirrorMode) host.pokeMirror()
                host.handler.postDelayed(this, 1000L)
            }
        }
        tick = r
        host.handler.postDelayed(r, 1000L)
    }

    fun stop() {
        tick?.let { host.handler.removeCallbacks(it) }
        tick = null
    }
}