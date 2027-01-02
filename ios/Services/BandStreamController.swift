import Combine
import CoreLocation
import UIKit

/// App-wide band streaming loop mirroring Android's `startAppScopedBandStream()`.
@MainActor
final class BandStreamController: ObservableObject {
    private var navEngine: NavigationEngine?
    private var bleManager: MiBandBLEManager?
    private let voiceService: VoiceGuidanceService
    private var isBound = false

    private var wasStreaming = false
    private var wasSleeping = false
    private var mapTask: Task<Void, Never>?
    private var inFlightMapManeuver: String?
    private var inFlightMapOrientation: String?
    private var sleepPolicy = BandScreenSleepPolicy()
    private var darkMapPolicy = DarkMapSyncPolicy()
    private var voicePolicy = VoiceGuidancePolicy()
    private var lastShortVibrateKey: String?
    private var lastLongVibrateKey: String?
    private var lastRecordedLocation: CLLocation?
    private var wakeContinuation: CheckedContinuation<Void, Never>?
    private var pendingWake = false
    private var lastTickDate: Date = .distantPast
    private var defaultsObserver: NSObjectProtocol?
    private var lastObservedOrientation: String = BandOrientation.portrait
    private static let minTickInterval: TimeInterval = 0.4

    init(
        navEngine: NavigationEngine? = nil,
        bleManager: MiBandBLEManager? = nil,
        voiceService: VoiceGuidanceService? = nil
    ) {
        self.voiceService = voiceService ?? VoiceGuidanceService()
        self.lastObservedOrientation = UserDefaults.standard.string(forKey: BandOrientation.storageKey) ?? BandOrientation.portrait
        UIDevice.current.isBatteryMonitoringEnabled = true
        if let navEngine, let bleManager {
            bind(navEngine: navEngine, bleManager: bleManager)
        }
    }

    func bind(navEngine: NavigationEngine, bleManager: MiBandBLEManager) {
        guard !isBound else { return }
        isBound = true
        self.navEngine = navEngine
        self.bleManager = bleManager
        bleManager.onBandCommand = { [weak self] action in
            self?.handleBandCommand(action)
        }
        bleManager.onBandEvent = { [weak self] event in
            self?.handleBandEvent(event)
        }
        navEngine.onStateChange = { [weak self] in
            self?.signalWake()
        }
        self.defaultsObserver = NotificationCenter.default.addObserver(
            forName: UserDefaults.didChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                let current = self.orientation
                if current != self.lastObservedOrientation {
                    self.lastObservedOrientation = current
                    self.forceNextMapRefresh()
                    self.signalWake()
                }
            }
        }
    }

    deinit {
        if let defaultsObserver {
            NotificationCenter.default.removeObserver(defaultsObserver)
        }
    }

    private var mapPanOffsetX: CGFloat = 0
    private var mapPanOffsetY: CGFloat = 0
    private var retransmitTask: Task<Void, Never>?
    private var frameRetryCounts: [Int: Int] = [:]
    private static let maxFrameRetransmitRetries = 2

    private func handleBandEvent(_ event: MiBandNavStreamer.BandProtocolEvent) {
        switch event {
        case .hello:
            break
        case let .visibility(visible):
            if visible {
                forceNextMapRefresh()
                signalWake()
            } else {
                mapTask?.cancel()
                mapTask = nil
                retransmitTask?.cancel()
                retransmitTask = nil
                inFlightMapManeuver = nil
                inFlightMapOrientation = nil
                bleManager?.clearPendingBulkWrites()
            }
        case let .frameAck(frameId, ok, missing):
            if ok {
                frameRetryCounts.removeValue(forKey: frameId)
                return
            }
            guard let bleManager, bleManager.bandVisible, !bleManager.isInstallingRpk, !missing.isEmpty else { return }
            let count = frameRetryCounts[frameId] ?? 0
            guard count < Self.maxFrameRetransmitRetries, retransmitTask == nil else { return }
            frameRetryCounts[frameId] = count + 1
            if frameRetryCounts.count > 16 {
                for staleId in frameRetryCounts.keys where staleId < frameId - 4 {
                    frameRetryCounts.removeValue(forKey: staleId)
                }
            }
            retransmitTask = Task { [weak self] in
                guard let self else { return }
                await self.bleManager?.retransmitFrameChunks(frameId: frameId, missingIndices: missing)
                self.retransmitTask = nil
            }
        case let .pan(dx, dy):
            let delta = BandOrientation.mapPanDelta(dx: dx, dy: dy, orientation: orientation)
            mapPanOffsetX = min(max(mapPanOffsetX + delta.dx, -240), 240)
            mapPanOffsetY = min(max(mapPanOffsetY + delta.dy, -240), 240)
            forceNextMapRefresh()
            signalWake()
        case .recenter:
            mapPanOffsetX = 0
            mapPanOffsetY = 0
            forceNextMapRefresh()
            signalWake()
        case .command:
            break
        }
    }

    private var phoneBatteryPercent: Int {
        let level = UIDevice.current.batteryLevel
        guard level >= 0 && level <= 1 else { return -1 }
        return Int((level * 100.0).rounded())
    }

    private func handleBandCommand(_ action: String) {
        guard let navEngine else { return }
        switch action {
        case "cycle_zoom":
            let current = UserDefaults.standard.object(forKey: "band_map_zoom") as? Int ?? NavilConstants.bandMapZoomDefault
            let next = current >= 18 ? 16 : current + 1
            UserDefaults.standard.set(next, forKey: "band_map_zoom")
            forceNextMapRefresh()
            signalWake()
        case "toggle_north_up":
            navEngine.setNorthUpLocked(!navEngine.northUpLocked)
            forceNextMapRefresh()
            signalWake()
        case "toggle_arrows_only":
            let next = !UserDefaults.standard.bool(forKey: "arrows_only")
            UserDefaults.standard.set(next, forKey: "arrows_only")
            if next {
                mapTask?.cancel()
                mapTask = nil
                inFlightMapManeuver = nil
                inFlightMapOrientation = nil
                bleManager?.clearPendingBulkWrites()
            } else {
                forceNextMapRefresh()
            }
            signalWake()
        case "stop_nav":
            navEngine.stopNavigation()
        case "toggle_tts_mute":
            let muted = !navEngine.ttsMuted
            navEngine.ttsMuted = muted
            if muted { voiceService.stop() }
            signalWake()
        case "skip_waypoint":
            Task { await navEngine.skipNextWaypoint() }
        default:
            break
        }
    }

    private var orientation: String {
        UserDefaults.standard.string(forKey: BandOrientation.storageKey) ?? BandOrientation.portrait
    }

    private var autoScreenOff: Bool {
        UserDefaults.standard.object(forKey: "auto_screen_off") as? Bool ?? false
    }

    private var runTask: Task<Void, Never>?

    func startIfNeeded(navEngine: NavigationEngine, bleManager: MiBandBLEManager) {
        bind(navEngine: navEngine, bleManager: bleManager)
        guard runTask == nil else { return }
        runTask = Task { [weak self] in
            await self?.run()
        }
    }

    func run() async {
        while !Task.isCancelled {
            await tick()
            await waitForNextWake()
        }
    }

    private func signalWake() {
        if let cont = wakeContinuation {
            wakeContinuation = nil
            cont.resume()
        } else {
            pendingWake = true
        }
    }

    /// Wakes immediately on location, heading, step, or off-route updates, debounced by `minTickInterval`; falls back to `streamIntervalNanoseconds`.
    private func waitForNextWake() async {
        if Task.isCancelled { return }
        let sinceLastTick = Date().timeIntervalSince(lastTickDate)
        if sinceLastTick < Self.minTickInterval {
            let remaining = Self.minTickInterval - sinceLastTick
            try? await Task.sleep(nanoseconds: UInt64(remaining * 1_000_000_000))
        }
        if pendingWake || Task.isCancelled {
            pendingWake = false
            return
        }
        let timeoutTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: NavilConstants.streamIntervalNanoseconds)
            guard !Task.isCancelled else { return }
            self?.signalWake()
        }
        await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
                if pendingWake || Task.isCancelled {
                    pendingWake = false
                    cont.resume()
                } else {
                    wakeContinuation = cont
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.signalWake()
            }
        }
        timeoutTask.cancel()
    }

    private func tick() async {
        lastTickDate = Date()
        guard let navEngine, let bleManager else { return }
        if navEngine.isRecordingTrip,
           let loc = navEngine.userLocation,
           loc !== lastRecordedLocation {
            lastRecordedLocation = loc
            TripRecorder.shared.onLocation(loc)
        }

        guard !bleManager.isInstallingRpk else { return }

        let freeRide = UserDefaults.standard.bool(forKey: "hud_without_route")
            && navEngine.userLocation != nil
            && bleManager.isAuthenticated

        if navEngine.isNavigating, navEngine.currentStep != nil {
            await streamNavigation()
        } else if freeRide {
            sleepPolicy.reset()
            voicePolicy.reset()
            voiceService.stop()
            wasSleeping = false
            await launchBandAppIfNeeded()
            bleManager.sendNavVector(
                speedKmh: navEngine.speedKmh,
                distance: "\(navEngine.speedKmh) km/h",
                street: "Free ride",
                maneuver: "STRAIGHT",
                vibrate: false,
                orientation: orientation,
                phoneBat: phoneBatteryPercent,
                gpsOk: navEngine.gpsOk,
                ttsMuted: navEngine.ttsMuted
            )
        } else {
            enterStandby()
        }
    }

    private func streamNavigation() async {
        guard let navEngine, let bleManager else { return }
        guard bleManager.isAuthenticated else {
            wasStreaming = false
            bleManager.connectDirectly()
            return
        }
        await launchBandAppIfNeeded()
        guard navEngine.isNavigating, let step = navEngine.currentStep else { return }

        let mode = vibrateMode(for: step)
        let shouldSleep = sleepPolicy.shouldSleep(
            now: Date(),
            autoScreenOff: autoScreenOff,
            distanceToTurnMeters: step.distanceMeters,
            maneuverKey: "\(step.maneuver.velaKey)_\(step.streetName)",
            isArrival: step.maneuver == .arrive,
            isOffRoute: navEngine.isOffRoute,
            vibrateMode: mode
        )
        if wasSleeping && !shouldSleep {
            forceNextMapRefresh()
        }
        wasSleeping = shouldSleep

        if voiceService.isEnabled && !navEngine.ttsMuted {
            if navEngine.isOffRoute {
                if voicePolicy.shouldSpeakOffRoute(now: Date()) {
                    voiceService.speak("Off route, recalculating")
                }
            } else if let prompt = voicePolicy.promptForStep(
                maneuver: step.maneuver,
                distanceMeters: step.distanceMeters,
                streetName: step.streetName
            ) {
                voiceService.speak(prompt)
            }
        }

        let statusText = HudFormatter.formatStatus(
            etaSeconds: navEngine.etaSeconds,
            remainingMeters: navEngine.remainingDistanceMeters,
            isOffRoute: navEngine.isOffRoute,
            offRouteMeters: navEngine.offRouteMeters
        )

        let arrowsOnly = UserDefaults.standard.bool(forKey: "arrows_only")
        let imperial = UserDefaults.standard.bool(forKey: "imperial_units")
        let limitKmh = UserDefaults.standard.integer(forKey: "speed_limit_kmh")
        let isOverspeed = limitKmh > 0 && navEngine.speedKmh > limitKmh + NavilConstants.overspeedToleranceKmh
        let displaySpeed = imperial ? Int((Double(navEngine.speedKmh) * 0.621371).rounded()) : navEngine.speedKmh
        let unitLabel = imperial ? "mph" : "km/h"
        let displayDistance = imperial ? Self.formatImperialDistance(step.distanceMeters) : step.formattedDistance
        let nextManeuver = navEngine.nextStep?.maneuver.velaKey ?? ""
        let nextDistance = navEngine.nextStep.map {
            imperial ? Self.formatImperialDistance($0.distanceMeters) : $0.formattedDistance
        } ?? ""

        // Send HUD vector first; skip JPEG rendering and BLE chunk upload completely while sleeping or arrows-only.
        bleManager.sendNavVector(
            speedKmh: displaySpeed,
            distance: displayDistance,
            street: step.streetName,
            maneuver: step.maneuver.velaKey,
            vibrate: mode != nil,
            vibrateMode: mode,
            orientation: orientation,
            statusText: statusText,
            progress: navEngine.turnProgress,
            sleep: shouldSleep,
            offRoute: navEngine.isOffRoute,
            unit: unitLabel,
            overspeed: isOverspeed,
            arrowsOnly: arrowsOnly,
            roundaboutExit: step.roundaboutExit,
            nextManeuver: nextManeuver,
            nextDistance: nextDistance,
            phoneBat: phoneBatteryPercent,
            gpsOk: navEngine.gpsOk,
            ttsMuted: navEngine.ttsMuted
        )
        if !arrowsOnly && !shouldSleep {
            startMapUpdate()
        }
    }

    /// Runs beside the HUD loop so a slow snapshot or upload never holds back arrows and distance.
    private func startMapUpdate() {
        let maneuver = navEngine?.currentStep?.maneuver.velaKey ?? ""
        let currentOrientation = orientation
        if mapTask != nil {
            // Never abort an in-flight chunked upload just because the step maneuver advanced;
            // let it finish cleanly and queue a post-cooldown refresh instead. Only cancel on screen rotation.
            if inFlightMapOrientation != currentOrientation {
                mapTask?.cancel()
                mapTask = nil
                bleManager?.clearPendingBulkWrites()
            } else {
                if inFlightMapManeuver != maneuver {
                    forceNextMapRefresh()
                }
                return
            }
        }
        inFlightMapManeuver = maneuver
        inFlightMapOrientation = currentOrientation
        mapTask = Task {
            await sendDarkMapIfNeeded()
            if !Task.isCancelled {
                mapTask = nil
                inFlightMapManeuver = nil
                inFlightMapOrientation = nil
            }
        }
    }

    private func launchBandAppIfNeeded() async {
        guard let bleManager, !wasStreaming, bleManager.appFingerprints[NavilConstants.bandPackage] != nil else { return }
        bleManager.launchBandApp()
        wasStreaming = true
        try? await Task.sleep(nanoseconds: 650_000_000)
    }

    private func forceNextMapRefresh() {
        darkMapPolicy.forceNext()
    }

    private func resetMapCache() {
        darkMapPolicy.reset()
    }

    private func enterStandby() {
        mapTask?.cancel()
        mapTask = nil
        retransmitTask?.cancel()
        retransmitTask = nil
        bleManager?.clearPendingBulkWrites()
        frameRetryCounts.removeAll()
        mapPanOffsetX = 0
        mapPanOffsetY = 0
        inFlightMapManeuver = nil
        inFlightMapOrientation = nil
        if wasStreaming, let bleManager, let navEngine {
            bleManager.sendNavIdle(phoneBat: phoneBatteryPercent, gpsOk: navEngine.gpsOk)
        }
        wasStreaming = false
        wasSleeping = false
        sleepPolicy.reset()
        voicePolicy.reset()
        voiceService.stop()
        lastShortVibrateKey = nil
        lastLongVibrateKey = nil
        resetMapCache()
    }

    private func vibrateMode(for step: NavStepInfo) -> String? {
        guard let navEngine else { return nil }
        let key = "\(step.maneuver.velaKey)_\(step.streetName)"
        let lead = Double(navEngine.speedKmh) / 3.6 * NavilConstants.vibrateLeadSeconds
        let cueMeters = step.distanceMeters - lead
        let shortThreshold = UserDefaults.standard.object(forKey: "vibrate_short_meters") as? Double ?? NavilConstants.vibrateShortMeters
        let longThreshold = UserDefaults.standard.object(forKey: "vibrate_long_meters") as? Double ?? NavilConstants.vibrateLongMeters
        let directional = UserDefaults.standard.object(forKey: "directional_vibration") as? Bool ?? true
        let rearm = max(NavilConstants.vibrateRearmMeters, shortThreshold + 30)
        if cueMeters > rearm {
            lastShortVibrateKey = nil
            lastLongVibrateKey = nil
        }
        if cueMeters <= longThreshold {
            lastShortVibrateKey = key
            if lastLongVibrateKey == key { return nil }
            if step.maneuver != .arrive && navEngine.speedKmh < NavilConstants.vibrateRepeatMinSpeedKmh {
                // GPS drift reports 1-2 km/h while standing still.
                return nil
            }
            lastLongVibrateKey = key
            return "long"
        }
        if cueMeters <= shortThreshold && lastShortVibrateKey != key {
            lastShortVibrateKey = key
            if !directional { return "short" }
            switch step.maneuver {
            case .turnLeft, .slightLeft: return "double"
            case .uTurn: return "triple"
            case .turnRight, .slightRight: return "long"
            default: return "short"
            }
        }
        return nil
    }

    private static func formatImperialDistance(_ meters: Double) -> String {
        let feet = meters * 3.28084
        if feet >= 528 { return String(format: "%.1f mi", meters / 1609.344) }
        return "\(max(0, Int((feet / 10).rounded()) * 10)) ft"
    }

    private func sendDarkMapIfNeeded() async {
        guard let navEngine, let bleManager,
              let loc = navEngine.userLocation,
              bleManager.isAuthenticated,
              !bleManager.isInstallingRpk,
              bleManager.bandVisible else { return }
        if navEngine.speedKmh > 5 && (mapPanOffsetX != 0 || mapPanOffsetY != 0) {
            mapPanOffsetX = 0
            mapPanOffsetY = 0
        }
        let heading = navEngine.headingDegrees
        let maneuver = navEngine.currentStep?.maneuver.velaKey ?? ""
        let route = navEngine.activeRoute
        let routeId = route.map { ObjectIdentifier($0) }
        let currentOrientation = orientation
        let now = Date()
        guard darkMapPolicy.shouldSend(
            now: now,
            location: loc,
            headingDegrees: heading,
            routeId: routeId,
            maneuver: maneuver,
            orientation: currentOrientation
        ) else { return }

        let center = (navEngine.predictedLocation ?? loc).coordinate
        let zoom = UserDefaults.standard.object(forKey: "band_map_zoom") as? Int ?? NavilConstants.bandMapZoomDefault
        let jpeg = await MapFrameRenderer.renderDarkSegmentMap(
            center: center,
            headingDegrees: heading,
            route: route,
            orientation: currentOrientation,
            jpegQuality: 0.64,
            zoom: zoom,
            panOffsetX: mapPanOffsetX,
            panOffsetY: mapPanOffsetY
        )
        guard !Task.isCancelled else { return }
        guard let jpeg else {
            darkMapPolicy.forceNext()
            return
        }
        bleManager.latestDarkMapImage = UIImage(data: jpeg)
        let sent = await bleManager.sendNavFrame(jpegData: jpeg)
        guard sent, !Task.isCancelled, bleManager.isAuthenticated else { return }
        // Stamp completion time so `mapMinInterval` enforces a true post-upload pause for Vela flash I/O.
        darkMapPolicy.recordSent(
            at: Date(),
            location: loc,
            headingDegrees: heading,
            routeId: routeId,
            maneuver: maneuver,
            orientation: currentOrientation
        )
    }
}
