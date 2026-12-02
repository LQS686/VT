package io.vt.samplemodule

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File

/**
 * 只读探针：验证模块硬编码真实数据路径时回落到容器镜像，
 * 以及非 shared_prefs 的宿主路径不会被读取。
 */
class PrefsProbe : IXposedHookLoadPackage {
    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "io.vt.sampleapp") return

        val mirrored = XSharedPreferences(
            File("/data/data/io.vt.samplemodule/shared_prefs/prefs_probe.xml")
        )
        mirrored.reload()
        XposedBridge.log(
            "VT-XSPFILE mirror value=${mirrored.getString("probe", "<missing>")} " +
                "file=${mirrored.file?.absolutePath}"
        )

        val blocked = XSharedPreferences(
            File("/data/user/0/io.vt.framework/files/logs/xposed.log")
        )
        blocked.reload()
        XposedBridge.log(
            "VT-XSPFILE blocked value=${blocked.getString("probe", "<missing>")} " +
                "file=${blocked.file?.absolutePath}"
        )
    }
}
