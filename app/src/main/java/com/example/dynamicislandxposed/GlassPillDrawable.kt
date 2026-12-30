package com.example.dynamicislandxposed

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.random.Random

/**
 * 胶囊形状的磨砂背景。
 *
 * 做法：从 [GlassSnapshot] 那张全屏快照里，按这个 View 当前在屏幕上的真实位置取样，
 * 用胶囊的圆角矩形裁切，再叠一层半透明色（保留各层原有的蓝 / 红倾向与描边）。
 * 因此模糊只出现在胶囊内部，胶囊之间、胶囊外面仍然是清晰的原画面。
 *
 * 快照还没到时先画原来的纯色，快照就绪后 [GlassSnapshot] 会 invalidate，自动换成磨砂。
 */
class GlassPillDrawable(
    private val host: View,
    /** 取不到快照时的兜底颜色（就是原来的胶囊底色，完全不透明） */
    private val fallbackColor: Int,
    /** 快照上面的着色层（半透明，保留层级色） */
    private val tintColor: Int,
    private val strokeColor: Int,
    private val strokeWidth: Int,
    /** true = 窗外已经有系统真模糊，这里只画薄着色，不再叠快照 */
    val blurBacked: Boolean = false,
    /** > 0 时用固定圆角：窗口级材质是一整块（单行胶囊 / 多行连成的长胶囊），不能用 h/2 */
    private val fixedRadiusPx: Float = -1f,
    /** 窗口级真模糊不采样快照，别去注册整屏快照 */
    private val trackSnapshot: Boolean = true,
    /** 真模糊时的薄着色（默认 32% 近黑；亮度滑杆在 GlassStyle 里换算好传入） */
    private val liveTintColor: Int = 0x520A0A0C,
    private val tintProvider: ((live: Boolean) -> Int)? = null,
    /** 只给诊断用：这块是从哪个入口建的（行背景 / 窗口背景），计数分开看 */
    private val debugTag: String = "",
    /**
     * 视觉胶囊的宽度。窗口背景的 bounds 是整个窗口，往往比胶囊宽；
     * 折射的距离场按 bounds 算就会把胶囊边缘算到「中间平坦区」，
     * 结果边缘 bend 恒为 0，怎么调参都不弯。传了这个值就按它收窄并居中。
     */
    private val contentWidthPx: Float = -1f,
    /**
     * 行窗自己报位置。overlay 窗里 View.getLocationOnScreen 拿到的不是屏幕坐标
     * （实测报 536,211，而那一行真实在 y≈619），所有行采到同一块，画出来就是一排
     * 一模一样的中灰。窗口的 params 才是准的。
     */
    private val posProvider: (() -> IntArray)? = null,
    /** dev-855：折射帧源优先用 system_server 直取的条带（GlassSnapshot.strip），大/小胶囊统一 */
    private val useStrip: Boolean = false
) : Drawable() , SceneAlphaScalable {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frostedPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glass = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 顶上那层高光：玻璃感来自「上亮下暗」，不是一块均匀的黑 */
    private val sheen = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 斜向反光带：一条从左上压到右下的冷光，玻璃才有厚度 */
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
    /** 细颗粒：磨砂玻璃不是纯色，颗粒能破掉色带和死板 */
    private val grain = Paint(Paint.ANTI_ALIAS_FLAG)
    /** dev-917：半圆柱玻璃立体罩层（上亮下暗 + 纵向高光） */
    private val cylBody = Paint(Paint.ANTI_ALIAS_FLAG)
    /** dev-917：顶部/底部弧形高光描边 */
    private val cylArc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val grainShader: BitmapShader? by lazy { noiseShader() }
    private val saturate = ColorMatrixColorFilter(
        ColorMatrix().apply {
            // 透过玻璃看，颜色通常更浓一点：饱和度 1.18，亮度轻微上提
            setSaturation(1.18f)
        }
    )
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth.toFloat()
        color = strokeColor
    }
    /** 真模糊时的着色层：32% 近黑（原 24%，白底上偏白雾，压深一档更像玻璃）；默认值，实际取构造传入 */

    /** AGSL 边缘：系统模糊做底时，弯折带由它填满 */
    private val edgeRim = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimClip = Path()
    /** dev-1036：Qyin 光感层（定向高光/背光侧反光/指尖光晕），开关关时不参与绘制 */
    private val qyinFx = QyinGlassFx()
    private val rect = RectF()
    private val posLoc = IntArray(2)
    private val posScratch = IntArray(2)
    /** 字色跟着背景重算：比快照版本号，不轮询 */
    private var toneEpoch = Int.MIN_VALUE
    private var toneAt = 0L
    /** dev-879：上一次绘制时的屏幕矩形签名；胶囊挪位/改尺寸后唤醒一小段抓帧，把旧帧换掉 */
    private var lastRectL = Int.MIN_VALUE
    private var lastRectT = Int.MIN_VALUE
    private var lastRectW = -1
    private var lastRectH = -1
    /** dev-1007：已报给快照链路的自绘矩形，位置没变就不进锁重复写 */
    private var lastSelfL = Int.MIN_VALUE
    private var lastSelfT = Int.MIN_VALUE
    private var lastSelfR = Int.MIN_VALUE
    private var lastSelfB = Int.MIN_VALUE
    /** dev-1007：诊断 recent 只在尺寸/来源/缺图变化或 1s 节拍时记一笔 */
    private var lastRecW = -1f
    private var lastRecH = -1f
    private var lastRecTag = ""
    private var lastRecNoSnap = false
    private var lastRecAt = 0L
    private var lastWakeAt = 0L

    /** dev-1029 §19.186：横屏分层透明度下背景层的额外缩放；1 表示沿用原玻璃强度 */
    private var sceneAlphaScale = 1f

    override fun setSceneAlphaScale(scale: Float) {
        val s = scale.coerceIn(0f, 1f)
        if (kotlin.math.abs(sceneAlphaScale - s) < 0.0005f) return
        sceneAlphaScale = s
        invalidateSelf()
    }

    /** dev-1019：最近一次真正 draw 时的屏幕坐标（诊断行窗位移后到底有没有重画） */
    @Volatile
    var lastDrawPos: String = "未画"
        private set

    /** dev-1317：小面板行最后一次绘制路径/帧源/着色，供收起后的区域冻结诊断读取 */
    @Volatile
    var drawDiag: String = "未画"
        private set

    /** 最近一次 screenPos 是否走到了调用方提供的 posProvider（diagnostics only） */
    private var lastPosViaProvider = false

    /** 玻璃折射率 n（Demo 范围 1.05–2.0；胶囊玻璃取偏实的一档） */
    private val refrN = 1.45f
    private val pillPath = Path()

    /** 折射重映射后的窄条缓存：只在快照身份/条带几何变化时重建，不在 60fps 上搬像素 */
    private var remapBmp: Bitmap? = null
    private var remapSrcId = 0
    private var remapL = -1
    private var remapT = -1
    private var remapR = -1
    private var remapB = -1
    private val stripRect = Rect()

    private var shader: BitmapShader? = null
    private var shaderSource: android.graphics.Bitmap? = null

    init {
        // dev-855：用条带的行即使不走快照（真模糊 trackSnapshot=false），也要在每条新条带到了之后重画
        if (trackSnapshot || useStrip) GlassSnapshot.register(host)
        // dev-875：胶囊窗销毁时撤掉自己的抹除矩形，避免旧位置一直被打成补丁
        host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { GlassSnapshot.removeSelfRect(this@GlassPillDrawable) }
        })
    }

    /**
     * 按胶囊底下真实颜色重定字色（dev-753，正式版绘制路径上唯一保留的新逻辑）。
     *
     * 快照版本号变了就重算一次；1.5 秒兜底防「背景没换但这行被挪了位置」。
     */

    /**
     * dev-878：这块玻璃在屏幕上的真实左上角。
     *
     * overlay 窗里 `View.getLocationOnScreen` 返回的不是真实屏幕坐标（实测 536,211），
     * 之前除了宿主行以外都没传 posProvider，导致：
     * 1) AGSL 采样的 scrL/scrT 错位 → 折射采到别处（甚至采到自己，出现重影字）；
     * 2) noteSelfRect 登记错矩形 → 快照抹不干净胶囊本体 → 每次截帧颜色/内容跳。
     * 这里统一用「窗口内偏移 getLocationInWindow + 根 View 的 WindowManager.LayoutParams
     * 推算窗口左上角（与 AppRowPanel.toneRow / CapsuleRowWindow 的几何口径一致）」。
     */
    private fun screenPos(): IntArray {
        // dev-1007：复用数组，拖动每帧不再 new IntArray
        lastPosViaProvider = false
        posProvider?.let { provider ->
            runCatching {
                val p = provider()
                posScratch[0] = p[0]
                posScratch[1] = p[1]
                lastPosViaProvider = true
                return posScratch
            }
        }
        runCatching { host.getLocationInWindow(posLoc) }
        var wx = 0
        var wy = 0
        val root = host.rootView
        val lp = root?.layoutParams as? WindowManager.LayoutParams
        if (root != null && lp != null) {
            val dm = host.resources.displayMetrics
            val w = if (lp.width > 0) lp.width else root.width
            val hGrav = lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK
            wx = when (hGrav) {
                Gravity.CENTER_HORIZONTAL -> (dm.widthPixels - w) / 2 + lp.x
                Gravity.RIGHT -> dm.widthPixels - w + lp.x
                else -> lp.x
            }
            wy = lp.y
        }
        posScratch[0] = wx + posLoc[0]
        posScratch[1] = wy + posLoc[1]
        return posScratch
    }

    private fun maybeRefreshTone() {
        val now = SystemClock.elapsedRealtime()
        val ep = GlassSnapshot.epoch
        if (ep == toneEpoch && now - toneAt <= 1500L) return
        toneEpoch = ep
        toneAt = now
        val v = host
        if (v.width <= 0 || v.height <= 0) return
        v.post {
            runCatching {
                // dev-925：宿主行窗是 overlay 窗，getLocationOnScreen 会给错坐标；
                // 这里跟自绘玻璃用同一份 posProvider 屏幕坐标去采字色。
                val p = screenPos()
                GlassStyle.applyTextContrastFor(
                    v, p[0], p[1], p[0] + v.width, p[1] + v.height
                )
            }
        }
    }

    override fun draw(canvas: Canvas) {
        val r = rect
        r.set(bounds)
        if (r.width() <= 0f || r.height() <= 0f) return
        // 窗口比胶囊宽时按胶囊宽度收窄，居中。不收窄的话距离场中心全平，边缘不弯。
        var narrowDx = 0f
        if (contentWidthPx > 0f && contentWidthPx < r.width() - 1f) {
            narrowDx = (r.width() - contentWidthPx) / 2f
            val left = r.left + narrowDx
            r.set(left, r.top, left + contentWidthPx, r.bottom)
        }
        val sceneAlpha = sceneAlphaScale.coerceIn(0f, 1f)
        if (sceneAlpha <= 0.001f) return
        val sceneLayer = if (sceneAlpha < 0.999f) {
            canvas.saveLayerAlpha(r, (sceneAlpha * 255f).toInt().coerceIn(0, 255))
        } else -1
        maybeRefreshTone()
        GlassSnapshot.noteDraw()
        val radius = if (fixedRadiusPx > 0f) {
            fixedRadiusPx.coerceAtMost(minOf(r.width(), r.height()) / 2f)
        } else {
            (r.height() / 2f).coerceAtMost(r.width() / 2f)
        }
        // dev-1007：一帧只取一次屏幕坐标（登记自绘矩形和折射采样共用）
        val posNow = screenPos()
        val posX = posNow[0]
        val posY = posNow[1]
        if (debugTag == "win") lastDrawPos = "$posX,$posY" 

        // 窗外是真模糊时不再叠快照：两层糊打架，颜色会被压死
        // 先告诉快照「这块屏幕区域是我」——截屏抹自己要用，必须在 drawing 前登记
        runCatching {
            // dev-830：这扇窗已经进了「截图跳过」，截图里根本没有它，再登记矩形就会把真背景抹掉
            if (SkipScreenshot.isSkipped(host)) return@runCatching
            // dev-875：和下面采样一样用 posProvider 的屏幕坐标；overlay 窗的
            // getLocationOnScreen 会给出错位值（如 536,211），以前登记错矩形，
            // 每帧抹除位置飘忽，边缘折射带的取样底色就跟着闪。
            val l0 = posX
            val t0 = posY
            val selfL = (l0 + r.left).toInt()
            val selfT = (t0 + r.top).toInt()
            val selfR = (l0 + r.right).toInt()
            val selfB = (t0 + r.bottom).toInt()
            if (selfL != lastSelfL || selfT != lastSelfT ||
                selfR != lastSelfR || selfB != lastSelfB
            ) {
                lastSelfL = selfL
                lastSelfT = selfT
                lastSelfR = selfR
                lastSelfB = selfB
                GlassSnapshot.noteSelfRect(this, selfL, selfT, selfR, selfB)
            }
            // dev-879：窗口动画/重排期间胶囊位置在变，旧快照里胶囊所在位置已经不对；
            // 位置一变就唤醒短窗口抓新帧（停稳 650ms 后自动停，静止不截屏）。
            // dev-1007：改用整数比较，不再每帧拼字符串签名。
            val rw = r.width().toInt()
            val rh = r.height().toInt()
            if (selfL != lastRectL || selfT != lastRectT || rw != lastRectW || rh != lastRectH) {
                lastRectL = selfL
                lastRectT = selfT
                lastRectW = rw
                lastRectH = rh
                val now = SystemClock.elapsedRealtime()
                if (now - lastWakeAt > 120L) {
                    lastWakeAt = now
                    runCatching { GlassSnapshot.wakeFrames(650L) }
                }
            }
        }

        // 经典玻璃：整条回到 v1.05.16 正式版（条带重映射 + sheen/gloss/颗粒），
        // 不跑 AGSL、不画 EdgeRim、也不谈系统模糊。开关切换，两套并存。
        val classic = runCatching { GlassStyle.classicGlass(host.context) }.getOrDefault(false)
        // dev-1036 §19.194：Qyin 光感层默认开；关掉即逐像素回退 1.06.08。经典玻璃不参与。
        val qyinOn = !classic && runCatching { GlassStyle.qyinOn(host.context) }.getOrDefault(false)
        val qyinClarity = if (qyinOn) {
            runCatching { GlassStyle.qyinClarity(host.context) }.getOrDefault(GlassStyle.DEFAULT_QYIN_CLARITY)
        } else 0
        val qyinGlint = qyinOn && runCatching { GlassStyle.qyinGlint(host.context) }.getOrDefault(false)
        val qyinShine = if (qyinGlint) {
            runCatching { GlassStyle.qyinShine(host.context) }.getOrDefault(GlassStyle.DEFAULT_QYIN_SHINE)
        } else 0
        if (qyinGlint && !glowRegistered) {
            glowRegistered = true
            GlassTouchGlow.register(this)
        }
        // 窗外是真模糊时，中心交给系统模糊，快照只留给「边缘折射」当素材
        // dev-880（用户确认回退出 dev-854 大胶囊口径）：
        // live = 窗外有窗级真模糊时，中间磨砂交给合成器 60fps 实时模糊，AGSL 只画四周边缘窄带；
        // 这样快照换帧只影响窄带，整颗胶囊颜色不会被整块重绘拉得忽明忽暗。
        // 撤掉 dev-876 的 live=false（整块快照 AGSL）。
        val live = blurBacked && !classic
        // 只看 bitmap 会漏：宿主进程里 bitmap 可能还没被 adopt 写进来，
        // 而 sharp 已经有了（两条写入时机不同）。缺一张就整块跳过 GPU 分支，
        // 表现就是「行胶囊永远不折、但音乐胶囊折」。
        // 条带（system_server 直取 captureLayers，5fps 且没有无障碍的 333ms 节流）。
        // dev-855：大胶囊、小胶囊都用它；条带还没到时才退回整屏/窗口快照。
        // dev-859：透镜边缘开关（GlassStyle.lensOn）必须真的管住 AGSL 折射 ——
        // 之前它只门控程序化 GlassEdgeRim，GPU 折射带/整面折射照画，开关拨了没反应。
        // 关掉 = 平面玻璃：不弯折、不位移，只保留实时模糊 + 着色。
        val lensOn = runCatching { GlassStyle.lensOn(host.context) }.getOrDefault(false)
        // dev-1044：壁纸源与 root 实时条带是两条互斥背景来源；透镜开关只决定拿到帧后是否位移。
        val wallpaperOn = runCatching { GlassStyle.wallpaperSourceEnabled(host.context) }.getOrDefault(false)
        val liveStripOn = runCatching { GlassStyle.lowLatencyStripEnabled(host.context) }.getOrDefault(false)
        val frameSourceOn = wallpaperOn || liveStripOn
        // dev-926：只认新鲜帧。抓帧停了还拿着旧 strip 当背景，页面一滑动就是一层「残影」；
        // 条带 3 秒、bitmap 2 秒内有效，过期就退回干净兜底底色。壁纸常驻帧由 bitmapUsable 放行。
        val stripBmp = if (useStrip && liveStripOn) GlassSnapshot.strip?.takeIf { GlassSnapshot.stripFresh() } else null
        val bitmapBmp = if (frameSourceOn) GlassSnapshot.bitmap?.takeIf { GlassSnapshot.bitmapUsable() } else null
        val snapshot = stripBmp ?: bitmapBmp
        // dev-1090：壁纸源开启但宿主手里没帧（切源清帧/宿主重启/帧被清）时，主动向 App 索要当前壁纸帧
        if (snapshot == null && wallpaperOn) GlassSnapshot.requestReshareIfNeeded(host.context)
        // dev-886：只有应用窗干净帧 + 非条带时，胶囊身后的背景才完整，可以把折射铺满整段弯折带宽
        val fullBand = stripBmp == null && GlassSnapshot.cleanFrame
        // dev-1197 §19.351：App/宿主行窗与 ShadeGlass 同源保护——横屏窗口仍拿到竖屏壁纸帧时，
        // 不做没有旋转矩阵的快照 UV 位移；系统窗模糊、Qyin、程序边和纯色兜底仍在后续绘制。
        val landFrameMismatch = snapshot != null && runCatching {
            GameGuard.isLandscape(host.context) && snapshot.height > snapshot.width
        }.getOrDefault(false)
        if (landFrameMismatch) {
            landFrameSkipCount++
            val nowLand = android.os.SystemClock.elapsedRealtime()
            if (landFrameLastInfo.isBlank() || nowLand - landSkipInfoAt >= 1000L) {
                landSkipInfoAt = nowLand
                val p = screenPos()
                landFrameLastInfo = "${snapshot?.width}x${snapshot?.height}@${p[0]},${p[1]}" +
                    " ${r.width().toInt()}x${r.height().toInt()} $debugTag"
            }
        }
        val frameBmp = if (landFrameMismatch) null else snapshot
        val usableSnapshot = frameBmp != null
        // dev-903：宿主 overlay 行窗拿不到系统模糊（fb=0）。磨砂打开时用快照的模糊副本
        // 铺中间磨砂层，再叠薄底色 + AGSL 边缘折射带：中间是糊的，边缘仍然折。
        val frostedOn = runCatching { GlassStyle.enabled(host.context) }.getOrDefault(false)
        val hostBlurBmp = GlassSnapshot.hostBlurFrame()?.takeIf { GlassSnapshot.hostBlurFresh() }
        val blurFrame = if (usableSnapshot && !live && frostedOn && !classic) {
            hostBlurBmp ?: (if (stripBmp == null) bitmapBmp?.takeIf { it !== GlassSnapshot.sharp } else null)
        } else null
        val fakeLive = usableSnapshot && blurFrame != null && !live && frostedOn && !classic
        val liveLike = live || fakeLive
        lastFrostedMode = if (fakeLive) "快照" else if (live) "系统" else ""
        if (debugTag == "win" || debugTag == "small-row") {
            winLastPos = "$posX,$posY"
            winLastMode = "live=$live fake=$fakeLive lens=$lensOn wp=$wallpaperOn stripSrc=$liveStripOn " +
                "classic=$classic frosted=$frostedOn 横跳=$landFrameMismatch 帧=${when {
                    stripBmp != null -> "条带${stripBmp.width}x${stripBmp.height}"
                    bitmapBmp != null -> "位图${bitmapBmp.width}x${bitmapBmp.height}"
                    else -> "无"
                }}"
            winLastDrawAt = android.os.SystemClock.uptimeMillis()
        }
        if (debugTag == "plate") lastPlateFrostedMode = lastFrostedMode
        if (debugTag == "bigrow") {
            lastBigRowFrostedMode = lastFrostedMode
            bigRowDrawCount++
            bigRowLastW = r.width()
            bigRowLastH = r.height()
            // dev-1042：记下宿主行玻璃真正 draw 时的屏幕坐标与坐标来源（provider/fallback）。
            // 只写诊断静态字段，不改绘制与采样逻辑，不影响 API 自绘大胶囊。
            bigRowLastDrawPos = "$posX,$posY"
            bigRowLastPosSrc = if (lastPosViaProvider) "prov" else "fb"
            bigRowLastDrawAt = android.os.SystemClock.uptimeMillis()
        }
        var edgeByGpu = false
        var motionSkip = false
        // dev-881：live（磨砂开）时四周折射带必须画在底色层之上，保持透明折射，
        // 不能被用户底色（可能是高不透明度浅色）盖成磨砂层。
        var liveEdgeDraw: (() -> Unit)? = null
        gpuThisDraw = false
        // 无条件记一笔：不管宽度、不管有没有图，只要 draw 进了这里就算画过。
        // 之前靠「宽度<400」判断行，结果行窗口一宽就永远记不到，白查了很久。
        anyDrawCount++
        anyLastW = r.width()
        anyLastH = r.height()
        anyLastTag = debugTag.ifBlank { "?" }
        if (snapshot == null) anySnapMissing++
        // 面板收起后 draw 就不再调用，实时值会被别的东西覆盖；
        // 留一串最近记录，收起后也能查它最后一次是多大、有没有图。
        // dev-1007：拖动时每帧拼 rec 字符串会放大 GC，改为尺寸/来源/缺图变化或 1s 节拍才记。
        val nowRec = SystemClock.elapsedRealtime()
        val rwF = r.width()
        val rhF = r.height()
        val noSnapNow = snapshot == null
        val tagNow = debugTag
        if (lastRecAt == 0L || rwF != lastRecW || rhF != lastRecH ||
            tagNow != lastRecTag || noSnapNow != lastRecNoSnap ||
            nowRec - lastRecAt >= 1000L
        ) {
            lastRecAt = nowRec
            lastRecW = rwF
            lastRecH = rhF
            lastRecTag = tagNow
            lastRecNoSnap = noSnapNow
            val rec = "%.0f".format(rwF) + "x" + "%.0f".format(rhF) +
                ":" + tagNow.ifBlank { "?" } + (if (noSnapNow) ":无图" else "")
            synchronized(recent) {
                recent.add(0, rec)
                while (recent.size > 6) recent.removeAt(recent.size - 1)
            }
        }

        when (debugTag) {
            "win" -> {
                winDrawCount++
                winLastW = r.width()
                winLastH = r.height()
                if (snapshot == null) winSnapMissing++
            }
            "plate" -> {
                plateDrawCount++
                plateLastW = r.width()
                if (snapshot == null) plateSnapMissing++
            }
        }
        if (r.width() < 400f) {
            rowDrawCount++
            if (snapshot == null) rowSnapMissing++
        }
        // dev-926：真没有可用快照时兜底底色要够实——半透明纯色压在当前画面上，
        // 底下的字会原样透出来，看起来也像残影。磨砂/折射开着时至少抬到 95% 不透明。
        // dev-931：live（系统 setBlurRegions 磨砂打底）即使条带短暂没到，也不能铺不透明兜底把
        // 系统磨砂盖死；中间继续透出系统模糊，四周由 GlassEdgeRim 兜高光。
        val plateFallback = if ((snapshot == null || landFrameMismatch) && (frostedOn || lensOn) && !live) {
            val a = android.graphics.Color.alpha(fallbackColor)
            (maxOf(a, 0xF2) shl 24) or (fallbackColor and 0x00FFFFFF)
        } else fallbackColor
        // dev-916：先算一次胶囊当前底色，AGSL 折射染色和后面 fill 共用同一份颜色
        val capsuleTint = when {
            live && !classic -> tintProvider?.invoke(true) ?: liveTintColor
            !usableSnapshot || (!lensOn && !fakeLive) -> plateFallback
            else -> tintProvider?.invoke(liveLike) ?: (if (liveLike) liveTintColor else tintColor)
        }
        if (frameBmp != null) {
            // dev-878：用 screenPos 的真实屏幕坐标，不再用 overlay 下不准的 getLocationOnScreen
            // dev-862（用户定）：模糊就不用快照、折射就用透明原图 ——
            // live（窗级系统模糊）不再采快照画边缘带；折射一律吃 sharp 原图。
            val s = (if (stripBmp != null) GlassSnapshot.stripScale else GlassSnapshot.scale)
                .coerceAtLeast(0.0001f)
            val baseOx = if (stripBmp != null) GlassSnapshot.stripOriginX else GlassSnapshot.originX
            val baseOy = if (stripBmp != null) GlassSnapshot.stripOriginY else GlassSnapshot.originY
            // getLocationOnScreen 已经含了父链 translationX/Y，这里再叠加就偏移两倍
            val tx = 0f
            val ty = 0f
            // 胶囊在屏幕上的真实矩形（含父链 translation）→ 快照坐标系条带
            val scrL = posX.toFloat() + tx
            val scrT = posY.toFloat() + ty
            // 采「没糊过」的那张当底：折射要有参照才看得见。
            // 糊图里细节已经被抹平，位移把同样的色块搬来搬去，肉眼分不出来 —— 这就是
            // 「折参拉满还是看不出弯」的原因。现在帧源是 takeScreenshotOfWindow，
            // 图里本来就没有胶囊，用清晰的底不会再出现自己透自己、邻行穿透。
            val srcBit = stripBmp ?: GlassSnapshot.sharp ?: frameBmp
            val fullW = srcBit.width
            val fullH = srcBit.height
            // 快照可能是「只截应用窗」来的，原点不在屏幕 (0,0)，采样前先减掉
            // 收窄过就补回左侧偏移，否则采样原点还在窗口左边，玻璃整体往左错半个差值
            val sx = scrL + narrowDx - baseOx
            val sy = scrT - baseOy
            val sl = (sx * s).toInt().coerceIn(0, fullW - 1)
            val st = (sy * s).toInt().coerceIn(0, fullH - 1)
            val sr = ((sx + r.width()) * s).toInt().coerceIn(sl + 1, fullW)
            val sb = ((sy + r.height()) * s).toInt().coerceIn(st + 1, fullH)
            val stripW = sr - sl
            val stripH = sb - st

            pillPath.reset()
            pillPath.addRoundRect(r, radius, radius, Path.Direction.CW)

            // GPU 折射优先：有快照就有真实位移（AGSL 顶点位移采样），
            // 编译不了或没绑定成功再退回下面的条带/仿射，保证一定能画出东西。
            val gp = runCatching { GlassStyle.gpuParams(host.context) }
                .getOrDefault(GlassStyle.GpuParams(54, 155, 20, 44))
            // dev-874：撤掉 dev-858 的「画面一动就暂停折射带」。
            // motionSkip 会让 AGSL 边缘折射跟着 sceneStill 反复开关（动一下消失、停 600ms
            // 再出现），看起来就是折射一直闪、一会有一会没有；用户确认 dev-854 没有这段
            // 时大胶囊很流畅不闪。现在折射只受透镜开关/快照可用性控制，始终开启。
            motionSkip = false
            // dev-869（用户定）：磨砂开关控制中间磨砂层——
            // · 磨砂开（live=true）→ 系统模糊做中间，AGSL 只画四周边缘带（edgeOnly=true）；
            // · 磨砂关（live=false）→ 整块玻璃折射，AGSL 整面采样（edgeOnly=false）。
            // dev-881：live 边缘带延后到 fill 之后画（见 liveEdgeDraw），保证永远是透明折射。
            if (fakeLive) {
                // 中间磨砂：把快照模糊副本按本行屏幕位置映射进来。
                // dev-922：hostBlur 是双缓冲复用位图，必须走 GlassSnapshot 的加锁绘制入口，
                // 否则后台线程换缓冲时会 erase 掉 UI 正在画的这张，中间磨砂偶发透明/闪烁。
                runCatching {
                    val bf = blurFrame ?: return@runCatching
                    canvas.save()
                    canvas.clipPath(pillPath)
                    frostedPaint.alpha = 255
                    val hostBacked = hostBlurBmp != null && GlassSnapshot.hostBlurFrame() != null
                    val drew = hostBacked && GlassSnapshot.drawHostBlurFrame(canvas, sx, sy, r, frostedPaint)
                    if (!drew) {
                        val bs = s
                        val bsl = (sx * bs).toInt().coerceIn(0, bf.width - 1)
                        val bst = (sy * bs).toInt().coerceIn(0, bf.height - 1)
                        val bsr = ((sx + r.width()) * bs).toInt().coerceIn(bsl + 1, bf.width)
                        val bsb = ((sy + r.height()) * bs).toInt().coerceIn(bst + 1, bf.height)
                        canvas.drawBitmap(bf, Rect(bsl, bst, bsr, bsb), r, frostedPaint)
                    }
                    canvas.restore()
                }
            }
            if (liveLike) {
                liveEdgeDraw = {
                    canvas.save()
                    canvas.clipPath(pillPath)
                    var ok = false
                    val densityPx = host.resources.displayMetrics.density
                    if (!classic && lensOn && !motionSkip && GlassGpu.available()) {
                        // dev-928：边缘折射带要看得见弯折，必须采清晰的新鲜帧（srcBit）；
                        // dev-926 改采 hostBlur 后边缘与底色几乎同色，用户反馈「边缘折射没有了」。
                        // 中间磨砂仍用 hostBlur 铺（中心依旧不见清晰文字）；误入残影的根因是
                        // 旧帧/停帧被复用，这里依靠 stripFresh 收紧到 1.5s + bitmap 2s 新鲜度
                        // 拦住旧帧；只让新鲜帧在四周窄带做物理位移，不再留旧页面文字残影。
                        ok = GlassGpu.draw(
                            canvas, r, radius, srcBit, s, sx, sy,
                            densityPx, glass, pillPath,
                            edgeOnly = true,
                            thickDp = gp.thickDp,
                            ior = gp.ior,
                            bandDp = gp.band,
                            fres = gp.fres,
                            fullBand = fullBand,
                            disp = gp.disp,
                            hard = gp.hard,
                            tintColor = capsuleTint,
                            clarity = qyinClarity / 100f,
                            ripple = if (GlassStyle.rippleOn(host.context)) 1f else 0f
                        )
                    }
                    if (ok) {
                        gpuThisDraw = true
                        edgeByGpu = true
                        lastPath = "gpu"
                        if (debugTag == "win" || debugTag == "small-row") winUniforms = GlassGpu.lastUniforms
                    }
                    canvas.restore()
                    glass.colorFilter = null
                }
            } else {
            canvas.save()
            canvas.clipPath(pillPath)
            val gpuDone = !classic && lensOn && !motionSkip && GlassGpu.available() && GlassGpu.draw(
                canvas, r, radius, srcBit, s, sx, sy,
                host.resources.displayMetrics.density, glass, pillPath,
                edgeOnly = false,
                thickDp = gp.thickDp,
                ior = gp.ior,
                bandDp = gp.band,
                fres = gp.fres,
                fullBand = fullBand,
                disp = gp.disp,
                hard = gp.hard,
                tintColor = capsuleTint,
                clarity = qyinClarity / 100f,
                ripple = if (GlassStyle.rippleOn(host.context)) 1f else 0f
            )
            gpuThisDraw = gpuDone
            lastPath = if (gpuDone) "gpu" else ""
            if (debugTag == "win" || debugTag == "small-row") winUniforms = GlassGpu.lastUniforms

            if (!gpuDone && lensOn && stripW >= 2 && stripH >= 2) {
                // 路线A：按条带逐列做柱面透镜重映射（traceRay 同 Demo），未模糊底图取样后再轻糊一遍
                val strip = obtainStrip(srcBit, sl, st, sr, sb)
                glass.shader = null
                glass.alpha = 255
                glass.colorFilter = saturate
                stripRect.set(0, 0, stripW, stripH)
                canvas.drawBitmap(strip, stripRect, r, glass)
                lastPath = "strip"
            } else if (lensOn && !gpuDone) {
                // 条带太小/异常：退回整张快照的仿射取样，别把玻璃画没
                val sh = shaderFor(frameBmp)
                val m = Matrix()
                m.setScale(1f / s, 1f / s)
                m.postTranslate(-sx, -sy)
                sh.setLocalMatrix(m)
                glass.shader = sh
                glass.alpha = 255
                glass.colorFilter = saturate
                canvas.drawRoundRect(r, radius, radius, glass)
                lastPath = "affine"
            }
            canvas.restore()
            glass.colorFilter = null
            }

            // 系统模糊做底时不铺这三层：它们整块覆盖，会把底下的实时模糊和通透感吃掉
            if (lensOn && !liveLike) {
            // 上亮下暗的薄渐变：同样的取色，观感从「色块」变成「玻璃」
            sheen.shader = sheenGradient(r)
            canvas.drawRoundRect(r, radius, radius, sheen)
            sheen.shader = null

            // 斜向反光：从左上掠过的一条冷光，比纯纵向渐变更像一块玻璃
            gloss.shader = glossGradient(r)
            canvas.drawRoundRect(r, radius, radius, gloss)
            gloss.shader = null

            // 颗粒：3% 左右的噪点，压住盒式模糊留下的色带
            grainShader?.let {
                grain.shader = it
                grain.alpha = 255
                canvas.drawRoundRect(r, radius, radius, grain)
                grain.shader = null
            }
            }
        }

        // dev-870 整理（用户定）：
        // · 折射开关关 / 没有快照可取 → 不折射，直接用胶囊颜色（fallbackColor = 底色×浓度/明度）；
        // · 折射开着 → 磨砂开（live）叠用户底色（保色），磨砂关整块折射时只留 6% 压暗。
        val colorOnly = if (live && !classic) false else
            (!usableSnapshot || (!lensOn && !fakeLive))
        fill.color = if (colorOnly) plateFallback else capsuleTint
        val tintA = android.graphics.Color.alpha(fill.color)
        val keep = if (colorOnly) tintA
            else if (liveLike) tintA
            else if (gpuThisDraw) (tintA * 0.06f).toInt().coerceIn(0, 255)
            else tintA
        fill.color = (keep shl 24) or (fill.color and 0x00FFFFFF)
        canvas.drawRoundRect(r, radius, radius, fill)
        if (debugTag == "small-row") {
            val gpDiag = runCatching { GlassStyle.gpuParams(host.context) }.getOrNull()
            val densityDiag = host.resources.displayMetrics.density
            val halfMinDiag = minOf(r.width(), r.height()) / 2f
            val bandDiag = gpDiag?.let {
                maxOf(
                    minOf(it.band * densityDiag, it.thickDp * densityDiag * 0.5f),
                    halfMinDiag * 0.42f
                )
            } ?: -1f
            drawDiag = "live=$live fake=$fakeLive lens=$lensOn " +
                "edge=${if (liveLike) 1 else 0} gpu=$gpuThisDraw path=$lastPath " +
                "full=$fullBand 横跳=$landFrameMismatch " +
                "帧=${when {
                    frameBmp != null -> "可用"
                    snapshot != null -> "横屏弃帧"
                    else -> "无"
                }} tint=#${Integer.toHexString(capsuleTint)} a=$tintA keep=$keep " +
                "band=${"%.1f".format(bandDiag)} r=${"%.1f".format(radius)}"
        }
        fill.color = (tintA shl 24) or (fill.color and 0x00FFFFFF)

        // dev-881：磨砂开时，四周折射带最后画在标题底色之上，保持透明清晰折射；
        // 底色只作用于中间磨砂区，不再把边缘带盖成一层发白的磨砂。
        liveEdgeDraw?.invoke()

        // dev-917：玻璃胶囊立体罩层放在折射带之后、描边之前 —— 顶部弧形高光压在最上层，
        // 底部内阴影+两端柱面微光让整颗胶囊像半圆截面的玻璃管，而不是一块平色板
        if (!classic) drawCylinderGlass(canvas, r, radius)

        // dev-1036 §19.194/§19.196：Qyin 光感层与指尖光晕叠在罩层之上、描边之下，文字仍由内容层覆盖
        if (qyinOn) {
            qyinFx.drawCoat(canvas, r, pillPath)
            if (qyinGlint && qyinShine > 0) {
                val glowIntensity = GlassTouchGlow.intensity()
                if (glowIntensity > 0.002f) {
                    val tx = GlassTouchGlow.pointerX() - posX
                    val ty = GlassTouchGlow.pointerY() - posY
                    qyinFx.drawGlint(
                        canvas, r, pillPath, tx, ty,
                        host.resources.displayMetrics.density, glowIntensity, qyinShine
                    )
                }
            }
        }

        if (strokeWidth > 0) canvas.drawRoundRect(r, radius, radius, stroke)

        // 液态玻璃边缘：系统模糊负责「底」，AGSL 负责弯折带（厚度、倒角高光、左右色散）。
        // 编译不过就什么都不画，退回纯系统模糊，不会变成一块黑。
        // 边缘已经由 GlassGpu 画过就别再叠一遍亮线，否则边会发白、厚一层
        if (lensOn && !edgeByGpu && !classic) {
            rimClip.reset()
            rimClip.addRoundRect(r, radius, radius, Path.Direction.CW)
            GlassEdgeRim.draw(
                canvas, r, radius, host.resources.displayMetrics.density, edgeRim, rimClip
            )
        }

        // 内侧一圈极淡的高光，只在描边里面，模拟玻璃边缘的反光
        if (strokeWidth > 0) {
            val inset = strokeWidth + 1f
            val inner = innerRect
            inner.set(r.left + inset, r.top + inset, r.right - inset, r.bottom - inset)
            val innerRadius = (radius - inset).coerceAtLeast(0f)
            sheen.shader = innerHighlightGradient(inner)
            sheen.style = Paint.Style.STROKE
            sheen.strokeWidth = 1.2f
            canvas.drawRoundRect(inner, innerRadius, innerRadius, sheen)
            sheen.style = Paint.Style.FILL
            sheen.shader = null
        }
        if (sceneLayer >= 0) canvas.restoreToCount(sceneLayer)
    }

    /** 内侧高光复用的矩形与渐变，别在 onDraw 里 new */
    private val innerRect = RectF()
    private var cInner: LinearGradient? = null
    private var innerKeyTop = Float.NaN
    private var innerKeyH = -1f

    private fun innerHighlightGradient(inner: RectF): LinearGradient {
        val cached = cInner
        if (cached != null && inner.top == innerKeyTop && inner.height() == innerKeyH) return cached
        val g = LinearGradient(
            0f, inner.top, 0f, inner.top + inner.height() * 0.5f,
            0x1FFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP
        )
        cInner = g
        innerKeyTop = inner.top
        innerKeyH = inner.height()
        return g
    }

    /** getLocationOnScreen 不含 translation，父链上的也要补上，否则动画中的玻璃会「透」错位置 */
    private fun translationSum(v: View, horizontal: Boolean): Float {
        var sum = 0f
        var cur: View? = v
        while (cur != null) {
            sum += if (horizontal) cur.translationX else cur.translationY
            cur = cur.parent as? View
        }
        return sum
    }

    /**
     * 柱面透镜逐列映射（与附件 HTML 的 traceRay 同一套公式）：
     * 输入归一化屏幕位置 x0∈[-1,1]，输出纸面上被看见的归一化位置 xp；柱外原样返回。
     */
    private fun traceRay(x0: Float, n: Float): Float {
        if (x0 <= -1f) return -1f
        if (x0 >= 1f) return 1f
        val z0 = Math.sqrt((1f - x0 * x0).coerceAtLeast(0f).toDouble()).toFloat()
        val cosI = z0
        val eta = 1f / n
        val sinT2 = eta * eta * (1f - cosI * cosI)
        if (sinT2 >= 1f) return x0
        val cosT = Math.sqrt((1f - sinT2).toDouble()).toFloat()
        val k = eta * cosI - cosT
        val dtX = k * x0
        val dtZ = -eta + k * z0
        if (Math.abs(dtZ) < 1e-9f) return x0
        val t = -z0 / dtZ
        return x0 + t * dtX
    }

    /**
     * 取（并缓存）一条已做透镜重映射的窄条：从快照条带逐列按 traceRay 算源列，
     * 水平双线性采样、竖直直通；重映射在未模糊底图上做，完成后再按设置半径轻糊一遍。
     * 只在快照身份或条带几何变化时重建，静态面板不会每帧搬像素。
     */
    private fun obtainStrip(src: Bitmap, sl: Int, st: Int, sr: Int, sb: Int): Bitmap {
        val w = sr - sl
        val h = sb - st
        val srcId = System.identityHashCode(src)
        val cached = remapBmp
        if (cached != null && remapSrcId == srcId && remapL == sl && remapT == st &&
            remapR == sr && remapB == sb && cached.width == w && cached.height == h
        ) return cached

        val srcPx = IntArray(w * h)
        src.getPixels(srcPx, 0, w, sl, st, w, h)
        val dstPx = IntArray(w * h)
        val half = w / 2f
        for (y in 0 until h) {
            val row = y * w
            for (xd in 0 until w) {
                val x0 = ((xd - half) / half).coerceIn(-1f, 1f)
                val xp = traceRay(x0, refrN)
                var xs = half + xp * half
                xs = xs.coerceIn(0f, (w - 1).toFloat() - 0.001f)
                val i0 = xs.toInt()
                val i1 = (i0 + 1).coerceAtMost(w - 1)
                val f = xs - i0
                dstPx[row + xd] = lerpColor(srcPx[row + i0], srcPx[row + i1], f)
            }
        }
        var bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(dstPx, 0, w, 0, 0, w, h)

        val density = host.resources.displayMetrics.density
        val screenW = host.resources.displayMetrics.widthPixels
        val radiusStrip = (GlassStyle.radiusDp(host.context) * density * w / screenW)
            .toInt().coerceIn(2, 30)
        bmp = SeparableBlur.blur(bmp, radiusStrip)

        remapBmp?.recycle()
        remapBmp = bmp
        remapSrcId = srcId
        remapL = sl; remapT = st; remapR = sr; remapB = sb
        return bmp
    }

    private fun lerpColor(a: Int, b: Int, f: Float): Int {
        val inv = 1f - f
        val al = ((a ushr 24) and 0xFF) * inv + ((b ushr 24) and 0xFF) * f
        val r = ((a ushr 16) and 0xFF) * inv + ((b ushr 16) and 0xFF) * f
        val g = ((a ushr 8) and 0xFF) * inv + ((b ushr 8) and 0xFF) * f
        val bl = (a and 0xFF) * inv + (b and 0xFF) * f
        return (al.toInt() shl 24) or (r.toInt() shl 16) or (g.toInt() shl 8) or bl.toInt()
    }

    // ---- 渐变对象缓存 ----
    // 以前每次 onDraw 都 new 三四个 LinearGradient：60fps 下每秒上百个对象进垃圾堆，
    // 绘制本身没变快、GC 却一直在跑。尺寸没变时直接复用，观感一个像素都不动。
    private var gradW = -1f
    private var gradH = -1f
    private var gradTop = Float.NaN
    private var cSheen: LinearGradient? = null
    private var cGloss: LinearGradient? = null
    private var cFallbackSheen: LinearGradient? = null

    private fun geomChanged(r: RectF): Boolean =
        r.width() != gradW || r.height() != gradH || r.top != gradTop

    private fun remember(r: RectF) {
        gradW = r.width()
        gradH = r.height()
        gradTop = r.top
    }

    // ---------------- dev-917：半圆柱玻璃立体罩层 ----------------
    private var cCylBody: LinearGradient? = null
    private var cCylTop: LinearGradient? = null
    private var cCylBottom: LinearGradient? = null
    private var cCylSide: LinearGradient? = null
    private var cylW = Float.NaN
    private var cylH = Float.NaN
    private var cylTop = Float.NaN

    private fun cylGeomChanged(r: RectF): Boolean =
        r.width() != cylW || r.height() != cylH || r.top != cylTop

    private fun rememberCyl(r: RectF) {
        cylW = r.width()
        cylH = r.height()
        cylTop = r.top
    }

    private val cylTopRect = RectF()
    private val cylBotRect = RectF()

    private fun drawCylinderGlass(canvas: Canvas, r: RectF, radius: Float) {
        val h = r.height()
        val w = r.width()
        if (w <= 2f || h <= 2f) return
        if (cylGeomChanged(r)) {
            rememberCyl(r)
            cCylBody = null
            cCylTop = null
            cCylBottom = null
            cCylSide = null
        }

        // dev-918：小胶囊/无快照（live 真模糊）分支不会在上面的 snapshot 块里建 pillPath，
        // 这里按当前 r 重建一次，避免 clipPath 裁到空路径把立体罩层整体裁没
        pillPath.reset()
        pillPath.addRoundRect(r, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(pillPath)

        // 1) 纵向柱面明暗：顶边亮带 → 上半高光带 → 中部透明 → 下半逐渐压暗 → 底部内阴影
        val bodyG = cCylBody ?: LinearGradient(
            0f, r.top, 0f, r.bottom,
            intArrayOf(
                0x55FFFFFF.toInt(), 0x2EFFFFFF, 0x12FFFFFF, 0x00FFFFFF,
                0x08000000, 0x26000000, 0x4A000000.toInt(), 0x5C000000
            ),
            floatArrayOf(0f, 0.07f, 0.20f, 0.42f, 0.62f, 0.82f, 0.94f, 1f),
            Shader.TileMode.CLAMP
        ).also { cCylBody = it }
        cylBody.shader = bodyG
        cylBody.style = Paint.Style.FILL
        cylBody.alpha = 255
        canvas.drawRect(r, cylBody)

        // 2) 左右两端柱面反光：中间透明，靠两端略亮，强化胶囊是半圆截面
        val side = cCylSide
            ?: LinearGradient(
                r.left, r.top, r.right, r.top,
                intArrayOf(0x26FFFFFF, 0x00FFFFFF, 0x00FFFFFF, 0x1CFFFFFF),
                floatArrayOf(0f, 0.09f, 0.91f, 1f),
                Shader.TileMode.CLAMP
            ).also { cCylSide = it }
        cylBody.shader = cCylSide
        canvas.drawRect(r, cylBody)

        // 3) 顶部弧形高光：只在上半区描一条横向渐隐的亮弧（两端淡、中间亮）
        val insetTop = (h * 0.032f).coerceIn(1.5f, 5f)
        val rrTop = (radius - insetTop).coerceAtLeast(0f)
        cylTopRect.set(r.left + insetTop, r.top + insetTop, r.right - insetTop, r.bottom - insetTop)
        val rr = cylTopRect
        val topArc = cCylTop
            ?: LinearGradient(
                r.left, r.top, r.right, r.top,
                intArrayOf(0x00FFFFFF, 0x99FFFFFF.toInt(), 0xE6FFFFFF.toInt(), 0x99FFFFFF.toInt(), 0x00FFFFFF),
                floatArrayOf(0f, 0.14f, 0.42f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            ).also { cCylTop = it }
        cylArc.shader = topArc
        cylArc.strokeWidth = (h * 0.028f).coerceIn(1.2f, 5.5f)
        cylArc.alpha = 255
        canvas.save()
        canvas.clipRect(r.left, r.top, r.right, r.top + h * 0.52f)
        canvas.drawRoundRect(rr, rrTop, rrTop, cylArc)
        canvas.restore()

        // 4) 底部内反光：下缘细冷光，和上方亮弧呼应出厚度
        val insetBot = (h * 0.036f).coerceIn(1.5f, 5.5f)
        val rrBot = (radius - insetBot).coerceAtLeast(0f)
        cylBotRect.set(r.left + insetBot, r.top + insetBot, r.right - insetBot, r.bottom - insetBot)
        val rb = cylBotRect
        val botArc = cCylBottom
            ?: LinearGradient(
                r.left, r.top, r.right, r.top,
                intArrayOf(0x00D8F0FF, 0x4DD8F0FF, 0x7AD8F0FF, 0x4DD8F0FF, 0x00D8F0FF),
                floatArrayOf(0f, 0.18f, 0.5f, 0.82f, 1f),
                Shader.TileMode.CLAMP
            ).also { cCylBottom = it }
        cylArc.shader = botArc
        cylArc.strokeWidth = (h * 0.020f).coerceIn(1f, 4f)
        canvas.save()
        canvas.clipRect(r.left, r.top + h * 0.62f, r.right, r.bottom)
        canvas.drawRoundRect(rb, rrBot, rrBot, cylArc)
        canvas.restore()

        canvas.restore()
    }

    private fun sheenGradient(r: RectF): LinearGradient {
        val cached = cSheen
        if (cached != null && !geomChanged(r)) return cached
        val g = LinearGradient(
            0f, r.top, 0f, r.bottom,
            intArrayOf(0x24FFFFFF, 0x0DFFFFFF, 0x1A000000, 0x33000000),
            floatArrayOf(0f, 0.42f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        cSheen = g
        remember(r)
        return g
    }

    private fun glossGradient(r: RectF): LinearGradient {
        val cached = cGloss
        if (cached != null && !geomChanged(r)) return cached
        val g = LinearGradient(
            r.left, r.top, r.right, r.bottom,
            intArrayOf(0x1FFFFFFF, 0x0BFFFFFF, 0x00FFFFFF, 0x08FFFFFF),
            floatArrayOf(0f, 0.30f, 0.66f, 1f),
            Shader.TileMode.CLAMP
        )
        cGloss = g
        remember(r)
        return g
    }

    private fun fallbackSheenGradient(r: RectF): LinearGradient {
        val cached = cFallbackSheen
        if (cached != null && r.height() == gradH && r.top == gradTop) return cached
        val g = LinearGradient(
            0f, r.top, 0f, r.bottom,
            intArrayOf(0x1FFFFFFF, 0x08FFFFFF, 0x1A000000, 0x2E000000),
            floatArrayOf(0f, 0.45f, 0.75f, 1f),
            Shader.TileMode.CLAMP
        )
        cFallbackSheen = g
        return g
    }

    /** 96×96 静态噪点，给磨砂一点颗粒感；只造一次，之后重复平铺 */    private fun noiseShader(): BitmapShader? = runCatching {
        val n = 96
        val px = IntArray(n * n)
        val rnd = Random(7)
        for (i in px.indices) {
            val v = 128 + rnd.nextInt(-26, 27)
            // alpha 单独留小：叠上去只是细颗粒，不会把画面弄脏
            px[i] = (0x1A000000.toInt()) or (v shl 16) or (v shl 8) or v
        }
        val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        bmp.setPixels(px, 0, n, 0, 0, n, n)
        BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }.getOrNull()

    private fun shaderFor(bitmap: android.graphics.Bitmap): BitmapShader {
        val cached = shader
        if (cached != null && shaderSource === bitmap) return cached
        val created = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader = created
        shaderSource = bitmap
        return created
    }

    /**
     * 窗口背景模糊区域按背景 Drawable 的 outline 裁切（AOSP 约定）。
     * 默认 outline 是矩形，于是四角会露出一块方形模糊板；把 outline 设成和绘制一致的胶囊圆角，
     * 系统就会沿胶囊弧面裁掉四角。
     */
    override fun getOutline(outline: android.graphics.Outline) {
        val r = RectF(bounds)
        if (r.width() <= 0f || r.height() <= 0f) {
            outline.setEmpty()
            return
        }
        val radius = if (fixedRadiusPx > 0f) {
            fixedRadiusPx.coerceAtMost(minOf(r.width(), r.height()) / 2f)
        } else {
            (r.height() / 2f).coerceAtMost(r.width() / 2f)
        }
        outline.setRoundRect(bounds, radius)
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        glass.alpha = alpha
        stroke.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fill.colorFilter = colorFilter
        glass.colorFilter = colorFilter
        stroke.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    /** 本次 draw 是否真的画出了 AGSL 玻璃（gpuDone 是块内局部变量，后面要用） */
    private var gpuThisDraw = false
    private var glowRegistered = false

    companion object {
        /** 最近一次真正的绘制路径，只给诊断看：gpu / strip / affine / empty */
        @Volatile
        var lastPath = ""

        /** 最近一次磨砂中间层走法：快照 / 系统 / 空 */
        @Volatile
        var lastFrostedMode = ""

        /** 宿主单窗/岛窗（debugTag=plate）最近一次磨砂层来源：系统 / 快照 / 空 */
        @Volatile
        var lastPlateFrostedMode = ""

        /** 宿主大胶囊一行一窗（debugTag=bigrow）最近一次磨砂层来源与绘制次数 */
        @Volatile
        var lastBigRowFrostedMode = ""
        @Volatile
        var bigRowDrawCount = 0
        @Volatile
        var bigRowLastW = 0f
        @Volatile
        var bigRowLastH = 0f
        /** dev-1042：宿主行 bigrow 最近一次真正 draw 的屏幕坐标 / 坐标来源（prov=posProvider，fb=旧 fallback） */
        @Volatile
        var bigRowLastDrawPos = "未画"
        @Volatile
        var bigRowLastPosSrc = "-"
        @Volatile
        var bigRowLastDrawAt = 0L

        /** 行级（窄胶囊）被画了多少次、其中多少次没图 —— 只给诊断看 */
        @Volatile
        var rowDrawCount = 0

        @Volatile
        var rowSnapMissing = 0

        /** 窗口入口（HostRowWindow 的 windowPill）画了多少次、最后一次的尺寸 */
        @Volatile
        var winDrawCount = 0

        @Volatile
        var winSnapMissing = 0

        @Volatile
        var winLastW = 0f

        @Volatile
        var winLastH = 0f

        /** 行入口（capsulePlate）画了多少次 */
        @Volatile
        var plateDrawCount = 0

        @Volatile
        var plateSnapMissing = 0

        @Volatile
        var plateLastW = 0f

        /** 窗口入口最后一次真正喂给 shader 的常量 */
        @Volatile
        var winUniforms = ""

        /** dev-1197 §19.351：横屏宿主仍拿到竖屏帧时跳过快照/AGSL 采样的次数与末帧尺寸 */
        @Volatile
        var landFrameSkipCount = 0

        @Volatile
        var landFrameLastInfo = ""

        @Volatile
        var landSkipInfoAt = 0L

        /** dev-1020：窗口玻璃最近一次 draw 的屏幕坐标/材质分支/帧源，收起后仍保留 */
        @Volatile
        var winLastPos = "未画"

        @Volatile
        var winLastMode = "未画"

        @Volatile
        var winLastDrawAt = 0L

        /** 任意来源的绘制次数 / 最后一次尺寸 / 哪来的 / 其中多少次没图 */
        @Volatile
        var anyDrawCount = 0

        @Volatile
        var anySnapMissing = 0

        @Volatile
        var anyLastW = 0f

        @Volatile
        var anyLastH = 0f

        @Volatile
        var anyLastTag = ""

        /** 最近几次绘制（尺寸:来源[:无图]），新的在前 */
        val recent = java.util.ArrayList<String>()
    }
}