package io.vt.container.runtime

import android.Manifest
import android.content.pm.PackageManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.vt.xposed.XposedLog
import java.io.File

/**
 * 模块配置界面的外部存储沙箱。
 *
 * 模块 App 作为 Guest 运行时，/sdcard 与 Environment 公共目录会被映射到
 * guests/<id>/data/external/public；只对该 Guest 虚拟授予 legacy 存储权限。
 * 目标 Guest 与宿主机不受影响，也不会因此获得宿主机媒体/文件访问能力。
 */
internal object ModuleStorageSandbox {
    private val VIRTUAL_PERMISSIONS = setOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )
    private val grantedLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val mappedLogged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun install(current: GuestSession) {
        if (!current.moduleInterface) return
        val root = File(current.record.dataDir, "external/public").apply { mkdirs() }
        for (name in listOf(
            "Download", "Documents", "Pictures", "DCIM", "Movies", "Music",
            "Ringtones", "Alarms", "Notifications", "Podcasts", "Audiobooks"
        )) {
            File(root, name).mkdirs()
        }
        val hooks = hookEnvironment(root) + hookFileConstructors(root)
        val probe = File("/sdcard/Download/.vt_sandbox_probe")
        val envDir = android.os.Environment.getExternalStorageDirectory()
        XposedLog.log(
            "VT-MODSTORE sandbox=${root.absolutePath} hooks=$hooks guest=${current.record.sourcePackage} " +
                "selfCheck=${probe.absolutePath} inside=${probe.absolutePath.startsWith(root.absolutePath + "/")} " +
                "env=${envDir?.absolutePath}"
        )
    }

    fun grantIfVirtual(current: GuestSession, permission: String?): Boolean {
        if (permission == null || !current.moduleInterface || permission !in VIRTUAL_PERMISSIONS) {
            return false
        }
        val id = current.record.id + ":" + permission
        if (grantedLogged.size < 32 && grantedLogged.add(id)) {
            XposedLog.log(
                "VT-MODSTORE 虚拟授予 $permission -> ${current.record.sourcePackage}（容器存储）"
            )
        }
        return true
    }

    fun requestResult(
        current: GuestSession,
        permission: String,
        host: android.app.Application
    ): Int {
        if (grantIfVirtual(current, permission)) return PackageManager.PERMISSION_GRANTED
        return host.checkSelfPermission(permission)
    }

    private fun hookEnvironment(root: File): Int {
        val env = runCatching { Class.forName("android.os.Environment") }.getOrNull() ?: return 0
        var count = 0
        val dirHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                if (GuestRuntime.session?.moduleInterface != true) return
                param.setResult(root)
            }
        }
        count += runCatching {
            XposedBridge.hookAllMethods(env, "getExternalStorageDirectory", dirHook).size
        }.getOrDefault(0)
        val publicHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                if (GuestRuntime.session?.moduleInterface != true) return
                val type = param.args.getOrNull(0) as? String ?: return
                val safe = File(type).name
                if (safe.isBlank() || safe == "." || safe == "..") return
                val dir = File(root, safe).apply { mkdirs() }
                param.setResult(dir)
            }
        }
        count += runCatching {
            XposedBridge.hookAllMethods(env, "getExternalStoragePublicDirectory", publicHook).size
        }.getOrDefault(0)
        val managerHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                if (GuestRuntime.session?.moduleInterface != true) return
                param.setResult(true)
            }
        }
        count += runCatching {
            XposedBridge.hookAllMethods(env, "isExternalStorageManager", managerHook).size
        }.getOrDefault(0)
        return count
    }

    private fun hookFileConstructors(root: File): Int {
        val prefixes = listOf(
            "/sdcard", "/storage/emulated/0", "/storage/self/primary", "/data/media/0"
        )
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam<*>) {
                val current = GuestRuntime.session ?: return
                if (!current.moduleInterface) return
                for (i in param.args.indices) {
                    val value = param.args[i] as? String ?: continue
                    // 让 hookExternalPathRemap 继续负责模块自己的 Android/data|media。
                    // /data/media/0 不在该 hook 的覆盖范围内，仍由本沙箱映射。
                    val normalized = value.replace('\\', '/')
                    val guest = current.record.sourcePackage
                    val remappedByGuestHook =
                        normalized.startsWith("/sdcard/") ||
                            normalized.startsWith("/storage/emulated/0/") ||
                            normalized.startsWith("/storage/self/primary/")
                    if (remappedByGuestHook &&
                        (normalized.contains("/Android/data/$guest") ||
                            normalized.contains("/Android/media/$guest"))
                    ) {
                        continue
                    }
                    val mapped = mapExternalPath(value, root, prefixes) ?: continue
                    if (mappedLogged.size < 8 && mappedLogged.add(value)) {
                        XposedLog.log("VT-MODSTORE path $value -> $mapped")
                    }
                    param.args[i] = mapped
                }
            }
        }
        return runCatching { XposedBridge.hookAllConstructors(File::class.java, hook).size }
            .getOrDefault(0)
    }

    private fun mapExternalPath(path: String, root: File, prefixes: List<String>): String? {
        val normalized = path.replace('\\', '/')
        val prefix = prefixes.firstOrNull {
            normalized == it || normalized.startsWith("$it/")
        } ?: return null
        val suffix = normalized.removePrefix(prefix).trimStart('/')
        return if (suffix.isEmpty()) root.absolutePath else root.absolutePath + "/" + suffix
    }
}
