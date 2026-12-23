package com.example.dynamicislandxposed

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 第三步·入场队列：全 App 只有这一本「第几颗、什么时候起跑」的账。
 *
 * 以前这套账散在三处：`CapsuleEntry` 的时间轴自己数颗数、`AppRowPanel` 用 16ms 轮询
 * 猜大胶囊起没起跑、`InboxPanelView` 读一个一次性字段 `panelEntryDelayMs`。
 * 三处各自维护"有没有起跑/第几颗/还差多少"，只要有一处没同步，就会出现
 * 「下排先飞、上排后到」。
 *
 * 现在：大胶囊起跑那一刻往这里记一笔（[start] + 颗数），谁要接在后面就 [whenStarted] 登记，
 * 队列按 `index * STEP_MS` 算该等多久 —— 不用轮询、不用标志位接力。
 *
 * 只算时间，不动窗：窗什么时候飞仍由各自的行窗动画决定。
 */
object EntryQueue {

    /** 相邻两颗的起跑间隔：和大胶囊/小面板共用同一个数 */
    const val STEP_MS: Long = CapsuleEntry.ENTRY_STEP_MS

    private val handler = Handler(Looper.getMainLooper())

    /** 只为日志用：服务启动时挂上 */
    @Volatile var ctx: android.content.Context? = null

    @Volatile private var startedAt = 0L
    @Volatile private var rows = 0
    @Volatile var running = false
        private set
    @Volatile var queued = false
        private set
    /** 每一轮新的大胶囊入场收批都换一代：旧动画迟到的 stop 不能把新一轮清掉 */
    @Volatile var generation: Long = 0L
        private set

    private class Waiter(val cb: (Long) -> Unit)

    private val waiters = ArrayList<Waiter>()

    /** 收批开始：窗已建好、还没起跑。[rowCount] 是这一批真正在屏的颗数 */
    fun beginBatch(rowCount: Int = 0): Long {
        generation++
        queued = true
        running = false
        startedAt = 0L
        rows = rowCount.coerceAtLeast(0)
        // 不清 waiters：保留下来的旧行窗可能还在等新一轮起跑；已摘掉的行由 !added 过滤，
        // 超时回调也会自己退出。清了会让仍有效但被复用的行停在屏外没人放行。
        return generation
    }

    /**
     * 收批期间又接进来一行（4 大是陆续 show 的，不是一次到齐）：
     * 只增不减地把颗数补进队列。否则最早只看到 1 行就 beginBatch(1)，
     * 小面板会按 90ms 抢跑，而不是等第 4 颗后的 360ms。
     */
    fun planRows(rowCount: Int) {
        if (!queued) return
        rows = maxOf(rows, rowCount.coerceAtLeast(0))
    }

    /** 收批结束、主窗真的要飞了；旧批次的 dequeued 不能影响新批次 */
    fun dequeued(gen: Long = generation) {
        if (gen != generation) return
        queued = false
    }

    /** 大胶囊这一刻起跑，这一批共 [rowCount] 颗；返回是否仍是当前批次 */
    fun start(rowCount: Int, gen: Long = generation): Boolean {
        if (gen != generation) return false
        queued = false
        running = true
        startedAt = SystemClock.uptimeMillis()
        rows = rowCount.coerceAtLeast(1)
        // 已经登记等待的，当场按"还差多少毫秒"放行
        val pending = waiters.toList()
        waiters.clear()
        val lead = panelLeadMs()
        pending.forEach { runCatching { it.cb(lead) } }
        IslandTapDiag.recordEvent(
            ctx, "ENTRY", "队列", "EntryQueue",
            "大胶囊起跑 rows=$rows 面板接=${rows * STEP_MS}ms 等待=${pending.size} 代=$generation"
        )
        return true
    }

    fun stop(gen: Long = -1L) {
        if (gen >= 0L && gen != generation) return
        running = false
        queued = false
        startedAt = 0L
        rows = 0
        // 等待者不在这里强放：各自的 700ms 超时会以 0 放行，行窗再用 added/token 判是否还要飞。
        // 这里直接回调会在整组收起途中把行又放出来一次。
    }

    /** 第 [index] 颗相对起跑时刻的延迟（0/90/180…） */
    fun rowDelayMs(index: Int): Long = index.coerceAtLeast(0) * STEP_MS

    /**
     * 小面板第一条应该比"现在"晚多少毫秒：
     * 大胶囊 N 颗跑完后，面板第一条接在第 N*STEP 的位置。
     */
    fun panelLeadMs(): Long {
        if (rows <= 0) return 0L
        val now = SystemClock.uptimeMillis()
        // 收批还没起跑：以"现在"为基准给出整段 N*90；
        // 起跑后：以真实起跑时刻为基准，返回还差多少。
        val base = when {
            running && startedAt > 0L -> startedAt
            queued -> now
            else -> return 0L
        }
        val target = base + rows * STEP_MS
        return (target - now).coerceAtLeast(0L)
    }

    /**
     * 大胶囊一但起跑就回调（参数= 面板该等的毫秒数）；[timeoutMs] 内没起跑按 0 放行。
     * 以前这里是 16ms 轮询 + 700ms 兜底，现在改成一次性登记，省掉每帧唤醒。
     */
    fun whenStarted(timeoutMs: Long, cb: (Long) -> Unit) {
        if (running) {
            cb(panelLeadMs())
            return
        }
        val w = Waiter(cb)
        waiters.add(w)
        handler.postDelayed({
            if (waiters.remove(w)) {
                IslandTapDiag.recordEvent(
                    ctx, "ENTRY", "队列", "EntryQueue",
                    "等待起跑超时 ${timeoutMs}ms → 直接放行"
                )
                cb(0L)
            }
        }, timeoutMs)
    }

    /** 行窗被拆/换批：把还挂着的等待作废，别再往已经没了的行上放 */
    fun cancelWaiters() {
        waiters.clear()
    }
}
