package com.example.dynamicislandxposed

import android.content.Context

/**
 * 统一删除入口（dev-715，用户口径：先收「删什么 + 撤通知」两件，撤回仍留两套实现）。
 *
 * 以前「删一条消息 / 删一个应用 / 清一层」在六处各写一遍：
 * 留快照 → 排待撤通知 → 改队列 → 刷角标和花 → 弹撤回，
 * 每加一处就得挨个补，补漏一处就是「胶囊没了、通知栏还在」。
 *
 * 这里只做五步的数据与顺序，UI 侧（面板重推、花、撤回胶囊、角标）全部交给 [Sink]：
 * 同一件事只有一份实现，调用点只报「我在哪一面（surface）、从哪来（source）删了什么」。
 */
object InboxMutation {

    /** 删除发生在哪一面：决定面板怎么重推、撤回胶囊用哪套实现 */
    enum class Surface {
        /** App 逐扇窗小面板（API 承载） */
        API_PANEL,
        /** 宿主画的小面板（行事件回传） */
        HOST_PANEL,
        /** App 自己画的小面板（本地兜底） */
        LOCAL_PANEL,
        /** 不在任何面板上（点会话直达、点大胶囊、清空后收尾） */
        NONE
    }

    interface Sink {
        val ctx: Context

        /** 队列落盘 */
        fun persist()

        /** 第 2 步：把这些消息的原通知排进待撤表（开关与撤回窗口都在 Sink 那一份实现里判） */
        fun scheduleNotifyClear(messages: List<IslandMessage>)

        /** 第 4 步：角标、花、面板跟着变 */
        fun afterQueueChanged(surface: Surface, layer: Int, pkg: String, user: Int, left: Int)

        /** 清空一层的收尾（面板收掉、留快照、弹撤回），单独一支是因为要收两层窗 */
        fun afterClear(mode: Int, snapshot: List<IslandMessage>, left: Int)

        /** 第 5 步：弹撤回胶囊（App / 宿主两套实现由 Sink 决定，这里只递快照） */
        fun showUndo(surface: Surface, layer: Int, pkg: String, user: Int, snapshot: List<IslandMessage>)

        /** 统一一条删除日志：删了什么、从哪来、剩几条 */
        fun record(source: String, layer: Int, pkg: String, count: Int, left: Int)
    }

    /** 删一个应用（含分身）在这一层的全部消息 */
    fun deleteApp(sink: Sink, pkg: String, user: Int, surface: Surface, source: String) {
        val snap = IslandInbox.all().filter { it.pkg == pkg && it.user == user }
        sink.scheduleNotifyClear(snap)
        IslandInbox.removeApp(pkg, user)
        sink.persist()
        val left = IslandInbox.size
        sink.afterQueueChanged(surface, 1, pkg, user, left)
        sink.showUndo(surface, 1, pkg, user, snap)
        sink.record(source, 1, pkg, snap.size, left)
    }

    /** 删一个会话（整行）；纯消息行（contact 为空）顺带摘掉那条消息 */
    fun deleteConversation(sink: Sink, conv: IslandInbox.IslandConversation, surface: Surface, source: String) {
        val snap = conv.messages.toList()
        sink.scheduleNotifyClear(snap)
        IslandInbox.removeConversation(conv.pkg, conv.contact, conv.user)
        if (conv.contact.isBlank()) IslandInbox.removeMessage(conv.last)
        sink.persist()
        val left = IslandInbox.size
        sink.afterQueueChanged(surface, 2, conv.pkg, conv.user, left)
        sink.showUndo(surface, 2, conv.pkg, conv.user, snap)
        sink.record(source, 2, conv.pkg, snap.size, left)
    }

    /** 删单条消息（点列表某一条、大胶囊点掉） */
    fun deleteMessage(sink: Sink, msg: IslandMessage, surface: Surface, layer: Int, source: String) {
        sink.scheduleNotifyClear(listOf(msg))
        IslandInbox.removeMessage(msg)
        sink.persist()
        val left = IslandInbox.size
        sink.afterQueueChanged(surface, layer, msg.pkg, msg.user, left)
        sink.record(source, layer, msg.pkg, 1, left)
    }

    /** 清空当前层：应用层清这些应用，联系人层只清当前应用（分身）下的会话 */
    fun clearLayer(sink: Sink, mode: Int, pkg: String, user: Int, source: String) {
        val snapshot: List<IslandMessage> = when (mode) {
            1 -> {
                val groups = IslandInbox.appGroups()
                val hit = IslandInbox.all().filter { msg ->
                    groups.any { it.pkg == msg.pkg && it.user == msg.user }
                }
                groups.forEach { IslandInbox.removeApp(it.pkg, it.user) }
                hit
            }
            2 -> {
                val convs = IslandInbox.conversationsOf(pkg, user)
                val hit = convs.flatMap { it.messages }
                convs.forEach { conv ->
                    IslandInbox.removeConversation(conv.pkg, conv.contact, conv.user)
                    if (conv.contact.isBlank()) IslandInbox.removeMessage(conv.last)
                }
                hit
            }
            else -> return
        }
        if (snapshot.isEmpty()) return
        sink.scheduleNotifyClear(snapshot)
        sink.persist()
        val left = IslandInbox.size
        sink.afterClear(mode, snapshot, left)
        sink.record("清空/$source", mode, pkg, snapshot.size, left)
    }
}
