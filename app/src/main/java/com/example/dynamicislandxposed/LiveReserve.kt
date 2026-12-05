package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 实况通知占用高度统计。
 *
 * 问题：Flyme 的实况胶囊画在状态栏那一条，而我们的自绘胶囊默认 `y = 8dp`（也在状态栏里），
 * 两者直接叠在一起——实况卡上的「右转 61 米」会被我们的胶囊压住一半。
 *
 * 做法：我们是 NotificationListener，手里有全量 `activeNotifications`，
 * 数一下「真正画着」的实况条数（`notification.live.capsuleStatus == 1`），
 * 折算成像素交给 [MediaIslandView]，落位时整体下移这么多。
 *
 * 为什么不用「我们发了实况」来当开关：外卖、计时器、别的音乐 App 的实况一样会占位置，
 * 按通知统计才不会被别的应用挤到。
 */
object LiveReserve {

    private const val TAG = "DynamicIsland"

    /** 当前实况条数（0 = 没有实况，按用户设置的原位落） */
    @Volatile
    var rows: Int = 0
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun observe(block: () -> Unit) {
        if (!listeners.contains(block)) listeners.add(block)
    }

    fun unobserve(block: () -> Unit) {
        listeners.remove(block)
    }

    /** 让位高度：条数 × 单条让位 dp（设置里可调，0 表示不让位） */
    fun px(context: Context): Int {
        val n = rows
        if (n <= 0) return 0
        val perDp = IslandPrefs.liveAvoidDp(context)
        if (perDp <= 0) return 0
        return (perDp * n * context.resources.displayMetrics.density).toInt()
    }

    /** 位置设置变了（用户拖动 y 或改让位 dp）：只通知，不改条数 */
    fun notifyChanged() {
        for (l in listeners) runCatching { l() }
    }

    /**
     * 双行实况包名：这些 App 的在途卡片（外卖进度 / 驾车导航）比普通实况高一行，
     * 一条占**两个实况位**，胶囊按 2× 每条让位高度下移。
     */
    private val DOUBLE_ROW_PKGS = setOf(
        "com.sankuai.meituan",                 // 美团
        "com.sankuai.meituan.takeoutnew",     // 美团外卖
        "com.baidu.BaiduMap",                  // 百度地图
        "com.meizu.suggestion"                // 魅族系统生成的实况建议卡
    )

    /**
     * 兜底识别：这些包没按 Flyme 实况 extras 发通知，但常驻（在途）通知本身就是
     * 状态栏那张卡片 —— 导航中 / 配送中一直在，结束后通知撤掉。
     */
    private fun fallbackLive(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName !in DOUBLE_ROW_PKGS) return false
        val n = sbn.notification ?: return false
        return (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
    }

    /** 一条实况占几个位：双行包 ×2，其余 ×1 */
    private fun weight(pkg: String?): Int = if (pkg in DOUBLE_ROW_PKGS) 2 else 1

    /** 最近一次实况占用的逐条快照（诊断用）：包名 / 位 / 文案 */
    @Volatile
    private var lastLive: List<String> = emptyList()

    /** 诊断：当前是谁在占实况位（逐条包名 + 位数 + 文案），没有就写无 */
    fun diagText(): String {
        val list = lastLive
        if (list.isEmpty()) return "无实况占用"
        return list.joinToString(" ｜ ")
    }

    /** 按当前活动通知重算条数；条数变了才回调（避免每秒 notify 触发无意义重排） */
    fun refresh(context: Context, active: Array<StatusBarNotification>?) {
        val list = active ?: return
        var n = 0
        // 诊断快照每次刷新都更新：条数没变但「谁在占」可能已经换人了
        val occupants = ArrayList<String>(4)
        for (sbn in list) {
            val live = isLiveCapsule(sbn.notification)
            val fallback = !live && fallbackLive(sbn)
            if (!live && !fallback) continue
            val w = weight(sbn.packageName)
            n += w
            val why = if (live) liveLabel(sbn.notification) else "常驻在途卡片"
            occupants.add("${sbn.packageName}（$why）×$w")
        }
        lastLive = occupants
        if (n == rows) return
        Log.d(TAG, "live reserve rows: $rows -> $n")
        rows = n
        notifyChanged()
    }

    /** 诊断用的短标签：实况类型 + 文案前几个字，够认出是哪张卡片 */
    private fun liveLabel(n: Notification?): String {
        val info = FlymeLive.parse(n) ?: return "实况"
        val content = info.content?.replace('\n', ' ')?.take(14)
        val type = info.liveType?.let { "type$it" } ?: "实况"
        return if (content.isNullOrBlank()) type else "$type $content"
    }

    fun isLiveCapsule(n: Notification?): Boolean =
        FlymeLive.parse(n)?.drawn == true

    /** 诊断：把当前占位的实况逐条列出来，方便对上「到底是谁在挤位置」 */
    fun describe(context: Context, active: Array<StatusBarNotification>?): String {
        val list = active.orEmpty()
        val items = list.mapNotNull { sbn ->
            describeLive(sbn)?.let { "${sbn.packageName}：$it" }
        }
        if (items.isEmpty()) return "无实况通知"
        return items.joinToString("\n")
    }

    /** 单条实况的诊断描述（含兜底双行卡片）；不是实况返回 null */
    fun describeLive(sbn: StatusBarNotification): String? {
        val d = FlymeLive.describe(sbn.notification)
        if (d != null) return d
        if (fallbackLive(sbn)) return "常驻在途卡片 ×2位"
        return null
    }
}
