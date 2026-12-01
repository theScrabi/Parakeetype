package org.schabi.parakeetype

import android.app.ActivityManager
import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import org.schabi.parakeetype.inference.ModelAutostartReceiver

/**
 * Auto Backup agent (`android:fullBackupOnly="true"`): the default full backup / restore
 * implementation still applies `data_extraction_rules.xml` / `backup_rules.xml`, so only the
 * settings are backed up, exactly as without a custom agent.
 *
 * Android runs the agent in the app's **default** process and kills only that process
 * afterwards. Every other component lives in the `:app` process (see the manifest), so a
 * backup leaves the loaded model alone — nothing to do here for backups.
 *
 * A restore, however, rewrites the DataStore file underneath a `:app` process that may be
 * running with the old settings cached (and would write them back). [onRestoreFinished]
 * therefore kills that process and schedules [ModelAutostartReceiver.scheduleRestart], which
 * loads the model again with the restored settings (when enabled — checked when the alarm
 * fires). Runs with the base [android.app.Application], not `ParakeetypeApplication`.
 */
class ParakeetypeBackupAgent : BackupAgent() {

    override fun onRestoreFinished() {
        super.onRestoreFinished()
        val appProcess = "$packageName:app"
        getSystemService(ActivityManager::class.java)?.runningAppProcesses
            ?.firstOrNull { it.processName == appProcess }
            ?.let {
                Log.i(TAG, "Restore finished - restarting $appProcess to apply the restored settings")
                Process.killProcess(it.pid)
            }
        ModelAutostartReceiver.scheduleRestart(this)
    }

    // Key-value backup is never used (fullBackupOnly).
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) =
        Unit

    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit

    private companion object {
        const val TAG = "ParakeetypeBackupAgent"
    }
}
