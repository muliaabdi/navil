import CoreLocation
import Foundation
import MapKit

enum MyRoutesConfig {
    static let defaultBaseUrl = "https://myroutes.muliaabdi.net"
    static let enabledKey = "myRoutesEnabled"
    static let showTrafficKey = "showTrafficLayer"
    static let showWeatherKey = "showWeatherLayer"
    static let showFloodKey = "showFloodLayer"
    static let showCctvKey = "showCctvLayer"

    static let requestTimeoutSeconds: TimeInterval = 8
    static let resourceTimeoutSeconds: TimeInterval = 10

    static let weatherCacheTtl: TimeInterval = 240
    static let floodCacheTtl: TimeInterval = 150
    static let routeCacheTtl: TimeInterval = 75
    static let cctvListCacheTtl: TimeInterval = 900

    static let nearbyFloodRadiusMeters: CLLocationDistance = 1_000
    static let maxWeatherCheckpoints = 6

    static func isEnabled(defaults: UserDefaults = .standard) -> Bool {
        defaults.object(forKey: enabledKey) as? Bool ?? true
    }

    static func isTrafficLayerEnabled(defaults: UserDefaults = .standard) -> Bool {
        defaults.object(forKey: showTrafficKey) as? Bool ?? true
    }
}

struct MyRoutesLatLng: Codable, Equatable {
    let lat: Double
    let lng: Double

    var coordinate: CLLocationCoordinate2D {
        CLLocationCoordinate2D(latitude: lat, longitude: lng)
    }
}

struct MyRoutesWeatherCheckpointRequest: Codable, Equatable {
    let id: String
    let role: String
    let label: String
    let lat: Double
    let lng: Double
    let etaMinutes: Int
}

struct MyRoutesWeatherBatchRequest: Codable {
    let checkpoints: [MyRoutesWeatherCheckpointRequest]
}

struct MyRoutesWeatherAlert: Codable, Equatable {
    let key: String?
    let title: String
    let body: String
}

struct MyRoutesWeatherCurrent: Codable, Equatable {
    let time: String?
    let temperature: Double
    let apparentTemperature: Double?
    let humidity: Double?
    let precipitation: Double?
    let weatherCode: Int?
    let cloudCover: Double?
    let pressure: Double?
    let windSpeed: Double?
    let windDirection: Double?
    let isDay: Bool?
    let conditionLabel: String
    let icon: String
    let windCompass: String?
}

struct MyRoutesWeatherForecast: Codable, Equatable {
    let current: MyRoutesWeatherCurrent?
    let alert: MyRoutesWeatherAlert?
}

struct MyRoutesArrivalWeather: Codable, Equatable {
    let hourLabel: String?
    let temperature: Double
    let precipitationProbability: Int
    let conditionLabel: String
    let icon: String
    let isDay: Bool?
}

struct MyRoutesWeatherCheckpoint: Codable, Identifiable, Equatable {
    let id: String
    let role: String
    let label: String
    let lat: Double
    let lng: Double
    let etaMinutes: Int?
    let forecast: MyRoutesWeatherForecast?
    let arrivalWeather: MyRoutesArrivalWeather?
    let severity: String

    var displayTemperature: Double? {
        arrivalWeather?.temperature ?? forecast?.current?.temperature
    }

    var displayIcon: String {
        arrivalWeather?.icon ?? forecast?.current?.icon ?? "cloud"
    }

    var displayCondition: String {
        arrivalWeather?.conditionLabel ?? forecast?.current?.conditionLabel ?? "-"
    }
}

struct MyRoutesWeatherSummary: Codable, Equatable {
    let overallSeverity: String
    let headline: String?
    let advisory: String?
    let maxRainProbability: Int?
    let activeAlerts: [MyRoutesWeatherAlert]?
}

struct MyRoutesWeatherResponse: Codable, Equatable {
    let ok: Bool
    let fetchedAt: String?
    let checkpoints: [MyRoutesWeatherCheckpoint]
    let summary: MyRoutesWeatherSummary?
}

struct MyRoutesFloodThreshold: Codable, Equatable {
    let label: String
    let cm: Double
}

struct MyRoutesFloodStation: Codable, Identifiable, Equatable {
    let id: String
    let name: String
    let river: String?
    let area: String?
    let lat: Double
    let lng: Double
    let cm: Double
    let deltaCm: Double?
    let status: String
    let thresholds: [MyRoutesFloodThreshold]?
    let readAt: String?
    let owner: String?

    var coordinate: CLLocationCoordinate2D {
        CLLocationCoordinate2D(latitude: lat, longitude: lng)
    }

    var normalizedStatus: String {
        status.lowercased()
    }

    var isAlertStatus: Bool {
        switch normalizedStatus {
        case "waspada", "siaga", "bahaya": return true
        default: return false
        }
    }

    var severityRank: Int {
        switch normalizedStatus {
        case "bahaya": return 3
        case "siaga": return 2
        case "waspada": return 1
        case "normal": return 0
        default: return -1
        }
    }
}

struct MyRoutesFloodResponse: Codable, Equatable {
    let ok: Bool
    let fetchedAt: String?
    let stations: [MyRoutesFloodStation]
}

struct MyRoutesCctvRecord: Codable, Identifiable, Equatable {
    let id: String
    let groupId: String?
    let name: String
    let area: String?
    let owner: String?
    let angleLabel: String?
    let lat: Double
    let lng: Double
    let streamUrl: String
    let streamType: String?
    let sourceUrl: String?
    let region: String?
    let online: Bool?

    var coordinate: CLLocationCoordinate2D {
        CLLocationCoordinate2D(latitude: lat, longitude: lng)
    }

    var normalizedStreamType: String {
        (streamType ?? "image").lowercased()
    }

    var isHls: Bool {
        normalizedStreamType == "hls" || streamUrl.lowercased().contains(".m3u8")
    }

    private enum CodingKeys: String, CodingKey {
        case id, groupId, name, area, owner, angleLabel, lat, lng
        case streamUrl, streamType, sourceUrl, region, online
    }

    init(
        id: String,
        groupId: String? = nil,
        name: String,
        area: String? = nil,
        owner: String? = nil,
        angleLabel: String? = nil,
        lat: Double,
        lng: Double,
        streamUrl: String,
        streamType: String? = nil,
        sourceUrl: String? = nil,
        region: String? = nil,
        online: Bool? = nil
    ) {
        self.id = id
        self.groupId = groupId
        self.name = name
        self.area = area
        self.owner = owner
        self.angleLabel = angleLabel
        self.lat = lat
        self.lng = lng
        self.streamUrl = streamUrl
        self.streamType = streamType
        self.sourceUrl = sourceUrl
        self.region = region
        self.online = online
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        groupId = try container.decodeIfPresent(String.self, forKey: .groupId)
        name = try container.decode(String.self, forKey: .name)
        area = try container.decodeIfPresent(String.self, forKey: .area)
        owner = try container.decodeIfPresent(String.self, forKey: .owner)
        angleLabel = try container.decodeIfPresent(String.self, forKey: .angleLabel)
        lat = try Self.decodeFlexibleDouble(from: container, forKey: .lat)
        lng = try Self.decodeFlexibleDouble(from: container, forKey: .lng)
        streamUrl = try container.decode(String.self, forKey: .streamUrl)
        streamType = try container.decodeIfPresent(String.self, forKey: .streamType)
        sourceUrl = try container.decodeIfPresent(String.self, forKey: .sourceUrl)
        region = try container.decodeIfPresent(String.self, forKey: .region)
        online = try container.decodeIfPresent(Bool.self, forKey: .online)
    }

    private static func decodeFlexibleDouble(
        from container: KeyedDecodingContainer<CodingKeys>,
        forKey key: CodingKeys
    ) throws -> Double {
        if let value = try? container.decode(Double.self, forKey: key), value.isFinite {
            return value
        }
        if let text = try? container.decode(String.self, forKey: key),
           let value = Double(text.trimmingCharacters(in: .whitespacesAndNewlines)),
           value.isFinite {
            return value
        }
        throw DecodingError.dataCorruptedError(
            forKey: key,
            in: container,
            debugDescription: "Expected finite number or numeric string"
        )
    }
}

struct MyRoutesCctvResponse: Codable, Equatable {
    let source: String?
    let count: Int?
    let data: [MyRoutesCctvRecord]
}

struct MyRoutesTrafficSegment: Codable, Equatable {
    let coordinates: [MyRoutesLatLng]
    let congestion: String
    let color: String
    let distance: Double
    let duration: Double
}

struct MyRoutesValueText: Codable, Equatable {
    let text: String?
    let meters: Double?
    let seconds: Double?
}

struct MyRoutesStepManeuver: Codable, Equatable {
    let type: String
    let modifier: String?
    let bearingAfter: Double?
    let bearingBefore: Double?
    let exit: Int?

    private enum CodingKeys: String, CodingKey {
        case type
        case modifier
        case bearingAfter
        case bearingAfterSnake = "bearing_after"
        case bearingBefore
        case bearingBeforeSnake = "bearing_before"
        case exit
    }

    init(
        type: String,
        modifier: String? = nil,
        bearingAfter: Double? = nil,
        bearingBefore: Double? = nil,
        exit: Int? = nil
    ) {
        self.type = type
        self.modifier = modifier
        self.bearingAfter = bearingAfter
        self.bearingBefore = bearingBefore
        self.exit = exit
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        type = try container.decode(String.self, forKey: .type)
        modifier = try container.decodeIfPresent(String.self, forKey: .modifier)
        bearingAfter = try container.decodeIfPresent(Double.self, forKey: .bearingAfter)
            ?? container.decodeIfPresent(Double.self, forKey: .bearingAfterSnake)
        bearingBefore = try container.decodeIfPresent(Double.self, forKey: .bearingBefore)
            ?? container.decodeIfPresent(Double.self, forKey: .bearingBeforeSnake)
        exit = try container.decodeIfPresent(Int.self, forKey: .exit)
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(type, forKey: .type)
        try container.encodeIfPresent(modifier, forKey: .modifier)
        try container.encodeIfPresent(bearingAfter, forKey: .bearingAfter)
        try container.encodeIfPresent(bearingBefore, forKey: .bearingBefore)
        try container.encodeIfPresent(exit, forKey: .exit)
    }
}

struct MyRoutesRouteStep: Codable, Equatable {
    let instruction: String?
    let roadName: String?
    let distance: MyRoutesValueText?
    let duration: MyRoutesValueText?
    let maneuver: MyRoutesStepManeuver?
    let location: MyRoutesLatLng?
    let bearing: Double?
    let exit: Int?
}

struct MyRoutesRouteSummary: Codable, Equatable {
    let origin: MyRoutesLatLng?
    let destination: MyRoutesLatLng?
    let distance: MyRoutesValueText?
    let duration: MyRoutesValueText?
}

struct MyRoutesRouteCandidate: Codable, Equatable {
    let id: String?
    let index: Int?
    let viaSummary: String?
    let isFastest: Bool?
    let deltaSeconds: Double?
    let deltaText: String?
    let summary: MyRoutesRouteSummary?
    let coordinates: [MyRoutesLatLng]
    let steps: [MyRoutesRouteStep]
    let trafficSegments: [MyRoutesTrafficSegment]?
    let travelMode: String?
    let engine: String?
    let hasLiveTraffic: Bool?
    let typicalDurationSeconds: Double?
}

struct MyRoutesRouteResponse: Codable, Equatable {
    let summary: MyRoutesRouteSummary?
    let coordinates: [MyRoutesLatLng]
    let steps: [MyRoutesRouteStep]
    let trafficSegments: [MyRoutesTrafficSegment]?
    let travelMode: String?
    let engine: String?
    let hasLiveTraffic: Bool?
    let typicalDurationSeconds: Double?
    let routes: [MyRoutesRouteCandidate]?
}

extension TurnManeuver {
    static func fromMyRoutes(type: String?, modifier: String?, exit: Int? = nil) -> TurnManeuver {
        let normalizedType = (type ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let normalizedModifier = modifier?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if normalizedType.contains("roundabout") || normalizedType.contains("rotary") || (exit ?? 0) > 0 {
            return .roundabout
        }
        return OsrmRouter.turn(type: normalizedType, modifier: normalizedModifier)
    }
}

struct NearbyFloodStation: Identifiable, Equatable {
    let station: MyRoutesFloodStation
    let distanceMeters: CLLocationDistance

    var id: String { station.id }
}

actor MyRoutesClient {
    static let shared = MyRoutesClient()

    private struct CacheEntry<Value> {
        let value: Value
        let expiresAt: Date
    }

    private let session: URLSession
    private var weatherCache: [String: CacheEntry<MyRoutesWeatherResponse>] = [:]
    private var floodCache: CacheEntry<MyRoutesFloodResponse>?
    private var cctvCache: CacheEntry<[MyRoutesCctvRecord]>?
    private var routeCache: [String: CacheEntry<NavRoute>] = [:]

    init(session: URLSession? = nil) {
        if let session {
            self.session = session
        } else {
            let config = URLSessionConfiguration.default
            config.timeoutIntervalForRequest = MyRoutesConfig.requestTimeoutSeconds
            config.timeoutIntervalForResource = MyRoutesConfig.resourceTimeoutSeconds
            config.waitsForConnectivity = false
            self.session = URLSession(configuration: config)
        }
    }

    // MARK: - Public API

    func fetchWeather(
        checkpoints: [MyRoutesWeatherCheckpointRequest],
        baseUrl: String = MyRoutesConfig.defaultBaseUrl
    ) async throws -> MyRoutesWeatherResponse {
        let bounded = Array(checkpoints.prefix(MyRoutesConfig.maxWeatherCheckpoints))
        guard !bounded.isEmpty else {
            throw URLError(.badURL)
        }
        let cacheKey = Self.weatherCacheKey(for: bounded, baseUrl: baseUrl)
        if let cached = weatherCache[cacheKey], cached.expiresAt > Date() {
            return cached.value
        }

        let url = try Self.makeEndpointURL(baseUrl: baseUrl, path: "/api/weather")
        let body = try JSONEncoder().encode(MyRoutesWeatherBatchRequest(checkpoints: bounded))
        let data = try await sendRequest(url: url, method: "POST", body: body)
        let decoded = try Self.decodeWeather(data)
        weatherCache[cacheKey] = CacheEntry(
            value: decoded,
            expiresAt: Date().addingTimeInterval(MyRoutesConfig.weatherCacheTtl)
        )
        return decoded
    }

    func fetchFlood(baseUrl: String = MyRoutesConfig.defaultBaseUrl) async throws -> MyRoutesFloodResponse {
        if let cached = floodCache, cached.expiresAt > Date() {
            return cached.value
        }

        let url = try Self.makeEndpointURL(baseUrl: baseUrl, path: "/api/flood")
        let data = try await sendRequest(url: url, method: "GET")
        let decoded = try Self.decodeFlood(data)
        floodCache = CacheEntry(
            value: decoded,
            expiresAt: Date().addingTimeInterval(MyRoutesConfig.floodCacheTtl)
        )
        return decoded
    }

    func fetchCctvs(baseUrl: String = MyRoutesConfig.defaultBaseUrl) async throws -> [MyRoutesCctvRecord] {
        if let cached = cctvCache, cached.expiresAt > Date() {
            return cached.value
        }

        let url = try Self.makeEndpointURL(baseUrl: baseUrl, path: "/api/cctvs")
        let data = try await sendRequest(url: url, method: "GET")
        let decoded = try Self.decodeCctvs(data)
        cctvCache = CacheEntry(
            value: decoded,
            expiresAt: Date().addingTimeInterval(MyRoutesConfig.cctvListCacheTtl)
        )
        return decoded
    }

    func fetchRoute(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        destinationName: String,
        mode: TravelMode,
        viaPoints: [CLLocationCoordinate2D] = [],
        baseUrl: String = MyRoutesConfig.defaultBaseUrl
    ) async throws -> NavRoute? {
        guard let apiMode = Self.travelModeString(for: mode) else {
            return nil
        }

        let cacheKey = Self.routeCacheKey(
            from: origin,
            to: destination,
            mode: apiMode,
            viaPoints: viaPoints,
            baseUrl: baseUrl
        )
        if let cached = routeCache[cacheKey], cached.expiresAt > Date() {
            return cached.value
        }

        let url = try Self.makeEndpointURL(baseUrl: baseUrl, path: "/api/route")
        let payload = Self.buildRouteRequestBody(
            from: origin,
            to: destination,
            apiMode: apiMode,
            viaPoints: viaPoints
        )
        let body = try JSONSerialization.data(withJSONObject: payload)
        let data = try await sendRequest(url: url, method: "POST", body: body)
        let response = try Self.decodeRoute(data)
        guard let route = Self.buildNavRoute(from: response, destinationName: destinationName) else {
            return nil
        }
        routeCache[cacheKey] = CacheEntry(
            value: route,
            expiresAt: Date().addingTimeInterval(MyRoutesConfig.routeCacheTtl)
        )
        return route
    }

    // MARK: - Static Helpers & Decoders

    // The server writes its text in Indonesian, so the UI translates the known values.
    static func floodStatusLabel(_ status: String) -> String {
        switch status.lowercased() {
        case "bahaya": return "DANGER"
        case "siaga": return "ALERT"
        case "waspada": return "WARNING"
        default: return "NORMAL"
        }
    }

    static func thresholdLabel(_ label: String) -> String {
        switch label.lowercased() {
        case "peringatan", "waspada": return "Warning"
        case "siaga": return "Alert"
        case "kritis": return "Critical"
        case "bahaya": return "Danger"
        default: return label.capitalized
        }
    }

    static func cameraAngleLabel(_ label: String) -> String {
        label
            .replacingOccurrences(of: #"^Kamera\b"#, with: "Camera", options: .regularExpression)
            .replacingOccurrences(of: #"^Arah\b"#, with: "Toward", options: .regularExpression)
    }

    static func travelModeString(for mode: TravelMode) -> String? {
        switch mode {
        case .motor: return "motorcycle"
        case .car: return "car"
        case .bike, .hike, .walk: return nil
        }
    }

    static func decodeWeather(_ data: Data) throws -> MyRoutesWeatherResponse {
        try JSONDecoder().decode(MyRoutesWeatherResponse.self, from: data)
    }

    static func decodeFlood(_ data: Data) throws -> MyRoutesFloodResponse {
        try JSONDecoder().decode(MyRoutesFloodResponse.self, from: data)
    }

    static func decodeCctvs(_ data: Data) throws -> [MyRoutesCctvRecord] {
        try JSONDecoder().decode(MyRoutesCctvResponse.self, from: data).data
    }

    static func decodeRoute(_ data: Data) throws -> MyRoutesRouteResponse {
        try JSONDecoder().decode(MyRoutesRouteResponse.self, from: data)
    }

    static func buildNavRoute(from response: MyRoutesRouteResponse, destinationName: String) -> NavRoute? {
        let primary: NavRoute?
        if let candidates = response.routes, let first = candidates.first {
            primary = buildNavRoute(
                coordinates: first.coordinates,
                steps: first.steps,
                summary: first.summary ?? response.summary,
                trafficSegments: first.trafficSegments ?? response.trafficSegments ?? [],
                engine: first.engine ?? response.engine,
                hasLiveTraffic: first.hasLiveTraffic ?? response.hasLiveTraffic ?? false,
                typicalDurationSeconds: first.typicalDurationSeconds ?? response.typicalDurationSeconds,
                destinationName: destinationName
            )
            if let primary {
                primary.alternatives = candidates.dropFirst().compactMap { alt in
                    buildNavRoute(
                        coordinates: alt.coordinates,
                        steps: alt.steps,
                        summary: alt.summary,
                        trafficSegments: alt.trafficSegments ?? [],
                        engine: alt.engine ?? response.engine,
                        hasLiveTraffic: alt.hasLiveTraffic ?? response.hasLiveTraffic ?? false,
                        typicalDurationSeconds: alt.typicalDurationSeconds,
                        destinationName: destinationName
                    )
                }
            }
        } else {
            primary = buildNavRoute(
                coordinates: response.coordinates,
                steps: response.steps,
                summary: response.summary,
                trafficSegments: response.trafficSegments ?? [],
                engine: response.engine,
                hasLiveTraffic: response.hasLiveTraffic ?? false,
                typicalDurationSeconds: response.typicalDurationSeconds,
                destinationName: destinationName
            )
        }
        return primary
    }

    private static func buildNavRoute(
        coordinates: [MyRoutesLatLng],
        steps: [MyRoutesRouteStep],
        summary: MyRoutesRouteSummary?,
        trafficSegments: [MyRoutesTrafficSegment],
        engine: String?,
        hasLiveTraffic: Bool,
        typicalDurationSeconds: Double?,
        destinationName: String
    ) -> NavRoute? {
        guard coordinates.count >= 2 else { return nil }
        let navSteps = steps.compactMap { step -> NavRouteStep? in
            guard let maneuver = step.maneuver, let loc = step.location else { return nil }
            let exitCount = step.exit ?? maneuver.exit ?? 0
            let turn = TurnManeuver.fromMyRoutes(
                type: maneuver.type,
                modifier: maneuver.modifier,
                exit: exitCount
            )
            let street = step.roadName.flatMap { $0.isEmpty ? nil : $0 } ?? turn.label
            return NavRouteStep(
                maneuver: turn,
                distance: step.distance?.meters ?? 0,
                streetName: street,
                endCoordinate: loc.coordinate,
                roundaboutExit: exitCount
            )
        }
        // Require structured maneuvers + coordinates; otherwise fall back to Valhalla/OSRM.
        guard !navSteps.isEmpty else { return nil }

        let coords = coordinates.map(\.coordinate)
        let route = NavRoute(
            polyline: MKPolyline(coordinates: coords, count: coords.count),
            steps: navSteps,
            totalDistanceMeters: summary?.distance?.meters ?? 0,
            totalDurationSeconds: summary?.duration?.seconds ?? 0
        )
        route.trafficSegments = trafficSegments
        route.engine = engine
        route.hasLiveTraffic = hasLiveTraffic
        route.typicalDurationSeconds = typicalDurationSeconds
        return route
    }

    static func buildRouteCheckpoints(
        from route: NavRoute,
        originName: String = "Start",
        destinationName: String = "Destination"
    ) -> [MyRoutesWeatherCheckpointRequest] {
        let count = route.polyline.pointCount
        guard count >= 2 else { return [] }
        let pts = route.polyline.points()
        let origin = pts[0].coordinate
        let mid = pts[count / 2].coordinate
        let dest = pts[count - 1].coordinate
        let totalMinutes = max(1, Int((route.totalDurationSeconds / 60.0).rounded()))

        return [
            MyRoutesWeatherCheckpointRequest(
                id: "origin",
                role: "origin",
                label: originName,
                lat: origin.latitude,
                lng: origin.longitude,
                etaMinutes: 0
            ),
            MyRoutesWeatherCheckpointRequest(
                id: "midpoint",
                role: "midpoint",
                label: "Midpoint",
                lat: mid.latitude,
                lng: mid.longitude,
                etaMinutes: max(1, totalMinutes / 2)
            ),
            MyRoutesWeatherCheckpointRequest(
                id: "dest",
                role: "destination",
                label: destinationName.isEmpty ? "Destination" : destinationName,
                lat: dest.latitude,
                lng: dest.longitude,
                etaMinutes: totalMinutes
            )
        ]
    }

    static func filterNearbyFloodStations(
        _ stations: [MyRoutesFloodStation],
        along polylineCoordinates: [CLLocationCoordinate2D],
        maxDistanceMeters: CLLocationDistance = MyRoutesConfig.nearbyFloodRadiusMeters
    ) -> [NearbyFloodStation] {
        guard !polylineCoordinates.isEmpty else { return [] }
        return stations
            .compactMap { station -> NearbyFloodStation? in
                let distance = minDistanceToPolylineMeters(
                    point: station.coordinate,
                    coordinates: polylineCoordinates
                )
                guard distance < maxDistanceMeters else { return nil }
                return NearbyFloodStation(station: station, distanceMeters: distance)
            }
            .sorted { lhs, rhs in
                if lhs.station.severityRank != rhs.station.severityRank {
                    return lhs.station.severityRank > rhs.station.severityRank
                }
                return lhs.distanceMeters < rhs.distanceMeters
            }
    }

    static func filterCctvAlongRoute(
        _ cameras: [MyRoutesCctvRecord],
        route: [CLLocationCoordinate2D],
        maxDistanceMeters: Double = 180.0
    ) -> [MyRoutesCctvRecord] {
        guard route.count >= 2, !cameras.isEmpty else { return [] }

        var minLat = route[0].latitude
        var maxLat = route[0].latitude
        var minLng = route[0].longitude
        var maxLng = route[0].longitude
        for coord in route.dropFirst() {
            if coord.latitude < minLat { minLat = coord.latitude }
            if coord.latitude > maxLat { maxLat = coord.latitude }
            if coord.longitude < minLng { minLng = coord.longitude }
            if coord.longitude > maxLng { maxLng = coord.longitude }
        }

        let degBuffer = (maxDistanceMeters * 2.5) / 111_000.0
        let paddedMinLat = minLat - degBuffer
        let paddedMaxLat = maxLat + degBuffer
        let paddedMinLng = minLng - degBuffer
        let paddedMaxLng = maxLng + degBuffer

        var matched: [(camera: MyRoutesCctvRecord, routeOrder: Int)] = []
        for camera in cameras {
            guard camera.lat >= paddedMinLat,
                  camera.lat <= paddedMaxLat,
                  camera.lng >= paddedMinLng,
                  camera.lng <= paddedMaxLng else {
                continue
            }
            let distance = minDistanceToPolylineMeters(
                point: camera.coordinate,
                coordinates: route
            )
            guard distance <= maxDistanceMeters else { continue }

            var nearestIndex = 0
            var bestDistSq = Double.infinity
            for (index, coord) in route.enumerated() {
                let dLat = camera.lat - coord.latitude
                let dLng = camera.lng - coord.longitude
                let distSq = dLat * dLat + dLng * dLng
                if distSq < bestDistSq {
                    bestDistSq = distSq
                    nearestIndex = index
                }
            }
            matched.append((camera: camera, routeOrder: nearestIndex))
        }

        return matched
            .sorted { $0.routeOrder < $1.routeOrder }
            .map(\.camera)
    }

    static func coordinates(from polyline: MKPolyline) -> [CLLocationCoordinate2D] {
        let count = polyline.pointCount
        guard count > 0 else { return [] }
        let ptr = polyline.points()
        return (0..<count).map { ptr[$0].coordinate }
    }

    static func minDistanceToPolylineMeters(
        point: CLLocationCoordinate2D,
        coordinates: [CLLocationCoordinate2D]
    ) -> CLLocationDistance {
        guard !coordinates.isEmpty else { return .infinity }
        if coordinates.count == 1 {
            return GeoMath.equirectangularDistanceMeters(
                lat1: point.latitude,
                lon1: point.longitude,
                lat2: coordinates[0].latitude,
                lon2: coordinates[0].longitude
            )
        }

        let cosLat = cos(point.latitude * .pi / 180.0)
        let rad = .pi / 180.0
        var minDist = Double.infinity

        for i in 0..<(coordinates.count - 1) {
            let a = coordinates[i]
            let b = coordinates[i + 1]
            let ax = (a.longitude - point.longitude) * rad * cosLat * GeoMath.earthRadiusMeters
            let ay = (a.latitude - point.latitude) * rad * GeoMath.earthRadiusMeters
            let bx = (b.longitude - point.longitude) * rad * cosLat * GeoMath.earthRadiusMeters
            let by = (b.latitude - point.latitude) * rad * GeoMath.earthRadiusMeters
            let vx = bx - ax
            let vy = by - ay
            let lenSq = vx * vx + vy * vy
            let t = lenSq > 1e-6 ? min(1.0, max(0.0, -(ax * vx + ay * vy) / lenSq)) : 0.0
            let dist = hypot(ax + t * vx, ay + t * vy)
            if dist < minDist {
                minDist = dist
            }
        }
        return minDist
    }

    static func proxyStreamURL(
        for rawStreamUrl: String,
        baseUrl: String = MyRoutesConfig.defaultBaseUrl
    ) -> URL? {
        guard let target = URL(string: rawStreamUrl.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = target.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else {
            return nil
        }
        let trimmedBase = baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard var components = URLComponents(string: "\(trimmedBase)/api/proxy-stream") else {
            return nil
        }
        components.queryItems = [URLQueryItem(name: "url", value: target.absoluteString)]
        return components.url
    }

    // MARK: - Private Networking & Cache Keys

    private static func makeEndpointURL(baseUrl: String, path: String) throws -> URL {
        let trimmed = baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard let url = URL(string: "\(trimmed)\(path)"),
              let scheme = url.scheme?.lowercased(),
              scheme == "https" || scheme == "http" else {
            throw URLError(.badURL)
        }
        return url
    }

    private func sendRequest(url: URL, method: String, body: Data? = nil) async throws -> Data {
        var request = URLRequest(url: url, timeoutInterval: MyRoutesConfig.requestTimeoutSeconds)
        request.httpMethod = method
        request.httpBody = body
        request.setValue(NavilConstants.httpUserAgent, forHTTPHeaderField: "User-Agent")
        if body != nil {
            request.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await session.data(for: request)
        guard let status = (response as? HTTPURLResponse)?.statusCode, (200...299).contains(status) else {
            throw URLError(.badServerResponse)
        }
        return data
    }

    private static func buildRouteRequestBody(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        apiMode: String,
        viaPoints: [CLLocationCoordinate2D]
    ) -> [String: Any] {
        var body: [String: Any] = [
            "origin": ["lat": origin.latitude, "lng": origin.longitude],
            "destination": ["lat": destination.latitude, "lng": destination.longitude],
            "travelMode": apiMode
        ]
        if !viaPoints.isEmpty {
            body["waypoints"] = viaPoints.map { ["lat": $0.latitude, "lng": $0.longitude] }
        }
        return body
    }

    private static func weatherCacheKey(
        for checkpoints: [MyRoutesWeatherCheckpointRequest],
        baseUrl: String
    ) -> String {
        let cells = checkpoints.map {
            String(format: "%.2f,%.2f:%d", $0.lat, $0.lng, $0.etaMinutes)
        }.joined(separator: "|")
        return "\(baseUrl)|\(cells)"
    }

    private static func routeCacheKey(
        from origin: CLLocationCoordinate2D,
        to destination: CLLocationCoordinate2D,
        mode: String,
        viaPoints: [CLLocationCoordinate2D],
        baseUrl: String
    ) -> String {
        let via = viaPoints.map {
            String(format: "%.4f,%.4f", $0.latitude, $0.longitude)
        }.joined(separator: ";")
        return String(
            format: "%@|%@|%.4f,%.4f->%.4f,%.4f|%@",
            baseUrl,
            mode,
            origin.latitude,
            origin.longitude,
            destination.latitude,
            destination.longitude,
            via
        )
    }
}
