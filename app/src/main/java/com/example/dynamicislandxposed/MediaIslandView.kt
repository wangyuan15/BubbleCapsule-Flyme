package com.example.dynamicislandxposed

import android.app.Dialog
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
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
import android.view.Window
import android.view.WindowManager
import java.util.concurrent.Executor
import java.util.function.Consumer
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max

/** 消息刚更新后的「收起保护期」：这段时间内到点的收起一律作废、重新计时 */
internal const val REVOKE_MS = 300L

/**
 * 音乐灵动岛：专辑图 + 歌名/歌词滚动 + 上一首/播放暂停/下一首。
 *
 * 数据全部来自媒体通知本身（MediaStyle 通知的 actions 与 extras），
 * 不依赖 hook，也不需要读播放器的私有数据。
 */
class MediaIslandView(internal val context: Context) {

    companion object {
        internal const val TAG = "DynamicIsland"
        const val HEIGHT_DP = RowMetrics.ROW_H_DP
        /**
         * 单窗模式：大胶囊的所有行都留在主窗 stack 里，不再把行拆成独立窗口。
         * 一行一窗的结构每加一行就是一次窗口事务 + 一次底边重算，多个窗口叠起来必然差一拍
         * （4 大 4 小同拍时 17 秒里窗口变了 6 次）。
         * 想回滚老结构：把它改成 false，拆窗那条路原样还在。
         */
        /**
         * 全拆窗（和小面板同一套结构）：大胶囊不再留一行在主窗里当「主行」，
         * 所有可见行一律各占一扇 CapsuleRowWindow，主窗退化成 0 高的布局锚点。
         *
         * 好处是去掉「主行优先级 + 回主窗 + 再拆出去」这条搬家链：
         * 音乐让位给通话、通话挂断后音乐顶上，都不再需要搬行、重建窗，
         * 每颗胶囊从生到死待在自己那扇窗里，磨砂/入场/退场口径天然一致。
         * 想回滚：改成 false，主行带货那条路原样还在。
         */
        const val SPLIT_ALL = true
        /** 同一批行到达的收批窗口：见 scheduleEnterStart() */
        internal const val ENTER_BATCH_MS = 32L
        /** 超过这个时长还来接管就是"重播"：入场 320ms 再留一点余量 */
        internal const val LATE_TAKEOVER_MS = 420L
        /** 逐行模糊区的半径上限：行只有 58dp 高，半径再大就只剩一团平均色 */
        internal const val ROW_REGION_RADIUS_MAX_DP = 10f
        internal const val DOCK_DP = 26
        /** 音乐岛和新消息大胶囊共用同一套外壳，避免两行看起来像两个年代的控件 */
        internal const val CAPSULE_BG = "#F20A0A0C"
        internal const val CAPSULE_STROKE = "#26FFFFFF"
        internal const val CAPSULE_TITLE_SP = 15f
        internal const val CAPSULE_SUB_SP = 11.5f
        // 新消息大胶囊行：字号比音乐行大一档（音乐行仍沿用上面两个常量）
        internal const val MSG_TITLE_SP = 16f
        internal const val MSG_SUB_SP = 12.5f
        // 手势门槛 / 淡出 / 阻尼统一走 CapsuleSwipe，不再在这里留别名
        /**
         * 窗口上下留白。dev-42 起置 0：Dialog 承载时模糊轮廓贴着窗表面走，
         * 留白会被一起糊进去，顶出一块比胶囊大一圈的磨砂盘。表面收成胶囊轮廓后，
         * 飞出/跟手位移可能被边缘裁一刀（已接受的观感）。
         */
        internal const val SLACK_DP = 0
        /** 窗口比胶囊每边多出来的余量。dev-42 起置 0：同上，模糊只糊胶囊本体；
         *  两侧触摸命中由 IslandTouchRegion 按形状单独收，不靠窗尺寸留死区。 */
        internal const val WIN_PAD_DP = 0

        /** 消息独立窗上滑收起后，主窗吞掉新手势的时长：窗在手指未离屏时被撤，
         *  系统会把余下的手势重新分发成主窗的 DOWN（会连带把音乐岛一起上滑带走） */
        internal const val SPLIT_SWIPE_GUARD_MS = 600L
        internal const val ART_DP = 32
        internal const val BTN_DP = 26
        internal const val MAX_CAPSULE_DP = 320
        /** 同一扇窗里两行之间的缝：1dp，让多行连成一条长胶囊，而不是各自分开的小胶囊 */

        /** 逐行区域模糊时行与行的缝：6dp，各自成一枚胶囊；连成一条时是 1dp */
        /** 区域重算节奏：窗刚建、行在动、动画收尾都靠它追 */
        internal const val REGION_PUMP_MS = 400L

        /** 手势命中的附加行：0=普通（音乐/消息），1=通话，2=下载 */
        internal const val EXTRA_NONE = 0
        internal const val EXTRA_CALL = 1
        internal const val EXTRA_DOWNLOAD = 2
        internal const val EXTRA_NAV = 3

        /** 判断一条通知是不是媒体播放通知；实现已拆至 [MediaNotificationMeta]。 */
        fun isMedia(notification: Notification): Boolean =
            MediaNotificationMeta.isMedia(notification)

        fun extractLyric(notification: Notification): String =
            MediaNotificationMeta.extractLyric(notification)
    }

    internal val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    internal val handler = Handler(Looper.getMainLooper())
    internal val mainExecutor = Executor { handler.post(it) }

    /** 跨窗模糊运行时开关监听；attach 时注册，detach 时反注册 */
    internal var crossBlurListener: Consumer<Boolean>? = null

    /**
     * 本扇窗的模糊半径是否真的设上去了。
     *
     * 只看 `show()` **之后**那次：`show()` 之前 ViewRootImpl 还没建，Flyme 上
     * `setBackgroundBlurRadius` 必定抛 NPE，那是正常现象，不能算失败——上一版把它
     * 当成致命失败，导致诊断里同时出现"NPE"和"nativeBlur=true"，自相矛盾。
     */
    internal var radiusOk = false

    internal var root: FrameLayout? = null
    internal var row: LinearLayout? = null
    internal var params: WindowManager.LayoutParams? = null
    /** 这扇窗「正常」时的透明度（横屏视频 0.3，其余 1）；行划走后要照这个复位 */
    internal var windowBaseAlpha = 1f
    internal var dialog: Dialog? = null

    /**
     * 把容器挂到一扇 Dialog 窗上。
     *
     * dev-55 起材质回到**窗口级系统模糊**（dev-53 路线）：整扇窗只铺一层玻璃，
     * 系统按窗背景 Drawable 的 outline（圆角）裁模糊区域，行 View 不再各画一块。
     * Dialog 的 x / alpha / 让位控制继续沿用。
     */
    internal fun attachWindow(content: View, p: WindowManager.LayoutParams): Boolean {
        // 建窗这一刻 root 还没赋值，量不出可见行：一律按「多行」保守处理 ——
        // 窗背景透明、不设半径。真只有一行时，syncWindowBlurForRows() 会再把真模糊开回来。
        // 上一版用 content.childCount 猜，容器外面还套了一层，恒等于 1，于是每回都当单行。
        GlassStyle.attachFail = ""
        // 两个半径解耦：
        //  · 圆角固定按行高一半（真胶囊），不跟滑杆走，滑杆调到 5dp 也不会变成方角；
        //  · 模糊强度才用滑杆值。
        val density = context.resources.displayMetrics.density
        val blurPx = GlassStyle.radiusDp(context) * density
        val cornerPx = GlassStyle.capsuleCornerPx(context, dp(HEIGHT_DP).toFloat(), dp(HEIGHT_DP).toFloat())
        val glassOn = GlassStyle.enabled(context)

        // 先问系统：跨窗模糊当前是否启用。省电模式 / 多媒体隧道 / ROM 关闭时为 false，
        // 这种情况下半径设得再大底层也不会真糊——不能再把 nativeBlur 置成 true 去误导材质分层。
        val aospCrossBlur = runCatching {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && wm.isCrossWindowBlurEnabled()
        }.getOrElse { false }
        // 华为系（EMUI / MagicOS）没有 AOSP 的跨窗模糊开关，它另有一套窗级模糊：
        // 判据换成「厂商通道在不在」，能不能糊一律以半径设没设上为准。
        val hw = HwBlur.available && GlassStyle.hwBlurOn(context)
        val crossBlur = aospCrossBlur || hw
        if (hw) HwBlur.prepare(p, blurPx.toInt())
        GlassStyle.crossBlurEnabled = crossBlur

        var radiusFailed = false
        var preFail = false
        val d = runCatching {
            val dlg = Dialog(context, R.style.CapsuleDialog)
            val w = dlg.window ?: return@runCatching null
            w.setType(p.type)
            w.addFlags(p.flags)
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
            w.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            // dev-864（用户定「大小胶囊统一」）：强制 App 自绘这一档也走公开 API 的窗级模糊 +
            // AGSL 边缘折射（中间磨砂、四周折射），不再整块用快照折射兜底。
            // 这里只判「这台机器能不能设半径」，与当前几行无关：
            // 行数带来的窗级开关由 syncWindowBlurForRows 单独管，
            // 否则多行建窗会把 GlassStyle.nativeBlur 判死，拆窗行跟着一起变快照。
            val realBlur = glassOn && crossBlur
            // 窗背景就是这枚胶囊：形状（圆角 outline）+ 薄着色 + 高光/颗粒/描边。
            // 模糊交给系统算，且只糊这一扇窗 → 模糊区域和胶囊形状一一对应。
            // 真模糊不通时窗背景也走快照取样兜底，避免行透明、窗只剩一层薄黑板。
            w.setBackgroundDrawable(
                if (glassOn && !windowBlurMulti) GlassStyle.windowPill(
                    content, cornerPx, blurBacked = realBlur, trackSnapshot = !realBlur, useStrip = true,
                    posProvider = GlassStyle.windowPillPosProvider(content, w)
                )
                else ColorDrawable(Color.TRANSPARENT)
            )
            if (realBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // show() 之前 ViewRootImpl 还没建：这里抛 NPE 是**预期**的，只在诊断里记一笔，不算失败
                runCatching { w.setBackgroundBlurRadius(blurPx.toInt()) }
                    .onFailure { preFail = true }
            }
            dlg.setContentView(content)
            applyDialogAttributes(w, p)
            dlg.show()
            // dev-879：大胶囊整窗也从截图里消失；玻璃只借真实背景，不再带自己的旧帧重影
            runCatching { SkipScreenshot.apply(content) }
            // 窗在 show() 之前 session/SurfaceControl 还没就绪，模糊半径在 show 后再设一次，
            // 修真机 setBackgroundBlurRadius 抛 NullPointerException（未出帧）。这一次才是判定依据。
            if (realBlur && hw) {
                // 华为系：先把标记挂到 Dialog 自己的 attributes 上，再设半径
                runCatching { HwBlur.prepare(w.attributes, blurPx.toInt()) }
                if (HwBlur.apply(w, blurPx.toInt())) {
                    GlassStyle.attachFail = "厂商通道：${HwBlur.lastResult}"
                } else {
                    GlassStyle.attachFail = "厂商通道失败：${HwBlur.lastResult}"
                    radiusFailed = true
                }
            } else if (realBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { w.setBackgroundBlurRadius(blurPx.toInt()) }
                    .onFailure {
                        GlassStyle.attachFail =
                            "模糊半径设置失败(show后): ${it.javaClass.simpleName}: ${it.message?.take(60)}"
                        radiusFailed = true
                    }
            } else {
                radiusFailed = true
            }
            dlg
        }.getOrElse { t ->
            GlassStyle.attachFail = "${t.javaClass.simpleName}: ${t.message?.take(80) ?: "无消息"}"
            null
        }
        if (d != null) {
            dialog = d
            radiusOk = !radiusFailed
            // 真模糊：开关开 + 系统跨窗模糊启用 + show 后半径设成功 + 实测没判死
            GlassStyle.nativeBlur = glassOn && crossBlur && radiusOk && BlurProbe.state != BlurProbe.BROKEN
            if (preFail && GlassStyle.attachFail.isBlank()) {
                GlassStyle.attachFail = "show 前设半径跳过（预期，show 后已重设）"
            }
            // 半径没设上 / 实测判死时窗背景也要回退到快照取样口径，别只剩一层薄黑板
            runCatching { d.window?.setBackgroundDrawable(windowBackgroundDrawable(content, cornerPx)) }
            applySceneBackgroundScale(d.window)
            // 华为系没有跨窗模糊开关，挂这个监听只会收到一条 false 又把刚设上的半径否掉
            if (!hw) registerCrossBlurListener()
            // 结论还没落定时做一次像素实测：设了半径到底糊没糊，量梯度比。
            // 重测口径：state=UNKNOWN（设置页点过「重测公开 API」）时即使半径没设上也要跑，
            // 否则永远拿不到「这扇窗到底有没有资格吃系统模糊」的窗口属性。
            // 华为系没有 root 就截不了图，探针只会误判「无效」，这条通道上直接不跑
            if (!hw && (GlassStyle.nativeBlur || BlurProbe.state == BlurProbe.UNKNOWN)) {
                BlurProbe.ensure(
                    context, d.window, content, blurPx.toInt(),
                    force = BlurProbe.state == BlurProbe.UNKNOWN
                ) { works ->
                    if (!works && dialog === d) {
                        GlassStyle.nativeBlur = false
                        radiusOk = false
                        refreshMaterials()
                    } else if (works && dialog === d) {
                        GlassStyle.nativeBlur = true
                        refreshMaterials()
                    }
                }
            }
            return true
        }
        if (GlassStyle.attachFail.isEmpty()) GlassStyle.attachFail = "window 为 null"
        GlassStyle.nativeBlur = false
        radiusOk = false
        return false
    }

    /** 注册跨窗模糊运行时开关监听；注册前先清掉旧的，避免重复挂 */
    internal fun registerCrossBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        unregisterCrossBlurListener()
        val listener = Consumer<Boolean> { enabled -> onCrossBlurChanged(enabled) }
        crossBlurListener = listener
        runCatching { wm.addCrossWindowBlurEnabledListener(mainExecutor, listener) }
    }

    internal fun unregisterCrossBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        crossBlurListener?.let { runCatching { wm.removeCrossWindowBlurEnabledListener(it) } }
        crossBlurListener = null
    }

    /**
     * 运行时跨窗模糊被开 / 关（省电模式、视频隧道、ROM 动态关闭等）：
     * 在屏时就地在「系统真模糊」和「行快照兜底」之间切换，别等下次重建窗。
     */
    internal fun onCrossBlurChanged(enabled: Boolean) {
        GlassStyle.crossBlurEnabled = enabled
        if (dialog == null) return
        // 只重算，不能无条件置 true：半径没设上 / 实测判死时，系统开关打开也不代表我们这扇窗真糊了。
        // 上一版这里直接 `nativeBlur = wantReal`，把刚判出来的失败又盖回去了。
        val wantReal = GlassStyle.enabled(context) && enabled && radiusOk &&
            BlurProbe.state != BlurProbe.BROKEN
        if (wantReal == GlassStyle.nativeBlur) return
        GlassStyle.nativeBlur = wantReal
        refreshMaterials()
        if (wantReal) {
            // 系统真模糊接手，不再需要自拍快照
            GlassSnapshot.stopLive()
        } else {
            // 真模糊掉了：补一张不带自己的快照，在屏期间恢复 live 补拍
            GlassSnapshot.ensureFresh(context, force = true)
            GlassSnapshot.startLive(context)
        }
    }

    /** 只读探测用：当前挂着的内容视图和 Dialog 窗（BlurSweep 取 ViewRootImpl / SC） */
    fun sweepRoot(): View? = root
    fun sweepWindow(): Window? = dialog?.window

    fun windowDiag(): String = islandDiagnostics.windowDiag()

    /**
     * dev-1027 §19.184：正常自绘态把逻辑 alpha 放到 decor/root 绘制层，
     * 提交给 WMS 的窗口表面 alpha 恒为 1，规避 Flyme 低 alpha overlay 不路由触摸。
     * 宿主镜像隐身路径保留原窗口参数，由 NOT_TOUCHABLE + 清空背景/模糊负责不可交互。
     */
    internal fun applyDialogAttributes(w: android.view.Window, p: WindowManager.LayoutParams) {
        if (mirrorMode) {
            w.decorView.alpha = 1f
            runCatching { w.attributes = p }
            return
        }
        val logicalAlpha = p.alpha.coerceIn(0f, 1f)
        // dev-1029 §19.186：横屏内容层 70%，玻璃背景层 30%；窗口表面 alpha 保持 1。
        w.decorView.alpha = IslandLayout.foregroundAlpha(context, logicalAlpha)
        applySceneBackgroundScale(w)
        p.alpha = 1f
        runCatching { w.attributes = p }
        p.alpha = logicalAlpha
    }

    /** 横屏分层透明度：窗级与逐行玻璃背景统一乘 0.30/0.70（竖屏系数 1，保持原样） */
    internal fun applySceneBackgroundScale(w: android.view.Window? = dialog?.window) {
        if (w != null) IslandLayout.applyWindowBackgroundScale(w, context)
        arrayOf(musicBlock, messageRow, callRow, downloadRow, navRow).forEach { v ->
            if (v != null) IslandLayout.applyBackgroundScale(v, context)
        }
        root?.let { IslandLayout.applyBackgroundScale(it, context) }
    }

    /** 两种承载路径统一收口：Dialog 改 attributes，悬浮窗走 updateViewLayout */
    internal fun relayout(view: View?, p: WindowManager.LayoutParams, followSplit: Boolean = true) {
        val d = dialog
        if (d != null) {
            runCatching { d.window?.let { applyDialogAttributes(it, p) } }
        } else if (view != null) {
            val logicalAlpha = p.alpha
            if (!mirrorMode) {
                view.alpha = IslandLayout.foregroundAlpha(context, logicalAlpha)
                IslandLayout.applyBackgroundScale(view, context)
                p.alpha = 1f
            }
            runCatching { wm.updateViewLayout(view, p) }
            if (!mirrorMode) p.alpha = logicalAlpha
        }
        // 主窗一动，各拆窗跟着走：按堆叠顺序重算 y；上滑收音乐时不跟：
        // 拆窗不该被音乐的上浮拖拽一起带走（dev-63）。
        if (followSplit) {
            splitSlots.forEach { slot ->
                val row = slot.row ?: return@forEach
                slot.win?.moveTo(splitYFor(row))
            }
        }
        // 窗体平移不会重绘 View 内容，自绘玻璃的取样位置就会停在旧坐标：
        // 让每行都重画一次，玻璃才是「透过它看当前背景」，而不是背景跟着板一起爬。
        lastLiveGeometryAt = android.os.SystemClock.uptimeMillis()
        invalidateRowGlass()
    }

    /** 窗口级位移后强制各行重新采样一次背景（行自身的 translation 动画会自己 invalidate） */
    internal fun invalidateRowGlass() {
        runCatching { dialog?.window?.decorView?.invalidate() }
        runCatching { root?.invalidate() }
        callRow?.invalidate()
        musicBlock?.invalidate()
        downloadRow?.invalidate()
        messageRow?.invalidate()
        navRow?.invalidate()
    }

    /**
     * 消息行单独一扇窗：只有音乐行和消息行并存时才拆。
     *
     * dev-55 材质回到窗口级系统模糊后，必须重新拆：系统模糊只能糊整扇窗的矩形表面，
     * 两行挤在同一扇窗里，背景会连成一块长板、行与行之间没有缝。拆成两扇窗，各自一枚胶囊。
     */
    /**
     * 消息行是否要拆到自己那扇小窗里。
     *
     * 必须拆：系统的窗级模糊只能把「这一扇窗」整块裁成一个形状，一扇窗里放两行时
     * 模糊区域就是一整条罩住两枚胶囊的光板（dev-61 真机截图里那个「椭圆窗口」）。
     * 一行一窗才能保证每扇窗的模糊恰好等于一枚胶囊。
     * 颜色不一致是另一回事：行自己还挂着一层快照玻璃（42% 黑）+ 窗玻璃（32% 黑）
     * 叠了两层，dev-62 起进窗时强制清掉行背景。
     */
    /**
     * 一行一窗的拆窗槽位。除主窗里那一行之外，其余在屏的附加行（通话 / 下载 / 消息）
     * 各自独占一扇 CapsuleRowWindow，入场 / 跟手 / 退场 / 材质都复用大胶囊同一套口径。
     */
    /**
     * 拆不拆窗按承载模式现判。
     *
     * 以前这是写死的 const，于是「强制 App 自绘」按了等于没按 —— 面板永远是一行一窗的
     * 公开 API 结构，日志也永远写 APP_API。现在强制 App 自绘就不拆窗，所有行回主窗 stack。
     */
    internal fun splitAllNow(): Boolean =
        SPLIT_ALL && !mirrorMode

    internal inner class SplitSlot(
        val label: String,
        val rowRef: () -> View?,
        val isShowing: () -> Boolean,
        val onTap: () -> Unit,
        val onSwipeUp: (() -> Unit)?,
        val onSwipeHorizontal: (() -> Unit)?,
        val buttonHit: ((Float, Float) -> Boolean)?
    ) {
        var win: CapsuleRowWindow? = null
        val row: View? get() = rowRef()
        /** 上一次下发过的槽位 y：同值不重复下发，日志也就不会一秒钟记四遍 */
        var lastTargetY: Int = Int.MIN_VALUE
    }

    /**
     * 独立窗行被划走：先让窗自己跑退场（上滑=28dp 上浮淡出，横滑=飞出屏右缘），
     * 动画期间把行标记成 leaving，避免 reconcile 把它又当在屏行重新挂回来；
     * 跑完才真正删数据 / 收行。以前这里是「松手即摘窗」，画面上就是一帧硬切。
     */
    internal fun leaveSplitRow(
        row: View?,
        win: CapsuleRowWindow?,
        up: Boolean,
        then: () -> Unit
    ) {
        if (row != null && win != null) leavingRows.add(row)
        val done = {
            row?.let { leavingRows.remove(it) }
            then()
        }
        when {
            win == null -> done()
            up -> win.fadeUpOut { done() }
            // 横滑：原地淡出，不右出（用户口径：手势一律淡出，右出只留给整组自动收起）
            else -> win.fadeOut { done() }
        }
    }

    internal fun splitWinOf(row: View?): CapsuleRowWindow? =
        splitSlots.firstOrNull { it.row != null && it.row === row }?.win

    internal val splitSlots: List<SplitSlot> by lazy {
        listOf(
            // 音乐岛也可以拆窗：通话在屏时它要让出第一行（通话 > 音乐 > 下载 / 消息）
            SplitSlot(
                "音乐行独立窗", { musicBlock }, { musicRowVisible() },
                // 点音乐岛 = 跳进播放器（原来靠主窗 container 的 OnClick 兜着；
                // 拆窗后音乐行不在主窗里，那条永远不触发，这里必须自己接住）
                { musicBodyTap("音乐拆窗") },
                {
                    markSplitGuard()
                    // 已在独立窗里：整窗上浮淡出再收，和主窗那条上滑同一个手感
                    leaveSplitRow(musicBlock, splitWinOf(musicBlock), up = true) {
                        hideMusicOnly("上滑", manual = true)
                    }
                },
                {
                    markSplitGuard()
                    // 横滑 = 「扔掉」，和主窗那条完全一致：**先暂停再飞**。
                    // 拆窗重构时这三行没搬过来，横滑只剩「收掉」，歌照放、而且过了 230ms
                    // 播放器一刷新又把音乐岛建回来（pausedAway 这道门也没设）。
                    markPausedAway("音乐行独立窗横滑")
                    leaveSplitRow(musicBlock, splitWinOf(musicBlock), up = false) {
                        hideMusicOnly("横滑", manual = true)
                    }
                },
                { x, y -> hitsButton(x, y) }
            ),
            SplitSlot(
                "通话行独立窗", { callRow }, { callShowing },
                { callOpenAction?.invoke() },
                // 通话上滑（12-07 口径更新）：**只收起通话行，不挂断**，也不带走音乐/消息/下载。
                // 以前这里是「整块收 + callEndRequested=true」，等于上滑一下就把别的行也收了；
                // 现在和左右划同一条路——只摘这一行的窗，通话继续，其余行不动。
                {
                    markSplitGuard()
                    leaveSplitRow(callRow, splitWinOf(callRow), up = true) {
                        hideCall("上滑收起")
                    }
                },
                {
                    markSplitGuard()
                    // 用户口径（12-07）：左右划只收行，**不挂断**。挂断只走听筒/红色圆钮。
                    leaveSplitRow(callRow, splitWinOf(callRow), up = false) {
                        hideCall("横滑收起")
                    }
                },
                { x, y -> (callRow as? CallCapsuleRow)?.hasButtonAt(x, y) == true }
            ),
            SplitSlot(
                "下载行独立窗", { downloadRow }, { downloadShowing },
                { downloadOpenAction?.invoke() },
                {
                    markSplitGuard()
                    leaveSplitRow(downloadRow, splitWinOf(downloadRow), up = true) {
                        hideDownload("上滑收起", keep = true)
                    }
                },
                {
                    markSplitGuard()
                    // 用户口径（12-07）：左右划只收行，**不取消下载**。取消仍走行内按钮。
                    // keep=true：内容和进度留着，下次展开原样挂回。
                    leaveSplitRow(downloadRow, splitWinOf(downloadRow), up = false) {
                        hideDownload("横滑收起", keep = true)
                    }
                },
                null
            ),
            SplitSlot(
                "消息行独立窗", { messageRow }, { messageShowing },
                { messageTap?.invoke() },
                {
                    markSplitGuard()
                    leaveSplitRow(messageRow, splitWinOf(messageRow), up = true) {
                        hideMessage("上滑")
                    }
                },
                {
                    markSplitGuard()
                    leaveSplitRow(messageRow, splitWinOf(messageRow), up = false) {
                        hideMessage("横滑")
                    }
                },
                null
            )
        )
    }

    internal val messageSlot: SplitSlot get() = splitSlots.first { it.rowRef() === messageRow }
    internal var msgWin: CapsuleRowWindow?
        get() = messageSlot.win
        set(value) { messageSlot.win = value }
    internal val splitWins: List<CapsuleRowWindow> get() = splitSlots.mapNotNull { it.win }

    /** 本轮重排里第几扇新开的拆窗（决定它左入延迟几步） */
    internal var splitEnterSeq = 0

    /**
     * 正在退场（已飞走 / 正在淡出）的行。布尔量（callShowing / downloadShowing）要到
     * 退场回调才置 false，那 230ms 里这行其实已经不在屏上了；如果它还被当成「主行」，
     * 消息就会被排到第二行，第一行留下一条空槽 —— 就是「上划音乐后空开一个位置」。
     */
    internal val leavingRows = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<View, Boolean>()
    )

    /** 退场途中又来了新的收尾回调：排队，等这一行真的飞走再依次执行 */
    internal val leavingAfters = HashMap<View, MutableList<() -> Unit>>()

    /** 这行的退场动画已经起跑（和「不再占槽」的 leavingRows 分开记） */
    internal val exitInFlight = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<View, Boolean>()
    )

    /** 退场起跑时刻：用来识别「动画被打断、收尾回调永远不会来」的僵尸退场 */
    internal val exitStartedAt = HashMap<View, Long>()

    /** 一次退场真正结束：摘行、跑本条回调，再把排队等它的回调依次跑掉 */
    internal fun finishExit(row: View, then: () -> Unit) {
        exitInFlight.remove(row)
        exitStartedAt.remove(row)
        leavingRows.remove(row)
        then()
        leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
    }

    internal fun isLeaving(row: View?): Boolean {
        row ?: return true
        if (leavingRows.contains(row)) return true
        if (extraOutAnimators.containsKey(row)) return true
        // 已经画不出来的行也不能占槽
        return row.visibility == View.GONE
    }

    /** 参与布局的行顺序（通话 → 音乐 → 下载 → 消息），排除正在退场的行 */
    internal fun layoutRows(): List<View> = panelRows().filter { !isLeaving(it) }

    /**
     * 主窗里那一行。优先级：**通话 > 音乐 > 下载 / 消息**（下载与消息并列，按定义顺序）。
     * 只认「真的还在屏上」的行 —— 正在退场的一律跳过；其余行全部拆到自己的窗。
     */
    internal fun mainRow(): View? {
        // 全拆窗：主窗不再带货，四行各占一扇窗，槽位顺序就是面板顺序（通话→音乐→下载→消息）。
        // 这样「音乐让位给通话 / 通话挂断后音乐顶上」都不用再搬行、重复建窗。
        // 宿主接管时不拆：宿主只有一扇窗，App 这边再拆出几扇独立窗就会在屏上多画一份。
        if (splitAllNow()) return null
        fun pick(row: View?, showing: Boolean): View? =
            row?.takeIf { showing && !isLeaving(it) }
        return pick(callRow, callShowing)
            ?: pick(musicBlock, musicRowVisible())
            ?: pick(downloadRow, downloadShowing)
            ?: pick(messageRow, messageShowing)
    }

    internal fun markSplitGuard() {
        // 先记时刻：拆窗马上会被撤掉，同一根手指的剩余事件会被系统重新分发成主窗的
        // DOWN，把主胶囊也划走；这段时间内主窗新手势一律吞掉。
        splitSwipeGuardAt = SystemClock.uptimeMillis()
    }

    /**
     * 本轮对账用的槽位顺序快照：`[主行, 其余行按面板顺序…]`。
     * 必须在 `reconcileSplitSlots()` 开头算一次并冻住 —— 逐槽挂窗的过程中，
     * 行会被搬出主窗、`musicRowVisible()` 会短暂变 false，`mainRow()` 就会在
     * 音乐/下载之间来回翻，`splitYFor()` 每次重算都得到不同的主行，
     * 两扇窗都落到第 1 槽（日志 y=423 重叠）—— 这就是「点了 4 大 4 小 却少一行」。
     */
    internal var splitOrder: List<View> = emptyList()
    /** 上一次新建拆窗的时刻：用来判断「这批」是不是新的一批（别拿隔了十几秒的旧序号错开） */
    internal var lastSplitAttachAt = 0L

    /**
     * 主窗此刻是不是已经站在落点上了。
     *
     * 收批（30~210ms）期间主窗还停在 x=-1080，而 `bigCapsuleEnterQueued` 只有在
     * `scheduleEnterStart` 被调到之后才为真 —— 最早到的那颗行（05:54 的音乐行，
     * 44.412）就赶在这之前建窗，判不出「整组还没入场」，于是一个人先飞完了。
     * 用几何真值兜底：主窗没在落点上，就说明这一波还没起跑。
     */
    internal fun mainAtRestX(): Boolean {
        val p = params ?: return true
        val snap = lastSnapshot
        return kotlin.math.abs(p.x - layoutX(snap.xDp)) <= 2
    }

    internal fun buildSplitOrder(occupant: View?): List<View> {
        val base = panelRows().filter { !isLeaving(it) }
        return if (occupant != null && base.contains(occupant)) {
            listOf(occupant) + base.filter { it !== occupant }
        } else base
    }

    /** 拆窗行在主窗下方的堆叠 y：主行占第 0 槽，其余行按面板顺序排在后面累计行高 + 行距。 */
    internal fun splitYFor(row: View): Int {
        val p = params ?: return 0
        val ordered = splitOrder.ifEmpty { buildSplitOrder(mainRow()) }
        val index = ordered.indexOf(row).let {
            if (it >= 0) it else ordered.size
        }
        return p.y + index * dp(HEIGHT_DP + gapDp())
    }

    /** 把槽位行挂进它自己的窗（已经是独立窗就只调位置） */
    internal fun attachSlot(slot: SplitSlot) {
        if (!slot.isShowing()) return
        val row = slot.row ?: return
        val p = params ?: return
        val y = splitYFor(row)
        val win = slot.win ?: CapsuleRowWindow(context, slot.label).also { slot.win = it }
        if (win.hasRow()) {
            // 这扇窗正停在屏外等主窗起跑：位置会在放行那一刻统一落一次。
            // 这里再 moveToAnimated 一次，就会和 relayoutSplitWindows 抢同一个 y，
            // 05:54 日志里音乐行被连着「重排 247 → 423」十几次就是两个写入方在打架。
            if (win.selfEntering) return
            // 已有窗只是换位置（音乐让位 / 消息上移）：走补位动画，别瞬移
            win.moveToAnimated(y)
            win.setAlpha(if (DockBus.bigCapsuleEntering) windowBaseAlpha else p.alpha)
            return
        }
        val ok = win.show(
            row = row,
            p = p,
            y = y,
            onTap = slot.onTap,
            onSwipeUp = slot.onSwipeUp,
            onSwipeHorizontal = slot.onSwipeHorizontal,
            buttonHit = slot.buttonHit,
            // API 大胶囊拆出的行窗也归同一个 CapsuleCountdown：
            // 按住这里的消息/音乐/通话行，主窗和宿主都一起暂停。
            onTouchDown = { capsuleTouchDown() },
            onTouchUp = { capsuleTouchUp() },
            swipeEnabled = lastSnapshot.mediaSwipe,
            onGroupDrag = { delta -> dragBigGroup(delta) },
            onGroupDragEnd = { endBigGroupDrag() }
        )
        if (!ok) {
            slot.win = null
            // 建不起独立窗（窗口数满 / 权限被撤 / Dialog 起不来）：行此刻已经被 show()
            // 从主窗里摘出来了，不补回去就是**静默消失** —— 屏上少一行，日志里什么都没有。
            // 这里退回「主窗里的一行」：行高恢复 58dp、放回栈里可见，
            // 宁可和拆窗行排版不同，也不能让用户觉得通知丢了。
            IslandTapDiag.recordEvent(
                context, "SPLIT", slot.label, "MediaIslandView",
                "拆窗建不起来→回主窗显示 原因=${GlassStyle.attachFail}"
            )
            runCatching {
                row.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(HEIGHT_DP)
                ).apply { topMargin = dp(gapDp()) }
                if (row.parent == null) stack?.addView(row)
                row.visibility = View.VISIBLE
            }
            return
        }
        // 建窗这一帧就可能已经处于宿主接管态（镜像期间新来一行）：
        // 入场 follow() 每帧都会写 alpha，必须先把强制隐身挂上，否则它会亮着飞进来。
        if (mirrorMode) win.setForcedHidden(true)
        // 拆窗是从主窗参数克隆出来的，alpha / x 都跟着主窗克隆。
        // 主窗整窗入场时 p.alpha 还在 0 附近、p.x 已被写成屏外 fromX：
        // 克隆出来就是一扇「永久透明、且朝屏外滑」的窗 —— 看不见内容，
        // 320ms 动画结束后又被 syncSplitWindowX 一把拽到主窗位置，观感就是闪现。
        // 所以落点一律用布局真值 finalX 显式传下去，绝不信任克隆来的 p.x。
        val finalX = layoutX(lastSnapshot.xDp)
        // 「整组入场」包含三种时刻：主窗正在飞、入场已排好还没起跑（收批那 100~200ms）、
        // 已经入过场。第三种不该重播，前两种必须按同一套 stagger 起跑。
        val groupEntering = DockBus.bigCapsuleEntering || hasPendingEnter() ||
            DockBus.bigCapsuleEnterQueued || !mainAtRestX()
        if (groupEntering) {
            // 拆窗各窗自己走 320ms 左入，按第 N 扇延后 N×80ms，
            // 和小面板 0/80/160/240 的节奏同一口径。
            // 序号按「槽位顺序」算，不按建窗顺序：音乐常常比通话先建出来，
            // 按建窗顺序排就会出现「下面那颗先飞、上面那颗后飞」。
            val slotIndex = splitOrder.indexOf(row).let { if (it >= 0) it else splitEnterSeq }
            val stagger = (slotIndex * CapsuleEntry.ROW_STAGGER_MS).toInt()
            splitEnterSeq++
            if (DockBus.bigCapsuleEntering) {
                // 主窗已经在飞：时间基准就是主窗，直接按序号起跑。
                // 不要把窗先 setWindowX 到落点再延后入场——延后期间会在落点亮一下；
                // enterIn 自己会立刻把带延迟的窗停到完整屏外并 alpha=0。
                win.enterIn(stagger, alphaOverride = windowBaseAlpha, toXOverride = finalX)
            } else {
                // 主窗入场还在收批（30~200ms 后才起跑）：这扇窗先停在屏外不动，
                // 记一笔等主窗真跑起来再按同一个基准起跑。
                // 否则它比主窗还早飞完 —— 四颗就是「一起冒出来」，不是依次左入。
                win.parkOffscreen(finalX)
                // 只记「哪扇窗、装的哪一行、落点多少」，序号留到放行那一刻再算：
                // 四行是陆续到达的，早到的那颗当时还排在第 0 槽，等通话插到它前面时
                // 序号已经变了 —— 这一轮日志里 `音乐行 起跑=0ms` / `通话行 起跑=0ms`
                // 两颗同时起跑，就是拿建窗那一刻的旧序号算的。
                pendingSplitEnters.add(Triple(win, row, finalX))
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "拆窗待跑", "MediaIslandView",
                    "${slot.label} 停在屏外 等主窗起跑（序号放行时再定）"
                )
            }
        } else if (abs(p.alpha - windowBaseAlpha) > 0.01f ||
            (windowBaseAlpha >= 0.99f && p.alpha < 0.99f)) {
            // 主窗此刻可能正处在上一次退场的残留透明度里，克隆过来就是半透明壳
            win.setAlpha(windowBaseAlpha)
        }
        // 新建的独立窗也要有入场：主窗里新增一行走 rowEnter（左入 260ms），
        // 独立窗以前 show 完就硬出现，新消息只有一半的入场感。
        if (!groupEntering) {
            // 拆窗也走「依次左入」：第 N 扇延后 N×80ms，和主窗逐行入场同一个步长。
            // 但序号必须按「这一批」算：面板早在屏上时，隔十几秒来一条新消息，
            // splitEnterSeq 已经攒到 4，就会给这颗孤零零的新行 320ms 延迟
            //（06:14:40.919 `LinearLayout 起跑=320ms`）。超过 300ms 没建过窗就当新一批。
            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastSplitAttachAt > 300L) splitEnterSeq = 0
            lastSplitAttachAt = nowMs
            win.enterIn(
                (splitEnterSeq * CapsuleEntry.ROW_STAGGER_MS).toInt(),
                toXOverride = finalX
            )
            splitEnterSeq++
        }
        IslandTapDiag.recordEvent(
            context, "SPLIT", slot.label, "MediaIslandView",
            "y=$y x=${p.x} 宽=${p.width} 行高=${HEIGHT_DP}dp"
        )
    }

    /** 拆掉的窗收回来时把行还回 stack，下次复用 */
    internal fun detachSlot(slot: SplitSlot, returnToStack: Boolean) {
        val win = slot.win ?: return
        // 拆窗真的摘掉了一扇：整体让位高度变了，下一帧必须让小面板跟上，
        // 否则它留在"这扇窗还在"的位置上，下面就是一整条空带
        val hadWindow = true
        slot.win = null
        // 窗撤了，上一轮的目标值作废：复用这扇窗时要重新下发一次
        slot.lastTargetY = Int.MIN_VALUE
        win.dismiss()
        val row = slot.row ?: return
        val parentBefore = row.parent
        if (returnToStack && row.parent == null) {
            row.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(HEIGHT_DP)
            ).apply { topMargin = dp(gapDp()) }
            val at = stack?.indexOfChild(navRow ?: row) ?: -1
            if (at >= 0) stack?.addView(row, at) else stack?.addView(row)
            resetRow(row)
            // 收主窗回栈时该行还在，必须回可见；只有该行自己被收才置 GONE。
            // 全拆窗模式下主窗永远是 0 高锚点：行回栈只为复用，一律 GONE，
            // 否则主窗会突然长出一条 58dp 的可见旧行（收完音乐后那一枚空壳）。
            row.visibility = if (splitAllNow()) View.GONE
            else if (slot.isShowing()) View.VISIBLE else View.GONE
            IslandTapDiag.recordEvent(
                context, "STACK", slot.label, "MediaIslandView",
                "回主窗 可见=${row.visibility == View.VISIBLE} 栈内=${stack?.childCount} " +
                    "显隐=${visibleRowList().size}"
            )
        } else if (returnToStack) {
            // 回栈失败 = 消息/通话行留在已销毁的窗里，视觉上整行消失 → 主窗留一个空位
            IslandTapDiag.recordEvent(
                context, "STACK", slot.label, "MediaIslandView",
                "回栈失败 parent=${parentBefore?.javaClass?.simpleName}"
            )
        }
        // 行回到主窗后材质要按主窗重新判一次：窗玻璃在时行必须透明，
        // 否则行还留着独立窗那一层，收回去又变成「一层叠一层」的深色。
        refreshRowMaterials()

        // 有窗真被摘掉：重算窗高并通知小面板（用 post 保证本轮对账先跑完）
        if (hadWindow) {
            root?.post {
                syncWindowHeight(animated = true)
                DockBus.onMediaLayoutChanged?.invoke()
            }
        }
    }

    /**
     * 音乐 / 通话 / 下载 / 消息可见性变化后对齐拆窗状态：
     * 主窗只留一行，其余在屏行各自拆进自己那扇窗；主 occupant 让位时再回栈。
     */
    internal fun reconcileSplitSlots() {
        // 先按当前真实行数把收批颗数补进队列：四行是陆续 show 的，
        // 最早 beginBatch 只看到 1 行，不补就会让小面板按 90ms 抢跑。
        EntryQueue.planRows(
            maxOf(
                splitSlots.count { it.win != null },
                visibleRowList().size,
                residencyRules().count { it.showing }
            )
        )
        if (mirrorMode) {
            // 单窗：行一律回主窗，只维护 stack 里的顺序、间距和可见性。
            // 拆窗那条路（attachSlot / splitYFor / syncSplitWindowX）整条不再进入。
            splitOrder = buildSplitOrder(mainRow())
            splitEnterSeq = 0
            splitSlots.forEach { slot ->
                val row = slot.row
                if (row != null && isLeaving(row)) return@forEach
                if (slot.win != null) detachSlot(slot, returnToStack = true)
            }
            arrangeSingleWindow()
            return
        }
        var main = mainRow()
        // 兜底：主窗必须有一行占位。若没有任何「还在屏上」的行被选成主行，
        // 但拆窗里还有行，就把第一枚收回主窗 —— 否则主窗留一条 58dp 空壳，
        // 那一行孤零零挂在第二行，就是用户看到的「上划后空开一个位置」。
        if (main == null && !splitAllNow()) main = layoutRows().firstOrNull()
        // 槽位顺序在本轮开始就定死，中途谁挂窗都不再改口，否则槽位会互相错位
        splitOrder = buildSplitOrder(main)
        // 本轮拆窗的入场序号：整组从零开始数。但「一轮」不能按 reconcile 次数算 ——
        // 4 行同拍进来时，通话/音乐/下载/消息 会各自触发一次 reconcile，
        // 每次清零就变成 4 扇窗都 seq=0，同帧一起起跑 = 整块一起闪进来。
        // 只有当前屏上一扇拆窗都没有（真正的新一轮）才清零。
        if (splitSlots.none { it.win != null }) splitEnterSeq = 0
        val occupant = main
        splitSlots.forEach { slot ->
            val row = slot.row
            // 正在退场的行：窗和行都别动，让它自己的退场动画跑完；
            // 这里硬收会把淡出中的行又拉回可见，或者让它凭空消失。
            if (row != null && isLeaving(row)) {
                // 但「业务直接置 GONE」的行（音乐超时、通话挂断）没有退场动画可跑，
                // 留着的窗就再也没人摘 —— 屏上留下一整枚空的磨砂盘
                // （用户实测「音乐岛离开后有磨砂盘留在屏幕上」）。
                // 判据是「GONE 且不在退场动画里」，动画中的行照旧等它跑完。
                if (row.visibility == View.GONE && !extraOutAnimators.containsKey(row) &&
                    slot.win != null
                ) {
                    IslandTapDiag.recordEvent(
                        context, "STACK", slot.label, "MediaIslandView",
                        "行已 GONE，摘掉空壳窗（防磨砂盘残留）"
                    )
                    detachSlot(slot, returnToStack = true)
                }
                return@forEach
            }
            val should = slot.isShowing() && row != null && row !== occupant
            if (should) attachSlot(slot) else detachSlot(slot, returnToStack = true)
        }
        // 全拆窗：没有主行占第 0 槽，每扇窗的 y 全靠槽位序号算。一次刷里连着建两扇窗时，
        // 第二扇拿到的是上一轮冻住的 splitOrder（那时第一扇还没建），两扇就会落在同一槽
        // （日志 `音乐行 y=247` / `通话行 y=247`，423 空着）。这里统一按当前真实行序重排一遍。
        if (splitAllNow()) relayoutSplitWindows()
    }

    /**
     * 单窗模式的排列：按 通话 → 音乐 → 下载 → 消息 → 导航 把行摆回 stack，
     * 顺序错了（detachSlot 回栈是插在 navRow 前面）就把孩子挪到正确下标。
     * 只动顺序，不动可见性、不动业务标记。
     */
    internal fun arrangeSingleWindow() {
        val st = stack ?: return
        val order = ArrayList<View>(5)
        callRow?.takeIf { callShowing && it.visibility == View.VISIBLE }?.let { order.add(it) }
        musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { order.add(it) }
        downloadRow?.takeIf { downloadShowing && it.visibility == View.VISIBLE }?.let { order.add(it) }
        messageRow?.takeIf { messageShowing && it.visibility == View.VISIBLE }?.let { order.add(it) }
        navRow?.takeIf { navShowing && it.visibility == View.VISIBLE }?.let { order.add(it) }
        if (order.isEmpty()) return
        // 只比「可见行的相对顺序」，不比绝对下标：stack 里还躺着 GONE 的行和导航行，
        // 按下标比会每次加行都判成「顺序不对」，把整组行 removeView/addView 一遍，
        // 白跑一次重新布局（21:09 日志里 28.028/28.056/28.060 连着三次单窗重排）。
        val current = (0 until st.childCount)
            .map { st.getChildAt(it) }
            .filter { it.visibility != View.GONE && it in order }
        if (current == order) return
        var moved = false
        order.forEachIndexed { i, v ->
            if (v.parent !== st || st.indexOfChild(v) != i) {
                (v.parent as? android.view.ViewGroup)?.removeView(v)
                st.addView(v, i.coerceAtMost(st.childCount))
                moved = true
            }
        }
        if (moved) {
            applyRowGaps()
            st.requestLayout()
            IslandTapDiag.recordEvent(
                context, "LAYOUT", "大胶囊面板", "MediaIslandView",
                "单窗重排 行=${order.size} 顺序=" +
                    order.joinToString("/") { it.javaClass.simpleName }
            )
        }
    }

    /** 行布局稳定前的重算节奏：窗刚建、行在动、动画收尾都靠这个追 */
    internal val regionPump = object : Runnable {
        override fun run() {
            pumpRowRegions()
            if (dialog != null) root?.postDelayed(this, REGION_PUMP_MS)
        }
    }

    internal fun startRegionPump() {
        stopRegionPump()
        root?.postDelayed(regionPump, REGION_PUMP_MS)
    }

    internal fun stopRegionPump() {
        root?.removeCallbacks(regionPump)
    }

    /** 区域下发失败过一次就退回整窗模糊，别让胶囊变成一块没磨砂的黑板 */
    internal var regionFailed = false
    internal var lastRegionSig = ""
    /** 逐行模糊区真的生效了：行各自画胶囊底、行距 6dp、窗口级模糊关掉 */
    @Volatile internal var rowRegionsActive = false
    /**
     * 「分开外观」：逐行区域拿不到（Flyme 16 不给 App 进程 SC）时，仍然保留 6dp 行缝 +
     * 每行自己的圆角着色，视觉上仍是四枚胶囊 —— 代价是行缝那一条也在整窗模糊里。
     */
    /**
     * 这扇窗是不是「一窗多行」。`setBackgroundBlurRadius` 按整扇窗的矩形糊，
     * 一窗多行时行缝和圆角外全被填平 —— 屏上就是「一大块磨砂背景盘」。
     * 多行时窗背景必须全透明，材质逐行给。
     */
    @Volatile internal var windowBlurMulti = true
    /** 窗级真模糊当前是否真的开着（多行恒为 false） */
    @Volatile internal var windowBlurOn = false
    /** 窗上的半径/背景是否已按 windowBlurOn / windowBlurMulti 落实过一次 */
    @Volatile internal var windowBlurApplied = false
    internal var lastHeightLoggedDp = -1
    internal var lastRecordLogSig = ""
    internal var lastHeightLoggedRows = -1

    /** 把当前可见行各自糊成一枚胶囊；关掉开关就什么都不做（走整窗模糊那条路） */
    internal fun pumpRowRegions() {
        // 宿主接管时这扇窗整块透明，再去取 SurfaceControl 只会刷「逐行区域失败」
        if (mirrorMode) return
        // 强制 App 自绘：本来就用快照兜底材质，不必每局都去撞一次隐藏 API
        if (IslandPrefs.carrierMode(context) == IslandPrefs.CARRIER_APP) return
        dialog ?: return
        if (!GlassStyle.rowRegions(context) || regionFailed) return
        // 收起/退场途中高度已经归 0：这时候量不出行，不能算「逐行区域失败」，
        // 否则一次退场就把 regionFailed 永久钉死（09:51:25 每次整组收都刷一条）
        if (closing || exiting || (params?.height ?: 0) <= dp(1)) return
        val rows = visibleRowList()
        if (rows.isEmpty()) return
        // dev-1344 §19.515：签名与实际提交规格同源，纳入坐标空间、根屏位置、行屏幕矩形与圆角形状；
        // 大小胶囊行共用统一出口，几何/位置/形状没变才跳过。
        val sig = RowBlurRegions.signatureFor(
            root, rows, 1f, ROW_REGION_RADIUS_MAX_DP, bigCapsule = true
        )
        if (sig.isNotEmpty() && sig == lastRegionSig) return
        val result = RowBlurRegions.applyOn(
            root, rows, 1f, ROW_REGION_RADIUS_MAX_DP, reason = "泵", bigCapsule = true
        )
        if (result.startsWith("失败") || result.startsWith("已下发 0") ||
            !result.startsWith("已下发")
        ) {
            regionFailed = true
            applyRowRegionMode(false)
            // applyRowRegionMode 在「本来就是 false」时会直接 return，什么都不清：
            // 这里必须强制把半径和整窗背景按当前行数重落一次，否则那块板一直挂着
            syncWindowBlurForRows(force = true)
            IslandTapDiag.recordEvent(
                context, "GLASS", "逐行区域不可用，改逐行快照", "MediaIslandView", result
            )
            return
        }
        lastRegionSig = sig
        if (!rowRegionsActive) {
            val err = applyRowRegionMode(true)
            IslandTapDiag.recordEvent(
                context, "GLASS", "逐行区域生效", "MediaIslandView",
                "$result 行=${rows.size} 半径=${ROW_REGION_RADIUS_MAX_DP.toInt()}dp" +
                    if (err.isEmpty()) "" else " 切材质异常=$err"
            )
        }
    }

    /**
     * 逐行模糊区生效 / 回退时的材质切换。
     *
     * 生效：窗口级模糊关掉（否则整窗一块，行间的缝也被糊平），窗口背景透明，
     *       每行自己画一枚胶囊底 —— 视觉上就是「四颗分开」，但只花一次合成。
     * 回退：窗口级模糊交回调用方，行透明，回到「一条长胶囊」。
     */
    internal fun applyRowRegionMode(on: Boolean): String {
        if (rowRegionsActive == on) return "已是该模式"
        rowRegionsActive = on
        var err = ""
        try {
        val d = dialog
        if (d != null && on) {
            // 逐行区域接管：窗级模糊必须归零、窗背景透明，否则整窗一块会把区域盖住
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) d.window?.setBackgroundBlurRadius(0)
            }
            runCatching {
                d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            }
        }
        } catch (t: Throwable) {
            err = t.javaClass.simpleName + ":" + (t.message ?: "")
        }
        // 半径与窗背景只留一个出口：按「当前行数 + 承载档」重落，避免两条路各写一份
        runCatching { syncWindowBlurForRows(force = true) }
        runCatching { refreshRowMaterials() }
        // 行间缝：分开是 6dp，连成一条是 1dp
        runCatching { applyRowGaps() }
        runCatching { syncWindowHeight() }
        return err
    }

    internal fun detachWindow(view: View) {
        val d = dialog
        stopRegionPump()
        splitSlots.forEach { detachSlot(it, returnToStack = false) }
        // 材质回到系统模糊后不再需要背景快照：不重拍、不补拍（省一次 screencap）
        GlassSnapshot.stopLive()
        unregisterCrossBlurListener()
        regionFailed = false
        windowBlurOn = false
        windowBlurMulti = true
        windowBlurApplied = false
        dialog = null
        GlassStyle.nativeBlur = false
        if (d != null) runCatching { d.dismiss() }
        else runCatching { wm.removeViewImmediate(view) }
    }

    /** 实况让位的纵向动画：和 resize 动画分开，免得互相 cancel */
    internal var reflowAnimator: android.animation.ValueAnimator? = null
    /** 手指还在屏幕上：这时不动 y，等松手再让位，否则会跟拖拽打架 */
    internal var gestureActive = false
    internal var pendingReflow = false
    internal val liveReserveHook: () -> Unit = { reflowForLiveReserve() }
    /** 转屏：横屏 0 与竖屏设置值是两套口径，窗口不会自己重算，必须手动落一次 */
    internal val configHook: () -> Unit = { reflowForConfig() }

    /**
     * 位置页「直接调真实胶囊」模式：这扇窗里现在装的是调整用的示例消息。
     * 退出页面要把这条示例收掉；期间来了真消息就换成真消息，退出时不再去动它。
     */
    internal var adjustSample = false
    internal var adjustInjecting = false
    internal val ADJUST_HOLD_MS = 60 * 60 * 1000L

    init {
        LiveReserve.observe(liveReserveHook)
        // 小面板落位要实时底边：窗口只在改高时刷新 bigPanelBottomPx，
        // 被让位/下滑/拆窗那一帧是旧值，面板就会压上大胶囊。
        // 实测底边走弱引用注册表：旧实例销毁后自动退出，不再把旧窗/隐身窗的底边串进 max。
        DockBus.registerLiveBig(this)
    }
    internal var background: GradientDrawable? = null
    internal var artView: ImageView? = null
    internal var titleScroll: ScrollingText? = null
    internal var subScroll: ScrollingText? = null
    internal var buttonRow: LinearLayout? = null
    internal var progressBar: android.widget.SeekBar? = null

    /** 音乐岛窗口里的第二条：新消息大胶囊。和音乐共用 root/stack，不再另开窗口 */
    internal var stack: LinearLayout? = null
    internal var musicBlock: FrameLayout? = null
    internal var messageRow: LinearLayout? = null
    internal var messageIcon: ImageView? = null
    internal var messageTitle: TextView? = null
    internal var messageSub: TextView? = null
    internal var messageCount: TextView? = null
    internal var messageShowing = false

    /**
     * 拆窗行被上滑/横滑收掉的时刻。窗在手指还没离屏时被撤掉，系统会把余下的手势
     * 重新分发给下面的主窗（一个新的 DOWN），表现就是「上滑拆窗胶囊，主胶囊也被一起带走」。
     * 这段时间内主窗收到的新手势一律吞掉。
     */
    @Volatile internal var splitSwipeGuardAt = 0L
    internal var swallowGesture = false

    // 附加行（不计入收纳小胶囊）：下载任务、通话、导航。回缩策略见 residencyRules 表
    internal var callRow: CallCapsuleRow? = null
    internal var downloadRow: DownloadCapsuleRow? = null
    internal var navRow: NavCapsuleRow? = null

    /** 下载行内容：面板自动收起时它跟着一起收，但内容留在这里，展开时原样挂回去 */
    internal data class DownloadContent(
        val key: String,
        val pkg: String,
        val line1: String,
        val line2: String,
        val pct: Int,
        val paused: Boolean,
        val onOpen: (() -> Unit)?,
        val onCancel: (() -> Unit)?
    )
    internal var downloadContent: DownloadContent? = null
    /** 面板是被自动收起/整块关掉时把下载行一起带走的：等下次展开再挂回来 */
    internal var downloadSuppressed = false
    internal var navShowing = false
    internal var navKey: String? = null
    internal var navOpenAction: (() -> Unit)? = null
    internal var callShowing = false
    internal var downloadShowing = false

    // ---- P1 宿主镜像：真实行的文案/动作留在 App 侧，供 HostBigMirror 组快照 ----
    internal var callPkg: String = ""
    internal var callCallerText: String = ""
    internal var callStatusText: String = "通话"
    internal var callAnswered = false
    internal var callCanAnswer = false
    internal var callCanEnd = false
    internal var callAnswerAction: (() -> Unit)? = null
    internal var callStartedUptime = 0L
    internal var lastMsg: IslandMessage? = null
    internal var lastMsgCount = 0
    @Volatile internal var mirrorMode = false
    /** 这一局已经交给宿主（快照在发），但还没拿到首帧回执——此时 App 仍可见 */
    @Volatile internal var mirrorArmed = false
    internal var mirrorArmedAt = 0L
    /** 「模型未就绪，暂不隐身」诊断限频（避免每拍刷新都记一条） */
    internal var mirrorWaitLogAt = 0L
    internal var mirrorWaitLogSig = ""
    /** 这一局整窗入场真正起跑的时刻：交给宿主时要把这段已跑的时间带过去 */
    internal var enterStartedAt = 0L
    /** 这一局建窗的时刻：没有入场动画时用它算「观众已经看了多久」 */
    internal var sessionStartedAt = 0L
    /**
     * 这次收起是手势划走的时刻。
     * 用户口径 12-07：手势一律「淡出」，不接右出。App 自绘时手势本身已经把窗淡到 0；
     * 注入模式下窗是宿主的，所以这个时刻要随快照带过去，让宿主走原地淡出而不是右出。
     */
    internal var gestureCloseAt = 0L
    internal var downloadSuppressLogPct = -100
    internal var downloadSuppressLogAt = 0L
    internal var callKey: String? = null
    internal var downloadKey: String? = null
    internal var callStartedAt = 0L
    /** 通话中的音频路由：true = 扬声器，false = 听筒 */
    internal var callSpeakerOn = false
    /** 通话通知自带的「免提」动作：有它就直接点，最可靠 */
    internal var callSpeakerAction: (() -> Unit)? = null
    /**
     * 通话行是否被「显式结束」（挂断 / 通知被撤 / 用户手动收起）。
     * 只有为 true 时 hide() 才允许把通话一起带走 —— 其余一切自动收起路径
     * （计时到点、宿主兜底、整组中继）都在通话在屏时被挡回去。
     */
    internal var callEndRequested = false
    /** 最后一次消息行内容更新的时刻：收起时用它判断「刚出来就要被收」 */
    internal var lastMessageShownAt = 0L
    /** 整块收起开始的时刻：退场动画期间来的新消息可以把收起撤回去 */
    internal var collapseAt = 0L
    internal var callBaseSub = ""
    // 附加行（下载/通话/导航）各行动画分开存：以前共用一个字段，
    // 两行几乎同时进出场时后一个会把前一个 cancel 掉，前一行卡在半路、它的 done 也永远不回调。
    internal val extraInAnimators = HashMap<View, android.animation.ValueAnimator>()
    internal val extraOutAnimators = HashMap<View, android.animation.ValueAnimator>()
    /** 行被收掉后，下面各行上滑补位用的纵向位移动画（不改动其他行的状态/计时） */
    internal val reflowAnimators = HashMap<View, android.animation.ValueAnimator>()
    /** 面板变矮时窗口高度自己也是一条动画：底边和行的上滑同步 */
    internal var heightAnimator: android.animation.ValueAnimator? = null
    /** 最近一次真正落到 WindowManager 的主窗几何时刻：DockBus 实测底边用它判断是否新鲜 */
    @Volatile internal var lastLiveGeometryAt = 0L
    /** 同帧批量收行时把多次 syncWindowHeight 合并到下一拍，只按最终存活行下发一次目标高度 */
    private var heightSyncPosted = false
    private var pendingHeightSyncAnimated = false
    /** 窗高正在走曲线：期间不要重排槽位，否则每帧都按中间高度重算一次 y */
    internal var heightAnimating = false
    /** 曲线期间被推迟的重排，动画结束补一次 */
    internal var relayoutPendingWhileAnimating = false
    /** 计时自愈的节流：最后检查时刻 */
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
    internal fun residencyRules(): List<MediaIslandRowResidency.Rule> =
        MediaIslandRowResidency.rules(
            music = musicRowVisible(),
            message = messageShowing,
            download = downloadShowing,
            nav = navShowing,
            call = callShowing
        )

    /** 常驻行在场：整块不自动回缩 */
    internal fun persistentRowPresent(): Boolean =
        MediaIslandRowResidency.persistentPresent(residencyRules())

    internal fun blocksAutoCollapse(): Boolean = persistentRowPresent()

    /**
     * 给整组计时兜底（CapsuleCountdown.closeVisible）用的公开闸门：
     * 通话这类常驻行还在时，到点只能收各自的行，绝不能整块撤窗把通话一起收掉。
     */
    fun holdsAutoCollapse(): Boolean = blocksAutoCollapse()

    /** 当前挡住回缩的行名（写进诊断日志） */
    internal fun blockingLabels(): String =
        MediaIslandRowResidency.blockingLabels(residencyRules())

    /** 横滑/点击要执行的业务动作：挂断、取消下载、打开 */
    internal var callEndAction: (() -> Unit)? = null
    internal var callOpenAction: (() -> Unit)? = null
    internal var downloadCancelAction: (() -> Unit)? = null
    internal var downloadOpenAction: (() -> Unit)? = null
    /** 消息行自己的回缩计时：不占用 CapsuleCountdown 的整组 action，音乐到时只收音乐 */
    internal var messageHideRunnable: Runnable? = null
    internal var messageTap: (() -> Unit)? = null
    /** 这次 ACTION_DOWN 是否落在消息胶囊上，供 container 的 OnClick 区分点击目标 */
    internal var tapOnMessage = false
    /** 正在整块回缩/撤窗：这时小面板要立刻回基准位，不能再按旧高度让位 */
    internal var closing = false

    internal var durationMs = 0L
    internal val tickHandler = Handler(Looper.getMainLooper())

    internal var controller: MediaController? = null
    internal var callback: MediaController.Callback? = null

    internal var currentPkg = ""
    internal var docked = false
    internal var animator: android.animation.ValueAnimator? = null
    internal var enterAnimator: android.animation.ValueAnimator? = null
    internal var enterContentView: View? = null
    /** 被「先让小胶囊下移」压住的入场起跑动作，等让位结束后手动放行 */
    internal var pendingEnterStart: ((Long) -> Unit)? = null
    internal var pendingEnterBatch: Long = -1L
    internal var pendingEnterView: View? = null
    /**
     * 整窗入场还在收批时建出来的拆窗入场动作：全部攒着，等主窗真起跑那一刻统一放行，
     * 各扇按自己的 0/80/160 从同一个时间基准起步。
     */
    internal val pendingSplitEnters = ArrayList<Triple<CapsuleRowWindow, View, Int>>()
    /** 同一拍退场的错开基准：一次「拍」= 48ms 内先后到点的行 */
    internal var exitWaveAt = 0L
    internal var exitWaveCount = 0
    /** 消息行新增时的左入动画：换一条消息要能被打断 */
    internal var messageRowAnimator: android.animation.ValueAnimator? = null
    /** 音乐行新增（窗口里原本只有消息）时的左入动画 */
    internal var musicRowAnimator: android.animation.ValueAnimator? = null
    internal var exitAnimator: android.animation.ValueAnimator? = null

    /** 整窗右出用的独立 animator：别和行自己的 exitAnimator 抢同一个字段 */
    internal var windowExitAnimator: android.animation.ValueAnimator? = null

    /** 右出没回调时的兜底摘窗 */
    internal var exitFallback: Runnable? = null

    /**
     * 退场代数：每一局新展开（ensureWindow）都 +1。
     * 上一局的右出动画/兜底回调醒来时若代数已变，说明窗口已被新一局接管，
     * 绝不能再调用全局的 safeTeardown() 把新窗连根摘掉。
     */
    internal var exitSeq = 0

    /** 进 hide() 之前退场动画已经演完（逐行右出 / 上滑上浮淡出）：hide 只负责摘窗，别再飞一次 */
    internal var exitAnimatedBeforeHide = false

    /** 正在右出：窗还在画，但对外一律按"已经不在"回答 */
    @Volatile
    internal var exiting = false

    /** dev-1299：本次收起是面板下拉/实况展开触发的强制右出，绕开通话常驻拦收 */
    internal var forceExitForInterrupt: Boolean = false
    /** 划走某一行时的飞出动画 */
    internal var rowFlyAnimator: android.animation.ValueAnimator? = null
    /** 收起时逐行走的那两条（音乐 → 消息） */
    internal var rowExitAnimator: android.animation.ValueAnimator? = null
    /** 这次收起是「点击跳应用」发起：走和小面板一致的逐行右出 */
    internal var jumpExit = false

    internal var lastNotification: Notification? = null

    /** 封面去重与共享由独立 binder 持有；窗口重建时调用 reset。 */
    internal val artBinder = MediaArtBinder(context) { artView }

    /** 左右滑“暂停并关岛”后的异步暂停确认与自动重弹抑制。 */
    internal val pausedAwayGate = MediaPausedAwayGate()

    /**
     * 用户手动把音乐行滑走、但消息行还在：只压住音乐行，
     * 不能让轮询/歌词刷新又把音乐岛建回来（「上划后自动弹出」就是这个洞）。
     * 只有点花、换播放器/新会话或 dismissAll 才清掉。
     */
    internal var musicRowHiddenByUser = false
    // 整组 5s 到点收掉音乐行后，必须把「行已不在」记成状态：
    // 播放器的歌词/进度刷新仍会走 show/showFromSession，不能因为 musicBlock 还是 GONE
    // 就又把它设回 VISIBLE（18:49:07.469 收了，18:49:08.896 又 GLASS/ENTRY 长回来）。
    // 只有换会话、换歌、用户点开（force）或暂停→播放才解除。
    internal var musicRowTimedOut = false
    /** 整组到点把音乐行收掉的时刻：到点后的一小段窗口里不许任何刷新把它重建回来 */
    internal var musicTimedOutAt = 0L
    /**
     * 到点收行后的重建冷却。
     *
     * 08:14:02 的日志：01.809 整组到点收掉音乐行，02.254 高度又回到 122dp（2 行），
     * 封面来源=session —— 250ms 后同一首歌又长回来了。根因是收行时把 controller 摘了，
     * lastPlayingSeen 落回 false，下一条播放器刷新就把「还在播」判成「暂停→播放」，
     * 于是 justStartedPlaying 把 musicRowTimedOut 清掉，直接重建。
     * 这点时间窗里不可能是用户真的点了播放，一律按状态抖动处理：只认超过 1.5 秒的跃迁。
     */

    /** 用户从迷你图标手动展开：展开后短时间内不自动回缩（8 秒后回归自动回缩） */
    internal var userExpanded = false
        set(value) {
            field = value
            if (value) userExpandedAt = android.os.SystemClock.elapsedRealtime()
        }
    internal var userExpandedAt = 0L

    /** 被左右滑走的包名：同一会话不再自动弹回，换播放器才清掉 */
    internal var dismissedPkg: String? = null

    /** 用户划走过一次：在通知被移除前不再自动弹回来 */
    internal var suppressed = false

    /** 用户点过胶囊收成花朵：之后歌词怎么换、怎么切歌都不许自己再弹出来 */
    internal var collapsed = false

    /** 用户手动收起的标记：只有点小花或换成另一个播放器才清除 */
    internal var manuallyCollapsed = false

    /** 最近会话 token 与标题记忆，用于新会话判定和切歌回调。 */
    internal val sessionIdentity = MediaSessionIdentityMemory()

    /**
     * 上一次「看到的」播放态。只用来识别「暂停 → 播放」这一次真实跃迁：
     * 收起之后用户自己点了播放，应该按「开始播放时自动弹出」重新展开；
     * 而在播时换歌词、刷进度都不算跃迁，不许把收起的岛弹回来。
     */
    internal var lastPlayingSeen = false

    /** 划走后的回调，App 可用来做后续处理 */
    var onDismissed: (() -> Unit)? = null
    internal var lastSnapshot = IslandPrefs.Snapshot(
        IslandPrefs.DEFAULT_Y_DP, IslandPrefs.DEFAULT_X_DP, IslandPrefs.DEFAULT_WIDTH_PERCENT
    )

    internal val islandGeometry: MediaIslandGeometry by lazy {
        MediaIslandGeometry(object : MediaIslandGeometry.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val stack: LinearLayout? get() = this@MediaIslandView.stack
            override val lastSnapshot: IslandPrefs.Snapshot get() = this@MediaIslandView.lastSnapshot
            override val messageShowing: Boolean get() = this@MediaIslandView.messageShowing

            override fun musicRowVisible(): Boolean = this@MediaIslandView.musicRowVisible()
            override fun panelRowsEmpty(): Boolean = this@MediaIslandView.panelRows().isEmpty()
        })
    }

    internal fun dp(value: Int): Int = islandGeometry.dp(value)

    internal fun statusBarHeightPx(): Int = islandGeometry.statusBarHeightPx()

    internal fun safeY(requestedDp: Int): Int = islandGeometry.safeY(requestedDp)

    internal fun layoutY(yDp: Int): Int = islandGeometry.layoutY(yDp)

    internal fun layoutX(xDp: Int): Int = islandGeometry.layoutX(xDp)

    internal fun screenW(): Int = islandGeometry.screenW()

    internal fun windowWidth(snap: IslandPrefs.Snapshot): Int = islandGeometry.windowWidth(snap)

    internal fun slackPx(): Int = islandGeometry.slackPx()

    internal fun applyStackWidth(snap: IslandPrefs.Snapshot) = islandGeometry.applyStackWidth(snap)

    internal fun restY(yDp: Int): Int = islandGeometry.restY(yDp)

    internal val showGate: MediaShowGate by lazy {
        MediaShowGate(object : MediaShowGate.Host {
            override val context: Context get() = this@MediaIslandView.context
            override var lastSnapshot: IslandPrefs.Snapshot
                get() = this@MediaIslandView.lastSnapshot
                set(value) { this@MediaIslandView.lastSnapshot = value }
            override var lastNotification: Notification?
                get() = this@MediaIslandView.lastNotification
                set(value) { this@MediaIslandView.lastNotification = value }
            override val root: View? get() = this@MediaIslandView.root
            override fun musicRowVisible(): Boolean = this@MediaIslandView.musicRowVisible()
            override fun playingNowOf(pkg: String): Boolean = this@MediaIslandView.playingNowOf(pkg)
            override var lastPlayingSeen: Boolean
                get() = this@MediaIslandView.lastPlayingSeen
                set(value) { this@MediaIslandView.lastPlayingSeen = value }
            override var dismissedPkg: String?
                get() = this@MediaIslandView.dismissedPkg
                set(value) { this@MediaIslandView.dismissedPkg = value }
            override val pausedAwayGate: MediaPausedAwayGate get() = this@MediaIslandView.pausedAwayGate
            override var collapsed: Boolean
                get() = this@MediaIslandView.collapsed
                set(value) { this@MediaIslandView.collapsed = value }
            override var manuallyCollapsed: Boolean
                get() = this@MediaIslandView.manuallyCollapsed
                set(value) { this@MediaIslandView.manuallyCollapsed = value }
            override var suppressed: Boolean
                get() = this@MediaIslandView.suppressed
                set(value) { this@MediaIslandView.suppressed = value }
            override var musicRowHiddenByUser: Boolean
                get() = this@MediaIslandView.musicRowHiddenByUser
                set(value) { this@MediaIslandView.musicRowHiddenByUser = value }
            override var musicRowTimedOut: Boolean
                get() = this@MediaIslandView.musicRowTimedOut
                set(value) { this@MediaIslandView.musicRowTimedOut = value }
            override fun sessionStatePlaying(): Boolean = this@MediaIslandView.sessionStatePlaying()
            override val sessionIdentity: MediaSessionIdentityMemory
                get() = this@MediaIslandView.sessionIdentity
            override var userExpanded: Boolean
                get() = this@MediaIslandView.userExpanded
                set(value) { this@MediaIslandView.userExpanded = value }
            override val progressController: MediaProgressController
                get() = this@MediaIslandView.progressController
            override var musicTimedOutAt: Long
                get() = this@MediaIslandView.musicTimedOutAt
                set(value) { this@MediaIslandView.musicTimedOutAt = value }
            override var currentPkg: String
                get() = this@MediaIslandView.currentPkg
                set(value) { this@MediaIslandView.currentPkg = value }
            override var closing: Boolean
                get() = this@MediaIslandView.closing
                set(value) { this@MediaIslandView.closing = value }
            override val musicBlock: View? get() = this@MediaIslandView.musicBlock
            override fun ensureWindow(snapshot: IslandPrefs.Snapshot, force: Boolean): Boolean =
                this@MediaIslandView.ensureWindow(snapshot, force = force)
            override fun fillMusicContentIfPossible() = this@MediaIslandView.fillMusicContentIfPossible()
            override fun syncWindowHeight() = this@MediaIslandView.syncWindowHeight()
            override fun render(notification: Notification, pkg: String) =
                this@MediaIslandView.render(notification, pkg)
            override fun animateMusicRowIn() = this@MediaIslandView.animateMusicRowIn()
            override fun mirrorTick() = this@MediaIslandView.mirrorTick()
            override fun isPlayingState(ctrl: MediaController?): Boolean =
                this@MediaIslandView.isPlayingState(ctrl)
            override fun bindControllerDirect(controller: MediaController) =
                this@MediaIslandView.bindControllerDirect(controller)
            override fun renderFromSession(controller: MediaController, pkg: String) =
                this@MediaIslandView.renderFromSession(controller, pkg)
            override fun scheduleAutoCollapse() = this@MediaIslandView.scheduleAutoCollapse()
            override val docked: Boolean get() = this@MediaIslandView.docked
            override fun isMessageShowing(): Boolean = this@MediaIslandView.messageShowing
            override fun isTitleOrButtonsEmpty(): Boolean =
                titleScroll?.currentText().isNullOrBlank() || (buttonRow?.childCount ?: 0) == 0
        })
    }

    fun show(
        notification: Notification,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean = showGate.show(notification, pkg, snapshot, force)

    // 方案 A：showFromSession 委托给 showGate（见 MediaShowGate.kt）
    fun showFromSession(
        controller: MediaController,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean = showGate.showFromSession(controller, pkg, snapshot, force)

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
                MediaArtDecoder.fromNotification(context, notification) != null
            val shownByNotification = runCatching { show(notification, pkg, snapshot, force) }
                .onFailure {
                    MediaRenderDiagnostics.record(
                        context, "SHOW", "通知路径展开异常，回退会话", it, " pkg=$pkg"
                    )
                }.getOrDefault(false)
            if (shownByNotification) {
                // 无论通知里有没有内容，都用会话再补一遍标题/歌手/封面，缺什么补什么
                runCatching {
                    bindControllerDirect(controller)
                    renderFromSession(controller, pkg)
                }.onFailure {
                    MediaRenderDiagnostics.record(context, "RENDER", "会话补渲染异常", it)
                }
                if (!hasInfo) scheduleAutoCollapse()
                // 通知路径成功后还要用 MediaSession 补标题/歌手/封面：补完必须立刻重推一帧，
                // 否则宿主拿到的是补内容前那一帧空标题快照，要等下一次 1.2s 刷新才补上。
                mirrorTick()
                return true
            }
        }
        if (showFromSession(controller, pkg, snapshot, force)) {
            runCatching {
                bindControllerDirect(controller)
                renderFromSession(controller, pkg)
            }.onFailure {
                MediaRenderDiagnostics.record(context, "RENDER", "会话渲染异常（无通知）", it)
            }
            // 同上：showFromSession 内的 mirrorTick 发生在 bind/render 之前，
            // 这里补完会话元数据后必须再推一帧，宿主首帧才有歌名/封面。
            mirrorTick()
            return true
        }
        return false
    }

    /** 会话还在、包名匹配：只刷新状态，不重新弹窗 */
    fun refreshFromSession(controller: MediaController) {
        if (root == null) return
        // dev-950：会话刷新来自 MediaSessionManager 回调，任何脏数据（如 Icon 封面）
        // 都不能逃出去杀掉 App 进程；捕获后记诊断，保留已在屏窗口。
        runCatching {
            bindControllerDirect(controller)
            renderFromSession(controller, currentPkg)
        }.onFailure {
            MediaRenderDiagnostics.record(context, "RENDER", "会话刷新异常", it)
        }
        // 会话回调也可能只走 refreshFromSession（没有新的通知到达）：这里补推一帧宿主镜像，
        // 否则宿主里的歌词/播放态要等到下一次 1.2s 轮询才更新。
        mirrorTick()
        // 1.2 秒轮询的刷新只更新歌词/进度，绝不能重置回缩计时；
        // 之前这里每刷一次就重排 3 秒，音乐岛于是永远不收。
    }

    /**
     * 窗口已经存在、但音乐行可能是“有壳没内容”的状态时，用缓存通知 + 当前会话补齐。
     * 番茄畅听的通知是自定义视图，extras 经常为空；只拿它 render 会留下空封面/空标题。
     */
    internal fun fillMusicContentIfPossible() {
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

    internal fun bindControllerDirect(controller: MediaController) {
        MediaControllerConnections.unregister(this.controller, callback)
        this.controller = controller
        val cb = makeControllerCallback()
        callback = cb
        MediaControllerConnections.register(controller, cb)
        updateButtonsState(controller.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    /** 只在封面真的换了才重设；allowIcon=false 时宁可留空也不换成应用图标 */
    internal fun applyArt(
        bitmap: android.graphics.Bitmap?,
        pkg: String,
        allowIcon: Boolean,
        source: String = "session"
    ) = artBinder.apply(bitmap, pkg, allowIcon, source)

    /**
     * 音乐行「不许空着」：番茄畅听这类通知 extras 常年为空，会话 metadata 在切歌瞬间也可能空，
     * 两路都空时行里就只剩一块黑壳（用户说的「音乐岛没有显示内容」）。
     * 这里兜一手：标题空就写应用名，副标题空就写包名，封面空就退回应用图标。
     */
    internal fun ensureRowHasContent(pkg: String, title: String, sub: String) {
        MediaRowContentFallback.fillTextAndIcon(
            context = context,
            pkg = pkg,
            title = title,
            sub = sub,
            titleView = titleScroll,
            subView = subScroll,
            artView = artView
        )
        if (buttonRow?.childCount == 0) {
            runCatching { buttonsFrom(lastNotification) }
                .onFailure { android.util.Log.d("DynamicIsland", "fallback buttons failed: ${it.message}") }
        }
    }

    internal val islandDiagnostics: MediaIslandDiagnostics by lazy {
        MediaIslandDiagnostics(object : MediaIslandDiagnostics.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val dialog: Dialog? get() = this@MediaIslandView.dialog
            override val titleScroll: ScrollingText? get() = this@MediaIslandView.titleScroll
            override val subScroll: ScrollingText? get() = this@MediaIslandView.subScroll
            override val artView: ImageView? get() = this@MediaIslandView.artView
            override val buttonRow: LinearLayout? get() = this@MediaIslandView.buttonRow
            override val musicBlock: View? get() = this@MediaIslandView.musicBlock
            override val messageRow: View? get() = this@MediaIslandView.messageRow
            override val messageWindow: CapsuleRowWindow? get() = this@MediaIslandView.msgWin

            override fun musicVisible(): Boolean = this@MediaIslandView.musicRowVisible()
            override fun visibleRows(): List<View> = this@MediaIslandView.visibleRowList()
            override fun buttonRectsText(): String = this@MediaIslandView.buttonRectsText()
            override fun messageWindowDiag(): String =
                runCatching { this@MediaIslandView.messageSlot.win?.diag() }.getOrNull() ?: "消息窗=无"
            override fun musicWindowDiag(): String =
                runCatching {
                    this@MediaIslandView.splitWinOf(this@MediaIslandView.musicBlock)?.diag()
                        ?: "音乐窗=主窗"
                }.getOrNull() ?: "音乐窗=无"
        })
    }

    fun contentDiag(): String = islandDiagnostics.contentDiag()

    fun materialDiag(): String = islandDiagnostics.materialDiag()

    fun landscapeDiag(): String = islandDiagnostics.landscapeDiag()

    fun persistLandscapeScene(reason: String) = islandDiagnostics.persistLandscapeScene(reason)

    internal fun buttonRectsText(): String = MediaButtonBinder.describeRects(buttonRow)

    internal fun render(notification: Notification, pkg: String) {
        // dev-940：番茄畅听等自定义通知的 extras 可能为 null；不能直接 return，
        // 否则窗口已建、音乐行可见，却永远不补标题/封面/按钮，只剩一条带占位圆和进度线的空胶囊。
        val text = MediaNotificationContent.readNotificationText(notification)

        val notifArt = MediaArtDecoder.fromNotification(context, notification)
        // 通知里的 largeIcon 常常就是应用图标，会话里的才是真正的专辑封面 → 会话优先
        // 三路兜底：会话封面 → 通知 largeIcon → 进程内缓存的 NowArt（宿主里那份也一样）
        val artChoice = MediaArtDecoder.choose(MediaArtDecoder.fromMetadata(context, controller?.metadata), notifArt, NowArt.bitmap)
        applyArt(artChoice.bitmap, pkg, allowIcon = true, source = artChoice.source)

        // 控制器的 token 没变就不要重绑：一重绑状态会短暂回到 NONE，按钮图标就会跟着来回跳
        // 先绑控制器再读 metaTitle：通知 extras 为空时，标题/歌手只能从会话元数据补。
        if (controller?.packageName != pkg || controller == null) {
            runCatching { bindController(notification, pkg) }
                .onFailure { android.util.Log.d("DynamicIsland", "bindController failed: ${it.message}") }
        }

        val metaTitle = MediaNotificationContent.sessionTitle(controller)
        val metaArtist = MediaNotificationContent.sessionArtist(controller)
        val displayTexts = MediaNotificationContent.resolveDisplayTexts(text, metaTitle, metaArtist)
        if (displayTexts.title.isNotBlank()) titleScroll?.setContent(displayTexts.title)
        if (displayTexts.subtitle.isNotBlank()) subScroll?.setContent(displayTexts.subtitle)
        ensureRowHasContent(pkg, displayTexts.title, displayTexts.subtitle)

        // 三个键只画一次，之后一律由会话状态驱动，避免每次歌词更新都重排一遍按钮
        if (buttonRow?.childCount == 0) {
            runCatching { buttonsFrom(notification) }
                .onFailure { android.util.Log.d("DynamicIsland", "buttons failed: ${it.message}") }
        }
        updateButtonsState(controller?.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    /**
     * dev-1299：面板下拉 / 实况展开时，所有展开的大胶囊立即按右出退场。
     * 绕开通话常驻保护；花/胶囊盒不动。
     */
    fun exitAllRightForInterrupt(reason: String) {
        if (root == null || params == null || exiting) {
            forceExitForInterrupt = false
            return
        }
        gestureCloseAt = 0L
        forceExitForInterrupt = true
        IslandTapDiag.recordEvent(
            context, "HIDE", "大胶囊面板", "CapsuleInterrupt",
            "强制右出退场 原因=$reason 通话=$callShowing 消息=$messageShowing 音乐=${musicRowVisible()}"
        )
        dismissAll()
    }

    fun hide() = hide(keepMessage = true)

    /**
     * 只收音乐，不撤消息行：音乐停了/通知被撤时大胶囊面板要留下来继续显示最新消息，
     * 消息行自动升到第一行，面板高度从 122 回到 58，小面板跟着上移。
     */
    internal fun hideMusicOnly(
        reason: String = "音乐结束",
        manual: Boolean = false,
        playbackStopped: Boolean = false
    ) {
        if (manual) gestureCloseAt = SystemClock.uptimeMillis()
        // 幂等：拆窗上滑是「先播完淡出再回调收行」，期间可能被别处再叫一次；
        // 已在退场队列里也不能再起第二条 230ms 右出（18:21:54.535 / .838 的重复音乐 EXIT）。
        if (!musicRowVisible() || isLeaving(musicBlock)) return
        FlowerLoopDiag.event(
            "Music", "收音乐行",
            "r=$reason manual=$manual stopped=$playbackStopped live=${DockBus.musicLive} docked=${DockBus.mediaDocked}",
            dedupeMs = 300L
        )
        // 本轮手动结束：作废点花那次的整组截止时间，别让旧 deadline 给音乐续命/提前收
        CapsuleCountdown.clearSession()
        if (manual) {
            musicRowHiddenByUser = true
        } else {
            // 自动收行（含整组 5s 到点）之后，同一首歌的刷新不许再把行重建。
            musicRowTimedOut = true
            musicTimedOutAt = SystemClock.uptimeMillis()
        }
        // 音乐可能已经拆到自己的窗里（通话占着第一行时）：这时主窗的几何/透明度
        // 从来没被它带动过，收它只需要摘窗，别再拿主窗 params 做一遍上浮还原。
        val musicInSplitWindow = splitSlots.any { it.row != null && it.row === musicBlock && it.win != null }
        CapsuleCountdown.hideMusic()
        // 刚被横滑「扔掉」时，pause() 是异步下发的，这一瞬间 sessionStatePlaying() 还可能是 true。
        // 直接采信它会把 musicLive 写成 true —— 花立刻重新长出来，看起来像「划不掉」。
        // 暂停回调路径已经明确知道当前不在播，不能再被控制器里尚未刷新的旧 PLAYING 拽回去。
        DockBus.musicLive = !playbackStopped && !pausedAwayGate.isAway && sessionStatePlaying()
        stopTick()
        cancelAutoCollapse()
        DockBus.mediaExpanded = false
        DockBus.mediaDocked = false
        // 音乐是整块面板里唯一一行：**不能先清内容再收窗**，否则右出时就是一枚空壳
        // （文字/封面都在 resetRow / GONE 那一步被抹掉了）。窗口带着内容滑出去，
        // 清理统一留给 hide() 的 teardown：视觉上整颗胶囊飞走，而不是壳在飞、字先没了。
        val musicIsLastRow = panelRows().let { it.size == 1 && it[0] === musicBlock }
        if (musicIsLastRow) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "音乐行", "MediaIslandView",
                "原因=$reason 唯一行→整窗右出（非手势）"
            )
            hideInternal(keepMessage = false, playbackStopped = playbackStopped)
            return
        }
        resetRow(musicBlock)
        val removedTop = musicBlock?.top ?: 0
        val before = topsBeforeHidden(musicBlock).toMutableMap()
        // 拆窗行还在各自独立窗里时不计入主窗可见行：补记它原来的槽位，
        // 收完音乐回栈后补位动画才知道要上滑多少，别在第一行位置留一条空槽。
        val wasSplit = splitWins.isNotEmpty()
        if (wasSplit) {
            splitSlots.forEach { slot ->
                slot.row?.let { before[it] = dp(HEIGHT_DP + gapDp()) }
            }
        }
        fun finishMusicHide() {
        musicBlock?.visibility = View.GONE
        // 音乐行走了但整块再没有别的行：整扇窗必须撤掉，不能留下 58dp 空壳。
        // 判的是整块面板（含拆到独立窗的行），不能只判消息 —— 否则音乐一收就把通话/下载一起带走。
        if (panelRows().isEmpty()) {
            hideInternal(keepMessage = false, playbackStopped = playbackStopped)
            return
        }
        // 上滑收音乐时，窗是跟着音乐行一起上浮 + 淡到 0 的（rowWindowSync 整窗跟手）。
        // 消息要留下补位，所以必须把窗的位置和透明度拉回静止态 —— 否则消息行回到
        // 第一行时窗还是「被带走」的样子，内容看不见，只剩一条空槽。
        // 音乐本身在拆窗时不用管主窗：它自己的窗被摘掉，主窗一直是干净的。
        if (!musicInSplitWindow) params?.let { p ->
            val snap = lastSnapshot
            p.x = layoutX(snap.xDp)
            p.y = restY(snap.yDp)
            // 直接用最终透明度。以前这里拆窗情形先置 0f 再淡入 140ms，
            // 和 190ms 的窗高收缩叠在一起，观感就是「音乐一走，整块跟着没了一下」。
            p.alpha = windowBaseAlpha
            resetFollowAlpha()
            root?.let { runCatching { relayout(it, p, followSplit = false) } }
        }
        afterExtraRowChanged(shrink = true)
        // 接手的那一行是从下面补上来的：统一走补位位移，别让主行硬跳一行。
        if (!musicInSplitWindow) animateRowReflow(before, removedTop)
        // 兜底：收缩动画若被下一次刷新打断，下一帧把窗高强制落到目标值，
        // 别在音乐行位置留下一条空槽
        root?.post { syncWindowHeight(animated = false) }
        MediaControllerConnections.unregister(controller, callback)
        callback = null
        controller = null
        }
        // 统一退场：在独立窗里就整扇窗右出 230ms 再收行（和通话/下载/消息一个口径），
        // 还在主窗里就直接收。以前这里是无条件置 GONE，音乐是唯一「瞬间消失」的行。
        // 日志要在退场之前：以前打在 finishMusicHide 里，行已经飞出屏了才记「超时」，
        // 日志顺序看着像「先灰溜溜飞走，再宣布超时」。
        IslandTapDiag.recordEvent(
            context, "HIDE", "音乐行", "MediaIslandView",
            "原因=$reason 消息=${messageShowing}"
        )
        if (musicInSplitWindow) exitRowUnified(musicBlock) { finishMusicHide() }
        else finishMusicHide()
    }

    /** 只动窗口透明度（不动行）：拆窗消息回栈后用它把整扇窗快速淡回来 */
    internal var windowAlphaAnimator: android.animation.ValueAnimator? = null

    /**
     * 新一局展开接管上一局尚未结束的退场：
     * 取消整窗右出动画与兜底、清 exiting、还原容器 alpha（并作废旧的退场回调）。
     * 不然新窗复用旧 root 时，旧动画的 onEnd 会在 230ms 后把新窗直接 teardown，
     * 表现为「点花后音乐胶囊不可见、但空位/透明窗还能点到」，随后整窗消失。
     */
    internal fun cancelPendingExit(): Boolean {
        val wasExiting = exiting || windowExitAnimator != null || exitFallback != null
        exitSeq++
        windowExitAnimator?.cancel()
        windowExitAnimator = null
        exitFallback?.let { handler.removeCallbacks(it) }
        exitFallback = null
        exiting = false
        // bulletOut 是把 root.alpha 一路压到 0；镜像隐身压的是内层 stack.alpha，这里还原 root 不会让宿主画时露脸
        root?.alpha = 1f
        return wasExiting
    }

    fun hide(keepMessage: Boolean) {
        hideInternal(keepMessage = keepMessage, playbackStopped = false)
    }

    internal fun hideInternal(keepMessage: Boolean, playbackStopped: Boolean) =
        coreModules.hideController.hideInternal(keepMessage, playbackStopped)

    /** 播放真的停了 / 通知被移除：把状态全清掉，下次播放可以重新弹 */
    fun dismissAll() {
        suppressed = false
        collapsed = false
        musicRowHiddenByUser = false
        sessionIdentity.clearToken()
        hide(keepMessage = false)
    }

    fun destroy() {
        runCatching { DockBus.unregisterLiveBig(this) }
        runCatching { LiveReserve.unobserve(liveReserveHook) }
        runCatching { ConfigWatch.unobserve(configHook) }
        runCatching { HostBigMirror.unbind(this) }
        reflowAnimator?.cancel()
        reflowAnimator = null
        dismissAll()
        mirrorArmed = false
        mirrorArmedAt = 0L
        mirrorMode = false
    }

    /** 有没有可以点开它的花朵：有花才允许安静地缩着 */
    /** 有落点 = 自己收着 / 本地花窗 / 宿主确实画着花（不能只看「宿主接管」开关） */
    internal fun hasHome(): Boolean =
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
        runCatching { relayout(view, p) }
        android.util.Log.d("DynamicIsland", "media capsule moved to y=${snapshot.yDp}")
    }

    /** 大胶囊面板是否真的在屏幕上（收花/收进根窗口不算） */
    fun hasWindow(): Boolean = root != null && !docked && !exiting

    /** 当前这扇窗是不是「交给宿主画」的隐身态（只量位/计时，不显示） */
    fun isMirroring(): Boolean = mirrorMode

    /** dev-958：诊断用——这一局是否已武装交给宿主（armed） */
    fun isMirrorArmed(): Boolean = mirrorArmed

    /** 大面板实际矩形（px，左上角屏幕坐标）：跨进程 carrier state 用。 */
    fun carrierFrame(): CarrierFrame? {
        val p = params ?: return null
        val v = root ?: return null
        if (v.parent == null) return null
        val sw = context.resources.displayMetrics.widthPixels
        val left = (sw - p.width) / 2 + p.x
        // 全拆窗时主窗高度会被收成 0（每行都在自己的独立窗里），只报 p.height
        // 会让宿主以为大面板已收起（16:46:45 APP 收起 @(100,247)）。
        // carrier 必须按整块面板算：主窗高度和所有拆窗行高度取最大。
        val overallHeight = maxOf(p.height, dp(panelHeightDp()))
        return CarrierFrame(left, p.y, p.width, overallHeight)
    }

    // ---------------------------------------------------------------- P1 宿主镜像

    /**
     * 注入开启时 App 这扇主窗「在，但看不见、也不吃触摸」：
     * 它继续负责量位（DockBus 让位高度）、计时、状态机；画面由 SystemUI 宿主画。
     * 关掉开关（或宿主不在画）就原样还原成 App 自绘。
     */
    internal fun mirrorTick() {
        val on = runCatching { HostBigMirror.active(context) }.getOrDefault(false)
        // 最硬的一条：注入开着、这一局已交给宿主（armed 或已隐身）、宿主没判失败
        // → App 无条件隐身到底。不看 on（active() 的回执/记账抖动）、不看回执新鲜度。
        // 19:31/19:40/19:49 三份日志都是"宿主画着、没新回执、App 自己亮了报在屏"。
        // 注入模式下写手由 App 决定：一旦交给宿主，只有关开关或宿主真失败才收回。
        // 不再看"宿主 1.6 秒内有没有回执"——回执只在快照变化时才有，静止画面没有新回执，
        // 19:31/19:40/19:49 三份日志都是"宿主画着、没新回执、App 自己亮了"。
        val prefOn = runCatching { IslandPrefs.load(context).hostBigInject }.getOrDefault(false)
        val hostLive = (mirrorArmed || mirrorMode) && prefOn && !HostBigMirror.isFailed()
        if (hostLive && !mirrorMode) {
            val nowArmed = SystemClock.uptimeMillis()
            val newlyBound = !HostBigMirror.isBoundTo(this)
            if (!mirrorArmed) {
                mirrorArmed = true
                mirrorArmedAt = nowArmed
            } else if (mirrorArmedAt <= 0L) {
                mirrorArmedAt = nowArmed
            }
            // 统一管理：provider 必须始终指向当前这扇 MediaIslandView。
            // 以前只有 !mirrorArmed 才 bind；跨局残留 armed=true 或重建实例后旧 provider
            // 仍指向已销毁的旧实例，poke 拿到空模型，宿主永远收不到首帧、App 又已隐身。
            if (newlyBound) {
                HostBigMirror.bind(
                    this,
                    context,
                    { mirrorModel() },
                    { hasWindow() && !closing }
                ) { row, event -> onHostBigEvent(row, event) }
                IslandTapDiag.recordEvent(
                    context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                    "绑定模型提供者｜实例=${System.identityHashCode(this)} armed=$mirrorArmed 行=${panelRows().size}"
                )
            }
            // 统一管理（用户定）：注入通过就由宿主画，没通过才走 API；写手在通知到达时就定，
            // 中途不换人，回执只用来判断故障。所以这里不看回执，不因回执切换写手。
            // 但隐身之前必须先确认这一拍能拼出模型：建窗中途/行还没挂好/让位锁还挂着时
            // mirrorModel() 会返回 null（15:18:34 点花音乐岛：这里先隐身、宿主又收到空模型，
            // App 和宿主两边都没画面，音乐岛 5 秒内完全看不见）。
            // 模型未就绪就先让 App 保持可见，等渲染/入场放行后的 mirrorTick 再隐身并推首帧。
            val readyModel = runCatching { mirrorModel() }.getOrNull()
            if (readyModel == null) {
                val now = SystemClock.uptimeMillis()
                val waitSig = "行=${panelRows().size} 锁=${if (DockBus.deferEnter) "defer" else ""}${if (DockBus.holdPanelYield) "hold" else ""} " +
                    "关=$closing 退=$exiting 参=${params != null} 音=${musicBlock?.visibility} 信=${messageShowing}"
                if (waitSig != mirrorWaitLogSig || now - mirrorWaitLogAt > 1000L) {
                    mirrorWaitLogAt = now
                    mirrorWaitLogSig = waitSig
                    IslandTapDiag.recordEvent(
                        context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                        "暂不隐身｜模型未就绪 $waitSig"
                    )
                }
                return
            }
            setMirrorHidden(true)
            // 隐身就要顺手把这一拍模型推给宿主。以前这里只隐身不 poke：
            // 第二局以后（mirrorArmed 还是上一局留下的 true、mirrorMode 已随收窗复位）
            // 就走进这条早退分支 → App 窗灭了、宿主手里还是空的，
            // 屏上什么都没有（12-09「注入时胶囊调整没有预览胶囊」就是这条）。
            HostBigMirror.poke(context)
            IslandTapDiag.recordEvent(
                context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                "写手=宿主→App 隐身到底（开关开着、宿主未失败，模型行=${readyModel.rows.size}）"
            )
            return
        }
        if (on != mirrorArmed) {
            // 一局一个写手：只要这一局还有行、宿主 1.6 秒内刚回执过 shown=true，
            // 就不允许在展示中途把画面抢回 App。否则屏上会先冒出整块 App 面板，
            // 或者 App 已拆好 3 个行窗又被叫回去交给宿主（15:59:31.23→31.254）。
            // 用户主动关掉开关（hostBigInject=false）时不受此限，要立刻还原。
            if (!on && prefOn && !HostBigMirror.isFailed() && panelRows().isNotEmpty()) {
                IslandTapDiag.recordEvent(
                    context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                    "保持宿主画｜开关开着 行=${panelRows().size} 原因=回执抖动"
                )
                return
            }
            mirrorArmed = on
            if (on) {
                mirrorArmedAt = SystemClock.uptimeMillis()
                HostBigMirror.bind(
                    this,
                    context,
                    { mirrorModel() },
                    // 窗口还在就算"面板开着"：行全在退场中的那一拍 panelRows() 为空，
                    // 但窗口 230ms 后才真撤，这期间不能给宿主发空快照
                    { hasWindow() && !closing }
                ) { row, event -> onHostBigEvent(row, event) }
            } else if (mirrorMode && runCatching { IslandPrefs.load(context).hostBigInject }.getOrDefault(true)
                && !HostBigMirror.isFailed()
            ) {
                // 这不是"收回自绘"，是回执/记账抖动：开关还开着、宿主也没判失败、App 正隐着身。
                // 19:40:33.704 那次就是 on 瞬时变 false → 反向锁拒绝 → App 面板亮起报在屏，
                // 但宿主这局从头到尾都在画。注入模式下写手由 App 决定，不由"谁刚才在画"决定。
                // 宿主这一拍还在屏上画（1.6s 内有 shown=true）：这次"收回"只是回执抖动
                // 或开关状态翻转，画面仍然是宿主的，App 绝不能亮。
                // 19:11:31 四行入场后，App 面板中途亮起来，屏上就是 4 条 API 大胶囊
                // 叠着 4 条宿主大胶囊——同一个位置两套像素。
                IslandTapDiag.recordEvent(
                    context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                    "暂不收回｜宿主仍在屏画着（回执抖动，不是真失败）"
                )
            } else {
                // 强制 UI：宿主失败也不许回落，App 保持隐身（花还在，等下一局再试）
                if (HostBigMirror.isFailed() &&
                    IslandPrefs.carrierMode(context) == IslandPrefs.CARRIER_UI
                ) {
                    IslandTapDiag.recordEvent(
                        context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                        "强制 UI 不回落：宿主失败仍在屏外保持隐身（行=${panelRows().size}）"
                    )
                    return
                }
                // 收回：窗口必须当场可见，别留一扇隐身空窗
                setMirrorHidden(false)
                // 背景是窗级玻璃（磨砂+描边），关掉时要按当前配置重新铺回来
                runCatching { refreshMaterials() }
                publishCarrierState()
                // 宿主判失败才走这里：把宿主那几扇行窗当场收掉（poke 在 !active 时发的就是空快照），
                // 否则 App 亮起来之后，宿主那排窗还停在屏上，同一位置两套像素。
                if (HostBigMirror.isFailed()) {
                    HostBigMirror.poke(context)
                    IslandTapDiag.recordEvent(
                        context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                        "失败收回自绘：App 亮 + 通知宿主收窗（行=${panelRows().size}）"
                    )
                }
            }
            IslandTapDiag.recordEvent(
                context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                if (on) "交给宿主画：先保持 App 可见，等首帧回执再隐身（行=${panelRows().size}）"
                else "收回自绘：App 主窗恢复可见"
            )
        }
        // 兜底：这一局已经隐身，但宿主确实不在屏了（超过 1.6s 没回执），才还回自绘。
        // 否则上面那个"暂不收回"会让 App 永远黑着。
        if (!on && mirrorMode && HostBigMirror.isFailed()) {
            setMirrorHidden(false)
            runCatching { refreshMaterials() }
            publishCarrierState()
        }
        if (!on && IslandPrefs.load(context).hostBigInject) {
            logMirrorGate()
        }
        if (on) {
            // 关键：不再「一决定交给宿主就把自己隐身」。
            // 16:11 那次宿主一条回执都没回，App 却已经隐身了 1.2 秒——屏上先是一片空白，
            // 看门狗到点才弹回 App 自绘，用户看到的就是「越改越坏」。
            // 现在改成「宿主首帧回执到了才隐身」：
            //   · 宿主没接（链路断/窗口建不出来）→ App 一直可见，什么都不用回退，没有空白期；
            //   · 宿主接了 → 两边画的是同一份行、同一坐标、同一圆角，换手这一帧几乎看不出来。
            // 已经隐身过就别因为"自己发的收起回执"再亮起来：
            // 18:08:30.788 那条 ACK shown=false 是本局摘行时宿主收窗回的，
            // 下一拍 confirmedSince 变 false，App 面板立刻在 (100,247) 亮了三帧。
            // 真失败（宿主画不出来）走 fail() → refreshHostMirror()，不会卡在这。
            // 一旦宿主接过这一局，隐身就"钉住"：只认两条解除——用户关开关（on=false 走上面分支）、
            // 宿主真画不出来（fail()）。行级收窗/超时/回执抖动都不许把 App 面板点亮：
            // 18:48:55.469 那三帧"APP_API 在屏 @(100,247)"就是收行瞬间 rows 为空、
            // 旧条件把它当成"宿主没接"，App 亮起来 → 宿主让位收窗 → 镜像又拉起，来回换手。
            val confirmed = mirrorMode || HostBigMirror.confirmedSince(mirrorArmedAt)
            // dev-1114 §19.267：直连 sink 已在且本拍模型可生成时，不必等首帧 ACK 才藏 App。
            // 快照经 Messenger 入队后由宿主独占入场；宿主真失败时 fail() 分支再恢复 App。
            val directHandoff = mirrorArmed && !mirrorMode && HostBigDirect.available() &&
                runCatching { mirrorModel() }.getOrNull() != null
            val shouldHide = confirmed || directHandoff
            if (shouldHide != mirrorMode) {
                setMirrorHidden(shouldHide)
                if (shouldHide && !confirmed) {
                    IslandTapDiag.recordEvent(
                        context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                        "直连已接管：App 仅量位隐身，入场动画由宿主播放（行=${panelRows().size}）"
                    )
                }
            }
            HostBigMirror.poke(context)
        }
        // 建窗比隐身晚到（mirrorMode 已经是 true）时，这一拍把新窗也压下去；
        // 拆窗也每拍复核一次：任何补位/撤销退场/新建槽位漏掉的可见态都收回隐身。
        if (mirrorMode) {
            if (stack != null && stack?.alpha != 0f) {
                stack?.alpha = 0f
                applyMirrorWindow(true)
            }
            splitSlots.forEach { it.win?.setForcedHidden(true) }
        }
    }

    internal val mirrorWindow: MediaMirrorWindow by lazy {
        MediaMirrorWindow(object : MediaMirrorWindow.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val dialog: Dialog? get() = this@MediaIslandView.dialog
            override val root: View? get() = this@MediaIslandView.root
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val wm: WindowManager get() = this@MediaIslandView.wm
            override val windowBlurOn: Boolean get() = this@MediaIslandView.windowBlurOn
            override val stack: LinearLayout? get() = this@MediaIslandView.stack
            override var mirrorMode: Boolean
                get() = this@MediaIslandView.mirrorMode
                set(value) { this@MediaIslandView.mirrorMode = value }

            override fun invalidateRowGlass() = this@MediaIslandView.invalidateRowGlass()
            override fun publishCarrierHidden() = this@MediaIslandView.publishCarrierHidden()
            override fun publishCarrierState() = this@MediaIslandView.publishCarrierState()
            override fun setSplitHidden(hidden: Boolean) {
                this@MediaIslandView.splitSlots.forEach { slot -> slot.win?.setForcedHidden(hidden) }
            }
        })
    }

    internal fun setMirrorHidden(hidden: Boolean) = mirrorWindow.setHidden(hidden)

    internal fun logMirrorGate() = mirrorWindow.logGate()

    internal fun applyMirrorWindow(on: Boolean) = mirrorWindow.applyWindow(on)

    /** 宿主模型判一行是否在屏：拆进独立行窗的行即使主窗里 GONE 也仍由行窗承载 */
    internal fun hostRowShowing(row: View?, showing: Boolean = true): Boolean =
        row != null && showing && (row.visibility == View.VISIBLE || splitWinOf(row)?.hasRow() == true)

    /** 把当前真实行拼成一份宿主快照；宿主那扇窗只认行数，不认 App 的拆窗 */
    internal val hostMirrorModel: MediaHostMirrorModel by lazy {
        MediaHostMirrorModel(object : MediaHostMirrorModel.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val closing: Boolean get() = this@MediaIslandView.closing
            override val exiting: Boolean get() = this@MediaIslandView.exiting
            override val adjustSample: Boolean get() = this@MediaIslandView.adjustSample
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val lastSnapshot: IslandPrefs.Snapshot get() = this@MediaIslandView.lastSnapshot
            override val mirrorArmedAt: Long get() = this@MediaIslandView.mirrorArmedAt
            override val yieldSettledAt: Long get() = this@MediaIslandView.yieldSettledAt
            override val enterStartedAt: Long get() = this@MediaIslandView.enterStartedAt

            override fun carrierFrame(): CarrierFrame? = this@MediaIslandView.carrierFrame()
            override fun dp(value: Int): Int = this@MediaIslandView.dp(value)
            override fun targetWidth(snapshot: IslandPrefs.Snapshot): Int =
                this@MediaIslandView.targetWidth(snapshot)
            override fun bigHeightPx(): Int = this@MediaIslandView.bigHeightPx()
            override fun sceneDim(): Boolean = this@MediaIslandView.sceneDim()

            override fun callState(): MediaHostMirrorModel.CallState? =
                callRow?.takeIf { hostRowShowing(it, callShowing) }?.let { _ ->
                    MediaHostMirrorModel.CallState(
                        pkg = callPkg,
                        caller = callCallerText,
                        sub = callBaseSub,
                        status = callStatusText,
                        answered = callAnswered,
                        speakerOn = callSpeakerOn,
                        startedAtUptime = callStartedUptime,
                        canAnswer = callCanAnswer,
                        canEnd = callCanEnd,
                        timerText = if (callAnswered) callTimerText(callBaseSub) else ""
                    )
                }

            override fun musicState(): MediaHostMirrorModel.MusicState? =
                musicBlock?.takeIf { hostRowShowing(it, true) }?.let { _ ->
                    val actions = runCatching { controller?.playbackState?.actions ?: 0L }.getOrDefault(0L)
                    // dev-922：宿主音乐行不允许出现「封面占位圆 + 空标题」的空白胶囊；
                    // 标题滚动体偶尔还没给出文字（或元数据为空）时兜底成「音乐」。
                    val mTitle = titleScroll?.currentText()?.toString().orEmpty()
                        .ifBlank { currentPkg.ifBlank { "音乐" } }
                    val mSub = subScroll?.currentText()?.toString().orEmpty()
                    MediaHostMirrorModel.MusicState(
                        pkg = currentPkg,
                        title = mTitle,
                        subtitle = mSub,
                        playing = runCatching { sessionStatePlaying() }.getOrDefault(false),
                        actions = actions,
                        art = NowArt.bitmap
                    )
                }

            override fun downloadState(): MediaHostMirrorModel.DownloadState? =
                downloadRow?.takeIf { hostRowShowing(it, downloadShowing) }?.let { _ ->
                    val c = downloadContent
                    MediaHostMirrorModel.DownloadState(
                        pkg = c?.pkg.orEmpty(),
                        line1 = c?.line1.orEmpty(),
                        line2 = c?.line2.orEmpty(),
                        progress = c?.pct ?: -1
                    )
                }

            override fun messageState(): MediaHostMirrorModel.MessageState? {
                val m = lastMsg
                return messageRow?.takeIf {
                    hostRowShowing(it, messageShowing) &&
                        m != null && (m.title.isNotBlank() || m.text.isNotBlank())
                }?.let { _ ->
                    MediaHostMirrorModel.MessageState(
                        pkg = m?.pkg.orEmpty(),
                        title = m?.title.orEmpty(),
                        text = m?.text.orEmpty()
                    )
                }
            }
        })
    }

    internal fun mirrorModel(): HostBigMirror.Model? = hostMirrorModel.build()

    /** 设置里刚改注入开关：立刻换承载，不用等下一次弹出 */
    fun refreshHostMirror() = mirrorTick()

    /** 宿主上的点击/按键全部回到这里，跑的还是 App 原来那套动作 */
    fun onHostBigEvent(row: String, event: String): Boolean {
        // 手势划走 → 本轮收起按「淡出」口径：整块不再右出
        if (event.startsWith("swipe_")) gestureCloseAt = SystemClock.uptimeMillis()
        IslandTapDiag.recordEvent(
            context, "BIGINJ", "宿主大胶囊", "MediaIslandView", "EVENT row=$row event=$event"
        )
        // 宿主窗口才是注入模式下手指真正按到的那扇窗（App 窗 NOT_TOUCHABLE），
        // 所以上滑 / 左右滑也走这条通道回来，落点和 App 自己的 BigCapsuleGesture 分支一一对应：
        // 上滑 = 收掉按住的那一行（通话是「收起整块、不挂断」，下载内容留存）；
        // 左右滑 = 只收当前这一行（音乐顺带暂停，消息只删这一条）。
        return when (row) {
            "call" -> when (event) {
                "answer" -> { callAnswerAction?.invoke(); true }
                "end" -> { callEndAction?.invoke(); true }
                "open" -> { callOpenAction?.invoke(); true }
                "speaker" -> { if (callSpeakerAction != null) callSpeakerAction?.invoke() else toggleCallSpeaker(); true }
                // 12-07 口径：上滑和左右划同一条路——只收这一行，通话继续，别的行和小胶囊都不动。
                // 以前这里是 hide(keepMessage=false)（整块收），还会被 hide() 里的
                // 「通话常驻」守卫原样挡回去：动画淡了、快照一转行又回来，看着像划不动。
                "swipe_up" -> { hideCall("宿主上滑收起"); true }
                "swipe_left", "swipe_right" -> { hideCall("宿主横滑收起"); true }
                else -> false
            }
            "music" -> when (event) {
                "prev" -> doTransport(MediaIconButton.PREV)
                "next" -> doTransport(MediaIconButton.NEXT)
                "toggle" -> doTransport(MediaIconButton.PLAY)
                "open" -> { launchApp(); true }
                "swipe_up" -> {
                    // 手势上滑一律走「收这一行」：唯一行时 hideMusicOnly 内部直接 hide()，
                    // 不再走 collapse() 那条 230ms 的行淡出 + 再淡窗的两段式
                    //（09:19:05.696 上滑，05.935 才 hide，中间 239ms 屏上什么都没动）。
                    hideMusicOnly("宿主上滑", manual = true)
                    true
                }
                "swipe_left", "swipe_right" -> {
                    markPausedAway("宿主横滑")
                    hideMusicOnly("宿主横滑", manual = true)
                    true
                }
                else -> false
            }
            "download" -> when (event) {
                "open" -> { downloadOpenAction?.invoke(); true }
                "swipe_up" -> { hideDownload("宿主上滑收起", keep = true); true }
                "swipe_left", "swipe_right" -> { hideDownload("宿主横滑收起", keep = true); true }
                else -> false
            }
            "message" -> when (event) {
                "tap" -> { messageTap?.invoke(); true }
                "swipe_up" -> { hideMessage("宿主上滑"); true }
                "swipe_left", "swipe_right" -> { hideMessage("宿主横滑"); true }
                else -> false
            }
            else -> false
        }
    }

    fun publishCarrierState() {
        // 宿主接管时 App 不再自报在屏：两套承载同时报，小面板会让两次位
        if (mirrorMode) return
        val f = carrierFrame()
        // 建窗第一拍高度可能还是 0：不能发「在屏 247 底」这种零高矩形，
        // 宿主小面板会把它当真实底边，直接贴到胶囊顶上。
        val valid = f != null && f.width > 0 && f.height > 0
        CarrierState.publish(
            context, "APP", "BIG_PANEL", "APP_API", "大面板", "root",
            f ?: CarrierFrame(0, 0, 0, 0),
            visible = valid && hasWindow() && !closing
        )
    }

    internal fun publishCarrierHidden() {
        CarrierState.publish(
            context, "APP", "BIG_PANEL", "APP_API", "大面板", "root",
            CarrierFrame(0, 0, 0, 0), false
        )
    }

    internal val rowGeometry: MediaRowGeometry by lazy {
        MediaRowGeometry(object : MediaRowGeometry.Host {
            override val callShowing: Boolean get() = this@MediaIslandView.callShowing
            override val callRow: View? get() = this@MediaIslandView.callRow
            override val musicBlock: View? get() = this@MediaIslandView.musicBlock
            override val downloadShowing: Boolean get() = this@MediaIslandView.downloadShowing
            override val downloadRow: View? get() = this@MediaIslandView.downloadRow
            override val messageShowing: Boolean get() = this@MediaIslandView.messageShowing
            override val messageRow: View? get() = this@MediaIslandView.messageRow
            override val docked: Boolean get() = this@MediaIslandView.docked
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params

            override fun dp(value: Int): Int = this@MediaIslandView.dp(value)
            override fun hasWindow(): Boolean = this@MediaIslandView.hasWindow()
            override fun panelHeightDp(): Int = this@MediaIslandView.panelHeightDp()
            override fun splitAttachedRows(): Set<View> =
                this@MediaIslandView.splitSlots.mapNotNull { if (it.win != null) it.row else null }.toSet()
            override fun splitBottomPx(): List<Int> =
                this@MediaIslandView.splitWins.mapNotNull { runCatching { it.bottomPx() }.getOrNull() }
        })
    }

    internal fun visibleRowList(): List<View> = rowGeometry.visibleRows()

    internal fun gapDp(): Int = rowGeometry.gapDp()

    internal fun stackHeightDp(): Int = rowGeometry.stackHeightDp()

    internal fun applyRowGaps() = rowGeometry.applyGaps()

    fun visibleHeightDp(): Int = rowGeometry.visibleHeightDp()

    fun visibleBottomPx(): Int = rowGeometry.visibleBottomPx()

    /**
     * 给小面板让位用的「实测底边」：只有 App 自己确实在屏、宽高有效、且几何刚更新过才算。
     * 镜像接管时 App 主窗是隐身/停更的，旧 params 会报出 89px 这种过期底边，必须返回 0 让调用方走记录/宿主底边。
     */
    internal fun liveBottomPxValid(): Int {
        if (mirrorMode) return 0
        if (!hasWindow() || docked || closing || exiting) return 0
        val r = root ?: return 0
        if (!r.isAttachedToWindow || r.visibility != View.VISIBLE || r.alpha < 0.05f) return 0
        if (r.width <= 0 || r.height <= 0) return 0
        val p = params ?: return 0
        if (p.width <= 0 || p.height <= 0 || p.y <= 0) return 0
        val now = android.os.SystemClock.uptimeMillis()
        if (lastLiveGeometryAt <= 0L || now - lastLiveGeometryAt > 3000L) return 0
        val b = visibleBottomPx()
        return if (b > 0 && b <= context.resources.displayMetrics.heightPixels) b else 0
    }

    internal fun musicRowVisible(): Boolean = rowGeometry.musicVisible()

    /**
     * 大胶囊面板内的第二行：音乐行存在时在它下面；音乐不存在时消息自己占第一行。
     * 同一时间只保留一个消息槽，后续消息直接覆盖。
     */
    fun showMessage(message: IslandMessage, count: Int, onTap: () -> Unit, durationMs: Long): Boolean {
        HostBigMirror.arrive()
        if (CapsuleInterruptHold.active()) {
            // dev-1365 §19.536：把展示阶段的拒绝原因留给测试台失败事件。
            BigCapsulePanelHost.lastFailReason = "展示保持:${CapsuleInterruptHold.stateText()}"
            IslandTapDiag.recordEvent(
                context, "SKIP", "消息大胶囊", "CapsuleInterrupt",
                "面板/实况展开期间不弹回（${CapsuleInterruptHold.stateText()}）"
            )
            return false
        }
        if (root == null || messageRow == null || params == null) {
            BigCapsulePanelHost.lastFailReason =
                "视图未就绪 root=${root != null} row=${messageRow != null} params=${params != null}"
            return false
        }
        // 调整页那条示例被真消息顶掉了：标记清掉，退出调整页时别把真消息一起收走
        if (!adjustInjecting) adjustSample = false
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
        lastMsg = message
        lastMsgCount = count
        messageShowing = true
        tapOnMessage = false
        closing = false
        // 消息行不再用本地 Handler 计时：它必须和音乐/小面板注册到同一个
        // CapsuleCountdown 组。这里先注册，后面任何布局/渲染步骤抛异常都不会留下
        // 「消息已在屏、却没排自动收起」的状态。
        CapsuleCountdown.showMessage(
            owner = this,
            action = { hideMessage("超时") },
            duration = durationMs,
            useSession = false
        )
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
        // 先落窗、再跑入场：行要在自己的窗里左入，窗体才会跟着一起动；
        // 反过来的话动画刚起跑行就被搬进另一扇窗，动画直接断掉。
        reconcileSplitSlots()
        // 面板里已有内容时，这一行按「新增」口径从左侧切入
        if (hadContent && rowWasHidden) animateMessageRowIn()
        // 消息出现后，音乐侧不再自己先到点；整组统一由消息的 5s 计时触发整块收。
        cancelAutoCollapse()
        syncWindowHeight()
        DockBus.mediaMessageExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        IslandTapDiag.recordEvent(
            context, "SHOW", "大胶囊面板", "MediaIslandView",
            "消息 pkg=${message.pkg} user=${message.user} ×${count} 音乐=${musicRowVisible()} 高=${DockBus.bigPanelHeightDp}dp 停留=${durationMs}ms"
        )
        // showMessage() 前面的 cancelAutoCollapse() 会把旧音乐 action 摘掉；
        // 消息已经重新起了同一 deadline，这里必须把音乐重新挂回来，
        // 否则到点又只剩下载/消息先走，音乐被常驻分支晚 300ms 补收。
        if (musicRowVisible() && musicBlock?.let { !isLeaving(it) } == true) {
            CapsuleCountdown.showMusicCompanion {
                hideMusicOnly("超时（整组）", manual = false)
            }
            IslandTapDiag.recordEvent(
                context, "SCHED", "音乐行", "MediaIslandView",
                "消息入场后重新挂回同一 deadline，到点按上→下先收音乐"
            )
        }
        mirrorTick()
        BigCapsulePanelHost.lastFailReason = null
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
        // 收成花时先把这扇窗口从花展开回完整大面板。
        // root 为空时 expandForMessage() 会失败，但这时正该重新 ensureWindow；
        // 旧写法直接 return false，会把一条能显示的消息推给旧岛窗。
        if (docked && !expandForMessage()) {
            IslandTapDiag.recordEvent(
                context, "RECOVER", "大胶囊面板", "MediaIslandView",
                "docked 但主窗为空，强制重建"
            )
            docked = false
        }
        val holdPanel = root == null && onEntered != null && DockBus.smallPanelShowing
        if (holdPanel) DockBus.holdPanelYield = true
        if (root == null) {
            if (!ensureWindow(snapshot, onEntered)) {
                if (holdPanel) DockBus.holdPanelYield = false
                // dev-1365 §19.536：兜底补一条未知原因，避免测试台只看到 ok=false。
                if (BigCapsulePanelHost.lastFailReason.isNullOrBlank()) {
                    BigCapsulePanelHost.lastFailReason = "ensureWindow=false（未记录分支）"
                }
                return false
            }
            musicBlock?.visibility = View.GONE
        }
        // 已有音乐行时不抢它的位置，直接走“音乐在上、消息在下”的同一条路径
        return showMessage(message, count, onTap, durationMs)
    }

    /**
     * 位置页「胶囊」段：把**真实这扇大胶囊**弹出来当标尺，边拖边看。
     * 示例消息只活在这扇窗里，不写 IslandInbox、不接点击，整组计时挂一小时（退出时显式收）。
     */
    fun showAdjustSample(snapshot: IslandPrefs.Snapshot) {
        lastSnapshot = snapshot
        adjustSample = true
        if (root == null) {
            if (!ensureWindow(snapshot)) return
            musicBlock?.visibility = View.GONE
        }
        if (!messageShowing) {
            val msg = IslandMessage(
                pkg = IslandPrefs.samplePackage(context),
                title = "微信 · 张三",
                text = "气泡胶囊位置预览",
                time = System.currentTimeMillis()
            )
            adjustInjecting = true
            showMessage(msg, 1, onTap = {}, durationMs = ADJUST_HOLD_MS)
            adjustInjecting = false
        }
        applyAdjustTouch(false)
        reflowForConfig()
        IslandTapDiag.recordEvent(
            context, "SHOW", "大胶囊面板", "MediaIslandView",
            "调整页：真实胶囊当标尺 y=${lastSnapshot.yDp}dp x=${lastSnapshot.xDp}dp 宽=${lastSnapshot.widthPercent}%"
        )
    }

    /** 位置页退出：把自己注入的示例收掉（已经被真消息顶掉时不动它） */
    fun endAdjustSample() {
        if (!adjustSample) {
            applyAdjustTouch(true)
            return
        }
        adjustSample = false
        applyAdjustTouch(true)
        hideMessage("调整结束")
        IslandTapDiag.recordEvent(context, "HIDE", "大胶囊面板", "MediaIslandView", "调整页退出")
    }

    /** 位置页每拖一格：按盘上的新配置重排（真胶囊 / 示例胶囊都走这一条） */
    fun refreshLayoutFromConfig() {
        lastSnapshot = IslandPrefs.load(context)
        reflowForConfig()
    }

    /** 调整期间这扇窗不吃触摸：它压在调整页顶部，会挡住返回和滑杆起点 */
    fun applyAdjustTouch(touchable: Boolean) {
        val p = params ?: return
        val v = root ?: return
        p.flags = if (touchable) {
            p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { relayout(v, p) }
    }

    /**
     * 音乐行新增：窗口已经有一行消息时音乐从上面长出来，这块必须是「弹入」，
     * 不能靠 visibility GONE→VISIBLE 直接出现。
     */
    // ---------------------------------------------------------------- 附加行：下载 / 通话

    /** 行刚出现才走左入；同一 key 的原地刷新不要重播 */
    internal val rowAnimations: MediaRowAnimations by lazy {
        MediaRowAnimations(object : MediaRowAnimations.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val extraInAnimators: HashMap<View, android.animation.ValueAnimator>
                get() = this@MediaIslandView.extraInAnimators
            override val musicBlock: View? get() = this@MediaIslandView.musicBlock
            override val messageRow: View? get() = this@MediaIslandView.messageRow
            override val messageTitle: TextView? get() = this@MediaIslandView.messageTitle
            override val messageSub: TextView? get() = this@MediaIslandView.messageSub
            override var musicRowAnimator: android.animation.ValueAnimator?
                get() = this@MediaIslandView.musicRowAnimator
                set(value) { this@MediaIslandView.musicRowAnimator = value }
            override var messageRowAnimator: android.animation.ValueAnimator?
                get() = this@MediaIslandView.messageRowAnimator
                set(value) { this@MediaIslandView.messageRowAnimator = value }

            override fun dp(value: Int): Int = this@MediaIslandView.dp(value)
            override fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync? =
                this@MediaIslandView.rowWindowSync(row)
            override fun splitWindowOf(row: View?): CapsuleRowWindow? =
                this@MediaIslandView.splitSlots.firstOrNull { it.row === row }?.win
        })
    }

    internal fun animateExtraRowIn(view: View) = rowAnimations.animateExtraRowIn(view)

    /** 附加行要不要先建窗（只有下载/只有通话时也一样是这扇大胶囊窗口） */
    internal fun ensureWindowForExtra(
        snapshot: IslandPrefs.Snapshot,
        onEntered: (() -> Unit)?
    ): Boolean {
        if (CapsuleInterruptHold.active()) {
            IslandTapDiag.recordEvent(
                context, "SKIP", "附加行", "CapsuleInterrupt",
                "面板/实况展开期间不弹回（${CapsuleInterruptHold.stateText()}）"
            )
            return false
        }
        if (root == null) {
            // 已经收成花的时候来电话/下载：先把花的状态撤销，直接重建胶囊窗口
            if (docked) {
                if (params != null) runCatching { undock(animate = false) }
                docked = false
                collapsed = false
                DockBus.mediaDocked = false
            }
            if (!ensureWindow(snapshot, onEntered)) return false
            // 没有音乐就不要留一条空黑条
            musicBlock?.visibility = View.GONE
        }
        return true
    }

    /** shrink = true：行离场后窗口变矮，用和补位同一条曲线一起收，别让行被底边裁掉 */
    internal fun afterExtraRowChanged(shrink: Boolean = false) {
        syncWindowHeight(animated = shrink)
        // 整组批量收行中：高度、底部记录、镜像与面板联动都等最终存活行算完统一收尾
        if (CapsuleCountdown.inBatch) return
        mirrorTick()
        syncBottomRecordByRows()
        relayoutSplitWindows()
        DockBus.onMediaLayoutChanged?.invoke()
    }

    /**
     * 按当前真实行序重排所有拆窗的槽位。
     *
     * 以前只有「新开的那扇窗」按当时的 `splitOrder` 落位，而 `splitOrder` 是在本轮
     * reconcile 开头算的 —— 一轮里连着加两行（下载 + 音乐），第二扇就会拿到和第一扇
     * 相同的 y：22:17:10 日志里 `下载行 y=423` 和 `音乐行 y=423` 就是叠在一起，
     * 599 槽空着、775 直接给了消息行。
     */
    internal fun relayoutSplitWindows() {
        if (mirrorMode) return
        // 窗高还在收（230/190ms 曲线）时不要重排：这段时间每一帧 reconcile 都会再叫一次，
        // 每次拿到的 yNow() 都是上一个 moveTo 的中间值，于是日志里就是
        // 775→599 / 669→599 / 617→599 / 608→599 连续四次「微调」——
        // 实际只有第一次是真空槽，后面三次都是被中间值重新触发的。
        if (heightAnimating) {
            relayoutPendingWhileAnimating = true
            return
        }
        val p = params ?: return
        val main = mainRow()
        val ordered = buildSplitOrder(main)
        if (ordered.isEmpty()) return
        splitOrder = ordered
        var moved = false
        val pending = ArrayList<CapsuleLayoutArbiter.Item>(4)
        splitSlots.forEach { slot ->
            val row = slot.row ?: return@forEach
            val win = slot.win ?: return@forEach
            if (!slot.isShowing() || row === main || isLeaving(row)) return@forEach
            // 停在屏外等放行的窗：y 由 flush 那次统一落，别在这里改（改了也看不见，
            // 只会和 flush 抢）。
            if (win.selfEntering) return@forEach
            val index = ordered.indexOf(row).let { if (it >= 0) it else return@forEach }
            val y = p.y + index * dp(HEIGHT_DP + gapDp())
            // 记住上一次下发的目标值：同一个目标不重复下发、也不重复记账。
            // 以前按 yNow() 判「差 > 2px」，而补位动画每帧都会让 yNow 变一次，
            // 于是同一条重排被记了四遍（669/617/608 一路 599）。
            if (slot.lastTargetY == y) return@forEach
            val now = runCatching { win.yNow() }.getOrDefault(Int.MIN_VALUE)
            slot.lastTargetY = y
            if (now == Int.MIN_VALUE || kotlin.math.abs(now - y) <= 2) return@forEach
            // 写窗/回读/补写统一交给 CapsuleLayoutArbiter：这里只负责「这颗该在哪个 y」
            pending.add(
                CapsuleLayoutArbiter.Item(
                    key = slot.label,
                    targetY = y,
                    apply = { yy -> win.moveTo(yy) },
                    read = { win.yNow() }
                )
            )
            IslandTapDiag.recordEvent(
                context, "STACK", slot.label, "MediaIslandView",
                "槽位重排 第${index}槽 $now → $y"
            )
            moved = true
        }
        // 下发顺序按移动方向定：整体下移时从最下面那颗开始写，整体上移时从最上面开始。
        // 按槽位顺序写会出现「上面那颗先落进来、下面那颗还没让开」的一帧重叠——
        // 09:32:41 满 6 行时探针就抓到 27/38px 交叠（小面板·微信 与 懒人听书/闲鱼）。
        if (pending.isNotEmpty()) {
            val downCount = pending.count { it.targetY > runCatching { it.read() }.getOrDefault(0) }
            val queue = if (downCount * 2 >= pending.size) {
                pending.sortedByDescending { it.targetY }
            } else {
                pending.sortedBy { it.targetY }
            }
            CapsuleLayoutArbiter.applyAll("拆窗", queue)
        }
        if (moved) applyRowGaps()
        syncBottomRecordByRows()
        // 登记表对账：槽位里已经没有这扇窗、它还登记着，超过 3s 就是收尾没回来的孤儿。
        // 以前这类窗只能等到下次整块收起才可能被带走，屏上会留一枚不更新的空壳。
        run {
            val aliveWins = splitSlots.mapNotNull { it.win }.toHashSet<Any>()
            val stale = RowWindowRegistry.orphansOf("大胶囊", aliveWins)
                .filter { RowWindowRegistry.ageMs(it) > 3000L }
            stale.forEach { w ->
                IslandTapDiag.recordEvent(
                    context, "REG", "清退孤儿窗", "大胶囊",
                    "tag=${RowWindowRegistry.tagOf(w)} 活得=${RowWindowRegistry.ageMs(w)}ms 槽位里没有 → 拆"
                )
                (w as? CapsuleRowWindow)?.dismiss()
            }
        }
        // 补写/放弃的节奏统一在 CapsuleLayoutArbiter 里（32ms 一轮、最多 3 轮），
        // 这里不再自己排第二轮重排：两条补写路径并排跑只会互相覆盖。
    }

    /** 下载任务：作为大胶囊的一行显示；回缩口径与音乐/消息一致，跟整块一起收 */
    fun showDownload(
        key: String,
        pkg: String,
        line1: String,
        line2: String,
        pct: Int,
        paused: Boolean = false,
        onOpen: (() -> Unit)?,
        snapshot: IslandPrefs.Snapshot = IslandPrefs.load(context),
        onCancel: (() -> Unit)? = null,
        onEntered: (() -> Unit)? = null
    ): Boolean {
        HostBigMirror.arrive()
        lastSnapshot = snapshot
        val prev = downloadContent
        downloadContent = DownloadContent(key, pkg, line1, line2, pct, paused, onOpen, onCancel)
        // 换成了「另一个应用」的下载才算新事件，允许重新冒头；
        // 同一个应用从下载切到安装只是 key 变了，收起后不该再弹一次
        if (prev != null && prev.key != key && prev.pkg != pkg) downloadSuppressed = false
        if (downloadSuppressed && !downloadShowing) {
            // 用户已经把它收起来了（上滑收起，或跟着面板一起收起）：
            // 这里只更新留存内容，绝不再自己弹回来——每 500ms 的进度刷新走的就是这里。
            // 只有「重新展开」（ensureWindow → restoreDownloadIfPending）、换新任务、真正结束才会再显示。
            // 日志节流：进度每 1.5s 一条，条条都写会把整屏有用日志冲掉（06:54 那段就是）
            val now = android.os.SystemClock.uptimeMillis()
            if (pct - downloadSuppressLogPct >= 3 || now - downloadSuppressLogAt >= 15_000L) {
                downloadSuppressLogPct = pct
                downloadSuppressLogAt = now
                IslandTapDiag.recordEvent(
                    context, "HIDE", "下载行", "MediaIslandView",
                    "已收起，进度只更新留存（pct=$pct），等展开再挂回"
                )
            }
            return true
        }
        val fresh = !downloadShowing
        if (!ensureWindowForExtra(snapshot, onEntered)) return false
        val rowView = downloadRow ?: return false
        downloadKey = key
        // 这一行在屏：把它的应用挂进应用盘的图标环（消息/音乐都没有时就靠它开花）
        ExtraRowApps.set(pkg, true)
        FlowerCarrier.refresh(context, "下载/VPN 行在屏")
        if (fresh) {
            downloadShowing = true
            resetRow(rowView)
            rowView.visibility = View.VISIBLE
            reconcileSplitSlots()
            animateExtraRowIn(rowView)
        }
        downloadOpenAction = onOpen
        downloadCancelAction = onCancel
        (rowView as DownloadCapsuleRow).bind(pkg, line1, line2, pct, onOpen)
        downloadSuppressed = false
        // 下载行单独弹出时按「大胶囊停留」收一次（内容留存，展开还能挂回）；
        // 进度刷新（fresh=false）不重启计时，否则 500ms 一次的刷新会把计时一直顶回去。
        // 以前这里错调了 scheduleAutoCollapse()（那是给音乐行排的），下载行实际从没有自己的回收计时。
        // 暂停中不排回收：暂停本就没有进度刷新，等着用户点继续，收走就再也回不来
        //（flymebobo v814 口径：暂停的卡跳过退休）。
        if (fresh) {
            if (paused) disarmDownloadTimer() else armDownloadTimer()
        }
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

    /**
     * 下载行的自动回收：走「大胶囊停留」这一个数（和消息/音乐/面板同值）。
     * 到点只把下载行收起来（keep=true，内容留在 downloadContent 里），
     * 真正完成/取消/通知消失时由 hideDownload(reason, keep=false) 彻底清掉。
     */
    internal fun armDownloadTimer() {
        val delay = (lastSnapshot.messageDwellMs).coerceIn(1000L, 20_000L)
        // 下载行不再自己 postDelayed：它和消息/音乐/面板共用 CapsuleCountdown。
        // 否则 17:16 这类「先有下载、后到消息」的场景里，消息把整组重置到 5s，
        // 下载仍按自己出现时刻先到点，三行回收时间对不上。
        CapsuleCountdown.showDownload(
            this,
            { hideDownload("超时（内容留存）", keep = true) },
            delay
        )
        IslandTapDiag.recordEvent(
            context, "SCHED", "下载行", "MediaIslandView",
            "排整组回收 ${delay}ms（与消息/音乐/面板同 deadline）"
        )
    }

    internal fun disarmDownloadTimer() {
        // 进度刷新不重启；真正收起时从整组摘掉自己的 action。
        CapsuleCountdown.hideDownload(this)
    }

    /** 用户点花 / 胶囊盒：把收起的下载行直接挂回来（窗已经存在时也要生效） */
    fun restoreDownloadForUser() {
        restoreDownloadIfPending()
    }

    /** 面板重新展开时，把「收起时留存」的下载行挂回去（不重新发通知、不等下一次 tick） */
    internal fun restoreDownloadIfPending() {
        if (!downloadSuppressed) return
        val c = downloadContent ?: return
        if (downloadShowing) return
        // 整组已经收成花了（root 被销毁）：以前这里直接 return，表现就是
        // 「下载/VPN 行收起来以后点花再也回不来」。先按当前设置把窗重建出来，再挂行。
        if (root == null) {
            if (!ensureWindowForExtra(IslandPrefs.load(context), null)) {
                IslandTapDiag.recordEvent(
                    context, "SHOW", "附加行", "MediaIslandView",
                    "点花挂回失败：重建窗被拒 key=${c.key}"
                )
                return
            }
        }
        val row = downloadRow ?: return
        downloadSuppressed = false
        downloadShowing = true
        downloadKey = c.key
        resetRow(row)
        row.visibility = View.VISIBLE
        (row as DownloadCapsuleRow).bind(c.pkg, c.line1, c.line2, c.pct, c.onOpen)
        ExtraRowApps.set(c.pkg, true)
        FlowerCarrier.refresh(context, "点花挂回下载/VPN 行")
        downloadOpenAction = c.onOpen
        downloadCancelAction = c.onCancel
        DockBus.downloadExpanded = true
        IslandTapDiag.recordEvent(
            context, "SHOW", "下载行", "MediaIslandView",
            "展开后挂回下载行 key=${c.key} pct=${c.pct} 高=${stackHeightDp()}dp"
        )
        afterExtraRowChanged()
        if (c.paused) disarmDownloadTimer() else armDownloadTimer()
    }

    /**
     * 测试台「清空数据 / 收掉下载」：只清测试下载（key 前缀 test-dl-），
     * 真实下载仍在跑时不动它。
     */
    fun clearTestDownload(): Boolean {
        val key = downloadKey ?: downloadContent?.key
        if (key?.startsWith("test-dl-") != true) return false
        hideDownload("测试清除", keep = false)
        return true
    }

    /**
     * keep=true：上滑把它收起，但内容留着，下次展开面板原样挂回；
     * keep=false：真正结束（完成转消息 / 横滑取消下载 / 通知消失），留存一起清掉。
     */
    /** VPN 断开：只收 VPN 那一行，别把正在跑的下载行一起清掉（同一个槽位） */
    fun hideVpnRow(pkg: String) {
        ExtraRowApps.set(pkg, false)
        FlowerCarrier.refresh(context, "VPN 断开收起")
        if (downloadKey == "vpn:$pkg") hideDownload("VPN 断开", keep = false)
    }

    fun hideDownload(reason: String = "结束", keep: Boolean = false) {
        if (reason.contains("上滑") || reason.contains("横滑")) gestureCloseAt = SystemClock.uptimeMillis()
        disarmDownloadTimer()
        // 行离场就把应用从图标环摘掉；行还在屏（keep）时不动
        if (downloadShowing) downloadContent?.pkg?.let {
            ExtraRowApps.set(it, false)
            FlowerCarrier.refresh(context, "下载/VPN 行离场")
        }
        if (!keep) {
            downloadContent = null
            downloadSuppressed = false
            downloadKey = null
            downloadOpenAction = null
            downloadCancelAction = null
        } else {
            downloadSuppressed = true
        }
        if (!downloadShowing) {
            // App 侧已经没有这行了，但宿主那扇窗里可能还挂着它（上一轮只清了本地状态）：
            // 照样推一帧快照，让宿主按行数重建，否则测试台怎么点都收不掉。
            if (mirrorMode) HostBigMirror.poke(context)
            return
        }
        IslandTapDiag.recordEvent(context, "HIDE", "下载行", "MediaIslandView", "原因=$reason")
        val row = downloadRow
        val removedTop = row?.top ?: 0
        val before = topsBeforeHidden(row)
        exitRowUnified(row) {
            IslandTapDiag.recordEvent(
                context, "STACK", "下载行", "MediaIslandView",
                "收起完成，重排高度 实测底=${runCatching { DockBus.liveBigBottomPx() }.getOrDefault(0)}" +
                    " 记录底=${DockBus.bigPanelBottomPx}"
            )
            downloadShowing = false
            downloadKey = null
            DockBus.downloadExpanded = false
            // 注入模式下这行是宿主画的：本地状态清了还必须推快照，宿主才会把它从窗里摘掉
            if (mirrorMode) HostBigMirror.poke(context)
            row?.let { resetRow(it); it.visibility = View.GONE }
            slotFor(row)?.let { detachSlot(it, returnToStack = false) }
            if (panelRows().isEmpty()) {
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
        HostBigMirror.arrive()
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
            reconcileSplitSlots()
            animateExtraRowIn(rowView)
        }
        // 第一次进来就接通（例如从花展开时已经在通话）：计时从此刻起，别用 0 当起点算出天文数字
        if (answered && callStartedAt == 0L) {
            callStartedAt = android.os.SystemClock.elapsedRealtime()
            callStartedUptime = android.os.SystemClock.uptimeMillis()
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
        callPkg = pkg
        callCallerText = caller
        callStatusText = status
        callAnswered = answered
        callCanAnswer = canAnswer
        callCanEnd = canEnd
        callAnswerAction = onAnswer
        if (answered) startCallTick() else stopCallTick()
        // 通话行只挡「整块自动收起」，不能把音乐行自己的停留计时一起摘掉。
        // 19:10 日志里 15.691 通话 SHOW 把 15.682 刚排好的音乐 action 清掉，
        // 到点时只剩下载/消息先收，音乐要等消息退场后 21.041 才由常驻分支补收。
        // 这里保留已有 deadline；没有在跑的计时才补一轮，绝不重置整组。
        if (musicRowVisible() && musicBlock?.let { !isLeaving(it) } == true) {
            if (CapsuleCountdown.isPending()) {
                CapsuleCountdown.showMusicCompanion {
                    hideMusicOnly("超时（通话常驻）", manual = false)
                }
            } else {
                CapsuleCountdown.showMusic({
                    hideMusicOnly("超时（通话常驻）", manual = false)
                }, lastSnapshot.mediaCollapseMs)
            }
        }
        DockBus.callExpanded = true
        IslandTapDiag.recordEvent(
            context, "SHOW", "通话行", "MediaIslandView",
            "key=$key 已接通=$answered 音乐计时保持=${CapsuleCountdown.isPending()} 高=${stackHeightDp()}dp"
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
    internal fun toggleCallSpeaker() {
        val target = !callSpeakerOn
        // ① 通知自带免提钮：直接点，最可靠
        val action = callSpeakerAction
        if (action != null) {
            runCatching { action() }
            callSpeakerOn = target
            (callRow as? CallCapsuleRow)?.setSpeakerOn(target)
            if (mirrorMode) HostBigMirror.poke(context)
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
        if (mirrorMode) HostBigMirror.poke(context)
        IslandTapDiag.recordEvent(
            context, "CLICK", "通话行", "MediaIslandView",
            "免提 → ${if (target) "开" else "关"}｜系统侧已请求｜本进程=$detail"
        )
    }

    internal fun slotFor(row: View?): SplitSlot? =
        splitSlots.firstOrNull { it.row === row }

    fun hideCall(reason: String = "结束") {
        if (reason.contains("上滑") || reason.contains("横滑")) gestureCloseAt = SystemClock.uptimeMillis()
        if (!callShowing) return
        // 这是「显式结束」：放行 hide() 把通话带走（挂断后若没别的行，整块要收）
        callEndRequested = true
        // 已经在飞出去了（callShowing 要等 230ms 动画结束才落 false）：
        // 「横滑挂断」和「对方挂断 / 测试挂断」同时到，会各起一次退场、各记一条 HIDE。
        if (callRow?.let { extraOutAnimators.containsKey(it) } == true) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "通话行", "MediaIslandView", "原因=$reason（已在退场，忽略）"
            )
            return
        }
        IslandTapDiag.recordEvent(context, "HIDE", "通话行", "MediaIslandView", "原因=$reason")
        val row = callRow
        val removedTop = row?.top ?: 0
        val before = topsBeforeHidden(row)
        exitRowUnified(row) {
            callShowing = false
            callEndRequested = false
            callKey = null
            callSpeakerOn = false
            callSpeakerAction = null
            (row as? CallCapsuleRow)?.setSpeakerOn(false)
            stopCallTick()
            callStartedAt = 0L
            DockBus.callExpanded = false
            row?.let { resetRow(it); it.visibility = View.GONE }
            // 拆窗状态下整扇独立窗随右出一起撤掉，别留一枚不更新的空壳
            slotFor(row)?.let { detachSlot(it, returnToStack = false) }
            if (panelRows().isEmpty()) {
                hide(keepMessage = false)
            } else {
                afterExtraRowChanged(shrink = true)
                animateRowReflow(before, removedTop)
                // 通话一走，常驻闸门就解除了：音乐岛若还在屏（多半是来电暂停后的暂停态），
                // 得重新排一轮回缩。挂断后播放器自动恢复时 PLAYING 回调会再排一次，幂等。
                if (musicRowVisible()) scheduleAutoCollapse()
            }
        }
    }

    /**
     * **退场统一入口**：不管这行是业务超时、通知被撤、还是手动划走，一律右出
     * [CapsuleSwipe.EXIT_MS] 再收行。
     *
     * 行在独立窗里 → 整扇窗带着玻璃右出（窗里的胶囊和壳一起走，不会出现
     * 「内容飞了、磨砂盘还在」）；行还在主窗里 → 走行级右出。
     * 以前音乐/消息超时是直接置 GONE 硬消失，通话/下载才有 230ms，同一组胶囊
     * 两种退场节奏，看着像有的卡了一下、有的没有。
     */
    /** 按住任意一行下划时，整块面板的起点 y（同一个手势里只记一次） */
    internal var bigGroupDragBaseY = Int.MIN_VALUE
    internal val bigGroupDragCoalescer = VsyncCoalescer()

    /**
     * 整组下划跟手：一行被按住往拖，主窗 p.y 跟着走，其余拆窗行由
     * `relayout(followSplit=true)` 按槽位带走 —— 四颗胶囊始终是一整块，不会被拆散。
     * dev-1007：拆窗行上的触摸事件也按 VSYNC 合并，一帧最多提交一次整组位移。
     */
    internal fun dragBigGroup(delta: Int) {
        val p = params ?: return
        if (bigGroupDragBaseY == Int.MIN_VALUE) bigGroupDragBaseY = p.y
        val base = bigGroupDragBaseY
        bigGroupDragCoalescer.schedule {
            if (params !== p) return@schedule
            val targetY = base + delta
            if (p.y != targetY) {
                p.y = targetY
                root?.let { v -> runCatching { relayout(v, p, followSplit = true) } }
                    ?: runCatching { relayout(null, p, followSplit = true) }
            }
            DockBus.panelGroupDrag?.invoke(delta)
        }
    }

    /** 下划松手没过阈值：整组回弹到动手前的位置 */
    internal fun endBigGroupDrag() {
        bigGroupDragCoalescer.flush()
        // dev-1008：拆窗行 UP 先调了 panelGroupRelease，再走到这里才 flush；
        // 若最后一帧被 VSYNC 合并的动作把小面板补挪到新偏移，必须在回弹前再释放一次，
        // 否则大胶囊已回位、小面板会被那一帧钉在下方不动。
        DockBus.panelGroupRelease?.invoke()
        val base = bigGroupDragBaseY
        bigGroupDragBaseY = Int.MIN_VALUE
        val p = params ?: return
        if (base == Int.MIN_VALUE || p.y == base) return
        val v = root
        if (v != null) springWindowBack(p, v, base) else {
            p.y = base
            runCatching { relayout(null, p, followSplit = true) }
        }
    }

    internal val rowExit: MediaRowExit by lazy {
        MediaRowExit(object : MediaRowExit.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val handler: Handler get() = this@MediaIslandView.handler
            override val mirrorMode: Boolean get() = this@MediaIslandView.mirrorMode
            override val exitInFlight: MutableSet<View>
                get() = @Suppress("UNCHECKED_CAST") (this@MediaIslandView.exitInFlight as MutableSet<View>)
            override val exitStartedAt: MutableMap<View, Long>
                get() = this@MediaIslandView.exitStartedAt
            override val leavingRows: MutableSet<View>
                get() = @Suppress("UNCHECKED_CAST") (this@MediaIslandView.leavingRows as MutableSet<View>)
            override val leavingAfters: MutableMap<View, MutableList<() -> Unit>>
                get() = this@MediaIslandView.leavingAfters
            override var exitWaveAt: Long
                get() = this@MediaIslandView.exitWaveAt
                set(value) { this@MediaIslandView.exitWaveAt = value }
            override var exitWaveCount: Int
                get() = this@MediaIslandView.exitWaveCount
                set(value) { this@MediaIslandView.exitWaveCount = value }
            override val extraOutAnimators: MutableMap<View, android.animation.ValueAnimator>
                get() = this@MediaIslandView.extraOutAnimators

            override fun screenW(): Int = this@MediaIslandView.screenW()
            override fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync? =
                this@MediaIslandView.rowWindowSync(row)
            override fun winOf(row: View?): CapsuleRowWindow? = this@MediaIslandView.splitWinOf(row)
            override fun labelOf(row: View?): String? =
                splitSlots.firstOrNull { it.row === row }?.label

            override fun detachByRow(row: View, returnToStack: Boolean) {
                splitSlots.firstOrNull { it.row === row }?.let { detachSlot(it, returnToStack) }
            }

            override fun finishExit(row: View, then: () -> Unit) =
                this@MediaIslandView.finishExit(row, then)
        })
    }

    internal fun exitRowUnified(row: View?, then: () -> Unit) = rowExit.exitRowUnified(row, then)

    internal fun flyExtraRowOut(row: View?, done: () -> Unit) = rowExit.flyExtraRowOut(row, done)

    fun isCallShowing(): Boolean = callShowing

    fun isDownloadShowing(): Boolean = downloadShowing

    internal val callTimer: MediaCallTimer by lazy {
        MediaCallTimer(object : MediaCallTimer.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val handler: Handler get() = this@MediaIslandView.handler
            override val active: Boolean get() = this@MediaIslandView.callShowing
            override val mirrorMode: Boolean get() = this@MediaIslandView.mirrorMode
            override val baseSub: String get() = this@MediaIslandView.callBaseSub
            override var startedAt: Long
                get() = this@MediaIslandView.callStartedAt
                set(value) { this@MediaIslandView.callStartedAt = value }
            override val callRow: View? get() = this@MediaIslandView.callRow

            override fun pokeMirror() { HostBigMirror.poke(context) }
        })
    }

    internal fun callTimerText(status: String): String = callTimer.timerText(status)

    internal fun startCallTick() = callTimer.start()

    internal fun stopCallTick() = callTimer.stop()

    internal fun animateMusicRowIn() = rowAnimations.animateMusicRowIn()

    internal fun crossFadeMessageTexts(title: String, sub: String) =
        rowAnimations.crossFadeMessageTexts(title, sub)

    internal fun reviveIfCollapsing(): Boolean {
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
        // 独占窗的行退场时是「整扇窗一起飞」：取消动画只停了插值，
        // 窗还停在屏外的 x、alpha 也已经被压到 0，必须拉回静止位，
        // 否则撤销后救回来的岛在屏外/全透明，看着就是「没救回来」。
        params?.let { p ->
            p.x = layoutX(lastSnapshot.xDp)
            p.y = restY(lastSnapshot.yDp)
            // 宿主接管期保持透明，不能借「撤销收起」把 App 主窗重新点亮成第二套胶囊
            p.alpha = if (mirrorMode) 0f else windowBaseAlpha
            root?.let { runCatching { relayout(it, p) } }
        }
        // 各拆窗行也可能已经在自己的窗里飞出去一半
        splitSlots.forEach { it.win?.cancelExit() }
        closing = false
        collapsed = false
        manuallyCollapsed = false
        root?.animate()?.cancel()
        resetFollowAlpha()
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

    internal fun animateMessageRowIn() = rowAnimations.animateMessageRowIn()

    internal fun cancelMessageTimer() {
        messageHideRunnable?.let { handler.removeCallbacks(it) }
        messageHideRunnable = null
    }

    /**
     * 自动超时 = 整块大面板收掉，不能只把消息行 GONE 后留下 58dp 音乐壳；
     * 手动点掉/删除消息 = 只收消息行，音乐保留并重新起自己的回缩计时。
     */
    fun hideMessage(reason: String = "手动") {
        if (reason.contains("上滑") || reason.contains("横滑")) gestureCloseAt = SystemClock.uptimeMillis()
        if (!messageShowing) return
        // 作废点花那次的整组截止时间：否则旧 deadline 还没到，消息一收、音乐被它提前带走
        CapsuleCountdown.clearSession()
        if (reason == "超时") {
            // 通话/下载是常驻行：它们还在时不能整块收，只把消息行自己收掉
            if (blocksAutoCollapse()) {
                IslandTapDiag.recordEvent(
                    context, "HIDE", "消息行", "MediaIslandView",
                    "超时但常驻行=${blockingLabels()} 在，只收消息行"
                )
            } else {
                // 122dp / 58dp 都一次回到 0，音乐一起收进花里
                collapse(auto = true)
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
        val inSplit = messageSlot.win != null
        fun finishMessageHide() {
            if (!inSplit) detachSlot(messageSlot, returnToStack = true)
            messageShowing = false
            tapOnMessage = false
            messageTap = null
            resetRow(messageRow)
            messageRow?.visibility = View.GONE
            CapsuleCountdown.hideMessage(this)
            // 没有音乐：只剩空壳才撤窗。通话/下载这类行还在时绝不能整块撤
            //（以前这里只判「有没有音乐」，音乐一收就把通话一起带走）。
            if (!musicRowVisible() && panelRows().isEmpty()) {
                hide(keepMessage = false)
                return
            }
            afterExtraRowChanged(shrink = true)
            DockBus.mediaMessageExpanded = false
            animateRowReflow(before, removedTop)
            // 兜底：收缩动画被打断时把窗高强制落位，别留消息行那条空槽
            root?.post { syncWindowHeight(animated = false) }
            // 手动删掉消息后音乐不能永久停在 58dp：重新给音乐排一轮回缩
            scheduleAutoCollapse()
        }
        // 统一退场：在独立窗里就让整扇窗右出 230ms 再落状态（和通话/下载/音乐一个口径）
        if (inSplit) exitRowUnified(messageRow) { finishMessageHide() }
        else finishMessageHide()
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
    /** 面板真正占屏的行（含拆到独立窗的消息行）：上报给小面板的让位高度必须按它算 */
    internal fun panelRows(): List<View> {
        val list = ArrayList<View>(5)
        callRow?.takeIf { callShowing }?.let { list.add(it) }
        musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { list.add(it) }
        downloadRow?.takeIf { downloadShowing }?.let { list.add(it) }
        messageRow?.takeIf { messageShowing }?.let { list.add(it) }
        return list
    }

    /** 本轮会随整组自动退出的行数（通话常驻不算），给小面板计算“最后一行退完 + 60ms” */
    fun autoExitRowCount(): Int = panelRows().count { it != callRow }

    /** 整块面板的可见高度（dp）：消息行拆到独立窗时也要算进去，否则小面板会压上来 */
    internal fun panelHeightDp(): Int {
        val n = panelRows().size
        return if (n == 0) 0 else n * HEIGHT_DP + (n - 1) * gapDp()
    }

    /**
     * 记录底边按「当前还活着的行数」重算，而不是用窗口实测。
     *
     * 实测在行撤走后的头一两百毫秒仍是旧位置（09:32 `记录底=934 实测底=758`：
     * 通话走了、消息还停在 775），记录值一旦钉在 934，下一轮让位就会多让一整行；
     * 反过来高度动画还没收完时实测又偏大。行数口径不受动画进度影响。
     */
    internal fun syncBottomRecordByRows() {
        val p = params ?: return
        val n = panelRows().size
        if (n <= 0) {
            DockBus.bigPanelBottomPx = p.y
            DockBus.bigPanelHeightDp = 0
            return
        }
        val pitchPx = dp(HEIGHT_DP + gapDp())
        DockBus.bigPanelBottomPx = p.y + (n - 1) * pitchPx + dp(HEIGHT_DP)
        DockBus.bigPanelHeightDp = n * HEIGHT_DP + (n - 1) * gapDp()
    }

    internal fun syncWindowHeight(animated: Boolean = false) {
        // 整组到点 fire() 会连续收音乐→下载→消息：同一次调用栈里的多次高度重排合并到下一拍，
        // 按最终存活行只下发一次目标高度，避免 3ms 内 186dp→122dp→58dp 连跳三次（宿主/小面板跟着抖）
        if (CapsuleCountdown.inBatch) {
            pendingHeightSyncAnimated = pendingHeightSyncAnimated || animated
            if (!heightSyncPosted) {
                heightSyncPosted = true
                handler.post {
                    heightSyncPosted = false
                    val a = pendingHeightSyncAnimated
                    pendingHeightSyncAnimated = false
                    if (root != null || params != null) {
                        runCatching { syncWindowHeight(a) }
                        // 批量收行的收尾统一放到最终高度落定之后：镜像快照、拆窗重排、小面板几何都用最终存活行
                        runCatching { mirrorTick() }
                        runCatching { relayoutSplitWindows() }
                        runCatching { DockBus.onMediaLayoutChanged?.invoke() }
                    }
                }
            }
            return
        }
        syncWindowHeightNow(animated)
    }

    private fun syncWindowHeightNow(animated: Boolean = false) {
        val music = musicRowVisible()
        // 先把拆窗状态对齐，再算高度，避免「先算高度、后减行」导致少报一行。
        reconcileSplitSlots()
        // 窗高：有行拆到独立窗时主窗只留自己那一行；让位高度按整块面板算。
        val fullDp = stackHeightDp().coerceAtLeast(if (music || messageShowing) HEIGHT_DP else 0)
        // 主窗里一行都没剩下时不要留 58dp 的空壳：空壳会正好落在拆窗行的上方，
        // 就是用户看到的「空开一个位置」。
        val targetDp = if (splitWins.isNotEmpty()) {
            if (visibleRowList().isEmpty()) 0 else HEIGHT_DP
        } else fullDp
        // 同一个目标值不重复记：一次 burst 里 syncWindowHeight 会被叫好几次，
        // 日志里 117/117、176/176 这种重复条目会把真正的变化埋掉。
        val rowsNow = visibleRowList().size
        if (targetDp != lastHeightLoggedDp || rowsNow != lastHeightLoggedRows) {
            lastHeightLoggedDp = targetDp
            lastHeightLoggedRows = rowsNow
            IslandTapDiag.recordEvent(
                context, "HEIGHT", "大胶囊面板", "MediaIslandView",
                "目标=${targetDp}dp 主窗行=$rowsNow 拆窗=${splitWins.size}"
            )
        }
        val target = dp(targetDp) + 2 * slackPx()
        applyRowGaps()
        // 行数变了就重判窗级模糊：1 行开、多行关（多行开着就是一整块背景盘）
        syncWindowBlurForRows()
        // 关键：这个值是给下面小胶囊面板让位用的，必须包含拆出去的消息行，
        // 否则音乐 + 消息时只上报 58dp，小面板会顶上来压住消息胶囊。
        // 让位数一律按「屏幕上真实的最后一行底边」算：
        // 主窗自己的底边，和所有还活着的拆窗底边，取最大的那个。
        // 以前这里用 panelHeightDp()（理论行数 × 58dp）：4 行只醒着 1 行时，
        // 照样按 4 行让位，中间就空出一大片（测245 截图里那条大缝）。
        val mainTop = params?.y ?: 0
        val mainBottom = if (targetDp <= 0) mainTop else mainTop + dp(targetDp)
        val splitBottom = splitWins.mapNotNull { runCatching { it.bottomPx() }.getOrNull() }
            .filter { it > 0 }.maxOrNull() ?: Int.MIN_VALUE
        val realBottom = maxOf(mainBottom, splitBottom)
        // 记录底边一律按「还活着的行数」写，不用实测：实测在行撤走后头一两百毫秒
        // 仍是旧位置（09:38 `记录底=934 实测底=582`），一旦钉住，下一次让位就多让一整行。
        // 实测只留在上面的 realBottom 里做诊断对照。
        syncBottomRecordByRows()
        val density = context.resources.displayMetrics.density
        val recSig = "${panelRows().size}/${DockBus.bigPanelBottomPx}/$realBottom/${DockBus.bigPanelHeightDp}"
        if (recSig != lastRecordLogSig) {
            lastRecordLogSig = recSig
            IslandTapDiag.recordEvent(
                context, "GEOM", "记录校验", "MediaIslandView",
                "行数=${panelRows().size} 记录底=${DockBus.bigPanelBottomPx} 实测底=$realBottom " +
                    "记录高=${DockBus.bigPanelHeightDp}dp 可见底=${runCatching { visibleBottomPx() }.getOrDefault(0)}"
            )
        }
        // 只有音乐行在时才算「音乐展开」；纯消息面板不要再让旧宿主消息按 68dp 让位
        DockBus.mediaExpanded = music
        val p = params ?: return
        if (p.height == target) {
            publishCarrierState()
            mirrorTick()
            return
        }
        // 变高也要平滑：以前只有「变矮」走曲线，加一行就是一次瞬跳，
        // 一屏里连加三行就是「抽条」三下（21:09 日志 57 → 117 → 176 → 235dp 三连跳）。
        // 入场期例外：收批已经把这一波行收齐了，这时的高度变化应当瞬时、不能边飞边长。
        val growing = target > p.height
        val animateThis = if (growing) {
            !DockBus.bigCapsuleEntering && !exiting && !closing &&
                (root?.alpha ?: 0f) > 0.9f
        } else {
            animated
        }
        if (!animateThis || !CapsuleAnimator.ENABLED) {
            heightAnimator?.cancel()
            heightAnimator = null
            heightAnimating = false
            p.height = target
            root?.let { runCatching { relayout(it, p) } }
            publishCarrierState()
            if (relayoutPendingWhileAnimating) {
                relayoutPendingWhileAnimating = false
                relayoutSplitWindows()
            }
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
                root?.let { runCatching { relayout(it, p) } }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    heightAnimator = null
                    heightAnimating = false
                    p.height = target
                    root?.let { runCatching { relayout(it, p) } }
                    publishCarrierState()
                    mirrorTick()
                    // 曲线期间攒下的重排在这里补一次：只补一次，且落在终点值上
                    if (relayoutPendingWhileAnimating) {
                        relayoutPendingWhileAnimating = false
                        relayoutSplitWindows()
                    }
                }
            })
        }
        heightAnimator = anim
        heightAnimating = true
        anim.start()
        mirrorTick()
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
        // 只收音乐这一行，绝不整块撤：来电时音乐被系统暂停、播放器又撤一次通知，
        // 这里以前 hide(keepMessage=false) 会把通话胶囊和消息一起带走。
        if (musicRowVisible()) {
            hideMusicOnly("通知被撤")
        } else if (panelRows().isEmpty()) {
            hide(keepMessage = false)
        }
        DockBus.mediaTap = null
        FlowerCarrier.refresh(context, "dismissFor 通知被撤")
        IslandTapDiag.recordEvent(
            context, "HIDE", "大胶囊面板", "MediaIslandView",
            "dismissFor($pkg) 只收窗，保留 collapsed 与 lastTokenId"
        )
    }

    // ---------------------------------------------------------------- 窗口

    internal fun targetWidth(snapshot: IslandPrefs.Snapshot): Int = islandGeometry.targetWidth(snapshot)

    /** 音乐岛窗口内的第二行：新消息大胶囊。和音乐共用 root/stack，但保留独立的点击目标 */
    /**
     * 大胶囊 / 消息行的底色。
     * 开了「胶囊磨砂」且拿到背景快照时，用形状裁切的磨砂背景（只糊胶囊内部）；
     * 否则退回原来那块 #F20A0A0C 纯色。
     */
    /**
     * 行的底色：不画。
     *
     * 磨砂材质已经由整扇窗的背景承担（[attachWindow] / 快照兜底），行再画一块就成了
     * 「一大块板上又贴一排小胶囊」，颜色叠两遍，行边界也会跟着尺寸变。
     */
    /**
     * 行级材质。
     *
     * dev-55：材质交回窗口（系统模糊）承担，行这里**保持透明**——
     * 窗已经整块糊好了，行再铺一层底色就会「窗一块、行一块」叠成两层，看着发灰。
     * 只有窗口建不起来、拿不到系统模糊时（[GlassStyle.nativeBlur] 为 false），
     * 才退回行级自绘兜底，别让胶囊变成全透明。
     */
    /** dev-1010：这行现在是不是住在自己的 CapsuleRowWindow 里（窗背景已负责玻璃） */
    internal fun splitOwnedRow(view: View): Boolean =
        splitSlots.any { it.row === view && it.win?.hasRow() == true }

    internal val rowMaterials: MediaRowMaterials by lazy {
        MediaRowMaterials(object : MediaRowMaterials.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val mirrorMode: Boolean get() = this@MediaIslandView.mirrorMode
            override val closing: Boolean get() = this@MediaIslandView.closing
            override val exiting: Boolean get() = this@MediaIslandView.exiting
            override val dialog: Dialog? get() = this@MediaIslandView.dialog
            override val root: View? get() = this@MediaIslandView.root
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override var rowRegionsActive: Boolean
                get() = this@MediaIslandView.rowRegionsActive
                set(value) { this@MediaIslandView.rowRegionsActive = value }
            override var windowBlurMulti: Boolean
                get() = this@MediaIslandView.windowBlurMulti
                set(value) { this@MediaIslandView.windowBlurMulti = value }
            override var windowBlurOn: Boolean
                get() = this@MediaIslandView.windowBlurOn
                set(value) { this@MediaIslandView.windowBlurOn = value }
            override var windowBlurApplied: Boolean
                get() = this@MediaIslandView.windowBlurApplied
                set(value) { this@MediaIslandView.windowBlurApplied = value }
            override val titleScroll: ScrollingText? get() = this@MediaIslandView.titleScroll
            override val subScroll: ScrollingText? get() = this@MediaIslandView.subScroll
            override val buttonRow: LinearLayout? get() = this@MediaIslandView.buttonRow
            override val musicBlock: View? get() = this@MediaIslandView.musicBlock
            override val messageRow: View? get() = this@MediaIslandView.messageRow
            override val callRow: View? get() = this@MediaIslandView.callRow
            override val downloadRow: View? get() = this@MediaIslandView.downloadRow
            override val navRow: View? get() = this@MediaIslandView.navRow

            override fun dp(value: Int): Int = this@MediaIslandView.dp(value)
            override fun visibleRowList(): List<View> = this@MediaIslandView.visibleRowList()
            override fun splitOwnedRow(view: View): Boolean = this@MediaIslandView.splitOwnedRow(view)
            override fun applySceneBackgroundScale() = this@MediaIslandView.applySceneBackgroundScale()
            override fun refreshSplitBackgrounds() {
                this@MediaIslandView.splitSlots.forEach { it.win?.refreshBackground() }
            }
        })
    }

    internal fun applyCapsuleBackground(view: View, radiusPx: Float) =
        rowMaterials.applyCapsuleBackground(view, radiusPx)

    internal fun refreshRowMaterials() = rowMaterials.refreshRowMaterials()

    internal fun syncRowToneIfNeeded() = rowMaterials.syncRowToneIfNeeded()

    internal fun windowBackgroundDrawable(host: View, r: Float): android.graphics.drawable.Drawable =
        rowMaterials.windowBackgroundDrawable(host, r)

    internal fun syncWindowBlurForRows(force: Boolean = false) =
        rowMaterials.syncWindowBlurForRows(force)

    /** 设置里改了亮度/磨砂：在屏面板的行背景 + 主窗背景 + 消息独立窗背景按新值重刷一遍 */
    fun refreshMaterials() = rowMaterials.refreshMaterials()

    internal fun buildMessageRow(): LinearLayout {
        // 和大胶囊其余一样，排版交给共用行内容（Preset.CAPSULE = 消息行口径）
        val row = RowContent(context, RowContent.Preset.CAPSULE).apply {
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(HEIGHT_DP)
            ).apply { topMargin = dp(gapDp()) }
            visibility = View.GONE
            // 点击统一交给外层 container 做命中判断；否则子 View 会吃掉手势，
            // 消息胶囊就既不能滑动，也只能靠它自己的 OnClick 抢事件。
            isClickable = false
        }
        applyCapsuleBackground(row, GlassStyle.capsuleCornerPx(context, dp(HEIGHT_DP).toFloat(), dp(HEIGHT_DP).toFloat()))

        val icon = row.capsuleIcon()
        // 大胶囊不是队列，只展示最新一条；不再显示 ×N
        row.setTitle("")
        // 副标题必须显式可见：RowContent 里它默认 GONE（「没有副标题就别占位」），
        // 消息行是把它当正文用的，漏这一步就只剩联系人名、下面那行字永远不出现。
        row.subtitle.visibility = View.VISIBLE
        row.subtitle.text = ""
        row.trailing.visibility = View.GONE

        messageIcon = icon
        messageTitle = row.title
        messageSub = row.subtitle
        messageCount = row.trailing
        return row
    }

    internal fun ensureWindow(
        snapshot: IslandPrefs.Snapshot = IslandPrefs.load(context),
        onEntered: (() -> Unit)? = null,
        force: Boolean = false
    ): Boolean = coreModules.windowFactory.ensureWindow(snapshot, onEntered, force)

    /**
     * 子弹入场：窗口从左侧屏外切到目标位，alpha 0→0.12→0.72→1；
     * 到位后内容做一次轻微果冻。
     * 如果小胶囊列表正在屏幕上，先让它向下让位（190ms），再开始大胶囊入场。
     */
    internal fun startEnterAnimation(
        view: View,
        p: WindowManager.LayoutParams,
        content: View,
        snapshot: IslandPrefs.Snapshot,
        onEntered: (() -> Unit)? = null
    ) {
        // 已经有一条入场在跑：新消息/新会话刷新不要把它掐断重来。
        // 以前这里无条件 cancel，p.x 就停在插值到的那一帧，窗就"卡在半路"不动了。
        if (root === view && enterAnimator?.isRunning == true) {
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "已在入场，忽略重复起跑（不打断当前位移）"
            )
            return
        }
        // dev-843：取消上一段入场要留痕——重起会把 p.x 写回 fromX，
        // 日志里只看得到「整窗入场 fromX=…」看不出是谁把它打回屏外的
        if (enterAnimator?.isRunning == true) {
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "取消上一段入场 x=${p.x}（重起）"
            )
        }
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
            // 玻璃是窗背景：首帧也要整窗透明，否则会在落点先出现一层空壳
            p.alpha = 0f
            view.alpha = 1f
            runCatching { relayout(view, p) }
            // 拆窗是独立窗口，主窗被搬到屏外它们不会跟着，得手动摆过去
            syncSplitWindowX()
        } else {
            p.alpha = 1f
            view.alpha = 1f
        }
        val enterQueuedAt = SystemClock.uptimeMillis()
        val start: (Long) -> Unit = { batch ->
            // 这条日志要打在「真的起跑」那一刻，不能打在准备阶段：
            // 准备阶段打的话，收批的 32ms 和随后陆续到达的行全在它后面，
            // 日志看着像「边飞边长高」，其实那时候窗口还在屏外没动。
            DockBus.bigCapsuleEnterQueued = false
            enterStartedAt = SystemClock.uptimeMillis()
            if (mirrorMode) {
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "大胶囊", "MediaIslandView",
                    "宿主独占入场：App 仅跑让位/队列时序，窗口保持隐身"
                )
            }
            EntryQueue.dequeued(batch)
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "整窗入场 fromX=$fromX → $targetX 方向=左入 " +
                    "让位锁=${if (DockBus.deferEnter) "压住等面板" else "直接起跑"} " +
                    "收批=${SystemClock.uptimeMillis() - enterQueuedAt}ms " +
                    "行=${visibleRowList().size} 窗高=${params?.height ?: -1}px"
            )
            if (root !== view || view.parent == null) {
                DockBus.holdPanelYield = false
                DockBus.bigCapsuleEntering = false
                enterContentView = null
                dropPendingSplitEnters()
            } else {
                DockBus.bigCapsuleEntering = true
                // 小面板要靠这两个值算「接在第几颗之后」，必须和进入 true 同一拍写，
                // 否则它读到的还是上一轮的旧时刻。
                DockBus.bigEnterStartedAt = SystemClock.uptimeMillis()
                // 颗数不能数 visibleRowList：全拆窗下每行都被塞进独立窗、visibility=GONE，
                // 这里数出来是 1，小面板就只等 90ms（08:46 日志里 第1行 起跑=74ms 就是这么来的）。
                // 真正在屏上的颗数 = 已经建好的拆窗数。
                DockBus.bigEnterRowCount = maxOf(
                    splitSlots.count { it.win != null },
                    visibleRowList().size
                )
                // 第三步：这一刻由队列记账，小面板/新增行都从这里取「还差多少毫秒」
                EntryQueue.start(DockBus.bigEnterRowCount, batch)
                // dev-843：guard 提前挂到起跑之前——后面 flushPendingSplitEnters / bulletIn /
                // start() 任何一步抛异常，也还能兜底落位并留下日志
                armEnterGuard(view, p, targetX, snapshot)
                // 主窗这一刻才算真起跑：把收批期间攒下的拆窗入场统一放行，
                // 四扇窗从这里同一个基准算 0/80/160/240，才是「依次左入」。
                flushPendingSplitEnters()
                enterAnimator = CapsuleAnimator.bulletIn(
                    view = view,
                    p = p,
                    fromX = fromX,
                    toX = targetX,
                    windowAlpha = true,
                    onFrame = {
                        runCatching { relayout(view, p) }
                        syncSplitWindowX()
                    },
                    onTrace = { t ->
                        IslandTapDiag.recordEvent(
                            context, "ENTRY", "大胶囊", "MediaIslandView", "入场$t"
                        )
                    },
                    onEnd = {
                        // dev-844：入场到位这一刻 p.x 才第一次是落点值，必须重发一次 carrier。
                        // 建窗那一刻（show/mirrorTick）发的两帧是 p.x=fromX（-1080）的旧帧，
                        // 之前一直到收起都没有再发 —— 时间链里「入场末帧 x=0」后面紧跟着
                        // 「CARRIER … @(-980,211) ×2」就是那两帧旧帧被广播延迟送达，不是窗没动。
                        runCatching { publishCarrierState() }
                        content.scaleX = 1f
                        content.scaleY = 1f
                        enterAnimator = CapsuleAnimator.jelly(content) {
                            enterContentView = null
                            syncSplitWindowX()
                            syncSplitWindowAlpha()
                            DockBus.bigCapsuleEntering = false
                            EntryQueue.stop(batch)
                            // 大胶囊先落位，随后才让下方小胶囊新增行
                            DockBus.holdPanelYield = false
                            // 入场期间小面板的让位被冻结过：这里补一次布局通知，
                            // 让它按最终高度对齐，否则会出现「胶囊没下移」。
                            DockBus.onMediaLayoutChanged?.invoke()
                            // 让位锁放行后补发一拍宿主快照（之前挂锁时 mirrorModel 返回 null）
                            mirrorTick()
                            handler.post { persistLandscapeScene("入场落定") }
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
            val plannedRows = maxOf(
                splitSlots.count { it.win != null },
                visibleRowList().size,
                residencyRules().count { it.showing }
            )
            // 被让位锁压住时也要先占一个批次：小面板的行窗如果先到，才能看到 queued 并停在屏外等。
            pendingEnterBatch = EntryQueue.beginBatch(plannedRows)
            pendingEnterStart = start
            pendingEnterView = view
            handler.removeCallbacks(enterWatchdog)
            handler.postDelayed(enterWatchdog, 420L)
            return
        }
        scheduleEnterStart(start)
    }

    /**
     * 同一批胶囊往往隔 5～7ms 陆续到达（4 大 4 小同拍、消息 + 音乐一起醒）。
     * 立刻起跑的话窗口一边往右飞一边长高（117→176→235dp 三跳），看着就是「边飞边抽条」。
     * 起跑前等 32ms 收批：期间又来一行就重新计时，等这波行齐了再一起飞。
     * 窗口这时还停在屏外（x=-1080），长高全发生在看不见的地方。
     */
    internal var enterStartDebounce: Runnable? = null

    internal fun scheduleEnterStart(start: (Long) -> Unit) {
        // 排队期间告诉小面板「大胶囊还没落位」，新增行等它落地再动。
        // 颗数必须在这时就记进队列：小面板 panelShow 会早于 EntryQueue.start，
        // 只等 start 才记 rows，面板会读到 0 并按固定 90ms 抢跑。
        DockBus.bigCapsuleEnterQueued = true
        val plannedRows = maxOf(
            splitSlots.count { it.win != null },
            visibleRowList().size,
            residencyRules().count { it.showing }
        )
        val batch = EntryQueue.beginBatch(plannedRows)
        enterStartDebounce?.let { handler.removeCallbacks(it) }
        val r = Runnable {
            enterStartDebounce = null
            // dev-843：起跑里任何一步抛异常都要留痕——以前它会把整段入场吞掉，
            // 窗口停在 fromX 且之后没有人再兜（日志里只剩「整窗入场」）
            try {
                start(batch)
            } catch (t: Throwable) {
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "大胶囊", "MediaIslandView",
                    "入场起跑异常 ${t.javaClass.simpleName} ${t.message?.take(24)}"
                )
            }
        }
        enterStartDebounce = r
        handler.postDelayed(r, ENTER_BATCH_MS)
    }

    /** 入场落位兜底：320ms 的位移万一被打断/掉帧停在半路，到点直接压到最终 x */
    internal val enterGuard: Runnable = object : Runnable {
        override fun run() {
            val v = root ?: return
            val p = params ?: return
            // 已经在退场：别把窗拽回入场落点
            // dev-843：早退也要留痕，不然分不清「guard 没跑」还是「跑了没打日志」
            if (exiting || closing) {
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "大胶囊", "MediaIslandView",
                    "兜底跳过 退场中 exiting=$exiting closing=$closing x=${p.x}"
                )
                return
            }
            if (gestureActive) {
                // 用户正在拖：让手势决定位置，收尾时再兜
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "大胶囊", "MediaIslandView",
                    "兜底顺延 手势中 x=${p.x} 目标=$enterTargetX"
                )
                handler.postDelayed(this, 120L)
                return
            }
            val target = enterTargetX
            if (p.x != target) {
                val anim = enterAnimator
                if (anim?.isRunning == true && enterGuardRetry < 3) {
                    // 动画还在跑（只是掉帧慢）：再等 120ms，别和它抢
                    enterGuardRetry++
                    IslandTapDiag.recordEvent(
                        context, "ENTRY", "大胶囊", "MediaIslandView",
                        "入场未到位 动画仍在跑 第${enterGuardRetry}次 x=${p.x} 目标=$target"
                    )
                    handler.postDelayed(this, 120L)
                    return
                }
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "大胶囊", "MediaIslandView",
                    "入场未到位 x=${p.x} 目标=$target，兜底落位"
                )
                p.x = target
                p.alpha = windowBaseAlpha
                v.alpha = 1f
                runCatching { relayout(v, p) }
                // dev-844：落位后补发 carrier（否则跨进程那份还是建窗时的 fromX=-1080）
                runCatching { publishCarrierState() }
                // dev-843：兜底不只改 p.x，还要把入场收尾走完。
                // anim.cancel() → onAnimationEnd → onEnd（果冻 → bigCapsuleEntering=false /
                // EntryQueue.stop / onMediaLayoutChanged）。动画对象没了就按同一份收尾自己收。
                if (anim?.isRunning == true) {
                    anim.cancel()
                } else {
                    enterContentView = null
                    syncSplitWindowX()
                    syncSplitWindowAlpha()
                    DockBus.bigCapsuleEntering = false
                    EntryQueue.stop()
                    DockBus.holdPanelYield = false
                    DockBus.onMediaLayoutChanged?.invoke()
                    handler.post { persistLandscapeScene("兜底落位") }
                }
            } else {
                // 到位后也留一条：能证明 guard 这一拍确实跑了
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "大胶囊", "MediaIslandView",
                    "兜底检查 已到位 x=${p.x}"
                )
            }
        }
    }

    internal var enterTargetX = 0
    internal var enterGuardRetry = 0

    internal fun armEnterGuard(
        view: View,
        p: WindowManager.LayoutParams,
        targetX: Int,
        snapshot: IslandPrefs.Snapshot
    ) {
        enterTargetX = targetX
        enterGuardRetry = 0
        handler.removeCallbacks(enterGuard)
        handler.postDelayed(enterGuard, CapsuleSwipe.ENTER_MS + 200L)
    }

    /**
     * 整窗入场收尾：主窗亮回静止透明度时，把拆出去的独立窗也拉齐。
     * 拆窗的 alpha 是建窗那一刻从主窗参数克隆的，入场途中建出来的会克隆到 0，
     * 之后没人再叫它 —— 屏上就是「有窗、占位、看不见」。
     */
    /**
     * 整窗横向位移同步：主窗 p.x 每帧在动，拆窗必须跟着动，
     * 否则建窗时克隆到的 p.x（可能还在屏外 -1080）会永久留在那儿 —— 胶囊在、位置在屏外。
     */
    internal val splitWindowSync: MediaSplitWindowSync by lazy {
        MediaSplitWindowSync(object : MediaSplitWindowSync.Host {
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val splitWins: List<CapsuleRowWindow> get() = this@MediaIslandView.splitWins
            override val windowBaseAlpha: Float get() = this@MediaIslandView.windowBaseAlpha
        })
    }

    internal fun syncSplitWindowX() = splitWindowSync.syncX()

    /**
     * 入场期的横向跟随循环：每帧抄一次主窗 p.x 给拆窗。
     * 不能只挂在入场动画的 onFrame 上 —— 那条回调一旦被取消/没跑到（日志里
     * 「入场闸门 bigCapsuleEntering 超时强制放行」就是它没跑完），拆窗就永远停在
     * 建窗那一刻的 x=-1080 上：槽位对、窗也在，就是看不见。
     */
    internal val splitXSync: Runnable = object : Runnable {
        override fun run() {
            syncSplitWindowX()
            if (DockBus.bigCapsuleEntering && xSyncLeft-- > 0) {
                handler.postDelayed(this, 16L)
            } else {
                syncSplitWindowX()
                IslandTapDiag.recordEvent(
                    context, "ENTRY", "拆窗对齐", "MediaIslandView",
                    "x=${params?.x} 扇=${splitWins.size} 剩余入场=${DockBus.bigCapsuleEntering}"
                )
            }
        }
    }
    internal var xSyncLeft = 0

    /** dev-1022：转屏/改宽度后，拆窗宽度也跟主窗当前值对齐（同宽直接跳过） */
    internal fun syncSplitWindowWidth() = splitWindowSync.syncWidth()

    internal fun syncSplitWindowAlpha() = splitWindowSync.syncAlpha()

    /** 是否真的有被压住、等让位放行的大胶囊入场 */
    fun hasPendingEnter(): Boolean = pendingEnterStart != null

    /** 让位动画结束（或超时兜底）：放行被压住的大胶囊入场 */
    fun startDeferredEnter() {
        val s = pendingEnterStart
        val batch = pendingEnterBatch
        val v = pendingEnterView
        clearPendingEnter()
        yieldSettledAt = SystemClock.uptimeMillis()
        // 让位结束：两把锁到这里才算放行，并立刻把这一拍快照补发给宿主
        DockBus.deferEnter = false
        DockBus.holdPanelYield = false
        syncSplitWindowAlpha()
        if (s != null && v != null && v.parent != null) {
            s.invoke(batch)
        } else {
            // 窗口已经被撤掉了：不能起跑，把冻结的让位一并松开
            DockBus.holdPanelYield = false
            DockBus.bigCapsuleEntering = false
            EntryQueue.stop()
            dropPendingSplitEnters()
        }
        mirrorTick()
    }

    /** 让位锁放行的时刻：这条路面板已经让完，紧接着的快照不再加推迟（否则白等 100 多毫秒） */
    internal var yieldSettledAt = 0L

    /** 大胶囊整块高度（px）：行数 × 58dp + 行间距，给让位闸门算时间量 */
    internal fun bigHeightPx(): Int {
        val n = panelRows().size.coerceAtLeast(1)
        return dp(n * CapsuleSwipe.ROW_H_DP + (n - 1) * CapsuleSwipe.ROW_GAP_DP)
    }

    internal fun clearPendingEnter() {
        pendingEnterStart = null
        pendingEnterBatch = -1L
        pendingEnterView = null
        handler.removeCallbacks(enterWatchdog)
    }

    /** 主窗起跑：收批期间停在屏外的拆窗按各自序号放行 */
    internal fun flushPendingSplitEnters() {
        if (pendingSplitEnters.isEmpty()) return
        val list = ArrayList(pendingSplitEnters)
        pendingSplitEnters.clear()
        // 放行这一刻按「当前真实槽位」重新排号，再从同一个时间基准（现在）依次起跑：
        // 0/80/160/240 严格对应屏幕从上到下，和哪颗先建出来无关。
        val ordered = list.sortedBy { t ->
            splitOrder.indexOf(t.second).let { if (it >= 0) it else 99 }
        }
        ordered.forEachIndexed { i, t ->
            val (win, row, finalX) = t
            if (!win.hasRow()) return@forEachIndexed
            // 停在屏外这段时间里槽位可能已经变了（通话插到音乐前面）：起跑前落一次准确 y，
            // 否则第一颗 0ms 就位时还带着建窗那一刻的旧槽。
            val wantedY = splitYFor(row)
            if (win.yNow() != wantedY) win.moveTo(wantedY)
            splitSlots.firstOrNull { it.row === row }?.let { it.lastTargetY = wantedY }
            val delay = (i * CapsuleEntry.ROW_STAGGER_MS).toInt()
            IslandTapDiag.recordEvent(
                context, "ENTRY", "行窗放行", "MediaIslandView",
                "第${i + 1}颗 起跑=${delay}ms 落点=$finalX y=$wantedY"
            )
            win.enterIn(delay, alphaOverride = windowBaseAlpha, toXOverride = finalX)
        }
    }

    /**
     * 入场作废（整块被撤/被划走）：攒着的拆窗入场一律丢掉。
     * 那些窗停在屏外且 selfEntering=true，不丢的话它们会一直隐身挂着。
     */
    internal fun dropPendingSplitEnters() {
        if (pendingSplitEnters.isEmpty()) return
        pendingSplitEnters.clear()
    }

    /** 没人放行也不能让大胶囊一直停在屏外 */
    internal val enterWatchdog: Runnable = object : Runnable {
        override fun run() {
            // 小面板还按着/还在下移：不能先起跑，否则大胶囊会压在小面板上。
            // 面板松手/回弹结束会通过 DockBus.onSmallPanelIdle 再放行。
            if (DockBus.holdPanelYield && DockBus.smallPanelShowing) {
                IslandTapDiag.recordEvent(
                    context, "ENTER", "大胶囊面板", "MediaIslandView",
                    "让位未完成，watchdog 顺延"
                )
                handler.postDelayed(this, 200L)
                return
            }
            // 小面板已经收了：让位锁随之释放，别让大胶囊一直停在屏外
            if (!DockBus.smallPanelShowing) DockBus.holdPanelYield = false
            IslandTapDiag.recordEvent(
                context, "ENTER", "大胶囊面板", "MediaIslandView",
                "让位放行超时，兜底起跑"
            )
            startDeferredEnter()
        }
    }

    /**
     * 整块原地淡出：窗和内容一起 alpha 走到 0，**不做横向飞出**。
     * 只用于手动上滑 / 横滑收起；自动回缩与点主体跳应用走逐行右出（[exitRowsThenFinish]）。
     *
     * dev-55：只动**窗口** alpha 这一层。以前同时写 view.alpha 和 p.alpha，
     * 两个 alpha 相乘 → 前段掉得快、后段拖尾，Flyme 上还会因为窗口每帧重设属性而抖，
     * 观感就是「淡出一直闪」。系统模糊本身跟随窗口 alpha，一层淡就够。
     */
    internal fun fadeOutPanel(view: View, p: WindowManager.LayoutParams, onEnd: () -> Unit) {
        exitAnimator?.cancel()
        if (view.parent == null) {
            exitAnimatedBeforeHide = true
            onEnd()
            return
        }
        // 在屏补拍到此为止：淡出过程中再换背景快照，玻璃会一跳一跳
        GlassSnapshot.stopLive()
        // 独立窗行的玻璃不在主窗里：主窗淡出时必须一起淡，否则就是
        // 「主胶囊没了、下面几枚还亮着，最后一并摘掉」——手动收起最明显的顿点。
        splitWins.forEach { it.fadeOutWithPanel() }
        // 不去动 view.alpha：手势里它可能已经被压到某个值，强行拉回 1 会先亮一下再淡，
        // 那一下就是「闪」。只走窗口这一层，两层相乘的总透明度仍然连续降到 0。
        val fromA = p.alpha.coerceIn(0f, 1f)
        // 行级淡出已经把窗 alpha 带到 0：主窗没得淡了，但如果还有独立窗行在屏上，
        // 不能立刻摘——让它们把这 230ms 淡完再收，否则就是「主行淡没了、余下几枚瞬删」。
        if (fromA <= 0.01f && splitWins.isEmpty()) {
            // 手势里已经把窗淡到 0（上滑上浮淡出）：没有可淡的了，直接进摘窗
            exitAnimatedBeforeHide = true
            onEnd()
            return
        }
        exitAnimator = android.animation.ValueAnimator.ofFloat(fromA, 0f).apply {
            duration = CapsuleSwipe.COLLAPSE_MS
            interpolator = android.view.animation.AccelerateInterpolator(1.4f)
            addUpdateListener { a ->
                p.alpha = (a.animatedValue as Float).coerceIn(0f, 1f)
                runCatching { relayout(view, p) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    exitAnimator = null
                    p.alpha = 0f
                    runCatching { relayout(view, p) }
                    exitAnimatedBeforeHide = true
                    onEnd()
                }
            })
        }
        exitAnimator?.start()
    }

    // ---------------------------------------------------------------- 收起 / 展开

    /** 点播放器 → 收进顶部中间的共用花朵 */
    fun collapse(auto: Boolean = false) {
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
                    runCatching {
                        controller?.let { bindControllerDirect(it) }
                        controller?.let { renderFromSession(it, pkg) }
                    }.onFailure {
                        MediaRenderDiagnostics.record(context, "RENDER", "会话渲染异常（点花）", it)
                    }
                }
            }
            // 「音乐岛收起」和「还在放」是两件事：暂停/停止时收起不该留一颗唱片。
            // 只有真的在播才把播放器算作「收在花里」，否则花上只剩消息（角标/图标环）。
            val stillPlaying = !pausedAwayGate.isAway && sessionStatePlaying()
            DockBus.mediaDocked = stillPlaying
            DockBus.musicLive = stillPlaying
            if (!stillPlaying) DockBus.mediaTap = null
            if (stillPlaying || IslandInbox.size > 0) {
                // 统一落花入口：开不开、谁在屏，全部由 FlowerCarrier 按三个事实算。
                FlowerCarrier.refresh(context, "音乐收起")
                if (!hosted && !DockBus.isShowing()) {
                    // 一次没画出来就再来一次：第一次常败在陈旧岛窗承载或建窗抢锁，
                    // 直接放弃就变成「音乐收了、唱片盘没有」。
                    // FlowerCarrier / DockBus 会按登记事实自己清陈旧承载。
                    IslandNotificationListener.record("收花第一次没出来，重试一次")
                    FlowerCarrier.refresh(context, "音乐收起重试")
                    if (!DockBus.isShowing()) {
                        IslandNotificationListener.record("收花失败：本地窗口没开出来（无唱片盘）")
                    } else {
                        IslandNotificationListener.record("收花第二次成功")
                    }
                }
            } else {
                // 没消息、也没在播：收起就是纯收起，不留任何花
                FlowerCarrier.refresh(context, "音乐收起且队列为空")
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
        } else if (auto) {
            // 自动回缩（定时到点 / 消息超时整块收）：按自上而下顺序逐行右出级联退场，
            // 再摘窗收花；不走「先原地淡出再右飞」的两段式。
            exitRowsThenFinish(p2, tail)
        } else {
            // 手动上滑 / 横滑收起：原地淡出，不做横向飞出。
            fadeOutPanel(view, p2, tail)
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
    internal fun exitRowsThenFinish(
        p: WindowManager.LayoutParams,
        onEnd: () -> Unit,
        single: View? = null
    ) {
        val toX = context.resources.displayMetrics.widthPixels.toFloat()
        rowExitAnimator?.cancel()
        // 拆窗行在各自独立窗里：主窗行走 rowsOutRight，独立窗走自己的 exitRight，
        // 两边并行退场，都结束后再摘窗收花。
        val activeSplit = splitSlots.filter { slot ->
            slot.win != null && slot.row != null && (single == null || single === slot.row)
        }.sortedBy { slot ->
            splitOrder.indexOf(slot.row).let { if (it >= 0) it else Int.MAX_VALUE }
        }
        val splitRows = activeSplit.mapNotNull { it.row }.toSet()
        val rowsAll = if (single != null) listOf(single) else visibleRowList()
        val mainRows = rowsAll.filter { it !in splitRows }
        // 右出前把内容拉回完全不透明：入场/手势留下的行 alpha 若是 0.x，
        // 退场那 230ms 里就会"壳在滑、字没了"。位移和变淡都由动画重新接管。
        mainRows.forEach { r ->
            r.animate().cancel()
            r.alpha = 1f
            r.translationX = 0f
            r.translationY = 0f
        }
        IslandTapDiag.recordEvent(
            context, "ENTRY", "大胶囊", "MediaIslandView",
            "右出 rows=${mainRows.size} 拆窗=${activeSplit.size} " +
                "alpha=${mainRows.joinToString(",") { "%.2f".format(it.alpha) }}"
        )
        var pending = if (mainRows.isNotEmpty()) 1 else 0
        pending += activeSplit.size
        if (pending == 0) {
            onEnd()
            return
        }
        val done = {
            if (--pending == 0) {
                // 行已经逐行飞出去了：接下来 hide() 只管摘窗，不要再整窗右飞一遍
                exitAnimatedBeforeHide = true
                onEnd()
            }
        }
        // 行独占主窗时，位移/透明度整份交给窗体一起走（syncOf），
        // 否则只有行内容往右飞，窗那层胶囊壳还钉在原位 —— 就是「壳后于消息」那一帧。
        val syncs = mainRows.associateWith { rowWindowSync(it) }
        if (mainRows.isNotEmpty()) {
            rowExitAnimator = CapsuleAnimator.rowsOutRight(
                mainRows, baseDelayMs = 0L, toX = toX, syncOf = { syncs[it] }
            ) {
                rowExitAnimator = null
                done()
            }
            rowExitAnimator?.start()
        }
        // 各拆窗行排在主窗各行之后飞（每行 70ms 错峰），保持「主岛先出、附加行后出」
        activeSplit.forEachIndexed { idx, slot ->
            slot.win?.exitRight(done, delayMs = (mainRows.size + idx) * CapsuleSwipe.EXIT_STEP_MS)
        }
    }

    internal fun undock(animate: Boolean) {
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
                runCatching { relayout(view, p) }
            }
        } else {
            p.width = windowWidth(lastSnapshot)
            p.height = dp(HEIGHT_DP) + 2 * slackPx()
            p.x = layoutX(lastSnapshot.xDp)
            p.y = restY(lastSnapshot.yDp)
            applyStackWidth(lastSnapshot)
            runCatching { relayout(view, p) }
        }
        scheduleAutoCollapse()
    }

    internal fun animateWindow(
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
            onFrame = { runCatching { relayout(view, p) } },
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
    /**
     * 命中哪一行：按「固定竖排槽位」算，不信每行 View 自己的 top/bottom。
     *
     * 行是等高的（HEIGHT_DP）、行距固定（gapDp），竖排顺序恒为
     * 通话 → 音乐 → 下载 → 消息 → 导航（GONE 的跳过）。
     * 以前用 getLocationOnScreen 逐行判：整窗高度从 58dp 拉到 250dp 的那几帧里，
     * 行的 top/bottom 还是旧值，手指按在通话上会命中下载行 —— 于是「点通话、删下载」。
     * 落点在两行之间的缝里时，就近归给最近的一行（超过一整行才算没命中）。
     */
    internal val rowRouting: MediaRowRouting by lazy {
        MediaRowRouting(object : MediaRowRouting.Host {
            override val callRow: View? get() = this@MediaIslandView.callRow
            override val callShowing: Boolean get() = this@MediaIslandView.callShowing
            override val musicBlock: View? get() = this@MediaIslandView.musicBlock
            override val downloadRow: View? get() = this@MediaIslandView.downloadRow
            override val downloadShowing: Boolean get() = this@MediaIslandView.downloadShowing
            override val messageRow: View? get() = this@MediaIslandView.messageRow
            override val messageShowing: Boolean get() = this@MediaIslandView.messageShowing
            override val navRow: View? get() = this@MediaIslandView.navRow
            override val navShowing: Boolean get() = this@MediaIslandView.navShowing
            override val stack: LinearLayout? get() = this@MediaIslandView.stack
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val root: View? get() = this@MediaIslandView.root
            override val windowBaseAlpha: Float get() = this@MediaIslandView.windowBaseAlpha

            override fun dp(value: Int): Int = this@MediaIslandView.dp(value)
            override fun gapDp(): Int = this@MediaIslandView.gapDp()
            override fun visibleRowList(): List<View> = this@MediaIslandView.visibleRowList()
            override fun splitWindowOf(row: View?): CapsuleRowWindow? =
                splitSlots.firstOrNull { it.row === row }?.win

            override fun resetFollowAlpha() = this@MediaIslandView.resetFollowAlpha()
            override fun relayout(view: View?, p: WindowManager.LayoutParams, followSplit: Boolean) =
                this@MediaIslandView.relayout(view, p, followSplit)
        })
    }

    internal fun resolveRowAt(rawY: Float): Pair<View?, Int> = rowRouting.resolveRowAt(rawY)

    /**
     * 这一行是否独占主窗（独占时横滑 / 上滑要连窗体一起跟手，否则只平移行内容会留下空背景板）。
     * 消息行在自己的 [CapsuleRowWindow] 里，不走这里。
     */
    internal fun rowOwnsWindow(row: View?): Boolean = rowRouting.rowOwnsWindow(row)

    /** 这一行是否已经拆进自己的独立窗（不占主窗手势/窗体） */
    internal fun isSplitRow(row: View?): Boolean = rowRouting.isSplitRow(row)

    /**
     * 行级动画的窗体同步：独占窗的行把每帧位移 / 透明度推给所属窗体；
     * 共用主窗的行返回 null，窗体不能跟着某一行飞。
     *
     * 注意这里是**二选一**：位移要么给窗、要么给 View。以前两处都写，
     * 窗移到 base+tx、行在窗里又偏 tx，实际是两倍位移；自绘材质挂在行上之后，
     * 「窗带着行整体走」才是一次干净的位移，行自己的 translation 必须归零。
     */
    internal fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync? =
        rowRouting.rowWindowSync(row)

    internal val coreModules: MediaCoreModules by lazy { MediaCoreModules(this) }

    internal fun attachSwipeDismiss(container: View, p: WindowManager.LayoutParams) =
        coreModules.swipeDismiss.attachSwipeDismiss(container, p)

    /** 横向划到整屏外：和小面板 swipeOutPill 同一条右出曲线，结束后删/收 */
    /**
     * 横滑收起：**原地淡出**，不做右出位移。
     *
     * 用户口径（12-07）：所有胶囊的左右划 / 上划都是淡出效果，不接右出动画；
     * 右出（230ms + 60ms 错峰）只留给整组自动收起。
     * 用 fadeUpRow 时把上浮距离传 0：曲线、时长、窗级同步和上滑那条完全同源。
     */
    internal val rowFlyOut: MediaRowFlyOut by lazy {
        MediaRowFlyOut(object : MediaRowFlyOut.Host {
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val root: View? get() = this@MediaIslandView.root
            override val windowBaseAlpha: Float get() = this@MediaIslandView.windowBaseAlpha
            override var rowFlyAnimator: android.animation.ValueAnimator?
                get() = this@MediaIslandView.rowFlyAnimator
                set(value) { this@MediaIslandView.rowFlyAnimator = value }

            override fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync? =
                this@MediaIslandView.rowWindowSync(row)
            override fun splitWindowOf(row: View?): CapsuleRowWindow? =
                splitSlots.firstOrNull { it.row === row }?.win
            override fun layoutX(xDp: Int): Int = this@MediaIslandView.layoutX(xDp)
            override fun restY(yDp: Int): Int = this@MediaIslandView.restY(yDp)
            override fun lastSnapshotX(): Int = this@MediaIslandView.lastSnapshot.xDp
            override fun lastSnapshotY(): Int = this@MediaIslandView.lastSnapshot.yDp
            override fun resetRow(row: View?) = this@MediaIslandView.resetRow(row)
            override fun relayout(view: View?, p: WindowManager.LayoutParams, followSplit: Boolean) =
                this@MediaIslandView.relayout(view, p, followSplit)
        })
    }

    internal fun fadeRowOutInPlace(row: View?, then: () -> Unit) = rowFlyOut.fadeRowOutInPlace(row, then)

    /** 横向没到临界点：这一行回弹到原位并补回透明度（Overshoot，轻弹一下） */
    internal fun springRowBackX(row: View?) = rowFlyOut.springRowBackX(row)

    /**
     * 实况条数变了（导航实况出现 / 被撤 / 外卖来了）：把窗口整体挪到新的落位。
     * 用 shiftY 走 190ms，不能瞬移——状态栏那条卡是渐入的，硬跳会像闪了一下。
     */
    internal val rootReflow: MediaRootReflow by lazy {
        MediaRootReflow(object : MediaRootReflow.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val root: View? get() = this@MediaIslandView.root
            override val gestureActive: Boolean get() = this@MediaIslandView.gestureActive
            override val mirrorArmed: Boolean get() = this@MediaIslandView.mirrorArmed
            override val mirrorMode: Boolean get() = this@MediaIslandView.mirrorMode
            override var pendingReflow: Boolean
                get() = this@MediaIslandView.pendingReflow
                set(value) { this@MediaIslandView.pendingReflow = value }
            override var lastSnapshot: IslandPrefs.Snapshot
                get() = this@MediaIslandView.lastSnapshot
                set(value) { this@MediaIslandView.lastSnapshot = value }
            override var reflowAnimator: android.animation.ValueAnimator?
                get() = this@MediaIslandView.reflowAnimator
                set(value) { this@MediaIslandView.reflowAnimator = value }

            override fun restY(yDp: Int): Int = this@MediaIslandView.restY(yDp)
            override fun layoutX(xDp: Int): Int = this@MediaIslandView.layoutX(xDp)
            override fun windowWidth(snapshot: IslandPrefs.Snapshot): Int =
                this@MediaIslandView.windowWidth(snapshot)
            override fun applyStackWidth(snapshot: IslandPrefs.Snapshot) =
                this@MediaIslandView.applyStackWidth(snapshot)
            override fun relayout(view: View?, p: WindowManager.LayoutParams) =
                this@MediaIslandView.relayout(view, p)
            override fun mirrorTick() = this@MediaIslandView.mirrorTick()
            override fun postDelayed(r: Runnable, delayMs: Long) { handler.postDelayed(r, delayMs) }
            override fun syncSplitWindowX() = this@MediaIslandView.syncSplitWindowX()
            override fun syncSplitWindowWidth() = this@MediaIslandView.syncSplitWindowWidth()
            override fun syncSceneAlpha() = this@MediaIslandView.syncSceneAlpha()
            override fun refreshRowMaterials() = this@MediaIslandView.refreshRowMaterials()
            override fun persistLandscapeScene(reason: String) =
                this@MediaIslandView.persistLandscapeScene(reason)
        })
    }

    internal fun noteLand(y: Int) = rootReflow.noteLand(y)

    internal fun skipReflow(why: String) = rootReflow.skipReflow(why)

    internal fun reflowForLiveReserve() = rootReflow.reflowForLiveReserve()

    /** 转屏/分辨率变化：按当前方向重算 y 与宽度，直接落位（转屏本身就是硬切换，不做动画） */
    internal fun reflowForConfig() = rootReflow.reflowForConfig()

    /** 纵向没到阈值：整窗 y 与透明度回弹到拖拽起点，小面板由 groupRelease 一起回弹 */
    internal val windowSpring: MediaWindowSpring by lazy {
        MediaWindowSpring(object : MediaWindowSpring.Host {
            override val root: View? get() = this@MediaIslandView.root
            override val dialog: Dialog? get() = this@MediaIslandView.dialog
            override val params: WindowManager.LayoutParams? get() = this@MediaIslandView.params
            override val windowBaseAlpha: Float get() = this@MediaIslandView.windowBaseAlpha
            override val pendingReflow: Boolean get() = this@MediaIslandView.pendingReflow
            override val lastSnapshot: IslandPrefs.Snapshot get() = this@MediaIslandView.lastSnapshot
            override var animator: android.animation.ValueAnimator?
                get() = this@MediaIslandView.animator
                set(value) { this@MediaIslandView.animator = value }

            override fun restY(yDp: Int): Int = this@MediaIslandView.restY(yDp)
            override fun relayout(view: View?, p: WindowManager.LayoutParams) =
                this@MediaIslandView.relayout(view, p)
        })
    }

    internal fun springWindowBack(p: WindowManager.LayoutParams, v: View, toY: Int) =
        windowSpring.springWindowBack(p, v, toY)

    internal fun resetFollowAlpha() = windowSpring.resetFollowAlpha()

    internal fun resetWindowFollow(v: View?, p: WindowManager.LayoutParams, toX: Int, toY: Int) =
        windowSpring.resetWindowFollow(v, p, toX, toY)

    internal fun springWindowFollowBack(
        p: WindowManager.LayoutParams,
        v: View,
        toX: Int,
        toY: Int,
        horizontal: Boolean = true
    ) = windowSpring.springWindowFollowBack(p, v, toX, toY, horizontal)

    /** 上划没到阈值：这一行的 y 和透明度动画回原位（不再动整扇窗） */
    internal fun resetRow(row: View?) {
        if (row == null) return
        // 行会被复用（同一颗 View 反复 SHOW）：上一轮若卡在退场里，这里不清就会让
        // 这一轮所有 exitRowUnified 都变成「重复请求」，永远收不掉。
        exitInFlight.remove(row)
        exitStartedAt.remove(row)
        leavingRows.remove(row)
        leavingAfters.remove(row)
        extraOutAnimators.remove(row)?.cancel()
        row.animate().cancel()
        row.alpha = 1f
        row.translationX = 0f
        row.translationY = 0f
    }

    /** 收掉一行前：记下仍在场各行在父布局里的 top，供补位动画算上滑距离 */
    internal val rowReflow: MediaRowReflow by lazy {
        MediaRowReflow(object : MediaRowReflow.Host {
            override val stack: LinearLayout? get() = this@MediaIslandView.stack
            override val reflowAnimators: HashMap<View, android.animation.ValueAnimator>
                get() = this@MediaIslandView.reflowAnimators

            override fun visibleRows(): List<View> = this@MediaIslandView.visibleRowList()
        })
    }

    internal fun topsBeforeHidden(except: View?): Map<View, Int> = rowReflow.topsBeforeHidden(except)

    internal fun animateRowReflow(oldTops: Map<View, Int>, removedTop: Int) =
        rowReflow.animateRowReflow(oldTops, removedTop)

    internal fun springRowBack(row: View?) = rowFlyOut.springRowBack(row)

    internal fun musicBodyTap(source: String) {
        IslandTapDiag.noteTouch(
            context, "音乐主体",
            "TAP $source docked=$docked 横屏=${IslandLayout.isLandscape(context)} " +
                "pkg=$currentPkg ${musicWindowGeomShort()}"
        )
        if (!docked) launchApp()
    }

    internal fun musicWindowGeomShort(): String = runCatching {
        splitWinOf(musicBlock)?.diag() ?: "主窗=${params?.let { "(${it.x},${it.y}) ${it.width}x${it.height}" } ?: "无"}"
    }.getOrDefault("几何读取失败")

    internal fun hitsButton(rawX: Float, rawY: Float): Boolean =
        MediaButtonBinder.containsTouch(buttonRow, rawX, rawY)

    // ---------------------------------------------------------------- 媒体会话

    /**
     * 直接用 MediaSession 控制播放，而不是依赖通知里的 action PendingIntent。
     * 后者的 PendingIntent 在后台发送经常被系统拦掉，表现就是「按了没反应」。
     */
    internal fun bindController(notification: Notification, pkg: String) {
        controller = MediaPlayback.resolveController(context, notification, pkg)
        val ctrl = controller ?: run {
            android.util.Log.d("DynamicIsland", "no media controller for $pkg, only action intents available")
            return
        }
        bindControllerDirect(ctrl)
    }

    internal val sessionCallbackDispatcher by lazy {
        MediaSessionCallbackDispatcher(object : MediaSessionCallbackDispatcher.Host {
            override val currentPkg: String
                get() = this@MediaIslandView.currentPkg

            override fun lastTitleOrNull(): String? = sessionIdentity.lastTitle

            override fun onTrackChanged(title: String) {
                userExpanded = false
                manuallyCollapsed = false
                sessionIdentity.rememberTrackTitle(title)
            }

            override fun showSessionTitle(title: String) {
                titleScroll?.setContent(title)
            }

            override fun applySessionArt(metadata: MediaMetadata) {
                val art = MediaArtDecoder.fromMetadata(context, metadata)
                // 走 applyArt：同步 artKey / NowArt，避免回调直接贴图后缓存与画面脱节
                if (art != null) {
                    applyArt(art, currentPkg, allowIcon = false, source = "session-cb")
                }
            }

            override fun updateButtonsState(state: Int) {
                this@MediaIslandView.updateButtonsState(state)
            }

            override fun scheduleAutoCollapse() {
                this@MediaIslandView.scheduleAutoCollapse()
            }

            override fun cancelAutoCollapse() {
                this@MediaIslandView.cancelAutoCollapse()
            }

            override fun onPlaybackStopped(state: Int) {
                this@MediaIslandView.handlePlaybackStopped(state)
            }
        })
    }

    internal fun makeControllerCallback(): MediaController.Callback =
        sessionCallbackDispatcher.createCallback()

    /** 从会话元数据直接填胶囊（无通知路径用）。 */
    internal fun renderFromSession(controller: MediaController, pkg: String) {
        val meta = runCatching { controller.metadata }.getOrNull()
        val content = MediaSessionContent.resolve(context, meta, lastNotification)

        applyArt(
            content.art,
            pkg,
            allowIcon = !artBinder.hasArt,
            source = content.artSource
        )
        if (content.displayTitle.isNotBlank()) titleScroll?.setContent(content.displayTitle)
        if (content.displayArtist.isNotBlank()) subScroll?.setContent(content.displayArtist)
        ensureRowHasContent(pkg, content.displayTitle, content.displayArtist)
        durationMs = content.durationMs
        if (buttonRow?.childCount == 0) {
            runCatching { buttonsFrom(null) }
                .onFailure { android.util.Log.d("DynamicIsland", "buttons failed: ${it.message}") }
        }
    }

    internal val autoCollapseScheduler = MediaAutoCollapseScheduler(
        context,
        object : MediaAutoCollapseScheduler.Host {
            override val docked: Boolean get() = this@MediaIslandView.docked
            override val messageShowing: Boolean get() = this@MediaIslandView.messageShowing
            override val collapseMs: Long get() = lastSnapshot.mediaCollapseMs

            override fun blocksAutoCollapse(): Boolean = this@MediaIslandView.blocksAutoCollapse()
            override fun blockingLabels(): String = this@MediaIslandView.blockingLabels()
            override fun musicRowVisible(): Boolean = this@MediaIslandView.musicRowVisible()
            override fun isMusicCountdownEligible(): Boolean =
                musicBlock?.let { !isLeaving(it) } == true

            override fun resetUserExpanded() {
                userExpanded = false
            }

            override fun hideMusicOnly(reason: String, manual: Boolean) {
                this@MediaIslandView.hideMusicOnly(reason, manual)
            }
        }
    )

    /** 自动回缩：交给消息胶囊/音乐岛共用的整组倒计时 */
    internal fun scheduleAutoCollapse() = autoCollapseScheduler.schedule()

    /**
     * 暂停/停止回调：立即按现有退场流程收音乐行，并把花切到应用盒。
     * 通话胶囊常驻时保留原有「暂停态音乐岛 + 独立回缩计时」；
     * BUFFERING/CONNECTING/SKIPPING 过渡态由会话回调分发器直接忽略。
     */
    internal fun handlePlaybackStopped(state: Int) {
        if (callShowing && !callEndRequested) {
            if (root != null && !docked) {
                IslandTapDiag.recordEvent(
                    context, "TIMER", "大胶囊面板", "MediaIslandView",
                    "暂停/停止，通话常驻，保留暂停态音乐岛（st=$state）"
                )
                scheduleAutoCollapse()
            } else {
                cancelAutoCollapse()
            }
            return
        }
        val rowVisible = musicRowVisible() && !isLeaving(musicBlock)
        if (rowVisible) {
            if (!closing && !exiting) {
                IslandTapDiag.recordEvent(
                    context, "HIDE", "音乐行", "MediaIslandView",
                    "原因=暂停立即收（st=$state）"
                )
                hideMusicOnly("暂停", manual = false, playbackStopped = true)
            }
            // 宿主注入时收窗不会走 DockBus.dock，这一句保证花当场从音乐盒切成应用盒；
            // 本地承载重复刷新也幂等，不改变原有退场动画。
            DockBus.musicLive = false
            FlowerCarrier.refresh(context, "暂停切应用盒")
        } else {
            // 没有大胶囊音乐行时可能只剩花上的音乐盒：清态并刷新，不等 5 秒轮询。
            DockBus.clearMediaDock(context)
        }
    }

    internal fun capsuleTouchDown() {
        MediaCapsuleTimerSync.touchDown(context, lastSnapshot.mediaCollapseMs)
    }

    internal fun capsuleTouchUp() {
        MediaCapsuleTimerSync.touchUp(context, lastSnapshot.mediaCollapseMs)
    }

    /**
     * 横滑音乐行：先暂停、关岛，并记下这次划走。
     * pause() 是异步的；这里 450ms 后补看一眼，真看到暂停才允许后续的 playing 被当成“重新播放”。
     */
    internal fun markPausedAway(reason: String) {
        pausedAwayGate.markAway(currentPkg)
        lastPlayingSeen = false
        DockBus.mediaDocked = false
        DockBus.musicLive = false
        runCatching { controller?.transportControls?.pause() }
        // 横滑收行会立即注销控制器回调，pause 的 PAUSED 回调多半等不到；不能等它再切花，
        // 否则宿主收起快照仍带着旧的 live=true，音乐盒要拖到 5 秒轮询才变应用盒。
        FlowerCarrier.refresh(context, "$reason 横滑暂停切应用盒")
        IslandTapDiag.recordEvent(
            context, "SWIPE", "音乐行", "MediaIslandView",
            "$reason=暂停并关岛 pausedAway=true"
        )
        handler.postDelayed({
            if (!pausedAwayGate.isAwayFor(currentPkg)) return@postDelayed
            if (sessionStatePlaying()) {
                // 播放器还没真正暂停：再补一次，但绝不清除划走抑制态。
                runCatching { controller?.transportControls?.pause() }
                IslandTapDiag.recordEvent(
                    context, "SWIPE", "音乐行", "MediaIslandView",
                    "划走后仍在播，补一次 pause；继续压住自动重建"
                )
            } else {
                pausedAwayGate.markPauseObserved()
                lastPlayingSeen = false
            }
        }, 450L)
    }

    internal fun sessionStatePlaying(): Boolean {
        val pkg = currentPkg.ifEmpty { return false }
        val ctrl = controller ?: activeControllerFor(pkg) ?: return false
        return MediaPlayback.isPlaying(ctrl)
    }

    internal fun isPlayingNow(): Boolean = MediaPlayback.isPlaying(controller)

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

    internal fun cancelAutoCollapse() = autoCollapseScheduler.cancel()

    /** 点胶囊主体（非按键）：跳进对应播放器 */
    internal fun launchApp() {
        if (currentPkg.isEmpty()) return
        // 和小胶囊点击一致：先把岛收掉再跳，不能让展开的音乐岛留在屏幕上。
        // 还在播就收进花里（花可以再点开），不在播直接撤窗。
        if (hasWindow()) collapseForJump()
        // 走统一入口：交给 SystemUI 宿主起 Flyme 小窗（宿主不在才普通跳转）
        val ok = IslandLaunch.open(context, null, currentPkg, preferPackage = true)
        if (!ok) Log.d(TAG, "launch $currentPkg failed")
    }

    fun isDismissed(pkg: String): Boolean = dismissedPkg == pkg

    /** 会话是否处于播放/缓冲/连接态。 */
    internal fun isPlayingState(ctrl: MediaController?): Boolean = MediaPlayback.isPlaying(ctrl)

    internal fun playingNowOf(pkg: String): Boolean =
        isPlayingState(controller ?: activeControllerFor(pkg))

    internal fun activeControllerFor(pkg: String): MediaController? =
        MediaPlayback.findActiveController(context, pkg)

    internal fun sceneDim(): Boolean = MediaSceneAppearance.dim(context)

    internal fun windowRestAlpha(): Float = MediaSceneAppearance.restAlpha(context)

    /** 进出视频场景时窗口 alpha 跟上；同值时不动，避免每 500ms 白刷一次 layout */
    internal fun syncSceneAlpha() {
        val r = root ?: return
        val p = params ?: return
        val want = windowRestAlpha()
        val baseChanged = abs(windowBaseAlpha - want) > 0.001f
        val alphaChanged = abs(p.alpha - want) > 0.01f
        windowBaseAlpha = want
        if (alphaChanged) {
            p.alpha = want
            runCatching { relayout(r, p) }
        }
        // 拆出去的独立窗是各自的窗口，不跟主窗的 relayout，必须单独压；
        // 同时改 baseAlpha，否则下一次跟手/回弹会乘回 1 而跳亮
        if (!DockBus.bigCapsuleEntering) splitWins.forEach { runCatching { it.setBaseAlpha(want) } }
        if (alphaChanged || baseChanged) {
            IslandTapDiag.recordEvent(
                context, "ALPHA", "大胶囊", "MediaIslandView",
                "场景透明度 → ${"%.2f".format(want)}（横屏=${IslandLayout.isLandscape(context)} " +
                    "视频=${GameGuard.isVideoScene()}）"
            )
        }
    }

    internal val countdownHealer: MediaCountdownHealer by lazy {
        MediaCountdownHealer(object : MediaCountdownHealer.Host {
            override val context: Context get() = this@MediaIslandView.context
            override val docked: Boolean get() = this@MediaIslandView.docked
            override val messageShowing: Boolean get() = this@MediaIslandView.messageShowing
            override val hasRoot: Boolean get() = this@MediaIslandView.root != null
            override val musicVisible: Boolean get() = this@MediaIslandView.musicRowVisible()
            override val callShowing: Boolean get() = this@MediaIslandView.callShowing

            override fun countdownPaused(): Boolean = CapsuleCountdown.isPaused()
            override fun countdownPending(): Boolean = CapsuleCountdown.isPending()
            override fun scheduleAutoCollapse() = this@MediaIslandView.scheduleAutoCollapse()
        })
    }

    internal val periodicTicker: MediaPeriodicTicker by lazy {
        MediaPeriodicTicker(tickHandler) {
            updateProgress()
            syncSceneAlpha()
            syncRowToneIfNeeded()
            countdownHealer.maybeHeal()
        }
    }

    internal fun startTick() = periodicTicker.start()

    internal fun stopTick() = periodicTicker.stop()

    internal val progressController by lazy {
        MediaProgressController(object : MediaProgressController.Host {
            override val context: Context
                get() = this@MediaIslandView.context
            override val currentPkg: String
                get() = this@MediaIslandView.currentPkg

            override fun durationMs(): Long = effectiveDurationMs()
            override fun refreshControllerForSeek() = this@MediaIslandView.refreshControllerForSeek()
            override fun currentController(): MediaController? = controller
            override fun onSeekTouchDown() = capsuleTouchDown()
            override fun onSeekTouchUp() = capsuleTouchUp()
            override fun onPlaybackStateForProgress(state: Int) = updateButtonsState(state)
        })
    }

    /** 位置 = 会话上报的位置 + 之后又过了多久（在播时才累加）。 */
    internal fun updateProgress() {
        val bar = progressBar ?: return
        progressController.update(bar)
    }

    /** 进度条总时长：MediaSession 元数据优先，通知里的 progressMax 兜底（很多小说类播放器只给后者）。 */
    internal fun effectiveDurationMs(): Long {
        val metaDuration = runCatching {
            controller?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)
        }.getOrNull() ?: 0L
        val notificationMax = lastNotification?.extras
            ?.getLong(Notification.EXTRA_PROGRESS_MAX, 0L) ?: 0L
        durationMs = MediaPlayback.resolveDurationMs(metaDuration, notificationMax, durationMs)
        return durationMs
    }

    /** 拖进度前补绑一次控制器：有的播放器在切歌/后台恢复后会短暂把 token 断掉 */
    internal fun refreshControllerForSeek() {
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

    internal var isPlaying = false

    /** 按会话当前状态刷一次按钮（图标 + 置灰） */
    internal fun refreshButtons() {
        // 控制器短暂丢失时不要当成「没在播」把图标怼回 ▶：那会让在播的胶囊显示成暂停键
        val c = controller ?: activeControllerFor(currentPkg)?.also { controller = it } ?: return
        updateButtonsState(c.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    internal fun updateButtonsState(state: Int) {
        isPlaying = MediaButtonBinder.renderPlaybackState(
            row = buttonRow,
            state = state,
            actions = controller?.playbackState?.actions ?: 0L
        )
    }

    internal fun doTransport(kind: Int): Boolean {
        // 每次点击前如果控制器丢了（切歌词/会话重建时会出现），重新按包名找一次
        if (controller == null) controller = activeControllerFor(currentPkg)
        val playing = MediaPlayback.isPlaying(controller)
        val ok = MediaPlayback.performTransport(controller, kind, playing)
        if (ok) return true
        // 控制器也发不出去就走媒体键，最后才退回通知自带的 PendingIntent
        MediaPlayback.dispatchMediaKey(context, kind)
        return false
    }

    // ---------------------------------------------------------------- 控制按钮

    internal val mediaButtonHost = object : MediaButtonBinder.Host {
        override val isPlaying: Boolean
            get() = this@MediaIslandView.isPlaying
        override val currentPkg: String
            get() = this@MediaIslandView.currentPkg

        override fun dp(value: Int): Int = this@MediaIslandView.dp(value)
        override fun geometryShort(): String = musicWindowGeomShort()
        override fun buttonRectsText(): String = this@MediaIslandView.buttonRectsText()

        override fun playbackSnapshot(): MediaButtonBinder.PlaybackSnapshot =
            MediaButtonBinder.PlaybackSnapshot(
                state = controller?.playbackState?.state,
                actions = controller?.playbackState?.actions ?: 0L
            )

        override fun transport(kind: Int): Boolean = doTransport(kind)
        override fun onButtonTouchDown() = capsuleTouchDown()
        override fun onButtonTouchUp() = capsuleTouchUp()
        override fun scheduleAutoCollapse() = this@MediaIslandView.scheduleAutoCollapse()

        override fun scheduleButtonRefresh() {
            // 点完 150ms 再读一次真实状态，图标立刻跟着变，不等下一拍
            root?.postDelayed({ refreshButtons() }, 150L)
        }
    }

    internal fun buttonsFrom(notification: Notification?) {
        val row = buttonRow ?: return
        MediaButtonBinder.bind(row, context, notification, mediaButtonHost)
    }
}
