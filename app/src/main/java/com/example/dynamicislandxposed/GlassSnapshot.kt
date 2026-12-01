package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
 *   screencap（root） → 缩到约 1/5 宽 → 两遍盒式模糊 → 缓存
 *
 * 画的时候由 [GlassPillDrawable] 按胶囊在屏幕上的真实位置从这张图里取样，
 * 再用圆角矩形裁切，所以形状、圆角、位置都跟着胶囊走。
 *
 * 代价与兜底：
 *  - 需要 root（screencap）。没有 root / 截屏失败就标记 [unavailable]，
 *    胶囊退回原来的半透明色板，绝不会因为磨砂把胶囊画没；
 *  - 背景是**快照**，不是实时画面。面板只在屏幕上停几秒，通常看不出差异；
 *    TTL 90 秒，超时会重新取一张。
 */
object GlassSnapshot {

    private const val TAG = "DynamicIsland"

    /** 缩略图宽度：太小会糊成一团色块，太大模糊耗时上去 */
    private const val TARGET_WIDTH = 216

    /** 快照有效期：过了就重拍 */
    private const val TTL_MS = 90_000L

    @Volatile
    var bitmap: Bitmap? = null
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

    private fun startCapture(context: Context) {
        if (capturing || unavailable) return
        capturing = true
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
                val w = TARGET_WIDTH
                val h = (src.height.toFloat() * w / src.width).toInt().coerceAtLeast(1)
                val small = Bitmap.createScaledBitmap(src, w, h, true)
                if (small !== src) src.recycle()
                val blurred = boxBlur(small, radius = 5, passes = 2)
                if (blurred !== small) small.recycle()
                val screenW = context.resources.displayMetrics.widthPixels
                bitmap = blurred
                scale = w.toFloat() / screenW
                capturedAt = SystemClock.elapsedRealtime()
                main.post { notifyViews(); fireReady() }
            }.onFailure { Log.d(TAG, "snapshot blur failed: ${it.message}") }
            capturing = false
        }.apply { isDaemon = true }.start()
    }

    private fun notifyViews() {
        views.removeAll { ref ->
            val v = ref.get()
            if (v == null) true else { v.invalidate(); false }
        }
    }

    /** 可分离盒式模糊：比 RenderScript 稳，也不依赖 ROM 实现 */
    private fun boxBlur(src: Bitmap, radius: Int, passes: Int): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        var buf = pixels
        var tmp = IntArray(w * h)
        repeat(passes) {
            blurPass(buf, tmp, w, h, radius, horizontal = true)
            blurPass(tmp, buf, w, h, radius, horizontal = false)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(buf, 0, w, 0, 0, w, h)
        return out
    }

    private fun blurPass(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
        val r = radius.coerceAtLeast(1)
        val lineCount = if (horizontal) h else w
        val lineLen = if (horizontal) w else h
        val window = r * 2 + 1
        for (line in 0 until lineCount) {
            var a = 0; var rr = 0; var gg = 0; var bb = 0
            for (i in -r..r) {
                val idx = if (horizontal) line * w + i.coerceIn(0, lineLen - 1)
                else i.coerceIn(0, lineLen - 1) * w + line
                val p = src[idx]
                a += p ushr 24 and 0xFF; rr += p shr 16 and 0xFF
                gg += p shr 8 and 0xFF; bb += p and 0xFF
            }
            for (i in 0 until lineLen) {
                val idx = if (horizontal) line * w + i else i * w + line
                dst[idx] = ((a / window) shl 24) or ((rr / window) shl 16) or ((gg / window) shl 8) or (bb / window)
                val outIdx = if (horizontal) line * w + (i - r).coerceIn(0, lineLen - 1)
                else (i - r).coerceIn(0, lineLen - 1) * w + line
                val inIdx = if (horizontal) line * w + (i + r + 1).coerceIn(0, lineLen - 1)
                else (i + r + 1).coerceIn(0, lineLen - 1) * w + line
                val po = src[outIdx]
                val pi = src[inIdx]
                a += (pi ushr 24 and 0xFF) - (po ushr 24 and 0xFF)
                rr += (pi shr 16 and 0xFF) - (po shr 16 and 0xFF)
                gg += (pi shr 8 and 0xFF) - (po shr 8 and 0xFF)
                bb += (pi and 0xFF) - (po and 0xFF)
            }
        }
    }
}
