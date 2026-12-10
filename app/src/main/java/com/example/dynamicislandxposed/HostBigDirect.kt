package com.example.dynamicislandxposed

import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger

/**
 * App → 宿主 的反向直达通道（2026-12-11）。
 *
 * 原来这条方向只有广播：`IslandBridge.hostBigSnapshot` → `sendBroadcast`。
 * 它同时是带宽最大（每行带图标/封面 Bitmap）、最频繁（24ms 合批）的一条，
 * 而后台广播还要排队、可能丢。
 *
 * 现有 binder 直连都是宿主 → App（`CapsuleClockProvider` 在 App 进程）。
 * 这里反过来：宿主把自己的 Handler 包成 [Messenger]，通过 `contentResolver.call`
 * 交给 App 侧保存，之后 App 直接 `send`，不再经过 AMS 分发。
 *
 * 规则（用户 12-11 定）：
 * - 直连优先；
 * - 直连不通时**只广播一帧兜底**，后续仍等宿主重注册 —— 广播只用来把 sink 建起来，
 *   不能变成第二条常驻通道。
 */
internal object HostBigDirect {

    /** 宿主收到的消息类型：一帧大胶囊快照 */
    const val MSG_SNAPSHOT = 1

    /** 宿主收到的消息类型：一条收起命令（CLOSE） */
    const val MSG_COMMAND = 2

    const val KEY_COMMAND_TARGET = "target"
    const val KEY_COMMAND_REASON = "reason"
    const val KEY_COMMAND_ID = "id"

    /** 注册 sink 时 extras 里的键 */
    const val EXTRA_SINK = "sink"

    private var sink: Messenger? = null
    @Volatile private var alive = false
    private var death: IBinder.DeathRecipient? = null

    /** 宿主每次建窗都会重注册一次：进程重启 / App 被回收后由它把通道接回来 */
    fun install(messenger: Messenger?): Boolean {
        if (messenger == null) return false
        uninstall()
        return runCatching {
            val rec = IBinder.DeathRecipient {
                alive = false
                sink = null
            }
            messenger.binder.linkToDeath(rec, 0)
            death = rec
            sink = messenger
            alive = true
            true
        }.getOrElse {
            sink = null
            alive = false
            false
        }
    }

    fun uninstall() {
        val rec = death
        val old = sink
        death = null
        sink = null
        alive = false
        if (rec != null && old != null) {
            runCatching { old.binder.unlinkToDeath(rec, 0) }
        }
    }

    fun available(): Boolean = alive && sink != null

    /** 同一条反向通道发收起命令：CLOSE 不用再等广播排队 */
    fun pushCommand(target: Int, reason: String, commandId: String): Boolean {
        val m = sink ?: return false
        if (!alive) return false
        return runCatching {
            m.send(Message.obtain(null, MSG_COMMAND).apply {
                data = Bundle().apply {
                    putInt(KEY_COMMAND_TARGET, target)
                    putString(KEY_COMMAND_REASON, reason)
                    putString(KEY_COMMAND_ID, commandId)
                }
            })
            true
        }.getOrElse {
            alive = false
            sink = null
            false
        }
    }

    /**
     * 推一帧给宿主。返回 false 表示通道不可用或已死 ——
     * 调用方按口径只广播一帧兜底，不要每帧都退回广播。
     */
    fun push(data: Bundle): Boolean {
        val m = sink ?: return false
        if (!alive) return false
        return runCatching {
            m.send(Message.obtain(null, MSG_SNAPSHOT).apply { this.data = data })
            true
        }.getOrElse {
            // 宿主进程没了：Binder 已死，等它下次建窗重注册
            alive = false
            sink = null
            false
        }
    }
}
