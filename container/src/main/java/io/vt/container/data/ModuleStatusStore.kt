package io.vt.container.data

import android.content.Context
import org.json.JSONArray
import java.io.File

object ModuleStatusStore {
    data class Status(val ok: Boolean, val message: String, val time: Long)

    fun read(context: Context, guestPackage: String): Map<String, Status> {
        val file = File(context.filesDir, "vt_module_status.json")
        if (!file.isFile) return emptyMap()
        return runCatching {
            val array = JSONArray(file.readText())
            val result = HashMap<String, Status>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                if (item.optString("guest") != guestPackage) continue
                val status = Status(
                    ok = item.optBoolean("ok"),
                    message = item.optString("message"),
                    time = item.optLong("time")
                )
                val packageName = item.optString("module")
                val previous = result[packageName]
                if (previous == null || status.time > previous.time) {
                    result[packageName] = status
                }
            }
            result
        }.getOrDefault(emptyMap())
    }
}
