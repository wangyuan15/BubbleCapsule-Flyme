package com.example.dynamicislandxposed

import android.app.Dialog
import android.app.Notification
import android.app.PendingIntent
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
        private const val ENTER_BATCH_MS = 32L
        /** 超过这个时长还来接管就是"重播"：入场 320ms 再留一点余量 */
        private const val LATE_TAKEOVER_MS = 420L
        /** 逐行模糊区的半径上限：行只有 58dp 高，半径再大就只剩一团平均色 */
        private const val ROW_REGION_RADIUS_MAX_DP = 10f
        private const val DOCK_DP = 26
        /** 音乐岛和新消息大胶囊共用同一套外壳，避免两行看起来像两个年代的控件 */
        private const val CAPSULE_BG = "#F20A0A0C"
        private const val CAPSULE_STROKE = "#26FFFFFF"
        private const val CAPSULE_TITLE_SP = 15f
        private const val CAPSULE_SUB_SP = 11.5f
        // 新消息大胶囊行：字号比音乐行大一档（音乐行仍沿用上面两个常量）
        private const val MSG_TITLE_SP = 16f
        private const val MSG_SUB_SP = 12.5f
        // 手势门槛 / 淡出 / 阻尼统一走 CapsuleSwipe，不再在这里留别名
        /**
         * 窗口上下留白。dev-42 起置 0：Dialog 承载时模糊轮廓贴着窗表面走，
         * 留白会被一起糊进去，顶出一块比胶囊大一圈的磨砂盘。表面收成胶囊轮廓后，
         * 飞出/跟手位移可能被边缘裁一刀（已接受的观感）。
         */
        private const val SLACK_DP = 0
        /** 窗口比胶囊每边多出来的余量。dev-42 起置 0：同上，模糊只糊胶囊本体；
         *  两侧触摸命中由 IslandTouchRegion 按形状单独收，不靠窗尺寸留死区。 */
        private const val WIN_PAD_DP = 0

        /** 横屏视频场景里新消息胶囊的整窗不透明度：能看见内容，又不至于糊住画面 */
        private const val VIDEO_ALPHA = 0.30f
        /** 消息独立窗上滑收起后，主窗吞掉新手势的时长：窗在手指未离屏时被撤，
         *  系统会把余下的手势重新分发成主窗的 DOWN（会连带把音乐岛一起上滑带走） */
        private const val SPLIT_SWIPE_GUARD_MS = 600L
        private const val ART_DP = 32
        private const val BTN_DP = 26
        private const val MAX_CAPSULE_DP = 320
        /** 同一扇窗里两行之间的缝：1dp，让多行连成一条长胶囊，而不是各自分开的小胶囊 */

        /** 逐行区域模糊时行与行的缝：6dp，各自成一枚胶囊；连成一条时是 1dp */
        /** 区域重算节奏：窗刚建、行在动、动画收尾都靠它追 */
        private const val REGION_PUMP_MS = 400L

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
    private val mainExecutor = Executor { handler.post(it) }

    /** 跨窗模糊运行时开关监听；attach 时注册，detach 时反注册 */
    private var crossBlurListener: Consumer<Boolean>? = null

    /**
     * 本扇窗的模糊半径是否真的设上去了。
     *
     * 只看 `show()` **之后**那次：`show()` 之前 ViewRootImpl 还没建，Flyme 上
     * `setBackgroundBlurRadius` 必定抛 NPE，那是正常现象，不能算失败——上一版把它
     * 当成致命失败，导致诊断里同时出现"NPE"和"nativeBlur=true"，自相矛盾。
     */
    private var radiusOk = false

    private var root: FrameLayout? = null
    private var row: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    /** 这扇窗「正常」时的透明度（横屏视频 0.3，其余 1）；行划走后要照这个复位 */
    private var windowBaseAlpha = 1f
    private var dialog: Dialog? = null

    /**
     * 把容器挂到一扇 Dialog 窗上。
     *
     * dev-55 起材质回到**窗口级系统模糊**（dev-53 路线）：整扇窗只铺一层玻璃，
     * 系统按窗背景 Drawable 的 outline（圆角）裁模糊区域，行 View 不再各画一块。
     * Dialog 的 x / alpha / 让位控制继续沿用。
     */
    private fun attachWindow(content: View, p: WindowManager.LayoutParams): Boolean {
        // 建窗这一刻 root 还没赋值，量不出可见行：一律按「多行」保守处理 ——
        // 窗背景透明、不设半径。真只有一行时，syncWindowBlurForRows() 会再把真模糊开回来。
        // 上一版用 content.childCount 猜，容器外面还套了一层，恒等于 1，于是每回都当单行。
        GlassStyle.attachFail = ""
        // 两个半径解耦：
        //  · 圆角固定按行高一半（真胶囊），不跟滑杆走，滑杆调到 5dp 也不会变成方角；
        //  · 模糊强度才用滑杆值。
        val density = context.resources.displayMetrics.density
        val blurPx = GlassStyle.radiusDp(context) * density
        val cornerPx = dp(HEIGHT_DP) / 2f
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
    private fun registerCrossBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        unregisterCrossBlurListener()
        val listener = Consumer<Boolean> { enabled -> onCrossBlurChanged(enabled) }
        crossBlurListener = listener
        runCatching { wm.addCrossWindowBlurEnabledListener(mainExecutor, listener) }
    }

    private fun unregisterCrossBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        crossBlurListener?.let { runCatching { wm.removeCrossWindowBlurEnabledListener(it) } }
        crossBlurListener = null
    }

    /**
     * 运行时跨窗模糊被开 / 关（省电模式、视频隧道、ROM 动态关闭等）：
     * 在屏时就地在「系统真模糊」和「行快照兜底」之间切换，别等下次重建窗。
     */
    private fun onCrossBlurChanged(enabled: Boolean) {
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

    /** 诊断：承载方式 + 窗矩形 + 可见行的实际上下沿，用来核对模糊盘有没有贴住胶囊 */
    fun windowDiag(): String {
        val p = params ?: return "无窗口"
        val rows = visibleRowList()
        if (rows.isEmpty()) return "承载=${if (dialog != null) "Dialog" else "悬浮窗"} 窗=${p.width}×${p.height} 无行"
        val loc = IntArray(2)
        rows.first().getLocationOnScreen(loc)
        val top = loc[1]
        rows.last().getLocationOnScreen(loc)
        val bottom = loc[1] + rows.last().height
        return "承载=${if (dialog != null) "Dialog" else "悬浮窗"} 窗=(${p.x},${p.y}) ${p.width}×${p.height}" +
            " 行窗=${if (msgWin != null) "消息单独一扇" else "单窗"}" +
            " 行=$top..$bottom(${rows.size}行) 区域=${RowBlurRegions.lastResult} 失败={${GlassStyle.attachFail}}"
    }

    /**
     * dev-1027 §19.184：正常自绘态把逻辑 alpha 放到 decor/root 绘制层，
     * 提交给 WMS 的窗口表面 alpha 恒为 1，规避 Flyme 低 alpha overlay 不路由触摸。
     * 宿主镜像隐身路径保留原窗口参数，由 NOT_TOUCHABLE + 清空背景/模糊负责不可交互。
     */
    private fun applyDialogAttributes(w: android.view.Window, p: WindowManager.LayoutParams) {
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
    private fun applySceneBackgroundScale(w: android.view.Window? = dialog?.window) {
        if (w != null) IslandLayout.applyWindowBackgroundScale(w, context)
        arrayOf(musicBlock, messageRow, callRow, downloadRow, navRow).forEach { v ->
            if (v != null) IslandLayout.applyBackgroundScale(v, context)
        }
        root?.let { IslandLayout.applyBackgroundScale(it, context) }
    }

    /** 两种承载路径统一收口：Dialog 改 attributes，悬浮窗走 updateViewLayout */
    private fun relayout(view: View?, p: WindowManager.LayoutParams, followSplit: Boolean = true) {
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
        invalidateRowGlass()
    }

    /** 窗口级位移后强制各行重新采样一次背景（行自身的 translation 动画会自己 invalidate） */
    private fun invalidateRowGlass() {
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
    private fun splitAllNow(): Boolean =
        SPLIT_ALL && !mirrorMode

    private inner class SplitSlot(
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
    private fun leaveSplitRow(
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

    private fun splitWinOf(row: View?): CapsuleRowWindow? =
        splitSlots.firstOrNull { it.row != null && it.row === row }?.win

    private val splitSlots: List<SplitSlot> by lazy {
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

    private val messageSlot: SplitSlot get() = splitSlots.first { it.rowRef() === messageRow }
    private var msgWin: CapsuleRowWindow?
        get() = messageSlot.win
        set(value) { messageSlot.win = value }
    private val splitWins: List<CapsuleRowWindow> get() = splitSlots.mapNotNull { it.win }

    /** 本轮重排里第几扇新开的拆窗（决定它左入延迟几步） */
    private var splitEnterSeq = 0

    /**
     * 正在退场（已飞走 / 正在淡出）的行。布尔量（callShowing / downloadShowing）要到
     * 退场回调才置 false，那 230ms 里这行其实已经不在屏上了；如果它还被当成「主行」，
     * 消息就会被排到第二行，第一行留下一条空槽 —— 就是「上划音乐后空开一个位置」。
     */
    private val leavingRows = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<View, Boolean>()
    )

    /** 退场途中又来了新的收尾回调：排队，等这一行真的飞走再依次执行 */
    private val leavingAfters = HashMap<View, MutableList<() -> Unit>>()

    /** 这行的退场动画已经起跑（和「不再占槽」的 leavingRows 分开记） */
    private val exitInFlight = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<View, Boolean>()
    )

    /** 退场起跑时刻：用来识别「动画被打断、收尾回调永远不会来」的僵尸退场 */
    private val exitStartedAt = HashMap<View, Long>()

    /** 一次退场真正结束：摘行、跑本条回调，再把排队等它的回调依次跑掉 */
    private fun finishExit(row: View, then: () -> Unit) {
        exitInFlight.remove(row)
        exitStartedAt.remove(row)
        leavingRows.remove(row)
        then()
        leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
    }

    private fun isLeaving(row: View?): Boolean {
        row ?: return true
        if (leavingRows.contains(row)) return true
        if (extraOutAnimators.containsKey(row)) return true
        // 已经画不出来的行也不能占槽
        return row.visibility == View.GONE
    }

    /** 参与布局的行顺序（通话 → 音乐 → 下载 → 消息），排除正在退场的行 */
    private fun layoutRows(): List<View> = panelRows().filter { !isLeaving(it) }

    /**
     * 主窗里那一行。优先级：**通话 > 音乐 > 下载 / 消息**（下载与消息并列，按定义顺序）。
     * 只认「真的还在屏上」的行 —— 正在退场的一律跳过；其余行全部拆到自己的窗。
     */
    private fun mainRow(): View? {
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

    private fun markSplitGuard() {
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
    private var splitOrder: List<View> = emptyList()
    /** 上一次新建拆窗的时刻：用来判断「这批」是不是新的一批（别拿隔了十几秒的旧序号错开） */
    private var lastSplitAttachAt = 0L

    /**
     * 主窗此刻是不是已经站在落点上了。
     *
     * 收批（30~210ms）期间主窗还停在 x=-1080，而 `bigCapsuleEnterQueued` 只有在
     * `scheduleEnterStart` 被调到之后才为真 —— 最早到的那颗行（05:54 的音乐行，
     * 44.412）就赶在这之前建窗，判不出「整组还没入场」，于是一个人先飞完了。
     * 用几何真值兜底：主窗没在落点上，就说明这一波还没起跑。
     */
    private fun mainAtRestX(): Boolean {
        val p = params ?: return true
        val snap = lastSnapshot
        return kotlin.math.abs(p.x - layoutX(snap.xDp)) <= 2
    }

    private fun buildSplitOrder(occupant: View?): List<View> {
        val base = panelRows().filter { !isLeaving(it) }
        return if (occupant != null && base.contains(occupant)) {
            listOf(occupant) + base.filter { it !== occupant }
        } else base
    }

    /** 拆窗行在主窗下方的堆叠 y：主行占第 0 槽，其余行按面板顺序排在后面累计行高 + 行距。 */
    private fun splitYFor(row: View): Int {
        val p = params ?: return 0
        val ordered = splitOrder.ifEmpty { buildSplitOrder(mainRow()) }
        val index = ordered.indexOf(row).let {
            if (it >= 0) it else ordered.size
        }
        return p.y + index * dp(HEIGHT_DP + gapDp())
    }

    /** 把槽位行挂进它自己的窗（已经是独立窗就只调位置） */
    private fun attachSlot(slot: SplitSlot) {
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
    private fun detachSlot(slot: SplitSlot, returnToStack: Boolean) {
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
    private fun reconcileSplitSlots() {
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
    private fun arrangeSingleWindow() {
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
    private val regionPump = object : Runnable {
        override fun run() {
            pumpRowRegions()
            if (dialog != null) root?.postDelayed(this, REGION_PUMP_MS)
        }
    }

    private fun startRegionPump() {
        stopRegionPump()
        root?.postDelayed(regionPump, REGION_PUMP_MS)
    }

    private fun stopRegionPump() {
        root?.removeCallbacks(regionPump)
    }

    /** 区域下发失败过一次就退回整窗模糊，别让胶囊变成一块没磨砂的黑板 */
    private var regionFailed = false
    private var lastRegionSig = ""
    /** 逐行模糊区真的生效了：行各自画胶囊底、行距 6dp、窗口级模糊关掉 */
    @Volatile private var rowRegionsActive = false
    /**
     * 「分开外观」：逐行区域拿不到（Flyme 16 不给 App 进程 SC）时，仍然保留 6dp 行缝 +
     * 每行自己的圆角着色，视觉上仍是四枚胶囊 —— 代价是行缝那一条也在整窗模糊里。
     */
    /**
     * 这扇窗是不是「一窗多行」。`setBackgroundBlurRadius` 按整扇窗的矩形糊，
     * 一窗多行时行缝和圆角外全被填平 —— 屏上就是「一大块磨砂背景盘」。
     * 多行时窗背景必须全透明，材质逐行给。
     */
    @Volatile private var windowBlurMulti = true
    /** 窗级真模糊当前是否真的开着（多行恒为 false） */
    @Volatile private var windowBlurOn = false
    /** 窗上的半径/背景是否已按 windowBlurOn / windowBlurMulti 落实过一次 */
    @Volatile private var windowBlurApplied = false
    private var lastHeightLoggedDp = -1
    private var lastRecordLogSig = ""
    private var lastHeightLoggedRows = -1

    /** 把当前可见行各自糊成一枚胶囊；关掉开关就什么都不做（走整窗模糊那条路） */
    private fun pumpRowRegions() {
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
        // 几何没变就别重复下发：这是每帧泵，一次 show 里会跑几十次
        val sig = rows.joinToString("|") { "${it.top},${it.height}" } + "@${rows.size}"
        if (sig == lastRegionSig) return
        val result = RowBlurRegions.applyOn(root, rows, 1f, ROW_REGION_RADIUS_MAX_DP)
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
    private fun applyRowRegionMode(on: Boolean): String {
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

    private fun detachWindow(view: View) {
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
    private var reflowAnimator: android.animation.ValueAnimator? = null
    /** 手指还在屏幕上：这时不动 y，等松手再让位，否则会跟拖拽打架 */
    private var gestureActive = false
    private var pendingReflow = false
    private val liveReserveHook: () -> Unit = { reflowForLiveReserve() }
    /** 转屏：横屏 0 与竖屏设置值是两套口径，窗口不会自己重算，必须手动落一次 */
    private val configHook: () -> Unit = { reflowForConfig() }

    /**
     * 位置页「直接调真实胶囊」模式：这扇窗里现在装的是调整用的示例消息。
     * 退出页面要把这条示例收掉；期间来了真消息就换成真消息，退出时不再去动它。
     */
    private var adjustSample = false
    private var adjustInjecting = false
    private val ADJUST_HOLD_MS = 60 * 60 * 1000L

    init {
        LiveReserve.observe(liveReserveHook)
        // 小面板落位要实时底边：窗口只在改高时刷新 bigPanelBottomPx，
        // 被让位/下滑/拆窗那一帧是旧值，面板就会压上大胶囊。
        // 实测底边走弱引用注册表：旧实例销毁后自动退出，不再把旧窗/隐身窗的底边串进 max。
        DockBus.registerLiveBig(this)
    }
    private var background: GradientDrawable? = null
    private var artView: ImageView? = null
    private var titleScroll: ScrollingText? = null
    private var subScroll: ScrollingText? = null
    private var buttonRow: LinearLayout? = null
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

    /**
     * 拆窗行被上滑/横滑收掉的时刻。窗在手指还没离屏时被撤掉，系统会把余下的手势
     * 重新分发给下面的主窗（一个新的 DOWN），表现就是「上滑拆窗胶囊，主胶囊也被一起带走」。
     * 这段时间内主窗收到的新手势一律吞掉。
     */
    @Volatile private var splitSwipeGuardAt = 0L
    private var swallowGesture = false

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
        val paused: Boolean,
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

    // ---- P1 宿主镜像：真实行的文案/动作留在 App 侧，供 HostBigMirror 组快照 ----
    private var callPkg: String = ""
    private var callCallerText: String = ""
    private var callStatusText: String = "通话"
    private var callAnswered = false
    private var callCanAnswer = false
    private var callCanEnd = false
    private var callAnswerAction: (() -> Unit)? = null
    private var callStartedUptime = 0L
    private var lastMsg: IslandMessage? = null
    private var lastMsgCount = 0
    @Volatile private var mirrorMode = false
    /** 这一局已经交给宿主（快照在发），但还没拿到首帧回执——此时 App 仍可见 */
    @Volatile private var mirrorArmed = false
    private var mirrorArmedAt = 0L
    /** 「模型未就绪，暂不隐身」诊断限频（避免每拍刷新都记一条） */
    private var mirrorWaitLogAt = 0L
    /** 这一局整窗入场真正起跑的时刻：交给宿主时要把这段已跑的时间带过去 */
    private var enterStartedAt = 0L
    /** 这一局建窗的时刻：没有入场动画时用它算「观众已经看了多久」 */
    private var sessionStartedAt = 0L
    /**
     * 这次收起是手势划走的时刻。
     * 用户口径 12-07：手势一律「淡出」，不接右出。App 自绘时手势本身已经把窗淡到 0；
     * 注入模式下窗是宿主的，所以这个时刻要随快照带过去，让宿主走原地淡出而不是右出。
     */
    private var gestureCloseAt = 0L
    private var mirrorArtCache: android.graphics.Bitmap? = null
    private var mirrorArtKey = 0
    private var downloadSuppressLogPct = -100
    private var downloadSuppressLogAt = 0L
    private var mirrorGateLogAt = 0L
    private var callKey: String? = null
    private var downloadKey: String? = null
    private var callStartedAt = 0L
    /** 通话中的音频路由：true = 扬声器，false = 听筒 */
    private var callSpeakerOn = false
    /** 通话通知自带的「免提」动作：有它就直接点，最可靠 */
    private var callSpeakerAction: (() -> Unit)? = null
    /**
     * 通话行是否被「显式结束」（挂断 / 通知被撤 / 用户手动收起）。
     * 只有为 true 时 hide() 才允许把通话一起带走 —— 其余一切自动收起路径
     * （计时到点、宿主兜底、整组中继）都在通话在屏时被挡回去。
     */
    private var callEndRequested = false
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
    /** 窗高正在走曲线：期间不要重排槽位，否则每帧都按中间高度重算一次 y */
    private var heightAnimating = false
    /** 曲线期间被推迟的重排，动画结束补一次 */
    private var relayoutPendingWhileAnimating = false
    /** 计时自愈的节流：最后检查时刻 */
    private var lastCountdownCheckAt = 0L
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

    /**
     * 给整组计时兜底（CapsuleCountdown.closeVisible）用的公开闸门：
     * 通话这类常驻行还在时，到点只能收各自的行，绝不能整块撤窗把通话一起收掉。
     */
    fun holdsAutoCollapse(): Boolean = blocksAutoCollapse()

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
    private var pendingEnterStart: ((Long) -> Unit)? = null
    private var pendingEnterBatch: Long = -1L
    private var pendingEnterView: View? = null
    /**
     * 整窗入场还在收批时建出来的拆窗入场动作：全部攒着，等主窗真起跑那一刻统一放行，
     * 各扇按自己的 0/80/160 从同一个时间基准起步。
     */
    private val pendingSplitEnters = ArrayList<Triple<CapsuleRowWindow, View, Int>>()
    /** 同一拍退场的错开基准：一次「拍」= 48ms 内先后到点的行 */
    private var exitWaveAt = 0L
    private var exitWaveCount = 0
    /** 消息行新增时的左入动画：换一条消息要能被打断 */
    private var messageRowAnimator: android.animation.ValueAnimator? = null
    /** 音乐行新增（窗口里原本只有消息）时的左入动画 */
    private var musicRowAnimator: android.animation.ValueAnimator? = null
    private var exitAnimator: android.animation.ValueAnimator? = null

    /** 整窗右出用的独立 animator：别和行自己的 exitAnimator 抢同一个字段 */
    private var windowExitAnimator: android.animation.ValueAnimator? = null

    /** 右出没回调时的兜底摘窗 */
    private var exitFallback: Runnable? = null

    /**
     * 退场代数：每一局新展开（ensureWindow）都 +1。
     * 上一局的右出动画/兜底回调醒来时若代数已变，说明窗口已被新一局接管，
     * 绝不能再调用全局的 safeTeardown() 把新窗连根摘掉。
     */
    private var exitSeq = 0

    /** 进 hide() 之前退场动画已经演完（逐行右出 / 上滑上浮淡出）：hide 只负责摘窗，别再飞一次 */
    private var exitAnimatedBeforeHide = false

    /** 正在右出：窗还在画，但对外一律按"已经不在"回答 */
    @Volatile
    private var exiting = false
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
    /** 划走后必须真的看到一次暂停，才承认后面的 playing 是用户重新播放 */
    private var pausedAwaySawPaused = false
    private var pausedAwayPkg = ""

    /**
     * 用户手动把音乐行滑走、但消息行还在：只压住音乐行，
     * 不能让轮询/歌词刷新又把音乐岛建回来（「上划后自动弹出」就是这个洞）。
     * 只有点花、换播放器/新会话或 dismissAll 才清掉。
     */
    private var musicRowHiddenByUser = false
    // 整组 5s 到点收掉音乐行后，必须把「行已不在」记成状态：
    // 播放器的歌词/进度刷新仍会走 show/showFromSession，不能因为 musicBlock 还是 GONE
    // 就又把它设回 VISIBLE（18:49:07.469 收了，18:49:08.896 又 GLASS/ENTRY 长回来）。
    // 只有换会话、换歌、用户点开（force）或暂停→播放才解除。
    private var musicRowTimedOut = false
    /** 整组到点把音乐行收掉的时刻：到点后的一小段窗口里不许任何刷新把它重建回来 */
    private var musicTimedOutAt = 0L
    /**
     * 到点收行后的重建冷却。
     *
     * 08:14:02 的日志：01.809 整组到点收掉音乐行，02.254 高度又回到 122dp（2 行），
     * 封面来源=session —— 250ms 后同一首歌又长回来了。根因是收行时把 controller 摘了，
     * lastPlayingSeen 落回 false，下一条播放器刷新就把「还在播」判成「暂停→播放」，
     * 于是 justStartedPlaying 把 musicRowTimedOut 清掉，直接重建。
     * 这点时间窗里不可能是用户真的点了播放，一律按状态抖动处理：只认超过 1.5 秒的跃迁。
     */
    private val musicReviveHoldMs = 1500L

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

    /** 上一次「抬到卡片下沿」记录的原始 y，防每帧刷屏 */
    private var lastClampY = Int.MIN_VALUE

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
        // dev-1024：横屏下所有首个胶囊（含纯音乐）都从状态栏/音乐带下方 12dp 开始，
        // 不再贴 y=0（否则音乐盘整块落在状态栏和花窗热区里，点击收不到）。
        // 注意 capsuleYDp 返回 dp，这里必须乘 density 才是窗口 px；旧代码漏乘，34dp 被当成 34px。
        val reserve = LiveReserve.px(context)
        if (IslandLayout.isLandscape(context)) {
            val base = dp(IslandLayout.capsuleYDp(context, yDp))
            return if (reserve > 0) base + reserve + dp(8) else base
        }
        // 只有音乐行、没有消息行时，这枚盘就是「花」的那一枚（只是宽成 3.2×）。
        // 它的上沿必须和花对齐 —— 以前这里用「胶囊」页的 yDp（默认 8dp）+ 实况让位，
        // 花用的是「胶囊盒」口径（状态栏带中心 + 垂直偏移），同一枚盘换承载就上下跳 15dp：
        // 有消息时由花画（贴状态栏带），放歌时由音乐岛画（掉到带子下面）。
        if (musicRowVisible() && !messageShowing && panelRows().isEmpty()) {
            val snap = lastSnapshot ?: IslandPrefs.load(context)
            // 上沿跟花对齐（同一枚盘换承载不跳），但**让位仍归胶囊**：
            // 状态栏那条实况胶囊会把这枚盘压住，这里自己往下让，不去动花。
            return FlowerSlot.pillTop(context, snap) + reserve
        }
        val base = layoutY(yDp)
        // 让位时必须补上状态栏上浮余量，否则永远差一截贴不齐：
        // 无障碍给的 extra 是从基线（84px）算到卡片底边的距离，
        // 而胶囊的落位基准是 base - slack（84 - 22 = 62）。
        // 12-11 10:26 实测：卡片底 299、extra 215，直接让 215 之后胶囊顶只到 278，
        // 还是压在卡片下面 21px（窗口表里那扇 [0,278][1080,514] 就是它）。
        // 让位时改成 base + px + 8dp：84 + 215 + 22 = 321，刚好落在卡片底边下 22px。
        return if (reserve > 0) {
            base + reserve + dp(8)
        } else {
            base - slackPx()
        }
    }

    fun show(
        notification: Notification,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean {
        HostBigMirror.arrive()
        // 透镜档要拿背景快照才能折射；磨砂关着时以前这里不抓，结果行底板只有一层色，
        // 看着就是「小胶囊没变」。dev-725 起透镜开也补拍，并保持实时补帧。
        if (GlassStyle.lensOn(context)) {
            runCatching { GlassSnapshot.ensureFresh(context) }
            runCatching { GlassSnapshot.startLive(context) }
        }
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
            pausedAwaySawPaused = false
            pausedAwayPkg = ""
            collapsed = false
            manuallyCollapsed = false
            suppressed = false
            musicRowHiddenByUser = false
            musicRowTimedOut = false
            dismissedPkg = null
            // 注意：force 只表示「允许显示」，不代表用户手动点开。
            // 之前这里把它当成用户展开，换歌自动弹出的那一次会把 userExpanded 置真，
            // 之后 scheduleAutoCollapse() 一路 return，胶囊就再也不回缩了。
        }

        // 左右滑「暂停 + 关岛」之后，暂停状态的刷新通知不能再把岛拉回来。
        // 关键：不能只看 sessionStatePlaying()——pause() 是异步的，刚划走时状态可能还是 playing，
        // 以前这里就把它当成「用户重新播放」，2 秒后音乐岛又自己弹回来（20:52:19.137）。
        if (pausedAway && pausedAwayPkg.isNotEmpty() && pausedAwayPkg != pkg) {
            pausedAway = false
            pausedAwaySawPaused = false
        }
        if (pausedAway && !force) {
            if (!sessionStatePlaying()) {
                pausedAwaySawPaused = true
                lastPlayingSeen = false
                IslandNotificationListener.record("$pkg 已划走暂停，忽略暂停态刷新")
                return false
            }
            if (!pausedAwaySawPaused) {
                IslandNotificationListener.record("$pkg 横滑 pause 尚未落地，忽略同一轮播放刷新")
                return false
            }
            pausedAway = false
            pausedAwaySawPaused = false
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
            musicRowTimedOut = false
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
        if (tk != null) lastTrackKey = tk
        if (title.isNotBlank()) lastTitle = title

        // 整组超时把音乐行收掉后，同一首歌的歌词/进度刷新不能再把它重建出来。
        // 换歌、换会话、用户点开才解除；暂停→播放属于一次真实的新播放，也放行。
        if (musicRowTimedOut && !force) {
            // 连换章/换歌词（trackKey 变）也不能把行重建：只有真正的新会话、
            // 用户点开、或暂停→播放才算新的一次播放。
            // 但「到点后 1.5 秒内的暂停→播放」不算：那是收行时摘 controller 造成的状态抖动。
            val age = SystemClock.uptimeMillis() - musicTimedOutAt
            if (justStartedPlaying && age >= musicReviveHoldMs) {
                musicRowTimedOut = false
            } else {
                IslandTapDiag.recordEvent(
                    context, "SKIP", "音乐行", "MediaIslandView",
                    "整组已超时收行，忽略刷新重建 pkg=$pkg 距到点=${age}ms 抖动=${justStartedPlaying}"
                )
                return root != null
            }
        }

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
        // 先把回缩计时注册好，再走渲染：自定义通知（番茄畅听等）render 里任何一步抛异常时，
        // 窗口已经建出来了，不能因此留下「有窗、没计时、永不收起」的半截状态。
        if (!wasShowing || !musicWasShowing || force) {
            IslandTapDiag.recordEvent(
                context, "SHOW", "大胶囊面板", "MediaIslandView",
                "音乐行 高=${DockBus.bigPanelHeightDp}dp force=$force 消息=${messageShowing}"
            )
            scheduleAutoCollapse()
        }
        runCatching { render(notification, pkg) }.onFailure {
            IslandTapDiag.recordEvent(
                context, "RENDER", "大胶囊面板", "MediaIslandView",
                "通知渲染异常：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
            )
        }
        // dev-940：自定义通知（如番茄畅听）extras 可能整包为空，render 里只剩会话兜底；
        // 若会话这一拍也还没就绪，至少把应用名/包名和三个控制键补齐，绝不能留一条无字空胶囊。
        if (titleScroll?.currentText().isNullOrBlank() || (buttonRow?.childCount ?: 0) == 0) {
            runCatching { fillMusicContentIfPossible() }.onFailure {
                IslandTapDiag.recordEvent(
                    context, "RENDER", "大胶囊面板", "MediaIslandView",
                    "兜底填充异常：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
                )
            }
        }
        // 窗口本来就在、音乐行是这次才出现的：按「新增」口径从左侧切入
        if (wasShowing && !musicWasShowing) animateMusicRowIn()
        // 歌词/进度每 1.2s 走一次 show()，这里必须补一 tick，宿主的行才会跟着换字
        mirrorTick()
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
        HostBigMirror.arrive()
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
        if (pausedAway && pausedAwayPkg.isNotEmpty() && pausedAwayPkg != pkg) {
            pausedAway = false
            pausedAwaySawPaused = false
        }
        if (pausedAway && !force) {
            val playing = runCatching {
                controller.playbackState?.state == PlaybackState.STATE_PLAYING ||
                    controller.playbackState?.state == PlaybackState.STATE_BUFFERING ||
                    controller.playbackState?.state == PlaybackState.STATE_CONNECTING
            }.getOrDefault(false)
            if (!playing) {
                pausedAwaySawPaused = true
                lastPlayingSeen = false
                return false
            }
            if (!pausedAwaySawPaused) return false
            pausedAway = false
            pausedAwaySawPaused = false
        }
        if (force) {
            pausedAway = false
            pausedAwaySawPaused = false
            pausedAwayPkg = ""
            collapsed = false
            manuallyCollapsed = false
            suppressed = false
            musicRowHiddenByUser = false
            musicRowTimedOut = false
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
            musicRowTimedOut = false
            userExpanded = false
            dismissedPkg = null
            seekTargetMs = -1L
        }
        if (musicRowHiddenByUser && !force) return root != null
        if (suppressed) return false
        currentPkg = pkg

        val tk = trackKeyOf(controller)
        if (tk != null) lastTrackKey = tk

        // 与 show() 同口径：整组超时收掉音乐行后，同一首歌的会话状态刷新不能把行长回来。
        if (musicRowTimedOut && !force) {
            // 同 show()：换章/换歌词不算新播放，只有新会话、点开或暂停→播放才解除；
            // 到点后 1.5 秒内的「暂停→播放」按状态抖动处理，不解除。
            val age = SystemClock.uptimeMillis() - musicTimedOutAt
            if (justStartedPlaying && age >= musicReviveHoldMs) {
                musicRowTimedOut = false
            } else {
                IslandTapDiag.recordEvent(
                    context, "SKIP", "音乐行", "MediaIslandView",
                    "整组已超时收行，忽略会话刷新重建 pkg=$pkg 距到点=${age}ms 抖动=${justStartedPlaying}"
                )
                return root != null
            }
        }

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
            runCatching {
                bindControllerDirect(controller)
                renderFromSession(controller, pkg)
            }.onFailure {
                IslandTapDiag.recordEvent(
                    context, "RENDER", "大胶囊面板", "MediaIslandView",
                    "会话渲染异常（花态）：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
                )
            }
            return true
        }
        // 从 MediaSession 拉起时以前没有 syncWindowHeight / onMediaLayoutChanged：
        // DockBus.bigPanelHeightDp 可能还是 0，小面板就会贴在音乐岛同一行。
        syncWindowHeight()
        DockBus.mediaExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        // 同 show()：先注册整组回缩计时，渲染异常也不能让音乐岛变成永不收起的半截窗
        if (!wasShowing || force) scheduleAutoCollapse()
        runCatching {
            bindControllerDirect(controller)
            renderFromSession(controller, pkg)
        }.onFailure {
            IslandTapDiag.recordEvent(
                context, "RENDER", "大胶囊面板", "MediaIslandView",
                "会话渲染异常：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
            )
        }
        if (wasShowing && !musicWasShowing) animateMusicRowIn()
        mirrorTick()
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
                bitmapFromExtras(notification.extras, Notification.EXTRA_LARGE_ICON) != null ||
                bitmapFromExtras(notification.extras, Notification.EXTRA_PICTURE) != null
            val shownByNotification = runCatching { show(notification, pkg, snapshot, force) }
                .onFailure {
                    IslandTapDiag.recordEvent(
                        context, "SHOW", "大胶囊面板", "MediaIslandView",
                        "通知路径展开异常，回退会话：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)} pkg=$pkg"
                    )
                }.getOrDefault(false)
            if (shownByNotification) {
                // 无论通知里有没有内容，都用会话再补一遍标题/歌手/封面，缺什么补什么
                runCatching {
                    bindControllerDirect(controller)
                    renderFromSession(controller, pkg)
                }.onFailure {
                    IslandTapDiag.recordEvent(
                        context, "RENDER", "大胶囊面板", "MediaIslandView",
                        "会话补渲染异常：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
                    )
                }
                if (!hasInfo) scheduleAutoCollapse()
                return true
            }
        }
        if (showFromSession(controller, pkg, snapshot, force)) {
            runCatching {
                bindControllerDirect(controller)
                renderFromSession(controller, pkg)
            }.onFailure {
                IslandTapDiag.recordEvent(
                    context, "RENDER", "大胶囊面板", "MediaIslandView",
                    "会话渲染异常（无通知）：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
                )
            }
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
            IslandTapDiag.recordEvent(
                context, "RENDER", "大胶囊面板", "MediaIslandView",
                "会话刷新异常：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
            )
        }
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
    private fun applyArt(
        bitmap: android.graphics.Bitmap?,
        pkg: String,
        allowIcon: Boolean,
        source: String = "session"
    ) {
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
            IslandTapDiag.recordEvent(
                context, "ART", "大胶囊面板", "MediaIslandView",
                "封面来源=$source 尺寸=${bitmap.width}x${bitmap.height} pkg=$pkg"
            )
            // 封面换了：宿主进程那朵花也得跟着换一份缩略图过去
            runCatching {
                IslandBridge.updateConfig(context, IslandPrefs.load(context))
            }
        } else if (allowIcon) {
            runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()?.let {
                target.setImageDrawable(it)
                target.visibility = View.VISIBLE
                artKey = key
                IslandTapDiag.recordEvent(
                    context, "ART", "大胶囊面板", "MediaIslandView",
                    "封面来源=icon（会话/通知/缓存都空） pkg=$pkg"
                )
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

    private fun artFrom(meta: MediaMetadata?): android.graphics.Bitmap? = runCatching {
        NowArt.metaBitmap(context, meta, MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: NowArt.metaBitmap(context, meta, MediaMetadata.METADATA_KEY_ART)
            ?: decodeArtUri(meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI))
            ?: decodeArtUri(meta?.getString(MediaMetadata.METADATA_KEY_ART_URI))
    }.getOrNull()

    /**
     * dev-950：EXTRA_LARGE_ICON 在 Android 16 上可能是 Icon（番茄畅听等），不能按 Bitmap
     * 直接取——Kotlin 泛型 getParcelable<Bitmap> 会在取值处生成 check-cast 直接抛
     * ClassCastException 把 App 进程带走。用无类型的 extras.get 再安全判定，Icon 转 Bitmap。
     */
    private fun bitmapFromExtras(extras: android.os.Bundle?, key: String): android.graphics.Bitmap? {
        if (extras == null) return null
        val raw = runCatching { extras.get(key) }.getOrNull() ?: return null
        return when (raw) {
            is android.graphics.Bitmap -> raw
            is android.graphics.drawable.Icon -> iconToBitmap(raw)
            else -> null
        }
    }

    private fun iconToBitmap(icon: android.graphics.drawable.Icon): android.graphics.Bitmap? = runCatching {
        val d = icon.loadDrawable(context) ?: return@runCatching null
        val iw = d.intrinsicWidth.takeIf { it > 0 } ?: 192
        val ih = d.intrinsicHeight.takeIf { it > 0 } ?: 192
        val scale = minOf(1f, 512f / maxOf(iw, ih).coerceAtLeast(1))
        val w = maxOf(1, (iw * scale).toInt())
        val h = maxOf(1, (ih * scale).toInt())
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(canvas)
        bmp
    }.getOrNull()

    private fun sessionArt(): android.graphics.Bitmap? = artFrom(controller?.metadata)

    /**
     * 音乐行「不许空着」：番茄畅听这类通知 extras 常年为空，会话 metadata 在切歌瞬间也可能空，
     * 两路都空时行里就只剩一块黑壳（用户说的「音乐岛没有显示内容」）。
     * 这里兜一手：标题空就写应用名，副标题空就写包名，封面空就退回应用图标。
     */
    private fun ensureRowHasContent(pkg: String, title: String, sub: String) {
        if (titleScroll?.currentText().isNullOrBlank() && title.isBlank()) {
            val label = runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull().orEmpty().ifBlank { pkg }
            titleScroll?.setContent(label)
        }
        if (subScroll?.currentText().isNullOrBlank() && sub.isBlank()) {
            subScroll?.setContent(pkg)
        }
        if (artView?.drawable == null) {
            runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()?.let {
                artView?.setImageDrawable(it)
            }
        }
        if (buttonRow?.childCount == 0) {
            runCatching { buttonsFrom(lastNotification) }
                .onFailure { android.util.Log.d("DynamicIsland", "fallback buttons failed: ${it.message}") }
        }
    }

    /** 诊断：音乐行到底有没有内容 / 窗口落在哪 */
    fun contentDiag(): String {
        val t = titleScroll?.currentText().orEmpty()
        val sb = subScroll?.currentText().orEmpty()
        val p = params
        return "音乐行=${if (musicRowVisible()) "在" else "无"}" +
            " ｜字=${t.length}/${sb.length}" +
            " ｜封面=${if (artView?.drawable != null) "有" else "无"}" +
            " ｜键=${buttonRow?.childCount ?: 0}" +
            " ｜窗=${p?.width ?: 0}x${p?.height ?: 0}@${p?.x ?: 0},${p?.y ?: 0}" +
            " a=${p?.alpha ?: -1f}" +
            " ｜视频=${if (GameGuard.isVideoScene()) "是" else "否"}"
    }

    /** 诊断：两扇大胶囊窗各自挂了哪一层背景，核对有没有行快照玻璃残留在某一扇上 */
    fun materialDiag(): String {
        fun bgName(v: View?): String {
            val b = v?.background ?: return "null"
            val cls = b.javaClass.simpleName
            val tag = (b as? GlassPillDrawable)?.let { if (it.blurBacked) "live" else "snap" } ?: ""
            return if (tag.isEmpty()) cls else "$cls/$tag"
        }
        val mainBg = dialog?.window?.decorView?.background?.javaClass?.simpleName ?: "无"
        return "主窗背景=$mainBg ｜音乐行=${bgName(musicBlock)} 消息行=${bgName(messageRow)}" +
            " ｜nativeBlur=${GlassStyle.nativeBlur} crossBlur=${GlassStyle.crossBlurEnabled} 半径=${GlassStyle.radiusDp(context)}dp" +
            " ｜${msgWin?.diag().orEmpty()}"
    }

    /**
     * dev-1022：横屏落位/触摸现场。核对「守护判定横屏，但落位判定没认出横屏」
     * 以及消息拆窗当前 y/flags/最近一次触摸是否到达窗口。
     */
    fun landscapeDiag(): String {
        val p = params ?: return "无大胶囊窗"
        val dm = context.resources.displayMetrics
        val cfg = context.resources.configuration
        val rot = runCatching {
            (context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
        }.getOrNull()
        val dir = if (cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "横" else "竖"
        val split = runCatching { messageSlot.win?.diag() }.getOrNull() ?: "消息窗=无"
        val music = runCatching { splitWinOf(musicBlock)?.diag() ?: "音乐窗=主窗" }.getOrNull()
        return "落位横屏=${if (IslandLayout.isLandscape(context)) "是" else "否"}" +
            " 守护横屏=${if (GameGuard.isLandscape(context)) "是" else "否"}" +
            " 旋转=$rot 配置=$dir 资源=${dm.widthPixels}x${dm.heightPixels}" +
            " 主窗=(${p.x},${p.y}) ${p.width}x${p.height} a=${"%.2f".format(p.alpha)} d=${"%.2f".format(runCatching { dialog?.window?.decorView?.alpha ?: 1f }.getOrDefault(1f))} flags=0x${Integer.toHexString(p.flags)}" +
            " ｜$music ｜$split ｜按钮=${buttonRectsText()}" +
            " ｜最近触摸=${IslandTapDiag.lastTouchText()}"
    }

    /** dev-1023：窗还在时把横屏几何落到独立槽，收起/重启后仍能导出最后一帧。 */
    fun persistLandscapeScene(reason: String) {
        if (params == null) return
        runCatching {
            IslandTapDiag.noteScene(
                context,
                "$reason ${landscapeDiag()} ｜花窗=${DockBus.liveGeometry()}"
            )
        }
    }

    private fun buttonRectsText(): String {
        val row = buttonRow ?: return "无按钮行"
        if (row.childCount == 0) return "无按钮"
        return (0 until row.childCount).joinToString(";") { i ->
            val c = row.getChildAt(i)
            val loc = IntArray(2)
            runCatching { c.getLocationOnScreen(loc) }
            val name = when ((c as? MediaIconButton)?.kind) {
                MediaIconButton.PREV -> "上一首"
                MediaIconButton.NEXT -> "下一首"
                else -> "播放/暂停"
            }
            "$name=[${loc[0]},${loc[1]},${loc[0] + c.width},${loc[1] + c.height}]"
        }
    }

    private fun render(notification: Notification, pkg: String) {
        // dev-940：番茄畅听等自定义通知的 extras 可能为 null；不能直接 return，
        // 否则窗口已建、音乐行可见，却永远不补标题/封面/按钮，只剩一条带占位圆和进度线的空胶囊。
        val extras = notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val artist = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val lyric = extractLyric(notification)
        contentIntent = notification.contentIntent

        val notifArt = bitmapFromExtras(extras, Notification.EXTRA_LARGE_ICON)
            ?: bitmapFromExtras(extras, Notification.EXTRA_PICTURE)
        // 通知里的 largeIcon 常常就是应用图标，会话里的才是真正的专辑封面 → 会话优先
        // 三路兜底：会话封面 → 通知 largeIcon → 进程内缓存的 NowArt（宿主里那份也一样）
        val sessArt = sessionArt()
        val artSource = when {
            sessArt != null -> "session"
            notifArt != null -> "notif"
            NowArt.bitmap != null -> "nowart"
            else -> "icon"
        }
        applyArt(sessArt ?: notifArt ?: NowArt.bitmap, pkg, allowIcon = true, source = artSource)

        // 控制器的 token 没变就不要重绑：一重绑状态会短暂回到 NONE，按钮图标就会跟着来回跳
        // 先绑控制器再读 metaTitle：通知 extras 为空时，标题/歌手只能从会话元数据补。
        if (controller?.packageName != pkg || controller == null) {
            runCatching { bindController(notification, pkg) }
                .onFailure { android.util.Log.d("DynamicIsland", "bindController failed: ${it.message}") }
        }

        val metaTitle = runCatching {
            controller?.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        }.getOrDefault("")
        val metaArtist = runCatching {
            controller?.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: controller?.metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)
        }.getOrNull().orEmpty()
        if (title.isNotBlank()) titleScroll?.setContent(title)
        else if (metaTitle.isNotBlank()) titleScroll?.setContent(metaTitle)
        val subText = lyric.ifBlank { artist }.ifBlank { metaArtist }
        if (subText.isNotBlank()) subScroll?.setContent(subText)
        ensureRowHasContent(pkg, title.ifBlank { metaTitle }, subText)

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
        if (manual) gestureCloseAt = SystemClock.uptimeMillis()
        // 幂等：拆窗上滑是「先播完淡出再回调收行」，期间可能被别处再叫一次；
        // 已在退场队列里也不能再起第二条 230ms 右出（18:21:54.535 / .838 的重复音乐 EXIT）。
        if (!musicRowVisible() || isLeaving(musicBlock)) return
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
        DockBus.musicLive = !pausedAway && sessionStatePlaying()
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
            hide(keepMessage = false)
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
            hide(keepMessage = false)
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
        callback?.let { cb -> runCatching { controller?.unregisterCallback(cb) } }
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
    private var windowAlphaAnimator: android.animation.ValueAnimator? = null

    /**
     * 新一局展开接管上一局尚未结束的退场：
     * 取消整窗右出动画与兜底、清 exiting、还原容器 alpha（并作废旧的退场回调）。
     * 不然新窗复用旧 root 时，旧动画的 onEnd 会在 230ms 后把新窗直接 teardown，
     * 表现为「点花后音乐胶囊不可见、但空位/透明窗还能点到」，随后整窗消失。
     */
    private fun cancelPendingExit(): Boolean {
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
        // 已经在右出的 230ms 里：状态早清完了，别再来一遍（否则会重复起一段退出动画）
        // 但如果窗已经不在了（被别的路径摘掉、进程里状态残留），这个标记必须当场作废，
        // 否则后面每一条 hide() 都会被挡掉 —— 表现就是"点花不弹、也收不掉"。
        if (exiting) {
            if (root == null) exiting = false else return
        }
        // 通话胶囊不自动收：只要通话还在屏上、又不是「显式结束」这条路来的，
        // 任何自动收起（计时到点 / 宿主兜底 / 整组中继 / 上游 hide）都在这里挡掉。
        if (callShowing && !callEndRequested) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "大胶囊面板", "MediaIslandView",
                "通话常驻，忽略本次自动收起 keepMessage=$keepMessage " +
                    "消息=$messageShowing 音乐=${musicRowVisible()}"
            )
            return
        }
        IslandTapDiag.recordEvent(
            context, "HIDE", "大胶囊面板", "MediaIslandView",
            "原因=hide keepMessage=$keepMessage 消息=$messageShowing 音乐=${musicRowVisible()}"
        )
        // 手势划走后的这一次收起：整窗原地淡出，不做 230ms 右出（用户口径 12-07）
        val gestureExit = gestureCloseAt > 0L &&
            SystemClock.uptimeMillis() - gestureCloseAt <= 700L
        // 手势收起不收小胶囊（口径 12-09：上划只收本行，小胶囊不联动）。
        // 记在局部，teardown 里要用；不能只判 gestureExit，因为它下面会被清零。
        val closeFromGesture = gestureExit
        // 这次退场的起点：退场是 230ms 动画，期间用户点了花会把小面板开出来，
        // 那一块不能被这一次「大面板收起」顺手带走（电话刚挂断时最容易撞上）
        val hideStartedAt = SystemClock.uptimeMillis()
        if (gestureExit) {
            gestureCloseAt = 0L
            IslandTapDiag.recordEvent(
                context, "HIDE", "大胶囊", "MediaIslandView",
                "手势收起→原地淡出（不右出）"
            )
        }
        // 音乐停了但消息还在：保留大胶囊面板，只撤音乐行
        if (messageShowing && keepMessage) {
            hideMusicOnly()
            return
        }
        // keepMessage 且还有消息时只是收音乐行，不算整块关闭；其余都是整块关闭
        if (!(messageShowing && keepMessage)) {
            closing = true
            // 明确收窗：宿主那扇窗立刻开始右出，不要等镜像那 220ms 空窗观察期
            //（07:23:05.891 点开播放器后宿主还多停了近 200ms，花和大胶囊同屏了一下）
            if (mirrorMode) HostBigMirror.hideNow(context, fade = gestureExit)
        }
        DockBus.holdPanelYield = false
        DockBus.bigCapsuleEntering = false
        EntryQueue.stop()
        DockBus.deferEnter = false
        clearPendingEnter()
        dropPendingSplitEnters()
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
        // 面板整块收掉时也要把下载行从整组计时里摘掉：否则下载 action 还挂在
        // CapsuleCountdown 里，5 秒后会对已经关掉的面板回调一次，下一块面板也可能被它误收。
        CapsuleCountdown.hideDownload(this)
        // 附加行一起清：通话/下载不参与小胶囊，窗口撤掉就都收干净
        callShowing = false
        downloadShowing = false
        callKey = null
        downloadKey = null
        callStartedAt = 0L
        stopCallTick()
        DockBus.callExpanded = false
        DockBus.downloadExpanded = false
        // 先拷一份再 cancel：cancel 会同步触发 onEnd，而 onEnd 里可能又往这几张表里写
        //（补一行、撤一行都会），直接遍历 values 就是 ConcurrentModificationException ——
        // 12-06 18:30 那次崩溃（main / HashMap$ValueIterator.nextNode）就是这么来的。
        extraInAnimators.values.toList().forEach { runCatching { it.cancel() } }
        extraInAnimators.clear()
        extraOutAnimators.values.toList().forEach { runCatching { it.cancel() } }
        extraOutAnimators.clear()
        reflowAnimators.values.toList().forEach { runCatching { it.cancel() } }
        reflowAnimators.clear()
        heightAnimator?.cancel()
        heightAnimator = null
        // 拆出去的各扇独立窗必须先撤：整块面板收掉时它们不属于主窗，hide 里以前从不碰它，
        // 结果窗留在屏上变成一枚不再更新的空壳胶囊（就是「收完留一个空位」）。
        // 全拆窗模式下不在这里硬摘：主窗是 0 高锚点，没有壳可飞，四颗胶囊要靠自己的
        // 右出动画依次飞走（见下面的 groupExitSlots），这里只把清单摘出来。
        val groupExitSlots = if (splitAllNow()) {
            splitSlots.filter { it.win != null }
        } else {
            splitSlots.forEach { slot ->
                if (slot.win != null) {
                    IslandTapDiag.recordEvent(
                        context, "HIDE", slot.label, "MediaIslandView",
                        "随大胶囊面板整块撤窗，不留空壳"
                    )
                    detachSlot(slot, returnToStack = false)
                }
            }
            emptyList()
        }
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
        // 控制器还绑着时先记一次「是否真在播」：展开/收起都算有音乐，暂停才算没有。
        // 但横滑暂停是异步的，刚划走时 sessionStatePlaying() 可能还是 true；此时不能再把
        // musicLive 写成 true，否则花会被这声“假在播”留在屏上（20:52:19.288 那类闪花）。
        DockBus.musicLive = !pausedAway && sessionStatePlaying()
        // 收起时记住此刻的播放态，下一次要靠它识别「暂停 → 播放」的跃迁
        lastPlayingSeen = DockBus.musicLive
        stopTick()
        cancelAutoCollapse()
        DockBus.mediaExpanded = false
        DockBus.bigPanelHeightDp = 0
        DockBus.bigPanelBottomPx = 0
        // 播放器一旦离开花朵（收起后展开、播放结束、通知被撤），花就不能再以「音乐停靠」为由赖着
        DockBus.mediaDocked = false
        animator?.cancel()
        callback?.let { cb -> runCatching { controller?.unregisterCallback(cb) } }
        callback = null
        controller = null
        val view = root ?: return
        // 退场统一"右出"：以前这里直接 detachWindow，屏上就是「啪一下没了」。
        // 现在整窗（含玻璃背景）从当前 x 滑到屏右外，EXIT_MS=230ms，到位再摘窗。
        // 退出期间 `exiting=true`：hasWindow()/isShowing() 一律按"已经不在"回答，
        // 外面（落花、小面板让位）不用等这 230ms 也不会抢窗。
        val exitParams = params
        fun teardown() {
            RowWindowRegistry.unregister(this)
            publishCarrierHidden()
            // 宿主那扇窗也要同步收：这里不 poke 的话，App 窗已经摘了、宿主还停在屏上
            if (mirrorMode) HostBigMirror.poke(context)
            mirrorMode = false
            val view = root ?: return
            detachWindow(view)
            root = null
            row = null
            params = null
            artView = null
            titleScroll = null
            subScroll = null
            buttonRow = null
            progressBar = null
            artKey = null
            // 封面不清：收起成花之后，胶囊态左边那一格就是这张图（NowArt 是花的唯一来源）。
            // 以前在这里 clear，结果「一收起封面就没了」，只剩渐变占位。
            // 真正该清的是「没有播放器了」——那由通知监听器在 playing == null 时清，
            // 换歌则由 applyArt 直接覆盖；放久了还有 NowArt.stale(120s) 兜底。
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
            // 窗口已经撤掉，正好补一张「不带自己」的背景：下次弹胶囊用的是干净快照，
            // 不会把上一次的胶囊残影糊进磨砂里
            GlassStyle.nativeBlur = false
            // 记一次「刚收起」：轮询那条补显示音乐岛要知道，别刚缩成花就又弹回来
            DockBus.noteCapsuleHidden("")   // 冷却按「任意来源」算，不区分包名
            // 落花收口（dev-217）：窗口一摘掉就在这儿把花落回去。
            // 以前只有 collapse() 的 tail 里落花，自动回缩走那条、手动上滑不走 ——
            // 上滑收起会空 1~2.5 秒（`HIDE 消息行 原因=上滑` 之后要等看门狗才见花）。
            // 现在五条收起路径（回缩 / 上滑 / 横滑 / 跳转 / 通知被撤）都经过这里。
            runCatching {
                if (!IslandPrefs.hostInjected(context)) {
                    val n = IslandInbox.size
                    if (n > 0 || DockBus.mediaDocked || DockBus.musicLive) {
                        DockBus.dock(context, IslandPrefs.load(context).dockDp, n, useSystemWindow = false)
                    }
                }
            }
            // 统一生命周期：先收小面板，再通知大胶囊让位重排。
            // 反过来的话 `onMediaLayoutChanged` 会先按 0 高把宿主小面板挪到 y=247，
            // 两毫秒后才 hide，屏上会多一次「先跳上去再消失」。
            val panelOpenedAfter = DockBus.lastPanelOpenAt > hideStartedAt
            if (!keepMessage && !closeFromGesture && !panelOpenedAfter) {
                runCatching { DockBus.onBigPanelClosed?.invoke() }
            } else if (!keepMessage) {
                // 手势划没 / 退场途中刚点花开的面板：小胶囊留着，别联动收，只把位置重新贴一遍
                IslandTapDiag.recordEvent(
                    context, "SKIP", "小胶囊面板", "CapsuleLifecycle",
                    if (closeFromGesture) "手势收起，小胶囊保留（不调 onBigPanelClosed）"
                    else "退场途中新开了面板（距退场 ${SystemClock.uptimeMillis() - hideStartedAt}ms），不联动收"
                )
            }
            // 必须等 root/字段都清完再通知：否则小面板判高度会以为大胶囊还在，反而多让 58dp
            DockBus.onMediaLayoutChanged?.invoke()
        }
        val preAnimated = exitAnimatedBeforeHide
        exitAnimatedBeforeHide = false
        // 已经被上滑淡到看不见了：别再来 230ms 的"空壳右滑"，直接摘窗
        val invisible = exitParams != null && exitParams.alpha <= 0.02f && view.alpha <= 0.02f
        val safeTeardown = {
            runCatching { teardown() }.onFailure { e ->
                IslandTapDiag.recordEvent(
                    context, "CRASH", "大胶囊", "MediaIslandView",
                    "摘窗抛异常 ${e.javaClass.simpleName}: ${e.message?.take(60)}"
                )
            }
        }
        // 全拆窗：主窗只剩 0 高锚点，没有壳可以飞。退场交给每颗胶囊自己的右出，
        // 按槽位顺序错开 60ms —— 一组胶囊依次飞出屏右，而不是同时「啪」一下没了。
        if (splitAllNow() && groupExitSlots.isNotEmpty() && !preAnimated && !invisible &&
            CapsuleAnimator.ENABLED
        ) {
            exiting = true
            // 退场顺序和入场一致：大胶囊从上至下依次收（0/60/120/180），
            // 顶上的先飞走，下面的补位后再走。用户口径 12-07：不要自下而上反着收。
            val ordered = groupExitSlots.sortedBy { slot ->
                splitOrder.indexOf(slot.row).let { if (it >= 0) it else Int.MAX_VALUE }
            }
            val exitWins = ordered.mapNotNull { it.win }
            val myExitSeq = exitSeq
            var left = ordered.size
            val finishOne: () -> Unit = {
                left--
                if (left <= 0) {
                    exiting = false
                    if (myExitSeq == exitSeq) {
                        safeTeardown()
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "HIDE", "大胶囊面板", "MediaIslandView",
                            "旧分组右出已结束，窗口已被新一局接管，不摘新窗"
                        )
                    }
                }
            }
            ordered.forEachIndexed { i, slot ->
                val win = slot.win
                slot.win = null
                if (win == null) {
                    finishOne()
                } else if (win.alphaNow() <= 0.01f) {
                    // 这一行是自己上滑/横滑走的，动画已经把它淡到 0：再跑一遍 230ms 右出
                    // 是纯空转（0→0），屏上表现为「没了之后还要等 230ms 花才重排」。
                    IslandTapDiag.recordEvent(
                        context, "HIDE", slot.label, "MediaIslandView",
                        "分组右出跳过（已被单行动画淡到 0）"
                    )
                    runCatching { win.dismiss() }
                    finishOne()
                } else {
                    val delay = i * CapsuleSwipe.EXIT_STEP_MS
                    IslandTapDiag.recordEvent(
                        context, "HIDE", slot.label, "MediaIslandView",
                        "分组右出 第${i}颗 延迟=${delay}ms 时长=${CapsuleSwipe.EXIT_MS}ms"
                    )
                    win.exitRight(onEnd = {
                        runCatching { win.dismiss() }
                        finishOne()
                    }, delayMs = delay)
                }
            }
            // 动画没回调也不能把窗永远留在屏上
            handler.postDelayed({
                if (exiting && myExitSeq == exitSeq) {
                    IslandTapDiag.recordEvent(
                        context, "HIDE", "大胶囊面板", "MediaIslandView",
                        "分组右出未回调，兜底摘窗"
                    )
                    exiting = false
                    exitWins.forEach { runCatching { it.dismiss() } }
                    safeTeardown()
                }
            }, CapsuleSwipe.EXIT_MS + CapsuleSwipe.EXIT_STEP_MS * groupExitSlots.size + 260L)
            return
        }
        // 全拆窗 + 屏上一行不剩：主窗只剩 0 高锚点，飞它 230ms 纯属浪费，
        // 直接摘窗（否则最后一行收完还要空等 230ms 才落花）。
        if (splitAllNow() && visibleRowList().isEmpty() && splitWins.isEmpty()) {
            safeTeardown()
            return
        }
        if (gestureExit && mirrorMode) {
            // 宿主那扇窗自己会淡出；App 这扇已经是 0 alpha 的隐身窗，没必要再飞 230ms
            safeTeardown()
        } else if (CapsuleAnimator.ENABLED && exitParams != null && !preAnimated && !invisible) {
            exiting = true
            windowExitAnimator?.cancel()
            val myExitSeq = exitSeq
            val fromX = exitParams.x
            val toX = fromX + context.resources.displayMetrics.widthPixels
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "整窗右出 fromX=$fromX → $toX 时长=${CapsuleSwipe.EXIT_MS}ms"
            )
            windowExitAnimator = CapsuleAnimator.bulletOut(
                view = view,
                p = exitParams,
                fromX = fromX,
                toX = toX,
                onFrame = { runCatching { relayout(view, exitParams) } },
                onEnd = {
                    windowExitAnimator = null
                    exiting = false
                    exitFallback?.let { handler.removeCallbacks(it) }
                    exitFallback = null
                    if (myExitSeq == exitSeq) {
                        safeTeardown()
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "ENTRY", "大胶囊", "MediaIslandView",
                            "旧整窗右出已结束，窗口已被新一局接管，不摘新窗"
                        )
                    }
                }
            )
            // 兜底：动画被别处 cancel（不回调 onEnd）时，别让 exiting 永远卡在 true、窗永远不摘
            exitFallback?.let { handler.removeCallbacks(it) }
            val fb = Runnable {
                if (myExitSeq != exitSeq) {
                    // 已被新一局接管：旧兜底什么都不能做
                } else if (exiting && root === view) {
                    IslandTapDiag.recordEvent(
                        context, "ENTRY", "大胶囊", "MediaIslandView",
                        "右出动画未回调，兜底摘窗"
                    )
                    exiting = false
                    windowExitAnimator?.cancel()
                    windowExitAnimator = null
                    safeTeardown()
                } else if (exiting) {
                    // 窗已经不在：标记必须清，不然所有 hide() 都被挡
                    IslandTapDiag.recordEvent(
                        context, "ENTRY", "大胶囊", "MediaIslandView",
                        "右出后窗已不在，清掉 exiting 标记"
                    )
                    exiting = false
                }
            }
            exitFallback = fb
            handler.postDelayed(fb, CapsuleSwipe.EXIT_MS + 240L)
            windowExitAnimator?.start()
        } else {
            safeTeardown()
        }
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
        runCatching { DockBus.unregisterLiveBig(this) }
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
    private fun mirrorTick() {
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
            if (!mirrorArmed) {
                mirrorArmed = true
                mirrorArmedAt = SystemClock.uptimeMillis()
                HostBigMirror.bind(
                    context,
                    { mirrorModel() },
                    { hasWindow() && !closing }
                ) { row, event -> onHostBigEvent(row, event) }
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
                if (now - mirrorWaitLogAt > 1000L) {
                    mirrorWaitLogAt = now
                    IslandTapDiag.recordEvent(
                        context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
                        "暂不隐身｜模型未就绪 行=${panelRows().size} 锁=${if (DockBus.deferEnter) "defer" else ""}${if (DockBus.holdPanelYield) "hold" else ""}"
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
            if (confirmed != mirrorMode) setMirrorHidden(confirmed)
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

    /** 真正的隐身/还原：透明度、触摸、窗级模糊只在这里动，避免各处各改一半 */
    private fun setMirrorHidden(hidden: Boolean) {
        if (mirrorMode == hidden) return
        mirrorMode = hidden
        // 这扇窗是用 Dialog 建的：透明度和触摸标记必须落在 dialog.window 上，
        // 改 params 再 updateViewLayout 对 Dialog 不生效。
        stack?.alpha = if (hidden) 0f else 1f
        applyMirrorWindow(hidden)
        if (hidden) publishCarrierHidden() else publishCarrierState()
        // 拆窗也要跟着：宿主接管后它们不能再露脸、不能再吃触摸；
        // 收回自绘时原样还回去（可能已经被收起，setAlpha/setTouchable 都是空转安全）
        splitSlots.forEach { slot -> slot.win?.setForcedHidden(hidden) }
    }

    /**
     * 开关开着但没生效：把三道门分开写清楚，别让用户只看到「还是老样子」。
     * 30 秒最多一条，避免状态机高频调用刷屏。
     */
    private fun logMirrorGate() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - mirrorGateLogAt < 30_000L) return
        mirrorGateLogAt = now
        val host = runCatching { IslandPrefs.hostInjected(context) }.getOrDefault(false)
        IslandTapDiag.recordEvent(
            context, "BIGINJ", "宿主大胶囊", "MediaIslandView",
            "注入未生效｜开关=开 宿主接管=$host 回执失败=${HostBigMirror.isFailed()}"
        )
    }

    /** 宿主接管时把 App 这扇窗变成「看不见、点不到」，但仍在原位上量尺寸 */
    private fun applyMirrorWindow(on: Boolean) {
        val notTouch = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val w = runCatching { dialog?.window }.getOrNull()
        if (w != null) {
            if (on) {
                // 窗背景就是那层磨砂胶囊：留着一张空磨砂盘会在屏上多出一枚壳
                runCatching { w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)) }
                // 光把背景清透明不够：模糊半径还挂在窗上，系统照样按整扇窗的矩形糊一遍，
                // 胶囊背后就多出一块和窗一样大的方板（圆角全被吃掉）。
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) w.setBackgroundBlurRadius(0)
                }
                w.addFlags(notTouch)
            } else {
                w.clearFlags(notTouch)
                // 收回自绘：按当前配置把窗级真模糊装回去（背景由 refreshMaterials 重铺）
                runCatching { restoreWindowBlur(w) }
            }
        } else {
            params?.let { p ->
                p.flags = if (on) p.flags or notTouch else p.flags and notTouch.inv()
                root?.let { r -> runCatching { wm.updateViewLayout(r, p) } }
                invalidateRowGlass()
            }
        }
    }

    /** 收回自绘时把窗级模糊按当前配置装回去：磨砂关 / 跨窗关都按 0 处理 */
    private fun restoreWindowBlur(w: android.view.Window) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val glassOn = GlassStyle.enabled(context)
        val cross = runCatching { wm.isCrossWindowBlurEnabled() }.getOrDefault(false)
        val px = (GlassStyle.radiusDp(context) * context.resources.displayMetrics.density).toInt()
        w.setBackgroundBlurRadius(if (glassOn && cross && windowBlurOn) px else 0)
    }

    /** 把当前真实行拼成一份宿主快照；宿主那扇窗只认行数，不认 App 的拆窗 */
    private fun mirrorModel(): HostBigMirror.Model? {
        // 正在收窗：这一帧绝不能当成「还在屏」发出去。
        // 12:54:32.575 宿主刚按空快照收起，32.619 又收到一帧 visible=true rows=2 的快照，
        // 屏上就是「收起→44ms 后又冒出来」，然后才真正收掉。
        // 收窗期间 syncWindowHeight / afterExtraRowChanged 还会被叫很多次，
        // 每一次都会走 mirrorTick，所以这条守卫必须放在模型入口。
        if (closing || exiting) return null
        // 让位锁还挂着：小面板还没让开，这一拍不能发给宿主。
        // 发了宿主就会立刻建窗入场，和小面板下移同时进行，两枚撞在一起（14:10 那一局）。
        // 放行由 startDeferredEnter() 补一次 mirrorTick。
        if (!adjustSample && (DockBus.deferEnter || DockBus.holdPanelYield)) return null
        val p = params
        val f = if (p != null) runCatching { carrierFrame() }.getOrNull() else null
        // 窗口刚 addView、还没落位时 params.y / carrier 帧都是 0：
        // 4 行这种建窗慢的一拍，快照会把 0 当成落位发出去，宿主就把整块大胶囊摆到屏幕顶上
        //（2 行以内建得快，通常赶不上这一拍，所以只在行多时偶发）。
        val fOk = f?.takeIf { it.y > 0 && it.width > 0 }
        val pOk = p?.takeIf { it.y > 0 }
        // 窗还没建出来也先发：位置按 IslandLayout 直算（和测试台 showHostBigPoc 同一公式），
        // 宿主不用等 App 那扇窗量完尺寸才出场；App 窗建好后下一拍会按实测值校正。
        //
        // 落位一定读**盘上当前的配置**，不能读 lastSnapshot：建窗那一拍 show() 还没跑，
        // lastSnapshot 还是上一局的值。13:13:47 就是这条——位置从 90dp 改到 62dp 之后
        // 第一帧快照按旧的 247px 发出去，5ms 后第二帧才按 170px 校正，
        // 屏上就是一出现先落在旧位、再跳回新位（用户说的「胶囊开始位置会跳」）。
        val snapNow = runCatching { IslandPrefs.load(context) }.getOrNull() ?: lastSnapshot
        val ySource: String
        val y = when {
            // 我们自己设的 y 比实测帧稳：隐身窗的 carrierFrame 会带 ±1~2px 浮动，
            // 宿主拿它当落位值就会每秒心跳后重排一次，屏上一直微微上下抖（12-11 09:09）。
            // p.y 是我们写进 WindowManager.LayoutParams 的目标值，只在 >0 时采信，
            // 建窗那一拍自然是 0，会落到下面的分支。
            pOk != null -> { ySource = "窗参数"; pOk.y }
            fOk != null -> { ySource = "实测窗"; fOk.y }
            else -> {
                ySource = "配置直算"
                dp(IslandLayout.capsuleYDp(context, snapNow.yDp)) + LiveReserve.px(context)
            }
        }
        // 宿主按这个 y 落位，而上面三条来源里没有一条含让位（走的是窗参数 / 实测窗 / 配置直算）。
        // 17:24 实测：实况卡片压到 338，宿主大胶囊落在 102、底 261 —— 整块在卡片底下。
        // 这里统一收一句：有实况就让胶囊顶不高于「卡片底 + 8dp」，没有就原样。
        val yFinal = if (LiveReserve.hasLive()) {
            val floorY = LiveReserve.cardBottomPx() + dp(8)
            if (y < floorY) {
                if (lastClampY != y) {
                    lastClampY = y
                    IslandTapDiag.recordEvent(
                        context, "BIGINJ", "宿主大胶囊", "HostBigMirror",
                        "抬到卡片下沿 y=$y→$floorY 源=$ySource 让位=${LiveReserve.px(context)}px"
                    )
                }
                floorY
            } else y
        } else y

        // 宽度也按同样口径：p.width 是我们写进去的目标值，carrierFrame 的宽会带 ±1px 浮动。
        // 只修 y 不修 w 的话，实况通知每秒刷新触发 mirrorTick，宿主每次都按新宽度重排，
        // 屏上就是「实况在就一直抖」。
        val w = pOk?.width?.takeIf { it > 0 } ?: fOk?.width?.takeIf { it > 0 }
            ?: targetWidth(snapNow).coerceAtLeast(1)
        val rows = ArrayList<HostBigRowState>(4)
        // 顺序和 App 完全一致：通话 → 音乐 → 下载 → 消息
        callRow?.takeIf { callShowing && it.visibility == View.VISIBLE }?.let {
            rows.add(
                HostBigRowState(
                    key = "call", type = "call", pkg = callPkg,
                    title = callCallerText.ifBlank { callPkg },
                    subtitle = callBaseSub,
                    status = callStatusText.ifBlank { "通话" },
                    answered = callAnswered,
                    speakerOn = callSpeakerOn,
                    startedAtUptime = if (callAnswered) callStartedUptime else 0L,
                    canAnswer = callCanAnswer,
                    canEnd = callCanEnd,
                    // 计时文字在这一处算（唯一出处）：宿主只显示，不自己数秒
                    timerText = if (callAnswered) callTimerText(callBaseSub) else ""
                )
            )
        }
        musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let {
            val actions = runCatching { controller?.playbackState?.actions ?: 0L }.getOrDefault(0L)
            // dev-922：宿主音乐行不允许出现「封面占位圆 + 空标题」的空白胶囊；
            // 标题滚动体偶尔还没给出文字（或元数据为空）时兜底成「音乐」。
            val mTitle = titleScroll?.currentText()?.toString().orEmpty()
                .ifBlank { currentPkg.ifBlank { "音乐" } }
            val mSub = subScroll?.currentText()?.toString().orEmpty()
            rows.add(
                HostBigRowState(
                    key = "music", type = "music", pkg = currentPkg,
                    title = mTitle,
                    subtitle = mSub,
                    playing = runCatching { sessionStatePlaying() }.getOrDefault(false),
                    canPrev = actions and android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
                    canNext = actions and android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
                    art = mirrorArt()
                )
            )
        }
        downloadRow?.takeIf { downloadShowing && it.visibility == View.VISIBLE }?.let {
            val c = downloadContent
            rows.add(
                HostBigRowState(
                    key = "download", type = "download",
                    pkg = c?.pkg.orEmpty(),
                    title = c?.line1.orEmpty(),
                    subtitle = c?.line2.orEmpty(),
                    progress = c?.pct ?: -1
                )
            )
        }
        // dev-922：messageShowing/行可见性偶尔会比重置后的 lastMsg 晚一拍；空消息发去宿主
        // 会变成一颗只有 32dp 占位圆、没有标题/副标题的空白大胶囊（19:48 截图首行）。
        val m = lastMsg
        messageRow?.takeIf {
            messageShowing && it.visibility == View.VISIBLE &&
                m != null && (m.title.isNotBlank() || m.text.isNotBlank())
        }?.let {
            rows.add(
                HostBigRowState(
                    key = "message", type = "message",
                    pkg = m?.pkg.orEmpty(),
                    title = m?.title.orEmpty(),
                    subtitle = m?.text.orEmpty(),
                    // 不再把合并条数送到宿主：行尾的「×N」看着像未读数，用户不要。
                    // 这里直接送 0，宿主那版代码没更新也不会画出来。
                    count = 0
                )
            )
        }
        if (rows.isEmpty()) return null
        return HostBigMirror.Model(
            yPx = yFinal,
            widthPx = w,
            rows = rows,
            badge = IslandInbox.size,
            mediaDocked = DockBus.mediaDocked,
            mediaLive = DockBus.musicLive,
            // 入场时刻：正常是 App 整窗起跑那一刻；新窗口这一拍「让位锁」还挂着时，
            // 只推 ENTER_LEAD_MS（80ms）：面板先动一截，大胶囊随即起跑，两段动画几乎同时收尾。
            // 以前推满 Y_SHIFT_MS(190ms)，面板早早停到 351、大胶囊还要再飞 320ms，
            // 上半屏空了近半秒，看着就是「让位脱节、距离拉得很远」（14:28 截图）。
            enterAt = when {
                mirrorArmedAt <= 0L -> 0L
                // 让位锁那条路（真实通知）：面板让完由 startDeferredEnter 放行，不再加推迟
                DockBus.deferEnter -> SystemClock.uptimeMillis()
                // 没挂锁但小面板在屏（测试台直发、14:29 那局「直接起跑」）：
                // 按面板让出纵向带的时间量推迟，下移和左入不撞
                // 面板在不在屏由 App 自己记（panelShow 置真 / panelHide 置假），
                // 宿主只按 panelShow 的几何和快照里的 enterAt 画，不再让 App 反查宿主状态。
                DockBus.smallPanelShowing && !adjustSample &&
                    SystemClock.uptimeMillis() - yieldSettledAt > 400L ->
                    SystemClock.uptimeMillis() + CapsuleSwipe.yieldClearMs(bigHeightPx())
                else -> enterStartedAt
            },
            adjust = adjustSample,
            dim = sceneDim(),
            ySource = ySource
        )
    }

    /** 封面缩到 96px 再发：广播里带原图（300×300 ARGB 约 360KB）会撞 Binder 事务上限 */
    private fun mirrorArt(): android.graphics.Bitmap? {
        val b = NowArt.bitmap ?: return null
        val h = System.identityHashCode(b)
        mirrorArtCache?.let { if (mirrorArtKey == h) return it }
        val max = maxOf(b.width, b.height)
        val out = if (max <= 96) b else runCatching {
            val k = 96f / max
            android.graphics.Bitmap.createScaledBitmap(
                b,
                (b.width * k).toInt().coerceAtLeast(1),
                (b.height * k).toInt().coerceAtLeast(1),
                true
            )
        }.getOrDefault(b)
        mirrorArtCache = out
        mirrorArtKey = h
        return out
    }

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

    private fun publishCarrierHidden() {
        CarrierState.publish(
            context, "APP", "BIG_PANEL", "APP_API", "大面板", "root",
            CarrierFrame(0, 0, 0, 0), false
        )
    }

    /** 当前主窗 stack 里真正在显示的行（拆进独立窗的行不计入主窗），顺序：通话 → 音乐 → 下载 → 消息 */
    private fun visibleRowList(): List<View> {
        val list = ArrayList<View>(4)
        // 一句 "Showing" 不够：行可能已经 GONE、但业务标记还没落（退场那一帧），
        // 只按标记算就会把一条看不见的行也算进窗高 —— 主窗底部就空出一条带状留白。
        callRow?.takeIf { callShowing && it.visibility == View.VISIBLE }?.let { list.add(it) }
        musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { list.add(it) }
        downloadRow?.takeIf { downloadShowing && it.visibility == View.VISIBLE }?.let { list.add(it) }
        messageRow?.takeIf { messageShowing && it.visibility == View.VISIBLE }?.let { list.add(it) }
        // 已拆进独立窗的行不占主窗高度，否则主窗会多算一条 58dp，底部留空槽。
        val splitRows = splitSlots.mapNotNull { if (it.win != null) it.row else null }.toSet()
        return list.filter { it !in splitRows }
    }

    /** 行尾缝：统一口径恒为 6dp（与大胶囊/小面板/宿主几何一致） */
    private fun gapDp(): Int = CapsuleSwipe.ROW_GAP_DP

    /** n 行 = n×58dp + (n-1)×行尾缝 */
    private fun stackHeightDp(): Int {
        val n = visibleRowList().size
        return if (n == 0) 0 else n * HEIGHT_DP + (n - 1) * gapDp()
    }

    /** 间距只加在「不是第一行」的行上：中间那行被收掉后，后面的行自动贴上去 */
    private fun applyRowGaps() {
        val rows = visibleRowList()
        rows.forEachIndexed { i, v ->
            val lp = v.layoutParams as? LinearLayout.LayoutParams ?: return@forEachIndexed
            val want = if (i == 0) 0 else dp(gapDp())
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
        // 收批/入场阶段：DockBus 还是上一块面板的旧高度，先按当前真实行数给目标高度。
        // 17:16:52 日志里宿主面板先拿到 58dp（旧值）贴到 y=429，28ms 后才改 122dp/y=604，
        // 就是这里过早返回了旧值。
        if (DockBus.bigCapsuleEnterQueued || DockBus.bigCapsuleEntering) {
            return maxOf(current, panelHeightDp())
        }
        if (current > 0) return current
        // 兜底也必须按整块算：拆到独立窗的消息行不在 stackHeightDp 里
        return panelHeightDp()
    }

    /** 整块大胶囊（含拆窗行）在屏幕上的实际底边；宿主里小面板靠它让位 */
    fun visibleBottomPx(): Int {
        val p = params ?: return 0
        if (!hasWindow() || docked) return 0
        // 必须按整块面板算：拆到独立窗的消息行不占主窗 stack 高度，
        // 只算 stackHeightDp 会把底边报短，小面板正好压在那条消息行上。
        val targetBottom = p.y + dp(panelHeightDp())
        // 行退场后的 230ms 里，窗口还停在旧高度，但 panelRows() 已经按“还活着的行”变少：
        // 只报 targetBottom 会让小面板提前上跳（17:56:39 日志里 实测底=934 / 报 758，
        // 小面板先贴到 y=780，等消息行收完再跳到 y=604）。实际窗口底边和拆窗底边取最大，
        // 让面板先留在真实底边，等窗真的收上去再跟着走。
        val actualMainBottom = p.y + p.height
        val actualSplitBottom = splitWins.mapNotNull { runCatching { it.bottomPx() }.getOrNull() }
            .filter { it > 0 }.maxOrNull() ?: Int.MIN_VALUE
        val actualBottom = maxOf(actualMainBottom, actualSplitBottom)
        return maxOf(targetBottom, actualBottom)
    }

    private fun musicRowVisible(): Boolean = musicBlock?.visibility == View.VISIBLE

    /**
     * 大胶囊面板内的第二行：音乐行存在时在它下面；音乐不存在时消息自己占第一行。
     * 同一时间只保留一个消息槽，后续消息直接覆盖。
     */
    fun showMessage(message: IslandMessage, count: Int, onTap: () -> Unit, durationMs: Long): Boolean {
        HostBigMirror.arrive()
        if (root == null || messageRow == null || params == null) return false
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
    private fun relayoutSplitWindows() {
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
    private fun armDownloadTimer() {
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

    private fun disarmDownloadTimer() {
        // 进度刷新不重启；真正收起时从整组摘掉自己的 action。
        CapsuleCountdown.hideDownload(this)
    }

    /** 用户点花 / 胶囊盒：把收起的下载行直接挂回来（窗已经存在时也要生效） */
    fun restoreDownloadForUser() {
        restoreDownloadIfPending()
    }

    /** 面板重新展开时，把「收起时留存」的下载行挂回去（不重新发通知、不等下一次 tick） */
    private fun restoreDownloadIfPending() {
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
    private fun toggleCallSpeaker() {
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

    private fun slotFor(row: View?): SplitSlot? =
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
    private var bigGroupDragBaseY = Int.MIN_VALUE
    private val bigGroupDragCoalescer = VsyncCoalescer()

    /**
     * 整组下划跟手：一行被按住往拖，主窗 p.y 跟着走，其余拆窗行由
     * `relayout(followSplit=true)` 按槽位带走 —— 四颗胶囊始终是一整块，不会被拆散。
     * dev-1007：拆窗行上的触摸事件也按 VSYNC 合并，一帧最多提交一次整组位移。
     */
    private fun dragBigGroup(delta: Int) {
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
    private fun endBigGroupDrag() {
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

    private fun exitRowUnified(row: View?, then: () -> Unit) {
        if (row == null) {
            then()
            return
        }
        // 一行只能有一条退场动画。06:39 日志里下载行先因超时、1ms 后又因「横滑取消」
        // 被要求退场两次：第二条 exitRight 把第一条 cancel 掉，第一条的 onEnd 就永远不会来，
        // 收尾回调（收栈、重排高度）随之丢失。这里把重复请求并进当前退场，收尾时才一起跑。
        //
        // 判据必须是**这条退场是否已经起跑**（exitInFlight），不能复用 leavingRows：
        // leavingRows 的语义是「this row 不再占槽」，横滑/上滑那条路在调用 hide 之前
        // 就已经把它加进去了 —— 拿它当判据会把同一次退场的第一条请求也并掉，
        // 行就永远不飞、收尾也永远不来（06:50 那份日志里四行全都没飞出去）。
        if (exitInFlight.contains(row)) {
            // 僵尸退场：上一次的收尾回调丢了（窗被整块 dismiss / 动画被 cancel / 行被复用），
            // 这一行就会永久钉在「正在退场」里 —— 窗不撤、行还在屏上能被摸，
            // 每次手势都只并进队列（08:25 那份日志里队列从 7 涨到 9、下载行划三次都没走，
            // 就是这种情况）。超时的不再并入，强制收尾后重新起跑。
            val startedAt = exitStartedAt[row] ?: 0L
            val age = SystemClock.uptimeMillis() - startedAt
            if (age > CapsuleSwipe.EXIT_MS + 600L) {
                IslandTapDiag.recordEvent(
                    context, "EXIT", splitSlots.firstOrNull { it.row === row }?.label ?: "行",
                    "MediaIslandView", "僵尸退场 age=${age}ms，强制收尾后重起"
                )
                exitInFlight.remove(row)
                exitStartedAt.remove(row)
                leavingRows.remove(row)
                leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
            } else {
                // 窗已经被手势淡到 0（横滑释放后 leaveSplitRow 的淡出把 exitRight 的
                // animator 顶掉了，第一条 onEnd 永远不会来）：这时候没有"动画还在跑"，
                // 直接按收尾处理，否则这一行就钉在"正在退场"里，屏上留一扇透明壳，
                // 下次手势只能并队列（10:10:04 下载行僵尸 3927ms 就是这么来的）。
                val winAlpha = splitWinOf(row)?.alphaNow() ?: 1f
                if (winAlpha <= 0.02f) {
                    IslandTapDiag.recordEvent(
                        context, "EXIT", splitSlots.firstOrNull { it.row === row }?.label ?: "行",
                        "MediaIslandView", "重复退场请求｜窗已淡到 0 → 直接收尾"
                    )
                    exitInFlight.remove(row)
                    exitStartedAt.remove(row)
                    leavingRows.remove(row)
                    leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
                    runCatching { then() }
                    runCatching { splitWinOf(row)?.dismiss() }
                    return
                }
                leavingAfters.getOrPut(row) { mutableListOf() }.add(then)
                IslandTapDiag.recordEvent(
                    context, "EXIT", splitSlots.firstOrNull { it.row === row }?.label ?: "行",
                    "MediaIslandView", "重复退场请求，并入当前退场 队列=${leavingAfters[row]?.size}"
                )
                // 并队列之后必须有兜底：动画被打断时 onEnd 不会回来，这条行会永远挂着。
                // 到点还在 in-flight 就强制收尾（只跑收尾回调，不再重起动画）。
                handler.postDelayed({
                    if (!exitInFlight.contains(row)) return@postDelayed
                    val ageNow = SystemClock.uptimeMillis() - (exitStartedAt[row] ?: 0L)
                    if (ageNow <= CapsuleSwipe.EXIT_MS + 600L) return@postDelayed
                    IslandTapDiag.recordEvent(
                        context, "EXIT", splitSlots.firstOrNull { it.row === row }?.label ?: "行",
                        "MediaIslandView", "僵尸退场（并入后超时） age=${ageNow}ms → 强制收尾"
                    )
                    exitInFlight.remove(row)
                    exitStartedAt.remove(row)
                    leavingRows.remove(row)
                    leavingAfters.remove(row)?.forEach { cb -> runCatching { cb() } }
                    runCatching { splitWinOf(row)?.dismiss() }
                }, CapsuleSwipe.EXIT_MS + 650L)
                return
            }
        }
        exitInFlight.add(row)
        exitStartedAt[row] = SystemClock.uptimeMillis()
        // 同一拍里到点的行可能不止一颗（音乐 5s 和消息 5s 常常正好撞在一起）。
        // 先收进一个 48ms 的小批次，再按槽位顺序错开 EXIT_STEP_MS 起跑 ——
        // 否则两颗会在同一帧一起飞出屏右，看着像一坨东西甩出去，而不是依次收走。
        leavingRows.add(row)
        // 第一个走的立刻走（单颗退场不该多等半个批次），48ms 内跟上的后几颗才错开。
        // 以前一律先攒 48ms 再放行：日志里音乐行 `HIDE 07.500 → EXIT 07.549` 那 49ms
        // 差值就是白等 —— 它明明是这一拍唯一要走的一颗。
        val now = SystemClock.uptimeMillis()
        if (now - exitWaveAt > 48L) {
            exitWaveAt = now
            exitWaveCount = 0
        }
        val delay = exitWaveCount * CapsuleSwipe.EXIT_STEP_MS.toLong()
        exitWaveCount++
        startRowExit(row, delay, then)
    }

    private fun startRowExit(row: View, delayMs: Long, then: () -> Unit) {
        // 宿主接管期：App 这扇窗是隐身的，230ms 右出屏上根本看不到，
        // 只会把「这张快照发出去 → 下面一行补位」拖慢一拍（17:18:02 划走下载行，238ms 后才重排）。
        // 立即收尾，让模型和快照当拍更新；视觉退场由宿主按它自己的手势淡出处理。
        if (mirrorMode) {
            finishExit(row, then)
            return
        }
        val slot = splitSlots.firstOrNull { it.row === row }
        val win = slot?.win
        if (slot != null && win != null && mirrorMode) {
            // 宿主接管期画面是宿主的：App 这里的拆窗是隐身的，
            // 让它跑 230ms 右出没有任何意义，反而会把窗点亮（18:01:32.315 alpha=1 → 屏上多滑一下）
            detachSlot(slot, returnToStack = true)
            finishExit(row, then)
            return
        }
        if (slot != null && win != null) {
            // 这一行已经被自己的手势淡到 0（横滑/上滑的原地淡出）：窗已经看不见了，
            // 再跑 230ms 右出是纯空转，屏上表现为「没了之后还顿一下才补位」。
            if (win.alphaNow() <= 0.01f) {
                IslandTapDiag.recordEvent(
                    context, "EXIT", slot.label, "MediaIslandView",
                    "跳过右出（手势已淡到 0）"
                )
                detachSlot(slot, returnToStack = true)
                finishExit(row, then)
                return
            }
            IslandTapDiag.recordEvent(
                context, "EXIT", slot.label, "MediaIslandView",
                "整窗右出 延迟=${delayMs}ms 时长=${CapsuleSwipe.EXIT_MS}ms"
            )
            win.exitRight(onEnd = {
                // 交回 detachSlot：它会撤窗、把行还进栈（全拆窗下是 GONE），
                // 顺便重算整块高度。直接 dismiss 的话行会变成没爹的孤儿。
                detachSlot(slot, returnToStack = true)
                finishExit(row, then)
            }, delayMs = delayMs)
        } else {
            val done = { finishExit(row, then) }
            if (delayMs > 0L) handler.postDelayed({ flyExtraRowOut(row, done) }, delayMs)
            else flyExtraRowOut(row, done)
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
            listOf(row), baseDelayMs = 0L, toX = screenW().toFloat(),
            syncOf = { rowWindowSync(row) }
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
                // 注入模式屏上是宿主画的那一行：每秒把新文字推一帧，秒数和 App 同步
                if (mirrorMode) HostBigMirror.poke(context)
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
        musicRowAnimator = CapsuleAnimator.rowEnter(
            rowView, dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat(),
            sync = rowWindowSync(rowView)
        ) {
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

    private fun animateMessageRowIn() {
        val rowView = messageRow ?: return
        messageRowAnimator?.cancel()
        messageRowAnimator = null
        // dev-1009：一行一窗模式下，前面的 reconcileSplitSlots() 已经让这扇 CapsuleRowWindow
        // 自己走 RowMotion.enter（整窗左入 260ms）。这里若再起一次 rowEnter，两个 ValueAnimator
        // 会同时改同一扇窗的 x / alpha（每个 VSYNC 写两遍 WindowManager + 重绘两次玻璃），
        // 而且 90ms 后 rowEnter 的 follow 会把窗拽回起点，表现为「新消息大胶囊入场时掉帧很多」。
        val splitWin = splitSlots.firstOrNull { it.row === rowView }?.win
        if (splitWin != null) {
            IslandTapDiag.recordEvent(
                context, "ENTRY", "消息行", "MediaIslandView",
                "已有拆窗入场，跳过行级左入（避免双动画抢同一扇窗）"
            )
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        if (!CapsuleAnimator.ENABLED) {
            rowView.translationX = 0f
            rowView.alpha = 1f
            return
        }
        // 与大胶囊音乐行同一条入场曲线、同一个起跑点
        messageRowAnimator = CapsuleAnimator.rowEnter(
            rowView, dp(CapsuleSwipe.ENTER_FROM_GAP_DP).toFloat(),
            delayMs = CapsuleEntry.ENTRY_STEP_MS,
            sync = rowWindowSync(rowView)
        ) {
            messageRowAnimator = null
        }
        messageRowAnimator?.start()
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
    private fun panelRows(): List<View> {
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
    private fun panelHeightDp(): Int {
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
    private fun syncBottomRecordByRows() {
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

    private fun syncWindowHeight(animated: Boolean = false) {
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
    private fun splitOwnedRow(view: View): Boolean =
        splitSlots.any { it.row === view && it.win?.hasRow() == true }

    private fun applyCapsuleBackground(view: View, radiusPx: Float) {
        if (splitOwnedRow(view)) {
            // dev-1010：拆窗行的玻璃画在 CapsuleRowWindow 的窗口背景上，行自身必须透明。
            // 以前 detachSlot() 摘掉新消息窗后会无条件 refreshRowMaterials()，把音乐行
            // 又铺上一层行级 GlassPillDrawable；两层同色 tint 叠在一起，透过率骤降，
            // 屏上就是「音乐胶囊变成纯底色」。
            if (GlassStyle.enabled(context)) {
                if (view.background != null) {
                    view.background = null
                    view.invalidate()
                    IslandTapDiag.recordEvent(
                        context, "GLASS", "拆窗行材质", "MediaIslandView",
                        "行在独立窗：清掉行级背景（防双层叠色）"
                    )
                }
            } else {
                GlassStyle.applyPillBackground(view, radiusPx, blurBacked = false, useStrip = true)
            }
            GlassStyle.applyTextContrast(view)
            IslandLayout.applyBackgroundScale(view, context)
            return
        }
        if (rowRegionsActive) {
            // 逐行区域真模糊：行只留着色 + 圆角，模糊从区域里透出来
            GlassStyle.applyPillBackground(view, radiusPx, blurBacked = true, useStrip = true)
        } else if (windowBlurMulti) {
            // 一窗多行：窗级模糊用不了（整窗一块板），每行自己铺一枚快照玻璃，
            // 行与行之间那 6dp 缝就真的透出背景，看起来是 N 枚独立胶囊
            // （dev-864：单行走窗级模糊 + 边缘折射，与小胶囊同一套；多行这里仍是快照兜底）
            GlassStyle.applyPillBackground(view, radiusPx, blurBacked = false, useStrip = true)
        } else if (windowBlurOn) {
            // 一窗一行：窗玻璃已经把这枚胶囊糊好并着好色，行再挂一层就是两层叠色
            view.background = null
        } else {
            GlassStyle.applyPillBackground(view, radiusPx, blurBacked = false, useStrip = true)
        }
        GlassStyle.applyTextContrast(view)
        IslandLayout.applyBackgroundScale(view, context)
    }

    /** 窗口材质确定后，把各行的背景按同一个判定重刷一遍（窗糊则行透明，反之走兜底） */
    private fun refreshRowMaterials() {
        val r = dp(HEIGHT_DP) / 2f
        arrayOf(musicBlock, messageRow, callRow, downloadRow, navRow).forEach { v ->
            if (v != null) applyCapsuleBackground(v, r)
        }
        // 音乐行标题/副标题是 ScrollingText 自绘，不走 TextView，得单独改色；
        // dev-1024：横屏默认白字，只有真实背景帧采样到浅底才翻黑。
        val sampleView: View? = titleScroll ?: musicBlock ?: messageRow ?: root
        val light = if (sampleView != null) GlassStyle.resolvedLightFor(sampleView)
        else GlassStyle.light(context)
        lastRowToneLight = light
        lastRowToneEpoch = GlassSnapshot.epoch
        applyMusicRowInk(light)
        applySceneBackgroundScale()
    }

    private fun applyMusicRowInk(light: Boolean) {
        titleScroll?.let {
            it.textColorInt = if (light) Color.parseColor("#FF101014") else Color.WHITE
            it.invalidate()
        }
        subScroll?.let {
            it.textColorInt = if (light) Color.parseColor("#F2101214") else Color.WHITE
            it.invalidate()
        }
        val ink = if (light) Color.parseColor("#E6141416") else Color.WHITE
        buttonRow?.let { row ->
            for (i in 0 until row.childCount) {
                val b = row.getChildAt(i)
                if (b is MediaIconButton) {
                    b.setInk(ink)
                    (b.background as? GradientDrawable)?.setColor(
                        if (light) Color.parseColor("#14000000") else Color.parseColor("#14FFFFFF")
                    )
                }
            }
        }
    }

    private var lastRowToneLight: Boolean? = null
    private var lastRowToneEpoch = -1

    /** dev-1024：背景帧或方向变化后，让大胶囊行字色/图标跟着重算（采样不可用时横屏自动白字） */
    private fun syncRowToneIfNeeded() {
        val epoch = GlassSnapshot.epoch
        if (epoch != lastRowToneEpoch) {
            lastRowToneEpoch = epoch
            visibleRowList().forEach { runCatching { GlassStyle.applyTextContrast(it) } }
        }
        val sampleView: View = titleScroll ?: musicBlock ?: messageRow ?: root ?: return
        val light = GlassStyle.resolvedLightFor(sampleView)
        if (light != lastRowToneLight) {
            lastRowToneLight = light
            applyMusicRowInk(light)
        }
    }

    /** 主窗背景 Drawable：真模糊走薄着色（不叠快照），否则走快照取样兜底 */
    private fun windowBackgroundDrawable(host: View, r: Float): android.graphics.drawable.Drawable {
        if (!GlassStyle.enabled(context)) return ColorDrawable(Color.TRANSPARENT)
        // 一窗多行：窗背景必须全透明。不管铺真模糊还是快照玻璃，都是一整块矩形板，
        // 行缝、圆角全被吃掉 —— 这才是那块「大背景盘」的来源。
        if (windowBlurMulti) return ColorDrawable(Color.TRANSPARENT)
        return GlassStyle.windowPill(
            host, r,
            blurBacked = windowBlurOn,
            trackSnapshot = !windowBlurOn,
            useStrip = true,
            posProvider = GlassStyle.windowPillPosProvider(host, dialog?.window)
        )
    }

    /**
     * 按当前可见行数切换「窗级真模糊」：
     * 一窗一行 → 开（系统按胶囊 outline 糊，最真实）；一窗多行 → 关（否则一整块板），
     * 关掉后窗背景透明、每行自己铺快照玻璃。
     */
    private fun syncWindowBlurForRows(force: Boolean = false) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val d = dialog ?: return
        if (mirrorMode || closing || exiting || rowRegionsActive) return
        // 0 行也要按「可能多行」保守关掉：建窗那一刻行还没挂上，这时候判成单行会把窗级模糊
        // 打开（日志里就是「行=0 窗级真模糊=true」），等真出多行再关就是闪一下整块板。
        // 行挂上后 n=1、multi 变 false、want 变 true，状态一变这里自然会重判并打开。
        val n = visibleRowList().size
        val multi = n > 1 || n == 0
        // dev-864：不再排除 CARRIER_APP —— 大小胶囊统一走窗级真模糊（中间磨砂）
        val want = !multi && GlassStyle.enabled(context) && GlassStyle.crossBlurEnabled
        // 状态一致也要看窗上有没有真落实：建窗时按保守值走了，这里必须补一次
        if (!force && windowBlurApplied && want == windowBlurOn && multi == windowBlurMulti) return
        windowBlurMulti = multi
        windowBlurOn = want
        windowBlurApplied = true
        val px = (GlassStyle.radiusDp(context) * context.resources.displayMetrics.density).toInt()
        runCatching { d.window?.setBackgroundBlurRadius(if (want) px else 0) }
        runCatching {
            d.window?.setBackgroundDrawable(
                windowBackgroundDrawable(root ?: d.window!!.decorView, dp(HEIGHT_DP) / 2f)
            )
            IslandLayout.applyWindowBackgroundScale(d.window, context)
        }
        refreshRowMaterials()
        IslandTapDiag.recordEvent(
            context, "GLASS", "大胶囊窗级模糊", "MediaIslandView",
            "行=${visibleRowList().size} 窗级真模糊=$want（多行时关掉，逐行快照玻璃）"
        )
    }

    /** 设置里改了亮度/磨砂：在屏面板的行背景 + 主窗背景 + 消息独立窗背景按新值重刷一遍 */
    fun refreshMaterials() {
        refreshRowMaterials()
        // 先把「行数 → 窗级开关」重判一次，再铺窗背景：
        // 反过来的话多行场景会先用旧状态画一块板，下一拍才清掉，肉眼能看见闪一下
        syncWindowBlurForRows(force = true)
        val r = dp(HEIGHT_DP) / 2f
        root?.let { host ->
            // 宿主接管时这层窗背景必须保持透明：不然配置一刷新，屏上就多出一枚空磨砂盘
            if (!mirrorMode && !rowRegionsActive) runCatching {
                dialog?.window?.setBackgroundDrawable(windowBackgroundDrawable(host, r))
                applySceneBackgroundScale()
            }
        }
        splitSlots.forEach { it.win?.refreshBackground() }
    }

    private fun buildMessageRow(): LinearLayout {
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
        applyCapsuleBackground(row, dp(HEIGHT_DP) / 2f)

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

    private fun ensureWindow(
        snapshot: IslandPrefs.Snapshot = IslandPrefs.load(context),
        onEntered: (() -> Unit)? = null
    ): Boolean {
        // 横屏游戏里不开面板（宿主广播过来的状态，App 自己拿不到前台包名）；
        // 横屏视频例外：照弹。dev-1026 横屏窗口 alpha 临时回到 1.0 以隔离点击回归。
        // dev-1024：sceneDim 现在横屏恒为 true；游戏抑制仍只看 videoScene，不能因为横屏就放行游戏
        if (GameGuard.isSuppressed() && !GameGuard.isVideoScene()) return false
        val restAlpha = windowRestAlpha()
        // 建窗这一拍就把「本局口径」定下来：mirrorModel 的首帧快照可能比 show() 先跑，
        // 那时 lastSnapshot 还是上一局的值（位置 90dp→62dp 就是 247px→170px 的一跳）
        lastSnapshot = snapshot
        // 新一局展开打断上一局还没播完的退场（含 230ms 右出和兜底）：
        // 清 exiting / 取消动画 / 还原 alpha，否则旧 onEnd 会把刚展开的这一局摘掉。
        val interruptedExit = cancelPendingExit()
        if (interruptedExit) {
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "取消未完成的退场并接管窗口（exiting 已清）"
            )
        }
        if (root != null) {
            params?.let { p ->
                if (!docked) {
                    p.x = layoutX(snapshot.xDp)
                    p.y = restY(snapshot.yDp)
                    p.width = windowWidth(snapshot)
                    applyStackWidth(snapshot)
                    p.alpha = restAlpha
                    windowBaseAlpha = p.alpha
                    runCatching { relayout(root, p) }
                }
            }
            return true
        }

        // 新一局：这扇窗是从零建起来的（还没有任何行），把上一局「宿主失败」的记账清掉，
        // 这一局重新试宿主。不清的话一次失败会让注入永久失效——16:11 整段没有一条 ACK，
        // App 就一路用拆窗老路画到底。
        if (panelRows().isEmpty()) {
            HostBigMirror.resetFailure()
            sessionStartedAt = SystemClock.uptimeMillis()
            enterStartedAt = 0L
        }
        // 新一局从零建窗：旧窗已经不在了，退出标记必须当场清掉。
        // 否则残留 exiting=true 会让 mirrorModel()/hasWindow() 把新窗当成「正在退场」，
        // 宿主收不到快照、消息侧也以为没有窗口。
        exiting = false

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
        GlassStyle.registerToneBackground(
            art, darkColor = 0x1FFFFFFF, lightColor = 0x14000000, radiusPx = dp(ART_DP) / 2f
        )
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
            GlassStyle.registerToneAware(this) { lightMode ->
                progressBackgroundTintList = ColorStateList.valueOf(
                    if (lightMode) 0x24000000 else 0x33FFFFFF
                )
            }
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
                topMargin = dp(gapDp())
            }
        }
        val dlRow = DownloadCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(gapDp())
            }
        }
        val cRow = CallCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(gapDp())
            }
        }
        // 竖排顺序：通话行（最高优先级）→ 音乐岛 → 下载行 → 消息行 → 导航行
        rootStack.addView(cRow)
        rootStack.addView(musicBlock)
        rootStack.addView(dlRow)
        rootStack.addView(msgRow)
        rootStack.addView(nvRow)
        // 附加行也各挂一块自绘玻璃：它们和音乐/消息行同在一扇窗里，材质必须一致
        applyCapsuleBackground(cRow, dp(HEIGHT_DP) / 2f)
        applyCapsuleBackground(dlRow, dp(HEIGHT_DP) / 2f)
        applyCapsuleBackground(nvRow, dp(HEIGHT_DP) / 2f)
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
            // 身份标记：无障碍窗口表靠 title 认自己（见 HostRowWindow 同名改动）
            setTitle("bubblecapsule_carrier")
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // dev-1026：横屏点击回归隔离期窗口 alpha=1.0；竖屏视频守护仍沿用原 30% 口径
            alpha = restAlpha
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
        windowBaseAlpha = p.alpha

        // 花不隐藏，但要压在胶囊**下面**：同类型窗口按添加顺序叠，
        // 所以这朵花必须赶在胶囊窗口 attach 之前加进来，加晚了它就盖在胶囊上。
        // 只有音乐、没有消息时也要留（那一枚就是音乐盘）——以前这里 `else DockBus.remove()`，
        // 结果音乐岛一展开，顶上那枚盘就没了，收起才回来。
        DockBus.musicLive = sessionStatePlaying()
        if (!IslandPrefs.hostInjected(context)) {
            DockBus.dock(context, IslandPrefs.load(context).dockDp, IslandInbox.size, useSystemWindow = false)
        } else {
            DockBus.remove()
        }
        // 承载：Dialog 窗。材质在每一行自己身上（View 自绘磨砂），窗口保持透明
        val attached = attachWindow(container, p)

        var ok = attached
        if (!ok) {
            // 退回原生悬浮窗：承载容器同样透明，磨砂在每一行自己身上
            container.background = null
            ok = runCatching { wm.addView(container, p) }.isSuccess
            if (!ok) return false
        }
        // 材质分支如实记录：系统真模糊 / 行级快照兜底，别再写死一句旧文案
        if (GlassStyle.enabled(context)) {
            IslandTapDiag.recordEvent(
                context, "GLASS", "胶囊磨砂", "MediaIslandView",
                if (windowBlurMulti) "多行：窗透明，逐行快照玻璃；窗级半径=0"
                else if (GlassStyle.nativeBlur) "窗级系统真模糊，行透明；实测=${BlurProbe.label()}"
                else "View 自绘快照兜底，每行一枚；快照=${if (GlassSnapshot.ready()) "就绪" else "待抓"}" +
                    "；实测=${BlurProbe.label()}"
            )
        }
        ConfigWatch.observe(context, configHook)
        closing = false
        DockBus.mediaExpanded = true
        // 新窗口先发布 58dp：小面板可能在 showFromSession/showMessage 之前就已经显示，
        // 不能等 syncWindowHeight 才第一次写高度，否则它会和音乐岛同 y。
        DockBus.bigPanelHeightDp = HEIGHT_DP
        DockBus.musicLive = sessionStatePlaying()
        // 音乐重新展开：宿主接管时把真实角标/播放态推回宿主；本地承载不在这里重开，
        // 避免和下面 attachWindow 的垫底花抢同一层。
        if (IslandPrefs.hostInjected(context)) {
            FlowerCarrier.refresh(context, "音乐重新展开")
        }
        DockBus.onMediaLayoutChanged?.invoke()

        // 点胶囊主体（非按键）：跳进对应播放器；上滑回缩、左右滑关闭在手势里处理
        container.setOnClickListener {
            if (messageShowing && tapOnMessage) {
                IslandTapDiag.noteTouch(context, "消息主体", "TAP 主窗 container")
                messageTap?.invoke()
            } else if (!docked) {
                musicBodyTap("主窗 container")
            } else {
                IslandTapDiag.noteTouch(context, "音乐主体", "TAP 主窗但 docked=true，按既有口径不跳转")
            }
        }
        attachSwipeDismiss(container, p)

        DockBus.mediaDocked = false
        startTick()
        root = container
        // 建窗那一步只判了“能不能设半径”，真实行数这一刻才量得出来：
        // 立刻按行数重落一次，否则多行场景第一帧会闪一块整窗底色
        syncWindowBlurForRows(force = true)
        // 根承载也进同一张登记表：路由先看它，不再靠各调用处自己猜“大面板开没开”
        RowWindowRegistry.register(
            this, "大面板", "root",
            role = "BIG_PANEL", kind = "APP_API"
        ) { hide(keepMessage = false) }
        // carrier 要等 params/root 都赋值后再发布：以前这里在 params=p 之前调用，
        // carrierFrame() 拿不到矩形，宿主一直收到 0x0「大面板已收起」。
        // 材质回到系统模糊：模糊由窗口现算，跟画面同步，不需要在屏补拍快照
        GlassSnapshot.stopLive()
        // 行到这行才挂齐：材质各行自绘，不再需要量行高下发圆角区域；
        // 起一次泵只为兼容旧的诊断节奏（内部已是空转）
        startRegionPump()
        IslandTouchRegion.attach(container)
        stack = rootStack
        this.musicBlock = musicBlock
        messageRow = msgRow
        row = inner
        params = p
        // 这里不再提前 mirrorTick：此刻标题/滚动文本/按钮/封面都还没赋值，首帧快照会是空内容；
        // 由 show()/showFromSession() 渲染完成、行可见后统一 mirrorTick。
        publishCarrierState()
        background = musicBlock.background as? GradientDrawable
        progressBar = seek
        artView = art
        titleScroll = title
        subScroll = sub
        buttonRow = rowButtons
        docked = false
        // 注意顺序：titleScroll/subScroll/buttonRow/flower 都是这之后才赋值的，
        // 材质刷新必须放在它们之后，否则首次构建时这三项还是 null，白底不会换深字，
        // 只有等下一次 ACTION_CONFIG 广播才会补——看起来就像「音乐行没修好」。
        refreshRowMaterials()
        // 下载行只在「用户自己把面板拉出来」时挂回（点花 / 手动展开）。
        // 新消息、换歌这类自动弹出不算：以前这里无条件挂回，下载行收起来以后
        // 随便来条消息就会把它一起带出来。
        // 用户点花 / 点胶囊盒（2.5 秒内）也算用户展开：这条路上的展开不经过 undock，
        // userExpanded 不一定是 true，以前就出现「收起下载行后点胶囊盒，下载行不回来」。
        val userOpen = userExpanded || (
            DockBus.userOpenAt > 0L &&
                android.os.SystemClock.uptimeMillis() - DockBus.userOpenAt < 2500L
            )
        if (userOpen) {
            restoreDownloadIfPending()
        } else if (downloadSuppressed && downloadContent != null) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "下载行", "MediaIslandView",
                "自动弹出，不挂回下载行（等用户手动展开）"
            )
        }

        // 不再等快照：真模糊是系统现算的，跟画面同步；兜底路径直接纯色，也没有可等的东西
        startEnterAnimation(container, p, inner, snapshot, onEntered)
        container.post { persistLandscapeScene("建窗后") }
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
    private var enterStartDebounce: Runnable? = null

    private fun scheduleEnterStart(start: (Long) -> Unit) {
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
    private val enterGuard: Runnable = object : Runnable {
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

    private var enterTargetX = 0
    private var enterGuardRetry = 0

    private fun armEnterGuard(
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
    private fun syncSplitWindowX() {
        val x = params?.x ?: return
        splitWins.forEach {
            if (it.selfEntering) return@forEach
            runCatching { it.setWindowX(x) }
        }
    }

    /**
     * 入场期的横向跟随循环：每帧抄一次主窗 p.x 给拆窗。
     * 不能只挂在入场动画的 onFrame 上 —— 那条回调一旦被取消/没跑到（日志里
     * 「入场闸门 bigCapsuleEntering 超时强制放行」就是它没跑完），拆窗就永远停在
     * 建窗那一刻的 x=-1080 上：槽位对、窗也在，就是看不见。
     */
    private val splitXSync: Runnable = object : Runnable {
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
    private var xSyncLeft = 0

    /** dev-1022：转屏/改宽度后，拆窗宽度也跟主窗当前值对齐（同宽直接跳过） */
    private fun syncSplitWindowWidth() {
        val width = params?.width ?: return
        splitWins.forEach {
            if (it.selfEntering) return@forEach
            runCatching { it.setWindowWidth(width) }
        }
    }

    private fun syncSplitWindowAlpha() {
        val base = windowBaseAlpha
        splitWins.forEach { w ->
            if (w.selfEntering) return@forEach
            runCatching { w.setAlpha(base) }
        }
    }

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
    private var yieldSettledAt = 0L

    /** 大胶囊整块高度（px）：行数 × 58dp + 行间距，给让位闸门算时间量 */
    private fun bigHeightPx(): Int {
        val n = panelRows().size.coerceAtLeast(1)
        return dp(n * CapsuleSwipe.ROW_H_DP + (n - 1) * CapsuleSwipe.ROW_GAP_DP)
    }

    private fun clearPendingEnter() {
        pendingEnterStart = null
        pendingEnterBatch = -1L
        pendingEnterView = null
        handler.removeCallbacks(enterWatchdog)
    }

    /** 主窗起跑：收批期间停在屏外的拆窗按各自序号放行 */
    private fun flushPendingSplitEnters() {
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
    private fun dropPendingSplitEnters() {
        if (pendingSplitEnters.isEmpty()) return
        pendingSplitEnters.clear()
    }

    /** 没人放行也不能让大胶囊一直停在屏外 */
    private val enterWatchdog: Runnable = object : Runnable {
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
    private fun fadeOutPanel(view: View, p: WindowManager.LayoutParams, onEnd: () -> Unit) {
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
                        IslandTapDiag.recordEvent(
                            context, "RENDER", "大胶囊面板", "MediaIslandView",
                            "会话渲染异常（点花）：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
                        )
                    }
                }
            }
            // 「音乐岛收起」和「还在放」是两件事：暂停/停止时收起不该留一颗唱片。
            // 只有真的在播才把播放器算作「收在花里」，否则花上只剩消息（角标/图标环）。
            val stillPlaying = sessionStatePlaying()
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
    private fun exitRowsThenFinish(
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
    private fun resolveRowAt(rawY: Float): Pair<View?, Int> {
        val rows = ArrayList<Pair<View, Int>>(5)
        callRow?.takeIf { callShowing }?.let { rows.add(it to EXTRA_CALL) }
        musicBlock?.takeIf { it.visibility == View.VISIBLE }?.let { rows.add(it to EXTRA_NONE) }
        downloadRow?.takeIf { downloadShowing }?.let { rows.add(it to EXTRA_DOWNLOAD) }
        messageRow?.takeIf { messageShowing }?.let { rows.add(it to EXTRA_NONE) }
        navRow?.takeIf { navShowing }?.let { rows.add(it to EXTRA_NAV) }
        val st = stack ?: return null to EXTRA_NONE
        if (rows.isEmpty()) return null to EXTRA_NONE
        val loc = IntArray(2)
        st.getLocationOnScreen(loc)
        val rowH = dp(HEIGHT_DP).toFloat()
        val step = rowH + dp(gapDp()).toFloat()
        var best: View? = null
        var bestTap = EXTRA_NONE
        var bestDist = Float.MAX_VALUE
        rows.forEachIndexed { i, (row, tap) ->
            // 行自己还在做入场/补位位移时把它算进来，但只用 translationY，不用旧 top
            val top = loc[1] + i * step + row.translationY
            val d = when {
                rawY < top -> top - rawY
                rawY > top + rowH -> rawY - (top + rowH)
                else -> 0f
            }
            if (d < bestDist) {
                bestDist = d
                best = row
                bestTap = tap
            }
        }
        // 离得再远（超过一整行）就不算命中：留给窗口拖拽，别硬塞给某一行
        if (best == null || bestDist > rowH) return null to EXTRA_NONE
        return best to bestTap
    }

    /**
     * 这一行是否独占主窗（独占时横滑 / 上滑要连窗体一起跟手，否则只平移行内容会留下空背景板）。
     * 消息行在自己的 [CapsuleRowWindow] 里，不走这里。
     */
    private fun rowOwnsWindow(row: View?): Boolean {
        row ?: return false
        val mainRows = visibleRowList()
        return mainRows.size == 1 && mainRows[0] === row
    }

    /** 这一行是否已经拆进自己的独立窗（不占主窗手势/窗体） */
    private fun isSplitRow(row: View?): Boolean =
        splitSlots.any { it.row === row && it.win != null }

    /**
     * 行级动画的窗体同步：独占窗的行把每帧位移 / 透明度推给所属窗体；
     * 共用主窗的行返回 null，窗体不能跟着某一行飞。
     *
     * 注意这里是**二选一**：位移要么给窗、要么给 View。以前两处都写，
     * 窗移到 base+tx、行在窗里又偏 tx，实际是两倍位移；自绘材质挂在行上之后，
     * 「窗带着行整体走」才是一次干净的位移，行自己的 translation 必须归零。
     */
    private fun rowWindowSync(row: View?): CapsuleAnimator.RowWindowSync? {
        row ?: return null
        val p = params ?: return null
        val splitWin = splitSlots.firstOrNull { it.row === row }?.win
        if (splitWin != null) {
            return CapsuleAnimator.RowWindowSync { tx, ty, a ->
                row.translationX = 0f
                row.translationY = 0f
                row.alpha = 1f
                resetFollowAlpha()
                splitWin.follow(tx, ty, a)
            }
        }
        if (rowOwnsWindow(row)) {
            val baseX = p.x
            val baseY = p.y
            return CapsuleAnimator.RowWindowSync { tx, ty, a ->
                row.translationX = 0f
                row.translationY = 0f
                row.alpha = 1f
                // 跟手阶段根 View 的 alpha 被压低过；同步一旦接管，透明度只由窗口承担，
                // 否则 View 和窗口两层各压一次，第一帧会先暗一截
                resetFollowAlpha()
                p.x = (baseX + tx).toInt()
                p.y = (baseY + ty).toInt()
                // 窗自身的静止透明度（横屏视频 30%）要乘进来：直接写 a 会让暗窗在动画第一帧跳亮
                p.alpha = (windowBaseAlpha * a).coerceIn(0f, 1f)
                // 音乐行离场动画：消息独立窗不跟着音乐一起上浮淡出
                root?.let { runCatching { relayout(it, p, followSplit = false) } }
            }
        }
        return null
    }

    private fun attachSwipeDismiss(container: View, p: WindowManager.LayoutParams) {
        val density = context.resources.displayMetrics.density
        val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        // 横/竖、是否越过 slop、过没过门槛统一走大胶囊状态机；宿主只保留行归属和业务回调
        // 门槛和其它两处（拆窗行 / 小面板行）保持同一个值：以前主窗用 slop×0.5，
        // 拆出去的行用整 slop，同一组 4 条行「主窗那行轻轻一碰就跟着走、拆出去的要拖更远」。
        val gesture = BigCapsuleGesture(density, touchSlop.toFloat(), touchSlop.toFloat())
        var gestureRow: View? = null
        var gestureDownAt = 0L
        var extraTap = EXTRA_NONE
        var dragStartY = 0
        var dragStartX = 0
        var windowFollow = false
        var windowSpringing = false
        var dismissed = false
        // dev-842：多指/换手时不能拿别的手指的坐标判滑动；主指针抬起即作废本轮手势
        var abortedByPointer = false
        var moveLogged = false
        // dev-1007：拖动跟手按 VSYNC 合并，一帧最多提交一次窗口位移/全行玻璃重绘
        val moveCoalescer = VsyncCoalescer()
        var moveEventCount = 0

        container.setOnTouchListener { v, event ->
            // 消息独立窗刚被上滑收掉：同一根手指的剩余事件会被系统重新分发到这里，
            // 变成一个全新的 DOWN。不吞掉就会「顺手把音乐岛也上滑带走」。
            if (swallowGesture) {
                if (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    swallowGesture = false
                }
                return@setOnTouchListener true
            }
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                SystemClock.uptimeMillis() - splitSwipeGuardAt < SPLIT_SWIPE_GUARD_MS
            ) {
                swallowGesture = true
                IslandTapDiag.recordEvent(
                    context, "GUARD", "大胶囊面板", "MediaIslandView",
                    "拆窗滑走后的幽灵手势已吞掉 ${SystemClock.uptimeMillis() - splitSwipeGuardAt}ms"
                )
                return@setOnTouchListener true
            }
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
                    // 命中按槽位算：不信行自己的 top/bottom（整窗改高那几帧它们是旧值）
                    val (hitRow, hitTap) = resolveRowAt(event.rawY)
                    extraTap = hitTap
                    // 离所有行都远（比如按在整窗上方那条留白）：仍然归音乐行，
                    // 这样整窗拖拽/上滑的手感不会被"按空"打断；但不动任何附加行的业务
                    gestureRow = hitRow
                        ?: musicBlock?.takeIf { it.visibility == View.VISIBLE }
                    tapOnMessage = hitRow != null && hitRow === messageRow && messageShowing
                    if (hitRow == null && event.rawY > 0f) {
                        // 落点离所有行都远：等会儿窗口拖拽接手，先把这条记下来
                        IslandTapDiag.recordEvent(
                            context, "HIT", "大胶囊面板", "MediaIslandView",
                            "落点不在任何行 y=${event.rawY.toInt()} 行数=${panelRows().size}"
                        )
                    }
                    val row = gestureRow
                    if (row == null || row.visibility != View.VISIBLE) {
                        gestureRow = null
                        extraTap = EXTRA_NONE
                        return@setOnTouchListener false
                    }
                    // 展开动画没跑完就上手：直接落到最终尺寸，别让手势和缩放打架
                    if (enterAnimator?.isRunning == true) {
                        IslandTapDiag.recordEvent(
                            context, "ENTRY", "大胶囊", "MediaIslandView",
                            "入场被手指打断 x=${p.x} 目标=${layoutX(lastSnapshot.xDp)}"
                        )
                    }
                    enterAnimator?.cancel()
                    enterContentView?.alpha = 1f
                    v.scaleX = 1f
                    v.scaleY = 1f
                    v.alpha = 1f
                    row.animate().cancel()
                    row.alpha = 1f
                    row.translationX = 0f
                    row.translationY = 0f
                    gesture.down(event)
                    abortedByPointer = false
                    moveLogged = false
                    moveCoalescer.cancel()
                    moveCoalescer.resetStats()
                    moveEventCount = 0
                    gestureDownAt = SystemClock.uptimeMillis()
                    gestureActive = true
                    dragStartY = p.y
                    dragStartX = p.x
                    windowFollow = rowOwnsWindow(row)
                    windowSpringing = false
                    dismissed = false
                    // 按住任意胶囊都让整组暂停：消息胶囊也不能先收
                    capsuleTouchDown()
                    DockBus.panelGroupDrag?.invoke(0)
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "大胶囊面板", "MediaIslandView",
                        "DOWN row=${gestureRow?.javaClass?.simpleName} msg=$tapOnMessage winFollow=$windowFollow"
                    )
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abortedByPointer) return@setOnTouchListener true
                    val row = gestureRow ?: return@setOnTouchListener true
                    val dx = gesture.dx(event)
                    val dy = gesture.dy(event)
                    if (gesture.move(event)) {
                        animator?.cancel()
                        if (!moveLogged) {
                            moveLogged = true
                            IslandTapDiag.recordEvent(
                                context, "TOUCH", "大胶囊面板", "MediaIslandView",
                                "MOVE起手 raw=(${event.rawX.toInt()},${event.rawY.toInt()}) " +
                                    "dx=${dx.toInt()} dy=${dy.toInt()} 指=${event.pointerCount} " +
                                    "t=${SystemClock.uptimeMillis() - gestureDownAt}ms"
                            )
                        }
                    } else {
                        return@setOnTouchListener true
                    }
                    moveEventCount++
                    if (gesture.horizontal) {
                        // 横向：独占窗体时连窗一起跟手（背景板不会留在原地）；否则只平移行内容。
                        // 淡出口径和小面板一致（160dp 参照、最多淡 0.5）。
                        if (windowFollow) {
                            val targetX = (dragStartX + dx).toInt()
                            val targetA = (windowBaseAlpha * RowGesture.followAlpha(true, density, dx))
                                .coerceIn(0f, 1f)
                            moveCoalescer.schedule {
                                if (p.x == targetX && p.alpha == targetA) return@schedule
                                p.x = targetX
                                root?.translationX = 0f
                                // 跟手淡出压在窗口这一层（和拆窗行、小面板同一份 RowGesture）：
                                // 以前只写 root.alpha，壳和磨砂纹丝不动，看着就是「没淡出」。
                                p.alpha = targetA
                                runCatching { relayout(v, p) }
                            }
                        } else {
                            row.translationX = dx
                            row.alpha = CapsuleSwipe.horizontalAlpha(density, dx)
                        }
                    } else if (gesture.vertical) {
                        if (dy < 0f) {
                            // 上滑：独占窗体时连窗一起上浮；否则只让被按住的那一行自己跟手，
                            // 窗口不动，另一行完全不受影响。动画口径同小面板的 fadePanelUp。
                            val upDy = CapsuleSwipe.upOffset(dy)
                            if (windowFollow) {
                                // dev-883：上划位移套 0.7 阻尼，和下划同速，避免每帧大幅位移时折射发卡
                                val targetY = (dragStartY + upDy).toInt()
                                val targetA = windowBaseAlpha
                                moveCoalescer.schedule {
                                    if (p.y == targetY && p.alpha == targetA) return@schedule
                                    p.y = targetY
                                    root?.translationY = 0f
                                    // dev-884：上拽不压窗口 alpha。系统窗级模糊在 Flyme 上不跟着窗口 alpha
                                    // 淡出，压 alpha 会让内容/折射先淡没、只剩一层磨砂，看起来就是折射掉帧消失；
                                    // 保持窗全亮，玻璃折射一直显示，松手过门槛再整窗摘掉。
                                    p.alpha = targetA
                                    // 上滑音乐岛时消息独立窗原地不动，不被一起带上浮
                                    runCatching { relayout(v, p, followSplit = false) }
                                }
                            } else {
                                if (p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                    DockBus.panelGroupRelease?.invoke()
                                } else if (DockBus.panelGroupDrag != null) {
                                    // 只是把面板的基础位置记下来（偏移 0），松手时按新目标收尾
                                    DockBus.panelGroupDrag?.invoke(0)
                                }
                                moveCoalescer.schedule {
                                    if (row.translationY == upDy && row.alpha == 1f) return@schedule
                                    row.translationY = upDy
                                    row.alpha = 1f
                                    // 共窗行上划：行在窗内平移不会自动重画窗背景玻璃，必须主动重采样，
                                    // 否则折射停在原地，跟手一卡一卡的
                                    invalidateRowGlass()
                                }
                            }
                        } else {
                            // 下划：拖整扇窗口（和小面板同一套），0.7 阻尼；
                            // 同时把偏移同步给在屏的小面板，大小胶囊一起下移。
                            val targetY = (dragStartY + CapsuleSwipe.downOffset(dy)).toInt()
                            moveCoalescer.schedule {
                                if (p.y != targetY) {
                                    p.y = targetY
                                    runCatching { relayout(v, p) }
                                }
                                DockBus.panelGroupDrag?.invoke(targetY - dragStartY)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "大胶囊面板", "MediaIslandView",
                        "POINTER_DOWN 多指=${event.pointerCount} 主id=${gesture.pointerId}（忽略）"
                    )
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upId = event.getPointerId(event.actionIndex)
                    if (upId == gesture.pointerId) {
                        // dev-842：按下那根手指先抬起 → 这一轮手势作废。
                        // 以前 pointer 0 变成剩下那根手指，dx/dy 跳几百像素被当成上滑→收起。
                        abortedByPointer = true
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", "大胶囊面板", "MediaIslandView",
                            "POINTER_UP 主指针抬起→手势作废 剩${event.pointerCount - 1}指 " +
                                "moved=${gesture.moved} d=${gesture.dx(event).toInt()},${gesture.dy(event).toInt()}"
                        )
                        moveCoalescer.flush()
                        capsuleTouchUp()
                        val row = gestureRow
                        if (gesture.moved && row != null) {
                            if (windowFollow && !(isSplitRow(row))) {
                                springWindowFollowBack(p, v, dragStartX, dragStartY, horizontal = gesture.horizontal)
                                windowSpringing = true
                            } else if (gesture.horizontal) {
                                springRowBackX(row)
                            } else if (gesture.vertical) {
                                springRowBack(row)
                            }
                        }
                        if (windowFollow && !dismissed && !windowSpringing &&
                            row?.visibility == View.VISIBLE
                        ) {
                            resetWindowFollow(root, p, dragStartX, dragStartY)
                        }
                        DockBus.panelGroupRelease?.invoke()
                        gestureRow = null
                        tapOnMessage = false
                        extraTap = EXTRA_NONE
                        gestureActive = false
                    } else {
                        IslandTapDiag.recordEvent(
                            context, "TOUCH", "大胶囊面板", "MediaIslandView",
                            "POINTER_UP 副指抬起 id=$upId（忽略）"
                        )
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (abortedByPointer) {
                        // 主指针那一下已经作废并收过尾：剩下的 UP 只清标记，不判 TAP 也不判 SWIPE
                        abortedByPointer = false
                        gestureActive = false
                        moveCoalescer.cancel()
                        return@setOnTouchListener true
                    }
                    // 手离开：先把最后一帧跟手位置提交，再走回弹/划走判定和日志
                    moveCoalescer.flush()
                    if (moveEventCount > 0) {
                        IslandTapDiag.recordEvent(
                            context, "PERF", "大胶囊拖动", "MediaIslandView",
                            "触点=$moveEventCount 提交帧=${moveCoalescer.appliedCount} " +
                                "最大帧隔=${moveCoalescer.maxIntervalMs}ms " +
                                "耗时=${SystemClock.uptimeMillis() - gestureDownAt}ms"
                        )
                    }
                    // 手离开：不管有没有进入滑动态、窗口还在不在，都要解除整组暂停并重数；
                    // 之前滑走分支漏了这一步，paused 会一直留在 true，之后音乐岛再也不自动收
                    capsuleTouchUp()
                    // 字段尽量短：这条日志太长会被系统按宽度截断，dx/dy 正好落在被截的位置上
                    IslandTapDiag.recordEvent(
                        context, "TOUCH", "大胶囊面板", "MediaIslandView",
                        "UP ${gestureRow?.javaClass?.simpleName} mv=${if (gesture.moved) 1 else 0} " +
                            "d=${gesture.dx(event).toInt()},${gesture.dy(event).toInt()} " +
                            "门=${CapsuleSwipe.horizontalDismissPx(density).toInt()}/" +
                            "${CapsuleSwipe.upDismissPx(density).toInt()} " +
                            "向=${if (gesture.horizontal) "横" else if (gesture.vertical) "竖" else "无"} " +
                            "t=${SystemClock.uptimeMillis() - gestureDownAt}ms" +
                            if (event.pointerCount > 1) " 指=${event.pointerCount}" else ""
                    )
                    val row = gestureRow
                    val onMessage = tapOnMessage
                    val cancel = event.actionMasked == MotionEvent.ACTION_CANCEL
                    if (gesture.moved) {
                        val dx = gesture.dx(event)
                        val dy = gesture.dy(event)
                        if (!swipeEnabled || row == null) {
                            springRowBack(row)
                            springWindowBack(p, v, dragStartY)
                        } else if (gesture.horizontal && extraTap != EXTRA_NONE) {
                            // 下载行 / 通话行：过 96dp 后**原地淡出**（不做右出位移），
                            // 且只收行 —— 不挂断、不取消下载（用户口径 12-07）。
                            if (gesture.horizontalReached(event)) {
                                dismissed = true
                                // **必须当场把行类型抓成常量**：动画要跑 230ms，跑完才改业务，
                                // 而下面几行就把 extraTap 清成 NONE 了。以前这个 lambda 读的是可变变量，
                                // 到点看见 NONE 就落进 else —— 于是「横滑通话」变成「取消下载」。
                                val tapNow = extraTap
                                fadeRowOutInPlace(row) {
                                    when (tapNow) {
                                        EXTRA_CALL -> hideCall("横滑收起")
                                        EXTRA_NAV -> hideNav("横滑收起")
                                        EXTRA_DOWNLOAD -> hideDownload("横滑收起", keep = true)
                                        else -> IslandTapDiag.recordEvent(
                                            context, "SWIPE", "大胶囊面板", "MediaIslandView",
                                            "横滑淡出但没有行类型，未改任何业务"
                                        )
                                    }
                                }
                            } else {
                                // 没到临界点：横向回弹。窗跟过手就整窗平滑回去，
                                // 只动行会让窗停在半路（行在窗内归零、窗还在偏移位）
                                if (windowFollow && !(isSplitRow(row))) {
                                    springWindowFollowBack(p, v, dragStartX, dragStartY)
                                    windowSpringing = true
                                } else {
                                    springRowBackX(row)
                                }
                            }
                            extraTap = EXTRA_NONE
                        } else if (gesture.horizontal) {
                            if (gesture.horizontalReached(event)) {
                                if (!(onMessage && messageShowing)) {
                                    // 音乐行横滑 = 暂停并只收音乐行；先改状态再让它飞出去，
                                    // 免得动画期间行内容被下一次会话刷新成新歌
                                    markPausedAway("音乐行主窗横滑")
                                }
                                // 原地淡出（用户口径 12-07：手势一律淡出，不接右出）
                                dismissed = true
                                fadeRowOutInPlace(row) {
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
                                // 没到临界点：横向回弹（跟过手的整窗回，别把窗留在半路）
                                if (windowFollow && !(isSplitRow(row))) {
                                    springWindowFollowBack(p, v, dragStartX, dragStartY)
                                    windowSpringing = true
                                } else {
                                    springRowBackX(row)
                                }
                            }
                        } else if (dy < 0f && extraTap == EXTRA_DOWNLOAD) {
                            // 下载行上滑：过阈值上浮淡出收起，没过阈值平滑回位；
                            // 动画口径和音乐/消息行的上滑完全一致（fadeUpRow + 统一门槛）
                            if (!cancel && gesture.upReached(event)) {
                                if (p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                }
                                rowFlyAnimator?.cancel()
                                dismissed = true
                                leavingRows.add(row)
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat()
                                ) {
                                    rowFlyAnimator = null
                                    leavingRows.remove(row)
                                    // 上浮淡出已经把这一行（独占时整扇窗）带到 0：
                                    // 接下来 hide() 只负责摘窗，别再补一次整窗右出
                                    exitAnimatedBeforeHide = true
                                    hideDownload("上滑收起", keep = true)
                                }
                                rowFlyAnimator?.start()
                            } else {
                                springRowBack(row)
                            }
                        } else if (dy < 0f && extraTap != EXTRA_NONE) {
                            // 通话行上滑 = 收起整块胶囊，但**绝不挂断**（挂断只有红钮和横滑）。
                            // 以前这里一律回弹：用户上滑了 287px、早就过了 121px 门槛，屏幕纹丝不动，
                            // 就是「电话胶囊上划无法收起」。导航行没有这个诉求，仍然只回弹。
                            if (extraTap == EXTRA_CALL && !cancel && gesture.upReached(event)) {
                                if (!windowFollow && p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                }
                                dismissed = true
                                IslandTapDiag.recordEvent(
                                    context, "SWIPE", "通话行", "MediaIslandView",
                                    "上滑收起通话行（不挂断）dy=${dy.toInt()}"
                                )
                                rowFlyAnimator?.cancel()
                                leavingRows.add(row)
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat()
                                ) {
                                    rowFlyAnimator = null
                                    leavingRows.remove(row)
                                    exitAnimatedBeforeHide = true
                                    hideCall("上滑收起")
                                }
                                rowFlyAnimator?.start()
                            } else {
                                springRowBack(row)
                            }
                        } else if (dy < 0f) {
                            // 上滑：两行各自划走。动画同小面板 fadePanelUp（再上浮 28dp + 淡出），
                            // 但没有回弹——过阈值就走，不过阈值直接归位。
                            if (!cancel && gesture.upReached(event)) {
                                // 窗正跟着手指上移时**绝对不能拉回起点**：
                                // 手指把窗推上去、松手瞬间瞬移回原位、再重新上浮一遍，
                                // 观感就是「二次上划」。跟手时就从当前位置接着上浮。
                                if (!windowFollow && p.y != dragStartY) {
                                    p.y = dragStartY
                                    resetFollowAlpha()
                                    runCatching { relayout(v, p) }
                                }
                                // dev-884：上拽跟手期间不再压窗口 alpha；过门槛后的上浮淡出也只淡行内容，
                                // 不把整窗连玻璃/折射一起淡掉（Flyme 的窗级模糊会残留在原位变成一层磨砂）。
                                val fromA = 1f
                                rowFlyAnimator?.cancel()
                                dismissed = true
                                leavingRows.add(row)
                                rowFlyAnimator = CapsuleAnimator.fadeUpRow(
                                    row, dp(28).toFloat(), fromAlpha = fromA, sync = null
                                ) {
                                    rowFlyAnimator = null
                                    leavingRows.remove(row)
                                    exitAnimatedBeforeHide = true
                                    if (onMessage && messageShowing) {
                                        hideMessage("上滑")
                                    } else if (messageShowing) {
                                        hideMusicOnly("上滑", manual = true)
                                    } else {
                                        // 这一行就是整窗：上浮淡出已经把内容带没了，
                                        // 窗 alpha 先归零，collapse 里就不会再整窗淡第二遍
                                        params?.let { it.alpha = 0f }
                                        collapse()
                                    }
                                }
                                rowFlyAnimator?.start()
                            } else {
                                // 没过阈值：和面板 springPanelBack 同一条 140ms 平滑归位。
                                // 窗跟过手就整窗回（只动行会让窗停在半空，看着像卡住）
                                if (windowFollow && !(isSplitRow(row))) {
                                    springWindowFollowBack(p, v, dragStartX, dragStartY, horizontal = false)
                                    windowSpringing = true
                                } else {
                                    springRowBack(row)
                                }
                            }
                        } else {
                            // 下划：整窗跟手过，松手必须回弹到拖拽起点。
                            // 之前这段被上滑分支吞掉了，p.y 停在手指离开的位置不动。
                            springWindowBack(p, v, dragStartY)
                        }
                        // 独占窗体且没划走：手势挪过的窗体几何落回起点（划走的交给离场回调撤窗）。
                        // 已经在走整窗回弹时不要重复硬落位，否则会和回弹动画打架、停在半路
                        if (windowFollow && !dismissed && !windowSpringing &&
                            row?.visibility == View.VISIBLE
                        ) {
                            resetWindowFollow(root, p, dragStartX, dragStartY)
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

    /** 横向划到整屏外：和小面板 swipeOutPill 同一条右出曲线，结束后删/收 */
    /**
     * 横滑收起：**原地淡出**，不做右出位移。
     *
     * 用户口径（12-07）：所有胶囊的左右划 / 上划都是淡出效果，不接右出动画；
     * 右出（230ms + 60ms 错峰）只留给整组自动收起。
     * 用 fadeUpRow 时把上浮距离传 0：曲线、时长、窗级同步和上滑那条完全同源。
     */
    private fun fadeRowOutInPlace(row: View?, then: () -> Unit) {
        rowFlyAnimator?.cancel()
        if (row == null) {
            then()
            return
        }
        val sync = rowWindowSync(row)
        val splitWin = splitSlots.firstOrNull { it.row === row }?.win
        val mainWindowFollowed = sync != null && splitWin == null
        // 透明度接松手那一刻的真实值：
        // ・拆窗行：当前透明度在行自身（行先跟手变淡）或窗上，取 row.alpha；
        // ・独占主窗：跟手淡出压在 params.alpha（已乘 windowBaseAlpha，视频守护时为 30%），
        //   传给 fadeUpRow 前要除掉基准透明度，避免同步契约再乘一次变成 0.3²；
        // ・共窗行：sync 为空，直接取 row.alpha。
        val fromA = when {
            splitWin != null -> row.alpha.coerceIn(0f, 1f)
            mainWindowFollowed -> ((params?.alpha ?: windowBaseAlpha) /
                windowBaseAlpha.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
            else -> row.alpha.coerceIn(0f, 1f)
        }
        rowFlyAnimator = CapsuleAnimator.fadeUpRow(
            row, 0f, fromAlpha = fromA, sync = sync
        ) {
            row.visibility = View.GONE
            rowFlyAnimator = null
            if (mainWindowFollowed) {
                // 主窗被这行带着挪过：把几何和透明度拉回静止态，
                // 否则后面补位上来的行会落在一枚透明的窗里
                params?.let { pp ->
                    pp.x = layoutX(lastSnapshot.xDp)
                    pp.y = restY(lastSnapshot.yDp)
                    pp.alpha = windowBaseAlpha
                    root?.alpha = 1f
                    root?.let { r -> runCatching { relayout(r, pp, followSplit = false) } }
                }
            }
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
        rowFlyAnimator = CapsuleAnimator.rowSwipeBack(
            row, sync = rowWindowSync(row)
        ) {
            rowFlyAnimator = null
        }
        rowFlyAnimator?.start()
    }

    /**
     * 实况条数变了（导航实况出现 / 被撤 / 外卖来了）：把窗口整体挪到新的落位。
     * 用 shiftY 走 190ms，不能瞬移——状态栏那条卡是渐入的，硬跳会像闪了一下。
     */
    /** 时间链：上一次真正落到的 y。只有变了才写一条，避免每帧刷屏 */
    private var lastLandY = Int.MIN_VALUE

    /** 记一条「胶囊真的挪到哪了」——探测/判决/采用/落位四段靠它对时间 */
    private fun noteLand(y: Int) {
        if (y == lastLandY) return
        lastLandY = y
        IslandTapDiag.recordEvent(
            context, "落位", "y=$y", "MediaIslandView", "采用 ${LiveReserve.px(context)}px"
        )
    }

    /** 时间链：让位回调被打断时记一条——「判了但没落地」全靠它解释 */
    private var lastSkipAt = 0L
    private var lastSkipWhy = ""

    private fun skipReflow(why: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (why == lastSkipWhy && now - lastSkipAt < 2000L) return
        lastSkipAt = now
        lastSkipWhy = why
        IslandTapDiag.recordEvent(
            context, "落位", "跳过", "MediaIslandView",
            "$why ｜让位 ${LiveReserve.px(context)}px"
        )
    }

    private fun reflowForLiveReserve() {
        val p = params ?: run { skipReflow("没有窗参（这局没建大胶囊窗）"); return }
        val v = root ?: run { skipReflow("没有根视图"); return }
        if (gestureActive) {
            pendingReflow = true
            skipReflow("手指还在屏幕上")
            return
        }
        pendingReflow = false
        val target = restY(lastSnapshot.yDp)
        // 宿主在画的时候这扇 App 窗是隐身的（mirrorTick 无条件隐身），
        // 给它做 190ms 动画没有任何观感价值，却制造了一个 230ms 的窗口期：
        // 「动画跑完再推」这段时间里宿主的 model 还是旧 y，屏上就是
        // 实况已经展开、胶囊还压在上面（12-11 09:23 用户反馈的现象）。
        // 宿主画就一步到位，模型立刻等于目标值。
        if (mirrorArmed || mirrorMode) {
            reflowAnimator?.cancel()
            if (p.y != target) {
                p.y = target
                runCatching { relayout(v, p) }
            }
            mirrorTick()
            noteLand(target)
            IslandTapDiag.record(
                context,
                "实况让位 y=$target（实况 ${LiveReserve.rows} 位，宿主直落）"
            )
            return
        }
        if (p.y == target) return
        reflowAnimator?.cancel()
        val from = p.y
        reflowAnimator = CapsuleAnimator.shiftY(
            view = v,
            p = p,
            fromY = from,
            toY = target,
            // 这里刻意不每帧 mirrorTick。12-11 09:09 实测：每帧推一次，宿主跟着
            // carrierFrame 的 ±1~2px 浮动反复重排，屏上就是胶囊一直上下抖。
            // 只在动画跑完推一次，宿主一次性落到目标位。
            onFrame = { runCatching { relayout(v, p) } },
            onEnd = { noteLand(target) },
            durationMs = if (target < from) CapsuleSwipe.Y_BACK_MS else CapsuleSwipe.Y_SHIFT_MS
        )
        reflowAnimator?.start()
        // 动画跑完再推：这一拍的 p.y 已经是目标值，model 读它，宿主不会拿到中间态
        if (mirrorMode) handler.postDelayed({ runCatching { mirrorTick() } }, 230L)
        IslandTapDiag.record(
            context,
            "实况让位 y=$from → $target（实况 ${LiveReserve.rows} 位）"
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
        // 位置页现在是直接拖真实胶囊：配置一改就得按盘上的新值落位。
        // 以前这里读 lastSnapshot（上一次 show 那一刻的快照），页面上怎么拖这扇窗都不动。
        val snap = IslandPrefs.load(context)
        lastSnapshot = snap
        val target = restY(snap.yDp)
        val targetX = layoutX(snap.xDp)
        val targetW = windowWidth(snap)
        if (p.y != target) p.y = target
        if (p.x != targetX) p.x = targetX
        if (p.width != targetW) p.width = targetW
        applyStackWidth(snap)
        runCatching { relayout(v, p) }
        // dev-1022：转屏后主窗 p.x/p.width 已重算，拆窗的横向偏移和宽度也要同步（横屏 xDp=0）。
        syncSplitWindowX()
        syncSplitWindowWidth()
        // dev-1024：转屏后透明度基准与字色判定立即跟上（横屏 30% 白字）
        syncSceneAlpha()
        runCatching { GlassStyle.forgetAllTone() }
        runCatching { refreshRowMaterials() }
        // 注入开着时这扇 App 窗是隐身的，真正在屏上的是宿主那扇：配置一改必须把新几何
        // 推过去（mirrorModel 的 y/宽读的就是这里的 p 和 lastSnapshot），
        // 否则调整页里拖滑杆，屏上的胶囊一动不动（12-09「胶囊调整没有预览」）。
        mirrorTick()
        IslandTapDiag.record(context, "配置重排 y=$target x=$targetX 宽=$targetW")
        v.post { persistLandscapeScene("转屏重排后") }
    }

    /** 纵向没到阈值：整窗 y 与透明度回弹到拖拽起点，小面板由 groupRelease 一起回弹 */
    private fun springWindowBack(p: WindowManager.LayoutParams, v: View, toY: Int) {
        animator?.cancel()
        // 拖拽期间实况条数变了：回弹直接落到新落位，别先回旧位再挪一次
        val targetY = if (pendingReflow) restY(lastSnapshot.yDp) else toY
        resetFollowAlpha()
        animator = RowGesture.springWindow(
            window = dialog?.window,
            p = p,
            toX = p.x,
            toY = targetY,
            toAlpha = windowBaseAlpha,
            horizontal = false,
            onFrame = { runCatching { relayout(v, p) } }
        )
        animator?.start()
    }

    /**
     * 跟手淡出可能同时压过内容层和窗口层（老路径只压前者）：复位必须两层一起回，
     * 只回一层就留下「淡到一半回不去」。
     */
    private fun resetFollowAlpha() {
        root?.alpha = 1f
        params?.let { if (it.alpha != windowBaseAlpha) it.alpha = windowBaseAlpha }
    }

    /** 独占窗体手势没到临界点：把窗体 x/y、透明度一次性落回拖拽起点 */
    private fun resetWindowFollow(v: View?, p: WindowManager.LayoutParams, toX: Int, toY: Int) {
        if (p.x != toX) p.x = toX
        if (p.y != toY) p.y = toY
        // 跟手阶段窗口 alpha 可能被同步压过，回弹要连同透明度一起回到基准，否则会偏灰
        p.alpha = windowBaseAlpha
        v?.translationX = 0f
        v?.translationY = 0f
        v?.alpha = 1f
        runCatching { relayout(v, p) }
    }

    /**
     * 独占窗体没到临界点：窗带着行一起平滑回到拖拽起点（x / y / 透明度同时收）。
     *
     * 不能走 [springRowBack]：那条路把位移记在行上、窗口固定 base，
     * 而跟手阶段位移全在窗口上（行 translation 已归零），回弹会被算成「窗留在半空」，
     * 再被 [resetWindowFollow] 硬拉一次，观感就是卡在半路。
     */
    private fun springWindowFollowBack(
        p: WindowManager.LayoutParams,
        v: View,
        toX: Int,
        toY: Int,
        horizontal: Boolean = true
    ) {
        animator?.cancel()
        resetFollowAlpha()
        animator = RowGesture.springWindow(
            window = dialog?.window,
            p = p,
            toX = toX,
            toY = toY,
            toAlpha = windowBaseAlpha,
            horizontal = horizontal,
            onFrame = { runCatching { relayout(v, p) } }
        )
        animator?.start()
    }

    /** 上划没到阈值：这一行的 y 和透明度动画回原位（不再动整扇窗） */
    private fun resetRow(row: View?) {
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
        rowFlyAnimator = CapsuleAnimator.springBackRow(
            row, sync = rowWindowSync(row)
        ) { rowFlyAnimator = null }
        rowFlyAnimator?.start()
    }

    private fun musicBodyTap(source: String) {
        IslandTapDiag.noteTouch(
            context, "音乐主体",
            "TAP $source docked=$docked 横屏=${IslandLayout.isLandscape(context)} " +
                "pkg=$currentPkg ${musicWindowGeomShort()}"
        )
        if (!docked) launchApp()
    }

    private fun musicWindowGeomShort(): String = runCatching {
        splitWinOf(musicBlock)?.diag() ?: "主窗=${params?.let { "(${it.x},${it.y}) ${it.width}x${it.height}" } ?: "无"}"
    }.getOrDefault("几何读取失败")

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
                val art = artFrom(metadata)
                // 走 applyArt：同步 artKey / NowArt，避免回调直接贴图后缓存与画面脱节
                if (art != null) applyArt(art, currentPkg, allowIcon = false, source = "session-cb")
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
        val art = artFrom(meta)
        // 会话刚切歌时 metadata 可能是空的：这时保留上一首的标题，等回调补上，
        // 不要先写「正在播放」再改回来（就是「歌名闪一下变正在播放」的来源）
        val nExtras = lastNotification?.extras
        val notifTitle = nExtras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val notifText = nExtras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val notifArt = bitmapFromExtras(nExtras, Notification.EXTRA_LARGE_ICON)
            ?: bitmapFromExtras(nExtras, Notification.EXTRA_PICTURE)
        val artSource = when {
            art != null -> "session"
            notifArt != null -> "notif"
            NowArt.bitmap != null -> "nowart"
            else -> "icon"
        }
        applyArt(art ?: notifArt ?: NowArt.bitmap, pkg, allowIcon = artKey == null, source = artSource)
        // 会话元数据缺字段时用通知里的补（番茄畅听刚恢复时 metadata 常常是空的）
        val showTitle = title.ifBlank { notifTitle }
        val showArtist = artist.ifBlank { notifText }
        if (showTitle.isNotBlank()) titleScroll?.setContent(showTitle)
        if (showArtist.isNotBlank()) subScroll?.setContent(showArtist)
        ensureRowHasContent(pkg, showTitle, showArtist)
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
            // 通话这类常驻行在场：整块不撤，但音乐岛自己的回缩计时必须照常走完。
            // 以前这里直接 return，音乐就永远没有 deadline —— 通话在屏时音乐岛一直不收，
            // 用户说的「电话胶囊和音乐岛一起时，音乐岛收起时间不对」就是这个。
            if (musicRowVisible() && musicBlock?.let { !isLeaving(it) } == true) {
                if (CapsuleCountdown.firedSinceContent()) {
                    // 整组刚在 5s 到点（消息/下载/小面板已收），不能因为通话常驻又给音乐
                    // 重新排一轮 5s：那会让音乐从 5s 变成 10s，和「除通话外都 5s」冲突。
                    IslandTapDiag.recordEvent(
                        context, "HIDE", "音乐行", "MediaIslandView",
                        "整组已到点，常驻通话不再续音乐 5s"
                    )
                    hideMusicOnly("超时（整组已到点）", manual = false)
                } else {
                    CapsuleCountdown.showMusic({
                        // 到点只收音乐这一行：通话常驻不动，整块撤窗由 hideMusicOnly 内部判空处理
                        hideMusicOnly("超时", manual = false)
                    }, lastSnapshot.mediaCollapseMs)
                    IslandTapDiag.recordEvent(
                        context, "PAUSE", "大胶囊面板", "MediaIslandView",
                        "常驻行=${blockingLabels()}，整块不收，音乐单独计时 ${lastSnapshot.mediaCollapseMs}ms"
                    )
                }
            } else {
                IslandTapDiag.recordEvent(
                    context, "PAUSE", "大胶囊面板", "MediaIslandView",
                    "常驻行=${blockingLabels()}，不排回缩"
                )
            }
            return
        }
        // 消息行有自己的停留计时；消息在时一律不让音乐再另起一轮，
        // 否则音乐先到点会先收音乐、留 58dp，或把整组提前收掉。
        if (messageShowing) {
            if (musicRowVisible() && musicBlock?.let { !isLeaving(it) } == true) {
                if (CapsuleCountdown.isPending()) {
                    // 不重置 deadline，只把音乐挂到消息这一条停留 deadline 上；
                    // fire 时按音乐→下载→消息（是从上到下）依次收。
                    CapsuleCountdown.showMusicCompanion {
                        hideMusicOnly("超时（整组）", manual = false)
                    }
                    IslandTapDiag.recordEvent(
                        context, "PAUSE", "音乐计时", "MediaIslandView",
                        "消息行在，音乐挂到同一条停留 deadline，先收音乐再收消息"
                    )
                } else {
                    // 计时器刚被别处摘掉（兜底）：重新给音乐起一轮
                    CapsuleCountdown.showMusic({
                        hideMusicOnly("超时（整组）", manual = false)
                    }, lastSnapshot.mediaCollapseMs)
                    IslandTapDiag.recordEvent(
                        context, "PAUSE", "音乐计时", "MediaIslandView",
                        "消息行在但计时器不在，音乐单独补一轮 ${lastSnapshot.mediaCollapseMs}ms"
                    )
                }
            } else {
                CapsuleCountdown.hideMusic()
                IslandTapDiag.recordEvent(
                    context, "PAUSE", "音乐计时", "MediaIslandView",
                    "消息行在，音乐行不在，整组只按消息停留"
                )
            }
            return
        }
        // 手动点开也不再额外保 8 秒：与消息胶囊一样，点完从零数 3 秒
        userExpanded = false
        CapsuleCountdown.showMusic({
            // 到点只收音乐行，不整块带走还在的通话/下载/消息；整块撤走由
            // hideMusicOnly 内部判空处理（真没别的行了才撤窗）。
            // 这里不能再判 blocksAutoCollapse：通话在屏时那个判断会让音乐永远收不掉，
            // 而「别把通话一起带走」本来就已经由 hideMusicOnly 的 panelRows 判空保证了。
            hideMusicOnly("超时", manual = false)
        }, lastSnapshot.mediaCollapseMs)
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
        val d = lastSnapshot.mediaCollapseMs
        CapsuleCountdown.touchUp(d)
        // 和面板一致：松手后把同一个绝对 deadline 发给另一个进程，避免两边各数各的
        IslandBridge.capsuleTimer(
            context, IslandBridge.CAPSULE_EVENT_UP, d, true,
            CapsuleCountdown.deadlineFor(d)
        )
    }

    /**
     * 横滑音乐行：先暂停、关岛，并记下这次划走。
     * pause() 是异步的；这里 450ms 后补看一眼，真看到暂停才允许后续的 playing 被当成“重新播放”。
     */
    private fun markPausedAway(reason: String) {
        pausedAway = true
        pausedAwaySawPaused = false
        pausedAwayPkg = currentPkg
        lastPlayingSeen = false
        DockBus.musicLive = false
        runCatching { controller?.transportControls?.pause() }
        IslandTapDiag.recordEvent(
            context, "SWIPE", "音乐行", "MediaIslandView",
            "$reason=暂停并关岛 pausedAway=true"
        )
        handler.postDelayed({
            if (!pausedAway || pausedAwayPkg != currentPkg) return@postDelayed
            if (sessionStatePlaying()) {
                // 播放器还没真正暂停：再补一次，但绝不把 pausedAway 清掉。
                runCatching { controller?.transportControls?.pause() }
                IslandTapDiag.recordEvent(
                    context, "SWIPE", "音乐行", "MediaIslandView",
                    "划走后仍在播，补一次 pause；继续压住自动重建"
                )
            } else {
                pausedAwaySawPaused = true
                lastPlayingSeen = false
            }
        }, 450L)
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

    /** 视频场景：横屏按场景样式处理；竖屏视频守护仍可压暗（dev-1024） */
    private fun sceneDim(): Boolean =
        IslandLayout.isLandscape(context) ||
            (GameGuard.isSuppressed() && GameGuard.isVideoScene())

    /**
     * 窗口级静止透明度。
     * dev-1026 §19.183：横屏临时使用 1.0 做点击回归隔离；竖屏视频守护保留原 30%。
     */
    private fun windowRestAlpha(): Float =
        if (IslandLayout.isLandscape(context)) {
            IslandLayout.capsuleAlpha(context)
        } else if (GameGuard.isSuppressed() && GameGuard.isVideoScene()) {
            VIDEO_ALPHA
        } else {
            1f
        }

    /** 进出视频场景时窗口 alpha 跟上；同值时不动，避免每 500ms 白刷一次 layout */
    private fun syncSceneAlpha() {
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

    private fun startTick() {
        stopTick()
        val r = object : Runnable {
            override fun run() {
                updateProgress()
                syncSceneAlpha()
                syncRowToneIfNeeded()
                selfHealCountdown()
                tickHandler.postDelayed(this, 500L)
            }
        }
        tickRunnable = r
        tickHandler.post(r)
    }

    /**
     * 计时自愈：音乐行明明还在屏幕上，整组却一个到点动作都没有（消息行先把音乐计时撤掉、
     * 或收起入口在无窗时把动作清空），就会永久挂着不收 —— 诊断里那句
     * 「运行中 ｜ 没排计时」就是这个状态。每 2 秒查一次，缺了就补排一轮。
     */
    private fun selfHealCountdown() {
        if (docked || messageShowing || root == null) return
        if (!musicRowVisible()) return
        // 通话行常驻时整组本来就不回缩（设计如此），补排也只会被立刻 PAUSE 掉，
        // 之前每 2 秒刷一对 SCHED/PAUSE 把日志刷满，这里直接不补。
        if (callShowing) return
        if (CapsuleCountdown.isPaused() || CapsuleCountdown.isPending()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastCountdownCheckAt < 2000L) return
        lastCountdownCheckAt = now
        IslandTapDiag.recordEvent(
            context, "SCHED", "音乐计时", "MediaIslandView",
            "音乐行在但没排计时，自愈补排一轮"
        )
        scheduleAutoCollapse()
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
        // 控制器短暂丢失时不要当成「没在播」把图标怼回 ▶：那会让在播的胶囊显示成暂停键
        val c = controller ?: activeControllerFor(currentPkg)?.also { controller = it } ?: return
        updateButtonsState(c.playbackState?.state ?: PlaybackState.STATE_NONE)
    }

    private fun updateButtonsState(state: Int) {
        // 和 isPlayingNow() 同一口径：缓冲/连接中也是「在播」。
        // 以前这里只认 STATE_PLAYING，番茄畅听这类流式播放常年报 BUFFERING，
        // 结果就是声音在放、按钮却挂着 ▶（再点一下等于又发一次 play）。
        isPlaying = state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING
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
            when (controller?.playbackState?.state) {
                PlaybackState.STATE_PLAYING,
                PlaybackState.STATE_BUFFERING,
                PlaybackState.STATE_CONNECTING -> true
                else -> false
            }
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
            GlassStyle.registerToneBackground(
                this, darkColor = 0x14FFFFFF, lightColor = 0x1F000000, radiusPx = -1f
            )
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        IslandTapDiag.noteTouch(
                            context, "音乐键",
                            "DOWN kind=$kind raw=(${event.rawX.toInt()},${event.rawY.toInt()}) " +
                                "${musicWindowGeomShort()}"
                        )
                        capsuleTouchDown()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        IslandTapDiag.noteTouch(
                            context, "音乐键",
                            "${if (event.actionMasked == MotionEvent.ACTION_UP) "UP" else "CANCEL"} kind=$kind"
                        )
                        capsuleTouchUp()
                    }
                }
                false
            }
            setOnClickListener {
                val effective = if (kind == MediaIconButton.PLAY || kind == MediaIconButton.PAUSE) {
                    if (isPlaying) MediaIconButton.PAUSE else MediaIconButton.PLAY
                } else kind
                Log.d("DynamicIsland", "media button tapped: $effective ($label)")
                val stateBefore = controller?.playbackState?.state
                val actionsBefore = controller?.playbackState?.actions ?: 0L
                val ok = doTransport(effective)
                IslandTapDiag.recordEvent(
                    context, "CLICK", "音乐键", "MediaIslandView",
                    "kind=$effective label=$label transport=$ok pkg=$currentPkg " +
                        "state=$stateBefore actions=0x${java.lang.Long.toHexString(actionsBefore)} " +
                        "横屏=${IslandLayout.isLandscape(context)} ${musicWindowGeomShort()} " +
                        "按钮=${buttonRectsText()}"
                )
                IslandTapDiag.noteTouch(
                    context, "音乐键",
                    "CLICK kind=$effective transport=$ok pkg=$currentPkg state=$stateBefore " +
                        "actions=0x${java.lang.Long.toHexString(actionsBefore)}"
                )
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

    /**
     * 自绘文字也要跟玻璃走：浅底换深字、深底换白字。
     *
     * `GlassStyle.walkText` 只认 TextView，这层是 Canvas.drawText 画的，扫不到，
     * 所以在这里自己采一次背景亮度。跟着快照版本号走，1.5 秒兜底一次，
     * 不会每帧都去数像素。
     */
    var autoTone: Boolean = true

    private var toneAt = 0L
    private var toneEpoch = Int.MIN_VALUE

    private fun applyAutoTone() {
        if (!autoTone) return
        // dev-935/936：经典玻璃/磨砂/快照三开关全关时，胶囊纯黑底，自绘滚动字幕固定纯白
        if (GlassStyle.forceWhiteText(context)) {
            if (paint.color != Color.WHITE) {
                paint.color = Color.WHITE
                invalidate()
            }
            return
        }
        val epoch = GlassSnapshot.epoch
        val now = android.os.SystemClock.elapsedRealtime()
        if (epoch == toneEpoch && now - toneAt < 1500L) return
        toneEpoch = epoch
        toneAt = now
        if (width <= 0 || height <= 0) return
        // dev-925：跟 TextView 同一条口径 —— 所在行采样到的实际明暗优先（没有就用快照采样），
        // 状态栏信号只兜底；否则白图标状态栏会把浅色自定义胶囊的字/图标都压成白色。
        val light = GlassStyle.resolvedLightFor(this)
        val c = if (light) 0xFF101014.toInt() else 0xFFFFFFFF.toInt()
        if (paint.color != c) {
            paint.color = c
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        applyAutoTone()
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

    /** 底色是浅色时图标要反过来画成深色，不然白图标压白底看不见 */
    fun setInk(color: Int) {
        if (paint.color == color) return
        paint.color = color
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
        // 每帧按当前底色取墨色：浅底深笔画、深底白笔画。
        // dev-925：跟所在行 TextView 共用实际采样判定，不再只看配置/状态栏信号。
        paint.color = if (GlassStyle.resolvedLightFor(this)) Color.parseColor("#E6141416") else Color.WHITE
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
