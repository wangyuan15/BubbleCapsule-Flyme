package com.example.dynamicislandxposed

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews

/**
 * 高德导航改走 Flyme 系统实况通知：自绘大胶囊不再画导航行，导航信息全部推给系统胶囊。
 *
 * 协议和 [LiveMediaCapsule] 同一套 `notification.live.*` 私有键，区别只有：
 * - `capsuleType = 1`（标准条，FlymeArk 的导航影子通知也是 1，不是媒体的 5）；
 * - 内容由我们自己的 RemoteViews（转向箭头 + 主文案 + 副文案）画，系统没有内置导航样式。
 *
 * 刷新策略：段距按 10m、剩余时间按 10s 取整做签名，只有签名变了才 notify，
 * 避免每秒一条通知被系统限流、或胶囊一直闪。
 */
object LiveNavCapsule {

    private const val TAG = "DynamicIsland"
    private const val CHANNEL_ID = "island_nav_live"
    private const val NOTIFICATION_ID = 4103

    private const val DELEGATE_PKG = "com.autonavi.minimap"
    private const val STALE_TAG = "信号弱"
    private var cachedAppIcon: Icon? = null
    private var lastSig = ""
    private var posted = false
    /** 最后一次真的有数据进来的时间：看门狗靠它判断链路是否还在动 */
    private var lastUpdateAt = 0L
    private var appCtx: Context? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 最后一次真正发出去的四件套，弱信号时要拿它重发一版带标记的卡 */
    private var lastArrow = 0
    private var lastMain = ""
    private var lastSub = ""
    private var lastIcon: Icon? = null
    private var staleMarked = false

    /**
     * 45s 没有新数据 → 进入「弱信号态」：卡片留着，文案加「信号弱」，不再撤行。
     * 地铁、隧道、地下车库这些场景 GPS 断掉时高德会停推，撤了卡用户就以为导航没了。
     */
    private const val SOFT_STALE_MS = 45_000L
    /** 真正的兜底：半小时都没数据才撤，防「导航早结束但通知残留」的僵尸卡 */
    private const val HARD_CLEAR_MS = 30 * 60_000L

    private val watchdog = object : Runnable {
        override fun run() {
            val c = appCtx ?: return
            if (!posted) return
            val now = android.os.SystemClock.elapsedRealtime()
            val silence = if (lastUpdateAt > 0) now - lastUpdateAt else 0L
            when {
                !IslandPrefs.navIslandEnabled(c) -> {
                    clear(c)
                    Log.d(TAG, "live nav cleared: 开关已关")
                }
                silence > HARD_CLEAR_MS -> {
                    clear(c)
                    Log.d(TAG, "live nav cleared: ${HARD_CLEAR_MS / 60_000} 分钟无数据更新，按僵尸卡处理")
                }
                silence > SOFT_STALE_MS && !staleMarked -> {
                    // 数据停了但导航很可能还在：原地降级，不撤卡
                    staleMarked = true
                    repostStale(c)
                    Log.d(TAG, "live nav stale: ${SOFT_STALE_MS / 1000}s 无数据，标记信号弱")
                }
            }
            if (posted) handler.postDelayed(this, 5_000L)
        }
    }

    /** 用最后一版内容重发，副文案加「信号弱」，主文案原样保留（转向指令仍然是有效的下一步） */
    private fun repostStale(context: Context) {
        if (lastArrow == 0 || (lastMain.isBlank() && lastSub.isBlank())) return
        val sub = if (lastSub.contains(STALE_TAG)) lastSub else listOf(lastSub, STALE_TAG)
            .filter { it.isNotBlank() }.joinToString(" · ")
        post(context, "S|$lastMain|$sub|$lastArrow|${lastIcon != null}", lastArrow, lastMain, sub, lastIcon)
    }

    /** 结构化数据入口（高德 Link SDK） */
    internal fun sync(context: Context, guide: AmapLinkNav.Guide?) {
        // 鸿蒙没有 Flyme SystemUI：发了也只是一条普通通知，直接不介入
        if (RomCompat.isHarmonyOS) return
        val appCtx = context.applicationContext ?: context
        if (guide == null || guide.state != 1) {
            clear(appCtx)
            return
        }
        val lines = AmapLinkNav.lines(guide)
        val sub = overlaySubOf(guide)
        // 优先借高德自己的转向图（maneuverID → 高德 drawable），拿不到再退回自绘箭头
        val amapIcon = AmapIconProbe.iconFor(appCtx, guide.maneuverId)
        val arrow = arrowOf(guide.maneuverId)
        val segBucket = guide.segmentMeters?.div(10) ?: -1
        val remBucket = guide.remainSec?.div(10) ?: -1
        staleMarked = false
        // 用 Guide 自带的时间戳：Link 的旧快照被拿出来兜底时不会假装「刚更新」
        lastUpdateAt = guide.at.coerceAtMost(android.os.SystemClock.elapsedRealtime())
        val sig = "L|${guide.maneuverId}|$segBucket|$remBucket|${lines.first}|$sub|${amapIcon != null}"
        post(appCtx, sig, arrow, lines.first, sub, amapIcon)
    }

    /**
     * 卡片副文案：系统卡片宽度窄，长句会被截成「预计 13:47…」。
     * 这里用最短写法：距离 · 分钟 · 到达时刻。
     */
    private fun overlaySubOf(g: AmapLinkNav.Guide): String {
        val parts = ArrayList<String>(3)
        g.remainMeters?.let {
            parts.add(if (it >= 1000) String.format(java.util.Locale.US, "%.1fkm", it / 1000f) else "${it}m")
        }
        g.remainSec?.takeIf { it > 0 }?.let { parts.add("${(it + 59) / 60}分") }
        g.remainSec?.takeIf { it > 0 }?.let {
            val eta = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                .format(java.util.Date(System.currentTimeMillis() + it * 1000))
            parts.add("$eta 到")
        }
        return parts.joinToString(" · ").ifEmpty { g.nextRoad.ifEmpty { "高德地图 · 导航中" } }
    }

    /** 兜底：Link 没连上时用高德通知里的文案（转向箭头按文字猜） */
    fun syncLines(context: Context, line1: String, line2: String) {
        if (RomCompat.isHarmonyOS) return
        val appCtx = context.applicationContext ?: context
        if (line1.isBlank() && line2.isBlank()) {
            clear(appCtx)
            return
        }
        staleMarked = false
        // 通知文案能读到，说明高德刚发过一条，按新鲜数据算
        lastUpdateAt = android.os.SystemClock.elapsedRealtime()
        val sig = "N|$line1|$line2"
        post(appCtx, sig, arrowOfText(line1 + line2), line1, line2)
    }

    fun clear(context: Context) {
        if (!posted) {
            lastSig = ""
            return
        }
        posted = false
        lastSig = ""
        lastUpdateAt = 0L
        staleMarked = false
        lastArrow = 0
        lastMain = ""
        lastSub = ""
        lastIcon = null
        handler.removeCallbacks(watchdog)
        runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(NOTIFICATION_ID)
        }
    }

    fun isPosted(): Boolean = posted && !RomCompat.isHarmonyOS

    private fun post(
        context: Context,
        sig: String,
        arrow: Int,
        main: String,
        sub: String,
        amapIcon: Icon? = null
    ) {
        if (sig == lastSig && posted) return
        lastSig = sig
        lastArrow = arrow
        lastMain = main
        lastSub = sub
        lastIcon = amapIcon
        runCatching { ensureChannel(context) }

        val capsule = RemoteViews(context.packageName, R.layout.live_nav_capsule).apply {
            if (amapIcon != null) {
                runCatching { setImageViewIcon(R.id.nav_turn, amapIcon) }
                    .onFailure { setImageViewResource(R.id.nav_turn, arrow) }
            } else {
                setImageViewResource(R.id.nav_turn, arrow)
            }
            setTextViewText(R.id.nav_main, main)
            setTextViewText(R.id.nav_sub, sub)
        }

        // 展开态（下拉通知中心）用的是系统内部的实况大卡，第三方 extras 只驱动了收起态那条胶囊，
        // 所以这里把「标准通知视图」也塞进去：系统在展开时若拿不到原生实况卡，就会退回这条自定义视图。
        val expanded = RemoteViews(context.packageName, R.layout.live_nav_notify).apply {
            if (amapIcon != null) {
                runCatching { setImageViewIcon(R.id.notify_turn, amapIcon) }
                    .onFailure { setImageViewResource(R.id.notify_turn, arrow) }
            } else {
                setImageViewResource(R.id.notify_turn, arrow)
            }
            setTextViewText(R.id.notify_main, main)
            setTextViewText(R.id.notify_sub, sub)
        }

        // 展开态（实况卡片）的字段在**通知顶层** extras，不在 capsule Bundle 里 ——
        // 这是 vc261 卡住的原因：只喂了 capsuleContent，卡片在那里是空的。
        // 键名与实测口径来自 xuanshenikun-flycaps 的 protocol.md（Flyme 12 / 真机验证）。
        val launch = openAmap(context)
        val live = Bundle().apply {
            putBoolean("is_live", true)
            putInt("notification.live.operation", 1)
            // 1 = 标准卡片（文档实测值；媒体的 2 是带进度的媒体卡）
            putInt("notification.live.type", 1)
            putBoolean("notification.live.pinned", true)
            putString("notification.live.titleOverlay", main)
            putString("notification.live.contentOverlay", sub.ifBlank { "高德地图 · 导航中" })
            putParcelable(
                "notification.live.iconOverlay",
                amapIcon ?: Icon.createWithResource(context, arrow)
            )
            // 点胶囊/卡片跳高德
            putParcelable("notification.live.capsule.click_launch_pending_intent", launch)
            // 卡片右侧那个空进度圈其实是 LiveNotificationCircleProgressBar，
            // 没有进度可画时就是个空洞的圆。关掉它，卡片只剩箭头 + 两行字，干净很多。
            putBoolean("notification.live.feature.progressHide", true)
            // 归属改到高德：收起/展开动画按高德的胶囊走，而不是我们 App
            putString("notification.live.app.pkg.delegated", "com.autonavi.minimap")
            putBundle(
                "notification.live.capsule",
                Bundle().apply {
                    putInt("notification.live.capsuleStatus", 1)
                    // 1 = 标准条。媒体的 5 会把胶囊画成媒体样式（带播放控件语义）。
                    putInt("notification.live.capsuleType", 1)
                    putString("notification.live.capsuleContent", main)
                    // 实况左端的图标跟着「归属应用」走：这条实况 delegated 给高德，
                    // 就显示高德自己的图标（Icon.createWithResource 借用高德资源，不拷图）
                    putParcelable(
                        "notification.live.capsuleIcon",
                        appIconOf(context, DELEGATE_PKG) ?: blankIcon()
                    )
                    putInt("notification.live.capsuleBgColor", 0xFF0A0A0C.toInt())
                    putInt("notification.live.capsuleContentColor", 0xFFFFFFFF.toInt())
                    putParcelable("notification.live.capsule.content.remote.view", capsule)
                    // 实况大卡/展开态的标题位（Ark 用过 capsuleTitle）
                    putString("notification.live.capsuleTitle", "高德导航")
                    // 几个候选的展开视图键名：协议是私有的，系统认哪个用哪个，不认的直接忽略
                    putParcelable("notification.live.capsule.big.remote.view", expanded)
                    putParcelable("notification.live.expand.content.remote.view", expanded)
                    putParcelable("notification.live.capsule.expanded.remote.view", expanded)
                }
            )
        }

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_blank)
            .setContentTitle(main)
            .setContentText(sub)
            .setContentIntent(launch)
            .setShowWhen(false)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(expanded)
            .setCustomBigContentView(expanded)
            .addExtras(live)

        val ok = runCatching {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(NOTIFICATION_ID, builder.build())
        }.onFailure { Log.d(TAG, "live nav post failed: ${it.message}") }.isSuccess
        posted = ok
        if (ok) {
            handler.removeCallbacks(watchdog)
            appCtx = context.applicationContext ?: context
            handler.removeCallbacks(watchdog)
            handler.postDelayed(watchdog, 5_000L)
        }
        Log.d(TAG, "live nav capsule ok=$ok content=$main / $sub")
    }

    /** 借用指定应用的启动图标（Icon.createWithResource(pkg, resId)，不拷图） */
    private fun appIconOf(context: Context, pkg: String): Icon? {
        cachedAppIcon?.let { return it }
        val icon = runCatching {
            val ai = context.packageManager.getApplicationInfo(pkg, 0)
            Icon.createWithResource(ai.packageName, ai.icon)
        }.getOrNull()
        if (icon != null) cachedAppIcon = icon
        return icon
    }

    /** 1×1 全透明图标：应用图标拿不到时兜底，别退回本模块的小蓝图 */
    private fun blankIcon(): Icon {
        return Icon.createWithBitmap(
            android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        )
    }

    private fun openAmap(context: Context): PendingIntent {
        val launch = runCatching {
            context.packageManager.getLaunchIntentForPackage("com.autonavi.minimap")
        }.getOrNull()?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context,
            11,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 转向编号 → 箭头：和 AmapLinkNav 的 maneuver 映射同一套 */
    private fun arrowOf(maneuverId: Int?): Int = when (maneuverId) {
        2 -> R.drawable.ic_turn_left
        3 -> R.drawable.ic_turn_right
        4 -> R.drawable.ic_turn_slight_left
        5 -> R.drawable.ic_turn_slight_right
        6, 7 -> R.drawable.ic_turn_slight_left
        8, 19 -> R.drawable.ic_turn_uturn
        9 -> R.drawable.ic_turn_straight
        11, 12 -> R.drawable.ic_turn_slight_right
        else -> R.drawable.ic_turn_straight
    }

    /** 没有结构化数据时，用文案里的转向词猜箭头 */
    private fun arrowOfText(text: String): Int = when {
        text.contains("左前方") -> R.drawable.ic_turn_slight_left
        text.contains("右前方") -> R.drawable.ic_turn_slight_right
        text.contains("左转") || text.contains("向左") -> R.drawable.ic_turn_left
        text.contains("右转") || text.contains("向右") -> R.drawable.ic_turn_right
        text.contains("掉头") -> R.drawable.ic_turn_uturn
        text.contains("环岛") -> R.drawable.ic_turn_slight_right
        else -> R.drawable.ic_turn_straight
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "导航实况通知", NotificationManager.IMPORTANCE_LOW).apply {
                description = "把高德导航的转向与剩余信息交给 Flyme 实况通知画成胶囊"
                setShowBadge(false)
                setSound(null, null)
            }
        )
    }
}
