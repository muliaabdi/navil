import CoreGraphics
import Foundation

/// Shared band display orientation constants and coordinate math across iOS views, map renderer, and BLE stream.
enum BandOrientation {
    static let storageKey = "band_orientation"
    static let landscapeHandKey = "band_landscape_hand"

    static let portrait = "portrait"
    /// Left wrist landscape (top edge pointing left; 90° CW map rotation). Kept as `"landscape"` for backward compatibility.
    static let landscapeLeft = "landscape"
    /// Right wrist landscape (top edge pointing right; 90° CCW / -90° map rotation, 180° opposite to `"landscape"`).
    static let landscapeRight = "landscape_right"

    static let handLeft = "left"
    static let handRight = "right"

    static func isLandscape(_ value: String) -> Bool {
        value == landscapeLeft || value == landscapeRight || value == "landscape_left"
    }

    static func isLandscapeRight(_ value: String) -> Bool {
        value == landscapeRight
    }

    static func value(forHand hand: String) -> String {
        hand == handRight ? landscapeRight : landscapeLeft
    }

    static func hand(forOrientation value: String, fallback: String = handLeft) -> String {
        if value == landscapeRight { return handRight }
        if value == landscapeLeft || value == "landscape_left" { return handLeft }
        return fallback == handRight ? handRight : handLeft
    }

    static func shortLabel(_ value: String) -> String {
        switch value {
        case landscapeRight:
            return "Land. R"
        case landscapeLeft, "landscape_left":
            return "Land. L"
        default:
            return "Port."
        }
    }

    /// Rotation in radians applied to the upright 176x176 map image for the 192x490 band screen.
    static func mapRotationRadians(for value: String) -> CGFloat {
        if value == landscapeRight {
            return -.pi / 2
        }
        if isLandscape(value) {
            return .pi / 2
        }
        return 0
    }

    /// Un-rotates raw band touch deltas `(dx, dy)` (192x490 screen coords) into upright 176x176 map pan deltas.
    static func mapPanDelta(dx: Int, dy: Int, orientation value: String) -> (dx: CGFloat, dy: CGFloat) {
        if value == landscapeRight {
            return (CGFloat(-dy), CGFloat(dx))
        }
        if isLandscape(value) {
            return (CGFloat(dy), CGFloat(-dx))
        }
        return (CGFloat(dx), CGFloat(dy))
    }
}

/// Values shared across the iOS app; keep in step with Android's BandConstants.kt.
enum NavilConstants {
    /// Must match `package` in band-app/src/manifest.json.
    static let bandPackage = "com.bandnav.band"
    static let rpkResourceName = "navil"
    /// Keep in step with `versionName` / `versionCode` in band-app/src/manifest.json.
    static let bundledRpkVersionName = "0.9.55"
    static let bundledRpkVersionCode = 81
    /// Must match the id the watchface was packed with (watchface/navil-json.face).
    static let watchfaceId = "920260001"
    static let httpUserAgent = "Navil-iOS/\(bundledRpkVersionName) (com.bandnav)"

    static let vibrateShortMeters = 50.0
    static let vibrateLongMeters = 30.0
    static let vibrateRepeatMinSpeedKmh = 3
    /// Zero extra vibration lead because `step.distanceMeters` is already projected 2.0 s forward via `lookaheadSeconds = 2.0`.
    static let vibrateLeadSeconds = 0.0
    static let vibrateRearmMeters = 80.0
    static let arrivalRadiusMeters = 20.0
    static let lookaheadSeconds = 2.0
    static let lookaheadMinSpeedMs = 2.0
    static let lookaheadMaxMeters = 36.0
    static let lookaheadMaxAccuracyMeters = 25.0
    static let turnReachedMeters = 10.0
    static let turnNearbyMeters = 30.0
    static let turnPassedMarginMeters = 10.0

    static let mapRefreshMeters = 12.0
    // Cap at 2,800 B (~7-8 chunks) of metadata-free baseline sRGB JPEG to keep Mi Band 9 FW 2.3.98 stable over multi-km rides.
    static let mapMaxBytes = 2_800
    static let mapRefreshHeadingDegrees = 12.0
    static let mapRefreshInterval: TimeInterval = 7.0
    static let mapMinInterval: TimeInterval = 1.8

    static let streamIntervalNanoseconds: UInt64 = 800_000_000

    static let autoSleepWakeTurnMeters = 200.0
    static let autoSleepGraceInterval: TimeInterval = 10.0
    static let compassMaxSpeedMs = 1.5
    static let compassSmoothAlpha = 0.18
    static let offRouteAlertMeters = 45.0

    static let bandMapZoomMin = 16
    static let bandMapZoomDefault = 17
    static let bandMapZoomMax = 18
    static let overspeedToleranceKmh = 2
    static let overspeedCooldownInterval: TimeInterval = 15.0
}
