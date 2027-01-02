package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock

/**
 * dev-1358 §19.529：宿主逐行区域「系统侧实际持有」只读探针。
 *
 * SurfaceControl 只有 setBlurRegions 没有 getter，Java 层读不回 SF 当前挂的区域；
 * 唯一能核对的办法是用 root 抓一次 `dumpsys SurfaceFlinger`，按我们小面板窗口的图层名
 * （LayoutParams.title = bubblecapsule_panel）找到它的 layer 块，看里面 blurRegions /
 * backgroundBlurRadius 行到底写了什么坐标。
 *
 * dev-1360 §19.531：把 `blurRegions { ... }` 整块抓出、layer 块扫到下一条 Layer 头、
 * 触发改为任意逐行心跳。
 *
 * dev-1361 §19.532（只读修探针）：
 * - dev-1360 的区块提取误把 `color{< 0, 0, 0, 1 >} blurRegions.size()=N` 这行当成块开头
 *   （行里同时有 `{` 和 blurRegions 字样），只抓到颜色值。改为精确匹配 `blurRegions {`
 *   开头标记；抓不到配对块时，原样带 size 行之后 14 行，保证看得到 Flyme 的真实 dump 格式。
 * - App 进程的 [RowBlurRegions] 与宿主 SystemUI 不是同一进程，applyCount/lastApplyRects
 *   在 App 侧恒为 0/空（dev-1360 实测 `apply#0 区=`）。改为从触发本次探针的宿主心跳原文
 *   解析 `次/清次/根屏/lp/屏区/末区/跨/帧`，与 SF 区块同条对照。
 *
 * dev-1362 §19.533（只读诊断增强）：
 * - 几何摘要从「第一条 crop 行」扩为全部 geom、crop、sourceCrop、composition 行（≤700 字）；
 * - 宿主对照补 移/签/根高/首行 t/a/裁；
 * - 触发原因区分定时心跳与删行/移窗「运动帧」（App 侧仍 5s 冷却）。
 *
 * 只在 App 进程里跑（宿主 SystemUI 进程碰 su 有被杀记录，dev-727），后台线程 + 超时 + 冷却，
 * 结果写进 [text]，诊断页带出来。
 */
object SfBlurProbe {

    @Volatile
    var text: String = "未跑"
        private set

    @Volatile
    private var running = false

    @Volatile
    private var lastAt = 0L

    @Volatile
    var runs: Long = 0
        private set

    private const val COOLDOWN_MS = 5_000L
    private const val BLOCK_SCAN_MAX = 400
    private const val REGION_BLOCK_MAX_LINES = 48
    private const val REGION_BLOCK_TEXT_MAX = 1100
    private const val RAW_TAIL_LINES = 14

    /**
     * 收到宿主逐行心跳时调用；5 秒冷却，避免补刷心跳连发把 dumpsys 打满。
     * @param hostHeartbeat 触发本次探针的宿主心跳原文（App 侧 RowBlurRegions 无宿主计数）
     */
    fun request(context: Context, reason: String, hostHeartbeat: String? = null) {
        val now = SystemClock.elapsedRealtime()
        if (running || now - lastAt < COOLDOWN_MS) return
        running = true
        lastAt = now
        val host = parseHostHeartbeat(hostHeartbeat)
        Thread({
            val t0 = SystemClock.elapsedRealtime()
            val res = runCatching { probe() }.getOrElse { "失败:" + (it.message ?: it.javaClass.simpleName) }
            val cost = SystemClock.elapsedRealtime() - t0
            runs++
            text = "$res || $host 耗=${cost}ms 因=$reason"
            runCatching {
                val app = context.applicationContext ?: context
                IslandTapDiag.recordEvent(app, "SFBLUR", "系统模糊探针", "SfBlurProbe", text.take(500))
            }
            running = false
        }, "sf-blur-probe").start()
    }

    /** 从宿主 `逐行心跳(...)` 原文抽对照字段；抽不到就明确标无，不再显示误导性的 apply#0。 */
    private fun parseHostHeartbeat(src0: String?): String {
        if (src0.isNullOrBlank()) return "宿主[无心跳原文]"
        val src = src0.replace('\n', ' ')
        val out = ArrayList<String>()
        Regex("心跳\\((\\d+)ms,([^)]*)\\)").find(src)?.let { m ->
            out += "${m.groupValues[1]}ms/${m.groupValues[2].take(8)}"
        }
        fun pick(pattern: String, label: String, max: Int = 60) {
            Regex(pattern).find(src)?.groupValues?.getOrNull(1)?.take(max)?.let { out += "$label$it" }
        }
        pick("(\\d+)行", "行", 6)
        pick(" 移=(\\d+)", "移", 4)
        Regex("(同签|变签|空签|空行)").find(src)?.let { out += "签${it.value}" }
        pick(" 次=(\\d+)", "次", 10)
        pick(" 清次=(\\d+)", "清", 10)
        pick("跨窗=(\\d+)", "跨", 4)
        pick(" 帧=([^ ]+)", "帧", 18)
        pick(" 根屏=([-0-9,]+)", "屏", 24)
        pick(" 根=\\d+x(\\d+)", "根高", 8)
        pick(" lp=([^ ]+)", "lp", 24)
        pick("屏区=\\[([^\\]]*)\\]", "屏区[", 110)
        pick("末区=\\[([^\\]]*)\\]", "末区[", 110)
        // dev-1362 §19.533：运动帧首行 translationY/alpha/裁剪尺寸（心跳 ｜ 后第一段）
        val seg = src.substringAfter('｜', "").take(220)
        if (seg.isNotBlank()) {
            Regex("t(-?\\d+),(-?\\d+)").find(seg)?.let { m ->
                out += "t${m.groupValues[1]},${m.groupValues[2]}"
            }
            Regex("a([0-9]\\.?[0-9]*)").find(seg)?.let { m -> out += "a${m.groupValues[1]}" }
            Regex("裁([0-9]+x[0-9]+|-)").find(seg)?.let { m -> out += "裁${m.groupValues[1]}" }
        }
        return if (out.isEmpty()) "宿主[非心跳:${src.take(40)}]"
        else "宿主[" + out.joinToString(" ") + "]"
    }

    private fun probe(): String {
        val out = RootShell.run("dumpsys SurfaceFlinger 2>/dev/null", 8_000L).output
        if (out.isBlank()) return "dumpsys 无输出"
        val lines = out.lines()
        val key = "bubblecapsule"
        var nameIdx = lines.indexOfFirst { it.contains("bubblecapsule_panel", true) }
        if (nameIdx < 0) nameIdx = lines.indexOfFirst { it.contains(key, true) }
        val blurAll = lines.filter {
            it.contains("blurRegion", true) || it.contains("backgroundBlurRadius", true)
        }
        val allPart = if (blurAll.isEmpty()) "全库blur行=0"
        else "全库blur行=${blurAll.size} 例:" + blurAll.take(2).joinToString(" ; ") { it.trim().take(70) }
        if (nameIdx < 0) return "未见$key 图层 | $allPart"

        // 块边界：到下一条 Layer [..] 头为止，最长 400 行
        val layerHead = Regex("""^\s*Layer \[\d+] """)
        var end = minOf(lines.size, nameIdx + BLOCK_SCAN_MAX)
        for (i in nameIdx + 1 until end) {
            if (layerHead.containsMatchIn(lines[i])) { end = i; break }
        }
        val block = lines.subList(nameIdx, end)

        val sizeVal = Regex("""blurRegions\.size\(\)=(\d+)""")
            .find(block.joinToString("\n"))?.groupValues?.get(1)

        // dev-1361：精确找 `blurRegions {` 块开头（不能用“同行有 { 和 blurRegions”，
        // 否则会命中 `color{...} blurRegions.size()=N`）。
        val openIdx = block.indexOfFirst { Regex("""blurRegions\s*\{""").containsMatchIn(it) }
        val sizeIdx = block.indexOfFirst { it.contains("blurRegions.size()", true) }

        val regionText = extractRegionBlock(block, openIdx, sizeIdx)
        // dev-1362 §19.533：移窗/补位动画期核对 SF 实际 crop、layer 变换与合成类型。
        // 旧版只摘第一条含 crop 的行（dev-1361 只看到 geomUsesSourceCrop 等零散两行），
        // 现在把常见 geom 状态行按 dump 顺序去重摘全，总长限 700。
        val geomKeys = listOf(
            "geomLayerBounds", "geomContentCrop", "geomCrop", "geomLayerTransform",
            "geomParentTransform", "geomBufferTransform", "geomUsesSourceCrop",
            "geomBufferUsesDisplayInverseTransform", "sourceCrop", "composition type",
            "isSecure", "geomLayerTransformHint"
        )
        val geomText = block.asSequence()
            .map { it.trim().replace(Regex("\\s+"), " ") }
            .filter { s -> s.length <= 240 && geomKeys.any { s.contains(it, true) } }
            .distinct()
            .take(14)
            .joinToString(" ; ")
            .take(700)

        val blurRows = block.filter { it.contains("blur", true) }
            .map { it.trim().replace(Regex("\\s+"), " ") }.distinct()
        val blurText = blurRows.joinToString(" ; ")

        val nameLine = lines[nameIdx].trim().take(100)
        return "区数=${sizeVal ?: "-"}" +
            " 区块[$regionText]" +
            (if (geomText.isNotBlank()) " 几何[$geomText]" else "") +
            " | 层[$nameLine] 层块${block.size}行 blur${blurRows.size}:" + blurText.take(300) +
            " | $allPart"
    }

    /**
     * 优先按花括号配对抓 `blurRegions { ... }`；抓不到或内容里没有数值时，
     * 原样返回 size/开头标记之后的 [RAW_TAIL_LINES] 行（压缩空白、去重、去纯括号行），
     * 保证不同 ROM 的 dump 格式都能在诊断里看到。
     */
    private fun extractRegionBlock(block: List<String>, openIdx: Int, sizeIdx: Int): String {
        val collected = ArrayList<String>()
        if (openIdx >= 0) {
            val opener = block[openIdx]
            val afterBrace = opener.substringAfter("{", "")
            val head = afterBrace.substringBeforeLast("}").trim()
            if (head.isNotBlank()) collected += head
            var depth = 1 +
                Regex("\\{").findAll(afterBrace).count() -
                Regex("\\}").findAll(afterBrace).count()
            var i = openIdx + 1
            while (i < block.size && collected.size < REGION_BLOCK_MAX_LINES) {
                val raw = block[i]
                val ln = raw.trim()
                if (ln.isNotBlank() && ln !in setOf("}", "{", "};")) collected += ln
                depth += Regex("\\{").findAll(raw).count() - Regex("\\}").findAll(raw).count()
                i++
                if (depth <= 0) break
                if (ln.startsWith("Layer [")) break
            }
        }
        var text = compressBlock(collected)
        val hasNumbers = Regex("-?\\d+(?:\\.\\d+)?").containsMatchIn(text) &&
            Regex("-?\\d+(?:\\.\\d+)?").findAll(text).count() >= 3
        if (text.isBlank() || !hasNumbers) {
            val from = maxOf(openIdx, sizeIdx)
            if (from >= 0) {
                val tail = block.subList(from + 1, minOf(block.size, from + 1 + RAW_TAIL_LINES))
                    .filter { it.isNotBlank() }
                val tailText = compressBlock(tail)
                if (tailText.isNotBlank()) {
                    text = if (text.isBlank()) "尾:$tailText" else "$text ‖尾:$tailText"
                }
            }
        }
        return text.ifBlank { "无内容" }.take(REGION_BLOCK_TEXT_MAX)
    }

    private fun compressBlock(raw: List<String>): String {
        val cleaned = ArrayList<String>()
        for (ln0 in raw) {
            val s = ln0.replace(Regex("\\s+"), " ").trim().take(110)
            if (s.isEmpty() || s in setOf("}", "{", "};")) continue
            if (cleaned.isNotEmpty() && cleaned.last() == s) continue
            cleaned += s
        }
        return cleaned.joinToString(" ; ").take(REGION_BLOCK_TEXT_MAX)
    }
}
