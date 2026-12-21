package com.yvesds.vt5.features.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.yvesds.vt5.R
import com.yvesds.vt5.hoofd.HoofdActiviteit

/**
 * Beheert het notificatiekanaal en de heads-up melding na een geslaagde in-app GitHub-update.
 */
object AppUpdateNotificationHelper {
    private const val TAG = "AppUpdateNotification"
    const val CHANNEL_ID = "vt5_app_updates"
    const val NOTIFICATION_ID_APP_UPDATED = 5001
    private const val PENDING_INTENT_REQUEST_CODE = 5001

    fun buildLaunchMainIntent(context: Context): Intent {
        return Intent(context, HoofdActiviteit::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
    }

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.update_notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.update_notification_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun showAppUpdatedNotification(context: Context, versionDisplay: String): Boolean {
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            Log.i(TAG, "POST_NOTIFICATIONS niet verleend; post-update melding overgeslagen")
            return false
        }

        val notificationManager = NotificationManagerCompat.from(context)
        if (!notificationManager.areNotificationsEnabled()) {
            Log.i(TAG, "Meldingen uitgeschakeld door gebruiker; post-update melding overgeslagen")
            return false
        }

        ensureChannel(context)

        val pendingIntent = PendingIntent.getActivity(
            context,
            PENDING_INTENT_REQUEST_CODE,
            buildLaunchMainIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_action_refresh)
            .setContentTitle(context.getString(R.string.update_installed_notification_title))
            .setContentText(context.getString(R.string.update_installed_notification_body, versionDisplay))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        return try {
            notificationManager.notify(NOTIFICATION_ID_APP_UPDATED, notification)
            true
        } catch (se: SecurityException) {
            Log.w(TAG, "Kan post-update melding niet tonen: ${se.message}", se)
            false
        }
    }

    fun cancelAppUpdatedNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_APP_UPDATED)
        } catch (ex: Exception) {
            Log.w(TAG, "Opruimen post-update melding mislukt: ${ex.message}")
        }
    }
}
