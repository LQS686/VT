package io.vt.sampleapp

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.util.Log

class SampleJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val token = params.extras?.getString("token")
        val transient = if (Build.VERSION.SDK_INT >= 31) {
            params.transientExtras?.getString("transient")
        } else null
        Log.i(
            TAG,
            "onStartJob id=${params.jobId} token=$token async=${params.extras?.getBoolean("async")} " +
                "transient=$transient"
        )
        if (params.extras?.getBoolean("async") == true) {
            Handler(Looper.getMainLooper()).postDelayed({
                Log.i(TAG, "async finished id=${params.jobId}")
                jobFinished(params, false)
            }, 500)
            return true
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters): Boolean {
        Log.i(TAG, "onStopJob id=${params.jobId}")
        return false
    }

    companion object {
        const val TAG = "VTSampleJob"
    }
}