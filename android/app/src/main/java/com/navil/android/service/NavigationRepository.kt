package com.navil.android.service

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import com.navil.android.BandConstants
import com.navil.android.data.GeocodingService
import com.navil.android.data.GoogleMapsWebViewResolver
import com.navil.android.data.RoutingService
import com.navil.android.data.SavedPlacesStore
import com.navil.android.data.SharedPlaceResolver
import com.navil.android.model.GeoCoord
import com.navil.android.model.NavStep
import com.navil.android.model.NavUiState
import com.navil.android.model.PlaceResult
import com.navil.android.model.RouteData
import com.navil.android.model.TravelMode
import com.navil.android.model.TurnManeuver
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
    private val sharedPlaceResolver: SharedPlaceResolver = defaultSharedPlaceResolver(context),
    private val repoScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val onLog: (String) -> Unit = {},
    private val onLocationUpdate: (Location) -> Unit = {}
) {
    val savedPlacesStore: SavedPlacesStore = SavedPlacesStore(context)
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
    private var currentViaPoints: List<PlaceResult> = emptyList()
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
        if (currentSpeedMs < BandConstants.COMPASS_MAX_SPEED_MS || preferences.travelMode.isOnFoot) {
            _state.update { it.copy(headingDegrees = azimuthDeg) }
        }
    }

    suspend fun searchPlaces(query: String) = showSearchResults {
        geocodingService.search(query, _state.value.location)
    }

    /** Extracts only coordinates from a shared Maps link and places a temporary marker. */
    suspend fun searchSharedPlace(sharedText: String) {
        _state.update { it.copy(isSearching = true, errorMessage = null, searchResults = emptyList()) }
        runCatching {
            val place = sharedPlaceResolver.resolve(sharedText)
            val coord = checkNotNull(place.coord) { "no coordinates found in the shared link" }
            PlaceResult(
                name = place.name?.takeIf { it.isNotBlank() } ?: "Shared location",
                subtitle = "Shared from Maps",
                coord = coord
            )
        }.onSuccess { marker ->
            _state.update {
                it.copy(
                    isSearching = false,
                    searchResults = emptyList(),
                    sharedMarker = marker,
                    errorMessage = null
                )
            }
        }.onFailure { err ->
            _state.update {
                it.copy(
                    isSearching = false,
                    searchResults = emptyList(),
                    errorMessage = "Could not read shared coordinates: ${err.message}"
                )
            }
        }
    }

    fun clearSharedMarker() {
        _state.update { it.copy(sharedMarker = null) }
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
        recalculateActiveRoute()
    }

    val avoidTolls: Boolean get() = preferences.avoidTolls

    suspend fun setAvoidTolls(avoid: Boolean) {
        if (avoid == preferences.avoidTolls) return
        preferences.avoidTolls = avoid
        if (preferences.travelMode == TravelMode.CAR) recalculateActiveRoute()
    }

    private suspend fun recalculateActiveRoute() {
        val destination = activeDestination ?: return
        if (!_state.value.isNavigating) return
        stopSimulation()
        rerouteJob?.cancel()
        startRouteTo(destination)
    }

    /** Swaps the active route with the next alternative the router offered. */
    fun useAlternativeRoute() {
        val current = _state.value.activeRoute ?: return
        val next = current.alternatives.firstOrNull() ?: return
        val origin = _state.value.location ?: return
        stopSimulation()
        offRouteTracker.resetAll()
        applyRoute(next.copy(alternatives = current.alternatives.drop(1) + current.copy(alternatives = emptyList())), origin)
    }

    private fun applyRoute(route: RouteData, position: GeoCoord) {
        turnProgressPolicy.reset()
        stepIndex = if (route.steps.size > 1) 1 else 0
        val step = resolveCurrentStep(route, position)
        val nextStep = resolveNextStep(route)
        val proj = RouteProgressProjector.project(route, position)
        _state.update {
            it.copy(
                activeRoute = route,
                isNavigating = true,
                isRerouting = false,
                errorMessage = null,
                currentStep = step,
                nextStep = nextStep,
                headingDegrees = resolveEffectiveHeading(position, route, proj.segmentBearingDegrees),
                remainingDistanceMeters = proj.remainingDistanceMeters,
                etaSeconds = proj.etaSeconds,
                turnProgress = computeTurnProgress(step),
                isOffRoute = false,
                offRouteMeters = 0,
                northUpLocked = preferences.northUpLocked,
                viaPoints = currentViaPoints,
                activeDestination = activeDestination
            )
        }
    }

    private suspend fun requestRoute(
        origin: GeoCoord,
        destination: PlaceResult,
        viaPoints: List<PlaceResult> = currentViaPoints
    ): RouteData =
        routingService.calculateRoute(
            origin = origin,
            destination = destination.coord,
            destinationName = destination.name,
            mode = preferences.travelMode,
            avoidTolls = preferences.avoidTolls,
            viaPoints = viaPoints.map { it.coord },
            useMyRoutes = preferences.myRoutesEnabled && preferences.showTrafficLayer
        )

    suspend fun startRouteTo(place: PlaceResult, clearSharedMarker: Boolean = true) {
        val origin = _state.value.location
        if (origin == null) {
            _state.update { it.copy(errorMessage = "GPS location not available yet. Check that location permission is granted.") }
            return
        }
        _state.update { it.copy(searchResults = emptyList(), errorMessage = null, isRerouting = false) }
        val requestId = ++routeRequestId
        val stops = currentViaPoints
        runCatching {
            requestRoute(origin, place, stops)
        }.onSuccess { route ->
            if (requestId != routeRequestId) return@onSuccess
            activeDestination = place
            savedPlacesStore.recordRecent(place)
            offRouteTracker.resetAll()
            if (clearSharedMarker) {
                _state.update { it.copy(sharedMarker = null) }
            }
            applyRoute(route, origin)
        }.onFailure { err ->
            if (err is kotlinx.coroutines.CancellationException) throw err
            if (requestId != routeRequestId) return@onFailure
            _state.update { it.copy(errorMessage = "Route calculation failed: ${err.message}") }
        }
    }

    suspend fun addViaStop(place: PlaceResult) {
        currentViaPoints = currentViaPoints + place
        _state.update { it.copy(viaPoints = currentViaPoints, searchResults = emptyList()) }
        recalculateActiveRoute()
    }

    suspend fun removeViaStop(index: Int) {
        if (index !in currentViaPoints.indices) return
        currentViaPoints = currentViaPoints.toMutableList().apply { removeAt(index) }
        _state.update { it.copy(viaPoints = currentViaPoints) }
        recalculateActiveRoute()
    }

    suspend fun clearViaStops() {
        if (currentViaPoints.isEmpty()) return
        currentViaPoints = emptyList()
        _state.update { it.copy(viaPoints = emptyList()) }
        recalculateActiveRoute()
    }

    suspend fun skipNextWaypoint() {
        if (currentViaPoints.isEmpty()) return
        removeViaStop(0)
    }

    fun stopNavigation() {
        routeRequestId++
        stopSimulation()
        rerouteJob?.cancel()
        rerouteJob = null
        activeDestination = null
        currentViaPoints = emptyList()
        offRouteTracker.resetAll()
        turnProgressPolicy.reset()
        stepIndex = 0
        _state.update {
            it.copy(
                activeRoute = null,
                currentStep = null,
                nextStep = null,
                isNavigating = false,
                isRerouting = false,
                remainingDistanceMeters = 0.0,
                etaSeconds = 0.0,
                turnProgress = -1,
                isOffRoute = false,
                offRouteMeters = 0,
                viaPoints = emptyList(),
                activeDestination = null
            )
        }
    }

    /**
     * Simulates movement along the active route, routes to a pending shared marker first if present,
     * or runs a 7-maneuver demo loop if neither is set.
     * Feeds the same StateFlow used by the UI and app-scoped Mi Band streamer.
     */
    fun startSimulation(scope: CoroutineScope) {
        stopSimulation()
        val pendingMarker = _state.value.sharedMarker
        if (pendingMarker != null) {
            _isSimulating.value = true
            simulationJob = scope.launch {
                startRouteTo(pendingMarker, clearSharedMarker = false)
                if (!isActive) return@launch
                val routed = _state.value.activeRoute
                if (routed == null || routed.geometry.size < 2 || activeDestination != pendingMarker) {
                    _isSimulating.value = false
                    return@launch
                }
                prepareSimulationState(routed)
                runRouteSimulationLoop(routed)
            }
            return
        }

        _isSimulating.value = true
        val existingRoute = _state.value.activeRoute
        val route = if (existingRoute != null && existingRoute.geometry.size >= 2) {
            existingRoute
        } else {
            buildDemoRoute(_state.value.location ?: GeoCoord(-6.9175, 107.6191))
        }

        prepareSimulationState(route)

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
                        geoBearingDegrees(fromCoord, toCoord)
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
                        val simNext = route.steps.getOrNull(stepIdx + 1)
                        val proj = RouteProgressProjector.project(route, interp)
                        _state.update {
                            it.copy(
                                location = interp,
                                predictedLocation = interp,
                                headingDegrees = if (preferences.northUpLocked) 0f else segBearing,
                                speedKmh = if (step.maneuver == TurnManeuver.ARRIVE) 0 else SIMULATION_SPEED_KMH,
                                isNavigating = true,
                                currentStep = simStep,
                                nextStep = simNext,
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
                runRouteSimulationLoop(route)
            }
        }
    }

    private fun prepareSimulationState(route: RouteData) {
        stepIndex = 0
        turnProgressPolicy.reset()
        val startCoord = route.geometry.first()
        val initialStep = resolveCurrentStep(route, startCoord)
        val initialNextStep = resolveNextStep(route)
        val initialProj = RouteProgressProjector.project(route, startCoord)
        _state.update {
            it.copy(
                activeRoute = route,
                predictedLocation = startCoord,
                isNavigating = true,
                errorMessage = null,
                currentStep = initialStep,
                nextStep = initialNextStep,
                remainingDistanceMeters = initialProj.remainingDistanceMeters,
                etaSeconds = initialProj.etaSeconds,
                turnProgress = computeTurnProgress(initialStep),
                isOffRoute = false,
                offRouteMeters = 0,
                northUpLocked = preferences.northUpLocked
            )
        }
    }

    private suspend fun kotlinx.coroutines.CoroutineScope.runRouteSimulationLoop(route: RouteData) {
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
                geoBearingDegrees(from, to),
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

    private fun publishSimulatedPosition(route: RouteData, coord: GeoCoord, heading: Float, speedKmh: Int) {
        val step = resolveCurrentStep(route, coord)
        val nextStep = resolveNextStep(route)
        val proj = RouteProgressProjector.project(route, coord)
        _state.update {
            it.copy(
                location = coord,
                predictedLocation = coord,
                speedKmh = speedKmh,
                headingDegrees = if (preferences.northUpLocked) 0f else heading,
                isNavigating = true,
                currentStep = step,
                nextStep = nextStep,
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

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    private fun onNewLocation(location: Location) {
        if (_isSimulating.value) return
        onLocationUpdate(location)
        val coord = GeoCoord(location.latitude, location.longitude)
        currentSpeedMs = location.speed.coerceAtLeast(0f)
        if (location.hasBearing()) {
            lastGpsBearing = location.bearing
        }
        val speedKmh = (currentSpeedMs * 3.6f).roundToInt()
        val current = _state.value
        val route = current.activeRoute
        val acc = if (location.hasAccuracy()) location.accuracy else null
        val gpsOk = acc == null || acc <= GPS_OK_ACCURACY_M
        val hasValidBearing = lastGpsBearing != null
        val navCoord = computePredictedLocation(
            raw = coord,
            speedMs = currentSpeedMs,
            hasValidBearing = hasValidBearing,
            bearingDegrees = lastGpsBearing ?: 0f,
            accuracyMeters = acc,
            isSimulating = _isSimulating.value
        )

        if (route != null && current.isNavigating) {
            val step = resolveCurrentStep(route, navCoord)
            // Raw GPS, not the lookahead point, so navigation does not end early.
            if (!_isSimulating.value && step?.maneuver == TurnManeuver.ARRIVE &&
                stepIndex == route.steps.lastIndex &&
                distanceMeters(coord, step.endCoord) <= BandConstants.ARRIVAL_RADIUS_METERS
            ) {
                onLog("Arrived at destination. Navigation stopped.")
                _state.update { it.copy(location = coord, predictedLocation = coord, speedKmh = speedKmh) }
                stopNavigation()
                return
            }
            val nextStep = resolveNextStep(route)
            val proj = RouteProgressProjector.project(route, navCoord)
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
                    predictedLocation = navCoord,
                    speedKmh = speedKmh,
                    headingDegrees = heading,
                    currentStep = step,
                    nextStep = nextStep,
                    remainingDistanceMeters = proj.remainingDistanceMeters,
                    etaSeconds = proj.etaSeconds,
                    turnProgress = computeTurnProgress(step),
                    isOffRoute = offRoute,
                    offRouteMeters = offRouteM,
                    northUpLocked = preferences.northUpLocked,
                    gpsOk = gpsOk
                )
            }

            val dest = activeDestination
            if (dest != null) {
                val shouldReroute = offRouteTracker.shouldTriggerReroute(
                    point = coord,
                    polyline = route.geometry,
                    accuracyMeters = acc,
                    nowMs = System.currentTimeMillis(),
                    isRerouting = _state.value.isRerouting,
                    precomputedDistanceMeters = polyDist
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
                    predictedLocation = navCoord,
                    speedKmh = speedKmh,
                    headingDegrees = heading,
                    currentStep = null,
                    nextStep = null,
                    remainingDistanceMeters = 0.0,
                    etaSeconds = 0.0,
                    turnProgress = -1,
                    isOffRoute = false,
                    offRouteMeters = 0,
                    northUpLocked = preferences.northUpLocked,
                    gpsOk = gpsOk
                )
            }
        }
    }

    private fun computePredictedLocation(
        raw: GeoCoord,
        speedMs: Float,
        hasValidBearing: Boolean,
        bearingDegrees: Float,
        accuracyMeters: Float?,
        isSimulating: Boolean
    ): GeoCoord {
        if (isSimulating || !hasValidBearing || speedMs < BandConstants.LOOKAHEAD_MIN_SPEED_MS) {
            return raw
        }
        val acc = accuracyMeters ?: return raw
        if (acc < 0f || acc > BandConstants.LOOKAHEAD_MAX_ACCURACY_METERS) return raw
        val leadMeters = (speedMs * BandConstants.LOOKAHEAD_SECONDS)
            .coerceAtMost(BandConstants.LOOKAHEAD_MAX_METERS)
        return com.navil.android.util.GeoMath.projectForward(raw, bearingDegrees.toDouble(), leadMeters)
    }

    private fun triggerReroute(origin: GeoCoord, destination: PlaceResult) {
        if (_state.value.isRerouting) return
        val reqId = ++routeRequestId
        _state.update { it.copy(isRerouting = true) }
        onLog("Off-route detected (>${BandConstants.OFF_ROUTE_ALERT_METERS.toInt()} m). Rerouting to ${destination.name}...")
        rerouteJob = repoScope.launch {
            runCatching {
                requestRoute(origin, destination)
            }.onSuccess { newRoute ->
                if (reqId != routeRequestId || !_state.value.isNavigating || activeDestination != destination) {
                    _state.update { it.copy(isRerouting = false) }
                    return@onSuccess
                }
                offRouteTracker.reset()
                applyRoute(newRoute, _state.value.location ?: origin)
                onLog("Rerouted (${formatDistance(newRoute.totalDistanceMeters)} remaining).")
            }.onFailure { err ->
                // Keep existing activeRoute alive when offline so navigation does not blank out.
                if (reqId == routeRequestId) {
                    _state.update { it.copy(isRerouting = false) }
                }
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
        if ((currentSpeedMs < BandConstants.COMPASS_MAX_SPEED_MS || preferences.travelMode.isOnFoot) && compass != null) {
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
        com.navil.android.model.formatDistanceMeters(meters)

    private fun resolveCurrentStep(route: RouteData, user: GeoCoord): NavStep? {
        if (route.steps.isEmpty()) return null
        while (stepIndex < route.steps.lastIndex) {
            val d = distanceMeters(user, route.steps[stepIndex].endCoord)
            if (!turnPassDetector.isPassed(route.steps[stepIndex], d)) break
            stepIndex++
        }
        val active = route.steps[stepIndex.coerceIn(0, route.steps.lastIndex)]
        return active.copy(distanceMeters = distanceMeters(user, active.endCoord))
    }

    private fun resolveNextStep(route: RouteData): NavStep? {
        val nextIdx = stepIndex + 1
        return route.steps.getOrNull(nextIdx)
    }

    fun updatePhoneBattery(pct: Int) {
        val normalized = if (pct in 0..100) pct else -1
        if (_state.value.phoneBatteryPct != normalized) {
            _state.update { it.copy(phoneBatteryPct = normalized) }
        }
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
        const val GPS_OK_ACCURACY_M = 30f

        fun defaultSharedPlaceResolver(context: Context): SharedPlaceResolver {
            val appContext = context.applicationContext
            return SharedPlaceResolver(
                browserCoordOf = { url -> GoogleMapsWebViewResolver.resolve(appContext, url) }
            )
        }
    }
}
