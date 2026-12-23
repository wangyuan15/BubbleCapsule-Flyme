package com.example.dynamicislandxposed

import java.util.concurrent.TimeUnit

/**
 * 通过 root（KernelSU / Magisk 的 su）执行系统级操作：
 *  - 重启作用域：让 SystemUI 进程退出，LSPosed 重新注入模块代码（persistent 服务会被自动拉起）
 *  - 重启 Zygote：setprop ctl.restart zygote，等价软重启，所有应用重启
 *
 * 注意：不同 su 实现参数不一样。KernelSU 的 su 不一定认 `-c`（会把整条命令当用户参数，
 * 直接起一个没有输入的 shell 就退出，表现就是「已授权但没有任何输出」）。
 * 所以这里默认走「起 su 把脚本喂到 stdin」，`-c` 只作为兜底。
 */
object RootShell {

    data class Result(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0
    }

    /** 只探测 su 是否存在，不触发授权弹窗（供界面显示「root：可用」）。 */
    fun suAvailable(): Boolean = runCatching {
        val p = ProcessBuilder("sh", "-c", "command -v su 2>/dev/null || which su 2>/dev/null")
            .redirectErrorStream(true)
            .start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(4, TimeUnit.SECONDS)
        text.trim().isNotEmpty()
    }.getOrDefault(false)

    @Volatile private var cachedSu: Boolean? = null

    /** 进程内缓存一次探测结果：字色/绘制热路径上不能反复起 shell 查 su。 */
    fun cachedSuAvailable(): Boolean {
        cachedSu?.let { return it }
        synchronized(this) {
            cachedSu?.let { return it }
            val v = suAvailable()
            cachedSu = v
            return v
        }
    }

    /** 自检：直接输出 uid 与 shell 环境，用来看 root 到底通没通。 */
    fun selfCheck(): Result {
        val r = run("id -u; echo \"PATH=\$PATH\"; echo \"SHELL=\$0\"", 12_000L)
        if (r.output.isNotBlank()) return r
        val fallback = runViaDashC("id -u", 12_000L)
        return if (fallback.output.isNotBlank()) fallback
        else Result(-1, "su 既没有输出也没有报错：KernelSU 授权弹窗可能被拒绝了，或命令被 shell 直接吞掉")
    }

    /** 执行一条 shell 脚本：优先把脚本喂给 su 的 stdin，失败再试 su -c。 */
    fun run(command: String, timeoutMs: Long = 15_000L): Result {
        val viaStdin = runViaStdin(command, timeoutMs)
        if (viaStdin.output.isNotBlank()) return viaStdin
        val viaDashC = runViaDashC(command, timeoutMs)
        return if (viaDashC.output.isNotBlank()) viaDashC else viaStdin
    }

    /** 起一个交互式 root shell，把脚本写进去，末尾用 __RC= 打出退出码。 */
    private fun runViaStdin(command: String, timeoutMs: Long): Result = runCatching {
        val process = ProcessBuilder("su").redirectErrorStream(true).start()
        val script = command + "\necho \"__RC=\$?\"\nexit\n"
        runCatching {
            process.outputStream.write(script.toByteArray())
            process.outputStream.flush()
            process.outputStream.close()
        }
        collect(process, timeoutMs)
    }.getOrElse { Result(-1, it.message ?: "su 启动失败") }

    /** 兼容 Magisk 风格：su -c "脚本" */
    private fun runViaDashC(command: String, timeoutMs: Long): Result = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        collect(process, timeoutMs)
    }.getOrElse { Result(-1, it.message ?: "su -c 启动失败") }

    private fun collect(process: Process, timeoutMs: Long): Result {
        val buffer = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { buffer.appendLine(it) }
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) runCatching { process.destroy() }
        reader.join(2000)
        val exit = runCatching { if (finished) process.exitValue() else -1 }.getOrDefault(-1)
        val raw = buffer.toString()
        val rc = raw.lineSequence()
            .firstOrNull { it.startsWith("__RC=") }
            ?.removePrefix("__RC=")?.trim()?.toIntOrNull()
        val clean = raw.lineSequence().filterNot { it.startsWith("__RC=") }.joinToString("\n").trim()
        return Result(rc ?: exit, clean)
    }

    /**
     * 重启 SystemUI：只重启作用域内的系统界面进程，最轻。
     * 先正常找 pid 杀掉；找不到就退回 `am crash`（ActivityManager 会让 persistent 进程重启）。
     */
    fun restartSystemUi(): Result {
        // 之前用 `pgrep -fi systemui` 收进程：这条脚本自己是 `su -c "...systemui..."` 时，
        // pgrep -f 会把脚本自己也算进去，kill -9 一下把自己杀了 —— 表现就是「点了没反应、
        // 也没有任何输出」，SystemUI 其实没重启，注入的自然还是旧代码。
        // 现在只按进程名精确取 pid，主进程 pid 变了才算重启成功。
        val script = buildString {
            append("oldmain=\$(pidof com.android.systemui 2>/dev/null | awk '{print \$1}'); echo OLD=\$oldmain; ")
            append("all=\"\"; ")
            append("for pn in com.android.systemui com.flyme.systemui com.flyme.systemuiex; do ")
            append("  for p in \$(pidof \$pn 2>/dev/null); do all=\"\$all \$p\"; done; ")
            append("done; ")
            append("if [ -z \"\$all\" ]; then ")
            append("  am crash com.android.systemui >/dev/null 2>&1 && echo CRASHED || echo NO_PID; ")
            append("else ")
            append("  kill -9 \$all 2>/dev/null && echo KILLED:\$all || echo KILL_FAILED; ")
            append("fi; ")
            append("i=0; while [ \$i -lt 24 ]; do sleep 0.5; ")
            append("  newmain=\$(pidof com.android.systemui 2>/dev/null | awk '{print \$1}'); ")
            append("  if [ -n \"\$newmain\" ] && [ \"\$newmain\" != \"\$oldmain\" ]; then echo NEW=\$newmain; break; fi; ")
            append("  i=\$((i+1)); done")
        }
        return run(script, 22_000L)
    }

    /** 重启 Zygote：等于一次软重启。执行时本进程也会被杀，调用方需先提示。 */
    fun restartZygote(): Result {
        val script = "setprop ctl.restart zygote; " +
            "if [ \$? -ne 0 ]; then killall zygote; fi; " +
            "echo ZYGOTE_RESTART_REQUESTED"
        return run(script, 8_000L)
    }

    /** 把 su 的输出压成一句话，供 Toast 用。 */
    fun summarize(result: Result): String {
        val out = result.output.replace("\n", " ").trim()
        return when {
            out.isEmpty() && result.ok -> "已执行"
            out.isEmpty() -> "没有任何输出（su 起不来或授权被拒）"
            else -> out.take(120)
        }
    }
}
