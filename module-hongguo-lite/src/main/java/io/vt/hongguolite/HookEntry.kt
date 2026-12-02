package io.vt.hongguolite

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.WeakHashMap

/**
 * 红果短剧精简：移除商城/福利入口与红包挂件，不改动视频/阅读主链路。
 * 适配 com.phoenix.read 7.4.2.32；导航文案或挂件包名变化时以日志中的 miss 为准。
 */
class HookEntry : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != PACKAGE) return
        XposedBridge.log("$TAG loaded process=${lpparam.processName}")
        hookRouteBlocking()
        if (lpparam.processName != PACKAGE) return
        runCatching { hookActivityLifecycle() }
            .onFailure { XposedBridge.log("$TAG lifecycle hook failed: $it") }
    }

    private fun hookActivityLifecycle() {
        val resume = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val activity = param.thisObject as? Activity ?: return
                Scrubber.attach(activity)
            }
        }
        XposedBridge.hookAllMethods(Activity::class.java, "onResume", resume)
        XposedBridge.hookAllMethods(Activity::class.java, "onWindowFocusChanged", resume)
        XposedBridge.log("$TAG lifecycle hooks installed")
    }

    private fun hookRouteBlocking() {
        val block = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val blocked = findBlockedIntent(param.args) ?: return
                val route = blocked.dataString ?: blocked.component?.className.orEmpty()
                if (BlockedIntent.markLogged(route)) {
                    XposedBridge.log("$TAG blocked route $route")
                    val activity = param.thisObject as? Activity
                    activity?.runOnUiThread {
                        Toast.makeText(activity, "红果精简：该入口已移除", Toast.LENGTH_SHORT).show()
                    }
                }
                // before 阶段必须 setResult 才会短路原方法；直接写 param.result
                // 会让 startActivity 继续执行，入口实际上没有被拦截。
                // startActivityIfNeeded 等返回 boolean，不能给 null（会拆箱 NPE）。
                param.setResult(blockedResult(param.method))
            }
        }
        val methods = listOf(
            "startActivity", "startActivityForResult",
            "startActivityIfNeeded", "startActivities"
        )
        // Activity/ContextWrapper 覆盖应用自己持有的 Context；
        // Application/Service 的 Context 实际走 ContextImpl，需要单独挂钩。
        val targets = mutableListOf<Class<*>>()
        targets.add(Activity::class.java)
        targets.add(ContextWrapper::class.java)
        runCatching { targets.add(Class.forName("android.app.ContextImpl")) }
        for (target in targets) {
            for (name in methods) {
                runCatching { XposedBridge.hookAllMethods(target, name, block) }
            }
        }
        XposedBridge.log("$TAG route blocking installed")
    }

    private fun findBlockedIntent(args: Array<Any?>?): Intent? {
        if (args == null) return null
        for (arg in args) {
            when (arg) {
                is Intent -> if (BlockedIntent.matches(arg)) return arg
                is Array<*> -> for (item in arg) {
                    if (item is Intent && BlockedIntent.matches(item)) return item
                }
            }
        }
        return null
    }

    /** 按被拦截方法的返回类型给默认值，避免 void/boolean 方法拆箱崩溃。 */
    private fun blockedResult(method: java.lang.reflect.Member?): Any? {
        val returnType = (method as? java.lang.reflect.Method)?.returnType ?: return null
        return when (returnType) {
            Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> false
            Int::class.javaPrimitiveType, Int::class.javaObjectType -> 0
            Long::class.javaPrimitiveType, Long::class.javaObjectType -> 0L
            else -> null
        }
    }

    companion object {
        const val TAG = "VT-HGLITE"
        const val PACKAGE = "com.phoenix.read"
    }
}

private object BlockedIntent {
    private val keys = listOf(
        "brand_mall", "nativemall", "ecom_tabkit", "ecom_order_list",
        "welfare", "benefit", "red_packet", "redpacket",
        "gamecenter", "game_center", "minigame"
    )
    private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun markLogged(route: String): Boolean {
        if (logged.size >= 20) return false
        return logged.add(route.take(160))
    }

    fun matches(intent: Intent): Boolean {
        val text = runCatching { intentText(intent) }.getOrDefault("")
        return keys.any { text.contains(it) }
    }

    private fun intentText(intent: Intent): String = buildString {
        append(intent.dataString.orEmpty()).append(' ')
        append(intent.component?.className.orEmpty()).append(' ')
        append(intent.action.orEmpty()).append(' ')
        val extras = intent.extras
        if (extras != null) {
            for (key in extras.keySet()) {
                append(key).append('=')
                append(runCatching { extras.get(key)?.toString() }.getOrNull().orEmpty())
                append(' ')
            }
        }
    }.lowercase(java.util.Locale.ROOT)
}

private object Scrubber {
    private const val TAG = HookEntry.TAG
    private const val MIN_INTERVAL_MS = 250L
    private const val SLOW_INTERVAL_MS = 1000L
    // 启动期全局布局会连续触发；每次 scrub 都要遍历整棵视图树，
    // 不节流会在首屏布局阶段叠加数十毫秒。连续无命中后降频到 1s。
    private const val MAX_IDLE_SCRUBS = 6

    private class State {
        var decor: java.lang.ref.WeakReference<View>? = null
        var listener: ViewTreeObserver.OnGlobalLayoutListener? = null
        var pending: Runnable? = null
        var lastRun = 0L
        var idle = 0
        var walks = 0
        var costMs = 0L
        var slow = false
    }

    private val states = WeakHashMap<View, State>()
    private val main = Handler(Looper.getMainLooper())
    private val hiddenLabels = setOf("商城", "福利", "游戏")
    private val entryLabels = setOf(
        "商城", "福利", "游戏", "红果商城", "商城中心", "福利中心", "天天领福利",
        "游戏中心", "小游戏", "玩游戏"
    )

    fun attach(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        val state = states.getOrPut(decor) { State() }
        state.decor = java.lang.ref.WeakReference(decor)
        state.slow = false
        if (state.listener == null) {
            // 监听器只捕获 State，State 里用弱引用持有 decor，避免 WeakHashMap
            // 的值反过来强引用 key，导致每个访问过的 Activity 都无法回收。
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                state.decor?.get()?.let { view -> schedule(view, state) }
            }
            state.listener = listener
            decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
            for (delay in longArrayOf(0L, 300L, 1000L)) {
                main.postDelayed({ scrub(decor, state, timer = true) }, delay)
            }
        }
        state.idle = 0
        schedule(decor, state)
    }

    private fun schedule(decor: View, state: State) {
        if (state.pending != null) return
        val interval = if (state.slow) SLOW_INTERVAL_MS else MIN_INTERVAL_MS
        val wait = (state.lastRun + interval - uptime()).coerceAtLeast(0L)
        val task = Runnable {
            state.pending = null
            scrub(decor, state, timer = false)
        }
        state.pending = task
        main.postDelayed(task, wait)
    }

    private fun scrub(decor: View, state: State, timer: Boolean) {
        if (!decor.isAttachedToWindow) return
        // 视图树遍历运行在主线程；任何越界/并发修改不能把宿主应用带崩，
        // 失败时静默跳过本轮，下次全局布局会重新调度。
        val started = uptime()
        state.lastRun = started
        try {
            scrubOnce(decor, state, timer)
        } catch (t: Throwable) {
            XposedBridge.log("$TAG scrub skipped: $t")
        } finally {
            state.costMs += uptime() - started
        }
    }

    private fun scrubOnce(decor: View, state: State, timer: Boolean) {
        var pendant = 0
        var tabs = 0
        var entries = 0
        var removedSelected = false
        walk(decor) { view ->
            if (view.javaClass.name.startsWith("com.bytedance.ug.sdk.kmp.novel.pendant.")) {
                if (hide(view)) pendant++
            }
            val text = (view as? TextView)?.text?.toString()?.trim() ?: return@walk
            if (text !in entryLabels) return@walk
            val clickable = clickableAncestor(view) ?: return@walk
            val bounds = android.graphics.Rect()
            clickable.getGlobalVisibleRect(bounds)
            if (bounds.isEmpty) return@walk
            val isBottomTab = bounds.bottom > decor.height * 0.82f
            val isSmallEntry = bounds.height() < decor.height * 0.18f &&
                bounds.width() < decor.width * 0.85f
            if (isBottomTab && text in hiddenLabels) {
                if (clickable.isSelected || view.isSelected) removedSelected = true
                if (hide(clickable)) tabs++
            } else if (isSmallEntry && text in hiddenLabels) {
                if (hide(clickable)) entries++
            }
        }
        state.walks++
        val changed = tabs > 0 || entries > 0 || pendant > 0
        if (changed) {
            state.idle = 0
            state.slow = false
            XposedBridge.log("$TAG hidden tabs=$tabs entries=$entries pendant=$pendant")
        } else if (!timer) {
            state.idle++
        }
        if (tabs > 0 && removedSelected) clickHomeTab(decor)
        if (state.idle >= MAX_IDLE_SCRUBS && !state.slow) {
            state.slow = true
            XposedBridge.log("$TAG scrubber settled walks=${state.walks} cost=${state.costMs}ms")
        }
    }

    private fun uptime(): Long = android.os.SystemClock.uptimeMillis()

    private fun clickHomeTab(decor: View) {
        walk(decor) { view ->
            if (view.visibility != View.VISIBLE || !view.isClickable) return@walk
            val bounds = android.graphics.Rect()
            view.getGlobalVisibleRect(bounds)
            if (bounds.bottom < decor.height * 0.82f) return@walk
            if (findLabel(view) == "首页") view.performClick()
        }
    }

    private fun findLabel(view: View): String? {
        if (view is TextView) return view.text?.toString()?.trim()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findLabel(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun clickableAncestor(view: View): View? {
        var parent = view.parent
        repeat(4) {
            val current = parent as? View ?: return null
            if (current.isClickable) return current
            parent = current.parent
        }
        return null
    }

    private fun hide(view: View): Boolean {
        if (view.visibility == View.GONE) return false
        view.visibility = View.GONE
        return true
    }

    private fun walk(view: View, visit: (View) -> Unit) {
        if (view.visibility != View.VISIBLE) return
        visit(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), visit)
        }
    }
}
