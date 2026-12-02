package io.vt.sampleapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log

class SampleRemoteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        Log.i(
            "VTSample",
            "remote static receiver pid=${Process.myPid()} action=${intent?.action}"
        )
    }
}
