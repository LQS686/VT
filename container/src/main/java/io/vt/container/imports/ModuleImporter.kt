package io.vt.container.imports

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import io.vt.container.data.ModuleRecord
import io.vt.container.data.ModuleStore
import io.vt.xposed.XposedLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class ModuleImporter(
    private val context: Context,
    private val store: ModuleStore
) {
    /**
     * 扫描真机上已安装但尚未导入的 Xposed 模块。
     * 结果只作为导入候选，不写入 ModuleStore，也不会被容器加载。
     */
    suspend fun discoverInstalled(): List<ModuleRecord> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val imported = store.importedPackages()
        val result = mutableListOf<ModuleRecord>()
        runCatching {
            pm.getInstalledPackages(PackageManager.GET_META_DATA)
        }.getOrDefault(emptyList()).forEach { pkg ->
            val ai = pkg.applicationInfo ?: return@forEach
            if (pkg.packageName == context.packageName) return@forEach
            if (pkg.packageName in imported) return@forEach
            if (!isXposedModule(ai)) return@forEach
            result.add(
                buildRecord(
                    appInfo = ai,
                    packageName = pkg.packageName,
                    versionName = pkg.versionName.orEmpty(),
                    versionCode = pkg.longVersionCode,
                    apkPath = ai.sourceDir,
                    origin = "installed"
                )
            )
        }
        result.sortedBy { it.label }
    }

    /** 把真机已安装模块的 APK 复制进容器，之后才允许加载/启用。 */
    suspend fun importInstalled(packageName: String): ModuleRecord? = withContext(Dispatchers.IO) {
        runCatching {
            val pm = context.packageManager
            val pkg = pm.getPackageInfo(packageName, PackageManager.GET_META_DATA)
            val ai = pkg.applicationInfo ?: return@withContext null
            if (!isXposedModule(ai)) return@withContext null
            val source = File(ai.sourceDir)
            if (!source.isFile) return@withContext null
            val target = copyModuleApk(source, packageName)
            val record = buildRecord(
                appInfo = ai,
                packageName = packageName,
                versionName = pkg.versionName.orEmpty(),
                versionCode = pkg.longVersionCode,
                apkPath = target.absolutePath,
                origin = "imported"
            )
            store.addImported(record)
            XposedLog.log("模块导入成功: ${record.label} (${record.packageName})")
            record
        }.onFailure {
            XposedLog.log("导入模块失败: $packageName")
            XposedLog.log(it)
        }.getOrNull()
    }

    suspend fun importApk(uri: Uri): ModuleRecord? = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.filesDir, "modules").apply { mkdirs() }
            val temp = File(dir, "import_${System.currentTimeMillis()}.apk")
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(temp).use { output -> input.copyTo(output) }
            } ?: return@withContext null

            val flags = PackageManager.GET_META_DATA
            val info = context.packageManager.getPackageArchiveInfo(temp.absolutePath, flags)
                ?: run {
                    temp.delete()
                    return@withContext null
                }
            val appInfo = info.applicationInfo ?: run {
                temp.delete()
                return@withContext null
            }
            appInfo.sourceDir = temp.absolutePath
            appInfo.publicSourceDir = temp.absolutePath
            if (!isXposedModule(appInfo)) {
                XposedLog.log("导入模块失败：APK 未声明 Xposed 模块")
                temp.delete()
                return@withContext null
            }
            val target = File(dir, "${info.packageName}.apk")
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.setReadOnly()
            val record = buildRecord(
                appInfo = appInfo,
                packageName = info.packageName,
                versionName = info.versionName.orEmpty(),
                versionCode = info.longVersionCode,
                apkPath = target.absolutePath,
                origin = "file"
            )
            store.addImported(record)
            XposedLog.log("模块文件导入成功: ${record.label} (${record.packageName})")
            record
        } catch (t: Throwable) {
            XposedLog.log("导入模块失败")
            XposedLog.log(t)
            null
        }
    }

    private fun copyModuleApk(source: File, packageName: String): File {
        val dir = File(context.filesDir, "modules").apply { mkdirs() }
        val target = File(dir, "$packageName.apk")
        val temp = File(dir, "$packageName.apk.tmp")
        source.copyTo(temp, overwrite = true)
        if (target.exists()) target.delete()
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        // Android 14+ refuses to load dex from a writable file; mirror Guest APK handling.
        target.setReadOnly()
        return target
    }

    private fun isXposedModule(appInfo: ApplicationInfo): Boolean {
        val declared = appInfo.metaData?.get("xposedmodule")?.toString()
            ?.equals("true", true) == true
        return declared || ModuleStore.hasXposedEntry(appInfo.sourceDir)
    }

    private fun buildRecord(
        appInfo: ApplicationInfo,
        packageName: String,
        versionName: String,
        versionCode: Long,
        apkPath: String,
        origin: String
    ): ModuleRecord {
        val meta = ModuleStore.readModuleMeta(apkPath)
        return ModuleRecord(
            packageName = packageName,
            apkPath = apkPath,
            label = runCatching {
                context.packageManager.getApplicationLabel(appInfo).toString()
            }.getOrDefault(packageName),
            description = appInfo.metaData?.get("xposeddescription")?.toString().orEmpty(),
            versionName = versionName,
            versionCode = versionCode,
            updatedAt = System.currentTimeMillis(),
            origin = origin,
            scope = meta.scope,
            minApi = meta.minApi,
            targetApi = meta.targetApi,
            libxposed = meta.libxposed
        )
    }
}
