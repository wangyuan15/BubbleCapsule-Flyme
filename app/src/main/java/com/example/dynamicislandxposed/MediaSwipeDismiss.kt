package com.example.dynamicislandxposed

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * 大胶囊面板的触摸手势与划走收起。
 *
 * 负责 attachSwipeDismiss() 的多指防误判、按槽位命中、整窗/单行跟手、上滑/横滑淡出、
 * 回弹与整组拖动释放；手势依赖的运行状态仍由 MediaIslandView 统一持有。
 */
internal class MediaSwipeDismiss(private val host: MediaIslandView) {

    fun attachSwipeDismiss(container: View, p: WindowManager.LayoutParams) {
        with(host) {
        val density = context.resources.displayMetrics.density
        val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        // 横/竖、是否越过 slop、过没过门槛统一走大胶囊状态机；宿主只保留行归属和业务回调
        // 门槛和其它两处（拆窗行 / 小面板行）保持同一个值：以前主窗用 slop×0.5，
        // 拆出去的行用整 slop，同一组 4 条行「主窗那行轻轻一碰就跟着走、拆出去的要拖更远」。
        val gesture = BigCapsuleGesture(density, touchSlop.toFloat(), touchSlop.toFloat())
        var gestureRow: View? = null
        var gestureDownAt = 0L
        var extraTap = MediaIslandView.EXTRA_NONE
        var dragStartY = 0
        var dragStartX = 0
        var windowFollow = false
        var windowSpringing = false
        var dismissed = false
        // dev-842：多指/换手时不能拿别的手指的坐标判滑动；主指针抬起即作废本轮手势
        var abortedByPointer = false
        var moveLogged = false
        // dev-1007：拖动跟手按 VSYNC 合并，一帧最多提交一次窗口位移/全行玻璃重绘
        val moveCoalescer = VsyncCoalescer()
        var moveEventCount = 0

        container.setOnTouchListener { v, event ->
            // dev-1036 §19.196：只记录指尖位置给玻璃光晕，不改下面任何手势判定
            GlassTouchGlow.onTouch(event)
            // 消息独立窗刚被上滑收掉：同一根手指的剩余事件会被系统重新分发到这里，
            // 变成一个全新的 DOWN。不吞掉就会「顺手把音乐岛也上滑带走」。
            if (swallowGesture) {
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    swallowGesture = false
                }
                return@setOnTouchListener true
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                SystemClock.uptimeMillis() - splitSwipeGuardAt < MediaIslandView.SPLIT_SWIPE_GUARD_MS
            ) {
                swallowGesture = true
                IslandTapDiag.recordEvent(
                    context, "GUARD", "大胶囊面板", "MediaIslandView",
                    "拆窗滑走后的幽灵手势已吞掉 ${SystemClock.uptimeMillis() - splitSwipeGuardAt}ms"
                )
                return@setOnTouchListener true
            }
            val swipeEnabled = lastSnapshot.mediaSwipe
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (hitsButton(event.rawX, event.rawY)) {
                        tapOnMessage = false
                        return@setOnTouchListener false
                    }
                    // 通话行的接听/挂断圆钮让给按钮自己点
                    if (callShowing && callRow?.hasButtonAt(event.rawX, event.rawY) == true) {
                        tapOnMessage = false
                        return@setOnTouchListener false
                    }
                    // 命中按槽位算：不信行自己的 top/bottom（整窗改高那几帧它们是旧值）
                    val (hitRow, hitTap) = resolveRowAt(event.rawY)
                    extraTap = hitTap
                    // 离所有行都远（比如按在整窗上方那条留白）：仍然归音乐行，
                    // 这样整窗拖拽/上滑的手感不会被"按空"打断；但不动任何附加行的业务
                    gestureRow = hitRow
                        ?: musicBlock?.takeIf { it.visibility == View.VISIBLE }
                    tapOnMessage = hitRow != null && hitRow === messageRow && messageShowing
                    if (hitRow == null && event.rawY > 0f) {
                        // 落点离所有行都远：等会儿窗口拖拽接手，先把这条记下来
                        IslandTapDiag.recordEvent(
                            context, "HIT", "大胶囊面板", "MediaIslandView",
                            "落点不在任何行 y=${event.rawY.toInt()} 行数=${panelRows().size}"
                        )
                    }
                    val row = gestureRow
                    if (row == null || row.visibility != View.VISIBLE) {
                        gestureRow = null
                        extraTap = MediaIslandView.EXTRA_NONE
                        return@setOnTouchListener false
                    }
                    // 展开动画没跑完就上手：直接落到最终尺寸，别让手势和缩放打架
                    if (enterAnimator?.isRunning == true) {
                        IslandTapDiag.recordEvent(
                            context, "ENTRY", "大胶囊", "MediaIslandView",
                            "入场被手指打断 x=${p.x} 目标=${layoutX(lastSnapshot.xDp)}"
                        )
                    }
                    enterAnimator?.cancel()
                    enterContentView?.alpha = 1f
                    v.scaleX = 1f
                    v.scaleY = 1f
                    v.alpha = 1f
                    row.animate().cancel()
                    row.alpha = 1f
                    row.translationX = 0f
                    row.translationY = 0f
                    gesture.down(event)
                    abortedByPointer = false
                    moveLogged = false
                    moveCoalescer.cancel()
                    moveCoalescer.resetStats()
                    moveEventCount = 0
                    gestureDownAt = SystemClock.uptimeMillis()
                    gestureActive = true
                    dragStartY = p.y
                    dragStartX = p.x
                    windowFollow = rowOwnsWindow(row)
                    windowSpringing = false
                    dismissed = false
                    // 按住任意胶囊都让整组暂停：消息胶囊也不能先收
                    capsuleTouchDown()
                    DockBus.panelGroupDrag?.invoke(0)
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "大胶囊面板", "MediaIslandView",
                        "DOWN row=${gestureRow?.javaClass?.simpleName} msg=$tapOnMessage winFollow=$windowFollow"
                    )
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abortedByPointer) return@setOnTouchListener true
                    val row = gestureRow ?: return@setOnTouchListener true
                    val dx = gesture.dx(event)
                    val dy = gesture.dy(event)
                    if (gesture.move(event)) {
                        animator?.cancel()
                        if (!moveLogged) {
                            moveLogged = true
                            IslandTapDiag.recordEvent(
                                context, "TOUCH", "大胶囊面板", "MediaIslandView",
                                "MOVE起手 raw=(${event.rawX.toInt()},${event.rawY.toInt()}) " +
                                    "dx=${dx.toInt()} dy=${dy.toInt()} 指=${event.pointerCount} " +
                                    "t=${SystemClock.uptimeMillis() - gestureDownAt}ms"
                            )
                        }
                    } else {
                        return@setOnTouchListener true
                    }
                    moveEventCount++
                    if (gesture.horizontal) {
                        // 横向：独占窗体时连窗一起跟手（背景板不会留在原地）；否则只平移行内容。
                        // 淡出口径和小面板一致（160dp 参照、最多淡 0.5）。
                        if (windowFollow) {
                            val targetX = (dragStartX + dx).toInt()
                            val targetA = (windowBaseAlpha * RowGesture.followAlpha(true, density, dx))
                                .coerceIn(0f, 1f)
                            moveCoalescer.schedule {
                                if (p.x == targetX && p.alpha == targetA) return@schedule
                                p.x = targetX
                                root?.translationX = 0f
                                // 跟手淡出压在窗口这一层（和拆窗行、小面板同一份 RowGesture）：
                                // 以前只写 root.alpha，壳和磨砂纹丝不动，看着就是「没淡出」。
                                p.alpha = targetA
                                runCatching { relayout(v, p) }
                            }
                        } else {
                            row.translationX = dx
                            row.alpha = CapsuleSwipe.horizontalAlpha(density, dx)
                        }
                    } else if (gesture.vertical) {
                        if (dy < 0f) {
                            // 上滑：独占窗体时连窗一起上浮；否则只让被按住的那一行自己跟手，
                            // 窗口不动，另一行完全不受影响。动画口径同小面板的 fadePanelUp。
                            val upDy = CapsuleSwipe.upOffset(dy)
                            if (windowFollow) {
                                // dev-883：上划位移套 0.7 阻尼，和下划同速，避免每帧大幅位移时折射发卡
                                val targetY = (dragStartY + upDy).toInt()
                                val targetA = windowBaseAlpha
                                moveCoalescer.schedule {
                                    if (p.y == targetY && p.alpha == targetA) return@schedule
                                    p.y = targetY
                                    root?.translationY = 0f
                                    // dev-884：上拽不压窗口 alpha。系统窗级模糊在 Flyme 上不跟着窗口 alpha
                                    // 淡出，压 alpha 会让内容/折射先淡没、只剩一层磨砂，看起来就是折射掉帧消失；
                                    // 保持窗全亮，玻璃折射一直显示，松手过门槛再整窗摘掉。
                                    p.alpha = targetA
                                    // 上滑音乐岛时消息独立窗原地不动，不被一起带上浮
                                    runCatching { relayout(v, p, followSplit = false) }
                                }
                            } else {
                                if (p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                    DockBus.panelGroupRelease?.invoke()
                                } else if (DockBus.panelGroupDrag != null) {
                                    // 只是把面板的基础位置记下来（偏移 0），松手时按新目标收尾
                                    DockBus.panelGroupDrag?.invoke(0)
                                }
                                moveCoalescer.schedule {
                                    if (row.translationY == upDy && row.alpha == 1f) return@schedule
                                    row.translationY = upDy
                                    row.alpha = 1f
                                    // 共窗行上划：行在窗内平移不会自动重画窗背景玻璃，必须主动重采样，
                                    // 否则折射停在原地，跟手一卡一卡的
                                    invalidateRowGlass()
                                }
                            }
                        } else {
                            // 下划：拖整扇窗口（和小面板同一套），0.7 阻尼；
                            // 同时把偏移同步给在屏的小面板，大小胶囊一起下移。
                            val targetY = (dragStartY + CapsuleSwipe.downOffset(dy)).toInt()
                            moveCoalescer.schedule {
                                if (p.y != targetY) {
                                    p.y = targetY
                                    runCatching { relayout(v, p) }
                                }
                                DockBus.panelGroupDrag?.invoke(targetY - dragStartY)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "大胶囊面板", "MediaIslandView",
                        "POINTER_DOWN 多指=${event.pointerCount} 主id=${gesture.pointerId}（忽略）"
                    )
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upId = event.getPointerId(event.actionIndex)
                    if (upId == gesture.pointerId) {
                        // dev-842：按下那根手指先抬起 → 这一轮手势作废。
                        // 以前 pointer 0 变成剩下那根手指，dx/dy 跳几百像素被当成上滑→收起。
                        abortedByPointer = true
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", "大胶囊面板", "MediaIslandView",
                            "POINTER_UP 主指针抬起→手势作废 剩${event.pointerCount - 1}指 " +
                                "moved=${gesture.moved} d=${gesture.dx(event).toInt()},${gesture.dy(event).toInt()}"
                        )
                        moveCoalescer.flush()
                        capsuleTouchUp()
                        val row = gestureRow
                        if (gesture.moved && row != null) {
                            if (windowFollow && !(isSplitRow(row))) {
                                springWindowFollowBack(p, v, dragStartX, dragStartY, horizontal = gesture.horizontal)
                                windowSpringing = true
                            } else if (gesture.horizontal) {
                                springRowBackX(row)
                            } else if (gesture.vertical) {
                                springRowBack(row)
                            }
                        }
                        if (windowFollow && !dismissed && !windowSpringing &&
                            row?.visibility == View.VISIBLE
                        ) {
                            resetWindowFollow(root, p, dragStartX, dragStartY)
                        }
                        DockBus.panelGroupRelease?.invoke()
                        gestureRow = null
                        tapOnMessage = false
                        extraTap = MediaIslandView.EXTRA_NONE
                        gestureActive = false
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", "大胶囊面板", "MediaIslandView",
                            "POINTER_UP 副指抬起 id=$upId（忽略）"
                        )
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (abortedByPointer) {
                        // 主指针那一下已经作废并收过尾：剩下的 UP 只清标记，不判 TAP 也不判 SWIPE
                        abortedByPointer = false
                        gestureActive = false
                        moveCoalescer.cancel()
                        return@setOnTouchListener true
                    }
                    // 手离开：先把最后一帧跟手位置提交，再走回弹/划走判定和日志
                    moveCoalescer.flush()
                    if (moveEventCount > 0) {
                        IslandTapDiag.recordEvent(
                            context, "PERF", "大胶囊拖动", "MediaIslandView",
                            "触点=$moveEventCount 提交帧=${moveCoalescer.appliedCount} " +
                                "最大帧隔=${moveCoalescer.maxIntervalMs}ms " +
                                "耗时=${SystemClock.uptimeMillis() - gestureDownAt}ms"
                        )
                    }
                    // 手离开：不管有没有进入滑动态、窗口还在不在，都要解除整组暂停并重数；
                    // 之前滑走分支漏了这一步，paused 会一直留在 true，之后音乐岛再也不自动收
                    capsuleTouchUp()
                    // 字段尽量短：这条日志太长会被系统按宽度截断，dx/dy 正好落在被截的位置上
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "大胶囊面板", "MediaIslandView",
                        "UP ${gestureRow?.javaClass?.simpleName} mv=${if (gesture.moved) 1 else 0} " +
                            "d=${gesture.dx(event).toInt()},${gesture.dy(event).toInt()} " +
                            "门=${CapsuleSwipe.horizontalDismissPx(density).toInt()}/" +
                            "${CapsuleSwipe.upDismissPx(density).toInt()} " +
                            "向=${if (gesture.horizontal) "横" else if (gesture.vertical) "竖" else "无"} " +
                            "t=${SystemClock.uptimeMillis() - gestureDownAt}ms" +
                            if (event.pointerCount > 1) " 指=${event.pointerCount}" else ""
                    )
                    val row = gestureRow
                    val onMessage = tapOnMessage
                    val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    if (gesture.moved) {
                        val dx = gesture.dx(event)
                        val dy = gesture.dy(event)
                        if (!swipeEnabled || row == null) {
                            springRowBack(row)
                            springWindowBack(p, v, dragStartY)
                        } else if (gesture.horizontal && extraTap != MediaIslandView.EXTRA_NONE) {
                            // 下载行 / 通话行：过 96dp 后**原地淡出**（不做右出位移），
                            // 且只收行 —— 不挂断、不取消下载（用户口径 12-07）。
                            if (gesture.horizontalReached(event)) {
                                dismissed = true
                                // **必须当场把行类型抓成常量**：动画要跑 230ms，跑完才改业务，
                                // 而下面几行就把 extraTap 清成 NONE 了。以前这个 lambda 读的是可变变量，
                                // 到点看见 NONE 就落进 else —— 于是「横滑通话」变成「取消下载」。
                                val tapNow = extraTap
                                fadeRowOutInPlace(row) {
                                    when (tapNow) {
                                        MediaIslandView.EXTRA_CALL -> hideCall("横滑收起")
                                        MediaIslandView.EXTRA_NAV -> hideNav("横滑收起")
                                        MediaIslandView.EXTRA_DOWNLOAD -> hideDownload("横滑收起", keep = true)
                                        else -> IslandTapDiag.recordEvent(
                                            context, "SWIPE", "大胶囊面板", "MediaIslandView",
                                            "横滑淡出但没有行类型，未改任何业务"
                                        )
                                    }
                                }
                            } else {
                                // 没到临界点：横向回弹。窗跟过手就整窗平滑回去，
                                // 只动行会让窗停在半路（行在窗内归零、窗还在偏移位）
                                if (windowFollow && !(isSplitRow(row))) {
                                    springWindowFollowBack(p, v, dragStartX, dragStartY)
                                    windowSpringing = true
                                } else {
                                    springRowBackX(row)
                                }
                            }
                            extraTap = MediaIslandView.EXTRA_NONE
                        } else if (gesture.horizontal) {
                            if (gesture.horizontalReached(event)) {
                                if (!(onMessage && messageShowing)) {
                                    // 音乐行横滑 = 暂停并只收音乐行；先改状态再让它飞出去，
                                    // 免得动画期间行内容被下一次会话刷新成新歌
                                    markPausedAway("音乐行主窗横滑")
                                }
                                // 原地淡出（用户口径 12-07：手势一律淡出，不接右出）
                                dismissed = true
                                fadeRowOutInPlace(row) {
                                    if (onMessage && messageShowing) {
                                        // 消息行横滑 = 只删当前这条；音乐行原地保留并重新计时
                                        hideMessage("横滑")
                                    } else if (messageShowing) {
                                        hideMusicOnly("横滑", manual = true)
                                    } else {
                                        collapse()
                                    }
                                }
                            } else {
                                // 没到临界点：横向回弹（跟过手的整窗回，别把窗留在半路）
                                if (windowFollow && !(isSplitRow(row))) {
                                    springWindowFollowBack(p, v, dragStartX, dragStartY)
                                    windowSpringing = true
                                } else {
                                    springRowBackX(row)
                                }
                            }
                        } else if (dy < 0f && extraTap == MediaIslandView.EXTRA_DOWNLOAD) {
                            // 下载行上滑：过阈值上浮淡出收起，没过阈值平滑回位；
                            // 动画口径和音乐/消息行的上滑完全一致（fadeUpRow + 统一门槛）
                            if (!cancel && gesture.upReached(event)) {
                                if (p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                }
                                rowFlyAnimator?.cancel()
                                dismissed = true
                                leavingRows.add(row)
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat()
                                ) {
                                    rowFlyAnimator = null
                                    leavingRows.remove(row)
                                    // 上浮淡出已经把这一行（独占时整扇窗）带到 0：
                                    // 接下来 hide() 只负责摘窗，别再补一次整窗右出
                                    exitAnimatedBeforeHide = true
                                    hideDownload("上滑收起", keep = true)
                                }
                                rowFlyAnimator?.start()
                            } else {
                                springRowBack(row)
                            }
                        } else if (dy < 0f && extraTap != MediaIslandView.EXTRA_NONE) {
                            // 通话行上滑 = 收起整块胶囊，但**绝不挂断**（挂断只有红钮和横滑）。
                            // 以前这里一律回弹：用户上滑了 287px、早就过了 121px 门槛，屏幕纹丝不动，
                            // 就是「电话胶囊上划无法收起」。导航行没有这个诉求，仍然只回弹。
                            if (extraTap == MediaIslandView.EXTRA_CALL && !cancel && gesture.upReached(event)) {
                                if (!windowFollow && p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                }
                                dismissed = true
                                IslandTapDiag.recordEvent(
                                    context, "SWIPE", "通话行", "MediaIslandView",
                                    "上滑收起通话行（不挂断）dy=${dy.toInt()}"
                                )
                                rowFlyAnimator?.cancel()
                                leavingRows.add(row)
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat()
                                ) {
                                    rowFlyAnimator = null
                                    leavingRows.remove(row)
                                    exitAnimatedBeforeHide = true
                                    hideCall("上滑收起")
                                }
                                rowFlyAnimator?.start()
                            } else {
                                springRowBack(row)
                            }
                        } else if (dy < 0f) {
                            // 上滑：两行各自划走。动画同小面板 fadePanelUp（再上浮 28dp + 淡出），
                            // 但没有回弹——过阈值就走，不过阈值直接归位。
                            if (!cancel && gesture.upReached(event)) {
                                // 窗正跟着手指上移时**绝对不能拉回起点**：
                                // 手指把窗推上去、松手瞬间瞬移回原位、再重新上浮一遍，
                                // 观感就是「二次上划」。跟手时就从当前位置接着上浮。
                                if (!windowFollow && p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                }
                                // dev-884：上拽跟手期间不再压窗口 alpha；过门槛后的上浮淡出也只淡行内容，
                                // 不把整窗连玻璃/折射一起淡掉（Flyme 的窗级模糊会残留在原位变成一层磨砂）。
                                val fromA = 1f
                                rowFlyAnimator?.cancel()
                                dismissed = true
                                leavingRows.add(row)
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat(), fromAlpha = fromA, sync = null
                                ) {
                                    rowFlyAnimator = null
                                    leavingRows.remove(row)
                                    exitAnimatedBeforeHide = true
                                    if (onMessage && messageShowing) {
                                        hideMessage("上滑")
                                    } else if (messageShowing) {
                                        hideMusicOnly("上滑", manual = true)
                                    } else {
                                        // 这一行就是整窗：上浮淡出已经把内容带没了，
                                        // 窗 alpha 先归零，collapse 里就不会再整窗淡第二遍
                                        params?.let { it.alpha = 0f }
                                        collapse()
                                    }
                                }
                                rowFlyAnimator?.start()
                            } else {
                                // 没过阈值：和面板 springPanelBack 同一条 140ms 平滑归位。
                                // 窗跟过手就整窗回（只动行会让窗停在半空，看着像卡住）
                                if (windowFollow && !(isSplitRow(row))) {
                                    springWindowFollowBack(p, v, dragStartX, dragStartY, horizontal = false)
                                    windowSpringing = true
                                } else {
                                    springRowBack(row)
                                }
                            }
                        } else {
                            // 下划：整窗跟手过，松手必须回弹到拖拽起点。
                            // 之前这段被上滑分支吞掉了，p.y 停在手指离开的位置不动。
                            springWindowBack(p, v, dragStartY)
                        }
                        // 独占窗体且没划走：手势挪过的窗体几何落回起点（划走的交给离场回调撤窗）。
                        // 已经在走整窗回弹时不要重复硬落位，否则会和回弹动画打架、停在半路
                        if (windowFollow && !dismissed && !windowSpringing &&
                            row?.visibility == View.VISIBLE
                        ) {
                            resetWindowFollow(root, p, dragStartX, dragStartY)
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        when (extraTap) {
                            MediaIslandView.EXTRA_NAV -> navOpenAction?.invoke()
                            MediaIslandView.EXTRA_CALL -> callOpenAction?.invoke()
                            MediaIslandView.EXTRA_DOWNLOAD -> downloadOpenAction?.invoke()
                        }
                        extraTap = MediaIslandView.EXTRA_NONE
                        v.performClick()
                    }
                    // 每个手势结束都释放整组拖动：清掉 groupDragActive 并让面板按
                    // 最新让位高度收尾（划走一行后高度变了，不能停在旧位置）
                    DockBus.panelGroupRelease?.invoke()
                    gestureRow = null
                    tapOnMessage = false
                    if (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_CANCEL
                    ) {
                        gestureActive = false
                        // 按住期间实况来了/走了：松手后补一次落位
                        if (pendingReflow) reflowForLiveReserve()
                    }
                    true
                }
                else -> false
            }
        }
        }
    }
}
