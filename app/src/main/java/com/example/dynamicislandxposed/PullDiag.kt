package com.example.dynamicislandxposed

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * dev-1333：下拉判定只读取证环。
 *
 * 只记录「原始窗状态 / 探针翻转 / topPulled 翻转 / rootPeek 起止」这些时刻，
 * 不参与任何放行、隐藏、绘制或守护决策。App 进程与 SystemUI 宿主进程各有一份，
 * 诊断页分别输出，便于用毫秒级时间戳对齐用户横屏 3 次下拉的截图。
 */
object PullDiag {

    private const val MAX = 260
    private const val MAX_MSG = 300

    private data class Entry(val at: Long, val tag: String, val sub: String, val msg: String)

    private val ring = ArrayDeque<Entry>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    private var lastKey = ""
    private var lastAt = 0L

    @Synchronized
    fun event(tag: String, sub: String, msg: String, dedupeMs: Long = 0L, key: String? = null) {
        val now = System.currentTimeMillis()
        val k = key ?: "$tag/$sub|$msg"
        if (dedupeMs > 0L && k == lastKey && now - lastAt < dedupeMs) return
        lastKey = k
        lastAt = now
        val clean = msg.replace('｜', '/').replace('\n', ' ').take(MAX_MSG)
        ring.addLast(Entry(now, tag, sub, clean))
        while (ring.size > MAX) ring.removeFirst()
    }

    @Synchronized
    fun summary(limit: Int = 120): String {
        if (ring.isEmpty()) return "无"
        val list = if (ring.size <= limit) ring.toList() else ring.toList().takeLast(limit)
        return list.joinToString(" ") { e ->
            "[${fmt.format(Date(e.at))} ${e.tag}/${e.sub} ${e.msg}]"
        }
    }

    @Synchronized
    fun clear() {
        ring.clear()
        lastKey = ""
        lastAt = 0L
    }
}
