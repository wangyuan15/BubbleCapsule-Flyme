package com.example.dynamicislandxposed

import android.os.Handler

/**
 * 音乐大胶囊主线程周期刷新器。
 *
 * 只负责固定节拍的启动/停止与自续 postDelayed；每一拍做什么由宿主回调决定。
 */
internal class MediaPeriodicTicker(
    private val handler: Handler,
    private val intervalMs: Long = 500L,
    private val onTick: () -> Unit
) {
    private var runnable: Runnable? = null

    fun start() {
        stop()
        val r = object : Runnable {
            override fun run() {
                onTick()
                handler.postDelayed(this, intervalMs)
            }
        }
        runnable = r
        handler.post(r)
    }

    fun stop() {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
    }
}