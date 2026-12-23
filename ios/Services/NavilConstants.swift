import Foundation

/// Values shared across the iOS app; keep in step with Android's BandConstants.kt.
enum NavilConstants {
    /// Must match `package` in band-app/src/manifest.json.
    static let bandPackage = "com.bandnav.band"
    static let rpkResourceName = "navil"

    static let vibrateShortMeters = 50.0
    static let vibrateLongMeters = 30.0
    static let vibrateRepeatMinSpeedKmh = 3
    static let vibrateRearmMeters = 80.0
    static let turnReachedMeters = 10.0
    static let turnNearbyMeters = 30.0
    static let turnPassedMarginMeters = 10.0

    static let mapRefreshMeters = 25.0
    static let mapRefreshHeadingDegrees = 15.0
    static let mapRefreshInterval: TimeInterval = 12

    static let streamIntervalNanoseconds: UInt64 = 1_500_000_000
}
