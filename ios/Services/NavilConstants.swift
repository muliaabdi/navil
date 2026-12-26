import Foundation

/// Values shared across the iOS app; keep in step with Android's BandConstants.kt.
enum NavilConstants {
    /// Must match `package` in band-app/src/manifest.json.
    static let bandPackage = "com.bandnav.band"
    static let rpkResourceName = "navil"
    /// Must match the id the watchface was packed with (watchface/navil-json.face).
    static let watchfaceId = "920260001"
    static let httpUserAgent = "Navil-iOS/0.9.31 (+https://github.com/bandnav)"

    static let vibrateShortMeters = 50.0
    static let vibrateLongMeters = 30.0
    static let vibrateRepeatMinSpeedKmh = 3
    /// Cues fire this much travel time early to cover the delay until the band updates.
    static let vibrateLeadSeconds = 2.0
    static let vibrateRearmMeters = 80.0
    static let turnReachedMeters = 10.0
    static let turnNearbyMeters = 30.0
    static let turnPassedMarginMeters = 10.0

    static let mapRefreshMeters = 25.0
    // Every 360 bytes of JPEG add one 110 ms chunk to the upload.
    static let mapMaxBytes = 2_000
    static let mapRefreshHeadingDegrees = 15.0
    static let mapRefreshInterval: TimeInterval = 12

    static let streamIntervalNanoseconds: UInt64 = 1_500_000_000

    static let autoSleepWakeTurnMeters = 120.0
    static let autoSleepGraceInterval: TimeInterval = 10.0
    static let compassMaxSpeedMs = 1.5
    static let compassSmoothAlpha = 0.18
    static let offRouteAlertMeters = 45.0
}
