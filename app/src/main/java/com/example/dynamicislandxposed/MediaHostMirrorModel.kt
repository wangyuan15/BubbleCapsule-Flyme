package com.example.dynamicislandxposed

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.WindowManager

/**
 * 音乐大胶囊的宿主镜像模型组装。
 *
 * 从 [MediaIslandView] 中拆出「这一拍给宿主画什么」的只读计算：
 * 落位/宽度的取值优先级、实况让位夹取、四类行快照、入场时刻续跑和封面缩图缓存。
 * 不建窗、不起动画、不发送快照；真正的发送仍由 HostBigMirror 负责。
 */
internal class MediaHostMirrorModel(private val host: Host) {

    internal data class CallState(
        val pkg: String,
        val caller: String,
        val sub: String,
        val status: String,
        val answered: Boolean,
        val speakerOn: Boolean,
        val startedAtUptime: Long,
        val canAnswer: Boolean,
        val canEnd: Boolean,
        val timerText: String
    )

    internal data class MusicState(
        val pkg: String,
        val title: String,
        val subtitle: String,
        val playing: Boolean,
        val actions: Long,
        val art: Bitmap?
    )

    internal data class DownloadState(
        val pkg: String,
        val line1: String,
        val line2: String,
        val progress: Int
    )

    internal data class MessageState(
        val pkg: String,
        val title: String,
        val text: String
    )

    internal interface Host {
        val context: Context
        val closing: Boolean
        val exiting: Boolean
        val adjustSample: Boolean
        val params: WindowManager.LayoutParams?
        val lastSnapshot: IslandPrefs.Snapshot
        val mirrorArmedAt: Long
        val yieldSettledAt: Long
        val enterStartedAt: Long

        fun carrierFrame(): CarrierFrame?
        fun dp(value: Int): Int
        fun targetWidth(snapshot: IslandPrefs.Snapshot): Int
        fun bigHeightPx(): Int
        fun sceneDim(): Boolean
        fun callState(): CallState?
        fun musicState(): MusicState?
        fun downloadState(): DownloadState?
        fun messageState(): MessageState?
    }

    private var lastClampY = Int.MIN_VALUE
    private var artCache: Bitmap? = null
    private var artKey = 0

    fun build(): HostBigMirror.Model? {
        // 正在收窗：这一帧绝不能当成「还在屏」发出去。
        // 12:54:32.575 宿主刚按空快照收起，32.619 又收到一帧 visible=true rows=2 的快照，
        // 屏上就是「收起→44ms 后又冒出来」，然后才真正收掉。
        // 收窗期间 syncWindowHeight / afterExtraRowChanged 还会被叫很多次，
        // 每一次都会走 mirrorTick，所以这条守卫必须放在模型入口。
        if (host.closing || host.exiting) return null
        // 让位锁还挂着：小面板还没让开，这一拍不能发给宿主。
        // 发了宿主就会立刻建窗入场，和小面板下移同时进行，两枚撞在一起（14:10 那一局）。
        // 放行由 startDeferredEnter() 补一次 mirrorTick。
        if (!host.adjustSample && (DockBus.deferEnter || DockBus.holdPanelYield)) return null
        val p = host.params
        val f = if (p != null) runCatching { host.carrierFrame() }.getOrNull() else null
        // 窗口刚 addView、还没落位时 params.y / carrier 帧都是 0：
        // 4 行这种建窗慢的一拍，快照会把 0 当成落位发出去，宿主就把整块大胶囊摆到屏幕顶上
        //（2 行以内建得快，通常赶不上这一拍，所以只在行多时偶发）。
        val fOk = f?.takeIf { it.y > 0 && it.width > 0 }
        val pOk = p?.takeIf { it.y > 0 }
        // 窗还没建出来也先发：位置按 IslandLayout 直算（和测试台 showHostBigPoc 同一公式），
        // 宿主不用等 App 那扇窗量完尺寸才出场；App 窗建好后下一拍会按实测值校正。
        //
        // 落位一定读**盘上当前的配置**，不能读 lastSnapshot：建窗那一拍 show() 还没跑，
        // lastSnapshot 还是上一局的值。13:13:47 就是这条——位置从 90dp 改到 62dp 之后
        // 第一帧快照按旧的 247px 发出去，5ms 后第二帧才按 170px 校正，
        // 屏上就是一出现先落在旧位、再跳回新位（用户说的「胶囊开始位置会跳」）。
        val snapNow = runCatching { IslandPrefs.load(host.context) }.getOrNull() ?: host.lastSnapshot
        val ySource: String
        val y = when {
            // 我们自己设的 y 比实测帧稳：隐身窗的 carrierFrame 会带 ±1~2px 浮动，
            // 宿主拿它当落位值就会每秒心跳后重排一次，屏上一直微微上下抖（12-11 09:09）。
            // p.y 是我们写进 WindowManager.LayoutParams 的目标值，只在 >0 时采信，
            // 建窗那一拍自然是 0，会落到下面的分支。
            pOk != null -> { ySource = "窗参数"; pOk.y }
            fOk != null -> { ySource = "实测窗"; fOk.y }
            else -> {
                ySource = "配置直算"
                host.dp(IslandLayout.capsuleYDp(host.context, snapNow.yDp)) + LiveReserve.px(host.context)
            }
        }
        // 宿主按这个 y 落位，而上面三条来源里没有一条含让位（走的是窗参数 / 实测窗 / 配置直算）。
        // 17:24 实测：实况卡片压到 338，宿主大胶囊落在 102、底 261 —— 整块在卡片底下。
        // 这里统一收一句：有实况就让胶囊顶不高于「卡片底 + 8dp」，没有就原样。
        val yFinal = if (LiveReserve.hasLive()) {
            val floorY = LiveReserve.cardBottomPx() + host.dp(8)
            if (y < floorY) {
                if (lastClampY != y) {
                    lastClampY = y
                    IslandTapDiag.recordEvent(
                        host.context, "BIGINJ", "宿主大胶囊", "HostBigMirror",
                        "抬到卡片下沿 y=$y→$floorY 源=$ySource 让位=${LiveReserve.px(host.context)}px"
                    )
                }
                floorY
            } else y
        } else y

        // 宽度也按同样口径：p.width 是我们写进去的目标值，carrierFrame 的宽会带 ±1px 浮动。
        // 只修 y 不修 w 的话，实况通知每秒刷新触发 mirrorTick，宿主每次都按新宽度重排，
        // 屏上就是「实况在就一直抖」。
        val w = pOk?.width?.takeIf { it > 0 } ?: fOk?.width?.takeIf { it > 0 }
            ?: host.targetWidth(snapNow).coerceAtLeast(1)
        val rows = ArrayList<HostBigRowState>(4)
        // 顺序和 App 完全一致：通话 → 音乐 → 下载 → 消息
        host.callState()?.let { c ->
            rows.add(
                HostBigRowState(
                    key = "call", type = "call", pkg = c.pkg,
                    title = c.caller.ifBlank { c.pkg },
                    subtitle = c.sub,
                    status = c.status.ifBlank { "通话" },
                    answered = c.answered,
                    speakerOn = c.speakerOn,
                    startedAtUptime = if (c.answered) c.startedAtUptime else 0L,
                    canAnswer = c.canAnswer,
                    canEnd = c.canEnd,
                    // 计时文字在这一处算（唯一出处）：宿主只显示，不自己数秒
                    timerText = c.timerText
                )
            )
        }
        host.musicState()?.let { m ->
            rows.add(
                HostBigRowState(
                    key = "music", type = "music", pkg = m.pkg,
                    title = m.title,
                    subtitle = m.subtitle,
                    playing = m.playing,
                    canPrev = m.actions and android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L,
                    canNext = m.actions and android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
                    art = artFor(m.art)
                )
            )
        }
        host.downloadState()?.let { d ->
            rows.add(
                HostBigRowState(
                    key = "download", type = "download",
                    pkg = d.pkg,
                    title = d.line1,
                    subtitle = d.line2,
                    progress = d.progress
                )
            )
        }
        // dev-922：messageShowing/行可见性偶尔会比重置后的 lastMsg 晚一拍；空消息发去宿主
        // 会变成一颗只有 32dp 占位圆、没有标题/副标题的空白大胶囊（19:48 截图首行）。
        host.messageState()?.let { m ->
            rows.add(
                HostBigRowState(
                    key = "message", type = "message",
                    pkg = m.pkg,
                    title = m.title,
                    subtitle = m.text,
                    // 不再把合并条数送到宿主：行尾的「×N」看着像未读数，用户不要。
                    // 这里直接送 0，宿主那版代码没更新也不会画出来。
                    count = 0
                )
            )
        }
        if (rows.isEmpty()) return null
        return HostBigMirror.Model(
            yPx = yFinal,
            widthPx = w,
            rows = rows,
            badge = IslandInbox.size,
            mediaDocked = DockBus.mediaDocked,
            mediaLive = DockBus.musicLive,
            // 入场时刻：正常是 App 整窗起跑那一刻；新窗口这一拍「让位锁」还挂着时，
            // 只推 ENTER_LEAD_MS（80ms）：面板先动一截，大胶囊随即起跑，两段动画几乎同时收尾。
            // 以前推满 Y_SHIFT_MS(190ms)，面板早早停到 351、大胶囊还要再飞 320ms，
            // 上半屏空了近半秒，看着就是「让位脱节、距离拉得很远」（14:28 截图）。
            enterAt = when {
                // dev-1114 §19.267：直连宿主独占入场时，App 的收批/让位/果冻时间不能伪装成
                // 宿主已播时长。首帧 enterAt=0，由宿主按自己的让位与 CASCADE 节奏起播。
                HostBigDirect.available() &&
                    HostBigMirror.active(host.context) &&
                    !HostBigMirror.isFailed() -> 0L
                host.mirrorArmedAt <= 0L -> 0L
                // 让位锁那条路（真实通知）：面板让完由 startDeferredEnter 放行，不再加推迟
                DockBus.deferEnter -> SystemClock.uptimeMillis()
                // 没挂锁但小面板在屏（测试台直发、14:29 那局「直接起跑」）：
                // 按面板让出纵向带的时间量推迟，下移和左入不撞
                // 面板在不在屏由 App 自己记（panelShow 置真 / panelHide 置假），
                // 宿主只按 panelShow 的几何和快照里的 enterAt 画，不再让 App 反查宿主状态。
                DockBus.smallPanelShowing && !host.adjustSample &&
                    SystemClock.uptimeMillis() - host.yieldSettledAt > 400L ->
                    SystemClock.uptimeMillis() + CapsuleSwipe.yieldClearMs(host.bigHeightPx())
                else -> host.enterStartedAt
            },
            adjust = host.adjustSample,
            dim = host.sceneDim(),
            ySource = ySource
        )
    }

    /** 封面缩到 96px 再发：广播里带原图（300×300 ARGB 约 360KB）会撞 Binder 事务上限 */
    private fun artFor(bitmap: Bitmap?): Bitmap? {
        val b = bitmap ?: return null
        val h = System.identityHashCode(b)
        artCache?.let { if (artKey == h) return it }
        val max = maxOf(b.width, b.height)
        val out = if (max <= 96) b else runCatching {
            val k = 96f / max
            Bitmap.createScaledBitmap(
                b,
                (b.width * k).toInt().coerceAtLeast(1),
                (b.height * k).toInt().coerceAtLeast(1),
                true
            )
        }.getOrDefault(b)
        artCache = out
        artKey = h
        return out
    }
}