package com.example.dynamicislandxposed

import android.os.SystemClock
import android.view.View

/**
 * 音乐大胶囊整块/仅音乐行的收起收口。
 *
 * 负责 hideInternal() 的退场判定、业务状态清空、拆窗撤除、分组右出/整窗右出与兜底摘窗；
 * 状态仍由 MediaIslandView 统一持有，本类通过共享宿主访问，不新增第二份状态。
 */
internal class MediaHideController(private val host: MediaIslandView) {

    fun hideInternal(keepMessage: Boolean, playbackStopped: Boolean) {
        with(host) {
        // 已经在右出的 230ms 里：状态早清完了，别再来一遍（否则会重复起一段退出动画）
        // 但如果窗已经不在了（被别的路径摘掉、进程里状态残留），这个标记必须当场作废，
        // 否则后面每一条 hide() 都会被挡掉 —— 表现就是"点花不弹、也收不掉"。
        if (exiting) {
            if (root == null) exiting = false else return
        }
        // dev-1299：面板下拉/实况展开触发的强制右出，绕开通话常驻保护
        val forceInterrupt = forceExitForInterrupt
        forceExitForInterrupt = false
        // 通话胶囊不自动收：只要通话还在屏上、又不是「显式结束」这条路来的，
        // 任何自动收起（计时到点 / 宿主兜底 / 整组中继 / 上游 hide）都在这里挡掉。
        if (callShowing && !callEndRequested && !forceInterrupt) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "大胶囊面板", "MediaIslandView",
                "通话常驻，忽略本次自动收起 keepMessage=$keepMessage " +
                    "消息=$messageShowing 音乐=${musicRowVisible()}"
            )
            return
        }
        IslandTapDiag.recordEvent(
            context, "HIDE", "大胶囊面板", "MediaIslandView",
            "原因=hide keepMessage=$keepMessage 消息=$messageShowing 音乐=${musicRowVisible()}"
        )
        // 手势划走后的这一次收起：整窗原地淡出，不做 230ms 右出（用户口径 12-07）
        val gestureExit = gestureCloseAt > 0L &&
            SystemClock.uptimeMillis() - gestureCloseAt <= 700L
        // 手势收起不收小胶囊（口径 12-09：上划只收本行，小胶囊不联动）。
        // 记在局部，teardown 里要用；不能只判 gestureExit，因为它下面会被清零。
        val closeFromGesture = gestureExit
        // 这次退场的起点：退场是 230ms 动画，期间用户点了花会把小面板开出来，
        // 那一块不能被这一次「大面板收起」顺手带走（电话刚挂断时最容易撞上）
        val hideStartedAt = SystemClock.uptimeMillis()
        if (gestureExit) {
            gestureCloseAt = 0L
            IslandTapDiag.recordEvent(
                context, "HIDE", "大胶囊", "MediaIslandView",
                "手势收起→原地淡出（不右出）"
            )
        }
        // 音乐停了但消息还在：保留大胶囊面板，只撤音乐行
        if (messageShowing && keepMessage) {
            hideMusicOnly()
            return
        }
        // keepMessage 且还有消息时只是收音乐行，不算整块关闭；其余都是整块关闭
        if (!(messageShowing && keepMessage)) {
            closing = true
            // 明确收窗：宿主那扇窗立刻开始右出，不要等镜像那 220ms 空窗观察期
            //（07:23:05.891 点开播放器后宿主还多停了近 200ms，花和大胶囊同屏了一下）
            if (mirrorMode) HostBigMirror.hideNow(context, fade = gestureExit)
        }
        DockBus.holdPanelYield = false
        DockBus.bigCapsuleEntering = false
        EntryQueue.stop()
        DockBus.deferEnter = false
        clearPendingEnter()
        dropPendingSplitEnters()
        cancelMessageTimer()
        CapsuleCountdown.hideMusic()
        CapsuleCountdown.hideMessage(this)
        // 下载行不占小胶囊，但也不能收一次就没了：先把内容存下来，等下次展开原样挂回去
        if (downloadShowing && downloadContent != null) {
            downloadSuppressed = true
            IslandTapDiag.recordEvent(
                context, "HIDE", "下载行", "MediaIslandView",
                "随面板收起，内容留存，等展开时挂回"
            )
        }
        // 面板整块收掉时也要把下载行从整组计时里摘掉：否则下载 action 还挂在
        // CapsuleCountdown 里，5 秒后会对已经关掉的面板回调一次，下一块面板也可能被它误收。
        CapsuleCountdown.hideDownload(this)
        // 附加行一起清：通话/下载不参与小胶囊，窗口撤掉就都收干净
        callShowing = false
        downloadShowing = false
        callKey = null
        downloadKey = null
        callStartedAt = 0L
        stopCallTick()
        DockBus.callExpanded = false
        DockBus.downloadExpanded = false
        // 先拷一份再 cancel：cancel 会同步触发 onEnd，而 onEnd 里可能又往这几张表里写
        //（补一行、撤一行都会），直接遍历 values 就是 ConcurrentModificationException ——
        // 12-06 18:30 那次崩溃（main / HashMap$ValueIterator.nextNode）就是这么来的。
        extraInAnimators.values.toList().forEach { runCatching { it.cancel() } }
        extraInAnimators.clear()
        extraOutAnimators.values.toList().forEach { runCatching { it.cancel() } }
        extraOutAnimators.clear()
        reflowAnimators.values.toList().forEach { runCatching { it.cancel() } }
        reflowAnimators.clear()
        heightAnimator?.cancel()
        heightAnimator = null
        // 拆出去的各扇独立窗必须先撤：整块面板收掉时它们不属于主窗，hide 里以前从不碰它，
        // 结果窗留在屏上变成一枚不再更新的空壳胶囊（就是「收完留一个空位」）。
        // 全拆窗模式下不在这里硬摘：主窗是 0 高锚点，没有壳可飞，四颗胶囊要靠自己的
        // 右出动画依次飞走（见下面的 groupExitSlots），这里只把清单摘出来。
        val groupExitSlots = if (splitAllNow()) {
            splitSlots.filter { it.win != null }
        } else {
            splitSlots.forEach { slot ->
                if (slot.win != null) {
                    IslandTapDiag.recordEvent(
                        context, "HIDE", slot.label, "MediaIslandView",
                        "随大胶囊面板整块撤窗，不留空壳"
                    )
                    detachSlot(slot, returnToStack = false)
                }
            }
            emptyList()
        }
        navShowing = false
        navKey = null
        resetRow(navRow)
        navRow?.visibility = View.GONE
        resetRow(callRow)
        resetRow(downloadRow)
        callRow?.visibility = View.GONE
        downloadRow?.visibility = View.GONE
        messageShowing = false
        tapOnMessage = false
        messageTap = null
        messageRow?.visibility = View.GONE
        DockBus.mediaMessageExpanded = false
        // 控制器还绑着时先记一次「是否真在播」：展开/收起都算有音乐，暂停才算没有。
        // 但横滑暂停是异步的，刚划走时 sessionStatePlaying() 可能还是 true；此时不能再把
        // musicLive 写成 true，否则花会被这声“假在播”留在屏上（20:52:19.288 那类闪花）。
        // 暂停回调直接收行时同样以已知停止态为准，不等控制器播放态刷新。
        DockBus.musicLive =
            !playbackStopped && !pausedAwayGate.isAway && sessionStatePlaying()
        // 收起时记住此刻的播放态，下一次要靠它识别「暂停 → 播放」的跃迁
        lastPlayingSeen = DockBus.musicLive
        stopTick()
        cancelAutoCollapse()
        DockBus.mediaExpanded = false
        DockBus.bigPanelHeightDp = 0
        DockBus.bigPanelBottomPx = 0
        // 播放器一旦离开花朵（收起后展开、播放结束、通知被撤），花就不能再以「音乐停靠」为由赖着
        DockBus.mediaDocked = false
        animator?.cancel()
        MediaControllerConnections.unregister(controller, callback)
        callback = null
        controller = null
        val view = root ?: return
        // 退场统一"右出"：以前这里直接 detachWindow，屏上就是「啪一下没了」。
        // 现在整窗（含玻璃背景）从当前 x 滑到屏右外，EXIT_MS=230ms，到位再摘窗。
        // 退出期间 `exiting=true`：hasWindow()/isShowing() 一律按"已经不在"回答，
        // 外面（落花、小面板让位）不用等这 230ms 也不会抢窗。
        val exitParams = params
        fun teardown() {
            RowWindowRegistry.unregister(this)
            publishCarrierHidden()
            // 宿主那扇窗也要同步收：这里不 poke 的话，App 窗已经摘了、宿主还停在屏上
            if (mirrorMode) HostBigMirror.poke(context)
            mirrorMode = false
            // 一局结束就把武装态清干净：下一局必须重新 bind 到当前实例并重新计时，
            // 不能沿用上一局的 mirrorArmed / armedAt 把新窗的宿主首帧挡住。
            mirrorArmed = false
            mirrorArmedAt = 0L
            mirrorWaitLogAt = 0L
            mirrorWaitLogSig = ""
            val view = root ?: return
            detachWindow(view)
            root = null
            row = null
            params = null
            artView = null
            titleScroll = null
            subScroll = null
            buttonRow = null
            progressBar = null
            artBinder.reset()
            // 封面不清：收起成花之后，胶囊态左边那一格就是这张图（NowArt 是花的唯一来源）。
            // 以前在这里 clear，结果「一收起封面就没了」，只剩渐变占位。
            // 真正该清的是「没有播放器了」——那由通知监听器在 playing == null 时清，
            // 换歌则由 applyArt 直接覆盖；放久了还有 NowArt.stale(120s) 兜底。
            messageRow = null
            messageIcon = null
            messageTitle = null
            messageSub = null
            messageCount = null
            stack = null
            musicBlock = null
            callRow = null
            downloadRow = null
            navRow = null
            docked = false
            // 窗口已经撤掉，正好补一张「不带自己」的背景：下次弹胶囊用的是干净快照，
            // 不会把上一次的胶囊残影糊进磨砂里
            GlassStyle.nativeBlur = false
            // 记一次「刚收起」：轮询那条补显示音乐岛要知道，别刚缩成花就又弹回来
            DockBus.noteCapsuleHidden("")   // 冷却按「任意来源」算，不区分包名
            // 落花收口（dev-217）：窗口一摘掉就在这儿把花落回去。
            // 以前只有 collapse() 的 tail 里落花，自动回缩走那条、手动上滑不走 ——
            // 上滑收起会空 1~2.5 秒（`HIDE 消息行 原因=上滑` 之后要等看门狗才见花）。
            // 现在五条收起路径（回缩 / 上滑 / 横滑 / 跳转 / 通知被撤）都经过这里。
            runCatching {
                if (!IslandPrefs.hostInjected(context)) {
                    val n = IslandInbox.size
                    if (n > 0 || DockBus.mediaDocked || DockBus.musicLive) {
                        DockBus.dock(context, IslandPrefs.load(context).dockDp, n, useSystemWindow = false)
                    }
                }
            }
            // 统一生命周期：先收小面板，再通知大胶囊让位重排。
            // 反过来的话 `onMediaLayoutChanged` 会先按 0 高把宿主小面板挪到 y=247，
            // 两毫秒后才 hide，屏上会多一次「先跳上去再消失」。
            val panelOpenedAfter = DockBus.lastPanelOpenAt > hideStartedAt
            if (!keepMessage && !closeFromGesture && !panelOpenedAfter) {
                runCatching { DockBus.onBigPanelClosed?.invoke() }
            } else if (!keepMessage) {
                // 手势划没 / 退场途中刚点花开的面板：小胶囊留着，别联动收，只把位置重新贴一遍
                IslandTapDiag.recordEvent(
                    context, "SKIP", "小胶囊面板", "CapsuleLifecycle",
                    if (closeFromGesture) "手势收起，小胶囊保留（不调 onBigPanelClosed）"
                    else "退场途中新开了面板（距退场 ${SystemClock.uptimeMillis() - hideStartedAt}ms），不联动收"
                )
            }
            // 必须等 root/字段都清完再通知：否则小面板判高度会以为大胶囊还在，反而多让 58dp
            DockBus.onMediaLayoutChanged?.invoke()
        }
        val preAnimated = exitAnimatedBeforeHide
        exitAnimatedBeforeHide = false
        // 已经被上滑淡到看不见了：别再来 230ms 的"空壳右滑"，直接摘窗
        val invisible = exitParams != null && exitParams.alpha <= 0.02f && view.alpha <= 0.02f
        val safeTeardown = {
            runCatching { teardown() }.onFailure { e ->
                IslandTapDiag.recordEvent(
                    context, "CRASH", "大胶囊", "MediaIslandView",
                    "摘窗抛异常 ${e.javaClass.simpleName}: ${e.message?.take(60)}"
                )
            }
        }
        // 全拆窗：主窗只剩 0 高锚点，没有壳可以飞。退场交给每颗胶囊自己的右出，
        // 按槽位顺序错开 60ms —— 一组胶囊依次飞出屏右，而不是同时「啪」一下没了。
        if (splitAllNow() && groupExitSlots.isNotEmpty() && !preAnimated && !invisible &&
            CapsuleAnimator.ENABLED
        ) {
            exiting = true
            // 退场顺序和入场一致：大胶囊从上至下依次收（0/60/120/180），
            // 顶上的先飞走，下面的补位后再走。用户口径 12-07：不要自下而上反着收。
            val ordered = groupExitSlots.sortedBy { slot ->
                splitOrder.indexOf(slot.row).let { if (it >= 0) it else Int.MAX_VALUE }
            }
            val exitWins = ordered.mapNotNull { it.win }
            val myExitSeq = exitSeq
            var left = ordered.size
            val finishOne: () -> Unit = {
                left--
                if (left <= 0) {
                    exiting = false
                    if (myExitSeq == exitSeq) {
                        safeTeardown()
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "HIDE", "大胶囊面板", "MediaIslandView",
                            "旧分组右出已结束，窗口已被新一局接管，不摘新窗"
                        )
                    }
                }
            }
            ordered.forEachIndexed { i, slot ->
                val win = slot.win
                slot.win = null
                if (win == null) {
                    finishOne()
                } else if (win.alphaNow() <= 0.01f) {
                    // 这一行是自己上滑/横滑走的，动画已经把它淡到 0：再跑一遍 230ms 右出
                    // 是纯空转（0→0），屏上表现为「没了之后还要等 230ms 花才重排」。
                    IslandTapDiag.recordEvent(
                        context, "HIDE", slot.label, "MediaIslandView",
                        "分组右出跳过（已被单行动画淡到 0）"
                    )
                    runCatching { win.dismiss() }
                    finishOne()
                } else {
                    val delay = i * CapsuleSwipe.EXIT_STEP_MS
                    IslandTapDiag.recordEvent(
                        context, "HIDE", slot.label, "MediaIslandView",
                        "分组右出 第${i}颗 延迟=${delay}ms 时长=${CapsuleSwipe.EXIT_MS}ms"
                    )
                    win.exitRight(onEnd = {
                        runCatching { win.dismiss() }
                        finishOne()
                    }, delayMs = delay)
                }
            }
            // 动画没回调也不能把窗永远留在屏上
            handler.postDelayed({
                if (exiting && myExitSeq == exitSeq) {
                    IslandTapDiag.recordEvent(
                        context, "HIDE", "大胶囊面板", "MediaIslandView",
                        "分组右出未回调，兜底摘窗"
                    )
                    exiting = false
                    exitWins.forEach { runCatching { it.dismiss() } }
                    safeTeardown()
                }
            }, CapsuleSwipe.EXIT_MS + CapsuleSwipe.EXIT_STEP_MS * groupExitSlots.size + 260L)
            return
        }
        // 全拆窗 + 屏上一行不剩：主窗只剩 0 高锚点，飞它 230ms 纯属浪费，
        // 直接摘窗（否则最后一行收完还要空等 230ms 才落花）。
        if (splitAllNow() && visibleRowList().isEmpty() && splitWins.isEmpty()) {
            safeTeardown()
            return
        }
        if (gestureExit && mirrorMode) {
            // 宿主那扇窗自己会淡出；App 这扇已经是 0 alpha 的隐身窗，没必要再飞 230ms
            safeTeardown()
        } else if (CapsuleAnimator.ENABLED && exitParams != null && !preAnimated && !invisible) {
            exiting = true
            windowExitAnimator?.cancel()
            val myExitSeq = exitSeq
            val fromX = exitParams.x
            val toX = fromX + context.resources.displayMetrics.widthPixels
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "整窗右出 fromX=$fromX → $toX 时长=${CapsuleSwipe.EXIT_MS}ms"
            )
            windowExitAnimator = CapsuleAnimator.bulletOut(
                view = view,
                p = exitParams,
                fromX = fromX,
                toX = toX,
                onFrame = { runCatching { relayout(view, exitParams) } },
                onEnd = {
                    windowExitAnimator = null
                    exiting = false
                    exitFallback?.let { handler.removeCallbacks(it) }
                    exitFallback = null
                    if (myExitSeq == exitSeq) {
                        safeTeardown()
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "ENTRY", "大胶囊", "MediaIslandView",
                            "旧整窗右出已结束，窗口已被新一局接管，不摘新窗"
                        )
                    }
                }
            )
            // 兜底：动画被别处 cancel（不回调 onEnd）时，别让 exiting 永远卡在 true、窗永远不摘
            exitFallback?.let { handler.removeCallbacks(it) }
            val fb = Runnable {
                if (myExitSeq != exitSeq) {
                    // 已被新一局接管：旧兜底什么都不能做
                } else if (exiting && root === view) {
                    IslandTapDiag.recordEvent(
                        context, "ENTRY", "大胶囊", "MediaIslandView",
                        "右出动画未回调，兜底摘窗"
                    )
                    exiting = false
                    windowExitAnimator?.cancel()
                    windowExitAnimator = null
                    safeTeardown()
                } else if (exiting) {
                    // 窗已经不在：标记必须清，不然所有 hide() 都被挡
                    IslandTapDiag.recordEvent(
                        context, "ENTRY", "大胶囊", "MediaIslandView",
                        "右出后窗已不在，清掉 exiting 标记"
                    )
                    exiting = false
                }
            }
            exitFallback = fb
            handler.postDelayed(fb, CapsuleSwipe.EXIT_MS + 240L)
            windowExitAnimator?.start()
        } else {
            safeTeardown()
        }
        }
    }
}
