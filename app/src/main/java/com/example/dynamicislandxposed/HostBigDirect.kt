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

    /** 宿主收到的消息类型：开花 / 收花指令（FlowerCarrier 的唯一决策口） */
    const val MSG_FLOWER = 3

    /** 宿主收到的消息类型：一帧玻璃快照（注入行折射用的底图） */
    const val MSG_GLASS_FRAME = 4

    /** dev-855：一帧折射条带（system_server captureLayers，走管道 fd）→ 宿主进程的玻璃折射 */
    const val MSG_STRIP = 7
    const val KEY_STRIP_FD = "s_fd"
    const val KEY_STRIP_W = "s_w"
    const val KEY_STRIP_H = "s_h"
    const val KEY_STRIP_SCALE = "s_scale"
    const val KEY_STRIP_OX = "s_ox"
    const val KEY_STRIP_OY = "s_oy"

    /** dev-841：App 截图量出来的明暗（字色兜底信号）→ 宿主画的大胶囊也要翻字色 */
    const val MSG_TONE = 5
    const val KEY_TONE_LIGHT = "tone_light"

    /**
     * dev-854：App → 宿主的所有「动作」也走这条直连 —— 打包成 原 action + 原 extras，
     * 宿主侧直接投给广播接收器同一个分发函数。广播只留「sink 还没建起来」时兜底。
     */
    const val MSG_ACTION = 6
    const val KEY_ACTION = "__direct_action"

    fun pushAction(action: String, extras: Bundle?): Boolean {
        if (!alive || sinks.isEmpty()) return false
        var ok = false
        for (m in sinks) {
            ok = runCatching {
                val d = Bundle(extras ?: Bundle())
                d.putString(KEY_ACTION, action)
                m.send(Message.obtain(null, MSG_ACTION).apply { data = d })
                true
            }.getOrDefault(false) || ok
        }
        return ok
    }

    const val KEY_GLASS_BYTES = "g_bytes"
    /** dev-1117 §19.270：玻璃帧改为只读 fd 走 Bundle，避免 600KB+ JPEG 写满 Binder 缓冲 */
    const val KEY_GLASS_FD = "g_fd"
    const val KEY_GLASS_W = "g_w"
    const val KEY_GLASS_H = "g_h"
    const val KEY_GLASS_SCALE = "g_scale"
    const val KEY_GLASS_OX = "g_ox"
    const val KEY_GLASS_OY = "g_oy"

    const val KEY_FLOWER_BADGE = "badge"
    const val KEY_FLOWER_DOCKED = "docked"
    const val KEY_FLOWER_LIVE = "live"
    const val KEY_FLOWER_EXTRA = "extra"

    /**
     * 开花 / 收花：原来这条只走广播（updateConfig + hostFlower 两条），
     * 后台广播排队，花就慢半拍；而且宿主还会自己再判一遍「badge=0 就藏」，
     * 两处各判一套才会出现「该有花没有、不该有花却有一朵」。
     * 现在 App 一句话决定，宿主只照做，同帧到。
     */
    fun pushFlower(
        badge: Int,
        docked: Boolean,
        live: Boolean,
        extra: Boolean,
        extras: Bundle
    ): Boolean {
        if (!alive || sinks.isEmpty()) return false
        var ok = false
        for (m in sinks) {
            ok = runCatching {
                val d = Bundle(extras)
                d.putInt(KEY_FLOWER_BADGE, badge)
                d.putBoolean(KEY_FLOWER_DOCKED, docked)
                d.putBoolean(KEY_FLOWER_LIVE, live)
                d.putBoolean(KEY_FLOWER_EXTRA, extra)
                m.send(Message.obtain(null, MSG_FLOWER).apply { data = d })
                true
            }.getOrDefault(false) || ok
        }
        return ok
    }

    /** 通道是否已经建起来（开花走直连还得先有这个 sink） */
    fun ready(): Boolean = available()

    const val KEY_COMMAND_TARGET = "target"
    const val KEY_COMMAND_REASON = "reason"
    const val KEY_COMMAND_ID = "id"

    /** 注册 sink 时 extras 里的键 */
    const val EXTRA_SINK = "sink"

    /**
     * 接收方不是一个。SystemUI、桌面、酷安、实验台……每个被注入的进程都会注册一次；
     * 以前只存一个 sink，后注册的把先注册的顶掉，于是被顶掉那个进程里的胶囊
     * 永远拿不到快照、怎么调参都不折。现在按 binder 身份全留着，发的时候逐个发。
     */
    private val sinks = java.util.concurrent.CopyOnWriteArrayList<Messenger>()
    private val deaths = java.util.concurrent.CopyOnWriteArrayList<IBinder.DeathRecipient>()
    /** 与 sinks/deaths 同下标：注册方身份（uid:pid），用于替换同一宿主进程的旧 Messenger */
    private val owners = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val lock = Any()
    @Volatile private var alive = false

    /**
     * 宿主每次建窗都会重注册一次：进程重启 / App 被回收后由它把通道接回来。
     * dev-949：同一宿主进程（同一 owner=uid:pid）重新注册时必须替换旧 Messenger；
     * 否则广播兜底每触发一次 invalidateSink -> ensureSink 就多留一条 sink，
     * App 侧直连变成发 3 份、宿主 ACK 回 3 条、条带转发 3 倍。
     */
    fun install(messenger: Messenger?, owner: String = ""): Boolean {
        if (messenger == null) return false
        return synchronized(lock) {
            runCatching {
                val b = messenger.binder
                val same = sinks.indexOfFirst { it.binder === b }
                if (same >= 0) {
                    if (owner.isNotEmpty() && same < owners.size) owners[same] = owner
                    alive = true
                    return@synchronized true
                }
                if (owner.isNotEmpty()) {
                    val oldIdx = owners.indexOf(owner)
                    if (oldIdx >= 0 && oldIdx < sinks.size) {
                        val old = sinks[oldIdx]
                        val oldRec = deaths.getOrNull(oldIdx)
                        if (oldIdx < owners.size) owners.removeAt(oldIdx)
                        if (oldIdx < deaths.size) deaths.removeAt(oldIdx)
                        sinks.removeAt(oldIdx)
                        if (oldRec != null) runCatching { old.binder.unlinkToDeath(oldRec, 0) }
                    }
                }
                val rec = IBinder.DeathRecipient {
                    synchronized(lock) {
                        runCatching {
                            val i = sinks.indexOfFirst { it.binder === b }
                            if (i >= 0) {
                                if (i < owners.size) owners.removeAt(i)
                                if (i < deaths.size) deaths.removeAt(i)
                                sinks.removeAt(i)
                            }
                        }
                        alive = sinks.isNotEmpty()
                    }
                }
                b.linkToDeath(rec, 0)
                sinks.add(messenger)
                deaths.add(rec)
                owners.add(owner)
                alive = true
                true
            }.getOrElse { false }
        }
    }

    fun uninstall() {
        synchronized(lock) {
            sinks.forEachIndexed { i, m ->
                val rec = deaths.getOrNull(i)
                if (rec != null) runCatching { m.binder.unlinkToDeath(rec, 0) }
            }
            sinks.clear()
            deaths.clear()
            owners.clear()
            alive = false
        }
    }

    fun available(): Boolean = alive && sinks.isNotEmpty()

    /** 当前挂了几个宿主进程的接收端，只给诊断看 */
    val sinkCount: Int get() = sinks.size

    /**
     * dev-958：诊断串——直连画布（App→宿主 的 Messenger）此刻握在哪些进程手里（uid:pid）。
     * 直连 push 只要有一个 sink 就返回成功、不再走广播兜底；SystemUI 的 sink 要是丢了，
     * 从这一行就能看出来（列表里没有 1000:… 的 SystemUI pid）。
     */
    fun diagText(): String {
        val list = owners.toList()
        if (list.isEmpty()) return "0（直连未建，发快照只能走广播兜底）"
        return "${list.size}[${list.joinToString(",")}]"
    }

    /** 同一条反向通道发收起命令：CLOSE 不用再等广播排队 */
    fun pushCommand(target: Int, reason: String, commandId: String): Boolean {
        if (!alive || sinks.isEmpty()) return false
        var ok = false
        for (m in sinks) {
            ok = runCatching {
                m.send(Message.obtain(null, MSG_COMMAND).apply {
                    data = Bundle().apply {
                        putInt(KEY_COMMAND_TARGET, target)
                        putString(KEY_COMMAND_REASON, reason)
                        putString(KEY_COMMAND_ID, commandId)
                    }
                })
                true
            }.getOrDefault(false) || ok
        }
        return ok
    }

    /**
     * 推一帧给宿主。返回 false 表示通道不可用或已死 ——
     * 调用方按口径只广播一帧兜底，不要每帧都退回广播。
     */
    fun push(data: Bundle): Boolean {
        if (!alive || sinks.isEmpty()) return false
        var ok = false
        for (m in sinks) {
            ok = runCatching {
                m.send(Message.obtain(null, MSG_SNAPSHOT).apply { this.data = data })
                true
            }.getOrDefault(false) || ok
        }
        return ok
    }

    /** dev-841：把截图量出来的明暗直连推给宿主（不走广播） */
    fun pushTone(light: Boolean): Boolean {
        if (!alive || sinks.isEmpty()) return false
        var ok = false
        for (m in sinks) {
            ok = runCatching {
                val d = Bundle().apply { putBoolean(KEY_TONE_LIGHT, light) }
                m.send(Message.obtain(null, MSG_TONE).apply { data = d })
                true
            }.getOrDefault(false) || ok
        }
        return ok
    }

    /**
     * 把一帧玻璃快照推给所有宿主进程。
     * 走的就是 ACK 那条直连 binder，不过 AMS、不排队、不丢。
     * 返回 false 才说明一个接收方都没有，调用方此时才需要广播兜底。
     */
    /**
     * dev-855：把折射条带推给所有宿主进程（管道 fd 走 Bundle，原始 RGBA 2.6MB 超不过 binder 大小限制）。
     * 一次只管一帧，上一帧还没写完就直接丢新帧，绝不排队堆内存。
     */
    private val stripBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var stripBusySince = 0L
    private val stripSentCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val stripFailCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val stripDoneCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var stripLastErr = ""

    /** 转发通道空闲且至少有一个宿主 sink：调用方据此决定要不要拷这帧 */
    fun canPushStrip(): Boolean = alive && sinks.isNotEmpty() && !stripBusy.get()

    /** dev-913：条带转发诊断（App 侧） */
    fun stripDiag(): String {
        val age = if (stripBusy.get() && stripBusySince > 0L)
            (android.os.SystemClock.elapsedRealtime() - stripBusySince) else 0L
        return "sink=${sinks.size} alive=$alive busy=${stripBusy.get()}${
            if (age > 0L) "(${age}ms)" else ""
        } 发=${stripSentCount.get()} 败=${stripFailCount.get()} 完=${stripDoneCount.get()}${
            if (stripLastErr.isNotBlank()) " err=${stripLastErr.take(40)}" else ""
        }"
    }

    fun pushStripAsync(bytes: ByteArray, w: Int, h: Int, scale: Float, ox: Int, oy: Int) {
        if (!alive || sinks.isEmpty()) return
        if (!stripBusy.compareAndSet(false, true)) return
        stripBusySince = android.os.SystemClock.elapsedRealtime()
        // 调用方传入的已经是独立拷贝（GlassSnapshot.adoptStrip 在 stripLock 内拷出），
        // 这里不再二次拷贝；上一帧还没转完就直接丢新帧，避免堆 2.6MB 缓冲。
        Thread {
            try {
                pushStrip(bytes, w, h, scale, ox, oy)
            } catch (t: Throwable) {
                stripLastErr = t.javaClass.simpleName + ":" + (t.message ?: "")
                stripFailCount.incrementAndGet()
            } finally {
                stripBusy.set(false)
                stripBusySince = 0L
                stripDoneCount.incrementAndGet()
            }
        }.apply { isDaemon = true; name = "bc-strip-fwd" }.start()
    }

    private fun pushStrip(bytes: ByteArray, w: Int, h: Int, scale: Float, ox: Int, oy: Int) {
        if (!alive || sinks.isEmpty()) return
        for (m in sinks) {
            runCatching {
                val pipe = android.os.ParcelFileDescriptor.createPipe()
                val read = pipe[0]
                val write = pipe[1]
                val d = Bundle()
                d.putParcelable(KEY_STRIP_FD, read)
                d.putInt(KEY_STRIP_W, w)
                d.putInt(KEY_STRIP_H, h)
                d.putFloat(KEY_STRIP_SCALE, scale)
                d.putInt(KEY_STRIP_OX, ox)
                d.putInt(KEY_STRIP_OY, oy)
                m.send(Message.obtain(null, MSG_STRIP).apply { data = d })
                stripSentCount.incrementAndGet()
                // send 是 oneway，但 Parcel 序列化在 send 里同步完成，fd 已经 dup 给对面
                runCatching { read.close() }
                val writer = Thread {
                    runCatching {
                        android.os.ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write(bytes) }
                    }.onFailure { runCatching { write.close() } }
                }.apply { isDaemon = true; name = "bc-strip-fwd-w" }
                writer.start()
                // 对面不读（旧版本宿主 / 已挂）就别把转发线程挂死
                writer.join(1500)
                if (writer.isAlive) runCatching { write.close() }
            }.onFailure {
                stripFailCount.incrementAndGet()
                stripLastErr = it.javaClass.simpleName + ":" + (it.message ?: "")
            }
        }
    }

    private val glassOkCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val glassFailCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var glassLastAt = 0L
    @Volatile private var glassLastGap = 0L

    /**
     * dev-1117 §19.270：原尺寸壁纸 JPEG 常达 600KB+，之前直接 putByteArray 进 Messenger，
     * 又同时广播同尺寸字节，Binder 事务缓冲（每进程约 1MB）被并发写满，dmesg 报
     * `transaction failed 29201/-28, size 609xxx`；AMS 以 Can't deliver broadcast 杀掉
     * SystemUI，重起后再推又失败，连续 3 次触发 LSPosed 安全模式。
     * 现在 Bundle 只带只读 ParcelFileDescriptor（fd 不占 Binder 数据缓冲），字节留在 fd 指向的
     * 临时文件里；宿主解码后关闭 fd。调用方在所有 send 完成后再关闭自己的 fd。
     */
    fun pushGlass(fd: android.os.ParcelFileDescriptor, w: Int, h: Int, scale: Float, ox: Int, oy: Int): Boolean {
        if (!alive || sinks.isEmpty()) {
            glassFailCount.incrementAndGet()
            return false
        }
        var ok = false
        for (m in sinks) {
            ok = runCatching {
                val d = Bundle()
                d.putParcelable(KEY_GLASS_FD, fd)
                d.putInt(KEY_GLASS_W, w)
                d.putInt(KEY_GLASS_H, h)
                d.putFloat(KEY_GLASS_SCALE, scale)
                d.putInt(KEY_GLASS_OX, ox)
                d.putInt(KEY_GLASS_OY, oy)
                m.send(Message.obtain(null, MSG_GLASS_FRAME).apply { data = d })
                true
            }.getOrDefault(false) || ok
        }
        if (ok) {
            val n = android.os.SystemClock.elapsedRealtime()
            val prev = glassLastAt
            if (prev > 0L) glassLastGap = n - prev
            glassLastAt = n
            glassOkCount.incrementAndGet()
        } else {
            glassFailCount.incrementAndGet()
        }
        return ok
    }

    fun glassDiag(): String {
        val since = glassLastAt.takeIf { it > 0L }?.let { android.os.SystemClock.elapsedRealtime() - it }
        return "玻璃帧推 成功=${glassOkCount.get()} 失败=${glassFailCount.get()} 间隔=${glassLastGap}ms 距上次=${since?.let { "${it}ms" } ?: "-"}"
    }
}
