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
 * 学 `sisjxj/FlymeIsland` 的 `CameraIslandLayout#updateInputRegion()`：
 * 用公开 API `View#getRootSurfaceControl()` 拿到 `AttachedSurfaceControl`，
 * 再 `setTouchableRegion(Region)`。这样：
 * - 窗口矩形里没画东西的透明区域不再吃掉下面 App 的点击；
 * - 胶囊/面板滑出屏幕、alpha=0 之后立刻变成「不可点」，不会再留一块看不见却抢点击的残影。
 *
 * 只做区域裁剪，不动窗口数量与层级，所以对现有动画与排序没有影响。
 */
object IslandTouchRegion {

    private const val TAG = "DynamicIsland"
    private val lastApplied = WeakHashMap<View, Region>()

    fun attach(root: View) {
        if (Build.VERSION.SDK_INT < 33) return
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refresh(root) }
        runCatching {
            root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    refresh(root)
                    return true
                }
            })
        }
        root.post { refresh(root) }
    }

    fun refresh(root: View) {
        if (Build.VERSION.SDK_INT < 33) return
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return

        val region = Region()
        if (root.visibility == View.VISIBLE && root.alpha > 0f) {
            val union = Rect()
            if (collect(root, union)) {
                val pad = (root.resources.displayMetrics.density * 2).toInt()
                union.inset(-pad, -pad)
                union.intersect(0, 0, w, h)
                region.set(union)
            } else {
                region.set(0, 0, w, h)
            }
            // 安全阀：内容还没量好时算出空区域/极窄区域，会把整个窗口变成不可点，
            // 表现就是「胶囊看得到但点了没反应」。这种时候宁可整窗可点。
            val area = region.bounds.width().toLong() * region.bounds.height()
            if (area < w.toLong() * h / 10) region.set(0, 0, w, h)
        }
        // 空 Region = 这一帧完全不可点：正好对应「已经收回/滑走」的状态
        val previous = lastApplied[root]
        if (previous != null && previous == region) return
        val surface = runCatching { root.rootSurfaceControl }.getOrNull() ?: return
        val ok = runCatching { surface.setTouchableRegion(Region(region)) }.isSuccess
        if (ok) lastApplied[root] = region else Log.d(TAG, "setTouchableRegion failed")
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
