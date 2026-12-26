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
 * 宿主大胶囊的四行 View 工厂。
 *
 * 复用现有 CallCapsuleRow / DownloadCapsuleRow，音乐和消息各补一个宿主行；
 * 行只负责显示和回事件，点击后的业务仍在 App。
 */
internal object HostBigRowFactory {

    fun create(
        context: Context,
        state: HostBigRowState,
        blurBacked: Boolean = false,
        onEvent: (String, String) -> Unit
    ): View {
        val row: View = when (state.type) {
            "call" -> CallCapsuleRow(context).apply { visibility = View.VISIBLE }
            "music" -> HostBigMusicRow(context, onEvent)
            "download" -> DownloadCapsuleRow(context).apply { visibility = View.VISIBLE }
            "message" -> HostBigMessageRow(context, onEvent)
            else -> HostBigMessageRow(context, onEvent)
        }
        row.clipToOutline = true
        // dev-1042：不在这里挂没有 posProvider 的玻璃底。宿主行窗会在 attach()/show()
        // 里通过 HostRowWindow.applyBackdrop() 统一挂带实时窗口坐标的 bigrow 背景；
        // 这里若先建一枚无坐标底，任何漏走 applyBackdrop 的路径都会退回 root.layoutParams
        // 的旧 y（折射背景停在旧位置）。此改动仅宿主行工厂，不影响 App 自绘（API）路径。
        row.contentDescription = if (state.title.isBlank()) state.type else state.title
        return row
    }

    fun bind(
        row: View,
        state: HostBigRowState,
        blurBacked: Boolean = false,
        onEvent: (String, String) -> Unit
    ) {
        when (row) {
            is CallCapsuleRow -> {
                // 计时文字只认 App 那边算好的那一份（callTimerText 是唯一出处）
                val timer = state.timerText.ifBlank { null }
                // 点整条 = 去通话界面：和 App 自绘的「通话行独立窗」点击同一条动作
                row.setOnClickListener { onEvent(state.key, "open") }
                row.bind(
                    pkg = state.pkg,
                    caller = state.title.ifBlank { state.pkg },
                    status = state.status.ifBlank { "通话" },
                    canAnswer = state.canAnswer,
                    canEnd = state.canEnd,
                    timer = timer,
                    onAnswer = { onEvent(state.key, "answer") },
                    onEnd = { onEvent(state.key, "end") },
                    onOpen = { onEvent(state.key, "open") },
                    speakerOn = state.speakerOn,
                    onToggleSpeaker = { onEvent(state.key, "speaker") }
                )
            }
            is HostBigMusicRow -> row.bind(state, onEvent)
            is DownloadCapsuleRow -> {
                // 点整条 = 打开下载所在的应用：和 App 自绘的「下载行独立窗」点击同一条
                row.setOnClickListener { onEvent(state.key, "open") }
                row.bind(
                    pkg = state.pkg,
                    line1 = state.title,
                    line2 = state.subtitle,
                    pct = state.progress,
                    onOpen = { onEvent(state.key, "open") }
                )
            }
            is HostBigMessageRow -> row.bind(state, onEvent)
        }
        row.clipToOutline = true
        // dev-1042：背景统一交给 HostRowWindow.applyBackdrop() 的实时坐标 provider 设置，
        // bind() 不再覆盖成无 posProvider 的胶囊底（原因同上，仅宿主行工厂）。
        row.contentDescription = buildString {
            append(state.type)
            if (state.title.isNotBlank()) append("，").append(state.title)
            if (state.subtitle.isNotBlank()) append("，").append(state.subtitle)
        }
        // dev-925：字色由 HostBigCapsule.show / HostRowWindow.applyBackdrop 按真实屏幕矩形采样后定，
        // 这里不再用 overlay 下不可靠的 getLocationOnScreen 提前定色（会登记错位的 PreDraw）。
    }
}

/** 宿主音乐行：32dp 封面 + 标题/副标题 + 上一首/播放暂停/下一首。 */
internal class HostBigMusicRow(
    context: Context,
    private val onEvent: (String, String) -> Unit
) : FrameLayout(context) {

    private val art = ImageView(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(10) }
        scaleType = ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
    }
    private val title = TextView(context).apply {
        setTextColor(Color.WHITE)
        // 和 App 那枚音乐岛同一口径（15sp / 11.5sp），宿主行不能比它“胖一圈”
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val sub = TextView(context).apply {
        setTextColor(Color.parseColor("#B3FFFFFF"))
        textSize = 11.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(2), 0, 0)
    }
    private val buttons = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val prev = mediaButton(MediaIconButton.PREV)
    private val play = mediaButton(MediaIconButton.PLAY)
    private val next = mediaButton(MediaIconButton.NEXT)

    init {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(RowMetrics.ROW_H_DP)
        )
        clipToOutline = true
        GlassStyle.registerToneBackground(
            art, darkColor = 0x1FFFFFFF, lightColor = 0x14000000, radiusPx = dp(16).toFloat()
        )
        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(RowMetrics.PAD_LEFT_DP), dp(7), dp(6), dp(7))
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(title)
        texts.addView(sub)
        buttons.addView(prev)
        buttons.addView(play)
        buttons.addView(next)
        inner.addView(art)
        inner.addView(texts)
        inner.addView(buttons)
        addView(inner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        setOnClickListener { onEvent("music", "open") }
    }

    fun bind(state: HostBigRowState, onEvent: (String, String) -> Unit) {
        // dev-922：标题/包名都空时兜底成「音乐」，绝不显示无字胶囊
        title.text = state.title.ifBlank { state.pkg.ifBlank { "音乐" } }
        sub.text = state.subtitle
        val artBitmap = state.art
        if (artBitmap != null) {
            art.setImageBitmap(artBitmap)
        } else {
            runCatching { context.packageManager.getApplicationIcon(state.pkg) }
                .getOrNull()?.let { art.setImageDrawable(it) }
        }
        play.setKind(if (state.playing) MediaIconButton.PAUSE else MediaIconButton.PLAY)
        prev.alpha = if (state.canPrev) 1f else 0.32f
        next.alpha = if (state.canNext) 1f else 0.32f
        prev.isEnabled = state.canPrev
        next.isEnabled = state.canNext
        play.contentDescription = if (state.playing) "暂停" else "播放"
        prev.contentDescription = "上一首"
        next.contentDescription = "下一首"
        setOnClickListener { onEvent(state.key, "open") }
    }

    private fun mediaButton(kind: Int): MediaIconButton = MediaIconButton(context, kind).apply {
        // App 音乐岛的按键是 26dp、右间距 6dp；宿主用 40dp 会明显“大一圈”
        layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
            leftMargin = dp(6)
        }
        GlassStyle.registerToneBackground(
            this, darkColor = 0x14FFFFFF, lightColor = 0x1F000000, radiusPx = -1f
        )
        isClickable = true
        isFocusable = false
        when (kind) {
            MediaIconButton.PREV -> setOnClickListener { onEvent("music", "prev") }
            MediaIconButton.NEXT -> setOnClickListener { onEvent("music", "next") }
            else -> setOnClickListener { onEvent("music", "toggle") }
        }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}

/** 宿主消息行：RowContent 的 58dp 胶囊版，保留应用图标、两行文本和未读数。 */
internal class HostBigMessageRow(
    context: Context,
    private val onEvent: (String, String) -> Unit
) : FrameLayout(context) {

    private val content = RowContent(context, RowContent.Preset.CAPSULE)
    private val icon = content.capsuleIcon()

    init {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(RowMetrics.ROW_H_DP)
        )
        clipToOutline = true
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        setOnClickListener { onEvent("message", "tap") }
    }

    fun bind(state: HostBigRowState, onEvent: (String, String) -> Unit) {
        val bitmap = state.icon
        if (bitmap != null) {
            icon.setImageBitmap(bitmap)
        } else {
            runCatching { context.packageManager.getApplicationIcon(state.pkg) }
                .getOrNull()?.let { icon.setImageDrawable(it) }
        }
        content.setContent(
            title = state.title.ifBlank { state.pkg },
            subtitle = state.subtitle,
            // 大胶囊行尾不再显示「×N」：同一会话合并了几条是内部记账，
            // 摆在行尾看着像消息数量角标，用户不需要
            trailing = state.trailing
        )
        setOnClickListener { onEvent(state.key, "tap") }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
