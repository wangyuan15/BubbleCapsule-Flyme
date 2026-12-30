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
    // dev-846：80 → 160，改一次版本事件多，80 条一眨眼就冲掉了
    private const val MAX_EVENTS = 160
    // dev-846：上个进程的尾巴单独存一份（进程重启时快照，最多这么多条）
    private const val KEY_PREV_TAIL = "tap_diag_prev_tail"
    private const val PREV_TAIL_MAX = 30
    // dev-1015：最近一次入场/退场帧率独立常驻，不受 160 条环形缓冲与最近 24 条展示影响
    private const val KEY_PERF_SNAPSHOT = "tap_diag_perf_snapshot"
    // dev-1023：最近触摸/横屏现场独立落盘。导出诊断时大窗可能已经收起甚至服务刚重启，
    // 只放在内存里会像 dev-1022 16:06 那样只剩“无大胶囊窗”。
    private const val KEY_LAST_TOUCH = "tap_diag_last_touch"
    private const val KEY_LAST_SCENE = "tap_diag_last_scene"
    private val PERF_SLOTS = listOf("大胶囊入场", "大胶囊退场", "小面板入场", "小面板退场")
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    data class Entry(
        val at: Long,
        val kind: String,
        val target: String,
        val painter: String,
        val detail: String,
        val pid: Int = -1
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
        // dev-846：1.2s → 600ms。进程被系统杀掉时最多丢 1.2s 的尾巴，缩到 0.6s
        flushHandler.postDelayed({ flushNow() }, 600L)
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
    /**
     * dev-1022：最近一次真正落到胶囊窗口上的触摸（DOWN/UP/TAP），不依赖 8 条紧凑链路尾部。
     * 用于区分「点按被系统/别的窗截走」和「收到手势但没触发点击」。
     */
    @Volatile private var lastTouchSummary: String? = null
    @Volatile private var lastSceneSummary: String? = null

    // dev-1197 §19.351：横屏拆窗/收窗/转屏短事件环；只存内存，避免高频几何写 SharedPreferences。
    private val landEvents = ArrayDeque<String>()
    private val landEventLock = Any()

    fun noteLandEvent(context: Context?, text: String) {
        if (context != null) ensureLoaded(context)
        val line = "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())} $text"
        synchronized(landEventLock) {
            landEvents.addLast(line.take(520))
            while (landEvents.size > 12) landEvents.removeFirst()
        }
    }

    fun landEventText(): String = synchronized(landEventLock) {
        if (landEvents.isEmpty()) "无" else landEvents.joinToString(" ｜ ")
    }

    fun noteTouch(target: String, text: String) {
        val line = "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())} $target $text"
        lastTouchSummary = line
        persistText(KEY_LAST_TOUCH, line)
    }

    fun noteTouch(context: Context?, target: String, text: String) {
        if (context != null) ensureLoaded(context)
        noteTouch(target, text)
    }

    fun lastTouchText(): String = lastTouchSummary ?: "无"

    fun lastTouchText(context: Context?): String {
        lastTouchSummary?.let { return it }
        if (context != null) {
            val saved = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_TOUCH, null)
            if (!saved.isNullOrBlank()) {
                lastTouchSummary = saved
                return saved
            }
        }
        return "无"
    }

    /** 最近一次仍有窗口时记下的几何/方向现场，窗收起后也能读到。 */
    fun noteScene(context: Context?, text: String) {
        val line = "${SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())} $text"
        lastSceneSummary = line
        if (context != null) ensureLoaded(context)
        persistText(KEY_LAST_SCENE, line)
    }

    fun lastSceneText(context: Context?): String {
        lastSceneSummary?.let { return it }
        if (context != null) {
            val saved = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_SCENE, null)
            if (!saved.isNullOrBlank()) {
                lastSceneSummary = saved
                return saved
            }
        }
        return "无"
    }

    private fun persistText(key: String, value: String) {
        val ctx = appCtx ?: return
        runCatching {
            ctx.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(key, value).apply()
        }
    }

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
                    // dev-846：带 pid，进程重启时才能把上个进程的尾巴挑出来
                    put("pid", android.os.Process.myPid())
                })
                while (buffer.size > MAX_EVENTS) buffer.removeAt(0)
                // dev-1015：帧率事件额外写独立常驻槽；只在动画收尾写一次，不逐帧落盘
                if (kind == "PERF" && target in PERF_SLOTS) {
                    savePerfSnapshot(context.applicationContext ?: context, now, target, painter, detail)
                }
                scheduleFlush()
            }
        }
    }

    /** dev-1015：把最近一条帧率摘要写进独立持久槽，覆盖同类旧值 */
    private fun savePerfSnapshot(
        context: Context,
        at: Long,
        target: String,
        painter: String,
        detail: String
    ) {
        runCatching {
            val prefs = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            val root = runCatching {
                JSONObject(prefs.getString(KEY_PERF_SNAPSHOT, "{}").orEmpty())
            }.getOrElse { JSONObject() }
            root.put(target, JSONObject().apply {
                put("t", at)
                put("k", "PERF")
                put("target", target)
                put("painter", painter)
                put("detail", detail)
                put("pid", android.os.Process.myPid())
            })
            prefs.edit().putString(KEY_PERF_SNAPSHOT, root.toString()).apply()
        }
    }

    /** dev-1015：诊断页「帧率常驻」四类各一条，固定顺序展示 */
    fun formatPerfSnapshot(context: Context): String {
        val prefs = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val root = runCatching {
            JSONObject(prefs.getString(KEY_PERF_SNAPSHOT, "{}").orEmpty())
        }.getOrNull() ?: JSONObject()
        return PERF_SLOTS.joinToString("\n") { slot ->
            val e = root.optJSONObject(slot)
            if (e == null) {
                "  · $slot：无"
            } else {
                val at = e.optLong("t", 0L)
                val time = if (at > 0L) timeFormat.format(Date(at)) else "--:--:--.---"
                val detail = e.optString("detail", "").ifBlank { "（无详情）" }
                "  · $slot：$time ｜ $detail"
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
                        detail = o.optString("detail", ""),
                        pid = o.optInt("pid", -1)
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
                    .edit().remove(KEY_TIMELINE).remove(KEY_PREV_TAIL)
                    .remove(KEY_PERF_SNAPSHOT).remove(KEY_LAST_TOUCH).remove(KEY_LAST_SCENE).apply()
                lastTouchSummary = null
                lastSceneSummary = null
            }
        }
    }

    /**
     * dev-846：进程刚起来时，把上个进程留在 prefs 里的最后几条单独存一份。
     *
     * 以前只有环形缓冲：重启后新进程的事件很快就把旧进程的尾巴冲掉了，
     * 诊断里永远看不到「进程被杀之前最后发生了什么」。现在在 App.onCreate
     * 最早的时机，先把 pid 不是本进程的条目（=上一进程）的最后 PREV_TAIL_MAX
     * 条快照到 KEY_PREV_TAIL，再把它们从缓冲里清掉：本进程的时间线从 0 开始，
     * 上一进程的尾巴在诊断里单独成段。
     */
    fun capturePrevProcess(context: Context?) {
        if (context == null) return
        val app = context.applicationContext ?: context
        val myPid = android.os.Process.myPid()
        runCatching {
            synchronized(lock) {
                ensureLoaded(app)
                if (buffer.isEmpty()) return
                val prev = ArrayList<JSONObject>()
                val mine = ArrayList<JSONObject>()
                buffer.forEach { o ->
                    if (o.optInt("pid", -1) == myPid) mine.add(o) else prev.add(o)
                }
                if (prev.isEmpty()) return
                val tail = prev.takeLast(PREV_TAIL_MAX)
                val out = JSONArray()
                tail.forEach { out.put(it) }
                val snap = JSONObject().apply {
                    put("pid", tail.last().optInt("pid", -1))
                    put("at", System.currentTimeMillis())
                    put("items", out)
                }
                app.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_PREV_TAIL, snap.toString()).apply()
                buffer.clear()
                buffer.addAll(mine)
                flushNow()
            }
        }
    }

    private class PrevTail(val pid: Int, val at: Long, val items: List<Entry>)

    private fun readPrevTail(context: Context): PrevTail? {
        val raw = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PREV_TAIL, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("items") ?: JSONArray()
            val list = ArrayList<Entry>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                list.add(
                    Entry(
                        at = e.optLong("t", 0L),
                        kind = e.optString("k", "?"),
                        target = e.optString("target", ""),
                        painter = e.optString("painter", ""),
                        detail = e.optString("detail", ""),
                        pid = e.optInt("pid", -1)
                    )
                )
            }
            PrevTail(o.optInt("pid", -1), o.optLong("at", 0L), list)
        }.getOrNull()
    }

    private class Merged(
        var first: Long,
        var last: Long,
        var count: Int,
        val kind: String,
        val target: String,
        val painter: String,
        val detail: String
    )

    /** 连续重复（事件+对象+绘制方+细节都一样）合并成一条，末尾标 ×N 和起止时间 */
    private fun merge(items: List<Entry>): List<Merged> {
        val lines = ArrayList<Merged>()
        items.forEach { e ->
            val tail = lines.lastOrNull()
            if (tail != null && tail.kind == e.kind && tail.target == e.target &&
                tail.painter == e.painter && tail.detail == e.detail
            ) {
                tail.count++
                tail.last = e.at
            } else {
                lines.add(Merged(e.at, e.at, 1, e.kind, e.target, e.painter, e.detail))
            }
        }
        return lines
    }

    private fun renderFull(lines: List<Merged>): String = lines.joinToString("\n") { l ->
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

    private fun renderCompact(lines: List<Merged>): String = lines.joinToString("\n") { e ->
        val t = timeFormat.format(Date(e.first))
        val repeat = if (e.count > 1) " ×${e.count}" else ""
        "$t ${e.kind} ${e.target}｜${shortPainter(e.painter)}" +
            (if (e.detail.isNotBlank()) "｜${e.detail}" else "") + repeat
    }

    /**
     * 给诊断页用的时间线。
     *
     * 以前是等宽表格：中文双宽把列挤断，一条事件能折成三四行；大胶囊连发时
     * SHOW/HEIGHT/SCHED 每条都重复一遍，一屏全是同样的字。现在改成：
     * - 连续重复（事件+对象+细节都一样）合成一条，末尾标 `×N` 和起止时间；
     * - 一行一条，绘制方用短名，细节截到 46 字；
     * - 不再画表头分隔线，直接按「时间 事件 对象｜绘制｜细节」读。
     * dev-846：最上面先放「上个进程的最后几条」（进程重启时快照下来的），
     * 本进程的链路从新 pid 开始另算。
     */
    fun formatTimeline(context: Context, limit: Int = 24): String {
        val items = readEvents(context)
        val body = if (items.isEmpty()) "（暂无链路记录）"
        else renderFull(merge(items).takeLast(limit))
        val prev = readPrevTail(context)
        if (prev == null || prev.items.isEmpty()) return body
        return "── 上个进程（pid=${prev.pid}）最后 ${prev.items.size} 条，止于 " +
            timeFormat.format(Date(prev.items.last().at)) + " ──\n" +
            renderFull(merge(prev.items)) + "\n" +
            "── 本进程（pid=${android.os.Process.myPid()}）最近 $limit 条 ──\n" +
            body
    }

    /** 诊断正文里「上个进程最后几条」单独一段（紧凑一行一条） */
    fun formatPrevCompact(context: Context, limit: Int = PREV_TAIL_MAX): String {
        val prev = readPrevTail(context) ?: return "（无：本进程启动时 prefs 里没有上个进程的记录）"
        if (prev.items.isEmpty()) return "（无）"
        return "上个进程 pid=${prev.pid} ｜ 最后 ${prev.items.size} 条 ｜ 止于 " +
            timeFormat.format(Date(prev.items.last().at)) + "\n" +
            renderCompact(merge(prev.items).takeLast(limit))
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
        return renderCompact(merge(items).takeLast(limit))
    }

    /** dev-970：取最近一次下拉触发前后时段（默认 -0.5s ~ +8s）的全部链路，避免被后续事件挤出 8 条尾巴 */
    fun formatAroundPull(context: Context, centerMs: Long,
                         preMs: Long = 2500L, postMs: Long = 10000L, limit: Int = 36): String {
        if (centerMs <= 0L) return "（无下拉记录）"
        // dev-972：剔除 CARRIER/GEOM/TOUCH/ENTRY/BOOT/FGS 这类刷屏项，别把它们挤掉
        // 下拉瞬间的 LiveReserve/FlowerCarrier/DockBus 决策链路
        val noisy = setOf("CARRIER", "GEOM", "TOUCH", "ENTRY", "BOOT", "FGS")
        val items = readEvents(context).filter {
            it.at in (centerMs - preMs)..(centerMs + postMs) && it.kind !in noisy
        }
        if (items.isEmpty()) return "（该时段无链路记录）"
        return renderCompact(merge(items).takeLast(limit))
    }

    fun read(context: Context): String? =
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY, null)
}
