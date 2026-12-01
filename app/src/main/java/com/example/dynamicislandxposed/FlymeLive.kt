package com.example.dynamicislandxposed

import android.app.Notification
import android.os.Bundle

/**
 * Flyme 原生「实况通知」的 extras 解析。
 *
 * 字段口径来自参考工程 `Flyme-Live-Notification-Demo`
 * （`app/src/main/java/org/avium/test/LiveNotificationManager.kt` + `res/layout/live_notification_capsule.xml`）：
 *
 * ```
 * is_live                                  // 外层：这条是不是实况
 * notification.live.type                   // 外层：实况种类
 * notification.live.operation              // 外层：操作（0 = 展示）
 * notification.live.capsule                // 内层 Bundle：胶囊本体
 *   notification.live.capsuleStatus        // 1 = 真的画在状态栏上
 *   notification.live.capsuleType          // 胶囊样式枚举
 *   notification.live.capsuleIcon          // Parcelable 图标
 *   notification.live.capsuleBgColor       // 胶囊底色
 *   notification.live.capsuleContentColor  // 文字色
 *   notification.live.capsuleContent       // 文案
 *   notification.live.capsule.content.remote.view  // 胶囊 RemoteViews
 * ```
 *
 * 那位作者在 README 里也标了：部分枚举值仍是「idk, need int」，
 * 所以这里**只做识别与透出**，不拿枚举值去猜行为；真正要接原生实况胶囊时，
 * 先抓一条系统自己的实况通知对着 [describe] 的输出核一遍再动手。
 */
object FlymeLive {

    const val KEY_IS_LIVE = "is_live"
    const val KEY_LIVE_TYPE = "notification.live.type"
    const val KEY_OPERATION = "notification.live.operation"
    const val KEY_CAPSULE = "notification.live.capsule"

    const val KEY_CAPSULE_STATUS = "notification.live.capsuleStatus"
    const val KEY_CAPSULE_TYPE = "notification.live.capsuleType"
    const val KEY_CAPSULE_CONTENT = "notification.live.capsuleContent"
    const val KEY_CAPSULE_BG = "notification.live.capsuleBgColor"
    const val KEY_CAPSULE_CONTENT_COLOR = "notification.live.capsuleContentColor"
    const val KEY_CAPSULE_REMOTE_VIEW = "notification.live.capsule.content.remote.view"

    data class Info(
        val isLive: Boolean,
        val liveType: Int?,
        val operation: Int?,
        val capsuleStatus: Int?,
        val capsuleType: Int?,
        val bgColor: Int?,
        val contentColor: Int?,
        val content: String?,
        val hasRemoteView: Boolean
    ) {
        /** 真正画在状态栏上的胶囊才占位置 */
        val drawn: Boolean get() = isLive && capsuleStatus == 1
    }

    fun parse(n: Notification?): Info? {
        val ex = n?.extras ?: return null
        val capsule: Bundle? = runCatching { ex.getBundle(KEY_CAPSULE) }.getOrNull()
        val isLive = ex.getBoolean(KEY_IS_LIVE, false) ||
            runCatching { capsule?.getInt(KEY_CAPSULE_STATUS, 0) == 1 }.getOrDefault(false)
        if (!isLive && capsule == null) return null
        return Info(
            isLive = isLive,
            liveType = ex.intOrNull(KEY_LIVE_TYPE),
            operation = ex.intOrNull(KEY_OPERATION),
            capsuleStatus = capsule?.intOrNull(KEY_CAPSULE_STATUS),
            capsuleType = capsule?.intOrNull(KEY_CAPSULE_TYPE),
            bgColor = capsule?.intOrNull(KEY_CAPSULE_BG),
            contentColor = capsule?.intOrNull(KEY_CAPSULE_CONTENT_COLOR),
            content = runCatching { capsule?.getCharSequence(KEY_CAPSULE_CONTENT)?.toString() }.getOrNull(),
            hasRemoteView = runCatching { capsule?.containsKey(KEY_CAPSULE_REMOTE_VIEW) }.getOrNull() == true
        )
    }

    /** 诊断用的一行；不是实况通知返回 null */
    fun describe(n: Notification?): String? {
        val i = parse(n) ?: return null
        if (!i.isLive) return null
        return buildString {
            append("is_live=").append(i.isLive)
            append("｜liveType=").append(i.liveType ?: "-")
            append("｜op=").append(i.operation ?: "-")
            append("｜capsule=").append(i.capsuleStatus ?: "-")
            append("｜type=").append(i.capsuleType ?: "-")
            append("｜底色=").append(i.bgColor?.let { String.format("#%08X", it) } ?: "-")
            append("｜字色=").append(i.contentColor?.let { String.format("#%08X", it) } ?: "-")
            append("｜remoteView=").append(if (i.hasRemoteView) "有" else "无")
            i.content?.takeIf { it.isNotBlank() }?.let { append("｜文案=「").append(it).append("」") }
        }
    }

    private fun Bundle.intOrNull(key: String): Int? =
        runCatching { if (containsKey(key)) getInt(key) else null }.getOrNull()
}
