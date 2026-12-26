package com.example.dynamicislandxposed

import android.content.Context
import android.os.SystemClock

/**
 * dev-841：胶囊底下「是亮底还是暗底」的裁决口 —— 字色跟着它翻。
 *
 * 优先级（12-16 调整：实测状态栏明暗不准，改成截图为准）：
 *  1. **截图信号（准）**：App 进程用无障碍 `takeScreenshot` 单次拍一张，
 *     只量胶囊矩形 5×3 个点的平均亮度。不进玻璃那条重流水线（不缩放/不模糊/不分享）。
 *  2. **状态栏信号（兜底）**：拿不到截图（无障碍没开）才用。模块注入在 SystemUI 里，
 *     钩 `DarkIconDispatcherImpl.applyDarkIntensity`——系统判「状态栏图标该黑该白」。
 *     它只是应用给状态栏区域的「申报」，不是像素（微博黑顶栏 + 白页面就是反例），
 *     所以只配当个零成本的后备；它变化时还兼当「该重新拍一张了」的触发器。
 *  3. 都没有 → 调用方退回 [GlassStyle.light] 的老口径（色卡 + 浓度 + 中性灰）。
 */
object ToneSignal {

    /** 状态栏信号：true = 浅底（深色图标），false = 深底 */
    @Volatile private var barLight: Boolean? = null
    @Volatile private var barAt = 0L
    @Volatile private var barSrc = ""

    @Volatile var barHits = 0
        private set

    /** 截图信号 */
    @Volatile private var shotLight: Boolean? = null
    @Volatile private var shotAt = 0L

    @Volatile var shotHits = 0
        private set
    @Volatile var shotErr = ""
        private set

    /** 宿主进程：钩到的类名（只给诊断看） */
    @Volatile var barHookName = ""

    /** 截图信号的有效期：过期就再补拍一张 */
    private const val SHOT_TTL = 30_000L

    /**
     * dev-1005：非 root 且使用壁纸源时，字色只跟常驻壁纸走。
     * dev-1044：关闭壁纸源后，无障碍单次取色/状态栏信号仍可服务字色；慢帧不进入玻璃纹理。
     */
    fun wallpaperOnly(): Boolean {
        if (RootShell.cachedSuAvailable() || GlassSnapshot.stripFresh(3_000L)) return false
        val ctx = runCatching { Hooks.currentApplicationOrNull() }.getOrNull() ?: return false
        return runCatching { GlassStyle.wallpaperSourceEnabled(ctx) }.getOrDefault(false)
    }

    /** 状态栏明暗（宿主钩子 / 宿主直连推过来） */
    fun setBar(light: Boolean, src: String) {
        barHits++
        barSrc = src
        val changed = barLight != light
        barLight = light
        barAt = SystemClock.elapsedRealtime()
        if (changed && !wallpaperOnly()) {
            // 状态栏明暗翻转 = 多半切了应用/页面：旧截图作废，等下一次轮询重拍
            shotAt = 0L
            GlassStyle.onToneChanged()
        }
    }

    /** 开关切换/关闭壁纸快照时清掉旧字色信号 */
    fun clearShot() {
        shotLight = null
        shotAt = 0L
        shotErr = ""
    }

    /** 截图量出来的明暗（App 进程） */
    fun setShot(light: Boolean) {
        shotHits++
        shotErr = ""
        val changed = shotLight != light
        shotLight = light
        shotAt = SystemClock.elapsedRealtime()
        if (changed) GlassStyle.onToneChanged()
    }

    fun noteShotError(err: String) {
        shotErr = err
    }

    /**
     * dev-899：点开花/建行前先把当前界面的明暗刷新出来。
     *
     * 以前 ToneSignal 的 shotLight 有效 30 秒，期间换了页面也继续用旧值，
     * 新行第一帧按旧色画，等 400ms ticker 或下一张 tone shot 才慢慢翻色。
     * 这里直接采样 GlassSnapshot 最新一帧里胶囊将要出现的顶部区域，立刻 setShot，
     * 宿主进程也同步一份；随后建行时 applyTextContrastFor 会直接拿到正确字色。
     */
    fun prefetchNow(ctx: Context): Boolean {
        val app = ctx.applicationContext ?: ctx
        val dm = app.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        if (w <= 0 || h <= 0) return false
        val left = (w * 0.12f).toInt()
        val right = (w * 0.88f).toInt()
        val bottom = (220f * dm.density).toInt().coerceIn(1, h)
        val light = runCatching {
            GlassStyle.sampledLightFor(app, null, left, 0, right, bottom)
        }.getOrNull()
        if (light != null) {
            setShot(light)
            runCatching { HostBigDirect.pushTone(light) }
            // 壁纸还没读到时补一次；已缓存时 requestShot 内部会直接跳过
            runCatching { LiveWindowA11yService.requestShot() }
            return true
        }
        // dev-1005：非 root 字色只跟壁纸走 —— 不调 tone 截屏，只催一下壁纸快照
        if (wallpaperOnly()) {
            runCatching { GlassSnapshot.ensureFresh(app) }
            runCatching { LiveWindowA11yService.requestShot() }
            return false
        }
        // dev-955：背景快照关时 GlassSnapshot 整条抓帧链都不跑（toneFrame 恒空），
        // 这里永远采不到像素，以前是直接 return false —— 于是「建行前把明暗刷出来」
        // 这条路上什么都没有，只能等通知监听 5 秒轮询补拍。
        // 改成直接发起一次按需截图（内部 2 秒节流、要无障碍活着），
        // 回调里 setShot + pushTone 后，行会被 onToneChanged 重刷成正确字色。
        if (!runCatching { GlassStyle.snapshotEnabled(app) }.getOrDefault(false)) {
            val fired = runCatching {
                LiveWindowA11yService.requestToneShot("建行前")
            }.getOrDefault(false)
            if (fired) {
                runCatching {
                    IslandTapDiag.recordEvent(
                        app, "TONE", "建行前补拍", "App", "快照关采样为空→requestToneShot"
                    )
                }
            }
            return fired
        }
        // 快照开着但还没有可用帧：老口径，唤醒抓帧等下一帧
        runCatching { GlassSnapshot.wakeFrames(1500L) }
        runCatching { LiveWindowA11yService.requestShot() }
        return false
    }

    fun barValue(): Boolean? = barLight

    private fun shotValid(): Boolean {
        if (shotLight == null || shotAt <= 0L) return false
        // dev-1005：壁纸字色常驻，不按 30 秒过期
        if (wallpaperOnly()) return true
        return SystemClock.elapsedRealtime() - shotAt <= SHOT_TTL
    }

    /**
     * 当前生效的明暗：**截图为准**（有时效），截图没有/过期才看状态栏信号（状态量，拿到就一直算数）。
     */
    fun current(): Boolean? {
        if (shotValid()) return shotLight
        // 非 root：字色只认壁纸采样，不吃宿主状态栏明暗信号
        if (wallpaperOnly()) return null
        barLight?.let { return it }
        return null
    }

    /** 截图旧了或没有 —— 该补拍一张（非 root 永远不补拍，字色跟壁纸走） */
    fun wantShot(): Boolean = if (wallpaperOnly()) false else !shotValid()

    fun diag(): String {
        val now = SystemClock.elapsedRealtime()
        val shot = shotLight?.let {
            val age = if (shotAt > 0L) "${now - shotAt}ms前" else "已作废"
            (if (it) "浅" else "深") + "（$age 共${shotHits}张）"
        } ?: "无"
        val bar = barLight?.let {
            (if (it) "浅" else "深") + "（${now - barAt}ms前 源=$barSrc 命中$barHits 钩=${barHookName.ifBlank { "-" }}）"
        } ?: "无"
        val cur = when {
            shotValid() -> if (wallpaperOnly()) "壁纸" else "截图"
            wallpaperOnly() -> "配置色"
            barLight != null -> "状态栏"
            else -> "配置色"
        }
        return "明暗信号：取=$cur ｜ 截图=" + (if (wallpaperOnly()) "关(非root跟壁纸)" else shot) + " ｜ 状态栏=$bar" +
            (if (shotErr.isNotBlank()) " 截图错=$shotErr" else "")
    }
}