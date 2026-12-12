package com.example.dynamicislandxposed

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 用 root 读 `dumpsys input` 的窗口表当「跨进程窗框」传感器。
 *
 * 为什么走这条路：
 * - SystemUI 进程里 88 扇窗全扫过（dev-526），桌面那张实况卡一扇都不在里面；
 * - 无障碍能看全，但用户没开，也不打算开；
 * - 把探针装进画卡那个进程需要改 LSPosed 作用域，一直没落地。
 *
 * `dumpsys window` 在 Flyme 上被打掉了 mFrame（只剩 mAttrs），但 InputDispatcher
 * 那份表是给输入路由用的，通常还带 `frame=[l,t][r,b]` + 窗口名。它不依赖作用域，
 * 只要有 root 就能读到所有进程的窗框。
 *
 * 只读：解析出「通栏 + 贴顶 + 高 60..400」的那扇，按「底 − 基线 + 8dp」推给 App。
 */
object InputWinProbe {

    private const val TAG = "DynamicIsland"

    @Volatile
    private var lastText = "还没跑"

    @Volatile
    private var lastAt = 0L

    @Volatile
    private var running = false

    @Volatile
    private var lastBottom = 0

    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val ui = Handler(Looper.getMainLooper())
    private var loop: Runnable? = null

    fun text(): String {
        if (lastAt <= 0L) return "还没跑"
        return "$lastText（${fmt.format(Date(lastAt))}）"
    }

    /** 打开诊断时抓一次，顺便（如果真量到卡）推给 App */
    fun sampleOnce(context: Context) {
        val app = context.applicationContext ?: context
        Thread {
            val (text, bottom) = runOnce()
            lastText = text
            lastAt = System.currentTimeMillis()
            if (bottom > 0) push(app, bottom)
        }.start()
    }

    /** 有实况通知时持续跟：1.2 秒一次，rows 归零就停 */
    fun startLoop(context: Context) {
        val app = context.applicationContext ?: context
        if (loop != null) return
        val r = object : Runnable {
            override fun run() {
                if (LiveReserve.rows <= 0) {
                    loop = null
                    return
                }
                if (!running) {
                    running = true
                    Thread {
                        try {
                            val (text, bottom) = runOnce()
                            lastText = text
                            lastAt = System.currentTimeMillis()
                            lastBottom = bottom
                            if (bottom > 0) push(app, bottom)
                        } finally {
                            running = false
                        }
                    }.start()
                }
                ui.postDelayed(this, 1200L)
            }
        }
        loop = r
        ui.post(r)
    }

    fun stopLoop() {
        loop?.let { ui.removeCallbacks(it) }
        loop = null
    }

    private fun push(context: Context, bottom: Int) {
        runCatching {
            val b = Bundle().apply {
                putInt("bottom", bottom)
                putString("role", "wm")
            }
            context.contentResolver.call(CapsuleClockProvider.URI, "probe_state", null, b)
        }
    }

    /** 返回「诊断一行 + 量到的卡底（0 = 没量到）」 */
    private fun runOnce(): Pair<String, Int> {
        val raw = runCatching { RootShell.run("dumpsys input 2>/dev/null", 9000L).output }
            .getOrDefault("")
        if (raw.isBlank()) return "dumpsys input 没输出（root 不通或命令被裁）" to 0
        return parse(raw)
    }

    private fun parse(raw: String): Pair<String, Int> {
        val blocks = raw.split(Regex("(?m)^\\s*Window #"))
        if (blocks.size <= 1) return "表里没有 Window #（Flyme 可能裁了 input dump）" to 0
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val screenW = dm.widthPixels
        val need = screenW * 0.9f
        val base = runCatching {
            val id = android.content.res.Resources.getSystem()
                .getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) android.content.res.Resources.getSystem().getDimensionPixelSize(id) else 84
        }.getOrDefault(84)
        val topMax = base + (120 * dm.density).toInt()
        val botMin = base + (40 * dm.density).toInt()
        val botMax = base + (220 * dm.density).toInt()

        val sb = StringBuilder()
        var best = 0
        var n = 0
        var withFrame = 0
        for (b in blocks.drop(1)) {
            val head = b.lineSequence().firstOrNull().orEmpty()
            val name = Regex("u\\d+ ([^}]*)\\}").find(head)?.groupValues?.get(1)?.trim().orEmpty()
            val f = Regex("frame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]").find(b)
            n++
            if (f == null) continue
            withFrame++
            val l = f.groupValues[1].toInt()
            val t = f.groupValues[2].toInt()
            val r = f.groupValues[3].toInt()
            val btm = f.groupValues[4].toInt()
            val w = r - l
            val h = btm - t
            if (w >= need && h in 60..400 && t in 0..topMax && btm in botMin..botMax) {
                if (sb.length < 700) sb.append("${name.ifBlank { "?" }} ${w}x${h}@$t|")
                if (btm > best) best = btm
            }
        }
        if (withFrame == 0) {
            return "窗=$n 条，但一条 frame= 都没有（Flyme 把 input 表也裁了）" to 0
        }
        val hit = if (best > 0) "命中卡底=$best" else "没命中卡片窗"
        return "窗=$n 帧=$withFrame $hit ${sb}" to best
    }

    fun diagLine(): String = "input 窗表：${text()}"
}
