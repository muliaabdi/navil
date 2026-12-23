import Foundation
import CoreLocation
import MapKit
import Combine

enum TravelMode: String, CaseIterable, Identifiable {
    case motor, car, walk

    var id: String { rawValue }

    var label: String {
        switch self {
        case .motor: return "Bike"
        case .car: return "Car"
        case .walk: return "Walk"
        }
    }

    var symbolName: String {
        switch self {
        case .motor: return "bicycle"
        case .car: return "car"
        case .walk: return "figure.walk"
        }
    }

    // Only used for car and walk; motorcycle goes through `ValhallaRouter`.
    var transportType: MKDirectionsTransportType {
        self == .walk ? .walking : .automobile
    }
}

@MainActor
final class NavigationEngine: NSObject, ObservableObject {
    @Published var userLocation: CLLocation?
    @Published var speedKmh: Int = 0
    @Published var headingDegrees: CLLocationDirection = 0
    @Published var searchResults: [MKMapItem] = []
    @Published var activeRoute: NavRoute?
    @Published var destinationName: String = ""
    @Published var currentStep: NavStepInfo?
    @Published var isNavigating: Bool = false {
        didSet {
            guard isNavigating != oldValue else { return }
            // A course from before this trip is stale; let the compass seed the map until GPS has one.
            if isNavigating { hasCourse = false }
            refreshLocationUpdates()
        }
    }
    private var hasCourse = false
    private var isInForeground = true
    @Published var isRerouting: Bool = false
    @Published private(set) var isSimulating: Bool = false
    @Published var errorMessage: String?
    @Published private(set) var travelMode = TravelMode(rawValue: UserDefaults.standard.string(forKey: "travel_mode") ?? "") ?? .motor

    private let locationManager = CLLocationManager()
    private var activeDestination: MKMapItem?
    private var offRouteStreak: Int = 0
    private var lastRerouteDate: Date = .distantPast
    private var stepIndex: Int = 0
    private var trackedTurn: CLLocation?
    private var closestTurnMeters = CLLocationDistance.greatestFiniteMagnitude
    private var routeRequestId = 0
    private var simulationTask: Task<Void, Never>?

    override init() {
        super.init()
        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyBestForNavigation
        locationManager.distanceFilter = 3
        locationManager.pausesLocationUpdatesAutomatically = false
    }

    func requestLocationPermission() {
        startUpdatesIfAuthorized()
    }

    func setForeground(_ foreground: Bool) {
        isInForeground = foreground
        refreshLocationUpdates()
    }

    /// GPS stays on in the background only for a route or the HUD; otherwise it stops with the app.
    private func refreshLocationUpdates() {
        let status = locationManager.authorizationStatus
        guard status == .authorizedWhenInUse || status == .authorizedAlways else { return }
        let needsBackground = isNavigating || UserDefaults.standard.bool(forKey: "hud_without_route")
        if isInForeground || needsBackground {
            startUpdatesIfAuthorized()
        } else {
            locationManager.stopUpdatingLocation()
            locationManager.stopUpdatingHeading()
            locationManager.allowsBackgroundLocationUpdates = false
        }
    }

    private func startUpdatesIfAuthorized() {
        switch locationManager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways:
            let needsBackground = isNavigating || UserDefaults.standard.bool(forKey: "hud_without_route")
            locationManager.allowsBackgroundLocationUpdates = needsBackground
            locationManager.showsBackgroundLocationIndicator = needsBackground
            locationManager.startUpdatingLocation()
            if CLLocationManager.headingAvailable() {
                locationManager.startUpdatingHeading()
            }
            if errorMessage?.hasPrefix("GPS error") == true || errorMessage?.hasPrefix("Location permission") == true {
                errorMessage = nil
            }
        case .notDetermined:
            locationManager.requestWhenInUseAuthorization()
        case .denied, .restricted:
            errorMessage = "Location permission denied. Enable it in Settings > Navil > Location."
        @unknown default:
            locationManager.requestWhenInUseAuthorization()
        }
    }

    func searchPlaces(query: String) async {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            searchResults = []
            return
        }

        // Direct support for pasting a Google Maps link or raw coordinates ("lat, lng").
        if let coord = await resolveCoordinate(from: trimmed) {
            let item = MKMapItem(placemark: MKPlacemark(coordinate: coord))
            item.name = String(format: "%.5f, %.5f", coord.latitude, coord.longitude)
            searchResults = []
            await calculateRoute(to: item)
            return
        }

        if let found = await TomTomSearch.search(trimmed, near: userLocation?.coordinate), !found.isEmpty {
            searchResults = found
            errorMessage = nil
            return
        }

        let request = MKLocalSearch.Request()
        request.naturalLanguageQuery = trimmed
        if let loc = userLocation {
            request.region = MKCoordinateRegion(
                center: loc.coordinate,
                latitudinalMeters: 20_000,
                longitudinalMeters: 20_000
            )
        }

        do {
            let response = try await MKLocalSearch(request: request).start()
            searchResults = Array(response.mapItems.prefix(8))
            errorMessage = nil
        } catch {
            errorMessage = "Search failed: \(error.localizedDescription)"
        }
    }

    private func resolveCoordinate(from input: String) async -> CLLocationCoordinate2D? {
        if let direct = Self.extractCoordinate(from: input) {
            return direct
        }
        guard input.lowercased().hasPrefix("http"), let url = URL(string: input) else {
            return nil
        }
        // Follow short Google Maps links (maps.app.goo.gl / goo.gl/maps) to read final @lat,lng URL.
        var req = URLRequest(url: url)
        req.httpMethod = "HEAD"
        req.timeoutInterval = 6
        if let (_, resp) = try? await URLSession.shared.data(for: req),
           let finalURL = resp.url?.absoluteString {
            return Self.extractCoordinate(from: finalURL)
        }
        return nil
    }

    private static func extractCoordinate(from text: String) -> CLLocationCoordinate2D? {
        let patterns = [
            #"!3d(-?\d+\.\d+)!4d(-?\d+\.\d+)"#,
            #"@(-?\d+\.\d+),(-?\d+\.\d+)"#,
            #"[?&](?:q|ll|destination)=(-?\d+\.\d+)(?:,|%2C)(-?\d+\.\d+)"#,
            #"^\s*(-?\d+\.\d+)\s*,\s*(-?\d+\.\d+)\s*$"#
        ]
        for pattern in patterns {
            guard let regex = try? NSRegularExpression(pattern: pattern, options: [.caseInsensitive]),
                  let match = regex.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
                  let r1 = Range(match.range(at: 1), in: text),
                  let r2 = Range(match.range(at: 2), in: text),
                  let lat = Double(text[r1]),
                  let lng = Double(text[r2]),
                  (-90...90).contains(lat),
                  (-180...180).contains(lng) else {
                continue
            }
            return CLLocationCoordinate2D(latitude: lat, longitude: lng)
        }
        return nil
    }

    func setTravelMode(_ mode: TravelMode) async {
        guard mode != travelMode else { return }
        travelMode = mode
        UserDefaults.standard.set(mode.rawValue, forKey: "travel_mode")
        if isNavigating, let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    /// Drives the active route, or a looping demo route, at a fixed speed. Real GPS is ignored meanwhile.
    func startSimulation() {
        endSimulation()
        let isDemo = activeRoute.map { $0.polyline.pointCount < 2 } ?? true
        let route = isDemo ? Self.demoRoute(from: userLocation?.coordinate
            ?? CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)) : activeRoute!
        let points = (0..<route.polyline.pointCount).map { route.polyline.points()[$0].coordinate }

        activeRoute = route
        if isDemo { destinationName = "Simulasi Rute (Demo)" }
        isSimulating = true
        isNavigating = true
        errorMessage = nil

        simulationTask = Task { [weak self] in
            let speedKmh = 20
            let tickSeconds = 1.2
            let stride = Double(speedKmh) / 3.6 * tickSeconds
            repeat {
                self?.stepIndex = 0
                self?.trackedTurn = nil
                var offset = 0.0
                for (from, to) in zip(points, points.dropFirst()) {
                    let length = CLLocation(latitude: from.latitude, longitude: from.longitude)
                        .distance(from: CLLocation(latitude: to.latitude, longitude: to.longitude))
                    while offset < length {
                        guard !Task.isCancelled, let self else { return }
                        let fraction = offset / length
                        self.publishSimulated(
                            CLLocationCoordinate2D(
                                latitude: from.latitude + (to.latitude - from.latitude) * fraction,
                                longitude: from.longitude + (to.longitude - from.longitude) * fraction
                            ),
                            heading: Self.bearing(from: from, to: to),
                            speedKmh: speedKmh
                        )
                        try? await Task.sleep(nanoseconds: UInt64(tickSeconds * 1_000_000_000))
                        offset += stride
                    }
                    offset -= length
                }
            } while isDemo && !Task.isCancelled
            guard !Task.isCancelled, let self, let last = points.last else { return }
            self.publishSimulated(last, heading: self.headingDegrees, speedKmh: 0)
            self.isSimulating = false
        }
    }

    private func publishSimulated(_ coordinate: CLLocationCoordinate2D, heading: CLLocationDirection, speedKmh: Int) {
        userLocation = CLLocation(latitude: coordinate.latitude, longitude: coordinate.longitude)
        headingDegrees = heading
        self.speedKmh = speedKmh
        updateCurrentStep()
    }

    private func endSimulation() {
        guard simulationTask != nil else { return }
        simulationTask?.cancel()
        simulationTask = nil
        isSimulating = false
        speedKmh = 0
        userLocation = locationManager.location
    }

    private static func bearing(from: CLLocationCoordinate2D, to: CLLocationCoordinate2D) -> CLLocationDirection {
        let lat1 = from.latitude * .pi / 180
        let lat2 = to.latitude * .pi / 180
        let dLon = (to.longitude - from.longitude) * .pi / 180
        let y = sin(dLon) * cos(lat2)
        let x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (atan2(y, x) * 180 / .pi + 360).truncatingRemainder(dividingBy: 360)
    }

    /// Same synthetic staircase as the Android app: polyline turns match each maneuver.
    private static func demoRoute(from origin: CLLocationCoordinate2D) -> NavRoute {
        let legs: [(Double, Double, TurnManeuver, String)] = [
            (0.0012, 0, .turnRight, "Jl. Asia Afrika"),
            (0.0012, 0.0012, .turnLeft, "Jl. Braga"),
            (0.0024, 0.0012, .straight, "Jl. Naripan"),
            (0.0036, 0.0012, .turnLeft, "Jl. Tamblong"),
            (0.0036, 0, .slightLeft, "Jl. Lembong"),
            (0.0026, -0.0008, .uTurn, "Jl. Merdeka"),
            (0.0034, -0.0002, .arrive, "Tujuan Simulasi")
        ]
        var points = [origin]
        let steps = legs.map { leg -> NavRouteStep in
            let end = CLLocationCoordinate2D(latitude: origin.latitude + leg.0, longitude: origin.longitude + leg.1)
            let segment = [points[points.count - 1], end]
            points.append(end)
            return NavRouteStep(
                instructions: leg.3,
                distance: 133,
                polyline: MKPolyline(coordinates: segment, count: segment.count),
                maneuver: leg.2,
                streetName: leg.3
            )
        }
        return NavRoute(polyline: MKPolyline(coordinates: points, count: points.count), steps: steps)
    }

    func calculateRoute(to destination: MKMapItem) async {
        endSimulation()
        guard let origin = (userLocation ?? locationManager.location)?.coordinate else {
            errorMessage = "GPS location unavailable. Enable location permission."
            return
        }

        routeRequestId += 1
        let requestId = routeRequestId
        do {
            let found = try await fetchRoute(from: origin, to: destination)
            guard requestId == routeRequestId else { return }
            guard let route = found else {
                errorMessage = "No route found."
                return
            }
            activeDestination = destination
            activeRoute = route
            destinationName = destination.name ?? "Destination"
            offRouteStreak = 0
            lastRerouteDate = .distantPast
            stepIndex = 0
            isNavigating = true
            isRerouting = false
            errorMessage = nil
            updateCurrentStep()
        } catch {
            guard requestId == routeRequestId else { return }
            errorMessage = "Route calculation failed: \(error.localizedDescription)"
        }
    }

    private func fetchRoute(from origin: CLLocationCoordinate2D, to destination: MKMapItem) async throws -> NavRoute? {
        if travelMode == .motor {
            return try await ValhallaRouter.route(from: origin, to: destination.placemark.coordinate)
        }
        let request = MKDirections.Request()
        request.source = MKMapItem(placemark: MKPlacemark(coordinate: origin))
        request.destination = destination
        request.transportType = travelMode.transportType
        let response = try await MKDirections(request: request).calculate()
        return response.routes.first.map { NavRoute($0) }
    }

    func stopNavigation() {
        endSimulation()
        routeRequestId += 1
        isNavigating = false
        isRerouting = false
        activeDestination = nil
        activeRoute = nil
        currentStep = nil
        destinationName = ""
        offRouteStreak = 0
        lastRerouteDate = .distantPast
        stepIndex = 0
    }

    private func updateCurrentStep() {
        guard let route = activeRoute, !route.steps.isEmpty else {
            currentStep = nil
            return
        }

        // Skip initial empty instruction if possible.
        if stepIndex == 0 && route.steps[0].instructions.isEmpty && route.steps.count > 1 {
            stepIndex = 1
        }

        if let userLoc = userLocation, stepIndex < route.steps.count - 1 {
            let step = route.steps[stepIndex]
            let count = step.polyline.pointCount
            if count > 0 {
                let endPoint = step.polyline.points()[count - 1].coordinate
                let endLoc = CLLocation(latitude: endPoint.latitude, longitude: endPoint.longitude)
                if isTurnPassed(endLoc, distance: userLoc.distance(from: endLoc)) {
                    stepIndex += 1
                }
            }
        }

        let step = route.steps[min(stepIndex, route.steps.count - 1)]
        let distance = remainingDistance(to: step)
        let street = step.streetName ?? extractStreetName(from: step.instructions)
        currentStep = NavStepInfo(
            maneuver: step.maneuver ?? TurnManeuver.infer(from: step.instructions),
            distanceMeters: distance,
            streetName: street,
            instruction: step.instructions
        )
    }

    /// Reached, or approached and now receding, so a GPS track that misses the turn point
    /// cannot leave the instruction stuck.
    private func isTurnPassed(_ turn: CLLocation, distance: CLLocationDistance) -> Bool {
        if trackedTurn.map({ $0.distance(from: turn) > 1 }) ?? true {
            trackedTurn = turn
            closestTurnMeters = .greatestFiniteMagnitude
        }
        closestTurnMeters = min(closestTurnMeters, distance)
        return distance < NavilConstants.turnReachedMeters
            || (closestTurnMeters < NavilConstants.turnNearbyMeters
                && distance > closestTurnMeters + NavilConstants.turnPassedMarginMeters)
    }

    private func remainingDistance(to step: NavRouteStep) -> CLLocationDistance {
        guard let userLoc = userLocation, step.polyline.pointCount > 0 else {
            return step.distance
        }
        let endPoint = step.polyline.points()[step.polyline.pointCount - 1].coordinate
        let endLoc = CLLocation(latitude: endPoint.latitude, longitude: endPoint.longitude)
        return userLoc.distance(from: endLoc)
    }

    private func extractStreetName(from instruction: String) -> String {
        if instruction.isEmpty { return destinationName }
        let markers = [" onto ", " ke ", " toward ", " menuju "]
        for marker in markers {
            if let range = instruction.range(of: marker, options: .caseInsensitive) {
                let suffix = String(instruction[range.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
                if !suffix.isEmpty { return suffix }
            }
        }
        return instruction
    }

    private func maybeReroute(from location: CLLocation) {
        guard isNavigating,
              !isRerouting,
              let route = activeRoute,
              let dest = activeDestination,
              route.polyline.pointCount >= 2,
              location.horizontalAccuracy >= 0,
              location.horizontalAccuracy <= 40 else {
            return
        }

        let dist = Self.distanceToPolylineMeters(point: location.coordinate, polyline: route.polyline)
        if dist <= 45.0 {
            offRouteStreak = 0
            return
        }

        offRouteStreak += 1
        guard offRouteStreak >= 2, Date().timeIntervalSince(lastRerouteDate) >= 12.0 else {
            return
        }

        offRouteStreak = 0
        lastRerouteDate = Date()
        isRerouting = true
        let origin = location.coordinate

        Task { @MainActor in
            defer { isRerouting = false }
            let requestId = routeRequestId

            if let newRoute = try? await fetchRoute(from: origin, to: dest),
               requestId == routeRequestId,
               isNavigating,
               activeDestination === dest {
                activeRoute = newRoute
                stepIndex = 0
                offRouteStreak = 0
                updateCurrentStep()
            }
        }
    }

    private static func distanceToPolylineMeters(point: CLLocationCoordinate2D, polyline: MKPolyline) -> Double {
        let count = polyline.pointCount
        guard count > 0 else { return .infinity }
        let pts = polyline.points()
        let earthRadius = 6_371_000.0
        let cosLat = cos(point.latitude * .pi / 180.0)

        if count == 1 {
            let c = pts[0].coordinate
            let dx = (c.longitude - point.longitude) * (.pi / 180.0) * cosLat * earthRadius
            let dy = (c.latitude - point.latitude) * (.pi / 180.0) * earthRadius
            return hypot(dx, dy)
        }

        var minDist = Double.infinity
        for i in 0..<(count - 1) {
            let a = pts[i].coordinate
            let b = pts[i + 1].coordinate
            let ax = (a.longitude - point.longitude) * (.pi / 180.0) * cosLat * earthRadius
            let ay = (a.latitude - point.latitude) * (.pi / 180.0) * earthRadius
            let bx = (b.longitude - point.longitude) * (.pi / 180.0) * cosLat * earthRadius
            let by = (b.latitude - point.latitude) * (.pi / 180.0) * earthRadius

            let vx = bx - ax
            let vy = by - ay
            let lenSq = vx * vx + vy * vy
            let t: Double = lenSq > 1e-6 ? min(1.0, max(0.0, -(ax * vx + ay * vy) / lenSq)) : 0.0
            let dist = hypot(ax + t * vx, ay + t * vy)
            if dist < minDist {
                minDist = dist
            }
        }
        return minDist
    }
}

extension NavigationEngine: CLLocationManagerDelegate {
    nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        Task { @MainActor in
            startUpdatesIfAuthorized()
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let latest = locations.last else { return }
        Task { @MainActor in
            guard !isSimulating else { return }
            userLocation = latest
            if errorMessage?.hasPrefix("GPS error") == true
                || errorMessage?.hasPrefix("Location permission") == true
                || errorMessage?.hasPrefix("GPS location") == true {
                errorMessage = nil
            }
            let rawSpeed = max(0, latest.speed)
            speedKmh = Int((rawSpeed * 3.6).rounded())
            // Course is noise when barely moving, so keep the last one while stopped.
            let minSpeed = travelMode == .walk ? 0.8 : 1.5
            if latest.course >= 0 && latest.speed >= minSpeed {
                headingDegrees = latest.course
                hasCourse = true
            }
            if isNavigating {
                updateCurrentStep()
                maybeReroute(from: latest)
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let heading = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        Task { @MainActor in
            guard !isSimulating else { return }
            // The compass follows the phone, which in a bag is not the direction of travel.
            let riding = isNavigating || UserDefaults.standard.bool(forKey: "hud_without_route")
            if riding && hasCourse { return }
            headingDegrees = heading
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        if let clError = error as? CLError {
            switch clError.code {
            case .locationUnknown, .headingFailure:
                // Transient condition while CoreLocation acquires a GPS/compass fix.
                return
            case .denied:
                Task { @MainActor in
                    errorMessage = "Location permission denied. Enable it in Settings > Navil > Location."
                }
                return
            default:
                break
            }
        }
        Task { @MainActor in
            errorMessage = "GPS error: \(error.localizedDescription)"
        }
    }
}
