import CoreLocation
import Foundation
import MapKit

enum RouteRequest {
    static func data(from url: URL) async throws -> Data {
        var request = URLRequest(url: url, timeoutInterval: 12)
        request.setValue(NavilConstants.httpUserAgent, forHTTPHeaderField: "User-Agent")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let status = (response as? HTTPURLResponse)?.statusCode, (200...299).contains(status) else {
            throw URLError(.badServerResponse)
        }
        return data
    }

    static func postJSON(to url: URL, body: Data) async throws -> Data {
        var request = URLRequest(url: url, timeoutInterval: 12)
        request.httpMethod = "POST"
        request.httpBody = body
        request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        request.setValue(NavilConstants.httpUserAgent, forHTTPHeaderField: "User-Agent")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let status = (response as? HTTPURLResponse)?.statusCode, (200...299).contains(status) else {
            throw URLError(.badServerResponse)
        }
        return data
    }
}

enum NavRouter {
    static func route(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        destinationName: String,
        mode: TravelMode,
        avoidTolls: Bool = false,
        viaPoints: [CLLocationCoordinate2D] = []
    ) async throws -> NavRoute {
        if MyRoutesConfig.isEnabled(),
           MyRoutesConfig.isTrafficLayerEnabled(),
           mode == .motor || (mode == .car && !avoidTolls),
           let liveRoute = try? await MyRoutesClient.shared.fetchRoute(
               from: origin,
               to: destination,
               destinationName: destinationName,
               mode: mode,
               viaPoints: viaPoints
           ) {
            return liveRoute
        }
        do {
            return try await ValhallaRouter.route(
                from: origin,
                to: destination,
                destinationName: destinationName,
                mode: mode,
                avoidTolls: avoidTolls,
                viaPoints: viaPoints
            )
        } catch {
            // OSRM cannot exclude tolls and has no scooter, cycle or hiking profile.
            guard mode == .walk || (mode == .car && !avoidTolls) else {
                throw error
            }
            return try await OsrmRouter.route(
                from: origin,
                to: destination,
                destinationName: destinationName,
                mode: mode,
                viaPoints: viaPoints
            )
        }
    }
}

/// FOSSGIS and OSRM fallback router for car and pedestrian modes.
enum OsrmRouter {
    private struct Response: Decodable { let routes: [Route] }
    private struct Route: Decodable {
        let geometry: Geometry
        let legs: [Leg]
        let distance: Double?
        let duration: Double?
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
        let exit: Int?
    }

    static func route(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        destinationName: String,
        mode: TravelMode,
        viaPoints: [CLLocationCoordinate2D] = []
    ) async throws -> NavRoute {
        let bases: [String]
        switch mode {
        case .walk:
            bases = ["https://routing.openstreetmap.de/routed-foot/route/v1/driving/"]
        case .car:
            bases = [
                "https://routing.openstreetmap.de/routed-car/route/v1/driving/",
                "https://router.project-osrm.org/route/v1/driving/"
            ]
        case .motor, .bike, .hike:
            throw URLError(.unsupportedURL)
        }

        let waypoints = ([origin] + viaPoints + [destination])
            .map { "\($0.longitude),\($0.latitude)" }
            .joined(separator: ";")

        var lastError: Error = URLError(.cannotConnectToHost)
        for base in bases {
            guard let url = URL(string: "\(base)\(waypoints)?overview=full&geometries=geojson&steps=true") else {
                continue
            }
            do {
                let data = try await RouteRequest.data(from: url)
                return try parseResponse(data, destinationName: destinationName)
            } catch {
                lastError = error
            }
        }
        throw lastError
    }

    static func parseResponse(_ data: Data, destinationName: String) throws -> NavRoute {
        guard let route = try JSONDecoder().decode(Response.self, from: data).routes.first else {
            throw URLError(.cannotParseResponse)
        }

        // GeoJSON pairs are [longitude, latitude].
        func coordinate(_ pair: [Double]) -> CLLocationCoordinate2D? {
            guard pair.count >= 2 else { return nil }
            return CLLocationCoordinate2D(latitude: pair[1], longitude: pair[0])
        }

        let points = route.geometry.coordinates.compactMap(coordinate)
        guard !points.isEmpty else {
            throw URLError(.cannotParseResponse)
        }

        let steps = route.legs.flatMap { $0.steps }.compactMap { step -> NavRouteStep? in
            guard let coord = coordinate(step.maneuver.location) else { return nil }
            return NavRouteStep(
                maneuver: turn(type: step.maneuver.type, modifier: step.maneuver.modifier),
                distance: step.distance,
                streetName: step.name.flatMap { $0.isEmpty ? nil : $0 } ?? destinationName,
                endCoordinate: coord,
                roundaboutExit: step.maneuver.exit ?? 0
            )
        }

        return NavRoute(
            polyline: MKPolyline(coordinates: points, count: points.count),
            steps: steps,
            totalDistanceMeters: route.distance ?? 0,
            totalDurationSeconds: route.duration ?? 0
        )
    }

    static func turn(type: String, modifier: String?) -> TurnManeuver {
        let type = type.lowercased()
        let modifier = modifier?.lowercased() ?? ""
        if type == "arrive" { return .arrive }
        if type.contains("roundabout") || type.contains("rotary") { return .roundabout }
        if modifier.contains("uturn") { return .uTurn }
        if type == "fork" {
            if modifier.contains("left") { return .forkLeft }
            if modifier.contains("right") { return .forkRight }
        }
        if modifier.contains("sharp left") { return .sharpLeft }
        if modifier.contains("sharp right") { return .sharpRight }
        if modifier.contains("slight left") { return .slightLeft }
        if modifier.contains("slight right") { return .slightRight }
        if type == "merge" || type == "off ramp" || type == "on ramp" || modifier.contains("keep") {
            if modifier.contains("left") { return .keepLeft }
            if modifier.contains("right") { return .keepRight }
        }
        if modifier.contains("left") { return .turnLeft }
        if modifier.contains("right") { return .turnRight }
        return .straight
    }
}
