package com.example.dynamicislandxposed

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * 「通知堆叠」探测。
 *
 * 目的只有一个：拿到 Flyme 系统通知堆叠那几颗胶囊挂在哪个窗口、哪个容器类下面，
 * 之后才谈得上隐藏它、或者把它换成我们自己的样子。
 *
 * 做法：反射 `WindowManagerGlobal.mViews` 拿到当前所有窗口根 View，遍历整棵树，
 * 找出文本形如 `×8`（系统堆叠右侧那一列计数）的 TextView，把它到根的父类链记下来；
 * 同时收集名字里带 Stack / Capsule / Notice / Float / Hun 的类，混淆不严重时能直接认出来。
 * 结果拼成一行放进宿主自检，随 PONG 回给 App，显示在「通知诊断」里。
 */
object IslandStackProbe {

    private const val MAX_HITS = 6
    private const val MAX_CHAIN = 5

    private val countText = Regex("^[×xX]\\s*\\d{1,3}$")
    private val suspicious = Regex(
        "(?i)(stack|capsule|float|notice|notif|hun|headup|live|pill|island)"
    )

    @Volatile
    private var last = ""
    @Volatile
    private var lastScore = 0
    @Volatile
    private var lastAt = ""
    @Volatile
    private var best = ""
    @Volatile
    private var bestScore = 0

    fun summary(): String = last.ifBlank { "未探测" }

    /** 命中最多的一次（含时间）。堆叠只在有通知的那几秒存在，靠这一次才抓得到 */
    fun best(): String = best.ifBlank { "" }

    /** 下一次扫描无条件存成「最佳快照」：用户点了「抓一帧」时用，哪怕是普通画面也要留下完整结构 */
    @Volatile
    private var forceNext = false

    fun forceNextSnapshot() {
        forceNext = true
    }

    /** 这轮扫描有没有刷新最佳记录 */
    fun bestImproved(): Boolean = best.isNotBlank()

    /**
     * 实测（1.15.66 的 `顶部容器=`）系统那颗胶囊就挂在
     * `LiveNotificationView` 外层的 `live_notification_capsule_anim_container_on_statusbar` 里，
     * 位置 y=0、1080x84，在 StatusBarWindowView 下 —— 也就是说顶部那几颗**就是实况通知胶囊**，
     * 不是通知堆叠。认 id 比认类名稳，id 不会被混淆。
     */
    @Volatile
    private var liveRows = 0
    @Volatile
    private var liveHeightPx = 0

    private val liveIdName = "live_notification_capsule"

    /** 子视图总数 / 可见数，用来判断「这会儿到底有没有胶囊」 */
    @Volatile
    private var liveKids = 0
    @Volatile
    private var liveKidsShown = 0

    /** 这次量到的孩子长什么样（类名#id[宽×高]），最多 4 个 */
    @Volatile
    private var liveDetail = ""

    /**
     * 实况胶囊只在通知落下来的那几秒里存在，手点诊断基本抓不到，
     * 所以把「最像胶囊的一次」存下来，连同时间和明细一起显示。
     */
    @Volatile
    private var liveBest = ""

    private fun isLiveContainer(v: View): Boolean =
        v is ViewGroup && v.id != View.NO_ID && idName(v).contains(liveIdName)

    private fun measureLiveContainer(v: View) {
        liveRows = 0
        liveHeightPx = 0
        liveKids = 0
        liveKidsShown = 0
        val detail = StringBuilder()
        if (v !is ViewGroup) return
        for (i in 0 until v.childCount) {
            val c = v.getChildAt(i) ?: continue
            liveKids++
            val shown = c.visibility == View.VISIBLE && c.isShown && c.height >= 30
            if (shown) {
                liveKidsShown++
                if (c.height >= 40) liveRows++
                if (c.height > liveHeightPx) liveHeightPx = c.height
            }
            if (detail.length < 300 && c.width > 0) {
                if (detail.isNotEmpty()) detail.append(" ／ ")
                detail.append(c.javaClass.simpleName).append("#").append(idName(c))
                    .append("[").append(c.width).append("x").append(c.height)
                    .append(if (shown) " 显]" else " 隐]")
            }
        }
        liveDetail = detail.toString()
        if (liveKidsShown > 0) {
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            liveBest = "$t 子=$liveKidsShown/$liveKids 高=$liveHeightPx $liveDetail"
        }
    }

    /**
     * 资源 id 的可读名。Flyme 自己画的视图都带 id（`com.android.systemui:id/xxx`），
     * 有了 id 就不用猜类名了：可以直接 findViewById 认人。混淆过的只会是类名，id 基本不会被改。
     */
    private fun idName(v: View): String = runCatching {
        v.resources.getResourceName(v.id).substringAfterLast(':').substringAfterLast('/')
    }.getOrNull() ?: "-"

    /** 胶囊摘要形如 `[3条]朱老师-特教: 没有哈` / `[39条]田景元: [图片]` */
    /**
     * 把挂着 `[N条]…` 摘要的那扇窗口根收起来。
     *
     * 实测那几颗胶囊不在 StatusBarWindowView / NotificationShadeWindowView 里，
     * 而是挂在另一扇窗口下，根 View 就是一个裸 FrameLayout（父链 TextView<LinearLayout<FrameLayout 就到底）。
     * 所以按「根是 FrameLayout + 子树里有 `[3条]` 这种摘要」认，认到就把整棵藏掉。
     */


    /** 只数不藏：让位偏移用这个数，跟「隐藏堆叠」开关无关 */
    /**
     * 这个 View 是不是我们自己的胶囊（宿主里画的那颗）。
     * 实测会撞车：`[4条]星辰: 1234` 这种摘要其实是我们自己的文案，
     * 不排除的话会把自己当成「系统胶囊」，让位就会自己躲自己。
     */
    private fun isOurs(v: View): Boolean {
        val root = IslandSystemUiHost.islandRootView() ?: return false
        var p: View? = v
        var d = 0
        while (p != null && d < 12) {
            if (p === root) return true
            p = p.parent as? View
            d++
        }
        return false
    }







    /** 必须在主线程调用（要读窗口视图树） */
    fun scanNow() {
        val text = runCatching { scan() }.getOrElse { "失败=${it.javaClass.simpleName}:${it.message}" }
        last = text
        lastScore = scoreOf(text)
        val now = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        lastAt = now
        if (forceNext) {
            forceNext = false
            bestScore = lastScore
            best = now + "（手动抓帧）｜ " + text
        } else if (lastScore > bestScore) {
            bestScore = lastScore
            best = now + " ｜ " + text
            Hooks.log("stack probe best($lastScore): $text")
        } else {
            Hooks.log("stack probe: $text")
        }
    }

    /** 分数 = 通知行数 + 顶部文字条数，越"有东西"越高 */
    private fun scoreOf(text: String): Int {
        val rows = Regex("通知行=(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val tops = Regex("顶部文字=").find(text)?.let {
            text.count { ch -> ch == '「' }
        } ?: 0
        return rows * 4 + tops
    }

    fun scanAsync() {
        Handler(Looper.getMainLooper()).post { scanNow() }
    }

    private fun roots(): List<View> {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val instance = cls.getMethod("getInstance").invoke(null)
        val field = cls.getDeclaredField("mViews")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(instance) as? List<View> ?: emptyList()
    }

    private fun scan(): String {
        val all = roots()
        val hits = StringBuilder()
        val suspiciousNames = LinkedHashSet<String>()
        val flymeNames = LinkedHashSet<String>()
        val topTexts = StringBuilder()
        val topSeen = LinkedHashSet<String>()
        var topHits = 0
        val tops = StringBuilder()
        var topCount = 0
        val topTextNodes = StringBuilder()
        var rowCount = 0
        var hitCount = 0
        var viewCount = 0
        var oursCount = 0

        fun walk(v: View, rootName: String) {
            // 我们自己的胶囊整棵跳过：它的文案是 `[N条]…`，混进来就成了「自己是系统胶囊」
            if (isOurs(v)) {
                oursCount++
                return
            }
            viewCount++
            if (isLiveContainer(v)) measureLiveContainer(v)
            val simple = v.javaClass.simpleName
            val full = v.javaClass.name
            // Flyme 自己的视图类：Flyme 6 的 SystemUI 就是靠 `com.flyme.systemui.*` 这套自绘
            // 通知胶囊的（MiniHeadsupWindow / DynamicNotification / FlymeNotificationLayout），
            // 现在的胶囊八成还是这一族。所以不限定包前缀，只要类名里带 flyme 就记下来。
            if (flymeNames.size < 24 && full.contains("flyme", ignoreCase = true)) {
                flymeNames.add(simple + "#" + idName(v))
            }
            if (simple == "ExpandableNotificationRow") rowCount++
            // 顶部一带（< 360px）里所有有文字的 View：不管类名叫什么，按位置和文字把
            // 「那几颗胶囊」认出来，这是类名都撞车（全是 AOSP 名）时的唯一办法
            if (v is TextView && topHits < 10) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() && t.length <= 24) {
                    val loc = IntArray(2)
                    runCatching { v.getLocationOnScreen(loc) }
                    if (loc[1] in 0 until 360 && v.isShown) {
                        val key = simple + "|" + t
                        if (topSeen.add(key)) {
                            topHits++
                            // 父链往上 7 层，并且标出所属窗口根：胶囊的容器类就藏在这几层里
                            var chain = simple + "#" + idName(v)
                            var p: View? = v
                            var d = 0
                            while (d < 7) {
                                val parent = p?.parent as? View ?: break
                                chain = chain + "<" + parent.javaClass.simpleName +
                                    "#" + idName(parent)
                                p = parent
                                d++
                            }
                            if (topTexts.isNotEmpty()) topTexts.append(" ｜ ")
                            topTexts.append("「").append(t).append("」").append(chain)
                            topTexts.append("[y=").append(loc[1]).append(" ")
                                .append(v.width).append("x").append(v.height)
                            topTexts.append(" 根=").append(rootName).append("]")
                        }
                    }
                }
            }
            // 顶部一带整宽（或接近整宽）的容器：胶囊的「那一层」就在这里面。
            // 全记下来（类名 + 资源 id + 位置尺寸 + 是否可见），有 id 就能直接认人。
            // 门槛放宽到 200px 宽、y<520：实测胶囊本身只有 683px 宽（63% 屏宽），
            // 之前按 65% 屏宽筛正好把胶囊这一层筛掉了，只留下整宽的状态栏容器。
            if (v is ViewGroup && topCount < 24 && v.isShown && v.width >= 200) {
                val loc = IntArray(2)
                runCatching { v.getLocationOnScreen(loc) }
                if (loc[1] in 0 until 520 && v.height in 30..620) {
                    topCount++
                    if (tops.isNotEmpty()) tops.append(" ／ ")
                    tops.append(simple).append("#").append(idName(v))
                        .append("[y=").append(loc[1])
                        .append(" ").append(v.width).append("x").append(v.height)
                        .append(if (v.visibility == View.VISIBLE) " 显]" else " 隐]")
                }
            }
            // 顶部一带的文字也单独记一份（胶囊上的标题就在这层），带 id 和尺寸
            if (v is TextView && topTextNodes.length < 600 && v.isShown) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() && t.length <= 30) {
                    val loc = IntArray(2)
                    runCatching { v.getLocationOnScreen(loc) }
                    if (loc[1] in 0 until 520) {
                        if (topTextNodes.isNotEmpty()) topTextNodes.append(" ／ ")
                        topTextNodes.append("「").append(t.take(12)).append("」")
                            .append(simple).append("#").append(idName(v))
                            .append("[y=").append(loc[1]).append(" ")
                            .append(v.width).append("x").append(v.height).append("]")
                    }
                }
            }
            if (v is ViewGroup && suspicious.containsMatchIn(simple) && suspiciousNames.size < 10) {
                suspiciousNames.add(simple)
            }
            if (v is TextView) {
                val text = v.text?.toString()?.trim().orEmpty()
                val looksLikeCount = text.isNotEmpty() &&
                    (countText.matches(text) || text.contains("×") ||
                        (text.length <= 6 && text.contains("条")))
                if (looksLikeCount && hitCount < MAX_HITS) {
                    hitCount++
                    var chain = simple
                    var p: View? = v
                    var depth = 0
                    while (depth < MAX_CHAIN) {
                        val parent = p?.parent as? View ?: break
                        chain = chain + "<" + parent.javaClass.simpleName
                        p = parent
                        depth++
                    }
                    if (hits.isNotEmpty()) hits.append(" ｜ ")
                    hits.append("「").append(text).append("」").append(chain)
                    hits.append("[").append(v.width).append("x").append(v.height).append("]")
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    v.getChildAt(i)?.let { walk(it, rootName) }
                }
            }
        }

        val rootNames = all.take(8).joinToString("、") { it.javaClass.simpleName }
        for (root in all) walk(root, root.javaClass.simpleName)

        val sb = StringBuilder()
        sb.append("窗口=").append(all.size).append("(").append(rootNames).append(")")
        sb.append("｜视图=").append(viewCount)
        if (oursCount > 0) sb.append("｜本模块=").append(oursCount)
        sb.append("｜×计数命中=").append(hitCount)
        if (hits.isNotEmpty()) sb.append("｜").append(hits)
        if (suspiciousNames.isNotEmpty()) sb.append("｜可疑类=").append(suspiciousNames.joinToString("、"))
        if (flymeNames.isNotEmpty()) sb.append("｜Flyme类=").append(flymeNames.joinToString("、"))
        sb.append("｜通知行=").append(rowCount)
        if (tops.isNotEmpty()) sb.append("｜顶部容器=").append(tops)
        if (topTextNodes.isNotEmpty()) sb.append("｜顶部文字节点=").append(topTextNodes)
        sb.append("｜实况胶囊=").append(liveRows)
        sb.append("｜实况子=").append(liveKidsShown).append("/").append(liveKids)
        sb.append("｜胶囊高=").append(liveHeightPx)
        if (liveDetail.isNotEmpty()) sb.append("｜实况明细=").append(liveDetail)
        if (liveBest.isNotEmpty()) sb.append("｜实况最佳=").append(liveBest)
        if (topTexts.isNotEmpty()) sb.append("｜顶部文字=").append(topTexts)
        return sb.toString()
    }
}
