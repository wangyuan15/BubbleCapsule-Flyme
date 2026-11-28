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
     * 给诊断页用的定宽表。Chinese 字符宽度不完全等宽，但按列看已经足够判断顺序。
     */
    fun formatTimeline(context: Context, limit: Int = 24): String {
        val items = readEvents(context).takeLast(limit)
        if (items.isEmpty()) return "（暂无链路记录）"
        val sb = StringBuilder()
        sb.append("时间          │事件     │对象           │绘制/动作              │备注\n")
        items.forEach { e ->
            val t = timeFormat.format(Date(e.at))
            val kind = e.kind.padEnd(8).take(8)
            val target = e.target.padEnd(14).take(14)
            val painter = e.painter.padEnd(22).take(22)
            sb.append(t).append(" │")
                .append(kind).append(" │")
                .append(target).append(" │")
                .append(painter).append(" │")
                .append(e.detail.take(40))
                .append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** 诊断页内嵌用的紧凑格式：一行一条，不用等宽列，避免中文把表格挤断 */
    fun formatCompact(context: Context, limit: Int = 8): String {
        val items = readEvents(context).takeLast(limit)
        if (items.isEmpty()) return "（暂无链路记录）"
        return items.joinToString("\n") { e ->
            val t = timeFormat.format(Date(e.at))
            "$t ${e.kind} ${e.target}｜${e.painter}" +
                (if (e.detail.isNotBlank()) "｜${e.detail}" else "")
        }
    }

    fun read(context: Context): String? =
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY, null)
}
