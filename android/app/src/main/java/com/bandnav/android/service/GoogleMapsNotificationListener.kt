package com.bandnav.android.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.bandnav.android.BandNavApplication
import com.bandnav.android.model.TurnManeuver
import java.util.Locale

data class ExternalNavState(
    val active: Boolean = false,
    val distance: String = "-- m",
    val maneuver: TurnManeuver = TurnManeuver.STRAIGHT,
    val rawText: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Reads live turn-by-turn navigation notifications from Google Maps (`com.google.android.apps.maps`)
 * and forwards parsed distance/maneuver data to BandNavApplication for streaming to Mi Band 9.
 */
class GoogleMapsNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MAPS_PACKAGE) return
        val app = application as? BandNavApplication ?: return
        if (!app.preferences.googleMapsBridge) return

        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val primaryInfo = extras.getCharSequence("android.ongoingActivityNoti.primaryInfo")?.toString().orEmpty()

        val combined = listOf(title, primaryInfo, text, bigText, subText)
            .map { it.replace('\u00A0', ' ').trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" · ")
        if (combined.isBlank()) return

        val distance = parseDistance(combined) ?: return
        val maneuver = parseManeuver(combined)
        app.updateExternalNav(
            ExternalNavState(
                active = true,
                distance = distance,
                maneuver = maneuver,
                rawText = combined,
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != MAPS_PACKAGE) return
        val app = application as? BandNavApplication ?: return
        app.updateExternalNav(ExternalNavState(active = false))
    }

    companion object {
        const val MAPS_PACKAGE = "com.google.android.apps.maps"

        private val DISTANCE_REGEX = Regex(
            pattern = """(\d+(?:[.,]\d+)?)\s*(km|m|mi|ft)\b""",
            option = RegexOption.IGNORE_CASE
        )

        fun isEnabled(context: Context): Boolean {
            return NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
        }

        fun openSettings(context: Context) {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }

        internal fun parseDistance(text: String): String? {
            val match = DISTANCE_REGEX.find(text) ?: return null
            val num = match.groupValues[1].replace(',', '.')
            val unit = match.groupValues[2].lowercase(Locale.US)
            return "$num $unit"
        }

        internal fun parseManeuver(text: String): TurnManeuver {
            val lower = text.lowercase(Locale.US)
            return when {
                lower.contains("u-turn") || lower.contains("u turn") || lower.contains("putar balik") || lower.contains("balik arah") -> TurnManeuver.U_TURN
                lower.contains("arrive") || lower.contains("tiba") || lower.contains("sampai") || lower.contains("tujuan") -> TurnManeuver.ARRIVE
                lower.contains("slight left") || lower.contains("agak kiri") || lower.contains("serong kiri") || lower.contains("keep left") || lower.contains("tetap di kiri") -> TurnManeuver.SLIGHT_LEFT
                lower.contains("slight right") || lower.contains("agak kanan") || lower.contains("serong kanan") || lower.contains("keep right") || lower.contains("tetap di kanan") -> TurnManeuver.SLIGHT_RIGHT
                lower.contains("left") || lower.contains("kiri") -> TurnManeuver.TURN_LEFT
                lower.contains("right") || lower.contains("kanan") -> TurnManeuver.TURN_RIGHT
                else -> TurnManeuver.STRAIGHT
            }
        }
    }
}
