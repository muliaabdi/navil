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
        // 0.00008 deg of latitude is about 8.9 m (< 12 m), heading 11 deg (< 12 deg), elapsed 6999 ms (< 7000 ms).
        assertFalse(send(nowMs = 7_999L, heading = 11f, center = GeoCoord(-6.20888, 106.8456)))
    }

    @Test
    fun resendsAfterMoving12MetersPastCooldown() {
        // Suppressed inside the 1.8s min-gap cooldown, then sent once 1.8s has elapsed.
        // 0.00012 deg of latitude is about 13.3 m (>= 12 m).
        val moved = GeoCoord(-6.20892, 106.8456)
        assertFalse(send(nowMs = 2_799L, center = moved))
        assertTrue(send(nowMs = 2_800L, center = moved))
    }

    @Test
    fun resendsOnHeadingChangeIncludingAcrossNorth() {
        assertFalse(send(nowMs = 2_799L, heading = 348f))
        assertFalse(send(nowMs = 2_800L, heading = 349f))
        assertTrue(send(nowMs = 2_800L, heading = 348f))
    }

    @Test
    fun resendsImmediatelyOnOrientationAndRespectsCooldownOnManeuver() {
        // Maneuver change honors post-upload flash cooldown (1.8s) to prevent back-to-back burst frames.
        assertFalse(send(nowMs = 1_500L, maneuver = "TURN_LEFT"))
        assertTrue(send(nowMs = 2_800L, maneuver = "TURN_LEFT"))
        // Orientation changes still refresh immediately because existing map rotation no longer matches screen layout.
        assertTrue(send(nowMs = 2_900L, maneuver = "TURN_LEFT", orientation = "landscape"))
        assertTrue(send(nowMs = 3_000L, maneuver = "TURN_LEFT", orientation = "landscape_right"))
        assertTrue(send(nowMs = 10_000L, maneuver = "TURN_LEFT", orientation = "landscape_right"))
    }

    @Test
    fun resetForcesAResend() {
        policy.reset()
        assertTrue(send())
    }
}
