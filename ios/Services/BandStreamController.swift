import CoreLocation
import UIKit

/// App-wide band streaming loop, mirroring `startAppScopedBandStream()` on Android:
/// route navigation, then "free ride" speedometer, otherwise standby.
@MainActor
final class BandStreamController {
    private let navEngine: NavigationEngine
    private let bleManager: MiBandBLEManager

    private var wasStreaming = false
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
            // The band may have closed Navil meanwhile, so open it again once reconnected.
            wasStreaming = false
            bleManager.connectDirectly()
            return
        }
        await launchBandAppIfNeeded()
        guard let approaching = navEngine.currentStep else { return }
        // A map upload takes over a second, so cues go out ahead of it, and it is skipped while the
        // repeating buzz needs every tick. Otherwise the map goes first so the arrow never jumps
        // ahead of an old map.
        let mode = vibrateMode(for: approaching)
        if mode == nil {
            await sendDarkMapIfNeeded()
        }
        // Navigation may have been stopped while the frame was uploading.
        guard navEngine.isNavigating, let step = navEngine.currentStep else { return }
        bleManager.sendNavVector(
            speedKmh: navEngine.speedKmh,
            distance: step.formattedDistance,
            street: step.streetName,
            maneuver: step.maneuver.velaKey,
            vibrate: mode != nil,
            vibrateMode: mode,
            orientation: orientation
        )
        if mode == "short" {
            await sendDarkMapIfNeeded()
        }
    }

    private func launchBandAppIfNeeded() async {
        // Without a fingerprint the launch is a no-op, so retry on a later tick.
        guard !wasStreaming, bleManager.appFingerprints[NavilConstants.bandPackage] != nil else { return }
        bleManager.launchBandApp()
        wasStreaming = true
        try? await Task.sleep(nanoseconds: 650_000_000)
    }

    private func enterStandby() {
        if wasStreaming {
            bleManager.sendNavIdle()
        }
        wasStreaming = false
        lastShortVibrateKey = nil
        lastLongVibrateKey = nil
        lastMapLocation = nil
        lastMapDate = .distantPast
        lastMapOrientation = ""
        lastMapHeading = 0
        lastMapManeuver = ""
        lastMapRouteId = nil
    }

    /// Short buzz once at 50 m, then a long buzz on every tick at 30 m until the turn is passed.
    /// Repeating pauses while stopped. Arrival buzzes long only once, since the rider stays there.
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
        let headingDelta = abs(((heading - lastMapHeading + 540).truncatingRemainder(dividingBy: 360)) - 180)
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

        if let jpeg = await MapFrameRenderer.renderDarkSegmentMap(
            center: loc.coordinate,
            headingDegrees: heading,
            route: route,
            landscape: isLandscape
        ) {
            bleManager.latestDarkMapImage = UIImage(data: jpeg)
            await bleManager.sendNavFrame(jpegData: jpeg)
        }
    }
}
