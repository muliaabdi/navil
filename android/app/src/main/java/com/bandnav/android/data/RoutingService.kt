package com.bandnav.android.data

import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavStep
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.TravelMode
import com.bandnav.android.model.TurnManeuver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class RoutingService {
    suspend fun calculateRoute(
        origin: GeoCoord,
        destination: GeoCoord,
        destinationName: String,
        mode: TravelMode
    ): RouteData = withContext(Dispatchers.IO) {
        if (mode == TravelMode.MOTOR) {
            val body = HttpJsonClient.get(ValhallaRoute.url(origin, destination))
            return@withContext ValhallaRoute.parse(body, destinationName)
        }

        val url = routeBaseUrl(mode) +
            "${origin.longitude},${origin.latitude};${destination.longitude},${destination.latitude}" +
            "?overview=full&geometries=geojson&steps=true"

        val root = JSONObject(HttpJsonClient.get(url))
        val routes = root.optJSONArray("routes")
            ?: throw IllegalStateException("No route available.")
        if (routes.length() == 0) {
            throw IllegalStateException("Route not found.")
        }

        val route = routes.getJSONObject(0)
        val geometry = parseGeometry(route.getJSONObject("geometry"))
        val legs = route.getJSONArray("legs")
        val steps = if (legs.length() > 0) parseSteps(legs.getJSONObject(0), destinationName) else emptyList()

        RouteData(
            destinationName = destinationName,
            geometry = geometry,
            steps = steps,
            totalDistanceMeters = route.optDouble("distance", 0.0),
            totalDurationSeconds = route.optDouble("duration", 0.0)
        )
    }

    // The OSRM demo server only has the car profile, so walking uses the FOSSGIS foot server.
    private fun routeBaseUrl(mode: TravelMode): String =
        if (mode == TravelMode.WALK) {
            "https://routing.openstreetmap.de/routed-foot/route/v1/driving/"
        } else {
            "https://router.project-osrm.org/route/v1/driving/"
        }

    private fun parseGeometry(geometryObj: JSONObject): List<GeoCoord> {
        val coords = geometryObj.optJSONArray("coordinates") ?: return emptyList()
        return buildList(coords.length()) {
            for (i in 0 until coords.length()) {
                val pair = coords.getJSONArray(i)
                add(GeoCoord(latitude = pair.getDouble(1), longitude = pair.getDouble(0)))
            }
        }
    }

    private fun parseSteps(leg: JSONObject, destinationName: String): List<NavStep> {
        val rawSteps = leg.optJSONArray("steps") ?: return emptyList()
        return buildList(rawSteps.length()) {
            for (i in 0 until rawSteps.length()) {
                val step = rawSteps.getJSONObject(i)
                val maneuverObj = step.getJSONObject("maneuver")
                val loc = maneuverObj.getJSONArray("location")
                val type = maneuverObj.optString("type")
                val modifier = maneuverObj.optString("modifier")
                val street = step.optString("name").ifBlank { destinationName }
                add(
                    NavStep(
                        maneuver = TurnManeuver.fromOsrm(type, modifier),
                        distanceMeters = step.optDouble("distance", 0.0),
                        streetName = street,
                        endCoord = GeoCoord(latitude = loc.getDouble(1), longitude = loc.getDouble(0))
                    )
                )
            }
        }
    }
}
