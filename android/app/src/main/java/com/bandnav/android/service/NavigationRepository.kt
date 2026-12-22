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
import kotlinx.coroutines.Job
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
    private val routingService: RoutingService = RoutingService()
) {
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val _state = MutableStateFlow(NavUiState())
    val state: StateFlow<NavUiState> = _state.asStateFlow()

    private val _isSimulating = MutableStateFlow(false)
    val isSimulating: StateFlow<Boolean> = _isSimulating.asStateFlow()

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
            _state.update { it.copy(isSearching = false, errorMessage = "Pencarian gagal: ${err.message}") }
        }
    }

    fun clearSearchResults() {
        _state.update { it.copy(searchResults = emptyList()) }
    }

    suspend fun startRouteTo(place: PlaceResult) {
        val origin = _state.value.location
        if (origin == null) {
            _state.update { it.copy(errorMessage = "Lokasi GPS belum tersedia. Pastikan izin lokasi aktif.") }
            return
        }
        _state.update { it.copy(searchResults = emptyList(), errorMessage = null) }
        runCatching {
            routingService.calculateRoute(origin, place.coord, place.name)
        }.onSuccess { route ->
            stepIndex = if (route.steps.size > 1) 1 else 0
            _state.update {
                it.copy(
                    activeRoute = route,
                    isNavigating = true,
                    currentStep = resolveCurrentStep(route, origin)
                )
            }
        }.onFailure { err ->
            _state.update { it.copy(errorMessage = "Gagal hitung rute: ${err.message}") }
        }
    }

    fun stopNavigation() {
        stopSimulation()
        stepIndex = 0
        _state.update {
            it.copy(activeRoute = null, currentStep = null, isNavigating = false)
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
                    val step = route.steps[idx % route.steps.size]
                    val dists = listOf(180.0, 110.0, 45.0)
                    for (d in dists) {
                        if (!isActive) break
                        _state.update {
                            it.copy(
                                location = step.endCoord,
                                speedKmh = if (step.maneuver == TurnManeuver.ARRIVE) 0 else 36,
                                isNavigating = true,
                                currentStep = step.copy(distanceMeters = d)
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
        val steps = listOf(
            NavStep(TurnManeuver.STRAIGHT, 180.0, "Jl. Asia Afrika", GeoCoord(origin.latitude, origin.longitude + 0.001)),
            NavStep(TurnManeuver.TURN_RIGHT, 120.0, "Jl. Braga", GeoCoord(origin.latitude - 0.001, origin.longitude + 0.001)),
            NavStep(TurnManeuver.SLIGHT_RIGHT, 140.0, "Jl. Naripan", GeoCoord(origin.latitude - 0.001, origin.longitude + 0.002)),
            NavStep(TurnManeuver.TURN_LEFT, 160.0, "Jl. Tamblong", GeoCoord(origin.latitude, origin.longitude + 0.002)),
            NavStep(TurnManeuver.SLIGHT_LEFT, 130.0, "Jl. Lembong", GeoCoord(origin.latitude + 0.001, origin.longitude + 0.002)),
            NavStep(TurnManeuver.U_TURN, 90.0, "Jl. Merdeka", GeoCoord(origin.latitude + 0.001, origin.longitude + 0.001)),
            NavStep(TurnManeuver.ARRIVE, 40.0, "Tujuan Simulasi", origin)
        )
        return RouteData(
            destinationName = "Simulasi Rute (Demo)",
            geometry = listOf(origin) + steps.map { it.endCoord },
            steps = steps,
            totalDistanceMeters = 860.0,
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
        val coord = GeoCoord(location.latitude, location.longitude)
        val speedKmh = (location.speed.coerceAtLeast(0f) * 3.6f).roundToInt()
        val heading = if (location.hasBearing()) location.bearing else _state.value.headingDegrees
        val route = _state.value.activeRoute
        val step = if (route != null && _state.value.isNavigating) {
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
    }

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
