package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * dev-852：进程一起来就自动借 Shizuku 抓一次系统日志。
 *
 * 为什么：`am_kill` 写在 events 缓冲里能留十几分钟（所以 10:41 还能看到 10:31 的五次
 * Can't deliver broadcast），但真正说明「哪个 intent / 哪个 receiver / 什么异常」的那行
 * `Failed to schedule …` 走的是 Slog → system 缓冲，小得多，等用户手动点按钮时早被冲掉了。
 * 被 kill 后系统几秒内会把进程拉起来 —— 起来的这一下立刻抓，正好赶在它滚掉之前。
 */
object AutoSysLog {

    /** SharedPreferences 里存最近一次自动抓到的结果（含一行「抓于 HH:mm:ss」抬头） */
    const val KEY_RESULT = "auto_syslog_result"

    /** 和「抓系统日志（Shizuku）」按钮共用的一条命令（dev-851 的窄过滤） */
    const val CMD = "logcat -d -v time -b main -b system -b crash -b events | " +
        "grep -iE 'Failed to schedule|Failed to deliver|deliver broadcast|CannotDeliver|" +
        "BroadcastQueue|am_kill|am_proc_died|am_crash|am_anr|has died|" +
        "Killing [0-9]+:|ANR in|Timeout of broadcast' | " +
        "grep -viE 'IntentFirewall|ProfileInstaller' | " +
        "tail -n 300"

    /**
     * dev-898：SystemUI 等系统进程崩溃的堆栈在 crash 缓冲里，上面那条窄过滤只会留下
     * am_crash 之类的一行摘要，FATAL EXCEPTION 和堆栈行全被 grep 掉了。这里单独带一份。
     */
    const val CRASH_CMD = "logcat -d -v time -b crash | tail -n 150"

    /** 把 crash 缓冲并到结果后面，诊断/时间链路里直接能看到 SystemUI 崩溃栈 */
    private fun withCrash(base: String, crash: String?): String {
        val c = crash?.trim().orEmpty()
        if (c.isEmpty()) return base
        return base + "\n\n── crash 缓冲（最后 150 行）──\n" + c
    }

    /**
     * 抓一次系统日志：Shizuku 在跑就走 Shizuku，否则退回 root（su）。
     * 返回 null = 两路都不可用或没抓到；返回空串 = 抓到了但没匹配行。
     */
    fun grabNow(ctx: Context, waitShizuku: Boolean = true): String? {
        val app = ctx.applicationContext ?: ctx
        var source = "Shizuku"
        var out: String? = null
        runCatching {
            if (waitShizuku) {
                var w = 0
                while (!ShizukuFrames.alive && w < 20) { Thread.sleep(100); w++ }
            }
            if (ShizukuFrames.alive) {
                ShizukuFrames.refreshPermission()
                if (ShizukuFrames.granted) {
                    ShizukuFrames.bindService(app)
                    var w = 0
                    while (!ShizukuFrames.connected && w < 60) { Thread.sleep(100); w++ }
                    if (ShizukuFrames.connected) out = ShizukuFrames.exec(CMD, 20000)
                }
            }
        }
        if (out.isNullOrBlank()) {
            val r = runCatching { RootShell.run(CMD, 18000) }.getOrNull()
            if (r != null && r.output.isNotBlank()) {
                out = r.output
                source = "root"
            }
        }
        val main = out?.takeIf { it.isNotBlank() } ?: return null
        val crash = runCatching {
            if (source == "root") RootShell.run(CRASH_CMD, 10000).output
            else ShizukuFrames.exec(CRASH_CMD, 10000).orEmpty()
        }.getOrNull()
        return withCrash(main, crash)
    }

    @Volatile
    private var started = false

    /**
     * 在 App.onCreate（主线程）里调。
     * 没授权 / Shizuku 没跑时退回 root；两路都没有就静默跳过，不影响别的。
     */
    fun onProcessStart(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        val bornAt = SystemClock.elapsedRealtime()
        // 主线程里先 init（Shizuku 的 listener 注册），后面的事都丢给后台线程
        runCatching { ShizukuFrames.init(app) }
        Thread({
            runCatching {
                val out = grabNow(app, waitShizuku = true) ?: return@Thread
                val stamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val secs = (SystemClock.elapsedRealtime() - bornAt) / 1000f
                val head = "抓于 $stamp（进程启动后 ${"%.1f".format(secs)} 秒）"
                app.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(KEY_RESULT, "$head\n$out")
                    .apply()
            }
        }, "auto-syslog").start()
    }

    fun read(ctx: Context): String? =
        ctx.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_RESULT, null)?.takeIf { it.isNotBlank() }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_RESULT).apply()
    }
}