package com.example.dynamicislandxposed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 顶部这一组胶囊的**入场时序**，统一在这里管。
 *
 * 以前的毛病：点一下花，大胶囊（音乐岛 / 最新消息）和小面板各自从右边滑进来，
 * 谁先谁后靠几个标记互相等 —— `DockBus.deferEnter`（大胶囊先停在屏外）、
 * `DockBus.holdPanelYield`（面板还没让位，大胶囊别上）、`DockBus.onSmallPanelIdle`
 * （面板空闲了，放行大胶囊）。任何一条回调没回来，另一个就永远等着：
 * 表现出来就是「胶囊不弹了」「面板停在大胶囊下面不动」，而且每个点都要各写一份等待。
 *
 * 现在只有一份时间轴：
 *  - 一步一个动作，返回 false 表示"这一步没内容"，**立刻**跳到下一步（不留空档）；
 *  - 返回 true 则等 [gapAfterMs]（默认 [GAP_MS]）再走下一步，节奏从上到下固定；
 *  - 新的入场直接作废旧的（[cancel]），旧动作不会再落到已经关掉的窗上。
 *
 * 那几个"谁等谁"的标记仍然对外保留（[DockBus] 转发到这里），但一律带超时：
 * 到点没人放行就强制放掉，不会再出现"永远卡在等"。
 */
object CapsuleEntry {

    /** 一步入场动画的时长：和大胶囊右入同一条曲线，别各写一份 */
    const val ENTER_MS = 260L

    /** 上一步落位到下一步起跑之间的缝 */
    const val GAP_MS = 40L

    /**
     * **入场间隔**：不管大胶囊、大胶囊里的第二行、还是小面板的每一行，
     * 相邻两枚的起跑时间差都是这一个数。以前大胶囊→小面板差 320ms、
     * 小面板内部差 70ms，一大一小两种节奏，看着就不像一条流水。
     *
     * 12-07：80 → 90。大小胶囊同时入场时自上而下是一整条流水，
     * 80ms 在 320ms 的入场动画里看着还是「一起冒出来」，90ms 才数得清颗数。
     */
    const val ENTRY_STEP_MS = 90L

    /** 兼容旧名字：列表侧错峰也走同一个数 */
    const val ROW_STAGGER_MS = ENTRY_STEP_MS

    /** 闸门最长挂多久：一次入场动画 260ms，留一倍余量 */
    private const val GATE_TIMEOUT_MS = 700L

    /**
     * 两步分开：步进任务一条、闸门超时一条。
     * 以前共用一个 handler，[cancel] 里 `removeCallbacksAndMessages(null)` 会把闸门的 700ms 超时
     * 一并清掉 —— 那之后闸门就只能永远等一个可能不回来的回调。
     */
    private val stepHandler = Handler(Looper.getMainLooper())
    private val gateHandler = Handler(Looper.getMainLooper())
    private var gen = 0
    /** 时间轴上还有没跑完的步骤（用来滤掉重复的收起回调刷出的「作废」日志） */
    private var active = false

    @Volatile
    private var ctx: Context? = null

    @Volatile
    var holdPanelYield: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) armGate("holdPanelYield")
        }

    @Volatile
    var deferEnter: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) armGate("deferEnter")
        }

    @Volatile
    var bigCapsuleEntering: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) armGate("bigCapsuleEntering")
        }

    /**
     * [deferEnter] 超时后的兜底：这条路上没人来放行，大胶囊就会一直冻在屏外。
     * 由服务注册，把大胶囊直接推上屏。
     */
    @Volatile
    var onDeferTimeout: (() -> Unit)? = null

    private fun armGate(name: String) {
        gateHandler.postDelayed({
            val still = when (name) {
                "holdPanelYield" -> holdPanelYield
                "deferEnter" -> deferEnter
                else -> bigCapsuleEntering
            }
            if (!still) return@postDelayed
            when (name) {
                "holdPanelYield" -> holdPanelYield = false
                "deferEnter" -> deferEnter = false
                else -> bigCapsuleEntering = false
            }
            IslandTapDiag.recordEvent(
                ctx, "ENTRY", "入场闸门", "CapsuleEntry", "$name 超时强制放行"
            )
            if (name == "deferEnter") {
                runCatching { onDeferTimeout?.invoke() }
            }
        }, GATE_TIMEOUT_MS)
    }

    /** 一步：run 返回 false = 这步没有内容，立刻跳下一步 */
    class Step(
        val name: String,
        val gapAfterMs: Long = GAP_MS,
        /** 这步跑完还要等这个条件成立才进下一步（大胶囊要等它真起跑） */
        val waitFor: (() -> Boolean)? = null,
        val waitTimeoutMs: Long = 700L,
        val run: () -> Boolean
    )

    /** 作废正在进行的那条时间轴（收起、再点一次、换内容都要先 cancel） */
    fun cancel(reason: String = "") {
        gen++
        // 时间轴本来就没在跑：这是「重复的收起回调」，不用记一条作废（日志里会成对出现）
        val wasActive = active
        active = false
        // 只清步进，不动闸门超时
        stepHandler.removeCallbacksAndMessages(null)
        if (reason.isNotEmpty() && wasActive) {
            IslandTapDiag.recordEvent(ctx, "ENTRY", "入场", "CapsuleEntry", "作废：$reason")
        }
    }

    /**
     * 跑一条入场时间轴。步骤按"从上到下"的物理顺序给：先上面那枚大胶囊，再下面的列表。
     */
    fun play(context: Context?, tag: String, vararg steps: Step) {
        if (context != null) ctx = context.applicationContext ?: context
        cancel("新的入场：$tag")
        val my = gen
        active = true
        IslandTapDiag.recordEvent(ctx, "ENTRY", "入场", "CapsuleEntry", "$tag 共 ${steps.size} 步")
        step(tag, steps, 0, my)
    }

    /** 16ms 轮询一个条件，超时也放行（大胶囊建窗失败时不能让面板永远等） */
    private fun awaitCondition(
        cond: () -> Boolean,
        timeoutMs: Long,
        my: Int,
        then: () -> Unit
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        val poll = object : Runnable {
            override fun run() {
                if (my != gen) return
                val ok = runCatching { cond() }.getOrDefault(true)
                if (ok) { then(); return }
                if (SystemClock.uptimeMillis() >= deadline) {
                    IslandTapDiag.record(ctx, "ENTRY 等大胶囊超时 ${timeoutMs}ms，直接放行小面板")
                    then()
                    return
                }
                stepHandler.postDelayed(this, 16L)
            }
        }
        stepHandler.post(poll)
    }

    private fun step(tag: String, steps: Array<out Step>, i: Int, my: Int) {
        if (my != gen) return
        if (i >= steps.size) {
            active = false
            IslandTapDiag.recordEvent(ctx, "ENTRY", "入场", "CapsuleEntry", "$tag 完成")
            return
        }
        val s = steps[i]
        val showed = runCatching { s.run() }.getOrElse {
            IslandTapDiag.record(ctx, "ENTRY ${s.name} 抛了：${it.javaClass.simpleName}")
            false
        }
        if (!showed) {
            // 没内容的那一步不留空档：紧接着走下一步，别让用户等一个空拍的 300ms
            step(tag, steps, i + 1, my)
            return
        }
        IslandTapDiag.recordEvent(
            ctx, "ENTRY", "入场", "CapsuleEntry", "${s.name} 已入场"
        )
        val wait = s.waitFor
        if (wait != null) {
            // 大胶囊这一步只负责「把窗建起来」，真正起跑可能在 100~300ms 之后
            //（收批 32ms + 建窗的同步开销）。小面板必须等到它真起跑再排，
            // 否则下排会抢在上排前面 —— 08:30 日志里小面板 15.581 就起跑、
            // 大胶囊 15.736 才飞，整条流水是从下往上的。
            awaitCondition(wait, s.waitTimeoutMs, my) { step(tag, steps, i + 1, my) }
            return
        }
        stepHandler.postDelayed({ step(tag, steps, i + 1, my) }, s.gapAfterMs)
    }
}