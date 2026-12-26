package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.util.Log
import android.view.MotionEvent
import android.widget.LinearLayout

/**
 * 音乐岛三个控制键的 View 构建与点击编排。
 *
 * 按钮本身的绘制在 [MediaIconButton]，媒体指令在 [MediaPlayback]；本类只负责把它们
 * 按通知 action 顺序组装起来，并保留原有的触摸诊断、回缩计时、延迟刷新和
 * PendingIntent 兜底顺序。MediaIslandView 通过 [Host] 提供仍依赖页面状态的能力。
 */
object MediaButtonBinder {

    private const val BUTTON_DP = 26

    data class PlaybackSnapshot(
        val state: Int?,
        val actions: Long
    )

    interface Host {
        val isPlaying: Boolean
        val currentPkg: String

        fun dp(value: Int): Int
        fun geometryShort(): String
        fun buttonRectsText(): String
        fun playbackSnapshot(): PlaybackSnapshot
        fun transport(kind: Int): Boolean
        fun onButtonTouchDown()
        fun onButtonTouchUp()
        fun scheduleAutoCollapse()
        fun scheduleButtonRefresh()
    }

    /**
     * 按播放状态刷新三个按钮的图标和可用透明度。
     * 返回是否处于播放/缓冲/连接态，供宿主同步自己的 isPlaying 字段。
     */
    fun renderPlaybackState(row: LinearLayout?, state: Int, actions: Long): Boolean {
        val playing = MediaPlayback.isPlayingState(state)
        row ?: return playing

        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) as? MediaIconButton ?: continue
            val enabled = MediaPlayback.canPerformAction(child.kind, actions)
            child.alpha = if (actions == 0L || enabled) 1f else 0.45f
        }
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) as? MediaIconButton ?: continue
            if (child.kind == MediaIconButton.PLAY || child.kind == MediaIconButton.PAUSE) {
                child.setKind(if (playing) MediaIconButton.PAUSE else MediaIconButton.PLAY)
            }
        }
        return playing
    }

    fun describeRects(row: LinearLayout?): String {
        row ?: return "无按钮行"
        if (row.childCount == 0) return "无按钮"
        return (0 until row.childCount).joinToString(";") { i ->
            val child = row.getChildAt(i)
            val location = IntArray(2)
            runCatching { child.getLocationOnScreen(location) }
            val name = when ((child as? MediaIconButton)?.kind) {
                MediaIconButton.PREV -> "上一首"
                MediaIconButton.NEXT -> "下一首"
                else -> "播放/暂停"
            }
            "$name=[${location[0]},${location[1]},${location[0] + child.width},${location[1] + child.height}]"
        }
    }

    fun containsTouch(row: LinearLayout?, rawX: Float, rawY: Float): Boolean {
        row ?: return false
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) ?: continue
            val loc = IntArray(2)
            child.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + child.width &&
                rawY >= loc[1] && rawY <= loc[1] + child.height
            ) return true
        }
        return false
    }

    fun bind(
        row: LinearLayout,
        context: Context,
        notification: Notification?,
        host: Host
    ) {
        row.removeAllViews()

        val actions = notification?.actions ?: emptyArray()
        val kinds = actions.map { MediaPlayback.classifyActionTitle(it.title?.toString().orEmpty()) }

        // 通知里 actions 的顺序不固定，先按「上一首 / 播放暂停 / 下一首」取一遍；
        // 番茄畅听这类通知一个 action 都不带，三个键就全部自己画，指令走 TransportControls。
        val prev = actions.firstOrNull {
            MediaPlayback.classifyActionTitle(it.title?.toString().orEmpty()) == MediaIconButton.PREV
        }
        val indexPlay = kinds.indexOfFirst {
            it == MediaIconButton.PLAY || it == MediaIconButton.PAUSE
        }
        val playAction = if (indexPlay >= 0) actions[indexPlay] else null
        val playKind = if (indexPlay >= 0) kinds[indexPlay] else MediaIconButton.PLAY
        val next = actions.firstOrNull {
            MediaPlayback.classifyActionTitle(it.title?.toString().orEmpty()) == MediaIconButton.NEXT
        }

        addButton(row, context, host, prev, MediaIconButton.PREV, prev?.title?.toString().orEmpty())
        addButton(row, context, host, playAction, playKind, playAction?.title?.toString().orEmpty())
        addButton(row, context, host, next, MediaIconButton.NEXT, next?.title?.toString().orEmpty())
    }

    /**
     * 生成一个控制键。action 为空时（通知没带按钮）只走 Host.transport，
     * 有 action 时先走会话指令，失败再补发一次通知自带的 PendingIntent。
     */
    private fun addButton(
        row: LinearLayout,
        context: Context,
        host: Host,
        action: Notification.Action?,
        kind: Int,
        label: String
    ) {
        val button = MediaIconButton(context, kind).apply {
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(host.dp(BUTTON_DP), host.dp(BUTTON_DP)).apply {
                marginStart = host.dp(6)
            }
            GlassStyle.registerToneBackground(
                this, darkColor = 0x14FFFFFF, lightColor = 0x1F000000, radiusPx = -1f
            )
            setOnTouchListener { _, event ->
                GlassTouchGlow.onTouch(event)
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        IslandTapDiag.noteTouch(
                            context, "音乐键",
                            "DOWN kind=$kind raw=(${event.rawX.toInt()},${event.rawY.toInt()}) " +
                                host.geometryShort()
                        )
                        host.onButtonTouchDown()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        IslandTapDiag.noteTouch(
                            context, "音乐键",
                            "${if (event.actionMasked == MotionEvent.ACTION_UP) "UP" else "CANCEL"} kind=$kind"
                        )
                        host.onButtonTouchUp()
                    }
                }
                false
            }
            setOnClickListener {
                val effective = if (kind == MediaIconButton.PLAY || kind == MediaIconButton.PAUSE) {
                    if (host.isPlaying) MediaIconButton.PAUSE else MediaIconButton.PLAY
                } else kind
                Log.d("DynamicIsland", "media button tapped: $effective ($label)")
                val before = host.playbackSnapshot()
                val ok = host.transport(effective)
                IslandTapDiag.recordEvent(
                    context, "CLICK", "音乐键", "MediaIslandView",
                    "kind=$effective label=$label transport=$ok pkg=${host.currentPkg} " +
                        "state=${before.state} actions=0x${java.lang.Long.toHexString(before.actions)} " +
                        "横屏=${IslandLayout.isLandscape(context)} ${host.geometryShort()} " +
                        "按钮=${host.buttonRectsText()}"
                )
                IslandTapDiag.noteTouch(
                    context, "音乐键",
                    "CLICK kind=$effective transport=$ok pkg=${host.currentPkg} state=${before.state} " +
                        "actions=0x${java.lang.Long.toHexString(before.actions)}"
                )
                // 点过按钮也算点过胶囊：回缩倒计时从零重新计时
                host.scheduleAutoCollapse()
                // 点完 150ms 再读一次真实状态，图标立刻跟着变，不等下一拍
                host.scheduleButtonRefresh()
                if (!ok && action != null) {
                    runCatching { action.actionIntent.send() }.onFailure {
                        Log.d("DynamicIsland", "media action failed: ${it.message}")
                    }
                }
            }
        }
        row.addView(button)
    }
}
