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
        if (!had) restart()
    }

    /** 面板已经收起：只撤自己；消息/音乐还在就重新排同一组 */
    fun hidePanel(owner: Any? = null) {
        if (owner != null && panelOwner != owner) return
        val had = panelAction != null
        panelAction = null
        panelOwner = null
        if (had && (messageAction != null || musicAction != null)) {
            if (!paused) restart()
        }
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
        val targetDeadline = when {
            deadlineMs > 0L -> deadlineMs
            useSession && sessionDeadlineMs > 0L && now <= sessionValidUntil -> sessionDeadlineMs
            else -> now + duration
        }
        if (targetDeadline > now) {
            handler.postAtTime(r, targetDeadline)
        } else {
            handler.postAtTime(r, now)
        }
    }

    fun cancelAll() {
        messageAction = null
        messageOwner = null
        panelAction = null
        panelOwner = null
        musicAction = null
        paused = false
        cancelTimer()
    }

    private fun fire() {
        runnable = null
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
