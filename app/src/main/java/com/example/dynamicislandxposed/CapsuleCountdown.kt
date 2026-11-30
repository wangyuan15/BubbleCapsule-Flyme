package com.example.dynamicislandxposed

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 消息胶囊和音乐岛共用的回缩倒计时。
 *
 * 以前两扇窗口各排各的：点花同时弹出时，谁先建窗谁先开始数，
 * 中间任一窗口刷新又把计时重置，最后就是「一个收了、另一个还在」。
 * 这里只保留一个 deadline：任何一边重新显示都重置整组，
 * 手按住任意一个胶囊都暂停整组，松手后整组从零重数。
 */
internal object CapsuleCountdown {

    private val handler = Handler(Looper.getMainLooper())
    private var runnable: Runnable? = null

    private var messageAction: (() -> Unit)? = null
    private var messageOwner: Any? = null
    /** B 方案的应用分组面板；和消息胶囊分开存，避免新消息把面板的 action 覆盖掉 */
    private var panelAction: (() -> Unit)? = null
    private var panelOwner: Any? = null
    private var musicAction: (() -> Unit)? = null
    private var durationMs = CapsuleSwipe.AUTO_COLLAPSE_MS
    private var paused = false
    /** 最后一次「内容更新」的时刻：新消息入场/换字、新面板弹出都算 */
    private var lastContentAt = 0L
    /** 整组首次出现的时刻：只用于硬顶，防止刷屏把整组无限续命 */
    private var groupStartAt = 0L

    /** 内容刚刷新后至少完整露面的时长：防止「刚换字就被同一把闸门收走」 */
    private const val MIN_DWELL_MS = 1200L

    /**
     * 最近一次到点是不是撞在绝对上限上。
     * 是的话这一次收起不许被「新消息撤销」，否则消息连着来就永远收不掉。
     */
    @Volatile
    var lastFireAtHardCap = false
        private set

    /** 整组的绝对上限：max(2×停留时长, 6s)。到点必收，不再被新内容往后推 */
    private fun hardCapMs(): Long =
        groupStartAt + maxOf(durationMs.coerceIn(1000L, 10_000L) * 2, 6000L)
    // 点花那一下建立的「整组统一截止时间」：消息和音乐不管谁先建窗，
    // 只要在这次点花后的短窗口内出现，都排到同一个 uptime 上。
    private var sessionDeadlineMs = 0L
    private var sessionValidUntil = 0L
    /** 到点后通知另一进程：谁先到点谁把整组一起收掉 */
    var fireRelay: (() -> Unit)? = null

    /** 兜底：即使某颗胶囊没注册成 action，也把本进程所有可见胶囊一起收掉 */
    var closeVisible: (() -> Unit)? = null

    /** 点花：整组胶囊共用同一个截止时间（tapAt + duration），避免谁先建窗谁先数 */
    fun beginSession(deadlineMs: Long, validUntilMs: Long) {
        sessionDeadlineMs = deadlineMs
        sessionValidUntil = validUntilMs
        restart()
    }

    fun hasSession(): Boolean =
        sessionDeadlineMs > 0L && SystemClock.uptimeMillis() <= sessionValidUntil

    /** 广播用同一个截止时间：点花后的 session 优先，否则从现在起数 duration */
    fun deadlineFor(durationMs: Long): Long {
        val now = SystemClock.uptimeMillis()
        return if (sessionDeadlineMs > 0L && now <= sessionValidUntil) sessionDeadlineMs
        else now + durationMs.coerceIn(1000L, 10_000L)
    }

    /** 消息胶囊开始显示 / 收到新消息：注册它的回缩动作，并重置整组 */
    fun showMessage(
        owner: Any? = null,
        action: () -> Unit,
        duration: Long,
        useSession: Boolean = false
    ) {
        messageAction = action
        messageOwner = owner
        durationMs = duration
        // 新到的消息必须从「它自己出现」开始数满整段；
        // 只有点花那一瞬间弹出的首条，才允许沿用 tapAt 的整组 deadline。
        markContent()
        restartAt(0L, useSession)
    }

    /** 音乐岛开始显示：注册它的回缩动作，并重置整组 */
    fun showMusic(action: () -> Unit, duration: Long) {
        musicAction = action
        durationMs = duration
        restart()
    }

    /** 收纳面板开始显示：单独占一个 action，不和消息胶囊互相覆盖 */
    fun showPanel(owner: Any? = null, action: () -> Unit, duration: Long) {
        val had = panelAction != null && (owner == null || panelOwner == owner)
        panelAction = action
        panelOwner = owner
        durationMs = duration
        // 面板原地刷新（应用层/联系人层切换）只是换 action，不能把整组 deadline 又往后推；
        // 新消息那边已经用 restartAt(0,false) 把整组重置过一次了。
        if (!had) {
            markContent()
            restart()
        }
    }

    /**
     * 内容刷新（换字、新行入场、面板换层）：
     * 语义统一成「最后一次内容更新 + duration」，并在 fire 时保证最小驻留，
     * 这样新内容不会刚出现就被同一把闸门带走。
     */
    fun noteContent() {
        markContent()
    }

    private fun markContent() {
        lastContentAt = SystemClock.uptimeMillis()
    }

    /**
     * 撤回恢复后的面板：当作一次全新露面——清掉上一轮点花的 session 截止时间、
     * 整组硬顶和上次内容时刻，重新数满整段 duration。否则沿用旧的 groupStartAt，
     * 硬顶已经到点，新面板上移到位就被立刻收走。
     */
    fun showPanelFresh(owner: Any? = null, action: () -> Unit, duration: Long) {
        panelAction = action
        panelOwner = owner
        durationMs = duration
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
        groupStartAt = 0L
        lastContentAt = SystemClock.uptimeMillis()
        paused = false
        restart()
    }

    /** 面板已经收起：只撤自己；消息/音乐还在就重新排同一组，都不在了就把旧闸门一起摘了 */
    fun hidePanel(owner: Any? = null) {
        if (owner != null && panelOwner != owner) return
        val had = panelAction != null
        panelAction = null
        panelOwner = null
        if (had) {
            if (messageAction != null || musicAction != null) {
                if (!paused) restart()
            } else {
                // 面板是最后一个在场动作时，旧 Runnable 不能继续挂着：
                // 否则碎纸/撤回行刚出来，到点还会走一次 closeVisible 兜底把整组带走。
                cancelTimer()
            }
        }
    }

    /** 撤回胶囊露面：彻底退出整组，只跑自己的 5 秒本地计时，不参与整组硬顶/中继 */
    fun detachPanelForUndo(owner: Any? = null) {
        if (owner != null && panelOwner != owner) return
        panelAction = null
        panelOwner = null
        if (messageAction == null && musicAction == null) cancelTimer()
    }

    /** 消息胶囊已经手动收起/被点掉：撤掉它的动作，别让计时到点再 hide 一次 */
    fun hideMessage(owner: Any? = null) {
        // 指定了 owner 时只撤自己：宿主主胶囊成功显示后会调用注入兜底的
        // hideAll() 做清理，不能把主胶囊刚注册的计时一起清掉。
        if (owner != null && messageOwner != owner) return
        val had = messageAction != null
        messageAction = null
        messageOwner = null
        if (had && (panelAction != null || musicAction != null) && !paused) restart()
    }

    /** 音乐岛已经收起：撤掉它的动作 */
    fun hideMusic() {
        val had = musicAction != null
        musicAction = null
        if (had && (messageAction != null || panelAction != null) && !paused) restart()
    }

    /** 手指按到任意胶囊：整组暂停 */
    fun touchDown() {
        paused = true
        // 手指按住后以松手时刻为准，点花那次 session 截止时间作废
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
        cancelTimer()
    }

    /** 手指离开：整组从零重新开始 */
    fun touchUp() {
        if (!paused) return
        paused = false
        restart()
    }


    /** 另一个进程有胶囊重新显示：本进程若有胶囊在计时，也排到同一个绝对时间点 */
    fun remoteShow(duration: Long, deadlineMs: Long = 0L) {
        durationMs = duration
        if (!paused) restartAt(deadlineMs)
    }

    /** 另一个进程已经到点收起：本进程也立刻收，避免一边收了另一边还在数 */
    fun remoteCollapse() {
        cancelTimer()
        val m = messageAction
        val mu = musicAction
        val pa = panelAction
        messageAction = null
        messageOwner = null
        musicAction = null
        panelAction = null
        panelOwner = null
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
        paused = false
        groupStartAt = 0L
        lastContentAt = 0L
        pa?.invoke()
        m?.invoke()
        mu?.invoke()
        closeVisible?.invoke()
    }

    /** 另一个进程的手指按住胶囊：本进程也暂停 */
    fun remoteTouchDown() {
        paused = true
        cancelTimer()
    }

    /** 另一个进程松手：本进程也从头重数，并排到同一个绝对时间点 */
    fun remoteTouchUp(duration: Long = CapsuleSwipe.AUTO_COLLAPSE_MS, deadlineMs: Long = 0L) {
        if (!paused) return
        durationMs = duration
        paused = false
        restartAt(deadlineMs)
    }

    /** 主动刷新计时（例如点按钮、拖进度条后） */
    fun restart() {
        restartAt(0L)
    }

    /**
     * deadlineMs > 0 时按绝对 uptime 排：跨进程同步时两个胶囊对齐到同一个时刻。
     * deadlineMs <= 0 时按 durationMs 从当前时刻起数。
     */
    private fun restartAt(deadlineMs: Long, useSession: Boolean = true) {
        cancelTimer()
        if (paused) return
        if (messageAction == null && musicAction == null && panelAction == null) return
        val r = Runnable { fire() }
        runnable = r
        val duration = durationMs.coerceIn(1000L, 10_000L)
        val now = SystemClock.uptimeMillis()
        if (groupStartAt == 0L) {
            groupStartAt = now
            lastFireAtHardCap = false
        }
        var targetDeadline = when {
            deadlineMs > 0L -> deadlineMs
            useSession && sessionDeadlineMs > 0L && now <= sessionValidUntil -> sessionDeadlineMs
            else -> now + duration
        }
        // 硬顶：整组最长 max(2×duration, 6s)。刷屏时「最后一次更新 + N 秒」会被无限续命，
        // 这里把 deadline 钉在硬顶上，到点必收。
        val cap = hardCapMs()
        if (targetDeadline > cap) targetDeadline = cap
        if (targetDeadline < now) targetDeadline = now
        handler.postAtTime(r, targetDeadline)
    }

    fun cancelAll() {
        messageAction = null
        messageOwner = null
        panelAction = null
        panelOwner = null
        musicAction = null
        paused = false
        groupStartAt = 0L
        lastContentAt = 0L
        cancelTimer()
    }

    private fun fire() {
        runnable = null
        val now = SystemClock.uptimeMillis()
        val hasWork = messageAction != null || musicAction != null || panelAction != null
        // 最小驻留：内容刚刷新过（新消息换字、新行入场）就至少让它完整露面 MIN_DWELL_MS 再收。
        // 以前闹钟到点立刻把三方 action 一起摘空，落在这一帧的新内容等于「刚出来就没」。
        // 但最小驻留不能越过硬顶：否则「每条消息都刷新 lastContentAt」会让它无限推迟，
        // 表现就是消息一直来、面板一直不收（1.03.17 实测就是这个死循环）。
        val cap = if (groupStartAt > 0L) hardCapMs() else Long.MAX_VALUE
        val atCap = cap != Long.MAX_VALUE && now >= cap - 50L
        if (hasWork && lastContentAt > 0L && now < lastContentAt + MIN_DWELL_MS && !atCap) {
            var target = lastContentAt + MIN_DWELL_MS
            if (target > cap) target = cap
            if (target > now) {
                val r = Runnable { fire() }
                runnable = r
                handler.postAtTime(r, target)
                return
            }
        }
        lastFireAtHardCap = atCap
        // 先摘掉两边的动作再回调：否则 hide() 里调用 hideMessage/hideMusic
        // 会把剩下那一边重新排一轮，变成只收一个。
        val m = messageAction
        val mu = musicAction
        val pa = panelAction
        messageAction = null
        messageOwner = null
        musicAction = null
        panelAction = null
        panelOwner = null
        groupStartAt = 0L
        lastContentAt = 0L
        pa?.invoke()
        m?.invoke()
        mu?.invoke()
        closeVisible?.invoke()
        // 本进程的计时到点：通知另一进程也立刻收，两个胶囊同进同出
        fireRelay?.invoke()
    }

    private fun cancelTimer() {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
    }
}
