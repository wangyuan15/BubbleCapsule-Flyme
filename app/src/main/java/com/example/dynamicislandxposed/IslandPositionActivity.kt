package com.example.dynamicislandxposed

import kotlin.math.roundToInt

import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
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
    /**
     * 注入侧把花锁在状态栏带子里，竖向只能 ±15dp；
     * 不接管状态栏时花是 App 自己那扇悬浮窗，能压到状态栏下面去，下沿放宽到 +60dp。
     * 位置页跟着同一条口径收放，免得滑杆拖了花不动。
     */
    private val dockYMinDp = -FlowerSlot.OFFSET_Y_DP
    private val dockYMaxDp: Int
        get() = if (IslandPrefs.systemUiHost(this)) FlowerSlot.OFFSET_Y_DP
        else FlowerSlot.OFFSET_Y_DOWN_DP

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var previewPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        snapshot = IslandPrefs.load(this)
        section = intent?.getStringExtra(EXTRA_SECTION) ?: SECTION_FLOWER

        // 预览胶囊是真实悬浮窗，浮在这页上；纯白底上任何一档玻璃都只是一块灰，
        // 所以页面顶部铺一条「壁纸样张」渐变带，四档才看得出浓淡和高光（dev-723）。
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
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
            // 底板挂在这里而不是 root：胶囊是屏幕坐标悬浮窗，滚动时背景不跟着走，对齐更稳
            background = PreviewBackdropDrawable()
        })
    }

    // ------------------------------------------------------------ 胶囊盒（花）

    private fun buildFlowerGroup(parent: LinearLayout) {
        addSlider(
            parent, "胶囊盒直径", dockMaxDp - dockMinDp,
            (snapshot.dockDp - dockMinDp).coerceIn(0, dockMaxDp - dockMinDp),
            tickDp = 1f
        ) { v ->
            snapshot = snapshot.copy(dockDp = (v + dockMinDp).coerceIn(dockMinDp, dockMaxDp))
            "直径 ${snapshot.dockDp}dp"
        }
        // 滑杆的刻度单位是 0.5dp：格数 = dp × 2。用户要求胶囊盘位置最小 0.5dp 一档，
        // 整 dp 的旧滑杆一格 1dp，想要 1.5dp 只能四舍五入到 1 或 2。
        addSlider(
            parent, "胶囊盒水平偏移", xMaxDp * 4,
            ((snapshot.dockXDp + xMaxDp) * 2).roundToInt().coerceIn(0, xMaxDp * 4),
            tickDp = 0.5f
        ) { v ->
            snapshot = snapshot.copy(dockXDp = v / 2f - xMaxDp)
            "水平偏移 ${FlowerSlot.labelDp(snapshot.dockXDp)}"
        }
        addSlider(
            parent, "胶囊盒垂直偏移", (dockYMaxDp - dockYMinDp) * 2,
            ((snapshot.dockYDp - dockYMinDp) * 2).roundToInt()
                .coerceIn(0, (dockYMaxDp - dockYMinDp) * 2),
            tickDp = 0.5f
        ) { v ->
            snapshot = snapshot.copy(
                dockYDp = (v / 2f + dockYMinDp).coerceIn(dockYMinDp.toFloat(), dockYMaxDp.toFloat())
            )
            "垂直偏移 ${FlowerSlot.labelDp(snapshot.dockYDp)}"
        }
        addSlider(
            parent, "胶囊盒不透明度", 50,
            (snapshot.flowerAlphaPercent - 50).coerceIn(0, 50),
            tickDp = 1f, fineUnit = "%"
        ) { v ->
            snapshot = snapshot.copy(flowerAlphaPercent = (v + 50).coerceIn(50, 100))
            "不透明度 ${snapshot.flowerAlphaPercent}%"
        }
    }

    // ------------------------------------------------------------ 胶囊

    private fun buildCapsuleGroup(parent: LinearLayout) {
        addSlider(
            parent, "胶囊垂直位置", yMaxDp - yMinDp,
            (snapshot.yDp - yMinDp).coerceIn(0, yMaxDp - yMinDp),
            tickDp = 1f
        ) { v ->
            snapshot = snapshot.copy(yDp = (v + yMinDp).coerceIn(yMinDp, yMaxDp))
            "垂直位置 ${snapshot.yDp}dp"
        }
        addSlider(
            parent, "胶囊水平偏移", xMaxDp * 2,
            (snapshot.xDp + xMaxDp).coerceIn(0, xMaxDp * 2),
            tickDp = 1f
        ) { v ->
            snapshot = snapshot.copy(xDp = v - xMaxDp)
            "水平偏移 ${snapshot.xDp}dp"
        }
        addSlider(
            parent, "胶囊宽度", 100 - widthMinPercent,
            (snapshot.widthPercent - widthMinPercent).coerceIn(0, 100 - widthMinPercent),
            tickDp = 0f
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
        tickDp: Float = 1f,
        fineUnit: String = "dp",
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
        // 滑杆拖不准的时候（0.5dp 一档，一屏 480 格）用这四个键一档一档点：点一下走一档，
        // 按住 420ms 后连发。宽度百分比没有 0.5 的概念，传 tickDp=0 就不挂这一行。
        if (tickDp > 0f) addFineRow(parent, row, tickDp, fineUnit)
    }

    /** 一条微调行：−2档 −1档 +1档 +2档（0.5dp 的项就是 −1dp −0.5dp +0.5dp +1dp） */
    private fun addFineRow(parent: LinearLayout, row: Ui.SliderRow, tickDp: Float, unit: String = "dp") {
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(
                Ui.dp(this@IslandPositionActivity, 14), Ui.dp(this@IslandPositionActivity, 6),
                Ui.dp(this@IslandPositionActivity, 14), 0
            )
        }
        intArrayOf(-2, -1, 1, 2).forEachIndexed { i, n ->
            val tv = TextView(this).apply {
                text = (if (n > 0) "+" else "−") + FlowerSlot.labelDp(tickDp * kotlin.math.abs(n))
                    .removeSuffix("dp") + unit
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(0xFF17181C.toInt())
                paint.isFakeBoldText = true
                background = GradientDrawable().apply {
                    setColor(0xFFEDF1F7.toInt())
                    cornerRadius = Ui.dp(this@IslandPositionActivity, 12).toFloat()
                }
                setPadding(0, Ui.dp(this@IslandPositionActivity, 8), 0, Ui.dp(this@IslandPositionActivity, 8))
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (i != 3) lp.marginEnd = Ui.dp(this@IslandPositionActivity, 8)
            line.addView(tv, lp)
            bindFineRepeat(tv, n, row)
        }
        parent.addView(line)
    }

    /** 微调键：点一下走一档，按住 420ms 后每 90ms 走一档；松手才落盘（和拖动松手同一口径） */
    private fun bindFineRepeat(view: View, ticks: Int, row: Ui.SliderRow) {
        val stepOnce = {
            val v = (row.bar.progress + ticks).coerceIn(0, row.bar.max)
            if (v != row.bar.progress) {
                row.bar.progress = v
                // refreshValue 会走一遍 format()，把新档位写进 snapshot 并刷新右侧徽标
                row.refreshValue()
                schedulePreview()
            }
        }
        var repeat: Runnable? = null
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stepOnce()
                    val r = object : Runnable {
                        override fun run() {
                            stepOnce()
                            v.postDelayed(this, 90L)
                        }
                    }
                    repeat = r
                    v.postDelayed(r, 420L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    repeat?.let { v.removeCallbacks(it) }
                    repeat = null
                    previewPending = false
                    handler.removeCallbacksAndMessages(null)
                    doPreview()
                    IslandPrefs.save(this, snapshot)
                    IslandBridge.updateConfig(this, snapshot)
                    true
                }
                else -> false
            }
        }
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
        // 不再另开预览窗：真机那朵花 / 那扇大胶囊自己跟着 ACTION_CONFIG 重排（DockBus.reflowForReserve、
        // MediaIslandView.reflowForConfig），拖动时看到的就是它真正落到的位置。
        if (section == SECTION_FLOWER) {
            DockBus.refreshAdjust()
        } else {
            BigCapsulePanelHost.peek()?.let { v ->
                if (v.hasWindow()) v.refreshLayoutFromConfig()
            }
        }
    }

    /** 进页面：把真实的花 / 真实的大胶囊摆出来（不是预览替身） */
    private fun beginAdjust() {
        if (section == SECTION_FLOWER) {
            DockBus.beginAdjust(this)
        } else {
            val snap = IslandPrefs.load(this)
            runCatching { BigCapsulePanelHost.obtain(this).showAdjustSample(snap) }
                .onFailure { android.util.Log.d("DynamicIsland", "调整页弹真胶囊失败：${it.message}") }
        }
    }

    private fun endAdjust() {
        if (section == SECTION_FLOWER) DockBus.endAdjust(this) else
            runCatching { BigCapsulePanelHost.peek()?.endAdjustSample() }
    }

    override fun onStart() {
        super.onStart()
        // 不预览改成「就地调真机」：进页面就把真实的胶囊盒 / 真实的大胶囊摆出来，
        // 后面每拖一格，真机那一个自己跟着配置广播挪到位。
        beginAdjust()
    }

    override fun onStop() {
        endAdjust()
        super.onStop()
    }

    override fun onPause() {
        super.onPause()
        IslandPrefs.save(this, snapshot)
        IslandBridge.updateConfig(this, snapshot)
    }

    override fun onDestroy() {
        // 退出调整：临时摆出来的真实花 / 真实胶囊收回去，本来就该有的（有消息 / 在播）保持原样
        endAdjust()
        IslandPrefs.save(this, snapshot)
        IslandBridge.updateConfig(this, snapshot)
        super.onDestroy()
    }
}
