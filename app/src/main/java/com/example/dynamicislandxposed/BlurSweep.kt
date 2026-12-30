package com.example.dynamicislandxposed

import android.os.Build
import android.view.SurfaceControl
import android.view.View
import android.view.Window

/**
 * 只读模糊能力探测（dev-44）。
 *
 * 旧结论里「Transaction 无 blur 方法」和「Dialog 探针拍到真模糊」互相矛盾，这里把本机
 * 各条模糊路径上到底有什么、调不调得通，一次性 dump 到诊断页，不再凭记忆下死路结论。
 *
 * 全程只读：动态尝试只对当前大胶囊窗的 SC 调 radius=0，不持有 SurfaceControl、不建窗。
 */
object BlurSweep {

    fun report(root: View?, window: Window?): List<String> {
        val out = ArrayList<String>()

        // 1. Transaction 上所有含 blur / radius 的方法
        out += try {
            val tx = Class.forName("android.view.SurfaceControl\$Transaction")
            val hit = tx.methods
                .filter { it.name.lowercase().let { n -> n.contains("blur") || n.contains("radius") } }
                .map { it.name }
                .distinct()
            "Transaction blur 方法：${hit.ifEmpty { "无" }}"
        } catch (t: Throwable) {
            "Transaction 类取不到：${t.javaClass.simpleName}"
        }

        // 2. SurfaceControl 自身含 blur 的方法
        out += try {
            val hit = SurfaceControl::class.java.methods
                .filter { it.name.lowercase().contains("blur") }
                .map { it.name }
                .distinct()
            "SurfaceControl blur 方法：${hit.ifEmpty { "无" }}"
        } catch (t: Throwable) {
            "SurfaceControl 类：${t.javaClass.simpleName}"
        }

        // 3. Window 公开 API
        out += try {
            val has = Window::class.java.methods.any { it.name == "setBackgroundBlurRadius" }
            "Window#setBackgroundBlurRadius：${if (has) "存在" else "无"}"
        } catch (t: Throwable) {
            "Window API：${t.javaClass.simpleName}"
        }

        // 4. LayoutParams 上的 blur 字段
        out += try {
            val hit = android.view.WindowManager.LayoutParams::class.java.fields
                .filter { it.name.lowercase().contains("blur") }
                .map { it.name }
            "LayoutParams blur 字段：${hit.ifEmpty { "无" }}"
        } catch (t: Throwable) {
            "LP 字段：${t.javaClass.simpleName}"
        }

        // 5. BackgroundBlurDrawable 还剩哪些方法
        out += try {
            val bd = Class.forName("android.graphics.drawable.BackgroundBlurDrawable")
            val hit = bd.methods.map { it.name }.sorted().distinct()
            "BackgroundBlurDrawable 方法(${hit.size})：${hit.joinToString(",")}"
        } catch (t: Throwable) {
            "BackgroundBlurDrawable：${t.javaClass.simpleName}"
        }

        // 5b. ViewRootImpl 上跟 surface/control 有关的字段名（被拦时也好知道字段到底叫什么）
        runCatching {
            val vri = viewRootImplOf(root)
            if (vri != null) {
                val names = (vri.javaClass.fields.toList() + vri.javaClass.declaredFields.toList())
                    .map { it.name }
                    .filter { it.lowercase().contains("surface") || it.lowercase().contains("control") }
                    .distinct().take(12)
                out += "VRI surface 字段：${names.ifEmpty { "无" }}"
            }
        }

        // 6. 当前大胶囊窗的 ViewRootImpl → SurfaceControl，并试调一次 radius=0
        val vri = viewRootImplOf(root)
        if (vri == null) {
            out += "当前窗：ViewRootImpl 取不到（root=${root != null}）"
        } else {
            val sc = surfaceControlOf(vri)
            out += "ViewRootImpl 类：${vri.javaClass.simpleName} ｜ SC=${sc?.let { it.javaClass.simpleName } ?: "无"}"
            if (sc != null) {
                out += "SC isValid=${runCatching { SurfaceControl::class.java.getMethod("isValid").invoke(sc) }.getOrNull()}"
                out += "反射 setBackgroundBlurRadius(0)：${tryInvokeBlur(sc)}"
            }
        }
        if (window != null) {
            val bg = runCatching { window.decorView.background }.getOrNull()
            out += "Dialog window 背景：${bg?.javaClass?.simpleName ?: "无 drawable"}"
        }
        return out
    }

    /** 从 View 上按 attachWindow / 反射字段两条路拿 ViewRootImpl */
    fun viewRootImplOf(view: View?): Any? {
        if (view == null) return null
        runCatching {
            view.javaClass.getMethod("getViewRootImpl").invoke(view)
        }.getOrNull()?.let { return it }
        runCatching {
            view.javaClass.getDeclaredField("mViewRootImpl").apply { isAccessible = true }.get(view)
        }.getOrNull()?.let { return it }
        runCatching {
            val ai = view.javaClass.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(view)
            ai ?: return@runCatching null
            ai.javaClass.getDeclaredField("mViewRootImpl").apply { isAccessible = true }.get(ai)
        }.getOrNull()?.let { return it }
        return null
    }

    /**
     * 从一根挂在窗上的 View 直接取窗口层的 SurfaceControl。
     *
     * App 进程（Flyme 12 / Android 16）实测：ViewRootImpl 里只有 `mSurface`，
     * `mSurfaceControl` 被隐藏 API 挡掉，`getSurfaceControl()` 也拿不到 —— 于是
     * 「SC 取不到」把逐行区域堵死。API 31 起 `View#getRootSurfaceControl()` 是公开
     * 方法，不碰隐藏 API，直接拿到根 surface 的 SC，正好是要下发区域的那一层。
     */
    fun surfaceControlOfWindow(view: View?): Any? {
        val log = StringBuilder()
        try {
            if (view == null) return null.also { lastScProbe = "view=null" }
            log.append("attach=").append(view.isAttachedToWindow)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val r = runCatching { view.rootSurfaceControl }
                val sc = r.getOrNull()
                log.append(" api31=").append(
                    when {
                        r.isFailure -> "抛" + (r.exceptionOrNull()?.javaClass?.simpleName ?: "?")
                        sc == null -> "null"
                        sc.javaClass.simpleName != "SurfaceControl" -> sc.javaClass.simpleName
                        else -> "成功"
                    }
                )
                if (sc != null && sc.javaClass.simpleName == "SurfaceControl") {
                    lastScProbe = log.toString()
                    return sc
                }
            } else log.append(" api31=低版本")
            val m = runCatching { View::class.java.getMethod("getRootSurfaceControl").invoke(view) }
            log.append(" refl=").append(if (m.getOrNull() != null) "成功" else "无")
            m.getOrNull()?.takeIf { it.javaClass.simpleName == "SurfaceControl" }?.let {
                lastScProbe = log.toString(); return it
            }
            // 老路子兜底：根 View → VRI → 字段
            val vri = viewRootImplOf(view)
            log.append(" vri=").append(if (vri == null) "无" else vri.javaClass.simpleName)
            val sc2 = vri?.let { surfaceControlOf(it) }
            log.append(" vriSc=").append(if (sc2 == null) "无" else "成功")
            if (sc2 != null) {
                lastScProbe = log.toString()
                return sc2
            }
            // 最后一条：从 VRI 的对象图里捞一个 isValid 的 SurfaceControl
            // （Flyme 16 把字段改名/挪进内部类，按名字找必然落空，只能按类型找）
            val hit = vri?.let { scanSurfaceControl(it, 3) }
            log.append(" 扫描=").append(hit?.first ?: "无")
            lastScProbe = log.toString()
            return hit?.second
        } finally {
            if (lastScProbe.isEmpty()) lastScProbe = log.toString()
        }
    }

    /**
     * 在对象图里按「类型」找 SurfaceControl。
     *
     * 按字段名找（mSurfaceControl / mSurface）在 Flyme 16 上全落空 —— 字段要么改名、
     * 要么被挪进内部类。按类型递归找能绕开命名，找到带回去就是窗口那层。
     */
    fun scanSurfaceControl(root: Any?, depth: Int = 3): Pair<String, Any?>? {
        val seen = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<Any, Boolean>()
        )
        fun walk(o: Any?, path: String, d: Int): Pair<String, Any?>? {
            if (o == null || d < 0) return null
            if (!seen.add(o)) return null
            val cls = o.javaClass
            if (cls.simpleName == "SurfaceControl") {
                val valid = runCatching {
                    cls.getMethod("isValid").invoke(o) as? Boolean
                }.getOrNull()
                return if (valid == false) null else path to o
            }
            if (o is CharSequence || o is Number || o is Boolean || o is java.lang.reflect.Member) return null
            var c: Class<*>? = cls
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    if (f.type.isPrimitive) continue
                    val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
                    walk(v, "$path${c.simpleName}.${f.name}->", d - 1)?.let { return it }
                }
                c = c.superclass
            }
            return null
        }
        return walk(root, "", depth)
    }

    /** 最近一次「窗口 SC 取不到」的逐环节结论，写进诊断，避免反复猜 */
    @Volatile
    var lastScProbe: String = "还没跑"

    /**
     * ViewRootImpl → SurfaceControl。
     *
     * 只要真的 SurfaceControl：`mSurface` 是 android.view.Surface，拿它去当 SC 用只会
     * 变成「参数类型对不上」的假失败（dev-46 就是这么误判的）。
     */
    fun surfaceControlOf(vri: Any): Any? {
        runCatching {
            vri.javaClass.getMethod("getSurfaceControl").invoke(vri)
        }.getOrNull()?.takeIf { it.javaClass.simpleName == "SurfaceControl" }?.let { return it }
        for (name in arrayOf("mSurfaceControl", "mSurface")) {
            runCatching {
                vri.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(vri)
            }.getOrNull()?.takeIf { it.javaClass.simpleName == "SurfaceControl" }?.let { return it }
        }
        return null
    }

    /** 反射 Transaction 调 setBackgroundBlurRadius(sc, 0)，只记成败，不持有任何引用 */
    private fun tryInvokeBlur(sc: Any): String =
        transactionCall("setBackgroundBlurRadius", arrayOf(sc, 0))


    /** 模糊相关方法的完整签名：参数类型决定 setBlurRegions 怎么调 */
    fun signatures(): List<String> = runCatching {
        val tx = Class.forName("android.view.SurfaceControl\$Transaction")
        tx.methods
            .filter { it.name.lowercase().let { n -> n.contains("blur") || n.contains("radius") } }
            .map { m -> m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" }
            .distinct()
            .sorted()
    }.getOrElse { listOf("取不到：${it.javaClass.simpleName}") }

    /**
     * 在活的窗上真调一次：先 radius=0，再试一组最小圆角区域。
     * 只记成败，不持有 SC；区域故意给 1px，糊不出东西也不影响观感。
     */
    fun liveTest(root: View?, window: Window?): String {
        val vri = viewRootImplOf(root ?: window?.decorView) ?: return "VRI 取不到"
        val sc = surfaceControlOf(vri) ?: return "SC 取不到"
        val parts = ArrayList<String>()
        parts += "SC=${sc.javaClass.simpleName}"
        parts += "radius0=" + transactionCall("setBackgroundBlurRadius", arrayOf(sc, 0))
        parts += "regions=" + transactionCall(
            "setBlurRegions", arrayOf(sc, arrayOf(floatArrayOf(14f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f)))
        )
        return parts.joinToString(" ｜ ").also { lastLive = it }
    }

    /**
     * 宿主窗口专用探针：在 SystemUI 进程里对本进程刚 addView 成功的窗口取 VRI→SC，
     * 验证隐藏 API 在宿主特权上下文里到底调不调得通（App 进程被拦不代表宿主也被拦）。
     * 区域故意给 1px，惰性不可见；不持有 SC，不建窗。结果回写 [lastLive] 进 hostDiag。
     */
    fun probeHostView(root: View?): String {
        val vri = viewRootImplOf(root) ?: return "VRI 取不到".also { lastLive = it }
        val sc = surfaceControlOf(vri) ?: return "SC 取不到".also { lastLive = it }
        val parts = ArrayList<String>()
        parts += "SC=${sc.javaClass.simpleName}"
        parts += "isValid=${runCatching { SurfaceControl::class.java.getMethod("isValid").invoke(sc) }.getOrNull()}"
        parts += "radius0=" + transactionCall("setBackgroundBlurRadius", arrayOf(sc, 0))
        parts += "regions=" + transactionCall(
            "setBlurRegions", arrayOf(sc, arrayOf(floatArrayOf(14f, 1f, 0f, 0f, 1f, 1f, 0f, 0f, 0f, 0f)))
        )
        runCatching {
            val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
            val methods = txCls.methods
                .filter { it.name.contains("blur", true) || it.name.contains("Radius", true) }
                .map { it.name }.distinct().joinToString(",")
            parts += "methods=$methods"
        }
        return parts.joinToString(" ｜ ").also { lastLive = it }
    }

    /**
     * 发一条 Transaction 并 apply。
     *
     * 不用 `getMethod(name, types)`：隐藏 API 策略会让这个**查找**直接抛
     * NoSuchMethodException，哪怕 `methods` 里明明列着它（dev-46 的假失败）。
     * 改成从 `methods` 里按名字挑、按参数个数补位，再 invoke —— 已经拿到 Method 对象就不受这层限制。
     */
    /** dev-1177：同一 Transaction 里连续调用多个方法，最后一次 apply，避免整窗模糊闪现一帧 */
    fun transactionCalls(calls: List<Pair<String, Array<Any?>>>): String = runCatching {
        val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
        val tx = txCls.getConstructor().newInstance()
        val names = ArrayList<String>()
        for ((name, args) in calls) {
            if (name == "setBlurRegions") {
                val arr = args.getOrNull(1)
                if (arr is Array<*>) {
                    arr.forEachIndexed { i, one ->
                        val len = (one as? FloatArray)?.size ?: -1
                        if (len != 10) return@runCatching "区域#$i 长度=$len（必须是 10）"
                    }
                }
            }
            val hit = txCls.methods.filter { it.name == name }
            if (hit.isEmpty()) throw NoSuchMethodException("$name 不在 methods 里")
            val m = hit.firstOrNull { it.parameterCount == args.size }
                ?: throw IllegalArgumentException("$name 参数个数=${hit.map { it.parameterCount }}")
            m.isAccessible = true
            m.invoke(tx, *args)
            names += m.name
        }
        txCls.methods.firstOrNull { it.name == "apply" && it.parameterCount == 0 }
            ?.apply { isAccessible = true }?.invoke(tx)
        "成功(${names.joinToString(",")})"
    }.getOrElse { t ->
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        "${c.javaClass.simpleName}:${c.message?.take(60) ?: ""}"
    }

    fun transactionCall(name: String, args: Array<Any?>): String = runCatching {
        // 区域数组的格式错不起：native 按固定 10 个 float 读，长度不够会直接 abort 宿主进程
        // （上一版就是这么把 SystemUI 干进崩溃循环的），所以先自己验一遍。
        if (name == "setBlurRegions") {
            val arr = args.getOrNull(1)
            if (arr is Array<*>) {
                arr.forEachIndexed { i, one ->
                    val len = (one as? FloatArray)?.size ?: -1
                    if (len != 10) return@runCatching "区域#$i 长度=$len（必须是 10）"
                }
            }
        }
        val txCls = Class.forName("android.view.SurfaceControl\$Transaction")
        val tx = txCls.getConstructor().newInstance()
        val hit = txCls.methods.filter { it.name == name }
        if (hit.isEmpty()) throw NoSuchMethodException("$name 不在 methods 里")
        // 同名的可能不止一个；优先参数个数正好对上的，其次多一个 int（radius 之类的尾巴）
        val m = hit.firstOrNull { it.parameterCount == args.size }
            ?: hit.firstOrNull { it.parameterCount == args.size + 1 }
            ?: throw IllegalArgumentException("$name 参数个数=${hit.map { it.parameterCount }}")
        val real = if (m.parameterCount == args.size) args else args + 0
        m.isAccessible = true
        m.invoke(tx, *real)
        txCls.methods.firstOrNull { it.name == "apply" && it.parameterCount == 0 }
            ?.apply { isAccessible = true }?.invoke(tx)
        "成功(${m.parameterTypes.joinToString(",") { it.simpleName }})"
    }.getOrElse { t ->
        val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        "${c.javaClass.simpleName}:${c.message?.take(60) ?: ""}"
    }

    /** 宿主进程里最近一次活窗探测结果（App 侧读不到真窗，靠这条带出来） */
    @Volatile
    var lastLive: String = ""

    /** 给 MainActivity 的快捷单行（标签 + 内容） */
    fun sweepLabel(): String = "模糊路径探测"
}
