package com.bandnav.android.service

import com.bandnav.android.model.GeoCoord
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
        assertFalse(send(nowMs = 12_999L, heading = 14f, center = GeoCoord(-6.2089, 106.8456)))
    }

    @Test
    fun resendsAfterMoving25Meters() {
        // 0.00025 deg of latitude is about 28 m.
        assertTrue(send(center = GeoCoord(-6.20905, 106.8456)))
    }

    @Test
    fun resendsOnHeadingChangeIncludingAcrossNorth() {
        assertFalse(send(heading = 350f))
        assertTrue(send(heading = 345f))
    }

    @Test
    fun resendsOnManeuverOrientationAndInterval() {
        assertTrue(send(maneuver = "TURN_LEFT"))
        assertTrue(send(maneuver = "TURN_LEFT", orientation = "landscape"))
        assertTrue(send(nowMs = 13_000L, maneuver = "TURN_LEFT", orientation = "landscape"))
    }

    @Test
    fun resetForcesAResend() {
        policy.reset()
        assertTrue(send())
    }
}
