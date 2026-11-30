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
    private val END_WORD = Regex("导航结束|已到达|到达终点|已结束|已退出导航|退出导航|已到站|已下车|行程结束")

    /**
     * 公交 / 地铁导航：高德在这个模式不推 Link 结构化数据，只在通知里写一句话
     * （「请准备在两站后下车」），关键词和驾车完全是两套，必须单独认。
     */
    private val METRO_STOPS = Regex("""([0-9]{1,2}|[一二两三四五六七八九十]{1,2})\s*站(?:后|之后)?\s*下车""")
    private val METRO_NEXT = Regex("""下一站[：:\s]*([^\s，。,.]+)""")
    private val METRO_LEFT = Regex("""(?:还有|剩余|再过)\s*([0-9]{1,2}|[一二两三四五六七八九十]{1,2})\s*站""")
    private val METRO_WORD = Regex("地铁|公交|换乘|上车|下车|到站|乘车|号线|线路|车站|终点站")
    private val TRANSFER = Regex("""换乘\s*([0-9一二两三四五六七八九十]{1,2})\s*号线""")
    private val AT_STATION = Regex("""(?:在|到|至)?([\u4e00-\u9fa5A-Za-z0-9]{2,8})站(?:下车|下车换乘)""")
    private val WALK = Regex("""步行\s*([0-9]{1,5})\s*米""")
    private val LINE_NO = Regex("""([0-9一二两三四五六七八九十]{1,2})\s*号线""")
    /** 从站名里剥掉「请准备在」这类前缀，别让站名变成半句话 */
    private val NAME_LEAD = Regex("^(请|准备|请准备|将|要|需|需要|在|到|至)+")
    /** 站名不该是「两」这种光秃秃的数字（那是「在 N 站下车」被 AT 正则误抓） */
    private val NUMERIC_NAME = Regex("^[0-9一二两三四五六七八九十]{1,2}$")

    /**
     * 「然后 / 随后 / 接着 / 再」加上逗号句号，把高德那种一长串的换乘文案拆成一段段动作。
     * 不拆的话整句会被塞进副文案，「然后…」那一截既挤又会盖掉真正要紧的那一步。
     */
    private val SEG_SPLIT = Regex("然后|随后|接着|之后再|，|,|；|;|。|、|\\|")

    fun segments(raw: String): List<String> =
        raw.split(SEG_SPLIT)
            .map { it.trim(' ', '·', '，', ',', '。', '；', ';', '|') }
            .filter { it.isNotEmpty() }

    private fun cnNum(raw: String): Int? = raw.toIntOrNull() ?: when (raw) {
        "一" -> 1; "二", "两" -> 2; "三" -> 3; "四" -> 4; "五" -> 5
        "六" -> 6; "七" -> 7; "八" -> 8; "九" -> 9; "十" -> 10
        else -> null
    }

    /** 公交/地铁导航：靠「N 站后下车 / 下一站 / 还有 N 站」这类独有句式认，避免误吃营销推送 */
    fun isMetroNav(n: Notification): Boolean {
        val body = body(n)
        if (METRO_STOPS.containsMatchIn(body) || METRO_LEFT.containsMatchIn(body)) return true
        if (METRO_NEXT.containsMatchIn(body) && METRO_WORD.containsMatchIn(body)) return true
        return METRO_WORD.containsMatchIn(body) && isOngoing(n) &&
            (body.contains("下车") || body.contains("换乘") || body.contains("到站"))
    }
    private val ETA_WORD = Regex("预计\\s*(\\d{1,2})[:：](\\d{2})\\s*到达")
    private val ETA_MIN = Regex("预计\\s*(\\d{1,3})\\s*分钟后?到达")
    private val DIST = Regex("(\\d+(?:\\.\\d+)?)\\s*(km|公里|千米|m|米)", RegexOption.IGNORE_CASE)
    private val LEFT_MIN = Regex("(\\d{1,3})\\s*分钟")
    private val PERCENT = Regex("(\\d{1,3})\\s*%")
    /** 时间被拆成两个 RemoteViews 文本时（"预计 到达" + "21:35"）的兜底 */
    private val BARE_TIME = Regex("(\\d{1,2})[:：](\\d{2})")

    fun isNavPkg(pkg: String): Boolean = pkg in NAV_PKGS

    /** 常驻通知标志（Notification.isOngoing() 是 @hide，只能读 flags） */
    private fun isOngoing(n: Notification): Boolean =
        (n.flags and Notification.FLAG_ONGOING_EVENT) != 0

    /** 是不是「正在导航」的那条通知：白名单包名 + 有导航字样 + 不是结束态 */
    fun matches(n: Notification, pkg: String): Boolean {
        if (pkg !in NAV_PKGS) return false
        val body = body(n)
        if (END_WORD.containsMatchIn(body)) return false
        return NAV_WORD.containsMatchIn(body) || isMetroNav(n)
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
        metroLines(n)?.let { return it }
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
            // 什么都没捞到：把原文案压成一行，别显示空白；多句先拆，取第一段短的
            val one = segments(text).let { segs ->
                segs.firstOrNull { it.length <= 16 } ?: segs.firstOrNull()
            } ?: text
            one.ifBlank { title }.ifBlank { "正在导航" }
        }
        return line1 to line2
    }

    /**
     * 公交/地铁两行：
     *  - 第一行优先「N 站后下车」，其次「下一站 X」；
     *  - 第二行放线路/标题，读不到就写「高德地图 · 地铁/公交」。
     */
    private fun metroLines(n: Notification): Pair<String, String>? {
        val raw = body(n)
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (n.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: n.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()).orEmpty().trim()

        // 先按「然后 / 随后 / 逗号句号」把一整串换乘说明拆成一段段动作，再逐段解析。
        // 优先级：下车 > 还有几站 > 下一站 > 换乘 > 步行 > 几号线
        val slots = ArrayList<Pair<Int, String>>(4)
        for (seg in segments(raw)) {
            METRO_STOPS.find(seg)?.groupValues?.get(1)?.let { cnNum(it) }?.takeIf { it > 0 }?.let {
                slots.add(1 to if (seg.contains("站后") || seg.contains("站之后")) "$it 站后下车" else "$it 站下车")
            }
            METRO_LEFT.find(seg)?.groupValues?.get(1)?.let { cnNum(it) }?.takeIf { it > 0 }?.let {
                slots.add(2 to "还有 $it 站")
            }
            METRO_NEXT.find(seg)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                slots.add(3 to "下一站 $it")
            }
            TRANSFER.find(seg)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                slots.add(4 to "换乘 $it 号线")
            }
            AT_STATION.find(seg)?.groupValues?.get(1)?.replace(NAME_LEAD, "")?.trim()
                ?.takeIf { it.isNotEmpty() && !NUMERIC_NAME.matches(it) }?.let {
                    slots.add(1 to "$it 站下车")
                }
            WALK.find(seg)?.groupValues?.get(1)?.let { slots.add(5 to "步行 $it 米") }
            // 只有前面什么都没认出来时，「N 号线」才拿来当一句文案
            if (slots.isEmpty()) {
                LINE_NO.find(seg)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                    slots.add(6 to "$it 号线")
                }
            }
        }
        if (slots.isEmpty()) return null

        val ordered = slots.sortedBy { it.first }.map { it.second }.distinct()
        val main = ordered.first()
        val sub = ordered.drop(1).firstOrNull()
            ?: when {
                title.contains("号") || title.contains("地铁") || title.contains("公交") -> title
                else -> "高德地图 · 地铁/公交"
            }
        val subFixed = sub.trim().let { if (it.length > 16) it.take(16) else it }
        return main to subFixed.ifBlank {
            segments(text).firstOrNull()?.take(16) ?: "高德地图 · 地铁/公交"
        }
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
        val dump = "metro=${isMetroNav(n)} ongoing=${isOngoing(n)} " +
            "T=「$t」 X=「$x」 BIG=「$b」 SUB=「$s」 INFO=「$i」 " +
            "cat=${n.category} ch=${n.channelId} prog=${pctOf(n)} " +
            "动作=$acts RV=[$remote]"
        Log.d(TAG, "nav dump: $dump")
        return dump
    }
}
