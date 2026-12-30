package com.navil.android.data

import com.navil.android.model.GeoCoord
import com.navil.android.model.NavStep
import com.navil.android.model.RouteData
import com.navil.android.model.TravelMode
import com.navil.android.model.TurnManeuver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class RoutingService(
    private val httpPost: (url: String, jsonBody: String) -> String = { url, body ->
        HttpJsonClient.postJson(url, body)
    },
    private val httpGet: (url: String) -> String = { url ->
        HttpJsonClient.get(url)
    },
    private val myRoutesClient: MyRoutesClient? = null
) {
    suspend fun calculateRoute(
        origin: GeoCoord,
        destination: GeoCoord,
        destinationName: String,
        mode: TravelMode,
        avoidTolls: Boolean = false,
        viaPoints: List<GeoCoord> = emptyList(),
        useMyRoutes: Boolean = false
    ): RouteData = withContext(Dispatchers.IO) {
        if (useMyRoutes && !avoidTolls && mode.toMyRoutesMode() != null && myRoutesClient != null) {
            val liveResult = runCatching {
                myRoutesClient.fetchRoute(
                    origin = origin,
                    destination = destination,
                    destinationName = destinationName,
                    mode = mode,
                    viaPoints = viaPoints
                )
            }.getOrNull()
            if (liveResult != null && liveResult.route.steps.isNotEmpty() && liveResult.route.geometry.size >= 2) {
                return@withContext liveResult.route
            }
        }

        val valhallaRequest = ValhallaRoute.buildRequestJson(
            origin = origin,
            destination = destination,
            mode = mode,
            avoidTolls = avoidTolls,
            viaPoints = viaPoints
        )

        val valhalla = runCatching {
            ValhallaRoute.parse(httpPost(ValhallaRoute.ENDPOINT, valhallaRequest), destinationName)
        }
        // OSRM cannot exclude tolls and has no two-wheeler or hiking profile, so only these may fall back.
        val canFallBack = mode == TravelMode.WALK || (mode == TravelMode.CAR && !avoidTolls)
        if (valhalla.isSuccess || !canFallBack) return@withContext valhalla.getOrThrow()

        calculateOsrmFallback(origin, destination, destinationName, mode, viaPoints)
    }

    private fun calculateOsrmFallback(
        origin: GeoCoord,
        destination: GeoCoord,
        destinationName: String,
        mode: TravelMode,
        viaPoints: List<GeoCoord>
    ): RouteData {
        val coordsPath = buildList(2 + viaPoints.size) {
            add(origin)
            addAll(viaPoints)
            add(destination)
        }.joinToString(";") { "${it.longitude},${it.latitude}" }

        val baseUrls = if (mode == TravelMode.WALK) {
            listOf("https://routing.openstreetmap.de/routed-foot/route/v1/driving/")
        } else {
            listOf(
                "https://routing.openstreetmap.de/routed-car/route/v1/driving/",
                "https://router.project-osrm.org/route/v1/driving/"
            )
        }

        var lastError: Throwable? = null
        for (baseUrl in baseUrls) {
            val url = "$baseUrl$coordsPath?overview=full&geometries=geojson&steps=true"
            val result = runCatching { parseOsrmResponse(httpGet(url), destinationName) }
            if (result.isSuccess) return result.getOrThrow()
            lastError = result.exceptionOrNull()
        }
        throw lastError ?: IllegalStateException("No route available.")
    }

    private fun parseOsrmResponse(body: String, destinationName: String): RouteData {
        val root = JSONObject(body)
        val routes = root.optJSONArray("routes")
            ?: throw IllegalStateException("No route available.")
        if (routes.length() == 0) {
            throw IllegalStateException("Route not found.")
        }

        val route = routes.getJSONObject(0)
        val geometry = parseGeometry(route.getJSONObject("geometry"))
        val steps = parseLegsSteps(route.optJSONArray("legs"), destinationName)

        return RouteData(
            destinationName = destinationName,
            geometry = geometry,
            steps = steps,
            totalDistanceMeters = route.optDouble("distance", 0.0),
            totalDurationSeconds = route.optDouble("duration", 0.0)
        )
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

    private fun parseLegsSteps(legs: JSONArray?, destinationName: String): List<NavStep> {
        if (legs == null || legs.length() == 0) return emptyList()
        return buildList {
            for (legIndex in 0 until legs.length()) {
                val isFinalLeg = legIndex == legs.length() - 1
                val rawSteps = legs.getJSONObject(legIndex).optJSONArray("steps") ?: continue
                for (i in 0 until rawSteps.length()) {
                    val step = rawSteps.getJSONObject(i)
                    val maneuverObj = step.getJSONObject("maneuver")
                    val maneuver = TurnManeuver.fromOsrm(
                        maneuverObj.optString("type"),
                        maneuverObj.optString("modifier")
                    )
                    if (!isFinalLeg && maneuver == TurnManeuver.ARRIVE) continue
                    val loc = maneuverObj.getJSONArray("location")
                    val street = step.optString("name").ifBlank { destinationName }
                    add(
                        NavStep(
                            maneuver = maneuver,
                            distanceMeters = step.optDouble("distance", 0.0),
                            streetName = street,
                            endCoord = GeoCoord(latitude = loc.getDouble(1), longitude = loc.getDouble(0)),
                            roundaboutExit = maneuverObj.optInt("exit", 0).coerceAtLeast(0)
                        )
                    )
                }
            }
        }
    }
}
