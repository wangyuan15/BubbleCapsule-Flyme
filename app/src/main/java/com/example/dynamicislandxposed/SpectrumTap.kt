package com.example.dynamicislandxposed

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin

/**
 * 5 段实时能量，喂给唱片胶囊右边那 5 根音柱。
 *
 * 数据来源是 `Visualizer` 的 FFT：它要绑到音频会话上，绑 0 号会话表示「全局输出混音」。
 * 这条路的权限门槛比想象中高（全局会话要系统权限，FFT 还要录音权限），
 * 所以这里只做「能起就起、起不来就报原因」，FlowerView 那边在没数据时退回原来的节拍动画，
 * 不会因为采集失败把整朵花画死。
 */
internal object SpectrumTap {

    const val BANDS = 5

    /** 五段边界（Hz）：60 / 240 / 1k / 4k / 12k 附近 */
    private val EDGES = floatArrayOf(40f, 120f, 450f, 2200f, 7000f, 16000f)

    /** 平滑后的能量，0..1 */
    val levels = FloatArray(BANDS)

    @Volatile
    var running = false
        private set

    @Volatile
    var status = "未启动"
        private set

    private var vis: Visualizer? = null
    private val targets = FloatArray(BANDS)

    /** 收到过多少帧 FFT：用来区分「没回调」和「回调了但被静音」 */
    @Volatile
    var frames = 0
        private set

    /** 归一化之后的实际采样率，只用于诊断 */
    @Volatile
    var sampleRateHz = 0
        private set

    /**
     * 采集权限自检。
     *
     * 注入之后这段代码跑在 SystemUI 进程里，用户不用给任何授权（也不会弹框）——
     * 但「不用授权」不等于「一定采得到」：全局输出要 `CAPTURE_AUDIO_OUTPUT`，
     * 这个权限只能由应用自己在清单里申请、且是系统签名级。
     * SystemUI 是平台签名，但它清单里没申请的话照样是 DENIED，
     * 表现就是 Visualizer 会话建得起来、回调一直进，数据全是 0。
     */
    @Volatile
    var permInfo = "未检测"
        private set

    /** 波形路（比 FFT 更直接）：最近一帧的 RMS 与非零样本数，用来看是不是彻底静音 */
    @Volatile
    var waveRms = -1f
        private set

    @Volatile
    var waveNonZero = 0
        private set

    /** 没有录音权限时改跑「音量表」：只反映媒体流音量的高低，不是 FFT */
    @Volatile
    private var volumeOnly = false

    private var volTask: Runnable? = null
    private val main = Handler(Looper.getMainLooper())
    private var volPhase = 0f

    fun start(context: Context) {
        if (vis != null) return
        val ctx = context.applicationContext ?: context
        // App 进程的清单里没有 RECORD_AUDIO，root 补授权也只补给了 com.android.systemui。
        // 所以这里分两档：有权限走真 FFT（宿主 SystemUI 就是这样）；
        // 没权限不再空转，改用媒体流音量驱动柱身，音量键一动柱子立刻跟着变。
        val canRecord = runCatching {
            ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!canRecord) {
            startVolumeMeter(ctx)
            return
        }
        permInfo = probePermissions(ctx)
        runCatching {
            val v = Visualizer(0)
            val size = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
            v.captureSize = size
            v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int
                    ) {
                        if (waveform == null || waveform.isEmpty()) return
                        var sum = 0.0
                        var nz = 0
                        for (b in waveform) {
                            val v = (b.toInt() and 0xFF) - 128
                            if (v != 0) nz++
                            sum += (v * v).toDouble()
                        }
                        waveNonZero = nz
                        waveRms = (kotlin.math.sqrt(sum / waveform.size) / 127.0).toFloat()
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int
                    ) {
                        if (fft == null || samplingRate <= 0) return
                        frames++
                        analyze(fft, samplingRate)
                    }
                },
                Visualizer.getMaxCaptureRate(),
                true,
                true
            )
            v.enabled = true
            vis = v
            running = true
            status = "运行中 全局输出 ${size}点"
            android.util.Log.d("DynamicIsland", "SpectrumTap: $status")
        }.onFailure {
            status = "起不来：${it.javaClass.simpleName} ${it.message}"
            android.util.Log.d("DynamicIsland", "SpectrumTap failed: $status")
        }
    }

    /**
     * 没有录音权限时的兜底：App 进程截不到全局输出，但读得到媒体流音量。
     * 五段包络按「当前音量 / 最大音量」缩放，再叠一点错峰呼吸 ——
     * 音量键一动柱子立刻跟着高低变，静音就整排落底。
     * 这不是频谱（分不出低音鼓和人声），只反映响度和节奏，诊断里会写清楚。
     */
    private fun startVolumeMeter(ctx: Context) {
        if (volTask != null) return
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: run {
            status = "无录音权限（本进程），柱身走节拍"
            return
        }
        volumeOnly = true
        val task = object : Runnable {
            override fun run() {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val mutedNow = runCatching { am.isStreamMute(AudioManager.STREAM_MUSIC) }
                    .getOrDefault(false)
                val ratio = if (mutedNow) 0f else (cur.toFloat() / max).coerceIn(0f, 1f)
                volPhase += 0.19f
                for (i in 0 until BANDS) {
                    val env = 0.55f + 0.45f * sin(volPhase + i * 1.7f)
                    val t = (ratio * env).coerceIn(0f, 1f)
                    targets[i] = t
                    val c = levels[i]
                    levels[i] = c + (t - c) * (if (t > c) 0.58f else 0.22f)
                }
                status = "无录音权限（音量驱动 $cur/$max）"
                main.postDelayed(this, 90L)
            }
        }
        volTask = task
        running = true
        main.post(task)
    }

    fun stop() {
        runCatching { vis?.enabled = false }
        runCatching { vis?.release() }
        vis = null
        volTask?.let { main.removeCallbacks(it) }
        volTask = null
        volumeOnly = false
        running = false
        frames = 0
        status = "已停止"
        for (i in 0 until BANDS) { levels[i] = 0f; targets[i] = 0f }
    }

    /**
     * FFT 是 real/imag 交错的 byte 数组：bin 数 = 长度/2，bin 宽 = 采样率/长度。
     *
     * 关键：`OnDataCaptureListener` 回调里的 samplingRate 单位是**毫赫兹**（厘赫兹量级），
     * 48000Hz 传过来是 48_000_000。之前直接当 Hz 用，bin 宽被放大 1000 倍，
     * 每个 bin 都落在 40~16000Hz 之外，于是「帧在涨、五段全是 0.00」。
     */
    private fun analyze(fft: ByteArray, rawRate: Int) {
        val n = fft.size / 2
        if (n < 8) return
        val sr = (if (rawRate > 200_000) rawRate / 1000 else rawRate).coerceAtLeast(4000)
        if (sampleRateHz != sr) sampleRateHz = sr
        val binHz = sr.toFloat() / fft.size
        val peak = FloatArray(BANDS)
        for (i in 1 until n) {
            val re = fft[2 * i].toInt()
            val im = fft[2 * i + 1].toInt()
            val mag = hypot(re.toFloat(), im.toFloat()) / 127f
            val hz = i * binHz
            var b = -1
            for (k in 0 until BANDS) if (hz >= EDGES[k] && hz < EDGES[k + 1]) { b = k; break }
            if (b < 0) continue
            if (mag > peak[b]) peak[b] = mag
        }
        for (k in 0 until BANDS) {
            // 对数压缩：小信号也看得见，不然低频一动高频就贴底
            val v = (ln(1f + 9f * peak[k].coerceIn(0f, 1f)) / ln(10f)).coerceIn(0f, 1f)
            targets[k] = v
            val cur = levels[k]
            val f = if (v > cur) 0.58f else 0.13f      // 快攻慢放
            levels[k] = cur + (v - cur) * f
        }
    }

    /**
     * 有回调但值一直是 0：audioserver 把全局输出静音了（多半是缺录音授权）。
     * 音量表模式下没有帧的概念，五段全贴底就是「音量 0 / 静音」，同样按静音画。
     */
    fun silent(): Boolean = running &&
        ((frames > 30 && levels.all { it < 0.008f }) || (volumeOnly && levels.all { it < 0.008f }))

    /** 本进程有没有采集需要的三项权限：有「无」就说明数据必然是静音 */
    private fun probePermissions(ctx: Context): String = runCatching {
        val pm = ctx.packageManager
        fun has(n: String) = try {
            if (pm.checkPermission(n, ctx.packageName) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) "有" else "无"
        } catch (e: Throwable) {
            "?"
        }
        "录音=" + has(android.Manifest.permission.RECORD_AUDIO) +
            " 全局输出=" + has("android.permission.CAPTURE_AUDIO_OUTPUT") +
            " 改路由=" + has("android.permission.MODIFY_AUDIO_ROUTING")
    }.getOrDefault("查不到")

    fun diag(): String = "频谱=$status" +
        if (running) {
            (if (frames > 0) " 帧=$frames" else "") + (if (sampleRateHz > 0) " 采样=${sampleRateHz}Hz" else "") +
                (if (silent()) " 静音=是" else " 静音=否") +
                " " + levels.joinToString("/") { String.format("%.2f", it) } +
                (if (volumeOnly) "" else " 权限[$permInfo]" +
                    (if (waveRms >= 0f) " 波形=${String.format("%.3f", waveRms)}/$waveNonZero" else ""))
        } else ""
}
