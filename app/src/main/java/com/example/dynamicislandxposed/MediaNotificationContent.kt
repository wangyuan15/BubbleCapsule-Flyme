package com.example.dynamicislandxposed

import android.app.Notification
import android.media.MediaMetadata
import android.media.session.MediaController

/**
 * 媒体通知渲染文本读取。
 *
 * 只负责从通知和已绑定会话中安全读取标题、正文、歌词与元数据兜底字段；
 * View 写入、控制器绑定和按钮刷新仍由 MediaIslandView 编排。
 */
object MediaNotificationContent {

    data class NotificationText(
        val title: String,
        val artist: String,
        val lyric: String
    )

    data class DisplayTexts(
        val title: String,
        val subtitle: String
    )

    fun readNotificationText(notification: Notification): NotificationText {
        val extras = notification.extras
        return NotificationText(
            title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            artist = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            lyric = MediaNotificationMeta.extractLyric(notification)
        )
    }

    /**
     * 通知文本与会话元数据的展示优先级：
     * 标题先通知后会话；副标题先歌词，再通知正文/艺术家，最后会话艺术家。
     */
    fun resolveDisplayTexts(
        notificationText: NotificationText,
        sessionTitle: String,
        sessionArtist: String
    ): DisplayTexts {
        val title = notificationText.title.ifBlank { sessionTitle }
        val subtitle = notificationText.lyric
            .ifBlank { notificationText.artist }
            .ifBlank { sessionArtist }
        return DisplayTexts(title, subtitle)
    }

    fun sessionTitle(controller: MediaController?): String = runCatching {
        controller?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
    }.getOrDefault("")

    fun sessionArtist(controller: MediaController?): String = runCatching {
        controller?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: controller?.metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
    }.getOrNull().orEmpty()
}
