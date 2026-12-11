package com.example.dynamicislandxposed

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.WeakHashMap

/**
 * 「实况通知展开了没有」的探测（只跑在 SystemUI 进程里）。
 *
 * 为什么要这么量：
 * - Flyme 的实况常态是状态栏里的一颗胶囊，**不占额外高度**；
 * - 点一下才展开成「悬浮快捷控制窗口」（魅族文档原话），展开以后才会压到胶囊头顶；
 * - 展开态既不在通知 extras 里（`capsuleStatus` 只有 0/1），也不改 `statusBars` inset，
 *   所以拿通知字段、拿 insets 都判断不出来。
 *
 * 两条路一起找：
 * 1. 独立窗：钩 `WindowManagerImpl.addView` / `WindowManagerGlobal.addView`，把每扇窗登记进弱引用表，
 *    挑「贴顶、比状态栏高、名字像实况」的窗；
 * 2. 状态栏视图树：有的 ROM 把弹窗当状态栏窗里的一层，直接扫挂在状态栏容器下的子视图。
 *
 * 认名字先按 live / capsule / 实况。认不出来也不会乱让位：宁可不动，等诊断里的
 * `实况窗候选` / `近 30 秒见过` 列出真名再补关键字 —— 这样「不展开不让位」永远成立。
 */
object LiveWindows {

    private const val POLL_MS = 700L
    private const val PUSH_MIN_MS = 400L

    /** 名字像实况的关键字（大小写不敏感） */
    private val NAME_KEYS = arrayOf("live", "capsule", "实况")

    /** 只记最近 30 秒见过的窗，诊断里能翻旧账（展开完就收起来也不影响判断） */
    private const val HISTORY_MAX = 6
    private const val HISTORY_KEEP_MS = 30_000L

    /**
     * 「栏窗高 + 超基线」的变化历史。
     *
     * 实况一展开，用户为了看诊断就得点开 App，一进 App 实况立刻收起 —— 实时值永远看不到。
     * 所以这里按变化记时间线：展开那几秒的值留在历史里，回去翻就行。
     */
    private val overHist = ArrayList<String>(8)
    private val overHistAt = ArrayList<Long>(8)
    private var lastOverKey = ""
    private const val OVER_MAX = 8
    private const val OVER_KEEP_MS = 180_000L

    /** 状态栏前 3 层结构的变化历史：高度不变时只能靠它看展开 */
    private val treeHist = ArrayList<String>(6)
    private val treeHistAt = ArrayList<Long>(6)
    private var lastTreeKey = ""
    private const val TREE_MAX = 6

    private val roots = WeakHashMap<View, Boolean>()

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var ctx: Context? = null

    @Volatile
    private var started = false

    private var lastKey = ""
    private var lastPushAt = 0L
    /** 上一次推过去的让位高度：0→大于0 是「刚展开」，这一刻要立刻推，不能等最小间隔 */
    private var lastExtra = 0

    /** 补种成功的窗数（诊断用） */
    private var seedCount = 0

    /** 上一轮的可见状态：窗口从不可见变可见时记一笔（卡片多半是这种一闪而过的窗） */
    private val lastShown = WeakHashMap<View, Boolean>()

    /** 最近 120 秒「第一次露面」的窗/大子视图：名字认不出来时靠它翻出真名 */
    private val seen = WeakHashMap<View, Boolean>()
    private val appear = ArrayList<String>()
    private val appearAt = ArrayList<Long>()
    private const val APPEAR_MAX = 12
    private const val APPEAR_KEEP_MS = 600_000L

    private val history = ArrayList<String>()
    private val historyAt = ArrayList<Long>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** 装钩子 + 起轮询。SystemUI 主进程只调一次 */
    fun install(cl: ClassLoader, context: Context?) {
        if (context != null) ctx = context
        var hooked = 0
        Hooks.findClass("android.view.WindowManagerImpl", cl)?.let { c ->
            hooked += Hooks.hookAll(c, "addView") { p -> track(p.args?.getOrNull(0)) }
        }
        Hooks.findClass("android.view.WindowManagerGlobal", cl)?.let { c ->
            hooked += Hooks.hookAll(c, "addView") { p -> track(p.args?.getOrNull(0)) }
        }
        Hooks.log("live windows: hooks=$hooked")
        // 模块是在 SystemUI 起来之后才装上的话，状态栏/通知中心那几扇窗早就建好了，
        // addView 钩子看不到它们 —— 用 WindowManagerGlobal 的窗表补一次种
        runCatching { seedFromWindowManager(cl) }
            .onFailure { Hooks.log("live windows seed failed: ${it.message}") }
        if (!started) {
            started = true
            handler.postDelayed({ poll() }, POLL_MS)
        }
    }

    /** 补种：把已经存在的窗一次性登记进来（拿不到就算了，不影响新窗） */
    private fun seedFromWindowManager(cl: ClassLoader) {
        val cls = Hooks.findClass("android.view.WindowManagerGlobal", cl) ?: return
        val inst = runCatching { cls.getMethod("getInstance").invoke(null) }.getOrNull() ?: return
        val list = runCatching { Hooks.getObjectField(inst, "mViews") as? List<*> }.getOrNull() ?: return
        var n = 0
        for (o in list) {
            if (o is View) {
                track(o)
                n++
            }
        }
        seedCount = n
        Hooks.log("live windows: seeded $n")
    }

    private fun track(v: Any?) {
        val view = v as? View ?: return
        synchronized(roots) { roots[view] = true }
    }

    private fun poll() {
        runCatching { tick() }.onFailure { Hooks.log("live windows tick failed: ${it.message}") }
        handler.postDelayed({ poll() }, POLL_MS)
    }

    private fun tick() {
        val c = ctx ?: runCatching { Hooks.currentApplication() }.getOrNull()?.also { ctx = it } ?: return
        val base = LiveReserve.baseStatusBarPx(c)
        if (base <= 0) return
        val screenH = c.resources.displayMetrics.heightPixels
        val screenW = c.resources.displayMetrics.widthPixels
        val minOver = base + (16 * c.resources.displayMetrics.density).toInt()
        // 只认「贴顶」的：底部导航栏、屏下装饰的底边也是 2400，只看 bottom 会把它们全捞进来
        val topMax = base + (120 * c.resources.displayMetrics.density).toInt()
        val wideMin = (screenW * 0.5f).toInt()
        // 「超出状态栏基线的大块视图」：不按名字、只按几何收集。
        // 实况展开成那张卡片时，屏上一定会多出一块宽、高都超过基线的 View；
        // 认不出窗名就靠这条把真身捞出来（dev-445 起只做记录，不参与让位判断）。
        val over = ArrayList<Pair<Int, String>>(8)
        val dump = StringBuilder()
        var bestExtra = 0
        var bestName = ""

        // ---- 1) 独立窗 ----
        val views = synchronized(roots) { roots.keys.toList() }
        dump.append("登记=").append(views.size).append(" ｜ ")
        // 所有窗都先记一笔（含全屏的通知中心窗）：卡片出现时哪怕名字认不出，
        // 至少能在「近10分钟新出现」里看到它的尺寸和时间
        val allDump = StringBuilder()
        var barH = -1
        for (v in views) {
            val lp0 = v.layoutParams as? WindowManager.LayoutParams
            val shown = v.isShown && v.width > 0 && v.height > 0
            // 状态栏窗自己的高度：实况展开成卡片时最可能跟着变的就是它（84 → 495）
            if (shown && lp0?.type == WindowManager.LayoutParams.TYPE_STATUS_BAR) barH = v.height
            if (shown && lastShown[v] != true) {
                val l0 = IntArray(2)
                v.getLocationOnScreen(l0)
                noteAppear(
                    v,
                    "窗:${lp0?.let { nameOf(it, v) } ?: v.javaClass.simpleName} h=${v.height} y=${l0[1]} type=${lp0?.type ?: "-"}",
                    force = true
                )
            }
            lastShown[v] = shown
            // 只记几何：够宽、底边压到基线以下就算「多出来的一块」
            if (shown && v.width >= wideMin && !v.javaClass.name.startsWith("com.example.dynamicislandxposed")) {
                val l1 = IntArray(2)
                v.getLocationOnScreen(l1)
                val vb = l1[1] + v.height
                if (vb > minOver && l1[1] <= topMax) {
                    val nm = lp0?.let { nameOf(it, v) } ?: v.javaClass.simpleName
                    over += vb to "窗:$nm h=${v.height} y=${l1[1]} b=$vb"
                }
            }
            if (allDump.length < 700) {
                val l0 = IntArray(2)
                if (shown) v.getLocationOnScreen(l0)
                allDump.append(lp0?.let { nameOf(it, v) } ?: v.javaClass.simpleName)
                    .append("(type=").append(lp0?.type ?: "-")
                    .append(if (shown) ",显" else ",隐").append(",h=").append(v.height)
                    .append(",y=").append(if (shown) l0[1] else -1).append(") ｜ ")
            }
        }
        dump.append("种=").append(seedCount).append(" ｜ 全窗：").append(allDump)

        for (v in views) {
            if (!v.isShown || v.width <= 0 || v.height <= 0) continue
            val lp = v.layoutParams as? WindowManager.LayoutParams ?: continue
            // 状态栏本体（胶囊就画在里面）不算
            if (lp.type == WindowManager.LayoutParams.TYPE_STATUS_BAR) continue
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val top = loc[1]
            val bottom = top + v.height
            // 贴着顶长出来的窗才算（容 120dp：弹窗有时比状态栏低一点）；
            // 整屏窗（通知中心 / 键盘 / 截图）不算
            if (top > base + (120 * c.resources.displayMetrics.density).toInt()) continue
            if (v.height > screenH * 0.7f) continue
            val nm = nameOf(lp, v)
            if (dump.length < 360) {
                dump.append(nm).append(" y=").append(top).append(" h=").append(v.height).append(" ｜ ")
            }
            if (!looksLive(nm)) continue
            val extra = (bottom - base).coerceAtLeast(0)
            if (extra > bestExtra) {
                bestExtra = extra
                bestName = nm
            }
        }

        // ---- 2) 状态栏视图树 ----
        val bar = runCatching { StatusBarIsland.statusBarRoot() }.getOrNull()
        var treeCount = 0
        if (bar != null) {
            val stack = ArrayList<View>(64)
            stack.add(bar)
            var visited = 0
            while (stack.isNotEmpty() && visited < 400) {
                val v = stack.removeAt(stack.size - 1)
                visited++
                if (v !== bar && v.isShown && v.width > 0 && v.height > 0) {
                    val full = v.javaClass.name
                    val isOwn = full.startsWith("com.example.dynamicislandxposed")
                    // 状态栏这条里也可能挂着展开的实况卡片：名字是 FrameLayout 之类，
                    // 靠类名永远认不出，只能按「够宽 + 底边过基线」捞
                    if (!isOwn && v.width >= wideMin) {
                        val l3 = IntArray(2)
                        v.getLocationOnScreen(l3)
                        val vb = l3[1] + v.height
                        if (vb > minOver && l3[1] <= topMax) {
                            // 只给 simpleName 全是 FrameLayout，认不出是谁；带上父类区分
                            val par = v.parent?.javaClass?.simpleName ?: "-"
                            over += vb to "树:$par.${full.substringAfterLast('.')} h=${v.height} y=${l3[1]} b=$vb"
                        }
                    }
                    if (!isOwn &&
                        v.height > (32 * c.resources.displayMetrics.density).toInt()
                    ) {
                        val l2 = IntArray(2)
                        v.getLocationOnScreen(l2)
                        noteAppear(v, "树:${full.substringAfterLast('.')} h=${v.height} y=${l2[1]}")
                    }
                    val nm = if (isOwn) {
                        ""
                    } else {
                        full.substringAfterLast('.')
                    }
                    if (nm.isNotEmpty() && looksLive(nm)) {
                        val loc = IntArray(2)
                        v.getLocationOnScreen(loc)
                        val top = loc[1]
                        val bottom = top + v.height
                        val extra = (bottom - base).coerceAtLeast(0)
                        if (dump.length < 700) {
                            dump.append("树:").append(nm).append(" y=").append(top)
                                .append(" h=").append(v.height).append(" ｜ ")
                        }
                        if (extra > bestExtra) {
                            bestExtra = extra
                            bestName = "树:$nm"
                        }
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
                }
                treeCount = visited
            }
        }

        // ---- 3) 每扇登记窗的子树（弹窗也可能是"通知中心"那扇全屏窗里的一层）----
        var winScanned = 0
        val own = "com.example.dynamicislandxposed"
        for (w in views) {
            if (!w.isShown || w.width <= 0 || w.height <= 0) continue
            val lp = w.layoutParams as? WindowManager.LayoutParams ?: continue
            if (lp.type == WindowManager.LayoutParams.TYPE_STATUS_BAR) continue
            if (w === bar) continue
            val stack = ArrayList<View>(64)
            stack.add(w)
            var visited = 0
            while (stack.isNotEmpty() && visited < 320 && winScanned < 1600) {
                val v = stack.removeAt(stack.size - 1)
                visited++
                winScanned++
                if (!v.isShown) continue
                if (v !== w && v.width > 0 && v.height > 0) {
                    val full = v.javaClass.name
                    if (!full.startsWith(own)) {
                        val nm = full.substringAfterLast('.')
                        if (looksLive(nm)) {
                            val loc = IntArray(2)
                            v.getLocationOnScreen(loc)
                            val top = loc[1]
                            val extra = (top + v.height - base).coerceAtLeast(0)
                            if (dump.length < 900) {
                                dump.append("窗树:").append(nm).append(" y=").append(top)
                                    .append(" h=").append(v.height).append(" ｜ ")
                            }
                            if (extra > bestExtra) {
                                bestExtra = extra
                                bestName = "窗树:$nm"
                            }
                        }
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
                }
            }
        }

        // 胶囊本身就比状态栏高一点点（几 dp）不算「展开」：低于 16dp 一律当 0，
        // 否则常态那颗胶囊会让胶囊盒天天挪几像素
        if (bestExtra < (16 * c.resources.displayMetrics.density).toInt()) bestExtra = 0
        if (bestExtra > 0) remember("${timeFormat.format(Date())} $bestName → ${bestExtra}px")
        dump.append(" ‖ 扫=").append(treeCount).append("/").append(winScanned)
        if (appear.isNotEmpty()) dump.append(" ‖ 近120秒新出现：").append(appearText())
        if (history.isNotEmpty()) dump.append(" ‖ 近30秒展开：").append(historyText())
        // 探针放最前面：dump 后面几段有长度上限，会被截，这条不能丢
        val overText = if (over.isEmpty()) {
            "无"
        } else {
            over.sortedByDescending { it.first }.take(3).joinToString(" ｜ ") { it.second }
        }
        val barText = if (barH < 0) "未见" else "${barH}px"
        val overKey = "栏窗=$barText 超基线=$overText"
        // 变化才记：每 700ms 一条会把历史冲干净
        if (overKey != lastOverKey) {
            lastOverKey = overKey
            val now = SystemClock.uptimeMillis()
            overHist.add("${timeFormat.format(Date())} $overKey")
            overHistAt.add(now)
            while (overHist.size > OVER_MAX) {
                overHist.removeAt(0)
                overHistAt.removeAt(0)
            }
            while (overHistAt.isNotEmpty() && now - overHistAt.first() > OVER_KEEP_MS) {
                overHist.removeAt(0)
                overHistAt.removeAt(0)
            }
        }
        val histText = if (overHist.isEmpty()) {
            "无"
        } else {
            overHist.joinToString(" ； ")
        }
        // 状态栏前 3 层结构：展开时哪一层冒出来，靠这条认
        val treeNow = if (bar != null) barTree(bar) else "无状态栏"
        if (treeNow != lastTreeKey) {
            lastTreeKey = treeNow
            val now = SystemClock.uptimeMillis()
            treeHist.add("${timeFormat.format(Date())} $treeNow")
            treeHistAt.add(now)
            while (treeHist.size > TREE_MAX) {
                treeHist.removeAt(0)
                treeHistAt.removeAt(0)
            }
            while (treeHistAt.isNotEmpty() && now - treeHistAt.first() > OVER_KEEP_MS) {
                treeHist.removeAt(0)
                treeHistAt.removeAt(0)
            }
        }
        val treeHistText = if (treeHist.isEmpty()) "无" else treeHist.joinToString(" ； ")
        push(
            c, bestExtra, bestName,
            // 层探针放最前面：诊断文本后面几段会被长度限制截掉，这条不能丢
            "层：" + SurfaceLayerProbe.summary() +
                " ‖ " + LiveCardProbe.summary() +
                " ‖ $overKey ‖ 超基线历史：$histText ‖ 栏树：$treeNow ‖ 栏树历史：$treeHistText ‖ " + dump
        )
    }

    private fun noteAppear(v: View, line: String, force: Boolean = false) {
        if (!force && seen.containsKey(v)) return
        seen[v] = true
        val now = SystemClock.uptimeMillis()
        val entry = "${timeFormat.format(Date())} $line"
        if (appear.lastOrNull() == entry) return
        appear.add(entry)
        appearAt.add(now)
        while (appear.size > APPEAR_MAX) {
            appear.removeAt(0)
            appearAt.removeAt(0)
        }
        while (appearAt.isNotEmpty() && now - appearAt.first() > APPEAR_KEEP_MS) {
            appear.removeAt(0)
            appearAt.removeAt(0)
        }
    }

    private fun appearText(): String = appear.joinToString("；")

    /**
     * 状态栏前 3 层的结构快照：类名 / 高 / y / 可见性 / 透明度。
     *
     * 高度那条路已经证明抓不到实况展开（`PhoneStatusBarView` 下那层 FrameLayout 恒为 495），
     * 但展开时很可能只是某个子层的 visibility / alpha 从 0 变 1 —— 高度不变、isShown 也不变，
     * 只看 h 永远发现不了。把结构摊开记历史，展开前后一对比就知道是哪一层。
     */
    private fun barTree(b: View, maxDepth: Int = 3, maxNodes: Int = 14): String {
        val sb = StringBuilder()
        var n = 0
        fun walk(v: View, depth: Int) {
            if (n >= maxNodes || depth > maxDepth) return
            if (v !== b) {
                val loc = IntArray(2)
                v.getLocationOnScreen(loc)
                if (n > 0) sb.append(" ｜ ")
                sb.append(v.javaClass.simpleName).append(" h=").append(v.height)
                    .append(" y=").append(loc[1])
                    .append(" v=").append(v.visibility)
                    .append(" a=").append(String.format(java.util.Locale.US, "%.2f", v.alpha))
                n++
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    if (n >= maxNodes) break
                    walk(v.getChildAt(i), depth + 1)
                }
            }
        }
        walk(b, 1)
        return if (sb.isEmpty()) "无子视图" else sb.toString()
    }

    private fun remember(line: String) {
        val now = SystemClock.uptimeMillis()
        if (history.lastOrNull() == line) return
        history.add(line)
        historyAt.add(now)
        while (history.size > HISTORY_MAX) {
            history.removeAt(0)
            historyAt.removeAt(0)
        }
        // 只留 30 秒内的：太久以前的尺寸对现在的让位没意义
        while (historyAt.isNotEmpty() && now - historyAt.first() > HISTORY_KEEP_MS) {
            history.removeAt(0)
            historyAt.removeAt(0)
        }
    }

    fun historyText(): String =
        if (history.isEmpty()) "近 30 秒没有展开记录" else history.joinToString(" ；")

    private fun nameOf(lp: WindowManager.LayoutParams, v: View): String {
        val title = lp.title?.toString().orEmpty()
        val cls = v.javaClass.simpleName
        return if (title.isBlank()) cls else "$title/$cls"
    }

    private fun looksLive(name: String): Boolean =
        NAME_KEYS.any { name.contains(it, true) }

    private fun push(c: Context, extra: Int, name: String, dump: String) {
        val key = "$extra|$name|$dump"
        val now = SystemClock.uptimeMillis()
        if (key == lastKey) return
        // 刚展开（0 → 有高度）必须当拍推：等 400ms 就是胶囊先压上去、再弹下来
        val justExpanded = extra > 0 && lastExtra <= 0
        if (!justExpanded && now - lastPushAt < PUSH_MIN_MS) return
        lastKey = key
        lastPushAt = now
        lastExtra = extra
        val src = name.ifBlank { "没有实况弹窗" }
        IslandBridge.liveState(c, extra, src, dump)
        if (extra > 0) {
            Hooks.log("实况展开：${extra}px（$src）")
        }
    }
}
