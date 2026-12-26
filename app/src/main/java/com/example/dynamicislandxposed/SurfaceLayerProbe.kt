package com.example.dynamicislandxposed

import java.util.Collections
import java.util.WeakHashMap

/**
 * 实况卡片的图层探针 —— 只读，不改任何行为。
 *
 * 背景：实况卡片是 `SurfaceControlViewHost` 画的，走 `WindowlessWindowManager`，
 * 所以它压根不在 `WindowManagerGlobal.mViews` 里（View 层看不到），
 * 但它在 WMS 里是一扇真窗口（无障碍能拿到 bounds）。
 *
 * 想绕过无障碍直接定位它，就得盯图层本身。一次 `SurfaceControl` 的生命周期：
 *
 *     SurfaceControl.Builder().setName("...") → build() → Transaction.setPosition(sc, x, y)
 *
 * 这里同时挂三处：
 *   1. `Builder#setName` —— 记下每个 builder 想叫什么；
 *   2. `Builder#build`   —— 把名字绑到产出的 SurfaceControl 上；
 *   3. `Transaction#setPosition` —— 只对名字命中关键词的 SC 记账（其余一律早退，
 *      这个方法每帧会被所有图层调用几十次，不能有额外开销）。
 *
 * 只读探针的产出走 [summary]，由 [LiveWindows] 拼进它回给 App 的那条 dump 里，
 * 所以诊断页能直接看到「SystemUI 到底建了哪些图层、哪个在动」。
 */
internal object SurfaceLayerProbe {

    private const val NAME_MAX = 200
    private const val POS_MAX = 12

    /** builder → 名字（builder 一般一次性，用完即弃） */
    private val builderName = WeakHashMap<Any, String>()

    /** SurfaceControl → 名字 */
    private val scName = WeakHashMap<Any, String>()

    /** 名字命中关键词的 SC，setPosition 时只认这一批 */
    private val watched: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    /** 全部图层名的出现次数（诊断用，最多记 [NAME_MAX] 个） */
    private val nameCount = LinkedHashMap<String, Int>()

    /** 关注图层的出现次数 */
    private val watchedCount = LinkedHashMap<String, Int>()

    /** 关注图层最近的 setPosition 轨迹 */
    private val posHist = ArrayList<String>(POS_MAX)
    private var lastPosKey = ""

    // dev-1134：长按详情转场期间的 starting/snapshot/leash 图层名事件，供 Shade 动画时间线取走。
    private val transitionEvents = ArrayDeque<String>()
    private var lastTransitionKey = ""
    private var lastTransitionAt = 0L
    private val transitionFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
    private val TRANSITION_KEYS = arrayOf(
        "snapshotstartingwindow", "startingwindow", "task-snapshot",
        "transition-leash", "animation leash", "screenshot rotation",
        "bounds for - notificationShade"
    )
    // dev-1156 §19.309：转场图层（starting/snapshot/leash）的位移/缩放/透明度轨迹，供间隙白卡探针（gaptgeo）取走。
    private val transGeo = ArrayDeque<String>(40)
    private var lastGeoKey = ""
    private val watchedTrans: MutableSet<Any> = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    @Volatile
    private var setPosCalls = 0

    @Volatile
    private var watchHits = 0

    private var installed = false

    // ── SCVH（SurfaceControlViewHost）：实况卡真正的宿主 ──
    // 证据链：SystemUI 所有窗口的视图树里没有 700..1080 x 90..420 的可见视图（卡候选=无），
    // 495 容器下面全是 0x0/GONE，WMS 窗口表里也没有卡 —— 但屏幕上明明挂着卡。
    // 那就只剩 SCVH 这条路：走 WindowlessWindowManager 托管子 surface，不建窗口、不进 mViews。
    // 这里记下 setView 的宿主视图与尺寸，以及该 surface 的 setPosition/setBufferSize，拼出屏幕上那块矩形。
    @Volatile
    private var scvhHits = 0

    private val scvhLast = ArrayList<String>(4)

    /** 图层名 → [x, y, w, h]，未知为 -1 */
    private val scvhRects = LinkedHashMap<String, IntArray>()

    /**
     * 图层名关键词。魅族自己的东西不一定叫 live/capsule：
     * Aicy 建议（实况的来源）也可能直接出现在图层名里，所以一并收。
     */
    private val KEYS = arrayOf("live", "capsule", "island", "suggestion", "aicy", "notice", "status")

    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    fun install(cl: ClassLoader) {
        if (installed) return
        installed = true

        val builderCls = Hooks.findClass("android.view.SurfaceControl\$Builder", cl)
        if (builderCls == null) {
            Hooks.log("层探针：找不到 SurfaceControl\$Builder")
            return
        }

        var n = 0
        // 1) 记名字
        n += Hooks.hookAll(builderCls, "setName") { p ->
            val name = p.args?.getOrNull(0) as? String
            val b = p.thisObject
            if (name != null && b != null) {
                builderName[b] = name
                countName(name)
            }
        }
        // 2) build 时把名字绑到 SC 上
        n += Hooks.hookAll(builderCls, "build") { p ->
            val b = p.thisObject ?: return@hookAll
            val name = builderName.remove(b) ?: return@hookAll
            val sc = p.result ?: return@hookAll
            scName[sc] = name
            if (looksInteresting(name)) {
                watched.add(sc)
                synchronized(watchedCount) {
                    watchedCount[name] = (watchedCount[name] ?: 0) + 1
                }
            }
            // dev-1156 §19.309：转场类图层（starting/snapshot/leash）登记到 watchedTrans，用来记位移/缩放轨迹。
            if (isTransitionName(name)) watchedTrans.add(sc)
        }

        // 3) 只盯关注图层的位移
        val txCls = Hooks.findClass("android.view.SurfaceControl\$Transaction", cl)
        if (txCls != null) {
            for (m in runCatching { txCls.declaredMethods }.getOrNull().orEmpty()) {
                if (m.name != "setPosition") continue
                val pt = m.parameterTypes
                if (pt.size != 3) continue
                if (pt[0].name != "android.view.SurfaceControl") continue
                if (pt[1] != Float::class.javaPrimitiveType) continue
                if (pt[2] != Float::class.javaPrimitiveType) continue
                if (Hooks.hookMethod(m) { p -> onSetPosition(p) }) n++
            }
        }

        // 4) SCVH：setView 是「有东西要托管一块 surface」的唯一入口
        val scvhCls = Hooks.findClass("android.view.SurfaceControlViewHost", cl)
        if (scvhCls != null) {
            n += Hooks.hookAll(scvhCls, "setView") { p -> onScvhSetView(p) }
        }
        // 5) 托管 surface 多大只有 setBufferSize 说得清（宿主视图本身常年 0x0）
        if (txCls != null) {
            for (m in runCatching { txCls.declaredMethods }.getOrNull().orEmpty()) {
                if (m.name != "setBufferSize") continue
                val pt = m.parameterTypes
                if (pt.size != 3) continue
                if (pt[0].name != "android.view.SurfaceControl") continue
                if (Hooks.hookMethod(m) { p -> onSetBufferSize(p) }) n++
            }
            // dev-1156 §19.309：转场图层的缩放/透明度/圆角轨迹（只记 watchedTrans 里的图层）。
            for (m in runCatching { txCls.declaredMethods }.getOrNull().orEmpty()) {
                val nm = m.name
                if (nm != "setScale" && nm != "setAlpha" && nm != "setCornerRadius") continue
                val pt = m.parameterTypes
                if (pt.isEmpty() || pt[0].name != "android.view.SurfaceControl") continue
                if (pt.size < 2 || pt[1] != Float::class.javaPrimitiveType) continue
                if (Hooks.hookMethod(m) { p -> onTransGeo(p, nm) }) n++
            }
        }

        Hooks.log("层探针：hooks=$n builder=${builderCls.name} scvh=${scvhCls?.name ?: "无"}")
    }

    private fun onSetPosition(p: HookParam) {
        setPosCalls++
        val sc = p.args?.getOrNull(0) ?: return
        // dev-1156 §19.309：转场图层（starting/snapshot/leash）的位移单独记，供间隙白卡探针取走。
        if (watchedTrans.contains(sc)) {
            val tx = (p.args?.getOrNull(1) as? Float) ?: 0f
            val ty = (p.args?.getOrNull(2) as? Float) ?: 0f
            recordGeo(sc, "pos", "${tx.toInt()},${ty.toInt()}")
        }
        // 绝大多数调用在这里就被挡掉：watched 里只有几扇
        if (!watched.contains(sc)) return
        val x = (p.args?.getOrNull(1) as? Float) ?: 0f
        val y = (p.args?.getOrNull(2) as? Float) ?: 0f
        val key = "$x,$y"
        if (key == lastPosKey) return
        lastPosKey = key
        watchHits++
        val nm = scName[sc] ?: "?"
        if (nm.startsWith("SCVH:")) {
            synchronized(scvhRects) {
                val cur = scvhRects.getOrPut(nm) { intArrayOf(-1, -1, -1, -1) }
                cur[0] = x.toInt()
                cur[1] = y.toInt()
            }
        }
        synchronized(posHist) {
            posHist.add("${fmt.format(java.util.Date())} $nm @${x.toInt()},${y.toInt()}")
            while (posHist.size > POS_MAX) posHist.removeAt(0)
        }
    }

    private fun onScvhSetView(p: HookParam) {
        val host = p.thisObject ?: return
        val v = p.args?.firstOrNull { it is android.view.View } as? android.view.View ?: return
        scvhHits++
        val cls = v.javaClass.simpleName
        // setView(View, int, int) 的两个 int 才是托管 surface 的目标尺寸；
        // 宿主视图在 WindowlessWindowManager 里不被测量，常年 0x0。
        val ints = p.args?.filterIsInstance<Int>() ?: emptyList()
        var w = if (ints.size >= 2) ints[0] else -1
        var h = if (ints.size >= 2) ints[1] else -1
        if (w <= 0) w = v.width
        if (h <= 0) h = v.height
        val sc = runCatching {
            val pkg = host.javaClass.getMethod("getSurfacePackage").invoke(host)
            if (pkg == null) null else pkg.javaClass.getMethod("getSurfaceControl").invoke(pkg)
        }.getOrNull()
        if (sc != null) {
            val nm = "SCVH:" + cls
            scName[sc] = nm
            watched.add(sc)
            synchronized(scvhRects) {
                val cur = scvhRects.getOrPut(nm) { intArrayOf(-1, -1, -1, -1) }
                if (w > 0) cur[2] = w
                if (h > 0) cur[3] = h
            }
        }
        synchronized(scvhLast) {
            scvhLast.add(fmt.format(java.util.Date()) + " " + cls + " " + w + "x" + h)
            while (scvhLast.size > 4) scvhLast.removeAt(0)
        }
    }

    private fun onSetBufferSize(p: HookParam) {
        val sc = p.args?.getOrNull(0) ?: return
        val nm = scName[sc] ?: return
        if (!nm.startsWith("SCVH:")) return
        val w = (p.args?.getOrNull(1) as? Int) ?: return
        val h = (p.args?.getOrNull(2) as? Int) ?: return
        synchronized(scvhRects) {
            val cur = scvhRects.getOrPut(nm) { intArrayOf(-1, -1, -1, -1) }
            cur[2] = w
            cur[3] = h
        }
    }

    /** 诊断：SCVH 托管出来的矩形，底 = y + h 就是卡片可见底边 */
    fun scvhText(): String {
        val sb = StringBuilder("命中=" + scvhHits)
        synchronized(scvhRects) {
            if (scvhRects.isEmpty()) {
                sb.append(" 矩形=无")
            } else {
                sb.append(" 矩形=[")
                for ((nm, r) in scvhRects.entries.take(4)) {
                    sb.append(nm.removePrefix("SCVH:")).append(' ')
                    sb.append(if (r[2] > 0) r[2] else -1).append('x').append(if (r[3] > 0) r[3] else -1)
                    sb.append('@').append(r[0]).append(',').append(r[1])
                    if (r[1] >= 0 && r[3] > 0) sb.append(" 底=").append(r[1] + r[3])
                    sb.append(" | ")
                }
                sb.append(']')
            }
        }
        synchronized(scvhLast) {
            if (scvhLast.isNotEmpty()) sb.append(" 最近=").append(scvhLast.joinToString(" › "))
        }
        return sb.toString()
    }

    private fun countName(name: String) {
        synchronized(nameCount) {
            if (nameCount.containsKey(name)) {
                nameCount[name] = (nameCount[name] ?: 0) + 1
            } else if (nameCount.size < NAME_MAX) {
                nameCount[name] = 1
            }
        }
        recordTransitionName(name)
    }

    private fun recordTransitionName(name: String) {
        val lower = name.lowercase(java.util.Locale.US)
        if (TRANSITION_KEYS.none { lower.contains(it) }) return
        val now = android.os.SystemClock.uptimeMillis()
        // 同一 leash/starting 层可能在短时间内重复 setName，保留首次与间隔超过 1s 的重建。
        if (name == lastTransitionKey && now - lastTransitionAt < 1000L) return
        lastTransitionKey = name
        lastTransitionAt = now
        // dev-1156 §19.309：附带创建该图层的调用栈（跳过本模块与 SurfaceControl 自身帧），用来指名道姓建层的人。
        val stk = shortStack()
        val line = "${transitionFmt.format(java.util.Date())} $name" +
            (if (stk.isNotEmpty()) " <- $stk" else "")
        synchronized(transitionEvents) {
            transitionEvents.addLast(line)
            while (transitionEvents.size > 40) transitionEvents.removeFirst()
        }
    }

    /** dev-1156 §19.309：转场图层的位移/缩放/透明度轨迹事件。 */
    private fun onTransGeo(p: HookParam, what: String) {
        val sc = p.args?.getOrNull(0) ?: return
        if (!watchedTrans.contains(sc)) return
        val v1 = (p.args?.getOrNull(1) as? Float) ?: return
        val v2 = p.args?.getOrNull(2) as? Float
        val valStr = if (v2 != null && what == "setScale") "%.3f,%.3f".format(v1, v2)
        else "%.3f".format(v1)
        recordGeo(sc, what.removePrefix("set").lowercase(java.util.Locale.US), valStr)
    }

    private fun recordGeo(sc: Any, what: String, valStr: String) {
        val nm = scName[sc] ?: "?"
        val key = "$nm|$what|$valStr"
        synchronized(transGeo) {
            if (key == lastGeoKey) return
            lastGeoKey = key
            transGeo.addLast("${transitionFmt.format(java.util.Date()).substring(0, 12)} ${nm.take(34)} $what=$valStr")
            while (transGeo.size > 36) transGeo.removeFirst()
        }
    }

    /** dev-1156 §19.309：间隙探针取走转场图层几何轨迹。 */
    fun drainTransGeo(): List<String> = synchronized(transGeo) {
        if (transGeo.isEmpty()) emptyList()
        else transGeo.toList().also { transGeo.clear() }
    }

    private fun isTransitionName(name: String): Boolean {
        val lower = name.lowercase(java.util.Locale.US)
        return TRANSITION_KEYS.any { lower.contains(it) }
    }

    private fun shortStack(): String = runCatching {
        val st = Throwable().stackTrace
        val out = ArrayList<String>(3)
        for (e in st) {
            val cn = e.className
            if (cn.startsWith("com.example.dynamicislandxposed")) continue
            if (cn.contains("SurfaceLayerProbe")) continue
            if (cn.startsWith("java.lang.Thread") || cn.startsWith("android.os.")) continue
            if (cn.startsWith("android.view.SurfaceControl")) continue
            out.add("${cn.substringAfterLast('.')}.${e.methodName}:${e.lineNumber}")
            if (out.size >= 3) break
        }
        out.joinToString("<-")
    }.getOrDefault("")

    /** dev-1134：Shade 动画探针轮询后取走转场图层事件，避免同一事件重复刷时间线。 */
    fun drainTransitionEvents(): List<String> = synchronized(transitionEvents) {
        if (transitionEvents.isEmpty()) emptyList()
        else transitionEvents.toList().also { transitionEvents.clear() }
    }

    /** dev-1135：新手势 DOWN 时丢弃上一轮残留 leash/starting surface 事件。 */
    fun clearTransitionEvents() {
        synchronized(transitionEvents) { transitionEvents.clear() }
        synchronized(transGeo) { transGeo.clear() }
        lastGeoKey = ""
        lastTransitionKey = ""
        lastTransitionAt = 0L
    }

    private fun looksInteresting(name: String): Boolean =
        KEYS.any { name.contains(it, true) }

    /**
     * 一行摘要，供诊断页显示。
     *
     * 刻意不塞 `setPosCalls` 这种一直变的计数：这段会被拼进 [LiveWindows] 回给 App 的 dump，
     * 而那条通道按「内容变了才推」去重，放个心跳数字进去会让它每 400ms 白推一次。
     *
     * 没有关键词命中时直接把全部名字摊开——09:05 实测 10 个图层一个都没带
     * live/capsule/island，得靠肉眼看出来它们到底叫什么。
     */
    fun summary(): String {
        if (!installed) return "层探针未装"
        val total = synchronized(nameCount) { nameCount.size }
        val top = synchronized(watchedCount) {
            watchedCount.entries.sortedByDescending { it.value }.take(4)
                .map { it.key }
        }
        if (top.isNotEmpty()) return "层=${total}个 ｜ " + top.joinToString(" ")
        val names = synchronized(nameCount) { nameCount.keys.take(12) }
        return if (names.isEmpty()) "层=0个（还没建过图层）"
        else "层=${total}个·无命中：" + names.joinToString(" ")
    }

    /** 关注图层最近去过哪些坐标（诊断用，不参与推送去重） */
    fun historyText(): String = synchronized(posHist) {
        if (posHist.isEmpty()) "无" else posHist.joinToString(" ； ")
    }

    /** 调用量：只在用户点开诊断时读，不进推送内容 */
    fun counters(): String = "setPos=$setPosCalls 关注命中=$watchHits"
}
