package com.example.dynamicislandxposed

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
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
 * 三个入口，逐个试：
 * 1. `SurfaceControlViewHost#setView` —— 实测 Flyme 不从这里建卡片（setView=0）
 * 2. `SurfaceControl.Transaction#setWindowCrop` —— 实测也不走（crop=0）
 * 3. `ViewRootImpl#setView` + 根视图每帧 `OnPreDraw` —— 本轮新加。
 *    不管卡片在哪扇窗里，只要它是这棵视图树上的一个 View，量高就会在 preDraw 之前落定，
 *    我们在画之前就能读到它的高度，天然是「同帧」。
 *
 * 这一版**只记账、不参与让位**：先把「哪扇窗、哪个 View、收起和展开各多高」量出来，
 * 确认之后再接进让位链路。探针写崩了只会让诊断少几行，不会动状态栏。
 */
internal object LiveCardProbe {

    private const val MAX = 24

    private const val SCAN_NODES = 220

    private const val SCAN_GAP_MS = 8L

    private val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    private val watched: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** 已经挂上 preDraw 的窗口根视图 */
    private val roots: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /** 每扇窗上一帧量到的卡片：h / top */
    private val lastOf = WeakHashMap<View, IntArray>()

    private val hist = ArrayList<String>(MAX)

    private val winList = LinkedHashSet<String>()

    @Volatile
    private var installed = false

    @Volatile
    private var setViewCalls = 0

    @Volatile
    private var hookCount = 0

    @Volatile
    private var cropHits = 0

    @Volatile
    private var rootCalls = 0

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

    @Volatile
    private var cardH = -1

    @Volatile
    private var cardTop = -1

    @Volatile
    private var cardTy = -1

    @Volatile
    private var cardDesc = ""

    @Volatile
    private var cardAt = 0L

    @Volatile
    private var scanAt = 0L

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
        // 第三入口：每扇窗的根视图。装的时候 SystemUI 刚起来，所有窗都在我们之后建，
        // 所以能一扇不漏地挂上 preDraw。
        val vri = Hooks.findClass("android.view.ViewRootImpl", cl)
        if (vri != null) {
            hookCount += Hooks.hookAll(vri, "setView") { p -> onRootSet(p.args) }
        }
        Hooks.log("卡片探针：hooks=$hookCount（ViewRootImpl=${vri != null}）")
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

    // ── 第三入口：窗口根视图 ───────────────────────────────────────────────

    private fun onRootSet(args: Array<Any?>?) {
        val root = args?.getOrNull(0) as? View ?: return
        val lp = args?.getOrNull(1) as? android.view.WindowManager.LayoutParams
        rootCalls++
        if (screenW <= 0) {
            screenW = runCatching { root.resources.displayMetrics.widthPixels }.getOrDefault(0)
        }
        val ty = lp?.type ?: -1
        synchronized(winList) {
            if (winList.size < 30) {
                winList.add("ty$ty ${lp?.width}x${lp?.height} ${root.javaClass.simpleName}")
            }
        }
        // 只挂「通栏或满屏」的窗：卡片展开后一定占满宽度，小窗（角标、音量条）每帧扫一遍纯属浪费
        val wpx = lp?.width ?: ViewGroup.LayoutParams.MATCH_PARENT
        val full = wpx == ViewGroup.LayoutParams.MATCH_PARENT || wpx >= (screenW * 0.9f).toInt()
        if (!full) return
        if (!roots.add(root)) return
        runCatching {
            root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    runCatching { scan(root, ty) }
                    return true
                }
            })
        }
    }

    /** 每帧画之前量一遍：哪一层的宽够通栏、高在 100~900、贴着顶部 */
    private fun scan(root: View, ty: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - scanAt < SCAN_GAP_MS) return
        scanAt = now
        val w0 = screenW
        if (w0 <= 0) return
        val need = w0 * 0.9f

        var bestH = -1
        var bestTop = -1
        var bestDesc = ""
        val stack = ArrayList<View>(48)
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < SCAN_NODES) {
            val v = stack.removeAt(stack.size - 1)
            visited++
            if (v.visibility != View.VISIBLE) continue
            val w = v.width
            val h = v.height
            if (w >= need && h in 100..900) {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                val top = loc[1]
                if (top in 16..520 && h > bestH) {
                    bestH = h
                    bestTop = top
                    bestDesc = describe(v)
                }
            }
            if (v is ViewGroup) {
                val n = v.childCount
                for (i in 0 until n) stack.add(v.getChildAt(i))
            }
        }

        val prev = lastOf[root]
        if (bestH < 0) {
            if (prev != null && prev[0] >= 0) {
                lastOf[root] = intArrayOf(-1, -1)
                pushEvent("收起", root.javaClass.simpleName, ty, -1, -1, "")
            }
            return
        }
        if (prev != null && kotlin.math.abs(prev[0] - bestH) < 6 &&
            kotlin.math.abs(prev[1] - bestTop) < 6
        ) return
        lastOf[root] = intArrayOf(bestH, bestTop)
        cardH = bestH
        cardTop = bestTop
        cardTy = ty
        cardDesc = bestDesc
        cardAt = now
        pushEvent("卡片", root.javaClass.simpleName, ty, bestH, bestTop, bestDesc)
    }

    private fun describe(v: View): String {
        val sb = StringBuilder(v.javaClass.simpleName)
        var p: View? = runCatching { v.parent as? View }.getOrNull()
        var depth = 0
        while (p != null && depth < 3) {
            sb.append('<').append(p.javaClass.simpleName)
            p = runCatching { p!!.parent as? View }.getOrNull()
            depth++
        }
        return sb.toString()
    }

    private fun pushEvent(kind: String, win: String, ty: Int, h: Int, top: Int, desc: String) {
        note("$kind $win ty$ty h=$h top=$top" + if (desc.isNotEmpty()) " $desc" else "")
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
        val now = if (cardAt > 0L) fmt.format(java.util.Date(cardAt)) else "未采"
        val winTxt = synchronized(winList) {
            if (winList.isEmpty()) "无" else winList.toList().takeLast(5).joinToString(",")
        }
        return "卡片探针 v497 hooks=$hookCount vr=$rootCalls setView=$setViewCalls crop=$cropHits " +
            "卡=h$cardH top=$cardTop ty$cardTy @$now($cardDesc) ｜ 窗:$winTxt ｜ $tail"
    }

    /** 详情（诊断页展开用） */
    fun historyText(): String = synchronized(hist) {
        if (hist.isEmpty()) "无" else hist.joinToString("\n")
    }
}
