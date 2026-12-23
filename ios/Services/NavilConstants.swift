import Foundation

/// Values shared across the iOS app; keep in step with Android's BandConstants.kt.
enum NavilConstants {
    /// Must match `package` in band-app/src/manifest.json.
    static let bandPackage = "com.bandnav.band"
    static let rpkResourceName = "navil"

    static let vibrateShortMeters = 50.0
    static let vibrateLongMeters = 25.0

    static let mapRefreshMeters = 25.0
    static let mapRefreshHeadingDegrees = 15.0
    static let mapRefreshInterval: TimeInterval = 12

    static let streamIntervalNanoseconds: UInt64 = 1_500_000_000
}
