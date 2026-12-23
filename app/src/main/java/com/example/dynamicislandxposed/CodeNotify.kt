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
    // dev-1030 §19.187：优先抓验证码关键词前后的数字，避免把正文开头的年份/活动年份
    // （如「2027年贺岁币…验证码为844327」里的 2027）当成验证码。
    private val VERIFY_WORD_PATTERN = VERIFY_WORDS
        .sortedByDescending { it.length }
        .joinToString("|") { Regex.escape(it) }
    private val CODE_AFTER_WORD = Regex(
        "(?:$VERIFY_WORD_PATTERN)[\\s:：=，,]*(?:为|是)?[\\s:：=，,]*[（(【\\[]?\\s*(\\d{4,8})(?!\\d)"
    )
    private val CODE_BEFORE_WORD = Regex(
        "(?<!\\d)(\\d{4,8})(?!\\d)\\s*(?:是|为)?\\s*(?:您的)?\\s*[（(【\\[]?\\s*" +
            "(?:短信|动态|登录|校验|确认|激活)?\\s*(?:$VERIFY_WORD_PATTERN)"
    )
    // 兜底仍保留旧的 4~8 位数字口径，但跳过明显是年份/编号的数字。
    private val NON_CODE_PREFIX = Regex(
        "(?:编号|序号|订单号|单号|尾号|卡号|账号|日期|时间|金额|余额|积分|手机号|电话)[：:\\s]*$"
    )
    private val DATE_SUFFIX = Regex("^\\s*[年月日]")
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
        // dev-1030 §19.187：1) 验证码关键词后紧跟的数字；2) 关键词前紧邻的数字；
        // 3) 都没有才退回旧的全文首个 4~8 位数字（并跳过年份/编号）。
        val code = CODE_AFTER_WORD.find(body)?.groupValues?.get(1)
            ?: CODE_BEFORE_WORD.find(body)?.groupValues?.get(1)
            ?: DIGITS.findAll(body).firstOrNull { m ->
                val before = body.substring(0, m.range.first).takeLast(8)
                val after = body.substring(m.range.last + 1).take(4)
                !NON_CODE_PREFIX.containsMatchIn(before) && !DATE_SUFFIX.containsMatchIn(after)
            }?.groupValues?.get(1)
            ?: return null
        return Hit(VERIFY, code)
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
