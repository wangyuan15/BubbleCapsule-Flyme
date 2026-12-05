package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState

/**
 * 「现在在放什么」的封面。
 *
 * 唱片胶囊花要显示专辑封面，但封面只有在 App 进程的 MediaIslandView 里才拿得到
 * （它握着 MediaController 的 metadata）。花可能画在三个地方：DockBus 小窗、
 * 灵动岛窗口、注入状态栏。前两个都在 App 进程，直接读这里就够了。
 *
 * 注入状态栏在 SystemUI 进程，读不到这里的 Bitmap，那边会退回占位色块——
 * 属于已知的口径差异，等宿主能把封面塞进 CONFIG 广播再补。
 */
internal object NowArt {

    @Volatile
    var bitmap: Bitmap? = null
        private set

    /** 上一次封面变化的时刻，用来给「换了歌但封面还没到」留一点缓冲 */
    @Volatile
    var stampAt: Long = 0L
        private set

    fun set(bmp: Bitmap?) {
        if (bmp === bitmap) return
        bitmap = bmp
        stampAt = android.os.SystemClock.uptimeMillis()
    }

    fun clear() {
        bitmap = null
        stampAt = 0L
    }

    /** 缓存封面是否已陈旧：空图视为陈旧；有图但超过 olderThanMs 没更新也算 */
    fun stale(olderThanMs: Long): Boolean {
        val b = bitmap ?: return true
        return stampAt <= 0L || android.os.SystemClock.uptimeMillis() - stampAt > olderThanMs
    }

    /**
     * 宿主侧的兜底：SystemUI 进程自己就能读媒体会话（它持 MEDIA_CONTENT_CONTROL）。
     * 广播那条路只要有一次没送到（刚重启、Binder 拒了大图），花就永远是占位色块；
     * 这里有权限就自己捞一张，捞不到再退回占位。
     */
    fun pullFromSystem(context: Context, staleMs: Long = 120_000L): Boolean {
        if (bitmap != null && !stale(staleMs)) return true
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return false
        val sessions = runCatching { msm.getActiveSessions(null) }.getOrNull() ?: return false
        for (c in sessions) {
            val st = c.playbackState ?: continue
            if (st.state != PlaybackState.STATE_PLAYING) continue
            val meta = c.metadata ?: continue
            val art = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: continue
            val soft = if (art.config == Bitmap.Config.HARDWARE) {
                runCatching { art.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: continue
            } else art
            set(soft)
            return true
        }
        return false
    }

    /** 诊断行：宿主到底有没有拿到封面、多大 */
    fun diag(): String {
        val b = bitmap ?: return "封面=无"
        val t = if (stampAt <= 0L) "-" else
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date(stampAt))
        return "封面=${b.width}x${b.height}@$t"
    }
}
