package com.navil.android.service

import com.navil.android.model.TurnManeuver
import java.text.Normalizer
import kotlin.math.roundToInt

/**
 * Deduplicates spoken turn prompts at 200 m (approach), 50 m (immediate),
 * 35 m (arrival), and off-route alerts with a 25 s cooldown.
 */
class VoiceGuidancePolicy {
    private var approachKey: String? = null
    private var immediateKey: String? = null
    private var arrivalKey: String? = null
    private var hasSpokenOffRoute = false
    private var lastOffRouteMs = 0L

    fun resolveTurnPrompt(
        maneuver: TurnManeuver,
        distanceMeters: Double,
        streetName: String
    ): String? {
        val turnKey = "${maneuver.name}_$streetName"
        if (maneuver == TurnManeuver.ARRIVE) {
            if (distanceMeters <= ARRIVE_THRESHOLD_M && arrivalKey != turnKey) {
                arrivalKey = turnKey
                return formatTurnPrompt(maneuver, distanceMeters, streetName)
            }
            return null
        }

        if (distanceMeters <= IMMEDIATE_THRESHOLD_M && immediateKey != turnKey) {
            immediateKey = turnKey
            approachKey = turnKey
            return formatTurnPrompt(maneuver, distanceMeters, streetName)
        }

        if (
            distanceMeters <= APPROACH_THRESHOLD_M &&
            maneuver != TurnManeuver.STRAIGHT &&
            approachKey != turnKey
        ) {
            approachKey = turnKey
            return formatTurnPrompt(maneuver, distanceMeters, streetName)
        }

        return null
    }

    fun shouldSpeakOffRoute(nowMs: Long): Boolean {
        if (!hasSpokenOffRoute || nowMs - lastOffRouteMs >= OFF_ROUTE_COOLDOWN_MS) {
            hasSpokenOffRoute = true
            lastOffRouteMs = nowMs
            return true
        }
        return false
    }

    fun formatTurnPrompt(
        maneuver: TurnManeuver,
        distanceMeters: Double,
        streetName: String
    ): String {
        if (maneuver == TurnManeuver.ARRIVE) return "You have arrived"
        val action = when (maneuver) {
            TurnManeuver.STRAIGHT -> "continue straight"
            TurnManeuver.TURN_LEFT -> "turn left"
            TurnManeuver.TURN_RIGHT -> "turn right"
            TurnManeuver.SLIGHT_LEFT -> "slight left"
            TurnManeuver.SLIGHT_RIGHT -> "slight right"
            TurnManeuver.SHARP_LEFT -> "sharp left"
            TurnManeuver.SHARP_RIGHT -> "sharp right"
            TurnManeuver.KEEP_LEFT -> "keep left"
            TurnManeuver.KEEP_RIGHT -> "keep right"
            TurnManeuver.FORK_LEFT -> "take the left fork"
            TurnManeuver.FORK_RIGHT -> "take the right fork"
            TurnManeuver.ROUNDABOUT -> "enter the roundabout"
            TurnManeuver.U_TURN -> "make a U-turn"
            TurnManeuver.ARRIVE -> "you have arrived"
        }
        if (distanceMeters <= IMMEDIATE_THRESHOLD_M) {
            val lead = action.replaceFirstChar { it.uppercaseChar() }
            return if (maneuver == TurnManeuver.STRAIGHT) lead else "$lead now"
        }
        val rounded = ((distanceMeters / 10.0).roundToInt() * 10).coerceAtLeast(10)
        val cleanStreet = streetName.trim()
        return if (cleanStreet.isNotEmpty()) {
            "In $rounded meters, $action onto $cleanStreet"
        } else {
            "In $rounded meters, $action"
        }
    }

    fun reset() {
        approachKey = null
        immediateKey = null
        arrivalKey = null
        hasSpokenOffRoute = false
        lastOffRouteMs = 0L
    }

    companion object {
        const val APPROACH_THRESHOLD_M = 200.0
        const val IMMEDIATE_THRESHOLD_M = 50.0
        const val ARRIVE_THRESHOLD_M = 35.0
        const val OFF_ROUTE_COOLDOWN_MS = 25_000L
    }
}

/**
 * Formats turn alerts strictly as printable ASCII (0x20..0x7E and newline) so
 * legacy watches never render missing-glyph '?' placeholders.
 */
object AsciiNotificationFormatter {
    fun toPureAscii(input: String): String {
        val replaced = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    '\u00B7', '\u2022', '\u2023' -> append(" | ")
                    '\u2018', '\u2019' -> append('\'')
                    '\u201C', '\u201D' -> append('"')
                    '\u2013', '\u2014' -> append('-')
                    '\u2026' -> append("...")
                    '\u00A0' -> append(' ')
                    else -> append(ch)
                }
            }
        }
        val decomposed = Normalizer.normalize(replaced, Normalizer.Form.NFD)
        val stripped = buildString(decomposed.length) {
            for (ch in decomposed) {
                if (ch == '\n' || ch.code in 0x20..0x7E) {
                    append(ch)
                }
            }
        }
        return stripped
            .split('\n')
            .joinToString("\n") { line -> line.replace(Regex(" {2,}"), " ").trim() }
            .trim()
    }

    fun formatTurnCard(
        maneuver: TurnManeuver,
        distanceText: String,
        streetName: String,
        hudStatus: String,
        isOffRoute: Boolean,
        offRouteMeters: Int
    ): Pair<String, String> {
        val rawTitle = if (isOffRoute) {
            "[!] OFF ROUTE (${offRouteMeters.coerceAtLeast(0)}m)"
        } else {
            val tag = when (maneuver) {
                TurnManeuver.TURN_LEFT -> "<<< TURN LEFT"
                TurnManeuver.TURN_RIGHT -> ">>> TURN RIGHT"
                TurnManeuver.SLIGHT_LEFT -> "<\\\\ SLIGHT LEFT"
                TurnManeuver.SLIGHT_RIGHT -> "//> SLIGHT RIGHT"
                TurnManeuver.SHARP_LEFT -> "<<< SHARP LEFT"
                TurnManeuver.SHARP_RIGHT -> ">>> SHARP RIGHT"
                TurnManeuver.KEEP_LEFT -> "<- KEEP LEFT"
                TurnManeuver.KEEP_RIGHT -> "-> KEEP RIGHT"
                TurnManeuver.FORK_LEFT -> "<Y FORK LEFT"
                TurnManeuver.FORK_RIGHT -> "Y> FORK RIGHT"
                TurnManeuver.ROUNDABOUT -> "[O] ROUNDABOUT"
                TurnManeuver.U_TURN -> "[U] U-TURN"
                TurnManeuver.ARRIVE -> "[FIN] ARRIVE"
                TurnManeuver.STRAIGHT -> "^^^ STRAIGHT"
            }
            if (distanceText.isNotBlank()) "$tag ${distanceText.trim()}" else tag
        }
        val bodyParts = buildList {
            if (streetName.isNotBlank()) add(streetName.trim())
            if (hudStatus.isNotBlank()) add(hudStatus.trim())
        }
        return toPureAscii(rawTitle) to toPureAscii(bodyParts.joinToString("\n"))
    }
}

/**
 * Deduplicates legacy watch notifications: alerts (vibrates) on start,
 * maneuver change (direction or normalized street), 200 m / 50 m milestones,
 * and off-route with a 25 s cooldown; refreshes distance/ETA changes silently.
 */
data class UniversalNotifDecision(
    val shouldPost: Boolean,
    val alert: Boolean
)

class UniversalNotifPolicy {
    private var lastTurnKey: String? = null
    private var lastPayloadKey: String? = null
    private var notified200m = false
    private var notified50m = false
    private var hasNotifiedOffRoute = false
    private var lastOffRouteMs = 0L

    fun shouldNotify(
        nowMs: Long,
        maneuver: TurnManeuver,
        distanceMeters: Double,
        streetName: String,
        isOffRoute: Boolean
    ): Boolean = resolveUpdate(
        nowMs = nowMs,
        maneuver = maneuver,
        distanceMeters = distanceMeters,
        streetName = streetName,
        distanceText = "",
        hudStatus = "",
        isOffRoute = isOffRoute
    ).alert

    fun resolveUpdate(
        nowMs: Long,
        maneuver: TurnManeuver,
        distanceMeters: Double,
        streetName: String,
        distanceText: String,
        hudStatus: String,
        isOffRoute: Boolean
    ): UniversalNotifDecision {
        val normalizedStreet = normalizeStreet(streetName)
        val payloadKey = "${maneuver.name}|$normalizedStreet|${distanceText.trim()}|${hudStatus.trim()}|$isOffRoute"

        if (isOffRoute) {
            if (!hasNotifiedOffRoute || nowMs - lastOffRouteMs >= OFF_ROUTE_COOLDOWN_MS) {
                hasNotifiedOffRoute = true
                lastOffRouteMs = nowMs
                lastPayloadKey = payloadKey
                return UniversalNotifDecision(shouldPost = true, alert = true)
            }
            return if (payloadKey != lastPayloadKey) {
                lastPayloadKey = payloadKey
                UniversalNotifDecision(shouldPost = true, alert = false)
            } else {
                UniversalNotifDecision(shouldPost = false, alert = false)
            }
        }

        val turnKey = "${maneuver.name}_$normalizedStreet"
        if (turnKey != lastTurnKey) {
            lastTurnKey = turnKey
            lastPayloadKey = payloadKey
            notified200m = distanceMeters <= VoiceGuidancePolicy.APPROACH_THRESHOLD_M
            notified50m = distanceMeters <= VoiceGuidancePolicy.IMMEDIATE_THRESHOLD_M
            return UniversalNotifDecision(shouldPost = true, alert = true)
        }
        if (distanceMeters <= VoiceGuidancePolicy.IMMEDIATE_THRESHOLD_M && !notified50m) {
            notified50m = true
            notified200m = true
            lastPayloadKey = payloadKey
            return UniversalNotifDecision(shouldPost = true, alert = true)
        }
        if (distanceMeters <= VoiceGuidancePolicy.APPROACH_THRESHOLD_M && !notified200m) {
            notified200m = true
            lastPayloadKey = payloadKey
            return UniversalNotifDecision(shouldPost = true, alert = true)
        }
        return if (payloadKey != lastPayloadKey) {
            lastPayloadKey = payloadKey
            UniversalNotifDecision(shouldPost = true, alert = false)
        } else {
            UniversalNotifDecision(shouldPost = false, alert = false)
        }
    }

    fun reset() {
        lastTurnKey = null
        lastPayloadKey = null
        notified200m = false
        notified50m = false
        hasNotifiedOffRoute = false
        lastOffRouteMs = 0L
    }

    private fun normalizeStreet(streetName: String): String =
        streetName.trim().lowercase().replace(Regex("\\s+"), " ")

    companion object {
        const val OFF_ROUTE_COOLDOWN_MS = 25_000L
    }
}
