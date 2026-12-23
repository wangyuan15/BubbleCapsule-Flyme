package com.example.dynamicislandxposed

import android.content.Context
import java.util.ArrayDeque

/**
 * 消息收纳队列。
 *
 * 以前只留「最后一条」，来第二条就把前一条覆盖了。这里改成有上限的队列：
 * 新消息入队尾，停靠的花朵上显示条数，点花朵按「最新 → 次新」的顺序轮播，
 * 滑走即清空。队列落盘保存标题/正文/包名，进程重建后条数还在。
 */
data class IslandMessage(
    val pkg: String,
    val title: String,
    val text: String,
    val time: Long,
    /** 通知自带的点击意图，点击胶囊时用它跳回应用（不落盘，进程重启后为空） */
    val pending: android.app.PendingIntent? = null,
    /** 验证码 / 取件码这类需要留着看的：清空时不清它 */
    val pinned: Boolean = false,
    /** 通知来自哪个用户空间：0=机主，微信/QQ 分身通常在 10 或 999 */
    val user: Int = 0,
    /** 导航类提示（百度/高德/腾讯地图）：同一应用只留最新一条，不要一步一个胶囊 */
    val nav: Boolean = false,
    /** 原通知的 key：导航/外卖这类「一条通知反复刷新」的，用它合并而不是每次都新增 */
    val notifKey: String = "",
    /** 这条来自聚合推送（魅族「推送服务」等），点击时按真实包名拉起，别信推送服务的 pending */
    val push: Boolean = false
) {
    val key: String get() = "$pkg|$user|$title|$text"

    /** 测试台造的假消息：靠正文前缀认，分组/清理都用它 */
    fun isTest(): Boolean = text.startsWith(CapsuleTest.TAG)
}

object IslandInbox {

    private const val MAX = 16
    private const val PREFS = "island_inbox"
    private const val KEY_ITEMS = "items"

    private val items = ArrayDeque<IslandMessage>()

    val size: Int get() = items.size

    fun current(): IslandMessage? = items.peekLast()

    /** 诊断：队列里有多少条带原通知 key（带 key 才有回复的可能），打出最近两条的 key 前缀 */
    fun replyKeyDiag(): String = synchronized(items) {
        if (items.isEmpty()) return "空"
        val withKey = items.filter { it.notifKey.isNotBlank() }
        if (withKey.isEmpty()) return "0/${items.size} 条带key"
        "${withKey.size}/${items.size} 条带key：" +
            withKey.takeLast(2).joinToString("，") { "${it.pkg.substringAfterLast('.')}=${it.notifKey.take(16)}" }
    }

    /** 大胶囊只显示最新一条：×N 用这一条所属应用/用户空间的未读数，不把全量未读塞进来 */
    fun countFor(pkg: String, user: Int): Int =
        items.count { it.pkg == pkg && it.user == user }

    /** 入队；与最近一条完全相同的消息在 2 秒内忽略 */
    fun add(message: IslandMessage) {
        // 同一条通知被两条路径各收一次时（hook 副本不带用户空间=0，监听器带 userId=999），
        // 屏幕上就是「微信 + 微信·分身」两条一模一样。以非 0 用户空间那份为准：
        // 分身/多用户那份带 userId、key、PendingIntent，信息更全。
        if (message.user != 0) {
            val ownerCopy = items.firstOrNull {
                it.user == 0 && it.pkg == message.pkg &&
                    it.title == message.title && it.text == message.text &&
                    message.time - it.time < 5000L
            }
            if (ownerCopy != null) items.remove(ownerCopy)
        } else {
            val cloneCopy = items.firstOrNull {
                it.user != 0 && it.pkg == message.pkg &&
                    it.title == message.title && it.text == message.text &&
                    message.time - it.time < 5000L
            }
            if (cloneCopy != null) return
        }
        // 导航提示：每一步都发一条新通知（key 各不相同），这里按应用只留最新一条。
        // 新手提示若只是应用名（「百度地图/百度地图」），沿用上一条真正的指路文案。
        if (message.nav) {
            val old = items.lastOrNull {
                it.nav && it.pkg == message.pkg && it.user == message.user
            }
            if (old != null) {
                items.remove(old)
                items.addLast(
                    message.copy(
                        text = message.text,
                        pinned = old.pinned || message.pinned,
                        time = message.time
                    )
                )
                return
            }
        }
        // 导航这类一条通知反复刷正文：按通知 key 覆盖同一条，而不是堆出一串 ×1
        if (message.notifKey.isNotEmpty() && message.pkg !in CHAT_PACKAGES) {
            val existing = items.firstOrNull {
                it.notifKey == message.notifKey && it.pkg == message.pkg && it.user == message.user
            }
            if (existing != null) {
                items.remove(existing)
                items.addLast(
                    message.copy(pinned = existing.pinned || message.pinned)
                )
                return
            }
        }
        val last = items.peekLast()
        if (last != null && last.key == message.key &&
            message.time - last.time < 2000L
        ) return

        items.addLast(message)
        while (items.size > MAX) items.pollFirst()
    }

    /** 聊天类应用：同一个人（= 通知标题）的多条消息合成一个会话 */
    fun isChatPackage(pkg: String): Boolean = pkg in CHAT_PACKAGES

    private val CHAT_PACKAGES = setOf(
        "com.tencent.mm",          // 微信
        "com.tencent.mobileqq",    // QQ
        "com.tencent.tim",         // TIM
        "com.tencent.wework"       // 企业微信
    )

    /** 一个会话：同一个人 / 同一条非聊天通知 */
    data class IslandConversation(
        val pkg: String,
        val contact: String,
        val messages: List<IslandMessage>,
        val user: Int = 0
    ) {
        val count: Int get() = messages.size
        val last: IslandMessage get() = messages.last()
        val key: String get() = "$pkg|$user|$contact"
    }

    /**
     * 按「人」聚合：微信/QQ 用通知标题当联系人，同一个人多条合成一个会话；
     * 非聊天应用（系统推送、验证码）不合并，一条一个会话。
     */
    fun conversations(): List<IslandConversation> {
        val buckets = LinkedHashMap<String, MutableList<IslandMessage>>()
        for (msg in items) {
            // 测试台塞进来的假消息带 tag：非聊天应用也按标题分人，
            // 否则「4 个应用各 4 个联系人」在淘宝/美团这种包上会被并成 1 个会话
            val chat = (msg.pkg in CHAT_PACKAGES || msg.isTest()) && msg.title.isNotBlank()
            // 非聊天应用没有「人」：同一应用的多条就是一组，全并进一个会话
            val key = if (chat) "${msg.pkg}|${msg.user}|${msg.title}"
            else "${msg.pkg}|${msg.user}|#app"
            buckets.getOrPut(key) { mutableListOf() }.add(msg)
        }
        return buckets.values
            .map { list ->
                val first = list.first()
                IslandConversation(
                    pkg = first.pkg,
                    contact = if (first.pkg in CHAT_PACKAGES || first.isTest()) first.title else "",
                    messages = list.toList(),
                    user = first.user
                )
            }
            .sortedByDescending { it.last.time }
    }

    /** 第一层：按应用聚合（应用 + 总条数 + 最后一条内容） */
    data class AppGroupInfo(
        val pkg: String,
        val count: Int,
        val lastText: String,
        val lastTitle: String,
        val lastTime: Long,
        val user: Int = 0,
        /** 这个应用下收纳了几个联系人；=1 时应用行直达聊天，不再显示「×1 ›」 */
        val contacts: Int = 1,
        /** 最新一条的原通知 key：应用行也能挂「回复」，单联系人时不用进第二层 */
        val lastKey: String = ""
    )


    fun appGroups(): List<AppGroupInfo> {
        val buckets = LinkedHashMap<String, MutableList<IslandMessage>>()
        for (msg in items) buckets.getOrPut("${msg.pkg}|${msg.user}") { mutableListOf() }.add(msg)
        return buckets.values
            .map {
                val last = it.last()
                // 联系人个数 = 点进这个应用后能看到几个联系人胶囊，口径必须和
                // conversationsOf() 完全一致：聊天应用按通知标题分人，标题空的和
                // 非聊天应用都落进同一个 #app 会话，各算 1 个。
                val contacts = it.map { m ->
                    if ((m.pkg in CHAT_PACKAGES || m.isTest()) && m.title.isNotBlank()) "c:${m.title}"
                    else "#app"
                }.distinct().size
                AppGroupInfo(
                    pkg = last.pkg,
                    count = it.size,
                    lastText = last.text.ifBlank { last.title },
                    lastTitle = last.title,
                    lastTime = last.time,
                    user = last.user,
                    contacts = contacts,
                    lastKey = last.notifKey
                )
            }
            .sortedByDescending { it.lastTime }
    }

    /** 第二层：某个应用（某个用户空间）下的联系人分组 */
    fun conversationsOf(pkg: String, user: Int = 0): List<IslandConversation> =
        conversations().filter { it.pkg == pkg && it.user == user }

    /** 清空某个会话的全部消息，返回剩余总条数 */    /** 清空某个会话的全部消息，返回剩余总条数 */
    fun removeConversation(pkg: String, contact: String, user: Int = 0): Int {
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val msg = iterator.next()
            val match = if (contact.isBlank()) false
            else msg.pkg == pkg && msg.title == contact && msg.user == user
            if (match) iterator.remove()
        }
        return items.size
    }

    /** 清空某个应用（指定用户空间）的全部消息，返回剩余条数 */
    fun removeApp(pkg: String, user: Int): Int {
        items.removeAll { it.pkg == pkg && it.user == user }
        return items.size
    }

    /** VPN / 代理类应用包名线索（V2VPN / Clash / WireGuard / v2ray 等） */
    private val VPN_PKG_HINTS = Regex(
        "(?i)(vpn|proxy|prox|clash|wireguard|v2ray|shadowsocks|shadowsocksr|nekobox|nekoray|surfboard|tun2socks|clashmeta)"
    )
    private val VPN_RATE_HINTS = Regex("\\d+(?:\\.\\d+)?\\s*[KMGT]?B/s", RegexOption.IGNORE_CASE)
    private val VPN_OFF_HINTS = listOf("未连接", "已断开", "未开启", "已关闭", "已停止", "已停用", "未运行")

    fun isVpnLikePkg(pkg: String): Boolean = VPN_PKG_HINTS.containsMatchIn(pkg)

    private fun looksLikeVpnMessage(m: IslandMessage): Boolean =
        isVpnLikePkg(m.pkg) || VPN_RATE_HINTS.containsMatchIn(m.text) ||
            VPN_OFF_HINTS.any { m.title.contains(it) || m.text.contains(it) }

    /** 收纳队列里疑似 VPN/代理状态通知的包名（用于启动时清理旧版本错误收纳的残留胶囊） */
    fun vpnLikePackages(): List<String> =
        items.filter { looksLikeVpnMessage(it) }.map { it.pkg }.distinct()

    /**
     * dev-927：VPN 断开 / 状态刷新时把误收进收纳队列的 VPN 状态胶囊删掉。
     * 正常消息一律不动；只清 VPN 包名（或带速率/断开文案）的条目。
     * @return 删掉的条数
     */
    fun removeVpnEntries(pkg: String): Int {
        if (pkg.isBlank()) return 0
        var removed = 0
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val m = iterator.next()
            if (m.pkg == pkg && looksLikeVpnMessage(m)) {
                iterator.remove()
                removed++
            }
        }
        return removed
    }

    /** 按应用聚合：最新出现的应用排在前面，附带该应用的消息条数 */
    data class AppGroup(val pkg: String, val count: Int)

    fun groups(): List<AppGroup> {
        val seen = HashMap<String, Int>()
        val order = ArrayList<String>()
        val iterator = items.descendingIterator()
        while (iterator.hasNext()) {
            val msg = iterator.next()
            if (seen.containsKey(msg.pkg)) {
                seen[msg.pkg] = seen[msg.pkg]!! + 1
            } else {
                seen[msg.pkg] = 1
                order.add(msg.pkg)
            }
        }
        return order.map { AppGroup(it, seen[it] ?: 0) }
    }

    /** 取某应用的下一条（在该应用内轮播） */
    fun nextFor(pkg: String): IslandMessage? {
        val ofPkg = items.filter { it.pkg == pkg }
        if (ofPkg.isEmpty()) return null
        if (ofPkg.size == 1) return ofPkg.first()
        val newest = ofPkg.last()
        items.remove(newest)
        items.addFirst(newest)
        return items.filter { it.pkg == pkg }.lastOrNull()
    }

    /** 轮播：把当前这条移到最旧，返回下一条（没有更多时返回自己） */
    fun rotate(): IslandMessage? {
        val last = items.pollLast() ?: return null
        items.addFirst(last)
        return items.peekLast()
    }

    /** 全部消息的快照：一键清空前先拿一份，好按开关逐条撤掉通知栏原通知 */
    fun all(): List<IslandMessage> = items.toList()

    /** 撤回：把清空前的快照按原顺序塞回队列（仍受 MAX 上限约束） */
    fun restoreAll(snapshot: List<IslandMessage>) {
        if (snapshot.isEmpty()) return
        val kept = items.toList()
        items.clear()
        (snapshot + kept).forEach { items.addLast(it) }
        while (items.size > MAX) items.removeFirst()
    }

    fun clear() = items.clear()

    /** 只删测试台塞进来的假消息（正文带 tag），真实通知一条都不动 */
    fun removeTagged(prefix: String): Int {
        items.removeAll { it.text.startsWith(prefix) }
        return items.size
    }

    /** 点开具体消息后删掉这一条，返回剩余条数 */
    fun removeMessage(message: IslandMessage): Int {
        items.remove(message)
        return items.size
    }

    /**
     * 队列里是否已经有这条。
     * 给「监听器重连重放」用：进程重启后 notifKey/pending 都不落盘，只能按 包名 + 标题/正文 认。
     */
    fun contains(pkg: String, title: String, text: String): Boolean = items.any {
        it.pkg == pkg && (it.title == title || (text.isNotBlank() && it.text == text))
    }

    /** 某应用当前最新的一条（没有就返回 null） */
    fun newestOf(pkg: String): IslandMessage? = items.lastOrNull { it.pkg == pkg }

    /** 某应用还有几条 */
    fun countOf(pkg: String): Int = items.count { it.pkg == pkg }

    /** 通知被应用撤回 / 用户清掉时，把对应收纳条目也去掉；返回剩余条数 */
    fun remove(pkg: String, text: String?): Int {
        val iterator = items.iterator()
        while (iterator.hasNext()) {
            val msg = iterator.next()
            if (msg.pkg == pkg && (text.isNullOrBlank() || msg.text == text)) {
                iterator.remove()
            }
        }
        return items.size
    }

    // ---------------------------------------------------------------- 落盘

    fun persist(context: Context) {
        val encoded = items.joinToString("\u0002") {
            "${it.pkg}\u0001${it.title}\u0001${it.text}\u0001${if (it.pinned) 1 else 0}\u0001${it.user}\u0001${if (it.nav) 1 else 0}"
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ITEMS, encoded)
            .apply()
    }

    fun restore(context: Context) {
        if (items.isNotEmpty()) return
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, null) ?: return
        if (raw.isBlank()) return
        raw.split("\u0002").forEach { entry ->
            val parts = entry.split("\u0001")
            if (parts.size >= 3) {
                items.addLast(
                    IslandMessage(
                        parts[0], parts[1], parts[2], 0L,
                        pinned = parts.getOrNull(3)?.trim() == "1",
                        user = parts.getOrNull(4)?.trim()?.toIntOrNull() ?: 0,
                        nav = parts.getOrNull(5) == "1"
                    )
                )
            }
        }
        while (items.size > MAX) items.pollFirst()
    }

    fun wipe(context: Context) {
        // 验证码这类钉住的条目留着，用户还要看
        items.removeAll { !it.pinned }
        if (items.isNotEmpty()) {
            persist(context)
            return
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_ITEMS).apply()
    }
}
