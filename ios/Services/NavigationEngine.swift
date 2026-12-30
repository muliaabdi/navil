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

struct SharedPlaceMarker: Identifiable, Equatable {
    let id = UUID()
    let name: String
    let coordinate: CLLocationCoordinate2D

    static func == (lhs: SharedPlaceMarker, rhs: SharedPlaceMarker) -> Bool {
        lhs.id == rhs.id
            && lhs.name == rhs.name
            && lhs.coordinate.latitude == rhs.coordinate.latitude
            && lhs.coordinate.longitude == rhs.coordinate.longitude
    }

    var mapItem: MKMapItem {
        let item = MKMapItem(placemark: MKPlacemark(coordinate: coordinate))
        item.name = name
        return item
    }
}

@MainActor
final class NavigationEngine: NSObject, ObservableObject {
    @Published var userLocation: CLLocation?
    @Published var speedKmh: Int = 0
    @Published var headingDegrees: CLLocationDirection = 0
    @Published var searchResults: [MKMapItem] = []
    @Published var sharedMarker: SharedPlaceMarker?
    @Published var isSearching: Bool = false
    private var searchGeneration: Int = 0
    @Published var activeRoute: NavRoute?
    @Published var destinationName: String = ""
    @Published var currentStep: NavStepInfo?
    @Published var nextStep: NavStepInfo?
    @Published var remainingDistanceMeters: CLLocationDistance = 0
    @Published var etaSeconds: TimeInterval = 0
    @Published var turnProgress: Int = -1
    @Published var isOffRoute: Bool = false
    @Published var offRouteMeters: Int = 0
    @Published private(set) var isRecordingTrip: Bool = false
    @Published var ttsMuted: Bool = UserDefaults.standard.bool(forKey: "tts_muted") {
        didSet { UserDefaults.standard.set(ttsMuted, forKey: "tts_muted") }
    }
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
    @Published private(set) var viaPoints: [SavedPlaceEntry] = []
    @Published private(set) var activeDestinationPlace: SavedPlaceEntry?

    let savedPlaces: SavedPlacesStore
    let tripHistory: TripHistoryStore

    var gpsOk: Bool {
        guard let loc = userLocation else { return false }
        guard loc.horizontalAccuracy >= 0 && loc.horizontalAccuracy <= 35 else { return false }
        return abs(loc.timestamp.timeIntervalSinceNow) <= 15
    }

    /// Forward-projected location for turn countdowns and map centering; raw `userLocation` stays untouched for recording and rerouting.
    var predictedLocation: CLLocation? {
        guard let loc = userLocation else { return nil }
        guard !isSimulating,
              hasCourse,
              let course = lastGpsCourse,
              currentSpeedMs >= NavilConstants.lookaheadMinSpeedMs,
              loc.horizontalAccuracy >= 0,
              loc.horizontalAccuracy <= NavilConstants.lookaheadMaxAccuracyMeters else {
            return loc
        }
        let leadMeters = min(currentSpeedMs * NavilConstants.lookaheadSeconds, NavilConstants.lookaheadMaxMeters)
        let projected = GeoMath.projectForward(
            from: loc.coordinate,
            headingDegrees: course,
            distanceMeters: leadMeters
        )
        return CLLocation(
            coordinate: projected,
            altitude: loc.altitude,
            horizontalAccuracy: loc.horizontalAccuracy,
            verticalAccuracy: loc.verticalAccuracy,
            course: course,
            speed: currentSpeedMs,
            timestamp: loc.timestamp.addingTimeInterval(NavilConstants.lookaheadSeconds)
        )
    }

    var onStateChange: (() -> Void)?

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

    init(savedPlaces: SavedPlacesStore? = nil, tripHistory: TripHistoryStore? = nil) {
        self.savedPlaces = savedPlaces ?? SavedPlacesStore()
        self.tripHistory = tripHistory ?? TripHistoryStore()
        super.init()
        locationManager.delegate = self
        locationManager.desiredAccuracy = kCLLocationAccuracyBestForNavigation
        locationManager.distanceFilter = 1
        locationManager.headingFilter = 4
        locationManager.pausesLocationUpdatesAutomatically = false
        updateActivityType()
    }

    private func updateActivityType() {
        switch travelMode {
        case .car, .motor:
            locationManager.activityType = .automotiveNavigation
        case .bike:
            locationManager.activityType = .otherNavigation
        case .hike, .walk:
            locationManager.activityType = .fitness
        }
    }

    nonisolated private static func runOnMain(_ work: @escaping @MainActor @Sendable () -> Void) {
        if Thread.isMainThread {
            MainActor.assumeIsolated(work)
        } else {
            Task { @MainActor in work() }
        }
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
            searchGeneration += 1
            isSearching = false
            searchResults = []
            errorMessage = nil
            return
        }

        if SharedPlaceParser.findLink(trimmed) != nil || SharedPlaceParser.coordinate(trimmed) != nil {
            await searchSharedPlace(trimmed)
        } else {
            searchGeneration += 1
            let generation = searchGeneration
            isSearching = true
            errorMessage = nil
            await searchByName(trimmed, generation: generation)
        }
    }

    /// Extracts only coordinates from a shared Maps link and places a temporary marker.
    func searchSharedPlace(_ sharedText: String) async {
        searchGeneration += 1
        let generation = searchGeneration
        isSearching = true
        searchResults = []
        errorMessage = nil
        let place = await SharedPlaceResolver().resolve(sharedText)
        guard generation == searchGeneration else { return }
        if let coordinate = place.coordinate {
            let trimmedName = place.name?.trimmingCharacters(in: .whitespacesAndNewlines)
            let name = (trimmedName?.isEmpty == false) ? trimmedName! : "Shared location"
            sharedMarker = SharedPlaceMarker(name: name, coordinate: coordinate)
            searchResults = []
            errorMessage = nil
            isSearching = false
        } else {
            searchResults = []
            errorMessage = "Could not read shared coordinates: no coordinates found in the shared link"
            isSearching = false
        }
    }

    func clearSharedMarker() {
        sharedMarker = nil
    }

    private func searchByName(_ trimmed: String, generation: Int) async {
        guard let found = await PhotonSearch.search(trimmed, near: userLocation?.coordinate) else {
            guard generation == searchGeneration else { return }
            isSearching = false
            errorMessage = "Search failed: place services unreachable"
            return
        }
        guard generation == searchGeneration else { return }
        isSearching = false
        searchResults = found
        errorMessage = found.isEmpty ? "No place found for \"\(trimmed)\"" : nil
    }

    func setTravelMode(_ mode: TravelMode) async {
        guard mode != travelMode else { return }
        travelMode = mode
        UserDefaults.standard.set(mode.rawValue, forKey: "travel_mode")
        updateActivityType()
        refreshEffectiveHeading()
        if isNavigating, let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    func startSimulation() {
        endSimulation()
        if let pendingMarker = sharedMarker {
            isSimulating = true
            errorMessage = nil
            simulationTask = Task { [weak self] in
                guard let self else { return }
                await self.calculateRoute(
                    to: pendingMarker.mapItem,
                    stopActiveSimulation: false,
                    clearSharedMarker: false
                )
                guard !Task.isCancelled else { return }
                guard let routed = self.activeRoute,
                      routed.polyline.pointCount >= 2,
                      self.activeDestination === pendingMarker.mapItem else {
                    self.isSimulating = false
                    self.simulationTask = nil
                    return
                }
                await self.runSimulationLoop(route: routed, isDemo: false)
            }
            return
        }

        let existingRoute = activeRoute.flatMap { $0.polyline.pointCount >= 2 ? $0 : nil }
        let isDemo = existingRoute == nil
        let route = existingRoute ?? Self.demoRoute(from: userLocation?.coordinate
            ?? CLLocationCoordinate2D(latitude: -6.9175, longitude: 107.6191))

        activeRoute = route
        if isDemo { destinationName = "Demo Route" }
        turnProgressPolicy.reset()
        isOffRoute = false
        offRouteMeters = 0
        isSimulating = true
        isNavigating = true
        errorMessage = nil

        simulationTask = Task { [weak self] in
            guard let self else { return }
            await self.runSimulationLoop(route: route, isDemo: isDemo)
        }
    }

    private func runSimulationLoop(route: NavRoute, isDemo: Bool) async {
        let points = (0..<route.polyline.pointCount).map { route.polyline.points()[$0].coordinate }
        let speedKmh = 20
        let tickSeconds = 1.2
        let stride = Double(speedKmh) / 3.6 * tickSeconds
        repeat {
            stepIndex = 0
            trackedTurn = nil
            turnProgressPolicy.reset()
            var offset = 0.0
            for (from, to) in zip(points, points.dropFirst()) {
                let length = CLLocation(latitude: from.latitude, longitude: from.longitude)
                    .distance(from: CLLocation(latitude: to.latitude, longitude: to.longitude))
                while offset < length {
                    guard !Task.isCancelled else { return }
                    let fraction = offset / length
                    publishSimulated(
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
        guard !Task.isCancelled, let last = points.last else { return }
        publishSimulated(last, heading: lastGpsCourse ?? headingDegrees, speedKmh: 0)
        isSimulating = false
        simulationTask = nil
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

    func stopSimulation() {
        endSimulation()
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
        GeoMath.bearingDegrees(from: from, to: to)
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

    func calculateRoute(
        to destination: MKMapItem,
        stopActiveSimulation: Bool = true,
        clearSharedMarker: Bool = true
    ) async {
        if stopActiveSimulation {
            endSimulation()
        }
        guard let origin = (userLocation ?? locationManager.location)?.coordinate else {
            errorMessage = "GPS location unavailable. Enable location permission."
            return
        }

        routeRequestId += 1
        let requestId = routeRequestId
        do {
            let route = try await fetchRoute(from: origin, to: destination)
            guard requestId == routeRequestId else { return }
            let place = SavedPlaceEntry.fromMapItem(destination)
            if clearSharedMarker {
                sharedMarker = nil
            }
            activeDestination = destination
            activeDestinationPlace = place
            savedPlaces.recordRecent(place)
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
        endSimulation()
        activeRoute = next
        stepIndex = Self.firstStepIndex(of: next)
        offRouteStreak = 0
        lastRerouteDate = .distantPast
        isOffRoute = false
        offRouteMeters = 0
        turnProgressPolicy.reset()
        updateCurrentStep()
    }

    func addViaStop(_ place: SavedPlaceEntry) async {
        guard !viaPoints.contains(where: { $0.matches(place) }) else { return }
        viaPoints.append(place)
        if let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    func removeViaStop(at index: Int) async {
        guard viaPoints.indices.contains(index) else { return }
        viaPoints.remove(at: index)
        if let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    func clearViaStops() async {
        guard !viaPoints.isEmpty else { return }
        viaPoints.removeAll()
        if let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    func skipNextWaypoint() async {
        guard !viaPoints.isEmpty else { return }
        viaPoints.removeFirst()
        if let destination = activeDestination {
            await calculateRoute(to: destination)
        }
    }

    func startTripRecording() {
        guard !isRecordingTrip else { return }
        TripRecorder.shared.start()
        isRecordingTrip = true
        if let loc = userLocation {
            TripRecorder.shared.onLocation(loc)
        }
    }

    @discardableResult
    func stopTripRecording() -> TripRecord? {
        guard isRecordingTrip else { return nil }
        _ = TripRecorder.shared.stop()
        isRecordingTrip = false
        let title = destinationName.isEmpty ? "Navil Trip" : destinationName
        guard let record = TripRecorder.shared.buildTripRecord(title: title, modeLabel: travelMode.label) else {
            return nil
        }
        tripHistory.saveTrip(record)
        return record
    }

    private func fetchRoute(from origin: CLLocationCoordinate2D, to destination: MKMapItem) async throws -> NavRoute {
        let target = destination.placemark.coordinate
        let name = destination.name ?? "Destination"
        return try await NavRouter.route(
            from: origin,
            to: target,
            destinationName: name,
            mode: travelMode,
            avoidTolls: avoidTolls,
            viaPoints: viaPoints.map(\.coordinate)
        )
    }

    /// Uses raw GPS, not the lookahead point, so navigation does not end early.
    private func hasArrived(at fix: CLLocation) -> Bool {
        guard let steps = activeRoute?.steps, let last = steps.last,
              last.maneuver == .arrive, stepIndex == steps.count - 1 else { return false }
        return fix.distance(from: location(of: last)) <= NavilConstants.arrivalRadiusMeters
    }

    func stopNavigation() {
        endSimulation()
        routeRequestId += 1
        isNavigating = false
        isRerouting = false
        activeDestination = nil
        activeDestinationPlace = nil
        viaPoints.removeAll()
        activeRoute = nil
        currentStep = nil
        nextStep = nil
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
            nextStep = nil
            remainingDistanceMeters = 0
            etaSeconds = 0
            turnProgress = -1
            return
        }

        let navLocation = predictedLocation
        if let here = navLocation, stepIndex < route.steps.count - 1 {
            let turn = location(of: route.steps[stepIndex])
            if isTurnPassed(turn, distance: here.distance(from: turn)) {
                stepIndex += 1
            }
        }

        let clampedIndex = min(stepIndex, route.steps.count - 1)
        let step = route.steps[clampedIndex]
        let stepDistance = navLocation?.distance(from: location(of: step)) ?? step.distance
        currentStep = NavStepInfo(
            maneuver: step.maneuver,
            distanceMeters: stepDistance,
            streetName: step.streetName,
            roundaboutExit: step.roundaboutExit
        )
        if clampedIndex + 1 < route.steps.count {
            let next = route.steps[clampedIndex + 1]
            nextStep = NavStepInfo(
                maneuver: next.maneuver,
                distanceMeters: next.distance,
                streetName: next.streetName,
                roundaboutExit: next.roundaboutExit
            )
        } else {
            nextStep = nil
        }

        let stepKey = "\(clampedIndex)_\(step.maneuver.velaKey)_\(step.streetName)"
        turnProgress = turnProgressPolicy.progress(stepKey: stepKey, remainingMeters: stepDistance)

        if let here = navLocation?.coordinate {
            let remaining = route.remainingDistance(from: here)
            remainingDistanceMeters = remaining
            etaSeconds = route.estimatedRemainingSeconds(remainingMeters: remaining, mode: travelMode)
        } else {
            let total = route.effectiveTotalDistance
            remainingDistanceMeters = total
            etaSeconds = route.estimatedRemainingSeconds(remainingMeters: total, mode: travelMode)
        }
        onStateChange?()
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
              location.horizontalAccuracy >= 0 else {
            return
        }
        guard location.horizontalAccuracy <= 40 else {
            isOffRoute = false
            offRouteMeters = 0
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
        onStateChange?()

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
        let earthRadius = GeoMath.earthRadiusMeters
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
        Self.runOnMain { [weak self] in
            guard let self, !self.isSimulating else { return }
            self.userLocation = latest
            if self.errorMessage?.hasPrefix("GPS error") == true
                || self.errorMessage?.hasPrefix("Location permission") == true
                || self.errorMessage?.hasPrefix("GPS location") == true {
                self.errorMessage = nil
            }
            let rawSpeed = max(0, latest.speed)
            self.currentSpeedMs = rawSpeed
            self.speedKmh = Int((rawSpeed * 3.6).rounded())

            if latest.course >= 0 && rawSpeed >= NavilConstants.compassMaxSpeedMs && !self.travelMode.isOnFoot {
                self.lastGpsCourse = latest.course
                self.hasCourse = true
                self.headingDegrees = self.northUpLocked ? 0 : latest.course
            } else {
                self.refreshEffectiveHeading()
            }

            if self.isNavigating {
                self.updateCurrentStep()
                if self.hasArrived(at: latest) {
                    self.stopNavigation()
                } else {
                    self.maybeReroute(from: latest)
                }
            }
            self.onStateChange?()
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let raw = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        guard raw >= 0 else { return }
        Self.runOnMain { [weak self] in
            guard let self, !self.isSimulating else { return }
            if let current = self.smoothedCompassHeading {
                self.smoothedCompassHeading = CompassMath.smoothAzimuthDegrees(current: current, target: raw)
            } else {
                self.smoothedCompassHeading = raw
            }

            let prevHeading = self.headingDegrees
            if self.northUpLocked {
                self.headingDegrees = 0
            } else if self.currentSpeedMs < NavilConstants.compassMaxSpeedMs || self.travelMode.isOnFoot || !self.hasCourse {
                self.headingDegrees = self.smoothedCompassHeading ?? raw
            }
            if self.headingDegrees != prevHeading {
                self.onStateChange?()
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
