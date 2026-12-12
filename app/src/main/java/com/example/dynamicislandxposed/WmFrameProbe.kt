package com.example.dynamicislandxposed

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.WeakHashMap

/**
 * 系统框架（system_server）侧的窗框探针。
 *
 * 为什么走到这一步：
 * - SystemUI 进程里 88 扇窗全扫过，桌面那张实况卡一扇都不在里面；
 * - `dumpsys window` 被 Flyme 裁掉了 mFrame，只留 mAttrs；
 * - `dumpsys input` 在 Flyme 上也把窗口表整段删了（dev-529 实测「表里没有 Window #」）；
 * - 无障碍用户不开，把探针装进画卡那个进程（Aicy / 系统界面）又要改作用域。
 *
 * system_server 的 WindowState 是唯一「所有进程的窗都在它手里」的地方：
 * 挂 setWindowFrames / getFrame，就能拿到每一扇窗的真实像素框和 mAttrs.packageName。
 * 只读，只在 `系统框架` 已经在模块作用域里时才生效；没勾就是一行「没装载」，不影响别的。
 *
 * 每 800ms 心跳一次，把当前算出来的卡底报给 App（0 = 没有卡片窗），
 * 顺便带一行「谁在这一带开窗」的说明，诊断里能直接看出是不是那张卡。
 */
object WmFrameProbe {

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    /** WindowState → 它最近一次的框。弱引用，窗没了就自动掉 */
    private val entries = WeakHashMap<Any, Entry>()

    private var context: Context? = null
    private var hookCount = 0

    private class Entry(
        var l: Int,
        var t: Int,
        var r: Int,
        var b: Int,
        var pkg: String,
        var type: Int,
        var at: Long
    )

    /** 装载自检：失败也要把原因发回 App，否则诊断里只有一句「没装载」，分不清是哪一步断的 */
    @Volatile
    private var state = "未尝试"

    fun install(cl: ClassLoader) {
        state = "开始装载"
        context = systemContext()
        if (context == null) state = "拿不到 systemContext"
        val cls = Hooks.findClass("com.android.server.wm.WindowState", cl) ?: run {
            state = "找不到 WindowState（cl=${cl.javaClass.simpleName}）"
            Hooks.log("wm: 找不到 WindowState")
            sendHello()
            return
        }
        var n = 0
        for (m in cls.declaredMethods) {
            if (m.isSynthetic) continue
            when (m.name) {
                "setWindowFrames", "setFrame", "setFrames", "layoutFrame" -> {
                    if (Hooks.hookMethod(m) { p -> onTouched(p, true) }) n++
                }
                // getFrame 被输入链路高频调用：它既是「这扇窗还在」的心跳，也是最稳的取值点
                "getFrame", "getVisibleBounds", "getBounds" -> {
                    if (Hooks.hookMethod(m) { p -> onTouched(p, false) }) n++
                }
                "removeIfPossible", "removeImmediately" -> {
                    if (Hooks.hookMethod(m) { p -> onRemoved(p) }) n++
                }
            }
        }
        hookCount = n
        state = "hooks=$n"
        sendHello()
        startBeat()
        Hooks.log("wm: WindowState hooks=$n")
    }

    // ---------------------------------------------------------------- 钩子

    /** 通知栏窗的 WindowState：只认一次，之后每拍直接问它，避免 entries 增删导致「没见/显/隐」乱跳 */
    @Volatile
    private var shadeWs: java.lang.ref.WeakReference<Any>? = null

    private fun onTouched(p: HookParam, setter: Boolean) {
      try {
        val ws = p.thisObject ?: return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val e = entries[ws]
            // 高频采样节流：同一扇窗 200ms 内只记一次，避免 getFrame 每帧都进来
            if (e != null && now - e.at < 200L && e.b > 0) return
            val target = e ?: Entry(0, 0, 0, 0, "", 0, now).also { entries[ws] = it }
            val ok = readFromArgs(target, p)
                || readFromResult(target, p)
                || readFromWindowState(target, ws)
            if (ok) {
                target.at = now
                target.pkg = attrsPkg(ws)
                target.type = attrsType(ws)
            }
        }
      } catch (_: Throwable) {
        // 钩子里的任何异常都不能漏进 system_server
      }
    }

    private fun onRemoved(p: HookParam) {
        try {
            val ws = p.thisObject ?: return
            synchronized(lock) { entries.remove(ws) }
        } catch (_: Throwable) {
        }
    }

    private fun readFromArgs(e: Entry, p: HookParam): Boolean {
        val args = p.args ?: return false
        if (args.size == 4 && args.all { it is Int }) {
            e.l = args[0] as Int; e.t = args[1] as Int
            e.r = args[2] as Int; e.b = args[3] as Int
            return true
        }
        // setWindowFrames(WindowFrames frames, ...) / 带 Rect 的调用
        for (a in args) {
            if (a is android.graphics.Rect) {
                if ((a.right - a.left) <= 0) continue
                e.l = a.left; e.t = a.top; e.r = a.right; e.b = a.bottom
                return true
            }
            val f = Hooks.getObjectField(a ?: continue, "mFrame") as? android.graphics.Rect ?: continue
            if ((f.right - f.left) <= 0) continue
            e.l = f.left; e.t = f.top; e.r = f.right; e.b = f.bottom
            return true
        }
        return false
    }

    private fun readFromResult(e: Entry, p: HookParam): Boolean {
        val r = p.result as? android.graphics.Rect ?: return false
        if ((r.right - r.left) <= 0) return false
        e.l = r.left; e.t = r.top; e.r = r.right; e.b = r.bottom
        return true
    }

    private fun readFromWindowState(e: Entry, ws: Any): Boolean {
        val frames = Hooks.getObjectField(ws, "mWindowFrames") ?: return false
        val f = Hooks.getObjectField(frames, "mFrame") as? android.graphics.Rect ?: return false
        if ((f.right - f.left) <= 0) return false
        e.l = f.left; e.t = f.top; e.r = f.right; e.b = f.bottom
        return true
    }

    private fun attrsPkg(ws: Any): String {
        val attrs = Hooks.getObjectField(ws, "mAttrs") ?: return ""
        return runCatching {
            (attrs as android.view.WindowManager.LayoutParams).packageName?.toString().orEmpty()
        }.getOrDefault("")
    }

    private fun attrsType(ws: Any): Int {
        val attrs = Hooks.getObjectField(ws, "mAttrs") ?: return 0
        return runCatching { (attrs as android.view.WindowManager.LayoutParams).type }.getOrDefault(0)
    }

    /**
     * 这扇窗归谁：mOwnerUid（窗口 uid）+ mSession.mUid/mPid（真正 addWindow 的那个进程）。
     * pkg 为空时靠它认人——实况卡那种窗 attrs 里常常不带包名。
     */
    private fun ownerHint(ws: Any): String = runCatching {
        val uid = Hooks.getObjectField(ws, "mOwnerUid") as? Int ?: -1
        val sess = Hooks.getObjectField(ws, "mSession")
        val suid = sess?.let { Hooks.getObjectField(it, "mUid") as? Int } ?: -1
        val pid = sess?.let { Hooks.getObjectField(it, "mPid") as? Int } ?: -1
        val name = if (suid > 0) runCatching {
            context?.packageManager?.getNameForUid(suid)
        }.getOrNull().orEmpty().substringAfterLast(':').take(12) else ""
        "u$uid/s$suid/p$pid${if (name.isEmpty()) "" else "/$name"}"
    }.getOrDefault("u?")

    // ---------------------------------------------------------------- 心跳

    private fun startBeat() {
        main.post(object : Runnable {
            override fun run() {
                runCatching { publish() }
                main.postDelayed(this, 800L)
            }
        })
    }

    private fun publish() {
        val ctx = context ?: return
        val dm = ctx.resources.displayMetrics
        val screenW = dm.widthPixels
        val base = runCatching {
            val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) ctx.resources.getDimensionPixelSize(id) else 84
        }.getOrDefault(84)
        val topMax = base + (140 * dm.density).toInt()
        val botMin = base + (30 * dm.density).toInt()
        val botMax = base + (230 * dm.density).toInt()

        var best = 0
        var seen = 0
        var shadeSeen = false
        var shadeVis = false
        var shadeFrame = ""
        val sb = StringBuilder()
        val bigs = StringBuilder()
        // 自定义类型窗（ty>=2000，Flyme 的浮层都在这段）：不看宽高比例，原样记「谁开的」。
        // 实况卡那扇是 880x182，比 90% 屏宽窄，正是被上面那道筛子漏掉的。
        val cust = StringBuilder()
        synchronized(lock) {
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val (ws, e) = it.next()
                // 通知栏窗（ty2040）就是实况卡那层浮层：卡片展开时它在屏，收起后不可见。
                // 必须在「不可见就删」之前取，否则收起态永远看不到这一条。
                if (e.type == 2040 && shadeWs?.get() == null) {
                    shadeWs = java.lang.ref.WeakReference(ws)
                }
                if (e.b <= 0 || !visible(ws)) {
                    it.remove()
                    continue
                }
                val w = e.r - e.l
                val h = e.b - e.t
                if (e.type >= 2000 && cust.length < 240) {
                    cust.append(if (e.pkg.isEmpty()) "?" else e.pkg.substringAfterLast('.').take(16))
                        .append('|').append(e.type).append('|').append(w).append('x').append(h)
                        .append('@').append(e.t).append('|').append(ownerHint(ws)).append(' ')
                }
                if (e.pkg.isEmpty() || e.pkg == BuildConfig.APPLICATION_ID) continue
                if (w >= screenW * 0.9f && h >= 480 && e.t <= base + (60 * dm.density).toInt()) {
                    // 整屏/近整屏的浮层：实况卡整屏挡住触摸时，就是这类窗在吃事件，
                    // 记下包名就能知道该把探针装进哪个进程
                    if (bigs.length < 260) bigs.append(e.pkg.take(26)).append(' ').append(w)
                        .append('x').append(h).append('@').append(e.t).append('|')
                }
                if (w < screenW * 0.9f) continue
                if (h !in 120..420) continue
                if (e.t < base - 6 || e.t > topMax) continue
                if (e.b !in botMin..botMax) continue
                seen++
                if (sb.length < 420) sb.append(e.pkg.take(26)).append(' ').append(w).append('x')
                    .append(h).append('@').append(e.t).append('|')
                if (e.b > best) best = e.b
            }
        }
        val sw = shadeWs?.get()
        if (sw != null) {
            shadeSeen = true
            shadeVis = visible(sw)
            shadeFrame = runCatching {
                val r = Hooks.getObjectField(sw, "mWindowFrames")
                val fr = Hooks.getObjectField(r ?: sw, "mFrame") as? android.graphics.Rect ?: return@runCatching ""
                "${fr.width()}x${fr.height()}@${fr.top}"
            }.getOrDefault("")
        }
        // 开头打构建号：system_server 只能靠「重启 Zygote」换代码，光看 hooks 数分不清新旧，
        // 有这个 v= 就能一眼判断这行到底是哪个版本吐出来的。
        val note = "v=${BuildTag.DIAG_BUILD} hooks=$hookCount 候选=$seen 卡底=$best 卡窗=[$sb] 大窗=[$bigs] 自定义窗=[$cust] 遮罩=" +
            (if (!shadeSeen) "没见" else (if (shadeVis) "显" else "隐")) + " " + shadeFrame
        send(best, note, shadeVis)
    }

    private fun visible(ws: Any): Boolean = runCatching {
        val m = ws.javaClass.getMethod("isVisible")
        m.invoke(ws) as? Boolean ?: true
    }.getOrDefault(true)

    // ---------------------------------------------------------------- 回 App

    private fun systemContext(): Context? = runCatching {
        val cls = Class.forName("android.app.ActivityThread")
        val f = cls.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }
        val thread = f.get(null) ?: return null
        val m = cls.getDeclaredMethod("getSystemContext").apply { isAccessible = true }
        m.invoke(thread) as? Context
    }.getOrNull()

    private fun sendHello() {
        val ctx = context ?: return
        runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                "probe_state",
                null,
                Bundle().apply {
                    putString("role", "wm_hello")
                    putString("note", state)
                }
            )
        }
    }

    private fun send(bottom: Int, note: String, shadeVisible: Boolean = false) {
        val ctx = context ?: return
        runCatching {
            ctx.contentResolver.call(
                CapsuleClockProvider.URI,
                "probe_state",
                null,
                Bundle().apply {
                    putString("role", "wm")
                    putInt("bottom", bottom)
                    putString("note", note)
                    putBoolean("shade", shadeVisible)
                }
            )
        }
    }
}
