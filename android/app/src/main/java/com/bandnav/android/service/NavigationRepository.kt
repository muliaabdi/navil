package com.bandnav.android.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import com.bandnav.android.data.GeocodingService
import com.bandnav.android.data.RoutingService
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavStep
import com.bandnav.android.model.NavUiState
import com.bandnav.android.model.PlaceResult
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.TurnManeuver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class NavigationRepository(
    context: Context,
    private val geocodingService: GeocodingService = GeocodingService(),
    private val routingService: RoutingService = RoutingService(),
    private val repoScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val onLog: (String) -> Unit = {}
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val _state = MutableStateFlow(NavUiState())
    val state: StateFlow<NavUiState> = _state.asStateFlow()

    private val _isSimulating = MutableStateFlow(false)
    val isSimulating: StateFlow<Boolean> = _isSimulating.asStateFlow()

    private val offRouteTracker = OffRouteTracker()
    private var activeDestination: PlaceResult? = null
    private var rerouteJob: Job? = null
    private var stepIndex = 0
    private var listening = false
    private var simulationJob: Job? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            onNewLocation(location)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    @SuppressLint("MissingPermission")
    fun startLocationUpdates() {
        if (listening) return
        listening = true
        runCatching {
            val lastGps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val lastNet = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            (lastGps ?: lastNet)?.let { onNewLocation(it) }

            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1_000L,
                    1f,
                    locationListener
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    2_000L,
                    3f,
                    locationListener
                )
            }
        }.onFailure { err ->
            _state.update { it.copy(errorMessage = "GPS error: ${err.message}") }
        }
    }

    fun stopLocationUpdates() {
        if (!listening) return
        listening = false
        runCatching { locationManager.removeUpdates(locationListener) }
    }

    suspend fun searchPlaces(query: String) {
        _state.update { it.copy(isSearching = true, errorMessage = null) }
        runCatching {
            geocodingService.search(query, _state.value.location)
        }.onSuccess { results ->
            _state.update { it.copy(isSearching = false, searchResults = results) }
        }.onFailure { err ->
            _state.update { it.copy(isSearching = false, errorMessage = "Search failed: ${err.message}") }
        }
    }

    fun clearSearchResults() {
        _state.update { it.copy(searchResults = emptyList()) }
    }

    suspend fun startRouteTo(place: PlaceResult) {
        val origin = _state.value.location
        if (origin == null) {
            _state.update { it.copy(errorMessage = "GPS location not available yet. Check that location permission is granted.") }
            return
        }
        _state.update { it.copy(searchResults = emptyList(), errorMessage = null, isRerouting = false) }
        runCatching {
            routingService.calculateRoute(origin, place.coord, place.name)
        }.onSuccess { route ->
            activeDestination = place
            offRouteTracker.resetAll()
            stepIndex = if (route.steps.size > 1) 1 else 0
            _state.update {
                it.copy(
                    activeRoute = route,
                    isNavigating = true,
                    isRerouting = false,
                    currentStep = resolveCurrentStep(route, origin)
                )
            }
        }.onFailure { err ->
            _state.update { it.copy(errorMessage = "Route calculation failed: ${err.message}") }
        }
    }

    fun stopNavigation() {
        stopSimulation()
        rerouteJob?.cancel()
        rerouteJob = null
        activeDestination = null
        offRouteTracker.resetAll()
        stepIndex = 0
        _state.update {
            it.copy(activeRoute = null, currentStep = null, isNavigating = false, isRerouting = false)
        }
    }

    /**
     * Simulates movement along the active route, or runs a 7-maneuver demo loop if no route is set.
     * Feeds the same StateFlow used by the UI and app-scoped Mi Band streamer.
     */
    fun startSimulation(scope: CoroutineScope) {
        stopSimulation()
        _isSimulating.value = true
        val existingRoute = _state.value.activeRoute
        val route = if (existingRoute != null && existingRoute.geometry.size >= 2) {
            existingRoute
        } else {
            buildDemoRoute(_state.value.location ?: GeoCoord(-6.9175, 107.6191))
        }

        stepIndex = 0
        _state.update {
            it.copy(
                activeRoute = route,
                isNavigating = true,
                errorMessage = null,
                currentStep = resolveCurrentStep(route, route.geometry.first())
            )
        }

        simulationJob = scope.launch {
            val isDemo = existingRoute == null
            if (isDemo) {
                var idx = 0
                while (isActive) {
                    val stepIdx = idx % route.steps.size
                    val step = route.steps[stepIdx]
                    val fromCoord = route.geometry[stepIdx]
                    val toCoord = step.endCoord
                    val segBearing = if (distanceMeters(fromCoord, toCoord) > 1.0) {
                        bearingDegrees(fromCoord, toCoord)
                    } else {
                        _state.value.headingDegrees
                    }
                    val dists = listOf(180.0, 110.0, 45.0)
                    val fracs = listOf(0.15, 0.50, 0.82)
                    for (j in dists.indices) {
                        if (!isActive) break
                        val f = fracs[j]
                        val interp = GeoCoord(
                            fromCoord.latitude + (toCoord.latitude - fromCoord.latitude) * f,
                            fromCoord.longitude + (toCoord.longitude - fromCoord.longitude) * f
                        )
                        _state.update {
                            it.copy(
                                location = interp,
                                headingDegrees = segBearing,
                                speedKmh = if (step.maneuver == TurnManeuver.ARRIVE) 0 else 36,
                                isNavigating = true,
                                currentStep = step.copy(distanceMeters = dists[j])
                            )
                        }
                        delay(1_500L)
                    }
                    idx++
                }
            } else {
                val points = route.geometry
                for (i in points.indices) {
                    if (!isActive) break
                    val coord = points[i]
                    val next = points.getOrNull(i + 1)
                    val bearing = next?.let { bearingDegrees(coord, it) } ?: _state.value.headingDegrees
                    val speed = if (i == points.lastIndex) 0 else 36
                    val step = resolveCurrentStep(route, coord)
                    _state.update {
                        it.copy(
                            location = coord,
                            speedKmh = speed,
                            headingDegrees = bearing,
                            isNavigating = true,
                            currentStep = step
                        )
                    }
                    delay(1_200L)
                }
                _isSimulating.value = false
            }
        }
    }

    fun stopSimulation() {
        simulationJob?.cancel()
        simulationJob = null
        _isSimulating.value = false
    }

    private fun buildDemoRoute(origin: GeoCoord): RouteData {
        // Synthetic staircase whose actual polyline turns match each maneuver label 1:1.
        val p1 = GeoCoord(origin.latitude + 0.0012, origin.longitude)          // North
        val p2 = GeoCoord(origin.latitude + 0.0012, origin.longitude + 0.0012) // East (Right from North)
        val p3 = GeoCoord(origin.latitude + 0.0024, origin.longitude + 0.0012) // North (Left from East)
        val p4 = GeoCoord(origin.latitude + 0.0036, origin.longitude + 0.0012) // North (Straight)
        val p5 = GeoCoord(origin.latitude + 0.0036, origin.longitude)          // West (Left from North)
        val p6 = GeoCoord(origin.latitude + 0.0026, origin.longitude - 0.0008) // SW (Slight Left from West)
        val p7 = GeoCoord(origin.latitude + 0.0034, origin.longitude - 0.0002) // NE (U-turn back)
        val steps = listOf(
            NavStep(TurnManeuver.TURN_RIGHT, 133.0, "Jl. Asia Afrika", p1),
            NavStep(TurnManeuver.TURN_LEFT, 133.0, "Jl. Braga", p2),
            NavStep(TurnManeuver.STRAIGHT, 133.0, "Jl. Naripan", p3),
            NavStep(TurnManeuver.TURN_LEFT, 133.0, "Jl. Tamblong", p4),
            NavStep(TurnManeuver.SLIGHT_LEFT, 133.0, "Jl. Lembong", p5),
            NavStep(TurnManeuver.U_TURN, 140.0, "Jl. Merdeka", p6),
            NavStep(TurnManeuver.ARRIVE, 110.0, "Tujuan Simulasi", p7)
        )
        return RouteData(
            destinationName = "Simulasi Rute (Demo)",
            geometry = listOf(origin, p1, p2, p3, p4, p5, p6, p7),
            steps = steps,
            totalDistanceMeters = 915.0,
            totalDurationSeconds = 120.0
        )
    }

    private fun bearingDegrees(from: GeoCoord, to: GeoCoord): Float {
        val lat1 = Math.toRadians(from.latitude)
        val lat2 = Math.toRadians(to.latitude)
        val dLon = Math.toRadians(to.longitude - from.longitude)
        val y = kotlin.math.sin(dLon) * kotlin.math.cos(lat2)
        val x = kotlin.math.cos(lat1) * kotlin.math.sin(lat2) -
            kotlin.math.sin(lat1) * kotlin.math.cos(lat2) * kotlin.math.cos(dLon)
        return ((Math.toDegrees(kotlin.math.atan2(y, x)) + 360.0) % 360.0).toFloat()
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    private fun onNewLocation(location: Location) {
        if (_isSimulating.value) return
        val coord = GeoCoord(location.latitude, location.longitude)
        val speedKmh = (location.speed.coerceAtLeast(0f) * 3.6f).roundToInt()
        val heading = if (location.hasBearing()) location.bearing else _state.value.headingDegrees
        val current = _state.value
        val route = current.activeRoute
        val step = if (route != null && current.isNavigating) {
            resolveCurrentStep(route, coord)
        } else {
            null
        }
        _state.update {
            it.copy(
                location = coord,
                speedKmh = speedKmh,
                headingDegrees = heading,
                currentStep = step
            )
        }

        val dest = activeDestination
        if (route != null && dest != null && current.isNavigating) {
            val acc = if (location.hasAccuracy()) location.accuracy else null
            val shouldReroute = offRouteTracker.shouldTriggerReroute(
                point = coord,
                polyline = route.geometry,
                accuracyMeters = acc,
                nowMs = System.currentTimeMillis(),
                isRerouting = _state.value.isRerouting
            )
            if (shouldReroute) {
                triggerReroute(origin = coord, destination = dest)
            }
        }
    }

    private fun triggerReroute(origin: GeoCoord, destination: PlaceResult) {
        if (_state.value.isRerouting) return
        _state.update { it.copy(isRerouting = true) }
        onLog("Off-route detected (>45 m). Rerouting to ${destination.name}...")
        rerouteJob = repoScope.launch {
            runCatching {
                routingService.calculateRoute(origin, destination.coord, destination.name)
            }.onSuccess { newRoute ->
                if (!_state.value.isNavigating || activeDestination != destination) {
                    _state.update { it.copy(isRerouting = false) }
                    return@onSuccess
                }
                val latestLoc = _state.value.location ?: origin
                stepIndex = if (newRoute.steps.size > 1) 1 else 0
                offRouteTracker.reset()
                _state.update {
                    it.copy(
                        activeRoute = newRoute,
                        currentStep = resolveCurrentStep(newRoute, latestLoc),
                        isRerouting = false,
                        errorMessage = null
                    )
                }
                onLog("Rerouted (${formatDistance(newRoute.totalDistanceMeters)} remaining).")
            }.onFailure { err ->
                // Keep existing activeRoute alive when offline so navigation does not blank out.
                _state.update { it.copy(isRerouting = false) }
                onLog("Reroute skipped (offline): ${err.message}")
            }
        }
    }

    private fun formatDistance(meters: Double): String =
        com.bandnav.android.model.formatDistanceMeters(meters)

    private fun resolveCurrentStep(route: RouteData, user: GeoCoord): NavStep? {
        if (route.steps.isEmpty()) return null
        if (stepIndex < route.steps.lastIndex) {
            val d = distanceMeters(user, route.steps[stepIndex].endCoord)
            if (d < 20.0) stepIndex++
        }
        val active = route.steps[stepIndex.coerceIn(0, route.steps.lastIndex)]
        return active.copy(distanceMeters = distanceMeters(user, active.endCoord))
    }

    private fun distanceMeters(a: GeoCoord, b: GeoCoord): Double {
        val out = FloatArray(1)
        Location.distanceBetween(a.latitude, a.longitude, b.latitude, b.longitude, out)
        return out[0].toDouble()
    }
}
