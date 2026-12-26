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

    /** 整组到点批量回调正在执行：期间 MediaIslandView 的高度重排合并到下一拍，只算最终存活行 */
    @Volatile
    var inBatch: Boolean = false
        private set

    /** 本轮自动退出行数（不含通话常驻），仅用于给小面板算尾随延迟 */
    @Volatile
    var autoExitRowsForPanel: Int = 0
        private set
    private var panelOwner: Any? = null
    private var musicAction: (() -> Unit)? = null
    /** 下载行也进整组：它不能再用本地 Handler 单独数 5s，否则新消息重置了整组，下载仍按自己出现时刻先收。 */
    private var downloadAction: (() -> Unit)? = null
    private var downloadOwner: Any? = null
    private var durationMs = CapsuleSwipe.AUTO_COLLAPSE_MS
    private var paused = false
    /** 按住那一刻的 uptime：用来识别「漏了 UP 的暂停」，超时自动解除 */
    private var pausedAt = 0L

    /**
     * 暂停自愈看门狗：以前只在「下一次 restartAt/fire」时顺手检查 paused 是否过期，
     * 但漏 UP 之后往往根本没人再调 restartAt —— 暂停就永远挂着，整组不再自动收起。
     * 这里在按下（本进程或远端）时就把看门狗挂上，到点主动清暂停并重新排整组计时。
     */
    private var resumeWatchdog: Runnable? = null

    /** 最近一次「暂停超时被自动解除」的时刻（诊断用；0 = 没发生过） */
    @Volatile
    var lastStuckPauseAt = 0L
        private set

    fun isPaused(): Boolean = paused
    /** 最后一次「内容更新」的时刻：新消息入场/换字、新面板弹出都算 */
    private var lastContentAt = 0L
    /** 上一次整组到点的时刻：用来阻止到点后又被常驻行重新排一轮 5s */
    private var lastFireAt = 0L
    /**
     * 本轮停留的起点：**每来一条新消息都重置**。
     * 以前这里只在整组第一次出现时记一次，6 秒硬顶一到，不管新消息刚露头多久都直接收 ——
     * 真机时间线上「56.135 新消息 ×4 入场、57.722 就被收走」只露了 1.6 秒，就是这么来的。
     */
    private var groupStartAt = 0L
    /**
     * 整组真正诞生的时刻：跨多条新消息也不重置，只给硬顶兜底一个绝对上限，
     * 防止一个应用狂刷通知把整组无限续命。
     */
    private var groupBornAt = 0L
    /** 下一次到点的 uptime（诊断用；0 = 没排计时） */
    @Volatile
    private var nextFireAt = 0L

    /** 内容刚刷新后至少完整露面的时长：防止「刚换字就被同一把闸门收走」 */
    private const val MIN_DWELL_MS = 1200L

    /** 按住超过这么久还没收到 UP，就当这条暂停是漏掉的 */
    private const val STALE_PAUSE_MS = 12_000L

    /** 整组绝对上限：连续来多少条消息，从诞生算起最多留这么久 */
    private const val ABSOLUTE_GROUP_CAP_MS = 20_000L

    /**
     * 最近一次到点是不是撞在绝对上限上。
     * 是的话这一次收起不许被「新消息撤销」，否则消息连着来就永远收不掉。
     */
    @Volatile
    var lastFireAtHardCap = false
        private set

    private fun cancelResumeWatchdog() {
        resumeWatchdog?.let { handler.removeCallbacks(it) }
        resumeWatchdog = null
    }

    private fun scheduleResumeWatchdog() {
        if (!paused || pausedAt <= 0L) return
        cancelResumeWatchdog()
        val now = SystemClock.uptimeMillis()
        val due = pausedAt + STALE_PAUSE_MS + 60L
        val r = Runnable {
            resumeWatchdog = null
            if (!paused || pausedAt <= 0L) return@Runnable
            val now2 = SystemClock.uptimeMillis()
            val held = now2 - pausedAt
            if (held < STALE_PAUSE_MS) {
                // 又被一次新的 touchDown 续过 pausedAt：再等到新时刻
                scheduleResumeWatchdog()
                return@Runnable
            }
            paused = false
            pausedAt = 0L
            lastStuckPauseAt = now2
            android.util.Log.d(
                "DynamicIsland",
                "stale pause watchdog cleared after ${held}ms, capsule timer resumed"
            )
            // 当作一次真正松手：整组重新从零数，别让老的 20s 绝对上限把新计时夹到立刻到点
            groupStartAt = 0L
            groupBornAt = 0L
            lastFireAtHardCap = false
            if (messageAction != null || musicAction != null || panelAction != null || downloadAction != null) {
                beginEpisode()
                restart()
            }
        }
        resumeWatchdog = r
        handler.postAtTime(r, now + (due - now).coerceAtLeast(0L))
    }

    /** 整组的绝对上限：本轮起点 + max(2×停留时长, 6s)，再受整组诞生 + 20s 兜底约束 */
    private fun hardCapMs(): Long {
        val d = durationMs.coerceIn(1000L, 10_000L)
        val episode = groupStartAt + maxOf(d * 2, 6000L)
        val absolute = if (groupBornAt > 0L) groupBornAt + ABSOLUTE_GROUP_CAP_MS else Long.MAX_VALUE
        return minOf(episode, absolute)
    }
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

    /** 本轮手动结束：点花那次的整组截止时间作废，别让旧 deadline 给新动作续命 */
    fun clearSession() {
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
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
        // 同时把本轮的硬顶起点也挪到这一刻，否则老起点 + 6s 会把它刚露头就收走。
        // 只有点花那一瞬间弹出的首条，才允许沿用 tapAt 的整组 deadline。
        markContent()
        beginEpisode()
        restartAt(0L, useSession)
    }

    /** 新一轮内容（新消息 / 新面板）开始：硬顶从这一刻重新算，整组诞生时刻保留给绝对上限 */
    private fun beginEpisode() {
        val now = SystemClock.uptimeMillis()
        if (groupBornAt == 0L) groupBornAt = now
        groupStartAt = now
        lastFireAtHardCap = false
    }

    /** 音乐岛开始显示：注册它的回缩动作，并重置整组 */
    fun showMusic(action: () -> Unit, duration: Long) {
        val had = musicAction != null && isPending()
        musicAction = action
        durationMs = duration
        // 新音乐（不是同一轮原地刷新）算一次内容更新：整组刚被通话常驻挡下后，
        // 下一首新歌仍应有完整的 5s，而不是被上一轮的 lastFireAt 直接判死。
        if (!had) markContent()
        restart()
    }

    /** 下载行开始显示：和消息/音乐/面板同一条 deadline，新内容刷新时一起往后排 */
    fun showDownload(owner: Any? = null, action: () -> Unit, duration: Long) {
        val had = downloadAction != null && (owner == null || downloadOwner == owner) && isPending()
        downloadAction = action
        downloadOwner = owner
        durationMs = duration
        if (!had) {
            markContent()
            beginEpisode()
            restart()
        }
    }

    /** 下载行已经收起：只撤自己；别的动作还在就重新排同一组 */
    fun hideDownload(owner: Any? = null) {
        if (owner != null && downloadOwner != owner) return
        val had = downloadAction != null
        downloadAction = null
        downloadOwner = null
        if (had) {
            if (messageAction != null || musicAction != null || panelAction != null) {
                if (!paused) restart()
            } else {
                cancelTimer()
            }
        }
    }

    /** 收纳面板开始显示：单独占一个 action，不和消息胶囊互相覆盖 */
    fun showPanel(owner: Any? = null, action: () -> Unit, duration: Long) {
        // 「上一轮留下的 action」不能算作本轮已排：那条计时器早被 cancelTimer 摘掉了，
        // 里面的 deadline 已经过期。沿用它会拿一个过期时间重新起跑 —— 面板刚露头就被收
        // （日志表现：小面板打开 0.8s 就「收起（计时）」）。
        val had = panelAction != null && (owner == null || panelOwner == owner) && isPending()
        panelAction = action
        panelOwner = owner
        durationMs = duration
        // 面板原地刷新（应用层/联系人层切换）只是换 action，不能把整组 deadline 又往后推；
        // 新消息那边已经用 restartAt(0,false) 把整组重置过一次了。
        if (!had) {
            markContent()
            // 全新弹出一块面板：和一条新消息同级，给它完整的停留预算，
            // 否则在整组快结束时点开花，面板只剩零点几秒就被收走。
            beginEpisode()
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
        // 绝对硬顶的锚点也必须清掉：只清 groupStartAt 时，groupBornAt 还是上一局的时刻，
        // 超过 20s 后 hardCapMs() 已经是过去时间，restart() 会把 deadline 夹到 now 立刻 fire ——
        // 点花展开音乐岛时就会被同一拍收起（表现为「音乐岛刚出来就没了 / 点不出来」）。
        groupBornAt = 0L
        lastFireAt = 0L
        lastFireAtHardCap = false
        lastContentAt = SystemClock.uptimeMillis()
        paused = false
        pausedAt = 0L
        cancelResumeWatchdog()
        restart()
    }

    /** 面板已经收起：只撤自己；消息/音乐还在就重新排同一组，都不在了就把旧闸门一起摘了 */
    fun hidePanel(owner: Any? = null) {
        if (owner != null && panelOwner != owner) return
        val had = panelAction != null
        panelAction = null
        panelOwner = null
        if (had) {
            if (messageAction != null || musicAction != null || downloadAction != null) {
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
        if (messageAction == null && musicAction == null && downloadAction == null) cancelTimer()
    }

    /** 消息胶囊已经手动收起/被点掉：撤掉它的动作，别让计时到点再 hide 一次 */
    fun hideMessage(owner: Any? = null) {
        // 指定了 owner 时只撤自己：宿主主胶囊成功显示后会调用注入兜底的
        // hideAll() 做清理，不能把主胶囊刚注册的计时一起清掉。
        if (owner != null && messageOwner != owner) return
        val had = messageAction != null
        messageAction = null
        messageOwner = null
        if (had && (panelAction != null || musicAction != null || downloadAction != null) && !paused) restart()
    }

    /**
     * 消息行已经在屏时，给音乐行挂一个「同一条 deadline」的收行动作。
     * 不能走 showMusic()：那会重新 markContent/restart，把整组停留时间又往后推；
     * 这里只登记动作，让 fire() 按音乐→下载→消息的视觉顺序依次收。
     */
    fun showMusicCompanion(action: () -> Unit) {
        // 没有在跑的计时就不要留一个永远不触发的动作；调用方会走单独补一轮。
        if (!isPending()) return
        musicAction = action
    }

    fun hideMusic() {
        val had = musicAction != null
        musicAction = null
        if (had && (messageAction != null || panelAction != null || downloadAction != null) && !paused) restart()
    }

    /** 手指按到任意胶囊：整组暂停 */
    fun touchDown() {
        paused = true
        pausedAt = SystemClock.uptimeMillis()
        // 手指按住后以松手时刻为准，点花那次 session 截止时间作废
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
        cancelTimer()
        scheduleResumeWatchdog()
    }

    /** 手指离开：整组从零重新开始；duration 非空时按这颗胶囊自己的停留时长重置 */
    fun touchUp(duration: Long? = null) {
        cancelResumeWatchdog()
        if (!paused) return
        if (duration != null) durationMs = duration.coerceIn(1000L, 10_000L)
        paused = false
        pausedAt = 0L
        // 松手 = 这一轮从零开始：整组起点和绝对诞生时刻一起重算，
        // 否则在旧 episode/20s 绝对上限快结束时按一下，重置出来的时间会被旧硬顶削掉
        groupStartAt = 0L
        groupBornAt = 0L
        beginEpisode()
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
        cancelResumeWatchdog()
        pausedAt = 0L
        val m = messageAction
        val mu = musicAction
        val pa = panelAction
        val da = downloadAction
        messageAction = null
        messageOwner = null
        musicAction = null
        panelAction = null
        panelOwner = null
        downloadAction = null
        downloadOwner = null
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
        paused = false
        groupStartAt = 0L
        groupBornAt = 0L
        lastContentAt = 0L
        // 另一个进程到点，本进程也按从上到下收：音乐→下载→消息→小面板。
        // 小面板在整栈最底，必须最后收；否则日志里又是“小面板先没、大行还在”。
        autoExitRowsForPanel = BigCapsulePanelHost.peek()?.autoExitRowCount() ?: 0
        inBatch = true
        try {
            mu?.invoke()
            da?.invoke()
            m?.invoke()
        } finally {
            inBatch = false
        }
        pa?.invoke()
        autoExitRowsForPanel = 0
        closeVisible?.invoke()
    }

    /** 另一个进程的手指按住胶囊：本进程也暂停 */
    fun remoteTouchDown() {
        paused = true
        pausedAt = SystemClock.uptimeMillis()
        // 和本地 touchDown 同语义：按住后以松手时刻为准，旧 session 截止时间作废
        sessionDeadlineMs = 0L
        sessionValidUntil = 0L
        cancelTimer()
        scheduleResumeWatchdog()
    }

    /** 另一个进程松手：本进程也从头重数，并排到同一个绝对时间点 */
    fun remoteTouchUp(duration: Long = CapsuleSwipe.AUTO_COLLAPSE_MS, deadlineMs: Long = 0L) {
        cancelResumeWatchdog()
        if (!paused) return
        durationMs = duration.coerceIn(1000L, 10_000L)
        paused = false
        pausedAt = 0L
        // 对端已经按「松手 = 新一轮」重置了硬顶；本进程也得一起重置，
        // 否则本地 groupBornAt 老了会把对端发来的 deadline 夹到过去，松手立刻收
        groupStartAt = 0L
        groupBornAt = 0L
        beginEpisode()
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
        if (paused) {
            // 兜底自愈：某条触摸链路漏了 UP（花朵态点开、碎纸/长按分支提前 return 都出现过），
            // paused 就会一直挂在 true，之后所有胶囊都不再自动回缩。
            // 手指不可能按着一颗胶囊超过十几秒，超过 12s 一律当作已经松手。
            val now0 = SystemClock.uptimeMillis()
            if (pausedAt > 0L && now0 - pausedAt > STALE_PAUSE_MS) {
                val held = now0 - pausedAt
                paused = false
                pausedAt = 0L
                lastStuckPauseAt = now0
                cancelResumeWatchdog()
                // 陈旧暂停解除后当作新的一轮：老 groupBornAt 会把硬顶算成过去时间，导致立刻到点
                groupStartAt = 0L
                groupBornAt = 0L
                lastFireAtHardCap = false
                android.util.Log.d(
                    "DynamicIsland",
                    "stale pause cleared after ${held}ms, capsule timer resumed"
                )
            } else {
                // 没到 12s 也别裸 return：把看门狗挂上，否则这段暂停期间没有任何回调能自愈
                scheduleResumeWatchdog()
                return
            }
        }
        if (messageAction == null && musicAction == null && panelAction == null && downloadAction == null) return
        val r = Runnable { fire() }
        runnable = r
        val duration = durationMs.coerceIn(1000L, 10_000L)
        val now = SystemClock.uptimeMillis()
        if (groupStartAt == 0L) {
            groupStartAt = now
            lastFireAtHardCap = false
        }
        if (groupBornAt == 0L) groupBornAt = now
        var targetDeadline = when {
            deadlineMs > 0L -> deadlineMs
            useSession && sessionDeadlineMs > 0L && now <= sessionValidUntil -> sessionDeadlineMs
            else -> now + duration
        }
        // 硬顶：本轮起点 + max(2×duration, 6s)，整组诞生再兜 20s。
        // 新消息会把本轮起点重置，所以「新消息入场 1.6 秒就被老硬顶收走」不会再出现。
        val cap = hardCapMs()
        if (targetDeadline > cap) targetDeadline = cap
        if (targetDeadline < now) targetDeadline = now
        nextFireAt = targetDeadline
        handler.postAtTime(r, targetDeadline)
    }

    /** 诊断：计时剩下的时间、本轮起点距今、硬顶还剩多久 */
    /** 本进程这一组胶囊现在到底有没有排上到点动作 */
    fun isPending(): Boolean = nextFireAt > 0L

    /**
     * 上一次到点之后有没有新内容；没有就别让常驻行把同一轮再续 5s。
     * 只看到点后 1s 内：更久的 lastFireAt 不能拿来判新出现的音乐，
     * 否则用户过一会儿重新放歌会被当成「上一轮还没收」直接隐藏。
     */
    fun firedSinceContent(): Boolean {
        if (lastFireAt <= 0L || lastContentAt > lastFireAt) return false
        return SystemClock.uptimeMillis() - lastFireAt <= 1000L
    }

    fun diagText(): String {
        val now = SystemClock.uptimeMillis()
        val left = if (nextFireAt > 0L && nextFireAt > now) (nextFireAt - now) / 1000f else -1f
        val episode = if (groupStartAt > 0L) (now - groupStartAt) / 1000f else -1f
        val capLeft = if (groupStartAt > 0L) (hardCapMs() - now) / 1000f else -1f
        val pos = when {
            nextFireAt > 0L -> "到点还剩 ${"%.1f".format(left)}s" +
                "（本轮已 ${"%.1f".format(episode)}s，硬顶还剩 ${"%.1f".format(capLeft)}s）"
            else -> "没排计时"
        }
        return (if (paused) "已暂停（按住中）" else "运行中") + " ｜ " + pos
    }

    fun cancelAll() {
        messageAction = null
        messageOwner = null
        panelAction = null
        panelOwner = null
        musicAction = null
        downloadAction = null
        downloadOwner = null
        paused = false
        pausedAt = 0L
        groupStartAt = 0L
        groupBornAt = 0L
        lastContentAt = 0L
        lastFireAt = 0L
        cancelResumeWatchdog()
        cancelTimer()
    }

    private fun fire() {
        runnable = null
        cancelResumeWatchdog()
        // 手指还按着（本进程或宿主进程）就不许到点收：21:40 日志里宿主拖动到一半
        // 整组照样到点，大胶囊和小面板在手指底下被收走，看起来像「拖动带出一堆行」。
        // 松手后 touchUp/remoteTouchUp 会从零重排，这里直接作废本次到点。
        val nowTouch = SystemClock.uptimeMillis()
        if (paused && pausedAt > 0L && nowTouch - pausedAt > STALE_PAUSE_MS) {
            // 对端进程按住后没了（崩溃 / 被杀），没人再来松手：按已松手处理，照常到点
            paused = false
            pausedAt = 0L
        }
        if (paused) {
            nextFireAt = 0L
            scheduleResumeWatchdog()
            return
        }
        val now = SystemClock.uptimeMillis()
        val hasWork = messageAction != null || musicAction != null || panelAction != null || downloadAction != null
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
        val da = downloadAction
        messageAction = null
        messageOwner = null
        musicAction = null
        panelAction = null
        panelOwner = null
        downloadAction = null
        downloadOwner = null
        groupStartAt = 0L
        groupBornAt = 0L
        lastContentAt = 0L
        lastFireAt = now
        nextFireAt = 0L
        // 整栈按视觉顺序从上往下收：音乐（最上）→下载→消息→小面板（最底）。
        // 每行自己的 exitRowUnified 会继续按 60ms 波次错峰；小面板的 action
        // 在 IslandOverlayService.requestHostPanelHide() 里会等到最后一行开始后再 +60ms，
        // 避免“最底下的小面板先消失”。
        autoExitRowsForPanel = BigCapsulePanelHost.peek()?.autoExitRowCount() ?: 0
        inBatch = true
        try {
            mu?.invoke()
            da?.invoke()
            m?.invoke()
        } finally {
            inBatch = false
        }
        pa?.invoke()
        autoExitRowsForPanel = 0
        // 兜底只在没有任何注册动作时跑：动作已经各自收行了，closeVisible 再整块一次
        // 会把 action 特意留下的行（音乐/通话）一并带走，就是「上滑消息把音乐也收了」。
        if (!hasWork) closeVisible?.invoke()
        // 本进程的计时到点：通知另一进程也立刻收，两个胶囊同进同出
        fireRelay?.invoke()
    }

    private fun cancelTimer() {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
        nextFireAt = 0L
    }
}
