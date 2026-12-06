package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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
 * 大胶囊的行和小面板的行是同一个东西：左边一个标识（应用图标 / 联系人头像 / 色条），
 * 中间一行标题 + 一行副标题，右边一个尾数（×3 / 时间）。
 * 以前这套排版在小面板里手摆一遍（`appRow` / `contactRow`），在大胶囊里再摆一遍，
 * 字号、内边距、省略号策略各写一份，改一处忘一处。
 *
 * 现在两边都用它：调用方只决定「塞什么内容」，不再自己拼布局。
 * 尺寸全部读 [RowMetrics]，行高统一 58dp，圆角交给窗背景的 outline。
 */
class RowContent(context: Context) : LinearLayout(context) {

    private val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), 0, dp(6), 0)
        layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }

    private val titleView = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = RowMetrics.TITLE_SP
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val subView = TextView(context).apply {
        setTextColor(Color.parseColor("#99FFFFFF"))
        textSize = RowMetrics.SUB_SP
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }

    private val trailingView = TextView(context).apply {
        setTextColor(Color.parseColor("#99FFFFFF"))
        textSize = RowMetrics.SUB_SP
        setPadding(dp(4), 0, dp(4), 0)
        visibility = View.GONE
    }

    /** 左侧已经插了几个 view（色条 / 图标），正文列永远排在它们后面 */
    private var leadingCount = 0

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(RowMetrics.PAD_LEFT_DP), 0, dp(RowMetrics.PAD_RIGHT_DP), 0)
        textColumn.addView(titleView)
        textColumn.addView(subView)
        addView(textColumn)
        addView(trailingView)
    }

    /** 在最左侧追加一个装饰（色条 / 头像）：后加的在右边 */
    fun addLeading(view: View): RowContent {
        addView(view, leadingCount)
        leadingCount++
        return this
    }

    /** 一枚应用图标（22dp，和原来小面板一致） */
    fun setAppIcon(pkg: String): RowContent {
        val iv = ImageView(context).apply {
            layoutParams = LayoutParams(dp(22), dp(22))
            scaleType = ImageView.ScaleType.CENTER_CROP
            runCatching { context.packageManager.getApplicationIcon(pkg) }
                .getOrNull()?.let { setImageDrawable(it) }
        }
        return addLeading(iv)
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