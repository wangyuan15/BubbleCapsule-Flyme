package com.example.dynamicislandxposed

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.animation.PathInterpolator
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.Collator
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val prefsName = "island_prefs"
    private val keyPackages = "allowed_packages"

    private lateinit var recyclerView: RecyclerView
    private lateinit var savedSet: MutableSet<String>
    private lateinit var blockedSet: MutableSet<String>
    private var allApps: List<InstalledAppItem> = emptyList()
    private var adapter: AppListAdapter? = null
    private lateinit var hostStateView: TextView

    // 两级设置：一级分组卡片 → 二级页（每页自带页头，整页一起平移）
    private lateinit var pageHost: FrameLayout
    private var pageView: View? = null
    private lateinit var pageContent: LinearLayout
    private lateinit var searchBox: EditText
    private var inSubPage = false
    private var switching = false
    /** 诊断面板的正文，input 窗表抓完后要就地改一行 */
    private var diagViewRef: TextView? = null
    private val BG_COLOR = 0xFFF4F5F9.toInt()
    private val ROW_PRESSED = 0xFFE4E7EE.toInt()
    private val APP_ICON = "@app"
    private val TEXT_MAIN = 0xFF17181C.toInt()
    private val TEXT_HINT = 0xFF8A8F9C.toInt()

    override fun onResume() {
        super.onResume()
        // 装完新包不等于宿主换了脑子：SystemUI 里的那份 dex 要重启才重载。
        // 不查这一步，用户看到的就是「改了没用」——花还是旧样式、限位也不生效。
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ warnIfHostStale() }, 900L)
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ maybeFixSpectrumGrant() }, 1400L)
        // 从位置页返回时，宿主的预览胶囊可能还压在花上（它不认 App 的 previewVisible）。
        // 回到设置页一律只收预览，真实消息和未读花不动。
        IslandBridge.hidePreview(this)
        runCatching {
            startService(Intent(this, IslandOverlayService::class.java).apply {
                action = IslandOverlayService.ACTION_HIDE_PREVIEW
            })
        }
    }

    /**
     * Visualizer 绑全局输出能成功、但每一帧 FFT 都是 0 —— 这是 audioserver 在按
     * RECORD_AUDIO 的 appop 决定「喂不喂数据」。SystemUI 没有这条运行时权限，
     * 会话能开、数据被静音。这里用 root 给它补上，再让宿主重建采集实例。
     */
    private fun maybeFixSpectrumGrant() {
        if (isFinishing || isDestroyed) return
        val diag = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
            .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
        if (!diag.contains("静音=是")) return
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val mine = BuildConfig.VERSION_CODE
        if (prefs.getInt("spectrum_grant_v", 0) >= mine) return
        prefs.edit().putInt("spectrum_grant_v", mine).apply()
        Thread {
            val r = RootShell.run(
                "pm grant com.android.systemui android.permission.RECORD_AUDIO 2>&1\n" +
                    "appops set com.android.systemui RECORD_AUDIO allow 2>&1\n" +
                    "echo __GRANT_DONE",
                25_000L
            )
            IslandTapDiag.record(this@MainActivity, "频谱授权 ${RootShell.summarize(r)}")
            // 权限改完，旧的 Visualizer 还按老权限在跑：让宿主重建一份
            IslandBridge.restartSpectrum(this@MainActivity)
        }.start()
    }

    /** 宿主（SystemUI）还在跑旧代码时明确提示：旧版画的是圆盘+数字，不认新口径 */
    private fun warnIfHostStale() {
        if (isFinishing || isDestroyed) return
        runCatching { IslandBridge.pingHost(this) }
        val diag = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
            .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
        val hostCode = Regex("代码=(\\d+)").find(diag)?.groupValues?.get(1)?.toIntOrNull() ?: return
        val hostName = Regex("代码=\\d+\\(([^)]+)\\)").find(diag)?.groupValues?.get(1).orEmpty()
        val mine = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionCode
        }.getOrDefault(0)
        if (mine <= 0 || hostCode >= mine) return
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        if (prefs.getInt("stale_host_prompted", 0) >= mine) return
        prefs.edit().putInt("stale_host_prompted", mine).apply()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("状态栏里的模块还是旧版")
            .setMessage(
                "App 已是 ${BuildConfig.VERSION_NAME}（代码 $mine），但跑在系统界面里的那份还是 " +
                    "${hostName.ifEmpty { hostCode.toString() }}（代码 $hostCode）。\n\n" +
                    "所以花还是旧样式（圆形 + 数字角标），这次的胶囊、封面、±15dp 限位都没生效。\n\n" +
                    "点下面「重启系统界面」；如果重启完诊断里显示的代码号还是旧的，" +
                    "就去 Flyme Mod / LSPosed 把「气泡胶囊」关掉再打开，然后重启作用域。"
            )
            .setPositiveButton("重启系统界面") { _, _ -> doRestartScope() }
            .setNegativeButton("稍后", null)
            .create()
        Ui.round(dialog)
        dialog.show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        BlurProbe.load(this)
        // 1.04.01 起大/小胶囊固定走公开 API，不再读旧开关
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        savedSet = prefs.getStringSet(keyPackages, setOf("com.tencent.mm"))?.toMutableSet()
            ?: mutableSetOf("com.tencent.mm")
        blockedSet = prefs.getStringSet(IslandPrefs.KEY_BLOCKED, emptySet())?.toMutableSet()
            ?: mutableSetOf()

        // ---------- 两级设置：一级是分组列表，点进二级页（整页横幅左右推移） ----------
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG_COLOR)
        }
        pageHost = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            setBackgroundColor(BG_COLOR)
        }
        rootLayout.addView(
            pageHost,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(rootLayout)

        ensureAppWidgets()
        showHome(animate = false)


        syncPackagesToSystemServer(savedSet)
        IslandBridge.pingHost(this)
        // 打开 App 就把位置/花朵配置推给宿主：SystemUI 里没有这份数据，重启后会退回默认值
        IslandBridge.updateConfig(this, IslandPrefs.load(this))

        Thread {
            val loaded = loadInstalledApps(savedSet)
            runOnUiThread {
                allApps = loaded
                adapter = AppListAdapter(
                    allApps,
                    onItemChecked = { item, checked ->
                        if (checked) savedSet.add(item.packageName) else savedSet.remove(item.packageName)
                        prefs.edit().putStringSet(keyPackages, savedSet.toSet()).apply()
                        syncPackagesToSystemServer(savedSet)
                    },
                    onBlockedChanged = { item, blocked ->
                        if (blocked) blockedSet.add(item.packageName) else blockedSet.remove(item.packageName)
                        prefs.edit().putStringSet(IslandPrefs.KEY_BLOCKED, blockedSet.toSet()).apply()
                        syncPackagesToSystemServer(savedSet)
                    }
                )
                recyclerView.adapter = adapter
            }
        }.start()
    }

    /** 一键全选 / 一键还原：勾选状态和 prefs、宿主同步一起改 */
    private fun selectAllApps(on: Boolean) {
        if (allApps.isEmpty()) {
            Toast.makeText(this, "应用列表还在加载，等一两秒再点", Toast.LENGTH_SHORT).show()
            return
        }
        if (on) {
            savedSet.clear()
            for (item in allApps) {
                savedSet.add(item.packageName)
                item.isChecked = true
            }
        } else {
            savedSet.clear()
            savedSet.add("com.tencent.mm")
            for (item in allApps) item.isChecked = item.packageName == "com.tencent.mm"
        }
        getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putStringSet(keyPackages, savedSet.toSet()).apply()
        syncPackagesToSystemServer(savedSet)
        adapter?.notifyDataSetChanged()
        Toast.makeText(
            this,
            if (on) "已全部接管（${savedSet.size} 个）" else "已还原，只接管微信",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun filterApps(keyword: String) {
        val kw = keyword.trim().lowercase(Locale.getDefault())
        val filtered = if (kw.isEmpty()) {
            allApps
        } else {
            allApps.filter {
                it.appName.lowercase(Locale.getDefault()).contains(kw) ||
                    it.packageName.lowercase(Locale.getDefault()).contains(kw)
            }
        }
        adapter?.updateList(filtered)
    }

    private fun loadInstalledApps(checkedPackages: Set<String>): List<InstalledAppItem> {
        val pm = packageManager
        val appInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }

        val collator = Collator.getInstance(Locale.getDefault())

        return appInfos
            .filter { it.packageName != packageName }
            .mapNotNull { info ->
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                if (label.isEmpty()) return@mapNotNull null
                val icon: Drawable? = runCatching { info.loadIcon(pm) }.getOrNull()
                InstalledAppItem(
                    appName = label,
                    packageName = info.packageName,
                    icon = icon,
                    isChecked = checkedPackages.contains(info.packageName),
                    isBlocked = blockedSet.contains(info.packageName)
                )
            }
            .sortedWith { a, b ->
                // 已勾选 / 已屏蔽的排在前面，其余按名称排序
                if (a.isChecked != b.isChecked) {
                    if (a.isChecked) -1 else 1
                } else if (a.isBlocked != b.isBlocked) {
                    if (a.isBlocked) -1 else 1
                } else {
                    collator.compare(a.appName, b.appName)
                }
            }
    }

    /** 直接在本进程启动灵动岛服务，绕过广播与 hook */
    private fun showLocalIsland(
        context: Context,
        title: String,
        text: String,
        pkg: String,
        preview: Boolean
    ) {
        val snapshot = IslandPrefs.load(context)
        val intent = Intent(context, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_SHOW_ISLAND
            putExtra(IslandOverlayService.EXTRA_TITLE, title)
            putExtra(IslandOverlayService.EXTRA_TEXT, text)
            putExtra(IslandOverlayService.EXTRA_PKG, pkg)
            putExtra(IslandOverlayService.EXTRA_PREVIEW, preview)
            putExtra(IslandOverlayService.EXTRA_Y_DP, snapshot.yDp)
            putExtra(IslandOverlayService.EXTRA_X_DP, snapshot.xDp)
            putExtra(IslandOverlayService.EXTRA_WIDTH_PERCENT, snapshot.widthPercent)
        }
        runCatching { context.startService(intent) }
            .onFailure { Toast.makeText(context, "启动失败：${it.message}", Toast.LENGTH_SHORT).show() }
    }

    /** 列出系统里当前还在的通知，用来判断「消息没进收纳」到底是通知被撤了还是被遮住 */
    // ================================================================ 两级设置

    private val sp by lazy { getSharedPreferences(prefsName, Context.MODE_PRIVATE) }

    /** 新建一整页：页头（二级带「‹」）+ 滚动内容，整页作为一个整体平移 */
    private fun newPage(sub: Boolean, title: String): Pair<LinearLayout, LinearLayout> {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG_COLOR)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(if (sub) dp(8) else dp(22), dp(26), dp(18), 0)
        }
        if (sub) {
            head.addView(TextView(this).apply {
                text = "‹"
                textSize = 31f
                setTextColor(TEXT_MAIN)
                setPadding(dp(4), 0, dp(2), dp(7))
                setOnClickListener { showHome() }
            })
        }
        head.addView(TextView(this).apply {
            text = title
            textSize = 27f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(TEXT_MAIN)
        })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(28))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(content)
        }
        page.addView(head)
        page.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        return page to content
    }

    /**
     * 换页：整页横幅左右推移（Flyme 口径）。
     * 旧页整体左出、新页从右侧同一速度拼进来，两页首尾相接、中间不留缝；
     * 返回时方向相反。按下到开始平移之间留 250ms，让「行变深」的按压反馈先看清。
     */
    private fun swapPage(
        newPage: View,
        newContent: LinearLayout,
        forward: Boolean,
        animate: Boolean = true
    ) {
        val oldPage = pageView
        val w = (pageHost.width.takeIf { it > 0 }
            ?: resources.displayMetrics.widthPixels).toFloat()
        pageHost.addView(newPage)
        pageView = newPage
        pageContent = newContent
        if (!animate || oldPage == null) {
            oldPage?.let { pageHost.removeView(it) }
            switching = false
            return
        }
        switching = true
        // 起步快、收尾柔，两段同步才能拼成一条连续的横幅。
        // 手感优先：等待与位移都按 1.03.10 的一半压，避免「点完先愣一下」的卡顿感。
        val ease = PathInterpolator(0.2f, 0f, 0.1f, 1f)
        val delay = 120L
        val duration = 130L
        newPage.translationX = if (forward) w else -w
        oldPage.animate()
            .translationX(if (forward) -w else w)
            .setStartDelay(delay)
            .setDuration(duration)
            .setInterpolator(ease)
            .withEndAction {
                pageHost.removeView(oldPage)
                oldPage.translationX = 0f
                switching = false
            }.start()
        newPage.animate()
            .translationX(0f)
            .setStartDelay(delay)
            .setDuration(duration)
            .setInterpolator(ease)
            .start()
    }

    private fun openPage(title: String, build: LinearLayout.() -> Unit) {
        if (switching) return
        val (page, content) = newPage(true, title)
        content.build()
        inSubPage = true
        swapPage(page, content, forward = true)
    }

    override fun onBackPressed() {
        if (switching) return
        if (inSubPage) {
            showHome()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /** 开关：读写 SharedPreferences，`after` 用来处理副作用（下发配置、重启等） */
    private fun sw(key: String, def: Boolean, after: (Boolean) -> Unit = {}): Switch =
        Switch(this).apply {
            isChecked = sp.getBoolean(key, def)
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(key, checked).apply()
                after(checked)
            }
        }

    private fun seekBlock(
        title: String,
        label: TextView,
        seek: SeekBar,
        note: String? = null
    ): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(10), dp(14), dp(12))
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 15f
            setTextColor(TEXT_MAIN)
        })
        addView(label)
        addView(seek)
        if (note != null) {
            addView(TextView(this@MainActivity).apply {
                text = note
                textSize = 11f
                setTextColor(TEXT_HINT)
                setPadding(0, dp(2), 0, 0)
            })
        }
    }

    private fun showHome(animate: Boolean = true) {
        if (switching) return
        val (page, content) = newPage(false, "设置")
        buildHome(content)
        inSubPage = false
        swapPage(page, content, forward = false, animate = animate)
    }

    private fun buildHome(c: LinearLayout) {
        // 顶部状态卡：总开关 + 两个权限
        val moduleSwitch = Switch(this).apply {
            isChecked = IslandPrefs.moduleEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(IslandPrefs.KEY_MODULE_ENABLED, checked).apply()
                Toast.makeText(
                    this@MainActivity,
                    if (checked) "模块已启用" else "模块已停用：不再收纳、不再弹播放胶囊",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        c.addView(card {
            addView(settingRow("@app", "启用模块", null, moduleSwitch, null))
            addView(divider())
            addView(
                settingRow(
                    "🔔", "通知使用权",
                    if (isNotificationAccessGranted()) "已开启，正在监听通知" else "未开启：收不到任何通知",
                    chevron()
                ) { openNotificationAccess() }
            )
            addView(divider())
            addView(settingRow("🪟", "悬浮窗权限", null, chevron()) {
                openOverlayPermission()
            })
            addView(divider())
            addView(settingRow("⟳", "重启相关组件", null, chevron()) {
                restartComponents()
            })
        })

        c.addView(sectionTitle("功能"))
        c.addView(card {
            addView(categoryRow("🪄", "灵动岛与外观") { showAppearance() })
            addView(divider())
            addView(categoryRow("🎵", "音乐与播放") { showMedia() })
            addView(divider())
            addView(categoryRow("🔔", "通知与胶囊") { showNotify() })
            addView(divider())
            addView(categoryRow("🧭", "导航与实况") { showNav() })
            addView(divider())
            addView(categoryRow("📦", "应用接管") { showApps() })
            addView(divider())
            addView(categoryRow("🛡", "系统与权限") { showSystem() })
            addView(divider())
            addView(categoryRow("🎮", "游戏与全屏") { showGameWhitelistPage() })
            addView(divider())
            addView(categoryRow("🩺", "诊断与工具") { showTools() })
        })

        c.addView(TextView(this).apply {
            text = "v${versionNameOf()} · 只读通知，不改系统通知栏"
            textSize = 11.5f
            setTextColor(TEXT_HINT)
            setPadding(dp(6), dp(16), 0, 0)
        })
    }

    private fun categoryRow(
        glyph: String,
        title: String,
        onClick: () -> Unit
    ): LinearLayout = settingRow(glyph, title, null, chevron(), onClick)

    private fun openNotificationAccess() {
        // 1) 标准通知使用权页面；2) 个别定制 ROM 组件被挪到设置包内，显式带包名再试；
        // 都打不开就退回设置首页并提示手动找，避免点了没反应。
        val candidates = listOf(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                setPackage("com.android.settings")
            },
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                setPackage("com.meizu.settings")
            }
        )
        for (intent in candidates) {
            if (intent.resolveActivity(packageManager) != null) {
                runCatching {
                    startActivity(intent)
                    return
                }
            }
        }
        runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        Toast.makeText(
            this, "未自动打开通知使用权页面，请在系统设置里手动开启", Toast.LENGTH_SHORT
        ).show()
    }

    private fun openOverlayPermission() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    // ---------------------------------------------------------------- 二级页

    private fun showAppearance() = openPage("灵动岛与外观") {
        addView(sectionTitle("位置与尺寸"))
        addView(card {
            addView(settingRow("🌸", "胶囊盒", null, chevron()) {
                startActivity(
                    Intent(this@MainActivity, IslandPositionActivity::class.java).apply {
                        putExtra(IslandPositionActivity.EXTRA_SECTION, IslandPositionActivity.SECTION_FLOWER)
                    }
                )
            })
            addView(divider())
            addView(settingRow("▭", "胶囊", null, chevron()) {
                startActivity(
                    Intent(this@MainActivity, IslandPositionActivity::class.java).apply {
                        putExtra(IslandPositionActivity.EXTRA_SECTION, IslandPositionActivity.SECTION_CAPSULE)
                    }
                )
            })
            addView(divider())
            addView(
                settingRow(
                    "🎯", "花自动贴进摄像头", null,
                    sw(IslandPrefs.KEY_FLOWER_CUTOUT, false) {
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    }, null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🛟", "注入失败回落到 App 花窗",
                    "开：App 花窗（12dp 透明边，花心与注入一致）｜关：岛窗 +30dp 触条（花心低 15dp）",
                    sw(IslandPrefs.KEY_FLOWER_FALLBACK_APP, true) {
                        // 承载方式换了：让当前这朵花按新方式重开，别停在旧窗里
                        DockBus.restart(context = this@MainActivity)
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    }, null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "⚫", "隐藏摄像头挖孔黑边", null,
                    sw(IslandPrefs.KEY_HIDE_CUTOUT, false) { syncPackagesToSystemServer(savedSet) },
                    null
                )
            )
        })

        addView(sectionTitle("胶囊"))
        addView(card {
            addView(
                settingRow(
                    "✨", "胶囊动画", null,
                    sw(IslandPrefs.KEY_ANIMATIONS_ENABLED, true) { checked ->
                        CapsuleSwipe.animationsEnabled = checked
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    }, null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🎛", "黑色控制面板", null,
                    sw(IslandPrefs.KEY_CONTROL_PANEL, true), null
                )
            )
        })

        addView(sectionTitle("胶囊磨砂"))
        val blurRadius = Ui.SliderRow(
            this@MainActivity, "模糊半径",
            GlassStyle.MAX_RADIUS_DP,
            GlassStyle.radiusDp(this@MainActivity)
        ) { v -> if (v <= 0) "关闭" else "${v}dp" }
        blurRadius.onValueChanged = { v ->
            sp.edit().putInt(GlassStyle.KEY_RADIUS_DP, v).apply()
        }
        // 明度只调颜色深浅，不再兼职控制透明度：浓度和明度分开，彩色才有玻璃感
        val brightness = Ui.SliderRow(
            this@MainActivity, "底色明度",
            GlassStyle.MAX_BRIGHTNESS,
            GlassStyle.brightness(this@MainActivity)
        ) { v -> when { v < 35 -> "偏深"; v > 65 -> "偏浅"; else -> "适中" } }
        brightness.onValueChanged = { v ->
            sp.edit().putInt(GlassStyle.KEY_BRIGHTNESS, v).apply()
        }
        brightness.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        val density = Ui.SliderRow(
            this@MainActivity, "底色浓度",
            GlassStyle.MAX_BRIGHTNESS,
            GlassStyle.density(this@MainActivity)
        ) { v -> "${((64 + v * 0.9f) / 2.55f).toInt()}%" }
        density.onValueChanged = { v ->
            sp.edit().putInt(GlassStyle.KEY_TINT_DENSITY, v).apply()
        }
        density.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        addView(card {
            addView(
                settingRow(
                    "🫧", "胶囊磨砂（形状模糊）",
                    "模糊只画在胶囊形状内（需要 root 截屏背景）",
                    sw(GlassStyle.KEY_ENABLED, false) { on ->
                        if (on) GlassSnapshot.ensureFresh(this@MainActivity, force = true)
                    }, null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🧩", "每行各自一枚胶囊",
                    "一扇窗里按行切开圆角模糊区域（关掉就是整窗一块板）",
                    sw(GlassStyle.KEY_ROW_REGIONS, true), null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "⏱", "在屏期间实时补拍",
                    "胶囊在屏时按约 0.65s 重拍背景；关掉退回弹一次拍一张（更省电）",
                    sw(GlassStyle.KEY_LIVE, true), null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "📱", "华为/荣耀窗口模糊",
                    "用 MagicOS/EMUI 的窗级模糊通道（FLAG_BLUR_BEHIND + 背景半径）；Flyme 上无效果，可关",
                    sw(GlassStyle.KEY_HW_BLUR, true), null
                )
            )
            addView(divider())
            addView(blurRadius)
            addView(divider())
            addView(brightness)
            addView(divider())
            addView(density)
            addView(divider())
            addView(tintPresetRow())
        })
    }

    private fun tintPresetRow(): LinearLayout {
        val presets = listOf(
            "初始" to GlassStyle.DEFAULT_TINT_RGB,
            // 深色版：保留色相、压掉明度，再配合 25%~60% 的浓度，彩色才像玻璃而不是漆
            "红" to 0x9E2B27,
            "黄" to 0xB38600,
            "蓝" to 0x1B5E93,
            "绿" to 0x2E7D32,
            "紫" to 0x6A3FA0,
            "黑" to 0x141416,
            "白" to 0xE8E8E4
        )
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
        }
        val label = TextView(this).apply {
            text = "胶囊底色"
            textSize = 15f
            setTextColor(Color.parseColor("#E6000000"))
        }
        wrap.addView(label)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        // 八档色板在 360dp 屏上放不下，横向可滑，别让最后一档被裁掉
        wrap.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        })
        fun rebuild() {
            row.removeAllViews()
            val current = GlassStyle.tintRgb(this)
            val original = GlassStyle.tintOriginal(this)
            presets.forEach { (name, rgb) ->
                val isOriginal = name == "初始"
                val selected = if (isOriginal) original
                else !original && (rgb and 0xFFFFFF) == (current and 0xFFFFFF)
                val dot = View(this).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        // 初始档的圆点也画成半透明，别用 0xF2 假装成实色
                        setColor(if (isOriginal) 0x990A0A0C.toInt() else 0xF2000000.toInt() or (rgb and 0xFFFFFF))
                        setStroke(dp(if (selected) 2 else 1), if (selected) Color.WHITE else 0x55000000)
                    }
                    contentDescription = name
                }
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(5), 0, dp(5), 0)
                    addView(dot, LinearLayout.LayoutParams(dp(28), dp(28)))
                    addView(TextView(this@MainActivity).apply {
                        text = name
                        textSize = 11f
                        setTextColor(if (selected) Color.parseColor("#E6000000") else Color.parseColor("#99000000"))
                        gravity = Gravity.CENTER
                        setPadding(0, dp(4), 0, 0)
                    })
                    setOnClickListener {
                        sp.edit()
                            .putInt(GlassStyle.KEY_TINT_RGB, rgb and 0xFFFFFF)
                            .putBoolean(GlassStyle.KEY_TINT_ORIGINAL, isOriginal)
                            .apply()
                        rebuild()
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    }
                }
                row.addView(cell)
            }
        }
        rebuild()
        return wrap
    }

    private fun showMedia() = openPage("音乐与播放") {
        // 和「通知处理 → 大胶囊停留」同一个键：两处入口、一个值，不会再出现
        // 「音乐 3 秒飞走、消息 5 秒还在」这种同屏两个节奏
        val delaySec = sp.getInt(IslandPrefs.KEY_MESSAGE_DWELL_S, IslandPrefs.DEFAULT_MESSAGE_DWELL_S)
            .coerceIn(1, 20)
        val delayRow = Ui.SliderRow(
            this@MainActivity, "大胶囊停留", 19, delaySec - 1
        ) { v -> "${v + 1} 秒" }
        delayRow.onValueChanged = { v ->
            sp.edit()
                .putInt(IslandPrefs.KEY_MESSAGE_DWELL_S, v + 1)
                .putInt(IslandPrefs.KEY_MEDIA_COLLAPSE_S, v + 1)
                .apply()
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        addView(sectionTitle("播放胶囊"))
        addView(card {
            addView(
                settingRow(
                    "🎵", "开始播放时自动弹出", null,
                    sw(IslandPrefs.KEY_MEDIA_AUTO_POP, true), null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "👆", "上滑回缩 / 左右滑暂停", null,
                    sw(IslandPrefs.KEY_MEDIA_SWIPE, true), null
                )
            )
            addView(divider())
            addView(delayRow)
            addView(divider())
            addView(
                settingRow(
                    "💿", "预览唱片胶囊",
                    "按当前「花朵大小」画一遍，4 秒后自己收",
                    null
                ) { DockBus.previewPill(this@MainActivity) }
            )
        })
    }

    private fun showNotify() = openPage("通知与胶囊") {
        val downloadSwitch = Switch(this@MainActivity).apply {
            isChecked = IslandPrefs.downloadIslandEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(IslandPrefs.KEY_DOWNLOAD_ISLAND, checked).apply()
            }
        }
        val callSwitch = Switch(this@MainActivity).apply {
            isChecked = IslandPrefs.callIslandEnabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(IslandPrefs.KEY_CALL_ISLAND, checked).apply()
            }
        }
        val codeCopySwitch = Switch(this@MainActivity).apply {
            isChecked = IslandPrefs.autoCopyCode(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(IslandPrefs.KEY_AUTO_COPY_CODE, checked).apply()
            }
        }
        addView(sectionTitle("大胶囊里的行"))
        addView(card {
            addView(settingRow("⬇", "下载任务胶囊", null, downloadSwitch, null))
            addView(divider())
            addView(settingRow("📞", "通话胶囊", null, callSwitch, null))
            addView(divider())
            addView(
                settingRow(
                    "🔑", "验证码自动复制",
                    "识别到验证码时直接放进剪贴板，取件码不复制。验证码/取件码一律钉住，" +
                        "不会被后来的消息挤掉",
                    codeCopySwitch, null
                )
            )
        })
        addView(sectionTitle("通知处理"))
        val dwellSec = sp.getInt(IslandPrefs.KEY_MESSAGE_DWELL_S, IslandPrefs.DEFAULT_MESSAGE_DWELL_S)
            .coerceIn(1, 20)
        val dwellRow = Ui.SliderRow(
            this@MainActivity, "大胶囊停留", 19, dwellSec - 1
        ) { v -> "${v + 1} 秒" }
        dwellRow.onValueChanged = { v ->
            sp.edit()
                .putInt(IslandPrefs.KEY_MESSAGE_DWELL_S, v + 1)
                .putInt(IslandPrefs.KEY_MEDIA_COLLAPSE_S, v + 1)
                .apply()
            // 立刻把新时长推给已在屏上的胶囊/宿主，不用等下一次弹出
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        addView(card {
            addView(
                settingRow(
                    "⏳", "消息停留时长",
                    "消息胶囊和收纳面板自己数多久，和音乐回缩分开",
                    null, null
                )
            )
            addView(divider())
            addView(dwellRow)
        })
        addView(card {
            addView(
                settingRow(
                    "↩️", "撤回胶囊",
                    "清空或划掉后弹 3 秒「点这里撤回」；关掉则删除即最终",
                    sw(IslandPrefs.KEY_UNDO_CAPSULE, true), null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🧹", "清除通知栏原通知", null,
                    sw(IslandPrefs.KEY_CLEAR_NOTIF, false), null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🪟", "点消息跳应用用小窗", null,
                    sw(IslandPrefs.KEY_JUMP_SMALLWINDOW, true), null
                )
            )
        })
    }

    /**
     * 游戏白名单：包名精确匹配，或以 `.` / `*` 结尾按前缀匹配。
     * 渠道包（`com.xxx.cn` / `com.xxx.aligames`）用前缀一条就能兜住。
     */
    private fun launchClassOf(pkg: String): String? = runCatching {
        packageManager.getLaunchIntentForPackage(pkg)?.component?.className
    }.getOrNull()

    private class GameAppRow(
        val label: String,
        val pkg: String,
        val icon: Drawable?,
        val system: Boolean,
        /** 系统判据（分类/名单/引擎），null = 系统没认出来 */
        val autoSource: String?,
        var manual: Boolean,
        var excluded: Boolean
    ) {
        val checked: Boolean get() = (autoSource != null || manual) && !excluded
    }

    /**
     * 游戏白名单页（一级菜单进）：系统匹配勾选 + 人工勾选，默认只列用户应用。
     *
     * 列表用普通 LinearLayout 直出，不再用 RecyclerView —— 这一页一百多行，
     * 嵌在 ScrollView 里的 RecyclerView 量高/回收出过「白框不画行」的毛病，
     * 直接铺行反而稳，滚动照样交给外层 ScrollView。
     */
    private fun showGameWhitelistPage() = openPage("游戏与全屏") {
        val showSystemKey = "game_whitelist_show_system"
        var showSystem = sp.getBoolean(showSystemKey, false)
        var keyword = ""
        val rows = ArrayList<GameAppRow>()
        val counter = TextView(this@MainActivity).apply {
            textSize = 12f
            setTextColor(0xFF8A8F98.toInt())
            setPadding(dp(6), dp(2), 0, dp(6))
        }
        val search = EditText(this@MainActivity).apply {
            hint = "搜索应用名或包名…"
            setSingleLine(true)
            textSize = 14f
            setTextColor(TEXT_MAIN)
            setHintTextColor(0xFF9AA0AE.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0xFFE6E9F2.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val box = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(18).toFloat()
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        fun visible(): List<GameAppRow> = rows.filter { row ->
            (showSystem || !row.system) &&
                (keyword.isBlank() ||
                    row.label.lowercase(Locale.getDefault()).contains(keyword) ||
                    row.pkg.lowercase(Locale.getDefault()).contains(keyword))
        }
        fun render() {
            box.removeAllViews()
            val shown = visible()
            if (shown.isEmpty()) {
                box.addView(TextView(this@MainActivity).apply {
                    text = if (rows.isEmpty()) "正在读取应用列表…" else "没有匹配的应用"
                    textSize = 13f
                    setTextColor(0xFF9AA0AE.toInt())
                    setPadding(dp(16), dp(22), dp(16), dp(22))
                })
            }
            shown.forEachIndexed { index, row ->
                if (index > 0) box.addView(divider())
                box.addView(
                    gameRowView(row) { r, checked ->
                        applyGameRowToggle(r, checked)
                        // 勾选框自己在处理点击，先把这一帧放过去再重建列表
                        box.post { render() }
                    }
                )
            }
            val matched = rows.count { it.autoSource != null && !it.excluded }
            val manual = rows.count { it.manual }
            val excluded = rows.count { it.excluded }
            counter.text = "系统匹配 $matched 个 ｜ 人工勾选 $manual 个 ｜ 已排除 $excluded 个 ｜ " +
                "当前列表 ${shown.size} 个"
        }
        addView(sectionTitle("显示规则"))
        addView(card {
            addView(
                settingRow(
                    "🎮", "游戏里隐藏整套",
                    "前台是游戏时（横屏竖屏都算），花、小胶囊、大面板都不出现",
                    sw(IslandPrefs.KEY_HIDE_GAME, true) {
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    },
                    null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🎬", "横屏看视频也隐藏",
                    "全屏看剧/看番时整套不出现，退出播放自动回来",
                    sw(IslandPrefs.KEY_HIDE_VIDEO, true) {
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    },
                    null
                )
            )
        })
        addView(sectionTitle("白名单"))
        val systemSwitch = Switch(this@MainActivity).apply {
            isChecked = showSystem
            setOnCheckedChangeListener { _, checked ->
                showSystem = checked
                sp.edit().putBoolean(showSystemKey, checked).apply()
                render()
            }
        }
        addView(card {
            addView(
                settingRow(
                    "🗂", "显示系统程序",
                    "默认只列用户应用，系统组件不参与游戏判定",
                    systemSwitch, null
                )
            )
        })
        addView(counter)
        addView(search)
        addView(box)
        addView(sectionTitle("手动规则"))
        addView(card {
            addView(
                settingRow(
                    "✏️", "按包名 / 前缀添加",
                    "渠道包（.cn / .aligames / .huawei）用前缀一条就能兜住",
                    chevron()
                ) { showGameWhitelist() }
            )
        })
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                keyword = s?.toString().orEmpty().trim().lowercase(Locale.getDefault())
                render()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        render()

        Thread {
            val pm = packageManager
            @Suppress("DEPRECATION")
            val apps = pm.getInstalledApplications(0)
            val manualSet = IslandPrefs.gameWhitelist(this@MainActivity).toSet()
            val excludedSet = IslandPrefs.gameExcluded(this@MainActivity).toSet()
            val loaded = ArrayList<GameAppRow>()
            for (info in apps) {
                if (info.packageName == packageName) continue
                val label = runCatching { info.loadLabel(pm)?.toString()?.trim().orEmpty() }
                    .getOrDefault("")
                if (label.isEmpty()) continue
                val cls = launchClassOf(info.packageName)
                val autoV = GameGuard.auto(this@MainActivity, info.packageName, cls)
                val system = (info.flags and (ApplicationInfo.FLAG_SYSTEM or
                    ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                loaded.add(
                    GameAppRow(
                        label = label,
                        pkg = info.packageName,
                        icon = runCatching { info.loadIcon(pm) }.getOrNull(),
                        system = system,
                        autoSource = if (autoV.game) autoV.source else null,
                        manual = manualSet.contains(info.packageName),
                        excluded = excludedSet.contains(info.packageName)
                    )
                )
            }
            loaded.sortWith(compareBy({ it.system }, { it.label.lowercase(Locale.getDefault()) }))
            runOnUiThread {
                rows.clear()
                rows.addAll(loaded)
                render()
            }
        }.start()
    }

    /** 勾 / 取消勾：写白名单或排除表，再推给宿主 */
    private fun applyGameRowToggle(row: GameAppRow, checked: Boolean) {
        val manualList = IslandPrefs.gameWhitelist(this).toMutableList()
        val excludedList = IslandPrefs.gameExcluded(this).toMutableList()
        if (checked) {
            if (row.pkg in excludedList) excludedList.remove(row.pkg)
            // 系统已经认出来的不用再塞进白名单；只有系统没认出来才需要人工兜
            if (row.autoSource == null && row.pkg !in manualList) manualList.add(row.pkg)
            row.manual = row.autoSource == null
            row.excluded = false
        } else {
            if (row.pkg in manualList) manualList.remove(row.pkg)
            if (row.autoSource != null && row.pkg !in excludedList) excludedList.add(row.pkg)
            row.manual = false
            row.excluded = row.autoSource != null
        }
        IslandPrefs.setGameWhitelist(this, manualList)
        IslandPrefs.setGameExcluded(this, excludedList)
        applyGameWhitelist()
    }

    /** 白名单一行：图标 + 名称/判据 + 勾选框 */
    private fun gameRowView(row: GameAppRow, onToggle: (GameAppRow, Boolean) -> Unit): LinearLayout {
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(9), dp(10), dp(9))
        }
        line.addView(ImageView(this).apply {
            setImageDrawable(row.icon)
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = row.label
            textSize = 15f
            setTextColor(0xFF17181C.toInt())
            maxLines = 1
        })
        val why = when {
            row.excluded -> "已排除（不隐藏）"
            row.autoSource != null -> "系统匹配 · ${row.autoSource}"
            row.manual -> "人工勾选"
            else -> "未匹配"
        }
        texts.addView(TextView(this).apply {
            text = (if (row.system) "系统 · " else "") + why + " · " + row.pkg
            textSize = 11.5f
            setTextColor(0xFF8A8F98.toInt())
            setPadding(0, dp(2), 0, 0)
            maxLines = 1
        })
        line.addView(texts)
        val check = CheckBox(this).apply {
            isChecked = row.checked
            setOnCheckedChangeListener { _, checked -> onToggle(row, checked) }
        }
        line.addView(check)
        line.setOnClickListener { check.toggle() }
        return line
    }

    private fun showGameWhitelist() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }
        val scroll = ScrollView(this).apply {
            addView(container)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(300)
            )
        }
        val input = EditText(this).apply {
            hint = "包名或前缀，如 com.lingxigames.zszs"
            setSingleLine()
            textSize = 14f
        }
        fun render() {
            container.removeAllViews()
            IslandPrefs.BUILTIN_GAME_WHITELIST.forEach { rule ->
                container.addView(TextView(this).apply {
                    text = "内置 · $rule（前缀，含渠道包）"
                    textSize = 13f
                    setTextColor(0xFF8A8F98.toInt())
                    setPadding(0, dp(6), 0, dp(6))
                })
            }
            val custom = IslandPrefs.gameWhitelist(this)
            if (custom.isEmpty()) {
                container.addView(TextView(this).apply {
                    text = "还没有自定义条目"
                    textSize = 13f
                    setTextColor(0xFFB0B4BB.toInt())
                    setPadding(0, dp(6), 0, dp(6))
                })
            }
            custom.forEach { rule ->
                container.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                    addView(TextView(this@MainActivity).apply {
                        text = rule
                        textSize = 15f
                        setTextColor(0xFF17181C.toInt())
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(TextView(this@MainActivity).apply {
                        text = "删除"
                        textSize = 14f
                        setTextColor(0xFFE5484D.toInt())
                        setPadding(dp(10), dp(6), 0, dp(6))
                        setOnClickListener {
                            IslandPrefs.setGameWhitelist(
                                this@MainActivity,
                                IslandPrefs.gameWhitelist(this@MainActivity) - rule
                            )
                            applyGameWhitelist()
                            render()
                        }
                    })
                })
            }
        }
        render()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll)
            addView(input)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("游戏白名单")
            .setView(body)
            .setPositiveButton("添加") { _, _ ->
                val v = input.text.toString().trim().lowercase()
                if (v.isNotEmpty()) {
                    IslandPrefs.setGameWhitelist(
                        this,
                        IslandPrefs.gameWhitelist(this) + v
                    )
                    applyGameWhitelist()
                    Toast.makeText(this, "已加入：$v", Toast.LENGTH_SHORT).show()
                    sp.edit().putBoolean(IslandPrefs.KEY_HIDE_GAME, true).apply()
                }
            }
            .setNegativeButton("关闭", null)
            .create()
        Ui.round(dialog)
        dialog.show()
    }

    /** 白名单改完立刻同步：App 自己的那份 + 宿主那份（宿主只认广播） */
    private fun applyGameWhitelist() {
        val all = IslandPrefs.gameWhitelistAll(this)
        GameGuard.setWhitelist(all)
        IslandBridge.updateConfig(this, IslandPrefs.load(this))
    }

    private fun showNav() = openPage("导航与实况") {
        val navSwitch = Switch(this@MainActivity).apply {
            isChecked = IslandPrefs.navIslandEnabled(this@MainActivity)
            if (RomCompat.isHarmonyOS) {
                isChecked = false
                isEnabled = false
                alpha = 0.45f
            }
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(IslandPrefs.KEY_NAV_ISLAND, checked).apply()
                if (!checked) {
                    runCatching { LiveNavCapsule.clear(this@MainActivity) }
                    runCatching { AmapLinkNav.stop() }
                }
            }
        }
        val avoidDp = IslandPrefs.liveAvoidDp(this@MainActivity)
        val avoidRow = Ui.SliderRow(
            this@MainActivity, "实况让位", 30, (avoidDp / 4).coerceIn(0, 30)
        ) { v -> if (v * 4 <= 0) "关闭" else "${v * 4}dp" }
        avoidRow.onValueChanged = { v ->
            sp.edit().putInt(IslandPrefs.KEY_LIVE_AVOID_DP, v * 4).apply()
            LiveReserve.notifyChanged()
        }
        addView(sectionTitle("导航"))
        addView(card {
            addView(
                settingRow(
                    "🧭", "导航胶囊（实况）",
                    if (RomCompat.isHarmonyOS) "鸿蒙设备不支持，已自动关闭" else null,
                    navSwitch, null
                )
            )
            addView(divider())
            // 实况让位只在 Flyme 上有意义：别的系统没有这套实况胶囊
            if (RomCompat.isFlyme) addView(avoidRow)
            if (RomCompat.isFlyme) {
                addView(divider())
                val always = Switch(this@MainActivity).apply {
                    isChecked = IslandPrefs.liveReserveAlways(this@MainActivity)
                    setOnCheckedChangeListener { _, checked ->
                        sp.edit().putBoolean(IslandPrefs.KEY_LIVE_RESERVE_ALWAYS, checked).apply()
                        LiveReserve.notifyChanged()
                    }
                }
                addView(
                    settingRow(
                        "📌", "导航时始终下移",
                        "有导航实况就固定在卡片下方，不依赖「卡片是否展开」的判定",
                        always, null
                    )
                )
            }
            addView(divider())
            if (RomCompat.isFlyme) {
                val test = Switch(this@MainActivity).apply {
                    isChecked = LiveReserve.forcedPx > 0
                    setOnCheckedChangeListener { _, checked ->
                        LiveReserve.setForced(if (checked) 182 else 0)
                    }
                }
                addView(
                    settingRow(
                        "🧪", "让位测试（固定 182）",
                        "打开后不管有没有卡片都让 182px，只用来验证面板会不会跟着动",
                        test, null
                    )
                )
                addView(divider())
            }
            addView(
                settingRow(
                    "🖼", "导航状态",
                    buildString {
                        append("转向图标：").append(AmapIconProbe.diagText(this@MainActivity))
                        append("\n高德链路：bound=").append(AmapLinkNav.isBound)
                        append("｜").append(AmapLinkNav.diagText(this@MainActivity))
                        append("\n快照：").append(AmapLinkNav.snapshotText())
                    },
                    chevron(), null
                )
            )
        })
    }

    private fun showApps() = openPage("应用接管") {
        addView(sectionTitle("批量"))
        addView(card {
            addView(settingRow("✅", "全部接管", null, chevron()) { selectAllApps(true) })
            addView(divider())
            addView(settingRow("🧹", "还原成只接管微信", null, chevron()) { selectAllApps(false) })
        })
        addView(sectionTitle("逐个勾选"))
        (searchBox.parent as? ViewGroup)?.removeView(searchBox)
        (recyclerView.parent as? ViewGroup)?.removeView(recyclerView)
        addView(searchBox)
        addView(recyclerView)
    }

    private fun showSystem() = openPage("系统与权限") {
        val hostSwitch = Switch(this@MainActivity).apply {
            isChecked = IslandPrefs.systemUiHost(this@MainActivity)
            if (RomCompat.isHarmonyOS) {
                isChecked = false
                isEnabled = false
                alpha = 0.45f
            }
            setOnCheckedChangeListener { _, checked ->
                sp.edit().putBoolean(IslandPrefs.KEY_SYSTEM_UI_HOST, checked).apply()
                syncPackagesToSystemServer(savedSet)
            }
        }
        addView(sectionTitle("系统注入"))
        addView(card {
            addView(
                settingRow(
                    "🖥", "接管状态栏",
                    if (RomCompat.isHarmonyOS) "鸿蒙设备不支持，已自动关闭"
                    else if (hostSwitch.isChecked) "已接管，气泡画在 SystemUI 注入层" else "未接管，画在应用浮动窗",
                    hostSwitch, null
                )
            )
            val ongoingSwitch = Switch(this@MainActivity).apply {
                isChecked = IslandPrefs.handleOngoing(this@MainActivity)
                setOnCheckedChangeListener { _, checked ->
                    sp.edit().putBoolean(IslandPrefs.KEY_HANDLE_ONGOING, checked).apply()
                    // 宿主进程读不到 App 的 prefs，得随配置一起同步过去
                    runCatching { syncPackagesToSystemServer(savedSet) }
                }
            }
            addView(divider())
            addView(
                settingRow(
                    "📌", "接管常驻通知",
                    "VPN / 代理 / 前台服务这类不会消失的通知。默认不接管：它们不是消息，" +
                        "进胶囊会一直占一行、点掉又回来。音乐、下载、通话、带进度的不受影响",
                    ongoingSwitch, null
                )
            )
        })
        addView(sectionTitle("胶囊承载"))
        val modeChecks = arrayOfNulls<TextView>(4)
        val modeHint = TextView(this@MainActivity).apply {
            textSize = 13f
            setTextColor(0xFF6B7280.toInt())
            setPadding(dp(58), dp(4), dp(16), dp(14))
        }
        fun refreshModeRows() {
            val cur = sp.getInt(IslandPrefs.KEY_CARRIER_MODE, IslandPrefs.CARRIER_AUTO)
            modeChecks.forEachIndexed { i, v -> v?.text = if (i == cur) "✓" else "" }
            modeHint.text = if (!IslandPrefs.systemUiHost(this@MainActivity))
                "接管状态栏已关闭：没有 UI 注入这一级，自动模式从公开 API 开始。"
            else "接管状态栏是 UI 注入这一级的开关；关掉后自动模式从公开 API 开始。"
        }
        fun applyCarrierMode(mode: Int) {
            sp.edit().putInt(IslandPrefs.KEY_CARRIER_MODE, mode).apply()
            // 宿主进程读不到 App 的 prefs：模式必须随 CONFIG 广播同步过去（老注入门也读它）
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
            // 换承载时两边的旧小面板都要收：宿主那扇（SystemUI）和 App 那扇（自己）。
            // 不收的话，新模式还没起来，旧面板会停在屏上按老口径继续走计时。
            CapsuleCommandBus.send(
                this@MainActivity, toSystemUi = true, origin = CapsuleCommandBus.ORIGIN_APP,
                target = CapsuleCommandBus.TARGET_SMALL, command = CapsuleCommandBus.CMD_CLOSE,
                reason = "承载模式切换"
            )
            CapsuleCommandBus.send(
                this@MainActivity, toSystemUi = false, origin = CapsuleCommandBus.ORIGIN_APP,
                target = CapsuleCommandBus.TARGET_SMALL, command = CapsuleCommandBus.CMD_CLOSE,
                reason = "承载模式切换"
            )
            // 当场换承载：先清失败标记，再让宿主收/接，最后刷 App 面板可见性
            HostBigMirror.resetFailure()
            // 拆窗/单窗形态是建窗那一刻定的：换承载就丢掉旧实例，下一次按新形态重建
            BigCapsulePanelHost.reset()
            BigCapsulePanelHost.peek()?.refreshHostMirror()
            HostBigMirror.poke(this@MainActivity)
            refreshModeRows()
            android.widget.Toast.makeText(
                this@MainActivity,
                when (mode) {
                    IslandPrefs.CARRIER_UI -> "已切到强制 UI 注入（不回落）"
                    IslandPrefs.CARRIER_API -> "已切到强制公开 API（不回落）"
                    IslandPrefs.CARRIER_APP -> "已切到强制 App 自绘（不回落）"
                    else -> "已切到自动：UI → API → App"
                },
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
        addView(card {
            val rows = listOf(
                Triple("🧩", "自动", "UI 注入 → 公开 API → App 自绘，逐级回落"),
                Triple("🖥", "UI 注入", "只走 SystemUI 承载；起不来不回落"),
                Triple("🧱", "公开 API", "只走拆窗承载（大胶囊主窗 + 行窗，小胶囊一行一窗）；不回落"),
                Triple("🎨", "App 自绘", "只走 App 旧窗单窗；不回落")
            )
            // 默认只显示「自动」这一档；只有当前离线（强制某档）时才把其余三档摆出来，
            // 这样普通用户的开屏就是干净的，强制档位又不会被藏死、能原路切回来。
            val count = if (sp.getInt(IslandPrefs.KEY_CARRIER_MODE, IslandPrefs.CARRIER_AUTO) ==
                IslandPrefs.CARRIER_AUTO
            ) 1 else rows.size
            rows.take(count).forEachIndexed { i, (glyph, title, desc) ->
                val check = TextView(this@MainActivity).apply {
                    textSize = 18f
                    setTextColor(0xFF14B8A6.toInt())
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
                }
                modeChecks[i] = check
                addView(settingRow(glyph, title, desc, check) { applyCarrierMode(i) })
                if (i != count - 1) addView(divider())
            }
            addView(modeHint)
            refreshModeRows()
        })
        addView(sectionTitle("让改动生效"))
        addView(card {
            addView(settingRow("🔁", "重启作用域", null, chevron()) { confirmRestartScope() })
            addView(divider())
            addView(settingRow("♻", "重启 Zygote", null, chevron()) { confirmRestartZygote() })
            addView(divider())
            addView(settingRow("🔍", "root 自检", null, chevron()) {
                Thread {
                    val result = RootShell.selfCheck()
                    val text = "退出码：${result.exitCode}\n\n" +
                        if (result.output.isBlank()) "（没有输出）" else result.output
                    runOnUiThread {
                        val dialog = androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle("root 自检")
                            .setMessage(text)
                            .setPositiveButton("知道了", null)
                            .create()
                        Ui.round(dialog)
                        dialog.show()
                    }
                }.start()
            })
        })
    }

    private fun showTools() = openPage("诊断与工具") {
        // 作用域请求在飞的时候两个开关都锁住：连点只会让 LSPosed 把前一条顶掉
        var scopeBusy = false
        hostStateView = TextView(this@MainActivity).apply {
            textSize = 13f
            setTextColor(0xFF8A8F9C.toInt())
            text = describeHostState()
        }
        addView(sectionTitle("诊断"))
        addView(card {
            addView(settingRow("🩺", "通知诊断", null, chevron()) { showNotificationDiag() })
            addView(divider())
            addView(
                settingRow("📡", "检测接管", describeHostState(), chevron()) {
                    IslandBridge.pingHost(this@MainActivity)
                    pageContent.postDelayed({ refreshHostState() }, 800L)
                }
            )
            addView(divider())
            addView(settingRow("📸", "抓一帧顶部结构", null, chevron()) {
                IslandBridge.pingHost(this@MainActivity, true)
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    { showNotificationDiagNow() }, 900L
                )
            })
        })
        addView(sectionTitle("作用域"))
        addView(card {
            val scopeState = TextView(this@MainActivity).apply {
                textSize = 12f
                setTextColor(TEXT_HINT)
                setPadding(dp(14), 0, dp(14), dp(8))
                text = "读不到 LSPosed 服务"
            }
            val scopeSwitch = Switch(this@MainActivity).apply {
                isChecked = false
                isEnabled = false
            }
            // 程序回填状态不能走「用户点击」那条路：以前 refreshScopeRow 里直接 isChecked = true，
            // Switch 照样触发监听器，于是「刷新显示」变成「再发一条 requestScope」，
            // 一帧里连发两条就把前一条顶掉，弹「Superseded by a newer scope request」。
            var scopeSyncing = false
            fun setScopeChecked(v: Boolean) {
                if (scopeSyncing || scopeSwitch.isChecked == v) return
                scopeSyncing = true
                scopeSwitch.isChecked = v
                scopeSyncing = false
            }
            fun refreshScopeRow() {
                val inScope = ScopeBridge.frameworkInScope()
                scopeSwitch.isEnabled = ScopeBridge.available() && !scopeBusy
                when (inScope) {
                    true -> {
                        setScopeChecked(true)
                        scopeState.text = "系统框架：已勾选 — WmFrameProbe 会随作用域重启装载"
                    }
                    false -> {
                        setScopeChecked(false)
                        scopeState.text = "系统框架：未勾选 — 点开关让 LSPosed 弹确认（量实况卡需要它）"
                    }
                    null -> {
                        setScopeChecked(false)
                        scopeState.text = ScopeBridge.stateText()
                    }
                }
            }
            scopeSwitch.setOnCheckedChangeListener { _, checked ->
                if (scopeSyncing || scopeBusy) return@setOnCheckedChangeListener
                if (checked) {
                    scopeBusy = true
                    scopeSwitch.isEnabled = false
                    ScopeBridge.requestFramework { ok, msg ->
                        runOnUiThread {
                            scopeBusy = false
                            android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_LONG).show()
                            refreshScopeRow()
                            if (ok) {
                                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                    .setTitle("需要重启作用域")
                                    .setMessage("作用域已加上，但 system_server 还跑着旧代码。\n\n点「重启 Zygote」生效（会软重启一次），或去「让改动生效」里手动重启。")
                                    .setPositiveButton("重启 Zygote") { _, _ -> confirmRestartZygote() }
                                    .setNegativeButton("稍后", null)
                                    .show()
                            }
                        }
                    }
                } else {
                    ScopeBridge.removeFramework { ok ->
                        runOnUiThread {
                            android.widget.Toast.makeText(
                                this@MainActivity,
                                if (ok) "已移除系统框架作用域" else "移除失败，去 LSPosed 里手动取消",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                            refreshScopeRow()
                        }
                    }
                }
            }
            addView(settingRow("🧩", "系统框架（实况卡量高）", null, scopeSwitch, null))
            addView(scopeState)

            addView(divider())
            // 实况卡本体是 Aicy 建议用 SurfaceControlViewHost 画的：不进它的进程，
            // 永远只能靠 SystemUI 里那块壳去猜开/合（今天猜错两次）。
            val aicyState = TextView(this@MainActivity).apply {
                textSize = 12f
                setTextColor(TEXT_HINT)
                setPadding(dp(14), 0, dp(14), dp(8))
                text = "读不到作用域"
            }
            val aicySwitch = Switch(this@MainActivity).apply {
                isChecked = false
                isEnabled = false
            }
            // 同系统框架那行：回填状态不许触发请求
            var aicySyncing = false
            fun setAicyChecked(v: Boolean) {
                if (aicySyncing || aicySwitch.isChecked == v) return
                aicySyncing = true
                aicySwitch.isChecked = v
                aicySyncing = false
            }
            fun refreshAicyRow() {
                val inScope = ScopeBridge.aicyInScope()
                aicySwitch.isEnabled = ScopeBridge.available() && !scopeBusy
                when (inScope) {
                    true -> {
                        setAicyChecked(true)
                        aicyState.text = "Aicy 建议：已勾选 — 卡片开/合与高度由它自己上报"
                    }
                    false -> {
                        setAicyChecked(false)
                        aicyState.text = "Aicy 建议：未勾选 — 勾上才能直接看到卡片的展开与高度"
                    }
                    null -> {
                        setAicyChecked(false)
                        aicyState.text = ScopeBridge.stateText()
                    }
                }
            }
            aicySwitch.setOnCheckedChangeListener { _, checked ->
                if (aicySyncing || scopeBusy) return@setOnCheckedChangeListener
                if (checked) {
                    scopeBusy = true
                    aicySwitch.isEnabled = false
                    ScopeBridge.requestPkg(ScopeBridge.AICY) { ok, msg ->
                        runOnUiThread {
                            scopeBusy = false
                            android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_LONG).show()
                            refreshAicyRow()
                            if (ok) {
                                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                                    .setTitle("需要重启作用域")
                                    .setMessage("Aicy 建议已经加进作用域，但它进程里还是旧代码。\n\n点「重启作用域」生效（Aicy 会重启一次，实况卡会闪一下）。")
                                    .setPositiveButton("去重启") { _, _ ->
                                        android.widget.Toast.makeText(
                                            this@MainActivity, "设置里点「重启作用域」即可", android.widget.Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    .setNegativeButton("稍后", null)
                                    .show()
                            }
                        }
                    }
                } else {
                    ScopeBridge.removePkg(ScopeBridge.AICY) { ok ->
                        runOnUiThread {
                            android.widget.Toast.makeText(
                                this@MainActivity,
                                if (ok) "已移除 Aicy 建议作用域" else "移除失败，去 LSPosed 里手动取消",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                            refreshAicyRow()
                        }
                    }
                }
            }
            addView(settingRow("🎯", "Aicy 建议（实况卡本体）", null, aicySwitch, null))
            addView(aicyState)
            addView(divider())
            addView(settingRow("🔄", "刷新作用域状态", null, chevron()) {
                refreshScopeRow()
                android.widget.Toast.makeText(this@MainActivity, ScopeBridge.stateText(), android.widget.Toast.LENGTH_SHORT).show()
            })
            pageContent.post { refreshScopeRow(); refreshAicyRow() }
        })
        addView(sectionTitle("工具"))
        addView(card {
            addView(settingRow("🧪", "胶囊测试台", "六种胶囊各来一发，外加 4 大 + 4 小同拍", chevron()) {
                startActivity(android.content.Intent(this@MainActivity, CapsuleTestActivity::class.java))
            })
            addView(divider())
            addView(settingRow("💊", "测试气泡胶囊", null, chevron()) {
                showLocalIsland(
                    this@MainActivity,
                    title = "微信 · 张三",
                    text = "晚上一起吃饭吗？",
                    pkg = IslandPrefs.samplePackage(this@MainActivity),
                    preview = false
                )
            })
            addView(divider())
            addView(settingRow("ℹ", "关于与支持", null, chevron()) {
                val dialog = androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("气泡胶囊")
                    .setMessage(
                        "版本 ${versionNameOf()}\n\n" +
                            "只读监听系统通知与 MediaSession，把消息收纳成「花 → 应用胶囊 → 联系人胶囊」，" +
                            "播放胶囊独立置顶。从不调用 cancelNotification，也不改动系统通知栏。"
                    )
                    .setPositiveButton("知道了", null)
                    .create()
                Ui.round(dialog)
                dialog.show()
            })
        })
    }

    /** 应用勾选页的搜索框与列表：一次建好，进页面时挂上去（后台加载线程要能直接塞 adapter） */
    private fun ensureAppWidgets() {
        searchBox = EditText(this).apply {
            hint = "搜索应用名称或包名..."
            setSingleLine(true)
            textSize = 14f
            setTextColor(TEXT_MAIN)
            setHintTextColor(0xFF9AA0AE.toInt())
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0xFFE6E9F2.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    filterApps(s?.toString().orEmpty())
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(360)
            )
            setBackgroundColor(0xFFFFFFFF.toInt())
            clipToOutline = true
        }
    }

    private fun versionNameOf(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrDefault("1.14.11")

    /** 包名 → 应用完整名字；查不到就退回包名（诊断里绝不能出现空字符串） */
    private fun appLabelOf(pkg: String): String = runCatching {
        val pm = packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun sectionTitle(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 12f
        setTextColor(0xFF9AA0AE.toInt())
        setPadding(dp(6), dp(16), 0, dp(7))
    }

    private fun card(block: LinearLayout.() -> Unit): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt())
                cornerRadius = dp(18).toFloat()
            }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        c.block()
        return c
    }

    private fun chevron(): TextView = TextView(this).apply {
        text = "›"
        textSize = 20f
        setTextColor(0xFFB6BCC9.toInt())
        setPadding(dp(6), 0, dp(2), 0)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun divider(): View {
        val v = View(this)
        v.setBackgroundColor(0xFFF0F2F7.toInt())
        v.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
        ).apply { marginStart = dp(58) }
        return v
    }

    private fun subtitleText(text: CharSequence): TextView = TextView(this).apply {
        this.text = text
        textSize = 11.5f
        setTextColor(0xFF8A8F9C.toInt())
        setPadding(0, dp(2), 0, 0)
    }

    /**
     * 一行设置：左侧图标 + 大标题 + 右侧开关/箭头。
     * 副标题不再显示（只留大字），需要传达的状态文字在点击时用气泡浮出来。
     * glyph 传 [APP_ICON] 时画成应用自己的图标。
     */
    private fun settingRow(
        glyph: String,
        title: String,
        status: CharSequence?,
        trailing: View?,
        onClick: (() -> Unit)?
    ): LinearLayout {
        val iconView: View = if (glyph == APP_ICON) {
            ImageView(this).apply {
                setImageResource(R.drawable.ic_island)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            }
        } else {
            TextView(this).apply {
                text = glyph
                textSize = 15f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                background = GradientDrawable().apply {
                    setColor(0xFFEDF2FF.toInt())
                    cornerRadius = dp(11).toFloat()
                }
            }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(6), 0)
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 17f
                setTextColor(0xFF17181C.toInt())
            })
        }
        val statusText = status?.toString().orEmpty()
        // 按压反馈：手指按下这一行整行底色变深；抬手后再留一小会儿，
        // 正好覆盖「250ms 后整页平移」那段等待，看起来是行先亮、页面再走。
        val rowBg = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(ROW_PRESSED))
            addState(intArrayOf(android.R.attr.state_selected), ColorDrawable(ROW_PRESSED))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(10), dp(14))
            background = rowBg
            addView(iconView)
            addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (trailing != null) addView(trailing)
            if (onClick != null || statusText.isNotBlank()) {
                isClickable = true
                setOnClickListener {
                    if (statusText.isNotBlank()) Ui.bubble(this@MainActivity, statusText)
                    onClick?.invoke()
                }
            }
        }
        if (row.isClickable) {
            row.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_UP -> {
                        // 抬手后仍压着色，等页面开始平移再淡回去
                        v.isSelected = true
                        v.postDelayed({ v.isSelected = false }, 240L)
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> v.isSelected = false
                }
                false
            }
        }
        return row
    }

    /** 「重启相关组件」：同步接管列表 + 唤醒宿主 + 让听器重读配置，不做会掉授权的组件禁启用 */
    private fun restartComponents() {
        syncPackagesToSystemServer(savedSet)
        IslandBridge.pingHost(this)
        runCatching {
            sendBroadcast(Intent(IslandBridge.ACTION_CONFIG).apply { addFlags(0x01000000) })
        }
        runCatching {
            startService(Intent(this, IslandOverlayService::class.java).apply {
                action = IslandOverlayService.ACTION_HIDE_ISLAND
            })
        }
        Toast.makeText(this, "已刷新模块状态", Toast.LENGTH_SHORT).show()
    }

    /** 「重启作用域」：只杀 SystemUI，让 LSPosed 重新注入模块代码 */
    private fun confirmRestartScope() {
        if (!RootShell.suAvailable()) {
            showNoRootHint("重启作用域")
            return
        }
        val dScope = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("重启作用域")
            .setMessage(
                "会杀掉 com.android.systemui 进程，由系统自动重新拉起，屏幕会闪一下、状态栏与导航栏短暂消失，约 3–8 秒恢复。\n\n" +
                    "作用：LSPosed 会把模块代码重新注入 SystemUI，改完的宿主代码（窗口、点花、小窗）即刻换成新版。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("重启") { _, _ -> doRestartScope() }
            .create()
        Ui.round(dScope)
        dScope.show()
    }

    /** 「重启 Zygote」：软重启，所有应用重启 */
    private fun confirmRestartZygote() {
        if (!RootShell.suAvailable()) {
            showNoRootHint("重启 Zygote")
            return
        }
        val dZygote = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("重启 Zygote")
            .setMessage(
                "等于一次软重启：所有应用（包括气泡胶囊自己）都会被杀掉重新启动，当前页面会直接消失，约 10–30 秒后回到桌面。\n\n" +
                    "作用：让 LSPosed 服务重新起来，模块在所有进程（含 SystemUI 与 system_server）都换成新代码。" +
                    "作用域重启无效、或 LSPosed 面板显示「未连接到 LSPosed」时用这个。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("重启") { _, _ -> doRestartZygote() }
            .create()
        Ui.round(dZygote)
        dZygote.show()
    }

    private fun showNoRootHint(action: String) {
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("没有 root 权限")
            .setMessage(
                "「$action」需要 root 才能执行，当前没有检测到可用的 su。\n\n" +
                    "可以先去 KernelSU / Magisk 里给「气泡胶囊」授权 root，再回来点；" +
                    "或者在 Flyme Mod 右上角菜单里手动执行同名操作。"
            )
            .setPositiveButton("知道了", null)
            .create()
        Ui.round(dialog)
        dialog.show()
    }

    private fun doRestartScope() {
        Toast.makeText(this, "正在重启系统界面…", Toast.LENGTH_SHORT).show()
        Thread {
            val result = RootShell.restartSystemUi()
            val out = result.output
            val oldPid = Regex("OLD=(.*)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
            val newPid = Regex("NEW=(.*)").find(out)?.groupValues?.get(1)?.trim().orEmpty()
            val mine = runCatching {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionCode
            }.getOrDefault(0)
            // 重启完别急着报成功：等宿主回话，把注入的代码号对一遍才是真结果
            var hostCode: Int? = null
            var hostProc = ""
            if (newPid.isNotEmpty()) {
                for (i in 0 until 14) {
                    IslandBridge.pingHost(this@MainActivity)
                    Thread.sleep(1000L)
                    val diag = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                        .getString(IslandPrefs.KEY_HOST_DIAG, null)
                    hostCode = Regex("代码=(\\d+)").find(diag.orEmpty())
                        ?.groupValues?.get(1)?.toIntOrNull()
                    hostProc = Regex("进程=([^｜]+)").find(diag.orEmpty())
                        ?.groupValues?.get(1)?.trim().orEmpty()
                    if (hostCode == mine) break
                }
            }
            val text = when {
                out.isBlank() -> "su 没有任何输出：去「root 自检」看一眼，" +
                    "如果是空的说明 KernelSU 里没给本应用 root 授权"
                oldPid.isEmpty() -> "没找到 SystemUI 进程（${RootShell.summarize(result)}），改用「重启 Zygote」"
                newPid.isEmpty() -> "杀掉了 SystemUI（pid $oldPid）但它没回来，等几秒再看，或改用「重启 Zygote」"
                hostCode == null -> "SystemUI 已重启（pid $oldPid→$newPid），但宿主没回话：模块可能没注入进 SystemUI"
                hostCode == mine -> "已重启系统界面（pid $oldPid→$newPid），宿主代码=$hostCode 已是新版（$hostProc）"
                else -> "SystemUI 重启了（pid $oldPid→$newPid），但注入的还是旧代码 $hostCode（App=$mine）：" +
                    "模块 APK 路径没重新登记 —— 去 Flyme Mod / LSPosed 里把「气泡胶囊」关掉再打开，再点重启作用域"
            }
            runOnUiThread {
                Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                IslandTapDiag.record(
                    this@MainActivity,
                    "重启作用域 old=$oldPid new=$newPid 宿主代码=$hostCode 本机=$mine ${RootShell.summarize(result)}"
                )
            }
        }.start()
    }

    private fun doRestartZygote() {
        Toast.makeText(this, "正在重启 Zygote，本应用会随之中断…", Toast.LENGTH_LONG).show()
        Thread {
            Thread.sleep(400L) // 先让 Toast 画出来，再动手
            val result = RootShell.restartZygote()
            IslandTapDiag.record(this@MainActivity, "重启 Zygote ${RootShell.summarize(result)}")
        }.start()
    }

    private fun showNotificationDiag() {
        // 只让宿主回自检，不再顺带扫窗口树；顶部结构由「抓一帧顶部结构」按需抓取
        runCatching { IslandBridge.pingHost(this) }
        // 面板立刻开：以前这里等 2.4 秒抓窗表、测试台还有 40 秒抓窗，点一下要等半天。
        // 系统框架窗探针是常驻心跳，打开就有数，不用再抓。
        showNotificationDiagNow()
    }

    /** 把 dumpsys 的窗表压成「窗口名 ⇒ 包名」，一行一扇，诊断才放得下 */
    private fun compactWindowList(raw: String): String {
        val out = StringBuilder()
        val blocks = raw.split(Regex("(?m)^\\s*Window #"))
        for (b in blocks.drop(1)) {
            val head = b.lineSequence().firstOrNull().orEmpty()
            val title = Regex("u\\d+ ([^}]*)\\}").find(head)?.groupValues?.get(1)?.trim().orEmpty()
            val pkg = Regex("package=([\\w.]+)").find(b)?.groupValues?.get(1).orEmpty()
            if (title.isBlank() && pkg.isBlank()) continue
            out.append(title.ifBlank { "?" }).append(" ⇒ ").append(pkg.ifBlank { "?" }).append('\n')
        }
        return out.toString()
    }

    private fun showNotificationDiagNow() {
        val granted = isNotificationAccessGranted()
        val list = IslandNotificationListener.activeSummary()
        val allowed = IslandPrefs.allowedPackages(this)
        val diagText = buildString {
            appendLine(if (granted) "通知使用权：已开启" else "通知使用权：未开启")
            appendLine("App 版本：${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）｜ 构建：${BuildTag.DIAG_BUILD}")
            val modeNow = IslandPrefs.carrierMode(this@MainActivity)
            appendLine(
                "承载模式：" + when (modeNow) {
                    IslandPrefs.CARRIER_UI -> "强制 UI 注入（不回落）"
                    IslandPrefs.CARRIER_API -> "强制公开 API（不回落）"
                    IslandPrefs.CARRIER_APP -> "强制 App 自绘（不回落）"
                    else -> "自动（UI → API → App）"
                } +
                    " ｜ 接管状态栏=" + if (IslandPrefs.systemUiHost(this@MainActivity)) "开" else "关" +
                    " ｜ 大胶囊注入=" + if (IslandPrefs.load(this@MainActivity).hostBigInject) "开" else "关"
            )
            appendLine("监听器连接：${if (IslandNotificationListener.connected) "已连接" else "未连接（去系统设置把通知使用权关掉再打开）"}")
            appendLine("作用域：系统框架 " + ScopeBridge.stateText() + " ｜ 明细=" + ScopeBridge.listText())
            appendLine("root：${if (RootShell.suAvailable()) "可用（可用「重启作用域 / 重启 Zygote」换代码）" else "未检测到 su"}")
            appendLine("最近一条：${IslandNotificationListener.debugInfo()}")
            appendLine("── 队列与胶囊 ──")
            val flowerOwner = when {
                IslandPrefs.hostInjected(this@MainActivity) -> "宿主窗口"
                DockBus.isShowing() -> "本地窗口"
                else -> "无"
            }
            appendLine("收纳队列：${IslandInbox.size} 条 ｜ 花朵：$flowerOwner")
            // 正在屏上的胶囊到底属于哪个应用：包名 + 应用完整名字一起给，
            // 收纳不进来时可以直接照着名字去「接管应用」里找，不用猜包名。
            val onScreen = IslandInbox.current()
            appendLine(
                "当前胶囊应用：" + if (onScreen != null) {
                    "${appLabelOf(onScreen.pkg)}（${onScreen.pkg}）" +
                        if (onScreen.user != 0) " ｜ 分身 user=${onScreen.user}" else ""
                } else "无（队列为空）"
            )
            val musicPkgNow = BigCapsulePanelHost.peek()?.currentPackage().orEmpty()
            if (musicPkgNow.isNotBlank()) {
                appendLine("当前音乐胶囊：${appLabelOf(musicPkgNow)}（$musicPkgNow）")
            }
            // 队列里的应用按名字列一遍：哪个没被收纳，对照这里一眼能找到
            val grouped = IslandInbox.groups()
            if (grouped.isNotEmpty()) {
                appendLine("队列里的应用（名字 / 包名 / 条数）：")
                grouped.take(8).forEach { g ->
                    appendLine("  · ${appLabelOf(g.pkg)} / ${g.pkg} / ${g.count}")
                }
                if (grouped.size > 8) appendLine("  · …另外 ${grouped.size - 8} 个应用")
            }
            appendLine(
                "花的所有者（实时）：本地花窗=${if (DockBus.isShowing()) "在" else "无"}" +
                    " ｜ 宿主花=${if (IslandPrefs.hostFlowerVisible(this@MainActivity)) "在" else "无"}" +
                    " ｜ 宿主画岛=${if (IslandPrefs.hostInjected(this@MainActivity)) "是" else "否"}"
            )
            val bigPanel = BigCapsulePanelHost.peek()
            appendLine("旧 IslandView 窗口：${IslandView.windowStat()}（只统计旧消息窗，不含大/小面板）")
            appendLine(
                "大胶囊面板：" + if (bigPanel?.hasWindow() == true) {
                    "在 ｜高=${DockBus.bigPanelHeightDp}dp ｜消息=${if (bigPanel.isMessageShowing()) "在" else "无"}" +
                        " ｜音乐行=${if (DockBus.mediaExpanded) "在" else "无"}" +
                        " ｜" + (bigPanel as? MediaIslandView)?.contentDiag().orEmpty()
                } else {
                    "无窗口"
                }
            )
            appendLine("接管列表：${allowed.size} 个 ｜ 微信${if ("com.tencent.mm" in allowed) "已勾选" else "未勾选"}")
            if (allowed.size < 20) {
                appendLine("⚠ 接管列表只剩 ${allowed.size} 个（正常三百多），可能被宿主回写覆盖了；" +
                    "去「接管应用」重新勾一遍，或换上能一键全选的版本")
            }
            IslandNotificationListener.channelSummary("com.tencent.mm").take(4).forEach {
                appendLine("微信渠道：$it")
            }
            val hostDiag = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_HOST_DIAG, null)
            appendLine("── 最近链路（最多 8 条，重复合并 ×N）──")
            appendLine("最近事件：${IslandTapDiag.read(this@MainActivity) ?: "还没有事件记录"}")
            appendLine("胶囊链路：")
            appendLine(IslandTapDiag.formatCompact(this@MainActivity, 8))
            appendLine("高德导航链路（Link）：bound=${AmapLinkNav.isBound} ｜ ${AmapLinkNav.diagText(this@MainActivity)}")
            appendLine("高德导航快照：${AmapLinkNav.snapshotText()}")
            appendLine("高德转向图标探测：${AmapIconProbe.diagText(this@MainActivity)}")
            appendLine(
                "实况让位：状态栏实况 ${LiveReserve.rows} 位 ｜ 卡片在屏=${if (LiveReserve.cardOnScreen()) "是" else "否"}" +
                " ｜ 常驻让位=${if (IslandPrefs.liveReserveAlways(this@MainActivity)) "开" else "关"}" +
                " ｜ 模拟=${if (LiveReserve.simulating()) "开" else "关"}" +
                    " ｜ 每条 ${IslandPrefs.liveAvoidDp(this@MainActivity)}dp" +
                    " ｜ 胶囊下移 ${(LiveReserve.px(this@MainActivity) / resources.displayMetrics.density).toInt()}dp" +
                    " ｜ 最近让位=${LiveReserve.lastChangeText()}" +
                    " ｜ 让位史=${LiveReserve.changeHistoryText()}" +
                    " ｜ 花不吃让位"
            )
            appendLine("实况占用：${IslandNotificationListener.liveDiagText(this@MainActivity)}")
            appendLine("实况高度源：${LiveReserve.heightDiag(this@MainActivity)}")
            appendLine("实况字段：${IslandNotificationListener.liveDumpText(this@MainActivity)}")
            val flowerSnap = IslandPrefs.load(this@MainActivity)
            val flowerBox = FlowerSlot.box(this@MainActivity, flowerSnap, DockBus.musicLive)
            appendLine(
                "计时闸门：" + CapsuleCountdown.diagText() +
                    if (CapsuleCountdown.lastStuckPauseAt > 0L) " ｜ 最近发生过暂停泄漏，已自动解除" else ""
            )
            appendLine(
                "花落位：水平 ${FlowerSlot.labelDp(flowerSnap.dockXDp)} 垂直 ${FlowerSlot.labelDp(flowerSnap.dockYDp)}" +
                    " ｜ 直径 ${flowerSnap.dockDp}dp" +
                    " ｜ 理论花窗 ${flowerBox.w}×${flowerBox.h} @(${flowerBox.left},${flowerBox.top})px" +
                    " ｜ 应用图标 ${FlowerIcons.bitmaps(this@MainActivity).size} 个" +
                    " ｜ 本地花窗=${if (DockBus.isShowing()) "开" else "关"}" +
                    " ｜ 岛窗实参=${IslandView.liveGeometry()}" +
                    " ｜ 本地花窗实参=${DockBus.liveGeometry()}"
            )
            CrashLog.describe(this@MainActivity)?.let { appendLine(it) }
            appendLine("设备系统：${RomCompat.platformLabel}" +
                if (RomCompat.isHarmonyOS) " ｜ 已自动关闭：${RomCompat.disabledFeatures.joinToString("、")}"
                else "")
            appendLine("── 材质与模糊 ──")
            appendLine("胶囊磨砂：${GlassStyle.describe(this@MainActivity)}")
            // nativeBlur 是收起后会被复位的进程态，不能拿它当探针结论；
            // 这里先分清「有没有在屏窗」，再报当前窗材质，避免收起后残留 false 误报「未接通」。
            val bigOn = bigPanel?.hasWindow() == true
            val smallOn = DockBus.smallPanelShowing
            val materialNow = when {
                !bigOn && !smallOn -> "无在屏窗（收起后的残留状态，下次起胶囊重判）"
                GlassStyle.nativeBlur -> "在屏：窗级系统真模糊"
                else -> "在屏：快照 / 纯色兜底"
            }
            appendLine("当前窗材质：$materialNow ｜大胶囊=${if (bigOn) "在屏" else "无"} " +
                "小胶囊=${if (smallOn) "在屏" else "无"} ｜系统跨窗模糊=${if (GlassStyle.crossBlurEnabled) "启用" else "未启用"} ｜窗模糊通道=${if (HwBlur.available) "${HwBlur.romName}：${HwBlur.lastResult}" else "AOSP"}")
            appendLine("探针结论：${BlurProbe.label()} ｜ ${BlurProbe.detail}")
            appendLine("模糊窗属性：${BlurProbe.lastWindowDiag}")
            appendLine("材质分层：${bigPanel?.materialDiag().orEmpty()}")
            appendLine("胶囊窗矩形：${BigCapsulePanelHost.peek()?.windowDiag() ?: "无窗口"}")
            appendLine("承载原因：${GlassStyle.attachFail.ifBlank { "上次未记失败" }}")
            // App 进程里不一定有大胶囊（接管状态栏时它活在 SystemUI），无窗也要把类能力那几行打出来
            BlurSweep.report(
                BigCapsulePanelHost.peek()?.sweepRoot(),
                BigCapsulePanelHost.peek()?.sweepWindow()
            ).forEach { appendLine("  · $it") }
            appendLine("  · 签名：" + BlurSweep.signatures().take(4).joinToString("；"))
            appendLine("  · 宿主活窗探测：" + BlurSweep.lastLive.ifBlank { "宿主还没跑过" })
            val hostBlur = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_HOST_BLUR_PROBE, null)
            appendLine("  · 宿主建窗实测：" + (hostBlur ?: "还没跑（点「刷新」或宿主自检一次）"))
            appendLine("  · 小面板承载：${if (IslandPrefs.hostInjected(this@MainActivity)) "宿主 SystemUI（逐行区域）" else "本机 App 悬浮窗"}")
            appendLine("  · 逐行区域：" + RowBlurRegions.lastResult)
            appendLine("游戏/视频守护（App 侧，判定在宿主那行）：${GameGuard.diag()}")
            appendLine("Flyme 版本判定：${RomCompat.flymeVersion ?: "未识别"}（Flyme=${RomCompat.isFlyme}，主版本=${RomCompat.flymeMajor ?: "-"}）")
            appendLine("SystemUI 宿主：${hostDiag ?: "无自检信息（还没收到宿主应答）"}")
            // 宿主还跑着上一版代码时，看着像"改了没用"，其实根本没加载新代码
            val hostCode = Regex("代码=(\\d+)").find(hostDiag.orEmpty())
                ?.groupValues?.get(1)?.toIntOrNull()
            val mine = packageManager.getPackageInfo(packageName, 0).versionCode
            if (hostCode != null && hostCode != mine) {
                appendLine("⚠ 宿主代码=${hostCode}，App 版本=$mine：SystemUI 还在跑旧代码。" +
                    "重启作用域 / Zygote 都点过还这样，就是模块 APK 路径没重新登记：" +
                    "去 Flyme Mod / LSPosed 里把「气泡胶囊」关掉再打开，然后重启作用域")
            }
            val probeBest = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_STACK_PROBE_BEST, null)
            appendLine("抓帧顶部结构：${probeBest ?: "还没抓（点工具里的「抓一帧顶部结构」）"}")
            appendLine("── 宿主与注入 ──")
            appendLine("接管状态栏：${describeHostState()}")
            val winDump = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_WINDOW_DUMP, null)
            if (winDump.isNullOrBlank()) {
                appendLine("窗口列表：没抓到（root 没通或这轮还在跑，再点一次诊断）")
            } else {
                appendLine("窗口列表（root，窗口名 ⇒ 包名）：")
                winDump.lineSequence().take(40).forEach { appendLine("  " + it.trim().take(90)) }
            }
            // 40 秒抓窗已被 input 窗表取代，这里只留旧记录、不再提示去点它
            val winHist = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_WINDOW_HIST, null)
            if (!winHist.isNullOrBlank()) appendLine("旧窗史（40 秒抓，可忽略）：${winHist.take(600)}")
            appendLine("── 系统通知 ──")
            appendLine("当前系统通知数：${list.size}")
            if (list.isEmpty()) {
                append("（列表为空：说明这条通知确实已从系统移除，不是被气泡胶囊遮住）")
            } else {
                list.forEach { appendLine("· $it") }
            }
        }
        // 正文可长按选词复制；另给一键整段复制。长文包 ScrollView，避免撑爆对话框。
        val diagView = TextView(this).apply {
            text = diagText
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setTextColor(0xFF202124.toInt())
        }
        val diagScroll = ScrollView(this).apply { addView(diagView) }
        diagViewRef = diagView
        // 复制时按面板当前正文拼：input 窗表可能刚补进来，不能拿开面板那刻的旧串
        fun copyBodyNow(): String = buildString {
            appendLine("气泡胶囊诊断 ｜ ${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）｜ ${BuildTag.DIAG_BUILD}" +
                " ｜ ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(java.util.Date())}")
            appendLine("Device: ${RomCompat.platformLabel}")
            append(diagViewRef?.text ?: diagText)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("通知诊断")
            .setView(diagScroll)
            .setNegativeButton("复制") { _, _ ->
                val body = copyBodyNow()
                val ok = runCatching {
                    val cm = getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(
                        android.content.ClipData.newPlainText("气泡胶囊诊断", body)
                    )
                }.isSuccess
                Toast.makeText(
                    this@MainActivity,
                    if (ok) "诊断已复制（${body.length} 字）" else "复制被系统拦，请长按正文选择",
                    Toast.LENGTH_LONG
                ).show()
            }
            .setNeutralButton("时间链路") { _, _ -> showTimelineDialog() }
            .setPositiveButton("知道了", null)
            .setOnDismissListener { diagViewRef = null }
            .show()
    }

    private fun showTimelineDialog() {
        val timeline = IslandTapDiag.formatTimeline(this@MainActivity, 40)
        val view = android.widget.TextView(this).apply {
            text = timeline
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setTextColor(0xFF202124.toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(view) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("胶囊时间链路")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            // 复制：链路经常要整段贴出来对时间，原来只能长按选中一段段抠
            .setNegativeButton("复制") { _, _ ->
                copyTimeline()
                // AlertDialog 的按钮点了就关，这里复制完立刻重开，接着看
                showTimelineDialog()
            }
            .setNeutralButton("清空") { _, _ -> IslandTapDiag.clearEvents(this@MainActivity) }
            .show()
    }

    /** 把整段时间链路塞进剪贴板 */
    private fun copyTimeline() {
        val text = IslandTapDiag.formatTimeline(this@MainActivity, 40)
        val ok = runCatching {
            val cm = getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("胶囊时间链路", text))
        }.isSuccess
        Toast.makeText(
            this@MainActivity,
            if (ok) "时间链路已复制（${text.length} 字）" else "复制被系统拦，请长按正文选择",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun isNotificationAccessGranted(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        return enabled.contains(packageName)
    }

    private fun refreshHostState() {
        hostStateView.text = describeHostState()
    }

    /**
     * 把 SystemUI 宿主的回执翻译成人话：
     * 窗口类型 > 2000 表示真的画在系统窗口层（能压住状态栏），2038 表示只能待在状态栏下面。
     */
    private fun describeHostState(): String {
        val prefs = getSharedPreferences(IslandPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val ackAt = prefs.getLong(IslandPrefs.KEY_HOST_ACK_AT, 0L)
        val type = prefs.getInt(IslandPrefs.KEY_HOST_WINDOW_TYPE, 0)
        if (!IslandPrefs.systemUiHost(this)) {
            return "接管状态栏：关（气泡胶囊画在 App 进程，会位于状态栏之下）"
        }
        if (ackAt == 0L || type == 0) {
            return "接管状态栏：SystemUI 没有应答 —— 模块没进 SystemUI 进程。" +
                "去 LSPosed 勾选「系统界面 / com.android.systemui」作用域，然后重启手机再点「检测接管」"
        }
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date(ackAt))
        return if (type == 9999) {
            "接管状态栏：已接管（气泡胶囊直接注入状态栏视图，压得住状态栏；回执 $stamp）"
        } else if (type > 2000) {
            "接管状态栏：已接管（窗口类型 $type，压得住状态栏；回执 $stamp）"
        } else {
            "接管状态栏：SystemUI 应答了，但窗口类型回退到 $type（压不住状态栏）。" +
                "试着重启手机，或把「隐藏挖孔黑边」关掉再检测"
        }
    }

    private fun syncPackagesToSystemServer(packages: Set<String>) {
        // 常驻通知固定接管（选项已删除）
        IslandBridge.updatePackages(this, packages, true, blockedSet)
        IslandBridge.hostMode(this, IslandPrefs.systemUiHost(this), IslandPrefs.hideCutout(this))
    }

    private class AppListAdapter(
        private var items: List<InstalledAppItem>,
        private val onItemChecked: (InstalledAppItem, Boolean) -> Unit,
        private val onBlockedChanged: (InstalledAppItem, Boolean) -> Unit
    ) : RecyclerView.Adapter<AppListAdapter.ViewHolder>() {

        fun updateList(newItems: List<InstalledAppItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        inner class ViewHolder(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
            val iconView: ImageView = root.getChildAt(0) as ImageView
            val textContainer: LinearLayout = root.getChildAt(1) as LinearLayout
            val titleView: TextView = textContainer.getChildAt(0) as TextView
            val pkgView: TextView = textContainer.getChildAt(1) as TextView
            val checkBox: CheckBox = root.getChildAt(2) as CheckBox
            val blockBox: CheckBox = root.getChildAt(3) as CheckBox
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val ctx = parent.context
            fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val icon = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            }

            val textBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val tvTitle = TextView(ctx).apply {
                textSize = 15f
                paint.isFakeBoldText = true
            }

            val tvPkg = TextView(ctx).apply {
                textSize = 12f
                alpha = 0.7f
            }

            textBox.addView(tvTitle)
            textBox.addView(tvPkg)

            val cb = CheckBox(ctx)

            val blockBox = CheckBox(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
                buttonTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(android.graphics.Color.parseColor("#FF5A5A"), 0xFF888888.toInt())
                )
            }

            row.addView(icon)
            row.addView(textBox)
            row.addView(cb)
            row.addView(blockBox)

            return ViewHolder(row)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.iconView.setImageDrawable(item.icon)
            holder.titleView.text = item.appName
            holder.pkgView.text = item.packageName

            holder.checkBox.setOnCheckedChangeListener(null)
            holder.checkBox.isChecked = item.isChecked
            holder.checkBox.setOnCheckedChangeListener { _, checked ->
                item.isChecked = checked
                onItemChecked(item, checked)
            }

            holder.blockBox.setOnCheckedChangeListener(null)
            holder.blockBox.isChecked = item.isBlocked
            holder.blockBox.setOnCheckedChangeListener { _, checked ->
                item.isBlocked = checked
                if (checked) {
                    item.isChecked = false
                    holder.checkBox.isChecked = false
                }
                onBlockedChanged(item, checked)
            }

            holder.root.setOnClickListener {
                holder.checkBox.toggle()
            }
        }

        override fun getItemCount(): Int = items.size
    }

}