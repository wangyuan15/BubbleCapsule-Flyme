package com.example.dynamicislandxposed

import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState

/**
 * 媒体会话回调分发器。
 *
 * 从 MediaIslandView 中拆出 MediaController.Callback 的状态判断：
 * - 切歌时退出用户手动展开态并更新标题/封面；
 * - 播放状态变化时刷新按钮；正常播放安排自动回缩，暂停/停止立即收音乐行。
 *
 * View、封面缓存、倒计时和窗口状态仍由 [Host] 实现，避免本类直接持有 Android View。
 */
class MediaSessionCallbackDispatcher(
    private val host: Host
) {

    interface Host {
        val currentPkg: String

        fun lastTitleOrNull(): String?
        fun onTrackChanged(title: String)
        fun showSessionTitle(title: String)
        fun applySessionArt(metadata: MediaMetadata)
        fun updateButtonsState(state: Int)
        fun scheduleAutoCollapse()
        fun cancelAutoCollapse()

        /** 播放器暂停/停止：立即按现有退场流程收音乐行（通话等例外由 View 判定）。 */
        fun onPlaybackStopped(state: Int)
    }

    private var lastCallbackState: Int = PlaybackState.STATE_NONE

    fun createCallback(): MediaController.Callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            metadata ?: return
            val newTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
            // 换到另一首：这不是用户手动点开的那一屏了，回缩计时重新开始
            val titleChanged = !newTitle.isNullOrBlank() && newTitle != host.lastTitleOrNull()
            if (titleChanged) {
                host.onTrackChanged(newTitle)
            }
            newTitle?.let {
                if (it.isNotBlank()) host.showSessionTitle(it)
            }
            host.applySessionArt(metadata)
            // 元数据刷新（封面/时长/歌词）绝不重置回缩计时；
            // 切歌也不重排：本轮 3 秒从音乐岛显示那一刻算起，避免又被一直续命。
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val st = state?.state ?: PlaybackState.STATE_NONE
            host.updateButtonsState(st)
            // 只在「状态真的换了」时才动回缩计时。很多播放器每秒都会发一次
            // STATE_PLAYING（进度刷新），以前每次都 scheduleAutoCollapse()，
            // 计时被无限重置 —— 这就是「自动弹出后一直不回缩」的原因。
            if (st == lastCallbackState) return
            val cameFromPlaying = lastCallbackState == PlaybackState.STATE_PLAYING
            lastCallbackState = st
            if (st == PlaybackState.STATE_PLAYING) {
                if (!cameFromPlaying) host.scheduleAutoCollapse()
            } else if (st == PlaybackState.STATE_PAUSED ||
                st == PlaybackState.STATE_STOPPED ||
                st == PlaybackState.STATE_NONE
            ) {
                // 暂停/停止立即按现有退场流程收音乐行，不再等 mediaCollapseMs。
                // 通话常驻、消息/下载/导航行、拆窗布局与横滑 pausedAway 例外由 View 保留。
                host.onPlaybackStopped(st)
            }
            // BUFFERING / CONNECTING / SKIPPING 等过渡态：既不动计时也不取消，
            // 免得缓冲一下就把岛收掉，或者把已有的 3 秒重新数一遍
        }
    }
}
