package com.example.dynamicislandxposed

import android.content.Context

/**
 * 岛花的统一承载登记与唯一 show/hide 入口。
 *
 * 以前花有三套家：DockBus 自己的花窗、IslandView 岛窗里的花、StatusBarIsland
 * 状态栏注入花。三边各自维护 container / flowerMode / outBox，谁在屏只能靠
 * DockBus.islandOwnsFlower 和 hostInjected 猜。这里先把「谁登记、谁在屏、谁负责收」
 * 收到一张表里；绘制、落点仍由原来的三套窗口完成，视觉不动。
 */
internal object FlowerCarrier {
    const val ROLE = "FLOWER"
    const val OWNER = "花"

    const val KIND_DOCK = "DOCK_WINDOW"
    const val KIND_ISLAND = "ISLAND_WINDOW"
    const val KIND_HOST = "STATUSBAR_INJECTION"
    const val KIND_PREVIEW = "PREVIEW"

    private data class Slot(
        val key: Any,
        val kind: String,
        val tag: String,
        val context: Context,
        val frame: () -> CarrierFrame?,
        val dismiss: () -> Unit
    )

    private val slots = LinkedHashMap<Any, Slot>()
    private val lastFrame = HashMap<Any, CarrierFrame?>()

    private fun processOf(kind: String): String =
        if (kind == KIND_HOST) "HOST" else "APP"

    @Synchronized
    fun register(
        key: Any,
        kind: String,
        tag: String,
        context: Context,
        visible: Boolean,
        frame: () -> CarrierFrame?,
        dismiss: () -> Unit
    ) {
        val ctx = context.applicationContext ?: context
        val existed = slots.containsKey(key)
        val slot = Slot(key, kind, tag, ctx, frame, dismiss)
        slots[key] = slot
        if (!existed) {
            lastFrame.remove(key)
            RowWindowRegistry.registerCarrier(key, OWNER, tag, ROLE, kind, dismiss)
            IslandTapDiag.recordEvent(
                ctx, "CARRIE", "花", "FlowerCarrier",
                "登记 kind=$kind tag=$tag visible=$visible"
            )
        }
        publish(slot, visible)
    }

    /** 几何/显隐变化后调用；同一帧不重复广播。 */
    @Synchronized
    fun update(key: Any, visible: Boolean) {
        val slot = slots[key] ?: return
        publish(slot, visible)
    }

    @Synchronized
    fun unregister(key: Any, reason: String = "未注明") {
        val slot = slots.remove(key) ?: return
        lastFrame.remove(key)
        RowWindowRegistry.unregister(key)
        publishFrame(slot, CarrierFrame(0, 0, 0, 0), false)
        IslandTapDiag.recordEvent(
            slot.context, "CARRIE", "花", "FlowerCarrier",
            "注销 kind=${slot.kind} tag=${slot.tag} reason=$reason"
        )
    }

    /**
     * 本地花承载统一清退：DockBus 花窗、IslandView 岛窗花都从这里收。
     * 宿主注入花在 SystemUI 进程，由宿主自己的 FlowerCarrier 收；App 侧仍用 hostFlower(-1) 通知。
     */
    @Synchronized
    fun hideAll(context: Context, reason: String) {
        val snapshot = slots.values.toList()
        if (snapshot.isEmpty()) return
        snapshot.forEach { slot ->
            runCatching { slot.dismiss() }
            if (slots.containsKey(slot.key)) unregister(slot.key, reason)
        }
        IslandTapDiag.recordEvent(
            context.applicationContext ?: context, "FLOWER", "花", "FlowerCarrier",
            "统一收起本地花承载 count=${snapshot.size} reason=$reason"
        )
    }

    /** 统一展示入口：宿主接管时只通知宿主；否则优先岛窗，岛窗让位再回落 DockBus。 */
    fun show(
        context: Context,
        island: IslandView,
        badge: Int,
        keepForMedia: Boolean
    ): Boolean {
        val ctx = context.applicationContext ?: context
        if (IslandPrefs.hostInjected(ctx)) {
            island.dismissQuietly()
            DockBus.removeOwnWindow("FlowerCarrier 展示交给宿主")
            if (IslandPrefs.systemUiHost(ctx)) {
                IslandBridge.hostFlower(ctx, badge, DockBus.mediaDocked, DockBus.musicLive)
            }
            IslandTapDiag.recordEvent(
                ctx, "FLOWER", "花", "FlowerCarrier",
                "展示交给宿主 badge=$badge 收花=${DockBus.mediaDocked} 在播=${DockBus.musicLive}"
            )
            return true
        }
        // 宿主通路已关闭：先把宿主那份明确收掉，避免两边各画一朵。
        if (IslandPrefs.systemUiHost(ctx)) {
            IslandBridge.hostFlower(ctx, -1, false, false)
        }
        island.setBadge(badge)
        if (island.showFlower(badge, keepForMedia, force = true)) {
            IslandTapDiag.recordEvent(
                ctx, "FLOWER", "花", "FlowerCarrier",
                "展示交给岛窗 badge=$badge 收花=${DockBus.mediaDocked} 在播=${DockBus.musicLive}"
            )
            return true
        }
        DockBus.dock(ctx, IslandPrefs.load(ctx).dockDp, badge, useSystemWindow = false)
        IslandTapDiag.recordEvent(
            ctx, "FLOWER", "花", "FlowerCarrier",
            "展示回落到 App 花窗 badge=$badge 收花=${DockBus.mediaDocked} 在播=${DockBus.musicLive}"
        )
        return false
    }

    /** 统一隐藏入口：本地两套承载全收，再通知宿主收它那一份。 */
    fun hide(context: Context, island: IslandView, reason: String) {
        val ctx = context.applicationContext ?: context
        if (IslandPrefs.systemUiHost(ctx)) {
            IslandBridge.hostFlower(ctx, -1, false, false)
        }
        island.setBadge(0)
        island.dismissQuietly()
        DockBus.setBadge(0)
        DockBus.remove()
        IslandTapDiag.recordEvent(
            ctx, "FLOWER", "花", "FlowerCarrier",
            "统一收起 reason=$reason"
        )
    }

    @Synchronized
    fun summary(): String =
        if (slots.isEmpty()) "无" else slots.values.joinToString(" ") {
            "${it.kind}/${it.tag}"
        }

    private fun publish(slot: Slot, visible: Boolean) {
        val frame = if (visible) slot.frame() else null
        if (visible && (frame == null || frame.width <= 0 || frame.height <= 0)) {
            // 建窗第一拍还没量到尺寸：先不把一个 0x0 的“在屏”写进跨进程状态。
            return
        }
        if (lastFrame[slot.key] == frame) return
        lastFrame[slot.key] = frame
        publishFrame(slot, frame ?: CarrierFrame(0, 0, 0, 0), visible && frame != null)
    }

    private fun publishFrame(slot: Slot, frame: CarrierFrame, visible: Boolean) {
        runCatching {
            CarrierState.publish(
                slot.context,
                processOf(slot.kind),
                ROLE,
                slot.kind,
                OWNER,
                slot.tag,
                frame,
                visible
            )
        }
    }
}
