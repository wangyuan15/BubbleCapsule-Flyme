package com.example.dynamicislandxposed

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

/**
 * App ↔ SystemUI 的统一生命周期命令总线。
 *
 * 以前大胶囊/小面板各自发裸广播：
 * - App → 宿主：HIDE_CAPSULE、PANEL_HIDE
 * - 宿主 → App：HOST_BIG_CLOSED
 * 三个入口各写一套 close，谁先谁后、谁回声谁都不知道。这里把它们收成：
 *   CLOSE(target=BIG/SMALL/ALL) + ACK(同一个 commandId)
 * 两端都只认命令，收起动作由各自唯一的 close 入口执行。
 *
 * 旧 action 仍保留接收（升级期兜底），但本版所有发送方都走 command。
 */
internal object CapsuleCommandBus {

    const val ACTION = "com.example.dynamicislandxposed.CAPSULE_COMMAND"

    const val EXTRA_ID = "extra_cmd_id"
    const val EXTRA_ORIGIN = "extra_cmd_origin"
    const val EXTRA_TARGET = "extra_cmd_target"
    const val EXTRA_COMMAND = "extra_cmd_command"
    const val EXTRA_REASON = "extra_cmd_reason"

    const val CMD_CLOSE = 1
    const val CMD_ACK = 2

    const val TARGET_BIG = 1
    const val TARGET_SMALL = 2
    const val TARGET_ALL = 3

    const val ORIGIN_APP = "APP"
    const val ORIGIN_HOST = "HOST"

    private val seq = AtomicLong(0L)
    /** 只记最近 64 条：广播偶发重复投递时幂等，不把内存越攒越大。 */
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun accept(commandId: String, command: Int): Boolean {
        if (commandId.isBlank()) return true
        val key = "$commandId:$command"
        if (!seen.add(key)) return false
        if (seen.size > 64) {
            val first = seen.firstOrNull() ?: return true
            seen.remove(first)
        }
        return true
    }

    fun send(
        context: Context,
        toSystemUi: Boolean,
        origin: String,
        target: Int,
        command: Int,
        reason: String,
        commandId: String = ""
    ): String {
        val id = commandId.ifBlank {
            "$origin-${SystemClock.uptimeMillis()}-${seq.incrementAndGet()}"
        }
        val intent = Intent(ACTION).apply {
            putExtra(EXTRA_ID, id)
            putExtra(EXTRA_ORIGIN, origin)
            putExtra(EXTRA_TARGET, target)
            putExtra(EXTRA_COMMAND, command)
            putExtra(EXTRA_REASON, reason)
            addFlags(0x01000000) // FLAG_RECEIVER_INCLUDE_BACKGROUND
            setPackage(if (toSystemUi) "com.android.systemui" else IslandBridge.MODULE_PACKAGE)
        }
        // dev-854：App→宿主的 CLOSE 保留原来的专用命令直连（同帧到）；其余方向/命令不再广播，
        // 统一走 IslandBridge 的直连入口（宿主→App 走 Provider；直连不通才退广播兜底）。
        val direct = if (toSystemUi && command == CMD_CLOSE && HostBigDirect.pushCommand(target, reason, id)) {
            true
        } else if (toSystemUi) {
            IslandBridge.sendToHost(context, intent)
        } else {
            IslandBridge.sendToApp(context, intent)
        }
        // 发送侧也记一笔：以前只记接收端，日志里只有 ACK、看不出 CLOSE 是谁发的，
        // 366 的回声抑制是否生效也就无法从 UI 时间线直接验收。
        IslandTapDiag.recordEvent(
            context, "CMD", "跨进程命令", "CapsuleCommand",
            "发送 from=$origin ${commandName(command)} target=${targetName(target)} id=$id reason=$reason " +
                "via=${if (direct) "直连" else "广播"}"
        )
        return id
    }

    fun targetName(target: Int): String = when (target) {
        TARGET_BIG -> "BIG"
        TARGET_SMALL -> "SMALL"
        TARGET_ALL -> "ALL"
        else -> "UNKNOWN($target)"
    }

    fun commandName(command: Int): String = when (command) {
        CMD_CLOSE -> "CLOSE"
        CMD_ACK -> "ACK"
        else -> "UNKNOWN($command)"
    }
}
