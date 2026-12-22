package com.bandnav.android.service

import com.bandnav.android.model.TurnManeuver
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
        assertEquals(TurnManeuver.SLIGHT_RIGHT, GoogleMapsNotificationListener.parseManeuver("Keep right"))
        assertEquals(TurnManeuver.U_TURN, GoogleMapsNotificationListener.parseManeuver("Putar balik"))
        assertEquals(TurnManeuver.ARRIVE, GoogleMapsNotificationListener.parseManeuver("Anda tiba di tujuan"))
        assertEquals(TurnManeuver.STRAIGHT, GoogleMapsNotificationListener.parseManeuver("Lurus terus 300 m"))
    }
}
