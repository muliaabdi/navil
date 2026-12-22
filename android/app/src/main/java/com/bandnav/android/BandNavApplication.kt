package com.bandnav.android

import android.app.Application
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.ExternalNavState
import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.MiBandBleManager
import com.bandnav.android.service.MiBandSppClient
import com.bandnav.android.service.NavigationRepository
import com.bandnav.android.service.NavilForegroundService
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
    private var lastShortVibrateKey: String? = null
    private var lastLongVibrateKey: String? = null
    private var lastMapCoord: GeoCoord? = null
    private var lastMapTimeMs: Long = 0L
    private var lastMapOrientation: String = ""
    private var lastMapHeading: Float = 0f
    private var lastMapManeuver: String = ""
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
        navigationRepository = NavigationRepository(this)
        bleManager = MiBandBleManager(this)
        sppClient = MiBandSppClient(this)
        startAppScopedBandStream()
    }

    /**
     * Streams lightweight HUD/arrow packets to Mi Band 9 v0.9.0 from application scope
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
                        val distM = if (ext.distance.endsWith(" m")) {
                            ext.distance.substringBefore(' ').toDoubleOrNull() ?: 999.0
                        } else 999.0
                        val vibMode = resolveVibrateMode(distM, "gmaps_${ext.maneuver.name}")
                        sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = ext.distance,
                            street = "",
                            maneuver = ext.maneuver.name,
                            points = emptyList(),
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
                        val vibMode = resolveVibrateMode(step.distanceMeters, "${step.maneuver.name}_${step.streetName}")
                        // Send updated dark map FIRST in lockstep so arrow never jumps ahead of old map.
                        sendDarkMapIfNeeded(
                            center = state.location,
                            headingDegrees = state.headingDegrees,
                            route = state.activeRoute,
                            maneuver = step.maneuver.name,
                            orientation = preferences.bandOrientation
                        )
                        sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = step.formattedDistance(),
                            street = step.streetName,
                            maneuver = step.maneuver.name,
                            points = emptyList(),
                            vibrate = vibMode.isNotEmpty(),
                            vibrateMode = vibMode,
                            orientation = preferences.bandOrientation,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        if (serviceRunning) {
                            NavilForegroundService.updateText(
                                this@BandNavApplication,
                                "${step.formattedDistance()} · ${step.streetName}"
                            )
                        }
                        wasStreaming = true
                    }
                } else if (hudNoRoute) {
                    sppClient.sendNavVector(
                        speedKmh = state.speedKmh,
                        distance = "${state.speedKmh} km/h",
                        street = "Free ride",
                        maneuver = "STRAIGHT",
                        points = emptyList(),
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
                    lastShortVibrateKey = null
                    lastLongVibrateKey = null
                    lastMapCoord = null
                    lastMapTimeMs = 0L
                    lastMapOrientation = ""
                    lastMapHeading = 0f
                    lastMapManeuver = ""
                    _latestDarkMap.value = null
                }

                delay(1_500L)
            }
        }
    }

    /**
     * Two-stage vibration cue: short buzz at <= 50 m, long buzz at <= 25 m (once per turn).
     */
    private fun resolveVibrateMode(distanceMeters: Double, turnKey: String): String {
        if (distanceMeters <= 25.0 && lastLongVibrateKey != turnKey) {
            lastLongVibrateKey = turnKey
            lastShortVibrateKey = turnKey
            return "long"
        }
        if (distanceMeters <= 50.0 && lastShortVibrateKey != turnKey) {
            lastShortVibrateKey = turnKey
            return "short"
        }
        return ""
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
        val now = System.currentTimeMillis()
        val prev = lastMapCoord
        val movedM = if (prev != null) {
            val out = FloatArray(1)
            android.location.Location.distanceBetween(prev.latitude, prev.longitude, center.latitude, center.longitude, out)
            out[0]
        } else 999f
        val headingDelta = kotlin.math.abs(((headingDegrees - lastMapHeading + 540f) % 360f) - 180f)
        val shouldSend = prev == null ||
            lastMapManeuver != maneuver ||
            headingDelta >= 15f ||
            movedM >= 25f ||
            (now - lastMapTimeMs) >= 12_000L ||
            lastMapOrientation != orientation
        if (!shouldSend) return

        lastMapCoord = center
        lastMapTimeMs = now
        lastMapOrientation = orientation
        lastMapHeading = headingDegrees
        lastMapManeuver = maneuver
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
