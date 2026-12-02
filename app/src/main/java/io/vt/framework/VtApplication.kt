package io.vt.framework

import android.app.Application
import io.vt.container.GuestBootstrap
import io.vt.container.HostServices
import io.vt.container.SlotConfig

class VtApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val process = currentProcessName() ?: ""
        if (SlotConfig.slotFromProcessName(process) != null) {
            GuestBootstrap.bootstrap(this, process)
        } else {
            HostServices.bootstrap(this)
        }
    }

    private fun currentProcessName(): String? = try {
        Application.getProcessName()
    } catch (_: Throwable) {
        null
    }
}
