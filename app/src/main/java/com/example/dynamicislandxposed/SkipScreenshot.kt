package com.example.dynamicislandxposed

import android.os.Build
import android.view.SurfaceControl
import android.view.View

/**
 * dev-826：让自己的窗口在系统截图里直接消失。
 *
 * 为什么非这样不可：
 * 整屏抓帧必然拍到胶囊自己，只能在事后抹。而胶囊行之间的间距只有 10dp 上下，
 * 抹掉一行时「镜像延展」只能从边缘外侧取色 —— 边缘外侧就是邻居，
 * 于是邻居的内容又被填回来，玻璃里就是一层层重影。外扩调小会漏边、调大会更糊，
 * 这条路本身是死的。
 *
 * Android 12 起 SurfaceControl 有 setSkipScreenshot：标记过的 Surface 不参与截图，
 * 合成时会露出它下面的真实背景。等于从源头就不存在「自己」，
 * 抹除那套（punchOut）对这一类窗口可以整个关掉。
 */
object SkipScreenshot {

    @Volatile
    var lastNote = "未尝试"
        private set

    @Volatile
    var okCount = 0
        private set

    /** 已经进过「截图跳过」的窗口：这些窗口里的玻璃不用再登记抹除矩形（否则会抹掉真背景） */
    private val skipped = java.util.WeakHashMap<android.view.View, Boolean>()

    fun isSkipped(v: android.view.View?): Boolean {
        if (v == null) return false
        // dev-879：窗口级标记打在容器/根 view 上，drawable 的 host 可能是它的子 view，
        // 沿父链向上查，整扇窗里的玻璃都算已跳过。
        var cur: android.view.View? = v
        while (cur != null) {
            val hit = synchronized(skipped) { skipped.containsKey(cur) }
            if (hit) return true
            cur = cur.parent as? android.view.View
        }
        return false
    }

    @Volatile
    var failCount = 0
        private set

    /**
     * 给这个 View 所在的窗口打上「截图时跳过」。
     *
     * @return true 表示已经生效（调用方就不用再登记抹除矩形了）
     */
    fun apply(view: View): Boolean {
        // dev-885：本机（Flyme 12 / Android 16）实测 setSkipScreenshot 并没有让无障碍整屏帧
        // 少掉自己的胶囊，但 dev-879 只要反射调用成功（okCount++）就会把自家所有窗从
        // punchOut 清单里剔掉，还让 GlassPillDrawable 不再登记 selfRect —— 结果快照里
        // 一直留着上一帧的胶囊本体（旧帧自身），拖拽时拖后腿的一侧只能采到旧胶囊的
        // 白雾，上拽只剩上边实时、下边慢半拍，反之亦然；dev-881 的邻行重字也是同一原因。
        // 这里统一停用「截图跳过」，所有整屏帧都老老实实走 punchOut（矩形按请求截屏那一刻取）。
        lastNote = "已停用（Flyme 截图不认 skipScreenshot，统一 punchOut）"
        return false
    }

    /** dev-885：旧实现留档，不再调用 */
    private fun applyLegacy(view: View): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            lastNote = "系统低于 12，不支持"
            failCount++
            return false
        }
        return try {
            // dev-829：走项目里已经验证过的那条路（BlurSweep 给行区域下发模糊时用的就是它）。
            // 之前自己反射 ViewRootImpl 找不到字段，是因为 Android 14 起窗口的 surface 换成了
            // SurfaceRootImpl，真正的 SurfaceControl 在它里面，字段名也改了。
            val raw = BlurSweep.surfaceControlOfWindow(view) ?: run {
                lastNote = "SC 取不到（${BlurSweep.lastScProbe}）"
                failCount++
                return false
            }
            val sc = asSurfaceControl(raw) ?: run {
                lastNote = "SC 类型不认识：${raw.javaClass.name}"
                failCount++
                return false
            }
            val tx = SurfaceControl.Transaction()
            val m = tx.javaClass.getMethod(
                "setSkipScreenshot",
                SurfaceControl::class.java,
                Boolean::class.javaPrimitiveType
            )
            m.invoke(tx, sc, true)
            tx.javaClass.getMethod("apply").invoke(tx)
            lastNote = "已设置（${raw.javaClass.simpleName}）"
            synchronized(skipped) { skipped[view] = true }
            okCount++
            true
        } catch (t: Throwable) {
            lastNote = "失败：${t.javaClass.simpleName} ${t.message}"
            failCount++
            false
        }
    }

    /** SurfaceRootImpl 之类的外壳里把真正的 SurfaceControl 掏出来 */
    private fun asSurfaceControl(o: Any): SurfaceControl? {
        if (o is SurfaceControl) return o
        var c: Class<*>? = o.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (!SurfaceControl::class.java.isAssignableFrom(f.type)) continue
                runCatching {
                    f.isAccessible = true
                    (f.get(o) as? SurfaceControl)?.let { return it }
                }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * 在 ViewRootImpl（含父类）里找类型为 SurfaceControl 的字段。
     *
     * 优先挑名字里带 blast / surface 的 —— BLAST 架构下真正参与合成的是那个，
     * 老的 mSurfaceControl 可能是个不生效的壳。
     */
    private fun findSurfaceControl(viewRoot: Any): SurfaceControl? {
        val hits = ArrayList<Pair<String, SurfaceControl>>()
        var c: Class<*>? = viewRoot.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (!SurfaceControl::class.java.isAssignableFrom(f.type)) continue
                runCatching {
                    f.isAccessible = true
                    val v = f.get(viewRoot) as? SurfaceControl ?: return@runCatching
                    if (runCatching { v.isValid }.getOrDefault(true)) hits.add(f.name to v)
                }
            }
            c = c.superclass
        }
        if (hits.isEmpty()) return null
        val prefer = hits.firstOrNull { (n, _) ->
            val l = n.lowercase()
            l.contains("blast") || l.contains("surface")
        }
        return (prefer ?: hits.first()).second
    }

    fun diag(): String = "截图跳过=${okCount}成/${failCount}败 ｜ 最近=$lastNote"
}