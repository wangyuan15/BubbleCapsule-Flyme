package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.max

/**
 * 自绘的媒体控制图标（上一首 / 播放 / 暂停 / 下一首）。
 */
class MediaIconButton(context: Context, kind: Int) : View(context) {

    var kind: Int = kind
        private set

    fun setKind(value: Int) {
        if (kind == value) return
        kind = value
        invalidate()
    }

    /** 底色是浅色时图标要反过来画成深色，不然白图标压白底看不见 */
    fun setInk(color: Int) {
        if (paint.color == color) return
        paint.color = color
        invalidate()
    }


    companion object {
        const val PREV = 0
        const val PLAY = 1
        const val PAUSE = 2
        const val NEXT = 3
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 每帧按当前底色取墨色：浅底深笔画、深底白笔画。
        // dev-925：跟所在行 TextView 共用实际采样判定，不再只看配置/状态栏信号。
        paint.color = if (GlassStyle.resolvedLightFor(this)) Color.parseColor("#E6141416") else Color.WHITE
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val size = minOf(w, h) * 0.26f

        when (kind) {
            PLAY -> {
                path.reset()
                path.moveTo(cx - size * 0.62f, cy - size)
                path.lineTo(cx + size * 0.75f, cy)
                path.lineTo(cx - size * 0.62f, cy + size)
                path.close()
                canvas.drawPath(path, paint)
            }
            PAUSE -> {
                val barW = size * 0.30f
                val gap = size * 0.24f
                val radius = barW / 2f
                canvas.drawRoundRect(cx - gap - barW, cy - size, cx - gap, cy + size, radius, radius, paint)
                canvas.drawRoundRect(cx + gap, cy - size, cx + gap + barW, cy + size, radius, radius, paint)
            }
            PREV, NEXT -> {
                val dir = if (kind == PREV) -1f else 1f
                path.reset()
                path.moveTo(cx - dir * size * 0.85f, cy - size)
                path.lineTo(cx + dir * size * 0.35f, cy)
                path.lineTo(cx - dir * size * 0.85f, cy + size)
                path.close()
                canvas.drawPath(path, paint)
                val barX = cx + dir * size * 0.5f
                val barW = size * 0.18f
                val left = minOf(barX, barX + dir * barW)
                val right = max(barX, barX + dir * barW)
                canvas.drawRoundRect(left, cy - size, right, cy + size, barW / 2f, barW / 2f, paint)
            }
        }
    }
}
