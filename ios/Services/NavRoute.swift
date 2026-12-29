import CoreLocation
import Foundation
import MapKit

/// A step ends where its maneuver happens, which is how `NavigationEngine` measures distance to a turn.
struct NavRouteStep {
    let maneuver: TurnManeuver
    let distance: CLLocationDistance
    let streetName: String
    let endCoordinate: CLLocationCoordinate2D
    var roundaboutExit: Int = 0
}

/// A route from Valhalla or OSRM. A class so a new route has a distinct identity.
final class NavRoute {
    let polyline: MKPolyline
    let steps: [NavRouteStep]
    let totalDistanceMeters: CLLocationDistance
    let totalDurationSeconds: TimeInterval
    var alternatives: [NavRoute] = []
    var trafficSegments: [MyRoutesTrafficSegment] = []
    var engine: String? = nil
    var hasLiveTraffic: Bool = false
    var typicalDurationSeconds: TimeInterval? = nil

    fileprivate lazy var points: [MKMapPoint] = Array(
        UnsafeBufferPointer(start: polyline.points(), count: polyline.pointCount)
    )

    fileprivate lazy var lengths: [CLLocationDistance] = {
        guard let first = points.first else { return [] }
        let metre = MKMapPointsPerMeterAtLatitude(first.coordinate.latitude)
        var lengths = [0.0]
        for (a, b) in zip(points, points.dropFirst()) {
            lengths.append(lengths[lengths.count - 1] + hypot(b.x - a.x, b.y - a.y) / metre)
        }
        return lengths
    }()

    var effectiveTotalDistance: CLLocationDistance {
        if totalDistanceMeters > 0 { return totalDistanceMeters }
        if let last = lengths.last, last > 0 { return last }
        return steps.reduce(0) { $0 + $1.distance }
    }

    init(
        polyline: MKPolyline,
        steps: [NavRouteStep],
        totalDistanceMeters: CLLocationDistance = 0,
        totalDurationSeconds: TimeInterval = 0
    ) {
        self.polyline = polyline
        self.steps = steps
        self.totalDistanceMeters = totalDistanceMeters
        self.totalDurationSeconds = totalDurationSeconds
    }

    func remainingDistance(from rider: CLLocationCoordinate2D) -> CLLocationDistance {
        guard points.count >= 2 else { return effectiveTotalDistance }
        let here = MKMapPoint(rider)
        var bestDistSq = Double.greatestFiniteMagnitude
        var traveled: CLLocationDistance = 0

        for i in 0..<(points.count - 1) {
            let a = points[i]
            let b = points[i + 1]
            let vx = b.x - a.x
            let vy = b.y - a.y
            let lenSq = vx * vx + vy * vy
            let t = lenSq > 1e-6 ? min(1.0, max(0.0, ((here.x - a.x) * vx + (here.y - a.y) * vy) / lenSq)) : 0.0
            let dx = here.x - (a.x + t * vx)
            let dy = here.y - (a.y + t * vy)
            let distSq = dx * dx + dy * dy
            if distSq < bestDistSq {
                bestDistSq = distSq
                traveled = lengths[i] + t * (lengths[i + 1] - lengths[i])
            }
        }
        let polyTotal = lengths.last ?? 0
        guard polyTotal > 0 else { return max(0, effectiveTotalDistance) }
        let fraction = max(0.0, min(1.0, (polyTotal - traveled) / polyTotal))
        return effectiveTotalDistance * fraction
    }

    func estimatedRemainingSeconds(remainingMeters: CLLocationDistance, mode: TravelMode) -> TimeInterval {
        let clamped = max(0.0, remainingMeters)
        let total = effectiveTotalDistance
        if total > 0, totalDurationSeconds > 0 {
            return totalDurationSeconds * (clamped / total)
        }
        let nominalSpeedMs: Double
        switch mode {
        case .motor: nominalSpeedMs = 9.7
        case .car: nominalSpeedMs = 11.1
        case .bike: nominalSpeedMs = 4.2
        case .hike: nominalSpeedMs = 1.2
        case .walk: nominalSpeedMs = 1.4
        }
        return clamped / nominalSpeedMs
    }
}

struct TurnArrow: Identifiable {
    let id: Int
    let shaft: [CLLocationCoordinate2D]
    let bearing: CLLocationDirection
}

extension NavRoute {
    func turnArrows(from rider: CLLocationCoordinate2D) -> [TurnArrow] {
        guard points.count > 2 else { return [] }
        func point(at s: Double) -> MKMapPoint {
            guard let i = lengths.firstIndex(where: { $0 >= s }), i > 0 else {
                return s <= 0 ? points[0] : points[points.count - 1]
            }
            let span = lengths[i] - lengths[i - 1]
            let t = span > 0 ? (s - lengths[i - 1]) / span : 0
            return MKMapPoint(x: points[i - 1].x + (points[i].x - points[i - 1].x) * t,
                              y: points[i - 1].y + (points[i].y - points[i - 1].y) * t)
        }
        func angle(_ a: MKMapPoint, _ b: MKMapPoint) -> Double { atan2(b.y - a.y, b.x - a.x) }

        let here = MKMapPoint(rider)
        let riderAt = points.indices.min {
            points[$0].distance(to: here) < points[$1].distance(to: here)
        } ?? 0

        var arrows: [TurnArrow] = []
        var drawnUpTo = lengths[riderAt]
        for i in 1..<(points.count - 1) where arrows.count < 2 && lengths[i] > drawnUpTo {
            let s = lengths[i]
            let turn = angle(points[i], point(at: s + 25)) - angle(point(at: s - 25), points[i])
            guard abs(atan2(sin(turn), cos(turn))) > .pi / 5 else { continue }

            var shaft = [point(at: s - 45)]
            shaft += points.indices.filter { lengths[$0] > s - 45 && lengths[$0] < s + 38 }.map { points[$0] }
            shaft.append(point(at: s + 38))
            // Map points grow southward, so atan2 from east turns clockwise into a compass bearing.
            let heading = angle(point(at: s + 28), shaft[shaft.count - 1]) * 180 / .pi + 90
            arrows.append(TurnArrow(id: i, shaft: shaft.map(\.coordinate), bearing: heading))
            drawnUpTo = s + 52
        }
        return arrows
    }
}

/// Primary Valhalla POST router supporting `motor_scooter` (no tolls), `auto` (`avoidTolls`), `bicycle`, and `pedestrian`.
enum ValhallaRouter {
    static let endpoint = URL(string: "https://valhalla1.openstreetmap.de/route")!

    private struct Response: Decodable {
        let trip: Trip
        let alternates: [Alternate]?
    }
    private struct Alternate: Decodable { let trip: Trip }
    private struct Trip: Decodable {
        let legs: [Leg]
        let summary: Summary?
    }
    private struct Summary: Decodable {
        let length: Double?
        let time: Double?
    }
    private struct Leg: Decodable {
        let shape: String
        let maneuvers: [Maneuver]
    }
    private struct Maneuver: Decodable {
        let type: Int
        let length: Double
        let begin_shape_index: Int
        let street_names: [String]?
        let roundabout_exit_count: Int?
    }

    static func route(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        destinationName: String,
        mode: TravelMode = .motor,
        avoidTolls: Bool = false,
        viaPoints: [CLLocationCoordinate2D] = []
    ) async throws -> NavRoute {
        let body = try buildRequestData(
            from: origin,
            to: destination,
            mode: mode,
            avoidTolls: avoidTolls,
            viaPoints: viaPoints
        )
        let data = try await RouteRequest.postJSON(to: endpoint, body: body)
        return try parseResponse(data, destinationName: destinationName)
    }

    static func buildRequestObject(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        mode: TravelMode,
        avoidTolls: Bool = false,
        viaPoints: [CLLocationCoordinate2D] = []
    ) -> [String: Any] {
        var locations: [[String: Any]] = [["lat": origin.latitude, "lon": origin.longitude]]
        for via in viaPoints {
            locations.append(["lat": via.latitude, "lon": via.longitude, "type": "break"])
        }
        locations.append(["lat": destination.latitude, "lon": destination.longitude])

        let costing: String
        let costingOptions: [String: Any]
        switch mode {
        case .motor:
            costing = "motor_scooter"
            let scooterOpts: [String: Any] = [
                "use_tolls": 0.0,
                "use_highways": 0.0,
                "use_primary": 0.7,
                "top_speed": 70 as Int
            ]
            costingOptions = ["motor_scooter": scooterOpts]
        case .car:
            costing = "auto"
            let autoOpts: [String: Any] = avoidTolls
                ? ["use_tolls": 0.0, "toll_booth_penalty": 3600.0, "use_highways": 0.35]
                : ["use_tolls": 0.85, "use_highways": 1.0]
            costingOptions = ["auto": autoOpts]
        case .walk:
            costing = "pedestrian"
            let pedOpts: [String: Any] = [
                "walking_speed": 5.1,
                "use_ferry": 0.0
            ]
            costingOptions = ["pedestrian": pedOpts]
        case .bike:
            costing = "bicycle"
            costingOptions = ["bicycle": ["use_roads": 0.3]]
        case .hike:
            costing = "pedestrian"
            costingOptions = ["pedestrian": ["use_tracks": 1.0]]
        }

        return [
            "locations": locations,
            "costing": costing,
            "costing_options": costingOptions,
            "directions_options": ["units": "kilometers", "language": "id-ID"],
            "alternates": 1
        ]
    }

    static func buildRequestData(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        mode: TravelMode,
        avoidTolls: Bool = false,
        viaPoints: [CLLocationCoordinate2D] = []
    ) throws -> Data {
        let obj = buildRequestObject(
            from: origin,
            to: destination,
            mode: mode,
            avoidTolls: avoidTolls,
            viaPoints: viaPoints
        )
        return try JSONSerialization.data(withJSONObject: obj)
    }

    static func parseResponse(_ data: Data, destinationName: String) throws -> NavRoute {
        let response = try JSONDecoder().decode(Response.self, from: data)
        let primary = try route(from: response.trip, destinationName: destinationName)
        primary.alternatives = (response.alternates ?? []).compactMap {
            try? self.route(from: $0.trip, destinationName: destinationName)
        }
        return primary
    }

    private static func route(from trip: Trip, destinationName: String) throws -> NavRoute {
        guard !trip.legs.isEmpty else {
            throw URLError(.cannotParseResponse)
        }

        var allPoints: [CLLocationCoordinate2D] = []
        var allSteps: [NavRouteStep] = []
        let lastLegIndex = trip.legs.count - 1

        for (legIndex, leg) in trip.legs.enumerated() {
            let legPoints = decodePolyline6(leg.shape)
            guard !legPoints.isEmpty else { continue }
            let offset: Int
            if allPoints.isEmpty {
                offset = 0
                allPoints.append(contentsOf: legPoints)
            } else {
                // Consecutive legs share the break vertex; drop the duplicate while shifting shape indices.
                offset = allPoints.count - 1
                allPoints.append(contentsOf: legPoints.dropFirst())
            }

            for maneuver in leg.maneuvers {
                let mapped = turn(for: maneuver.type)
                if legIndex < lastLegIndex && mapped == .arrive { continue }
                let pointIndex = min(max(0, offset + maneuver.begin_shape_index), allPoints.count - 1)
                allSteps.append(
                    NavRouteStep(
                        maneuver: mapped,
                        distance: maneuver.length * 1000.0,
                        streetName: maneuver.street_names?.first { !$0.isEmpty } ?? destinationName,
                        endCoordinate: allPoints[pointIndex],
                        roundaboutExit: maneuver.roundabout_exit_count ?? 0
                    )
                )
            }
        }

        guard !allPoints.isEmpty else {
            throw URLError(.cannotParseResponse)
        }

        let totalDistance = (trip.summary?.length ?? 0) * 1000.0
        let totalDuration = trip.summary?.time ?? 0
        return NavRoute(
            polyline: MKPolyline(coordinates: allPoints, count: allPoints.count),
            steps: allSteps,
            totalDistanceMeters: totalDistance,
            totalDurationSeconds: totalDuration
        )
    }

    static func turn(for type: Int) -> TurnManeuver {
        switch type {
        case 4, 5, 6: return .arrive
        case 9, 37: return .slightRight
        case 10: return .turnRight
        case 11: return .sharpRight
        case 12, 13: return .uTurn
        case 14: return .sharpLeft
        case 15: return .turnLeft
        case 16, 38: return .slightLeft
        case 18, 20: return .forkRight
        case 19, 21: return .forkLeft
        case 23: return .keepRight
        case 24: return .keepLeft
        case 26, 27: return .roundabout
        default: return .straight
        }
    }

    static func decodePolyline6(_ encoded: String) -> [CLLocationCoordinate2D] {
        let bytes = Array(encoded.utf8)
        var index = 0
        var lat = 0
        var lon = 0
        var points: [CLLocationCoordinate2D] = []

        func nextDelta() -> Int? {
            var result = 0
            var shift = 0
            while index < bytes.count {
                let chunk = Int(bytes[index]) - 63
                index += 1
                result |= (chunk & 0x1f) << shift
                shift += 5
                if chunk < 0x20 {
                    return result & 1 != 0 ? ~(result >> 1) : result >> 1
                }
                if shift >= 64 { return nil }
            }
            return nil
        }

        while index < bytes.count {
            guard let dLat = nextDelta(), let dLon = nextDelta() else { break }
            lat += dLat
            lon += dLon
            points.append(CLLocationCoordinate2D(latitude: Double(lat) / 1e6, longitude: Double(lon) / 1e6))
        }
        return points
    }
}
