package com.example.dynamicislandxposed

import android.app.Notification
import android.util.Log

/**
 * 导航类通知的识别与文案（百度地图 / 高德 / 腾讯地图）。
 *
 * 导航卡片是各 App 自定义的 RemoteViews，剩余距离、剩余时间、预计到达时间
 * 经常只写在它自己的布局里，extras 里只有一个「正在导航」。所以这里和下载一样
 * 做两路取材：extras 的标题/正文/大字，加上反射 RemoteViews 里的 setText 文本，
 * 再从拼起来的整段文本里正则捞 距离 / 剩余时间 / 到达时间 / 百分比。
 *
 * 拿不到的部分不硬编：只显示能读到的，读不到就退回原文案。
 */
internal object NavNotify {

    private const val TAG = "IslandNav"

    /** 导航 App 白名单：只有这些包名才可能进「导航行」 */
    // 只留高德：导航信息改走 Flyme 实况通知，百度按口径先不做，
    // 腾讯/Google 没有结构化出口、也不再自绘，先不纳入。
    private val NAV_PKGS = setOf(
        "com.autonavi.minimap"         // 高德地图
    )

    private val NAV_WORD = Regex(
        "导航|开始导航|正在导航|继续导航|到达|前往|去往|目的地|剩余|距目的地"
    )
    private val END_WORD = Regex("导航结束|已到达|到达终点|已结束|已退出导航|退出导航")
    private val ETA_WORD = Regex("预计\\s*(\\d{1,2})[:：](\\d{2})\\s*到达")
    private val ETA_MIN = Regex("预计\\s*(\\d{1,3})\\s*分钟后?到达")
    private val DIST = Regex("(\\d+(?:\\.\\d+)?)\\s*(km|公里|千米|m|米)", RegexOption.IGNORE_CASE)
    private val LEFT_MIN = Regex("(\\d{1,3})\\s*分钟")
    private val PERCENT = Regex("(\\d{1,3})\\s*%")
    /** 时间被拆成两个 RemoteViews 文本时（"预计 到达" + "21:35"）的兜底 */
    private val BARE_TIME = Regex("(\\d{1,2})[:：](\\d{2})")

    fun isNavPkg(pkg: String): Boolean = pkg in NAV_PKGS

    /** 是不是「正在导航」的那条通知：白名单包名 + 有导航字样 + 不是结束态 */
    fun matches(n: Notification, pkg: String): Boolean {
        if (pkg !in NAV_PKGS) return false
        val body = body(n)
        if (END_WORD.containsMatchIn(body)) return false
        return NAV_WORD.containsMatchIn(body)
    }

    /** 整段可读文本：extras 四个位置 + RemoteViews 里 setText 的值 */
    fun body(n: Notification): String {
        val parts = ArrayList<String>(6)
        val ex = n.extras
        if (ex != null) {
            listOf(
                Notification.EXTRA_TITLE,
                Notification.EXTRA_TEXT,
                Notification.EXTRA_BIG_TEXT,
                Notification.EXTRA_SUB_TEXT,
                Notification.EXTRA_INFO_TEXT
            ).forEach { key ->
                ex.getCharSequence(key)?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
            }
        }
        parts.addAll(remoteTexts(n))
        return parts.joinToString(" ")
    }

    /** 反射 RemoteViews 的 mActions，收集所有 setText 的文本（导航 App 常把数字画在这儿） */
    fun remoteTexts(n: Notification): List<String> {
        val out = ArrayList<String>(8)
        runCatching {
            val rv = n.contentView ?: n.bigContentView ?: return@runCatching
            val f = android.widget.RemoteViews::class.java.getDeclaredField("mActions")
            f.isAccessible = true
            val actions = f.get(rv) as? ArrayList<*> ?: return@runCatching
            for (a in actions) {
                if (a == null) continue
                val c = a.javaClass
                if (c.simpleName != "ReflectionAction") continue
                val mf = c.getDeclaredField("methodName").apply { isAccessible = true }
                if ((mf.get(a) as? String) != "setText") continue
                val vf = c.getDeclaredField("value").apply { isAccessible = true }
                val v = vf.get(a)
                val text = when (v) {
                    is CharSequence -> v.toString()
                    is Number -> v.toString()
                    else -> null
                }
                text?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
        }
        return out
    }

    /** 百分比：有就画进度条（百度导航一般只有距离，没有百分比，那就没有条） */
    fun pctOf(n: Notification): Int {
        val ex = n.extras
        if (ex != null) {
            val max = ex.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
            val prog = ex.getInt(Notification.EXTRA_PROGRESS, 0)
            if (max > 0 && prog >= 0) return ((prog * 100) / max).coerceIn(0, 100)
        }
        val m = PERCENT.find(body(n)) ?: return -1
        return m.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: -1
    }

    /** 结束态（导航结束/已到达）：见到就收行 */
    fun isEnded(n: Notification): Boolean = END_WORD.containsMatchIn(body(n))

    /**
     * 两行文案：
     *  - 第一行：能读到到达时间就用「预计 21:35 到达」，读不到退回原文标题；
     *  - 第二行：距离 / 剩余时间 / 剩余百分比，拼成「距目的地 5.7km · 9分钟」。
     */
    fun lines(n: Notification): Pair<String, String> {
        val raw = body(n)
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
            .orEmpty()
        val text = (n.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: n.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()).orEmpty().trim()

        var etaLine: String? = null
        ETA_WORD.find(raw)?.let { m ->
            etaLine = "预计 ${m.groupValues[1].padStart(2, '0')}:${m.groupValues[2]} 到达"
        }
        if (etaLine == null) {
            ETA_MIN.find(raw)?.let { m ->
                etaLine = "预计 ${m.groupValues[1]} 分钟后到达"
            }
        }
        if (etaLine == null && raw.contains("到达")) {
            // 时间单独一条文本、和「到达」不连在一起的情况
            BARE_TIME.find(raw)?.let { m ->
                etaLine = "预计 ${m.groupValues[1].padStart(2, '0')}:${m.groupValues[2]} 到达"
            }
        }

        val dist = DIST.find(raw)?.let { m ->
            val v = m.groupValues[1]
            val unit = m.groupValues[2].lowercase()
            when {
                unit == "km" || unit == "公里" || unit == "千米" -> "$v km"
                else -> "$v m"
            }
        }
        val leftMin = LEFT_MIN.find(raw)?.groupValues?.get(1)
        val details = buildList {
            dist?.let { add("距目的地 $it") }
            // 「预计 N 分钟后到达」已经把分钟用掉了，就不再重复
            if (leftMin != null && etaLine?.contains("分钟后到达") != true) add("$leftMin 分钟")
        }.joinToString(" · ")

        val line1 = etaLine ?: title.ifBlank { text }.ifBlank { "正在导航" }
        val line2 = details.ifBlank {
            // 什么都没捞到：把原文案压成一行，别显示空白
            text.ifBlank { title }.ifBlank { "正在导航" }
        }
        return line1 to line2
    }

    /** 诊断：把这条通知到底给了什么打出来，方便对真机调正则 */
    fun dump(n: Notification): String {
        val ex = n.extras
        val t = ex?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val x = ex?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        val b = ex?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val s = ex?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()
        val i = ex?.getCharSequence(Notification.EXTRA_INFO_TEXT)?.toString()
        val acts = n.actions.orEmpty().mapNotNull { it?.title?.toString() }
        val remote = remoteTexts(n).joinToString(" / ")
        val dump = "T=「$t」 X=「$x」 BIG=「$b」 SUB=「$s」 INFO=「$i」 " +
            "cat=${n.category} ch=${n.channelId} prog=${pctOf(n)} " +
            "动作=$acts RV=[$remote]"
        Log.d(TAG, "nav dump: $dump")
        return dump
    }
}
