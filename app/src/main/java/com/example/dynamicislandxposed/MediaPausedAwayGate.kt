package com.example.dynamicislandxposed

/**
 * 音乐行被左右滑走后的“暂停并关岛”抑制门控。
 *
 * pause() 是异步操作：刚划走时播放状态可能仍是 playing，不能立刻把后续状态当成用户重新播放。
 * 因此必须先观察到一次暂停，之后再次出现播放态才允许重新弹出。
 *
 * 本类只保存门控状态并给出判定，不负责隐藏窗口、下发暂停或记录页面日志。
 */
class MediaPausedAwayGate {

    enum class Decision {
        /** 当前不应拦截：未划走、强制显示，或已完成“暂停→重新播放”确认。 */
        ALLOW,

        /** 已观察到暂停，本次是非播放刷新，调用方应忽略。 */
        IGNORE_PAUSED,

        /** pause 尚未落地，播放态可能是旧状态，调用方应忽略。 */
        IGNORE_PENDING_PAUSE
    }

    private var away = false
    private var sawPaused = false
    private var awayPkg = ""

    val isAway: Boolean
        get() = away

    /** 强制显示/重置整组状态时清空，包括包名。 */
    fun reset() {
        away = false
        sawPaused = false
        awayPkg = ""
    }

    /** 用户横滑音乐行：进入抑制态，等待异步 pause 落地。 */
    fun markAway(pkg: String) {
        away = true
        sawPaused = false
        awayPkg = pkg
    }

    /** 延迟补查或刷新中确认播放器已经暂停。 */
    fun markPauseObserved() {
        if (away) sawPaused = true
    }

    /** 延迟补查时判断当前包仍是被划走的同一会话。 */
    fun isAwayFor(pkg: String): Boolean =
        away && awayPkg == pkg

    /**
     * 评估一次显示请求。
     *
     * 包名切换时只清除抑制布尔态、保留旧包名字段，这是迁移前的既有行为；
     * 强制显示由调用方先/后调用 [reset]，本方法在 force=true 时不改变状态。
     */
    fun evaluate(pkg: String, force: Boolean, playing: Boolean): Decision {
        if (away && awayPkg.isNotEmpty() && awayPkg != pkg) {
            clearObservation()
        }
        if (!away || force) return Decision.ALLOW

        if (!playing) {
            sawPaused = true
            return Decision.IGNORE_PAUSED
        }
        if (!sawPaused) return Decision.IGNORE_PENDING_PAUSE

        clearObservation()
        return Decision.ALLOW
    }

    /** 重新播放已被承认：清除等待标记，但保留旧包名记录直到整体 reset。 */
    private fun clearObservation() {
        away = false
        sawPaused = false
    }
}
