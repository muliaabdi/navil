import Foundation
import CoreLocation

enum TurnManeuver: String, Codable {
    case straight
    case turnLeft
    case turnRight
    case slightLeft
    case slightRight
    case uTurn
    case arrive

    var systemImageName: String {
        switch self {
        case .straight: return "arrow.up"
        case .turnLeft: return "arrow.turn.up.left"
        case .turnRight: return "arrow.turn.up.right"
        case .slightLeft: return "arrow.up.left"
        case .slightRight: return "arrow.up.right"
        case .uTurn: return "arrow.uturn.down"
        case .arrive: return "mappin.and.ellipse"
        }
    }

    /// Matches `ARROWS` keys in `band-app/src/pages/index/index.ux`.
    var velaKey: String {
        switch self {
        case .straight: return "STRAIGHT"
        case .turnLeft: return "TURN_LEFT"
        case .turnRight: return "TURN_RIGHT"
        case .slightLeft: return "SLIGHT_LEFT"
        case .slightRight: return "SLIGHT_RIGHT"
        case .uTurn: return "U_TURN"
        case .arrive: return "ARRIVE"
        }
    }

    static func infer(from instruction: String) -> TurnManeuver {
        let lower = instruction.lowercased()
        if lower.contains("u-turn") || lower.contains("putar balik") {
            return .uTurn
        }
        if lower.contains("arrive") || lower.contains("destination") || lower.contains("tiba") {
            return .arrive
        }
        if lower.contains("slight left") || lower.contains("agak kiri") {
            return .slightLeft
        }
        if lower.contains("slight right") || lower.contains("agak kanan") {
            return .slightRight
        }
        if lower.contains("left") || lower.contains("kiri") {
            return .turnLeft
        }
        if lower.contains("right") || lower.contains("kanan") {
            return .turnRight
        }
        return .straight
    }
}

struct NavStepInfo: Identifiable, Equatable {
    let id = UUID()
    let maneuver: TurnManeuver
    let distanceMeters: CLLocationDistance
    let streetName: String
    let instruction: String

    var formattedDistance: String {
        if distanceMeters >= 1000 {
            return String(format: "%.1f km", distanceMeters / 1000.0)
        }
        let rounded = max(0, Int((distanceMeters / 5.0).rounded() * 5))
        return "\(rounded) m"
    }
}

struct BandPairingInfo: Equatable {
    let deviceName: String
    let macAddress: String?
    let hasEncryptKey: Bool
    let encryptKeyHex: String?
    let encryptKeyPreview: String?
    let sourceFile: String
}

struct DiscoveredBandDevice: Identifiable, Equatable {
    let id: UUID
    let name: String
    let rssi: Int
    let isLikelyXiaomi: Bool
}
