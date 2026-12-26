package com.example.dynamicislandxposed

import android.app.Notification

/**
 * 媒体会话身份判定。
 *
 * 用于区分“播放器会话重建”和“同一会话内的歌词/进度刷新”，避免通知更新把用户已收起的胶囊重新弹出。
 */
object MediaTrackIdentity {

    fun sessionTokenId(notification: Notification): String? =
        MediaPlayback.sessionToken(notification)?.toString()

    /**
     * 只有存在新旧两个 token 且不同才算新会话。
     * lastTokenId 为空（例如刚销毁窗口）时不能把未知状态当成会话切换。
     */
    fun isNewSession(tokenId: String?, lastTokenId: String?): Boolean =
        tokenId != null && !lastTokenId.isNullOrBlank() && tokenId != lastTokenId
}

/**
 * 最近一次媒体会话身份与标题记忆。
 *
 * token 用于区分播放器会话重建；标题供会话回调判断切歌。
 * 通知标题只有非空时才覆盖，会话切歌回调则按回调给出的标题直接更新。
 */
class MediaSessionIdentityMemory {
    var lastTokenId: String? = null
        private set

    var lastTitle: String? = null
        private set

    fun rememberToken(tokenId: String?) {
        if (tokenId != null) lastTokenId = tokenId
    }

    fun clearToken() {
        lastTokenId = null
    }

    fun rememberNotificationTitle(title: String) {
        if (title.isNotBlank()) lastTitle = title
    }

    fun rememberTrackTitle(title: String) {
        lastTitle = title
    }
}
