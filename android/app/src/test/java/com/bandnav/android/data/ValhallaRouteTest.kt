package com.bandnav.android.data

import com.bandnav.android.model.TurnManeuver
import org.junit.Assert.assertEquals
import org.junit.Test

class ValhallaRouteTest {
    @Test
    fun decodesPolylineWithSixDecimals() {
        val points = ValhallaRoute.decodePolyline6("~p}yJ_yixjEvQ~W")

        assertEquals(2, points.size)
        assertEquals(-6.2088, points[0].latitude, 1e-9)
        assertEquals(106.8452, points[1].longitude, 1e-9)
    }

    @Test
    fun mapsManeuverTypes() {
        assertEquals(TurnManeuver.TURN_RIGHT, TurnManeuver.fromValhalla(10))
        assertEquals(TurnManeuver.TURN_LEFT, TurnManeuver.fromValhalla(15))
        assertEquals(TurnManeuver.SLIGHT_LEFT, TurnManeuver.fromValhalla(24))
        assertEquals(TurnManeuver.U_TURN, TurnManeuver.fromValhalla(13))
        assertEquals(TurnManeuver.ARRIVE, TurnManeuver.fromValhalla(4))
        assertEquals(TurnManeuver.STRAIGHT, TurnManeuver.fromValhalla(8))
    }
}
