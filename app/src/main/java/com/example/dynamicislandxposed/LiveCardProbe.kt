package com.example.dynamicislandxposed

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.util.Collections
import java.util.WeakHashMap

/**
 * 实况卡片直测探针（SystemUI 进程内，**只读**）。
 *
 * 背景：无障碍能判对展开/收起，但延迟被 Flyme 自己的窗口动画拖住（收起要 0.5 秒）。
 * 卡片就在 SystemUI 里画，所以这一版直接在 SystemUI 进程里量几何。
 *
 * 三个入口的实测结果：
 * 1. `SurfaceControlViewHost#setView` —— Flyme 不从这里建卡片（setView=0）
 * 2. `SurfaceControl.Transaction#setWindowCrop` —— 也不走（crop=0）
 * 3. `ViewRootImpl#setView` + 每扇窗每帧 preDraw —— 有效，能看到所有窗
 *
 * 这一版只回答一个问题：**卡片展开时，是哪扇窗（ty 几）里长出了一个通栏、高 200~350 的子视图**。
 * 做法：每扇窗每帧遍历一遍，按 ty 记下「见过的最高通栏子视图」，变了就记一笔带毫秒事件。
 * 顺带盯状态栏窗根视图高度、Flyme 的 Ongoing 组高度。
 * **只记账、不参与让位**，探针出问题最多让诊断少几行。
 */
internal object LiveCardProbe {

    private const val MAX = 16

    private const val EV_MAX = 14

    private const val SCAN_NODES = 4000
    /** 单次遍历时间预算：树有几千个节点，走完要几十毫秒，够用但不许卡住主线程 */
    private const val SCAN_MS = 45L

    private const val SCAN_GAP_MS = 40L

    private val fmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    private val watched: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private val roots: MutableSet<View> = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private val scanOf = WeakHashMap<View, Long>()

    /** ty -> 这扇窗里见过最高的「通栏子视图」：h / top */
    /**
     * 每扇窗各自记一次量到的高度（key 是 root View，不再按 ty 合并）。
     *
     * 以前按 ty 记：SystemUI 里有两扇 ty2038（实况卡片窗 + SwipeFrame 手势层），
     * 两边每帧互相覆盖同一个槽，卡片「236@101」和手势层「175@359」来回翻，
     * stage 收到的就是 337↔0，胶囊展开时抖成一片。按 root 分开记，各算各的。
     */
    private val tallOf = java.util.WeakHashMap<View, IntArray>()

    /** 每扇窗那个「最高通栏子视图」的类名：诊断里要能看出它到底叫什么 */
    private val tallName = java.util.WeakHashMap<View, String>()

    /** 已识别并跳过的自家窗 title（只记一次，避免每帧刷日志） */
    private val ownRoots = HashSet<String>()

    private val hist = ArrayList<String>(MAX)

    /** 紧凑事件线：只记「哪扇窗长高/变矮了」和栏高、组高，毫秒级 */
    private val evHist = ArrayList<String>(EV_MAX)

    /** 稳态快照：每 3 秒一条，谁在什么时候多高，不受「发诊断的时机」影响 */
    private val stateHist = ArrayList<String>(8)

    @Volatile
    private var installed = false

    @Volatile
    private var setViewCalls = 0
    @Volatile
    private var lastCardH = -1

    @Volatile
    private var hookCount = 0

    @Volatile
    private var cropHits = 0

    @Volatile
    private var rootCalls = 0

    @Volatile
    private var lastCropH = -1

    @Volatile
    private var cardH = -1

    @Volatile
    private var cardTop = -1

    @Volatile
    private var cardTy = -1

    @Volatile
    private var cardDesc = ""

    @Volatile
    private var cardAt = 0L

    @Volatile
    private var lastBarH = -1

    @Volatile
    private var ongoing: View? = null

    @Volatile
    private var lastOnH = -1

    @Volatile
    private var lastOnTop = -1

    @Volatile
    private var screenW = 0

    @Volatile
    private var lastStateAt = 0L

    /** 满屏拦截窗里，卡片实际的底边（px）；84 = 只有状态栏 */
    @Volatile
    private var cardBottom = -1

    @Volatile
    private var cardBottomMeasured = 0

    /**
     * 状态栏窗自己长高的那一下（无障碍同一条判据）：
     * 收起 84、展开 117（+33），底边按「基线 + 78dp 一条」折算。
     */
    @Volatile
    private var barBottomPx = 0
    @Volatile
    private var barBottomAt = 0L

    /** root View → 窗类型；窗框回调里反查用 */
    private val tyOf = java.util.WeakHashMap<View, Int>()

    /** 自家窗（title=bubblecapsule），窗框回调一律不看 */
    private val ownViews: MutableSet<View> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    /** 状态栏窗的真实窗框高度（不是 root.height）：收起 84、展开 117、通知中心 2400 */
    @Volatile
    private var barFrameH = -1

    /** 非状态栏窗的卡片框：底边（屏幕坐标）与最后一次见到的时间 */
    @Volatile
    private var frameCardBottom = 0
    @Volatile
    private var frameCardAt = 0L
    @Volatile
    private var frameCardRoot: java.lang.ref.WeakReference<View>? = null

    /** SurfaceControlViewHost 建的「通栏卡片」宿主：卡就在状态栏窗里，不是独立窗 */
    private val cardHosts: MutableSet<Any> =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
    @Volatile
    private var cardHostCount = 0
    @Volatile
    private var lastSetView = "无"
    /** ty2040（通知栏）整棵树的一次快照：卡片出现那一刻抓，事后看结构 */
    @Volatile
    private var shadeTree = "还没抓"

    /** 卡片是否在屏（用来判定「刚出现」这个上升沿） */
    @Volatile
    private var cardOn = false

    /** 这一簇里出现过的最大高度：≥200 判为展开，<200 判为收起 */
    @Volatile
    private var burstMaxH = 0

    /** 卡片已判定展开并保持中（拦住 maybeZero 的每帧归零） */
    @Volatile
    private var cardLatched = false
    private var cardOpenAt = 0L

    /** ty2040 的根：收起那 150ms 动画不一定再有 preDraw，得靠定时轮询去抓 */
    @Volatile
    private var last2040: java.lang.ref.WeakReference<View>? = null

    @Volatile
    private var pollTicks = 0

    /** 卡片宿主 SurfaceView（2040 里 636/730 高那层）：卡片在屏时它一直在，收起后就没有了 */
    @Volatile
    private var hostH = -1
    @Volatile
    private var hostTop = -1
    @Volatile
    private var hostSeenAt = 0L
    /** 宿主那层自己是不是 VISIBLE：Flyme 的 SurfaceView 常挂在 INVISIBLE 父容器下，画面照画 */
    @Volatile
    private var hostVis = false
    @Volatile
    private var hostW = -1
    private var hostStreak = 0
    /** 本拍遍历实数 / 是否被节点上限或时间预算截断 */
    @Volatile
    private var scanVisited = 0
    @Volatile
    private var scanCut = ""

    /** Ongoing 组的实时状态：收起后它还在树上，只是 INVISIBLE + alpha 0 */
    @Volatile
    private var groupH = -1
    @Volatile
    private var groupVisible = false
    @Volatile
    private var lastGroupVisibleAt = 0L

    /**
     * 「点外面收起」那层全屏透明触摸层（Flyme 的 TouchHandlingView）。
     *
     * 用户实测：实况卡展开后点屏幕任意位置就能收起 —— 收起这一下必须由某层 view 收事件，
     * 抓到的整屏候选就是它。假设「它只在展开时显」，那就是今天第一个事件级判据。
     * 先只观测：显/隐 + 尺寸 + alpha + 每次变化带时刻，等设备上对一两次开合再决定要不要驱动让位。
     */
    @Volatile private var touchVis = false
    @Volatile private var touchW = -1
    @Volatile private var touchH = -1
    @Volatile private var touchAlpha = 1f
    @Volatile private var touchClickable = false
    @Volatile private var touchEnabled = false
    @Volatile private var touchShown = false
    /** 最后一次扫到它的墙钟（显示用） */
    @Volatile private var touchWall = 0L
    /** 最后一次扫到它的 uptime（判新鲜用，别拿来格式化） */
    @Volatile private var touchUpAt = 0L
    /** 触摸事件计数：它只在展开时收事件的话，这个数就是开合信号 */
    @Volatile private var touchEvents = 0
    @Volatile private var touchLastEvent = "无"
    @Volatile private var touchHooked = false
    @Volatile private var touchHookNote = ""
    private var touchSig = ""
    private var touchView: java.lang.ref.WeakReference<View>? = null
    /**
     * ty2005 那扇卡窗的可视底（y + 高），没有就 0。
     *
     * 为什么单独开一条：通知会每秒撤了重发、还能整段断 6 秒（21:14 实测），
     * 但卡片此时明明还在屏上。窗口在不在，比通知在不在硬得多。
     * 小卡 395x119 底 312、导航提示 880x182 底 375，都在 240 以上，好和杂窗分开。
     */
    /** 当前进程名（诊断里用来分清是哪个探针报的） */
    private fun procTag(): String = runCatching {
        val cls = Class.forName("android.app.ActivityThread")
        val m = cls.getDeclaredMethod("currentProcessName").apply { isAccessible = true }
        (m.invoke(null) as? String).orEmpty().substringAfterLast(':')
    }.getOrNull().orEmpty().ifEmpty { "?" }

    fun card2005Bottom(): Int = runCatching {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val inst = cls.getMethod("getInstance").invoke(null)
        val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
        val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val views = fv.get(inst) as ArrayList<View>
        @Suppress("UNCHECKED_CAST")
        val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
        var best = 0
        for (i in views.indices) {
            val v = views[i] ?: continue
            if (!v.isAttachedToWindow || v.width <= 0 || v.height < 80) continue
            if ((ps.getOrNull(i)?.type ?: 0) != 2005) continue
            val b = (ps.getOrNull(i)?.y ?: 0) + v.height
            if (b > best) best = b
        }
        best
    }.getOrDefault(0)

    // ── 视层：SystemUI 进程里所有窗口的类型/尺寸，直接从 WindowManagerGlobal 摊开。
    // 实况卡在状态栏那颗胶囊上原地变成大卡，状态栏并不下拉，所以必须看「哪个窗口变了」，
    // 不能再靠视图树里找某个子 View。
    private fun winSig(): String = runCatching {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val inst = cls.getMethod("getInstance").invoke(null)
        val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
        val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val views = fv.get(inst) as ArrayList<View>
        @Suppress("UNCHECKED_CAST")
        val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
        // 以前这里取前 9 扇就 break：实况卡那扇（ty2005）常常排在第 10 位，
        // 于是 18:15 那张卡明明在屏，「卡窗/视层」里一条都没有。现在按类型排序、
        // 2000/2005 优先，整体放宽到 14 扇，保证卡片那扇一定在名单里。
        val rows = ArrayList<Pair<Int, String>>()
        for (i in views.indices) {
            val v = views[i] ?: continue
            if (!v.isAttachedToWindow || v.width <= 0) continue
            val ty = ps.getOrNull(i)?.type ?: 0
            val b = StringBuilder()
            b.append(ty).append(':').append(v.width).append('x').append(v.height)
            val px = ps.getOrNull(i)?.x ?: 0
            val py = ps.getOrNull(i)?.y ?: 0
            if (px != 0 || py != 0) b.append('@').append(px).append(',').append(py)
            val cn = v.javaClass.simpleName
            if (cn.isNotEmpty() && cn.length <= 40) b.append('(').append(cn).append(')')
            rows.add(ty to b.toString())
        }
        rows.sortBy { if (it.first == 2000 || it.first == 2005) it.first - 10000 else it.first }
        val sb = StringBuilder()
        for ((_, s) in rows.take(14)) {
            if (sb.isNotEmpty()) sb.append(" / ")
            sb.append(s)
        }
        if (sb.isEmpty()) "无" else sb.toString()
    }.getOrElse { "读不到(${it.javaClass.simpleName})" }

    @Volatile private var cardWinBottomPx = 0

    /** 把卡窗底边直接推给 App：这条是同帧的，比 App 自己猜快得多 */
    private fun pushCardWin() {
        val c = appCtx ?: Hooks.currentApplication()?.also { appCtx = it } ?: return
        runCatching {
            val b = android.os.Bundle().apply {
                putInt("bottom", cardWinBottomPx)
                // 卡片在状态栏窗里那个够高的子 View 的高度（1 行时 495）。两张实况叠两行时
                // 它会不会长高，是「卡片底能不能跟着长」的唯一依据，一并回传。
                putInt("hgt", if (barChildH >= 300) barChildH
                       else if (cardTy == 2000 && cardH >= 300) cardH else 0)
                putString("role", "cardwin")
                putString("note", "窗口表：实况卡浮层")
            }
            c.contentResolver.call(CapsuleClockProvider.URI, "probe_state", null, b)
        }
    }

    /** 卡窗候选：飞出去那张实况卡如果是独立浮层，尺寸会明显不是全屏、也不是状态栏那 84 */
    private fun cardWinSig(): String = runCatching {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val inst = cls.getMethod("getInstance").invoke(null)
        val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
        val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val views = fv.get(inst) as ArrayList<View>
        @Suppress("UNCHECKED_CAST")
        val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
        for (i in views.indices) {
            val v = views[i] ?: continue
            if (!v.isAttachedToWindow || v.width <= 0) continue
            val w = v.width; val h = v.height
            if (w < 600 || h < 100 || h > 700) continue
            val ty = ps.getOrNull(i)?.type ?: 0
            if (ty != 2005) continue
            val y = ps.getOrNull(i)?.y ?: 0
            // 窗口坐标和肉眼看到的卡片不是同一个原点：15:36 截图量得可见卡占 126..338，
            // 而窗口报的是 193..375，底边差 37px。按可见底边算，capsule 才不会被多推一截。
            cardWinBottomPx = (y + h - 37).coerceAtLeast(0)
            return@runCatching ty.toString() + ":" + w + "x" + h + "@" + y + " 底=" + (y + h)
        }
        cardWinBottomPx = 0
        "无"
    }.getOrElse { "读不到" }

    private val winTrace = ArrayList<String>()
    private fun noteWin(s: String) {
        synchronized(winTrace) {
            winTrace.add(fmt.format(java.util.Date()) + " " + s)
            while (winTrace.size > 14) winTrace.removeAt(0)
        }
    }

    private fun winTraceText(): String = synchronized(winTrace) {
        if (winTrace.isEmpty()) "无" else winTrace.joinToString(" › ")
    }

    // ── 实况时段：起点认状态栏窗 ty2000 长高（84→495），终点认触摸层收到的那一下点击 ──
    /** 点击候选：只有「之后卡片真的降回去」才算收起时刻 */
    @Volatile private var pendingDownAt = 0L
    @Volatile private var pendingDownMs = 0L
    /** 高窗（状态栏窗里那个 495 高的子 View）的取值变化史：两张实况时看它有没有变高 */
    private val tallLog = ArrayList<String>()
    private var tallShown = -1

    private fun noteTall(h: Int) {
        if (h == tallShown) return
        tallShown = h
        synchronized(tallLog) {
            tallLog.add(fmt.format(java.util.Date()) + " 高窗=$h")
            while (tallLog.size > 6) tallLog.removeAt(0)
        }
        // 高窗 84↔495 就是卡片在不在屏，必须当场回传：等窗表签名变才推会晚一整拍，
        // 让位就跟着卡片慢半秒，收起时胶囊还赖在下面。
        runCatching { pushCardWin() }
    }

    fun tallText(): String = synchronized(tallLog) {
        if (tallLog.isEmpty()) "无" else tallLog.joinToString(" › ")
    }

    private val spanLog = ArrayList<String>()
    @Volatile private var cardUpAt = 0L
    @Volatile private var cardUpH = 0

    private fun noteSpan(s: String) {
        synchronized(spanLog) {
            spanLog.add(fmt.format(java.util.Date()) + " " + s)
            while (spanLog.size > 6) spanLog.removeAt(0)
        }
    }

    private fun spanText(): String = synchronized(spanLog) {
        if (spanLog.isEmpty()) "无" else spanLog.joinToString(" › ")
    }

    /** 状态栏那扇窗（ty2000）当前高度：卡片常驻在它里面，展开时 84→495 */
    private fun barWinHeight(): Int = runCatching {
        val cls = Class.forName("android.view.WindowManagerGlobal")
        val inst = cls.getMethod("getInstance").invoke(null)
        val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
        val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val views = fv.get(inst) as ArrayList<View>
        @Suppress("UNCHECKED_CAST")
        val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
        for (i in views.indices) {
            val v = views[i] ?: continue
            if (!v.isAttachedToWindow) continue
            if ((ps.getOrNull(i)?.type ?: 0) == 2000) return@runCatching v.height
        }
        0
    }.getOrDefault(0)

    /** 状态栏窗(ty2000)里最高的子 View 高度，窗口表直读，绕开会乱锁的选择器 */
    @Volatile private var barChildH = 0

    /** ty2000 那扇窗的根：摊开它的子树，才知道卡片到底画在哪一层 */
    @Volatile private var barRootRef: java.lang.ref.WeakReference<View>? = null
    /** 状态栏窗里最高那只容器的子树（类名#id[宽x高]），自动刷，只观测不参与判断 */
    @Volatile private var barTree = ""
    private var barTreeAt = 0L
    private var lastBarChildH = -1
    /**
     * 实况树历史：手点「抓一帧」时人必须已经退出展开态（按钮在我们自己的页面里），
     * 所以展开态永远抓不到。改成这里自己记：形态一变就留一条，最多 4 条。
     */
    private val treeHist = ArrayList<String>()
    private var lastTreeSig = ""

    private fun idNameOf(v: View): String = runCatching {
        if (v.id == View.NO_ID) "-"
        else v.resources.getResourceName(v.id).substringAfterLast(':').substringAfterLast('/')
    }.getOrNull() ?: "-"

    private fun dumpKids(p: ViewGroup, depth: Int, sb: StringBuilder) {
        for (i in 0 until p.childCount) {
            val c = p.getChildAt(i) ?: continue
            if (sb.length > 620) return
            sb.append(c.javaClass.simpleName).append("#").append(idNameOf(c))
                .append("[").append(c.width).append("x").append(c.height)
                .append(if (c.isShown) " 显]" else " 隐]")
            if (depth > 1 && c is ViewGroup && c.childCount > 0) {
                sb.append("{")
                dumpKids(c, depth - 1, sb)
                sb.append("}")
            }
            if (i < p.childCount - 1) sb.append(" ")
        }
    }

    /**
     * 自动记「实况树」：状态栏窗里最高的那只是谁、里面装了谁。
     * 18:36 抓帧显示那只是个无 id 的 495 高 FrameLayout，里面到底是不是大卡没人知道——
     * 这里每次刷新都摊开它三层，卡片一出现就能看见它的类名和 id，不用手点「抓一帧」。
     */
    private fun dumpBarTree() {
        val r = barRootRef?.get() ?: return
        // 不再挑「盒子」或「最高」：状态栏窗的直接子节点全列出来，谁在里面一眼看到。
        // 前几版只展开两只候选，卡片要是挂在第三个分支就永远看不见。
        val sb = StringBuilder()
        sb.append("窗").append(r.width).append("x").append(r.height).append("{")
        if (r is ViewGroup) {
            for (i in 0 until r.childCount) {
                val c = r.getChildAt(i) ?: continue
                if (sb.length > 900) {
                    sb.append("…")
                    break
                }
                sb.append(brief2(c))
                if (c is ViewGroup && c.childCount > 0) {
                    sb.append("{")
                    dumpKids(c, 2, sb)
                    sb.append("}")
                }
                if (i < r.childCount - 1) sb.append(" ")
            }
        }
        sb.append("}")
        val txt = sb.toString()
        // 形态一变就留档：展开那几秒的树就靠这几条活下来，人退出以后再回来看
        if (txt != lastTreeSig) {
            lastTreeSig = txt
            synchronized(treeHist) {
                treeHist.add(fmt.format(java.util.Date()) + " " + txt)
                while (treeHist.size > 8) treeHist.removeAt(0)
            }
        }
        barTree = txt
    }

    /** brief 的副本：这里要标出容器是不是显示中 */
    private fun brief2(v: View): String =
        v.javaClass.simpleName + "#" + idNameOf(v) +
            "[" + v.width + "x" + v.height + (if (v.isShown) " 显]" else " 隐]")

    private fun watchCardSpan() {
        // 起点不能盯窗口高度：那扇窗一直是 84，495 在它里面（ty2000 的一个 495 高子 View）。
        // 也不能走「最佳卡片候选」：那个选择器会锁到 FlymeOngoingFilterGroup(ty2040) 上，
        // 16:50:45 之后就再没报过 495，卡片明明在屏却被判成不在屏。
        // 直接从窗口表里取类型 2000 那扇窗最高的子 View。
        barChildH = synchronized(tallOf) {
            tallOf.values.filter { it[2] == 2000 }.maxOfOrNull { it[0] } ?: 0
        }
        // 顺手摊开状态栏窗的子树：谁在画卡片、画多高，直接看这一行。
        // 高度一变立刻记（卡片进出就那几帧），其余每 500ms 记一次。
        val nowT = android.os.SystemClock.uptimeMillis()
        if (barChildH != lastBarChildH) {
            lastBarChildH = barChildH
            barTreeAt = nowT
            runCatching { dumpBarTree() }
        } else if (nowT - barTreeAt > 500L) {
            barTreeAt = nowT
            runCatching { dumpBarTree() }
        }
        // 卡窗每拍都刷一次，变了立刻回传：19:07 证明它才是卡片本体（880x182@193），
        // 以前只在「高窗变化」时推一次，那会儿窗还没建完，底边永远是 0，判据永远不生效。
        val cw0 = cardWinBottomPx
        runCatching { cardWinSig() }
        if (cardWinBottomPx != cw0) runCatching { pushCardWin() }
        val h = when {
            barChildH >= 300 -> barChildH
            cardTy == 2000 && cardH >= 300 -> cardH
            else -> 84
        }
        noteTall(h)
        if (h == cardUpH) return
        val old = cardUpH
        cardUpH = h
        val up = h in 200..1200
        val wasUp = old in 200..1200
        if (up && !wasUp) {
            cardUpAt = System.currentTimeMillis()
            pendingDownAt = 0L
            pendingDownMs = 0L
            noteSpan("卡片起 高窗=$old→$h top=$cardTop")
        } else if (!up && wasUp && cardUpAt > 0) {
            // 终点只认「卡片真的降回去」这一下，点击只是候选：
            // 16:24:41 那次 733ms 的 DOWN 后面根本没有收起（卡片一直活到 16:25:49），
            // 光凭 DOWN 会把时长砍成 0.7 秒。反过来 16:16 那对是 DOWN 后 428ms 真的收，
            // 那时要回报 DOWN 的时刻（用户点的就是它）。
            val now = System.currentTimeMillis()
            val pin = pendingDownAt
            if (pin > 0 && now - pin in 0..1500L) {
                val ms = pin - cardUpAt
                noteSpan("卡片止 高窗=$old→$h 共 ${ms}ms（点击确认 +${now - pin}ms）")
            } else {
                val ms = now - cardUpAt
                noteSpan("卡片止 高窗=$old→$h 共 ${ms}ms（无点击确认）")
            }
            cardUpAt = 0L
            pendingDownAt = 0L
            pendingDownMs = 0L
        }
    }

    private val cardWinLog = ArrayList<String>()
    private fun noteCardWin(s: String) {
        synchronized(cardWinLog) {
            cardWinLog.add(fmt.format(java.util.Date()) + " " + s)
            while (cardWinLog.size > 10) cardWinLog.removeAt(0)
        }
    }

    private fun cardWinText(): String = synchronized(cardWinLog) {
        if (cardWinLog.isEmpty()) "无" else cardWinLog.joinToString(" › ")
    }

    @Volatile private var lastCardWin = ""

    private fun captureWin() {
        // 触摸板的 isShown = 「展开态」：用户定的口径是
        // 展开就是实况通知在、收起就是实况通知没了，直接拿它当让位开关。
        runCatching { LiveReserve.onTouchShown(touchShown) }
        runCatching { watchCardSpan() }
        val cw = cardWinSig()
        if (cw != lastCardWin) {
            lastCardWin = cw
            noteCardWin("卡窗=" + cw + " 栏=" + lastBarH)
            runCatching { pushCardWin() }
        }
        val sig = "栏=$lastBarH 视层=" + winSig()
        synchronized(winTrace) {
            val lastPay = winTrace.lastOrNull()?.substringAfter(' ') ?: ""
            if (lastPay == sig) return
            winTrace.add(fmt.format(java.util.Date()) + " " + sig)
            while (winTrace.size > 20) winTrace.removeAt(0)
        }
    }

    /** 常驻 100ms 采一次，只记变化帧：卡片在哪个窗口、什么时候变高，都在这里 */
    private val recorder = object : Runnable {
        override fun run() {
            runCatching { captureWin() }
            mainHandler.postDelayed(this, 100L)
        }
    }

    private val touchLog = ArrayList<String>()
    private fun noteTouch(s: String) {
        synchronized(touchLog) {
            touchLog.add(fmt.format(java.util.Date()) + " " + s)
            while (touchLog.size > 8) touchLog.removeAt(0)
        }
    }
    private fun touchText(): String = synchronized(touchLog) {
        if (touchLog.isEmpty()) "无" else touchLog.joinToString(" › ")
    }
    private fun touchStateText(): String = when {
        touchUpAt <= 0L -> "未采"
        else -> (if (touchVis) "显" else "隐") + " ${touchW}x${touchH} a=" +
            "%.2f".format(touchAlpha) + " 点=${if (touchClickable) "是" else "否"}" +
            " 用=${if (touchEnabled) "是" else "否"}" + " 示=${if (touchShown) "是" else "否"}" +
            "@" + fmt.format(java.util.Date(touchWall))
    }

    /** 触摸层的 dispatchTouchEvent：只数事件和消费与否，不改行为 */
    private fun onTouchTap(p: HookParam) {
        val ev = p.args?.getOrNull(0) as? android.view.MotionEvent ?: return
        val act = when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> "DOWN"
            android.view.MotionEvent.ACTION_UP -> "UP"
            else -> return
        }
        runCatching { touchEvents++ }
        val consumed = (p.result as? Boolean) == true
        touchLastEvent = "$act 消费=$consumed " + fmt.format(java.util.Date())
        if (act == "UP") noteTouch("点击 消费=$consumed")
        // 只记候选，不直接判终点：点开卡片那一下的 DOWN 会晚于窗口出现（16:13 是 335ms、
        // 16:24 是 733ms），而卡片其实一直在。真正算数的是「DOWN 之后 1.5 秒内卡片降回 84」，
        // 那个收敛在 watchCardSpan 里核对，这里只留时间戳。
        if (act == "DOWN" && cardUpH >= 300 && cardUpAt > 0) {
            val now = System.currentTimeMillis()
            if (now - cardUpAt > 250L) {
                pendingDownAt = now
                pendingDownMs = now - cardUpAt
            }
        }
    }

    /** 展开/收起判定的紧凑时间线：诊断里一行看全，不用再翻被截断的事件段 */
    private val latchLog = ArrayList<String>()
    private fun noteLatch(s: String) {
        synchronized(latchLog) {
            latchLog.add(fmt.format(java.util.Date()) + " " + s)
            while (latchLog.size > 8) latchLog.removeAt(0)
        }
    }

    private fun latchText(): String = synchronized(latchLog) {
        if (latchLog.isEmpty()) "无" else latchLog.joinToString(" › ")
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /** 空闲心跳：静止时通知栏窗不重绘，preDraw 不触发就永远看不到「收起态」长什么样 */
    private val idleTicker = object : Runnable {
        override fun run() {
            val r = last2040?.get()
            if (r != null && r.isAttachedToWindow) {
                runCatching {
                    scanOf.remove(r)
                    scan(r, 2040)
                }
            }
            mainHandler.postDelayed(this, 3000L)
        }
    }

    private val poller = object : Runnable {
        override fun run() {
            val r = last2040?.get()
            if (r != null && r.isAttachedToWindow) {
                runCatching {
                    pollTicks++
                    scanOf.remove(r)
                    scan(r, 2040)
                }
            }
            // 展开期间一直轮询：收起动画只有 150ms，只靠 preDraw 会整段漏掉，
            // 漏掉就锁死在「展开」上不动（09:30 之后一直让位就是这么来的）。
            if (cardLatched) mainHandler.postDelayed(this, 100L)
        }
    }

    @Volatile
    private var cardSeenAt = 0L

    /** 候选「没有卡片」是从哪一刻开始连续的 */
    @Volatile
    private var zeroSince = 0L

    @Volatile
    private var lastSentBottom = Int.MIN_VALUE

    @Volatile
    private var lastSentAt = 0L

    /** 状态栏基线（px），用来算「没有卡片」时的底 */
    private val basePx: Int by lazy {
        runCatching {
            val id = android.content.res.Resources.getSystem()
                .getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) android.content.res.Resources.getSystem().getDimensionPixelSize(id) else 84
        }.getOrDefault(84)
    }

    /** 缓存下来的 Application（publish 用，见 publish 里的注释） */
    @Volatile
    private var appCtx: android.content.Context? = null

    /**
     * 专用发送线程：心跳以前也丢在 [sender] 里，而 [sender] 是单线程，
     * 心跳那个 `while(true)` 一占上，后面所有 publish 的 sender.execute 就全排在它屁股后面永不执行 ——
     * Aicy 进程连 hello 都没发出来（诊断一直「卡片进程探针：没装载」就是这个）。
     * 现在心跳走自己的线程，发送走这条独立线程，互不挤。
     */
    private val poster = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "capsule-probe-post").apply { isDaemon = true }
    }

    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "live-card-probe").apply { isDaemon = true }
    }

    /** Flyme 实况卡片所在的窗类型 */
    private const val CARD_TY = 2038

    /** 本进程的角色：bar = SystemUI；card = 画卡片那个进程（Aicy 建议） */
    private var role = "bar"

    fun install(cl: ClassLoader, roleName: String = "bar") {
        Hooks.log("卡片探针[$roleName]：install 进入 installed=$installed flyme=${RomCompat.isFlyme}")
        if (installed) return
        // 只用得上 Flyme：实况卡片是 Flyme 的窗（ty2038）。别的 ROM 上挂了也是空转。
        if (!RomCompat.isFlyme) {
            Hooks.log("卡片探针：非 Flyme，跳过")
            return
        }
        role = roleName
        val hostCls = Hooks.findClass("android.view.SurfaceControlViewHost", cl)
        if (hostCls == null) {
            Hooks.log("卡片探针：找不到 SurfaceControlViewHost")
            return
        }
        installed = true
        hookCount = Hooks.hookAll(hostCls, "setView") { p -> onSetView(p) }
        Hooks.hookAll(hostCls, "release") { p -> onRelease(p) }
        val txCls = Hooks.findClass("android.view.SurfaceControl\$Transaction", cl)
        if (txCls != null) {
            hookCount += Hooks.hookAll(txCls, "setWindowCrop") { p -> onCrop(p.args) }
        }
        val vri = Hooks.findClass("android.view.ViewRootImpl", cl)
        if (vri != null) {
            hookCount += Hooks.hookAll(vri, "setView") { p -> onRootSet(p.args) }
            // 无障碍看到的是「窗口 bounds」（展开时 84→117），我们的 root.height 一直是 84：
            // 窗框长高、视图没长。只能从 ViewRootImpl#setFrame 拿真实窗框。
            hookCount += Hooks.hookAll(vri, "setFrame") { p -> onFrame(p) }
        }
        Hooks.log("卡片探针[$role]：hooks=$hookCount（ViewRootImpl=${vri != null}）")
        runCatching { installTransientProbe(cl) }
            .onFailure { Hooks.log("Transient探针安装失败：${it.javaClass.simpleName} ${it.message}") }
        mainHandler.postDelayed(steadyScan, 400L)
        mainHandler.postDelayed(idleTicker, 3000L)
        mainHandler.postDelayed(recorder, 500L)
        if (role == "card") {
            startCardHeartbeat()
            sendHello()
        }
    }

    /**
     * dev-1338：只读取证 SystemUI transient bar（沉浸游戏第一下从顶边唤出状态栏）。
     * 本版只写 Host/Transient，不参与 shade/sb/top/rootPeek 判定；Flyme 若改类名/签名也不能影响主探针。
     */
    private fun installTransientProbe(cl: ClassLoader) {
        val q = Hooks.findClass("com.android.systemui.statusbar.CommandQueue", cl)
        if (q == null) {
            Hooks.log("Transient探针：未找到 CommandQueue")
            return
        }
        val showCount = Hooks.hookAll(q, "showTransient") { p ->
            logTransient("show", p.args)
        }
        val abortCount = Hooks.hookAll(q, "abortTransient") { p ->
            logTransient("abort", p.args)
        }
        Hooks.log("Transient探针：show=$showCount abort=$abortCount")
    }

    // dev-1339：showTransient(statusBars) 序号；主 SystemUI 递增后随 role=row 立即推给 App。
    @Volatile
    private var transientSbSeq = 0L

    // dev-1341：宿主进程代次。SystemUI 进程重启后 transientSbSeq 会从 0 重数，
    // App 侧必须靠代次变化重置上一轮序号，否则新序号会被当成旧序号丢弃。
    private val transientSbGen: Long = runCatching {
        (android.os.Process.myPid().toLong() shl 32) or
            (android.os.SystemClock.elapsedRealtime() and 0xFFFFFFFFL)
    }.getOrDefault(0L)

    @Volatile
    private var transientLastPushAt = 0L

    private fun logTransient(action: String, args: Array<Any?>?) {
        val displayId = args?.getOrNull(0)?.toString() ?: "-"
        val typeArg = args?.getOrNull(1)
        val typeText = when (typeArg) {
            is Int -> "0x${Integer.toHexString(typeArg)}"
            is IntArray -> typeArg.joinToString("|") { "0x${Integer.toHexString(it)}" }
            else -> typeArg?.toString() ?: "-"
        }
        val sbMask = runCatching { android.view.WindowInsets.Type.statusBars() }.getOrDefault(0)
        val hasStatusBar = when (typeArg) {
            is Int -> sbMask != 0 && (typeArg and sbMask) != 0
            is IntArray -> sbMask != 0 && typeArg.any { (it and sbMask) != 0 }
            else -> false
        }
        PullDiag.event(
            "Host", "Transient",
            "$action d=$displayId types=$typeText sb=${if (hasStatusBar) 1 else 0}",
            dedupeMs = 120L,
            key = "transient:$action:$typeText:$hasStatusBar"
        )
        // dev-1339：只把主屏的 showTransient(statusBars) 计为一次新的“轻拉状态栏”沿。
        if (action == "show" && hasStatusBar && displayId == "0" && role == "bar") {
            val now = android.os.SystemClock.uptimeMillis()
            var seq = 0L
            synchronized(this) {
                if (transientLastPushAt == 0L || now - transientLastPushAt >= 300L) {
                    transientLastPushAt = now
                    transientSbSeq++
                    seq = transientSbSeq
                }
            }
            if (seq > 0L) {
                val pushSeq = seq
                mainHandler.post {
                    runCatching { pushRow() }
                    PullDiag.event(
                        "Host", "TransientEdge",
                        "push gen=$transientSbGen seq=$pushSeq",
                        dedupeMs = 100L,
                        key = "trPush:$transientSbGen:$pushSeq"
                    )
                }
            }
        }
    }

    /**
     * 装载回执：诊断里要能分清「Aicy 进程压根没装」和「装上了但没找到卡」。
     * 以前两种情况都显示「还没回」，等于白跑一轮。
     */
    private fun sendHello() {
        val ctx = appCtx ?: Hooks.currentApplication()?.also { appCtx = it }
        if (ctx == null) {
            Hooks.log("卡片探针[$role]：hello 放弃，ctx=null（Application 还没起来）")
            return
        }
        Hooks.log("卡片探针[$role]：hello 发出 ctx=$ctx")
        poster.execute {
            runCatching {
                val b = android.os.Bundle().apply {
                    putInt("bottom", -1)
                    putString("role", "card_hello")
                }
                ctx.contentResolver.call(CapsuleClockProvider.URI, "probe_state", null, b)
            }
        }
    }

    /**
     * 卡片进程（Aicy）里的心跳。
     *
     * SystemUI 那边靠状态栏窗每帧发心跳；这个进程没有状态栏窗，卡收起后没人再发，
     * App 会一直停在最后一个高度上。这里每 500ms 发一次当前值，800ms 没再量到卡就归零。
     */
    private var frameLogs = 0

    /** 实况胶囊那颗 View（卡片就是它原地展开出来的），量它的屏幕坐标最直接 */
    private var livePill = java.lang.ref.WeakReference<View>(null)
    @Volatile private var pillDesc = "未采"
    @Volatile private var pillBottom = 0
    @Volatile private var tallKidText = "未采"
    @Volatile private var ongoingDesc = "未采"
    private var setViewLogs = 0
    private var postOk = 0
    private var postFails = 0

    private fun startCardHeartbeat() {
        Hooks.log("卡片探针[$role]：心跳线程启动")
        Thread({
            while (true) {
                runCatching { Thread.sleep(500L) }
                runCatching {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (frameCardAt == 0L || now - frameCardAt > 800L) {
                        cardBottomMeasured = 0
                    }
                    publish(cardBottomMeasured)
                }
            }
        }, "capsule-probe-card-hb").apply { isDaemon = true }.start()
    }

    private fun onCrop(args: Array<Any?>?) {
        val r = args?.getOrNull(1) as? android.graphics.Rect ?: return
        val w = r.width()
        val h = r.height()
        if (w <= 0 || h <= 0) return
        val screen = runCatching {
            android.content.res.Resources.getSystem().displayMetrics.widthPixels
        }.getOrDefault(0)
        if (screen <= 0 || w < screen * 0.9f) return
        if (h < 40 || h > 800) return
        if (h == lastCropH) return
        lastCropH = h
        cropHits++
        note("crop ${w}x$h")
    }

    /**
     * `SurfaceControlViewHost#setView`：Flyme 的实况卡就是从这里建的。
     *
     * 无障碍那条早就说过：卡片和状态栏在同一个窗口里（栏高 84→117 + 树里出现正文），
     * 不是另开一扇 ty2038。它确实没有独立窗 —— 是嵌在状态栏窗里的子 surface。
     * 探针以前只 hook 这个方法记个计数，从来没量过它，所以永远看不到卡。
     *
     * 判据：宽度通栏（≥90% 屏宽）、高度 60..400 的 setView 就是卡片。
     * 卡在 = 按「基线 + 78dp 一条」发布卡底；宿主 release / 视图摘下 = 卡走。
     */
    private fun onSetView(p: HookParam) {
        setViewCalls++
        val args = p.args
        val v = args?.getOrNull(0) as? View ?: return
        val w = (args.getOrNull(1) as? Int) ?: 0
        val h = (args.getOrNull(2) as? Int) ?: 0
        val dm = v.resources.displayMetrics
        if (screenW <= 0) screenW = dm.widthPixels
        val name = "${v.javaClass.simpleName} ${w}x$h"
        lastSetView = name
        note("setView $name")
        // Aicy 进程里 setView 一次都没在诊断里出现过，先不打任何过滤，原样记下来看看有没有
        if (role == "card" && setViewLogs < 20) {
            setViewLogs++
            Hooks.log("卡片探针[card]：setView ${v.javaClass.name} w=$w h=$h screen=$screenW")
        }
        val minRatio = if (role == "card") 0.55f else 0.9f
        if (w >= screenW * minRatio && h in 60..600) {
            // 通栏、一条实况的高度：认成卡片
            val host = p.thisObject
            cardSeenAt = android.os.SystemClock.uptimeMillis()
            if (host != null && cardHosts.add(host)) cardHostCount++
            // 卡片内容顶在 base+14dp，所以卡底 = base + 14dp + 内容高。
            // 以前固定按 78dp 算，量出来永远差三十几像素；现在直接用 setView 给的真高。
            lastCardH = h
            stage(basePx + (14 * dm.density).toInt() + h)
            runCatching {
                v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) {
                        if (host != null && cardHosts.remove(host)) {
                            cardHostCount = (cardHostCount - 1).coerceAtLeast(0)
                            if (cardHostCount == 0) stage(0)
                        }
                    }
                })
            }
        }
        if (!watched.add(v)) return
        runCatching {
            v.addOnLayoutChangeListener { view, l, t, r, b, ol, ot, or, ob ->
                val nw = r - l
                val nh = b - t
                if (nw == or - ol && nh == ob - ot) return@addOnLayoutChangeListener
                note("layout ${view.javaClass.simpleName} ${nw}x$nh")
            }
        }
    }

    /** SurfaceControlViewHost 释放：卡片关掉的那一下，比等栏高回落快 */
    private fun onRelease(p: HookParam) {
        note("release")
        val host = p.thisObject ?: return
        if (cardHosts.remove(host)) {
            cardHostCount = (cardHostCount - 1).coerceAtLeast(0)
            if (cardHostCount == 0) stage(0)
        }
    }

    /**
     * `ViewRootImpl#setFrame`：窗口的真实框。
     *
     * 无障碍量到的「状态栏窗 84→117」就是这里，root.height 不会变。
     * 同一条回调也能看到卡片窗自己的框（贴在顶上、通栏、底边在基线+40dp..+220dp）——
     * 不管它 ty 是 2038、2040 还是 -1，只要有窗框就能量。
     */
    private fun onFrame(p: HookParam) {
        val args = p.args ?: return
        if (args.size < 4) return
        val l = args[0] as? Int ?: return
        val t = args[1] as? Int ?: return
        val r = args[2] as? Int ?: return
        val b = args[3] as? Int ?: return
        val w = r - l
        val h = b - t
        if (w <= 0 || h <= 0) return
        val root = runCatching {
            p.thisObject?.javaClass?.getMethod("getView")?.invoke(p.thisObject) as? View
        }.getOrNull() ?: return
        if (ownViews.contains(root)) return
        // Aicy 进程里先把每个窗框原样吐出来：卡片到底长什么样、有没有 ty 都还不知道，
        // 以前直接在 `tyOf[root] ?: return` 这里被吞掉，所以 bottom 永远是 0。
        val tyR = tyOf[root]
        if (role == "card" && frameLogs < 40) {
            frameLogs++
            Hooks.log("卡片探针[card]：frame ty=$tyR l=$l t=$t r=$r b=$b w=$w h=$h cls=${root.javaClass.simpleName}")
        }
        if (role != "card") {
            val ty = tyR ?: return
            val screen0 = screenW
            if (screen0 <= 0) return
            if (w < screen0 * 0.9f) return
        }
        val ty = tyR ?: -1
        val screen = screenW
        if (screen <= 0) return
        // Aicy 那张卡是它自己的浮窗（窗口名 com.meizu.suggestion_floatball，实测宽 880/1080=0.81），
        // 不是通栏；role=card 的进程里放宽到 0.6，其余进程照旧 0.9。
        val minRatio = if (role == "card") 0.6f else 0.9f
        if (w < screen * minRatio) return
        val dm = root.resources.displayMetrics
        val base = basePx
        val now = android.os.SystemClock.uptimeMillis()
        if (ty == 2000) {
            barFrameH = h
            val growMin = (8 * dm.density).toInt()
            val growMax = (120 * dm.density).toInt()
            if (h in (base + growMin)..(base + growMax)) {
                barBottomPx = base + (78 * dm.density).toInt()
                barBottomAt = now
                stage(barBottomPx)
            }
            return
        }
        // 卡片窗：贴顶、通栏、高度一两条实况、底边压过基线 40dp 以上
        val topMax = base + (120 * dm.density).toInt()
        val bottomMin = base + (40 * dm.density).toInt()
        val bottomMax = base + (220 * dm.density).toInt()
        // card 进程里 ty 拿不到（SurfaceControlViewHost 那条路不经过 WindowManagerGlobal），
        // 用几何自证：贴顶、宽度够、高度像一两行卡。
        if (role == "card" && (ty < 0)) {
            if (t in 0..topMax && h in 80..420 && w >= (screen * 0.6f)) {
                frameCardBottom = b
                frameCardAt = now
                frameCardRoot = java.lang.ref.WeakReference(root)
                if (frameLogs < 60) {
                    frameLogs++
                    Hooks.log("卡片探针[card]：认到卡 b=$b h=$h w=$w")
                }
                stage(b)
            }
            return
        }
        if (t in 0..topMax && h in 60..400 && b in bottomMin..bottomMax) {
            frameCardBottom = b
            frameCardAt = now
            frameCardRoot = java.lang.ref.WeakReference(root)
            stage(b)
        }
    }

    /** 没有任何卡片信号（SCVH 宿主 / 卡窗框 / 栏高脉冲）连续 800ms，才认收起 */
    private fun maybeZero(now: Long) {
        val cr = frameCardRoot?.get()
        val cardAlive = cr != null && cr.isAttachedToWindow && cr.isShown && frameCardBottom > 0
        if (cardAlive) {
            frameCardAt = now
            return
        }
        val cardFresh = frameCardAt > 0 && now - frameCardAt < 800L
        val barFresh = barBottomAt > 0 && now - barBottomAt < 800L
        if (cardHostCount <= 0 && !cardFresh && !barFresh) stage(0)
    }

    // ── 窗口根视图 ─────────────────────────────────────────────────────────

    private fun onRootSet(args: Array<Any?>?) {
        val root = args?.getOrNull(0) as? View ?: return
        val lp = args?.getOrNull(1) as? android.view.WindowManager.LayoutParams
        rootCalls++
        if (screenW <= 0) {
            screenW = runCatching { root.resources.displayMetrics.widthPixels }.getOrDefault(0)
        }
        val ty = lp?.type ?: -1
        // 自家窗一律不量：宿主大胶囊的承接窗（HostRowWindow）是 type=2038、
        // 1080 通栏、贴顶，和 Flyme 实况卡片的几何一模一样（见 HostRowWindow 的 title 注释）。
        // 探针以前不看 title，把它当卡片量：让位推下去 → 它跟着下去 → 量到底边变大/超出 top 上限归零
        // → 胶囊弹回 → 再被命中，形成自激振荡，这正是 dev-509 打开探针驱动后才出现的抖动。
        // 无障碍那条早就靠 title 排除了自家窗（LiveWindowA11yService），探针这边漏了。
        val winTitle = runCatching { lp?.title?.toString().orEmpty() }.getOrDefault("")
        if (winTitle.contains("bubblecapsule", ignoreCase = true)) {
            ownViews.add(root)
            if (ownRoots.add(winTitle)) note("自家窗跳过 $winTitle ty=$ty")
            return
        }
        tyOf[root] = ty
        if (!roots.add(root)) return
        runCatching {
            root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    runCatching { scan(root, ty) }
                    return true
                }
            })
        }
    }

    /**
     * 直接量「实况胶囊」那颗 View 的屏幕坐标。
     *
     * 20:16:38 的抓窗给了决定性的一拍：状态栏窗从 1080x84 张成 1080x2400，下一秒缩回。
     * 卡片没有自己的窗（整段 20 秒只有 5 扇常驻窗），它是**状态栏窗里那棵视图树原地长大**的
     * —— 也就是那颗「导航中」胶囊被点开、撑成卡片。所以卡底 = 这颗 View 的底边，不用再找窗。
     *
     * 收起来时它只有 84 高（还在状态栏里，不遮任何东西），这时不算卡片。
     */
    private fun measureLivePill(root: View) {
        val v = livePill.get()?.takeIf { it.isAttachedToWindow }
            ?: findByIdName(root, "live_notification_view_display")?.also { livePill = java.lang.ref.WeakReference(it) }
        if (v == null) {
            pillDesc = "无"
            pillBottom = 0
            return
        }
        // 顺便把状态栏树里「高过 100 且贴顶」的子视图全列出来：
        // 卡片就在这几只里面，谁高过 100 谁可疑，不用猜 id。
        runCatching { tallyKid(root) }
        runCatching { tallKidText = tallKids(root) }
        runCatching { dump495(root) }
        runCatching { scanCardViews() }
        runCatching { scanShadeRow() }
        runCatching { snapshotCardState() }
        runCatching { scanTopTexts() }
        if (root.height > 90) runCatching { startBurst(root) }
        val pos = IntArray(2)
        runCatching { v.getLocationOnScreen(pos) }
        if (v.isShown && v.width > 0) {
            pillCx = pos[0] + v.width / 2
            pillCy = pos[1] + v.height / 2
        }
        val b = pos[1] + v.height
        pillDesc = "${v.width}x${v.height}@${pos[0]},${pos[1]} 底=$b 显=${v.isShown}"
        pillBottom = b
        // 只认「长大并伸到状态栏下面」的那态；84 高的胶囊态不让位
        if (v.isShown && v.height >= 100 && b > basePx + 30) {
            stage(b)
        }
    }

    /**
     * 量 `FlymeOngoingFilterGroup` 的屏幕底边。
     *
     * 20:35 的诊断里它一直在：`卡=ty2040 220@0(FlymeOngoingFilterGroup)`，220 高 ——
     * 正好是两行导航卡的高度。SCVH 那条路四个进程都证明没建过，所以卡片就是这组
     * 普通视图（Ongoing 区），只是以前只看它的「可见性」被否掉，从来没量过它的坐标。
     */
    private fun measureOngoingGroup(root: View) {
        val v = findGroupByClass(root, "FlymeOngoingFilterGroup", 0) ?: run {
            ongoingDesc = "无"
            return
        }
        val pos = IntArray(2)
        runCatching { v.getLocationOnScreen(pos) }
        val b = pos[1] + v.height
        ongoingDesc = "${v.width}x${v.height}@${pos[1]} 底=$b 显=${v.isShown}"
        if (v.isShown && v.height >= 90) stage(b)
    }

    private fun findGroupByClass(v: View, key: String, depth: Int): View? {
        if (v.javaClass.simpleName.contains(key)) return v
        if (depth > 12 || v !is ViewGroup) return null
        for (i in 0 until v.childCount) {
            val c = v.getChildAt(i) ?: continue
            findGroupByClass(c, key, depth + 1)?.let { return it }
        }
        return null
    }

    /** 状态栏树里高度 ≥100、顶部在屏上半部分的子视图，最多列 3 只 */
    /** 495 容器子树：卡在屏时到底是它下面哪一层显形，只有摊开看才知道 */
    @Volatile
    private var sub495 = "没扫"

    private var last495Sig = ""

    private val sub495Hist = ArrayList<String>(4)

    fun sub495HistText(): String = synchronized(sub495Hist) {
        if (sub495Hist.isEmpty()) "无（这段没出现过有内容的卡）" else sub495Hist.joinToString(" › ")
    }

    /** 全窗口扫出来的「疑似卡片」：显 + 接近满宽 + 高 90~420 + 贴顶 */
    @Volatile
    private var cardViews = "没扫"

    private val cardHist = ArrayList<String>(4)
    private var lastCardSig = ""

    fun cardHistText(): String = synchronized(cardHist) {
        if (cardHist.isEmpty()) "无（这段没扫到过候选）" else cardHist.joinToString(" › ")
    }

    /** 自己的面板/花：不剔掉的话它永远占着候选第一位，把真卡挤出去 */
    private val SELF_CLASSES = setOf(
        "HostBigMessageRow", "RowContent", "HostBigCapsule", "BigCapsuleView",
        "FlowerView", "IslandView", "GlassPlate", "RowMotion", "CapsuleRow"
    )

    /** 屏幕上部的文字：卡片上「实况 1/1」「沿道路」这类字，是内容级证据 */
    @Volatile
    private var topTexts = "没扫"

    private val topTextHist = ArrayList<String>(4)
    private var lastTopSig = ""

    fun topTextHistText(): String = synchronized(topTextHist) {
        if (topTextHist.isEmpty()) "无" else topTextHist.joinToString(" › ")
    }

    /**
     * 屏幕上那块白卡到底是谁：不再猜容器，直接把 SystemUI 所有窗口的视图树扫一遍，
     * 只留下「显形 + 宽 700~1080 + 高 90~420 + 顶在 60..520」的视图。
     * 这类尺寸在状态栏一带只可能是实况卡，量到它就量到了卡底。
     */
    private fun scanCardViews() {
        val sb = StringBuilder()
        runCatching {
            val inst = WmReflect.instance ?: return@runCatching
            val fv = WmReflect.viewsField ?: return@runCatching
            val fp = WmReflect.paramsField ?: return@runCatching
            @Suppress("UNCHECKED_CAST")
            val views = fv.get(inst) as? ArrayList<View> ?: return@runCatching
            @Suppress("UNCHECKED_CAST")
            val ps = fp.get(inst) as? ArrayList<android.view.WindowManager.LayoutParams> ?: return@runCatching
            for (i in views.indices) {
                val root = views[i] ?: continue
                if (!root.isAttachedToWindow || root.width <= 0) continue
                val ty = ps.getOrNull(i)?.type ?: 0
                fun walk(v: View, d: Int) {
                    if (sb.length > 520 || d > 9) return
                    if (SELF_CLASSES.contains(v.javaClass.simpleName)) return
                    if (v.isShown && v.width in 700..1080 && v.height in 90..420) {
                        val p = IntArray(2)
                        if (runCatching { v.getLocationOnScreen(p) }.isSuccess && p[1] in 60..520) {
                            sb.append(ty).append(':').append(v.javaClass.simpleName).append('#')
                                .append(idNameOf(v)).append('[').append(v.width).append('x')
                                .append(v.height).append('@').append(p[0]).append(',').append(p[1])
                                .append(" 底=").append(p[1] + v.height).append("] ")
                            if (v is android.widget.TextView) {
                                val tx = v.text?.toString().orEmpty().replace(' ', '_')
                                if (tx.isNotEmpty()) sb.append("字=").append(tx.take(8)).append(' ')
                            }
                        }
                    }
                    if (v is ViewGroup) for (c in 0 until v.childCount) v.getChildAt(c)?.let { walk(it, d + 1) }
                }
                walk(root, 0)
            }
        }
        cardViews = if (sb.isEmpty()) "无" else sb.toString()
        if (cardViews != "无") {
            val sig = cardViews
            if (sig != lastCardSig) {
                lastCardSig = sig
                synchronized(cardHist) {
                    cardHist.add(fmt.format(java.util.Date()) + " " + cap(sig, 300))
                    while (cardHist.size > 4) cardHist.removeAt(0)
                }
            }
        }
    }

    /**
     * 通知行视角：已确认卡是 ExpandableNotificationRow（970x269@55,124 底=393），
     * 落在 type=2040（TYPE_NOTIFICATION_SHADE）那扇窗里。这里只回答三个问题：
     * 2040 窗本身多大、在屏什么位置、行是不是真的显形。
     */
    @Volatile
    private var shadeRow = "没扫"

    /** 当前在屏那张卡（ExpandableNotificationRow）的实测底边，0=没有 */
    @Volatile
    private var rowBottomNow = 0

    /** 最后一次真正看见行的时刻：刷新空档里靠它判断「是重建还是真收起了」 */
    @Volatile
    private var rowSeenAt = 0L

    /** 卡窗（ty2040）此刻是否在屏 */
    @Volatile
    private var shadeVisible = false

    /** dev-964：状态栏窗（ty2000）此刻是否可见（root 侧探针，全屏下拉状态栏条时亮） */
    @Volatile
    private var sbVisible = false

    /** 实况胶囊在屏幕上的中心：自动点开时用，别再写死坐标 */
    @Volatile
    private var pillCx = 0

    @Volatile
    private var pillCy = 0

    /** 状态栏窗里那个 495 容器内部，真实可见内容的最低边 —— 0 表示里面是空的 */
    @Volatile
    private var sub495Bottom = 0

    /** 卡片展开后的顶边：两种卡实测都是 124/125，动画起点会被钳到这里 */
    private val CARD_TOP_PX = 124

    /** 行消失后仍认这个底边多久：Flyme 实况通知每秒刷新一次，行会整个重建 */
    // 实况通知每秒重建一次，新行从 y=15 淡入。两行实况时重建空档实测 380ms
    // （00:36:49.852 行=无 → 50.234 又出现 @160,15），加上 400ms 采样间隔就是 780ms；
    // 600ms 必漏，让位史会每秒在 238/0 之间翻。900ms = 780 + 余量，是这套节奏的下限。
    private val ROW_KEEP_MS = 2000L

    /**
     * 行底单独推一条通道（role=row）。
     * 之前把 rowBottom 塞进 publish() 里，但 publish 只在卡片量测值变化时才发，
     * 状态栏这条路径根本不走它 —— 结果行量到了、数字永远送不到 App。
     */
    /** ty2000 那扇窗的 root.height：实况树里它卡在屏时是 2400，平时 84 */
    @Volatile
    private var barRootH = 0

    private fun pushRow() {
        if (role != "bar") return
        val ctx = appCtx ?: Hooks.currentApplication()?.also { appCtx = it } ?: return
        runCatching {
            val pushSig = "sb=$sbVisible shade=$shadeVisible barH=$barRootH row=$rowBottomNow"
            if (pushSig != lastPushSig) {
                lastPushSig = pushSig
                PullDiag.event(
                    "Host", "Push",
                    pushSig,
                    dedupeMs = 60L,
                    key = "push:$pushSig"
                )
            }
            val b = android.os.Bundle().apply {
                putString("role", "row")
                putInt("rowBottom", rowBottomNow)
                putInt("barH", barRootH)
                // 通知面板窗(ty2040)自己还在不在屏：副本重建时「在屏 行=无」，
                // 真收起时「不在屏 行=无」—— 这才是唯一能分清两者的信号。
                putBoolean("shadeVis", shadeVisible)
                // dev-964：状态栏窗可见（root 侧）——App 侧与 Insets 探针取 OR
                putBoolean("sbVis", sbVisible)
                // dev-1336：只读几何摘要，不参与 shade/sb/top 判定
                putString("geo2000", geo2000)
                putString("geo2040", geo2040)
                // dev-1337：状态栏内容链只读摘要，不参与判定
                putString("sbC", sbContent)
                // dev-1339：showTransient(statusBars) 递增序号，App 侧守护 rootPeek 一次性沿
                // dev-1341：带宿主进程代次，重启后允许序号从头计数
                putLong("trSeq", transientSbSeq)
                putLong("trGen", transientSbGen)
                putLong("shadeOffAt", shadeOffAt)
                // 缓存行已经连续读不到多久：>0 就是「卡正在缩成小胶囊」，App 据此秒回位
                putLong("rowGoneMs", if (rowGoneAt > 0L)
                    android.os.SystemClock.uptimeMillis() - rowGoneAt else 0L)
                // 宿主进程自己的让位值：屏幕上那颗胶囊若由宿主画，它算的就是这个数
                putInt("hostPx", runCatching { LiveReserve.px(ctx) }.getOrDefault(-1))
            }
            ctx.contentResolver.call(CapsuleClockProvider.URI, "probe_state", null, b)
        }
    }

    /** 待定行底 + 起算时刻：同值撑过 300ms 才认，避免把入场动画的滑行帧当成卡 */
    private var rowPending = 0
    private var rowPendingSince = 0L

    private val shadeRowHist = ArrayList<String>(4)
    private var lastShadeSig = ""
    // dev-1333：下拉只读取证环的原始窗签名（只用于日志去重，不参与任何判定）
    private var lastRaw2000 = ""
    private var lastRaw2040 = ""
    private var lastPushSig = ""

    // dev-1336：最近一次 ty2000/ty2040 几何摘要，随 row 通道给 App GuardBase 取证。
    @Volatile private var geo2000 = "-"
    @Volatile private var geo2040 = "-"
    // dev-1337：ty2000 状态栏内容链摘要，随 row 通道给 App GuardBase 取证；不参与判定。
    @Volatile private var sbContent = "-"

    fun shadeRowHistText(): String = synchronized(shadeRowHist) {
        if (shadeRowHist.isEmpty()) "无" else shadeRowHist.joinToString(" › ")
    }

    // ── 面板窗可见性快判：收起延时全靠它压 ──
    // 稳态扫描 400ms 一拍，卡收起后最多要等 400ms 才知道窗没了，App 再回位就是半秒起。
    // 这里只读 ty2040 那扇窗的 isShown（不遍历子树），100ms 一拍，窗一消失立刻推出去。
    /** 缓存的行已经没了：让稳态扫描下一拍重扫 */
    @Volatile
    private var cachedRowMissing = false

    private var shadeTickRunning = false
    private var lastShadeOnAt = 0L

    /** dev-963：面板窗在屏期间的心跳推送时刻（App 的 shadeExpanded 带 2.5s 新鲜期，靠它续命） */
    private var shadeBeatAt = 0L

    /** 面板窗由「在屏」变「不在屏」的那一刻：用来量收起检测有多快 */
    private var shadeOffAt = 0L

    /** 上一次扫到的那一行。快判只读它的位置/alpha，不再遍历整棵通知树 */
    private var rowRef: java.lang.ref.WeakReference<View>? = null

    /** 缓存行从哪一刻起连续读不到（uptimeMillis）。0 = 现在读得到。
     *  卡收起的真相是「行被移除」，比面板窗隐藏早 400~500ms */
    private var rowGoneAt = 0L

    /** 这一局见过「卡展开」的稳态（alpha 满、底在 350 以上）。见过了才允许用「缩回贴顶」判收起，
     *  否则入场动画那几帧（同样贴顶、alpha 从 0 往上爬）会被当成收起 */
    @Volatile private var rowSawExpanded = false

    /** 行缩回贴顶的起算时刻 */
    @Volatile private var rowShrunkAt = 0L

    /** 上一次心跳推送时刻：行底静止时每 500ms 补推一次，
     *  让 App 侧知道「行还活着」，别把它当过期 */
    private var lastBeatAt = 0L


    @Volatile private var lastRowAlpha = 1f
    @Volatile private var lastRowY = 0

    /** 快判里读到的行底（真实坐标，不做 124 钳制），用来跟住卡收缩 */
    private fun sampleCachedRow(): Int {
        val v = rowRef?.get() ?: return -1
        if (!v.isAttachedToWindow || !v.isShown) return -1
        if (v.width <= 600 || v.height !in 90..700) return -1
        val p = IntArray(2)
        if (runCatching { v.getLocationOnScreen(p) }.isFailure) return -1
        if (p[1] >= 860) return -1
        // alpha≥0.9 是稳态：卡贴在状态栏下面，顶钳到 124/125，免得细碎浮动改让位
        // alpha 在 0.3~0.9 是入场/收起的动画段：用真实 y，让胶囊贴着卡一起升/降
        lastRowAlpha = v.alpha
        lastRowY = p[1]
        val top = if (v.alpha >= 0.9f) maxOf(p[1], CARD_TOP_PX) else p[1]
        val bottom = top + v.height
        return if (bottom in 200..860) bottom else -1
    }
    private var wmgInst: Any? = null
    private var wmgViewsF: java.lang.reflect.Field? = null
    private var wmgParamsF: java.lang.reflect.Field? = null

    /** 返回 (面板窗2040是否在屏, 状态栏窗2000高度)。后者才是屏幕上「有没有卡」的真相 */
    private fun readShadeBar(): Triple<Boolean, Int, Boolean> {
        if (wmgInst == null) {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            wmgInst = cls.getMethod("getInstance").invoke(null)
            wmgViewsF = cls.getDeclaredField("mViews").apply { isAccessible = true }
            wmgParamsF = cls.getDeclaredField("mParams").apply { isAccessible = true }
        }
        @Suppress("UNCHECKED_CAST")
        val views = wmgViewsF!!.get(wmgInst) as ArrayList<View>
        @Suppress("UNCHECKED_CAST")
        val ps = wmgParamsF!!.get(wmgInst) as ArrayList<android.view.WindowManager.LayoutParams>
        var shade = false
        var barH = 0
        var sbShown = false
        for (i in views.indices) {
            val root = views[i] ?: continue
            if (!root.isAttachedToWindow) continue
            when (ps.getOrNull(i)?.type ?: 0) {
                2040 -> shade = root.isShown
                // dev-964：状态栏窗（ty2000）在不在屏——全屏沉浸态下拉出状态栏条时亮
                2000 -> {
                    barH = root.height
                    sbShown = root.isShown
                }
            }
        }
        return Triple(shade, barH, sbShown)
    }

    private val shadeTick = object : Runnable {
        override fun run() {
            val r = runCatching { readShadeBar() }.getOrNull()
            if (r == null) { shadeTickRunning = false; return }
            val vis = r.first
            val bh = r.second
            val sb = r.third
            val prevVis = shadeVisible
            val prevSb = sbVisible
            val prevBh = barRootH
            var dirty = false
            if (vis != shadeVisible) {
                shadeVisible = vis
                if (vis) {
                    lastShadeOnAt = android.os.SystemClock.uptimeMillis()
                    shadeBeatAt = lastShadeOnAt
                } else {
                    shadeOffAt = android.os.SystemClock.uptimeMillis()
                }
                dirty = true
            }
            // dev-964：状态栏窗可见（全屏里下拉出状态栏条）翻转也要推；在屏期间同样 500ms 心跳续命
            if (sb != sbVisible) {
                sbVisible = sb
                if (sb) {
                    lastShadeOnAt = android.os.SystemClock.uptimeMillis()
                    shadeBeatAt = lastShadeOnAt
                }
                dirty = true
            }
            // dev-963：面板窗在屏期间每 500ms 补一拍心跳推出去：App 侧 shadeExpanded() 带 2.5s 新鲜期，
            // 下拉停着时靠心跳续命；探针失联 / 不再推 → App 侧自动不再放行（守护里花不留台）。
            // dev-964：状态栏窗在屏（sb）同样续命。
            if ((vis || sb) && android.os.SystemClock.uptimeMillis() - shadeBeatAt >= 500L) {
                shadeBeatAt = android.os.SystemClock.uptimeMillis()
                dirty = true
            }
            // 2000 栏窗高度变化也要立刻推：它从 2400 落回 84 才是「屏幕上卡没了」
            if (bh != barRootH) {
                barRootH = bh
                dirty = true
            }
            if (prevVis != vis || prevSb != sb || prevBh != bh) {
                PullDiag.event(
                    "Host", "Tick",
                    "2040=${if (prevVis) "1" else "0"}→${if (vis) "1" else "0"} " +
                        "2000shown=${if (prevSb) "1" else "0"}→${if (sb) "1" else "0"} " +
                        "barH=$prevBh→$bh",
                    dedupeMs = 40L,
                    key = "tick:$prevVis:$vis:$prevSb:$sb:$prevBh:$bh"
                )
            }
            // 卡在屏时顺手读一眼缓存行的真实底：收起动画里它会从 393 一路降到 284/240，
            // 让位就能贴着卡一起收，而不是等卡彻底没了再跳回原位（用户 05:38 指出的）。
            if (vis) {
                val rb = runCatching { sampleCachedRow() }.getOrDefault(-1)
                if (rb > 0) {
                    // 探针只做忠实转发：行底是多少就报多少。
                    // 「卡缩回去了」的判断全部收到 App 侧一处做，两个地方各判一套会互相打架
                    // （09:48 实测：探针推 0 归位 → 下一拍又推回 393 → 让位 237/0 来回抖）。
                    if (rowGoneAt != 0L) { rowGoneAt = 0L; dirty = true }
                    if (kotlin.math.abs(rb - rowBottomNow) >= 2) {
                        rowBottomNow = rb
                        rowSeenAt = android.os.SystemClock.uptimeMillis()
                        lastBeatAt = rowSeenAt
                        dirty = true
                    } else if (android.os.SystemClock.uptimeMillis() - lastBeatAt >= 500L) {
                        // 行静止不动时探针本来一声不吭，App 那边 2 秒就把它当过期了。
                        // 补一次心跳，让「卡真的在屏」这件事持续有效。
                        lastBeatAt = android.os.SystemClock.uptimeMillis()
                        dirty = true
                    }
                } else {
                    // 行读不到了：可能是副本重建，也可能是卡真的缩成了小胶囊。
                    // 起算一次，之后每拍都推出去，让 App 侧按「已经没了多久」判收起 ——
                    // 08:40 实测行 40.910 就没了，窗 41.423 才隐藏，等窗白等半秒。
                    if (rowGoneAt == 0L) rowGoneAt = android.os.SystemClock.uptimeMillis()
                    // 必须把行底清零再推：留着上一拍的 128 会让 App 以为「行还在」，
                    // 既清掉行缺失计时，又把让位当新鲜的维持住（dev-686 就栽在这）。
                    rowBottomNow = 0
                    dirty = true
                    if (rowRef?.get() == null) {
                        // 行没了：下一拍稳态扫描重新找
                        cachedRowMissing = true
                    }
                }
            } else {
                rowGoneAt = 0L
                rowSawExpanded = false
                rowShrunkAt = 0L
            }
            if (dirty && role == "bar") runCatching { pushRow() }
            if (vis || sb || bh > 200) lastShadeOnAt = android.os.SystemClock.uptimeMillis()
            // 窗在屏就一直快判；刚收起后 2.5 秒内继续跑，跨过副本重建的闪烁
            if (vis || sb || bh > 200 || android.os.SystemClock.uptimeMillis() - lastShadeOnAt < 2500L) {
                mainHandler.postDelayed(this, 60L)
            } else {
                shadeTickRunning = false
            }
        }
    }

    private fun startShadeTick() {
        lastShadeOnAt = android.os.SystemClock.uptimeMillis()
        if (shadeTickRunning) return
        shadeTickRunning = true
        mainHandler.postDelayed(shadeTick, 60L)
    }

    // dev-1337：状态栏内容链只读摘要（有效 alpha 乘积、链上 translationY 之和、isShown、高度）。
    // 只写日志和随 row 通道透传，不参与 shade/sb/top 判定。
    private fun statusBarContentSummary(root: View): String {
        val out = StringBuilder()
        fun chainAlpha(v: View): Float {
            var a = 1f
            var cur: View? = v
            var d = 0
            while (d < 16) {
                val c = cur ?: break
                a *= c.alpha
                if (c === root) break
                cur = c.parent as? View
                d++
            }
            return a
        }
        fun chainTy(v: View): Int {
            var ty = 0f
            var cur: View? = v
            var d = 0
            while (d < 16) {
                val c = cur ?: break
                ty += c.translationY
                if (c === root) break
                cur = c.parent as? View
                d++
            }
            return ty.toInt()
        }
        var gotC = false
        var gotB = false
        fun walk(v: View, d: Int) {
            if (d > 12 || (gotC && gotB) || out.length > 150) return
            val cn = v.javaClass.simpleName
            val idn = if (cn.contains("PhoneStatusBarView")) "status_bar" else idNameOf(v)
            if (!gotC && idn == "status_bar_contents") {
                gotC = true
                out.append("C[sh=").append(if (v.isShown) 1 else 0)
                    .append(" a=").append("%.2f".format(chainAlpha(v)))
                    .append(" ty=").append(chainTy(v))
                    .append(" h=").append(v.height).append("] ")
            }
            if (!gotB && (idn == "status_bar" || cn.contains("PhoneStatusBarView"))) {
                gotB = true
                out.append("B[sh=").append(if (v.isShown) 1 else 0)
                    .append(" a=").append("%.2f".format(chainAlpha(v)))
                    .append(" ty=").append(chainTy(v))
                    .append(" h=").append(v.height).append("]")
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i) ?: continue
                    walk(c, d + 1)
                }
            }
        }
        runCatching { walk(root, 0) }
        return out.toString().trim().ifEmpty { "-" }
    }

    // dev-1337：通知/控制中心容器进度只读摘要（仅 ty2040，用于区分状态栏临显与完整面板展开）。
    private fun qsProgressSummary(root: View): String {
        var found: View? = null
        fun walk(v: View, d: Int) {
            if (d > 14 || found != null) return
            if (v.javaClass.simpleName.contains("MzQSContainerImpl")) {
                found = v
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val c = v.getChildAt(i) ?: continue
                    walk(c, d + 1)
                }
            }
        }
        runCatching { walk(root, 0) }
        val q = found ?: return "-"
        val p = IntArray(2)
        runCatching { q.getLocationOnScreen(p) }
        return "${q.height}h y=${p[1]} ty=${q.translationY.toInt()} a=${"%.2f".format(q.alpha)} v=${q.visibility}"
    }

    private fun scanShadeRow() {
        val sb = StringBuilder()
        val raw2000 = StringBuilder()
        val raw2040 = StringBuilder()
        val geo2000Buf = StringBuilder()
        val geo2040Buf = StringBuilder()
        var rowBottom = 0
        var rowTopSeen = Int.MAX_VALUE
        var shadeVis = false
        var sbShown = false
        var qsProg = "-"
        runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
            val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val views = fv.get(inst) as ArrayList<View>
            @Suppress("UNCHECKED_CAST")
            val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
            for (i in views.indices) {
                val root = views[i] ?: continue
                if (!root.isAttachedToWindow) continue
                val ty = ps.getOrNull(i)?.type ?: 0
                // dev-1071：只读记录通知中心/控制中心皮肤 hook 候选，不参与让位与绘制。
                runCatching { ShadeSkinProbe.scan(root, ty) }
                if (ty == 2040 || ty == 2000) {
                    val rp = IntArray(2)
                    runCatching { root.getLocationOnScreen(rp) }
                    val trY = runCatching { root.translationY.toInt() }.getOrDefault(0)
                    val alphaText = "%.2f".format(root.alpha)
                    val detail = "${root.width}x${root.height}@${rp[0]},${rp[1]} " +
                        "shown=${if (root.isShown) 1 else 0} vis=${root.visibility} " +
                        "a=$alphaText ty=$trY"
                    val dst = if (ty == 2040) raw2040 else raw2000
                    if (dst.isNotEmpty()) dst.append(';')
                    dst.append(detail)
                    val geo = "${root.width}x${root.height}@${rp[0]},${rp[1]} " +
                        "s=${if (root.isShown) 1 else 0} a=$alphaText ty=$trY"
                    val geoDst = if (ty == 2040) geo2040Buf else geo2000Buf
                    if (geoDst.isNotEmpty()) geoDst.append(';')
                    geoDst.append(geo)
                    if (ty == 2040) {
                        val qp = qsProgressSummary(root)
                        if (qp != "-") qsProg = qp
                    }
                }
                if (ty == 2040 && root.isShown) shadeVis = true
                // 屏幕上的卡挂在状态栏窗里：卡在屏时它从 84 长到 2400/495，收起才回落。
                // 2040 那份行是副本，每秒重建但屏幕不动，不能拿它判「卡在不在」。
                if (ty == 2000) {
                    barRootH = root.height
                    // dev-964：状态栏窗可见（全屏沉浸态下拉出状态栏条）
                    if (root.isShown) sbShown = true
                    // dev-1337：状态栏内容链只读摘要，供判定识别“仅状态栏临显”的手势。
                    sbContent = runCatching { statusBarContentSummary(root) }.getOrDefault("-")
                }
                val wp = IntArray(2)
                runCatching { root.getLocationOnScreen(wp) }
                val hits = StringBuilder()
                // 用屏幕坐标判断「有没有行」，但把动画位移钳掉：
                // 卡展开时行会从 y=15、alpha=0 滑到 y=124，用原始 y 会量成 284 而不是 337。
                // 卡永远贴在状态栏下面（两种卡实测都是 124/125），所以顶取 max(y, 124)。
                fun walk(v: View, d: Int) {
                    if (d > 12) return
                    val cn = v.javaClass.simpleName
                    if (cn.contains("NotificationRow") && v.isShown && v.width > 600 &&
                        v.height in 90..700 && v.alpha > 0.3f
                    ) {
                        val p = IntArray(2)
                        if (runCatching { v.getLocationOnScreen(p) }.isSuccess && p[1] < 860) {
                            val top = maxOf(p[1], CARD_TOP_PX)
                            val bottom = top + v.height
                            // 取最底那行：两行实况时只躲第一行，第二行会压在面板上
                            // （00:39 实测行1 底=393、行2 底=634，让 237 后面板顶 415 被第二行盖住）。
                            // 用户 2026-12-13 定：几行就躲几行，不留半截。
                            if (bottom in 200..860 && bottom > rowBottom) {
                                rowTopSeen = top
                                rowBottom = bottom
                                if (ty == 2040) rowRef = java.lang.ref.WeakReference(v)
                            }
                            hits.append("行=").append(cn).append('[').append(v.width).append('x')
                                .append(v.height).append("@屏").append(p[0]).append(',').append(p[1])
                                .append(" 底=").append(bottom)
                                .append(" a=").append(String.format("%.2f", v.alpha)).append(']')
                        }
                    }
                    if (v is ViewGroup) for (c in 0 until v.childCount) v.getChildAt(c)?.let { walk(it, d + 1) }
                }
                walk(root, 0)
                if (hits.isNotEmpty()) {
                    sb.append("窗").append(ty).append(':').append(root.javaClass.simpleName)
                        .append('[').append(root.width).append('x').append(root.height)
                        .append(" 显=").append(root.isShown).append("] ").append(hits).append("｜ ")
                }
                if (sb.length > 400) break
            }
        }
        if (raw2000.isNotEmpty()) {
            val surfNow = if (role == "bar") {
                runCatching { ShadeGlassSkin.statusBarSurfaceProbe() }.getOrDefault("-")
            } else "-"
            raw2000.append(" sbC=[").append(sbContent.take(120)).append("] surf=[").append(surfNow).append(']')
        }
        if (raw2040.isNotEmpty()) raw2040.append(" qs=[").append(qsProg.take(80)).append(']')
        val raw2000Now = raw2000.toString().ifEmpty { "无" }
        val raw2040Now = raw2040.toString().ifEmpty { "无" }
        geo2000 = geo2000Buf.toString().ifEmpty { "-" }.take(90)
        geo2040 = geo2040Buf.toString().ifEmpty { "-" }.take(90)
        if (raw2000Now != lastRaw2000) {
            lastRaw2000 = raw2000Now
            PullDiag.event(
                "Host", "W2000",
                raw2000Now,
                dedupeMs = 40L,
                key = "w2000:$raw2000Now"
            )
        }
        if (raw2040Now != lastRaw2040) {
            lastRaw2040 = raw2040Now
            PullDiag.event(
                "Host", "W2040",
                raw2040Now,
                dedupeMs = 40L,
                key = "w2040:$raw2040Now"
            )
        }
        // dev-963：稳态扫描先看到翻转也要推给 App。以前这里只改 shadeVisible 不推，
        // shadeTick 再比就认为「没变」→ App 的 cardRowShade 卡在旧值（守护放行门一直开着 → 全屏不隐藏胶囊盒）。
        val wasShadeVis = shadeVisible
        shadeVisible = shadeVis
        if (shadeVis != wasShadeVis) {
            PullDiag.event(
                "Host", "Scan",
                "shade=${if (wasShadeVis) "1" else "0"}→${if (shadeVis) "1" else "0"} raw=$raw2040Now",
                dedupeMs = 40L,
                key = "scanShade:$wasShadeVis:$shadeVis"
            )
            if (shadeVis) lastShadeOnAt = android.os.SystemClock.uptimeMillis()
            else shadeOffAt = android.os.SystemClock.uptimeMillis()
            shadeBeatAt = android.os.SystemClock.uptimeMillis()
            if (role == "bar") runCatching { pushRow() }
        }
        // dev-964：状态栏窗可见性翻转同样立刻推 + 起快判
        if (sbShown != sbVisible) {
            PullDiag.event(
                "Host", "Scan",
                "sb=${if (sbVisible) "1" else "0"}→${if (sbShown) "1" else "0"} raw=$raw2000Now",
                dedupeMs = 40L,
                key = "scanSb:$sbVisible:$sbShown"
            )
            sbVisible = sbShown
            if (sbShown) lastShadeOnAt = android.os.SystemClock.uptimeMillis()
            shadeBeatAt = android.os.SystemClock.uptimeMillis()
            if (role == "bar") runCatching { pushRow() }
        }
        if (shadeVis || sbShown || rowBottom > 0 || barRootH > 200) startShadeTick()
        val nowR = android.os.SystemClock.uptimeMillis()
        if (rowBottom > 0) {
            // 布局坐标本来就稳，不需要再攒 300ms；直接把最新值记下来
            if (kotlin.math.abs(rowBottom - rowBottomNow) > 0) rowBottomNow = rowBottom
            rowSeenAt = nowR
            cachedRowMissing = false
            rowGoneAt = 0L
        } else if (nowR - rowSeenAt > ROW_KEEP_MS) {
            // 刷新空档里行会整个消失，这时候不能立刻归零 —— 卡还在屏上，只是重建了视图
            rowBottomNow = 0
            if (cachedRowMissing) { rowRef = null; cachedRowMissing = false }
        }
        shadeRow = if (sb.isEmpty()) {
            (if (shadeVis) "窗2040 在屏" else "窗2040 不在屏") + " 行=无"
        } else sb.toString()
        val sig = shadeRow
        if (sig != lastShadeSig) {
            lastShadeSig = sig
            synchronized(shadeRowHist) {
                shadeRowHist.add(fmt.format(java.util.Date()) + " " + cap(sig, 260))
                while (shadeRowHist.size > 4) shadeRowHist.removeAt(0)
            }
        }
    }

    /**
     * 卡展开时会盖一层全屏拦截（RegionIntercepting / EdgeBack），触摸全被吃掉，
     * 用户根本按不到「复制诊断」。所以快照必须自动打，且只记「卡在屏」那些拍，
     * 不能被后面空拍冲掉。
     */
    private val cardStates = ArrayList<String>(4)
    private var lastCardStateSig = ""

    fun cardStateText(): String = synchronized(cardStates) {
        if (cardStates.isEmpty()) "无（这段没抓到过卡在屏的拍）" else cardStates.joinToString(" › ")
    }

    /** 太像状态栏家具的类直接跳过，别让时钟/图标把「大视」占掉 */
    private fun cn2(v: View): Boolean {
        val n = v.javaClass.simpleName
        return !(n.contains("StatusBar") || n.contains("NavigationBar") || n.contains("Wallpaper") ||
            n.contains("Keyguard") || n.contains("RegionIntercept") || n.contains("EdgeBack") ||
            n.contains("LightsOut") || n.contains("Launcher"))
    }

    private fun snapshotCardState() {
        val sb = StringBuilder()
        var rowFound = false
        var interceptSeen = false
        var bigSeen = false
        runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
            val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val views = fv.get(inst) as ArrayList<View>
            @Suppress("UNCHECKED_CAST")
            val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
            val wins = StringBuilder()
            for (i in views.indices) {
                val root = views[i] ?: continue
                if (!root.isAttachedToWindow || root.width <= 0) continue
                val ty = ps.getOrNull(i)?.type ?: 0
                val rp = IntArray(2)
                runCatching { root.getLocationOnScreen(rp) }
                val cn = root.javaClass.simpleName
                if (root.isShown && cn.contains("RegionIntercepting") && root.height > 1800) interceptSeen = true
                if (root.isShown && root.height > 1800) {
                    wins.append(ty).append(':').append(root.width).append('x').append(root.height)
                        .append('@').append(rp[1]).append(' ')
                }
                fun walk(v: View, d: Int) {
                    if (d > 12) return
                    if (v.javaClass.simpleName.contains("NotificationRow") && v.isShown &&
                        v.width > 600 && v.height in 90..700
                    ) {
                        val p = IntArray(2)
                        if (runCatching { v.getLocationOnScreen(p) }.isSuccess) {
                            if (!rowFound) sb.append("行=")
                            rowFound = true
                            sb.append('[').append(v.width).append('x').append(v.height)
                                .append('@').append(p[0]).append(',').append(p[1])
                                .append(" 底=").append(p[1] + v.height)
                                .append(" ty=").append(ty)
                                .append(" 根=").append(root.width).append('x').append(root.height)
                                .append('@').append(rp[1]).append(']')
                        }
                    }
                    val sn = v.javaClass.simpleName
                    if (!bigSeen && v.isShown && !SELF_CLASSES.contains(sn) && cn2(v) &&
                        v.width >= 600 && v.height in 100..600
                    ) {
                        val p = IntArray(2)
                        if (runCatching { v.getLocationOnScreen(p) }.isSuccess && p[1] in 50..620) {
                            bigSeen = true
                            bigHint = sn + '[' + v.width + 'x' + v.height + '@' + p[1] + " ty=" + ty + "]"
                            sb.append(" 大视=").append(sn).append('#').append(idNameOf(v)).append('[')
                                .append(v.width).append('x').append(v.height).append('@').append(p[0])
                                .append(',').append(p[1]).append(" 底=").append(p[1] + v.height)
                                .append(" ty=").append(ty).append(']')
                        }
                    }
                    if (v is ViewGroup) for (c in 0 until v.childCount) v.getChildAt(c)?.let { walk(it, d + 1) }
                }
                walk(root, 0)
            }
            if (wins.isNotEmpty()) sb.append(" 全屏窗=").append(if (wins.length > 120) wins.substring(0, 120) else wins.toString())
        }
        if (!bigSeen) bigHint = "无"
        if (!rowFound && !interceptSeen && !bigSeen) return
        val sig = (if (rowFound) "R" else "I") + sb
        if (sig == lastCardStateSig) return
        lastCardStateSig = sig
        val line = fmt.format(java.util.Date()) + (if (rowFound) " [行]" else if (interceptSeen) " [拦]" else " [大]") + " " + cap(sb.toString(), 260)
        synchronized(cardStates) {
            cardStates.add(line)
            while (cardStates.size > 4) cardStates.removeAt(0)
        }
    }

    /** 顶层文字：凡是屏幕上部的可见文字，连同坐标和尺寸记下来 —— 按内容找卡最硬 */
    private fun scanTopTexts() {
        val sb = StringBuilder()
        runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
            val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val views = fv.get(inst) as ArrayList<View>
            @Suppress("UNCHECKED_CAST")
            val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
            for (i in views.indices) {
                val root = views[i] ?: continue
                if (!root.isAttachedToWindow || root.width <= 0) continue
                val ty = ps.getOrNull(i)?.type ?: 0
                val rp = IntArray(2)
                runCatching { root.getLocationOnScreen(rp) }
                val ws = StringBuilder()
                fun walk(v: View, d: Int) {
                    if (ws.length > 340 || d > 10) return
                    if (v is android.widget.TextView && v.isShown) {
                        val t = v.text?.toString().orEmpty().trim().replace(' ', '_')
                        if (t.isNotEmpty() && v.width >= 40) {
                            val p = IntArray(2)
                            val lw = IntArray(2)
                            if (runCatching { v.getLocationOnScreen(p) }.isSuccess && p[1] in -60..700) {
                                runCatching { v.getLocationInWindow(lw) }
                                ws.append(t.take(10)).append('[').append(v.width).append('x')
                                    .append(v.height).append("@屏").append(p[0]).append(',').append(p[1])
                                    .append("/窗").append(lw[0]).append(',').append(lw[1])
                                    .append(']').append(' ')
                            }
                        }
                    }
                    if (v is ViewGroup) for (c in 0 until v.childCount) v.getChildAt(c)?.let { walk(it, d + 1) }
                }
                walk(root, 0)
                if (ws.isNotEmpty()) {
                    sb.append("窗").append(ty).append('{').append(root.width).append('x').append(root.height)
                        .append("@屏").append(rp[0]).append(',').append(rp[1]).append(' ')
                        .append(ws).append("} ")
                }
                if (sb.length > 560) break
            }
        }
        topTexts = if (sb.isEmpty()) "无" else sb.toString()
        if (topTexts != "无" && topTexts != lastTopSig) {
            lastTopSig = topTexts
            synchronized(topTextHist) {
                topTextHist.add(fmt.format(java.util.Date()) + " " + cap(topTexts, 340))
                while (topTextHist.size > 4) topTextHist.removeAt(0)
            }
        }
    }

    /**
     * 卡展开那一刻的扫描全压在「布局那一拍」上，量到的子视图还都是 0x0。
     * 这里补一个连拍：状态栏窗变高（=卡展开）之后 5 秒内每 120ms 重扫一遍。
     */
    private var burst: Runnable? = null
    private var burstEndAt = 0L
    private var burstRootRef: java.lang.ref.WeakReference<View>? = null

    /** 状态栏窗自身的高度：84 正常，>90 就是卡展开了 */
    @Volatile
    private var barWinH = 0

    private fun tallyKid(root: View) {
        barWinH = root.height
    }

    /**
     * 常驻慢扫。之前所有扫描都挂在「状态栏窗变高」这个条件上，结果卡展开时那扇窗根本没变高
     * （一直 1080x84），连拍一次都没跑起来。现在跟窗高彻底解绑，所有角色每 400ms 都扫。
     */
    private val steadyScan = object : Runnable {
        override fun run() {
            runCatching { scanTopTexts() }
            runCatching { barRootRef?.get()?.let { dump495(it) } }
            runCatching { snapshotCardState() }
            if (role == "bar") runCatching { scanShadeRow() }
            if (role == "bar" && !fastRunning && rowBottomNow > 0 &&
                android.os.SystemClock.uptimeMillis() - fastLastRunAt > 30000L
            ) {
                fastRunning = true
                fastStartAt = android.os.SystemClock.uptimeMillis()
                fastLastRunAt = fastStartAt
                fastTicks.clear()
                fastHandler.post(fastTick)
            }
            // 400→1200ms：这轮扫描要遍历整棵 2040 窗的 View 树，400ms 一次就是在跟绘制抢主线程
            mainHandler.postDelayed(this, 1200L)
        }
    }

    // ── 行高频采样：一看到行就自动跑 4 秒 × 250ms（dev-734 起降频，原来 12 秒 × 100ms 常驻） ──
    // 目的：把「一个重建周期多长、其中完全无行几拍、有行但 alpha 很低几拍」量清楚。
    // 只观测，不写 rowBottomNow / cardRowAt，绝不干扰让位链。
    private val fastHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val fastTicks = ArrayList<String>(64)
    private var fastRunning = false
    private var fastStartAt = 0L
    private var fastLastRunAt = 0L
    private var fastReport = "还没跑（要有行出现）"
    private val FAST_MS = 4000L

    fun rowFastText(): String = fastReport

    /** 宽松扫描：alpha 门槛放到 0.01，只看不写 */

    /**
     * WindowManagerGlobal 的反射句柄缓存。
     *
     * dev-734：`scanRowLoose` 每 100ms 跑一次，原来每次都 `Class.forName` + `getMethod` +
     * 两次 `getDeclaredField`（共 4 次反射查找），单这一项就够把 SystemUI 主线程压到 5fps。
     * 句柄是稳定的（WindowManagerGlobal 是单例，mViews 列表对象也一直是同一个），缓存到静态即可。
     */
    private object WmReflect {
        val instance: Any? by lazy {
            runCatching {
                val cls = Class.forName("android.view.WindowManagerGlobal")
                cls.getMethod("getInstance").invoke(null)
            }.getOrNull()
        }
        val viewsField: java.lang.reflect.Field? by lazy {
            runCatching {
                Class.forName("android.view.WindowManagerGlobal")
                    .getDeclaredField("mViews").apply { isAccessible = true }
            }.getOrNull()
        }
        val paramsField: java.lang.reflect.Field? by lazy {
            runCatching {
                Class.forName("android.view.WindowManagerGlobal")
                    .getDeclaredField("mParams").apply { isAccessible = true }
            }.getOrNull()
        }
    }

    private fun scanRowLoose(): Pair<Int, Float> {
        var usableBottom = 0
        var alphaMax = 0f
        var alphaMin = 1f
        var rowCount = 0
        runCatching {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val inst = cls.getMethod("getInstance").invoke(null)
            val fv = cls.getDeclaredField("mViews").apply { isAccessible = true }
            val fp = cls.getDeclaredField("mParams").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val views = fv.get(inst) as ArrayList<View>
            @Suppress("UNCHECKED_CAST")
            val ps = fp.get(inst) as ArrayList<android.view.WindowManager.LayoutParams>
            for (i in views.indices) {
                val root = views[i] ?: continue
                if (!root.isAttachedToWindow) continue
                if ((ps.getOrNull(i)?.type ?: 0) != 2040) continue
                fun walk(v: View, d: Int) {
                    if (d > 12) return
                    val cn = v.javaClass.simpleName
                    if (cn.contains("NotificationRow") && v.isShown &&
                        v.width > 600 && v.height in 90..700 && v.alpha > 0.01f
                    ) {
                        if (v.alpha > alphaMax) alphaMax = v.alpha
                        if (v.alpha < alphaMin) alphaMin = v.alpha
                        rowCount++
                        if (v.alpha > 0.3f) {
                            val pp = IntArray(2)
                            if (runCatching { v.getLocationOnScreen(pp) }.isSuccess && pp[1] < 860) {
                                val top2 = maxOf(pp[1], CARD_TOP_PX)
                                val b = top2 + v.height
                                if (b in 200..860 && b > usableBottom) usableBottom = b
                            }
                        }
                    }
                    if (v is ViewGroup) for (c in 0 until v.childCount) v.getChildAt(c)?.let { walk(it, d + 1) }
                }
                walk(root, 0)
            }
        }
        // 单行时 min==max；多行时 min 代表「正在淡出/爬升的那一行」
        return usableBottom to (if (rowCount > 0) alphaMin else 0f)
    }

    private val fastTick = object : Runnable {
        override fun run() {
            val (b, a) = scanRowLoose()
            // 0=完全无行  x=有行但 alpha<0.3  l=可量但还没长稳  F=可用的稳值
            val ch = when {
                a <= 0.01f -> "0"
                b > 0 && a >= 0.9f -> "F"
                b > 0 -> "l"
                else -> "x"
            }
            fastTicks.add(ch)
            // 边跑边出结果：不然 12 秒窗口里复制诊断只能看到上一轮的旧值
            if (fastTicks.size % 10 == 0) fastReport = analyzeFast()
            if (android.os.SystemClock.uptimeMillis() - fastStartAt >= FAST_MS) {
                fastRunning = false
                fastReport = analyzeFast()
            } else {
                fastHandler.postDelayed(this, 250L)
            }
        }
    }

    private fun analyzeFast(): String {
        val str = fastTicks.joinToString("")
        if (str.isBlank()) return "还没跑"
        val emptySegs = ArrayList<Int>()
        val lowSegs = ArrayList<Int>()
        var i = 0
        while (i < str.length) {
            if (str[i] == '0') {
                var j = i
                while (j < str.length && str[j] == '0') j++
                emptySegs.add(j - i); i = j
            } else i++
        }
        i = 0
        while (i < str.length) {
            if (str[i] == '0' || str[i] == 'x') {
                var j = i
                while (j < str.length && (str[j] == '0' || str[j] == 'x')) j++
                lowSegs.add(j - i); i = j
            } else i++
        }
        val longest = lowSegs.maxOrNull() ?: 0
        // 翻转次数：有值 ↔ 无值 的切换数，直接对应肉眼看到的「每秒跳一下」
        var flips = 0
        var prevGood = str[0] == 'F' || str[0] == 'l'
        for (c in str) {
            val good = c == 'F' || c == 'l'
            if (good != prevGood) { flips++; prevGood = good }
        }
        // 游程压缩，200 拍也能一行看完
        val run = StringBuilder()
        var i2 = 0
        while (i2 < str.length) {
            var j = i2
            while (j < str.length && str[j] == str[i2]) j++
            run.append(str[i2]).append('*').append(j - i2).append(' ')
            i2 = j
        }
        val tag = if (fastRunning) "跑中${str.length * 100 / 1000}.${str.length % 10}s" else "完成"
        return "行频($tag):${str.length}拍/${FAST_MS / 1000}s ｜ 最长a<0.3=${longest}拍=${longest * 100}ms ｜ 翻转=${flips}次 ｜ 低a段=$lowSegs ｜ 全空段=$emptySegs ｜ 游=$run"
    }

    /** 给三进程 note 用的短摘要：本进程里有没有像卡的大块视图 */
    @Volatile
    private var bigHint = "无"

    private fun startBurst(root: View) {
        burstRootRef = java.lang.ref.WeakReference(root)
        burstEndAt = android.os.SystemClock.uptimeMillis() + 5000L
        if (burst != null) return
        val r = object : Runnable {
            override fun run() {
                val rr = burstRootRef?.get()
                if (android.os.SystemClock.uptimeMillis() > burstEndAt || rr == null || !rr.isAttachedToWindow) {
                    burst = null
                    return
                }
                runCatching { dump495(rr) }
                runCatching { scanCardViews() }
                runCatching { scanShadeRow() }
                // 卡展开时主线程被动画占住，400ms 慢扫会被拖到 1 秒以上，
                // 推送一断 App 侧就判「卡没了」，让位每秒掉 0（03:45 让位史 182/0 交替）。
                // 连拍本来就是 120ms 一拍，顺手把行底也推过去。
                if (role == "bar") runCatching { pushRow() }
                runCatching { snapshotCardState() }
                runCatching { scanTopTexts() }
                mainHandler.postDelayed(this, 120L)
            }
        }
        burst = r
        mainHandler.postDelayed(r, 120L)
    }

    private fun dump495(root: View) {
        var target: View? = null
        fun find(v: View, d: Int) {
            if (target != null || d > 7) return
            if (v.isShown && v.width >= 900 && v.height in 300..700) {
                target = v
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) v.getChildAt(i)?.let { find(it, d + 1) }
        }
        runCatching { find(root, 0) }
        val t = target ?: run { sub495 = "无（没找到 495 容器）"; return }
        val sb = StringBuilder()
        var contentBottom = 0
        fun walk(v: View, depth: Int, offY: Int) {
            if (sb.length > 620 || depth > 3) return
            val p = IntArray(2)
            runCatching { v.getLocationOnScreen(p) }
            if (depth > 0 && v.isShown && v.alpha > 0.3f && v.width > 200 && v.height > 20) {
                val b = p[1] + v.height
                if (b > contentBottom && b < 900) contentBottom = b
            }
            sb.append("|".repeat(depth))
                .append(v.javaClass.simpleName).append('#').append(idNameOf(v))
                .append('[').append(v.width).append('x').append(v.height).append('@').append(p[1])
                .append(if (v.isShown) " 显" else " 隐")
                .append(" a=").append("%.2f".format(v.alpha))
                .append(" y=").append(v.translationY.toInt())
                .append(" v=").append(v.visibility)
            if (v is android.widget.TextView) {
                val tx = v.text?.toString().orEmpty().replace(' ', '_')
                if (tx.isNotEmpty()) sb.append(" 字=").append(tx.take(6))
            }
            sb.append("] ")
            if (v is ViewGroup && depth < 3) {
                val sy = v.scrollY
                for (i in 0 until minOf(v.childCount, 6)) {
                    val ch = v.getChildAt(i) ?: continue
                    walk(ch, depth + 1, offY + ch.top - sy)
                }
            }
        }
        runCatching { walk(t, 0, 0) }
        sub495Bottom = contentBottom
        sub495 = sb.toString()
        // 卡片在屏那一拍按不到按钮（全屏拦截层吃触摸），所以这里自己记：
        // 只要子视图从 0x0/GONE 变成有尺寸，就存一条带时刻的快照，事后翻。
        val sig = sub495.filter { it.isDigit() }
        val hasContent = runCatching {
            fun any(v: View, d: Int): Boolean {
                if (d > 3) return false
                if (v !== t && v.visibility == View.VISIBLE && v.width > 0 && v.height > 0) return true
                if (v is ViewGroup) for (i in 0 until v.childCount) v.getChildAt(i)?.let { if (any(it, d + 1)) return true }
                return false
            }
            any(t, 0)
        }.getOrDefault(false)
        if (sig != last495Sig) {
            last495Sig = sig
            if (hasContent) {
                val hms = fmt.format(java.util.Date())
                synchronized(sub495Hist) {
                    sub495Hist.add("$hms " + cap(sub495, 420))
                    while (sub495Hist.size > 4) sub495Hist.removeAt(0)
                }
            }
        }
    }

    private fun tallKids(root: View): String {
        val out = ArrayList<String>(3)
        fun walk(v: View, d: Int) {
            if (out.size >= 3 || d > 6) return
            if (v !== root && v.isShown && v.height >= 100) {
                val p = IntArray(2)
                runCatching { v.getLocationOnScreen(p) }
                if (p[1] in -50..500) {
                    out.add("${v.javaClass.simpleName}#${idNameOf(v)}[${v.width}x${v.height}@${p[1]}]")
                    if (out.size >= 3) return
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) v.getChildAt(i)?.let { walk(it, d + 1) }
        }
        runCatching { walk(root, 0) }
        return if (out.isEmpty()) "无" else out.joinToString(" ")
    }

    private fun findByIdName(v: View, name: String, depth: Int = 0): View? {
        if (idNameOf(v) == name) return v
        if (depth > 12 || v !is ViewGroup) return null
        for (i in 0 until v.childCount) {
            val c = v.getChildAt(i) ?: continue
            findByIdName(c, name, depth + 1)?.let { return it }
        }
        return null
    }

    private fun scan(root: View, ty: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val last = scanOf[root] ?: 0L
        if (now - last < SCAN_GAP_MS) return
        scanOf[root] = now

        if (ty == 2000) {
            watchBar(root)
            measureBottom(root)
            measureLivePill(root)
            // 无障碍同一条判据：状态栏窗自己长高 8dp 以上就是实况展开（84→117）。
            // 卡片落定后栏高会缩回 84，所以这里只当「起手」；卡还在不在由 SurfaceControlViewHost 的宿主计数管。
            val dm = root.resources.displayMetrics
            if (barFrameH < 0) barFrameH = root.height
            val h = barFrameH
            val growMin = (8 * dm.density).toInt()
            val growMax = (120 * dm.density).toInt()
            // 卡片展开时状态栏窗会张成满屏（2400）当「点外面收起」的拦截层。
            // 卡片内容画在这层里的 SurfaceView 上（2040 树实测：SurfaceView 1080x730@0,0，
            // 没有子 View），视图树里量不到卡片内框，所以这里按实测固定值走：
            // 卡片占 110..330，卡底 330 → 让位 = 330 − 84 + 8dp(22) = 268px。
            if (h in (basePx + growMin)..(basePx + growMax)) {
                // 窗框还长着 = 还展开着，刷新存活时间（setFrame 之后不一定再有布局）
                barBottomPx = basePx + (78 * dm.density).toInt()
                barBottomAt = now
                stage(barBottomPx)
            } else if (h <= basePx + growMin) {
                barBottomPx = 0
                maybeZero(now)
            }
            // 栏张满屏（2400/通知中心）是拦截层：既不确认也不清零，保持上一拍
            // 心跳放在状态栏窗上：这扇窗一直在，卡片窗被销毁也不会让 App 掉回旧口径
            if (now - lastSentAt >= 500) publish(cardBottomMeasured)
            if (now - lastStateAt > 3000) {
                lastStateAt = now
                snapshot()
            }
        }
        if (ty == 2040) {
            last2040 = java.lang.ref.WeakReference(root)
            measureOngoingGroup(root)
            runCatching { wideSnapshot(root, now) }
            var g = ongoing
            if (g == null || !g.isAttachedToWindow) {
                g = findOngoing(root)
                ongoing = g
            }
            if (g != null && g.isAttachedToWindow) watchOngoing(g)
        }

        // 所有窗型都记账（诊断用）：卡片到底在哪扇窗是这个项目一直没答上的问题。
        // 以前只扫 2000/2038/2040，别的窗型里有 208 高、贴顶的通栏子视图也看不见；
        // 现在不设门，扫到什么都写进「高窗」，但**只有认得出的卡片才 stage**，不影响让位。
        val w0 = screenW
        if (w0 <= 0) return
        if (root.width < w0 * 0.9f && root.height < 1000) return
        val need = w0 * 0.9f

        var bestH = -1
        var bestTop = -1
        var bestDesc = ""
        // ty2040 里卡片入场动画会先后冒出 GradientMaskView(792)、SurfaceView(261)、
        // 最后才是 FlymeOngoingFilterGroup(220)。按「最高」取会把动画中间态当卡片，
        // 底边跟着 792→550→261→220 一路跳。这里单独只认名字带 Ongoing 的那组。
        var onH = -1
        var onTop = -1
        var onDesc = ""
        var hh = -1
        var ht = -1
        var gH = -1
        var gTop = -1
        var gVis = false
        var hVisNow = false
        // 触摸层（TouchHandlingView）本拍的状态
        var touchSeen = false
        var touchVisNow = false
        var touchWNow = -1
        var touchHNow = -1
        var touchAlphaNow = 1f
        var touchClickNow = false
        var touchEnNow = false
        var touchShownNow = false
        var touchViewNow: View? = null
        var hw = -1
        // 广度优先：以前用栈是深搜，2040 第三层那个 SurfaceView 是「靠前的兄弟」，
        // 深搜会先扎进最后一个子树的几百个节点里，260 个额度用光都轮不到它（宿主=-1 就是这么来的）。
        val stack = java.util.ArrayDeque<View>(64)
        stack.addLast(root)
        var visited = 0
        val t0 = android.os.SystemClock.uptimeMillis()
        var cut = ""
        while (stack.isNotEmpty()) {
            if (visited >= SCAN_NODES) { cut = "节点"; break }
            if ((visited and 63) == 0 && android.os.SystemClock.uptimeMillis() - t0 > SCAN_MS) { cut = "超时"; break }
            val v = stack.removeFirst()
            visited++
            val name0 = v.javaClass.simpleName
            // 收起后这组不是消失，而是「还在树上、变成 INVISIBLE / alpha=0」（宽层实采：
            // FlymeOngoingFilterGroup 1080x171@0,0 隐 a=0.00）。所以必须在可见性过滤之前先记账，
            // 它的可见性就是我们一直缺的「卡片开/关」状态量。
            if (ty == 2040 && name0.contains("TouchHandling")) {
                touchSeen = true
                touchWNow = v.width
                touchHNow = v.height
                touchAlphaNow = v.alpha
                touchVisNow = v.visibility == View.VISIBLE && v.alpha > 0.02f
                // 可见性实测「收起时也是显」，所以再盯三个会随状态变的属性
                touchClickNow = v.isClickable
                touchEnNow = v.isEnabled
                touchShownNow = v.isShown
                touchViewNow = v
            }
            if (ty == 2040 && name0 == "FlymeOngoingFilterGroup") {
                gH = v.height
                val gl = IntArray(2)
                runCatching { v.getLocationOnScreen(gl) }
                gTop = gl[1]
                gVis = v.visibility == View.VISIBLE && v.alpha > 0.5f
            }
            val selfVis = v.visibility == View.VISIBLE && v.alpha > 0.02f
            val name = name0
            // QS 面板 / 通知头的小动画和卡片无关，整枝跳过，别把噪声当卡片
            if (name.contains("QS") || name.contains("QuickSettings") || name.contains("StatusBarHeader")) continue
            // 关键：以前这里按「不可见就 continue」剪枝，把整棵子树一起丢了。
            // Flyme 的卡片就是「父容器 INVISIBLE、SurfaceView 照画」——像素由另一个进程
            // 直接合成到 SurfaceView 的 buffer 上，父 View 隐不隐跟画面没关系。
            // 所以遍历一律往下走，可见性只用来记账和排序。
            val w = v.width
            val h = v.height
            // 卡片宿主：SurfaceControlViewHost 挂进来的那块 SurfaceView。
            // 11:13 实测它是 1080x2400 全屏（以前以为 636/730），所以不能再按高度上限过滤。
            // 必须「自己可见」且不是整屏那块：11:34 实测收起状态下，2040 树里仍有一块
            // 1080x2400 的 SurfaceView（透明整屏壳），只按尺寸认会一直判成「卡片开着」，
            // 让位就永远回不来。卡片真正的宿主是 208 上下、跟着内容变高的那一块。
            if (name == "SurfaceView" && selfVis && h in 120..1200 && w >= need) {
                val loc0 = IntArray(2)
                runCatching { v.getLocationOnScreen(loc0) }
                if (h > hh) { hh = h; ht = loc0[1]; hw = w; hVisNow = selfVis }
            }
            if (selfVis && w >= need && h in 60..900) {
                val loc = IntArray(2)
                runCatching { v.getLocationOnScreen(loc) }
                val top = loc[1]
                if (top in -40..600 && h > bestH) {
                    bestH = h
                    bestTop = top
                    bestDesc = name
                }
                if (name.contains("Ongoing") && h > onH) {
                    onH = h
                    onTop = top
                    onDesc = name
                }
                // 卡片宿主：整幅宽的 SurfaceView（实测 636 / 730 高），只在卡片在屏时存在。
                // Ongoing 组只在开/收那 150ms 冒头，稳定挂着时全靠这一层判断「卡还在不在」。
            }
            if (v is ViewGroup) {
                val c = v.childCount
                for (i in 0 until c) stack.addLast(v.getChildAt(i))
            }
        }

        if (ty == 2040) {
            // 触摸层：记变化，不参与判定。数据攒够（展开显、收起隐）再谈驱动让位。
            if (touchSeen) {
                val sig = "${touchVisNow}|${touchClickNow}|${touchEnNow}|${touchShownNow}|$touchHNow|${"%.2f".format(touchAlphaNow)}"
                val changed = sig != touchSig
                touchSig = sig
                touchVis = touchVisNow
                touchW = touchWNow
                touchH = touchHNow
                touchAlpha = touchAlphaNow
                touchClickable = touchClickNow
                touchEnabled = touchEnNow
                touchShown = touchShownNow
                touchWall = System.currentTimeMillis()
                touchUpAt = now
                if (changed) {
                    noteTouch(
                        "触层=" + (if (touchVisNow) "显" else "隐") + " ${touchWNow}x${touchHNow}" +
                            " a=${"%.2f".format(touchAlphaNow)} 点=${if (touchClickNow) "是" else "否"}" +
                            " 用=${if (touchEnNow) "是" else "否"} 示=${if (touchShownNow) "是" else "否"}"
                    )
                    Hooks.log("实况触摸层状态：$sig")
                }
                // 首次抓到就把它的 dispatchTouchEvent 挂上：只计数，不改行为
                if (!touchHooked) {
                    val v = touchViewNow
                    if (v != null) {
                        val n = runCatching {
                            Hooks.hookAll(v.javaClass, "dispatchTouchEvent") { p -> onTouchTap(p) }
                        }.getOrDefault(0)
                        touchHookNote = if (n > 0) "已挂($n)" else "没挂上"
                        touchHooked = n > 0
                        noteTouch("触摸监听$touchHookNote")
                    }
                }
            } else if (touchVis && now - touchUpAt > 3000L) {
                touchVis = false
                noteTouch("触层=消失（3 秒没扫到）")
            }
            hostH = hh
            hostTop = ht
            hostW = hw
            hostVis = hVisNow
            scanVisited = visited
            scanCut = cut
            if (hh >= 100) hostSeenAt = now
            // 宿主在不在 = 卡片在不在：这块 surface 由 Aicy 通过 SurfaceControlViewHost
            // 挂进状态栏窗，卡片收起时它整个被摘掉（实测收起态走完整棵树 430 个节点都没有 SurfaceView）。
            val hostNow = hh >= 100 && hVisNow
            if (hostNow) {
                hostStreak++
                if (!cardLatched) {
                    cardLatched = true
                    cardOpenAt = now
                    stageForce(basePx + 246)
                    noteLatch("宿主开")
                    // 开卡这一拍把触摸层的属性留档：人点开卡就收，诊断抓不到现场，只能自己记
                    noteTouch("开卡瞬间 触层=" + touchStateText())
                    ev("宿主 SurfaceView 在场 ${hw}x${hh} → 展开")
                }
            } else {
                hostStreak = 0
                if (cardLatched && hostSeenAt > 0 && now - hostSeenAt > 800) {
                    cardLatched = false
                    stageForce(0)
                    noteLatch("宿主关")
                    noteTouch("收卡瞬间 触层=" + touchStateText())
                    ev("宿主 SurfaceView 不在 → 收起")
                }
            }
            bestH = onH
            bestTop = onTop
            bestDesc = if (onH > 0) onDesc else ""
            groupH = gH
            groupVisible = gVis && gH >= 180
            if (groupVisible) lastGroupVisibleAt = now
            // 组在稳定展开态也是「隐 a=0」（两次实测都是开卡后 420ms 变隐），
            // 所以不能拿它的可见性当收起信号，这里只记录不动作。
            if (onH > 0) {
                hostSeenAt = now
                if (!cardOn) {
                    cardOn = true
                    burstMaxH = onH
                    dumpShade(root)
                } else if (onH > burstMaxH) {
                    burstMaxH = onH
                }
            }
        }

        // 卡片收起时这扇窗里就没通栏子 View 了：必须把旧值清掉，
        // 否则「236@63」会一直留着，看起来永远在展开。
        if (bestH < 0) {
            // 卡收掉时整扇浮层可能连动画都不演（切去设置 / 回桌面就直接没了），
            // 这时 Ongoing 组永远不会再来一簇。用宿主 SurfaceView 的在场当「卡还在」，
            // 1.5 秒没见到它就收位，不然会一直挂在下移状态。
            val prev0 = synchronized(tallOf) { tallOf[root] }
            if (prev0 != null && prev0[0] > 0) {
                synchronized(tallOf) { tallOf.remove(root) }
                ev("高 ty$ty ${prev0[0]}→0")
                if (ty == CARD_TY || cardDesc.contains("Ongoing")) endCardBurst()
            }
            return
        }
        val prev = synchronized(tallOf) { tallOf[root] }
        val isCardNow = ty == CARD_TY || bestDesc.contains("Ongoing")
        // 卡片候选不能因为「高度没变」就提前 return：它刚加进来那一刻 getLocationOnScreen
        // 常常还是 0（没走完第一帧布局），高度却已经是 220。于是量出来 bottom=220，
        // 而屏幕上卡片实际是 110..330 —— 少了整整一截，让位自然压不住。
        // 所以候选每次扫描都重新取一次位置，位置变了就重发。
        if (!isCardNow && prev != null && kotlin.math.abs(prev[0] - bestH) < 6) return
        // 卡片几何没变也不能直接 return：stage() 里「稳定 150ms 才下发」要靠每帧都喂一次，
        // 一旦这里提前退出，待定值永远等不到第二拍（09:07:59 量到 b330 却始终没采用就是这么来的）。
        if (isCardNow && prev != null && prev[0] == bestH && prev[1] == bestTop) {
            val topFloor0 = (40 * root.resources.displayMetrics.density).toInt()
            val top0 = if (bestTop < 40) topFloor0 else bestTop
            if (bestH in 60..400) {
                cardSeenAt = android.os.SystemClock.uptimeMillis()
                stage((top0 + bestH).coerceAtMost(800))
            }
            return
        }
        synchronized(tallOf) { tallOf[root] = intArrayOf(bestH, bestTop, ty) }
        if (ty == 2000) barRootRef = java.lang.ref.WeakReference(root)
        synchronized(tallName) { tallName[root] = bestDesc }
        cardH = bestH
        cardTop = bestTop
        cardTy = ty
        cardDesc = bestDesc
        cardAt = System.currentTimeMillis()
        ev("高 ty$ty ${prev?.get(0) ?: "?"}→$bestH $bestDesc@t$bestTop")
        // 卡片不一定在 ty2038：08:11 的锁屏诊断里，实况那一组是
        // ty2040 的 FlymeOngoingFilterGroup，220 高、贴在 t0。按名字认，别只认窗型。
        if (isCardNow) {
            // 卡片刚加进来那一帧 getLocationOnScreen 还是 0（布局没走完），但高度已经是 220。
            // 按 08:11 截图实测，卡片真正占 122..330（2 行卡，高 208~220），
            // 也就是这组 View 的顶边在 110 左右，而不是 0。所以顶边量到 0 时按 40dp 兜底，
            // 不然会让少 110px，胶囊下移后照样被压住。
            val topFloor = (40 * root.resources.displayMetrics.density).toInt()
            val top = if (bestTop < 40) topFloor else bestTop
            val b = if (bestH in 60..400) (top + bestH).coerceAtMost(800) else 0
            noteCardSample(bestTop, bestH, b, bestDesc)
            if (b > 0) cardSeenAt = android.os.SystemClock.uptimeMillis()
            stage(b)
        }
    }

    /** 卡片候选的 (顶,高,底) 采样，去重留最近 6 条，诊断里看它到底落在哪 */
    private val cardSamples = ArrayDeque<String>(30)
    private val sampleFmt = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    private fun noteCardSample(top: Int, h: Int, bottom: Int, desc: String) {
        val s = "t$top+h$h=b$bottom ${desc.take(16)}"
        synchronized(cardSamples) {
            if (cardSamples.firstOrNull()?.substringAfter(' ') == s) return
            cardSamples.addFirst(sampleFmt.format(java.util.Date()) + " " + s)
            while (cardSamples.size > 30) cardSamples.removeLast()
        }
    }

    /**
     * 把 ty2040（通知栏）整棵树抓一份：类名 + 像素框 + 可见性 + 透明度。
     * 卡片是点开才出现的，人点不到诊断，所以在「卡片刚出现」那一刻由探针自己抓。
     */
    /** 开卡那一刻的宽层清单：和收起态对比，才知道哪一层是「只有卡片在屏时才有」的 */
    @Volatile
    private var shadeWide = "还没采"

    private fun dumpShade(root: View) {
        val sb = StringBuilder()
        val wb = StringBuilder()
        val needW = screenW * 0.9f
        var n = 0
        fun walk(v: View, d: Int) {
            if (n >= 90 || sb.length > 2600) return
            n++
            val loc = IntArray(2)
            runCatching { v.getLocationOnScreen(loc) }
            sb.append("  ".repeat(minOf(d, 7)))
                .append(v.javaClass.simpleName)
                .append(' ').append(v.width).append('x').append(v.height)
                .append('@').append(loc[0]).append(',').append(loc[1])
                .append(if (v.visibility == View.VISIBLE) " 显" else " 隐")
            if (v.alpha < 0.99f) sb.append(" a=").append("%.2f".format(v.alpha))
            sb.append('\n')
            if (needW > 0 && v.width >= needW && v.height >= 40 && wb.length < 420) {
                if (wb.isNotEmpty()) wb.append(" / ")
                wb.append(v.javaClass.simpleName).append(' ').append(v.width).append('x').append(v.height)
                    .append('@').append(loc[0]).append(',').append(loc[1])
                    .append(if (v.visibility == View.VISIBLE) "显" else "隐")
                if (v.alpha < 0.99f) wb.append("a=").append("%.2f".format(v.alpha))
            }
            if (v is ViewGroup) {
                val c = v.childCount
                for (i in 0 until c) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(root, 0)
        shadeTree = sb.toString().trim()
        shadeWide = if (wb.isEmpty()) "无" else wb.toString()
    }

    fun shadeTreeText(): String = shadeTree.replace("\n", " ‖ ")

    /** 宽层快照：每 2.5 秒一次，不限可见性、不限高度，专门回答「卡片收掉后这些层还在不在」 */
    @Volatile
    private var wideText = "还没采"
    @Volatile
    private var wideAt = 0L
    @Volatile
    private var wideCount = 0

    private fun wideSnapshot(root: View, now: Long) {
        if (now - wideAt < 2500L) return
        wideAt = now
        val w0 = screenW
        if (w0 <= 0) return
        val need = w0 * 0.9f
        val sb = StringBuilder()
        var n = 0
        var total = 0
        val q = java.util.ArrayDeque<View>(64)
        q.addLast(root)
        while (q.isNotEmpty() && total < 4000) {
            val v = q.removeFirst()
            total++
            val w = v.width
            val h = v.height
            if (w >= need && h >= 40) {
                if (n < 10) {
                    if (n > 0) sb.append(" / ")
                    val loc = IntArray(2)
                    runCatching { v.getLocationOnScreen(loc) }
                    sb.append(v.javaClass.simpleName).append(' ').append(w).append('x').append(h)
                        .append('@').append(loc[0]).append(',').append(loc[1])
                        .append(if (v.visibility == View.VISIBLE) "显" else "隐")
                    if (v.alpha < 0.99f) sb.append("a=").append("%.2f".format(v.alpha))
                    n++
                }
            }
            if (v is ViewGroup) {
                val c = v.childCount
                for (i in 0 until c) q.addLast(v.getChildAt(i))
            }
        }
        wideCount = total
        wideText = if (sb.isEmpty()) "无" else sb.toString()
    }

    fun wideTextOut(): String = wideText + "（节点$wideCount）"

    fun cardSamplesText(): String =
        synchronized(cardSamples) { if (cardSamples.isEmpty()) "无" else cardSamples.joinToString(" ‖ ") }

    /**
     * 卡片底边：实况展开时，状态栏窗会张成满屏（2400）当「点外面收起」的拦截层，
     * 卡片是这棵树里的一个通栏子 View。取「通栏 + 顶边在 40~800 + 高≥20」的子 View 中最靠下的底边，
     * 就是卡片真正压到哪儿。没张满屏时底边就等于状态栏高度。
     */
    private fun measureBottom(root: View) {
        val w0 = screenW
        if (w0 <= 0) return
        val need = w0 * 0.9f
        // 张满屏（卡片展开时的「点外面收起」拦截层）时，root.height 是 2400，
        // 绝不能拿它当卡底——那会把胶囊直接推到屏幕中间。没量到就保持上一拍。
        val expanded = root.height > 1000
        var bottom = if (expanded) 0 else root.height
        if (expanded) {
            val stack = ArrayList<View>(48)
            stack.add(root)
            var n = 0
            var best = 0
            while (stack.isNotEmpty() && n < SCAN_NODES) {
                val v = stack.removeAt(stack.size - 1)
                n++
                if (v.visibility != View.VISIBLE) continue
                val name = v.javaClass.simpleName
                if (name.contains("QS") || name.contains("QuickSettings") || name.contains("StatusBarHeader")) continue
                val w = v.width
                val h = v.height
                if (w >= need && h >= 20) {
                    val loc = IntArray(2)
                    runCatching { v.getLocationOnScreen(loc) }
                    val top = loc[1]
                    if (top in 40..800) {
                        val b = top + h
                        if (b in 85..900 && b > best) best = b
                    }
                }
                if (v is ViewGroup) {
                    val c = v.childCount
                    for (i in 0 until c) stack.add(v.getChildAt(i))
                }
            }
            if (best > 0) bottom = best else return
        }
        if (kotlin.math.abs(bottom - cardBottom) < 4) return
        val old = cardBottom
        cardBottom = bottom
        cardAt = System.currentTimeMillis()
        ev("底 $old→$bottom 栏=${root.height}")
    }

    /** 稳态快照：把当下的关键几何记一条，方便事后对时间线 */
    private fun snapshot() {
        val g = ongoing
        val gh = g?.height ?: -1
        var gt = -1
        if (g != null) {
            val loc = IntArray(2)
            runCatching { g.getLocationOnScreen(loc) }
            gt = loc[1]
        }
        val kids = (g as? ViewGroup)?.childCount ?: 0
        val tall = synchronized(tallOf) {
            tallOf.values.take(6).joinToString(" ") { "ty${it[2]}=${it[0]}@${it[1]}" }
        }
        synchronized(stateHist) {
            stateHist.add(
                "${fmt.format(java.util.Date())} 底=$cardBottom 组=$gh@t$gt(n$kids) 栏=$lastBarH $tall"
            )
            while (stateHist.size > 8) stateHist.removeAt(0)
        }
    }

    /**
     * 上屏前的去抖。
     *
     * 16:56 实测：卡片展开的那几十毫秒里，这扇窗的通栏子视图会在 236 和 0 之间连翻八次
     * （帧与帧之间候选时有时无），照原样推给 App 就是胶囊上下无限跳。
     * 规则：有高度的值变化 ≥8px 才推；0 必须连续 150ms 才认（挡住动画中的瞬时 0）。
     */
    /** 待确认的卡底与它第一次出现的时间（稳定 150ms 才认） */
    private var pendingBottom = Int.MIN_VALUE
    private var pendingSince = 0L

    /**
     * 卡片的一「簇」结束了（Ongoing 组消失）。
     *
     * 实测这张卡只在两种时刻冒出这组 View：点开（升到 220 收尾）和点收（171→105→0）。
     * 稳定挂着的时候组是不存在的（2040 树里卡片画在 SurfaceView 上，没有子 View）。
     * 所以不能用「组一直在」当展开信号，改成：一簇里最高 ≥200 就算展开，否则算收起。
     * 展开后一直保持，直到下一簇把它判成收起——这样中间不再有任何插值可以抖。
     */
    private fun endCardBurst() {
        val maxH = burstMaxH
        burstMaxH = 0
        cardSeenAt = 0L
        cardOn = false
        val now = android.os.SystemClock.uptimeMillis()
        if (maxH >= 200) {
            // 簇只记账，不再驱动让位。
            // 13:01 实测：没有实况卡的时候，通知栏每次动画都会冒一簇 220，
            // 于是「开 → 800ms 后宿主不在 → 关」一轮一轮地翻，让位史成了 268/0 抖动。
            // 开合只认真正画卡片那一侧（Aicy 的 SCVH setView/release，或可见的宿主 SurfaceView）。
            lastGroupVisibleAt = now
            noteLatch("${maxH}簇")
            ev("卡簇 maxH=$maxH（只记录，不驱动让位）")
            return
        }
        // 刚展开 1.2 秒内的小簇不当作收起：卡片刚出来时会再闪几帧小高度，
        // 之前就是这些闪烁把刚落下的让位立刻清成了 0（09:27:12 那次）。
        if (cardLatched && now - cardOpenAt < 1200L) {
            noteLatch("${maxH}忽")
            ev("卡簇 maxH=$maxH 忽略（刚展开 ${now - cardOpenAt}ms）")
            return
        }
        cardLatched = false
        stageForce(0)
        noteLatch("${maxH}关")
        ev("卡簇 maxH=$maxH → 收起")
        mainHandler.removeCallbacks(poller)
    }

    /** 不受「稳 150ms」约束的一次性下发：只在开/收的判定上用 */
    private fun stageForce(bottom: Int) {
        pendingBottom = Int.MIN_VALUE
        if (bottom <= 0) {
            cardBottomMeasured = 0
            if (lastSentBottom != 0) publish(0)
            return
        }
        cardBottomMeasured = bottom
        if (kotlin.math.abs(bottom - lastSentBottom) >= 8) publish(bottom)
    }

    private fun stage(bottom: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        // 卡片已经判定为展开、还挂着的时候，任何归零都不认：
        // 状态栏窗一直是 84，maybeZero() 每帧都在旁边喊「没卡，归零」，
        // 330 刚下发就被它清掉（这就是之前「量到了却始终 0px」的根源）。
        // 真正的收起走 endCardBurst() → stageForce(0)，不吃这条限制。
        if (cardLatched) return
        // 状态栏窗（ty2000）每帧都会按自己的高度兜底一次（84/242），
        // 卡片刚报 330 的下一毫秒就被这条更小的值盖回去（08:53:40.680 底 330→84 就是这么来的）。
        // 卡片刚出现 600ms 内，不许更小的非零值把它压掉；0 仍然放行（收卡要能立刻归零）。
        if (bottom > 0 && cardBottomMeasured > 0 && bottom < cardBottomMeasured &&
            now - cardSeenAt < 600L
        ) return
        if (bottom <= 0) {
            if (zeroSince == 0L) zeroSince = now
            if (now - zeroSince >= 150L && lastSentBottom != 0) {
                cardBottomMeasured = 0
                publish(0)
            }
            return
        }
        zeroSince = 0L
        if (kotlin.math.abs(bottom - cardBottomMeasured) < 8) {
            // 和当前值基本一致：这就是稳态，清掉待定值
            pendingBottom = Int.MIN_VALUE
            return
        }
        // 收卡动画会让同一个 Ongoing 组从 220 一路缩到 171、105、0（每档只活 60~80ms），
        // 以前一帧一变就推，胶囊就跟着抽。现在值必须「稳住 150ms」才认，
        // 动画中间态过不了这一关，稳态和真正的开/收才过得去。
        if (bottom != pendingBottom) {
            pendingBottom = bottom
            pendingSince = now
            return
        }
        if (now - pendingSince < 150L) return
        pendingBottom = Int.MIN_VALUE
        cardBottomMeasured = bottom
        if (kotlin.math.abs(bottom - lastSentBottom) >= 8) publish(bottom)
    }

    /**
     * 把卡底推给 App：走 `CapsuleClockProvider` 的 binder 直连（不是广播），
     * 展开/收起的那一帧就能到，App 的让位跟着这一帧走。
     * 另外每 500ms 打一次心跳，免得 App 那边超时退回无障碍的旧口径。
     */
    private fun publish(bottom: Int) {
        // 卡片进程（Aicy / 系统界面工具 / 桌面）没有状态栏树，扫文字不能挂在量树那条路上，
        // 必须在这里独立跑一遍：它遍历的是本进程所有窗口，不需要任何根视图。
        runCatching { scanTopTexts() }
        val now = android.os.SystemClock.uptimeMillis()
        if (bottom == lastSentBottom && now - lastSentAt < 500) return
        lastSentBottom = bottom
        lastSentAt = now
        cardBottom = if (bottom > 0) bottom else basePx
        // 缓存住 Application：currentApplication 偶尔会返回 null，导致心跳整段静默失败、
        // App 端判「探针不新鲜」后掉回条数兜底（07:14 那次 77dp 就是这么来的）
        val ctx = appCtx ?: Hooks.currentApplication()?.also { appCtx = it }
        if (ctx == null) {
            if (postFails++ < 3) Hooks.log("卡片探针[$role]：publish 放弃 ctx=null bottom=$bottom")
            return
        }
        // binder 调用不能压在 SystemUI 的绘制线程上：扔给一条专用线程发，丢一两次也无所谓（有 500ms 心跳）
        runCatching {
            poster.execute {
                val ok = runCatching {
                    val b = android.os.Bundle().apply {
                        putInt("bottom", bottom)
                        putString("role", role)
                        // 卡窗在不在屏，跟 bottom 一起送：App 那边断档时靠它按住让位
                        putInt("card2005", card2005Bottom())
                        putInt("rowBottom", rowBottomNow)
                        putBoolean("shadeVis", shadeVisible)
                        putBoolean("sbVis", sbVisible)
                        putInt("pillX", pillCx)
                        putInt("pillY", pillCy)
                        // 自己这个进程里「屏幕上部的文字」：卡片不在 SystemUI 的视图里，
                        // 那就只能去 Aicy / 系统界面工具 / 桌面这三个进程里按文字找。
                        putString("note", procTag() + " 顶=" + cap(topTexts, 110) + " 大=" + cap(bigHint, 90))
                    }
                    ctx.contentResolver.call(CapsuleClockProvider.URI, "probe_state", null, b)
                }
                // 只记前几次：成功/失败各留一条，之后安静（心跳 500ms 一次，不能刷屏）
                val good = ok.isSuccess
                if (ok.isFailure) {
                    if (postFails++ < 3) Hooks.log("卡片探针[$role]：publish 失败 bottom=$bottom ex=${ok.exceptionOrNull()}")
                } else if (postOk++ < 3) {
                    Hooks.log("卡片探针[$role]：publish 成功 bottom=$bottom")
                }
            }
        }
    }

    private fun watchBar(root: View) {
        val h = root.height
        if (h == lastBarH) return
        val old = lastBarH
        lastBarH = h
        ev("栏 $old→$h")
        // 状态栏窗被撑成整屏 = 通知栏/实况展开的那一下。卡片自身开合（宿主 SurfaceView）
        // 经常认不出来（这轮跑了 12 秒、宿主恒 -1），所以在这里也留一份触摸层现场。
        if (h >= 1000 || old >= 1000) {
            noteTouch("栏${old}→${h} 触层=" + touchStateText())
        }
    }

    private fun findOngoing(root: View): View? {
        val stack = ArrayList<View>(64)
        stack.add(root)
        var n = 0
        while (stack.isNotEmpty() && n < 400) {
            val v = stack.removeAt(stack.size - 1)
            n++
            if (v.javaClass.simpleName.contains("Ongoing")) return v
            if (v is ViewGroup) {
                val c = v.childCount
                for (i in 0 until c) stack.add(v.getChildAt(i))
            }
        }
        return null
    }

    private fun watchOngoing(g: View) {
        val h = g.height
        val loc = IntArray(2)
        runCatching { g.getLocationOnScreen(loc) }
        val top = loc[1]
        if (h == lastOnH && kotlin.math.abs(top - lastOnTop) < 4) return
        val oh = lastOnH
        lastOnH = h
        lastOnTop = top
        ev("组 ${oh}→${h}@t$top")
    }

    private fun note(line: String) {
        synchronized(hist) {
            hist.add("${fmt.format(java.util.Date())} $line")
            while (hist.size > MAX) hist.removeAt(0)
        }
    }

    private fun ev(line: String) {
        synchronized(evHist) {
            evHist.add("${fmt.format(java.util.Date())} $line")
            while (evHist.size > EV_MAX) evHist.removeAt(0)
        }
    }

    /**
     * 字段截断：诊断曾经涨到 8 万字，全是「整棵视图树 × 8 条历史」这种原样堆叠。
     * 每条历史留个前缀够认状态就行，尾巴标出还省了多少字，不静默丢。
     */
    private fun cap(s: String, n: Int): String =
        if (s.length <= n) s else s.take(n) + "…+" + (s.length - n)

    fun summary(): String {
        if (!installed) return "卡片探针未装"
        val tall = synchronized(tallOf) {
            if (tallOf.isEmpty()) "无"
            else tallOf.entries.take(6).joinToString(" ") { e ->
                val n = synchronized(tallName) { tallName[e.key] ?: "" }
                "ty${e.value[2]}=${e.value[0]}@${e.value[1]}${if (n.isBlank()) "" else "($n)"}"
            }
        }
        val evs = synchronized(evHist) {
            if (evHist.isEmpty()) "无" else evHist.joinToString(" ； ")
        }
        val now = if (cardAt > 0L) fmt.format(java.util.Date(cardAt)) else "未采"
        val st = synchronized(stateHist) {
            if (stateHist.isEmpty()) "无" else stateHist.joinToString(" ； ")
        }
        val notes = synchronized(hist) {
            if (hist.isEmpty()) "无" else hist.takeLast(6).joinToString(" ； ")
        }
        // 诊断太长，手机端粘贴到尾部会被截掉（视层原本就排在最后，好几次整段丢失）。
        // 把「谁画了卡」这几项提到最前面，截断也截不到它们。
        // 最要紧的三项排最前：卡片那颗 View 的实测坐标、状态栏树里的高子视图。
        // 后面几个字段又长又是历史，手机端一粘就断，别让它们挡在前面。
        val head = "胶囊View:$pillDesc 底=$pillBottom ｜ 组视:$ongoingDesc ｜ 495底:${sub495Bottom} ｜ 卡行:${cap(shadeRow, 300)} ｜ 行频:${cap(rowFastText(), 420)} ｜ 行态:a=${String.format(java.util.Locale.US, "%.2f", lastRowAlpha)} y=$lastRowY ｜ 栏窗高=${barWinH}/根=${barRootH}[role=$role run=$fastRunning now=${rowBottomNow} left=${if (fastRunning) ((FAST_MS - (android.os.SystemClock.uptimeMillis() - fastStartAt)) / 1000) else -1}s] ｜ 卡行史:${cap(shadeRowHistText(), 520)} ｜ 卡态史:${cap(cardStateText(), 900)} ｜ 顶文字:${cap(topTexts, 420)} ｜ 顶文字史:${cap(topTextHistText(), 320)} ｜ " +
            "实况树:${cap(barTree, 240)} ｜ " +
            "实况树史:${cap(synchronized(treeHist) { if (treeHist.isEmpty()) "无" else treeHist.joinToString(" ； ") }, 420)} ｜ " +
            "视层:${cap(winSig(), 300)} ｜ 卡窗:${cardWinSig()} 卡窗史:${cap(cardWinText(), 240)} ｜ "
        val out = "卡片探针 ${BuildTag.DIAG_BUILD} ｜ " + head +
            "hooks=$hookCount vr=$rootCalls setView=$setViewCalls crop=$cropHits " +
            "底=$cardBottom 卡=ty$cardTy ${cardH}@${cardTop}($cardDesc) @$now ｜ " +
            "setView最近=$lastSetView 卡host=$cardHostCount 栏脉冲=${barBottomPx} ｜ " +
            "栏帧=$barFrameH 卡帧=$frameCardBottom@${if (frameCardAt > 0) fmt.format(java.util.Date(frameCardAt)) else "未采"} ｜ 高窗:$tall 高窗史:${cap(tallText(), 160)} 卡底=${LiveReserve.cardBottomPx()} ｜ " +
            "组=${lastOnH}@t${lastOnTop} 栏=$lastBarH ｜ 触层=${touchStateText()} 事件=${touchEvents}(${touchLastEvent}) 监听=$touchHookNote 触层史:${cap(touchText(), 200)} ｜ 实况时段:${cap(spanText(), 160)} ｜ 视层史:${cap(winTraceText(), 280)} ｜ 锁存=${if (cardLatched) "开" else "关"} 组态=${if (groupVisible) "显" else "隐"}${groupH} 轮询=${pollTicks} 簇=$burstMaxH 走=$scanVisited${if (scanCut.isNotEmpty()) "截=$scanCut" else ""} 宿主=${if (hostH > 0) "${hostW}x${hostH}" else "-1"}@${hostTop}${if (hostH > 0 && !hostVis) "隐" else ""}${if (hostSeenAt > 0) "·${(android.os.SystemClock.uptimeMillis() - hostSeenAt)}ms前" else ""} 簇记:${cap(latchText(), 140)} ｜ 宽层:${cap(wideTextOut(), 120)} ｜ 卡采样:${cap(cardSamplesText(), 160)} ｜ 开时宽层:$shadeWide ｜ 2040树:${cap(shadeTreeText(), 160)} ｜ 快照:${cap(st, 200)} ｜ 事件:${cap(evs, 200)} ｜ 备注:${cap(notes, 200)}"
        // 硬顶：手机端一粘就断，长也没人看。核心项都在前面，截的是尾巴。
        return if (out.length <= 2200) out else out.take(2200) + "…[共${out.length}字，已截断]"
    }

    fun historyText(): String = synchronized(stateHist) {
        if (stateHist.isEmpty()) "无" else stateHist.joinToString("\n")
    }
}
