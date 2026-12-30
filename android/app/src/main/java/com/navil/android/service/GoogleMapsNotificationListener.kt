package com.navil.android.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import com.navil.android.BandNavApplication
import com.navil.android.model.TurnManeuver
import java.util.Locale

data class ExternalNavState(
    val active: Boolean = false,
    val distance: String = "-- m",
    val maneuver: TurnManeuver = TurnManeuver.STRAIGHT,
    val roadName: String = "",
    val eta: String = "",
    val totalDistance: String = "",
    val rawText: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Reads live turn-by-turn navigation notifications from Google Maps (`com.google.android.apps.maps`)
 * and forwards parsed distance/maneuver data to BandNavApplication for streaming to Mi Band 9.
 */
class GoogleMapsNotificationListener : NotificationListenerService() {
    private val activeCalls = mutableMapOf<String, CallNotificationInfo>()
    private var activeNavigationKey: String? = null
    private var lastNavState: ExternalNavState? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        syncCurrentNavigation()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val app = application as? BandNavApplication ?: return
        val extras = sbn.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

        if (sbn.packageName != MAPS_PACKAGE) {
            if (!app.preferences.callSyncEnabled) return
            val info = CallNotificationParser.parsePosted(
                packageName = sbn.packageName,
                category = sbn.notification.category,
                title = title,
                text = text
            ) ?: return
            val key = sbn.key ?: "${sbn.packageName}:${sbn.id}"
            val prev = activeCalls[key]
            if (prev?.caller == info.caller && prev.app == info.app) return
            activeCalls[key] = info
            app.onCallAlert("ringing", info.caller, info.app)
            return
        }

        handleMapsNotification(sbn, app)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val app = application as? BandNavApplication ?: return
        if (sbn.packageName == MAPS_PACKAGE) {
            if (activeNavigationKey == null || sbn.key == activeNavigationKey) {
                syncCurrentNavigation()
            }
            return
        }
        val key = sbn.key ?: "${sbn.packageName}:${sbn.id}"
        val removed = activeCalls.remove(key) ?: return
        app.onCallAlert("end", removed.caller, removed.app)
    }

    private fun syncCurrentNavigation() {
        val app = application as? BandNavApplication ?: return
        if (!app.preferences.googleMapsBridge) {
            clearNavigation(app)
            return
        }
        val current = runCatching { activeNotifications }.getOrNull()
            ?.asSequence()
            ?.filter { it.packageName == MAPS_PACKAGE }
            ?.sortedByDescending { it.postTime }
            ?.firstNotNullOfOrNull { sbn -> parseActiveNavigation(sbn)?.let { sbn to it } }
        if (current == null) {
            clearNavigation(app)
        } else {
            applyNavigation(current.first, current.second, app)
        }
    }

    private fun handleMapsNotification(sbn: StatusBarNotification, app: BandNavApplication) {
        if (!app.preferences.googleMapsBridge) return
        val parsed = parseActiveNavigation(sbn) ?: return
        applyNavigation(sbn, parsed, app)
    }

    private fun applyNavigation(sbn: StatusBarNotification, parsed: ExternalNavState, app: BandNavApplication) {
        activeNavigationKey = sbn.key
        if (isSamePayload(lastNavState, parsed)) return

        lastNavState = parsed
        app.updateExternalNav(parsed)
    }

    private fun clearNavigation(app: BandNavApplication) {
        activeNavigationKey = null
        lastNavState = null
        app.updateExternalNav(ExternalNavState(active = false))
    }

    private fun parseActiveNavigation(sbn: StatusBarNotification): ExternalNavState? {
        val notification = sbn.notification
        val hasNavigationCategory = notification.category == Notification.CATEGORY_NAVIGATION
        if (!hasNavigationCategory && !sbn.isOngoing) return null
        return parseMapsNotification(sbn)
    }

    private fun parseMapsNotification(sbn: StatusBarNotification): ExternalNavState? {
        val extras = sbn.notification.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
        val primaryInfo = extras.getCharSequence("android.ongoingActivityNoti.primaryInfo")?.toString().orEmpty()
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.map { it.toString().replace('\u00A0', ' ').trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val primaryParts = listOf(title, primaryInfo, text, bigText, subText)
            .map { it.replace('\u00A0', ' ').trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val combined = (primaryParts + textLines).distinct().joinToString(" · ")
        if (combined.isBlank()) return null

        val distance = parseDistance(combined) ?: return null
        val primaryManeuver = parseManeuverOrNull(primaryParts.joinToString(" · "))
        val supplementalManeuver = if (textLines.isNotEmpty()) {
            parseManeuverOrNull(textLines.joinToString(" · "))
        } else {
            null
        }
        val maneuver = primaryManeuver ?: supplementalManeuver ?: TurnManeuver.STRAIGHT
        val (eta, totalDistance) = parseSubText(subText)
        val roadName = cleanRoadName(text.ifBlank { bigText })

        return ExternalNavState(
            active = true,
            distance = distance,
            maneuver = maneuver,
            roadName = roadName,
            eta = eta,
            totalDistance = totalDistance,
            rawText = combined,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun isSamePayload(prev: ExternalNavState?, curr: ExternalNavState): Boolean {
        if (prev == null) return false
        return prev.active == curr.active &&
            prev.distance == curr.distance &&
            prev.maneuver == curr.maneuver &&
            prev.roadName == curr.roadName &&
            prev.eta == curr.eta &&
            prev.totalDistance == curr.totalDistance &&
            prev.rawText == curr.rawText
    }

    companion object {
        const val MAPS_PACKAGE = "com.google.android.apps.maps"

        private val DISTANCE_REGEX = Regex(
            pattern = """(\d+(?:[.,]\d+)?)\s*(km|m|mi|ft)\b""",
            option = RegexOption.IGNORE_CASE
        )

        private val ROAD_PREFIX_REGEX = Regex(
            pattern = """(?i)^(?:turn.*?\bonto\s+|towards?\s+|continue.*?\bonto\s+|belok.*?\bke\s+|menuju\s+|lanjut.*?\bke\s+)"""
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

        internal fun parseSubText(subText: String): Pair<String, String> {
            val cleaned = subText.replace('\u00A0', ' ').trim()
            if (cleaned.isEmpty()) return "" to ""
            val parts = cleaned.split("·", "•", " - ").map { it.trim() }.filter { it.isNotEmpty() }
            return if (parts.size >= 2) {
                parts[0] to parts[1]
            } else {
                cleaned to ""
            }
        }

        internal fun cleanRoadName(text: String): String {
            return text.replace('\u00A0', ' ')
                .trim()
                .replace(ROAD_PREFIX_REGEX, "")
                .trim()
        }

        internal fun parseManeuver(text: String): TurnManeuver =
            parseManeuverOrNull(text) ?: TurnManeuver.STRAIGHT

        internal fun parseManeuverOrNull(text: String): TurnManeuver? {
            val lower = text.lowercase(Locale.US)
            return when {
                lower.contains("u-turn") || lower.contains("u turn") || lower.contains("putar balik") || lower.contains("balik arah") -> TurnManeuver.U_TURN
                lower.contains("arrive") || lower.contains("tiba") || lower.contains("sampai") || lower.contains("tujuan") -> TurnManeuver.ARRIVE
                lower.contains("roundabout") || lower.contains("rotary") || lower.contains("bundaran") -> TurnManeuver.ROUNDABOUT
                lower.contains("sharp left") || lower.contains("tajam kiri") || lower.contains("belok tajam ke kiri") -> TurnManeuver.SHARP_LEFT
                lower.contains("sharp right") || lower.contains("tajam kanan") || lower.contains("belok tajam ke kanan") -> TurnManeuver.SHARP_RIGHT
                lower.contains("fork left") || lower.contains("simpang kiri") -> TurnManeuver.FORK_LEFT
                lower.contains("fork right") || lower.contains("simpang kanan") -> TurnManeuver.FORK_RIGHT
                lower.contains("keep left") || lower.contains("tetap di kiri") -> TurnManeuver.KEEP_LEFT
                lower.contains("keep right") || lower.contains("tetap di kanan") -> TurnManeuver.KEEP_RIGHT
                lower.contains("slight left") || lower.contains("bear left") || lower.contains("agak kiri") || lower.contains("serong kiri") -> TurnManeuver.SLIGHT_LEFT
                lower.contains("slight right") || lower.contains("bear right") || lower.contains("agak kanan") || lower.contains("serong kanan") -> TurnManeuver.SLIGHT_RIGHT
                lower.contains("left") || lower.contains("kiri") -> TurnManeuver.TURN_LEFT
                lower.contains("right") || lower.contains("kanan") -> TurnManeuver.TURN_RIGHT
                lower.contains("straight") || lower.contains("toward") || lower.contains("continue") ||
                    lower.contains("head ") || lower.contains("merge") || lower.contains("lurus") -> TurnManeuver.STRAIGHT
                else -> null
            }
        }
    }
}
