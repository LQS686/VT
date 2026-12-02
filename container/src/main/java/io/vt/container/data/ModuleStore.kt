package io.vt.container.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.zip.ZipFile

class ModuleStore private constructor(context: Context) {
    companion object {
        @Volatile
        private var instance: ModuleStore? = null

        fun get(context: Context): ModuleStore =
            instance ?: synchronized(this) {
                instance ?: ModuleStore(context.applicationContext).also { instance = it }
            }

        internal data class ModuleMeta(
            val scope: MutableList<String> = mutableListOf(),
            val minApi: Int = 0,
            val targetApi: Int = 0,
            val libxposed: Boolean = false
        )

        internal fun readModuleMeta(apkPath: String): ModuleMeta {
            val scope = mutableListOf<String>()
            var minApi = 0
            var targetApi = 0
            var libxposed = false
            try {
                ZipFile(apkPath).use { zip ->
                    libxposed = zip.getEntry("META-INF/xposed/java_init.list") != null
                    zip.getEntry("META-INF/xposed/module.prop")?.let { entry ->
                        zip.getInputStream(entry).bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                val text = line.trim()
                                when {
                                    text.startsWith("minApiVersion") -> text.substringAfter('=')
                                        .trim().toIntOrNull()?.let { minApi = it }
                                    text.startsWith("targetApiVersion") -> text.substringAfter('=')
                                        .trim().toIntOrNull()?.let { targetApi = it }
                                }
                            }
                        }
                    }
                    zip.getEntry("META-INF/xposed/scope.list")?.let { entry ->
                        zip.getInputStream(entry).bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                val text = line.trim()
                                if (text.isNotEmpty() && !scope.contains(text)) scope.add(text)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            return ModuleMeta(scope, minApi, targetApi, libxposed)
        }

        fun hasXposedEntry(apkPath: String?): Boolean {
            if (apkPath.isNullOrBlank()) return false
            return try {
                ZipFile(apkPath).use { zip ->
                    zip.getEntry("assets/xposed_init") != null ||
                        zip.getEntry("META-INF/xposed/java_init.list") != null
                }
            } catch (_: Throwable) {
                false
            }
        }
    }

    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, "vt_modules.json")
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val _modules = MutableStateFlow<List<ModuleRecord>>(emptyList())
    val modules: StateFlow<List<ModuleRecord>> = _modules

    init {
        reload()
    }

    @Synchronized
    fun reload() {
        if (!file.isFile) return
        try {
            val type = object : TypeToken<List<ModuleRecord>>() {}.type
            _modules.value = gson.fromJson<List<ModuleRecord>>(file.readText(), type)
                ?.filter {
                    it.packageName.isNotBlank() && it.apkPath.isNotBlank() &&
                        (it.origin == "imported" || it.origin == "file")
                }
                ?.sortedBy { it.label }
                ?: emptyList()
        } catch (_: Throwable) {
            _modules.value = emptyList()
        }
    }

    @Synchronized
    private fun persist(list: List<ModuleRecord>) {
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(gson.toJson(list))
        if (!temp.renameTo(file)) {
            file.writeText(temp.readText())
            temp.delete()
        }
        _modules.value = list.sortedBy { it.label }
    }

    fun addImported(record: ModuleRecord) {
        val current = _modules.value.filterNot { it.packageName == record.packageName }
        persist(current + record)
    }

    fun remove(packageName: String) {
        persist(_modules.value.filterNot { it.packageName == packageName })
    }

    fun find(packageName: String): ModuleRecord? =
        _modules.value.firstOrNull { it.packageName == packageName }

    fun importedPackages(): Set<String> = _modules.value.map { it.packageName }.toSet()
}
