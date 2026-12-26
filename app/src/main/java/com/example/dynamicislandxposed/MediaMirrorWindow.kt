package com.example.dynamicislandxposed

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout

/**
 * 音乐大胶囊在宿主镜像接管/收回时的窗口隐身控制。
 *
 * 只负责把主窗与拆窗变成“看不见、点不到、背景透明”，以及收回自绘时恢复触摸和窗级模糊；
 * 何时隐身/收回仍由 MediaIslandView 的 mirrorTick 写手状态机决定。
 */
internal class MediaMirrorWindow(private val host: Host) {

    interface Host {
        val context: Context
        val dialog: Dialog?
        val root: View?
        val params: WindowManager.LayoutParams?
        val wm: WindowManager
        val windowBlurOn: Boolean
        val stack: LinearLayout?
        var mirrorMode: Boolean

        fun invalidateRowGlass()
        fun publishCarrierHidden()
        fun publishCarrierState()
        fun setSplitHidden(hidden: Boolean)
    }

    private var lastGateLogAt = 0L

    /** 真正的隐身/还原：透明度、触摸、窗级模糊只在这里动，避免各处各改一半 */
    fun setHidden(hidden: Boolean) {
        if (host.mirrorMode == hidden) return
        host.mirrorMode = hidden
        // 这扇窗是用 Dialog 建的：透明度和触摸标记必须落在 dialog.window 上，
        // 改 params 再 updateViewLayout 对 Dialog 不生效。
        host.stack?.alpha = if (hidden) 0f else 1f
        applyWindow(hidden)
        if (hidden) host.publishCarrierHidden() else host.publishCarrierState()
        // 拆窗也要跟着：宿主接管后它们不能再露脸、不能再吃触摸；
        // 收回自绘时原样还回去（可能已经被收起，setAlpha/setTouchable 都是空转安全）
        host.setSplitHidden(hidden)
    }

    /**
     * 开关开着但没生效：把三道门分开写清楚，别让用户只看到「还是老样子」。
     * 30 秒最多一条，避免状态机高频调用刷屏。
     */
    fun logGate() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastGateLogAt < 30_000L) return
        lastGateLogAt = now
        val injected = runCatching { IslandPrefs.hostInjected(host.context) }.getOrDefault(false)
        IslandTapDiag.recordEvent(
            host.context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
            "注入未生效｜开关=开 宿主接管=$injected 回执失败=${HostBigMirror.isFailed()}"
        )
    }

    /** 宿主接管时把 App 这扇窗变成「看不见、点不到」，但仍在原位上量尺寸 */
    fun applyWindow(on: Boolean) {
        val notTouch = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val w = runCatching { host.dialog?.window }.getOrNull()
        if (w != null) {
            if (on) {
                // 窗背景就是那层磨砂胶囊：留着一张空磨砂盘会在屏上多出一枚壳
                runCatching { w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
                // 光把背景清透明不够：模糊半径还挂在窗上，系统照样按整扇窗的矩形糊一遍，
                // 胶囊背后就多出一块和窗一样大的方板（圆角全被吃掉）。
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) w.setBackgroundBlurRadius(0)
                }
                w.addFlags(notTouch)
            } else {
                w.clearFlags(notTouch)
                // 收回自绘：按当前配置把窗级真模糊装回去（背景由 refreshMaterials 重铺）
                runCatching { restoreWindowBlur(w) }
            }
        } else {
            host.params?.let { p ->
                p.flags = if (on) p.flags or notTouch else p.flags and notTouch.inv()
                host.root?.let { r -> runCatching { host.wm.updateViewLayout(r, p) } }
                host.invalidateRowGlass()
            }
        }
    }

    /** 收回自绘时把窗级模糊按当前配置装回去：磨砂关 / 跨窗关都按 0 处理 */
    private fun restoreWindowBlur(w: Window) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val glassOn = GlassStyle.enabled(host.context)
        val cross = runCatching { host.wm.isCrossWindowBlurEnabled() }.getOrDefault(false)
        val px = (GlassStyle.radiusDp(host.context) * host.context.resources.displayMetrics.density).toInt()
        w.setBackgroundBlurRadius(if (glassOn && cross && host.windowBlurOn) px else 0)
    }
}