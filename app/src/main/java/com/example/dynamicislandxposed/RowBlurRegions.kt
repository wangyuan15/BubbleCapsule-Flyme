package com.example.dynamicislandxposed

import android.view.SurfaceControl
import android.view.View
import android.view.Window

/**
 * 逐行圆角模糊区域（dev-46）。
 *
 * 系统给的整窗模糊只能糊一个矩形，四行堆在一起就是一块板。SurfaceFlinger 的 layer
 * 其实支持「一组圆角矩形模糊区域」（`Transaction#setBlurRegions`），把每行自己的胶囊矩形
 * 喂进去，一扇窗也能糊成几个各自独立的胶囊 —— 不用真的拆成四扇窗。
 *
 * 两个前提，dev-44/45 的真机 dump 已经证实：
 * 1) 这些方法在 App 进程被隐藏 API 策略过滤（`methods` 里根本看不到），
 *    只有注入进程（SystemUI）才拿得到 —— 所以这段只能在宿主里跑，不能拿 App 进程的结论当准。
 * 2) 区域坐标是「本窗 Surface 本地坐标」（1.05.16 口径；dev-1347 §19.518 横屏整体退回 1.05.16）：
 *    横竖屏统一用 getLocationInWindow 相对内容根换算，横向夹进 [0, root.width]，纵向不夹；
 *    不再按显示旋转切屏幕坐标。区域圆角恒取 min(w,h)/2 胶囊形。
 *
 * 失败不影响别的：返回原因写进 [lastResult]，诊断页能看到；窗级模糊由调用方决定要不要退。
 */
object RowBlurRegions {

    /** 最近一次下发结果（诊断用） */
    @Volatile
    var lastResult: String = "还没跑"

    // dev-1353 §19.524：只读心跳用的下发计数/时间戳，不参与任何模糊判定。
    @Volatile var applyCount: Long = 0
        private set
    @Volatile var lastApplyAt: Long = 0L
        private set
    @Volatile var lastApplyTag: String = ""
        private set
    @Volatile var lastApplyReason: String = ""
        private set
    @Volatile var clearCount: Long = 0
        private set
    @Volatile var lastClearAt: Long = 0L
        private set
    /** dev-1362 §19.533：最近一次 clearOn 的调用来源（摘窗/无可见行/开关关…），只读诊断 */
    @Volatile var lastClearReason: String = ""
        private set
    @Volatile var lastApplySig: String = ""
        private set
    @Volatile var lastApplyRects: String = ""
        private set
    /** dev-1358 §19.529：最近一次下发区域换算到屏幕坐标（本地 + 根屏），只读诊断用 */
    @Volatile var lastApplyScreenRects: String = ""
        private set

    /** dev-1355 §19.526：只读预测「如果此刻下发，坐标会是什么」，不触碰 SurfaceControl。 */
    fun peekCurrentPlanText(
        root: View?,
        rows: List<View>,
        radiusScale: Float = 1f,
        maxRadiusDp: Float = Float.MAX_VALUE,
        regionAlpha: Float = 1f,
        rowAlphas: List<Float>? = null,
        bigCapsule: Boolean = false
    ): String {
        if (root == null || root.width <= 0 || root.height <= 0) return "无根"
        if (rows.isEmpty()) return "无行"
        return runCatching {
            val p = planRegions(root, rows, radiusScale, maxRadiusDp, regionAlpha, rowAlphas, bigCapsule)
            val sig = p.sig.hashCode().toUInt().toString(16).take(8)
            "签=$sig 区=${p.rects.joinToString(" ")}"
        }.getOrElse { "失败:${it.javaClass.simpleName}" }
    }

    // dev-1355 §19.526：只冻结诊断时间线，不参与任何模糊判定。
    private const val DIAG_EVENT_MAX = 80
    private const val HEARTBEAT_HISTORY_MAX = 8
    private val diagEvents = ArrayDeque<String>()
    private val heartbeatHistory = ArrayDeque<String>()

    private fun diagNow() = android.os.SystemClock.uptimeMillis()

    @Synchronized
    fun recordEvent(kind: String, msg: String) {
        diagEvents.addLast("${diagNow()} $kind ${msg.take(180)}")
        while (diagEvents.size > DIAG_EVENT_MAX) diagEvents.removeFirst()
    }

    @Synchronized
    fun recordHeartbeat(line: String) {
        heartbeatHistory.addLast("${diagNow()} ${line.take(720)}")
        while (heartbeatHistory.size > HEARTBEAT_HISTORY_MAX) heartbeatHistory.removeFirst()
    }

    private fun diagEventSummary(): String = synchronized(diagEvents) {
        diagEvents.takeLast(28).joinToString(" / ") { it.take(150) }
    }

    private fun heartbeatSummary(): String = synchronized(heartbeatHistory) {
        heartbeatHistory.toList().joinToString(" ｜ ") { it.take(760) }
    }

    private fun pickField(src: String, pattern: String, label: String, maxLen: Int = 80): String {
        val v = Regex(pattern).find(src)?.groupValues?.drop(1)
            ?.joinToString("/") { it.orEmpty() }
            ?.take(maxLen)
            .orEmpty()
        return if (v.isBlank()) "" else "$label$v"
    }

    /** dev-1358 §19.529：精简尾史心跳压到约 160 字，去掉逐行长文本；带 屏区/跨窗/帧源帧龄/lp。 */
    private fun compactHeartbeat(line: String): String {
        val src = line.trim()
        val parts = ArrayList<String>()
        Regex("心跳\\((\\d+)ms,([^)]*)\\)").find(src)?.let { m ->
            parts += "${m.groupValues[1]}ms/${m.groupValues[2].take(10)}"
        }
        parts += pickField(src, "(\\d+)行", "行", 8)
        parts += pickField(src, " 移=(\\d+)", "移", 4)
        parts += pickField(src, " (同签|变签|空签|空行)(?: |$)", "签", 8)
        // dev-1363 §19.534：行底类名（GP / MediaG>GP / 其他）与重挂计数，精简诊断必留
        parts += pickField(src, "bg=([^ ]+)", "底", 40)
        parts += pickField(src, "底重置(\\d+)", "底置", 8)
        parts += pickField(src, "跨窗=(\\d+)", "跨", 4)
        parts += pickField(src, "帧=([^ ]+)", "帧", 18)
        parts += pickField(src, "根屏=([-0-9,]+)", "屏", 24)
        // dev-1362 §19.533：根高单独抽出，配合 lp 高度判断移窗/高度动画中间帧
        parts += pickField(src, " 根=\\d+x(\\d+)", "根高", 8)
        parts += pickField(src, " lp=([^ ]+)", "lp", 24)
        parts += pickField(src, "下发龄=(-?\\d+)ms", "龄", 12)
        parts += pickField(src, "因=([^ ]+)", "因", 24)
        parts += pickField(src, "清空龄=(-?\\d+)ms 清次=(\\d+)", "清", 20)
        parts += pickField(src, "屏区=\\[([^\\]]*)\\]", "屏区", 46)
        parts += pickField(src, "末区=\\[([^\\]]*)\\]", "末", 65)
        // dev-1362 §19.533：仅在运动/变签拍附加首行 translationY、alpha、裁剪高，
        // 用来判断删行补位时模糊区是否与行同帧；停稳同签拍不增加体积。
        val moving = Regex(" 移=1").containsMatchIn(src) ||
            Regex(" (变签|空签)").containsMatchIn(src)
        if (moving) {
            val seg = src.substringAfter('｜', "").take(220)
            if (seg.isNotBlank()) {
                Regex("t(-?\\d+),(-?\\d+)").find(seg)?.let { m ->
                    parts += "移t${m.groupValues[1]},${m.groupValues[2]}"
                }
                Regex("a([0-9]\\.?[0-9]*)").find(seg)?.let { m ->
                    parts += "行a${m.groupValues[1]}"
                }
                Regex("裁([0-9]+x[0-9]+|-)").find(seg)?.let { m ->
                    parts += "裁${m.groupValues[1]}"
                }
            }
        }
        return parts.filter { it.isNotBlank() }.joinToString(" ").take(280)
    }

    private fun compactPanelTrace(line: String): String {
        if (line.isBlank()) return ""
        val parts = ArrayList<String>()
        Regex("^\\d+ (\\S+)").find(line)?.let { parts += it.groupValues[1].take(24) }
        parts += pickField(line, "ori=(.)", "向=", 4)
        parts += pickField(line, "root=([^ ]+)", "根=", 16)
        parts += pickField(line, "scr=([^ ]+)", "屏=", 24)
        parts += pickField(line, "rows=(\\d+)", "行=", 8)
        val res = Regex("res=(.*)").find(line)?.groupValues?.get(1)?.take(110).orEmpty()
        if (res.isNotBlank()) parts += "果=$res"
        return parts.joinToString(" ").take(220)
    }

    /**
     * dev-1357 §19.528：供精简诊断使用的小面板模糊尾史。
     * dev-1358 §19.529：保全部 5 条心跳（每条约 160 字），末迹/事6 照旧；不改任何模糊规则。
     */
    fun compactPanelTraceSummary(): String {
        val land = panelSlots[1]
        val port = panelSlots[0]
        val slot = if (land.lastTraceAt >= port.lastTraceAt) land else port
        val beats = synchronized(heartbeatHistory) {
            heartbeatHistory.takeLast(5).joinToString(" ;; ") { compactHeartbeat(it.substringAfter(' ')) }
        }
        val events = synchronized(diagEvents) {
            diagEvents.takeLast(6).joinToString(";") { it.substringAfter(' ').take(100) }
        }
        val trace = compactPanelTrace(slot.lastTrace)
        if (trace.isBlank() && beats.isBlank() && events.isBlank()) return "无"
        val now = diagNow()
        val head = "向=${slot.orientation}" +
            " 发=$applyCount 龄=${if (lastApplyAt == 0L) -1 else now - lastApplyAt}ms" +
            " tag=${lastApplyTag.ifBlank { "-" }} 因=${lastApplyReason.take(24).ifBlank { "-" }}" +
            " 清=$clearCount/${lastClearReason.take(10).ifBlank { "-" }}" +
            " 清龄=${if (lastClearAt == 0L) -1 else now - lastClearAt}ms" +
            " 末区=${lastApplyRects.take(120)}"
        return listOf(
            head,
            if (trace.isBlank()) "" else "末迹=$trace",
            if (beats.isBlank()) "" else "心跳5=$beats",
            if (events.isBlank()) "" else "事6=$events"
        ).filter { it.isNotBlank() }.joinToString(";").take(2700)
    }

    private fun markApplied(tag: String?, reason: String) {
        applyCount++
        lastApplyAt = diagNow()
        lastApplyTag = tag.orEmpty()
        lastApplyReason = reason
        recordEvent("apply", "${tag.orEmpty()}/${reason.ifBlank { "-" }} #$applyCount")
    }

    private fun markCleared(why: String) {
        clearCount++
        lastClearAt = diagNow()
        lastClearReason = why.take(40)
        recordEvent("clear", "#$clearCount ${why.take(40)}")
    }

    /**
     * 宿主面板的模糊半径系数。
     *
     * 小胶囊只有 58dp 高，沿用的全局半径（8~14dp）是按大胶囊/整窗定的，
     * 铺到 58dp 的行上就把底下的字糊成一团灰。区域半径是逐区自带参数
     * （10 个 float 里的第一个），所以面板可以单独小一档，不必动全局设置。
     */
    const val PANEL_RADIUS_SCALE = 0.62f

    /**
     * 面板模糊半径上限（dp）。行高只有 58dp，半径再往上（全局滑杆能给到 44dp）
     * 就只剩一团平均色，字和形状都没了 —— 这里替面板兜住。
     */
    const val PANEL_RADIUS_MAX_DP = 10f

    /**
     * 把每一行各自糊成一枚圆角胶囊。
     *
     * @param window 承载窗（悬浮窗兜底时为 null，直接跳过）
     * @param rows   要糊的行，顺序无所谓；坐标为 0 或不可见的会被扔掉
     */
    fun apply(window: Window?, rows: List<View>): String {
        if (window == null) return done("无窗（悬浮窗承载）")
        if (rows.isEmpty()) return done("无行")

        val decor = window.decorView
        if (decor.width <= 0 || decor.height <= 0) return done("窗还没量出尺寸")

        val sc = BlurSweep.surfaceControlOfWindow(decor)
            ?: return done("SC 取不到（${BlurSweep.lastScProbe}）")

        // 统一换算到 decorView 坐标：不同 ROM 的窗内边距不一样，用绝对屏幕坐标会偏
        val origin = IntArray(2)
        decor.getLocationInWindow(origin)
        val loc = IntArray(2)
        // 原生要像素半径；dp 直接传等于把半径砍到 1/2.75
        val density = window.context.resources.displayMetrics.density
        val radiusPx = (GlassStyle.radiusDp(window.context) * density).toInt().coerceIn(1, 300)
        val regions = ArrayList<FloatArray>(rows.size)
        rows.forEach { row ->
            if (row.width <= 0 || row.height <= 0) return@forEach
            row.getLocationInWindow(loc)
            val left = (loc[0] - origin[0]).toFloat()
            val top = (loc[1] - origin[1]).toFloat()
            val w = row.width.toFloat()
            val h = row.height.toFloat()
            // 圆角取高度一半 = 胶囊；区域被窗口裁掉的部分交给 SF，不用自己夹
            val corner = minOf(w, h) / 2f
            // 每组必须正好 10 个 float，顺序由 android_view_SurfaceControl.cpp 定死：
            // [半径, alpha, left, top, right, bottom, 圆角TL, TR, BL, BR]
            // 长度不对不会抛 Java 异常，而是让 native 读越界、把整个宿主进程 abort 掉。
            regions += floatArrayOf(
                radiusPx.toFloat(), 1f,
                left, top, left + w, top + h,
                corner, corner, corner, corner
            )
        }
        if (regions.isEmpty()) return done("没有量出有效行")

        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, regions.toTypedArray()))
        return if (r.startsWith("成功")) {
            done("已下发 ${regions.size} 区（${r}）")
        } else {
            done("失败 $r")
        }
    }

    /**
     * 以「内容根 View」为坐标系下发区域。
     *
     * `wm.addView` 建的悬浮窗拿不到 Window（windowOf() 是 null），但区域其实只需要
     * 这一层的 SurfaceControl 和坐标系 —— 从根 View 反查 ViewRootImpl 一样能拿到。
     * 宿主面板因此不用为了区域再退回 Dialog。
     */
    fun applyOn(
        root: View?,
        rows: List<View>,
        radiusScale: Float = 1f,
        maxRadiusDp: Float = Float.MAX_VALUE,
        regionAlpha: Float = 1f,
        /** 每一行自己的透明度（横滑/淡出时只淡被划那一行，别的行保持实） */
        rowAlphas: List<Float>? = null,
        /** dev-1317：仅小面板链路传入，冻结收起前最后一次区域坐标与下发结果 */
        traceTag: String? = null,
        /** dev-1344：重下发原因（诊断用） */
        reason: String = "",
        /** dev-1345：true=大胶囊（跟随圆/方设置），false=小胶囊（固定圆形） */
        bigCapsule: Boolean = true,
        /** dev-1350：强制重贴时先发一组仅半径差 1px 的占位区域再发真区域，打破 SF 对同值区域的去重 */
        pulse: Boolean = false
    ): String {
        val result = applyOnImpl(
            root, rows, radiusScale, maxRadiusDp, regionAlpha, rowAlphas, reason, bigCapsule, pulse
        )
        if (result.startsWith("已下发")) markApplied(traceTag, reason)
        if (traceTag != null) recordPanelTrace(traceTag, root, rows, rowAlphas, result)
        return result
    }

    /**
     * dev-1344 §19.515：逐行模糊区的统一签名。
     *
     * 签名直接由「实际要提交的区域规格」生成：坐标空间、根视图屏幕位置、每行完整矩形/
     * 圆角/透明度/半径全部纳入。这样提交与重发判定共用同一份几何，窗口整体拖动、
     * 旋转切换、胶囊圆/方档切换都会触发重下发，不会出现壳走了糊底不动。
     */
    fun signatureFor(
        root: View?,
        rows: List<View>,
        radiusScale: Float = 1f,
        maxRadiusDp: Float = Float.MAX_VALUE,
        regionAlpha: Float = 1f,
        rowAlphas: List<Float>? = null,
        bigCapsule: Boolean = true
    ): String {
        if (root == null || root.width <= 0 || root.height <= 0) return ""
        return planRegions(
            root, rows, radiusScale, maxRadiusDp, regionAlpha, rowAlphas, bigCapsule
        ).sig
    }

    private class RegionPlan(
        val regions: ArrayList<FloatArray>,
        val rects: ArrayList<String>,
        /** dev-1358 §19.529：每区换算到屏幕坐标（本地 + 根屏），只读诊断用，最多 4 条 */
        val screenRects: ArrayList<String>,
        val sig: String,
        val mode: String,
        val rootScrX: Int,
        val rootScrY: Int,
        val radiusDp: Float,
        val shapeKind: String
    )

    /**
     * 唯一的区域规格出口（dev-1344 §19.515）：
     * - 坐标绑定（dev-1347 §19.518 退回 1.05.16）：横竖屏统一按本窗 Surface 本地坐标，
     *   `getLocationInWindow(row) - (root origin - root translation)`，横向夹 [0, root.width]，
     *   纵向不夹。
     * - 位移绑定：根视图屏幕位置仍写入签名，窗口整体拖动时重新下发。
     * - 形状：恒取可见矩形短边一半（胶囊形）。
     */
    private fun planRegions(
        root: View,
        rows: List<View>,
        radiusScale: Float,
        maxRadiusDp: Float,
        regionAlpha: Float,
        rowAlphas: List<Float>?,
        bigCapsule: Boolean
    ): RegionPlan {
        val mode = "本地"
        val rootScr = IntArray(2)
        root.getLocationOnScreen(rootScr)
        val rootW = root.width.toFloat()
        val minX = 0f
        val maxX = rootW
        val origin = IntArray(2)
        root.getLocationInWindow(origin)
        origin[0] -= root.translationX.toInt()
        origin[1] -= root.translationY.toInt()
        val loc = IntArray(2)
        val density = root.context.resources.displayMetrics.density
        val dp = (GlassStyle.radiusDp(root.context) * radiusScale).coerceAtMost(maxRadiusDp)
        val radiusPx = (dp * density).toInt().coerceIn(1, 300)
        val regions = ArrayList<FloatArray>(rows.size)
        val rects = ArrayList<String>(rows.size)
        val screenRects = ArrayList<String>(rows.size)
        val shapeKind = if (bigCapsule) "大" else "小"
        val sig = StringBuilder(128 + rows.size * 64)
        sig.append(mode).append('|').append(rootScr[0]).append(',').append(rootScr[1])
            .append('|').append(root.width).append('x').append(root.height)
            .append('|').append(radiusPx).append('|').append(shapeKind).append(';')
        rows.forEachIndexed { idx, row ->
            row.getLocationInWindow(loc)
            val a = (regionAlpha * (rowAlphas?.getOrNull(idx) ?: 1f)).coerceIn(0f, 1f)
            sig.append(System.identityHashCode(row)).append(':')
                .append(row.width).append('x').append(row.height).append('@')
            if (row.width <= 0 || row.height <= 0) return@forEachIndexed
            val rawLeft = (loc[0] - origin[0]).toFloat()
            val rawTop = (loc[1] - origin[1]).toFloat()
            // 行入场/出场时整条飞在窗外：横向夹进当前坐标空间的可见范围，只糊看得见的那一截；
            // 纵向不夹（小面板拖动先把窗撑高、内容层再补 translationY，旧高度会裁没整行）。
            val left = rawLeft.coerceAtLeast(minX)
            val right = (rawLeft + row.width).coerceAtMost(maxX)
            val top = rawTop
            val bottom = top + row.height
            val w = right - left
            val h = bottom - top
            if (w < 1f || h < 1f) {
                sig.append("skip;")
                return@forEachIndexed
            }
            // dev-1347 §19.518：横屏整体退回 1.05.16——区域圆角恒取可见矩形短边一半（胶囊形），
            // 不再按大/小胶囊形状开关或 Drawable 实际圆角改方角。
            val corner = minOf(w, h) / 2f
            // 每区 10 个 float：[半径, alpha, left, top, right, bottom, 圆角TL, TR, BL, BR]
            regions += floatArrayOf(
                radiusPx.toFloat(), a,
                left, top, right, bottom,
                corner, corner, corner, corner
            )
            sig.append(java.lang.Float.floatToIntBits(left)).append(',')
                .append(java.lang.Float.floatToIntBits(top)).append(',')
                .append(java.lang.Float.floatToIntBits(right)).append(',')
                .append(java.lang.Float.floatToIntBits(bottom)).append(',')
                .append(java.lang.Float.floatToIntBits(corner)).append(',')
                .append(java.lang.Float.floatToIntBits(a)).append(';')
            if (rects.size < 3) {
                rects += "[${left.toInt()},${top.toInt()},${right.toInt()},${bottom.toInt()} 角${corner.toInt()}]"
            }
            if (screenRects.size < 4) {
                screenRects += "[${(left + rootScr[0]).toInt()},${(top + rootScr[1]).toInt()}," +
                    "${(right + rootScr[0]).toInt()},${(bottom + rootScr[1]).toInt()}]"
            }
        }
        return RegionPlan(
            regions, rects, screenRects, sig.toString(), mode, rootScr[0], rootScr[1], dp, shapeKind
        )
    }

    private fun applyOnImpl(
        root: View?,
        rows: List<View>,
        radiusScale: Float,
        maxRadiusDp: Float,
        regionAlpha: Float,
        rowAlphas: List<Float>?,
        reason: String,
        bigCapsule: Boolean,
        pulse: Boolean = false
    ): String {
        if (root == null) return done("无根视图")
        if (rows.isEmpty()) return done("无行")
        if (root.width <= 0 || root.height <= 0) return done("窗还没量出尺寸")

        val sc = BlurSweep.surfaceControlOfWindow(root)
            ?: return done("SC 取不到（${BlurSweep.lastScProbe}）")

        val plan = planRegions(
            root, rows, radiusScale, maxRadiusDp, regionAlpha, rowAlphas, bigCapsule
        )
        val regions = plan.regions
        if (regions.isEmpty()) {
            // 整条还在窗外的这一帧要真把旧区域清掉，否则上一帧那块糊会留在原处
            BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, emptyArray<FloatArray>()))
            return done("行全在窗外（已清空）")
        }
        // dev-1350：Flyme 上窗口 updateViewLayout 后 SF 会把同值区域当成没变；强制重贴时先发一组
        // 仅半径 +1px 的占位区域（几何完全相同，不会闪），再发真区域，确保 SF 重新接收并挂到新窗位。
        if (pulse) {
            val alt = Array(regions.size) { i ->
                regions[i].copyOf().also { it[0] = it[0] + 1f }
            }
            BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, alt))
        }
        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, regions.toTypedArray()))
        if (r.startsWith("成功")) {
            lastApplySig = plan.sig
            lastApplyRects = plan.rects.joinToString(" ")
            lastApplyScreenRects = plan.screenRects.joinToString(" ")
        }
        val why = if (reason.isBlank()) "" else " 因=$reason"
        val detail = "坐标=${plan.mode} 形=${plan.shapeKind} 根屏=${plan.rootScrX},${plan.rootScrY}$why" +
            " 半径=${"%.1f".format(plan.radiusDp)}dp 高=${rows.first().height}px" +
            " 区=${plan.rects.joinToString(" ")}"
        return done(if (r.startsWith("成功")) "已下发 ${regions.size} 区（$r）$detail" else "失败 $r $detail")
    }

    /**
     * dev-1177：QS 添加磁贴面板测试——把系统级背景模糊（SurfaceControl 窗层模糊 + 逐磁贴模糊区域）
     * 直接挂到 shade 窗口层上，磁贴自身不画 AGSL/边缘折射。
     * 返回结果写 [lastResult]；调用方需在离开添加面板时 [clearSystemBlurOn]。
     */
    fun applySystemBlurOn(root: View?, rows: List<View>, radiusDp: Float, maxRadiusDp: Float = 24f): String {
        if (root == null) return done("无根视图")
        if (rows.isEmpty()) return done("无行")
        if (root.width <= 0 || root.height <= 0) return done("窗还没量出尺寸")
        val sc = BlurSweep.surfaceControlOfWindow(root)
            ?: return done("SC 取不到（${BlurSweep.lastScProbe}）")
        val origin = IntArray(2)
        root.getLocationInWindow(origin)
        origin[0] -= root.translationX.toInt()
        origin[1] -= root.translationY.toInt()
        val loc = IntArray(2)
        val density = root.context.resources.displayMetrics.density
        val dp = radiusDp.coerceIn(1f, maxRadiusDp)
        val radiusPx = (dp * density).toInt().coerceIn(1, 300)
        val regions = ArrayList<FloatArray>(rows.size)
        val rects = ArrayList<String>(rows.size)
        for (row in rows) {
            if (!row.isAttachedToWindow || !row.isShown || row.width <= 0 || row.height <= 0) continue
            row.getLocationInWindow(loc)
            val rawL = (loc[0] - origin[0]).toFloat()
            val rawT = (loc[1] - origin[1]).toFloat()
            val left = rawL.coerceAtLeast(0f)
            val right = (rawL + row.width).coerceAtMost(root.width.toFloat())
            val top = rawT
            val bottom = rawT + row.height
            val w = right - left
            val h = bottom - top
            if (w < 1f || h < 1f) continue
            val corner = minOf(w, h) / 2f
            regions += floatArrayOf(
                radiusPx.toFloat(), 1f,
                left, top, right, bottom,
                corner, corner, corner, corner
            )
            if (rects.size < 3) rects += "[${left.toInt()},${top.toInt()},${right.toInt()},${bottom.toInt()}]"
        }
        if (regions.isEmpty()) return clearSystemBlurOn(root, "无有效磁贴")
        val r = BlurSweep.transactionCalls(
            listOf(
                "setBackgroundBlurRadius" to arrayOf<Any?>(sc, radiusPx),
                "setBlurRegions" to arrayOf<Any?>(sc, regions.toTypedArray())
            )
        )
        val detail = "半径=${"%.1f".format(dp)}dp/${radiusPx}px 区=${regions.size} ${rects.joinToString(" ")}"
        return done(if (r.startsWith("成功")) "已下发 $detail（$r）" else "失败 $detail $r")
    }

    fun clearSystemBlurOn(root: View?, why: String = ""): String {
        if (root == null) return done("无根视图")
        val sc = BlurSweep.surfaceControlOfWindow(root)
            ?: return done("SC 取不到（${BlurSweep.lastScProbe}）")
        val r = BlurSweep.transactionCalls(
            listOf(
                "setBlurRegions" to arrayOf<Any?>(sc, emptyArray<FloatArray>()),
                "setBackgroundBlurRadius" to arrayOf<Any?>(sc, 0)
            )
        )
        if (r.startsWith("成功")) recordEvent("sysclear", why.ifBlank { "-" }.take(40))
        return done(if (r.startsWith("成功")) "已清空${if (why.isBlank()) "" else "($why)"}（$r）" else "清空失败${if (why.isBlank()) "" else "($why)"} $r")
    }

    /**
     * dev-1362 §19.533：[why] 标记清空来源（摘窗/无可见行/开关关/撤回层/宿主未接管…），
     * 只写诊断计数与事件史，不改变清空动作本身。
     */
    fun clearOn(root: View?, why: String = ""): String {
        if (root == null) return done("无根视图")
        val vri = BlurSweep.viewRootImplOf(root) ?: return done("VRI 取不到")
        val sc = BlurSweep.surfaceControlOf(vri) ?: return done("SC 取不到")
        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, emptyArray<FloatArray>()))
        if (r.startsWith("成功")) markCleared(why.ifBlank { "未标来源" })
        return done(if (r.startsWith("成功")) "已清空" else "清空失败 $r")
    }

    /** 清掉区域：退回整窗模糊前必须调，否则 SF 还在按旧区域糊 */
    fun clear(window: Window?, why: String = ""): String {
        if (window == null) return done("无窗")
        val vri = BlurSweep.viewRootImplOf(documentRoot(window)) ?: return done("VRI 取不到")
        val sc = BlurSweep.surfaceControlOf(vri) ?: return done("SC 取不到")
        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, emptyArray<FloatArray>()))
        if (r.startsWith("成功") && why.isNotBlank()) {
            recordEvent("clearWin", why.take(40))
        }
        return done(if (r.startsWith("成功")) "已清空" else "清空失败 $r")
    }

    private fun documentRoot(window: Window): View = window.decorView

    // dev-1317 §19.475：小面板展开现场冻结。宿主自检通常在收起并旋回竖屏后才导出，
    // 不能用导出时的 root/alpha 反推横屏面板；这里保留最后一次带 tag 的下发几何与结果。
    // dev-1318 §19.476：现场按方向分槽（横/竖各一份），回竖屏后的面板不再覆盖横屏现场。
    private const val PANEL_HISTORY_MAX = 5

    private class PanelSlot {
        val history = ArrayDeque<String>()
        @Volatile var lastTrace = ""
        @Volatile var lastKey = ""
        @Volatile var lastHistoryAt = 0L
        @Volatile var lastTraceAt = 0L
        @Volatile var orientation = "?"
    }

    /** 0=竖屏槽 1=横屏槽 */
    private val panelSlots = arrayOf(PanelSlot(), PanelSlot())

    fun panelTraceSummary(): String {
        val land = panelSlots[1]
        val port = panelSlots[0]
        if (land.lastTrace.isBlank() && port.lastTrace.isBlank()) return "无小面板下发记录"
        return buildString {
            if (land.lastTrace.isNotBlank()) {
                append("横末=").append(land.lastTrace.take(1100))
                val h = synchronized(land.history) { land.history.toList() }
                if (h.isNotEmpty()) append(" 横史=").append(h.joinToString(" / ").take(420))
            } else append("横末=无")
            append(" ｜ ")
            if (port.lastTrace.isNotBlank()) {
                append("竖末=").append(port.lastTrace.take(1100))
                val h = synchronized(port.history) { port.history.toList() }
                if (h.isNotEmpty()) append(" 竖史=").append(h.joinToString(" / ").take(420))
            } else append("竖末=无")
            val events = diagEventSummary()
            if (events.isNotBlank()) append(" ｜ 事件史=").append(events.take(3600))
            val beats = heartbeatSummary()
            if (beats.isNotBlank()) append(" ｜ 心跳史=").append(beats.take(4300))
        }
    }

    private fun recordPanelTrace(
        tag: String,
        root: View?,
        rows: List<View>,
        rowAlphas: List<Float>?,
        result: String
    ) {
        val now = android.os.SystemClock.uptimeMillis()
        val isLand = root != null &&
            root.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val slot = panelSlots[if (isLand) 1 else 0]
        val line = runCatching {
            if (root == null) {
                "$now $tag root=null res=${result.take(160)}"
            } else {
                val rootWin = IntArray(2)
                val rootScr = IntArray(2)
                root.getLocationInWindow(rootWin)
                root.getLocationOnScreen(rootScr)
                val lp = root.layoutParams as? android.view.WindowManager.LayoutParams
                val ori = when (root.resources.configuration.orientation) {
                    android.content.res.Configuration.ORIENTATION_LANDSCAPE -> "横"
                    android.content.res.Configuration.ORIENTATION_PORTRAIT -> "竖"
                    else -> "?"
                }
                slot.orientation = ori
                val rowText = rows.take(2).mapIndexed { i, row ->
                    val win = IntArray(2)
                    val scr = IntArray(2)
                    row.getLocationInWindow(win)
                    row.getLocationOnScreen(scr)
                    val originX = rootWin[0] - root.translationX.toInt()
                    val originY = rootWin[1] - root.translationY.toInt()
                    val bg = row.background
                    val bgDiag = when (bg) {
                        is GlassPillDrawable -> "GlassPill[${bg.drawDiag}]"
                        null -> "null"
                        else -> bg.javaClass.simpleName
                    }
                    val a = rowAlphas?.getOrNull(i) ?: 1f
                    "#$i ${row.width}x${row.height} win=${win[0]},${win[1]}" +
                        " rel=${win[0] - originX},${win[1] - originY}" +
                        " scr=${scr[0]},${scr[1]} a=${"%.2f".format(a)} bg=$bgDiag"
                }.joinToString(" || ")
                "$now $tag ori=$ori root=${root.width}x${root.height}" +
                    " win=${rootWin[0]},${rootWin[1]} scr=${rootScr[0]},${rootScr[1]}" +
                    " tr=${root.translationX.toInt()},${root.translationY.toInt()}" +
                    " lp=${lp?.x},${lp?.y},${lp?.width}x${lp?.height},ty=${lp?.type}" +
                    " rows=${rows.size}[$rowText] res=${result.take(220)}"
            }
        }.getOrElse { "$now $tag traceFail=${it.javaClass.simpleName}:${it.message?.take(60)}" }

        slot.lastTrace = line
        slot.lastTraceAt = now
        val firstSize = rows.firstOrNull()?.let { "${it.width}x${it.height}" } ?: "-"
        val key = "$tag|${result.take(48)}|${rows.size}|$firstSize"
        if (key != slot.lastKey || now - slot.lastHistoryAt > 700L) {
            synchronized(slot.history) {
                slot.history.addLast("${now}:$tag:${result.take(72)}")
                while (slot.history.size > PANEL_HISTORY_MAX) slot.history.removeFirst()
            }
            slot.lastHistoryAt = now
        }
        slot.lastKey = key
    }

    private fun done(s: String): String {
        lastResult = s
        return s
    }
}
