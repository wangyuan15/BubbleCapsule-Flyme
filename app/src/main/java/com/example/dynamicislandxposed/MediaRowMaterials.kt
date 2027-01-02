package com.example.dynamicislandxposed

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout

/**
 * 音乐大胶囊的行级/窗级玻璃材质同步。
 *
 * 从 [MediaIslandView] 抽出的材质判定：拆窗行透明、逐行真模糊、多行快照玻璃、
 * 单行窗级真模糊之间的切换，以及行字色/图标着墨和实时窗口坐标取样。
 * 不负责建窗、布局高度和动画，只按宿主当前状态重刷背景与字色。
 */
internal class MediaRowMaterials(private val host: Host) {

    interface Host {
        val context: android.content.Context
        val mirrorMode: Boolean
        val closing: Boolean
        val exiting: Boolean
        val dialog: Dialog?
        val root: View?
        val params: WindowManager.LayoutParams?
        var rowRegionsActive: Boolean
        var windowBlurMulti: Boolean
        var windowBlurOn: Boolean
        var windowBlurApplied: Boolean
        val titleScroll: ScrollingText?
        val subScroll: ScrollingText?
        val buttonRow: LinearLayout?
        val musicBlock: View?
        val messageRow: View?
        val callRow: View?
        val downloadRow: View?
        val navRow: View?

        fun dp(value: Int): Int
        fun visibleRowList(): List<View>
        fun splitOwnedRow(view: View): Boolean
        fun applySceneBackgroundScale()
        fun refreshSplitBackgrounds()
    }

    private var lastRowToneLight: Boolean? = null
    private var lastRowToneEpoch = -1

    fun applyCapsuleBackground(view: View, radiusPx: Float) {
        if (host.splitOwnedRow(view)) {
            // dev-1010：拆窗行的玻璃画在 CapsuleRowWindow 的窗口背景上，行自身必须透明。
            // 以前 detachSlot() 摘掉新消息窗后会无条件 refreshRowMaterials()，把音乐行
            // 又铺上一层行级 GlassPillDrawable；两层同色 tint 叠在一起，透过率骤降，
            // 屏上就是「音乐胶囊变成纯底色」。
            if (GlassStyle.enabled(host.context)) {
                if (view.background != null) {
                    view.background = null
                    view.invalidate()
                    IslandTapDiag.recordEvent(
                        host.context, "GLASS", "拆窗行材质", "MediaIslandView",
                        "行在独立窗：清掉行级背景（防双层叠色）"
                    )
                }
            } else {
                GlassStyle.applyPillBackground(view, radiusPx, blurBacked = false, useStrip = true)
            }
            GlassStyle.applyTextContrast(view)
            IslandLayout.applyBackgroundScale(view, host.context)
            return
        }
        if (host.rowRegionsActive) {
            // 逐行区域真模糊：行只留着色 + 圆角，模糊从区域里透出来
            GlassStyle.applyPillBackground(
                view, radiusPx, blurBacked = true, useStrip = true,
                posProvider = rowGlassPosProvider(view)
            )
        } else if (host.windowBlurMulti) {
            // 一窗多行：窗级模糊用不了（整窗一块板），每行自己铺一枚快照玻璃，
            // 行与行之间那 6dp 缝就真的透出背景，看起来是 N 枚独立胶囊
            // （dev-864：单行走窗级模糊 + 边缘折射，与小胶囊同一套；多行这里仍是快照兜底）
            GlassStyle.applyPillBackground(
                view, radiusPx, blurBacked = false, useStrip = true,
                posProvider = rowGlassPosProvider(view)
            )
        } else if (host.windowBlurOn) {
            // 一窗一行：窗玻璃已经把这枚胶囊糊好并着好色，行再挂一层就是两层叠色
            view.background = null
        } else {
            GlassStyle.applyPillBackground(
                view, radiusPx, blurBacked = false, useStrip = true,
                posProvider = rowGlassPosProvider(view)
            )
        }
        GlassStyle.applyTextContrast(view)
        IslandLayout.applyBackgroundScale(view, host.context)
    }

    /** 窗口材质确定后，把各行的背景按同一个判定重刷一遍（窗糊则行透明，反之走兜底） */
    fun refreshRowMaterials() {
        // dev-1346 §19.517：大胶囊圆角跟随「大胶囊形状」设置（横竖同口径），不再固定半高。
        val rowH = host.dp(RowMetrics.ROW_H_DP).toFloat()
        val r = GlassStyle.bigCapsuleCornerPx(host.context, rowH, rowH)
        arrayOf(host.musicBlock, host.messageRow, host.callRow, host.downloadRow, host.navRow).forEach { v ->
            if (v != null) applyCapsuleBackground(v, r)
        }
        // 音乐行标题/副标题是 ScrollingText 自绘，不走 TextView，得单独改色；
        // dev-1024：横屏默认白字，只有真实背景帧采样到浅底才翻黑。
        val sampleView: View? = host.titleScroll ?: host.musicBlock ?: host.messageRow ?: host.root
        val light = if (sampleView != null) GlassStyle.resolvedLightFor(sampleView)
        else GlassStyle.light(host.context)
        lastRowToneLight = light
        lastRowToneEpoch = GlassSnapshot.epoch
        applyMusicRowInk(light)
        host.applySceneBackgroundScale()
    }

    private fun applyMusicRowInk(light: Boolean) {
        host.titleScroll?.let {
            it.textColorInt = if (light) Color.parseColor("#FF101014") else Color.WHITE
            it.invalidate()
        }
        host.subScroll?.let {
            it.textColorInt = if (light) Color.parseColor("#F2101214") else Color.WHITE
            it.invalidate()
        }
        val ink = if (light) Color.parseColor("#E6141416") else Color.WHITE
        host.buttonRow?.let { row ->
            for (i in 0 until row.childCount) {
                val b = row.getChildAt(i)
                if (b is MediaIconButton) {
                    b.setInk(ink)
                    (b.background as? GradientDrawable)?.setColor(
                        if (light) Color.parseColor("#14000000") else Color.parseColor("#14FFFFFF")
                    )
                }
            }
        }
    }

    /** dev-1024：背景帧或方向变化后，让大胶囊行字色/图标跟着重算（采样不可用时横屏自动白字） */
    fun syncRowToneIfNeeded() {
        val epoch = GlassSnapshot.epoch
        if (epoch != lastRowToneEpoch) {
            lastRowToneEpoch = epoch
            host.visibleRowList().forEach { runCatching { GlassStyle.applyTextContrast(it) } }
        }
        val sampleView: View = host.titleScroll ?: host.musicBlock ?: host.messageRow ?: host.root ?: return
        val light = GlassStyle.resolvedLightFor(sampleView)
        if (light != lastRowToneLight) {
            lastRowToneLight = light
            applyMusicRowInk(light)
        }
    }

    /**
     * dev-1043：App 自绘（API）大胶囊的**行级**玻璃也要拿实时窗口坐标。
     *
     * 多行大胶囊 / 非真模糊兜底时，玻璃挂在每行自己的 background 上
     * （`GlassStyle.applyPillBackground`）。这里以前没传 posProvider，GlassPillDrawable
     * 会退回 `rootView.layoutParams.y`（建窗时的旧值）——窗口被 LiveReserve / 让位 /
     * 拖动下推后，行玻璃仍按旧 y 采桌面壁纸，看着就是「胶囊里的壁纸来自上方」。
     * 坐标口径：主窗实时 `params`（Dialog 每次 relayout 前同步写进 window.attributes）
     * + 行自己在窗内的 `getLocationInWindow` 偏移。
     */
    private fun rowGlassPosProvider(view: View): () -> IntArray {
        val out = IntArray(2)
        val loc = IntArray(2)
        return {
            val lp = host.params
            if (lp == null) {
                out[0] = 0
                out[1] = 0
            } else {
                val dm = view.resources.displayMetrics
                val ww = if (lp.width > 0) lp.width else (view.rootView?.width ?: view.width)
                val left = when (lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) {
                    Gravity.CENTER_HORIZONTAL -> (dm.widthPixels - ww) / 2 + lp.x
                    Gravity.RIGHT -> dm.widthPixels - ww + lp.x
                    else -> lp.x
                }
                loc[0] = 0
                loc[1] = 0
                runCatching { view.getLocationInWindow(loc) }
                out[0] = left + loc[0]
                out[1] = lp.y + loc[1]
            }
            out
        }
    }

    /** 主窗背景 Drawable：真模糊走薄着色（不叠快照），否则走快照取样兜底 */
    fun windowBackgroundDrawable(hostView: View, r: Float): android.graphics.drawable.Drawable {
        if (!GlassStyle.enabled(host.context)) return ColorDrawable(Color.TRANSPARENT)
        // 一窗多行：窗背景必须全透明。不管铺真模糊还是快照玻璃，都是一整块矩形板，
        // 行缝、圆角全被吃掉 —— 这才是那块「大背景盘」的来源。
        if (host.windowBlurMulti) return ColorDrawable(Color.TRANSPARENT)
        val win = host.dialog?.window
        val pos = if (win != null) GlassStyle.windowPillPosProvider(hostView, win)
        else rowGlassPosProvider(hostView)
        return GlassStyle.windowPill(
            hostView, r,
            blurBacked = host.windowBlurOn,
            trackSnapshot = !host.windowBlurOn,
            useStrip = true,
            posProvider = pos
        )
    }

    /**
     * 按当前可见行数切换「窗级真模糊」：
     * 一窗一行 → 开（系统按胶囊 outline 糊，最真实）；一窗多行 → 关（否则一整块板），
     * 关掉后窗背景透明、每行自己铺快照玻璃。
     */
    fun syncWindowBlurForRows(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val d = host.dialog ?: return
        if (host.mirrorMode || host.closing || host.exiting || host.rowRegionsActive) return
        // 0 行也要按「可能多行」保守关掉：建窗那一刻行还没挂上，这时候判成单行会把窗级模糊
        // 打开（日志里就是「行=0 窗级真模糊=true」），等真出多行再关就是闪一下整块板。
        // 行挂上后 n=1、multi 变 false、want 变 true，状态一变这里自然会重判并打开。
        val n = host.visibleRowList().size
        val multi = n > 1 || n == 0
        // dev-864：不再排除 CARRIER_APP —— 大小胶囊统一走窗级真模糊（中间磨砂）
        val want = !multi && GlassStyle.enabled(host.context) && GlassStyle.crossBlurEnabled
        // 状态一致也要看窗上有没有真落实：建窗时按保守值走了，这里必须补一次
        if (!force && host.windowBlurApplied && want == host.windowBlurOn && multi == host.windowBlurMulti) return
        host.windowBlurMulti = multi
        host.windowBlurOn = want
        host.windowBlurApplied = true
        val px = (GlassStyle.radiusDp(host.context) * host.context.resources.displayMetrics.density).toInt()
        runCatching { d.window?.setBackgroundBlurRadius(if (want) px else 0) }
        runCatching {
            val wh = host.dp(RowMetrics.ROW_H_DP).toFloat()
            d.window?.setBackgroundDrawable(
                windowBackgroundDrawable(
                    host.root ?: d.window!!.decorView,
                    GlassStyle.bigCapsuleCornerPx(host.context, wh, wh)
                )
            )
            IslandLayout.applyWindowBackgroundScale(d.window, host.context)
        }
        refreshRowMaterials()
        IslandTapDiag.recordEvent(
            host.context, "GLASS", "大胶囊窗级模糊", "MediaIslandView",
            "行=${host.visibleRowList().size} 窗级真模糊=$want（多行时关掉，逐行快照玻璃）"
        )
    }

    /** 设置里改了亮度/磨砂：在屏面板的行背景 + 主窗背景 + 消息独立窗背景按新值重刷一遍 */
    fun refreshMaterials() {
        refreshRowMaterials()
        // 先把「行数 → 窗级开关」重判一次，再铺窗背景：
        // 反过来的话多行场景会先用旧状态画一块板，下一拍才清掉，肉眼能看见闪一下
        syncWindowBlurForRows(force = true)
        val wh2 = host.dp(RowMetrics.ROW_H_DP).toFloat()
        val r = GlassStyle.bigCapsuleCornerPx(host.context, wh2, wh2)
        host.root?.let { hostView ->
            // 宿主接管时这层窗背景必须保持透明：不然配置一刷新，屏上就多出一枚空磨砂盘
            if (!host.mirrorMode && !host.rowRegionsActive) runCatching {
                host.dialog?.window?.setBackgroundDrawable(windowBackgroundDrawable(hostView, r))
                host.applySceneBackgroundScale()
            }
        }
        host.refreshSplitBackgrounds()
    }
}