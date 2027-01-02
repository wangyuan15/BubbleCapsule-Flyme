package com.example.dynamicislandxposed

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.animation.AccelerateDecelerateInterpolator
import java.util.Calendar

/**
 * dev-1302 §19.457：胶囊盒（常驻花窗）轻量防烧屏。
 *
 * 只处理常驻花窗（状态栏注入花 / DockBus 本地花窗 / IslandView 岛窗花）：
 *  - 每 60 秒在 8 个固定格点间轮换，横向 ±8dp、纵向 ±2dp，700ms 缓动；
 *  - 只改窗口 x/y 与花内容层 alpha，不改尺寸/圆角/玻璃/AGSL/模糊/颜色；
 *  - 锁屏或夜间(00:00-07:00) 花内容层再乘 0.9，触摸/播放变化/新通知短暂恢复 1.0；
 *  - 手指按住、位置调整、预览、面板展开、实况让位、转屏/重建时暂停，结束后约 3 秒恢复。
 */
internal object FlowerBurnIn {

    const val STEP_MS = 60_000L
    const val ANIM_MS = 700L
    const val AMP_X_DP = 8f
    const val AMP_Y_DP = 2f
    const val DIM_FACTOR = 0.9f
    const val KICK_MS = 3_000L
    const val RESUME_MS = 3_000L
    const val ALPHA_POLL_MS = 5_000L

    private val POINTS = arrayOf(
        floatArrayOf(-1f, 0f),
        floatArrayOf(-1f, -1f),
        floatArrayOf(0f, -1f),
        floatArrayOf(1f, -1f),
        floatArrayOf(1f, 0f),
        floatArrayOf(1f, 1f),
        floatArrayOf(0f, 1f),
        floatArrayOf(-1f, 1f)
    )

    private class Target(
        val key: Any,
        val ctx: Context,
        val move: (Float, Float) -> Unit,
        val alpha: (Float) -> Unit,
        val pause: () -> String?
    )

    private val handler = Handler(Looper.getMainLooper())
    private val targets = LinkedHashMap<Any, Target>()
    private val touching = HashSet<Any>()
    private var started = false
    private var point = 0
    private var curDx = 0f
    private var curDy = 0f
    private var lastStepAt = 0L
    private var pausedReason = ""
    private var moveAnim: ValueAnimator? = null
    private var lastAlpha = -1f
    private var brightUntil = 0L
    private var screenPaused = false
    // dev-1393 §19.564：亮灭屏即时监听（广播），亮屏立即归位、息屏立即进入防烧屏轮换节拍。
    private var screenReceiverRegistered = false
    private var screenReceiverCtx: Context? = null
    @Volatile private var lastInteractive: Boolean? = null
    @Volatile private var screenOnCnt = 0L
    @Volatile private var screenOffCnt = 0L

    // 宿主进程配置副本（SystemUI 读不到 App prefs，由 CONFIG 广播下发）
    @Volatile private var hostAlphaPct = 100
    @Volatile private var hostEnabled = true
    @Volatile private var hostAdjust = false
    @Volatile private var hostReceived = false

    fun applyHostConfig(alphaPercent: Int, burnIn: Boolean, adjust: Boolean = false) {
        hostAlphaPct = alphaPercent.coerceIn(50, 100)
        hostEnabled = burnIn
        hostAdjust = adjust
        hostReceived = true
        refreshAll()
        ensureTicker()
    }

    fun hostAdjusting(adjusting: Boolean) {
        hostAdjust = adjusting
    }

    private fun isHost(): Boolean = GlassStyle.hostProcess

    fun alphaPercent(context: Context): Int =
        if (isHost()) (if (hostReceived) hostAlphaPct else 100)
        else IslandPrefs.flowerAlphaPercent(context)

    fun enabled(context: Context): Boolean =
        if (isHost()) (if (hostReceived) hostEnabled else true)
        else IslandPrefs.flowerBurnInEnabled(context)

    fun currentDxDp(): Float = curDx
    fun currentDyDp(): Float = curDy

    private fun lockedNow(context: Context): Boolean {
        if (isHost()) return runCatching { HostLockWatcher.isLocked() }.getOrDefault(false)
        if (!GlassSnapshot.lockStateStale(8_000L)) return GlassSnapshot.lockScreenNow()
        return runCatching {
            (context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        }.getOrDefault(false)
    }

    /** dev-1303 §19.459：亮屏时暂停胶囊盒防烧屏位移（用于功耗对比），灭屏才允许轮换 */
    private fun screenInteractive(context: Context): Boolean = runCatching {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
    }.getOrDefault(true)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> onScreenInteractiveChanged(true)
                Intent.ACTION_SCREEN_OFF -> onScreenInteractiveChanged(false)
            }
        }
    }

    private fun ensureScreenReceiver(ctx: Context) {
        if (screenReceiverRegistered) return
        val appCtx = ctx.applicationContext ?: ctx
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appCtx.registerReceiver(screenReceiver, f)
            }
        }.isSuccess
        if (ok) {
            screenReceiverRegistered = true
            screenReceiverCtx = appCtx
            lastInteractive = screenInteractive(appCtx)
        }
    }

    private fun releaseScreenReceiver() {
        if (!screenReceiverRegistered) return
        runCatching { screenReceiverCtx?.unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
        screenReceiverCtx = null
        lastInteractive = null
    }

    private fun scheduleTick(delay: Long) {
        handler.removeCallbacks(tick)
        if (started && targets.isNotEmpty()) handler.postDelayed(tick, delay)
    }

    /** dev-1393 §19.564：亮屏立即归位并停移，息屏立即恢复 60 秒/8 格点防烧屏轮换。 */
    private fun onScreenInteractiveChanged(on: Boolean) {
        if (lastInteractive == on) return
        lastInteractive = on
        if (on) {
            screenOnCnt++
            moveAnim?.cancel(); moveAnim = null
            screenPaused = true
            pausedReason = "亮屏"
            resetPoint()
            scheduleTick(STEP_MS)
        } else {
            screenOffCnt++
            screenPaused = false
            pausedReason = ""
            lastStepAt = SystemClock.elapsedRealtime()
            scheduleTick(STEP_MS)
        }
    }

    private fun isNight(): Boolean {
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return h in 0..6
    }

    /** 当前应显示的花内容层 alpha：胶囊盒样式滑杆 50%-100% × 锁屏/夜间 0.9 */
    fun currentAlpha(context: Context): Float {
        val pct = alphaPercent(context).coerceIn(50, 100) / 100f
        val now = SystemClock.elapsedRealtime()
        val dim = enabled(context) && now >= brightUntil && touching.isEmpty() &&
            (lockedNow(context) || isNight())
        return pct * if (dim) DIM_FACTOR else 1f
    }

    /** 触摸/播放变化/新通知：锁屏或夜间短暂恢复到滑杆本身的不透明度 */
    fun notifyActivity() {
        val now = SystemClock.elapsedRealtime()
        brightUntil = now + KICK_MS
        refreshAll()
        handler.removeCallbacks(brightEnd)
        handler.postDelayed(brightEnd, KICK_MS + 120L)
    }

    private val brightEnd = Runnable { refreshAll() }

    fun setTouchActive(key: Any, active: Boolean) {
        if (active) {
            touching.add(key)
            notifyActivity()
        } else {
            touching.remove(key)
        }
    }

    fun refreshAll() {
        val first = targets.values.firstOrNull() ?: return
        val a = currentAlpha(first.ctx)
        if (kotlin.math.abs(a - lastAlpha) > 0.001f || lastAlpha < 0f) {
            lastAlpha = a
            targets.values.toList().forEach { t ->
                runCatching { t.alpha(currentAlpha(t.ctx)) }
            }
        }
    }

    fun refreshAlpha(key: Any) {
        targets[key]?.let { runCatching { it.alpha(currentAlpha(it.ctx)) } }
    }

    fun register(
        key: Any,
        ctx: Context,
        move: (Float, Float) -> Unit,
        alpha: (Float) -> Unit,
        pause: () -> String? = { null }
    ) {
        val wasEmpty = targets.isEmpty()
        targets[key] = Target(key, ctx.applicationContext ?: ctx, move, alpha, pause)
        if (wasEmpty) {
            moveAnim?.cancel(); moveAnim = null
            point = 0; curDx = 0f; curDy = 0f; lastStepAt = SystemClock.elapsedRealtime()
            pausedReason = ""
        }
        val t = targets[key]!!
        ensureScreenReceiver(t.ctx)
        val interactive = screenInteractive(t.ctx)
        lastInteractive = interactive
        if (interactive && curDx != 0f || interactive && curDy != 0f) {
            moveAnim?.cancel(); moveAnim = null
            point = 0; curDx = 0f; curDy = 0f
        }
        screenPaused = interactive
        if (interactive) pausedReason = "亮屏"
        runCatching { alpha(currentAlpha(t.ctx)) }
        runCatching { move(curDx, curDy) }
        ensureTicker()
        handler.post { refreshAll() }
    }

    fun unregister(key: Any) {
        targets.remove(key)
        touching.remove(key)
        if (targets.isEmpty()) {
            moveAnim?.cancel(); moveAnim = null
            handler.removeCallbacks(tick)
            handler.removeCallbacks(alphaPoll)
            releaseScreenReceiver()
            started = false
        }
    }

    /** 转屏/重建：回基准位，重新从 0 格开始 */
    fun resetPoint() {
        moveAnim?.cancel(); moveAnim = null
        point = 0; curDx = 0f; curDy = 0f
        lastStepAt = SystemClock.elapsedRealtime()
        targets.values.toList().forEach { t ->
            runCatching { t.move(0f, 0f) }
        }
    }

    private fun ensureTicker() {
        if (started) return
        started = true
        lastStepAt = SystemClock.elapsedRealtime()
        val ctx = targets.values.firstOrNull()?.ctx
        val interactive = ctx?.let { screenInteractive(it) } ?: false
        lastInteractive = interactive
        screenPaused = interactive
        if (interactive) pausedReason = "亮屏"
        scheduleTick(STEP_MS)
        handler.postDelayed(alphaPoll, ALPHA_POLL_MS)
    }

    private fun pauseReason(): String? {
        if (targets.isEmpty()) return "无窗"
        if (!enabled(targets.values.first().ctx)) return "关闭"
        if (hostAdjust) return "位置调整"
        if (touching.isNotEmpty()) return "触摸"
        if (screenInteractive(targets.values.first().ctx)) return "亮屏"
        for (t in targets.values) {
            val r = runCatching { t.pause() }.getOrNull()
            if (!r.isNullOrBlank()) return r
        }
        return null
    }

    private fun applyMoveAll(dx: Float, dy: Float) {
        curDx = dx; curDy = dy
        targets.values.toList().forEach { t ->
            if (t.key in touching) return@forEach
            val r = runCatching { t.pause() }.getOrNull()
            if (!r.isNullOrBlank()) return@forEach
            runCatching { t.move(dx, dy) }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (targets.isEmpty()) { started = false; return }
            val why = pauseReason()
            if (why != null) {
                pausedReason = why
                if (why == "亮屏") {
                    // 亮屏时位移完全停掉：首次回到基准位，之后每 60s 才检查一次，不频繁唤醒
                    if (!screenPaused) {
                        screenPaused = true
                        resetPoint()
                        pausedReason = why
                    }
                    scheduleTick(STEP_MS)
                } else {
                    screenPaused = false
                    scheduleTick(RESUME_MS)
                }
                return
            }
            screenPaused = false
            pausedReason = ""
            val next = (point + 1) % POINTS.size
            val tx = POINTS[next][0] * AMP_X_DP
            val ty = POINTS[next][1] * AMP_Y_DP
            val fx = curDx
            val fy = curDy
            moveAnim?.cancel()
            var cancelled = false
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ANIM_MS
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { a ->
                    val f = a.animatedValue as Float
                    applyMoveAll(fx + (tx - fx) * f, fy + (ty - fy) * f)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationCancel(animation: android.animation.Animator) {
                        cancelled = true
                    }
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (cancelled) return
                        point = next
                        applyMoveAll(tx, ty)
                        lastStepAt = SystemClock.elapsedRealtime()
                    }
                })
            }
            moveAnim = anim
            anim.start()
            scheduleTick(STEP_MS)
        }
    }

    private val alphaPoll = object : Runnable {
        override fun run() {
            if (targets.isEmpty()) return
            refreshAll()
            handler.postDelayed(this, ALPHA_POLL_MS)
        }
    }

    fun diagText(context: Context): String {
        val dx = "%.1f".format(curDx)
        val dy = "%.1f".format(curDy)
        val age = if (lastStepAt <= 0L) 0L else (SystemClock.elapsedRealtime() - lastStepAt) / 1000L
        val why = pausedReason.ifEmpty { pauseReason() ?: "-" }
        val a = currentAlpha(context)
        val dim = if (enabled(context) && (lockedNow(context) || isNight())) " 降亮=锁/夜" else ""
        val swap = " 换屏[亮$screenOnCnt/灭$screenOffCnt]"
        return "防烧屏:${if (enabled(context)) "开" else "关"} dx=$dx dy=$dy 点=${point + 1}/${POINTS.size} " +
            "上次=${age}s 暂停=$why 底=${alphaPercent(context)}% 实α=${"%.2f".format(a)}$dim$swap"
    }
}
