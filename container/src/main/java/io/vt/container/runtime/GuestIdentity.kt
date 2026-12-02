package io.vt.container.runtime

import android.os.Build
import android.provider.Settings
import io.vt.xposed.XposedLog
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Guest 的稳定设备身份与安装标识。
 *
 * 身份由宿主 android_id、Guest 包名、导入时间和每 Guest 随机盐派生，并落盘复用；
 * 同时与 App 自己已落盘的 install_id/device_id 对齐，避免 URL、Cookie 与签名互相矛盾。
 */
internal object GuestIdentity {

    private data class DeviceProfile(
        val model: String,
        val brand: String,
        val device: String,
        val manufacturer: String
    )

    internal data class GuestDeviceIdentity(
        val androidId: String,
        val oaid: String,
        val vaid: String,
        val aaid: String,
        val serial: String,
        val mac: String,
        val imei: String,
        val model: String,
        val brand: String,
        val device: String,
        val manufacturer: String,
        val fingerprint: String,
        val display: String,
        val iid: String,
        val did: String,
        val clientUdid: String,
        val openUdid: String,
        val contentIid: String,
        val contentDid: String
    )

    private val deviceProfiles = listOf(
        DeviceProfile("Pixel 7", "google", "panther", "Google"),
        DeviceProfile("Pixel 8", "google", "shiba", "Google"),
        DeviceProfile("23127PN0CC", "Xiaomi", "houji", "Xiaomi")
    )

    private data class AppInstallIdentity(
        val iid: String,
        val did: String,
        val clientUdid: String?,
        val openUdid: String?
    )

    private val deviceIdentities =
        ConcurrentHashMap<String, GuestDeviceIdentity>()

    /**
     * Passport/安全签名会同时读取 AppLog 的安装标识与请求 URL 中的 iid/device_id。
     * 若二者被容器改成两组不同的随机值，服务端会以 403/-1005 拒绝发码。
     * 以 App 自己已落盘的安装标识为准，保证 URL、Cookie、签名一致。
     */
    fun hasAppInstallIdentity(dataDir: String): Boolean =
        readAppInstallIdentity(dataDir) != null

    private fun readAppInstallIdentity(dataDir: String): AppInstallIdentity? {
        val stats = runCatching {
            File(dataDir, "shared_prefs/applog_stats.xml").takeIf { it.isFile }?.readText()
        }.getOrNull() ?: return null
        fun value(key: String): String? = Regex(
            "<string name=\"$key\">([^<]+)</string>"
        ).find(stats)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        val iid = value("install_id") ?: return null
        val did = value("device_id") ?: return null
        val ug = runCatching {
            File(dataDir, "shared_prefs/ug_install_op_pref.xml")
                .takeIf { it.isFile }?.readText()
        }.getOrNull()?.replace("&quot;", "\"")
        fun ugValue(key: String): String? = ug?.let {
            Regex("\"$key\":\"([^\"]+)\"").find(it)?.groupValues?.get(1)
        }
        return AppInstallIdentity(
            iid = iid,
            did = did,
            clientUdid = ugValue("cliend_udid") ?: ugValue("client_udid"),
            openUdid = ugValue("openudid")
        )
    }

    private fun loadPersistedIdentity(file: File): GuestDeviceIdentity? {
        if (!file.isFile) return null
        return try {
            val p = Properties()
            file.inputStream().use { p.load(it) }
            GuestDeviceIdentity(
                androidId = p.getProperty("androidId") ?: return null,
                oaid = p.getProperty("oaid") ?: return null,
                vaid = p.getProperty("vaid") ?: return null,
                aaid = p.getProperty("aaid") ?: return null,
                serial = p.getProperty("serial") ?: return null,
                mac = p.getProperty("mac") ?: return null,
                imei = p.getProperty("imei") ?: return null,
                model = p.getProperty("model") ?: return null,
                brand = p.getProperty("brand") ?: return null,
                device = p.getProperty("device") ?: return null,
                manufacturer = p.getProperty("manufacturer") ?: return null,
                fingerprint = p.getProperty("fingerprint") ?: return null,
                display = p.getProperty("display") ?: return null,
                iid = p.getProperty("iid") ?: return null,
                did = p.getProperty("did") ?: return null,
                clientUdid = p.getProperty("clientUdid") ?: return null,
                openUdid = p.getProperty("openUdid") ?: return null,
                contentIid = p.getProperty("contentIid") ?: p.getProperty("iid") ?: return null,
                contentDid = p.getProperty("contentDid") ?: p.getProperty("did") ?: return null
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun storePersistedIdentity(
        file: File,
        identity: GuestDeviceIdentity
    ) {
        runCatching {
            file.parentFile?.mkdirs()
            val p = Properties()
            p["androidId"] = identity.androidId
            p["oaid"] = identity.oaid
            p["vaid"] = identity.vaid
            p["aaid"] = identity.aaid
            p["serial"] = identity.serial
            p["mac"] = identity.mac
            p["imei"] = identity.imei
            p["model"] = identity.model
            p["brand"] = identity.brand
            p["device"] = identity.device
            p["manufacturer"] = identity.manufacturer
            p["fingerprint"] = identity.fingerprint
            p["display"] = identity.display
            p["iid"] = identity.iid
            p["did"] = identity.did
            p["clientUdid"] = identity.clientUdid
            p["openUdid"] = identity.openUdid
            p["contentIid"] = identity.contentIid
            p["contentDid"] = identity.contentDid
            file.outputStream().use { p.store(it, null) }
        }
    }

    fun of(current: GuestSession): GuestDeviceIdentity {
        val identity = applyRealDeviceFields(
            current,
            deviceIdentities.computeIfAbsent(current.record.id) {
            val identityFile = File(current.record.dataDir, ".vt_identity.properties")
            loadPersistedIdentity(identityFile)?.let { id ->
                XposedLog.log("VT-ID persisted serial=${id.serial}")
                return@computeIfAbsent id
            }
            val hostId = runCatching {
                Settings.Secure.getString(
                    current.host.contentResolver, "android_id"
                )
            }.getOrNull().orEmpty()
            val saltFile = File(current.record.dataDir, ".vt_identity_salt")
            runCatching { saltFile.parentFile?.mkdirs() }
            val salt = saltFile.takeIf { it.isFile }?.let { file ->
                runCatching { file.readText().trim() }.getOrNull()
            }.orEmpty().ifBlank {
                UUID.randomUUID().toString().also { value ->
                    runCatching { saltFile.writeText(value) }
                }
            }
            val seedBytes = (
                "vt-device|$hostId|${current.record.sourcePackage}|${current.record.importedAt}|$salt"
                ).toByteArray()
            val digest = MessageDigest.getInstance("SHA-512").let { md ->
                md.digest(seedBytes) + md.digest(seedBytes + "2".toByteArray())
            }
            fun hex(offset: Int, size: Int): String =
                digest.copyOfRange(offset, offset + size)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            fun uuid(offset: Int): String {
                val bytes = digest.copyOfRange(offset, offset + 16)
                bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
                bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
                val text = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                return text.substring(0, 8) + "-" + text.substring(8, 12) + "-" +
                    text.substring(12, 16) + "-" + text.substring(16, 20) + "-" +
                    text.substring(20)
            }
            fun decimal(offset: Int): String {
                val value = ByteBuffer.wrap(digest, offset, 8).long and Long.MAX_VALUE
                return (value % 9_000_000_000_000_000L + 1_000_000_000_000_000L).toString()
            }
            val imei = buildString {
                append("86")
                for (i in 0 until 13) append((digest[70 + i].toInt() and 0x7f) % 10)
            }
            val emulator = Build.MODEL == "SM-S9110"
            val profile = if (emulator) {
                deviceProfiles[(digest[80].toInt() and 0x7f) % deviceProfiles.size]
            } else {
                DeviceProfile(
                    Build.MODEL, Build.BRAND,
                    Build.DEVICE, Build.MANUFACTURER
                )
            }
            val release = Build.VERSION.RELEASE
            val buildId = if (release.startsWith("16")) {
                "BP2A.250605.031.A2"
            } else {
                "AP4A.250105.002"
            }
            val fingerprint = if (emulator) {
                "${profile.brand}/${profile.device}/${profile.device}:" +
                    "$release/$buildId/12345678:user/release-keys"
            } else {
                Build.FINGERPRINT
            }
            val display = if (emulator) buildId else Build.DISPLAY
            // 物理真机上 Guest 使用宿主真实设备值，避免 VT.../随机 IMEI 等
            // 明显合成特征；安装级 ID（iid/did/clientUdid）仍按 Guest 隔离。
            val host = if (emulator) null else hostDeviceValues(current)
            XposedLog.log(
                "VT-ID realDevice emulator=$emulator ssaid=${host?.ssaid} " +
                    "serial=${host?.serial} imei=${host?.imei} mac=${host?.mac} " +
                    "oaid=${host?.oaid} vaid=${host?.vaid} aaid=${host?.aaid}"
            )
            GuestDeviceIdentity(
                androidId = host?.ssaid ?: hex(0, 8),
                oaid = host?.oaid ?: if (emulator) uuid(8) else "",
                vaid = host?.vaid ?: if (emulator) uuid(24) else "",
                aaid = host?.aaid ?: if (emulator) uuid(40) else "",
                serial = if (emulator) "VT" + hex(56, 5).uppercase(Locale.US)
                else (host?.serial ?: "unknown"),
                mac = if (emulator) "02:" + (0 until 5).joinToString(":") { hex(61 + it, 1) }
                else (host?.mac ?: "02:00:00:00:00:00"),
                imei = if (emulator) imei else (host?.imei ?: ""),
                model = profile.model,
                brand = profile.brand,
                device = profile.device,
                manufacturer = profile.manufacturer,
                fingerprint = fingerprint,
                display = display,
                iid = decimal(84),
                did = decimal(92),
                clientUdid = uuid(100),
                openUdid = hex(116, 8),
                contentIid = decimal(84),
                contentDid = decimal(92)
            ).also { id ->
                storePersistedIdentity(identityFile, id)
                XposedLog.log(
                    "VT-ID model=${id.model} androidId=${id.androidId} oaid=${id.oaid} " +
                        "serial=${id.serial} mac=${id.mac} iid=${id.iid} did=${id.did} " +
                        "salt=${salt.take(8)}"
                )
            }
        })

        val appIds = readAppInstallIdentity(current.record.dataDir) ?: return identity
        if (identity.iid == appIds.iid && identity.did == appIds.did &&
            (appIds.clientUdid == null || identity.clientUdid == appIds.clientUdid) &&
            (appIds.openUdid == null || identity.openUdid == appIds.openUdid)
        ) {
            return identity
        }
        val aligned = identity.copy(
            iid = appIds.iid,
            did = appIds.did,
            clientUdid = appIds.clientUdid ?: identity.clientUdid,
            openUdid = appIds.openUdid ?: identity.openUdid,
            contentIid = identity.contentIid,
            contentDid = identity.contentDid
        )
        deviceIdentities[current.record.id] = aligned
        runCatching {
            storePersistedIdentity(
                File(current.record.dataDir, ".vt_identity.properties"),
                aligned
            )
        }
        XposedLog.log("VT-ID aligned to app install iid=${aligned.iid} did=${aligned.did}")
        return aligned
    }

    private data class HostDeviceValues(
        val ssaid: String?,
        val serial: String?,
        val imei: String?,
        val mac: String?,
        val oaid: String?,
        val vaid: String?,
        val aaid: String?
    )

    @Volatile
    private var hostValues: HostDeviceValues? = null

    private fun hostDeviceValues(current: GuestSession): HostDeviceValues =
        hostValues ?: synchronized(this) {
            hostValues ?: run {
                val ids = readRealOaid(current)
                HostDeviceValues(
                    ssaid = runCatching {
                        Settings.Secure.getString(current.host.contentResolver, "android_id")
                    }.getOrNull()?.takeIf { it.isNotBlank() },
                    serial = runCatching { Build.getSerial() }
                        .getOrNull()?.takeIf { it.isNotBlank() },
                    imei = runCatching {
                        (current.host.getSystemService(android.content.Context.TELEPHONY_SERVICE)
                            as? android.telephony.TelephonyManager)?.imei
                    }.getOrNull()?.takeIf { it.isNotBlank() },
                    mac = runCatching {
                        (current.host.getSystemService(android.content.Context.WIFI_SERVICE)
                            as? android.net.wifi.WifiManager)?.connectionInfo?.macAddress
                    }.getOrNull()?.takeIf { it.isNotBlank() },
                    oaid = ids.first,
                    vaid = ids.second,
                    aaid = ids.third
                ).also { hostValues = it }
            }
        }

    /** 旧身份文件升级：保留安装级 iid/did，设备级字段改为宿主真实值。 */
    private fun applyRealDeviceFields(
        current: GuestSession,
        identity: GuestDeviceIdentity
    ): GuestDeviceIdentity {
        if (Build.MODEL == "SM-S9110") return identity
        val host = hostDeviceValues(current)
        val updated = identity.copy(
            androidId = host.ssaid ?: identity.androidId,
            oaid = host.oaid ?: "",
            vaid = host.vaid ?: "",
            aaid = host.aaid ?: "",
            serial = host.serial ?: "unknown",
            mac = host.mac ?: "02:00:00:00:00:00",
            imei = host.imei ?: ""
        )
        if (updated == identity) return identity
        deviceIdentities[current.record.id] = updated
        runCatching {
            storePersistedIdentity(
                File(current.record.dataDir, ".vt_identity.properties"),
                updated
            )
        }
        XposedLog.log(
            "VT-ID upgraded to host identity ssaid=${updated.androidId} " +
                "serial=${updated.serial} mac=${updated.mac} imei=${updated.imei} " +
                "oaid=${updated.oaid}"
        )
        return updated
    }

    /**
     * 读取真机 MSA/OAID provider 的真实值；provider 可能阻塞，最多等 1s，
     * 失败则返回空值（比随机 UUID 更接近真机无 provider 时的行为）。
     */
    private fun readRealOaid(current: GuestSession): Triple<String?, String?, String?> {
        val result = java.util.concurrent.atomic.AtomicReference<
            Triple<String?, String?, String?>?>(null)
        val work = Thread {
            result.set(runCatching {
                val cls = Class.forName(
                    "com.android.id.impl.IdProviderImpl", false, current.classLoader
                )
                val instance = cls.getDeclaredConstructor().newInstance()
                var oaid: String? = null
                var vaid: String? = null
                var aaid: String? = null
                for (method in cls.declaredMethods) {
                    if (method.returnType != String::class.java) continue
                    if (method.parameterTypes.size != 1 ||
                        method.parameterTypes[0] != android.content.Context::class.java
                    ) continue
                    val value = runCatching {
                        method.invoke(instance, current.host) as? String
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
                    val name = method.name.lowercase(Locale.US)
                    when {
                        name.contains("vaid") -> if (vaid == null) vaid = value
                        name.contains("aaid") -> if (aaid == null) aaid = value
                        else -> if (oaid == null) oaid = value
                    }
                }
                Triple(oaid, vaid, aaid)
            }.getOrNull())
        }
        work.isDaemon = true
        work.start()
        runCatching { work.join(1000) }
        return result.get() ?: Triple(null, null, null)
    }

    fun rewriteIds(url: String, identity: GuestDeviceIdentity): String {
        var out = url
        out = out.replace(Regex("([?&])iid=[^&]*")) {
            "${it.groupValues[1]}iid=${identity.iid}"
        }
        out = out.replace(Regex("([?&])device_id=[^&]*")) {
            "${it.groupValues[1]}device_id=${identity.did}"
        }
        out = out.replace(Regex("([?&])install_id=[^&]*")) {
            "${it.groupValues[1]}install_id=${identity.iid}"
        }
        return out
    }
}
