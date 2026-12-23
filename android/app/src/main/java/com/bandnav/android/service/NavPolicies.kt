package com.bandnav.android.service

import com.bandnav.android.BandConstants
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.RouteData
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

/** Two-stage vibration cue: short buzz at <= 50 m, long buzz at <= 25 m, once per turn. */
class TurnVibrationPolicy {
    private var lastShortKey: String? = null
    private var lastLongKey: String? = null

    /** Returns "long", "short", or "" for no vibration. */
    fun resolve(distanceMeters: Double, turnKey: String): String {
        if (distanceMeters <= BandConstants.VIBRATE_LONG_METERS && lastLongKey != turnKey) {
            lastLongKey = turnKey
            lastShortKey = turnKey
            return "long"
        }
        if (distanceMeters <= BandConstants.VIBRATE_SHORT_METERS && lastShortKey != turnKey) {
            lastShortKey = turnKey
            return "short"
        }
        return ""
    }

    fun reset() {
        lastShortKey = null
        lastLongKey = null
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
