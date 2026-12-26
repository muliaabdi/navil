package com.bandnav.android.data

import kotlinx.coroutines.runBlocking
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.TravelMode
import com.bandnav.android.model.TurnManeuver
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import kotlin.math.roundToInt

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

    @Test
    fun buildsMotorNoTollPostRequest() {
        val origin = GeoCoord(-6.2088, 106.8456)
        val dest = GeoCoord(-6.1754, 106.8272)
        val root = JSONObject(
            ValhallaRoute.buildRequestJson(origin, dest, TravelMode.MOTOR, avoidTolls = false)
        )

        assertEquals("motor_scooter", root.getString("costing"))
        assertEquals("kilometers", root.getJSONObject("directions_options").getString("units"))

        val opts = root.getJSONObject("costing_options").getJSONObject("motor_scooter")
        assertEquals(0.0, opts.getDouble("use_tolls"), 1e-9)
        assertEquals(0.0, opts.getDouble("use_highways"), 1e-9)
        assertEquals(0.7, opts.getDouble("use_primary"), 1e-9)
        assertEquals(70, opts.getInt("top_speed"))
    }

    @Test
    fun buildsCarRequestWithAndWithoutAvoidTolls() {
        val origin = GeoCoord(-6.2088, 106.8456)
        val dest = GeoCoord(-6.1754, 106.8272)

        val defaultCar = JSONObject(
            ValhallaRoute.buildRequestJson(origin, dest, TravelMode.CAR, avoidTolls = false)
        )
        assertEquals("auto", defaultCar.getString("costing"))
        val defaultOpts = defaultCar.getJSONObject("costing_options").getJSONObject("auto")
        assertEquals(0.85, defaultOpts.getDouble("use_tolls"), 1e-9)
        assertEquals(1.0, defaultOpts.getDouble("use_highways"), 1e-9)
        assertFalse(defaultOpts.has("toll_booth_penalty"))

        val avoidTollCar = JSONObject(
            ValhallaRoute.buildRequestJson(origin, dest, TravelMode.CAR, avoidTolls = true)
        )
        val avoidOpts = avoidTollCar.getJSONObject("costing_options").getJSONObject("auto")
        assertEquals(0.0, avoidOpts.getDouble("use_tolls"), 1e-9)
        assertEquals(3600.0, avoidOpts.getDouble("toll_booth_penalty"), 1e-9)
        assertEquals(0.35, avoidOpts.getDouble("use_highways"), 1e-9)
    }

    @Test
    fun buildsWalkRequestAndIncludesViaBreakLocations() {
        val origin = GeoCoord(-6.2088, 106.8456)
        val via = GeoCoord(-6.1950, 106.8350)
        val dest = GeoCoord(-6.1754, 106.8272)

        val root = JSONObject(
            ValhallaRoute.buildRequestJson(
                origin = origin,
                destination = dest,
                mode = TravelMode.WALK,
                viaPoints = listOf(via)
            )
        )
        assertEquals("pedestrian", root.getString("costing"))
        val walkOpts = root.getJSONObject("costing_options").getJSONObject("pedestrian")
        assertEquals(5.1, walkOpts.getDouble("walking_speed"), 1e-9)
        assertEquals(0.0, walkOpts.getDouble("use_ferry"), 1e-9)

        val locations = root.getJSONArray("locations")
        assertEquals(3, locations.length())
        assertEquals("break", locations.getJSONObject(1).getString("type"))
        assertEquals(-6.1950, locations.getJSONObject(1).getDouble("lat"), 1e-6)
        assertEquals(106.8350, locations.getJSONObject(1).getDouble("lon"), 1e-6)
    }

    @Test
    fun stitchesMultiLegViaPointsWithoutDuplicateJoinAndSkipsIntermediateArrive() {
        val p0 = GeoCoord(-6.2088, 106.8456)
        val p1 = GeoCoord(-6.2000, 106.8400)
        val pVia = GeoCoord(-6.1900, 106.8350)
        val p2 = GeoCoord(-6.1820, 106.8300)
        val pDest = GeoCoord(-6.1754, 106.8272)

        val leg0Shape = encodePolyline6(listOf(p0, p1, pVia))
        val leg1Shape = encodePolyline6(listOf(pVia, p2, pDest))

        val responseJson = JSONObject().put(
            "trip",
            JSONObject()
                .put("summary", JSONObject().put("length", 4.8).put("time", 620.0))
                .put(
                    "legs",
                    org.json.JSONArray()
                        .put(
                            JSONObject()
                                .put("shape", leg0Shape)
                                .put(
                                    "maneuvers",
                                    org.json.JSONArray()
                                        .put(maneuverJson(type = 1, lengthKm = 1.2, street = "Jl. Thamrin", beginIdx = 0))
                                        .put(maneuverJson(type = 10, lengthKm = 1.1, street = "Jl. Kebon Sirih", beginIdx = 1))
                                        .put(maneuverJson(type = 4, lengthKm = 0.0, street = "", beginIdx = 2))
                                )
                        )
                        .put(
                            JSONObject()
                                .put("shape", leg1Shape)
                                .put(
                                    "maneuvers",
                                    org.json.JSONArray()
                                        .put(maneuverJson(type = 15, lengthKm = 1.4, street = "Jl. Merdeka Barat", beginIdx = 0))
                                        .put(maneuverJson(type = 9, lengthKm = 1.1, street = "Jl. Museum", beginIdx = 1))
                                        .put(maneuverJson(type = 4, lengthKm = 0.0, street = "", beginIdx = 2))
                                )
                        )
                )
        ).toString()

        val route = ValhallaRoute.parse(responseJson, "Monas")

        assertEquals(5, route.geometry.size)
        assertEquals(p0.latitude, route.geometry[0].latitude, 1e-6)
        assertEquals(pVia.latitude, route.geometry[2].latitude, 1e-6)
        assertEquals(p2.latitude, route.geometry[3].latitude, 1e-6)
        assertEquals(pDest.latitude, route.geometry[4].latitude, 1e-6)

        assertEquals(5, route.steps.size)
        assertEquals(
            listOf(
                TurnManeuver.STRAIGHT,
                TurnManeuver.TURN_RIGHT,
                TurnManeuver.TURN_LEFT,
                TurnManeuver.SLIGHT_RIGHT,
                TurnManeuver.ARRIVE
            ),
            route.steps.map { it.maneuver }
        )
        assertEquals(pVia.latitude, route.steps[2].endCoord.latitude, 1e-6)
        assertEquals(p2.latitude, route.steps[3].endCoord.latitude, 1e-6)
        assertEquals(pDest.latitude, route.steps[4].endCoord.latitude, 1e-6)
        assertEquals(4800.0, route.totalDistanceMeters, 1e-6)
        assertEquals(620.0, route.totalDurationSeconds, 1e-6)
    }

    @Test
    fun routingServicePreservesMotorSafetyAndFallsBackForCarWithViaPoints() = runTest {
        val origin = GeoCoord(-6.2088, 106.8456)
        val via = GeoCoord(-6.1950, 106.8350)
        val dest = GeoCoord(-6.1754, 106.8272)

        val fallbackUrls = ArrayList<String>()
        val service = RoutingService(
            httpPost = { _, _ -> throw IOException("Valhalla unavailable") },
            httpGet = { url ->
                fallbackUrls.add(url)
                """
                {
                  "routes": [{
                    "distance": 3500.0,
                    "duration": 420.0,
                    "geometry": {
                      "coordinates": [[106.8456, -6.2088], [106.8350, -6.1950], [106.8272, -6.1754]]
                    },
                    "legs": [
                      {
                        "steps": [
                          {"distance": 1800.0, "name": "Jl. Sudirman", "maneuver": {"type": "depart", "modifier": "straight", "location": [106.8456, -6.2088]}},
                          {"distance": 0.0, "name": "", "maneuver": {"type": "arrive", "location": [106.8350, -6.1950]}}
                        ]
                      },
                      {
                        "steps": [
                          {"distance": 1700.0, "name": "Jl. Thamrin", "maneuver": {"type": "turn", "modifier": "right", "location": [106.8350, -6.1950]}},
                          {"distance": 0.0, "name": "", "maneuver": {"type": "arrive", "location": [106.8272, -6.1754]}}
                        ]
                      }
                    ]
                  }]
                }
                """.trimIndent()
            }
        )

        try {
            service.calculateRoute(origin, dest, "Monas", TravelMode.MOTOR)
            fail("Expected MOTOR mode to fail instead of falling back to car OSRM")
        } catch (_: IOException) {
            // Expected: motorcycles must never fall back to car routing.
        }
        assertTrue(fallbackUrls.isEmpty())

        val carRoute = service.calculateRoute(
            origin = origin,
            destination = dest,
            destinationName = "Monas",
            mode = TravelMode.CAR,
            avoidTolls = false,
            viaPoints = listOf(via)
        )
        assertEquals(1, fallbackUrls.size)
        assertTrue(fallbackUrls[0].startsWith("https://routing.openstreetmap.de/routed-car/route/v1/driving/"))
        assertTrue(fallbackUrls[0].contains("106.8456,-6.2088;106.835,-6.195;106.8272,-6.1754"))
        assertEquals(3, carRoute.steps.size)
        assertEquals(
            listOf(TurnManeuver.STRAIGHT, TurnManeuver.TURN_RIGHT, TurnManeuver.ARRIVE),
            carRoute.steps.map { it.maneuver }
        )
    }

    private fun maneuverJson(type: Int, lengthKm: Double, street: String, beginIdx: Int): JSONObject =
        JSONObject()
            .put("type", type)
            .put("length", lengthKm)
            .put("begin_shape_index", beginIdx)
            .apply {
                if (street.isNotEmpty()) {
                    put("street_names", org.json.JSONArray().put(street))
                }
            }

    private fun encodePolyline6(points: List<GeoCoord>): String {
        val sb = StringBuilder()
        var prevLat = 0
        var prevLon = 0
        fun appendDelta(delta: Int) {
            var v = if (delta < 0) (delta shl 1).inv() else delta shl 1
            while (v >= 0x20) {
                sb.append(((0x20 or (v and 0x1f)) + 63).toChar())
                v = v ushr 5
            }
            sb.append((v + 63).toChar())
        }
        for (pt in points) {
            val lat = (pt.latitude * 1e6).roundToInt()
            val lon = (pt.longitude * 1e6).roundToInt()
            appendDelta(lat - prevLat)
            appendDelta(lon - prevLon)
            prevLat = lat
            prevLon = lon
        }
        return sb.toString()
    }

    @Test
    fun bikeAndHikeUseTheirOwnCostingAndAskForAnAlternate() {
        val from = GeoCoord(-6.2, 106.8)
        val to = GeoCoord(-6.3, 106.9)
        val bike = JSONObject(ValhallaRoute.buildRequestJson(from, to, TravelMode.BIKE))
        assertEquals("bicycle", bike.getString("costing"))
        assertEquals(1, bike.getInt("alternates"))
        assertEquals("id-ID", bike.getJSONObject("directions_options").getString("language"))
        val hike = JSONObject(ValhallaRoute.buildRequestJson(from, to, TravelMode.HIKE))
        assertEquals("pedestrian", hike.getString("costing"))
        assertEquals(1.0, hike.getJSONObject("costing_options").getJSONObject("pedestrian").getDouble("use_tracks"), 0.0)
    }

    @Test(expected = java.io.IOException::class)
    fun tollFreeCarRouteDoesNotFallBackToOsrm() {
        val service = RoutingService(
            httpPost = { _, _ -> throw java.io.IOException("down") },
            httpGet = { error("OSRM must not be called") }
        )
        runBlocking {
            service.calculateRoute(GeoCoord(-6.2, 106.8), GeoCoord(-6.3, 106.9), "x", TravelMode.CAR, avoidTolls = true)
        }
    }
}

