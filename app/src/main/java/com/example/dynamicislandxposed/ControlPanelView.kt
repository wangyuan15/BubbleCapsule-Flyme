package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * 控制面板：点状态栏时间时从顶部滑下来。
 *
 * 参考 Flyme 控制中心（com.flyme.systemui.controlcenter.phone.MzQSPanel / QSStatusBarController）
 * 的信息组织方式，但没有去 hook 厂商面板，而是自己画一张卡：
 *   上半部分是收纳的消息（点一条 = 跳到应用并删掉这条）
 *   下半部分是状态栏相关的开关（接管状态栏 / 隐藏挖孔黑边）
 *
 * 这样即便 ROM 的控制中心结构变了，面板也不会跟着坏。
 */
class ControlPanelView(private val context: Context, private val systemWindow: Boolean = false) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var root: LinearLayout? = null
    private var fadeAnimator: android.animation.ValueAnimator? = null
    private var params: WindowManager.LayoutParams? = null
    private var messageColumn: LinearLayout? = null
    private val autoHide = Runnable { hide() }

    var onPackagesChanged: (() -> Unit)? = null

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun isShowing(): Boolean = root != null

    fun toggle() = if (isShowing()) hide() else show()

    fun show() {
        // 先把上一张直接摘掉（同步、无动画）：之前是走 hide() 的淡出，
        // 淡出还没结束时新面板已经 addView，两张窗口叠在一起，看起来就是「关闭时闪一下」
        fadeAnimator?.cancel()
        fadeAnimator = null
        root?.let { old ->
            root = null
            params = null
            runCatching { wm.removeView(old) }
        }
        val screenWidth = context.resources.displayMetrics.widthPixels
        val cardWidth = (screenWidth - dp(32)).coerceAtMost(dp(420))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F20A0A0C"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#26FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(cardWidth, LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        // 标题行
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "气泡胶囊"
            setTextColor(Color.WHITE)
            textSize = 15f
            paint.isFakeBoldText = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#99FFFFFF"))
            textSize = 15f
            setPadding(dp(12), dp(4), dp(4), dp(4))
            setOnClickListener { hide() }
        }
        header.addView(title)
        header.addView(close)
        column.addView(header)

        column.addView(sectionLabel("消息"))
        val msgs = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        messageColumn = msgs
        column.addView(msgs)
        rebuildMessages()

        column.addView(sectionLabel("状态栏控制").apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        })
        column.addView(switchRow("接管状态栏（需 LSPosed 勾 SystemUI）", IslandPrefs.KEY_SYSTEM_UI_HOST, IslandPrefs.systemUiHost(context)))
        column.addView(switchRow("隐藏摄像头挖孔黑边", IslandPrefs.KEY_HIDE_CUTOUT, IslandPrefs.hideCutout(context)))
        column.addView(switchRow("花自动贴进摄像头", IslandPrefs.KEY_FLOWER_CUTOUT, IslandPrefs.flowerInCutout(context)))


        val p = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (systemWindow) 2041 else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = topOffset()
            if (systemWindow) {
                runCatching { token = android.os.Binder() }
                runCatching {
                    WindowManager.LayoutParams::class.java.getMethod("setTrustedOverlay").invoke(this)
                }
                runCatching {
                    val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
                    field.isAccessible = true
                    field.setInt(this, field.getInt(this) or 0x01000000)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
                runCatching {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
        }

        val ok = runCatching { wm.addView(column, p) }.isSuccess
        if (!ok) return
        root = column
        params = p
        column.alpha = 1f
        // 出场统一"左入"：窗口 alpha 从 0 起、同时从左侧 16dp 滑到落点
        // （以前只有 alpha，整块卡片凭空浮出来，和胶囊那几块的入场完全不是一套）
        val gapPx = cardWidth + dp(CapsuleSwipe.ENTER_FROM_GAP_DP)
        p.alpha = 0f
        p.x = -gapPx
        runCatching { wm.updateViewLayout(column, p) }
        fadeAnimator?.cancel()
        fadeAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.ENTER_MS
            interpolator = android.view.animation.DecelerateInterpolator(1.55f)
            addUpdateListener {
                val f = (it.animatedValue as Float).coerceIn(0f, 1f)
                p.x = (-gapPx * (1f - f)).toInt()
                p.alpha = CapsuleAnimator.enterAlpha(f)
                runCatching { wm.updateViewLayout(column, p) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    p.x = 0
                    p.alpha = 1f
                    runCatching { wm.updateViewLayout(column, p) }
                }
            })
            start()
        }
        handler.removeCallbacks(autoHide)
        handler.postDelayed(autoHide, 12000L)
    }

    /** 关闭：只做淡出，位移和缩放的过渡都去掉，避免收尾那一下闪 */
    fun hide() {
        handler.removeCallbacks(autoHide)
        val view = root ?: return
        val p = params
        root = null
        params = null
        fadeAnimator?.cancel()
        if (p == null) {
            runCatching { wm.removeView(view) }
            return
        }
        // 出场统一"右出"：整窗滑到屏右外 + 先动后淡（exitAlpha），230ms。
        // 以前是 160ms 纯 alpha 淡出，和大胶囊/小胶囊的右出完全不是一套。
        val screenW = view.context.resources.displayMetrics.widthPixels
        fadeAnimator = CapsuleAnimator.bulletOut(
            view = view,
            p = p,
            fromX = p.x,
            toX = p.x + screenW,
            onFrame = { runCatching { wm.updateViewLayout(view, p) } },
            onEnd = { runCatching { wm.removeView(view) } }
        )
        fadeAnimator?.start()
    }

    fun destroy() = hide()

    // ---------------------------------------------------------------- 内部

    private fun rebuildMessages() {
        val column = messageColumn ?: return
        column.removeAllViews()
        val groups = IslandInbox.groups()
        if (groups.isEmpty()) {
            column.addView(TextView(context).apply {
                text = "暂无收纳消息"
                setTextColor(Color.parseColor("#80FFFFFF"))
                textSize = 12f
                setPadding(dp(2), dp(4), 0, dp(4))
            })
            return
        }
        for (group in groups.take(4)) {
            val message = IslandInbox.newestOf(group.pkg)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(7), dp(4), dp(7))
                isClickable = true
                setOnClickListener {
                    val target = IslandInbox.newestOf(group.pkg)
                    if (target != null) {
                        IslandLaunch.open(context, target.pending, target.pkg, target.push)
                        IslandInbox.removeMessage(target)
                        IslandInbox.persist(context)
                        // 点掉最后一条时花朵必须一起收：旧代码只刷新了列表，角标还挂着 1
                        DockBus.setBadge(IslandInbox.size)
                        rebuildMessages()
                        if (IslandInbox.size == 0) hide()
                    }
                }
            }
            val icon = ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
                scaleType = ImageView.ScaleType.CENTER_CROP
                runCatching { context.packageManager.getApplicationIcon(group.pkg) }
                    .getOrNull()?.let { setImageDrawable(it) }
            }
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), 0, dp(6), 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(context).apply {
                text = appLabel(group.pkg)
                setTextColor(Color.WHITE)
                textSize = 12.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            texts.addView(TextView(context).apply {
                text = message?.text?.takeIf { it.isNotBlank() } ?: message?.title.orEmpty()
                setTextColor(Color.parseColor("#99FFFFFF"))
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val count = TextView(context).apply {
                text = "×${group.count.coerceAtLeast(1)}"
                setTextColor(Color.parseColor("#66FFFFFF"))
                textSize = 11f
            }
            row.addView(icon)
            row.addView(texts)
            row.addView(count)
            column.addView(row)
        }
    }

    private fun switchRow(label: String, key: String, checked: Boolean): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(4))
        }
        row.addView(TextView(context).apply {
            text = label
            setTextColor(Color.parseColor("#CCFFFFFF"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val toggle = Switch(context).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value ->
                context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit().putBoolean(key, value).apply()
                IslandBridge.updatePackages(
                    context = context,
                    packages = IslandPrefs.allowedPackages(context),
                    handleOngoing = IslandPrefs.handleOngoing(context),
                    blocked = IslandPrefs.blockedPackages(context)
                )
                onPackagesChanged?.invoke()
            }
        }
        row.addView(toggle)
        return row
    }

    private fun sectionLabel(text: String) = TextView(context).apply {
        this.text = text
        setTextColor(Color.parseColor("#80FFFFFF"))
        textSize = 11f
        setPadding(dp(2), dp(10), 0, dp(2))
    }

    private fun topOffset(): Int {
        if (systemWindow) return dp(28)
        // 普通悬浮窗在状态栏之下，留出状态栏高度再从下方滑出
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val bar = if (resId > 0) runCatching { context.resources.getDimensionPixelSize(resId) }.getOrDefault(dp(32)) else dp(32)
        return bar + dp(10) + LiveReserve.px(context)
    }

    private fun appLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)
}
