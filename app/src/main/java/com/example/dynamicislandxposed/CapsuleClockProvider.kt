package com.example.dynamicislandxposed

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * SystemUI → App 的计时事件通道。
 *
 * 普通广播从 SystemUI 发到 App 时，App 在后台/服务空闲态可能收不到；系统配置那条
 * 广播能到，但胶囊计时这种必须准点的事件不能赌。Provider 是 binder 调用，只要进程
 * 能起来就一定执行，而且和 App 里的音乐岛共用同一个 CapsuleCountdown.class。
 */
class CapsuleClockProvider : ContentProvider() {

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        when (method) {
            METHOD_EVENT -> {
                val event = extras?.getInt(EXTRA_EVENT, 0) ?: 0
                val duration = extras?.getLong(EXTRA_DURATION, 3000L) ?: 3000L
                val deadline = extras?.getLong(EXTRA_DEADLINE, 0L) ?: 0L
                // Provider.call 跑在 binder 线程，view 的 hide/动画必须回主线程
                main.post {
                    when (event) {
                        IslandBridge.CAPSULE_EVENT_SHOW -> CapsuleCountdown.remoteShow(duration, deadline)
                        IslandBridge.CAPSULE_EVENT_DOWN -> CapsuleCountdown.remoteTouchDown()
                        IslandBridge.CAPSULE_EVENT_UP -> CapsuleCountdown.remoteTouchUp(duration, deadline)
                        IslandBridge.CAPSULE_EVENT_COLLAPSE -> CapsuleCountdown.remoteCollapse()
                    }
                }
            }
        }
        return Bundle.EMPTY
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        val AUTHORITY: String = BuildConfig.APPLICATION_ID + ".capsuletimer"
        const val PATH = "event"
        const val METHOD_EVENT = "event"
        const val EXTRA_EVENT = "event"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_DEADLINE = "deadline"

        val URI: Uri = Uri.parse("content://$AUTHORITY")
    }
}
