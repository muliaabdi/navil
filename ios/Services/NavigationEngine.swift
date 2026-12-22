import Foundation
import CoreLocation
import MapKit
import Combine

@MainActor
final class NavigationEngine: NSObject, ObservableObject {
    @Published var userLocation: CLLocation?
    @Published var speedKmh: Int = 0
    @Published var headingDegrees: CLLocationDirection = 0
    @Published var searchResults: [MKMapItem] = []
    @Published var activeRoute: MKRoute?
    @Published var destinationName: String = ""
    @Published var currentStep: NavStepInfo?
    @Published var isNavigating: Bool = false
    @Published var errorMessage: String?

    private let locationManager = CLLocationManager()
    private var stepIndex: Int = 0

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

    private func startUpdatesIfAuthorized() {
        switch locationManager.authorizationStatus {
        case .authorizedWhenInUse, .authorizedAlways:
            locationManager.allowsBackgroundLocationUpdates = true
            locationManager.showsBackgroundLocationIndicator = true
            locationManager.startUpdatingLocation()
            if CLLocationManager.headingAvailable() {
                locationManager.startUpdatingHeading()
            }
            if errorMessage?.hasPrefix("GPS error") == true || errorMessage?.hasPrefix("Izin lokasi") == true {
                errorMessage = nil
            }
        case .notDetermined:
            locationManager.requestWhenInUseAuthorization()
        case .denied, .restricted:
            errorMessage = "Izin lokasi ditolak. Aktifkan di Pengaturan -> Navil -> Lokasi."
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
            errorMessage = "Pencarian gagal: \(error.localizedDescription)"
        }
    }

    func calculateRoute(to destination: MKMapItem) async {
        guard let origin = (userLocation ?? locationManager.location)?.coordinate else {
            errorMessage = "Lokasi GPS belum tersedia. Pastikan izin lokasi aktif."
            return
        }

        let request = MKDirections.Request()
        request.source = MKMapItem(placemark: MKPlacemark(coordinate: origin))
        request.destination = destination
        request.transportType = .automobile

        do {
            let response = try await MKDirections(request: request).calculate()
            guard let route = response.routes.first else {
                errorMessage = "Rute tidak ditemukan."
                return
            }
            activeRoute = route
            destinationName = destination.name ?? "Tujuan"
            stepIndex = 0
            isNavigating = true
            errorMessage = nil
            updateCurrentStep()
        } catch {
            errorMessage = "Gagal hitung rute: \(error.localizedDescription)"
        }
    }

    func stopNavigation() {
        isNavigating = false
        activeRoute = nil
        currentStep = nil
        destinationName = ""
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
                if userLoc.distance(from: endLoc) < 20 {
                    stepIndex += 1
                }
            }
        }

        let step = route.steps[min(stepIndex, route.steps.count - 1)]
        let distance = remainingDistance(to: step)
        let street = extractStreetName(from: step.instructions)
        currentStep = NavStepInfo(
            maneuver: TurnManeuver.infer(from: step.instructions),
            distanceMeters: distance,
            streetName: street,
            instruction: step.instructions
        )
    }

    private func remainingDistance(to step: MKRoute.Step) -> CLLocationDistance {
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
            userLocation = latest
            if errorMessage?.hasPrefix("GPS error") == true
                || errorMessage?.hasPrefix("Izin lokasi") == true
                || errorMessage?.hasPrefix("Lokasi GPS") == true {
                errorMessage = nil
            }
            let rawSpeed = max(0, latest.speed)
            speedKmh = Int((rawSpeed * 3.6).rounded())
            if latest.course >= 0 {
                headingDegrees = latest.course
            }
            if isNavigating {
                updateCurrentStep()
            }
        }
    }

    nonisolated func locationManager(_ manager: CLLocationManager, didUpdateHeading newHeading: CLHeading) {
        let heading = newHeading.trueHeading >= 0 ? newHeading.trueHeading : newHeading.magneticHeading
        Task { @MainActor in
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
                    errorMessage = "Izin lokasi ditolak. Aktifkan di Pengaturan -> Navil -> Lokasi."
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
