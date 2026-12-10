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

    // 内存缓冲：以前每条事件都要把 prefs 里那 80 条 JSON 全解析一遍、再全序列化写回。
    // 一版快照要打二三十条日志时，主线程就耗在这上面 —— 宿主「建窗排队 791ms」「回执 1.4s」
    // 都是这么来的。现在只往内存里加，1.2 秒落一次盘；诊断页读的也是内存。
    private val buffer = ArrayList<JSONObject>()
    private var bufferLoaded = false
    private var flushScheduled = false
    private var appCtx: Context? = null
    private val flushHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    private fun ensureLoaded(context: Context) {
        if (bufferLoaded) return
        bufferLoaded = true
        appCtx = context.applicationContext ?: context
        runCatching {
            val raw = (appCtx ?: context)
                .getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_TIMELINE, "[]").orEmpty()
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { buffer.add(it) }
            }
        }
    }

    private fun scheduleFlush() {
        if (flushScheduled) return
        flushScheduled = true
        flushHandler.postDelayed({ flushNow() }, 1200L)
    }

    private fun flushNow() {
        synchronized(lock) {
            flushScheduled = false
            val ctx = appCtx ?: return
            runCatching {
                val out = JSONArray()
                buffer.forEach { out.put(it) }
                ctx.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_TIMELINE, out.toString()).apply()
            }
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
        android.util.Log.d(
            "DynamicIsland",
            "链路 ${timeFormat.format(Date(now))} $kind $target [$painter] $detail"
        )
        runCatching {
            synchronized(lock) {
                ensureLoaded(context)
                buffer.add(JSONObject().apply {
                    put("t", now)
                    put("k", kind)
                    put("target", target)
                    put("painter", painter)
                    put("detail", detail)
                })
                while (buffer.size > MAX_EVENTS) buffer.removeAt(0)
                scheduleFlush()
            }
        }
    }

    fun readEvents(context: Context): List<Entry> {
        synchronized(lock) {
            ensureLoaded(context)
            val out = ArrayList<Entry>(buffer.size)
            buffer.forEach { o ->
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
    }

    fun clearEvents(context: Context) {
        synchronized(lock) {
            ensureLoaded(context)
            buffer.clear()
            flushScheduled = false
            runCatching {
                (appCtx ?: context).getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().remove(KEY_TIMELINE).apply()
            }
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
