package com.example.dynamicislandxposed

import android.os.SystemClock

/**
 * 全 App 的胶囊/窗口登记表。
 *
 * 以前三套清单各记各的窗——`CapsuleRowWindow`（大胶囊四行）、`AppRowPanel.RowWindow`（小面板行）、
 * `InboxPanelView`（注入面板）——谁的收尾没回来，谁的窗就成了别人看不见的孤儿。
 * 这里只做一件事：每扇窗/每个逻辑承载建的时候登记、拆的时候注销，任何清点都能一眼看到
 * 「现在到底有几个承载、都是谁、在哪个进程」。
 *
 * 只记不杀：清退仍由各自的 dismiss 收尾（它们还要撤模糊、还原手势），登记表只负责「谁还活着」。
 */
object RowWindowRegistry {

    private data class Entry(
        val owner: String,
        val tag: String,
        /** BIG_PANEL / BIG_ROW / SMALL_ROW / INJECT_PANEL / FLOWER / UNDO / ROW */
        val role: String,
        /** HOST_WINDOW / STATUSBAR_INJECTION / APP_API / APP_LEGACY / HOST_PANEL / APP_PANEL */
        val kind: String,
        val bornAt: Long,
        val dismiss: () -> Unit
    )

    private val entries = LinkedHashMap<Any, Entry>()

    fun register(
        window: Any,
        owner: String,
        tag: String,
        role: String = "ROW",
        kind: String = "APP",
        dismiss: () -> Unit
    ) {
        entries[window] = Entry(owner, tag, role, kind, SystemClock.uptimeMillis(), dismiss)
    }

    /** 逻辑承载（没有实体 View 的宿主窗口/注入层）也登记，键用调用方自己的单例对象。 */
    fun registerCarrier(
        key: Any,
        owner: String,
        tag: String,
        role: String,
        kind: String,
        dismiss: () -> Unit
    ) {
        register(key, owner, tag, role, kind, dismiss)
    }

    fun unregister(window: Any) {
        entries.remove(window)
    }

    fun count(owner: String? = null): Int =
        if (owner == null) entries.size else entries.count { it.value.owner == owner }

    /** 按角色+类型计数：路由/清退不再只认 owner 字符串 */
    fun count(role: String, kind: String): Int =
        entries.values.count { it.role == role && it.kind == kind }

    /** 某个角色+类型是否还登记着（CapsuleRouter 的唯一路由事实） */
    fun has(role: String, kind: String): Boolean =
        entries.values.any { it.role == role && it.kind == kind }

    /** 某个 owner 下「还登记着、但不在存活集合里」的窗 */
    fun orphansOf(owner: String, alive: Set<Any>): List<Any> =
        entries.entries.filter { it.value.owner == owner && it.key !in alive }
            .map { it.key }

    fun ageMs(window: Any): Long {
        val e = entries[window] ?: return 0L
        return SystemClock.uptimeMillis() - e.bornAt
    }

    fun tagOf(window: Any): String = entries[window]?.tag ?: "?"

    fun roleOf(window: Any): String = entries[window]?.role ?: "?"

    fun kindOf(window: Any): String = entries[window]?.kind ?: "?"

    /** 某个角色的承载是否还登记着（路由判断用；只代表“还活着”，不代表一定可见） */
    fun hasRole(role: String): Boolean = entries.values.any { it.role == role }

    /** 角色汇总：`BIG_PANEL=1 BIG_ROW=4 SMALL_ROW=4 INJECT_PANEL=1` */
    fun roleSummary(): String {
        if (entries.isEmpty()) return "空"
        return entries.values.groupingBy { it.role }.eachCount()
            .entries.joinToString(" ") { "${it.key}=${it.value}" }
    }

    /** 给日志用的一句话：`大胶囊=4 小面板=4 注入=1` */
    fun summary(): String {
        if (entries.isEmpty()) return "空"
        return entries.values.groupingBy { it.owner }.eachCount()
            .entries.joinToString(" ") { "${it.key}=${it.value}" }
    }

    /** 最久的一扇窗活了多久（毫秒）：用来识别「收尾没回来」的老窗 */
    fun oldestAgeMs(): Long {
        val born = entries.values.minOfOrNull { it.bornAt } ?: return 0L
        return SystemClock.uptimeMillis() - born
    }

    /**
     * 按角色统一清退：大胶囊整块收起时，小面板/注入面板不能各自等自己的 5 秒。
     * 先摘登记再 dismiss，避免 dismiss 内部再 unregister 造成并发修改。
     */
    fun dismissRoles(roles: Set<String>): Int {
        val snapshot = entries.entries.filter { it.value.role in roles }
        var n = 0
        snapshot.forEach { (key, e) ->
            if (entries.remove(key) != null) {
                n++
                runCatching { e.dismiss() }
            }
        }
        return n
    }

    /** 全量清退（服务销毁/兜底）：各自 dismiss，随后清表；返回清退了几扇 */
    fun dismissAll(): Int {
        val snapshot = entries.toList()
        entries.clear()
        snapshot.forEach { (_, e) -> runCatching { e.dismiss() } }
        return snapshot.size
    }
}
