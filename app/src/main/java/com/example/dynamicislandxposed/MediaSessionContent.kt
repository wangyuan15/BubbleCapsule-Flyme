package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.media.MediaMetadata

/**
 * 媒体音乐行的文本、封面和时长解析。
 *
 * 这里只处理会话元数据、通知 extras、全局封面缓存和应用资源之间的兜底顺序；
 * 不直接操作标题/封面 View，也不负责按钮重建，便于保持与原渲染路径一致。
 */
object MediaSessionContent {

    data class Resolved(
        val title: String,
        val artist: String,
        val displayTitle: String,
        val displayArtist: String,
        val art: Bitmap?,
        val artSource: String,
        val durationMs: Long
    )

    fun resolve(
        context: Context,
        meta: MediaMetadata?,
        notification: Notification?
    ): Resolved {
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val sessionArt = MediaArtDecoder.fromMetadata(context, meta)

        // 会话刚切歌时 metadata 可能是空的：通知 extras 作为文本和封面兜底。
        val extras = notification?.extras
        val notificationTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val notificationText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val notificationArt = MediaArtDecoder.fromExtras(extras, Notification.EXTRA_LARGE_ICON, context)
            ?: MediaArtDecoder.fromExtras(extras, Notification.EXTRA_PICTURE, context)

        val artChoice = MediaArtDecoder.choose(sessionArt, notificationArt, NowArt.bitmap)

        // 会话元数据缺字段时用通知里的补（番茄畅听刚恢复时 metadata 常常是空的）
        val displayTitle = title.ifBlank { notificationTitle }
        val displayArtist = artist.ifBlank { notificationText }
        val durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        return Resolved(
            title = title,
            artist = artist,
            displayTitle = displayTitle,
            displayArtist = displayArtist,
            art = artChoice.bitmap,
            artSource = artChoice.source,
            durationMs = durationMs
        )
    }

    fun appLabelOrPackage(context: Context, pkg: String): String {
        val label = runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull().orEmpty()
        return label.ifBlank { pkg }
    }

    fun appIcon(context: Context, pkg: String): Drawable? =
        runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
}
