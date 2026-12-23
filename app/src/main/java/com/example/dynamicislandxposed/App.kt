package com.example.dynamicislandxposed

import android.app.Application
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 应用入口（dev-812）。
 *
 * 两个作用：
 * 1. 把崩溃记录提到最早的时机 —— 以前 CrashLog 在 Activity 里装，
 *    如果崩溃发生在 ContentProvider 创建阶段（比 Activity 早），一行都记不下来。
 * 2. 崩溃栈额外落一份到 filesDir，因为 Shizuku 的 provider 现在跑在 `:shizuku`
 *    独立进程里，SharedPreferences 跨进程不可靠，用文件才能把那一侧的栈带回来。
 */
class App : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        runCatching { CrashLog.install(this) }
        installCrashFile()
    }

    override fun onCreate() {
        super.onCreate()
        startAt = android.os.SystemClock.elapsedRealtime()
        // dev-846：进程刚起来先把上个进程留在 prefs 里的最后几条快照出来，
        // 否则新进程的事件一刷就把旧进程被杀前的尾巴冲掉了（越早越好，抢在别人记事件前）
        runCatching { IslandTapDiag.capturePrevProcess(this) }
        // dev-852：上个进程被 kill 后系统几秒内把本进程拉起来 —— 这一下立刻用 Shizuku
        // 抓一次系统日志存起来（`Failed to schedule …` 那行在 system 缓冲里留不了几分钟）
        runCatching { AutoSysLog.onProcessStart(this) }
        // dev-833：抓帧已经停用，这几块大缓冲不该再跟着进程常驻
        runCatching { GlassSnapshot.releaseBuffers() }
        runCatching { ShizukuFrames.dropBuf() }
        // dev-836：进程一起来就把前台服务拉起来，别再等 Activity 或 START_STICKY。
        //
        // 诊断里量到过 11 秒的空窗：进程 20:11:13 就活着了（通知监听先连上），
        // 前台服务直到 20:11:24 才声明成功。这 11 秒里进程对系统来说就是个普通
        // 后台进程，正是最容易被判进 cached 队列然后冻住的时候。
        // 后台场景下这次调用会被系统拒绝并抛异常，runCatching 吞掉即可，不影响别的。
        runCatching {
            val i = android.content.Intent(this, IslandOverlayService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(i)
            else startService(i)
        }
        runCatching { startWatchdog() }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        lastTrim = level
        lastTrimAt = android.os.SystemClock.elapsedRealtime()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        lowMemCount++
    }

    /**
     * dev-818：进程被 SIGKILL 时没有任何 Java 栈，只能靠存活/内存数据反推。
     *
     * 主线程 watchdog 每 500ms 打一次心跳，另起线程看间隔：
     * 间隔超过 2.5s 说明主线程被卡住 —— 这种会被系统按 ANR 杀掉，
     * 而堆占用过高则走 OOM killer。两者在诊断里是分开的两个字段。
     */
    private fun startWatchdog() {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                // dev-838：心跳改用 uptimeMillis。
                //
                // 之前用 elapsedRealtime，而它包含深度睡眠的时间 —— 手机关屏进入
                // 深睡时主线程的 postDelayed 停摆、watchdog 线程也停摆，
                // 醒来一算 gap = 整个睡眠时长，整夜下来「卡顿」被记了 466 次，
                // 最长 15 秒。那些根本不是卡，是睡觉。uptime 不含深睡，两边同步停，
                // 醒来 gap 归零。
                lastBeat = android.os.SystemClock.uptimeMillis()
                main.postDelayed(this, 500)
            }
        }
        main.post(tick)
        Thread {
            while (true) {
                android.os.SystemClock.sleep(1000)
                val gap = android.os.SystemClock.uptimeMillis() - lastBeat
                if (gap > 2500) {
                    // 同一段卡顿里 watchdog 每秒都会查一次，别每秒都算一次；
                    // 只有主线程恢复后再卡（心跳变了）才算新的一次
                    if (lastBeat != lastReportedBeat) {
                        blockCount++
                        lastReportedBeat = lastBeat
                    }
                    lastBlockMs = gap
                    lastBlockAt = android.os.SystemClock.elapsedRealtime()
                    if (gap > mainBlockMs) mainBlockMs = gap
                }
            }
        }.apply {
            isDaemon = true
            name = "main-watchdog"
        }.start()
    }

    private fun installCrashFile() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, err ->
            runCatching {
                val sw = StringWriter()
                err.printStackTrace(PrintWriter(sw))
                val proc = currentProcessName()
                val text = buildString {
                    appendLine("时间=" + SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()))
                    appendLine("进程=$proc")
                    appendLine("线程=${thread.name}")
                    append(
                        sw.toString().lineSequence()
                            .filter { it.isNotBlank() }
                            .take(24)
                            .joinToString("\n")
                    )
                }
                File(filesDir, fileNameFor(proc)).writeText(text)
            }
            prev?.uncaughtException(thread, err)
        }
    }

    private fun fileNameFor(proc: String): String =
        "crash_" + proc.replace(':', '_').replace('/', '_') + ".txt"

    private fun currentProcessName(): String {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            runCatching { return Application.getProcessName() }
        }
        return runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE)
            val m = am.javaClass.getMethod("getProcessName")
            m.invoke(am) as? String
        }.getOrNull() ?: "unknown"
    }

    companion object {
        @Volatile
        var startAt = 0L
            private set

        @Volatile
        var lastBeat = 0L

        @Volatile
        var lastTrim = -999

        @Volatile
        var lastTrimAt = 0L

        @Volatile
        var lowMemCount = 0

        @Volatile
        var mainBlockMs = 0L
        @Volatile var lastBlockMs = 0L
        @Volatile var lastBlockAt = 0L
        @Volatile var blockCount = 0
        @Volatile var lastReportedBeat = 0L

        /**
         * dev-833：系统自己记的「上一次这个进程是怎么没的」。
         *
         * 以前进程一没，只能靠存活时长和内存数反推 —— 而 SIGKILL 不留任何 Java 栈，
         * 崩存文件里永远是那条旧记录，等于盲猜。ApplicationExitInfo 是系统层记账：
         * 低内存、被信号杀、ANR、用户划掉、覆盖安装，各自有明确的原因码。
         */
        fun exitReasonText(ctx: Context): String {
            if (android.os.Build.VERSION.SDK_INT < 30) return "上次退出：系统低于 Android 11，读不到"
            return runCatching {
                val am = ctx.getSystemService(android.app.ActivityManager::class.java)
                    ?: return "上次退出：拿不到 ActivityManager"
                val list = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 4)
                if (list.isEmpty()) return "上次退出：无记录（装包后首次运行会被清空）"
                val e = list.first()
                val why = when (e.reason) {
                    android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "自己退出"
                    android.app.ApplicationExitInfo.REASON_SIGNALED -> "被信号杀"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "低内存强杀"
                    android.app.ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native 崩溃"
                    android.app.ApplicationExitInfo.REASON_ANR -> "ANR 超时"
                    android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
                    android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源超限"
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "用户划掉"
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "用户强行停止"
                    android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程死亡"
                    // dev-845：之前把 13 写成「被系统冻结（freezer）」是错的 ——
                    // android-34 的 android.jar 里 REASON_OTHER=13、REASON_FREEZER=14（javap 核对过）。
                    // 历次诊断里那句「被系统冻结（freezer）」其实都是 REASON_OTHER（未分类），
                    // 描述写的是 [UNDELIVERED BROADCAST] Can't deliver broadcast（广播没送达）。
                    android.app.ApplicationExitInfo.REASON_OTHER -> "其它原因（REASON_OTHER）"
                    android.app.ApplicationExitInfo.REASON_FREEZER -> "被系统冻结（REASON_FREEZER）"
                    android.app.ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "包状态变更"
                    android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "覆盖安装"
                    else -> "其它(${e.reason})"
                }
                val ago = ((System.currentTimeMillis() - e.timestamp) / 1000).coerceAtLeast(0)
                val st = if (e.status != 0) " status=${e.status}" else ""
                "上次退出：$why$st ｜ ${ago}s前 ｜ pss=${e.pss / 1024}MB rss=${e.rss / 1024}MB" +
                    " ｜ 描述=${e.description ?: "无"}" +
                    " ｜ 近${list.size}次原因=${list.joinToString(",") { it.reason.toString() }}"
            }.getOrElse { "上次退出：读失败(${it.message})" }
        }

        /** 进程存活秒数（-1=还没记到起点）。BOOT 日志用：区分「新拉起的进程」和「同一进程被叫醒」 */
        fun aliveSeconds(): Long {
            if (startAt <= 0L) return -1L
            return (android.os.SystemClock.elapsedRealtime() - startAt) / 1000
        }

        /** 诊断：进程存活 / 内存 / 回收事件，用来区分 ANR 和 OOM 强杀 */
        fun healthText(): String {
            val now = android.os.SystemClock.elapsedRealtime()
            val aliveS = if (startAt <= 0) -1 else (now - startAt) / 1000
            val rt = Runtime.getRuntime()
            val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
            val maxMb = rt.maxMemory() / (1024 * 1024)
            val trimAgo = if (lastTrimAt <= 0) -1 else (now - lastTrimAt) / 1000
            return "进程存活=${aliveS}s ｜ 堆=${usedMb}/${maxMb}MB ｜ " +
                "最近trim=${if (lastTrim == -999) "无" else "$lastTrim@${trimAgo}s前"} ｜ " +
                "lowMem=${lowMemCount} ｜ 主线程卡=${mainBlockMs}ms" +
                (if (blockCount > 0)
                    "（最近${lastBlockMs}ms@${((now - lastBlockAt) / 1000).coerceAtLeast(0)}s前 共${blockCount}次）"
                else "")
        }

        /** 读回最近一次崩溃（所有进程里最新的那份），诊断页用 */
        fun lastCrash(ctx: Context): String? {
            return runCatching {
                val dir = ctx.filesDir ?: return null
                dir.listFiles { f -> f.name.startsWith("crash_") && f.name.endsWith(".txt") }
                    ?.maxByOrNull { it.lastModified() }
                    ?.takeIf { it.length() > 0 }
                    ?.readText()
            }.getOrNull()
        }
    }
}