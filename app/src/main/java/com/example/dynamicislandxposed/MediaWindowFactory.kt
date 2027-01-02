package com.example.dynamicislandxposed

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout

/**
 * 音乐大胶囊主窗的首次创建与复用落位。
 *
 * 负责 ensureWindow() 的横屏守护、旧窗复用几何更新、容器/音乐行/消息行/附加行构建、
 * 窗口参数、材质与拆窗/入场挂接；所有运行状态仍归 MediaIslandView 统一管理。
 */
internal class MediaWindowFactory(private val host: MediaIslandView) {

    fun ensureWindow(
        snapshot: IslandPrefs.Snapshot,
        onEntered: (() -> Unit)?,
        force: Boolean
    ): Boolean {
        return with(host) {
        // dev-1299：面板下拉/实况展开期间禁止任何大胶囊重新建窗
        if (CapsuleInterruptHold.active()) {
            val why = CapsuleInterruptHold.stateText()
            BigCapsulePanelHost.lastFailReason = "保持:$why"
            IslandTapDiag.recordEvent(
                context, "SKIP", "大胶囊", "CapsuleInterrupt",
                "面板/实况展开期间不建窗（$why）"
            )
            return false
        }
        // 横屏游戏守护只拦自动弹出；用户明确点花/点按展开（force）必须放行，
        // 否则横屏游戏里点花永远走到「音乐岛建窗失败」，屏上什么也不出。
        if (!force && GameGuard.isSuppressed() && !GameGuard.isVideoScene()) {
            // dev-1365 §19.536：旧逻辑静默 return，测试台只看到 ok=false 无原因；补只读取证。
            BigCapsulePanelHost.lastFailReason = "守护拦截 ${GameGuard.stateText()}"
            IslandTapDiag.recordEvent(
                context, "SKIP", "大胶囊", "GameGuard",
                "守护态非视频，自动建窗被拦（测试台未传 force） ${GameGuard.stateText()}"
            )
            return false
        }
        val restAlpha = windowRestAlpha()
        // 建窗这一拍就把「本局口径」定下来：mirrorModel 的首帧快照可能比 show() 先跑，
        // 那时 lastSnapshot 还是上一局的值（位置 90dp→62dp 就是 247px→170px 的一跳）
        lastSnapshot = snapshot
        // 新一局展开打断上一局还没播完的退场（含 230ms 右出和兜底）：
        // 清 exiting / 取消动画 / 还原 alpha，否则旧 onEnd 会把刚展开的这一局摘掉。
        val interruptedExit = cancelPendingExit()
        if (interruptedExit) {
            IslandTapDiag.recordEvent(
                context, "ENTRY", "大胶囊", "MediaIslandView",
                "取消未完成的退场并接管窗口（exiting 已清）"
            )
        }
        if (root != null) {
            params?.let { p ->
                if (!docked) {
                    p.x = layoutX(snapshot.xDp)
                    p.y = restY(snapshot.yDp)
                    p.width = windowWidth(snapshot)
                    applyStackWidth(snapshot)
                    p.alpha = restAlpha
                    windowBaseAlpha = p.alpha
                    runCatching { relayout(root, p) }
                }
            }
            BigCapsulePanelHost.lastFailReason = null
            return true
        }

        // 新一局：这扇窗是从零建起来的（还没有任何行），把上一局「宿主失败」的记账清掉，
        // 这一局重新试宿主。不清的话一次失败会让注入永久失效——16:11 整段没有一条 ACK，
        // App 就一路用拆窗老路画到底。
        if (panelRows().isEmpty()) {
            HostBigMirror.resetFailure()
            sessionStartedAt = SystemClock.uptimeMillis()
            enterStartedAt = 0L
        }
        // 新一局从零建窗：旧窗已经不在了，退出标记必须当场清掉。
        // 否则残留 exiting=true 会让 mirrorModel()/hasWindow() 把新窗当成「正在退场」，
        // 宿主收不到快照、消息侧也以为没有窗口。
        exiting = false

        // 外层只是透明父容器：音乐胶囊和消息胶囊各自成粒，不能再用一块黑底把它们包成一个。
        val container = FrameLayout(context).apply {
            background = null
            elevation = 0f
            // 两行各自跟手时会互相借位，不能把超出自身边界的位移裁掉
            clipChildren = false
            clipToPadding = false
        }

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(6), dp(7))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val art = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(MediaIslandView.ART_DP), dp(MediaIslandView.ART_DP))
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        GlassStyle.registerToneBackground(
            art, darkColor = 0x1FFFFFFF, lightColor = 0x14000000, radiusPx = dp(MediaIslandView.ART_DP) / 2f
        )
        art.clipToOutline = true

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(6), 0)
        }

        val title = ScrollingText(context).apply {
            textSizeSp = MediaIslandView.CAPSULE_TITLE_SP
            textColorInt = Color.WHITE
            bold = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(20)
            )
        }
        val sub = ScrollingText(context).apply {
            textSizeSp = MediaIslandView.CAPSULE_SUB_SP
            textColorInt = Color.parseColor("#B3FFFFFF")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(16)
            )
        }

        textColumn.addView(title)
        textColumn.addView(sub)

        val rowButtons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        inner.addView(art)
        inner.addView(textColumn)
        inner.addView(rowButtons)

        val seek = android.widget.SeekBar(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(6)
            ).apply {
                gravity = Gravity.BOTTOM
                leftMargin = dp(26)
                rightMargin = dp(26)
                bottomMargin = dp(2)
            }
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#FF5AC8FA"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
            GlassStyle.registerToneAware(this) { lightMode ->
                progressBackgroundTintList = ColorStateList.valueOf(
                    if (lightMode) 0x24000000 else 0x33FFFFFF
                )
            }
            thumb = null
            splitTrack = false
            setPadding(0, 0, 0, 0)
            minimumHeight = 0
            minimumWidth = 0
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, value: Int, fromUser: Boolean) = Unit
                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {
                    progressController.onStartTrackingTouch()
                }
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    progressController.onStopTrackingTouch(
                        progress = sb?.progress ?: 0,
                        maxValueRaw = sb?.max ?: 1
                    )
                }
            })
        }

        // 音乐行 + 消息行共用外层 container；musicBlock 仍然保持 58dp 的原有布局，
        // 消息行只作为 stack 的第二项，存在时整窗高度从 58 变成 122。
        val musicBlock = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(MediaIslandView.HEIGHT_DP)
            )
            clipToOutline = true
            elevation = dp(22).toFloat()
        }
        applyCapsuleBackground(musicBlock, GlassStyle.capsuleCornerPx(context, dp(MediaIslandView.HEIGHT_DP).toFloat(), dp(MediaIslandView.HEIGHT_DP).toFloat()))
        musicBlock.addView(inner, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        musicBlock.addView(seek)

        val msgRow = buildMessageRow()
        val rootStack = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            clipChildren = false
            clipToPadding = false
        }
        val nvRow = NavCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(gapDp())
            }
        }
        val dlRow = DownloadCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(gapDp())
            }
        }
        val cRow = CallCapsuleRow(context).apply {
            layoutParams = (layoutParams as LinearLayout.LayoutParams).apply {
                topMargin = dp(gapDp())
            }
        }
        // 竖排顺序：通话行（最高优先级）→ 音乐岛 → 下载行 → 消息行 → 导航行
        rootStack.addView(cRow)
        rootStack.addView(musicBlock)
        rootStack.addView(dlRow)
        rootStack.addView(msgRow)
        rootStack.addView(nvRow)
        // 附加行也各挂一块自绘玻璃：它们和音乐/消息行同在一扇窗里，材质必须一致
        val rowCorner = GlassStyle.capsuleCornerPx(context, dp(MediaIslandView.HEIGHT_DP).toFloat(), dp(MediaIslandView.HEIGHT_DP).toFloat())
        applyCapsuleBackground(cRow, rowCorner)
        applyCapsuleBackground(dlRow, rowCorner)
        applyCapsuleBackground(nvRow, rowCorner)
        callRow = cRow
        downloadRow = dlRow
        navRow = nvRow
        container.addView(rootStack, FrameLayout.LayoutParams(
            targetWidth(snapshot),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        ).apply { topMargin = slackPx() })


        val p = WindowManager.LayoutParams(
            windowWidth(snapshot),
            dp(MediaIslandView.HEIGHT_DP) + 2 * slackPx(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            // 身份标记：无障碍窗口表靠 title 认自己（见 HostRowWindow 同名改动）
            setTitle("bubblecapsule_carrier")
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // dev-1026：横屏点击回归隔离期窗口 alpha=1.0；竖屏视频守护仍沿用原 30% 口径
            alpha = restAlpha
            // 子弹入场：窗口先建在屏幕左侧外，避免第一帧在目标位闪一下
            val targetX = layoutX(snapshot.xDp)
            x = if (CapsuleAnimator.ENABLED) {
                targetX - context.resources.displayMetrics.widthPixels
            } else {
                targetX
            }
            y = restY(snapshot.yDp)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { fitInsetsTypes = 0; fitInsetsSides = 0 }
            }
        }
        windowBaseAlpha = p.alpha

        // 花不隐藏，但要压在胶囊**下面**：同类型窗口按添加顺序叠，
        // 所以这朵花必须赶在胶囊窗口 attach 之前加进来，加晚了它就盖在胶囊上。
        // 只有音乐、没有消息时也要留（那一枚就是音乐盘）——以前这里 `else DockBus.remove()`，
        // 结果音乐岛一展开，顶上那枚盘就没了，收起才回来。
        DockBus.musicLive = sessionStatePlaying()
        if (!IslandPrefs.hostInjected(context)) {
            DockBus.dock(context, IslandPrefs.load(context).dockDp, IslandInbox.size, useSystemWindow = false)
        } else {
            DockBus.remove()
        }
        // 承载：Dialog 窗。材质在每一行自己身上（View 自绘磨砂），窗口保持透明
        val attached = attachWindow(container, p)

        var ok = attached
        if (!ok) {
            // 退回原生悬浮窗：承载容器同样透明，磨砂在每一行自己身上
            container.background = null
            var addErr: String? = null
            ok = runCatching { wm.addView(container, p) }
                .onFailure { addErr = "${it.javaClass.simpleName}:${it.message?.take(100)}" }
                .isSuccess
            if (!ok) {
                // dev-1365 §19.536：Dialog 通道与兜底 addView 的异常以前不进测试台事件流，
                // 只留在 GlassStyle.attachFail；这里汇总成明确失败原因。
                val dialogErr = GlassStyle.attachFail.take(120)
                BigCapsulePanelHost.lastFailReason =
                    "窗口添加失败 dialog=${dialogErr.ifBlank { "-" }} addView=${addErr ?: "-"}"
                IslandTapDiag.recordEvent(
                    context, "CRASH", "大胶囊", "MediaWindow",
                    "建窗失败 dialog=${dialogErr.ifBlank { "-" }} addView=${addErr ?: "-"}"
                )
                return false
            }
        }
        // 材质分支如实记录：系统真模糊 / 行级快照兜底，别再写死一句旧文案
        if (GlassStyle.enabled(context)) {
            IslandTapDiag.recordEvent(
                context, "GLASS", "胶囊磨砂", "MediaIslandView",
                if (windowBlurMulti) "多行：窗透明，逐行快照玻璃；窗级半径=0"
                else if (GlassStyle.nativeBlur) "窗级系统真模糊，行透明；实测=${BlurProbe.label()}"
                else "View 自绘快照兜底，每行一枚；快照=${if (GlassSnapshot.ready()) "就绪" else "待抓"}" +
                    "；实测=${BlurProbe.label()}"
            )
        }
        ConfigWatch.observe(context, configHook)
        closing = false
        DockBus.mediaExpanded = true
        // 新窗口先发布 58dp：小面板可能在 showFromSession/showMessage 之前就已经显示，
        // 不能等 syncWindowHeight 才第一次写高度，否则它会和音乐岛同 y。
        DockBus.bigPanelHeightDp = MediaIslandView.HEIGHT_DP
        DockBus.musicLive = sessionStatePlaying()
        // 音乐重新展开：宿主接管时把真实角标/播放态推回宿主；本地承载不在这里重开，
        // 避免和下面 attachWindow 的垫底花抢同一层。
        if (IslandPrefs.hostInjected(context)) {
            FlowerCarrier.refresh(context, "音乐重新展开")
        }
        DockBus.onMediaLayoutChanged?.invoke()

        // 点胶囊主体（非按键）：跳进对应播放器；上滑回缩、左右滑关闭在手势里处理
        container.setOnClickListener {
            if (messageShowing && tapOnMessage) {
                IslandTapDiag.noteTouch(context, "消息主体", "TAP 主窗 container")
                messageTap?.invoke()
            } else if (!docked) {
                musicBodyTap("主窗 container")
            } else {
                IslandTapDiag.noteTouch(context, "音乐主体", "TAP 主窗但 docked=true，按既有口径不跳转")
            }
        }
        attachSwipeDismiss(container, p)

        DockBus.mediaDocked = false
        startTick()
        root = container
        // 建窗那一步只判了“能不能设半径”，真实行数这一刻才量得出来：
        // 立刻按行数重落一次，否则多行场景第一帧会闪一块整窗底色
        syncWindowBlurForRows(force = true)
        // 根承载也进同一张登记表：路由先看它，不再靠各调用处自己猜“大面板开没开”
        RowWindowRegistry.register(
            this, "大面板", "root",
            role = "BIG_PANEL", kind = "APP_API"
        ) { hide(keepMessage = false) }
        // carrier 要等 params/root 都赋值后再发布：以前这里在 params=p 之前调用，
        // carrierFrame() 拿不到矩形，宿主一直收到 0x0「大面板已收起」。
        // 材质回到系统模糊：模糊由窗口现算，跟画面同步，不需要在屏补拍快照
        GlassSnapshot.stopLive()
        // 行到这行才挂齐：材质各行自绘，不再需要量行高下发圆角区域；
        // 起一次泵只为兼容旧的诊断节奏（内部已是空转）
        startRegionPump()
        IslandTouchRegion.attach(container)
        stack = rootStack
        this.musicBlock = musicBlock
        messageRow = msgRow
        row = inner
        params = p
        // 这里不再提前 mirrorTick：此刻标题/滚动文本/按钮/封面都还没赋值，首帧快照会是空内容；
        // 由 show()/showFromSession() 渲染完成、行可见后统一 mirrorTick。
        publishCarrierState()
        background = musicBlock.background as? GradientDrawable
        progressBar = seek
        artView = art
        titleScroll = title
        subScroll = sub
        buttonRow = rowButtons
        docked = false
        // 注意顺序：titleScroll/subScroll/buttonRow/flower 都是这之后才赋值的，
        // 材质刷新必须放在它们之后，否则首次构建时这三项还是 null，白底不会换深字，
        // 只有等下一次 ACTION_CONFIG 广播才会补——看起来就像「音乐行没修好」。
        refreshRowMaterials()
        // 下载行只在「用户自己把面板拉出来」时挂回（点花 / 手动展开）。
        // 新消息、换歌这类自动弹出不算：以前这里无条件挂回，下载行收起来以后
        // 随便来条消息就会把它一起带出来。
        // 用户点花 / 点胶囊盒（2.5 秒内）也算用户展开：这条路上的展开不经过 undock，
        // userExpanded 不一定是 true，以前就出现「收起下载行后点胶囊盒，下载行不回来」。
        val userOpen = userExpanded || (
            DockBus.userOpenAt > 0L &&
                android.os.SystemClock.uptimeMillis() - DockBus.userOpenAt < 2500L
            )
        if (userOpen) {
            restoreDownloadIfPending()
        } else if (downloadSuppressed && downloadContent != null) {
            IslandTapDiag.recordEvent(
                context, "HIDE", "下载行", "MediaIslandView",
                "自动弹出，不挂回下载行（等用户手动展开）"
            )
        }

        // 不再等快照：真模糊是系统现算的，跟画面同步；兜底路径直接纯色，也没有可等的东西
        startEnterAnimation(container, p, inner, snapshot, onEntered)
        container.post { persistLandscapeScene("建窗后") }
        BigCapsulePanelHost.lastFailReason = null
        return true
        }
    }
}
