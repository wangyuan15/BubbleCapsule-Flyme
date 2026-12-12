package com.example.dynamicislandxposed

import java.io.File

/**
 * 视图树里七个进程都找不到那张卡，就别再翻视图了 —— 直接问 SurfaceFlinger：
 * 卡在屏时，图层表里一定比「没卡时」多出东西。两次快照做差，多出来的那行就是卡的载体。
 *
 * 全程 root 跑，用户不用点任何按钮（卡展开时全屏拦截会吃掉触摸）。
 */
object SfDiff {
    private const val CMD = "dumpsys SurfaceFlinger --list"

    @Volatile
    var text = "未跑"

    @Volatile
    private var running = false

    private fun list(): Set<String> = runCatching {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", CMD))
        // stderr 必须一起读走：只读 stdout 的话管道写满就会把 su 卡死，上一次就是这么挂住的
        p.errorStream?.close()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(6, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return@runCatching emptySet<String>()
        }
        out.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    /** RequestedLayerState{hash 名字#id parentId=…} 只留名字，诊断才塞得下 */
    private fun nameOf(raw: String): String {
        val i = raw.indexOf('{')
        if (i < 0) return raw.take(28)
        val body = raw.substring(i + 1)
        val sp = body.indexOf(' ')
        val tail = if (sp >= 0) body.substring(sp + 1) else body
        val hash = tail.indexOf('#')
        return (if (hash > 0) tail.substring(0, hash) else tail.take(26)).trim()
    }

    fun watch() {
        if (running) return
        running = true
        text = "抓取中…"
        Thread({
            try {
                val base = list()
                if (base.isEmpty()) {
                    text = "root 取不到图层表"
                    running = false
                    return@Thread
                }
                val notes = ArrayList<String>()
                for (i in 0 until 6) {
                    Thread.sleep(1500L)
                    val cur = list()
                    if (cur.isEmpty()) continue
                    val add = cur - base
                    val del = base - cur
                    if (add.isNotEmpty() || del.isNotEmpty()) {
                        fun short(x: Set<String>) = x.map { nameOf(it) }.distinct().take(5).joinToString(",")
                        val line = (if (add.isNotEmpty()) "+" + short(add) else "") +
                            (if (del.isNotEmpty()) " -" + short(del) else "")
                        if (notes.none { it.endsWith(line) }) notes.add("t${(i + 1) * 12 / 10}s " + line)
                        if (notes.size > 4) notes.removeAt(0)
                        text = notes.joinToString(" ‖ ")
                    }
                }
                if (text == "抓取中…") text = "12 秒内图层无变化（基线 ${base.size} 层）"
            } catch (t: Throwable) {
                text = "失败：" + (t.message ?: t.javaClass.simpleName)
            } finally {
                running = false
            }
        }, "sf-diff").start()
    }
}
