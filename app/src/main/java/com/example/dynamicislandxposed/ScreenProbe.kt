package com.example.dynamicislandxposed

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * 不依赖任何视图树的量法：root 截一张屏，按像素找那张白卡。
 * 卡是浅色圆角板，横跨大半个屏宽；逐行统计「亮且接近中性色」的像素比例，
 * 比例够高的连续行就是卡，第一条够厚的带子给出它的顶和底。
 */
object ScreenProbe {
    @Volatile
    var text = "未跑"

    private fun shot(path: String): Bitmap? = runCatching {
        val f = File(path)
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "screencap -p $path"))
        p.errorStream?.close()
        p.inputStream?.close()
        p.waitFor()
        val bmp = BitmapFactory.decodeFile(path)
        f.delete()
        bmp
    }.getOrNull()

    fun watch() {
        Thread({
            val out = ArrayList<String>()
            for (k in 0 until 3) {
                Thread.sleep(1500L)
                val bmp = shot("/data/local/tmp/bc_${System.currentTimeMillis() % 100000}.png") ?: continue
                val r = band(bmp)
                bmp.recycle()
                if (!out.contains(r)) out.add(r)
                if (out.size > 2) out.removeAt(0)
                text = out.joinToString(" ‖ ")
            }
            if (text == "未跑") text = "截图全失败"
        }, "screen-probe").start()
    }

    /** 返回 "卡=顶..底 高=.." 或 "未见白卡" */
    private fun band(bmp: Bitmap): String {
        val w = bmp.width
        val h = minOf(bmp.height, 1000)
        val px = IntArray(w * h)
        runCatching { bmp.getPixels(px, 0, w, 0, 0, w, h) }.onFailure { return "读像素失败" }
        val step = 3
        val need = (w / step) * 62 / 100
        var runStart = -1
        var bestTop = -1
        var bestBottom = -1
        for (y in 84 until h) {
            var white = 0
            val base = y * w
            var x = 0
            while (x < w) {
                val c = px[base + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (r * 299 + g * 587 + b * 114) / 1000
                if (lum > 205 && kotlin.math.abs(r - b) < 26 && kotlin.math.abs(g - b) < 26) white++
                x += step
            }
            val ok = white >= need
            if (ok && runStart < 0) runStart = y
            if (!ok && runStart >= 0) {
                if (y - runStart >= 90 && bestTop < 0) {
                    bestTop = runStart
                    bestBottom = y - 1
                }
                runStart = -1
            }
        }
        if (bestTop < 0 && runStart >= 0 && h - runStart >= 90) {
            bestTop = runStart
            bestBottom = h - 1
        }
        return if (bestTop < 0) "未见白卡" else "卡=$bestTop..$bestBottom 高=${bestBottom - bestTop + 1}"
    }
}
