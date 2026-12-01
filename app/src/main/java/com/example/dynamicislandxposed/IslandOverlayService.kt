package com.example.dynamicislandxposed

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

/**
 * 兜底宿主：当 SystemUI 里创建系统窗口失败（无系统窗口权限）时，
 * 由 SystemUI 通过 startService 拉起本服务，用 TYPE_APPLICATION_OVERLAY 渲染。
 *
 * 正常路径下灵动岛画在 SystemUI 进程里（见 [IslandView]），本服务不会被用到；
 * 该路径能显示，但受系统限制会位于状态栏之下。
 */
class IslandOverlayService : Service() {

    /** A=false：点花只弹最新消息胶囊，不弹收纳面板；B=true：弹面板，并把面板接进 3 秒计时 */
    private val flowerPanelMode = true

    private lateinit var island: IslandView
    private var panel: InboxPanelView? = null
    /** 最近一次清空的快照：撤回用，5 秒后随撤回胶囊一起过期 */
    private var lastCleared: List<IslandMessage> = emptyList()
    /** 清空发生时所在的层：撤回后要回到这一层（1 应用层 / 2 联系人层） */
    private var lastScopeLayer = 0
    private var lastScopePkg = ""
    private var lastScopeUser = 0

    /** 大胶囊当前展示的是哪一条（点它时跳转并删这条） */
    private var shown: IslandMessage? = null

    private val handler = Handler(Looper.getMainLooper())

    /** SystemUI 宿主的回执时间，用于判断要不要退回本地渲染 */
    @Volatile
    private var hostAckAt = 0L

    private var ackReceiver: BroadcastReceiver? = null

    companion object {
        const val ACTION_SHOW_ISLAND = "com.example.dynamicislandxposed.SHOW_ISLAND_FALLBACK"
        const val ACTION_HIDE_ISLAND = "com.example.dynamicislandxposed.HIDE_ISLAND_FALLBACK"
        /** 只收位置页预览；真实消息和收纳面板保持不动 */
        const val ACTION_HIDE_PREVIEW = "com.example.dynamicislandxposed.HIDE_PREVIEW_FALLBACK"

        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_PKG = "extra_pkg"
        const val EXTRA_PENDING_INTENT = "extra_pending_intent"
        const val EXTRA_Y_DP = "extra_y_dp"
        const val EXTRA_X_DP = "extra_x_dp"
        const val EXTRA_WIDTH_PERCENT = "extra_width_percent"
        const val EXTRA_DOCK_DP = "extra_dock_dp"
        const val EXTRA_DOCK_X_DP = "extra_dock_x_dp"
        const val EXTRA_DOCK_Y_DP = "extra_dock_y_dp"
        const val EXTRA_PREVIEW = "extra_preview"
        const val EXTRA_USER = "extra_user"
        const val EXTRA_NAV = "extra_nav"
        const val EXTRA_PUSH = "extra_push"
        const val EXTRA_NOTIF_KEY = "extra_notif_key"
        const val EXTRA_CODE = "extra_code"
        const val EXTRA_AVATAR = "extra_avatar"

        /** hook（system_server 侧）转发的副本：不带用户空间、key、PendingIntent */
        const val EXTRA_FROM_HOOK = "extra_from_hook"
    }

    override fun onCreate() {
        super.onCreate()
        registerAckReceiver()
        // 计时到点后主动通知宿主，保证消息胶囊和音乐岛同一帧收起
        CapsuleCountdown.fireRelay = {
            IslandTapDiag.recordEvent(
                this, "TIMER", "整组", "CapsuleCountdown",
                "到点通知宿主一起收"
            )
            IslandBridge.capsuleTimer(this, IslandBridge.CAPSULE_EVENT_COLLAPSE, CapsuleSwipe.AUTO_COLLAPSE_MS, true)
        }
        CapsuleCountdown.closeVisible = {
            IslandTapDiag.recordEvent(
                this, "TIMER", "整组", "CapsuleCountdown",
                "到点 closeVisible 兜底"
            )
            // 音乐岛由 musicAction 自己收；这里兜底 App 侧消息胶囊和面板
            if (::island.isInitialized) runCatching { island.hide() }
            panel?.let { runCatching { it.hide("整组兜底") } }
        }
        island = IslandView(this, systemWindow = false)
        IslandInbox.restore(this)
        CapsuleSwipe.animationsEnabled = IslandPrefs.animationsEnabled(this)
        IslandTapDiag.recordEvent(
            this, "RESTORE", "收纳队列", "App",
            "进程启动恢复 ${IslandInbox.size} 条旧消息（不代表新弹窗）"
        )
        // 服务一起来就把位置/花朵配置推一次：宿主那边可能刚重启，手里是默认值
        IslandBridge.updateConfig(this, IslandPrefs.load(this))

        DockBus.onMediaLayoutChanged = {
            val p = panel
            if (DockBus.holdPanelYield) {
                // 大胶囊还在入场：先别让列表下移，等它落位后再走“下移 → 新增小胶囊”
                if (::island.isInitialized) island.repositionForMedia()
            } else if (p?.isShowing() == true && !p.isHiding()) {
                // 面板 + 新消息胶囊同屏时，消息胶囊要跟着面板底边走，不能回到固定 y
                p.reposition(animated = true)
                placeCapsuleBelowPanel()
            } else if (p?.isShowing() != true) {
                if (::island.isInitialized) island.repositionForMedia()
            }
            // 音乐岛在 App、宿主消息胶囊在 SystemUI：把展开态广播过去一起让位
            IslandBridge.mediaLayout(this, DockBus.mediaExpanded)
        }

        DockBus.onPanelClosed = {
            if (::island.isInitialized) island.repositionForReserve()
        }

        island.onFlowerTap = { openPanelFromFlower() }
        island.onCapsuleTap = { onBigCapsuleTap() }
        island.onFlowerSwipe = {
            IslandTapDiag.record(this, "花上滑删：清空收纳")
            IslandInbox.wipe(this)
            island.setBadge(0)
            DockBus.setBadge(0)
            island.dismissQuietly()
            if (IslandPrefs.hostInjected(this)) IslandBridge.hostFlower(this, -1, false, false)
        }

        island.onDismissed = {
            IslandInbox.wipe(this)
            // 钉住的验证码可能还在队列里，角标要按剩下的条数走，不能一律清零
            val left = IslandInbox.size
            island.setBadge(left)
            DockBus.setBadge(left)
            panel?.hide()
        }

        // 进程重建后如果队列里还有消息，先弹一下再收进花朵，让条数可见
        IslandInbox.current()?.let { message ->
            showMessage(message, preview = false)
        }
    }

    // ---------------------------------------------------------------- 收纳面板

    /** 1=应用层 2=联系人层；有新消息时按这一层原地重建，不关面板 */
    private var panelMode = 0
    private var panelPkg = ""
    private var panelUser = 0
    private var pendingRefresh = false

    private var lastPanelOpenAt = 0L
    /** 同一朵花的同一次点击会同时走 broadcast 和 startService，用 tapAt 去重 */
    private var lastFlowerTapAt = 0L

    /**
     * 撤掉 App 自己那扇窗口。
     * 宿主接管时必须整窗撤掉：让它在本地缩成花的话，屏幕上会多出一朵「残影小花」
     * （还会按 App 自己那份配置往另一个位置跑一下，看起来像来回窜）。
     */
    private fun abandonLocalWindow() {
        if (IslandPrefs.hostInjected(this)) island.dismissQuietly() else island.hide()
    }

    private fun openPanelFromFlower(
        tapAt: Long = android.os.SystemClock.uptimeMillis(),
        durationMs: Long = IslandPrefs.load(this).mediaCollapseMs
    ) {
        // 广播和 startService 两条路都会进来，去抖避免面板连开两次
        val now = android.os.SystemClock.elapsedRealtime()
        // 同一次点花可能被广播 + startService 各送一次，媒体同 tapAt；按 tapAt 去重，
        // 只放大 280ms 的 lastPanelOpenAt 挡不住 500ms 后才到的重复 startService。
        if (tapAt > 0L && kotlin.math.abs(tapAt - lastFlowerTapAt) < 700L) return
        if (tapAt > 0L) lastFlowerTapAt = tapAt
        if (now - lastPanelOpenAt < 280L) return
        lastPanelOpenAt = now
        // 和宿主用同一个点花时间戳：面板/消息胶囊和音乐岛都排到同一截止时间
        CapsuleCountdown.beginSession(tapAt + durationMs, tapAt + 1500L)
        IslandTapDiag.record(this, "收到开花请求")
        IslandTapDiag.recordEvent(
            this, "CLICK", "花", "App",
            "打开小胶囊面板 队列=${IslandInbox.size} 会话截止=${tapAt + durationMs}"
        )
        val hasMessages = IslandInbox.size > 0
        if (hasMessages) {
            abandonLocalWindow()
            if (flowerPanelMode) {
                val p = panel ?: InboxPanelView(this).also { panel = it }
                IslandTapDiag.record(this, "弹面板 groups=${IslandInbox.appGroups().size}")
                showAppLayer(p)
                // B：面板本身接进整组 3 秒计时；自己那套 5 秒 autoHide 关掉
                p.bindSharedTimer()
                if (p.isShowing()) {
                    CapsuleCountdown.showPanel(p, { p.hide("计时") }, durationMs)
                }
            } else {
                // A：不弹收纳面板，只把最新一条消息胶囊弹出来，和音乐岛同一组
                panel?.hide()
                showLatestMessageForFlower()
            }
        }
        handler.postDelayed({
            val t0 = android.os.SystemClock.elapsedRealtime()
            val mediaShown = runCatching { IslandNotificationListener.ensureMediaVisible() }
                .getOrDefault(false)
            val cost = android.os.SystemClock.elapsedRealtime() - t0
            IslandTapDiag.record(
                this,
                if (mediaShown) "点花→已展开播放器（${cost}ms）"
                else "点花→没东西可展开（队列 0 条、也没有播放器会话，${cost}ms）"
            )
            if (!hasMessages && IslandInbox.size == 0 && !mediaShown) {
                // 什么都开不出来时别把花也撤了：花在至少说明这里还有入口，
                // 「点一下花就消失」比「点了没反应」更让人以为坏了
                island.setBadge(0)
                DockBus.setBadge(0)
            }
        }, 0L)
    }

    private fun showLatestMessageForFlower() {
        val msg = IslandInbox.current() ?: return
        val prefs = IslandPrefs.load(this)
        island.setBadge(IslandInbox.size)
        if (IslandPrefs.systemUiHost(this) && IslandPrefs.hostInjected(this)) {
            // 和正常通知一样交给宿主：宿主窗口/注入胶囊会注册 CapsuleCountdown
            IslandBridge.showToHost(
                this, msg.title, msg.text, msg.pkg, msg.pending,
                preview = false, snapshot = prefs
            )
        } else {
            island.show(
                title = msg.title,
                text = msg.text,
                pkg = msg.pkg,
                pendingIntent = msg.pending,
                config = prefs,
                preview = false,
                animated = true
            )
        }
    }

    private fun showAppLayer(p: InboxPanelView) {
        panelMode = 1
        p.bindSharedTimer()
        p.showApps(
            groups = IslandInbox.appGroups(),
            onPick = { group ->
                IslandTapDiag.record(this, "面板点应用 ${group.pkg}")
                val conversations = IslandInbox.conversationsOf(group.pkg, group.user)
                // 这个应用只剩一个会话时，点应用行就是要进这个聊天；
                // 以前一律先切联系人层，看起来像「点了没反应」，还得再点一次。
                if (conversations.size == 1) {
                    openConversation(conversations.first(), "应用行直达")
                } else {
                    IslandTapDiag.recordEvent(
                        this, "CLICK", "应用行", "InboxPanel",
                        "进入联系人层 pkg=${group.pkg} user=${group.user} 会话=${conversations.size}"
                    )
                    showContactLayer(p, group.pkg, group.user)
                }
            },
            onSwipeDelete = { group ->
                // 左右滑删除整个应用（含分身）的消息，不跳转
                IslandInbox.removeApp(group.pkg, group.user)
                IslandInbox.persist(this)
                val left = IslandInbox.size
                island.setBadge(left)
                DockBus.setBadge(left)
                if (left == 0) afterInboxChanged() else syncHostFlower()
            },
            onClearAll = { clearAllMessages() }
        )
    }

    /**
     * 一键清空：只清当前层，不清别的层——
     * 应用层清空这几个应用的消息；联系人层只清当前这个应用（分身）下的会话；
     * 撤回胶囊层不响应清空。碎纸动画和撤回胶囊由 InboxPanelView 负责。
     */
    private fun clearAllMessages() {
        val snapshot: List<IslandMessage>
        when (panelMode) {
            1 -> {
                val groups = IslandInbox.appGroups()
                if (groups.isEmpty()) return
                snapshot = IslandInbox.all().filter { msg ->
                    groups.any { it.pkg == msg.pkg && it.user == msg.user }
                }
                groups.forEach { IslandInbox.removeApp(it.pkg, it.user) }
            }
            2 -> {
                val convs = IslandInbox.conversationsOf(panelPkg, panelUser)
                if (convs.isEmpty()) return
                snapshot = convs.flatMap { it.messages }
                convs.forEach { conv ->
                    IslandInbox.removeConversation(conv.pkg, conv.contact, conv.user)
                    if (conv.contact.isBlank()) IslandInbox.removeMessage(conv.last)
                }
            }
            else -> return
        }
        if (snapshot.isEmpty()) return
        lastCleared = snapshot
        lastScopeLayer = panelMode
        lastScopePkg = panelPkg
        lastScopeUser = panelUser
        if (IslandPrefs.load(this).clearNotifOnDismiss) {
            snapshot.forEach { clearSourceNotification(it) }
        }
        IslandInbox.persist(this)
        val left = IslandInbox.size
        island.setBadge(left)
        DockBus.setBadge(left)
        IslandTapDiag.recordEvent(
            this, "CLICK", "清空", "InboxPanel",
            "层=$panelMode 清=${snapshot.size} 剩=$left"
        )
        syncHostFlower()
        panel?.showUndo(snapshot.size, { undoClearAll() }, panelMode)
    }

    /** 撤回：把清空前的消息塞回收纳，回到清空前那一层，角标和花跟着回来 */
    private fun undoClearAll() {
        val snapshot = lastCleared
        if (snapshot.isEmpty()) return
        lastCleared = emptyList()
        val scopeLayer = lastScopeLayer
        val scopePkg = lastScopePkg
        val scopeUser = lastScopeUser
        lastScopeLayer = 0
        lastScopePkg = ""
        lastScopeUser = 0
        IslandInbox.restoreAll(snapshot)
        IslandInbox.persist(this)
        val left = IslandInbox.size
        island.setBadge(left)
        DockBus.setBadge(left)
        IslandTapDiag.recordEvent(this, "CLICK", "撤回", "InboxPanel", "恢复 $left 条")
        syncHostFlower()
        panel?.let { p ->
            if (!p.isShowing()) return@let
            when (scopeLayer) {
                1 -> showAppLayer(p)
                2 -> showContactLayer(p, scopePkg, scopeUser)
            }
            // 撤回是一次新露面：不能沿用上一轮的硬顶/截止时间，否则刚上移到位就被收走
            p.restartSharedTimerFresh()
        }
        runCatching {
            android.widget.Toast.makeText(this, "已恢复 $left 条消息", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** 点会话：只保留一条跳转实现，应用行直达和联系人行共用，顺带把跳转结果写进时间链路 */
    private fun openConversation(conv: IslandInbox.IslandConversation, source: String) {
        IslandTapDiag.record(this, "面板点会话 ${conv.pkg}/${conv.contact.take(6)}")
        val pi = conv.last.pending
            ?: IslandNotificationListener.livePending(conv.last.notifKey, conv.last.pkg)
        IslandTapDiag.record(this, "取到 pending=${pi != null}")
        IslandTapDiag.recordEvent(
            this, "JUMP", "会话", "InboxPanel",
            "$source pkg=${conv.pkg} user=${conv.user} pending=${pi != null}"
        )
        val opened = IslandLaunch.open(this, pi, conv.last.pkg, conv.last.push)
        IslandTapDiag.recordEvent(
            this, "JUMP", "会话", "InboxPanel",
            "$source 结果=${if (opened) "成功" else "失败"} pkg=${conv.pkg}"
        )
        clearSourceNotifications(conv)
        IslandInbox.removeConversation(conv.pkg, conv.contact, conv.user)
        if (conv.contact.isBlank()) IslandInbox.removeMessage(conv.last)
        IslandInbox.persist(this)
        afterInboxChanged()
    }

    /**
     * 胶囊里点掉/划走一条时，按开关决定要不要把通知栏那条原通知也撤掉。
     * 默认关：截获的消息继续留在通知栏，胶囊只是额外的一份收纳。
     */
    private fun clearSourceNotification(message: IslandMessage) {
        if (message.notifKey.isBlank()) return
        if (!IslandPrefs.load(this).clearNotifOnDismiss) return
        IslandNotificationListener.cancelFrom(this, message.notifKey)
    }

    /** 一个会话里可能有几条不同的通知 key，逐条撤 */
    private fun clearSourceNotifications(conv: IslandInbox.IslandConversation) {
        if (!IslandPrefs.load(this).clearNotifOnDismiss) return
        conv.messages.forEach { msg -> clearSourceNotification(msg) }
    }

    private fun showContactLayer(p: InboxPanelView, pkg: String, user: Int = 0) {
        panelMode = 2
        panelPkg = pkg
        panelUser = user
        p.bindSharedTimer()
        p.showContacts(
            pkg = pkg,
            user = user,
            conversations = IslandInbox.conversationsOf(pkg, user),
            onPick = { conv ->
                openConversation(conv, "联系人行")
            },
            onSwipeDelete = { conv ->
                clearSourceNotifications(conv)
                IslandInbox.removeConversation(conv.pkg, conv.contact, conv.user)
                if (conv.contact.isBlank()) IslandInbox.removeMessage(conv.last)
                IslandInbox.persist(this)
                val left = IslandInbox.size
                island.setBadge(left)
                DockBus.setBadge(left)
                if (left == 0) afterInboxChanged() else syncHostFlower()
            },
            onClearAll = { clearAllMessages() }
        )
    }

    /** 面板开着时来了新消息：400ms 合并一次，原地重建这一层（新胶囊自动排进来） */
    private fun schedulePanelRefresh() {
        if (pendingRefresh) return
        pendingRefresh = true
        handler.postDelayed({
            pendingRefresh = false
            val p = panel ?: return@postDelayed
            if (!p.isShowing()) return@postDelayed
            when (panelMode) {
                1 -> showAppLayer(p)
                2 -> showContactLayer(p, panelPkg, panelUser)
                else -> {}
            }
        }, 400L)
    }

    private fun appLabelOf(pkg: String): String = runCatching {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    /** 点列表里的某一条：跳应用 + 删这一条 */
    private fun openAndRemove(message: IslandMessage) {
        IslandLaunch.open(this, message.pending, message.pkg, message.push)
        clearSourceNotification(message)
        IslandInbox.removeMessage(message)
        IslandInbox.persist(this)
        shown = null
        afterInboxChanged()
    }

    /** 队列变了：角标重算、花跟着收或留 */
    private fun afterInboxChanged() {
        val left = IslandInbox.size
        island.setBadge(left)
        DockBus.setBadge(left)
        panel?.hide()
        abandonLocalWindow()
        syncHostFlower()
    }

    /**
     * 花的唯一权威。一条通路、一个负责人：
     * 宿主注入成功且真的有活窗 → 只由宿主画；否则只由 App 窗口画。
     * 两边都不画（有消息看不见花）和两边都画（双花）都必须被这里挡掉。
     */
    private fun syncHostFlower() {
        val count = IslandInbox.size
        val hostOwns = IslandPrefs.hostInjected(this)   // 已含「回执 10 分钟内 + host_windows > 0」
        // 有消息、或有音乐在播（展开/收起都算）→ 花要在
        val want = count > 0 || DockBus.mediaDocked || DockBus.musicLive
        if (!want) {
            DockBus.mediaDocked = false
            DockBus.mediaTap = null
        }
        IslandTapDiag.record(
            this,
            "画花通路=${if (hostOwns) "宿主" else "App"} 角标=$count 音乐收花=${DockBus.mediaDocked}"
        )
        if (hostOwns) {
            // 宿主独家：App 一丝窗口都不留
            island.dismissQuietly()
            if (IslandPrefs.systemUiHost(this)) {
                if (want) IslandBridge.hostFlower(this, count, DockBus.mediaDocked, DockBus.musicLive)
                else IslandBridge.hostFlower(this, -1, false, false)
            }
            return
        }
        // App 独家：宿主那条路不通，也不再尝试让宿主画，避免两边各画一朵
        if (IslandPrefs.systemUiHost(this)) IslandBridge.hostFlower(this, -1, false, false)
        if (want) {
            island.setBadge(count)
            island.showFlower(count, DockBus.mediaDocked || DockBus.musicLive, force = true)
        } else {
            island.setBadge(0)
            island.dismissQuietly()
        }
    }

    /**
     * 点「大胶囊」：跳转应用 → 删掉这条 → 同应用还有就接着显示下一条，没有就收成小花。
     */
    private fun onBigCapsuleTap() {
        IslandTapDiag.record(this, "点消息胶囊")
        val message = shown ?: return
        IslandTapDiag.recordEvent(
            this, "CLICK", "大胶囊", "App",
            "点消息 pkg=${message.pkg} user=${message.user} 音乐=${DockBus.mediaExpanded}"
        )
        val pi = message.pending
            ?: IslandNotificationListener.livePending(message.notifKey, message.pkg)
        val opened = IslandLaunch.open(this, pi, message.pkg, message.push)
        IslandTapDiag.recordEvent(
            this, "JUMP", "大胶囊会话", "App",
            "结果=${if (opened) "成功" else "失败"} pkg=${message.pkg} user=${message.user} pending=${pi != null}"
        )
        clearSourceNotification(message)
        IslandInbox.removeMessage(message)
        IslandInbox.persist(this)
        DockBus.setBadge(IslandInbox.size)
        shown = null
        IslandTapDiag.recordEvent(
            this, "REMOVE", "大胶囊消息", "App",
            "点击删除 pkg=${message.pkg} 队列=${IslandInbox.size}"
        )

        // 大胶囊不是队列：点掉当前这一条后只收当前，不自动换下一条。
        // 队列仍保留在小胶囊面板里，下一条新消息再来时才会重新进入这个单槽。
        IslandTapDiag.recordEvent(
            this, "HIDE", "大胶囊", "App",
            "点击删除后只收当前消息，不取下一条 队列=${IslandInbox.size}"
        )
        // 动画和小胶囊面板点击后一致：行依次右出 + 淡出，再摘窗收花。
        // 并且音乐岛不留在屏幕上——以前只收消息行，音乐还展开着，跟面板点击后的动作不一样。
        val big = BigCapsulePanelHost.peek()
        if (big?.hasWindow() == true) {
            big.collapseForJump()
        } else {
            IslandNotificationListener.hideMessageOnMedia()
        }
        abandonLocalWindow()
        syncHostFlower()
    }

    /** 把消息胶囊摆到收纳面板底边之下；面板刚显示时高度还没量出来，推迟一帧再校正 */
    private fun placeCapsuleBelowPanel() {
        // 已经收成花的旧窗不动：花走固定落位（FlowerSlot），让位只属于展开的消息胶囊。
        if (island.isFlowerMode()) return
        val gap = (8 * resources.displayMetrics.density).toInt()
        fun applyNow() {
            if (island.isFlowerMode()) return
            val below = panel?.bottomPx() ?: return
            island.placeAtY(below + gap)
        }
        applyNow()
        handler.postDelayed(::applyNow, 60L)
        handler.postDelayed(::applyNow, 200L)
    }

    /**
     * 大胶囊统一入口：音乐在时消息挂在音乐下面，音乐不在时消息自己占一行；
     * 两条都收在同一扇大胶囊面板里。成功时静默撤掉旧的独立消息窗口。
     */
    private fun showBigMessage(
        message: IslandMessage,
        onEntered: (() -> Unit)? = null
    ): Boolean {
        // 大胶囊面板是进程级唯一实例：监听器没连上也能由服务建，
        // 之后监听器接入音乐时复用同一块 rootStack，不再另开一扇消息窗。
        val bigPanel = BigCapsulePanelHost.obtain(this)
        val snapshot = IslandPrefs.load(this)
        val count = IslandInbox.countFor(message.pkg, message.user)
        val hadWindow = bigPanel.hasWindow()
        val ok = if (hadWindow) {
            bigPanel.showMessage(message, count, { onBigCapsuleTap() }, snapshot.messageDwellMs)
        } else {
            bigPanel.showMessageOnly(
                message, count, { onBigCapsuleTap() }, snapshot.messageDwellMs,
                snapshot, onEntered
            )
        }
        if (!ok) {
            IslandTapDiag.recordEvent(
                this, "FALLBACK", "大胶囊", "App",
                "大面板失败，回落旧窗口 pkg=${message.pkg}"
            )
            return false
        }
        if (hadWindow) {
            // 窗口本来就在：大胶囊只是新增一行，这一行自己左入 260ms，
            // 小胶囊的下移/新增要等它落位，不能同一帧一起动。
            onEntered?.let { handler.postDelayed(it, CapsuleSwipe.ENTER_MS + 40L) }
        }
        IslandTapDiag.recordEvent(
            this, "SCHED", "大胶囊面板", "BigCapsulePanelHost",
            "调度成功 pkg=${message.pkg} user=${message.user} ×${count}"
        )
        // 大面板自己持有当前消息；点它时 onBigCapsuleTap 读的就是这一条
        shown = message
        // 旧窗口如果已经收成花，就留着这朵花；只撤还挂着的独立消息大胶囊。
        if (!island.isFlowerMode()) island.dismissQuietly()
        return true
    }

    private fun showMessage(message: IslandMessage, preview: Boolean) {
        shown = message
        val prefs = IslandPrefs.load(this)
        island.setBadge(IslandInbox.size)
        island.show(
            title = message.title,
            text = message.text,
            pkg = message.pkg,
            pendingIntent = message.pending,
            config = prefs,
            preview = preview,
            animated = true
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            IslandBridge.ACTION_OPEN_INBOX -> {
                val tapAt = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_TAP_AT, 0L)
                val duration = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_COLLAPSE_MS, 0L)
                openPanelFromFlower(
                    if (tapAt > 0L) tapAt else android.os.SystemClock.uptimeMillis(),
                    if (duration > 0L) duration else IslandPrefs.load(this).mediaCollapseMs
                )
                return START_STICKY
            }
            ACTION_SHOW_ISLAND -> {
                // hook 转发的副本不带用户空间（默认算机主），分身通知会因此多出一条「微信」。
                // 监听器已连着时一律丢掉副本：它带 userId / key / PendingIntent，信息更全。
                if (intent.getBooleanExtra(EXTRA_FROM_HOOK, false) &&
                    IslandNotificationListener.connected
                ) {
                    IslandTapDiag.record(this, "忽略 hook 副本（监听器已在收）")
                    return START_STICKY
                }
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                val preview = intent.getBooleanExtra(EXTRA_PREVIEW, false)
                val user = intent.getIntExtra(EXTRA_USER, 0)
                val nav = intent.getBooleanExtra(EXTRA_NAV, false)
                val fromPush = intent.getBooleanExtra(EXTRA_PUSH, false)
                val notifKey = intent.getStringExtra(EXTRA_NOTIF_KEY).orEmpty()
                if (!preview) {
                    IslandTapDiag.recordEvent(
                        this, "RECV", "通知", "App",
                        "收到 pkg=$pkg user=$user key=${notifKey.take(18)} title=${title.take(14)}"
                    )
                }

                val pendingForInbox = readPendingIntent(intent)
                val code = intent.getStringExtra(EXTRA_CODE)
                val avatarBytes = intent.getByteArrayExtra(EXTRA_AVATAR)
                if (!preview) {
                    if (avatarBytes != null && avatarBytes.isNotEmpty()) {
                        runCatching {
                            val bmp = android.graphics.BitmapFactory
                                .decodeByteArray(avatarBytes, 0, avatarBytes.size)
                            if (bmp != null) {
                                IslandAvatarCache.put(
                                    IslandAvatarCache.key(pkg, user, title), bmp
                                )
                            }
                        }
                    }
                    val message = IslandMessage(
                        pkg, title, text, System.currentTimeMillis(),
                        pendingForInbox, pinned = !code.isNullOrBlank(), user = user,
                        notifKey = notifKey, nav = nav, push = fromPush
                    )
                    shown = message
                    IslandInbox.add(message)
                    IslandInbox.persist(this)
                    // B：面板开着时，先把当前层刷成最新（可能多出一行蓝色胶囊），
                    // 等这一帧量完新高度，再把新消息大胶囊放到面板下面，避免它按旧底边落位后
                    // 被新补上来的那一行叠住。
                    val p = panel
                    if (p?.isShowing() == true && !preview) {
                        island.setBadge(IslandInbox.size)
                        DockBus.setBadge(IslandInbox.size)
                        // 已经在下移/收起的途中又来了新消息：先把收起撤掉，
                        // 否则会看到「小胶囊先右出、大胶囊后左入」。
                        p.cancelHideForNewMessage()
                        // 已展开时的口径：小胶囊先下移让位 → 大胶囊入场 → 最后补这一行。
                        // 大胶囊窗口先建好停在屏外（deferEnter），等让位动画结束再放行。
                        val bigPanel = BigCapsulePanelHost.obtain(this)
                        val newWindow = !bigPanel.hasWindow()
                        if (newWindow) DockBus.deferEnter = true
                        val entered = showBigMessage(message) {
                            if (p.isShowing()) {
                                // 大胶囊已经落位：最后才把这一行刷新进列表。
                                // 原地更新自己做「新增行」动画，这里不再重复播一次。
                                when (panelMode) {
                                    2 -> showContactLayer(p, panelPkg, panelUser)
                                    else -> showAppLayer(p)
                                }
                                p.postAfterLayout { if (p.isShowing()) p.reposition() }
                            }
                        }
                        if (entered) {
                            if (newWindow) {
                                p.reposition(animated = true) {
                                    bigPanel.startDeferredEnter()
                                }
                            }
                            return START_STICKY
                        }
                        DockBus.deferEnter = false
                        DockBus.holdPanelYield = false
                        p.postAfterLayout {
                            if (!p.isShowing()) return@postAfterLayout
                            val below = p.bottomPx()?.plus((8 * resources.displayMetrics.density).toInt()) ?: -1
                            val prefs = IslandPrefs.load(this)
                            island.show(
                                title = title,
                                text = text,
                                pkg = pkg,
                                pendingIntent = pendingForInbox,
                                config = prefs,
                                preview = false,
                                animated = true,
                                yOverridePx = below
                            )
                            placeCapsuleBelowPanel()
                        }
                        return START_STICKY
                    }

                    // 没有面板时也一样：消息进大胶囊面板，不再另开一扇消息窗口。
                    // 监听器没起来时才继续走宿主/本地旧路径。
                    if (showBigMessage(message)) return START_STICKY
                }

                code?.takeIf { it.isNotBlank() }?.let { copyCode(it) }

                val prefs = IslandPrefs.load(this)
                val config = IslandPrefs.Snapshot(
                    yDp = intent.getIntExtra(EXTRA_Y_DP, prefs.yDp),
                    xDp = intent.getIntExtra(EXTRA_X_DP, prefs.xDp),
                    widthPercent = intent.getIntExtra(EXTRA_WIDTH_PERCENT, prefs.widthPercent),
                    dockDp = intent.getIntExtra(EXTRA_DOCK_DP, prefs.dockDp),
                    dockXDp = intent.getIntExtra(EXTRA_DOCK_X_DP, prefs.dockXDp),
                    dockYDp = intent.getIntExtra(EXTRA_DOCK_Y_DP, prefs.dockYDp),
                    messageDwellMs = prefs.messageDwellMs,
                    mediaCollapseMs = prefs.mediaCollapseMs,
                    animationsEnabled = prefs.animationsEnabled
                )
                val pending = readPendingIntent(intent)

                if (IslandPrefs.systemUiHost(this)) {
                    IslandTapDiag.recordEvent(
                        this, "SHOW", "宿主大胶囊", "StatusBarIsland/宿主",
                        "pkg=$pkg preview=$preview 走宿主"
                    )
                    // 先请 SystemUI 进程渲染（系统窗口类型，能压住状态栏）。
                    // 曾经收到过类型 >2000 的回执，就不再本地补渲染：两边同时画会叠出双花、闪一下又消失。
                    val trusted = isHostTrusted()
                    hostAckAt = 0L
                    IslandBridge.showToHost(this, title, text, pkg, pending, preview, config)
                    if (!trusted) {
                        handler.postDelayed({
                            if (hostAckAt == 0L) {
                                Log.d("DynamicIsland", "host ack timeout, fallback to local window")
                                renderLocal(title, text, pkg, pending, config, preview)
                            }
                        }, 500L)
                    }
                } else {
                    renderLocal(title, text, pkg, pending, config, preview)
                }
            }
            ACTION_HIDE_PREVIEW -> {
                island.hidePreviewIfShowing()
            }
            ACTION_HIDE_ISLAND -> {
                panel?.hide()
                island.hide()
                if (IslandInbox.size == 0) {
                    DockBus.setBadge(0)
                    DockBus.remove()
                } else {
                    DockBus.messageTap = { toggleControlPanel() }
                    DockBus.dock(this, IslandPrefs.load(this).dockDp, IslandInbox.size, false)
                }
            }
            IslandBridge.ACTION_OPEN_PANEL -> toggleControlPanel()
            IslandBridge.ACTION_SHOW_FLOWER -> {
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val pkg = intent.getStringExtra(EXTRA_PKG).orEmpty()
                val pending = readPendingIntent(intent)
                if (title.isNotBlank() || text.isNotBlank()) {
                    IslandInbox.add(
                        IslandMessage(pkg, title, text, System.currentTimeMillis(), pending)
                    )
                    IslandInbox.persist(this)
                }
                val snapshot = IslandPrefs.load(this)
                DockBus.messageTap = { toggleControlPanel() }
                DockBus.dock(this, snapshot.dockDp, IslandInbox.size, useSystemWindow = false)
            }
        }
        return START_NOT_STICKY
    }

    /**
     * 宿主此刻是否真的在画：窗口类型 >2000、回执 10 分钟内、自报活窗数 > 0。
     * 只要不满足就当注入失败——消息不再干等一个不会应答的宿主，直接由 App 自己画。
     */
    private fun isHostTrusted(): Boolean = IslandPrefs.hostInjected(this)

    /** 记下宿主回执：谁应答、用的哪个窗口类型，主界面直接读出来给用户看 */
    private fun saveHostState(windowType: Int) {
        if (windowType == 0) return
        getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
            .putLong(IslandPrefs.KEY_HOST_ACK_AT, System.currentTimeMillis())
            .putInt(IslandPrefs.KEY_HOST_WINDOW_TYPE, windowType)
            .apply()
    }

    /** 验证码自动进剪贴板；系统限制后台写剪贴板时只提示，不阻断收纳 */
    private fun copyCode(code: String) {
        val ok = runCatching {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("验证码", code))
        }.isSuccess
        runCatching {
            android.widget.Toast.makeText(
                this,
                if (ok) "验证码 $code 已复制" else "验证码 $code（复制被系统拦，请手动记）",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun renderLocal(
        title: String,
        text: String,
        pkg: String,
        pendingIntent: PendingIntent?,
        config: IslandPrefs.Snapshot,
        preview: Boolean
    ) {
        island.setBadge(IslandInbox.size)
        island.show(
            title = title,
            text = text,
            pkg = pkg,
            pendingIntent = pendingIntent,
            config = config,
            preview = preview,
            animated = true
        )
    }

    private var controlPanel: ControlPanelView? = null

    /** 点状态栏时间 → 弹出控制面板（消息 + 状态栏开关） */
    fun toggleControlPanel() {
        if (!IslandPrefs.controlPanelEnabled(this)) {
            IslandTapDiag.record(this, "控制面板已关闭，忽略这次弹出")
            controlPanel?.hide()
            return
        }
        controlPanel = controlPanel ?: ControlPanelView(this, systemWindow = false)
        controlPanel?.toggle()
    }

    /** 接收 SystemUI 宿主的回执，确认「接管状态栏」这条路真的有人接 */
    private fun onRemoteCapsuleTimer(intent: Intent) {
        val event = intent.getIntExtra(IslandBridge.EXTRA_CAPSULE_EVENT, 0)
        val duration = intent.getLongExtra(IslandBridge.EXTRA_CAPSULE_DURATION, 3000L)
        val deadline = intent.getLongExtra(IslandBridge.EXTRA_CAPSULE_DEADLINE, 0L)
        when (event) {
            IslandBridge.CAPSULE_EVENT_SHOW -> CapsuleCountdown.remoteShow(duration, deadline)
            IslandBridge.CAPSULE_EVENT_DOWN -> CapsuleCountdown.remoteTouchDown()
            IslandBridge.CAPSULE_EVENT_UP -> CapsuleCountdown.remoteTouchUp(duration, deadline)
            IslandBridge.CAPSULE_EVENT_COLLAPSE -> CapsuleCountdown.remoteCollapse()
        }
    }

    private fun registerAckReceiver() {
        if (ackReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == IslandBridge.ACTION_CAPSULE_TIMER) {
                    onRemoteCapsuleTimer(intent)
                    return
                }
                if (action == IslandBridge.ACTION_STACK_PROBE) {
                    val text = intent.getStringExtra(IslandBridge.EXTRA_STACK_PROBE)
                    if (!text.isNullOrBlank()) {
                        val key = if (intent.getBooleanExtra(IslandBridge.EXTRA_STACK_PROBE_BEST, false))
                            IslandPrefs.KEY_STACK_PROBE_BEST else IslandPrefs.KEY_STACK_PROBE
                        val editor = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                            .putString(key, text)
                        editor.apply()
                    }
                    return
                }
                if (action == IslandBridge.ACTION_HOST_ACK ||
                    action == IslandBridge.ACTION_PONG
                ) {
                    hostAckAt = System.currentTimeMillis()
                    val type = if (action == IslandBridge.ACTION_PONG ||
                        action == IslandBridge.ACTION_HOST_ACK
                    ) {
                        intent.getIntExtra(IslandBridge.EXTRA_WINDOW_TYPE, 0)
                    } else 0
                    if (action == IslandBridge.ACTION_PONG) {
                        val diag = intent.getStringExtra(IslandBridge.EXTRA_HOST_DIAG)
                        if (!diag.isNullOrBlank()) {
                            getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                                .putString(IslandPrefs.KEY_HOST_DIAG, diag).apply()
                        }
                    }
                    saveHostState(type)
                    // 宿主自报活窗数：0 就不许 App 让位，否则屏幕上会一朵花都没有
                    val hostWindows = intent.getIntExtra(IslandBridge.EXTRA_HOST_WINDOWS, -1)
                    if (hostWindows >= 0) {
                        getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                            .putInt(IslandPrefs.KEY_HOST_WINDOWS, hostWindows).apply()
                    }
                    // 通路二选一：宿主有活窗/注入层在画 → 本地撤干净；
                    // 只有宿主真的没有画花的能力（既没窗、也不是 9999 注入）才允许 App 补花。
                    // 之前只看 host_windows：宿主撤掉大胶囊窗口时回一条 0，App 就以为没人画，
                    // 自己又开一朵 2038 花 —— 那朵在状态栏下面点不动，还会和注入花叠在一起。
                    val want = IslandInbox.size > 0 || DockBus.mediaDocked || DockBus.musicLive
                    val hostDrawsNow = type == 9999 || IslandPrefs.hostInjected(this@IslandOverlayService)
                    if (hostWindows > 0 || hostDrawsNow) {
                        island.dismissQuietly()
                        // 心跳自愈：宿主每 2 分钟回一条 ACK，这里把 App 的真实队列/音乐态
                        // 重新推给它。宿主进程被重启、上一次 -1 把 lastBadge 清掉、
                        // 或者收花广播丢了，都能靠这条把「16 条消息却没花 / 在播却没唱片」补回来。
                        if (type == 9999) {
                            if (want) {
                                IslandBridge.hostFlower(
                                    this@IslandOverlayService,
                                    IslandInbox.size,
                                    DockBus.mediaDocked,
                                    DockBus.musicLive
                                )
                            } else {
                                IslandBridge.hostFlower(this@IslandOverlayService, -1, false, false)
                            }
                        }
                    } else if (hostWindows == 0) {
                        IslandTapDiag.record(this@IslandOverlayService, "宿主无活窗且非注入，App 补花")
                        if (want) {
                            island.setBadge(IslandInbox.size)
                            island.showFlower(IslandInbox.size, DockBus.mediaDocked, force = true)
                        }
                    }
                    Log.d("DynamicIsland", "host ${if (action == IslandBridge.ACTION_PONG) "pong" else "ack"} type=$type")
                } else if (action == IslandBridge.ACTION_HOST_FLOWER_STATE) {
                    IslandPrefs.setHostFlowerVisible(
                        this@IslandOverlayService,
                        intent.getBooleanExtra(IslandBridge.EXTRA_HOST_FLOWER, false)
                    )
                } else if (action == IslandBridge.ACTION_CLEAR_INBOX) {
                    // 宿主那边滑删了花：把队列一起清掉，别让角标和内容各说一套
                    IslandInbox.wipe(this@IslandOverlayService)
                    island.setBadge(0)
                    DockBus.setBadge(0)
                    island.dismissQuietly()
                    IslandTapDiag.record(this@IslandOverlayService, "收到宿主滑删，已清空收纳")
                } else if (action == IslandBridge.ACTION_GAME_SUPPRESS) {
                    // 宿主判定横屏游戏：App 这边的大面板、花、收纳面板一起收，
                    // App 进程自己拿不到前台包名，只能听宿主的
                    val on = intent.getBooleanExtra(IslandBridge.EXTRA_GAME_SUPPRESS, false)
                    GameGuard.setExternal(on)
                    IslandTapDiag.record(this@IslandOverlayService, if (on) "横屏游戏：整套收起" else "退出横屏游戏：恢复")
                    if (on) {
                        runCatching { island.hide() }
                        panel?.let { runCatching { it.hide("横屏游戏") } }
                        runCatching { BigCapsulePanelHost.peek()?.hide() }
                        controlPanel?.let { runCatching { it.hide() } }
                    }
                } else if (action == IslandBridge.ACTION_REQUEST_CONFIG) {
                    // 宿主刚起来、手里没有配置：把当前位置/尺寸补给它，花才不会按默认值画
                    IslandBridge.updateConfig(this@IslandOverlayService, IslandPrefs.load(this@IslandOverlayService))
                    IslandTapDiag.record(this@IslandOverlayService, "宿主索要配置，已补发")
                } else if (action == IslandBridge.ACTION_OPEN_PANEL) {
                    toggleControlPanel()
                } else if (action == IslandBridge.ACTION_OPEN_INBOX) {
                    val tapAt = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_TAP_AT, 0L)
                    val duration = intent.getLongExtra(IslandBridge.EXTRA_FLOWER_COLLAPSE_MS, 0L)
                    openPanelFromFlower(
                        if (tapAt > 0L) tapAt else android.os.SystemClock.uptimeMillis(),
                        if (duration > 0L) duration else IslandPrefs.load(this@IslandOverlayService).mediaCollapseMs
                    )
                } else if (action == IslandBridge.ACTION_MINI_JUMP_ACK) {
                    // 只信系统进程的应答，别的应用发来的 ACK 不能把我们的小窗兜底吞掉
                    val sender = if (android.os.Build.VERSION.SDK_INT >= 34) {
                        runCatching { getSentFromUid() }.getOrDefault(-1)
                    } else -1
                    val system = sender == 1000 || sender == 0
                    if (system || sender == -1) {
                        IslandLaunch.markMiniAck(
                            started = intent.getBooleanExtra(IslandBridge.EXTRA_STARTED, true),
                            reason = intent.getStringExtra(IslandBridge.EXTRA_REASON).orEmpty()
                        )
                    }
                }
            }
        }
        ackReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(IslandBridge.ACTION_HOST_ACK)
            addAction(IslandBridge.ACTION_PONG)
            addAction(IslandBridge.ACTION_CAPSULE_TIMER)
            addAction(IslandBridge.ACTION_STACK_PROBE)
            addAction(IslandBridge.ACTION_OPEN_PANEL)
            addAction(IslandBridge.ACTION_OPEN_INBOX)
            addAction(IslandBridge.ACTION_MINI_JUMP_ACK)
            addAction(IslandBridge.ACTION_HOST_FLOWER_STATE)
            addAction(IslandBridge.ACTION_REQUEST_CONFIG)
            addAction(IslandBridge.ACTION_CLEAR_INBOX)
            addAction(IslandBridge.ACTION_GAME_SUPPRESS)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(receiver, filter)
            }
        }.onFailure { Log.d("DynamicIsland", "ack register failed: ${it.message}") }
    }

    private fun readPendingIntent(intent: Intent): PendingIntent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_PENDING_INTENT, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_PENDING_INTENT)
        }

    override fun onDestroy() {
        ackReceiver?.let { runCatching { unregisterReceiver(it) } }
        ackReceiver = null
        panel?.destroy()
        panel = null
        controlPanel?.destroy()
        controlPanel = null
        island.destroy()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
