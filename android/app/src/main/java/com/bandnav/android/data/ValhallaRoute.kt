package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavStep
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.TravelMode
import com.bandnav.android.model.TurnManeuver
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

internal object ValhallaRoute {
    const val ENDPOINT = "https://valhalla1.openstreetmap.de/route"

    fun buildRequestJson(
        origin: GeoCoord,
        destination: GeoCoord,
        mode: TravelMode = TravelMode.MOTOR,
        avoidTolls: Boolean = false,
        viaPoints: List<GeoCoord> = emptyList()
    ): String {
        val locations = JSONArray().apply {
            put(locationJson(origin))
            for (via in viaPoints) {
                put(locationJson(via))
            }
            put(locationJson(destination))
        }

        val (costing, optionsKey, optionsBody) = when (mode) {
            TravelMode.MOTOR -> Triple(
                "motor_scooter",
                "motor_scooter",
                // Keep two-wheelers off Indonesian tollways and controlled-access highways.
                JSONObject()
                    .put("use_tolls", 0.0)
                    .put("use_highways", 0.0)
                    .put("use_primary", 0.7)
                    .put("top_speed", 70)
            )
            TravelMode.CAR -> Triple(
                "auto",
                "auto",
                if (avoidTolls) {
                    JSONObject()
                        .put("use_tolls", 0.0)
                        .put("toll_booth_penalty", 3600.0)
                        .put("use_highways", 0.35)
                } else {
                    JSONObject()
                        .put("use_tolls", 0.85)
                        .put("use_highways", 1.0)
                }
            )
            TravelMode.WALK -> Triple(
                "pedestrian",
                "pedestrian",
                JSONObject()
                    .put("walking_speed", 5.1)
                    .put("use_ferry", 0.0)
            )
            TravelMode.BIKE -> Triple(
                "bicycle",
                "bicycle",
                JSONObject().put("use_roads", 0.3)
            )
            TravelMode.HIKE -> Triple(
                "pedestrian",
                "pedestrian",
                JSONObject().put("use_tracks", 1.0)
            )
        }

        return JSONObject()
            .put("locations", locations)
            .put("costing", costing)
            .put("costing_options", JSONObject().put(optionsKey, optionsBody))
            .put("directions_options", JSONObject().put("units", "kilometers").put("language", "id-ID"))
            .put("alternates", 1)
            .toString()
    }

    private fun locationJson(coord: GeoCoord): JSONObject =
        JSONObject()
            .put("lat", coord.latitude)
            .put("lon", coord.longitude)
            .put("type", "break")

    fun parse(body: String, destinationName: String): RouteData {
        val root = JSONObject(body)
        val alternates = root.optJSONArray("alternates")
        val alternatives = (0 until (alternates?.length() ?: 0)).map { i ->
            parseTrip(alternates!!.getJSONObject(i).getJSONObject("trip"), destinationName)
        }
        return parseTrip(root.getJSONObject("trip"), destinationName).copy(alternatives = alternatives)
    }

    private fun parseTrip(trip: JSONObject, destinationName: String): RouteData {
        val legs = trip.getJSONArray("legs")
        if (legs.length() == 0) {
            throw IllegalStateException("Valhalla returned no route legs.")
        }

        val stitchedGeometry = ArrayList<GeoCoord>()
        val steps = ArrayList<NavStep>()
        var fallbackLengthKm = 0.0
        var fallbackTimeSec = 0.0

        for (legIndex in 0 until legs.length()) {
            val isFinalLeg = legIndex == legs.length() - 1
            val leg = legs.getJSONObject(legIndex)
            val legGeometry = decodePolyline6(leg.getString("shape"))
            if (legGeometry.isEmpty()) continue

            val duplicateJoin = stitchedGeometry.isNotEmpty() &&
                sameVertex(stitchedGeometry.last(), legGeometry.first())
            // Map local leg shape indices into stitchedGeometry when the shared join vertex is dropped.
            val shapeOffset = if (duplicateJoin) stitchedGeometry.size - 1 else stitchedGeometry.size
            if (duplicateJoin) {
                for (k in 1 until legGeometry.size) stitchedGeometry.add(legGeometry[k])
            } else {
                stitchedGeometry.addAll(legGeometry)
            }

            leg.optJSONObject("summary")?.let { legSummary ->
                fallbackLengthKm += legSummary.optDouble("length", 0.0)
                fallbackTimeSec += legSummary.optDouble("time", 0.0)
            }

            val maneuvers = leg.getJSONArray("maneuvers")
            for (i in 0 until maneuvers.length()) {
                val maneuver = maneuvers.getJSONObject(i)
                val turn = TurnManeuver.fromValhalla(maneuver.optInt("type"))
                if (!isFinalLeg && turn == TurnManeuver.ARRIVE) continue

                val globalIdx = (shapeOffset + maneuver.optInt("begin_shape_index", 0))
                    .coerceIn(0, stitchedGeometry.lastIndex)
                steps.add(
                    NavStep(
                        maneuver = turn,
                        distanceMeters = maneuver.optDouble("length", 0.0) * 1000.0,
                        streetName = maneuver.optJSONArray("street_names")?.optString(0)
                            ?.takeIf { it.isNotBlank() } ?: destinationName,
                        endCoord = stitchedGeometry[globalIdx]
                    )
                )
            }
        }

        val summary = trip.optJSONObject("summary")
        val totalMeters = (summary?.optDouble("length", fallbackLengthKm) ?: fallbackLengthKm) * 1000.0
        val totalSeconds = summary?.optDouble("time", fallbackTimeSec) ?: fallbackTimeSec

        return RouteData(
            destinationName = destinationName,
            geometry = stitchedGeometry,
            steps = steps,
            totalDistanceMeters = totalMeters,
            totalDurationSeconds = totalSeconds
        )
    }

    private fun sameVertex(a: GeoCoord, b: GeoCoord): Boolean =
        abs(a.latitude - b.latitude) < 1e-6 && abs(a.longitude - b.longitude) < 1e-6

    fun decodePolyline6(encoded: String): List<GeoCoord> {
        var index = 0
        var lat = 0
        var lon = 0
        fun nextDelta(): Int {
            var result = 0
            var shift = 0
            do {
                val chunk = encoded[index++].code - 63
                result = result or ((chunk and 0x1f) shl shift)
                shift += 5
            } while (chunk >= 0x20)
            return if (result and 1 != 0) (result shr 1).inv() else result shr 1
        }
        return buildList {
            while (index < encoded.length) {
                lat += nextDelta()
                lon += nextDelta()
                add(GeoCoord(lat / 1e6, lon / 1e6))
            }
        }
    }
}
