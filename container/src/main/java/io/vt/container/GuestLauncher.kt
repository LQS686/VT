package io.vt.container

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import io.vt.container.data.GuestRecord
import io.vt.container.data.GuestStore
import io.vt.container.data.LaunchOutcome
import io.vt.container.imports.GuestImporter
import io.vt.container.job.JobMirror
import io.vt.container.runtime.GuestSession
import io.vt.xposed.XposedLog

class GuestLauncher(
    private val context: Context,
    private val store: GuestStore
) {
    private val prefs = context.getSharedPreferences("vt_slots", Context.MODE_PRIVATE)

    fun launch(guest: GuestRecord, activityClass: String? = null): LaunchOutcome {
        val refreshed = runCatching {
            GuestImporter(context, store).refreshInstalledPaths(guest)
        }.getOrDefault(guest)
        // 用户从桌面再次进入时优先回到原任务，避免重复创建 Guest Activity/会话。
        if (activityClass == null && resumeExistingTask(refreshed)) {
            return LaunchOutcome.Success
        }
        val launcher = activityClass ?: refreshed.launcherActivity
            ?: return LaunchOutcome.Failure("该应用没有可启动的 Activity")
        val slot = acquireSlot(refreshed)
            ?: return LaunchOutcome.Failure("容器进程槽都在运行其他应用，请先停止一个应用或重启框架")
        val stub = "io.vt.container.stub.StubStandard$slot"
        val intent = Intent()
            .setClassName(context.packageName, stub)
            .putExtra(GuestSession.EXTRA_GUEST_ID, refreshed.id)
            .putExtra(GuestSession.EXTRA_GUEST_CLASS, launcher)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            XposedLog.log("启动 ${refreshed.label} -> slot=$slot ($launcher)")
            LaunchOutcome.Success
        } catch (t: Throwable) {
            XposedLog.log("启动失败: $t")
            XposedLog.log(t)
            LaunchOutcome.Failure(t.message ?: "启动失败")
        }
    }

    private fun resumeExistingTask(guest: GuestRecord): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val task = runCatching {
            manager.appTasks.firstOrNull {
                it.taskInfo?.baseIntent?.getStringExtra(GuestSession.EXTRA_GUEST_ID) == guest.id
            }
        }.getOrNull() ?: return false
        val info = runCatching { task.taskInfo }.getOrNull() ?: return false
        // Guest 内 Activity 全部退出后任务会变成空壳（sz=0）。此时 moveTaskToFront 在
        // MIUI 上会被后台启动限制静默忽略，调用方却以为恢复成功，界面完全不动。
        if (info.numActivities <= 0 || info.topActivity == null) {
            runCatching { task.finishAndRemoveTask() }
            return false
        }
        if (guestProcesses(guest).isEmpty()) return false
        return runCatching {
            manager.moveTaskToFront(info.taskId, 0)
            XposedLog.log("恢复 Guest 任务: task=${info.taskId} ${guest.label}")
            true
        }.getOrDefault(false)
    }

    fun stop(guest: GuestRecord) {
        finishGuestTasks(guest)
        // 与真机 force-stop 语义一致：停止 Guest 时一并取消它镜像到宿主的 JobScheduler 任务，
        // 否则被取消的 Guest 会被后台任务重新拉起。
        JobMirror.cancelAll(context, guest.id)
        val slotsBefore = SlotRegistry.entries(context)
        val running = runningProcessNames()
        for (slot in 0 until SlotConfig.MAX_SLOTS) {
            val key = "slot_$slot"
            val assigned = prefs.getString(key, null)
            if (assigned != null && assigned != guest.id) continue
            val trackedPid = prefs.getInt("slot_${slot}_pid", 0)
            val alive = slotAlive(slot, assigned, running)
            if (!alive && assigned != guest.id && trackedPid <= 0) continue
            // Best-effort cleanup (foreground notifications) before the process is killed.
            val receiver = "io.vt.container.runtime.ControlReceiver$slot"
            val intent = Intent(io.vt.container.runtime.ACTION_STOP_GUEST)
                .setClassName(context.packageName, receiver)
                .putExtra(io.vt.container.runtime.EXTRA_STOP_GUEST_ID, guest.id)
            runCatching { context.sendBroadcast(intent) }
            // cmdline 被改成 Guest 包名时 AMS 仍可能按 :gN 保留进程；按登记 PID 兜底。
            if (assigned == guest.id && trackedPid > 0) {
                killSlotProcess(trackedPid)
            }
        }

        // The guest renames its process to the target package, so AMS may no longer route
        // broadcasts to :gN components. Kill by PID instead; manager and guest share UID.
        var last = emptyList<Pair<Int, String>>()
        repeat(3) {
            val pids = guestProcesses(guest)
            if (pids.isEmpty()) return@repeat
            last = pids
            for ((pid, name) in pids) {
                runCatching { android.os.Process.killProcess(pid) }
                XposedLog.log("kill guest pid=$pid name=$name")
            }
            val deadline = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < deadline && guestProcesses(guest).isNotEmpty()) {
                Thread.sleep(100)
            }
        }
        val remaining = guestProcesses(guest)
        for (slot in 0 until SlotConfig.MAX_SLOTS) {
            val assigned = prefs.getString("slot_$slot", null)
            val liveProcess = slotsBefore[slot]?.processName
            val belongs = assigned == guest.id || liveProcess == guest.id ||
                liveProcess?.startsWith("${guest.id}:") == true
            if (!belongs) continue
            val pid = prefs.getInt("slot_${slot}_pid", 0)
            val alive = processAlive(pid)
            if (!alive && remaining.isEmpty()) {
                SlotRegistry.release(context, slot)
                prefs.edit()
                    .remove("slot_$slot")
                    .remove("slot_${slot}_process")
                    .remove("slot_${slot}_pid")
                    .apply()
            } else {
                XposedLog.log(
                    "slot_$slot retained for ${guest.label}: pid=$pid alive=$alive " +
                        "remaining=${remaining.size}"
                )
            }
        }
        XposedLog.log(
            "停止 ${guest.label}: " +
                if (remaining.isEmpty()) "已退出" else "仍有进程 ${last.joinToString { it.second }}"
        )
    }

    private fun killSlotProcess(pid: Int): Boolean {
        if (pid <= 0 || pid == android.os.Process.myPid()) return false
        val status = runCatching { java.io.File("/proc/$pid/status").readText() }
            .getOrNull() ?: return false
        val uid = status.lineSequence().firstOrNull { it.startsWith("Uid:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull() ?: return false
        if (uid != android.os.Process.myUid()) return false
        val cmd = runCatching {
            java.io.File("/proc/$pid/cmdline").readText().trim('\u0000', ' ', '\n')
        }.getOrNull().orEmpty()
        if (cmd == context.packageName) {
            XposedLog.log("skip killing host main pid=$pid")
            return false
        }
        val killed = runCatching { android.os.Process.killProcess(pid) }.isSuccess
        XposedLog.log("kill slot pid=$pid cmd=$cmd killed=$killed")
        return killed
    }

    private fun processAlive(pid: Int): Boolean {
        if (pid <= 0) return false
        val status = runCatching { java.io.File("/proc/$pid/status").readText() }
            .getOrNull() ?: return false
        val uid = status.lineSequence().firstOrNull { it.startsWith("Uid:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull() ?: return false
        return uid == android.os.Process.myUid()
    }

    /** Batch query used by the container page to show running badges. */
    fun runningGuestIds(guests: List<GuestRecord>): Set<String> {
        val entries = runningProcessEntries(guests)
        return guests.filter { guest ->
            entries.any { belongsToGuest(guest, it.second) }
        }.map { it.id }.toSet()
    }

    // 主进程/子进程都已把 cmdline 改成 Guest 包名；优先 ActivityManager，必要时读 /proc。
    private fun guestProcesses(guest: GuestRecord): List<Pair<Int, String>> =
        runningProcessEntries(listOf(guest)).filter { belongsToGuest(guest, it.second) }

    private fun belongsToGuest(guest: GuestRecord, processName: String): Boolean {
        if (processName == guest.id || processName.startsWith("${guest.id}:")) return true
        val slot = SlotConfig.slotFromProcessName(processName) ?: return false
        return prefs.getString("slot_$slot", null) == guest.id
    }

    private fun runningProcessEntries(guests: Collection<GuestRecord>): List<Pair<Int, String>> {
        val myUid = android.os.Process.myUid()
        val found = LinkedHashMap<Int, String>()
        fun relevant(processName: String): Boolean =
            processName == context.packageName || processName.startsWith("${context.packageName}:") ||
                guests.any { processName == it.id || processName.startsWith("${it.id}:") }

        runCatching {
            context.getSystemService(ActivityManager::class.java)
                ?.getRunningAppProcesses()
                ?.forEach { info ->
                    if (info.uid == myUid && relevant(info.processName)) {
                        found[info.pid] = info.processName
                    }
                }
        }
        runCatching {
            java.io.File("/proc").listFiles()?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (found.containsKey(pid)) return@forEach
                val cmd = runCatching {
                    java.io.File(dir, "cmdline").readText().trim('\u0000', ' ', '\n')
                }.getOrNull().orEmpty()
                if (cmd.isBlank() || !relevant(cmd)) return@forEach
                val status = runCatching {
                    java.io.File(dir, "status").readText()
                }.getOrNull().orEmpty()
                val uid = status.lineSequence().firstOrNull { it.startsWith("Uid:") }
                    ?.split(Regex("\\s+"))?.getOrNull(1)?.toIntOrNull()
                if (uid == myUid) found[pid] = cmd
            }
        }
        // main process first, then subprocesses
        return found.entries.sortedBy { it.value.length }.map { it.key to it.value }
    }

    // Guest 进程会把 cmdline/进程名改成目标应用名，因此不能只按 :gN 判断槽位存活；
    // 还要看该槽位登记的 Guest 主进程及其 :subprocess 是否仍在运行。
    private fun slotAlive(slot: Int, assigned: String?, running: Set<String>): Boolean {
        if (running.contains("${context.packageName}:g$slot")) return true
        if (assigned == null) return false
        return running.any { it == assigned || it.startsWith("$assigned:") }
    }

    private fun finishGuestTasks(guest: GuestRecord) {
        try {
            val activityManager = context.getSystemService(ActivityManager::class.java)
            for (task in activityManager.appTasks) {
                val base = task.taskInfo?.baseIntent ?: continue
                if (base.getStringExtra(GuestSession.EXTRA_GUEST_ID) != guest.id) continue
                XposedLog.log("移除 Guest 任务: task=${task.taskInfo.taskId}")
                task.finishAndRemoveTask()
            }
        } catch (t: Throwable) {
            XposedLog.log("移除 Guest 任务失败")
            XposedLog.log(t)
        }
    }

    private fun acquireSlot(guest: GuestRecord): Int? {
        val slot = SlotRegistry.findOrReserve(context, guest.id, guest.sourcePackage)
            ?: return null
        prefs.edit()
            .putString("slot_$slot", guest.id)
            .putString("slot_${slot}_process", guest.sourcePackage)
            .apply()
        return slot
    }

    private fun runningProcessNames(): Set<String> {
        return try {
            val manager = context.getSystemService(ActivityManager::class.java)
            manager.getRunningAppProcesses()?.map { it.processName }?.toSet() ?: emptySet()
        } catch (_: Throwable) {
            emptySet()
        }
    }
}
