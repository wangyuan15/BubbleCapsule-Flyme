package com.example.dynamicislandxposed

import android.app.PendingIntent
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * 直接注入状态栏视图树里的灵动岛（参考 rikumi/flyme-mod 的做法）。
 *
 * flyme-mod 不在 SystemUI 里抢窗口类型，而是 hook 状态栏自己的 View：
 * hook `PhoneStatusBarView`（Flyme 是 `com.flyme.systemui.statusbar...`），
 * 从已知的 Clock 子 View 往上找到状态栏根 ViewGroup，然后把自绘内容 addView 进去。
 * 这样内容就是状态栏窗口的一部分：天然压在状态栏上面、触摸也不会被状态栏吃掉。
 *
 * 这里做同样的事：把胶囊和花朵作为子 View 挂进状态栏根布局，靠 LayoutParams 定位，
 * 不再需要 WindowManager，也就没有 2038 被状态栏盖住的问题。
 */
object StatusBarIsland {

    private const val TAG = "DynamicIsland"
    private const val EXPANDED_HEIGHT_DP = 62
    private const val MAX_CAPSULE_DP = 320
    private const val DOCK_DP = 26
    private const val BAND_DP = 180

    private var parent: FrameLayout? = null

    /** 最近一次 attach 的状态栏宿主视图（LiveWindows 要在它里面找实况弹窗） */
    private var attachedHost: ViewGroup? = null

    fun statusBarRoot(): ViewGroup? = attachedHost
    private var capsule: FrameLayout? = null
    private var iconView: ImageView? = null
    private var titleView: TextView? = null
    private var textView: TextView? = null
    private var flower: FlowerView? = null
    private var flowerHit: FrameLayout? = null
    private val flowerCarrierKey = Any()

    // 状态栏窗口只有一条 30dp 的带子，胶囊（96×30dp）必然超出这条带子，
    // 画在状态栏视图里会被窗口边界裁掉 —— 这就是「预览能看见、真机没有」的原因。
    // 所以花改成自己开一扇 2024 的透明窗（和触碰板同一层），画在里面，点击也在这扇窗里接。
    private var outBox: FrameLayout? = null
    private var outFlower: FlowerView? = null
    private var outWm: WindowManager? = null
    private var overlayCleanupFail: String = ""
    private var outParams: WindowManager.LayoutParams? = null
    private var attachedFull = false
    private var background: android.graphics.drawable.Drawable? = null

    /** 花下方那截「溢出状态栏窗口」的透明触摸窗（2038，只负责把点击转回来） */
    private var touchPad: View? = null
    private var touchPadWm: WindowManager? = null
    private var touchPadParams: WindowManager.LayoutParams? = null
    private var touchPadType = 0
    fun touchPadDiag(): String = if (touchPad != null) "在($touchPadType)" else "无"

    /**
     * 挖孔那一块是独立的屏幕装饰窗（RegionInterceptingFrameLayout）的触摸区，
     * 状态栏窗口和 2038 都在它下面，点子落在挖孔里根本到不了花。
     * 这里往那扇装饰窗里塞一个透明可点 View，专门接挖孔内的点击。
     */
    private var cutoutPad: View? = null
    private var cutoutHost: ViewGroup? = null

    /**
     * RegionInterceptingFrameLayout 算触摸区时只 UNION 实现 RegionInterceptableView 的子 View，
     * 我们塞进去的普通 View 不贡献任何区域 —— 103 里那个「挖孔板」其实一直是死的。
     * 这里往装饰窗的 ViewTreeObserver 再挂一个 insets 监听：它排在宿主监听之后执行，
     * 把花的圆重新 op 进 touchableRegion，那颗透明 View 才真的收得到事件。
     */
    private var cutoutInsetsProxy: Any? = null
    private var cutoutInsetsIface: Class<*>? = null

    fun cutoutPadDiag(): String = when {
        cutoutPad != null && cutoutInsetsProxy != null -> "在(并区)"
        cutoutPad != null -> "在(无区)"
        touchPadType == 2024 -> "不需要(2024板已接管)"
        else -> "无"
    }

    /** 最近一次按到我们某个触摸层是哪一层、坐标多少（判断事件到底有没有进 SystemUI） */
    @Volatile
    private var lastTouch = "无"
    fun touchDiag(): String = lastTouch

    private val handler = Handler(Looper.getMainLooper())

    /** 游戏守护：前台是游戏时整套花/胶囊都不画 */
    @Volatile
    private var gameHidden = false

    /** 最近一次铺到花上的图标个数（诊断用：环空就是没图标可画） */
    @Volatile private var lastIconsN = 0

    /** 上一次广播出去的「是不是视频场景」 */
    private var lastVideoFlag = false

    /** dev-1032：root/Shizuku 下拉临时唤出到点隐藏的定时器 */
    private var guardPeekExpire: Runnable? = null

    /** 上一次广播抑制状态的时间：隐藏期间当心跳补发，App 半路起来也能对上口径 */
    private var lastSuppressAt = 0L
    private var gameLoop: Runnable? = null

    /** 由宿主在注入成功后拉起：每 900ms 判一次「横屏 + 前台是游戏」 */
    fun startGameGuard(ctx: Context) {
        if (gameLoop != null) return
        val r = object : Runnable {
            override fun run() {
                val hide = GameGuard.evaluate(ctx)
                val video = hide && GameGuard.isVideoScene()
                val now = android.os.SystemClock.elapsedRealtime()
                // App 进程可能在视频中途才起来（收不到那次「进入」广播），隐藏期间每 10s 补发一次；
                // 视频 ↔ 游戏切换时 hide 不变，但 App 侧要知道改用哪种口径（30% 透明 / 不弹）
                val beat = hide && now - lastSuppressAt > 10000L
                if (hide != gameHidden || (hide && video != lastVideoFlag) || beat) {
                    gameHidden = hide
                    lastVideoFlag = video
                    lastSuppressAt = now
                    if (hide) hideAll() else showFlowerIfNeeded()
                    IslandBridge.notifyGameSuppress(ctx, hide, video)
                }
                handler.postDelayed(this, 900L)
            }
        }
        gameLoop = r
        handler.postDelayed(r, 900L)
    }
    /**
     * dev-1032：root/Shizuku 可用时下拉状态栏临时显示胶囊盒 [durationMs]。
     * 只给花放行，[GameGuard.isSuppressed] 仍为真，所以自动大胶囊/视频 30% 口径不变。
     */
    fun onGuardPeek(durationMs: Long) {
        val ms = durationMs.coerceIn(500L, 15_000L)
        GameGuard.armRootPeek(ms)
        guardPeekExpire?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            guardPeekExpire = null
            showFlowerIfNeeded()
        }
        guardPeekExpire = r
        handler.postDelayed(r, ms + 40L)
        showFlowerIfNeeded()
        Log.d(TAG, "guard peek show ms=$ms badge=$badge media=$mediaLive extra=$extraRow")
    }

    private var hideRunnable: Runnable? = null
    /** 当前这条胶囊是不是位置页的预览（预览不可点，也不能一直压着花） */
    private var previewShowing = false
    private val previewHideRunnable = Runnable {
        if (previewShowing) {
            previewShowing = false
            hide()
        }
    }
    private var badge = 0
    /** 最近一次真正画上去的直径（诊断用） */
    private var lastSizePx = 0
    /** 花顶边到状态栏视图顶部的距离：三处花统一按「花顶边」算，不再按热区边算 */
    private var flowerTopPx = 0f
    /** 注入层最近一次真正生效的竖向几何：诊断用，核对 ±15dp 限位有没有落到窗上 */
    @Volatile
    private var injectDiag = "注入偏移=无"
    /** dev-1302 §19.457：注入花窗防烧屏位移 */
    private var burnBaseLeft = 0
    private var burnBaseTop = 0
    private var burnDxPx = 0
    private var burnDyPx = 0
    private var burnOrientation = -1
    private var cutoutBaseLeft = 0f
    private var cutoutBaseTop = 0f
    fun sizeDiag(): String {
        val fl = outFlower ?: flower ?: return "${lastSizePx}px 无视图"
        return "${lastSizePx}px 实宽=${fl.width} 形=${if (fl.isPill) "胶囊" else "圆"}" +
            "｜窗=${if (outBox?.visibility == View.VISIBLE) "独立" else "无"}" +
            "｜$injectDiag"
    }
    /** 播放器收进花里（badge 可能是 0）：此时这朵花也要画，花心是唱片 */
    @Volatile
    private var mediaDocked = false
    /** 真有音乐在播（不要求已收进花）：决定花上有没有唱片层 */
    private var mediaLive = false
    /** 音乐岛（App 进程）已经展开：消息胶囊要整体下移，别和它叠在同一 y */
    private var mediaExpanded = false
    private var expanded = false

    /** App 下发的配置快照：宿主进程读不到 App 的 prefs，花的位置/尺寸只能用它 */
    @Volatile
    private var config: IslandPrefs.Snapshot? = null

    fun setConfig(snapshot: IslandPrefs.Snapshot) {
        config = snapshot
        CapsuleSwipe.animationsEnabled = snapshot.animationsEnabled
        // dev-939：配置变化时重挂注入小胶囊材质，保持大小胶囊配色/样式同步
        capsule?.let { pill ->
            applyPillMaterial(pill)
            GlassStyle.applyTextContrast(pill)
        }
        showFlowerIfNeeded()
    }

    var onCapsuleTap: (() -> Unit)? = null
    var onFlowerTap: (() -> Unit)? = null
    var onDismissed: (() -> Unit)? = null

    val isReady: Boolean get() = parent != null

    /** 是不是挂到了整屏的状态栏窗口容器（这样就不必再挂到状态栏窄带里） */
    fun attachedIsFullWindow(): Boolean = attachedFull

    /** 是不是已经挂在这个状态栏视图上（同一窗口不重复挂；旋转换了新视图才重挂） */
    fun isAttachedTo(statusBarView: ViewGroup): Boolean {
        val container = parent ?: return false
        // 同一个窗口里的 StatusBarWindowView / PhoneStatusBarView 会各触发一次 hook，
        // 按实例比会来回摘挂；按 rootView 比，同一扇窗只挂一次。
        return container.parent === statusBarView || container.rootView === statusBarView.rootView
    }

    private fun applyPillMaterial(pill: FrameLayout) {
        val ctx = pill.context ?: return
        GlassStyle.markSmallCapsule(pill)
        pill.background = GlassStyle.windowPill(
            pill,
            dp(ctx, EXPANDED_HEIGHT_DP) / 2f,
            blurBacked = false,
            trackSnapshot = true,
            useStrip = true,
            small = true
        )
        background = pill.background
    }

    fun attach(statusBarView: ViewGroup): Boolean {
        // 只挂状态栏自己的窗口。不要往上爬：再上一层在 Flyme 上是 ScreenDecorations 的
        // RegionInterceptingFrameLayout，它的窗口触摸区只算「摄像头挖孔」那一小块，
        // 花画进去看着没问题，点上去的事件全被那块装饰窗吃掉 —— 这就是 v1.15.101 点不动的根因。
        val host = statusBarView
        attachedHost = host
        if (parent != null && parent?.parent === host) return true
        // 旋转屏幕时 Flyme 会重建状态栏视图：旧容器还挂在旧视图上，再 attach 一次就是两朵花
        // （横屏截图里「状态栏一朵、屏幕中间一朵」就是这么来的）。这里先把旧的摘掉。
        parent?.let { old ->
            runCatching { (old.parent as? ViewGroup)?.removeView(old) }
            Log.d(TAG, "statusbar island: detach stale container")
        }
        parent = null
        capsule = null
        flower = null
        flowerHit = null
        removeTouchPad()
        removeCutoutPad()
        val ctx = host.context ?: return false

        // 让子 View 可以溢出状态栏那条窄带，否则 62dp 的胶囊会被裁成 34dp
        openClip(host)

        // 高度只取顶部一带（180dp），既覆盖状态栏又让花朵/胶囊下面一圈也能点到，
        // 又不至于整块盖住下拉通知栏的手势
        val container = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(ctx, BAND_DP),
                Gravity.TOP or Gravity.START
            )
            clipChildren = false
            clipToPadding = false
            isClickable = false
        }

        val pill = FrameLayout(ctx).apply {
            visibility = View.GONE
            // dev-939（§19.90）：状态栏注入小胶囊也走统一的小胶囊材质（GlassPillDrawable /
            // StylePlateDrawable），不再是一块手写的 GradientDrawable 纯色；小胶囊 +8% 明度提亮。
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, 240), dp(ctx, EXPANDED_HEIGHT_DP), Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            applyPillMaterial(this)
        }

        val icon = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 32), dp(ctx, 32), Gravity.START or Gravity.CENTER_VERTICAL)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val textColumn = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL
            ).apply {
                marginStart = dp(ctx, 52)
                marginEnd = dp(ctx, 16)
            }
        }
        val tvTitle = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            paint.isFakeBoldText = true
        }
        val tvText = TextView(ctx).apply {
            setTextColor(Color.parseColor("#CCFFFFFF"))
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        textColumn.addView(tvTitle)
        textColumn.addView(tvText)

        // 花朵的点击热区比花瓣本身大一圈：按下圆点外 12dp 也算点到
        val flowerBox = FrameLayout(ctx).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, DOCK_DP + 44), dp(ctx, DOCK_DP + 44),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            clipChildren = false
            isClickable = true
        }
        val fl = FlowerView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, DOCK_DP), dp(ctx, DOCK_DP), Gravity.CENTER
            )
        }
        flowerBox.addView(fl)

        pill.addView(icon)
        pill.addView(textColumn)
        GlassStyle.applyTextContrast(pill)
        container.addView(pill)
        container.addView(flowerBox)

        pill.setOnClickListener {
            Log.d(TAG, "statusbar capsule tapped")
            onCapsuleTap?.invoke()
        }
        flowerBox.setOnClickListener {
            Log.d(TAG, "statusbar flower tapped, badge=$badge")
            onFlowerTap?.invoke()
        }
        flowerBox.setOnTouchListener { _, event ->
            noteTouch("注入花", event)
            false
        }
        attachSwipe(pill, container)

        val ok = runCatching { host.addView(container) }.onFailure {
            Log.d(TAG, "statusbar inject failed: ${it.message}")
        }.isSuccess
        if (!ok) return false

        parent = container
        capsule = pill
        this.iconView = icon
        titleView = tvTitle
        textView = tvText
        flower = fl
        flowerHit = flowerBox
        attachedFull = host.height >= dp(ctx, 120)
        Log.d(TAG, "statusbar island injected into ${host.javaClass.name} h=${host.height} full=$attachedFull")
        attachCutoutPad(statusBarView, ctx)
        return true
    }

    fun show(
        ctx: Context,
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        preview: Boolean,
        snapshot: IslandPrefs.Snapshot
    ): Boolean {
        val pill = capsule ?: return false
        // 横屏游戏里一律不显示，连预览也不放
        if (gameHidden || GameGuard.isSuppressed()) return false
        // 位置页预览不能把正在显示的真实消息顶掉：预览只是调位置用的，
        // 真消息在时保持真消息，避免一进位置页消息就消失。
        if (preview && expanded && !previewShowing) {
            return true
        }
        // 位置页拖滑杆会连续发预览：第一条做入场动画，后续只更新位置/文字，
        // 否则每次 show 都把 alpha 从 0 拉起，肉眼看到的就是胶囊闪个不停。
        val repeatPreview = preview && previewShowing
        hideRunnable?.let { handler.removeCallbacks(it) }
        pill.animate().cancel()
        pill.visibility = View.VISIBLE
        pill.translationX = 0f
        if (!repeatPreview) {
            // 入场统一"左入"：不再用 0.86 缩放顶替（缩放是形态变化，方向感全无）
            pill.alpha = 0f
            pill.translationX = -(capsuleWidth(ctx, snapshot) + dp(ctx, CapsuleSwipe.ENTER_FROM_GAP_DP)).toFloat()
            pill.scaleX = 1f
            pill.scaleY = 1f
        } else {
            pill.alpha = 1f
            pill.scaleX = 1f
            pill.scaleY = 1f
        }
        // 预览只是给人看位置，不能把花/状态栏的触摸吃掉
        pill.isClickable = !preview
        pill.isFocusable = false
        pill.setOnTouchListener { _, _ -> false }

        runCatching { ctx.packageManager.getApplicationIcon(pkg) }
            .getOrNull()?.let { iconView?.setImageDrawable(it); iconView?.visibility = View.VISIBLE }
            ?: run { iconView?.visibility = View.GONE }

        titleView?.text = title.ifBlank { pkg }
        textView?.text = text
        textView?.visibility = if (text.isBlank()) View.GONE else View.VISIBLE

        val width = capsuleWidth(ctx, snapshot)
        pill.layoutParams = FrameLayout.LayoutParams(
            width, dp(ctx, EXPANDED_HEIGHT_DP), Gravity.TOP or Gravity.CENTER_HORIZONTAL
        ).apply {
            // 花常驻：胶囊从花底 + 8dp 开始，不再从 0 盖住花
            val flowerBottom = if (lastSizePx > 0) flowerTopPx + lastSizePx else (flowerHit?.translationY ?: 0f) + dp(ctx, snapshot.dockDp)
            val mediaGap = if (mediaExpanded) dp(ctx, 68) else 0
            topMargin = (flowerBottom + dp(ctx, 8) + mediaGap).toInt()
        }
        pill.requestLayout()

        if (CapsuleAnimator.ENABLED && !repeatPreview) {
            // 与大胶囊/小胶囊同一套：自身宽度 + 16dp 起跑、320ms、同一条 alpha 曲线
            val gapPx = (capsuleWidth(ctx, snapshot) + dp(ctx, CapsuleSwipe.ENTER_FROM_GAP_DP)).toFloat()
            (pill.tag as? android.animation.ValueAnimator)?.cancel()
            val anim = CapsuleAnimator.viewIn(pill, -gapPx, 0f)
            pill.tag = anim
            anim.start()
        } else {
            pill.alpha = 1f
            pill.translationX = 0f
            pill.scaleX = 1f
            pill.scaleY = 1f
        }
        // 花常驻：胶囊只往下排，不再把花 GONE 掉。
        // 让花保持在最上层（同一容器里后加的 View 天然在上）。
        flowerHit?.bringToFront()
        showFlowerIfNeeded()
        expanded = true

        previewShowing = preview
        if (!preview) {
            handler.removeCallbacks(previewHideRunnable)
            // 注入兜底也接共享计时：主消息胶囊和它在同一个 SystemUI 进程，
            // 同时把 SHOW 广播给 App，让音乐岛用同一个 deadline。
            // 时长取设置里的「消息停留」，不能写死 3 秒，否则会把整组拖早收。
            val holdMs = IslandPrefs.load(ctx).messageDwellMs
            CapsuleCountdown.showMessage(this, { collapseToFlower() }, holdMs)
            IslandBridge.capsuleTimer(
                ctx,
                IslandBridge.CAPSULE_EVENT_SHOW,
                holdMs,
                false,
                CapsuleCountdown.deadlineFor(holdMs)
            )
        } else {
            // 预览也有兜底：位置页被系统杀掉时，10 秒后自己收，不能永久占着顶部。
            handler.removeCallbacks(previewHideRunnable)
            handler.postDelayed(previewHideRunnable, 10_000L)
        }
        RowWindowRegistry.register(
            this, "状态栏注入", "capsule",
            role = "BIG_PANEL", kind = "STATUSBAR_INJECTION"
        ) { hide() }
        // 以前这里直接发 CarrierFrame(0,0,pill.width,pill.height)：pill 还没布局时是 0x0，
        // 有尺寸时 y 也永远是 0。宿主小面板拿它当「大胶囊底边」，只能贴到状态栏顶上。
        // 等这一帧落完，按状态栏视图树里的真实屏幕坐标再发。
        pill.post {
            publishCarrier(true)
            // 注入态没有 IslandView 的 show 路径，不会自动 syncHostPanelGeometry；
            // 真实 carrier 落表后补一次，宿主小面板才能按注入胶囊的底边跟位。
            runCatching { IslandSystemUiHost.syncHostPanelGeometry() }
        }
        return true
    }

    /** 把注入胶囊的真实屏幕矩形同步给两侧；预览/已收起一律发 visible=false。 */
    private fun publishCarrier(visible: Boolean) {
        val pill = capsule ?: return
        val ctx = pill.context ?: return
        if (!visible || !expanded || previewShowing || !pill.isAttachedToWindow) {
            CarrierState.publish(
                ctx, "HOST", "BIG_PANEL", "STATUSBAR_INJECTION",
                "状态栏注入", "capsule", CarrierFrame(0, 0, 0, 0), false
            )
            return
        }
        val loc = IntArray(2)
        runCatching { pill.getLocationOnScreen(loc) }
        val w = pill.width.takeIf { it > 0 } ?: (pill.layoutParams?.width ?: 0)
        val h = pill.height.takeIf { it > 0 } ?: dp(ctx, EXPANDED_HEIGHT_DP)
        if (w <= 0 || h <= 0 || loc[0] == 0 && loc[1] == 0) {
            CarrierState.publish(
                ctx, "HOST", "BIG_PANEL", "STATUSBAR_INJECTION",
                "状态栏注入", "capsule", CarrierFrame(0, 0, 0, 0), false
            )
            return
        }
        CarrierState.publish(
            ctx, "HOST", "BIG_PANEL", "STATUSBAR_INJECTION",
            "状态栏注入", "capsule", CarrierFrame(loc[0], loc[1], w, h), true
        )
    }

    /**
     * 窗口态接管后把注入层彻底关掉。
     * 之前只在 hide() 里 hideAll() 一次，注入层自己的收起定时器随后又会把花摆出来，
     * 于是「窗口一朵 + 注入一朵」又回来了。
     */
    @Volatile
    var disabled: Boolean = false

    /** 注入层那朵花现在是不是画着（诊断用：确认双花到底哪一朵是注入层） */
    val flowerVisible: Boolean
        get() = outBox?.visibility == View.VISIBLE || flowerHit?.visibility == View.VISIBLE

    /** 诊断：花现在是什么样式、音乐在不在 */
    fun styleDiag(): String {
        val style = when {
            badge > 0 && mediaLive -> "混合"
            badge > 0 -> "消息"
            mediaLive -> "唱片"
            else -> "无"
        }
        return "花=$style｜音乐=${if (mediaLive) "在播" else "没有"}"
    }

    fun setMediaDocked(docked: Boolean) {
        mediaDocked = docked
        showFlowerIfNeeded()
    }

    /** App 的音乐岛展开/收起：把已经画出来的消息胶囊跟着挪 68dp */
    fun setMediaExpanded(expandedNow: Boolean) {
        if (mediaExpanded == expandedNow) return
        mediaExpanded = expandedNow
        val pill = capsule ?: return
        val lp = pill.layoutParams as? FrameLayout.LayoutParams ?: return
        val ctx = pill.context ?: return
        val flowerBottom = if (lastSizePx > 0) flowerTopPx + lastSizePx else (flowerHit?.translationY ?: 0f) + dp(ctx, config?.dockDp ?: IslandPrefs.DEFAULT_DOCK_DP)
        lp.topMargin = (flowerBottom + dp(ctx, 8) + if (expandedNow) dp(ctx, 68) else 0).toInt()
        pill.layoutParams = lp
        pill.requestLayout()
        pill.post { publishCarrier(true) }
    }

    /** 封面从 App 进程补过来了：花是常驻视图，不主动重绘的话画面还停在旧的占位色块 */
    fun refreshArt() {
        outFlower?.invalidate()
        flower?.invalidate()
    }

    /** 只有下载 / VPN 行：badge=0、没在播，也要把应用盘露出来 */
    @Volatile
    private var extraRow = false

    fun setExtraRow(present: Boolean) {
        if (extraRow == present) return
        extraRow = present
        if (present) {
            // 清 badge 时会把图标环清空，这里补回来
            flower?.setAppIcons(IslandSystemUiHost.iconDrawables(flower?.context ?: return))
        }
        showFlowerIfNeeded()
    }

    /** 诊断：注入花现在到底画没画、画在哪、几个图标 —— 真正的花是独立悬浮窗 */
    fun diagText(): String {
        // 宿主进程里的快照状态：透镜折射要它，App 那边看不到宿主的对象，只能这里带回去
        val snap = if (GlassSnapshot.ready()) "就绪" else "待抓"
        val box = outBox
        val p = outParams
        val why = when {
            (gameHidden || GameGuard.isSuppressed()) && !GameGuard.rootPeekActive() -> "游戏助手压制"
            GameGuard.rootPeekActive() -> "root下拉临时唤出"
            box == null -> "没建独立窗"
            p == null -> "没有窗参"
            box.visibility != android.view.View.VISIBLE -> "窗被隐藏"
            p.width <= 0 || p.height <= 0 -> "窗尺寸为0"
            badge <= 0 && !mediaLive && !extraRow -> "角标0且无音乐且无单行"
            else -> "应在屏"
        }
        val pos = if (box != null && p != null) "${p.x},${p.y} ${p.width}x${p.height}" else "-"
        val cleanFail = if (overlayCleanupFail.isBlank()) "" else " 收窗失败=$overlayCleanupFail"
        return "快照=$snap ready=$isReady 独立窗=${when {
            box == null -> "没建"
            box.visibility == android.view.View.VISIBLE -> "在"
            else -> "隐藏"
        }} 位=$pos 图标=${lastIconsN}个 角标=$badge 在播=$mediaLive 单行=$extraRow " +
            "样式=${when {
                badge > 0 && mediaLive -> "混合"
                badge > 0 -> "消息"
                mediaLive -> "唱片"
                else -> "无"
            }} 因=$why$cleanFail " +
            // 这一段说的是**本进程**（状态栏注入所在的进程）自己的玻璃绘制情况。
            // 注入行就是在这里画的，跟宿主 App 那份计数是两套，不能混着看。
            "本进程 行绘=${GlassPillDrawable.rowDrawCount}" +
            " 窗绘=${GlassPillDrawable.winDrawCount}" +
            "(${"%.0f".format(GlassPillDrawable.winLastW)}x${"%.0f".format(GlassPillDrawable.winLastH)})" +
            " 板绘=${GlassPillDrawable.plateDrawCount}" +
            " 总绘=${GlassPillDrawable.anyDrawCount}" +
            "(${"%.0f".format(GlassPillDrawable.anyLastW)}x${"%.0f".format(GlassPillDrawable.anyLastH)}" +
            ":${GlassPillDrawable.anyLastTag})" +
            " 无图=${GlassPillDrawable.anySnapMissing}" +
            " 近=" + synchronized(GlassPillDrawable.recent) {
                GlassPillDrawable.recent.joinToString("<")
            } + " off=" + GlassPillDrawable.anyLastTag + ":" +
                "%.0f".format(GlassPillDrawable.anyLastW) + "x" +
                "%.0f".format(GlassPillDrawable.anyLastH) +
            " 缺图=${GlassPillDrawable.rowSnapMissing} " +
            "参=${GlassGpu.lastUniforms.ifBlank { "-" }} " +
            (ctxFallback()?.let { "方=${GlassStyle.capsuleSquare(it)} " + FlowerBurnIn.diagText(it) } ?: "")
    }

    private fun ctxFallback(): Context? = outBox?.context ?: flowerHit?.context ?: capsule?.context

    fun setMediaLive(live: Boolean) {
        val changed = mediaLive != live
        mediaLive = live
        if (changed) FlowerBurnIn.notifyActivity()
        showFlowerIfNeeded()
    }

    fun setBadge(count: Int) {
        val nextBadge = count.coerceIn(0, 99)
        if (nextBadge != badge) FlowerBurnIn.notifyActivity()
        badge = nextBadge
        if (!disabled) {
            // dev-1343 §19.514：真正在屏的注入花是 outFlower（独立 2024 窗），
            // 以前 setBadge 只清 flower 的图标，outFlower 挂着上一轮图标清不掉。
            flower?.setBadge(badge)
            outFlower?.setBadge(badge)
            if (badge == 0 && !extraRow) {
                flower?.setAppIcons(emptyList())
                outFlower?.setAppIcons(emptyList())
            }
        }
        // dev-1300：以前 disabled 直接 return，独立花窗不会被收；必须照样走一遍收花判定。
        showFlowerIfNeeded()
    }

    /** 收起：有消息进花朵，没有就整体隐藏 */
    fun collapseToFlower(alreadyFaded: Boolean = false) {
        CapsuleCountdown.hideMessage(this)
        val wasExpanded = expanded
        val wasPreview = previewShowing
        previewShowing = false
        handler.removeCallbacks(previewHideRunnable)
        val pill = capsule ?: return
        if (!expanded) return
        expanded = false
        // 收成花后它不再是「在屏的大胶囊」，登记表必须立刻清掉；
        // 否则宿主路由还会把 STATUSBAR_INJECTION 当成活承载。
        RowWindowRegistry.unregister(this)
        // 整组 5s 到点收成花：大胶囊不在屏了，App 小面板也要按同一条生命周期收。
        if (wasExpanded && !wasPreview) {
            IslandSystemUiHost.notifyBigClosed(pill.context, "状态栏注入到点收花")
        }
        publishCarrier(false)
        // 和主消息胶囊/音乐岛一样：回缩只淡出，不缩圆
        // 上滑那条已经把它上浮淡到 0，或者它本来就不在：直接收，不要再"从 1 亮一下再滑走"
        if (alreadyFaded || pill.alpha <= 0.02f) {
            pill.visibility = View.GONE
            pill.translationX = 0f
            pill.translationY = 0f
            pill.alpha = 0f
            showFlowerIfNeeded()
            return
        }
        if (!CapsuleAnimator.ENABLED) {
            pill.alpha = 0f
            pill.visibility = View.GONE
            showFlowerIfNeeded()
            return
        }
        // 出场统一"右出"：和大胶囊/小胶囊同一条（先位移、后淡，exitAlpha 前 30% 不淡）。
        // 以前这里是纯 alpha 淡出 230ms，别的胶囊都往右滑，只有注入这颗原地消失。
        val screenW = pill.context.resources.displayMetrics.widthPixels.toFloat()
        val fromX = pill.translationX
        val anim = CapsuleAnimator.viewOut(pill, fromX, screenW + fromX) {
            pill.visibility = View.GONE
            pill.translationX = 0f
            showFlowerIfNeeded()
        }
        (pill.tag as? android.animation.ValueAnimator)?.cancel()
        pill.tag = anim
        anim.start()
    }

    /**
     * 大胶囊在屏时，胶囊盒**照样显示**，不藏视图、不停转。
     *
     * 口径（2026-12-09 统一）：除了「没有信息且没在播」，胶囊盒一直显示——
     * 应用盒（图标环+角标）、唱片盒（单独唱片盘）、音乐盒（封面+音柱+唱片盘）都算。
     * 大胶囊只是叠在它上面（窗口层序天然在上面），胶囊盒在底下继续转、继续挂角标；
     * 胶囊挪开/收起时不用重建、不会闪。
     *
     * 以前这里把 flowerHit / outBox / touchPad / cutoutPad 全 GONE、还 stopSpin，
     * 结果「胶囊在屏」这段时间胶囊盒是真的没了（不是被盖住），收起还要等看门狗补一拍。
     */
    private var hostBigCovered = false

    fun setHostBigCovered(covered: Boolean) {
        if (hostBigCovered == covered) return
        hostBigCovered = covered
        // 只记状态，不动视图：胶囊盒一直显示
        showFlowerIfNeeded()
        IslandTapDiag.recordEvent(
            flowerHit?.context ?: return, "FLOWER", "花", "StatusBarIsland",
            if (covered) "大胶囊在屏，胶囊盒照常显示（不藏视图）" else "大胶囊收走，胶囊盒原样"
        )
    }

    /** badge 有值就把花朵摆出来，位置跟着「位置调整」里的花朵偏移走，允许负值挪到状态栏上面 */
    private fun logFlowerDecision(reason: String) {
        val peek = GameGuard.rootPeekActive()
        FlowerLoopDiag.event(
            "Injected", "显隐",
            "$reason b=$badge l=$mediaLive d=$mediaDocked x=$extraRow game=$gameHidden guard=${GameGuard.isSuppressed()} peek=$peek",
            dedupeMs = 500L,
            dedupeKey = "dec:$reason:$badge:$mediaLive:$mediaDocked:$extraRow:$gameHidden:${GameGuard.isSuppressed()}:$peek"
        )
    }

    private fun showFlowerIfNeeded() {
        val box = flowerHit
        if (box == null) {
            // dev-1300：状态栏根视图已被摘（flowerHit=null）时以前直接 return，
            // 已经建出来的独立花窗没人收，会一直留在屏幕上；这里补上收花清理。
            if (disabled ||
                ((gameHidden || GameGuard.isSuppressed()) && !GameGuard.rootPeekActive()) ||
                (badge <= 0 && !mediaLive && !extraRow)
            ) {
                logFlowerDecision(if (disabled) "无引用且禁用" else "无引用清理")
                removeOverlayFlower()
                removeTouchPad()
                removeCutoutPad()
            }
            return
        }
        // 大胶囊在屏也不藏（2026-12-09 统一口径）：原来这里 hostBigCovered 就整组 GONE
        if ((gameHidden || GameGuard.isSuppressed()) && !GameGuard.rootPeekActive()) {
            logFlowerDecision("守护隐藏")
            box.visibility = View.GONE
            flower?.stopSpin()
            removeOverlayFlower()
            removeTouchPad()
            removeCutoutPad()
            return
        }
        if (disabled) {
            logFlowerDecision("开关禁用")
            box.visibility = View.GONE
            flower?.stopSpin()
            removeOverlayFlower()
            removeTouchPad()
            removeCutoutPad()
            return
        }
        // 注入层是唯一画花的人（宿主那扇 2038 窗口在状态栏下面，画花也点不到）：
        // badge>0 是消息花，badge=0 且播放器收着是唱片花，两者都没有才隐藏。
        if (badge <= 0 && !mediaLive && !extraRow) {
            logFlowerDecision("空态撤花")
            box.visibility = View.GONE
            flower?.stopSpin()
            removeOverlayFlower()
            removeTouchPad()
            removeCutoutPad()
            return
        }
        val ctx = box.context
        val snapshot = config ?: runCatching { IslandPrefs.load(ctx) }.getOrDefault(
            IslandPrefs.Snapshot(
                IslandPrefs.DEFAULT_Y_DP, IslandPrefs.DEFAULT_X_DP, IslandPrefs.DEFAULT_WIDTH_PERCENT
            )
        )
        // 几何统一走 FlowerSlot：热区至少 48dp、窗口＝热区、花在窗口居中，
        // 贴孔时花心严格对孔心。App 本地窗、App 岛窗、这里、位置页预览四处同一套。
        val pill = mediaLive
        val sizePx = FlowerSlot.sizePx(ctx, snapshot)
        lastSizePx = sizePx
        val touchPx = FlowerSlot.touchPx(ctx, snapshot)
        val flowerW = FlowerSlot.visualWidthPx(ctx, snapshot, pill)
        val g = FlowerSlot.box(ctx, snapshot, pill, injected = true)
        val boxW = g.w
        box.layoutParams = FrameLayout.LayoutParams(boxW, touchPx, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        flower?.layoutParams = FrameLayout.LayoutParams(flowerW, sizePx, Gravity.CENTER)
        // 透明盘：图标直接浮在状态栏上
        box.background = null
        flower?.background = null
        // 状态栏视图只留作定位参照，真正画花的是下面那扇独立窗
        box.visibility = View.GONE
        flower?.stopSpin()
        // 图标环只认 App 随广播带下来的图标本体：两个盘逐个像素同源；
        // 老广播没带图时再退回按包名自查（FlowerIcons 里补默认图标，不会少位）
        val icons = IslandSystemUiHost.iconDrawables(ctx)
        val inset = (touchPx - sizePx) / 2f
        val screenW = ctx.resources.displayMetrics.widthPixels
        box.translationX = g.xOffset(screenW).toFloat()
        box.translationY = g.top.toFloat()
        val bandH = FlowerSlot.bandPx(ctx)
        injectDiag = "注入偏移=${FlowerSlot.labelDp(snapshot.dockYDp.coerceIn(-FlowerSlot.OFFSET_Y_DP.toFloat(), FlowerSlot.OFFSET_Y_DP.toFloat()))}" +
            "(限±${FlowerSlot.OFFSET_Y_DP}) 带高=${bandH}px 热区顶=${g.top}px" +
            " 花心y=${g.top + touchPx / 2}px 直径=${sizePx}px 宽=${flowerW}px"
        flowerTopPx = g.top + inset
        removeTouchPad()
        syncOverlayFlower(ctx, boxW, touchPx, g.left, g.top, flowerW, sizePx, icons)
        // 挖孔那一块归屏幕装饰窗管：把同样大小的一块透明可点 View 放到它最上层，
        // 不然点在盘面上（挖孔里）会被装饰窗吃掉。
        syncCutoutPad(touchPx, g.left, g.top)
        logFlowerDecision(if (mediaLive) "唱片展示" else if (badge > 0) "消息展示" else "单行展示")
    }

    /** 只收胶囊，花朵（未读角标）保留 —— 通知被别的逻辑 hide 一下不会把花闪没 */
    fun hide() {
        val wasExpanded = expanded
        val wasPreview = previewShowing
        RowWindowRegistry.unregister(this)
        publishCarrier(false)
        CapsuleCountdown.hideMessage(this)
        previewShowing = false
        handler.removeCallbacks(previewHideRunnable)
        hideRunnable?.let { handler.removeCallbacks(it) }
        hideRunnable = null
        expanded = false
        if (wasExpanded && !wasPreview) {
            (parent?.context ?: capsule?.context)?.let { c ->
                IslandSystemUiHost.notifyBigClosed(c, "状态栏注入收起")
            }
        }
        capsule?.visibility = View.GONE
        capsule?.isClickable = true
        capsule?.translationX = 0f
        showFlowerIfNeeded()
    }

    /** 位置页退出时只收预览，绝不动正在显示的真实消息胶囊 */
    fun hidePreview() {
        if (!previewShowing) return
        hide()
    }

    /** 彻底收掉：消息清空、用户划走时用 */
    fun hideAll() {
        FlowerLoopDiag.event(
            "Injected", "hideAll",
            "b=$badge l=$mediaLive x=$extraRow expanded=$expanded",
            dedupeMs = 300L
        )
        hide()
        badge = 0
        flower?.stopSpin()
        flowerHit?.visibility = View.GONE
        removeOverlayFlower()
        removeTouchPad()
        removeCutoutPad()
    }

    fun destroy() {
        hide()
        removeOverlayFlower()
        removeTouchPad()
        removeCutoutPad()
        parent?.let { p -> runCatching { (p.parent as? ViewGroup)?.removeView(p) } }
        parent = null
        capsule = null
        flower = null
        flowerHit = null
        iconView = null
        titleView = null
        textView = null
        background = null
    }

    // ---------------------------------------------------------------- 手势

    private fun attachSwipe(view: View, root: FrameLayout) {
        val slop = android.view.ViewConfiguration.get(view.context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var swiping = false
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    swiping = false
                    CapsuleCountdown.touchDown()
                    IslandBridge.capsuleTimer(
                        v.context,
                        IslandBridge.CAPSULE_EVENT_DOWN,
                        IslandPrefs.load(v.context).mediaCollapseMs,
                        false
                    )
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!swiping && abs(dx) > slop && abs(dx) > abs(dy) * 1.2f) swiping = true
                    if (swiping) {
                        // 和本地窗里的四种胶囊同一口径：跟手 1:1，透明度 160dp 参照最多淡一半
                        v.translationX = dx
                        v.alpha = 1f -
                            (abs(dx) / dp(v.context, CapsuleSwipe.H_FOLLOW_FADE_DP)).coerceIn(0f, 1f) * 0.5f
                    } else if (dy < 0f && abs(dy) > abs(dx) * 1.2f) {
                        // 纵向跟手：和 App 侧同一条（上浮 1:1、110dp 参照最多淡到 0.1）
                        v.translationY = dy
                        v.alpha = CapsuleSwipe.upAlpha(v.context.resources.displayMetrics.density, dy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val d = IslandPrefs.load(v.context).mediaCollapseMs
                    CapsuleCountdown.touchUp(d)
                    IslandBridge.capsuleTimer(
                        v.context,
                        IslandBridge.CAPSULE_EVENT_UP,
                        d,
                        false,
                        CapsuleCountdown.deadlineFor(d)
                    )
                    if (swiping) {
                        swiping = false
                        val dx = event.rawX - downX
                        // 临界点统一 96dp：过 → 从当前位置和当前颜色继续飞出（230ms），没过 → 220ms 回弹
                        if (abs(dx) > dp(v.context, CapsuleSwipe.H_DISMISS_DP)) {
                            CapsuleAnimator.rowSwipeOut(
                                v,
                                if (dx < 0) -v.context.resources.displayMetrics.widthPixels.toFloat()
                                else v.context.resources.displayMetrics.widthPixels.toFloat()
                            ) {
                                hide()
                                onDismissed?.invoke()
                            }.start()
                        } else {
                            CapsuleAnimator.rowSwipeBack(v).start()
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        val dy = event.rawY - downY
                        val density = view.context.resources.displayMetrics.density
                        // 门槛和 App 侧统一：110dp × 0.4 ≈ 44dp。以前这里写死 12dp，
                        // 注入胶囊轻轻一碰就收，和自绘胶囊手感完全不同。
                        if (dy <= -CapsuleSwipe.upDismissPx(density)) {
                            if (v.translationY != 0f || v.alpha < 0.99f) {
                                // 跟手过：从当前位置继续上浮淡出，再收（别先弹回再滑）
                                CapsuleAnimator.fadeUpRow(
                                    v, dp(view.context, 28).toFloat(), fromAlpha = v.alpha
                                ) { v.translationY = 0f; collapseToFlower(alreadyFaded = true) }.start()
                            } else {
                                collapseToFlower()
                            }
                        } else if (v.translationY != 0f || v.alpha < 0.99f) {
                            // 没过门槛：纵向回弹（220ms，同 rowSwipeBack 的口径）
                            v.animate().translationY(0f).alpha(1f)
                                .setDuration(CapsuleSwipe.SPRING_BACK_MS).start()
                        } else {
                            v.performClick()
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ---------------------------------------------------------------- 小工具

    private fun noteTouch(from: String, event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            lastTouch = "$from@${event.rawX.toInt()},${event.rawY.toInt()}"
        }
    }

    /** 从状态栏视图往上找屏幕装饰窗的根（RegionInterceptingFrameLayout） */
    private fun findDecorationHost(v: ViewGroup): ViewGroup? {
        var p: ViewParent? = v.parent
        var depth = 0
        while (p is ViewGroup && depth < 4) {
            if (p.javaClass.name.contains("RegionInterceptingFrameLayout")) return p
            p = p.parent
            depth++
        }
        return null
    }

    private fun attachCutoutPad(statusBarView: ViewGroup, ctx: Context) {
        if (cutoutPad != null) return
        val host = findDecorationHost(statusBarView) ?: run {
            Log.d(TAG, "cutout pad: decoration host not found")
            return
        }
        val pad = View(ctx).apply {
            isClickable = true
            // 压在挖孔装饰 View 上面：它默认只是个 View，谁后加谁在上面
            elevation = 1f
            setOnTouchListener { _, event ->
                noteTouch("挖孔板", event)
                false
            }
            setOnClickListener {
                Log.d(TAG, "cutout pad tapped, badge=$badge")
                onFlowerTap?.invoke()
            }
        }
        val ok = runCatching {
            host.addView(pad, ViewGroup.LayoutParams(dp(ctx, 48), dp(ctx, 48)))
        }.isSuccess
        if (!ok) {
            Log.d(TAG, "cutout pad add failed")
            return
        }
        cutoutPad = pad
        cutoutHost = host
        installCutoutRegionUnion(host)
        host.post {
            runCatching {
                pad.bringToFront()
                pad.requestLayout()
                host.requestLayout()
            }
        }
        Log.d(TAG, "cutout pad added to ${host.javaClass.name} h=${host.height}")
    }

    private fun installCutoutRegionUnion(host: ViewGroup) {
        if (cutoutInsetsProxy != null) return
        runCatching {
            val iface = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
            val holder = arrayOfNulls<Any>(1)
            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                iface.classLoader, arrayOf(iface)
            ) { _, method, args ->
                when (method.name) {
                    "onComputeInternalInsets" -> {
                        if (args != null && args.size == 1) {
                            val info = args[0]
                            val pad = cutoutPad
                            if (pad != null && pad.parent != null && pad.isShown && pad.width > 0) {
                                val region = info.javaClass.getField("touchableRegion").get(info) as? Region
                                if (region != null) {
                                    val loc = IntArray(2)
                                    pad.getLocationInWindow(loc)
                                    val r = maxOf(pad.width, pad.height) / 2
                                    val cx = loc[0] + pad.width / 2
                                    val cy = loc[1] + pad.height / 2
                                    val path = Path().apply {
                                        addCircle(cx.toFloat(), cy.toFloat(), r.toFloat(), Path.Direction.CW)
                                    }
                                    val circle = Region().apply {
                                        setPath(path, Region(cx - r, cy - r, cx + r, cy + r))
                                    }
                                    region.op(circle, Region.Op.UNION)
                                }
                            }
                        }
                        null
                    }
                    "equals" -> holder[0] != null && args?.getOrNull(0) === holder[0]
                    "hashCode" -> System.identityHashCode(holder[0])
                    "toString" -> "cutoutRegionUnion"
                    else -> null
                }
            }
            holder[0] = proxy
            val add = android.view.ViewTreeObserver::class.java.getMethod(
                "addOnComputeInternalInsetsListener", iface
            )
            add.invoke(host.viewTreeObserver, proxy)
            cutoutInsetsProxy = proxy
            cutoutInsetsIface = iface
            Log.d(TAG, "cutout region union installed")
        }.onFailure { Log.d(TAG, "cutout region union failed: ${it.message}") }
    }

    private fun uninstallCutoutRegionUnion() {
        val host = cutoutHost ?: return
        val proxy = cutoutInsetsProxy ?: return
        val iface = cutoutInsetsIface ?: return
        cutoutInsetsProxy = null
        cutoutInsetsIface = null
        runCatching {
            val remove = android.view.ViewTreeObserver::class.java.getMethod(
                "removeOnComputeInternalInsetsListener", iface
            )
            remove.invoke(host.viewTreeObserver, proxy)
        }
    }

    private fun syncCutoutPad(sizePx: Int, left: Int, top: Int) {
        val pad = cutoutPad ?: return
        val lp = pad.layoutParams
        if (lp != null && (lp.width != sizePx || lp.height != sizePx)) {
            pad.layoutParams = ViewGroup.LayoutParams(sizePx, sizePx)
        }
        cutoutBaseLeft = left.toFloat()
        cutoutBaseTop = top.toFloat()
        pad.x = cutoutBaseLeft + burnDxPx
        pad.y = cutoutBaseTop + burnDyPx
        runCatching { pad.bringToFront() }
        // 位置/直径变了，装饰窗要重算一次 touchableRegion
        runCatching { cutoutHost?.requestLayout() }
    }

    /** dev-1302：防烧屏窗口/挖孔触摸板同步微位移 */
    private fun applyBurnMove(ctx: Context, dxDp: Float, dyDp: Float) {
        val p = outParams ?: return
        val holder = outBox ?: return
        val d = ctx.resources.displayMetrics.density
        val dx = (dxDp * d).toInt()
        val dy = (dyDp * d).toInt()
        if (dx == burnDxPx && dy == burnDyPx) return
        burnDxPx = dx
        burnDyPx = dy
        p.x = burnBaseLeft + dx
        p.y = burnBaseTop + dy
        runCatching { outWm?.updateViewLayout(holder, p) }
        cutoutPad?.let { pad ->
            pad.x = cutoutBaseLeft + dx
            pad.y = cutoutBaseTop + dy
            runCatching { cutoutHost?.requestLayout() }
        }
    }

    private fun removeCutoutPad() {
        val pad = cutoutPad ?: return
        uninstallCutoutRegionUnion()
        cutoutPad = null
        cutoutHost = null
        runCatching { (pad.parent as? ViewGroup)?.removeView(pad) }
    }

    /**
     * 独立花窗：状态栏那条 30dp 的带子装不下 96×30dp 的胶囊，画在状态栏视图里会被
     * 窗口边界裁掉（预览能看见、真机什么都没有就是这个原因）。
     * 这里给花单开一扇 2024 的透明窗：位置用绝对坐标，画和点都在同一扇窗里，
     * 顺带把以前那扇「只收触摸」的触碰板也替掉了。
     */
    private fun syncOverlayFlower(
        ctx: Context,
        boxW: Int,
        boxH: Int,
        left: Int,
        top: Int,
        flowerW: Int,
        flowerH: Int,
        icons: List<android.graphics.drawable.Drawable>
    ) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val orientation = ctx.resources.configuration.orientation
        val rotated = burnOrientation != -1 && burnOrientation != orientation
        if (rotated) {
            burnOrientation = orientation
            burnDxPx = 0
            burnDyPx = 0
        } else if (burnOrientation == -1) {
            burnOrientation = orientation
        }
        burnBaseLeft = left
        burnBaseTop = top
        val leftNow = left + burnDxPx
        val topNow = top + burnDyPx
        if (outBox == null) {
            val fl = FlowerView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(flowerW, flowerH, Gravity.CENTER)
            }
            var downX = 0f
            var downY = 0f
            var downAt = 0L
            val holder = FrameLayout(ctx).apply {
                background = null
                clipChildren = false
                isClickable = true
                addView(fl)
                setOnTouchListener { view, event ->
                    noteTouch("胶囊花", event)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            FlowerBurnIn.setTouchActive(flowerCarrierKey, true)
                            downX = event.rawX
                            downY = event.rawY
                            downAt = android.os.SystemClock.elapsedRealtime()
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            FlowerBurnIn.setTouchActive(flowerCarrierKey, false)
                            val dx = abs(event.rawX - downX)
                            val dy = abs(event.rawY - downY)
                            val dt = android.os.SystemClock.elapsedRealtime() - downAt
                            if (dx < dp(ctx, 12) && dy < dp(ctx, 12) && dt < 450L) view.performClick()
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            FlowerBurnIn.setTouchActive(flowerCarrierKey, false)
                            true
                        }
                        else -> true
                    }
                }
                setOnClickListener {
                    Log.d(TAG, "overlay flower tapped, badge=$badge")
                    onFlowerTap?.invoke()
                }
            }
            val p = WindowManager.LayoutParams(
                boxW,
                boxH,
                2024,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = leftNow
                y = topNow
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            var used = 0
            for (type in intArrayOf(
                2024, // NAVIGATION_BAR_PANEL：和触碰板同层，压得住状态栏
                2026, // DISPLAY_OVERLAY
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            )) {
                p.type = type
                val ok = runCatching { wm.addView(holder, p) }.onFailure {
                    Log.d(TAG, "overlay flower type=$type rejected: ${it.message}")
                }.isSuccess
                if (ok) {
                    used = type
                    break
                }
                runCatching { wm.removeViewImmediate(holder) }
            }
            if (used == 0) {
                Log.d(TAG, "overlay flower add failed")
                return
            }
            outBox = holder
            outFlower = fl
            outWm = wm
            outParams = p
            FlowerBurnIn.register(
                flowerCarrierKey, ctx,
                move = { dx, dy -> applyBurnMove(ctx, dx, dy) },
                alpha = { a -> outFlower?.alpha = a },
                pause = {
                    when {
                        expanded || mediaExpanded || previewShowing -> "展开"
                        outBox == null || outBox?.visibility != View.VISIBLE -> "隐藏"
                        (gameHidden || GameGuard.isSuppressed()) && !GameGuard.rootPeekActive() -> "守护"
                        else -> null
                    }
                }
            )
            Log.d(TAG, "overlay flower added type=$used ${boxW}x$boxH at $left,$top")
            FlowerLoopDiag.event(
                "Injected", "加花窗",
                "type=$used ${boxW}x$boxH@$left,$top b=$badge l=$mediaLive x=$extraRow",
                dedupeMs = 300L
            )
        } else {
            val holder = outBox ?: return
            val p = outParams ?: return
            if (p.width != boxW || p.height != boxH || p.x != leftNow || p.y != topNow) {
                p.width = boxW
                p.height = boxH
                p.x = leftNow
                p.y = topNow
                runCatching { wm.updateViewLayout(holder, p) }
                FlowerLoopDiag.event(
                    "Injected", "移花窗",
                    "${boxW}x$boxH@$leftNow,$topNow",
                    dedupeMs = 500L
                )
            }
        }
        // 广播没把封面送到（刚重启 SystemUI / 大图被 Binder 拒）就在这里自己捞一张；
        // 旧图超过 2 分钟也重捞一次，避免花上挂着上一首的封面
        if (mediaLive && NowArt.stale(120_000L)) runCatching { NowArt.pullFromSystem(ctx) }
        val fl = outFlower ?: return
        lastIconsN = icons.size
        fl.layoutParams = FrameLayout.LayoutParams(flowerW, flowerH, Gravity.CENTER)
        fl.setBadge(badge)
        fl.setMediaActive(mediaLive)
        fl.setPill(mediaLive)
        fl.setAppIcons(icons)
        fl.visibility = View.VISIBLE
        fl.alpha = FlowerBurnIn.currentAlpha(ctx)
        fl.startSpin()
        outBox?.visibility = View.VISIBLE
        if (rotated) FlowerBurnIn.resetPoint()
        FlowerBurnIn.refreshAlpha(flowerCarrierKey)
        FlowerCarrier.register(
            flowerCarrierKey, FlowerCarrier.KIND_HOST, "状态栏注入花", ctx,
            visible = true,
            frame = { currentFlowerFrame() },
            dismiss = { hideAll() }
        )
    }

    /** 注入层这朵花的真实窗口矩形；窗口已摘/不可见时返回 null。 */
    private fun currentFlowerFrame(): CarrierFrame? {
        val box = outBox ?: return null
        val p = outParams ?: return null
        if (box.visibility != View.VISIBLE || p.width <= 0 || p.height <= 0) return null
        return CarrierFrame(p.x, p.y, p.width, p.height)
    }

    private fun removeOverlayFlower() {
        FlowerBurnIn.unregister(flowerCarrierKey)
        FlowerBurnIn.setTouchActive(flowerCarrierKey, false)
        val box = outBox ?: return
        FlowerLoopDiag.event(
            "Injected", "摘花窗",
            "b=$badge l=$mediaLive x=$extraRow d=$mediaDocked",
            dedupeMs = 300L
        )
        val fl = outFlower
        val wm = outWm
        // 先摘字段，避免清理期间又有 syncOverlayFlower 复用同一扇正在摘的窗；
        // 真正摘窗放到主线程并在摘之前把 View 隐藏，保证即使 remove 抛异常也不留残影。
        outBox = null
        outFlower = null
        outParams = null
        outWm = null
        FlowerCarrier.unregister(flowerCarrierKey, "removeOverlayFlower")
        val task = Runnable {
            runCatching { fl?.stopSpin() }
            runCatching { fl?.visibility = View.GONE }
            runCatching { box.visibility = View.GONE }
            runCatching { box.alpha = 0f }
            val first = if (wm == null) false else runCatching {
                wm.removeViewImmediate(box)
                true
            }.onFailure { Log.d(TAG, "overlay flower removeImmediate failed: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrDefault(false)
            if (first) {
                overlayCleanupFail = ""
                return@Runnable
            }
            val second = if (wm == null) false else runCatching {
                wm.removeView(box)
                true
            }.onFailure { Log.d(TAG, "overlay flower removeView failed: ${it.javaClass.simpleName}: ${it.message}") }
                .getOrDefault(false)
            if (second) {
                overlayCleanupFail = ""
                return@Runnable
            }
            overlayCleanupFail = "wm=${wm != null} boxGone=${box.visibility == View.GONE}"
            // 最后再补一拍强制摘窗；即便仍失败，View 已 GONE/透明，不会留在屏幕上。
            handler.postDelayed({
                runCatching { wm?.removeViewImmediate(box) }
                    .onSuccess { overlayCleanupFail = "" }
            }, 120L)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else handler.post(task)
    }

    /**
     * 状态栏窗口只有 84px 高，花的下半截在这里是「画得出来、收不到触摸」。
     * 补一扇和花等大的透明 2038 窗，只负责把那一截的点击转回 onFlowerTap。
     * 触摸区做成圆形，方形窗口四角的透明区域不会抢下面 App 的点击。
     */
    private fun syncTouchPad(ctx: Context, widthPx: Int, heightPx: Int, left: Int, top: Int, need: Boolean) {
        if (!need) {
            removeTouchPad()
            return
        }
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        var v = touchPad
        if (v == null) {
            var downX = 0f
            var downY = 0f
            var downAt = 0L
            v = View(ctx).apply {
                isClickable = true
                // 自己判 UP：透明浮窗上 setOnClickListener 偶尔收不到完整 click 序列，
                // 表现就是「触摸=触碰板」有 DOWN、面板却不出来。这里 DOWN 自己吃掉，
                // UP 时按位移/时长确认是「点」再 performClick，绕开 View 的点击判定。
                setOnTouchListener { view, event ->
                    noteTouch("触碰板", event)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            downAt = android.os.SystemClock.elapsedRealtime()
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val dx = abs(event.rawX - downX)
                            val dy = abs(event.rawY - downY)
                            val dt = android.os.SystemClock.elapsedRealtime() - downAt
                            if (dx < dp(ctx, 12) && dy < dp(ctx, 12) && dt < 450L) {
                                view.performClick()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> true
                        else -> true
                    }
                }
                setOnClickListener {
                    Log.d(TAG, "touch pad tapped, badge=$badge")
                    onFlowerTap?.invoke()
                }
            }
            val p = WindowManager.LayoutParams(
                widthPx, heightPx,
                2024, // TYPE_NAVIGATION_BAR_PANEL（@hide）
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply {
                // 身份标记：无障碍窗口表靠 title 认自己。
                // 12-11 10:09 实测花窗是 1080 通栏、236 高、贴顶，形状和实况卡片一样；
                // 没打标就会被当成卡片，推着跑一轮 215→430→0。
                title = "bubblecapsule_flower"
                gravity = Gravity.TOP or Gravity.START
                x = left
                y = top
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    // 花就压在摄像头挖孔上，窗口必须允许自己进挖孔
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            // 先试和屏幕装饰同层的 NAVIGATION_BAR_PANEL：它在状态栏和挖孔装饰窗上面，
            // 点在挖孔里也能到；被 Flyme 拒了再退 DISPLAY_OVERLAY，最后退 2038。
            val types = intArrayOf(
                2024, // TYPE_NAVIGATION_BAR_PANEL（@hide，SDK 里没有常量，屏幕装饰窗同层）
                2026, // TYPE_DISPLAY_OVERLAY（@hide）
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            )
            var added = false
            var used = 0
            for (type in types) {
                p.type = type
                val ok = runCatching { wm.addView(v, p) }.onFailure {
                    Log.d(TAG, "touch pad type=$type rejected: ${it.javaClass.simpleName}: ${it.message}")
                }.isSuccess
                if (ok) {
                    added = true
                    used = type
                    break
                }
                runCatching { wm.removeViewImmediate(v) }
            }
            if (!added) return
            touchPad = v
            touchPadWm = wm
            touchPadParams = p
            touchPadType = used
            Log.d(TAG, "touch pad added type=$used size=${widthPx}x$heightPx at $left,$top")
        } else {
            val p = touchPadParams ?: return
            if (p.width != widthPx || p.height != heightPx || p.x != left || p.y != top) {
                p.width = widthPx
                p.height = heightPx
                p.x = left
                p.y = top
                runCatching { wm.updateViewLayout(v, p) }
            }
        }
        val pad = v
        pad.post { applyCircleRegion(pad, heightPx) }
    }

    private fun applyCircleRegion(v: View, sizePx: Int) {
        if (Build.VERSION.SDK_INT < 33 || sizePx <= 0) return
        runCatching {
            val path = Path().apply { addCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, Path.Direction.CW) }
            val clip = Region(0, 0, sizePx, sizePx)
            val region = Region().apply { setPath(path, clip) }
            v.rootSurfaceControl?.setTouchableRegion(region)
        }
    }

    private fun removeTouchPad() {
        val v = touchPad ?: return
        touchPad = null
        val wm = touchPadWm
        touchPadWm = null
        touchPadParams = null
        runCatching { wm?.removeView(v) }
    }

    private fun capsuleWidth(ctx: Context, snapshot: IslandPrefs.Snapshot): Int {
        val screen = ctx.resources.displayMetrics.widthPixels
        val percent = (screen * (snapshot.widthPercent.coerceIn(60, 100) / 100f)).toInt()
        return percent.coerceAtMost(dp(ctx, MAX_CAPSULE_DP))
    }

    /** 状态栏那条窄带默认会裁剪子 View，这里把整条父链的裁剪关掉 */
    private fun openClip(start: View) {
        var view: View? = start
        var depth = 0
        while (view != null && depth < 6) {
            (view as? ViewGroup)?.let {
                it.clipChildren = false
                it.clipToPadding = false
            }
            val p: ViewParent? = view.parent
            view = p as? View
            depth++
        }
    }

    private fun dp(ctx: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), ctx.resources.displayMetrics).toInt()
}
