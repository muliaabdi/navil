package com.bandnav.android.service

import org.junit.Assert.assertEquals
import org.junit.Test

class TurnVibrationPolicyTest {
    private val policy = TurnVibrationPolicy()

    @Test
    fun buzzesShortThenLongOncePerTurn() {
        assertEquals("", policy.resolve(51.0, "a"))
        assertEquals("short", policy.resolve(50.0, "a"))
        assertEquals("", policy.resolve(40.0, "a"))
        assertEquals("long", policy.resolve(25.0, "a"))
        assertEquals("", policy.resolve(10.0, "a"))
    }

    @Test
    fun jumpingStraightIntoLongRangeSkipsShortCue() {
        assertEquals("long", policy.resolve(20.0, "a"))
        assertEquals("", policy.resolve(30.0, "a"))
    }

    @Test
    fun newTurnAndResetRearmTheCue() {
        assertEquals("long", policy.resolve(20.0, "a"))
        assertEquals("long", policy.resolve(20.0, "b"))
        policy.reset()
        assertEquals("long", policy.resolve(20.0, "b"))
    }
}
