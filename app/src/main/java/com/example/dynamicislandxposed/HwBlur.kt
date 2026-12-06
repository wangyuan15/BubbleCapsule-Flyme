package com.example.dynamicislandxposed

import android.os.Build
import android.view.Window
import android.view.WindowManager

/**
 * 华为 / 荣耀（EMUI、MagicOS）的**窗级背景模糊**通道。
 *
 * Flyme、HyperOS 走的是 AOSP 那套跨窗模糊（`isCrossWindowBlurEnabled` +
 * `Window#setBackgroundBlurRadius` + `setBlurRegions`），在荣耀上 `isCrossWindowBlurEnabled()`
 * 恒为 false —— 不是没开，是这套 ROM 根本没实现这个开关。但它的窗口层另有一套自研接口
 * （实测反射可见）：
 *
 *  - `SurfaceControl$Transaction#setBehindLayerBlurStyle / setBlurEnabled / setBlurMode /
 *    setBlurProgress / setBlurCacheEnabled / setCornerRadiusArray / setGradientBlurEffect`
 *  - `WindowManager$LayoutParams` 里有 `FLAG_BLUR_BEHIND`、`HW_BLUR_STYLE_CHANGED`
 *  - `Window#setBackgroundBlurRadius` 同样存在
 *
 * 所以这里做的是「换一条判据」：不认 AOSP 的总开关，直接按 EMUI 的口径给窗口挂
 * `FLAG_BLUR_BEHIND` + `blurBehindRadius`，再调 `setBackgroundBlurRadius`。
 * 成功与否一律以「半径设没设上」为准，判错就退回快照磨砂，不会把胶囊画成黑板。
 */
internal object HwBlur {

    private const val TAG = "DynamicIsland"

    /** 上次尝试结果（诊断用，一句话说清挂到哪一步、失败在哪一步） */
    @Volatile
    var lastResult: String = "未尝试"

    /** 本机是不是华为系（EMUI / MagicOS / HarmonyOS 兼容层） */
    val available: Boolean = runCatching {
        val m = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.DISPLAY).uppercase()
        m.contains("HONOR") || m.contains("HUAWEI") || m.contains("EMUI") ||
            m.contains("MAGICOS") || m.contains("HARMONY")
    }.getOrDefault(false)

    /** 诊断里显示的厂商串 */
    val romName: String = runCatching {
        "${Build.MANUFACTURER}/${Build.BRAND} ${Build.DISPLAY}"
    }.getOrDefault("未知")

    /**
     * 给窗口参数挂上 EMUI 的模糊标记。
     *
     * `FLAG_BLUR_BEHIND` 在这个 ROM 的 LayoutParams 里是隐藏常量，直接写数值跨版本不稳，
     * 所以先反射取常量，取不到就退回 AOSP 那个老值 0x4（老 ROM 上同义）。
     * `blurBehindRadius` 是窗口属性里的隐藏字段，有就写，没有就只能靠 setBackgroundBlurRadius。
     *
     * @return 挂上了哪几样，供诊断回显
     */
    fun prepare(p: WindowManager.LayoutParams, radiusPx: Int): String {
        val done = ArrayList<String>(3)
        // 1) 标记位
        val flag = runCatching {
            WindowManager.LayoutParams::class.java.getField("FLAG_BLUR_BEHIND").getInt(null)
        }.getOrNull() ?: 0x4
        p.flags = p.flags or flag
        done.add("FLAG=0x${Integer.toHexString(flag)}")
        // 2) 半径字段
        val setRadius = runCatching {
            val f = WindowManager.LayoutParams::class.java.getDeclaredField("blurBehindRadius")
            f.isAccessible = true
            f.setInt(p, radiusPx)
        }.isSuccess
        done.add(if (setRadius) "blurBehindRadius=$radiusPx" else "无blurBehindRadius字段")
        return done.joinToString(" ")
    }

    /**
     * 真正把半径交给窗口。必须在 `Dialog.show()` 之后调（show 前 SurfaceControl 还没建）。
     * @return true = 半径设上了，这扇窗有资格吃系统模糊
     */
    fun apply(win: Window?, radiusPx: Int): Boolean {
        if (win == null) {
            lastResult = "无窗口"
            return false
        }
        val ok = runCatching { win.setBackgroundBlurRadius(radiusPx) }.isSuccess
        lastResult = if (ok) "已设半径 ${radiusPx}px" else "setBackgroundBlurRadius 失败"
        return ok
    }
}