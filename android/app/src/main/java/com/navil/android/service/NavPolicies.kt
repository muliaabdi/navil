package com.navil.android.service

import com.navil.android.BandConstants
import com.navil.android.model.GeoCoord
import com.navil.android.model.RouteData
import com.navil.android.util.GeoMath
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Short buzz once at <= 50 m, then a long buzz once at <= 30 m (gated by minimum speed for
 * non-arrival turns), re-armed when receding past [BandConstants.VIBRATE_REARM_METERS] or resetting.
 */
class TurnVibrationPolicy {
    private var shortKey: String? = null
    private var longKey: String? = null
    private var arrivalKey: String? = null

    /** Returns "long", "double", "triple", "short", or "" for no vibration. */
    fun resolve(
        distanceMeters: Double,
        turnKey: String,
        speedKmh: Int,
        isArrival: Boolean = false,
        shortThresholdMeters: Double = BandConstants.VIBRATE_SHORT_METERS,
        longThresholdMeters: Double = BandConstants.VIBRATE_LONG_METERS,
        maneuver: String = "",
        directionalPatterns: Boolean = false
    ): String {
        val cueMeters = distanceMeters - speedKmh / 3.6 * BandConstants.VIBRATE_LEAD_SECONDS
        val rearmMeters = maxOf(BandConstants.VIBRATE_REARM_METERS, shortThresholdMeters + 30.0)
        // Far again under the same key means a new turn with an identical name.
        if (cueMeters > rearmMeters) reset()
        if (cueMeters <= longThresholdMeters) {
            shortKey = turnKey
            if (isArrival) {
                if (arrivalKey == turnKey) return ""
                arrivalKey = turnKey
                return "long"
            }
            if (longKey == turnKey) return ""
            // GPS drift reports 1-2 km/h while standing still.
            if (speedKmh < BandConstants.VIBRATE_REPEAT_MIN_SPEED_KMH) return ""
            longKey = turnKey
            return "long"
        }
        if (cueMeters <= shortThresholdMeters && shortKey != turnKey) {
            shortKey = turnKey
            if (!directionalPatterns) return "short"
            return when (maneuver) {
                "TURN_LEFT", "SLIGHT_LEFT" -> "double"
                "U_TURN" -> "triple"
                "TURN_RIGHT", "SLIGHT_RIGHT" -> "long"
                else -> "short"
            }
        }
        return ""
    }

    fun reset() {
        shortKey = null
        longKey = null
        arrivalKey = null
    }
}

/** Triggers overspeed vibration alerts with cooldown when speed exceeds the active limit. */
class OverspeedPolicy(private val cooldownMs: Long = BandConstants.OVERSPEED_COOLDOWN_MS) {
    private var lastAlertMs: Long = 0L

    fun isOverspeed(speedKmh: Int, limitKmh: Int): Boolean =
        limitKmh > 0 && speedKmh > limitKmh + BandConstants.OVERSPEED_TOLERANCE_KMH

    fun shouldBuzz(nowMs: Long, speedKmh: Int, limitKmh: Int): Boolean {
        if (!isOverspeed(speedKmh, limitKmh)) return false
        if (lastAlertMs > 0L && nowMs - lastAlertMs < cooldownMs) return false
        lastAlertMs = nowMs
        return true
    }

    fun reset() {
        lastAlertMs = 0L
    }
}

/**
 * Decides when a turn is behind the rider: either reached, or approached and now receding, so a
 * GPS track that misses the turn point cannot leave the instruction stuck.
 */
class TurnPassDetector {
    private var turn: Any? = null
    private var closestMeters = Double.MAX_VALUE

    fun isPassed(turnId: Any, distanceMeters: Double): Boolean {
        if (turn !== turnId) {
            turn = turnId
            closestMeters = Double.MAX_VALUE
        }
        closestMeters = minOf(closestMeters, distanceMeters)
        return distanceMeters < BandConstants.TURN_REACHED_METERS ||
            (closestMeters < BandConstants.TURN_NEARBY_METERS &&
                distanceMeters > closestMeters + BandConstants.TURN_PASSED_MARGIN_METERS)
    }
}

/** Decides when the dark segment map has to be rendered and uploaded again. */
class DarkMapSyncPolicy {
    private var lastCenter: GeoCoord? = null
    private var lastTimeMs = 0L
    private var lastHeading = 0f
    private var lastManeuver = ""
    private var lastRoute: RouteData? = null
    private var lastOrientation = ""
    private var forcePending = false

    /** Returns true when an upload is due, and records these inputs as the last upload. */
    @Synchronized
    fun shouldSend(
        nowMs: Long,
        center: GeoCoord,
        headingDegrees: Float,
        route: RouteData?,
        maneuver: String,
        orientation: String
    ): Boolean {
        val prev = lastCenter
        val headingDelta = abs(((headingDegrees - lastHeading + 540f) % 360f) - 180f)
        val elapsed = nowMs - lastTimeMs
        val cooldownOk = elapsed >= BandConstants.MAP_MIN_INTERVAL_MS
        val urgentAfterCooldown = lastRoute !== route || lastManeuver != maneuver || forcePending
        val due = prev == null ||
            lastOrientation != orientation ||
            (
                cooldownOk && (
                    urgentAfterCooldown ||
                        headingDelta >= BandConstants.MAP_REFRESH_HEADING_DEGREES ||
                        metersBetween(prev, center) >= BandConstants.MAP_REFRESH_METERS ||
                        elapsed >= BandConstants.MAP_REFRESH_INTERVAL_MS
                )
            )
        if (!due) return false

        forcePending = false
        lastCenter = center
        lastTimeMs = nowMs
        lastHeading = headingDegrees
        lastManeuver = maneuver
        lastRoute = route
        lastOrientation = orientation
        return true
    }

    /** Schedules a fresh frame once [BandConstants.MAP_MIN_INTERVAL_MS] has elapsed. */
    @Synchronized
    fun forceNext() {
        forcePending = true
    }

    /** Updates the post-upload timestamp so [BandConstants.MAP_MIN_INTERVAL_MS] paces from upload completion. */
    @Synchronized
    fun recordSent(
        nowMs: Long,
        center: GeoCoord,
        headingDegrees: Float,
        route: RouteData?,
        maneuver: String,
        orientation: String
    ) {
        lastTimeMs = nowMs
        lastCenter = center
        lastHeading = headingDegrees
        lastRoute = route
        lastManeuver = maneuver
        lastOrientation = orientation
    }

    @Synchronized
    fun reset() {
        forcePending = false
        lastCenter = null
        lastTimeMs = 0L
        lastHeading = 0f
        lastManeuver = ""
        lastRoute = null
        lastOrientation = ""
    }

    /** Equirectangular approximation, accurate enough at the tens-of-meters scale used here. */
    private fun metersBetween(a: GeoCoord, b: GeoCoord): Double = planarMetersBetween(a, b)
}

/**
 * Blanks the Mi Band 9 AMOLED on long straight stretches after [BandConstants.AUTO_SLEEP_GRACE_MS],
 * waking immediately at <= [BandConstants.AUTO_SLEEP_WAKE_TURN_METERS] or on any alert/maneuver change.
 */
class BandScreenSleepPolicy {
    private var lastWakeMs = 0L
    private var lastManeuverKey: String? = null

    fun shouldSleep(
        nowMs: Long,
        autoScreenOff: Boolean,
        distanceToTurnMeters: Double,
        maneuverKey: String,
        isArrival: Boolean = false,
        isOffRoute: Boolean = false,
        vibrateMode: String = ""
    ): Boolean {
        val maneuverChanged = maneuverKey != lastManeuverKey
        lastManeuverKey = maneuverKey
        if (
            !autoScreenOff ||
            isArrival ||
            isOffRoute ||
            vibrateMode.isNotEmpty() ||
            maneuverChanged ||
            distanceToTurnMeters <= BandConstants.AUTO_SLEEP_WAKE_TURN_METERS
        ) {
            lastWakeMs = nowMs
            return false
        }
        return nowMs - lastWakeMs >= BandConstants.AUTO_SLEEP_GRACE_MS
    }

    fun reset() {
        lastWakeMs = 0L
        lastManeuverKey = null
    }
}

/** Maps remaining turn distance to an integer 5..100 fill percentage per step. */
class TurnProgressPolicy {
    private var currentStepKey: String? = null
    private var initialDistanceMeters = MIN_STEP_DISTANCE_METERS

    fun resolve(stepKey: String, distanceMeters: Double): Int {
        val clamped = distanceMeters.coerceAtLeast(0.0)
        if (stepKey != currentStepKey) {
            currentStepKey = stepKey
            initialDistanceMeters = maxOf(clamped, MIN_STEP_DISTANCE_METERS)
        } else if (clamped > initialDistanceMeters) {
            initialDistanceMeters = clamped
        }
        val fraction = ((initialDistanceMeters - clamped) / initialDistanceMeters).coerceIn(0.0, 1.0)
        return (fraction * 100.0).roundToInt().coerceIn(5, 100)
    }

    fun reset() {
        currentStepKey = null
        initialDistanceMeters = MIN_STEP_DISTANCE_METERS
    }

    private companion object {
        const val MIN_STEP_DISTANCE_METERS = 60.0
    }
}

data class RouteProgressSnapshot(
    val remainingDistanceMeters: Double,
    val etaSeconds: Double,
    val segmentBearingDegrees: Float?
)

object RouteProgressProjector {
    fun project(route: RouteData, point: GeoCoord): RouteProgressSnapshot {
        val polyline = route.geometry
        if (polyline.isEmpty()) {
            return RouteProgressSnapshot(route.totalDistanceMeters, route.totalDurationSeconds, null)
        }
        if (polyline.size == 1) {
            val rem = planarMetersBetween(point, polyline[0])
            val ratio = if (route.totalDistanceMeters > 1.0) {
                (rem / route.totalDistanceMeters).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            return RouteProgressSnapshot(rem, route.totalDurationSeconds * ratio, null)
        }

        val segLengths = DoubleArray(polyline.lastIndex) { i ->
            planarMetersBetween(polyline[i], polyline[i + 1])
        }
        val polyTotal = segLengths.sum()
        val proj = GeoMath.closestSegment(point, polyline)
            ?: return RouteProgressSnapshot(route.totalDistanceMeters, route.totalDurationSeconds, null)
        val bestIdx = proj.segmentIndex
        val bestT = proj.t

        var remaining = (1.0 - bestT) * segLengths[bestIdx]
        for (k in (bestIdx + 1) until polyline.lastIndex) {
            remaining += segLengths[k]
        }
        val denom = if (polyTotal > 1.0) polyTotal else route.totalDistanceMeters
        val eta = if (denom > 1.0) {
            route.totalDurationSeconds * (remaining / denom).coerceIn(0.0, 1.0)
        } else {
            0.0
        }

        var bearing: Float? = null
        for (k in bestIdx until polyline.lastIndex) {
            if (segLengths[k] > 0.5) {
                bearing = geoBearingDegrees(polyline[k], polyline[k + 1])
                break
            }
        }
        return RouteProgressSnapshot(remaining, eta, bearing)
    }
}

internal fun planarMetersBetween(a: GeoCoord, b: GeoCoord): Double =
    GeoMath.planarMetersBetween(a, b)

internal fun geoBearingDegrees(from: GeoCoord, to: GeoCoord): Float =
    GeoMath.bearingDegrees(from, to).toFloat()
