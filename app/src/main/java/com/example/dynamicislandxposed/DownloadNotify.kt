package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.util.Log

/**
 * 下载任务的识别与文案（口径照 flymebobo 2.0 的双条件 + 四路进度）。
 *
 * 判定要求「两件事同时成立」：① 通知里真有进度（百分比或字节），② 有下载信号
 * （文案含"下载"／渠道名含 download／包名是商店/浏览器/下载器），并排除上传/备份/同步。
 * 只看进度会被带残留 extras 的聊天消息误判，只看关键词会把"备份完成"抓进来。
 */
internal object DownloadNotify {

    private const val TAG = "IslandDownload"

    private val DOWNLOADER_PKGS = setOf(
        "com.meizu.mstore", "com.xiaomi.market", "com.huawei.appmarket",
        "com.oppo.market", "com.vivo.appstore", "com.bbk.appstore",
        "com.tencent.android.qqdownloader", "com.android.vending",
        "com.android.browser", "com.UCMobile", "com.tencent.mtt",
        "com.baidu.searchbox", "org.mozilla.firefox", "com.microsoft.emmx",
        "com.quark.browser", "com.qihoo.browser", "com.opera.browser",
        "com.android.providers.downloads", "com.dv.adm"
    )

    private val EXCLUDE_WORDS = listOf("上传", "备份", "同步")
    private val COMPLETE_WORDS = listOf(
        "下载完成", "安装完成", "已完成", "下载完毕", "已下载", "下载成功", "download complete"
    )
    private val PERCENT = Regex("(\\d+(?:\\.\\d+)?)\\s*%")
    private val BYTES_PAIR = Regex(
        "(\\d+(?:\\.\\d+)?)\\s*(?:MB|KB|GB|B)?\\s*/\\s*(\\d+(?:\\.\\d+)?)\\s*(?:MB|KB|GB|B)",
        RegexOption.IGNORE_CASE
    )
    private val SPEED = Regex("(\\d+(?:\\.\\d+)?)\\s*(MB|KB|GB|B)/s", RegexOption.IGNORE_CASE)
    private val ETA = Regex("(?:还剩|剩余|还有)\\s*(\\d+)\\s*秒")

    fun isDownloader(pkg: String): Boolean = pkg in DOWNLOADER_PKGS

    /** 暂停态：商店暂停/继续时文案会变，不能一律按「正在下载」显示 */
    fun isPaused(n: Notification): Boolean {
        val body = "${title(n)} ${text(n)}"
        return body.contains("已暂停") || body.contains("暂停中") || body.contains("等待中")
    }

    fun title(n: Notification): String =
        n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()

    fun text(n: Notification): String {
        val ex = n.extras ?: return ""
        val candidates = listOf(
            ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            ex.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            ex.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
            ex.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()
        ).mapNotNull { it?.trim() }.filter { it.isNotEmpty() }
        return candidates.maxByOrNull { it.length }.orEmpty()
    }

    /** 进度：extras → RemoteViews（很多商店只画在进度条里） → 文本百分比，取最大；只认 0..100 */
    fun pctOf(n: Notification): Int {
        var best = -1
        val ex = n.extras
        if (ex != null) {
            val max = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val prog = ex.getInt(Notification.EXTRA_PROGRESS, 0)
            if (max > 0 && prog >= 0) best = (prog * 100) / max
        }
        remoteViewsPct(n)?.let { if (it > best) best = it }
        val t = title(n)
        val x = text(n)
        val textPct = PERCENT.find(x)?.groupValues?.get(1)?.toFloatOrNull()
            ?: PERCENT.find(t)?.groupValues?.get(1)?.toFloatOrNull()
        if (textPct != null && textPct >= 0f) {
            val v = Math.round(textPct)
            if (v > best) best = v
        }
        if (best < 0) return -1
        return best.coerceIn(0, 100)
    }

    /** RemoteViews 里找 setMax / setProgress 这一对（反射 mActions） */
    private fun remoteViewsPct(n: Notification): Int? {
        return try {
            val rv = n.contentView ?: n.bigContentView ?: return null
            val f = android.widget.RemoteViews::class.java.getDeclaredField("mActions")
            f.isAccessible = true
            val actions = f.get(rv) as? ArrayList<*> ?: return null
            var max = -1
            var prog = -1
            for (a in actions) {
                if (a == null) continue
                val c = a.javaClass
                if (c.simpleName != "ReflectionAction") continue
                val mf = c.getDeclaredField("methodName").apply { isAccessible = true }
                val vf = c.getDeclaredField("value").apply { isAccessible = true }
                val method = mf.get(a) as? String
                val value = vf.get(a) as? Number
                when (method) {
                    "setMax" -> max = value?.toInt() ?: max
                    "setProgress" -> prog = value?.toInt() ?: prog
                    "setProgressBar" -> {
                        // ProgressBar.setProgress(int) / (int,int) / (int,int,boolean)：取第一个整型
                        value?.toInt()?.let { v -> if (v > prog) prog = v }
                    }
                }
            }
            if (max > 0 && prog >= 0) (prog * 100) / max else null
        } catch (t: Throwable) {
            null
        }
    }

    /** 字节 / 总量（MB 为单位的文本 → 还原成字节；拿不到返回 null） */
    fun bytesOf(n: Notification): LongArray? {
        val x = text(n)
        val m = BYTES_PAIR.find(x) ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val b = m.groupValues[2].toDoubleOrNull() ?: return null
        if (b <= 0) return null
        val unitGuess = if (x.contains("GB", true)) 1024.0 * 1024 * 1024 else 1024.0 * 1024
        return longArrayOf((a * unitGuess).toLong(), (b * unitGuess).toLong())
    }

    fun speedOf(n: Notification): Long {
        val m = SPEED.find(text(n)) ?: return -1
        val v = m.groupValues[1].toDoubleOrNull() ?: return -1
        val unit = when (m.groupValues[2].uppercase()) {
            "GB" -> 1024.0 * 1024 * 1024
            "MB" -> 1024.0 * 1024
            "KB" -> 1024.0
            else -> 1.0
        }
        return (v * unit).toLong()
    }

    fun etaSec(n: Notification): Long {
        val m = ETA.find(text(n)) ?: return -1
        return m.groupValues[1].toLongOrNull() ?: -1
    }

    fun isComplete(n: Notification): Boolean {
        val body = "${title(n)} ${text(n)}".lowercase()
        return COMPLETE_WORDS.any { body.contains(it.lowercase()) }
    }

    /** 双条件的「信号」一半；进度由调用方另外确认 */
    fun hasSignal(pkg: String, channelId: String?, n: Notification): Boolean {
        val body = "${title(n)} ${text(n)}"
        if (EXCLUDE_WORDS.any { body.contains(it) }) return false
        if (body.contains("下载")) return true
        if (channelId != null && channelId.lowercase().contains("download")) return true
        if (isInstallSignal(pkg, n)) return true
        return pkg in DOWNLOADER_PKGS
    }

    /**
     * 应用商店的「正在安装」：圆环进度常常只画在自定义视图里，四条取数路径都读不到百分比。
     * 这种也属于下载链路（先下载再安装），不能因为没有 pct 就整条丢给通知栏。
     * 只对商店类包名放行，避免别的 App 一句「安装」被当成下载。
     */
    fun isInstallSignal(pkg: String, n: Notification): Boolean {
        if (pkg !in DOWNLOADER_PKGS) return false
        val body = "${title(n)} ${text(n)}"
        return body.contains("安装") && !EXCLUDE_WORDS.any { body.contains(it) }
    }

    /**
     * 两行文案：第一行=文件名（剥掉"正在下载/下载/正在安装/安装"前缀和尾巴的百分比），
     * 第二行="正在下载 45% · 12.5MB/48MB · 2.3MB/s · 还剩43秒"，有才拼。
     */
    fun normalize(
        rawTitle: String,
        rawText: String,
        pct: Int,
        bytes: Long,
        total: Long,
        speed: Long,
        etaSec: Long,
        paused: Boolean = false
    ): Pair<String, String> {
        val t = rawTitle.trim()
        val x = rawText.trim()
        val install = t.contains("安装")
        val status = when {
            paused -> "已暂停"
            install -> "正在安装"
            else -> "正在下载"
        }
        var content: String? = null
        for (pre in listOf("正在下载", "下载", "正在安装", "安装")) {
            if (t.startsWith(pre)) {
                val rest = t.substring(pre.length).trim()
                if (rest.isNotEmpty()) content = rest
                break
            }
        }
        if (content == null) {
            content = when {
                x.isNotEmpty() && !x.contains("下载") && !x.contains("准备") && !x.contains("安装") -> x
                t.isNotEmpty() && t != "正在下载" && t != "下载" && t != "正在安装" && t != "安装" -> t
                else -> x
            }
        }
        var line1 = (content ?: status).replace(Regex("\\s+\\d+%$"), "").trim()
        if (line1.isEmpty()) line1 = status
        val line2 = buildString {
            append(status)
            if (pct >= 0) append(" ").append(pct).append('%')
            if (bytes >= 0 && total > 0) {
                append(" · ").append(formatBytes(bytes)).append('/').append(formatBytes(total))
            }
            if (speed >= 0) append(" · ").append(formatSpeed(speed))
            if (etaSec >= 0) append(" · 还剩").append(etaSec).append("秒")
        }
        return line1 to line2
    }

    fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2fGB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format("%.1fMB", bytes / (1024.0 * 1024))
        bytes >= 1024L -> String.format("%.0fKB", bytes / 1024.0)
        else -> "${bytes}B"
    }

    fun formatSpeed(bytesPerSec: Long): String = when {
        bytesPerSec >= 1024L * 1024 -> String.format("%.1fMB/s", bytesPerSec / (1024.0 * 1024))
        bytesPerSec >= 1024L -> String.format("%.0fKB/s", bytesPerSec / 1024.0)
        else -> "${bytesPerSec}B/s"
    }

    fun log(msg: String) = Log.d(TAG, msg)
}
