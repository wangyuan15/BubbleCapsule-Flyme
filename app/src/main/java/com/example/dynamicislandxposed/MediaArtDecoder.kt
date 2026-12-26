package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.media.MediaMetadata

/**
 * 音乐岛封面解码：会话元数据、内容 URI、通知 extras 与应用图标兜底。
 *
 * 这里只负责把不同来源解码成 [Bitmap]，不持有 View，也不负责封面去重、
 * 宿主同步或埋点；这些仍由 MediaIslandView 的 applyArt 编排。
 */
object MediaArtDecoder {

    data class ArtChoice(
        val bitmap: Bitmap?,
        val source: String
    )

    /** 会话封面优先，其次通知大图，再用进程内封面缓存；都为空时由调用方走应用图标。 */
    fun choose(sessionArt: Bitmap?, notificationArt: Bitmap?, cachedArt: Bitmap?): ArtChoice {
        val source = when {
            sessionArt != null -> "session"
            notificationArt != null -> "notif"
            cachedArt != null -> "nowart"
            else -> "icon"
        }
        return ArtChoice(sessionArt ?: notificationArt ?: cachedArt, source)
    }

    /** 通知封面按系统常见顺序读取：largeIcon 优先，其次大图 Picture。 */
    fun fromNotification(context: Context, notification: Notification?): Bitmap? {
        val extras = notification?.extras
        return fromExtras(extras, Notification.EXTRA_LARGE_ICON, context)
            ?: fromExtras(extras, Notification.EXTRA_PICTURE, context)
    }

    fun decodeUri(context: Context, uri: String?): Bitmap? {
        if (uri.isNullOrBlank()) return null
        return runCatching {
            context.contentResolver.openInputStream(android.net.Uri.parse(uri))?.use {
                android.graphics.BitmapFactory.decodeStream(it)
            }
        }.getOrNull()
    }

    fun fromMetadata(context: Context, meta: MediaMetadata?): Bitmap? = runCatching {
        NowArt.metaBitmap(context, meta, MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: NowArt.metaBitmap(context, meta, MediaMetadata.METADATA_KEY_ART)
            ?: decodeUri(context, meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI))
            ?: decodeUri(context, meta?.getString(MediaMetadata.METADATA_KEY_ART_URI))
    }.getOrNull()

    /**
     * dev-950：EXTRA_LARGE_ICON 在 Android 16 上可能是 Icon（番茄畅听等），不能按 Bitmap
     * 直接取——Kotlin 泛型 getParcelable<Bitmap> 会在取值处生成 check-cast 直接抛
     * ClassCastException 把 App 进程带走。用无类型的 extras.get 再安全判定，Icon 转 Bitmap。
     */
    fun fromExtras(extras: android.os.Bundle?, key: String, context: Context): Bitmap? {
        if (extras == null) return null
        val raw = runCatching { extras.get(key) }.getOrNull() ?: return null
        return when (raw) {
            is Bitmap -> raw
            is Icon -> iconToBitmap(context, raw)
            else -> null
        }
    }

    fun iconToBitmap(context: Context, icon: Icon): Bitmap? = runCatching {
        val d = icon.loadDrawable(context) ?: return@runCatching null
        val iw = d.intrinsicWidth.takeIf { it > 0 } ?: 192
        val ih = d.intrinsicHeight.takeIf { it > 0 } ?: 192
        val scale = minOf(1f, 512f / maxOf(iw, ih).coerceAtLeast(1))
        val w = maxOf(1, (iw * scale).toInt())
        val h = maxOf(1, (ih * scale).toInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(canvas)
        bmp
    }.getOrNull()
}
