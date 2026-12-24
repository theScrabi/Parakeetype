package org.schabi.parakeetype.settings

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.schabi.parakeetype.R
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.preferences.AppPreferences

private const val TAG = "UpdateNotice"
private const val CHANNEL_ID = "parakeetype_updates"
private const val NOTIFICATION_ID = 1003

/**
 * One-time notification after the update to v0.8.0: suggests switching to the Cohere model to
 * users who updated from an older version and still use another model. Tapping it opens the
 * model screen (deep link `parakeetype://settings/model`).
 *
 * The decision is made once — on the first `:app` start of this version — and stored in
 * [AppPreferences.cohereNoticeShown] whatever its outcome, so it never shows later or twice.
 */
object UpdateNotice {

    internal fun shouldNotify(
        isUpdate: Boolean,
        selected: ModelId,
        cohereAvailable: Boolean,
        alreadyShown: Boolean,
    ): Boolean = !alreadyShown && isUpdate && cohereAvailable && selected != ModelId.COHERE_NANO

    /** Blocking (DataStore I/O) — call it off the main thread, only in the `:app` process. */
    fun checkAndNotify(context: Context) {
        try {
            val prefs = AppPreferences(context.applicationContext)
            runBlocking {
                if (prefs.cohereNoticeShown.first()) return@runBlocking
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                val notify = shouldNotify(
                    isUpdate = info.firstInstallTime != info.lastUpdateTime,
                    selected = prefs.selectedModelId.first(),
                    cohereAvailable = ModelRegistry.available.any { it.id == ModelId.COHERE_NANO },
                    alreadyShown = false,
                )
                prefs.setCohereNoticeShown()
                if (notify) postNotification(context)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Update notice check failed", e)
        }
    }

    private fun postNotification(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.update_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.update_channel_desc) },
        )
        val text = context.getString(R.string.update_cohere_text)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("parakeetype://settings/model"))
            .setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.update_cohere_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .build()
        try {
            nm.notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "Posting update notification failed", e)
        }
    }
}
