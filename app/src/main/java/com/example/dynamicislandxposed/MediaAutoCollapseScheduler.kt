package com.example.dynamicislandxposed

import android.content.Context

/**
 * 音乐大胶囊自动回缩调度器。
 *
 * 只迁移既有计时分支：常驻行、消息行、普通音乐行分别挂到 [CapsuleCountdown] 的不同 deadline。
 * 真正隐藏音乐行、判断拆窗/消息/通话状态和广播绝对截止时间所需的页面状态由 [Host] 提供。
 *
 * 注意：这里不改变任何超时时间、续时条件或“整组已到点不续第二轮”的口径。
 */
class MediaAutoCollapseScheduler(
    private val context: Context,
    private val host: Host
) {

    interface Host {
        val docked: Boolean
        val messageShowing: Boolean
        val collapseMs: Long

        fun blocksAutoCollapse(): Boolean
        fun blockingLabels(): String
        fun musicRowVisible(): Boolean

        /** 音乐行存在且没有正在执行退场动画。 */
        fun isMusicCountdownEligible(): Boolean

        fun resetUserExpanded()
        fun hideMusicOnly(reason: String, manual: Boolean)
    }

    fun schedule() {
        // 「自动弹出」开关只管弹不弹，不该管收不收：一旦岛已经显示了，到点就必须收。
        if (host.docked) return

        if (host.blocksAutoCollapse()) {
            // 通话这类常驻行在场：整块不撤，但音乐岛自己的回缩计时必须照常走完。
            // 以前这里直接 return，音乐就永远没有 deadline —— 通话在屏时音乐岛一直不收，
            // 用户说的「电话胶囊和音乐岛一起时，音乐岛收起时间不对」就是这个。
            if (host.musicRowVisible() && host.isMusicCountdownEligible()) {
                if (CapsuleCountdown.firedSinceContent()) {
                    // 整组刚在 5s 到点（消息/下载/小面板已收），不能因为通话常驻又给音乐
                    // 重新排一轮 5s：那会让音乐从 5s 变成 10s，和「除通话外都 5s」冲突。
                    IslandTapDiag.recordEvent(
                        context, "HIDE", "音乐行", "MediaIslandView",
                        "整组已到点，常驻通话不再续音乐 5s"
                    )
                    host.hideMusicOnly("超时（整组已到点）", false)
                } else {
                    CapsuleCountdown.showMusic({
                        // 到点只收音乐这一行：通话常驻不动，整块撤窗由 hideMusicOnly 内部判空处理
                        host.hideMusicOnly("超时", false)
                    }, host.collapseMs)
                    IslandTapDiag.recordEvent(
                        context, "PAUSE", "大胶囊面板", "MediaIslandView",
                        "常驻行=${host.blockingLabels()}，整块不收，音乐单独计时 ${host.collapseMs}ms"
                    )
                }
            } else {
                IslandTapDiag.recordEvent(
                    context, "PAUSE", "大胶囊面板", "MediaIslandView",
                    "常驻行=${host.blockingLabels()}，不排回缩"
                )
            }
            return
        }

        // 消息行有自己的停留计时；消息在时一律不让音乐再另起一轮，
        // 否则音乐先到点会先收音乐、留 58dp，或把整组提前收掉。
        if (host.messageShowing) {
            if (host.musicRowVisible() && host.isMusicCountdownEligible()) {
                if (CapsuleCountdown.isPending()) {
                    // 不重置 deadline，只把音乐挂到消息这一条停留 deadline 上；
                    // fire 时按音乐→下载→消息（是从上到下）依次收。
                    CapsuleCountdown.showMusicCompanion {
                        host.hideMusicOnly("超时（整组）", false)
                    }
                    IslandTapDiag.recordEvent(
                        context, "PAUSE", "音乐计时", "MediaIslandView",
                        "消息行在，音乐挂到同一条停留 deadline，先收音乐再收消息"
                    )
                } else {
                    // 计时器刚被别处摘掉（兜底）：重新给音乐起一轮
                    CapsuleCountdown.showMusic({
                        host.hideMusicOnly("超时（整组）", false)
                    }, host.collapseMs)
                    IslandTapDiag.recordEvent(
                        context, "PAUSE", "音乐计时", "MediaIslandView",
                        "消息行在但计时器不在，音乐单独补一轮 ${host.collapseMs}ms"
                    )
                }
            } else {
                CapsuleCountdown.hideMusic()
                IslandTapDiag.recordEvent(
                    context, "PAUSE", "音乐计时", "MediaIslandView",
                    "消息行在，音乐行不在，整组只按消息停留"
                )
            }
            return
        }

        // 手动点开也不再额外保 8 秒：与消息胶囊一样，点完从零数 3 秒
        host.resetUserExpanded()
        CapsuleCountdown.showMusic({
            // 到点只收音乐行，不整块带走还在的通话/下载/消息；整块撤走由
            // hideMusicOnly 内部判空处理（真没别的行了才撤窗）。
            // 这里不能再判 blocksAutoCollapse：通话在屏时那个判断会让音乐永远收不掉，
            // 而「别把通话一起带走」本来就已经由 hideMusicOnly 的 panelRows 判空保证了。
            host.hideMusicOnly("超时", false)
        }, host.collapseMs)

        // 音乐岛在 App、消息胶囊可能在 SystemUI：把同一个截止时间广播过去，
        // 不能在这里重新 now+duration，否则面板晚 120ms 开就会把宿主拖后 120ms
        MediaCapsuleTimerSync.show(context, host.collapseMs)
    }

    fun cancel() {
        CapsuleCountdown.hideMusic()
    }
}
