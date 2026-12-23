package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

/**
 * 花（音乐盘 / 应用盘）上那圈应用图标的唯一来源。
 *
 * 宿主进程（SystemUI）读不到 App 的收纳队列，以前只能靠包名自己再查一遍
 * PackageManager：查不到就少一个、刚重启还会一个都没有，于是同一朵花在
 * App 侧是图标环、在注入侧退回花瓣。现在改成 App 把**图标位图本身**随广播带过去，
 * 注入侧优先用这份图，包名只留作兜底和诊断。
 *
 * 三条承载（App 本地窗 / App 岛窗 / 宿主注入窗）都走这里，个数上限、缩放尺寸、
 * 缺失兜底完全一致。
 */
/**
 * 「单独一行」登记表：大胶囊里此刻只有下载行或只有 VPN 行时，把这些应用也塞进
 * 应用盘的图标环（用户口径：不另做胶囊盒，直接复用现成的 6 个应用图标收纳）。
 * 消息、音乐在时照旧只按收纳队列取。
 */
internal object ExtraRowApps {
    private val names = LinkedHashSet<String>()

    @Synchronized
    fun set(pkg: String, present: Boolean) {
        if (pkg.isBlank()) return
        if (present) names.add(pkg) else names.remove(pkg)
    }

    @Synchronized
    fun clear() {
        names.clear()
    }

    @Synchronized
    fun pkgs(): List<String> = names.toList()

    @Synchronized
    fun any(): Boolean = names.isNotEmpty()
}

internal object FlowerIcons {

    /** 与 FlowerView 的图标环上限一致 */
    const val MAX = 6

    /** 跨进程位图边长：26~72dp 的花在 2.75 密度下最大约 198px，64px 足够且远小于 Binder 限制 */
    private const val SIZE_PX = 64

    /** App 进程内按包名缓存，避免每次改角标都打 6 次 PackageManager */
    private val cache = object : LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
            size > 24
    }

    /** App 进程：当前收纳队列前 6 个应用的图标位图 */
    fun bitmaps(context: Context): List<Bitmap> {
        // 收纳队列在前，单独出现的下载 / VPN 行把应用补在后面，整体仍不超过 6 个位。
        val pkgs = (IslandInbox.groups().map { it.pkg } + ExtraRowApps.pkgs())
            .distinct()
            .take(MAX)
        return fromPkgs(context, pkgs)
    }

    /**
     * 宿主回传给 App 的图标环（只在 App 自己的队列是空的时候才用）。
     * 规则：空图标时注入 → App；其余情况一律 App → 注入。
     */
    @Volatile
    var hostFallback: List<Bitmap> = emptyList()
        private set

    fun adoptHostFallback(icons: List<Bitmap>) {
        hostFallback = icons.take(MAX)
    }

    /** App 画图标环用的唯一入口：自己有就用自己，自己没有才用宿主回传的那份 */
    fun ringBitmaps(context: Context): List<Bitmap> {
        val own = bitmaps(context)
        return if (own.isNotEmpty()) own else hostFallback.take(MAX)
    }

    /** 按包名取图标位图：缓存 → 应用图标 → 系统默认图标，绝不返回空位 */
    fun fromPkgs(context: Context, pkgs: List<String>): List<Bitmap> {
        val pm = context.packageManager
        val out = ArrayList<Bitmap>(pkgs.size)
        for (pkg in pkgs.take(MAX)) {
            val cached = cache[pkg]
            if (cached != null) {
                out.add(cached)
                continue
            }
            val drawable = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                ?: runCatching { pm.defaultActivityIcon }.getOrNull()
                ?: continue
            val bmp = toBitmap(drawable) ?: continue
            cache[pkg] = bmp
            out.add(bmp)
        }
        return out
    }

    /** 宿主：优先用 App 随广播带下来的位图（顺序、个数都与 App 完全一致） */
    fun drawables(context: Context, bitmaps: List<Bitmap>): List<Drawable> =
        bitmaps.take(MAX).map { BitmapDrawable(context.resources, it) }

    /** 宿主兜底：只有包名、没有位图时（旧版 App / 广播丢图）自己查一遍 */
    fun drawablesFromPkgs(context: Context, pkgs: List<String>): List<Drawable> {
        val pm = context.packageManager
        val out = ArrayList<Drawable>(pkgs.size)
        for (pkg in pkgs.take(MAX)) {
            val d = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                ?: runCatching { pm.defaultActivityIcon }.getOrNull()
                ?: continue
            out.add(d)
        }
        return out
    }

    private fun toBitmap(drawable: Drawable): Bitmap? = runCatching {
        val bmp = Bitmap.createBitmap(SIZE_PX, SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, SIZE_PX, SIZE_PX)
        drawable.draw(canvas)
        bmp
    }.getOrNull()
}
