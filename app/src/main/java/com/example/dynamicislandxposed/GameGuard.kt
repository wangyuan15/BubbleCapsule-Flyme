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

    fun isSuppressed(): Boolean = local || external

    /** 隐藏的起因是不是横屏视频（App 侧由宿主广播带过来，宿主侧自己判） */
    fun isVideoScene(): Boolean = videoLocal || videoExternal

    fun setExternal(value: Boolean, video: Boolean = false) {
        external = value
        videoExternal = value && video
    }

    fun setLocal(value: Boolean, why: String, video: Boolean = false) {
        local = value
        videoLocal = value && video
        report = why
    }

    /**
     * 横屏判定：优先看显示器的实际旋转角，读不到才退回资源方向。
     * SystemUI 的 configuration 在切方向那一下会慢半拍，旋转角是即时的。
     */
    fun isLandscape(context: Context): Boolean {
        val rot = runCatching {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation
        }.getOrNull()
        when (rot) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> return true
            Surface.ROTATION_0, Surface.ROTATION_180 -> return false
        }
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
        }
        val seen = if (recent.isEmpty()) "" else "｜最近=" + recent.joinToString(",")
        val hid = if (hideCount == 0) "｜还没藏过" else "｜上次隐藏=$lastHideAt（共${hideCount}次）"
        val pool = "｜名单${GameCatalog.BUILTIN.size}条+白名单${whitelist.size}条"
        return "$base（$report${if (src.isNotEmpty()) "｜$src" else ""}$seen$hid$pool）"
    }
}
