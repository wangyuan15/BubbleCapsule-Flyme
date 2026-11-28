package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.drawable.Icon
import android.util.Log

/**
 * 高德转向图标探测：Link 结构化数据里只有 `curManeuverID`（数字），没有图标本体，
 * 所以要么自绘，要么借用高德自己的 drawable。
 *
 * 借用方式是 `Icon.createWithResource("com.autonavi.minimap", resId)`：
 * 图标仍由 SystemUI 用**高德自己的资源**加载，我们不需要拷图、也不受版权/版本影响。
 *
 * 难点是资源名：高德大概率做了混淆，所以这里两条路一起试——
 *  1) 资源名候选表（`navi_maneuver_icon_2` 这类常见命名）；
 *  2) 枚举 APK 里 `res/drawable-*` 的文件名，把带 maneuver/turn/guide/navi 的挑出来。
 * 探测结果写进诊断，命中就能用，命不中说明只能自绘。
 */
internal object AmapIconProbe {

    private const val TAG = "IslandAmapIcon"
    const val MAP_PKG = "com.autonavi.minimap"

    private var probed = false
    private var ids: Map<Int, Int> = emptyMap()
    private var diag = "未探测"

    /** maneuverID → 高德 drawable；命中不了返回 null，调用方退回自绘箭头 */
    fun iconFor(context: Context, maneuverId: Int?): Icon? {
        if (maneuverId == null) return null
        ensureProbed(context)
        val resId = ids[maneuverId] ?: return null
        return runCatching { Icon.createWithResource(MAP_PKG, resId) }.getOrNull()
    }

    fun diagText(context: Context): String {
        ensureProbed(context)
        return diag
    }

    private fun ensureProbed(context: Context) {
        if (probed) return
        probed = true
        val app = context.applicationContext ?: context
        val pm = app.packageManager
        val resources = runCatching { pm.getResourcesForApplication(MAP_PKG) }.getOrNull()
        if (resources == null) {
            diag = "高德未安装或资源不可读"
            return
        }

        // 1) 候选资源名
        val nameTemplates = listOf(
            "navi_maneuver_icon_%d", "navi_maneuver_icon_%02d",
            "maneuver_icon_%d", "maneuver_icon_%02d",
            "amap_navi_maneuver_%d", "navi_icon_%d",
            "guide_maneuver_%d", "turn_icon_%d",
            "c_maneuver_icon_%d", "navi_maneuver_%d"
        )
        val hits = LinkedHashMap<Int, Int>()
        var hitName = ""
        for (id in 0..40) {
            for (tpl in nameTemplates) {
                val name = String.format(java.util.Locale.US, tpl, id)
                val resId = runCatching { resources.getIdentifier(name, "drawable", MAP_PKG) }
                    .getOrDefault(0)
                if (resId != 0) {
                    hits[id] = resId
                    if (hitName.isEmpty()) hitName = name
                    break
                }
            }
        }
        ids = hits

        // 2) 枚举 APK 里的 drawable 文件名，看看有没有可用的命名规律
        val samples = runCatching { listDrawables(app) }.getOrDefault(emptyList())
        val candidates = samples.filter {
            val n = it.lowercase()
            n.contains("maneuver") || n.contains("turn") || n.contains("guide") || n.contains("navi")
        }

        diag = buildString {
            append("命中=${hits.size} 个")
            if (hitName.isNotEmpty()) append("（如 $hitName）")
            append(" ｜ drawable 样本=${samples.size} 条")
            if (candidates.isNotEmpty()) {
                append(" ｜ 含 maneuver/turn 的前 6 个：")
                append(candidates.take(6).joinToString(","))
            } else {
                append(" ｜ 未见 maneuver/turn 命名（大概率混淆）")
            }
        }
        Log.d(TAG, diag)
    }

    /** 直接读高德 APK 里的 res/drawable* 目录名（未混淆时能看到原始文件名） */
    private fun listDrawables(context: Context): List<String> {
        val pm = context.packageManager
        val info = runCatching {
            pm.getApplicationInfo(MAP_PKG, 0)
        }.getOrNull() ?: return emptyList()
        val am = android.content.res.AssetManager::class.java.getDeclaredConstructor().newInstance()
        val addPath = android.content.res.AssetManager::class.java
            .getMethod("addAssetPath", String::class.java)
        addPath.invoke(am, info.sourceDir)
        val out = ArrayList<String>(64)
        val dirs = runCatching { am.list("res")?.filter { it.startsWith("drawable") } }
            .getOrDefault(null) ?: return emptyList()
        for (d in dirs) {
            val files = runCatching { am.list("res/$d") }.getOrNull() ?: continue
            for (f in files) {
                if (f.endsWith(".png") || f.endsWith(".webp") || f.endsWith(".xml")) {
                    out.add(f)
                }
                if (out.size >= 400) return out
            }
        }
        return out
    }
}
