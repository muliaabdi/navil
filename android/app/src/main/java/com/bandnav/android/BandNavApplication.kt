package com.bandnav.android

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.DarkMapSyncPolicy
import com.bandnav.android.service.ExternalNavState
import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.MiBandBleManager
import com.bandnav.android.service.MiBandSppClient
import com.bandnav.android.service.NavigationRepository
import com.bandnav.android.service.NavilForegroundService
import com.bandnav.android.model.TurnManeuver
import com.bandnav.android.service.TurnVibrationPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
        Configuration.getInstance().userAgentValue = "$packageName/0.1.0"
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
        appScope.launch {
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
                        val vibMode = vibrationPolicy.resolve(step.distanceMeters, "${step.maneuver.name}_${step.streetName}", state.speedKmh, step.maneuver == TurnManeuver.ARRIVE)
                        suspend fun sendVector() = sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = step.formattedDistance(),
                            street = step.streetName,
                            maneuver = step.maneuver.name,
                            vibrate = vibMode.isNotEmpty(),
                            vibrateMode = vibMode,
                            orientation = preferences.bandOrientation,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        suspend fun sendMap() = sendDarkMapIfNeeded(
                            center = state.location,
                            headingDegrees = state.headingDegrees,
                            route = state.activeRoute,
                            maneuver = step.maneuver.name,
                            orientation = preferences.bandOrientation
                        )
                        // A map upload takes over a second, so cues go out ahead of it, and it is
                        // skipped while the repeating buzz needs every tick. Otherwise the map goes
                        // first so the arrow never jumps ahead of an old map.
                        if (vibMode.isEmpty()) {
                            sendMap()
                            sendVector()
                        } else {
                            sendVector()
                            if (vibMode != "long") sendMap()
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
                    if (wasStreaming && sppClient.isAuthenticated) {
                        sppClient.sendNavIdle { msg -> bleManager.logExternal(msg) }
                    }
                    wasStreaming = false
                    vibrationPolicy.reset()
                    darkMapPolicy.reset()
                    _latestDarkMap.value = null
                }

                delay(BandConstants.STREAM_INTERVAL_MS)
            }
        }
    }

    /**
     * Uploads the zoomed dark-mode segment map synchronously (before the matching HUD arrow packet)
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
        val frame = kotlinx.coroutines.withContext(Dispatchers.IO) {
            MapFrameRenderer.renderDarkSegmentMap(
                center = center,
                headingDegrees = headingDegrees,
                route = route,
                landscape = isLandscape,
                jpegQuality = 36
            )
        }
        _latestDarkMap.value = frame.bitmap
        if (!sppClient.isInstallingRpk && sppClient.isAuthenticated) {
            sppClient.sendNavFrame(jpegBytes = frame.jpegBytes) { msg -> bleManager.logExternal(msg) }
        }
    }
}
