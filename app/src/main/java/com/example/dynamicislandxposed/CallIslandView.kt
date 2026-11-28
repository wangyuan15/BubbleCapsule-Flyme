package com.example.dynamicislandxposed

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.min

/**
 * 电话 / 微信语音视频通话的胶囊。
 *
 * 和消息胶囊长得一致（黑底圆角、左侧应用图标、右侧标题+状态），
 * 区别是右侧多 1~2 个圆钮：接听（绿）、挂断（红），直接发原通知里的 Action PendingIntent，
 * 所以不用任何通话权限，Meizu 电话、微信 VoIP 都能用。
 *
 * 通话中（没有「接听」按钮）时只留一个挂断钮，状态行每秒刷新一次通话时长。
 */
class CallIslandView(private val context: Context) {

    private companion object {
        const val TAG = "IslandCall"
        // 通话胶囊的位置跟着普通胶囊走，这里只留宽度上限
        const val H_DP = 58
        const val ICON_DP = 40
        const val BTN_DP = 34
        const val MAX_W_DP = 360
        const val VERTICAL_FADE_DP = CapsuleSwipe.VERTICAL_FADE_DP
        const val UP_DISMISS_RATIO = CapsuleSwipe.UP_DISMISS_RATIO

        /** Flyme / 原生电话、电信界面 */
        val DIALER_PKGS = setOf(
            "com.android.dialer", "com.android.incallui", "com.google.android.dialer",
            "com.android.telecom", "com.meizu.phone", "com.meizu.telecom",
            "com.flyme.phone", "com.flyme.dialer", "com.android.phone"
        )

        /** 来电/通话类文案（微信 VoIP 全靠这几个词认） */
        val CALL_WORD = Regex(
            "来电|通话中|正在通话|语音通话|视频通话|邀请你(视频|语音)?通话|响铃中|正在呼叫|等待对方接听|对方忙|通话邀请"
        )

        /** 未接来电不算「通话中」，交给消息胶囊收纳 */
        val MISSED_WORD = Regex("未接|未接来电|missed call", RegexOption.IGNORE_CASE)

        val ANSWER_WORD = Regex("接听|接起|answer|accept", RegexOption.IGNORE_CASE)
        val END_WORD = Regex("挂断|拒接|结束|拒绝|hang|decline|end|reject", RegexOption.IGNORE_CASE)
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var root: SwipeRoot? = null
    private var params: WindowManager.LayoutParams? = null
    private var iconView: ImageView? = null
    private var titleView: TextView? = null
    private var subView: TextView? = null
    private var buttonRow: LinearLayout? = null

    private var contentIntent: PendingIntent? = null
    private var pkg = ""
    private var callKey = ""
    private var startAt = 0L
    private var ongoing = false
    private var baseSub = ""
    private var tickRunnable: Runnable? = null

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    /** 这条通知算不算「电话」——只认来电/通话，未接来电返回 false 走消息收纳 */
    fun matches(n: Notification, packageName: String): Boolean {
        val extras = n.extras ?: return false
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val all = "$title $text $big"
        if (MISSED_WORD.containsMatchIn(all)) return false

        var hasAnswer = false
        var hasEnd = false
        for (a in n.actions.orEmpty()) {
            val t = a?.title?.toString().orEmpty()
            if (ANSWER_WORD.containsMatchIn(t)) hasAnswer = true
            if (END_WORD.containsMatchIn(t)) hasEnd = true
        }
        if (hasAnswer) return true
        if (n.category == Notification.CATEGORY_CALL) return true

        val dialer = packageName in DIALER_PKGS
        if (dialer && (CALL_WORD.containsMatchIn(all) || hasEnd)) return true
        // 微信/QQ 的语音视频通话：包名 + 关键词 + 至少带着挂断/接听动作
        if (CALL_WORD.containsMatchIn(all) && (hasEnd || hasAnswer)) return true
        return false
    }

    /** @return true 表示已经用通话胶囊接住了，调用方不要再走消息/音乐逻辑 */
    fun show(sbnKey: String, n: Notification, packageName: String): Boolean {
        val extras = n.extras ?: return false
        val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val rawText = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()).orEmpty().trim()

        val answer = n.actions.orEmpty().firstOrNull {
            ANSWER_WORD.containsMatchIn(it?.title?.toString().orEmpty())
        }
        val end = n.actions.orEmpty().firstOrNull {
            END_WORD.containsMatchIn(it?.title?.toString().orEmpty())
        }
        val isIncoming = answer != null
        val looksOngoing = !isIncoming && Regex("通话中|正在通话").containsMatchIn("$rawTitle $rawText")

        // 既不是来电也看不出在通话，就当普通通知
        if (!isIncoming && !looksOngoing) return false

        // 通话结束的残影别画
        if (Regex("已结束|已挂断|通话结束").containsMatchIn("$rawTitle $rawText")) {
            hide()
            return true
        }

        val key = "$packageName|${sbnKey}"
        if (root != null && key == callKey) {
            // 同一条通知刷新（响铃→接通）：原地更新文字与按钮，顺便把计时切到通话中
            if (!isIncoming && !ongoing) {
                ongoing = true
                startAt = SystemClock.elapsedRealtime()
                startTick()
            }
            render(rawTitle, rawText, isIncoming, answer, end)
            return true
        }

        pkg = packageName
        callKey = key
        contentIntent = n.contentIntent
        ongoing = !isIncoming
        if (ongoing) startAt = SystemClock.elapsedRealtime()
        if (root == null && !create()) return false
        render(rawTitle, rawText, isIncoming, answer, end)
        startTick()
        // 通话优先级最高：把消息胶囊先撤下来，别两个叠在顶上
        sendToService(IslandOverlayService.ACTION_HIDE_ISLAND)
        Log.d(TAG, "call capsule: $pkg incoming=$isIncoming title=$rawTitle text=$rawText")
        return true
    }

    /** 通知被撤（挂断/拒接/对方取消）→ 收起 */
    fun onRemoved(packageName: String, key: String) {
        if (root == null) return
        if (packageName != pkg) return
        if (key.isNotEmpty() && key != callKey) return
        hide()
    }

    fun hide() {
        stopTick()
        handler.removeCallbacksAndMessages(null)
        val view = root ?: return
        root = null
        // 通话胶囊也走统一的 280ms 淡出，不再直接 removeView
        CapsuleAnimator.fadeOut(view) {
            runCatching { wm.removeViewImmediate(view) }
        }.start()
        params = null
        iconView = null
        titleView = null
        subView = null
        buttonRow = null
        callKey = ""
        ongoing = false
    }

    // ---------------------------------------------------------------- 内部

    private fun create(): Boolean {
        val container = SwipeRoot(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F20A0A0C"))
                cornerRadius = dp(H_DP / 2).toFloat()
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            clipChildren = false
            clipToPadding = false
        }

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), 0, dp(9), 0)
        }

        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        inner.addView(icon, LinearLayout.LayoutParams(dp(ICON_DP), dp(ICON_DP)))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), 0, dp(6), 0)
        }
        val tvTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvSub = TextView(context).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        column.addView(tvTitle)
        column.addView(tvSub)
        inner.addView(column, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inner.addView(buttons)

        container.addView(inner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(H_DP)
        ))

        val screenW = context.resources.displayMetrics.widthPixels
        val width = min(dp(MAX_W_DP), screenW - dp(24))
        val prefs = IslandPrefs.load(context)
        val p = WindowManager.LayoutParams(
            width, dp(H_DP),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = dp(prefs.xDp)
            y = (dp(prefs.yDp) + if (DockBus.mediaExpanded) dp(68) else 0) + LiveReserve.px(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
            }
        }
        val ok = runCatching { wm.addView(container, p) }.isSuccess
        if (!ok) return false

        container.setOnClickListener {
            IslandLaunch.open(context, contentIntent, pkg, false)
            hide()
        }
        container.onUpSwipe = { hide() }

        root = container
        params = p
        iconView = icon
        titleView = tvTitle
        subView = tvSub
        buttonRow = buttons
        // 和消息/音乐同一套 380ms 展开；通话窗口是固定宽度，只做轻微缩放+淡入
        CapsuleAnimator.expandScale(
            view = container,
            content = null,
            startScaleX = 0.92f,
            startScaleY = 0.92f,
            pivotX = p.width / 2f,
            pivotY = 0f
        ).start()
        return true
    }

    private fun render(
        rawTitle: String,
        rawText: String,
        incoming: Boolean,
        answer: Notification.Action?,
        end: Notification.Action?
    ) {
        val icon = runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
        if (icon != null) {
            iconView?.setImageDrawable(icon)
            iconView?.visibility = View.VISIBLE
        } else {
            iconView?.visibility = View.GONE
        }

        titleView?.text = rawTitle.ifBlank { pkg }
        baseSub = when {
            rawText.isNotBlank() -> rawText
            incoming -> "来电"
            else -> "通话中"
        }
        subView?.text = if (ongoing) "$baseSub · 00:00" else baseSub

        val row = buttonRow ?: return
        row.removeAllViews()
        if (incoming && answer != null) addButton("✓", "#FF23C15F", answer)
        if (end != null) {
            addButton("✕", "#FFE5484D", end)
        } else if (!incoming) {
            // 没有挂断动作的通话中通知：点胶囊去通话界面，这里只留个收起钮
            addButton("✕", "#FFE5484D", null)
        }
    }

    private fun addButton(glyph: String, colorHex: String, action: Notification.Action?) {
        val row = buttonRow ?: return
        val btn = TextView(context).apply {
            text = glyph
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor(colorHex))
                cornerRadius = Float.MAX_VALUE
            }
            layoutParams = LinearLayout.LayoutParams(dp(BTN_DP), dp(BTN_DP)).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
            isClickable = true
        }
        btn.setOnClickListener {
            val pi = action?.actionIntent
            if (pi != null) {
                runCatching { pi.send(context, 0, null) }
                    .onFailure { Log.d(TAG, "action send failed: ${it.message}") }
            } else {
                IslandLaunch.open(context, contentIntent, pkg, false)
            }
            hide()
        }
        row.addView(btn)
    }

    private fun startTick() {
        stopTick()
        if (!ongoing) return
        val r = object : Runnable {
            override fun run() {
                val sub = subView ?: return
                val sec = ((SystemClock.elapsedRealtime() - startAt) / 1000).toInt()
                sub.text = "$baseSub · %02d:%02d".format(sec / 60, sec % 60)
                handler.postDelayed(this, 1000L)
            }
        }
        tickRunnable = r
        handler.postDelayed(r, 1000L)
    }

    private fun stopTick() {
        tickRunnable?.let { handler.removeCallbacks(it) }
        tickRunnable = null
    }

    private fun sendToService(action: String) {
        runCatching {
            context.startService(Intent(context, IslandOverlayService::class.java).setAction(action))
        }
    }

    /**
     * 窗口内容自带的滑动容器：纵向跟手、松手回弹，过阈值才上浮淡出。
     * 圆形按钮是子 View，靠拦截而不是 OnTouchListener 才能同时拿到按钮点击和上划。
     */
    private inner class SwipeRoot(ctx: Context) : FrameLayout(ctx) {
        var onUpSwipe: (() -> Unit)? = null
        private var downX = 0f
        private var downY = 0f
        private var startY = 0
        private var swiping = false
        private var animator: android.animation.ValueAnimator? = null

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            val p = params ?: return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startY = p.y
                    swiping = false
                    animator?.cancel()
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    val slop = ViewConfiguration.get(context).scaledTouchSlop * 0.5f
                    if (!swiping && (abs(dx) > slop || abs(dy) > slop)) {
                        swiping = abs(dy) >= abs(dx)
                    }
                    if (swiping) return true
                }
            }
            return false
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val p = params ?: return true
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (swiping) {
                        p.y = (startY + ev.rawY - downY).toInt()
                        val up = ev.rawY - downY
                        alpha = 1f - (-up / dp(VERTICAL_FADE_DP).toFloat()).coerceIn(0f, 1f) * 0.9f
                        runCatching { wm.updateViewLayout(this, p) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (swiping) {
                        swiping = false
                        val dy = ev.rawY - downY
                        if (dy <= -dp(VERTICAL_FADE_DP).toFloat() * UP_DISMISS_RATIO) {
                            onUpSwipe?.invoke()
                        } else {
                            springBack(p)
                        }
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        performClick()
                    }
                }
            }
            return true
        }

        private fun springBack(p: WindowManager.LayoutParams) {
            animator?.cancel()
            animator = CapsuleAnimator.springUp(
                view = this@SwipeRoot,
                p = p,
                fromY = p.y,
                toY = startY,
                fromAlpha = alpha,
                onFrame = { runCatching { wm.updateViewLayout(this@SwipeRoot, p) } }
            )
            animator?.start()
        }
    }
}
