package io.vt.container.stub

import android.app.Application
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import io.vt.container.job.JobMirror
import io.vt.container.runtime.GuestRuntime
import io.vt.container.runtime.GuestSession
import io.vt.container.runtime.JobStartResult
import io.vt.xposed.XposedLog

/**
 * Host-side JobService that runs a Guest's JobService in the same process slot.
 * JobScheduler starts it from the mirrored JobInfo created by JobMirror.
 */
abstract class BaseStubJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        if (params == null) return false
        // 这个 id 必须在 Guest id 映射注册前读取，否则会被 Guest 视图覆盖。
        val hostJobId = params.jobId
        val job = JobMirror.lookup(this, hostJobId)
        if (job == null) {
            XposedLog.log("VTJOB no mirror for host job=$hostJobId")
            return false
        }
        val stubIntent = Intent()
            .putExtra(GuestSession.EXTRA_GUEST_ID, job.guestId)
            .putExtra(GuestSession.EXTRA_GUEST_PROCESS, job.processName)
        val runtime = GuestRuntime.ensureSession(application, job.guestId, stubIntent)
        if (runtime == null) {
            XposedLog.log("VTJOB session failed guest=${job.guestId} host=$hostJobId")
            JobMirror.remove(this, hostJobId)
            return false
        }
        runtime.loadModulesOnce(null)
        runtime.ensureApplication()
        when (runtime.startGuestJobService(
            job.serviceClass, params, this, job.originalJobId, hostJobId
        )) {
            JobStartResult.FAILED -> {
                XposedLog.log("VTJOB guest start failed ${job.serviceClass} host=$hostJobId")
                JobMirror.remove(this, hostJobId)
                return false
            }
            JobStartResult.FINISHED -> {
                XposedLog.log("VTJOB finished synchronously host=$hostJobId")
                return false
            }
            JobStartResult.RUNNING -> {
                XposedLog.log(
                    "VTJOB start host=$hostJobId guest=${job.originalJobId} " +
                        "${job.serviceClass} process=${Application.getProcessName()}"
                )
                return true
            }
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        if (params == null) return false
        val runtime = GuestRuntime.session ?: return false
        val hostJobId = runtime.guestJobHostIdFor(params) ?: params.jobId
        val handled = runtime.stopGuestJobService(params)
        if (!handled) {
            JobMirror.afterFinished(this, hostJobId, false)
        }
        return handled
    }

    fun finishGuestJob(hostJobId: Int, params: JobParameters, wantsReschedule: Boolean) {
        JobMirror.afterFinished(this, hostJobId, wantsReschedule)
        runCatching { jobFinished(params, wantsReschedule) }
            .onFailure { XposedLog.log("VTJOB jobFinished failed: $it") }
    }
}

class StubJobService0 : BaseStubJobService()
class StubJobService1 : BaseStubJobService()
class StubJobService2 : BaseStubJobService()
class StubJobService3 : BaseStubJobService()