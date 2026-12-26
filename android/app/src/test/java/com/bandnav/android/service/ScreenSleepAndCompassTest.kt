package com.bandnav.android.service

import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.formatHudStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenSleepAndCompassTest {

    @Test
    fun sleepPolicyWaitsForGracePeriodThenSleepsOnStraightRoad() {
        val policy = BandScreenSleepPolicy()
        assertFalse(policy.shouldSleep(nowMs = 1_000L, autoScreenOff = true, distanceToTurnMeters = 450.0, maneuverKey = "TURN_RIGHT_Braga"))
        assertFalse(policy.shouldSleep(nowMs = 10_999L, autoScreenOff = true, distanceToTurnMeters = 380.0, maneuverKey = "TURN_RIGHT_Braga"))
        assertTrue(policy.shouldSleep(nowMs = 11_000L, autoScreenOff = true, distanceToTurnMeters = 350.0, maneuverKey = "TURN_RIGHT_Braga"))
        assertTrue(policy.shouldSleep(nowMs = 16_000L, autoScreenOff = true, distanceToTurnMeters = 200.0, maneuverKey = "TURN_RIGHT_Braga"))
    }

    @Test
    fun sleepPolicyWakesAt120MetersAndHoldsGracePeriod() {
        val policy = BandScreenSleepPolicy()
        assertFalse(policy.shouldSleep(0L, true, 400.0, "TURN_LEFT_A"))
        assertTrue(policy.shouldSleep(10_000L, true, 250.0, "TURN_LEFT_A"))

        assertFalse(policy.shouldSleep(15_000L, true, 120.0, "TURN_LEFT_A"))
        // GPS bounce above 120 m must not immediately re-blank the screen.
        assertFalse(policy.shouldSleep(18_000L, true, 130.0, "TURN_LEFT_A"))
        assertTrue(policy.shouldSleep(25_000L, true, 130.0, "TURN_LEFT_A"))
    }

    @Test
    fun sleepPolicyWakesOnManeuverChangeOffRouteVibrationAndArrival() {
        val policy = BandScreenSleepPolicy()
        assertFalse(policy.shouldSleep(0L, true, 500.0, "TURN_LEFT_A"))
        assertTrue(policy.shouldSleep(10_000L, true, 400.0, "TURN_LEFT_A"))

        assertFalse(policy.shouldSleep(12_000L, true, 600.0, "TURN_RIGHT_B"))
        assertTrue(policy.shouldSleep(22_000L, true, 450.0, "TURN_RIGHT_B"))

        assertFalse(policy.shouldSleep(23_000L, true, 440.0, "TURN_RIGHT_B", isOffRoute = true))
        assertTrue(policy.shouldSleep(33_000L, true, 400.0, "TURN_RIGHT_B"))

        assertFalse(policy.shouldSleep(34_000L, true, 390.0, "TURN_RIGHT_B", vibrateMode = "short"))
        assertFalse(policy.shouldSleep(50_000L, true, 300.0, "ARRIVE_Dest", isArrival = true))
        assertFalse(policy.shouldSleep(65_000L, true, 250.0, "ARRIVE_Dest", isArrival = true))
    }

    @Test
    fun sleepPolicyNeverSleepsWhenSettingDisabledOrAfterReset() {
        val policy = BandScreenSleepPolicy()
        assertFalse(policy.shouldSleep(0L, false, 800.0, "STRAIGHT_A"))
        assertFalse(policy.shouldSleep(25_000L, false, 700.0, "STRAIGHT_A"))

        assertFalse(policy.shouldSleep(26_000L, true, 700.0, "STRAIGHT_A"))
        assertTrue(policy.shouldSleep(36_000L, true, 600.0, "STRAIGHT_A"))

        policy.reset()
        assertFalse(policy.shouldSleep(37_000L, true, 600.0, "STRAIGHT_A"))
    }

    @Test
    fun turnProgressPolicyClampsFloorAndTracksPerStep() {
        val policy = TurnProgressPolicy()
        assertEquals(5, policy.resolve("0_TURN_RIGHT_A", 300.0))
        assertEquals(50, policy.resolve("0_TURN_RIGHT_A", 150.0))
        assertEquals(90, policy.resolve("0_TURN_RIGHT_A", 30.0))
        assertEquals(100, policy.resolve("0_TURN_RIGHT_A", 0.0))

        // Short 30 m step uses the 60 m floor rather than jumping straight to 100%.
        assertEquals(50, policy.resolve("1_TURN_LEFT_B", 30.0))
        assertEquals(75, policy.resolve("1_TURN_LEFT_B", 15.0))
        assertEquals(100, policy.resolve("1_TURN_LEFT_B", 0.0))

        policy.reset()
        assertEquals(5, policy.resolve("1_TURN_LEFT_B", 200.0))
    }

    @Test
    fun compassMathSmoothsCleanlyAcrossNorthWraparound() {
        val cw = CompassMath.smoothAzimuthDegrees(currentDeg = 355f, targetDeg = 5f, alpha = 0.5f)
        assertEquals(0f, cw, 0.01f)

        val cwAlpha = CompassMath.smoothAzimuthDegrees(currentDeg = 355f, targetDeg = 5f, alpha = 0.18f)
        assertEquals(356.8f, cwAlpha, 0.01f)

        val ccw = CompassMath.smoothAzimuthDegrees(currentDeg = 5f, targetDeg = 355f, alpha = 0.18f)
        assertEquals(3.2f, ccw, 0.01f)

        assertEquals(10f, CompassMath.angularDeltaDegrees(355f, 5f), 0.01f)
        assertEquals(10f, CompassMath.angularDeltaDegrees(5f, 355f), 0.01f)
    }

    @Test
    fun formatHudStatusShowsArrivalTimeOrOffRoute() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val at1421 = (14 * 60 + 21) * 60_000L
        assertEquals("14:35 · 4.2 km", formatHudStatus(etaSeconds = 14 * 60.0, remainingMeters = 4_200.0, isOffRoute = false, offRouteMeters = 0, nowMillis = at1421, timeZone = utc))
        assertEquals("15:26 · 32.0 km", formatHudStatus(etaSeconds = 65 * 60.0, remainingMeters = 32_000.0, isOffRoute = false, offRouteMeters = 0, nowMillis = at1421, timeZone = utc))
        assertEquals("Off route · 60 m", formatHudStatus(etaSeconds = 300.0, remainingMeters = 900.0, isOffRoute = true, offRouteMeters = 60))
        assertEquals("", formatHudStatus(etaSeconds = 0.0, remainingMeters = 0.0, isOffRoute = false, offRouteMeters = 0))
    }

    @Test
    fun routeProgressProjectorComputesRemainingDistanceEtaAndBearing() {
        val a = GeoCoord(-6.2000, 106.8000)
        val b = GeoCoord(-6.1900, 106.8000)
        val mid = GeoCoord(-6.1950, 106.8000)
        val route = RouteData(
            destinationName = "North Point",
            geometry = listOf(a, b),
            steps = emptyList(),
            totalDistanceMeters = 1_112.0,
            totalDurationSeconds = 200.0
        )
        val snap = RouteProgressProjector.project(route, mid)
        assertEquals(556.0, snap.remainingDistanceMeters, 15.0)
        assertEquals(100.0, snap.etaSeconds, 2.0)
        assertEquals(0f, snap.segmentBearingDegrees ?: -1f, 1.0f)
    }
}
