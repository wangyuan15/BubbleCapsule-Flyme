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
        val sb = StringBuilder()
        var n = 0
        for (i in views.indices) {
            val v = views[i] ?: continue
            if (!v.isAttachedToWindow || v.width <= 0) continue
            val ty = ps.getOrNull(i)?.type ?: 0
            if (n >= 9) break
            n++
            if (sb.isNotEmpty()) sb.append(" / ")
            sb.append(ty).append(':').append(v.width).append('x').append(v.height)
            val px = ps.getOrNull(i)?.x ?: 0
            val py = ps.getOrNull(i)?.y ?: 0
            if (px != 0 || py != 0) sb.append('@').append(px).append(',').append(py)
            val cn = v.javaClass.simpleName
            if (cn.isNotEmpty() && cn.length <= 40) sb.append('(').append(cn).append(')')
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

    private fun watchCardSpan() {
        // 起点不能盯窗口高度：那扇窗一直是 84，495 在它里面（ty2000 的一个 495 高子 View）。
        // 也不能走「最佳卡片候选」：那个选择器会锁到 FlymeOngoingFilterGroup(ty2040) 上，
        // 16:50:45 之后就再没报过 495，卡片明明在屏却被判成不在屏。
        // 直接从窗口表里取类型 2000 那扇窗最高的子 View。
        barChildH = synchronized(tallOf) {
            tallOf.values.filter { it[2] == 2000 }.maxOfOrNull { it[0] } ?: 0
        }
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

    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "live-card-probe").apply { isDaemon = true }
    }

    /** Flyme 实况卡片所在的窗类型 */
    private const val CARD_TY = 2038

    /** 本进程的角色：bar = SystemUI；card = 画卡片那个进程（Aicy 建议） */
    private var role = "bar"

    fun install(cl: ClassLoader, roleName: String = "bar") {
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
        Hooks.log("卡片探针：hooks=$hookCount（ViewRootImpl=${vri != null}）")
        mainHandler.postDelayed(idleTicker, 3000L)
        mainHandler.postDelayed(recorder, 500L)
        if (role == "card") {
            startCardHeartbeat()
            sendHello()
        }
    }

    /**
     * 装载回执：诊断里要能分清「Aicy 进程压根没装」和「装上了但没找到卡」。
     * 以前两种情况都显示「还没回」，等于白跑一轮。
     */
    private fun sendHello() {
        val ctx = appCtx ?: Hooks.currentApplication()?.also { appCtx = it } ?: return
        sender.execute {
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
    private fun startCardHeartbeat() {
        sender.execute {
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
        }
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
        if (w >= screenW * 0.9f && h in 60..400) {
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
        val ty = tyOf[root] ?: return
        val screen = screenW
        if (screen <= 0) return
        if (w < screen * 0.9f) return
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

    private fun scan(root: View, ty: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val last = scanOf[root] ?: 0L
        if (now - last < SCAN_GAP_MS) return
        scanOf[root] = now

        if (ty == 2000) {
            watchBar(root)
            measureBottom(root)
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
        val now = android.os.SystemClock.uptimeMillis()
        if (bottom == lastSentBottom && now - lastSentAt < 500) return
        lastSentBottom = bottom
        lastSentAt = now
        cardBottom = if (bottom > 0) bottom else basePx
        // 缓存住 Application：currentApplication 偶尔会返回 null，导致心跳整段静默失败、
        // App 端判「探针不新鲜」后掉回条数兜底（07:14 那次 77dp 就是这么来的）
        val ctx = appCtx ?: Hooks.currentApplication()?.also { appCtx = it } ?: return
        // binder 调用不能压在 SystemUI 的绘制线程上：扔给一条专用线程发，丢一两次也无所谓（有 500ms 心跳）
        runCatching {
            sender.execute {
                runCatching {
                    val b = android.os.Bundle().apply {
                        putInt("bottom", bottom)
                        putString("role", role)
                    }
                    ctx.contentResolver.call(CapsuleClockProvider.URI, "probe_state", null, b)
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
        return "卡片探针 ${BuildTag.DIAG_BUILD} hooks=$hookCount vr=$rootCalls setView=$setViewCalls crop=$cropHits " +
            "底=$cardBottom 卡=ty$cardTy ${cardH}@${cardTop}($cardDesc) @$now ｜ " +
            "setView最近=$lastSetView 卡host=$cardHostCount 栏脉冲=${barBottomPx} ｜ " +
            "栏帧=$barFrameH 卡帧=$frameCardBottom@${if (frameCardAt > 0) fmt.format(java.util.Date(frameCardAt)) else "未采"} ｜ 高窗:$tall 高窗史:${tallText()} 卡底=${LiveReserve.cardBottomPx()} ｜ " +
            "组=${lastOnH}@t${lastOnTop} 栏=$lastBarH ｜ 触层=${touchStateText()} 事件=${touchEvents}(${touchLastEvent}) 监听=$touchHookNote 触层史:${touchText()} ｜ 卡窗=${cardWinSig()} 卡窗史:${cardWinText()} ｜ 实况时段:${spanText()} ｜ 视层:${winSig()} ｜ 视层史:${winTraceText()} ｜ 锁存=${if (cardLatched) "开" else "关"} 组态=${if (groupVisible) "显" else "隐"}${groupH} 轮询=${pollTicks} 簇=$burstMaxH 走=$scanVisited${if (scanCut.isNotEmpty()) "截=$scanCut" else ""} 宿主=${if (hostH > 0) "${hostW}x${hostH}" else "-1"}@${hostTop}${if (hostH > 0 && !hostVis) "隐" else ""}${if (hostSeenAt > 0) "·${(android.os.SystemClock.uptimeMillis() - hostSeenAt)}ms前" else ""} 簇记:${latchText()} ｜ 宽层:${wideTextOut()} ｜ 卡采样:${cardSamplesText()} ｜ 开时宽层:$shadeWide ｜ 2040树:${shadeTreeText()} ｜ 快照:$st ｜ 事件:$evs ｜ 备注:$notes"
    }

    fun historyText(): String = synchronized(stateHist) {
        if (stateHist.isEmpty()) "无" else stateHist.joinToString("\n")
    }
}
