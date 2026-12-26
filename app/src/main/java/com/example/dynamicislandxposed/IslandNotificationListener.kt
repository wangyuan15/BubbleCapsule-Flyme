package com.example.dynamicislandxposed

import kotlin.math.roundToInt

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.content.ComponentName
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState

/**
 * App 进程内的通知监听：不需要 Xposed 也能拿到系统通知，
 * 作为灵动岛最可靠的触发来源（Xposed hook 只作为附加来源）。
 *
 * 需要在系统设置里授予「通知使用权」。
 */
class IslandNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "DynamicIsland"

        @Volatile
        private var instance: IslandNotificationListener? = null

        /**
         * 撤掉通知栏里那条原通知（开关打开时才做）。
         * 走的是 NotificationListenerService.cancelNotification，需要通知使用权，不需要 root。
         */
        fun cancelFrom(context: Context, key: String): Boolean {
            if (key.isBlank()) return false
            if (!IslandPrefs.load(context).clearNotifOnDismiss) return false
            val svc = instance ?: run {
                record("撤通知跳过：监听器没连着")
                return false
            }
            val sbn0 = runCatching { svc.activeNotifications?.firstOrNull { it.key == key } }.getOrNull()
            // Android 的 key 是 pkg|id|tag|userId：包名在第 0 段。
            // 旧代码把第 1 段（其实是个数字 id）当包名、第 3 段（userId）当 tag，
            // 补撤那两路等于拿错的 tag/id 一直白撤 —— 这里只认 sbn 自己的真值
            val pkg = sbn0?.packageName ?: key.substringBefore("|").takeIf { it.isNotBlank() } ?: return false
            val tag = sbn0?.tag
            val id = sbn0?.id ?: key.split("|").getOrNull(1)?.toIntOrNull() ?: 0
            val ongoing = sbn0 != null &&
                (sbn0.notification.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0
            val clearable = sbn0?.isClearable ?: true
            val groupKey = sbn0?.groupKey
            // 撤掉后又被推送服务重推 vs 根本撤不掉：只有 postTime 能区分。
            // 前者要「压制重推」，后者只能换路子（root / 放弃），别混成一句「撤不掉」
            val basePost = sbn0?.postTime ?: 0L
            var fired = 0

            fun findNow(): android.service.notification.StatusBarNotification? = runCatching {
                svc.activeNotifications?.firstOrNull { it.key == key }
            }.getOrNull()

            fun kill(round: String) {
                fired++
                // ① key ② 发件包+tag+id ③ 同组summary（有的推送是「子条撤了、组头还挂着」）
                runCatching { svc.cancelNotification(key) }
                runCatching { svc.cancelNotification(pkg, tag, id) }
                if (groupKey != null) runCatching { svc.cancelNotification(groupKey) }
                record(
                    "撤通知[$round] key=$key 包=$pkg tag=$tag id=$id 组=${groupKey ?: "-"} " +
                        "常驻=$ongoing 可清=$clearable"
                )
            }

            kill("首次")
            lastCancelInfo = "撤中 包=$pkg 常驻=$ongoing 可清=$clearable"
            // cancelNotification 对不存在/没权限/常驻条目是静默空操作，只能回查。
            // 三次复查：还在就补撤，最后一次仍活着就明确写「撤不掉」，别再假装成功
            longArrayOf(300L, 900L, 2200L).forEachIndexed { i, ms ->
                svc.uiHandler.postDelayed({
                    val now = findNow()
                    if (now == null) {
                        lastCancelInfo = "已消失(${ms}ms复查) 包=$pkg 撤${fired}次"
                        record("撤通知复查[$ms ms]：已从通知栏消失")
                        return@postDelayed
                    }
                    val reposted = basePost != 0L && now.postTime != basePost
                    if (reposted && i >= 1) {
                        // 撤掉后又被重推：postTime 会变。再撤一次也没用，得靠短时压制
                        lastCancelInfo = "重发(postTime 变了) 包=$pkg 撤${fired}次 组=${groupKey != null}"
                        record("撤通知复查[$ms ms]：撤掉后同 key 又被重推（postTime=$basePost→${now.postTime}）")
                        kill("重发再撤")
                        return@postDelayed
                    }
                    if (i < 2) {
                        kill("补撤${i + 1}")
                        lastCancelInfo = "仍在→补撤${i + 1} 包=$pkg 常驻=$ongoing 可清=$clearable"
                    } else {
                        lastCancelInfo = "仍在(撤不掉) 包=$pkg 常驻=$ongoing 可清=$clearable 组=${groupKey != null}"
                        record("撤通知失败：三次复查都还在且 postTime 没变，可能常驻/不可清/系统不允许第三方撤")
                    }
                }, ms)
            }
            return true
        }

        /** 诊断用：监听器是否真的连着，最近一条通知走到了哪一步 */
        @Volatile
        var connected = false
            private set

        @Volatile
        var lastEvent = "（还没有收到通知）"
            private set

        /** 最近一次撤通知的结果（诊断用一句话） */
        @Volatile
        var lastCancelInfo: String = "（还没撤过）"
            private set

        fun debugInfo(): String = lastEvent

        /**
         * 通知还在系统里时，把它**活的** PendingIntent 取回来。
         * 收纳队列落盘时不存 PendingIntent（不能序列化），服务重启后点收纳胶囊就只能靠包名硬拉，
         * Flyme 的小窗多数不认这种拉法。这里按通知 key / 包名去 NLS 的活动通知里捡回来。
         */
        fun livePending(key: String, pkg: String): android.app.PendingIntent? {
            val svc = instance ?: return null
            val list = runCatching { svc.activeNotifications }.getOrNull() ?: return null
            if (key.isNotEmpty()) {
                list.firstOrNull { it.key == key }?.let { sbn ->
                    sbn.notification?.contentIntent?.let { return it }
                }
            }
            return list.filter { it.packageName == pkg }
                .maxByOrNull { it.postTime }
                ?.notification?.contentIntent
        }

        /**
         * 诊断要「此刻」是谁在占实况位：把监听器手里的活动通知重新过一遍再出文字。
         * 只读 [LiveReserve] 的缓存不够 —— 缓存只在通知变化时刷新，开诊断页时可能已经过期。
         */
        /** 实况字段全量 dump（识别不到实况时看这个，别猜键名） */
        fun liveDumpText(context: Context): String {
            val svc = instance ?: return "监听器没连着"
            val list = runCatching { svc.activeNotifications }.getOrNull()
                ?: return "活动通知读不到"
            return LiveReserve.dumpActive(list)
        }

        fun liveDiagText(context: Context): String {
            val svc = instance
                ?: return "监听器没连着（只能看缓存）｜${LiveReserve.diagText()}"
            val list = runCatching { svc.activeNotifications }.getOrNull()
                ?: return "活动通知读不到（只能看缓存）｜${LiveReserve.diagText()}"
            runCatching { LiveReserve.refresh(context, list) }
            runCatching { LiveReserve.sampleInsets(context) }
            return LiveReserve.diagText()
        }

        fun record(message: String) {
            lastEvent = "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())} $message"
        }

        /**
         * 系统里现在有没有别的应用在真正播放。
         * 「播放器收在花里」这个状态必须靠它校验：只靠一个布尔值，音乐会停下来很久花还在。
         */
        fun anyPlaying(): Boolean = runCatching {
            val svc = instance ?: return false
            val mgr = svc.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            mgr.getActiveSessions(ComponentName(svc, IslandNotificationListener::class.java))
                .any { it.packageName != svc.packageName && svc.isPlaying(it) }
        }.getOrDefault(false)

        /** 某个应用的渠道重要性：0=已关闭，被关掉的渠道发来的通知会被系统直接撤掉（reason=10） */
        fun channelSummary(pkg: String): List<String> {
            val service = instance ?: return emptyList()
            return runCatching {
                service.getNotificationChannels(pkg, android.os.Process.myUserHandle()).orEmpty().map { ch ->
                    val level = when (ch.importance) {
                        0 -> "已关闭"
                        1, 2 -> "低"
                        3 -> "默认"
                        4 -> "高"
                        5 -> "紧急"
                        else -> ch.importance.toString()
                    }
                    "${ch.id}=$level"
                }
            }.getOrDefault(emptyList())
        }

        /** 点花朵展开收纳面板时调用：只有真在播才把音乐岛重新显示到置顶位。
         *  暂停/停止时点花不该把音乐岛拉出来 —— 那种「点了花冒出一条暂停的胶囊」没有意义 */
        fun ensureMediaVisible(): Boolean {
            val svc = instance ?: return false
            return runCatching { svc.restoreMediaIfPlaying(allowPaused = false) }.getOrDefault(false)
        }

        /** 音乐岛窗口是否已展开：展开时新消息并入同一个窗口，不再另开消息胶囊 */
        fun mediaCapsuleVisible(): Boolean {
            val svc = instance ?: return false
            return svc.mediaIsland?.hasWindow() == true
        }

        /**
         * dev-961：App 自判兜底（宿主信号没到时）—— 有没有「视频名单里的 App」的会话正在播？
         * 返回包名，没有返回 null。权限同 getActiveSessions（通知使用权，本类就是监听器）。
         * 不依赖 NotificationListenerService 连没连上：静态查一次即可。
         */
        fun playingVideoSessionPackage(context: Context): String? = runCatching {
            val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val sessions = mgr.getActiveSessions(
                ComponentName(context, IslandNotificationListener::class.java)
            )
            sessions.firstOrNull { c ->
                c.packageName != context.packageName &&
                    GameGuard.isVideoPackage(context, c.packageName, null) &&
                    isPlayingState(c.playbackState?.state)
            }?.packageName
        }.getOrNull()

        /** 和实例里 isPlaying 同一口径：PLAYING / BUFFERING / CONNECTING */
        private fun isPlayingState(state: Int?): Boolean {
            val s = state ?: PlaybackState.STATE_NONE
            return s == PlaybackState.STATE_PLAYING ||
                s == PlaybackState.STATE_BUFFERING ||
                s == PlaybackState.STATE_CONNECTING
        }

        /** 点掉/换下一条时收起大胶囊面板里的消息行（监听器没连上也要能找到服务建的面板） */
        fun hideMessageOnMedia() {
            BigCapsulePanelHost.peek()?.hideMessage()
        }

        /**
         * 把新消息送进大胶囊面板：有音乐时排在音乐下面，没有音乐时消息自己开一扇
         * 只含消息行的面板；两者共用同一套 rootStack。监听器没起来才返回 false。
         */
        fun showMessageOnMedia(
            message: IslandMessage,
            count: Int,
            durationMs: Long,
            onTap: () -> Unit
        ): Boolean {
            val svc = instance ?: return false
            val island = BigCapsulePanelHost.obtain(svc)
            val snapshot = IslandPrefs.load(svc)
            return if (island.hasWindow()) {
                island.showMessage(message, count, onTap, durationMs)
            } else {
                island.showMessageOnly(message, count, onTap, durationMs, snapshot)
            }
        }

        /** 供主界面「通知诊断」使用：当前系统里还活着的通知 */
        fun activeSummary(): List<String> {
            val service = instance ?: return emptyList()
            return runCatching {
                service.activeNotifications.orEmpty().map { sbn ->
                    val title = sbn.notification?.extras
                        ?.getCharSequence(android.app.Notification.EXTRA_TITLE)
                        ?.toString().orEmpty()
                    "${sbn.packageName} · $title"
                }
            }.getOrDefault(emptyList())
        }
    }

    /**
     * 大胶囊实例永远从进程级唯一持有者现取，不在监听器里另存一份。
     * 承载切换 / 建窗失败重建会调用 BigCapsulePanelHost.reset() 换掉实例；
     * 旧缓存继续拿来 show() 就会画在一扇已被销毁的旧实例上，而诊断读的是新实例
     * （表现为：大胶囊入场日志齐全，但「大胶囊面板：无窗口」、实况落位报“没有窗参”）。
     */
    private val mediaIsland: MediaIslandView?
        get() = BigCapsulePanelHost.peek()

    // ---- 通话行（大胶囊） ----
    private var currentCallKey: String? = null

    // ---- 下载行（大胶囊） ----
    private val downloadHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var downloadTick: Runnable? = null
    private var downloadKey: String? = null
    /** 当前挂在「导航行」上的通知 key（同一条重发只更新文案，不重弹） */
    private var currentNavKey: String? = null
    /** 导航行的点击动作：Link 结构化数据刷新时沿用同一条通知的跳转 */
    private var navOpenAction: (() -> Unit)? = null
    /** 高德 Link 结构化数据是否正在给导航行供数（true 时通知只做兜底） */
    private var navLinkLive = false
    private var downloadPkg: String = ""
    private var downloadPct = -1
    private var downloadBytes = -1L
    private var downloadSpeed = -1L
    private var downloadGoneTicks = 0
    /** 上一帧的两行文案 + 百分比签名：百分比没变但速度/剩余时间变了也要刷新 */
    private var downloadLineSig = ""
    // 文案防倒退：新文案只是旧文案的前缀（变短）时不覆盖，免得标题闪成空
    private var downloadLine1Last = ""
    /** 纯速率状态通知的上次弹出时刻（pkg -> elapsedRealtime） */
    private val telemetryAt = HashMap<String, Long>()
    private val RATE_HITS = Regex("\\d+(?:\\.\\d+)?\\s*[KMGT]?B/s", RegexOption.IGNORE_CASE)
    private var downloadLine2Last = ""

    /** 用户自己横滑取消掉的那条下载：同 key 不再弹回来，直到它变成完成/消失 */
    private val dismissedDownloads = HashSet<String>()
    /** 已经「完成转消息」的那条下载：同 key 再刷新也不重复弹消息 */
    private val completedDownloads = HashSet<String>()

    private var lastKey: String? = null
    private var lastKeyAt = 0L

    /** 同一条通知（同一个 key）反复刷同样的正文时不再重复弹，避免「一直占用」 */
    private val recentByNotificationKey = HashMap<String, String>()
    /** 标题+正文 → 最近是谁发的（包名, 时间）：丢弃「真实应用已发过、推送服务又转一份」的副本 */
    private val recentContentPoster = HashMap<String, Pair<String, Long>>()

    private var configHook: (() -> Unit)? = null

    private fun registerConfigReceiver() {
        if (configHook != null) return
        // dev-853：改为进程内回调。CONFIG 广播现在只发 SystemUI 宿主（见 IslandBridge.updateConfig），
        // 本进程不再注册 ACTION_CONFIG 接收器（同一条大广播投回自己会撑爆 binder 异步缓冲）
        val h: () -> Unit = {
            val snapshot = IslandPrefs.load(this@IslandNotificationListener)
            CapsuleSwipe.animationsEnabled = snapshot.animationsEnabled
            mediaIsland?.applySnapshot(snapshot)
        }
        configHook = h
        runCatching { IslandBridge.addLocalConfigHook(h) }
    }

    override fun onCreate() {
        super.onCreate()
        registerConfigReceiver()
        registerSessionWatcher()
        AmapLinkNav.onUpdate = { guide -> onAmapLinkGuide(guide) }
        runCatching { LiveMediaCapsule.clear(this) }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        connected = true
        // 每次连上都记时刻：系统会在连上后把「当前所有活通知」重放一遍
        connectedWallAt = System.currentTimeMillis()
        // 重连时先自己把队列读回来：服务要等 startService 才 onCreate，
        // 而监听器往往先一步被系统叫醒，这时候队列还是空的 —— 下面「有消息就别让音乐抢镜」
        // 和花朵角标都会判成 0。restore() 里已有内容时直接返回，重复调用无副作用。
        runCatching { IslandInbox.restore(this) }
        // dev-927：旧版本可能把 VPN 常驻状态通知误收进收纳队列，连上后先清一次残留胶囊
        runCatching { purgeVpnInboxOnConnect() }
        record("监听器已连接")
        refreshLiveReserve()
        if (sessionWatcher == null) registerSessionWatcher()
        startPolling()
        // 监听器连上说明 App 进程活着：顺手把配置补给宿主一份
        runCatching { IslandBridge.updateConfig(this, IslandPrefs.load(this)) }
        Log.d(TAG, "listener connected")
    }

    override fun onListenerDisconnected() {
        instance = null
        connected = false
        polling = false
        pollHandler.removeCallbacks(pollRunnable)
        // 断开时把会话回调一并解绑：以前只停轮询，控制器回调还挂着，
        // 断开期间收到一条 onPlaybackStateChanged 就会照旧去建窗/刷新，
        // 表现就是「胶囊盒已经没了，过一会儿又在别处冒出来一朵」。
        unwatchAll()
        record("监听器已断开")
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        configHook?.let { h -> runCatching { IslandBridge.removeLocalConfigHook(h) } }
        configHook = null
        unregisterSessionWatcher()
        unwatchAll()
        AmapLinkNav.onUpdate = null
        AmapLinkNav.stop()
        LiveNavCapsule.clear(this)
        // 统一走持有者销毁并清空引用，避免 BigCapsulePanelHost.peek() 留下已销毁旧实例
        BigCapsulePanelHost.reset()
        instance = null
        super.onDestroy()
    }

    /**
     * 导航通知被撤之后到底撤不撤实况，分三种情况：
     *  - 通知又回来了（先撤再发）→ 什么都不做；
     *  - 通知没了但 Link 还在导航中 → 实况保留，1 分钟后再看一次
     *    （地铁、隧道里通知常被系统合并或清掉，一撤就再也回不来）；
     *  - 通知和 Link 都没了 → 才撤卡并解绑。
     */
    private fun confirmNavStillGone(removedKey: String) {
        val alive = runCatching { activeNotifications }.getOrNull()
            ?.any { "${it.packageName}|${it.key}" == removedKey } == true
        if (alive || currentNavKey != removedKey) return
        if (AmapLinkNav.current() != null) {
            record("导航通知被撤，但 Link 仍在导航，实况保留")
            uiHandler.postDelayed({ confirmNavStillGone(removedKey) }, 60_000L)
            return
        }
        LiveNavCapsule.clear(this)
        AmapLinkNav.stop()
        currentNavKey = null
        navLinkLive = false
        record("高德导航通知被撤且 Link 已断，实况胶囊撤掉")
        refreshLiveReserve()
    }

    private fun stillActive(sbn: StatusBarNotification): Boolean = runCatching {
        activeNotifications.orEmpty().any { it.key == sbn.key && it.id == sbn.id }
    }.getOrDefault(false)

    override fun onNotificationRemoved(sbn: StatusBarNotification?, rankingMap: RankingMap?, reason: Int) {
        Log.d(TAG, "notification removed: ${sbn?.packageName} reason=$reason")
        // 实况被撤 → 自绘胶囊要把让位收回来（800ms 确认之前先按当前状态算一次，
        // 「先撤再发」的话下一次 posted 会再刷回去，不会抖）
        refreshLiveReserve()
        val pkg = sbn?.packageName ?: return
        // 电话挂断/对方取消后通知会消失：同一条通话通知撤掉就把通话行收起来。
        // 延迟 800ms 再确认，是因为很多机「先撤再发」（响铃→接通会换 key），
        // 立刻收会把刚接通的通话行抹掉。
        val removedKey = sbn?.let { "$pkg|${it.key}" }
        removedKey?.let { dismissedDownloads.remove(it) }
        if (removedKey != null && removedKey == currentNavKey) {
            uiHandler.postDelayed({ confirmNavStillGone(removedKey) }, 800L)
        }
        if (removedKey != null && removedKey == currentCallKey) {
            uiHandler.postDelayed({
                val alive = runCatching { activeNotifications }.getOrNull()
                    ?.any { "${it.packageName}|${it.key}" == removedKey } == true
                if (!alive && currentCallKey == removedKey) {
                    mediaIsland?.hideCall("通知被撤")
                    currentCallKey = null
                }
            }, 800L)
        }

        // VPN / 代理：常驻通知被撤 = 断开连接。很多 VPN「先撤再发」刷新同一条，
        // 1.5 秒内又回来就不算断开，避免连着的时候闪一次「已断开」。
        // dev-927：即使旧版本没登记过 vpnSignature，VPN 包名被撤也要走这条确认，
        // 否则之前在收纳队列里的旧 VPN 胶囊永远清不掉。
        val vpnKey = sbn?.key.orEmpty()
        val vpnRemoved = (vpnKey.isNotEmpty() && vpnSignature.containsKey(vpnKey)) ||
            IslandInbox.isVpnLikePkg(pkg)
        if (vpnRemoved) {
            val trackKey = vpnKey.ifEmpty { "pkg:$pkg" }
            val stamp = SystemClock.elapsedRealtime()
            vpnGoneAt[trackKey] = stamp
            uiHandler.postDelayed({
                if (vpnGoneAt[trackKey] == stamp) {
                    vpnGoneAt.remove(trackKey)
                    if (vpnKey.isNotEmpty()) {
                        vpnSignature.remove(vpnKey)
                        vpnDisplaySignature.remove(vpnKey)
                    }
                    // 先撤再发且新通知仍处于连接中：不误收刚挂回去的状态行
                    if (activeVpnConnected(pkg)) return@postDelayed
                    val label = runCatching {
                        val pm = packageManager
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault(pkg)
                    runCatching {
                        startService(
                            Intent(this, IslandOverlayService::class.java).apply {
                                action = IslandOverlayService.ACTION_VPN_GONE
                                putExtra(IslandOverlayService.EXTRA_PKG, pkg)
                                putExtra(IslandOverlayService.EXTRA_TITLE, label)
                            }
                        )
                    }
                    record("$pkg VPN 断开，收掉状态行并清理收纳残留")
                }
            }, 1500L)
        }

        // 只做一件事：如果是音乐通知被撤，把音乐岛收掉。消息收纳一律不动——
        // 微信/QQ 大量「先撤再发」刷新同一条通知，一删就会把刚收进来的消息抹掉，
        // 表现就是「闪两下就没了」。收纳条目只在用户点大胶囊或滑走时才清。
        val why = when (reason) {
            1 -> "用户点了"
            2 -> "应用主动撤"
            3 -> "全部清空"
            8, 9 -> "应用撤自己（先撤再发）"
            10 -> "渠道被禁用（通知渠道 importance=none）"
            11 -> "被延后/收纳"
            12 -> "超时"
            15, 16 -> "分组摘要被合并"
            else -> "其它"
        }
        record("移除 $pkg reason=$reason（$why）")

        val notification = sbn.notification
        if (notification != null && MediaIslandView.isMedia(notification)) {
            // 番茄畅听/QQ 音乐会「先撤通知再发」，只要会话还在播就别把音乐岛收掉。
            // 通话在屏时更不能收：来电会让音乐变暂停（pkgPlaying=false），
            // 这时播放器若撤掉通知，暂停态的音乐岛必须留在台上和通话胶囊并排，
            // 等挂断后系统恢复播放再由 PLAYING 回调接回来。
            val callBusy = mediaIsland?.isCallShowing() == true
            if (callBusy) {
                record("音乐暂停但通话在屏，保留暂停态音乐岛（$pkg）")
            } else if (mediaIsland?.matchesPkg(pkg) == true && !pkgPlaying(pkg)) {
                mediaIsland?.dismissFor(pkg)
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        // 留一份原通知对象：RemoteInput / Action 不能落盘也不能跨进程，
        // 用户点「回复」时只认这一份（先撤再发很常见，所以 removed 时不做清理，靠 8 条上限淘汰）
        runCatching { IslandReply.remember(sbn.key, sbn.notification) }
        runCatching { handle(sbn) }.onFailure { Log.d(TAG, "listener handle failed: ${it.message}") }
        refreshLiveReserve()
    }

    /** 数一下状态栏上画着几条实况，交给自绘胶囊让位（自己发的实况不会回调 posted，也在各处手动补一次） */
    private fun refreshLiveReserve() {
        runCatching { LiveReserve.refresh(this, activeNotifications) }
        // 实况条数变了才需要重采：状态栏高度就是「实况真占了多少」的实测值
        runCatching { LiveReserve.sampleInsets(this) }
    }

    // ---------------------------------------------------------------- 媒体会话判定

    /** 本次连上的墙钟时刻（0=还没连过） */
    private var connectedWallAt = 0L

    /** 重连后的重放窗口：系统把活通知重放完通常只要几百毫秒，3 秒足够覆盖 */
    private val REPLAY_WINDOW_MS = 3000L

    /** 判定余量：postTime 比连接时刻早这么多，才可能是「旧通知」 */
    private val REPLAY_SLACK_MS = 800L

    /**
     * 监听器（重新）连上时，系统会为**当前所有活着的通知**回调一遍 onNotificationPosted ——
     * 它们不是新消息，只是「重连重放」。实测：进程重建后 40ms 就弹了一条旧闹钟胶囊，
     * 而那条早就收在队列里了（日志里 RESTORE 8 条之后紧接着 STAGE 建窗 ×1）。
     *
     * 判据三条同时成立才算重放：在重放窗口内 + postTime 早于本次连接 + 队列里已经有它。
     * 第三条是为了不吞「断线期间积压、但还没收进队列」的真实消息。
     */
    private fun isReplayAfterConnect(pkg: String, sbn: StatusBarNotification): Boolean {
        if (connectedWallAt <= 0L) return false
        val since = System.currentTimeMillis() - connectedWallAt
        if (since < 0L || since > REPLAY_WINDOW_MS) return false
        if (sbn.postTime >= connectedWallAt - REPLAY_SLACK_MS) return false
        val ex = sbn.notification?.extras
        val t = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val b = ex?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        return IslandInbox.contains(pkg, t, b)
    }

    private var mediaPkgs: Set<String> = emptySet()
    private var mediaCheckedAt = 0L

    /** 包名 → 上次记过的实况描述；用来给实况诊断去重（导航类每秒都在更新） */
    private val liveSeen = HashMap<String, String>()

    /**
     * 用 MediaSessionManager 的活跃会话判断这个包是不是在放歌。
     * 比只看通知模板可靠：Meizu 音乐等不写 MediaStyle 模板的播放器也能认出来；
     * 微信/QQ 没有活跃会话，就不会被误判成音乐。
     */
    /** MediaSession 全局监听（方案 A）：不依赖通知，只跟系统活跃会话对齐 */
    private var sessionWatcher: MediaSessionManager.OnActiveSessionsChangedListener? = null

    private fun registerSessionWatcher() {
        // 重复注册会让同一份会话变化回调两遍，进而重复建窗/重复弹胶囊
        if (sessionWatcher != null) return
        runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val comp = ComponentName(this, IslandNotificationListener::class.java)
            val watcher = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
                handleActiveSessions(controllers.orEmpty())
            }
            sessionWatcher = watcher
            mgr.addOnActiveSessionsChangedListener(watcher, comp, null)
            runCatching { mgr.getActiveSessions(comp) }.getOrNull()?.let { handleActiveSessions(it) }
        }.onFailure { Log.d(TAG, "session watcher failed: ${it.message}") }
    }

    private fun unregisterSessionWatcher() {
        val w = sessionWatcher ?: return
        sessionWatcher = null
        runCatching {
            (getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager)
                .removeOnActiveSessionsChangedListener(w)
        }
    }

    private fun restoreMediaIfPlaying(allowPaused: Boolean = false): Boolean {
        val sessions = runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            mgr.getActiveSessions(ComponentName(this, IslandNotificationListener::class.java))
        }.onFailure {
            record("点花：取播放器会话失败 ${it.javaClass.simpleName}:${it.message.orEmpty().take(50)}")
        }.getOrNull().orEmpty().filter { it.packageName != packageName }
        // 用户点花就是想看到播放器：暂停着也该放回来，所以优先在播的，其次任何还活着的会话
        val ctrl: MediaController = sessions.firstOrNull { isPlaying(it) }
            ?: (if (allowPaused) sessions.firstOrNull() else null)
            ?: run {
                // 以前这里直接 return false，诊断里就写成「也没有播放器会话」，
                // 实际会话还在、只是暂停——很容易误判成链路断了。
                if (sessions.isNotEmpty()) {
                    record("点花：${sessions.first().packageName} 会话在但暂停，按口径不展开音乐岛")
                }
                IslandTapDiag.recordEvent(
                    this, "SHOW", "音乐盘", "监听器",
                    "点花未展开播放器：sessions=${sessions.joinToString { it.packageName }.ifBlank { "无" }}"
                )
                return false
            }
        val island = BigCapsulePanelHost.obtain(this)
        // 用户点了花朵就是明确要看到音乐岛：强制展开，不受「收在花里」「已划走」影响
        val snapshot = IslandPrefs.load(this)
        // 现查一次这个播放器的通知：标题、歌词、封面基本都在里面，比缓存的更新
        val notif = freshNotification(ctrl.packageName)
        val ok = runCatching {
            island.showBest(ctrl, notif, ctrl.packageName, snapshot, force = true)
        }.onFailure {
            record("点花：音乐岛展开异常 ${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}")
            runCatching {
                IslandTapDiag.recordEvent(
                    this, "RENDER", "大胶囊面板", "MediaIslandView",
                    "点花展开异常：${it.javaClass.simpleName}:${it.message.orEmpty().take(60)}"
                )
            }
        }.getOrDefault(false)
        if (!ok) {
            record("点花后音乐岛仍未能显示（建窗失败？）")
            IslandTapDiag.recordEvent(
                this, "SHOW", "音乐盘", "监听器",
                "点花展开播放器失败 pkg=${ctrl.packageName} 有通知=${notif != null} sessions=${sessions.joinToString { it.packageName }}"
            )
        }
        runCatching { island.bindIfPossible(ctrl) }
        return ok
    }

    /** 现查某包还没被撤掉的媒体通知（优先 MediaStyle / transport） */
    private fun freshNotification(pkg: String): Notification? = runCatching {
        val list = activeNotifications.orEmpty().filter { it.packageName == pkg }
        val media = list.firstOrNull { sbn ->
            sbn.notification?.let { MediaIslandView.isMedia(it) } == true
        }
        val any = list.firstOrNull { sbn ->
            val e = sbn.notification?.extras
            !e?.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank()
        }
        (media ?: any)?.notification
    }.getOrNull()

    private fun liveMediaOn(): Boolean = IslandPrefs.liveMedia(this)

    private fun handleActiveSessions(controllers: List<MediaController>) {
        if (!IslandPrefs.moduleEnabled(this)) {
            mediaIsland?.currentPackage()?.let { mediaIsland?.dismissFor(it) }
            return
        }
        watchControllers(controllers)
        // 音乐固定自绘，不再走系统实况（用户口径：音乐走我们自己的，高德走实况）。
        // 这里顺手把历史残留的实况音乐通知收掉，避免状态栏再留一条空白卡。
        runCatching { LiveMediaCapsule.clear(this) }
        val snapshot = IslandPrefs.load(this)
        val current = mediaIsland?.currentPackage()
        val others = controllers.filter { it.packageName != packageName }
        val playing = others.firstOrNull { isPlaying(it) }
        // dev-960：横屏游戏 / 横屏视频守护期间不自动弹音乐岛。
        // 守护口径是「整套收起」；视频场景只放行「新消息大胶囊 30% 透明」（dev-32）。
        // 以前这里没有门：视频 App 自己的 MediaSession（B 站等）在播就被当成音乐在播 →
        // showFromSession → ensureWindow 的 dim 分支放行 → 视频顶上多一块 30% 半透音乐胶囊。
        // 用户主动点花走 restoreMediaIfPlaying（force），不经过这里，照常能展开。
        if (GameGuard.isSuppressed()) {
            record("横屏守护中，音乐盘不自动弹")
            return
        }
        // 没有任何会话在播、队列也空：花没有存在理由。
        // 之前只判 active==null，可暂停的会话仍然在活跃列表里，于是「队列 0 条 + 暂停」
        // 会一直留一朵唱片花（截图里那种）。
        if (playing == null) {
            // 没有会话在播（暂停/停止）：花上的唱片盘必须撤掉。
            // 队列还有消息时花留着，但只以「图标环 + 角标」的形态存在。
            // 口径：暂停态一律不自动弹——这里只刷新已经在屏上的窗口，绝不再新建。
            DockBus.clearMediaDock(this)
            DockBus.setBadge(IslandInbox.size)
            if (IslandInbox.size == 0) {
                current?.let { mediaIsland?.dismissFor(it) }
                return
            }
            if (current != null && mediaIsland?.isShowing(current) == true) {
                others.firstOrNull { it.packageName == current }?.let {
                    mediaIsland?.refreshFromSession(it)
                }
            }
            return
        }
        val active = playing
        if (active.packageName == current) {
            // 窗口还在就只刷状态；被左右滑「暂停+关闭」之后窗口没了，要重新建出来
            if (mediaIsland?.isShowing(active.packageName) == true) {
                mediaIsland?.refreshFromSession(active)
            } else if (mediaIsland?.isDismissed(active.packageName) != true) {
                mediaIsland?.showFromSession(active, active.packageName, snapshot)
            }
            return
        }
        if (mediaIsland?.isDismissed(active.packageName) == true) return
        // 冷启动 / 进程重建后，监听器一连上就会收到「有会话在播」，于是抢在消息前面弹一次音乐盘：
        // 用户看到的是「消息胶囊在屏，音乐盘又弹了一遍，整组计时被重置」。
        // 队列里已经有消息时，音乐盘这一次不抢镜 —— 用户点花时会照常把播放器展开（走 force 通路）。
        if (current == null && IslandInbox.size > 0) {
            record("会话监听：${active.packageName} 在播，但队列有 ${IslandInbox.size} 条消息，音乐盘不抢镜")
            IslandTapDiag.recordEvent(
                this, "SHOW", "音乐盘", "会话监听",
                "${active.packageName} 在播但队列有 ${IslandInbox.size} 条消息，冷启动不抢弹"
            )
            return
        }
        val island = BigCapsulePanelHost.obtain(this)
        record("会话监听：${active.packageName} 活跃")
        island.showFromSession(active, active.packageName, snapshot)
    }

    /** 会话是不是在播（含缓冲/连接/切歌过渡态；过渡态不触发暂停即收） */
    private fun isPlaying(controller: MediaController): Boolean {
        val state = controller.playbackState?.state ?: PlaybackState.STATE_NONE
        return state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_CONNECTING ||
            state == PlaybackState.STATE_SKIPPING_TO_NEXT ||
            state == PlaybackState.STATE_SKIPPING_TO_PREVIOUS ||
            state == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM
    }

    /** 包名 → 已挂上回调的控制器；会话状态一变就立刻重算，不再等轮询 */
    private val watched = HashMap<String, Pair<MediaController, MediaController.Callback>>()

    private fun watchControllers(controllers: List<MediaController>) {
        // 先把已经不在活跃列表里的控制器摘掉：会话销毁后旧回调仍会来，
        // 而它们握着的 MediaController 已经失效，刷新出来的是一份陈旧状态。
        val alive = controllers.map { it.packageName }.toHashSet()
        val stale = watched.keys.filter { it !in alive }
        for (pkg in stale) {
            watched.remove(pkg)?.let { runCatching { it.first.unregisterCallback(it.second) } }
        }
        for (c in controllers) {
            if (c.packageName == packageName) continue
            val old = watched[c.packageName]
            if (old != null && old.first.sessionToken == c.sessionToken) continue
            old?.let { runCatching { it.first.unregisterCallback(it.second) } }
            var lastState: Int? = null
            var lastTrackKey: String? = null
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    // 播放/暂停/缓冲这些只在 PlaybackState 里变，OnActiveSessionsChanged 不会响，
                    // 以前全靠 3 秒轮询，花和胶囊就跟着慢半拍。
                    // 但进度也在 PlaybackState 里滚，所以只在「状态真的换了」时才重算：
                    // 否则每一秒的进度回调都会把胶囊重新弹一次。
                    val s = state?.state ?: android.media.session.PlaybackState.STATE_NONE
                    if (s == lastState) return
                    lastState = s
                    pollHandler.post { refreshFromSessions() }
                }

                override fun onMetadataChanged(metadata: android.media.MediaMetadata?) {
                    // 换歌词、滚动歌词、封面懒加载都会重发 metadata。只有「换了一首」
                    // （歌名/歌手变了）才算新一轮，其余一律忽略 —— 之前这里无条件重算，
                    // 就是「一换歌词音乐岛自己跳出来」的来源。
                    val key = (metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).orEmpty() +
                        "|" + metadata?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty())
                    if (key == lastTrackKey) return
                    lastTrackKey = key
                    pollHandler.post { refreshFromSessions() }
                }

                override fun onSessionDestroyed() {
                    // 会话已经销毁：这个回调对象留着只会继续吐旧状态。
                    // 参考 StatusBarLyricExt 的做法，销毁即解绑，并由活跃列表重算一次。
                    watched.remove(c.packageName)
                    runCatching { c.unregisterCallback(this) }
                    pollHandler.post { refreshFromSessions() }
                }
            }
            runCatching { c.registerCallback(cb, pollHandler) }
            watched[c.packageName] = c to cb
        }
    }

    /** 解绑全部会话回调（监听器断开 / 服务销毁时调用） */
    private fun unwatchAll() {
        for (pair in watched.values) {
            runCatching { pair.first.unregisterCallback(pair.second) }
        }
        watched.clear()
    }

    private fun refreshFromSessions() {
        if (!connected) return
        runCatching {
            val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val sessions = mgr.getActiveSessions(
                ComponentName(this, IslandNotificationListener::class.java)
            )
            handleActiveSessions(sessions)
        }
    }

    private fun controllerFor(pkg: String): MediaController? = runCatching {
        val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        mgr.getActiveSessions(ComponentName(this, IslandNotificationListener::class.java))
            .firstOrNull { it.packageName == pkg }
    }.getOrNull()

    private fun pkgPlaying(pkg: String): Boolean = controllerFor(pkg)?.let { isPlaying(it) } == true

    // ---------------------------------------------------------------- 轮询兜底

    private val pollHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var polling = false

    /** 轮询兜底补显示过的会话（包名#token）：同一会话只补一次，别把收起的胶囊又弹回来 */
    private var autoShownSession: String = ""
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!connected) { polling = false; return }
            if (!IslandPrefs.moduleEnabled(this@IslandNotificationListener)) {
                pollHandler.postDelayed(this, 5000L)
                return
            }
            runCatching {
                val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val sessions = mgr.getActiveSessions(
                    ComponentName(this@IslandNotificationListener, IslandNotificationListener::class.java)
                )
                val playing = sessions.firstOrNull { it.packageName != packageName && isPlaying(it) }
                val wasLive = DockBus.musicLive
                DockBus.musicLive = playing != null
                // 没在放就把封面清掉：不然暂停后圆形花里还挂着一张旧专辑图
                if (playing == null) NowArt.clear()
                if (wasLive != DockBus.musicLive) {
                    // 播放/暂停切换：统一走花门面，宿主/岛窗/DockBus 的选择不再在这里重写。
                    FlowerCarrier.refresh(this@IslandNotificationListener, "轮询：播放态变化")
                }
                if (playing == null && IslandInbox.size == 0) {
                    // 兜底：会话回调漏了、App 被重启过，都可能把「收在花里」留成永真
                    DockBus.clearMediaDock(this@IslandNotificationListener)
                }
                if (playing != null) {
                    val showing = mediaIsland?.isShowing(playing.packageName) == true
                    val dismissed = mediaIsland?.isDismissed(playing.packageName) == true
                    // 只在「没显示」时补一次；已经在显示就交给内部 tick 和会话回调，
                    // 每 3 秒重渲染一遍正是封面、按钮来回闪的原因
                    // 再加一道「同一会话只补一次」：胶囊被整组计时收起后，如果这里条件仍成立，
                    // 每 1.2 秒就会把它重新弹出来 —— 就是那个「音乐岛一直自动弹出」的死循环。
                    val key = playing.packageName + "#" + playing.sessionToken
                    // 刚自动回缩的不补：以前只看「没在显示 + 没被手动关」，自动收起后两条都成立，
                    // 1.2 秒后准时又弹一枚，而且那枚是从零重建的，进度/状态还不对。
                    if (!showing && !dismissed && key != autoShownSession &&
                        !DockBus.capsuleHiddenRecently(playing.packageName, 12_000L)
                    ) {
                        autoShownSession = key
                        record("轮询发现 ${playing.packageName} 在播，补显示音乐岛")
                        handleActiveSessions(sessions)
                    }
                } else {
                    // 没有在播的会话：清掉记忆，下次真开播还能补一次
                    autoShownSession = ""
                    // dev-840：音乐停了就把频谱采集停掉。
                    // 以前 SpectrumTap 只在播放时 start、从没 stop —— 只要听过一次书，
                    // 它就 48kHz 采全局输出一直挂到重启，是 6% 耗电里最大的一项。
                    if (SpectrumTap.running) runCatching { SpectrumTap.stop() }
                }
            }
            // dev-841：字色信号 —— 截图为主。截图旧了/没有就补拍一张（只量亮度，不进玻璃流水线）
            runCatching {
                if (ToneSignal.wantShot() && LiveWindowA11yService.alive) {
                    LiveWindowA11yService.requestToneShot()
                }
            }
            // dev-840：轮询只是兜底（会话回调才是主路），1.2s 一次太勤，改 5s
            pollHandler.postDelayed(this, 5000L)
        }
    }

    private fun startPolling() {
        if (polling) return
        polling = true
        pollHandler.removeCallbacks(pollRunnable)
        pollHandler.postDelayed(pollRunnable, 600L)
    }

    private fun hasActiveMediaSession(pkg: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - mediaCheckedAt > 3000L) {
            mediaCheckedAt = now
            mediaPkgs = runCatching {
                val mgr = getSystemService(Context.MEDIA_SESSION_SERVICE) as android.media.session.MediaSessionManager
                mgr.getActiveSessions(
                    android.content.ComponentName(this, IslandNotificationListener::class.java)
                ).map { it.packageName }.toSet()
            }.getOrDefault(emptySet())
        }
        return pkg in mediaPkgs
    }

    private var probeLoaded = false

    private fun handle(sbn: StatusBarNotification) {
        instance = this
        if (!IslandPrefs.moduleEnabled(this)) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return

        // 宿主进程写下的实测结论，本进程启动后要读一次，否则永远停在「未测」白抓快照
        if (!probeLoaded) {
            probeLoaded = true
            runCatching { BlurProbe.load(this) }
        }
        // 胶囊磨砂：趁面板还没弹出来先抓一张背景快照（面板弹出来后再抓会把自己拍进去）
        // 实测已确认系统真模糊可用时不必抓：那时候胶囊走窗级模糊，快照纯属白起一次 su
        if (GlassStyle.glassPath(this) &&
            (GlassStyle.lensOn(this) || BlurProbe.state != BlurProbe.WORKS)
        ) {
            runCatching { GlassSnapshot.ensureFresh(this) }
        }

        if (pkg in IslandPrefs.blockedPackages(this)) {
            record("$pkg 在黑名单，忽略")
            Log.d(TAG, "blocked: $pkg")
            return
        }

        // 重连重放：老通知又被回调一遍，队列里已经有了，只是不该再弹一次
        if (isReplayAfterConnect(pkg, sbn)) {
            val age = (System.currentTimeMillis() - sbn.postTime) / 1000
            record("$pkg 重连重放（${age}s 前发布，队列里已有），不重弹")
            return
        }

        // 电话/微信语音视频通话：不看成白名单，单独走通话胶囊（接听/挂断直接发原通知的 Action）
        val callNotification = sbn.notification
        // Flyme 原生实况：把 extras 原文记一笔（同一包同一形态只记一次）。
        // 让位高度算错、胶囊被实况压住时，诊断里能直接看到是哪条实况、什么胶囊类型。
        // 双行包（美团 / 美团外卖 / 百度地图）没走实况 extras 时，兜底按常驻在途卡片记。
        runCatching {
            val d = LiveReserve.describeLive(sbn)
            if (d != null && d != liveSeen[pkg]) {
                liveSeen[pkg] = d
                record("$pkg 实况：$d")
            }
        }
        // 电话类通知先记一笔原文，方便「胶囊没出来」时直接看诊断里电话到底发了什么
        if (callNotification != null && pkg in setOf(
                "com.android.dialer", "com.android.incallui", "com.meizu.phone",
                "com.android.telecom", "com.meizu.telecom", "com.android.phone"
            )
        ) {
            val ex = callNotification.extras
            val t = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val tx = ex?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val acts = callNotification.actions.orEmpty().mapNotNull { it?.title?.toString() }
            record("$pkg 电话通知：「$t」/「$tx」｜动作=$acts｜类=${callNotification.category}")
        }
        if (callNotification != null && IslandPrefs.callIslandEnabled(this) &&
            CallNotify.matches(callNotification, pkg)
        ) {
            // 通话改画进大胶囊（不再单独开窗）：一行「姓名/号码 + 状态 + 接听/挂断」
            val island = BigCapsulePanelHost.obtain(this)
            val key = "$pkg|${sbn.key}"
            if (CallNotify.isEnded(callNotification)) {
                island.hideCall("已结束")
                currentCallKey = null
                return
            }
            val title = CallNotify.title(callNotification)
            val text = CallNotify.text(callNotification)
            val answer = CallNotify.answerAction(callNotification)
            val end = CallNotify.endAction(callNotification)
            // 还有接听按钮 = 还在响铃；接听后系统重发的那条只剩挂断
            val answered = answer == null
            val status = text.ifBlank { if (answered) "通话中" else "来电" }
            currentCallKey = key
            val shown = runCatching {
                island.showCall(
                    key = key,
                    pkg = pkg,
                    caller = title.ifBlank { pkg },
                    status = status,
                    canAnswer = answer != null,
                    canEnd = end != null,
                    answered = answered,
                    onAnswer = { CallNotify.fire(this@IslandNotificationListener, answer, pkg) },
                    onEnd = { CallNotify.fire(this@IslandNotificationListener, end, pkg) },
                    onOpen = {
                        IslandLaunch.open(
                            this@IslandNotificationListener,
                            callNotification.contentIntent, pkg, false
                        )
                    },
                    // 通知自带「免提/扬声器」动作时优先点它：那是通话界面自己的按钮，路由一定跟得上
                    onSpeaker = CallNotify.speakerAction(callNotification)?.let { sp ->
                        { CallNotify.fire(this@IslandNotificationListener, sp, pkg) }
                    }
                )
            }.onFailure {
                // 这里出异常以前会直接把监听进程带崩，通话胶囊就永远不出现；现在只记一笔诊断
                record("通话胶囊显示异常：${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(false)
            if (shown) {
                record("$pkg 通话行（大胶囊）：「$title」/「$text」 已接通=$answered")
                return
            }
            record("$pkg 通话行没有显示出来（大胶囊窗口没建出来）")
        }

        // 结束态优先判：文案里出现「已到达 / 导航结束」就直接收卡。
        // 不能只靠 matches() 里那一支——结束文案本来就不含「正在导航」这类词，压根匹配不上。
        if (currentNavKey != null && NavNotify.isNavPkg(pkg) &&
            NavNotify.isEnded(sbn.notification ?: return)
        ) {
            LiveNavCapsule.clear(this)
            currentNavKey = null
            navLinkLive = false
            AmapLinkNav.stop()
            record("$pkg 导航结束，实况胶囊撤掉")
            refreshLiveReserve()
            return
        }

        // 导航通知：自绘大胶囊不再画导航行（用户口径：导航信息全部推给 Flyme 实况通知）。
        // 高德：Link SDK 有结构化数据时由 onAmapLinkGuide 推实况；
        // 这里只负责兜底（Link 没连上时用通知文案）以及阻止它落进消息胶囊。
        val navNotification = sbn.notification
        if (navNotification != null && IslandPrefs.navIslandEnabled(this) &&
            NavNotify.matches(navNotification, pkg)
        ) {
            if (NavNotify.isEnded(navNotification)) {
                LiveNavCapsule.clear(this)
                currentNavKey = null
                navLinkLive = false
                AmapLinkNav.stop()
                return
            }
            if (pkg != "com.autonavi.minimap") {
                // 百度导航按口径先不做；腾讯 / Google 同样不画、不推
                record("$pkg 导航通知：当前只支持高德实况胶囊，忽略")
                return
            }
            val key = "$pkg|${sbn.key}"
            if (currentNavKey != key) {
                record("$pkg 导航通知开始：" + NavNotify.dump(navNotification))
            } else if (NavNotify.isMetroNav(navNotification)) {
                // 公交地铁每次文案都会变，留一行便于核对解析结果
                val l = NavNotify.lines(navNotification)
                record("$pkg 公交/地铁实况：「${l.first}」/「${l.second}」")
            }
            currentNavKey = key
            AmapLinkNav.ensureStarted(this)
            // 结构化数据只在「还新鲜」时优先：15 秒没更新就说明 Link 这轮没在给数据
            // （公交/地铁模式根本不推 type4），这时用高德通知里的文案刷新，别让卡停在旧内容。
            val guide = AmapLinkNav.current()
            if (guide != null && guide.state == 1 && !AmapLinkNav.isStale(guide)) {
                // 结构化优先：onAmapLinkGuide 会同步推，这里再补一次保证第一时间有胶囊
                LiveNavCapsule.sync(this, guide)
                navLinkLive = true
            } else {
                val lines = NavNotify.lines(navNotification)
                LiveNavCapsule.syncLines(this, lines.first, lines.second)
                navLinkLive = false
                record("$pkg 导航实况（通知兜底）：「${lines.first}」/「${lines.second}」")
            }
            // 自己发的实况不会回调到本监听器，这里手动刷新让位数
            refreshLiveReserve()
            return
        }

        val notification = sbn.notification ?: return

        // 这里只「读」通知，不调用 cancelNotification：
        // 截获的消息必须继续留在系统通知栏里，气泡胶囊只是额外的一份收纳与展示

        // 媒体播放通知走「音乐灵动岛」：专辑图 + 滚动歌词 + 三个控制键。
        // 必须先于白名单判断：番茄畅听/QQ 音乐这类媒体通知不能因为
        // “接管列表只剩微信”就被丢掉，否则 lastNotification 一直是空的，
        // 从花朵展开时只能拿旧缓存画出一块没有标题/按钮的黑壳。
        val looksMedia = MediaIslandView.isMedia(notification)
        val sessionMedia = if (looksMedia) false else hasActiveMediaSession(pkg)
        if (looksMedia || sessionMedia) {
            // dev-960：横屏游戏 / 横屏视频守护期间不自动弹音乐岛（媒体通知不算新消息，
            // 视频场景也不该因此弹 30% 半透音乐胶囊）。消息照旧入队，退出守护后照常。
            if (GameGuard.isSuppressed()) {
                record("$pkg 媒体通知在横屏守护中，音乐岛不自动弹")
                return
            }
            // 音乐固定自绘：实况通道只留给高德导航
            // 媒体不看通知白名单：QQ 音乐 / 番茄畅听这类只挂会话的也要能拉起胶囊
            record("$pkg 走音乐岛（媒体通知=$looksMedia，有会话=$sessionMedia）")
            val island = BigCapsulePanelHost.obtain(this)
            val prefs = IslandPrefs.load(this)
            var shown = island.show(notification, pkg, prefs)
            if (!shown) {
                // 通知里没有媒体模板/封面时 show() 会返回 false，改从 MediaSession 建胶囊
                val ctl = controllerFor(pkg)
                if (ctl != null) {
                    shown = island.showFromSession(ctl, pkg, prefs)
                    if (shown) record("$pkg 用 MediaSession 兜底显示")
                }
            }
            if (!shown) record("$pkg 音乐岛没有显示出来（通知无媒体信息且无会话）")
            return
        }

        // 下载任务：作为大胶囊一行，不要求进接管列表（商店/浏览器一般都不在白名单）
        if (handleDownload(sbn, notification)) return

        // 下载类通知一律不进收纳小胶囊：本轮没挂上行（进度还没读出来）也不收，
        // 避免浏览器/商店下载进度被当成普通消息塞进应用胶囊
        if (DownloadNotify.hasSignal(pkg, runCatching { notification.channelId }.getOrNull(), notification)) {
            record("$pkg 下载类通知，不进收纳小胶囊")
            return
        }

        // 普通消息才走接管列表；媒体分支在上面已经放行
        if (pkg !in IslandPrefs.allowedPackages(this)) {
            record("$pkg 不在接管列表，忽略")
            return
        }

        // VPN / 代理前置识别：按包名 + 常驻/速率特征认，断连后的「未连接」和
        // 刚连上那一条（可能还没带速率）都不能掉进普通消息收纳，否则收纳里就会
        // 永远挂着一枚旧 VPN 胶囊，面板轮播时像残影一样飘来飘去。
        val vpnRawText = notification.extras
            ?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val vpnTitle = notification.extras
            ?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        val knownVpn = vpnSignature.containsKey(sbn.key.orEmpty())
        val vpnLooking = IslandInbox.isVpnLikePkg(pkg) && (
            isPersistent(notification) ||
                notification.category == Notification.CATEGORY_SERVICE ||
                RATE_HITS.containsMatchIn(vpnRawText)
            )
        if (knownVpn || vpnLooking) {
            if (handleVpnState(sbn, pkg, vpnTitle, vpnRawText)) return
        }

        // 常驻通知（VPN / 代理 / 前台服务 / 电池守护）默认不接管：
        // 这类通知不会消失、也不是「一条消息」，进胶囊就是一行永远挂着。
        // 带真进度的常驻（传输、安装）照旧放行，后面 isProgressNotification 再判。
        val handleOngoing = IslandPrefs.handleOngoing(this)
        if (!handleOngoing && isPersistent(notification) && !hasStructuredProgress(notification)) {
            // VPN / 代理的常驻状态通知：正文基本只有速率（0 B/s↑ 7.44 KB/s↓）。
            // 以前一律丢，现在只按「状态变化」弹一次大胶囊——不收进队列，
            // 所以不会在收纳里挂一行永远不消失，也不会被每秒的速率刷新顶回来。
            if (RATE_HITS.containsMatchIn(vpnRawText) && rateOnly(vpnRawText)) {
                if (handleVpnState(sbn, pkg, vpnTitle, vpnRawText)) return
            }
            record("$pkg 是常驻通知（前台服务/ongoing），按设置不接管")
            return
        }
        // 下载/安装/传输这类进度通知：百分比和速度每秒刷新一次，
        // 每条都会当成「新消息」弹大胶囊，点掉后下一条又把它顶回来。
        // 进度没跑完时一律不接管；跑完（进度=满或没有进度条）的那一条照常收纳。
        if (isProgressNotification(notification)) {
            record("$pkg 是进度类通知（非下载，忽略）")
            return
        }

        // 魅族/小米这类「推送服务」会把各家的通知统一代发，sbn.packageName 是推送服务本身。
        // 这里尽量还原真正是谁推的，收纳里才能显示对的图标和应用名
        val clickPis = if (pkg in PUSH_AGGREGATORS) collectClickPis(notification) else emptyList()
        val ownerPkg = resolveOwnerPkg(sbn, pkg, clickPis)
        val bestPi = bestPendingIntent(notification.contentIntent, clickPis, ownerPkg)
        if (ownerPkg != pkg) record("$pkg 是聚合推送，归属应用=$ownerPkg")

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
        // 导航/出行类应用真正的提示常在 bigText / subText / textLines 里，只看 EXTRA_TEXT
        // 会拿到「百度地图 · 百度地图」这种无意义内容
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty().trim()
        val small = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty().trim()
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().trim()
        val info = extras.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString().orEmpty().trim()
        val lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.joinToString("  ") { it.toString().trim() }?.trim().orEmpty()
        val candidates = listOf(big, small, sub, info, lines).filter { it.isNotBlank() }
        val text = candidates.maxByOrNull { it.length }.orEmpty()
        val ticker = notification.tickerText?.toString().orEmpty().trim()
        if (title.isBlank() && text.isBlank() && ticker.isBlank()) return
        // 百度地图这类：真正的指路文案在标题里，正文只有应用名（「百度地图」）。
        // 这种占位正文直接丢掉，让面板/胶囊用标题兜底，不然收纳里只剩一个应用名。
        val appLabelHere = runCatching {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault("")
        val cleanText = if (text.isNotBlank() && text != appLabelHere && text != title) text else ""

        // 推送服务转抄：15 秒内真实应用已发过同一条，这份副本不再收纳
        val digest = "$title|$cleanText"
        val nowAt = SystemClock.elapsedRealtime()
        val lastPoster = recentContentPoster[digest]
        if (pkg in PUSH_AGGREGATORS && lastPoster != null &&
            lastPoster.first !in PUSH_AGGREGATORS && nowAt - lastPoster.second < 15_000L
        ) {
            record("推送副本（$pkg）与 ${lastPoster.first} 重复，忽略")
            return
        }
        recentContentPoster[digest] = pkg to nowAt
        if (recentContentPoster.size > 64) recentContentPoster.clear()

        val key = "$pkg|$title|$text"
        val now = SystemClock.elapsedRealtime()
        if (key == lastKey && now - lastKeyAt < 1200L) return
        lastKey = key
        lastKeyAt = now

        // 速率类状态通知（VPN / 代理 / 加速器）：正文里两处以上「x KB/s」这种速率，
        // 每秒刷一次，但不是新消息。同一条通知 15 秒内再来就不重复弹，
        // 否则胶囊会被它一秒顶一次。
        val rateHits = RATE_HITS.findAll(cleanText).count()
        if ((rateHits >= 1 && rateOnly(cleanText)) || vpnSignature.containsKey(sbn.key.orEmpty())) {
            // 纯速率状态通知（VPN / 代理：正文只剩「0 B/s↑ 7.44 KB/s↓」）：
            // 只按状态变化弹一次大胶囊，不收进队列（收进去就是一行永远挂着，
            // 还会被每秒的速率刷新顶回来——21:41 那条 v2vpn 就被收了 ×10）。
            if (handleVpnState(sbn, pkg, title, cleanText)) return
            record("$pkg 纯速率状态通知，不接管")
            return
        }
        if (rateHits >= 2) {
            val nowT = SystemClock.elapsedRealtime()
            val seen = telemetryAt[pkg]
            if (seen != null && nowT - seen < 60_000L) {
                record("$pkg 速率类状态通知（${rateHits} 处速率），60 秒内不重复弹")
                return
            }
            telemetryAt[pkg] = nowT
            if (telemetryAt.size > 64) telemetryAt.clear()
        }

        val notificationKey = sbn.key.orEmpty()
        val bodyKey = "\u0001$title\u0001$text"
        if (notificationKey.isNotEmpty()) {
            val previous = recentByNotificationKey[notificationKey]
            if (previous == bodyKey &&
                SystemClock.elapsedRealtime() - lastKeyAt < 4000L
            ) {
                Log.d(TAG, "skip repeated update: $pkg")
                return
            }
            if (recentByNotificationKey.size > 60) recentByNotificationKey.clear()
            recentByNotificationKey[notificationKey] = bodyKey
        }

        // 只做「读通知 + 收纳 + 自己画胶囊」：不 cancel、不重发、不修改系统通知栏

        val channel = runCatching { notification.channelId }.getOrNull().orEmpty()
        val isSummary = runCatching {
            notification.extras?.getBoolean("android.isGroupSummary", false) == true
        }.getOrDefault(false)
        // 分组摘要不是一条真实消息：微信清空后常会重发一条 id=0 的汇总通知，
        // 以前把它当新消息收进队列，结果「撤回恢复」后大胶囊又自己弹出来，
        // 还会因为 MAX=16 把刚恢复的最旧一条挤掉。聊天类摘要一律跳过；
        // 其它应用只有在同组已经有真实子通知时才跳过，避免误吞只有摘要的通知。
        if (isSummary) {
            val groupKey = sbn.groupKey.orEmpty()
            val hasRealChild = groupKey.isNotEmpty() && activeNotifications.orEmpty().any { other ->
                other.key != sbn.key && other.groupKey == groupKey &&
                    other.notification?.extras?.getBoolean("android.isGroupSummary", false) != true
            }
            if (hasRealChild || IslandInbox.isChatPackage(pkg)) {
                record("$pkg 分组摘要，跳过（group=$groupKey 子通知=${if (hasRealChild) "有" else "无"}）")
                return
            }
        }
        // 验证码 / 取件码：识别 → 验证码自动复制 → 正文换成「验证码 123456（已复制）」
        // 钉住沿用 IslandMessage.pinned（码非空即钉），这条不会被新消息挤掉
        val codeHit = CodeNotify.detect(title, cleanText)
        val codeCopied = codeHit != null && !codeHit.isPickup && IslandPrefs.autoCopyCode(this)
        if (codeHit != null) {
            if (codeCopied) CodeNotify.copy(this, codeHit.code)
            record("$pkg 识别到${codeHit.label()}：${codeHit.code}${if (codeCopied) "（已复制）" else ""}")
        }
        val code = codeHit?.code
        val displayText = codeHit?.let { CodeNotify.display(it, codeCopied) } ?: cleanText
        if (pkg in PUSH_AGGREGATORS) record("推送extras：${dumpExtras(extras)}")

        // 会话头像：聊天类通知里常带 Person/会话图标，取到就给联系人胶囊用
        val avatarBytes = runCatching {
            val bmp = IslandAvatarCache.extract(this, notification) ?: return@runCatching null
            val out = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray().takeIf { it.size <= 32 * 1024 }
        }.getOrNull()
        record("$pkg 收纳：${title.take(10)} / ${cleanText.take(10)} ｜渠道=${channel.ifEmpty { "无" }}｜摘要=${if (isSummary) "是" else "否"}")
        Log.d(TAG, "collect: $pkg $title")

        val snapshot = IslandPrefs.load(this)
        val intent = Intent(this, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_SHOW_ISLAND
            putExtra(IslandOverlayService.EXTRA_USER, runCatching { sbn.userId }.getOrDefault(0))
            putExtra(IslandOverlayService.EXTRA_NAV, isNavNotification(pkg, notification))
            putExtra(IslandOverlayService.EXTRA_PUSH, ownerPkg != pkg)
            putExtra(IslandOverlayService.EXTRA_NOTIF_KEY, sbn.key.orEmpty())
            putExtra(IslandOverlayService.EXTRA_TITLE, title.ifBlank { ticker })
            putExtra(IslandOverlayService.EXTRA_TEXT, displayText)
            putExtra(IslandOverlayService.EXTRA_PKG, ownerPkg)
            putExtra(IslandOverlayService.EXTRA_PENDING_INTENT, bestPi)
            putExtra(IslandOverlayService.EXTRA_Y_DP, snapshot.yDp)
            putExtra(IslandOverlayService.EXTRA_X_DP, snapshot.xDp)
            putExtra(IslandOverlayService.EXTRA_WIDTH_PERCENT, snapshot.widthPercent)
            putExtra(IslandOverlayService.EXTRA_DOCK_DP, snapshot.dockDp)
            putExtra(IslandOverlayService.EXTRA_DOCK_X_DP, snapshot.dockXDp.roundToInt())
            putExtra(IslandOverlayService.EXTRA_DOCK_Y_DP, snapshot.dockYDp.roundToInt())
            putExtra(IslandOverlayService.EXTRA_DOCK_X_HALF, (snapshot.dockXDp * 2).roundToInt())
            putExtra(IslandOverlayService.EXTRA_DOCK_Y_HALF, (snapshot.dockYDp * 2).roundToInt())
            putExtra(IslandOverlayService.EXTRA_CODE, code)
            if (avatarBytes != null) putExtra(IslandOverlayService.EXTRA_AVATAR, avatarBytes)
        }
        Log.d(TAG, "listener dispatch: $pkg $title")
        startService(intent)
    }

    /**
     * 聚合推送（魅族「推送服务」com.meizu.cloud、小米 xmsf 等）代发的通知：
     * 依次尝试 extras 里带包名的字段、contentIntent 的 creatorPackage、以及 extras 里
     * 任何形似包名且已安装的值，找出真正推送的应用。找不到就回退到推送服务本身。
     */
    private val pkgLike = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    private val PUSH_AGGREGATORS = setOf(
        "com.meizu.cloud", "com.meizu.cloud.pushservice", "com.meizu.push",
        "com.meizu.flyme.push", "com.meizu.cloud.pushsdk", "com.xiaomi.xmsf",
        "com.xiaomi.push", "com.xiaomi.mipush", "com.xiaomi.xmpush",
        "com.huawei.android.pushagent", "com.huawei.hms", "com.huawei.android.push",
        "com.hihonor.push", "com.honor.push", "com.hihonor.android.pushagent",
        "com.honor.android.pushagent", "com.coloros.mcs", "com.coloros.mcsservice",
        "com.heytap.mcs", "com.heytap.msp", "com.oppo.push",
        "com.coloros.push", "com.heytap.push", "com.oneplus.push",
        "com.oneplus.mcs", "com.realme.push", "com.realme.mcs",
        "com.vivo.pushservice", "com.vivo.push", "com.vivo.push.sdk",
        "com.samsung.android.push", "com.samsung.android.mobileservice", "com.sec.android.push",
        "com.samsung.push", "com.google.android.gms", "com.google.android.gsf",
        "com.zte.push", "com.nubia.push", "com.lenovo.push",
        "com.motorola.push", "com.sony.nfx", "com.sonymobile.push",
        "com.lge.push", "com.htc.push", "com.asus.push",
        "com.sharp.push", "com.tcl.push", "com.hmdglobal.push",
        "com.baidu.push", "com.baidu.android.pushservice", "com.qihoo.push",
        "com.meitu.push", "com.gionee.push", "com.coolpad.push",
        "com.smartisan.push", "com.android.push",
    )

    private fun installed(pkg: String): Boolean =
        runCatching { packageManager.getApplicationInfo(pkg, 0) }.isSuccess

    private fun resolveOwnerPkg(
        sbn: StatusBarNotification,
        fallback: String,
        clickPis: List<PendingIntent> = emptyList()
    ): String {
        val pkg = sbn.packageName ?: return fallback
        if (pkg !in PUSH_AGGREGATORS) return fallback
        val extras = sbn.notification?.extras ?: return fallback
        val keys = extras.keySet()
        // 1) key 名里明确写了 package/pkg 的
        for (k in keys) {
            val lower = k.lowercase()
            if (!(lower.contains("pkg") || lower.contains("package"))) continue
            val v = extras.get(k)?.toString()?.trim().orEmpty()
            if (v != pkg && v != "android" && pkgLike.matches(v) && installed(v)) {
                record("推送归属：extras[$k]=$v")
                return v
            }
        }
        // 2) 魅族/小米推送会把业务参数放在 payload 里（常见 meizu_push_payload / payload / extra）
        payloadOwner(extras)?.let {
            record("推送归属：payload=$it")
            return it
        }
        // 3) 自定义布局里点击 PendingIntent 的创建者（很多魅族推送把可点区域放在 RemoteViews 里）
        for (pi in clickPis) {
            val creator = piCreator(pi)
            if (!creator.isNullOrBlank() && creator != pkg && installed(creator)) {
                record("推送归属：RemoteViews creator=$creator")
                return creator
            }
        }
        // 4) contentIntent 的创建者就是真正发起点击跳转的应用
        val creator = piCreator(sbn.notification?.contentIntent)
        if (!creator.isNullOrBlank() && creator != pkg && installed(creator)) {
            record("推送归属：contentIntent creator=$creator")
            return creator
        }
        // 4) extras 里任何形似包名、且确实装了的字符串
        for (k in keys) {
            val v = extras.get(k)?.toString()?.trim().orEmpty()
            if (v != pkg && v != "android" && pkgLike.matches(v) && installed(v)) {
                record("推送归属：extras[$k]=$v")
                return v
            }
        }
        return fallback
    }

    /** 把 extras 全倒进诊断（截断），魅族推送的真实包名/跳转经常藏在里面 */
    private fun dumpExtras(extras: android.os.Bundle): String = runCatching {
        extras.keySet().take(18).joinToString(" ｜ ") { k ->
            val v = extras.get(k)?.toString()?.replace('\n', ' ')?.take(48)
            "$k=$v"
        }
    }.getOrDefault("")

    /** 解析推送 payload 里的真实包名：MeizuPush 常用 JSON 字符串塞进 extras */
    private fun payloadOwner(extras: android.os.Bundle): String? {
        val jsonKeys = listOf("pkg", "package", "appPkg", "app_package", "clientPackage", "app_pkg")
        for (k in extras.keySet()) {
            val raw = extras.get(k) as? String ?: continue
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{") || trimmed.length > 4096) continue
            val obj = runCatching { org.json.JSONObject(trimmed) }.getOrNull() ?: continue
            for (jk in jsonKeys) {
                val v = obj.optString(jk).trim()
                if (v.isNotEmpty() && v != packageName && pkgLike.matches(v) && installed(v)) return v
            }
            // 有些 payload 把业务参数再包一层
            val nested = obj.optJSONObject("extra") ?: obj.optJSONObject("payload")
            if (nested != null) {
                for (jk in jsonKeys) {
                    val v = nested.optString(jk).trim()
                    if (v.isNotEmpty() && pkgLike.matches(v) && installed(v)) return v
                }
            }
        }
        return null
    }

    /** 从自定义 RemoteViews 里把所有点击 PendingIntent 抠出来（参考 flymebobo 的 mActions 反射） */
    private fun collectClickPis(n: android.app.Notification): List<PendingIntent> {
        val out = ArrayList<PendingIntent>()
        for (rv in listOfNotNull(n.contentView, n.bigContentView)) {
            runCatching {
                val f = android.widget.RemoteViews::class.java.getDeclaredField("mActions")
                f.isAccessible = true
                val actions = f.get(rv) as? ArrayList<*> ?: return@runCatching
                for (a in actions) {
                    val cls = a?.javaClass ?: continue
                    val piField = listOf("actionIntent", "intent")
                        .firstNotNullOfOrNull { runCatching { cls.getDeclaredField(it) }.getOrNull() }
                        ?: continue
                    piField.isAccessible = true
                    val pi = piField.get(a) as? PendingIntent ?: continue
                    out.add(pi)
                }
            }
        }
        return out.distinct()
    }

    private fun piCreator(pi: PendingIntent?): String? =
        runCatching { pi?.creatorPackage }.getOrNull()

    /** 优先选「创建者就是目标应用」的 PI；其次 contentIntent；最后才是 RemoteViews 里的 */
    private fun bestPendingIntent(
        contentIntent: PendingIntent?,
        clickPis: List<PendingIntent>,
        owner: String
    ): PendingIntent? {
        val ownPi = clickPis.firstOrNull { piCreator(it) == owner }
        if (ownPi != null) return ownPi
        if (contentIntent != null) return contentIntent
        return clickPis.firstOrNull()
    }

    /** 导航类通知：地图 App 的实时指路，每条都换文案，收纳时只保留最新一条 */
    private fun isNavNotification(pkg: String, notification: Notification): Boolean {
        if (pkg in NAV_PACKAGES) return true
        val category = runCatching { notification.category }.getOrNull()
        if (category == Notification.CATEGORY_NAVIGATION) return true
        if (category == "navigation" || category == "nav") return true
        val scenic = runCatching { notification.extras?.getBoolean("android.isNav") == true }
            .getOrDefault(false)
        return scenic
    }

    private val NAV_PACKAGES = setOf(
        "com.baidu.BaiduMap",              // 百度地图
        "com.autonavi.minimap",            // 高德地图
        "com.tencent.map",                 // 腾讯地图
        "com.google.android.apps.maps",    // Google 地图
        "com.sogou.map.android.maps"       // 搜狗地图
    )

    /** 验证码 / 取件码：命中关键词后再抓 4~8 位连续数字 */
    /**
     * 正文除了速率什么都没有：去掉「x B/s」、数字和箭头/分隔符后剩不下字。
     * 「正在下载 1.2MB/s」这种带动词的不会被误判（下载那条早在更前面就接走了）。
     */
    /** VPN / 代理状态通知的「状态指纹」：key -> 剥掉速率后的标题+正文 */
    private val vpnSignature = HashMap<String, String>()
    private val vpnDisplaySignature = HashMap<String, String>()
    private val vpnGoneAt = HashMap<String, Long>()
    private val vpnLastPop = HashMap<String, Long>()

    /**
     * VPN / 代理的常驻状态通知：只在状态真变了（连上、换服务器、协议变化）时弹一次大胶囊。
     * 速率每秒刷新但指纹不变，所以不会一秒弹一次；弹出后不进收纳队列，不常驻小胶囊。
     *
     * @return true = 已交给 VPN 通道处理，调用方不要再走消息收纳
     */
    /** 断开的文案特征（各家的写法都收进来，宁可多认几个词也别漏） */
    private val VPN_OFF_WORDS = listOf(
        "未连接", "已断开", "未开启", "连接已断开", "已停止", "未运行", "已关闭", "已停用"
    )

    /** 当前系统里这个 VPN 包还有没有「已连接/连接中」的活通知（先撤再发时避免误收） */
    private fun activeVpnConnected(pkg: String): Boolean {
        val list = runCatching { activeNotifications }.getOrNull() ?: return false
        return list.any { sbn ->
            if (sbn.packageName != pkg) return@any false
            val n = sbn.notification
            val ex = n.extras
            val text = ex?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val title = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val off = VPN_OFF_WORDS.any { text.contains(it) || title.contains(it) }
            !off && (RATE_HITS.containsMatchIn(text) || isPersistent(n) ||
                n.category == Notification.CATEGORY_SERVICE)
        }
    }

    /** 连上监听器时清掉旧版本误收进收纳队列的 VPN 状态胶囊 */
    private fun purgeVpnInboxOnConnect() {
        val pkgs = IslandInbox.vpnLikePackages()
        if (pkgs.isEmpty()) return
        pkgs.forEach { pkg ->
            val keepRow = activeVpnConnected(pkg)
            runCatching {
                startService(
                    Intent(this, IslandOverlayService::class.java).apply {
                        action = IslandOverlayService.ACTION_VPN_GONE
                        putExtra(IslandOverlayService.EXTRA_PKG, pkg)
                        putExtra(IslandOverlayService.EXTRA_VPN_KEEP_ROW, keepRow)
                    }
                )
            }
        }
        record("启动清理 VPN 收纳残留=${pkgs.joinToString(",")}")
    }

    private fun handleVpnState(
        sbn: StatusBarNotification,
        pkg: String,
        title: String,
        text: String
    ): Boolean {
        val key = sbn.key.orEmpty()
        if (key.isEmpty()) return false
        val sig = vpnFingerprint(title, text)
        // 「断开」不一定撤通知：V2VPN / Clash 这类断开后常把同一条常驻通知改成
        // 「未连接 / 已断开」，通知一直在、只是文案变了。光靠 onNotificationRemoved
        // 永远等不到，表现就是「VPN 断了，胶囊还挂着」。
        if (VPN_OFF_WORDS.any { text.contains(it) } || VPN_OFF_WORDS.any { title.contains(it) }) {
            vpnSignature[key] = sig
            vpnDisplaySignature.remove(key)
            vpnGoneAt.remove(key)
            vpnLastPop.remove(key)
            dispatchVpnGone(pkg, title, text)
            record("$pkg VPN 文案显示已断开，收掉状态行")
            return true
        }
        val old = vpnSignature[key]
        vpnSignature[key] = sig
        vpnGoneAt.remove(key)
        if (vpnSignature.size > 16) {
            vpnSignature.clear()
            vpnDisplaySignature.clear()
        }
        val line2 = vpnLine2(text)
        val displaySig = vpnDisplaySignature(text, sig)
        // 状态指纹不变时，仍允许上下行速率文案变化刷新同一行；速率也没变才跳过。
        // 提取不到速率时 displaySig 退回状态指纹，连接时长等裸数字不会造成每秒刷新。
        if (old == sig && vpnDisplaySignature[key] == displaySig) return true
        vpnDisplaySignature[key] = displaySig
        dispatchVpnCapsule(
            title.ifBlank { "VPN" },
            line2,
            pkg,
            key,
            runCatching { sbn.notification.contentIntent }.getOrNull()
        )
        record("$pkg VPN 状态推给大胶囊行")
        return true
    }

    /**
     * VPN 状态指纹：速率、连接时长、百分比、裸数字全部剥掉，只留「连没连上、连的哪」。
     * 以前只剥速率，V2VPN 正文里还带 00:12:33 这种时长，每秒变一次指纹，
     * 结果大胶囊被自己的倒计时一秒顶一次——表现就是「一直自己弹出」。
     */
    /**
     * 第二行文案：只拼「↑ 上行   ↓ 下行」两条速率。
     * V2VPN 原文是「代理 · ↑ 0 B/s ↓ 7.44 KB/s · 00:12:33」这种长句，塞进一行会被
     * 省略号吃掉，只剩「↑ ↓...」——看起来就是上下行都没数据。
     * 符号在前（↑ 0 B/s）和符号在后（0 B/s ↑）两种写法都认。
     */
    private fun dispatchVpnGone(pkg: String, title: String, text: String) {
        runCatching {
            startService(
                Intent(this, IslandOverlayService::class.java).apply {
                    action = IslandOverlayService.ACTION_VPN_GONE
                    putExtra(IslandOverlayService.EXTRA_PKG, pkg)
                    putExtra(IslandOverlayService.EXTRA_TITLE, title)
                    putExtra(IslandOverlayService.EXTRA_TEXT, text)
                }
            )
        }
    }

    private fun vpnRates(text: String): Pair<String?, String?> {
        fun pick(sym: String): String? {
            Regex("$sym\\s*(\\d+(?:\\.\\d+)?\\s*[KMGT]?B/s)")
                .find(text)?.let { return it.groupValues[1].replace(" ", "") }
            Regex("(\\d+(?:\\.\\d+)?\\s*[KMGT]?B/s)\\s*$sym")
                .find(text)?.let { return it.groupValues[1].replace(" ", "") }
            return null
        }
        return pick("↑") to pick("↓")
    }

    private fun vpnLine2(text: String): String {
        val (up, down) = vpnRates(text)
        return when {
            up != null && down != null -> "↑ $up   ↓ $down"
            up != null -> "↑ $up"
            down != null -> "↓ $down"
            else -> text
        }
    }

    /** 只有提取到明确速率时才按速率增量刷新；否则退回连接状态指纹，避免时长每秒触发。 */
    private fun vpnDisplaySignature(text: String, stateSignature: String): String {
        val (up, down) = vpnRates(text)
        return if (up != null || down != null) "rates|$up|$down" else "state|$stateSignature"
    }

    private fun vpnFingerprint(title: String, text: String): String {
        var t = RATE_HITS.replace(text, " ")
        t = Regex("\\d{1,2}:\\d{2}(:\\d{2})?").replace(t, " ")
        t = Regex("\\d+(?:\\.\\d+)?\\s*%").replace(t, " ")
        t = Regex("[0-9↑↓]").replace(t, " ")
        t = Regex("[\\s·•\\-—–/|:：,，.。()（）\\[\\]→←]+").replace(t, " ")
        return title.trim() + "|" + t.trim()
    }

    /** 走正常大胶囊链路，但带 no-inbox 标记：只弹不收纳（收起时长与大胶囊一致） */
    private fun dispatchVpnCapsule(
        title: String,
        text: String,
        pkg: String,
        key: String?,
        pi: android.app.PendingIntent? = null
    ) {
        val intent = Intent(this, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_VPN_STATE
            putExtra(IslandOverlayService.EXTRA_TITLE, title)
            putExtra(IslandOverlayService.EXTRA_TEXT, text)
            putExtra(IslandOverlayService.EXTRA_PKG, pkg)
            // 点了直接进 VPN：下载行/消息行的 onOpen 走同一个 IslandLaunch
            if (pi != null) putExtra(IslandOverlayService.EXTRA_PENDING_INTENT, pi)
            if (!key.isNullOrEmpty()) putExtra(IslandOverlayService.EXTRA_NOTIF_KEY, key)
        }
        runCatching { startService(intent) }
    }

    private fun rateOnly(text: String): Boolean {
        if (text.isEmpty() || !RATE_HITS.containsMatchIn(text)) return false
        val rest = RATE_HITS.replace(text, "")
            .replace(Regex("[0-9\\s↑↓·•\\-—/|:：,，.。%()（）\\[\\]]"), "")
        return rest.length <= 4
    }

    /** extras 里有没有真进度（常驻行豁免用；文案猜测留给后面的进度判定） */
    private fun hasStructuredProgress(notification: Notification): Boolean {
        val ex = notification.extras ?: return false
        val max = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        if (max > 0) return true
        return ex.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
    }

    private fun isPersistent(notification: Notification): Boolean {
        val flags = notification.flags
        if (flags and Notification.FLAG_ONGOING_EVENT != 0) return true
        if (flags and Notification.FLAG_NO_CLEAR != 0) return true
        // VPN / 代理 / 加速器这类常常只标 CATEGORY_SERVICE，不设 ongoing 标志，
        // 光看 flags 会漏；服务类通知本来也不是「一条消息」
        if (runCatching { notification.category }.getOrNull() == Notification.CATEGORY_SERVICE) return true
        val extras = notification.extras
        return extras != null && extras.getBoolean("android.foregroundService", false)
    }

    /**
     * 进度类通知（应用商店下载、安装、文件传输、备份）：
     * extras 里带 progress/progressMax，或者明确标成 indeterminate 的进度条。
     * 这类通知内容每次都变，必须过滤，否则大胶囊会一直显示、点掉又弹回来。
     * 进度跑满（完成）或根本没有进度条的通知不算在内，完成提示还能正常弹一次。
     */
    // ---------------------------------------------------------------- 下载任务（大胶囊一行）

    /**
     * @return true = 这条通知由下载行接住了，调用方不要再走消息收纳
     */
    /**
     * 高德 Link 结构化引导每秒推送一次：已经有导航行就原地换文案（不重建、不记事件），
     * 没有就按当前 key 建一行；state 不再是导航中就把行收掉并解绑。
     */
    private fun onAmapLinkGuide(guide: AmapLinkNav.Guide) {
        if (guide.state != 1) {
            LiveNavCapsule.clear(this)
            currentNavKey = null
            navLinkLive = false
            AmapLinkNav.stop()
            record("高德 Link 导航${if (guide.state == 2) "已到达" else "结束"}，实况胶囊撤掉")
            refreshLiveReserve()
            return
        }
        if (!IslandPrefs.navIslandEnabled(this)) return
        val key = currentNavKey ?: "com.autonavi.minimap|link"
        currentNavKey = key
        navLinkLive = true
        LiveNavCapsule.sync(this, guide)
        refreshLiveReserve()
    }

    private fun handleDownload(sbn: StatusBarNotification, n: Notification): Boolean {
        if (!IslandPrefs.downloadIslandEnabled(this)) return false
        val pkg = sbn.packageName ?: return false
        val key = "$pkg|${sbn.key}"
        // 三级信号判定（借 flymebobo DownloadSignal）：结构化进度 / RemoteViews 进度 /
        // 文案成组（≥2 类 + 下载语境）。文案里光有「下载」二字不再算数。
        val verdict = DownloadNotify.judge(n, pkg, n.channelId)
        val pct = DownloadNotify.pctOf(n)
        val complete = verdict == DownloadNotify.DONE
        val paused = verdict == DownloadNotify.PAUSED
        if (verdict == DownloadNotify.NO) {
            record(
                "$pkg 不是下载（pct=$pct 一级=${DownloadNotify.structuredLevel(n)}" +
                    " 二级=${DownloadNotify.remoteViewsPctOf(n)} 文案=${DownloadNotify.textHits(n)}" +
                    " 语境=${DownloadNotify.hasContext(pkg, n.channelId, n)}）"
            )
            return false
        }
        if (key in dismissedDownloads) return true
        if (key in completedDownloads) {
            // 旧口径把「已下载 553.94 MB，共 6.69 GB」当成了完成，这条键被塞进 completedDownloads 后
            // 之后每一次进度刷新都 return true 静默丢掉，胶囊盒里就永远点不出下载胶囊。
            // 现在它明显还在进度中，清掉标记重新挂行。
            if (!complete && pct in 0..99) completedDownloads.remove(key) else return true
        }
        if (key != downloadKey) {
            stopDownloadTick()
            downloadKey = key
            downloadPkg = pkg
            downloadPct = -1
            downloadBytes = -1L
            downloadSpeed = -1L
            downloadGoneTicks = 0
            downloadLineSig = ""
            downloadLine1Last = ""
            downloadLine2Last = ""
            record("$pkg 下载行开始：pct=$pct 完成=$complete")
            startDownloadTick()
        }
        pushDownloadRow(sbn, if (complete) 100 else pct, complete, paused)
        return true
    }

    /** 新文案比旧的短、且是旧文案的前缀 → 保留旧的（flymebobo lightDlTextGuard 口径） */
    private fun guardLine(old: String, new: String): String {
        if (new.isEmpty()) return old
        if (old.isEmpty()) return new
        if (new.length < old.length && old.startsWith(new)) return old
        return new
    }

    /** 把当前进度刷到那一行；行没建过就是首弹，已有就原地更新 */
    private fun pushDownloadRow(
        sbn: StatusBarNotification,
        pct: Int,
        complete: Boolean,
        paused: Boolean = false
    ) {
        val n = sbn.notification ?: return
        val key = downloadKey ?: return
        val pkg = sbn.packageName ?: downloadPkg
        val island = BigCapsulePanelHost.obtain(this)
        val onOpen = {
            runCatching { IslandLaunch.open(this, n.contentIntent, pkg, false) }
            Unit
        }
        if (complete) {
            // 完成之后不再是一条「下载行」：转成普通消息进大胶囊的消息行，并收纳进应用小胶囊
            val doneText = if (DownloadNotify.title(n).contains("安装")) "安装完成" else "下载完成"
            island.hideDownload("完成转消息")
            stopDownloadTick()
            downloadKey = null
            dismissedDownloads.remove(key)
            if (completedDownloads.size > 32) completedDownloads.clear()
            completedDownloads.add(key)
            dispatchDownloadDone(sbn, n, pkg, doneText)
            return
        }
        val bytes = DownloadNotify.bytesOf(n)
        val b = bytes?.getOrNull(0) ?: -1L
        var sp = DownloadNotify.speedOf(n)
        if (sp < 0 && b >= 0 && downloadBytes >= 0 && b >= downloadBytes) {
            sp = (b - downloadBytes) * 1000 / 500
        }
        downloadBytes = b
        downloadSpeed = sp
        val total = bytes?.getOrNull(1) ?: -1L
        val eta = DownloadNotify.etaSec(n)
        val lines = DownloadNotify.normalize(
            DownloadNotify.title(n), DownloadNotify.text(n), pct, b, total, sp, eta,
            DownloadNotify.isPaused(n)
        )
        // 防倒退：进度文案时有时无，新文案若只是旧文案的前缀（更短），保留旧的那份
        val line1 = guardLine(downloadLine1Last, lines.first)
        val line2 = guardLine(downloadLine2Last, lines.second)
        downloadLine1Last = line1
        downloadLine2Last = line2
        val sig = line1 + "|" + line2 + "|" + pct + "|" + paused
        if (sig == downloadLineSig && island.isDownloadShowing()) return
        downloadLineSig = sig
        val shown = island.showDownload(
            key = key, pkg = pkg, line1 = line1, line2 = line2, pct = pct,
            paused = paused,
            onOpen = onOpen,
            onCancel = { dismissedDownloads.add(key); stopDownloadTick(); downloadKey = null }
        )
        if (!shown) record("$pkg 下载行没显示出来（大胶囊窗口没建出来）")
    }

    /**
     * 下载完成 → 当成一条新消息投递：走和普通通知同一条通道，
     * 大胶囊出现一条消息行，同时进 IslandInbox（应用小胶囊的收纳队列）。
     */
    private fun dispatchDownloadDone(
        sbn: StatusBarNotification,
        n: Notification,
        pkg: String,
        doneText: String
    ) {
        val snapshot = IslandPrefs.load(this)
        val name = DownloadNotify.title(n).trim()
        val text = name.ifBlank { DownloadNotify.text(n).trim() }.ifBlank { "文件已保存" }
        val intent = Intent(this, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_SHOW_ISLAND
            putExtra(IslandOverlayService.EXTRA_USER, runCatching { sbn.userId }.getOrDefault(0))
            putExtra(IslandOverlayService.EXTRA_NAV, false)
            putExtra(IslandOverlayService.EXTRA_PUSH, false)
            putExtra(IslandOverlayService.EXTRA_NOTIF_KEY, sbn.key.orEmpty())
            putExtra(IslandOverlayService.EXTRA_TITLE, doneText)
            putExtra(IslandOverlayService.EXTRA_TEXT, text.take(120))
            putExtra(IslandOverlayService.EXTRA_PKG, pkg)
            putExtra(IslandOverlayService.EXTRA_PENDING_INTENT, n.contentIntent)
            putExtra(IslandOverlayService.EXTRA_Y_DP, snapshot.yDp)
            putExtra(IslandOverlayService.EXTRA_X_DP, snapshot.xDp)
            putExtra(IslandOverlayService.EXTRA_WIDTH_PERCENT, snapshot.widthPercent)
            putExtra(IslandOverlayService.EXTRA_DOCK_DP, snapshot.dockDp)
            putExtra(IslandOverlayService.EXTRA_DOCK_X_DP, snapshot.dockXDp.roundToInt())
            putExtra(IslandOverlayService.EXTRA_DOCK_Y_DP, snapshot.dockYDp.roundToInt())
            putExtra(IslandOverlayService.EXTRA_DOCK_X_HALF, (snapshot.dockXDp * 2).roundToInt())
            putExtra(IslandOverlayService.EXTRA_DOCK_Y_HALF, (snapshot.dockYDp * 2).roundToInt())
        }
        runCatching { startService(intent) }
            .onFailure { record("$pkg 下载完成消息投递失败：${it.message}") }
        record("$pkg 下载完成 → 转新消息大胶囊并收纳：「$doneText」/「${text.take(16)}」")
    }

    private fun startDownloadTick() {
        stopDownloadTick()
        val r = object : Runnable {
            override fun run() {
                runCatching { refreshDownload() }
                    .onFailure { Log.d(TAG, "download tick failed: ${it.message}") }
                if (downloadKey != null && downloadTick === this) {
                    downloadHandler.postDelayed(this, 500L)
                }
            }
        }
        downloadTick = r
        downloadHandler.postDelayed(r, 500L)
    }

    private fun stopDownloadTick() {
        downloadTick?.let { downloadHandler.removeCallbacks(it) }
        downloadTick = null
    }

    /** 500ms 一次重读活跃通知：进度只增不回、读不到要连续两轮才判「没了」 */
    private fun refreshDownload() {
        val key = downloadKey ?: return
        val sbn = runCatching { activeNotifications }.getOrNull()
            ?.firstOrNull { "${it.packageName}|${it.key}" == key }
        val n = sbn?.notification
        if (sbn == null || n == null) {
            if (++downloadGoneTicks >= 2) {
                mediaIsland?.hideDownload("通知消失")
                dismissedDownloads.remove(key)
                downloadKey = null
                stopDownloadTick()
            }
            return
        }
        downloadGoneTicks = 0
        val pct = DownloadNotify.pctOf(n)
        val complete = DownloadNotify.isComplete(n, pct)
        if (complete || pct >= 100) {
            pushDownloadRow(sbn, 100, true)
            stopDownloadTick()
            return
        }
        val paused = DownloadNotify.isPaused(n)
        if (pct < 0) {
            // 进度暂时读不到（通知刷新慢、布局没拆开）：下载完成前不删行，
            // 继续挂着等下一轮 tick，不在这里自动收起
            return
        }
        // 不再只比百分比：字节 / 速度 / 剩余时间也可能变（flymebobo v241 同一个坑）
        downloadPct = pct
        pushDownloadRow(sbn, pct, false, paused)
    }

    private fun isProgressNotification(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        val category = runCatching { notification.category }.getOrNull()
        if (category == Notification.CATEGORY_PROGRESS || category == "progress") return true
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1)
        val progress = extras.getInt(Notification.EXTRA_PROGRESS, -1)
        val indeterminate = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        if (indeterminate && progress < 0) return true
        if (max > 0 && progress >= 0 && progress < max) return true
        // 有的商店/管家把进度画在自定义布局里，extras 什么都没有，
        // 只能看文案：既要出现「下载/安装/传输…」，又要带百分比或 MB/s 速率
        val body = buildString {
            append(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty())
            append(' ')
            append(extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty())
            append(' ')
            append(extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty())
        }
        val flowWord = FLOW_WORDS.any { body.contains(it) }
        return flowWord && (PERCENT.containsMatchIn(body) || RATE.containsMatchIn(body))
    }

    private val FLOW_WORDS = listOf("下载", "安装", "更新中", "传输", "备份", "复制中", "同步中")
    private val PERCENT = Regex("(?<!\\d)\\d{1,3}%")
    private val RATE = Regex("\\d+(\\.\\d+)?\\s*(B|KB|MB|GB)/s", RegexOption.IGNORE_CASE)
}
