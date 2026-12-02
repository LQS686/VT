package io.vt.container.runtime

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.vt.container.SlotConfig
import io.vt.container.SlotRegistry
import io.vt.container.data.GuestStore
import io.vt.container.data.ModuleStore
import io.vt.container.data.syntheticInstalledSourceDir
import io.vt.container.job.JobMirror
import io.vt.xposed.Hooker
import java.io.File
import io.vt.xposed.XposedLog
import java.lang.reflect.Field

object GuestRuntime {
    @Volatile
    private var installed = false

    @Volatile
    private var hostApplication: Application? = null

    @Volatile
    private var diagnosticsInstalled = false

    private val antiDetectionHits = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val toastProxyLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private val loggedUrls = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    @Volatile
    var session: GuestSession? = null
        private set
    private val remoteBindings = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<android.content.ServiceConnection, Boolean>()
    )

    fun installHooks(host: Application) {
        if (installed) return
        installed = true
        hostApplication = host
        hookStartActivity()
        hookActivityTaskManagerAttribution()
        hookPerformLaunchActivity()
        hookNewActivity()
        hookGuestActivityTheme()
        hookActivityAttach()
        hookApplicationLifecycle()
        hookServices()
        hookBroadcasts()
        hookReceiverInstantiation()
        hookOnNewIntent()
        hookActivityResults()
        hookRuntimePermissions()
        hookActivityManagerExtras()
        hookActivityManagerIdentity()
        hookGuestTopActivity()
        hookContextIdentity()
        hookExternalStorage()
        hookStorageManager()
        hookEnvironmentStorage()
        hookFileConstructorFallback()
        hookSystemServiceShims()
        hookNotificationManager()
        hookToast()
        hookPendingIntents()
        hookLocaleManager()
        hookMediaSession()
        hookMediaKeyAttribution()
        hookProviderIdentity()
        hookGuestProviderNotifications()
        hookIdentity()
        PackageManagerHooks.install()
        XposedLog.log("GuestRuntime hooks installed in ${Application.getProcessName()}")
    }

    fun ensureSession(host: Application, guestId: String, stubIntent: Intent): GuestSession? {
        val existing = session
        if (existing != null) {
            if (existing.record.id == guestId) return existing
            XposedLog.log("进程已承载 ${existing.record.sourcePackage}，拒绝切换至 $guestId")
            return null
        }
        val record = GuestStore.get(host).getById(guestId)
        if (record == null) {
            XposedLog.log("找不到导入记录: $guestId")
            return null
        }
        val processName = Application.getProcessName().orEmpty()
        val slot = SlotConfig.slotFromProcessName(processName) ?: 0
        val guestProcess = stubIntent.getStringExtra(GuestSession.EXTRA_GUEST_PROCESS)
            ?: record.sourcePackage
        // 进程已经起来，用当前 pid 更新跨进程槽位登记（同时清掉未完成预留）。
        SlotRegistry.register(host, slot, record.id, guestProcess, Process.myPid())
        // Install the native path shim before Guest classes/native libraries load, so
        // early SecSDK environment scans see real app paths instead of the container.
        // This is a generic container capability: login/account SDKs (Dragon, Aweme,
        // and other apps using the same native security stack) must see consistent paths.
        var ioShimActive = false
        runCatching {
            io.vt.xposed.VtNative.ensureLoaded()
            val realApk = record.installedSourceDir?.takeIf { it.isNotBlank() }
                ?: record.baseApk().orEmpty()
            ioShimActive = io.vt.xposed.VtNative.installEnvShim(
                host.packageName, record.sourcePackage, realApk,
                record.dataDir,
                record.deviceProtectedDataDir.takeIf { it.isNotBlank() }
                    ?: (record.dataDir + "_de"),
                File(record.dataDir, "external").absolutePath
            )
            XposedLog.log("early env shim installed=$ioShimActive apk=$realApk")
        }.onFailure { XposedLog.log("early env shim failed: $it") }
        return try {
            val guestSession = GuestSession(host, record, slot, guestProcess)
            if (ioShimActive) {
                runCatching {
                    val identity = GuestIdentity.of(guestSession)
                    val applied = io.vt.xposed.VtNative.installDeviceProfile(
                        identity.model, identity.brand, identity.device, identity.manufacturer,
                        identity.fingerprint, identity.display, identity.serial
                    )
                    XposedLog.log(
                        "device profile applied=$applied model=${identity.model} " +
                            "serial=${identity.serial} fp=${identity.fingerprint}"
                    )
                }.onFailure { XposedLog.log("device profile failed: $it") }
            }
            guestSession.also {
                it.initialize()
                session = it
                if (it.moduleInterface) installModulePermissionShims(it)
                // 进程把 cmdline 改成 Guest 包名后，管理进程无法再按 :gN 识别它。
                // 每个容器进程在会话建立时登记自己占用的槽位，停止时按槽位下发指令。
                host.getSharedPreferences("vt_slots", Context.MODE_PRIVATE).edit()
                    .putString("slot_$slot", record.id)
                    .putString("slot_${slot}_process", guestProcess)
                    .putInt("slot_${slot}_pid", Process.myPid())
                    .apply()
                hookGuestAntiDetection(it)
                hookMetasecStackDetection(it)
                hookMetasecBundleVersion(it)
                installBytedanceDiagnostics(it)
                hookJobServiceBridge(it)
                hookAwemeTelephonyRegistryAttribution()
                hookAppOpsAttribution()
                hookNetworkStatsAttribution()
                hookDeviceIdentity(it)
                hookAppLogIdentity(it)
                hookRpcCommonIds(it)
                hookClipboardPackage(it, host.packageName)
                hookImeEditorPackage(it, host.packageName)
                hookDisableAutofill(it)
                hookExternalPathRemap(it)
                hookModulePrefsMirror(it)
                ModuleStorageSandbox.install(it)
            }
        } catch (t: Throwable) {
            XposedLog.log("GuestSession 初始化失败")
            XposedLog.log(t)
            null
        }
    }

    /**
     * 屏蔽字节 Metasec 安全 SDK 的“调用栈反 Hook 采样”。
     *
     * 背景（2026-10-26 实测）：番茄小说/红果首次运行（全新数据）时正文/短剧正常，
     * 运行一段时间后安全 SDK 进入 bypass/降级签名（抓到的 `x-argus` 退化为 4 字节），
     * 服务端随即对 `reader/full`、`bookmall` 等接口返回 `ILLEGAL_ACCESS`（code 110）。
     *
     * 反编译 `ms.bd.c.r2`（MSB 的父类）确认采样逻辑：
     *
     * ```
     * if (i19 == 2) {              // 2 = URL 访问事件，每次网络请求都会调用
     *     if (SwitchManager.a().c(14)) {
     *         按 host 计数：第 4 次起每 10 次取一次当前线程调用栈，
     *         逐帧比对类名/方法名（反 Hook 特征），命中则记入可疑集合
     *     }
     *     return;                  // 该分支不参与签名，只有检测副作用
     * }
     * // 其余分支：签名/初始化，必须放行
     * ```
     *
     * 容器里 Hook 派发会留下 `de.robv.android.xposed.XC_MethodHook` 等栈帧，
     * 因此采样必然命中；命中后 SDK 降级签名 → 服务端拒绝。
     *
     * 修法：只跳过"URL 访问事件"（i19==2）这一条纯检测分支，
     * 并把开关 14 关掉；签名/初始化路径保持原样。
     */
    private fun hookMetasecStackDetection(current: GuestSession) {
        val r2 = runCatching { Class.forName("ms.bd.c.r2", false, current.classLoader) }
            .getOrNull()
        if (r2 != null) {
            val hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    if (param.args.getOrNull(1) == 2) param.setResult(null)
                }
            }
            val n = runCatching { XposedBridge.hookAllMethods(r2, "a", hook).size }
                .getOrDefault(0)
            XposedLog.log("metasec URL-event sampling shim installed=$n")
        }
        val switchManager = runCatching {
            Class.forName("com.bytedance.mobsec.metasec.core.SwitchManager", false, current.classLoader)
        }.getOrNull()
        if (switchManager != null) {
            val hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    if (param.args.getOrNull(0) == 14) param.setResult(false)
                }
            }
            val n = runCatching { XposedBridge.hookAllMethods(switchManager, "c", hook).size }
                .getOrDefault(0)
            XposedLog.log("metasec detection switch(14) disabled=$n")
        }
    }

    /**
     * TelephonyManager.listen 走 ITelephonyRegistry，调用参数里带
     * Context.getOpPackageName()（容器里是 Guest 包名）；服务端按宿主 UID
     * 做归属校验会抛
     *   SecurityException: Package <guest> does not belong to <hostUid>
     * 运营商号码认证 SDK 注册监听失败后直接终止，表现为点"验证并登录"→"操作失败"
     * 且不产生任何网络请求。和其它系统服务一样，在 proxy 层把包名换回宿主。
     */
    private fun hookAwemeTelephonyRegistryAttribution() {
        val proxyClass = runCatching {
            Class.forName("com.android.internal.telephony.ITelephonyRegistry\$Stub\$Proxy")
        }.getOrNull() ?: run {
            XposedLog.log("telephony registry proxy missing")
            return
        }
        hookBinderAttribution(proxyClass, "telephony registry")
    }

    /**
     * 统一改写 binder 参数中的 Guest 身份：旧接口用 String 包名，
     * Android 12+ 部分系统服务改用 AttributionSource。只替换 Guest 包名，
     * 其它参数/来源保持不变。
     */
    private fun rewriteGuestArgument(value: Any?, current: GuestSession): Any? {
        if (value is String) {
            return if (value == current.record.sourcePackage) current.host.packageName else value
        }
        if (value != null && value.javaClass.name == "android.content.AttributionSource") {
            val pkg = runCatching {
                value.javaClass.getMethod("getPackageName").invoke(value) as? String
            }.getOrNull()
            if (pkg == current.record.sourcePackage && android.os.Build.VERSION.SDK_INT >= 31) {
                return current.host.attributionSource
            }
        }
        return value
    }

    /** 只改写本进程 Guest 包名的 binder 参数；返回是否发生过替换。 */
    private fun rewriteGuestArguments(args: Array<Any?>, current: GuestSession): Boolean {
        var changed = false
        for (i in args.indices) {
            val value = args[i] ?: continue
            val rewritten = rewriteGuestArgument(value, current)
            if (rewritten !== value) {
                args[i] = rewritten
                changed = true
            }
        }
        return changed
    }

    /**
     * 系统服务按宿主 UID 校验包名归属时会拒绝 Guest 包名
     * （`Package <guest> does not belong to <hostUid>`）。在 proxy 层统一替换成宿主。
     */
    private fun hookBinderAttribution(
        proxyClass: Class<*>,
        label: String,
        logLimit: Int = 0,
        filter: (java.lang.reflect.Method) -> Boolean = { true }
    ) {
        val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (!rewriteGuestArguments(param.args, current) || logLimit <= 0) return
                val name = param.method?.name.orEmpty()
                if (logged.size < logLimit && logged.add(name)) {
                    XposedLog.log("$label attribution rewritten: $name -> ${current.host.packageName}")
                }
            }
        }
        var hooks = 0
        for (method in proxyClass.declaredMethods) {
            if (!filter(method)) continue
            hooks += runCatching {
                XposedBridge.hookMethod(method, hook)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("$label attribution hooks=$hooks")
    }

    private fun acceptsGuestIdentity(method: java.lang.reflect.Method): Boolean =
        method.parameterTypes.any {
            it == String::class.java || it.name == "android.content.AttributionSource"
        }

    /**
     * AppOpsManager 的 noteOp/startOp 会把 Guest 包名作为 callingPackage 传给
     * IAppOpsService；服务端按 PMS 校验包归属，容器里必然抛 SecurityException。
     */
    private fun hookAppOpsAttribution() {
        val proxyClass = runCatching {
            Class.forName("com.android.internal.app.IAppOpsService\$Stub\$Proxy")
        }.getOrNull() ?: return
        hookBinderAttribution(proxyClass, "AppOps", logLimit = 20, filter = ::acceptsGuestIdentity)
    }

    /**
     * NetworkStatsManager 的 openSessionForUsageStats 会把调用包名传给
     * INetworkStatsService，服务端按 PMS 校验归属；容器里 SDK 用它统计流量，
     * 被拒会产生 SecurityException。统一改写为宿主包名。
     */
    private fun hookNetworkStatsAttribution() {
        val proxyClass = runCatching {
            Class.forName("android.net.INetworkStatsService\$Stub\$Proxy")
        }.getOrNull() ?: return
        hookBinderAttribution(proxyClass, "NetworkStats", logLimit = 10, filter = ::acceptsGuestIdentity)
    }

    private fun hookDeviceIdentity(current: GuestSession) {
        val identity = GuestIdentity.of(current)
        val secure = runCatching { Class.forName("android.provider.Settings\$Secure") }.getOrNull()
        if (secure != null) {
            val hook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam<*>) {
                    if (param.args.getOrNull(1) == "android_id") param.result = identity.androidId
                }
            }
            runCatching { XposedBridge.hookAllMethods(secure, "getString", hook) }
            runCatching { XposedBridge.hookAllMethods(secure, "getStringForUser", hook) }
        }
        runCatching {
            XposedBridge.hookAllMethods(
                Class.forName("android.os.Build"), "getSerial",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        // before 阶段必须走 setResult 才会短路原方法；直接赋值 result
                        // 会让原方法继续执行并把结果覆盖回去（Hooker 只在 returnEarly
                        // 为 true 时跳过 backup 调用）。
                        param.setResult(identity.serial)
                    }
                }
            )
        }
        val telephony = runCatching {
            Class.forName("android.telephony.TelephonyManager")
        }.getOrNull()
        if (telephony != null) {
            val imeiHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    param.setResult(identity.imei.takeIf { it.isNotBlank() })
                }
            }
            for (name in listOf("getImei", "getDeviceId", "getMeid")) {
                runCatching { XposedBridge.hookAllMethods(telephony, name, imeiHook) }
            }
            val emptyHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    param.setResult("")
                }
            }
            for (name in listOf("getSubscriberId", "getSimSerialNumber")) {
                runCatching { XposedBridge.hookAllMethods(telephony, name, emptyHook) }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(
                Class.forName("android.net.wifi.WifiInfo"), "getMacAddress",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        param.setResult(identity.mac)
                    }
                }
            )
        }
        runCatching {
            XposedBridge.hookAllMethods(
                Class.forName("java.net.NetworkInterface"), "getHardwareAddress",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val networkInterface =
                            param.thisObject as? java.net.NetworkInterface ?: return
                        if (!networkInterface.name.startsWith("wlan")) return
                        val parts = identity.mac.split(":")
                        if (parts.size != 6) {
                            param.setResult(null)
                            return
                        }
                        param.setResult(parts.map { it.toInt(16).toByte() }.toByteArray())
                    }
                }
            )
        }
        var oaidHooks = 0
        for (className in listOf(
            "com.bytedance.bdinstall.oaid.Oaid",
            "com.android.id.impl.IdProviderImpl",
            "com.uodis.opendevice.aidl.OpenDeviceIdentifierService\$Stub\$Proxy"
        )) {
            val cls = runCatching {
                Class.forName(className, false, current.classLoader)
            }.getOrNull()
            if (cls == null) {
                XposedLog.log("VT-ID oaid class missing: $className")
                continue
            }
            val hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val name = param.method.name.lowercase(java.util.Locale.US)
                    param.setResult(
                        when {
                            name.contains("vaid") -> identity.vaid.takeIf { it.isNotBlank() }
                            name.contains("aaid") -> identity.aaid.takeIf { it.isNotBlank() }
                            else -> identity.oaid.takeIf { it.isNotBlank() }
                        }
                    )
                }
            }
            val methods = ArrayList<java.lang.reflect.Method>()
            var type: Class<*>? = cls
            while (type != null && type != Any::class.java) {
                type.declaredMethods.filterTo(methods) {
                    it.returnType == String::class.java && it.name
                        .lowercase(java.util.Locale.US)
                        .let { n -> n.contains("oaid") || n.contains("vaid") || n.contains("aaid") }
                }
                type = type.superclass
            }
            for (method in methods) {
                oaidHooks += runCatching {
                    XposedBridge.hookMethod(method, hook)
                    1
                }.getOrDefault(0)
            }
            XposedLog.log("VT-ID oaid class=$className methods=${methods.size} hooks=$oaidHooks")
        }
        XposedLog.log("VT-ID hooks installed: oaid=$oaidHooks")
    }

    /**
     * AppLog 的 iid/device_id 是服务端识别“安装”的主键，必须与虚拟设备身份一起轮换；
     * 否则换 SSAID/serial 后旧安装标识仍会把新身份关联到已标记的旧会话。
     */
    private fun hookAppLogIdentity(current: GuestSession) {
        if (!GuestIdentity.hasAppInstallIdentity(current.record.dataDir)) {
            XposedLog.log("VT-APPID skipped: app install ids missing")
            return
        }
        val identity = GuestIdentity.of(current)
        val cls = runCatching {
            Class.forName("com.bytedance.applog.AppLog", false, current.classLoader)
        }.getOrNull() ?: run {
            XposedLog.log("VT-APPID AppLog class missing")
            return
        }
        val values = mapOf(
            "getIid" to identity.iid,
            "getDid" to identity.did,
            "getClientUdid" to identity.clientUdid,
            "getOpenUdid" to identity.openUdid
        )
        var hooks = 0
        val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        for ((name, value) in values) {
            for (method in cls.declaredMethods) {
                if (method.name != name || method.parameterCount != 0 ||
                    method.returnType != String::class.java
                ) continue
                hooks += runCatching {
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                                param.setResult(value)
                                if (seen.size < 8 && seen.add(name)) {
                                    XposedLog.log("VT-APPID $name -> $value")
                                }
                            }
                        }
                    )
                    1
                }.getOrDefault(0)
            }
        }
        XposedLog.log("VT-APPID hooks=$hooks iid=${identity.iid} did=${identity.did}")
    }

    /**
     * bookmall/reader 的 URL 由 ApiProcessHook 追加 iid/device_id，若沿用旧安装标识，
     * 新设备身份仍会被旧风险会话关联。仅在 URL 返回后、签名前替换这两个参数。
     */
    private fun hookRpcCommonIds(current: GuestSession) {
        if (!GuestIdentity.hasAppInstallIdentity(current.record.dataDir)) {
            XposedLog.log("VT-RPCID skipped: app install ids missing")
            return
        }
        val identity = GuestIdentity.of(current)
        val cls = runCatching {
            Class.forName("td3.a", false, current.classLoader)
        }.getOrNull() ?: run {
            XposedLog.log("VT-RPCID td3.a missing")
            return
        }
        val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        var hooks = 0
        for (method in cls.declaredMethods) {
            if (method.name != "addCommonParams" ||
                method.returnType != String::class.java ||
                method.parameterTypes.firstOrNull() != String::class.java
            ) continue
            hooks += runCatching {
                XposedBridge.hookMethod(
                    method,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam<*>) {
                            val url = param.result as? String ?: return
                            // Passport/安全/电商接口必须与 App 内真实安装标识一致，否则
                            // 403 或 BFF 返回空体；内容接口继续使用虚拟安装标识，维持 110 基线。
                            if (url.contains("security.snssdk.com") ||
                                url.contains("/passport/") ||
                                url.contains("ecombdapi.com") ||
                                url.contains("ecom.snssdk.com") ||
                                url.contains("/luckycat/")
                            ) {
                                return
                            }
                            val content = identity.copy(
                                iid = identity.contentIid,
                                did = identity.contentDid
                            )
                            val rewritten = GuestIdentity.rewriteIds(url, content)
                            if (rewritten == url) return
                            param.result = rewritten
                            if (seen.size < 10 && seen.add(url.substringBefore('?'))) {
                                XposedLog.log(
                                    "VT-RPCID rewrite contentIid=${content.iid} " +
                                        "contentDid=${content.did}"
                                )
                            }
                        }
                    }
                )
                1
            }.getOrDefault(0)
        }
        XposedLog.log("VT-RPCID hooks=$hooks")
    }

    /**
     * 剪贴板 IPC 用宿主包名校验调用 UID；Guest 包名属于宿主 UID 之外，
     * 输入框聚焦触发 canPaste 时会抛 SecurityException。只替换包名字符串参数。
     */
    private fun hookClipboardPackage(current: GuestSession, hostPackage: String) {
        val proxy = runCatching {
            Class.forName("android.content.IClipboard\$Stub\$Proxy")
        }.getOrNull() ?: return
        var hooks = 0
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                for (i in param.args.indices) {
                    if (param.args[i] == current.record.sourcePackage) {
                        param.args[i] = hostPackage
                    }
                }
            }
        }
        for (method in proxy.declaredMethods) {
            if (method.parameterTypes.none { it == String::class.java }) continue
            hooks += runCatching {
                XposedBridge.hookMethod(method, hook)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("VT-CLIP $hostPackage hooks=$hooks")
    }

    /**
     * IMMS 用 editorInfo.packageName 校验调用 UID；Guest 包名属于真机原应用 UID，
     * 会被以 INVALID_PACKAGE_NAME 拒绝。仅在 startInput 的 Binder 调用期间
     * 换成宿主包名，调用后恢复，不改 App 自身看到的包名。
     */
    private fun hookImeEditorPackage(current: GuestSession, hostPackage: String) {
        // 所有 Guest 一视同仁：拒绝发生在 system_server（UID↔包名校验），
        // 与目标应用无关；此前只对红果启用导致抖音登录等输入框键盘唤起失败
        // （ImeTracker onFailed at PHASE_CLIENT_VIEW_SERVED → 视图永远 not served）。
        val saved =
            ThreadLocal.withInitial<ArrayDeque<Pair<android.view.inputmethod.EditorInfo, String>>> {
                ArrayDeque()
            }
        var hooks = 0
        for (className in listOf(
            "com.android.internal.inputmethod.IInputMethodManagerGlobalInvoker",
            "android.view.inputmethod.IInputMethodManagerGlobalInvoker"
        )) {
            val cls = runCatching { Class.forName(className) }.getOrNull() ?: continue
            for (method in cls.declaredMethods) {
                if (method.name != "startInputOrWindowGainedFocus" &&
                    method.name != "startInputOrWindowGainedFocusAsync"
                ) continue
                val index = method.parameterTypes.indexOfFirst {
                    it.name == "android.view.inputmethod.EditorInfo"
                }
                if (index < 0) continue
                hooks += runCatching {
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                                val info = param.args.getOrNull(index)
                                    as? android.view.inputmethod.EditorInfo ?: return
                                if (info.packageName != current.record.sourcePackage) return
                                saved.get()!!.addLast(info to info.packageName)
                                info.packageName = hostPackage
                            }

                            override fun afterHookedMethod(param: MethodHookParam<*>) {
                                val info = param.args.getOrNull(index)
                                    as? android.view.inputmethod.EditorInfo ?: return
                                val queue = saved.get()!!
                                val pair = queue.lastOrNull() ?: return
                                // 只恢复本回调真正改过的 EditorInfo；否则会把外层
                                // 或其它方法的恢复项错误弹出，导致包名永久残留。
                                if (pair.first !== info) return
                                queue.removeLast()
                                info.packageName = pair.second
                            }
                        }
                    )
                    1
                }.getOrDefault(0)
            }
        }
        XposedLog.log("VT-IME editor package hooks=$hooks host=$hostPackage")
    }

    /**
     * 模块常把日志/配置写到 guest 包名的公共媒体目录
     * (/storage/emulated/0/Android/media/<guest>)。容器进程使用宿主 UID，
     * 直接访问会被 scoped storage 拒绝；将这两个目录映射到 guest 数据目录。
     */
    private fun hookExternalPathRemap(current: GuestSession) {
        val guest = current.record.sourcePackage
        if (guest.isBlank()) return
        val mediaRoots = listOf(
            "/storage/emulated/0/Android/media/$guest",
            "/sdcard/Android/media/$guest",
            "/storage/self/primary/Android/media/$guest"
        )
        val dataRoots = listOf(
            "/storage/emulated/0/Android/data/$guest",
            "/sdcard/Android/data/$guest",
            "/storage/self/primary/Android/data/$guest"
        )
        val mediaTarget = File(current.record.dataDir, "external/media/$guest")
            .apply { mkdirs() }.absolutePath
        val dataTarget = File(current.record.dataDir, "external/data/$guest")
            .apply { mkdirs() }.absolutePath
        fun remap(path: String?): String? {
            if (path == null) return null
            for (root in mediaRoots) {
                if (path == root || path.startsWith("$root/")) {
                    return mediaTarget + path.substring(root.length)
                }
            }
            for (root in dataRoots) {
                if (path == root || path.startsWith("$root/")) {
                    return dataTarget + path.substring(root.length)
                }
            }
            return null
        }
        var hooks = 0
        for (constructor in File::class.java.declaredConstructors) {
            val types = constructor.parameterTypes
            if (types.firstOrNull() != String::class.java) continue
            hooks += runCatching {
                XposedBridge.hookMethod(
                    constructor,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam<*>) {
                            val first = param.args.getOrNull(0) as? String ?: return
                            val mapped = remap(first) ?: return
                            param.args[0] = mapped
                        }
                    }
                )
                1
            }.getOrDefault(0)
        }
        XposedLog.log("VT-STORE external path remap hooks=$hooks guest=$guest")
    }

    /**
     * 模块 App 单独作为容器 Guest 运行时，它把自己的设置写进该 Guest 的数据目录；
     * 而容器内目标应用里的模块代码通过 XSharedPreferences / libxposed remote file
     * 读宿主 files/module_prefs/<module>/。这里做单向镜像，让“容器内模块界面”的
     * 配置只作用于容器，不读写真机模块 App 的数据。
     */
    private fun hookModulePrefsMirror(current: GuestSession) {
        val host = hostApplication ?: return
        val packageName = current.record.sourcePackage
        val module = runCatching { ModuleStore.get(host).find(packageName) }.getOrNull() ?: return
        val mirrorDir = File(host.filesDir, "module_prefs/$packageName").apply { mkdirs() }
        val remoteMirrorDir = File(host.filesDir, "module_prefs/files/$packageName").apply { mkdirs() }
        val prefSources = listOfNotNull(
            File(current.record.dataDir, "shared_prefs").takeIf { it.isDirectory },
            current.record.deviceProtectedDataDir.takeIf { it.isNotBlank() }
                ?.let { File(it, "shared_prefs") }?.takeIf { it.isDirectory }
        )
        val fileSources = listOfNotNull(
            File(current.record.dataDir, "files").takeIf { it.isDirectory },
            current.record.deviceProtectedDataDir.takeIf { it.isNotBlank() }
                ?.let { File(it, "files") }?.takeIf { it.isDirectory }
        )
        XposedLog.log(
            "VT-MODPREFS mirror=${mirrorDir.absolutePath} remote=${remoteMirrorDir.absolutePath} " +
                "sources=${prefSources.joinToString(";") { it.absolutePath }} module=${module.label}"
        )
        val maxRemoteFileBytes = 4L * 1024 * 1024
        val maxRemoteTotalBytes = 16L * 1024 * 1024

        fun copyIfChanged(source: File, target: File): Boolean {
            // 模块也可能通过 libxposed service 直接写镜像（HookVip 的 put/delete）。
            // 较新的镜像视为权威，避免下一次生命周期同步用旧 prefs 覆盖新配置。
            if (target.isFile && target.lastModified() >= source.lastModified()) {
                return false
            }
            return runCatching {
                val temp = File(target.parentFile, target.name + ".tmp")
                source.copyTo(temp, overwrite = true)
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
                true
            }.getOrElse {
                XposedLog.log("VT-MODPREFS 复制 ${source.name} 失败: $it")
                false
            }
        }

        fun syncPrefs(): Int {
            var copied = 0
            for (dir in prefSources) {
                val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".xml") }
                    ?: continue
                for (file in files) {
                    if (copyIfChanged(file, File(mirrorDir, file.name))) copied += 1
                }
            }
            return copied
        }

        fun syncRemoteFiles(): Int {
            var copied = 0
            var bytes = 0L
            for (dir in fileSources) {
                val files = dir.listFiles { file ->
                    file.isFile && !file.name.startsWith("classes_") &&
                        file.length() in 1..maxRemoteFileBytes
                } ?: continue
                for (file in files) {
                    if (bytes + file.length() > maxRemoteTotalBytes) break
                    if (copyIfChanged(file, File(remoteMirrorDir, file.name))) {
                        copied += 1
                        bytes += file.length()
                    }
                }
            }
            return copied
        }

        val syncing = java.util.concurrent.atomic.AtomicBoolean(false)
        fun sync() {
            if (!syncing.compareAndSet(false, true)) return
            try {
                val prefs = syncPrefs()
                val files = syncRemoteFiles()
                if (prefs > 0 || files > 0) {
                    XposedLog.log(
                        "VT-MODPREFS 已同步 prefs=$prefs files=$files 到 $packageName"
                    )
                }
            } finally {
                syncing.set(false)
            }
        }
        sync()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val syncTask = Runnable { sync() }
        fun scheduleSync(delayMs: Long) {
            handler.removeCallbacks(syncTask)
            handler.postDelayed(syncTask, delayMs)
        }
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val target = param.thisObject ?: return
                if (target.javaClass.classLoader !== current.classLoader) return
                sync()
                // apply() 的落盘是异步的，页面退出后再补一次。
                scheduleSync(400)
            }
        }
        for (name in listOf("onPause", "onStop", "onDestroy")) {
            runCatching { XposedBridge.hookAllMethods(Activity::class.java, name, hook) }
        }
        // 设置页常驻前台时可能不触发 onPause；SharedPreferences 落盘后立即补一次镜像。
        val editorClass = runCatching {
            Class.forName("android.app.SharedPreferencesImpl\$EditorImpl")
        }.getOrNull()
        if (editorClass != null) {
            val editorHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam<*>) {
                    scheduleSync(250)
                }
            }
            for (name in listOf("apply", "commit")) {
                runCatching { XposedBridge.hookAllMethods(editorClass, name, editorHook) }
            }
        }
        XposedLog.log("VT-MODPREFS 同步已安装: $packageName (prefs+files)")
    }

    private fun hookDisableAutofill(current: GuestSession) {
        // autofill 会话的同步 binder 等待会让任意 Guest 的输入框主线程卡 2–5 秒，
        // 且容器内 autofill 本就因 UID↔包名不符不可用；对所有 Guest 跳过通知。
        val viewCls = runCatching { Class.forName("android.view.View") }.getOrNull()
        var hooks = 0
        if (viewCls != null) {
            hooks += runCatching {
                XposedBridge.hookAllMethods(
                    viewCls,
                    "notifyEnterOrExitForAutoFillIfNeeded",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam<*>) {
                            param.setResult(null)
                        }
                    }
                ).size
            }.getOrDefault(0)
        }
        val afm = runCatching { Class.forName("android.view.autofill.AutofillManager") }
            .getOrNull()
        if (afm != null) {
            for (name in listOf(
                "notifyViewEntered", "notifyViewEnteredLocked",
                "notifyViewExited", "notifyViewExitedLocked",
                "startSessionLocked"
            )) {
                hooks += runCatching {
                    XposedBridge.hookAllMethods(
                        afm,
                        name,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                                param.setResult(null)
                            }
                        }
                    ).size
                }.getOrDefault(0)
            }
        }
        val afmProxy = runCatching {
            Class.forName("android.view.autofill.IAutoFillManager\$Stub\$Proxy")
        }.getOrNull()
        if (afmProxy != null) {
            hooks += runCatching {
                XposedBridge.hookAllMethods(
                    afmProxy,
                    "startSession",
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam<*>) {
                            param.setResult(-1)
                        }
                    }
                ).size
            }.getOrDefault(0)
        }
        XposedLog.log("VT-AUTOFILL skip hooks=$hooks")
    }

    /**
     * 修正 Metasec 采集 SS_VERSION_NAME 时的类型错误。
     *
     * 容器里 PackageInfo.versionName 传入 Metasec 的 Bundle 后变成 Integer，
     * j3.d 里 Bundle.getString 抛 ClassCastException，采集线程随之中断，
     * x-argus 降级为 4 字节，服务端对 bookmall/reader 返回 110。
     * 只在取到的值不是 String 时用 Guest 真实 versionName 兜底。
     */
    private fun hookMetasecBundleVersion(current: GuestSession) {
        val baseBundle = runCatching {
            Class.forName("android.os.BaseBundle", false, current.classLoader)
        }.getOrNull() ?: return
        var logged = false
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                if (param.args.getOrNull(0) != "SS_VERSION_NAME") return
                val bundle = param.thisObject as? android.os.BaseBundle ?: return
                val value = runCatching { bundle.get("SS_VERSION_NAME") }.getOrNull()
                if (value is String) return
                param.setResult(current.record.versionName)
                if (!logged) {
                    logged = true
                    XposedLog.log(
                        "metasec SS_VERSION_NAME fixed=${current.record.versionName} " +
                            "was=${value?.javaClass?.simpleName}"
                    )
                }
            }
        }
        val n = runCatching { XposedBridge.hookAllMethods(baseBundle, "getString", hook).size }
            .getOrDefault(0)
        // 部分版本 Bundle 自己覆写了 getString（静态分派到 Bundle 而非 BaseBundle），
        // 一并挂钩，避免 shim 只装不上。
        val bundle = runCatching {
            Class.forName("android.os.Bundle", false, current.classLoader)
        }.getOrNull()
        val extra = bundle?.let {
            runCatching { XposedBridge.hookAllMethods(it, "getString", hook).size }.getOrDefault(0)
        } ?: 0
        XposedLog.log("metasec version-name shim installed=${n + extra}")
    }

    /**
     * 屏蔽 Guest 应用自带的“Xposed 检测”方法。
     *
     * 背景：番茄/红果的内容接口在容器内返回 ILLEGAL_ACCESS（直装正常）。
     * 应用内置了基于**调用栈**的 Xposed 检测：
     *
     * ```
     * DeviceUtils.isInstallXposed() {
     *     throw new Exception("hook");
     *     // 扫描 stackTraceElement.getClassName().contains("de.robv.android.xposed")
     * }
     * ```
     *
     * 容器所有 Hook 派发都在 Guest 方法之上留下 `de.robv.android.xposed.XC_MethodHook`
     * 栈帧，所以只要检测发生在任意被 Hook 的调用路径里就会命中。
     *
     * 这里只覆盖已确认存在的检测入口，不动其它设备信息逻辑。
     */
    private fun hookGuestAntiDetection(current: GuestSession) {
        val targets = listOf(
            "com.bytedance.android.standard.tools.device.DeviceUtils" to "isInstallXposed",
            "com.bytedance.common.utility.DeviceUtils" to "isInstallXposed",
            "com.ss.android.socialbase.appdownloader.util.SecurityUtils" to "isXposedExist",
            "com.tencent.tinker.lib.utils.Utils" to "isXposedExists"
        )
        var installed = 0
        for ((className, methodName) in targets) {
            val clazz = runCatching {
                Class.forName(className, false, current.classLoader)
            }.getOrNull() ?: continue
            val label = "$className.$methodName"
            val hook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    if (antiDetectionHits.add(label)) {
                        XposedLog.log("anti-detection hit: $label -> false")
                    }
                    param.setResult(false)
                }
            }
            val count = runCatching {
                XposedBridge.hookAllMethods(clazz, methodName, hook).size
            }.getOrDefault(0)
            if (count > 0) installed += count
        }
        XposedLog.log("Guest anti-detection shims installed=$installed")
    }

    fun installBytedanceDiagnostics(current: GuestSession) {
        if (!File(current.host.filesDir, "vt_net_trace").isFile) return
        if (diagnosticsInstalled) return
        diagnosticsInstalled = true
        runCatching {
            val errorClass = Class.forName(
                "com.dragon.read.base.http.exception.ErrorCodeException",
                false,
                current.classLoader
            )
            XposedBridge.hookAllConstructors(
                errorClass,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val code = param.args.filterIsInstance<Int>().firstOrNull() ?: return
                        if (code != 110) return
                        val message = param.args.filterIsInstance<String>().firstOrNull()
                        XposedLog.log(
                            "NET110 message=$message\n" +
                                android.util.Log.getStackTraceString(Throwable())
                        )
                    }
                }
            )
            val netReqClass = Class.forName(
                "com.dragon.read.util.NetReqUtil", false, current.classLoader
            )
            XposedBridge.hookAllMethods(
                netReqClass,
                "doAfterDeserialization",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val response = param.args.getOrNull(3) ?: return
                        val code = runCatching {
                            response.javaClass.getField("code").get(response) as Int
                        }.getOrNull() ?: return
                        if (code != 110) return
                        val url = param.args.getOrNull(0) as? String
                        val headers = param.args.getOrNull(4)?.toString()
                        XposedLog.log(
                            "NET110 url=$url\nheaders=$headers\nbody=$response"
                        )
                    }
                }
            )
            val httpClass = Class.forName(
                "com.bytedance.retrofit2.SsHttpCall", false, current.classLoader
            )
            XposedBridge.hookAllMethods(
                httpClass,
                "execute",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam<*>) {
                        val request = getObjectField(param.thisObject, "delayRequest")
                            ?: getObjectField(param.thisObject, "originalRequest")
                        val url = runCatching {
                            request?.javaClass?.getMethod("url")?.invoke(request)?.toString()
                        }.getOrNull() ?: runCatching {
                            request?.javaClass?.getMethod("getUrl")?.invoke(request)?.toString()
                        }.getOrNull() ?: runCatching {
                            request?.javaClass?.declaredFields?.firstNotNullOfOrNull { f ->
                                f.isAccessible = true
                                val value = f.get(request)
                                value?.toString()?.takeIf { it.contains("http") }
                            }
                        }.getOrNull()
                        if (url != null && loggedUrls.add(url)) {
                            val result = param.result
                            val body = runCatching {
                                result?.javaClass?.getMethod("body")?.invoke(result)
                            }.getOrNull()
                            val code = runCatching {
                                body?.javaClass?.getField("code")?.get(body) as Int
                            }.getOrNull()
                            XposedLog.log("HTTP url=$url code=$code body=${body?.toString()?.take(300)}")
                            if (url.contains("reader/full") || url.contains("batch_full")) {
                                val requestFields = request?.javaClass?.declaredFields?.joinToString {
                                    runCatching {
                                        it.isAccessible = true
                                        it.name + "=" + it.get(request)
                                    }.getOrDefault(it.name)
                                }
                                val bodyFields = body?.javaClass?.declaredFields?.joinToString {
                                    runCatching {
                                        it.isAccessible = true
                                        it.name + "=" + it.get(body)
                                    }.getOrDefault(it.name)
                                }
                                val extraInfo = request?.let { getObjectField(it, "extraInfo") }
                                val extraFields = extraInfo?.javaClass?.declaredFields?.joinToString {
                                    runCatching {
                                        it.isAccessible = true
                                        it.name + "=" + it.get(extraInfo)
                                    }.getOrDefault(it.name)
                                }
                                val httpInfo = body?.let { getObjectField(it, "c") }
                                val httpFields = httpInfo?.javaClass?.declaredFields?.joinToString {
                                    runCatching {
                                        it.isAccessible = true
                                        it.name + "=" + it.get(httpInfo)
                                    }.getOrDefault(it.name)
                                }
                                XposedLog.log(
                                    "FULLREQ url=$url\nrequest=$requestFields\n" +
                                        "extra=$extraFields\nhttp=$httpFields\nbody=$bodyFields"
                                )
                            }
                        }
                    }
                }
            )
            XposedLog.log("Fanqie network diagnostics installed")
        }.onFailure { XposedLog.log("Fanqie diagnostics failed: $it") }
    }

    private fun patchGuestContext(context: Context?) {
        val current = session ?: return
        if (context == null) return
        try {
            if (context.packageName != current.record.sourcePackage) return
            val base = if (context is android.content.ContextWrapper) context.baseContext else context
            val resolver = getObjectField(base, "mContentResolver")
            if (resolver != null) {
                setObjectField(resolver, "mPackageName", current.host.packageName)
            }
            setObjectField(base, "mOpPackageName", current.host.packageName)
            runCatching {
                setObjectField(base, "mAttributionSource", current.host.attributionSource)
            }
        } catch (t: Throwable) {
            XposedLog.log("patchGuestContext failed: $t")
        }
    }

    private fun hookActivityAttach() {
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                patchGuestContext(param.args.filterIsInstance<Context>().firstOrNull())
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "attach", hook)
        }.onFailure { XposedLog.log("hook Activity.attach failed: $it") }
    }

    private fun hookStartActivity() {
        val single = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val args = param.args
                val intentIndex = args.indexOfFirst { it is Intent }
                if (intentIndex < 0) return
                val intent = args[intentIndex] as? Intent ?: return
                val fromActivity = args.any { it is Activity }
                val routed = routeGuestIntent(current, intent, fromActivity) ?: return
                args[intentIndex] = routed
                patchStartActivityArgs(current, args)
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(Instrumentation::class.java, "execStartActivity", single)
        }.onFailure { XposedLog.log("hook execStartActivity failed: $it") }

        // Activity.startActivities 走 execStartActivities(AsUser)，不经过 execStartActivity。
        val multiple = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val args = param.args
                val arrayIndex = args.indexOfFirst { it is Array<*> && it.any { item -> item is Intent } }
                if (arrayIndex < 0) return
                @Suppress("UNCHECKED_CAST")
                val intents = args[arrayIndex] as? Array<Intent?> ?: return
                val fromActivity = args.any { it is Activity }
                var routed = false
                for (i in intents.indices) {
                    val original = intents[i] ?: continue
                    val stub = routeGuestIntent(current, original, fromActivity) ?: continue
                    intents[i] = stub
                    routed = true
                }
                if (routed) patchStartActivityArgs(current, args)
            }
        }
        for (name in listOf("execStartActivities", "execStartActivitiesAsUser")) {
            runCatching {
                XposedBridge.hookAllMethods(Instrumentation::class.java, name, multiple)
            }.onFailure { XposedLog.log("hook $name failed: $it") }
        }
    }

    private fun routeGuestIntent(
        current: GuestSession,
        intent: Intent,
        fromActivity: Boolean
    ): Intent? {
        if (current.isStubIntent(intent)) return null
        if (!current.isGuestTarget(intent)) return null
        val requestedClass = intent.component?.className
            ?: current.record.launcherActivity
            ?: return null
        val targetClass = current.resolveActivityClass(requestedClass) ?: return null
        if (!current.record.activities.containsKey(requestedClass) &&
            !current.record.activities.containsKey(targetClass)
        ) {
            XposedLog.log("未声明的 guest Activity，使用默认配置: $targetClass")
        }
        val targetSlot = current.targetSlotForActivity(targetClass)
        val stub = current.stubIntentFor(intent, requestedClass, fromActivity, targetSlot)
        XposedLog.log(
            "startActivity 路由: ${current.record.sourcePackage}/$targetClass -> " +
                "${stub.component?.className}, process=" +
                "${current.activityProcessName(targetClass) ?: current.record.sourcePackage}, " +
                "slot=$targetSlot"
        )
        return stub
    }

    private fun patchStartActivityArgs(current: GuestSession, args: Array<Any?>) {
        // ActivityTaskManager verifies that the attribution package belongs to the
        // calling UID. Replace the guest context/package with the host identity.
        val contextIndex = args.indexOfFirst { it is Context }
        if (contextIndex >= 0 && args[contextIndex] !is Activity) {
            // Keep a Guest Activity as the result receiver. Its Context identity hooks
            // already report the host package; replacing it with the Application would
            // silently drop onActivityResult callbacks (e.g. login/captcha flows).
            args[contextIndex] = current.host
        }
        for (i in args.indices) {
            if (args[i] is String && args[i] == current.record.sourcePackage) {
                args[i] = current.host.packageName
            }
        }
    }

    /**
     * 修复 Guest Activity 拉起下一个 Activity 时被系统拒绝：
     *
     * ```
     * W ActivityTaskManager: Permission Denial: package=com.phoenix.read
     *     does not belong to uid=10585
     * ```
     *
     * Instrumentation.execStartActivity 会把 `who.getOpPackageName()` 作为
     * callingPackage 经 IActivityTaskManager 发给系统（Android 16 framework.jar
     * 反汇编确认，method@8fe4）。Guest 的 Context 必须对应用报告 Guest 包名
     * （否则包名视图自相矛盾），但内核 UID 仍是宿主，服务端归属校验必然失败，
     * 整个 startActivity 被丢弃 —— 表现为启动页之后直接回桌面。
     *
     * 修法：只改写 binder 调用参数，把 callingPackage 换回宿主。
     * 应用可见的 getOpPackageName 仍是 Guest 包名，不受影响。
     */
    private fun hookActivityTaskManagerAttribution() {
        val proxyClass = runCatching {
            Class.forName("android.app.IActivityTaskManager\$Stub\$Proxy")
        }.getOrNull() ?: return
        val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val args = param.args ?: return
                var changed = false
                for (i in args.indices) {
                    if (args[i] == current.record.sourcePackage) {
                        args[i] = current.host.packageName
                        changed = true
                    }
                }
                if (changed && logged.add(param.method?.name.orEmpty())) {
                    XposedLog.log(
                        "ActivityTaskManager attribution rewritten: " +
                            "${param.method?.name} -> ${current.host.packageName}"
                    )
                }
            }
        }
        var installed = 0
        for (method in proxyClass.declaredMethods) {
            if (!method.name.startsWith("startActivity")) continue
            installed += runCatching {
                XposedBridge.hookMethod(method, hook)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("ActivityTaskManager attribution hooks installed=$installed")
    }

    private fun hookPerformLaunchActivity() {
        val activityThread = runCatching { Class.forName("android.app.ActivityThread") }.getOrNull()
            ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val recorded = param.args.getOrNull(0) ?: return
                val stubIntent = getObjectField(recorded, "intent") as? Intent ?: return
                val host = hostApplication ?: return
                val hostPackage = host.packageName
                val component = stubIntent.component ?: return
                if (component.packageName != hostPackage ||
                    !component.className.startsWith(GuestSession.STUB_PACKAGE_PREFIX) ||
                    !stubIntent.hasExtra(GuestSession.EXTRA_GUEST_ID)
                ) {
                    return
                }
                val guestId = stubIntent.getStringExtra(GuestSession.EXTRA_GUEST_ID) ?: return
                val guestClass = stubIntent.getStringExtra(GuestSession.EXTRA_GUEST_CLASS) ?: return
                val guestComponent =
                    stubIntent.getStringExtra(GuestSession.EXTRA_GUEST_COMPONENT)
                val current = ensureSession(host, guestId, stubIntent) ?: return
                // Load modules before Instrumentation.newActivity() so constructor hooks on the
                // launcher Activity are installed in time (legacy Xposed loads even earlier).
                current.loadModulesOnce(null)
                current.ensureApplication()
                setObjectField(recorded, "packageInfo", current.loadedApk)
                setObjectField(
                    recorded,
                    "activityInfo",
                    current.activityInfoFor(guestComponent ?: guestClass, resolveAlias = false)
                )
                val guestIntent = current.guestIntentFrom(stubIntent, guestClass, guestComponent)
                setObjectField(recorded, "intent", guestIntent)
                if (param.args.size > 1 && param.args[1] is Intent) {
                    param.args[1] = guestIntent
                }
                XposedLog.log(
                    "启动 guest Activity: ${current.record.sourcePackage}/$guestClass" +
                        (guestComponent?.let { " alias=$it" } ?: "")
                )
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(activityThread, "performLaunchActivity", hook)
        }.onFailure { XposedLog.log("hook performLaunchActivity failed: $it") }
    }

    private fun hookNewActivity() {
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val className = param.args.getOrNull(1) as? String ?: return
                val target = current.record.activities[className]?.targetActivity
                    ?.takeIf { it.isNotBlank() } ?: return
                param.args[1] = target
                XposedLog.log("Activity alias instantiated: $className -> $target")
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(Instrumentation::class.java, "newActivity", hook)
        }.onFailure { XposedLog.log("hook Instrumentation.newActivity failed: $it") }
    }

    /**
     * Guest 的 Application/Activity 实例运行在宿主 stub 组件里，框架按 stub 清单
     * 应用主题；真机上继承 Activity/Application 主题的 Dialog 窗口拿到的则是
     * 应用自己清单的主题（含 windowFullscreen 等窗口属性）。主题缺失会让这类
     * 对话框窗口丢掉 LAYOUT_IN_SCREEN/FULLSCREEN 等 flags、被导航栏内缩，
     * 表现为评论编辑器/表情面板整体上移、底部露出下层栏。
     * 在 onCreate 之前按 Guest 记录的主题补一次 setTheme（与真机时序一致）。
     */
    private fun hookGuestActivityTheme() {
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val activity = param.args.getOrNull(0) as? Activity ?: return
                if (activity.javaClass.classLoader !== current.classLoader) return
                val info = current.activityInfoFor(activity.javaClass.name, resolveAlias = false)
                val theme = info.theme.takeIf { it != 0 }
                    ?: current.record.applicationTheme.takeIf { it != 0 }
                    ?: return
                applyGuestTheme(activity, theme)
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(
                Instrumentation::class.java, "callActivityOnCreate", hook
            )
        }.onFailure { XposedLog.log("hook callActivityOnCreate theme failed: $it") }
    }

    private fun applyGuestTheme(ctx: Context, themeRes: Int) {
        if (themeRes == 0) return
        if (runCatching { ctx.resources.getResourceTypeName(themeRes) }.isFailure) return
        runCatching {
            ctx.setTheme(themeRes)
            XposedLog.log(
                "[VT] guest theme applied: ${ctx.javaClass.name} -> 0x" +
                    Integer.toHexString(themeRes)
            )
        }.onFailure { XposedLog.log("guest setTheme failed: 0x${Integer.toHexString(themeRes)} $it") }
    }

    private fun hookApplicationLifecycle() {
        val newApplicationHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val app = param.result as? Application ?: return
                val context = param.args.filterIsInstance<Context>().lastOrNull()
                val samePackage = context?.packageName == current.record.sourcePackage
                val sameLoader = app.javaClass.classLoader === current.classLoader
                if (samePackage || sameLoader) {
                    current.guestApplication = app
                    XposedLog.log("创建 guest Application: ${app.javaClass.name}")
                }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(Instrumentation::class.java, "newApplication", newApplicationHook)
        }.onFailure { XposedLog.log("hook newApplication failed: $it") }

        val onCreateHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val app = param.args.getOrNull(0) as? Application ?: return
                if (current.guestApplication === app ||
                    (app.packageName == current.record.sourcePackage &&
                        app.javaClass.classLoader === current.classLoader)
                ) {
                    current.guestApplication = app
                    patchGuestContext(app.baseContext)
                    applyGuestTheme(app, current.record.applicationTheme)
                    current.loadModulesOnce(app)
                    // Providers are installed before Application.onCreate in real Android.
                    current.installProvidersOnce(app)
                    // 系统服务的 attribution 兜底必须在 Guest Application 就绪后安装：
                    // 需要 Guest 与宿主两侧的服务实例来比对。
                    runCatching { hookAttributionGuardedServices() }
                        .onFailure { XposedLog.log("hookAttributionGuardedServices failed: $it") }
                }
            }

            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val app = param.args.getOrNull(0) as? Application ?: return
                if (current.guestApplication === app ||
                    (app.packageName == current.record.sourcePackage &&
                        app.javaClass.classLoader === current.classLoader)
                ) {
                    current.installStaticReceiversOnce(app)
                }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(
                Instrumentation::class.java, "callApplicationOnCreate", onCreateHook
            )
        }.onFailure { XposedLog.log("hook callApplicationOnCreate failed: $it") }
    }

    /**
     * WebView 沙箱子进程用 BIND_EXTERNAL_SERVICE 绑定 com.google.android.webview 的
     * SandboxedProcessService；AMS 要求 callingPackage 属于调用 UID。Guest 的 Context
     * 传给 AMS 的包名可能是 null 或 Guest 包名，都会抛
     * `SecurityException: BIND_EXTERNAL_SERVICE failed, calling package not owned by
     * calling UID`，表现为验证码 WebView 一直黑屏转圈。这里只改 binder 参数。
     */
    private fun hookActivityManagerBindAttribution() {
        val proxy = runCatching {
            Class.forName("android.app.IActivityManager\$Stub\$Proxy")
        }.getOrNull() ?: return
        val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val name = param.method.name
                if (!name.startsWith("bind")) return
                val args = param.args
                // 所有重载的末尾形状都是 (…, instanceName?, callingPackage, attributionTag?,
                // userId)，callingPackage 固定位于倒数第二个参数。
                val index = args.size - 2
                if (index !in args.indices) return
                val value = args[index] as? String
                if (value != null && value != current.record.sourcePackage) return
                args[index] = current.host.packageName
                if (logged.size < 10 && logged.add("$name:$value")) {
                    XposedLog.log("VT-AMBIND $name callingPackage=$value -> ${current.host.packageName}")
                }
            }
        }
        var hooks = 0
        for (method in proxy.declaredMethods) {
            if (!method.name.startsWith("bind")) continue
            hooks += runCatching {
                XposedBridge.hookMethod(method, hook)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("VT-AMBIND hooks=$hooks")
    }

    private fun hookServices() {
        hookActivityManagerBindAttribution()
        val contextImpl = runCatching { hostApplication?.baseContext?.javaClass }.getOrNull()
            ?: run {
                XposedLog.log("hookServices: ContextImpl not found")
                return
            }
        val startHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val intent = param.args.filterIsInstance<Intent>().firstOrNull() ?: return
                val className = current.resolveServiceClass(intent) ?: return
                val targetSlot = current.targetSlotForService(className)
                if (targetSlot != current.slot) {
                    val stub = current.stubServiceIntentFor(intent, className, targetSlot)
                    try {
                        Hooker.beginBypass()
                        current.host.startService(stub)
                        param.setResult(ComponentName(current.record.sourcePackage, className))
                        XposedLog.log("跨进程 startService: $className -> slot=$targetSlot")
                    } catch (t: Throwable) {
                        XposedLog.log("跨进程 startService 失败: $className $t")
                        XposedLog.log(t)
                    } finally {
                        Hooker.endBypass()
                    }
                    return
                }
                val component = current.startGuestService(intent) ?: return
                param.setResult(component)
                XposedLog.log("Guest service started locally: ${component.className}")
            }
        }
        var installed = 0
        installed += runCatching { XposedBridge.hookAllMethods(contextImpl, "startService", startHook).size }.getOrDefault(0)
        installed += runCatching { XposedBridge.hookAllMethods(contextImpl, "startForegroundService", startHook).size }.getOrDefault(0)

        val bindHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val intent = param.args.filterIsInstance<Intent>().firstOrNull() ?: return
                val connection = param.args.filterIsInstance<android.content.ServiceConnection>().firstOrNull() ?: return
                val className = current.resolveServiceClass(intent) ?: return
                val targetSlot = current.targetSlotForService(className)
                if (targetSlot != current.slot) {
                    val stub = current.stubServiceIntentFor(intent, className, targetSlot)
                    val flags = param.args.filterIsInstance<Int>().firstOrNull()
                        ?: Context.BIND_AUTO_CREATE
                    try {
                        Hooker.beginBypass()
                        val bound = current.host.bindService(stub, connection, flags)
                        if (bound) remoteBindings.add(connection)
                        param.setResult(bound)
                        XposedLog.log("跨进程 bindService: $className -> slot=$targetSlot result=$bound")
                    } catch (t: Throwable) {
                        XposedLog.log("跨进程 bindService 失败: $className $t")
                        XposedLog.log(t)
                    } finally {
                        Hooker.endBypass()
                    }
                    return
                }
                if (current.bindGuestService(intent, connection)) {
                    param.setResult(true)
                }
            }
        }
        installed += runCatching { XposedBridge.hookAllMethods(contextImpl, "bindService", bindHook).size }.getOrDefault(0)

        val unbindHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val connection = param.args.filterIsInstance<android.content.ServiceConnection>().firstOrNull()
                    ?: return
                if (remoteBindings.remove(connection)) {
                    try {
                        Hooker.beginBypass()
                        current.host.unbindService(connection)
                        XposedLog.log("跨进程 unbindService")
                    } catch (t: Throwable) {
                        XposedLog.log("跨进程 unbindService 失败: $t")
                    } finally {
                        Hooker.endBypass()
                    }
                    param.setResult(null)
                    return
                }
                current.unbindGuestService(connection)
                param.setResult(null)
            }
        }
        installed += runCatching { XposedBridge.hookAllMethods(contextImpl, "unbindService", unbindHook).size }.getOrDefault(0)

        val stopHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val intent = param.args.filterIsInstance<Intent>().firstOrNull() ?: return
                val className = current.resolveServiceClass(intent) ?: return
                val targetSlot = current.targetSlotForService(className)
                if (targetSlot != current.slot) {
                    val stub = current.stubServiceIntentFor(intent, className, targetSlot)
                    try {
                        Hooker.beginBypass()
                        current.host.stopService(stub)
                        param.setResult(true)
                        XposedLog.log("跨进程 stopService: $className -> slot=$targetSlot")
                    } catch (t: Throwable) {
                        XposedLog.log("跨进程 stopService 失败: $className $t")
                    } finally {
                        Hooker.endBypass()
                    }
                    return
                }
                if (current.stopGuestService(intent)) {
                    param.setResult(true)
                }
            }
        }
        installed += runCatching { XposedBridge.hookAllMethods(contextImpl, "stopService", stopHook).size }.getOrDefault(0)

        val startForegroundHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val service = param.thisObject as? android.app.Service ?: return
                if (!current.isGuestService(service)) return
                val id = param.args.firstOrNull { it is Int } as? Int ?: 0
                val notification = param.args.firstOrNull { it is android.app.Notification }
                    as? android.app.Notification
                if (notification != null) {
                    current.virtualizeStartForeground(service, id, notification)
                }
                param.setResult(null)
            }
        }
        installed += runCatching {
            XposedBridge.hookAllMethods(
                android.app.Service::class.java, "startForeground", startForegroundHook
            ).size
        }.getOrDefault(0)

        val stopForegroundHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val service = param.thisObject as? android.app.Service ?: return
                if (!current.isGuestService(service)) return
                val remove = when (val arg = param.args.getOrNull(0)) {
                    is Boolean -> arg
                    is Int -> arg and android.app.Service.STOP_FOREGROUND_REMOVE != 0
                    else -> true
                }
                current.virtualizeStopForeground(service, remove)
                param.setResult(null)
            }
        }
        for (name in listOf("stopForeground", "stopForegroundRemove")) {
            installed += runCatching {
                XposedBridge.hookAllMethods(
                    android.app.Service::class.java, name, stopForegroundHook
                ).size
            }.getOrDefault(0)
        }

        val stopSelfHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val service = param.thisObject as? android.app.Service ?: return
                if (!current.isGuestService(service)) return
                current.requestStopGuestService(service)
                val method = param.method as? java.lang.reflect.Method
                param.setResult(
                    if (method?.returnType == Boolean::class.javaPrimitiveType) true else null
                )
            }
        }
        for (name in listOf("stopSelf", "stopSelfResult")) {
            installed += runCatching {
                XposedBridge.hookAllMethods(
                    android.app.Service::class.java, name, stopSelfHook
                ).size
            }.getOrDefault(0)
        }
        XposedLog.log("Guest service hooks installed=$installed")
    }

    private fun hookBroadcasts() {
        val contextImpl = runCatching { hostApplication?.baseContext?.javaClass }.getOrNull()
            ?: return
        val registerHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val context = param.thisObject as? Context ?: return
                if (context.packageName != current.record.sourcePackage) return
                val receiver = param.args.filterIsInstance<android.content.BroadcastReceiver>().firstOrNull()
                val filter = param.args.filterIsInstance<android.content.IntentFilter>().firstOrNull()
                    ?: return
                val sticky = try {
                    Hooker.beginBypass()
                    if (android.os.Build.VERSION.SDK_INT >= 33) {
                        current.host.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        @Suppress("DEPRECATION")
                        current.host.registerReceiver(receiver, filter)
                    }
                } finally {
                    Hooker.endBypass()
                }
                if (receiver != null) current.markReceiverRegistered(receiver, filter)
                param.setResult(sticky)
            }
        }
        runCatching { XposedBridge.hookAllMethods(contextImpl, "registerReceiver", registerHook) }

        val unregisterHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val receiver = param.args.filterIsInstance<android.content.BroadcastReceiver>().firstOrNull()
                if (!current.isGuestReceiver(receiver)) return
                current.unmarkReceiver(receiver)
                try {
                    Hooker.beginBypass()
                    var clazz: Class<*>? = current.host.javaClass
                    while (clazz != null) {
                        try {
                            clazz.getMethod("unregisterReceiver", android.content.BroadcastReceiver::class.java)
                                .invoke(current.host, receiver)
                            break
                        } catch (_: NoSuchMethodException) {
                            clazz = clazz.superclass
                        }
                    }
                } finally {
                    Hooker.endBypass()
                }
                param.setResult(null)
            }
        }
        runCatching { XposedBridge.hookAllMethods(contextImpl, "unregisterReceiver", unregisterHook) }

        val sendHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val context = param.thisObject as? Context ?: return
                if (context.packageName != current.record.sourcePackage) return
                param.args.filterIsInstance<Intent>().firstOrNull()?.let { maybeRelayBroadcast(current, it) }
                try {
                    val target = current.host.baseContext ?: current.host
                    val method = param.method as? java.lang.reflect.Method ?: return
                    val intent = param.args.filterIsInstance<Intent>().firstOrNull()
                    if (intent != null && current.hasGuestAction(intent.action)) {
                        intent.setPackage(current.host.packageName)
                    }
                    Hooker.beginBypass()
                    method.invoke(target, *param.args)
                    param.setResult(null)
                } catch (t: Throwable) {
                    XposedLog.log("Guest broadcast send failed: ${t.cause ?: t}")
                    XposedLog.log(t.cause ?: t)
                } finally {
                    Hooker.endBypass()
                }
            }
        }
        for (name in listOf("sendBroadcast", "sendBroadcastAsUser", "sendOrderedBroadcast", "sendOrderedBroadcastAsUser")) {
            runCatching { XposedBridge.hookAllMethods(contextImpl, name, sendHook) }
        }
        XposedLog.log("Guest broadcast hooks installed")
    }

    private fun hookActivityResults() {
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val activity = param.thisObject as? Activity ?: return
                if (activity.packageName != current.record.sourcePackage) return
                val request = param.args.getOrNull(0) as? Int ?: 0
                val result = param.args.getOrNull(1) as? Int ?: 0
                XposedLog.log(
                    "Guest Activity result: ${activity.javaClass.simpleName} " +
                        "req=$request res=$result"
                )
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "onActivityResult", hook)
        }.onFailure { XposedLog.log("hook onActivityResult failed: $it") }
    }

    /**
     * 系统把 Guest Manifest 里的静态 Receiver 直接分发给容器进程时，
     * ActivityThread 用的是宿主 LoadedApk 的 classloader，找不到 Guest 类
     * （实测红果 t41.c → ClassNotFoundException → 进程被杀 + “VT 反复停止”）。
     * 在 AppComponentFactory 实例化前用 Guest classloader 接管；
     * 类确实不存在时返回空接收器，宁可丢一次广播也不杀进程。
     */
    private fun hookReceiverInstantiation() {
        val noop = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = Unit
        }
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val loader = param.args.getOrNull(0) as? ClassLoader ?: return
                val className = param.args.getOrNull(1) as? String ?: return
                if (runCatching { loader.loadClass(className) }.isSuccess) return
                val guestLoader = session?.classLoader
                val receiver = guestLoader?.let {
                    runCatching {
                        it.loadClass(className).getDeclaredConstructor().newInstance()
                            as android.content.BroadcastReceiver
                    }.getOrNull()
                }
                if (receiver != null) {
                    param.setResult(receiver)
                    XposedLog.log("receiver via guest loader: $className")
                } else {
                    param.setResult(noop)
                    XposedLog.log("receiver dropped (not in guest loader): $className")
                }
            }
        }
        var installed = 0
        for (name in listOf("android.app.AppComponentFactory", "androidx.core.app.CoreComponentFactory")) {
            val cls = runCatching { Class.forName(name) }.getOrNull() ?: continue
            installed += runCatching {
                XposedBridge.hookAllMethods(cls, "instantiateReceiver", hook).size
            }.getOrDefault(0)
        }
        XposedLog.log("receiver instantiation hooks installed=$installed")
    }

    private fun hookOnNewIntent() {
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val intent = param.args.getOrNull(0) as? Intent ?: return
                if (!current.isStubIntent(intent)) return
                val guestClass = intent.getStringExtra(GuestSession.EXTRA_GUEST_CLASS) ?: return
                param.args[0] = current.guestIntentFrom(intent, guestClass)
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "onNewIntent", hook)
        }.onFailure { XposedLog.log("hook onNewIntent failed: $it") }
    }

    private fun hookActivityManagerExtras() {
        val amClass = runCatching { Class.forName("android.app.ActivityManager") }
            .getOrNull() ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val method = param.method as? java.lang.reflect.Method ?: return
                if (!method.name.contains("ProcessExitReason")) return
                val pkg = param.args.filterIsInstance<String>().firstOrNull()
                if (pkg == null || pkg == current.record.sourcePackage) {
                    param.setResult(emptyList<Any>())
                    XposedLog.log("ActivityManager.${method.name} shimmed for guest")
                }
            }
        }
        var installed = 0
        for (name in listOf(
            "getHistoricalProcessExitReasons", "getHistoricalProcessExitReasonsForUser",
            "getProcessExitReason", "getProcessExitReasons"
        )) {
            installed += runCatching {
                XposedBridge.hookAllMethods(amClass, name, hook).size
            }.getOrDefault(0)
        }
        XposedLog.log("ActivityManager extras shims installed=$installed")
    }

    private fun hookGuestTopActivity() {
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val activity = param.thisObject as? Activity ?: return
                if (activity.javaClass.classLoader !== current.classLoader) return
                current.currentActivityClass = activity.javaClass.name
                val taskId = runCatching { activity.taskId }.getOrDefault(0)
                if (taskId > 0) current.guestTaskIds.add(taskId)
            }
        }
        runCatching { XposedBridge.hookAllMethods(Activity::class.java, "onCreate", hook) }
        runCatching { XposedBridge.hookAllMethods(Activity::class.java, "onResume", hook) }
    }

    private fun hookActivityManagerIdentity() {
        val amClass = runCatching { Class.forName("android.app.ActivityManager") }
            .getOrNull() ?: return
        val runningHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                @Suppress("UNCHECKED_CAST")
                val list = param.result as? List<ActivityManager.RunningAppProcessInfo>
                    ?: return
                val filtered = list.filter {
                    it.pid != Process.myPid() &&
                        !it.processName.startsWith(current.host.packageName)
                }
                val info = ActivityManager.RunningAppProcessInfo()
                info.processName = current.guestProcessName
                info.pid = Process.myPid()
                info.uid = Process.myUid()
                info.pkgList = arrayOf(current.record.sourcePackage)
                param.result = ArrayList(filtered).apply { add(0, info) }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(amClass, "getRunningAppProcesses", runningHook)
        }
        val taskHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                @Suppress("UNCHECKED_CAST")
                val tasks = param.result as? List<ActivityManager.RunningTaskInfo> ?: return
                param.result = tasks.mapNotNull { task ->
                    if (!isGuestTask(current, task.taskId, task.baseIntent)) return@mapNotNull null
                    rewriteGuestTask(current, task)
                    task
                }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(amClass, "getRunningTasks", taskHook)
        }
        val appTasksHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                // Guest 包名不属于宿主 UID，直接调用会让 AMS 抛 SecurityException；
                // 用宿主身份取任务，再过滤成 Guest 自己的任务。
                val hostManager = current.host.getSystemService(Context.ACTIVITY_SERVICE)
                    as? ActivityManager ?: return
                val tasks = try {
                    Hooker.beginBypass()
                    hostManager.appTasks
                } catch (t: Throwable) {
                    XposedLog.log("getAppTasks host query failed: $t")
                    emptyList()
                } finally {
                    Hooker.endBypass()
                }
                param.setResult(
                    tasks.filter { task ->
                        val info = runCatching { task.taskInfo }.getOrNull() ?: return@filter false
                        if (!isGuestTask(current, info.taskId, info.baseIntent)) return@filter false
                        rewriteGuestTask(current, info)
                        true
                    }
                )
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(amClass, "getAppTasks", appTasksHook)
        }
        val servicesHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                @Suppress("UNCHECKED_CAST")
                val reported = param.result as? List<ActivityManager.RunningServiceInfo>
                    ?: return
                val guestEntries = current.runningServiceNames().map { className ->
                    ActivityManager.RunningServiceInfo().apply {
                        service = ComponentName(current.record.sourcePackage, className)
                        pid = Process.myPid()
                        uid = Process.myUid()
                        process = current.jobServiceProcessName(className)
                        foreground = current.isServiceForeground(className)
                    }
                }
                param.result = reported.filter {
                    it.service?.packageName != current.host.packageName
                } + guestEntries
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(amClass, "getRunningServices", servicesHook)
        }
        val appTaskInfoHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val info = param.result as? android.app.ActivityManager.RecentTaskInfo ?: return
                if (!isGuestTask(current, info.taskId, info.baseIntent)) return
                rewriteGuestTask(current, info)
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(
                ActivityManager.AppTask::class.java, "getTaskInfo", appTaskInfoHook
            )
        }
        XposedLog.log("ActivityManager running-process/task identity installed")
    }

    private fun isGuestTask(current: GuestSession, taskId: Int, baseIntent: Intent?): Boolean =
        taskId in current.guestTaskIds ||
            baseIntent?.getStringExtra(GuestSession.EXTRA_GUEST_ID) == current.record.id

    private fun rewriteGuestTask(current: GuestSession, task: android.app.TaskInfo) {
        val baseClass = task.baseIntent?.getStringExtra(GuestSession.EXTRA_GUEST_CLASS)
        val base = baseClass
            ?: current.record.launcherActivity
            ?: current.record.activities.keys.firstOrNull()
            ?: return
        val guestPackage = current.record.sourcePackage
        task.baseActivity = ComponentName(guestPackage, base)
        task.topActivity = ComponentName(
            guestPackage,
            current.currentActivityClass ?: base
        )
        task.origActivity = null
        task.baseIntent?.apply {
            component = ComponentName(guestPackage, base)
            removeExtra(GuestSession.EXTRA_GUEST_ID)
            removeExtra(GuestSession.EXTRA_GUEST_CLASS)
        }
    }

    private fun hookRuntimePermissions() {
        val requestHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val activity = param.thisObject as? Activity ?: return
                if (activity.packageName != current.record.sourcePackage) return
                val raw = param.args.getOrNull(0) as? Array<*> ?: return
                val requestCode = param.args.getOrNull(1) as? Int ?: return
                val permissions = raw.mapNotNull { it as? String }.toTypedArray()
                if (permissions.isEmpty()) return
                // The process runs as the host UID, so host grants are the real capability set.
                // Module settings Guests additionally get the container storage grant.
                val results = IntArray(permissions.size) { index ->
                    ModuleStorageSandbox.requestResult(current, permissions[index], current.host)
                }
                val ref = java.lang.ref.WeakReference(activity)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    ref.get()?.onRequestPermissionsResult(requestCode, permissions, results)
                }
                XposedLog.log(
                    "Guest requestPermissions shimmed: ${permissions.joinToString()} " +
                        "granted=${results.count { it == PackageManager.PERMISSION_GRANTED }}"
                )
                param.setResult(null)
            }
        }
        var installed = 0
        installed += runCatching {
            XposedBridge.hookAllMethods(Activity::class.java, "requestPermissions", requestHook)
                .size
        }.getOrDefault(0)

        val rationaleHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val activity = param.thisObject as? Activity ?: return
                if (activity.packageName == current.record.sourcePackage) {
                    param.result = false
                }
            }
        }
        for (name in listOf(
            "shouldShowRequestPermissionRationale", "isPermissionRevokedByPolicy"
        )) {
            installed += runCatching {
                XposedBridge.hookAllMethods(Activity::class.java, name, rationaleHook).size
            }.getOrDefault(0)
        }
        XposedLog.log("Runtime permission shims installed=$installed")
    }

    /**
     * 模块配置页专用：虚拟授予容器 Guest 列表/外部存储权限。仅 moduleInterface
     * Guest 安装，避免普通 Guest 在 checkPermission 热路径上承担无效钩子。
     */
    private fun installModulePermissionShims(current: GuestSession) {
        val contextPermissionHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val permission = param.args.getOrNull(0) as? String ?: return
                if (permission == "com.android.permission.GET_INSTALLED_APPS") {
                    param.setResult(PackageManager.PERMISSION_GRANTED)
                    return
                }
                if (ModuleStorageSandbox.grantIfVirtual(current, permission)) {
                    param.setResult(PackageManager.PERMISSION_GRANTED)
                }
            }
        }
        val pmPermissionHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val permission = param.args.getOrNull(0) as? String ?: return
                val pkg = param.args.getOrNull(1) as? String
                if (permission == "com.android.permission.GET_INSTALLED_APPS") {
                    if (pkg == null || pkg == current.record.sourcePackage) {
                        param.setResult(PackageManager.PERMISSION_GRANTED)
                    }
                    return
                }
                if (pkg == current.record.sourcePackage &&
                    ModuleStorageSandbox.grantIfVirtual(current, permission)
                ) {
                    param.setResult(PackageManager.PERMISSION_GRANTED)
                }
            }
        }
        var installed = 0
        hostApplication?.baseContext?.javaClass?.let { contextImpl ->
            installed += runCatching {
                XposedBridge.hookAllMethods(contextImpl, "checkPermission", contextPermissionHook).size
            }.getOrDefault(0)
            installed += runCatching {
                XposedBridge.hookAllMethods(
                    contextImpl, "checkCallingOrSelfPermission", contextPermissionHook
                ).size
            }.getOrDefault(0)
        }
        runCatching { Class.forName("android.app.ApplicationPackageManager") }.getOrNull()?.let { pmClass ->
            installed += runCatching {
                XposedBridge.hookAllMethods(pmClass, "checkPermission", pmPermissionHook).size
            }.getOrDefault(0)
        }
        XposedLog.log("Module permission shims installed=$installed")
    }

    /**
     * Guest Provider 的 insert/update 内部调用 ContentResolver.notifyChange 时，
     * 系统会用 authority 去真机 PMS 找真实安装的同名 Provider；容器 Guest UID 与
     * 真机包 UID 不同，会抛 Permission Denial。Guest Provider 已在本地路由，
     * 这里吞掉对本地 authority 的跨进程通知，避免账号/推送 SDK 初始化被中断。
     */
    private fun hookGuestProviderNotifications() {
        val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val uri = param.args.getOrNull(0) as? Uri ?: return
                val authority = uri.authority ?: return
                if (!current.hasGuestProvider(authority)) return
                if (logged.size < 20 && logged.add(authority)) {
                    XposedLog.log("Guest provider notify swallowed: $authority")
                }
                param.setResult(null)
            }
        }
        runCatching { XposedBridge.hookAllMethods(ContentResolver::class.java, "notifyChange", hook) }
        XposedLog.log("Guest provider notification shims installed")
    }

    private fun hookContextIdentity() {
        val contextImpl = runCatching { hostApplication?.baseContext?.javaClass }.getOrNull()
            ?: return
        val opPackage = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val context = param.thisObject as? Context ?: return
                if (context.packageName == current.record.sourcePackage) {
                    // Must stay the guest package: ActivityThread.currentOpPackageName
                    // already reports it, and a host package name here makes the guest
                    // look up a package that is hidden from its PackageManager view.
                    param.result = current.record.sourcePackage
                }
            }
        }
        for (name in listOf("getOpPackageName", "getBasePackageName")) {
            runCatching { XposedBridge.hookAllMethods(contextImpl, name, opPackage) }
        }
        val codePath = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val context = param.thisObject as? Context ?: return
                if (context.packageName != current.record.sourcePackage) return
                // 优先真机安装路径；真机路径失效时用同形态的占位路径。
                // 不能 return 让框架回落到宿主 APK 路径——那是更明显的容器特征。
                val real = current.record.installedSourceDir?.takeIf { it.isNotBlank() }
                    ?: syntheticInstalledSourceDir(current.record.sourcePackage)
                param.result = real
            }
        }
        for (name in listOf("getPackageCodePath", "getPackageResourcePath")) {
            runCatching { XposedBridge.hookAllMethods(contextImpl, name, codePath) }
        }
        val resolverHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val context = param.thisObject as? Context ?: return
                patchGuestContext(context)
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(contextImpl, "getContentResolver", resolverHook)
        }
        val contentResolverClass = runCatching { Class.forName("android.content.ContentResolver") }
            .getOrNull()
        if (contentResolverClass != null) {
            val resolverCtor = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam<*>) {
                    val current = session ?: return
                    val context = getObjectField(param.thisObject, "mContext") as? Context ?: return
                    if (context.packageName == current.record.sourcePackage) {
                        try {
                            setObjectField(param.thisObject, "mPackageName", current.host.packageName)
                        } catch (t: Throwable) {
                            XposedLog.log("patch ContentResolver package failed: $t")
                        }
                    }
                }
            }
            runCatching { XposedBridge.hookAllConstructors(contentResolverClass, resolverCtor) }
        }
        XposedLog.log("ContextImpl identity hooks installed")
    }

    private fun hookExternalStorage() {
        val contextImpl = runCatching { hostApplication?.baseContext?.javaClass }.getOrNull()
            ?: return
        var logged = 0
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val context = param.thisObject as? Context ?: return
                if (context.packageName != current.record.sourcePackage) {
                    if (logged < 20) {
                        logged++
                        XposedLog.log(
                            "external miss: ${param.method.name} ctx=${context.packageName}"
                        )
                    }
                    return
                }
                val name = param.method.name
                // 外部存储仍使用容器目录；readlink 输出会映射为真机形态。
                val root = File(current.record.dataDir, "external")
                val one = when {
                    name == "getExternalCacheDir" -> File(root, "cache")
                    name == "getExternalFilesDir" -> {
                        val type = param.args.getOrNull(0) as? String
                        if (type.isNullOrBlank()) File(root, "files") else File(root, "files/$type")
                    }
                    // getObbDirs 之前没有对应分支，会落到 else -> return，
                    // 于是返回的是宿主真实路径，直接暴露容器结构。
                    name == "getObbDir" || name == "getObbDirs" -> File(root, "obb")
                    name == "getExternalMediaDirs" || name == "getExternalCacheDirs" ||
                        name == "getExternalFilesDirs" -> {
                        val type = param.args.getOrNull(0) as? String
                        if (name == "getExternalCacheDirs") File(root, "cache")
                        else if (type.isNullOrBlank()) File(root, "files") else File(root, "files/$type")
                    }
                    else -> return
                }
                one.mkdirs()
                if (logged < 20) {
                    logged++
                    XposedLog.log("external hit: $name ctx=${context.packageName} -> $one")
                }
                val returnType = (param.method as? java.lang.reflect.Method)?.returnType
                if (returnType != null && returnType.isArray) {
                    param.setResult(arrayOf(one))
                } else {
                    param.setResult(one)
                }
            }
        }
        for (name in listOf(
            "getExternalCacheDir", "getExternalCacheDirs",
            "getExternalFilesDir", "getExternalFilesDirs",
            "getObbDir", "getObbDirs", "getExternalMediaDirs"
        )) {
            runCatching { XposedBridge.hookAllMethods(contextImpl, name, hook) }
        }
        XposedLog.log("external storage virtualization installed")
    }

    private fun hookStorageManager() {
        val smClass = runCatching { Class.forName("android.os.storage.StorageManager") }
            .getOrNull() ?: return
        var storageLogs = 0
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                if (session == null) return
                val method = param.method as? java.lang.reflect.Method ?: return
                val hostManager = hostApplication?.getSystemService(
                    android.os.storage.StorageManager::class.java
                ) ?: return
                try {
                    Hooker.beginBypass()
                    method.isAccessible = true
                    val result = method.invoke(hostManager, *param.args)
                    if (storageLogs < 6) {
                        storageLogs++
                        XposedLog.log("StorageManager.${method.name} -> $result")
                    }
                    param.setResult(result)
                } catch (t: Throwable) {
                    XposedLog.log("StorageManager.${method.name} shim: ${t.cause ?: t}")
                    param.setResult(zeroValue(method.returnType))
                } finally {
                    Hooker.endBypass()
                }
            }
        }
        var installed = 0
        for (name in listOf(
            "getVolumeList", "getStorageVolumes", "getStorageVolume", "getPrimaryStorageVolume"
        )) {
            installed += runCatching {
                XposedBridge.hookAllMethods(smClass, name, hook).size
            }.getOrDefault(0)
        }
        XposedLog.log("StorageManager shims installed=$installed")
    }

    private fun hookEnvironmentStorage() {
        val envClass = runCatching { Class.forName("android.os.Environment") }.getOrNull()
            ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                if (session == null) return
                val method = param.method as? java.lang.reflect.Method ?: return
                val path = param.args.filterIsInstance<File>().firstOrNull()?.absolutePath
                when (method.name) {
                    "isExternalStorageEmulated" ->
                        if (path == null || path.startsWith("/storage/emulated") ||
                            path.startsWith("/storage/self")
                        ) {
                            param.setResult(true)
                        }
                    "isExternalStorageRemovable" ->
                        if (path == null || path.startsWith("/storage/emulated") ||
                            path.startsWith("/storage/self")
                        ) {
                            param.setResult(false)
                        }
                }
            }
        }
        var installed = 0
        for (name in listOf("isExternalStorageEmulated", "isExternalStorageRemovable")) {
            installed += runCatching {
                XposedBridge.hookAllMethods(envClass, name, hook).size
            }.getOrDefault(0)
        }
        XposedLog.log("Environment storage shims installed=$installed")
    }

    private fun hookFileConstructorFallback() {
        var logs = 0
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (param.args.none { it == null }) return
                val constructor = param.method as? java.lang.reflect.Constructor<*> ?: return
                val types = constructor.parameterTypes
                val fallbackRoot = File(current.record.dataDir, "files/vt_fallback")
                    .apply { mkdirs() }
                val fallback = fallbackRoot.absolutePath
                var changed = false
                for (i in param.args.indices) {
                    if (param.args[i] != null) continue
                    val type = types.getOrNull(i)
                    param.args[i] = when {
                        type == String::class.java && types.size == 1 -> fallback
                        type == String::class.java && i == 0 -> fallback
                        type == String::class.java -> "vt_fallback"
                        type == File::class.java -> fallbackRoot
                        else -> continue
                    }
                    changed = true
                }
                if (changed && logs < 8) {
                    logs++
                    XposedLog.log("File null path substituted: ${constructor.toGenericString()}")
                    XposedLog.log(Throwable("null File path"))
                }
            }
        }
        val count = runCatching {
            XposedBridge.hookAllConstructors(java.io.File::class.java, hook).size
        }.getOrDefault(0)
        XposedLog.log("File constructor fallback hooks installed=$count")
    }

    private fun hookSystemServiceShims() {
        val pmClass = runCatching { Class.forName("android.app.ApplicationPackageManager") }.getOrNull()
        if (pmClass != null) {
            val disableHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val current = session ?: return
                    val component = param.args.getOrNull(0) as? ComponentName ?: return
                    if (component.packageName == current.record.sourcePackage) {
                        param.setResult(null)
                    }
                }
            }
            for (name in listOf("setComponentEnabledSetting", "setApplicationEnabledSetting")) {
                runCatching { XposedBridge.hookAllMethods(pmClass, name, disableHook) }
            }
            val enabledHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam<*>) {
                    val current = session ?: return
                    val component = param.args.getOrNull(0) as? ComponentName ?: return
                    if (component.packageName == current.record.sourcePackage) {
                        param.result = 0 // COMPONENT_ENABLED_STATE_DEFAULT
                    } else if (param.args.getOrNull(0) is String &&
                        param.args[0] == current.record.sourcePackage) {
                        param.result = 0
                    }
                }
            }
            for (name in listOf("getComponentEnabledSetting", "getApplicationEnabledSetting")) {
                runCatching { XposedBridge.hookAllMethods(pmClass, name, enabledHook) }
            }
        }

        val schedulerClasses = LinkedHashSet<Class<*>>()
        runCatching { Class.forName("android.app.job.JobScheduler") }
            .getOrNull()?.let(schedulerClasses::add)
        hostApplication?.getSystemService(Context.JOB_SCHEDULER_SERVICE)?.javaClass
            ?.let(schedulerClasses::add)
        if (schedulerClasses.isNotEmpty()) {
            val jobHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val current = session ?: return
                    val method = param.method as? java.lang.reflect.Method ?: return
                    when (method.name) {
                        "schedule", "enqueue", "scheduleAsPackage" -> {
                            val info = param.args.getOrNull(0) as? android.app.job.JobInfo
                                ?: return
                            param.setResult(scheduleGuestJob(current, info))
                        }
                        "cancel" -> {
                            val id = param.args.getOrNull(0) as? Int ?: return
                            JobMirror.cancel(current.host, current.record.id, id)
                            param.setResult(null)
                        }
                        "cancelAll" -> {
                            JobMirror.cancelAll(current.host, current.record.id)
                            param.setResult(null)
                        }
                        "getAllPendingJobs" -> {
                            param.setResult(JobMirror.pending(current.host, current.record.id))
                        }
                        "getPendingJob" -> {
                            val id = param.args.getOrNull(0) as? Int ?: return
                            param.setResult(
                                JobMirror.pendingJob(current.host, current.record.id, id)
                            )
                        }
                        "getStartedJobs" -> param.setResult(emptyArray<android.app.job.JobInfo>())
                        "getPendingJobReasons" -> param.setResult(IntArray(0))
                        "getPendingJobReason" -> param.setResult(0)
                        "getAllJobSnapshots" -> param.setResult(emptyList<Any>())
                        else -> param.setResult(zeroValue(method.returnType))
                    }
                }
            }
            var installedJobs = 0
            for (clazz in schedulerClasses) {
                for (name in listOf(
                    "schedule", "scheduleAsPackage", "enqueue",
                    "cancel", "cancelAll", "getAllPendingJobs", "getPendingJob",
                    "getPendingJobReasons", "getPendingJobReason", "getStartedJobs",
                    "getAllJobSnapshots"
                )) {
                    installedJobs += runCatching {
                        XposedBridge.hookAllMethods(clazz, name, jobHook).size
                    }.getOrDefault(0)
                }
            }
            XposedLog.log(
                "JobScheduler mirror hooks installed=$installedJobs classes=" +
                    schedulerClasses.joinToString { it.name }
            )
        }
        XposedLog.log("system service shims installed")
    }

    private fun scheduleGuestJob(
        current: GuestSession,
        info: android.app.job.JobInfo
    ): Int {
        val serviceClass = info.service?.className ?: run {
            XposedLog.log("VTJOB schedule without service component")
            return android.app.job.JobScheduler.RESULT_FAILURE
        }
        val processName = current.jobServiceProcessName(serviceClass)
        return JobMirror.schedule(
            current.host,
            current.record.id,
            current.slotForProcess(processName),
            serviceClass,
            processName,
            info
        )
    }

    /**
     * Guest JobService 通过宿主 StubJobService 的真实 JobParameters 运行；
     * getJobId 需要还原成 Guest 的原始 id，jobFinished 由 StubJobService 代为回调，
     * 避免 Guest 实例上的框架回调字段为空。
     */
    private fun hookJobServiceBridge(current: GuestSession) {
        runCatching {
            val paramsClass = Class.forName("android.app.job.JobParameters")
            val idHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val cur = session ?: return
                    val id = cur.guestJobIdFor(param.thisObject) ?: return
                    param.setResult(id)
                }
            }
            XposedBridge.hookAllMethods(paramsClass, "getJobId", idHook)
        }.onFailure { XposedLog.log("VTJOB JobParameters hook failed: $it") }
        runCatching {
            val serviceClass = Class.forName("android.app.job.JobService")
            val finishHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam<*>) {
                    val cur = session ?: return
                    val service = param.thisObject as? android.app.job.JobService ?: return
                    val params = param.args.getOrNull(0) as? android.app.job.JobParameters
                        ?: return
                    val wants = param.args.getOrNull(1) as? Boolean ?: false
                    if (cur.onGuestJobFinished(service, params, wants)) {
                        param.setResult(null)
                    }
                }
            }
            XposedBridge.hookAllMethods(serviceClass, "jobFinished", finishHook)
        }.onFailure { XposedLog.log("VTJOB JobService hook failed: $it") }
        XposedLog.log("VTJOB bridge hooks installed")
    }

    private fun hookNotificationManager() {
        val nmClass = runCatching { Class.forName("android.app.NotificationManager") }
            .getOrNull() ?: return
        val redirect = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val manager = param.thisObject ?: return
                val context = getObjectField(manager, "mContext") as? Context ?: return
                if (context.packageName != current.record.sourcePackage) return
                val method = param.method as? java.lang.reflect.Method ?: return
                val hostManager = current.host.getSystemService(Context.NOTIFICATION_SERVICE)
                    ?: return
                for (i in param.args.indices) {
                    if (param.args[i] is String &&
                        param.args[i] == current.record.sourcePackage
                    ) {
                        param.args[i] = current.host.packageName
                    }
                }
                try {
                    Hooker.beginBypass()
                    param.setResult(method.invoke(hostManager, *param.args))
                } catch (t: Throwable) {
                    val cause = t.cause ?: t
                    XposedLog.log("NotificationManager.${method.name} shim: $cause")
                    param.setResult(zeroValue(method.returnType))
                } finally {
                    Hooker.endBypass()
                }
            }
        }
        var installed = 0
        for (method in nmClass.declaredMethods) {
            if (!java.lang.reflect.Modifier.isPublic(method.modifiers) ||
                java.lang.reflect.Modifier.isStatic(method.modifiers) ||
                method.isSynthetic || method.isBridge
            ) {
                continue
            }
            installed += runCatching {
                XposedBridge.hookMethod(method, redirect)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("NotificationManager identity shims installed=$installed")
    }

    private fun hookToast() {
        val tnClass = runCatching { Class.forName("android.widget.Toast\$TN") }.getOrNull() ?: return
        runCatching {
            XposedBridge.hookAllConstructors(
                tnClass,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val current = session ?: return
                        // Toast builds its TN with context.getPackageName(); the window
                        // session rejects that guest package because the process UID
                        // belongs to the host. ToastPresenter derives the window package
                        // from the same context, so both must use host identity.
                        for (i in param.args.indices) {
                            val arg = param.args[i]
                            if (arg is String && arg == current.record.sourcePackage) {
                                param.args[i] = current.host.packageName
                            } else if (arg is Context && arg.packageName == current.record.sourcePackage) {
                                param.args[i] = current.host
                            }
                        }
                    }
                }
            )
            XposedLog.log("Toast identity shim installed")
        }.onFailure { XposedLog.log("Toast identity shim failed: $it") }

        // Toast.show() 会把 mContext.getOpPackageName() 作为 callingPackage 直接发给
        // NotificationManagerService.enqueueToast()；Guest 的 Context 报告 Guest 包名，
        // 服务端 checkCallerIsSameApp 会抛
        //   SecurityException: Package com.x.y is not owned by uid <host>
        // 并直接杀掉 Guest 进程（实测番茄/红果播放失败提示 Toast 时崩溃）。
        // TN 构造参数改写管不到这条路径，必须在 binder proxy 上改写 callingPackage。
        val proxyClass = runCatching {
            Class.forName("android.app.INotificationManager\$Stub\$Proxy")
        }.getOrNull() ?: return
        val proxyHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val args = param.args ?: return
                var changed = false
                for (i in args.indices) {
                    if (args[i] == current.record.sourcePackage) {
                        args[i] = current.host.packageName
                        changed = true
                    }
                }
                if (changed && toastProxyLogged.add(param.method?.name.orEmpty())) {
                    XposedLog.log(
                        "Toast callingPackage rewritten: ${param.method?.name} -> " +
                            current.host.packageName
                    )
                }
            }
        }
        var proxyHooks = 0
        for (method in proxyClass.declaredMethods) {
            if (!method.name.contains("Toast")) continue
            proxyHooks += runCatching {
                XposedBridge.hookMethod(method, proxyHook)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("Toast callingPackage proxy hooks installed=$proxyHooks")
    }

    private fun hookPendingIntents() {
        val piClass = runCatching { Class.forName("android.app.PendingIntent") }
            .getOrNull()
        XposedLog.log("hookPendingIntents: class=" + (piClass?.name ?: "null"))
        if (piClass == null) return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session
                val method = param.method as? java.lang.reflect.Method ?: return
                val contextIndex = param.args.indexOfFirst { it is Context }
                val context = if (contextIndex >= 0) param.args[contextIndex] as? Context else null
                if (current == null || contextIndex < 0) return
                if (context?.packageName != current.record.sourcePackage) return
                val activityType = method.name == "getActivity" || method.name == "getActivities"
                for (i in param.args.indices) {
                    when (val value = param.args[i]) {
                        is Intent -> {
                            param.args[i] = rewritePendingIntent(current, value, activityType)
                        }
                        is Array<*> -> if (value.isNotEmpty() && value.all { it is Intent }) {
                            param.args[i] = value.map {
                                rewritePendingIntent(current, it as Intent, activityType)
                            }.toTypedArray()
                        }
                    }
                }
                param.args[contextIndex] = current.host
                for (i in param.args.indices) {
                    if (param.args[i] is String &&
                        param.args[i] == current.record.sourcePackage
                    ) {
                        param.args[i] = current.host.packageName
                    }
                }
                XposedLog.log("PendingIntent.${method.name} remapped to host identity")
            }
        }
        var installed = 0
        for (name in listOf(
            "getActivity", "getActivities", "getBroadcast", "getService", "getForegroundService"
        )) {
            installed += runCatching {
                XposedBridge.hookAllMethods(piClass, name, hook).size
            }.getOrDefault(0)
        }
        XposedLog.log(
            "PendingIntent identity hooks installed=$installed hooked=" +
                listOf("getActivity", "getActivities", "getBroadcast", "getService",
                    "getForegroundService").joinToString { name ->
                    val hooked = piClass.declaredMethods.any {
                        it.name == name && XposedBridge.isMethodHooked(it)
                    }
                    "$name=$hooked"
                }
        )
    }

    private fun hookLocaleManager() {
        val lmClass = runCatching { Class.forName("android.app.LocaleManager") }.getOrNull()
            ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val manager = param.thisObject ?: return
                val context = getObjectField(manager, "mContext") as? Context ?: return
                val method = param.method as? java.lang.reflect.Method ?: return
                if (context.packageName != current.record.sourcePackage) {
                    XposedLog.log(
                        "LocaleManager.${method.name} not guest: ctx=${context.packageName}"
                    )
                    return
                }
                // The locale service requires CHANGE_CONFIGURATION for packages the caller does
                // not own. The guest package is not installed, so per-app locale switching is
                // accepted locally and applied on the next cold start instead.
                when (method.name) {
                    "setApplicationLocales" -> {
                        XposedLog.log("LocaleManager.setApplicationLocales shimmed for guest")
                        param.setResult(null)
                    }
                    "getApplicationLocales" -> {
                        XposedLog.log("LocaleManager.getApplicationLocales shimmed for guest")
                        param.setResult(android.os.LocaleList.getEmptyLocaleList())
                    }
                }
            }
        }
        var installed = 0
        for (name in listOf(
            "setApplicationLocales", "getApplicationLocales", "setOverrideLocaleConfig"
        )) {
            installed += runCatching {
                XposedBridge.hookAllMethods(lmClass, name, hook).size
            }.getOrDefault(0)
        }
        XposedLog.log(
            "LocaleManager shims installed=$installed hooked=" +
                listOf("setApplicationLocales", "getApplicationLocales").joinToString { name ->
                    val hooked = lmClass.declaredMethods.any {
                        it.name == name && XposedBridge.isMethodHooked(it)
                    }
                    "$name=$hooked(${lmClass.declaredMethods.count { it.name == name }})"
                }
        )
    }

    private fun hookMediaSession() {
        val managerClass = runCatching {
            Class.forName("android.media.session.MediaSessionManager")
        }.getOrNull() ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val manager = param.thisObject ?: return
                val context = getObjectField(manager, "mContext") as? Context ?: return
                if (context.packageName != current.record.sourcePackage) return
                // SessionManagerService enforces that the package passed to createSession is
                // owned by the calling UID. Sessions are registered under the host identity.
                setObjectField(manager, "mContext", current.host)
                XposedLog.log("MediaSessionManager.createSession remapped to host identity")
            }
        }
        val installed = runCatching {
            XposedBridge.hookAllMethods(managerClass, "createSession", hook).size
        }.getOrDefault(0)
        XposedLog.log("MediaSessionManager hooks installed=$installed")
    }

    /**
     * 媒体键（耳机/蓝牙/系统音量键的播放暂停）走的是
     * MediaSessionManager.getOpPackageName() → ISessionManager.dispatchMediaKeyEvent()，
     * MediaServerUtils.enforcePackageName 会拿 Guest 包名核对宿主 UID，不符就抛
     * IllegalArgumentException 并杀掉 Guest 进程（实测按一次暂停键即崩）。
     * 这里同样只改写 binder 参数，不改 Context 视图。
     */
    private fun hookMediaKeyAttribution() {
        val proxyClass = runCatching {
            Class.forName("android.media.session.ISessionManager\$Stub\$Proxy")
        }.getOrNull() ?: return
        val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val args = param.args ?: return
                var changed = false
                for (i in args.indices) {
                    if (args[i] == current.record.sourcePackage) {
                        args[i] = current.host.packageName
                        changed = true
                    }
                }
                if (changed && logged.add(param.method?.name.orEmpty())) {
                    XposedLog.log(
                        "MediaSession attribution rewritten: ${param.method?.name} -> " +
                            current.host.packageName
                    )
                }
            }
        }
        var installed = 0
        for (method in proxyClass.declaredMethods) {
            if (method.parameterTypes.none { it == String::class.java }) continue
            installed += runCatching {
                XposedBridge.hookMethod(method, hook)
                1
            }.getOrDefault(0)
        }
        XposedLog.log("MediaSession attribution hooks installed=$installed")
    }

    private fun rewritePendingIntent(
        current: GuestSession,
        original: Intent,
        activityType: Boolean
    ): Intent {
        val guest = current.record.sourcePackage
        val component = original.component
        if (activityType && component != null && component.packageName == guest &&
            current.record.activities.containsKey(component.className)
        ) {
            return current.stubIntentFor(original, component.className, false)
        }
        // Non-activity targets stay inside the guest namespace. The system only validates the
        // creator identity at creation time; delivery to an uninstalled package is dropped.
        return Intent(original).apply {
            if (`package` == guest) setPackage(current.host.packageName)
        }
    }

    /**
     * 修复"系统服务按调用方包名做归属校验 → 抛 SecurityException"导致 Guest 崩溃。
     *
     * 背景（真机 Android 16 实测，抖音/番茄/红果全部复现）：
     *
     * ```
     * FATAL EXCEPTION: #TransmitThreadPoolExecutor1
     * Process: com.ss.android.ugc.aweme, PID: 8140
     * java.lang.SecurityException: Package com.ss.android.ugc.aweme does not belong to 10585
     *     at android.net.IConnectivityManager$Stub$Proxy.getNetworkCapabilities(...)
     *     at android.net.ConnectivityManager.getNetworkCapabilities(...)
     *     at com.bytedance.badger.collect.impl.utils.NetworkTypeUtils.getNetworkStatus(...)
     * ```
     *
     * 服务端（AppOpsService.verifyAndGetBypass）的判定逻辑是：
     *
     * ```
     * int callingUid = Binder.getCallingUid();
     * if (resolveNonAppUid(packageName) != UserHandle.getAppId(callingUid))
     *     throw new SecurityException("Specified package \"" + packageName +
     *         "\" under uid " + uid + " but it is not ...");
     * ```
     *
     * `resolveNonAppUid()` 查的是 **PMS 里真实的包归属**。容器 Guest 进程的内核 UID
     * 是宿主 UID（10585），而 Guest 包名在真机 PMS 里要么不存在、要么归属别的 UID，
     * 于是校验必然失败。
     *
     * 注意：这条校验发生在 **服务端**，用的是真实 PMS 数据，
     * 所以客户端侧的 PackageManager 视图修复（本轮 28 项断言）**管不到这里**。
     * 这是容器架构的固有约束，不是 PM 视图回归。
     *
     * 修法：客户端调用系统服务时，会把 `AttributionSource` 作为参数传给 binder proxy。
     * 这个 AttributionSource 里的 packageName 就是服务端校验的对象。
     * 把它换成**宿主的** AttributionSource，服务端校验就通过了：
     * 宿主 UID 确实拥有宿主包。
     *
     * 用容器已有的成熟模式（见 hookProviderIdentity 里 acquireProvider 的处理）：
     * 把"代表 Guest 身份"的参数换成"代表宿主身份"的。
     */
    private fun hookAttributionGuardedServices() {
        val current = session ?: return
        val host = hostApplication ?: return
        val guestApp = current.guestApplication ?: return
        // 每个 (服务, 方法) 只记一次日志。
        val logged = HashSet<String>()

        // 服务名 -> 需要转发的方法名。
        // 选取标准：这些方法在服务端会走 attribution/包归属校验，
        // 在容器里必然抛 SecurityException 或返回被拒的结果。
        val targets = mapOf(
            Context.CONNECTIVITY_SERVICE to listOf(
                "getNetworkCapabilities",
                "getNetworkInfo",
                "getActiveNetworkInfo",
                "getActiveNetwork",
                "getAllNetworks",
                "getNetwork",
                "getActiveNetworkInfoForType",
                "getNetworkInfoForType"
            ),
            // Cronet/TTNet 会调用 WifiManager.getDhcpInfo() 获取网络信息；
            // 该 binder 调用带 callingPackage，服务端按 UID 校验会抛
            //   SecurityException: Package <guest> does not belong to <hostUid>
            Context.WIFI_SERVICE to listOf(
                "getDhcpInfo",
                "getConnectionInfo",
                "getScanResults",
                "getConfiguredNetworks",
                "getWifiState",
                "isWifiEnabled",
                "getMacAddress",
                "getBSSID",
                "getSSID"
            ),
            Context.TELEPHONY_SERVICE to listOf(
                "getDataNetworkType",
                "getVoiceNetworkType",
                "getNetworkType",
                "getNetworkOperator",
                "getNetworkOperatorName",
                "getSimOperator",
                "getSimOperatorName",
                "getSimCountryIso",
                "getNetworkCountryIso",
                "getPhoneType",
                "isNetworkRoaming",
                "getDataState",
                "getDataActivity",
                "getAllCellInfo",
                "getCellLocation",
                "getNeighboringCellInfo"
            ),
            // AlarmManager.set 的第一个 AIDL 参数就是 callingPackage，
            // 服务端 AlarmManagerService.setImpl 会拿它查 PMS 归属，
            // 与 callingUid（宿主 UID）不符就抛
            //   SecurityException: Package xxx does not belong to the calling uid 10585
            // 小米推送（com.xiaomi.push.service.XMPushService）用 AlarmManager 定时唤醒，
            // 在容器里这个异常会直接杀掉 :push 进程。
            Context.ALARM_SERVICE to listOf(
                "set", "setExact", "setRepeating", "setInexactRepeating",
                "setExactAndAllowWhileIdle", "setAndAllowWhileIdle",
                "setWindow", "setAlarmClock", "cancel", "canScheduleExactAlarms"
            )
        )

        var installed = 0
        for ((serviceName, methods) in targets) {
            val guestService = runCatching { guestApp.getSystemService(serviceName) }
                .getOrNull() ?: continue
            val hostService = runCatching { host.getSystemService(serviceName) }
                .getOrNull() ?: continue

            // ── 主修法：hook binder proxy，把 callingPackage 换成宿主包名 ──
            //
            // ConnectivityManager.getNetworkCapabilities 的实现是：
            //
            //   mService.getNetworkCapabilities(network,
            //       mContext.getOpPackageName(),   ← 服务端拿它做归属校验
            //       mContext.getAttributionTag())
            //
            // 服务端 AppOpsService.verifyAndGetBypass 用这个包名查 PMS 真实归属，
            // 与 callingUid（宿主 UID）不符就抛 SecurityException。
            //
            // 容器把 Context.getOpPackageName() 改成了 Guest 包名（PM 视图自洽需要），
            // 于是这里必然被拒。修法是在 proxy 层把包名换回宿主的 ——
            // 宿主 UID 确实拥有宿主包，服务端校验通过。
            //
            // 这里换的是**参数**，不改 Context 本身，
            // 所以 Guest 自己的 PM 视图不受影响。
            val proxy = extractBinderProxy(guestService)
            if (proxy != null) {
                val proxyHook = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam<*>) {
                        val cur = session ?: return
                        val args = param.args ?: return
                        var changed = false
                        for (i in args.indices) {
                            val value = args[i] ?: continue
                            val rewritten = rewriteGuestArgument(value, cur)
                            if (rewritten !== value) {
                                args[i] = rewritten
                                changed = true
                            }
                        }
                        if (changed && logged.add("proxy#${param.method?.name}")) {
                            XposedLog.log(
                                "attribution proxy rewritten: ${proxy.javaClass.name}" +
                                    ".${param.method?.name} -> ${cur.host.packageName}"
                            )
                        }
                    }
                }
                for (method in proxy.javaClass.methods) {
                    // 处理 String 或 AttributionSource 形式的 callingPackage
                    if (method.parameterTypes.none { it == String::class.java } &&
                        method.parameterTypes.none { it.name == "android.content.AttributionSource" }
                    ) continue
                    if (method.name.startsWith("equals") || method.name.startsWith("hashCode")) continue
                    installed += runCatching {
                        XposedBridge.hookMethod(method, proxyHook)
                        1
                    }.getOrDefault(0)
                }
            }

            // ── 兜底：万一还有别的路径触发 attribution 校验，捕获异常降级 ──
            val guard = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam<*>) {
                    val t = param.throwable ?: return
                    if (!isAttributionDenial(t)) return
                    val method = param.method as? java.lang.reflect.Method ?: return
                    val fallback = hostFallback(method, hostService, current)
                    // 同一个方法可能每秒被调几十次，只在首次记录，
                    // 否则容器日志会被刷爆（实测 6000+ 行）。
                    if (logged.add("$serviceName#${method.name}")) {
                        XposedLog.log(
                            "attribution denial on ${serviceName}.${method.name}: " +
                                "${t.javaClass.simpleName} -> ${fallback?.javaClass?.simpleName ?: "null"}"
                        )
                    }
                    param.setResult(fallback)
                }
            }
            for (name in methods) {
                installed += runCatching {
                    XposedBridge.hookAllMethods(guestService.javaClass, name, guard)
                    1
                }.getOrDefault(0)
            }
        }
        XposedLog.log("attribution-guarded service guards installed=$installed")
    }

    /**
     * 判断异常是否是"包名不属于调用方 UID"这类 attribution 校验拒绝。
     * 这类异常的 message 形如：
     *   "Specified package \"com.x.y\" under uid 10585 but it is not ..."
     *   "Package com.x.y does not belong to 10585"
     */
    private fun isAttributionDenial(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is SecurityException) {
                val msg = cur.message.orEmpty()
                if (msg.contains("does not belong to") ||
                    msg.contains("under uid") ||
                    msg.contains("but it is not")
                ) {
                    return true
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * 计算降级结果。
     *
     * 主修法（proxy 层替换 callingPackage）生效时不会走到这里。
     * 这里只作为最后兜底：返回类型匹配的零值，
     * 保证 Guest 不因系统服务权限而崩溃。
     */
    private fun hostFallback(
        method: java.lang.reflect.Method,
        hostService: Any,
        current: GuestSession
    ): Any? = zeroValue(method.returnType)

    /**
     * 从系统服务实例里取出 binder proxy（AIDL 的 $Stub$Proxy）。
     *
     * 系统服务实例通常持有一个类型为 `IXxx` 的字段，运行时实际是
     * `android.net.IConnectivityManager$Stub$Proxy` 这类代理对象，
     * proxy 的方法参数里带着 callingPackage / attributionTag。
     */
    private fun extractBinderProxy(service: Any): Any? {
        var clazz: Class<*>? = service.javaClass
        var depth = 0
        while (clazz != null && depth < 4) {
            for (f in clazz.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(service)
                }.getOrNull() ?: continue
                val name = v.javaClass.name
                if (name.contains("\$Stub\$Proxy") || name.contains("\$Proxy")) {
                    return v
                }
            }
            clazz = clazz.superclass
            depth++
        }
        return null
    }



    private fun zeroValue(type: Class<*>, intSuccess: Boolean = false): Any? = when {
        type == Void.TYPE -> null
        type == Boolean::class.javaPrimitiveType -> false
        type == Int::class.javaPrimitiveType -> if (intSuccess) 1 else 0
        type == Long::class.javaPrimitiveType -> 0L
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        type == Short::class.javaPrimitiveType -> 0.toShort()
        type == Byte::class.javaPrimitiveType -> 0.toByte()
        type == Char::class.javaPrimitiveType -> '\u0000'
        type == IntArray::class.java -> IntArray(0)
        type == LongArray::class.java -> LongArray(0)
        type.isArray -> type.componentType?.let { java.lang.reflect.Array.newInstance(it, 0) }
        java.util.List::class.java.isAssignableFrom(type) -> emptyList<Any>()
        java.util.Set::class.java.isAssignableFrom(type) -> emptySet<Any>()
        else -> null
    }

    private val broadcastRelayTimes =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 未运行的子进程无法收到静态 Receiver 广播；主 Guest 发送广播时若命中
     * 子进程声明的 action，就启动该槽位的 RelayService，注册 Receiver 后重发。
     */
    /**
     * 未运行的子进程无法收到静态 Receiver 广播；命中子进程声明的 action 时，
     * 启动对应槽位的 RelayService，注册 Receiver 后重发。由既有 Guest
     * sendBroadcast 钩子调用，避免后装钩子被 before 短路。
     */
    private fun maybeRelayBroadcast(current: GuestSession, intent: Intent) {
        if (intent.component != null) return
        val action = intent.action ?: return
        val target = receiverProcessForAction(current, action) ?: return
        if (target == current.guestProcessName) return
        val otherSlot = current.slotForProcess(target) ?: return
        if (otherSlot == current.slot) return
        if (SlotRegistry.isRunning(current.host, otherSlot, current.record.id, target)) return
        val key = "$action@$target"
        val now = System.currentTimeMillis()
        val prev = broadcastRelayTimes[key]
        if (prev != null && now - prev < 3000) return
        broadcastRelayTimes[key] = now
        val relay = Intent()
            .setClassName(
                current.host.packageName,
                "io.vt.container.stub.BroadcastRelayService$otherSlot"
            )
            .putExtra(GuestSession.EXTRA_GUEST_ID, current.record.id)
            .putExtra(GuestSession.EXTRA_GUEST_PROCESS, target)
            .putExtra(GuestSession.EXTRA_GUEST_INTENT, intent)
        runCatching { current.host.startService(relay) }
            .onFailure {
                SlotRegistry.release(current.host, otherSlot)
                XposedLog.log("Broadcast relay start failed: $it")
            }
        XposedLog.log("Broadcast relay: $action -> $target slot=$otherSlot")
    }

    private fun receiverProcessForAction(current: GuestSession, action: String): String? {
        for (receiver in current.record.receivers) {
            if (action !in receiver.actions) continue
            val declared = receiver.processName
            val process = when {
                declared.isNullOrBlank() -> current.record.sourcePackage
                declared.startsWith(":") -> current.record.sourcePackage + declared
                else -> declared
            }
            if (process == current.guestProcessName) continue
            return process
        }
        return null
    }

    private fun slotRunning(slot: Int): Boolean {
        val host = hostApplication ?: return false
        val prefs = host.getSharedPreferences("vt_slots", Context.MODE_PRIVATE)
        val pid = prefs.getInt("slot_${slot}_pid", 0)
        if (pid > 0) {
            val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull()
            val uid = status?.lineSequence()?.firstOrNull { it.startsWith("Uid:") }
                ?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
            if (uid == Process.myUid()) return true
        }
        val manager = host.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        return manager.getRunningAppProcesses()?.any {
            it.processName == "${host.packageName}:g$slot"
        } == true
    }

    private fun hookProviderIdentity() {
        val activityThread = runCatching { Class.forName("android.app.ActivityThread") }.getOrNull()
            ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val authority = param.args.getOrNull(1) as? String
                val transport = current.transportForAuthority(authority)
                if (transport != null) {
                    param.setResult(transport)
                    XposedLog.log("Guest provider routed locally: $authority")
                    return
                }
                val contextIndex = param.args.indexOfFirst { it is Context }
                if (contextIndex < 0) return
                // AMS verifies that the calling package belongs to the calling UID. The guest
                // package is not installed, so system providers must be requested as the host.
                param.args[contextIndex] = current.host
            }
        }
        runCatching { XposedBridge.hookAllMethods(activityThread, "acquireProvider", hook) }
            .onFailure { XposedLog.log("hook acquireProvider failed: $it") }
        XposedLog.log("provider identity hook installed")
    }

    private fun hookIdentity() {
        val activityThread = runCatching { Class.forName("android.app.ActivityThread") }.getOrNull()
            ?: return
        val packageName = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                session?.let { param.result = it.record.sourcePackage }
            }
        }
        val processName = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                session?.let { param.result = it.guestProcessName }
            }
        }
        val application = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                session?.guestApplication?.let { param.result = it }
            }
        }
        for (name in listOf("currentPackageName", "currentOpPackageName")) {
            runCatching { XposedBridge.hookAllMethods(activityThread, name, packageName) }
        }
        runCatching { XposedBridge.hookAllMethods(activityThread, "currentProcessName", processName) }
        runCatching { XposedBridge.hookAllMethods(activityThread, "currentApplication", application) }
        runCatching {
            XposedBridge.hookAllMethods(Application::class.java, "getProcessName", processName)
        }
        runCatching {
            XposedBridge.hookAllMethods(Process::class.java, "myProcessName", processName)
        }
    }

    internal fun getObjectField(target: Any, name: String): Any? {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            try {
                val field: Field = clazz.getDeclaredField(name)
                field.isAccessible = true
                return field.get(target)
            } catch (_: NoSuchFieldException) {
                clazz = clazz.superclass
            }
        }
        return null
    }

    private fun setObjectField(target: Any, name: String, value: Any?) {
        var clazz: Class<*>? = target.javaClass
        while (clazz != null) {
            try {
                val field: Field = clazz.getDeclaredField(name)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                clazz = clazz.superclass
            }
        }
        XposedLog.log("Field not found: $name on ${target.javaClass.name}")
    }

}
