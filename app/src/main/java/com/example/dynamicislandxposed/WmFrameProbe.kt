package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.HardwareBuffer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.lang.ref.WeakReference
import kotlin.math.roundToInt
import java.util.WeakHashMap

/**
 * 系统框架（system_server）侧的窗框探针。
 *
 * 为什么走到这一步：
 * - SystemUI 进程里 88 扇窗全扫过，桌面那张实况卡一扇都不在里面；
 * - `dumpsys window` 被 Flyme 裁掉了 mFrame，只留 mAttrs；
 * - `dumpsys input` 在 Flyme 上也把窗口表整段删了（dev-529 实测「表里没有 Window #」）；
 * - 无障碍用户不开，把探针装进画卡那个进程（Aicy / 系统界面）又要改作用域。
 *
 * system_server 的 WindowState 是唯一「所有进程的窗都在它手里」的地方：
 * 挂 setWindowFrames / getFrame，就能拿到每一扇窗的真实像素框和 mAttrs.packageName。
 * 只读，只在 `系统框架` 已经在模块作用域里时才生效；没勾就是一行「没装载」，不影响别的。
 *
 * 每 800ms 心跳一次，把当前算出来的卡底报给 App（0 = 没有卡片窗），
 * 顺便带一行「谁在这一带开窗」的说明，诊断里能直接看出是不是那张卡。
 */
object WmFrameProbe {

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    /** WindowState → 它最近一次的框。弱引用，窗没了就自动掉 */
    private val entries = WeakHashMap<Any, Entry>()

    private var context: Context? = null
    private var hookCount = 0

    private class Entry(
        var l: Int,
        var t: Int,
        var r: Int,
        var b: Int,
        var pkg: String,
        var type: Int,
        var title: String,
        var at: Long
    )

    /** 装载自检：失败也要把原因发回 App，否则诊断里只有一句「没装载」，分不清是哪一步断的 */
    @Volatile
    private var state = "未尝试"

    fun install(cl: ClassLoader) {
        state = "开始装载"
        context = systemContext()
        if (context == null) state = "拿不到 systemContext"
        val cls = Hooks.findClass("com.android.server.wm.WindowState", cl) ?: run {
            state = "找不到 WindowState（cl=${cl.javaClass.simpleName}）"
            Hooks.log("wm: 找不到 WindowState")
            sendHello()
            return
        }
        var n = 0
        for (m in cls.declaredMethods) {
            if (m.isSynthetic) continue
            when (m.name) {
                "setWindowFrames", "setFrame", "setFrames", "layoutFrame" -> {
                    if (Hooks.hookMethod(m) { p -> onTouched(p, true) }) n++
                }
                // getFrame 被输入链路高频调用：它既是「这扇窗还在」的心跳，也是最稳的取值点
                "getFrame", "getVisibleBounds", "getBounds" -> {
                    if (Hooks.hookMethod(m) { p -> onTouched(p, false) }) n++
                }
                "removeIfPossible", "removeImmediately" -> {
                    if (Hooks.hookMethod(m) { p -> onRemoved(p) }) n++
                }
            }
        }
        hookCount = n
        state = "hooks=$n"
        sendHello()
        startBeat()
        Hooks.log("wm: WindowState hooks=$n")
    }

    // ---------------------------------------------------------------- 钩子

    /** 通知栏窗的 WindowState：只认一次，之后每拍直接问它，避免 entries 增删导致「没见/显/隐」乱跳 */
    @Volatile
    private var shadeWs: java.lang.ref.WeakReference<Any>? = null

    private fun onTouched(p: HookParam, setter: Boolean) {
      try {
        val ws = p.thisObject ?: return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val e = entries[ws]
            // 高频采样节流：同一扇窗 200ms 内只记一次，避免 getFrame 每帧都进来
            if (e != null && now - e.at < 200L && e.b > 0) return
            val target = e ?: Entry(0, 0, 0, 0, "", 0, "", now).also { entries[ws] = it }
            val ok = readFromArgs(target, p)
                || readFromResult(target, p)
                || readFromWindowState(target, ws)
            if (ok) {
                target.at = now
                target.pkg = attrsPkg(ws)
                target.type = attrsType(ws)
                target.title = attrsTitle(ws)
            }
        }
      } catch (_: Throwable) {
        // 钩子里的任何异常都不能漏进 system_server
      }
    }

    private fun onRemoved(p: HookParam) {
        try {
            val ws = p.thisObject ?: return
            synchronized(lock) { entries.remove(ws) }
        } catch (_: Throwable) {
        }
    }

    private fun readFromArgs(e: Entry, p: HookParam): Boolean {
        val args = p.args ?: return false
        if (args.size == 4 && args.all { it is Int }) {
            e.l = args[0] as Int; e.t = args[1] as Int
            e.r = args[2] as Int; e.b = args[3] as Int
            return true
        }
        // setWindowFrames(WindowFrames frames, ...) / 带 Rect 的调用
        for (a in args) {
            if (a is android.graphics.Rect) {
                if ((a.right - a.left) <= 0) continue
                e.l = a.left; e.t = a.top; e.r = a.right; e.b = a.bottom
                return true
            }
            val f = Hooks.getObjectField(a ?: continue, "mFrame") as? android.graphics.Rect ?: continue
            if ((f.right - f.left) <= 0) continue
            e.l = f.left; e.t = f.top; e.r = f.right; e.b = f.bottom
            return true
        }
        return false
    }

    private fun readFromResult(e: Entry, p: HookParam): Boolean {
        val r = p.result as? android.graphics.Rect ?: return false
        if ((r.right - r.left) <= 0) return false
        e.l = r.left; e.t = r.top; e.r = r.right; e.b = r.bottom
        return true
    }

    private fun readFromWindowState(e: Entry, ws: Any): Boolean {
        val frames = Hooks.getObjectField(ws, "mWindowFrames") ?: return false
        val f = Hooks.getObjectField(frames, "mFrame") as? android.graphics.Rect ?: return false
        if ((f.right - f.left) <= 0) return false
        e.l = f.left; e.t = f.top; e.r = f.right; e.b = f.bottom
        return true
    }

    private fun attrsPkg(ws: Any): String {
        val attrs = Hooks.getObjectField(ws, "mAttrs") ?: return ""
        return runCatching {
            (attrs as android.view.WindowManager.LayoutParams).packageName?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun attrsType(ws: Any): Int {
        val attrs = Hooks.getObjectField(ws, "mAttrs") ?: return 0
        return runCatching { (attrs as android.view.WindowManager.LayoutParams).type }.getOrDefault(0)
    }

    private fun attrsTitle(ws: Any): String {
        val attrs = Hooks.getObjectField(ws, "mAttrs") ?: return ""
        return runCatching {
            (attrs as android.view.WindowManager.LayoutParams).title?.toString().orEmpty()
        }.getOrDefault("")
    }

    /**
     * 这扇窗归谁：mOwnerUid（窗口 uid）+ mSession.mUid/mPid（真正 addWindow 的那个进程）。
     * pkg 为空时靠它认人——实况卡那种窗 attrs 里常常不带包名。
     */
    private fun ownerHint(ws: Any): String = runCatching {
        val uid = Hooks.getObjectField(ws, "mOwnerUid") as? Int ?: -1
        val sess = Hooks.getObjectField(ws, "mSession")
        val suid = sess?.let { Hooks.getObjectField(it, "mUid") as? Int } ?: -1
        val pid = sess?.let { Hooks.getObjectField(it, "mPid") as? Int } ?: -1
        val name = if (suid > 0) runCatching {
            context?.packageManager?.getNameForUid(suid)
        }.getOrNull().orEmpty().substringAfterLast(':').take(12) else ""
        "u$uid/s$suid/p$pid${if (name.isEmpty()) "" else "/$name"}"
    }.getOrDefault("u?")

    // ---------------------------------------------------------------- 心跳

    // ---------------------------------------------------------------- 折射条带（大胶囊 + 小胶囊）

    /**
     * dev-904：system_server 直接从 WMS 取前台应用窗的 SurfaceControl，
     * 用 ScreenCapture.LayerCaptureArgs（Android 14+）只截这扇应用窗的图层子树，
     * 缩 0.5 后走管道交给 App/宿主。
     *
     * 为什么不再抓整屏：整屏 captureDisplay/captureLayers 会把 SystemUI 自己的
     * 大胶囊、状态栏一起拍进去，而 Flyme 上 SkipScreenshot 对系统截屏无效，
     * 排除自身层很麻烦；窗口图层只含目标应用自己的内容，天然不含我们的胶囊。
     *
     * 节奏：只在看到 bubblecapsule 宿主窗时抓，30ms 一拍（上限 ~30fps，实际受
     * SurfaceFlinger capture + 管道拷贝限制约 20~30fps）；没有胶囊窗就待机，
     * 不常驻 30fps 抓屏。
     */
    private val STRIP_INTERVAL_MS = 30L
    private val STRIP_IDLE_MS = 120L
    private val STRIP_MIN_SLEEP_MS = 5L

    @Volatile
    private var stripOn = false

    @Volatile
    private var stripNote = "未开始"
    @Volatile
    private var stripState = "待机"
    @Volatile
    private var stripSeenHost = false
    @Volatile
    private var stripMode = ""
    // dev-909：LayerCaptureArgs 默认会把根图层之上的浮层一起拍进来（宿主大胶囊自己也在里面），
    // 必须显式关掉，只抓目标应用窗子树。
    @Volatile private var stripOnlyWindow = "未设"
    // dev-912：实际抓帧用的 SurfaceControl 来源 + system_server 侧解码后的像素探针
    @Volatile private var stripSurfaceSrc = ""
    @Volatile private var stripImgDiag = ""
    @Volatile
    private var stripTarget = ""
    @Volatile
    private var stripTargetHist = "-"
    private var stripLastTarget = ""

    // dev-1396 §19.568：按 WMS 焦点/顶层 Activity 选抓帧目标，避免桌面时抓到后台残留应用窗。
    @Volatile private var focusDiag = "-"
    @Volatile private var desktopFallbackCnt = 0L
    @Volatile private var staleWindowSkipCnt = 0L
    @Volatile private var focusMissCnt = 0L
    private var wmsRef: java.lang.ref.WeakReference<Any>? = null
    private var lastFocusedAppRef: java.lang.ref.WeakReference<Any>? = null
    @Volatile private var lastFocusedPkg = ""
    @Volatile
    private var stripOk = 0L
    @Volatile
    private var stripFail = 0L
    @Volatile
    private var stripFps = 0
    @Volatile
    private var stripCostMs = 0L
    private var stripLastAt = 0L
    private var stripLastGap = 0L
    private var stripRateAt = 0L
    private var stripRateCount = 0
    private var powerManager: PowerManager? = null
    @Volatile
    private var powerAt = 0L
    @Volatile
    private var interactive = true

    fun startGlassStrip() {
        if (stripOn) return
        stripOn = true
        Thread {
            stripRateAt = 0L
            while (stripOn) {
                if (context == null) context = systemContext()
                if (context == null) {
                    stripState = "无ctx"
                    SystemClock.sleep(300L)
                    continue
                }
                val t0 = SystemClock.elapsedRealtime()
                if (!captureDemand()) {
                    SystemClock.sleep(STRIP_IDLE_MS)
                    continue
                }
                grabStripOnce()
                val cost = SystemClock.elapsedRealtime() - t0
                // dev-915：应用窗与桌面合成统一按 30ms 节拍尝试（上限 ~30fps）
                val wait = (STRIP_INTERVAL_MS - cost).coerceAtLeast(STRIP_MIN_SLEEP_MS)
                SystemClock.sleep(wait)
            }
        }.apply { isDaemon = true; name = "bc-strip" }.start()
    }

    private fun screenOn(): Boolean {
        val ctx = context ?: return false
        val now = SystemClock.elapsedRealtime()
        if (now - powerAt > 1000L || powerManager == null) {
            val pm = runCatching {
                ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            }.getOrNull()
            powerManager = pm
            interactive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
            powerAt = now
        }
        return interactive
    }

    /** 宿主胶囊窗（title=bubblecapsule_*）在屏，或（dev-1073 §19.236）通知玻璃开且通知面板在屏，才需要高刷新帧；否则待机 */
    private fun captureDemand(): Boolean {
        if (!screenOn()) {
            stripState = "息屏"
            stripSeenHost = false
            shadeGlassDemand = false
            return false
        }
        val ctx = context ?: return false
        val has = synchronized(lock) {
            entries.entries.any { (ws, e) ->
                (e.title.startsWith("bubblecapsule") || legacyCapsuleOverlay(e)) &&
                    e.r > e.l && e.b > e.t && visible(ws)
            }
        }
        stripSeenHost = has
        // dev-1073 §19.236：通知玻璃开关 + 通知面板可见性也要参与需求判断，所以先把配置取回来（1s 缓存）
        queryGlassConfig(ctx)
        val shadeGlass = shadeGlassOn && shadePanelVisible()
        shadeGlassDemand = shadeGlass
        // dev-1389 §19.560：编辑/独编面板活跃时 App 侧标记停抓，直接跳过后续抓帧（不选窗、不抓 Surface）。
        if (stripCapturePause) {
            stripPauseSkipCnt++
            stripState = "编辑停抓"
            return false
        }
        if (!has && !shadeGlass) {
            stripState = "待机"
            return false
        }
        // dev-1044：这里只控制 root/system_server 低延迟条带；壁纸源开启或透镜关闭时不抓。
        // dev-1080 §19.246：通知中心不再作为例外（壁纸源开时通知中心跟随壁纸，不空转抓条带）。
        if (!stripLiveOn) {
            stripState = "实时帧关"
            return false
        }
        // dev-914：前台没有普通应用窗时，桌面/应用抽屉改为抓「壁纸层 + 启动器层」合成，
        // 不能再像 dev-905 那样直接判「桌面/无应用窗」导致桌面完全没有条带快照
        if (pickAppWindow() == null) {
            if (pickDesktop() == null) {
                stripState = "桌面/无应用窗"
                return false
            }
            stripState = "抓帧(桌面)"
            return true
        }
        stripState = "抓帧"
        return true
    }

    /** dev-1073 §19.236：通知面板（ty2040，既有 shadeWs 弱引用）当前是否在屏 */
    private fun shadePanelVisible(): Boolean {
        val sw = shadeWs?.get() ?: return false
        return runCatching { visible(sw) }.getOrDefault(false)
    }

    /** 老版本/ROM 可能不给 title：SystemUI 的顶部 2038 窄条窗也当宿主胶囊窗 */
    private fun legacyCapsuleOverlay(e: Entry): Boolean =
        e.title.isEmpty() && e.type == 2038 && e.pkg == "com.android.systemui" &&
            (e.r - e.l) >= 600 && (e.b - e.t) in 100..500 && e.t <= 420

    private fun grabStripOnce() {
        val ctx = context ?: return
        val t0 = SystemClock.elapsedRealtime()
        val result = runCatching { captureStrip(ctx) }
        val cost = SystemClock.elapsedRealtime() - t0
        stripCostMs = cost
        if (result.isSuccess) {
            stripOk++
            val now = SystemClock.elapsedRealtime()
            if (stripLastAt > 0L) stripLastGap = now - stripLastAt
            stripLastAt = now
            stripNote = "ok"
            stripRateCount++
            if (stripRateAt == 0L) stripRateAt = now
            else if (now - stripRateAt >= 1000L) {
                stripFps = (stripRateCount * 1000L / (now - stripRateAt)).toInt()
                stripRateAt = now
                stripRateCount = 0
            }
        } else {
            stripFail++
            val e = result.exceptionOrNull()
            stripNote = "失败:" + (e?.let { errText(it) } ?: "返回false")
        }
    }

    private fun errText(t: Throwable): String {
        var c = t
        while (c is java.lang.reflect.InvocationTargetException && c.targetException != null) {
            c = c.targetException
        }
        return c.javaClass.simpleName + ":" + (c.message ?: "").replace('\n', ' ').take(90)
    }

    /** 一扇够大的「应用窗」：type 1..99（Activity/Dialog），弱引用只在本拍内使用 */
    private class AppWindow(
        val ws: Any,
        val pkg: String,
        val l: Int,
        val t: Int,
        val w: Int,
        val h: Int,
        val layer: Int
    )

    /** dev-908：最近一次选窗的候选列表，写进 wm 诊断，排查「抓到了后台旧窗」 */
    @Volatile
    private var appCandDiag = "-"

    /** dev-1082 §19.250：本拍合成进条带的其他应用悬浮窗/PiP 小窗 */
    @Volatile
    private var overlayDiag = "-"
    @Volatile
    private var stripComposeCount = 0

    private class FocusInfo(
        val app: Any?,
        val appPkg: String,
        val curWs: Any?,
        val curPkg: String,
        val home: Boolean,
        val why: String
    )

    private fun isSystemUiPkg(p: String): Boolean =
        p == "com.android.systemui" || p == "com.flyme.systemui" || p.contains("systemui", true)

    private fun isLauncherPkg(p: String): Boolean {
        val low = p.lowercase()
        return low.contains("launcher") || low == "com.android.home" || low.endsWith(".home")
    }

    private fun exiting(ws: Any): Boolean =
        Hooks.getObjectField(ws, "mAnimatingExit") == true ||
            Hooks.getObjectField(ws, "mDestroying") == true ||
            Hooks.getObjectField(ws, "mRemoved") == true

    /** ActivityRecord 包名：多字段兜底，Android/Flyme 字段名不同也不至于空。 */
    private fun activityPkg(ar: Any?): String {
        ar ?: return ""
        for (n in arrayOf("packageName", "mPackageName")) {
            val v = Hooks.getObjectField(ar, n)
            if (v is String && v.isNotEmpty()) return v
        }
        val info = Hooks.getObjectField(ar, "mInfo") ?: Hooks.getObjectField(ar, "info")
        if (info != null) {
            val v = Hooks.getObjectField(info, "packageName")
            if (v is String && v.isNotEmpty()) return v
        }
        val comp = Hooks.getObjectField(ar, "mActivityComponent")
        if (comp != null) {
            val v = Hooks.getObjectField(comp, "packageName") ?: runCatching {
                comp.javaClass.getMethod("getPackageName").invoke(comp)
            }.getOrNull()
            if (v is String && v.isNotEmpty()) return v
        }
        val m = Regex("([A-Za-z][\\w]+(?:\\.[\\w]+)+)/").find(ar.toString())
        if (m != null) return m.groupValues[1]
        return ""
    }

    /** WindowState.mWmService 缓存：system_server 内可直接读焦点字段。 */
    private fun findWms(): Any? {
        wmsRef?.get()?.let { return it }
        synchronized(lock) {
            for (ws in entries.keys) {
                val w = Hooks.getObjectField(ws, "mWmService") ?: Hooks.getObjectField(ws, "mService")
                val name = w?.javaClass?.name ?: continue
                if (name.contains("WindowManagerService")) {
                    wmsRef = java.lang.ref.WeakReference(w)
                    return w
                }
            }
        }
        return null
    }

    /** Android 版本差异兜底：RootWindowContainer.mChildren / mDisplayContents 里取主显示 DisplayContent */
    private fun scanDisplayContent(root: Any): Any? {
        val topId = (Hooks.getObjectField(root, "mTopFocusedDisplayId") as? Int) ?: 0
        val found = ArrayList<Any>(2)
        fun add(o: Any?) {
            if (o == null) return
            val n = o.javaClass.name
            if (n.contains("DisplayContent")) found.add(o)
        }
        fun scan(container: Any?) {
            container ?: return
            when (container) {
                is Array<*> -> container.forEach { add(it) }
                is Iterable<*> -> container.forEach { add(it) }
                is Map<*, *> -> container.values.forEach { add(it) }
                is android.util.SparseArray<*> -> {
                    for (i in 0 until container.size()) add(container.valueAt(i))
                }
                is android.util.ArrayMap<*, *> -> {
                    for (i in 0 until container.size) add(container.valueAt(i))
                }
                else -> {
                    val f = container.javaClass.fields.firstOrNull { it.name == "mDisplay" }
                    add(f?.let { runCatching { it.get(container) }.getOrNull() })
                }
            }
        }
        for (field in arrayOf("mChildren", "mDisplayContents", "mDisplays")) {
            scan(Hooks.getObjectField(root, field))
        }
        if (found.isEmpty()) return null
        for (d in found) {
            val id = (Hooks.getObjectField(d, "mDisplayId") as? Int) ?: -1
            if (id == topId) return d
        }
        return found.first()
    }

    /**
     * dev-1396 §19.568：当前前台焦点。优先 WMS/DisplayContent 的 mCurrentFocus、
     * mFocusedApp；通知栏/状态栏获焦时沿用最近一次真实应用/桌面焦点。
     * 焦点未知时返回空并保守走桌面/不抓，不能靠 layer 猜后台残留窗。
     */
    private fun resolveFocus(): FocusInfo {
        val wms = findWms()
        var cur: Any? = null
        var app: Any? = null
        if (wms != null) {
            cur = Hooks.getObjectField(wms, "mCurrentFocus") ?: Hooks.getObjectField(wms, "mFocusedWindow")
            app = Hooks.getObjectField(wms, "mFocusedApp")
            if (cur == null || app == null) {
                val root = Hooks.getObjectField(wms, "mRoot")
                var dc: Any? = null
                if (root != null) {
                    dc = runCatching {
                        findNoArgMethod(root.javaClass, "getTopFocusedDisplayContent")?.invoke(root)
                    }.getOrNull()
                        ?: Hooks.getObjectField(root, "mTopFocusedDisplayContent")
                        ?: Hooks.getObjectField(root, "mFocusedDisplayContent")
                }
                if (dc == null) {
                    dc = Hooks.getObjectField(wms, "mFocusedDisplayContent")
                        ?: Hooks.getObjectField(wms, "mTopFocusedDisplayContent")
                        ?: runCatching {
                            findNoArgMethod(wms.javaClass, "getDefaultDisplayContentLocked")?.invoke(wms)
                        }.getOrNull()
                }
                if (dc == null && root != null) dc = scanDisplayContent(root)
                if (dc != null) {
                    if (cur == null) {
                        cur = Hooks.getObjectField(dc, "mCurrentFocus")
                            ?: Hooks.getObjectField(dc, "mFocusedWindow")
                    }
                    if (app == null) app = Hooks.getObjectField(dc, "mFocusedApp")
                }
                if (cur == null && root != null) cur = Hooks.getObjectField(root, "mCurrentFocus")
                if (app == null && root != null) app = Hooks.getObjectField(root, "mFocusedApp")
            }
        }
        val curPkg = cur?.let { runCatching { attrsPkg(it) }.getOrDefault("") }.orEmpty()
        val curType = cur?.let { runCatching { attrsType(it) }.getOrDefault(0) } ?: 0
        val curIsApp = cur != null && curType in 1..99 && curPkg.isNotEmpty() && !isSystemUiPkg(curPkg)
        var appPkg = activityPkg(app)
        if (curIsApp) {
            // 当前焦点窗本身是普通应用（含弹窗/对话框），比可能滞后的 mFocusedApp 更直接
            val curAr = Hooks.getObjectField(cur!!, "mActivityRecord")
            val needCur = app == null || (curAr != null && app !== curAr) || appPkg.isEmpty()
            if (needCur) {
                app = curAr ?: cur
                appPkg = curPkg
            }
        } else if (app == null && !appPkg.isEmpty()) {
            appPkg = ""
        }
        if (app != null && appPkg.isNotEmpty() && !isSystemUiPkg(appPkg)) {
            lastFocusedAppRef = java.lang.ref.WeakReference(app)
            lastFocusedPkg = appPkg
        }
        if (cur != null && curType in 1..99 && isLauncherPkg(curPkg)) {
            return FocusInfo(null, curPkg, cur, curPkg, true, "焦窗桌面")
        }
        if (appPkg.isNotEmpty()) {
            if (isLauncherPkg(appPkg)) return FocusInfo(null, appPkg, cur, curPkg, true, "焦点桌面")
            if (!isSystemUiPkg(appPkg)) {
                return FocusInfo(app, appPkg, cur, curPkg, false, if (curIsApp) "焦窗应用" else "焦点应用")
            }
        }
        val lastPkg = lastFocusedPkg
        if (lastPkg.isNotEmpty()) {
            if (isLauncherPkg(lastPkg)) return FocusInfo(null, lastPkg, cur, curPkg, true, "上次桌面")
            if (!isSystemUiPkg(lastPkg)) {
                return FocusInfo(lastFocusedAppRef?.get(), lastPkg, cur, curPkg, false, "上次应用")
            }
        }
        if (curIsApp) return FocusInfo(cur, curPkg, cur, curPkg, false, "当前窗应用")
        return FocusInfo(null, "", cur, curPkg, false, "焦点未知")
    }

    private fun pickAppWindow(count: Boolean = false): AppWindow? {
        val ctx = context ?: return null
        val dm = ctx.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        val fs = resolveFocus()
        focusDiag = "${fs.why} 焦=${fs.curPkg.substringAfterLast('.').take(12)}" +
            "/app=${fs.appPkg.substringAfterLast('.').take(12)}"
        if (fs.home) return null
        var best: AppWindow? = null
        var bestLayer = Int.MIN_VALUE
        var bestArea = 0L
        var skipped = 0
        val cand = ArrayList<Pair<Int, String>>()
        synchronized(lock) {
            for ((ws, e) in entries) {
                if (e.type !in 1..99) continue
                if (e.pkg.isEmpty() || isSystemUiPkg(e.pkg)) continue
                val w = e.r - e.l
                val h = e.b - e.t
                if (w <= 0 || h <= 0) continue
                if (w < sw * 0.65f || h < sh * 0.35f) continue
                val did = Hooks.getObjectField(ws, "mDisplayId") as? Int
                if (did != null && did != 0) { skipped++; continue }
                if (exiting(ws)) { skipped++; continue }
                val layer = (Hooks.getObjectField(ws, "mLayer") as? Int) ?: 0
                val vv = Hooks.getObjectField(ws, "mViewVisibility") as? Int
                val hs = Hooks.getObjectField(ws, "mHasSurface") as? Boolean
                val av = activityVisible(ws)
                val flag = "${if (visible(ws)) "V" else "-"}${if (hs == false) "s" else "s+"}v${vv ?: "?"}a${if (av == false) "-" else "+"}"
                if (cand.size < 6) cand.add(layer to "${e.pkg.substringAfterLast('.').take(12)}:L$layer:$flag:${w}x$h@${e.t}")
                if (!visible(ws)) continue
                // 桌面窗层不含壁纸（透明区 alpha=0），采玻璃会黑块；桌面交给 pickDesktop 合成
                if (isLauncherPkg(e.pkg)) continue
                val ar = Hooks.getObjectField(ws, "mActivityRecord")
                val matched = when {
                    fs.app != null || fs.appPkg.isNotEmpty() -> {
                        (fs.app === ws) || (fs.app != null && ar != null && ar === fs.app) ||
                            (fs.appPkg.isNotEmpty() && e.pkg == fs.appPkg)
                    }
                    fs.curWs != null -> ws === fs.curWs || (fs.curPkg.isNotEmpty() && e.pkg == fs.curPkg)
                    else -> false
                }
                if (!matched) { skipped++; continue }
                val area = w.toLong() * h.toLong()
                if (layer > bestLayer || (layer == bestLayer && area > bestArea)) {
                    bestLayer = layer
                    bestArea = area
                    best = AppWindow(ws, e.pkg, e.l, e.t, w, h, layer)
                }
            }
            if (fs.app == null && fs.appPkg.isEmpty() && fs.curWs == null && best == null) {
                if (count) focusMissCnt++
            }
        }
        if (count && skipped > 0) staleWindowSkipCnt += skipped
        appCandDiag = if (cand.isEmpty()) "-" else cand.sortedByDescending { it.first }
            .joinToString(";") { it.second }
        return best
    }

    /** 桌面合成所需的两层：壁纸窗(type=2013) + 启动器窗 */
    private class DesktopWindows(val wallpaper: AppWindow?, val launcher: AppWindow?)

    /**
     * dev-914：桌面窗口层本身不含壁纸（透明区会露黑），但壁纸也是一个独立 WindowState（type=2013）。
     * 把壁纸层和 launcher 层分别抓出来在 system_server 里合成，就能得到干净的桌面底图：
     * 不含大胶囊 overlay，又有真实壁纸和图标。
     */
    private fun pickDesktop(): DesktopWindows? {
        val ctx = context ?: return null
        val dm = ctx.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        var wall: AppWindow? = null
        var wallArea = 0L
        var launch: AppWindow? = null
        var launchLayer = Int.MIN_VALUE
        var launchArea = 0L
        val bits = ArrayList<String>()
        synchronized(lock) {
            for ((ws, e) in entries) {
                val w = e.r - e.l
                val h = e.b - e.t
                if (w <= 0 || h <= 0) continue
                val layer = (Hooks.getObjectField(ws, "mLayer") as? Int) ?: 0
                val isWallpaper = e.type == 2013 ||
                    e.pkg.contains("wallpaper", ignoreCase = true)
                if (isWallpaper) {
                    if (w < sw * 0.5f || h < sh * 0.5f) continue
                    val hs = Hooks.getObjectField(ws, "mHasSurface") as? Boolean
                    if (hs == false) continue
                    val area = w.toLong() * h.toLong()
                    if (bits.size < 8) bits.add("W:${e.pkg.substringAfterLast('.').take(10)}:t${e.type}:L$layer:${w}x$h@${e.l},${e.t}")
                    if (area > wallArea) {
                        wallArea = area
                        wall = AppWindow(ws, e.pkg, e.l, e.t, w, h, layer)
                    }
                    continue
                }
                if (e.type !in 1..99) continue
                if (e.pkg.isEmpty() || e.pkg == "com.android.systemui" || e.pkg == "com.flyme.systemui") continue
                if (!e.pkg.contains("launcher", ignoreCase = true)) continue
                if (w < sw * 0.65f || h < sh * 0.35f) continue
                if (!visible(ws)) continue
                val area = w.toLong() * h.toLong()
                if (bits.size < 8) bits.add("L:${e.pkg.substringAfterLast('.').take(10)}:t${e.type}:L$layer:${w}x$h@${e.l},${e.t}")
                if (layer > launchLayer || (layer == launchLayer && area > launchArea)) {
                    launchLayer = layer
                    launchArea = area
                    launch = AppWindow(ws, e.pkg, e.l, e.t, w, h, layer)
                }
            }
        }
        if (bits.isNotEmpty()) appCandDiag = "桌[" + bits.joinToString(";") + "] " + appCandDiag.take(80)
        if (wall == null && launch == null) return null
        return DesktopWindows(wall, launch)
    }

    /** 活动记录侧可见性：后台栈里的 Activity 即使 WindowState 还残留，也不该当抓帧目标 */
    private fun activityVisible(ws: Any): Boolean? {
        val ar = Hooks.getObjectField(ws, "mActivityRecord") ?: return null
        val vr = Hooks.getObjectField(ar, "mVisibleRequested") as? Boolean
        if (vr == false) return false
        val vis = Hooks.getObjectField(ar, "mVisible") as? Boolean
        if (vis == false) return false
        val m = findNoArgMethod(ar.javaClass, "isVisible")
        if (m != null) {
            val r = runCatching { m.invoke(ar) as? Boolean }.getOrNull()
            if (r == false) return false
        }
        return true
    }

    /**
     * WindowState → 候选 SurfaceControl 列表（带来源名）。
     * dev-912：getClientViewRootSurface / getSurfaceControl / mWinAnimator.mSurfaceControl 都试；
     * 抓出来全 0 时继续试下一个，并把最终用的来源写进诊断。
     */
    private fun resolveSurfaces(ws: Any): List<Pair<String, Any>> {
        val out = ArrayList<Pair<String, Any>>()
        val seen = java.util.IdentityHashMap<Any, Boolean>()
        fun add(name: String, v: Any?) {
            if (!isSurfaceControl(v)) return
            val vv = v ?: return
            if (seen.containsKey(vv)) return
            seen[vv] = true
            out.add(name to vv)
        }
        for (n in arrayOf("getClientViewRootSurface", "getSurfaceControl")) {
            val m = findNoArgMethod(ws.javaClass, n) ?: continue
            add(n, runCatching { m.invoke(ws) }.getOrNull())
        }
        val anim = Hooks.getObjectField(ws, "mWinAnimator")
        val controller = anim?.let { Hooks.getObjectField(it, "mSurfaceController") }
        val holders = listOf(
            Triple("ws", ws, ""),
            Triple("anim", anim, ""),
            Triple("ctrl", controller, "")
        )
        for ((tag, h, _) in holders) {
            if (h == null) continue
            for (field in arrayOf("mSurfaceControl", "mSurface")) {
                add("$tag.$field", Hooks.getObjectField(h, field))
            }
        }
        return out
    }

    /** 原始 RGBA 缓冲是否全 0（透明/黑），用于判断这次抓帧是否拿到内容 */
    private fun looksBlank(b: ByteArray): Boolean {
        val n = b.size / 4
        if (n <= 0) return true
        val step = (n / 1024).coerceAtLeast(1)
        var i = 0
        while (i < n) {
            val o = i * 4
            if (b[o].toInt() != 0 || b[o + 1].toInt() != 0 ||
                b[o + 2].toInt() != 0 || b[o + 3].toInt() != 0
            ) return false
            i += step
        }
        return true
    }

    private fun imageProbe(b: ByteArray, w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "-"
        val x = (w / 2).coerceIn(0, w - 1)
        val y = (h / 2).coerceIn(0, h - 1)
        val o = (y * w + x) * 4
        val hex = if (o + 3 < b.size) {
            "%02X%02X%02X%02X".format(
                b[o].toInt() and 255, b[o + 1].toInt() and 255,
                b[o + 2].toInt() and 255, b[o + 3].toInt() and 255
            )
        } else "-"
        val n = w * h
        val step = (n / 1024).coerceAtLeast(1)
        var i = 0
        var nz = 0
        var cnt = 0
        while (i < n) {
            val q = i * 4
            cnt++
            if (b[q].toInt() != 0 || b[q + 1].toInt() != 0 ||
                b[q + 2].toInt() != 0 || b[q + 3].toInt() != 0
            ) nz++
            i += step
        }
        return "样=$hex 非零=$nz/$cnt"
    }

    /** 抓一层并解码成 ARGB8888 原始字节；reuse 尺寸匹配时不再分配 */
    private fun decodeLayer(layer: Any, rect: Rect, scale: Float, reuse: ByteArray?): Triple<ByteArray, Int, Int> {
        val buf = captureLayerBuffer(layer, rect, scale)
        var bmp: Bitmap? = null
        var out: Bitmap? = null
        var hb: HardwareBuffer? = null
        try {
            hb = buf.javaClass.getMethod("getHardwareBuffer").invoke(buf) as? HardwareBuffer
                ?: throw IllegalStateException("无HardwareBuffer")
            val cs = runCatching {
                buf.javaClass.getMethod("getColorSpace").invoke(buf) as? android.graphics.ColorSpace
            }.getOrNull()
            bmp = Bitmap.wrapHardwareBuffer(hb, cs) ?: throw IllegalStateException("wrap失败")
            out = if (bmp.config == Bitmap.Config.ARGB_8888) bmp
            else bmp.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("转ARGB8888失败")
            val w = out.width
            val h = out.height
            if (w <= 0 || h <= 0) throw IllegalStateException("空图 ${w}x$h")
            val need = w * h * 4
            val bytes = if (reuse != null && reuse.size == need) reuse else ByteArray(need)
            out.copyPixelsToBuffer(java.nio.ByteBuffer.wrap(bytes))
            return Triple(bytes, w, h)
        } finally {
            runCatching { if (out != null && out !== bmp) out?.recycle() }
            runCatching { bmp?.recycle() }
            runCatching { hb?.close() }
        }
    }

    private fun findNoArgMethod(clazz: Class<*>, name: String): java.lang.reflect.Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            val m = runCatching {
                c!!.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
            }.getOrNull()
            if (m != null) {
                m.isAccessible = true
                return m
            }
            c = c.superclass
        }
        return null
    }

    private fun isSurfaceControl(o: Any?): Boolean {
        if (o == null || o.javaClass.name != "android.view.SurfaceControl") return false
        val valid = runCatching {
            o.javaClass.getMethod("isValid").invoke(o) as? Boolean
        }.getOrNull()
        return valid != false
    }

    private var deskWpBytes: ByteArray? = null
    private var deskLauncherBytes: ByteArray? = null
    private var deskOutBytes: ByteArray? = null
    private var deskWpBmp: Bitmap? = null
    private var deskLauncherBmp: Bitmap? = null
    private var deskOutBmp: Bitmap? = null

    @Volatile private var stripScalePctCache = 50
    @Volatile private var stripLiveOn = true
    // dev-1389 §19.560：编辑/独编面板活跃期由 App 侧经 glass_query 下发，探针停抓条带并释放 root 抓帧负载。
    @Volatile private var stripCapturePause = false
    @Volatile private var stripPauseSkipCnt = 0L
    @Volatile private var stripResumeCnt = 0L
    /** dev-1073 §19.236：通知中心玻璃皮肤开关（来自 App glass_query 的 shade_glass_enabled，旧 App 按关） */
    @Volatile private var shadeGlassOn = false
    /** dev-1073 §19.236：本拍抓帧需求是否由「通知玻璃 + 通知面板在屏」贡献（仅用于诊断标记） */
    @Volatile private var shadeGlassDemand = false
    private var stripScaleQueryAt = 0L

    /**
     * 向 App 的 ContentProvider 取当前采样精度档位与背景快照开关；1 秒缓存，避免每帧 binder 往返。
     * dev-937：以前只取精度、没取快照开关，导致快照关着时 system_server 仍按 26fps 抓条带转发。
     */
    private fun queryGlassConfig(ctx: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        // dev-1389 §19.560：面板可见或当前处于停抓时用 200ms 快缓存，保证进/退编辑页 ≤~200ms 停抓/复抓；
        // 其余场景仍 1s 缓存，避免无谓 binder 往返。
        val fast = shadePanelVisible() || stripCapturePause
        val ttl = if (fast) 200L else 1000L
        if (now - stripScaleQueryAt < ttl) return
        stripScaleQueryAt = now
        val b = runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI, "probe_state", null,
                Bundle().apply { putString("role", "glass_query") }
            )
        }.getOrNull() ?: return
        val got = b.getInt("strip_scale_pct", 50)
        stripScalePctCache = when (got) {
            100 -> 100
            75 -> 75
            else -> 50
        }
        // dev-1044：优先读实时条带独立开关；旧 App 只有 snapshot_enabled 时沿用旧字段。
        stripLiveOn = if (b.containsKey("live_strip_enabled")) {
            b.getBoolean("live_strip_enabled")
        } else if (b.containsKey("snapshot_enabled")) {
            b.getBoolean("snapshot_enabled")
        } else {
            stripLiveOn
        }
        // dev-1073 §19.236：通知中心玻璃开关；旧 App 没有这个字段 → 按关
        shadeGlassOn = b.getBoolean("shade_glass_enabled", false)
        val paused = b.getBoolean("strip_capture_pause", false)
        if (stripCapturePause && !paused) stripResumeCnt++
        stripCapturePause = paused
    }

    private fun currentStripScale(ctx: Context): Float {
        queryGlassConfig(ctx)
        return stripScalePctCache / 100f
    }

    private fun captureStrip(ctx: Context): Boolean {
        val win = pickAppWindow(count = true)
        if (win != null) {
            val cands = resolveSurfaces(win.ws)
            if (cands.isEmpty()) throw IllegalStateException("无窗层SurfaceControl(${win.pkg})")

            // 只截这扇应用窗：sourceCrop 用图层本地坐标 (0,0,w,h)，输出图原点记成窗口屏幕坐标
            val rect = Rect(0, 0, win.w, win.h)
            // dev-930：采样精度由设置页三档开关决定（50% / 75% / 100%，默认 50%）。
            val scale = currentStripScale(ctx)
            var bytes: ByteArray? = null
            var w = 0
            var h = 0
            var usedName = ""
            var firstErr: Throwable? = null
            for ((name, layer) in cands) {
                val got = runCatching { decodeLayer(layer, rect, scale, stripPixels) }
                    .onFailure { if (firstErr == null) firstErr = it }
                    .getOrNull() ?: continue
                bytes = got.first
                w = got.second
                h = got.third
                usedName = name
                if (!looksBlank(got.first)) break
            }
            if (bytes == null) {
                throw IllegalStateException("窗层解码失败:" + (firstErr?.message ?: "候选全失败"))
            }
            stripPixels = bytes
            stripSurfaceSrc = usedName
            stripImgDiag = imageProbe(bytes, w, h)

            val actualScale = if (win.w > 0) w.toFloat() / win.w.toFloat() else scale
            // dev-1082 §19.250：把主应用窗上方其他应用的悬浮窗/PiP 小窗也合成进条带
            runCatching { compositeOverlayWindows(win, bytes, w, h, actualScale) }
                .onFailure { stripNote = "叠窗失败:${it.javaClass.simpleName}" }
            stripTarget = "${win.pkg.substringAfterLast('.').take(16)} ${win.w}x${win.h}@${win.l},${win.t} L${win.layer}"
            val tShort = "${win.pkg.substringAfterLast('.').take(12)}@${win.w}x${win.h}"
            noteTarget(tShort)
            return finishStrip(ctx, bytes, w, h, win.l, win.t, actualScale)
        }
        desktopFallbackCnt++
        val desk = pickDesktop() ?: throw IllegalStateException("无前台应用窗/桌面窗")
        return captureDesktopStrip(ctx, desk)
    }

    private fun noteTarget(tShort: String) {
        if (tShort != stripLastTarget) {
            stripLastTarget = tShort
            val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.CHINA)
                .format(java.util.Date())
            stripTargetHist = (stripTargetHist + " " + ts + ":" + tShort).trim().takeLast(110)
        }
    }

    /** 抓一个窗口在屏幕矩形内的像素；返回(字节,w,h)并写入复用的 bytes 缓冲 */
    private fun captureScreenPart(
        win: AppWindow,
        sw: Int,
        sh: Int,
        scale: Float,
        reuse: ByteArray?
    ): Triple<ByteArray, Int, Int>? {
        val sx0 = maxOf(0, win.l)
        val sy0 = maxOf(0, win.t)
        val sx1 = minOf(sw, win.l + win.w)
        val sy1 = minOf(sh, win.t + win.h)
        if (sx1 <= sx0 || sy1 <= sy0) return null
        val local = Rect(sx0 - win.l, sy0 - win.t, sx1 - win.l, sy1 - win.t)
        val cands = resolveSurfaces(win.ws)
        var lastErr: Throwable? = null
        for ((_, layer) in cands) {
            val got = runCatching { decodeLayer(layer, local, scale, reuse) }
                .onFailure { if (lastErr == null) lastErr = it }
                .getOrNull() ?: continue
            if (!looksBlank(got.first)) return got
            if (lastErr == null) lastErr = IllegalStateException("抓出全透明")
        }
        if (lastErr != null) throw lastErr!!
        return null
    }

    private fun putPixels(bmpCache: Bitmap?, bytes: ByteArray, w: Int, h: Int): Bitmap {
        val bmp = if (bmpCache != null && !bmpCache.isRecycled &&
            bmpCache.width == w && bmpCache.height == h
        ) bmpCache else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes))
        return bmp
    }

    /**
     * 桌面：壁纸层打底，再把 launcher 层按 alpha 叠上去（launcher 透明区露出真实壁纸）。
     * 两层都来自 system_server 窗口层抓帧，天然不含胶囊 overlay。
     */
    private fun captureDesktopStrip(ctx: Context, desk: DesktopWindows): Boolean {
        val c = context ?: throw IllegalStateException("无ctx")
        val dm = c.resources.displayMetrics
        val sw = dm.widthPixels
        val sh = dm.heightPixels
        // dev-929：桌面兜底条带与前台窗条带统一 0.75x 采样
        val wantScale = currentStripScale(ctx)
        val outW = (sw * wantScale).roundToInt().coerceAtLeast(1)
        val outH = (sh * wantScale).roundToInt().coerceAtLeast(1)
        val scale = outW.toFloat() / sw.toFloat()

        val wallPkg = desk.wallpaper?.pkg?.substringAfterLast('.')?.take(12) ?: "-"
        val launchPkg = desk.launcher?.pkg?.substringAfterLast('.')?.take(12) ?: "-"

        var wpDrawn = false
        var launchDrawn = false
        val out = if (deskOutBmp != null && !deskOutBmp!!.isRecycled &&
            deskOutBmp!!.width == outW && deskOutBmp!!.height == outH
        ) deskOutBmp!! else Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also { deskOutBmp = it }
        out.eraseColor(0)
        val canvas = android.graphics.Canvas(out)

        fun drawLayer(win: AppWindow, reuse: ByteArray?, cache: Bitmap?, tag: String, isWallpaper: Boolean): Boolean {
            val got = captureScreenPart(win, sw, sh, scale, reuse) ?: return false
            val bytes = got.first
            val pw = got.second
            val ph = got.third
            val bmp = putPixels(cache, bytes, pw, ph)
            if (isWallpaper) deskWpBmp = bmp else deskLauncherBmp = bmp
            if (tag == "w") deskWpBytes = bytes else deskLauncherBytes = bytes
            val sx0 = maxOf(0, win.l)
            val sy0 = maxOf(0, win.t)
            val dst = Rect(
                (sx0 * scale).toInt(), (sy0 * scale).toInt(),
                ((minOf(sw, win.l + win.w)) * scale).toInt(),
                ((minOf(sh, win.t + win.h)) * scale).toInt()
            )
            canvas.drawBitmap(bmp, null, dst, null)
            return true
        }

        desk.wallpaper?.let { w ->
            runCatching { drawLayer(w, deskWpBytes, deskWpBmp, "w", true) }
                .onSuccess { wpDrawn = it }
        }
        desk.launcher?.let { l ->
            runCatching { drawLayer(l, deskLauncherBytes, deskLauncherBmp, "l", false) }
                .onSuccess { launchDrawn = it }
        }
        if (!wpDrawn && !launchDrawn) throw IllegalStateException("桌面两层均未抓到(壁纸=$wallPkg 启动器=$launchPkg)")
        if (!wpDrawn && launchDrawn) {
            // launcher 层透明壁纸区会全黑；没拿到壁纸时仍交付，诊断里注明，便于确认壁纸窗候选
        }

        val need = outW * outH * 4
        val outBytes = deskOutBytes?.takeIf { it.size == need } ?: ByteArray(need).also { deskOutBytes = it }
        out.copyPixelsToBuffer(java.nio.ByteBuffer.wrap(outBytes))
        stripPixels = outBytes
        stripSurfaceSrc = "desktop(w=${if (wpDrawn) "ok" else "no"}:$wallPkg,l=${if (launchDrawn) "ok" else "no"}:$launchPkg)"
        stripImgDiag = imageProbe(outBytes, outW, outH)
        stripTarget = "桌面 壁纸${if (wpDrawn) wallPkg else "无"} + 启动器${if (launchDrawn) launchPkg else "无"} ${sw}x${sh}@0,0"
        noteTarget("desktop@${sw}x${sh}")
        return finishStrip(ctx, outBytes, outW, outH, 0, 0, scale)
    }

    /** 公共收尾：把像素经管道 fd 送给 App 的 probe_state role=glass_strip */
    /**
     * dev-1082 §19.250：实时条带原本只截主应用窗一层，其他应用的悬浮窗（PiP 小窗 / TYPE_APPLICATION_OVERLAY）
     * 不在图层子树里 → 胶囊/通知玻璃折射不到它们。这里把主窗上方、可见且非 SystemUI/桌面/本模块胶囊的
     * 其他应用窗按图层从低到高解码并叠画到底图上（裁在主窗范围，保留小窗自身透明角）。
     */
    private class OverlayWin(
        val ws: Any,
        val pkg: String,
        val l: Int,
        val t: Int,
        val w: Int,
        val h: Int,
        val layer: Int,
        val type: Int,
        val title: String
    )

    private fun isOwnOrSystemPkg(pkg: String): Boolean {
        if (pkg.isEmpty()) return true
        if (pkg == "android") return true
        if (pkg == BuildConfig.APPLICATION_ID) return true
        if (pkg == "com.android.systemui" || pkg == "com.flyme.systemui" || pkg == "com.flyme.systemuiex") return true
        if (pkg.contains("launcher", ignoreCase = true)) return true
        if (pkg.contains("wallpaper", ignoreCase = true)) return true
        return false
    }

    private fun collectOverlayWindows(base: AppWindow, skipDiag: StringBuilder? = null): List<OverlayWin> {
        val out = ArrayList<OverlayWin>()
        synchronized(lock) {
            for ((ws, e) in entries) {
                if (isOwnOrSystemPkg(e.pkg)) continue
                if (e.title.startsWith("bubblecapsule") || legacyCapsuleOverlay(e)) continue
                if (e.b <= 0 || e.r <= e.l || e.b <= e.t) continue
                val w = e.r - e.l
                val h = e.b - e.t
                if (w <= 0 || h <= 0) continue
                val layer = (Hooks.getObjectField(ws, "mLayer") as? Int) ?: 0
                // 只收主应用窗上方的其他应用窗：PiP/小窗（type 1..99）或应用悬浮窗（2000..2038 段）
                val typeOk = e.type in 1..99 || (e.type in 2000..2038 && e.type != 2011 && e.type != 2013)
                val vis = visible(ws)
                // mLayer 在 Flyme 上未必对所有窗口都赋值（主窗常见 L0），所以悬浮/小窗不靠 layer 判断在上方：
                // type>=2000 或明显小于主窗的可见应用窗（PiP/小窗）一律视为浮在主窗之上
                val floating = e.type >= 2000 || w < base.w * 0.65f || h < base.h * 0.35f
                val pass = typeOk && vis && (floating || layer > base.layer)
                if (pass) {
                    out.add(OverlayWin(ws, e.pkg, e.l, e.t, w, h, layer, e.type, e.title))
                } else if (skipDiag != null && skipDiag.length < 110) {
                    skipDiag.append(e.pkg.substringAfterLast('.').take(10)).append("|ty").append(e.type)
                        .append('|').append(w).append('x').append(h)
                        .append('|').append(if (vis) "v" else "隐")
                        .append("|L").append(layer).append(' ')
                }
            }
        }
        out.sortWith(compareBy<OverlayWin> { it.layer }.thenBy { it.type }.thenBy { it.w * it.h })
        return out
    }

    private fun compositeOverlayWindows(base: AppWindow, bytes: ByteArray, w: Int, h: Int, scale: Float) {
        val skip = StringBuilder()
        val ows = collectOverlayWindows(base, skip)
        if (ows.isEmpty()) {
            overlayDiag = if (skip.isEmpty()) "-" else "0跳[${skip.toString().take(100)}]"
            stripComposeCount = 0
            return
        }
        var bmp: Bitmap? = null
        try {
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes))
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val diag = StringBuilder()
            var drawn = 0
            for (ov in ows) {
                val rect = Rect(0, 0, ov.w, ov.h)
                val dx = (ov.l - base.l) * scale
                val dy = (ov.t - base.t) * scale
                val dw = ov.w * scale
                val dh = ov.h * scale
                val cands = resolveSurfaces(ov.ws)
                var ok = false
                for ((_, layer) in cands) {
                    val got = runCatching {
                        drawLayerBitmap(canvas, layer, rect, scale, dx, dy, dx + dw, dy + dh, paint)
                    }.getOrNull() ?: false
                    if (got) { ok = true; break }
                }
                if (ok) {
                    drawn++
                    if (diag.length < 90) {
                        diag.append(ov.pkg.substringAfterLast('.').take(12)).append('|')
                            .append(ov.type).append('|').append(ov.w).append('x').append(ov.h)
                            .append('@').append(ov.l).append(',').append(ov.t).append(' ')
                    }
                }
            }
            if (drawn > 0) {
                bmp.copyPixelsToBuffer(java.nio.ByteBuffer.wrap(bytes))
            }
            stripComposeCount = drawn
            overlayDiag = if (drawn > 0) "叠$drawn[$diag]" else "无命中(${ows.size})${if (skip.isNotEmpty()) "跳[${skip.toString().take(70)}]" else ""}"
            noteTarget("叠窗$drawn")
        } finally {
            runCatching { bmp?.recycle() }
        }
    }

    private fun drawLayerBitmap(
        canvas: Canvas,
        layer: Any,
        rect: Rect,
        scale: Float,
        dx: Float,
        dy: Float,
        dx2: Float,
        dy2: Float,
        paint: Paint
    ): Boolean {
        val buf = captureLayerBuffer(layer, rect, scale)
        var bmp: Bitmap? = null
        var soft: Bitmap? = null
        var hb: HardwareBuffer? = null
        try {
            hb = buf.javaClass.getMethod("getHardwareBuffer").invoke(buf) as? HardwareBuffer ?: return false
            val cs = runCatching {
                buf.javaClass.getMethod("getColorSpace").invoke(buf) as? android.graphics.ColorSpace
            }.getOrNull()
            bmp = Bitmap.wrapHardwareBuffer(hb, cs) ?: return false
            if (bmp.width <= 0 || bmp.height <= 0) return false
            soft = runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return false
            val dst = RectF(dx, dy, dx2, dy2)
            canvas.drawBitmap(soft, Rect(0, 0, soft.width, soft.height), dst, paint)
            return true
        } finally {
            runCatching { if (soft != null && soft !== bmp) soft.recycle() }
            runCatching { bmp?.recycle() }
            runCatching { hb?.close() }
        }
    }

    private fun finishStrip(ctx: Context, bytes: ByteArray, w: Int, h: Int, ox: Int, oy: Int, actualScale: Float): Boolean {
        val pipe = android.os.ParcelFileDescriptor.createPipe()
        val read = pipe[0]
        val write = pipe[1]
        val call = runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI, "probe_state", null,
                Bundle().apply {
                    putString("role", "glass_strip")
                    putParcelable("fd", read)
                    putInt("sw", w)
                    putInt("sh", h)
                    putInt("ox", ox)
                    putInt("oy", oy)
                    putFloat("scale", actualScale)
                }
            )
        }
        if (call.isFailure) {
            runCatching { read.close() }
            runCatching { write.close() }
            throw call.exceptionOrNull() ?: IllegalStateException("probe_state调用失败")
        }
        runCatching { read.close() }

        // 写线程阻塞到对面读完；对面不读（App 挂了/旧版本）就掐断，绝不挂死抓帧线程
        val writer = Thread {
            runCatching {
                android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) }
            }.onFailure { runCatching { write.close() } }
        }.apply { isDaemon = true; name = "bc-strip-write" }
        writer.start()
        runCatching { writer.join(1500L) }
        if (writer.isAlive) {
            stripPixels = null
            runCatching { write.close() }
            throw IllegalStateException("管道写超时")
        }
        return true
    }

    /**
     * dev-904：LayerCaptureArgs 是 Android 14+ 的窗口图层抓帧入口。
     * dev-907：captureLayers(LayerCaptureArgs) 是 android.window.ScreenCapture 的静态方法，
     * 不在 SurfaceControl 上；dev-906 实测两者都没在 SurfaceControl 找到，报「无可用方法」。
     * 这里先查 ScreenCapture，再兜底查 SurfaceControl 的 4 参旧重载（同样是图层抓，不抓整屏）。
     */
    private fun captureLayerBuffer(layer: Any, rect: Rect, scale: Float): Any {
        val scCls = Class.forName("android.view.SurfaceControl")
        val screenCapture = runCatching { Class.forName("android.window.ScreenCapture") }.getOrNull()
        val owners = listOfNotNull(screenCapture, scCls)
        val nCap = "capture" + "Layers"
        var lastErr: Throwable? = null
        var foundAny = false
        for (cls in owners) {
            val mArgs = cls.declaredMethods.firstOrNull {
                it.name == nCap && it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].name.endsWith("LayerCaptureArgs")
            } ?: continue
            foundAny = true
            try {
                val args = buildLayerCaptureArgs(layer, rect, scale)
                mArgs.isAccessible = true
                val buf = mArgs.invoke(null, args)
                if (buf != null) {
                    stripMode = "窗层LayerCaptureArgs@${cls.simpleName}"
                    return buf
                }
                lastErr = IllegalStateException("captureLayers返回空")
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        for (cls in owners) {
            val m4 = cls.declaredMethods.firstOrNull {
                it.name == nCap && it.parameterTypes.size == 4 &&
                    it.parameterTypes[0].name == "android.view.SurfaceControl"
            } ?: continue
            foundAny = true
            try {
                m4.isAccessible = true
                val buf = m4.invoke(null, layer, rect, scale, 1)
                if (buf != null) {
                    stripMode = "窗层4参@${cls.simpleName}"
                    stripOnlyWindow = "4参1"
                    return buf
                }
                lastErr = IllegalStateException("captureLayers4参返回空")
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw IllegalStateException("窗层captureLayers失败:" + when {
            lastErr != null -> errText(lastErr)
            !foundAny -> "无可用方法(owner=${owners.joinToString("/") { it.simpleName }})"
            else -> "返回空"
        })
    }

    private fun buildLayerCaptureArgs(layer: Any, rect: Rect, scale: Float): Any {
        val builderCls = Class.forName("android.window.ScreenCapture\$LayerCaptureArgs\$Builder")
        val ctor = builderCls.declaredConstructors.firstOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0].name == "android.view.SurfaceControl"
        } ?: throw IllegalStateException("无LayerCaptureArgs.Builder(SurfaceControl)")
        ctor.isAccessible = true
        var b = ctor.newInstance(layer)
        fun opt(name: String, param: Class<*>, arg: Any): Boolean {
            // dev-910：隐藏 API 的方法常声明在父类（CaptureArgs$Builder）上，
            // 只查 builderCls 会漏；沿继承链逐级找 declaredMethod 再 setAccessible。
            var c: Class<*>? = builderCls
            var m: java.lang.reflect.Method? = null
            while (c != null && m == null) {
                val cc = c ?: break
                m = runCatching { cc.getDeclaredMethod(name, param) }.getOrNull()
                if (m != null) break
                c = cc.superclass
            }
            if (m == null) m = runCatching { builderCls.getMethod(name, param) }.getOrNull()
            if (m == null) return false
            m.isAccessible = true
            b = m.invoke(b, arg) ?: b
            return true
        }
        opt("setSourceCrop", Rect::class.java, rect)
        opt("setFrameScale", Float::class.javaPrimitiveType!!, scale)
        // dev-912：显式关掉 childrenOnly（默认不确定；若默认 true 会只抓子层，抓到透明黑图）
        val childOk = opt("setChildrenOnly", Boolean::class.javaPrimitiveType!!, false)
        val childTag = "chOnly=false($childOk) "
        // dev-911：Android 16 的 Builder 没有 setCaptureIncludingLayers 这个名字。
        // 沿继承链找任何名字带 Including 的布尔/整型开关（不同版本可能改名），找到就设成 false/0。
        var incName = ""
        var incMethod: java.lang.reflect.Method? = null
        var incArg: Any? = null
        var cc: Class<*>? = builderCls
        while (cc != null && incMethod == null) {
            val cur = cc ?: break
            for (mm in cur.declaredMethods) {
                if (mm.parameterTypes.size != 1) continue
                if (!mm.name.contains("Including", true) && !mm.name.contains("AboveLayers", true)) continue
                val t = mm.parameterTypes[0]
                if (t == Boolean::class.javaPrimitiveType || t == java.lang.Boolean::class.java) {
                    incMethod = mm; incArg = false; incName = mm.name; break
                }
                if (t == Int::class.javaPrimitiveType || t == java.lang.Integer::class.java) {
                    incMethod = mm; incArg = 0; incName = mm.name; break
                }
            }
            cc = cur.superclass
        }
        if (incMethod != null) {
            runCatching {
                incMethod.isAccessible = true
                b = incMethod.invoke(b, incArg) ?: b
                stripOnlyWindow = childTag + "已关($incName)"
            }.onFailure { stripOnlyWindow = childTag + "调用失败($incName):${it.javaClass.simpleName}" }
        } else {
            // 把 Builder 继承链上所有 set* 方法名带回来（排除编译器生成的 -$$Nest 噪声）。
            val names = LinkedHashSet<String>()
            var c: Class<*>? = builderCls
            while (c != null) {
                val cur = c ?: break
                for (mm in cur.declaredMethods) {
                    val n = mm.name
                    if (n.startsWith("set") && !n.contains("Nest")) names.add(n)
                }
                c = cur.superclass
            }
            stripOnlyWindow = childTag + "缺Including开关[" + names.joinToString(",").take(170) + "]"
        }
        val build = builderCls.methods.firstOrNull { it.name == "build" && it.parameterTypes.isEmpty() }
            ?: throw IllegalStateException("无LayerCaptureArgs.build")
        build.isAccessible = true
        return build.invoke(b) ?: throw IllegalStateException("build返回空")
    }

    /** dev-904：抓帧像素缓冲，跨帧复用（否则每帧新建 2.6MB） */
    @Volatile
    private var stripPixels: ByteArray? = null

    private fun startBeat() {
        main.post(object : Runnable {
            override fun run() {
                runCatching { publish() }
                main.postDelayed(this, 800L)
            }
        })
    }

    private fun publish() {
        val ctx = context ?: return
        val dm = ctx.resources.displayMetrics
        val screenW = dm.widthPixels
        val base = runCatching {
            val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) ctx.resources.getDimensionPixelSize(id) else 84
        }.getOrDefault(84)
        val topMax = base + (140 * dm.density).toInt()
        val botMin = base + (30 * dm.density).toInt()
        val botMax = base + (230 * dm.density).toInt()

        var best = 0
        var seen = 0
        var shadeSeen = false
        var shadeVis = false
        var shadeFrame = ""
        val sb = StringBuilder()
        val bigs = StringBuilder()
        // 自定义类型窗（ty>=2000，Flyme 的浮层都在这段）：不看宽高比例，原样记「谁开的」。
        // 实况卡那扇是 880x182，比 90% 屏宽窄，正是被上面那道筛子漏掉的。
        val cust = StringBuilder()
        synchronized(lock) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val (ws, e) = it.next()
                // 通知栏窗（ty2040）就是实况卡那层浮层：卡片展开时它在屏，收起后不可见。
                // 必须在「不可见就删」之前取，否则收起态永远看不到这一条。
                if (e.type == 2040 && shadeWs?.get() == null) {
                    shadeWs = java.lang.ref.WeakReference(ws)
                }
                if (e.b <= 0 || !visible(ws)) {
                    it.remove()
                    continue
                }
                val w = e.r - e.l
                val h = e.b - e.t
                if (e.type >= 2000 && cust.length < 240) {
                    cust.append(if (e.pkg.isEmpty()) "?" else e.pkg.substringAfterLast('.').take(16))
                        .append('|').append(e.type).append('|').append(w).append('x').append(h)
                        .append('@').append(e.t).append('|').append(ownerHint(ws)).append(' ')
                }
                if (e.pkg.isEmpty() || e.pkg == BuildConfig.APPLICATION_ID) continue
                if (w >= screenW * 0.9f && h >= 480 && e.t <= base + (60 * dm.density).toInt()) {
                    // 整屏/近整屏的浮层：实况卡整屏挡住触摸时，就是这类窗在吃事件，
                    // 记下包名就能知道该把探针装进哪个进程
                    if (bigs.length < 260) bigs.append(e.pkg.take(26)).append(' ').append(w)
                        .append('x').append(h).append('@').append(e.t).append('|')
                }
                if (w < screenW * 0.9f) continue
                if (h !in 120..420) continue
                if (e.t < base - 6 || e.t > topMax) continue
                if (e.b !in botMin..botMax) continue
                seen++
                if (sb.length < 420) sb.append(e.pkg.take(26)).append(' ').append(w).append('x')
                    .append(h).append('@').append(e.t).append('|')
                if (e.b > best) best = e.b
            }
        }
        val sw = shadeWs?.get()
        if (sw != null) {
            shadeSeen = true
            shadeVis = visible(sw)
            shadeFrame = runCatching {
                val r = Hooks.getObjectField(sw, "mWindowFrames")
                val fr = Hooks.getObjectField(r ?: sw, "mFrame") as? android.graphics.Rect ?: return@runCatching ""
                "${fr.width()}x${fr.height()}@${fr.top}"
            }.getOrDefault("")
        }
        // 开头打构建号：system_server 只能靠「重启 Zygote」换代码，光看 hooks 数分不清新旧，
        // 有这个 v= 就能一眼判断这行到底是哪个版本吐出来的。
        val stripInfo = "抓窗=${stripState}${if (shadeGlassDemand) "(通知玻璃)" else ""} 宿主窗=${if (stripSeenHost) "有" else "无"} " +
            "成=$stripOk 败=$stripFail ${stripFps}fps 耗=${stripCostMs}ms 停抓=$stripPauseSkipCnt 复抓=$stripResumeCnt " +
            "源=${stripMode.ifBlank { "-" }} 叠窗=${overlayDiag.take(110)} 仅窗=${stripOnlyWindow.take(170)} 表=${stripSurfaceSrc.ifBlank { "-" }} 图=${stripImgDiag.ifBlank { "-" }} " +
            "目标=${stripTarget.ifBlank { "-" }} 目标史=${stripTargetHist.ifBlank { "-" }} 候选窗=${appCandDiag.take(140)} " +
            "焦=${focusDiag.take(90)} 退桌=$desktopFallbackCnt 跳残留=$staleWindowSkipCnt 缺焦=$focusMissCnt 注=${stripNote.take(90)}"
        val note = "v=${BuildTag.DIAG_BUILD} hooks=$hookCount $stripInfo 候选=$seen 卡底=$best 卡窗=[$sb] 大窗=[$bigs] 自定义窗=[$cust] 遮罩=" +
            (if (!shadeSeen) "没见" else (if (shadeVis) "显" else "隐")) + " " + shadeFrame
        send(best, note, shadeVis)
    }

    /**
     * dev-908：原实现用 getMethod("isVisible")，Android 16 上 WindowState.isVisible 不是 public，
     * 反射失败直接兜底 true → 后台旧窗也当可见，pickAppWindow 可能一直抓到旧的 bubblecapsule 窗。
     * 现在按「Activity 可见性 + WindowState.isVisible + mViewVisibility/mHasSurface/mHidden」综合判断。
     */
    private fun visible(ws: Any): Boolean {
        val arVis = activityVisible(ws)
        if (arVis == false) return false
        val vv = Hooks.getObjectField(ws, "mViewVisibility") as? Int
        if (vv != null && vv != 0) return false
        val hs = Hooks.getObjectField(ws, "mHasSurface") as? Boolean
        if (hs == false) return false
        val hidden = Hooks.getObjectField(ws, "mHidden") as? Boolean
        if (hidden == true) return false
        val m = findNoArgMethod(ws.javaClass, "isVisible")
        if (m != null) {
            val r = runCatching { m.invoke(ws) as? Boolean }.getOrNull()
            if (r == false) return false
        }
        return true
    }

    // ---------------------------------------------------------------- 回 App

    private fun systemContext(): Context? = runCatching {
        val cls = Class.forName("android.app.ActivityThread")
        val f = cls.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }
        val thread = f.get(null) ?: return null
        val m = cls.getDeclaredMethod("getSystemContext").apply { isAccessible = true }
        m.invoke(thread) as? Context
    }.getOrNull()

    private fun sendHello() {
        val ctx = context ?: return
        runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                "probe_state",
                null,
                Bundle().apply {
                    putString("role", "wm_hello")
                    putString("note", state)
                }
            )
        }
    }

    private fun send(bottom: Int, note: String, shadeVisible: Boolean = false) {
        val ctx = context ?: return
        runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                "probe_state",
                null,
                Bundle().apply {
                    putString("role", "wm")
                    putInt("bottom", bottom)
                    putString("note", note)
                    putBoolean("shade", shadeVisible)
                }
            )
        }
    }
}
