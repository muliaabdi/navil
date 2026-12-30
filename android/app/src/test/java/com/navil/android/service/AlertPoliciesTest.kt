package com.navil.android.service

import com.navil.android.model.TurnManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertPoliciesTest {
    @Test
    fun voicePolicySpeaksApproachOnceAt200mThenImmediateOnceAt50m() {
        val policy = VoiceGuidancePolicy()
        assertNull(policy.resolveTurnPrompt(TurnManeuver.TURN_LEFT, 250.0, "Jalan Braga"))

        val approach = policy.resolveTurnPrompt(TurnManeuver.TURN_LEFT, 150.0, "Jalan Braga")
        assertEquals("In 150 meters, turn left onto Jalan Braga", approach)
        assertNull(policy.resolveTurnPrompt(TurnManeuver.TURN_LEFT, 120.0, "Jalan Braga"))

        val immediate = policy.resolveTurnPrompt(TurnManeuver.TURN_LEFT, 45.0, "Jalan Braga")
        assertEquals("Turn left now", immediate)
        assertNull(policy.resolveTurnPrompt(TurnManeuver.TURN_LEFT, 20.0, "Jalan Braga"))
    }

    @Test
    fun voicePolicySkipsStraightApproachAndSpeaksArriveOnce() {
        val policy = VoiceGuidancePolicy()
        assertNull(policy.resolveTurnPrompt(TurnManeuver.STRAIGHT, 180.0, "Jalan Dago"))
        assertEquals("Continue straight", policy.resolveTurnPrompt(TurnManeuver.STRAIGHT, 40.0, "Jalan Dago"))

        assertNull(policy.resolveTurnPrompt(TurnManeuver.ARRIVE, 60.0, "Home"))
        assertEquals("You have arrived", policy.resolveTurnPrompt(TurnManeuver.ARRIVE, 35.0, "Home"))
        assertNull(policy.resolveTurnPrompt(TurnManeuver.ARRIVE, 10.0, "Home"))
    }

    @Test
    fun voicePolicyEnforcesOffRouteCooldownAndReset() {
        val policy = VoiceGuidancePolicy()
        assertTrue(policy.shouldSpeakOffRoute(1_000L))
        assertFalse(policy.shouldSpeakOffRoute(10_000L))
        assertFalse(policy.shouldSpeakOffRoute(25_999L))
        assertTrue(policy.shouldSpeakOffRoute(26_000L))

        val prompt = policy.resolveTurnPrompt(TurnManeuver.TURN_RIGHT, 40.0, "Jalan Asia Afrika")
        assertEquals("Turn right now", prompt)
        assertNull(policy.resolveTurnPrompt(TurnManeuver.TURN_RIGHT, 35.0, "Jalan Asia Afrika"))

        policy.reset()
        assertTrue(policy.shouldSpeakOffRoute(26_500L))
        assertNotNull(policy.resolveTurnPrompt(TurnManeuver.TURN_RIGHT, 35.0, "Jalan Asia Afrika"))
    }

    @Test
    fun asciiFormatterStripsEmojisAccentsSmartQuotesAndMiddleDot() {
        val raw = "Belok \u2192 \u201CJalan Br\u00E1ga\u201D \u2018Caf\u00E9\u2019 \u00B7 2.4 km \uD83D\uDE97\nET\u00C0 \u2014 14:30"
        val clean = AsciiNotificationFormatter.toPureAscii(raw)
        assertTrue(clean.all { it == '\n' || it.code in 0x20..0x7E })
        assertEquals("Belok \"Jalan Braga\" 'Cafe' | 2.4 km\nETA - 14:30", clean)
    }

    @Test
    fun asciiFormatterFormatsDirectionTagsAndOffRouteCard() {
        val (leftTitle, leftBody) = AsciiNotificationFormatter.formatTurnCard(
            maneuver = TurnManeuver.TURN_LEFT,
            distanceText = "120 m",
            streetName = "Jalan Br\u00E1ga",
            hudStatus = "14:30 \u00B7 2.1 km",
            isOffRoute = false,
            offRouteMeters = 0
        )
        assertEquals("<<< TURN LEFT 120 m", leftTitle)
        assertEquals("Jalan Braga\n14:30 | 2.1 km", leftBody)

        val (offTitle, _) = AsciiNotificationFormatter.formatTurnCard(
            maneuver = TurnManeuver.STRAIGHT,
            distanceText = "50 m",
            streetName = "Jalan Dago",
            hudStatus = "Off route",
            isOffRoute = true,
            offRouteMeters = 45
        )
        assertEquals("[!] OFF ROUTE (45m)", offTitle)
        assertEquals(
            "<\\\\ SLIGHT LEFT",
            AsciiNotificationFormatter.formatTurnCard(TurnManeuver.SLIGHT_LEFT, "", "", "", false, 0).first
        )
        assertEquals(
            "//> SLIGHT RIGHT",
            AsciiNotificationFormatter.formatTurnCard(TurnManeuver.SLIGHT_RIGHT, "", "", "", false, 0).first
        )
        assertEquals(
            "[U] U-TURN",
            AsciiNotificationFormatter.formatTurnCard(TurnManeuver.U_TURN, "", "", "", false, 0).first
        )
        assertEquals(
            "[FIN] ARRIVE",
            AsciiNotificationFormatter.formatTurnCard(TurnManeuver.ARRIVE, "", "", "", false, 0).first
        )
        assertEquals(
            "^^^ STRAIGHT",
            AsciiNotificationFormatter.formatTurnCard(TurnManeuver.STRAIGHT, "", "", "", false, 0).first
        )
    }

    @Test
    fun universalNotifPolicyDeduplicatesMilestonesAndCooldownsOffRoute() {
        val policy = UniversalNotifPolicy()
        assertTrue(policy.shouldNotify(0L, TurnManeuver.TURN_LEFT, 400.0, "Jalan A", false))
        assertFalse(policy.shouldNotify(1_000L, TurnManeuver.TURN_LEFT, 350.0, "Jalan A", false))
        assertTrue(policy.shouldNotify(2_000L, TurnManeuver.TURN_LEFT, 190.0, "Jalan A", false))
        assertFalse(policy.shouldNotify(3_000L, TurnManeuver.TURN_LEFT, 150.0, "Jalan A", false))
        assertTrue(policy.shouldNotify(4_000L, TurnManeuver.TURN_LEFT, 45.0, "Jalan A", false))
        assertFalse(policy.shouldNotify(5_000L, TurnManeuver.TURN_LEFT, 20.0, "Jalan A", false))

        assertTrue(policy.shouldNotify(6_000L, TurnManeuver.TURN_RIGHT, 300.0, "Jalan B", false))
        assertTrue(policy.shouldNotify(7_000L, TurnManeuver.TURN_RIGHT, 300.0, "Jalan B", true))
        assertFalse(policy.shouldNotify(20_000L, TurnManeuver.TURN_RIGHT, 300.0, "Jalan B", true))
        assertTrue(policy.shouldNotify(32_000L, TurnManeuver.TURN_RIGHT, 300.0, "Jalan B", true))

        policy.reset()
        assertTrue(policy.shouldNotify(32_500L, TurnManeuver.TURN_RIGHT, 300.0, "Jalan B", false))
    }

    @Test
    fun universalNotifPolicyRefreshesSilentlyAndSkipsExactDuplicates() {
        val policy = UniversalNotifPolicy()
        assertEquals(
            UniversalNotifDecision(shouldPost = true, alert = true),
            policy.resolveUpdate(0L, TurnManeuver.TURN_LEFT, 400.0, "Jalan A", "400 m", "10 min", false)
        )
        // Exact duplicate skipped
        assertEquals(
            UniversalNotifDecision(shouldPost = false, alert = false),
            policy.resolveUpdate(1_000L, TurnManeuver.TURN_LEFT, 400.0, "  jalan   a ", "400 m", "10 min", false)
        )
        // Distance/ETA refresh posts silently
        assertEquals(
            UniversalNotifDecision(shouldPost = true, alert = false),
            policy.resolveUpdate(2_000L, TurnManeuver.TURN_LEFT, 350.0, "Jalan A", "350 m", "9 min", false)
        )
        // Same direction onto different street alerts again
        assertEquals(
            UniversalNotifDecision(shouldPost = true, alert = true),
            policy.resolveUpdate(3_000L, TurnManeuver.TURN_LEFT, 300.0, "Jalan B", "300 m", "8 min", false)
        )
    }
}
