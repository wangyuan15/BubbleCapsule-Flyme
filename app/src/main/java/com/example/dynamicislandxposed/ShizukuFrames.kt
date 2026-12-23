package com.example.dynamicislandxposed

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Debug
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import rikka.shizuku.Shizuku
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shizuku 抓帧：借 shell 身份抓屏，**不经无障碍**。
 *
 * 为什么：无障碍的 `takeScreenshot` 被系统节流到 333ms（3fps），
 * 玻璃要跟着背景走，3fps 一眼就能看出滞后。Shizuku 的 UserService
 * 跑在 shell uid（2000）里，没有那条节流。
 *
 * 13.1.5 的公开 API 里没有 `newProcess`，所以只能走 UserService：
 * 服务端 [GlassCaptureService] 被打包进本 APK，由 Shizuku 在 shell 进程加载。
 */
object ShizukuFrames {

    @Volatile
    var alive = false
        private set

    @Volatile
    var granted = false
        private set

    @Volatile
    var lastNote = "未初始化"
        private set

    @Volatile
    var lastCostMs = -1L
        private set

    @Volatile
    var okCount = 0
        private set

    @Volatile
    var failCount = 0
        private set

    @Volatile
    var serviceUid = -1
        private set

    const val REQUEST_CODE = 0x5A1

    /** UserService 是否已经连上（连上就能抓帧了） */
    val connected: Boolean get() = remote != null

    private var inited = false
    private var args: Shizuku.UserServiceArgs? = null
    private var remote: IGlassCapture? = null
    private var binding = false

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
            binding = false
            remote = IGlassCapture.Stub.asInterface(b)
            serviceUid = runCatching { remote?.uid() }.getOrNull() ?: -1
            lastNote = "UserService 已连 uid=$serviceUid"
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binding = false
            remote = null
            serviceUid = -1
            lastNote = "UserService 断开"
        }
    }

    fun init(ctx: Context) {
        if (inited) return
        inited = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky {
                alive = true
                refreshPermission()
            }
            Shizuku.addBinderDeadListener {
                alive = false
                granted = false
                remote = null
                binding = false
                lastNote = "binder 断开"
            }
            Shizuku.addRequestPermissionResultListener { code, result ->
                onRequestResult(code, result)
            }
            if (Shizuku.pingBinder()) {
                alive = true
                refreshPermission()
            } else {
                lastNote = "Shizuku 没在跑（用 adb 启动一次）"
            }
        }.onFailure {
            lastNote = "初始化失败：${it.javaClass.simpleName} ${it.message}"
        }
    }

    fun refreshPermission() {
        granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        lastNote = if (granted) "已授权" else "未授权（点一下请求）"
    }

    fun request(activity: Activity) {
        // binder 不在时后面每个调用都会抛 IllegalStateException，先判一次，给出人话提示
        if (!alive && !runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
            lastNote = "Shizuku 没把 binder 送到本 App（检查是否声明 API_V23 权限，或重启本 App）"
            return
        }
        alive = true
        runCatching {
            if (Shizuku.isPreV11()) {
                lastNote = "Shizuku 版本太老（需 v11+）"
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refreshPermission()
                lastNote = "已授权，正在连 UserService"
                bindService(activity)
                return
            }
            Shizuku.requestPermission(REQUEST_CODE)
            lastNote = "已发起授权请求，等弹框"
        }.onFailure { lastNote = "请求失败：${it.javaClass.simpleName} ${it.message}" }
    }

    fun onRequestResult(requestCode: Int, grantResult: Int) {
        if (requestCode != REQUEST_CODE) return
        refreshPermission()
        lastNote = if (grantResult == PackageManager.PERMISSION_GRANTED) "已授权" else "被拒绝"
    }

    /** 连 UserService；没授权 / 没 binder 时什么都不做 */
    fun bindService(ctx: Context) {
        if (!alive || !granted) return
        if (remote != null || binding) return
        val comp = ComponentName(ctx.packageName, GlassCaptureService::class.java.name)
        val a = Shizuku.UserServiceArgs(comp)
            .daemon(false)
            .processNameSuffix("glass")
            .debuggable(false)
            // dev-847：AIDL 加了 exec，接口变了必须升版本，Shizuku 才会重载新服务
            .version(3)
        args = a
        binding = true
        runCatching { Shizuku.bindUserService(a, conn) }
            .onFailure {
                binding = false
                lastNote = "bind 失败：${it.javaClass.simpleName} ${it.message}"
            }
    }

    /**
     * 抓一帧整屏。失败返回 null。
     *
     * dev-820：读完像素的 ByteArray 复用同一块。
     * 1080×2400 一张就是 10MB，8.8fps 下每秒要 new 掉 88MB，
     * 全进了 GC 的年轻代而不是 native 堆，结果就是主线程被 GC 反复打断、拖动时卡死。
     * 尺寸不变就一直用同一块。
     */
    private var reuseBuf: ByteArray? = null

    /** dev-857：复用位图（配合 reuseSrc=true，发布完不回收，下一帧继续往里写） */
    private var reuseBitmap: Bitmap? = null

    /** dev-833：抓帧不用了，这块 10MB 的复用缓冲也没必要一直攥着 */
    fun dropBuf() {
        reuseBuf = null
        runCatching { reuseBitmap?.recycle() }
        reuseBitmap = null
    }

    @Synchronized
    fun grab(): Bitmap? {
        if (!alive) {
            lastNote = "Shizuku 没在跑"
            return null
        }
        if (!granted) {
            lastNote = "没授权"
            return null
        }
        val s = remote
        if (s == null) {
            lastNote = "UserService 没连上"
            return null
        }
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val pfd = s.grab()
            if (pfd == null) {
                failCount++
                lastNote = "服务端返回空"
                return null
            }
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                val header = ByteArray(12)
                if (!readFully(input, header, 12)) {
                    failCount++
                    lastNote = "读不到帧头"
                    return null
                }
                val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val w = bb.int
                val h = bb.int
                bb.int
                if (w <= 0 || h <= 0) {
                    failCount++
                    lastNote = "帧尺寸非法 ${w}x$h"
                    return null
                }
                val need = w * h * 4
                var buf = reuseBuf
                if (buf == null || buf.size != need) {
                    buf = ByteArray(need)
                    reuseBuf = buf
                }
                if (!readFully(input, buf, buf.size)) {
                    failCount++
                    lastNote = "读帧数据不完整"
                    return null
                }
                // dev-857：位图也复用（和 reuseBuf 一样，尺寸不变就一直用同一块），
                // 否则 1080x2400 一张 10MB 每帧 new 一次，联合喂帧时 GC 压力翻倍
                var bmp = reuseBitmap
                if (bmp == null || bmp.width != w || bmp.height != h || bmp.isRecycled) {
                    runCatching { bmp?.recycle() }
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    reuseBitmap = bmp
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(buf))
                lastCostMs = SystemClock.elapsedRealtime() - t0
                okCount++
                lastNote = "正常 ${lastCostMs}ms ${w}x$h"
                bmp
            }
        } catch (t: Throwable) {
            failCount++
            lastNote = "抓帧异常：${t.javaClass.simpleName} ${t.message}"
            null
        }
    }

    /**
     * dev-847：借 shell 身份跑一条查询命令（「抓系统日志」按钮用）。
     * 没运行 / 没授权 / 服务没连上时返回 null，原因写在 lastNote。
     */
    fun exec(cmd: String, timeoutMs: Int = 15000): String? {
        if (!alive) { lastNote = "Shizuku 没在跑"; return null }
        if (!granted) { lastNote = "Shizuku 没授权"; return null }
        val s = remote
        if (s == null) { lastNote = "UserService 没连上"; return null }
        return try {
            s.exec(cmd, timeoutMs)
        } catch (t: Throwable) {
            lastNote = "exec 异常：${t.javaClass.simpleName} ${t.message}"
            null
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n <= 0) return false
            off += n
        }
        return true
    }

    fun diag(): String {
        if (!alive) return "Shizuku=未运行（$lastNote）"
        val svc = when {
            remote != null -> "已连 uid=$serviceUid"
            binding -> "连接中"
            else -> "未连"
        }
        val loop = if (loopOn) "开(${loopFrames}帧)" else "关"
        return "Shizuku=运行中 授权=${if (granted) "是" else "否"} 服务=$svc " +
            "抓帧=${okCount}成/${failCount}败 " +
            "最近=${if (lastCostMs >= 0) "${lastCostMs}ms" else "无"} ｜ 玻璃循环=$loop(跳${skipFrames}) ｜ " +
            "native=${Debug.getNativeHeapAllocatedSize() / 1048576}MB fd=${fdCount()}"
    }

    /** dev-820：看 fd 有没有泄漏（每帧 createPipe 两个，真漏了会一路涨到 1024 上限） */
    private fun fdCount(): Int =
        runCatching { java.io.File("/proc/self/fd").list()?.size ?: -1 }.getOrDefault(-1)

    // ── dev-817：玻璃帧循环 ─────────────────────────────────────────

    @Volatile
    var loopOn = false
        private set

    @Volatile
    var loopFrames = 0
        private set

    private var loopThread: Thread? = null

    /**
     * 开始给玻璃喂帧：抓 → [GlassSnapshot.publishA11y]。
     *
     * 串行是必须的：publishA11y 内部要缩放 + 抹自家胶囊 + 两遍模糊，
     * 一张 1080×2400 算完要几十到上百毫秒。不串行就会这一帧没算完又塞一张，
     * 线程和 Bitmap 一起堆，很快 OOM。
     */
    /**
     * dev-823：帧内容比对。
     *
     * 原来是无条件「抓一帧 → 发布 → invalidate」，画面完全静止时也一样，
     * 每帧都重绘一次折射边缘；加上抓帧时抹除区靠镜像填，填出来的值每帧还略有差别，
     * 于是边缘看起来一直在自己动。
     * 现在每帧先抽稀比对（36px 一格，约 2000 个采样点），画面真没变就整帧丢掉，不发布不重绘。
     */
    @Volatile
    var skipFrames = 0
        private set

    private var lastSig: IntArray? = null

    private fun signature(bmp: Bitmap): IntArray {
        val step = 36
        val cols = bmp.width / step
        val rows = bmp.height / step
        val sig = IntArray(cols * rows)
        var i = 0
        var y = step / 2
        while (y < bmp.height && i < sig.size) {
            var x = step / 2
            while (x < bmp.width && i < sig.size) {
                sig[i++] = bmp.getPixel(x, y)
                x += step
            }
            y += step
        }
        return sig
    }

    /** 差异点超过 1.2% 才算画面真的变了，容忍编码抖动和状态栏那一两个像素 */
    private fun frameChanged(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size || a.isEmpty()) return true
        var diff = 0
        for (i in a.indices) {
            val p = a[i]
            val q = b[i]
            val dr = kotlin.math.abs(((p shr 16) and 0xFF) - ((q shr 16) and 0xFF))
            val dg = kotlin.math.abs(((p shr 8) and 0xFF) - ((q shr 8) and 0xFF))
            val db = kotlin.math.abs((p and 0xFF) - (q and 0xFF))
            if (dr > 6 || dg > 6 || db > 6) diff++
        }
        return diff * 100.0 / a.size > 1.2
    }

    fun startLoop(ctx: Context) {
        // dev-857：恢复抓帧，改成「联合供帧」：条带（system_server）优先；条带没到时
        // Shizuku 的 screencap（无 333ms 节流，实测 4~6fps）和无障碍截图（~3fps）两路一起喂
        // GlassSnapshot，总到帧率 ≈ 两路之和。
        if (loopOn) return
        if (!alive || !granted || remote == null) {
            lastNote = "还没连上 UserService，先授权"
            return
        }
        val app = ctx.applicationContext ?: ctx
        loopOn = true
        loopFrames = 0
        skipFrames = 0
        lastSig = null
        loopThread = Thread {
            // 抓帧是后台活，别跟界面抢 CPU —— 拖动时 UI 卡顿会被系统当成卡死处理
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            while (loopOn) {
                // 条带（system_server captureLayers）在流：它更快更干净，Shizuku 帧让位
                if (GlassSnapshot.stripFresh()) {
                    SystemClock.sleep(250)
                    continue
                }
                if (!GlassSnapshot.needsFrames()) {
                    SystemClock.sleep(280)
                    continue
                }
                // native 内存兜底（dev-825）：涨到 300MB 就先停，别再等系统来杀。
                if (Debug.getNativeHeapAllocatedSize() > 300L * 1024 * 1024) {
                    lastNote = "native 内存过高（>300MB），自动停了抓帧"
                    loopOn = false
                    break
                }
                val bmp = grab()
                if (bmp == null) {
                    SystemClock.sleep(300)
                    continue
                }
                // dev-823：画面没变就整帧丢掉，别发布、别重绘 —— 静止时边缘不该还在动
                val sig = runCatching { signature(bmp) }.getOrNull()
                val prev = lastSig
                if (sig != null && prev != null && !frameChanged(prev, sig)) {
                    lastSig = sig
                    skipFrames++
                    SystemClock.sleep(45)
                    continue
                }
                if (sig != null) lastSig = sig
                val latch = java.util.concurrent.CountDownLatch(1)
                val posted = runCatching {
                    GlassSnapshot.publishA11y(
                        app, bmp, 0, 0,
                        windowMode = false,
                        takeOwnership = false,
                        reuseSrc = true,
                        sourceTag = "Shizuku"
                    ) { runCatching { latch.countDown() } }
                }.isSuccess
                if (!posted) {
                    SystemClock.sleep(200)
                    continue
                }
                runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
                loopFrames++
            }
        }.apply {
            isDaemon = true
            name = "shizuku-glass-loop"
        }
        loopThread?.start()
    }

    fun stopLoop() {
        loopOn = false
        loopThread = null
        lastSig = null
    }
}