package com.example.dynamicislandxposed

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 胶囊测试台。
 *
 * 六个键对应六种胶囊，再加「4大+4小同拍」和「4大→4小接续」两套满载时序。
 * 全部通过 [IslandOverlayService] 调真实渲染器，所以看到的动画就是线上那一套，
 * 不存在「测试页好看、真机不一样」。
 *
 * 数据全带 `【测】` 前缀，清空只清这些，真实通知一条不动。
 */
class CapsuleTestActivity : AppCompatActivity() {

    private lateinit var info: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: android.widget.ScrollView
    private val handler = Handler(Looper.getMainLooper())
    private val logTick = object : Runnable {
        override fun run() {
            refreshLog()
            // 画法这一行要跟着当前帧走：光靠点击刷新会停在上一轮的结论上
            runCatching { refreshInfo() }
            handler.postDelayed(this, 700L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        // Android 13+ 发通知要运行时授权：没授权时 notify() 不抛异常但什么都不显示，
        // 实况自测就会表现成「发=true，系统里查不到」。
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0x4c)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshInfo()
        handler.removeCallbacks(logTick)
        handler.post(logTick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(logTick)
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF4F5F9.toInt())
            setPadding(dp(16), dp(10), dp(16), dp(14))
        }

        // 顶栏
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(22), 0, dp(6))
        }
        header.addView(TextView(this).apply {
            text = "‹"
            textSize = 30f
            setTextColor(0xFF17181C.toInt())
            setPadding(0, 0, dp(8), dp(6))
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = "胶囊测试台"
            textSize = 19f
            setTextColor(0xFF17181C.toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(this).apply {
            text = "清空数据"
            textSize = 13f
            setTextColor(0xFF6B7280.toInt())
            setPadding(dp(10), dp(6), dp(4), dp(6))
            setOnClickListener {
                // 清数据不能只清队列：测试留下的通话/音乐/下载大胶囊、宿主小面板
                // 和 App 行面板也要一起收，否则会看到“已清空”但屏上还挂着一堆旧窗。
                startService(Intent(this@CapsuleTestActivity, IslandOverlayService::class.java).apply {
                    action = IslandOverlayService.ACTION_TEST_CAPSULE
                    putExtra(IslandOverlayService.EXTRA_TEST_KIND, "clear")
                })
                toast("测试数据已清空")
                refreshInfo()
            }
        })
        root.addView(header)

        // 左上角：复制 / 清空（只针对链路日志，不动测试数据）
        val logTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        logTools.addView(chip("复制") { copyLog() })
        logTools.addView(chip("清空") { clearLog() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginStart = dp(8)
        })
        root.addView(logTools)

        // 说明 + 当前状态
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFFFFFF.toInt(), 18f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        info = TextView(this).apply {
            textSize = 12.5f
            setTextColor(0xFF8A8F9C.toInt())
            setPadding(0, 0, 0, 0)
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        card.addView(info)
        root.addView(card)

        // 中间：胶囊链路日志（实时）
        val logCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xFFFFFFFF.toInt(), 18f)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = dp(10) }
        }
        logCard.addView(TextView(this).apply {
            text = "胶囊链路日志"
            textSize = 12.5f
            setTextColor(0xFF9AA0AC.toInt())
            setPadding(dp(2), 0, 0, dp(6))
        })
        logView = TextView(this).apply {
            textSize = 10.5f
            setTextColor(0xFF3A3F4A.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextIsSelectable(true)
        }
        logScroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            addView(logView)
        }
        logCard.addView(logScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        root.addView(logCard)

        // 底部两排按键
        root.addView(buttonRow(
            listOf(
                "音乐岛胶囊" to "music",
                "下载胶囊" to "download",
                "新消息大胶囊" to "message",
                "电话胶囊" to "call"
            )
        ), rowParams())
        root.addView(buttonRow(
            listOf(
                "应用小胶囊" to "app_rows",
                "联系人小胶囊" to "contact_rows",
                "4大+4小同拍" to "burst"
            )
        ), rowParams(extraTop = dp(10)))
        // 宿主大胶囊 POC：验证 SystemUI 单窗四行，不影响默认路由。
        root.addView(buttonRow(
            listOf(
                "宿主1行" to "host_big_1",
                "宿主2行" to "host_big_2",
                "宿主4行" to "host_big_4",
                "收宿主大" to "host_big_off"
            )
        ), rowParams(extraTop = dp(10)))
        // 承载四档：一排全放，设置页只露「自动」，这里才切得到
        root.addView(buttonRow(
            listOf(
                "强制UI" to "inject_on",
                "强制API" to "inject_api",
                "强制自绘" to "inject_app",
                "回到自动" to "inject_off"
            )
        ), rowParams(extraTop = dp(10)))
        root.addView(buttonRow(
            listOf(
                "实况1行" to "live_1",
                "实况2行" to "live_2",
                "自动点开" to "live_auto",
                "点胶囊" to "tap_pill",
                "收掉实况" to "live_off",
                "收掉下载" to "download_off"
            )
        ), rowParams(extraTop = dp(10)))
        // 模拟宿主发 CLOSE：专门验收 366 的“宿主来源不再回声”，不是真实宿主操作。
        root.addView(buttonRow(
            listOf(
                "模拟宿主收小" to "host_close_small",
                "模拟宿主收全部" to "host_close_all"
            )
        ), rowParams(extraTop = dp(10)))
        // 实况展开那段窗口时间线：点完立刻去点开实况，40 秒后回诊断页看
        root.addView(buttonRow(
            listOf(
                "开实况检测" to "a11y_open",
                "抓窗40秒" to "window_watch",
                "复制抓窗" to "window_watch_copy",
                "root自检" to "root_check"
            )
        ), rowParams(extraTop = dp(10)))
        // 卡片是 Aicy 画的（com.meizu.suggestion_floatball），探针得在它进程里装。
        // 一直显示「没装载」时，靠这行看 logcat / LSPosed 日志里到底有没有进过它。
        root.addView(buttonRow(
            listOf(
                "抓当前窗" to "win_now",
                "重启Aicy" to "aicy_kill",
                "查Aicy注入" to "aicy_check",
                "复制Aicy检查" to "aicy_check_copy"
            )
        ), rowParams(extraTop = dp(10)))
        return root
    }

    private fun rowParams(extraTop: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56)).apply {
            topMargin = extraTop
        }

    private fun buttonRow(items: List<Pair<String, String>>, primary: String? = null): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        items.forEachIndexed { index, (label, kind) ->
            val isPrimary = kind == primary
            row.addView(TextView(this).apply {
                text = label
                textSize = when {
                    items.size >= 4 -> 12f
                    isPrimary -> 14f
                    else -> 13.5f
                }
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(if (isPrimary) 0xFFFFFFFF.toInt() else 0xFF17181C.toInt())
                background = rounded(if (isPrimary) 0xFF17181C.toInt() else 0xFFFFFFFF.toInt(), 16f)
                setOnClickListener { fire(kind, label) }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (index > 0) marginStart = dp(8)
                }
            })
        }
        return row
    }

    private fun fire(kind: String, label: String) {
        // 实况展开只能靠无障碍窗口表看全：dumpsys 在 Flyme 上没有 mFrame
        if (kind == "a11y_open") {
            if (A11yWindows.isEnabled(this)) {
                toast("实况检测已开启（${if (A11yWindows.isRunning()) "服务在跑" else "服务未运行，重进一次"}）")
            } else {
                toast("在「已下载的应用」里勾选「气泡胶囊·实况检测」")
                A11yWindows.openSettings(this)
            }
            return
        }
        if (kind == "window_watch") {
            startWindowWatch()
            return
        }
        if (kind == "window_watch_clear") {
            getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .edit().remove(IslandPrefs.KEY_WINDOW_HIST).apply()
            toast("已清空抓窗记录")
            return
        }
        if (kind == "win_now") {
            runWindowNow()
            return
        }
        if (kind == "aicy_kill") {
            runKillAicy()
            return
        }
        if (kind == "aicy_check") {
            runAicyCheck()
            return
        }
        if (kind == "aicy_check_copy") {
            val t = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString("aicy_check", null)
            if (t.isNullOrBlank()) toast("先点「查Aicy注入」") else {
                val ok = runCatching {
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Aicy注入检查", t))
                }.isSuccess
                toast(if (ok) "已复制（${t.length} 字）" else "复制被系统拦")
            }
            return
        }
        if (kind == "root_check") {
            toast("正在跑 root 自检…")
            Thread {
                val r = RootShell.selfCheck()
                handler.post { toast("root 自检：${RootShell.summarize(r)}") }
            }.start()
            return
        }
        // 抓窗记录单独给一个复制键：诊断正文几千字，混在里面不好挑
        if (kind == "window_watch_copy") {
            val h = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_WINDOW_HIST, null)
            if (h.isNullOrBlank()) {
                toast("还没有抓窗记录，先点「抓窗40秒」")
            } else {
                val ok = runCatching {
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("抓窗记录", h))
                }.isSuccess
                toast(if (ok) "已复制抓窗记录（${h.length} 字）" else "复制被系统拦")
            }
            return
        }
        // P1 开关不走服务：就地写偏好、当场换承载，反馈最快
        if (kind == "inject_on" || kind == "inject_off" ||
            kind == "inject_api" || kind == "inject_app"
        ) {
            // 承载模式切换：设置页默认只露「自动」，四档入口都在这一页
            val mode = when (kind) {
                "inject_on" -> IslandPrefs.CARRIER_UI
                "inject_api" -> IslandPrefs.CARRIER_API
                "inject_app" -> IslandPrefs.CARRIER_APP
                else -> IslandPrefs.CARRIER_AUTO
            }
            getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .edit().putInt(IslandPrefs.KEY_CARRIER_MODE, mode).apply()
            IslandBridge.updateConfig(this, IslandPrefs.load(this))
            HostBigMirror.resetFailure()
            // 拆窗/单窗形态是建窗那一刻定的：换承载就丢掉旧实例，下一次按新形态重建
            BigCapsulePanelHost.reset()
            BigCapsulePanelHost.peek()?.refreshHostMirror()
            HostBigMirror.poke(this)
            toast(
                when (mode) {
                    IslandPrefs.CARRIER_UI -> "已切到强制 UI 注入（需已接管状态栏，不回落）"
                    IslandPrefs.CARRIER_API -> "已切到强制公开 API（不回落）"
                    IslandPrefs.CARRIER_APP -> "已切到强制 App 自绘（不回落）"
                    else -> "已切到自动：UI → API → App"
                }
            )
            handler.postDelayed({ refreshInfo() }, 300L)
            return
        }
        startService(Intent(this, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_TEST_CAPSULE
            putExtra(IslandOverlayService.EXTRA_TEST_KIND, kind)
        })
        toast("已发送：$label")
        handler.postDelayed({ refreshInfo() }, 700L)
    }

    /**
     * 40 秒窗口时间线。
     *
     * 点状态栏那颗实况胶囊弹出来的卡片，SystemUI 的 WindowManagerGlobal 里看不到
     * （dev-448 栏树历史全程没变化），只可能是别的进程建的 overlay 窗。
     * 跨进程窗表只有 dumpsys 能看，所以这里趁展开那几秒反复抓，把窗名和 frame 记下来。
     */
    /**
     * 抓窗 40 秒：卡片展开时那层全屏触摸层会吃掉点击，按钮根本按不到，
     * 所以只能「先开抓、再去点开卡」，让它自己连拍。
     *
     * 每 700ms 拍一次 `dumpsys window windows`（root），用 [compactWindows] 直接解析成
     * `名字 | ty | [x1,y1][x2,y2] h=`，只在「相关窗口集合发生变化」时留一条，
     * 新出现的窗打 ★新。这样卡一冒头就会留证，不用人手动按。
     */
    /**
     * 抓窗 40 秒：卡展开时全屏那层挡住按钮，人根本按不到键，
     * 所以只能先按这个（卡片还没出来时按），它自己每 700ms 用 root 拍一次窗口表，
     * 把「新出现的窗」标 ＋、「消失的窗」标 －，只留变化的那几拍。
     */
    private fun startWindowWatch() {
        toast("开始抓窗 20 秒，现在去把实况卡调出来")
        val endAt = System.currentTimeMillis() + 20_000L
        val hist = ArrayList<String>(12)
        var lastKey = ""
        var prevNames = emptySet<String>()
        var prevSf = emptySet<String>()
        var prevSfHits = emptyList<String>()
        val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        var loop: () -> Unit = {}

        fun runOnce() {
            Thread {
                // 卡片是 SurfaceControlViewHost + WindowlessWindowManager 画的，
                // 在 WindowManager 里没有窗口（实测整段抓窗只有 StatusBar/Dim 三扇），
                // 所以每拍顺手把图层表也拍一份，只看「这一拍新冒出来的层名」。
                val out = runCatching {
                    RootShell.run(
                        "dumpsys window windows; echo '===SF==='; dumpsys SurfaceFlinger --list 2>/dev/null | head -160",
                        15_000L
                    ).output
                }.getOrDefault("")
                val raw = out.substringBefore("===SF===")
                val sfNames = out.substringAfter("===SF===", "")
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it.length < 90 }
                    .toSet()
                // 只认名字里带关键词的层，其余 RequestedLayerState{…} 全是噪声
                val sfKey = arrayOf("suggest", "card", "live", "island", "aicy", "float", "quick")
                val sfHits = sfNames
                    .filter { n -> sfKey.any { k -> n.contains(k, ignoreCase = true) } }
                    .map { it.takeLast(50) }
                    .take(6)
                val sfAdded = if (sfHits != prevSfHits) sfHits else emptyList()
                prevSfHits = sfHits
                prevSf = sfNames
                val rows = compactRows(raw)
                val names = rows.map { it.first }.toSet()
                val added = names - prevNames
                val removed = prevNames - names
                val body = buildString {
                    if (removed.isNotEmpty()) append("－").append(removed.joinToString(",")).append("  ")
                    rows.joinTo(this, " ｜ ") { (n, line) -> if (n in added) "＋$line" else line }
                    if (sfAdded.isNotEmpty()) {
                        append("  ［SF＋］").append(sfAdded.joinToString(" , "))
                    }
                }
                val key = body.replace(Regex("^－[^ ]+\\s+"), "")
                handler.post {
                    if (body.isNotBlank() && key != lastKey) {
                        lastKey = key
                        prevNames = names
                        hist.add("${fmt.format(java.util.Date())} " + body.take(900))
                        while (hist.size > 12) hist.removeAt(0)
                        // 每拍就落盘：不用等抓窗跑完，随时点「复制抓窗」都能拿到当前内容
                        getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(IslandPrefs.KEY_WINDOW_HIST, hist.joinToString("\n"))
                            .apply()
                    }
                    handler.postDelayed(loop, 700L)
                }
            }.start()
        }

        loop = {
            if (System.currentTimeMillis() > endAt) {
                val text = hist.joinToString("\n").ifBlank { "没抓到相关窗口" }
                getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString(IslandPrefs.KEY_WINDOW_HIST, text).apply()
                toast("抓窗结束：${hist.size} 条，用「复制抓窗」取")
            } else {
                runOnce()
            }
        }
        loop()
    }

    private fun summarizeWindows(raw: String): String {
        if (raw.isBlank()) return ""
        val namePart = raw.substringAfter("===NAME===", "").substringBefore("===FRAME===")
        val framePart = raw.substringAfter("===FRAME===", "").substringBefore("===RAW===")
        if (!framePart.contains("Frame")) return ""
        // ICU 正则里单个 `}` 会直接抛 PatternSyntaxException（08:11:44 那次崩溃就是它），必须转义
        val nameRe = Regex("u0\\s+([^}]+)\\}")
        val names = namePart.lineSequence()
            .filter { it.contains("Window #") }
            .map { line ->
                val t = line.trim()
                nameRe.find(t)?.groupValues?.get(1)?.trim() ?: t.take(36)
            }.toList()
        val frames = framePart.lineSequence()
            .filter { it.contains("Frame") }
            .map { it.trim() }
            .toList()
        val n = minOf(names.size, frames.size)
        if (n == 0) return ""
        return buildString {
            for (i in 0 until n) {
                if (i > 0) append(" ｜ ")
                append(names[i]).append(' ').append(frames[i])
            }
        }
    }

    /** 原始输出只留 ===RAW=== 之后的前 1600 字 */
    private fun rawPreview(raw: String): String {
        val rawSeg = raw.substringAfter("===RAW===", "").trim()
        // SF 层列表比 window 原文更关键：window 段只有前 12 行，够认窗名不用太长
        val sfSeg = raw.substringAfter("===SF===", "").substringBefore("===RAW===").trim()
        val sb = StringBuilder()
        if (sfSeg.isNotBlank()) sb.append("[SF] ").append(sfSeg.replace("\n", " ⏎ ").take(900)).append('\n')
        if (rawSeg.isNotBlank()) sb.append("[WIN] ").append(rawSeg.replace("\n", " ⏎ ").take(700))
        return sb.toString().trim()
    }

    private fun refreshInfo() {
        val host = IslandPrefs.systemUiHost(this) && IslandPrefs.hostInjected(this)
        val carrier = if (host) "统一大面板（单条也走同一块），失败回落宿主/旧岛窗" else "公开 API（App 自绘）"
        val mode = IslandPrefs.carrierMode(this)
        val modeLabel = when (mode) {
            IslandPrefs.CARRIER_UI -> "强制 UI（不回落）"
            IslandPrefs.CARRIER_API -> "强制公开 API（不回落）"
            IslandPrefs.CARRIER_APP -> "强制 App 自绘（不回落）"
            else -> "自动（UI → API → App）"
        }
        info.text = "承载：$carrier\n队列：${IslandInbox.size} 条（含测试）" +
            "\n承载模式：$modeLabel" +
            "｜宿主接管=${if (IslandPrefs.hostInjected(this)) "是" else "否"}" +
            "｜回执=${if (HostBigMirror.isFailed()) "失败(已退回自绘)" else "正常"}" +
            "\n当前画法：${HostBigMirror.drawPathText(BigCapsulePanelHost.peek()?.isMirroring() == true)}"
    }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(color)
        }

    /** 小圆角标签按钮：复制 / 清空 */
    private fun chip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(0xFF3A3F4A.toInt())
        background = rounded(0xFFEDEFF4.toInt(), 14f)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        setOnClickListener { onClick() }
    }

    private fun refreshLog() {
        val text = runCatching { IslandTapDiag.formatTimeline(this, 40) }
            .getOrDefault("（暂无链路记录）")
        if (logView.text.toString() != text) {
            logView.text = text
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    /**
     * Aicy 注入检查：卡片是 com.meizu.suggestion 画的浮窗
     * （`com.meizu.suggestion_floatball`），模块要先被注进那个进程才有探针。
     * 这里只读日志，不改行为：
     *   1) logcat 里 LSPosed-Bridge 有没有 `onPackageLoaded com.meizu.suggestion`；
     *   2) 有没有我们自己的 `aicy: install card probe` / `卡片探针：hooks=`；
     *   3) Aicy 进程在不在（进程在但没日志 = 注入没生效）。
     */
    /**
     * 重启 Aicy 进程：作用域勾了也不会往「已经在跑」的进程里补注入，
     * LSPosed 只在 fork 时挂。实测 Aicy 的 pid 比 SystemUI 小一大截，
     * 说明从模块装上到现在它一次都没重启过，所以探针永远装不进去。
     * 这里 kill -9 让它自动重生（不是 force-stop，后者会被系统按住不让起）。
     */
    /**
     * 当场拍一次窗口表（root），只留可能跟实况卡有关的：浮层类型、名字带 suggest/card/live/float、
     * 或者贴顶且高度像一两行卡。输出压成一行一扇窗：名字 | ty | frame。
     * 目的：卡在屏上的时候按一下，直接看清「哪扇窗、什么类型、底边到哪」—— 不再靠钩子猜。
     */
    private fun runWindowNow() {
        toast("正在拍当前窗口…")
        Thread {
            val r = runCatching { RootShell.run("dumpsys window windows", 20_000L) }.getOrNull()
            val text = compactWindows(r?.output.orEmpty()).ifBlank()
                { "没抓到相关窗口（卡片此刻可能不在屏上）" }
            runCatching {
                getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString("win_now", text).apply()
            }
            runCatching {
                getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("当前窗口", text))
            }
            handler.post { toast("已复制当前窗口（${text.lines().size} 行）") }
        }.start()
    }

    private fun compactWindows(raw: String): String =
        compactRows(raw).joinToString("\n") { it.second }

    /** 一行一扇窗：名字 | ty | frame h=，按 y 从小到大（贴顶的排前面） */
    private fun compactRows(raw: String): List<Pair<String, String>> {
        if (raw.isBlank()) return emptyList()
        val rows = ArrayList<Triple<Int, String, String>>()   // y1, name, line
        for (block in raw.split("Window #").drop(1)) {
            val title = Regex("u0\\s+([^}:]+)").find(block)?.groupValues?.get(1)?.trim() ?: continue
            val ty = Regex("ty=([A-Z_0-9]+)").find(block)?.groupValues?.get(1) ?: "?"
            val m = Regex("frame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]").find(block)
            val y1 = m?.groupValues?.get(2)?.toIntOrNull() ?: 9999
            val y2 = m?.groupValues?.get(4)?.toIntOrNull() ?: -9999
            val h = y2 - y1
            val fr = if (m == null) "frame=?" else
                "[${m.groupValues[1]},${m.groupValues[2]}][${m.groupValues[3]},${m.groupValues[4]}] h=$h"
            val name = title.take(40)
            // 应用窗（BASE_APPLICATION，满屏 1080x2400）全是噪声，除非名字看着像卡片；
            // 其余系统窗一律保留，按 y 排，最多 10 条 —— 太长会把真正多出来的那扇挤掉。
            val noisy = ty == "BASE_APPLICATION" &&
                !(name.contains("suggest") || name.contains("quick") ||
                    name.contains("card") || name.contains("live") || name.contains("float"))
            if (name.isNotEmpty() && !noisy) rows.add(Triple(y1, name, "$name | ty=$ty | $fr"))
        }
        return rows.sortedBy { it.first }.take(10).map { it.second to it.third }
    }

    private fun runKillAicy() {
        toast("正在重启探针进程…")
        Thread {
            // 光勾作用域不够：LSPosed 只在 fork 那一刻注入，已经在跑的进程永远不会补挂。
            // 这几个都是「可能在画实况卡」的嫌疑进程，一把全杀掉让它们重生。
            val pkgs = arrayOf(
                "com.meizu.suggestion",
                "com.flyme.systemuitools",
                "com.flyme.aicymanager",
                "com.meizu.flyme.launcher"
            )
            val sb = StringBuilder()
            for (p in pkgs) {
                val before = runCatching {
                    RootShell.run("pidof $p", 8_000L).output.trim()
                }.getOrDefault("")
                runCatching { RootShell.run("kill -9 $(pidof $p) 2>/dev/null", 8_000L) }
                sb.append(p.substringAfterLast('.'))
                    .append("=").append(if (before.isBlank()) "未跑" else before)
                    .append("→").append("kill ")
            }
            runCatching { Thread.sleep(2_500L) }
            val after = runCatching {
                RootShell.run("pidof com.meizu.suggestion com.flyme.systemuitools com.flyme.aicymanager", 8_000L)
                    .output.trim().replace("\n", " ")
            }.getOrDefault("")
            val txt = sb.toString().trim() + " ｜ 现在=" + after.ifBlank { "都未起" }
            handler.post { toast(txt.take(180)) }
        }.start()
    }

    private fun runAicyCheck() {
        toast("正在查 Aicy 注入…")
        Thread {
            // 只扫最新一份 modules 日志，按 [card] 抓（日志里的中文在 shell 里容易被转义），
            // 输出全程不再过 RootShell.summarize（它只要 120 字，等于把证据全砍了）。
            // 不用 shell 变量：Kotlin 字符串里 $ 会被当模板。直接跨文件 grep，tail 取最后几条。
            val cmd = "grep -a '\\[card\\]' /data/adb/lspd/log/modules_*.log 2>/dev/null | tail -10" +
                "; echo ===TAIL===; grep -a DynamicIsland /data/adb/lspd/log/modules_*.log 2>/dev/null | tail -5" +
                "; echo ===PS===; ps -A | grep -iE 'systemui|suggestion|flyme' | head -12"
            val r = runCatching { RootShell.run(cmd, 25_000L) }.getOrNull()
            // 取「头 + 尾」：最新那几条在末尾，以前 take(3500) 只留了开头，正好把新证据截掉
            val out = r?.output.orEmpty().trim()
            val body = if (out.length <= 4000) out
            else out.take(1000) + "\n……（中间省略 " + (out.length - 3400) + " 字）……\n" + out.takeLast(3000)
            val text = if (body.isBlank())
                "空：日志里没有一行提到 com.meizu.suggestion —— 模块没进过这个进程"
            else body
            runCatching {
                getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString("aicy_check", text).apply()
            }
            runCatching {
                getSystemService(android.content.ClipboardManager::class.java)
                    ?.setPrimaryClip(android.content.ClipData.newPlainText("Aicy注入检查", text))
            }
            handler.post { toast("已复制 Aicy 检查（${text.length} 字），直接粘给我") }
        }.start()
    }

    private fun copyLog() {
        val text = runCatching { IslandTapDiag.formatTimeline(this, 80) }.getOrDefault("")
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        runCatching {
            cm?.setPrimaryClip(android.content.ClipData.newPlainText("胶囊链路", text))
        }
        toast(if (text.isBlank()) "没有可复制的日志" else "已复制 ${text.lines().size} 行")
    }

    private fun clearLog() {
        IslandTapDiag.clearEvents(this)
        logView.text = ""
        refreshLog()
        toast("链路日志已清空")
    }

    private fun dp(value: Int): Int = Ui.dp(this, value)

    private fun toast(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
    }
}