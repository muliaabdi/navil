package com.navil.android.data

import com.navil.android.model.GeoCoord
import com.navil.android.model.TravelMode
import com.navil.android.model.TurnManeuver
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MyRoutesClientTest {

    @Test
    fun parseWeatherResponse_parsesSummaryAndCheckpoints() {
        val json = """
            {
              "ok": true,
              "fetchedAt": "2026-12-29T04:00:00.000Z",
              "checkpoints": [
                {
                  "id": "origin",
                  "role": "origin",
                  "label": "Awal",
                  "lat": -6.9175,
                  "lng": 107.6191,
                  "etaMinutes": 0,
                  "arrivalWeather": {
                    "temperature": 27,
                    "precipitationProbability": 65,
                    "conditionLabel": "Hujan Ringan",
                    "icon": "rain"
                  },
                  "severity": "rain"
                }
              ],
              "summary": {
                "overallSeverity": "rain",
                "headline": "Hujan ringan di sepanjang rute",
                "advisory": null,
                "maxRainProbability": 65
              }
            }
        """.trimIndent()

        val result = MyRoutesClient.parseWeatherResponse(json)
        assertNotNull(result)
        assertEquals("rain", result!!.overallSeverity)
        assertEquals("Hujan ringan di sepanjang rute", result.headline)
        assertNull(result.advisory)
        assertEquals(65, result.maxRainProbability)
        assertEquals(1, result.checkpoints.size)
        assertEquals(27.0, result.checkpoints[0].temperature!!, 0.01)
        assertEquals(65, result.checkpoints[0].precipitationProbability)
    }

    @Test
    fun parseFloodResponse_andNearRouteFilter() {
        val json = """
            {
              "ok": true,
              "fetchedAt": "2026-12-29T04:00:00.000Z",
              "stations": [
                {
                  "id": "near-alert",
                  "name": "Pos Dayeuhkolot",
                  "river": "Citarum",
                  "area": "Kab. Bandung",
                  "lat": -6.9180,
                  "lng": 107.6200,
                  "cm": 540,
                  "deltaCm": 15,
                  "status": "waspada",
                  "thresholds": [{"label": "waspada", "cm": 500}, {"label": "siaga", "cm": 600}],
                  "readAt": "2026-12-29T03:58:00.000Z",
                  "owner": "BBWS Citarum"
                },
                {
                  "id": "far-normal",
                  "name": "Pos Jauh",
                  "river": null,
                  "area": "Luar",
                  "lat": -6.9900,
                  "lng": 107.7500,
                  "cm": 120,
                  "deltaCm": null,
                  "status": "normal",
                  "thresholds": [],
                  "readAt": "2026-12-29T03:58:00.000Z",
                  "owner": "BBWS"
                }
              ]
            }
        """.trimIndent()

        val stations = MyRoutesClient.parseFloodResponse(json)
        assertEquals(2, stations.size)
        assertTrue(stations[0].isAlert)
        assertFalse(stations[1].isAlert)
        assertNull(stations[1].river)
        assertNull(stations[1].deltaCm)
        assertEquals(2, stations[0].thresholds.size)

        val route = listOf(GeoCoord(-6.9175, 107.6191), GeoCoord(-6.9185, 107.6210))
        val near = MyRoutesClient.filterFloodStationsNearRoute(stations, route)
        assertEquals(1, near.size)
        assertEquals("near-alert", near[0].first.id)
    }

    @Test
    fun parseCctvResponse_handlesNumericAndStringCoordinates() {
        val json = """
            {
              "source": "redis+status",
              "count": 2,
              "data": [
                {
                  "id": "cam-num",
                  "name": "Simpang Dago",
                  "area": "Bandung",
                  "owner": "Dishub",
                  "angleLabel": "Selatan",
                  "lat": -6.8851,
                  "lng": 107.6135,
                  "streamUrl": "https://pelindung.bandung.go.id/a.m3u8",
                  "streamType": "hls",
                  "sourceUrl": "https://pelindung.bandung.go.id",
                  "region": "bandung",
                  "online": true
                },
                {
                  "id": "cam-str",
                  "name": "Pasteur",
                  "lat": "-6.8902",
                  "lng": "107.5891",
                  "streamType": "image",
                  "online": false
                }
              ]
            }
        """.trimIndent()

        val cctvs = MyRoutesClient.parseCctvResponse(json)
        assertEquals(2, cctvs.size)
        assertEquals(-6.8851, cctvs[0].lat, 0.0001)
        assertEquals(true, cctvs[0].online)
        assertEquals(-6.8902, cctvs[1].lat, 0.0001)
        assertEquals(107.5891, cctvs[1].lng, 0.0001)
        assertEquals(false, cctvs[1].online)
    }

    @Test
    fun parseRouteResponse_parsesManeuversAndTrafficSegments() {
        val json = """
            {
              "summary": {
                "distance": {"meters": 8400},
                "duration": {"seconds": 1440}
              },
              "coordinates": [
                {"lat": -6.9175, "lng": 107.6191},
                {"lat": -6.9012, "lng": 107.6134},
                {"lat": -6.8611, "lng": 107.5939}
              ],
              "steps": [
                {
                  "instruction": "Belok kiri",
                  "roadName": "Jl. Ir. H. Juanda",
                  "distance": {"meters": 350},
                  "duration": {"seconds": 60},
                  "maneuver": {"type": "turn", "modifier": "left"},
                  "location": {"lat": -6.9012, "lng": 107.6134},
                  "exit": null
                },
                {
                  "instruction": "Bundaran keluar 2",
                  "roadName": "Dago",
                  "distance": {"meters": 100},
                  "maneuver": {"type": "roundabout"},
                  "location": {"lat": -6.8611, "lng": 107.5939},
                  "exit": 2
                }
              ],
              "trafficSegments": [
                {
                  "coordinates": [
                    {"lat": -6.9175, "lng": 107.6191},
                    {"lat": -6.9012, "lng": 107.6134}
                  ],
                  "congestion": "moderate",
                  "color": "#eab308",
                  "distance": 420,
                  "duration": 95
                },
                {
                  "coordinates": [
                    {"lat": -6.9012, "lng": 107.6134},
                    {"lat": -6.8611, "lng": 107.5939}
                  ],
                  "congestion": "severe",
                  "color": "invalid",
                  "distance": 300,
                  "duration": 180
                }
              ],
              "engine": "tomtom-traffic",
              "hasLiveTraffic": true,
              "typicalDurationSeconds": 1200
            }
        """.trimIndent()

        val result = MyRoutesClient.parseRouteResponse(json, "ITB")
        assertNotNull(result)
        assertEquals("tomtom-traffic", result!!.engine)
        assertTrue(result.hasLiveTraffic)
        assertEquals(1200.0, result.typicalDurationSeconds!!, 0.01)
        assertEquals(TurnManeuver.TURN_LEFT, result.route.steps[0].maneuver)
        assertEquals("Jl. Ir. H. Juanda", result.route.steps[0].streetName)
        assertEquals(TurnManeuver.ROUNDABOUT, result.route.steps[1].maneuver)
        assertEquals(2, result.route.steps[1].roundaboutExit)
        assertEquals(2, result.route.trafficSegments.size)
        assertEquals("#eab308", result.route.trafficSegments[0].colorHex)
        assertEquals("#DC2626", result.route.trafficSegments[1].colorHex)
    }

    @Test
    fun parseRouteResponse_returnsNullWhenManeuverMissing() {
        val json = """
            {
              "coordinates": [{"lat": -6.9, "lng": 107.6}, {"lat": -6.8, "lng": 107.5}],
              "steps": [{"instruction": "Jalan terus", "distance": {"meters": 500}}]
            }
        """.trimIndent()
        assertNull(MyRoutesClient.parseRouteResponse(json, "Dest"))
    }

    @Test
    fun ttlCache_hitsWithinTtlAndRefetchesAfterExpiry() {
        var now = 1_000L
        var floodCalls = 0
        val client = MyRoutesClient(
            httpGet = { _, _ ->
                floodCalls++
                """{"ok": true, "fetchedAt": "now", "stations": []}"""
            },
            nowMs = { now }
        )

        client.fetchFloodStations()
        assertEquals(1, floodCalls)

        now += 100_000L // within 150s TTL
        client.fetchFloodStations()
        assertEquals(1, floodCalls)

        now += 60_000L // past 150s TTL
        client.fetchFloodStations()
        assertEquals(2, floodCalls)
    }

    @Test
    fun travelMode_toMyRoutesMode_mapsMotorAndCarOnly() {
        assertEquals("motorcycle", TravelMode.MOTOR.toMyRoutesMode())
        assertEquals("car", TravelMode.CAR.toMyRoutesMode())
        assertNull(TravelMode.BIKE.toMyRoutesMode())
        assertNull(TravelMode.HIKE.toMyRoutesMode())
        assertNull(TravelMode.WALK.toMyRoutesMode())
    }

    @Test
    fun routingService_fallsBackToValhallaWhenMyRoutesFails() = runTest {
        val failingClient = MyRoutesClient(
            httpPost = { _, _, _ -> error("timeout") }
        )
        var valhallaCalls = 0
        val fakeValhalla = """
            {
              "trip": {
                "summary": {"length": 1.0, "time": 120},
                "legs": [{
                  "shape": "_ibE_seK_seK_seK",
                  "maneuvers": [{"type": 1, "length": 1.0, "begin_shape_index": 0, "street_names": ["Jl. Braga"]}]
                }]
              }
            }
        """.trimIndent()
        val service = RoutingService(
            httpPost = { _, _ ->
                valhallaCalls++
                fakeValhalla
            },
            myRoutesClient = failingClient
        )

        val route = service.calculateRoute(
            origin = GeoCoord(-6.9175, 107.6191),
            destination = GeoCoord(-6.9000, 107.6100),
            destinationName = "Braga",
            mode = TravelMode.MOTOR,
            useMyRoutes = true
        )
        assertEquals(1, valhallaCalls)
        assertEquals("Braga", route.destinationName)
    }

    private fun testCam(id: String, lat: Double, lng: Double, online: Boolean? = true) = CctvRecord(
        id = id,
        groupId = id,
        name = id,
        area = "Bandung",
        owner = "Dishub",
        angleLabel = "",
        lat = lat,
        lng = lng,
        streamUrl = "",
        streamType = "image",
        sourceUrl = "",
        region = "bandung",
        online = online
    )

    @Test
    fun filterCctvAlongRoute_includesOnlineAndOfflineWithin180m_excludesBeyond() {
        // North-south route along lng=107.6000 from lat=-6.9000 to -6.9200
        val route = listOf(
            GeoCoord(-6.9000, 107.6000),
            GeoCoord(-6.9100, 107.6000),
            GeoCoord(-6.9200, 107.6000)
        )
        // ~100m east (0.0009 deg lng at -6.91 lat ≈ 99.3m)
        val nearOnline = testCam("near-online", -6.9050, 107.6009, online = true)
        // ~150m west (0.00135 deg lng at -6.91 lat ≈ 149.0m)
        val nearOffline = testCam("near-offline", -6.9120, 107.59865, online = false)
        // ~250m east (0.00226 deg lng at -6.91 lat ≈ 249.5m)
        val farInsideBbox = testCam("far-bbox", -6.9100, 107.60226, online = true)
        // Far outside bbox
        val farOutside = testCam("far-out", -6.9500, 107.7000, online = true)

        val result = MyRoutesClient.filterCctvAlongRoute(
            listOf(nearOnline, nearOffline, farInsideBbox, farOutside),
            route
        )
        assertEquals(listOf("near-online", "near-offline"), result.map { it.id })
    }

    @Test
    fun filterCctvAlongRoute_sortsByRouteOrderAscending() {
        val route = listOf(
            GeoCoord(-6.9000, 107.6000),
            GeoCoord(-6.9050, 107.6000),
            GeoCoord(-6.9100, 107.6000),
            GeoCoord(-6.9150, 107.6000)
        )
        val camEnd = testCam("end", -6.9148, 107.6002, online = true)
        val camMid = testCam("mid", -6.9052, 107.6002, online = false)
        val camStart = testCam("start", -6.9002, 107.6001, online = true)

        val result = MyRoutesClient.filterCctvAlongRoute(listOf(camEnd, camMid, camStart), route)
        assertEquals(listOf("start", "mid", "end"), result.map { it.id })
    }

    @Test
    fun filterCctvAlongRoute_emptyOrSinglePointRouteReturnsEmpty() {
        val cams = listOf(testCam("c1", -6.9000, 107.6000))
        assertTrue(MyRoutesClient.filterCctvAlongRoute(cams, emptyList()).isEmpty())
        assertTrue(MyRoutesClient.filterCctvAlongRoute(cams, listOf(GeoCoord(-6.9000, 107.6000))).isEmpty())
    }
}
