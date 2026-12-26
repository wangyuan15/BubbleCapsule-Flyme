package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.widget.ImageView

/**
 * 音乐大胶囊封面绑定器。
 *
 * 统一处理专辑位图/应用图标的去重、封面 View 写入、收起花朵共享封面以及宿主配置刷新。
 * artKey 是有状态的：窗口销毁或重新绑定时需要 reset，避免新 View 被旧 key 挡住。
 */
class MediaArtBinder(
    private val context: Context,
    private val artViewProvider: () -> ImageView?
) {
    private var artKey: String? = null

    val hasArt: Boolean
        get() = artKey != null

    fun reset() {
        artKey = null
    }

    /** 只在封面真的换了才重设；allowIcon=false 时宁可留空也不换成应用图标。 */
    fun apply(
        bitmap: Bitmap?,
        pkg: String,
        allowIcon: Boolean,
        source: String = "session"
    ) {
        val key = if (bitmap != null) {
            "b${System.identityHashCode(bitmap)}:${bitmap.width}x${bitmap.height}"
        } else {
            "i:$pkg"
        }
        if (key == artKey) return
        val target = artViewProvider() ?: return

        if (bitmap != null) {
            target.setImageBitmap(bitmap)
            target.visibility = View.VISIBLE
            artKey = key
            // 花要拿同一张封面：播放器收起成花后，胶囊左侧那一格就是这张图。
            NowArt.set(bitmap)
            IslandTapDiag.recordEvent(
                context, "ART", "大胶囊面板", "MediaIslandView",
                "封面来源=$source 尺寸=${bitmap.width}x${bitmap.height} pkg=$pkg"
            )
            // 封面换了：宿主进程那朵花也得跟着换一份缩略图过去。
            runCatching {
                IslandBridge.updateConfig(context, IslandPrefs.load(context))
            }
        } else if (allowIcon) {
            runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()?.let { icon ->
                target.setImageDrawable(icon)
                target.visibility = View.VISIBLE
                artKey = key
                IslandTapDiag.recordEvent(
                    context, "ART", "大胶囊面板", "MediaIslandView",
                    "封面来源=icon（会话/通知/缓存都空） pkg=$pkg"
                )
            }
        }
    }
}
