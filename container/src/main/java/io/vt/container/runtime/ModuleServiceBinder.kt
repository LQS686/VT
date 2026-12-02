package io.vt.container.runtime

import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.util.Xml
import io.vt.xposed.XposedLog
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * 框架侧的 libxposed IXposedService 实现。
 *
 * 模块 App 通过 META-INF 声明的 XposedProvider 接收这个 binder（SendBinder），
 * 用它判断"模块是否被框架激活"、读取/写入远程偏好。LSPosed 在真机上提供同样的服务；
 * 容器里没有它时，HookVip 等模块会显示"未激活"并拒绝安装业务 Hook。
 *
 * 同时兼容 libxposed service 101/102 与 LSPosed 变体的 transaction 编号：
 * 101 的 requestRemotePreferences 是 20，LSPosed/HookVip 使用 21/22。
 */
class ModuleServiceBinder(
    private val modulePackage: String,
    private val scope: List<String>,
    private val prefsDir: File
) : Binder() {

    private val logCount = java.util.concurrent.atomic.AtomicInteger()

    /** libxposed remote files 与 LibxposedBridge.remoteDir() 保持同一路径。 */
    private val remoteDir = File(prefsDir, "files")

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (logCount.incrementAndGet() <= 40) {
            XposedLog.log("VT-XPOSE transact code=$code from=$modulePackage")
        }
        when (code) {
            1 -> return replyInt(reply, 102)
            2 -> return replyString(reply, "LSPosed")
            // 与 LibxposedBridge 保持一致：框架身份必须是 LSPosed 2.2.1，
            // 模块会校验 version/versionCode，VT 自身版本会让自检失败。
            3 -> return replyString(reply, "2.2.1")
            4 -> return replyLong(reply, 7912L)
            5 -> return replyLong(reply, 2L) // PROP_CAP_REMOTE
            10, 11 -> return replyStringList(reply, scope)
            12 -> {
                // requestScope(List, callback): oneway
                runCatching { reply?.writeNoException() }
                return true
            }
            13 -> {
                // LSPosed removeScope(List) / libxposed getRunningTargets()
                return replyInt(reply, 0)
            }
            20 -> return replyPrefs(reply, readGroup(data))
            21 -> {
                val group = readGroup(data)
                if (data.dataAvail() > 0) {
                    updatePrefs(group, readBundle(data))
                    runCatching { reply?.writeNoException() }
                    return true
                }
                return replyPrefs(reply, group)
            }
            22, 23 -> {
                val group = readGroup(data)
                if (data.dataAvail() > 0) {
                    updatePrefs(group, readBundle(data))
                } else {
                    deletePrefs(group)
                }
                runCatching { reply?.writeNoException() }
                return true
            }
            30 -> return replyStringArray(reply, listRemoteFiles())
            31 -> return replyRemoteFile(reply, readName(data))
            32 -> {
                val deleted = deleteRemoteFile(readName(data))
                return replyInt(reply, if (deleted) 1 else 0)
            }
        }
        return runCatching { super.onTransact(code, data, reply, flags) }.getOrDefault(false)
    }

    private fun readName(data: Parcel): String? {
        runCatching { data.enforceInterface(DESCRIPTOR) }
        return runCatching { data.readString() }.getOrNull()
    }

    private fun readGroup(data: Parcel): String {
        runCatching { data.enforceInterface(DESCRIPTOR) }
        return runCatching { data.readString() }.getOrNull().orEmpty()
    }

    private fun readBundle(data: Parcel): Bundle? {
        return runCatching {
            val present = data.readInt()
            if (present == 0) null else Bundle.CREATOR.createFromParcel(data)
        }.getOrNull()
    }

    private fun replyInt(reply: Parcel?, value: Int): Boolean {
        reply ?: return true
        reply.writeNoException()
        reply.writeInt(value)
        return true
    }

    private fun replyLong(reply: Parcel?, value: Long): Boolean {
        reply ?: return true
        reply.writeNoException()
        reply.writeLong(value)
        return true
    }

    private fun replyString(reply: Parcel?, value: String): Boolean {
        reply ?: return true
        reply.writeNoException()
        reply.writeString(value)
        return true
    }

    private fun replyStringList(reply: Parcel?, value: List<String>): Boolean {
        reply ?: return true
        reply.writeNoException()
        reply.writeStringList(value)
        return true
    }

    private fun replyStringArray(reply: Parcel?, value: Array<String>): Boolean {
        reply ?: return true
        reply.writeNoException()
        reply.writeStringArray(value)
        return true
    }

    private fun replyPrefs(reply: Parcel?, group: String): Boolean {
        reply ?: return true
        val values = readPrefs(group)
        // 官方 libxposed service 协议：客户端读 Bundle.getSerializable("map")。
        // 平铺键值会让模块（HookVip 内置客户端等）永远读到空配置。
        val map = HashMap<String, Any?>()
        for (key in values.keySet()) map[key] = values.get(key)
        val wrapper = Bundle()
        wrapper.putSerializable("map", map)
        reply.writeNoException()
        reply.writeInt(1)
        wrapper.writeToParcel(reply, 0)
        return true
    }

    private fun replyRemoteFile(reply: Parcel?, name: String?): Boolean {
        reply ?: return true
        reply.writeNoException()
        val fd = name?.let { openRemoteFile(it) }
        if (fd == null) {
            reply.writeInt(0)
        } else {
            reply.writeInt(1)
            fd.writeToParcel(reply, 0)
        }
        return true
    }

    private fun fileFor(group: String): File? {
        if (group.isBlank()) return null
        if (group.contains('/') || group.contains('\\') || group == "." || group == "..") return null
        prefsDir.mkdirs()
        return File(prefsDir, "$group.xml")
    }

    private fun readPrefs(group: String): Bundle {
        val bundle = Bundle()
        val file = fileFor(group) ?: return bundle
        if (!file.isFile) return bundle
        try {
            FileInputStream(file).use { input ->
                val parser = Xml.newPullParser()
                parser.setInput(input, "utf-8")
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        when (parser.name) {
                            "string" -> bundle.putString(
                                parser.getAttributeValue(null, "name"),
                                parser.nextText()
                            )
                            "boolean" -> bundle.putBoolean(
                                parser.getAttributeValue(null, "name"),
                                parser.getAttributeValue(null, "value") == "true"
                            )
                            "int" -> bundle.putInt(
                                parser.getAttributeValue(null, "name"),
                                parser.getAttributeValue(null, "value")?.toIntOrNull() ?: 0
                            )
                            "long" -> bundle.putLong(
                                parser.getAttributeValue(null, "name"),
                                parser.getAttributeValue(null, "value")?.toLongOrNull() ?: 0L
                            )
                            "float" -> bundle.putFloat(
                                parser.getAttributeValue(null, "name"),
                                parser.getAttributeValue(null, "value")?.toFloatOrNull() ?: 0f
                            )
                            "set" -> bundle.putStringArrayList(
                                parser.getAttributeValue(null, "name"),
                                readStringSet(parser)
                            )
                        }
                    }
                    event = parser.next()
                }
            }
        } catch (t: Throwable) {
            XposedLog.log("VT-XPOSE 读取 $group 失败: $t")
        }
        return bundle
    }

    private fun readStringSet(parser: XmlPullParser): ArrayList<String> {
        val set = ArrayList<String>()
        val depth = parser.depth
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "string") {
                set.add(parser.nextText())
            } else if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) {
                break
            }
        }
        return set
    }

    private fun updatePrefs(group: String, diff: Bundle?) {
        if (diff == null) return
        val file = fileFor(group) ?: return
        val values = readPrefs(group)
        for (key in diff.keySet()) {
            when (val value = diff.get(key)) {
                null -> values.remove(key)
                is String -> values.putString(key, value)
                is Boolean -> values.putBoolean(key, value)
                is Int -> values.putInt(key, value)
                is Long -> values.putLong(key, value)
                is Float -> values.putFloat(key, value)
                is Double -> values.putString(key, value.toString())
                is ArrayList<*> -> {
                    val list = ArrayList<String>()
                    value.forEach { if (it != null) list.add(it.toString()) }
                    values.putStringArrayList(key, list)
                }
                is Array<*> -> {
                    val list = ArrayList<String>()
                    value.forEach { if (it != null) list.add(it.toString()) }
                    values.putStringArrayList(key, list)
                }
                else -> values.putString(key, value.toString())
            }
        }
        writePrefs(file, values)
        XposedLog.log("VT-XPOSE 偏好已更新 $modulePackage/${file.name} keys=${diff.size()}")
    }

    private fun deletePrefs(group: String) {
        val file = fileFor(group) ?: return
        //noinspection ResultOfMethodCallIgnored
        file.delete()
        XposedLog.log("VT-XPOSE 偏好已删除 $modulePackage/${file.name}")
    }

    private fun writePrefs(file: File, values: Bundle) {
        try {
            val serializer = Xml.newSerializer()
            FileOutputStream(file).use { output ->
                serializer.setOutput(output, "utf-8")
                serializer.startDocument("utf-8", true)
                serializer.startTag(null, "map")
                for (key in values.keySet()) {
                    when (val value = values.get(key)) {
                        is String -> {
                            serializer.startTag(null, "string")
                            serializer.attribute(null, "name", key)
                            serializer.text(value)
                            serializer.endTag(null, "string")
                        }
                        is Boolean -> {
                            serializer.startTag(null, "boolean")
                            serializer.attribute(null, "name", key)
                            serializer.attribute(null, "value", value.toString())
                            serializer.endTag(null, "boolean")
                        }
                        is Int -> {
                            serializer.startTag(null, "int")
                            serializer.attribute(null, "name", key)
                            serializer.attribute(null, "value", value.toString())
                            serializer.endTag(null, "int")
                        }
                        is Long -> {
                            serializer.startTag(null, "long")
                            serializer.attribute(null, "name", key)
                            serializer.attribute(null, "value", value.toString())
                            serializer.endTag(null, "long")
                        }
                        is Float -> {
                            serializer.startTag(null, "float")
                            serializer.attribute(null, "name", key)
                            serializer.attribute(null, "value", value.toString())
                            serializer.endTag(null, "float")
                        }
                        is ArrayList<*> -> {
                            serializer.startTag(null, "set")
                            serializer.attribute(null, "name", key)
                            value.forEach { item ->
                                if (item != null) {
                                    serializer.startTag(null, "string")
                                    serializer.text(item.toString())
                                    serializer.endTag(null, "string")
                                }
                            }
                            serializer.endTag(null, "set")
                        }
                    }
                }
                serializer.endTag(null, "map")
                serializer.endDocument()
                serializer.flush()
            }
        } catch (t: Throwable) {
            XposedLog.log("VT-XPOSE 写入 $file 失败: $t")
        }
    }

    private fun listRemoteFiles(): Array<String> {
        return remoteDir.listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            ?.toTypedArray() ?: emptyArray()
    }

    private fun openRemoteFile(name: String): ParcelFileDescriptor? {
        if (name.contains('/') || name.contains('\\')) return null
        val file = File(remoteDir, name)
        if (!file.isFile) return null
        return runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull()
    }

    private fun deleteRemoteFile(name: String?): Boolean {
        if (name == null || name.contains('/') || name.contains('\\')) return false
        return File(remoteDir, name).delete()
    }

    companion object {
        const val DESCRIPTOR = "io.github.libxposed.service.IXposedService"
    }
}
