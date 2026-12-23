package com.example.dynamicislandxposed

import android.app.Activity
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 通知回复输入框。
 *
 * 透明底 + 底部卡片，只做一件事：输入文本，交回 [IslandReply.send]。
 * 用 Activity 而不是 Dialog，是因为输入法在胶囊/悬浮窗这类窗口里经常弹不出来；
 * 独立 Activity 走正常的输入法焦点链路，微信、短信都能收到结果。
 */
class ReplyActivity : Activity() {

    companion object {
        const val EXTRA_KEY = "notif_key"
        const val EXTRA_TITLE = "reply_title"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra(EXTRA_KEY).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        if (key.isBlank() || !IslandReply.canReply(key)) {
            Toast.makeText(this, "这条通知不支持直接回复", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(16), 0, dp(16), dp(28))
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { finish() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(0xFF1B2029.toInt())
            }
            setPadding(dp(18), dp(14), dp(18), dp(8))
            // 吃掉卡片上的点击，避免穿透到遮罩把输入框关掉
            setOnClickListener { }
        }
        card.addView(TextView(this).apply {
            text = title.ifBlank { "回复" }
            setTextColor(0xFF9AA3B2.toInt())
            textSize = 13f
        })
        val input = EditText(this).apply {
            hint = "输入回复…"
            setHintTextColor(0xFF6E7686.toInt())
            setTextColor(0xFFF2F5FA.toInt())
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 4
            setSingleLine(false)
            setPadding(dp(4), dp(10), dp(4), dp(10))
        }
        card.addView(
            input,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        var sending = false
        fun send() {
            if (sending) return
            val t = input.text?.toString()?.trim().orEmpty()
            if (t.isEmpty()) return
            sending = true
            val ok = IslandReply.send(this, key, t)
            Toast.makeText(this, if (ok) "已发送" else "发送失败，通知可能已消失", Toast.LENGTH_SHORT).show()
            if (ok) finish() else sending = false
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send(); true
            } else false
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        bar.addView(TextView(this).apply {
            text = "取消"
            setTextColor(0xFF9AA3B2.toInt())
            textSize = 15f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { finish() }
        })
        bar.addView(TextView(this).apply {
            text = "发送"
            setTextColor(0xFF5AC8FA.toInt())
            textSize = 15f
            setPadding(dp(14), dp(10), dp(4), dp(10))
            setOnClickListener { send() }
        })
        card.addView(bar)
        root.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        setContentView(root)
        input.requestFocus()
    }
}
