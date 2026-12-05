package com.example.dynamicislandxposed

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 胶囊事件链路。
 *
 * record() 只保留最近一条人话；recordEvent() 把「谁弹出、什么时间收、谁在画、
 * 点击后有没有自动换下一条」串成一条可读的时间线，诊断页直接展示。
 */
object IslandTapDiag {

    private const val KEY = "tap_diag"
    private const val KEY_TIMELINE = "tap_diag_timeline"
    private const val MAX_EVENTS = 80
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    data class Entry(
        val at: Long,
        val kind: String,
        val target: String,
        val painter: String,
        val detail: String
    )

    fun record(context: Context?, message: String) {
        if (context == null) return
        val stamp = timeFormat.format(Date())
        val line = "$stamp $message"
        android.util.Log.d("DynamicIsland", line)
        runCatching {
            context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY, line).apply()
        }
    }

    /**
     * 记录一条链路事件。kind 建议：
     * SHOW / HIDE / CLICK / TIMER / REMOVE / EXPAND / FALLBACK
     * painter 就是这次真正负责绘画的组件名。
     */
    fun recordEvent(
        context: Context?,
        kind: String,
        target: String,
        painter: String,
        detail: String = ""
    ) {
        if (context == null) return
        val now = System.currentTimeMillis()
        val entry = Entry(now, kind, target, painter, detail)
        android.util.Log.d(
            "DynamicIsland",
            "链路 ${timeFormat.format(Date(now))} $kind $target [$painter] $detail"
        )
        runCatching {
            synchronized(lock) {
                val prefs = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                val array = runCatching {
                    JSONArray(prefs.getString(KEY_TIMELINE, "[]").orEmpty())
                }.getOrElse { JSONArray() }
                val arr = ArrayList<JSONObject>()
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { arr.add(it) }
                }
                arr.add(JSONObject().apply {
                    put("t", now)
                    put("k", kind)
                    put("target", target)
                    put("painter", painter)
                    put("detail", detail)
                })
                while (arr.size > MAX_EVENTS) arr.removeAt(0)
                val out = JSONArray()
                arr.forEach { out.put(it) }
                prefs.edit().putString(KEY_TIMELINE, out.toString()).apply()
            }
        }
    }

    fun readEvents(context: Context): List<Entry> {
        val raw = runCatching {
            context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_TIMELINE, "[]").orEmpty()
        }.getOrDefault("[]")
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            out.add(
                Entry(
                    at = o.optLong("t", 0L),
                    kind = o.optString("k", "?"),
                    target = o.optString("target", ""),
                    painter = o.optString("painter", ""),
                    detail = o.optString("detail", "")
                )
            )
        }
        return out
    }

    fun clearEvents(context: Context) {
        runCatching {
            context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().remove(KEY_TIMELINE).apply()
        }
    }

    /**
     * 给诊断页用的时间线。
     *
     * 以前是等宽表格：中文双宽把列挤断，一条事件能折成三四行；大胶囊连发时
     * SHOW/HEIGHT/SCHED 每条都重复一遍，一屏全是同样的字。现在改成：
     * - 连续重复（事件+对象+细节都一样）合成一条，末尾标 `×N` 和起止时间；
     * - 一行一条，绘制方用短名，细节截到 46 字；
     * - 不再画表头分隔线，直接按「时间 事件 对象｜绘制｜细节」读。
     */
    fun formatTimeline(context: Context, limit: Int = 24): String {
        val items = readEvents(context)
        if (items.isEmpty()) return "（暂无链路记录）"
        data class Line(
            var first: Long,
            var last: Long,
            var count: Int,
            val kind: String,
            val target: String,
            val painter: String,
            val detail: String
        )
        val lines = ArrayList<Line>()
        items.forEach { e ->
            val tail = lines.lastOrNull()
            if (tail != null && tail.kind == e.kind && tail.target == e.target &&
                tail.painter == e.painter && tail.detail == e.detail
            ) {
                tail.count++
                tail.last = e.at
            } else {
                lines.add(Line(e.at, e.at, 1, e.kind, e.target, e.painter, e.detail))
            }
        }
        return lines.takeLast(limit).joinToString("\n") { l ->
            val time = timeFormat.format(Date(l.first))
            val repeat = if (l.count > 1) {
                " ×${l.count}（${timeFormat.format(Date(l.last))}）"
            } else ""
            buildString {
                append(time).append(' ')
                append(l.kind.padEnd(6).take(6)).append(' ')
                append(l.target.take(12)).append('｜')
                append(shortPainter(l.painter))
                if (l.detail.isNotBlank()) append("｜").append(l.detail.take(46))
                append(repeat)
            }
        }
    }

    /** 绘制方短名：诊断里只关心「谁在画」，全类名会把一行挤满 */
    private fun shortPainter(painter: String): String = when (painter) {
        "MediaIslandView" -> "大胶囊"
        "BigCapsulePanelHost" -> "大胶囊/宿主"
        "AppRowPanel" -> "API行窗"
        "InboxPanelView", "InboxPanel" -> "注入面板"
        "HostInboxPanel" -> "宿主面板"
        "IslandView" -> "岛窗"
        "CapsuleCountdown" -> "整组计时"
        "DockBus" -> "DockBus"
        else -> painter.take(14)
    }

    /** 诊断页内嵌用的紧凑格式：一行一条，连续重复合并成 ×N */
    fun formatCompact(context: Context, limit: Int = 8): String {
        val items = readEvents(context)
        if (items.isEmpty()) return "（暂无链路记录）"
        data class Line(
            var first: Long,
            var last: Long,
            var count: Int,
            val kind: String,
            val target: String,
            val painter: String,
            val detail: String
        )
        val lines = ArrayList<Line>()
        items.forEach { e ->
            val tail = lines.lastOrNull()
            if (tail != null && tail.kind == e.kind && tail.target == e.target &&
                tail.painter == e.painter && tail.detail == e.detail
            ) {
                tail.count++
                tail.last = e.at
            } else {
                lines.add(Line(e.at, e.at, 1, e.kind, e.target, e.painter, e.detail))
            }
        }
        return lines.takeLast(limit).joinToString("\n") { e ->
            val t = timeFormat.format(Date(e.first))
            val repeat = if (e.count > 1) " ×${e.count}" else ""
            "$t ${e.kind} ${e.target}｜${shortPainter(e.painter)}" +
                (if (e.detail.isNotBlank()) "｜${e.detail}" else "") + repeat
        }
    }

    fun read(context: Context): String? =
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY, null)
}
