package com.example.dynamicislandxposed

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout

/**
 * 行离场后的补位上滑与旧 top 记录。
 *
 * 只动 translationY，不改行可见性、内容、计时或业务状态；窗口高度仍由
 * MediaIslandView 的 syncWindowHeight 用同一曲线收缩。
 */
internal class MediaRowReflow(private val host: Host) {

    interface Host {
        val stack: LinearLayout?
        val reflowAnimators: HashMap<View, ValueAnimator>

        fun visibleRows(): List<View>
    }

    /** 收掉一行前：记下仍在场各行在父布局里的 top，供补位动画算上滑距离 */
    fun topsBeforeHidden(except: View?): Map<View, Int> =
        host.visibleRows().filter { it != except }.associateWith { it.top }

    /**
     * 某一行离场后，原本被它挤在下面的行顺着空隙平滑上滑补位。
     *
     * 只动 translationY，不改任何行的可见性、内容、计时或业务状态。
     * 起跑点必须在「新位置已经排好、但还没上屏」的那一帧确定：用一次性的
     * OnLayoutChangeListener 读重排后的真实 top，再把行压回旧位置，随后动画归零。
     * ——以前用 post 里比新旧 top：post 往往跑在重排之前，delta 算成 0，
     * 补位就成了瞬移；或者行先跳到新位置再被压回去，闪一下。
     *
     * 窗口底边由 syncWindowHeight 用同一条 190ms 曲线一起收，
     * 行上滑和窗口变矮同步，任何一帧都不会越过底边被裁掉（就是「从黑边里钻出来」）。
     */
    fun animateRowReflow(oldTops: Map<View, Int>, removedTop: Int) {
        if (!CapsuleAnimator.ENABLED) return
        val parent = host.stack ?: return
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                parent.removeOnLayoutChangeListener(this)
                startReflow(oldTops, removedTop)
            }
        }
        parent.addOnLayoutChangeListener(listener)
    }

    /** 重排已生效：把下面的行压回旧位置，再用 190ms（与窗口收缩同曲线）滑回新位置 */
    private fun startReflow(oldTops: Map<View, Int>, removedTop: Int) {
        host.visibleRows().forEach { v ->
            val old = oldTops[v] ?: return@forEach
            if (old <= removedTop + 1) return@forEach
            val delta = (old - v.top).toFloat()
            if (delta <= 1f) return@forEach
            host.reflowAnimators.remove(v)?.cancel()
            v.translationY = delta
            val anim = ValueAnimator.ofFloat(delta, 0f).apply {
                duration = CapsuleSwipe.Y_SHIFT_MS
                interpolator = DecelerateInterpolator(1.5f)
                addUpdateListener { v.translationY = it.animatedValue as Float }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        host.reflowAnimators.remove(v)
                        v.translationY = 0f
                    }
                })
            }
            host.reflowAnimators[v] = anim
            anim.start()
        }
    }
}