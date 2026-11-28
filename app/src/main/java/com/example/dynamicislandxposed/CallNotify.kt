package com.example.dynamicislandxposed

import android.app.Notification
import android.content.Context
import android.util.Log

/**
 * 通话通知的识别与动作（照 flymebobo 的口径）：
 *  - 「有接听动作」= 还在响铃；接听后系统重发的「通话中」没有接听动作，只有挂断。
 *  - 动作用通知自带的 Action PendingIntent 发出去，所以不需要任何通话权限，
 *    系统电话、微信/QQ 语音视频都能用。
 *  - 未接来电不算通话，留给消息收纳。
 */
internal object CallNotify {

    private const val TAG = "IslandCall"

    private val DIALER_PKGS = setOf(
        "com.android.dialer", "com.android.incallui", "com.google.android.dialer",
        "com.android.telecom", "com.meizu.phone", "com.meizu.telecom",
        "com.flyme.phone", "com.flyme.dialer", "com.android.phone"
    )

    private val CALL_WORD = Regex(
        "来电|通话中|正在通话|语音通话|视频通话|邀请你(视频|语音)?通话|响铃中|正在呼叫|等待对方接听|对方忙|通话邀请"
    )
    private val MISSED_WORD = Regex("未接|未接来电|missed call", RegexOption.IGNORE_CASE)
    private val ENDED_WORD = Regex("已结束|已挂断|通话结束|通话已结束", RegexOption.IGNORE_CASE)
    private val ANSWER_WORD = Regex("接听|接起|answer|accept", RegexOption.IGNORE_CASE)
    private val END_WORD = Regex("挂断|拒接|结束|拒绝|hang|decline|end|reject", RegexOption.IGNORE_CASE)
    /** 「免提 / 扬声器」：Flyme 通话中通知里常自带这颗钮，点它比我们自己改音频路由可靠 */
    private val SPEAKER_WORD = Regex("免提|扬声器|外放|听筒|speaker", RegexOption.IGNORE_CASE)

    fun isCallPkg(pkg: String): Boolean = pkg in DIALER_PKGS

    /** 这条通知算不算「来电/通话」：未接来电返回 false，交给消息收纳 */
    fun matches(n: Notification, pkg: String): Boolean {
        val ex = n.extras ?: return false
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val body = "$title $text $big"
        if (MISSED_WORD.containsMatchIn(body)) return false
        if (ENDED_WORD.containsMatchIn(body)) return false

        val answer = answerAction(n)
        if (answer != null) return true
        if (n.category == Notification.CATEGORY_CALL) return true
        val end = endAction(n)
        if (pkg in DIALER_PKGS && (CALL_WORD.containsMatchIn(body) || end != null)) return true
        // 微信/QQ 语音视频：包名不在电话栈里，必须有「通话」字样 + 至少一个通话按钮
        return CALL_WORD.containsMatchIn(body) && end != null
    }

    fun title(n: Notification): String =
        n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()

    fun text(n: Notification): String {
        val ex = n.extras ?: return ""
        return (ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_TEXT)?.toString()).orEmpty().trim()
    }

    fun isEnded(n: Notification): Boolean {
        val body = "${title(n)} ${text(n)}"
        return ENDED_WORD.containsMatchIn(body)
    }

    fun answerAction(n: Notification): Notification.Action? = n.actions.orEmpty().firstOrNull {
        ANSWER_WORD.containsMatchIn(it?.title?.toString().orEmpty())
    }

    fun endAction(n: Notification): Notification.Action? = n.actions.orEmpty().firstOrNull {
        END_WORD.containsMatchIn(it?.title?.toString().orEmpty())
    }

    /** 通知自带的「免提/扬声器」动作；没有就返回 null，由调用方退回 AudioManager */
    fun speakerAction(n: Notification): Notification.Action? = n.actions.orEmpty().firstOrNull {
        val title = it?.title?.toString().orEmpty()
        SPEAKER_WORD.containsMatchIn(title) &&
            !ANSWER_WORD.containsMatchIn(title) && !END_WORD.containsMatchIn(title)
    }

    fun fire(context: Context, action: Notification.Action?, fallbackPkg: String) {
        val pi = action?.actionIntent
        if (pi == null) {
            Log.d(TAG, "没有可发的通话动作，fallback=$fallbackPkg")
            IslandLaunch.open(context, null, fallbackPkg, preferPackage = true)
            return
        }
        runCatching { pi.send(context, 0, null) }
            .onFailure { Log.d(TAG, "通话动作发送失败: ${it.message}") }
    }
}
