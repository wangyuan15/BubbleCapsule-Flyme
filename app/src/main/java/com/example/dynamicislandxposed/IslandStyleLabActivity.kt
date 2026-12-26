package com.example.dynamicislandxposed

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

/**
 * dev-1070 §19.233：多系统灵动岛样式实验台。
 *
 * 只在本页面用模拟数据绘制 HyperOS / iOS / Material Expressive / ColorOS /
 * Liquid Glass 样张，不注册通知或媒体监听、不写设置、不接真实胶囊窗口。
 */
class IslandStyleLabActivity : Activity() {

    private lateinit var labView: IslandStyleLabView
    private lateinit var liquidPanel: LinearLayout
    private lateinit var sevenTapBtn: TextView
    private lateinit var modeBtn: TextView
    private lateinit var bgBtn: TextView
    private lateinit var hintText: TextView
    private val styleButtons = ArrayList<TextView>()

    private val styleNames = arrayOf("当前基准", "HyperOS", "iOS", "Material", "ColorOS", "Liquid")
    private var styleIndex = 0
    private var modeIndex = 0
    private var backdropIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        }

        val root = FrameLayout(this)
        labView = IslandStyleLabView(this)
        root.addView(labView, FrameLayout.LayoutParams(-1, -1))

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(38), dp(18), 0)
        }
        header.addView(TextView(this).apply {
            text = "多系统灵动岛样式实验台"
            textSize = 15.5f
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 1f, 0xCC000000.toInt())
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        })
        header.addView(TextView(this).apply {
            text = "静态样张 · 模拟数据 · 不接真实通知/音乐/宿主胶囊"
            textSize = 10.5f
            setTextColor(0xCCFFFFFF.toInt())
            setShadowLayer(4f, 0f, 1f, 0x99000000.toInt())
        })
        root.addView(header, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(14), 0, dp(14), 0)
        }
        styleNames.forEachIndexed { idx, name ->
            val chip = TextView(this).apply {
                text = name
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(dp(13), dp(7), dp(13), dp(7))
                setTextColor(Color.WHITE)
                setOnClickListener { selectStyle(idx) }
            }
            chipRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(7) })
            styleButtons.add(chip)
        }
        chipScroll.addView(chipRow, FrameLayout.LayoutParams(-2, -2))
        root.addView(
            chipScroll,
            FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(98) }
        )
        chipScroll.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            labView.reservedTop = v.bottom + dp(8f)
            labView.invalidate()
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xF2101318.toInt())
                cornerRadii = floatArrayOf(
                    dp(22).toFloat(), dp(22).toFloat(),
                    dp(22).toFloat(), dp(22).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bgBtn = actionButton("背景：棋盘") {
            backdropIndex = (backdropIndex + 1) % 2
            labView.backdropIndex = backdropIndex
            labView.rebuildBackdrop()
            bgBtn.text = if (backdropIndex == 0) "背景：棋盘" else "背景：壁纸"
        }
        modeBtn = actionButton("显示：双态") {
            modeIndex = (modeIndex + 1) % 3
            labView.showMode = modeIndex
            modeBtn.text = when (modeIndex) {
                1 -> "显示：收起态"
                2 -> "显示：展开态"
                else -> "显示：双态"
            }
        }
        sevenTapBtn = actionButton("色散：七通道") {
            labView.liquidSevenTap = !labView.liquidSevenTap
            sevenTapBtn.text = if (labView.liquidSevenTap) "色散：七通道" else "色散：三通道"
            labView.invalidate()
        }
        actionRow.addView(bgBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        actionRow.addView(modeBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        actionRow.addView(sevenTapBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        panel.addView(actionRow, LinearLayout.LayoutParams(-1, -2))

        liquidPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        addSlider(liquidPanel, "弯折高度 dp", 8, 32, 24) { v ->
            labView.liquidRefractHeightDp = v.toFloat()
            labView.invalidate()
        }
        addSlider(liquidPanel, "位移强度 dp", 8, 36, 24) { v ->
            labView.liquidRefractAmountDp = v.toFloat()
            labView.invalidate()
        }
        addSlider(liquidPanel, "色散", 0, 100, 55) { v ->
            labView.liquidDispersion = v / 100f
            labView.invalidate()
        }
        addSlider(liquidPanel, "双高光", 0, 100, 70) { v ->
            labView.liquidHighlight = v / 100f
            labView.invalidate()
        }
        panel.addView(liquidPanel, LinearLayout.LayoutParams(-1, -2))

        hintText = TextView(this).apply {
            textSize = 10.5f
            setTextColor(0xA6FFFFFF.toInt())
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(8), 0, 0)
        }
        panel.addView(hintText, LinearLayout.LayoutParams(-1, -2))

        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        panel.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val h = labView.height
            if (h > 0) {
                labView.reservedBottom = (h - v.top + dp(8f)).coerceAtLeast(0f)
                labView.invalidate()
            }
        }

        setContentView(root)
        selectStyle(0)

        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, "Android 13 以下仅显示静态样式，Liquid 样张会退回纯色底板", Toast.LENGTH_LONG).show()
        }
    }

    private fun selectStyle(idx: Int) {
        styleIndex = idx
        labView.styleIndex = idx
        for (i in styleButtons.indices) {
            val selected = i == idx
            styleButtons[i].background = GradientDrawable().apply {
                cornerRadius = dp(17).toFloat()
                setColor(if (selected) 0xFF3A6FF7.toInt() else 0x9913161D.toInt())
                setStroke(dp(1), if (selected) 0xFF9BBCFF.toInt() else 0x33FFFFFF.toInt())
            }
            styleButtons[i].setTextColor(if (selected) Color.WHITE else 0xD9FFFFFF.toInt())
        }
        val liquid = idx == 5
        sevenTapBtn.visibility = if (liquid) View.VISIBLE else View.GONE
        liquidPanel.visibility = if (liquid) View.VISIBLE else View.GONE
        hintText.text = when (idx) {
            0 -> "当前基准：58dp 行高 / 29dp 圆角 / 6dp 行缝视觉近似；真实材质仍以现有胶囊为准，这里只做静态对照。"
            1 -> "HyperOS 超级岛：左右槽位、进度环/百分比；展开态为双行实时活动（音乐 + 下载）。"
            2 -> "iOS 灵动岛：纯黑连续胶囊、封面与音柱；展开态为大圆角播放器卡片。"
            3 -> "Material Expressive：动态取色、粗进度条、大圆角与胶囊按钮。"
            4 -> "ColorOS 流体云：暗色极简、细高光轮廓、状态圆点与计时。"
            else -> "Liquid Glass：独立 AGSL 预览，仅本页生效；可切换三通道/七通道色散、拖滑杆对比边缘弯折与双高光。"
        }
        labView.invalidate()
    }

    private fun actionButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 11f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(dp(6), dp(8), dp(6), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xFF1D2530.toInt())
            setStroke(dp(1), 0x33FFFFFF.toInt())
        }
        setOnClickListener { onClick() }
    }

    private fun addSlider(
        container: LinearLayout,
        label: String,
        minV: Int,
        maxV: Int,
        startV: Int,
        onChange: (Int) -> Unit
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        val title = TextView(this).apply {
            text = "$label  $startV"
            textSize = 11f
            setTextColor(0xFFE8EAF0.toInt())
        }
        box.addView(title)
        val bar = SeekBar(this).apply {
            max = maxV - minV
            progress = startV - minV
            progressTintList = ColorStateList.valueOf(0xFF4D8DFF.toInt())
            thumbTintList = ColorStateList.valueOf(0xFF9BBCFF.toInt())
            progressBackgroundTintList = ColorStateList.valueOf(0xFF2A303B.toInt())
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val v = progress + minV
                    title.text = "$label  $v"
                    onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(bar, LinearLayout.LayoutParams(-1, dp(32)))
        container.addView(box, LinearLayout.LayoutParams(-1, -2))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}