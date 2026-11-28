package com.example.dynamicislandxposed

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 统一的控件外观：开关墨绿同时用作滑杆填充色；状态信息用圆角白底气泡浮出来。
 */
object Ui {

    /** 开关的墨绿，滑杆用同一个色，保证「颜色和开关统一」 */
    const val ACCENT = 0xFF00695C.toInt()

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    /**
     * 2 秒圆角白底气泡，居中浮在当前页面最上层。
     * 同一个页面只保留一个，连续触发时旧的先撤掉。
     */
    fun bubble(activity: Activity, text: CharSequence, duration: Long = 2000L) {
        if (text.isBlank()) return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        root.findViewWithTag<TextView>("ui_bubble")?.let { root.removeView(it) }
        val tv = TextView(activity).apply {
            tag = "ui_bubble"
            this.text = text
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(0xFF17181C.toInt())
            setPadding(dp(activity, 22), dp(activity, 16), dp(activity, 22), dp(activity, 16))
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(activity, 20).toFloat()
            }
            elevation = dp(activity, 8).toFloat()
            alpha = 0f
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER
            marginStart = dp(activity, 32)
            marginEnd = dp(activity, 32)
        }
        root.addView(tv, lp)
        tv.animate().alpha(1f).setDuration(120).start()
        tv.postDelayed({
            tv.animate().alpha(0f).setDuration(160).withEndAction {
                runCatching { root.removeView(tv) }
            }.start()
        }, duration)
    }

    /**
     * 一条带名字的滑杆：左边是名字（16sp 粗体），右边是当前值徽标（浅绿底绿字），
     * 下面才是细滑杆本体。名字保留、说明文字一概不放。
     */
    class SliderRow(
        context: Context,
        title: String,
        max: Int,
        initial: Int,
        private val format: (Int) -> String
    ) : LinearLayout(context) {

        val bar = IslandSlider(context)
        private val valueText = TextView(context)

        var onValueChanged: ((Int) -> Unit)? = null
        var onTrackingStop: (() -> Unit)? = null

        init {
            orientation = VERTICAL
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 4))

            val head = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            head.addView(TextView(context).apply {
                text = title
                textSize = 16f
                setTextColor(0xFF17181C.toInt())
                paint.isFakeBoldText = true
            }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            valueText.apply {
                textSize = 13f
                setTextColor(ACCENT)
                paint.isFakeBoldText = true
                setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
                background = GradientDrawable().apply {
                    setColor(0xFFE1F0EB.toInt())
                    cornerRadius = dp(context, 10).toFloat()
                }
            }
            head.addView(valueText, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(head)

            bar.max = max
            bar.progress = initial.coerceIn(0, max)
            addView(bar, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            valueText.text = format(bar.progress)

            bar.onProgressChanged = { v, fromUser ->
                valueText.text = format(v)
                if (fromUser) onValueChanged?.invoke(v)
            }
            bar.onStopTracking = { onTrackingStop?.invoke() }
        }

        fun refreshValue() {
            valueText.text = format(bar.progress)
        }
    }

    /** 对话框改成大圆角，不要直角 */
    fun round(dialog: androidx.appcompat.app.AlertDialog) {
        dialog.setOnShowListener {
            val window = dialog.window ?: return@setOnShowListener
            window.setBackgroundDrawable(GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(dialog.context, 26).toFloat()
            })
            val width = (dialog.context.resources.displayMetrics.widthPixels * 0.86f).toInt()
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
}
