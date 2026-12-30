import Foundation

/// Values shared across the iOS app; keep in step with Android's BandConstants.kt.
enum NavilConstants {
    /// Must match `package` in band-app/src/manifest.json.
    static let bandPackage = "com.bandnav.band"
    static let rpkResourceName = "navil"
    /// Keep in step with `versionName` / `versionCode` in band-app/src/manifest.json.
    static let bundledRpkVersionName = "0.9.52"
    static let bundledRpkVersionCode = 78
    /// Must match the id the watchface was packed with (watchface/navil-json.face).
    static let watchfaceId = "920260001"
    static let httpUserAgent = "Navil-iOS/\(bundledRpkVersionName) (com.bandnav)"

    static let vibrateShortMeters = 50.0
    static let vibrateLongMeters = 30.0
    static let vibrateRepeatMinSpeedKmh = 3
    /// Cues fire this much travel time early to cover the delay until the band updates.
    static let vibrateLeadSeconds = 2.0
    static let vibrateRearmMeters = 80.0
    static let lookaheadSeconds = 1.0
    static let lookaheadMinSpeedMs = 2.0
    static let lookaheadMaxMeters = 18.0
    static let lookaheadMaxAccuracyMeters = 25.0
    static let turnReachedMeters = 10.0
    static let turnNearbyMeters = 30.0
    static let turnPassedMarginMeters = 10.0

    static let mapRefreshMeters = 5.0
    // Cap at 3,600 B (~10 chunks) for crisp 176x176 maps while keeping Mi Band 9 FW 2.3.98 responsive.
    static let mapMaxBytes = 3_600
    static let mapRefreshHeadingDegrees = 10.0
    static let mapRefreshInterval: TimeInterval = 5.0
    static let mapMinInterval: TimeInterval = 1.0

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
