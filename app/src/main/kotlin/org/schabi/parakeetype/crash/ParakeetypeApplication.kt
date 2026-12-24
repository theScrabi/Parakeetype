package org.schabi.parakeetype.crash

import android.app.Application
import org.schabi.parakeetype.settings.UpdateNotice
import kotlin.concurrent.thread

/** Installs the local [CrashReporter] in every process start (keyboard, service or settings). */
class ParakeetypeApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        CrashReporter.install(this)
        // Only `:app` uses the single-process DataStore; the backup agent's default process must not.
        val isAppProcess = getProcessName()?.endsWith(":app") == true
        thread(name = "crash-check", isDaemon = true) {
            CrashReporter.checkPreviousExit(this)
            if (isAppProcess) UpdateNotice.checkAndNotify(this)
        }
    }
}
