package com.example.dynamicislandxposed

import kotlin.math.roundToInt

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle

/**
 * App 进程 ↔ SystemUI 进程之间的协议。
 * 灵动岛画在 SystemUI 里（只有系统窗口类型才能压住状态栏），
 * App 只负责改配置、发预览/隐藏指令。
 */
object IslandBridge {

    const val ACTION_UPDATE_PACKAGES = "com.example.dynamicislandxposed.UPDATE_PACKAGES"
    const val ACTION_CONFIG = "com.example.dynamicislandxposed.CONFIG"

    /** SystemUI → App：我没收到过配置，请把当前位置/尺寸推给我 */
    const val ACTION_REQUEST_CONFIG = "com.example.dynamicislandxposed.REQUEST_CONFIG"
    const val ACTION_CLEAR_INBOX = "com.example.dynamicislandxposed.CLEAR_INBOX"
    /** 模块自身包名：改 applicationId 后这里必须跟着变，否则跨进程广播全被拒 */
    val MODULE_PACKAGE: String = BuildConfig.APPLICATION_ID
    const val ACTION_PREVIEW = "com.example.dynamicislandxposed.PREVIEW"
    const val ACTION_HIDE = "com.example.dynamicislandxposed.HIDE_ISLAND"

    /** 只收宿主大胶囊，保留宿主小面板（统一大面板接管单条时用）。 */
    const val ACTION_HIDE_CAPSULE = "com.example.dynamicislandxposed.HIDE_HOST_CAPSULE"
    /** SystemUI → App：宿主大胶囊/状态栏注入胶囊已经收起，App 的小承载要按同一条生命周期收掉。 */
    const val ACTION_HOST_BIG_CLOSED = "com.example.dynamicislandxposed.HOST_BIG_CLOSED"
    /** 只收位置页预览，不碰真实消息；位置页退出/回到设置页时发 */
    const val ACTION_HIDE_PREVIEW = "com.example.dynamicislandxposed.HIDE_PREVIEW"

    /** App → SystemUI：请求在 SystemUI 进程里用系统窗口类型渲染（可压住状态栏） */
    const val ACTION_SHOW_TO_HOST = "com.example.dynamicislandxposed.SHOW_TO_HOST"

    /** SystemUI → App：宿主收到了渲染请求（用于判断是否要退回本地渲染） */
    const val ACTION_HOST_ACK = "com.example.dynamicislandxposed.HOST_ACK"
    /** SystemUI → App：这条消息宿主真的画出来了（带 seq；失败/没接不发） */
    const val ACTION_HOST_SHOW_ACK = "com.example.dynamicislandxposed.HOST_SHOW_ACK"
    const val EXTRA_HOST_SHOW_SEQ = "extra_host_show_seq"
    const val EXTRA_HOST_DRAW_PATH = "extra_host_draw_path"
    const val EXTRA_HOST_DRAW_TYPE = "extra_host_draw_type"

    /** App → SystemUI：开关「接管状态栏」与挖孔黑边 */
    const val ACTION_HOST_MODE = "com.example.dynamicislandxposed.HOST_MODE"

    /** App → SystemUI：探测宿主是否存在 */
    const val ACTION_PING = "com.example.dynamicislandxposed.PING_HOST"

    /** SystemUI → App：宿主应答，带回实际窗口类型 */
    const val ACTION_PONG = "com.example.dynamicislandxposed.PONG_HOST"

    /** App → SystemUI：音乐岛展开/收起，宿主消息胶囊要跟着让位 */
    /** 让宿主重建频谱采集（授权改完要重新绑一次才吃到新权限） */
    const val ACTION_SPECTRUM_RESTART = "com.example.dynamicislandxposed.SPECTRUM_RESTART"
    const val ACTION_MEDIA_LAYOUT = "com.example.dynamicislandxposed.MEDIA_LAYOUT"

    /** 宿主判定「横屏游戏，隐藏整套胶囊」时通知 App 进程一起收 */
    const val ACTION_GAME_SUPPRESS = "com.example.dynamicislandxposed.GAME_SUPPRESS"
    const val EXTRA_GAME_SUPPRESS = "on"
    /** 这次隐藏是不是横屏视频（true 时新消息胶囊照弹，但整窗降到 30% 透明度） */
    const val EXTRA_GAME_SUPPRESS_VIDEO = "suppress_video"
    /** dev-1032：App → 宿主，root/Shizuku 下拉临时唤出胶囊盒（只显示花，不放行自动消息） */
    const val ACTION_GUARD_PEEK = "com.example.dynamicislandxposed.GUARD_PEEK"
    const val EXTRA_GUARD_PEEK_MS = "guard_peek_ms"
    const val EXTRA_MEDIA_EXPANDED = "extra_media_expanded"

    /** App ↔ SystemUI：跨进程承载状态（谁在屏、矩形多少）。只同步事实，不做路由。 */
    const val ACTION_CARRIER_STATE = "com.example.dynamicislandxposed.CARRIER_STATE"
    const val EXTRA_CARRIER_PROCESS = "extra_carrier_process"
    const val EXTRA_CARRIER_ROLE = "extra_carrier_role"
    const val EXTRA_CARRIER_KIND = "extra_carrier_kind"
    const val EXTRA_CARRIER_OWNER = "extra_carrier_owner"
    const val EXTRA_CARRIER_TAG = "extra_carrier_tag"
    const val EXTRA_CARRIER_X = "extra_carrier_x"
    const val EXTRA_CARRIER_Y = "extra_carrier_y"
    const val EXTRA_CARRIER_W = "extra_carrier_w"
    const val EXTRA_CARRIER_H = "extra_carrier_h"
    const val EXTRA_CARRIER_VISIBLE = "extra_carrier_visible"
    const val EXTRA_CARRIER_AT = "extra_carrier_at"

    /** SystemUI → App：通知堆叠探测结果（单独一条，不挤在宿主自检里） */
    const val ACTION_STACK_PROBE = "com.example.dynamicislandxposed.STACK_PROBE"

    /** SystemUI → App：宿主进程里建窗实测的模糊能力（setBlurRegions / radius 是否调得通） */
    const val ACTION_HOST_BLUR_PROBE = "com.example.dynamicislandxposed.HOST_BLUR_PROBE"
    const val EXTRA_HOST_BLUR_PROBE = "extra_host_blur_probe"

    /** SystemUI → App：栈探测文本 */
    const val EXTRA_STACK_PROBE = "extra_stack_probe"
    const val EXTRA_FORCE_CAPTURE = "extra_force_capture"

    /** App → 钩子进程（system_server/SystemUI）：把通话音频路由切到听筒/免提。
     *  只有系统上下文里调 AudioSystem.setForceUse 才真正覆盖正在进行的电话。 */
    const val ACTION_CALL_SPEAKER = "com.example.dynamicislandxposed.CALL_SPEAKER"
    const val EXTRA_SPEAKER_ON = "extra_speaker_on"

    /** 这条探测文本是不是「命中最多」的那一次快照 */
    const val EXTRA_STACK_PROBE_BEST = "extra_stack_probe_best"

    /** App → 服务：消息已由系统原生胶囊显示，只需要把收纳花朵和角标亮出来 */
    const val ACTION_SHOW_FLOWER = "com.example.dynamicislandxposed.SHOW_FLOWER"

    /** App → SystemUI：用它的小窗权限拉起应用（Flyme 小窗只有 SystemUI 进程调得动） */
    const val ACTION_MINI_JUMP = "com.example.dynamicislandxposed.MINI_JUMP"

    /** SystemUI → App：小窗跳转已经发出去（没收到就当宿主不在，App 自己兜底跳） */
    const val ACTION_MINI_JUMP_ACK = "com.example.dynamicislandxposed.MINI_JUMP_ACK"

    /** SystemUI → App：点状态栏时间要打开控制面板 */
    const val ACTION_OPEN_PANEL = "com.example.dynamicislandxposed.OPEN_PANEL"
    /** 请 App 进程弹出「收纳面板」：面板只由 App 进程画，SystemUI 宿主只负责转发点击 */
    const val ACTION_OPEN_INBOX = "com.example.dynamicislandxposed.OPEN_INBOX"

    /** 宿主面板：App 推数据 → 宿主画；宿主回事件 → App 执行。数据不跨进程共享，只传行快照 */
    const val ACTION_PANEL_SHOW = "com.example.dynamicislandxposed.PANEL_SHOW"
    const val ACTION_PANEL_HIDE = "com.example.dynamicislandxposed.PANEL_HIDE"
    const val ACTION_PANEL_EVENT = "com.example.dynamicislandxposed.PANEL_EVENT"
    const val ACTION_PANEL_ACK = "com.example.dynamicislandxposed.PANEL_ACK"
    /** 面板几何修正：拆窗/让位后大胶囊高度变了，宿主面板要跟着下移，不能压在消息胶囊上 */
    const val ACTION_PANEL_GEOM = "com.example.dynamicislandxposed.PANEL_GEOM"
    const val EXTRA_PANEL_LAYER = "extra_panel_layer"
    const val EXTRA_PANEL_PKG = "extra_panel_pkg"
    const val EXTRA_PANEL_USER = "extra_panel_user"
    const val EXTRA_PANEL_ROWS = "extra_panel_rows"
    const val EXTRA_PANEL_EVENT = "extra_panel_event"
    const val EXTRA_PANEL_KEY = "extra_panel_key"
    const val EXTRA_PANEL_SHOWN = "extra_panel_shown"
    /** 小面板链路打点：指令发出时刻 / 宿主排队 / 建面板耗时（uptimeMillis 两边同一时钟） */
    const val EXTRA_PANEL_SENT_AT = "extra_panel_sent_at"
    const val EXTRA_PANEL_QUEUE_MS = "extra_panel_queue_ms"
    const val EXTRA_PANEL_BUILD_MS = "extra_panel_build_ms"
    /** 宿主发出面板事件的时刻：量「宿主点一下 → App 收到」这一段（换层慢就慢在这条） */
    const val EXTRA_PANEL_EVENT_SENT_AT = "extra_panel_event_sent_at"
    /** 直连失败的原因（兜底广播时带回来给人看） */
    const val EXTRA_PANEL_DIRECT_ERR = "extra_panel_direct_err"
    /** 宿主面板几何：宿主读不到 App 的 prefs，位置/宽度必须由 App 算好带过来 */
    const val EXTRA_PANEL_Y = "extra_panel_y"
    const val EXTRA_PANEL_W = "extra_panel_w"
    /** 小面板第一条该比"现在"晚多少毫秒：宿主进程读不到 App 的 EntryQueue，只能随门板一起带过去 */
    const val EXTRA_PANEL_LEAD = "extra_panel_lead"

    /** App → 宿主：快照落盘路径（宿主拍不到 su 时用它画折射玻璃） */
    const val ACTION_GLASS_SHARE = "com.example.dynamicislandxposed.GLASS_SHARE"

    /** App → 宿主：实时帧通道开/关（MediaProjection 那边起来或停了） */
    const val ACTION_GLASS_LIVE = "com.example.dynamicislandxposed.GLASS_LIVE"
    const val EXTRA_GLASS_SHARE_PATH = "extra_glass_share_path"
    /** dev-1117 §19.270：跨进程壁纸帧改传只读 fd，避免大 JPEG 占满 Binder 事务缓冲 */
    const val EXTRA_GLASS_SHARE_FD = "extra_glass_share_fd"
    const val EXTRA_GLASS_SHARE_SCALE = "extra_glass_share_scale"

    const val EXTRA_GLASS_LIVE_ON = "extra_glass_live_on"

    /** 宿主大胶囊：App 推完整快照，宿主画单窗四行；点击/按钮/手势回事件 */
    const val ACTION_HOST_BIG_SNAPSHOT = "com.example.dynamicislandxposed.HOST_BIG_SNAPSHOT"
    /** dev-1090：宿主（SystemUI）手里缺壁纸玻璃帧时向 App 索要当前帧 */
    const val ACTION_GLASS_REQUEST = "com.example.dynamicislandxposed.GLASS_REQUEST"
    /** dev-1115 §19.268：SystemUI 宿主 → App：当前是否锁屏（决定读锁屏壁纸还是桌面壁纸） */
    const val ACTION_LOCK_STATE = "com.example.dynamicislandxposed.LOCK_STATE"
    const val EXTRA_LOCKED = "extra_locked"
    const val ACTION_HOST_BIG_ACK = "com.example.dynamicislandxposed.HOST_BIG_ACK"
    const val ACTION_HOST_BIG_EVENT = "com.example.dynamicislandxposed.HOST_BIG_EVENT"
    /** 宿主画大胶囊、App 画小面板：下划要带动面板，跨进程把位移送过去（DockBus 是进程内静态） */
    const val ACTION_PANEL_GROUP_DRAG = "com.example.dynamicislandxposed.PANEL_GROUP_DRAG"
    const val ACTION_PANEL_GROUP_RELEASE = "com.example.dynamicislandxposed.PANEL_GROUP_RELEASE"
    const val EXTRA_PANEL_GROUP_OFFSET = "panel_group_offset"
    const val EXTRA_HOST_BIG_REVISION = "extra_host_big_revision"
    const val EXTRA_HOST_BIG_VISIBLE = "extra_host_big_visible"
    const val EXTRA_HOST_BIG_Y = "extra_host_big_y"
    const val EXTRA_HOST_BIG_WIDTH = "extra_host_big_width"
    const val EXTRA_HOST_BIG_ROWS = "extra_host_big_rows"
    const val EXTRA_HOST_BIG_BADGE = "extra_host_big_badge"
    const val EXTRA_HOST_BIG_MEDIA_DOCKED = "extra_host_big_media_docked"
    const val EXTRA_HOST_BIG_MEDIA_LIVE = "extra_host_big_media_live"
    const val EXTRA_HOST_BIG_DEADLINE = "extra_host_big_deadline"
    /** 这次收起是手势触发的：宿主按「原地淡出」退场，不做右出 */
    const val EXTRA_HOST_BIG_EXIT_FADE = "extra_host_big_exit_fade"
    const val EXTRA_HOST_BIG_DIM = "extra_host_big_dim"
    const val EXTRA_HOST_BIG_ENTER_AT = "extra_host_big_enter_at"
    const val EXTRA_HOST_BIG_SENT_AT = "extra_host_big_sent_at"
    const val EXTRA_HOST_BIG_SHOWN = "extra_host_big_shown"
    const val EXTRA_HOST_BIG_ROW_COUNT = "extra_host_big_row_count"
    const val EXTRA_HOST_BIG_X = "extra_host_big_x"
    const val EXTRA_HOST_BIG_RECT_Y = "extra_host_big_rect_y"
    const val EXTRA_HOST_BIG_W = "extra_host_big_w"
    const val EXTRA_HOST_BIG_H = "extra_host_big_h"
    const val EXTRA_HOST_BIG_DRAW_PATH = "extra_host_big_draw_path"
    const val EXTRA_HOST_BIG_REASON = "extra_host_big_reason"
    const val EXTRA_HOST_BIG_ROW = "extra_host_big_row"
    const val EXTRA_HOST_BIG_EVENT = "extra_host_big_event"
    const val EXTRA_HOST_BIG_BLUR = "extra_host_big_blur"

    /** 磨砂配置随 CONFIG 一起下发（宿主进程读不到 App 的 SharedPreferences） */
    const val EXTRA_GLASS_ON = "extra_glass_on"
    const val EXTRA_GLASS_RADIUS = "extra_glass_radius"
    const val EXTRA_GLASS_BRIGHTNESS = "extra_glass_brightness"
    const val EXTRA_GLASS_ROWS = "extra_glass_rows"
    const val EXTRA_GLASS_TINT = "extra_glass_tint"
    const val EXTRA_GLASS_TINT_ORIGINAL = "extra_glass_tint_original"
    const val EXTRA_GLASS_TINT_CUSTOM = "extra_glass_tint_custom"
    const val EXTRA_GLASS_DENSITY = "extra_glass_density"
    const val EXTRA_GLASS_STYLE = "extra_glass_style"

    /** 透镜边缘（物理折射）：宿主读不到 App prefs，随 CONFIG 带 */
    const val EXTRA_GLASS_LENS = "extra_glass_lens"

    /** dev-1072 §19.235：通知中心玻璃皮肤（实验）；宿主读不到 App prefs，随 CONFIG 带 */
    const val EXTRA_SHADE_GLASS = "extra_shade_glass"
    /** dev-1077 §19.243：玻璃质感（0=透明 1=磨砂 2=纹理） */
    const val EXTRA_GLASS_MATERIAL = "extra_glass_material"
    const val EXTRA_GLASS_CAPSULE_SQUARE = "extra_glass_capsule_square"
    const val EXTRA_FLOWER_ALPHA_PCT = "extra_flower_alpha_pct"
    const val EXTRA_FLOWER_BURN_IN = "extra_flower_burn_in"
    const val EXTRA_FLOWER_ADJUST = "extra_flower_adjust"

    /** 经典玻璃（正式版：条带柱面重映射 + 假高光），和 AGSL 折射并存，用开关切 */
    const val EXTRA_GLASS_CLASSIC = "extra_glass_classic"

    /** 折射手感：厚度/折射率/弯折带/边缘提亮，打包成 "54,155,20,44" */
    const val EXTRA_GLASS_GPU = "extra_glass_gpu"
    const val EXTRA_GLASS_SNAPSHOT = "extra_glass_snapshot"

    /** dev-1036 §19.194：Qyin 液态光感（宿主进程读不到 App prefs，随 CONFIG 一起下发） */
    const val EXTRA_GLASS_QYIN = "extra_glass_qyin"
    const val EXTRA_GLASS_QYIN_CLARITY = "extra_glass_qyin_clarity"
    const val EXTRA_GLASS_QYIN_GLINT = "extra_glass_qyin_glint"
    const val EXTRA_GLASS_QYIN_SHINE = "extra_glass_qyin_shine"

    /** App → SystemUI：通知被撤回，删掉对应收纳条目 */
    const val ACTION_REMOVE_MESSAGE = "com.example.dynamicislandxposed.REMOVE_MESSAGE"
    const val EXTRA_WINDOW_TYPE = "extra_window_type"
    const val EXTRA_HOST_READY = "extra_host_ready"
    const val EXTRA_HOST_DIAG = "extra_host_diag"

    /** App → SystemUI：请宿主把花朵亮出来（badge<0 表示收掉），音乐收花时没有消息也要有落点 */
    const val ACTION_HOST_FLOWER = "com.example.dynamicislandxposed.HOST_FLOWER"
    const val EXTRA_BADGE = "extra_badge"
    const val EXTRA_EXTRA_ROWS = "extra_extra_rows"
    /** SystemUI → App：宿主那朵花现在到底有没有画出来（App 靠它判断「有没有落点」） */
    const val ACTION_HOST_FLOWER_STATE = "com.example.dynamicislandxposed.HOST_FLOWER_STATE"
    const val EXTRA_FLOWER_DIAG = "flower_diag"
    const val EXTRA_HOST_FLOWER = "extra_host_flower"
    /** 小窗回执里带上成功与否和失败原因，App 侧据此决定兜底 */
    const val EXTRA_STARTED = "extra_started"
    const val EXTRA_REASON = "extra_reason"

    const val EXTRA_PACKAGE_LIST = "extra_package_list"
    const val EXTRA_BLOCKED_LIST = "extra_blocked_list"
    const val EXTRA_HANDLE_ONGOING = "extra_handle_ongoing"

    /** 横屏游戏白名单：包名或前缀，宿主据此把没写游戏标记的渠道包也当游戏 */
    const val EXTRA_GAME_WHITELIST = "extra_game_whitelist"
    /** 横屏游戏守护总开关（宿主读不到 App 的 prefs，只能靠广播带） */
    const val EXTRA_GAME_HIDE = "extra_game_hide"
    /** 横屏看视频是否也隐藏 */
    const val EXTRA_VIDEO_HIDE = "extra_video_hide"
    const val EXTRA_DOCK_DP = "extra_dock_dp"
    const val EXTRA_DOCK_X_DP = "extra_dock_x_dp"
    /** 半 dp 口径（Int，值=dp×2）：0.5dp 一档。旧键仍发整 dp，老注入侧照旧能读 */
    const val EXTRA_DOCK_X_HALF = "extra_dock_x_half"
    const val EXTRA_DOCK_Y_HALF = "extra_dock_y_half"
    const val EXTRA_TOP_PKGS = "top_pkgs"
    /** 应用图标位图本体：宿主进程读不到 App 的队列，直接带图过去，图标环才能和 App 一模一样 */
    const val EXTRA_TOP_ICONS = "top_icons"
    /** 这次开花里是否含着「播放器收在这里」 */
    const val EXTRA_MEDIA_DOCKED = "extra_media_docked"
    /** 是否真有音乐在播（不要求已收进花里）：混合盘的唱片层用这个 */
    const val EXTRA_MEDIA_LIVE = "extra_media_live"
    /** 宿主当前活着的窗口数：0 表示它没在画，App 必须自己补一朵 */
    const val EXTRA_HOST_WINDOWS = "extra_host_windows"
    const val EXTRA_DOCK_Y_DP = "extra_dock_y_dp"

    /**
     * 读花朵偏移 extra：优先半 dp 键（0.5 精度），没有就退回整 dp 键。
     * 两端可能短暂版本错配（宿主还跑着上一版 dex），所以读法要能兼容两种，
     * 也不能因为 extra 类型不对把 SystemUI 弄崩（getInt 撞上 Float 会抛）。
     */
    fun dockXExtra(intent: android.content.Intent, fallback: Float): Float =
        readHalfExtra(intent, EXTRA_DOCK_X_HALF, EXTRA_DOCK_X_DP, fallback)

    fun dockYExtra(intent: android.content.Intent, fallback: Float): Float =
        readHalfExtra(intent, EXTRA_DOCK_Y_HALF, EXTRA_DOCK_Y_DP, fallback)

    private fun readHalfExtra(
        intent: android.content.Intent,
        halfKey: String,
        dpKey: String,
        fallback: Float
    ): Float {
        val b = intent.extras ?: return fallback
        val raw = runCatching { b.get(halfKey) }.getOrNull()
        if (raw is Number) return raw.toFloat() / 2f
        val old = runCatching { b.get(dpKey) }.getOrNull()
        return when (old) {
            is Number -> old.toFloat()
            else -> fallback
        }
    }

    const val EXTRA_Y_DP = "extra_y_dp"
    const val EXTRA_X_DP = "extra_x_dp"
    const val EXTRA_WIDTH_PERCENT = "extra_width_percent"

    /** 花是否自动贴进摄像头挖孔 */
    const val EXTRA_FLOWER_CUTOUT = "extra_flower_cutout"
    /** 胶囊动画总开关 */
    const val EXTRA_ANIMATIONS_ENABLED = "extra_animations_enabled"
    /** 承载模式 + 推导出的大胶囊注入开：宿主进程读不到 App 的 SharedPreferences，必须随配置带 */
    const val EXTRA_CARRIER_MODE = "extra_carrier_mode"
    const val EXTRA_HOST_BIG_INJECT = "extra_host_big_inject"

    /** 显示时长：消息停留 / 音乐回缩，宿主按同一份数，避免两边收得不一样快 */
    const val EXTRA_MESSAGE_DWELL_MS = "extra_message_dwell_ms"
    const val EXTRA_MEDIA_COLLAPSE_MS = "extra_media_collapse_ms"
    /** 唱片胶囊左格用的专辑封面缩略图（跨进程，限小尺寸） */
    const val EXTRA_ALBUM_ART = "extra_album_art"

    const val EXTRA_TITLE = "extra_title"
    const val EXTRA_TEXT = "extra_text"
    const val EXTRA_PKG = "extra_pkg"
    const val EXTRA_PENDING_INTENT = "extra_pending_intent"
    const val EXTRA_PREVIEW = "extra_preview"
    const val EXTRA_HOST_ENABLED = "extra_host_enabled"
    const val EXTRA_HIDE_CUTOUT = "extra_hide_cutout"


    /** 跨进程同步胶囊回缩：SystemUI 里的消息胶囊和 App 里的音乐岛不在一个进程 */
    const val ACTION_CAPSULE_TIMER = "com.example.dynamicislandxposed.CAPSULE_TIMER"
    const val EXTRA_CAPSULE_EVENT = "extra_capsule_event"
    const val EXTRA_CAPSULE_DURATION = "extra_capsule_duration"
    const val EXTRA_CAPSULE_DEADLINE = "extra_capsule_deadline"
    const val EXTRA_FLOWER_TAP_AT = "extra_flower_tap_at"
    const val EXTRA_FLOWER_COLLAPSE_MS = "extra_flower_collapse_ms"
    const val CAPSULE_EVENT_SHOW = 1
    const val CAPSULE_EVENT_DOWN = 2
    const val CAPSULE_EVENT_UP = 3
    const val CAPSULE_EVENT_COLLAPSE = 4

    /**
     * 把本进程的胶囊计时事件同步给另一个进程。
     *
     * 目标一律按「对面是谁」算，不再信调用方传的方向：宿主行窗在 SystemUI 进程里
     * 拖胶囊时原来传的是 toSystemUi=true（发给了 SystemUI 自己），App 那套计时根本没收到
     * DOWN —— 拖着拖着到点就把胶囊收了，松手也不重置。
     *
     * @param toSystemUi 兼容旧调用，实际不用；传什么都不影响目标进程
     */
    fun capsuleTimer(
        context: Context,
        event: Int,
        durationMs: Long,
        toSystemUi: Boolean,
        deadlineMs: Long = 0L
    ) {
        val deadline = if (deadlineMs > 0L) deadlineMs
        else android.os.SystemClock.uptimeMillis() + durationMs
        // 自己在 App（包名是模块包）→ 发给 SystemUI；否则（SystemUI / hook）→ 发给 App
        val fromApp = context.packageName == MODULE_PACKAGE
        val toApp = !fromApp
        IslandTapDiag.recordEvent(
            context, "TIMER",
            if (toApp) "宿主→App" else "App→宿主",
            "CapsuleTimer",
            when (event) {
                CAPSULE_EVENT_DOWN -> "按下暂停（拖动开始）"
                CAPSULE_EVENT_UP -> "松手重置 ${durationMs}ms"
                CAPSULE_EVENT_COLLAPSE -> "到点收起"
                else -> "event=$event"
            }
        )
        if (toApp) {
            // SystemUI → App 走 binder Provider：App 在后台时普通广播会被系统压掉，
            // 而 Provider 调用一定能进 App 进程，和音乐岛共用同一个 CapsuleCountdown。
            val extras = android.os.Bundle().apply {
                putInt(CapsuleClockProvider.EXTRA_EVENT, event)
                putLong(CapsuleClockProvider.EXTRA_DURATION, durationMs)
                putLong(CapsuleClockProvider.EXTRA_DEADLINE, deadline)
            }
            val ok = runCatching {
                context.contentResolver.call(
                    CapsuleClockProvider.URI,
                    CapsuleClockProvider.METHOD_EVENT,
                    null,
                    extras
                )
            }.getOrNull() != null
            if (ok) return
            // Provider 不可用（旧版本/进程被冻结）再退回广播
        }
        val target = if (toApp) MODULE_PACKAGE else "com.android.systemui"
        val intent = Intent(ACTION_CAPSULE_TIMER).apply {
            addFlags(0x01000000)
            setPackage(target)
            putExtra(EXTRA_CAPSULE_EVENT, event)
            putExtra(EXTRA_CAPSULE_DURATION, durationMs)
            // 绝对截止时间：接收进程按同一个 uptime 排计时，广播晚到也不会把
            // 3 秒拖长，两个胶囊到点更齐
            putExtra(EXTRA_CAPSULE_DEADLINE, deadline)
        }
        // dev-854：宿主 → App 那半边上面已经走 Provider 直连；App → 宿主改走 Messenger 直连，
        // 宿主没注册 sink 才退广播
        if (toApp) runCatching { context.sendBroadcast(intent) }
        else sendToHost(context, intent)
    }

    /**
     * SystemUI 量到「实况弹窗压下去多少像素」时回告 App。
     * @param extraPx 弹窗底边超出状态栏基线的像素；0 = 没展开（只是颗胶囊）
     */
    fun liveState(context: Context, extraPx: Int, source: String, dump: String) {
        val extras = android.os.Bundle().apply {
            putInt(CapsuleClockProvider.EXTRA_LIVE_EXTRA, extraPx)
            putString(CapsuleClockProvider.EXTRA_LIVE_SOURCE, source)
            putString(CapsuleClockProvider.EXTRA_LIVE_DUMP, dump)
        }
        runCatching {
            context.contentResolver.call(
                CapsuleClockProvider.URI,
                CapsuleClockProvider.METHOD_LIVE_STATE,
                null,
                extras
            )
        }
    }

    /** 从 SystemUI 里请 App 弹出控制面板（点状态栏时间时用） */
    fun openPanel(context: Context) {
        val intent = Intent(ACTION_OPEN_PANEL).apply {
            addFlags(0x01000000) // FLAG_RECEIVER_INCLUDE_BACKGROUND
        }
        sendToApp(context, intent)
    }

    /** SystemUI 宿主里点了花朵：让 App 进程去弹收纳面板（宿主自己不再建面板窗口） */
    fun openInbox(
        context: Context,
        tapAt: Long = android.os.SystemClock.uptimeMillis(),
        durationMs: Long = CapsuleSwipe.AUTO_COLLAPSE_MS
    ) {
        // 点花这一下就是整组胶囊的共同起点：宿主和 App 都用这个绝对时间，
        // 谁先建窗、面板开多久都不影响最终回缩时刻。
        CapsuleCountdown.beginSession(
            tapAt + durationMs,
            tapAt + 1500L
        )
        val intent = Intent(ACTION_OPEN_INBOX).apply {
            addFlags(0x01000000)
            setPackage(MODULE_PACKAGE)
            putExtra(EXTRA_FLOWER_TAP_AT, tapAt)
            putExtra(EXTRA_FLOWER_COLLAPSE_MS, durationMs)
        }
        sendToApp(context, intent)
        // 广播依赖 App 进程活着；直连不通时 sendToApp 已退广播，再补一条显式 startService，
        // 进程被杀了系统也能把它拉起来
        runCatching {
            context.startService(Intent().apply {
                setClassName(MODULE_PACKAGE, "com.example.dynamicislandxposed.IslandOverlayService")
                action = ACTION_OPEN_INBOX
                putExtra(EXTRA_FLOWER_TAP_AT, tapAt)
                putExtra(EXTRA_FLOWER_COLLAPSE_MS, durationMs)
            })
        }
    }

    /** 请 SystemUI 以 Flyme 小窗方式打开应用；pending 可为空（为空就按包名拉起） */
    fun miniJump(context: Context, pkg: String, pending: android.app.PendingIntent?) {
        val intent = Intent(ACTION_MINI_JUMP).apply {
            addFlags(0x01000000)
            // 显式定向 SystemUI：隐式广播在部分 Flyme 上会被后台管理吃掉，定向后才稳
            setPackage("com.android.systemui")
            putExtra("extra_pkg", pkg)
            if (pending != null) putExtra("extra_pending_intent", pending)
        }
        runCatching { sendToHost(context, intent) }.onFailure {
            IslandTapDiag.record(context, "小窗广播发送失败：${it.javaClass.simpleName}:${it.message}")
        }
    }

    /**
     * 宿主那朵花画着没有 + 它手里这份图标环。
     * 反向同步：App 队列为空（图标环空）时用宿主这份兜底，其余情况仍是 App 覆盖宿主。
     */
    fun hostFlowerState(
        context: Context,
        visible: Boolean,
        pkgs: List<String> = emptyList(),
        icons: List<android.graphics.Bitmap> = emptyList(),
        diag: String = ""
    ) {
        val intent = Intent(ACTION_HOST_FLOWER_STATE).apply {
            addFlags(0x01000000)
            setPackage(MODULE_PACKAGE)
            putExtra(EXTRA_HOST_FLOWER, visible)
            if (diag.isNotEmpty()) putExtra(EXTRA_FLOWER_DIAG, diag)
            if (pkgs.isNotEmpty()) putExtra(EXTRA_TOP_PKGS, pkgs.toTypedArray())
            if (icons.isNotEmpty()) putExtra(EXTRA_TOP_ICONS, ArrayList(icons))
        }
        sendToApp(context, intent)
    }

    fun hostFlower(
        context: Context,
        badge: Int,
        mediaDocked: Boolean = DockBus.mediaDocked,
        mediaLive: Boolean = DockBus.musicLive,
        extraRows: Boolean = false
    ) {
        // 直连优先：宿主注册过大胶囊 sink 时，这一句就是同帧到；
        // 直连没建起来（宿主刚重启 / 从没建过大胶囊窗）才退广播 —— 和快照通道同一个口径。
        val dna = Bundle().apply {
            putInt(EXTRA_BADGE, badge)
            putBoolean(EXTRA_MEDIA_DOCKED, mediaDocked)
            putBoolean(EXTRA_MEDIA_LIVE, mediaLive)
            putBoolean(EXTRA_EXTRA_ROWS, extraRows)
            putStringArray(EXTRA_TOP_PKGS, IslandInbox.groups().take(6).map { it.pkg }.toTypedArray())
            putParcelableArrayList(EXTRA_TOP_ICONS, ArrayList(FlowerIcons.bitmaps(context)))
            updateConfigExtras(context, this)
        }
        if (HostBigDirect.pushFlower(badge, mediaDocked, mediaLive, extraRows, dna)) {
            IslandTapDiag.recordEvent(
                context, "CMD", "直连", "IslandBridge",
                "开花直连 badge=$badge 单行=$extraRows docked=$mediaDocked live=$mediaLive"
            )
            return
        }
        // 每次请宿主开花前，先把当前位置/尺寸推一遍。宿主进程读不到 App 的 prefs，
        // 一旦它手里是默认配置，花就会按默认位置（摄像头那一片）画出来 —— 就是「小花往摄像头跑」
        runCatching { updateConfig(context, IslandPrefs.load(context)) }
        val intent = Intent(ACTION_HOST_FLOWER).apply {
            addFlags(0x01000000)
            setPackage("com.android.systemui")
            putExtra(EXTRA_BADGE, badge)
            putExtra(EXTRA_MEDIA_DOCKED, mediaDocked)
            putExtra(EXTRA_MEDIA_LIVE, mediaLive)
            // 只有下载 / VPN 行时 badge=0、没在播，宿主凭这一位才知道该把花画出来
            putExtra(EXTRA_EXTRA_ROWS, extraRows)
            // 位置/尺寸直接塞进这一条广播：宿主不用再发 requestConfig、App 再补发一次，
            // 少两个往返，「花出来得慢」大半就出在那个往返上
            val snap = IslandPrefs.load(context)
            putExtra(EXTRA_Y_DP, snap.yDp)
            putExtra(EXTRA_X_DP, snap.xDp)
            putExtra(EXTRA_WIDTH_PERCENT, snap.widthPercent)
            putExtra(EXTRA_DOCK_DP, snap.dockDp)
            putExtra(EXTRA_DOCK_X_DP, snap.dockXDp.roundToInt())
            putExtra(EXTRA_DOCK_Y_DP, snap.dockYDp.roundToInt())
            putExtra(EXTRA_DOCK_X_HALF, (snap.dockXDp * 2).roundToInt())
            putExtra(EXTRA_DOCK_Y_HALF, (snap.dockYDp * 2).roundToInt())
            putExtra(EXTRA_TOP_PKGS, IslandInbox.groups().take(6).map { it.pkg }.toTypedArray())
            putExtra(EXTRA_TOP_ICONS, ArrayList(FlowerIcons.bitmaps(context)))
            // 每次请宿主开花都重新带一份封面：只在 applyArt 变化时推一次的话，
            // 那次推送要是赶上宿主还没注册接收器（刚重启 SystemUI），后面就再也没机会补了。
            // 没封面时不要 putExtra(null)：那会把宿主手里上一张好图清成占位
            val artNow = runCatching { scaleArt(NowArt.bitmap) }.getOrNull()
            if (artNow != null) putExtra(EXTRA_ALBUM_ART, artNow)
        }
        // dev-854：这里本来就只会在直连失败后走到；改走统一入口（直连再试一次，不成退广播）
        sendToHost(context, intent)
    }

    /** 花的位置/尺寸：直连的 Bundle 和广播的 Intent 用同一套 key，宿主只写一份解析 */
    private fun updateConfigExtras(context: Context, into: Bundle) {
        val snap = IslandPrefs.load(context)
        into.putInt(EXTRA_Y_DP, snap.yDp)
        into.putInt(EXTRA_X_DP, snap.xDp)
        into.putInt(EXTRA_WIDTH_PERCENT, snap.widthPercent)
        into.putInt(EXTRA_DOCK_DP, snap.dockDp)
        into.putInt(EXTRA_DOCK_X_DP, snap.dockXDp.roundToInt())
        into.putInt(EXTRA_DOCK_Y_DP, snap.dockYDp.roundToInt())
        into.putInt(EXTRA_DOCK_X_HALF, (snap.dockXDp * 2).roundToInt())
        into.putInt(EXTRA_DOCK_Y_HALF, (snap.dockYDp * 2).roundToInt())
        // 承载方式等设置也带上，宿主不必再索要一次配置
        into.putInt(EXTRA_CARRIER_MODE, snap.carrierMode)
    }

    /** 发送白名单 + 常驻通知开关 */
    /** 请求钩子进程切通话路由（听筒/免提） */
    fun callSpeaker(context: Context, on: Boolean) {
        sendToHost(context, Intent(ACTION_CALL_SPEAKER).apply {
            putExtra(EXTRA_SPEAKER_ON, on)
        })
    }

    fun updatePackages(
        context: Context,
        packages: Set<String>,
        handleOngoing: Boolean,
        blocked: Set<String> = emptySet()
    ) {
        sendToHost(
            context,
            Intent(ACTION_UPDATE_PACKAGES).apply {
                putStringArrayListExtra(EXTRA_PACKAGE_LIST, ArrayList(packages))
                putStringArrayListExtra(EXTRA_BLOCKED_LIST, ArrayList(blocked))
                putExtra(EXTRA_HANDLE_ONGOING, handleOngoing)
            }
        )
    }

    // ── dev-853：进程内配置变更回调 ─────────────────────────────────────────
    // 以前 CONFIG 广播不带包名：本进程注册的动态接收器（DockBus / 监听器 / IslandView）
    // 也会被系统投回来。这条 Intent 带着 6 个图标 + 封面位图，内联进 Parcel 约 200KB，
    // 一次广播要往本进程投 3 份 —— 超过进程 binder 异步缓冲（约 512KB），第三条就会
    // FAILED_TRANSACTION，AMS 随即以「Can't deliver broadcast」把 App 杀掉（10:49 三条 am_kill）。
    // 现在 CONFIG 只发给 SystemUI 宿主；进程内想知道「配置变了」的直接挂回调。
    private val localConfigHooks = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addLocalConfigHook(hook: () -> Unit) {
        if (!localConfigHooks.contains(hook)) localConfigHooks.add(hook)
    }

    fun removeLocalConfigHook(hook: () -> Unit) {
        localConfigHooks.remove(hook)
    }

    /** 进程内派发「配置变了」：直接跑回调，不再绕系统广播回自己 */
    fun dispatchLocalConfig() {
        for (h in localConfigHooks.toTypedArray()) runCatching { h() }
    }

    /** 推送位置 / 尺寸配置 */
    fun updateConfig(context: Context, snapshot: IslandPrefs.Snapshot) {
        sendToHost(
            context,
            Intent(ACTION_CONFIG).apply {
                // dev-853：只发 SystemUI 宿主（宿主读不到 App 的 SharedPreferences）；
                // 不再让系统把这条大广播投回本进程的动态接收器（见上方 localConfigHooks 注释）
                setPackage("com.android.systemui")
                putExtra(EXTRA_Y_DP, snapshot.yDp)
                putExtra(EXTRA_X_DP, snapshot.xDp)
                putExtra(EXTRA_WIDTH_PERCENT, snapshot.widthPercent)
                putExtra(EXTRA_DOCK_DP, snapshot.dockDp)
                putExtra(EXTRA_DOCK_X_DP, snapshot.dockXDp.roundToInt())
                putExtra(EXTRA_DOCK_Y_DP, snapshot.dockYDp.roundToInt())
                putExtra(EXTRA_DOCK_X_HALF, (snapshot.dockXDp * 2).roundToInt())
                putExtra(EXTRA_DOCK_Y_HALF, (snapshot.dockYDp * 2).roundToInt())
                putExtra(EXTRA_FLOWER_CUTOUT, snapshot.flowerInCutout)
                putExtra(EXTRA_ANIMATIONS_ENABLED, snapshot.animationsEnabled)
                putExtra(EXTRA_CARRIER_MODE, snapshot.carrierMode)
                putExtra(EXTRA_HOST_BIG_INJECT, snapshot.hostBigInject)
                putExtra(EXTRA_MESSAGE_DWELL_MS, snapshot.messageDwellMs)
                putExtra(EXTRA_MEDIA_COLLAPSE_MS, snapshot.mediaCollapseMs)
                putExtra(EXTRA_GAME_HIDE, IslandPrefs.gameHideEnabled(context))
                putExtra(EXTRA_VIDEO_HIDE, IslandPrefs.videoHideEnabled(context))
                putExtra(
                    EXTRA_GAME_WHITELIST,
                    IslandPrefs.gameWhitelistAll(context).toTypedArray()
                )
                putExtra(EXTRA_TOP_PKGS, IslandInbox.groups().take(6).map { it.pkg }.toTypedArray())
                putExtra(EXTRA_TOP_ICONS, ArrayList(FlowerIcons.bitmaps(context)))
                putExtra(EXTRA_ALBUM_ART, scaleArt(NowArt.bitmap))
                // 磨砂参数：宿主进程读不到 App 的 SharedPreferences，只能随配置一起带
                putExtra(EXTRA_GLASS_ON, GlassStyle.enabled(context))
                putExtra(EXTRA_GLASS_RADIUS, GlassStyle.radiusDp(context))
                putExtra(EXTRA_GLASS_BRIGHTNESS, GlassStyle.brightness(context))
                putExtra(EXTRA_GLASS_ROWS, GlassStyle.rowRegions(context))
                putExtra(EXTRA_GLASS_TINT, GlassStyle.tintRgb(context))
                putExtra(EXTRA_GLASS_TINT_ORIGINAL, GlassStyle.tintOriginal(context))
                putExtra(EXTRA_GLASS_TINT_CUSTOM, GlassStyle.tintCustom(context))
                putExtra(EXTRA_GLASS_DENSITY, GlassStyle.density(context))
                putExtra(EXTRA_GLASS_STYLE, GlassStyle.style(context))
                putExtra(EXTRA_GLASS_LENS, GlassStyle.lensOn(context))
                putExtra(EXTRA_GLASS_CLASSIC, GlassStyle.classicGlass(context))
                putExtra(EXTRA_GLASS_GPU, GlassStyle.gpuRaw(context))
                putExtra(EXTRA_GLASS_SNAPSHOT, GlassStyle.snapshotEnabled(context))
                putExtra(EXTRA_GLASS_QYIN, GlassStyle.qyinOn(context))
                putExtra(EXTRA_GLASS_QYIN_CLARITY, GlassStyle.qyinClarity(context))
                putExtra(EXTRA_GLASS_QYIN_GLINT, GlassStyle.qyinGlint(context))
                putExtra(EXTRA_GLASS_QYIN_SHINE, GlassStyle.qyinShine(context))
                // dev-1193 §19.347：字段名保留，语义改为「通知/QS 玻璃是否随胶囊路径激活」
                putExtra(EXTRA_SHADE_GLASS, GlassStyle.shadeGlassActive(context))
                putExtra(EXTRA_GLASS_MATERIAL, GlassStyle.materialRaw(context))
                putExtra(EXTRA_GLASS_CAPSULE_SQUARE, GlassStyle.capsuleSquare(context))
                putExtra(EXTRA_FLOWER_ALPHA_PCT, snapshot.flowerAlphaPercent.coerceIn(50, 100))
                putExtra(EXTRA_FLOWER_BURN_IN, snapshot.flowerBurnIn)
                putExtra(
                    EXTRA_FLOWER_ADJUST,
                    runCatching { DockBus.isAdjusting() }.getOrDefault(false)
                )
            }
        )
        // 进程内「配置变了」：直接派发本进程回调（宿主那份刚发走）
        dispatchLocalConfig()
    }

    /**
     * 宿主（SystemUI）读不到 App 的 SharedPreferences：窗口刚建、还没收到过 CONFIG 时，
     * 花只能按默认值画（位置/大小全不对）。这里主动向 App 要一份。
     */
    /** 宿主上滑删了那朵花：通知 App 把收纳队列一起清掉（队列的权威在 App 进程） */
    fun clearInbox(context: Context) {
        sendToApp(
            context,
            Intent(ACTION_CLEAR_INBOX).apply { setPackage(MODULE_PACKAGE) }
        )
    }

    /** dev-1032：root/Shizuku 下拉状态栏时，请宿主临时显示守隐的胶囊盒 5 秒 */
    fun guardPeek(context: Context, durationMs: Long) {
        sendToHost(
            context,
            Intent(ACTION_GUARD_PEEK).apply {
                setPackage("com.android.systemui")
                putExtra(EXTRA_GUARD_PEEK_MS, durationMs.coerceIn(500L, 15_000L))
            }
        )
    }

    /** 横屏游戏守护：宿主判定变化时通知 App，让 App 窗口（大面板）一起收 */
    fun notifyGameSuppress(context: Context, on: Boolean, video: Boolean = false) {
        runCatching {
            sendToApp(
                context,
                Intent(ACTION_GAME_SUPPRESS).apply {
                    putExtra(EXTRA_GAME_SUPPRESS, on)
                    putExtra(EXTRA_GAME_SUPPRESS_VIDEO, on && video)
                    setPackage(context.packageName)
                }
            )
        }
    }

    /** 让 SystemUI 里的采集实例重建一次（权限变更后需要重新打开才有数据） */
    fun restartSpectrum(context: Context) {
        sendToHost(context, Intent(ACTION_SPECTRUM_RESTART).apply { setPackage("com.android.systemui") })
    }

    fun requestConfig(context: Context) {
        sendToApp(
            context,
            Intent(ACTION_REQUEST_CONFIG).apply { setPackage(MODULE_PACKAGE) }
        )
    }

    /** 请求 SystemUI 进程渲染（接管状态栏模式） */
    fun showToHost(
        context: Context,
        title: String,
        text: String,
        pkg: String,
        pendingIntent: android.app.PendingIntent?,
        preview: Boolean,
        snapshot: IslandPrefs.Snapshot,
        seq: Long = 0L,
        badge: Int = -1
    ) {
        sendToHost(
            context,
            Intent(ACTION_SHOW_TO_HOST).apply {
                if (seq != 0L) putExtra(EXTRA_HOST_SHOW_SEQ, seq)
                if (badge >= 0) putExtra(EXTRA_BADGE, badge)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_PKG, pkg)
                putExtra(EXTRA_PENDING_INTENT, pendingIntent)
                putExtra(EXTRA_PREVIEW, preview)
                putExtra(EXTRA_Y_DP, snapshot.yDp)
                putExtra(EXTRA_X_DP, snapshot.xDp)
                putExtra(EXTRA_WIDTH_PERCENT, snapshot.widthPercent)
                putExtra(EXTRA_DOCK_DP, snapshot.dockDp)
                putExtra(EXTRA_DOCK_X_DP, snapshot.dockXDp.roundToInt())
                putExtra(EXTRA_DOCK_Y_DP, snapshot.dockYDp.roundToInt())
                putExtra(EXTRA_DOCK_X_HALF, (snapshot.dockXDp * 2).roundToInt())
                putExtra(EXTRA_DOCK_Y_HALF, (snapshot.dockYDp * 2).roundToInt())
                putExtra(EXTRA_FLOWER_CUTOUT, snapshot.flowerInCutout)
                putExtra(EXTRA_ANIMATIONS_ENABLED, snapshot.animationsEnabled)
                putExtra(EXTRA_CARRIER_MODE, snapshot.carrierMode)
                putExtra(EXTRA_HOST_BIG_INJECT, snapshot.hostBigInject)
                putExtra(EXTRA_MESSAGE_DWELL_MS, snapshot.messageDwellMs)
                putExtra(EXTRA_MEDIA_COLLAPSE_MS, snapshot.mediaCollapseMs)
                putExtra(EXTRA_TOP_PKGS, IslandInbox.groups().take(6).map { it.pkg }.toTypedArray())
            }
        )
    }

    /** 把「通知堆叠探测」结果回传给 App（写入诊断） */
    fun stackProbe(context: Context, text: String, best: Boolean = false) {
        sendToApp(
            context,
            Intent(ACTION_STACK_PROBE).apply {
                putExtra(EXTRA_STACK_PROBE, text)
                putExtra(EXTRA_STACK_PROBE_BEST, best)
            }
        )
    }

    /** 宿主窗口级模糊探针结果回传（宿主进程的内存 App 读不到，只能走广播落盘） */
    fun hostBlurProbe(context: Context, text: String) {
        sendToApp(
            context,
            Intent(ACTION_HOST_BLUR_PROBE).apply { putExtra(EXTRA_HOST_BLUR_PROBE, text) }
        )
    }

    /** 任意进程 → 另一进程：同步一帧承载矩形。 */
    fun carrierState(context: Context, snapshot: CarrierSnapshot) {
        val intent = snapshot.toIntent()
        // dev-854：双向都走直连（App→宿主 Messenger；宿主→App Provider），广播只做兜底
        if (context.packageName == MODULE_PACKAGE) sendToHost(context, intent)
        else sendToApp(context, intent)
    }

    /** App → 宿主：把这一层的行数据推过去，由宿主进程画面板（只有宿主能逐行下发模糊区域） */
    fun panelShow(
        context: Context,
        layer: Int,
        pkg: String,
        user: Int,
        rows: List<String>,
        yPx: Int = -1,
        widthPx: Int = -1,
        leadMs: Long = 0L
    ) {
        sendToHost(
            context,
            Intent(ACTION_PANEL_SHOW).apply {
                putExtra(EXTRA_PANEL_LAYER, layer)
                putExtra(EXTRA_PANEL_PKG, pkg)
                putExtra(EXTRA_PANEL_USER, user)
                putExtra(EXTRA_PANEL_ROWS, rows.toTypedArray())
                putExtra(EXTRA_PANEL_Y, yPx)
                putExtra(EXTRA_PANEL_W, widthPx)
                putExtra(EXTRA_PANEL_LEAD, leadMs)
                putExtra(EXTRA_PANEL_SENT_AT, android.os.SystemClock.uptimeMillis())
            }
        )
    }

    fun panelHide(context: Context) {
        // 统一生命周期命令：App → 宿主，只收小面板；旧 ACTION_PANEL_HIDE 仅保留接收端兜底。
        CapsuleCommandBus.send(
            context, toSystemUi = true, origin = CapsuleCommandBus.ORIGIN_APP,
            target = CapsuleCommandBus.TARGET_SMALL, command = CapsuleCommandBus.CMD_CLOSE,
            reason = "panelHide"
        )
    }

    /** App → 宿主：只更新面板 y / 宽度（面板已经画出来之后用） */
    fun panelGeom(context: Context, yPx: Int, widthPx: Int) {
        sendToHost(
            context,
            Intent(ACTION_PANEL_GEOM).apply {
                putExtra(EXTRA_PANEL_Y, yPx)
                putExtra(EXTRA_PANEL_W, widthPx)
            }
        )
    }

    /** 宿主 → App：面板上的点击/滑动/清空/收起 */
    /** 直连看门狗：App 冻住时 binder 可能不回，250ms 没答就补广播 */
    private val panelWatchdog: java.util.concurrent.ScheduledExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "capsule-panel-watchdog").apply { isDaemon = true }
        }
    }

    /** Provider 直连线程：binder 调用不能压 SystemUI 主线程 */
    private val panelDirectExec: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "capsule-panel-direct").apply { isDaemon = true }
        }
    }

    fun panelEvent(
        context: Context,
        event: String,
        key: String,
        layer: Int,
        pkg: String,
        user: Int
    ) {
        val sentAt = android.os.SystemClock.uptimeMillis()
        val extras = Bundle().apply {
            putString(EXTRA_PANEL_EVENT, event)
            putString(EXTRA_PANEL_KEY, key)
            putInt(EXTRA_PANEL_LAYER, layer)
            putString(EXTRA_PANEL_PKG, pkg)
            putInt(EXTRA_PANEL_USER, user)
            putLong(EXTRA_PANEL_EVENT_SENT_AT, sentAt)
        }
        // 先走 Provider 直连（binder，立刻执行）；直连不通再退广播。
        // 广播到后台 App 会被系统排队 ~500ms，换层/开聊天全卡在那半秒上。
        // 直连没有超时：App 万一被冻住，binder 会一直不回 —— 所以另起一个看门狗，
        // 250ms 没答就补一条广播（同一次点击带同一个 sentAt，App 侧按它去重）。
        val settled = java.util.concurrent.atomic.AtomicBoolean(false)
        val fallback = Runnable {
            if (!settled.compareAndSet(false, true)) return@Runnable
            val sent = android.os.SystemClock.uptimeMillis()
            runCatching {
                broadcast(
                    context,
                    Intent(ACTION_PANEL_EVENT).apply {
                        putExtras(extras)
                        putExtra(EXTRA_PANEL_DIRECT_ERR, "直连 250ms 未应答（sentAt=${sent - sentAt}ms 后补发）")
                    }
                )
            }
        }
        val watchdog = runCatching {
            panelWatchdog.schedule(fallback, 250L, java.util.concurrent.TimeUnit.MILLISECONDS)
        }.getOrNull()
        runCatching {
            panelDirectExec.execute {
                var why = ""
                val ok = runCatching {
                    context.contentResolver.call(
                        android.net.Uri.parse("content://${MODULE_PACKAGE}.capsuletimer"),
                        "panel_event", null, extras
                    )?.getBoolean("ok", false) ?: false
                }.getOrElse { t ->
                    why = "${t.javaClass.simpleName}:${t.message?.take(48).orEmpty()}"
                    false
                }
                if (ok) settled.set(true)
                watchdog?.cancel(false)
                if (!ok && settled.compareAndSet(false, true)) {
                    // 兜底广播：把直连失败的原因一起带过去，让 App 的日志能看出卡在哪一段
                    val sent = android.os.SystemClock.uptimeMillis()
                    broadcast(
                        context,
                        Intent(ACTION_PANEL_EVENT).apply {
                            putExtras(extras)
                            putExtra(EXTRA_PANEL_EVENT_SENT_AT, sent)
                            if (why.isEmpty()) why = "provider 返回 ok=false"
                            putExtra(EXTRA_PANEL_DIRECT_ERR, why)
                        }
                    )
                }
            }
        }.onFailure { t ->
            watchdog?.cancel(false)
            fallback.run()
            runCatching {
                broadcast(
                    context,
                    Intent(ACTION_PANEL_EVENT).apply {
                        putExtras(extras)
                        putExtra(
                            EXTRA_PANEL_DIRECT_ERR,
                            "exec:${t.javaClass.simpleName}:${t.message?.take(40).orEmpty()}"
                        )
                    }
                )
            }
        }
    }

    /** 宿主 → App：面板到底画出来没有（没画出来 App 就退回自己的悬浮窗） */
    fun panelAck(
        context: Context,
        shown: Boolean,
        queueMs: Long = -1L,
        buildMs: Long = -1L,
        sentAt: Long = 0L
    ) {
        sendToApp(
            context,
            Intent(ACTION_PANEL_ACK).apply {
                putExtra(EXTRA_PANEL_SHOWN, shown)
                putExtra(EXTRA_PANEL_QUEUE_MS, queueMs)
                putExtra(EXTRA_PANEL_BUILD_MS, buildMs)
                putExtra(EXTRA_PANEL_SENT_AT, sentAt)
            }
        )
    }

    /** 探测 SystemUI 宿主是否可用（谁应答说明模块进了 SystemUI） */
    /** App 的音乐岛展开/收起：让宿主那边的消息胶囊同步下移/上移 */
    fun mediaLayout(context: Context, expanded: Boolean) {
        sendToHost(
            context,
            Intent(ACTION_MEDIA_LAYOUT).apply {
                putExtra(EXTRA_MEDIA_EXPANDED, expanded)
            }
        )
    }

    fun pingHost(context: Context, forceCapture: Boolean = false) {
        sendToHost(
            context,
            Intent(ACTION_PING).apply {
                if (forceCapture) putExtra(EXTRA_FORCE_CAPTURE, true)
            }
        )
    }

    /** SystemUI 回应探测，带上实际用上的窗口类型 */
    fun pongHost(context: Context, windowType: Int, ready: Boolean, diag: String? = null) {
        sendToApp(
            context,
            Intent(ACTION_PONG).apply {
                putExtra(EXTRA_HOST_WINDOWS, IslandView.liveWindowCount())
                putExtra(EXTRA_WINDOW_TYPE, windowType)
                putExtra(EXTRA_HOST_READY, ready)
                if (!diag.isNullOrBlank()) putExtra(EXTRA_HOST_DIAG, diag)
            }
        )
    }

    /** 通知被撤回时同步清掉宿主里的收纳条目 */
    fun removeMessage(context: Context, pkg: String, text: String?) {
        sendToHost(
            context,
            Intent(ACTION_REMOVE_MESSAGE).apply {
                putExtra(EXTRA_PKG, pkg)
                putExtra(EXTRA_TEXT, text)
            }
        )
    }

    /** SystemUI 侧回执：这条消息宿主真的画出来了，App 据此停止往 API 回落 */
    fun hostShowAck(
        context: Context,
        seq: Long,
        drawPath: String = "",
        drawWindowType: Int = 0
    ) {
        if (seq == 0L) return
        sendToApp(
            context,
            Intent(ACTION_HOST_SHOW_ACK).apply {
                putExtra(EXTRA_HOST_SHOW_SEQ, seq)
                putExtra(EXTRA_HOST_DRAW_PATH, drawPath)
                putExtra(EXTRA_HOST_DRAW_TYPE, drawWindowType)
            }
        )
    }

    /** SystemUI 侧回执：宿主活着并且已经接过这条消息 */
    fun hostAck(context: Context, liveWindows: Int = IslandView.liveWindowCount(), windowType: Int = 0) {
        sendToApp(
            context,
            Intent(ACTION_HOST_ACK).apply {
                putExtra(EXTRA_HOST_WINDOWS, liveWindows)
                // 注入状态栏这条通路没有自己的窗口，App 只能靠回执里的 9999 认出「宿主在画」。
                // 不带这个值，App 会把 host_window_type 一直当成上一版的 2038，
                // 10 分钟回执过期后就自己画一朵 2038 花 —— 那朵在状态栏下面，点不动。
                if (windowType != 0) putExtra(EXTRA_WINDOW_TYPE, windowType)
            }
        )
    }

    /** 同步「接管状态栏 / 隐藏挖孔黑边」开关 */
    fun hostMode(context: Context, enabled: Boolean, hideCutout: Boolean) {
        sendToHost(
            context,
            Intent(ACTION_HOST_MODE).apply {
                putExtra(EXTRA_HOST_ENABLED, enabled)
                putExtra(EXTRA_HIDE_CUTOUT, hideCutout)
            }
        )
    }

    fun hide(context: Context) {
        sendToHost(context, Intent(ACTION_HIDE))
    }

    fun hideCapsule(context: Context) {
        // 统一生命周期命令：App → 宿主，只收宿主大胶囊（保留小面板）。
        CapsuleCommandBus.send(
            context, toSystemUi = true, origin = CapsuleCommandBus.ORIGIN_APP,
            target = CapsuleCommandBus.TARGET_BIG, command = CapsuleCommandBus.CMD_CLOSE,
            reason = "hideCapsule"
        )
    }

    /** 宿主大胶囊/注入胶囊收起后回告 App，避免 App 小面板还按旧的 carrier 留在屏上。 */
    fun hostBigClosed(context: Context, reason: String) {
        // 统一生命周期命令：宿主 → App，BIG/SMALL 都要按同一生命周期收；
        // App 侧仍用 CapsuleRouter 判断 App 大面板是否还在，避免误伤并存的单条。
        CapsuleCommandBus.send(
            context, toSystemUi = false, origin = CapsuleCommandBus.ORIGIN_HOST,
            target = CapsuleCommandBus.TARGET_ALL, command = CapsuleCommandBus.CMD_CLOSE,
            reason = reason
        )
    }

    /** 只让宿主收掉位置页预览；不影响正在显示的真实消息 */
    fun hidePreview(context: Context) {
        sendToHost(context, Intent(ACTION_HIDE_PREVIEW))
    }

    /**
     * 显式发到本应用（SystemUI 里注册的接收器属于同一 uid 的包），
     * 并允许在后台送达。
     */
    // ------------------------------------------------------------- 宿主大胶囊

    /** 快照通道计数：每 40 帧汇总一条，避免每帧刷日志 */
    private var snapDirect = 0
    private var snapFallback = 0

    /** 给快照抹除用的宿主大胶囊矩形（宿主窗不归本进程注册，只能按它的几何自己算） */
    /** dev-1090：宿主进程缺帧时向 App 喊一声，App 把当前壁纸帧重新推过去 */
    internal fun requestGlassShare(context: Context) {
        runCatching { sendToApp(context, Intent(ACTION_GLASS_REQUEST)) }
    }

    /** dev-1115 §19.268：把 SystemUI 侧看到的锁屏状态推给 App（直连优先、广播兜底） */
    internal fun lockState(context: Context, locked: Boolean) {
        runCatching {
            sendToApp(
                context,
                Intent(ACTION_LOCK_STATE).apply { putExtra(EXTRA_LOCKED, locked) }
            )
        }
    }

    internal fun glassShared(
        context: Context,
        fd: android.os.ParcelFileDescriptor,
        scale: Float,
        ox: Int = 0,
        oy: Int = 0
    ) {
        sendToHost(
            context,
            Intent(ACTION_GLASS_SHARE).apply {
                putExtra(EXTRA_GLASS_SHARE_FD, fd)
                putExtra(EXTRA_GLASS_SHARE_SCALE, scale)
                putExtra(EXTRA_GLASS_SHARE_ORIGIN_X, ox)
                putExtra(EXTRA_GLASS_SHARE_ORIGIN_Y, oy)
            }
        )
    }

    const val EXTRA_GLASS_SHARE_BYTES = "extra_glass_share_bytes"

    const val EXTRA_GLASS_SHARE_ORIGIN_X = "extra_glass_share_ox"
    const val EXTRA_GLASS_SHARE_ORIGIN_Y = "extra_glass_share_oy"

    /**
     * 告诉宿主「实时帧现在有/没有了」。
     *
     * 宿主是另一个进程，看不到 App 的 GlassMirrorService 静态字段；没有这条广播，
     * 它就只能等大胶囊弹出时才去连（这台机器上大胶囊窗经常没建，于是永远是「帧通道=关」）。
     */
    internal fun glassLive(context: Context, on: Boolean) {
        sendToHost(
            context,
            Intent(ACTION_GLASS_LIVE).apply { putExtra(EXTRA_GLASS_LIVE_ON, on) }
        )
    }

    internal fun hostBigSnapshot(context: Context, snapshot: HostBigSnapshot) {
        // 抓图前要把宿主那几扇行窗抹掉，否则宿主大胶囊会把自己拍进快照里（玻璃里出现鬼影）
        runCatching {
            if (snapshot.visible) {
                val dm = context.resources.displayMetrics
                val w = if (snapshot.widthPx > 0) snapshot.widthPx else dm.widthPixels
                val rowH = (58 * dm.density).toInt()
                val gap = (6 * dm.density).toInt()
                val n = snapshot.rows.size.coerceAtLeast(1)
                val h = rowH * n + gap * (n - 1)
                val pad = (6 * dm.density).toInt()
                val left = (dm.widthPixels - w) / 2 - pad
                val top = snapshot.yPx - pad
                GlassSnapshot.setExtraRects(
                    listOf(
                        android.graphics.Rect(left, top, left + w + pad * 2, top + h + pad * 2)
                    )
                )
            }
        }
        val extras = hostBigSnapshotExtras(snapshot)
        // 直连优先：宿主建窗时注册过 Messenger，就一帧直接投过去，不进广播队列
        if (HostBigDirect.push(extras)) {
            snapDirect++
        } else {
            // 通道还没建（首帧 / App 刚重启）或宿主进程刚没：只补一帧广播把 sink 建起来。
            // 宿主收到这一帧会重新注册，下一帧起仍走直连 —— 广播只做兜底，不做常驻通道。
            snapFallback++
            broadcast(context, Intent(ACTION_HOST_BIG_SNAPSHOT).putExtras(extras))
        }
        if ((snapDirect + snapFallback) % 40 == 0) {
            IslandTapDiag.recordEvent(
                context, "CMD", "直连", "IslandBridge",
                "快照通道 直连=$snapDirect 广播兜底=$snapFallback sink=${HostBigDirect.available()}"
            )
        }
    }

    private fun hostBigSnapshotExtras(snapshot: HostBigSnapshot): Bundle {
        val rows = ArrayList<Bundle>(snapshot.rows.size)
        snapshot.rows.forEach { rows.add(it.toBundle()) }
        return Bundle().apply {
            putLong(EXTRA_HOST_BIG_REVISION, snapshot.revision)
            putBoolean(EXTRA_HOST_BIG_VISIBLE, snapshot.visible)
            putInt(EXTRA_HOST_BIG_Y, snapshot.yPx)
            putInt(EXTRA_HOST_BIG_WIDTH, snapshot.widthPx)
            putParcelableArrayList(EXTRA_HOST_BIG_ROWS, rows)
            putInt(EXTRA_HOST_BIG_BADGE, snapshot.badge)
            putBoolean(EXTRA_HOST_BIG_MEDIA_DOCKED, snapshot.mediaDocked)
            putBoolean(EXTRA_HOST_BIG_MEDIA_LIVE, snapshot.mediaLive)
            putLong(EXTRA_HOST_BIG_DEADLINE, snapshot.deadlineUptimeMs)
            putBoolean(EXTRA_HOST_BIG_EXIT_FADE, snapshot.exitFade)
            putBoolean(EXTRA_HOST_BIG_DIM, snapshot.dim)
            putLong(EXTRA_HOST_BIG_ENTER_AT, snapshot.enterAtUptimeMs)
            putLong(EXTRA_HOST_BIG_SENT_AT, android.os.SystemClock.uptimeMillis())
        }
    }

    internal fun readHostBigSnapshot(intent: Intent): HostBigSnapshot? {
        val revision = intent.getLongExtra(EXTRA_HOST_BIG_REVISION, -1L)
        if (revision < 0L) return null
        @Suppress("DEPRECATION")
        val raw: ArrayList<Bundle>? = intent.getParcelableArrayListExtra(EXTRA_HOST_BIG_ROWS)
        val rows = raw.orEmpty().mapNotNull { b ->
            runCatching { HostBigRowState.fromBundle(b) }.getOrNull()
        }
        return HostBigSnapshot(
            revision = revision,
            visible = intent.getBooleanExtra(EXTRA_HOST_BIG_VISIBLE, false),
            yPx = intent.getIntExtra(EXTRA_HOST_BIG_Y, -1),
            widthPx = intent.getIntExtra(EXTRA_HOST_BIG_WIDTH, -1),
            rows = rows,
            badge = intent.getIntExtra(EXTRA_HOST_BIG_BADGE, 0),
            mediaDocked = intent.getBooleanExtra(EXTRA_HOST_BIG_MEDIA_DOCKED, false),
            mediaLive = intent.getBooleanExtra(EXTRA_HOST_BIG_MEDIA_LIVE, false),
            deadlineUptimeMs = intent.getLongExtra(EXTRA_HOST_BIG_DEADLINE, 0L),
            exitFade = intent.getBooleanExtra(EXTRA_HOST_BIG_EXIT_FADE, false),
            dim = intent.getBooleanExtra(EXTRA_HOST_BIG_DIM, false),
            enterAtUptimeMs = intent.getLongExtra(EXTRA_HOST_BIG_ENTER_AT, 0L),
            sentAtUptimeMs = intent.getLongExtra(EXTRA_HOST_BIG_SENT_AT, 0L)
        )
    }

    /** SystemUI → App：宿主大胶囊这一版快照是否已经画出来，以及实际矩形。 */
    fun hostBigAck(
        context: Context,
        revision: Long,
        shown: Boolean,
        rowCount: Int = 0,
        frame: CarrierFrame? = null,
        drawPath: String = "none",
        reason: String = "",
        blur: String = ""
    ) {
        val extras = Bundle().apply {
            putLong(EXTRA_HOST_BIG_REVISION, revision)
            putBoolean(EXTRA_HOST_BIG_SHOWN, shown)
            putInt(EXTRA_HOST_BIG_ROW_COUNT, rowCount)
            putString(EXTRA_HOST_BIG_DRAW_PATH, drawPath)
            putString(EXTRA_HOST_BIG_REASON, reason)
            putString(EXTRA_HOST_BIG_BLUR, blur)
            if (frame != null) {
                putInt(EXTRA_HOST_BIG_X, frame.x)
                putInt(EXTRA_HOST_BIG_RECT_Y, frame.y)
                putInt(EXTRA_HOST_BIG_W, frame.width)
                putInt(EXTRA_HOST_BIG_H, frame.height)
            }
        }
        // 直连优先：宿主 → App 的回执原来是广播，后台 App 会被系统排队 ~500ms，还会整版丢
        //（13:13 +448ms、14:10 rev=21 没到）。回执一慢，故障判定和小面板底边全跟着错。
        // 和点按同一条 Provider 通道，失败才退广播。
        // 放后台线程：SystemUI 主线程不能因为 App 被冻住卡在 binder 上
        val fallback = Runnable {
            broadcast(context, Intent(ACTION_HOST_BIG_ACK).apply { putExtras(extras) })
        }
        val queued = runCatching {
            panelDirectExec.execute {
                val ok = runCatching {
                    context.contentResolver.call(
                        android.net.Uri.parse("content://$MODULE_PACKAGE.capsuletimer"),
                        CapsuleClockProvider.METHOD_HOST_BIG_ACK, null, extras
                    )?.getBoolean("ok", false) ?: false
                }.getOrDefault(false)
                if (!ok) runCatching { fallback.run() }
            }
        }.isSuccess
        if (!queued) fallback.run()
    }

    /** 宿主大胶囊下划：本进程没有小面板（面板在 App 画）时，把累计位移送给 App */
    /**
     * 宿主大胶囊下划带动小面板：每帧一条。
     *
     * 以前走广播：后台 App 的广播要经 AMS 排队，一帧一条排下去，
     * 面板总是慢半拍。现在改 Provider 直连；直连不通就直接丢 ——
     * 不再退广播，那种迟到的拖动帧比没有还糟。面板在 App 自己画时，
     * 这条本来就不用发（本地拖动自己就接上了）。
     */
    fun panelGroupDrag(context: Context, offsetPx: Int) {
        // offset=0 是每轮拖动的起点：把「本轮已记过失败」清掉，下一轮还能再报一条
        if (offsetPx == 0) panelDragFailLogged = false
        val extras = android.os.Bundle().apply { putInt(EXTRA_PANEL_GROUP_OFFSET, offsetPx) }
        runCatching {
            panelDirectExec.execute {
                val ok = runCatching {
                    context.contentResolver.call(
                        android.net.Uri.parse("content://$MODULE_PACKAGE.capsuletimer"),
                        CapsuleClockProvider.METHOD_PANEL_GROUP_DRAG, null, extras
                    )?.getBoolean("ok", false) ?: false
                }.getOrDefault(false)
                if (!ok) notePanelDragFail(context, "drag")
            }
        }
    }

    /** 宿主大胶囊松手：让 App 那边的小面板回弹/清空判定接上（同样只走直连） */
    fun panelGroupRelease(context: Context) {
        runCatching {
            panelDirectExec.execute {
                val ok = runCatching {
                    context.contentResolver.call(
                        android.net.Uri.parse("content://$MODULE_PACKAGE.capsuletimer"),
                        CapsuleClockProvider.METHOD_PANEL_GROUP_RELEASE, null, android.os.Bundle()
                    )?.getBoolean("ok", false) ?: false
                }.getOrDefault(false)
                if (!ok) notePanelDragFail(context, "release")
            }
        }
    }

    /** 一轮拖动只记一条：每帧都记会把日志本身变成负担 */
    @Volatile private var panelDragFailLogged = false

    private fun notePanelDragFail(context: Context, what: String) {
        if (panelDragFailLogged) return
        panelDragFailLogged = true
        runCatching {
            IslandTapDiag.recordEvent(
                context, "HOST", "小面板", "IslandBridge",
                "面板拖动直连不通（$what），按规则不转广播"
            )
        }
    }

    /**
     * SystemUI → App：行点击/按钮/手势。
     *
     * 拖动时这里每帧一条：只走 Provider 直连（binder）。
     * 广播不用了 —— 后台 App 的广播要经 AMS 排队几百毫秒，
     * 迟到的拖动帧比没有还糟（手指早走了，胶囊才开始动），所以直连失败就丢掉，
     * 最多记一条诊断，绝不再退广播。
     */
    fun hostBigEvent(context: Context, revision: Long, row: String, event: String) {
        val extras = android.os.Bundle().apply {
            putLong(EXTRA_HOST_BIG_REVISION, revision)
            putString(EXTRA_HOST_BIG_ROW, row)
            putString(EXTRA_HOST_BIG_EVENT, event)
        }
        val queued = runCatching {
            panelDirectExec.execute {
                val r = runCatching {
                    context.contentResolver.call(
                        android.net.Uri.parse("content://$MODULE_PACKAGE.capsuletimer"),
                        CapsuleClockProvider.METHOD_HOST_BIG_EVENT, null, extras
                    )?.getBoolean("ok", false) ?: false
                }
                val ok = r.getOrDefault(false)
                if (!ok && !event.startsWith("drag_v")) {
                    // 非拖动事件丢一条也算事故（点击/划走会失效），留个记录
                    runCatching {
                        IslandTapDiag.recordEvent(
                            context, "CMD", "直连", "IslandBridge",
                            "事件直连失败 event=$event 已丢弃（不再退广播）err=${r.exceptionOrNull()?.javaClass?.simpleName ?: "ok=false"}"
                        )
                    }
                }
            }
        }.isSuccess
        if (!queued) {
            runCatching {
                IslandTapDiag.recordEvent(
                    context, "CMD", "直连", "IslandBridge", "直连线程池满，事件丢弃 event=$event"
                )
            }
        }
    }

    /** dev-854：宿主 → App 动作直连线程（binder 调用不能压调用方线程） */
    private val bridgeToAppExec: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "capsule-bridge-to-app").apply { isDaemon = true }
        }
    }

    /** 跨进程承载状态专用直连线程：不和普通动作排队，避免面板 show 时的承载帧迟到 100ms+ */
    private val carrierToAppExec: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "capsule-carrier-to-app").apply { isDaemon = true }
        }
    }

    /**
     * dev-854：App → SystemUI 宿主的动作统一入口。
     * 先走 HostBigDirect（Messenger 直连）；宿主还没注册 sink（旧宿主/没起）才退广播兜底。
     * 返回 true = 已经走直连（不用再广播）。
     */
    internal fun sendToHost(context: Context, intent: Intent): Boolean {
        val action = intent.action ?: return false
        val extras = intent.extras?.let { Bundle(it) } ?: Bundle()
        if (HostBigDirect.pushAction(action, extras)) return true
        broadcast(context, intent)
        return false
    }

    /**
     * dev-854：SystemUI 宿主 → App 的动作统一入口。
     * 先走 CapsuleClockProvider（binder 直连 → IslandOverlayService.handleAckIntent）；
     * 直连不通（App 进程没起 / 旧版本没有这个 method）才退广播兜底。
     * 返回 true = 已排进直连（不用再广播）。
     */
    internal fun sendToApp(context: Context, intent: Intent): Boolean {
        val action = intent.action ?: return false
        val extras = Bundle(intent.extras ?: Bundle())
        extras.putString(CapsuleClockProvider.EXTRA_ACTION, action)
        val fallback = Runnable { broadcast(context, intent) }
        val exec = if (action == ACTION_CARRIER_STATE) carrierToAppExec else bridgeToAppExec
        val queued = runCatching {
            exec.execute {
                val ok = runCatching {
                    context.contentResolver.call(
                        CapsuleClockProvider.URI, CapsuleClockProvider.METHOD_ACTION, null, extras
                    )?.getBoolean("ok", false) ?: false
                }.getOrDefault(false)
                if (!ok) runCatching { fallback.run() }
            }
        }.isSuccess
        if (!queued) fallback.run()
        return queued
    }

    private fun broadcast(context: Context, intent: Intent) {
        intent.addFlags(0x01000000) // FLAG_RECEIVER_INCLUDE_BACKGROUND（@hide 常量）
        runCatching { context.sendBroadcast(intent) }
    }

    /**
     * 跨进程只能带小图，而且必须是「软件位图」。
     *
     * 之前只做了缩放：缩放比 1 就直接把原图塞进 Intent。听书类 App 的封面常是
     * ImageDecoder 解出来的 HARDWARE Bitmap —— 这种位图写不进 Parcel（会抛
     * "Cannot transfer hardware bitmap"），整条 CONFIG 广播就地失败。表现出来就是
     * 位置/形态都同步了，只有封面一直是占位色块。
     */
    private fun scaleArt(src: Bitmap?): Bitmap? {
        if (src == null) return null
        val soft = if (src.config == Bitmap.Config.HARDWARE) {
            runCatching { src.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        } else {
            src
        }
        val max = 160f
        val scale = minOf(1f, max / maxOf(soft.width, soft.height).toFloat())
        val w = (soft.width * scale).toInt().coerceAtLeast(1)
        val h = (soft.height * scale).toInt().coerceAtLeast(1)
        return runCatching { Bitmap.createScaledBitmap(soft, w, h, true) }.getOrNull()
    }
}
