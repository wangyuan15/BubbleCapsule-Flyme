package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * dev-986：横屏守护下拉 5 秒窗的 A/B 诊断窗。
 * 黄条放屏幕中上部（y=300px），红条放与花窗完全相同的位置（262x82，y=-20）。
 * 只用于区分：浮层整体不显示 / 顶部被状态栏压住 / 现有花窗自身不画。
 */
object GuardProbeWindows {
    private const val TAG = "GuardProbeWindows"
    private var wm: WindowManager? = null
    private var yellow: View? = null
    private var red: View? = null
    private var lastNote = "未尝试"
    private var trustedNote = "未尝试"

    fun show(context: Context) {
        val ctx = context.applicationContext ?: context
        val mgr = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        wm = mgr
        if (yellow == null) {
            val v = View(ctx).apply { setBackgroundColor(Color.YELLOW) }
            val ok = runCatching { mgr.addView(v, baseParams(500, 80, 300)) }
            if (ok.isSuccess) {
                yellow = v
                lastNote = "黄条在"
                IslandTapDiag.recordEvent(ctx, "TEST", "诊断窗", "GuardProbe", "黄条加窗成功 500x80 y=300 trusted=$trustedNote")
            } else {
                lastNote = "黄条失败:${ok.exceptionOrNull()?.message}"
                IslandTapDiag.recordEvent(ctx, "TEST", "诊断窗", "GuardProbe", "黄条加窗失败 ${ok.exceptionOrNull()?.message}")
            }
        }
        if (red == null) {
            val v = View(ctx).apply { setBackgroundColor(Color.RED) }
            val ok = runCatching { mgr.addView(v, baseParams(262, 82, -20)) }
            if (ok.isSuccess) {
                red = v
                lastNote = "红条在"
                IslandTapDiag.recordEvent(ctx, "TEST", "诊断窗", "GuardProbe", "红条加窗成功 262x82 y=-20 trusted=$trustedNote")
            } else {
                lastNote = "红条失败:${ok.exceptionOrNull()?.message}"
                IslandTapDiag.recordEvent(ctx, "TEST", "诊断窗", "GuardProbe", "红条加窗失败 ${ok.exceptionOrNull()?.message}")
            }
        }
    }

    private fun baseParams(w: Int, h: Int, y0: Int): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = y0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
                runCatching {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            // dev-987：试 trustedOverlay，验证能否绕过横屏全屏对 2038 浮窗的隐藏
            val tr = runCatching {
                WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(this)
            }
            trustedNote = if (tr.isSuccess) "成功" else "失败:${tr.exceptionOrNull()?.message}"
        }

    fun hide(context: Context, reason: String) {
        val ctx = context.applicationContext ?: context
        val mgr = wm
        val y = yellow
        val r = red
        yellow = null
        red = null
        if (y != null && mgr != null) runCatching { mgr.removeView(y) }
        if (r != null && mgr != null) runCatching { mgr.removeView(r) }
        if (y != null || r != null) {
            lastNote = "已移除($reason)"
            IslandTapDiag.recordEvent(ctx, "TEST", "诊断窗", "GuardProbe", "诊断窗移除 reason=$reason 黄=${y != null} 红=${r != null}")
        }
    }

    fun diag(): String = "黄:${if (yellow != null) "在" else "无"} 红:${if (red != null) "在" else "无"} trusted=$trustedNote 最近=$lastNote"
}
