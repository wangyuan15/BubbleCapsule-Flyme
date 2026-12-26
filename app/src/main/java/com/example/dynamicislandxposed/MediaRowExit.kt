package com.example.dynamicislandxposed

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.view.View
import kotlin.math.abs

/**
 * 音乐大胶囊行退场调度与右出动画。
 *
 * 负责同一行重复退场请求的合并/僵尸收尾、48ms 小批次错峰、拆窗整窗右出与
 * 附加行飞出的 230ms 动画；收尾动作（摘窗、置业务状态、排队回调）仍交给宿主
 * 的 finishExit/detachByRow，本类不改计时与动画常量。
 */
internal class MediaRowExit(private val host: Host) {

    interface Host {
        val context: Context
        val handler: Handler
        val mirrorMode: Boolean
        val exitInFlight: MutableSet<View>
        val exitStartedAt: MutableMap<View, Long>
        val leavingRows: MutableSet<View>
        val leavingAfters: MutableMap<View, MutableList<() -> Unit>>
        var exitWaveAt: Long
        var exitWaveCount: Int
        val extraOutAnimators: MutableMap<View, android.animation.ValueAnimator>

        fun screenW(): Int
        fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync?
        fun winOf(row: View?): CapsuleRowWindow?
        fun labelOf(row: View?): String?
        fun detachByRow(row: View, returnToStack: Boolean)
        fun finishExit(row: View, then: () -> Unit)
    }

    fun exitRowUnified(row: View?, then: () -> Unit) {
        if (row == null) {
            then()
            return
        }
        // 一行只能有一条退场动画。06:39 日志里下载行先因超时、1ms 后又因「横滑取消」
        // 被要求退场两次：第二条 exitRight 把第一条 cancel 掉，第一条的 onEnd 就永远不会来，
        // 收尾回调（收栈、重排高度）随之丢失。这里把重复请求并进当前退场，收尾时才一起跑。
        //
        // 判据必须是**这条退场是否已经起跑**（exitInFlight），不能复用 leavingRows：
        // leavingRows 的语义是「this row 不再占槽」，横滑/上滑那条路在调用 hide 之前
        // 就已经把它加进去了 —— 拿它当判据会把同一次退场的第一条请求也并掉，
        // 行就永远不飞、收尾也永远不来（06:50 那份日志里四行全都没飞出去）。
        if (host.exitInFlight.contains(row)) {
            // 僵尸退场：上一次的收尾回调丢了（窗被整块 dismiss / 动画被 cancel / 行被复用），
            // 这一行就会永久钉在「正在退场」里 —— 窗不撤、行还在屏上能被摸，
            // 每次手势都只并进队列（08:25 那份日志里队列从 7 涨到 9、下载行划三次都没走，
            // 就是这种情况）。超时的不再并入，强制收尾后重新起跑。
            val startedAt = host.exitStartedAt[row] ?: 0L
            val age = SystemClock.uptimeMillis() - startedAt
            if (age > CapsuleSwipe.EXIT_MS + 600L) {
                IslandTapDiag.recordEvent(
                    host.context, "EXIT", host.labelOf(row) ?: "行",
                    "MediaIslandView", "僵尸退场 age=${age}ms，强制收尾后重起"
                )
                host.exitInFlight.remove(row)
                host.exitStartedAt.remove(row)
                host.leavingRows.remove(row)
                host.leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
            } else {
                // 窗已经被手势淡到 0（横滑释放后 leaveSplitRow 的淡出把 exitRight 的
                // animator 顶掉了，第一条 onEnd 永远不会来）：这时候没有"动画还在跑"，
                // 直接按收尾处理，否则这一行就钉在"正在退场"里，屏上留一扇透明壳，
                // 下次手势只能并队列（10:10:04 下载行僵尸 3927ms 就是这么来的）。
                val winAlpha = host.winOf(row)?.alphaNow() ?: 1f
                if (winAlpha <= 0.02f) {
                    IslandTapDiag.recordEvent(
                        host.context, "EXIT", host.labelOf(row) ?: "行",
                        "MediaIslandView", "重复退场请求｜窗已淡到 0 → 直接收尾"
                    )
                    host.exitInFlight.remove(row)
                    host.exitStartedAt.remove(row)
                    host.leavingRows.remove(row)
                    host.leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
                    runCatching { then() }
                    runCatching { host.winOf(row)?.dismiss() }
                    return
                }
                host.leavingAfters.getOrPut(row) { mutableListOf() }.add(then)
                IslandTapDiag.recordEvent(
                    host.context, "EXIT", host.labelOf(row) ?: "行",
                    "MediaIslandView", "重复退场请求，并入当前退场 队列=${host.leavingAfters[row]?.size}"
                )
                // 并队列之后必须有兜底：动画被打断时 onEnd 不会回来，这条行会永远挂着。
                // 到点还在 in-flight 就强制收尾（只跑收尾回调，不再重起动画）。
                host.handler.postDelayed({
                    if (!host.exitInFlight.contains(row)) return@postDelayed
                    val ageNow = SystemClock.uptimeMillis() - (host.exitStartedAt[row] ?: 0L)
                    if (ageNow <= CapsuleSwipe.EXIT_MS + 600L) return@postDelayed
                    IslandTapDiag.recordEvent(
                        host.context, "EXIT", host.labelOf(row) ?: "行",
                        "MediaIslandView", "僵尸退场（并入后超时） age=${ageNow}ms → 强制收尾"
                    )
                    host.exitInFlight.remove(row)
                    host.exitStartedAt.remove(row)
                    host.leavingRows.remove(row)
                    host.leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
                    runCatching { host.winOf(row)?.dismiss() }
                }, CapsuleSwipe.EXIT_MS + 650L)
                return
            }
        }
        host.exitInFlight.add(row)
        host.exitStartedAt[row] = SystemClock.uptimeMillis()
        // 同一拍里到点的行可能不止一颗（音乐 5s 和消息 5s 常常正好撞在一起）。
        // 先收进一个 48ms 的小批次，再按槽位顺序错开 EXIT_STEP_MS 起跑 ——
        // 否则两颗会在同一帧一起飞出屏右，看着像一坨东西甩出去，而不是依次收走。
        host.leavingRows.add(row)
        // 第一个走的立刻走（单颗退场不该多等半个批次），48ms 内跟上的后几颗才错开。
        // 以前一律先攒 48ms 再放行：日志里音乐行 `HIDE 07.500 → EXIT 07.549` 那 49ms
        // 差值就是白等 —— 它明明是这一拍唯一要走的一颗。
        val now = SystemClock.uptimeMillis()
        if (now - host.exitWaveAt > 48L) {
            host.exitWaveAt = now
            host.exitWaveCount = 0
        }
        val delay = host.exitWaveCount * CapsuleSwipe.EXIT_STEP_MS.toLong()
        host.exitWaveCount++
        startRowExit(row, delay, then)
    }

    private fun startRowExit(row: View, delayMs: Long, then: () -> Unit) {
        // 宿主接管期：App 这扇窗是隐身的，230ms 右出屏上根本看不到，
        // 只会把「这张快照发出去 → 下面一行补位」拖慢一拍（17:18:02 划走下载行，238ms 后才重排）。
        // 立即收尾，让模型和快照当拍更新；视觉退场由宿主按它自己的手势淡出处理。
        if (host.mirrorMode) {
            host.finishExit(row, then)
            return
        }
        val win = host.winOf(row)
        if (win != null && host.mirrorMode) {
            // 宿主接管期画面是宿主的：App 这里的拆窗是隐身的，
            // 让它跑 230ms 右出没有任何意义，反而会把窗点亮（18:01:32.315 alpha=1 → 屏上多滑一下）
            host.detachByRow(row, returnToStack = true)
            host.finishExit(row, then)
            return
        }
        if (win != null) {
            // 这一行已经被自己的手势淡到 0（横滑/上滑的原地淡出）：窗已经看不见了，
            // 再跑 230ms 右出是纯空转，屏上表现为「没了之后还顿一下才补位」。
            if (win.alphaNow() <= 0.01f) {
                IslandTapDiag.recordEvent(
                    host.context, "EXIT", host.labelOf(row) ?: "", "MediaIslandView",
                    "跳过右出（手势已淡到 0）"
                )
                host.detachByRow(row, returnToStack = true)
                host.finishExit(row, then)
                return
            }
            IslandTapDiag.recordEvent(
                host.context, "EXIT", host.labelOf(row) ?: "", "MediaIslandView",
                "整窗右出 延迟=${delayMs}ms 时长=${CapsuleSwipe.EXIT_MS}ms"
            )
            win.exitRight(onEnd = {
                // 交回 detachSlot：它会撤窗、把行还进栈（全拆窗下是 GONE），
                // 顺便重算整块高度。直接 dismiss 的话行会变成没爹的孤儿。
                host.detachByRow(row, returnToStack = true)
                host.finishExit(row, then)
            }, delayMs = delayMs)
        } else {
            val done = { host.finishExit(row, then) }
            if (delayMs > 0L) host.handler.postDelayed({ flyExtraRowOut(row, done) }, delayMs)
            else flyExtraRowOut(row, done)
        }
    }

    /**
     * 附加行退场：还有别的行在时，按「逐行右出」同一口径飞出去（230ms）再摘行；
     * 已经是最后一行就直接走 hide()（和音乐行收尾一致，窗口整体撤掉不空闪）。
     * 刚被横滑飞出去的行（位移已在屏外/透明度已到 0）不再重飞。
     */
    fun flyExtraRowOut(row: View?, done: () -> Unit) {
        if (row == null || !CapsuleAnimator.ENABLED ||
            row.alpha <= 0.01f || abs(row.translationX) > host.screenW() / 2f
        ) {
            done()
            return
        }
        host.extraOutAnimators.remove(row)?.cancel()
        var fired = false
        val anim = CapsuleAnimator.rowsOutRight(
            listOf(row), baseDelayMs = 0L, toX = host.screenW().toFloat(),
            syncOf = { host.rowWindowSync(row) }
        ) {
            host.extraOutAnimators.remove(row)
            if (!fired) { fired = true; done() }
        }
        host.extraOutAnimators[row] = anim
        anim.start()
    }
}