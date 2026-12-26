package com.bandnav.android.service

import com.bandnav.android.BandConstants
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.RouteData
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Short buzz once at <= 50 m, then a long buzz on every stream tick at <= 30 m until the turn is
 * passed, paused while stopped. Arrival buzzes long only once, since the rider stays there.
 */
class TurnVibrationPolicy {
    private var shortKey: String? = null
    private var arrivalKey: String? = null

    /** Returns "long", "short", or "" for no vibration. */
    fun resolve(distanceMeters: Double, turnKey: String, speedKmh: Int, isArrival: Boolean = false): String {
        val cueMeters = distanceMeters - speedKmh / 3.6 * BandConstants.VIBRATE_LEAD_SECONDS
        // Far again under the same key means a new turn with an identical name.
        if (cueMeters > BandConstants.VIBRATE_REARM_METERS) reset()
        if (cueMeters <= BandConstants.VIBRATE_LONG_METERS) {
            shortKey = turnKey
            if (!isArrival) {
                // GPS drift reports 1-2 km/h while standing still.
                return if (speedKmh >= BandConstants.VIBRATE_REPEAT_MIN_SPEED_KMH) "long" else ""
            }
            if (arrivalKey == turnKey) return ""
            arrivalKey = turnKey
            return "long"
        }
        if (cueMeters <= BandConstants.VIBRATE_SHORT_METERS && shortKey != turnKey) {
            shortKey = turnKey
            return "short"
        }
        return ""
    }

    fun reset() {
        shortKey = null
        arrivalKey = null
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

    /** Returns true when an upload is due, and records these inputs as the last upload. */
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
        val due = prev == null ||
            lastRoute !== route ||
            lastManeuver != maneuver ||
            lastOrientation != orientation ||
            headingDelta >= BandConstants.MAP_REFRESH_HEADING_DEGREES ||
            metersBetween(prev, center) >= BandConstants.MAP_REFRESH_METERS ||
            nowMs - lastTimeMs >= BandConstants.MAP_REFRESH_INTERVAL_MS
        if (!due) return false

        lastCenter = center
        lastTimeMs = nowMs
        lastHeading = headingDegrees
        lastManeuver = maneuver
        lastRoute = route
        lastOrientation = orientation
        return true
    }

    fun reset() {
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
        val cosLat = cos(Math.toRadians(point.latitude))
        var bestIdx = 0
        var bestT = 0.0
        var minDist = Double.POSITIVE_INFINITY

        for (i in 0 until polyline.lastIndex) {
            val a = polyline[i]
            val b = polyline[i + 1]
            val ax = Math.toRadians(a.longitude - point.longitude) * cosLat * EARTH_RADIUS_M
            val ay = Math.toRadians(a.latitude - point.latitude) * EARTH_RADIUS_M
            val bx = Math.toRadians(b.longitude - point.longitude) * cosLat * EARTH_RADIUS_M
            val by = Math.toRadians(b.latitude - point.latitude) * EARTH_RADIUS_M
            val vx = bx - ax
            val vy = by - ay
            val lenSq = vx * vx + vy * vy
            val t = if (lenSq > 1e-6) (-(ax * vx + ay * vy) / lenSq).coerceIn(0.0, 1.0) else 0.0
            val dist = hypot(ax + t * vx, ay + t * vy)
            if (dist < minDist) {
                minDist = dist
                bestIdx = i
                bestT = t
            }
        }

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

private const val EARTH_RADIUS_M = 6_371_000.0

internal fun planarMetersBetween(a: GeoCoord, b: GeoCoord): Double {
    val radPerDeg = PI / 180.0
    val x = (b.longitude - a.longitude) * radPerDeg * cos((a.latitude + b.latitude) / 2.0 * radPerDeg)
    val y = (b.latitude - a.latitude) * radPerDeg
    return hypot(x, y) * EARTH_RADIUS_M
}

internal fun geoBearingDegrees(from: GeoCoord, to: GeoCoord): Float {
    val lat1 = Math.toRadians(from.latitude)
    val lat2 = Math.toRadians(to.latitude)
    val dLon = Math.toRadians(to.longitude - from.longitude)
    val y = sin(dLon) * cos(lat2)
    val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
    return ((Math.toDegrees(atan2(y, x)) + 360.0) % 360.0).toFloat()
}
