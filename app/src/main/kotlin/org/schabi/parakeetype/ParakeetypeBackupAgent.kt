package org.schabi.parakeetype

import android.app.backup.BackupAgent
import android.app.backup.BackupDataInput
import android.app.backup.BackupDataOutput
import android.app.backup.FullBackupDataOutput
import android.os.ParcelFileDescriptor
import org.schabi.parakeetype.inference.ModelAutostartReceiver

/**
 * Auto Backup agent (`android:fullBackupOnly="true"`): the default [onFullBackup] /
 * restore implementation still applies `data_extraction_rules.xml` / `backup_rules.xml`, so
 * only the settings are backed up, exactly as without a custom agent.
 *
 * The only addition: Android runs a full backup or restore in a restricted process and kills
 * it afterwards, which also ends the keep-loaded [org.schabi.parakeetype.inference.InferenceService]
 * and unloads the model. Both callbacks therefore schedule
 * [ModelAutostartReceiver.scheduleRestart], which starts the service again once the
 * backup is over (when the user has the feature enabled — checked when the alarm fires).
 * Runs with the base [android.app.Application], not `ParakeetypeApplication`.
 */
class ParakeetypeBackupAgent : BackupAgent() {

    override fun onFullBackup(data: FullBackupDataOutput) {
        try {
            super.onFullBackup(data)
        } finally {
            ModelAutostartReceiver.scheduleRestart(this)
        }
    }

    override fun onRestoreFinished() {
        super.onRestoreFinished()
        ModelAutostartReceiver.scheduleRestart(this)
    }

    // Key-value backup is never used (fullBackupOnly).
    override fun onBackup(oldState: ParcelFileDescriptor?, data: BackupDataOutput?, newState: ParcelFileDescriptor?) =
        Unit

    override fun onRestore(data: BackupDataInput?, appVersionCode: Int, newState: ParcelFileDescriptor?) = Unit
}
