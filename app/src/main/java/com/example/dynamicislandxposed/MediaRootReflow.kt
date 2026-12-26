package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.WindowManager

/**
 * 音乐大胶囊主窗的纵向落位重排。
 *
 * 负责实况让位变化时的 shiftY 动画/宿主直落、转屏与配置变更后的几何重算落位，
 * 以及「落位/跳过」时间链诊断。窗口高度收缩、拆窗重排和业务行状态不在这里改。
 */
internal class MediaRootReflow(private val host: Host) {

    interface Host {
        val context: Context
        val params: WindowManager.LayoutParams?
        val root: View?
        val gestureActive: Boolean
        val mirrorArmed: Boolean
        val mirrorMode: Boolean
        var pendingReflow: Boolean
        var lastSnapshot: IslandPrefs.Snapshot
        var reflowAnimator: android.animation.ValueAnimator?

        fun restY(yDp: Int): Int
        fun layoutX(xDp: Int): Int
        fun windowWidth(snapshot: IslandPrefs.Snapshot): Int
        fun applyStackWidth(snapshot: IslandPrefs.Snapshot)
        fun relayout(view: View?, p: WindowManager.LayoutParams)
        fun mirrorTick()
        fun postDelayed(r: Runnable, delayMs: Long)
        fun syncSplitWindowX()
        fun syncSplitWindowWidth()
        fun syncSceneAlpha()
        fun refreshRowMaterials()
        fun persistLandscapeScene(reason: String)
    }

    /** 时间链：上一次真正落到的 y。只有变了才写一条，避免每帧刷屏 */
    private var lastLandY = Int.MIN_VALUE

    /** 记一条「胶囊真的挪到哪了」——探测/判决/采用/落位四段靠它对时间 */
    fun noteLand(y: Int) {
        if (y == lastLandY) return
        lastLandY = y
        IslandTapDiag.recordEvent(
            host.context, "落位", "y=$y", "MediaIslandView", "采用 ${LiveReserve.px(host.context)}px"
        )
    }

    /** 时间链：让位回调被打断时记一条——「判了但没落地」全靠它解释 */
    private var lastSkipAt = 0L
    private var lastSkipWhy = ""

    fun skipReflow(why: String) {
        val now = SystemClock.uptimeMillis()
        if (why == lastSkipWhy && now - lastSkipAt < 2000L) return
        lastSkipAt = now
        lastSkipWhy = why
        IslandTapDiag.recordEvent(
            host.context, "落位", "跳过", "MediaIslandView",
            "$why ｜让位 ${LiveReserve.px(host.context)}px"
        )
    }

    fun reflowForLiveReserve() {
        val p = host.params ?: run { skipReflow("没有窗参（这局没建大胶囊窗）"); return }
        val v = host.root ?: run { skipReflow("没有根视图"); return }
        if (host.gestureActive) {
            host.pendingReflow = true
            skipReflow("手指还在屏幕上")
            return
        }
        host.pendingReflow = false
        val target = host.restY(host.lastSnapshot.yDp)
        // 宿主在画的时候这扇 App 窗是隐身的（mirrorTick 无条件隐身），
        // 给它做 190ms 动画没有任何观感价值，却制造了一个 230ms 的窗口期：
        // 「动画跑完再推」这段时间里宿主的 model 还是旧 y，屏上就是
        // 实况已经展开、胶囊还压在上面（12-11 09:23 用户反馈的现象）。
        // 宿主画就一步到位，模型立刻等于目标值。
        if (host.mirrorArmed || host.mirrorMode) {
            host.reflowAnimator?.cancel()
            if (p.y != target) {
                p.y = target
                runCatching { host.relayout(v, p) }
            }
            host.mirrorTick()
            noteLand(target)
            IslandTapDiag.record(
                host.context,
                "实况让位 y=$target（实况 ${LiveReserve.rows} 位，宿主直落）"
            )
            return
        }
        if (p.y == target) return
        host.reflowAnimator?.cancel()
        val from = p.y
        host.reflowAnimator = CapsuleAnimator.shiftY(
            view = v,
            p = p,
            fromY = from,
            toY = target,
            // 这里刻意不每帧 mirrorTick。12-11 09:09 实测：每帧推一次，宿主跟着
            // carrierFrame 的 ±1~2px 浮动反复重排，屏上就是胶囊一直上下抖。
            // 只在动画跑完推一次，宿主一次性落到目标位。
            onFrame = { runCatching { host.relayout(v, p) } },
            onEnd = { noteLand(target) },
            durationMs = if (target < from) CapsuleSwipe.Y_BACK_MS else CapsuleSwipe.Y_SHIFT_MS
        )
        host.reflowAnimator?.start()
        // 动画跑完再推：这一拍的 p.y 已经是目标值，model 读它，宿主不会拿到中间态
        if (host.mirrorMode) host.postDelayed({ runCatching { host.mirrorTick() } }, 230L)
        IslandTapDiag.record(
            host.context,
            "实况让位 y=$from → $target（实况 ${LiveReserve.rows} 位）"
        )
    }

    /** 转屏/分辨率变化：按当前方向重算 y 与宽度，直接落位（转屏本身就是硬切换，不做动画） */
    fun reflowForConfig() {
        val p = host.params ?: return
        val v = host.root ?: return
        if (host.gestureActive) {
            host.pendingReflow = true
            return
        }
        // 位置页现在是直接拖真实胶囊：配置一改就得按盘上的新值落位。
        // 以前这里读 lastSnapshot（上一次 show 那一刻的快照），页面上怎么拖这扇窗都不动。
        val snap = IslandPrefs.load(host.context)
        host.lastSnapshot = snap
        val target = host.restY(snap.yDp)
        val targetX = host.layoutX(snap.xDp)
        val targetW = host.windowWidth(snap)
        if (p.y != target) p.y = target
        if (p.x != targetX) p.x = targetX
        if (p.width != targetW) p.width = targetW
        host.applyStackWidth(snap)
        runCatching { host.relayout(v, p) }
        // dev-1022：转屏后主窗 p.x/p.width 已重算，拆窗的横向偏移和宽度也要同步（横屏 xDp=0）。
        host.syncSplitWindowX()
        host.syncSplitWindowWidth()
        // dev-1024：转屏后透明度基准与字色判定立即跟上（横屏 30% 白字）
        host.syncSceneAlpha()
        runCatching { GlassStyle.forgetAllTone() }
        runCatching { host.refreshRowMaterials() }
        // 注入开着时这扇 App 窗是隐身的，真正在屏上的是宿主那扇：配置一改必须把新几何
        // 推过去（mirrorModel 的 y/宽读的就是这里的 p 和 lastSnapshot），
        // 否则调整页里拖滑杆，屏上的胶囊一动不动（12-09「胶囊调整没有预览」）。
        host.mirrorTick()
        IslandTapDiag.record(host.context, "配置重排 y=$target x=$targetX 宽=$targetW")
        v.post { host.persistLandscapeScene("转屏重排后") }
    }
}