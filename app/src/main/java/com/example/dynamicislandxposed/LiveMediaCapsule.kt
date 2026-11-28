package com.example.dynamicislandxposed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews

/**
 * 音乐胶囊改成「让系统画」：走 Flyme 实况通知（live notification）通道。
 *
 * 目的：顶部胶囊的样式、圆角、进出动画、堆叠规矩全交给系统，天生和系统通知堆叠一致，
 * 不用再一轮轮对圆角/淡出曲线。我们只负责塞歌名、歌手和专辑封面。
 *
 * 协议是 Flyme 私有的（`notification.live.*` 那套键名），官方文档没写，只能照
 * Ruyue-Kinsenka/Flyme-Live-Notification-Demo 的键名来；系统升级改键名就失效，
 * 所以是个开关，默认关。
 *
 * 按钮：实况通知上的三个键是我们自己的 PendingIntent，收到后按媒体会话下发指令
 * （这和 Flyme 媒体卡片「点系统按钮 → 给媒体应用下发信号」是同一条路）。
 */
object LiveMediaCapsule {

    private const val TAG = "DynamicIsland"
    private const val CHANNEL_ID = "island_media_live"
    private const val NOTIFICATION_ID = 4102

    const val ACTION_MEDIA_CMD = "com.example.dynamicislandxposed.MEDIA_CMD"
    const val EXTRA_CMD = "extra_cmd"

    /** 当前已经在系统胶囊里显示的那首歌，用来做去重，别每秒刷新一次通知 */
    private var lastKey = ""
    private var posted = false

    fun sync(context: Context, controller: MediaController?) {
        val appCtx = context.applicationContext ?: context
        if (controller == null) {
            clear(appCtx)
            return
        }
        val meta = runCatching { controller.metadata }.getOrNull()
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        if (title.isBlank()) {
            clear(appCtx)
            return
        }
        val playing = controller.playbackState?.state == PlaybackState.STATE_PLAYING
        val key = "$title|$artist|$playing|${controller.packageName}"
        if (key == lastKey && posted) return
        lastKey = key
        val art = runCatching {
            meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        }.getOrNull()
        post(appCtx, controller.packageName, title, artist, art, playing)
    }

    fun clear(context: Context) {
        if (!posted) {
            lastKey = ""
            return
        }
        posted = false
        lastKey = ""
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(NOTIFICATION_ID)
        }
    }

    private fun post(
        context: Context,
        pkg: String,
        title: String,
        artist: String,
        art: Bitmap?,
        playing: Boolean
    ) {
        runCatching { ensureChannel(context) }
        val content = if (artist.isNotBlank()) "$title · $artist" else title
        val capsule = RemoteViews(context.packageName, R.layout.live_capsule).apply {
            setTextViewText(R.id.capsule_content, content.take(18))
        }
        // 封面优先；拿不到就退回模块图标
        val icon = if (art != null) Icon.createWithBitmap(art)
        else Icon.createWithResource(context, R.drawable.ic_island)

        val live = Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 0)
            putInt("notification.live.type", 2)
            putBundle(
                "notification.live.capsule",
                Bundle().apply {
                    putInt("notification.live.capsuleStatus", 1)
                    putInt("notification.live.capsuleType", 5)
                    putString("notification.live.capsuleContent", content)
                    putParcelable("notification.live.capsuleIcon", icon)
                    putInt("notification.live.capsuleBgColor", 0xFF0A0A0C.toInt())
                    putInt("notification.live.capsuleContentColor", 0xFFFFFFFF.toInt())
                    putParcelable(
                        "notification.live.capsule.content.remote.view",
                        capsule
                    )
                }
            )
        }

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_island)
            .setContentTitle(title)
            .setContentText(if (artist.isNotBlank()) artist else title)
            .setContentIntent(contentPending(context, pkg))
            .setShowWhen(false)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .addExtras(live)
        if (art != null) {
            runCatching { builder.setLargeIcon(art) }
        }
        // 三个键：上一首 / 播放暂停 / 下一首，全部回我们自己的广播
        builder.addAction(action(context, "上一首", "prev"))
        builder.addAction(action(context, if (playing) "暂停" else "播放", "toggle"))
        builder.addAction(action(context, "下一首", "next"))

        val ok = runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(NOTIFICATION_ID, builder.build())
        }.onFailure { Log.d(TAG, "live media post failed: ${it.message}") }.isSuccess
        posted = ok
        Log.d(TAG, "live media capsule ok=$ok pkg=$pkg title=$title")
    }

    private fun contentPending(context: Context, pkg: String): PendingIntent {
        val launch = runCatching {
            context.packageManager.getLaunchIntentForPackage(pkg)
        }.getOrNull()?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            7,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun action(context: Context, label: String, cmd: String): Notification.Action {
        val intent = Intent(context, MediaCommandReceiver::class.java)
            .setAction(ACTION_MEDIA_CMD)
            .putExtra(EXTRA_CMD, cmd)
        val pi = PendingIntent.getBroadcast(
            context,
            cmd.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_island),
            label,
            pi
        ).build()
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "音乐实况通知", NotificationManager.IMPORTANCE_LOW).apply {
                description = "把正在播放的歌交给 Flyme 实况通知画成胶囊"
                setShowBadge(false)
                setSound(null, null)
            }
        )
    }
}

/** 实况通知上的按钮：按媒体会话下发指令 */
class MediaCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra(LiveMediaCapsule.EXTRA_CMD) ?: return
        runCatching {
            val service = ComponentName(context, IslandNotificationListener::class.java)
            val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val list = mgr.getActiveSessions(service)
            val playing = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            val ctrl = playing ?: list.firstOrNull()
            val controls = ctrl?.transportControls ?: return@runCatching
            when (cmd) {
                "prev" -> controls.skipToPrevious()
                "next" -> controls.skipToNext()
                "toggle" -> if (playing != null) controls.pause() else controls.play()
            }
            Log.d("DynamicIsland", "media cmd=$cmd -> ${ctrl?.packageName}")
        }.onFailure { Log.d("DynamicIsland", "media cmd failed: ${it.message}") }
    }
}
