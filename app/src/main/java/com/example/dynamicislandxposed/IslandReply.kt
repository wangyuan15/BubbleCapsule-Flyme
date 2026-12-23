package com.example.dynamicislandxposed

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * 通知直接回复。
 *
 * 只做一件事：记住监听器最近收到的通知对象（带 actions / remoteInputs），
 * 用户点「回复」时按原通知的 RemoteInput 把文本塞回去，不跳应用。
 *
 * 为什么不从收纳队列里拿：IslandMessage 只存文本、包名和点击意图，
 * Notification 不能落盘也不能跨进程传，所以监听器收到时就地留一份最近 8 条。
 */
object IslandReply {

    private const val MAX = 8

    /** key（StatusBarNotification.key）→ 原通知。按最近使用淘汰 */
    private val live = object : LinkedHashMap<String, Notification>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Notification>): Boolean =
            size > MAX
    }

    fun remember(key: String?, n: Notification?) {
        if (key.isNullOrBlank() || n == null) return
        synchronized(live) { live[key] = n }
    }

    fun forget(key: String?) {
        if (key.isNullOrBlank()) return
        synchronized(live) { live.remove(key) }
    }

    fun clear() {
        synchronized(live) { live.clear() }
    }

    /** 这条通知带不带可自由输入的 RemoteInput */
    fun canReply(key: String?): Boolean = replyAction(key) != null

    private fun replyAction(key: String?): Notification.Action? {
        if (key.isNullOrBlank()) return null
        val n = synchronized(live) { live[key] } ?: return null
        val actions = n.actions ?: return null
        // 不挑 allowFreeFormInput：部分 App 的回复动作没标这个 flag，但结果照样能收
        // （微信/短信实测都有这种写法）。有输入通道就算可回复，发送时优先自由输入那条。
        return actions.firstOrNull { a -> !a?.remoteInputs.isNullOrEmpty() }
    }

    /** 诊断：缓存里的通知到底带不带回复通道 */
    fun diagText(): String {
        val snap = synchronized(live) { live.entries.map { it.key to it.value } }
        if (snap.isEmpty()) return "无缓存"
        return snap.takeLast(6).joinToString(" ； ") { (k, n) ->
            val pkg = k.split("|").getOrNull(1) ?: "?"
            val acts = n.actions?.size ?: 0
            val inputs = n.actions?.sumOf { a -> a?.remoteInputs?.size ?: 0 } ?: 0
            "$pkg 动作=$acts 输入=$inputs"
        }
    }

    /** 输入框标题用：优先动作名（如「回复」），没有就空串 */
    fun label(key: String?): String = replyAction(key)?.title?.toString().orEmpty()

    /** 发送一条回复；成功返回 true */
    fun send(context: Context, key: String?, text: String): Boolean {
        val action = replyAction(key) ?: return false
        val input = action.remoteInputs?.firstOrNull { it.allowFreeFormInput }
            ?: action.remoteInputs?.firstOrNull() ?: return false
        return runCatching {
            val intent = Intent()
            val results = Bundle().apply { putCharSequence(input.resultKey, text) }
            RemoteInput.addResultsToIntent(arrayOf(input), intent, results)
            action.actionIntent.send(context, 0, intent)
            true
        }.getOrDefault(false)
    }

    /** 打开输入框 */
    fun openComposer(context: Context, key: String, title: String) {
        val i = Intent(context, ReplyActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(ReplyActivity.EXTRA_KEY, key)
            putExtra(ReplyActivity.EXTRA_TITLE, title)
        }
        runCatching { context.startActivity(i) }
    }
}
