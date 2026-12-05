package com.example.dynamicislandxposed

import android.content.Context
import android.media.audiofx.Visualizer
import kotlin.math.hypot
import kotlin.math.ln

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

    fun start(context: Context) {
        if (vis != null) return
        val ctx = context.applicationContext ?: context
        // App 进程的清单里没有 RECORD_AUDIO，root 补授权也只补给了 com.android.systemui。
        // 这里先看权限：没有就直接走节拍回退，不再建一个永远输出 0 的 Visualizer 会话。
        // （宿主 SystemUI 进程有权限，照常走真 FFT —— 两处同一套判据、同一个绘制分支。）
        val canRecord = runCatching {
            ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!canRecord) {
            status = "无录音权限（本进程），柱身走节拍"
            return
        }
        runCatching {
            val v = Visualizer(0)
            val size = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
            v.captureSize = size
            v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int
                    ) = Unit

                    override fun onFftDataCapture(
                        visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int
                    ) {
                        if (fft == null || samplingRate <= 0) return
                        frames++
                        analyze(fft, samplingRate)
                    }
                },
                Visualizer.getMaxCaptureRate(),
                false,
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

    fun stop() {
        runCatching { vis?.enabled = false }
        runCatching { vis?.release() }
        vis = null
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

    /** 有回调但值一直是 0：audioserver 把全局输出静音了（多半是缺录音授权） */
    fun silent(): Boolean = running && frames > 30 && levels.all { it < 0.008f }

    fun diag(): String = "频谱=$status" +
        if (running) {
            " 帧=$frames" + (if (sampleRateHz > 0) " 采样=${sampleRateHz}Hz" else "") +
                (if (silent()) " 静音=是" else " 静音=否") +
                " " + levels.joinToString("/") { String.format("%.2f", it) }
        } else ""
}
