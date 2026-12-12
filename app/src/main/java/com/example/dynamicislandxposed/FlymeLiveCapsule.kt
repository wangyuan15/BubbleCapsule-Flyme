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
    /** 造「两行实况」时用到的 id 段：同包不同 id 才会被 SystemUI 排成两条 */
    private val ROW_IDS = intArrayOf(4101, 4102, 4103)

    fun post(
        context: Context,
        title: String,
        text: String,
        pkg: String,
        pending: PendingIntent?,
        id: Int = NOTIFICATION_ID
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
            putInt("notification.live.type", 10)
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
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addExtras(live)
            .build()

        notification.contentView = card

        val mgr = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // 没授权时 notify() 既不抛异常也不出现：不先拦一下，测试台只会看到「发=true、系统里没有」
        if (!mgr.areNotificationsEnabled()) {
            Log.d(TAG, "live post skipped: notifications disabled pkg=$pkg")
            return false
        }
        val ok = runCatching {
            mgr.notify(id, notification)
        }.onFailure {
            Log.d(TAG, "live notify failed: ${it.message}")
        }.isSuccess
        Log.d(TAG, "flyme live capsule posted ok=$ok pkg=$pkg")
        return ok
    }

    /**
     * 自检：把自己刚发的那条实况从 NotificationManager 里捞出来，逐键打印。
     *
     * 这条路完全不依赖监听器 —— 监听器可能因为渠道 importance=none 把通知丢掉，
     * 但 `getActiveNotifications()` 能看到「到底发出去没有、键名是什么」。
     */
    fun selfCheck(context: Context): String {
        val nm = context.getSystemService(android.app.NotificationManager::class.java)
            ?: return "拿不到 NotificationManager"
        val allowed = nm.areNotificationsEnabled()
        val mine = nm.activeNotifications.firstOrNull { it.id == NOTIFICATION_ID }
            ?: return "系统里没有 id=$NOTIFICATION_ID 的通知（通知权限=${if (allowed) "开" else "关"}，" +
                "渠道=${nm.getNotificationChannel(CHANNEL_ID)?.importance ?: "无"}）"
        val n = mine.notification
        val ex = n.extras ?: return "通知在，但 extras 空"
        val keys = ex.keySet()
        val sb = StringBuilder()
        sb.append("id=").append(mine.id).append(" 键").append(keys.size).append("：")
        for (k in keys) {
            val v = runCatching { ex.get(k) }.getOrNull()
            if (v is Bundle) {
                sb.append('【').append(k).append("={")
                v.keySet().forEach { k2 ->
                    sb.append(k2).append('=')
                        .append(runCatching { v.get(k2) }.getOrNull()?.toString()?.take(22)).append(' ')
                }
                sb.append("}】")
            } else {
                sb.append(k).append('=').append((v?.toString() ?: "null").take(26)).append(' ')
            }
        }
        // 实况通知被系统转成胶囊后，activeNotifications 里可能查不到它 ——
        // 真正决定「有没有让位」的是宿主有没有测到展开，这里一并打出来
        sb.append(" ｜ 让位=").append(LiveReserve.px(context)).append("px（")
            .append(LiveReserve.lastSource).append("）")
        sb.append(" ｜ 宿主=").append(
            if (LiveReserve.hostReported) {
                "${LiveReserve.hostExtraPx}px 展开=${if (LiveReserve.hostExpanded) "是" else "否"}"
            } else "未上报"
        )
        val parsed = FlymeLive.parse(n)
        sb.append(" ｜ 解析=").append(
            if (parsed == null) "null" else "drawn=${parsed.drawn} status=${parsed.capsuleStatus} 键=${FlymeLive.lastCapsuleKey}"
        )
        return sb.toString()
    }

    /**
     * 造一张 N 行的实况卡：同一包里用不同 id 连发，SystemUI 会把它们排成上下 N 条。
     * 用来验证「卡片底边会不会随行数往下长」——真实两行只在外卖 / 打车时出现，没法随时复现。
     * 返回实际发出去几条。
     */
    fun postRows(context: Context, rows: Int): Int {
        var okCount = 0
        for (i in 0 until rows.coerceIn(1, ROW_IDS.size)) {
            val ok = runCatching {
                post(
                    context,
                    "实况 ${i + 1}/${rows}",
                    "模拟第 ${i + 1} 行 · ${CapsuleTest.digits5()}",
                    context.packageName,
                    null,
                    ROW_IDS[i]
                )
            }.getOrDefault(false)
            if (ok) okCount++
        }
        Log.d(TAG, "flyme live rows=$rows posted=$okCount")
        if (okCount > 0) {
            runCatching { SfDiff.watch() }
            runCatching { ScreenProbe.watch() }
        }
        return okCount
    }

    fun cancel(context: Context) {
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ROW_IDS.forEach { mgr.cancel(it) }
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
