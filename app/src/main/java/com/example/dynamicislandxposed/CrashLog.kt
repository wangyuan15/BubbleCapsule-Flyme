package com.example.dynamicislandxposed

import android.content.Context

/**
 * 崩溃 / 被杀 的落盘记录。
 *
 * 之前的诊断只能看出「进程是新的」（`RESTORE 收纳队列 进程启动恢复 N 条`），
 * 但分不清是装包重启、被 LMK 清掉，还是自己崩了 —— 三者都会留下那一条。
 * 这里装一个未捕获异常兜底，把栈写到 prefs 里（用 commit，不等异步落盘），
 * 下次诊断直接显示「上次崩溃：类.方法(文件:行)」。
 *
 * 没有崩溃记录、但进程又重启过，就只剩「装包 / 被系统清理」两种可能。
 */
internal object CrashLog {

    private const val KEY_LAST = "last_crash"
    private const val KEY_AT = "last_crash_at"

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext ?: context
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, err ->
            runCatching {
                val sw = java.io.StringWriter()
                err.printStackTrace(java.io.PrintWriter(sw))
                // 只留前 12 行 + 首条异常：prefs 放整段栈没意义，关键是「崩在哪」
                val lines = sw.toString().lineSequence()
                    .filter { it.isNotBlank() }
                    .take(12)
                    .joinToString("\n")
                app.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST, "线程=${thread.name}\n$lines")
                    .putLong(KEY_AT, System.currentTimeMillis())
                    .commit()   // 进程马上就没了，apply 来不及写
            }
            prev?.uncaughtException(thread, err)
        }
    }

    /** 诊断用：没有崩溃返回 null */
    fun describe(context: Context): String? {
        val prefs = context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val body = prefs.getString(KEY_LAST, null) ?: return null
        val at = prefs.getLong(KEY_AT, 0L)
        if (at <= 0L) return null
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(at))
        val head = body.lineSequence().take(4).joinToString(" | ")
        return "上次崩溃 @$stamp：$head"
    }

    fun clear(context: Context) {
        context.getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_LAST).remove(KEY_AT).commit()
    }
}