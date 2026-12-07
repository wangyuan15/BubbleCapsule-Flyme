package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock

/**
 * 胶囊重叠自检（**只观测，不改变任何布局/动画**）。
 *
 * 每个窗在落位时把「我是谁、我在 y、我多高」报进来，这里两两比一次纵向交叠。
 * 交叠超过 [MIN_OVERLAP_PX] 就打一条 `OVERLAP a↔b dy=… 交叠=…px`。
 *
 * 为什么要它：入场顺序、90ms 流水这些是「时间」问题，
 * 而 `槽位重排 423 → 247（回读=423 未生效）` 那种是「空间」问题 ——
 * 时序全对，行照样会落在别人槽位上压住。先把真实交叠抓出来，再决定修几何还是上布局仲裁。
 */
object CapsuleOverlapProbe {

    /** 纵向交叠超过这个值才算「压住了」：2~3px 是窗口内边距/阴影的抖动，不算 */
    private const val MIN_OVERLAP_PX = 6

    /** 同两扇窗的告警间隔：一直叠着也只每 800ms 记一条，别刷爆 80 条环形日志 */
    private const val SAME_PAIR_QUIET_MS = 800L

    /** 超过这么久没再报到的窗视为已消失（300ms 心跳下足够） */
    private const val STALE_MS = 700L

    private data class Box(
        val owner: String,
        val key: String,
        val y: Int,
        val h: Int,
        val at: Long
    ) {
        val label: String get() = if (key.isEmpty()) owner else "$owner·$key"
    }

    private val boxes = LinkedHashMap<String, Box>()
    private val lastLog = HashMap<String, Long>()

    @Volatile
    private var ctx: Context? = null

    fun install(context: Context) {
        ctx = context.applicationContext ?: context
    }

    /** 一扇窗落位/改高时调一次；key 传窗的稳定标识（行标签或 item key） */
    fun report(owner: String, key: String, y: Int, h: Int) {
        if (y == Int.MIN_VALUE || h <= 0) return
        boxes["$owner/$key"] = Box(owner, key, y, h, SystemClock.uptimeMillis())
        check("落位")
    }

    fun forget(owner: String, key: String) {
        boxes.remove("$owner/$key")
    }

    private fun prune(now: Long) {
        val it = boxes.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.at > STALE_MS) it.remove()
        }
    }

    /** 立刻比一次；tag 只进日志，方便知道是哪条路径触发 */
    fun check(tag: String) {
        val now = SystemClock.uptimeMillis()
        prune(now)
        val list = boxes.values.toList()
        if (list.size < 2) return
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                val a = list[i]
                val b = list[j]
                val overlap = minOf(a.y + a.h, b.y + b.h) - maxOf(a.y, b.y)
                if (overlap <= MIN_OVERLAP_PX) continue
                val pairKey = if (a.label <= b.label) "${a.label}|${b.label}" else "${b.label}|${a.label}"
                val last = lastLog[pairKey] ?: 0L
                if (now - last < SAME_PAIR_QUIET_MS) continue
                lastLog[pairKey] = now
                IslandTapDiag.recordEvent(
                    ctx, "OVERLAP", a.label, "Probe",
                    "与 ${b.label} 交叠=${overlap}px " +
                        "a=[y=${a.y} h=${a.h}] b=[y=${b.y} h=${b.h}] 触发=$tag"
                )
            }
        }
    }
}
