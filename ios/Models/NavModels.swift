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

    var label: String {
        switch self {
        case .straight: return "Straight"
        case .turnLeft: return "Turn left"
        case .turnRight: return "Turn right"
        case .slightLeft: return "Slight left"
        case .slightRight: return "Slight right"
        case .uTurn: return "U-turn"
        case .arrive: return "Arrive"
        }
    }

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
}

struct NavStepInfo: Identifiable, Equatable {
    let id = UUID()
    let maneuver: TurnManeuver
    let distanceMeters: CLLocationDistance
    let streetName: String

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
