package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import java.io.File
import java.lang.ref.WeakReference

/**
 * 胶囊磨砂用的「背景快照」。
 *
 * 为什么不用系统 blur-behind：那个 API 只认**整块窗口矩形**，Flyme 更进一步，
 * 只要有一个窗口请求模糊，它就把整层背景糊掉（截图里那种整屏发虚）。
 * 想要「糊在胶囊形状里」，只能自己拿到背景像素再裁剪：
 *
 *   screencap（root） → 缩到约 1/3 宽 → Stack Blur（一次遍历）→ 缓存
 *
 * 画的时候由 [GlassPillDrawable] 按胶囊在屏幕上的真实位置从这张图里取样，
 * 再用圆角矩形裁切，所以形状、圆角、位置都跟着胶囊走。
 *
 * 代价与兜底：
 *  - 需要 root（screencap）。没有 root / 截屏失败就标记 [unavailable]，
 *    胶囊退回原来的半透明色板，绝不会因为磨砂把胶囊画没；
 *  - 背景是**快照**，不是实时画面。面板只在屏幕上停几秒，通常看不出差异；
 *    TTL 30 秒，超时会重新取一张。
 */
object GlassSnapshot {

    private const val TAG = "DynamicIsland"

    /**
     * 缩略图宽度：太小会糊成一团色块，太大解码+模糊耗时上去。
     * 可分离两遍模糊是 O(w×h) 但每遍只走运行和，256 宽（≈13 万像素）在本机是几毫秒级，
     * 留低分辨率把每帧抓取的 CPU 压力压下来，才能在屏期间更密地补拍。
     */
    private const val TARGET_WIDTH = 256

    /** 快照有效期：过了就重拍 */
    private const val TTL_MS = 30_000L

    /** 面板在屏时补拍：前 10 张密一点（≈0.65s），之后降频，别一直开着快门 */
    private const val LIVE_FAST_MS = 650L
    private const val LIVE_SLOW_MS = 2_500L
    private const val LIVE_FAST_TICKS = 10

    @Volatile
    var bitmap: Bitmap? = null
        private set

    /** 模糊前的同尺寸副本：折射重映射要取样未糊的底图，否则拉伸只发生在色块上 */
    @Volatile
    var sharp: Bitmap? = null
        private set

    /** 缩略图相对屏幕的缩放比（bitmapWidth / screenWidth） */
    @Volatile
    var scale: Float = 1f
        private set

    @Volatile
    private var capturedAt = 0L

    @Volatile
    private var capturing = false

    /** 上次截屏失败就不再反复试（避免每次弹面板都起一次 su） */
    @Volatile
    var unavailable: Boolean = false
        private set

    private val views = ArrayList<WeakReference<View>>()
    private val main = Handler(Looper.getMainLooper())
    private val readyActions = ArrayList<() -> Unit>()

    /** 在屏补拍的循环（面板可见期间才跑） */
    private var live: Runnable? = null
    private var liveTicks = 0

    /** 快照就绪回调：已就绪就立刻 post 一次；否则挂起，抓到图后统一触发。 */
    fun onReady(action: () -> Unit) {
        if (bitmap != null) { main.post(action); return }
        synchronized(readyActions) { readyActions.add(action) }
    }

    private fun fireReady() {
        val list: List<() -> Unit>
        synchronized(readyActions) {
            list = readyActions.toList()
            readyActions.clear()
        }
        list.forEach { main.post(it) }
    }

    fun register(view: View) {
        views.removeAll { it.get() == null }
        if (views.none { it.get() === view }) views.add(WeakReference(view))
    }

    /** 有没有可用的快照（决定胶囊画不画磨砂） */
    fun ready(): Boolean = bitmap != null

    /**
     * 确保有一张不太旧的快照。
     * @param delayMs 延迟取图：面板刚消失时要等窗口真的摘掉，否则会把自己拍进去
     */
    fun ensureFresh(context: Context, delayMs: Long = 0L, force: Boolean = false) {
        if (unavailable || capturing) return
        val age = SystemClock.elapsedRealtime() - capturedAt
        if (!force && bitmap != null && age in 0 until TTL_MS) return
        val app = context.applicationContext
        val run = Runnable { startCapture(app) }
        if (delayMs > 0) main.postDelayed(run, delayMs) else main.post(run)
    }

    /** 面板/胶囊收起之后补一张干净的（此时我们的窗口已经摘掉） */
    fun refreshAfterHide(context: Context) = ensureFresh(context, delayMs = 420L, force = true)

    /**
     * 面板在屏期间的「实时」补拍。
     *
     * 自绘磨砂不像系统模糊那样跟画面走，画面一动快照就旧了。为了能一边显示一边重拍，
     * 抓拍时先把我们自己那些窗的屏幕矩形抹掉（见 [punchOut]）：否则每张快照里都会
     * 把上一帧的胶囊拍进去，玻璃里出现自己的鬼影。
     */
    fun startLive(context: Context) {
        val app = context.applicationContext
        if (live != null) return
        // 「在屏密补拍」可关：关掉就退回「弹一次拍一张」的旧节奏，省快门与 CPU
        val allowLive = app.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(GlassStyle.KEY_LIVE, true)
        if (!allowLive) return
        liveTicks = 0
        val task = object : Runnable {
            override fun run() {
                liveTicks++
                ensureFresh(app, force = true)
                val next = if (liveTicks < LIVE_FAST_TICKS) LIVE_FAST_MS else LIVE_SLOW_MS
                main.postDelayed(this, next)
            }
        }
        live = task
        main.postDelayed(task, 0)
    }

    fun stopLive() {
        live?.let { main.removeCallbacks(it) }
        live = null
        liveTicks = 0
    }

    /** 抓拍前把每个材质 View 的屏幕矩形收下来（必须在主线程） */
    private fun obscurerRects(): List<Rect> {
        val out = ArrayList<Rect>(views.size)
        val loc = IntArray(2)
        views.removeAll { ref ->
            val v = ref.get() ?: return@removeAll true
            if (v.isShown && v.width > 0 && v.height > 0) {
                v.getLocationOnScreen(loc)
                // 略微外扩：胶囊的描边、elevation 阴影会溢出行边界几像素
                val pad = (4 * v.resources.displayMetrics.density).toInt()
                out.add(
                    Rect(
                        loc[0] - pad, loc[1] - pad,
                        loc[0] + v.width + pad, loc[1] + v.height + pad
                    )
                )
            }
            false
        }
        return out
    }

    /**
     * 把「自己」从快照里抹掉：对每个遮挡矩形，用左右两侧邻像素做横向插值铺满。
     * 之后还要重度模糊，纵向的明暗层次会保留下来，胶囊那点面积基本看不出补过。
     */
    private fun punchOut(small: Bitmap, rects: List<Rect>, s: Float) {
        if (rects.isEmpty()) return
        val w = small.width
        val h = small.height
        if (w <= 1 || h <= 1) return
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        var touched = false
        for (r in rects) {
            val l = (r.left * s).toInt().coerceIn(0, w - 1)
            val t = (r.top * s).toInt().coerceIn(0, h - 1)
            val rr = (r.right * s).toInt().coerceIn(l + 1, w)
            val bb = (r.bottom * s).toInt().coerceIn(t + 1, h)
            if (rr - l < 2 || bb - t < 2) continue
            touched = true
            val lx = (l - 1).coerceAtLeast(0)
            val rx = rr.coerceAtMost(w - 1)
            val span = (rr - l).toFloat()
            for (y in t until bb) {
                val row = y * w
                val a = px[row + lx]
                val b = px[row + rx]
                for (x in l until rr) {
                    px[row + x] = lerp(a, b, (x - l) / span)
                }
            }
        }
        if (touched) small.setPixels(px, 0, w, 0, 0, w, h)
    }

    private fun lerp(a: Int, b: Int, f: Float): Int {
        val inv = 1f - f
        val al = ((a ushr 24) and 0xFF) * inv + ((b ushr 24) and 0xFF) * f
        val r = ((a ushr 16) and 0xFF) * inv + ((b ushr 16) and 0xFF) * f
        val g = ((a ushr 8) and 0xFF) * inv + ((b ushr 8) and 0xFF) * f
        val bl = (a and 0xFF) * inv + (b and 0xFF) * f
        return (al.toInt() shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or bl.toInt()
    }

    /**
     * 拍一张整屏：`screencap -p` 落盘到应用私有目录，读回成 Bitmap。
     * 只给「没有系统模糊时」的兜底磨砂用，正常路径（Dialog 窗模糊）根本不会走到这里。
     */
    private fun startCapture(context: Context) {
        if (capturing || unavailable) return
        capturing = true
        // 矩形要在主线程、抓拍之前取：抓到的这一帧就是这些窗所在的位置
        val rects = obscurerRects()
        Thread {
            var shot: Bitmap? = null
            runCatching {
                val file = File(context.cacheDir, "glass_snapshot.png")
                runCatching { file.delete() }
                val uid = context.applicationInfo.uid
                RootShell.run(
                    "screencap -p '${file.absolutePath}' >/dev/null 2>&1; " +
                        "chown $uid:$uid '${file.absolutePath}' 2>/dev/null; " +
                        "chmod 600 '${file.absolutePath}' 2>/dev/null; " +
                        "restorecon -F '${file.absolutePath}' 2>/dev/null; echo __DONE",
                    15_000L
                )
                if (file.exists() && file.length() > 1024) {
                    shot = BitmapFactory.decodeFile(file.absolutePath)
                }
                if (shot == null) {
                    // 兜底：/data/local/tmp 再拷一份（部分 su 不允许直接写 app 私有目录）
                    val alt = "/data/local/tmp/bc_glass.png"
                    RootShell.run(
                        "screencap -p $alt >/dev/null 2>&1; " +
                            "cp $alt '${file.absolutePath}' 2>/dev/null; " +
                            "chmod 666 '${file.absolutePath}' 2>/dev/null",
                        15_000L
                    )
                    if (file.exists() && file.length() > 1024) {
                        shot = BitmapFactory.decodeFile(file.absolutePath)
                    }
                }
            }.onFailure { Log.d(TAG, "snapshot failed: ${it.message}") }

            val src = shot
            if (src == null) {
                Log.d(TAG, "snapshot unavailable (no root / screencap failed)")
                unavailable = true
                capturing = false
                return@Thread
            }
            runCatching {
                if (finish(src, context, rects)) main.post { notifyViews(); fireReady() }
            }.onFailure { Log.d(TAG, "snapshot blur failed: ${it.message}") }
            capturing = false
        }.apply { isDaemon = true }.start()
    }

    /** 收尾：缩放 → 抹掉自己 → Stack Blur → 发布；两张图都是「全屏宽、从屏幕顶往下」，取样坐标系一致 */
    private fun finish(src: Bitmap, context: Context, rects: List<Rect>): Boolean {
        val w = TARGET_WIDTH
        val h = (src.height.toFloat() * w / src.width).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        if (small !== src) src.recycle()
        punchOut(small, rects, w.toFloat() / src.width.coerceAtLeast(1))
        // 模糊强度跟着设置里的「模糊半径」走：把 dp 折算到缩略图坐标系，
        // 以前是写死 9px×3 遍，滑杆对快照根本不生效。
        val screenW = context.resources.displayMetrics.widthPixels
        val density = context.resources.displayMetrics.density
        val radiusPx = (GlassStyle.radiusDp(context) * density * w / screenW)
            .toInt().coerceIn(4, 60)
        sharp = small
        val blurred = SeparableBlur.blur(small, radiusPx)
        // small 留给 sharp，不再回收；模糊结果是独立副本
        bitmap = blurred
        scale = w.toFloat() / screenW
        capturedAt = SystemClock.elapsedRealtime()
        return true
    }

    private fun notifyViews() {
        views.removeAll { ref ->
            val v = ref.get()
            if (v == null) true else { v.invalidate(); false }
        }
    }

}
