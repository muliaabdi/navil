package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavStep
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.TurnManeuver
import org.json.JSONObject
import java.net.URLEncoder

/** Motorcycle routing with the Valhalla `motor_scooter` profile, as used by MyRoutes. */
internal object ValhallaRoute {
    private const val URL_BASE = "https://valhalla1.openstreetmap.de/route"

    fun url(origin: GeoCoord, destination: GeoCoord): String {
        val request = "{\"locations\":[" +
            "{\"lat\":${origin.latitude},\"lon\":${origin.longitude}}," +
            "{\"lat\":${destination.latitude},\"lon\":${destination.longitude}}]," +
            "\"costing\":\"motor_scooter\",\"directions_options\":{\"units\":\"kilometers\"}}"
        return "$URL_BASE?json=" + URLEncoder.encode(request, "UTF-8")
    }

    fun parse(body: String, destinationName: String): RouteData {
        val trip = JSONObject(body).getJSONObject("trip")
        val leg = trip.getJSONArray("legs").getJSONObject(0)
        val geometry = decodePolyline6(leg.getString("shape"))
        val maneuvers = leg.getJSONArray("maneuvers")
        val steps = List(maneuvers.length()) { i ->
            val maneuver = maneuvers.getJSONObject(i)
            NavStep(
                maneuver = TurnManeuver.fromValhalla(maneuver.optInt("type")),
                distanceMeters = maneuver.optDouble("length", 0.0) * 1000,
                streetName = maneuver.optJSONArray("street_names")?.optString(0)
                    ?.takeIf { it.isNotBlank() } ?: destinationName,
                endCoord = geometry[maneuver.getInt("begin_shape_index")]
            )
        }
        val summary = trip.getJSONObject("summary")
        return RouteData(
            destinationName = destinationName,
            geometry = geometry,
            steps = steps,
            totalDistanceMeters = summary.optDouble("length", 0.0) * 1000,
            totalDurationSeconds = summary.optDouble("time", 0.0)
        )
    }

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
