package com.navil.android.service

import com.navil.android.model.GeoCoord
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DarkMapSyncPolicyTest {
    private val policy = DarkMapSyncPolicy()
    private val start = GeoCoord(-6.2088, 106.8456)

    private fun send(
        nowMs: Long = 1_000L,
        center: GeoCoord = start,
        heading: Float = 0f,
        maneuver: String = "STRAIGHT",
        orientation: String = "portrait"
    ) = policy.shouldSend(nowMs, center, heading, null, maneuver, orientation)

    @Before
    fun sendFirstFrame() {
        assertTrue(send())
    }

    @Test
    fun skipsWhenNothingMeaningfulChanged() {
        // 0.00003 deg of latitude is about 3.3 m (< 5 m), heading 9 deg (< 10 deg), elapsed 4999 ms (< 5000 ms).
        assertFalse(send(nowMs = 5_999L, heading = 9f, center = GeoCoord(-6.20883, 106.8456)))
    }

    @Test
    fun resendsAfterMoving5Meters() {
        // Suppressed inside the 1s min-gap cooldown, then sent once 1s has elapsed.
        assertFalse(send(nowMs = 1_999L, center = GeoCoord(-6.20886, 106.8456)))
        // 0.00006 deg of latitude is about 6.7 m (>= 5 m).
        assertTrue(send(nowMs = 2_000L, center = GeoCoord(-6.20886, 106.8456)))
    }

    @Test
    fun resendsOnHeadingChangeIncludingAcrossNorth() {
        assertFalse(send(nowMs = 1_999L, heading = 350f))
        assertFalse(send(nowMs = 2_000L, heading = 351f))
        assertTrue(send(nowMs = 2_000L, heading = 350f))
    }

    @Test
    fun resendsOnManeuverOrientationAndInterval() {
        // Maneuver and orientation changes bypass the 1s min-gap cooldown.
        assertTrue(send(nowMs = 1_100L, maneuver = "TURN_LEFT"))
        assertTrue(send(nowMs = 1_200L, maneuver = "TURN_LEFT", orientation = "landscape"))
        assertTrue(send(nowMs = 1_300L, maneuver = "TURN_LEFT", orientation = "landscape_right"))
        assertTrue(send(nowMs = 6_300L, maneuver = "TURN_LEFT", orientation = "landscape_right"))
    }

    @Test
    fun resetForcesAResend() {
        policy.reset()
        assertTrue(send())
    }
}
