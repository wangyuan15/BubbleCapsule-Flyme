package com.example.dynamicislandxposed

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.app.KeyguardManager
import android.app.WallpaperManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 实况胶囊有没有展开 —— 用无障碍的窗口表来判断。
 *
 * 为什么绕到这条路：
 * - SystemUI 进程的 `WindowManagerGlobal` 只能看自己的窗，实况卡片不在里面（dev-448 栏树历史全程没变化）；
 * - `dumpsys window windows` 在 Flyme 上被裁到只剩 `mAttrs`，连 `mFrame` 都不打（dev-455/456 实测）；
 * - `WindowInsets` 也不变，展开的卡片是浮在状态栏下面的，不撑状态栏。
 *
 * `AccessibilityService.getWindows()` 是系统级窗口列表，能拿到别进程的 overlay，
 * 而且只给 `getBoundsInScreen()`，不需要读节点内容。判据就是一条几何：
 * **有一扇窗够宽、贴顶、底边压过状态栏基线 16dp 以上 → 实况展开了**。
 *
 * 服务没开时 [LiveReserve.a11yReported] 一直是 false，让位退回旧的口径，不影响现有行为。
 */
class LiveWindowA11yService : AccessibilityService() {

    companion object {
        /** dev-1115：壁纸帧像素预算：约 500 万像素（1080×2400≈260 万，2K 壁纸≈500 万），只缩不放 */
        private const val MAX_WP_PIXELS = 5_000_000L

        /** 服务活着 = 可以拿整屏截图（`canTakeScreenshot`），这是唯一的「实时背景」来源 */
        @Volatile
        var alive = false
            private set

        @Volatile
        private var inst: LiveWindowA11yService? = null

        @Volatile
        var shotError = ""
            private set

        @Volatile
        var shotCount = 0L
            private set

        @Volatile
        var lastShotAt = 0L
            private set

        /** 窗口表里认出来的「胶囊窗」矩形（App 进程截屏时用来把它们从背景里抹掉） */
        val capsuleRects: List<Rect> get() = A11yWindows.capsuleRects

        val appWindowId: Int get() = A11yWindows.appWindowId
        val appWindowBounds: Rect? get() = A11yWindows.appWindowBounds
        val appWindowPkg: String get() = A11yWindows.appWindowPkg

        /** 这一拍是靠「只截应用窗」还是「整屏 + 抹自己」拿到的，进诊断 */
        @Volatile
        var lastGrabMode = "还没截"
            private set

        /** dev-998：最近两次选择/抓帧结果，进 App 导出时也能回看桌面那几拍 */
        private val grabHist = java.util.ArrayDeque<String>()
        fun recordGrab(s: String) {
            val t = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            synchronized(grabHist) {
                grabHist.addLast("$t $s")
                while (grabHist.size > 12) grabHist.removeFirst()
            }
        }
        fun grabHistText(): String = synchronized(grabHist) { if (grabHist.isEmpty()) "无" else grabHist.joinToString("；") }

        fun diagText(): String = when {
            !alive -> "截屏=关（无障碍没开）"
            shotError.isNotEmpty() -> "截屏=开 共${shotCount}张 错=$shotError"
            else -> "截屏=开 共${shotCount}张"
        }

        /** dev-841：上一次「量亮度」的拍照时刻（跟玻璃快照那条 requestShot 分开限流） */
        @Volatile
        private var lastToneShotAt = 0L

        /** dev-955：这一拍是谁要的（建行前 / 轮询），进诊断 */
        @Volatile
        private var lastToneShotOrigin = ""

        /**
         * dev-841：字色兜底 —— 单次拍一张整屏，只量胶囊亮度。
         *
         * 跟 [requestShot] 不同：不进 GlassSnapshot 那条缩放+模糊+分享的重流水线，
         * 拿到的图算完 5×3 个点就丢掉。只在「拿不到状态栏明暗」时被调用。
         *
         * dev-955：`origin` 只用于诊断，区分「建行前 prefetch」和「5 秒轮询」两条触发源。
         */
        // dev-1050：无障碍截屏调用本身会等系统（横屏游戏/切屏时可卡 4 秒）；以前从主线程
        // （点花前字色预取、ensureFresh）直接调 s.grab() → takeScreenshot 会冻结整个 App 主线程，
        // 展开/收起/点按事件全排队。所有截屏调用统一丢到独立线程，回调仍走 mainExecutor。
        private val shotExec: java.util.concurrent.ExecutorService by lazy {
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "bc-a11y-shot-call").apply { isDaemon = true }
            }
        }
        private val shotCallbackExec: java.util.concurrent.ExecutorService by lazy {
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "bc-a11y-shot-cb").apply { isDaemon = true }
            }
        }
        private val grabRunning = java.util.concurrent.atomic.AtomicBoolean(false)
        private val shotLock = Any()

        fun requestToneShot(origin: String = "轮询"): Boolean {
            // dev-1005：非 root 完全不抓屏，字色改由壁纸快照采样
            if (ToneSignal.wallpaperOnly()) return false
            val s = inst ?: return false
            val now = SystemClock.elapsedRealtime()
            synchronized(shotLock) {
                if (now - lastToneShotAt < 2000L) return false
                lastToneShotAt = now
                lastToneShotOrigin = origin
            }
            shotExec.execute {
                runCatching {
                    s.takeScreenshot(Display.DEFAULT_DISPLAY, shotCallbackExec, s.toneShotCallback())
                }
            }
            return true
        }

        /** dev-892：上一拍是否还在路上（避免高帧率时回调/发布堆积） */
        @Volatile
        private var shotInFlight = false

        @Volatile
        private var shotStartedAt = 0L

        /** dev-892：高帧率被系统限流拒绝后退回慢节拍（LSPosed 钩子没生效时的兜底） */
        @Volatile
        private var fastBlocked = false

        /**
         * dev-995：无障碍截屏系统限流是 333ms（约 3fps）。
         * 没有 LSPosed 钩子时按 360ms 起步（留 27ms 余量）；遇到 error 3 先小幅退到 500ms，
         * 仍失败再按 100ms 递增、上限 1000ms；连续 3 次窗口截图成功后回到 360ms。
         * 85ms 快档只在 system_server 条带在流（钩子生效）时使用。
         */
        @Volatile
        private var slowGapMs = 360L

        @Volatile
        private var shotOkStreak = 0

        /**
         * dev-892：清掉 app 进程里 AccessibilityInteractionClient 的截屏节流时间戳（若存在）。
         * 系统限流可能在客户端一次、system_server 里一次，两边都清。
         */
        private fun clearClientShotThrottle(svc: AccessibilityService) {
            runCatching {
                val cls = Class.forName("android.accessibilityservice.AccessibilityInteractionClient")
                val inst = cls.getMethod("getInstance", Context::class.java).invoke(null, svc) ?: return
                var c: Class<*>? = cls
                while (c != null) {
                    for (f in c.declaredFields) {
                        val isLong = f.type == Long::class.javaPrimitiveType ||
                            f.type == java.lang.Long::class.java
                        if (!isLong) continue
                        val n = f.name.lowercase()
                        if (!n.contains("screenshot")) continue
                        runCatching {
                            f.isAccessible = true
                            if (f.type == Long::class.javaPrimitiveType) f.setLong(inst, 0L)
                            else f.set(inst, 0L)
                        }
                    }
                    c = c.superclass
                }
            }
        }

        /** 请求一张快照；返回 false 表示暂时拿不了（没开 / 太快 / 还在路上 / 服务不在） */
        fun requestShot(): Boolean {
            val s = inst ?: return false
            synchronized(shotLock) {
                if (shotInFlight) return false
                val now = SystemClock.elapsedRealtime()
                // dev-892：窗口帧可走 LSPosed 解除 333ms 限流后的 ~10fps 快节拍；
                // 整屏/没窗口/被系统拒绝时保持 360ms 慢档。
                // dev-994/995：只有 system_server 钩子确认生效（条带在流）才走 85ms 快档；
                // 普通无障碍没有钩子，从 360ms 起步，遇限流退到 500ms。
                val canWin = A11yWindows.appWindowId > 0
                val hookActive = canWin && GlassSnapshot.stripFresh(3_000L)
                val gap = if (hookActive && !fastBlocked) 85L else slowGapMs
                if (now - lastShotAt < gap) return false
                lastShotAt = now
                shotInFlight = true
                shotStartedAt = now
            }
            clearClientShotThrottle(s)
            shotExec.execute {
                // grab() 内部的 takeScreenshot/takeScreenshotOfWindow 可能同步等系统；
                // 放到工作线程，主线程调用方立刻返回。已有一次在跑时不再排队堆积。
                if (!grabRunning.compareAndSet(false, true)) {
                    finishShot()
                    return@execute
                }
                runCatching { s.grab() }.onFailure { finishShot() }
                grabRunning.set(false)
            }
            return true
        }

        private fun finishShot() {
            shotInFlight = false
        }
    }

    private var wallpaperListener: WallpaperManager.OnColorsChangedListener? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        inst = this
        alive = true
        GlassSnapshot.noteContext(applicationContext)
        // dev-1005：换壁纸/壁纸配色变化时重读壁纸快照
        runCatching {
            val l = object : WallpaperManager.OnColorsChangedListener {
                override fun onColorsChanged(colors: android.app.WallpaperColors?, which: Int) {
                    GlassSnapshot.markWallpaperDirty()
                    requestShot()
                }
            }
            wallpaperListener = l
            WallpaperManager.getInstance(applicationContext)
                .addOnColorsChangedListener(l, Handler(Looper.getMainLooper()))
        }
        fastBlocked = false
        slowGapMs = 360L
        shotOkStreak = 0
        startShotLoop()
        // 只要窗口变化事件，不要文字变化：这里只量几何
        runCatching {
            serviceInfo = serviceInfo.apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                notificationTimeout = 80
                // 关键：没有这个 flag，getWindows() 只给有限的几扇（当前焦点链），
                // 别的进程建的浮层一律看不到。XML 里也写了，这里再显式补一道，
                // 防止 apply 改写 serviceInfo 时把它冲掉。
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }
        A11yWindows.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 事件当节拍用，真正的数据在 tick 里轮询（窗口尺寸变化不一定发事件），
        // 但事件内容本身也是线索：点开实况那一刻系统发了什么，历史里留得下。
        if (event != null) {
            A11yWindows.recordEvent(event)
            // 事件带了 windowId 就直接单取那一扇：比全表快照稳，也不会被别的窗盖掉
            val id = runCatching { event.windowId }.getOrDefault(-1)
            val hint = runCatching { event.source?.window }.getOrNull()
            A11yWindows.sampleWindow(id, hint)
            // dev-871：别的 App 内容滚动/变化 = 背景在动，唤醒抓帧窗口；
            // 没有这些事件且帧间签名不再变化时就停拍，静止时零截屏。
            val pkg = runCatching { event.packageName?.toString() }.getOrNull()
            val type = event.eventType
            // dev-1006：记录真实前景 App 包名/类名，供 App 侧游戏守护自判
            if (!pkg.isNullOrEmpty() && pkg != packageName && pkg != "android" &&
                pkg != "com.android.systemui" && pkg != "com.meizu.flyme.launcher" &&
                type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            ) {
                A11yWindows.lastEventPkg = pkg
                A11yWindows.lastEventCls = runCatching { event.className?.toString() }.getOrNull().orEmpty()
                A11yWindows.lastEventAt = SystemClock.elapsedRealtime()
            }
            val moving = type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                type == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
                type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
            // dev-877：SystemUI 状态栏的网速/时钟每秒发 CONTENT_CHANGED，不是背景在动，
            // 放它进来会把截帧窗口无限续期，静止页面也一直截屏。
            val sysuiTick = pkg == "com.android.systemui" && type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            if (moving && !sysuiTick && pkg != packageName) {
                // dev-1005：壁纸快照只在尚未加载时补一次；普通页面切换不再触发任何截图
                if (GlassSnapshot.wallpaperNeeded()) requestShot()
            }
        }
        A11yWindows.kick()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // dev-1005：旋屏/分辨率变化后重新按新尺寸读壁纸
        GlassSnapshot.markWallpaperDirty()
        requestShot()
    }

    override fun onInterrupt() = Unit

    /**
     * 截屏回调：窗口模式和整屏模式只差原点。
     *
     * 窗口模式拿到的图左上角对应窗的 `bounds.left/top`，不是屏幕 (0,0)，
     * 所以要把原点一起交给 [GlassSnapshot]，采样和抹除都靠它对齐。
     */
    /**
     * dev-841：字色兜底的截图回调 —— 只算亮度，不喂 GlassSnapshot。
     */
    private fun toneShotCallback(): TakeScreenshotCallback =
        object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val hb = result.hardwareBuffer
                val soft = runCatching {
                    val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                    hw?.copy(Bitmap.Config.ARGB_8888, false)
                }.getOrNull()
                runCatching { hb.close() }
                if (soft == null) {
                    ToneSignal.noteShotError("wrap失败")
                    return
                }
                val light = runCatching { sampleToneLight(soft) }.getOrNull()
                runCatching { soft.recycle() }
                if (light == null) {
                    ToneSignal.noteShotError("采样为空")
                    return
                }
                ToneSignal.setShot(light)
                // 宿主那边也要这个值（宿主画的大胶囊同样要翻字色）：直连推一份，不走广播
                runCatching { HostBigDirect.pushTone(light) }
                // dev-955：这一拍的来路/明暗/用时进链路诊断，便于分辨是建行前补拍还是轮询
                runCatching {
                    val cost = SystemClock.elapsedRealtime() - lastToneShotAt
                    IslandTapDiag.recordEvent(
                        this@LiveWindowA11yService, "TONE", "字色补拍",
                        lastToneShotOrigin.ifBlank { "-" },
                        "明暗=${if (light) "浅" else "深"} 用时=${cost}ms"
                    )
                }
            }

            override fun onFailure(errorCode: Int) {
                ToneSignal.noteShotError("err=$errorCode")
                runCatching {
                    IslandTapDiag.recordEvent(
                        this@LiveWindowA11yService, "TONE", "字色补拍失败",
                        lastToneShotOrigin.ifBlank { "-" }, "err=$errorCode"
                    )
                }
            }
        }

    /**
     * dev-841：5×3 个点的平均亮度 → 浅底 true / 深底 false。
     * 优先量无障碍窗口表认出来的胶囊矩形；没有就取屏幕顶部中间一条（胶囊默认就在那）。
     */
    private fun sampleToneLight(
        bmp: Bitmap, ox: Int = 0, oy: Int = 0, coverW: Int = 0
    ): Boolean? {
        val w = bmp.width
        val h = bmp.height
        if (w < 8 || h < 8) return null
        val dm = resources.displayMetrics
        // dev-1115 §19.268：壁纸帧按原尺寸保存，屏幕矩形要按 origin/coverW 映射回壁纸像素坐标
        val scl = if (coverW > 0) w.toFloat() / coverW else w.toFloat() / dm.widthPixels.coerceAtLeast(1)
        fun mapX(sx: Int) = ((sx - ox) * scl).toInt().coerceIn(0, w - 1)
        fun mapY(sy: Int) = ((sy - oy) * scl).toInt().coerceIn(0, h - 1)
        val r = runCatching { A11yWindows.capsuleRects.firstOrNull() }.getOrNull()
        val l: Int
        val t: Int
        val rr: Int
        val bb: Int
        if (r != null && r.width() > 4 && r.height() > 4) {
            l = mapX(r.left)
            t = mapY(r.top)
            rr = mapX(r.right).coerceIn(l + 1, w)
            bb = mapY(r.bottom).coerceIn(t + 1, h)
        } else {
            l = mapX((dm.widthPixels * 0.25f).toInt())
            rr = mapX((dm.widthPixels * 0.75f).toInt()).coerceIn(l + 1, w)
            t = mapY(0)
            bb = mapY((dm.heightPixels * 0.05f).toInt()).coerceIn(t + 1, h)
        }
        var sum = 0.0
        var n = 0
        for (yi in 0 until 3) {
            val y = (t + (bb - t) * (yi + 0.5f) / 3f).toInt().coerceIn(t, bb - 1)
            for (xi in 0 until 5) {
                val x = (l + (rr - l) * (xi + 0.5f) / 5f).toInt().coerceIn(l, rr - 1)
                val c = bmp.getPixel(x, y)
                sum += (
                    0.299 * ((c ushr 16) and 255) +
                        0.587 * ((c ushr 8) and 255) +
                        0.114 * (c and 255)
                    ) / 255.0
                n++
            }
        }
        if (n == 0) return null
        return (sum / n) > 0.5
    }

    private fun shotCallback(
        windowMode: Boolean,
        preRects: List<Rect>,
        homeLayer: Boolean = false,
        saveHomeBase: Boolean = false,
        homeSeedSeq: Long = -1L
    ): TakeScreenshotCallback =
        object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                val bmp = runCatching {
                    Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                }.getOrNull()
                runCatching { result.hardwareBuffer.close() }
                if (bmp == null) {
                    shotError = "wrap 失败"
                    finishShot()
                    return
                }
                val b = if (windowMode) appWindowBounds else null
                shotCount++
                shotError = ""
                if (windowMode) {
                    if (slowGapMs > 360L) {
                        shotOkStreak++
                        if (shotOkStreak >= 3) {
                            slowGapMs = 360L
                            shotOkStreak = 0
                        }
                    } else {
                        shotOkStreak = 0
                    }
                }
                lastGrabMode = when {
                    windowMode && homeLayer -> "桌窗 ${b?.width()}x${b?.height()}"
                    windowMode -> "窗 ${b?.width()}x${b?.height()}"
                    saveHomeBase -> "整屏(存桌面底图)"
                    else -> "整屏"
                }
                val coverW = if (windowMode) {
                    (b?.width() ?: 0).takeIf { it > 0 }
                        ?: applicationContext.resources.displayMetrics.widthPixels
                } else {
                    applicationContext.resources.displayMetrics.widthPixels
                }
                GlassSnapshot.publishA11y(
                    applicationContext, bmp,
                    ox = b?.left ?: 0,
                    oy = b?.top ?: 0,
                    windowMode = windowMode,
                    coverW = coverW,
                    rectsOverride = preRects,
                    homeLayer = homeLayer,
                    saveHomeBase = saveHomeBase,
                    homeSeedSeq = homeSeedSeq,
                    onDone = {
                        recordGrab("成 $lastGrabMode 底图=" + (if (GlassSnapshot.homeBaseReady()) "有" else "无") +
                            " 末帧=" + GlassSnapshot.lastFinishDiag)
                        finishShot()
                    }
                )
            }

            override fun onFailure(errorCode: Int) {
                recordGrab("败 窗=$windowMode err=$errorCode")
                if (windowMode && errorCode == 3) {
                    // ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT：系统限流还在（钩子没生效/被覆盖）
                    fastBlocked = true
                    shotOkStreak = 0
                    slowGapMs = when {
                        slowGapMs < 500L -> 500L
                        else -> (slowGapMs + 100L).coerceAtMost(1000L)
                    }
                    shotError = "窗限流→${slowGapMs}ms"
                    finishShot()
                    return
                }
                // 窗口模式失败就退回整屏，别让这一拍直接空掉
                if (windowMode) {
                    shotError = "窗err=$errorCode"
                    val fallbackRects = GlassSnapshot.captureObscurerRects()
                    val fallbackSeq = GlassSnapshot.capsuleMoveSeq
                    val cb = shotCallback(
                        windowMode = false, preRects = fallbackRects,
                        homeLayer = false, saveHomeBase = homeLayer || saveHomeBase,
                        homeSeedSeq = fallbackSeq
                    )
                    // 失败回调在主线程；第二次 takeScreenshot 调用也可能同步等系统，
                    // 继续丢到截屏工作线程，别把主线程再卡 4 秒。
                    shotExec.execute {
                        val ok = runCatching {
                            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, cb)
                            true
                        }.getOrDefault(false)
                        if (!ok) finishShot()
                    }
                } else {
                    shotError = "err=$errorCode"
                    if (errorCode == 3) {
                        fastBlocked = true
                        shotOkStreak = 0
                        slowGapMs = when {
                            slowGapMs < 500L -> 500L
                            else -> (slowGapMs + 100L).coerceAtMost(1000L)
                        }
                    }
                    finishShot()
                }
            }
        }

    /** 只在「有胶囊正在画」的时候截，收起后自动停；节拍贴着系统 333ms 限速跑满（dev-891） */
    private fun startShotLoop() {
        val t = Thread {
            while (alive) {
                try {
                    // dev-1115 §19.268：宿主锁屏状态过期/未到时，App 侧 KeyguardManager 兜底
                    if (GlassSnapshot.lockStateStale()) {
                        val locked = runCatching {
                            (applicationContext.getSystemService(Context.KEYGUARD_SERVICE)
                                as? KeyguardManager)?.isKeyguardLocked
                        }.getOrNull()
                        if (locked != null) {
                            GlassSnapshot.onLockState(locked, "App", applicationContext)
                        }
                    }
                    val wait = if (GlassSnapshot.needsFrames()) {
                        // dev-892：窗口帧走钩子解除限流后的快节拍（目标 ~8-10fps）；
                        // 还在等回调/发布时短等，上一拍失败（比如被限流）稍等。
                        if (shotInFlight && SystemClock.elapsedRealtime() - shotStartedAt > 1800L) {
                            finishShot()
                        }
                        when {
                            shotInFlight -> 14L
                            requestShot() -> 40L
                            fastBlocked -> 90L
                            else -> 20L
                        }
                    } else 240L
                    Thread.sleep(wait)
                } catch (ie: InterruptedException) {
                    return@Thread
                } catch (_: Throwable) {
                    // 单次异常不退出循环
                }
            }
        }
        t.isDaemon = true
        t.name = "glass-a11y-shot"
        t.start()
    }

    /**
     * 截一张整屏丢给 [GlassSnapshot]。
     *
     * 走无障碍而不是 MediaProjection：没有录屏授权弹窗、没有常驻录屏指示，
     * 系统限速约 3fps，对玻璃背景这种慢变化的内容够用。
     * 拍到的当然也包含我们自己，交给 `punchOut` 按矩形抹掉。
     */
    private fun isHomePackage(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        // Android 11+ 包可见性：Manifest 里必须声明 HOME intent query，否则第三方桌面
        // （如用户本机的 Niagara / bitpit.launcher）查不到，会被当成普通 App 窗直接截图，
        // 而桌面窗的壁纸层是透明的，整屏底图就缺壁纸，玻璃看起来没有桌面快照。
        val resolved = runCatching {
            packageManager.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()
        if (resolved == pkg) return true
        val homes = runCatching {
            packageManager.queryIntentActivities(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull().orEmpty()
        if (homes.any { it.activityInfo?.packageName == pkg }) return true
        val all = runCatching { packageManager.queryIntentActivities(home, 0) }.getOrNull().orEmpty()
        if (all.any { it.activityInfo?.packageName == pkg }) return true
        // 兜底：部分 ROM 的 HOME 查询仍被裁掉，按包名特征认桌面启动器
        val low = pkg.lowercase()
        if (low.contains("launcher") || low.contains(".home")) return true
        // dev-997：包名拿不到时按窗口标题兜底
        val t = runCatching { A11yWindows.appWindowTitle }.getOrNull().orEmpty().lowercase()
        return t.contains("launcher") || t.contains("桌面")
    }

    private fun grab() {
        // dev-885：前景是普通 App 窗（含本 App 设置页）时优先只截那扇应用窗 —— 图里天然
        // 没有我们的胶囊，也就没有「抹掉的旧胶囊」和「截屏时延」造成的拖影。
        // dev-890：桌面也优先截桌面窗（launcher 窗层，不含我们的胶囊），并叠在整屏壁纸
        // 底图上（homeBase）：壁纸区由底图补，时钟/小组件/图标来自当前桌面窗帧，胶囊
        // 身后的桌面内容完整可见，桌面时间不再被向外采样拉错位，拖拽时也不受整屏抹除延迟影响。
        // 桌面底图还没准备好时，先拍一帧整屏并顺便把底图存下来（只此一拍），下一拍起走桌面窗。
        // dev-997：collectAppWindow 收集时已按包名/窗口标题/桌面应用名三路判定，避免 w.root 为空漏认
        val homePkg = A11yWindows.appWindowIsHome || (appWindowPkg.isNotEmpty() && isHomePackage(appWindowPkg))
        val stripActive = GlassSnapshot.stripFresh(3_000L)
        // dev-1005：非 root / 无条带时统一用桌面壁纸快照（桌面、App 一律可用）；
        // 这里不再调用 takeScreenshot，壁纸读取失败也不回退整屏，只记录失败原因。
        if (!stripActive) {
            if (!GlassSnapshot.wallpaperNeeded()) {
                lastShotAt = 0L
                finishShot()
                return
            }
            recordGrab("选 壁纸 前景=" + appWindowPkg.ifEmpty { "-" } + "/" +
                A11yWindows.appWindowTitle.ifEmpty { "-" } + "/home=" + A11yWindows.appWindowIsHome)
            Thread {
                val tryLoad = runCatching { loadWallpaperForState(applicationContext) }
                val wp = tryLoad.getOrNull()
                if (wp != null) {
                    // 读取期间锁屏状态变了：这张按旧状态读的壁纸直接丢弃，下一拍重读
                    if (GlassSnapshot.lockScreenNow() != wp.lockMode) {
                        runCatching { wp.bitmap.recycle() }
                        recordGrab("壁纸丢弃(锁屏态变了 ${wp.tag})")
                        finishShot()
                        return@Thread
                    }
                    // 字色跟壁纸走：先按壁纸采样一份全局明暗信号（含 origin/coverW 映射）
                    val toneLight = runCatching {
                        sampleToneLight(wp.bitmap, wp.ox, wp.oy, wp.coverW)
                    }.getOrNull()
                    if (toneLight != null) {
                        ToneSignal.setShot(toneLight)
                        runCatching { HostBigDirect.pushTone(toneLight) }
                    }
                    shotCount++
                    shotError = ""
                    lastGrabMode = "${wp.tag} ${wp.bitmap.width}x${wp.bitmap.height} 覆盖${wp.coverW} 原点${wp.ox},${wp.oy}"
                    GlassSnapshot.publishA11y(
                        applicationContext, wp.bitmap,
                        ox = wp.ox,
                        oy = wp.oy,
                        coverW = wp.coverW,
                        takeOwnership = true,
                        sourceTag = wp.tag,
                        rectsOverride = emptyList(),
                        desktopFrame = true,
                        cleanFrame = true,
                        nativeWallpaper = true,
                        lockScreenMode = wp.lockMode,
                        onDone = {
                            recordGrab("成 ${wp.tag} 底图=" + (if (GlassSnapshot.homeBaseReady()) "有" else "无") +
                                " 末帧=" + GlassSnapshot.lastFinishDiag)
                            finishShot()
                        }
                    )
                } else {
                    val why = tryLoad.exceptionOrNull()?.let {
                        it.javaClass.simpleName + ":" + (it.message ?: "").take(60)
                    } ?: "null"
                    shotError = "壁纸读取失败($why)"
                    GlassSnapshot.noteWallpaperFailed(shotError)
                    recordGrab("壁纸读取失败($why)→无折射（非root不抓屏）")
                    finishShot()
                }
            }.apply { isDaemon = true; name = "bc-wallpaper" }.start()
            return
        }
        val homeReady = GlassSnapshot.homeBaseReady()
        // dev-894：胶囊位置变过（capsuleMoveSeq != homeSavedSeq）且已经停稳后，
        // 强制重拍一张整屏底图。旧底图里可能留着上一位置的胶囊像素或扁平补丁，
        // 重建时旧位置已空出来，能一起清掉；拖拽过程中 homeSettled=false，不打断窗口帧。
        val needHomeRebuild = homePkg && homeReady && GlassSnapshot.motionSettled() &&
            GlassSnapshot.capsuleMoveSeq != GlassSnapshot.homeSavedSeq
        val homeUsable = !homePkg || (homeReady && !needHomeRebuild)
        // dev-999/1001：非 root / 无系统条带时统一整屏 takeScreenshot + 请求时刻 punchOut，
        // 且只在桌面抓一张干净壁纸帧；root 钩子条带在流时才保留窗口帧快路径。
        val wantWindow = stripActive && Build.VERSION.SDK_INT >= 34 && appWindowId > 0 && homeUsable &&
            ((appWindowPkg.isNotEmpty()) || IslandPrefs.captureMode(this) == IslandPrefs.CAPTURE_WINDOW)
        recordGrab("选 条带=$stripActive 桌=$homePkg 底=" + (if (homeReady) "有" else "无") + " 重建=$needHomeRebuild 窗=$wantWindow 前景=" +
            appWindowPkg.ifEmpty { "-" } + "/" + A11yWindows.appWindowTitle.ifEmpty { "-" } + "/home=" + A11yWindows.appWindowIsHome)
        if (wantWindow) {
            val id = appWindowId
            val ok = runCatching {
                takeScreenshotOfWindow(
                    id, mainExecutor,
                    shotCallback(windowMode = true, preRects = emptyList(), homeLayer = homePkg)
                )
                true
            }.getOrDefault(false)
            if (ok) return
        }
        // 整屏：抹除矩形和序号都必须在「发起截屏」这一刻取好（回调里再取已经晚了几百毫秒）
        val preRects = GlassSnapshot.captureObscurerRects()
        val seedSeq = GlassSnapshot.capsuleMoveSeq
        runCatching {
            takeScreenshot(
                Display.DEFAULT_DISPLAY, mainExecutor,
                shotCallback(windowMode = false, preRects = preRects, saveHomeBase = homePkg,
                    homeSeedSeq = seedSeq)
            )
        }.onFailure {
            shotError = it.message ?: it.javaClass.simpleName
            finishShot()
        }
    }

    private class WallpaperLoad(
        val bitmap: Bitmap,
        val ox: Int,
        val oy: Int,
        val coverW: Int,
        val lockMode: Boolean,
        val tag: String
    )

    /**
     * dev-1115 §19.268：按当前锁屏状态读壁纸，并尽量保留原尺寸（只缩不放）。
     *
     * - 锁屏：优先 `WallpaperManager.getDrawable(FLAG_LOCK)`，没有则回退桌面壁纸；
     * - 桌面：`FLAG_SYSTEM`（再兜底 `wm.drawable`）。
     * - 位图输出保留源像素（仅超过像素预算时等比缩小），屏幕摆放用 `min(1, cover)`
     *   居中映射，小壁纸保持 1:1 不放大；映射关系靠 origin/coverW + GlassSnapshot.scale
     *   交给 GPU，取样不会退回 1080 宽缩略图。
     */
    private fun loadWallpaperForState(ctx: Context): WallpaperLoad? {
        // dev-1004：resources.displayMetrics 在该机返回 1080x2247（不含系统栏），
        // 壁纸帧必须和整屏 1080x2400 坐标一致，用 maximumWindowMetrics 取完整屏幕尺寸。
        val dm = ctx.resources.displayMetrics
        var sw = dm.widthPixels
        var sh = dm.heightPixels
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                val b = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
                if (b.width() > 1 && b.height() > 1) { sw = b.width(); sh = b.height() }
            }
        }
        if (sw <= 1 || sh <= 1) return null
        if (Build.VERSION.SDK_INT >= 30 && !runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)) {
            throw IllegalStateException("未授予所有文件访问权限")
        }
        val wm = WallpaperManager.getInstance(ctx)
        val wantLock = GlassSnapshot.lockScreenNow()
        var d: android.graphics.drawable.Drawable? = null
        var tag = "桌面壁纸"
        if (wantLock) {
            d = runCatching { wm.getDrawable(WallpaperManager.FLAG_LOCK) }.getOrNull()
            if (d != null) tag = "锁屏壁纸"
        }
        if (d == null) {
            d = runCatching { wm.getDrawable(WallpaperManager.FLAG_SYSTEM) }.getOrNull()
                ?: runCatching { wm.drawable }.getOrNull()
                ?: return null
            tag = if (wantLock) "锁屏壁纸(回退桌面)" else "桌面壁纸"
        }
        val iw = d.intrinsicWidth
        val ih = d.intrinsicHeight
        if (iw <= 0 || ih <= 0) {
            val out = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            val cv = Canvas(out)
            cv.drawColor(Color.BLACK)
            d.setBounds(0, 0, sw, sh)
            d.draw(cv)
            return WallpaperLoad(out, 0, 0, sw, wantLock, tag)
        }
        // 保留原像素尺寸；仅超大图按 500 万像素预算等比缩小（只缩不放）
        var ow = iw
        var oh = ih
        val px = iw.toLong() * ih.toLong()
        if (px > MAX_WP_PIXELS) {
            val f = kotlin.math.sqrt(MAX_WP_PIXELS.toDouble() / px)
            ow = (iw * f).toInt().coerceAtLeast(1)
            oh = (ih * f).toInt().coerceAtLeast(1)
        }
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        cv.drawColor(Color.BLACK)
        runCatching {
            d.setBounds(0, 0, ow, oh)
            d.draw(cv)
        }.onFailure {
            runCatching { out.recycle() }
            throw it
        }
        // 屏幕上的覆盖尺寸：居中等比裁切，但小图不放大（scale ≤ 1）
        val fit = minOf(1f, maxOf(sw.toFloat() / ow, sh.toFloat() / oh))
        val dw = (ow * fit).toInt().coerceAtLeast(1)
        val dh = (oh * fit).toInt().coerceAtLeast(1)
        val left = (sw - dw) / 2
        val top = (sh - dh) / 2
        return WallpaperLoad(out, left, top, dw, wantLock, tag)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        alive = false
        inst = null
        A11yWindows.detach("服务已关闭")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        alive = false
        inst = null
        runCatching { wallpaperListener?.let { WallpaperManager.getInstance(applicationContext).removeOnColorsChangedListener(it) } }
        wallpaperListener = null
        A11yWindows.detach("服务已销毁")
        super.onDestroy()
    }
}

/** 无障碍窗口表的采样器：700ms 一轮，变化才回调重排 */
object A11yWindows {

    private const val POLL_MS = 150L

    /** 事件触发采样的最小间隔：实况展开动画期间窗口事件会连发，不节流会狂扫窗口表 */
    private const val MIN_GAP_MS = 50L

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var service: AccessibilityService? = null

    /** 兜底轮询：窗口尺寸渐变时不一定有事件，250ms 扫一遍 */
    private val poller = object : Runnable {
        override fun run() {
            runCatching { tick() }
            handler.postDelayed(this, POLL_MS)
        }
    }

    /** 事件触发的即时采样（只排一次，新事件会把它顶掉） */
    private val oneShot = Runnable { runCatching { tick() } }

    /** 上一次真正采样完成的时间（节流用） */
    private var lastTickAt = 0L

    /** 诊断：上一轮看到几扇窗、最高压到多少 */
    @Volatile
    var lastDump: String = "还没跑"
        private set

    /**
     * 我们自己那些「胶囊窗」的屏幕矩形。
     *
     * 给 [GlassSnapshot] 截屏抹除用：注入行的窗在别的进程，App 这边拿不到它的 View，
     * 但无障碍窗口表能给出精确像素框 —— 抹掉它们，玻璃才不会把旁边的胶囊透进来。
     * 判据只认「系统层、不通栏、矮、贴顶」，状态栏（通栏）和导航栏（靠下）都排掉。
     */
    @Volatile
    var capsuleRects: List<Rect> = emptyList()
        private set

    /**
     * 当前前景应用窗（桌面 / App 主体）的 id 和屏幕矩形。
     *
     * `takeScreenshotOfWindow` 只截这扇，天然不含我们自己的胶囊 —— 拿到的就是真实背景，
     * 不用再抹、也不用镜像补，玻璃底下是真的。取不到就退回整屏截图。
     */
    @Volatile
    var appWindowId: Int = -1
        private set

    @Volatile
    var appWindowBounds: Rect? = null
        private set

    /** dev-885：前景应用窗的包名（用来区分普通 App 和桌面；桌面不走窗口截图） */
    @Volatile
    var appWindowPkg: String = ""
        private set

    /** dev-997：前景应用窗标题（Flyme/Android 16 上 w.root 可能为 null，靠标题兜底认桌面） */
    @Volatile
    var appWindowTitle: String = ""
        private set

    /** dev-997：当前前景应用窗是否桌面（在 collect 时算好，避免 grab 时 w.root 已失效） */
    @Volatile
    var appWindowIsHome: Boolean = false

    /** dev-1006：无障碍事件里最近见到的真实前景 App（给 GameGuard App 侧自判游戏用） */
    @Volatile var lastEventPkg: String = ""
    @Volatile var lastEventCls: String = ""
    @Volatile var lastEventAt: Long = 0L

    /** 当前设备所有桌面包（HOME 解析 + HOME 查询 + getHomeActivities） */
    private fun homePackages(): Set<String> {
        val pm = service?.packageManager ?: return emptySet()
        val out = LinkedHashSet<String>()
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        runCatching {
            pm.resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
        }.getOrNull()?.let { out.add(it) }
        runCatching {
            pm.queryIntentActivities(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull().orEmpty().forEach { it.activityInfo?.packageName?.let(out::add) }
        runCatching { pm.queryIntentActivities(home, 0) }.getOrNull().orEmpty()
            .forEach { it.activityInfo?.packageName?.let(out::add) }
        return out
    }

    private fun homeLabels(): List<String> {
        val pm = service?.packageManager ?: return emptyList()
        return homePackages().mapNotNull { p ->
            runCatching {
                val ai = pm.getApplicationInfo(p, 0)
                pm.getApplicationLabel(ai).toString().trim().lowercase()
            }.getOrNull()
        }.filter { it.isNotEmpty() }
    }

    private fun isHomeWindow(pkg: String, title: String): Boolean {
        if (pkg.isNotEmpty() && (homePackages().contains(pkg) || pkg.lowercase().let { it.contains("launcher") || it.contains(".home") })) return true
        val t = title.trim().lowercase()
        if (t.isEmpty()) return false
        if (t.contains("launcher") || t.contains("桌面") || t == "home") return true
        return homeLabels().any { t == it || t.contains(it) || it.contains(t) }
    }

    /** 从窗口表里挑「覆盖大半个屏幕的应用窗」，列表本身就是 Z 序（上层在前） */
    private fun collectAppWindow(list: List<AccessibilityWindowInfo>, dm: DisplayMetrics) {
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        for (w in list) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = runCatching { Rect().also { w.getBoundsInScreen(it) } }.getOrNull() ?: continue
            if (r.width() < sw - 40) continue
            if (r.height() < (sh * 0.6f).toInt()) continue
            appWindowId = w.id
            appWindowBounds = r
            appWindowPkg = runCatching { w.root?.packageName?.toString() }.getOrNull().orEmpty()
            appWindowTitle = runCatching { w.title?.toString() }.getOrNull().orEmpty()
            val wasHome = appWindowIsHome
            appWindowIsHome = isHomeWindow(appWindowPkg, appWindowTitle)
            if (wasHome != appWindowIsHome) {
                GlassSnapshot.noteDesktopForeground(appWindowIsHome)
                if (GlassSnapshot.wallpaperNeeded()) LiveWindowA11yService.requestShot()
            }
            return
        }
        val wasHome = appWindowIsHome
        appWindowId = -1
        appWindowBounds = null
        appWindowPkg = ""
        appWindowTitle = ""
        appWindowIsHome = false
        if (wasHome) GlassSnapshot.noteDesktopForeground(false)
    }

    private fun collectCapsuleRects(list: List<AccessibilityWindowInfo>, dm: DisplayMetrics) {
        val sw = dm.widthPixels
        val out = ArrayList<Rect>(8)
        val me = service?.packageName
        for (w in list) {
            val r = runCatching { Rect().also { w.getBoundsInScreen(it) } }.getOrNull() ?: continue
            if (r.width() <= 0 || r.height() <= 0) continue
            if (r.width() >= sw - 40) continue   // 通栏 → 状态栏/输入法，不是胶囊
            if (r.height() > 300) continue       // 太高 → 系统弹层
            if (r.width() < 120) continue
            val pkg = runCatching { w.root?.packageName?.toString() }.getOrNull().orEmpty()
            val mine = pkg.isNotEmpty() && pkg == me
            val sysui = pkg == "com.android.systemui" || pkg == "com.flyme.systemuitools"
            // dev-879：能进「截图跳过」的自家窗在截图里本来就不存在，不能再抹它的矩形
            if (mine && SkipScreenshot.okCount > 0) continue
            // dev-893：原只把 top≤400 的 TYPE_SYSTEM 窗当胶囊，多行大胶囊被拖到屏幕中部后
            // （或宿主胶囊本身就在中部）就漏抹，整屏桌面底图会把旧胶囊像素存进去，之后
            // 桌面窗帧叠在底图上不断带出前一次快照的留影。改为只要「胶囊尺寸」
            // （不通栏、宽≥120、高≤300）就认，位置不限；SystemUI 的宿主胶囊窗同样纳入。
            val systemType = w.type == AccessibilityWindowInfo.TYPE_SYSTEM
            val overlayType = w.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                w.type == android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY ||
                w.type == android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            if (systemType || mine || sysui || (pkg.isEmpty() && overlayType)) {
                out.add(r)
            }
        }
        val prev = capsuleRects
        if (prev.size != out.size || prev.indices.any { prev[it] != out[it] }) {
            if (out.isNotEmpty() || prev.isNotEmpty()) GlassSnapshot.noteCapsulesMoved()
        }
        capsuleRects = out
    }

    @Volatile
    var lastExtra: Int = -1
        private set

    /** 窗口表签名（可见性 + 尺寸），变了记一条历史：展开那几秒的窗口表靠它留下 */
    private var lastSig = ""



    private const val HIST_MAX = 8
    private const val HIST_KEEP_MS = 120_000L
    private val winHist = ArrayList<String>(HIST_MAX)
    private val winHistAt = ArrayList<Long>(HIST_MAX)

    /** 事件流历史：点开实况那一刻系统发了什么事件 */
    private const val EV_MAX = 10
    private val evHist = ArrayList<String>(EV_MAX)
    private var lastEvKey = ""

    /** 让位值历史：展开那一下到底让了多少 */
    private const val HIT_MAX = 12
    private val hitHist = ArrayList<String>(HIT_MAX)
    private val hitHistAt = ArrayList<Long>(HIT_MAX)
    private var lastHitExtra = -1

    /** 稳定化：最近见到的正值样本（值 + 时刻），用来算中位数和「多久没见到」 */
    private val hitSamples = ArrayList<Int>(8)
    private val hitSampleAt = ArrayList<Long>(8)
    private var lastHitAt = 0L

    /* ── dev-480 探针：只观测，不动判据 ──────────────────────────────────
     * 10:45 两份对照（未展开 / 展开过）里，「窗内容」完全一样 —— 说明探针只在
     * 每 700ms 的那一拍取快照，卡片展开的那几秒被跳过去了。这版改成：
     *   1) 每一拍都留一条**窗口表 + 节点文字**的快照，保留最近 8 条不同状态，
     *      这样即使抓包时卡片已经收起，历史里也能翻到它展开时的样子；
     *   2) 节点树不只取根，还捞出「比一行高」的子节点（h≥100、w≥600），
     *      卡片如果真是 View 画出来的，会以一个大节点的形式露出来；
     *   3) 高度统计只贴顶区（top ≤ 基线 + 300dp），排掉最近任务/输入法那种无关大窗。
     * 判据一行没改。
     */
    private var maxWinH = 0
    private var maxWinDesc = ""
    private var maxWinAt = 0L
    private var tallCount = 0
    private var tallDesc = ""
    private var tallAt = 0L
    private var lastTallSig = ""
    /** 贴顶宽窗的根节点快照（最新一拍） */
    private var lastProbe = "还没探"
    private var probeAt = 0L
    /** 窗口表 + 节点文字的快照历史：卡片展开那几秒靠它留住 */
    private val probeHist = ArrayList<String>(8)
    private val probeHistAt = ArrayList<Long>(8)
    private var lastProbeSig = ""

    /** 时间链：上一次记录的「展开/收起」状态签名，只有变了才写一条 */
    private var lastBarKey = ""

    /**
     * 判定去抖：一次命中不算，要连续两拍（250ms×2 = 500ms）都这么说才认。
     *
     * 12-11 12:04 用户实测：**收起**实况时胶囊马上让位、展开时反而不动 —— 因为
     * 状态栏从 84 长到 117 只是卡片动画期间的一瞬，展开时那一瞬被卡片盖住看不见，
     * 收起时同样的一瞬就变成了「展开」，于是让位反着来。500ms 能滤掉这种单次动画。
     */
    private var missedTicks = 0
    private var confirmedExpanded = false
    private var pendingExpanded = false
    private var pendingSince = 0L
    /** 这一轮「展开」是什么时候确认的：认了很久就别再为收起加门槛 */
    private var expandedSince = 0L
    /** 这次展开是靠「栏窗消失」判出来的：那么栏窗一回来就该立刻回位 */
    private var expandedViaMissing = false
    /** 收起动画期间（栏高会假长到 117）不认 A 判据，避免又翻回展开 */
    private var suppressUntil = 0L

    /**
     * 最近一次见到正值后，保持多久才认「已收起」。
     *
     * 12-11 09:05 实测：实况卡片刷文案时，状态栏窗口在 84px 和 2400px 之间来回跳，
     * 卡片窗口只在拉满的那一拍可见（215px），收回那拍就合成掉了。
     * 空窗实测最长 2.9 秒（09:05:50 → 09:05:52），2.6 秒刚好漏过去，所以取 3 秒。
     *
     * 12-11 10:26 修正：3 秒完全不够。用户点开实况卡片后，那扇窗在无障碍表里
     * 每十到二十秒才冒一次，每次只停 3~4 秒（让位史 10:25:38/10:26:01/10:26:04/10:26:17
     * 都是 215 → 三四秒后 0）。3 秒保持追不上这个节奏，屏上就是「让位→弹回→再让位」。
     * 提到 12 秒：只要卡片还在，两次冒泡之间的间隔基本都在 12 秒内，让位能连起来。
     *
     * 12-11 10:50 再修正：那套「冒泡」其实是假窗，已经换掉。新判据读的是状态栏窗
     * 自己的文字和高度（dev-481），信号连续、250ms 内就到，12 秒保持只会让胶囊
     * 「赖着不动」。10:50 的展开实测里，栏高在 84 / 117 之间抖过几下，2.5 秒
     * 足够跨过这些抖动，收起后也只需要 2.5 秒就回位。
     *
     * 12-11 12:05 再修正（dev-486）：2.5 秒在 11:59 的链条里就是「卡片 46.9 秒就收了，
     * 胶囊 49.3 才回来」的那 2.4 秒空等。用户要的是跟着走。降到 1.2 秒：
     * 250ms 的轮询在 1.2 秒内有 4~5 拍，跨得过单拍抖动；收起后 1.2 秒回位。
     * 「没找到窗」这类未知态不再喂 0（见 tick），所以不需要靠长保持兜底。
     */
    private const val HOLD_MS = 1200L

    /**
     * 中位数/最大值样本的保留时长。
     *
     * **必须 ≥ [HOLD_MS]**。12-11 09:18 的坑：把 HOLD_MS 提到 3 秒，这里却还是 1.5 秒，
     * 结果 1.5 秒后样本被清空，`fresh && hitSamples.isNotEmpty()` 的前半段成立、
     * 后半段失败，直接落到 else 归零——屏上就是 215→430→0 每 3 秒一轮的循环。
     */
    private const val SAMPLE_KEEP_MS = HOLD_MS + 500L

    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

    /**
     * 记一条无障碍事件。
     *
     * 实况卡片如果不在窗口表里，那它展开时一定还是会发 `TYPE_WINDOW_STATE_CHANGED`
     * （或者 `TYPE_WINDOWS_CHANGED`）。把「谁发的、什么类、多大」记下来，
     * 下次点开实况再回来后翻历史，就知道该盯哪个类了。
     */
    fun recordEvent(e: AccessibilityEvent) {
        val pkg = e.packageName?.toString().orEmpty()
        val cls = e.className?.toString().orEmpty()
        val key = "$pkg|$cls|${e.eventType}"
        if (key == lastEvKey) return
        lastEvKey = key
        val r = Rect()
        // AccessibilityEvent 自己不带 bounds，得问它的 source 节点
        runCatching { e.source?.getBoundsInScreen(r) }
        val ty = when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "WSC"
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> "WC"
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> "WCC"
            else -> "ty${e.eventType}"
        }
        val short = cls.substringAfterLast('.')
        evHist.add(
            "${fmt.format(java.util.Date())} $ty ${pkg.substringAfterLast('.')}/$short" +
                " [${r.left},${r.top}][${r.right},${r.bottom}]"
        )
        while (evHist.size > EV_MAX) evHist.removeAt(0)
    }

    /** 诊断：窗口表变化历史 + 事件流，展开那几秒的样子留在这里 */
    fun historyText(): String {
        val now = android.os.SystemClock.uptimeMillis()
        while (winHistAt.isNotEmpty() && now - winHistAt.first() > HIST_KEEP_MS) {
            winHist.removeAt(0)
            winHistAt.removeAt(0)
        }
        while (hitHistAt.isNotEmpty() && now - hitHistAt.first() > HIST_KEEP_MS) {
            hitHist.removeAt(0)
            hitHistAt.removeAt(0)
        }
        val h = if (hitHist.isEmpty()) "无" else hitHist.joinToString(" ； ")
        val w = if (winHist.isEmpty()) "无" else winHist.joinToString(" ； ")
        val e = if (evHist.isEmpty()) "无" else evHist.joinToString(" ； ")
        return "让位史：$h\n窗史：$w\n事件史：$e"
    }

    /** 记「贴顶区、宽度够、又不满屏」的窗，看历史最高到过多少（dev-480 探针） */
    private fun noteHeight(r: Rect, type: Int, base: Int) {
        val dm = service?.resources?.displayMetrics ?: return
        if (r.width() < (dm.widthPixels * 0.5f).toInt()) return
        if (r.height() <= 0 || r.height() > (dm.heightPixels * 0.4f).toInt()) return
        // 只统计贴顶区：最近任务、输入法那种屏幕下半部的大窗不算
        if (r.top > base + (300 * dm.density).toInt()) return
        val wall = System.currentTimeMillis()
        if (r.height() > maxWinH) {
            maxWinH = r.height()
            maxWinDesc = "ty$type[${r.left},${r.top}][${r.right},${r.bottom}]"
            maxWinAt = wall
        }
        if (r.height() >= 300) {
            val sig = "ty$type[${r.left},${r.top}][${r.right},${r.bottom}] h=${r.height()}"
            if (sig != lastTallSig) {
                lastTallSig = sig
                tallCount++
                tallDesc = sig
            }
            tallAt = wall
        }
    }

    /**
     * 读一扇窗的根节点：bounds + 头三条文字 + 比一行高的子节点（dev-480 探针）。
     *
     * 实况卡片如果真是 View 画出来的，它的节点树里会多出一个又宽又高的节点，
     * 带卡片标题；如果它整层是 SurfaceControl（不参与无障碍），这里就只有空壳。
     * 单次最多走 160 个节点、深度 10，避免通知面板那种大树把主线程拖住。
     */
    private fun probeRoot(w: AccessibilityWindowInfo): String {
        val root = runCatching { w.root }.getOrNull() ?: return "根=取不到"
        return try {
            val rr = Rect()
            val ok = runCatching { root.getBoundsInScreen(rr) }.isSuccess
            val texts = ArrayList<String>(3)
            val bigs = ArrayList<String>(2)
            walk(root, texts, bigs, 0, intArrayOf(160))
            val body = buildString {
                if (texts.isEmpty()) append("·无字") else append("·字=").append(texts.joinToString("/"))
                if (bigs.isNotEmpty()) append("·大节=").append(bigs.joinToString("/"))
            }
            (if (ok) "根=[${rr.left},${rr.top}][${rr.right},${rr.bottom}]" else "根=无bounds") + body
        } catch (t: Throwable) {
            "根=异常"
        } finally {
            runCatching { root.recycle() }
        }
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        texts: MutableList<String>,
        bigs: MutableList<String>,
        depth: Int,
        budget: IntArray
    ) {
        if (depth > 10 || budget[0] <= 0) return
        budget[0]--
        val t = runCatching { node.text?.toString() }.getOrNull()?.trim().orEmpty()
        val d = runCatching { node.contentDescription?.toString() }.getOrNull()?.trim().orEmpty()
        val s = if (t.isNotEmpty()) t else d
        if (s.isNotEmpty() && texts.size < 3 && !texts.contains(s)) texts.add(s.take(18))
        val rr = Rect()
        if (runCatching { node.getBoundsInScreen(rr) }.isSuccess &&
            rr.height() >= 100 && rr.width() >= 600 && bigs.size < 2
        ) {
            val tag = "[${rr.left},${rr.top}][${rr.right},${rr.bottom}]" +
                if (s.isNotEmpty()) "字=${s.take(12)}" else ""
            if (!bigs.contains(tag)) bigs.add(tag)
        }
        val n = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until n) {
            if (budget[0] <= 0 || (texts.size >= 3 && bigs.size >= 2)) break
            val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
            walk(c, texts, bigs, depth + 1, budget)
            runCatching { c.recycle() }
        }
    }

    /** 诊断：窗内容 + 快照历史 + 高度统计（dev-480 新增） */
    fun contentText(): String {
        val now = android.os.SystemClock.uptimeMillis()
        while (probeHistAt.isNotEmpty() && now - probeHistAt.first() > HIST_KEEP_MS) {
            probeHist.removeAt(0)
            probeHistAt.removeAt(0)
        }
        val at = if (maxWinAt > 0L) fmt.format(java.util.Date(maxWinAt)) else "未采"
        val tall = if (tallCount == 0) {
            "0 次"
        } else {
            val whenAt = if (tallAt > 0L) " @" + fmt.format(java.util.Date(tallAt)) else ""
            "$tallCount 次（最后 $tallDesc$whenAt）"
        }
        val hist = if (probeHist.isEmpty()) "无" else probeHist.joinToString("\n")
        return "窗内容：$lastProbe\n" +
            "最高宽窗：${maxWinH}px（${maxWinDesc.ifEmpty { "无" }} @$at）｜≥300px 高的宽窗：$tall\n" +
            "窗内容史：$hist"
    }

    fun attach(s: AccessibilityService) {
        service = s
        handler.removeCallbacks(poller)
        handler.post(poller)
    }

    fun detach(reason: String) {
        service = null
        handler.removeCallbacks(poller)
        handler.removeCallbacks(oneShot)
        LiveReserve.onA11yState(0, reason, lastDump)
    }

    /**
     * 事件一来说明实况正在动，必须马上量。
     *
     * 之前是 `schedule(120)`：事件到了还要再等 120ms，加上 700ms 轮询，
     * 实况展开到判出来最坏接近 1 秒，胶囊明显「慢半拍」。现在事件直接触发采样，
     * 只留 [MIN_GAP_MS] 的最小间隔——`TYPE_WINDOWS_CHANGED` 在动画期间会连发，
     * 不节流会一秒扫几十次窗口表。
     */
    fun kick() {
        handler.removeCallbacks(oneShot)
        val since = android.os.SystemClock.uptimeMillis() - lastTickAt
        handler.postDelayed(oneShot, if (since >= MIN_GAP_MS) 0L else MIN_GAP_MS - since)
    }

    fun isRunning(): Boolean = service != null

    private fun tick() {
        val s = service ?: return
        // 实况判据整套只服务 Flyme 的实况胶囊；换 ROM 直接不跑，省电也免得误让位
        if (!RomCompat.isFlyme) return
        val base = LiveReserve.baseStatusBarPx(s)
        if (base <= 0) return
        lastTickAt = android.os.SystemClock.uptimeMillis()
        val dm = s.resources.displayMetrics

        val list = runCatching { s.windows }.getOrNull().orEmpty()
        runCatching { collectCapsuleRects(list, dm) }
        runCatching { collectAppWindow(list, dm) }
        val hits = ArrayList<String>(4)
        val all = ArrayList<String>(list.size)
        var best = 0
        var bestName = ""
        var bestTop = -1
        for (w in list) {
            val v = judge(w, base, dm)
            if (v.tag.isBlank()) continue
            all += if (v.why == null) "${v.tag}√" else "${v.tag}·${v.why}"
            if (v.why != null) continue
            hits += "${v.name} [${v.bounds}]"
            // 取**最贴顶**的那扇，不取 extra 最大的。
            // 09:18 实测同一拍能命中两扇（215px 和 430px），取最大会把胶囊推到
            // 430 的位置，比卡片实际底边低一大截。实况卡片一定紧贴状态栏，
            // 别的浮层 top 更靠下，按 top 最小来选才认得住是它。
            if (bestTop < 0 || v.top < bestTop) {
                bestTop = v.top
                best = v.extra
                bestName = v.name
            }
        }
        // 窗口表签名变了就留一笔：用户点开实况再收起，回来翻历史能看见展开那一刻的表
        val sig = all.joinToString(" ")
        if (sig != lastSig) {
            lastSig = sig
            val now = android.os.SystemClock.uptimeMillis()
            winHist.add("${fmt.format(java.util.Date())} $sig")
            winHistAt.add(now)
            while (winHist.size > HIST_MAX) {
                winHist.removeAt(0)
                winHistAt.removeAt(0)
            }
        }
        val dump = if (hits.isEmpty()) {
            "窗=${list.size}，没有压过基线的：$sig"
        } else {
            "窗=${list.size} ｜ 命中 " + hits.joinToString(" ｜ ") + " ‖ $sig"
        }
        // dev-480 探针：每 350ms 拍一次「贴顶宽窗的节点内容」，状态一变就存一条历史。
        // 卡片展开往往只有几秒，只在诊断那一刻取快照会漏掉，所以按变化存。
        val nowMs = android.os.SystemClock.uptimeMillis()
        if (nowMs - probeAt >= 350L) {
            probeAt = nowMs
            val parts = ArrayList<String>(2)
            for (w in list) {
                if (parts.size >= 2) break
                val rr = Rect()
                if (!runCatching { w.getBoundsInScreen(rr) }.isSuccess) continue
                if (rr.width() < dm.widthPixels * 0.5f) continue
                if (rr.height() <= 0 || rr.height() > (dm.heightPixels * 0.4f)) continue
                if (rr.top > base + (300 * dm.density).toInt()) continue
                val act = runCatching { w.isActive() }.getOrDefault(false)
                parts += "ty${w.type}${if (act) "A" else ""}" +
                    "[${rr.left},${rr.top}][${rr.right},${rr.bottom}] " + probeRoot(w)
            }
            lastProbe = if (parts.isEmpty()) "无可探的窗" else parts.joinToString(" ｜ ")
            if (lastProbe != lastProbeSig) {
                lastProbeSig = lastProbe
                probeHist.add("${fmt.format(java.util.Date())} $lastProbe")
                probeHistAt.add(nowMs)
                while (probeHist.size > 8) {
                    probeHist.removeAt(0)
                    probeHistAt.removeAt(0)
                }
            }
        }
        // ── dev-481：让位只认「状态栏窗长出来的那截」 ───────────────────
        // 10:50 实测（展开实况第二次）：
        //   收起  ty3[0,0][1080,84]  树里字=10:50 / 导航中 / 系统界面通知：
        //   展开  ty3[0,0][1080,117] 树里字=沿凌兆路 / 向东出发
        // 两处同时变：栏高 84→117（+33），文字换成导航详情。几何判据一直锁到
        // 那扇 236 高的假窗，就是因为没看这扇「状态栏窗本身」。
        // 新判据：**栏高比基线高 8dp 以上，并且树里出现了非时钟、非胶囊文案的文字**。
        // 两个条件同时成立才算展开，避免「状态栏临时长高」误判。
        val bar = detectCard(list, dm, base)
        if (bar.found || bar.barPresent) lastBarSeenAt = android.os.SystemClock.uptimeMillis()
        // 时间链（dev-484）：探测这一侧的每一次「展开 / 收起 / 未知」转向。
        // 只在 (找到窗?, 展开?, 栏高, 认到的正文) 变化时记一条——250ms 轮询不会刷屏，
        // 又能把「什么都没变但判错了」和「根本没判」区分开。
        val barKey = "${bar.found}|${bar.expanded}|${bar.h}|${bar.card}"
        if (barKey != lastBarKey) {
            lastBarKey = barKey
            IslandTapDiag.recordEvent(
                s,
                "实况",
                when {
                    !bar.found -> "未知"
                    bar.expanded -> "展开"
                    else -> "收起"
                },
                "无障碍",
                bar.desc
            )
            // 同一刻把完整窗口表记一笔：卡片窗到底长什么样、被哪条筛掉，全靠这一行
            IslandTapDiag.recordEvent(s, "窗表", "${list.size}扇", "无障碍", windowListText(list))
        }
        // 这一拍什么都没探到：单拍是「不知道」，连续两拍就不是了。
        // 卡片展开时状态栏窗会被它顶掉（11:59:46.880 那次出现过），所以「栏窗连续消失
        // ≥300ms」本身就是展开的强信号 —— 单拍（160ms）不够，两拍才认。
        if (!bar.found) {
            // 「栏窗还在、只是这一拍读不到字」不能算消失。
            // 15:26 的诊断里 4 秒内 236↔0 跳了六轮，全是这条：切应用/开面板时
            // 状态栏根节点会短暂读不到文字，被当成「栏窗消失」→ 判展开 → 白下移 236px。
            if (bar.barPresent) {
                lastDump = dump + " ｜展开=读不到字（保持上一拍）"
                return
            }
            // 横屏 / 沉浸：状态栏整条不存在，不是被卡片顶掉。
            // 20:46 现场：insets=0、窗表只剩 ty-1[0,0][2400,1080]，栏窗消失连着 138 拍，
            // 让位卡在 236px 一路不落。判据只认「刚刚还在、现在没了」。
            val goneFor = android.os.SystemClock.uptimeMillis() - lastBarSeenAt
            if (lastBarSeenAt == 0L || goneFor > 1500L || missedTicks > 20) {
                missedTicks = 0
                if (confirmedExpanded) {
                    confirmedExpanded = false
                    expandedViaMissing = false
                    pendingExpanded = false
                }
                lastDump = dump + " ｜展开=无状态栏（横屏/沉浸，${goneFor}ms 没见到栏窗）"
                feed(0, "", lastDump, hard = true)
                return
            }
            // 两条否决：把「打开自己/面板时状态栏被盖掉」和「卡片真展开」分开。
            // 16:02、16:39、16:56 那几次 236px 白下移，全是前一种。
            if (missedTicks == 0) {
                val veto = vetoMissing(list, dm)
                if (veto != null) {
                    lastDump = dump + " ｜展开=否决（$veto）"
                    feed(0, "", lastDump, hard = true)
                    return
                }
            }
            missedTicks++
            val fixedMiss = (86 * dm.density).toInt()
            if (missedTicks >= 2) {
                confirmedExpanded = true
                expandedViaMissing = true
                expandedSince = android.os.SystemClock.uptimeMillis()
                pendingExpanded = true
                pendingSince = android.os.SystemClock.uptimeMillis()
            }
            lastDump = dump + " ｜展开=未知${missedTicks}拍（${bar.desc}）"
            if (confirmedExpanded) {
                feed(fixedMiss, "实况展开(栏窗消失${missedTicks}拍)", lastDump, hard = false)
            } else {
                feed(0, "", lastDump, hard = true)
            }
            return
        }
        missedTicks = 0
        // 11:03 两图实测：卡片底边 300，胶囊第一行顶只有 285 —— 让 78dp 还差 15~20px。
        // 78dp 是卡片自身高度，但胶囊内容相对窗顶有个上浮（RISE），
        // 所以让位要按「卡片高 + 上浮」算：78 + 8 = 86dp。
        val now3 = android.os.SystemClock.uptimeMillis()
        // ── 栏窗重新出现 = 卡片开始收 ────────────────────────────────
        // 卡片展开时状态栏会被它顶掉（栏窗消失），收起时栏窗第一个回来。
        // 12:25 链条：卡片 04.80 起就不在窗口表里，栏窗 06.29 才回来（还带着 117 的
        // 收起动画高度），我们一直等到 06.82 它落回 84 才回位 —— 整整白等 0.53 秒。
        // 现在只要它重新出现就立刻回位，不等高度落定。
        if (expandedViaMissing) {
            expandedViaMissing = false
            confirmedExpanded = false
            pendingExpanded = false
            pendingSince = now3
            // 收起动画期间栏高会假长到 117，这 800ms 内不认 A 判据
            suppressUntil = now3 + 800L
        }
        val expandedNow = bar.expanded && now3 >= suppressUntil
        if (expandedNow != confirmedExpanded) {
            if (expandedNow != pendingExpanded) {
                pendingExpanded = expandedNow
                pendingSince = now3
            }
            // 三个门槛，按「用户眼睛在哪」分：
            // - 认「展开」500ms：卡片动画期间栏高会假长一下，必须滤；
            // - 认「收起」300ms：卡片刚展开那 800ms 内，栏高可能假落一下，
            //   这时宁可慢一点也不能让胶囊上下跳；
            // - 卡片已经稳稳展开超过 800ms 之后再收起：**0 门槛，看见就收**。
            val stable = now3 - expandedSince >= 800L
            val gate = when {
                expandedNow -> 500L
                stable -> 0L
                else -> 300L
            }
            if (now3 - pendingSince >= gate) {
                confirmedExpanded = expandedNow
                if (expandedNow) expandedSince = now3
            }
        } else {
            pendingExpanded = expandedNow
            pendingSince = now3
        }
        // 让位值：卡片窗量到底边就按「底边 + 上浮 8dp」算，这是实测；量不到才用 86dp 常量。
        val fixed = (86 * dm.density).toInt()
        val measured = if (bar.extra > 0) bar.extra + (8 * dm.density).toInt() else 0
        val yieldPx = if (confirmedExpanded) maxOf(fixed, measured) else 0
        feed(
            yieldPx,
            if (confirmedExpanded) "实况展开(${bar.desc.take(12)})" else "",
            dump + " ｜展开=" + bar.desc +
                (if (expandedNow != confirmedExpanded) "（待确认）" else ""),
            // 确认收起就直接归零，不再等 1.2 秒保持：用户要的是「跟着走」
            hard = !confirmedExpanded
        )
    }

    /**
     * 「状态栏窗消失」要不要当成实况展开？返回 null 表示放行，返回文字表示否决。
     *
     * 两种假展开：
     * 1. 前台是我们自己（诊断页、测试台）。整窗盖上去，状态栏窗自然就没了。
     * 2. 探针活着、而且明确说「没有卡片」。它在 SystemUI 里量的是卡片窗本身，
     *    比窗口表可信；它说没有，那就不是卡片。
     */
    private fun vetoMissing(list: List<AccessibilityWindowInfo>, dm: DisplayMetrics): String? {
        for (w in list) {
            if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val r = Rect()
            if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) continue
            if (r.width() < dm.widthPixels * 0.4f || r.height() < dm.heightPixels * 0.4f) continue
            val root = runCatching { w.root }.getOrNull() ?: continue
            val pkg = runCatching { root.packageName?.toString() }.getOrNull().orEmpty()
            runCatching { root.recycle() }
            if (pkg == BuildConfig.APPLICATION_ID) return "前台是自己"
        }
        if (LiveReserve.probeFresh() && LiveReserve.probeBottomPx in 0..LiveReserve.baseStatusBarPx(
                service ?: return null
            )
        ) {
            return "探针说没卡片(底=${LiveReserve.probeBottomPx})"
        }
        return null
    }

    /** 最后一次看到状态栏窗（含只在、读不到字）的时刻；0 = 开机后还没见过 */
    @Volatile
    private var lastBarSeenAt = 0L

    /** 诊断：一次把窗口表摊开（type + bounds），最多 8 扇 + 总数 */
    private fun windowListText(list: List<AccessibilityWindowInfo>): String {
        if (list.isEmpty()) return "空表"
        val sb = StringBuilder()
        var n = 0
        for (w in list) {
            if (n >= 8) break
            val r = Rect()
            if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) continue
            if (n > 0) sb.append(' ')
            sb.append("ty").append(w.type)
                .append('[').append(r.left).append(',').append(r.top).append(']')
                .append('[').append(r.right).append(',').append(r.bottom).append(']')
            n++
        }
        return sb.toString()
    }

    /** 状态栏窗 / 卡片窗的展开判定结果 */
    private class BarState(
        val expanded: Boolean,
        val desc: String,
        val h: Int = 0,
        val card: String? = null,
        val found: Boolean = true,
        val extra: Int = 0,
        /** 状态栏窗本身在不在（和「读不读得到字」是两件事） */
        val barPresent: Boolean = false
    )

    /** 自家行数据的文字前缀（music，/ message，…）：用来把自己的承载窗摘出去 */
    private val ownRowText = Regex("^(music|message|call|download)[，,]")

    private fun isOwnRowText(s: String): Boolean = ownRowText.containsMatchIn(s.trim())

    /**
     * 判「实况卡片在展开」。**两条信号，取到哪条算哪条**：
     *
     * A. 状态栏窗自己长高（84 → 117）并且树里出现卡片正文。
     *    11:59 实测这条只在展开动画那 0.4~0.6 秒里成立，卡片落定后栏高自己缩回 84、
     *    文字也换回时钟/导航中 —— 所以它只能当「起手」，不能当「还在」。
     *
     * B. 屏幕顶部出现一扇通栏、贴顶、底边在 基线+40dp ~ 基线+220dp 的窗，
     *    而且里面的字不是我们的行数据。卡片是 `SurfaceControlViewHost` 画的，
     *    落定后真正留在窗口表里的是这一扇 —— 之前所有版本都没给它单独一条判据，
     *    一直拿自家那扇 236 高的承接窗当它，于是「自己推自己」。
     *
     * 两条都只认非自家窗：title 里有 bubblecapsule，或文字是 music，/ message， 开头的，直接跳过。
     */
    private fun detectCard(
        list: List<AccessibilityWindowInfo>,
        dm: DisplayMetrics,
        base: Int
    ): BarState {
        val clock = Regex("^\\d{1,2}[:：]\\d{2}$")
        val maxBarH = base + (120 * dm.density).toInt()
        val minCardExtra = (40 * dm.density).toInt()
        val maxCardExtra = (220 * dm.density).toInt()
        val growGate = (8 * dm.density).toInt()
        var foundAny = false
        var barSeen = false
        var hit: BarState? = null
        var idle: BarState? = null
        for (w in list) {
            val r = Rect()
            if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) continue
            if (w.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            // 通栏判定放宽到 6% / 94%：Flyme 12 的实况卡外框是 [50,122]-[1030,330]
            //（12-12 07:41 截图实测），左右各缩 50px，按 4% 的门槛会被当成「不够宽」漏掉。
            // 自家的承接窗只有 880px 宽（左右各 100px = 9.3%），仍然在门槛外。
            if (r.left > (dm.widthPixels * 0.06f).toInt()) continue
            if (r.right < (dm.widthPixels * 0.94f).toInt()) continue
            if (r.height() <= 0 || r.height() > (dm.heightPixels * 0.4f)) continue
            val isBar = r.top == 0 && r.height() in 50..maxBarH
            if (isBar) barSeen = true
            // 「贴顶」放宽到 基线+40dp：Flyme 12 的实况卡窗顶边在 122px（基线 84 + 38），
            // 原来卡在 base*2/3=56 会把它整扇漏掉。底边仍卡在基线+40dp..+220dp 里。
            val maybeCard = !isBar && r.top <= base + (40 * dm.density).toInt() &&
                r.bottom in (base + minCardExtra)..(base + maxCardExtra)
            if (!isBar && !maybeCard) continue
            foundAny = true
            val root = runCatching { w.root }.getOrNull() ?: continue
            val texts = ArrayList<String>(6)
            try {
                collectTexts(root, texts, 0, intArrayOf(80))
            } finally {
                runCatching { root.recycle() }
            }
            val title = runCatching { w.title?.toString() }.getOrNull().orEmpty()
            if (title.contains("bubblecapsule", true) || texts.any { isOwnRowText(it) }) continue
            val cardText = texts.firstOrNull { isCardText(it, clock) }
            val grow = r.height() - base
            val hitA = isBar && grow >= growGate && cardText != null
            val hitB = maybeCard && cardText != null
            val desc = (if (isBar) "栏" else "卡") +
                "[${r.left},${r.top}][${r.right},${r.bottom}]字=" +
                texts.joinToString("/").take(60) + if (hitA || hitB) "→展开" else "→收起"
            if (hitA || hitB) {
                val extra = (r.bottom - base).coerceIn(0, maxCardExtra)
                if (hit == null || extra > hit!!.extra) {
                    hit = BarState(true, desc, r.height(), cardText, true, extra)
                }
            } else if (idle == null) {
                idle = BarState(false, desc, r.height(), cardText, true, 0)
            }
        }
        if (!foundAny) return BarState(false, "没找到栏窗/卡片窗", found = false)
        return hit ?: idle
            ?: BarState(false, "栏窗在但读不到字", found = false, barPresent = barSeen)
    }

    /**
     * 是不是「只有展开态才会出现」的文字。
     *
     * 11:00 实测收集到的状态栏文案：
     *   收起：10:59 / 导航中 / 系统界面通知： / KB/S / 振铃器振动。 / 中国移动，信号满格。
     *   展开：沿凌兆路 / 向东出发
     * 前一组是状态栏图标自己挂的无障碍描述，始终都在（而且"中国移动，信号满格。"有 10 个字，
     * 光看长度会把收起判成展开），所以必须逐类排掉，只留下真正的卡片正文。
     */
    private fun isCardText(s: String, clock: Regex): Boolean {
        val t = s.trim()
        if (t.length < 4 || t.length > 24) return false
        if (clock.matches(t)) return false
        if (t.endsWith("。") || t.endsWith("：")) return false
        if (t.contains("系统界面通知")) return false
        if (t.contains("信号") || t.contains("振动") || t.contains("充电") ||
            t.contains("蓝牙") || t.contains("导航中") || t.contains("KB/S", true)
        ) return false
        if (t.none { it.isLetter() }) return false
        return true
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        depth: Int,
        budget: IntArray
    ) {
        if (depth > 8 || budget[0] <= 0 || out.size >= 6) return
        budget[0]--
        val t = runCatching { node.text?.toString() }.getOrNull()?.trim().orEmpty()
        val d = runCatching { node.contentDescription?.toString() }.getOrNull()?.trim().orEmpty()
        val s = if (t.isNotEmpty()) t else d
        if (s.isNotEmpty() && !out.contains(s)) out.add(s.take(18))
        val n = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until n) {
            if (budget[0] <= 0 || out.size >= 6) break
            val c = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectTexts(c, out, depth + 1, budget)
            runCatching { c.recycle() }
        }
    }

    /**
     * 单窗精取：事件里带了 `windowId`，直接问系统「就是这扇，它现在在哪」。
     *
     * 全表 `getWindows()` 在实况卡片上是会漏的（08:47 实测同一秒内 0/215/359 乱跳），
     * 而事件流本身一直在报这扇窗的变化。按 id 单取，拿的是系统刚刚通知过的那一扇，
     * 不受全表快照抖动影响。
     */
    fun sampleWindow(id: Int, hint: AccessibilityWindowInfo?) {
        // dev-481：这里**不再直接喂让位值**。
        // 12-11 全天实测已证明几何判据会锁到那扇 236 高的假窗，事件驱动喂值只会
        // 让它更快地把胶囊推走再弹回。让位统一由 tick() 里 detectCard() 判定。
        // 事件本身仍由 recordEvent() 记进事件史，诊断照旧。
    }

    /** 单扇窗的判据：返回它压过基线多少、以及不命中时的原因（诊断用） */
    private class Verdict(
        val extra: Int,
        val why: String?,
        val tag: String,
        val name: String,
        val bounds: String,
        val top: Int,
        val height: Int
    )

    private fun judge(w: AccessibilityWindowInfo, base: Int, dm: DisplayMetrics): Verdict {
        val r = Rect()
        if (!runCatching { w.getBoundsInScreen(r) }.isSuccess) {
            return Verdict(0, "取不到", "", "", "", 0, 0)
        }
        // title 是窗口自报的名字：自家承接窗建窗时设成 bubblecapsule_carrier，
        // 实况卡片则是空的或系统类名。先取出来，两条身份判定都要用。
        val title = runCatching { w.title?.toString() }.getOrNull().orEmpty()
        val tShort = title.substringAfterLast('.').take(24)
        // 换身份：自家承接窗把 title 设成 bubblecapsule_carrier（HostRowWindow /
        // MediaIslandView 建窗处），这里直接认名字，比任何几何推测都硬。
        // 12-11 10:00 实测：自己的窗是 type=2038、1080 通栏、236 高、贴顶，
        // 和实况卡片在几何上完全一样，只能靠身份区分。
        if (title.contains("bubblecapsule", ignoreCase = true)) {
            return Verdict(
                0, "自家窗", "ty${w.type}[${r.left},${r.top}][${r.right},${r.bottom}]«$tShort»",
                "", "${r.left},${r.top}][${r.right},${r.bottom}", r.top, r.height()
            )
        }
        // 活动标记只作诊断：无障碍窗口表没有「可见」这一个查询，能拿到的只有 isActive
        val act = runCatching { w.isActive() }.getOrDefault(false)
        val tag = "ty${w.type}${if (act) "A" else ""}[${r.left},${r.top}][${r.right},${r.bottom}]" +
            if (tShort.isNotEmpty()) "«$tShort»" else ""
        val minExtra = (16 * dm.density).toInt()
        val wideMin = (dm.widthPixels * 0.5f).toInt()
        // 「贴顶」这条判据同时负责把自家的窗摘出去，所以必须收得很紧。
        // 12-11 10:22 实测三者的 top：
        //   实况卡片 63（固定在状态栏下沿，base=84 上方 21px）
        //   宿主小面板 140、宿主大胶囊展开 166、花 -24（窄）
        // 以前给到 base+120dp（414）是为了容下卡片动画中间态，
        // 结果把自己的窗全放进来了 —— 它们被当成卡片推着跑，形成正反馈。
        // 收到 base+22dp（144）：卡片 63 过，自家大胶囊 166 / 面板 140 都过不来。
        val topMax = base + (22 * dm.density).toInt()
        // 满屏装饰层（通知面板 NotificationShade、手势区 EdgeBackView、状态栏容器）也是
        // 「贴顶 + 够宽 + 底边远在基线之下」。08:10 实测：无障碍报了 ty3 [0,0][1080,2400]，
        // 2316px 让位把胶囊推到屏幕中间。实况卡片是贴在状态栏下面的一条，不可能占满屏。
        val fullWinH = (dm.heightPixels * 0.4f).toInt()
        // dev-479 探针：顺手记一笔「这扇窗多高」，判据本身不看它
        noteHeight(r, w.type, base)
        // 实况卡片再高也就两三百 dp。09:14:58 抓到过 [0,239][1080,475]（extra 391px = 142dp），
        // 之前卡在 140dp 会把这种更高的展开态判成"太高"漏掉，放到 220dp。
        // 更主要的防呆在"通栏"那条：自己的大胶囊是 880 宽居中，过不了通栏。
        val maxExtra = (220 * dm.density).toInt()
        // 实况卡片是**通栏**的：08:21 唯一一次命中是 [0,63][1080,299]，左右各占满屏宽。
        // 而大胶囊自己是 880 宽居中（[100,…][980,…]），它也是 ty3、也贴顶、高度也过得了
        // maxExtra（常态底边 320 → extra 236px）。不加这道通栏条件就会「自己顶自己」。
        val barLeftMax = (dm.widthPixels * 0.04f).toInt()
        val barRightMin = (dm.widthPixels * 0.96f).toInt()
        val extra = (r.bottom - base).coerceAtLeast(0)
        val why = when {
            r.width() < wideMin || r.height() <= 0 -> "窄"
            r.height() > fullWinH -> "满屏"
            r.left > barLeftMax || r.right < barRightMin -> "不通栏"
            r.top > topMax -> "离顶远"
            extra < minExtra -> "没压基线"
            extra > maxExtra -> "太高"
            else -> null
        }
        val name = "ty${w.type}" + if (tShort.isNotEmpty()) "/$tShort" else ""
        return Verdict(
            extra, why, tag, name,
            "${r.left},${r.top}][${r.right},${r.bottom}", r.top, r.height()
        )
    }

    /**
     * 稳定化 + 对外回调。全表轮询和单窗精取都走这一个出口。
     *
     * 12-11 08:47 实测窗口表每 250ms 采样一次，结果在 0/215/216/217/359 之间乱跳
     * （同一秒四个不同值），实况卡片明明在屏上十来秒。直接跟着 raw 走，胶囊会原地抽动。
     * 这里改成「见到就不轻易丢 + 取中位数」：
     *   - 只要最近 600ms 内见过正值，就继续认为展开；
     *   - 采用最近 1.5 秒内所有正样本的中位数，滤掉 359 这种单次异常；
     *   - 连续 600ms 一次正值都没有，才归零（收起）。
     */
    private fun feed(raw: Int, name: String, dump: String, hard: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        // hard = 这一拍是「确认收起」：清空样本，立刻归零，不等保持窗口
        if (hard) {
            hitSamples.clear()
            hitSampleAt.clear()
        }
        if (raw > 0) {
            lastHitAt = now
            hitSamples += raw
            hitSampleAt += now
        }
        while (hitSampleAt.isNotEmpty() && now - hitSampleAt.first() > SAMPLE_KEEP_MS) {
            hitSamples.removeAt(0)
            hitSampleAt.removeAt(0)
        }
        val fresh = lastHitAt > 0L && now - lastHitAt <= HOLD_MS
        var settled: Int
        if (fresh && hitSamples.isNotEmpty()) {
            // 取最大值而不是中位数：实况卡片展开有动画，同一秒能抓到 215/234/272 三个高度
            // （09:14:58 实测）。中位数会在动画中途给出偏小的值，胶囊让位不够、被卡片压住。
            // 宁多不少——多让一点顶多多留一点缝，少让就是直接盖上去。
            settled = hitSamples.max()
        } else {
            settled = 0
            hitSamples.clear()
            hitSampleAt.clear()
        }
        // 注意：这里刻意不再用「通知里没有实况」当硬门控。
        // 09:14:28 实测通知会在一秒内连报 两次「有实况 / 无实况」，
        // 拿它当立刻归零的依据，等于把 3 秒保持整个绕过，让位史又变成 215/0 交替。
        lastExtra = settled
        // 让位值一变就记一行：用户点开实况再收起，回来能看见「展开那一下让了多少」
        if (settled != lastHitExtra) {
            lastHitExtra = settled
            // 时间链：让位值本身变了才记一条（探测 → 判决）
            IslandTapDiag.recordEvent(
                service,
                "让位",
                "${settled}px",
                "无障碍",
                if (settled > 0) "raw=$raw 样本=${hitSamples.size} $name"
                else "连续 ${HOLD_MS}ms 没有新样本，归零"
            )
            hitHist.add(
                "${fmt.format(java.util.Date())} ${settled}px" +
                    if (settled > 0) "（$name）" else "（无）"
            )
            hitHistAt.add(now)
            while (hitHist.size > HIT_MAX) {
                hitHist.removeAt(0)
                hitHistAt.removeAt(0)
            }
            while (hitHistAt.isNotEmpty() && now - hitHistAt.first() > HIST_KEEP_MS) {
                hitHist.removeAt(0)
                hitHistAt.removeAt(0)
            }
        }
        lastDump = dump
        LiveReserve.onA11yState(
            settled,
            if (settled > 0) name else "无障碍：没有展开的实况卡片",
            dump + if (raw != settled) " ｜稳=${settled}px(原$raw)" else ""
        )
    }

    /** 服务是不是在系统设置里被勾上了（没勾时 attach 永远不会来） */
    fun isEnabled(context: Context): Boolean {
        if (service != null) return true
        val expected = "${context.packageName}/${LiveWindowA11yService::class.java.name}"
        val enabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull().orEmpty()
        return enabled.split(':').any { it.equals(expected, true) }
    }

    /** 跳到系统无障碍设置，让用户自己勾 */
    fun openSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
