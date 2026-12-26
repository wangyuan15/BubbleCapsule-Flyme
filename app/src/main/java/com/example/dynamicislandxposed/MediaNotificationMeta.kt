package com.example.dynamicislandxposed

import android.app.Notification

/**
 * 媒体通知元数据识别：不依赖 [MediaIslandView] 的窗口、动画和 View 状态。
 *
 * 从 MediaStyle 模板、mediaSession 额外字段和传输类通知三个来源判断，
 * 避免把带操作按钮的聊天通知误判为音乐胶囊。
 */
object MediaNotificationMeta {

    private val LYRIC_KEYS = arrayOf(
        "android.lyric", "lyric", "lyrics", "song_lyric",
        "android.textLines", "textLines", "android.subText"
    )

    fun isMedia(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        val template = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
        if (template.contains("MediaStyle", true)) return true
        @Suppress("DEPRECATION")
        if (extras.containsKey("android.mediaSession")) return true
        // 只有明确的传输类通知才算音乐，不能靠「有两个按钮 + 有标题」猜：
        // 微信 / QQ 的聊天通知也常带两个按钮，会被误判成音乐岛，消息就收纳不起来。
        if (notification.category == Notification.CATEGORY_TRANSPORT) return true
        @Suppress("DEPRECATION")
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return true
        return false
    }

    /** 从通知里捞歌词：各家把歌词塞在不同的键上。 */
    fun extractLyric(notification: Notification): String {
        val extras = notification.extras ?: return ""
        for (key in LYRIC_KEYS) {
            val value = extras.getCharSequence(key)?.toString().orEmpty()
            if (value.isNotBlank() && value.length > 2) return value
        }
        val lines = extras.getCharSequenceArray("android.textLines")
        if (!lines.isNullOrEmpty()) return lines.joinToString("  ") { it.toString() }
        return ""
    }
}
