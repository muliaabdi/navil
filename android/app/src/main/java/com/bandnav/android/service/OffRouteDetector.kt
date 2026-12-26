package com.bandnav.android.service

import com.bandnav.android.BandConstants
import com.bandnav.android.model.GeoCoord
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Pure geometry and debounce logic for detecting when a rider leaves the active route polyline.
 */
object OffRouteDetector {
    private const val EARTH_RADIUS_M = 6_371_000.0

    /**
     * Minimum perpendicular distance in meters from [point] to any segment of [polyline].
     */
    fun distanceToPolylineMeters(point: GeoCoord, polyline: List<GeoCoord>): Double {
        if (polyline.isEmpty()) return Double.POSITIVE_INFINITY
        if (polyline.size == 1) return planarDistanceMeters(point, polyline[0])

        val cosLat = cos(Math.toRadians(point.latitude))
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
            val t = if (lenSq > 1e-6) {
                (-(ax * vx + ay * vy) / lenSq).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            val cx = ax + t * vx
            val cy = ay + t * vy
            val dist = hypot(cx, cy)
            if (dist < minDist) {
                minDist = dist
            }
        }
        return minDist
    }

    private fun planarDistanceMeters(a: GeoCoord, b: GeoCoord): Double {
        val cosLat = cos(Math.toRadians((a.latitude + b.latitude) * 0.5))
        val dx = Math.toRadians(b.longitude - a.longitude) * cosLat * EARTH_RADIUS_M
        val dy = Math.toRadians(b.latitude - a.latitude) * EARTH_RADIUS_M
        return hypot(dx, dy)
    }
}

class OffRouteTracker(
    private val thresholdMeters: Double = BandConstants.OFF_ROUTE_ALERT_METERS,
    private val maxGpsAccuracyMeters: Float = 40f,
    private val requiredStreak: Int = 2,
    private val cooldownMs: Long = 12_000L
) {
    private var offRouteStreak: Int = 0
    private var lastRerouteMs: Long = 0L

    fun reset() {
        offRouteStreak = 0
    }

    fun resetAll() {
        offRouteStreak = 0
        lastRerouteMs = 0L
    }

    fun shouldTriggerReroute(
        point: GeoCoord,
        polyline: List<GeoCoord>,
        accuracyMeters: Float?,
        nowMs: Long,
        isRerouting: Boolean
    ): Boolean {
        if (isRerouting || polyline.size < 2) return false
        if (accuracyMeters != null && accuracyMeters > maxGpsAccuracyMeters) return false

        val dist = OffRouteDetector.distanceToPolylineMeters(point, polyline)
        if (dist <= thresholdMeters) {
            offRouteStreak = 0
            return false
        }

        offRouteStreak++
        if (offRouteStreak < requiredStreak) return false
        if (lastRerouteMs > 0L && (nowMs - lastRerouteMs) < cooldownMs) return false

        offRouteStreak = 0
        lastRerouteMs = nowMs
        return true
    }
}
