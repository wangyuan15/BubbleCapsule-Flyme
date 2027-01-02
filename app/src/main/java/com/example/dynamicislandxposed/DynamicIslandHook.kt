package com.example.dynamicislandxposed

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.content.IntentFilter
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import java.util.WeakHashMap
import java.lang.reflect.Modifier
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 系统通知 -> 灵动岛。
 *
 * 主路径 hook SystemUI（作用域 com.android.systemui）：
 *   1. 框架类 NotificationListenerService$NotificationListenerWrapper#onNotificationPosted
 *      —— 与 ROM 定制的通知 UI 无关，Flyme / AOSP / MIUI 都走这里；
 *   2. SystemUI 自研 NotificationListener 作为兜底（含魅族命名）；
 *   3. 作用域含 android 时额外 hook NotificationManagerService 作为补充来源。
 *
 * 灵动岛窗口也创建在 SystemUI 进程里（见 [IslandView]）：只有系统窗口类型
 * 才能压住状态栏，普通应用的 TYPE_APPLICATION_OVERLAY 按设计位于状态栏之下。
 */
class DynamicIslandHook {

    companion object {
        private const val TAG = "DynamicIsland"

        /** 已经装过点击的时钟 View，避免每次刷新都重复 set */
        private val clockHooked = WeakHashMap<View, Boolean>()

        private const val PKG_SYSTEMUI = "com.android.systemui"

        /** SystemUI 内的通知入口类（框架 wrapper 最前，其后为 ROM 自研监听器） */
        private val SYSTEMUI_LISTENER_CLASSES = arrayOf(
            "android.service.notification.NotificationListenerService\$NotificationListenerWrapper",
            "com.android.systemui.statusbar.NotificationListener",
            "com.android.systemui.statusbar.notification.NotificationListener",
            "com.android.systemui.statusbar.phone.NotificationListener",
            "com.meizu.systemui.statusbar.NotificationListener",
            "com.meizu.systemui.notification.NotificationListener"
        )

        /** system_server 侧候选类（附加来源） */
        private val SERVER_CLASSES = arrayOf(
            "com.android.server.notification.NotificationManagerService",
            "com.android.server.notification.FlymeNotificationManagerService",
            "com.meizu.server.notification.NotificationManagerService",
            "com.meizu.notification.NotificationManagerService"
        )

        private val SERVER_KEYWORDS = arrayOf("enqueue", "post", "notify", "publish", "show", "dispatch")

        private const val MAX_HOOK_PER_CLASS = 8

        /** dev-854：当前存活的宿主 hook 实例（主进程一个）；直连进来的动作用它分发 */
        @Volatile
        private var active: DynamicIslandHook? = null

        /**
         * dev-854：App → 宿主的动作直连入口（HostBigDirect.MSG_ACTION → 这里）。
         * 跟广播接收器走同一个 [DynamicIslandHook] 实例的 receiver，只是不经过 AMS。
         * 返回 false = 宿主还没就绪（调用方退广播）。
         */
        fun dispatchFromDirect(ctx: Context?, intent: Intent): Boolean {
            val h = active ?: return false
            val r = h.bridgeReceiver ?: return false
            val c = ctx ?: h.appContext
            h.handler.post { runCatching { r.onReceive(c, intent) } }
            return true
        }
    }

    private val allowedPackages = CopyOnWriteArraySet(setOf("com.tencent.mm"))

    /** 黑名单：这些应用的通知一律不接管 */
    private val blockedPackages = CopyOnWriteArraySet<String>()

    private val hookedSignatures = CopyOnWriteArraySet<String>()

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var isReceiverRegistered = false

    /** dev-854：广播接收器实例，直连分发（dispatchFromDirect）直接投给它的 onReceive */
    @Volatile
    private var bridgeReceiver: BroadcastReceiver? = null

    /** 是否接管常驻通知（前台服务 / ongoing / no-clear） */
    @Volatile
    private var handleOngoing = false

    /** 位置与尺寸配置，由 App 广播下发 */
    @Volatile
    private var config = IslandPrefs.Snapshot(
        IslandPrefs.DEFAULT_Y_DP, IslandPrefs.DEFAULT_X_DP, IslandPrefs.DEFAULT_WIDTH_PERCENT
    )

    /** SystemUI 的 Application，hook 早期可能还没创建，靠 Application#onCreate 补 */
    @Volatile
    private var appContext: Context? = null

    /** 是否把灵动岛画在 SystemUI 进程里（系统窗口类型，能压住状态栏） */
    @Volatile
    private var hostMode = false

    /** 是否跳过 SystemUI 画的挖孔黑边 */
    @Volatile
    private var hideCutout = true

    /** 已装上的 SystemUI 通知监听方法数（0 说明一个候选类都没命中） */
    @Volatile
    private var hookedListenerCount = 0

    /** 状态栏容器类命中数（0 说明只能自己建窗口） */
    @Volatile
    private var statusBarCandidateCount = 0

    /** 挖孔 hook 是否已装上 */
    @Volatile
    private var cutoutHooked = false

    private var lastKey: String? = null
    private var lastKeyAt = 0L

    /** 同一条通知反复刷同样的正文时不再重复弹 */
    private val recentByNotificationKey = HashMap<String, String>()

    /** 由现代 API 的 onPackageLoaded 调进来：pkg + 该进程的 ClassLoader */
    fun onPackageLoaded(packageName: String, cl: ClassLoader) {
        Hooks.log("onPackageLoaded $packageName")
        when (packageName) {
            // SystemUI 有子进程（实测 com.android.systemui:screenshot 也会被注入）。
            // 子进程里注入的结果只会污染诊断（窗口=0、共建N 来回跳），不参与画岛，所以直接跳过。
            // 以前把 SystemUI 子进程整段跳过。但卡片那块子 surface 至今没有归属，
            // 而主进程里 setView=0（从没建过 SurfaceControlViewHost）——
            // 说明真正建它的是某个子进程。这里改成子进程也装一套只读探针（不画岛、不改行为），
            // 主进程照旧走 hookSystemUi。
            PKG_SYSTEMUI -> if (isSystemUiMainProcess()) hookSystemUi(cl)
            else {
                Hooks.log("systemui subprocess: install card probe (${moduleProc()})")
                LiveCardProbe.install(cl, "card")
            }
            "android" -> hookSystemServer(cl)
            // 桌面那张实况卡不在 SystemUI 的窗里（980×208 @(50,122)，25 扇窗一扇都对不上），
            // 是 Aicy 建议自己画的。在它进程里装同一套只读探针，用 role=card 报卡底。
            // 只有模块作用域里勾了「Aicy 建议」这行才会跑到；没勾就是没这行，不影响别的。
            "com.meizu.suggestion" -> {
                Hooks.log("aicy: install card probe")
                LiveCardProbe.install(cl, "card")
                // 卡片如果真是 SCVH 建的子 surface，图层名/位置只能从 SurfaceControl 那条线拿到
                SurfaceLayerProbe.install(cl)
            }
            // 窗口表里唯一像实况卡的是 `Quick App Window ⇒ com.flyme.systemuitools`：
            // 系统界面工具进程，同样挂一套只读探针（没勾作用域就只是没这行）。
            "com.flyme.systemuitools" -> {
                Hooks.log("suitools: install card probe")
                LiveCardProbe.install(cl, "card")
            }
            // 桌面：卡片在桌面上照常出现，而桌面的状态栏区也是它自己那套。
            // 前面 Aicy / 系统界面工具 / SystemUI 主进程都已经证明「没建过那块 surface」，
            // 这是最后一个没过筛的常驻进程。
            "com.meizu.flyme.launcher" -> {
                Hooks.log("launcher: install card probe")
                LiveCardProbe.install(cl, "card")
            }
        }
    }

    /** 当前进程是不是 SystemUI 主进程（`/proc/self/cmdline` 里没有 `:`） */
    private fun isSystemUiMainProcess(): Boolean {
        val name = runCatching {
            java.io.File("/proc/self/cmdline").readText().trim('\u0000', '\n', ' ')
        }.getOrNull().orEmpty()
        return name.isBlank() || !name.contains(':')
    }

    // ---------------------------------------------------------------- SystemUI 主路径

    private fun hookSystemUi(cl: ClassLoader) {
        // 宿主进程里 GlassStyle 不能去读 App 的 SharedPreferences（读到的是 SystemUI 自己的空配置），
        // 置上这个标记后一律用 App 随 CONFIG 下发的那份
        GlassStyle.hostProcess = true
        active = this
        var total = 0
        for (name in SYSTEMUI_LISTENER_CLASSES) {
            val clazz = Hooks.findClass(name, cl) ?: continue
            log("systemui: found $name")
            total += hookPostedMethods(clazz)
        }
        hookedListenerCount = total
        log("systemui hooks: $total")

        hookCutout(cl)
        hookStatusBarInject(cl)
        hookClockTap(cl)
        hookStatusBarTone(cl)
        LiveWindows.install(cl, resolveContext(null))
        // dev-1115 §19.268：SystemUI 进程里读锁屏状态（KeyguardManager），变化时通知 App 换壁纸源
        resolveContext(null)?.let { runCatching { HostLockWatcher.ensure(it) } }
        // 只读图层探针：实况卡片是 SurfaceControlViewHost 画的，不走 WindowManagerGlobal，
        // 想绕过无障碍直接定位它只能盯图层名。这里只记账，不改任何行为。
        SurfaceLayerProbe.install(cl)
        // 实况卡片直测探针（只读）：卡片是 SurfaceControlViewHost 托管的 View，
        // 挂 setView + OnLayoutChangeListener 就能在同一帧拿到它的真实高度。
        LiveCardProbe.install(cl)
        // dev-956：本包实况通知的 RemoteViews 兜底（装包瞬间资源取不到不再带崩 SystemUI）
        RemoteViewsGuard.install(cl)
        // dev-1072 §19.235：通知中心玻璃皮肤（实验，默认关）——这里只记 ClassLoader，
        // 等 CONFIG 里开关真正打开才挂 NotificationBackgroundView 的 onDraw，关闭时零安装
        ShadeGlassSkin.prepare(cl)

        installHostBootstrap(cl)
    }

    /**
     * SystemUI 宿主的保底启动，照 `1enmon/flymebobo-next` 的 `hookAppOnCreate` 思路：
     * 只依赖 `android.app.Application#onCreate` 这种一定存在、一定触发的方法来拿 Context，
     * 不再把「能不能接管」绑死在厂商的状态栏/通知监听类名上。
     *
     * 我们之前的失败就在这里：Context 只有在 `Hooks.currentApplication()`
     * 或状态栏容器 hook 命中时才拿得到，Flyme 12 上类名对不上时整套宿主都不注册，
     * App 侧探测自然一直「SystemUI 没有应答」。
     */
    private fun installHostBootstrap(cl: ClassLoader) {
        tryBindHost(resolveContext(null), "direct")
        // SystemUI 已经在跑（模块后启用）时 onCreate 不会再来一次，直接从 ActivityThread 取
        runCatching {
            val at = Hooks.findClass("android.app.ActivityThread", cl)
            val m = at?.getMethod("currentApplication")
            val app = m?.invoke(null) as? Context
            if (app != null) tryBindHost(app, "currentApplication")
        }.onFailure { log("currentApplication failed: ${it.message}") }

        // 新进程/重启 SystemUI 的正常路径：Application.onCreate 之后一定拿得到 Context
        hookApplicationCreate(cl)

        // 再补一段时间重试：有的 ROM 里 Application 创建晚于本模块加载
        val retries = intArrayOf(1, 1, 2, 3, 5)
        var delay = 0L
        for (step in retries) {
            delay += step * 500L
            handler.postDelayed({
                if (!isReceiverRegistered) {
                    tryBindHost(
                        appContext ?: resolveContext(null) ?: currentApp(),
                        "retry@${delay}ms"
                    )
                }
            }, delay)
        }
    }

    @Suppress("DEPRECATION")
    private fun currentApp(): Context? = runCatching {
        Hooks.currentApplication()
    }.getOrNull()

    private fun tryBindHost(ctx: Context?, from: String) {
        if (ctx == null) return
        if (isReceiverRegistered && appContext != null) return
        appContext = ctx.applicationContext ?: ctx
        ensureReceiverRegistered(appContext!!)
        // 宿主窗口对象先建好：真的没命中状态栏类时，消息会走这个自建系统窗口
        runCatching { IslandSystemUiHost.ensure(appContext!!) }
        log("host bootstrap from $from, receiver=$isReceiverRegistered")
    }

    /** SystemUI 的 Application 创建后再拿 Context（早期 AndroidAppHelper 可能是 null） */
    private fun hookApplicationCreate(cl: ClassLoader) {
        runCatching {
            val appClass = Hooks.findClass("android.app.Application", cl) ?: return
            Hooks.hookAll(appClass, "onCreate") { param ->
                val context = param.thisObject as? Context ?: return@hookAll
                tryBindHost(context, "Application.onCreate")
                log("application onCreate captured, context ready")
            }
        }.onFailure { log("hook Application#onCreate failed: ${it.message}") }
    }

    private fun hookPostedMethods(clazz: Class<*>): Int {
        var count = 0
        val methods = runCatching { clazz.declaredMethods }.getOrElse {
            log("systemui: read methods failed on ${clazz.name}: ${it.message}")
            return 0
        }

        for (method in methods) {
            if (count >= MAX_HOOK_PER_CLASS) break
            if (Modifier.isAbstract(method.modifiers) || Modifier.isNative(method.modifiers)) continue
            val hasSbn = method.parameterTypes.any { it == StatusBarNotification::class.java }
            if (!hasSbn) continue
            val name = method.name
            if (!name.contains("Posted", true) && !name.contains("notify", true) &&
                !name.contains("enqueue", true)
            ) continue

            val signature = clazz.name + "#" + name +
                method.parameterTypes.joinToString(",") { it.name }
            if (!hookedSignatures.add(signature)) continue

            runCatching {
                Hooks.hookMethod(method) { param -> onStatusBarNotification(param) }
                log("systemui hooked $signature")
                count++
            }.onFailure { log("systemui hook failed $signature -> ${it.message}") }
        }
        return count
    }

    private fun onStatusBarNotification(param: HookParam) {
        runCatching {
            val sbn = param.args?.filterIsInstance<StatusBarNotification>()?.firstOrNull() ?: return
            handleNotification(sbn.packageName, sbn.notification, sbn)
        }.onFailure { log("systemui handle failed: ${it.message}") }
    }

    /**
     * 点状态栏时间 → 弹出我们的控制面板。
     *
     * 这是从 ClassicPanel 学到的思路：它 hook Flyme 的 StatusBarHeaderView / QSStatusBarController
     * 拿控制中心的视图；我们不去改厂商面板，只接状态栏时钟的点击，弹自己的面板，
     * 这样 ROM 换版本也不会把面板结构搞坏。
     */
    /**
     * dev-841：状态栏明暗 → 胶囊字色。
     *
     * 胶囊就在状态栏/挖孔这一行，和状态栏图标是同一块背景。系统自己就在算
     * 「此刻图标该黑还是该白」：SystemUI 的 `DarkIconDispatcherImpl.applyDarkIntensity(float)`
     * 里，darkIntensity→1 = 用深色图标（底下是浅底），→0 = 白图标（深底）。
     * 钩住这一个方法就能白嫖系统判定，零截图、零耗电。
     *
     * Flyme 类名可能不一样：候选名逐个试，没命中也不影响基础功能 ——
     * App 那边会自动退到「无障碍单次截图」兜底（见 ToneSignal）。
     */
    private fun hookStatusBarTone(cl: ClassLoader) {
        val names = arrayOf(
            "com.android.systemui.statusbar.phone.DarkIconDispatcherImpl",
            "com.android.systemui.DarkIconDispatcherImpl",
            "com.flyme.systemui.statusbar.phone.DarkIconDispatcherImpl",
            "com.flyme.systemui.DarkIconDispatcherImpl"
        )
        var hooked = 0
        for (name in names) {
            val c = Hooks.findClass(name, cl) ?: continue
            val ms = runCatching { c.declaredMethods }.getOrNull()?.filter {
                it.name == "applyDarkIntensity" && it.parameterTypes.size == 1 &&
                    (it.parameterTypes[0] == Float::class.javaPrimitiveType ||
                        it.parameterTypes[0] == java.lang.Float::class.java)
            }.orEmpty()
            for (m in ms) {
                runCatching {
                    Hooks.hookMethod(m) { p ->
                        val v = (p.args?.getOrNull(0) as? Number)?.toFloat() ?: return@hookMethod
                        onStatusBarTone(v > 0.5f)
                    }
                    hooked++
                    ToneSignal.barHookName = name + "#applyDarkIntensity"
                    log("bar tone hooked: $name#applyDarkIntensity")
                }.onFailure { log("bar tone hook failed $name: ${it.message}") }
            }
        }
        if (hooked == 0) log("bar tone: DarkIconDispatcherImpl 没找到（Flyme 类名可能不同）")
    }

    /** 最近一次推给 App 的状态栏明暗：动画期间 applyDarkIntensity 会连续回调，只在翻转时直连推一次 */
    private var lastBarTone: Boolean? = null

    /** 直连推送线程：binder 调用不能压 SystemUI 主线程（applyDarkIntensity 是主线程回调） */
    private val tonePushExec by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "tone-push").apply { isDaemon = true }
        }
    }

    private fun onStatusBarTone(light: Boolean) {
        ToneSignal.setBar(light, "DarkIcon")
        if (lastBarTone == light) return
        val c = appContext ?: return
        lastBarTone = light
        pushToneToApp(c, light)
    }

    /** 宿主 → App 直连（CapsuleClockProvider）：推状态栏明暗。不走广播。 */
    private fun pushToneToApp(c: Context, light: Boolean) {
        runCatching {
            tonePushExec.execute {
                runCatching {
                    c.contentResolver.call(
                        CapsuleClockProvider.URI,
                        CapsuleClockProvider.METHOD_TONE,
                        null,
                        android.os.Bundle().apply {
                            putBoolean(CapsuleClockProvider.EXTRA_TONE_LIGHT, light)
                        }
                    )
                }
            }
        }
    }

    private fun hookClockTap(cl: ClassLoader) {
        val clockNames = arrayOf(
            "com.android.systemui.statusbar.policy.Clock",
            "com.flyme.systemui.statusbar.policy.Clock",
            "com.flyme.systemui.statusbar.policy.FlymeClock",
            "com.flyme.systemui.statusbar.phone.Clock",
            "com.flyme.systemui.statusbar.phone.FlymeClock"
        )
        val after: (HookParam) -> Unit = { param ->
            val view = param.thisObject as? View
            if (view != null) installClockClick(view)
        }
        for (name in clockNames) {
            val clazz = Hooks.findClass(name, cl) ?: continue
            runCatching {
                Hooks.hookAll(clazz, "onAttachedToWindow", after)
                Hooks.hookAll(clazz, "updateClock", after)
                Hooks.hookAll(clazz, "refreshClock", after)
                log("clock tap hooked: $name")
            }.onFailure { log("clock tap hook failed $name: ${it.message}") }
        }
    }

    private fun installClockClick(view: View) {
        val ctx = view.context ?: return
        if (clockHooked[view] == true) return
        clockHooked[view] = true
        view.isClickable = true
        view.setOnClickListener {
            log("clock tapped, open control panel")
            IslandBridge.openPanel(ctx)
        }
    }

    /**
     * 把灵动岛直接挂进状态栏 View 树（参考 rikumi/flyme-mod）：
     * 状态栏 inflate / attach 之后拿到 `PhoneStatusBarView` 这个 ViewGroup，
     * 直接 addView，内容就成了状态栏窗口的一部分。
     */
    private fun hookStatusBarInject(cl: ClassLoader) {
        // 优先挂到整屏的状态栏窗口容器：这样花朵的点击热区能覆盖到状态栏下面一圈
        val candidates = arrayOf(
            // 注意：不要把 NotificationShadeWindowView 放进来。它是下拉面板的整屏容器，
            // 注入进去的胶囊只有拉开控制中心才可见（v1.14.30 的「花跑到面板里」就是这么来的）
            "com.android.systemui.statusbar.phone.StatusBarWindowView",
            "com.flyme.systemui.statusbar.phone.FlymeStatusBarWindowView",
            "com.android.systemui.statusbar.phone.PhoneStatusBarView",
            "com.android.systemui.statusbar.phone.CentralSurfacesPhoneStatusBarView",
            "com.flyme.systemui.statusbar.phone.FlymePhoneStatusBarView",
            "com.flyme.systemui.statusbar.FlymePhoneStatusBarView"
        )
        for (name in candidates) {
            val clazz = Hooks.findClass(name, cl) ?: continue
            statusBarCandidateCount++
            runCatching {
                val callback: (HookParam) -> Unit = { param ->
                    val view = param.thisObject as? ViewGroup
                    val ctx = view?.context
                    if (view != null && ctx != null && !StatusBarIsland.isAttachedTo(view)) {
                        runCatching { ShadeGlassSkin.healStatusBarContainer(view) }
                        if (StatusBarIsland.attach(view)) {
                            IslandSystemUiHost.bindStatusBarIsland(ctx)
                            // 横屏游戏守护：注入成功后开始轮询（每 900ms 一次）
                            runCatching { StatusBarIsland.startGameGuard(ctx) }
                        }
                    }
                }
                Hooks.hookAll(clazz, "onFinishInflate", callback)
                Hooks.hookAll(clazz, "onAttachedToWindow", callback)
                log("statusbar inject hooked: $name")
            }.onFailure { log("statusbar inject hook failed $name: ${it.message}") }
        }
    }

    /**
     * 跳过 SystemUI 的挖孔黑边填充，让画在挖孔位置的花朵能露出来。
     * 只拦 DisplayCutoutBaseView#drawCutouts，不动 onDraw，避免圆角与 HWC 图层一起被抹掉。
     */
    private fun hookCutout(cl: ClassLoader) {
        if (cutoutHooked) return
        runCatching {
            val clazz = Hooks.findClass(
                "com.android.systemui.DisplayCutoutBaseView", cl
            ) ?: run {
                log("cutout: DisplayCutoutBaseView not found")
                return
            }
            val method = Hooks.findMethodExact(clazz, "drawCutouts", Canvas::class.java)
            if (method != null) {
                Hooks.hookMethodBefore(method) { param ->
                    if (hideCutout) {
                        param.result = null
                        param.resultSet = true
                    }
                }
            }
            cutoutHooked = true
            log("cutout: drawCutouts hooked")
        }.onFailure { log("cutout hook failed: ${it.message}") }
    }

    /** App 请求在 SystemUI 进程里渲染，并回执一条 ACK */
    private fun dispatchToHost(ctx: Context, intent: Intent) {
        if (!hostMode) return
        runCatching {
            val snapshot = readSnapshot(intent, config)
            config = snapshot
            val pending = readPendingIntent(intent)
            val seq = intent.getLongExtra(IslandBridge.EXTRA_HOST_SHOW_SEQ, 0L)
            val badge = intent.getIntExtra(IslandBridge.EXTRA_BADGE, -1)
            val ok = IslandSystemUiHost.show(
                ctx = ctx,
                title = intent.getStringExtra(IslandBridge.EXTRA_TITLE).orEmpty(),
                text = intent.getStringExtra(IslandBridge.EXTRA_TEXT).orEmpty(),
                pkg = intent.getStringExtra(IslandBridge.EXTRA_PKG).orEmpty(),
                pendingIntent = pending,
                preview = intent.getBooleanExtra(IslandBridge.EXTRA_PREVIEW, false),
                snapshot = snapshot,
                badge = badge
            )
            IslandSystemUiHost.ackNow(ctx)
            // 只有真的画出来才回 show_ack；App 等不到就会往 API/旧窗回落。
            if (ok) {
                IslandBridge.hostShowAck(
                    ctx, seq,
                    IslandSystemUiHost.lastDrawPath,
                    IslandSystemUiHost.lastDrawWindowType
                )
            }
            log(if (ok) "host: island shown in systemui seq=$seq" else "host: island show failed seq=$seq")
        }.onFailure { log("host show failed: ${it.message}") }
    }

    /** 广播里带下来的应用图标位图（App 侧队列的真实样子）；没有就返回空，宿主再按包名兜底 */
    private fun topIcons(intent: Intent): List<Bitmap> = runCatching {
        @Suppress("DEPRECATION")
        intent.getParcelableArrayListExtra<Bitmap>(IslandBridge.EXTRA_TOP_ICONS).orEmpty()
    }.getOrDefault(emptyList())

    private fun readSnapshot(intent: Intent, base: IslandPrefs.Snapshot): IslandPrefs.Snapshot =
        IslandPrefs.Snapshot(
            yDp = intent.getIntExtra(IslandBridge.EXTRA_Y_DP, base.yDp),
            xDp = intent.getIntExtra(IslandBridge.EXTRA_X_DP, base.xDp),
            widthPercent = intent.getIntExtra(IslandBridge.EXTRA_WIDTH_PERCENT, base.widthPercent),
            dockDp = intent.getIntExtra(IslandBridge.EXTRA_DOCK_DP, base.dockDp),
            dockXDp = IslandBridge.dockXExtra(intent, base.dockXDp),
            dockYDp = IslandBridge.dockYExtra(intent, base.dockYDp),
            flowerInCutout = intent.getBooleanExtra(
                IslandBridge.EXTRA_FLOWER_CUTOUT, base.flowerInCutout
            ),
            animationsEnabled = intent.getBooleanExtra(
                IslandBridge.EXTRA_ANIMATIONS_ENABLED, base.animationsEnabled
            ),
            carrierMode = intent.getIntExtra(IslandBridge.EXTRA_CARRIER_MODE, base.carrierMode),
            hostBigInject = intent.getBooleanExtra(
                IslandBridge.EXTRA_HOST_BIG_INJECT, base.hostBigInject
            ),
            messageDwellMs = intent.getLongExtra(
                IslandBridge.EXTRA_MESSAGE_DWELL_MS, base.messageDwellMs
            ),
            mediaCollapseMs = intent.getLongExtra(
                IslandBridge.EXTRA_MEDIA_COLLAPSE_MS, base.mediaCollapseMs
            )
        ).also {
            // 封面是 App 进程 MediaIslandView 拿到的，宿主进程读不到那份单例，
            // 只能由这条广播带过来；带的是 null 就清掉上一张，别留旧图
            val art = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(IslandBridge.EXTRA_ALBUM_ART, Bitmap::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(IslandBridge.EXTRA_ALBUM_ART) as? Bitmap
            }
            // 只有带封面字段的这条广播才更新；ACTION_HOST_FLOWER 不带封面，
            // 空 extra 会把上一张刚推来的封面清掉 —— 那就不能用 null 兜底清
            if (intent.hasExtra(IslandBridge.EXTRA_ALBUM_ART)) {
                NowArt.set(art)
                // 花是常驻视图：封面晚到（或换歌）必须补一次重绘，否则还画着紫色占位
                handler.post { runCatching { StatusBarIsland.refreshArt() } }
                log("album art in: ${art?.width}x${art?.height}")
            }
        }

    private fun readPendingIntent(intent: Intent): PendingIntent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(IslandBridge.EXTRA_PENDING_INTENT, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(IslandBridge.EXTRA_PENDING_INTENT)
        }

    // ---------------------------------------------------------------- system_server 附加路径

    /** libxposed API 的 system_server 专用入口（onPackageLoaded 在 system_server 里不保证回调） */
    fun onSystemServerStarting(cl: ClassLoader) {
        runCatching { hookSystemServer(cl) }
            .onFailure { log("system_server hook failed: ${it.message}") }
    }

    private fun hookSystemServer(cl: ClassLoader) {
        hookSystemReady(cl)
        // 窗框探针：system_server 手里有所有进程每一扇窗的真实像素框，
        // 桌面那张实况卡不在 SystemUI、dumpsys 又被 Flyme 裁了，只能从这儿量。
        runCatching { WmFrameProbe.install(cl) }
        // 折射帧源：system_server 侧 captureLayers 直取整屏条带（缩 0.5），无 340ms 节流。
        // dev-855 起大胶囊、小胶囊都走这条（App 侧收下后再转发给宿主进程）。
        runCatching { WmFrameProbe.startGlassStrip() }
            .onFailure { log("wm probe failed: ${it.message}") }
        // dev-892：解除无障碍截屏 333ms 限流（只对 takeScreenshot* 调用前把限流时间戳清零），
        // 让 App 用 takeScreenshotOfWindow 走窗口级快照（天然不含胶囊）时能跑到 ~10fps。
        runCatching { hookScreenshotThrottle(cl) }
            .onFailure { log("shot throttle hook failed: ${it.message}") }

        var total = 0
        for (name in SERVER_CLASSES) {
            val clazz = Hooks.findClass(name, cl) ?: continue
            log("server: found $name")
            total += hookServerClass(clazz)
        }
        log("server hooks: $total")
    }

    /**
     * dev-897：把无障碍截屏的 333ms 间隔限制时间戳在调用前清零。
     * AOSP 里 takeScreenshot（整屏）看 long `mRequestTakeScreenshotTimestampMs`，
     * takeScreenshotOfWindow（窗口）看 `mRequestTakeScreenshotOfWindowTimestampMs`，
     * 后者是 SparseArray<Long>（按 windowId 分桶）—— dev-892 只清了 long 字段，
     * 所以窗口截图仍被限流（诊断显示 错=窗限流），退回 340ms 慢节拍。
     * 只 hook 名字含 takeScreenshot 的方法；调用前把 long 时间字段置 0、清空截屏时间戳容器。
     */
    private fun hookScreenshotThrottle(cl: ClassLoader) {
        val names = listOf(
            "com.android.server.accessibility.AccessibilityServiceConnection",
            "com.android.server.accessibility.AbstractAccessibilityServiceConnection",
            "com.android.server.accessibility.AccessibilityManagerService"
        )
        var hooked = 0
        for (name in names) {
            val c = Hooks.findClass(name, cl) ?: continue
            val fields = ArrayList<java.lang.reflect.Field>()
            var cc: Class<*>? = c
            while (cc != null) {
                for (f in cc.declaredFields) {
                    val n = f.name.lowercase()
                    val isLong = f.type == Long::class.javaPrimitiveType ||
                        f.type == java.lang.Long::class.java
                    val isContainer = f.type == android.util.SparseArray::class.java ||
                        f.type == android.util.LongSparseArray::class.java ||
                        Map::class.java.isAssignableFrom(f.type)
                    if ((isLong || isContainer) && n.contains("screenshot")) {
                        runCatching { f.isAccessible = true; fields.add(f) }
                    }
                }
                cc = cc.superclass
            }
            if (fields.isEmpty()) {
                log("shot throttle: $name 没有 Screenshot 时间字段")
                continue
            }
            val methods = runCatching { c.declaredMethods }.getOrNull().orEmpty()
            for (m in methods) {
                if (!m.name.contains("takeScreenshot", ignoreCase = true)) continue
                val ok = Hooks.hookMethodBefore(m) { param ->
                    val obj = param.thisObject ?: return@hookMethodBefore
                    for (f in fields) runCatching {
                        when {
                            f.type == Long::class.javaPrimitiveType -> f.setLong(obj, 0L)
                            f.type == java.lang.Long::class.java -> f.set(obj, 0L)
                            else -> when (val v = f.get(obj)) {
                                is android.util.SparseArray<*> -> v.clear()
                                is android.util.LongSparseArray<*> -> v.clear()
                                is MutableMap<*, *> -> v.clear()
                            }
                        }
                    }
                }
                if (ok) {
                    hooked++
                    log("shot throttle hooked: $name#${m.name}")
                }
            }
        }
        log("shot throttle hooks: $hooked")
    }

    private fun hookSystemReady(cl: ClassLoader) {
        runCatching {
            val amsClass = Hooks.findClass(
                "com.android.server.am.ActivityManagerService",
                cl
            ) ?: return
            Hooks.hookAll(amsClass, "systemReady") { param ->
                resolveContext(param.thisObject)?.let { ensureReceiverRegistered(it) }
            }
        }.onFailure { log("hook systemReady failed: ${it.message}") }
    }

    private fun hookServerClass(clazz: Class<*>): Int {
        var count = 0
        val methods = runCatching { clazz.declaredMethods }.getOrElse { return 0 }
        for (method in methods) {
            if (count >= MAX_HOOK_PER_CLASS) break
            if (Modifier.isAbstract(method.modifiers) || Modifier.isNative(method.modifiers)) continue
            if (!SERVER_KEYWORDS.any { method.name.contains(it, true) }) continue
            val hasNotification = method.parameterTypes.any {
                it == Notification::class.java ||
                    it == StatusBarNotification::class.java ||
                    it.name.endsWith("NotificationRecord")
            }
            if (!hasNotification) continue

            val signature = clazz.name + "#" + method.name +
                method.parameterTypes.joinToString(",") { it.name }
            if (!hookedSignatures.add(signature)) continue

            runCatching {
                Hooks.hookMethod(method) { param -> onServerNotification(param) }
                log("server hooked $signature")
                count++
            }.onFailure { log("server hook failed $signature -> ${it.message}") }
        }
        return count
    }

    private fun onServerNotification(param: HookParam) {
        runCatching {
            val pkg = resolvePackage(param.args) ?: return
            val notification = resolveNotification(param.args) ?: return
            handleNotification(pkg, notification, null)
        }.onFailure { log("server handle failed: ${it.message}") }
    }

    // ---------------------------------------------------------------- 通知处理

    private fun handleNotification(pkg: String, notification: Notification, sbn: StatusBarNotification?) {
        if (pkg.isEmpty()) return
        if (pkg == BuildConfig.APPLICATION_ID || pkg == "android" || pkg == PKG_SYSTEMUI) return
        if (pkg in blockedPackages) return
        if (pkg !in allowedPackages) return

        if (sbn != null && sbn.isGroup &&
            notification.extras?.getCharSequence(Notification.EXTRA_TEXT) == null
        ) return

        // 常驻通知默认不接管：长期占着状态栏，盖上胶囊会像通知被取消了
        if (!handleOngoing && isPersistent(notification)) return

        // 下载/安装进度通知每秒刷新，不能当消息胶囊处理（会一直弹、点掉又回来）
        if (isProgressNotification(notification)) return

        // 媒体播放通知交给 App 内的音乐灵动岛处理（那边能拿到控制键和歌词）
        if (MediaIslandView.isMedia(notification)) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        val key = "$pkg|$title|$text"
        val now = SystemClock.elapsedRealtime()
        if (key == lastKey && now - lastKeyAt < 1200L) return
        lastKey = key
        lastKeyAt = now

        val notificationKey = sbn?.key.orEmpty()
        val bodyKey = "\u0001$title\u0001$text"
        if (notificationKey.isNotEmpty() && recentByNotificationKey[notificationKey] == bodyKey) return
        if (notificationKey.isNotEmpty()) {
            if (recentByNotificationKey.size > 60) recentByNotificationKey.clear()
            recentByNotificationKey[notificationKey] = bodyKey
        }

        val context = resolveContext(null) ?: appContext ?: return
        ensureReceiverRegistered(context)
        showOnMain(context, title, text, pkg, notification.contentIntent, preview = false)
    }

    private fun isPersistent(notification: Notification): Boolean {
        val flags = notification.flags
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return true
        if (flags and Notification.FLAG_NO_CLEAR != 0) return true
        val extras = notification.extras
        return extras != null && extras.getBoolean("android.foregroundService", false)
    }

    /** 进度类通知（下载/安装/传输）：进度没跑完就完全不接管 */
    private fun isProgressNotification(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        val category = runCatching { notification.category }.getOrNull()
        if (category == Notification.CATEGORY_PROGRESS || category == "progress") return true
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1)
        val progress = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        if (indeterminate && progress < 0) return true
        if (max > 0 && progress >= 0 && progress < max) return true
        val body = buildString {
            append(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty())
            append(' ')
            append(extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty())
            append(' ')
            append(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty())
        }
        val flowWord = listOf("下载", "安装", "更新中", "传输", "备份", "复制中", "同步中")
            .any { body.contains(it) }
        return flowWord &&
            (Regex("(?<!\\d)\\d{1,3}%").containsMatchIn(body) ||
                Regex("\\d+(\\.\\d+)?\\s*(B|KB|MB|GB)/s", RegexOption.IGNORE_CASE).containsMatchIn(body))
    }

    // ---------------------------------------------------------------- 渲染

    /**
     * 回到 v1.4 的渲染路径：hook 只负责转发，画面由 App 进程的
     * [IslandOverlayService] 用 TYPE_APPLICATION_OVERLAY 绘制。
     * 这条路径牺牲了「压住状态栏」，但最稳。
     */
    private fun showOnMain(
        context: Context,
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        preview: Boolean
    ) {
        handler.post { startFallback(context, title, text, pkg, pendingIntent, preview) }
    }

    /** 把通知转发给 App 进程的悬浮窗服务 */
    private fun startFallback(
        context: Context,
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        preview: Boolean
    ) {
        val intent = Intent().apply {
            setClassName(BuildConfig.APPLICATION_ID, IslandOverlayService::class.java.name)
            action = IslandOverlayService.ACTION_SHOW_ISLAND
            putExtra(IslandOverlayService.EXTRA_TITLE, title)
            putExtra(IslandOverlayService.EXTRA_TEXT, text)
            putExtra(IslandOverlayService.EXTRA_PKG, pkg)
            putExtra(IslandOverlayService.EXTRA_PENDING_INTENT, pendingIntent)
            putExtra(IslandOverlayService.EXTRA_PREVIEW, preview)
            putExtra(IslandOverlayService.EXTRA_Y_DP, config.yDp)
            putExtra(IslandOverlayService.EXTRA_X_DP, config.xDp)
            putExtra(IslandOverlayService.EXTRA_WIDTH_PERCENT, config.widthPercent)
            putExtra(IslandOverlayService.EXTRA_FROM_HOOK, true)
        }
        runCatching { context.startService(intent) }.onSuccess { return }
        runCatching {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            PendingIntent.getService(context, 1001, intent, flags).send()
        }.onFailure { log("fallback dispatch failed: ${it.message}") }
    }

    // ---------------------------------------------------------------- 参数解析

    private fun resolvePackage(args: Array<Any?>?): String? {
        val strings = args?.filterIsInstance<String>() ?: return null
        strings.firstOrNull { it in allowedPackages }?.let { return it }
        return strings.firstOrNull { looksLikePackage(it) }
    }

    private fun looksLikePackage(value: String): Boolean {
        if (value.length !in 3..120) return false
        if (value.any { it.isWhitespace() }) return false
        return value.count { it == '.' } >= 2
    }

    private fun resolveNotification(args: Array<Any?>?): Notification? {
        args ?: return null
        for (arg in args) {
            when (arg) {
                is Notification -> return arg
                is StatusBarNotification -> return arg.notification
                null -> Unit
                else -> {
                    runCatching {
                        (Hooks.getObjectField(arg, "sbn") as? StatusBarNotification)
                            ?.notification?.let { return it }
                    }
                    runCatching {
                        (Hooks.getObjectField(arg, "mNotification") as? Notification)
                            ?.let { return it }
                    }
                }
            }
        }
        return null
    }

    private fun resolveContext(host: Any?): Context? {
        if (host is Context) return host
        if (host != null) {
            for (field in arrayOf("mContext", "context", "mSystemContext")) {
                runCatching { Hooks.getObjectField(host, field) as? Context }
                    .getOrNull()?.let { return it }
            }
        }
        runCatching { Hooks.currentApplication() }.getOrNull()?.let { return it }
        return runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            cls.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    // ---------------------------------------------------------------- 配置接收器

    /**
     * 统一生命周期命令的宿主端：只做两件事——执行 CLOSE，回 ACK。
     * BIG=只收宿主大胶囊（保留小面板），SMALL=只收宿主小面板，ALL=两者都收。
     * 旧 HIDE_CAPSULE / PANEL_HIDE 接收端仍保留，升级期旧 App 发来的裸广播也能走。
     */
    private fun handleCapsuleCommand(ctx: Context?, intent: Intent) {
        val id = intent.getStringExtra(CapsuleCommandBus.EXTRA_ID).orEmpty()
        val command = intent.getIntExtra(CapsuleCommandBus.EXTRA_COMMAND, 0)
        if (!CapsuleCommandBus.accept(id, command)) {
            log("capsule command duplicate cmd=$command id=$id")
            return
        }
        val origin = intent.getStringExtra(CapsuleCommandBus.EXTRA_ORIGIN).orEmpty()
        val target = intent.getIntExtra(CapsuleCommandBus.EXTRA_TARGET, 0)
        val reason = intent.getStringExtra(CapsuleCommandBus.EXTRA_REASON).orEmpty()
        log(
            "capsule command from=$origin ${CapsuleCommandBus.commandName(command)}" +
                " target=${CapsuleCommandBus.targetName(target)} id=$id reason=$reason"
        )
        if (command == CapsuleCommandBus.CMD_ACK) return
        if (command != CapsuleCommandBus.CMD_CLOSE) return
        val c = ctx ?: appContext ?: resolveContext(null) ?: return
        handler.post {
            runCatching { IslandSystemUiHost.runCloseCommand(c, id, target, reason) }
                .onFailure { log("capsule command close failed: ${it.message}") }
        }
    }

    private fun ensureReceiverRegistered(context: Context) {
        if (isReceiverRegistered) return
        synchronized(this) {
            if (isReceiverRegistered) return
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val action = intent?.action ?: return
                    // system_server（packageName=android）只负责系统级通话路由，绝不处理宿主 UI 动作：
                    // 以前全量动作也注册在 system_server，广播兜底会让 system_server 也建一套宿主
                    // 大胶囊窗口（屏幕上出现两个音乐胶囊），触摸它还会用 package android 的
                    // Context 读 SharedPreferences，抛 No data directory 直接把 system_server 带走。
                    if (ctx?.packageName == "android" &&
                        action != IslandBridge.ACTION_CALL_SPEAKER
                    ) return
                    if (action == CapsuleCommandBus.ACTION) {
                        handleCapsuleCommand(ctx, intent)
                        return
                    }
                    when (action) {
                        IslandBridge.ACTION_CAPSULE_TIMER -> {
                            val event = intent.getIntExtra(IslandBridge.EXTRA_CAPSULE_EVENT, 0)
                            val duration = intent.getLongExtra(IslandBridge.EXTRA_CAPSULE_DURATION, CapsuleSwipe.AUTO_COLLAPSE_MS)
                            val deadline = intent.getLongExtra(IslandBridge.EXTRA_CAPSULE_DEADLINE, 0L)
                            when (event) {
                                IslandBridge.CAPSULE_EVENT_SHOW -> CapsuleCountdown.remoteShow(duration, deadline)
                                IslandBridge.CAPSULE_EVENT_DOWN -> CapsuleCountdown.remoteTouchDown()
                                IslandBridge.CAPSULE_EVENT_UP -> CapsuleCountdown.remoteTouchUp(duration, deadline)
                                IslandBridge.CAPSULE_EVENT_COLLAPSE -> CapsuleCountdown.remoteCollapse()
                            }
                        }
                        IslandBridge.ACTION_SPECTRUM_RESTART -> {
                            val c = ctx ?: appContext ?: Hooks.currentApplication() ?: return
                            handler.post {
                                runCatching {
                                    SpectrumTap.stop()
                                    SpectrumTap.start(c)
                                }
                            }
                        }
                        IslandBridge.ACTION_CALL_SPEAKER -> {
                            // 系统上下文里才调得动 AudioSystem.setForceUse：这里跑的是
                            // system_server / SystemUI，通话路由能真被改掉
                            val on = intent.getBooleanExtra(IslandBridge.EXTRA_SPEAKER_ON, false)
                            val detail = CallAudioRoute.apply(ctx ?: resolveContext(null), on)
                            log("call speaker on=$on → $detail")
                        }
                        IslandBridge.ACTION_UPDATE_PACKAGES -> {
                            val list = intent.getStringArrayListExtra(IslandBridge.EXTRA_PACKAGE_LIST) ?: return
                            handleOngoing = intent.getBooleanExtra(IslandBridge.EXTRA_HANDLE_ONGOING, true)
                            allowedPackages.clear()
                            allowedPackages.addAll(list.filter { it != BuildConfig.APPLICATION_ID })
                            val blocked = intent.getStringArrayListExtra(IslandBridge.EXTRA_BLOCKED_LIST)
                                ?.filter { it.isNotBlank() }
                                .orEmpty()
                            blockedPackages.clear()
                            blockedPackages.addAll(blocked)
                            log("updated packages: $allowedPackages blocked=$blockedPackages handleOngoing=$handleOngoing")
                        }
                        IslandBridge.ACTION_CONFIG -> {
                            config = readSnapshot(intent, config)
                            // 白名单要跟着配置一起下发：宿主进程读不到 App 的 SharedPreferences
                            runCatching {
                                GameGuard.setEnabled(
                                    intent.getBooleanExtra(IslandBridge.EXTRA_GAME_HIDE, true)
                                )
                                GameGuard.setVideoEnabled(
                                    intent.getBooleanExtra(IslandBridge.EXTRA_VIDEO_HIDE, true)
                                )
                                GameGuard.setWhitelist(
                                    intent.getStringArrayExtra(IslandBridge.EXTRA_GAME_WHITELIST)?.toList()
                                )
                            }
                            val pkgs = intent.getStringArrayExtra(IslandBridge.EXTRA_TOP_PKGS)?.toList().orEmpty()
                            val icons = topIcons(intent)
                            // 磨砂参数：宿主读不到 App 的 prefs，只能随配置带；不带来就一直是「磨砂关」
                            if (intent.hasExtra(IslandBridge.EXTRA_GLASS_ON)) {
                                runCatching {
                                    GlassStyle.applyHostConfig(
                                        on = intent.getBooleanExtra(IslandBridge.EXTRA_GLASS_ON, false),
                                        radiusDp = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_RADIUS, GlassStyle.DEFAULT_RADIUS_DP
                                        ),
                                        brightness = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_BRIGHTNESS, GlassStyle.DEFAULT_BRIGHTNESS
                                        ),
                                        rows = intent.getBooleanExtra(IslandBridge.EXTRA_GLASS_ROWS, true),
                                        tintRgb = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_TINT, GlassStyle.DEFAULT_TINT_RGB
                                        ),
                                        tintOriginal = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_TINT_ORIGINAL, false
                                        ),
                                        tintCustom = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_TINT_CUSTOM, false
                                        ),
                                        density = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_DENSITY,
                                            GlassStyle.DEFAULT_TINT_DENSITY
                                        ),
                                        style = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_STYLE,
                                            GlassStyle.DEFAULT_STYLE
                                        ),
                                        classic = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_CLASSIC, false
                                        ),
                                        gpu = intent.getStringExtra(IslandBridge.EXTRA_GLASS_GPU)
                                            ?: GlassStyle.GPU_DEFAULT,
                                        lensOn = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_LENS,
                                            GlassStyle.DEFAULT_EDGE_LENS
                                        ),
                                        snapshotOn = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_SNAPSHOT, false
                                        ),
                                        qyinOn = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_QYIN,
                                            GlassStyle.DEFAULT_QYIN_ON
                                        ),
                                        qyinClarity = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_QYIN_CLARITY,
                                            GlassStyle.DEFAULT_QYIN_CLARITY
                                        ),
                                        qyinGlint = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_QYIN_GLINT, true
                                        ),
                                        qyinShine = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_QYIN_SHINE,
                                            GlassStyle.DEFAULT_QYIN_SHINE
                                        ),
                                        shadeGlass = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_SHADE_GLASS, false
                                        ),
                                        material = intent.getIntExtra(
                                            IslandBridge.EXTRA_GLASS_MATERIAL, 0
                                        ),
                                        capsuleSquare = intent.getBooleanExtra(
                                            IslandBridge.EXTRA_GLASS_CAPSULE_SQUARE, false
                                        )
                                    )
                                }
                            }
                            // dev-1302 §19.457：胶囊盒不透明度 / 防烧屏配置同步到 SystemUI 进程
                            runCatching {
                                FlowerBurnIn.applyHostConfig(
                                    alphaPercent = intent.getIntExtra(
                                        IslandBridge.EXTRA_FLOWER_ALPHA_PCT, 100
                                    ),
                                    burnIn = intent.getBooleanExtra(
                                        IslandBridge.EXTRA_FLOWER_BURN_IN, true
                                    ),
                                    adjust = intent.getBooleanExtra(
                                        IslandBridge.EXTRA_FLOWER_ADJUST, false
                                    )
                                )
                            }
                            // dev-1072 §19.235：开关首次打开时才挂通知背景 hook；切换后立即重画在屏通知卡片
                            runCatching {
                                ShadeGlassSkin.onHostConfig(
                                    intent.getBooleanExtra(IslandBridge.EXTRA_SHADE_GLASS, false)
                                )
                                ShadeGlassSkin.invalidateObserved()
                            }
                            handler.post { IslandSystemUiHost.updateConfig(config, pkgs, icons, full = true) }
                            // dev-841：App 可能刚重启过（静态状态清零）——把宿主手里最新的
                            // 状态栏明暗补推一份（直连），不用等下一次明暗变化
                            runCatching {
                                ToneSignal.barValue()?.let { light ->
                                    val c = appContext ?: ctx ?: return@let
                                    pushToneToApp(c, light)
                                }
                            }
                            log("config updated: $config")
                        }
                        IslandBridge.ACTION_PREVIEW -> {
                            val c = ctx ?: Hooks.currentApplication() ?: return
                            config = readSnapshot(intent, config)
                            showOnMain(
                                c,
                                intent.getStringExtra(IslandBridge.EXTRA_TITLE).orEmpty(),
                                intent.getStringExtra(IslandBridge.EXTRA_TEXT).orEmpty(),
                                intent.getStringExtra(IslandBridge.EXTRA_PKG).orEmpty(),
                                null,
                                preview = true
                            )
                        }
                        IslandBridge.ACTION_GUARD_PEEK -> {
                            val ms = intent.getLongExtra(IslandBridge.EXTRA_GUARD_PEEK_MS, 5000L)
                            handler.post {
                                runCatching { StatusBarIsland.onGuardPeek(ms) }
                                    .onFailure { log("guard peek failed: ${it.message}") }
                            }
                        }
                        IslandBridge.ACTION_HOST_MODE -> {
                            hostMode = intent.getBooleanExtra(IslandBridge.EXTRA_HOST_ENABLED, false)
                            hideCutout = intent.getBooleanExtra(IslandBridge.EXTRA_HIDE_CUTOUT, true)
                            log("host mode=$hostMode hideCutout=$hideCutout")
                            if (!hostMode) IslandSystemUiHost.destroy()
                        }
                        IslandBridge.ACTION_SHOW_TO_HOST -> {
                            val c = ctx ?: appContext ?: Hooks.currentApplication()
                            if (c != null) {
                                handler.post { dispatchToHost(c, intent) }
                            } else {
                                log("host show skipped: no context")
                            }
                        }
                        IslandBridge.ACTION_GLASS_SHARE -> {
                            val bytes = intent.getByteArrayExtra(IslandBridge.EXTRA_GLASS_SHARE_BYTES)
                            val path = intent.getStringExtra(IslandBridge.EXTRA_GLASS_SHARE_PATH)
                            @Suppress("DEPRECATION")
                            val fd = runCatching {
                                intent.getParcelableExtra<android.os.ParcelFileDescriptor>(IslandBridge.EXTRA_GLASS_SHARE_FD)
                            }.getOrNull()
                            val scale = intent.getFloatExtra(IslandBridge.EXTRA_GLASS_SHARE_SCALE, 1f)
                            val ox = intent.getIntExtra(IslandBridge.EXTRA_GLASS_SHARE_ORIGIN_X, 0)
                            val oy = intent.getIntExtra(IslandBridge.EXTRA_GLASS_SHARE_ORIGIN_Y, 0)
                            val gc = ctx ?: appContext ?: currentApp()
                            if (bytes != null || !path.isNullOrBlank() || fd != null) {
                                Thread {
                                    runCatching {
                                        when {
                                            fd != null -> GlassSnapshot.adoptBitmapFd(fd, scale, ox, oy, gc)
                                            bytes != null -> GlassSnapshot.adoptBitmapBytes(bytes, scale, ox, oy, gc)
                                            else -> GlassSnapshot.adoptShared(path!!, scale, ox, oy, gc)
                                        }
                                    }.onFailure {
                                        runCatching { fd?.close() }
                                        log("glass share failed: ${it.message}")
                                    }
                                    handler.post { runCatching { HostBigCapsule.refreshAfterSnapshot() } }
                                }.apply { isDaemon = true }.start()
                            }
                        }
                        IslandBridge.ACTION_HOST_BIG_SNAPSHOT -> {
                            val c = ctx ?: appContext ?: currentApp() ?: return
                            val read = runCatching { IslandBridge.readHostBigSnapshot(intent) }
                            val snapshot = read.getOrNull()
                            if (snapshot == null) {
                                // dev-958：广播快照解析失败以前静默 return，App 侧只看到「没人回」
                                runCatching {
                                    IslandBridge.hostBigEvent(
                                        c, 0L, "diag",
                                        "广播快照解析失败：" +
                                            (read.exceptionOrNull()?.let { it.javaClass.simpleName + ":" + it.message.orEmpty().take(30) }
                                                ?: "readHostBigSnapshot=null")
                                    )
                                }
                                return
                            }
                            handler.post {
                                runCatching {
                                    // 走到广播说明直连没建起来（首帧 / App 或宿主刚重启）：
                                    // 作废旧 Messenger，落点里的 showHostBig 会重新注册一次
                                    HostBigCapsule.invalidateSink()
                                    IslandSystemUiHost.applyHostBigSnapshot(c, snapshot)
                                }.onFailure {
                                    log("host big show failed: ${it.message}")
                                    IslandBridge.hostBigAck(
                                        c, snapshot.revision, false, 0, null, "none", it.message.orEmpty()
                                    )
                                }
                            }
                        }
                        IslandBridge.ACTION_HOST_FLOWER -> {
                            val c = ctx ?: appContext ?: currentApp() ?: return
                            val badge = intent.getIntExtra(IslandBridge.EXTRA_BADGE, 0)
                            val pkgs = intent.getStringArrayExtra(IslandBridge.EXTRA_TOP_PKGS)?.toList().orEmpty()
                            val icons = topIcons(intent)
                            // 广播里自带位置时先落地，宿主就不必再索要一次配置
                            if (intent.hasExtra(IslandBridge.EXTRA_DOCK_DP)) {
                                config = readSnapshot(intent, config)
                            }
                            handler.post {
                                IslandSystemUiHost.lastIconPkgs = pkgs
                                runCatching {
                                    // dev-901：ACTION_HOST_FLOWER 只带位置/尺寸，不是完整 CONFIG；
                                    // 不能把它当成「配置已收到」，否则 SystemUI 重启后永远不再索要
                                    // 玻璃参数/快照开关，花和折射都按默认值跑。
                                    IslandSystemUiHost.updateConfig(config, pkgs, icons, full = false)
                                    IslandSystemUiHost.showFlowerOnly(
                                        c, badge,
                                        intent.getBooleanExtra(IslandBridge.EXTRA_MEDIA_DOCKED, false),
                                        intent.getBooleanExtra(IslandBridge.EXTRA_MEDIA_LIVE, false),
                                        intent.getBooleanExtra(IslandBridge.EXTRA_EXTRA_ROWS, false)
                                    )
                                }
                            }
                        }
                        IslandBridge.ACTION_CARRIER_STATE -> {
                            val snapshot = CarrierSnapshot.fromIntent(intent) ?: return
                            CarrierState.update(snapshot)
                            log("carrier ${snapshot.summary()}")
                            // App 大面板动了，宿主小面板要按它的真实底边跟过去；
                            // 单条消息现在也画在 App 大面板里，不能再等宿主自己的 onMediaLayout。
                            if ((snapshot.process == "APP" || snapshot.process == "HOST") &&
                                snapshot.role == "BIG_PANEL"
                            ) {
                                val c = ctx ?: appContext ?: currentApp()
                                handler.post {
                                    runCatching {
                                        // POC 期不跟真实大胶囊抢位置：App 的胶囊一在屏，
                                        // 宿主这块合成快照立刻让位，否则同一 y 上会叠两块。
                                        // 但镜像模式下 App 主窗是"在但隐身"的权威窗：它报在屏不是真的画在屏上。
                                        // 18:40:37.359 / 18:48:55.469 App 一报在屏，宿主就被这条规则收掉，
                                        // 42ms 后镜像又把它拉起来——"收起→在屏→收起→在屏"来回换手就是这条。
                                        // 注入开着时宿主大胶囊由 App 的快照指挥，这条让位规则必须让路。
                                        // 宿主的判断不能靠读 App 的 SharedPreferences：SystemUI 进程里
                                        // IslandPrefs 很可能读到默认值（hostBigInject=false），门等于没关。
                                        // 宿主自己知道得更准：HostBigCapsule 在屏 = 它是被镜像快照拉起来的。
                                        // 18:54:09.451 rev=3 shown=true，09.456 App 报在屏，
                                        // 09.462 宿主就被这条收掉——App 那扇窗当时已经隐身，报的是假在屏。
                                        val mirroring = c != null && IslandSystemUiHost.isHostBigShowing()
                                        if (c != null && !mirroring && snapshot.process == "APP" && snapshot.visible &&
                                            IslandSystemUiHost.isHostBigShowing()
                                        ) {
                                            IslandSystemUiHost.hideHostBig(
                                                c, "真实大胶囊接管",
                                                keepFlower = false, notifyApp = false
                                            )
                                        }
                                        IslandSystemUiHost.syncHostPanelGeometry()
                                    }
                                }
                            }
                        }
                        IslandBridge.ACTION_PANEL_SHOW -> {
                            val c = ctx ?: appContext ?: currentApp() ?: return
                            val layer = intent.getIntExtra(IslandBridge.EXTRA_PANEL_LAYER, 1)
                            val pkg = intent.getStringExtra(IslandBridge.EXTRA_PANEL_PKG).orEmpty()
                            val user = intent.getIntExtra(IslandBridge.EXTRA_PANEL_USER, 0)
                            val rows = intent.getStringArrayExtra(IslandBridge.EXTRA_PANEL_ROWS)?.toList().orEmpty()
                            val y = intent.getIntExtra(IslandBridge.EXTRA_PANEL_Y, -1)
                            val w = intent.getIntExtra(IslandBridge.EXTRA_PANEL_W, -1)
                            val lead = intent.getLongExtra(IslandBridge.EXTRA_PANEL_LEAD, 0L)
                            val sentAt = intent.getLongExtra(IslandBridge.EXTRA_PANEL_SENT_AT, 0L)
                            val gotAt = android.os.SystemClock.uptimeMillis()
                            handler.post {
                                val t0 = android.os.SystemClock.uptimeMillis()
                                runCatching { HostInboxPanel.show(c, layer, pkg, user, rows, y, w, lead) }
                                    .onFailure {
                                        log("host panel show failed: ${it.message}")
                                        IslandBridge.panelAck(c, false)
                                    }
                                // 链路打点：排队 = 指令发出 → 宿主真正开始建；建 = show() 本身耗时
                                runCatching {
                                    IslandBridge.panelAck(
                                        c, true,
                                        queueMs = t0 - sentAt,
                                        buildMs = android.os.SystemClock.uptimeMillis() - t0,
                                        sentAt = gotAt
                                    )
                                }
                            }
                        }
                        IslandBridge.ACTION_PANEL_HIDE -> {
                            handler.post { runCatching { HostInboxPanel.hide("App 请求收起") } }
                        }
                        IslandBridge.ACTION_PANEL_GEOM -> {
                            val y = intent.getIntExtra(IslandBridge.EXTRA_PANEL_Y, -1)
                            val w = intent.getIntExtra(IslandBridge.EXTRA_PANEL_W, -1)
                            handler.post { runCatching { HostInboxPanel.updateGeometry(y, w) } }
                        }
                        IslandBridge.ACTION_MINI_JUMP -> {
                            val c = ctx ?: appContext ?: currentApp() ?: return
                            // sentFromUid 只在 onReceive 内有效，post 出去之前先取下来
                            val fromUid = runCatching { sentFromUid }.getOrDefault(-1)
                            val fromPkg = runCatching { sentFromPackage }.getOrNull()
                            handler.post {
                                runCatching { IslandSystemUiHost.handleMiniJump(c, intent, fromUid, fromPkg) }
                                    .onFailure { log("mini jump failed: ${it.message}") }
                            }
                        }
                        IslandBridge.ACTION_PING -> {
                            val c = ctx ?: appContext ?: currentApp()
                            if (c != null) {
                                // 宿主窗口级模糊实测：App 进程看不到这组隐藏方法，只能在宿主里试
                                runCatching { HostBlurProbe.runOnce(c) }
                                val type = IslandSystemUiHost.windowType()
                                // 默认不扫窗口树：只在用户点「抓一帧顶部结构」时扫一次，
                                // 把这一帧存成「抓帧顶部结构」，不再每 3 秒后台轮询。
                                handler.post {
                                    val forceCapture = intent?.getBooleanExtra(
                                        IslandBridge.EXTRA_FORCE_CAPTURE, false
                                    ) == true
                                    if (forceCapture) {
                                        IslandStackProbe.forceNextSnapshot()
                                        runCatching { IslandStackProbe.scanNow() }
                                            .onFailure { log("stack probe failed: ${it.message}") }
                                        val best = IslandStackProbe.best()
                                            .ifBlank { IslandStackProbe.summary() }
                                        runCatching { IslandBridge.stackProbe(c, best, best = true) }
                                    }
                                    runCatching { IslandBridge.pongHost(c, type, true, hostDiag()) }
                                    log("host ping -> pong type=$type diag=${hostDiag()}")
                                }
                            }
                        }
                        IslandBridge.ACTION_MEDIA_LAYOUT -> {
                            val expanded = intent?.getBooleanExtra(
                                IslandBridge.EXTRA_MEDIA_EXPANDED, false
                            ) == true
                            handler.post {
                                runCatching { IslandSystemUiHost.onMediaLayout(expanded) }
                                    .onFailure { log("media layout failed: ${it.message}") }
                            }
                        }
                        IslandBridge.ACTION_REMOVE_MESSAGE -> {
                            val pkg = intent.getStringExtra(IslandBridge.EXTRA_PKG).orEmpty()
                            val text = intent.getStringExtra(IslandBridge.EXTRA_TEXT)
                            handler.post { IslandSystemUiHost.removeMessage(pkg, text) }
                        }
                        IslandBridge.ACTION_HIDE_PREVIEW -> {
                            handler.post {
                                runCatching { IslandSystemUiHost.hidePreview() }
                                    .onFailure { log("hide preview failed: ${it.message}") }
                            }
                        }
                        IslandBridge.ACTION_HIDE_CAPSULE -> {
                            handler.post {
                                runCatching { IslandSystemUiHost.hideCapsuleOnly() }
                                    .onFailure { log("hide capsule failed: ${it.message}") }
                            }
                        }
                        IslandBridge.ACTION_HIDE -> {
                            val c = ctx ?: return
                            handler.post {
                                runCatching {
                                    c.startService(Intent().apply {
                                        setClassName(
                                            BuildConfig.APPLICATION_ID,
                                            IslandOverlayService::class.java.name
                                        )
                                        this.action = IslandOverlayService.ACTION_HIDE_ISLAND
                                    })
                                }.onFailure { log("hide dispatch failed: ${it.message}") }
                            }
                        }
                    }
                }
            }

            val systemServerReceiver = context.packageName == "android"
            val filter = IntentFilter().apply {
                if (systemServerReceiver) {
                    // dev-948：system_server 只收系统级通话路由；宿主大/小胶囊与花只在 SystemUI 进程
                    addAction(IslandBridge.ACTION_CALL_SPEAKER)
                    return@apply
                }
                addAction(IslandBridge.ACTION_UPDATE_PACKAGES)
                addAction(IslandBridge.ACTION_CONFIG)
                addAction(IslandBridge.ACTION_PREVIEW)
                addAction(IslandBridge.ACTION_HIDE)
                addAction(IslandBridge.ACTION_HIDE_CAPSULE)
                addAction(CapsuleCommandBus.ACTION)
                addAction(IslandBridge.ACTION_HIDE_PREVIEW)
                addAction(IslandBridge.ACTION_HOST_MODE)
                addAction(IslandBridge.ACTION_GUARD_PEEK)
                addAction(IslandBridge.ACTION_SHOW_TO_HOST)
                addAction(IslandBridge.ACTION_PING)
                addAction(IslandBridge.ACTION_MINI_JUMP)
                addAction(IslandBridge.ACTION_HOST_FLOWER)
                addAction(IslandBridge.ACTION_HOST_BIG_SNAPSHOT)
                addAction(IslandBridge.ACTION_CARRIER_STATE)
                addAction(IslandBridge.ACTION_PANEL_SHOW)
                addAction(IslandBridge.ACTION_PANEL_HIDE)
                addAction(IslandBridge.ACTION_PANEL_GEOM)
                addAction(IslandBridge.ACTION_REMOVE_MESSAGE)
                addAction(IslandBridge.ACTION_CAPSULE_TIMER)
                addAction(IslandBridge.ACTION_CALL_SPEAKER)
                addAction(IslandBridge.ACTION_MEDIA_LAYOUT)
                addAction(IslandBridge.ACTION_SPECTRUM_RESTART)
                addAction(IslandBridge.ACTION_GLASS_SHARE)
                addAction(IslandBridge.ACTION_GLASS_LIVE)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
                bridgeReceiver = receiver
                isReceiverRegistered = true
                log("bridge receiver registered systemServer=$systemServerReceiver")
                runCatching { IslandBridge.pongHost(context, IslandSystemUiHost.windowType(), true) }
            }.onFailure { log("registerReceiver failed: ${it.message}") }
        }
    }


    /** 一句话宿主自检：钩子命中、状态栏类命中、接收器是否注册、当前窗口类型 */
    private fun hostDiag(): String {
        val bar = if (statusBarCandidateCount > 0) "状态栏类=${statusBarCandidateCount}" else "状态栏类=未命中"
        return "监听钩子=$hookedListenerCount｜$bar｜接收器=${if (isReceiverRegistered) "已注册" else "未注册"}" +
            "｜窗口类型=${IslandSystemUiHost.windowType()}" +
            "｜注入就绪=${if (StatusBarIsland.isReady) "是" else "否"}" +
            "｜承载模式=${when (config.carrierMode) {
                IslandPrefs.CARRIER_UI -> "强制UI"
                IslandPrefs.CARRIER_API -> "强制API"
                IslandPrefs.CARRIER_APP -> "强制APP"
                else -> "自动"
            }}" +
            "｜注入花=${if (StatusBarIsland.flowerVisible) "在" else "无"}" +
            (IslandWindowDiag.lastFailure.takeIf { it.isNotBlank() }?.let { "｜建窗失败=$it" } ?: "") +
            "｜宿主=${if (appContext != null) "有Context" else "无Context"}" +
            "｜${IslandView.windowStat()}" +
            "｜${IslandSystemUiHost.miniDiag()}" +
            "｜${IslandSystemUiHost.flowerDiag()}" +
            "｜注入花px=${StatusBarIsland.sizeDiag()}" +
            "｜触碰板=${StatusBarIsland.touchPadDiag()}" +
            "｜挖孔板=${StatusBarIsland.cutoutPadDiag()}" +
            "｜触摸=${StatusBarIsland.touchDiag()}" +
            // 大胶囊在宿主进程时，只有这里能拿到它真正的窗和 SC
            "｜大胶囊窗=${BigCapsulePanelHost.peek()?.windowDiag() ?: "无"}" +
            "｜模糊探测=${BlurSweep.report(BigCapsulePanelHost.peek()?.sweepRoot(), BigCapsulePanelHost.peek()?.sweepWindow()).joinToString("；")}" +
            "｜逐行区域=${RowBlurRegions.lastResult}" +
            "｜小面板区史=${RowBlurRegions.panelTraceSummary()}" +
            "｜小面板精简史=${RowBlurRegions.compactPanelTraceSummary()}" +
            "｜通知皮肤探针=${ShadeSkinProbe.summary()}" +
            "｜通知玻璃=${ShadeGlassSkin.summary()}" +
            "｜签名=${BlurSweep.signatures().joinToString("；").take(260)}" +
            "｜活窗探测=${BlurSweep.lastLive.ifBlank { "未跑" }}" +
            "｜自检=${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}" +
            "｜代码=${BuildConfig.VERSION_CODE}(${BuildConfig.VERSION_NAME})" +
            "｜构建=${BuildTag.DIAG_BUILD}" +
            "｜进程=${moduleProc()}" +
            "｜模块=${moduleApkDiag()}"
    }

    /**
     * 宿主到底从哪个文件加载了模块代码。
     *
     * 实测踩过的坑：App 已经升到 1.15.69，SystemUI 里的代码还是 148 ——「重启作用域」
     * 「重启 Zygote」都点过，注入的仍是旧代码。这种情况多半是 LSPosed/Flyme Mod 还
     * 拿着旧 APK 路径（更新后 data/app 路径会换），需要把模块关掉再打开重新登记。
     * 所以这里把「加载到的 APK 路径 + 它的版本号 + 进程名」一起回传，一眼就能看出来。
     */
    private fun moduleApkDiag(): String {
        val path = runCatching {
            DynamicIslandHook::class.java.protectionDomain?.codeSource?.location?.path
        }.getOrNull()
        // inMemoryDexClassLoader 没有 codeSource：去 /proc/self/maps 捞模块 APK 的真实路径，
        // 只有这条路能看出「宿主到底加载了新包还是旧包」
        val fromMaps = runCatching {
            java.io.File("/proc/self/maps").readLines()
                .mapNotNull { line -> line.substringAfter(' ').trim().takeIf { it.contains(".apk") } }
                .firstOrNull { it.contains("dynamicisland") }
        }.getOrNull()
        val chain = runCatching {
            var cl: ClassLoader? = DynamicIslandHook::class.java.classLoader
            val sb = StringBuilder()
            var depth = 0
            while (cl != null && depth < 3) {
                sb.append(cl.javaClass.simpleName).append('|')
                cl = cl.parent
                depth++
            }
            sb.toString()
        }.getOrNull() ?: "?"
        if (path.isNullOrBlank()) {
            return "内存/未知" + (fromMaps?.let { "｜maps=" + it.substringAfterLast('/') } ?: "｜maps=无") + "｜cl=$chain"
        }
        val vc = runCatching {
            @Suppress("DEPRECATION")
            val pkg = appContext?.packageManager?.getPackageArchiveInfo(path, 0)
            pkg?.longVersionCode?.toString() ?: "?"
        }.getOrNull() ?: "?"
        return "$path@vc$vc｜cl=$chain"
    }

    private fun moduleProc(): String {
        val pid = android.os.Process.myPid()
        val name = runCatching {
            val am = appContext?.getSystemService(android.app.ActivityManager::class.java)
            am?.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName
        }.getOrNull()
        return "${name ?: "?"}($pid)"
    }

    private fun log(message: String) {
        Hooks.log(message)
    }
}
