package com.example.dynamicislandxposed

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.util.WeakHashMap

/**
 * 宿主大胶囊的手势层（SystemUI 进程里那扇窗自己接）。
 *
 * P1 注入把大胶囊整扇窗搬进 SystemUI 画，App 的窗被设成 FLAG_NOT_TOUCHABLE，
 * 于是 [MediaIslandView] 里那套 BigCapsuleGesture 再也收不到 DOWN —— 表现就是
 * 「按钮能点，左右滑 / 上滑全都没反应」。这里在宿主行上重挂同一套判定，
 * 手势本身不碰业务：判定结果通过 [HostBigCapsule] 的 emit 回传给 App，
 * 由 App 的 onHostBigEvent 按原有口径（上滑收行 / 横滑收当前行）落地。
 *
 * 判定口径全部复用 [BigCapsuleGesture] / [CapsuleSwipe] / [RowGesture]，
 * 不在这里另写一份 110dp / 44dp，免得以后又出现「App 能划、宿主不能划」。
 */
internal object HostBigGesture {

    /**
     * 每一行当前挂在哪一扇行窗上。
     *
     * 行 View 是跨局复用的（[HostBigCapsule] 的 rowViews 常驻），而行窗每次收起都会
     * `windows.clear()`、下一局新建 —— 以前这里只记「这行挂过没有」（WeakHashMap<View, Boolean>），
     * 第二次以后就直接 return，监听闭包里攥着的还是上一局那扇**已经 dismiss 的窗**：
     * 按下能停表、drag_v 能回传 App，但宿主窗一动不动 → 上划既不跟手、过门也不淡出、
     * 没过门也不回弹（12-09 "上划大胶囊没有跟手"）。
     * 所以判据必须是「这行挂的是不是当前这扇窗」，换窗就重挂一遍。
     */
    private val boundPanel = WeakHashMap<View, java.lang.ref.WeakReference<HostRowWindow>>()

    /** 此刻是否有手指按在宿主大胶囊的任意一行上（DOWN 置位，UP/CANCEL 清除） */
    @Volatile private var touching = false
    fun isTouching(): Boolean = touching

    /** 当前手势落在哪一扇行窗上：dismiss 时能准确释放那一扇，别让漏掉的 UP 卡住整组计时 */
    @Volatile private var touchingPanel: java.lang.ref.WeakReference<HostRowWindow>? = null
    fun isTouching(panel: HostRowWindow): Boolean =
        touching && (touchingPanel?.get() === panel || touchingPanel?.get() == null)

    /** 每扇行窗自己的手势状态（按下点、接管标记、暂停标记） */
    private class St(val gesture: BigCapsuleGesture) {
        var claimed = false
        var paused = false
        /** 接管那一刻手指已经划过的距离：跟手位移要把它扣掉，否则一按下就先跳这一小段 */
        var claimDx = 0f
        var claimDy = 0f
    }

    private val states = WeakHashMap<HostRowWindow, St>()

    /**
     * 登记一扇行窗的手势。
     *
     * 判定不再挂在行/子控件上，改由 [HostRowWindow.root] 的 dispatchTouchEvent 喂进来：
     * 播放键、封面、标题这些子 View 会把 DOWN 吃掉，挂在它们身上的 listener 一旦漏掉 DOWN，
     * 后面 MOVE 拿的起点就还是上一次手势的，屏上表现就是「划了半天胶囊一动不动，
     * 松手却报出一个几百像素的位移」。窗口根的 dispatch 一定先经过，任何子 View 都截不住。
     */
    fun attach(panel: HostRowWindow, row: View, key: String, emit: (String, String) -> Unit) {
        panel.gestureEmit = emit
        val prev = boundPanel[row]?.get()
        boundPanel[row] = java.lang.ref.WeakReference(panel)
        if (prev != null && prev !== panel) {
            IslandTapDiag.recordEvent(
                row.context, "TOUCH", "宿主大胶囊", "HostBigGesture",
                "行窗换实例，重挂手势 key=$key 旧窗=${System.identityHashCode(prev)} " +
                    "新窗=${System.identityHashCode(panel)}"
            )
        }
    }

    private fun stateOf(panel: HostRowWindow): St {
        states[panel]?.let { return it }
        val ctx = panel.gestureRoot().context
        val density = ctx.resources.displayMetrics.density
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        // 主窗用 slop×0.5，和 MediaIslandView 主窗那条一致
        val st = St(BigCapsuleGesture(density, slop * 0.5f, slop * 0.5f))
        states[panel] = st
        return st
    }

    /**
     * 窗口根的触摸旁路。
     *
     * 返回 true = 这串手势已被拖动接管，根不再往下派发（子按钮的点击随之作废）；
     * 返回 false = 交回原有派发，点击/长按照常走。
     */
    fun dispatch(panel: HostRowWindow, event: MotionEvent): Boolean {
        val row = panel.row ?: return false
        val emit = panel.gestureEmit ?: return false
        val st = stateOf(panel)
        val gesture = st.gesture
        val ctx = row.context
        val key = panel.key
        val density = ctx.resources.displayMetrics.density

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gesture.down(event)
                st.claimed = false
                st.paused = false
                touching = true
                touchingPanel = java.lang.ref.WeakReference(panel)
                // 一按下就先让 App 停表：等到越过 slop 才停，跨进程在路上慢一步，
                // 到点的那一下可能已经排进队了。一律重发一对 DOWN/UP，不看旧标记，
                // 否则上一次漏了 UP 会让整组永久停在「已暂停（按住中）」。
                st.paused = true
                panel.pauseGroupByTouch()
                // 先放行：这一下如果只是点一下（打开音乐 / 点消息），点击照常
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!gesture.move(event)) return false
                if (!st.claimed) {
                    st.claimed = true
                    if (!panel.isPausedByTouch()) {
                        st.paused = true
                        panel.pauseGroupByTouch()
                    }
                    row.animate().cancel()
                    clearPressed(row)
                    st.claimDx = gesture.dx(event)
                    st.claimDy = gesture.dy(event)
                    IslandTapDiag.recordEvent(
                        ctx, "TOUCH", "宿主大胶囊", "HostBigGesture",
                        "接管 key=$key 起点=${st.claimDx.toInt()},${st.claimDy.toInt()}" +
                            " 向=${if (gesture.horizontal) "横" else "竖"}"
                    )
                }
                // 门槛判定用原始位移（和 BigCapsuleGesture 同一条），跟手位移扣掉接管前已划过的那段
                val dx = gesture.dx(event) - st.claimDx
                val dy = gesture.dy(event) - st.claimDy
                // 触摸中不回传 App：跨进程调用 + 写盘日志一秒 60 次会把主线程的位移更新全挡在后面。
                // 过程位移宿主自己够用，App 只需要松手那一条结果（drag_v_up / swipe_*）。
                if (gesture.horizontal) {
                    row.translationX = dx
                    row.alpha = RowGesture.followAlpha(true, density, dx)
                } else {
                    panel.applyRowDrag(row, dy.toInt())
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touchingPanel?.get() === panel || touchingPanel?.get() == null) {
                    touching = false
                    touchingPanel = null
                }
                if (!st.claimed) {
                    // 只是点一下没划起来：DOWN 时停的表要在这里恢复，否则整组永远不到点
                    if (st.paused) {
                        st.paused = false
                        panel.resumeGroupByTouch()
                    }
                    return false
                }
                val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                st.claimed = false
                st.claimDx = 0f
                st.claimDy = 0f
                if (st.paused) {
                    st.paused = false
                    panel.resumeGroupByTouch()
                }
                val dx = gesture.dx(event)
                val dy = gesture.dy(event)
                val upReached = !gesture.horizontal && dy < 0f && gesture.upReached(event)
                if (!gesture.horizontal) {
                    emit(key, "drag_v_up d=${dx.toInt()},${dy.toInt()} 过门=$upReached 取消=$cancel")
                }
                val horizontalReached = gesture.horizontal && gesture.horizontalReached(event)
                IslandTapDiag.recordEvent(
                    ctx, "TOUCH", "宿主大胶囊", "HostBigGesture",
                    "UP key=$key d=${dx.toInt()},${dy.toInt()} " +
                        "向=${if (gesture.horizontal) "横" else "竖"} " +
                        "门=${CapsuleSwipe.horizontalDismissPx(density).toInt()}/" +
                        "${CapsuleSwipe.upDismissPx(density).toInt()}"
                )
                if (!cancel && horizontalReached) {
                    // 左右滑都算「收起当前这一行」，方向只用于日志；退场统一原地淡出，不是右出
                    panel.markGestureExit(row, fadeUp = false)
                    panel.startFadeExit()
                    emit(key, if (dx > 0f) "swipe_right" else "swipe_left")
                } else if (!cancel && upReached) {
                    // 先登记「这行是被上滑划走的」：宿主补位时会按上浮淡出退场，不再右出；
                    // 动画当场起跑，不等 App 那 24ms 一帧的快照，手感才跟手
                    panel.markGestureExit(row, fadeUp = true)
                    panel.startRiseExit(dp(ctx, 28f))
                    emit(key, "swipe_up")
                }
                // 划走的行由 App 回快照重排；没过的在这里回弹。两条都先把本地几何归零
                val root = panel.gestureRoot()
                if (!cancel && (upReached || horizontalReached)) {
                    root.animate().alpha(1f).translationX(0f).setDuration(120).start()
                } else {
                    root.animate().translationX(0f).alpha(1f).setDuration(180).start()
                    row.animate().translationX(0f).translationY(0f).alpha(1f).setDuration(180).start()
                }
                // 划走的行不弹回（spring=false）：上浮淡出正在跑，弹回会拽回原位再淡一遍
                val swipedAway = !cancel && (upReached || horizontalReached)
                panel.releaseRowDrag(row, spring = !swipedAway)
                return true
            }
        }
        return false
    }

    /**
     * 行窗被摘掉时兜底：手指按下后窗口若先被收起/重建，系统不会再补 ACTION_UP/CANCEL，
     * 全局 touching 和这扇窗的 pausedByTouch 就会一直挂着，整组计时永远不再自动回缩。
     * 这里按「松手」释放这一扇并清掉全局手势标记。
     */
    fun onPanelDismissed(panel: HostRowWindow) {
        val st = states.remove(panel)
        val wasPaused = st?.paused == true || panel.isPausedByTouch()
        if (st != null) st.paused = false
        if (touchingPanel?.get() === panel || touchingPanel?.get() == null) {
            touching = false
            touchingPanel = null
        }
        if (wasPaused) {
            runCatching { panel.resumeGroupByTouch() }
        }
    }

    /** 接管后把子按钮的按下态清掉：它们收不到后续 UP/CANCEL，会一直亮着 */
    private fun clearPressed(view: View) {
        view.isPressed = false
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) clearPressed(view.getChildAt(i))
        }
    }

    private fun dp(ctx: android.content.Context, value: Float): Float =
        value * ctx.resources.displayMetrics.density
}
