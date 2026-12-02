package io.vt.container.stub

import android.app.Service
import android.content.Intent
import android.os.IBinder
import io.vt.container.runtime.GuestRuntime
import io.vt.container.runtime.GuestSession
import io.vt.xposed.XposedLog

/**
 * Starts a Guest subprocess for a static broadcast whose receiver lives in a process
 * that is not running yet, then re-delivers the broadcast after receivers register.
 */
abstract class BaseBroadcastRelayService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val guestId = intent?.getStringExtra(GuestSession.EXTRA_GUEST_ID)
        val original = intent?.getParcelableExtra<Intent>(GuestSession.EXTRA_GUEST_INTENT)
        if (guestId.isNullOrBlank() || original == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        val runtime = GuestRuntime.ensureSession(application, guestId, intent)
        if (runtime == null) {
            XposedLog.log("BroadcastRelay 无法初始化 GuestSession: $guestId")
            stopSelf()
            return START_NOT_STICKY
        }
        runtime.loadModulesOnce(null)
        runtime.ensureApplication()
        runtime.relayBroadcast(original)
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class BroadcastRelayService0 : BaseBroadcastRelayService()
class BroadcastRelayService1 : BaseBroadcastRelayService()
class BroadcastRelayService2 : BaseBroadcastRelayService()
class BroadcastRelayService3 : BaseBroadcastRelayService()
