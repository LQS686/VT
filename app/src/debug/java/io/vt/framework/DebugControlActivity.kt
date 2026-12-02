package io.vt.framework

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import io.vt.container.GuestLauncher
import io.vt.container.data.GuestStore
import io.vt.container.data.LaunchOutcome
import io.vt.container.data.ModuleStore
import io.vt.container.imports.GuestImporter
import io.vt.container.imports.ModuleImporter
import io.vt.xposed.XposedLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Debug-only command bridge used by automated device tests. */
class DebugControlActivity : Activity() {
    private val finishHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val finishTask = Runnable { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        processIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        processIntent(intent)
    }

    override fun onDestroy() {
        finishHandler.removeCallbacks(finishTask)
        super.onDestroy()
    }

    private fun processIntent(intent: Intent) {
        // stop 后紧接 launch 时，上一个 intent 的 finish 会让新 intent 被丢弃。
        finishHandler.removeCallbacks(finishTask)
        val action = intent.getStringExtra("action").orEmpty()
        val pkg = intent.getStringExtra("pkg").orEmpty()
        val module = intent.getStringExtra("module").orEmpty()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val store = GuestStore.get(this@DebugControlActivity)
                val result = when (action) {
                    "import" -> {
                        val importer = GuestImporter(this@DebugControlActivity, store)
                        importer.importInstalled(pkg) { XposedLog.log("debug import: $it") }
                            ?.let { "imported ${it.label} ${it.apkFiles.size}" } ?: "import failed"
                    }
                    "modules" -> {
                        val candidates = ModuleImporter(
                            this@DebugControlActivity,
                            ModuleStore.get(this@DebugControlActivity)
                        ).discoverInstalled()
                        "unimported=${candidates.size}: " + candidates.joinToString { it.packageName }
                    }
                    "importmodule" -> {
                        val record = ModuleImporter(
                            this@DebugControlActivity,
                            ModuleStore.get(this@DebugControlActivity)
                        ).importInstalled(pkg)
                        if (record == null) "import module failed: $pkg"
                        else "imported module ${record.label} ${record.apkPath}"
                    }
                    "enable" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            val enabled = guest.enabledModules.toMutableSet()
                            enabled.add(module)
                            store.setEnabledModules(guest.id, enabled)
                            "enabled=$module for ${guest.label}"
                        }
                    }
                    "update" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            val updated = GuestImporter(this@DebugControlActivity, store)
                                .updateFromDevice(guest)
                            if (updated == null) "no update for ${guest.label}" else
                                "updated ${guest.label} ${guest.versionName} -> ${updated.versionName}"
                        }
                    }
                    "disable" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            val enabled = guest.enabledModules.toMutableSet()
                            enabled.remove(module)
                            store.setEnabledModules(guest.id, enabled)
                            "disabled=$module for ${guest.label}"
                        }
                    }
                    "stop" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            GuestLauncher(this@DebugControlActivity, store).stop(guest)
                            "stopped ${guest.label}"
                        }
                    }
                    "rmcache" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            GuestLauncher(this@DebugControlActivity, store).stop(guest)
                            Thread.sleep(800)
                            val cache = java.io.File(guest.dataDir, "cache")
                            cache.deleteRecursively()
                            cache.mkdirs()
                            "cache cleared ${guest.label}"
                        }
                    }
                    "clear" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            GuestLauncher(this@DebugControlActivity, store).stop(guest)
                            Thread.sleep(800)
                            java.io.File(guest.dataDir).deleteRecursively()
                            guest.deviceProtectedDataDir.takeIf { it.isNotBlank() }?.let {
                                java.io.File(it).deleteRecursively()
                                java.io.File(it).mkdirs()
                            }
                            store.ensureGuestLayout(guest)
                            "cleared ${guest.label}"
                        }
                    }
                    "resetid" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        if (guest == null) "no guest $pkg" else {
                            GuestLauncher(this@DebugControlActivity, store).stop(guest)
                            Thread.sleep(800)
                            java.io.File(guest.dataDir, ".vt_identity.properties").delete()
                            java.io.File(guest.dataDir, ".vt_identity_salt").delete()
                            "identity reset ${guest.label}"
                        }
                    }
                    "dumplog" -> {
                        val dst = java.io.File(getExternalFilesDir(null), "diag").apply { mkdirs() }
                        java.io.File(filesDir, "logs").listFiles()?.forEach { file ->
                            runCatching {
                                file.copyTo(java.io.File(dst, file.name), overwrite = true)
                            }
                        }
                        for (name in listOf("vt_guests.json", "vt_modules.json")) {
                            java.io.File(filesDir, name).takeIf { it.isFile }?.let { file ->
                                runCatching {
                                    file.copyTo(java.io.File(dst, name), overwrite = true)
                                }
                            }
                        }
                        "dumped to ${dst.absolutePath}"
                    }
                    "launch" -> {
                        val guest = store.findBySourcePackage(pkg) ?: store.getById(pkg)
                        val activityClass = intent.getStringExtra("class")
                        if (guest == null) "no guest $pkg" else {
                            when (val outcome = GuestLauncher(this@DebugControlActivity, store)
                                .launch(guest, activityClass)) {
                                is LaunchOutcome.Success -> "launched ${guest.label} modules=${guest.enabledModules}"
                                is LaunchOutcome.Failure -> "launch failed: ${outcome.message}"
                            }
                        }
                    }
                    else -> {
                        val guests = store.guests.value
                        "guests=${guests.size}: " + guests.joinToString { "${it.sourcePackage}(${it.enabledModules},v${it.versionName})" }
                    }
                }
                XposedLog.log("DEBUG $action -> $result")
            } catch (t: Throwable) {
                XposedLog.log("DEBUG $action failed")
                XposedLog.log(t)
            } finally {
                runOnUiThread {
                    finishHandler.removeCallbacks(finishTask)
                    finishHandler.postDelayed(finishTask, 900)
                }
            }
        }
    }
}
