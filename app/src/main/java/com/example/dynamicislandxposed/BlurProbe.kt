package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import android.view.WindowManager
import java.io.File
import kotlin.math.abs

/**
 * 窗级真模糊的客观实测（dev-78 起，dev-79 改进取样）。
 *
 * 为什么需要它：`isCrossWindowBlurEnabled()` 只说明系统没把跨窗模糊全局关掉，
 * 不代表我们这扇 Dialog 的背景真被糊了。Flyme 上长期存在两种互相矛盾的证据：
 * 诊断 `nativeBlur=true`、却又报 `setBackgroundBlurRadius` 抛 NPE。靠异常猜不出来，
 * 干脆用像素量一次：
 *
 *   半径设 0 → 截一张 → 半径设 R → 再截一张 → 比胶囊内部「没有前景内容」区域的梯度能量
 *
 * 真糊了，带内横向梯度会明显塌下去；没糊，两张图基本一样。
 *
 * dev-79 两个改进：
 *  1. 取样区域不再写死，先从「清晰帧」里在三个候选区中挑纹理最丰富的那个，
 *     再用**同一块区域**去量糊后帧——设置页那种纯白顶栏会因梯度 0 判为无纹理，不再白跑；
 *  2. 每次实测都写进时间链路（GLASS/模糊实测），方便和胶囊起落对时间。
 *
 * 只测一次，结论落盘缓存；无纹理 / 截屏失败不算结论，下次起胶囊再测。
 */
object BlurProbe {

    const val UNKNOWN = 0
    const val WORKS = 1
    const val BROKEN = 2

    /** 实测结论：0=没测过，1=系统真模糊有效，2=设了半径但画面没变 */
    @Volatile
    var state: Int = UNKNOWN
        private set

    @Volatile
    var detail: String = "还没实测"
        private set

    @Volatile
    private var running = false

    /** 一个进程里最多折腾几次，避免纯色页面反复闪 */
    private var attempts = 0
    private const val MAX_ATTEMPTS = 4

    private const val KEY_STATE = "blur_probe_state"
    private const val KEY_DETAIL = "blur_probe_detail"

    private val main = Handler(Looper.getMainLooper())

    /** 上次实测的梯度比：越小说明半径生效越明显，诊断用 */
    @Volatile
    var lastRatio: Float = -1f
        private set

    /** 上次实测那扇窗的属性快照：type / flags / BLUR_BEHIND / blurBehindRadius */
    @Volatile
    var lastWindowDiag: String = "还没实测窗属性"
        private set

    fun load(context: Context) {
        val sp = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        state = sp.getInt(KEY_STATE, UNKNOWN)
        detail = sp.getString(KEY_DETAIL, "还没实测") ?: "还没实测"
    }

    private fun save(context: Context, s: Int, d: String) {
        state = s
        detail = d
        runCatching {
            context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putInt(KEY_STATE, s).putString(KEY_DETAIL, d).apply()
        }
    }

    /** 设置里重开磨砂 / 想重测时清掉旧结论 */
    fun reset(context: Context) {
        attempts = 0
        save(context, UNKNOWN, "已重置，等下一次起胶囊实测")
    }

    /**
     * 起胶囊时调一次。只有「磨砂开着 + 系统跨窗模糊启用 + 还没结论」才真跑。
     * @param force true 时忽略已有结论（BROKEN 也重测），用于设置页「重测公开 API」
     * @param radiusPx 当前滑杆折算出的模糊半径（px）
     * @param onVerdict 拿到确定结论后回调（主线程）：true=系统真模糊可用。无纹理不下结论、不回调。
     */
    fun ensure(
        context: Context,
        window: Window?,
        content: View?,
        radiusPx: Int,
        force: Boolean = false,
        onVerdict: (Boolean) -> Unit
    ) {
        if (running) return
        if (!force && state != UNKNOWN) return
        if (attempts >= MAX_ATTEMPTS) return
        if (window == null || content == null) return
        running = true
        attempts++
        val app = context.applicationContext
        val winDiag = describeWindow(window)
        lastWindowDiag = winDiag
        val errs = ArrayList<String>()
        log(context, "起测 半径=${radiusPx}px state=$state force=$force ｜ $winDiag")

        // 等入场动画落定再拍，否则窗口还在淡入，截到的是半透明状态
        main.postDelayed({
            val rect = screenRectOf(content)
            if (rect == null || rect.width() < 200 || rect.height() < 40) {
                running = false
                log(context, "起测中止：取样区无效")
                return@postDelayed
            }
            setRadius(window, 0)?.let { errs += "设0:$it" }
            main.postDelayed({
                Thread {
                    val sharp = measure(app, rect, null)
                    main.post {
                        setRadius(window, radiusPx)?.let { errs += "设R:$it" }
                        main.postDelayed({
                            Thread {
                                // 必须用同一块区域，否则两次量的不是同一处，比值没有意义
                                val blurred = measure(app, rect, sharp?.region)
                                main.post { verdict(context, sharp, blurred, errs, onVerdict) }
                            }.apply { isDaemon = true }.start()
                        }, 260L)
                    }
                }.apply { isDaemon = true }.start()
            }, 260L)
        }, 420L)
    }

    /** 这扇窗到底有没有资格吃系统模糊：type / flags / BLUR_BEHIND / blurBehindRadius */
    private fun describeWindow(window: Window): String {
        val a = window.attributes
        val flags = a.flags
        val blurFlag = (flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND) != 0
        val bbr = runCatching {
            WindowManager.LayoutParams::class.java
                .getField("blurBehindRadius").getInt(a)
        }.getOrNull()
        return "type=${a.type} flags=0x${Integer.toHexString(flags)}" +
            " BLUR_BEHIND=$blurFlag blurBehindRadius=${bbr ?: "无字段"}"
    }

    private class Sample(val region: Rect, val grad: Float)

    private fun verdict(
        context: Context,
        sharp: Sample?,
        blurred: Sample?,
        errs: List<String>,
        onVerdict: (Boolean) -> Unit
    ) {
        running = false
        val errSuffix = if (errs.isEmpty()) "" else " ｜ 设置异常=${errs.joinToString(";")}"
        if (sharp == null || blurred == null) {
            detail = "实测取样失败（截屏不可用），暂按系统模糊走" + errSuffix
            log(context, "取样失败（截屏不可用或区域无效）$errSuffix")
            return
        }
        // 背景本身就太平（纯色页面），比值没有意义，先不下结论，下次再测
        if (sharp.grad < 2.2f) {
            detail = "背景无纹理（清晰梯度 ${"%.1f".format(sharp.grad)}），看不出差别；换个有内容的页面再弹一次" + errSuffix
            log(context, "背景无纹理 sharp=${"%.1f".format(sharp.grad)}，不算数$errSuffix")
            return
        }
        val ratio = blurred.grad / sharp.grad
        lastRatio = ratio
        val works = ratio <= 0.60f
        detail = "实测梯度 清晰=${"%.1f".format(sharp.grad)} 设半径后=${"%.1f".format(blurred.grad)}" +
            " 比=${"%.2f".format(ratio)} → " + if (works) "系统真模糊有效" else "半径设了但画面没变"
        detail += " ｜ $lastWindowDiag" + errSuffix
        save(context, if (works) WORKS else BROKEN, detail)
        log(context, detail)
        main.post { onVerdict(works) }
    }

    /** 实测过程也进时间链路，方便和胶囊起落对时间 */
    private fun log(context: Context, text: String) {
        runCatching {
            IslandTapDiag.recordEvent(context, "GLASS", "模糊实测", "BlurProbe", text)
        }
    }

    private fun setRadius(window: Window, px: Int): String? =
        runCatching { window.setBackgroundBlurRadius(px) }
            .exceptionOrNull()
            ?.let { "${it.javaClass.simpleName}:${it.message?.take(40) ?: "无消息"}" }

    private fun screenRectOf(v: View): Rect? {
        if (v.width <= 0 || v.height <= 0) return null
        val loc = IntArray(2)
        runCatching { v.getLocationOnScreen(loc) }.getOrElse { return null }
        return Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /**
     * 截一张整屏量梯度。`fixed` 非空时只量这块区域（糊后帧必须和清晰帧同一块）。
     * 返回 null 表示取不到图 / 区域无效。
     */
    private fun measure(context: Context, rect: Rect, fixed: Rect?): Sample? {
        val bmp = capture(context) ?: return null
        val candidates = ArrayList<Rect>(3)
        if (fixed != null) {
            candidates += fixed
        } else {
            // 胶囊内部避开左侧封面（约 130px）与右侧三个按钮（约 100px + 边距）
            val left = (rect.left + 140).coerceAtLeast(0)
            val right = (rect.right - 100).coerceAtMost(bmp.width - 1)
            if (right - left < 60) { bmp.recycle(); return null }
            // 上 / 下两条窄带：前景文字在垂直中部，不会落进来
            candidates += Rect(left, rect.top + 8, right, rect.top + 18)
            candidates += Rect(left, rect.bottom - 18, right, rect.bottom - 8)
            // 中右空档：标题文字与按钮之间那一块玻璃，聊天页里这里通常压着正文
            val midLeft = (left + (right - left) * 0.55f).toInt()
            candidates += Rect(midLeft, rect.top + 10, right, rect.bottom - 10)
        }

        var best: Sample? = null
        candidates.forEach { c ->
            val r = clamp(c, bmp.width, bmp.height) ?: return@forEach
            val g = gradient(bmp, r)
            if (g != null && (best == null || g > best!!.grad)) best = Sample(r, g)
        }
        bmp.recycle()
        return best
    }

    private fun clamp(r: Rect, w: Int, h: Int): Rect? {
        val l = r.left.coerceIn(0, w - 2)
        val t = r.top.coerceIn(0, h - 2)
        val rr = r.right.coerceIn(l + 2, w)
        val bb = r.bottom.coerceIn(t + 2, h)
        if (rr - l < 8 || bb - t < 2) return null
        return Rect(l, t, rr, bb)
    }

    /** 区域内横向相邻像素的平均亮度差：越糊越小 */
    private fun gradient(bmp: Bitmap, r: Rect): Float? {
        val w = r.width()
        val h = r.height()
        val px = IntArray(w * h)
        runCatching { bmp.getPixels(px, 0, w, r.left, r.top, w, h) }.getOrElse { return null }
        var sum = 0.0
        var count = 0
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w - 1) {
                sum += abs(lum(px[row + x + 1]) - lum(px[row + x]))
                count++
            }
        }
        if (count == 0) return null
        return (sum / count).toFloat()
    }

    private fun capture(context: Context): Bitmap? {
        val file = File(context.cacheDir, "blur_probe.png")
        runCatching {
            file.delete()
            val uid = context.applicationInfo.uid
            RootShell.run(
                "screencap -p '${file.absolutePath}' >/dev/null 2>&1; " +
                    "chown $uid:$uid '${file.absolutePath}' 2>/dev/null; " +
                    "chmod 600 '${file.absolutePath}' 2>/dev/null; echo __DONE",
                12_000L
            )
        }
        if (!file.exists() || file.length() < 1024) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    private fun lum(c: Int): Int =
        (((c ushr 16) and 0xFF) * 77 + ((c ushr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8

    fun label(): String = when (state) {
        WORKS -> "有效"
        BROKEN -> "无效"
        else -> "未测"
    }
}
