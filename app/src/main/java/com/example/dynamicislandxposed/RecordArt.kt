package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.zip.ZipFile

/**
 * 花心那张黑胶唱片。
 *
 * 直接从模块自己的 APK 里读 assets/record.png，而不是走 R.drawable：
 * 宿主进程（SystemUI）加载的是我们的 dex，它的 Resources 是 SystemUI 自己的，
 * R.drawable 在那边解析不到；但 PackageManager 能拿到模块 APK 的路径，ZipFile 读 assets 两边都通。
 */
object RecordArt {

    private const val PKG = "com.example.dynamicislandxposed"
    private const val ENTRY = "assets/record.png"
    private const val TARGET_PX = 320

    @Volatile
    private var tried = false

    @Volatile
    var bitmap: Bitmap? = null
        private set

    fun get(context: Context): Bitmap? {
        if (!tried) {
            synchronized(this) {
                if (!tried) {
                    bitmap = decode(context)
                    tried = true
                }
            }
        }
        return bitmap
    }

    private fun decode(context: Context): Bitmap? {
        val raw = runCatching {
            val info = context.packageManager.getApplicationInfo(PKG, 0)
            ZipFile(info.sourceDir).use { zip ->
                val entry = zip.getEntry(ENTRY) ?: return@use null
                zip.getInputStream(entry).use { BitmapFactory.decodeStream(it) }
            }
        }.getOrNull() ?: runCatching {
            // SystemUI 进程里 context.assets 是 SystemUI 自己的资源，读不到模块的 assets；
            // 走模块 classloader 的资源流（APK 在 classpath 上，zip 里的 assets 也能取到）
            RecordArt::class.java.classLoader?.getResourceAsStream(ENTRY)
                ?.use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: runCatching {
            context.assets.open("record.png").use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null

        if (raw.width <= TARGET_PX) return raw
        val scaled = Bitmap.createScaledBitmap(raw, TARGET_PX, TARGET_PX, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }
}
