package com.example.dynamicislandxposed

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.text.TextUtils
import android.util.Log
import android.content.res.ColorStateList
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

/** 消息刚更新后的「收起保护期」：这段时间内到点的收起一律作废、重新计时 */
private const val REVOKE_MS = 300L

/**
 * 音乐灵动岛：专辑图 + 歌名/歌词滚动 + 上一首/播放暂停/下一首。
 *
 * 数据全部来自媒体通知本身（MediaStyle 通知的 actions 与 extras），
 * 不依赖 hook，也不需要读播放器的私有数据。
 */
class MediaIslandView(private val context: Context) {

    companion object {
        private const val TAG = "DynamicIsland"
        private const val HEIGHT_DP = 58
        private const val DOCK_DP = 26
        /** 音乐岛和新消息大胶囊共用同一套外壳，避免两行看起来像两个年代的控件 */
        private const val CAPSULE_BG = "#F20A0A0C"
        private const val CAPSULE_STROKE = "#26FFFFFF"
        private const val CAPSULE_TITLE_SP = 15f
        private const val CAPSULE_SUB_SP = 11.5f
        /** 上划拖到多少 dp 完全透明 */
        private const val VERTICAL_FADE_DP = CapsuleSwipe.VERTICAL_FADE_DP
        /** 上划消失门槛 = 淡出距离的 40%（≈44dp），和大胶囊同一口径 */
        private const val UP_DISMISS_RATIO = CapsuleSwipe.UP_DISMISS_RATIO
        /** 下划阻尼：和小面板同一套 0.7，只回弹不划走 */
        private const val PANEL_DOWN_DAMP = 0.7f
        /** 横向跟手淡出参照距离（dp），和小面板共用同一来源 */
        private const val H_FOLLOW_FADE_DP = CapsuleSwipe.H_FOLLOW_FADE_DP
        /** 横向划走临界点（dp），和小面板共用同一来源 */
        private const val H_DISMISS_DP = CapsuleSwipe.H_DISMISS_DP
        /** 窗口上下留白：飞出/跟手位移不被窗口 surface 边界裁住 */
        private const val SLACK_DP = 40
        /** 窗口比胶囊每边多出来的余量：留给描边/磨砂/果冻，余量越小死区越小 */
        private const val WIN_PAD_DP = 12
        private const val ART_DP = 32
        private const val BTN_DP = 26
        private const val MAX_CAPSULE_DP = 320
        /** 音乐岛和新消息同窗时，两条之间的间距 */
        private const val MESSAGE_GAP_DP = 6

        /** 手势命中的附加行：0=普通（音乐/消息），1=通话，2=下载 */
        private const val EXTRA_NONE = 0
        private const val EXTRA_CALL = 1
        private const val EXTRA_DOWNLOAD = 2
        private const val EXTRA_NAV = 3

        /** 判断一条通知是不是媒体播放通知 */
        fun isMedia(notification: Notification): Boolean {
            val extras = notification.extras ?: return false
            val template = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
            if (template.contains("MediaStyle", true)) return true
            @Suppress("DEPRECATION")
            if (extras.containsKey("android.mediaSession")) return true
            // 只有明确的传输类通知才算音乐，不能靠「有两个按钮 + 有标题」猜：
            // 微信 / QQ 的聊天通知也常带两个按钮，会被误判成音乐岛，消息就收纳不起来
            if (notification.category == Notification.CATEGORY_TRANSPORT) return true
            @Suppress("DEPRECATION")
            if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return true
            return false
        }

        /** 从通知里捞歌词：各家把歌词塞在不同的键上 */
        private val LYRIC_KEYS = arrayOf(
            "android.lyric", "lyric", "lyrics", "song_lyric",
            "android.textLines", "textLines", "android.subText"
        )

        fun extractLyric(notification: Notification): String {
            val extras = notification.extras ?: return ""
            for (key in LYRIC_KEYS) {
                val value = extras.getCharSequence(key)?.toString().orEmpty()
                if (value.isNotBlank() && value.length > 2) return value
            }
            val lines = extras.getCharSequenceArray("android.textLines")
            if (!lines.isNullOrEmpty()) return lines.joinToString("  ") { it.toString() }
            return ""
        }
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var root: FrameLayout? = null
    private var row: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null

    /** 实况让位的纵向动画：和 resize 动画分开，免得互相 cancel */
    private var reflowAnimator: android.animation.ValueAnimator? = null
    /** 手指还在屏幕上：这时不动 y，等松手再让位，否则会跟拖拽打架 */
    private var gestureActive = false
    private var pendingReflow = false
    private val liveReserveHook: () -> Unit = { reflowForLiveReserve() }
    /** 转屏：横屏 0 与竖屏设置值是两套口径，窗口不会自己重算，必须手动落一次 */
    private val configHook: () -> Unit = { reflowForConfig() }

    init {
        LiveReserve.observe(liveReserveHook)
    }
    private var background: GradientDrawable? = null
    private var artView: ImageView? = null
    private var titleScroll: ScrollingText? = null
    private var subScroll: ScrollingText? = null
    private var buttonRow: LinearLayout? = null
    private var flower: FlowerView? = null
    private var progressBar: android.widget.SeekBar? = null

    /** 音乐岛窗口里的第二条：新消息大胶囊。和音乐共用 root/stack，不再另开窗口 */
    private var stack: LinearLayout? = null
    private var musicBlock: FrameLayout? = null
    private var messageRow: LinearLayout? = null
    private var messageIcon: ImageView? = null
    private var messageTitle: TextView? = null
    private var messageSub: TextView? = null
    private var messageCount: TextView? = null
    private var messageShowing = false

    // 附加行（不计入收纳小胶囊）：下载任务、通话、导航。回缩策略见 residencyRules 表
    private var callRow: CallCapsuleRow? = null
    private var downloadRow: DownloadCapsuleRow? = null
    private var navRow: NavCapsuleRow? = null

    /** 下载行内容：面板自动收起时它跟着一起收，但内容留在这里，展开时原样挂回去 */
    private data class DownloadContent(
        val key: String,
        val pkg: String,
        val line1: String,
        val line2: String,
        val pct: Int,
        val onOpen: (() -> Unit)?,
        val onCancel: (() -> Unit)?
    )
    private var downloadContent: DownloadContent? = null
    /** 面板是被自动收起/整块关掉时把下载行一起带走的：等下次展开再挂回来 */
    private var downloadSuppressed = false
    private var navShowing = false
    private var navKey: String? = null
    private var navOpenAction: (() -> Unit)? = null
    private var callShowing = false
    private var downloadShowing = false
    private var callKey: String? = null
    private var downloadKey: String? = null
    private var callStartedAt = 0L
    /** 通话中的音频路由：true = 扬声器，false = 听筒 */
    private var callSpeakerOn = false
    /** 通话通知自带的「免提」动作：有它就直接点，最可靠 */
    private var callSpeakerAction: (() -> Unit)? = null
    /** 最后一次消息行内容更新的时刻：收起时用它判断「刚出来就要被收」 */
    private var lastMessageShownAt = 0L
    /** 整块收起开始的时刻：退场动画期间来的新消息可以把收起撤回去 */
    private var collapseAt = 0L
    private var callTimerRunnable: Runnable? = null
    private var callBaseSub = ""
    // 附加行（下载/通话/导航）各行动画分开存：以前共用一个字段，
    // 两行几乎同时进出场时后一个会把前一个 cancel 掉，前一行卡在半路、它的 done 也永远不回调。
    private val extraInAnimators = HashMap<View, android.animation.ValueAnimator>()
    private val extraOutAnimators = HashMap<View, android.animation.ValueAnimator>()
    /** 行被收掉后，下面各行上滑补位用的纵向位移动画（不改动其他行的状态/计时） */
    private val reflowAnimators = HashMap<View, android.animation.ValueAnimator>()
    /** 面板变矮时窗口高度自己也是一条动画：底边和行的上滑同步 */
    private var heightAnimator: android.animation.ValueAnimator? = null
    /**
     * 各行自动回缩策略统一登记在这张表里，不再在 scheduleAutoCollapse / collapse 里各写一遍：
     *
     * | 行   | 单独弹出时        | 和别的行并存时 |
     * |------|-------------------|----------------|
     * | 音乐 | 走统一回缩计时    | 跟整块一起     |
     * | 消息 | 消息自己的 5s 计时| 跟整块一起     |
     * | 下载 | 走统一回缩计时    | 跟整块一起     |
     * | 导航 | 走统一回缩计时    | 跟整块一起     |
     * | 通话 | 常驻（不自动收）  | 常驻（不自动收）|
     *
     * 也就是：除通话外，所有行都不挡回缩，谁在场都按同一个倒计时整块收。
     * persistentAlone = true：这行在场期间整块都不自动回缩（目前只有通话）。
     */
    private data class RowResidencyRule(val label: String, val showing: Boolean, val persistentAlone: Boolean)

    private fun residencyRules(): List<RowResidencyRule> = listOf(
        RowResidencyRule("音乐", musicRowVisible(), false),
        RowResidencyRule("消息", messageShowing, false),
        RowResidencyRule("下载", downloadShowing, false),
        RowResidencyRule("导航", navShowing, false),
        RowResidencyRule("通话", callShowing, true)
    )

    /** 常驻行在场：整块不自动回缩 */
    private fun persistentRowPresent(): Boolean =
        residencyRules().any { it.showing && it.persistentAlone }

    private fun blocksAutoCollapse(): Boolean = persistentRowPresent()

    /** 当前挡住回缩的行名（写进诊断日志） */
    private fun blockingLabels(): String =
        residencyRules()
            .filter { it.showing && it.persistentAlone }
            .joinToString("、") { it.label }

    /** 横滑/点击要执行的业务动作：挂断、取消下载、打开 */
    private var callEndAction: (() -> Unit)? = null
    private var callOpenAction: (() -> Unit)? = null
    private var downloadCancelAction: (() -> Unit)? = null
    private var downloadOpenAction: (() -> Unit)? = null
    /** 消息行自己的回缩计时：不占用 CapsuleCountdown 的整组 action，音乐到时只收音乐 */
    private var messageHideRunnable: Runnable? = null
    private var messageTap: (() -> Unit)? = null
    /** 这次 ACTION_DOWN 是否落在消息胶囊上，供 container 的 OnClick 区分点击目标 */
    private var tapOnMessage = false
    /** 正在整块回缩/撤窗：这时小面板要立刻回基准位，不能再按旧高度让位 */
    private var closing = false

    /** 用户正在拖进度条：这期间别让 tick 把手指底下的进度抢回去 */
    private var seeking = false
    private var durationMs = 0L
    /** 刚发出 seek 的目标位置；播放器回报新位置前先用它画，避免松手立刻回弹 */
    private var seekTargetMs = -1L
    private var seekTargetAt = 0L
    private val tickHandler = Handler(Looper.getMainLooper())
    private var tickRunnable: Runnable? = null

    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null

    private var contentIntent: PendingIntent? = null
    private var currentPkg = ""
    private var docked = false
    private var animator: android.animation.ValueAnimator? = null
    private var enterAnimator: android.animation.ValueAnimator? = null
    private var enterContentView: View? = null
    /** 被「先让小胶囊下移」压住的入场起跑动作，等让位结束后手动放行 */
    private var pendingEnterStart: (() -> Unit)? = null
    private var pendingEnterView: View? = null
    /** 消息行新增时的左入动画：换一条消息要能被打断 */
    private var messageRowAnimator: android.animation.ValueAnimator? = null
    /** 音乐行新增（窗口里原本只有消息）时的左入动画 */
    private var musicRowAnimator: android.animation.ValueAnimator? = null
    private var exitAnimator: android.animation.ValueAnimator? = null
    /** 划走某一行时的飞出动画 */
    private var rowFlyAnimator: android.animation.ValueAnimator? = null
    /** 收起时逐行走的那两条（音乐 → 消息） */
    private var rowExitAnimator: android.animation.ValueAnimator? = null
    /** 这次收起是「点击跳应用」发起：走和小面板一致的逐行右出 */
    private var jumpExit = false

    private var lastNotification: Notification? = null

    /** 当前封面用的是哪一张：同一张就不再重设，避免「应用图标 ↔ 专辑图」来回闪 */
    private var artKey: String? = null

    /** 左右滑 = 暂停并关岛之后置位，直到音乐真的重新开始播才允许再弹 */
    private var pausedAway = false

    /**
     * 用户手动把音乐行滑走、但消息行还在：只压住音乐行，
     * 不能让轮询/歌词刷新又把音乐岛建回来（「上划后自动弹出」就是这个洞）。
     * 只有点花、换播放器/新会话或 dismissAll 才清掉。
     */
    private var musicRowHiddenByUser = false

    /** 用户从迷你图标手动展开：展开后短时间内不自动回缩（8 秒后回归自动回缩） */
    private var userExpanded = false
        set(value) {
            field = value
            if (value) userExpandedAt = android.os.SystemClock.elapsedRealtime()
        }
    private var userExpandedAt = 0L

    /** 被左右滑走的包名：同一会话不再自动弹回，换播放器才清掉 */
    private var dismissedPkg: String? = null

    private val autoCollapseHandler = Handler(Looper.getMainLooper())
    private var autoCollapseRunnable: Runnable? = null

    /** 用户划走过一次：在通知被移除前不再自动弹回来 */
    private var suppressed = false

    /** 用户点过胶囊收成花朵：之后歌词怎么换、怎么切歌都不许自己再弹出来 */
    private var collapsed = false

    /** 用户手动收起的标记：只有点小花或换成另一个播放器才清除 */
    private var manuallyCollapsed = false

    /** 上一张通知的媒体会话，用来判断「换了首歌 / 播完了」才允许重新弹出 */
    private var lastTokenId: String? = null

    /** 上一首的标题：换歌才允许重新弹出，同一首里只换歌词不弹 */
    private var lastTitle: String? = null

    /** 上一首的「歌身份」：歌手|歌名|时长，取自 MediaSession metadata。
     *  有些播放器把歌词直接写进通知标题，只看通知标题会把每一句歌词都当成换歌 */
    private var lastTrackKey: String? = null

    /** 上一次回调到的播放状态：用来过滤「同一状态反复上报」 */
    private var lastCallbackState: Int = android.media.session.PlaybackState.STATE_NONE
    /**
     * 上一次「看到的」播放态。只用来识别「暂停 → 播放」这一次真实跃迁：
     * 收起之后用户自己点了播放，应该按「开始播放时自动弹出」重新展开；
     * 而在播时换歌词、刷进度都不算跃迁，不许把收起的岛弹回来。
     */
    private var lastPlayingSeen = false

    /** 划走后的回调，App 可用来做后续处理 */
    var onDismissed: (() -> Unit)? = null
    private var lastSnapshot = IslandPrefs.Snapshot(
        IslandPrefs.DEFAULT_Y_DP, IslandPrefs.DEFAULT_X_DP, IslandPrefs.DEFAULT_WIDTH_PERCENT
    )

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /** 用会话元数据算「歌身份」；拿不到元数据返回 null（这时才退回通知标题判断） */
    private fun trackKeyOf(ctrl: MediaController?): String? {
        val meta = runCatching { ctrl?.metadata }.getOrNull() ?: return null
        val t = meta.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        if (t.isBlank()) return null
        val a = meta.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
        val d = meta.getLong(MediaMetadata.METADATA_KEY_DURATION)
        return "$a|$t|$d"
    }

    private fun statusBarHeightPx(): Int {
        val resId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val px = if (resId > 0) runCatching { context.resources.getDimensionPixelSize(resId) }.getOrDefault(0) else 0
        return if (px > 0) px else dp(32)
    }

    /** 位置按用户设置走，允许贴到状态栏甚至更上面（2038 + NO_LIMITS 在目标机上能画上去） */
    private fun safeY(requestedDp: Int): Int = dp(requestedDp.coerceIn(-60, 400))
    /** 落位：竖屏按设置微调，横屏一律贴状态栏顶边、水平居中 */
    private fun layoutY(yDp: Int): Int = safeY(IslandLayout.yDp(context, yDp))
    private fun layoutX(xDp: Int): Int = dp(IslandLayout.xDp(context, xDp))


    private fun screenW(): Int = context.resources.displayMetrics.widthPixels

    /**
     * 窗口宽度 = 胶囊宽度 + 两侧各 12dp，**不再铺满屏宽**。
     *
     * 以前铺满屏宽是为了让行从侧面飞入不被 surface 裁掉，代价是整条横带都吃触摸：
     * 横屏游戏里胶囊两侧点不动下面的按钮（用户反复反馈的那块死区），
     * 指望 `setTouchableRegion` / 内部 insets 把可点区域收回来，实测都不进输入路由。
     * 现在窗口本身就窄，两侧根本不属于这扇窗 —— 触摸天然透给下面，
     * 行飞入时被窗口左/右边缘裁一刀，观感就是「从胶囊边缘滑进来」，不影响结果。
     * 宽度只跟设置里的胶囊宽度走，不随消息条数/文字长度变，所以不会有改窗宽导致的抖动。
     */
    private fun windowWidth(snap: IslandPrefs.Snapshot): Int = targetWidth(snap) + dp(WIN_PAD_DP)
    private fun slackPx(): Int = dp(SLACK_DP)

    /** 可见胶囊宽度收在内层 stack 上；窗口本身铺满屏宽，行横向飞出不被 surface 裁住 */
    private fun applyStackWidth(snap: IslandPrefs.Snapshot) {
        val st = stack ?: return
        val lp = st.layoutParams as? FrameLayout.LayoutParams ?: return
        lp.width = targetWidth(snap)
        st.layoutParams = lp
    }

    /** 落位 y：设置的 y + 实况占位（状态栏那条实况胶囊会把我们的胶囊压住，整体往下让） */
    private fun restY(yDp: Int): Int {
        // 横屏：只有消息行时整窗要让开状态栏那条带子（唱片胶囊在那）；
        // 有音乐行时窗口顶在 0，音乐行占状态栏位置、消息行自然排在它下面，不会叠。
        val base = if (IslandLayout.isLandscape(context) && !musicRowVisible()) {
            IslandLayout.capsuleYDp(context, yDp)
        } else {
            layoutY(yDp)
        }
        return base - slackPx() + LiveReserve.px(context)
    }

    fun show(
        notification: Notification,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean {
        lastSnapshot = snapshot
        lastNotification = notification
        // 轮询/歌词刷新会反复走 show：只有第一次把窗口建出来时才启动回缩倒计时，
        // 否则每 1.2 秒刷新一次就把 3 秒重新数一遍，音乐岛永远不收。
        val wasShowing = root != null
        val musicWasShowing = musicRowVisible()
        // 暂停 → 播放 的真实跃迁（只在这一次 show 上有效）
        val playingNow = playingNowOf(pkg)
        val justStartedPlaying = playingNow && !lastPlayingSeen
        lastPlayingSeen = playingNow

        if (dismissedPkg == pkg && !force) {
            if (!justStartedPlaying) {
                IslandTapDiag.recordEvent(
                    context, "PAUSE", "大胶囊面板", "MediaIslandView",
                    "$pkg 已由 dismissFor 收起，刷新不再重建"
                )
                return false
            }
            // 用户自己点了播放：这是新的一次播放，解除 dismissFor 的抑制
            dismissedPkg = null
            IslandTapDiag.recordEvent(
                context, "SHOW", "大胶囊面板", "MediaIslandView",
                "$pkg 暂停→播放，解除 dismissFor 抑制"
            )
        }
        if (force) {
            pausedAway = false
            collapsed = false
            manuallyCollapsed = false
            suppressed = false
            musicRowHiddenByUser = false
            dismissedPkg = null
            // 注意：force 只表示「允许显示」，不代表用户手动点开。
            // 之前这里把它当成用户展开，换歌自动弹出的那一次会把 userExpanded 置真，
            // 之后 scheduleAutoCollapse() 一路 return，胶囊就再也不回缩了。
        }

        // 左右滑「暂停 + 关岛」之后，暂停状态的刷新通知不能再把岛拉回来
        if (pausedAway && !force) {
            if (!sessionStatePlaying()) {
                IslandNotificationListener.record("$pkg 已划走暂停，忽略暂停态刷新")
                return false
            }
            pausedAway = false
        }

        // 设置页「开始播放时自动弹出」：关掉时没有窗口就不再自己建，
        // 只允许刷新已有窗口；点花/强制通路（force）不受这条限制。
        if (!force && root == null && !snapshot.mediaAutoPop) {
            IslandNotificationListener.record("$pkg 自动弹出已关闭，忽略（无窗口）")
            return false
        }

        // 换了媒体会话 / 换了歌，才算新一轮，允许重新弹出
        val tokenId = runCatching { sessionToken(notification)?.toString() }.getOrNull()
        val title = notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        // 只有换了一个全新的媒体会话（换播放器 / 应用重新起播放）才允许自己弹出来；
        // 同一播放器里换歌、换歌词一律保持用户手动收起的状态
        // 「未知」（lastTokenId 为空，比如刚销毁过窗口）不能当成「新会话」：
        // 以前 dismissAll 会把 lastTokenId 清掉，下一次刷新就必然判成换会话，
        // 于是收起的岛被自己的进度刷新重新建出来。
        val newSession = tokenId != null && !lastTokenId.isNullOrBlank() && tokenId != lastTokenId
        if (newSession) {
            suppressed = false
            collapsed = false
            manuallyCollapsed = false
            musicRowHiddenByUser = false
            userExpanded = false
            dismissedPkg = null
            seekTargetMs = -1L
            Log.d("DynamicIsland", "media new session: $title")
        }
        lastTokenId = tokenId ?: lastTokenId
        // 「换了一首」才算出新内容。歌词、进度、封面这些刷新也会走通知更新，
        // 歌名不变就一律当作同一首，不许把收起的岛重新弹出来。
        // 歌身份优先取 MediaSession metadata：有的播放器把歌词写进通知标题，
        // 只看通知标题会把每一句歌词都判成换歌。
        val ctrlHere = controller ?: activeControllerFor(pkg)
        // 拿不到会话元数据就一律不算「换歌」：只有用户点开（force）才能重新弹出，
        // 宁可少弹一次，也不许被歌词刷出来
        val tk = trackKeyOf(ctrlHere)
        val trackChanged = tk != null && !lastTrackKey.isNullOrBlank() && tk != lastTrackKey
        if (tk != null) lastTrackKey = tk
        if (title.isNotBlank()) lastTitle = title

        if (musicRowHiddenByUser && !force) {
            // 只是把音乐行滑走：窗口里若还有消息就保持原样，不再重建音乐行。
            return root != null
        }

        if (suppressed) {
            IslandNotificationListener.record("$pkg 音乐岛被划走抑制，跳过")
            return false
        }

        currentPkg = pkg
        // 收进花朵之后同一首曲子不再自己弹出来；但如果连花朵都没有（注入模式），
        // 就没有地方能点开它，这时候必须允许重新显示，否则音乐控制就彻底不见了
        // 收起后同一首歌的任何刷新都不许弹出来（换歌词弹岛就是从这里漏进去的）。
        // 这里不再看 hasHome()：宿主那朵花经常自报「注入花=无」，一判假就顺手把收起的岛
        // 重新建出来 —— 那就是「换歌词自动弹出」的另一半原因。只有换歌（force 由用户点开）
        // 才允许重新弹出。
        // 收起之后只认「用户点开」（force）。换歌、换歌词、进度、封面一律不再自动弹，
        // 之前留了 trackChanged 这个例外，而有的播放器把歌词写进元数据，等于每一句都算换歌。
        if (collapsed && !force) {
            // 收起之后「暂停 → 播放」是一次真实的新播放：按「开始播放时自动弹出」重新展开。
            // 之前这里一律 return，用户收起音乐岛、暂停、再点播放时胶囊就再也不出来了。
            if (justStartedPlaying && snapshot.mediaAutoPop) {
                collapsed = false
                manuallyCollapsed = false
                suppressed = false
                musicRowHiddenByUser = false
                IslandTapDiag.recordEvent(
                    context, "SHOW", "大胶囊面板", "MediaIslandView",
                    "$pkg 暂停→播放，按自动弹出重新展开"
                )
            } else {
                DockBus.setBadge(IslandInbox.size)
                return true
            }
        }
        if (!ensureWindow(snapshot)) {
            IslandNotificationListener.record("$pkg 音乐岛建窗失败")
            IslandTapDiag.record(context, "音乐岛建窗失败 $pkg")
            return false
        }
        closing = false
        // 只有消息的窗口要先恢复音乐行；音乐行在时保持不变。高度由 syncWindowHeight 统一算。
        musicBlock?.visibility = View.VISIBLE
        // App 进程也试一次：宿主没权限时，这里还能兜一手（多半也起不来，失败只写状态）
        runCatching { SpectrumTap.start(context) }
        // 已经收成花朵时不自动展开，只在用户点花朵时才弹出。
        // 但收在花里时也必须先把内容填好：番茄畅听这类通知 extras 为空，
        // 等用户点花再走 undock/showFromSession 时如果只看缓存通知，就会展开成“黑壳”。
        if (docked) {
            fillMusicContentIfPossible()
            return true
        }
        syncWindowHeight()
        DockBus.mediaExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        IslandTapDiag.record(context, "音乐岛显示 $pkg collapsed=$collapsed docked=$docked")
        IslandNotificationListener.record("$pkg 音乐岛显示：${title.take(12)}")
        render(notification, pkg)
        // 窗口本来就在、音乐行是这次才出现的：按「新增」口径从左侧切入
        if (wasShowing && !musicWasShowing) animateMusicRowIn()
        // force 是用户点花明确要展开：即使窗口还在，也要重新注册整组回缩计时
        if (!wasShowing || !musicWasShowing || force) {
            IslandTapDiag.recordEvent(
                context, "SHOW", "大胶囊面板", "MediaIslandView",
                "音乐行 高=${DockBus.bigPanelHeightDp}dp force=$force 消息=${messageShowing}"
            )
            scheduleAutoCollapse()
        }
        return true
    }

    /**
     * 方案 A：不依赖通知，直接从系统活跃 MediaSession 拉起胶囊。
     * QQ 音乐 / 番茄畅听这类只挂会话、不发通知的应用走这条路。
     */
    fun showFromSession(
        controller: MediaController,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean {
        lastSnapshot = snapshot
        val wasShowing = root != null
        val musicWasShowing = musicRowVisible()
        val playingNow = isPlayingState(controller)
        val justStartedPlaying = playingNow && !lastPlayingSeen
        lastPlayingSeen = playingNow
        if (dismissedPkg == pkg && !force) {
            if (!justStartedPlaying) return false
            dismissedPkg = null
            IslandTapDiag.recordEvent(
                context, "SHOW", "大胶囊面板", "MediaIslandView",
                "$pkg 暂停→播放（会话），解除 dismissFor 抑制"
            )
        }
        if (pausedAway && !force) {
            val playing = runCatching {
                controller.playbackState?.state == PlaybackState.STATE_PLAYING ||
                    controller.playbackState?.state == PlaybackState.STATE_BUFFERING
            }.getOrDefault(false)
            if (!playing) return false
            pausedAway = false
        }
        if (force) {
            collapsed = false
            manuallyCollapsed = false
            suppressed = false
            musicRowHiddenByUser = false
            dismissedPkg = null
        }

        // 同 show()：自动弹出关掉时只刷新已有窗口，不再新建
        if (!force && root == null && !snapshot.mediaAutoPop) {
            IslandNotificationListener.record("$pkg 自动弹出已关闭，忽略（无窗口）")
            return false
        }

        val newSession = currentPkg != pkg
        if (newSession) {
            suppressed = false
            collapsed = false
            manuallyCollapsed = false
            musicRowHiddenByUser = false
            userExpanded = false
            dismissedPkg = null
            seekTargetMs = -1L
        }
        if (musicRowHiddenByUser && !force) return root != null
        if (suppressed) return false
        currentPkg = pkg

        val tk = trackKeyOf(controller)
        val trackChanged = tk != null && !lastTrackKey.isNullOrBlank() && tk != lastTrackKey
        if (tk != null) lastTrackKey = tk

        if (!force) {
            if (collapsed) {
                // 同 show()：只有「暂停 → 播放」这次跃迁才允许把收起的岛重新展开
                if (justStartedPlaying && snapshot.mediaAutoPop) {
                    collapsed = false
                    manuallyCollapsed = false
                    suppressed = false
                    musicRowHiddenByUser = false
                    IslandTapDiag.recordEvent(
                        context, "SHOW", "大胶囊面板", "MediaIslandView",
                        "$pkg 暂停→播放（会话），按自动弹出重新展开"
                    )
                } else {
                    DockBus.setBadge(IslandInbox.size)
                    return true
                }
            }
        }
        if (!ensureWindow(snapshot)) return false
        closing = false
        musicBlock?.visibility = View.VISIBLE
        // 收在花里时也要先把标题/按钮填好，避免点花展开时只看到黑壳。
        if (docked) {
            bindControllerDirect(controller)
            renderFromSession(controller, pkg)
            return true
        }
        // 从 MediaSession 拉起时以前没有 syncWindowHeight / onMediaLayoutChanged：
        // DockBus.bigPanelHeightDp 可能还是 0，小面板就会贴在音乐岛同一行。
        syncWindowHeight()
        DockBus.mediaExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        bindControllerDirect(controller)
        renderFromSession(controller, pkg)
        if (wasShowing && !musicWasShowing) animateMusicRowIn()
        if (!wasShowing || force) scheduleAutoCollapse()
        return true
    }

    /** 点花恢复统一入口：先用现查到的通知渲染，再退回会话元数据 */
    fun showBest(
        controller: MediaController,
        notification: Notification?,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean
    ): Boolean {
        if (notification != null) {
            // 番茄畅听这类：通知是自定义视图，extras 里标题/封面常常是空的，
            // 拿它渲染出来就是「有胶囊、没歌名、没封面」。这种通知只当背景信息，
            // 真正的标题和封面一律从 MediaSession 补。
            lastNotification = notification
            val hasInfo = !notification.extras
                ?.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank() ||
                notification.extras?.getParcelable<android.graphics.Bitmap>(Notification.EXTRA_LARGE_ICON) != null ||
                notification.extras?.getParcelable<android.graphics.Bitmap>(Notification.EXTRA_PICTURE) != null
            if (show(notification, pkg, snapshot, force)) {
                // 无论通知里有没有内容，都用会话再补一遍标题/歌手/封面，缺什么补什么
                bindControllerDirect(controller)
                renderFromSession(controller, pkg)
                if (!hasInfo) scheduleAutoCollapse()
                return true
            }
        }
        if (showFromSession(controller, pkg, snapshot, force)) {
            bindControllerDirect(controller)
            renderFromSession(controller, pkg)
            return true
        }
        return false
    }

    /** 点花恢复：优先用最近一条通知渲染（标题/歌词/封面更全），没有再退回裸会话 */
    fun showCachedOrSession(
        controller: MediaController,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean
    ): Boolean {
        val notif = lastNotification
        if (notif != null && currentPkg == pkg) {
            if (show(notif, pkg, snapshot, force)) return true
        }
        return showFromSession(controller, pkg, snapshot, force)
    }

    /** 会话还在、包名匹配：只刷新状态，不重新弹窗 */
    fun refreshFromSession(controller: MediaController) {
        if (root == null) return
        bindControllerDirect(controller)
        renderFromSession(controller, currentPkg)
        // 1.2 秒轮询的刷新只更新歌词/进度，绝不能重置回缩计时；
        // 之前这里每刷一次就重排 3 秒，音乐岛于是永远不收。
    }

    /**
     * 窗口已经存在、但音乐行可能是“有壳没内容”的状态时，用缓存通知 + 当前会话补齐。
     * 番茄畅听的通知是自定义视图，extras 经常为空；只拿它 render 会留下空封面/空标题。
     */
    private fun fillMusicContentIfPossible() {
        val pkg = currentPkg.ifEmpty { return }
        val notification = lastNotification
        if (notification != null) {
            runCatching { render(notification, pkg) }
        }
        val ctrl = controller ?: activeControllerFor(pkg)
        if (ctrl != null) {
            runCatching {
                bindControllerDirect(ctrl)
                renderFromSession(ctrl, pkg)
            }
        }
        IslandTapDiag.recordEvent(
            context, "RENDER", "大胶囊面板", "MediaIslandView",
            "兜底填充 pkg=$pkg 标题=${titleScroll?.currentText()?.length ?: -1} " +
                "副标题=${subScroll?.currentText()?.length ?: -1} 按钮=${buttonRow?.childCount ?: -1} " +
                "通知=${notification != null} 会话=${ctrl != null}"
        )
    }

    private fun bindControllerDirect(controller: MediaController) {
        callback?.let { runCatching { this.controller?.unregisterCallback(it) } }
        this.controller = controller
        val cb = makeControllerCallback()
        callback = cb
        runCatching { controller.registerCallback(cb) }
        updateButtonsState(controller.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    /** 只在封面真的换了才重设；allowIcon=false 时宁可留空也不换成应用图标 */
    private fun applyArt(bitmap: android.graphics.Bitmap?, pkg: String, allowIcon: Boolean) {
        val key = if (bitmap != null) "b${System.identityHashCode(bitmap)}:${bitmap.width}x${bitmap.height}"
        else "i:$pkg"
        if (key == artKey) return
        val target = artView ?: return
        if (bitmap != null) {
            target.setImageBitmap(bitmap)
            target.visibility = View.VISIBLE
            artKey = key
            // 花要拿同一张封面：播放器收起成花后，胶囊左侧那一格就是这张图
            NowArt.set(bitmap)
            // 封面换了：宿主进程那朵花也得跟着换一份缩略图过去
            runCatching {
                IslandBridge.updateConfig(context, IslandPrefs.load(context))
            }
        } else if (allowIcon) {
            runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()?.let {
                target.setImageDrawable(it)
                target.visibility = View.VISIBLE
                artKey = key
            }
        }
    }

    private fun decodeArtUri(uri: String?): android.graphics.Bitmap? {
        if (uri.isNullOrBlank()) return null
        return runCatching {
            context.contentResolver.openInputStream(android.net.Uri.parse(uri))?.use {
                android.graphics.BitmapFactory.decodeStream(it)
            }
        }.getOrNull()
    }

    private fun sessionArt(): android.graphics.Bitmap? = runCatching {
        val meta = controller?.metadata ?: return@runCatching null
        meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: decodeArtUri(meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI))
            ?: decodeArtUri(meta.getString(MediaMetadata.METADATA_KEY_ART_URI))
    }.getOrNull()

    private fun render(notification: Notification, pkg: String) {
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val artist = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val lyric = extractLyric(notification)
        contentIntent = notification.contentIntent

        val notifArt = extras.getParcelable(Notification.EXTRA_LARGE_ICON) as? android.graphics.Bitmap
            ?: extras.getParcelable(Notification.EXTRA_PICTURE) as? android.graphics.Bitmap
        // 通知里的 largeIcon 常常就是应用图标，会话里的才是真正的专辑封面 → 会话优先
        applyArt(sessionArt() ?: notifArt, pkg, allowIcon = true)

        val metaTitle = runCatching {
            controller?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        }.getOrDefault("")
        if (title.isNotBlank()) titleScroll?.setContent(title)
        else if (metaTitle.isNotBlank()) titleScroll?.setContent(metaTitle)
        val subText = lyric.ifBlank { artist }
        if (subText.isNotBlank()) subScroll?.setContent(subText)

        // 控制器的 token 没变就不要重绑：一重绑状态会短暂回到 NONE，按钮图标就会跟着来回跳
        if (controller?.packageName != pkg || controller == null) {
            runCatching { bindController(notification, pkg) }
                .onFailure { android.util.Log.d("DynamicIsland", "bindController failed: ${it.message}") }
        }
        // 三个键只画一次，之后一律由会话状态驱动，避免每次歌词更新都重排一遍按钮
        if (buttonRow?.childCount == 0) {
            runCatching { buttonsFrom(notification) }
                .onFailure { android.util.Log.d("DynamicIsland", "buttons failed: ${it.message}") }
        }
        updateButtonsState(controller?.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    fun hide() = hide(keepMessage = true)

    /**
     * 只收音乐，不撤消息行：音乐停了/通知被撤时大胶囊面板要留下来继续显示最新消息，
     * 消息行自动升到第一行，面板高度从 122 回到 58，小面板跟着上移。
     */
    private fun hideMusicOnly(reason: String = "音乐结束", manual: Boolean = false) {
        if (manual) musicRowHiddenByUser = true
        CapsuleCountdown.hideMusic()
        DockBus.musicLive = sessionStatePlaying()
        stopTick()
        cancelAutoCollapse()
        DockBus.mediaExpanded = false
        DockBus.mediaDocked = false
        resetRow(musicBlock)
        val removedTop = musicBlock?.top ?: 0
        val before = topsBeforeHidden(musicBlock)
        musicBlock?.visibility = View.GONE
        IslandTapDiag.recordEvent(context, "HIDE", "音乐行", "MediaIslandView", "原因=$reason 消息=${messageShowing}")
        // 音乐行走了但消息也没有：整扇窗必须撤掉，不能留下 58dp 空壳
        if (!messageShowing) {
            hide(keepMessage = false)
            return
        }
        afterExtraRowChanged(shrink = true)
        animateRowReflow(before, removedTop)
        callback?.let { cb -> runCatching { controller?.unregisterCallback(cb) } }
        callback = null
        controller = null
        flower?.stopSpin()
    }

    fun hide(keepMessage: Boolean) {
        IslandTapDiag.recordEvent(
            context, "HIDE", "大胶囊面板", "MediaIslandView",
            "原因=hide keepMessage=$keepMessage 消息=$messageShowing 音乐=${musicRowVisible()}"
        )
        // 音乐停了但消息还在：保留大胶囊面板，只撤音乐行
        if (messageShowing && keepMessage) {
            hideMusicOnly()
            return
        }
        // keepMessage 且还有消息时只是收音乐行，不算整块关闭；其余都是整块关闭
        if (!(messageShowing && keepMessage)) closing = true
        DockBus.holdPanelYield = false
        DockBus.bigCapsuleEntering = false
        DockBus.deferEnter = false
        clearPendingEnter()
        cancelMessageTimer()
        CapsuleCountdown.hideMusic()
        CapsuleCountdown.hideMessage(this)
        // 下载行不占小胶囊，但也不能收一次就没了：先把内容存下来，等下次展开原样挂回去
        if (downloadShowing && downloadContent != null) {
            downloadSuppressed = true
            IslandTapDiag.recordEvent(
                context, "HIDE", "下载行", "MediaIslandView",
                "随面板收起，内容留存，等展开时挂回"
            )
        }
        // 附加行一起清：通话/下载不参与小胶囊，窗口撤掉就都收干净
        callShowing = false
        downloadShowing = false
        callKey = null
        downloadKey = null
        callStartedAt = 0L
        stopCallTick()
        DockBus.callExpanded = false
        DockBus.downloadExpanded = false
        extraInAnimators.values.forEach { it.cancel() }
        extraInAnimators.clear()
        extraOutAnimators.values.forEach { it.cancel() }
        extraOutAnimators.clear()
        reflowAnimators.values.forEach { it.cancel() }
        reflowAnimators.clear()
        heightAnimator?.cancel()
        heightAnimator = null
        navShowing = false
        navKey = null
        resetRow(navRow)
        navRow?.visibility = View.GONE
        resetRow(callRow)
        resetRow(downloadRow)
        callRow?.visibility = View.GONE
        downloadRow?.visibility = View.GONE
        messageShowing = false
        tapOnMessage = false
        messageTap = null
        messageRow?.visibility = View.GONE
        DockBus.mediaMessageExpanded = false
        // 控制器还绑着时先记一次「是否真在播」：展开/收起都算有音乐，暂停才算没有
        DockBus.musicLive = sessionStatePlaying()
        // 收起时记住此刻的播放态，下一次要靠它识别「暂停 → 播放」的跃迁
        lastPlayingSeen = DockBus.musicLive
        stopTick()
        cancelAutoCollapse()
        DockBus.mediaExpanded = false
        DockBus.bigPanelHeightDp = 0
        // 播放器一旦离开花朵（收起后展开、播放结束、通知被撤），花就不能再以「音乐停靠」为由赖着
        DockBus.mediaDocked = false
        animator?.cancel()
        callback?.let { cb -> runCatching { controller?.unregisterCallback(cb) } }
        callback = null
        controller = null
        flower?.stopSpin()
        val view = root ?: return
        runCatching { wm.removeViewImmediate(view) }
        root = null
        row = null
        flower = null
        params = null
        artView = null
        titleScroll = null
        subScroll = null
        buttonRow = null
        progressBar = null
        artKey = null
        NowArt.clear()
        messageRow = null
        messageIcon = null
        messageTitle = null
        messageSub = null
        messageCount = null
        stack = null
        musicBlock = null
        callRow = null
        downloadRow = null
        navRow = null
        docked = false
        // 必须等 root/字段都清完再通知：否则小面板判高度会以为大胶囊还在，反而多让 58dp
        DockBus.onMediaLayoutChanged?.invoke()
    }

    /** 播放真的停了 / 通知被移除：把状态全清掉，下次播放可以重新弹 */
    fun dismissAll() {
        suppressed = false
        collapsed = false
        musicRowHiddenByUser = false
        lastTokenId = null
        hide(keepMessage = false)
    }

    fun destroy() {
        runCatching { LiveReserve.unobserve(liveReserveHook) }
        runCatching { ConfigWatch.unobserve(configHook) }
        reflowAnimator?.cancel()
        reflowAnimator = null
        dismissAll()
    }

    /** 有没有可以点开它的花朵：有花才允许安静地缩着 */
    /** 有落点 = 自己收着 / 本地花窗 / 宿主确实画着花（不能只看「宿主接管」开关） */
    private fun hasHome(): Boolean =
        docked || DockBus.isShowing() || IslandPrefs.hostFlowerVisible(context)

    /** 位置调整页改了配置：正在显示的胶囊立刻挪过去，不用等下一条通知 */
    fun applySnapshot(snapshot: IslandPrefs.Snapshot) {
        lastSnapshot = snapshot
        val view = root ?: return
        val p = params ?: return
        if (docked) return
        p.x = layoutX(snapshot.xDp)
        p.y = restY(snapshot.yDp)
        p.width = windowWidth(snapshot)
        applyStackWidth(snapshot)
        runCatching { wm.updateViewLayout(view, p) }
        android.util.Log.d("DynamicIsland", "media capsule moved to y=${snapshot.yDp}")
    }

    /** 大胶囊面板是否真的在屏幕上（收花/收进根窗口不算） */
    fun hasWindow(): Boolean = root != null && !docked

    /** 当前真正在显示的行，顺序就是 stack 里的顺序：通话 → 音乐 → 下载 → 消息（导航不自绘） */
    private fun visibleRowList(): List<View> {
        val list = ArrayList<View>(4)
        callRow?.takeIf { callShowing }?.let { list.add(it) }
        musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { list.add(it) }
        downloadRow?.takeIf { downloadShowing }?.let { list.add(it) }
        messageRow?.takeIf { messageShowing }?.let { list.add(it) }
        // 导航行不再自绘：高德导航信息走 Flyme 实况通知（LiveNavCapsule），
        // 所以这里刻意不把 navRow 计入可见行，堆高/错峰/回缩都不会再受它影响。
        return list
    }

    /** n 行 = n×58dp + (n-1)×6dp 间距 */
    private fun stackHeightDp(): Int {
        val n = visibleRowList().size
        return if (n == 0) 0 else n * HEIGHT_DP + (n - 1) * MESSAGE_GAP_DP
    }

    /** 间距只加在「不是第一行」的行上：中间那行被收掉后，后面的行自动贴上去 */
    private fun applyRowGaps() {
        val rows = visibleRowList()
        rows.forEachIndexed { i, v ->
            val lp = v.layoutParams as? LinearLayout.LayoutParams ?: return@forEachIndexed
            val want = if (i == 0) 0 else dp(MESSAGE_GAP_DP)
            if (lp.topMargin != want) {
                lp.topMargin = want
                v.requestLayout()
            }
        }
    }

    /** 给 InboxPanelView 的兜底：DockBus 被旧计时清零时，仍用当前在屏窗口的真实高度让位 */
    fun visibleHeightDp(): Int {
        // 退场动画（closing）期间窗口还在屏上飞，仍然要占位：
        // 以前这里直接返回 0，小面板会提前顶上来和飞出的岛重叠。
        if (!hasWindow() || docked) return 0
        val current = DockBus.bigPanelHeightDp
        if (current > 0) return current
        return stackHeightDp()
    }

    private fun musicRowVisible(): Boolean = musicBlock?.visibility == View.VISIBLE

    /**
     * 大胶囊面板内的第二行：音乐行存在时在它下面；音乐不存在时消息自己占第一行。
     * 同一时间只保留一个消息槽，后续消息直接覆盖。
     */
    fun showMessage(message: IslandMessage, count: Int, onTap: () -> Unit, durationMs: Long): Boolean {
        if (root == null || messageRow == null || params == null) return false
        // 窗口里已经有内容（音乐行或上一条消息）：这一行是「新增」，要自己走一次左入，
        // 不能直接换字了事；全新窗口的入场由整窗子弹动画负责。
        val hadContent = messageShowing || musicRowVisible()
        // 从“只有消息”的窗口恢复音乐行时，可能只把 musicBlock 设成 VISIBLE 但没填内容；
        // 在加消息行前补一次，避免音乐停在上面却是一块空黑条。
        if (musicRowVisible() &&
            (titleScroll?.currentText().isNullOrBlank() || (buttonRow?.childCount ?: 0) == 0)
        ) {
            fillMusicContentIfPossible()
        }
        messageTap = onTap
        messageShowing = true
        tapOnMessage = false
        closing = false
        // 上一帧刚开始整块收起（逐行右出）就来了新消息：把收起撤回去，别让这条消息
        // 跟着一扇正在飞走的窗一起消失。
        reviveIfCollapsing()
        // 行从「不存在」变「存在」才走左入；行已经在场时只换字，避免连发时反复从左边滑入
        val rowWasHidden = messageRow?.visibility != View.VISIBLE
        resetRow(messageRow)
        messageRow?.visibility = View.VISIBLE
        val titleText = message.title.ifBlank { message.pkg }
        val subText = message.text.ifBlank { "新消息" }
        if (hadContent && !rowWasHidden) {
            crossFadeMessageTexts(titleText, subText)
        } else {
            messageTitle?.alpha = 1f
            messageSub?.alpha = 1f
            messageTitle?.text = titleText
            messageSub?.text = subText
        }
        lastMessageShownAt = SystemClock.uptimeMillis()
        messageCount?.visibility = View.GONE
        runCatching {
            context.packageManager.getApplicationIcon(message.pkg)
        }.getOrNull()?.let { messageIcon?.setImageDrawable(it) }
        // 面板里已有内容时，这一行按「新增」口径从左侧切入
        if (hadContent && rowWasHidden) animateMessageRowIn()
        // 消息出现后，音乐侧不再自己先到点；整组统一由消息的 5s 计时触发整块收。
        cancelAutoCollapse()
        syncWindowHeight()
        DockBus.mediaMessageExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        IslandTapDiag.recordEvent(
            context, "SHOW", "大胶囊面板", "MediaIslandView",
            "消息 pkg=${message.pkg} user=${message.user} ×${count} 音乐=${musicRowVisible()} 高=${DockBus.bigPanelHeightDp}dp"
        )
        // 消息行不再用本地 Handler 计时：它必须和音乐/小面板注册到同一个
        // CapsuleCountdown 组。这样新消息取消上一轮本地计时、并把组里所有
        // action 重排到同一条 deadline，避免小面板先到点、大面板晚 477ms 才收。
        CapsuleCountdown.showMessage(
            owner = this,
            action = { hideMessage("超时") },
            duration = durationMs,
            useSession = false
        )
        return true
    }

    /**
     * 只有消息、没有音乐时，同一个大胶囊面板直接以消息行开场：
     * 不保留空的音乐行，面板高度就是 58dp。音乐随后出现时，show() 再把音乐行插到上方。
     */
    fun showMessageOnly(
        message: IslandMessage,
        count: Int,
        onTap: () -> Unit,
        durationMs: Long,
        snapshot: IslandPrefs.Snapshot,
        onEntered: (() -> Unit)? = null
    ): Boolean {
        lastSnapshot = snapshot
        // 上一轮「逐行收起」还没走完就来新消息：撤掉逐行动画，行位置复位，
        // 否则音乐行走了一半停在屏外，再入场时是半透明残影。
        if (rowExitAnimator != null) {
            rowExitAnimator?.cancel()
            rowExitAnimator = null
            resetRow(musicBlock)
            resetRow(messageRow)
        }
        // 收成花时先把这扇窗口从花展开回完整大面板；展开失败才回落旧路径。
        if (docked && !expandForMessage()) return false
        val holdPanel = root == null && onEntered != null && DockBus.smallPanelShowing
        if (holdPanel) DockBus.holdPanelYield = true
        if (root == null) {
            if (!ensureWindow(snapshot, onEntered)) {
                if (holdPanel) DockBus.holdPanelYield = false
                return false
            }
            musicBlock?.visibility = View.GONE
        }
        // 已有音乐行时不抢它的位置，直接走“音乐在上、消息在下”的同一条路径
        return showMessage(message, count, onTap, durationMs)
    }

    /**
     * 音乐行新增：窗口已经有一行消息时音乐从上面长出来，这块必须是「弹入」，
     * 不能靠 visibility GONE→VISIBLE 直接出现。
     */
    // ---------------------------------------------------------------- 附加行：下载 / 通话

    /** 行刚出现才走左入；同一 key 的原地刷新不要重播 */
    private fun animateExtraRowIn(view: View) {
        if (!CapsuleAnimator.ENABLED) {
            view.translationX = 0f
            view.alpha = 1f
            return
        }
        extraInAnimators.remove(view)?.cancel()
        val anim = CapsuleAnimator.rowEnter(
            view, dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat()
        ) { extraInAnimators.remove(view) }
        extraInAnimators[view] = anim
        anim.start()
    }

    /** 附加行要不要先建窗（只有下载/只有通话时也一样是这扇大胶囊窗口） */
    private fun ensureWindowForExtra(
        snapshot: IslandPrefs.Snapshot,
        onEntered: (() -> Unit)?
    ): Boolean {
        if (root == null) {
            // 已经收成花的时候来电话/下载：先把花的状态撤销，直接重建胶囊窗口
            if (docked) {
                if (params != null) runCatching { undock(animate = false) }
                docked = false
                collapsed = false
                DockBus.mediaDocked = false
                flower?.visibility = View.GONE
            }
            if (!ensureWindow(snapshot, onEntered)) return false
            // 没有音乐就不要留一条空黑条
            musicBlock?.visibility = View.GONE
        }
        return true
    }

    /** shrink = true：行离场后窗口变矮，用和补位同一条曲线一起收，别让行被底边裁掉 */
    private fun afterExtraRowChanged(shrink: Boolean = false) {
        syncWindowHeight(animated = shrink)
        DockBus.onMediaLayoutChanged?.invoke()
    }

    /** 下载任务：作为大胶囊的一行显示；回缩口径与音乐/消息一致，跟整块一起收 */
    fun showDownload(
        key: String,
        pkg: String,
        line1: String,
        line2: String,
        pct: Int,
        onOpen: (() -> Unit)?,
        snapshot: IslandPrefs.Snapshot = IslandPrefs.load(context),
        onCancel: (() -> Unit)? = null,
        onEntered: (() -> Unit)? = null
    ): Boolean {
        lastSnapshot = snapshot
        val prev = downloadContent
        downloadContent = DownloadContent(key, pkg, line1, line2, pct, onOpen, onCancel)
        // 换成了「另一个应用」的下载才算新事件，允许重新冒头；
        // 同一个应用从下载切到安装只是 key 变了，收起后不该再弹一次
        if (prev != null && prev.key != key && prev.pkg != pkg) downloadSuppressed = false
        if (downloadSuppressed && !downloadShowing) {
            // 用户已经把它收起来了（上滑收起，或跟着面板一起收起）：
            // 这里只更新留存内容，绝不再自己弹回来——每 500ms 的进度刷新走的就是这里。
            // 只有「重新展开」（ensureWindow → restoreDownloadIfPending）、换新任务、真正结束才会再显示。
            IslandTapDiag.recordEvent(
                context, "HIDE", "下载行", "MediaIslandView",
                "已收起，进度只更新留存（pct=$pct），等展开再挂回"
            )
            return true
        }
        val fresh = !downloadShowing
        if (!ensureWindowForExtra(snapshot, onEntered)) return false
        val rowView = downloadRow ?: return false
        downloadKey = key
        if (fresh) {
            downloadShowing = true
            resetRow(rowView)
            rowView.visibility = View.VISIBLE
            animateExtraRowIn(rowView)
        }
        downloadOpenAction = onOpen
        downloadCancelAction = onCancel
        (rowView as DownloadCapsuleRow).bind(pkg, line1, line2, pct, onOpen)
        downloadSuppressed = false
        // 下载行单独弹出时走统一回缩计时；进度刷新（fresh=false）不重启倒计时，
        // 否则 500ms 一次的刷新会把 3s 计时一直顶回去，永远收不掉
        if (fresh) scheduleAutoCollapse()
        DockBus.downloadExpanded = true
        // 记下落位现场：真机再出现「弹太高」时，能一眼看出是横屏口径还是设置值没生效
        IslandTapDiag.recordEvent(
            context, "SHOW", "下载行落位", "MediaIslandView",
            "y=${params?.y ?: -1} 设置=${snapshot.yDp}dp 横屏=${IslandLayout.isLandscape(context)} " +
                "实况让位=${LiveReserve.px(context)}"
        )
        IslandTapDiag.recordEvent(
            context, "SHOW", "下载行", "MediaIslandView",
            "key=$key pct=$pct 高=${stackHeightDp()}dp"
        )
        afterExtraRowChanged()
        return true
    }

    /** 同一个下载的进度刷新：只换文字和进度条，不重建行 */
    fun updateDownload(key: String, line1: String?, line2: String?, pct: Int) {
        if (!downloadShowing || key != downloadKey) return
        (downloadRow as? DownloadCapsuleRow)?.update(line1, line2, pct)
    }

    /** 面板重新展开时，把「收起时留存」的下载行挂回去（不重新发通知、不等下一次 tick） */
    private fun restoreDownloadIfPending() {
        if (!downloadSuppressed) return
        val c = downloadContent ?: return
        val row = downloadRow ?: return
        if (root == null || downloadShowing) return
        downloadSuppressed = false
        downloadShowing = true
        downloadKey = c.key
        resetRow(row)
        row.visibility = View.VISIBLE
        (row as DownloadCapsuleRow).bind(c.pkg, c.line1, c.line2, c.pct, c.onOpen)
        downloadOpenAction = c.onOpen
        downloadCancelAction = c.onCancel
        DockBus.downloadExpanded = true
        IslandTapDiag.recordEvent(
            context, "SHOW", "下载行", "MediaIslandView",
            "展开后挂回下载行 key=${c.key} pct=${c.pct} 高=${stackHeightDp()}dp"
        )
        afterExtraRowChanged()
        scheduleAutoCollapse()
    }

    /**
     * keep=true：上滑把它收起，但内容留着，下次展开面板原样挂回；
     * keep=false：真正结束（完成转消息 / 横滑取消下载 / 通知消失），留存一起清掉。
     */
    fun hideDownload(reason: String = "结束", keep: Boolean = false) {
        if (!keep) {
            downloadContent = null
            downloadSuppressed = false
        } else {
            downloadSuppressed = true
        }
        if (!downloadShowing) return
        IslandTapDiag.recordEvent(context, "HIDE", "下载行", "MediaIslandView", "原因=$reason")
        val row = downloadRow
        val removedTop = row?.top ?: 0
        val before = topsBeforeHidden(row)
        flyExtraRowOut(row) {
            downloadShowing = false
            downloadKey = null
            DockBus.downloadExpanded = false
            row?.let { resetRow(it); it.visibility = View.GONE }
            if (visibleRowList().isEmpty()) {
                hide(keepMessage = false)
            } else {
                // 补位动画跑完再收窗口高度，避免下面的行被窗口底边裁掉
                afterExtraRowChanged(shrink = true)
                animateRowReflow(before, removedTop)
            }
        }
    }

    /** 导航：作为大胶囊的一行（不进小胶囊），自动常驻，只在读到结束态/通知消失时收 */
    /**
     * 导航行已停用：导航信息改由 Flyme 实况通知承载（LiveNavCapsule）。
     * 保留这个入口只为兼容旧调用，永远不把行挂到自绘面板上。
     */
    fun showNav(
        key: String,
        pkg: String,
        line1: String,
        line2: String,
        pct: Int,
        onOpen: (() -> Unit)?
    ): Boolean {
        IslandTapDiag.recordEvent(
            context, "HIDE", "导航行", "MediaIslandView",
            "自绘导航行已停用，改走实况：$line1 / $line2"
        )
        return false
    }

    fun updateNav(key: String, line1: String?, line2: String?, pct: Int) {
        if (!navShowing || key != navKey) return
        (navRow as? NavCapsuleRow)?.update(line1, line2, pct)
    }

    fun hideNav(reason: String = "结束") {
        if (!navShowing) return
        IslandTapDiag.recordEvent(context, "HIDE", "导航行", "MediaIslandView", "原因=$reason")
        val row = navRow
        val removedTop = row?.top ?: 0
        val before = topsBeforeHidden(row)
        flyExtraRowOut(row) {
            navShowing = false
            navKey = null
            row?.let { resetRow(it); it.visibility = View.GONE }
            if (visibleRowList().isEmpty()) {
                hide(keepMessage = false)
            } else {
                afterExtraRowChanged(shrink = true)
                animateRowReflow(before, removedTop)
            }
        }
    }

    fun isNavShowing(): Boolean = navShowing

    /** 通话：响铃 / 通话中都是大胶囊里的一行，同样常驻 */
    fun showCall(
        key: String,
        pkg: String,
        caller: String,
        status: String,
        canAnswer: Boolean,
        canEnd: Boolean,
        answered: Boolean,
        onAnswer: (() -> Unit)?,
        onEnd: (() -> Unit)?,
        onOpen: (() -> Unit)?,
        onSpeaker: (() -> Unit)? = null,
        snapshot: IslandPrefs.Snapshot = IslandPrefs.load(context),
        onEntered: (() -> Unit)? = null
    ): Boolean {
        lastSnapshot = snapshot
        val fresh = !callShowing
        if (fresh) callSpeakerOn = false
        if (!ensureWindowForExtra(snapshot, onEntered)) return false
        val rowView = callRow ?: return false
        callKey = key
        if (fresh) {
            callShowing = true
            resetRow(rowView)
            rowView.visibility = View.VISIBLE
            animateExtraRowIn(rowView)
        }
        // 第一次进来就接通（例如从花展开时已经在通话）：计时从此刻起，别用 0 当起点算出天文数字
        if (answered && callStartedAt == 0L) {
            callStartedAt = android.os.SystemClock.elapsedRealtime()
        }
        callBaseSub = if (answered && status.matches(Regex("[0-9:：\\s]+"))) "通话中" else status
        callOpenAction = onOpen
        callEndAction = onEnd
        callSpeakerAction = onSpeaker
        (rowView as CallCapsuleRow).bind(
            pkg = pkg,
            caller = caller,
            status = status,
            canAnswer = canAnswer,
            canEnd = canEnd,
            timer = if (answered) callTimerText(status) else null,
            onAnswer = onAnswer,
            onEnd = onEnd,
            onOpen = onOpen,
            speakerOn = callSpeakerOn,
            onToggleSpeaker = { toggleCallSpeaker() }
        )
        if (answered) startCallTick() else stopCallTick()
        cancelAutoCollapse()
        DockBus.callExpanded = true
        IslandTapDiag.recordEvent(
            context, "SHOW", "通话行", "MediaIslandView",
            "key=$key 已接通=$answered 高=${stackHeightDp()}dp"
        )
        afterExtraRowChanged()
        return true
    }

    /**
     * 通话中切换「听筒 ⇄ 免提」。
     *
     * 三层按可靠性从高到低：
     *  1. 通知自带的「免提/扬声器」Action —— 那是通话界面自己的按钮，点它路由一定跟着变；
     *  2. AudioSystem.setForceUse(FOR_COMMUNICATION, FORCE_SPEAKER) —— 老的全局路由开关，
     *     普通应用进程会被非 SDK 限制挡掉，SystemUI/系统上下文里才有效（做了反射兜底）；
     *  3. AudioManager：setCommunicationDevice → setSpeakerphoneOn。
     *
     * Android 12 起「改别人正在进行的通话路由」被系统收紧了，普通应用调 2/3 常常直接无效
     * （返回 false 或读回不变），所以第 1 条才是主力，后面两条只是尽力而为。
     */
    private fun toggleCallSpeaker() {
        val target = !callSpeakerOn
        // ① 通知自带免提钮：直接点，最可靠
        val action = callSpeakerAction
        if (action != null) {
            runCatching { action() }
            callSpeakerOn = target
            (callRow as? CallCapsuleRow)?.setSpeakerOn(target)
            IslandTapDiag.recordEvent(
                context, "CLICK", "通话行", "MediaIslandView",
                "免提 → ${if (target) "开" else "关"}｜方式=通知自带动作"
            )
            return
        }
        // ② 先让系统上下文（钩子进程）去改全局路由：只有那边的
        //    AudioSystem.setForceUse(FOR_COMMUNICATION) 才覆盖得了正在进行的电话
        runCatching { IslandBridge.callSpeaker(context, target) }
        // ③ 本进程再兜底试一遍（多半无效，但某些 ROM 允许，且能把经过写进诊断）
        val detail = CallAudioRoute.apply(context, target)
        callSpeakerOn = target
        (callRow as? CallCapsuleRow)?.setSpeakerOn(target)
        IslandTapDiag.recordEvent(
            context, "CLICK", "通话行", "MediaIslandView",
            "免提 → ${if (target) "开" else "关"}｜系统侧已请求｜本进程=$detail"
        )
    }

    fun hideCall(reason: String = "结束") {
        if (!callShowing) return
        IslandTapDiag.recordEvent(context, "HIDE", "通话行", "MediaIslandView", "原因=$reason")
        val row = callRow
        val removedTop = row?.top ?: 0
        val before = topsBeforeHidden(row)
        flyExtraRowOut(row) {
            callShowing = false
            callKey = null
            callSpeakerOn = false
            callSpeakerAction = null
            (row as? CallCapsuleRow)?.setSpeakerOn(false)
            stopCallTick()
            callStartedAt = 0L
            DockBus.callExpanded = false
            row?.let { resetRow(it); it.visibility = View.GONE }
            if (visibleRowList().isEmpty()) {
                hide(keepMessage = false)
            } else {
                afterExtraRowChanged(shrink = true)
                animateRowReflow(before, removedTop)
            }
        }
    }

    /**
     * 附加行退场：还有别的行在时，按「逐行右出」同一口径飞出去（230ms）再摘行；
     * 已经是最后一行就直接走 hide()（和音乐行收尾一致，窗口整体撤掉不空闪）。
     * 刚被横滑飞出去的行（位移已在屏外/透明度已到 0）不再重飞。
     */
    private fun flyExtraRowOut(row: View?, done: () -> Unit) {
        if (row == null || !CapsuleAnimator.ENABLED ||
            row.alpha <= 0.01f || abs(row.translationX) > screenW() / 2f
        ) {
            done()
            return
        }
        extraOutAnimators.remove(row)?.cancel()
        var fired = false
        val anim = CapsuleAnimator.rowsOutRight(
            listOf(row), baseDelayMs = 0L, toX = screenW().toFloat()
        ) {
            extraOutAnimators.remove(row)
            if (!fired) { fired = true; done() }
        }
        extraOutAnimators[row] = anim
        anim.start()
    }

    fun isCallShowing(): Boolean = callShowing

    fun isDownloadShowing(): Boolean = downloadShowing

    private fun callTimerText(status: String): String {
        val sec = ((android.os.SystemClock.elapsedRealtime() - callStartedAt) / 1000).toInt()
        return "%s · %02d:%02d".format(status, sec / 60, sec % 60)
    }

    private fun startCallTick() {
        if (callStartedAt == 0L) callStartedAt = android.os.SystemClock.elapsedRealtime()
        if (callTimerRunnable != null) return
        val r = object : Runnable {
            override fun run() {
                if (!callShowing) return
                (callRow as? CallCapsuleRow)?.setTimer(callTimerText(callBaseSub))
                handler.postDelayed(this, 1000L)
            }
        }
        callTimerRunnable = r
        handler.postDelayed(r, 1000L)
    }

    private fun stopCallTick() {
        callTimerRunnable?.let { handler.removeCallbacks(it) }
        callTimerRunnable = null
    }

    private fun animateMusicRowIn() {
        val rowView = musicBlock ?: return
        musicRowAnimator?.cancel()
        musicRowAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        // 起跑点 = 自身宽度再往外 16dp，和小面板 animateRowsInFromLeft 同一口径
        musicRowAnimator = CapsuleAnimator.rowEnter(rowView, dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat()) {
            musicRowAnimator = null
        }
        musicRowAnimator?.start()
    }

    /**
     * 消息行新增：整行从左侧滑入 + alpha 0→0.12→0.72→1，时长与大胶囊入场一致，
     * 让「大胶囊新增效果」在窗口已经存在时也看得见。
     */
    /**
     * 消息行换字：行本身不动，只把标题/正文短促压暗 → 换字 → 回亮。
     * 连发时用它替代「重新左入」，否则行会被反复拽回左边，看起来一直在闪。
     */
    private fun crossFadeMessageTexts(title: String, sub: String) {
        val t = messageTitle
        val s = messageSub
        if (t == null) return
        if (!CapsuleAnimator.ENABLED) {
            t.text = title
            s?.text = sub
            t.alpha = 1f
            s?.alpha = 1f
            return
        }
        t.animate().cancel()
        s?.animate()?.cancel()
        val out = 90L
        val back = 110L
        t.animate().alpha(0.2f).setDuration(out)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                t.text = title
                s?.text = sub
                t.animate().alpha(1f).setDuration(back).start()
                s?.animate()?.alpha(1f)?.setDuration(back)?.start()
            }.start()
        if (s != null && s !== t) {
            s.animate().alpha(0.2f).setDuration(out)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    /**
     * 整块收起刚开始（逐行右出、还没摘窗）时收到新消息：撤销这次收起。
     * 超过退场动画时长就不再硬拉回来（已经飞远），交由业务重新建窗更自然。
     */
    private fun reviveIfCollapsing(): Boolean {
        // 撞到绝对上限的那一次收起不许撤销，否则消息连着来就永远收不掉
        if (CapsuleCountdown.lastFireAtHardCap) return false
        if (!closing && !collapsed) return false
        if (jumpExit) return false
        if (root == null || params == null) return false
        if (collapseAt == 0L) return false
        if (SystemClock.uptimeMillis() - collapseAt > CapsuleSwipe.EXIT_MS + 120L) return false
        rowExitAnimator?.cancel()
        rowExitAnimator = null
        exitAnimator?.cancel()
        exitAnimator = null
        closing = false
        collapsed = false
        manuallyCollapsed = false
        root?.animate()?.cancel()
        root?.alpha = 1f
        root?.translationX = 0f
        root?.translationY = 0f
        visibleRowList().forEach { v ->
            v.animate().cancel()
            v.alpha = 1f
            v.translationX = 0f
            v.translationY = 0f
        }
        collapseAt = 0L
        IslandTapDiag.recordEvent(
            context, "SHOW", "大胶囊面板", "MediaIslandView",
            "新消息到达，撤销本次收起"
        )
        return true
    }

    private fun animateMessageRowIn() {
        val rowView = messageRow ?: return
        messageRowAnimator?.cancel()
        messageRowAnimator = null
        if (!CapsuleAnimator.ENABLED) {
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        // 与大胶囊音乐行同一条入场曲线、同一个起跑点
        messageRowAnimator = CapsuleAnimator.rowEnter(rowView, dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat()) {
            messageRowAnimator = null
        }
        messageRowAnimator?.start()
    }

    private fun startMessageTimer(durationMs: Long) {
        cancelMessageTimer()
        val r = Runnable { hideMessage("超时") }
        IslandTapDiag.recordEvent(
            context, "TIMER", "消息行", "MediaIslandView",
            "从现在起 ${durationMs.coerceIn(1000L, 10_000L)}ms 后收消息"
        )
        messageHideRunnable = r
        handler.postDelayed(r, durationMs.coerceIn(1000L, 10_000L))
    }

    private fun cancelMessageTimer() {
        messageHideRunnable?.let { handler.removeCallbacks(it) }
        messageHideRunnable = null
    }

    /**
     * 自动超时 = 整块大面板收掉，不能只把消息行 GONE 后留下 58dp 音乐壳；
     * 手动点掉/删除消息 = 只收消息行，音乐保留并重新起自己的回缩计时。
     */
    fun hideMessage(reason: String = "手动") {
        if (!messageShowing) return
        if (reason == "超时") {
            // 通话/下载是常驻行：它们还在时不能整块收，只把消息行自己收掉
            if (blocksAutoCollapse()) {
                IslandTapDiag.recordEvent(
                    context, "HIDE", "消息行", "MediaIslandView",
                    "超时但常驻行=${blockingLabels()} 在，只收消息行"
                )
            } else {
                // 122dp / 58dp 都一次回到 0，音乐一起收进花里
                collapse()
                return
            }
        }
        cancelMessageTimer()
        IslandTapDiag.recordEvent(
            context, "HIDE", "消息行", "MediaIslandView",
            "原因=$reason 音乐=${musicRowVisible()}"
        )
        val removedTop = messageRow?.top ?: 0
        val before = topsBeforeHidden(messageRow)
        messageShowing = false
        tapOnMessage = false
        messageTap = null
        resetRow(messageRow)
        messageRow?.visibility = View.GONE
        CapsuleCountdown.hideMessage(this)
        // 没有音乐时，大胶囊面板只剩一条空壳；直接撤窗，让下方小面板回到基准位
        if (!musicRowVisible()) {
            hide(keepMessage = false)
            return
        }
        afterExtraRowChanged(shrink = true)
        DockBus.mediaMessageExpanded = false
        animateRowReflow(before, removedTop)
        // 手动删掉消息后音乐不能永久停在 58dp：重新给音乐排一轮回缩
        scheduleAutoCollapse()
    }

    fun isMessageShowing(): Boolean = messageShowing

    /**
     * 大胶囊面板总高：只有音乐/只有消息都是 58dp；音乐+消息是 58+6+58=122dp。
     * 高度真正落到 WindowManager 上，同时把当前高度写进 DockBus，让小胶囊面板按实测高度让位。
     *
     * animated = true 只用在「行离场、面板变矮」时：窗口底边和下面各行的上滑补位
     * 走同一条 190ms 曲线，边动边收，行不会先跑到窗口外面被裁一条直边。
     * 变高（新增行）永远瞬时——那时不存在越界问题。
     */
    private fun syncWindowHeight(animated: Boolean = false) {
        val music = musicRowVisible()
        // 行数不再只有 1/2：音乐 + 消息 + 下载 + 通话都可能同时存在
        val targetDp = stackHeightDp().coerceAtLeast(if (music || messageShowing) HEIGHT_DP else 0)
        val target = dp(targetDp) + 2 * slackPx()
        applyRowGaps()
        DockBus.bigPanelHeightDp = targetDp
        // 只有音乐行在时才算「音乐展开」；纯消息面板不要再让旧宿主消息按 68dp 让位
        DockBus.mediaExpanded = music
        val p = params ?: return
        if (p.height == target) return
        if (!animated || !CapsuleAnimator.ENABLED || target > p.height) {
            heightAnimator?.cancel()
            heightAnimator = null
            p.height = target
            root?.let { runCatching { wm.updateViewLayout(it, p) } }
            return
        }
        // 变矮：从当前高度平滑收到目标高度，曲线/时长和 shrinkY 让位、补位位移一致
        val from = p.height
        heightAnimator?.cancel()
        val anim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CapsuleSwipe.Y_SHIFT_MS
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val f = (a.animatedValue as Float).coerceIn(0f, 1f)
                p.height = (from + (target - from) * f).toInt().coerceAtLeast(dp(1))
                root?.let { runCatching { wm.updateViewLayout(it, p) } }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    heightAnimator = null
                    p.height = target
                    root?.let { runCatching { wm.updateViewLayout(it, p) } }
                }
            })
        }
        heightAnimator = anim
        anim.start()
    }

    /** 收成花之后窗口已经从屏幕撤掉（root 为空），但「收着」也算在显示，否则轮询会把它又弹回来 */
    fun isShowing(pkg: String?): Boolean =
        (root != null || docked || collapsed) && (pkg == null || pkg == currentPkg)

    /** 当前胶囊挂的播放器包名，供会话监听比对 */
    fun currentPackage(): String? = currentPkg.takeIf { it.isNotEmpty() }

    /** 通知被系统移除时用它判断是不是这条媒体通知没了 */
    fun matchesPkg(pkg: String): Boolean = currentPkg == pkg

    /** 播放结束 / 通知被移除：胶囊和花朵一起收掉，别留一朵空花 */
    fun dismissFor(pkg: String) {
        if (currentPkg != pkg) return
        // 只收掉这一扇窗，不把「已收起 / 会话未知」的状态清空。
        // 以前这里走 dismissAll()：它把 collapsed 置 false、lastTokenId 清 null，
        // 播放器「先撤通知再发通知」刷新时，下一次 show() 就把它当成全新会话重建胶囊 ——
        // 3s 计时刚收掉，0.2s 后又被自己的刷新弹回来，就是那个无限自弹循环。
        dismissedPkg = pkg
        hide(keepMessage = false)
        DockBus.mediaTap = null
        DockBus.setBadge(IslandInbox.size)
        if (IslandInbox.size == 0) DockBus.remove()
        IslandTapDiag.recordEvent(
            context, "HIDE", "大胶囊面板", "MediaIslandView",
            "dismissFor($pkg) 只收窗，保留 collapsed 与 lastTokenId"
        )
    }

    // ---------------------------------------------------------------- 窗口

    private fun targetWidth(snapshot: IslandPrefs.Snapshot): Int {
        val screenWidth = context.resources.displayMetrics.widthPixels
        return (screenWidth * (snapshot.widthPercent.coerceIn(60, 100) / 100f))
            .toInt()
            .coerceAtMost(dp(MAX_CAPSULE_DP))
    }

    /** 音乐岛窗口内的第二行：新消息大胶囊。和音乐共用 root/stack，但保留独立的点击目标 */
    /**
     * 大胶囊 / 消息行的底色。
     * 开了「胶囊磨砂」且拿到背景快照时，用形状裁切的磨砂背景（只糊胶囊内部）；
     * 否则退回原来那块 #F20A0A0C 纯色。
     */
    private fun applyCapsuleBackground(view: View, radiusPx: Float) {
        if (!GlassStyle.enabled(context)) {
            view.background = GradientDrawable().apply {
                setColor(Color.parseColor(CAPSULE_BG))
                cornerRadius = radiusPx
                setStroke(dp(1), Color.parseColor(CAPSULE_STROKE))
            }
            return
        }
        // 快照没就绪时 GlassPillDrawable 自己画纯色兜底，就绪后自动换成磨砂；
        // 之前在这里判断"快照就绪"才挂，冷启动那一刻会就地固化成纯黑，再也回不来。
        view.background = GlassPillDrawable(
            host = view,
            fallbackColor = Color.parseColor(CAPSULE_BG),
            tintColor = Color.parseColor("#A60A0A0C"),
            strokeColor = Color.parseColor(CAPSULE_STROKE),
            strokeWidth = dp(1)
        )
    }

    private fun buildMessageRow(): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 和音乐岛同一套内边距：左侧图/封面对齐，右侧留一个轻量箭头
            setPadding(dp(10), dp(7), dp(6), dp(7))
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(HEIGHT_DP)
            ).apply { topMargin = dp(MESSAGE_GAP_DP) }
            visibility = View.GONE
            // 点击统一交给外层 container 做命中判断；否则子 View 会吃掉手势，
            // 消息胶囊就既不能滑动，也只能靠它自己的 OnClick 抢事件。
            isClickable = false
        }
        applyCapsuleBackground(row, dp(HEIGHT_DP) / 2f)

        val icon = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(10) }
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1FFFFFFF"))
                cornerRadius = dp(32) / 2f
            }
            clipToOutline = true
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val msgTitle = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = CAPSULE_TITLE_SP
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val msgSub = TextView(context).apply {
            setTextColor(Color.parseColor("#B3FFFFFF"))
            textSize = CAPSULE_SUB_SP
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        texts.addView(msgTitle)
        texts.addView(msgSub)

        val count = TextView(context).apply {
            setTextColor(Color.parseColor("#C3D0DF"))
            textSize = 11f
            setPadding(dp(4), 0, dp(3), 0)
            // 大胶囊不是队列，只展示最新一条；不再显示 ×N
            visibility = View.GONE
        }
        // 右侧不再画 › 箭头

        row.addView(icon)
        row.addView(texts)
        row.addView(count)
        messageIcon = icon
        messageTitle = msgTitle
        messageSub = msgSub
        messageCount = count
        return row
    }

    private fun ensureWindow(
        snapshot: IslandPrefs.Snapshot = IslandPrefs.load(context),
        onEntered: (() -> Unit)? = null
    ): Boolean {
        // 横屏游戏里不开面板（宿主广播过来的状态，App 自己拿不到前台包名）
        if (GameGuard.isSuppressed()) return false
        if (root != null) {
            params?.let { p ->
                if (!docked) {
                    p.x = layoutX(snapshot.xDp)
                    p.y = restY(snapshot.yDp)
                    p.width = windowWidth(lastSnapshot)
                    applyStackWidth(snapshot)
                    runCatching { wm.updateViewLayout(root, p) }
                }
            }
            return true
        }

        // 外层只是透明父容器：音乐胶囊和消息胶囊各自成粒，不能再用一块黑底把它们包成一个。
        val container = FrameLayout(context).apply {
            background = null
            elevation = 0f
            // 两行各自跟手时会互相借位，不能把超出自身边界的位移裁掉
            clipChildren = false
            clipToPadding = false
        }

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(6), dp(7))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val art = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(ART_DP), dp(ART_DP))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        art.background = GradientDrawable().apply {
            setColor(Color.parseColor("#1FFFFFFF"))
            cornerRadius = dp(ART_DP) / 2f
        }
        art.clipToOutline = true

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(6), 0)
        }

        val title = ScrollingText(context).apply {
            textSizeSp = CAPSULE_TITLE_SP
            textColorInt = Color.WHITE
            bold = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(20)
            )
        }
        val sub = ScrollingText(context).apply {
            textSizeSp = CAPSULE_SUB_SP
            textColorInt = Color.parseColor("#B3FFFFFF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(16)
            )
        }

        textColumn.addView(title)
        textColumn.addView(sub)

        val rowButtons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        inner.addView(art)
        inner.addView(textColumn)
        inner.addView(rowButtons)

        val dockFlower = FlowerView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(DOCK_DP), dp(DOCK_DP), Gravity.CENTER)
            visibility = View.GONE
        }

        val seek = android.widget.SeekBar(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).apply {
                gravity = Gravity.BOTTOM
                leftMargin = dp(26)
                rightMargin = dp(26)
                bottomMargin = dp(2)
            }
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#FF5AC8FA"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
            thumb = null
            splitTrack = false
            setPadding(0, 0, 0, 0)
            minimumHeight = 0
            minimumWidth = 0
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, value: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {
                    seeking = true
                    seekTargetMs = -1L
                    capsuleTouchDown()
                }
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    val total = effectiveDurationMs()
                    val progress = sb?.progress ?: 0
                    val maxValue = sb?.max?.coerceAtLeast(1) ?: 1
                    if (total <= 0) {
                        IslandTapDiag.recordEvent(
                            context, "SEEK", "音乐进度", "MediaIslandView",
                            "时长未知，忽略拖动 progress=$progress 控制器=${controller?.packageName ?: "无"}"
                        )
                        capsuleTouchUp()
                        seeking = false
                        return
                    }
                    val target = total * progress / maxValue
                    refreshControllerForSeek()
                    val controls = controller?.transportControls
                    val hasSeekAction = runCatching {
                        controller?.playbackState?.actions?.and(
                            android.media.session.PlaybackState.ACTION_SEEK_TO
                        ) != 0L
                    }.getOrDefault(false)
                    // seekTo() 不抛异常不等于播放器真支持：番茄畅听不声明 ACTION_SEEK_TO，
                    // 以前这里记“结果=true”并先画目标位置，松手 1.2 秒后必回弹。
                    val ok = controls != null && hasSeekAction &&
                        runCatching { controls.seekTo(target) }.isSuccess
                    if (ok) {
                        seekTargetMs = target
                        seekTargetAt = SystemClock.elapsedRealtime()
                    } else {
                        seekTargetMs = -1L
                    }
                    IslandTapDiag.recordEvent(
                        context, "SEEK", "音乐进度", "MediaIslandView",
                        "目标=${target}ms 时长=${total}ms 控制器=${controller?.packageName ?: "无"} " +
                            "支持seek=$hasSeekAction 结果=$ok"
                    )
                    // 拖完进度条也重置回缩倒计时
                    capsuleTouchUp()
                    Log.d(TAG, "seek to $target / $total controller=${controller?.packageName}")
                    seeking = false
                }
            })
        }

        // 音乐行 + 消息行共用外层 container；musicBlock 仍然保持 58dp 的原有布局，
        // 消息行只作为 stack 的第二项，存在时整窗高度从 58 变成 122。
        val musicBlock = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(HEIGHT_DP)
            )
            clipToOutline = true
            elevation = dp(22).toFloat()
        }
        applyCapsuleBackground(musicBlock, dp(HEIGHT_DP) / 2f)
        musicBlock.addView(inner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        musicBlock.addView(seek)
        musicBlock.addView(dockFlower)

        val msgRow = buildMessageRow()
        val rootStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            clipChildren = false
            clipToPadding = false
        }
        val nvRow = NavCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(MESSAGE_GAP_DP)
            }
        }
        val dlRow = DownloadCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(MESSAGE_GAP_DP)
            }
        }
        val cRow = CallCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(MESSAGE_GAP_DP)
            }
        }
        // 竖排顺序：通话行（最高优先级）→ 音乐岛 → 下载行 → 消息行 → 导航行
        rootStack.addView(cRow)
        rootStack.addView(musicBlock)
        rootStack.addView(dlRow)
        rootStack.addView(msgRow)
        rootStack.addView(nvRow)
        callRow = cRow
        downloadRow = dlRow
        navRow = nvRow
        container.addView(rootStack, FrameLayout.LayoutParams(
            targetWidth(snapshot),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = slackPx() })


        val p = WindowManager.LayoutParams(
            windowWidth(snapshot),
            dp(HEIGHT_DP) + 2 * slackPx(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // 子弹入场：窗口先建在屏幕左侧外，避免第一帧在目标位闪一下
            val targetX = layoutX(snapshot.xDp)
            x = if (CapsuleAnimator.ENABLED) {
                targetX - context.resources.displayMetrics.widthPixels
            } else {
                targetX
            }
            y = restY(snapshot.yDp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
            }
        }

        val ok = runCatching { wm.addView(container, p) }.isSuccess
        if (!ok) return false
        // 磨砂要一张"不带自己"的背景快照：面板一露头就补拍，晚了会把自己拍进去
        if (GlassStyle.enabled(context)) runCatching { GlassSnapshot.ensureFresh(context) }
        ConfigWatch.observe(context, configHook)
        closing = false
        DockBus.mediaExpanded = true
        // 新窗口先发布 58dp：小面板可能在 showFromSession/showMessage 之前就已经显示，
        // 不能等 syncWindowHeight 才第一次写高度，否则它会和音乐岛同 y。
        DockBus.bigPanelHeightDp = HEIGHT_DP
        DockBus.musicLive = sessionStatePlaying()
        DockBus.remove()
        // 音乐重新展开：只撤「只有音乐」的那一份；队列里还有消息就把角标推回去，
        // 不能一律 -1，否则宿主会把消息花一起 hideAll。
        if (IslandPrefs.hostInjected(context)) {
            IslandBridge.hostFlower(context, if (IslandInbox.size > 0) IslandInbox.size else -1)
        }
        DockBus.onMediaLayoutChanged?.invoke()

        // 点胶囊主体（非按键）：跳进对应播放器；上滑回缩、左右滑关闭在手势里处理
        container.setOnClickListener {
            if (messageShowing && tapOnMessage) {
                messageTap?.invoke()
            } else if (!docked) {
                launchApp()
            }
        }
        attachSwipeDismiss(container, p)

        DockBus.mediaDocked = false
        startTick()
        root = container
        IslandTouchRegion.attach(container)
        stack = rootStack
        this.musicBlock = musicBlock
        messageRow = msgRow
        row = inner
        flower = dockFlower
        params = p
        background = musicBlock.background as? GradientDrawable
        progressBar = seek
        artView = art
        titleScroll = title
        subScroll = sub
        buttonRow = rowButtons
        docked = false
        // 展开（点花 / 新消息 / 手动拉出）：把上次收起的下载行按留存内容挂回来
        restoreDownloadIfPending()

        // 先渲染再弹出：磨砂快照还没到手时，先把窗口藏住，等快照就绪再播入场动画；
        // 超过 READY_WAIT_MS 仍没就绪（root 截屏慢 / 不可用）就直接纯色兜底弹出，不堵队列。
        val holdGlass = GlassStyle.enabled(context) &&
            !GlassSnapshot.unavailable && !GlassSnapshot.ready()
        if (holdGlass) container.visibility = View.INVISIBLE

        var revealed = false
        var timeout: Runnable? = null
        var reveal: Runnable? = null
        timeout = Runnable { reveal?.run() }
        reveal = Runnable {
            if (revealed) return@Runnable
            revealed = true
            runCatching { handler.removeCallbacks(timeout) }
            container.visibility = View.VISIBLE
            startEnterAnimation(container, p, inner, snapshot, onEntered)
        }

        if (holdGlass) {
            GlassSnapshot.onReady { reveal?.let { handler.post(it) } }
            handler.postDelayed(timeout!!, GlassStyle.READY_WAIT_MS)
        } else {
            reveal!!.run()
        }
        return true
    }

    /**
     * 子弹入场：窗口从左侧屏外切到目标位，alpha 0→0.12→0.72→1；
     * 到位后内容做一次轻微果冻。
     * 如果小胶囊列表正在屏幕上，先让它向下让位（190ms），再开始大胶囊入场。
     */
    private fun startEnterAnimation(
        view: View,
        p: WindowManager.LayoutParams,
        content: View,
        snapshot: IslandPrefs.Snapshot,
        onEntered: (() -> Unit)? = null
    ) {
        enterAnimator?.cancel()
        enterContentView = content
        val targetX = layoutX(snapshot.xDp)
        val fromX = if (CapsuleAnimator.ENABLED) {
            targetX - context.resources.displayMetrics.widthPixels
        } else {
            targetX
        }
        if (CapsuleAnimator.ENABLED) {
            p.x = fromX
            view.alpha = 0f
            runCatching { wm.updateViewLayout(view, p) }
        }
        val start: () -> Unit = {
            if (root !== view || view.parent == null) {
                DockBus.holdPanelYield = false
                DockBus.bigCapsuleEntering = false
                enterContentView = null
            } else {
                DockBus.bigCapsuleEntering = true
                enterAnimator = CapsuleAnimator.bulletIn(
                    view = view,
                    p = p,
                    fromX = fromX,
                    toX = targetX,
                    onFrame = { runCatching { wm.updateViewLayout(view, p) } },
                    onEnd = {
                        content.scaleX = 1f
                        content.scaleY = 1f
                        enterAnimator = CapsuleAnimator.jelly(content) {
                            enterContentView = null
                            DockBus.bigCapsuleEntering = false
                            // 大胶囊先落位，随后才让下方小胶囊新增行
                            DockBus.holdPanelYield = false
                            // 入场期间小面板的让位被冻结过：这里补一次布局通知，
                            // 让它按最终高度对齐，否则会出现「胶囊没下移」。
                            DockBus.onMediaLayoutChanged?.invoke()
                            onEntered?.let { handler.post { it() } }
                        }
                        enterAnimator?.start()
                    }
                )
                enterAnimator?.start()
            }
        }
        // 面板已经展开时的口径是「小胶囊下移 → 大胶囊入场 → 小胶囊新增」，
        // 窗口先建好停在屏外，等让位动画放行再真正起步。
        if (DockBus.deferEnter) {
            DockBus.deferEnter = false
            pendingEnterStart = start
            pendingEnterView = view
            handler.removeCallbacks(enterWatchdog)
            handler.postDelayed(enterWatchdog, 420L)
            return
        }
        start()
    }

    /** 让位动画结束（或超时兜底）：放行被压住的大胶囊入场 */
    fun startDeferredEnter() {
        val s = pendingEnterStart
        val v = pendingEnterView
        clearPendingEnter()
        if (s != null && v != null && v.parent != null) {
            s.invoke()
        } else {
            // 窗口已经被撤掉了：不能起跑，把冻结的让位一并松开
            DockBus.holdPanelYield = false
            DockBus.bigCapsuleEntering = false
        }
    }

    private fun clearPendingEnter() {
        pendingEnterStart = null
        pendingEnterView = null
        handler.removeCallbacks(enterWatchdog)
    }

    /** 没人放行也不能让大胶囊一直停在屏外 */
    private val enterWatchdog = Runnable {
        IslandTapDiag.recordEvent(
            context, "ENTER", "大胶囊面板", "MediaIslandView",
            "让位放行超时，兜底起跑"
        )
        startDeferredEnter()
    }

    /** 退场：向右飞出屏幕，同时 1→0.7→0.16→0 淡出 */
    private fun fadeOutCapsule(
        view: View,
        p: WindowManager.LayoutParams,
        onEnd: () -> Unit
    ) {
        exitAnimator?.cancel()
        if (view.parent == null || view.alpha <= 0.05f) {
            onEnd()
            return
        }
        val fromX = p.x
        val toX = context.resources.displayMetrics.widthPixels
        exitAnimator = CapsuleAnimator.bulletOut(
            view = view,
            p = p,
            fromX = fromX,
            toX = toX,
            onFrame = { runCatching { wm.updateViewLayout(view, p) } },
            onEnd = onEnd
        )
        exitAnimator?.start()
    }

    // ---------------------------------------------------------------- 收起 / 展开

    /** 点播放器 → 收进顶部中间的共用花朵 */
    fun collapse() {
        cancelAutoCollapse()
        cancelMessageTimer()
        // 计时器偶尔会在窗口已经撤掉之后才到点；没有窗口时只清计时，不再制造幽灵 HIDE。
        if (root == null || params == null) {
            IslandTapDiag.recordEvent(
                context, "CANCEL", "大胶囊面板", "MediaIslandView",
                "无窗口，清除回缩计时 音乐=${musicRowVisible()} 消息=$messageShowing"
            )
            return
        }
        IslandTapDiag.recordEvent(
            context, "TIMER", "大胶囊面板", "MediaIslandView",
            "自动回缩候选 音乐=${musicRowVisible()} 消息=$messageShowing"
        )
        val view = root ?: return
        if (docked) return
        // 内容刚刷新过（新消息刚换字/刚入场）：这次收起作废，重新排一轮。
        // 否则面板计时到点正好撞上一条新消息，它就「刚出来就没了」。
        if (!CapsuleCountdown.lastFireAtHardCap && messageShowing && lastMessageShownAt > 0L &&
            SystemClock.uptimeMillis() - lastMessageShownAt < REVOKE_MS
        ) {
            IslandTapDiag.recordEvent(
                context, "CANCEL", "大胶囊面板", "MediaIslandView",
                "消息刚更新 ${SystemClock.uptimeMillis() - lastMessageShownAt}ms，收起作废并重新计时"
            )
            CapsuleCountdown.restart()
            return
        }
        // 通话 / 下载进行中都不自动收：下载行一直挂在面板里，
        // 用户想收就上滑（内容仍会留存），不该 3 秒自己消失
        if (blocksAutoCollapse()) {
            IslandTapDiag.recordEvent(
                context, "CANCEL", "大胶囊面板", "MediaIslandView",
                "常驻行=${blockingLabels()}，跳过回缩"
            )
            return
        }
        // 落点判断：没有宿主时 DockBus 自己画花；宿主接管时花归宿主的灵动岛窗口画。
        // 之前这里只看 App 进程的 DockBus，宿主接管后它永远 false，导致「不收、上滑也没反应」。
        val hosted = IslandPrefs.hostInjected(context)
        if (!hosted && !DockBus.isShowing() && docked) {
            Log.d(TAG, "no dock flower available, keep media capsule")
            return
        }
        // 不再让整条胶囊「缩成一个黑圆盘」再消失。
        // 那段 150ms 的收缩是把窗口宽高一起压到 dockDp，里面还留着专辑封面和 #0A0A0C 的圆底，
        // 中途被打断或没及时摘窗，就会在原地留一个「黑盘」压在花朵上——截图里那个带封面的黑圆就是它。
        // 这里改成原地淡出 280ms，花由 DockBus/宿主按设置的位置另画。
        if (exitAnimator?.isRunning == true) return
        // 整块关闭：先标记 closing，小面板按“大胶囊已让位”立刻回基准，不等 280ms 淡出
        closing = true
        // 在淡出开始前就置「已收起」：媒体监听在 280ms 动画期间刷新时，
        // 不能因为状态还没写而把岛重新建出来（上划后自动弹出的另一半原因）。
        collapsed = true
        manuallyCollapsed = true
        // 注意：这里不能再提前把 bigPanelHeightDp 清零、也不能现在通知让位。
        // 清零后小面板会立刻上跳到 y=8dp，而岛还要右飞 230ms，两者会叠在同一行
        // （截图里「音乐岛被收纳胶囊压住、只露右端」就是这一帧）。
        // 高度清零放到 tail：窗口真正摘掉之后 hide() 里统一处理。
        val p2 = params ?: return
        val notification = lastNotification
        val pkg = currentPkg
        val snapshot = lastSnapshot
        // 收起的正面顺序：按面板自上而下的顺序逐行右出，最后摘窗；
        // 只有一行时整窗飞出即可。
        val tail: () -> Unit = {
            kotlin.run {
            // 整块回缩：消息行和音乐行一起撤，不能 fade 完又走 hide(keepMessage=true)
            hide(keepMessage = false)
            collapsed = true
            manuallyCollapsed = true
            // 点小花 = 用户主动要它出来。别再拿收起时抓的那份通知（番茄畅听这类
            // 自定义视图通知 extras 是空的，展开后就是「有胶囊、没封面没歌名」），
            // 走 ensureMediaVisible：现查通知 + 会话元数据兜底，和开面板时的路径一致。
            DockBus.mediaTap = {
                collapsed = false
                manuallyCollapsed = false
                userExpanded = true
                val shown = runCatching { IslandNotificationListener.ensureMediaVisible() }
                    .getOrDefault(false)
                if (!shown) {
                    val p = IslandPrefs.load(context)
                    if (notification != null) {
                        show(notification, pkg, p, force = true)
                    } else {
                        controller?.let { showFromSession(it, pkg, p, force = true) }
                    }
                    controller?.let { bindControllerDirect(it) }
                    controller?.let { renderFromSession(it, pkg) }
                }
            }
            // 「音乐岛收起」和「还在放」是两件事：暂停/停止时收起不该留一颗唱片。
            // 只有真的在播才把播放器算作「收在花里」，否则花上只剩消息（角标/图标环）。
            val stillPlaying = sessionStatePlaying()
            DockBus.mediaDocked = stillPlaying
            DockBus.musicLive = stillPlaying
            if (!stillPlaying) DockBus.mediaTap = null
            if (hosted) {
                // 请宿主把花亮出来：App 进程不再自己画一朵，避免双花
                if (stillPlaying || IslandInbox.size > 0) {
                    IslandBridge.hostFlower(context, IslandInbox.size, stillPlaying)
                } else {
                    IslandBridge.hostFlower(context, -1, false, false)
                }
                // 收花广播偶发丢失：0.9 秒后花还没出来就再推一次（幂等）。
                // 以前一次没发到就是「音乐收了、唱片盘没有」，只能等下一次通知。
                autoCollapseHandler.postDelayed({
                    if (collapsed && root == null && !docked) {
                        if (stillPlaying || IslandInbox.size > 0) {
                            IslandBridge.hostFlower(context, IslandInbox.size, stillPlaying)
                        } else {
                            IslandBridge.hostFlower(context, -1, false, false)
                        }
                    }
                }, 900L)
            } else if (stillPlaying || IslandInbox.size > 0) {
                DockBus.dock(
                    context = context,
                    sizeDp = snapshot.dockDp.coerceIn(14, 72),
                    badgeCount = IslandInbox.size,
                    useSystemWindow = false
                )
                if (!DockBus.isShowing()) {
                    // 一次没画出来就再来一次：第一次常败在「岛窗口标记还是 true」或建窗抢锁，
                    // 直接放弃就变成「音乐收了、唱片盘没有」
                    IslandNotificationListener.record("收花第一次没出来，重试一次")
                    DockBus.islandOwnsFlower = false
                    DockBus.dock(
                        context = context,
                        sizeDp = snapshot.dockDp.coerceIn(14, 72),
                        badgeCount = IslandInbox.size,
                        useSystemWindow = false
                    )
                    if (!DockBus.isShowing()) {
                        IslandNotificationListener.record("收花失败：本地窗口没开出来（无唱片盘）")
                    } else {
                        IslandNotificationListener.record("收花第二次成功")
                    }
                }
            } else {
                // 没消息、也没在播：收起就是纯收起，不留任何花
                DockBus.setBadge(0)
                DockBus.remove()
                IslandNotificationListener.record("收起不留花：未播放且队列为空")
            }
            Unit
            }
        }
        collapseAt = SystemClock.uptimeMillis()
        if (jumpExit) {
            // 点击跳转：和小胶囊面板一样，单行也从右滑出屏 + 淡出，再摘窗收花。
            // 以前这里走整窗原地淡出，跟面板点击后的动作不一致。
            jumpExit = false
            val only = if (messageShowing) messageRow else (musicBlock ?: visibleRowList().firstOrNull())
            exitRowsThenFinish(p2, tail, single = only)
        } else if (visibleRowList().isNotEmpty()) {
            // 只要还有行就走和小面板同一条「自上而下 70ms 错峰右出」。
            // 以前只有「音乐+消息都在」才走，只剩音乐、或音乐+下载时会退回整窗淡出。
            exitRowsThenFinish(p2, tail)
        } else {
            fadeOutCapsule(view, p2, tail)
        }
    }

    /**
     * 点击大胶囊跳应用时的收起：动画口径同小胶囊面板点击（行依次右出 + 淡出 → 摘窗 → 收花），
     * 并且音乐岛不留在屏幕上——音乐照常收进花里，不再原地展开。
     */
    fun collapseForJump() {
        if (root == null || params == null) return
        if (exitAnimator?.isRunning == true) {
            // 已经在退场：别再叠一次，也不能留下 jumpExit 让下一次普通收起走错分支
            jumpExit = false
            return
        }
        jumpExit = true
        collapse()
    }

    /**
     * 两行同时在时，按「音乐岛先右出 → 消息大胶囊后右出」逐行收：
     * 以前整窗一次性飞出去，两行是同时动的，看不出先后。
     */
    private fun exitRowsThenFinish(
        p: WindowManager.LayoutParams,
        onEnd: () -> Unit,
        single: View? = null
    ) {
        if (!CapsuleAnimator.ENABLED) {
            onEnd()
            return
        }
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        rowExitAnimator?.cancel()
        // 退场一律由「此刻可见的行」驱动：以前写死 listOf(music, msg)，
        // 后来加的下载/通话/导航行永远不在退场序列里，只能被 hide() 里 resetRow + GONE 抹掉。
        val rows = if (single != null) listOf(single) else visibleRowList()
        if (rows.isEmpty()) {
            onEnd()
            return
        }
        rowExitAnimator = CapsuleAnimator.rowsOutRight(rows, baseDelayMs = 0L, toX = toX) {
            rowExitAnimator = null
            onEnd()
        }
        rowExitAnimator?.start()
    }

    private fun undock(animate: Boolean) {
        collapsed = false
        manuallyCollapsed = false
        userExpanded = true
        cancelAutoCollapse()
        val p = params ?: return
        val view = root ?: return
        if (!docked) return
        // 从花朵里展开：花只留给消息，没消息就撤
        DockBus.mediaDocked = false
        DockBus.setBadge(IslandInbox.size)
        flower?.stopSpin()
        flower?.visibility = View.GONE
        row?.visibility = View.VISIBLE
        artView?.visibility = View.VISIBLE
        docked = false
        // 从花朵展开成整条胶囊：消息胶囊同步下移，不然它不会知道音乐岛又占位了
        DockBus.mediaExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()

        lastNotification?.let { notification ->
            runCatching { render(notification, currentPkg) }
        }
        // 通知缓存为空/是自定义视图空 extras 时，不能再把空壳展开出来；
        // 从当前会话直接补标题、封面和三个控制键。
        if (lastNotification == null ||
            titleScroll?.currentText().isNullOrBlank() ||
            (buttonRow?.childCount ?: 0) == 0
        ) {
            fillMusicContentIfPossible()
        }
        if (animate) {
            applyStackWidth(lastSnapshot)
            animateWindow(p, view, targetWidth(lastSnapshot), restY(lastSnapshot.yDp), layoutX(lastSnapshot.xDp)) {
                p.x = layoutX(lastSnapshot.xDp)
                runCatching { wm.updateViewLayout(view, p) }
            }
        } else {
            p.width = windowWidth(lastSnapshot)
            p.height = dp(HEIGHT_DP) + 2 * slackPx()
            p.x = layoutX(lastSnapshot.xDp)
            p.y = restY(lastSnapshot.yDp)
            applyStackWidth(lastSnapshot)
            runCatching { wm.updateViewLayout(view, p) }
        }
        scheduleAutoCollapse()
    }

    private fun animateWindow(
        p: WindowManager.LayoutParams,
        view: View,
        targetWidth: Int,
        targetY: Int,
        targetX: Int,
        onEnd: () -> Unit
    ) {
        animator?.cancel()
        reflowAnimator?.cancel()
        val fromW = p.width
        val fromH = p.height
        val fromY = p.y
        val fromX = p.x
        // 收进花朵时宽高必须一致，否则最后会变成一个扁圆；这里直接拿目标宽度当高度。
        // 展开态窗口铺满屏宽，可见胶囊宽度由内层 stack 控制。
        val narrow = targetWidth <= dp(DOCK_DP) + dp(48)
        val toH = if (narrow) targetWidth else dp(HEIGHT_DP) + 2 * slackPx()
        animator = CapsuleAnimator.resizeWindow(
            view = view,
            p = p,
            fromW = fromW,
            fromH = fromH,
            toW = if (narrow) targetWidth else windowWidth(lastSnapshot),
            toH = toH,
            fromX = fromX,
            toX = targetX,
            fromY = fromY,
            toY = targetY,
            onFrame = { runCatching { wm.updateViewLayout(view, p) } },
            onEnd = onEnd
        )
        animator?.start()
    }

    // ---------------------------------------------------------------- 划走关闭

    /**
     * 手势：左右滑 → 关闭本次播放胶囊（会话继续播放，同一会话不再自动弹回）；
     * 上滑 → 收回迷你图标；点主体 → 跳应用。落在控制键上把事件让给按钮。
     */
    /** 触摸点是否落在某一行内（附加行命中用） */
    private fun isPointOnRow(rowView: View?, rawX: Float, rawY: Float): Boolean {
        val r = rowView ?: return false
        if (r.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        r.getLocationOnScreen(loc)
        val w = r.width.takeIf { it > 0 } ?: r.measuredWidth
        val h = r.height.takeIf { it > 0 } ?: r.measuredHeight
        if (w <= 0 || h <= 0) return false
        return rawX >= loc[0] && rawX <= loc[0] + w &&
            rawY >= loc[1] && rawY <= loc[1] + h
    }

    /** 触摸点是否落在消息胶囊内：container 统一接手势后，用它区分点消息和点音乐 */
    private fun isPointOnMessageRow(rawX: Float, rawY: Float): Boolean {
        val row = messageRow ?: return false
        if (row.visibility != View.VISIBLE) return false
        val loc = IntArray(2)
        row.getLocationOnScreen(loc)
        val w = row.width.takeIf { it > 0 } ?: row.measuredWidth
        val h = row.height.takeIf { it > 0 } ?: row.measuredHeight
        if (w <= 0 || h <= 0) return false
        return rawX >= loc[0] && rawX <= loc[0] + w &&
            rawY >= loc[1] && rawY <= loc[1] + h
    }

    private fun attachSwipeDismiss(container: View, p: WindowManager.LayoutParams) {
        val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var gestureRow: View? = null
        var extraTap = EXTRA_NONE
        var moved = false
        var horizontal = false
        var vertical = false
        var dragStartY = 0

        container.setOnTouchListener { v, event ->
            val swipeEnabled = lastSnapshot.mediaSwipe
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (hitsButton(event.rawX, event.rawY)) {
                        tapOnMessage = false
                        return@setOnTouchListener false
                    }
                    // 通话行的接听/挂断圆钮让给按钮自己点
                    if (callShowing && callRow?.hasButtonAt(event.rawX, event.rawY) == true) {
                        tapOnMessage = false
                        return@setOnTouchListener false
                    }
                    tapOnMessage = messageShowing && isPointOnMessageRow(event.rawX, event.rawY)
                    extraTap = when {
                        callShowing && isPointOnRow(callRow, event.rawX, event.rawY) -> EXTRA_CALL
                        navShowing && isPointOnRow(navRow, event.rawX, event.rawY) -> EXTRA_NAV
                        downloadShowing && isPointOnRow(downloadRow, event.rawX, event.rawY) -> EXTRA_DOWNLOAD
                        else -> EXTRA_NONE
                    }
                    gestureRow = when (extraTap) {
                        EXTRA_CALL -> callRow
                        EXTRA_NAV -> navRow
                        EXTRA_DOWNLOAD -> downloadRow
                        else -> if (tapOnMessage) messageRow else musicBlock
                    }
                    val row = gestureRow
                    if (row == null || row.visibility != View.VISIBLE) {
                        gestureRow = null
                        extraTap = EXTRA_NONE
                        return@setOnTouchListener false
                    }
                    // 展开动画没跑完就上手：直接落到最终尺寸，别让手势和缩放打架
                    enterAnimator?.cancel()
                    enterContentView?.alpha = 1f
                    v.scaleX = 1f
                    v.scaleY = 1f
                    v.alpha = 1f
                    row.animate().cancel()
                    row.alpha = 1f
                    row.translationX = 0f
                    row.translationY = 0f
                    downRawX = event.rawX
                    downRawY = event.rawY
                    gestureActive = true
                    dragStartY = p.y
                    // 按住任意胶囊都让整组暂停：消息胶囊也不能先收
                    capsuleTouchDown()
                    moved = false
                    horizontal = false
                    vertical = false
                    DockBus.panelGroupDrag?.invoke(0)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val row = gestureRow ?: return@setOnTouchListener true
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val slop = touchSlop * 0.5f
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        horizontal = abs(dx) > abs(dy)
                        vertical = !horizontal
                        animator?.cancel()
                    }
                    if (moved && horizontal) {
                        // 横向：行跟手平移，淡出口径和小面板一致（160dp 参照、最多淡 0.5）
                        row.translationX = dx
                        row.alpha = 1f - (abs(dx) / dp(H_FOLLOW_FADE_DP)).coerceIn(0f, 1f) * 0.5f
                    } else if (moved && vertical) {
                        if (dy < 0f) {
                            // 上滑：只让被按住的那一行自己跟手（新消息大胶囊和音乐岛各管各的），
                            // 窗口不动，另一行完全不受影响。动画口径同小面板的 fadePanelUp。
                            if (p.y != dragStartY) {
                                p.y = dragStartY
                                root?.alpha = 1f
                                runCatching { wm.updateViewLayout(v, p) }
                                DockBus.panelGroupRelease?.invoke()
                            } else if (DockBus.panelGroupDrag != null) {
                                // 只是把面板的基础位置记下来（偏移 0），松手时按新目标收尾
                                DockBus.panelGroupDrag?.invoke(0)
                            }
                            row.translationY = dy
                            row.alpha = 1f -
                                (-dy / dp(VERTICAL_FADE_DP).toFloat()).coerceIn(0f, 1f) * 0.9f
                        } else {
                            // 下划：拖整扇窗口（和小面板同一套），0.7 阻尼；
                            // 同时把偏移同步给在屏的小面板，大小胶囊一起下移。
                            p.y = (dragStartY + dy * PANEL_DOWN_DAMP).toInt()
                            runCatching { wm.updateViewLayout(v, p) }
                            DockBus.panelGroupDrag?.invoke(p.y - dragStartY)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    // 手离开：不管有没有进入滑动态、窗口还在不在，都要解除整组暂停并重数；
                    // 之前滑走分支漏了这一步，paused 会一直留在 true，之后音乐岛再也不自动收
                    capsuleTouchUp()
                    val row = gestureRow
                    val onMessage = tapOnMessage
                    val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    if (moved) {
                        moved = false
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!swipeEnabled || row == null) {
                            springRowBack(row)
                            springWindowBack(p, v, dragStartY)
                        } else if (horizontal && extraTap != EXTRA_NONE) {
                            // 下载行 / 通话行：和其它行同一套横滑口径，过 96dp 从当前位置继续飞出，
                            // 动画结束再改业务（挂断 / 取消下载）
                            val dir = if (dx > 0f) 1 else -1
                            if (abs(dx) >= dp(H_DISMISS_DP)) {
                                flyRowOutScreen(row, dir) {
                                    when (extraTap) {
                                        EXTRA_CALL -> {
                                            callEndAction?.invoke()
                                            hideCall("横滑挂断")
                                        }
                                        EXTRA_NAV -> hideNav("横滑收起")
                                        else -> {
                                            downloadCancelAction?.invoke()
                                            hideDownload("横滑取消")
                                        }
                                    }
                                }
                            } else {
                                springRowBackX(row)
                            }
                            extraTap = EXTRA_NONE
                        } else if (horizontal) {
                            if (abs(dx) >= dp(H_DISMISS_DP)) {
                                val dir = if (dx > 0f) 1 else -1
                                if (!(onMessage && messageShowing)) {
                                    // 音乐行横滑 = 暂停并只收音乐行；先改状态再让它飞出去，
                                    // 免得动画期间行内容被下一次会话刷新成新歌
                                    pausedAway = true
                                    DockBus.musicLive = false
                                    runCatching { controller?.transportControls?.pause() }
                                }
                                // 横向飞出整屏 + 淡出，口径同小面板 swipeOutPill
                                flyRowOutScreen(row, dir) {
                                    if (onMessage && messageShowing) {
                                        // 消息行横滑 = 只删当前这条；音乐行原地保留并重新计时
                                        hideMessage("横滑")
                                    } else if (messageShowing) {
                                        hideMusicOnly("横滑", manual = true)
                                    } else {
                                        collapse()
                                    }
                                }
                            } else {
                                // 没到临界点：横向回弹（透明度一起补回 1）
                                springRowBackX(row)
                            }
                        } else if (dy < 0f && extraTap == EXTRA_DOWNLOAD) {
                            // 下载行上滑：过阈值上浮淡出收起，没过阈值平滑回位；
                            // 动画口径和音乐/消息行的上滑完全一致（fadeUpRow + 28dp）
                            val needDl = dp(VERTICAL_FADE_DP).toFloat() * UP_DISMISS_RATIO
                            if (!cancel && -dy >= needDl) {
                                if (p.y != dragStartY) {
                                    p.y = dragStartY
                                    root?.alpha = 1f
                                    runCatching { wm.updateViewLayout(v, p) }
                                }
                                rowFlyAnimator?.cancel()
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat()
                                ) {
                                    rowFlyAnimator = null
                                    hideDownload("上滑收起", keep = true)
                                }
                                rowFlyAnimator?.start()
                            } else {
                                springRowBack(row)
                            }
                        } else if (dy < 0f && extraTap != EXTRA_NONE) {
                            // 通话/导航行不做上滑划走：通话误上滑=误挂断，导航上滑也不该退出，
                            // 一律平滑回位，和「没过阈值」一个手感
                            springRowBack(row)
                        } else if (dy < 0f) {
                            // 上滑：两行各自划走。动画同小面板 fadePanelUp（再上浮 28dp + 淡出），
                            // 但没有回弹——过阈值就走，不过阈值直接归位。
                            val need = dp(VERTICAL_FADE_DP).toFloat() * UP_DISMISS_RATIO
                            if (!cancel && -dy >= need) {
                                // 窗口若被先前的下划抬起过，先落回起点，行再单独上浮
                                if (p.y != dragStartY) {
                                    p.y = dragStartY
                                    root?.alpha = 1f
                                    runCatching { wm.updateViewLayout(v, p) }
                                }
                                rowFlyAnimator?.cancel()
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat()
                                ) {
                                    rowFlyAnimator = null
                                    if (onMessage && messageShowing) {
                                        hideMessage("上滑")
                                    } else if (messageShowing) {
                                        hideMusicOnly("上滑", manual = true)
                                    } else {
                                        collapse()
                                    }
                                }
                                rowFlyAnimator?.start()
                            } else {
                                // 没过阈值：和面板 springPanelBack 同一条 140ms 平滑归位，
                                // 以前这里是 resetRow() 瞬移，大小胶囊手感不一样
                                springRowBack(row)
                            }
                        } else {
                            // 下划：整窗跟手过，松手必须回弹到拖拽起点。
                            // 之前这段被上滑分支吞掉了，p.y 停在手指离开的位置不动。
                            springWindowBack(p, v, dragStartY)
                        }
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        when (extraTap) {
                            EXTRA_NAV -> navOpenAction?.invoke()
                            EXTRA_CALL -> callOpenAction?.invoke()
                            EXTRA_DOWNLOAD -> downloadOpenAction?.invoke()
                        }
                        extraTap = EXTRA_NONE
                        v.performClick()
                    }
                    // 每个手势结束都释放整组拖动：清掉 groupDragActive 并让面板按
                    // 最新让位高度收尾（划走一行后高度变了，不能停在旧位置）
                    DockBus.panelGroupRelease?.invoke()
                    gestureRow = null
                    tapOnMessage = false
                    if (event.actionMasked == MotionEvent.ACTION_UP ||
                        event.actionMasked == MotionEvent.ACTION_CANCEL
                    ) {
                        gestureActive = false
                        // 按住期间实况来了/走了：松手后补一次落位
                        if (pendingReflow) reflowForLiveReserve()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** 划走一行：从当前位置继续飞出 + 淡出，结束后才真正删/收（不再先弹回原位） */
    private fun flyRowOut(row: View?, toX: Float, toY: Float, then: () -> Unit) {
        rowFlyAnimator?.cancel()
        if (row == null) {
            then()
            return
        }
        rowFlyAnimator = CapsuleAnimator.rowFlyOut(row, toX, toY) {
            row.visibility = View.GONE
            rowFlyAnimator = null
            then()
        }
        rowFlyAnimator?.start()
    }

    /** 横向划到整屏外：和小面板 swipeOutPill 同一条右出曲线，结束后删/收 */
    private fun flyRowOutScreen(row: View?, dir: Int, then: () -> Unit) {
        rowFlyAnimator?.cancel()
        if (row == null) {
            then()
            return
        }
        val toX = dir * screenW().toFloat()
        // 透明度接手指松开那一刻的值继续到 0，不再从 1 重新淡（松手闪一下颜色）
        rowFlyAnimator = CapsuleAnimator.rowSwipeOut(row, toX) {
            row.visibility = View.GONE
            rowFlyAnimator = null
            then()
        }
        rowFlyAnimator?.start()
    }

    /** 横向没到临界点：这一行回弹到原位并补回透明度（Overshoot，轻弹一下） */
    private fun springRowBackX(row: View?) {
        if (row == null) return
        rowFlyAnimator?.cancel()
        if (!CapsuleAnimator.ENABLED) {
            row.translationX = 0f
            row.alpha = 1f
            return
        }
        rowFlyAnimator = CapsuleAnimator.rowSwipeBack(row) {
            rowFlyAnimator = null
        }
        rowFlyAnimator?.start()
    }

    /**
     * 实况条数变了（导航实况出现 / 被撤 / 外卖来了）：把窗口整体挪到新的落位。
     * 用 shiftY 走 190ms，不能瞬移——状态栏那条卡是渐入的，硬跳会像闪了一下。
     */
    private fun reflowForLiveReserve() {
        val p = params ?: return
        val v = root ?: return
        if (gestureActive) {
            pendingReflow = true
            return
        }
        pendingReflow = false
        val target = restY(lastSnapshot.yDp)
        if (p.y == target) return
        reflowAnimator?.cancel()
        val from = p.y
        reflowAnimator = CapsuleAnimator.shiftY(
            view = v,
            p = p,
            fromY = from,
            toY = target,
            onFrame = { runCatching { wm.updateViewLayout(v, p) } }
        )
        reflowAnimator?.start()
        IslandTapDiag.record(
            context,
            "实况让位 y=$from → $target（实况 ${LiveReserve.rows} 条）"
        )
    }

    /** 转屏/分辨率变化：按当前方向重算 y 与宽度，直接落位（转屏本身就是硬切换，不做动画） */
    private fun reflowForConfig() {
        val p = params ?: return
        val v = root ?: return
        if (gestureActive) {
            pendingReflow = true
            return
        }
        val target = restY(lastSnapshot.yDp)
        if (p.y != target) p.y = target
        applyStackWidth(lastSnapshot)
        runCatching { wm.updateViewLayout(v, p) }
        IslandTapDiag.record(context, "转屏重排 y=$target（${if (IslandLayout.isLandscape(context)) "横屏" else "竖屏"}）")
    }

    /** 纵向没到阈值：整窗 y 与透明度回弹到拖拽起点，小面板由 groupRelease 一起回弹 */
    private fun springWindowBack(p: WindowManager.LayoutParams, v: View, toY: Int) {
        animator?.cancel()
        // 拖拽期间实况条数变了：回弹直接落到新落位，别先回旧位再挪一次
        val targetY = if (pendingReflow) restY(lastSnapshot.yDp) else toY
        val fromY = p.y
        val fromAlpha = v.alpha
        if (!CapsuleAnimator.ENABLED) {
            p.y = targetY
            v.alpha = 1f
            runCatching { wm.updateViewLayout(v, p) }
            return
        }
        animator = CapsuleAnimator.springUp(
            view = v,
            p = p,
            fromY = fromY,
            toY = targetY,
            fromAlpha = fromAlpha,
            onFrame = { runCatching { wm.updateViewLayout(v, p) } }
        )
        animator?.start()
    }

    /** 上划没到阈值：这一行的 y 和透明度动画回原位（不再动整扇窗） */
    private fun resetRow(row: View?) {
        if (row == null) return
        row.animate().cancel()
        row.alpha = 1f
        row.translationX = 0f
        row.translationY = 0f
    }

    /** 收掉一行前：记下仍在场各行在父布局里的 top，供补位动画算上滑距离 */
    private fun topsBeforeHidden(except: View?): Map<View, Int> =
        visibleRowList().filter { it != except }.associateWith { it.top }

    /**
     * 某一行离场后，原本被它挤在下面的行顺着空隙平滑上滑补位。
     *
     * 只动 translationY，不改任何行的可见性、内容、计时或业务状态。
     * 起跑点必须在「新位置已经排好、但还没上屏」的那一帧确定：用一次性的
     * OnLayoutChangeListener 读重排后的真实 top，再把行压回旧位置，随后动画归零。
     * ——以前用 post 里比新旧 top：post 往往跑在重排之前，delta 算成 0，
     * 补位就成了瞬移；或者行先跳到新位置再被压回去，闪一下。
     *
     * 窗口底边由 [syncWindowHeight] 用同一条 190ms 曲线一起收，
     * 行上滑和窗口变矮同步，任何一帧都不会越过底边被裁掉（就是「从黑边里钻出来」）。
     */
    private fun animateRowReflow(oldTops: Map<View, Int>, removedTop: Int) {
        if (!CapsuleAnimator.ENABLED) return
        val parent = stack ?: return
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                parent.removeOnLayoutChangeListener(this)
                startReflow(oldTops, removedTop)
            }
        }
        parent.addOnLayoutChangeListener(listener)
    }

    /** 重排已生效：把下面的行压回旧位置，再用 190ms（与窗口收缩同曲线）滑回新位置 */
    private fun startReflow(oldTops: Map<View, Int>, removedTop: Int) {
        visibleRowList().forEach { v ->
            val old = oldTops[v] ?: return@forEach
            if (old <= removedTop + 1) return@forEach
            val delta = (old - v.top).toFloat()
            if (delta <= 1f) return@forEach
            reflowAnimators.remove(v)?.cancel()
            v.translationY = delta
            val anim = android.animation.ValueAnimator.ofFloat(delta, 0f).apply {
                duration = CapsuleSwipe.Y_SHIFT_MS
                interpolator = android.view.animation.DecelerateInterpolator(1.5f)
                addUpdateListener { v.translationY = it.animatedValue as Float }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        reflowAnimators.remove(v)
                        v.translationY = 0f
                    }
                })
            }
            reflowAnimators[v] = anim
            anim.start()
        }
    }

    private fun springRowBack(row: View?) {
        if (row == null) return
        row.animate().cancel()
        if (!CapsuleAnimator.ENABLED) {
            resetRow(row)
            return
        }
        // 和小面板 springPanelBack 同一条 140ms 平滑归位（位移 + 透明度一起回）
        rowFlyAnimator?.cancel()
        rowFlyAnimator = CapsuleAnimator.springBackRow(row) { rowFlyAnimator = null }
        rowFlyAnimator?.start()
    }

    /** 上划没到阈值：y 和透明度都动画回原位 */
    private fun springBackUp(v: View, p: WindowManager.LayoutParams, toY: Int) {
        animator?.cancel()
        val fromY = p.y
        val fromAlpha = v.alpha
        animator = CapsuleAnimator.springUp(
            view = v,
            p = p,
            fromY = fromY,
            toY = toY,
            fromAlpha = fromAlpha,
            onFrame = { runCatching { wm.updateViewLayout(v, p) } }
        )
        animator?.start()
    }

    /** 上划淡出：从当前位置继续往上浮 + 透明，结束后再回缩成花朵 */
    private fun fadeOutUp(p: WindowManager.LayoutParams, v: View, onEnd: () -> Unit) {
        animator?.cancel()
        val fromY = p.y
        val fromAlpha = v.alpha
        val rise = dp(28)
        animator = CapsuleAnimator.fadeUp(
            view = v,
            p = p,
            fromY = fromY,
            toY = fromY - rise,
            fromAlpha = fromAlpha,
            onFrame = { runCatching { wm.updateViewLayout(v, p) } },
            onEnd = onEnd
        )
        animator?.start()
    }

    private fun hitsButton(rawX: Float, rawY: Float): Boolean {
        val row = buttonRow ?: return false
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i) ?: continue
            val loc = IntArray(2)
            child.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + child.width &&
                rawY >= loc[1] && rawY <= loc[1] + child.height
            ) return true
        }
        return false
    }

    private fun dismissThreshold(): Float {
        val w = (root?.width ?: context.resources.displayMetrics.widthPixels).toFloat()
        return (w * CapsuleSwipe.H_DISMISS_FRACTION).coerceIn(
            dp(CapsuleSwipe.H_DISMISS_MIN_DP).toFloat(),
            dp(CapsuleSwipe.H_DISMISS_MAX_DP).toFloat()
        )
    }

    private fun springBack(v: View, p: WindowManager.LayoutParams, toX: Int) {
        val fromX = p.x
        animator?.cancel()
        animator = CapsuleAnimator.springX(
            view = v,
            p = p,
            fromX = fromX,
            toX = toX,
            onFrame = { runCatching { wm.updateViewLayout(v, p) } }
        )
        animator?.start()
    }

    private fun swipeOut(
        v: View,
        p: WindowManager.LayoutParams,
        direction: Int,
        pauseOnly: Boolean = false
    ) {
        val fromX = p.x
        val toX = fromX + direction * context.resources.displayMetrics.widthPixels *
            CapsuleSwipe.H_EXIT_FRACTION
        animator?.cancel()
        animator = CapsuleAnimator.flyOutX(
            view = v,
            p = p,
            fromX = fromX,
            toX = toX.toInt(),
            onFrame = { runCatching { wm.updateViewLayout(v, p) } },
            onEnd = {
                if (pauseOnly) {
                    // 只把窗口收掉，不清会话：再播放时轮询/通知能立刻把它放回来
                    hide()
                    DockBus.musicLive = false
                    NowArt.clear()
                    DockBus.setBadge(IslandInbox.size)
                    if (IslandInbox.size == 0) DockBus.remove()
                    onDismissed?.invoke()
                } else {
                    markDismissed()
                    hide()
                    suppressed = true
                    collapsed = false
                    manuallyCollapsed = false
                    onDismissed?.invoke()
                }
            }
        )
        animator?.start()
    }

    // ---------------------------------------------------------------- 媒体会话

    @Suppress("DEPRECATION")
    private fun sessionToken(notification: Notification): MediaSession.Token? {
        val extras = notification.extras ?: return null
        val raw = extras.getParcelable(Notification.EXTRA_MEDIA_SESSION) ?: return null
        return raw as? MediaSession.Token ?: runCatching {
            extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        }.getOrNull()
    }

    /**
     * 直接用 MediaSession 控制播放，而不是依赖通知里的 action PendingIntent。
     * 后者的 PendingIntent 在后台发送经常被系统拦掉，表现就是「按了没反应」。
     */
    private fun bindController(notification: Notification, pkg: String) {
        controller = sessionToken(notification)?.let { token ->
            runCatching { MediaController(context, token) }.getOrNull()
        }
        // 通知里没带 mediaSession token（很多国产播放器都不带）时，用包名去活跃会话里找
        if (controller == null && pkg.isNotEmpty()) {
            controller = activeControllerFor(pkg)
        }
        val ctrl = controller ?: run {
            android.util.Log.d("DynamicIsland", "no media controller for $pkg, only action intents available")
            return
        }
        bindControllerDirect(ctrl)
    }

    private fun makeControllerCallback(): MediaController.Callback {
        return object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) {
                metadata ?: return
                val newTitle = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
                // 换到另一首：这不是用户手动点开的那一屏了，回缩计时重新开始
                val titleChanged = !newTitle.isNullOrBlank() && newTitle != lastTitle
                if (titleChanged) {
                    userExpanded = false
                    manuallyCollapsed = false
                    lastTitle = newTitle
                }
                newTitle?.let {
                    if (it.isNotBlank()) titleScroll?.setContent(it)
                }
                val art = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                    ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
                if (art != null) artView?.setImageBitmap(art)
                // 元数据刷新（封面/时长/歌词）绝不重置回缩计时；
                // 切歌也不重排：本轮 3 秒从音乐岛显示那一刻算起，避免又被一直续命。
            }

            override fun onPlaybackStateChanged(state: PlaybackState?) {
                val st = state?.state ?: PlaybackState.STATE_NONE
                updateButtonsState(st)
                // 只在「状态真的换了」时才动回缩计时。很多播放器每秒都会发一次
                // STATE_PLAYING（进度刷新），以前每次都 scheduleAutoCollapse()，
                // 计时被无限重置 —— 这就是「自动弹出后一直不回缩」的原因。
                if (st == lastCallbackState) return
                val cameFromPlaying = lastCallbackState == PlaybackState.STATE_PLAYING
                lastCallbackState = st
                if (st == PlaybackState.STATE_PLAYING) {
                    if (!cameFromPlaying) scheduleAutoCollapse()
                } else if (st == PlaybackState.STATE_PAUSED ||
                    st == PlaybackState.STATE_STOPPED ||
                    st == PlaybackState.STATE_NONE
                ) {
                    // 暂停/停止不再「取消回缩」：以前这里是 cancelAutoCollapse()，
                    // 结果点了暂停，音乐岛就永远挂在台上——计时被撤掉，又没有任何东西再排一轮。
                    // 现在按同一套回缩计时收（时长仍取设置里的 mediaCollapseMs）。
                    if (root != null && !docked) {
                        IslandTapDiag.recordEvent(
                            context, "TIMER", "大胶囊面板", "MediaIslandView",
                            "暂停/停止，按统一回缩计时收（st=$st）"
                        )
                        scheduleAutoCollapse()
                    } else {
                        cancelAutoCollapse()
                    }
                }
                // BUFFERING / CONNECTING / SKIPPING 等过渡态：既不动计时也不取消，
                // 免得缓冲一下就把岛收掉，或者把已有的 3 秒重新数一遍
            }
        }
    }

    /** 从会话元数据直接填胶囊（无通知路径用） */
    private fun renderFromSession(controller: MediaController, pkg: String) {
        val meta = runCatching { controller.metadata }.getOrNull()
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val art = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        // 会话刚切歌时 metadata 可能是空的：这时保留上一首的标题，等回调补上，
        // 不要先写「正在播放」再改回来（就是「歌名闪一下变正在播放」的来源）
        val nExtras = lastNotification?.extras
        val notifTitle = nExtras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val notifText = nExtras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        @Suppress("DEPRECATION")
        val notifArt = nExtras?.getParcelable(Notification.EXTRA_LARGE_ICON) as? android.graphics.Bitmap
            ?: nExtras?.getParcelable(Notification.EXTRA_PICTURE) as? android.graphics.Bitmap
        applyArt(art ?: notifArt, pkg, allowIcon = artKey == null)
        // 会话元数据缺字段时用通知里的补（番茄畅听刚恢复时 metadata 常常是空的）
        val showTitle = title.ifBlank { notifTitle }
        val showArtist = artist.ifBlank { notifText }
        if (showTitle.isNotBlank()) titleScroll?.setContent(showTitle)
        if (showArtist.isNotBlank()) subScroll?.setContent(showArtist)
        durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        if (buttonRow?.childCount == 0) {
            runCatching { buttonsFrom(null) }
                .onFailure { android.util.Log.d("DynamicIsland", "buttons failed: ${it.message}") }
        }
    }

    /** 自动回缩：交给消息胶囊/音乐岛共用的整组倒计时 */
    private fun scheduleAutoCollapse() {
        // 「自动弹出」开关只管弹不弹，不该管收不收：一旦岛已经显示了，到点就必须收。
        if (docked) return
        if (blocksAutoCollapse()) {
            IslandTapDiag.recordEvent(
                context, "PAUSE", "大胶囊面板", "MediaIslandView",
                "常驻行=${blockingLabels()}，不排回缩"
            )
            return
        }
        // 消息行有自己的 5s 计时；消息在时一律不让音乐再起一轮计时，
        // 否则音乐先到点会先收音乐、留 58dp，或把整组提前收掉。
        if (messageShowing) {
            CapsuleCountdown.hideMusic()
            IslandTapDiag.recordEvent(
                context, "PAUSE", "音乐计时", "MediaIslandView",
                "消息行在，音乐计时取消，等消息 5s 整块收"
            )
            return
        }
        // 手动点开也不再额外保 8 秒：与消息胶囊一样，点完从零数 3 秒
        userExpanded = false
        CapsuleCountdown.showMusic({ collapse() }, lastSnapshot.mediaCollapseMs)
        // 音乐岛在 App、消息胶囊可能在 SystemUI：把同一个截止时间广播过去，
        // 不能在这里重新 now+duration，否则面板晚 120ms 开就会把宿主拖后 120ms
        IslandBridge.capsuleTimer(
            context,
            IslandBridge.CAPSULE_EVENT_SHOW,
            lastSnapshot.mediaCollapseMs,
            true,
            CapsuleCountdown.deadlineFor(lastSnapshot.mediaCollapseMs)
        )
    }

    private fun capsuleTouchDown() {
        CapsuleCountdown.touchDown()
        IslandBridge.capsuleTimer(context, IslandBridge.CAPSULE_EVENT_DOWN, lastSnapshot.mediaCollapseMs, true)
    }

    private fun capsuleTouchUp() {
        CapsuleCountdown.touchUp()
        IslandBridge.capsuleTimer(context, IslandBridge.CAPSULE_EVENT_UP, lastSnapshot.mediaCollapseMs, true)
    }

    private fun sessionStatePlaying(): Boolean {
        val pkg = currentPkg.ifEmpty { return false }
        val ctrl = controller ?: activeControllerFor(pkg) ?: return false
        return runCatching {
            when (ctrl.playbackState?.state) {
                PlaybackState.STATE_PLAYING,
                PlaybackState.STATE_BUFFERING,
                PlaybackState.STATE_CONNECTING -> true
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun isPlayingNow(): Boolean {
        val st = runCatching { controller?.playbackState?.state }.getOrNull()
        return st == PlaybackState.STATE_PLAYING ||
            st == PlaybackState.STATE_BUFFERING ||
            st == PlaybackState.STATE_CONNECTING
    }

    /** 只有一个空壳窗口（上次只建窗没绑会话）时补绑一次 */
    fun bindIfPossible(controller: MediaController) {
        if (this.controller == null) bindControllerDirect(controller)
    }

    /**
     * 新消息到来、音乐岛正收在花里时：把同一扇窗口从花展开成完整大面板，
     * 消息行随后挂在音乐行下面。不要把消息塞进花窗口的尺寸里。
     */
    fun expandForMessage(): Boolean {
        if (!docked) return root != null
        if (root == null || params == null) return false
        IslandTapDiag.recordEvent(context, "EXPAND", "大胶囊面板", "MediaIslandView", "从花展开接收新消息")
        undock(animate = false)
        return !docked
    }

    /** 面板展开时把已经收起来的播放胶囊重新放回置顶位 */
    fun expandIfCollapsed(): Boolean {
        if (!isPlayingNow() && !docked) {
            // 没在播也没有窗口：交给会话判断
            if (root != null) return true
        }
        if (root != null && !docked) return true
        val ctl = controller ?: return false
        if (collapsed || docked || suppressed) {
            collapsed = false
            manuallyCollapsed = false
            userExpanded = true
            suppressed = false
            dismissedPkg = null
        }
        return showFromSession(ctl, currentPkg, IslandPrefs.load(context))
    }

    private fun cancelAutoCollapse() {
        CapsuleCountdown.hideMusic()
    }

    /** 点胶囊主体（非按键）：跳进对应播放器 */
    private fun launchApp() {
        if (currentPkg.isEmpty()) return
        // 和小胶囊点击一致：先把岛收掉再跳，不能让展开的音乐岛留在屏幕上。
        // 还在播就收进花里（花可以再点开），不在播直接撤窗。
        if (hasWindow()) collapseForJump()
        // 走统一入口：交给 SystemUI 宿主起 Flyme 小窗（宿主不在才普通跳转）
        val ok = IslandLaunch.open(context, null, currentPkg, preferPackage = true)
        if (!ok) Log.d(TAG, "launch $currentPkg failed")
    }

    /** 左右滑走：记下这个包，同一会话不再自动弹回 */
    fun markDismissed() {
        dismissedPkg = currentPkg
    }

    fun isDismissed(pkg: String): Boolean = dismissedPkg == pkg

    /** 按包名在活跃媒体会话里找控制器 */
    private fun isPlayingState(ctrl: MediaController?): Boolean {
        val st = runCatching { ctrl?.playbackState?.state }.getOrNull() ?: return false
        return st == android.media.session.PlaybackState.STATE_PLAYING ||
            st == android.media.session.PlaybackState.STATE_BUFFERING ||
            st == android.media.session.PlaybackState.STATE_CONNECTING
    }

    private fun playingNowOf(pkg: String): Boolean =
        isPlayingState(controller ?: activeControllerFor(pkg))

    private fun activeControllerFor(pkg: String): MediaController? = runCatching {
        val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE)
            as android.media.session.MediaSessionManager
        val component = android.content.ComponentName(context, IslandNotificationListener::class.java)
        mgr.getActiveSessions(component)
            .firstOrNull { it.packageName == pkg }
    }.getOrNull()

    private fun startTick() {
        stopTick()
        val r = object : Runnable {
            override fun run() {
                updateProgress()
                tickHandler.postDelayed(this, 500L)
            }
        }
        tickRunnable = r
        tickHandler.post(r)
    }

    private fun stopTick() {
        tickRunnable?.let { tickHandler.removeCallbacks(it) }
        tickRunnable = null
    }

    /** 位置 = 会话上报的位置 + 之后又过了多久（在播时才累加） */
    private fun updateProgress() {
        if (seeking) return
        val bar = progressBar ?: return
        val ctrl = controller ?: return
        val total = effectiveDurationMs()
        if (total <= 0) {
            bar.progress = 0
            return
        }
        val st = runCatching { ctrl.playbackState }.getOrNull() ?: return
        // 刚松手时播放器可能还没回报新位置；先按目标位置画 1.2 秒，避免视觉上“拖了没用”
        val pendingSeek = seekTargetMs >= 0 &&
            SystemClock.elapsedRealtime() - seekTargetAt < 1200L
        val frac = if (pendingSeek) {
            (seekTargetMs.toFloat() / total).coerceIn(0f, 1f)
        } else {
            var pos = st.position
            if (st.state == PlaybackState.STATE_PLAYING) {
                pos += SystemClock.elapsedRealtime() - st.lastPositionUpdateTime
            }
            (pos.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 1f)
        }
        bar.progress = (frac * bar.max).toInt()
        // 播放/暂停图标以会话状态为唯一真值：500ms 刷一次，切歌、暂停、被系统暂停都能跟上
        updateButtonsState(st.state)
    }

    /** 进度条总时长：MediaSession 元数据优先，通知里的 progressMax 兜底（很多小说类播放器只给后者） */
    private fun effectiveDurationMs(): Long {
        val metaDuration = runCatching {
            controller?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
        }.getOrNull() ?: 0L
        if (metaDuration > 0) {
            durationMs = metaDuration
            return metaDuration
        }
        val extras = lastNotification?.extras
        if (extras != null) {
            val max = extras.getLong(Notification.EXTRA_PROGRESS_MAX, 0L)
            // 小于 1 秒的 max 多半是百分比进度，不是时长
            if (max > 1000L) {
                durationMs = max
                return max
            }
        }
        return durationMs
    }

    /** 拖进度前补绑一次控制器：有的播放器在切歌/后台恢复后会短暂把 token 断掉 */
    private fun refreshControllerForSeek() {
        val pkg = currentPkg
        if (pkg.isEmpty()) return
        val current = controller
        if (current != null && current.packageName == pkg) return
        val notification = lastNotification
        if (notification != null) {
            runCatching { bindController(notification, pkg) }
        } else {
            controller = activeControllerFor(pkg)
        }
    }

    private var isPlaying = false

    /** 按会话当前状态刷一次按钮（图标 + 置灰） */
    private fun refreshButtons() {
        updateButtonsState(controller?.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    private fun updateButtonsState(state: Int) {
        isPlaying = state == PlaybackState.STATE_PLAYING
        val actions = controller?.playbackState?.actions ?: 0L
        buttonRow?.let { r ->
            for (i in 0 until r.childCount) {
                val child = r.getChildAt(i) as? MediaIconButton ?: continue
                val enabled = when (child.kind) {
                    MediaIconButton.PREV -> actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L
                    MediaIconButton.NEXT -> actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L
                    else -> actions and (PlaybackState.ACTION_PLAY_PAUSE
                        or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE) != 0L
                }
                child.alpha = if (actions == 0L || enabled) 1f else 0.45f
            }
        }
        buttonRow?.let { row ->
            for (i in 0 until row.childCount) {
                val child = row.getChildAt(i) as? MediaIconButton ?: continue
                if (child.kind == MediaIconButton.PLAY || child.kind == MediaIconButton.PAUSE) {
                    child.setKind(if (isPlaying) MediaIconButton.PAUSE else MediaIconButton.PLAY)
                }
            }
        }
    }

    private fun doTransport(kind: Int): Boolean {
        // 每次点击前如果控制器丢了（切歌词/会话重建时会出现），重新按包名找一次
        if (controller == null) controller = activeControllerFor(currentPkg)
        val controls = controller?.transportControls
        val playing = runCatching {
            controller?.playbackState?.state == PlaybackState.STATE_PLAYING
        }.getOrDefault(false)
        val ok = if (controls != null) {
            runCatching {
                when (kind) {
                    MediaIconButton.PREV -> controls.skipToPrevious()
                    MediaIconButton.NEXT -> controls.skipToNext()
                    else -> if (playing) controls.pause() else controls.play()
                }
            }.isSuccess
        } else false
        if (ok) return true
        // 控制器也发不出去就走媒体键，最后才退回通知自带的 PendingIntent
        dispatchMediaKey(kind)
        return false
    }

    private fun dispatchMediaKey(kind: Int) {
        val code = when (kind) {
            MediaIconButton.PREV -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
            MediaIconButton.NEXT -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
            else -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        runCatching {
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        }.onFailure { android.util.Log.d("DynamicIsland", "dispatchMediaKey failed: ${it.message}") }
        android.util.Log.d("DynamicIsland", "media key dispatched: $code")
    }

    // ---------------------------------------------------------------- 控制按钮

    private fun buttonsFrom(notification: Notification?) {
        val row = buttonRow ?: return
        row.removeAllViews()

        val actions = notification?.actions ?: emptyArray()
        val kinds = actions.map { kindOf(it.title?.toString().orEmpty()) }

        // 通知里 actions 的顺序不固定，先按「上一首 / 播放暂停 / 下一首」取一遍；
        // 番茄畅听这类通知一个 action 都不带，三个键就全部自己画，指令走 TransportControls。
        val prev = actions.firstOrNull { kindOf(it.title?.toString().orEmpty()) == MediaIconButton.PREV }
        val indexPlay = kinds.indexOfFirst {
            it == MediaIconButton.PLAY || it == MediaIconButton.PAUSE
        }
        val playAction = if (indexPlay >= 0) actions[indexPlay] else null
        val playKind = if (indexPlay >= 0) kinds[indexPlay] else MediaIconButton.PLAY
        val next = actions.firstOrNull { kindOf(it.title?.toString().orEmpty()) == MediaIconButton.NEXT }

        addButton(prev ?: null, MediaIconButton.PREV, prev?.title?.toString().orEmpty())
        addButton(playAction, playKind, playAction?.title?.toString().orEmpty())
        addButton(next ?: null, MediaIconButton.NEXT, next?.title?.toString().orEmpty())
    }

    /**
     * 生成一个控制键。action 为空时（通知没带按钮）只走 [doTransport]，
     * 有 action 时先走会话指令，失败再补发一次通知自带的 PendingIntent。
     */
    private fun addButton(action: Notification.Action?, kind: Int, label: String) {
        val row = buttonRow ?: return
        val button = MediaIconButton(context, kind).apply {
            isClickable = true
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(dp(BTN_DP), dp(BTN_DP)).apply {
                marginStart = dp(6)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#14FFFFFF"))
                shape = GradientDrawable.OVAL
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> capsuleTouchDown()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        capsuleTouchUp()
                }
                false
            }
            setOnClickListener {
                val effective = if (kind == MediaIconButton.PLAY || kind == MediaIconButton.PAUSE) {
                    if (isPlaying) MediaIconButton.PAUSE else MediaIconButton.PLAY
                } else kind
                Log.d("DynamicIsland", "media button tapped: $effective ($label)")
                val ok = doTransport(effective)
                // 点过按钮也算点过胶囊：回缩倒计时从零重新计时
                scheduleAutoCollapse()
                // 点完 150ms 再读一次真实状态，图标立刻跟着变，不等下一拍
                root?.postDelayed({ refreshButtons() }, 150L)
                if (!ok && action != null) {
                    runCatching { action.actionIntent.send() }.onFailure {
                        Log.d("DynamicIsland", "media action failed: ${it.message}")
                    }
                }
            }
        }
        row.addView(button)
    }

    private fun kindOf(title: String): Int = when {
        title.contains("上一") || title.contains("prev", true) || title.contains("rewind", true) ->
            MediaIconButton.PREV
        title.contains("下一") || title.contains("next", true) || title.contains("forward", true) ->
            MediaIconButton.NEXT
        title.contains("暂停") || title.contains("pause", true) -> MediaIconButton.PAUSE
        title.contains("播放") || title.contains("play", true) -> MediaIconButton.PLAY
        else -> MediaIconButton.PLAY
    }
}

/**
 * 循环跑马灯文字：文本比控件宽时按固定速度滚动，滚动完回到开头。
 */
class ScrollingText(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var text = ""
    private var offset = 0f
    private var lastTick = 0L
    private var running = false

    var textSizeSp: Float = 15f
        set(value) {
            field = value
            paint.textSize = value * resources.displayMetrics.scaledDensity
            requestLayout()
            invalidate()
        }

    var textColorInt: Int = Color.WHITE
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    var bold: Boolean = false
        set(value) {
            field = value
            paint.isFakeBoldText = value
            invalidate()
        }

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val now = android.os.SystemClock.uptimeMillis()
            val dt = if (lastTick == 0L) 0f else (now - lastTick).toFloat()
            lastTick = now
            val textWidth = paint.measureText(text)
            val viewWidth = (width - paddingLeft - paddingRight).toFloat()
            if (textWidth > viewWidth) {
                offset += 0.040f * dt * resources.displayMetrics.density // 约 40dp/s
                val cycle = textWidth + viewWidth * 0.25f
                if (offset > cycle) offset = 0f
                invalidate()
            } else {
                offset = 0f
            }
            postDelayed(this, 16)
        }
    }

    init {
        paint.color = textColorInt
        paint.textSize = textSizeSp * resources.displayMetrics.scaledDensity
    }

    fun currentText(): String = text

    fun setContent(value: String) {
        if (value == text) return
        text = value
        offset = 0f
        invalidate()
        syncTicker()
    }

    private fun syncTicker() {
        val needScroll = paint.measureText(text) > (width - paddingLeft - paddingRight)
        if (needScroll && !running) {
            running = true
            lastTick = 0L
            post(ticker)
        } else if (!needScroll && running) {
            running = false
            removeCallbacks(ticker)
            offset = 0f
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        running = false
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (text.isEmpty()) return
        val textWidth = paint.measureText(text)
        val viewWidth = width - paddingLeft - paddingRight
        val contentHeight = (height - paddingTop - paddingBottom).toFloat()
        val textHeight = paint.descent() - paint.ascent()
        val baseline = paddingTop + (contentHeight - textHeight) / 2f - paint.ascent()

        canvas.save()
        canvas.clipRect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)
        if (textWidth <= viewWidth) {
            canvas.drawText(text, paddingLeft.toFloat(), baseline, paint)
        } else {
            val x = paddingLeft - offset
            canvas.drawText(text, x, baseline, paint)
            val second = x + textWidth + viewWidth * 0.25f
            if (second < width) canvas.drawText(text, second, baseline, paint)
        }
        canvas.restore()
    }
}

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
