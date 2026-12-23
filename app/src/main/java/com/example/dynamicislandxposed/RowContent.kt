package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 一行胶囊的内容（统一后端 · 渲染层）。
 *
 * 大胶囊的消息行、小面板的应用行/联系人行，结构是同一样东西：
 * 左边一个标识（应用图标 / 联系人头像 / 色条），中间标题 + 副标题，右边一个尾数。
 * 以前这三处各摆一遍，字号、内边距、省略号策略各写一份。
 *
 * 现在统一到这里，两套密度用 [Preset] 表达，值全部取自原实现，观感不变：
 * - [Preset.PANEL]：小面板 58dp 行，图标 22dp，标题 16sp，副标题 #99FFFFFF。
 * - [Preset.CAPSULE]：大胶囊消息行，图标 32dp 带底，标题 16sp，副标题 #B3FFFFFF。
 *   12-07 口径：两档标题统一 16sp，不再一小一大。
 *
 * 行高、圆角、背景仍由调用方决定（窗背景走 outline），这里只管行内排版。
 */
class RowContent(context: Context, preset: Preset = Preset.PANEL) : LinearLayout(context) {

    enum class Preset { PANEL, CAPSULE }

    private val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        if (preset == Preset.PANEL) setPadding(dp(8), 0, dp(6), 0)
        layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private val titleView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = if (preset == Preset.CAPSULE) RowMetrics.CAPSULE_MSG_TITLE_SP else RowMetrics.TITLE_SP
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val subView = TextView(context).apply {
        setTextColor(Color.parseColor(if (preset == Preset.CAPSULE) "#B3FFFFFF" else "#99FFFFFF"))
        textSize = if (preset == Preset.CAPSULE) RowMetrics.CAPSULE_MSG_SUB_SP else RowMetrics.SUB_SP
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (preset == Preset.CAPSULE) setPadding(0, dp(2), 0, 0)
        visibility = View.GONE
    }

    private val trailingView = TextView(context).apply {
        setTextColor(Color.parseColor(if (preset == Preset.CAPSULE) "#C3D0DF" else "#99FFFFFF"))
        textSize = if (preset == Preset.CAPSULE) 12f else RowMetrics.SUB_SP
        if (preset == Preset.CAPSULE) setPadding(dp(4), 0, dp(3), 0) else setPadding(dp(4), 0, dp(4), 0)
        visibility = View.GONE
    }

    /** 左侧已经插了几个 view（色条 / 图标），正文列永远排在它们后面 */
    private var leadingCount = 0

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (preset == Preset.CAPSULE) {
            setPadding(dp(RowMetrics.PAD_LEFT_DP), dp(7), dp(6), dp(7))
        } else {
            setPadding(dp(RowMetrics.PAD_LEFT_DP), 0, dp(RowMetrics.PAD_RIGHT_DP), 0)
        }
        textColumn.addView(titleView)
        textColumn.addView(subView)
        addView(textColumn)
        addView(trailingView)
    }

    val title: TextView get() = titleView
    val subtitle: TextView get() = subView
    val trailing: TextView get() = trailingView

    /** 在最左侧追加一个装饰（色条 / 头像 / 图标）：后加的在右边 */
    fun addLeading(view: View): RowContent {
        addView(view, leadingCount)
        leadingCount++
        return this
    }

    /** 一枚应用图标（22dp，小面板口径） */
    fun setAppIcon(pkg: String): RowContent {
        val iv = ImageView(context).apply {
            layoutParams = LayoutParams(dp(22), dp(22))
            scaleType = ImageView.ScaleType.CENTER_CROP
            runCatching { context.packageManager.getApplicationIcon(pkg) }
                .getOrNull()?.let { setImageDrawable(it) }
        }
        return addLeading(iv)
    }

    /** 大胶囊消息行那枚 32dp 圆底图标，返回句柄方便后面换图 */
    /** 大胶囊消息行默认 32dp；小胶囊应用图标按调用方传 26dp（圆底/底色不变） */
    fun capsuleIcon(sizeDp: Int = 32): ImageView {
        val iv = ImageView(context).apply {
            layoutParams = LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                rightMargin = dp(if (sizeDp >= 32) 10 else 8)
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        GlassStyle.registerToneBackground(
            iv, darkColor = 0x1FFFFFFF, lightColor = 0x14000000, radiusPx = dp(sizeDp) / 2f
        )
        addLeading(iv)
        return iv
    }

    fun setTitle(value: String, bold: Boolean = true): RowContent {
        titleView.text = value
        titleView.setTypeface(titleView.typeface, if (bold) Typeface.BOLD else Typeface.NORMAL)
        return this
    }

    /** 副标题：传空就整条隐藏，行内不会留一条空行把标题顶上去 */
    fun setSubtitle(value: String?): RowContent {
        if (value.isNullOrBlank()) {
            subView.visibility = View.GONE
        } else {
            subView.text = value
            subView.visibility = View.VISIBLE
        }
        return this
    }

    /** 右尾数（×3 / 时间）；空串或 null 隐藏 */
    fun setTrailing(value: String?): RowContent {
        if (value.isNullOrBlank()) {
            trailingView.visibility = View.GONE
        } else {
            trailingView.text = value
            trailingView.visibility = View.VISIBLE
        }
        return this
    }

    /** 标题/副标题一起给（多数行只要这一句） */
    fun setContent(title: String, subtitle: String? = null, trailing: String? = null): RowContent =
        setTitle(title).setSubtitle(subtitle).setTrailing(trailing)

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}