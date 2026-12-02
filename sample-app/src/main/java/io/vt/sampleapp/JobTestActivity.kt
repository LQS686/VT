package io.vt.sampleapp

import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.util.Log
import android.widget.TextView

/** Debug fixture: schedules and cancels a JobScheduler job, then reports what the Guest sees. */
class JobTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).apply { textSize = 16f }
        setContentView(status)
        val scheduler = getSystemService(JobScheduler::class.java)
        val service = ComponentName(this, SampleJobService::class.java)
        val report = StringBuilder()

        val scheduleInfo = JobInfo.Builder(4242, service)
            .setExtras(PersistableBundle().apply { putString("token", "hello") })
            .setOverrideDeadline(1500)
            .build()
        val scheduled = scheduler.schedule(scheduleInfo)
        val pending = scheduler.getPendingJob(4242)
        report.append("schedule=$scheduled pending=${pending?.id}\n")

        val cancelInfo = JobInfo.Builder(4244, service)
            .setOverrideDeadline(3000)
            .build()
        val cancelScheduled = scheduler.schedule(cancelInfo)
        scheduler.cancel(4244)
        report.append(
            "cancelSchedule=$cancelScheduled pendingAfterCancel=" +
                "${scheduler.getPendingJob(4244)}\n"
        )
        report.append("all=${scheduler.allPendingJobs.map { it.id }}\n")
        val keepInfo = JobInfo.Builder(4245, service)
            .setMinimumLatency(600_000)
            .build()
        val keepScheduled = scheduler.schedule(keepInfo)
        report.append("keepSchedule=$keepScheduled keepPending=${scheduler.getPendingJob(4245)?.id}\n")
        val asyncInfo = JobInfo.Builder(4246, service)
            .setExtras(PersistableBundle().apply { putBoolean("async", true) })
            .setOverrideDeadline(1000)
            .build()
        val asyncScheduled = scheduler.schedule(asyncInfo)
        report.append("asyncSchedule=$asyncScheduled asyncPending=${scheduler.getPendingJob(4246)?.id}\n")
        val periodicInfo = JobInfo.Builder(4247, service)
            .setPeriodic(15 * 60 * 1000L)
            .build()
        val periodicScheduled = scheduler.schedule(periodicInfo)
        report.append(
            "periodicSchedule=$periodicScheduled periodicPending=" +
                "${scheduler.getPendingJob(4247)?.id}\n"
        )
        if (Build.VERSION.SDK_INT >= 31) {
            val advanced = JobInfo.Builder(4248, service)
                .setExtras(PersistableBundle().apply { putString("token", "advanced") })
                .setExpedited(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setEstimatedNetworkBytes(4096, 4096)
                .setTransientExtras(Bundle().apply { putString("transient", "x") })
                .build()
            val advancedScheduled = runCatching { scheduler.schedule(advanced) }.getOrElse { -1 }
            report.append(
                "advancedSchedule=$advancedScheduled advancedPending=" +
                    "${scheduler.getPendingJob(4248)?.id}\n"
            )
        }
        val trigger = JobInfo.Builder(4249, service)
            .addTriggerContentUri(
                JobInfo.TriggerContentUri(
                    Uri.parse("content://io.vt.sampleapp.provider/ping"), 0
                )
            )
            .setTriggerContentUpdateDelay(1000)
            .build()
        val triggerScheduled = runCatching { scheduler.schedule(trigger) }.getOrElse { -1 }
        report.append(
            "triggerSchedule=$triggerScheduled triggerPending=${scheduler.getPendingJob(4249)?.id}\n"
        )
        status.text = report.toString()
        Log.i(TAG, report.toString().replace('\n', ' '))
    }

    companion object {
        const val TAG = "VTSampleJob"
    }
}