package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.widget.SeekBar
import androidx.annotation.MainThread
import android.media.session.MediaController

/**
 * 音乐进度条的拖动状态和刷新编排。
 *
 * 从 MediaIslandView 中拆出：拖动期间暂停 tick 回写、松手 seek、目标位置短期兜底，
 * 以及进度比例计算。控制器补绑、时长来源、触摸倒计时和按钮刷新仍由 [Host] 接入。
 */
class MediaProgressController(
    private val host: Host
) {

    interface Host {
        val context: Context
        val currentPkg: String

        fun durationMs(): Long
        fun refreshControllerForSeek()
        fun currentController(): MediaController?
        fun onSeekTouchDown()
        fun onSeekTouchUp()
        fun onPlaybackStateForProgress(state: Int)
    }

    private var seeking = false
    private var seekTargetMs = -1L
    private var seekTargetAt = 0L

    fun isSeeking(): Boolean = seeking

    fun clearSeekTarget() {
        seekTargetMs = -1L
    }

    @MainThread
    fun onStartTrackingTouch() {
        seeking = true
        seekTargetMs = -1L
        host.onSeekTouchDown()
    }

    @MainThread
    fun onStopTrackingTouch(progress: Int, maxValueRaw: Int) {
        val total = host.durationMs()
        val maxValue = maxValueRaw.coerceAtLeast(1)
        val controller = host.currentController()
        if (total <= 0L) {
            IslandTapDiag.recordEvent(
                host.context, "SEEK", "音乐进度", "MediaIslandView",
                "时长未知，忽略拖动 progress=$progress 控制器=${controller?.packageName ?: "无"}"
            )
            host.onSeekTouchUp()
            seeking = false
            return
        }

        val target = total * progress / maxValue
        host.refreshControllerForSeek()
        val activeController = host.currentController()
        val hasSeekAction = MediaPlayback.canSeekTo(activeController)
        // seekTo() 不抛异常不等于播放器真支持：番茄畅听不声明 ACTION_SEEK_TO，
        // 以前这里记“结果=true”并先画目标位置，松手 1.2 秒后必回弹。
        val ok = hasSeekAction && MediaPlayback.seekTo(activeController, target)
        if (ok) {
            seekTargetMs = target
            seekTargetAt = SystemClock.elapsedRealtime()
        } else {
            seekTargetMs = -1L
        }

        IslandTapDiag.recordEvent(
            host.context, "SEEK", "音乐进度", "MediaIslandView",
            "目标=${target}ms 时长=${total}ms 控制器=${activeController?.packageName ?: "无"} " +
                "支持seek=$hasSeekAction 结果=$ok"
        )
        // 拖完进度条也重置回缩倒计时
        host.onSeekTouchUp()
        Log.d(TAG, "seek to $target / $total controller=${activeController?.packageName}")
        seeking = false
    }

    @MainThread
    fun update(bar: SeekBar) {
        if (seeking) return
        val controller = host.currentController() ?: return
        val total = host.durationMs()
        if (total <= 0L) {
            bar.progress = 0
            return
        }
        val state = runCatching { controller.playbackState }.getOrNull() ?: return
        val fraction = MediaPlayback.progressFraction(
            state = state.state,
            positionMs = state.position,
            lastPositionUpdateTimeMs = state.lastPositionUpdateTime,
            elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            seekTargetMs = seekTargetMs,
            seekTargetAtMs = seekTargetAt,
            totalDurationMs = total
        )
        bar.progress = (fraction * bar.max).toInt()
        // 播放/暂停图标以会话状态为唯一真值：500ms 刷一次，切歌、暂停、被系统暂停都能跟上
        host.onPlaybackStateForProgress(state.state)
    }

    private companion object {
        const val TAG = "DynamicIsland"
    }
}
