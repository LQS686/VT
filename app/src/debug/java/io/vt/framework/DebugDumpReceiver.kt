package io.vt.framework

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File

class DebugDumpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val dst = File(context.getExternalFilesDir(null), "diag").apply { mkdirs() }
        File(context.filesDir, "logs").listFiles()?.forEach { file ->
            runCatching { file.copyTo(File(dst, file.name), overwrite = true) }
        }
        for (name in listOf("vt_guests.json", "vt_modules.json")) {
            File(context.filesDir, name).takeIf { it.isFile }?.let { file ->
                runCatching { file.copyTo(File(dst, name), overwrite = true) }
            }
        }
    }

    companion object {
        const val ACTION = "io.vt.framework.DEBUG_DUMP"
    }
}
