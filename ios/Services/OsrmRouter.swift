import CoreLocation
import MapKit

enum RouteRequest {
    static func data(from url: URL) async throws -> Data {
        var request = URLRequest(url: url, timeoutInterval: 10)
        request.setValue("Navil-iOS", forHTTPHeaderField: "User-Agent")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else {
            throw URLError(.badServerResponse)
        }
        return data
    }
}

/// Car and walking routes, from the same servers as the Android app.
enum OsrmRouter {
    private struct Response: Decodable { let routes: [Route] }
    private struct Route: Decodable {
        let geometry: Geometry
        let legs: [Leg]
    }
    private struct Geometry: Decodable { let coordinates: [[Double]] }
    private struct Leg: Decodable { let steps: [Step] }
    private struct Step: Decodable {
        let maneuver: Maneuver
        let name: String?
        let distance: Double
    }
    private struct Maneuver: Decodable {
        let location: [Double]
        let type: String
        let modifier: String?
    }

    static func route(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        destinationName: String,
        mode: TravelMode
    ) async throws -> NavRoute {
        // The OSRM demo server only has the car profile, so walking uses the FOSSGIS foot server.
        let base = mode == .walk
            ? "https://routing.openstreetmap.de/routed-foot/route/v1/driving/"
            : "https://router.project-osrm.org/route/v1/driving/"
        let path = "\(origin.longitude),\(origin.latitude);\(destination.longitude),\(destination.latitude)"
        let url = URL(string: base + path + "?overview=full&geometries=geojson&steps=true")!
        let data = try await RouteRequest.data(from: url)
        guard let route = try JSONDecoder().decode(Response.self, from: data).routes.first else {
            throw URLError(.cannotParseResponse)
        }

        // GeoJSON pairs are longitude first.
        func coordinate(_ pair: [Double]) -> CLLocationCoordinate2D {
            CLLocationCoordinate2D(latitude: pair[1], longitude: pair[0])
        }
        let points = route.geometry.coordinates.map(coordinate)
        let steps = (route.legs.first?.steps ?? []).map { step in
            NavRouteStep(
                maneuver: turn(type: step.maneuver.type, modifier: step.maneuver.modifier),
                distance: step.distance,
                streetName: step.name.flatMap { $0.isEmpty ? nil : $0 } ?? destinationName,
                endCoordinate: coordinate(step.maneuver.location)
            )
        }
        return NavRoute(polyline: MKPolyline(coordinates: points, count: points.count), steps: steps)
    }

    static func turn(type: String, modifier: String?) -> TurnManeuver {
        if type.lowercased() == "arrive" { return .arrive }
        let modifier = modifier?.lowercased() ?? ""
        if modifier.contains("uturn") { return .uTurn }
        if modifier.contains("slight left") { return .slightLeft }
        if modifier.contains("slight right") { return .slightRight }
        if modifier.contains("left") { return .turnLeft }
        if modifier.contains("right") { return .turnRight }
        return .straight
    }
}
