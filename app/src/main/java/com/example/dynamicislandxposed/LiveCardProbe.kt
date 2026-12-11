package com.example.dynamicislandxposed

import android.view.View
import java.util.Collections
import java.util.WeakHashMap

/**
 * 实况卡片直测探针（SystemUI 进程内，**只读**）。
 *
 * 为什么要有它：无障碍那条路能判对「展开 / 收起」，但延迟是被 Flyme 自己的动画卡住的 ——
 * 12:25 的链条里，卡片收起后状态栏窗要先「从被顶掉到回来」再「从 117 落回 84」，
 * 这 0.53 秒我们只能干等。卡片本身就在 SystemUI 里画，它的 View 一改高度我们立刻就知道，
 * 这才是「同帧」的信号源。
 *
 * 做法：实况卡片是 `SurfaceControlViewHost` 托管的 View，挂 `setView(View,w,h)` 就能拿到
 * 那个 View 本身；再挂 `OnLayoutChangeListener`，它每次量高/改高都会回调。
 *
 * 这一版**只记账、不参与让位**：先把「到底是哪个类、收起和展开各多高」量出来，
 * 确认之后再接进让位链路。探针写崩了只会让诊断少一行，不会动状态栏。
 */
internal object LiveCardProbe {

    private const val MAX = 12

    private val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    private val watched: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private val hist = ArrayList<String>(MAX)

    @Volatile
    private var installed = false

    @Volatile
    private var setViewCalls = 0

    @Volatile
    private var hookCount = 0

    @Volatile
    private var cropHits = 0

    @Volatile
    private var lastCropH = -1

    @Volatile
    private var lastCls = ""

    @Volatile
    private var lastH = 0

    @Volatile
    private var lastW = 0

    @Volatile
    private var lastAt = 0L

    /** 屏幕宽，用来判断「这扇是不是通栏的卡片」 */
    @Volatile
    private var screenW = 0

    fun install(cl: ClassLoader) {
        if (installed) return
        val hostCls = Hooks.findClass("android.view.SurfaceControlViewHost", cl)
        if (hostCls == null) {
            Hooks.log("卡片探针：找不到 SurfaceControlViewHost")
            return
        }
        installed = true
        val n = Hooks.hookAll(hostCls, "setView") { p -> onSetView(p.args) }
        hookCount = n
        // release 只记一笔，方便判断「这扇窗没了」和「只是收了」不是一回事
        Hooks.hookAll(hostCls, "release") {
            note("release")
        }
        // 第二入口：卡片如果不是 SurfaceControlViewHost（setView 一次都不来），
        // 它改尺寸一定会在 Transaction#setWindowCrop 上留下一刀。
        // 只记「够宽 + 高在 40~800」的裁剪，别把全屏图层的每帧都收进来。
        val txCls = Hooks.findClass("android.view.SurfaceControl\$Transaction", cl)
        if (txCls != null) {
            hookCount += Hooks.hookAll(txCls, "setWindowCrop") { p -> onCrop(p.args) }
        }
        Hooks.log("卡片探针：hooks=$hookCount")
    }

    private fun onCrop(args: Array<Any?>?) {
        val r = args?.getOrNull(1) as? android.graphics.Rect ?: return
        val w = r.width()
        val h = r.height()
        if (w <= 0 || h <= 0) return
        val screen = runCatching {
            android.content.res.Resources.getSystem().displayMetrics.widthPixels
        }.getOrDefault(0)
        if (screen <= 0 || w < screen * 0.9f) return
        if (h < 40 || h > 800) return
        if (h == lastCropH) return
        lastCropH = h
        cropHits++
        record("crop", w, h, "crop")
    }

    private fun onSetView(args: Array<Any?>?) {
        setViewCalls++
        val v = args?.getOrNull(0) as? View ?: return
        val w = (args.getOrNull(1) as? Int) ?: 0
        val h = (args.getOrNull(2) as? Int) ?: 0
        if (screenW <= 0) {
            screenW = runCatching { v.resources.displayMetrics.widthPixels }.getOrDefault(0)
        }
        note("setView ${v.javaClass.simpleName} ${w}x$h")
        // 同一个 View 只挂一次监听
        if (!watched.add(v)) return
        runCatching {
            v.addOnLayoutChangeListener { view, l, t, r, b, ol, ot, or, ob ->
                val nw = r - l
                val nh = b - t
                if (nw == or - ol && nh == ob - ot) return@addOnLayoutChangeListener
                record(view.javaClass.simpleName, nw, nh, "layout")
            }
        }
    }

    private fun record(cls: String, w: Int, h: Int, why: String) {
        val now = android.os.SystemClock.uptimeMillis()
        // 同一扇、高度没实质变化就不记（1px 级的重排没有意义）
        if (cls == lastCls && kotlin.math.abs(h - lastH) < 4 && why != "release") return
        lastCls = cls
        lastH = h
        lastW = w
        lastAt = now
        note("$why $cls ${w}x$h")
    }

    private fun note(line: String) {
        synchronized(hist) {
            hist.add("${fmt.format(java.util.Date())} $line")
            while (hist.size > MAX) hist.removeAt(0)
        }
    }

    /** 一行摘要，拼进 LiveWindows 回给 App 的 dump */
    fun summary(): String {
        if (!installed) return "卡片探针未装"
        val h = synchronized(hist) { hist.toList() }
        val tail = if (h.isEmpty()) "无记录" else h.takeLast(4).joinToString(" ； ")
        val now = if (lastAt > 0L) fmt.format(java.util.Date(lastAt)) else "未采"
        return "卡片探针 v496 hooks=$hookCount setView=$setViewCalls crop=$cropHits " +
            "最新=$lastCls ${lastW}x$lastH @$now ｜ $tail"
    }

    /** 详情（诊断页展开用） */
    fun historyText(): String = synchronized(hist) {
        if (hist.isEmpty()) "无" else hist.joinToString("\n")
    }
}
