package com.example.dynamicislandxposed

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * 位置调整：一次只调一组 ——
 *  · [SECTION_FLOWER] 花（收起后的那朵黑圆，界面上叫「胶囊盒」）
 *  · [SECTION_CAPSULE] 胶囊（展开后的那条）
 *
 * 界面上只有滑杆，没有任何按键、也没有滑杆标题文字；拖动即生效、松手即保存。
 */
class IslandPositionActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SECTION = "section"
        const val SECTION_FLOWER = "flower"
        const val SECTION_CAPSULE = "capsule"
    }

    private lateinit var snapshot: IslandPrefs.Snapshot
    private var section = SECTION_FLOWER

    private val yMaxDp = 160
    private val yMinDp = -60
    private val xMaxDp = 120
    private val widthMinPercent = 60
    private val dockMinDp = 14
    private val dockMaxDp = 72
    /** 注入侧把花锁在状态栏带子里，竖向只能 ±15dp；位置页跟着收口，免得滑杆拖了不动 */
    private val dockYMinDp = -FlowerSlot.OFFSET_Y_DP
    private val dockYMaxDp = FlowerSlot.OFFSET_Y_DP

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var previewPending = false
    private var previewVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        snapshot = IslandPrefs.load(this)
        section = intent?.getStringExtra(EXTRA_SECTION) ?: SECTION_FLOWER

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFFF4F5F9.toInt())
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                Ui.dp(this@IslandPositionActivity, 8),
                Ui.dp(this@IslandPositionActivity, 26),
                0, 0
            )
        }
        header.addView(TextView(this).apply {
            text = "‹"
            textSize = 31f
            setTextColor(0xFF17181C.toInt())
            setPadding(
                Ui.dp(this@IslandPositionActivity, 4), 0,
                Ui.dp(this@IslandPositionActivity, 2),
                Ui.dp(this@IslandPositionActivity, 7)
            )
            setOnClickListener { finish() }
        })
        header.addView(TextView(this).apply {
            text = if (section == SECTION_FLOWER) "胶囊盒" else "胶囊"
            textSize = 27f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(0xFF17181C.toInt())
        })
        root.addView(header)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                Ui.dp(this@IslandPositionActivity, 30),
                Ui.dp(this@IslandPositionActivity, 20),
                Ui.dp(this@IslandPositionActivity, 30),
                Ui.dp(this@IslandPositionActivity, 32)
            )
        }
        if (section == SECTION_FLOWER) buildFlowerGroup(content) else buildCapsuleGroup(content)
        root.addView(content)

        setContentView(ScrollView(this).apply {
            addView(root)
            isVerticalScrollBarEnabled = false
        })
    }

    // ------------------------------------------------------------ 胶囊盒（花）

    private fun buildFlowerGroup(parent: LinearLayout) {
        addSlider(
            parent, "胶囊盒直径", dockMaxDp - dockMinDp,
            (snapshot.dockDp - dockMinDp).coerceIn(0, dockMaxDp - dockMinDp)
        ) { v ->
            snapshot = snapshot.copy(dockDp = (v + dockMinDp).coerceIn(dockMinDp, dockMaxDp))
            "直径 ${snapshot.dockDp}dp"
        }
        addSlider(
            parent, "胶囊盒水平偏移", xMaxDp * 2,
            (snapshot.dockXDp + xMaxDp).coerceIn(0, xMaxDp * 2)
        ) { v ->
            snapshot = snapshot.copy(dockXDp = v - xMaxDp)
            "水平偏移 ${snapshot.dockXDp}dp"
        }
        addSlider(
            parent, "胶囊盒垂直偏移", dockYMaxDp - dockYMinDp,
            (snapshot.dockYDp - dockYMinDp).coerceIn(0, dockYMaxDp - dockYMinDp)
        ) { v ->
            snapshot = snapshot.copy(dockYDp = (v + dockYMinDp).coerceIn(dockYMinDp, dockYMaxDp))
            "垂直偏移 ${snapshot.dockYDp}dp"
        }
    }

    // ------------------------------------------------------------ 胶囊

    private fun buildCapsuleGroup(parent: LinearLayout) {
        addSlider(
            parent, "胶囊垂直位置", yMaxDp - yMinDp,
            (snapshot.yDp - yMinDp).coerceIn(0, yMaxDp - yMinDp)
        ) { v ->
            snapshot = snapshot.copy(yDp = (v + yMinDp).coerceIn(yMinDp, yMaxDp))
            "垂直位置 ${snapshot.yDp}dp"
        }
        addSlider(
            parent, "胶囊水平偏移", xMaxDp * 2,
            (snapshot.xDp + xMaxDp).coerceIn(0, xMaxDp * 2)
        ) { v ->
            snapshot = snapshot.copy(xDp = v - xMaxDp)
            "水平偏移 ${snapshot.xDp}dp"
        }
        addSlider(
            parent, "胶囊宽度", 100 - widthMinPercent,
            (snapshot.widthPercent - widthMinPercent).coerceIn(0, 100 - widthMinPercent)
        ) { v ->
            snapshot = snapshot.copy(widthPercent = (v + widthMinPercent).coerceIn(widthMinPercent, 100))
            "宽度 ${snapshot.widthPercent}%"
        }
    }

    /**
     * 一条带名字的滑杆：名字留在上面、值显示在右侧徽标里，没有说明文字。
     * [applyValue] 负责把滑杆值写进 snapshot 并返回要显示的文字。
     */
    private fun addSlider(
        parent: LinearLayout,
        title: String,
        max: Int,
        initial: Int,
        applyValue: (Int) -> String
    ) {
        val row = Ui.SliderRow(this, title, max, initial.coerceIn(0, max), applyValue)
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = Ui.dp(this@IslandPositionActivity, 8) }
        row.onValueChanged = { schedulePreview() }
        row.onTrackingStop = {
            previewPending = false
            handler.removeCallbacksAndMessages(null)
            doPreview()
            IslandPrefs.save(this, snapshot)
            IslandBridge.updateConfig(this, snapshot)
        }
        parent.addView(row)
    }

    // ------------------------------------------------------------ 预览

    private fun schedulePreview() {
        if (previewPending) return
        previewPending = true
        handler.postDelayed({
            previewPending = false
            doPreview()
        }, 140L)
    }

    private fun doPreview() {
        IslandPrefs.save(this, snapshot)
        IslandBridge.updateConfig(this, snapshot)
        if (section == SECTION_FLOWER) previewFlower() else previewCapsule()
    }

    private fun previewFlower() {
        hideCapsulePreview()
        val hostDrawsNow = IslandPrefs.hostInjected(this) &&
            (IslandInbox.size > 0 || DockBus.mediaDocked)
        if (hostDrawsNow) return
        DockBus.previewFlower(this, snapshot.dockDp, snapshot.dockXDp, snapshot.dockYDp)
    }

    private fun previewCapsule() {
        val intent = Intent(this, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_SHOW_ISLAND
            putExtra(IslandOverlayService.EXTRA_TITLE, "微信 · 张三")
            putExtra(IslandOverlayService.EXTRA_TEXT, "气泡胶囊位置预览")
            putExtra(IslandOverlayService.EXTRA_PKG, IslandPrefs.samplePackage(this@IslandPositionActivity))
            putExtra(IslandOverlayService.EXTRA_PREVIEW, true)
            putExtra(IslandOverlayService.EXTRA_Y_DP, snapshot.yDp)
            putExtra(IslandOverlayService.EXTRA_X_DP, snapshot.xDp)
            putExtra(IslandOverlayService.EXTRA_WIDTH_PERCENT, snapshot.widthPercent)
            putExtra(IslandOverlayService.EXTRA_DOCK_DP, snapshot.dockDp)
            putExtra(IslandOverlayService.EXTRA_DOCK_X_DP, snapshot.dockXDp)
            putExtra(IslandOverlayService.EXTRA_DOCK_Y_DP, snapshot.dockYDp)
        }
        runCatching { startService(intent) }
        previewVisible = true
    }

    private fun hideCapsulePreview() {
        if (!previewVisible) return
        previewVisible = false
        IslandBridge.hidePreview(this)
        startService(Intent(this, IslandOverlayService::class.java).apply {
            action = IslandOverlayService.ACTION_HIDE_PREVIEW
        })
    }

    override fun onPause() {
        super.onPause()
        hideCapsulePreview()
        IslandPrefs.save(this, snapshot)
        IslandBridge.updateConfig(this, snapshot)
    }
}
