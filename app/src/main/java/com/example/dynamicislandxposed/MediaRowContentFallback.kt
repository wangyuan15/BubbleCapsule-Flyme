package com.example.dynamicislandxposed

import android.content.Context
import android.widget.ImageView

/**
 * 音乐行“不许空着”的文本与图标兜底。
 *
 * 番茄畅听等通知 extras 常年为空，会话 metadata 在切歌瞬间也可能为空。
 * 这里只补当前行 View：标题空时显示应用名，副标题空时显示包名，封面空时显示应用图标。
 *
 * 注意：应用图标直接设置到 ImageView，不经过 [MediaArtBinder] 的封面 key/NowArt 同步，
 * 这是为了保持原有兜底行为；按钮重建由调用方按通知 action 顺序另行处理。
 */
object MediaRowContentFallback {

    fun fillTextAndIcon(
        context: Context,
        pkg: String,
        title: String,
        sub: String,
        titleView: ScrollingText?,
        subView: ScrollingText?,
        artView: ImageView?
    ) {
        if (titleView?.currentText().isNullOrBlank() && title.isBlank()) {
            titleView?.setContent(MediaSessionContent.appLabelOrPackage(context, pkg))
        }
        if (subView?.currentText().isNullOrBlank() && sub.isBlank()) {
            subView?.setContent(pkg)
        }
        if (artView?.drawable == null) {
            MediaSessionContent.appIcon(context, pkg)?.let { artView?.setImageDrawable(it) }
        }
    }
}
