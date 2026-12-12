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
                "收掉实况" to "live_off",
                "收掉下载" to "download_off"
            )
        ), rowParams(extraTop = dp(10)))
        // 数值模拟：Flyme 只把 Aicy 的通知画成实况卡，自己发的进不了状态栏实况位，
        // 所以真实两行只能这样喂进来验落位。
        root.addView(buttonRow(
            listOf(
                "模拟卡1行" to "sim_card_1",
                "模拟卡2行" to "sim_card_2",
                "取消模拟" to "sim_card_off"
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
    private fun startWindowWatch() {
        toast("开始抓窗 40 秒，现在去点开实况")
        val endAt = System.currentTimeMillis() + 40_000L
        val hist = ArrayList<String>(10)
        var lastKey = ""
        val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)

        // 两者互相调用，用变量先占位，避免局部函数前向引用
        var loop: () -> Unit = {}

        fun runOnce() {
            Thread {
                // 三段分开打标记：窗名、frame、原始前 40 行。
                // 原始那段只在抓不到 frame 时救命用 —— Flyme 可能把 mFrame 换名字，
                // 到时候看原文就知道该 grep 什么。
                // Flyme 的 dumpsys 不打 mFrame，窗口的像素高度从这儿拿不到。
                // 退一步看 SurfaceFlinger 的 layer 列表：真要是独立一层，layer 名会是
                // com.meizu.suggestion#xxx 这种，再往下就能从 SF dump 里读 bounds。
                val cmd = "dumpsys window windows -a > /data/local/tmp/bc_win.txt 2>/dev/null; " +
                    "echo '===NAME==='; grep -F 'Window #' /data/local/tmp/bc_win.txt | head -40; " +
                    "echo '===FRAME==='; grep -F 'Frame' /data/local/tmp/bc_win.txt | head -20; " +
                    "echo '===SF==='; dumpsys SurfaceFlinger --list 2>/dev/null | head -80; " +
                    "echo '===RAW==='; grep -A12 -F 'Window #' /data/local/tmp/bc_win.txt | head -40"
                val raw = runCatching { RootShell.run(cmd, 12_000L).output }.getOrDefault("")
                val sum = summarizeWindows(raw)
                val preview = rawPreview(raw)
                handler.post {
                    // 第一条窗口快照顺手带一份原文，只带一次，免得历史爆掉
                    if (hist.size <= 1 && preview.isNotBlank()) hist.add("[原文] $preview")
                    if (sum.isNotBlank() && sum != lastKey) {
                        lastKey = sum
                        hist.add("${fmt.format(java.util.Date())} $sum")
                        while (hist.size > 10) hist.removeAt(0)
                    }
                    handler.postDelayed(loop, 400L)
                }
            }.start()
        }

        loop = {
            if (System.currentTimeMillis() > endAt) {
                getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                    .putString(IslandPrefs.KEY_WINDOW_HIST, hist.joinToString("\n"))
                    .apply()
                toast("抓窗结束，${hist.size} 条，去诊断页看")
            } else {
                runOnce()
            }
        }

        // 先自检：诊断页的「root：可用」只证明 su 这个二进制在，不代表真能执行。
        // 自检结果写进时间线第一条，抓不到窗时一眼能看出是 su 不通还是命令有问题。
        Thread {
            val chk = RootShell.selfCheck()
            val line = "[自检] ${RootShell.summarize(chk)}"
            handler.post {
                hist.add(line)
                toast("root 自检：${RootShell.summarize(chk)}")
                loop()
            }
        }.start()
    }

    /**
     * 窗名段 + frame 段按顺序配对。
     *
     * 输出形如：
     *   ===NAME===
     *   Window #0 Window{7aaad46 u0 ScreenDecorOverlayBottom}:
     *   ===FRAME===
     *   mFrame=[0,2226][1080,2400]
     */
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