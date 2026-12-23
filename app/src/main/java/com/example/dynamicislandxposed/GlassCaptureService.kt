package com.example.dynamicislandxposed

import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 跑在 **shell 进程** 里的抓帧服务（由 Shizuku 加载本 APK 的 dex 并实例化）。
 *
 * 这里没有 Context、也没有 App 的任何单例，只能靠命令行拿屏。
 *
 * dev-816：
 * - `screencap -p`（PNG）→ `screencap`（原始 RGBA）。PNG 编码一次要 200ms 以上，
 *   是上一版 358ms 的主要开销。
 * - 返回 Bitmap → 返回 ParcelFileDescriptor。binder 事务上限约 1MB，
 *   1080×2400 的原始像素 10MB 直接传必炸；改成写 ashmem 管道，客户端边读边解。
 *
 * 管道格式：12 字节小端头（宽、高、pixelFormat）+ 宽*高*4 字节 RGBA_8888，
 * 和 Bitmap.Config.ARGB_8888 的内存字节序一致，客户端可以直接 copyPixelsFromBuffer。
 */
class GlassCaptureService : IGlassCapture.Stub() {

    @Volatile
    private var lastCost = -1L

    /**
     * dev-822：复用原始像素缓冲。每帧 10MB 全靠 GC，8fps 下就是 80MB/s 的垃圾。
     *
     * 用两块交替：写线程是异步的，客户端还没读完时下一帧就开始抓了，
     * 单块会被直接覆盖 —— 读出来半新半旧，画面撕成两半。
     */
    private var frameBufA: ByteArray? = null
    private var frameBufB: ByteArray? = null
    private var useBufA = true

    @Synchronized
    override fun grab(): ParcelFileDescriptor? {
        val t0 = SystemClock.elapsedRealtime()
        // 注意：文件里 import 了 android.os.Process（取 uid 用），这里的子进程要写全名
        var proc: java.lang.Process? = null
        var stdin: java.io.InputStream? = null
        return try {
            proc = Runtime.getRuntime().exec(arrayOf("screencap"))
            proc.outputStream.close()
            stdin = proc.inputStream
            val input = stdin

            val header = ByteArray(12)
            if (!readFully(input, header, 12)) {
                runCatching { proc?.destroy() }
                return null
            }
            val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val w = bb.int
            val h = bb.int
            // 第三个 int 是 pixel format（1 = RGBA_8888），不校验，统一按 4 字节/像素
            bb.int
            if (w <= 0 || h <= 0) {
                runCatching { proc?.destroy() }
                return null
            }

            val size = w * h * 4
            var buf = if (useBufA) frameBufA else frameBufB
            if (buf == null || buf.size != size) {
                buf = ByteArray(size)
                if (useBufA) frameBufA = buf else frameBufB = buf
            }
            useBufA = !useBufA
            val ok = readFully(input, buf, size)
            // 必须先把 stdout 读干净再 waitFor，否则管道写满会死锁
            proc.waitFor()
            if (!ok) return null

            val pipe = ParcelFileDescriptor.createPipe()
            val frame = buf
            Thread {
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { out ->
                        out.write(header)
                        out.write(frame)
                        out.flush()
                    }
                    // dev-822：等 binder 把读端序列化出去，再关掉服务端这份，
                    // 不然每抓一帧就在 shell 进程里漏一个 fd，几百帧后服务直接废掉。
                    SystemClock.sleep(500)
                    runCatching { pipe[0].close() }
                }
            }.apply { isDaemon = true }.start()

            lastCost = SystemClock.elapsedRealtime() - t0
            pipe[0]
        } catch (t: Throwable) {
            null
        } finally {
            // dev-822：screencap 的三个流原来只关了 stdin，
            // stdout / stderr 每帧各漏一个 fd —— 这是 205 帧后 fd 飙到 200+ 的直接来源
            runCatching { stdin?.close() }
            runCatching { proc?.errorStream?.close() }
            runCatching { proc?.destroy() }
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

    override fun uid(): Int = Process.myUid()

    /**
     * dev-847：借 shell 身份跑一条查询命令（「抓系统日志」按钮用）。
     *
     * shell（uid 2000）能读 logcat；App 自己没 root 读不到别的进程的日志。
     * 只在这里做「执行 + 收输出」，过滤交给命令里的 grep，回传文本截到最后 40 万字符，
     * 留在 binder 1MB 事务上限以内。
     */
    override fun exec(cmd: String, timeoutMs: Int): String {
        val t0 = SystemClock.elapsedRealtime()
        var proc: java.lang.Process? = null
        return try {
            proc = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            runCatching { proc.outputStream.close() }
            val out = java.io.ByteArrayOutputStream()
            val reader = Thread {
                runCatching { proc.inputStream.use { it.copyTo(out) } }
            }.apply { isDaemon = true; start() }
            reader.join(timeoutMs.toLong().coerceAtLeast(500L))
            val timedOut = reader.isAlive
            if (timedOut) {
                runCatching { proc.destroyForcibly() }
                runCatching { reader.join(800) }
            } else {
                runCatching { proc.waitFor() }
            }
            var text = runCatching { out.toString("UTF-8") }.getOrDefault("")
            if (text.length > 400_000) text = text.takeLast(400_000)
            text + if (timedOut) "\n…（命令超时 ${timeoutMs}ms，已中断）"
            else "\n（exec 耗时 ${SystemClock.elapsedRealtime() - t0}ms）"
        } catch (t: Throwable) {
            "命令执行失败：${t.javaClass.simpleName} ${t.message}"
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    override fun destroy() {
        runCatching { System.exit(0) }
    }
}