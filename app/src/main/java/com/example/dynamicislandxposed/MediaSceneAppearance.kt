package com.example.dynamicislandxposed

import android.content.Context

/**
 * 音乐大胶囊在横屏/视频守护场景下的外观口径。
 *
 * 只决定是否压暗和窗口静止 alpha；实际 relayout、拆窗 alpha 同步与诊断仍由主类执行。
 */
internal object MediaSceneAppearance {

    /** 横屏视频场景里新消息胶囊的整窗不透明度：能看见内容，又不至于糊住画面 */
    const val VIDEO_REST_ALPHA = 0.30f

    /**
     * dev-1302 §19.459：横屏不再压暗音乐胶囊（也不把整窗降到 0.30），
     * 避免样式发灰/发暗与 Flyme 低 alpha 窗不路由触摸；竖屏视频守护仍可压暗。
     */
    fun dim(context: Context): Boolean =
        IslandLayout.isLandscape(context) ||
            (GameGuard.isSuppressed() && GameGuard.isVideoScene())

    /**
     * 窗口级静止透明度。
     * dev-1026 §19.183：横屏临时使用 1.0 做点击回归隔离；竖屏视频守护保留原 30%。
     */
    fun restAlpha(context: Context): Float =
        if (IslandLayout.isLandscape(context)) {
            // dev-1321 §19.480：横屏逻辑基准 0.50（绘制层内容 70%/背景 30%，WMS alpha 仍为 1）
            IslandLayout.capsuleAlpha(context)
        } else if (GameGuard.isSuppressed() && GameGuard.isVideoScene()) {
            VIDEO_REST_ALPHA
        } else {
            1f
        }
}