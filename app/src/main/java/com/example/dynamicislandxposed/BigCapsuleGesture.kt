package com.example.dynamicislandxposed

import android.view.MotionEvent
import kotlin.math.abs

/**
 * 大胶囊统一手势状态机：主窗 [MediaIslandView] 与消息独立窗 [CapsuleRowWindow] 共用同一套判定。
 *
 * 这里只负责「这一轮手势走到哪一步、横还是竖、过没过门槛」，不碰业务
 * （收起哪一行、点哪个应用、暂停计时）——那些由宿主在回调里做。
 *
 * 历史上两条路径各写一份 DOWN/MOVE/UP：上滑门槛 28dp / 44dp、淡出参照 48dp / 110dp、
 * 下划跟手有无都不一致，拆窗才会出现「下划没反应、回弹卡半空」。判定收口到这里后，
 * 阈值 / 方向 / 跟手状态只维护一处，具体落点由宿主的几何后端决定。
 */
internal class BigCapsuleGesture(
    private val density: Float,
    /** 触发跟手的最小位移（px）；主窗用 slop×0.5，独立窗用整 slop */
    private val slopPx: Float,
    /** 纵向进入跟手的门槛；默认沿用 slopPx，避免普通点按的自然漂移被误判成纵向手势 */
    private val verticalSlopPx: Float = slopPx
) {
    var downX = 0f
        private set
    var downY = 0f
        private set
    var moved = false
        private set
    var horizontal = false
        private set
    var vertical = false
        private set
    /** 本轮手势的划走回调是否已触发过（一轮只触发一次） */
    var swipeFired = false
        private set

    fun down(event: MotionEvent) {
        downX = event.rawX
        downY = event.rawY
        moved = false
        horizontal = false
        vertical = false
        swipeFired = false
    }

    /**
     * 喂 MOVE 事件。返回是否已越过 slop 进入跟手态；
     * 进入跟手的那一刻定死横/竖方向，之后不再翻转。
     */
    fun move(event: MotionEvent): Boolean {
        val dx = dx(event)
        val dy = dy(event)
        if (!moved && (abs(dx) > slopPx || abs(dy) > verticalSlopPx)) {
            moved = true
            horizontal = abs(dx) > abs(dy)
            vertical = !horizontal
        }
        return moved
    }

    fun dx(event: MotionEvent): Float = event.rawX - downX

    fun dy(event: MotionEvent): Float = event.rawY - downY

    fun markSwipeFired() {
        swipeFired = true
    }

    /** 上滑是否过收起门槛 */
    fun upReached(event: MotionEvent): Boolean =
        -dy(event) >= CapsuleSwipe.upDismissPx(density)

    /** 横滑是否过划走临界点 */
    fun horizontalReached(event: MotionEvent): Boolean =
        abs(dx(event)) >= CapsuleSwipe.horizontalDismissPx(density)
}
