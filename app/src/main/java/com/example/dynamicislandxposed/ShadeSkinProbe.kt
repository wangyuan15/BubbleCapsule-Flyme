package com.example.dynamicislandxposed

import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import java.util.ArrayDeque

/**
 * dev-1071 §19.234：通知中心玻璃化只读探针。
 *
 * 只在 SystemUI 进程记录 Flyme 通知面板 / 通知行背景 / 媒体卡 / 快捷控制中心的
 * 类名、资源 ID 与几何。不替换背景、不改文字颜色、不 hook 点击或动画；
 * 所有遍历都有节点数和主线程时间预算，避免拖垮通知栏。
 */
internal object ShadeSkinProbe {

    private const val MAX_ROOT_REPORTS = 3
    private const val MAX_REPORT_CHARS = 1500

    private val lastScanAt = java.util.WeakHashMap<View, Long>()
    private val reports = LinkedHashMap<String, String>()

    @Volatile
    private var cachedSummary = "未扫描（请在 SystemUI 注入后下拉通知中心/控制中心停留约 2 秒）"

    fun scan(root: View?, windowType: Int) {
        if (root == null || Looper.myLooper() != Looper.getMainLooper()) return
        if (!root.isAttachedToWindow || !root.isShown) return
        if (root.width < 700 || root.height < 900) return

        val now = SystemClock.uptimeMillis()
        val last = lastScanAt[root] ?: 0L
        if (now - last < 1500L) return
        lastScanAt[root] = now

        runCatching {
            val loc = IntArray(2)
            root.getLocationOnScreen(loc)
            val lines = ArrayList<String>(24)
            lines += "窗 ty$windowType ${shortName(root)} ${root.width}x${root.height}@${loc[0]},${loc[1]}"

            val rows = ArrayList<View>(4)
            val media = ArrayList<String>(6)
            val qs = ArrayList<String>(10)
            val seenSpecial = HashSet<String>()

            walkBounded(root, maxDepth = 14, maxNodes = 650, maxMs = 14L) { v, depth ->
                val cn = v.javaClass.name
                val key = "${idName(v)} ${cn}".lowercase()
                val visibleEnough = v.isShown && v.width >= 120 && v.height >= 24

                if (visibleEnough && rows.size < 3 && depth <= 13 && isNotificationRow(cn) &&
                    v.width >= 500 && v.height in 80..900
                ) {
                    rows.add(v)
                }

                if (visibleEnough && media.size < 6 && depth <= 14 && isMediaKey(key)) {
                    addSpecial(media, seenSpecial, v, "媒体")
                }
                if (visibleEnough && qs.size < 10 && depth <= 14 && isQsKey(key)) {
                    addSpecial(qs, seenSpecial, v, "QS")
                }
            }

            if (rows.isEmpty()) {
                lines += "通知行=未命中（当前可能是控制中心/无通知）"
            } else {
                rows.forEachIndexed { index, row -> inspectRow(row, index, lines) }
            }
            if (media.isNotEmpty()) lines += "媒体槽:${media.joinToString(" / ")}"
            if (qs.isNotEmpty()) lines += "控制中心槽:${qs.joinToString(" / ")}"

            val report = lines.joinToString("\n").take(900)
            val mapKey = "$windowType:${root.javaClass.name}"
            synchronized(reports) {
                reports[mapKey] = report
                while (reports.size > MAX_ROOT_REPORTS) {
                    val first = reports.entries.iterator()
                    if (first.hasNext()) {
                        first.next()
                        first.remove()
                    } else {
                        break
                    }
                }
                cachedSummary = "SDK${Build.VERSION.SDK_INT}/${Build.DISPLAY}｜" +
                    reports.values.joinToString(" ‖ ").take(MAX_REPORT_CHARS)
                        .replace('\n', '；')
            }
        }.onFailure {
            cachedSummary = "扫描异常:${it.javaClass.simpleName}:${it.message}".take(300)
        }
    }

    fun summary(): String = cachedSummary

    private fun inspectRow(row: View, index: Int, out: MutableList<String>) {
        val loc = IntArray(2)
        runCatching { row.getLocationOnScreen(loc) }
        out += "行$index ${shortName(row)} id=${idName(row)} " +
            "${row.width}x${row.height}@${loc.getOrNull(0) ?: 0},${loc.getOrNull(1) ?: 0} " +
            "a=${"%.2f".format(row.alpha)}"

        val backgrounds = ArrayList<String>(4)
        val contents = ArrayList<String>(5)
        val seen = HashSet<String>()
        walkBounded(row, maxDepth = 5, maxNodes = 180, maxMs = 7L) { v, _ ->
            val id = idName(v)
            val lowerId = id.lowercase()
            val lowerClass = v.javaClass.simpleName.lowercase()
            val geometry = "${v.width}x${v.height}"
            if (backgrounds.size < 4 && (
                    lowerId.contains("background") ||
                        lowerClass.contains("backgroundview") ||
                        lowerId.endsWith(":bg") ||
                        lowerId.contains("_bg")
                    )
            ) {
                val sig = "$id|$geometry"
                if (seen.add("bg:$sig")) {
                    backgrounds += "${shortName(v)}[$id] $geometry bg=${drawableDesc(v)}"
                }
            }
            if (contents.size < 5 && (
                    lowerId.contains("content") ||
                        lowerId.contains("layout") ||
                        lowerId.contains("media") ||
                        lowerId.contains("player") ||
                        lowerId.contains("action")
                    )
            ) {
                val sig = "$id|$geometry"
                if (seen.add("ct:$sig")) {
                    contents += "${shortName(v)}[$id] $geometry"
                }
            }
        }
        out += "  背景:${if (backgrounds.isEmpty()) "未命中" else backgrounds.joinToString(" / ")}"
        out += "  内容:${if (contents.isEmpty()) "未命中" else contents.joinToString(" / ")}"
    }

    private fun addSpecial(out: MutableList<String>, seen: MutableSet<String>, v: View, tag: String) {
        val id = idName(v)
        val sig = "$tag|${shortName(v)}|$id|${v.width}x${v.height}"
        if (!seen.add(sig)) return
        out += "${shortName(v)}[$id]${v.width}x${v.height}"
    }

    private fun isNotificationRow(className: String): Boolean =
        className.contains("ExpandableNotificationRow") ||
            className.contains("NotificationRowView") ||
            className.endsWith(".NotificationRow")

    private fun isMediaKey(key: String): Boolean =
        key.contains("media_carousel") ||
            key.contains("media_hierarchy") ||
            key.contains("media_player") ||
            key.contains("playback") ||
            key.contains("media_control") ||
            key.contains("qs_media") ||
            (key.contains("media") && (key.contains("player") || key.contains("container") || key.contains("view")))

    private fun isQsKey(key: String): Boolean =
        key.contains("qs_panel") ||
            key.contains("qs_container") ||
            key.contains("quick_settings") ||
            key.contains("control_center") ||
            key.contains("controlcenter") ||
            key.contains("control_panel") ||
            key.contains("brightness_slider") ||
            key.contains("brightness_view") ||
            key.contains("volume_panel") ||
            key.contains("qs_tile")

    private fun drawableDesc(v: View): String {
        val d = v.background ?: return "无"
        val name = d.javaClass.name.substringAfterLast('.')
        return if (d is ColorDrawable) {
            "$name#${Integer.toHexString(d.color)}"
        } else {
            name
        }
    }

    private fun idName(v: View): String {
        val id = v.id
        if (id == View.NO_ID) return "no-id"
        return runCatching {
            val res = v.resources
            "${res.getResourcePackageName(id)}:${res.getResourceEntryName(id)}"
        }.getOrElse { "id=0x${Integer.toHexString(id)}" }
    }

    private fun shortName(v: View): String =
        v.javaClass.simpleName.ifBlank { v.javaClass.name.substringAfterLast('.') }

    private inline fun walkBounded(
        root: View,
        maxDepth: Int,
        maxNodes: Int,
        maxMs: Long,
        block: (View, Int) -> Unit
    ) {
        val stack = ArrayDeque<Pair<View, Int>>()
        stack.addLast(root to 0)
        var nodes = 0
        val deadline = SystemClock.uptimeMillis() + maxMs
        while (stack.isNotEmpty() && nodes < maxNodes && SystemClock.uptimeMillis() < deadline) {
            val (v, depth) = stack.removeLast()
            nodes++
            block(v, depth)
            if (depth >= maxDepth || v !is ViewGroup) continue
            for (i in v.childCount - 1 downTo 0) {
                v.getChildAt(i)?.let { stack.addLast(it to depth + 1) }
            }
        }
    }
}
