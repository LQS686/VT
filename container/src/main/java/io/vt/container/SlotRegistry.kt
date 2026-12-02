package io.vt.container

import android.content.Context
import java.io.File

/**
 * 跨进程槽位注册表。每槽一个文件，内容为 Guest id、Guest 进程名、pid、时间戳。
 * 进程存活用 /proc 校验；预留文件原子创建，避免多个 Guest 进程同时抢同一 :gN。
 */
object SlotRegistry {
    private const val DIR = "vt_slots"
    private const val RESERVE_STALE_MS = 60_000L

    class Entry(
        val guestId: String,
        val processName: String,
        val pid: Int,
        val timestamp: Long
    )

    fun findOrReserve(context: Context, guestId: String, targetProcess: String): Int? {
        val now = System.currentTimeMillis()
        // 先复用已有登记（避免先占空闲槽，导致同一 Guest 主进程被重复启动）。
        for (slot in 0 until SlotConfig.MAX_SLOTS) {
            val entry = read(context, slot) ?: continue
            if (!usable(entry, now)) continue
            if (entry.guestId == guestId && entry.processName == targetProcess) return slot
        }
        for (slot in 0 until SlotConfig.MAX_SLOTS) {
            val entry = read(context, slot)
            if (entry != null && usable(entry, now)) continue
            if (entry != null) release(context, slot)
            if (reserve(context, slot, guestId, targetProcess)) return slot
        }
        return null
    }

    fun register(context: Context, slot: Int, guestId: String, processName: String, pid: Int) {
        if (slot !in 0 until SlotConfig.MAX_SLOTS) return
        write(context, slot, Entry(guestId, processName, pid, System.currentTimeMillis()))
    }

    fun release(context: Context, slot: Int) {
        if (slot !in 0 until SlotConfig.MAX_SLOTS) return
        runCatching { slotFile(context, slot).delete() }
    }

    fun read(context: Context, slot: Int): Entry? {
        val file = slotFile(context, slot)
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.size < 4) return null
        return Entry(
            guestId = lines[0].trim(),
            processName = lines[1].trim(),
            pid = lines[2].trim().toIntOrNull() ?: 0,
            timestamp = lines[3].trim().toLongOrNull() ?: 0L
        )
    }

    fun isRunning(
        context: Context,
        slot: Int,
        guestId: String,
        processName: String
    ): Boolean {
        val entry = read(context, slot) ?: return false
        return entry.guestId == guestId && entry.processName == processName &&
            entry.pid > 0 && processAlive(entry.pid)
    }

    fun entries(context: Context): Map<Int, Entry> {
        val result = LinkedHashMap<Int, Entry>()
        for (slot in 0 until SlotConfig.MAX_SLOTS) {
            read(context, slot)?.let { result[slot] = it }
        }
        return result
    }

    /** 已有登记但 pid 已死（或预留超时）视为空闲；预留未开始的任务只看时间。 */
    private fun usable(entry: Entry, now: Long): Boolean {
        if (entry.pid > 0) return processAlive(entry.pid)
        return now - entry.timestamp <= RESERVE_STALE_MS
    }

    private fun reserve(context: Context, slot: Int, guestId: String, targetProcess: String): Boolean {
        val file = slotFile(context, slot)
        if (!runCatching { file.createNewFile() }.getOrDefault(false)) return false
        return runCatching {
            file.writeText("$guestId\n$targetProcess\n0\n${System.currentTimeMillis()}")
            true
        }.getOrDefault(false)
    }

    private fun write(context: Context, slot: Int, entry: Entry) {
        val file = slotFile(context, slot)
        val temp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            temp.writeText(
                "${entry.guestId}\n${entry.processName}\n${entry.pid}\n${entry.timestamp}"
            )
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }
    }

    private fun processAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val status = runCatching { File("/proc/$pid/status").readText() }.getOrNull() ?: return false
        val uid = status.lineSequence().firstOrNull { it.startsWith("Uid:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull() ?: return false
        return uid == android.os.Process.myUid()
    }

    private fun slotFile(context: Context, slot: Int): File =
        File(File(context.filesDir, DIR).apply { mkdirs() }, "$slot.slot")
}