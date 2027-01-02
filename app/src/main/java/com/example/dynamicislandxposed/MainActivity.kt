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
import android.os.Environment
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
import com.example.colorpicker.ColorPickerView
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

    override fun onPause() {
        super.onPause()
        // 预览胶囊不再自己回缩：离开设置页就在这里收掉，避免它一直挂屏
        DockBus.removePreview()
    }

    override fun onResume() {
        super.onResume()
        // Shizuku 抓帧：binder 到没到、授权给没给，诊断里要能一眼看到
        ShizukuFrames.init(this)
        ShizukuFrames.bindService(this)
        // 装完新包不等于宿主换了脑子：SystemUI 里的那份 dex 要重启才重载。
        // 不查这一步，用户看到的就是「改了没用」——花还是旧样式、限位也不生效。
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ warnIfHostStale() }, 900L)
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ maybeFixSpectrumGrant() }, 1400L)
        // 从位置页返回时，宿主的预览胶囊可能还压在花上（它不认 App 的 previewVisible）。
        // 回到设置页一律只收预览，真实消息和未读花不动。
        IslandBridge.hidePreview(this)
        // 设置页是给人看设置的：把展开的胶囊盒收起来，只留状态栏那一枚，
        // 否则多行胶囊会一路盖到列表项上（用户看到的「玻璃压住文字」）。
        // 注意：不隐藏花、不清队列，只是收起展开态。
        IslandBridge.hideCapsule(this)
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
        val hostBuild = Regex("构建=([^｜\\s]+)").find(diag)?.groupValues?.get(1)?.trim()
        if (hostBuild.isNullOrEmpty() || hostBuild == BuildTag.DIAG_BUILD) return
        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val stamp = BuildTag.DIAG_BUILD.hashCode()
        if (prefs.getInt("stale_host_prompted", 0) == stamp) return
        prefs.edit().putInt("stale_host_prompted", stamp).apply()
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("状态栏里的模块还是旧版")
            .setMessage(
                "App 已是 ${BuildTag.DIAG_BUILD}，但跑在系统界面里的宿主还是 $hostBuild。\n\n" +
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
        runCatching { GlassStyle.ensureLabPreset(this) }
        runCatching { GlassStyle.ensureSlabPreset(this) }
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
            addView(
                settingRow(
                    "🖼", "所有文件访问权限",
                    if (isAllFilesAccessGranted()) "已开启：非 root 可直接读取桌面壁纸"
                    else "未开启：非 root 桌面壁纸折射需此权限（仅用于直读系统壁纸）",
                    chevron()
                ) { openAllFilesAccessPermission() }
            )
            addView(divider())
            addView(
                settingRow(
                    "🔕", "模式访问权限（勿扰）",
                    if (isNotificationPolicyAccessGranted()) "已开启"
                    else "未开启：开启后此应用会出现在系统「模式访问权限」列表里",
                    chevron()
                ) { openNotificationPolicyAccess() }
            )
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

    private fun isNotificationPolicyAccessGranted(): Boolean =
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)
                ?.isNotificationPolicyAccessGranted == true
        }.getOrDefault(false)

    /** dev-839：Flyme 的「模式访问权限」就是勿扰模式访问权限（DND access） */
    private fun openNotificationPolicyAccess() {
        val candidates = listOf(
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                setPackage("com.android.settings")
            },
            Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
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
            this, "未自动打开模式访问权限页面，请在系统设置里手动找", Toast.LENGTH_SHORT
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

    private fun isAllFilesAccessGranted(): Boolean =
        Build.VERSION.SDK_INT < 30 || runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)

    private fun openAllFilesAccessPermission() {
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        )
        for (intent in candidates) {
            if (intent.resolveActivity(packageManager) != null) {
                runCatching {
                    startActivity(intent)
                    return
                }
            }
        }
        Toast.makeText(this, "未打开所有文件访问权限页面，请到系统设置→特殊应用权限里手动开启", Toast.LENGTH_SHORT).show()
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
        addView(
            settingRow(
                "🏛", "经典玻璃（正式版算法）",
                "按自己矩形截条带做柱面重映射 + 假高光；关掉才走 AGSL 实时折射",
                sw(GlassStyle.KEY_CLASSIC, false) {
                    // dev-935/936：经典玻璃参与「三开关全关→固定白字」判定，切换后立即重刷在屏胶囊
                    GlassStyle.forgetAllTone()
                    RowWindowCore.refreshAll()
                    BigCapsulePanelHost.peek()?.refreshMaterials()
                    IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                }, null
            )
        )
        // 滑条物理量 0..99，对外显示 1..100：最左也是 1，不存在「关闭」档
        val blurRadius = Ui.SliderRow(
            this@MainActivity, "模糊半径",
            99,
            GlassStyle.blurPercent(this@MainActivity) - 1
        ) { v -> "${v + 1}" }
        blurRadius.onValueChanged = { v ->
            sp.edit().putInt(GlassStyle.KEY_BLUR_PCT, v + 1).apply()
            RowWindowCore.refreshAll()
        }
        blurRadius.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        // dev-1112 §19.265：玻璃厚度/折射率/弯折带宽三滑杆合并为单「玻璃厚度」；
        // 内部仍写回原 KEY_GPU 三字段（折射率 130+round(s*0.29)，带宽 max(1, 厚度dp×0.5)），
        // 边缘提亮/硬亮线/色散三项保持独立。
        val gp0 = GlassStyle.gpuParams(this@MainActivity)
        val thick = Ui.SliderRow(this@MainActivity, "玻璃厚度", 100, gp0.thickPct) { "$it" }
        thick.onValueChanged = { v ->
            GlassStyle.saveGpuForThick(sp, v)
            RowWindowCore.refreshAll()
        }
        thick.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        val fresRow = Ui.SliderRow(this@MainActivity, "边缘提亮", 100, gp0.fresPct) { "$it" }
        fresRow.onValueChanged = { v ->
            GlassStyle.saveGpu(sp, fresPct = v)
            RowWindowCore.refreshAll()
        }
        fresRow.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        // dev-896：2px 硬亮线（0 = 完全去掉，胶囊内外文字无缝拼接）与色散（0..60‰）
        val hardRow = Ui.SliderRow(this@MainActivity, "2px 硬亮线", 100, gp0.hardPct) { "$it" }
        hardRow.onValueChanged = { v ->
            GlassStyle.saveGpu(sp, hardPct = v)
            RowWindowCore.refreshAll()
        }
        hardRow.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        val dispRow = Ui.SliderRow(this@MainActivity, "色散", GlassStyle.GPU_DISP_MAX, gp0.dispVal) { "$it" }
        dispRow.onValueChanged = { v ->
            GlassStyle.saveGpu(sp, dispVal = v)
            RowWindowCore.refreshAll()
        }
        dispRow.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        addView(thick)
        addView(fresRow)
        addView(hardRow)
        addView(dispRow)

        // dev-930：背景快照条带采样精度三档开关（50% / 75% / 100%，默认 50%）
        val scaleBtns = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scaleBtnList = ArrayList<Pair<Int, TextView>>()
        fun refreshScaleButtons() {
            val cur = GlassStyle.stripScalePct(this@MainActivity)
            scaleBtnList.forEach { (pct, btn) ->
                val on = pct == cur
                btn.setTextColor(if (on) Color.WHITE else 0xFF4A4F5C.toInt())
                btn.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (on) 0xFF2F6BFF.toInt() else 0xFFEEF1F7.toInt())
                    setStroke(dp(1), if (on) 0xFF2F6BFF.toInt() else 0xFFDCE1EB.toInt())
                }
            }
        }
        listOf(50, 75, 100).forEachIndexed { idx, pct ->
            val btn = TextView(this@MainActivity).apply {
                text = "$pct%"
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) leftMargin = dp(6) }
                setOnClickListener {
                    sp.edit().putInt(GlassStyle.KEY_STRIP_SCALE_PCT, pct).apply()
                    refreshScaleButtons()
                    RowWindowCore.refreshAll()
                    IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    Toast.makeText(
                        this@MainActivity,
                        "快照采样精度：$pct%" + (if (pct == 100) "（抓帧压力较大）" else "（约 1 秒内生效）"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            scaleBtnList.add(pct to btn)
            scaleBtns.addView(btn)
        }
        refreshScaleButtons()
        addView(settingRow("🎚", "快照采样精度", null, scaleBtns, null))

        // 明度只调颜色深浅，不再兼职控制透明度：浓度和明度分开，彩色才有玻璃感
        val brightness = Ui.SliderRow(
            this@MainActivity, "底色明度",
            GlassStyle.MAX_BRIGHTNESS,
            GlassStyle.brightness(this@MainActivity)
        ) { v -> when { v < 35 -> "偏深"; v > 65 -> "偏浅"; else -> "适中" } }
        brightness.onValueChanged = { v ->
            sp.edit().putInt(GlassStyle.KEY_BRIGHTNESS, v).apply()
            RowWindowCore.refreshAll()
        }
        brightness.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        val density = Ui.SliderRow(
            this@MainActivity, "底色浓度",
            GlassStyle.MAX_BRIGHTNESS,
            GlassStyle.density(this@MainActivity)
        ) { v -> "${GlassStyle.densityPercent(v)}%" }
        density.onValueChanged = { v ->
            sp.edit().putInt(GlassStyle.KEY_TINT_DENSITY, v).apply()
            RowWindowCore.refreshAll()
        }
        density.onTrackingStop = {
            IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
        }
        addView(card {
            val styleRow = settingRow(
                "💎", "胶囊样式",
                "当前 ${GlassStyle.styleName(GlassStyle.style(this@MainActivity))}（点一下换下一档）",
                null, null
            )
            styleRow.setOnClickListener {
                val next = (GlassStyle.style(this@MainActivity) + 1) % 4
                sp.edit().putInt(GlassStyle.KEY_STYLE, next).apply()
                GlassStyle.setStyle(next)
                findStyleStatus(styleRow)?.text =
                    "当前 ${GlassStyle.styleName(next)}（点一下换下一档）"
                IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                Toast.makeText(
                    this@MainActivity,
                    "胶囊样式：${GlassStyle.styleName(next)}（重新弹一次胶囊生效）",
                    Toast.LENGTH_SHORT
                ).show()
            }
            addView(styleRow)
            addView(styleStrip(styleRow))
            // dev-1345 §19.516：开关更名为「大胶囊形状」，只控制大胶囊；小胶囊固定圆形。
            val shapeBtns = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val shapeBtnList = ArrayList<Pair<Boolean, TextView>>()
            fun refreshShapeButtons() {
                val square = GlassStyle.capsuleSquare(this@MainActivity)
                shapeBtnList.forEach { (value, btn) ->
                    val on = value == square
                    btn.setTextColor(if (on) Color.WHITE else 0xFF4A4F5C.toInt())
                    btn.background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(if (on) 0xFF2F6BFF.toInt() else 0xFFEEF1F7.toInt())
                        setStroke(dp(1), if (on) 0xFF2F6BFF.toInt() else 0xFFDCE1EB.toInt())
                    }
                }
            }
            listOf(false to "圆形", true to "方形").forEachIndexed { idx, (value, label) ->
                val btn = TextView(this@MainActivity).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { if (idx > 0) leftMargin = dp(6) }
                    setOnClickListener {
                        if (GlassStyle.capsuleSquare(this@MainActivity) == value) return@setOnClickListener
                        GlassStyle.setCapsuleSquare(this@MainActivity, value)
                        refreshShapeButtons()
                        RowWindowCore.refreshAll()
                        BigCapsulePanelHost.peek()?.refreshMaterials()
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                        Toast.makeText(
                            this@MainActivity,
                            "大胶囊形状：$label（重新弹一次胶囊生效；小胶囊固定圆形）",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                shapeBtnList.add(value to btn)
                shapeBtns.addView(btn)
            }
            refreshShapeButtons()
            addView(
                settingRow(
                    "▢", "大胶囊形状",
                    "仅作用于大胶囊；小胶囊固定圆形",
                    shapeBtns, null
                )
            )
            addView(divider())
            val capRow = settingRow(
                "🖼", "玻璃快照来源",
                "当前 " + (if (IslandPrefs.captureMode(this@MainActivity) == IslandPrefs.CAPTURE_FULL)
                    "整屏（抹掉自己的胶囊窗）" else "应用窗（不抹）") + "（点一下切换）",
                null, null
            )
            capRow.setOnClickListener {
                val cur = IslandPrefs.captureMode(this@MainActivity)
                val next = if (cur == IslandPrefs.CAPTURE_FULL) IslandPrefs.CAPTURE_WINDOW
                else IslandPrefs.CAPTURE_FULL
                IslandPrefs.setCaptureMode(this@MainActivity, next)
                findStyleStatus(capRow)?.text =
                    "当前 " + (if (next == IslandPrefs.CAPTURE_FULL)
                        "整屏（抹掉自己的胶囊窗）" else "应用窗（不抹）") + "（点一下切换）"
                GlassSnapshot.ensureFresh(this@MainActivity, force = true)
                Toast.makeText(
                    this@MainActivity,
                    if (next == IslandPrefs.CAPTURE_FULL) "快照改整屏：抹自己的窗，坐标从屏幕原点算"
                    else "快照改应用窗：图里没有自己，但原点跟着窗走",
                    Toast.LENGTH_SHORT
                ).show()
            }
            addView(capRow)
            addView(divider())
            val szRow = settingRow(
                "🔓", "Shizuku 抓帧（shell 身份）",
                "当前 " + ShizukuFrames.diag() + "（点一下请求授权）",
                null, null
            )
            szRow.setOnClickListener {
                ShizukuFrames.init(this@MainActivity)
                if (ShizukuFrames.connected) {
                    // 已连上：这一行变成「玻璃实时帧」开关。
                    // 开了以后玻璃快照改由 shell 身份抓屏喂，不再走无障碍。
                    if (ShizukuFrames.loopOn) {
                        ShizukuFrames.stopLoop()
                        Toast.makeText(
                            this@MainActivity, "玻璃实时帧已关（只剩无障碍 ~3fps）", Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        // dev-857：Shizuku + 无障碍联合供帧
                        ShizukuFrames.startLoop(this@MainActivity)
                        Toast.makeText(
                            this@MainActivity,
                            if (ShizukuFrames.loopOn) "玻璃实时帧已开：Shizuku + 无障碍联合供帧"
                            else "开不了：${ShizukuFrames.lastNote}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    findStyleStatus(szRow)?.text =
                        "当前 " + ShizukuFrames.diag() + "（点一下开关）"
                    return@setOnClickListener
                }
                ShizukuFrames.request(this@MainActivity)
                ShizukuFrames.bindService(this@MainActivity)
                // 点了必须给反馈：不弹框时至少能看到卡在哪一步
                findStyleStatus(szRow)?.text =
                    "当前 " + ShizukuFrames.diag() + "（点一下请求授权）"
                Toast.makeText(
                    this@MainActivity, ShizukuFrames.lastNote, Toast.LENGTH_LONG
                ).show()
            }
            addView(szRow)
            addView(divider())
            // dev-835：保活入口。系统速冻不认前台服务，只有无障碍服务它能放一马
            addView(
                settingRow(
                    "🛡", "保活（防系统冻结）",
                    "冻结时胶囊和花会一起消失；开启后只维持进程存活，不读内容、不截屏",
                    null, null
                ).apply {
                    setOnClickListener {
                        runCatching {
                            startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS
                                )
                            )
                            Toast.makeText(
                                this@MainActivity,
                                "在列表里找「气泡胶囊·保活」，打开即可",
                                Toast.LENGTH_LONG
                            ).show()
                        }.onFailure {
                            Toast.makeText(
                                this@MainActivity, "打不开系统设置：${it.message}", Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            )
            // dev-1077 §19.243 / dev-1080 §19.247：玻璃质感三选一（透明 / 磨砂 / 纹理），磨砂唯一入口
            val matBtns = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val matBtnList = ArrayList<Pair<Int, TextView>>()
            fun refreshMatButtons() {
                val cur = GlassStyle.material(this@MainActivity)
                matBtnList.forEach { (m, btn) ->
                    val on = m == cur
                    btn.setTextColor(if (on) Color.WHITE else 0xFF4A4F5C.toInt())
                    btn.background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(if (on) 0xFF2F6BFF.toInt() else 0xFFEEF1F7.toInt())
                        setStroke(dp(1), if (on) 0xFF2F6BFF.toInt() else 0xFFDCE1EB.toInt())
                    }
                }
            }
            listOf(
                GlassStyle.MATERIAL_CLEAR to "透明",
                GlassStyle.MATERIAL_FROSTED to "磨砂",
                GlassStyle.MATERIAL_TEXTURE to "纹理"
            ).forEachIndexed { idx, (m, label) ->
                val btn = TextView(this@MainActivity).apply {
                    text = label
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { if (idx > 0) leftMargin = dp(6) }
                    setOnClickListener {
                        // 磨砂档仍写既有 KEY_ENABLED（内部口径不变）：选磨砂=开，选透明/纹理=关
                        sp.edit()
                            .putInt(GlassStyle.KEY_GLASS_MATERIAL, m)
                            .putBoolean(GlassStyle.KEY_ENABLED, m == GlassStyle.MATERIAL_FROSTED)
                            .apply()
                        GlassStyle.forgetAllTone()
                        RowWindowCore.refreshAll()
                        BigCapsulePanelHost.peek()?.refreshMaterials()
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                        refreshMatButtons()
                        Toast.makeText(
                            this@MainActivity,
                            "玻璃质感：" + GlassStyle.materialName(m),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                matBtnList.add(m to btn)
                matBtns.addView(btn)
            }
            refreshMatButtons()
            addView(
                settingRow(
                    "🪞", "玻璃质感",
                    "透明=清透整面折射；磨砂=中间系统模糊磨砂；纹理=玻璃内流纹/水波纹",
                    matBtns, null
                )
            )
            addView(divider())
            // dev-1080 §19.247：取消独立「胶囊磨砂」开关，磨砂统一由上面「玻璃质感」三选一控制
            // （内部仍写 KEY_ENABLED，enabled()/宿主下发口径不变）
            addView(
                settingRow(
                    "📷", "折射桌面壁纸",
                    "开=使用干净桌面壁纸作为玻璃背景源；关=不读壁纸，root/系统框架低延迟实时条带可用时继续折射，无实时帧则保留系统磨砂与底色。透镜只控制位移折射；字色仍可由壁纸、状态栏和低速取色判定",
                    sw(GlassStyle.KEY_SNAPSHOT, false) { checked ->
                        ToneSignal.clearShot()
                        // dev-1044：切换来源时清掉另一来源的残留帧；开则立即加载壁纸，关则等待实时条带。
                        GlassSnapshot.clearFrames()
                        if (checked) {
                            GlassSnapshot.noteContext(this@MainActivity)
                            GlassSnapshot.ensureFresh(this@MainActivity)
                        }
                        // 来源切换会改变可用帧与字色判定，立即重刷字色/材质
                        GlassStyle.forgetAllTone()
                        RowWindowCore.refreshAll()
                        BigCapsulePanelHost.peek()?.refreshMaterials()
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    }, null
                )
            )
            addView(divider())
            addView(
                settingRow(
                    "🧪", "液态玻璃实验台（GPU）",
                    "独立页面：棋盘底 + 胶囊，拖滑块调折射率/厚度/色散，先看效果再接进胶囊",
                    null, null
                ).also { row ->
                    row.setOnClickListener {
                        runCatching {
                            startActivity(android.content.Intent(this@MainActivity, GlassLabActivity::class.java))
                        }.onFailure {
                            Toast.makeText(this@MainActivity, "打不开：${it.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )
            addView(divider())
            addView(
                settingRow(
                    "🧪", "多系统灵动岛样式实验台",
                    "静态预览：HyperOS / iOS / Material / ColorOS / Liquid 玻璃，不接真实胶囊",
                    null, null
                ).also { row ->
                    row.setOnClickListener {
                        runCatching {
                            startActivity(android.content.Intent(this@MainActivity, IslandStyleLabActivity::class.java))
                        }.onFailure {
                            Toast.makeText(this@MainActivity, "打不开：${it.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            )
            addView(divider())
            addView(
                settingRow(
                    "🔍", "透镜/折射（物理折射）",
                    "折射开关：开=胶囊做 AGSL 折射（磨砂开只画四周，磨砂关整块折射）；关=不折射，直接用胶囊底色",
                    sw(GlassStyle.KEY_EDGE_LENS, GlassStyle.DEFAULT_EDGE_LENS) {
                        // dev-832：弯折带是算出来的，开一下立刻就该看见，不用等下一次弹出
                        RowWindowCore.refreshAll()
                        IslandBridge.updateConfig(
                            this@MainActivity, IslandPrefs.load(this@MainActivity)
                        )
                    }, null
                )
            )
            addView(divider())
            // dev-1193 §19.347：「通知中心玻璃皮肤（实验）」独立总闸取消，通知/QS/滑块/编辑统一跟随
            // 胶囊「玻璃质感 + 透镜/折射」。KEY_SHADE_GLASS 与下发字段保留，旧配置不删、不影响宿主协议。
            // dev-1036 §19.194/§19.195：Qyin Liquid Glass 选择性移植（MIT Android 光学思路）
            addView(
                settingRow(
                    "🫧", "Qyin 液态光感",
                    "默认开：在现有折射上叠加定向主高光与背光侧反光；关掉回到 1.06.08 原材质",
                    sw(GlassStyle.KEY_QYIN, GlassStyle.DEFAULT_QYIN_ON) {
                        RowWindowCore.refreshAll()
                        BigCapsulePanelHost.peek()?.refreshMaterials()
                        IslandBridge.updateConfig(this@MainActivity, IslandPrefs.load(this@MainActivity))
                    }, null
                )
            )
            addView(divider())
            // dev-1112 §19.265：清透度/按压光晕+光晕强度/每行各自一枚胶囊/在屏期间实时补拍入口已删除；
            // 前三项固定为 100% / 开启100% / 逐行开，在屏补拍旧开关本就无消费者，帧源由事件唤醒+root条带+壁纸帧接管。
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
            addView(tintPresetRow(brightness, density))
        })
    }

    /** 样式行的状态文字：点一下换档后原地改字，不用整页重建 */
    private fun findStyleStatus(v: android.view.ViewGroup): android.widget.TextView? {
        for (i in 0 until v.childCount) {
            val c = v.getChildAt(i)
            if (c is android.widget.TextView && c.text?.startsWith("当前") == true) return c
            if (c is android.view.ViewGroup) findStyleStatus(c)?.let { return it }
        }
        return null
    }

    /**
     * 四档样张（dev-723）：四枚小胶囊压在同一条渐变底板上，点哪枚就选哪档。
     *
     * 之前只能在「位置页」看真胶囊，那页纯白，四档压上去都像一块灰；这里给一块有色调的底，
     * 浓淡、乳白、冷光当场可比。样张只画底板，不走磨砂（设置页没必要截屏）。
     */
    private fun styleStrip(anchor: android.view.ViewGroup): LinearLayout {
        val ctx = this
        val strip = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    0xFF7FA6CD.toInt(), 0xFFB9A3BC.toInt(),
                    0xFFE0C6BC.toInt(), 0xFFEAD9C8.toInt()
                )
            )
        }
        strip.setOnClickListener { }   // 吃掉卡片内的空白点击，别透到外层
        for (i in 0..3) {
            val pill = TextView(ctx).apply {
                text = GlassStyle.styleName(i)
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(
                    if (GlassStyle.light(ctx, small = false, styleOverride = i))
                        0xFF101014.toInt() else 0xFFFFFFFF.toInt()
                )
                paint.isFakeBoldText = true
                background = StylePlateDrawable(
                    ctx, dp(19).toFloat(), fixedRadius = true, styleOverride = i
                )
                setOnClickListener {
                    sp.edit().putInt(GlassStyle.KEY_STYLE, i).apply()
                    GlassStyle.setStyle(i)
                    findStyleStatus(anchor)?.text =
                        "当前 ${GlassStyle.styleName(i)}（点一下换下一档）"
                    IslandBridge.updateConfig(ctx, IslandPrefs.load(ctx))
                    Toast.makeText(
                        ctx, "胶囊样式：${GlassStyle.styleName(i)}（重新弹一次胶囊生效）",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            val lp = LinearLayout.LayoutParams(dp(210), dp(38))
            lp.gravity = Gravity.CENTER_HORIZONTAL
            lp.bottomMargin = dp(8)
            strip.addView(pill, lp)
        }
        val note = TextView(ctx).apply {
            text = "点一枚直接选档 · 真机看效果请在「玻璃质感」选「磨砂」后回桌面"
            textSize = 11f
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        strip.addView(note, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        return strip
    }

    private fun tintPresetRow(
        brightnessRow: Ui.SliderRow,
        densityRow: Ui.SliderRow
    ): LinearLayout {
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
        // dev-924：八档预设 + 自定共 9 格，改为等宽均分整行，避免「自定」被右边界裁掉
        wrap.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        fun solidBg(color: Int): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(1), 0x55000000)
        }

        fun sweepBg(): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (Build.VERSION.SDK_INT >= 24) {
                gradientType = GradientDrawable.SWEEP_GRADIENT
                colors = intArrayOf(
                    0xFFFF3B30.toInt(), 0xFFFFCC00.toInt(), 0xFF34C759.toInt(),
                    0xFF32ADE6.toInt(), 0xFF5856D6.toInt(), 0xFFFF2D55.toInt(),
                    0xFFFF3B30.toInt()
                )
            } else {
                setColor(0xFF2684CE.toInt())
            }
            setStroke(dp(1), 0x55000000)
        }

        fun selectedBg(color: Int): android.graphics.drawable.LayerDrawable {
            val ring = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), color)
            }
            val solid = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            return android.graphics.drawable.LayerDrawable(arrayOf(ring, solid)).apply {
                val inset = dp(5)
                setLayerInset(1, inset, inset, inset, inset)
            }
        }

        fun addCell(name: String, dot: View, selected: Boolean, onClick: () -> Unit) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, 0, 0, 0)
                addView(dot, LinearLayout.LayoutParams(dp(28), dp(28)))
                addView(TextView(this@MainActivity).apply {
                    text = name
                    textSize = 11f
                    setTextColor(
                        if (selected) Color.parseColor("#E6000000")
                        else Color.parseColor("#99000000")
                    )
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                })
                setOnClickListener { onClick() }
            }
            row.addView(cell, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            ))
        }

        fun rebuild() {
            row.removeAllViews()
            val current = GlassStyle.tintRgb(this)
            val original = GlassStyle.tintOriginal(this)
            val customActive = GlassStyle.tintCustom(this)
            val savedCustom = sp.getInt(GlassStyle.KEY_TINT_CUSTOM_RGB, -1)
            presets.forEach { (name, rgb) ->
                val isOriginal = name == "初始"
                val selected = if (isOriginal) original && !customActive
                else !original && !customActive && (rgb and 0xFFFFFF) == (current and 0xFFFFFF)
                // dev-896：选中态 = 中间实心圆 + 外面套一个同色细环（中间留白），未选中是普通实心圆
                val swatchColor = if (isOriginal) 0x990A0A0C.toInt()
                    else 0xF2000000.toInt() or (rgb and 0xFFFFFF)
                val dot = View(this).apply {
                    background = if (selected) selectedBg(swatchColor) else solidBg(swatchColor)
                    contentDescription = name
                }
                addCell(name, dot, selected) {
                    sp.edit()
                        .putInt(GlassStyle.KEY_TINT_RGB, rgb and 0xFFFFFF)
                        .putBoolean(GlassStyle.KEY_TINT_ORIGINAL, isOriginal)
                        .putBoolean(GlassStyle.KEY_TINT_CUSTOM, false)
                        .apply()
                    rebuild()
                    GlassStyle.forgetAllTone()
                    RowWindowCore.refreshAll()
                    IslandBridge.updateConfig(
                        this@MainActivity, IslandPrefs.load(this@MainActivity)
                    )
                }
            }

            // 第九档「自定」：点击弹取色盘；选中时用当前自定色显示选中环
            val customShown = when {
                customActive -> current and 0xFFFFFF
                savedCustom >= 0 -> savedCustom and 0xFFFFFF
                else -> -1
            }
            val customDot = View(this).apply {
                background = when {
                    customShown >= 0 && customActive -> selectedBg(0xF2000000.toInt() or customShown)
                    customShown >= 0 -> solidBg(0xF2000000.toInt() or customShown)
                    customActive -> selectedBg(0xF2000000.toInt() or (current and 0xFFFFFF))
                    else -> sweepBg()
                }
                contentDescription = "自定"
            }
            addCell("自定", customDot, customActive) {
                showCustomTintDialog(brightnessRow, densityRow) { rebuild() }
            }
        }
        rebuild()
        return wrap
    }

    /** 点击「自定」：弹出取色盘，应用后写入胶囊底色并刷新大/小胶囊 */
    private fun showCustomTintDialog(
        brightnessRow: Ui.SliderRow,
        densityRow: Ui.SliderRow,
        onApplied: () -> Unit
    ) {
        val picker = ColorPickerView(this)
        // 初始色取当前胶囊实际呈现的 tint（含明度与浓度），预览和现有观感一致
        picker.setColor(GlassStyle.snapshotTint(this))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                picker,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("自定义胶囊底色")
            .setView(scroll)
            .setPositiveButton("应用") { _, _ ->
                val picked = picker.colorValue
                val rgb = picked.argb and 0xFFFFFF
                // 取色盘选的是「最终看到的颜色」：应用时把明度归中，再把 alpha 反推成浓度滑杆，
                // 这样当前样式下立即接近取色盘所见；之后两条滑杆仍可继续调。
                val densityValue = GlassStyle.densityForAlpha(this, picked.alpha)
                sp.edit()
                    .putInt(GlassStyle.KEY_TINT_RGB, rgb)
                    .putInt(GlassStyle.KEY_TINT_CUSTOM_RGB, rgb)
                    .putBoolean(GlassStyle.KEY_TINT_CUSTOM, true)
                    .putBoolean(GlassStyle.KEY_TINT_ORIGINAL, false)
                    .putInt(GlassStyle.KEY_BRIGHTNESS, GlassStyle.DEFAULT_BRIGHTNESS)
                    .putInt(GlassStyle.KEY_TINT_DENSITY, densityValue)
                    .apply()
                brightnessRow.bar.progress = GlassStyle.DEFAULT_BRIGHTNESS
                brightnessRow.refreshValue()
                densityRow.bar.progress = densityValue
                densityRow.refreshValue()
                onApplied()
                GlassStyle.forgetAllTone()
                RowWindowCore.refreshAll()
                IslandBridge.updateConfig(this, IslandPrefs.load(this))
                Toast.makeText(
                    this, "已应用自定义底色 ${picked.hexRgb}", Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("取消", null)
            .create()
        Ui.round(dialog)
        dialog.show()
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
                    "按当前「花朵大小」画一遍，留到你离开这一页",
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
                    "🧹", "清除通知栏原通知",
                    "胶囊里点掉 / 划走 / 清空时，把通知栏那条原通知一起撤掉",
                    sw(IslandPrefs.KEY_CLEAR_NOTIF, true), null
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
                // dev-959：关掉「接管状态栏」= 非注入。清掉宿主旧回执（否则 10 分钟有效期内
                // hostInjected 仍为真：本地花窗被拆、又不通知已 destroy 的宿主 → 胶囊盒消失），
                // 并立刻刷一次花，让本地岛窗/花窗当场接回来，不等下一条消息。
                if (!checked) {
                    IslandPrefs.clearHostReceipt(this@MainActivity)
                    FlowerCarrier.refresh(this@MainActivity, "接管状态栏关闭")
                }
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
            // dev-959：切到强制 API / 强制 App（非注入）时清掉宿主旧回执并立刻刷一次花，
            // 让花当场落回本地岛窗/花窗，不等 10 分钟回执过期。
            // 切回自动 / 强制 UI 时不清回执（宿主还在画，清了会先冒一朵本地花等心跳回来）。
            if (mode == IslandPrefs.CARRIER_API || mode == IslandPrefs.CARRIER_APP) {
                IslandPrefs.clearHostReceipt(this@MainActivity)
            }
            FlowerCarrier.refresh(this@MainActivity, "承载模式切换")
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
            val briefSwitch = Switch(this@MainActivity).apply {
                isChecked = IslandPrefs.diagBrief(this@MainActivity)
                setOnCheckedChangeListener { _, checked ->
                    sp.edit().putBoolean(IslandPrefs.KEY_DIAG_BRIEF, checked).apply()
                }
            }
            addView(
                settingRow(
                    "📄", "精简诊断",
                    "只留版本、卡片在屏、让位值和原因、行底、最近链路；关掉看完整版（两千多字）",
                    briefSwitch, null
                )
            )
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

    // ---------------------------------------------------------------- 实时背景（MediaProjection）

    companion object {
        private const val REQ_SCREEN_CAPTURE = 0x4B1
    }

    private fun startScreenCapture() {
        val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        if (mpm == null) {
            Toast.makeText(this, "这台设备不支持屏幕捕获", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE)
        }.onFailure {
            Toast.makeText(this, "无法发起授权：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SCREEN_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "没给屏幕捕获权限，实时背景不会开启", Toast.LENGTH_SHORT).show()
            return
        }
        // 只有 App 进程能拿到 MediaProjection（系统按 uid 校验），所以帧源在 App，
        // 注入的 SystemUI 通过 loopback 读帧 —— 这是「实时」唯一走得通的公开 API 路径。
        Toast.makeText(this, "实时背景已开启，回到桌面看胶囊边缘", Toast.LENGTH_SHORT).show()
    }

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
        // dev-853：以前是裸 CONFIG 广播（不带包名，全靠本进程接收器收）；CONFIG 现在只发宿主，
        // 改用 updateConfig：宿主拿到完整一份，进程内回调也一起触发
        runCatching { IslandBridge.updateConfig(this, IslandPrefs.load(this)) }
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
            // 重启完别急着报成功：等宿主回话，把宿主构建号对一遍才是真结果
            // dev-902：以前只对 versionCode(516)，所有 dev 包都一样，永远误报「已是新版」
            var hostBuild: String? = null
            var hostProc = ""
            var hostModule = ""
            if (newPid.isNotEmpty()) {
                for (i in 0 until 16) {
                    IslandBridge.pingHost(this@MainActivity)
                    Thread.sleep(1000L)
                    val diag = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                        .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
                    hostBuild = Regex("构建=([^｜\\s]+)").find(diag)?.groupValues?.get(1)?.trim()
                    hostProc = Regex("进程=([^｜]+)").find(diag)?.groupValues?.get(1)?.trim().orEmpty()
                    hostModule = Regex("模块=([^｜]+)").find(diag)?.groupValues?.get(1)?.trim().orEmpty()
                    if (hostBuild == BuildTag.DIAG_BUILD) break
                }
            }
            val text = when {
                out.isBlank() -> "su 没有任何输出：去「root 自检」看一眼，" +
                    "如果是空的说明 KernelSU 里没给本应用 root 授权"
                oldPid.isEmpty() -> "没找到 SystemUI 进程（${RootShell.summarize(result)}），改用「重启 Zygote」"
                newPid.isEmpty() -> "杀掉了 SystemUI（pid $oldPid）但它没回来，等几秒再看，或改用「重启 Zygote」"
                hostBuild == null -> "SystemUI 已重启（pid $oldPid→$newPid），但宿主没回话：模块可能没注入进 SystemUI"
                hostBuild == BuildTag.DIAG_BUILD -> "已重启系统界面（pid $oldPid→$newPid），宿主构建=$hostBuild 已是新版（$hostProc）"
                else -> "SystemUI 重启了（pid $oldPid→$newPid），但加载的还是旧构建 $hostBuild（本机=${BuildTag.DIAG_BUILD}）：" +
                    "模块 APK 路径没重新登记 —— 模块=$hostModule；去 Flyme Mod / LSPosed 里把「气泡胶囊」关掉再打开，或重启手机后再点重启作用域"
            }
            runOnUiThread {
                Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                IslandTapDiag.record(
                    this@MainActivity,
                    "重启作用域 old=$oldPid new=$newPid 宿主构建=$hostBuild 本机=${BuildTag.DIAG_BUILD} 模块=$hostModule ${RootShell.summarize(result)}"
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

    /** dev-1342：抽出一串 "[时间 标签 内容] [时间 ...]" 的最后 limit 条，供精简诊断限长。 */
    private fun tailDiagEntries(text: String, limit: Int): String {
        val t = text.trim()
        if (t.isEmpty() || t == "无") return t.ifEmpty { "无" }
        val parts = t.removePrefix("[").removeSuffix("]").split("] [")
        if (parts.size <= limit) return t
        return "[" + parts.takeLast(limit).joinToString("] [") + "]"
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

    private fun buildNotificationDiagText(): String {
        val granted = isNotificationAccessGranted()
        val list = IslandNotificationListener.activeSummary()
        val allowed = IslandPrefs.allowedPackages(this)
        return buildString {
            // 精简模式：只留定位问题必看的十几行。用户默认看这个，完整版在诊断页切。
            if (IslandPrefs.diagBrief(this@MainActivity)) {
                appendLine(if (granted) "通知使用权：已开启" else "通知使用权：未开启")
                appendLine("App ${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）｜ 构建 ${BuildTag.DIAG_BUILD}")
                appendLine(
                    "监听器：${if (IslandNotificationListener.connected) "已连接" else "未连接"}" +
                        " ｜ 作用域：${ScopeBridge.stateText()}" +
                        " ｜ root：${if (RootShell.suAvailable()) "可用" else "无"}"
                )
                // dev-1085：精简诊断会超过复制上限被截在 1 万字，宿主自检里最关键的「通知玻璃=」必须提前露头
                val hostSelfBrief = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                    .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
                val shadeGlassBriefFull = Regex("通知玻璃=([^｜\\n]+)").find(hostSelfBrief)?.groupValues?.get(1).orEmpty()
                // dev-1342：精简诊断只留前 300 字摘要，完整快照改由完整诊断查看，避免单行 8k~26k 字挤爆导出
                // dev-1363 §19.534：精简诊断「通知玻璃=」放宽到 480 字，保证自窗拦截计数/扫描根可见
                val shadeGlassBrief = if (shadeGlassBriefFull.length > 480) shadeGlassBriefFull.take(480) + "…" else shadeGlassBriefFull
                val hostBuildBrief = Regex("构建=([^｜\\s]+)").find(hostSelfBrief)?.groupValues?.get(1).orEmpty()
                appendLine(
                    "通知/QS玻璃：${shadeGlassBrief.ifEmpty { "宿主未回传(hostDiag=${hostSelfBrief.length})" }}" +
                        " ｜ 宿主构建=${hostBuildBrief.ifEmpty { "?" }}"
                )
                appendLine(ShizukuFrames.diag())
                appendLine(ToneSignal.diag())
                // dev-812：Shizuku 的 provider 已挪到 :shizuku 独立进程，
                // 那边的崩溃主进程收不到，靠 filesDir 里的崩溃文件带回来。
                App.lastCrash(this@MainActivity)?.let {
                    appendLine("—— 崩溃文件 ——")
                    appendLine(it)
                }
                val curBrief = IslandInbox.current()
                val flowerBrief = when {
                    IslandPrefs.hostInjected(this@MainActivity) -> "宿主"
                    DockBus.isShowing() -> "本地"
                    else -> "无"
                }
                appendLine(
                    "队列：${IslandInbox.size} 条 ｜ 当前胶囊：" +
                        (if (curBrief != null) "${appLabelOf(curBrief.pkg)}（${curBrief.pkg}）" else "无") +
                        " ｜ 花：$flowerBrief" +
                        "（窗=${if (DockBus.isShowing()) "在" else "无"}" +
                        " 可点=${if (DockBus.flowerTouchable()) "是" else "否"}" +
                        " adjust=${if (DockBus.isAdjusting()) 1 else 0}" +
                        " 守隐=${if (DockBus.isGuardHidden()) "是" else "否"}）"
                )
                if (DockBus.lastWindowCleanupFail.isNotBlank() || IslandView.lastWindowCleanupFail.isNotBlank()) {
                    appendLine("收窗失败：本地=${DockBus.lastWindowCleanupFail.ifBlank { "-" }} 岛窗=${IslandView.lastWindowCleanupFail.ifBlank { "-" }}")
                }
                appendLine(
                    "实况让位：状态栏 ${LiveReserve.rows} 位 ｜ 卡片在屏=" +
                        (if (LiveReserve.cardOnScreen()) "是" else "否") +
                        " ｜ 下移 ${(LiveReserve.px(this@MainActivity) / resources.displayMetrics.density).toInt()}dp" +
                        " ｜ 最近 ${LiveReserve.lastChangeText()}"
                )
                appendLine("让位史：${LiveReserve.changeHistoryText()}")
                appendLine("可回复：${IslandReply.diagText()} ｜ 计时=${CapsuleCountdown.diagText()}")
                appendLine("撤原通知：${IslandNotificationListener.lastCancelInfo} ｜ 开关=${IslandPrefs.load(this@MainActivity).clearNotifOnDismiss}")
                appendLine(
                    "胶囊样式：${GlassStyle.styleName(GlassStyle.style(this@MainActivity))}" +
                        " ｜ 磨砂=${if (GlassStyle.enabled(this@MainActivity)) "开" else "关"}" +
                        " ｜ 浓度=${GlassStyle.density(this@MainActivity)}" +
                        " ｜ 透镜=${if (GlassStyle.lensOn(this@MainActivity)) "开" else "关"}" +
                        " ｜ 玻璃=${if (GlassStyle.classicGlass(this@MainActivity)) "经典(正式版)" else "AGSL折射"}" +
                        " ｜ 折参=${GlassStyle.gpuRaw(this@MainActivity)}" +
                        " ｜ Qyin=${if (GlassStyle.qyinOn(this@MainActivity)) "开" else "关"}/清${GlassStyle.qyinClarity(this@MainActivity)}/晕${if (GlassStyle.qyinGlint(this@MainActivity)) GlassStyle.qyinShine(this@MainActivity) else 0}" +
                        " ｜ 快照=${if (GlassSnapshot.ready()) "就绪" else "待抓"}"
                )
                appendLine(
                    LiveWindowA11yService.diagText() + "(" + LiveWindowA11yService.lastGrabMode + ") ｜ " +
                    "绘制：${GlassGpu.diagText()} ｜ ${GlassEdgeRim.diagText()}｜ 直连=${HostBigDirect.sinkCount} ｜ ${HostBigDirect.glassDiag()} ｜ 快照=" +
                        (if (GlassSnapshot.ready()) "就绪" else "待抓") +
                        "（${(GlassSnapshot.ageMs() / 1000).coerceAtLeast(0)}s 前） ｜ ${GlassSnapshot.stripDiag()}" +
                        " ｜ ${GlassSnapshot.sourceDiag()}"
                )
                appendLine("撤回：${IslandOverlayService.undoDiag}")
                // 新通道（717 起）要宿主也换新版才有；宿主还没重启时退回去读它的心跳自检，
                // 里面本来就有「注入花=在/无」和花样式，够判断这朵花到底画没画
                val hostSelf = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                    .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
                val flowerBits = Regex("注入花=(在|无)").find(hostSelf)?.value.orEmpty() +
                    Regex("花=(混合|消息|唱片|无)｜音乐=[^｜]*").find(hostSelf)?.value?.let { " $it" }.orEmpty()
                appendLine("注入花：${DockBus.hostFlowerDiag.ifEmpty { flowerBits.ifEmpty { "宿主没回传" } }}")
                appendLine(LiveReserve.briefDiag(this@MainActivity))
                // dev-1357：精简诊断带最近一局测试台小面板的模糊坐标/心跳/事件尾史，完整史仍只在完整诊断。
                val panelBlurTail = Regex("小面板精简史=(.*?)(?=｜通知皮肤探针=)", RegexOption.DOT_MATCHES_ALL)
                    .find(hostSelfBrief)?.groupValues?.get(1)?.trim().orEmpty()
                if (panelBlurTail.isNotBlank() && panelBlurTail != "无") {
                    appendLine("小面板测试尾史：${panelBlurTail.take(2700)}")
                }
                // dev-1358 §19.529：SF 侧实际持有的模糊区域（root 抓 dumpsys SurfaceFlinger）
                // dev-1361 §19.532：区块数值 + 宿主心跳对照
                // dev-1362 §19.533：geom 全量行 + 运动字段，精简诊断放宽到 2800 字
                appendLine("小面板SF探针：${SfBlurProbe.text.take(2800)}")
                // dev-965：精简诊断补状态栏探针一行（dev-964 只加在完整诊断里，精简看不到）
                // dev-967：补守护现场（为什么 App 自判没生效 / 横屏与视频包是什么）
                appendLine(
                    "守护：抑制=${if (GameGuard.isSuppressed()) "真" else "假"}" +
                        " ｜ 横屏=${if (GameGuard.isLandscape(this@MainActivity)) "是" else "否"}" +
                        " ｜ appVideo=${if (GameGuard.appVideoActive()) "真" else "假"}" +
                        " ｜ 横屏视频包=${IslandNotificationListener.playingVideoSessionPackage(this@MainActivity) ?: "无"}" +
                        " ｜ 探针=${if (StatusBarProbe.isRunning()) "运行" else "停"}"
                )
                appendLine(
                    "横屏落位：" + runCatching {
                        (BigCapsulePanelHost.peek() as? MediaIslandView)?.landscapeDiag() ?: "无大胶囊窗"
                    }.getOrElse { "读取失败:${it.message}" }
                )
                appendLine("最近触摸留存：${IslandTapDiag.lastTouchText(this@MainActivity)}")
                appendLine("最后在屏几何：${IslandTapDiag.lastSceneText(this@MainActivity)}")
                appendLine("横屏窗口史：${IslandTapDiag.landEventText()}")
                appendLine(
                    "状态栏探针：${StatusBarProbe.diagText()}" +
                        " ｜ topPulled=${if (LiveReserve.topPulled()) "真" else "假"}" +
                        " ｜ 5秒窗=${LiveReserve.pullWindowDiag()}" +
                        " ｜ 花窗落位=${DockBus.liveGeometry()}" +
                        " ｜ ${DockBus.healthDiag()}" +
                        " ｜ ${FlowerBurnIn.diagText(this@MainActivity)}"
                )
                // dev-1342：精简诊断探环各留最近 36 条（约 3~6KB），够覆盖一次下拉/轻拉现场
                appendLine("下拉探环A（App ${BuildTag.DIAG_BUILD}）：${PullDiag.summary(36)}")
                appendLine(
                    "下拉探环H（宿主）：" + tailDiagEntries(
                        Regex("下拉探环H=([^｜\\n]+)").find(hostSelf)?.groupValues?.get(1) ?: "无",
                        36
                    )
                )
                appendLine("状态栏原始（本轮）：")
                val rawBrief = StatusBarProbe.rawDiagText()
                appendLine(if (rawBrief.length > 500) rawBrief.take(500) + "…" else rawBrief)
                // dev-968：避让触发统计（退出横屏后也能确认避让到底跑没跑）
                appendLine("状态栏避让：${DockBus.stripDiag()}")
                // dev-970：最近一次下拉触发前后时段链路（看刷花/让位/隐藏到底走了哪条）
                appendLine("下拉现场：")
                appendLine(IslandTapDiag.formatAroundPull(this@MainActivity, LiveReserve.lastPullWallMs()))
                appendLine("最近链路：")
                append(IslandTapDiag.formatCompact(this@MainActivity, 8))
                return@buildString
            }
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
            // dev-813：Shizuku 的 provider 跑在 `:shizuku` 独立进程，那边的崩溃主进程收不到，
            // 靠 filesDir 里的崩溃文件带回来。这一段要加在「用户实际看到」的这条链上。
            appendLine(ShizukuFrames.diag())
            appendLine("快照抹除：固定矩形=${GlassSnapshot.fixedRectCount()} 个 ｜ ${GlassSnapshot.rectsDiag()}")
            appendLine(SkipScreenshot.diag())
            appendLine(
                LiveWindowA11yService.diagText() + "(" + LiveWindowA11yService.lastGrabMode + ") ｜ " +
                    GlassSnapshot.stripDiag() + " ｜ " + GlassSnapshot.sourceDiag() +
                    " ｜ 前景=" + A11yWindows.appWindowPkg.ifEmpty { "-" } + "/" +
                    A11yWindows.appWindowTitle.ifEmpty { "-" } + "/home=" + A11yWindows.appWindowIsHome +
                    " ｜ 底图=" + (if (GlassSnapshot.homeBaseReady()) "有" else "无") +
                    " ｜ 末帧=" + GlassSnapshot.lastFinishDiag
            )
            appendLine("抓帧史：" + LiveWindowA11yService.grabHistText())
            appendLine(ToneSignal.diag())
            appendLine(App.healthText())
            appendLine(App.exitReasonText(this@MainActivity))
            appendLine(IslandOverlayService.fgsText(this@MainActivity))
            appendLine(IslandOverlayService.keepText(this@MainActivity))
            App.lastCrash(this@MainActivity)?.let {
                appendLine("—— 崩溃文件 ——")
                appendLine(it)
            } ?: appendLine("—— 崩溃文件 —— 无（`:shizuku` 进程没崩过，或还没被 Shizuku 调用）")
            appendLine("最近一条：${IslandNotificationListener.debugInfo()}")
            appendLine("可回复：${IslandReply.diagText()} ｜ 队列里带 key=${IslandInbox.replyKeyDiag()}")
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
            appendLine("── 最近链路（本进程，最多 24 条，重复合并 ×N）──")
            appendLine("帧率常驻：")
            appendLine(IslandTapDiag.formatPerfSnapshot(this@MainActivity))
            appendLine("最近事件：${IslandTapDiag.read(this@MainActivity) ?: "还没有事件记录"}")
            appendLine("胶囊链路：")
            appendLine(IslandTapDiag.formatCompact(this@MainActivity, 24))
            appendLine("花环（本进程 ${BuildTag.DIAG_BUILD}）：${FlowerLoopDiag.summary(16)}")
            appendLine("── 上个进程最后几条（dev-846 进程重启时快照）──")
            appendLine(IslandTapDiag.formatPrevCompact(this@MainActivity))
            appendLine("高德导航链路（Link）：bound=${AmapLinkNav.isBound} ｜ ${AmapLinkNav.diagText(this@MainActivity)}")
            appendLine("高德导航快照：${AmapLinkNav.snapshotText()}")
            appendLine("高德转向图标探测：${AmapIconProbe.diagText(this@MainActivity)}")
            appendLine(
                "实况让位：状态栏实况 ${LiveReserve.rows} 位 ｜ 卡片在屏=${if (LiveReserve.cardOnScreen()) "是" else "否"}" +
                " ｜ 常驻让位=${if (IslandPrefs.liveReserveAlways(this@MainActivity)) "开" else "关"}" +
                    " ｜ 每条 ${IslandPrefs.liveAvoidDp(this@MainActivity)}dp" +
                    " ｜ 胶囊下移 ${(LiveReserve.px(this@MainActivity) / resources.displayMetrics.density).toInt()}dp" +
                    " ｜ 最近让位=${LiveReserve.lastChangeText()}" +
                    " ｜ 让位史=${LiveReserve.changeHistoryText()}" +
                    " ｜ 花不吃让位"
            )
            appendLine("实况占用：${IslandNotificationListener.liveDiagText(this@MainActivity)}")
            appendLine("全窗（root）：${LiveReserve.allWinText()}")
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
            appendLine("状态栏探针（dev-964）：${StatusBarProbe.diagText()}")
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
            appendLine(
                "玻璃开关：磨砂=${GlassStyle.enabled(this@MainActivity)} " +
                    "材质=${GlassStyle.materialName(GlassStyle.material(this@MainActivity))} " +
                    "透镜=${GlassStyle.lensOn(this@MainActivity)} " +
                    "壁纸源=${GlassStyle.wallpaperSourceEnabled(this@MainActivity)} " +
                    "实时条带=${GlassStyle.lowLatencyStripEnabled(this@MainActivity)} " +
                    "经典=${GlassStyle.classicGlass(this@MainActivity)} " +
                    "玻璃路径=${GlassStyle.glassPath(this@MainActivity)}"
            )
            appendLine("小面板位移采样：${AppRowPanel.moveDiagText()}")
            appendLine(
                "窗玻璃最近绘制：坐标=${GlassPillDrawable.winLastPos} " +
                    "分支=${GlassPillDrawable.winLastMode} " +
                    "shader=${GlassPillDrawable.winUniforms.ifBlank { "无" }}"
            )
            // dev-1325 §19.484：本进程大胶囊行（bigrow）与自绘 windowPill（win）分槽报时。
            // UI 注入宿主时真正的行绘制在 SystemUI 进程，App 进程此槽为 0 属正常，宿主落位看
            // 下方「宿主建窗实测」；不能把这里的「未画」误判成宿主行没绘制。
            runCatching {
                val bigAge = if (GlassPillDrawable.bigRowLastDrawAt > 0L)
                    (android.os.SystemClock.uptimeMillis() - GlassPillDrawable.bigRowLastDrawAt)
                        .coerceAtLeast(0L).toString() + "ms前"
                else "未画（UI注入宿主时正常；宿主区域见宿主建窗实测）"
                appendLine(
                    "本进程大胶囊行玻璃：坐标=${GlassPillDrawable.bigRowLastDrawPos}" +
                        "(${GlassPillDrawable.bigRowLastPosSrc}) " +
                        "${GlassPillDrawable.bigRowLastW.toInt()}x${GlassPillDrawable.bigRowLastH.toInt()} " +
                        "龄=$bigAge 膜=${GlassPillDrawable.lastBigRowFrostedMode.ifBlank { "-" }} " +
                        "总绘=${GlassPillDrawable.bigRowDrawCount}"
                )
            }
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
            appendLine("  · SF模糊探针（" + SfBlurProbe.runs + "次）：" + SfBlurProbe.text.take(4000))
            appendLine("游戏/视频守护（App 侧，判定在宿主那行）：${GameGuard.diag()}")
            appendLine("Flyme 版本判定：${RomCompat.flymeVersion ?: "未识别"}（Flyme=${RomCompat.isFlyme}，主版本=${RomCompat.flymeMajor ?: "-"}）")
            appendLine("SystemUI 宿主：${hostDiag ?: "无自检信息（还没收到宿主应答）"}")
            appendLine(
                "下拉探环H（宿主 ${BuildTag.DIAG_BUILD}）：" +
                    (Regex("下拉探环H=([^｜\\n]+)").find(hostDiag.orEmpty())?.groupValues?.get(1) ?: "无")
            )
            appendLine("下拉探环A（App ${BuildTag.DIAG_BUILD}）：${PullDiag.summary(120)}")
            // dev-958：宿主大胶囊（写手=宿主→App 隐身）这条链的状态一次摊开，定位「隐身了但宿主没画」
            runCatching {
                val mirrorView = BigCapsulePanelHost.peek()
                appendLine(
                    "宿主大胶囊镜像：" + HostBigMirror.diagText(
                        armed = mirrorView?.isMirrorArmed() == true,
                        mode = mirrorView?.isMirroring() == true
                    ) + " ｜ 直连sink=" + HostBigDirect.diagText()
                )
            }
            // 宿主还跑着上一版代码时，看着像"改了没用"，其实根本没加载新代码
            val hostBuild = Regex("构建=([^｜\\s]+)").find(hostDiag.orEmpty())
                ?.groupValues?.get(1)?.trim()
            if (!hostBuild.isNullOrEmpty() && hostBuild != BuildTag.DIAG_BUILD) {
                appendLine("⚠ 宿主构建=$hostBuild，App 构建=${BuildTag.DIAG_BUILD}：SystemUI 还在跑旧代码。" +
                    "重启作用域 / Zygote 都点过还这样，就是模块 APK 路径没重新登记：" +
                    "去 Flyme Mod / LSPosed 里把「气泡胶囊」关掉再打开，然后重启作用域或重启手机")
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
    }

    private fun showNotificationDiagNow() {
        showNotificationDiagDialog(buildNotificationDiagText())
    }

    private fun showNotificationDiagDialog(initialBody: String) {
        // 正文可长按选词复制；点「复制」时现场 ping 宿主并等新自检落盘后重算正文，避免导出旧缓存。
        val diagView = TextView(this).apply {
            text = initialBody
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setTextColor(0xFF202124.toInt())
        }
        val diagScroll = ScrollView(this).apply { addView(diagView) }
        diagViewRef = diagView
        fun hostSelfTime(): String {
            val s = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
            return Regex("自检=(\\d{2}:\\d{2}:\\d{2})").find(s)?.groupValues?.get(1).orEmpty()
        }
        fun formatExport(body: String, freshPong: Boolean): String = buildString {
            val exportAt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                .format(java.util.Date())
            val hostSelf = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
            val fullGlass = Regex("通知玻璃=(.*?)｜签名=", RegexOption.DOT_MATCHES_ALL)
                .find(hostSelf)?.groupValues?.get(1).orEmpty()
            appendLine("气泡胶囊诊断 ｜ ${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）｜ ${BuildTag.DIAG_BUILD}" +
                " ｜ 宿主自检=${hostSelfTime().ifBlank { "未知" }}")
            appendLine("导出时间=$exportAt ｜ 快照方式=${if (freshPong) "已等新PONG回传" else "等待PONG超时/未变化，取最新缓存"}")
            appendLine("Device: ${RomCompat.platformLabel}")
            // dev-1342：精简诊断不再附带 26k 字的宿主玻璃完整快照，保留正文里的 300 字摘要；完整诊断照旧
            if (!IslandPrefs.diagBrief(this@MainActivity) && fullGlass.isNotBlank() && !body.contains("SystemUI 宿主：")) {
                appendLine("通知/QS玻璃完整快照=$fullGlass")
            }
            append(body)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (IslandPrefs.diagBrief(this)) "通知诊断（精简）" else "通知诊断（完整）")
            .setView(diagScroll)
            .setNegativeButton("复制", null)
            .setNeutralButton("时间链路") { _, _ -> showTimelineDialog() }
            .setPositiveButton("知道了", null)
            .setOnDismissListener { diagViewRef = null }
            .create()
        dialog.setOnShowListener {
            val copyBtn = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
            copyBtn?.setOnClickListener {
                if (!copyBtn.isEnabled) return@setOnClickListener
                copyBtn.isEnabled = false
                copyBtn.text = "刷新中…"
                val prefs = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                val initialHostDiag = prefs.getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
                runCatching { IslandBridge.pingHost(this@MainActivity) }
                val startedAt = android.os.SystemClock.uptimeMillis()
                val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
                val poll = object : Runnable {
                    override fun run() {
                        if (!dialog.isShowing) return
                        val cur = prefs.getString(IslandPrefs.KEY_HOST_DIAG, null).orEmpty()
                        val elapsed = android.os.SystemClock.uptimeMillis() - startedAt
                        val fresh = cur.isNotBlank() && cur != initialHostDiag
                        if (fresh || elapsed >= 1500L) {
                            val freshBody = buildNotificationDiagText()
                            diagView.text = freshBody
                            val body = formatExport(freshBody, fresh)
                            val ok = runCatching {
                                val cm = getSystemService(android.content.ClipboardManager::class.java)
                                cm.setPrimaryClip(
                                    android.content.ClipData.newPlainText("气泡胶囊诊断", body)
                                )
                            }.isSuccess
                            val selfTime = hostSelfTime().ifBlank { "未知" }
                            Toast.makeText(
                                this@MainActivity,
                                when {
                                    !ok -> "复制被系统拦，请长按正文选择"
                                    fresh -> "已复制最新诊断（宿主自检 $selfTime，${body.length} 字）"
                                    else -> "等待新自检超时，已复制最新缓存（宿主自检 $selfTime）"
                                },
                                Toast.LENGTH_LONG
                            ).show()
                            dialog.dismiss()
                        } else {
                            uiHandler.postDelayed(this, 100L)
                        }
                    }
                }
                uiHandler.postDelayed(poll, 100L)
            }
        }
        dialog.show()
    }

    private fun showTimelineDialog() {
        var current = IslandTapDiag.formatTimeline(this@MainActivity, 120)
        // dev-852：进程一起来自动抓的那份系统日志（如果抓到了）放在最前面
        runCatching { AutoSysLog.read(this@MainActivity) }.getOrNull()?.let { auto ->
            current = "── 进程重启后自动抓的系统日志 ──\n$auto\n\n$current"
        }
        val view = android.widget.TextView(this).apply {
            text = current
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setTextColor(0xFF202124.toInt())
        }
        val scroll = android.widget.ScrollView(this).apply { addView(view) }
        // dev-898：Shizuku 没跑时退回 root，并带一份 crash 缓冲（SystemUI 崩溃栈）
        val sysBtn = android.widget.Button(this)
        sysBtn.text = "抓系统日志（Shizuku / root）"
        sysBtn.textSize = 12f
        sysBtn.setOnClickListener {
            if (!ShizukuFrames.granted && !RootShell.suAvailable()) {
                Toast.makeText(
                    this@MainActivity,
                    "Shizuku 未运行且 root 不可用：先启动一次 Shizuku，或给气泡胶囊 root 授权",
                    Toast.LENGTH_LONG
                ).show()
                runCatching { ShizukuFrames.request(this@MainActivity) }
                return@setOnClickListener
            }
            sysBtn.isEnabled = false
            sysBtn.text = "抓日志中…"
            Thread {
                // dev-898：Shizuku 优先，没运行/没授权/连不上就用 root；两条都带 SystemUI crash 缓冲
                val raw = AutoSysLog.grabNow(this@MainActivity, waitShizuku = true)
                val result = when {
                    raw == null -> "抓系统日志失败：Shizuku 未运行且 root 抓取没有输出"
                    raw.isBlank() -> "（logcat 里没搜到相关行：可能日志已经滚掉了，下次一出现就点）"
                    else -> raw
                }
                runOnUiThread {
                    sysBtn.isEnabled = true
                    sysBtn.text = "抓系统日志（Shizuku / root）"
                    current = result
                    view.text = result
                }
            }.start()
        }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(sysBtn)
            addView(
                scroll,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("胶囊时间链路")
            .setView(box)
            .setPositiveButton("关闭", null)
            // 复制：链路经常要整段贴出来对时间，原来只能长按选中一段段抠
            .setNegativeButton("复制") { _, _ ->
                copyTimeline(current)
                // AlertDialog 的按钮点了就关，这里复制完立刻重开，接着看
                showTimelineDialog()
            }
            .setNeutralButton("清空") { _, _ -> IslandTapDiag.clearEvents(this@MainActivity) }
            .show()
    }

    /** 把整段时间链路（或当前显示的系统日志）塞进剪贴板 */
    private fun copyTimeline(text: String = IslandTapDiag.formatTimeline(this@MainActivity, 120)) {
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