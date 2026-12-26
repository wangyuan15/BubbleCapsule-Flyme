package com.example.dynamicislandxposed

import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import java.util.Collections
import java.util.WeakHashMap

/**
 * dev-1036 §19.196：全局限指跟踪，只提供「指尖光晕」的坐标和强度，不消费任何触摸事件。
 *
 * 每个胶囊触摸入口在事件开头调用 [onTouch] 即可；点击/横滑/上下滑的判定逻辑不变。
 * 按下 140ms 平滑升到 1，抬手/取消后 220ms 淡出；期间只重绘注册过的 [Drawable]。
 */
object GlassTouchGlow {

    private const val RAMP_MS = 140L
    private const val FADE_MS = 220L
    private const val FRAME_MS = 16L

    private val handler = Handler(Looper.getMainLooper())
    private val targets: MutableSet<Drawable> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Drawable, Boolean>()))

    @Volatile
    private var active = false
    @Volatile
    private var downAt = 0L
    @Volatile
    private var releaseAt = 0L
    @Volatile
    private var screenX = 0f
    @Volatile
    private var screenY = 0f
    private var tickScheduled = false

    private val tick = object : Runnable {
        override fun run() {
            tickScheduled = false
            broadcastInvalidate()
            if (animating(SystemClock.uptimeMillis())) scheduleTick()
        }
    }

    fun register(drawable: Drawable) {
        targets.add(drawable)
    }

    /** 纯观察入口：不改事件、不返回结果，调用方照常走原有触摸逻辑。 */
    fun onTouch(event: MotionEvent?) {
        if (event == null) return
        val now = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                active = true
                downAt = now
                releaseAt = 0L
                screenX = event.rawX
                screenY = event.rawY
                scheduleTick()
                broadcastInvalidate()
            }
            MotionEvent.ACTION_MOVE -> if (active) {
                screenX = event.rawX
                screenY = event.rawY
                broadcastInvalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (active) {
                val idx = event.actionIndex
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    screenX = event.getRawX(idx)
                    screenY = event.getRawY(idx)
                }
                broadcastInvalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (active) {
                active = false
                releaseAt = now
                scheduleTick()
                broadcastInvalidate()
            }
        }
    }

    fun animating(now: Long = SystemClock.uptimeMillis()): Boolean = when {
        active -> now - downAt < RAMP_MS
        releaseAt != 0L -> now - releaseAt < FADE_MS
        else -> false
    }

    fun intensity(now: Long = SystemClock.uptimeMillis()): Float {
        if (active) {
            val f = ((now - downAt).coerceAtLeast(0L).toFloat() / RAMP_MS).coerceIn(0f, 1f)
            return f * f * (3f - 2f * f)
        }
        val rel = releaseAt
        if (rel == 0L) return 0f
        val f = (1f - (now - rel).toFloat() / FADE_MS).coerceIn(0f, 1f)
        return f * f
    }

    fun pointerX(): Float = screenX
    fun pointerY(): Float = screenY

    private fun scheduleTick() {
        if (tickScheduled) return
        tickScheduled = true
        handler.postDelayed(tick, FRAME_MS)
    }

    private fun broadcastInvalidate() {
        val snapshot = synchronized(targets) { targets.toList() }
        for (d in snapshot) runCatching { d.invalidateSelf() }
    }
}