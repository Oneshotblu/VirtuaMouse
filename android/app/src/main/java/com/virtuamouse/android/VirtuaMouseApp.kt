package com.virtuamouse.android

import android.app.Application

class VirtuaMouseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DiagLog.init(this)
        CrashReporter.install(this)
        // 1.0.20: the Quick launch order/hidden list is the PC's business again (it was kept here up to 1.0.19).
        QuickLaunchStore(java.io.File(filesDir, "quicklaunch")).purgeLayouts()
        DiagLog.log("app", "process started")
    }
}
