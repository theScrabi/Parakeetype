package org.schabi.parakeetype.inference

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.schabi.parakeetype.settings.model.ModelStorageManager
import org.schabi.parakeetype.settings.preferences.AppPreferences

private const val TAG = "ModelAutostart"

/** Delay between the end of a restore and the restart attempt (the `:app` process is killed meanwhile). */
private const val RESTART_DELAY_MS = 60_000L

/**
 * Starts [InferenceService] in its keep-loaded foreground mode — which loads the model — when
 * the process comes up without the user opening the keyboard or the app:
 *
 *  - [Intent.ACTION_BOOT_COMPLETED]: after a reboot.
 *  - [Intent.ACTION_MY_PACKAGE_REPLACED]: an app update killed the running service.
 *  - [ACTION_RESTART]: the alarm [scheduleRestart] sets after a restore
 *    ([org.schabi.parakeetype.ParakeetypeBackupAgent] kills the `:app` process so the restored
 *    settings take effect). Backups need no restart: the agent runs in the default process,
 *    which is the only one Android kills afterwards — the model stays loaded in `:app`.
 *
 * Only when [AppPreferences.keepModelLoaded] and [AppPreferences.loadModelOnStartup] are both on
 * and a model is installed. Boot and package-replaced broadcasts are exempt from Android's
 * background foreground-service start limits; on Android 15+ they may not start the
 * microphone type, so the service falls back to specialUse and upgrades the next time the
 * keyboard is shown ([InferenceService.InferenceBinder.ensureMicrophoneForeground]). The
 * alarm is not exempt: it only succeeds when Android allows the app background starts (e.g.
 * battery optimisation turned off); otherwise the start is refused and the model loads on the
 * next keyboard / app open as before.
 */
class ModelAutostartReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, ACTION_RESTART -> Unit
            else -> return
        }
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = AppPreferences(appContext)
                val enabled = prefs.keepModelLoaded.first() && prefs.loadModelOnStartup.first()
                val modelReady = ModelStorageManager.isModelReady(appContext, prefs.selectedModelId.first())
                Log.i(TAG, "${intent.action}: enabled=$enabled modelReady=$modelReady")
                if (enabled && modelReady) InferenceService.startKeepLoaded(appContext, backgroundStart = true)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_RESTART = "org.schabi.parakeetype.action.RESTART_KEEP_LOADED"

        /**
         * Sets an alarm that delivers [ACTION_RESTART] about a minute from now — after the
         * restore that calls this has ended. Inexact (exact alarms need a special
         * permission), but allowed while idle: restores may run while the device is idle.
         */
        fun scheduleRestart(context: Context) {
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
            val intent = Intent(context, ModelAutostartReceiver::class.java).setAction(ACTION_RESTART)
            val pendingIntent = PendingIntent.getBroadcast(
                context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + RESTART_DELAY_MS,
                pendingIntent,
            )
            Log.i(TAG, "Scheduled keep-loaded restart in ${RESTART_DELAY_MS / 1000} s")
        }
    }
}
