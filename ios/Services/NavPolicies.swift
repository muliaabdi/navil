import Foundation

enum CompassMath {
    static func smoothAzimuthDegrees(
        current: Double,
        target: Double,
        alpha: Double = NavilConstants.compassSmoothAlpha
    ) -> Double {
        let cur = normalizeDegrees(current)
        let tgt = normalizeDegrees(target)
        let delta = ((tgt - cur + 540.0).truncatingRemainder(dividingBy: 360.0)) - 180.0
        return normalizeDegrees(cur + alpha * delta)
    }

    static func angularDeltaDegrees(_ a: Double, _ b: Double) -> Double {
        let cur = normalizeDegrees(a)
        let tgt = normalizeDegrees(b)
        return abs(((tgt - cur + 540.0).truncatingRemainder(dividingBy: 360.0)) - 180.0)
    }

    private static func normalizeDegrees(_ value: Double) -> Double {
        ((value.truncatingRemainder(dividingBy: 360.0)) + 360.0).truncatingRemainder(dividingBy: 360.0)
    }
}

/// Sleeps the band display on long straight segments after a 10 s grace window; wakes <= 120 m before turns.
struct BandScreenSleepPolicy {
    private var lastWakeDate: Date?
    private var lastManeuverKey: String?

    mutating func shouldSleep(
        now: Date,
        autoScreenOff: Bool,
        distanceToTurnMeters: Double,
        maneuverKey: String,
        isArrival: Bool,
        isOffRoute: Bool,
        vibrateMode: String?
    ) -> Bool {
        let maneuverChanged = lastManeuverKey != nil && lastManeuverKey != maneuverKey
        lastManeuverKey = maneuverKey

        let hasVibration = !(vibrateMode ?? "").isEmpty
        if !autoScreenOff
            || isArrival
            || isOffRoute
            || hasVibration
            || maneuverChanged
            || distanceToTurnMeters <= NavilConstants.autoSleepWakeTurnMeters {
            lastWakeDate = now
            return false
        }

        guard let wakeDate = lastWakeDate else {
            lastWakeDate = now
            return false
        }
        return now.timeIntervalSince(wakeDate) >= NavilConstants.autoSleepGraceInterval
    }

    mutating func reset() {
        lastWakeDate = nil
        lastManeuverKey = nil
    }
}

struct TurnProgressPolicy {
    private var activeStepKey: String?
    private var initialDistanceMeters: Double = 60.0

    mutating func progress(stepKey: String, remainingMeters: Double) -> Int {
        let clamped = max(0.0, remainingMeters)
        if activeStepKey != stepKey {
            activeStepKey = stepKey
            initialDistanceMeters = max(60.0, clamped)
        } else if clamped > initialDistanceMeters {
            initialDistanceMeters = clamped
        }
        let fraction = 1.0 - (clamped / initialDistanceMeters)
        let pct = Int((fraction * 100.0).rounded())
        return min(100, max(5, pct))
    }

    mutating func reset() {
        activeStepKey = nil
        initialDistanceMeters = 60.0
    }
}

enum HudFormatter {
    static func formatStatus(
        etaSeconds: TimeInterval,
        remainingMeters: Double,
        isOffRoute: Bool,
        offRouteMeters: Int,
        now: Date = Date(),
        timeZone: TimeZone = .current
    ) -> String {
        if isOffRoute {
            let meters = max(0, offRouteMeters)
            return "Off route · \(meters >= 1000 ? formatDistance(Double(meters)) : "\(meters) m")"
        }
        guard remainingMeters > 0 || etaSeconds > 0 else {
            return ""
        }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = timeZone
        formatter.dateFormat = "HH:mm"
        let arrival = formatter.string(from: now.addingTimeInterval(max(0.0, etaSeconds)))

        return "\(arrival) · \(formatDistance(max(0.0, remainingMeters)))"
    }

    private static func formatDistance(_ meters: Double) -> String {
        if meters >= 1000.0 {
            return String(format: "%.1f km", meters / 1000.0)
        }
        return "\(max(0, Int((meters / 5.0).rounded() * 5.0))) m"
    }
}
