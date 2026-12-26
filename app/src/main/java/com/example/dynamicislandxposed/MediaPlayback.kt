package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.view.KeyEvent

/**
 * 媒体播放状态、会话查找、传输指令和通知按钮标题识别。
 *
 * 这里不持有 View、倒计时或胶囊窗口状态；[MediaIslandView] 负责点击后的 UI 编排，
 * 本对象只提供可复用、可单独验证的媒体控制基础能力。
 */
object MediaPlayback {

    fun isPlayingState(state: Int?): Boolean =
        state == android.media.session.PlaybackState.STATE_PLAYING ||
            state == android.media.session.PlaybackState.STATE_BUFFERING ||
            state == android.media.session.PlaybackState.STATE_CONNECTING

    fun isPlaying(controller: MediaController?): Boolean =
        runCatching { isPlayingState(controller?.playbackState?.state) }.getOrDefault(false)

    /** 按包名在活跃媒体会话里找控制器。 */
    fun findActiveController(context: Context, pkg: String): MediaController? = runCatching {
        val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val component = android.content.ComponentName(context, IslandNotificationListener::class.java)
        mgr.getActiveSessions(component)
            .firstOrNull { it.packageName == pkg }
    }.getOrNull()

    /** 从媒体通知 extras 中取 MediaSession token，兼容新旧 Parcelable API。 */
    @Suppress("DEPRECATION")
    fun sessionToken(notification: Notification): MediaSession.Token? {
        val extras = notification.extras ?: return null
        val raw = extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION) ?: return null
        return raw as? MediaSession.Token ?: runCatching {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        }.getOrNull()
    }

    /**
     * 优先用通知携带的 token 建控制器；国产播放器常不带 token，再按包名查活跃会话。
     * 这里只负责解析控制器，不注册回调、不改变 View 状态。
     */
    fun resolveController(
        context: Context,
        notification: Notification?,
        pkg: String
    ): MediaController? {
        val fromToken = notification?.let { n ->
            sessionToken(n)?.let { token ->
                runCatching { MediaController(context, token) }.getOrNull()
            }
        }
        if (fromToken != null) return fromToken
        if (pkg.isNotEmpty()) return findActiveController(context, pkg)
        return null
    }

    fun keyCodeFor(kind: Int): Int = when (kind) {
        MediaIconButton.PREV -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        MediaIconButton.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
        else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
    }

    fun dispatchMediaKey(context: Context, kind: Int) {
        val code = keyCodeFor(kind)
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }.onFailure { android.util.Log.d("DynamicIsland", "dispatchMediaKey failed: ${it.message}") }
        android.util.Log.d("DynamicIsland", "media key dispatched: $code")
    }

    /** 通知 action 标题不固定，按中英文常见文案归类为三个媒体键。 */
    fun classifyActionTitle(title: String): Int = when {
        title.contains("上一") || title.contains("prev", true) || title.contains("rewind", true) ->
            MediaIconButton.PREV
        title.contains("下一") || title.contains("next", true) || title.contains("forward", true) ->
            MediaIconButton.NEXT
        title.contains("暂停") || title.contains("pause", true) -> MediaIconButton.PAUSE
        title.contains("播放") || title.contains("play", true) -> MediaIconButton.PLAY
        else -> MediaIconButton.PLAY
    }

    fun canPerformAction(kind: Int, actions: Long): Boolean = when (kind) {
        MediaIconButton.PREV ->
            actions and android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L
        MediaIconButton.NEXT ->
            actions and android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT != 0L
        else -> actions and (
            android.media.session.PlaybackState.ACTION_PLAY_PAUSE or
                android.media.session.PlaybackState.ACTION_PLAY or
                android.media.session.PlaybackState.ACTION_PAUSE
            ) != 0L
    }

    /**
     * 进度总时长：MediaSession 元数据优先，通知 progressMax 兜底。
     * 小于 1 秒的 max 多半是百分比进度，不能当时长。
     */
    fun resolveDurationMs(metaDurationMs: Long, notificationProgressMax: Long, fallbackMs: Long): Long {
        if (metaDurationMs > 0L) return metaDurationMs
        if (notificationProgressMax > 1000L) return notificationProgressMax
        return fallbackMs
    }

    /** 计算进度条比例；拖动松手后的短时间内优先使用目标位置，避免视觉回弹。 */
    fun progressFraction(
        state: Int,
        positionMs: Long,
        lastPositionUpdateTimeMs: Long,
        elapsedRealtimeMs: Long,
        seekTargetMs: Long,
        seekTargetAtMs: Long,
        totalDurationMs: Long
    ): Float {
        val pendingSeek = seekTargetMs >= 0L && elapsedRealtimeMs - seekTargetAtMs < 1200L
        val position = if (pendingSeek) {
            seekTargetMs
        } else {
            var pos = positionMs
            if (state == android.media.session.PlaybackState.STATE_PLAYING) {
                pos += elapsedRealtimeMs - lastPositionUpdateTimeMs
            }
            pos
        }
        val total = totalDurationMs.coerceAtLeast(1L)
        return (position.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    fun canSeekTo(controller: MediaController?): Boolean = runCatching {
        controller?.playbackState?.actions?.and(
            android.media.session.PlaybackState.ACTION_SEEK_TO
        ) != 0L
    }.getOrDefault(false)

    fun seekTo(controller: MediaController?, positionMs: Long): Boolean {
        val controls = controller?.transportControls ?: return false
        return runCatching { controls.seekTo(positionMs) }.isSuccess
    }

    /** 直接向 MediaSession 发传输指令；调用方负责控制器缺失和失败兜底。 */
    fun performTransport(controller: MediaController?, kind: Int, playing: Boolean): Boolean {
        val controls = controller?.transportControls ?: return false
        return runCatching {
            when (kind) {
                MediaIconButton.PREV -> controls.skipToPrevious()
                MediaIconButton.NEXT -> controls.skipToNext()
                else -> if (playing) controls.pause() else controls.play()
            }
        }.isSuccess
    }
}
