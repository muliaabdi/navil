package com.bandnav.android.service

import com.bandnav.android.model.GeoCoord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OffRouteDetectorTest {

    // Straight ~550 m North-South segment without intermediate vertices.
    private val straightSegment = listOf(
        GeoCoord(-6.9175, 107.6191),
        GeoCoord(-6.9125, 107.6191)
    )

    @Test
    fun `midpoint on long segment has near-zero perpendicular distance`() {
        val mid = GeoCoord(-6.9150, 107.6191)
        val dist = OffRouteDetector.distanceToPolylineMeters(mid, straightSegment)
        assertTrue("Expected < 1m on segment midpoint, got $dist", dist < 1.0)
    }

    @Test
    fun `point 65m east of segment is detected above 45m threshold`() {
        // ~0.0006 deg longitude at -6.91 deg latitude is ~66 m.
        val offEast = GeoCoord(-6.9150, 107.6197)
        val dist = OffRouteDetector.distanceToPolylineMeters(offEast, straightSegment)
        assertTrue("Expected > 60m, got $dist", dist in 60.0..75.0)
    }

    @Test
    fun `tracker requires two consecutive off-route fixes and respects accuracy and cooldown`() {
        val tracker = OffRouteTracker(
            thresholdMeters = 45.0,
            maxGpsAccuracyMeters = 40f,
            requiredStreak = 2,
            cooldownMs = 12_000L
        )
        val onRoute = GeoCoord(-6.9150, 107.6191)
        val offRoute = GeoCoord(-6.9150, 107.6198)

        // Poor GPS accuracy (> 40 m) must be ignored.
        assertFalse(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 55f, nowMs = 1_000L, isRerouting = false))

        // Single spike followed by on-route fix resets streak.
        assertFalse(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 10f, nowMs = 2_000L, isRerouting = false))
        assertFalse(tracker.shouldTriggerReroute(onRoute, straightSegment, accuracyMeters = 10f, nowMs = 3_000L, isRerouting = false))
        assertFalse(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 10f, nowMs = 4_000L, isRerouting = false))

        // Second consecutive off-route fix triggers reroute.
        assertTrue(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 10f, nowMs = 5_000L, isRerouting = false))

        // Suppressed during 12 s cooldown window even with two more off-route fixes.
        assertFalse(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 10f, nowMs = 8_000L, isRerouting = false))
        assertFalse(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 10f, nowMs = 10_000L, isRerouting = false))

        // Allowed again once cooldown (5_000 + 12_000 = 17_000) expires.
        assertTrue(tracker.shouldTriggerReroute(offRoute, straightSegment, accuracyMeters = 10f, nowMs = 17_500L, isRerouting = false))
    }
}
