package com.navil.android.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.navil.android.R

/**
 * Posts high-priority pure-ASCII notifications so legacy watches mirror turn
 * cues. Distance/ETA refreshes stay silent while new maneuvers/milestones buzz.
 */
class UniversalWatchNotifier(context: Context) {
    private val appContext = context.applicationContext
    private var hasActiveNotification = false

    fun post(title: String, body: String, alert: Boolean = true) {
        if (!canPostNotifications()) return
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureChannel(nm)
        // Clear before posting a new maneuver alert so watches re-buzz cleanly
        // even with setOnlyAlertOnce(true) keeping silent refreshes quiet.
        if (alert && hasActiveNotification) {
            runCatching { nm.cancel(NOTIFICATION_ID) }
        }
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setOnlyAlertOnce(true)
            .setSilent(!alert)
            .setAutoCancel(true)
            .build()
        runCatching {
            nm.notify(NOTIFICATION_ID, notification)
            hasActiveNotification = true
        }
    }

    fun cancel() {
        hasActiveNotification = false
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching {
            nm.cancel(NOTIFICATION_ID)
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Pure-ASCII turn notifications forwarded to legacy watches."
            enableVibration(true)
        }
        nm.createNotificationChannel(channel)
    }

    private fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    companion object {
        const val CHANNEL_ID = "navil_universal_watch"
        const val CHANNEL_NAME = "Universal Watch Alerts"
        const val NOTIFICATION_ID = 4102
    }
}
