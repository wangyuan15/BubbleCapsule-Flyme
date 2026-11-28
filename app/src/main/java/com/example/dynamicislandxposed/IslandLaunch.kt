package com.example.dynamicislandxposed

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * 统一的「点消息 → 跳应用」出口。
 *
 * 1. 聚合推送（魅族推送服务 com.meizu.cloud 等）的 contentIntent 往往是推送服务
 *    自己创建的，直接 send() 到不了目标应用 —— 这类（[IslandMessage.push]）优先按
 *    真实包名拉起。
 * 2. 跳转统一走魅族小窗：先试 Flyme 私有 `WindowManagerExt#setStartWindowMode(pkg)`，
 *    失败再退标准 freeform（`setLaunchBounds` + windowingMode=5），
 *    两者都不支持就普通全屏启动（参考 flymebobo-next 的 makeFreeformOptions）。
 */
object IslandLaunch {

    private const val TAG = "DynamicIsland"
    private const val WINDOWING_MODE_FULLSCREEN = 1
    private const val WINDOWING_MODE_FREEFORM = 5

    /** SystemUI 里的小窗跳转回执时间戳：用来判断宿主到底动了没有 */
    @Volatile
    private var miniAckAt = 0L

    fun markMiniAck(started: Boolean = true, reason: String = "") {
        miniStarted = started
        miniReason = reason
        miniAckAt = android.os.SystemClock.elapsedRealtime()
    }

    /** 宿主回执里说的：它到底把应用拉起来了没有 */
    @Volatile
    private var miniStarted = false

    @Volatile
    private var miniReason = ""

    fun open(
        context: Context,
        pending: PendingIntent?,
        pkg: String,
        preferPackage: Boolean = false
    ): Boolean {
        val mini = runCatching { IslandPrefs.jumpSmallWindow(context) }.getOrDefault(true)
        IslandTapDiag.record(context, "open pkg=$pkg mini=$mini pending=${pending != null}")
        // 小窗只有 SystemUI 进程调得动（START_TASKS_FROM_RECENTS），先交给宿主；
        // 900ms 没有回执说明 SystemUI 里没装 hook，再在 App 进程里普通跳转兜底
        if (mini && pkg.isNotBlank() && hostedMiniJump(context, pkg, pending)) return true
        // 这条 PI 是目标应用自己创建的：优先发它，能带 deeplink 进具体页面
        val creator = runCatching { pending?.creatorPackage }.getOrNull()
        if (creator != null && creator == pkg && pending != null) {
            if (sendPending(context, pending, pkg, mini)) return true
        }
        if (preferPackage && launchPackage(context, pkg, mini)) return true
        if (pending != null && creator != pkg) {
            if (sendPending(context, pending, pkg, mini)) return true
            Log.d(TAG, "pending send failed for $pkg, fallback to launch")
        }
        return launchPackage(context, pkg, mini)
    }

    /** 交给 SystemUI 宿主以小窗打开；宿主不在（900ms 无回执）就本地兜底 */
    private fun hostedMiniJump(context: Context, pkg: String, pending: PendingIntent?): Boolean {
        val hostEnabled = runCatching { IslandPrefs.systemUiHost(context) }.getOrDefault(false)
        if (!hostEnabled) return false
        miniAckAt = 0L
        IslandTapDiag.record(context, "交给 SystemUI 小窗 $pkg")
        IslandBridge.miniJump(context, pkg, pending)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            val acked = miniAckAt != 0L
            if (acked && miniStarted) return@postDelayed
            val why = when {
                acked -> "宿主启动失败($miniReason)"
                else -> "宿主无回执"
            }
            IslandTapDiag.record(context, "$why，本地跳转 $pkg")
            // 本地兜底：先试普通拉起（App 有悬浮窗在屏，通常放行），再试 PendingIntent
            if (launchPackage(context, pkg, mini = false)) return@postDelayed
            if (pending != null && runCatching { pending.send() }.isSuccess) return@postDelayed
            IslandTapDiag.record(context, "本地跳转也失败 $pkg")
        }, 600L)
        return true
    }

    /** 按包名拉起应用主界面；带 SYSTEM_ALERT_WINDOW 的应用允许在后台 startActivity */
    fun launchPackage(context: Context, pkg: String, mini: Boolean = true): Boolean {
        if (pkg.isBlank()) return false
        val launch = runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }
            .getOrNull() ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val opts = runCatching { makeOptions(context, pkg, mini) }.getOrNull()
        return runCatching {
            if (opts != null) context.startActivity(launch, opts) else context.startActivity(launch)
            scheduleClearFlymeMini(context, pkg, mini)
            true
        }.getOrElse {
            Log.d(TAG, "launch $pkg failed: ${it.message}")
            runCatching { context.startActivity(launch) }.isSuccess
        }
    }

    /** 通知里带 http(s) 链接时，退回浏览器打开，总比点了没反应强 */
    fun openUrl(context: Context, url: String): Boolean {
        if (url.isBlank()) return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 小窗

    private fun sendPending(
        context: Context,
        pending: PendingIntent,
        pkg: String,
        mini: Boolean
    ): Boolean {
        val opts = runCatching { makeOptions(context, pkg, mini) }.getOrNull()
        val ok = if (opts != null) {
            runCatching { pending.send(context, 0, null, null, null, null, opts) }.isSuccess
        } else {
            runCatching { pending.send() }.isSuccess
        }
        if (ok) scheduleClearFlymeMini(context, pkg, mini)
        return ok
    }

    /**
     * 魅族小窗优先：`flyme.view.WindowManagerExt#setStartWindowMode(pkg)` 是 Flyme
     * 自己的入口，配合 bundle 里的 `start_windowmode=true` 才会以悬浮小窗打开。
     * 非 Flyme 设备退到标准 freeform 的 launchBounds。
     */
    private fun makeOptions(context: Context, pkg: String, mini: Boolean): Bundle? {
        val opts = runCatching { ActivityOptions.makeBasic() }.getOrNull() ?: return null
        if (!mini) {
            setWindowingMode(opts, WINDOWING_MODE_FULLSCREEN)
            backgroundStartMode(opts)
            clearFlymeMini(context, pkg)
            return opts.toBundle()
        }
        if (prepareFlymeMini(context, pkg)) {
            backgroundStartMode(opts)
            val bundle = opts.toBundle()
            bundle.putBoolean("start_windowmode", true)
            return bundle
        }
        // 标准 freeform：屏幕的 7.5% ~ 92.5% 宽、17.5% ~ 82.5% 高，避开状态栏和导航条
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val rect = Rect(
            Math.round(0.075f * w), Math.round(0.175f * h),
            Math.round(0.925f * w), Math.round(0.825f * h)
        )
        runCatching { opts.setLaunchBounds(rect) }
        setWindowingMode(opts, WINDOWING_MODE_FREEFORM)
        backgroundStartMode(opts)
        return opts.toBundle()
    }

    private fun setWindowingMode(opts: ActivityOptions, mode: Int) {
        runCatching {
            ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Integer.TYPE)
                .invoke(opts, mode)
        }
    }

    /** 允许 PendingIntent 在后台启动 Activity（Android 14 起必须显式打开这一档） */
    private fun backgroundStartMode(opts: ActivityOptions) {
        if (Build.VERSION.SDK_INT >= 34) {
            runCatching { opts.setPendingIntentBackgroundActivityStartMode(1) }
        } else {
            runCatching {
                ActivityOptions::class.java
                    .getMethod("setPendingIntentBackgroundActivityStartMode", Integer.TYPE)
                    .invoke(opts, 1)
            }
        }
    }

    private fun prepareFlymeMini(context: Context, pkg: String): Boolean = runCatching {
        val cls = Class.forName("flyme.view.WindowManagerExt")
        val inst = cls.getMethod("getInstance", Context::class.java).invoke(null, context)
        cls.getMethod("setStartWindowMode", String::class.java).invoke(inst, pkg)
        true
    }.getOrDefault(false)

    private fun clearFlymeMini(context: Context, pkg: String) {
        runCatching {
            val cls = Class.forName("flyme.view.WindowManagerExt")
            val inst = cls.getMethod("getInstance", Context::class.java).invoke(null, context)
            runCatching {
                cls.getMethod("setStartWindowMode", String::class.java, Boolean::class.javaPrimitiveType)
                    .invoke(inst, pkg, false)
            }.onFailure {
                cls.getMethod("setStartWindowMode", String::class.java).invoke(inst, pkg)
            }
        }
    }

    /** 小窗标记会留在系统里，3 秒后清掉，避免下次普通启动也变成小窗 */
    private fun scheduleClearFlymeMini(context: Context, pkg: String, mini: Boolean) {
        if (!mini || pkg.isBlank()) return
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            clearFlymeMini(context, pkg)
        }, 3000L)
    }
}
