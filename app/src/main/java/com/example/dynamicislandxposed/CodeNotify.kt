package com.example.dynamicislandxposed

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * 验证码 / 取件码：识别与自动复制。
 *
 * 口径借 flymebobo（BubbleWindow 的码药丸）：验证码自动复制、取件码不复制；
 * 取件码优先取「柜号-层-门」这种带横杠的形态，退到纯数字。
 * 锁屏打码那套（录屏/投屏三路探测 + 解锁后重绘）工作量大，暂不做。
 */
internal object CodeNotify {

    const val VERIFY = 0
    const val PICKUP = 1

    private val VERIFY_WORDS = listOf(
        "验证码", "校验码", "动态码", "动态密码", "确认码", "激活码", "登录码", "验证代码"
    )
    private val PICKUP_WORDS = listOf(
        "取件码", "取货码", "提货码", "取餐码", "取票码", "取药码"
    )
    private val DIGITS = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")
    // 柜号形如 8-2-3021；两侧加边界，避免把 2026-12-11 这种日期截成 026-12-11
    private val CABINET = Regex(
        "(?<![\\d\\-])([A-Za-z]?\\d{1,3}[-－—]\\d{1,4}[-－—]\\d{1,4})(?![\\d\\-])"
    )

    data class Hit(val kind: Int, val code: String) {
        val isPickup: Boolean get() = kind == PICKUP
        fun label(): String = if (isPickup) "取件码" else "验证码"
    }

    fun detect(title: String, text: String): Hit? {
        val body = "$title $text"
        if (PICKUP_WORDS.any { body.contains(it) }) {
            val cab = CABINET.find(body)?.value
            val num = DIGITS.find(body)?.groupValues?.get(1)
            return (cab ?: num)?.let { Hit(PICKUP, it) }
        }
        if (VERIFY_WORDS.none { body.contains(it) }) return null
        val m = DIGITS.find(body) ?: return null
        return Hit(VERIFY, m.groupValues[1])
    }

    /** 写剪贴板。Android 只限制后台「读」，写是允许的；失败静默（没有剪贴板也要能弹胶囊） */
    fun copy(context: Context, code: String) {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("验证码", code))
            }
        }
    }

    /** 送进大胶囊的正文：码本身放到最前面，一眼能看清 */
    fun display(hit: Hit, copied: Boolean): String {
        val tail = if (copied) "（已复制）" else ""
        return "${hit.label()} ${hit.code}$tail"
    }
}
