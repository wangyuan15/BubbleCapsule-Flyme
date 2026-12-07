package com.example.dynamicislandxposed

import android.os.SystemClock

/**
 * 第二步·窗口登记：全 App 只有这一张表。
 *
 * 以前三套清单各记各的窗——`CapsuleRowWindow`（大胶囊四行）、`AppRowPanel.RowWindow`（小面板行）、
 * `InboxPanelView`（注入面板）——谁的收尾没回来，谁的窗就成了别人看不见的孤儿。
 * 这里只做一件事：每扇窗建的时候登记、拆的时候注销，任何清点都能一眼看到「现在到底有几扇窗、都是谁的」。
 *
 * 只记不杀：清退仍由各自的 dismiss 收尾（它们还要撤模糊、还原手势），登记表只负责「谁还活着」。
 */
object RowWindowRegistry {

    private data class Entry(
        val owner: String,
        val tag: String,
        val bornAt: Long,
        val dismiss: () -> Unit
    )

    private val entries = LinkedHashMap<Any, Entry>()

    fun register(window: Any, owner: String, tag: String, dismiss: () -> Unit) {
        entries[window] = Entry(owner, tag, SystemClock.uptimeMillis(), dismiss)
    }

    fun unregister(window: Any) {
        entries.remove(window)
    }

    fun count(owner: String? = null): Int =
        if (owner == null) entries.size else entries.count { it.value.owner == owner }

    /** 某个 owner 下「还登记着、但不在存活集合里」的窗 */
    fun orphansOf(owner: String, alive: Set<Any>): List<Any> =
        entries.entries.filter { it.value.owner == owner && it.key !in alive }
            .map { it.key }

    fun ageMs(window: Any): Long {
        val e = entries[window] ?: return 0L
        return SystemClock.uptimeMillis() - e.bornAt
    }

    fun tagOf(window: Any): String = entries[window]?.tag ?: "?"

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

    /** 全量清退（服务销毁/兜底）：各自 dismiss，随后清表；返回清退了几扇 */
    fun dismissAll(): Int {
        val snapshot = entries.toList()
        entries.clear()
        snapshot.forEach { (_, e) -> runCatching { e.dismiss() } }
        return snapshot.size
    }
}
