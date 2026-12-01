package com.example.dynamicislandxposed

import android.os.Build

/**
 * 机型/ROM 判定。
 *
 * 这个模块有两组能力：
 *  - 组 A（App 侧）：通知监听、悬浮窗自绘、MediaSession —— 普通 Android 都能跑；
 *  - 组 B（系统侧）：Xposed 注入 SystemUI、Flyme 实况通知私有协议（`notification.live.*`）、
 *    借高德 Link Binder 取导航结构化数据 —— 只在 Flyme + LSPosed 上成立。
 *
 * 华为/荣耀的鸿蒙（含 4.2 的 Android 兼容层）没有 Flyme SystemUI，也没有可用的 LSPosed，
 * 组 B 一定不会工作。这里统一判定，调用处据此**直接关掉**这些开关，
 * 避免出现「设置里明明开着、屏幕上什么都不动」的假状态。
 */
object RomCompat {

    private fun prop(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "unknown" }
    }.getOrNull()

    /** 鸿蒙 / EMUI：系统属性里带 emui、harmony、hw_sc.build.platform 任一即为是 */
    val isHarmonyOS: Boolean by lazy {
        val harmony = prop("hw_sc.build.platform.version")
            ?: prop("ro.build.harmony.version")
            ?: prop("ro.build.version.harmony")
        val emui = prop("ro.build.version.emui")
        val display: String = Build.DISPLAY ?: ""
        val brand: String = Build.BRAND ?: ""
        harmony != null || emui != null ||
            display.contains("Harmony", true) ||
            display.contains("EMUI", true) ||
            (brand.equals("HUAWEI", true) && (emui?.length ?: 0) > 0)
    }

    /**
     * Flyme 版本号（如 `12.6`、`Flyme 10.5.0`）。
     *
     * 参考 [AviumTool-R.I.P-] 的做法：它按 Flyme 10 / 11 / 12 分支去挑 SystemUI 的 hook 目标类，
     * 因为同一个功能类在版本之间会换实现。这里先把「我到底在哪个 Flyme 上」判定出来，
     * 后面真要做「按版本换 hook 目标」时才有依据；同时也进诊断，报问题能一眼看出设备底子。
     */
    val flymeVersion: String? by lazy {
        (prop("ro.build.flyme.version")
            ?: prop("ro.flyme.version")
            ?: prop("ro.build.version.flyme")
            ?: prop("ro.meizu.build.flyme"))
            ?.let { Regex("(\\d+(?:\\.\\d+){0,3})").find(it)?.groupValues?.get(1) }
    }

    /** 主版本号（10 / 11 / 12），拿不到就 null */
    val flymeMajor: Int? by lazy {
        flymeVersion?.substringBefore('.')?.toIntOrNull()
    }

    /** 是不是魅族 Flyme 底：版本属性、厂商属性、显示串任一命中 */
    val isFlyme: Boolean by lazy {
        flymeVersion != null ||
            (Build.BRAND ?: "").equals("Meizu", true) ||
            (Build.MANUFACTURER ?: "").equals("Meizu", true) ||
            (Build.DISPLAY ?: "").contains("Flyme", true)
    }

    /** 诊断用的一行机型描述 */
    val platformLabel: String by lazy {
        val h = prop("hw_sc.build.platform.version") ?: prop("ro.build.harmony.version")
        val e = prop("ro.build.version.emui")
        val brand = (Build.BRAND ?: "") + " " + (Build.MODEL ?: "")
        val flyme = flymeVersion?.let { "Flyme $it" }
        when {
            h != null && e != null -> "HarmonyOS $h（$e）· $brand"
            h != null -> "HarmonyOS $h · $brand"
            e != null -> "$e（EMUI 底）· $brand"
            flyme != null -> "$flyme · $brand · Android ${Build.VERSION.RELEASE}"
            else -> "$brand · ${Build.DISPLAY ?: ""}"
        }
    }

    /** 鸿蒙上被自动关闭的能力，给设置页/诊断用 */
    val disabledFeatures: List<String> by lazy {
        if (!isHarmonyOS) emptyList()
        else listOf("Flyme 实况胶囊", "接管状态栏（SystemUI 注入）", "高德 Link 导航取数")
    }
}
