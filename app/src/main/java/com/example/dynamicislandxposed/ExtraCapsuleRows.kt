package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 大胶囊里的「附加行」：下载任务、通话。
 *
 * 都是 58dp 一条，外壳和音乐岛/消息行完全一致（同一个圆角、描边、内边距），
 * 由 [MediaIslandView] 插进自己的 rootStack，不单独开窗、也不进收纳小胶囊。
 * 这两行都是「自动常驻」的：不跑 3s 回缩，只能由业务结束（下载完成/取消、通话挂断）收掉。
 */
internal object ExtraRowStyle {
    const val HEIGHT_DP = 58
    const val GAP_DP = 6
    const val BG = "#F20A0A0C"
    const val STROKE = "#26FFFFFF"
    const val TITLE_SP = 15f
    const val SUB_SP = 11.5f
    const val ACCENT = "#FF5AC8FA"
}

private fun Context.dpExtra(v: Number): Int =
    (v.toFloat() * resources.displayMetrics.density).toInt()

/**
 * 本模块自己的 drawable 必须按模块包的资源表取。
 *
 * 行现在也会在 SystemUI 进程里创建（宿主一行一窗），那里的 Context 是系统界面的，
 * `R.drawable.ic_call_answer` 这串 ID 拿去 SystemUI 的资源表里查，命中的是别人的资源，
 * 于是接听/挂断圈里一片空白（23:44 截图）。统一走模块包的 Resources，两边取到的是同一张图。
 */
internal object RowRes {
    private var res: android.content.res.Resources? = null

    fun drawable(context: Context, id: Int): android.graphics.drawable.Drawable? {
        val r = res ?: runCatching {
            context.createPackageContext(
                IslandBridge.MODULE_PACKAGE,
                Context.CONTEXT_IGNORE_SECURITY
            ).resources
        }.getOrNull() ?: context.resources
        res = r
        return runCatching { r.getDrawable(id, null) }.getOrNull()
    }
}

/**
 * 通话行：左侧图标 + 姓名/号码 + 状态（来电 / 通话中 · 计时），右侧 1~2 个圆钮。
 *
 * 按钮直接发原通知里的 Action PendingIntent，所以不需要任何通话权限；
 * 微信语音/视频通话、系统电话走同一套。
 */
internal class CallCapsuleRow(context: Context) : FrameLayout(context) {

    private val icon: ImageView
    private val title: TextView
    private val sub: TextView
    private val buttons: LinearLayout

    /** 接听/挂断动作；null 表示这条通知没有对应按钮 */
    var onAnswer: (() -> Unit)? = null
    var onEnd: (() -> Unit)? = null
    var onOpen: (() -> Unit)? = null
    /** 通话中的「听筒 ⇄ 扬声器」切换 */
    var onToggleSpeaker: (() -> Unit)? = null

    // 按钮重建要记住当前状态（切换扬声器后原地换图标，不重排整行）
    private var btnAnswer = false
    private var btnEnd = false
    private var btnInCall = false
    private var speakerOn = false

    init {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            context.dpExtra(ExtraRowStyle.HEIGHT_DP)
        )
        background = null // 材质由整扇窗承担，行不再各铺一块
        clipToOutline = true
        visibility = View.GONE
        isClickable = false

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpExtra(10), 0, context.dpExtra(6), 0)
        }
        icon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                context.dpExtra(32), context.dpExtra(32)
            ).apply { rightMargin = context.dpExtra(10) }
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        GlassStyle.registerToneBackground(
            icon, darkColor = 0x1FFFFFFF, lightColor = 0x14000000,
            radiusPx = context.dpExtra(16).toFloat()
        )
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        title = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = ExtraRowStyle.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        sub = TextView(context).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = ExtraRowStyle.SUB_SP
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, context.dpExtra(2), 0, 0)
        }
        texts.addView(title)
        texts.addView(sub)
        buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inner.addView(icon)
        inner.addView(texts)
        inner.addView(buttons)
        addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    /**
     * @param canAnswer 还在响铃（有接听动作）
     * @param canEnd 有挂断动作
     * @param timer 已接通时的计时文字（"通话中 · 00:12"）；没接通传 null
     */
    fun bind(
        pkg: String,
        caller: String,
        status: String,
        canAnswer: Boolean,
        canEnd: Boolean,
        timer: String?,
        onAnswer: (() -> Unit)?,
        onEnd: (() -> Unit)?,
        onOpen: (() -> Unit)?,
        speakerOn: Boolean = false,
        onToggleSpeaker: (() -> Unit)? = null
    ) {
        this.onAnswer = onAnswer
        this.onEnd = onEnd
        this.onOpen = onOpen
        this.onToggleSpeaker = onToggleSpeaker
        this.speakerOn = speakerOn
        val appIcon = runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
        if (appIcon != null) {
            icon.setImageDrawable(appIcon)
            icon.imageTintList = null
            icon.scaleType = ImageView.ScaleType.CENTER_CROP
        } else {
            // 包图标取不到（罕见 ROM / 包名对不上）：回退系统听筒，别让图标格空掉
            val fallback = runCatching { context.getDrawable(android.R.drawable.ic_menu_call) }.getOrNull()
            if (fallback != null) {
                icon.setImageDrawable(fallback)
                icon.imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
                icon.scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
        }
        icon.visibility = View.VISIBLE
        title.text = caller.ifBlank { pkg }
        sub.text = timer ?: status
        btnAnswer = canAnswer
        btnEnd = canEnd
        btnInCall = timer != null
        rebuildButtons()
    }

    fun setTimer(text: String) {
        sub.text = text
    }

    /** 通了话才有「听筒 ⇄ 扬声器」这第三颗钮；切换后只重建按钮，不动行内容 */
    fun setSpeakerOn(on: Boolean) {
        if (speakerOn == on) return
        speakerOn = on
        rebuildButtons()
    }

    private fun rebuildButtons() {
        buttons.removeAllViews()
        // 通话中先给扬声器钮，接听/挂断排后面，和系统通话界面同序
        if (btnInCall) {
            buttons.addView(
                circleIconButton(
                    R.drawable.ic_call_speaker,
                    // 免提打开时整颗钮变绿底白图标（和接听同色），关掉回到灰色半透明
                    if (speakerOn) "#FF23C15F" else "#33FFFFFF",
                    tintHex = "#FFFFFFFF",
                    desc = if (speakerOn) "关闭免提" else "打开免提"
                ) {
                    onToggleSpeaker?.invoke() ?: onOpen?.invoke()
                }
            )
        }
        // dev-1298 §19.453：来电横幅按钮顺序对齐系统：左挂断（红）、右接听（绿）。
        if (btnEnd) {
            buttons.addView(circleIconButton(R.drawable.ic_call_end, "#FFE5484D", desc = "挂断") { onEnd?.invoke() })
        }
        if (btnAnswer) {
            buttons.addView(circleIconButton(R.drawable.ic_call_answer, "#FF23C15F", desc = "接听") { onAnswer?.invoke() })
        }
        if (!btnInCall && !btnAnswer && !btnEnd) {
            // 通知里没有任何动作（部分 Flyme 通话中通知）：点整条去通话界面
            buttons.addView(circleButton("›", "#33FFFFFF") { onOpen?.invoke() })
        }
    }

    /** 圆形图标钮（听筒/挂断/扬声器）：40dp 圆底 + 矢量图标 */
    private fun circleIconButton(
        iconRes: Int,
        colorHex: String,
        tintHex: String = "#FFFFFFFF",
        desc: String = "",
        click: () -> Unit
    ): ImageView {
        val size = context.dpExtra(40)
        return ImageView(context).apply {
            RowRes.drawable(context, iconRes)?.let { setImageDrawable(it) }
            imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor(tintHex))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val pad = context.dpExtra(8)
            setPadding(pad, pad, pad, pad)
            if (colorHex.equals("#33FFFFFF", ignoreCase = true)) {
                GlassStyle.registerToneBackground(
                    this, darkColor = 0x33FFFFFF, lightColor = 0x24000000, radiusPx = size / 2f
                )
            } else {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(colorHex))
                    cornerRadius = size / 2f
                }
            }
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                leftMargin = context.dpExtra(4)
                rightMargin = context.dpExtra(4)
            }
            isClickable = true
            isFocusable = false
            contentDescription = desc
            // 只回调业务动作：以前这里再调一次 performClick()，等于把同一个点击监听重新触发一遍，
            // 无限递归直到 StackOverflowError —— 按接听/挂断就崩进程。
            setOnClickListener { click() }
        }
    }

    private fun circleButton(glyph: String, colorHex: String, click: () -> Unit): TextView {
        val size = context.dpExtra(40)
        return TextView(context).apply {
            text = glyph
            setTextColor(Color.WHITE)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            if (colorHex.equals("#33FFFFFF", ignoreCase = true)) {
                GlassStyle.registerToneBackground(
                    this, darkColor = 0x33FFFFFF, lightColor = 0x24000000, radiusPx = size / 2f
                )
            } else {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(colorHex))
                    cornerRadius = size / 2f
                }
            }
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                leftMargin = context.dpExtra(4)
                rightMargin = context.dpExtra(4)
            }
            isClickable = true
            isFocusable = false
            setOnClickListener { click() }
        }
    }

    /** 触摸是否落在按钮上：是的话把手势让给按钮，不抢横滑 */
    fun hasButtonAt(x: Float, y: Float): Boolean {
        if (visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        for (i in 0 until buttons.childCount) {
            val child = buttons.getChildAt(i) ?: continue
            child.getLocationOnScreen(loc)
            if (x >= loc[0] && x <= loc[0] + child.width &&
                y >= loc[1] && y <= loc[1] + child.height
            ) return true
        }
        return false
    }
}

/**
 * 下载行：文件名 / 「正在下载 45% · 12.5MB/48MB · 2.3MB/s」，底部 2dp 进度条。
 * 百分比原地刷新，不重建行；完成时显示「下载完成」，3s 后由业务收掉。
 */
internal class DownloadCapsuleRow(context: Context) : FrameLayout(context) {

    private val icon: ImageView
    private val title: TextView
    private val sub: TextView
    private val track: View
    private val fill: View
    var onOpen: (() -> Unit)? = null

    init {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            context.dpExtra(ExtraRowStyle.HEIGHT_DP)
        )
        background = null // 材质由整扇窗承担，行不再各铺一块
        clipToOutline = true
        visibility = View.GONE
        isClickable = false

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpExtra(10), 0, context.dpExtra(14), 0)
        }
        icon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                context.dpExtra(32), context.dpExtra(32)
            ).apply { rightMargin = context.dpExtra(10) }
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        GlassStyle.registerToneBackground(
            icon, darkColor = 0x1FFFFFFF, lightColor = 0x14000000,
            radiusPx = context.dpExtra(16).toFloat()
        )
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        title = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = ExtraRowStyle.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        sub = TextView(context).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = ExtraRowStyle.SUB_SP
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, context.dpExtra(2), 0, 0)
        }
        texts.addView(title)
        texts.addView(sub)
        inner.addView(icon)
        inner.addView(texts)
        addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 底部 2dp 进度条：只铺在行内，左右各留 26dp，和音乐进度条同一视觉
        track = View(context).apply {
            visibility = View.GONE
        }
        GlassStyle.registerToneBackground(
            track, darkColor = 0x33FFFFFF, lightColor = 0x24000000,
            radiusPx = context.dpExtra(1).toFloat()
        )
        fill = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(ExtraRowStyle.ACCENT))
                cornerRadius = context.dpExtra(1).toFloat()
            }
            visibility = View.GONE
        }
        addView(track, LayoutParams(LayoutParams.MATCH_PARENT, context.dpExtra(2), Gravity.BOTTOM).apply {
            leftMargin = context.dpExtra(26)
            rightMargin = context.dpExtra(26)
            bottomMargin = context.dpExtra(3)
        })
        addView(fill, LayoutParams(LayoutParams.MATCH_PARENT, context.dpExtra(2), Gravity.BOTTOM).apply {
            leftMargin = context.dpExtra(26)
            rightMargin = context.dpExtra(26)
            bottomMargin = context.dpExtra(3)
        })
    }

    fun bind(pkg: String, line1: String, line2: String, pct: Int, onOpen: (() -> Unit)?) {
        this.onOpen = onOpen
        runCatching { context.packageManager.getApplicationIcon(pkg) }
            .getOrNull()?.let {
                icon.setImageDrawable(it)
                icon.visibility = View.VISIBLE
            } ?: run { icon.visibility = View.GONE }
        title.text = line1
        sub.text = line2
        setPct(pct)
    }

    fun update(line1: String?, line2: String?, pct: Int) {
        if (line1 != null) title.text = line1
        if (line2 != null) sub.text = line2
        setPct(pct)
    }

    private fun setPct(pct: Int) {
        val show = pct in 0..100
        track.visibility = if (show) View.VISIBLE else View.GONE
        fill.visibility = if (show) View.VISIBLE else View.GONE
        if (show) fill.scaleX = (pct.coerceIn(0, 100) / 100f)
    }
}

/**
 * 导航行：和下载行同一套外壳（58dp、圆角、2dp 进度条），
 * 第一行「预计 21:35 到达」，第二行「距目的地 5.7km · 9分钟」。
 *
 * 数据来自 [NavNotify]：导航 App 的卡片是自定义 RemoteViews，距离/时间常只在
 * 它自己的布局里，所以文案有两路来源；读不到就退回原文案，进度条只在有百分比时出现。
 */
internal class NavCapsuleRow(context: Context) : FrameLayout(context) {

    private val icon: ImageView
    private val title: TextView
    private val sub: TextView
    private val track: View
    private val fill: View
    var onOpen: (() -> Unit)? = null

    init {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            context.dpExtra(ExtraRowStyle.HEIGHT_DP)
        )
        background = null // 材质由整扇窗承担，行不再各铺一块
        clipToOutline = true
        visibility = View.GONE
        isClickable = false

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpExtra(10), 0, context.dpExtra(14), 0)
        }
        icon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                context.dpExtra(32), context.dpExtra(32)
            ).apply { rightMargin = context.dpExtra(10) }
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        GlassStyle.registerToneBackground(
            icon, darkColor = 0x1FFFFFFF, lightColor = 0x14000000,
            radiusPx = context.dpExtra(16).toFloat()
        )
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        title = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = ExtraRowStyle.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        sub = TextView(context).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = ExtraRowStyle.SUB_SP
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, context.dpExtra(2), 0, 0)
        }
        texts.addView(title)
        texts.addView(sub)
        inner.addView(icon)
        inner.addView(texts)
        addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        track = View(context).apply {
            visibility = View.GONE
        }
        GlassStyle.registerToneBackground(
            track, darkColor = 0x33FFFFFF, lightColor = 0x24000000,
            radiusPx = context.dpExtra(1).toFloat()
        )
        fill = View(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(ExtraRowStyle.ACCENT))
                cornerRadius = context.dpExtra(1).toFloat()
            }
            visibility = View.GONE
        }
        addView(track, LayoutParams(LayoutParams.MATCH_PARENT, context.dpExtra(2), Gravity.BOTTOM).apply {
            leftMargin = context.dpExtra(26)
            rightMargin = context.dpExtra(26)
            bottomMargin = context.dpExtra(3)
        })
        addView(fill, LayoutParams(LayoutParams.MATCH_PARENT, context.dpExtra(2), Gravity.BOTTOM).apply {
            leftMargin = context.dpExtra(26)
            rightMargin = context.dpExtra(26)
            bottomMargin = context.dpExtra(3)
        })
    }

    fun bind(pkg: String, line1: String, line2: String, pct: Int, onOpen: (() -> Unit)?) {
        this.onOpen = onOpen
        runCatching { context.packageManager.getApplicationIcon(pkg) }
            .getOrNull()?.let {
                icon.setImageDrawable(it)
                icon.visibility = View.VISIBLE
            } ?: run { icon.visibility = View.GONE }
        title.text = line1
        sub.text = line2
        setPct(pct)
    }

    fun update(line1: String?, line2: String?, pct: Int) {
        if (line1 != null) title.text = line1
        if (line2 != null) sub.text = line2
        setPct(pct)
    }

    private fun setPct(pct: Int) {
        val show = pct in 0..100
        track.visibility = if (show) View.VISIBLE else View.GONE
        fill.visibility = if (show) View.VISIBLE else View.GONE
        if (show) fill.scaleX = (pct.coerceIn(0, 100) / 100f)
    }
}
