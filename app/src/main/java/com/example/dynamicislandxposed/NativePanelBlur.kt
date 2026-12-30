package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View

/**
 * dev-1178：QS 编辑/添加面板磁贴的系统原生背景模糊试验通道。
 *
 * Flyme 通知卡走的是系统 BackgroundBlurDrawable/MzBlurUtils；本类只负责在 QS 磁贴
 * 背景上反射创建并配置 AOSP 原生 BackgroundBlurDrawable。任何一步不存在/失败都返回
 * 可读原因，由调用方退回 SurfaceControl 区域模糊，不影响 QS 原有 AGSL 链路。
 */
object NativePanelBlur {

    @Volatile
    var lastResult: String = "未尝试"

    @Volatile
    private var crossCheckedAt = 0L

    @Volatile
    private var crossEnabled = false

    fun isCrossWindowBlurEnabled(context: Context?): Boolean {
        if (context == null) return false
        val now = System.currentTimeMillis()
        if (now - crossCheckedAt < 3000L) return crossEnabled
        crossCheckedAt = now
        crossEnabled = runCatching {
            val wm = context.getSystemService(Context.WINDOW_SERVICE)
            val m = wm?.javaClass?.methods?.firstOrNull {
                it.name == "isCrossWindowBlurEnabled" && it.parameterTypes.isEmpty()
            }
            (m?.invoke(wm) as? Boolean) ?: false
        }.getOrDefault(false)
        return crossEnabled
    }

    fun capability(context: Context?): String {
        val cross = isCrossWindowBlurEnabled(context)
        val cls = runCatching {
            Class.forName("com.android.internal.graphics.drawable.BackgroundBlurDrawable")
        }.getOrNull()
        val vriMethod = runCatching {
            val vriClass = Class.forName("android.view.ViewRootImpl")
            generateSequence<Class<*>>(vriClass) { it.superclass }
                .flatMap { it.declaredMethods.asSequence() }
                .any { it.name == "createBackgroundBlurDrawable" && it.parameterCount == 0 }
        }.getOrDefault(false)
        val methods = cls?.declaredMethods?.map { it.name }?.filter {
            it == "setBlurRadius" || it == "setColor" || it == "setCornerRadius" || it == "setAlpha"
        }?.distinct()?.joinToString("/") ?: "无类"
        return "跨窗=$cross 类=${if (cls != null) "有" else "无"} VRI创建=$vriMethod 方法=[$methods]"
    }

    fun create(view: View): Drawable? {
        val vri = BlurSweep.viewRootImplOf(view)
        if (vri == null) {
            lastResult = "VRI 取不到（${BlurSweep.lastScProbe}）"
            return null
        }
        var c: Class<*>? = vri.javaClass
        var m: java.lang.reflect.Method? = null
        var guard = 0
        while (c != null && guard < 6 && m == null) {
            m = runCatching {
                c!!.getDeclaredMethod("createBackgroundBlurDrawable")
            }.getOrNull()
            if (m == null) c = c.superclass
            guard++
        }
        if (m == null) {
            lastResult = "无 createBackgroundBlurDrawable"
            return null
        }
        runCatching { m.isAccessible = true }
        val d = runCatching { m.invoke(vri) as? Drawable }.getOrElse {
            lastResult = "创建异常 ${it.javaClass.simpleName}:${it.message}"
            return null
        } ?: run {
            lastResult = "创建返回 null"
            return null
        }
        lastResult = "已创建 ${d.javaClass.simpleName}"
        return d
    }

    fun apply(
        drawable: Drawable,
        radiusPx: Int,
        color: Int,
        cornerPx: Float
    ): String {
        val cls = drawable.javaClass
        val missing = ArrayList<String>()
        val radiusM = findMethod(cls, "setBlurRadius", Int::class.javaPrimitiveType!!)
        if (radiusM == null) missing += "radius"
        else runCatching { radiusM.invoke(drawable, radiusPx.coerceAtLeast(1)) }
            .onFailure {
                lastResult = "radius 失败 ${it.cause?.javaClass?.simpleName}"
                return lastResult
            }

        val colorM = findMethod(cls, "setColor", Int::class.javaPrimitiveType!!)
        if (colorM == null) missing += "color"
        else runCatching { colorM.invoke(drawable, color) }
            .onFailure {
                lastResult = "color 失败 ${it.cause?.javaClass?.simpleName}"
                return lastResult
            }

        val cornerM = findMethod(cls, "setCornerRadius", Float::class.javaPrimitiveType!!)
        if (cornerM == null) missing += "corner"
        else runCatching { cornerM.invoke(drawable, cornerPx.coerceAtLeast(0f)) }
            .onFailure {
                lastResult = "corner 失败 ${it.cause?.javaClass?.simpleName}"
                return lastResult
            }

        lastResult = if (missing.isEmpty()) {
            "原生模糊 r=${radiusPx}px c=#${Integer.toHexString(color)} 角=${cornerPx.toInt()}px"
        } else {
            "部分方法缺失:${missing.joinToString(",")} r=${radiusPx}px"
        }
        return lastResult
    }

    @Volatile private var corner4M: java.lang.reflect.Method? = null
    @Volatile private var corner4Tried = false
    @Volatile private var rebuildM: java.lang.reflect.Method? = null
    @Volatile private var rebuildTried = false

    /**
     * dev-1203：四角独立设置（AOSP 4 参顺序为 TL, TR, BL, BR，单位像素）。
     * 4 参 setter 内部会调 updatePath()，因此必须在 setVisible(true) 且 alpha>0 之后调用。
     */
    fun setCornerRadii(drawable: Drawable, tl: Float, tr: Float, bl: Float, br: Float): Boolean {
        if (!corner4Tried) {
            synchronized(this) {
                if (!corner4Tried) {
                    var c: Class<*>? = drawable.javaClass
                    var guard = 0
                    val ft = Float::class.javaPrimitiveType!!
                    while (c != null && guard < 6 && corner4M == null) {
                        corner4M = runCatching {
                            c!!.getDeclaredMethod("setCornerRadius", ft, ft, ft, ft)
                        }.getOrNull()
                        if (corner4M == null) c = c.superclass
                        guard++
                    }
                    runCatching { corner4M?.isAccessible = true }
                    corner4Tried = true
                }
            }
        }
        val m = corner4M ?: return false
        return runCatching {
            m.invoke(
                drawable,
                tl.coerceAtLeast(0f), tr.coerceAtLeast(0f),
                bl.coerceAtLeast(0f), br.coerceAtLeast(0f)
            )
            true
        }.getOrDefault(false)
    }

    /**
     * dev-1203：强制重建 mRectPath。AOSP setAlpha/setVisible 均不调 updatePath()，
     * park 期间若被 setBounds 清空路径，仅恢复 visible/alpha 会永久画不出路径，必须显式重建。
     */
    fun rebuildPath(drawable: Drawable): Boolean {
        if (!rebuildTried) {
            synchronized(this) {
                if (!rebuildTried) {
                    var c: Class<*>? = drawable.javaClass
                    var guard = 0
                    while (c != null && guard < 6 && rebuildM == null) {
                        rebuildM = runCatching {
                            c!!.getDeclaredMethod("updatePath")
                        }.getOrNull()
                        if (rebuildM == null) c = c.superclass
                        guard++
                    }
                    runCatching { rebuildM?.isAccessible = true }
                    rebuildTried = true
                }
            }
        }
        val m = rebuildM ?: return false
        return runCatching { m.invoke(drawable); true }.getOrDefault(false)
    }

    private fun findMethod(cls: Class<*>, name: String, type: Class<*>): java.lang.reflect.Method? {
        var c: Class<*>? = cls
        var guard = 0
        while (c != null && guard < 6) {
            val m = runCatching { c!!.getDeclaredMethod(name, type) }.getOrNull()
            if (m != null) {
                runCatching { m.isAccessible = true }
                return m
            }
            c = c.superclass
            guard++
        }
        return null
    }
}
