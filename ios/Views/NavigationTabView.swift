import SwiftUI
import MapKit

struct NavigationTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @AppStorage("band_orientation") private var bandOrientation: String = "portrait"
    @State private var query: String = ""
    @State private var cameraPosition: MapCameraPosition = .userLocation(followsHeading: true, fallback: .automatic)
    @State private var bandFrameImage: UIImage?
    @State private var bandFrameBytes: Int = 0
    @State private var showBandPreview: Bool = false
    @State private var isRenderingFrame: Bool = false
    @State private var streamTask: Task<Void, Never>?
    @State private var lastShortVibrateKey: String?
    @State private var lastLongVibrateKey: String?
    @State private var lastMapLocation: CLLocation?
    @State private var lastMapDate: Date = .distantPast
    @State private var lastMapOrientation: String = ""
    @State private var lastMapHeading: CLLocationDirection = 0
    @State private var lastMapManeuver: String = ""

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                // 1-line Band connection status pill (zero manual MAC/token input!)
                Button {
                    bleManager.connectDirectly()
                } label: {
                    HStack(spacing: 6) {
                        Circle()
                            .fill(bleManager.isAuthenticated ? Color.green : Color.gray)
                            .frame(width: 8, height: 8)
                        Text(bleManager.isAuthenticated
                             ? bleManager.connectionStatus
                             : "\(bleManager.connectionStatus) (tap to connect)")
                            .font(.caption.bold())
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 6)
                    .background(bleManager.isAuthenticated ? Color.green.opacity(0.16) : Color.secondary.opacity(0.14))
                    .foregroundStyle(bleManager.isAuthenticated ? Color.green : Color.primary)
                }

                // Search bar
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundStyle(.secondary)
                    TextField("Search or paste Google Maps link...", text: $query)
                        .textInputAutocapitalization(.words)
                        .submitLabel(.search)
                        .onSubmit {
                            Task { await navEngine.searchPlaces(query: query) }
                        }
                    if !query.isEmpty {
                        Button {
                            query = ""
                            navEngine.searchResults = []
                        } label: {
                            Image(systemName: "xmark.circle.fill")
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                .padding(10)
                .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 12))
                .padding(.horizontal)
                .padding(.top, 8)

                // Search results list
                if !navEngine.searchResults.isEmpty {
                    List(navEngine.searchResults, id: \.self) { item in
                        Button {
                            Task {
                                navEngine.searchResults = []
                                query = item.name ?? ""
                                await navEngine.calculateRoute(to: item)
                                await refreshBandFrame()
                            }
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.name ?? "Unnamed")
                                    .font(.headline)
                                if let addr = item.placemark.title {
                                    Text(addr)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                            }
                        }
                    }
                    .listStyle(.plain)
                    .frame(maxHeight: 220)
                }

                // Error banner
                if let err = navEngine.errorMessage {
                    Text(err)
                        .font(.caption)
                        .foregroundStyle(.white)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(8)
                        .background(Color.red.opacity(0.85))
                }

                // Map area
                ZStack(alignment: .bottom) {
                    Map(position: $cameraPosition) {
                        UserAnnotation()
                        if let route = navEngine.activeRoute {
                            MapPolyline(route.polyline)
                                .stroke(.blue, lineWidth: 6)
                        }
                    }
                    .mapControls {
                        MapUserLocationButton()
                        MapCompass()
                    }

                    // Active navigation summary overlay
                    VStack(spacing: 8) {
                        if let step = navEngine.currentStep {
                            HStack(spacing: 12) {
                                Image(systemName: step.maneuver.systemImageName)
                                    .font(.title2.bold())
                                    .foregroundStyle(.white)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(step.formattedDistance)
                                        .font(.title3.bold())
                                        .foregroundStyle(.white)
                                    Text(step.streetName)
                                        .font(.caption)
                                        .foregroundStyle(.white.opacity(0.9))
                                        .lineLimit(1)
                                }
                                Spacer()
                                Text("\(navEngine.speedKmh) km/h")
                                    .font(.caption.bold())
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 6)
                                    .background(Color.blue, in: Capsule())
                                    .foregroundStyle(.white)
                            }
                            .padding(12)
                            .background(Color.black.opacity(0.82), in: RoundedRectangle(cornerRadius: 16))
                        }

                        HStack(spacing: 10) {
                            Button {
                                showBandPreview = true
                                Task { await refreshBandFrame() }
                            } label: {
                                Label("Preview Mi Band 9", systemImage: "rectangle.portrait.fill")
                                    .frame(maxWidth: .infinity)
                            }
                            .buttonStyle(.borderedProminent)

                            if navEngine.isNavigating {
                                Button(role: .destructive) {
                                    stopAutoStream()
                                    navEngine.stopNavigation()
                                } label: {
                                    Text("Stop")
                                }
                                .buttonStyle(.borderedProminent)
                            }
                        }
                    }
                    .padding()
                }
            }
            .navigationTitle("Navil")
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $showBandPreview) {
                BandPreviewSheet(
                    image: bandFrameImage,
                    byteCount: bandFrameBytes,
                    isRendering: isRenderingFrame,
                    onRefresh: { Task { await refreshBandFrame() } },
                    onSend: {
                        sendCurrentVector(vibrate: true)
                    }
                )
            }
            .onChange(of: navEngine.isNavigating) { _, active in
                if active {
                    startAutoStream()
                } else {
                    stopAutoStream()
                }
            }
        }
    }

    private func sendCurrentVector(vibrate: Bool, vibrateMode: String? = nil) {
        let center = navEngine.userLocation?.coordinate ?? CLLocationCoordinate2D(latitude: -6.2088, longitude: 106.8456)
        let speed = navEngine.speedKmh > 0 ? navEngine.speedKmh : 42
        let dist = navEngine.currentStep?.formattedDistance ?? "50 m"
        let street = navEngine.currentStep?.streetName ?? "Jl. Simpang Pahlawan 2"
        let maneuver = navEngine.currentStep?.maneuver.velaKey ?? "TURN_RIGHT"
        let pts = MapFrameRenderer.projectRoutePoints(
            center: center,
            headingDegrees: navEngine.headingDegrees,
            route: navEngine.activeRoute
        )
        bleManager.sendNavVector(
            speedKmh: speed,
            distance: dist,
            street: street,
            maneuver: maneuver,
            points: pts,
            vibrate: vibrate,
            vibrateMode: vibrateMode,
            orientation: bandOrientation
        )
    }

    private func startAutoStream() {
        stopAutoStream(sendIdle: false)
        streamTask = Task {
            while !Task.isCancelled && navEngine.isNavigating {
                if let step = navEngine.currentStep {
                    // Upload updated dark map FIRST in lockstep so arrow never jumps ahead of old map.
                    await sendDarkMapIfNeeded()
                    let key = "\(step.maneuver.velaKey)_\(step.streetName)"
                    if step.distanceMeters <= 25 && lastLongVibrateKey != key {
                        lastLongVibrateKey = key
                        lastShortVibrateKey = key
                        sendCurrentVector(vibrate: true, vibrateMode: "long")
                    } else if step.distanceMeters <= 50 && lastShortVibrateKey != key {
                        lastShortVibrateKey = key
                        sendCurrentVector(vibrate: true, vibrateMode: "short")
                    } else {
                        sendCurrentVector(vibrate: false)
                    }
                }
                try? await Task.sleep(nanoseconds: 1_500_000_000)
            }
        }
    }

    private func sendDarkMapIfNeeded() async {
        guard let loc = navEngine.userLocation, bleManager.isAuthenticated, !bleManager.isInstallingRpk else { return }
        let moved = lastMapLocation.map { loc.distance(from: $0) } ?? 999
        let elapsed = Date().timeIntervalSince(lastMapDate)
        let heading = navEngine.headingDegrees
        let maneuver = navEngine.currentStep?.maneuver.velaKey ?? ""
        let headingDelta = abs(((heading - lastMapHeading + 540).truncatingRemainder(dividingBy: 360)) - 180)
        guard lastMapLocation == nil
            || lastMapManeuver != maneuver
            || headingDelta >= 15
            || moved >= 25
            || elapsed >= 12
            || lastMapOrientation != bandOrientation else { return }

        lastMapLocation = loc
        lastMapDate = Date()
        lastMapOrientation = bandOrientation
        lastMapHeading = heading
        lastMapManeuver = maneuver
        let isLandscape = bandOrientation == "landscape"
        let route = navEngine.activeRoute

        if let jpeg = await MapFrameRenderer.renderDarkSegmentMap(
            center: loc.coordinate,
            headingDegrees: heading,
            route: route,
            landscape: isLandscape
        ) {
            bleManager.latestDarkMapImage = UIImage(data: jpeg)
            await bleManager.sendNavFrame(jpegData: jpeg)
        }
    }

    private func stopAutoStream(sendIdle: Bool = true) {
        streamTask?.cancel()
        streamTask = nil
        lastShortVibrateKey = nil
        lastLongVibrateKey = nil
        lastMapLocation = nil
        lastMapDate = .distantPast
        lastMapOrientation = ""
        lastMapHeading = 0
        lastMapManeuver = ""
        if sendIdle {
            bleManager.sendNavIdle()
        }
    }

    private func refreshBandFrame() async {
        guard let loc = navEngine.userLocation?.coordinate else { return }
        isRenderingFrame = true
        defer { isRenderingFrame = false }

        let img = await MapFrameRenderer.renderFrame(
            center: loc,
            headingDegrees: navEngine.headingDegrees,
            speedKmh: navEngine.speedKmh,
            route: navEngine.activeRoute,
            step: navEngine.currentStep
        )
        bandFrameImage = img
        bandFrameBytes = img.jpegData(compressionQuality: 0.72)?.count ?? 0
    }
}

private struct BandPreviewSheet: View {
    let image: UIImage?
    let byteCount: Int
    let isRendering: Bool
    let onRefresh: () -> Void
    let onSend: () -> Void

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                Text("Preview Frame Mi Band 9 (192×490)")
                    .font(.headline)

                ZStack {
                    RoundedRectangle(cornerRadius: 96, style: .continuous)
                        .fill(Color.black)
                        .frame(width: 204, height: 502)
                        .shadow(radius: 12)

                    if let image {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFill()
                            .frame(width: 192, height: 490)
                            .clipShape(RoundedRectangle(cornerRadius: 92, style: .continuous))
                    } else if isRendering {
                        ProgressView("Rendering map...")
                            .tint(.white)
                            .foregroundStyle(.white)
                    } else {
                        Text("GPS unavailable")
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.7))
                    }
                }

                Text(byteCount > 0 ? String(format: "JPEG size: %.1f KB", Double(byteCount) / 1024.0) : "JPEG size: -")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)

                HStack(spacing: 12) {
                    Button("Refresh Frame", action: onRefresh)
                        .buttonStyle(.bordered)
                    Button("Send (Test)", action: onSend)
                        .buttonStyle(.borderedProminent)
                }
            }
            .padding()
        }
    }
}
