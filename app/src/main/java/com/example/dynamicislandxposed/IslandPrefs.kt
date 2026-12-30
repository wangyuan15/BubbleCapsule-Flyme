package com.example.dynamicislandxposed

import android.content.Context
import kotlin.math.roundToInt

/**
 * 灵动岛的位置 / 尺寸配置。
 * 桌面调整界面写入，悬浮窗服务每次弹出时读取，因此调整后立即生效。
 */
object IslandPrefs {

    const val PREFS_NAME = "island_prefs"

    /** 垂直位置（dp，0 = 屏幕最顶部，可覆盖状态栏） */
    const val KEY_Y_DP = "island_y_dp"

    /** 水平偏移（dp，负数向左，正数向右） */
    const val KEY_X_DP = "island_x_dp"

    /** 胶囊宽度占比（%，60 ~ 100） */
    const val KEY_WIDTH_PERCENT = "island_width_percent"

    /** 胶囊动画总开关：默认开，关掉后所有子弹/淡入淡出/果冻立即到位 */
    const val KEY_ANIMATIONS_ENABLED = "capsule_animations_enabled"

    fun animationsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ANIMATIONS_ENABLED, true)

    const val KEY_PACKAGES = "allowed_packages"

    /** 横屏游戏守护总开关：横屏 + 前台是游戏时整套不显示 */
    const val KEY_HIDE_GAME = "hide_game_landscape"

    /** 游戏白名单（自定义）：包名，或以 `.` / `*` 结尾的前缀，用来兜住不写游戏标记的渠道包 */
    const val KEY_GAME_WHITELIST = "game_whitelist"

    /** 横屏看视频时整套不显示（全域全屏观剧，胶囊会压在画面上） */
    const val KEY_HIDE_VIDEO = "hide_video_landscape"

    /** 游戏排除表：系统识别成游戏、但用户手动划掉的包（勾选框取消勾选即写入） */
    const val KEY_GAME_EXCLUDE = "game_exclude"

    /** 内置白名单：宗师之上（灵犀）各渠道包共用 `com.lingxigames.zszs` 前缀 */
    val BUILTIN_GAME_WHITELIST = listOf("com.lingxigames.zszs")

    fun gameHideEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_GAME, true)

    fun videoHideEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_VIDEO, true)

    fun gameWhitelist(context: Context): List<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_GAME_WHITELIST, null)
            ?.filter { it.isNotBlank() }
            ?.sorted()
            ?: emptyList()

    fun gameExcluded(context: Context): List<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_GAME_EXCLUDE, null)
            ?.filter { it.isNotBlank() }
            ?.sorted()
            ?: emptyList()

    fun setGameExcluded(context: Context, list: Collection<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_GAME_EXCLUDE, list.filter { it.isNotBlank() }.toSet())
            .apply()
    }

    /**
     * 内置 + 自定义就是发给宿主的那一份；排除项前面加 `!` 拼在同一条广播里，
     * 省得为它们再开一个 extra（宿主要能区分「勾上」和「划掉」）。
     */
    fun gameWhitelistAll(context: Context): List<String> =
        (BUILTIN_GAME_WHITELIST + gameWhitelist(context)).distinct() +
            gameExcluded(context).map { "!$it" }

    fun setGameWhitelist(context: Context, list: Collection<String>) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putStringSet(KEY_GAME_WHITELIST, list.filter { it.isNotBlank() }.toSet())
            .apply()
    }

    /** 黑名单包名集合：完全不接管（不弹气泡、不进收纳） */
    const val KEY_BLOCKED = "blocked_packages"

    /** SystemUI 宿主状态：最近回执时间与实际窗口类型（0 = 未应答） */
    const val KEY_HOST_ACK_AT = "host_ack_at"

    /**
     * 玻璃快照模式。
     * - [CAPTURE_FULL] 整屏（默认）：dev-722 那条路，`takeScreenshot` 拿全屏，
     *   再把自己那几行窗镜像抹掉。坐标从屏幕原点算，简单不易错。
     * - [CAPTURE_WINDOW] 只截前景应用窗（dev-782 起）：图里天然没有我们，不用抹，
     *   但原点要跟着窗走，采样偏移是历史 bug 高发区。
     */
    const val KEY_CAPTURE_MODE = "glass_capture_mode"
    const val CAPTURE_FULL = 0
    const val CAPTURE_WINDOW = 1
    const val KEY_HOST_WINDOW_TYPE = "host_window_type"
    /** 宿主自报的活跃窗口数（0 = 它其实没在画） */
    const val KEY_HOST_WINDOWS = "host_windows"
    const val KEY_HOST_DIAG = "host_diag"
    const val KEY_STACK_PROBE = "stack_probe"
    const val KEY_STACK_PROBE_BEST = "stack_probe_best"
    /** 宿主进程建窗实测的窗口级模糊能力（跨进程只能靠广播落到这里） */
    const val KEY_HOST_BLUR_PROBE = "host_blur_probe"
    /** root 抓到的窗口列表（谁在画顶部那几颗胶囊，靠它定） */
    const val KEY_WINDOW_DUMP = "window_dump"

    /** 实况展开时段的窗口时间线（测试台「抓窗40秒」写，诊断页只读） */
    const val KEY_WINDOW_HIST = "window_hist"

    /** 宿主那朵花现在画着没有（由 SystemUI 回传，App 判断「有没有落点」用） */
    const val KEY_HOST_FLOWER = "host_flower_visible"

    /** 花朵直径（dp） */
    const val KEY_DOCK_DP = "dock_dp"

    /** 花朵停靠点：水平 / 垂直偏移（dp）。这两个是旧键（整 dp），新键见下面的 _HALF */
    const val KEY_DOCK_X_DP = "dock_x_dp"
    const val KEY_DOCK_Y_DP = "dock_y_dp"

    /**
     * 花朵偏移的新口径：**半 dp**（存 Int，值是 dp×2）。
     * 用户要求「胶囊盘位置按 0.5dp 一档」，整 dp 的旧键表达不了；
     * 旧键继续写（向下取整后的整 dp），给还没更新的注入侧读。
     */
    const val KEY_DOCK_X_HALF = "dock_x_half"
    const val KEY_DOCK_Y_HALF = "dock_y_half"

    /** 是否接管常驻通知 */
    const val KEY_HANDLE_ONGOING = "handle_ongoing"

    /** 是否把灵动岛画在 SystemUI 进程里（系统窗口类型，可压住状态栏） */
    const val KEY_MODULE_ENABLED = "module_enabled"

    fun moduleEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MODULE_ENABLED, true)

    const val KEY_SYSTEM_UI_HOST = "system_ui_host"

    /** 点消息跳应用时用魅族小窗（Flyme WindowManagerExt / freeform），默认开 */
    const val KEY_JUMP_SMALLWINDOW = "jump_smallwindow"

    fun jumpSmallWindow(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_JUMP_SMALLWINDOW, true)

    const val KEY_HIDE_CUTOUT = "hide_cutout"

    /** 花朵自动对齐摄像头挖孔：按挖孔矩形居中、按孔宽缩放、底板纯黑 */
    const val KEY_FLOWER_CUTOUT = "flower_in_cutout"

    /**
     * 注入不可用时胶囊盒的回落承载：
     * true  = App 花窗（窗口上下各 12dp 透明边，花心与注入侧同一落点）
     * false = 岛窗 +30dp 触条（花心整体低 15dp，下半朵露到状态栏带子下面）
     */
    const val KEY_FLOWER_FALLBACK_APP = "flower_fallback_app"

    fun flowerFallbackApp(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOWER_FALLBACK_APP, true)
    /** 点状态栏时间是否弹出黑色控制面板 */
    const val KEY_CONTROL_PANEL = "control_panel"

    /** 播放胶囊：开始播放时自动弹出 */
    const val KEY_MEDIA_AUTO_POP = "media_auto_pop"

    /** 旧键：播放胶囊回缩延时。现在大胶囊统一读 message_dwell_s，这个键只为兼容旧版本/宿主 */
    const val KEY_MEDIA_COLLAPSE_S = "media_collapse_s"
    /** 大胶囊停留时长（秒，1~20）：消息行、音乐行、收纳面板共用这**一个**值 */
    const val KEY_MESSAGE_DWELL_S = "message_dwell_s"
    const val DEFAULT_MESSAGE_DWELL_S = 5

    /** 播放胶囊：上滑回缩 / 左右滑关闭 */
    const val KEY_MEDIA_SWIPE = "media_swipe"

    /** 隐藏 Flyme 自己的通知堆叠（顶部那几颗彩色胶囊） */
    /** 电话 / 微信语音视频通话走独立通话胶囊（接听、挂断直接发原通知 Action） */
    const val KEY_CALL_ISLAND = "call_island"
    const val KEY_DOWNLOAD_ISLAND = "download_island"
    /** 识别到验证码时自动复制到剪贴板（取件码不复制）。默认开 */
    const val KEY_AUTO_COPY_CODE = "auto_copy_code"
    const val KEY_NAV_ISLAND = "nav_island"

    /** 状态栏有实况胶囊时，自绘胶囊整体下移多少 dp（按条数乘） */
    const val KEY_LIVE_AVOID_DP = "live_avoid_dp"

    /**
     * 导航实况在的时候始终把胶囊压在卡片下面，不依赖「卡片是否展开」的判定。
     *
     * dev-567 换了键名（原 `live_reserve_always`）：13:36 的诊断里出现
     * 「按条数 1×78dp = 214px」，只有这个开关存成 false 才会走到那条分支 ——
     * 是之前测「只在展开时让」时关掉的旧值。换键等于把这个口径重新落回默认开，
     * 用户之后在设置里关掉仍然有效。
     */
    const val KEY_LIVE_RESERVE_ALWAYS = "live_reserve_always_v567"

    fun liveReserveAlways(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LIVE_RESERVE_ALWAYS, true)

    /** 胶囊里点掉/划走一条消息时，顺手把通知栏那条原通知也撤掉（默认关） */
    const val KEY_CLEAR_NOTIF = "clear_notif_on_dismiss"

    /** 撤回胶囊开关：清空/划掉后弹 3 秒「点这里撤回」，关掉则删除即最终（默认开） */
    const val KEY_UNDO_CAPSULE = "undo_capsule"

    /** 诊断默认精简：只留能定位问题的那十几行，完整版在诊断页切回来（默认开） */
    const val KEY_DIAG_BRIEF = "diag_brief"

    fun diagBrief(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DIAG_BRIEF, true)

    /**
     * 大胶囊 UI 注入：真行（通话/音乐/下载/消息）交给 SystemUI 宿主在状态栏一层画，
     * App 只留一扇不可见、不吃触摸的「量位窗」维护状态与几何。默认关，要先在测试台验收。
     */
    const val KEY_HOST_BIG_INJECT = "host_big_inject"

    /**
     * 承载模式（用户定，2026-12-09）：
     * - AUTO：UI 注入 → 公开 API → App 自绘，逐级回落；
     * - UI / API / APP：强制这一级，不回落。
     * 「接管状态栏」是 UI 这一级的开关；关掉就只有 API → App 两条。
     */
    const val KEY_CARRIER_MODE = "carrier_mode"
    const val CARRIER_AUTO = 0
    const val CARRIER_UI = 1
    const val CARRIER_API = 2
    const val CARRIER_APP = 3

    const val DEFAULT_PACKAGE = "com.tencent.mm"

    const val DEFAULT_Y_DP = 8
    const val DEFAULT_X_DP = 0
    const val DEFAULT_WIDTH_PERCENT = 92

    /** 实况让位：单条实况默认让 78dp（实测导航实况卡约 62dp 高，再留缝，用户按真机定到 78） */
    const val DEFAULT_LIVE_AVOID_DP = 78

    const val DEFAULT_DOCK_DP = 26
    const val DEFAULT_DOCK_X_DP = 0
    const val DEFAULT_DOCK_Y_DP = 0

    /** dev-1302 §19.457：胶囊盒（常驻花窗）样式不透明度 50%-100%，默认 100 */
    const val KEY_FLOWER_ALPHA_PCT = "flower_alpha_pct"
    /** dev-1302 §19.457：胶囊盒轻量防烧屏微位移/锁屏夜间降亮，默认开 */
    const val KEY_FLOWER_BURN_IN = "flower_burn_in_enabled"

    fun flowerAlphaPercent(context: Context): Int = runCatching {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_FLOWER_ALPHA_PCT, 100).coerceIn(50, 100)
    }.getOrDefault(100)

    fun flowerBurnInEnabled(context: Context): Boolean = runCatching {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOWER_BURN_IN, true)
    }.getOrDefault(true)

    data class Snapshot(
        val yDp: Int,
        val xDp: Int,
        val widthPercent: Int,
        val dockDp: Int = DEFAULT_DOCK_DP,
        /** 花朵水平偏移，单位 dp，0.5 为一档 */
        val dockXDp: Float = DEFAULT_DOCK_X_DP.toFloat(),
        /** 花朵垂直偏移，单位 dp，0.5 为一档 */
        val dockYDp: Float = DEFAULT_DOCK_Y_DP.toFloat(),
        /** dev-1302：胶囊盒不透明度（50%-100%，默认 100%） */
        val flowerAlphaPercent: Int = 100,
        /** dev-1302：胶囊盒防烧屏（默认开） */
        val flowerBurnIn: Boolean = true,
        val mediaAutoPop: Boolean = true,
        /**
         * 大胶囊停留时长：**和 messageDwellMs 同一个值**。
         * 以前音乐行单独 3 秒、消息行 5 秒、小面板 5 秒，同一次弹出现场三个节奏，
         * 用户看到的是「音乐先飞走、消息还在」。现在只保留一个数。
         */
        val mediaCollapseMs: Long = DEFAULT_MESSAGE_DWELL_S * 1000L,
        /** 消息（大胶囊里的消息行 / 收纳面板）停留时长，和音乐回缩分开 */
        val messageDwellMs: Long = DEFAULT_MESSAGE_DWELL_S * 1000L,
        val mediaSwipe: Boolean = true,
        val flowerInCutout: Boolean = false,
        val animationsEnabled: Boolean = true,
        val clearNotifOnDismiss: Boolean = true,
        val undoCapsule: Boolean = true,
        /** 承载模式：0 自动 / 1 UI / 2 API / 3 APP，见 [CARRIER_AUTO] */
        val carrierMode: Int = CARRIER_AUTO,
        /**
         * 大胶囊是不是交给宿主画。不再是独立开关，由「接管状态栏 + 承载模式」推出来：
         * 接管开着、且模式是自动或 UI 才为真；API / APP 强制模式下永远为假。
         */
        val hostBigInject: Boolean = false
    )

    /**
     * SystemUI 宿主是不是已经在画灵动岛：注入状态栏（9999）或自己开系统窗口（20xx），
     * 回执十分钟内有效。宿主在画的时候，App 进程就不要再画一份，避免双花、双胶囊。
     */
    /**
     * 音乐固定自绘，实况通道只给高德导航用。
     * 保留这个函数只为兼容旧调用点，永远返回 false（以前开着会让状态栏多一条空白实况卡）。
     */
    /**
     * 宿主注入的默认开关：Flyme 12 已验证（P1 收尾，2026-12-09），默认交给宿主画；
     * 其他 ROM 先不默认开，等灰度。宿主没起来时由 HostBigMirror 的失败标记回落 API。
     */
    fun defaultHostInject(): Boolean = runCatching {
        android.os.Build.MANUFACTURER.equals("Meizu", true) ||
            android.os.Build.BRAND.equals("meizu", true) ||
            android.os.Build.DISPLAY.contains("Flyme", true)
    }.getOrDefault(false)

    fun liveMedia(context: Context): Boolean = false

    fun liveAvoidDp(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_LIVE_AVOID_DP, DEFAULT_LIVE_AVOID_DP)

    /**
     * 宿主是否真的在画：窗口类型 >2000（系统窗口）、回执 10 分钟内、且自报活窗数 > 0。
     * 只看「接管状态栏」开关不算数——开了开关但注入失败时，屏幕上一朵花都不会有。
     *
     * dev-959（§19.111）：先过 §18.10 的统一口径「UI 注入这一级在不在」——
     * 接管状态栏 && (模式=自动 || 强制UI)。关掉「接管状态栏」/ 切到强制 API、强制 App 后，
     * 宿主已经 destroy 停心跳，但 App 手里的旧回执最长 10 分钟内仍新鲜；只认回执的话
     * 花的让位判断会把本地花窗拆掉、又因为开关关了不通知宿主 → 胶囊盒（含音乐岛）两头落空。
     */
    fun hostInjected(context: Context): Boolean {
        if (!uiCarrierAllowed(context)) return false
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val type = sp.getInt(KEY_HOST_WINDOW_TYPE, 0)
        if (type <= 2000 && type != 9999) return false
        val ackAt = sp.getLong(KEY_HOST_ACK_AT, 0L)
        if (System.currentTimeMillis() - ackAt > 10 * 60 * 1000L) return false
        // 9999 = 直接注入状态栏视图树，本来就没有「自己的窗口」，不能用活窗数把它判死；
        // 这条判死的后果很严重：App 会以为宿主没在画，自己去画 2038 的花 —— 那朵花在状态栏下面，点不动。
        if (type == 9999) return true
        return sp.getInt(KEY_HOST_WINDOWS, 0) > 0
    }

    /**
     * dev-959：清掉 App 手里的宿主旧回执。关「接管状态栏」/ 切换承载模式时调用，
     * 不让 10 分钟有效期内的旧回执继续冒充「宿主还在画」。
     */
    fun clearHostReceipt(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_HOST_WINDOW_TYPE, 0)
            .putLong(KEY_HOST_ACK_AT, 0L)
            .putInt(KEY_HOST_WINDOWS, 0)
            .apply()
    }

    fun hostFlowerVisible(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HOST_FLOWER, false) &&
            hostInjected(context)

    fun setHostFlowerVisible(context: Context, visible: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_HOST_FLOWER, visible)
            .apply()
    }

    /** 读半 dp 键（没有就退回旧整 dp 键）：返回 dp 浮点值 */
    private fun readHalfDp(
        sp: android.content.SharedPreferences,
        halfKey: String,
        legacyKey: String,
        default: Int
    ): Float {
        if (sp.contains(halfKey)) return sp.getInt(halfKey, default * 2) / 2f
        return sp.getInt(legacyKey, default).toFloat()
    }

    fun load(context: Context): Snapshot {
        // dev-948：system_server 里的宿主组件可能拿到 packageName=android 的 Context。
        // 它没有自己的 data 目录，直接 getSharedPreferences 会抛
        // "No data directory found for package android" 并杀死 system_server。
        // 这类上下文（或任何读配置异常）一律退回默认快照，绝不向外抛。
        if (context.packageName == "android") return defaultSnapshot()
        return runCatching { loadUnsafe(context) }.getOrElse { defaultSnapshot() }
    }

    private fun defaultSnapshot(): Snapshot =
        Snapshot(DEFAULT_Y_DP, DEFAULT_X_DP, DEFAULT_WIDTH_PERCENT)

    private fun loadUnsafe(context: Context): Snapshot {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val mode = sp.getInt(KEY_CARRIER_MODE, CARRIER_AUTO)
        val hostOn = (mode == CARRIER_AUTO || mode == CARRIER_UI) && systemUiHost(context)
        return Snapshot(
            carrierMode = mode,
            yDp = sp.getInt(KEY_Y_DP, DEFAULT_Y_DP).coerceIn(-60, 400),
            xDp = sp.getInt(KEY_X_DP, DEFAULT_X_DP).coerceIn(-300, 300),
            widthPercent = sp.getInt(KEY_WIDTH_PERCENT, DEFAULT_WIDTH_PERCENT).coerceIn(60, 100),
            dockDp = sp.getInt(KEY_DOCK_DP, DEFAULT_DOCK_DP).coerceIn(14, 72),
            dockXDp = readHalfDp(sp, KEY_DOCK_X_HALF, KEY_DOCK_X_DP, DEFAULT_DOCK_X_DP)
                .coerceIn(-300f, 300f),
            // 允许负值：花朵可以往状态栏上面 / 挖孔里挪
            // 花在注入侧只能待在状态栏带子里（±15dp）；不接管状态栏时是 App 自绘窗，向下放宽到 +60dp。
            // 这里按宽的那个口子存，收窄交给注入侧（FlowerSlot.box(injected = true)）当场做。
            dockYDp = readHalfDp(sp, KEY_DOCK_Y_HALF, KEY_DOCK_Y_DP, DEFAULT_DOCK_Y_DP)
                .coerceIn(
                    -FlowerSlot.OFFSET_Y_DP.toFloat(),
                    FlowerSlot.OFFSET_Y_DOWN_DP.toFloat()
                ),
            flowerAlphaPercent = sp.getInt(KEY_FLOWER_ALPHA_PCT, 100).coerceIn(50, 100),
            flowerBurnIn = sp.getBoolean(KEY_FLOWER_BURN_IN, true),
            mediaAutoPop = sp.getBoolean(KEY_MEDIA_AUTO_POP, true),
            // 一个值管到底：消息行 / 音乐行 / 收纳面板都读它；旧的 media_collapse_s 只留作兼容
            mediaCollapseMs = sp.getInt(KEY_MESSAGE_DWELL_S, DEFAULT_MESSAGE_DWELL_S)
                .coerceIn(1, 20) * 1000L,
            messageDwellMs = sp.getInt(KEY_MESSAGE_DWELL_S, DEFAULT_MESSAGE_DWELL_S)
                .coerceIn(1, 20) * 1000L,
            mediaSwipe = sp.getBoolean(KEY_MEDIA_SWIPE, true),
            flowerInCutout = sp.getBoolean(KEY_FLOWER_CUTOUT, false),
            animationsEnabled = sp.getBoolean(KEY_ANIMATIONS_ENABLED, true),
            clearNotifOnDismiss = sp.getBoolean(KEY_CLEAR_NOTIF, true),
            undoCapsule = sp.getBoolean(KEY_UNDO_CAPSULE, true),
            hostBigInject = hostOn
        )
    }

    fun save(context: Context, snapshot: Snapshot) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_Y_DP, snapshot.yDp.coerceIn(0, 400))
            .putInt(KEY_X_DP, snapshot.xDp.coerceIn(-300, 300))
            .putInt(KEY_WIDTH_PERCENT, snapshot.widthPercent.coerceIn(60, 100))
            .putInt(KEY_DOCK_DP, snapshot.dockDp.coerceIn(14, 72))
            .putInt(KEY_FLOWER_ALPHA_PCT, snapshot.flowerAlphaPercent.coerceIn(50, 100))
            .putBoolean(KEY_FLOWER_BURN_IN, snapshot.flowerBurnIn)
            // 新键半 dp：0.5dp 精度从这里来；旧键同时写整 dp，兼容还没更新的注入侧
            .putInt(KEY_DOCK_X_HALF, (snapshot.dockXDp.coerceIn(-300f, 300f) * 2).roundToInt())
            .putInt(
                KEY_DOCK_Y_HALF,
                (snapshot.dockYDp.coerceIn(
                    -FlowerSlot.OFFSET_Y_DP.toFloat(),
                    FlowerSlot.OFFSET_Y_DOWN_DP.toFloat()
                ) * 2).roundToInt()
            )
            .putInt(KEY_DOCK_X_DP, snapshot.dockXDp.coerceIn(-300f, 300f).roundToInt())
            .putInt(
                KEY_DOCK_Y_DP,
                snapshot.dockYDp.coerceIn(
                    -FlowerSlot.OFFSET_Y_DP.toFloat(),
                    FlowerSlot.OFFSET_Y_DOWN_DP.toFloat()
                ).roundToInt()
            )
            .apply()
    }

    /** 预览时显示真实应用图标：取白名单里的第一个包，缺省用微信 */
    fun samplePackage(context: Context): String {
        val sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return sp.getStringSet(KEY_PACKAGES, null)
            ?.firstOrNull { it.isNotBlank() }
            ?: "com.tencent.mm"
    }

    fun allowedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_PACKAGES, setOf(DEFAULT_PACKAGE))
            ?.toSet()
            ?: setOf(DEFAULT_PACKAGE)

    fun callIslandEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CALL_ISLAND, true)

    fun autoCopyCode(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_COPY_CODE, true)

    fun downloadIslandEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DOWNLOAD_ISLAND, true)

    /**
     * 导航胶囊走的是 Flyme 实况通知私有协议，鸿蒙上没有对应实现，
     * 一律返回 false（开关在设置页也会被禁用），避免假开启。
     */
    fun navIslandEnabled(context: Context): Boolean {
        if (RomCompat.isHarmonyOS) return false
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_NAV_ISLAND, true)
    }

    /**
     * 是否接管常驻通知（前台服务 / ongoing / no-clear），默认关。
     *
     * 以前固定为开（当时关掉会把音乐/下载/通话一起丢掉），结果是 VPN、代理、手表连接、
     * 电池守护这类常驻通知全进了大胶囊，一行永远挂着、点掉又回来。
     * 现在音乐/下载/通话/带进度的通知都在判定链前面单独接走，不受这个开关影响，
     * 所以可以按 flymebobo 的口径默认丢弃：常驻 + 无进度 + 非音乐/下载 → 不接管。
     */
    fun handleOngoing(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HANDLE_ONGOING, false)

    /** 黑名单：这些应用的通知一律不接管 */
    fun blockedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_BLOCKED, emptySet())
            ?.toSet()
            ?: emptySet()

    /** 接管状态栏依赖 Xposed 注入 SystemUI，鸿蒙上无 LSPosed 可用，一律 false */
    /**
     * 大 / 小胶囊统一承载：走 App 进程公开 API。
     *
     * 大胶囊是 `MediaIslandView` 主窗 + `CapsuleRowWindow` 拆分行窗，
     * 小胶囊是 `AppRowPanel` 一行一窗；都靠 Window#setBackgroundBlurRadius 出磨砂。
     * 关掉后小胶囊回注入面板，大胶囊消息路径回旧岛窗。
     */
    const val KEY_ROW_API = "row_panel_api"

    /**
     * 1.04.01 起取消「公开 API」开关：大/小胶囊固定走 App 公开 API。
     * 回落顺序由 IslandOverlayService 统一管：UI 注入 → API → 旧岛窗。
     * 老配置里的 KEY_ROW_API 保留只为兼容，不再读取。
     */
    fun capsulesUseApi(context: Context): Boolean = true

    fun systemUiHost(context: Context): Boolean {
        if (RomCompat.isHarmonyOS) return false
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SYSTEM_UI_HOST, true)
    }

    /** 玻璃快照模式，见 [KEY_CAPTURE_MODE]；默认整屏 */
    fun captureMode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_CAPTURE_MODE, CAPTURE_FULL)

    fun setCaptureMode(context: Context, mode: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_CAPTURE_MODE, mode.coerceIn(CAPTURE_FULL, CAPTURE_WINDOW))
            .apply()
    }

    /** 承载模式：0 自动 / 1 强制 UI / 2 强制 API / 3 强制 App 自绘 */
    fun carrierMode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_CARRIER_MODE, CARRIER_AUTO)

    /** UI 这一级能不能用：接管状态栏开着，且模式不是 API / APP */
    fun uiCarrierAllowed(context: Context): Boolean =
        (carrierMode(context) == CARRIER_AUTO || carrierMode(context) == CARRIER_UI) &&
            systemUiHost(context)

    fun controlPanelEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_CONTROL_PANEL, true)

    fun flowerInCutout(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOWER_CUTOUT, false)

    fun hideCutout(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_HIDE_CUTOUT, true)

    fun reset(context: Context) {
        save(
            context,
            Snapshot(DEFAULT_Y_DP, DEFAULT_X_DP, DEFAULT_WIDTH_PERCENT,
                DEFAULT_DOCK_DP, DEFAULT_DOCK_X_DP.toFloat(), DEFAULT_DOCK_Y_DP.toFloat())
        )
    }
}
