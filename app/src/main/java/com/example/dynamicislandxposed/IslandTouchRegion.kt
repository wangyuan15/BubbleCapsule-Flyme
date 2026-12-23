package com.example.dynamicislandxposed

import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.util.WeakHashMap

/**
 * 让窗口的「可点区域」跟着真正画出来的形状走，而不是整块矩形窗口。
 *
 * 大胶囊窗口铺满屏宽（行从侧面飞入不被 surface 裁），但铺满等于整条横带都吃触摸：
 * 胶囊两侧的透明区点不动下面的游戏/应用。这里两条路一起上：
 *
 * ① 输入层的区域（真正决定触摸路由的）：`ViewTreeObserver#OnComputeInternalInsetsListener`
 *    + `TOUCHABLE_INSETS_REGION`。`InternalInsetsInfo` 在 AOSP 里是 @hide，只能反射挂；
 *    ViewRootImpl 每帧把它塞进 AttachInfo，relayout 时交给 WMS 变成 InputWindowHandle
 *    的 touchableRegion。**只做 ② 不顶用**：`AttachedSurfaceControl#setTouchableRegion`
 *    改的是 surface，输入系统不认，dev-25 实测横屏游戏里两侧照样点不动。
 * ② surface 层的区域（渲染/命中一致性）：公开 API `rootSurfaceControl.setTouchableRegion`。
 *
 * 都不动窗口尺寸，所以不会把「新消息弹出抖一下」带回来。
 */
object IslandTouchRegion {

    private const val TAG = "DynamicIsland"
    private const val TOUCHABLE_INSETS_REGION = 3

    private val lastApplied = WeakHashMap<View, Region>()
    private val insetsHooked = WeakHashMap<View, Boolean>()
    private val surfaceHooked = WeakHashMap<View, Boolean>()
    /** 指定「按哪个子 View 的矩形算可点区」：宿主大胶囊行窗 root 下是带顶部上浮 padding 的 column，需按行本身算 */
    private val shapeTargets = WeakHashMap<View, View>()

    /** 诊断：insets(次数) / surface / 无 */
    @Volatile
    var mode: String = "无"
        private set
    private var insetsHits = 0

    fun attach(root: View) {
        shapeTargets.remove(root)
        attachSurface(root)
        attachInsets(root)
        root.post { refresh(root) }
    }

    /** 同样的挂法，但可点区只按 [shapeView] 在 root 内的实际矩形（含 translation）算 */
    fun attach(root: View, shapeView: View) {
        shapeTargets[root] = shapeView
        attachSurface(root)
        attachInsets(root)
        root.post { refresh(root) }
    }

    // ------------------------------------------------------------------ ① 输入层

    private fun attachInsets(root: View) {
        if (Build.VERSION.SDK_INT < 30) return
        if (insetsHooked[root] == true) return
        val ok = runCatching {
            val cls = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
            val proxy = java.lang.reflect.Proxy.newProxyInstance(cls.classLoader, arrayOf(cls)) { _, m, args ->
                if (m != null && m.name == "onComputeInternalInsets" && !args.isNullOrEmpty()) {
                    runCatching { fillInsets(root, args[0]) }
                }
                null
            }
            val vto = root.viewTreeObserver
            vto.javaClass.getMethod("addOnComputeInternalInsetsListener", cls).invoke(vto, proxy)
            true
        }.getOrDefault(false)
        if (ok) {
            insetsHooked[root] = true
            mode = "insets(0)"
            // 挂上之后要一次 relayout，新的 touchableInsets 才会交给 WMS
            root.post { runCatching { root.requestLayout() } }
            Log.d(TAG, "touch region: insets listener hooked")
        } else {
            Log.w(TAG, "touch region: insets listener not available")
        }
    }

    /** 回调里按当前形状写 touchableRegion（坐标就是窗口坐标，root 贴在窗口 0,0） */
    private fun fillInsets(root: View, info: Any) {
        val cls = info.javaClass
        cls.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
            .invoke(info, TOUCHABLE_INSETS_REGION)
        val region = cls.getMethod("getTouchableRegion").invoke(info) as? Region ?: return
        region.set(computeRegion(root))
        insetsHits++
        mode = "insets($insetsHits)"
    }

    // ------------------------------------------------------------------ ② surface 层

    private fun attachSurface(root: View) {
        if (Build.VERSION.SDK_INT < 33) return
        if (surfaceHooked[root] == true) return
        surfaceHooked[root] = true
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refreshSurface(root) }
        runCatching {
            root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    refreshSurface(root)
                    return true
                }
            })
        }
    }

    private fun refreshSurface(root: View) {
        if (Build.VERSION.SDK_INT < 33) return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return

        val region = computeRegion(root)
        val previous = lastApplied[root]
        if (previous != null && previous == region) return
        val surface = runCatching { root.rootSurfaceControl }.getOrNull() ?: return
        val ok = runCatching { surface.setTouchableRegion(Region(region)) }.isSuccess
        if (ok) lastApplied[root] = region else Log.d(TAG, "setTouchableRegion failed")
    }

    fun refresh(root: View) {
        refreshSurface(root)
        runCatching { root.requestLayout() }
    }

    /** dev-1025：只读诊断：View 实际尺寸/透明度与最近一次 surface 触摸区域 */
    fun regionDiag(root: View): String {
        val b = lastApplied[root]?.bounds
        return "mode=$mode root=${root.width}x${root.height} a=${"%.2f".format(root.alpha)} " +
            "vis=${root.visibility} region=${b?.flattenToString() ?: "无"}"
    }

    // ------------------------------------------------------------------ 形状

    /**
     * 真正画着东西的区域（窗口坐标）。窗口隐藏/全透明 = 空区域（这一帧完全不可点，
     * 正好对应「已经收回/滑走」）。
     */
    private fun computeRegion(root: View): Region {
        val w = root.width
        val h = root.height
        val region = Region()
        if (w <= 0 || h <= 0) return region
        if (root.visibility != View.VISIBLE || root.alpha <= 0f) return region

        val target = shapeTargets[root]
        if (target != null) {
            if (target.visibility != View.VISIBLE || target.alpha <= 0f ||
                target.width <= 0 || target.height <= 0
            ) return region
            val r = boundsIn(root, target)
            val pad = (root.resources.displayMetrics.density * 2).toInt()
            r.inset(-pad, -pad)
            r.intersect(0, 0, w, h)
            if (!r.isEmpty) region.set(r)
            return region
        }
        val union = Rect()
        if (!collect(root, union)) {
            // 安全阀：一个可见子 View 都算不出来时，宁可整窗可点，
            // 否则表现是「胶囊看得到但点了没反应」。
            region.set(0, 0, w, h)
            return region
        }
        val pad = (root.resources.displayMetrics.density * 2).toInt()
        union.inset(-pad, -pad)
        union.intersect(0, 0, w, h)
        region.set(union)
        // 算出来极窄也退回整窗：内容还没量好时不至于整窗变死区
        val area = region.bounds.width().toLong() * region.bounds.height()
        if (area < w.toLong() * h / 10) region.set(0, 0, w, h)
        return region
    }

    private fun collect(root: View, out: Rect): Boolean {
        val group = root as? ViewGroup ?: run {
            out.set(0, 0, root.width, root.height)
            return true
        }
        var found = false
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE || child.alpha <= 0f) continue
            if (child.width <= 0 || child.height <= 0) continue
            val r = boundsIn(root, child)
            if (found) out.union(r) else { out.set(r); found = true }
        }
        return found
    }

    /** 子 View 在 root 坐标系里的矩形（把 translation 也算进去，动画中途也对得上） */
    private fun boundsIn(root: View, child: View): Rect {
        var left = 0f
        var top = 0f
        var v: View = child
        while (v !== root) {
            left += v.x
            top += v.y
            val parent = v.parent as? View ?: break
            v = parent
        }
        return Rect(
            left.toInt(), top.toInt(),
            (left + child.width).toInt(), (top + child.height).toInt()
        )
    }
}
