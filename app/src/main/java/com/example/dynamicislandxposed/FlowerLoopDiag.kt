package com.example.dynamicislandxposed

import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * dev-1332a：花盘/宿主大胶囊“收起后又展开”的进程内冻结时间线。
 *
 * 只记录状态切换和实际动作，不参与任何显隐决策；同一 dedupeKey 在短时间内重复时合并计数，
 * 避免一次 hostFlower 内多个 setter 触发的同分支刷新把诊断刷爆。
 */
object FlowerLoopDiag {
    private const val MAX_EVENTS = 30
    private const val MAX_DETAIL = 96

    private class Event(
        var wall: String,
        var uptimeMs: Long,
        val source: String,
        val action: String,
        var detail: String,
        val dedupeKey: String,
        var repeatCount: Int = 1,
        var lastWall: String = wall
    )

    private val lock = Any()
    private val events = ArrayDeque<Event>(MAX_EVENTS)

    fun event(
        source: String,
        action: String,
        detail: String = "",
        dedupeMs: Long = 350L,
        dedupeKey: String? = null
    ) {
        val now = SystemClock.uptimeMillis()
        val wall = wallTime()
        val safeDetail = detail.replace('\n', ' ').replace('｜', '/').take(MAX_DETAIL)
        val key = dedupeKey ?: "$source/$action/$safeDetail"
        synchronized(lock) {
            val last = events.lastOrNull()
            if (last != null &&
                now - last.uptimeMs in 0..dedupeMs &&
                last.dedupeKey == key
            ) {
                last.uptimeMs = now
                last.lastWall = wall
                last.repeatCount++
                if (safeDetail.isNotBlank()) last.detail = safeDetail
                return
            }
            events.addLast(Event(wall, now, source, action, safeDetail, key, lastWall = wall))
            while (events.size > MAX_EVENTS) events.removeFirst()
        }
    }

    fun summary(limit: Int = 10): String {
        synchronized(lock) {
            if (events.isEmpty()) return "无"
            return events.takeLast(limit).joinToString(" ") { e ->
                val time = if (e.repeatCount > 1) "${e.wall}-${e.lastWall}" else e.wall
                val tail = if (e.detail.isBlank()) "" else " ${e.detail}"
                val times = if (e.repeatCount > 1) "×${e.repeatCount}" else ""
                "[$time ${e.source} ${e.action}${tail}${times}]"
            }
        }
    }

    private fun wallTime(): String =
        SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())
}
