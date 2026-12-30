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
 * 2) 区域坐标在 Flyme 12 / Android 16 真机上按「本窗 Surface 本地坐标」落位（dev-1325 §19.484 复证；
 *    dev-1318 的「屏幕坐标」结论在竖屏宿主行上是误判，会把整块区域落到窗外导致零模糊），
 *    `applyOn` 提交行相对 root 的本地矩形。
 *
 * 失败不影响别的：返回原因写进 [lastResult]，诊断页能看到；窗级模糊由调用方决定要不要退。
 */
object RowBlurRegions {

    /** 最近一次下发结果（诊断用） */
    @Volatile
    var lastResult: String = "还没跑"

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
        traceTag: String? = null
    ): String {
        val result = applyOnImpl(root, rows, radiusScale, maxRadiusDp, regionAlpha, rowAlphas)
        if (traceTag != null) recordPanelTrace(traceTag, root, rows, rowAlphas, result)
        return result
    }

    private fun applyOnImpl(
        root: View?,
        rows: List<View>,
        radiusScale: Float,
        maxRadiusDp: Float,
        regionAlpha: Float,
        rowAlphas: List<Float>?
    ): String {
        if (root == null) return done("无根视图")
        if (rows.isEmpty()) return done("无行")
        if (root.width <= 0 || root.height <= 0) return done("窗还没量出尺寸")

        val sc = BlurSweep.surfaceControlOfWindow(root)
            ?: return done("SC 取不到（${BlurSweep.lastScProbe}）")

        // dev-1325 §19.484：setBlurRegions 区域坐标必须相对「本窗 SurfaceControl」= 根视图本地坐标。
        // dev-1318 改提交屏幕坐标后，横屏顶部第一行看似把硬线从 236 挪走了，但竖屏宿主行
        // （小面板窗根屏幕 y=392、音乐行窗顶 134）实际是整块区域落到窗外 → 系统一个像素都没糊，
        // 05:51 诊断只剩 3 区屏幕坐标 [100,392..] 却画面全透、仅剩 40% tint。
        // 这里改回 root 本地坐标：row.getLocationOnScreen - root.getLocationOnScreen，
        // 行/根自身的 translation 已包含在两者里，相减后正好是根 Surface 上的落位。
        val rootScr = IntArray(2)
        root.getLocationOnScreen(rootScr)
        val rootW = root.width.toFloat()
        val loc = IntArray(2)
        val density = root.context.resources.displayMetrics.density
        val dp = (GlassStyle.radiusDp(root.context) * radiusScale).coerceAtMost(maxRadiusDp)
        val radiusPx = (dp * density).toInt().coerceIn(1, 300)
        val regions = ArrayList<FloatArray>(rows.size)
        val rects = ArrayList<String>(rows.size)
        rows.forEachIndexed { idx, row ->
            if (row.width <= 0 || row.height <= 0) return@forEachIndexed
            row.getLocationOnScreen(loc)
            val rawLeft = (loc[0] - rootScr[0]).toFloat()
            val rawTop = (loc[1] - rootScr[1]).toFloat()
            // 行入场/出场时整条飞在窗外：越界的区域 SF 会丢或错位，
            // 屏上就是一块糊停在原处（拖影）。横向夹进根本地范围 [0, root.width]，只糊看得见的那一截。
            // 纵向**不能**夹：小面板拖动会先把窗撑高、再把内容层往下补（translationY），
            // 内容根的高度要晚一帧布局才更新，拿旧高度当边界会把行整条裁没 ——
            // 表现就是「小胶囊一拖，磨砂整块消失」。
            val left = rawLeft.coerceAtLeast(0f)
            val right = (rawLeft + row.width).coerceAtMost(rootW)
            val top = rawTop
            val bottom = top + row.height
            val w = right - left
            val h = bottom - top
            if (w < 1f || h < 1f) return@forEachIndexed
            val corner = GlassStyle.capsuleCornerPx(root.context, w, h)
            // 每区自带的 alpha 跟着行自己的透明度走：行淡到 0.6，糊也跟着淡到 0.6，
            // 不用把这一行的模糊整个撤掉换成实色板（那样一按就变色）
            val a = (regionAlpha * (rowAlphas?.getOrNull(idx) ?: 1f)).coerceIn(0f, 1f)
            regions += floatArrayOf(
                radiusPx.toFloat(), a,
                left, top, right, bottom,
                corner, corner, corner, corner
            )
            if (rects.size < 3) rects += "[${left.toInt()},${top.toInt()},${right.toInt()},${bottom.toInt()}]"
        }
        if (regions.isEmpty()) {
            // 整条还在窗外的这一帧要真把旧区域清掉，否则上一帧那块糊会留在原处
            BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, emptyArray<FloatArray>()))
            return done("行全在窗外（已清空）")
        }
        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, regions.toTypedArray()))
        val detail = "半径=${"%.1f".format(dp)}dp 高=${rows.first().height}px 区=${rects.joinToString(" ")}"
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
        return done(if (r.startsWith("成功")) "已清空${if (why.isBlank()) "" else "($why)"}（$r）" else "清空失败${if (why.isBlank()) "" else "($why)"} $r")
    }

    fun clearOn(root: View?): String {
        if (root == null) return done("无根视图")
        val vri = BlurSweep.viewRootImplOf(root) ?: return done("VRI 取不到")
        val sc = BlurSweep.surfaceControlOf(vri) ?: return done("SC 取不到")
        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, emptyArray<FloatArray>()))
        return done(if (r.startsWith("成功")) "已清空" else "清空失败 $r")
    }

    /** 清掉区域：退回整窗模糊前必须调，否则 SF 还在按旧区域糊 */
    fun clear(window: Window?): String {
        if (window == null) return done("无窗")
        val vri = BlurSweep.viewRootImplOf(documentRoot(window)) ?: return done("VRI 取不到")
        val sc = BlurSweep.surfaceControlOf(vri) ?: return done("SC 取不到")
        val r = BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, emptyArray<FloatArray>()))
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
        val isLand = root != null && root.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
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
