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

    @Volatile
    private var setPosCalls = 0

    @Volatile
    private var watchHits = 0

    private var installed = false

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

        Hooks.log("层探针：hooks=$n builder=${builderCls.name}")
    }

    private fun onSetPosition(p: HookParam) {
        setPosCalls++
        val sc = p.args?.getOrNull(0) ?: return
        // 绝大多数调用在这里就被挡掉：watched 里只有几扇
        if (!watched.contains(sc)) return
        val x = (p.args?.getOrNull(1) as? Float) ?: 0f
        val y = (p.args?.getOrNull(2) as? Float) ?: 0f
        val key = "$x,$y"
        if (key == lastPosKey) return
        lastPosKey = key
        watchHits++
        val nm = scName[sc] ?: "?"
        synchronized(posHist) {
            posHist.add("${fmt.format(java.util.Date())} $nm @${x.toInt()},${y.toInt()}")
            while (posHist.size > POS_MAX) posHist.removeAt(0)
        }
    }

    private fun countName(name: String) {
        synchronized(nameCount) {
            if (nameCount.containsKey(name)) {
                nameCount[name] = (nameCount[name] ?: 0) + 1
            } else if (nameCount.size < NAME_MAX) {
                nameCount[name] = 1
            } else {
                return
            }
        }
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
