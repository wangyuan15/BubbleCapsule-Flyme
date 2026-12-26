package com.example.dynamicislandxposed

import android.content.Context
import android.content.Intent

/** 一扇承载在屏幕上的实际矩形（px，左上角为原点）。 */
data class CarrierFrame(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
) {
    val bottom: Int get() = y + height
    fun short(): String = "@($x,$y) ${width}x${height} 底=$bottom"
}

/**
 * 跨进程承载状态：App 与 SystemUI 各画各的窗，但两边都要知道对方现在是谁在屏上、
 * 占哪块矩形。以前只有各自进程内的 RowWindowRegistry，App 看不到宿主胶囊，
 * 宿主也看不到 App 大面板，只能靠 DockBus / dp 估算。
 *
 * 这里只同步“事实”，不做路由决策；路由仍由 CapsuleRouter 和宿主自己判断。
 */
data class CarrierSnapshot(
    val process: String,
    val role: String,
    val kind: String,
    val owner: String,
    val tag: String,
    val frame: CarrierFrame,
    val visible: Boolean,
    val at: Long
) {
    fun summary(): String =
        "$process/$role/$kind $owner[$tag] ${if (visible) "在屏" else "收起"} ${frame.short()}"

    fun toIntent(action: String = IslandBridge.ACTION_CARRIER_STATE): Intent =
        Intent(action).apply {
            putExtra(IslandBridge.EXTRA_CARRIER_PROCESS, process)
            putExtra(IslandBridge.EXTRA_CARRIER_ROLE, role)
            putExtra(IslandBridge.EXTRA_CARRIER_KIND, kind)
            putExtra(IslandBridge.EXTRA_CARRIER_OWNER, owner)
            putExtra(IslandBridge.EXTRA_CARRIER_TAG, tag)
            putExtra(IslandBridge.EXTRA_CARRIER_X, frame.x)
            putExtra(IslandBridge.EXTRA_CARRIER_Y, frame.y)
            putExtra(IslandBridge.EXTRA_CARRIER_W, frame.width)
            putExtra(IslandBridge.EXTRA_CARRIER_H, frame.height)
            putExtra(IslandBridge.EXTRA_CARRIER_VISIBLE, visible)
            putExtra(IslandBridge.EXTRA_CARRIER_AT, at)
        }

    companion object {
        fun fromIntent(intent: Intent): CarrierSnapshot? {
            val process = intent.getStringExtra(IslandBridge.EXTRA_CARRIER_PROCESS) ?: return null
            val role = intent.getStringExtra(IslandBridge.EXTRA_CARRIER_ROLE) ?: return null
            val kind = intent.getStringExtra(IslandBridge.EXTRA_CARRIER_KIND) ?: return null
            return CarrierSnapshot(
                process = process,
                role = role,
                kind = kind,
                owner = intent.getStringExtra(IslandBridge.EXTRA_CARRIER_OWNER).orEmpty(),
                tag = intent.getStringExtra(IslandBridge.EXTRA_CARRIER_TAG).orEmpty(),
                frame = CarrierFrame(
                    x = intent.getIntExtra(IslandBridge.EXTRA_CARRIER_X, 0),
                    y = intent.getIntExtra(IslandBridge.EXTRA_CARRIER_Y, 0),
                    width = intent.getIntExtra(IslandBridge.EXTRA_CARRIER_W, 0),
                    height = intent.getIntExtra(IslandBridge.EXTRA_CARRIER_H, 0)
                ),
                visible = intent.getBooleanExtra(IslandBridge.EXTRA_CARRIER_VISIBLE, false),
                at = intent.getLongExtra(IslandBridge.EXTRA_CARRIER_AT, 0L)
            )
        }
    }
}

/** 进程内最近一次收到/发出的承载快照；App 和 SystemUI 各持有一份，按承载键覆盖。 */
internal object CarrierState {
    private val app = LinkedHashMap<String, CarrierSnapshot>()
    private val host = LinkedHashMap<String, CarrierSnapshot>()
    /** 每个承载键最近一次收到的快照时间：乱序/迟到的旧帧不能覆盖新帧 */
    private val lastAt = HashMap<String, Long>()
    /** 每个承载键最近一次真正广播出去的状态：完全相同不重复广播 */
    private val lastSent = LinkedHashMap<String, CarrierSnapshot>()

    private fun keyOf(snapshot: CarrierSnapshot): String =
        "${snapshot.process}/${snapshot.role}/${snapshot.kind}/${snapshot.owner}/${snapshot.tag}"

    private fun sameState(a: CarrierSnapshot, b: CarrierSnapshot): Boolean =
        a.process == b.process && a.role == b.role && a.kind == b.kind &&
            a.owner == b.owner && a.tag == b.tag && a.frame == b.frame &&
            a.visible == b.visible

    /** 返回状态是否真的发生变化（同一承载键、同矩形/可见性/归属都不算） */
    fun update(snapshot: CarrierSnapshot): Boolean {
        val target = if (snapshot.process == "HOST") host else app
        val key = keyOf(snapshot)
        val prevAt = lastAt[key]
        if (prevAt != null && snapshot.at > 0L && snapshot.at < prevAt) return false
        if (snapshot.at > 0L) lastAt[key] = snapshot.at
        val prev = target[key]
        if (snapshot.visible) {
            if (prev != null && sameState(prev, snapshot)) return false
            target[key] = snapshot
        } else {
            if (prev == null) return false
            target.remove(key)
        }
        return true
    }

    fun publish(
        context: Context,
        process: String,
        role: String,
        kind: String,
        owner: String,
        tag: String,
        frame: CarrierFrame,
        visible: Boolean
    ) {
        val snapshot = CarrierSnapshot(
            process = process,
            role = role,
            kind = kind,
            owner = owner,
            tag = tag,
            frame = frame,
            visible = visible,
            at = android.os.SystemClock.uptimeMillis()
        )
        update(snapshot)
        val key = keyOf(snapshot)
        val last = lastSent[key]
        if (last != null && sameState(last, snapshot)) return
        lastSent[key] = snapshot
        runCatching { IslandBridge.carrierState(context, snapshot) }
    }

    private fun findBig(map: Map<String, CarrierSnapshot>, kind: String): CarrierSnapshot? =
        map.values.firstOrNull {
            it.visible && it.role == "BIG_PANEL" && it.kind == kind &&
                // 建窗第一拍 params.height 还是 0 时不能当底边用：否则 247+0 会被小面板
                // 当成「大胶囊底边=247」，面板直接贴到胶囊顶上，看起来像压住整块。
                it.frame.width > 0 && it.frame.height > 0
        }

    /** 宿主大胶囊的实际底边；窗口态优先，没有窗口时回落到状态栏注入胶囊。 */
    fun hostBigBottom(): Int =
        findBig(host, "HOST_WINDOW")?.frame?.bottom
            ?: findBig(host, "STATUSBAR_INJECTION")?.frame?.bottom
            ?: 0

    fun hostBigWidth(): Int =
        findBig(host, "HOST_WINDOW")?.frame?.width
            ?: findBig(host, "STATUSBAR_INJECTION")?.frame?.width
            ?: 0

    /**
     * App 侧大承载的实际底边：优先 APP_API 大面板，旧岛窗（APP_LEGACY）作为回落。
     * 旧岛窗也登记在 BIG_PANEL/APP_LEGACY，并且一直有真实 carrier；以前这里只读
     * APP_API，旧岛窗单独在屏时宿主小面板只能退回 dp 估算，几何就断了一条。
     */
    fun appBigBottom(): Int =
        findBig(app, "APP_API")?.frame?.bottom
            ?: findBig(app, "APP_LEGACY")?.frame?.bottom
            ?: 0

    fun appBigWidth(): Int =
        findBig(app, "APP_API")?.frame?.width
            ?: findBig(app, "APP_LEGACY")?.frame?.width
            ?: 0

    /** 当前登记为在屏的花承载；App/Host 都算，按最近一次发布排序。 */
    fun flowers(): List<CarrierSnapshot> =
        (app.values + host.values)
            .filter { it.visible && it.role == "FLOWER" && it.frame.width > 0 && it.frame.height > 0 }
            .sortedByDescending { it.at }

    fun flowerFrame(process: String? = null): CarrierFrame? =
        flowers().firstOrNull { process == null || it.process == process }?.frame

    fun flowerVisible(process: String? = null): Boolean =
        flowers().any { process == null || it.process == process }

    fun summary(): String {
        fun fmt(map: Map<String, CarrierSnapshot>): String =
            if (map.isEmpty()) "无" else map.values.joinToString(" | ") { it.summary() }
        return "app=[${fmt(app)}] host=[${fmt(host)}]"
    }
}
