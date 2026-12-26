package com.bandnav.android

import com.bandnav.android.service.TileRepository
import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.TurnManeuver
import com.bandnav.android.model.formatHudStatus
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.BandScreenSleepPolicy
import com.bandnav.android.service.DarkMapSyncPolicy
import com.bandnav.android.service.ExternalNavState
import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.MiBandBleManager
import com.bandnav.android.service.MiBandSppClient
import com.bandnav.android.service.NavigationRepository
import com.bandnav.android.service.NavilForegroundService
import com.bandnav.android.service.TurnVibrationPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration

class BandNavApplication : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val vibrationPolicy = TurnVibrationPolicy()
    private val darkMapPolicy = DarkMapSyncPolicy()
    private val sleepPolicy = BandScreenSleepPolicy()
    private var tileFetchJob: Job? = null
    private val _externalNavState = MutableStateFlow(ExternalNavState())
    val externalNavState: StateFlow<ExternalNavState> = _externalNavState.asStateFlow()
    private val _latestDarkMap = MutableStateFlow<android.graphics.Bitmap?>(null)
    val latestDarkMap: StateFlow<android.graphics.Bitmap?> = _latestDarkMap.asStateFlow()

    fun updateExternalNav(state: ExternalNavState) {
        _externalNavState.value = state
        if (state.active) {
            bleManager.logExternal("GMaps: ${state.distance} · ${state.maneuver.label}")
        }
    }

    lateinit var preferences: BandPreferences
        private set

    lateinit var navigationRepository: NavigationRepository
        private set

    lateinit var bleManager: MiBandBleManager
        private set

    lateinit var sppClient: MiBandSppClient
        private set

    override fun onCreate() {
        super.onCreate()
        Configuration.getInstance().userAgentValue = TileRepository.USER_AGENT
        TileRepository.init(this)
        appScope.launch(Dispatchers.IO) {
            TileRepository.deleteLegacyCache(this@BandNavApplication)
            TileRepository.trimDiskCache()
        }
        preferences = BandPreferences(this)
        preferences.applyAppTheme()
        bleManager = MiBandBleManager(this)
        navigationRepository = NavigationRepository(
            context = this,
            preferences = preferences,
            repoScope = appScope,
            onLog = { msg -> bleManager.logExternal(msg) }
        )
        sppClient = MiBandSppClient(this)
        val connectivity = getSystemService(ConnectivityManager::class.java)
        MapFrameRenderer.isOnline = {
            connectivity.getNetworkCapabilities(connectivity.activeNetwork)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }
        startAppScopedBandStream()
    }

    /**
     * Streams lightweight HUD/arrow packets to Mi Band 9 from application scope
     * so switching tabs or pausing the screen never interrupts live navigation updates.
     */
    private fun startAppScopedBandStream() {
        var serviceRunning = false
        var wasStreaming = false
        var wasSleeping = false
        appScope.launch {
            var mapJob: Job? = null
            while (true) {
                val state = navigationRepository.state.value
                val step = state.currentStep
                val ext = _externalNavState.value
                val useGoogleMaps = preferences.googleMapsBridge && ext.active
                val hudNoRoute = preferences.hudWithoutRoute && state.location != null && sppClient.isAuthenticated
                val shouldStreamNav = state.isNavigating && step != null
                val keepAlive = useGoogleMaps || shouldStreamNav || hudNoRoute

                if (keepAlive && !serviceRunning) {
                    val label = when {
                        useGoogleMaps -> "GMaps · ${ext.distance}"
                        step != null -> "${step.formattedDistance()} · ${step.streetName}"
                        else -> "Free ride mode active"
                    }
                    NavilForegroundService.start(this@BandNavApplication, label)
                    serviceRunning = true
                } else if (!keepAlive && serviceRunning) {
                    NavilForegroundService.stop(this@BandNavApplication)
                    serviceRunning = false
                }

                if (sppClient.isInstallingRpk) {
                    delay(500L)
                    continue
                }

                if (useGoogleMaps) {
                    if (wasSleeping) {
                        wasSleeping = false
                        sleepPolicy.reset()
                    }
                    if (!sppClient.isAuthenticated && preferences.macAddress != null && preferences.authKeyHex != null) {
                        sppClient.ensureConnected(preferences) { msg -> bleManager.logExternal(msg) }
                    }
                    if (sppClient.isAuthenticated) {
                        if (!wasStreaming) {
                            sppClient.launchBandApp { msg -> bleManager.logExternal(msg) }
                            delay(650L)
                        }
                        val distM = if (ext.distance.endsWith(" m")) {
                            ext.distance.substringBefore(' ').toDoubleOrNull() ?: 999.0
                        } else 999.0
                        val vibMode = vibrationPolicy.resolve(distM, "gmaps_${ext.maneuver.name}", state.speedKmh, ext.maneuver == TurnManeuver.ARRIVE)
                        sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = ext.distance,
                            street = "",
                            maneuver = ext.maneuver.name,
                            vibrate = vibMode.isNotEmpty(),
                            vibrateMode = vibMode,
                            orientation = preferences.bandOrientation,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        if (serviceRunning) {
                            NavilForegroundService.updateText(this@BandNavApplication, "GMaps · ${ext.distance}")
                        }
                        wasStreaming = true
                    }
                } else if (shouldStreamNav) {
                    if (!sppClient.isAuthenticated && preferences.macAddress != null && preferences.authKeyHex != null) {
                        sppClient.ensureConnected(preferences) { msg -> bleManager.logExternal(msg) }
                    }
                    if (sppClient.isAuthenticated && step != null) {
                        if (!wasStreaming) {
                            sppClient.launchBandApp { msg -> bleManager.logExternal(msg) }
                            delay(650L)
                        }
                        val maneuverKey = "${step.maneuver.name}_${step.streetName}"
                        val isArrival = step.maneuver == TurnManeuver.ARRIVE
                        val vibMode = vibrationPolicy.resolve(step.distanceMeters, maneuverKey, state.speedKmh, isArrival)
                        val shouldSleep = sleepPolicy.shouldSleep(
                            nowMs = System.currentTimeMillis(),
                            autoScreenOff = preferences.autoScreenOff,
                            distanceToTurnMeters = step.distanceMeters,
                            maneuverKey = maneuverKey,
                            isArrival = isArrival,
                            isOffRoute = state.isOffRoute,
                            vibrateMode = vibMode
                        )
                        // Force an immediate fresh dark map frame upon waking before an upcoming turn.
                        if (wasSleeping && !shouldSleep) {
                            darkMapPolicy.reset()
                        }
                        wasSleeping = shouldSleep
                        val hudStatus = formatHudStatus(
                            etaSeconds = state.etaSeconds,
                            remainingMeters = state.remainingDistanceMeters,
                            isOffRoute = state.isOffRoute,
                            offRouteMeters = state.offRouteMeters
                        )
                        suspend fun sendVector() = sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = step.formattedDistance(),
                            street = step.streetName,
                            maneuver = step.maneuver.name,
                            vibrate = vibMode.isNotEmpty(),
                            vibrateMode = vibMode,
                            orientation = preferences.bandOrientation,
                            statusText = hudStatus,
                            progress = state.turnProgress,
                            sleep = shouldSleep,
                            offRoute = state.isOffRoute,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        suspend fun sendMap() = sendDarkMapIfNeeded(
                            center = state.location,
                            headingDegrees = state.headingDegrees,
                            route = state.activeRoute,
                            maneuver = step.maneuver.name,
                            orientation = preferences.bandOrientation
                        )
                        // Skip JPEG render and chunked SPP map upload while sleeping or repeating the 30 m buzz.
                        sendVector()
                        // The map runs beside this loop so it never holds back arrows and distance.
                        if (!shouldSleep && vibMode != "long" && mapJob?.isActive != true) {
                            mapJob = launch { sendMap() }
                        }
                        if (serviceRunning) {
                            NavilForegroundService.updateText(
                                this@BandNavApplication,
                                "${step.formattedDistance()} · ${step.streetName}"
                            )
                        }
                        wasStreaming = true
                    }
                } else if (hudNoRoute) {
                    if (wasSleeping) {
                        wasSleeping = false
                        sleepPolicy.reset()
                    }
                    if (!wasStreaming) {
                        sppClient.launchBandApp { msg -> bleManager.logExternal(msg) }
                        delay(650L)
                    }
                    sppClient.sendNavVector(
                        speedKmh = state.speedKmh,
                        distance = "${state.speedKmh} km/h",
                        street = "Free ride",
                        maneuver = "STRAIGHT",
                        vibrate = false,
                        orientation = preferences.bandOrientation,
                        onLog = { msg -> bleManager.logExternal(msg) }
                    )
                    wasStreaming = true
                } else {
                    mapJob?.cancel()
                    if (wasStreaming && sppClient.isAuthenticated) {
                        sppClient.sendNavIdle { msg -> bleManager.logExternal(msg) }
                    }
                    wasStreaming = false
                    wasSleeping = false
                    vibrationPolicy.reset()
                    darkMapPolicy.reset()
                    sleepPolicy.reset()
                    _latestDarkMap.value = null
                }

                delay(BandConstants.STREAM_INTERVAL_MS)
            }
        }
    }

    /**
     * Uploads the zoomed dark-mode segment map
     * on start, maneuver change, heading turn >= 15 deg, move >= 25 m, orientation change, or every 12 s.
     */
    private suspend fun sendDarkMapIfNeeded(
        center: GeoCoord?,
        headingDegrees: Float,
        route: com.bandnav.android.model.RouteData?,
        maneuver: String,
        orientation: String
    ) {
        if (center == null || sppClient.isInstallingRpk || !sppClient.isAuthenticated) return
        val due = darkMapPolicy.shouldSend(
            System.currentTimeMillis(), center, headingDegrees, route, maneuver, orientation
        )
        if (!due) return

        val isLandscape = orientation == BandPreferences.ORIENTATION_LANDSCAPE
        val missingTiles = mutableListOf<Triple<Int, Int, Int>>()
        val frame = kotlinx.coroutines.withContext(Dispatchers.IO) {
            MapFrameRenderer.renderDarkSegmentMap(
                center = center,
                headingDegrees = headingDegrees,
                route = route,
                landscape = isLandscape,
                jpegQuality = 36,
                onTileNeeded = { z, x, y -> missingTiles.add(Triple(z, x, y)) }
            )
        }
        fetchTilesInBackground(missingTiles)
        _latestDarkMap.value = frame.bitmap
        if (!sppClient.isInstallingRpk && sppClient.isAuthenticated) {
            sppClient.sendNavFrame(jpegBytes = frame.jpegBytes) { msg -> bleManager.logExternal(msg) }
        }
    }

    private fun fetchTilesInBackground(tiles: List<Triple<Int, Int, Int>>) {
        if (tiles.isEmpty() || tileFetchJob?.isActive == true) return
        tileFetchJob = appScope.launch(Dispatchers.IO) {
            if (TileRepository.fetchTiles(tiles)) darkMapPolicy.reset()
        }
    }
}
