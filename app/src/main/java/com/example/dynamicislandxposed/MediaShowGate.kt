package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.media.session.MediaController
import android.os.SystemClock
import android.util.Log
import android.view.View

/**
 * 音乐大胶囊的展示入口与「能不能弹出来」门控。
 *
 * 只负责 show()/showFromSession() 的抑制判断（划走暂停、收起、手动隐藏、整组超时、
 * 自动弹出开关、新会话/新播放解除）以及唤起窗口与渲染的调用顺序；
 * 窗口创建、布局计时、渲染实现和退场仍由主类及既有模块负责。
 */
internal class MediaShowGate(private val host: Host) {

    interface Host {
        val context: Context
        var lastSnapshot: IslandPrefs.Snapshot
        var lastNotification: Notification?
        val root: View?
        fun musicRowVisible(): Boolean
        fun playingNowOf(pkg: String): Boolean
        var lastPlayingSeen: Boolean
        var dismissedPkg: String?
        val pausedAwayGate: MediaPausedAwayGate
        var collapsed: Boolean
        var manuallyCollapsed: Boolean
        var suppressed: Boolean
        var musicRowHiddenByUser: Boolean
        var musicRowTimedOut: Boolean
        fun sessionStatePlaying(): Boolean
        val sessionIdentity: MediaSessionIdentityMemory
        var userExpanded: Boolean
        val progressController: MediaProgressController
        var musicTimedOutAt: Long
        var currentPkg: String
        var closing: Boolean
        val musicBlock: View?
        fun ensureWindow(snapshot: IslandPrefs.Snapshot, force: Boolean = false): Boolean
        fun fillMusicContentIfPossible()
        fun syncWindowHeight()
        fun render(notification: Notification, pkg: String)
        fun animateMusicRowIn()
        fun mirrorTick()
        fun isPlayingState(ctrl: MediaController?): Boolean
        fun bindControllerDirect(controller: MediaController)
        fun renderFromSession(controller: MediaController, pkg: String)
        fun scheduleAutoCollapse()
        val docked: Boolean
        fun isMessageShowing(): Boolean
        fun isTitleOrButtonsEmpty(): Boolean
    }

    fun show(
        notification: Notification,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean {
        HostBigMirror.arrive()
        if (CapsuleInterruptHold.active()) {
            IslandTapDiag.recordEvent(
                host.context, "SKIP", "音乐胶囊", "CapsuleInterrupt",
                "面板/实况展开期间不弹回 pkg=$pkg（${CapsuleInterruptHold.stateText()}）"
            )
            return false
        }
        // 透镜档要拿背景快照才能折射；磨砂关着时以前这里不抓，结果行底板只有一层色，
        // 看着就是「小胶囊没变」。dev-725 起透镜开也补拍，并保持实时补帧。
        if (GlassStyle.lensOn(host.context)) {
            runCatching { GlassSnapshot.ensureFresh(host.context) }
            runCatching { GlassSnapshot.startLive(host.context) }
        }
        host.lastSnapshot = snapshot
        host.lastNotification = notification
        // 轮询/歌词刷新会反复走 show：只有第一次把窗口建出来时才启动回缩倒计时，
        // 否则每 1.2 秒刷新一次就把 3 秒重新数一遍，音乐岛永远不收。
        val wasShowing = host.root != null
        val musicWasShowing = host.musicRowVisible()
        // 暂停 → 播放 的真实跃迁（只在这一次 show 上有效）
        val playingNow = host.playingNowOf(pkg)
        val justStartedPlaying = playingNow && !host.lastPlayingSeen
        host.lastPlayingSeen = playingNow

        if (host.dismissedPkg == pkg && !force) {
            if (!justStartedPlaying) {
                IslandTapDiag.recordEvent(
                    host.context, "PAUSE", "大胶囊面板", "MediaIslandView",
                    "$pkg 已由 dismissFor 收起，刷新不再重建"
                )
                return false
            }
            // 用户自己点了播放：这是新的一次播放，解除 dismissFor 的抑制
            host.dismissedPkg = null
            IslandTapDiag.recordEvent(
                host.context, "SHOW", "大胶囊面板", "MediaIslandView",
                "$pkg 暂停→播放，解除 dismissFor 抑制"
            )
        }
        if (force) {
            host.pausedAwayGate.reset()
            host.collapsed = false
            host.manuallyCollapsed = false
            host.suppressed = false
            host.musicRowHiddenByUser = false
            host.musicRowTimedOut = false
            host.dismissedPkg = null
            // 注意：force 只表示「允许显示」，不代表用户手动点开。
            // 之前这里把它当成用户展开，换歌自动弹出的那一次会把 userExpanded 置真，
            // 之后 scheduleAutoCollapse() 一路 return，胶囊就再也不回缩了。
        }

        // 左右滑「暂停 + 关岛」之后，暂停状态的刷新通知不能再把岛拉回来。
        // 关键：不能只看 sessionStatePlaying()——pause() 是异步的，刚划走时状态可能还是 playing，
        // 以前这里就把它当成「用户重新播放」，2 秒后音乐岛又自己弹回来（20:52:19.137）。
        if (!force && host.pausedAwayGate.isAway) {
            when (host.pausedAwayGate.evaluate(pkg, false, host.sessionStatePlaying())) {
                MediaPausedAwayGate.Decision.IGNORE_PAUSED -> {
                    host.lastPlayingSeen = false
                    IslandNotificationListener.record("$pkg 已划走暂停，忽略暂停态刷新")
                    return false
                }
                MediaPausedAwayGate.Decision.IGNORE_PENDING_PAUSE -> {
                    IslandNotificationListener.record("$pkg 横滑 pause 尚未落地，忽略同一轮播放刷新")
                    return false
                }
                MediaPausedAwayGate.Decision.ALLOW -> Unit
            }
        }

        // 设置页「开始播放时自动弹出」：关掉时没有窗口就不再自己建，
        // 只允许刷新已有窗口；点花/强制通路（force）不受这条限制。
        if (!force && host.root == null && !snapshot.mediaAutoPop) {
            IslandNotificationListener.record("$pkg 自动弹出已关闭，忽略（无窗口）")
            return false
        }

        // 换了媒体会话 / 换了歌，才算新一轮，允许重新弹出
        val tokenId = runCatching { MediaTrackIdentity.sessionTokenId(notification) }.getOrNull()
        val title = notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        // 只有换了一个全新的媒体会话（换播放器 / 应用重新起播放）才允许自己弹出来；
        // 同一播放器里换歌、换歌词一律保持用户手动收起的状态。
        // 「未知」（lastTokenId 为空，比如刚销毁过窗口）不能当成「新会话」。
        val newSession = MediaTrackIdentity.isNewSession(tokenId, host.sessionIdentity.lastTokenId)
        if (newSession) {
            host.suppressed = false
            host.collapsed = false
            host.manuallyCollapsed = false
            host.musicRowHiddenByUser = false
            host.musicRowTimedOut = false
            host.userExpanded = false
            host.dismissedPkg = null
            host.progressController.clearSeekTarget()
            Log.d("DynamicIsland", "media new session: $title")
        }
        host.sessionIdentity.rememberToken(tokenId)
        host.sessionIdentity.rememberNotificationTitle(title)

        // 整组超时把音乐行收掉后，同一首歌的歌词/进度刷新不能再把它重建出来。
        // 换歌、换会话、用户点开才解除；暂停→播放属于一次真实的新播放，也放行。
        if (host.musicRowTimedOut && !force) {
            // 连换章/换歌词也不能把行重建：只有真正的新会话、
            // 用户点开、或暂停→播放才算新的一次播放。
            // 但「到点后 1.5 秒内的暂停→播放」不算：那是收行时摘 controller 造成的状态抖动。
            val age = SystemClock.uptimeMillis() - host.musicTimedOutAt
            if (justStartedPlaying && age >= REVIVE_HOLD_MS) {
                host.musicRowTimedOut = false
            } else {
                IslandTapDiag.recordEvent(
                    host.context, "SKIP", "音乐行", "MediaIslandView",
                    "整组已超时收行，忽略刷新重建 pkg=$pkg 距到点=${age}ms 抖动=${justStartedPlaying}"
                )
                return host.root != null
            }
        }

        if (host.musicRowHiddenByUser && !force) {
            // 只是把音乐行滑走：窗口里若还有消息就保持原样，不再重建音乐行。
            return host.root != null
        }

        if (host.suppressed) {
            IslandNotificationListener.record("$pkg 音乐岛被划走抑制，跳过")
            return false
        }

        host.currentPkg = pkg
        // 收进花朵之后同一首曲子不再自己弹出来；但如果连花朵都没有（注入模式），
        // 就没有地方能点开它，这时候必须允许重新显示，否则音乐控制就彻底不见了
        // 收起后同一首歌的任何刷新都不许弹出来（换歌词弹岛就是从这里漏进去的）。
        // 这里不再看 hasHome()：宿主那朵花经常自报「注入花=无」，一判假就顺手把收起的岛
        // 重新建出来 —— 那就是「换歌词自动弹出」的另一半原因。只有换歌（force 由用户点开）
        // 才允许重新弹出。
        // 收起之后只认「用户点开」（force）。换歌、换歌词、进度、封面一律不再自动弹，
        // 之前留了 trackChanged 这个例外，而有的播放器把歌词写进元数据，等于每一句都算换歌。
        if (host.collapsed && !force) {
            // 收起之后「暂停 → 播放」是一次真实的新播放：按「开始播放时自动弹出」重新展开。
            // 之前这里一律 return，用户收起音乐岛、暂停、再点播放时胶囊就再也不出来了。
            if (justStartedPlaying && snapshot.mediaAutoPop) {
                host.collapsed = false
                host.manuallyCollapsed = false
                host.suppressed = false
                host.musicRowHiddenByUser = false
                IslandTapDiag.recordEvent(
                    host.context, "SHOW", "大胶囊面板", "MediaIslandView",
                    "$pkg 暂停→播放，按自动弹出重新展开"
                )
            } else {
                DockBus.setBadge(IslandInbox.size)
                return true
            }
        }
        if (!host.ensureWindow(snapshot, force = force)) {
            IslandNotificationListener.record("$pkg 音乐岛建窗失败")
            IslandTapDiag.record(host.context, "音乐岛建窗失败 $pkg")
            return false
        }
        host.closing = false
        // 只有消息的窗口要先恢复音乐行；音乐行在时保持不变。高度由 syncWindowHeight 统一算。
        host.musicBlock?.visibility = View.VISIBLE
        // 复用已有窗口（例如消息胶囊在屏）时 ensureWindow 会提前返回，不会执行建窗里的
        // musicLive 同步和 FlowerCarrier.refresh；若这里不补，花上的音乐盒要等 5 秒轮询才展开。
        val liveChanged = DockBus.musicLive != playingNow
        DockBus.musicLive = playingNow
        if (liveChanged || (wasShowing && !musicWasShowing)) {
            runCatching { FlowerCarrier.refresh(host.context, "音乐展开即时切音乐盒") }
        }
        // App 进程也试一次：宿主没权限时，这里还能兜一手（多半也起不来，失败只写状态）
        runCatching { SpectrumTap.start(host.context) }
        // 已经收成花朵时不自动展开，只在用户点花朵时才弹出。
        // 但收在花里时也必须先把内容填好：番茄畅听这类通知 extras 为空，
        // 等用户点花再走 undock/showFromSession 时如果只看缓存通知，就会展开成“黑壳”。
        if (host.docked) {
            host.fillMusicContentIfPossible()
            return true
        }
        host.syncWindowHeight()
        DockBus.mediaExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        IslandTapDiag.record(host.context, "音乐岛显示 $pkg collapsed=${host.collapsed} docked=${host.docked}")
        IslandNotificationListener.record("$pkg 音乐岛显示：${title.take(12)}")
        // 先把回缩计时注册好，再走渲染：自定义通知（番茄畅听等）render 里任何一步抛异常时，
        // 窗口已经建出来了，不能因此留下「有窗、没计时、永不收起」的半截状态。
        if (!wasShowing || !musicWasShowing || force) {
            IslandTapDiag.recordEvent(
                host.context, "SHOW", "大胶囊面板", "MediaIslandView",
                "音乐行 高=${DockBus.bigPanelHeightDp}dp force=$force 消息=${host.isMessageShowing()}"
            )
            host.scheduleAutoCollapse()
        }
        runCatching { host.render(notification, pkg) }.onFailure {
            MediaRenderDiagnostics.record(host.context, "RENDER", "通知渲染异常", it)
        }
        // dev-940：自定义通知（如番茄畅听）extras 可能整包为空，render 里只剩会话兜底；
        // 若会话这一拍也还没就绪，至少把应用名/包名和三个控制键补齐，绝不能留一条无字空胶囊。
        if (host.isTitleOrButtonsEmpty()) {
            runCatching { host.fillMusicContentIfPossible() }.onFailure {
                MediaRenderDiagnostics.record(host.context, "RENDER", "兜底填充异常", it)
            }
        }
        // 窗口本来就在、音乐行是这次才出现的：按「新增」口径从左侧切入
        if (wasShowing && !musicWasShowing) host.animateMusicRowIn()
        // 歌词/进度每 1.2s 走一次 show()，这里必须补一 tick，宿主的行才会跟着换字
        host.mirrorTick()
        return true
    }

    /**
     * 方案 A：不依赖通知，直接从系统活跃 MediaSession 拉起胶囊。
     * QQ 音乐 / 番茄畅听这类只挂会话、不发通知的应用走这条路。
     */
    fun showFromSession(
        controller: MediaController,
        pkg: String,
        snapshot: IslandPrefs.Snapshot,
        force: Boolean = false
    ): Boolean {
        if (CapsuleInterruptHold.active()) {
            IslandTapDiag.recordEvent(
                host.context, "SKIP", "音乐胶囊", "CapsuleInterrupt",
                "面板/实况展开期间不弹回 会话 pkg=$pkg（${CapsuleInterruptHold.stateText()}）"
            )
            return false
        }
        HostBigMirror.arrive()
        host.lastSnapshot = snapshot
        val wasShowing = host.root != null
        val musicWasShowing = host.musicRowVisible()
        val playingNow = host.isPlayingState(controller)
        val justStartedPlaying = playingNow && !host.lastPlayingSeen
        host.lastPlayingSeen = playingNow
        if (host.dismissedPkg == pkg && !force) {
            if (!justStartedPlaying) return false
            host.dismissedPkg = null
            IslandTapDiag.recordEvent(
                host.context, "SHOW", "大胶囊面板", "MediaIslandView",
                "$pkg 暂停→播放（会话），解除 dismissFor 抑制"
            )
        }
        if (!force && host.pausedAwayGate.isAway) {
            when (host.pausedAwayGate.evaluate(pkg, false, playingNow)) {
                MediaPausedAwayGate.Decision.IGNORE_PAUSED -> {
                    host.lastPlayingSeen = false
                    return false
                }
                MediaPausedAwayGate.Decision.IGNORE_PENDING_PAUSE -> return false
                MediaPausedAwayGate.Decision.ALLOW -> Unit
            }
        }
        if (force) {
            host.pausedAwayGate.reset()
            host.collapsed = false
            host.manuallyCollapsed = false
            host.suppressed = false
            host.musicRowHiddenByUser = false
            host.musicRowTimedOut = false
            host.dismissedPkg = null
        }

        // 同 show()：自动弹出关掉时只刷新已有窗口，不再新建
        if (!force && host.root == null && !snapshot.mediaAutoPop) {
            IslandNotificationListener.record("$pkg 自动弹出已关闭，忽略（无窗口）")
            return false
        }

        val newSession = host.currentPkg != pkg
        if (newSession) {
            host.suppressed = false
            host.collapsed = false
            host.manuallyCollapsed = false
            host.musicRowHiddenByUser = false
            host.musicRowTimedOut = false
            host.userExpanded = false
            host.dismissedPkg = null
            host.progressController.clearSeekTarget()
        }
        if (host.musicRowHiddenByUser && !force) return host.root != null
        if (host.suppressed) return false
        host.currentPkg = pkg

        // 与 show() 同口径：整组超时收掉音乐行后，同一首歌的会话状态刷新不能把行长回来。
        if (host.musicRowTimedOut && !force) {
            // 同 show()：换章/换歌词不算新播放，只有新会话、点开或暂停→播放才解除；
            // 到点后 1.5 秒内的「暂停→播放」按状态抖动处理，不解除。
            val age = SystemClock.uptimeMillis() - host.musicTimedOutAt
            if (justStartedPlaying && age >= REVIVE_HOLD_MS) {
                host.musicRowTimedOut = false
            } else {
                IslandTapDiag.recordEvent(
                    host.context, "SKIP", "音乐行", "MediaIslandView",
                    "整组已超时收行，忽略会话刷新重建 pkg=$pkg 距到点=${age}ms 抖动=${justStartedPlaying}"
                )
                return host.root != null
            }
        }

        if (!force) {
            if (host.collapsed) {
                // 同 show()：只有「暂停 → 播放」这次跃迁才允许把收起的岛重新展开
                if (justStartedPlaying && snapshot.mediaAutoPop) {
                    host.collapsed = false
                    host.manuallyCollapsed = false
                    host.suppressed = false
                    host.musicRowHiddenByUser = false
                    IslandTapDiag.recordEvent(
                        host.context, "SHOW", "大胶囊面板", "MediaIslandView",
                        "$pkg 暂停→播放（会话），按自动弹出重新展开"
                    )
                } else {
                    DockBus.setBadge(IslandInbox.size)
                    return true
                }
            }
        }
        if (!host.ensureWindow(snapshot, force = force)) return false
        host.closing = false
        host.musicBlock?.visibility = View.VISIBLE
        // 同 show()：复用已有窗口时 ensureWindow 直接返回，必须在这里把在播态同步给花，
        // 否则花上的音乐盒展开要等 5 秒轮询。
        val liveChanged = DockBus.musicLive != playingNow
        DockBus.musicLive = playingNow
        if (liveChanged || (wasShowing && !musicWasShowing)) {
            runCatching { FlowerCarrier.refresh(host.context, "音乐展开即时切音乐盒") }
        }
        // 收在花里时也要先把标题/按钮填好，避免点花展开时只看到黑壳。
        if (host.docked) {
            runCatching {
                host.bindControllerDirect(controller)
                host.renderFromSession(controller, pkg)
            }.onFailure {
                MediaRenderDiagnostics.record(host.context, "RENDER", "会话渲染异常（花态）", it)
            }
            return true
        }
        // 从 MediaSession 拉起时以前没有 syncWindowHeight / onMediaLayoutChanged：
        // DockBus.bigPanelHeightDp 可能还是 0，小面板就会贴在音乐岛同一行。
        host.syncWindowHeight()
        DockBus.mediaExpanded = true
        DockBus.onMediaLayoutChanged?.invoke()
        // 同 show()：先注册整组回缩计时，渲染异常也不能让音乐岛变成永不收起的半截窗
        if (!wasShowing || force) host.scheduleAutoCollapse()
        runCatching {
            host.bindControllerDirect(controller)
            host.renderFromSession(controller, pkg)
        }.onFailure {
            MediaRenderDiagnostics.record(host.context, "RENDER", "会话渲染异常", it)
        }
        if (wasShowing && !musicWasShowing) host.animateMusicRowIn()
        host.mirrorTick()
        return true
    }

    companion object {
        private const val REVIVE_HOLD_MS = 1500L
    }
}