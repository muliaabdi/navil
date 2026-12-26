import CoreLocation
import UIKit

/// App-wide band streaming loop mirroring Android's `startAppScopedBandStream()`.
@MainActor
final class BandStreamController {
    private let navEngine: NavigationEngine
    private let bleManager: MiBandBLEManager

    private var wasStreaming = false
    private var wasSleeping = false
    private var mapTask: Task<Void, Never>?
    private var sleepPolicy = BandScreenSleepPolicy()
    private var lastShortVibrateKey: String?
    private var lastLongVibrateKey: String?
    private var lastMapLocation: CLLocation?
    private var lastMapDate: Date = .distantPast
    private var lastMapOrientation: String = ""
    private var lastMapHeading: CLLocationDirection = 0
    private var lastMapManeuver: String = ""
    private var lastMapRouteId: ObjectIdentifier?

    init(navEngine: NavigationEngine, bleManager: MiBandBLEManager) {
        self.navEngine = navEngine
        self.bleManager = bleManager
    }

    private var orientation: String {
        UserDefaults.standard.string(forKey: "band_orientation") ?? "portrait"
    }

    private var autoScreenOff: Bool {
        UserDefaults.standard.object(forKey: "auto_screen_off") as? Bool ?? true
    }

    func run() async {
        while !Task.isCancelled {
            await tick()
            try? await Task.sleep(nanoseconds: NavilConstants.streamIntervalNanoseconds)
        }
    }

    private func tick() async {
        guard !bleManager.isInstallingRpk else { return }

        let freeRide = UserDefaults.standard.bool(forKey: "hud_without_route")
            && navEngine.userLocation != nil
            && bleManager.isAuthenticated

        if navEngine.isNavigating, navEngine.currentStep != nil {
            await streamNavigation()
        } else if freeRide {
            sleepPolicy.reset()
            wasSleeping = false
            await launchBandAppIfNeeded()
            bleManager.sendNavVector(
                speedKmh: navEngine.speedKmh,
                distance: "\(navEngine.speedKmh) km/h",
                street: "Free ride",
                maneuver: "STRAIGHT",
                vibrate: false,
                orientation: orientation
            )
        } else {
            enterStandby()
        }
    }

    private func streamNavigation() async {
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
            resetMapCache()
        }
        wasSleeping = shouldSleep

        let statusText = HudFormatter.formatStatus(
            etaSeconds: navEngine.etaSeconds,
            remainingMeters: navEngine.remainingDistanceMeters,
            isOffRoute: navEngine.isOffRoute,
            offRouteMeters: navEngine.offRouteMeters
        )

        // Send HUD vector first; skip JPEG rendering and BLE chunk upload completely while sleeping or buzzing long.
        bleManager.sendNavVector(
            speedKmh: navEngine.speedKmh,
            distance: step.formattedDistance,
            street: step.streetName,
            maneuver: step.maneuver.velaKey,
            vibrate: mode != nil,
            vibrateMode: mode,
            orientation: orientation,
            statusText: statusText,
            progress: navEngine.turnProgress,
            sleep: shouldSleep,
            offRoute: navEngine.isOffRoute
        )
        if !shouldSleep && mode != "long" {
            startMapUpdate()
        }
    }

    /// Runs beside the HUD loop so a slow snapshot or upload never holds back arrows and distance.
    private func startMapUpdate() {
        guard mapTask == nil else { return }
        mapTask = Task {
            await sendDarkMapIfNeeded()
            mapTask = nil
        }
    }

    private func launchBandAppIfNeeded() async {
        guard !wasStreaming, bleManager.appFingerprints[NavilConstants.bandPackage] != nil else { return }
        bleManager.launchBandApp()
        wasStreaming = true
        try? await Task.sleep(nanoseconds: 650_000_000)
    }

    private func resetMapCache() {
        lastMapLocation = nil
        lastMapDate = .distantPast
        lastMapOrientation = ""
        lastMapHeading = 0
        lastMapManeuver = ""
        lastMapRouteId = nil
    }

    private func enterStandby() {
        mapTask?.cancel()
        if wasStreaming {
            bleManager.sendNavIdle()
        }
        wasStreaming = false
        wasSleeping = false
        sleepPolicy.reset()
        lastShortVibrateKey = nil
        lastLongVibrateKey = nil
        resetMapCache()
    }

    private func vibrateMode(for step: NavStepInfo) -> String? {
        let key = "\(step.maneuver.velaKey)_\(step.streetName)"
        let lead = Double(navEngine.speedKmh) / 3.6 * NavilConstants.vibrateLeadSeconds
        let cueMeters = step.distanceMeters - lead
        if cueMeters > NavilConstants.vibrateRearmMeters {
            lastShortVibrateKey = nil
            lastLongVibrateKey = nil
        }
        if cueMeters <= NavilConstants.vibrateLongMeters {
            lastShortVibrateKey = key
            if step.maneuver != .arrive {
                // GPS drift reports 1-2 km/h while standing still.
                return navEngine.speedKmh >= NavilConstants.vibrateRepeatMinSpeedKmh ? "long" : nil
            }
            if lastLongVibrateKey == key { return nil }
            lastLongVibrateKey = key
            return "long"
        }
        if cueMeters <= NavilConstants.vibrateShortMeters && lastShortVibrateKey != key {
            lastShortVibrateKey = key
            return "short"
        }
        return nil
    }

    private func sendDarkMapIfNeeded() async {
        guard let loc = navEngine.userLocation, bleManager.isAuthenticated, !bleManager.isInstallingRpk else { return }
        let moved = lastMapLocation.map { loc.distance(from: $0) } ?? 999
        let elapsed = Date().timeIntervalSince(lastMapDate)
        let heading = navEngine.headingDegrees
        let maneuver = navEngine.currentStep?.maneuver.velaKey ?? ""
        let route = navEngine.activeRoute
        let routeId = route.map { ObjectIdentifier($0) }
        let headingDelta = CompassMath.angularDeltaDegrees(lastMapHeading, heading)
        guard lastMapLocation == nil
            || lastMapRouteId != routeId
            || lastMapManeuver != maneuver
            || headingDelta >= NavilConstants.mapRefreshHeadingDegrees
            || moved >= NavilConstants.mapRefreshMeters
            || elapsed >= NavilConstants.mapRefreshInterval
            || lastMapOrientation != orientation else { return }

        lastMapLocation = loc
        lastMapDate = Date()
        lastMapOrientation = orientation
        lastMapHeading = heading
        lastMapManeuver = maneuver
        lastMapRouteId = routeId
        let isLandscape = orientation == "landscape"

        let jpeg = await MapFrameRenderer.renderDarkSegmentMap(
            center: loc.coordinate,
            headingDegrees: heading,
            route: route,
            landscape: isLandscape
        )
        guard !Task.isCancelled else { return }
        guard let jpeg else {
            resetMapCache()
            return
        }
        bleManager.latestDarkMapImage = UIImage(data: jpeg)
        await bleManager.sendNavFrame(jpegData: jpeg)
    }
}
