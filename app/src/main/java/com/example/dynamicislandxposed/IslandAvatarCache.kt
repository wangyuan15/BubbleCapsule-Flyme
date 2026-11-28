package com.example.dynamicislandxposed

import android.app.Notification
import android.app.Person
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Parcelable

/**
 * 会话头像：只从通知自带的 Person / 会话图标里取，拿不到就退回首字母圆点。
 * 学 `sisjxj/FlymeIsland` 的 `NotificationAvatarExtractor`：
 * 优先 `android.conversationIcon`，再 `MessagingStyle` 最后一位发送者头像，
 * 最后才是 largeIcon；统一缩到 48px，内存缓存，不落盘、不打日志。
 */
object IslandAvatarCache {

    private const val MAX = 24
    private val cache = object : LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
            size > MAX
    }

    fun key(pkg: String, user: Int, contact: String): String =
        "$pkg|$user|${contact.trim()}"

    @Synchronized
    fun get(key: String): Bitmap? = cache[key]

    @Synchronized
    fun put(key: String, bitmap: Bitmap) {
        cache[key] = bitmap
    }

    fun extract(context: Context, notification: Notification): Bitmap? {
        return runCatching {
            var icon: Icon? = null
            val extras = notification.extras
            if (extras != null) {
                val conversation = extras.get("android.conversationIcon")
                if (conversation is Icon) icon = conversation
                if (icon == null) {
                    val raw = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
                    if (raw != null) {
                        val messages = Notification.MessagingStyle.Message
                            .getMessagesFromBundleArray(raw as Array<Parcelable>)
                        for (i in messages.indices.reversed()) {
                            val person: Person? = messages[i].senderPerson
                            val personIcon = person?.icon
                            if (personIcon != null) {
                                icon = personIcon
                                break
                            }
                        }
                    }
                }
                if (icon == null) {
                    val raw = extras.get(Notification.EXTRA_MESSAGING_PERSON)
                    if (raw is Person) icon = raw.icon
                }
            }
            if (icon == null) {
                val raw = extras?.get(Notification.EXTRA_LARGE_ICON)
                if (raw is Icon) icon = raw
            }
            if (icon == null) return null
            val drawable = icon.loadDrawable(context) ?: return null
            val size = 48
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.TRANSPARENT)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }
}
