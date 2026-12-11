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

    /**
     * 内层胶囊 Bundle 的候选键。
     *
     * 参考工程用的是 `notification.live.capsule`，但不同 Flyme 版本 / 不同 App 发出来的
     * 实况，内层可能直接平铺在外层 extras 上（键名去掉 `notification.live.capsule` 前缀），
     * 也可能挂在 `notification.live` 里。所以这里按候选表逐层找，不认死一个键名。
     */
    private val CAPSULE_BUNDLE_KEYS = arrayOf(
        "notification.live.capsule",
        "notification.live",
        "android.live.capsule",
        "live_capsule"
    )

    private val STATUS_KEYS = arrayOf(
        "notification.live.capsuleStatus", "capsuleStatus", "capsule_status", "status"
    )
    private val TYPE_KEYS = arrayOf(
        "notification.live.capsuleType", "capsuleType", "capsule_type", "type"
    )
    private val CONTENT_KEYS = arrayOf(
        "notification.live.capsuleContent", "capsuleContent", "capsule_content", "content", "text"
    )
    private val BG_KEYS = arrayOf(
        "notification.live.capsuleBgColor", "capsuleBgColor", "bgColor", "background_color"
    )
    private val CONTENT_COLOR_KEYS = arrayOf(
        "notification.live.capsuleContentColor", "capsuleContentColor", "contentColor", "content_color"
    )
    private val REMOTE_VIEW_KEYS = arrayOf(
        "notification.live.capsule.content.remote.view",
        "notification.live.capsuleContentRemoteView",
        "capsule.content.remote.view",
        "remoteViews",
        "remote_view"
    )
    private val LIVE_TYPE_KEYS = arrayOf(
        "notification.live.type", "live.type", "liveType"
    )
    private val OPERATION_KEYS = arrayOf(
        "notification.live.operation", "live.operation", "liveOperation"
    )

    /**
     * 实况解析（容错版）。
     *
     * 判定顺序：外层 `is_live` → 候选 Bundle 里的 status==1 → 任何一个键名带 live 且
     * 带胶囊内容。以前只认单一键名，Flyme 16 换名后就直接 `rows=0`、胶囊不让位。
     */
    fun parse(n: Notification?): Info? {
        val ex = n?.extras ?: return null
        // 候选 Bundle：先看约定键，再看「任何一个值本身是 Bundle 且带 status/content」的键
        var capsule: Bundle? = null
        var capsuleKey: String? = null
        for (k in CAPSULE_BUNDLE_KEYS) {
            val b = runCatching { ex.getBundle(k) }.getOrNull()
            if (b != null && (b.intAny(STATUS_KEYS) != null || b.strAny(CONTENT_KEYS) != null)) {
                capsule = b; capsuleKey = k; break
            }
        }
        if (capsule == null) {
            for (k in ex.keySet()) {
                if (runCatching { ex.get(k) }.getOrNull() !is Bundle) continue
                val b = runCatching { ex.getBundle(k) }.getOrNull() ?: continue
                if (b.intAny(STATUS_KEYS) == null && b.strAny(CONTENT_KEYS) == null) continue
                capsule = b; capsuleKey = k; break
            }
        }

        val status = capsule?.intAny(STATUS_KEYS) ?: ex.intAny(STATUS_KEYS)
        val content = capsule?.strAny(CONTENT_KEYS) ?: ex.strAny(CONTENT_KEYS)
        val hasLiveKey = ex.keySet().any { it.contains("live", true) }
        val isLive = ex.getBoolean(KEY_IS_LIVE, false) ||
            runCatching { ex.getBoolean("isLive", false) }.getOrDefault(false) ||
            status == 1 ||
            (hasLiveKey && (content != null || capsule != null))
        if (!isLive) return null
        return Info(
            isLive = isLive,
            liveType = ex.intAny(LIVE_TYPE_KEYS),
            operation = ex.intAny(OPERATION_KEYS),
            capsuleStatus = status,
            capsuleType = capsule?.intAny(TYPE_KEYS) ?: ex.intAny(TYPE_KEYS),
            bgColor = capsule?.intAny(BG_KEYS) ?: ex.intAny(BG_KEYS),
            contentColor = capsule?.intAny(CONTENT_COLOR_KEYS) ?: ex.intAny(CONTENT_COLOR_KEYS),
            content = content,
            hasRemoteView = runCatching {
                val b = capsule
                if (b != null) REMOTE_VIEW_KEYS.any { b.containsKey(it) }
                else REMOTE_VIEW_KEYS.any { ex.containsKey(it) }
            }.getOrDefault(false)
        ).also {
            // 命中的内层键名进诊断：键名换过一次，下次一眼看出当前是哪种布局
            lastCapsuleKey = capsuleKey ?: "外层平铺"
        }
    }

    /** 最近一次解析命中的内层 Bundle 键名（诊断用） */
    @Volatile
    var lastCapsuleKey: String = "还没跑"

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
            // 导航实况的「左转」这类指令，可能藏在标题/正文/副标题/大文本里，
            // 光看胶囊文案只有一个「10米」。把四个标准字段全摊出来，一次就能定位该读哪个。
            val ex = n?.extras ?: return@buildString
            fun dump(label: String, key: String) {
                val t = runCatching { ex.getCharSequence(key)?.toString()?.trim() }.getOrNull()
                if (!t.isNullOrEmpty()) append("｜").append(label).append("=「").append(t.take(24)).append("」")
            }
            dump("标题", Notification.EXTRA_TITLE)
            dump("正文", Notification.EXTRA_TEXT)
            dump("副标题", Notification.EXTRA_SUB_TEXT)
            dump("大文本", Notification.EXTRA_BIG_TEXT)
            dump("信息", Notification.EXTRA_INFO_TEXT)
            val keys = ex.keySet().filter { it.contains("turn", true) || it.contains("maneuver", true) ||
                it.contains("direction", true) || it.contains("sub", true) }
            if (keys.isNotEmpty()) {
                append("｜相关键=").append(keys.joinToString(","))
            }
        }
    }

    private fun Bundle.intOrNull(key: String): Int? =
        runCatching { if (containsKey(key)) getInt(key) else null }.getOrNull()

    /** 按候选键取第一个能转成 Int 的值 */
    private fun Bundle.intAny(keys: Array<String>): Int? {
        for (k in keys) {
            val v = runCatching { get(k) }.getOrNull() ?: continue
            val i = when (v) {
                is Int -> v
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull()
                else -> null
            }
            if (i != null) return i
        }
        return null
    }

    /** 按候选键取第一个非空文本 */
    private fun Bundle.strAny(keys: Array<String>): String? {
        for (k in keys) {
            val v = runCatching { get(k) }.getOrNull() ?: continue
            val t = (v as? CharSequence)?.toString() ?: continue
            if (t.isNotBlank()) return t
        }
        return null
    }
}
