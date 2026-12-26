package com.bandnav.android.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import com.bandnav.android.BandConstants
import com.bandnav.android.data.GeocodingService
import com.bandnav.android.data.RoutingService
import com.bandnav.android.data.SharedPlaceResolver
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavStep
import com.bandnav.android.model.NavUiState
import com.bandnav.android.model.PlaceResult
import com.bandnav.android.model.RouteData
import com.bandnav.android.model.TravelMode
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
    private val preferences: BandPreferences,
    private val geocodingService: GeocodingService = GeocodingService(),
    private val routingService: RoutingService = RoutingService(),
    private val sharedPlaceResolver: SharedPlaceResolver = SharedPlaceResolver(),
    private val repoScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val onLog: (String) -> Unit = {}
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val _state = MutableStateFlow(NavUiState(northUpLocked = preferences.northUpLocked))
    val state: StateFlow<NavUiState> = _state.asStateFlow()

    private val _isSimulating = MutableStateFlow(false)
    val isSimulating: StateFlow<Boolean> = _isSimulating.asStateFlow()

    private val offRouteTracker = OffRouteTracker()
    private val turnProgressPolicy = TurnProgressPolicy()
    private val compassTracker = CompassHeadingTracker(context) { azimuthDeg ->
        onCompassHeading(azimuthDeg)
    }
    private var activeDestination: PlaceResult? = null
    private var rerouteJob: Job? = null
    // Bumped on every new route request and on stop, so a slow response cannot overwrite a newer one.
    private var routeRequestId = 0
    private var stepIndex = 0
    private val turnPassDetector = TurnPassDetector()
    private var listening = false
    private var simulationJob: Job? = null
    private var currentSpeedMs = 0f
    private var lastGpsBearing: Float? = null
    private var compassAzimuth: Float? = null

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
        compassTracker.start()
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
        compassTracker.stop()
        compassAzimuth = null
        runCatching { locationManager.removeUpdates(locationListener) }
    }

    fun setNorthUpLocked(locked: Boolean) {
        preferences.northUpLocked = locked
        _state.update { current ->
            val nextHeading = if (locked) {
                0f
            } else {
                resolveEffectiveHeading(current.location, current.activeRoute)
            }
            current.copy(northUpLocked = locked, headingDegrees = nextHeading)
        }
    }

    private fun onCompassHeading(azimuthDeg: Float) {
        compassAzimuth = azimuthDeg
        if (_isSimulating.value || preferences.northUpLocked) return
        if (currentSpeedMs < BandConstants.COMPASS_MAX_SPEED_MS || preferences.travelMode == TravelMode.WALK) {
            _state.update { it.copy(headingDegrees = azimuthDeg) }
        }
    }

    suspend fun searchPlaces(query: String) = showSearchResults {
        geocodingService.search(query, _state.value.location)
    }

    /** Lists the shared destination so one tap starts the route. */
    suspend fun searchSharedPlace(sharedText: String) = showSearchResults {
        val place = sharedPlaceResolver.resolve(sharedText)
        val coord = place.coord
        if (coord != null) {
            listOf(PlaceResult(place.name ?: "Shared location", "Shared from Maps", coord))
        } else {
            val name = checkNotNull(place.name) { "no place found in the shared text" }
            geocodingService.search(name, _state.value.location)
                .ifEmpty { error("no match for $name") }
        }
    }

    private suspend fun showSearchResults(search: suspend () -> List<PlaceResult>) {
        _state.update { it.copy(isSearching = true, errorMessage = null) }
        runCatching {
            search()
        }.onSuccess { results ->
            _state.update { it.copy(isSearching = false, searchResults = results) }
        }.onFailure { err ->
            _state.update { it.copy(isSearching = false, errorMessage = "Search failed: ${err.message}") }
        }
    }

    fun clearSearchResults() {
        _state.update { it.copy(searchResults = emptyList()) }
    }

    val travelMode: TravelMode get() = preferences.travelMode

    suspend fun setTravelMode(mode: TravelMode) {
        if (mode == preferences.travelMode) return
        preferences.travelMode = mode
        val destination = activeDestination ?: return
        if (!_state.value.isNavigating) return
        stopSimulation()
        rerouteJob?.cancel()
        startRouteTo(destination)
    }

    suspend fun startRouteTo(place: PlaceResult) {
        val origin = _state.value.location
        if (origin == null) {
            _state.update { it.copy(errorMessage = "GPS location not available yet. Check that location permission is granted.") }
            return
        }
        _state.update { it.copy(searchResults = emptyList(), errorMessage = null, isRerouting = false) }
        val requestId = ++routeRequestId
        runCatching {
            routingService.calculateRoute(origin, place.coord, place.name, preferences.travelMode)
        }.onSuccess { route ->
            if (requestId != routeRequestId) return@onSuccess
            activeDestination = place
            offRouteTracker.resetAll()
            turnProgressPolicy.reset()
            stepIndex = if (route.steps.size > 1) 1 else 0
            val step = resolveCurrentStep(route, origin)
            val proj = RouteProgressProjector.project(route, origin)
            _state.update {
                it.copy(
                    activeRoute = route,
                    isNavigating = true,
                    isRerouting = false,
                    currentStep = step,
                    headingDegrees = resolveEffectiveHeading(origin, route, proj.segmentBearingDegrees),
                    remainingDistanceMeters = proj.remainingDistanceMeters,
                    etaSeconds = proj.etaSeconds,
                    turnProgress = computeTurnProgress(step),
                    isOffRoute = false,
                    offRouteMeters = 0,
                    northUpLocked = preferences.northUpLocked
                )
            }
        }.onFailure { err ->
            if (requestId != routeRequestId) return@onFailure
            _state.update { it.copy(errorMessage = "Route calculation failed: ${err.message}") }
        }
    }

    fun stopNavigation() {
        routeRequestId++
        stopSimulation()
        rerouteJob?.cancel()
        rerouteJob = null
        activeDestination = null
        offRouteTracker.resetAll()
        turnProgressPolicy.reset()
        stepIndex = 0
        _state.update {
            it.copy(
                activeRoute = null,
                currentStep = null,
                isNavigating = false,
                isRerouting = false,
                remainingDistanceMeters = 0.0,
                etaSeconds = 0.0,
                turnProgress = -1,
                isOffRoute = false,
                offRouteMeters = 0
            )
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
        turnProgressPolicy.reset()
        val startCoord = route.geometry.first()
        val initialStep = resolveCurrentStep(route, startCoord)
        val initialProj = RouteProgressProjector.project(route, startCoord)
        _state.update {
            it.copy(
                activeRoute = route,
                isNavigating = true,
                errorMessage = null,
                currentStep = initialStep,
                remainingDistanceMeters = initialProj.remainingDistanceMeters,
                etaSeconds = initialProj.etaSeconds,
                turnProgress = computeTurnProgress(initialStep),
                isOffRoute = false,
                offRouteMeters = 0,
                northUpLocked = preferences.northUpLocked
            )
        }

        simulationJob = scope.launch {
            val isDemo = existingRoute == null
            if (isDemo) {
                var idx = 0
                while (isActive) {
                    val stepIdx = idx % route.steps.size
                    stepIndex = stepIdx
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
                        val simStep = step.copy(distanceMeters = dists[j])
                        val proj = RouteProgressProjector.project(route, interp)
                        _state.update {
                            it.copy(
                                location = interp,
                                headingDegrees = if (preferences.northUpLocked) 0f else segBearing,
                                speedKmh = if (step.maneuver == TurnManeuver.ARRIVE) 0 else SIMULATION_SPEED_KMH,
                                isNavigating = true,
                                currentStep = simStep,
                                remainingDistanceMeters = proj.remainingDistanceMeters,
                                etaSeconds = proj.etaSeconds,
                                turnProgress = computeTurnProgress(simStep),
                                isOffRoute = false,
                                offRouteMeters = 0,
                                northUpLocked = preferences.northUpLocked
                            )
                        }
                        delay(1_500L)
                    }
                    idx++
                }
            } else {
                val points = route.geometry
                val strideMeters = SIMULATION_SPEED_KMH / 3.6 * SIMULATION_TICK_MS / 1000.0
                var segment = 0
                var offsetMeters = 0.0
                while (isActive && segment < points.lastIndex) {
                    val from = points[segment]
                    val to = points[segment + 1]
                    val length = distanceMeters(from, to)
                    if (offsetMeters >= length) {
                        offsetMeters -= length
                        segment++
                        continue
                    }
                    val fraction = offsetMeters / length
                    publishSimulatedPosition(
                        route,
                        GeoCoord(
                            from.latitude + (to.latitude - from.latitude) * fraction,
                            from.longitude + (to.longitude - from.longitude) * fraction
                        ),
                        bearingDegrees(from, to),
                        SIMULATION_SPEED_KMH
                    )
                    delay(SIMULATION_TICK_MS)
                    offsetMeters += strideMeters
                }
                if (isActive) {
                    publishSimulatedPosition(route, points.last(), _state.value.headingDegrees, 0)
                }
                _isSimulating.value = false
            }
        }
    }

    private fun publishSimulatedPosition(route: RouteData, coord: GeoCoord, heading: Float, speedKmh: Int) {
        val step = resolveCurrentStep(route, coord)
        val proj = RouteProgressProjector.project(route, coord)
        _state.update {
            it.copy(
                location = coord,
                speedKmh = speedKmh,
                headingDegrees = if (preferences.northUpLocked) 0f else heading,
                isNavigating = true,
                currentStep = step,
                remainingDistanceMeters = proj.remainingDistanceMeters,
                etaSeconds = proj.etaSeconds,
                turnProgress = computeTurnProgress(step),
                isOffRoute = false,
                offRouteMeters = 0,
                northUpLocked = preferences.northUpLocked
            )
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
            NavStep(TurnManeuver.ARRIVE, 110.0, "Demo Destination", p7)
        )
        return RouteData(
            destinationName = "Demo Route",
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
        currentSpeedMs = location.speed.coerceAtLeast(0f)
        if (location.hasBearing()) {
            lastGpsBearing = location.bearing
        }
        val speedKmh = (currentSpeedMs * 3.6f).roundToInt()
        val current = _state.value
        val route = current.activeRoute
        val acc = if (location.hasAccuracy()) location.accuracy else null

        if (route != null && current.isNavigating) {
            val step = resolveCurrentStep(route, coord)
            val proj = RouteProgressProjector.project(route, coord)
            val polyDist = if (route.geometry.size >= 2) {
                OffRouteDetector.distanceToPolylineMeters(coord, route.geometry)
            } else {
                0.0
            }
            val offRoute = (acc == null || acc <= MAX_OFF_ROUTE_ACCURACY_M) &&
                polyDist > BandConstants.OFF_ROUTE_ALERT_METERS
            val offRouteM = if (offRoute) polyDist.roundToInt() else 0
            val heading = resolveEffectiveHeading(coord, route, proj.segmentBearingDegrees)
            _state.update {
                it.copy(
                    location = coord,
                    speedKmh = speedKmh,
                    headingDegrees = heading,
                    currentStep = step,
                    remainingDistanceMeters = proj.remainingDistanceMeters,
                    etaSeconds = proj.etaSeconds,
                    turnProgress = computeTurnProgress(step),
                    isOffRoute = offRoute,
                    offRouteMeters = offRouteM,
                    northUpLocked = preferences.northUpLocked
                )
            }

            val dest = activeDestination
            if (dest != null) {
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
        } else {
            val heading = resolveEffectiveHeading(coord, null)
            _state.update {
                it.copy(
                    location = coord,
                    speedKmh = speedKmh,
                    headingDegrees = heading,
                    currentStep = null,
                    remainingDistanceMeters = 0.0,
                    etaSeconds = 0.0,
                    turnProgress = -1,
                    isOffRoute = false,
                    offRouteMeters = 0,
                    northUpLocked = preferences.northUpLocked
                )
            }
        }
    }

    private fun triggerReroute(origin: GeoCoord, destination: PlaceResult) {
        if (_state.value.isRerouting) return
        _state.update { it.copy(isRerouting = true) }
        onLog("Off-route detected (>45 m). Rerouting to ${destination.name}...")
        rerouteJob = repoScope.launch {
            runCatching {
                routingService.calculateRoute(origin, destination.coord, destination.name, preferences.travelMode)
            }.onSuccess { newRoute ->
                if (!_state.value.isNavigating || activeDestination != destination) {
                    _state.update { it.copy(isRerouting = false) }
                    return@onSuccess
                }
                val latestLoc = _state.value.location ?: origin
                stepIndex = if (newRoute.steps.size > 1) 1 else 0
                offRouteTracker.reset()
                turnProgressPolicy.reset()
                val step = resolveCurrentStep(newRoute, latestLoc)
                val proj = RouteProgressProjector.project(newRoute, latestLoc)
                _state.update {
                    it.copy(
                        activeRoute = newRoute,
                        currentStep = step,
                        headingDegrees = resolveEffectiveHeading(latestLoc, newRoute, proj.segmentBearingDegrees),
                        remainingDistanceMeters = proj.remainingDistanceMeters,
                        etaSeconds = proj.etaSeconds,
                        turnProgress = computeTurnProgress(step),
                        isOffRoute = false,
                        offRouteMeters = 0,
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

    private fun resolveEffectiveHeading(
        coord: GeoCoord?,
        route: RouteData?,
        fallbackSegmentBearing: Float? = null
    ): Float {
        if (preferences.northUpLocked) return 0f
        val compass = compassAzimuth ?: compassTracker.latestAzimuthDegrees
        if ((currentSpeedMs < BandConstants.COMPASS_MAX_SPEED_MS || preferences.travelMode == TravelMode.WALK) && compass != null) {
            return compass
        }
        lastGpsBearing?.let { return it }
        compass?.let { return it }
        if (fallbackSegmentBearing != null) return fallbackSegmentBearing
        if (coord != null && route != null) {
            RouteProgressProjector.project(route, coord).segmentBearingDegrees?.let { return it }
        }
        return _state.value.headingDegrees
    }

    private fun computeTurnProgress(step: NavStep?): Int {
        if (step == null) return -1
        return turnProgressPolicy.resolve("${stepIndex}_${step.maneuver.name}_${step.streetName}", step.distanceMeters)
    }

    private fun formatDistance(meters: Double): String =
        com.bandnav.android.model.formatDistanceMeters(meters)

    private fun resolveCurrentStep(route: RouteData, user: GeoCoord): NavStep? {
        if (route.steps.isEmpty()) return null
        if (stepIndex < route.steps.lastIndex) {
            val d = distanceMeters(user, route.steps[stepIndex].endCoord)
            if (turnPassDetector.isPassed(route.steps[stepIndex], d)) stepIndex++
        }
        val active = route.steps[stepIndex.coerceIn(0, route.steps.lastIndex)]
        return active.copy(distanceMeters = distanceMeters(user, active.endCoord))
    }

    private fun distanceMeters(a: GeoCoord, b: GeoCoord): Double {
        val out = FloatArray(1)
        Location.distanceBetween(a.latitude, a.longitude, b.latitude, b.longitude, out)
        return out[0].toDouble()
    }

    private companion object {
        const val SIMULATION_SPEED_KMH = 20
        const val SIMULATION_TICK_MS = 1_200L
        const val MAX_OFF_ROUTE_ACCURACY_M = 40f
    }
}
