package com.example.dynamicislandxposed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews

/**
 * Flyme 原生「实况通知」胶囊。
 *
 * 参照 Ruyue-Kinsenka/Flyme-Live-Notification-Demo：Flyme 的 SystemUI 会读普通通知里的一段
 * extras，自己把胶囊画在摄像头挖孔位置，不需要我们抢窗口类型、也不需要注入 SystemUI。
 *
 * 结构（照抄 demo，键名是 Flyme 私有协议）：
 *   notification.extras:
 *     is_live = true
 *     notification.live.type = 2            // 实况通知类型
 *     notification.live.operation = 0       // 0 = 显示
 *     notification.live.capsule (Bundle):
 *         capsuleStatus = 1                 // 胶囊启用
 *         capsuleType = 5                   // 胶囊样式
 *         capsuleContent = 文本
 *         capsuleIcon = Icon
 *         capsuleBgColor / capsuleContentColor
 *         capsule.content.remote.view = RemoteViews（胶囊自定义布局）
 *
 * 注意这是厂商私有协议，只在 Flyme 上生效；其他 ROM 上就是一条普通通知，所以默认关闭。
 */
object FlymeLiveCapsule {

    private const val TAG = "DynamicIsland"
    private const val CHANNEL_ID = "island_live_capsule"
    private const val NOTIFICATION_ID = 4101

    fun post(
        context: Context,
        title: String,
        text: String,
        pkg: String,
        pending: PendingIntent?
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        runCatching { ensureChannel(appCtx) }.onFailure {
            Log.d(TAG, "live channel failed: ${it.message}")
        }

        val label = text.ifBlank { title }.ifBlank { "新消息" }
        val capsuleViews = RemoteViews(appCtx.packageName, R.layout.live_capsule).apply {
            setTextViewText(R.id.capsule_content, label.take(18))
        }

        val capsule = Bundle().apply {
            putInt("notification.live.capsuleStatus", 1)
            putInt("notification.live.capsuleType", 5)
            putString("notification.live.capsuleContent", label)
            putParcelable(
                "notification.live.capsuleIcon",
                Icon.createWithResource(appCtx, R.drawable.ic_island)
            )
            putInt("notification.live.capsuleBgColor", 0xFF0A0A0C.toInt())
            putInt("notification.live.capsuleContentColor", 0xFFFFFFFF.toInt())
            putParcelable("notification.live.capsule.content.remote.view", capsuleViews)
        }

        val live = Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 0)
            putInt("notification.live.type", 2)
            putBundle("notification.live.capsule", capsule)
        }

        val card = RemoteViews(appCtx.packageName, R.layout.live_card).apply {
            setTextViewText(R.id.card_title, title.ifBlank { label })
            setTextViewText(R.id.card_text, text.ifBlank { label })
        }

        val contentIntent = pending ?: PendingIntent.getActivity(
            appCtx,
            0,
            Intent(appCtx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island)
            .setContentTitle(title.ifBlank { "气泡胶囊" })
            .setContentText(text.ifBlank { label })
            .setContentIntent(contentIntent)
            .setShowWhen(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addExtras(live)
            .build()

        notification.contentView = card

        val ok = runCatching {
            val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(NOTIFICATION_ID, notification)
        }.onFailure {
            Log.d(TAG, "live notify failed: ${it.message}")
        }.isSuccess
        Log.d(TAG, "flyme live capsule posted ok=$ok pkg=$pkg")
        return ok
    }

    fun cancel(context: Context) {
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(NOTIFICATION_ID)
        }
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "气泡胶囊实况通知",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Flyme 原生实况通知胶囊"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(channel)
    }
}
