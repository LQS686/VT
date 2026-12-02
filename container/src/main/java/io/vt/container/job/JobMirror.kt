package io.vt.container.job

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Parcel
import io.vt.xposed.Hooker
import io.vt.xposed.XposedLog
import java.io.File
import java.io.FileOutputStream
import java.util.Properties
import java.util.concurrent.ThreadLocalRandom

/**
 * Guest 的 JobScheduler 任务在宿主 JobScheduler 里的镜像。
 *
 * 宿主 JobInfo 指向 StubJobServiceN（随 Guest 所在的 :gN 进程），
 * 任务参数里不带容器元数据：Guest 看到的 extras 与原始 JobInfo 完全一致；
 * 宿主任务 id 与 Guest 原始 id 的映射、原始 JobInfo 都存在宿主私有目录。
 */
object JobMirror {
    private const val DIR = "vt_jobs"
    private const val STUB_PREFIX = "io.vt.container.stub.StubJobService"

    class MirroredJob(
        val hostId: Int,
        val guestId: String,
        val serviceClass: String,
        val processName: String,
        val originalJobId: Int,
        val periodic: Boolean,
        val original: JobInfo?
    )

    fun schedule(
        context: Context,
        guestId: String,
        slot: Int,
        serviceClass: String,
        processName: String,
        original: JobInfo
    ): Int {
        val hostScheduler = context.getSystemService(JobScheduler::class.java)
            ?: return JobScheduler.RESULT_FAILURE
        val hostId = allocateId(context)
        val hostInfo = runCatching { buildHostInfo(context, hostId, slot, original) }
            .onFailure { XposedLog.log("JobMirror build failed: $it") }
            .getOrNull() ?: return JobScheduler.RESULT_FAILURE
        val result = runCatching { bypass { hostScheduler.schedule(hostInfo) } }
            .onFailure { XposedLog.log("JobMirror host schedule failed: $it") }
            .getOrDefault(JobScheduler.RESULT_FAILURE)
        if (result != JobScheduler.RESULT_SUCCESS) return result
        write(
            context,
            MirroredJob(
                hostId = hostId,
                guestId = guestId,
                serviceClass = serviceClass,
                processName = processName,
                originalJobId = original.id,
                periodic = original.isPeriodic,
                original = original
            )
        )
        val advanced = buildString {
            if (original.isPeriodic) append("periodic ")
            if (Build.VERSION.SDK_INT >= 31 && original.isExpedited) append("expedited ")
            val triggerCount = runCatching {
                original.triggerContentUris?.size ?: 0
            }.getOrDefault(0)
            if (triggerCount > 0) append("trigger=$triggerCount ")
        }
        XposedLog.log(
            "VTJOB schedule guest=$guestId job=${original.id} -> host=$hostId " +
                "slot=$slot ${advanced}${original.service?.className}"
        )
        return result
    }

    fun cancel(context: Context, guestId: String, originalJobId: Int): Boolean {
        val hostScheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        var found = false
        for (job in all(context)) {
            if (job.guestId != guestId || job.originalJobId != originalJobId) continue
            found = true
            runCatching { bypass { hostScheduler.cancel(job.hostId) } }
                .onFailure { XposedLog.log("JobMirror cancel failed: $it") }
            remove(context, job.hostId)
        }
        return found
    }

    fun cancelAll(context: Context, guestId: String) {
        val hostScheduler = context.getSystemService(JobScheduler::class.java) ?: return
        for (job in all(context)) {
            if (job.guestId != guestId) continue
            runCatching { bypass { hostScheduler.cancel(job.hostId) } }
                .onFailure { XposedLog.log("JobMirror cancelAll failed: $it") }
            remove(context, job.hostId)
            XposedLog.log("VTJOB cancel guest=$guestId host=${job.hostId}")
        }
    }

    fun pending(context: Context, guestId: String): List<JobInfo> {
        val alive = pendingHostIds(context)
        return all(context)
            .filter { it.guestId == guestId && (alive == null || it.hostId in alive) }
            .mapNotNull { it.original }
    }

    fun pendingJob(context: Context, guestId: String, originalJobId: Int): JobInfo? {
        val alive = pendingHostIds(context)
        return all(context)
            .firstOrNull {
                it.guestId == guestId && it.originalJobId == originalJobId &&
                    (alive == null || it.hostId in alive)
            }
            ?.original
    }

    fun lookup(context: Context, hostId: Int): MirroredJob? {
        val dir = jobDir(context, hostId)
        val metaFile = File(dir, "meta")
        if (!metaFile.isFile) return null
        val properties = Properties()
        runCatching { metaFile.inputStream().use { properties.load(it) } }
            .onFailure { XposedLog.log("JobMirror meta read failed: $it") }
            .getOrNull() ?: return null
        val guestId = properties.getProperty("guestId").orEmpty()
        val serviceClass = properties.getProperty("serviceClass").orEmpty()
        if (guestId.isBlank() || serviceClass.isBlank()) return null
        val info = File(dir, "info.bin")
            .takeIf { it.isFile }
            ?.let { runCatching { unmarshal(it.readBytes()) }.getOrNull() }
        return MirroredJob(
            hostId = hostId,
            guestId = guestId,
            serviceClass = serviceClass,
            processName = properties.getProperty("processName").orEmpty(),
            originalJobId = properties.getProperty("originalJobId", "0").toIntOrNull() ?: 0,
            periodic = properties.getProperty("periodic", "false").toBoolean(),
            original = info
        )
    }

    fun remove(context: Context, hostId: Int) {
        val dir = jobDir(context, hostId)
        if (dir.isDirectory) dir.deleteRecursively()
    }

    fun afterFinished(context: Context, hostId: Int, wantsReschedule: Boolean) {
        val job = lookup(context, hostId) ?: return
        if (!job.periodic && !wantsReschedule) remove(context, hostId)
    }

    private fun pendingHostIds(context: Context): Set<Int>? {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return null
        return runCatching {
            bypass { scheduler.allPendingJobs.map { it.id }.toSet() }
        }.getOrNull()
    }

    private fun buildHostInfo(
        context: Context,
        hostId: Int,
        slot: Int,
        original: JobInfo
    ): JobInfo {
        val builder = JobInfo.Builder(
            hostId,
            ComponentName(
                context.packageName,
                "$STUB_PREFIX${slot.coerceIn(0, io.vt.container.SlotConfig.MAX_SLOTS - 1)}"
            )
        )
        original.extras?.let { builder.setExtras(it) }
        val requiredNetwork = if (Build.VERSION.SDK_INT >= 31) original.requiredNetwork else null
        if (requiredNetwork != null) {
            runCatching { builder.setRequiredNetwork(requiredNetwork) }
        } else {
            builder.setRequiredNetworkType(original.networkType)
        }
        if (original.isRequireCharging) builder.setRequiresCharging(true)
        if (original.isRequireDeviceIdle) builder.setRequiresDeviceIdle(true)
        if (original.isRequireBatteryNotLow) builder.setRequiresBatteryNotLow(true)
        if (original.isRequireStorageNotLow) builder.setRequiresStorageNotLow(true)
        if (original.isPeriodic) {
            builder.setPeriodic(original.intervalMillis, original.flexMillis)
        } else {
            if (original.minLatencyMillis > 0) builder.setMinimumLatency(original.minLatencyMillis)
            if (original.maxExecutionDelayMillis > 0) {
                builder.setOverrideDeadline(original.maxExecutionDelayMillis)
            }
        }
        builder.setBackoffCriteria(original.initialBackoffMillis, original.backoffPolicy)
        if (original.isPersisted) builder.setPersisted(true)
        runCatching { if (original.isImportantWhileForeground) builder.setImportantWhileForeground(true) }
        runCatching { if (original.isPrefetch) builder.setPrefetch(true) }
        if (Build.VERSION.SDK_INT >= 31) {
            runCatching { if (original.isExpedited) builder.setExpedited(true) }
            runCatching { if (original.isUserInitiated) builder.setUserInitiated(true) }
            runCatching { builder.setPriority(original.priority) }
            runCatching { original.transientExtras?.let { builder.setTransientExtras(it) } }
            runCatching {
                val down = original.estimatedNetworkDownloadBytes
                val up = original.estimatedNetworkUploadBytes
                if (down > 0 || up > 0) builder.setEstimatedNetworkBytes(down, up)
            }
            runCatching { original.traceTag?.let { builder.setTraceTag(it) } }
        }
        runCatching {
            original.triggerContentUris?.forEach { builder.addTriggerContentUri(it) }
            if (original.triggerContentUpdateDelay > 0) {
                builder.setTriggerContentUpdateDelay(original.triggerContentUpdateDelay)
            }
            if (original.triggerContentMaxDelay > 0) {
                builder.setTriggerContentMaxDelay(original.triggerContentMaxDelay)
            }
        }
        return builder.build()
    }

    private fun write(context: Context, job: MirroredJob) {
        val dir = jobDir(context, job.hostId).apply { mkdirs() }
        val properties = Properties().apply {
            setProperty("guestId", job.guestId)
            setProperty("serviceClass", job.serviceClass)
            setProperty("processName", job.processName)
            setProperty("originalJobId", job.originalJobId.toString())
            setProperty("periodic", job.periodic.toString())
        }
        val temp = File(dir, "meta.tmp")
        FileOutputStream(temp).use { properties.store(it, null) }
        if (!temp.renameTo(File(dir, "meta"))) {
            temp.copyTo(File(dir, "meta"), overwrite = true)
            temp.delete()
        }
        job.original?.let { File(dir, "info.bin").writeBytes(marshal(it)) }
    }

    private fun all(context: Context): List<MirroredJob> {
        val root = root(context)
        return root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { it.name.toIntOrNull() }
            ?.mapNotNull { lookup(context, it) }
            .orEmpty()
    }

    private fun allocateId(context: Context): Int {
        val root = root(context)
        repeat(16) {
            val id = ThreadLocalRandom.current().nextInt(1, Int.MAX_VALUE)
            if (!File(root, id.toString()).exists()) return id
        }
        return (System.currentTimeMillis() and 0x7FFFFFFF).toInt().coerceAtLeast(1)
    }

    private fun root(context: Context): File = File(context.filesDir, DIR).apply { mkdirs() }

    private fun jobDir(context: Context, hostId: Int): File = File(root(context), hostId.toString())

    private fun marshal(info: JobInfo): ByteArray {
        val parcel = Parcel.obtain()
        return try {
            info.writeToParcel(parcel, 0)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    private fun unmarshal(bytes: ByteArray): JobInfo {
        val parcel = Parcel.obtain()
        return try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            JobInfo.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private inline fun <T> bypass(block: () -> T): T {
        Hooker.beginBypass()
        return try {
            block()
        } finally {
            Hooker.endBypass()
        }
    }
}