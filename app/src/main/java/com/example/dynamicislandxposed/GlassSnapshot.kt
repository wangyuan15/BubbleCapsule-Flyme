package com.example.dynamicislandxposed

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import java.io.File
import java.lang.ref.WeakReference

/**
 * 背景快照：胶囊玻璃背后那层「现实」。
 *
 * 两条路：
 *  - **实时帧**（dev-733）：宿主连 App 的 loopback 端口读 MediaProjection 的镜像帧，约 30fps。

 *  - **静态快照**（兜底）：`screencap` 拍一张，30 秒有效。没开投影时才用。
 *
 * 静态快照的已知限制：背景是**快照**，不是实时画面；且宿主进程不抓图（dev-727 事故：SystemUI 里跑 su
 * 会被反复杀掉），宿主只能读 App 落盘的 PNG。
 */
object GlassSnapshot {

    private const val TAG = "DynamicIsland"

    /** 缩略图宽度：252px 宽的胶囊在 256 宽源图里只剩 60px，放大后形变全糊掉，dev-726 提到 480 */
    /**
     * 快照宽 720px（dev-756）。
     *
     * 480 时，352dp 的胶囊在源图里只有 156px 宽，放大 2.25 倍铺满胶囊 ——
     * 再过一遍 9 点平均就只剩一块平滑色块，看起来像「没折射」。
     * 720 正好是屏幕的 2/3，一个屏幕像素对应 0.67 个纹理像素，位移看得见。
     * 代价：一帧约 4.6MB，模糊半径按比例跟着放大，单次截图 CPU 约翻倍。
     */
    /**
     * 快照采样宽度 = 屏幕原生宽度。
     *
     * 原来是 720（0.667 倍），玻璃从缩略图上取样，位移再准，细节也已经被缩掉一轮：
     * 边缘那条本该「压密」的条纹在 720 图上本来就模糊，放大回 1080 就是一片灰。
     * 1:1 取样后 uTexScale=1.0，玻璃拿到的就是屏幕原始像素。
     */
    private const val TARGET_WIDTH = 1080

    /** 快照有效期：过了就重拍 */
    private const val TTL_MS = 30_000L

    /** 面板在屏时补拍：前 10 张密一点（≈0.65s），之后降频，别一直开着快门 */
    private const val LIVE_FAST_MS = 650L
    private const val LIVE_SLOW_MS = 2_500L
    private const val LIVE_FAST_TICKS = 10

    /** 抓图失败后的退避：不永久封死，否则「第一次没点 su 授权」会让整个进程再也拍不到 */
    private const val FAIL_BACKOFF_MS = 20_000L

    @Volatile
    var bitmap: Bitmap? = null
        private set

    /** 模糊前的同尺寸副本：折射重映射要取样未糊的底图，否则拉伸只发生在色块上 */
    @Volatile
    var sharp: Bitmap? = null

    /** dev-820：sharp / bitmap 各自的固定缓冲，避免每帧新建 Bitmap 把 native 内存堆爆 */
    private var sharpBuf: Bitmap? = null
    /** dev-877：双缓冲的第二张。抓帧线程写另一张，画布继续采样已发布的那张，不再边写边读 */
    private var sharpBufAlt: Bitmap? = null
    private var blurBuf: Bitmap? = null

    /** dev-822：punchOut 用的像素缓冲，同样复用 */
    private var punchBuf: IntArray? = null

    /**
     * 折射条带：system_server 里 captureLayers 直取的整屏（缩 0.5，y 从 0 到屏底），
     * 走管道传过来，5fps、没有无障碍截图的 333ms 节流。
     *
     * dev-796 只给大胶囊用；dev-855 起小胶囊（AppRowPanel / InboxPanelView）也走它 ——
     * 公开 API 档不再拿 3fps 的无障碍快照当折射帧源。条带没到时才退回 bitmap/sharp。
     */
    @Volatile
    var strip: Bitmap? = null

    @Volatile
    var stripScale = 0.5f

    @Volatile
    var stripOriginX = 0

    @Volatile
    var stripOriginY = 0

    /** 最近一次收到条带的时刻（elapsedRealtime） */
    @Volatile
    private var stripAt = 0L

    /** dev-857：publishA11y 的串行闸（Shizuku 与无障碍两路联合喂帧） */
    private val publishing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 最近一帧快照的来源（诊断用） */
    @Volatile
    var lastSource = ""
        private set

    /**
     * dev-886：这一帧是不是「干净帧」—— 只截前景应用窗（takeScreenshotOfWindow），
     * 图里没有我们自己的胶囊，胶囊下面的背景（包括边缘内侧弯折带）全部是真实内容。
     * 整屏帧会把胶囊矩形抹成平色补丁，不能把折射带铺满整段弯折带宽，否则会露出补丁。
     */
    @Volatile
    var cleanFrame = false
        private set

    /**
     * dev-890：桌面整屏底图。
     * 桌面窗（launcher）的 takeScreenshotOfWindow 只含图标/小组件层，壁纸区是透明的；
     * 先用一张整屏帧（抹掉胶囊后）存成底图，之后每帧拿「桌面窗层」叠在底图上：
     * 壁纸来自底图、时钟/图标/文字来自当前桌面窗帧，图里没有胶囊，胶囊身后的
     * 桌面内容（包括被压住的时钟上半部分）完整可见，采样不会再往胶囊外拉文字。
     */
    @Volatile
    private var homeBase: Bitmap? = null

    fun homeBaseReady(): Boolean {
        val b = homeBase
        return b != null && !b.isRecycled
    }

    /** 最近一帧源图的像素宽（诊断用：看窗口截图有没有被系统降采样） */
    @Volatile
    var lastSrcW = 0
        private set

    /** dev-998：最近一帧收尾摘要（模式/底图是否用上/是否存底/稳定/序号/抹除数） */
    @Volatile
    var lastFinishDiag: String = "未跑"
        private set

    /**
     * dev-858：背景画面「在动」的最近时刻（elapsedRealtime）。
     *
     * 背景上下滑动时，窗级系统模糊是实时的（60fps），而 AGSL 边缘折射带采的是快照
     * （最快也就 3~5fps）—— 静止的胶囊边缘就会把上一帧的旧内容压在实时新画面上，
     * 看起来就是前后两帧叠在一起。办法：帧间采样对比，检测到背景在动就让 live 胶囊
     * 暂时不画 AGSL 折射带，退回「实时系统模糊 + 程序化边缘」；画面停稳 600ms 后再恢复。
     */
    private val sceneLock = Any()
    private var lastSceneSig: IntArray? = null

    @Volatile
    private var sceneMoveAt = 0L

    /**
     * 逐帧抽 9x16 个点比亮度均值：够便宜，滚动列表/翻页一眼能判出来。
     *
     * dev-873：抹除矩形（胶囊自己）里的采样点直接跳过。以前虽然先 punchOut 再比帧，
     * 但抹平用的边框均值本身就跟底图不同，无障碍窗口表/自绘矩形每帧略有出入时，
     * 这些点会判成「背景在动」→ motionSkip 反复开关，折射就一会有一会没有。
     */
    private fun noteSceneMotion(
        bmp: Bitmap,
        rects: List<Rect> = emptyList(),
        s: Float = 1f,
        ox: Int = 0,
        oy: Int = 0
    ) {
        val cols = 9
        val rows = 16
        val n = cols * rows
        val sig = IntArray(n)
        val inv = if (s > 0f) 1f / s else 1f
        var i = 0
        for (r in 0 until rows) {
            val y = ((r + 0.5f) * bmp.height / rows).toInt().coerceIn(0, bmp.height - 1)
            val sy = (oy + y * inv).toInt()
            // dev-877：第 0 行（屏幕最顶 ~3%）是状态栏，网速/时间每秒都在变；
            // 这些不是背景画面在动，不能拿它来续期截帧（否则静止页面也一直截屏、一直重绘）。
            if (r == 0) {
                for (c in 0 until cols) sig[i++] = -1
                continue
            }
            for (c in 0 until cols) {
                val x = ((c + 0.5f) * bmp.width / cols).toInt().coerceIn(0, bmp.width - 1)
                val sx = (ox + x * inv).toInt()
                var covered = false
                for (q in rects) {
                    if (sx >= q.left && sx < q.right && sy >= q.top && sy < q.bottom) {
                        covered = true
                        break
                    }
                }
                if (covered) {
                    sig[i++] = -1
                } else {
                    val p = bmp.getPixel(x, y)
                    sig[i++] = (((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255)) / 3
                }
            }
        }
        synchronized(sceneLock) {
            val prev = lastSceneSig
            lastSceneSig = sig
            if (prev == null || prev.size != n) {
                sceneMoveAt = SystemClock.elapsedRealtime()
                return
            }
            var sum = 0
            var big = 0
            var cmp = 0
            for (j in 0 until n) {
                if (prev[j] < 0 || sig[j] < 0) continue
                val d = kotlin.math.abs(sig[j] - prev[j])
                sum += d
                if (d > 12) big++
                cmp++
            }
            if (cmp < 12) return
            if (sum.toFloat() / cmp > 3.5f || big > cmp / 10) {
                sceneMoveAt = SystemClock.elapsedRealtime()
            }
        }
    }

    /** 背景画面是否已经停稳（停稳 ≥600ms 才让 live 玻璃恢复 AGSL 边缘折射） */
    fun sceneStill(): Boolean = SystemClock.elapsedRealtime() - sceneMoveAt > 600L

    /**
     * dev-871：背景静止时不再定期截屏。
     *
     * 无障碍事件（内容变化/滚动/窗口切换）或胶囊内容刷新只把「唤醒窗口」往后推一段时间；
     * 窗口内抓帧，帧间签名变化（noteSceneMotion）又持续续期；都不动就静默停拍，
     * 不再靠「胶囊在屏就一直抓」每 240ms 截一张。
     */
    @Volatile
    private var wakeUntil = 0L

    fun wakeFrames(ms: Long = 900L) {
        val now = SystemClock.elapsedRealtime()
        if (now + ms > wakeUntil) wakeUntil = now + ms
    }

    fun sourceDiag(): String {
        val src = if (lastSource.isEmpty()) "无" else lastSource
        val lock = " 锁屏=" + (if (lockScreen) "是" else "否") +
            "(" + lockStateSrc.ifEmpty { "?" } + ")" +
            (if (lastLockEvent.isNotEmpty()) " 锁变[" + lastLockEvent + "]" else "")
        return "帧源=$src 源宽=$lastSrcW " + (if (sceneStill()) "背景=静" else "背景=动") + lock
    }

    fun lockScreenNow(): Boolean = lockScreen

    /** 宿主锁屏状态超过 maxMs 没心跳（或还没收到）时，App 侧用 KeyguardManager 兜底 */
    fun lockStateStale(maxMs: Long = 4_000L): Boolean {
        val at = lockStateAt
        return !lockStateKnown || at <= 0L || SystemClock.elapsedRealtime() - at > maxMs
    }

    /**
     * dev-1115 §19.268：锁屏/解锁状态变化。
     * 只标记「壁纸要重读」并唤醒读取，不立刻清掉旧帧：新帧就绪前旧帧继续顶住画面。
     */
    fun onLockState(locked: Boolean, source: String, ctx: Context? = null) {
        val now = SystemClock.elapsedRealtime()
        val changed: Boolean
        synchronized(this) {
            changed = !lockStateKnown || locked != lockScreen
            lockScreen = locked
            lockStateKnown = true
            lockStateAt = now
            lockStateSrc = source
        }
        if (changed) {
            wallpaperDirty = true
            wallpaperFailUntil = 0L
            lastLockEvent = "锁=${if (locked) "是" else "否"} 源=$source"
            val c = ctx?.applicationContext ?: ctx
            if (c != null) {
                lastCtx = c
                runCatching { LiveWindowA11yService.requestShot() }
            }
        }
    }

    /**
     * 条带还在流：在流时不再走无障碍玻璃快照，快照只留给拿不到条带的场景兜底。
     * dev-928：从 3 秒收紧到 1.5 秒。条带按 200ms 更新，超过 1.5 秒还没新帧说明抓帧
     * 已停/被挡，旧帧再拿去当折射源就会把旧页面文字位移进胶囊边缘，变成「残影」。
     */
    fun stripFresh(maxAgeMs: Long = 1_500L): Boolean {
        if (strip == null || stripAt <= 0L) return false
        // dev-1388 §19.559：编辑面板期条带发布挂起时保持当前静态帧可用；刚释放留 1.5s 等下一帧发布。
        if (stripPublishHold) return true
        val now = SystemClock.elapsedRealtime()
        return now - stripAt < maxAgeMs || (stripHoldReleaseAt > 0L && now - stripHoldReleaseAt < maxAgeMs)
    }

    /** dev-1184：玻璃源帧内容版本；同一 Bitmap 被实时条带原地覆写时也能让降采样缓存失效。 */
    fun contentVersion(): Long = maxOf(bitmapAt, stripAt)

    /**
     * dev-925：字色采样用的当前帧。
     *
     * 宿主行窗里 `bitmap`（玻璃帧）可能还没解出来或已经旧了，而条带每 200ms 都在更新；
     * 以前只认 `bitmap`，拿不到就退回状态栏明暗（白图标=深底），浅色自定义胶囊也判成白字。
     * 条带在 3 秒内就把条带连同它自己的 scale/origin 一起给出来，否则才退回 bitmap。
     */
    class ToneFrame(
        val bitmap: Bitmap,
        val scale: Float,
        val originX: Int,
        val originY: Int,
        /** 这一帧是否真的是当前画面的背景（非桌面场景下的常驻壁纸帧不算，横屏字色不能拿它判明暗） */
        val actualScene: Boolean = true
    )

    fun toneFrame(): ToneFrame? {
        val now = SystemClock.elapsedRealtime()
        val curStrip = strip
        if (curStrip != null && !curStrip.isRecycled) {
            synchronized(stripLock) {
                val s = strip
                if (s != null && s === curStrip && stripAt > 0L && now - stripAt < 1_500L) {
                    return ToneFrame(s, stripScale, stripOriginX, stripOriginY, actualScene = true)
                }
            }
        }
        val bm = bitmap
        if (bm != null && !bm.isRecycled) {
            val at = bitmapAt
            // dev-1005：桌面壁纸帧常驻，字色采样不再依赖 2 秒截屏新鲜度
            if (at > 0L && (now - at <= 2_000L || wallpaperFrame)) {
                // 桌面在前台时壁纸帧就是当前背景；离开桌面进入视频/应用后它只是兜底底图，
                // 横屏默认白字，不能拿它把视频画面误判成浅底黑字。
                return ToneFrame(
                    bm, scale, originX, originY,
                    actualScene = !wallpaperFrame || desktopForeground
                )
            }
        }
        return null
    }

    /** 诊断：条带当前状态 + 固定屏幕点像素（确认条带里到底拍到了什么） */
    fun stripDiag(): String {
        val b = strip ?: return "条带=无(rx=$stripRx)"
        val age = if (stripAt <= 0L) -1L else SystemClock.elapsedRealtime() - stripAt
        // dev-911：胶囊压在诊断弹窗上时，这几点的真实屏幕像素应是白底/标题黑字；
        // 如果采到 #C8C8C8 / #252525 说明条带里还是胶囊自己或采样错位。
        val pts = arrayOf(750 to 260, 350 to 330, 540 to 216, 540 to 368)
        val probe = pts.joinToString(",") { (sx, sy) ->
            val x = ((sx - stripOriginX) * stripScale).toInt().coerceIn(0, b.width - 1)
            val y = ((sy - stripOriginY) * stripScale).toInt().coerceIn(0, b.height - 1)
            val c = b.getPixel(x, y)
            "%d,%d=#%08X".format(sx, sy, c)
        }
        // 8x8 网格均值（含 alpha）：判断整张条带是透明黑还是正常画面
        var sa = 0L; var sr = 0L; var sg = 0L; var sb = 0L; var cnt = 0
        for (gy in 0 until 8) for (gx in 0 until 8) {
            val x = ((gx + 0.5f) * b.width / 8f).toInt().coerceIn(0, b.width - 1)
            val y = ((gy + 0.5f) * b.height / 8f).toInt().coerceIn(0, b.height - 1)
            val c = b.getPixel(x, y)
            sa += (c ushr 24) and 255; sr += (c ushr 16) and 255
            sg += (c ushr 8) and 255; sb += c and 255; cnt++
        }
        val mean = if (cnt > 0) {
            "%08X".format(
                (((sa / cnt).toInt() and 255) shl 24) or (((sr / cnt).toInt() and 255) shl 16) or
                    (((sg / cnt).toInt() and 255) shl 8) or ((sb / cnt).toInt() and 255)
            )
        } else "00000000"
        val fwd = "转=试${fwdTryCount.get()}/排${fwdQueuedCount.get()}/无sink${fwdNoSinkCount.get()}/忙${fwdBusyCount.get()} " +
            "hostProc=${GlassStyle.hostProcess} 直连[${HostBigDirect.stripDiag()}]"
        return "条带=${b.width}x${b.height}(${age}ms前 rx=$stripRx) s=${"%.2f".format(stripScale)} " +
            "o=$stripOriginX,$stripOriginY 采[$probe] 均AARRGGBB=#$mean $fwd"
    }

    // dev-904：system_server 窗口层条带计数（宿主/App 两边各自记收到的帧数）
    @Volatile
    private var stripRx = 0L

    // dev-1383 §19.554：收纳列表 fling 窗口内，SystemUI 侧可按 View 推迟条带帧广播失效。
    // 返回 false 表示该 View 本帧不随条带 invalidate；仅作用于实时条带，不影响壁纸/hostBlur 帧。
    @Volatile
    var stripViewInvalidateFilter: ((View) -> Boolean)? = null

    private val stripNotifySkippedViews = java.util.concurrent.atomic.AtomicLong(0L)
    private val stripNotifySkippedFrames = java.util.concurrent.atomic.AtomicLong(0L)
    private val stripNotifyFrames = java.util.concurrent.atomic.AtomicLong(0L)
    // dev-1388 §19.559：编辑面板滚动/静止合并窗口内挂起条带发布：仍读空管道计收到帧，
    // 但不切换 strip 位图、不更新 contentVersion、不触发 GPU 纹理重上传与 notifyViews。
    @Volatile
    var stripPublishHold: Boolean = false
        private set
    private val stripHeldFrameCnt = java.util.concurrent.atomic.AtomicLong(0L)
    private val stripHoldReleaseCnt = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var stripHoldReleaseAt = 0L

    fun setStripPublishHold(hold: Boolean) {
        if (stripPublishHold == hold) return
        stripPublishHold = hold
        if (!hold) {
            stripHoldReleaseAt = SystemClock.elapsedRealtime()
            stripHoldReleaseCnt.incrementAndGet()
        }
    }

    // dev-1389 §19.560：编辑/独编面板活跃 → App 侧标记，供 system_server 探针停抓条带。
    @Volatile
    var editPanelCapturePause: Boolean = false
        private set
    private val editPanelPauseSetCnt = java.util.concurrent.atomic.AtomicLong(0L)

    fun setEditPanelCapturePause(active: Boolean) {
        if (editPanelCapturePause == active) return
        editPanelCapturePause = active
        editPanelPauseSetCnt.incrementAndGet()
    }

    fun editPanelCapturePauseSetCount(): Long = editPanelPauseSetCnt.get()

    fun stripReceivedFrameCount(): Long = stripRx
    fun stripNotifySkippedViewCount(): Long = stripNotifySkippedViews.get()
    fun stripNotifySkippedFrameCount(): Long = stripNotifySkippedFrames.get()
    fun stripNotifyFrameCount(): Long = stripNotifyFrames.get()
    fun stripHeldFrameCount(): Long = stripHeldFrameCnt.get()
    fun stripHoldReleaseCount(): Long = stripHoldReleaseCnt.get()

    // dev-855：条带每 200ms 一帧，不能每帧新建 Bitmap/ByteArray（dev-820 那套 native 堆爆的教训）。
    // 双缓冲交替写：主线程正在画的那张不会被下一帧改掉；字节缓冲也复用同一块。
    private val stripLock = Any()
    private var stripBufA: Bitmap? = null
    private var stripBufB: Bitmap? = null
    private var stripBytes: ByteArray? = null
    // dev-913：转发诊断
    private val fwdTryCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val fwdQueuedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val fwdNoSinkCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val fwdBusyCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 从 system_server 的管道里收条带（原始 RGBA，不做压缩，保清晰） */
    fun adoptStrip(
        pfd: android.os.ParcelFileDescriptor,
        w: Int,
        h: Int,
        ox: Int,
        oy: Int,
        scaleF: Float,
        ctx: Context? = null
    ) {
        if (w <= 0 || h <= 0) return
        // dev-1044：实时条带只受低延迟实时源策略门控；壁纸源开启时不接收条带。
        val gateCtx = ctx ?: lastCtx
        // dev-1080 §19.246：只按低延迟实时源策略门控（壁纸源开启时不接收条带）
        if (gateCtx != null && !GlassStyle.lowLatencyStripEnabled(gateCtx)) {
            runCatching { pfd.close() }
            return
        }
        Thread {
            runCatching {
                val need = w * h * 4
                var published = false
                var forward: ByteArray? = null
                synchronized(stripLock) {
                    var b = stripBytes
                    if (b == null || b.size != need) {
                        b = ByteArray(need)
                        stripBytes = b
                    }
                    var off = 0
                    var ok = true
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        while (off < need) {
                            val n = input.read(b, off, need - off)
                            if (n <= 0) { ok = false; break }
                            off += n
                        }
                    }
                    if (!ok) return@runCatching
                    // 读图期间来源策略可能变化：再判一次，丢弃这一帧
                    val gate2 = ctx ?: lastCtx
                    if (gate2 != null && !GlassStyle.lowLatencyStripEnabled(gate2)) return@runCatching
                    // dev-1388 §19.559：挂起期已读空管道，既不覆写当前 Bitmap 也不发布新帧。
                    if (stripPublishHold) {
                        stripRx++
                        stripHeldFrameCnt.incrementAndGet()
                        return@runCatching
                    }
                    val cur = strip
                    var dst: Bitmap? = null
                    val a = stripBufA
                    val bb = stripBufB
                    if (a != null && a !== cur && !a.isRecycled && a.width == w && a.height == h) dst = a
                    else if (bb != null && bb !== cur && !bb.isRecycled && bb.width == w && bb.height == h) dst = bb
                    if (dst == null) {
                        dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        if (stripBufA === cur) stripBufB = dst else stripBufA = dst
                    }
                    dst.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(b))
                    val sc = if (scaleF > 0f) scaleF else 0.5f
                    val now = SystemClock.elapsedRealtime()
                    stripScale = sc
                    stripOriginX = ox
                    stripOriginY = oy
                    stripAt = now
                    capturedAt = now
                    stripRx++
                    unavailable = false
                    lastFail = ""
                    runCatching { noteSceneMotion(dst, obscurerRects(), sc, ox, oy) }
                    strip = dst
                    cleanFrame = false
                    lastSource = "条带"
                    // dev-913：按调用方包名区分 App 进程与注入宿主进程，
                    // 不再依赖静态 hostProcess（若模块同时注入自身进程会误判导致完全不转发）
                    val appCaller = ctx == null || ctx.packageName == BuildConfig.APPLICATION_ID
                    // 宿主行窗拿不到系统模糊，条带要在宿主进程生成 1/4 模糊中间层
                    if (ctx != null && !appCaller) runCatching { publishHostBlur(dst, sc, ctx) }
                    published = true
                    if (appCaller) {
                        fwdTryCount.incrementAndGet()
                        if (HostBigDirect.canPushStrip()) {
                            // 在锁内拷走：下一帧会复用 stripBytes，不能把可变缓冲交给转发线程
                            forward = b.copyOf()
                            fwdQueuedCount.incrementAndGet()
                        } else if (HostBigDirect.sinkCount == 0) {
                            fwdNoSinkCount.incrementAndGet()
                        } else {
                            fwdBusyCount.incrementAndGet()
                        }
                    }
                }
                if (!published) return@runCatching
                main.post { notifyViews(stripFrame = true) }
                // 宿主（SystemUI 等）在别的进程，读不到这里的 strip：拷一份经直连管道转给它。
                // App 侧收到 system_server 条带后转发给宿主；宿主进程自己不会往回发（hostProcess）。
                val fwd = forward
                if (fwd != null) {
                    HostBigDirect.pushStripAsync(
                        fwd, w, h, if (scaleF > 0f) scaleF else 0.5f, ox, oy
                    )
                }
            }
        }.apply { isDaemon = true; name = "bc-strip-adopt" }.start()
    }

    /**
     * 这张图左上角对应的屏幕坐标。
     *
     * 整屏截图时是 (0,0)；`takeScreenshotOfWindow` 只截目标窗，窗一般从状态栏下面开始，
     * 原点就不是 0 了。采样、抹除都要减掉它，否则整块背景会整体偏移一个状态栏的量。
     */
    @Volatile
    var originX: Int = 0
        private set

    @Volatile
    var originY: Int = 0
        private set

    /** 缩略图相对屏幕的缩放比（bitmapWidth / screenWidth） */
    @Volatile
    var scale: Float = 1f

    /**
     * 快照版本号：每换一张背景图 +1。
     * 字色/着色这类「跟着背景走」的东西只比这个数，不用定时轮询 ——
     * 背景不动就一次都不算，背景一变下一帧就跟上。
     */
    @Volatile
    var epoch: Int = 0
        private set

    @Volatile
    private var capturedAt = 0L

    /** dev-926：bitmap 自己的到货时间（条带到帧也会更新 capturedAt，不能拿来判 bitmap 新旧） */
    @Volatile
    private var bitmapAt = 0L

    /** dev-1001：当前帧是否是当前桌面会话的有效桌面壁纸帧（离开桌面即清） */
    @Volatile
    private var lastFrameDesktop = false

    /** dev-1001：当前前景是否桌面（由 A11yWindows 窗口表同步） */
    @Volatile
    private var desktopForeground = false

    /** dev-1001：桌面内容变了（翻页/换壁纸等），需要重抓一次干净桌面帧 */
    @Volatile
    private var desktopDirty = false

    /** dev-1005：当前 bitmap 是干净的桌面壁纸帧（全场景可用，不随前景应用失效） */
    @Volatile
    private var wallpaperFrame = false

    /** dev-1005：需要（重新）读取壁纸帧 */
    @Volatile
    private var wallpaperDirty = true

    /** dev-1005：壁纸读取失败后的退避截止时间 */
    @Volatile
    private var wallpaperFailUntil = 0L

    /** dev-1115 §19.268：锁屏状态（决定读 FLAG_LOCK 还是 FLAG_SYSTEM 壁纸） */
    @Volatile
    private var lockScreen = false

    @Volatile
    private var lockStateKnown = false

    @Volatile
    private var lockStateAt = 0L

    @Volatile
    private var lockStateSrc = ""

    @Volatile
    private var lastLockEvent = ""

    /** dev-1115：最近一次线程共享给宿主的投递诊断（字节/质量/缩放） */
    @Volatile
    var lastShareDiag = ""

    private const val WALLPAPER_RETRY_MS = 15_000L

    @Volatile
    private var capturing = false

    /** 快照不可用（诊断用）；失败只退避 20 秒，见 [FAIL_BACKOFF_MS] */
    @Volatile
    var unavailable: Boolean = false
        private set

    /** 最近一次失败原因（诊断用） */
    @Volatile
    var lastFail: String = ""
        private set

    private var failUntil = 0L

    /** 额外的遮挡矩形（宿主的窗口不归本进程注册，由 App 按宿主快照几何补进来） */
    @Volatile
    private var extraRects: List<Rect> = emptyList()

    private val views = ArrayList<WeakReference<View>>()
    private val viewsLock = Any()
    private val main = Handler(Looper.getMainLooper())
    private val readyActions = ArrayList<() -> Unit>()

    /** 在屏补拍的循环（面板可见期间才跑） */
    private var live: Runnable? = null
    private var liveTicks = 0

    fun setExtraRects(rects: List<Rect>) {
        extraRects = rects
    }

    // ------------------------------------------------ 自绘胶囊的「自己」矩形（dev-759）
    //
    // punchOut 原来只抹注册过的 View，而胶囊本体是 GlassPillDrawable 自己画出来的，
    // 不在任何 View 里 —— 截屏把上一帧的自己又拍进去，于是玻璃折射自己、越折越灰。
    // 这里按 drawable 实例登记它的屏幕矩形，每帧刷新，超 8 秒没更新的自动丢弃。

    private val selfRects = java.util.IdentityHashMap<Any, LongArray>()
    private val selfLock = Any()

    /** dev-893：最近一次观察到胶囊位置/大小变化（自绘 rect 或无障碍窗表矩形变化） */
    @Volatile
    private var capsuleMoveAt = 0L

    /**
     * dev-894：胶囊布局变更序号。每次位置/尺寸变化 +1；
     * 存桌面底图时必须核对「请求截屏时」和「落盘时」的序号完全一致，
     * 否则说明截屏异步期间胶囊动过，抹除矩形与实际画面错位，这张整屏帧不能当底图。
     */
    @Volatile
    var capsuleMoveSeq = 0L
        private set

    /** dev-894：最近一次成功存进 homeBase 时的 capsuleMoveSeq；桌面轨迹用它判断底图要不要重建 */
    @Volatile
    var homeSavedSeq = -1L
        private set

    fun noteCapsulesMoved() {
        capsuleMoveAt = SystemClock.elapsedRealtime()
        capsuleMoveSeq++
    }

    /** 胶囊是否已停稳（≥320ms 没动） */
    fun motionSettled(): Boolean = homeMotionSettled()

    /** 胶囊是否已停稳（≥320ms 没动）：停稳后拍的整屏帧才拿来存桌面壁纸底图，避免把移动中的旧胶囊存进底图 */
    private fun homeMotionSettled(): Boolean =
        SystemClock.elapsedRealtime() - capsuleMoveAt > 320L

    /**
     * dev-820：不过期的固定矩形。
     *
     * 胶囊盘（DockBus 那朵黑底花 + 应用图标环）不是 GlassPillDrawable 画的，
     * [noteSelfRect] 那条路收不到它 —— 于是抓整屏时它被原样拍进背景，
     * 下方每枚玻璃都把它折射出来，看着就是「两枚胶囊里都是胶囊盘上的图标」。
     * 这类窗口位置只随 dock / 转屏变，不需要 8 秒过期，显式登记、显式清除。
     */
    private val fixedSelf = java.util.IdentityHashMap<Any, Rect>()
    private val fixedLock = Any()

    fun setSelfRect(key: Any, l: Int, t: Int, r: Int, b: Int) {
        // dev-837：抓帧已经停用，这些矩形没有任何消费者了。
        // 之前它们还在被反复登记（诊断里「固定矩形=9 个」，其中还有 x=1598 这种
        // 右边界超出 1080 的错位值），纯粹是泄漏 —— 直接不记。
        // 哪天恢复抓帧，把这段删掉即可，下面的逻辑本身还是对的。
        if (true) return
        if (r - l < 2 || b - t < 2) return
        synchronized(fixedLock) { fixedSelf[key] = Rect(l, t, r, b) }
    }

    /** dev-831：抓帧停用后，把上一次的帧清干净，别让玻璃一直折着一张旧图 */
    fun clearFrames() {
        bitmap = null
        bitmapAt = 0L
        sharp = null
        strip = null
        stripAt = 0L
        cleanFrame = false
        wallpaperFrame = false
        wallpaperDirty = true
        wallpaperFailUntil = 0L
        synchronized(sceneLock) { lastSceneSig = null }
        sceneMoveAt = 0L
        wakeUntil = 0L
        runCatching { synchronized(hostBlurLock) { hostBlur = null; hostBlurAt = 0L } }
    }

    /**
     * dev-833：把三块大缓冲真正还回去。
     *
     * 抓帧停了以后这几块（sharp/blur 各约 10MB，punch 一块 IntArray 又是 10MB）
     * 一直挂在静态字段上 —— 诊断里 native 198MB 有一部分就是它们。
     * 现在启动时清一次，之后谁要用谁按需重建（ensureBuf 本来就会重分）。
     */
    fun releaseBuffers() {
        runCatching { clearFrames() }
        runCatching { sharpBuf?.recycle() }
        runCatching { sharpBufAlt?.recycle() }
        runCatching { blurBuf?.recycle() }
        sharpBuf = null
        sharpBufAlt = null
        blurBuf = null
        punchBuf = null
    }

    fun clearSelfRect(key: Any) {
        synchronized(fixedLock) { fixedSelf.remove(key) }
    }

    /** 诊断：现在登记了几个固定矩形 */
    fun fixedRectCount(): Int = synchronized(fixedLock) { fixedSelf.size }

    fun noteSelfRect(key: Any, l: Int, t: Int, r: Int, b: Int) {
        val now = SystemClock.elapsedRealtime()
        synchronized(selfLock) {
            val old = selfRects[key]
            if (old != null) {
                // dev-1007：拖动时每帧更新，复用同一个 long 数组，不再每帧 new longArrayOf
                if (old[0] != l.toLong() || old[1] != t.toLong() ||
                    old[2] != r.toLong() || old[3] != b.toLong()
                ) {
                    capsuleMoveAt = now
                    capsuleMoveSeq++
                }
                old[0] = l.toLong()
                old[1] = t.toLong()
                old[2] = r.toLong()
                old[3] = b.toLong()
                old[4] = now
            } else {
                selfRects[key] = longArrayOf(l.toLong(), t.toLong(), r.toLong(), b.toLong(), now)
            }
        }
    }

    private fun collectSelfRects(): List<Rect> {
        val out = ArrayList<Rect>(8)
        synchronized(selfLock) {
            // dev-875：不再 8 秒过期。胶囊静止时不会重绘，旧矩形过期后会突然不抹自己，
            // 下一张快照里拍进胶囊本体，边缘折射带取样结果就跟着跳。
            // 生命周期改由 GlassPillDrawable 的 detach 回调 removeSelfRect 管理。
            for (v in selfRects.values) {
                out.add(Rect(v[0].toInt(), v[1].toInt(), v[2].toInt(), v[3].toInt()))
            }
        }
        return out
    }

    fun removeSelfRect(key: Any) {
        synchronized(selfLock) { selfRects.remove(key) }
    }

    private fun selfRectsSize(): Int = synchronized(selfLock) { selfRects.size }

    /** 快照就绪回调：已就绪就立刻 post 一次；否则挂起，抓到图后统一触发。 */
    fun onReady(action: () -> Unit) {
        if (bitmap != null) { main.post(action); return }
        synchronized(readyActions) { readyActions.add(action) }
    }

    private fun fireReady() {
        val list: List<() -> Unit>
        synchronized(readyActions) {
            list = readyActions.toList()
            readyActions.clear()
        }
        list.forEach { main.post(it) }
    }

    fun register(view: View) {
        synchronized(viewsLock) {
            views.removeAll { it.get() == null }
            if (views.none { it.get() === view }) views.add(WeakReference(view))
        }
    }

    /** 有没有可用的快照（决定胶囊画不画磨砂） */
    fun ready(): Boolean = bitmap != null || strip != null

    // ------------------------------------------------ 无障碍截屏（dev-757）

    /** 最近一次有胶囊在画（用来决定「要不要持续截屏」） */
    @Volatile
    private var lastDrawAt = 0L

    /** dev-867：最近一次调用方 Context（快照开关判定用） */
    @Volatile
    private var lastCtx: Context? = null

    /** 胶囊在重绘：由 [GlassPillDrawable] 每帧打点，收起后自然停 */
    fun noteDraw() {
        lastDrawAt = SystemClock.elapsedRealtime()
    }

    /**
     * 还要不要继续抓屏。
     *
     * 以前只看「2 秒内有没有重绘」：胶囊是静止的（内容不变就不 draw），于是抓几张就停，
     * 快照能躺到 30 秒前 —— 一刷视频玻璃里全是旧画面。
     * 现在再补一条：无障碍窗口表里只要还有胶囊窗在屏，就一直抓（系统限速本来就 2~3fps）。
     */
    fun needsFrames(): Boolean {
        // dev-1044：无障碍/Shizuku 慢帧不再作为实时玻璃来源；本入口只服务桌面壁纸帧。
        // root/system_server 条带由 WmFrameProbe 与 adoptStrip 按 lowLatencyStripEnabled 独立控制。
        val ctx0 = lastCtx ?: return false
        if (!GlassStyle.wallpaperSourceEnabled(ctx0)) return false
        // 壁纸帧常驻：已加载且未脏时不重复读取，失败退避由 wallpaperNeeded 共用。
        if (wallpaperFrame && !wallpaperDirty) return false
        if (SystemClock.elapsedRealtime() < wallpaperFailUntil) return false
        return true
    }

    /** dev-1005：服务侧判断此刻是否还需要去读壁纸（已缓存且不脏时直接跳过） */
    fun wallpaperNeeded(): Boolean = needsFrames()

    fun noteContext(context: Context) {
        lastCtx = context.applicationContext ?: context
    }

    fun noteWallpaperFailed(reason: String) {
        wallpaperFrame = false
        wallpaperFailUntil = SystemClock.elapsedRealtime() + WALLPAPER_RETRY_MS
        lastFail = reason
    }

    fun markWallpaperDirty() {
        wallpaperDirty = true
    }

    /**
     * 无障碍截了一张整屏：缩放 → 抹掉自己 → 模糊 → 发布。
     *
     * 和 su 那条路走同一个 [finish]，所以坐标系、条带缓存、宿主共享全都对得上。
     * 差别只有：这条路没有录屏指示、频率约 3fps。
     */
    fun publishA11y(
        context: Context,
        src: Bitmap,
        ox: Int = 0,
        oy: Int = 0,
        windowMode: Boolean = false,
        takeOwnership: Boolean = false,
        reuseSrc: Boolean = false,
        sourceTag: String = "无障碍",
        coverW: Int = 0,
        rectsOverride: List<Rect>? = null,
        homeLayer: Boolean = false,
        saveHomeBase: Boolean = false,
        homeSeedSeq: Long = -1L,
        desktopFrame: Boolean = false,
        cleanFrame: Boolean = false,
        nativeWallpaper: Boolean = false,
        lockScreenMode: Boolean = false,
        onDone: (() -> Unit)? = null
    ) {
        // dev-1044：无障碍/Shizuku 慢帧不再进入玻璃纹理；该入口只接收开关允许的桌面壁纸帧。
        lastCtx = context.applicationContext ?: context
        if (!GlassStyle.wallpaperSourceEnabled(context) || !desktopFrame) {
            if (takeOwnership && !reuseSrc) runCatching { src.recycle() }
            onDone?.invoke()
            return
        }
        // 必须在主线程先把矩形收全（要读 View 的 isShown/位置），
        // dev-757 这里只传了空的 extraRects，等于什么都没抹 —— 于是自己反复被拍进背景
        //
        // 但只对整屏截图成立。takeScreenshotOfWindow 拍的是应用自己的窗口，
        // 图里本来就没有胶囊，那一块就是真实内容；再抹一遍等于把真的擦掉、
        // 用镜像延展填一堆重复像素回来 —— 屏上看到的就是「折射图和胶囊对不上」。
        // dev-824：矩形必须在主线程收。
        // Shizuku 抓帧是在 loopThread 里调进来的，而 obscurerRects() 要读 View 的
        // isShown / getLocationOnScreen —— 后台线程读出来是 0 或过时值，
        // 于是每帧都"抹"了错误的位置，快照里胶囊自己原样留着，
        // 下一帧又把它折射出来，越折越花，画面也就一直在动。
        // dev-885：整屏帧的抹除矩形必须用「发起截屏那一刻」的，而不是回调返回时的。
        // takeScreenshot 回调通常晚几十到几百毫秒，拖拽时胶囊已经移到别处：以前在回调里
        // 现收矩形，抹的是新位置，旧位置那枚胶囊原样留在图里；拖后腿的一侧采到旧胶囊，
        // 就出现「下拽下边实时、上边慢半拍；上拽反过来」。现在由 grab() 在请求截屏前先收好传进来。
        val rects = if (windowMode) emptyList() else (rectsOverride ?: collectRectsOnMain())
        // dev-820：takeOwnership=true 表示调用方给的是独占、用完即弃的图（Shizuku 每帧新抓的），
        // 可以直接接管，省掉每帧 10MB 的 copy —— 这是 native 内存暴涨的另一半来源。
        val soft: Bitmap
        val keepSrc = takeOwnership || reuseSrc
        if (keepSrc) {
            soft = src
        } else {
            soft = runCatching { src.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
            runCatching { src.recycle() }
        }
        // dev-857：Shizuku + 无障碍两路会同时喂帧，而 sharp/blur 是复用缓冲 —— 必须串行，
        // 上一帧还没缩放完就把新帧塞进来会把缓冲写花。忙就丢这一帧（另一路很快补上）。
        if (!publishing.compareAndSet(false, true)) {
            if (!keepSrc) runCatching { soft.recycle() }
            onDone?.invoke()
            return
        }
        lastSource = sourceTag
        Thread {
            try {
                if (finish(soft, context, rects, ox, oy, recycleSrc = !reuseSrc, coverW = coverW, cleanFrame = cleanFrame || windowMode || desktopFrame, homeLayer = homeLayer, saveHomeBase = saveHomeBase, homeSeedSeq = homeSeedSeq, desktopFrame = desktopFrame, nativeWallpaper = nativeWallpaper, lockScreenMode = lockScreenMode)) {
                    // 必须推给宿主：注入行的胶囊在别的进程，它只认这条路送过去的图。
                    // dev-757 接无障碍帧时漏了这一句，App 这边快照一直是新的，
                    // 宿主那边永远「快照=待抓」→ 画不出来折射，只剩一层透明色。
                    shareToHost(context)
                }
                main.post { notifyViews() }
            } catch (_: Throwable) {
                if (!reuseSrc) runCatching { soft.recycle() }
            } finally {
                publishing.set(false)
                // dev-817：Shizuku 抓帧循环靠这个回调串行化，
                // 否则上一帧的模糊还没算完就又塞进来一张，线程和内存都会堆。
                onDone?.invoke()
            }
        }.apply { isDaemon = true }.start()
    }

    /** 诊断：快照多久了（毫秒），-1 = 还没有 */
    fun ageMs(): Long =
        if (capturedAt <= 0L) -1L else SystemClock.elapsedRealtime() - capturedAt

    /** dev-1196 §19.350：壁纸/整屏 bitmap 自身帧龄，-1 = 还没有。 */
    fun bitmapAgeMs(): Long =
        if (bitmapAt <= 0L) -1L else SystemClock.elapsedRealtime() - bitmapAt

    /** dev-1196 §19.350：实时条带帧龄，-1 = 还没有。 */
    fun stripAgeMs(): Long =
        if (stripAt <= 0L) -1L else SystemClock.elapsedRealtime() - stripAt

    /** dev-1196 §19.350：当前 [ShadeGlassSkin] 会优先选用的帧类型与尺寸，供横屏方向诊断。 */
    fun selectedFrameDiag(): String {
        val now = SystemClock.elapsedRealtime()
        val strip = strip
        if (strip != null && !strip.isRecycled && stripFresh()) {
            return "条${strip.width}x${strip.height}@${stripOriginX},${stripOriginY}龄${now - stripAt}"
        }
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            val kind = if (wallpaperFrame) "壁" else "图"
            return "$kind${bmp.width}x${bmp.height}@$originX,$originY" +
                "缩${"%.3f".format(scale)}龄${bitmapAgeMs()}"
        }
        return "无帧"
    }

    /**
     * 确保有一张不太旧的快照。
     * @param delayMs 延迟取图：面板刚消失时要等窗口真的摘掉，否则会把自己拍进去
     */
    fun ensureFresh(context: Context, delayMs: Long = 0L, force: Boolean = false) {
        lastCtx = context.applicationContext ?: context
        // dev-1044：非壁纸模式不通过无障碍/Shizuku 慢帧刷新玻璃；root 条带由 WmFrameProbe 独立驱动。
        if (!GlassStyle.wallpaperSourceEnabled(context)) return
        // dev-871：胶囊出现/刷新时唤醒一小段抓帧窗口，画面停稳后自动停
        wakeFrames(1500L)
        // dev-855：条带在流时，玻璃不再拍无障碍快照（3fps 太慢，条带 5fps 已够用）
        if (stripFresh()) return
        // 无障碍能用就走它：实时得多、没有录屏指示、也不用 su
        if (LiveWindowA11yService.alive) {
            LiveWindowA11yService.requestShot()
            return
        }
        // 宿主进程绝不抓图：dev-727 让 SystemUI 跑 su，结果 SystemUI 被反复杀掉、机器卡成锁屏
        if (GlassStyle.hostProcess) {
            lastFail = "宿主进程不抓图（等 App 推送）"
            return
        }
        if (capturing) return
        val now = SystemClock.elapsedRealtime()
        if (unavailable && now < failUntil) return
        val age = now - capturedAt
        if (!force && bitmap != null && age in 0 until TTL_MS) return
        val app = context.applicationContext
        val run = Runnable { startCapture(app) }
        if (delayMs > 0) main.postDelayed(run, delayMs) else main.post(run)
    }

    /** 面板/胶囊收起之后补一张干净的（此时我们的窗口已经摘掉） */
    fun refreshAfterHide(context: Context) = ensureFresh(context, delayMs = 420L, force = true)

    /**
     * 把自己的快照发给宿主（dev-728）。
     *
     * 宿主（SystemUI）不能跑 su：它拍不到，宿主那边画的大胶囊就永远没有折射。
     * 所以本进程拍成功后往 /data/local/tmp 落一份，再广播给宿主去读；最密 1.2 秒一次。
     */
    private var lastShareAt = 0L
    private var lastHostBroadcastAt = 0L
    private var lastReshareAskAt = 0L

    /**
     * dev-1090：宿主（SystemUI）没有可用帧时向 App 索取当前壁纸帧。
     * 只在宿主进程调用；1.2s 节流，避免每帧 draw 都跨进程喊。
     */
    fun requestReshareIfNeeded(ctx: Context?) {
        val c = ctx ?: return
        if (!GlassStyle.hostProcess) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastReshareAskAt < 1_200L) return
        lastReshareAskAt = now
        IslandBridge.requestGlassShare(c)
    }

    /** dev-1090：App 侧响应宿主索要：把当前壁纸帧立即重推一次（没有帧就重新抓壁纸） */
    fun reshareToHost(ctx: Context) {
        noteContext(ctx)
        lastShareAt = 0L
        lastHostBroadcastAt = 0L
        if (sharp == null) {
            runCatching { ensureFresh(ctx, force = true) }
            return
        }
        shareToHost(ctx)
    }

    /** dev-903：宿主行窗吃不到系统模糊，这里按每帧快照在宿主进程糊一张 1/4 缩略图做中间磨砂层 */
    @Volatile private var hostBlur: Bitmap? = null
    @Volatile private var hostBlurScale: Float = 1f
    @Volatile private var hostBlurAt: Long = 0L
    private var hostBlurBufA: Bitmap? = null
    private var hostBlurBufB: Bitmap? = null
    private val hostBlurPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    /**
     * dev-922：双缓冲的读写锁。
     *
     * publishHostBlur 在后台线程每帧换 A/B 重写；UI 线程按行 draw 时若恰好轮到 UI 正在读的那张
     * 被选作 out，eraseColor(0) 会把画到一半的磨砂图清成透明 —— 屏上就是「中间磨砂偶尔透明/闪烁」。
     * 绘制期间用同一把锁挡住复用写，写完再换 hostBlur。
     */
    private val hostBlurLock = Any()

    fun hostBlurFrame(): Bitmap? = hostBlur
    fun hostBlurScale(): Float = hostBlurScale
    fun hostBlurFresh(maxAgeMs: Long = 1_500L): Boolean {
        val b = hostBlur ?: return false
        val at = hostBlurAt
        return !b.isRecycled && at > 0L && SystemClock.elapsedRealtime() - at <= maxAgeMs
    }

    /** dev-1112 §19.265：磨砂中心层可用的宿主模糊帧；常驻桌面壁纸帧不按 1.5s 老化 */
    fun hostBlurUsable(maxAgeMs: Long = 1_500L): Boolean {
        val b = hostBlur ?: return false
        if (b.isRecycled || hostBlurAt <= 0L) return false
        return wallpaperFrame || SystemClock.elapsedRealtime() - hostBlurAt <= maxAgeMs
    }

    private var hostBlurEnsureAt = 0L

    /**
     * dev-1113 §19.266：切过 磨砂→透明→磨砂 后，透明期间若有新帧到达会把 hostBlur 清掉，
     * 切回磨砂时壁纸帧已是常驻帧不会再 adopt，hostBlur 就永远为空 → QS 全部退回整面。
     * 这里在需要磨砂中心层时用宿主现成的 wallpaper 位图按需重建一次（1s 失败节流）。
     */
    fun ensureHostBlur(ctx: Context?): Boolean {
        if (hostBlurUsable()) return true
        val bmp = bitmap
        if (bmp == null || bmp.isRecycled) return false
        if (!wallpaperFrame && !bitmapUsable()) return false
        val now = SystemClock.elapsedRealtime()
        if (now - hostBlurEnsureAt < 1_000L) return false
        hostBlurEnsureAt = now
        runCatching { publishHostBlur(bmp, scale.coerceAtLeast(0.0001f), ctx) }
        return hostBlurUsable()
    }

    /** 两秒内到过 bitmap 才算可用快照（旧图不能长期当背景，否则就是一层残影） */
    fun bitmapFresh(maxAgeMs: Long = 2_000L): Boolean {
        val b = bitmap ?: return false
        val at = bitmapAt
        return !b.isRecycled && at > 0L && SystemClock.elapsedRealtime() - at <= maxAgeMs
    }

    /**
     * dev-993：给玻璃绘制用的快照可用性。
     * 背景静止时（无障碍事件/帧间比对都没有检测到移动）最后一张干净帧仍然是当前画面，
     * 不应因为系统截屏限流暂时没新帧就 2 秒后丢弃——那会让折射「闪一下就没」。
     * 背景在动时仍只认 2 秒新鲜帧，避免旧帧残影。
     */
    fun bitmapUsable(freshMs: Long = 2_000L, stillMs: Long = 30_000L): Boolean {
        val b = bitmap ?: return false
        val at = bitmapAt
        if (b.isRecycled || at <= 0L) return false
        // dev-1005：桌面壁纸帧常驻；dev-1044：宿主共享的实时帧在无本地条带时按新鲜度使用，
        // 不能因 wallpaperFrame=false 被直接判废。
        // dev-1396 §19.568：壁纸源已经关闭时，不得再把残留/在途壁纸帧当常驻帧放行。
        if (wallpaperFrame) {
            val c = lastCtx
            if (c != null && !GlassStyle.wallpaperSourceEnabled(c)) return false
            return true
        }
        val age = SystemClock.elapsedRealtime() - at
        if (age <= freshMs) return true
        if (!stripFresh(3_000L)) return false
        if (!sceneStill()) return false
        if (lastFrameDesktop) return true
        return age <= stillMs
    }

    /** dev-1005：前景是否桌面只保留诊断/root 路径语义，不再让壁纸帧失效 */
    fun noteDesktopForeground(isHome: Boolean) {
        desktopForeground = isHome
        if (!isHome) {
            lastFrameDesktop = false
        }
    }

    /** dev-1005：换壁纸/旋屏等需要重读壁纸 */
    fun markDesktopDirty() {
        wallpaperDirty = true
    }


    /** dev-926：在锁内用 hostBlur 做边缘折射采样，避免读到后台正在复用的那张图 */
    fun withHostBlurFrame(block: (Bitmap, Float) -> Boolean): Boolean = synchronized(hostBlurLock) {
        val bf = hostBlur ?: return false
        if (bf.isRecycled) return false
        val at = hostBlurAt
        if (at <= 0L || SystemClock.elapsedRealtime() - at > 2_000L) return false
        block(bf, hostBlurScale)
    }

    /** 在锁内取当前 hostBlur 并绘制到 dst，避免 UI 读的 bitmap 被后台复用清空。 */
    fun drawHostBlurFrame(
        canvas: Canvas, sx: Float, sy: Float, dst: RectF, paint: Paint
    ): Boolean = synchronized(hostBlurLock) {
        val bf = hostBlur ?: return false
        if (bf.isRecycled) return false
        val bs = hostBlurScale
        val bsl = (sx * bs).toInt().coerceIn(0, bf.width - 1)
        val bst = (sy * bs).toInt().coerceIn(0, bf.height - 1)
        val bsr = ((sx + dst.width()) * bs).toInt().coerceIn(bsl + 1, bf.width)
        val bsb = ((sy + dst.height()) * bs).toInt().coerceIn(bst + 1, bf.height)
        canvas.drawBitmap(bf, Rect(bsl, bst, bsr, bsb), dst, paint)
        true
    }

    private fun publishHostBlur(src: Bitmap, scaleF: Float, ctx: Context?) {
        val app = ctx?.applicationContext ?: ctx ?: return
        val enabled = runCatching { GlassStyle.enabled(app) }.getOrDefault(false)
        if (!enabled) {
            synchronized(hostBlurLock) { hostBlur = null; hostBlurAt = 0L }
            return
        }
        val sw = src.width; val sh = src.height
        if (sw < 32 || sh < 32 || sw <= 0 || sh <= 0) return
        val bw = (sw / 4).coerceAtLeast(8)
        val bh = (sh * bw / sw).coerceAtLeast(8)
        synchronized(hostBlurLock) {
            var a = hostBlurBufA; var b = hostBlurBufB
            if (a == null || a.isRecycled || a.width != bw || a.height != bh) {
                a = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888); hostBlurBufA = a
            }
            if (b == null || b.isRecycled || b.width != bw || b.height != bh) {
                b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888); hostBlurBufB = b
            }
            val out = if (hostBlur === a) b else a
            runCatching {
                // dev-912：复用缓冲必须先清空；条带万一全透明，不清空会把上一帧旧模糊图永远留在屏上
                out.eraseColor(0)
                val cv = Canvas(out)
                cv.drawBitmap(src, null, Rect(0, 0, bw, bh), hostBlurPaint)
                // dev-1343 §19.514：先抹掉源帧顶部状态栏暗带再糊。临时状态栏是 0..sbH 的全宽暗带，
                // 直接盒式模糊会把暗带边缘往状态栏下方多糊出约一个模糊半径，正好在胶囊上部
                // （状态栏底 + 半径 ≈ y156）形成一条深色带/水平界线。用状态栏下第一行画面延伸覆盖暗带。
                val sbPx = runCatching {
                    val res = app.resources
                    val id = res.getIdentifier("status_bar_height", "dimen", "android")
                    if (id > 0) res.getDimensionPixelSize(id) else 0
                }.getOrDefault(0)
                if (sbPx > 0 && sbPx < sh / 3) {
                    val cutBw = (sbPx * bw / sw).coerceIn(1, bh - 1)
                    val cutY = sbPx.coerceIn(0, sh - 1)
                    cv.drawBitmap(src, Rect(0, cutY, sw, cutY + 1), Rect(0, 0, bw, cutBw), hostBlurPaint)
                }
                val dm = app.resources.displayMetrics
                val radiusDp = runCatching { GlassStyle.radiusDp(app) }.getOrDefault(GlassStyle.DEFAULT_RADIUS_DP)
                val r = (radiusDp * dm.density * bw / dm.widthPixels.coerceAtLeast(1))
                    .toInt().coerceIn(2, 18)
                SeparableBlur.blurInto(out, r, out)
                hostBlurScale = scaleF * bw.toFloat() / sw
                hostBlurAt = SystemClock.elapsedRealtime()
                hostBlur = out
            }.onFailure { Log.d(TAG, "host blur failed: ${it.message}") }
        }
    }

    /**
     * dev-899：低延时帧通道。
     * 原来 1.2 秒才推一张（约 0.8fps），注入行玻璃慢半拍。
     * 现在直连可用时按 90ms 节拍（~11fps）走 HostBigDirect 单路推送，不再每帧同时广播；
     * 只有直连没有任何 sink 时才退回广播，且仍限 1.2 秒一次防止广播排队。
     */
    private fun shareToHost(context: Context) {
        val sharpBmp = sharp ?: return
        if (!runCatching { GlassStyle.lensOn(context) }.getOrDefault(false)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastShareAt < 90L) return
        lastShareAt = now
        runCatching {
            val enc = encodeHostJpeg(sharpBmp) ?: return
            val shareScale = scale * enc.scaleMul
            // dev-1117 §19.270：原尺寸 JPEG 动辄 600KB+，不能直接塞 Messenger/广播
            // （Binder 事务缓冲被写满 -28，AMS 杀 SystemUI -> LSPosed 安全模式）。
            // 写进 cacheDir 临时文件后只传只读 fd，宿主解码完关闭；文件随即 unlink，
            // fd 仍指向原 inode，不占缓存目录，也避免多个帧互相覆盖。
            val tmp = File(context.cacheDir, "bc-glass-share-${SystemClock.elapsedRealtimeNanos()}.jpg")
            var fd: ParcelFileDescriptor? = null
            try {
                tmp.outputStream().use { it.write(enc.bytes) }
                fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                runCatching { tmp.delete() }
                val direct = runCatching {
                    HostBigDirect.pushGlass(fd, enc.w, enc.h, shareScale, originX, originY)
                }.getOrDefault(false)
                lastShareDiag = "${enc.w}x${enc.h} q=${enc.q} 缩=${"%.2f".format(enc.scaleMul)} 字节=${enc.bytes.size} " +
                    (if (direct) "直连FD" else "广播FD")
                if (!direct && now - lastHostBroadcastAt >= 1_200L) {
                    lastHostBroadcastAt = now
                    IslandBridge.glassShared(context, fd, shareScale, originX, originY)
                }
            } finally {
                runCatching { fd?.close() }
                runCatching { if (tmp.exists()) tmp.delete() }
            }
        }.onFailure { Log.d(TAG, "share failed: ${it.message}") }
    }

    private class HostJpeg(val bytes: ByteArray, val w: Int, val h: Int, val scaleMul: Float, val q: Int)

    /**
     * dev-1115 §19.268：壁纸帧按原尺寸保存后，大图 JPEG 可能超过 Binder 1MB 限制被静默丢弃。
     * 先逐档降 JPEG 质量，仍过大再等比缩小并同步 scaleMul（宿主换算 scale 时乘回去）。
     */
    private fun encodeHostJpeg(src: Bitmap): HostJpeg? {
        val limit = 700_000
        for (q in intArrayOf(82, 72, 62, 52, 44)) {
            val bos = java.io.ByteArrayOutputStream()
            src.compress(Bitmap.CompressFormat.JPEG, q, bos)
            val b = bos.toByteArray()
            if (b.size <= limit) return HostJpeg(b, src.width, src.height, 1f, q)
        }
        var f = 0.75f
        while (f >= 0.3f) {
            val nw = (src.width * f).toInt().coerceAtLeast(64)
            val nh = (src.height * f).toInt().coerceAtLeast(64)
            val small = runCatching { Bitmap.createScaledBitmap(src, nw, nh, true) }.getOrNull() ?: return null
            try {
                for (q in intArrayOf(72, 60, 50, 42)) {
                    val bos = java.io.ByteArrayOutputStream()
                    small.compress(Bitmap.CompressFormat.JPEG, q, bos)
                    val b = bos.toByteArray()
                    if (b.size <= limit) return HostJpeg(b, nw, nh, f, q)
                }
            } finally {
                if (small !== src) runCatching { small.recycle() }
            }
            f -= 0.15f
        }
        return null
    }

    /** 收到字节（兼容旧广播）：解出来当自己的快照用（调用方负责切后台线程） */
    fun adoptBitmapBytes(
        data: ByteArray, scaleF: Float, ox: Int = 0, oy: Int = 0, ctx: Context? = null
    ) {
        runCatching {
            val bmp = BitmapFactory.decodeByteArray(data, 0, data.size) ?: return
            adoptDecodedBitmap(bmp, scaleF, ox, oy, ctx)
        }
    }

    /** dev-1117 §19.270：宿主从只读 fd 解出 App 传来的原尺寸壁纸帧；fd 由本方法负责关闭 */
    fun adoptBitmapFd(
        fd: ParcelFileDescriptor, scaleF: Float, ox: Int = 0, oy: Int = 0, ctx: Context? = null
    ): Boolean {
        try {
            val bmp = runCatching { BitmapFactory.decodeFileDescriptor(fd.fileDescriptor) }.getOrNull()
                ?: return false
            adoptDecodedBitmap(bmp, scaleF, ox, oy, ctx)
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            runCatching { fd.close() }
        }
    }

    private fun adoptDecodedBitmap(
        bmp: Bitmap, scaleF: Float, ox: Int, oy: Int, ctx: Context?
    ) {
        sharp = bmp
        bitmap = bmp
        scale = if (scaleF > 0f) scaleF else 1f
        originX = ox
        originY = oy
        wallpaperFrame = ctx != null && GlassStyle.wallpaperSourceEnabled(ctx)
        cleanFrame = wallpaperFrame
        val nowAt = SystemClock.elapsedRealtime()
        capturedAt = nowAt
        bitmapAt = nowAt
        lastFail = ""
        unavailable = false
        if (ctx != null) runCatching { publishHostBlur(bmp, scale, ctx) }
        main.post { notifyViews(); fireReady() }
    }

    /**
     * 宿主侧收图：读 App 落下的那张，当成自己的快照用。
     * 解码放后台线程（480 宽 PNG 在主线程解会掉帧），并节流 800ms。
     */
    private var adoptAt = 0L

    fun adoptShared(path: String, scaleF: Float, ox: Int = 0, oy: Int = 0, ctx: Context? = null) {
        val now = SystemClock.elapsedRealtime()
        if (now - adoptAt < 800L) return
        adoptAt = now
        Thread {
            runCatching {
                val f = File(path)
                if (!f.exists() || f.length() < 1024) return@runCatching
                val bmp = BitmapFactory.decodeFile(path) ?: return@runCatching
                sharp = bmp
                bitmap = bmp
                scale = if (scaleF > 0f) scaleF else 1f
                originX = ox
                originY = oy
                wallpaperFrame = ctx != null && GlassStyle.wallpaperSourceEnabled(ctx)
                cleanFrame = wallpaperFrame
                val nowAt = SystemClock.elapsedRealtime()
                capturedAt = nowAt
                bitmapAt = nowAt
                lastFail = ""
                unavailable = false
                if (ctx != null) runCatching { publishHostBlur(bmp, scale, ctx) }
                main.post { notifyViews(); fireReady() }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 面板在屏期间的「实时」补拍（仅在没开 MediaProjection 时才有意义）。
     *
     * 抓拍时先把我们自己那些窗的屏幕矩形抹掉（见 [punchOut]），否则每张快照都会把
     * 上一帧的胶囊拍进去，玻璃里出现自己的鬼影。
     */
    fun startLive(context: Context) {
        // dev-873：不再挂「在屏密补拍」定时器。
        // 旧定时器每 650ms/2.5s 调 ensureFresh(force=true)，而 ensureFresh 每次都
        // wakeFrames(1500) 并直接 requestShot() —— dev-871「背景静止不截屏」被这条循环
        // 完全绕过：静止也一直拍帧；每帧还重新通知重绘并参与 motion 判定，
        // 胶囊边缘折射反复开关（看起来一直闪）。现在只保留：
        // · 胶囊出现/内容刷新时 ensureFresh 唤醒 1.5s；
        // · 无障碍事件唤醒 900ms；
        // · 帧间签名确实在变时自动续期。
        lastCtx = context.applicationContext ?: context
    }

    fun stopLive() {
        live?.let { main.removeCallbacks(it) }
        live = null
        liveTicks = 0
    }

    /** 抓拍前把每个材质 View 的屏幕矩形收下来（必须在主线程） */
    /**
     * dev-824：把矩形收集切到主线程再返回结果。
     *
     * 已经在主线程就直接算，省一次切换；否则 post 过去等结果。
     * 超时返回空列表 —— 宁可这一帧不抹，也不要拿错坐标抹一块无关的地方。
     */
    /** dev-885：供截图调用方在发起截屏前同步取一份当前自身矩形 */
    fun captureObscurerRects(): List<Rect> = runCatching { collectRectsOnMain(300L) }.getOrDefault(emptyList())

    private fun collectRectsOnMain(timeoutMs: Long = 600L): List<Rect> {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return runCatching { obscurerRects() }.getOrDefault(emptyList())
        }
        val holder = arrayOfNulls<List<Rect>>(1)
        val latch = java.util.concurrent.CountDownLatch(1)
        val posted = main.post {
            holder[0] = runCatching { obscurerRects() }.getOrDefault(emptyList())
            latch.countDown()
        }
        if (!posted) return emptyList()
        runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return holder[0] ?: emptyList()
    }

    /** 诊断用：当前这一帧会抹掉哪些矩形 */
    fun rectsDiag(): String {
        val r = runCatching { collectRectsOnMain(300L) }.getOrDefault(emptyList())
        if (r.isEmpty()) return "抹除矩形=0（这一帧等于没抹，快照里会带自己）"
        val head = r.take(5).joinToString(" ") { "(${it.left},${it.top},${it.right},${it.bottom})" }
        return "抹除矩形=${r.size}个 $head"
    }

    private fun obscurerRects(): List<Rect> {
        val out = ArrayList<Rect>(selfRectsSize() + extraRects.size + 8)
        // dev-875：不再用 registered View 的 getLocationOnScreen 当抹除矩形 —— overlay
        // 窗口里它返回的不是真实屏幕坐标（实测 536,211），每帧会多抹错位的一大块。
        // 自绘玻璃由 GlassPillDrawable.draw 用准确坐标登记 selfRects；宿主行等无绘制的
        // 窗仍走 extraRects / 无障碍窗口表 capsuleRects。
        synchronized(viewsLock) { views.removeAll { it.get() == null } }
        out.addAll(extraRects)
        out.addAll(collectSelfRects())
        synchronized(fixedLock) { out.addAll(fixedSelf.values) }
        // 注入行的窗在别的进程，App 这边没有它的 View；靠无障碍窗口表把它们也抹掉，
        // 否则每枚胶囊的玻璃都会把旁边那枚透进来（「邻行穿透」）。
        runCatching { out.addAll(LiveWindowA11yService.capsuleRects) }
        return out
    }

    /**
     * 把「自己」从快照里抹掉。
     *
     * dev-732：原来是「左右两侧插值铺满整行」，渐变壁纸上一拉就是一条横纹，看着像鬼影。
     * 改成取矩形**四周 1px 边框的均值**平铺 —— 纯色/渐变背景下基本看不出补过，
     * 也不再有方向性的条纹。
     */
    private fun punchOut(small: Bitmap, rects: List<Rect>, s: Float, ox: Int = 0, oy: Int = 0) {
        if (rects.isEmpty()) return
        val w = small.width
        val h = small.height
        if (w <= 2 || h <= 2) return
        // dev-822：这块也是每帧 10MB。固定矩形一登记，punchOut 就每帧都跑，
        // 不复用的话 Java 堆会一路涨到 70MB+，GC 频繁到把主线程拖住。
        val n = w * h
        var px = punchBuf
        if (px == null || px.size != n) {
            px = IntArray(n)
            punchBuf = px
        }
        small.getPixels(px, 0, w, 0, 0, w, h)
        var touched = false
        // 外扩只留抗锯齿/描边一两像素（dev-875 从 24px 收到 3px）：
        // 边缘折射带正是向外采样胶囊紧邻的一圈背景，抹太宽会把折射源涂成扁平均值，
        // 快照一刷新边缘折射就闪一下。
        val padPx = (3f * s).toInt().coerceIn(1, 4)
        // dev-828：先把所有矩形换算到快照坐标、丢掉完全在屏幕外的（收起动画会把窗推到 -980）
        val boxes = ArrayList<Rect>(rects.size)
        for (r in rects) {
            // 收起动画会把窗口推到 -980，这种矩形整块在屏外，抹了等于往左上角糊一块
            if (((r.right - ox) * s) <= 0f || ((r.bottom - oy) * s) <= 0f) continue
            val l = (((r.left - ox) * s).toInt() - padPx).coerceIn(1, w - 2)
            val t = (((r.top - oy) * s).toInt() - padPx).coerceIn(1, h - 2)
            val rr = (((r.right - ox) * s).toInt() + padPx).coerceIn(l + 2, w - 1)
            val bb = (((r.bottom - oy) * s).toInt() + padPx).coerceIn(t + 2, h - 1)
            if (rr - l < 2 || bb - t < 2) continue
            boxes.add(Rect(l, t, rr, bb))
        }
        if (boxes.isEmpty()) return
        // 整组的外包围盒：取色一律从它外面取。
        // 从每行自己的边取会吃到上下相邻那一行（行距只有 16px），
        // 邻居的文字就被填进来 —— 玻璃里看到的就是「自己折射自己」的重影。
        var gl = Int.MAX_VALUE
        var gt = Int.MAX_VALUE
        var gr = -1
        var gb = -1
        for (b in boxes) {
            if (b.left < gl) gl = b.left
            if (b.top < gt) gt = b.top
            if (b.right > gr) gr = b.right
            if (b.bottom > gb) gb = b.bottom
        }
        // dev-868：抹除改成「外包围盒四周 1px 边框均值平铺」。
        // 之前是从边框做镜像反射填充：边界附近的设置页文字被上下/左右镜像复制进胶囊矩形，
        // 玻璃采样到这块快照时，胶囊里就出现「倒着的字」——用户截图里那种假折射。
        // 均值平铺不会复制任何字形，磨砂盖住后基本看不出补丁。
        for (b in boxes) {
            touched = true
            var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
            fun acc(x: Int, y: Int) {
                val c = px[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
                sr += (c ushr 16 and 255); sg += (c ushr 8 and 255); sb += (c and 255); n++
            }
            for (x in b.left until b.right) {
                acc(x, b.top - 1); acc(x, b.bottom)
            }
            for (y in b.top until b.bottom) {
                acc(b.left - 1, y); acc(b.right, y)
            }
            if (n <= 0) continue
            val fill = (0xFF shl 24) or (((sr / n).toInt() and 255) shl 16) or
                (((sg / n).toInt() and 255) shl 8) or ((sb / n).toInt() and 255)
            for (y in b.top until b.bottom) {
                val row = y * w
                for (x in b.left until b.right) px[row + x] = fill
            }
        }
        if (touched) small.setPixels(px, 0, w, 0, 0, w, h)
    }

    /**
     * 拍一张整屏：`screencap -p` 落盘到应用私有目录，读回成 Bitmap。
     * 只在没开 MediaProjection 时兜底用。
     */
    private fun startCapture(context: Context) {
        if (capturing) return
        if (GlassStyle.hostProcess) { lastFail = "宿主进程不抓图（等 App 推送）"; return }
        capturing = true
        // 矩形要在主线程、抓拍之前取：抓到的这一帧就是这些窗所在的位置
        val rects = obscurerRects()
        Thread {
            var shot: Bitmap? = null
            runCatching {
                val file = File(context.cacheDir, "glass_snapshot.png")
                runCatching { file.delete() }
                val uid = context.applicationInfo.uid
                RootShell.run(
                    "screencap -p '${file.absolutePath}' >/dev/null 2>&1; " +
                        "chown $uid:$uid '${file.absolutePath}' 2>/dev/null; " +
                        "chmod 600 '${file.absolutePath}' 2>/dev/null; " +
                        "restorecon -F '${file.absolutePath}' 2>/dev/null; echo __DONE",
                    15_000L
                )
                if (file.exists() && file.length() > 1024) {
                    shot = BitmapFactory.decodeFile(file.absolutePath)
                }
                if (shot == null) {
                    // 兜底：/data/local/tmp 再拷一份（部分 su 不允许直接写 app 私有目录）
                    val alt = "/data/local/tmp/bc_glass.png"
                    RootShell.run(
                        "screencap -p $alt >/dev/null 2>&1; " +
                            "cp $alt '${file.absolutePath}' 2>/dev/null; " +
                            "chmod 666 '${file.absolutePath}' 2>/dev/null",
                        15_000L
                    )
                    if (file.exists() && file.length() > 1024) {
                        shot = BitmapFactory.decodeFile(file.absolutePath)
                    }
                }
            }.onFailure { Log.d(TAG, "snapshot failed: ${it.message}") }

            val src = shot
            if (src == null) {
                Log.d(TAG, "snapshot unavailable (no root / screencap failed)")
                lastFail = "screencap 空(可能没授权/被占用)"
                unavailable = true
                failUntil = SystemClock.elapsedRealtime() + FAIL_BACKOFF_MS
                capturing = false
                return@Thread
            }
            runCatching {
                if (finish(src, context, rects)) {
                    unavailable = false
                    lastFail = ""
                    main.post { notifyViews(); fireReady() }
                    shareToHost(context)
                }
            }.onFailure {
                lastFail = "处理失败:${it.message}"
                Log.d(TAG, "snapshot blur failed: ${it.message}")
            }
            capturing = false
        }.apply { isDaemon = true }.start()
    }

    /** 收尾：缩放 → 抹掉自己 → Stack Blur → 发布；两张图都是「全屏宽、从屏幕顶往下」，取样坐标系一致 */
    private fun finish(
        src: Bitmap,
        context: Context,
        rects: List<Rect>,
        ox: Int = 0,
        oy: Int = 0,
        recycleSrc: Boolean = true,
        coverW: Int = 0,
        cleanFrame: Boolean = false,
        homeLayer: Boolean = false,
        saveHomeBase: Boolean = false,
        homeSeedSeq: Long = -1L,
        desktopFrame: Boolean = false,
        nativeWallpaper: Boolean = false,
        lockScreenMode: Boolean = false
    ): Boolean {
        // dev-1396 §19.568：壁纸源关闭瞬间，在途的壁纸读取/模糊尚未完成也不得发布
        if (desktopFrame && !GlassStyle.wallpaperSourceEnabled(context)) {
            if (recycleSrc) runCatching { src.recycle() }
            return false
        }
        val srcW = src.width
        if (srcW <= 1) return false
        // dev-1115 §19.268：壁纸帧保留源像素尺寸（不强制缩到 1080 宽），由 origin/coverW 映射回屏幕坐标
        val w = if (nativeWallpaper) srcW else TARGET_WIDTH
        val h = if (nativeWallpaper) src.height else (src.height.toFloat() * w / srcW).toInt().coerceAtLeast(1)
        val scaleF = w.toFloat() / srcW
        // dev-820：sharp / bitmap 改成固定缓冲复用。
        // 原来每帧要新建一张 10MB 的缩放图 + 一张 10MB 的模糊图，旧的只能等 GC；
        // 而 Bitmap 像素在 native 堆，Java 堆几乎不涨，GC 根本不会被触发 ——
        // 8.8fps 下一分钟能堆出几十上百 MB，系统 lmkkiller 直接 SIGKILL，连 crash 文件都不留。
        // dev-877：GPU 采样的是已发布的 sharp；抓帧线程如果原地覆写同一张，
        // RenderThread 会在写入过程中读到半成品/尚未 punchOut 的帧（胶囊里的颜色一会深一会浅、
        // 边缘折射闪烁）。这里固定写「不是当前已发布那张」的另一张缓冲，写完再整体换指针。
        val published = sharp
        val primary = if (sharpBuf != null && sharpBuf !== published) sharpBuf else sharpBufAlt
        val sharpDst = ensureBuf(primary, w, h)
        if (sharpDst === sharpBuf) { /* 已是主缓冲 */ } else if (sharpDst === sharpBufAlt) { /* 已是副缓冲 */ } else if (sharpBuf == null || sharpBuf === published) {
            sharpBufAlt = sharpBuf
            sharpBuf = sharpDst
        } else {
            sharpBuf = sharpDst
        }
        // dev-890：先清空，再画源图（桌面窗层带透明壁纸区时不会残留上一帧缓冲像素）。
        runCatching {
            sharpDst.eraseColor(0)
            val cv = Canvas(sharpDst)
            val bp = Paint(Paint.FILTER_BITMAP_FLAG)
            // 桌面窗层（takeScreenshotOfWindow）若只含图标/文字层，先铺整屏底图补壁纸，
            // 再把当前桌面窗层叠上去：时钟/文字位置永远是这一帧的，绝不含我们的胶囊。
            if (homeLayer) {
                val base = homeBase
                if (base != null && !base.isRecycled) {
                    val dmW = context.resources.displayMetrics.widthPixels.coerceAtLeast(1)
                    val sx = base.width.toFloat() / dmW
                    val coverWpx = if (coverW > 0) coverW else dmW
                    val coverHpx = src.height.toFloat() * coverWpx / src.width.coerceAtLeast(1)
                    val bl = (ox * sx).coerceIn(0f, base.width.toFloat())
                    val bt = (oy * sx).coerceIn(0f, base.height.toFloat())
                    val br = ((ox + coverWpx) * sx).coerceIn(bl + 1f, base.width.toFloat())
                    val bb = ((oy + coverHpx) * sx).coerceIn(bt + 1f, base.height.toFloat())
                    cv.drawBitmap(base, Rect(bl.toInt(), bt.toInt(), br.toInt().coerceAtLeast(bl.toInt() + 1), bb.toInt().coerceAtLeast(bt.toInt() + 1)), RectF(0f, 0f, w.toFloat(), h.toFloat()), bp)
                }
            }
            cv.drawBitmap(src, null, Rect(0, 0, w, h), bp)
        }
        val usedHomeBase = homeLayer && homeBase != null && !homeBase!!.isRecycled
        if (recycleSrc) runCatching { src.recycle() }
        punchOut(sharpDst, rects, scaleF, ox, oy)
        // dev-1396 §19.568：模糊/拷贝期间若用户已关闭壁纸源，丢弃这张在途壁纸帧（不写底图、不发布）
        if (desktopFrame && !GlassStyle.wallpaperSourceEnabled(context)) return false
        // 桌面整屏帧抹完后存成壁纸底图。dev-894：除了停稳 ≥320ms，还必须核对
        // 「请求截屏前记下的 capsuleMoveSeq」与此刻完全一致 —— 无障碍截屏回调是异步的，
        // 请求后胶囊只要动过（哪怕只动了几十像素），punchOut 用的旧矩形就和画面里
        // 胶囊的新位置错位，旧胶囊的图标/文字会被永久写进 homeBase，之后每帧桌面窗层
        // 又盖在底图上，玻璃边缘就一直在「留存刚才的桌面快照」。序号不一致就丢弃这张底图，
        // 等下一拍稳定帧重拍。
        val seqOk = homeSeedSeq < 0L || homeSeedSeq == capsuleMoveSeq
        val settledNow = homeMotionSettled()
        val savedBase = saveHomeBase && settledNow && seqOk && rects.isNotEmpty()
        if (savedBase) {
            runCatching {
                val old = homeBase
                homeBase = sharpDst.copy(Bitmap.Config.ARGB_8888, false)
                if (old != null && old !== homeBase) old.recycle()
                homeSavedSeq = capsuleMoveSeq
            }
        }
        // dev-858：抹完自己再比帧，胶囊矩形区域的变化不算「背景在动」
        // dev-873：采样时跳过抹除矩形本身，避免补丁色与真背景差被误判成画面运动
        runCatching { noteSceneMotion(sharpDst, rects, scaleF, ox, oy) }
        // 模糊强度跟着设置里的「模糊半径」走：把 dp 折算到缩略图坐标系
        val screenW = context.resources.displayMetrics.widthPixels
        val density = context.resources.displayMetrics.density
        val scaleGuess = if (coverW > 0) w.toFloat() / coverW else w.toFloat() / srcW
        val radiusPx = (GlassStyle.radiusDp(context) * density * scaleGuess)
            .toInt().coerceIn(4, 160)
        val blurDst = ensureBuf(blurBuf, w, h).also { blurBuf = it }
        val blurred = SeparableBlur.blurInto(sharpDst, radiusPx, blurDst)
        // 两处缓冲都写完整后再一起发布
        sharp = sharpDst
        bitmap = blurred
        bitmapAt = SystemClock.elapsedRealtime()
        // 采样比是「快照像素 / 源图像素」；整屏时源图宽=屏宽，和旧口径等价
        // dev-862：scale 是「快照像素 / 屏幕像素」。源图是系统窗口截图时可能被降采样
        //（实际宽度 srcW 小于它覆盖的窗口屏幕宽 coverW）—— 再缩放回 1080 后，
        // 它覆盖的仍是 coverW 个屏幕像素。按 srcW 算会得出 >1 的倍率，采样点整体
        // 被放大到几倍远的地方（胶囊里出现几百像素外的图标）。优先用 coverW。
        lastSrcW = srcW
        scale = if (coverW > 0) w.toFloat() / coverW else w.toFloat() / srcW
        originX = ox
        originY = oy
        this.cleanFrame = cleanFrame || usedHomeBase || desktopFrame
        // dev-1005：壁纸帧常驻全场景；桌面截图/底图只给 root 路径保留旧标记
        wallpaperFrame = desktopFrame
        if (wallpaperFrame) {
            wallpaperDirty = false
            wallpaperFailUntil = 0L
            lastFrameDesktop = true
        } else {
            lastFrameDesktop = (saveHomeBase || homeLayer) && desktopForeground
        }
        epoch++
        capturedAt = SystemClock.elapsedRealtime()
        lastFinishDiag = "源=" + srcW + "x" + src.height + " 模=" + (if (desktopFrame) "桌壁" else if (homeLayer) "桌窗" else if (cleanFrame) "窗" else "整屏") +
            (if (nativeWallpaper) " 原生=是" else "") + (if (lockScreenMode) "/锁壁" else "") +
            " 用底=" + (if (usedHomeBase) "是" else "否") + " 存底=" + (if (savedBase) "是" else "否") +
            " 稳=" + settledNow + " 序=" + seqOk + " 抹=" + rects.size
        return true
    }

    /** 拿一块能用的固定缓冲：尺寸对得上就复用，否则新建（旧的那块交给 GC，尺寸变化很少发生） */
    private fun ensureBuf(buf: Bitmap?, w: Int, h: Int): Bitmap {
        if (buf != null && !buf.isRecycled && buf.width == w && buf.height == h) return buf
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    /** dev-1387 §19.558：面板退出时按选择器补一次失效（不经过条带过滤，用于通知卡等被延迟宿主）。 */
    fun invalidateRegisteredViews(selector: ((View) -> Boolean)? = null) {
        val work = Runnable {
            val snapshot = synchronized(viewsLock) {
                views.removeAll { it.get() == null }
                views.mapNotNull { it.get() }
            }
            snapshot.forEach { v ->
                runCatching {
                    if (v.isShown && (selector == null || selector(v))) v.invalidate()
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) work.run() else main.post(work)
    }

    private fun notifyViews(stripFrame: Boolean = false) {
        if (stripFrame) stripNotifyFrames.incrementAndGet()
        // dev-1041 §19.205：先锁内取快照，再锁外 invalidate，避免重入 register/后台清理导致越界
        val snapshot = synchronized(viewsLock) {
            views.removeAll { it.get() == null }
            views.mapNotNull { it.get() }
        }
        val filter = if (stripFrame) stripViewInvalidateFilter else null
        var skippedInFrame = false
        snapshot.forEach { v ->
            runCatching {
                if (!v.isShown) return@runCatching
                if (filter != null && !filter(v)) {
                    stripNotifySkippedViews.incrementAndGet()
                    skippedInFrame = true
                    return@runCatching
                }
                v.invalidate()
            }
        }
        if (skippedInFrame) stripNotifySkippedFrames.incrementAndGet()
    }
}