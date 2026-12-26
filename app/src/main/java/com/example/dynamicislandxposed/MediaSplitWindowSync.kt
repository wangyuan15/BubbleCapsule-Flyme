package com.example.dynamicislandxposed

import android.view.WindowManager

/**
 * 拆窗行与主窗的对齐同步：转屏/改宽度/主窗跟手时，把当前 x、宽度、场景 alpha
 * 同步给仍在独立窗里的行，自入场中的窗不抢它的起跑参数。
 */
internal class MediaSplitWindowSync(private val host: Host) {

    interface Host {
        val params: WindowManager.LayoutParams?
        val splitWins: List<CapsuleRowWindow>
        val windowBaseAlpha: Float
    }

    fun syncX() {
        val x = host.params?.x ?: return
        host.splitWins.forEach {
            if (it.selfEntering) return@forEach
            runCatching { it.setWindowX(x) }
        }
    }

    fun syncWidth() {
        val width = host.params?.width ?: return
        host.splitWins.forEach {
            if (it.selfEntering) return@forEach
            runCatching { it.setWindowWidth(width) }
        }
    }

    fun syncAlpha() {
        val base = host.windowBaseAlpha
        host.splitWins.forEach { w ->
            if (w.selfEntering) return@forEach
            runCatching { w.setAlpha(base) }
        }
    }
}