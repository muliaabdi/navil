package com.bandnav.android.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnVibrationPolicyTest {
    private val policy = TurnVibrationPolicy()

    @Test
    fun buzzesShortOnceThenLongRepeatedly() {
        assertEquals("", policy.resolve(65.0, "a", 20))
        assertEquals("short", policy.resolve(60.0, "a", 20))
        assertEquals("", policy.resolve(50.0, "a", 20))
        assertEquals("long", policy.resolve(40.0, "a", 20))
        assertEquals("long", policy.resolve(25.0, "a", 20))
        assertEquals("long", policy.resolve(12.0, "a", 20))
    }

    @Test
    fun fasterRidersAreCuedEarlier() {
        assertEquals("long", policy.resolve(60.0, "a", 60))
    }

    @Test
    fun repeatingBuzzPausesWhileStopped() {
        assertEquals("long", policy.resolve(25.0, "a", 20))
        assertEquals("", policy.resolve(25.0, "a", 0))
        assertEquals("", policy.resolve(25.0, "a", 2))
        assertEquals("long", policy.resolve(25.0, "a", 3))
    }

    @Test
    fun arrivalBuzzesLongOnlyOnce() {
        assertEquals("long", policy.resolve(20.0, "a", 20, isArrival = true))
        assertEquals("", policy.resolve(20.0, "a", 20, isArrival = true))
    }

    @Test
    fun sameNamedTurnFarAheadRearmsTheShortCue() {
        assertEquals("short", policy.resolve(55.0, "a", 20))
        assertEquals("", policy.resolve(200.0, "a", 20))
        assertEquals("short", policy.resolve(55.0, "a", 20))
    }

    @Test
    fun turnIsPassedWhenReachedOrReceding() {
        val detector = TurnPassDetector()
        val turn = Any()
        assertFalse(detector.isPassed(turn, 25.0))
        assertFalse(detector.isPassed(turn, 15.0))
        assertFalse(detector.isPassed(turn, 24.0))
        assertTrue(detector.isPassed(turn, 26.0))
        assertTrue(detector.isPassed(Any(), 9.0))
    }

    @Test
    fun recedingFarFromTheTurnDoesNotPassIt() {
        val detector = TurnPassDetector()
        val turn = Any()
        assertFalse(detector.isPassed(turn, 80.0))
        assertFalse(detector.isPassed(turn, 120.0))
    }
}
