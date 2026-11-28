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
    private const val KEY_CAPSULE_STATUS = "notification.live.capsuleStatus"
    private const val KEY_LIVE_BUNDLE = "notification.live.capsule"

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

    /** 按当前活动通知重算条数；条数变了才回调（避免每秒 notify 触发无意义重排） */
    fun refresh(context: Context, active: Array<StatusBarNotification>?) {
        val list = active ?: return
        var n = 0
        for (sbn in list) {
            if (isLiveCapsule(sbn.notification)) n++
        }
        if (n == rows) return
        Log.d(TAG, "live reserve rows: $rows -> $n")
        rows = n
        notifyChanged()
    }

    private fun isLiveCapsule(n: Notification?): Boolean {
        val ex = n?.extras ?: return false
        val capsule = ex.getBundle(KEY_LIVE_BUNDLE)
        if (capsule != null) {
            // 只有 capsuleStatus == 1 才是「真的画在状态栏上」的胶囊
            return capsule.getInt(KEY_CAPSULE_STATUS, 0) == 1
        }
        // 少数应用只打 is_live 不带 capsule 子 Bundle：这种 Flyme 不画胶囊，不算
        return false
    }
}
