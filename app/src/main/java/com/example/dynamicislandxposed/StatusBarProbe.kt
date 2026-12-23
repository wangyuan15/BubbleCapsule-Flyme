package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * dev-964：非 root 的「状态栏出来了吗」探针（全在 App 进程、零新权限）。
 *
 * 横屏全屏（沉浸态）下用户从顶边下拉：系统把状态栏条（或通知面板）显出来，
 * 但 ty2040 面板窗不一定在屏、非 root 也没有 SystemUI 探针 —— 靠 1×1 透明窗收到的
 * WindowInsets 判断 `Type.statusBars()` 当前是否可见：
 *   · 可见 → 报给 LiveReserve.onStatusBarVisible(true) → 守护放行 → 显示胶囊盒；
 *   · 不可见（收起 / 自动隐藏）→ false → 隐藏胶囊盒。
 * 事件之外每 500ms 复查一次 rootWindowInsets（防漏派发 + 兼当新鲜期心跳）。
 * 只在守护（isSuppressed）期间开着，平时不占窗口。
 *
 * dev-989：横屏现场发现第一次/第二次下拉 `statusBars` 布尔值没有随下拉翻转，只有第三次
 * 有系统下发；本轮只加原始观测。
 * dev-990：按用户批准的 A+B 做两件事：
 *   A. 每 500ms 轮询时对每扇探针主动 `requestApplyInsets()`，强制系统按当前状态重算/派发；
 *   B. 同包并排多探针 A/B：主 1×1（NOT_TOUCHABLE）/ 触摸型 1×1 / fitInsetsTypes=statusBars 的 1×1 /
 *      顶边 1px 全宽 NOT_TOUCHABLE，比较哪一种能收到横屏瞬显状态栏的 insets 更新。
 * 只有「主」探针继续驱动正式放行；其余只记录，不改正式规则。
 */
internal object StatusBarProbe {
    private const val TAG = "StatusBarProbe"
    private const val RAW_HISTORY_MAX = 24
    private const val SAME_DISPATCH_MIN_GAP_MS = 180L

    private class ProbeInst(
        val key: String,
        val primary: Boolean,
        val view: View,
        val params: WindowManager.LayoutParams
    ) {
        var dispatchCount = 0
        var tickCount = 0
        var rawChanges = 0
        var lastSig: String? = null
        var lastRawText = "无"
        var lastSameDispatchElapsed = 0L
        val history = ArrayDeque<String>()
    }

    private var wm: WindowManager? = null
    private var appCtx: Context? = null
    private val probes = ArrayList<ProbeInst>()
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var lastReported: Boolean? = null

    // dev-968：留存「横屏那段 insets 到底报了什么」，退出横屏后诊断仍能看到
    private var startCount = 0
    private var visibleTicks = 0
    private var lastInsetsText = "无"

    private val rawFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private data class Snap(val sig: String, val text: String)

    fun isRunning(): Boolean = running

    fun start(context: Context) {
        if (running) return
        val ctx = context.applicationContext ?: context
        val w = runCatching { ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager }.getOrNull() ?: return
        appCtx = ctx
        probes.clear()
        visibleTicks = 0
        lastInsetsText = "无"
        val okAll = ArrayList<ProbeInst>()
        for ((key, primary, p) in buildSpecs(ctx)) {
            val v = View(ctx)
            val inst = ProbeInst(key, primary, v, p)
            probes.add(inst)
            v.setOnApplyWindowInsetsListener { _, insets ->
                inst.dispatchCount++
                observe(inst, ctx, "下发", insets)
                if (inst.primary) report(insets)
                insets
            }
            val ok = runCatching { w.addView(v, p) }.isSuccess
            if (ok) {
                okAll.add(inst)
            } else {
                inst.lastRawText = "加窗失败"
                IslandTapDiag.recordEvent(
                    ctx, "PROBE", "状态栏探针", "StatusBarProbe", "多探针加窗失败 key=${inst.key}"
                )
            }
        }
        if (probes.none { it.primary && it.lastRawText != "加窗失败" }) {
            IslandTapDiag.recordEvent(
                ctx, "PROBE", "状态栏探针", "StatusBarProbe", "主探针加窗失败（无悬浮窗权限？）"
            )
            lastInsetsText = "加窗失败"
            probes.forEach { runCatching { w.removeView(it.view) } }
            probes.clear()
            return
        }
        wm = w
        running = true
        lastReported = null
        startCount++
        IslandTapDiag.recordEvent(
            ctx, "PROBE", "状态栏探针", "StatusBarProbe",
            "启动多探针 A/B（主/触摸/FIT/顶条 共${okAll.size}扇，每500ms requestApplyInsets）"
        )
        handler.post(tick)
    }

    private fun buildSpecs(ctx: Context): List<Triple<String, Boolean, WindowManager.LayoutParams>> {
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        val noTouchFlags = baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE

        val main = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            noTouchFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            setTitle("bubblecapsule_sbprobe_main")
            // 故意不设 fitInsetsTypes=0：保持 dev-964 原样
        }

        val touch = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 300; y = 300
            setTitle("bubblecapsule_sbprobe_touch")
        }

        val fit = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            noTouchFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            setTitle("bubblecapsule_sbprobe_fit")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = WindowInsets.Type.statusBars()
                fitInsetsSides = WindowInsets.Side.TOP
            }
        }

        val strip = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            noTouchFlags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            setTitle("bubblecapsule_sbprobe_strip")
        }

        return listOf(
            Triple("主", true, main),
            Triple("触摸", false, touch),
            Triple("FIT", false, fit),
            Triple("顶条", false, strip)
        )
    }

    fun stop() {
        if (!running) return
        handler.removeCallbacks(tick)
        val w = wm
        val list = probes.toList()
        // dev-991：停止只撤窗，保留本轮 probes 统计/轨迹，退出守护后诊断仍能看到
        wm = null
        running = false
        list.forEach { inst ->
            runCatching { if (w != null) w.removeView(inst.view) }
        }
        lastReported = null
        LiveReserve.onStatusBarVisible(false)
    }

    private fun visibleOf(insets: WindowInsets): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.isVisible(WindowInsets.Type.statusBars())
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetTop > 0
        }

    private fun report(insets: WindowInsets) {
        val vis = runCatching { visibleOf(insets) }.getOrDefault(false)
        if (vis) visibleTicks++
        val sbTop = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                insets.getInsets(WindowInsets.Type.statusBars()).top
            else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetTop
            }
        }.getOrDefault(-1)
        lastInsetsText = "vis=$vis sbTop=${sbTop}px"
        if (lastReported != vis) {
            lastReported = vis
            runCatching {
                IslandTapDiag.recordEvent(
                    appCtx, "PROBE", "状态栏探针", "StatusBarProbe",
                    if (vis) "statusBars 可见 → 放行" else "statusBars 不可见 → 不放行"
                )
            }
        }
        LiveReserve.onStatusBarVisible(vis)
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val ctx = appCtx
            val list = probes.toList()
            for (inst in list) {
                inst.tickCount++
                val insets = runCatching { inst.view.rootWindowInsets }.getOrNull()
                if (insets != null && ctx != null) {
                    observe(inst, ctx, "轮询", insets)
                    if (inst.primary) report(insets)
                }
                // dev-990 A：每 500ms 主动要求系统按当前状态重算/派发 insets
                runCatching { inst.view.requestApplyInsets() }
            }
            handler.postDelayed(this, 500L)
        }
    }

    // ---------------------------------------------------------------- dev-989/990 原始观测

    private fun observe(inst: ProbeInst, ctx: Context, source: String, insets: WindowInsets) {
        val snap = runCatching { snapshot(ctx, insets) }.getOrNull() ?: return
        val prev = inst.lastSig
        val changed = prev != snap.sig
        val now = SystemClock.elapsedRealtime()
        if (changed) {
            inst.rawChanges++
            inst.lastSig = snap.sig
            inst.lastRawText = snap.text
            val mark = if (prev == null) "初" else "变"
            inst.history.addLast("${rawFmt.format(Date())} [$source/$mark] ${snap.text}")
            while (inst.history.size > RAW_HISTORY_MAX) inst.history.removeFirst()
            runCatching {
                IslandTapDiag.recordEvent(
                    ctx, "PROBE", "状态栏探针", "StatusBarProbe",
                    "原始[${inst.key}] $source[$mark] ${snap.text}"
                )
            }
        } else if (source == "下发") {
            inst.lastSameDispatchElapsed = now
        }
    }

    private fun snapshot(ctx: Context, insets: WindowInsets): Snap {
        val rot = runCatching {
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: -1
        }.getOrDefault(-1)
        val dmRes = ctx.resources.displayMetrics
        val ori = ctx.resources.configuration.orientation
        val sbVis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { insets.isVisible(WindowInsets.Type.statusBars()) }.getOrDefault(false)
        else runCatching { visibleOf(insets) }.getOrDefault(false)
        val sysVis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { insets.isVisible(WindowInsets.Type.systemBars()) }.getOrDefault(false)
        else sbVis
        val navVis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { insets.isVisible(WindowInsets.Type.navigationBars()) }.getOrDefault(false)
        else false
        val capVis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { insets.isVisible(WindowInsets.Type.captionBar()) }.getOrDefault(false)
        else false
        val imeVis = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { insets.isVisible(WindowInsets.Type.ime()) }.getOrDefault(false)
        else false
        val sbRect = rectOf(insets, RectKind.STATUS)
        val sysRect = rectOf(insets, RectKind.SYSTEM)
        val ignRect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            runCatching { insets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()) }.getOrNull()
        else null
        val land = runCatching { GameGuard.isLandscape(ctx) }.getOrDefault(false)
        val sup = runCatching { GameGuard.isSuppressed() }.getOrDefault(false)
        val video = runCatching { GameGuard.appVideoActive() }.getOrDefault(false)
        val text = "rot=$rot ori=$ori 资源=${dmRes.widthPixels}x${dmRes.heightPixels}" +
            " 横=${yn(land)} 抑=${yn(sup)} 视=${yn(video)}" +
            " sbVis=${yn(sbVis)} sysVis=${yn(sysVis)} navVis=${yn(navVis)} capVis=${yn(capVis)} imeVis=${yn(imeVis)}" +
            " sbTop=${sbRect.top} sysTop=${sysRect.top} sbIgnTop=${ignRect?.top ?: -1}" +
            " sbIn=${sbRect.left},${sbRect.right},${sbRect.bottom}" +
            " sysIn=${sysRect.left},${sysRect.right},${sysRect.bottom}"
        val sig = "$rot|$ori|${dmRes.widthPixels}x${dmRes.heightPixels}|${yn(land)}|${yn(sup)}|${yn(video)}" +
            "|${yn(sbVis)}|${yn(sysVis)}|${yn(navVis)}|${yn(capVis)}|${yn(imeVis)}" +
            "|${sbRect.top}|${sysRect.top}|${ignRect?.top ?: -1}" +
            "|${sbRect.left},${sbRect.right},${sbRect.bottom}|${sysRect.left},${sysRect.right},${sysRect.bottom}"
        return Snap(sig, text)
    }

    private enum class RectKind { STATUS, SYSTEM }

    private data class InsetBox(
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0
    )

    private fun rectOf(insets: WindowInsets, kind: RectKind): InsetBox {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val type = if (kind == RectKind.STATUS) WindowInsets.Type.statusBars() else WindowInsets.Type.systemBars()
            return runCatching {
                val i = insets.getInsets(type)
                InsetBox(i.left, i.top, i.right, i.bottom)
            }.getOrElse { InsetBox() }
        }
        @Suppress("DEPRECATION")
        return InsetBox(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
    }

    private fun yn(v: Boolean): String = if (v) "是" else "否"

    fun diagText(): String {
        val ago = LiveReserve.statusBarAgoMs()
        val primary = probes.firstOrNull { it.primary }
        val d = primary?.dispatchCount ?: 0
        val t = primary?.tickCount ?: 0
        val c = primary?.rawChanges ?: 0
        return "可见=${if (LiveReserve.statusBarVisible()) "是" else "否"}" +
            (if (ago >= 0) "（${ago}ms前）" else "") +
            " ｜ Insets探针=${if (running) "运行" else "停"}" +
            " ｜ 探针统计=启动${startCount}次/可见拍${visibleTicks}/最后insets=${lastInsetsText}" +
            " ｜ 本轮原始=派发${d}/轮询${t}/变化${c}" +
            " ｜ 多探针=${probes.joinToString("/") { "${it.key}${if (it.lastRawText == "加窗失败") "✗" else "✓"}" }}" +
            " ｜ 2040面板=${if (LiveReserve.shadeExpanded()) "在屏" else "否"}" +
            " ｜ 状态栏窗探针=${if (LiveReserve.sbProbeVisible()) "在屏" else "否"}" +
            " ｜ ${LiveReserve.statusBarStatsText()}"
    }

    /** dev-989/990：完整原始观测轨迹，按探针分段贴在精简诊断里。 */
    fun rawDiagText(): String {
        if (probes.isEmpty()) return "（本轮无探针实例）"
        val sb = StringBuilder()
        for (inst in probes) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append("【${inst.key}】派发=${inst.dispatchCount} 轮询=${inst.tickCount} 原始变化=${inst.rawChanges} 最近=${inst.lastRawText}")
            if (inst.history.isNotEmpty()) {
                inst.history.forEach { sb.append('\n').append(it) }
            }
        }
        return sb.toString()
    }
}
