package com.example.dynamicislandxposed

import android.content.Context
import android.content.Intent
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
    private val BG_COLOR = 0xFFF4F5F9.toInt()
    private val ROW_PRESSED = 0xFFE4E7EE.toInt()
    private val APP_ICON = "@app"
    private val TEXT_MAIN = 0xFF17181C.toInt()
    private val TEXT_HINT = 0xFF8A8F9C.toInt()

    override fun onResume() {
        super.onResume()
        // 从位置页返回时，宿主的预览胶囊可能还压在花上（它不认 App 的 previewVisible）。
        // 回到设置页一律只收预览，真实消息和未读花不动。
        IslandBridge.hidePreview(this)
        runCatching {
            startService(Intent(this, IslandOverlayService::class.java).apply {
                action = IslandOverlayService.ACTION_HIDE_PREVIEW
            })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
    }

    private fun showMedia() = openPage("音乐与播放") {
        val delaySec = sp.getInt(IslandPrefs.KEY_MEDIA_COLLAPSE_S, 3).coerceIn(1, 10)
        val delayRow = Ui.SliderRow(
            this@MainActivity, "回缩延时", 9, delaySec - 1
        ) { v -> "${v + 1} 秒" }
        delayRow.onValueChanged = { v ->
            sp.edit().putInt(IslandPrefs.KEY_MEDIA_COLLAPSE_S, v + 1).apply()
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
                    "🧪", "接管原生媒体面板", null,
                    sw(IslandPrefs.KEY_MEDIA_HOST_PANEL, false), null
                )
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
        addView(sectionTitle("大胶囊里的行"))
        addView(card {
            addView(settingRow("⬇", "下载任务胶囊", null, downloadSwitch, null))
            addView(divider())
            addView(settingRow("📞", "通话胶囊", null, callSwitch, null))
        })
        addView(sectionTitle("通知处理"))
        addView(card {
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
            addView(avoidRow)
            addView(divider())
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
        addView(sectionTitle("权限"))
        addView(card {
            addView(
                settingRow(
                    "🔔", "通知使用权",
                    if (isNotificationAccessGranted()) "已开启，正在监听通知" else "未开启，收不到任何通知",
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
                    "🖥", "接管状态栏",
                    if (RomCompat.isHarmonyOS) "鸿蒙设备不支持，已自动关闭"
                    else if (hostSwitch.isChecked) "已接管，气泡画在 SystemUI 注入层" else "未接管，画在应用浮动窗",
                    hostSwitch, null
                )
            )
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
        addView(sectionTitle("工具"))
        addView(card {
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
            addView(
                settingRow(
                    "🎛", "打开控制面板", null,
                    sw(IslandPrefs.KEY_CONTROL_PANEL, true), null
                )
            )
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
        // 并行抓一份窗口列表：View 树里找不到胶囊时，窗口名能直接说明它是哪个进程画的
        Thread {
            runCatching {
                val r = RootShell.run("dumpsys window windows | grep -F 'Window #' | head -40", 8000L)
                if (r.output.isNotBlank()) {
                    getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(IslandPrefs.KEY_WINDOW_DUMP, r.output.trim().take(1500)).apply()
                }
            }
        }.start()
        android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed({ showNotificationDiagNow() }, 1800L)
    }

    private fun showNotificationDiagNow() {
        val granted = isNotificationAccessGranted()
        val list = IslandNotificationListener.activeSummary()
        val allowed = IslandPrefs.allowedPackages(this)
        val text = buildString {
            appendLine(if (granted) "通知使用权：已开启" else "通知使用权：未开启")
            appendLine("App 版本：${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）")
            appendLine("监听器连接：${if (IslandNotificationListener.connected) "已连接" else "未连接（去系统设置把通知使用权关掉再打开）"}")
            appendLine("root：${if (RootShell.suAvailable()) "可用（可用「重启作用域 / 重启 Zygote」换代码）" else "未检测到 su"}")
            appendLine("最近一条：${IslandNotificationListener.debugInfo()}")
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
                        " ｜音乐行=${if (DockBus.mediaExpanded) "在" else "无"}"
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
            appendLine("最近事件：${IslandTapDiag.read(this@MainActivity) ?: "还没有事件记录"}")
            appendLine("胶囊链路（最近 8 条，完整看「时间链路」）：")
            appendLine(IslandTapDiag.formatCompact(this@MainActivity, 8))
            appendLine("高德导航链路（Link）：bound=${AmapLinkNav.isBound} ｜ ${AmapLinkNav.diagText(this@MainActivity)}")
            appendLine("高德导航快照：${AmapLinkNav.snapshotText()}")
            appendLine("高德转向图标探测：${AmapIconProbe.diagText(this@MainActivity)}")
            appendLine(
                "实况让位：状态栏实况 ${LiveReserve.rows} 条 ｜ 每条 ${IslandPrefs.liveAvoidDp(this@MainActivity)}dp" +
                    " ｜ 当前下移 ${(LiveReserve.px(this@MainActivity) / resources.displayMetrics.density).toInt()}dp"
            )
            appendLine("设备系统：${RomCompat.platformLabel}" +
                if (RomCompat.isHarmonyOS) " ｜ 已自动关闭：${RomCompat.disabledFeatures.joinToString("、")}"
                else "")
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
            appendLine("接管状态栏：${describeHostState()}")
            val winDump = getSharedPreferences(IslandPrefs.PREFS_NAME, MODE_PRIVATE)
                .getString(IslandPrefs.KEY_WINDOW_DUMP, null)
            if (winDump.isNullOrBlank()) {
                appendLine("窗口列表：没抓到（root 没通或这轮还在跑，再点一次诊断）")
            } else {
                appendLine("窗口列表（root）：")
                winDump.lineSequence().take(14).forEach { appendLine("  " + it.trim().take(70)) }
            }
            appendLine("当前系统通知数：${list.size}")
            if (list.isEmpty()) {
                append("（列表为空：说明这条通知确实已从系统移除，不是被气泡胶囊遮住）")
            } else {
                list.forEach { appendLine("· $it") }
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("通知诊断")
            .setMessage(text)
            .setNeutralButton("时间链路") { _, _ -> showTimelineDialog() }
            .setPositiveButton("知道了", null)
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
            .setNeutralButton("清空") { _, _ -> IslandTapDiag.clearEvents(this@MainActivity) }
            .show()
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