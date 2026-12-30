package com.navil.android.service

import com.navil.android.model.TurnManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GoogleMapsNotificationListenerTest {

    @Test
    fun parsesDistanceIndonesianAndEnglish() {
        assertEquals("150 m", GoogleMapsNotificationListener.parseDistance("Belok kanan dalam 150 m"))
        assertEquals("1.2 km", GoogleMapsNotificationListener.parseDistance("1,2 km menuju Jl. Braga"))
        assertEquals("500 m", GoogleMapsNotificationListener.parseDistance("Turn left in 500m"))
        assertNull(GoogleMapsNotificationListener.parseDistance("Menunggu GPS"))
    }

    @Test
    fun parsesManeuversIndonesianAndEnglish() {
        assertEquals(TurnManeuver.TURN_RIGHT, GoogleMapsNotificationListener.parseManeuver("Belok kanan ke Jl. Braga"))
        assertEquals(TurnManeuver.TURN_LEFT, GoogleMapsNotificationListener.parseManeuver("Turn left onto Main St"))
        assertEquals(TurnManeuver.SLIGHT_LEFT, GoogleMapsNotificationListener.parseManeuver("Agak kiri di simpang"))
        assertEquals(TurnManeuver.KEEP_RIGHT, GoogleMapsNotificationListener.parseManeuver("Keep right"))
        assertEquals(TurnManeuver.KEEP_LEFT, GoogleMapsNotificationListener.parseManeuver("Tetap di kiri"))
        assertEquals(TurnManeuver.SHARP_LEFT, GoogleMapsNotificationListener.parseManeuver("Sharp left"))
        assertEquals(TurnManeuver.SHARP_RIGHT, GoogleMapsNotificationListener.parseManeuver("Belok tajam ke kanan"))
        assertEquals(TurnManeuver.FORK_LEFT, GoogleMapsNotificationListener.parseManeuver("Fork left"))
        assertEquals(TurnManeuver.FORK_RIGHT, GoogleMapsNotificationListener.parseManeuver("Fork right"))
        assertEquals(TurnManeuver.ROUNDABOUT, GoogleMapsNotificationListener.parseManeuver("Enter roundabout"))
        assertEquals(TurnManeuver.U_TURN, GoogleMapsNotificationListener.parseManeuver("Putar balik"))
        assertEquals(TurnManeuver.ARRIVE, GoogleMapsNotificationListener.parseManeuver("Anda tiba di tujuan"))
        assertEquals(TurnManeuver.STRAIGHT, GoogleMapsNotificationListener.parseManeuver("Lurus terus 300 m"))
        assertEquals(TurnManeuver.SLIGHT_LEFT, GoogleMapsNotificationListener.parseManeuver("Bear left onto Exit 4"))
        assertEquals(TurnManeuver.SLIGHT_RIGHT, GoogleMapsNotificationListener.parseManeuver("Bear right"))
        assertEquals(TurnManeuver.STRAIGHT, GoogleMapsNotificationListener.parseManeuverOrNull("Continue straight"))
        assertEquals(TurnManeuver.STRAIGHT, GoogleMapsNotificationListener.parseManeuverOrNull("Merge onto I-90"))
        assertNull(GoogleMapsNotificationListener.parseManeuverOrNull("150 m"))
    }

    @Test
    fun parsesSubTextAndCleansRoadName() {
        assertEquals("10 min" to "4.5 km", GoogleMapsNotificationListener.parseSubText("10 min • 4.5 km"))
        assertEquals("12 min" to "6 km", GoogleMapsNotificationListener.parseSubText("12 min · 6 km"))
        assertEquals("10-12 min" to "4.5 km", GoogleMapsNotificationListener.parseSubText("10-12 min · 4.5 km"))
        assertEquals("10 min" to "4.5 km", GoogleMapsNotificationListener.parseSubText("10 min - 4.5 km"))
        assertEquals("8 min" to "", GoogleMapsNotificationListener.parseSubText("8 min"))
        assertEquals("" to "", GoogleMapsNotificationListener.parseSubText(""))

        assertEquals("Main St", GoogleMapsNotificationListener.cleanRoadName("Turn left onto Main St"))
        assertEquals("Jl. Braga", GoogleMapsNotificationListener.cleanRoadName("Belok kanan ke Jl. Braga"))
        assertEquals("Bandung", GoogleMapsNotificationListener.cleanRoadName("Menuju Bandung"))
        assertEquals("Main St", GoogleMapsNotificationListener.cleanRoadName("Toward Main St"))
        assertEquals("Main St", GoogleMapsNotificationListener.cleanRoadName("Towards Main St"))
    }
}
