package io.vt.container.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageItemInfo
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.vt.xposed.XposedLog
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PackageManager 视图虚拟化：把真机 PMS 的数据投影成"Guest 在真机上运行"的样子。
 *
 * 单独成文件是因为这里的约束最多、最容易回归：flags 语义、组件级查询、签名自洽、
 * UID 反查、宿主包隐藏，以及绕过 ApplicationPackageManager 的静态查询路径。
 */
internal object PackageManagerHooks {
    private val session: GuestSession?
        get() = GuestRuntime.session

    private val moduleQueryLogged = ConcurrentHashMap.newKeySet<String>()
    private val moduleListLogged = AtomicBoolean(false)
    private val modulePackagesLogged = AtomicBoolean(false)

    @Volatile
    private var hostQueryLogged = 0

    /**
     * 模块配置界面只能看到容器内已导入的 Guest；返回 null 表示不是模块界面
     * 或目标不在容器内，交回原有的真机/宿主逻辑。
     */
    private fun moduleGuestPackageInfo(
        param: XC_MethodHook.MethodHookParam<*>,
        pkg: String,
        logKey: String? = null
    ): PackageInfo? {
        val current = session ?: return null
        if (!current.moduleInterface) return null
        val flags = resolveFlags(param.args.getOrNull(1))
        val info = current.containerGuestPackageInfo(pkg, flags) ?: return null
        if (logKey != null && moduleQueryLogged.add(logKey)) {
            XposedLog.log(
                "模块界面查询包信息: $pkg flags=$flags versionCode=${info.versionCode} " +
                    "update=${info.applicationInfo?.metaData?.getInt("UPDATE_VERSION_CODE")}"
            )
        }
        return info
    }

    private fun moduleGuestAppInfo(
        param: XC_MethodHook.MethodHookParam<*>,
        pkg: String,
        logKey: String? = null
    ): ApplicationInfo? {
        val current = session ?: return null
        if (!current.moduleInterface) return null
        val flags = resolveFlags(param.args.getOrNull(1))
        val info = current.containerGuestAppInfo(pkg, flags) ?: return null
        if (logKey != null && moduleQueryLogged.add(logKey)) {
            XposedLog.log(
                "模块界面查询应用信息: $pkg flags=$flags " +
                    "update=${info.metaData?.getInt("UPDATE_VERSION_CODE")}"
            )
        }
        return info
    }

    /**
     * Guest 不应看到宿主包：真机上容器包本来就不在它的可见范围。
     *
     * 必须用 setThrowable 而不是在 after 回调里抛出：after 的异常会被 Hooker
     * 捕获并回滚 result/throwable，导致"隐藏宿主包"完全失效；setThrowable 会
     * 置 returnEarly=true，在原方法执行前短路。
     */
    private fun hideHostPackage(
        current: GuestSession,
        param: XC_MethodHook.MethodHookParam<*>,
        pkg: String
    ): Boolean {
        if (pkg != current.host.packageName) return false
        if (isGuestCaller(current, param)) {
            logHiddenHostQuery(current, pkg)
            param.setThrowable(PackageManager.NameNotFoundException(pkg))
        }
        return true
    }

    /**
     * 接管 PackageManager 上的**静态**查询方法。
     *
     * 这条路径此前完全绕过容器，是两个问题的共同根因：
     *
     * 1. 崩溃：LoadedApk.initializeJavaContextClassLoader() 通过
     *    PackageManager.getPackageInfoAsUserCached(mPackageName, MATCH_DEBUG_TRIAGED_MISSING, userId)
     *    确认包是否存在。这是 android.content.pm.PackageManager 上的静态方法，
     *    内部经 PropertyInvalidatedCache 直接走 IPackageManager binder，
     *    **不经过 ApplicationPackageManager**，所以上面所有实例方法 hook 都拦不住它。
     *    目标应用在真机上被卸载后 PMS 返回 null，框架直接抛
     *    "Unable to get package info for X; is package not installed?"，Guest 起不来。
     *
     * 2. 视图泄漏：该路径返回的是 PMS 的真实结果（真实安装态、真实 UID、真实 dataDir），
     *    与 ApplicationPackageManager 路径返回的容器视图互相矛盾。
     *    应用只要调一次静态方法就能拿到两套不一致的数据。
     */
    private fun hookPackageManagerStaticQueries() {
        val basePmClass = runCatching { Class.forName("android.content.pm.PackageManager") }
            .getOrNull() ?: return

        val cachedInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val pkg = param.args.getOrNull(0) as? String ?: return
                if (hideHostPackage(current, param, pkg)) return
                moduleGuestPackageInfo(param, pkg)?.let {
                    param.setResult(it)
                    return
                }
                if (pkg != current.record.sourcePackage) return
                // 静态方法签名：(String, long flags, int userId)
                val flags = resolveFlags(param.args.getOrNull(1))
                param.setResult(current.packageInfoFor(flags))
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(basePmClass, "getPackageInfoAsUserCached", cachedInfoHook)
        }.onFailure { XposedLog.log("hook getPackageInfoAsUserCached failed: $it") }
    }

    fun install() {
        val pmClass = runCatching { Class.forName("android.app.ApplicationPackageManager") }
            .getOrNull() ?: return

        hookPackageManagerStaticQueries()

        val packageInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val pkg = param.args.getOrNull(0) as? String ?: return
                if (hideHostPackage(current, param, pkg)) return
                moduleGuestPackageInfo(param, pkg, "pkg:$pkg")?.let {
                    param.setResult(it)
                    return
                }
                if (pkg != current.record.sourcePackage) return
                val flags = resolveFlags(param.args.getOrNull(1))
                param.setResult(current.packageInfoFor(flags))
            }
        }
        for (name in listOf("getPackageInfo", "getPackageInfoAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, packageInfoHook) }
        }

        val applicationInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val pkg = param.args.getOrNull(0) as? String ?: return
                if (hideHostPackage(current, param, pkg)) return
                moduleGuestAppInfo(param, pkg, "app:$pkg")?.let {
                    param.setResult(it)
                    return
                }
                if (pkg == current.record.sourcePackage) {
                    // 对 Guest 暴露"真机视图"：安装路径指向真机安装位置。
                    // metaData 按 flags 决定是否携带（真机 PMS 语义）。
                    val flags = resolveFlags(param.args.getOrNull(1))
                    param.setResult(current.publicAppInfoFor(flags))
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getApplicationInfo", applicationInfoHook) }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getApplicationInfoAsUser", applicationInfoHook) }

        // 组件级查询（Activity / Service / Receiver / Provider）。
        //
        // 这四个方法在真机上有一个共同点：目标应用真机上被卸载后，原方法抛
        // NameNotFoundException。如果在 after 阶段改写 param.result，
        // Hooker.invoke() 仍会因为 param.throwable != null 而重新抛出异常
        // （见 Hooker.java:172-174），改写结果被丢弃 —— 等于没改。
        // 因此这里一律用 before + setResult 短路。
        val activityInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val component = param.args.getOrNull(0) as? ComponentName ?: return
                if (hideHostPackage(current, param, component.packageName)) return
                if (component.packageName != current.record.sourcePackage) return
                // 严格查询：查不到必须抛 NameNotFoundException，与真机一致。
                // 必须用 setThrowable 而不是 throw：before 回调抛出的异常同样会被
                // Hooker.invoke() 捕获并回滚 result/throwable、取消短路
                // （见 Hooker.java:127-133），于是原方法照常执行 ——
                // 真机上应用已安装时会返回真实 ActivityInfo，严格语义直接失效。
                val info = current.queryActivityInfo(component.className)
                if (info == null) {
                    param.setThrowable(
                        PackageManager.NameNotFoundException(component.flattenToString())
                    )
                    return
                }
                param.setResult(info)
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getActivityInfo", activityInfoHook) }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getActivityInfoAsUser", activityInfoHook) }

        val serviceInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val component = param.args.getOrNull(0) as? ComponentName ?: return
                if (hideHostPackage(current, param, component.packageName)) return
                if (component.packageName != current.record.sourcePackage) return
                val info = current.serviceInfoFor(component.className)
                if (info == null) {
                    param.setThrowable(
                        PackageManager.NameNotFoundException(component.flattenToString())
                    )
                    return
                }
                param.setResult(info)
            }
        }
        for (name in listOf("getServiceInfo", "getServiceInfoAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, serviceInfoHook) }
        }

        val receiverInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val component = param.args.getOrNull(0) as? ComponentName ?: return
                if (hideHostPackage(current, param, component.packageName)) return
                if (component.packageName != current.record.sourcePackage) return
                val info = current.receiverInfoFor(component.className)
                if (info == null) {
                    param.setThrowable(
                        PackageManager.NameNotFoundException(component.flattenToString())
                    )
                    return
                }
                param.setResult(info)
            }
        }
        for (name in listOf("getReceiverInfo", "getReceiverInfoAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, receiverInfoHook) }
        }

        // getProviderInfo 的参数是 ComponentName（authority 由 ProviderInfo 暴露）。
        val providerInfoHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val component = param.args.getOrNull(0) as? ComponentName ?: return
                if (hideHostPackage(current, param, component.packageName)) return
                if (component.packageName != current.record.sourcePackage) return
                val info = current.providerInfoFor(component.className)
                if (info == null) {
                    param.setThrowable(
                        PackageManager.NameNotFoundException(component.flattenToString())
                    )
                    return
                }
                param.setResult(info)
            }
        }
        for (name in listOf("getProviderInfo", "getProviderInfoAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, providerInfoHook) }
        }

        // checkSignatures 有 (String,String) 与 (int,int) 两个重载。
        // 只处理前者的话，int 版本会走系统实现，按宿主真实证书比较，
        // 结果与 String 版本矛盾。
        val signaturesHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val guest = current.record.sourcePackage
                val first = param.args.getOrNull(0)
                val second = param.args.getOrNull(1)
                if (first is Int && second is Int) {
                    // UID 形式：Guest 与自己比较必然匹配；与宿主 UID 比较必然不匹配。
                    // 用 before 短路：原方法在目标应用已卸载时会抛异常。
                    val myUid = Process.myUid()
                    param.setResult(
                        when {
                            first == myUid && second == myUid -> PackageManager.SIGNATURE_MATCH
                            first == myUid || second == myUid -> PackageManager.SIGNATURE_NO_MATCH
                            else -> return
                        }
                    )
                    return
                }
                if (first !is String || second !is String) return
                if (first == guest && second == guest) {
                    param.setResult(PackageManager.SIGNATURE_MATCH)
                    return
                }
                if (first != guest && second != guest) return
                val other = if (first == guest) second else first
                param.setResult(
                    when {
                        other == current.host.packageName -> PackageManager.SIGNATURE_NO_MATCH
                        else -> compareWithInstalled(current, other)
                    }
                )
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "checkSignatures", signaturesHook) }

        // hasSigningCertificate(String, byte[], int) 与 (int, byte[], int)
        // 用于校验"某包是否由指定证书签名"，同样要按 Guest 视角回答。
        val hasCertHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val guest = current.record.sourcePackage
                val target = param.args.getOrNull(0)
                val cert = param.args.getOrNull(1) as? ByteArray ?: return
                val guestCerts = current.signatures().map { it.toByteArray() }
                val matches = guestCerts.any { it.contentEquals(cert) }
                when (target) {
                    is String -> {
                        if (target != guest) return
                        param.setResult(matches)
                    }
                    is Int -> {
                        if (target != Process.myUid()) return
                        param.setResult(matches)
                    }
                    else -> return
                }
            }
        }
        for (name in listOf("hasSigningCertificate", "hasSigningCertificateAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, hasCertHook) }
        }

        val uidHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val pkg = param.args.getOrNull(0) as? String ?: return
                // 宿主包在 Guest 视角里必须完全不存在：查不到包名，也就无从查 UID。
                if (hideHostPackage(current, param, pkg)) return
                if (pkg != current.record.sourcePackage) return
                // 必须在 before 阶段短路：目标应用在真机上被卸载时，
                // 原方法会先抛 NameNotFoundException，after 阶段再改结果已经来不及。
                // Guest 自己正在运行，getPackageUid 应当像真机一样返回自己的 uid。
                param.setResult(Process.myUid())
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getPackageUid", uidHook) }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getPackageUidAsUser", uidHook) }

        val installedPackagesHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (!current.moduleInterface) return
                // 模块配置页只应看到容器内导入的 Guest；直接短路原方法，
                // 避免真机安装列表（以及系统对调用者的可见性限制）混入。
                val flags = resolveFlags(param.args.getOrNull(0))
                val packages = current.containerGuestPackages(flags)
                if (modulePackagesLogged.compareAndSet(false, true)) {
                    XposedLog.log(
                        "模块界面包列表: ${packages.size} 个, flags=$flags, " +
                            "awemeUpdate=" + packages.firstOrNull {
                                it.packageName == "com.ss.android.ugc.aweme"
                            }?.applicationInfo?.metaData?.getInt("UPDATE_VERSION_CODE")
                    )
                }
                param.setResult(packages)
            }

            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (current.moduleInterface) return
                @Suppress("UNCHECKED_CAST")
                val original = param.result as? List<PackageInfo> ?: return
                val flags = resolveFlags(param.args.getOrNull(0))
                val filtered = original.filter { it.packageName != current.host.packageName }
                // 必须用容器自己构造的 Guest 条目替换系统原始条目。
                // 保留系统条目会暴露真实 UID 与真实 dataDir，
                // 与 getApplicationInfo 返回的宿主 UID/容器 dataDir 直接矛盾。
                val result = ArrayList<PackageInfo>(filtered.size + 1)
                var replaced = false
                for (item in filtered) {
                    if (item.packageName == current.record.sourcePackage) {
                        result.add(current.packageInfoFor(flags))
                        replaced = true
                    } else {
                        result.add(item)
                    }
                }
                if (!replaced) {
                    result.add(current.packageInfoFor(flags))
                }
                // 必须用 setResult 而不是直接赋值 param.result：
                // setResult 会把 throwable 一起清掉，而直接赋值不会。
                // 宿主查询时原方法可能因权限抛异常，此时直接赋值的结果会被
                // Hooker.invoke() 重新抛出原异常丢弃（见 Hooker.java:172-174）。
                param.setResult(result)
            }
        }
        for (name in listOf("getInstalledPackages", "getInstalledPackagesAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, installedPackagesHook) }
        }

        val installedAppsHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (!current.moduleInterface) return
                val apps = current.containerGuestApps(resolveFlags(param.args.getOrNull(0)))
                if (moduleListLogged.compareAndSet(false, true)) {
                    XposedLog.log(
                        "模块界面应用列表: ${apps.size} 个容器 Guest -> " +
                            apps.joinToString {
                                "${it.packageName}=${it.metaData?.getInt("UPDATE_VERSION_CODE")}"
                            }
                    )
                }
                param.setResult(apps)
            }

            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (current.moduleInterface) return
                @Suppress("UNCHECKED_CAST")
                val original = param.result as? List<ApplicationInfo> ?: return
                // 列表条目也要按真机 flags 语义返回：模块在目标进程内用户列表
                // 读取自己的 metaData（如抖音的 UPDATE_VERSION_CODE）做版本校验，
                // 丢掉 GET_META_DATA 会让模块判"验证失败"并中止初始化。
                val flags = resolveFlags(param.args.getOrNull(0))
                val filtered = original.filter { it.packageName != current.host.packageName }
                val result = ArrayList<ApplicationInfo>(filtered.size + 1)
                var replaced = false
                for (item in filtered) {
                    if (item.packageName == current.record.sourcePackage) {
                        result.add(current.publicAppInfoFor(flags))
                        replaced = true
                    } else {
                        result.add(item)
                    }
                }
                if (!replaced) {
                    result.add(current.publicAppInfoFor(flags))
                }
                param.setResult(result)
            }
        }
        for (name in listOf("getInstalledApplications", "getInstalledApplicationsAsUser")) {
            runCatching { XposedBridge.hookAllMethods(pmClass, name, installedAppsHook) }
        }

        // loadIcon 走 PackageManager 时，容器 Guest 的图标来自导入时保存的 icon.png。
        val loadIconHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (!current.moduleInterface) return
                val info = param.thisObject as? ApplicationInfo ?: return
                val icon = current.containerGuestIcon(info.packageName) ?: return
                param.result = icon
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(
                PackageItemInfo::class.java, "loadIcon", loadIconHook
            )
        }

        val launchIntentHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val pkg = param.args.getOrNull(0) as? String ?: return
                if (pkg != current.record.sourcePackage) return
                val launcher = current.record.launcherActivity ?: return
                param.setResult(
                    Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        component = ComponentName(current.record.sourcePackage, launcher)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(pmClass, "getLaunchIntentForPackage", launchIntentHook)
        }

        val labelHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val info = param.args.getOrNull(0) as? ApplicationInfo ?: return
                if (info.packageName == current.record.sourcePackage) {
                    param.setResult(current.record.label)
                    return
                }
                if (current.moduleInterface) {
                    current.containerGuestLabel(info.packageName)?.let { param.setResult(it) }
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getApplicationLabel", labelHook) }

        val appIconHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                if (!current.moduleInterface) return
                val pkg = when (val target = param.args.getOrNull(0)) {
                    is String -> target
                    is ApplicationInfo -> target.packageName
                    else -> return
                }
                current.containerGuestIcon(pkg)?.let { param.result = it }
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getApplicationIcon", appIconHook) }

        val resourcesHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val target = param.args.getOrNull(0)
                val pkg = when (target) {
                    is String -> target
                    is ApplicationInfo -> target.packageName
                    else -> null
                }
                if (pkg == current.record.sourcePackage) {
                    // 必须用 before 短路：真机上目标应用被卸载时原方法抛
                    // NameNotFoundException，after 阶段改写的结果会被丢弃。
                    param.setResult(current.resources)
                }
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(pmClass, "getResourcesForApplication", resourcesHook)
        }

        val gidsHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val uid = param.args.getOrNull(0) as? Int ?: return
                if (uid != Process.myUid()) return
                // The real app has its own UID; the kernel sees the host UID.
                // Expose only the Guest package for this UID so the app does
                // not discover the container package through its own UID.
                //
                // 用 before 短路：目标应用在真机上被卸载时原方法会抛
                // NameNotFoundException，after 阶段已无法补救。
                param.setResult(arrayOf(current.record.sourcePackage))
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getPackagesForUid", gidsHook) }

        val namesHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val uid = param.args.getOrNull(0) as? Int ?: return
                if (uid == Process.myUid()) {
                    param.setResult(arrayOf(current.record.sourcePackage))
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getNamesForUid", namesHook) }

        // getNameForUid 之前完全没被接管，返回的是宿主包名。
        // 应用只要做一次 uid -> 包名反查，就能确认自己跑在容器里。
        val nameForUidHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val uid = param.args.getOrNull(0) as? Int ?: return
                if (uid == Process.myUid()) {
                    param.setResult(current.record.sourcePackage)
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getNameForUid", nameForUidHook) }

        // 安装来源：导入时已记录真机的 installerPackage，
        // 若不接管 getInstallerForUid/getInstallerPackageName，
        // Guest 会读到宿主的安装来源（例如应用商店），与真机不符。
        val installerUidHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val uid = param.args.getOrNull(0) as? Int ?: return
                if (uid != Process.myUid()) return
                val installer = current.record.installerPackage ?: return
                param.setResult(installer)
            }
        }
        runCatching { XposedBridge.hookAllMethods(pmClass, "getInstallerForUid", installerUidHook) }

        val installerPkgHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = session ?: return
                val pkg = param.args.getOrNull(0) as? String ?: return
                if (pkg != current.record.sourcePackage) return
                val installer = current.record.installerPackage ?: return
                param.setResult(installer)
            }
        }
        runCatching {
            XposedBridge.hookAllMethods(pmClass, "getInstallerPackageName", installerPkgHook)
        }
    }

    /**
     * 解析 PackageManager 的 flags 参数。
     *
     * API 33+ 新增了 PackageInfoFlags / ApplicationInfoFlags 重载，
     * 其值通过 getValue(): long 暴露。之前只按 Int 解析，
     * 导致新版重载恒为 0，进而丢失 GET_ACTIVITIES / GET_SIGNING_CERTIFICATES 等语义。
     */
    private fun resolveFlags(raw: Any?): Int {
        return when (raw) {
            is Int -> raw
            is Long -> raw.toInt()
            null -> 0
            else -> {
                val value = runCatching {
                    raw.javaClass.getMethod("getValue").invoke(raw) as? Long
                }.getOrNull()
                value?.toInt() ?: 0
            }
        }
    }

    /**
     * 判断当前 PackageManager 调用是否来自 Guest 代码。
     *
     * 宿主框架自身（ActivityThread、ResourcesManager 等）也会查询宿主包，
     * 如果一律抛 NameNotFoundException 会把宿主自己打死。
     * 这里通过调用栈里是否出现 Guest 自己的类（由 Guest ClassLoader 加载）来区分。
     */
    private fun isGuestCaller(current: GuestSession, param: XC_MethodHook.MethodHookParam<*>): Boolean {
        // 优先用 thisObject 上的 Context 判断：ApplicationPackageManager 持有的
        // mContext 就是发起查询的 Context，Guest 侧查询时它的 packageName 是 Guest 包名。
        // 静态方法（thisObject == null）没有 mContext，直接走调用栈判断。
        val context = param.thisObject
            ?.let { GuestRuntime.getObjectField(it, "mContext") } as? Context
        if (context != null) {
            val pkg = runCatching { context.packageName }.getOrNull()
            if (pkg == current.record.sourcePackage) return true
            if (pkg == current.host.packageName) return false
        }
        // 退回到调用栈判断：Guest 的类由 Guest ClassLoader 加载，
        // 框架类的 classLoader 则是 boot/parent，两者可区分。
        // 注意 Guest 内部第三方 SDK 的包名未必以 Guest 包名开头，
        // 所以不能只按包名前缀过滤，要逐帧用 Guest ClassLoader 试加载。
        val loader = current.classLoader
        val frames = Thread.currentThread().stackTrace
        var checked = 0
        for (frame in frames) {
            if (checked++ > 24) break
            val name = frame.className
            if (name.startsWith("android.") || name.startsWith("java.")) continue
            val clazz = runCatching {
                Class.forName(name, false, loader)
            }.getOrNull() ?: continue
            if (clazz.classLoader === loader) return true
        }
        return false
    }

    private fun logHiddenHostQuery(current: GuestSession, pkg: String) {
        if (hostQueryLogged >= 8) return
        if (!File(current.host.filesDir, "vt_net_trace").isFile) return
        hostQueryLogged++
        XposedLog.log(
            "hidden host package query #$hostQueryLogged ($pkg):\n" +
                Log.getStackTraceString(Throwable())
        )
    }

    private fun compareWithInstalled(current: GuestSession, otherPackage: String): Int {
        val pm = current.host.packageManager
        @Suppress("DEPRECATION")
        val other = runCatching {
            pm.getPackageInfo(otherPackage, PackageManager.GET_SIGNATURES)
        }.getOrNull() ?: return PackageManager.SIGNATURE_UNKNOWN_PACKAGE
        @Suppress("DEPRECATION")
        val otherSignatures = other.signatures ?: return PackageManager.SIGNATURE_UNKNOWN_PACKAGE
        val mine = current.signatures()
        for (signature in otherSignatures) {
            if (mine.any { it.toCharsString() == signature.toCharsString() }) {
                return PackageManager.SIGNATURE_MATCH
            }
        }
        return PackageManager.SIGNATURE_NO_MATCH
    }
}
