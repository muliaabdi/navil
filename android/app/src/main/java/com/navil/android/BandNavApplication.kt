package com.navil.android

import com.navil.android.service.TileRepository
import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.navil.android.data.MyRoutesClient
import com.navil.android.data.RoutingService
import com.navil.android.data.TripRecorder
import com.navil.android.model.GeoCoord
import com.navil.android.model.TurnManeuver
import com.navil.android.model.formatDistanceMeters
import com.navil.android.model.formatHudStatus
import com.navil.android.model.formatSpeed
import com.navil.android.model.speedUnitLabel
import com.navil.android.service.AsciiNotificationFormatter
import com.navil.android.service.BandPreferences
import com.navil.android.service.BandScreenSleepPolicy
import com.navil.android.service.DarkMapSyncPolicy
import com.navil.android.service.ExternalNavState
import com.navil.android.service.MapFrameRenderer
import com.navil.android.service.MiBandBleManager
import com.navil.android.service.MiBandSppClient
import com.navil.android.service.NavigationRepository
import com.navil.android.service.NavilForegroundService
import com.navil.android.service.OverspeedPolicy
import com.navil.android.service.RoadSpeedLimitService
import com.navil.android.service.TurnVibrationPolicy
import com.navil.android.service.UniversalNotifPolicy
import com.navil.android.service.UniversalWatchNotifier
import com.navil.android.service.VoiceGuidancePolicy
import com.navil.android.service.VoiceGuidanceService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration

class BandNavApplication : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val vibrationPolicy = TurnVibrationPolicy()
    private val overspeedPolicy = OverspeedPolicy()
    private val darkMapPolicy = DarkMapSyncPolicy()
    private val sleepPolicy = BandScreenSleepPolicy()
    private val voicePolicy = VoiceGuidancePolicy()
    private val universalNotifPolicy = UniversalNotifPolicy()
    private lateinit var voiceGuidance: VoiceGuidanceService
    private lateinit var universalWatchNotifier: UniversalWatchNotifier
    private var tileFetchJob: Job? = null
    private var speedLimitJob: Job? = null
    private val retransmitLock = Any()
    private var retransmitJob: Job? = null
    private val retransmitRetries = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    @Volatile private var autoSpeedLimitKmh: Int = 0
    @Volatile private var lastSpeedLimitLookupCoord: GeoCoord? = null
    @Volatile private var lastBatteryReadMs: Long = 0L
    @Volatile private var mapPanOffsetX: Float = 0f
    @Volatile private var mapPanOffsetY: Float = 0f
    @Volatile private var cachedBatteryPct: Int = -1
    private var batteryManager: BatteryManager? = null

    fun resetMapSync() {
        darkMapPolicy.forceNext()
    }

    fun onCallAlert(state: String, caller: String, app: String) {
        if (!preferences.callSyncEnabled || !sppClient.isAuthenticated || sppClient.isInstallingRpk) return
        appScope.launch {
            sppClient.sendCallAlert(state = state, caller = caller, app = app) { msg ->
                bleManager.logExternal(msg)
            }
        }
    }

    private fun readPhoneBatteryPct(nowMs: Long = System.currentTimeMillis()): Int {
        if (nowMs - lastBatteryReadMs < 30_000L && lastBatteryReadMs != 0L) {
            return cachedBatteryPct
        }
        val bm = batteryManager ?: return -1
        val raw = runCatching { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrDefault(-1)
        val pct = if (raw in 0..100) raw else -1
        cachedBatteryPct = pct
        lastBatteryReadMs = nowMs
        navigationRepository.updatePhoneBattery(pct)
        return pct
    }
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

    lateinit var myRoutesClient: MyRoutesClient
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
        batteryManager = getSystemService(BatteryManager::class.java)
        bleManager = MiBandBleManager(this)
        myRoutesClient = MyRoutesClient(baseUrlProvider = { preferences.myRoutesBaseUrl })
        navigationRepository = NavigationRepository(
            context = this,
            preferences = preferences,
            routingService = RoutingService(myRoutesClient = myRoutesClient),
            repoScope = appScope,
            onLog = { msg -> bleManager.logExternal(msg) },
            onLocationUpdate = { loc -> if (TripRecorder.isRecording) TripRecorder.onLocation(loc) }
        )
        sppClient = MiBandSppClient(this)
        sppClient.onBandCommand = { action -> handleBandCommand(action) }
        sppClient.onBandEvent = { event -> handleBandEvent(event) }
        voiceGuidance = VoiceGuidanceService(this)
        universalWatchNotifier = UniversalWatchNotifier(this)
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
            var inFlightMapManeuver: String? = null
            while (true) {
                try {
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
                        val distM = parseExternalDistanceMeters(ext.distance)
                        val vibMode = vibrationPolicy.resolve(distM, "gmaps_${ext.maneuver.name}", state.speedKmh, ext.maneuver == TurnManeuver.ARRIVE)
                        sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = ext.distance,
                            street = "",
                            maneuver = ext.maneuver.name,
                            vibrate = vibMode.isNotEmpty(),
                            vibrateMode = vibMode,
                            orientation = preferences.bandOrientation,
                            ttsMuted = !preferences.voiceGuidanceEnabled,
                            phoneBat = readPhoneBatteryPct(),
                            gpsOk = state.gpsOk,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        if (serviceRunning) {
                            NavilForegroundService.updateText(this@BandNavApplication, "GMaps · ${ext.distance}")
                        }
                        wasStreaming = true
                    }
                } else if (shouldStreamNav) {
                    val navStep = step!!
                    val nowMs = System.currentTimeMillis()
                    val hudStatus = formatHudStatus(
                        etaSeconds = state.etaSeconds,
                        remainingMeters = state.remainingDistanceMeters,
                        isOffRoute = state.isOffRoute,
                        offRouteMeters = state.offRouteMeters,
                        imperial = preferences.imperialUnits
                    )
                    if (preferences.voiceGuidanceEnabled) {
                        if (state.isOffRoute && voicePolicy.shouldSpeakOffRoute(nowMs)) {
                            voiceGuidance.speak("Off route, recalculating")
                        } else if (!state.isOffRoute) {
                            voicePolicy.resolveTurnPrompt(
                                maneuver = navStep.maneuver,
                                distanceMeters = navStep.distanceMeters,
                                streetName = navStep.streetName
                            )?.let { voiceGuidance.speak(it) }
                        }
                    } else {
                        voicePolicy.reset()
                        voiceGuidance.stop()
                    }
                    if (preferences.universalNotifEnabled) {
                        val decision = universalNotifPolicy.resolveUpdate(
                            nowMs = nowMs,
                            maneuver = navStep.maneuver,
                            distanceMeters = navStep.distanceMeters,
                            streetName = navStep.streetName,
                            distanceText = navStep.formattedDistance(),
                            hudStatus = hudStatus,
                            isOffRoute = state.isOffRoute
                        )
                        if (decision.shouldPost) {
                            val (title, body) = AsciiNotificationFormatter.formatTurnCard(
                                maneuver = navStep.maneuver,
                                distanceText = navStep.formattedDistance(),
                                streetName = navStep.streetName,
                                hudStatus = hudStatus,
                                isOffRoute = state.isOffRoute,
                                offRouteMeters = state.offRouteMeters
                            )
                            universalWatchNotifier.post(title, body, alert = decision.alert)
                        }
                    } else {
                        universalNotifPolicy.reset()
                        universalWatchNotifier.cancel()
                    }
                    if (!sppClient.isAuthenticated && preferences.macAddress != null && preferences.authKeyHex != null) {
                        sppClient.ensureConnected(preferences) { msg -> bleManager.logExternal(msg) }
                    }
                    if (sppClient.isAuthenticated) {
                        if (!wasStreaming) {
                            sppClient.launchBandApp { msg -> bleManager.logExternal(msg) }
                            delay(650L)
                        }
                        val imperial = preferences.imperialUnits
                        val unitLabel = speedUnitLabel(imperial)
                        val displaySpeed = formatSpeed(state.speedKmh, imperial)
                        val displayDist = formatDistanceMeters(navStep.distanceMeters, imperial)
                        val limitMode = preferences.speedLimitMode
                        val activeLimitKmh = when {
                            limitMode == BandConstants.SPEED_LIMIT_AUTO -> {
                                refreshAutoSpeedLimitIfNeeded(state.location)
                                autoSpeedLimitKmh
                            }
                            limitMode > 0 -> limitMode
                            else -> 0
                        }
                        val isOverspeed = overspeedPolicy.isOverspeed(state.speedKmh, activeLimitKmh)
                        val overspeedBuzz = overspeedPolicy.shouldBuzz(nowMs, state.speedKmh, activeLimitKmh)
                        val arrowsOnly = preferences.arrowsOnly
                        val maneuverKey = "${navStep.maneuver.name}_${navStep.streetName}"
                        val isArrival = navStep.maneuver == TurnManeuver.ARRIVE
                        val turnVibMode = vibrationPolicy.resolve(
                            distanceMeters = navStep.distanceMeters,
                            turnKey = maneuverKey,
                            speedKmh = state.speedKmh,
                            isArrival = isArrival,
                            shortThresholdMeters = preferences.vibrateShortMeters.toDouble(),
                            longThresholdMeters = preferences.vibrateLongMeters.toDouble(),
                            maneuver = navStep.maneuver.name,
                            directionalPatterns = preferences.directionalVibration
                        )
                        val vibMode = if (turnVibMode.isNotEmpty()) turnVibMode else if (overspeedBuzz) "double" else ""
                        val shouldSleep = sleepPolicy.shouldSleep(
                            nowMs = nowMs,
                            autoScreenOff = preferences.autoScreenOff,
                            distanceToTurnMeters = navStep.distanceMeters,
                            maneuverKey = maneuverKey,
                            isArrival = isArrival,
                            isOffRoute = state.isOffRoute,
                            vibrateMode = vibMode
                        )
                        // Force a fresh dark map frame upon waking before an upcoming turn.
                        if (wasSleeping && !shouldSleep) {
                            darkMapPolicy.forceNext()
                        }
                        wasSleeping = shouldSleep
                        val nextStep = state.nextStep
                        suspend fun sendVector() = sppClient.sendNavVector(
                            speedKmh = displaySpeed,
                            distance = displayDist,
                            street = navStep.streetName,
                            maneuver = navStep.maneuver.name,
                            vibrate = vibMode.isNotEmpty(),
                            vibrateMode = vibMode,
                            orientation = preferences.bandOrientation,
                            statusText = hudStatus,
                            progress = state.turnProgress,
                            sleep = shouldSleep,
                            offRoute = state.isOffRoute,
                            unit = unitLabel,
                            overspeed = isOverspeed,
                            arrowsOnly = arrowsOnly,
                            roundaboutExit = navStep.roundaboutExit,
                            nextManeuver = nextStep?.maneuver?.name.orEmpty(),
                            nextDistance = nextStep?.let { formatDistanceMeters(it.distanceMeters, imperial) }.orEmpty(),
                            ttsMuted = !preferences.voiceGuidanceEnabled,
                            phoneBat = readPhoneBatteryPct(nowMs),
                            gpsOk = state.gpsOk,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        suspend fun sendMap() = sendDarkMapIfNeeded(
                            center = state.location,
                            renderCenter = state.predictedLocation ?: state.location,
                            headingDegrees = state.headingDegrees,
                            route = state.activeRoute,
                            maneuver = navStep.maneuver.name,
                            orientation = preferences.bandOrientation,
                            zoom = preferences.bandMapZoom
                        )
                        // Skip JPEG render and chunked SPP map upload while sleeping or in arrows-only mode.
                        sendVector()
                        // The map runs beside this loop so it never holds back arrows and distance.
                        if (!arrowsOnly && !shouldSleep) {
                            val myManeuver = navStep.maneuver.name
                            if (mapJob?.isActive == true && inFlightMapManeuver != myManeuver) {
                                mapJob?.cancel()
                                mapJob = null
                            }
                            if (mapJob?.isActive != true) {
                                inFlightMapManeuver = myManeuver
                                mapJob = launch {
                                    try {
                                        sendMap()
                                    } finally {
                                        if (inFlightMapManeuver == myManeuver) inFlightMapManeuver = null
                                    }
                                }
                            }
                        }
                        if (serviceRunning) {
                            NavilForegroundService.updateText(
                                this@BandNavApplication,
                                "$displayDist · ${navStep.streetName}"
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
                    val imperial = preferences.imperialUnits
                    val displaySpeed = formatSpeed(state.speedKmh, imperial)
                    val unitLabel = speedUnitLabel(imperial)
                    sppClient.sendNavVector(
                        speedKmh = displaySpeed,
                        distance = "$displaySpeed $unitLabel",
                        street = "Free ride",
                        maneuver = "STRAIGHT",
                        vibrate = false,
                        orientation = preferences.bandOrientation,
                        unit = unitLabel,
                        arrowsOnly = preferences.arrowsOnly,
                        ttsMuted = !preferences.voiceGuidanceEnabled,
                        phoneBat = readPhoneBatteryPct(),
                        gpsOk = state.gpsOk,
                        onLog = { msg -> bleManager.logExternal(msg) }
                    )
                    wasStreaming = true
                } else {
                    mapJob?.cancel()
                    mapJob = null
                    inFlightMapManeuver = null
                    synchronized(retransmitLock) {
                        retransmitJob?.cancel()
                        retransmitJob = null
                        retransmitRetries.clear()
                    }
                    if (wasStreaming && sppClient.isAuthenticated) {
                        sppClient.sendNavIdle(
                            phoneBat = readPhoneBatteryPct(),
                            gpsOk = state.gpsOk,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                    }
                    wasStreaming = false
                    wasSleeping = false
                    vibrationPolicy.reset()
                    overspeedPolicy.reset()
                    darkMapPolicy.reset()
                    sleepPolicy.reset()
                    voicePolicy.reset()
                    universalNotifPolicy.reset()
                    autoSpeedLimitKmh = 0
                    lastSpeedLimitLookupCoord = null
                    voiceGuidance.stop()
                    universalWatchNotifier.cancel()
                    _latestDarkMap.value = null
                }

                // Wake immediately on position, maneuver, off-route, heading, or speed changes; interval only paces when unchanged.
                withTimeoutOrNull(BandConstants.STREAM_INTERVAL_MS) {
                    navigationRepository.state.first {
                        it.location != state.location ||
                            it.currentStep != state.currentStep ||
                            it.isOffRoute != state.isOffRoute ||
                            it.headingDegrees != state.headingDegrees ||
                            it.speedKmh != state.speedKmh
                    }
                }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    bleManager.logExternal("Band stream error: ${e.message}")
                    delay(1_000L)
                }
            }
        }
    }

    private fun parseExternalDistanceMeters(raw: String): Double {
        val text = raw.trim().lowercase(java.util.Locale.US)
        val num = text.substringBefore(' ').replace(',', '.').toDoubleOrNull() ?: return 999.0
        return when {
            text.endsWith(" km") -> num * 1000.0
            text.endsWith(" mi") -> num * 1609.344
            text.endsWith(" ft") -> num * 0.3048
            text.endsWith(" m") -> num
            else -> 999.0
        }
    }

    /**
     * Uploads the zoomed dark-mode segment map
     * on start, maneuver change, heading turn >= 10 deg, move >= 5 m, orientation change, or every 5 s.
     */
    private suspend fun sendDarkMapIfNeeded(
        center: GeoCoord?,
        renderCenter: GeoCoord? = center,
        headingDegrees: Float,
        route: com.navil.android.model.RouteData?,
        maneuver: String,
        orientation: String,
        zoom: Int
    ) {
        if (center == null || sppClient.isInstallingRpk || !sppClient.isAuthenticated || !sppClient.bandVisible) return
        if (navigationRepository.state.value.speedKmh > 5 && (mapPanOffsetX != 0f || mapPanOffsetY != 0f)) {
            mapPanOffsetX = 0f
            mapPanOffsetY = 0f
        }
        val due = darkMapPolicy.shouldSend(
            System.currentTimeMillis(), center, headingDegrees, route, maneuver, orientation
        )
        if (!due) return

        val isLandscape = BandPreferences.isLandscapeOrientation(orientation)
        val missingTiles = mutableListOf<Triple<Int, Int, Int>>()
        val frame = kotlinx.coroutines.withContext(Dispatchers.IO) {
            MapFrameRenderer.renderDarkSegmentMap(
                center = renderCenter ?: center,
                headingDegrees = headingDegrees,
                route = route,
                landscape = isLandscape,
                orientation = orientation,
                jpegQuality = 62,
                zoom = zoom,
                panOffsetX = mapPanOffsetX,
                panOffsetY = mapPanOffsetY,
                onTileNeeded = { z, x, y -> missingTiles.add(Triple(z, x, y)) }
            )
        }
        fetchTilesInBackground(missingTiles)
        _latestDarkMap.value = frame.bitmap
        if (frame.jpegBytes.size > BandConstants.MAP_MAX_BYTES) {
            bleManager.logExternal("Map frame skipped (${frame.jpegBytes.size}B > ${BandConstants.MAP_MAX_BYTES}B cap)")
            return
        }
        if (!sppClient.isInstallingRpk && sppClient.isAuthenticated && sppClient.bandVisible) {
            val report = sppClient.sendNavFrame(jpegBytes = frame.jpegBytes) { msg -> bleManager.logExternal(msg) }
            if (report.authenticated) {
                darkMapPolicy.recordSent(
                    System.currentTimeMillis(), center, headingDegrees, route, maneuver, orientation
                )
            }
        }
    }

    private fun handleBandEvent(event: MiBandSppClient.BandProtocolEvent) {
        when (event) {
            is MiBandSppClient.BandProtocolEvent.Hello -> {
                bleManager.logExternal("Band hello: ${event.width}x${event.height} v${event.version.ifBlank { "?" }}")
            }
            is MiBandSppClient.BandProtocolEvent.Visibility -> {
                bleManager.logExternal("Band visibility: ${if (event.visible) "shown" else "hidden"}")
                if (event.visible) {
                    darkMapPolicy.forceNext()
                }
            }
            is MiBandSppClient.BandProtocolEvent.FrameAck -> {
                if (event.ok) {
                    retransmitRetries.remove(event.frameId)
                } else if (event.missing.isNotEmpty() && sppClient.bandVisible && !sppClient.isInstallingRpk) {
                    synchronized(retransmitLock) {
                        if (retransmitJob?.isActive != true) {
                            val attempts = retransmitRetries.getOrDefault(event.frameId, 0)
                            if (attempts < MAX_FRAME_RETRANSMIT_RETRIES) {
                                retransmitRetries[event.frameId] = attempts + 1
                                if (retransmitRetries.size > 16) {
                                    retransmitRetries.keys
                                        .filter { it < event.frameId - 4 }
                                        .forEach { retransmitRetries.remove(it) }
                                }
                                retransmitJob = appScope.launch {
                                    if (!sppClient.bandVisible || sppClient.isInstallingRpk) return@launch
                                    sppClient.retransmitFrameChunks(
                                        frameId = event.frameId,
                                        missingIndices = event.missing
                                    ) { msg -> bleManager.logExternal(msg) }
                                }
                            }
                        }
                    }
                }
            }
            is MiBandSppClient.BandProtocolEvent.Pan -> {
                // Un-rotate touch deltas into upright map space (+90 deg CW for left wrist, -90 deg CCW for right wrist).
                val (mapDx, mapDy) = BandPreferences.mapPanDelta(preferences.bandOrientation, event.dx, event.dy)
                mapPanOffsetX = (mapPanOffsetX + mapDx).coerceIn(-240f, 240f)
                mapPanOffsetY = (mapPanOffsetY + mapDy).coerceIn(-240f, 240f)
                darkMapPolicy.forceNext()
                bleManager.logExternal("Band pan: (${mapPanOffsetX.toInt()}, ${mapPanOffsetY.toInt()})")
            }
            is MiBandSppClient.BandProtocolEvent.Recenter -> {
                mapPanOffsetX = 0f
                mapPanOffsetY = 0f
                darkMapPolicy.forceNext()
                bleManager.logExternal("Band recenter")
            }
            is MiBandSppClient.BandProtocolEvent.Command -> Unit
        }
    }

    private fun handleBandCommand(action: String) {
        when (action) {
            "cycle_zoom" -> {
                val next = if (preferences.bandMapZoom >= BandConstants.BAND_MAP_ZOOM_MAX) {
                    BandConstants.BAND_MAP_ZOOM_MIN
                } else {
                    preferences.bandMapZoom + 1
                }
                preferences.bandMapZoom = next
                darkMapPolicy.forceNext()
                bleManager.logExternal("Band command: map zoom -> $next")
            }
            "toggle_north_up" -> {
                val next = !preferences.northUpLocked
                navigationRepository.setNorthUpLocked(next)
                darkMapPolicy.forceNext()
                bleManager.logExternal("Band command: north-up -> $next")
            }
            "toggle_arrows_only" -> {
                val next = !preferences.arrowsOnly
                preferences.arrowsOnly = next
                if (!next) darkMapPolicy.forceNext()
                bleManager.logExternal("Band command: arrows-only -> $next")
            }
            "stop_nav" -> {
                appScope.launch(Dispatchers.Main.immediate) {
                    navigationRepository.stopNavigation()
                }
                bleManager.logExternal("Band command: stop navigation")
            }
            "toggle_tts_mute" -> {
                val nextVoiceEnabled = !preferences.voiceGuidanceEnabled
                preferences.voiceGuidanceEnabled = nextVoiceEnabled
                if (!nextVoiceEnabled) voiceGuidance.stop()
                bleManager.logExternal("Band command: ttsMuted -> ${!nextVoiceEnabled}")
            }
            "skip_waypoint" -> {
                appScope.launch { navigationRepository.skipNextWaypoint() }
                bleManager.logExternal("Band command: skip waypoint")
            }
        }
    }

    private fun refreshAutoSpeedLimitIfNeeded(coord: GeoCoord?) {
        if (coord == null || speedLimitJob?.isActive == true || !MapFrameRenderer.isOnline()) return
        val prev = lastSpeedLimitLookupCoord
        if (prev != null && kotlin.math.hypot(coord.latitude - prev.latitude, coord.longitude - prev.longitude) < 0.002) {
            return
        }
        lastSpeedLimitLookupCoord = coord
        speedLimitJob = appScope.launch(Dispatchers.IO) {
            RoadSpeedLimitService.lookupKmh(coord)?.let { autoSpeedLimitKmh = it }
        }
    }

    private fun fetchTilesInBackground(tiles: List<Triple<Int, Int, Int>>) {
        if (tiles.isEmpty() || tileFetchJob?.isActive == true) return
        tileFetchJob = appScope.launch(Dispatchers.IO) {
            if (TileRepository.fetchTiles(tiles)) darkMapPolicy.forceNext()
        }
    }

    private companion object {
        const val MAX_FRAME_RETRANSMIT_RETRIES = 2
    }
}
