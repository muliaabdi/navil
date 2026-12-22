package com.bandnav.android

import android.app.Application
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.MiBandBleManager
import com.bandnav.android.service.MiBandSppClient
import com.bandnav.android.service.NavigationRepository
import com.bandnav.android.service.NavilForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration

class BandNavApplication : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var lastVibrateStreet: String? = null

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
        appScope.launch {
            while (true) {
                val state = navigationRepository.state.value
                val step = state.currentStep
                val hudNoRoute = preferences.hudWithoutRoute && state.location != null && sppClient.isAuthenticated
                val shouldStreamNav = state.isNavigating && step != null
                val keepAlive = shouldStreamNav || hudNoRoute

                if (keepAlive && !serviceRunning) {
                    val label = step?.let { "${it.formattedDistance()} · ${it.streetName}" } ?: "Mode bebas aktif"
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

                if (shouldStreamNav) {
                    if (!sppClient.isAuthenticated && preferences.macAddress != null && preferences.authKeyHex != null) {
                        sppClient.ensureConnected(preferences) { msg -> bleManager.logExternal(msg) }
                    }
                    if (sppClient.isAuthenticated && step != null) {
                        val shouldVibrate = step.distanceMeters <= 50.0 && lastVibrateStreet != step.streetName
                        if (shouldVibrate) lastVibrateStreet = step.streetName
                        sppClient.sendNavVector(
                            speedKmh = state.speedKmh,
                            distance = step.formattedDistance(),
                            street = step.streetName,
                            maneuver = step.maneuver.name,
                            points = emptyList(),
                            vibrate = shouldVibrate,
                            orientation = preferences.bandOrientation,
                            onLog = { msg -> bleManager.logExternal(msg) }
                        )
                        if (serviceRunning) {
                            NavilForegroundService.updateText(
                                this@BandNavApplication,
                                "${step.formattedDistance()} · ${step.streetName}"
                            )
                        }
                    }
                } else if (hudNoRoute) {
                    sppClient.sendNavVector(
                        speedKmh = state.speedKmh,
                        distance = "${state.speedKmh} km/h",
                        street = "Mode bebas",
                        maneuver = "STRAIGHT",
                        points = emptyList(),
                        vibrate = false,
                        orientation = preferences.bandOrientation,
                        onLog = { msg -> bleManager.logExternal(msg) }
                    )
                } else {
                    lastVibrateStreet = null
                }

                delay(1_500L)
            }
        }
    }
}
