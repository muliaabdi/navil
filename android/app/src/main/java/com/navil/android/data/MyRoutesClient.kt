package com.navil.android.data

import com.navil.android.model.GeoCoord
import com.navil.android.model.NavStep
import com.navil.android.model.RouteData
import com.navil.android.model.TrafficSegment
import com.navil.android.model.TravelMode
import com.navil.android.model.TurnManeuver
import com.navil.android.util.GeoMath
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.roundToInt

data class WeatherCheckpoint(
    val id: String,
    val role: String,
    val label: String,
    val lat: Double,
    val lng: Double,
    val etaMinutes: Int = 0,
    val conditionLabel: String = "",
    val icon: String = "",
    val temperature: Double? = null,
    val precipitationProbability: Int? = null,
    val severity: String = "normal"
)

data class RouteWeatherResponse(
    val fetchedAt: String,
    val overallSeverity: String,
    val headline: String,
    val advisory: String?,
    val maxRainProbability: Int?,
    val checkpoints: List<WeatherCheckpoint>
)

data class FloodThreshold(
    val label: String,
    val cm: Double
)

data class FloodStation(
    val id: String,
    val name: String,
    val river: String?,
    val area: String,
    val lat: Double,
    val lng: Double,
    val cm: Double,
    val deltaCm: Double?,
    val status: String,
    val thresholds: List<FloodThreshold>,
    val readAt: String,
    val owner: String
) {
    val isAlert: Boolean
        get() = status.lowercase(Locale.US) in setOf("waspada", "siaga", "bahaya")
}

data class CctvRecord(
    val id: String,
    val groupId: String,
    val name: String,
    val area: String,
    val owner: String,
    val angleLabel: String,
    val lat: Double,
    val lng: Double,
    val streamUrl: String,
    val streamType: String,
    val sourceUrl: String,
    val region: String,
    val online: Boolean?
)

data class MyRoutesRouteResult(
    val route: RouteData,
    val engine: String?,
    val hasLiveTraffic: Boolean,
    val typicalDurationSeconds: Double?
)

class MyRoutesClient(
    private val baseUrlProvider: () -> String = { DEFAULT_BASE_URL },
    private val httpGet: (url: String, timeoutMs: Int) -> String = { url, timeout ->
        HttpJsonClient.get(url, timeoutMs = timeout)
    },
    private val httpPost: (url: String, jsonBody: String, timeoutMs: Int) -> String = { url, body, timeout ->
        HttpJsonClient.postJson(url, body, timeoutMs = timeout)
    },
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class CacheEntry<T>(val value: T, val expiresAtMs: Long)

    private val weatherCache = HashMap<String, CacheEntry<RouteWeatherResponse>>()
    private val routeCache = HashMap<String, CacheEntry<MyRoutesRouteResult>>()
    private var floodCache: CacheEntry<List<FloodStation>>? = null
    private var cctvCache: CacheEntry<List<CctvRecord>>? = null

    private fun normalizedBaseUrl(): String =
        baseUrlProvider().trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }

    @Synchronized
    fun clearCaches() {
        weatherCache.clear()
        routeCache.clear()
        floodCache = null
        cctvCache = null
    }

    fun fetchWeather(checkpoints: List<WeatherCheckpoint>): RouteWeatherResponse? {
        if (checkpoints.isEmpty()) return null
        val bounded = checkpoints.take(MAX_WEATHER_CHECKPOINTS)
        val cacheKey = bounded.joinToString("|") {
            "${roundCoord2(it.lat)},${roundCoord2(it.lng)}"
        }
        synchronized(this) {
            weatherCache[cacheKey]?.takeIf { nowMs() < it.expiresAtMs }?.let { return it.value }
        }
        val payload = JSONObject().put(
            "checkpoints",
            JSONArray().apply {
                for (cp in bounded) {
                    put(
                        JSONObject()
                            .put("id", cp.id)
                            .put("role", cp.role)
                            .put("label", cp.label)
                            .put("lat", cp.lat)
                            .put("lng", cp.lng)
                            .put("etaMinutes", cp.etaMinutes)
                    )
                }
            }
        ).toString()

        val parsed = runCatching {
            val body = httpPost("${normalizedBaseUrl()}/api/weather", payload, TIMEOUT_MS)
            parseWeatherResponse(body)
        }.getOrNull() ?: return null

        synchronized(this) {
            weatherCache[cacheKey] = CacheEntry(parsed, nowMs() + WEATHER_TTL_MS)
        }
        return parsed
    }

    fun fetchFloodStations(): List<FloodStation>? {
        synchronized(this) {
            floodCache?.takeIf { nowMs() < it.expiresAtMs }?.let { return it.value }
        }
        val parsed = runCatching {
            val body = httpGet("${normalizedBaseUrl()}/api/flood", TIMEOUT_MS)
            parseFloodResponse(body)
        }.getOrNull() ?: return null

        synchronized(this) {
            floodCache = CacheEntry(parsed, nowMs() + FLOOD_TTL_MS)
        }
        return parsed
    }

    fun fetchCctvs(): List<CctvRecord>? {
        synchronized(this) {
            cctvCache?.takeIf { nowMs() < it.expiresAtMs }?.let { return it.value }
        }
        val parsed = runCatching {
            val body = httpGet("${normalizedBaseUrl()}/api/cctvs", TIMEOUT_MS)
            parseCctvResponse(body)
        }.getOrNull() ?: return null

        synchronized(this) {
            cctvCache = CacheEntry(parsed, nowMs() + CCTV_TTL_MS)
        }
        return parsed
    }

    fun fetchRoute(
        origin: GeoCoord,
        destination: GeoCoord,
        destinationName: String,
        mode: TravelMode,
        viaPoints: List<GeoCoord> = emptyList()
    ): MyRoutesRouteResult? {
        val travelMode = mode.toMyRoutesMode() ?: return null
        val cacheKey = buildString {
            append(travelMode).append('|')
            append(roundCoord4(origin.latitude)).append(',').append(roundCoord4(origin.longitude)).append('|')
            append(roundCoord4(destination.latitude)).append(',').append(roundCoord4(destination.longitude))
            for (via in viaPoints) {
                append('|').append(roundCoord4(via.latitude)).append(',').append(roundCoord4(via.longitude))
            }
        }
        synchronized(this) {
            routeCache[cacheKey]?.takeIf { nowMs() < it.expiresAtMs }?.let { return it.value }
        }

        val payload = JSONObject()
            .put("origin", JSONObject().put("lat", origin.latitude).put("lng", origin.longitude))
            .put("destination", JSONObject().put("lat", destination.latitude).put("lng", destination.longitude))
            .put("travelMode", travelMode)
            .apply {
                if (viaPoints.isNotEmpty()) {
                    put("waypoints", JSONArray().apply {
                        for (via in viaPoints) {
                            put(JSONObject().put("lat", via.latitude).put("lng", via.longitude))
                        }
                    })
                }
            }
            .toString()

        val parsed = runCatching {
            val body = httpPost("${normalizedBaseUrl()}/api/route", payload, TIMEOUT_MS)
            parseRouteResponse(body, destinationName)
        }.getOrNull() ?: return null

        synchronized(this) {
            routeCache[cacheKey] = CacheEntry(parsed, nowMs() + ROUTE_TTL_MS)
        }
        return parsed
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://myroutes.muliaabdi.net"
        const val TIMEOUT_MS = 8_000
        const val WEATHER_TTL_MS = 240_000L
        const val FLOOD_TTL_MS = 150_000L
        const val ROUTE_TTL_MS = 75_000L
        const val CCTV_TTL_MS = 15L * 60_000L
        const val FLOOD_NEAR_ROUTE_METERS = 1_000.0
        const val CCTV_NEAR_ROUTE_METERS = 180.0
        const val MAX_WEATHER_CHECKPOINTS = 6

        fun buildProxyStreamUrl(baseUrl: String, streamUrl: String): String {
            val cleanBase = baseUrl.trim().trimEnd('/').ifBlank { DEFAULT_BASE_URL }
            val encoded = URLEncoder.encode(streamUrl, "UTF-8")
            return "$cleanBase/api/proxy-stream?url=$encoded"
        }

        fun buildWeatherCheckpoints(route: RouteData): List<WeatherCheckpoint> {
            val geom = route.geometry
            if (geom.isEmpty()) return emptyList()
            val totalMinutes = (route.totalDurationSeconds / 60.0).roundToInt().coerceAtLeast(0)
            val origin = geom.first()
            val dest = geom.last()
            if (geom.size < 3) {
                return listOf(
                    WeatherCheckpoint("origin", "origin", "Start", origin.latitude, origin.longitude, 0),
                    WeatherCheckpoint("dest", "destination", "Destination", dest.latitude, dest.longitude, totalMinutes)
                )
            }
            val mid = geom[geom.size / 2]
            return listOf(
                WeatherCheckpoint("origin", "origin", "Start", origin.latitude, origin.longitude, 0),
                WeatherCheckpoint("mid", "midpoint", "Midpoint", mid.latitude, mid.longitude, totalMinutes / 2),
                WeatherCheckpoint("dest", "destination", "Destination", dest.latitude, dest.longitude, totalMinutes)
            )
        }

        fun filterFloodStationsNearRoute(
            stations: List<FloodStation>,
            routeGeometry: List<GeoCoord>,
            maxMeters: Double = FLOOD_NEAR_ROUTE_METERS
        ): List<Pair<FloodStation, Double>> {
            if (routeGeometry.size < 2) return emptyList()
            return stations.mapNotNull { station ->
                val dist = GeoMath.distanceToPolylineMeters(GeoCoord(station.lat, station.lng), routeGeometry)
                if (dist.isFinite() && dist < maxMeters) station to dist else null
            }.sortedBy { it.second }
        }

        fun filterCctvAlongRoute(
            cameras: List<CctvRecord>,
            route: List<GeoCoord>,
            maxDistanceMeters: Double = CCTV_NEAR_ROUTE_METERS
        ): List<CctvRecord> {
            if (route.size < 2 || cameras.isEmpty()) return emptyList()
            val degBuffer = (maxDistanceMeters * 2.5) / 111_000.0
            var minLat = Double.POSITIVE_INFINITY
            var maxLat = Double.NEGATIVE_INFINITY
            var minLng = Double.POSITIVE_INFINITY
            var maxLng = Double.NEGATIVE_INFINITY
            for (pt in route) {
                if (pt.latitude < minLat) minLat = pt.latitude
                if (pt.latitude > maxLat) maxLat = pt.latitude
                if (pt.longitude < minLng) minLng = pt.longitude
                if (pt.longitude > maxLng) maxLng = pt.longitude
            }
            minLat -= degBuffer
            maxLat += degBuffer
            minLng -= degBuffer
            maxLng += degBuffer

            return cameras.mapNotNull { cam ->
                if (cam.lat < minLat || cam.lat > maxLat || cam.lng < minLng || cam.lng > maxLng) {
                    return@mapNotNull null
                }
                val dist = GeoMath.distanceToPolylineMeters(GeoCoord(cam.lat, cam.lng), route)
                if (!dist.isFinite() || dist > maxDistanceMeters) {
                    return@mapNotNull null
                }
                var nearestIdx = 0
                var bestDegSq = Double.POSITIVE_INFINITY
                for (i in route.indices) {
                    val dLat = cam.lat - route[i].latitude
                    val dLng = cam.lng - route[i].longitude
                    val degSq = dLat * dLat + dLng * dLng
                    if (degSq < bestDegSq) {
                        bestDegSq = degSq
                        nearestIdx = i
                    }
                }
                cam to nearestIdx
            }.sortedBy { it.second }.map { it.first }
        }

        // The server writes its text in Indonesian, so the UI derives English from the structured fields.
        fun weatherHeadline(data: RouteWeatherResponse): String {
            val condition = when (data.overallSeverity.lowercase(Locale.US)) {
                "severe" -> "Severe weather along the route"
                "rain" -> "Rain expected along the route"
                else -> "Weather along the route"
            }
            return data.maxRainProbability?.let { "$condition · up to $it% chance of rain" } ?: condition
        }

        fun floodStatusLabel(status: String): String = when (status.lowercase(Locale.US)) {
            "bahaya" -> "DANGER"
            "siaga" -> "ALERT"
            "waspada" -> "WARNING"
            else -> "NORMAL"
        }

        fun cameraAngleLabel(label: String): String = label
            .replace(Regex("^Kamera\\b"), "Camera")
            .replace(Regex("^Arah\\b"), "Toward")

        fun parseWeatherResponse(body: String): RouteWeatherResponse? {
            val root = JSONObject(body)
            if (root.has("ok") && !root.optBoolean("ok", false)) return null
            val arr = root.optJSONArray("checkpoints") ?: return null
            val checkpoints = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val lat = obj.optDoubleSafe("lat") ?: continue
                    val lng = obj.optDoubleSafe("lng") ?: continue
                    val arrival = obj.optJSONObject("arrivalWeather")
                    val current = obj.optJSONObject("forecast")?.optJSONObject("current")
                    val condition = arrival?.optString("conditionLabel")?.takeIf { it.isNotBlank() }
                        ?: current?.optString("conditionLabel").orEmpty()
                    val icon = arrival?.optString("icon")?.takeIf { it.isNotBlank() }
                        ?: current?.optString("icon").orEmpty()
                    val temp = arrival?.optDoubleSafe("temperature") ?: current?.optDoubleSafe("temperature")
                    val rainProb = if (arrival != null && arrival.has("precipitationProbability") && !arrival.isNull("precipitationProbability")) {
                        arrival.optInt("precipitationProbability")
                    } else null
                    add(
                        WeatherCheckpoint(
                            id = obj.optString("id").ifBlank { "cp-$i" },
                            role = obj.optString("role").ifBlank { "waypoint" },
                            label = obj.optString("label").ifBlank { obj.optString("role") },
                            lat = lat,
                            lng = lng,
                            etaMinutes = obj.optInt("etaMinutes", 0),
                            conditionLabel = condition,
                            icon = icon,
                            temperature = temp,
                            precipitationProbability = rainProb,
                            severity = obj.optString("severity").ifBlank { "normal" }
                        )
                    )
                }
            }
            if (checkpoints.isEmpty()) return null
            val summary = root.optJSONObject("summary")
            val maxRain = if (summary != null && summary.has("maxRainProbability") && !summary.isNull("maxRainProbability")) {
                summary.optInt("maxRainProbability")
            } else null
            return RouteWeatherResponse(
                fetchedAt = root.optString("fetchedAt"),
                overallSeverity = summary?.optString("overallSeverity")?.ifBlank { "normal" } ?: "normal",
                headline = summary?.optString("headline").orEmpty(),
                advisory = summary?.optString("advisory")?.takeIf { it.isNotBlank() && it != "null" },
                maxRainProbability = maxRain,
                checkpoints = checkpoints
            )
        }

        fun parseFloodResponse(body: String): List<FloodStation> {
            val root = JSONObject(body)
            if (root.has("ok") && !root.optBoolean("ok", false)) return emptyList()
            val arr = root.optJSONArray("stations") ?: return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val lat = obj.optDoubleSafe("lat") ?: continue
                    val lng = obj.optDoubleSafe("lng") ?: continue
                    val thresholdsArr = obj.optJSONArray("thresholds")
                    val thresholds = buildList {
                        if (thresholdsArr != null) {
                            for (t in 0 until thresholdsArr.length()) {
                                val tObj = thresholdsArr.optJSONObject(t) ?: continue
                                val tCm = tObj.optDoubleSafe("cm") ?: continue
                                add(FloodThreshold(label = tObj.optString("label"), cm = tCm))
                            }
                        }
                    }
                    add(
                        FloodStation(
                            id = obj.optString("id").ifBlank { "st-$i" },
                            name = obj.optString("name").ifBlank { "Water level station" },
                            river = obj.optString("river")?.takeIf { it.isNotBlank() && it != "null" },
                            area = obj.optString("area"),
                            lat = lat,
                            lng = lng,
                            cm = obj.optDoubleSafe("cm") ?: 0.0,
                            deltaCm = obj.optDoubleSafe("deltaCm"),
                            status = obj.optString("status").ifBlank { "none" },
                            thresholds = thresholds,
                            readAt = obj.optString("readAt"),
                            owner = obj.optString("owner")
                        )
                    )
                }
            }
        }

        fun parseCctvResponse(body: String): List<CctvRecord> {
            val root = JSONObject(body)
            val arr = root.optJSONArray("data") ?: return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val lat = obj.optDoubleSafe("lat") ?: continue
                    val lng = obj.optDoubleSafe("lng") ?: continue
                    val online = if (obj.has("online") && !obj.isNull("online")) obj.optBoolean("online") else null
                    add(
                        CctvRecord(
                            id = obj.optString("id").ifBlank { "cctv-$i" },
                            groupId = obj.optString("groupId"),
                            name = obj.optString("name").ifBlank { "CCTV" },
                            area = obj.optString("area"),
                            owner = obj.optString("owner"),
                            angleLabel = obj.optString("angleLabel"),
                            lat = lat,
                            lng = lng,
                            streamUrl = obj.optString("streamUrl"),
                            streamType = obj.optString("streamType").ifBlank { "image" },
                            sourceUrl = obj.optString("sourceUrl"),
                            region = obj.optString("region"),
                            online = online
                        )
                    )
                }
            }
        }

        fun parseRouteResponse(body: String, destinationName: String): MyRoutesRouteResult? {
            val root = JSONObject(body)
            val geometry = parseCoordArray(root.optJSONArray("coordinates"))
            if (geometry.size < 2) return null

            val stepsArr = root.optJSONArray("steps") ?: return null
            if (stepsArr.length() == 0) return null

            var hasStructuredManeuver = false
            val steps = buildList(stepsArr.length()) {
                for (i in 0 until stepsArr.length()) {
                    val stepObj = stepsArr.optJSONObject(i) ?: continue
                    val maneuverObj = stepObj.optJSONObject("maneuver")
                    if (maneuverObj != null) hasStructuredManeuver = true

                    val locObj = stepObj.optJSONObject("location")
                    val lat = locObj?.optDoubleSafe("lat")
                    val lng = locObj?.optDoubleSafe("lng")
                    val endCoord = if (lat != null && lng != null) {
                        GeoCoord(lat, lng)
                    } else {
                        geometry.last()
                    }
                    val exitRaw = when {
                        stepObj.has("exit") && !stepObj.isNull("exit") -> stepObj.optInt("exit")
                        maneuverObj != null && maneuverObj.has("exit") && !maneuverObj.isNull("exit") -> maneuverObj.optInt("exit")
                        else -> 0
                    }.coerceAtLeast(0)

                    val maneuver = TurnManeuver.fromMyRoutes(
                        type = maneuverObj?.optString("type"),
                        modifier = maneuverObj?.optString("modifier"),
                        exit = if (exitRaw > 0) exitRaw else null
                    )
                    val distanceMeters = stepObj.optJSONObject("distance")?.optDoubleSafe("meters") ?: 0.0
                    val street = stepObj.optString("roadName").takeIf { it.isNotBlank() }
                        ?: maneuver.label

                    add(
                        NavStep(
                            maneuver = maneuver,
                            distanceMeters = distanceMeters,
                            streetName = street,
                            endCoord = endCoord,
                            roundaboutExit = exitRaw
                        )
                    )
                }
            }
            if (!hasStructuredManeuver || steps.isEmpty()) return null

            val trafficSegments = parseTrafficSegments(root.optJSONArray("trafficSegments"))
            val summary = root.optJSONObject("summary")
            val totalMeters = summary?.optJSONObject("distance")?.optDoubleSafe("meters") ?: 0.0
            val totalSeconds = summary?.optJSONObject("duration")?.optDoubleSafe("seconds") ?: 0.0
            val engine = root.optString("engine").takeIf { it.isNotBlank() }
            val hasLiveTraffic = root.optBoolean("hasLiveTraffic", false)
            val typicalDuration = root.optDoubleSafe("typicalDurationSeconds")

            val route = RouteData(
                destinationName = destinationName,
                geometry = geometry,
                steps = steps,
                totalDistanceMeters = totalMeters,
                totalDurationSeconds = totalSeconds,
                trafficSegments = trafficSegments,
                engine = engine,
                hasLiveTraffic = hasLiveTraffic,
                typicalDurationSeconds = typicalDuration
            )
            return MyRoutesRouteResult(
                route = route,
                engine = engine,
                hasLiveTraffic = hasLiveTraffic,
                typicalDurationSeconds = typicalDuration
            )
        }

        private fun parseTrafficSegments(arr: JSONArray?): List<TrafficSegment> {
            if (arr == null || arr.length() == 0) return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val coords = parseCoordArray(obj.optJSONArray("coordinates"))
                    if (coords.size < 2) continue
                    val congestion = obj.optString("congestion").ifBlank { "unknown" }
                    val rawColor = obj.optString("color").trim()
                    val colorHex = if (rawColor.matches(Regex("^#[0-9a-fA-F]{6}$"))) {
                        rawColor
                    } else {
                        colorForCongestion(congestion)
                    }
                    add(
                        TrafficSegment(
                            coordinates = coords,
                            congestion = congestion,
                            colorHex = colorHex,
                            distanceMeters = obj.optDoubleSafe("distance") ?: 0.0,
                            durationSeconds = obj.optDoubleSafe("duration") ?: 0.0
                        )
                    )
                }
            }
        }

        fun colorForCongestion(congestion: String): String = when (congestion.lowercase(Locale.US)) {
            "low", "free", "smooth", "lancar" -> "#22C55E"
            "moderate", "medium", "sedang" -> "#EAB308"
            "heavy", "slow", "padat" -> "#F97316"
            "severe", "closed", "jam", "macet" -> "#DC2626"
            else -> "#0F766E"
        }

        private fun parseCoordArray(arr: JSONArray?): List<GeoCoord> {
            if (arr == null || arr.length() == 0) return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val lat = obj.optDoubleSafe("lat") ?: continue
                    val lng = obj.optDoubleSafe("lng") ?: continue
                    add(GeoCoord(lat, lng))
                }
            }
        }

        private fun JSONObject.optDoubleSafe(key: String): Double? {
            if (!has(key) || isNull(key)) return null
            val raw = opt(key)
            return when (raw) {
                is Number -> raw.toDouble().takeIf { it.isFinite() }
                is String -> raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
                else -> null
            }
        }

        private fun roundCoord2(value: Double): String = String.format(Locale.US, "%.2f", value)
        private fun roundCoord4(value: Double): String = String.format(Locale.US, "%.4f", value)
    }
}
