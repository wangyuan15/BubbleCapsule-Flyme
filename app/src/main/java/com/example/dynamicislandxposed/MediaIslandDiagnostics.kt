package com.example.dynamicislandxposed

import android.app.Dialog
import android.content.Context
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout

/**
 * 音乐大胶囊的只读诊断文本与横屏现场落盘。
 *
 * 从 [MediaIslandView] 拆出，避免排查字段拼接散落在窗口/媒体绑定流程中；
 * 本类不改变任何窗口、动画或媒体状态。
 */
internal class MediaIslandDiagnostics(private val host: Host) {

    interface Host {
        val context: Context
        val params: WindowManager.LayoutParams?
        val dialog: Dialog?
        val titleScroll: ScrollingText?
        val subScroll: ScrollingText?
        val artView: ImageView?
        val buttonRow: LinearLayout?
        val musicBlock: View?
        val messageRow: View?
        val messageWindow: CapsuleRowWindow?

        fun musicVisible(): Boolean
        fun visibleRows(): List<View>
        fun buttonRectsText(): String
        fun messageWindowDiag(): String
        fun musicWindowDiag(): String
    }

    /** 诊断：承载方式 + 窗矩形 + 可见行的实际上下沿，用来核对模糊盘有没有贴住胶囊 */
    fun windowDiag(): String {
        val p = host.params ?: return "无窗口"
        val rows = host.visibleRows()
        if (rows.isEmpty()) {
            return "承载=${if (host.dialog != null) "Dialog" else "悬浮窗"} 窗=${p.width}×${p.height} 无行"
        }
        val loc = IntArray(2)
        rows.first().getLocationOnScreen(loc)
        val top = loc[1]
        rows.last().getLocationOnScreen(loc)
        val bottom = loc[1] + rows.last().height
        return "承载=${if (host.dialog != null) "Dialog" else "悬浮窗"} 窗=(${p.x},${p.y}) ${p.width}×${p.height}" +
            " 行窗=${if (host.messageWindow != null) "消息单独一扇" else "单窗"}" +
            " 行=$top..$bottom(${rows.size}行) 区域=${RowBlurRegions.lastResult} 失败={${GlassStyle.attachFail}}"
    }

    /** 诊断：音乐行到底有没有内容 / 窗口落在哪 */
    fun contentDiag(): String {
        val t = host.titleScroll?.currentText().orEmpty()
        val sb = host.subScroll?.currentText().orEmpty()
        val p = host.params
        return "音乐行=${if (host.musicVisible()) "在" else "无"}" +
            " ｜字=${t.length}/${sb.length}" +
            " ｜封面=${if (host.artView?.drawable != null) "有" else "无"}" +
            " ｜键=${host.buttonRow?.childCount ?: 0}" +
            " ｜窗=${p?.width ?: 0}x${p?.height ?: 0}@${p?.x ?: 0},${p?.y ?: 0}" +
            " a=${p?.alpha ?: -1f}" +
            " ｜视频=${if (GameGuard.isVideoScene()) "是" else "否"}"
    }

    /** 诊断：两扇大胶囊窗各自挂了哪一层背景，核对有没有行快照玻璃残留在某一扇上 */
    fun materialDiag(): String {
        fun bgName(v: View?): String {
            val b = v?.background ?: return "null"
            val cls = b.javaClass.simpleName
            val tag = (b as? GlassPillDrawable)?.let { if (it.blurBacked) "live" else "snap" } ?: ""
            return if (tag.isEmpty()) cls else "$cls/$tag"
        }
        val mainBg = host.dialog?.window?.decorView?.background?.javaClass?.simpleName ?: "无"
        return "主窗背景=$mainBg ｜音乐行=${bgName(host.musicBlock)} 消息行=${bgName(host.messageRow)}" +
            " ｜nativeBlur=${GlassStyle.nativeBlur} crossBlur=${GlassStyle.crossBlurEnabled} 半径=${GlassStyle.radiusDp(host.context)}dp" +
            " ｜${host.messageWindow?.diag().orEmpty()}"
    }

    /**
     * dev-1022：横屏落位/触摸现场。核对「守护判定横屏，但落位判定没认出横屏」
     * 以及消息拆窗当前 y/flags/最近一次触摸是否到达窗口。
     */
    fun landscapeDiag(): String {
        val p = host.params ?: return "无大胶囊窗"
        val context = host.context
        val dm = context.resources.displayMetrics
        val cfg = context.resources.configuration
        val rot = runCatching {
            (context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
        }.getOrNull()
        val dir = if (cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "横" else "竖"
        val split = host.messageWindowDiag()
        val music = host.musicWindowDiag()
        return "落位横屏=${if (IslandLayout.isLandscape(context)) "是" else "否"}" +
            " 守护横屏=${if (GameGuard.isLandscape(context)) "是" else "否"}" +
            " 旋转=$rot 配置=$dir 资源=${dm.widthPixels}x${dm.heightPixels}" +
            " 主窗=(${p.x},${p.y}) ${p.width}x${p.height} a=${"%.2f".format(p.alpha)} d=${"%.2f".format(runCatching { host.dialog?.window?.decorView?.alpha ?: 1f }.getOrDefault(1f))} flags=0x${Integer.toHexString(p.flags)}" +
            " ｜$music ｜$split ｜按钮=${host.buttonRectsText()}" +
            " ｜最近触摸=${IslandTapDiag.lastTouchText()}"
    }

    /** dev-1023：窗还在时把横屏几何落到独立槽，收起/重启后仍能导出最后一帧。 */
    fun persistLandscapeScene(reason: String) {
        if (host.params == null) return
        runCatching {
            val line = "$reason ${landscapeDiag()} ｜花窗=${DockBus.liveGeometry()}"
            IslandTapDiag.noteScene(host.context, line)
            if (GameGuard.isLandscape(host.context)) {
                IslandTapDiag.noteLandEvent(host.context, line)
            }
        }
    }
}