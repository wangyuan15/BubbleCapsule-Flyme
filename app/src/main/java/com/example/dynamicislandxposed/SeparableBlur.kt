package com.example.dynamicislandxposed

import android.graphics.Bitmap

/**
 * 可分离盒式模糊（Separable Box Blur）。
 *
 * 与 [StackBlur] 的分工：
 *  - StackBlur 是单遍栈式，观感柔和，但每次抓取都要按整张图宽高分配 r/g/b 三块大数组，
 *    256~320 宽下每次模糊要 churn 出几 MB；
 *  - 这里把模糊拆成「横向一遍 + 纵向一遍」两遍独立的滑动窗口平均，每遍只需一行/一列的
 *    运行和（running sum），分配只剩两个 IntArray，半径越大越划算，也撑得住更低的采样分辨率。
 *
 * 盒式比栈式略方正，但快照本身已经降采样到 256 宽、上面还叠了静态噪点颗粒（见 GlassPillDrawable），
 * 方块接缝被颗粒吃掉，观感差异需要真机 A/B 确认；要回到旧观感只需把调用点换回 StackBlur。
 *
 * 保留两点与原链路一致：
 *  - alpha 通道取原值，不强行按 0xFF 覆盖；
 *  - 半径越界自动收敛，不返回 null。
 */
object SeparableBlur {

    fun blur(src: Bitmap, radius: Int): Bitmap {
        if (radius < 1) return src
        val w = src.width
        val h = src.height
        if (w < 2 || h < 2) return src

        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val pix = IntArray(w * h)
        out.getPixels(pix, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)

        // 横向：每一行独立开一个滑动窗口，写到 tmp
        for (y in 0 until h) {
            val row = y * w
            var r = 0; var g = 0; var b = 0
            val leftEdge = 0
            val rightEdge = w - 1
            for (k in -radius..radius) {
                val p = pix[row + (k.coerceIn(leftEdge, rightEdge))]
                r += (p ushr 16) and 0xFF
                g += (p ushr 8) and 0xFF
                b += p and 0xFF
            }
            for (x in 0 until w) {
                tmp[row + x] = avgPacked(r, g, b, windowCount(radius))
                // 窗口右移：丢左、补右
                val removeIdx = (x - radius).coerceIn(leftEdge, rightEdge)
                val addIdx = (x + radius + 1).coerceIn(leftEdge, rightEdge)
                val pr = pix[row + removeIdx]; val pa = pix[row + addIdx]
                r += ((pa ushr 16) and 0xFF) - ((pr ushr 16) and 0xFF)
                g += ((pa ushr 8) and 0xFF) - ((pr ushr 8) and 0xFF)
                b += (pa and 0xFF) - (pr and 0xFF)
            }
        }

        // 纵向：每一列独立滑动，写回 pix；alpha 保留原图，只换 RGB
        for (x in 0 until w) {
            var r = 0; var g = 0; var b = 0
            val topEdge = 0
            val bottomEdge = h - 1
            for (k in -radius..radius) {
                val p = tmp[(k.coerceIn(topEdge, bottomEdge)) * w + x]
                r += (p ushr 16) and 0xFF
                g += (p ushr 8) and 0xFF
                b += p and 0xFF
            }
            for (y in 0 until h) {
                val idx = y * w + x
                val srcP = pix[idx]
                val avg = avgPacked(r, g, b, windowCount(radius))
                pix[idx] = (srcP and 0xFF000000.toInt()) or (avg and 0x00FFFFFF)
                val removeIdx = (y - radius).coerceIn(topEdge, bottomEdge)
                val addIdx = (y + radius + 1).coerceIn(topEdge, bottomEdge)
                val pr = tmp[removeIdx * w + x]; val pa = tmp[addIdx * w + x]
                r += ((pa ushr 16) and 0xFF) - ((pr ushr 16) and 0xFF)
                g += ((pa ushr 8) and 0xFF) - ((pr ushr 8) and 0xFF)
                b += (pa and 0xFF) - (pr and 0xFF)
            }
        }

        out.setPixels(pix, 0, w, 0, 0, w, h)
        return out
    }

    private fun windowCount(radius: Int) = radius * 2 + 1

    private fun avgPacked(r: Int, g: Int, b: Int, count: Int): Int {
        val ar = r / count
        val ag = g / count
        val ab = b / count
        return (ar shl 16) or (ag shl 8) or ab
    }
}
