package com.example.dynamicislandxposed

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 转屏监听。
 *
 * 竖屏的落位（`y = 设置值`）和横屏（贴状态栏顶边 `y = 0`）是两套口径，
 * 但窗口建好之后不会自己重算——横屏时建的窗口转回竖屏还停在 `y = 0`，
 * 表现就是「下载胶囊自己弹出时贴在状态栏上，比平时高一大截」。
 *
 * 这里统一收一个 `ACTION_CONFIGURATION_CHANGED`，让各个窗口自己重算落位。
 */
object ConfigWatch {

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var receiver: BroadcastReceiver? = null

    fun observe(context: Context, block: () -> Unit) {
        if (!listeners.contains(block)) listeners.add(block)
        if (receiver != null) return
        val appCtx = context.applicationContext ?: context
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                for (l in listeners) runCatching { l() }
            }
        }
        runCatching {
            appCtx.registerReceiver(r, IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED))
            receiver = r
        }
    }

    fun unobserve(block: () -> Unit) {
        listeners.remove(block)
    }
}
