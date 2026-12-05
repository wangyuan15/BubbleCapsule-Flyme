package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * 宿主进程（SystemUI）里的窗口级模糊实测。
 *
 * 为什么单独建一扇临时窗：App 进程反射 `SurfaceControl$Transaction` 会被隐藏 API 拦死，
 * 而注入进 SystemUI 的这份代码能看见 `setBackgroundBlurRadius / setBlurRegions`。
 * 但「看得见方法」不等于「调得通」——还得拿到**真实窗口的 SurfaceControl** 才能验证。
 * 宿主平时可能只走状态栏注入（没有自己的窗口），所以这里临时建一扇 1dp 的透明窗来试，
 * 试完立刻摘掉。
 *
 * 全部只读 + 惰性区域：半径设 0、区域给 1px 且在窗口外，屏幕上不会有任何可见变化。
 * 结果通过 [IslandBridge.hostBlurProbe] 回传 App 落盘（跨进程静态变量读不到）。
 */
object HostBlurProbe {

    private const val TAG = "DynamicIsland"

    /** 本进程只跑一次：结论不会变，反复建窗没意义 */
    @Volatile
    private var ran = false

    @Volatile
    var lastResult: String = ""
        private set

    private val handler = Handler(Looper.getMainLooper())

    /** 2038 在 SystemUI 里已被证明可加（音乐胶囊就是这个类型），后两个是备选 */
    private val types = intArrayOf(2038, 2017, 2041)

    /**
     * 探针代号：改一次代号才允许在新进程里重跑。
     *
     * 上一版把区域数组当 5 个 float 传，native 按 10 个读取，直接在 JNI 里抛
     * ArrayIndexOutOfBounds → ART 带 pending exception 抛新异常 → 整个 SystemUI abort。
     * 这种死法 catch 不住，进程一重启又会再跑一次，就成了 SystemUI 崩溃循环。
     * 所以先落一个"本次代号的探针已经动过手"的标记：真崩了，下次开机也不会重蹈覆辙。
     */
    private const val PROBE_GEN = "g2-20261203"

    private fun marker(ctx: Context) = java.io.File(ctx.filesDir, "bc_blur_probe_$PROBE_GEN.flag")

    fun runOnce(ctx: Context) {
        if (ran) return
        ran = true
        val app = ctx.applicationContext ?: ctx
        // 这个代号的探针跑过了（不管成没成）就不再跑，避免崩溃循环
        if (runCatching { marker(app).exists() }.getOrDefault(false)) return
        runCatching { marker(app).writeText(System.currentTimeMillis().toString()) }
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = app.resources.displayMetrics.density
        val size = (1 * density).toInt().coerceAtLeast(1)

        val probe = FrameLayout(app).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = ViewGroup.LayoutParams(size, size)
        }

        var added: WindowManager.LayoutParams? = null
        for (type in types) {
            val p = WindowManager.LayoutParams(
                size, size, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0f   // 完全透明，屏幕上看不到这扇窗
                if (type != 2038) {
                    runCatching { token = android.os.Binder() }
                    runCatching {
                        WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(this)
                    }
                }
            }
            val ok = runCatching { wm.addView(probe, p) }.isSuccess
            if (ok) {
                added = p
                break
            }
            runCatching { wm.removeViewImmediate(probe) }
        }
        if (added == null) {
            finish(app, "建窗失败（2038/2017/2041 都被拒）")
            return
        }

        // 等一帧：addView 之后 ViewRootImpl / SurfaceControl 才就绪
        handler.postDelayed({
            val text = runCatching { probe(probe) }
                .getOrElse { "${it.javaClass.simpleName}: ${it.message?.take(70)}" }
            runCatching { wm.removeViewImmediate(probe) }
            finish(app, text)
        }, 420L)
    }

    private fun probe(view: android.view.View): String {
        val vri = BlurSweep.viewRootImplOf(view) ?: return "VRI 取不到"
        val sc = BlurSweep.surfaceControlOf(vri) ?: return "SC 取不到"
        val parts = ArrayList<String>()
        parts += "SC=${sc.javaClass.simpleName}"
        parts += "isValid=" + runCatching {
            android.view.SurfaceControl::class.java.getMethod("isValid").invoke(sc)
        }.getOrNull()
        parts += "radius14=" + BlurSweep.transactionCall("setBackgroundBlurRadius", arrayOf(sc, radiusPx(view)))
        // 两个 1px 圆角区域。每组必须是 10 个 float，顺序由 android_view_SurfaceControl.cpp 定死：
        // [半径, alpha, left, top, right, bottom, 圆角TL, TR, BL, BR]
        // 少一个都不行：native 按固定 10 个读，长度不够会在 JNI 里炸掉整个宿主进程。
        val r = radiusPx(view).toFloat()
        val regions = arrayOf(
            floatArrayOf(r, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f),
            floatArrayOf(r, 1f, 4f, 4f, 5f, 5f, 0f, 0f, 0f, 0f)
        )
        parts += "regions2=" + BlurSweep.transactionCall("setBlurRegions", arrayOf(sc, regions))
        parts += "radius0=" + BlurSweep.transactionCall("setBackgroundBlurRadius", arrayOf(sc, 0))
        parts += "clearRegions=" + BlurSweep.transactionCall(
            "setBlurRegions", arrayOf(sc, emptyArray<FloatArray>())
        )
        return parts.joinToString(" ｜ ")
    }

    /** 14dp 换算成 px：原生要的是像素半径，直接喂 14 只有 14px，糊不出东西 */
    private fun radiusPx(view: android.view.View): Int =
        (14 * view.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun finish(ctx: Context, text: String) {
        lastResult = text
        android.util.Log.d(TAG, "host blur probe: $text")
        runCatching { IslandBridge.hostBlurProbe(ctx, text) }
    }
}
