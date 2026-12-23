package com.bandnav.android.service

import com.bandnav.android.BandConstants
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.RouteData
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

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
    private fun metersBetween(a: GeoCoord, b: GeoCoord): Double {
        val radPerDeg = PI / 180.0
        val x = (b.longitude - a.longitude) * radPerDeg * cos((a.latitude + b.latitude) / 2 * radPerDeg)
        val y = (b.latitude - a.latitude) * radPerDeg
        return hypot(x, y) * 6_371_000.0
    }
}
