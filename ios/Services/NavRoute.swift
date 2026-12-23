import Foundation
import CoreLocation
import MapKit

/// A step ends where its maneuver happens, which is how `NavigationEngine` measures distance to a turn.
struct NavRouteStep {
    let instructions: String
    let distance: CLLocationDistance
    let polyline: MKPolyline
    var maneuver: TurnManeuver? = nil
    var streetName: String? = nil
}

/// A route from either MapKit or Valhalla. A class so a new route has a new identity.
final class NavRoute {
    let polyline: MKPolyline
    let steps: [NavRouteStep]

    init(polyline: MKPolyline, steps: [NavRouteStep]) {
        self.polyline = polyline
        self.steps = steps
    }

    convenience init(_ route: MKRoute) {
        self.init(
            polyline: route.polyline,
            steps: route.steps.map {
                NavRouteStep(instructions: $0.instructions, distance: $0.distance, polyline: $0.polyline)
            }
        )
    }
}

/// Motorcycle routing with the Valhalla `motor_scooter` profile (MapKit has none).
enum ValhallaRouter {
    private struct Response: Decodable { let trip: Trip }
    private struct Trip: Decodable { let legs: [Leg] }
    private struct Leg: Decodable {
        let shape: String
        let maneuvers: [Maneuver]
    }
    private struct Maneuver: Decodable {
        let type: Int
        let instruction: String
        let length: Double
        let begin_shape_index: Int
        let street_names: [String]?
    }

    static func route(from origin: CLLocationCoordinate2D, to destination: CLLocationCoordinate2D) async throws -> NavRoute {
        let request: [String: Any] = [
            "locations": [
                ["lat": origin.latitude, "lon": origin.longitude],
                ["lat": destination.latitude, "lon": destination.longitude]
            ],
            "costing": "motor_scooter",
            "directions_options": ["units": "kilometers"]
        ]
        var components = URLComponents(string: "https://valhalla1.openstreetmap.de/route")!
        let json = try JSONSerialization.data(withJSONObject: request)
        components.queryItems = [URLQueryItem(name: "json", value: String(decoding: json, as: UTF8.self))]
        var urlRequest = URLRequest(url: components.url!, timeoutInterval: 10)
        urlRequest.setValue("Navil-iOS", forHTTPHeaderField: "User-Agent")

        let (data, response) = try await URLSession.shared.data(for: urlRequest)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else {
            throw URLError(.badServerResponse)
        }
        guard let leg = try JSONDecoder().decode(Response.self, from: data).trip.legs.first else {
            throw URLError(.cannotParseResponse)
        }

        let points = decodePolyline6(leg.shape)
        var previous = 0
        let steps = leg.maneuvers.map { maneuver -> NavRouteStep in
            let end = min(maneuver.begin_shape_index, points.count - 1)
            let segment = Array(points[previous...max(previous, end)])
            previous = max(previous, end)
            return NavRouteStep(
                instructions: maneuver.instruction,
                distance: maneuver.length * 1000,
                polyline: MKPolyline(coordinates: segment, count: segment.count),
                maneuver: turn(for: maneuver.type),
                streetName: maneuver.street_names?.first
            )
        }
        return NavRoute(polyline: MKPolyline(coordinates: points, count: points.count), steps: steps)
    }

    // Valhalla DirectionsLeg.Maneuver.Type values.
    static func turn(for type: Int) -> TurnManeuver {
        switch type {
        case 4, 5, 6: return .arrive
        case 10, 11: return .turnRight
        case 14, 15: return .turnLeft
        case 12, 13: return .uTurn
        case 9, 18, 20, 23, 37: return .slightRight
        case 16, 19, 21, 24, 38: return .slightLeft
        default: return .straight
        }
    }

    static func decodePolyline6(_ encoded: String) -> [CLLocationCoordinate2D] {
        let bytes = Array(encoded.utf8)
        var index = 0
        var lat = 0
        var lon = 0
        var points: [CLLocationCoordinate2D] = []

        func nextDelta() -> Int {
            var result = 0
            var shift = 0
            var chunk = 0
            repeat {
                chunk = Int(bytes[index]) - 63
                index += 1
                result |= (chunk & 0x1f) << shift
                shift += 5
            } while chunk >= 0x20 && index < bytes.count
            return result & 1 != 0 ? ~(result >> 1) : result >> 1
        }

        while index < bytes.count {
            lat += nextDelta()
            lon += nextDelta()
            points.append(CLLocationCoordinate2D(latitude: Double(lat) / 1e6, longitude: Double(lon) / 1e6))
        }
        return points
    }
}
