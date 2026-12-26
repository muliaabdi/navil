import Combine
import CoreLocation
import Foundation
import MapKit

enum TravelMode: String, CaseIterable, Identifiable {
    case motor, car, bike, hike, walk

    var id: String { rawValue }

    var label: String {
        switch self {
        case .motor: return "Motor"
        case .car: return "Car"
        case .bike: return "Cycle"
        case .hike: return "Hike"
        case .walk: return "Walk"
        }
    }

    var symbolName: String {
        switch self {
        case .motor: return "scooter"
        case .car: return "car"
        case .bike: return "bicycle"
        case .hike: return "figure.hiking"
        case .walk: return "figure.walk"
        }
    }

    var isOnFoot: Bool { self == .walk || self == .hike }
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
    @Published var remainingDistanceMeters: CLLocationDistance = 0
    @Published var etaSeconds: TimeInterval = 0
    @Published var turnProgress: Int = -1
    @Published var isOffRoute: Bool = false
    @Published var offRouteMeters: Int = 0
    @Published var isNavigating: Bool = false {
        didSet {
            guard isNavigating != oldValue else { return }
            // Clear stale course from a previous trip so compass seeds orientation until moving.
            if isNavigating { hasCourse = false }
            refreshLocationUpdates()
        }
    }
    @Published var isRerouting: Bool = false
    @Published private(set) var isSimulating: Bool = false
    @Published var errorMessage: String?
    @Published private(set) var travelMode = TravelMode(rawValue: UserDefaults.standard.string(forKey: "travel_mode") ?? "") ?? .motor
    @Published private(set) var avoidTolls: Bool = UserDefaults.standard.bool(forKey: "avoid_tolls")
    @Published private(set) var northUpLocked: Bool = UserDefaults.standard.bool(forKey: "north_up_locked")

    private var hasCourse = false
    private var currentSpeedMs: Double = 0
    private var lastGpsCourse: CLLocationDirection?
    private var smoothedCompassHeading: CLLocationDirection?
    private var isInForeground = true
    private let locationManager = CLLocationManager()
    private var activeDestination: MKMapItem?
    private var offRouteStreak: Int = 0
    private var lastRerouteDate: Date = .distantPast
    private var stepIndex: Int = 0
    private var trackedTurn: CLLocation?
    private var closestTurnMeters = CLLocationDistance.greatestFiniteMagnitude
    private var turnProgressPolicy = TurnProgressPolicy()
    private var routeRequestId = 0
    private var simulationTask: Task<Void, Never>?

    override init() {
        super.init()
        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyBestForNavigation
        locationManager.distanceFilter = 3
        locationManager.headingFilter = 4
        locationManager.pausesLocationUpdatesAutomatically = false
    }

    func requestLocationPermission() {
        startUpdatesIfAuthorized()
    }

    func setForeground(_ foreground: Bool) {
        isInForeground = foreground
        refreshLocationUpdates()
    }

    func setNorthUpLocked(_ locked: Bool) {
        guard locked != northUpLocked else { return }
        northUpLocked = locked
        UserDefaults.standard.set(locked, forKey: "north_up_locked")
        refreshEffectiveHeading()
    }

    func setAvoidTolls(_ avoid: Bool) async {
        guard avoid != avoidTolls else { return }
        avoidTolls = avoid
        UserDefaults.standard.set(avoid, forKey: "avoid_tolls")
        if isNavigating, travelMode == .car, let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    private func refreshEffectiveHeading() {
        if northUpLocked {
            headingDegrees = 0
            return
        }
        if (currentSpeedMs < NavilConstants.compassMaxSpeedMs || travelMode.isOnFoot),
           let compass = smoothedCompassHeading {
            headingDegrees = compass
        } else if let course = lastGpsCourse {
            headingDegrees = course
        } else if let compass = smoothedCompassHeading {
            headingDegrees = compass
        }
    }

    /// GPS stays active in the background only for an active route or free-ride HUD.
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

        if SharedPlaceParser.findLink(trimmed) != nil || SharedPlaceParser.coordinate(trimmed) != nil {
            await searchSharedPlace(trimmed)
        } else {
            await searchByName(trimmed)
        }
    }

    func searchSharedPlace(_ sharedText: String) async {
        let place = await SharedPlaceResolver().resolve(sharedText)
        if let coordinate = place.coordinate {
            let item = MKMapItem(placemark: MKPlacemark(coordinate: coordinate))
            item.name = place.name ?? "Shared location"
            searchResults = [item]
            errorMessage = nil
        } else if let name = place.name {
            await searchByName(name)
        } else {
            errorMessage = "Search failed: no place found in the shared text"
        }
    }

    private func searchByName(_ trimmed: String) async {
        if let found = await PhotonSearch.search(trimmed, near: userLocation?.coordinate), !found.isEmpty {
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

    func setTravelMode(_ mode: TravelMode) async {
        guard mode != travelMode else { return }
        travelMode = mode
        UserDefaults.standard.set(mode.rawValue, forKey: "travel_mode")
        refreshEffectiveHeading()
        if isNavigating, let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    func startSimulation() {
        endSimulation()
        let isDemo = activeRoute.map { $0.polyline.pointCount < 2 } ?? true
        let route = isDemo ? Self.demoRoute(from: userLocation?.coordinate
            ?? CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191)) : activeRoute!
        let points = (0..<route.polyline.pointCount).map { route.polyline.points()[$0].coordinate }

        activeRoute = route
        if isDemo { destinationName = "Demo Route" }
        turnProgressPolicy.reset()
        isOffRoute = false
        offRouteMeters = 0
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
                self?.turnProgressPolicy.reset()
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
            self.publishSimulated(last, heading: self.lastGpsCourse ?? self.headingDegrees, speedKmh: 0)
            self.isSimulating = false
        }
    }

    private func publishSimulated(_ coordinate: CLLocationCoordinate2D, heading: CLLocationDirection, speedKmh: Int) {
        userLocation = CLLocation(latitude: coordinate.latitude, longitude: coordinate.longitude)
        lastGpsCourse = heading
        currentSpeedMs = Double(speedKmh) / 3.6
        headingDegrees = northUpLocked ? 0 : heading
        self.speedKmh = speedKmh
        isOffRoute = false
        offRouteMeters = 0
        updateCurrentStep()
    }

    private func endSimulation() {
        guard simulationTask != nil else { return }
        simulationTask?.cancel()
        simulationTask = nil
        isSimulating = false
        speedKmh = 0
        currentSpeedMs = 0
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

    private static func demoRoute(from origin: CLLocationCoordinate2D) -> NavRoute {
        let legs: [(Double, Double, TurnManeuver, String)] = [
            (0.0012, 0, .turnRight, "Jl. Asia Afrika"),
            (0.0012, 0.0012, .turnLeft, "Jl. Braga"),
            (0.0024, 0.0012, .straight, "Jl. Naripan"),
            (0.0036, 0.0012, .turnLeft, "Jl. Tamblong"),
            (0.0036, 0, .slightLeft, "Jl. Lembong"),
            (0.0026, -0.0008, .uTurn, "Jl. Merdeka"),
            (0.0034, -0.0002, .arrive, "Demo Destination")
        ]
        var points = [origin]
        let steps = legs.map { leg -> NavRouteStep in
            let end = CLLocationCoordinate2D(latitude: origin.latitude + leg.0, longitude: origin.longitude + leg.1)
            points.append(end)
            return NavRouteStep(maneuver: leg.2, distance: 133, streetName: leg.3, endCoordinate: end)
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
            let route = try await fetchRoute(from: origin, to: destination)
            guard requestId == routeRequestId else { return }
            activeDestination = destination
            activeRoute = route
            destinationName = destination.name ?? "Destination"
            offRouteStreak = 0
            isOffRoute = false
            offRouteMeters = 0
            lastRerouteDate = .distantPast
            turnProgressPolicy.reset()
            stepIndex = Self.firstStepIndex(of: route)
            isNavigating = true
            isRerouting = false
            errorMessage = nil
            updateCurrentStep()
        } catch {
            guard requestId == routeRequestId else { return }
            errorMessage = "Route calculation failed: \(error.localizedDescription)"
        }
    }

    func useAlternativeRoute() {
        guard let current = activeRoute, let next = current.alternatives.first else { return }
        next.alternatives = Array(current.alternatives.dropFirst()) + [current]
        // Cleared so the swapped routes never retain each other.
        current.alternatives = []
        activeRoute = next
        stepIndex = Self.firstStepIndex(of: next)
        offRouteStreak = 0
        turnProgressPolicy.reset()
        updateCurrentStep()
    }

    private func fetchRoute(from origin: CLLocationCoordinate2D, to destination: MKMapItem) async throws -> NavRoute {
        let target = destination.placemark.coordinate
        let name = destination.name ?? "Destination"
        return try await NavRouter.route(
            from: origin,
            to: target,
            destinationName: name,
            mode: travelMode,
            avoidTolls: avoidTolls
        )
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
        remainingDistanceMeters = 0
        etaSeconds = 0
        turnProgress = -1
        isOffRoute = false
        offRouteMeters = 0
        offRouteStreak = 0
        lastRerouteDate = .distantPast
        stepIndex = 0
        turnProgressPolicy.reset()
    }

    private func updateCurrentStep() {
        guard let route = activeRoute, !route.steps.isEmpty else {
            currentStep = nil
            remainingDistanceMeters = 0
            etaSeconds = 0
            turnProgress = -1
            return
        }

        if let here = userLocation, stepIndex < route.steps.count - 1 {
            let turn = location(of: route.steps[stepIndex])
            if isTurnPassed(turn, distance: here.distance(from: turn)) {
                stepIndex += 1
            }
        }

        let clampedIndex = min(stepIndex, route.steps.count - 1)
        let step = route.steps[clampedIndex]
        let stepDistance = userLocation?.distance(from: location(of: step)) ?? step.distance
        currentStep = NavStepInfo(
            maneuver: step.maneuver,
            distanceMeters: stepDistance,
            streetName: step.streetName
        )

        let stepKey = "\(clampedIndex)_\(step.maneuver.velaKey)_\(step.streetName)"
        turnProgress = turnProgressPolicy.progress(stepKey: stepKey, remainingMeters: stepDistance)

        if let here = userLocation?.coordinate {
            let remaining = route.remainingDistance(from: here)
            remainingDistanceMeters = remaining
            etaSeconds = route.estimatedRemainingSeconds(remainingMeters: remaining, mode: travelMode)
        } else {
            let total = route.effectiveTotalDistance
            remainingDistanceMeters = total
            etaSeconds = route.estimatedRemainingSeconds(remainingMeters: total, mode: travelMode)
        }
    }

    private static func firstStepIndex(of route: NavRoute) -> Int {
        route.steps.count > 1 ? 1 : 0
    }

    private func location(of step: NavRouteStep) -> CLLocation {
        CLLocation(latitude: step.endCoordinate.latitude, longitude: step.endCoordinate.longitude)
    }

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

    private func maybeReroute(from location: CLLocation) {
        guard isNavigating,
              let route = activeRoute,
              route.polyline.pointCount >= 2,
              location.horizontalAccuracy >= 0,
              location.horizontalAccuracy <= 40 else {
            return
        }

        let dist = Self.distanceToPolylineMeters(point: location.coordinate, polyline: route.polyline)
        if dist <= NavilConstants.offRouteAlertMeters {
            offRouteStreak = 0
            isOffRoute = false
            offRouteMeters = 0
            return
        }

        isOffRoute = true
        offRouteMeters = Int(dist.rounded())

        guard !isRerouting, let dest = activeDestination else { return }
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
                stepIndex = Self.firstStepIndex(of: newRoute)
                offRouteStreak = 0
                isOffRoute = false
                offRouteMeters = 0
                turnProgressPolicy.reset()
                updateCurrentStep()
            }
        }
    }

    static func distanceToPolylineMeters(point: CLLocationCoordinate2D, polyline: MKPolyline) -> Double {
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
            currentSpeedMs = rawSpeed
            speedKmh = Int((rawSpeed * 3.6).rounded())

            if latest.course >= 0 && rawSpeed >= NavilConstants.compassMaxSpeedMs && !travelMode.isOnFoot {
                lastGpsCourse = latest.course
                hasCourse = true
                headingDegrees = northUpLocked ? 0 : latest.course
            } else {
                refreshEffectiveHeading()
            }

            if isNavigating {
                updateCurrentStep()
                maybeReroute(from: latest)
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let raw = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        guard raw >= 0 else { return }
        Task { @MainActor in
            guard !isSimulating else { return }
            if let current = smoothedCompassHeading {
                smoothedCompassHeading = CompassMath.smoothAzimuthDegrees(current: current, target: raw)
            } else {
                smoothedCompassHeading = raw
            }

            if northUpLocked {
                headingDegrees = 0
            } else if currentSpeedMs < NavilConstants.compassMaxSpeedMs || travelMode.isOnFoot || !hasCourse {
                headingDegrees = smoothedCompassHeading ?? raw
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        if let clError = error as? CLError {
            switch clError.code {
            case .locationUnknown, .headingFailure:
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
