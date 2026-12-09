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

    /** 行窗换了实例就重挂：同一行、同一扇窗才跳过 */
    fun attach(panel: HostRowWindow, row: View, key: String, emit: (String, String) -> Unit) {
        val prev = boundPanel[row]?.get()
        if (prev === panel) return
        boundPanel[row] = java.lang.ref.WeakReference(panel)
        if (prev != null) {
            IslandTapDiag.recordEvent(
                row.context, "TOUCH", "宿主大胶囊", "HostBigGesture",
                "行窗换实例，重挂手势 key=$key 旧窗=${System.identityHashCode(prev)} " +
                    "新窗=${System.identityHashCode(panel)}"
            )
        }

        val ctx = row.context
        val density = ctx.resources.displayMetrics.density
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
        // 主窗用 slop×0.5，和 MediaIslandView 主窗那条一致
        val gesture = BigCapsuleGesture(density, slop * 0.5f, slop * 0.5f)
        var claimed = false
        var paused = false
        /** 接管那一刻手指已经划过的距离：跟手位移要把它扣掉，否则一按下就先跳这一小段 */
        var claimDx = 0f
        var claimDy = 0f

        // 判定挂在整行和它的所有子控件上：以前只挂行，手指落在播放/上一首/绿钮红钮上时
        // 事件被按钮自己吃掉，滑动就「从按钮上起手也划不动」。DOWN 一律放行（点击照旧），
        // 只有越过 slop 才由这里接管，接管后按钮的 click 不会再触发。
        val listener = View.OnTouchListener label@{ _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gesture.down(event)
                    claimed = false
                    paused = false
                    touching = true
                    // 一按下就先让 App 停表：等到越过 slop 才停，广播在路上慢一步，
                    // 到点的那一下可能已经排进队了（21:40:52 拖到 93px 时整组到点）。
                    // 一律重新发一对 DOWN/UP：以前这里看 isPausedByTouch() 跳过，
                    // 一旦上一次手势漏了 UP，这个旧标记会让后面每次手势都不再发 UP，
                    // 整组计时就永久停在「已暂停（按住中）」（11:29 诊断复现）
                    paused = true
                    panel.pauseGroupByTouch()
                    // 返回 false：让这一行原本的点击（打开音乐 / 点消息）照常走，
                    // 只有真的划起来（MOVE 越过 slop）才由我们接管
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    if (!gesture.move(event)) return@label false
                    if (!claimed) {
                        claimed = true
                        if (!panel.isPausedByTouch()) {
                            paused = true
                            panel.pauseGroupByTouch()
                        }
                        row.animate().cancel()
                        claimDx = gesture.dx(event)
                        claimDy = gesture.dy(event)
                        IslandTapDiag.recordEvent(
                            ctx, "TOUCH", "宿主大胶囊", "HostBigGesture",
                            "DOWN key=$key"
                        )
                    }
                    // 门槛判定用原始位移（和 BigCapsuleGesture 同一条），跟手位移扣掉接管前已划过的那段
                    val rawDy = gesture.dy(event)
                    val dx = gesture.dx(event) - claimDx
                    val dy = rawDy - claimDy
                    if (!gesture.horizontal) {
                        // 诊断：竖向拖动的起手/位置回传 App（宿主自己的日志 App 那边看不到）
                        emit(key, "drag_v d=${dx.toInt()},${dy.toInt()}")
                    }
                    if (gesture.horizontal) {
                        // 横滑：只挪手指按住的这一行。以前挪的是整窗内容层，两行以上时
                        // 下面的行会跟着一起平移（20:40 截图：划音乐行，支付宝那行也走了）。
                        // 磨砂区域每帧按行真实位置重下，行飞到哪磨砂贴到哪，不会再留半块方板。
                        row.translationX = dx
                        row.alpha = RowGesture.followAlpha(true, density, dx)
                    } else if (dy < 0f) {
                        // 上滑：只有按住的这一行跟手（松手过门槛就上浮淡出），其余行不动
                        panel.applyRowDrag(row, dy.toInt())
                    } else {
                        // 下划：这一行和它下面的行跟手，松手回弹（0.7 阻尼在 dragRow 里统一加）
                        panel.applyRowDrag(row, dy.toInt())
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    if (!claimed) {
                        // 只是点一下没划起来：DOWN 时停的表要在这里恢复，否则整组永远不到点；
                        // 按下时撑开的窗也要收回去
                        if (paused) {
                            paused = false
                            panel.resumeGroupByTouch()
                        }
                        return@label false
                    }
                    val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    claimed = false
                    claimDx = 0f
                    claimDy = 0f
                    if (paused) {
                        paused = false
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
                        // 左右滑都算「收掉当前这一行」，方向只用于日志；退场是原地淡出，不是右出
                        panel.markGestureExit(row, fadeUp = false)
                        emit(key, if (dx > 0f) "swipe_right" else "swipe_left")
                    } else if (!cancel && upReached) {
                        // 先登记「这行是被上滑划走的」：宿主补位时会按上浮淡出退场，不再右出；
                        // 动画当场就起跑，不等 App 那 24ms 一帧的快照，手感才跟手。
                        panel.markGestureExit(row, fadeUp = true)
                        // 上浮淡出只起这一遍：动画登记在行窗上，快照晚到也会等它跑完再摘窗
                        panel.startRiseExit(dp(ctx, 28f))
                        emit(key, "swipe_up")
                    }
                    // 划走的行由 App 回快照重排；没过的在这里回弹。
                    // 两条都先把本地几何归零，别让宿主停在半路等 App。
                    val root = panel.gestureRoot()
                    val spring = Runnable {
                        root?.animate()?.translationX(0f)?.alpha(1f)?.setDuration(180)?.start()
                        row.animate().translationX(0f).translationY(0f).alpha(1f)
                            .setDuration(180).start()
                    }
                    if (!cancel && (upReached || horizontalReached)) {
                        if (horizontalReached) {
                            // 横滑：原地淡出（和 App 横滑同口径，不做右出位移）
                            row.animate().alpha(0f).setDuration(120).start()
                        }
                        // 上滑已经起跑了 fadeUpRow，这里只把整窗的横滑位移收回来
                        root?.animate()?.alpha(1f)?.translationX(0f)?.setDuration(120)?.start()
                    } else {
                        spring.run()
                    }
                    // 划走的行不弹回（spring=false）：上浮淡出正在跑，弹回会拽回原位再淡一遍
                    val swipedAway = !cancel && (upReached || horizontalReached)
                    panel.releaseRowDrag(row, spring = !swipedAway)
                    true
                }

                else -> false
            }
        }
        bindTree(row, listener)
    }

    /** 整行 + 所有子控件都挂同一份判定（行里只有按钮/文本，没有需要自己滚的控件） */
    private fun bindTree(view: View, listener: View.OnTouchListener) {
        view.setOnTouchListener(listener)
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) bindTree(view.getChildAt(i), listener)
        }
    }

    private fun dp(ctx: android.content.Context, value: Float): Float =
        value * ctx.resources.displayMetrics.density
}
