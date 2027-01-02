package com.example.dynamicislandxposed

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.Surface

/**
 * 横屏游戏守护：横屏 + 前台是游戏时，花和小胶囊整套不出现。
 *
 * 识别顺序（借鉴 flymebobo 的场景守护，按「越可靠越先问」排）：
 *  1. 白名单（用户自填的包名 / 前缀，兜渠道包）；
 *  2. 内置名单 [GameCatalog]（79 条，含国际版）；
 *  3. 系统分类 `CATEGORY_GAME` / `FLAG_IS_GAME`（最可靠的声明式标记）；
 *  4. 引擎 Activity 特征（Unity / Unreal / Cocos / Godot 的主 Activity 类名，
 *     坑就在这：不少游戏既不写分类、包名也没进任何名单，但类名骗不了人）；
 *  其余一律当非游戏，直接显示。
 *
 * 取前台只在有权限的进程里做：SystemUI 拿得到 `getRunningTasks(1)`，App 进程拿不到，
 * 所以 App 侧的结果由宿主广播过来（[setExternal]），两边合起来才算最终状态。
 *
 * 取不到前台包名时一律**不隐藏**：宁可在游戏里多显示一朵花，也不要因为误判把正常通知吞掉。
 */
object GameGuard {

    private const val CHECK_GAP_MS = 700L

    /**
     * 退出场景的保持时间。游戏经常一瞬间掉出「横屏游戏」状态——切后台看广告、
     * 播片头曲时解锁了方向、弹一次系统权限框——不压住这段抖动，花和小胶囊会
     * 跟着一闪一闪地重开窗口。进入场景不加延迟，藏得快才是要点。
     */
    private const val EXIT_HOLD_MS = 1600L

    /**
     * 横屏全屏视频应用：看剧时胶囊不该压在画面上。
     * 名单来自实际会横屏全屏播放的几个，Activity 类名再兜一层（视频播放页/全屏页）。
     */
    private val VIDEO_PACKAGES = setOf(
        "tv.danmaku.bili",              // 哔哩哔哩
        "tv.danmaku.bilibilihd",        // 哔哩哔哩 HD
        "com.bilibili.app.in",          // 哔哩哔哩国际版
        "com.qiyi.video",               // 爱奇艺
        "com.tencent.qqlive",           // 腾讯视频
        "com.youku.phone",              // 优酷
        "com.mgtv.phone",               // 芒果TV
        "com.sohu.sohuvideo",           // 搜狐视频
        "com.letv.android.client",      // 乐视视频
        "com.netflix.mediaclient",      // Netflix
        "com.google.android.youtube",   // YouTube
        "com.amazon.avod.thirdpartyclient"
    )
    private val VIDEO_HINTS = listOf("videoplayer", "videoactivity", "playeractivity", "fullscreen")

    /** 引擎主 Activity 类名特征（小写比对） */
    private val ENGINE_HINTS = listOf(
        "unityplayer", "gameactivity", "cocos2dx", "unreal", "godot"
    )

    /** 宿主（SystemUI）判定出来的状态 */
    @Volatile
    private var local = false

    /** 宿主通过广播告诉 App 的状态 */
    @Volatile
    private var external = false

    /**
     * 这次隐藏是「横屏看视频」而不是游戏。
     * 视频场景不再一律不弹：新消息胶囊照弹，但整窗降到 30% 透明度，尽量不挡画面。
     * 游戏场景维持原口径（不弹）。
     */
    @Volatile
    private var videoLocal = false

    @Volatile
    private var videoExternal = false

    /** 最近一次判定的说明，给诊断行用 */
    @Volatile
    var report = "未检测"
        private set

    /** 白名单：包名，或以 `.` / `*` 结尾的前缀。宿主进程里由 CONFIG 广播灌进来 */
    @Volatile
    private var whitelist: List<String> = IslandPrefs.BUILTIN_GAME_WHITELIST

    /** 用户手动划掉的包（系统识别成游戏也要放出来），同样支持前缀 */
    @Volatile
    private var excluded: List<String> = emptyList()

    fun setWhitelist(list: List<String>?) {
        val all = list?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }
            ?: IslandPrefs.BUILTIN_GAME_WHITELIST
        excluded = all.filter { it.startsWith("!") }.map { it.substring(1) }.filter { it.isNotEmpty() }
        whitelist = all.filter { !it.startsWith("!") }
    }

    fun excludedHit(pkg: String): Boolean = matchRule(pkg, excluded)

    /** 白名单命中：`com.a.b` 精确；`com.a.b*` / `com.a.b.` 前缀；裸 `com.a.b` 也当它自己的前缀 */
    fun whitelistHit(pkg: String): Boolean = matchRule(pkg, whitelist)

    private fun matchRule(pkg: String, rules: List<String>): Boolean {
        val p = pkg.lowercase()
        return rules.any { r ->
            when {
                r.endsWith("*") -> p.startsWith(r.dropLast(1))
                r.endsWith(".") -> p.startsWith(r)
                else -> p == r || p.startsWith("$r.")
            }
        }
    }

    private var lastCheckAt = 0L
    private var lastPkg: String? = null
    private var exitSince = 0L

    /** 最近几个前台包名 + 判据，方便在诊断里核对到底是哪个包、走的哪条路 */
    private val recent = ArrayDeque<String>()

    /** 真正进入隐藏的时刻与次数：用来证明“打在游戏里到底藏没藏”，而不是事后看当时的方向 */
    @Volatile
    private var lastHideAt = ""
    @Volatile
    private var hideCount = 0
    private val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())

    /** 宿主进程读不到 App 的 SharedPreferences，开关状态随 CONFIG 广播带过来 */
    @Volatile
    private var remoteEnabled: Boolean? = null
    @Volatile
    private var remoteVideoEnabled: Boolean? = null

    fun setEnabled(value: Boolean) {
        remoteEnabled = value
    }

    fun setVideoEnabled(value: Boolean) {
        remoteVideoEnabled = value
    }

    fun enabled(context: Context): Boolean =
        remoteEnabled ?: IslandPrefs.gameHideEnabled(context)

    fun videoEnabled(context: Context): Boolean =
        remoteVideoEnabled ?: IslandPrefs.videoHideEnabled(context)

    fun isVideoPackage(context: Context, pkg: String, cls: String?): Boolean {
        if (VIDEO_PACKAGES.contains(pkg)) return true
        val low = (cls ?: "").lowercase()
        return low.isNotEmpty() && VIDEO_HINTS.any { low.contains(it) }
    }

    /** 手动呼出：游戏里临时解除隐藏的截止时刻（elapsedRealtime） */
    @Volatile
    private var peekUntil = 0L

    /** 从游戏助手/快捷方式呼出：临时解除隐藏 [ms] 毫秒，到点自动恢复 */
    fun peek(ms: Long = 8000L) {
        peekUntil = android.os.SystemClock.elapsedRealtime() + ms
    }

    /**
     * dev-1032：root/Shizuku 下拉临时唤出胶囊盒的独立窗口。
     *
     * 与 [peek] 不同，这里**不会**让 [isSuppressed] 变成 false：
     * 只允许已守隐的花在窗口内显示 5 秒，自动消息弹出/视频 30% 等规则都不变。
     * App 进程和 SystemUI 宿主进程各有一份，由桥接广播同步。
     */
    @Volatile
    private var rootPeekUntil = 0L

    fun armRootPeek(ms: Long = 5000L) {
        rootPeekUntil = android.os.SystemClock.elapsedRealtime() + ms.coerceIn(500L, 15_000L)
    }

    fun rootPeekActive(): Boolean =
        rootPeekUntil > android.os.SystemClock.elapsedRealtime()

    fun rootPeekRemainingMs(): Long =
        (rootPeekUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    fun clearRootPeek() {
        rootPeekUntil = 0L
    }

    /** root 或已授权 Shizuku 至少有一路可用（与诊断里的 root 可用/Shizuku 授权同口径） */
    fun privilegedPullAvailable(): Boolean = runCatching {
        (ShizukuFrames.alive && ShizukuFrames.granted) || RootShell.cachedSuAvailable()
    }.getOrDefault(false)

    /** dev-1006：App 自判当前是否处于白名单/名单游戏（无障碍前景包名 + 未知横屏全屏窗兜底） */
    @Volatile
    private var appGame = false
    private var appGameExitAt = 0L

    // dev-1338：下拉面板期间抢无障碍前台的系统 UI 容器；仅在面板/rootPeek 有效期内延迟退出。
    private val panelOverlayPackages = setOf(
        "com.flyme.systemuitools",
        "com.flyme.systemuiex",
        "com.flyme.systemui",
        "com.android.systemui"
    )
    private var lastPanelHoldLogAt = 0L

    fun isPanelOverlayPackage(pkg: String?): Boolean {
        val p = pkg?.trim()?.lowercase().orEmpty()
        return p.isNotEmpty() && p in panelOverlayPackages
    }

    fun isSuppressed(): Boolean {
        if (android.os.SystemClock.elapsedRealtime() < peekUntil) return false
        return local || external || appVideo || appGame
    }

    /** 隐藏的起因是不是横屏视频（App 侧由宿主广播带过来，宿主侧自己判；App 自判兜底也算） */
    fun isVideoScene(): Boolean = videoLocal || videoExternal || appVideo

    /** dev-1365 §19.536：测试台建窗被守护静默拦截时，把各分量打出来定位是哪一路没退。 */
    fun stateText(): String {
        val peek = android.os.SystemClock.elapsedRealtime() < peekUntil
        return "supp=${isSuppressed()} local=$local external=$external " +
            "appGame=$appGame appVideo=$appVideo videoLocal=$videoLocal videoExternal=$videoExternal peek=$peek"
    }

    // ---------------------------------------------------------------- dev-961：App 自判兜底
    //
    // 宿主（SystemUI）那条判定依赖它拿得到前台包名；宿主一旦没广播（非注入 / 循环没跑 / 权限），
    // App 不能干等。App 自己用「屏幕旋转角 + 通知使用权拿到的 MediaSession」判横屏视频：
    //   · 横屏（Display.rotation 90/270）
    //   · 名单内视频 App 的会话在 PLAYING / BUFFERING / CONNECTING
    // 零新权限（通知使用权本来就有）。只判视频，不判游戏。

    /** App 进程自判：当前是否处于「横屏视频」守护 */
    @Volatile
    private var appVideo = false
    private var appVideoExitAt = 0L

    /**
     * App 进程约 1s 调一次。playingVideoPkg 非 null = 已满足「横屏 + 视频 App 会话在播」。
     * 进入立即生效；退出压 [EXIT_HOLD_MS] 防抖（和宿主侧同一口径）。
     * @return 现在 App 自判是否在守护
     */
    fun evaluateAppVideo(now: Long, playingVideoPkg: String?): Boolean {
        if (playingVideoPkg != null) {
            appVideoExitAt = 0L
            if (!appVideo) {
                appVideo = true
                report = "App自判 横屏视频 $playingVideoPkg → 隐藏（不影响画面）"
            }
            return true
        }
        if (!appVideo) {
            appVideoExitAt = 0L
            return false
        }
        if (appVideoExitAt == 0L) {
            appVideoExitAt = now
            return true
        }
        if (now - appVideoExitAt < EXIT_HOLD_MS) return true
        appVideoExitAt = 0L
        appVideo = false
        report = "App自判 横屏视频结束 → 显示"
        return false
    }

    /** dev-967：诊断用——App 自判横屏视频守护是否生效 */
    fun appVideoActive(): Boolean = appVideo

    /** dev-1336：诊断用——App 自判游戏状态是否为真（不改变守护判定） */
    fun appGameActive(): Boolean = appGame

    /**
     * dev-1006：App 侧自判游戏守护。
     * 宿主（SystemUI）仍跑旧 dev-962，且其 getRunningTasks 偶尔抓不到游戏（本机 QQ 飞车实测
     * 宿主最近列表里根本没出现游戏包名）；App 自己用无障碍事件里的前景包名 + 竖/横屏判定补上。
     * 兜底：横屏下出现“包名/标题都取不到的满屏应用窗”也按游戏藏（不少游戏 SurfaceView 窗拿不到 root）。
     */
    fun evaluateAppGame(
        context: Context,
        now: Long,
        pkg: String?,
        cls: String?,
        unknownFullscreenLandscape: Boolean,
        deferPanelOverlayExit: Boolean = false
    ): Boolean {
        val p = pkg?.trim().orEmpty()
        val v = if (p.isEmpty()) null else classify(context, p, cls)
        val byPkg = v?.game == true
        val byUnknown = !byPkg && unknownFullscreenLandscape && isLandscape(context)
        val want = enabled(context) && (byPkg || byUnknown)
        if (want) {
            appGameExitAt = 0L
            if (!appGame) {
                appGame = true
                val src = if (byPkg) v?.source else "未知全屏窗"
                report = "App自判 游戏 ${p.ifEmpty { "未知包名" }}［${src ?: "名单"}${shortCls(cls)}］→ 隐藏"
                FlowerLoopDiag.event("Guard", "App进游戏", report, dedupeMs = 1000L)
                PullDiag.event(
                    "App", "Guard",
                    "enter pkg=$p cls=${cls.orEmpty()} src=${src ?: "-"} unknown=$byUnknown",
                    dedupeMs = 200L
                )
            }
            return isSuppressed()
        }
        if (!appGame) {
            appGameExitAt = 0L
            return isSuppressed()
        }
        if (deferPanelOverlayExit && isPanelOverlayPackage(p)) {
            // dev-1338：下拉面板把无障碍前台短暂切成 systemuitools/systemuiex 时，
            // 只要 shade/rootPeek 仍在面板手势窗口内，就不启动 1.6s 退出计时。
            appGameExitAt = 0L
            if (now - lastPanelHoldLogAt >= 900L) {
                lastPanelHoldLogAt = now
                PullDiag.event(
                    "App", "Guard",
                    "hold-panel pkg=$p cls=${cls.orEmpty()} shade/peek active",
                    dedupeMs = 800L
                )
            }
            return isSuppressed()
        }
        if (appGameExitAt == 0L) {
            appGameExitAt = now
            FlowerLoopDiag.event("Guard", "App游戏退出保持", p.ifEmpty { "未知包名" }, dedupeMs = 1000L)
            PullDiag.event(
                "App", "Guard",
                "miss pkg=$p cls=${cls.orEmpty()} hold=${EXIT_HOLD_MS}ms",
                dedupeMs = 200L
            )
            return isSuppressed()
        }
        if (now - appGameExitAt < EXIT_HOLD_MS) return isSuppressed()
        appGameExitAt = 0L
        appGame = false
        report = "App自判 游戏结束 → 显示"
        FlowerLoopDiag.event("Guard", "App退游戏", p.ifEmpty { "未知包名" }, dedupeMs = 1000L)
        PullDiag.event(
            "App", "Guard",
            "exit pkg=$p cls=${cls.orEmpty()} unknown=$byUnknown",
            dedupeMs = 200L
        )
        return isSuppressed()
    }

    fun setExternal(value: Boolean, video: Boolean = false) {
        val nextVideo = value && video
        val changed = external != value || videoExternal != nextVideo
        external = value
        videoExternal = nextVideo
        if (changed) {
            FlowerLoopDiag.event(
                "Guard", "外部状态",
                "suppress=$value video=$video",
                dedupeMs = 500L
            )
            PullDiag.event(
                "App", "Guard",
                "external=${if (value) "1" else "0"} video=${if (video) "1" else "0"}",
                dedupeMs = 200L
            )
        }
    }

    fun setLocal(value: Boolean, why: String, video: Boolean = false) {
        val changed = local != value
        local = value
        videoLocal = value && video
        report = why
        if (changed) {
            PullDiag.event(
                "Guard", "Local",
                "local=${if (value) "1" else "0"} video=${if (video) "1" else "0"} why=${why.take(80)}",
                dedupeMs = 200L
            )
        }
    }

    /**
     * 横屏判定：显示器的实际旋转角或资源方向任一为横屏即算横屏。
     * dev-989：横屏现场日志曾出现 `横屏=否` 但画面/资源都是横屏，旋转角在部分 Flyme 场景会滞后/报 0；
     * 这里不再让 ROTATION_0/180 直接否决资源方向，两边取 OR。
     */
    fun isLandscape(context: Context): Boolean {
        val rot = runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
        }.getOrNull()
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) return true
        return context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    }

    /** 前台包名：拿不到（无权限 / 任务栈为空）返回 null */
    fun foregroundPackage(context: Context): String? =
        foregroundComponent(context)?.packageName

    /** 前台 Activity（包名 + 类名都要：引擎特征藏在类名里） */
    fun foregroundComponent(context: Context): ComponentName? = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        val tasks = am.getRunningTasks(1)
        tasks?.firstOrNull()?.topActivity
    }.getOrNull()

    /** 判定结果：是不是游戏 + 走的哪条判据（判据写进诊断，下一次漏判能自己解释自己） */
    data class Verdict(val game: Boolean, val source: String)

    fun classify(context: Context, pkg: String, cls: String?): Verdict {
        // 手动划掉的优先于一切自动判据：宁可少藏一次，也不要跟用户的选择顶牛
        if (excludedHit(pkg)) return Verdict(false, "已排除")
        if (whitelistHit(pkg)) return Verdict(true, "白名单")
        return auto(context, pkg, cls)
    }

    /** 只看系统/名单/引擎这三路，不看用户的白名单和排除表（设置页画勾选框要用） */
    fun auto(context: Context, pkg: String, cls: String?): Verdict {
        if (GameCatalog.BUILTIN.contains(pkg)) return Verdict(true, "名单")
        val byMark = runCatching {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                ai.category == ApplicationInfo.CATEGORY_GAME
            ) {
                "分类"
            } else if ((ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0) {
                "游戏标记"
            } else {
                null
            }
        }.getOrNull()
        if (byMark != null) return Verdict(true, byMark)
        val low = (cls ?: "").lowercase()
        if (low.isNotEmpty() && ENGINE_HINTS.any { low.contains(it) }) {
            return Verdict(true, "引擎")
        }
        return Verdict(false, "非游戏")
    }

    fun isGamePackage(context: Context, pkg: String): Boolean =
        classify(context, pkg, null).game

    /**
     * 在宿主进程里周期调用（约 700ms 一次，内部自己节流）。
     * @return 当前是否要隐藏
     */
    fun evaluate(context: Context): Boolean {
        if (!enabled(context)) {
            local = false
            videoLocal = false
            exitSince = 0L
            report = "开关关闭"
            return isSuppressed()
        }
        // 不再要求横屏：竖屏游戏（卡牌、放置、竖版 MMO）同样会被胶囊压住画面，
        // 用户勾了白名单就是要它藏。方向只写进诊断，不再参与判定。
        val landscape = isLandscape(context)
        val now = SystemClock.elapsedRealtime()
        if (now - lastCheckAt < CHECK_GAP_MS) return isSuppressed()
        lastCheckAt = now

        val comp = foregroundComponent(context)
        val pkg = comp?.packageName
            ?: return settle(false, "取不到前台包名（不隐藏）", now)
        val cls = comp.className
        val v = classify(context, pkg, cls)
        // 横屏全屏视频：不隐藏会直接压在画面上，独立开关，默认开
        val video = !v.game && landscape && videoEnabled(context) &&
            isVideoPackage(context, pkg, cls)
        lastPkg = pkg

        val source = if (v.game) v.source else if (video) "视频" else v.source
        val tag = pkg + "[" + source + "]"
        if (recent.lastOrNull() != tag) {
            recent.addLast(tag)
            while (recent.size > 4) recent.removeFirst()
        }
        val where = if (landscape) "横屏" else "竖屏"
        val why = when {
            v.game -> "${where}游戏 $pkg［${v.source}${shortCls(cls)}］→ 隐藏"
            video -> "${where}视频 $pkg${shortCls(cls)} → 隐藏（不影响画面）"
            else -> "${where}非游戏 $pkg${shortCls(cls)}"
        }
        return settle(v.game || video, why, now, video)
    }

    /** 进入/退出统一走这里：进入立即生效，退出压 [EXIT_HOLD_MS] 防抖 */
    private fun settle(want: Boolean, why: String, now: Long, video: Boolean = false): Boolean {
        if (want) {
            videoLocal = video
            exitSince = 0L
            if (!local) {
                hideCount++
                lastHideAt = stamp.format(java.util.Date())
                FlowerLoopDiag.event("Guard", "宿主进守护", why, dedupeMs = 1000L)
            }
            local = true
            report = why
            return isSuppressed()
        }
        if (!local) {
            exitSince = 0L
            videoLocal = false
            report = why
            return isSuppressed()
        }
        if (exitSince == 0L) {
            exitSince = now
            report = "$why｜先保持隐藏 ${EXIT_HOLD_MS}ms"
            FlowerLoopDiag.event("Guard", "退出保持", why, dedupeMs = 1000L)
            return isSuppressed()
        }
        val left = EXIT_HOLD_MS - (now - exitSince)
        if (left > 0) {
            report = "$why｜保持隐藏 还有${left}ms"
            return isSuppressed()
        }
        exitSince = 0L
        local = false
        videoLocal = false
        report = why
        FlowerLoopDiag.event("Guard", "宿主退守护", why, dedupeMs = 1000L)
        return isSuppressed()
    }

    /** 诊断里只留类名尾段，省地方 */
    private fun shortCls(cls: String?): String {
        if (cls.isNullOrBlank()) return ""
        val tail = cls.substringAfterLast('.')
        return "｜类=$tail"
    }

    fun diag(): String {
        val base = if (isSuppressed()) (if (isVideoScene()) "视频隐藏中" else "隐藏中") else "显示"
        val src = buildString {
            if (local) append("宿主判定")
            if (local && external) append("+")
            if (external) append("App判定")
            if (appVideo) {
                if (isNotEmpty()) append("+")
                append("App自判")
            }
            if (appGame) {
                if (isNotEmpty()) append("+")
                append("App自判游戏")
            }
        }
        val seen = if (recent.isEmpty()) "" else "｜最近=" + recent.joinToString(",")
        val hid = if (hideCount == 0) "｜还没藏过" else "｜上次隐藏=$lastHideAt（共${hideCount}次）"
        val pool = "｜名单${GameCatalog.BUILTIN.size}条+白名单${whitelist.size}条"
        val rootPeek = if (rootPeekActive()) {
            val left = ((rootPeekUntil - android.os.SystemClock.elapsedRealtime()) / 1000L + 1L).coerceAtLeast(1L)
            "｜root临时唤出剩${left}s"
        } else ""
        return "$base（$report${if (src.isNotEmpty()) "｜$src" else ""}$seen$hid$pool$rootPeek）"
    }
}
