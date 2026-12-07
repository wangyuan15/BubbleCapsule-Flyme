package com.example.dynamicislandxposed

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs

/**
 * 胶囊落位的**唯一校验入口**（布局仲裁第一版）。
 *
 * 以前每个 owner 各写一份「写 y → 回读 → 不对再补」：
 * 大胶囊在 `CapsuleRowWindow.moveTo` 里补、`MediaIslandView` 又补一次；
 * 小面板只在 `moveToAnimated` 落地那一刻写一次，被系统吞了就永远低一格。
 * 08:49 的 `音乐行 423 → 247（回读=423 未生效）` 就是后者。
 *
 * 现在统一成：算坐标的仍然归各自（大胶囊按槽位、小面板按 topY+slot），
 * **写窗、回读、补写、放弃**全部走这里，重试节奏只有一份。
 */
object CapsuleLayoutArbiter {

    /** 回读差 ≤2px 视为已到位（窗口内边距/阴影抖动） */
    private const val TOLERANCE_PX = 2

    /** 一轮补写等多久：系统重排这批窗通常一两帧就稳定 */
    private const val RETRY_DELAY_MS = 32L

    private const val MAX_ROUNDS = 3

    private val handler = Handler(Looper.getMainLooper())

    /** 每颗胶囊的校验令牌：目标变了/窗撤了，旧补写自动作废 */
    private val tokens = HashMap<String, Int>()

    class Item(
        val key: String,
        val targetY: Int,
        val apply: (Int) -> Unit,
        val read: () -> Int
    )

    /** 立刻写一遍，然后按统一节奏补写到生效（对上了就静默，不刷日志） */
    fun applyAll(tag: String, items: List<Item>) {
        if (items.isEmpty()) return
        val pending = items.filter { !isInPlace(it) }
        if (pending.isEmpty()) return
        pending.forEach { runCatching { it.apply(it.targetY) } }
        schedule(tag, pending, round = 1, startedAt = SystemClock.uptimeMillis())
    }

    /**
     * 动画落位后的校验：等动画跑完再比，不对就补写。
     * 小面板的补位是 `moveToAnimated(190ms)`，动画途中读到的都是中间值，必须等。
     */
    fun verifyLater(
        tag: String,
        key: String,
        targetY: Int,
        apply: (Int) -> Unit,
        read: () -> Int,
        delayMs: Long
    ) {
        val token = (tokens[key] ?: 0) + 1
        tokens[key] = token
        handler.postDelayed({
            if (tokens[key] != token) return@postDelayed
            val item = Item(key, targetY, apply, read)
            if (!isInPlace(item)) {
                runCatching { apply(targetY) }
                schedule(tag, listOf(item), round = 1, startedAt = SystemClock.uptimeMillis())
            }
        }, delayMs.coerceAtLeast(0L))
    }

    /** 窗关掉时作废它的补写，避免往已经 dismiss 的窗口里写 */
    fun forget(key: String) {
        tokens[key] = (tokens[key] ?: 0) + 1
    }

    private fun isInPlace(item: Item): Boolean {
        val now = runCatching { item.read() }.getOrDefault(Int.MIN_VALUE)
        return now != Int.MIN_VALUE && abs(now - item.targetY) <= TOLERANCE_PX
    }

    private fun schedule(tag: String, pending: List<Item>, round: Int, startedAt: Long) {
        handler.postDelayed({
            val still = pending.filter { !isInPlace(it) }
            if (still.isEmpty()) {
                return@postDelayed
            }
            if (round >= MAX_ROUNDS) {
                IslandTapDiag.recordEvent(
                    null, "LAYOUT", tag, "Arbiter",
                    "补写放弃 ${still.joinToString { "${it.key}→${it.targetY}(回读=${runCatching { it.read() }.getOrNull()})" }}" +
                        " 轮=${MAX_ROUNDS} 耗时=${SystemClock.uptimeMillis() - startedAt}ms"
                )
                return@postDelayed
            }
            still.forEach { runCatching { it.apply(it.targetY) } }
            schedule(tag, still, round + 1, startedAt)
        }, RETRY_DELAY_MS)
    }
}
