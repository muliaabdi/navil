import AVFoundation
import AVKit
import SwiftUI
import MapKit

struct NavigationTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @AppStorage("band_orientation") private var bandOrientation: String = "portrait"
    @AppStorage(NavilPalette.darkModeKey) private var darkMode: Bool = false
    @AppStorage(MyRoutesConfig.enabledKey) private var myRoutesEnabled: Bool = true
    @AppStorage(MyRoutesConfig.showTrafficKey) private var showTrafficLayer: Bool = true
    @AppStorage(MyRoutesConfig.showWeatherKey) private var showWeatherLayer: Bool = true
    @AppStorage(MyRoutesConfig.showFloodKey) private var showFloodLayer: Bool = true
    @AppStorage(MyRoutesConfig.showCctvKey) private var showCctvLayer: Bool = false
    @State private var query: String = ""
    @State private var lastAutoSearchQuery: String = ""
    @State private var mapHeading: CLLocationDirection = 0
    @State private var cameraPosition: MapCameraPosition = .userLocation(
        followsHeading: !UserDefaults.standard.bool(forKey: "north_up_locked"),
        fallback: .automatic
    )
    @State private var bandFrameImage: UIImage?
    @State private var bandFrameData: Data?
    @State private var bandFrameBytes: Int = 0
    @State private var showBandPreview: Bool = false
    @State private var isRenderingFrame: Bool = false
    @State private var showFavoritesSheet: Bool = false
    @State private var showRecentsSheet: Bool = false
    @State private var showTripHistorySheet: Bool = false
    @State private var lastSavedTripMessage: String?
    @State private var placeHintMessage: String?
    @State private var routeWeather: MyRoutesWeatherResponse?
    @State private var floodStations: [MyRoutesFloodStation] = []
    @State private var cctvCameras: [MyRoutesCctvRecord] = []
    @State private var showFloodSheet: Bool = false
    @State private var selectedFloodStation: MyRoutesFloodStation?
    @State private var selectedCctv: MyRoutesCctvRecord?

    private var palette: NavilPalette { NavilPalette(isDark: darkMode) }

    private var activeRouteIdentity: ObjectIdentifier? {
        navEngine.activeRoute.map(ObjectIdentifier.init)
    }

    private var nearbyFloodStations: [NearbyFloodStation] {
        guard let route = navEngine.activeRoute else { return [] }
        let coords = MyRoutesClient.coordinates(from: route.polyline)
        return MyRoutesClient.filterNearbyFloodStations(floodStations, along: coords)
    }

    private var nearbyAlertFloodCount: Int {
        nearbyFloodStations.filter { $0.station.isAlertStatus }.count
    }

    var body: some View {
        NavigationStack {
            ZStack {
                mapCanvas
                    .ignoresSafeArea(edges: .top)

                VStack(spacing: 0) {
                    floatingTopOverlay
                    Spacer(minLength: 16)
                    floatingBottomOverlay
                }
            }
            .toolbar(.hidden, for: .navigationBar)
            .sheet(isPresented: $showBandPreview) {
                BandPreviewSheet(
                    palette: palette,
                    image: bandFrameImage,
                    byteCount: bandFrameBytes,
                    isRendering: isRenderingFrame,
                    onRefresh: { Task { await refreshBandFrame() } },
                    onSend: { sendTestVector() },
                    onSendMap: { Task { await sendMapToBand() } }
                )
            }
            .sheet(isPresented: $showFavoritesSheet) {
                SavedPlacesSheet(
                    title: "Favorites",
                    palette: palette,
                    store: navEngine.savedPlaces,
                    mode: .favorites,
                    onSelect: { place in
                        showFavoritesSheet = false
                        Task {
                            query = place.name
                            await navEngine.calculateRoute(to: place.toMapItem())
                            await refreshBandFrame()
                        }
                    }
                )
            }
            .sheet(isPresented: $showRecentsSheet) {
                SavedPlacesSheet(
                    title: "Recents",
                    palette: palette,
                    store: navEngine.savedPlaces,
                    mode: .recents,
                    onSelect: { place in
                        showRecentsSheet = false
                        Task {
                            query = place.name
                            await navEngine.calculateRoute(to: place.toMapItem())
                            await refreshBandFrame()
                        }
                    }
                )
            }
            .sheet(isPresented: $showTripHistorySheet) {
                TripHistoryView(store: navEngine.tripHistory)
            }
            .sheet(isPresented: $showFloodSheet) {
                FloodDetailSheet(
                    palette: palette,
                    nearbyStations: nearbyFloodStations,
                    allStations: floodStations,
                    highlightedStationId: selectedFloodStation?.id,
                    onRefresh: { Task { await refreshFloodData() } }
                )
            }
            .sheet(item: $selectedCctv) { camera in
                CctvPreviewSheet(palette: palette, cameras: cctvRecords.isEmpty ? [camera] : cctvRecords, initialCamera: camera)
            }
            .task {
                await refreshMyRoutesLayers()
            }
            .onChange(of: activeRouteIdentity) { _, _ in
                Task { await refreshMyRoutesLayers() }
            }
            .onChange(of: myRoutesEnabled) { _, _ in
                Task { await refreshMyRoutesLayers() }
            }
            .onChange(of: showWeatherLayer) { _, enabled in
                if enabled { Task { await refreshRouteWeather() } }
            }
            .onChange(of: showFloodLayer) { _, enabled in
                if enabled { Task { await refreshFloodData() } }
            }
            .onChange(of: showCctvLayer) { _, enabled in
                if enabled { Task { await refreshCctvData() } }
            }
        }
    }

    private var mapCanvas: some View {
        Map(position: $cameraPosition) {
            // UserAnnotation follows phone GPS, so a simulated rider needs its own marker.
            if navEngine.isSimulating, let rider = navEngine.userLocation?.coordinate {
                Annotation("", coordinate: rider, anchor: .center) {
                    Image(systemName: "location.north.fill")
                        .foregroundStyle(.white)
                        .padding(8)
                        .background(palette.teal, in: Circle())
                        .rotationEffect(.degrees(navEngine.headingDegrees - mapHeading))
                        .accessibilityLabel("Simulated position")
                }
            } else {
                UserAnnotation()
            }
            if let route = navEngine.activeRoute {
                if myRoutesEnabled && showTrafficLayer && !route.trafficSegments.isEmpty {
                    ForEach(Array(route.trafficSegments.enumerated()), id: \.offset) { _, segment in
                        if segment.coordinates.count >= 2 {
                            MapPolyline(coordinates: segment.coordinates.map(\.coordinate))
                                .stroke(trafficColor(for: segment.color), lineWidth: 6)
                        }
                    }
                } else {
                    MapPolyline(route.polyline)
                        .stroke(palette.teal, lineWidth: 6)
                }
                if let here = navEngine.userLocation?.coordinate {
                    ForEach(route.turnArrows(from: here)) { arrow in
                        MapPolyline(coordinates: arrow.shaft)
                            .stroke(.white, lineWidth: 5)
                        Annotation("", coordinate: arrow.shaft[arrow.shaft.count - 1]) {
                            Image(systemName: "arrowtriangle.up.fill")
                                .foregroundStyle(.white)
                                .shadow(color: .black, radius: 1)
                                .rotationEffect(.degrees(arrow.bearing - mapHeading))
                                .accessibilityHidden(true)
                        }
                    }
                }
            }
            if myRoutesEnabled && showFloodLayer {
                ForEach(floodStations) { station in
                    Annotation(station.name, coordinate: station.coordinate, anchor: .center) {
                        Button {
                            selectedFloodStation = station
                            showFloodSheet = true
                        } label: {
                            Image(systemName: "drop.fill")
                                .font(.caption2.bold())
                                .foregroundStyle(.white)
                                .frame(width: 26, height: 26)
                                .background(floodColor(for: station.normalizedStatus), in: Circle())
                                .overlay(Circle().stroke(.white, lineWidth: 1.5))
                                .shadow(color: .black.opacity(0.25), radius: 2, y: 1)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("\(station.name), \(station.status)")
                    }
                }
            }
            if myRoutesEnabled && showCctvLayer {
                ForEach(cctvCameras) { camera in
                    Annotation(camera.name, coordinate: camera.coordinate, anchor: .center) {
                        Button {
                            selectedCctv = camera
                        } label: {
                            Image(systemName: "video.fill")
                                .font(.caption2.bold())
                                .foregroundStyle(.white)
                                .frame(width: 26, height: 26)
                                .background(camera.online == false ? palette.muted : palette.teal, in: Circle())
                                .overlay(Circle().stroke(.white, lineWidth: 1.5))
                                .shadow(color: .black.opacity(0.25), radius: 2, y: 1)
                        }
                        .buttonStyle(.plain)
                        .accessibilityLabel("CCTV \(camera.name)")
                    }
                }
            }
        }
        .mapControls {
            MapUserLocationButton()
            MapCompass()
        }
        // Arrowheads are screen views, so they counter the map's rotation.
        .onMapCameraChange(frequency: .continuous) { context in
            mapHeading = context.camera.heading
        }
        .onChange(of: navEngine.userLocation) { _, location in
            guard navEngine.isSimulating, let location else { return }
            cameraPosition = .camera(MapCamera(
                centerCoordinate: location.coordinate,
                distance: 900,
                heading: navEngine.northUpLocked ? 0 : navEngine.headingDegrees
            ))
        }
        .onChange(of: navEngine.isSimulating) { _, simulating in
            if !simulating {
                cameraPosition = .userLocation(followsHeading: !navEngine.northUpLocked, fallback: .automatic)
            }
        }
        .onChange(of: navEngine.northUpLocked) { _, locked in
            if navEngine.isSimulating, let location = navEngine.userLocation {
                cameraPosition = .camera(MapCamera(
                    centerCoordinate: location.coordinate,
                    distance: 900,
                    heading: locked ? 0 : navEngine.headingDegrees
                ))
            } else {
                cameraPosition = .userLocation(followsHeading: !locked, fallback: .automatic)
            }
        }
    }

    private var floatingTopOverlay: some View {
        VStack(spacing: 8) {
            floatingSearchCard

            travelModeSelector

            SavedPlacesBar(
                store: navEngine.savedPlaces,
                palette: palette,
                activeDestination: navEngine.activeDestinationPlace,
                onSelectPlace: { place in
                    Task {
                        query = place.name
                        await navEngine.calculateRoute(to: place.toMapItem())
                        await refreshBandFrame()
                    }
                },
                onShowFavorites: { showFavoritesSheet = true },
                onShowRecents: { showRecentsSheet = true },
                onHint: { placeHintMessage = $0 }
            )

            routeOptionsBar

            if myRoutesEnabled {
                myRoutesLayerBar
            }

            if myRoutesEnabled, showWeatherLayer, navEngine.activeRoute != nil, let weather = routeWeather, !weather.checkpoints.isEmpty {
                routeWeatherStrip(weather: weather)
            }

            if !navEngine.viaPoints.isEmpty {
                viaPointsBar
            }

            if let hint = placeHintMessage {
                Text(hint)
                    .font(.caption)
                    .foregroundStyle(palette.ink)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .navilCard(palette: palette, elevated: true)
                    .padding(.horizontal, 12)
            }

            if navEngine.isRerouting {
                HStack(spacing: 8) {
                    ProgressView()
                        .controlSize(.small)
                        .tint(palette.teal)
                    Text("Recalculating route...")
                        .font(.caption.weight(.medium))
                        .foregroundStyle(palette.ink)
                    Spacer()
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
                .navilCard(palette: palette, elevated: true)
                .padding(.horizontal, 12)
            }

            if let err = navEngine.errorMessage {
                HStack(spacing: 8) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.caption)
                        .foregroundStyle(palette.danger)
                    Text(err)
                        .font(.caption)
                        .foregroundStyle(palette.danger)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(
                    palette.dangerSoft,
                    in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                        .stroke(palette.danger.opacity(0.35), lineWidth: 1)
                )
                .padding(.horizontal, 12)
            }
        }
        .padding(.top, 8)
    }

    private var floatingSearchCard: some View {
        VStack(spacing: 0) {
            HStack(spacing: 8) {
                Button {
                    Task { await navEngine.searchPlaces(query: query) }
                } label: {
                    Group {
                        if navEngine.isSearching {
                            ProgressView()
                                .controlSize(.small)
                                .tint(palette.teal)
                        } else {
                            Image(systemName: "magnifyingglass")
                                .font(.subheadline)
                                .foregroundStyle(palette.muted)
                        }
                    }
                    .frame(width: 24, height: 24)
                }
                .buttonStyle(.plain)
                .disabled(query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || navEngine.isSearching)
                .accessibilityLabel(navEngine.isSearching ? "Searching" : "Search")

                TextField("Search or paste Google Maps link", text: $query)
                    .font(.subheadline)
                    .foregroundStyle(palette.ink)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .submitLabel(.search)
                    .onSubmit {
                        Task { await navEngine.searchPlaces(query: query) }
                    }
                    .onChange(of: query) { _, newValue in
                        let trimmed = newValue.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !trimmed.isEmpty else {
                            lastAutoSearchQuery = ""
                            return
                        }
                        guard trimmed != lastAutoSearchQuery else { return }
                        let hasMapsLink = SharedPlaceParser.findLink(trimmed).map(SharedPlaceParser.isMapsLink) ?? false
                        let hasCoord = SharedPlaceParser.coordinate(trimmed) != nil
                        guard hasMapsLink || hasCoord else { return }
                        lastAutoSearchQuery = trimmed
                        Task { await navEngine.searchPlaces(query: trimmed) }
                    }

                if !query.isEmpty {
                    Button {
                        query = ""
                        lastAutoSearchQuery = ""
                        navEngine.searchResults = []
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .font(.subheadline)
                            .foregroundStyle(palette.muted)
                            .frame(width: 36, height: 36)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Clear search")
                }

                Button {
                    if !bleManager.isAuthenticated {
                        bleManager.connectDirectly()
                    }
                } label: {
                    HStack(spacing: 5) {
                        Circle()
                            .fill(bleManager.isAuthenticated ? palette.teal : palette.muted)
                            .frame(width: 7, height: 7)
                        Text(bleManager.isAuthenticated ? "Band" : "Connect")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(bleManager.isAuthenticated ? palette.teal : palette.muted)
                    }
                    .padding(.horizontal, 8)
                    .frame(minHeight: 30)
                    .background(
                        bleManager.isAuthenticated ? palette.tealSoft : palette.surfaceMuted,
                        in: Capsule()
                    )
                }
                .buttonStyle(.plain)
                .accessibilityLabel(bleManager.isAuthenticated ? "Band connected" : "Connect band")
            }
            .padding(.horizontal, 12)
            .frame(minHeight: 48)

            if !navEngine.searchResults.isEmpty {
                NavilHairline(palette: palette)

                ScrollView {
                    VStack(spacing: 0) {
                        ForEach(Array(navEngine.searchResults.enumerated()), id: \.offset) { index, item in
                            HStack(spacing: 8) {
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
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundStyle(palette.ink)
                                            .lineLimit(1)
                                        if let addr = item.placemark.title {
                                            Text(addr)
                                                .font(.caption)
                                                .foregroundStyle(palette.muted)
                                                .lineLimit(1)
                                        }
                                    }
                                    .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                                }
                                .buttonStyle(.plain)

                                if navEngine.isNavigating {
                                    Button {
                                        Task {
                                            let stop = SavedPlaceEntry.fromMapItem(item)
                                            navEngine.searchResults = []
                                            query = ""
                                            await navEngine.addViaStop(stop)
                                            await refreshBandFrame()
                                        }
                                    } label: {
                                        Text("Add stop")
                                            .font(.caption2.weight(.semibold))
                                            .padding(.horizontal, 10)
                                            .frame(minHeight: 30)
                                            .background(palette.tealSoft, in: Capsule())
                                            .foregroundStyle(palette.teal)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)

                            if index < navEngine.searchResults.count - 1 {
                                NavilHairline(palette: palette)
                                    .padding(.leading, 12)
                            }
                        }
                    }
                }
                .frame(maxHeight: 220)
            }
        }
        .navilCard(palette: palette, elevated: true)
        .padding(.horizontal, 12)
    }

    private var floatingBottomOverlay: some View {
        VStack(spacing: 8) {
            if let step = navEngine.currentStep {
                activeHudCard(step: step)
            }

            if let msg = lastSavedTripMessage {
                Text(msg)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(palette.onTeal)
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(palette.teal, in: Capsule())
            }

            bottomActionRow
        }
        .padding(.horizontal, 12)
        .padding(.bottom, 10)
    }

    private func activeHudCard(step: NavStepInfo) -> some View {
        let hudStatus = HudFormatter.formatStatus(
            etaSeconds: navEngine.etaSeconds,
            remainingMeters: navEngine.remainingDistanceMeters,
            isOffRoute: navEngine.isOffRoute,
            offRouteMeters: navEngine.offRouteMeters
        )
        let accent = navEngine.isOffRoute ? palette.danger : NavilPalette.bandMint
        let progressFill = navEngine.isOffRoute ? palette.danger : NavilPalette(isDark: true).teal

        return VStack(alignment: .leading, spacing: 10) {
            if navEngine.turnProgress >= 0 {
                GeometryReader { bar in
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(Color.white.opacity(0.16))
                        Capsule()
                            .fill(progressFill)
                            .frame(width: max(8, bar.size.width * CGFloat(navEngine.turnProgress) / 100.0))
                    }
                }
                .frame(height: 4)
            }

            HStack(alignment: .center, spacing: 14) {
                Image(systemName: step.maneuver.systemImageName)
                    .font(.system(size: 32, weight: .bold))
                    .foregroundStyle(.white)
                    .frame(width: 44, height: 44)
                    .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 8) {
                        Text(step.formattedDistance)
                            .font(.title2.bold().monospacedDigit())
                            .foregroundStyle(.white)
                        if step.roundaboutExit > 0 {
                            Text("Exit \(step.roundaboutExit)")
                                .font(.caption2.bold())
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(NavilPalette(isDark: true).teal, in: Capsule())
                                .foregroundStyle(Color(red: 0x09 / 255, green: 0x09 / 255, blue: 0x0B / 255))
                        }
                    }

                    Text("\(navEngine.isRerouting ? "Rerouting..." : step.maneuver.label) · \(step.streetName)")
                        .font(.subheadline)
                        .foregroundStyle(Color.white.opacity(0.86))
                        .lineLimit(1)
                }

                Spacer(minLength: 4)

                if let activePlace = navEngine.activeDestinationPlace {
                    FavoriteToggleButton(
                        store: navEngine.savedPlaces,
                        place: activePlace,
                        activeTint: NavilPalette.bandMint
                    )
                }
            }

            if let next = navEngine.nextStep {
                Rectangle()
                    .fill(Color.white.opacity(0.12))
                    .frame(height: 0.5)

                HStack(spacing: 6) {
                    Text("Then")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(Color.white.opacity(0.65))
                    Image(systemName: next.maneuver.systemImageName)
                        .font(.caption.bold())
                        .foregroundStyle(NavilPalette.bandMint)
                        .accessibilityHidden(true)
                    Text(next.formattedDistance)
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundStyle(.white)
                    Text(next.streetName)
                        .font(.caption)
                        .foregroundStyle(Color.white.opacity(0.75))
                        .lineLimit(1)
                    Spacer()
                }
            }

            Rectangle()
                .fill(Color.white.opacity(0.12))
                .frame(height: 0.5)

            HStack(spacing: 14) {
                HStack(alignment: .lastTextBaseline, spacing: 3) {
                    Text("\(navEngine.speedKmh)")
                        .font(.headline.bold().monospacedDigit())
                        .foregroundStyle(.white)
                    Text("km/h")
                        .font(.caption2)
                        .foregroundStyle(Color.white.opacity(0.65))
                }

                if !hudStatus.isEmpty {
                    Text(hudStatus)
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundStyle(accent)
                        .lineLimit(1)
                }

                Spacer()
            }
        }
        .padding(14)
        .background(
            NavilPalette.bandBg,
            in: RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
        )
        .overlay(
            RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
                .stroke(Color.white.opacity(0.14), lineWidth: 1)
        )
        .shadow(color: Color.black.opacity(0.28), radius: 12, x: 0, y: 4)
    }

    private var bottomActionRow: some View {
        HStack(spacing: 8) {
            Button {
                showBandPreview = true
                Task { await refreshBandFrame() }
            } label: {
                Label("Preview", systemImage: "rectangle.portrait")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

            Button {
                if navEngine.isRecordingTrip {
                    if let saved = navEngine.stopTripRecording() {
                        lastSavedTripMessage = String(format: "Saved %.2f km trip", saved.distanceMeters / 1000.0)
                    } else {
                        lastSavedTripMessage = "Trip too short to save"
                    }
                } else {
                    lastSavedTripMessage = nil
                    navEngine.startTripRecording()
                }
            } label: {
                Label(
                    navEngine.isRecordingTrip ? "Stop Rec" : "Record",
                    systemImage: navEngine.isRecordingTrip ? "stop.circle.fill" : "record.circle"
                )
                .lineLimit(1)
            }
            .buttonStyle(
                navEngine.isRecordingTrip
                    ? AnyButtonStyle(NavilDangerButtonStyle(palette: palette, prominent: true, compact: true))
                    : AnyButtonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
            )

            Button {
                showTripHistorySheet = true
            } label: {
                Image(systemName: "clock.arrow.circlepath")
                    .frame(minWidth: 20)
            }
            .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
            .accessibilityLabel("Trip history")

            Button(navEngine.isSimulating ? "End Sim" : "Sim") {
                if navEngine.isSimulating {
                    navEngine.stopSimulation()
                } else {
                    navEngine.startSimulation()
                }
            }
            .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

            if navEngine.isNavigating {
                Button("Stop") {
                    navEngine.stopNavigation()
                }
                .buttonStyle(NavilDangerButtonStyle(palette: palette, prominent: true, compact: true))
            }
        }
    }

    /// Manual test send from the preview sheet; live streaming lives in BandStreamController.
    private func sendTestVector() {
        bleManager.sendNavVector(
            speedKmh: navEngine.speedKmh > 0 ? navEngine.speedKmh : 42,
            distance: navEngine.currentStep?.formattedDistance ?? "50 m",
            street: navEngine.currentStep?.streetName ?? "Jl. Simpang Pahlawan 2",
            maneuver: navEngine.currentStep?.maneuver.velaKey ?? "TURN_RIGHT",
            vibrate: true,
            orientation: bandOrientation
        )
    }

    private func sendMapToBand() async {
        guard bleManager.isAuthenticated else {
            bleManager.connectDirectly()
            return
        }
        await refreshBandFrame()
        guard let jpeg = bandFrameData else { return }
        bleManager.launchBandApp()
        try? await Task.sleep(nanoseconds: 650_000_000)
        await bleManager.sendNavFrame(jpegData: jpeg)
        sendTestVector()
    }

    private var travelModeSelector: some View {
        HStack(spacing: 6) {
            ForEach(TravelMode.allCases) { mode in
                let isSelected = navEngine.travelMode == mode
                Button {
                    Task {
                        await navEngine.setTravelMode(mode)
                        await refreshBandFrame()
                    }
                } label: {
                    VStack(spacing: 2) {
                        Image(systemName: mode.symbolName)
                            .font(.caption.weight(.semibold))
                        Text(mode.label)
                            .font(.caption2.weight(isSelected ? .semibold : .medium))
                    }
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .foregroundStyle(isSelected ? palette.onTeal : palette.ink)
                    .background(
                        isSelected ? palette.teal : palette.surface,
                        in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                    )
                    .overlay(
                        RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                            .stroke(isSelected ? palette.teal : palette.border, lineWidth: 1)
                    )
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(isSelected ? .isSelected : [])
            }
        }
        .padding(.horizontal, 12)
    }

    private var routeOptionsBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                Button {
                    navEngine.setNorthUpLocked(!navEngine.northUpLocked)
                    Task { await refreshBandFrame() }
                } label: {
                    Label(
                        navEngine.northUpLocked ? "North-up" : "Heading-up",
                        systemImage: navEngine.northUpLocked ? "safari" : "location.north.line.fill"
                    )
                    .font(.caption2.weight(.semibold))
                    .padding(.horizontal, 10)
                    .frame(minHeight: 32)
                    .foregroundStyle(navEngine.northUpLocked ? palette.onTeal : palette.ink)
                    .background(navEngine.northUpLocked ? palette.teal : palette.surface, in: Capsule())
                    .overlay(Capsule().stroke(navEngine.northUpLocked ? palette.teal : palette.border, lineWidth: 1))
                }
                .buttonStyle(.plain)

                if navEngine.travelMode == .car {
                    Button {
                        Task {
                            await navEngine.setAvoidTolls(!navEngine.avoidTolls)
                            await refreshBandFrame()
                        }
                    } label: {
                        Label(
                            navEngine.avoidTolls ? "No tolls" : "Tolls ok",
                            systemImage: navEngine.avoidTolls ? "checkmark.circle.fill" : "circle"
                        )
                        .font(.caption2.weight(.semibold))
                        .padding(.horizontal, 10)
                        .frame(minHeight: 32)
                        .foregroundStyle(navEngine.avoidTolls ? palette.onTeal : palette.ink)
                        .background(navEngine.avoidTolls ? palette.teal : palette.surface, in: Capsule())
                        .overlay(Capsule().stroke(navEngine.avoidTolls ? palette.teal : palette.border, lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                }

                if navEngine.isNavigating, let other = navEngine.activeRoute?.alternatives.first {
                    Button {
                        navEngine.useAlternativeRoute()
                        Task { await refreshBandFrame() }
                    } label: {
                        Label(
                            "Alt: \(Int(other.totalDurationSeconds / 60)) min, "
                                + NavStepInfo(maneuver: .straight, distanceMeters: other.totalDistanceMeters, streetName: "").formattedDistance,
                            systemImage: "arrow.triangle.swap"
                        )
                        .font(.caption2.weight(.semibold).monospacedDigit())
                        .lineLimit(1)
                        .padding(.horizontal, 10)
                        .frame(minHeight: 32)
                        .foregroundStyle(palette.ink)
                        .background(palette.surface, in: Capsule())
                        .overlay(Capsule().stroke(palette.border, lineWidth: 1))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 12)
        }
    }

    private var viaPointsBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                ForEach(Array(navEngine.viaPoints.enumerated()), id: \.offset) { index, stop in
                    Button {
                        Task {
                            await navEngine.removeViaStop(at: index)
                            await refreshBandFrame()
                        }
                    } label: {
                        HStack(spacing: 4) {
                            Text("Stop \(index + 1) · \(stop.name)")
                                .lineLimit(1)
                            Image(systemName: "xmark.circle.fill")
                        }
                        .font(.caption2.weight(.semibold))
                        .padding(.horizontal, 10)
                        .frame(minHeight: 30)
                        .foregroundStyle(palette.teal)
                        .background(palette.tealSoft, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Remove stop \(stop.name)")
                }
            }
            .padding(.horizontal, 12)
        }
    }

    private func refreshBandFrame() async {
        guard let loc = navEngine.userLocation?.coordinate else { return }
        isRenderingFrame = true
        defer { isRenderingFrame = false }

        let jpeg = await MapFrameRenderer.renderDarkSegmentMap(
            center: loc,
            headingDegrees: navEngine.headingDegrees,
            route: navEngine.activeRoute,
            landscape: bandOrientation == "landscape"
        )
        bandFrameData = jpeg
        bandFrameImage = jpeg.flatMap { UIImage(data: $0) }
        bandFrameBytes = jpeg?.count ?? 0
    }

    private var myRoutesLayerBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                layerChip(
                    title: trafficChipTitle,
                    systemImage: "car.fill",
                    isActive: showTrafficLayer,
                    accent: palette.teal
                ) {
                    showTrafficLayer.toggle()
                }

                layerChip(
                    title: weatherChipTitle,
                    systemImage: "cloud.sun.fill",
                    isActive: showWeatherLayer,
                    accent: weatherSeverityColor(routeWeather?.summary?.overallSeverity)
                ) {
                    showWeatherLayer.toggle()
                }

                layerChip(
                    title: nearbyAlertFloodCount > 0 ? "Banjir (\(nearbyAlertFloodCount))" : "Banjir",
                    systemImage: "drop.fill",
                    isActive: showFloodLayer,
                    accent: nearbyAlertFloodCount > 0 ? palette.danger : palette.teal
                ) {
                    if showFloodLayer && !floodStations.isEmpty {
                        selectedFloodStation = nil
                        showFloodSheet = true
                    } else {
                        showFloodLayer.toggle()
                    }
                }

                layerChip(
                    title: "CCTV",
                    systemImage: "video.fill",
                    isActive: showCctvLayer,
                    accent: palette.teal
                ) {
                    showCctvLayer.toggle()
                }
            }
            .padding(.horizontal, 12)
        }
    }

    private var trafficChipTitle: String {
        guard let route = navEngine.activeRoute,
              route.hasLiveTraffic,
              let typical = route.typicalDurationSeconds,
              typical > 0 else {
            return "Traffic"
        }
        let deltaMinutes = Int(((route.totalDurationSeconds - typical) / 60.0).rounded())
        if deltaMinutes > 0 { return "Traffic +\(deltaMinutes) mnt" }
        return "Traffic"
    }

    private var weatherChipTitle: String {
        if let temp = routeWeather?.checkpoints.last?.displayTemperature {
            return "Cuaca \(Int(temp.rounded()))°"
        }
        return "Cuaca"
    }

    private func layerChip(
        title: String,
        systemImage: String,
        isActive: Bool,
        accent: Color,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            Label(title, systemImage: systemImage)
                .font(.caption2.weight(.semibold))
                .lineLimit(1)
                .padding(.horizontal, 10)
                .frame(minHeight: 32)
                .foregroundStyle(isActive ? accent : palette.ink)
                .background(
                    isActive ? palette.tealSoft : palette.surface,
                    in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                        .stroke(isActive ? accent : palette.border, lineWidth: 1)
                )
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isActive ? .isSelected : [])
    }

    private func routeWeatherStrip(weather: MyRoutesWeatherResponse) -> some View {
        HStack(spacing: 8) {
            ForEach(Array(weather.checkpoints.enumerated()), id: \.element.id) { index, cp in
                HStack(spacing: 4) {
                    Image(systemName: weatherSymbol(for: cp.displayIcon))
                        .font(.caption)
                        .foregroundStyle(weatherSeverityColor(cp.severity))
                    VStack(alignment: .leading, spacing: 0) {
                        Text(cp.label)
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(palette.ink)
                            .lineLimit(1)
                        HStack(spacing: 3) {
                            if let temp = cp.displayTemperature {
                                Text("\(Int(temp.rounded()))°")
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(palette.muted)
                            }
                            if let rain = cp.arrivalWeather?.precipitationProbability {
                                Text("\(rain)%")
                                    .font(.caption2.monospacedDigit())
                                    .foregroundStyle(weatherSeverityColor(cp.severity))
                            }
                        }
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                if index < weather.checkpoints.count - 1 {
                    Image(systemName: "chevron.right")
                        .font(.caption2)
                        .foregroundStyle(palette.muted)
                }
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .navilCard(palette: palette, elevated: true)
        .padding(.horizontal, 12)
    }

    private func refreshMyRoutesLayers() async {
        guard myRoutesEnabled else { return }
        async let weatherTask: Void = refreshRouteWeather()
        async let floodTask: Void = refreshFloodData()
        async let cctvTask: Void = refreshCctvData()
        _ = await (weatherTask, floodTask, cctvTask)
    }

    private func refreshRouteWeather() async {
        guard myRoutesEnabled, showWeatherLayer, let route = navEngine.activeRoute else {
            if navEngine.activeRoute == nil { routeWeather = nil }
            return
        }
        let checkpoints = MyRoutesClient.buildRouteCheckpoints(
            from: route,
            destinationName: navEngine.destinationName
        )
        guard !checkpoints.isEmpty else { return }
        if let result = try? await MyRoutesClient.shared.fetchWeather(checkpoints: checkpoints) {
            routeWeather = result
        }
    }

    private func refreshFloodData() async {
        guard myRoutesEnabled, showFloodLayer else { return }
        if let result = try? await MyRoutesClient.shared.fetchFlood() {
            floodStations = result.stations
        }
    }

    private func refreshCctvData() async {
        guard myRoutesEnabled, showCctvLayer else { return }
        if let result = try? await MyRoutesClient.shared.fetchCctvs() {
            cctvCameras = result
        }
    }

    private func trafficColor(for hex: String) -> Color {
        switch hex.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "#22c55e": return Color(red: 0x22 / 255, green: 0xC5 / 255, blue: 0x5E / 255)
        case "#eab308": return Color(red: 0xEA / 255, green: 0xB3 / 255, blue: 0x08 / 255)
        case "#f97316": return Color(red: 0xF9 / 255, green: 0x73 / 255, blue: 0x16 / 255)
        case "#dc2626": return palette.danger
        default: return palette.teal
        }
    }

    private func floodColor(for status: String) -> Color {
        switch status.lowercased() {
        case "bahaya", "siaga": return palette.danger
        case "waspada": return palette.warning
        case "normal": return palette.teal
        default: return palette.muted
        }
    }

    private func weatherSeverityColor(_ severity: String?) -> Color {
        switch (severity ?? "").lowercased() {
        case "severe": return palette.danger
        case "rain": return palette.warning
        default: return palette.teal
        }
    }

    private func weatherSymbol(for icon: String) -> String {
        switch icon.lowercased() {
        case "rain", "drizzle": return "cloud.rain.fill"
        case "storm", "thunder": return "cloud.bolt.rain.fill"
        case "clear", "sun": return "sun.max.fill"
        case "partly-cloudy": return "cloud.sun.fill"
        default: return "cloud.fill"
        }
    }
}

private struct FloodDetailSheet: View {
    let palette: NavilPalette
    let nearbyStations: [NearbyFloodStation]
    let allStations: [MyRoutesFloodStation]
    let highlightedStationId: String?
    let onRefresh: () -> Void
    @Environment(\.dismiss) private var dismiss

    private var otherStations: [MyRoutesFloodStation] {
        let nearbyIds = Set(nearbyStations.map(\.id))
        return allStations
            .filter { !nearbyIds.contains($0.id) }
            .sorted { $0.severityRank > $1.severityRank }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if !nearbyStations.isEmpty {
                        NavilSectionHeader(title: "Di Sekitar Rute (< 1 km)", palette: palette)
                        ForEach(nearbyStations) { item in
                            stationCard(item.station, distanceMeters: item.distanceMeters)
                        }
                    }

                    NavilSectionHeader(title: "Pantauan Bandung Raya", palette: palette)
                    if otherStations.isEmpty && nearbyStations.isEmpty {
                        Text("Belum ada data tinggi muka air.")
                            .font(.subheadline)
                            .foregroundStyle(palette.muted)
                            .padding(.vertical, 24)
                            .frame(maxWidth: .infinity)
                    } else {
                        ForEach(otherStations) { station in
                            stationCard(station, distanceMeters: nil)
                        }
                    }
                }
                .padding(16)
            }
            .background(palette.pageBg)
            .navigationTitle("Info Banjir & TMA")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Tutup") { dismiss() }
                        .foregroundStyle(palette.teal)
                }
                ToolbarItem(placement: .primaryAction) {
                    Button(action: onRefresh) {
                        Image(systemName: "arrow.clockwise")
                    }
                    .foregroundStyle(palette.teal)
                }
            }
        }
    }

    private func stationCard(_ station: MyRoutesFloodStation, distanceMeters: CLLocationDistance?) -> some View {
        let statusColor = badgeColor(for: station.normalizedStatus)
        let isHighlighted = station.id == highlightedStationId

        return VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .firstTextBaseline) {
                Text(station.name)
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(palette.ink)
                Spacer()
                Text(station.status.uppercased())
                    .font(.caption2.bold())
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(statusColor.opacity(0.16), in: Capsule())
                    .foregroundStyle(statusColor)
            }

            HStack(spacing: 8) {
                Text("\(Int(station.cm.rounded())) cm")
                    .font(.title3.bold().monospacedDigit())
                    .foregroundStyle(palette.ink)
                if let delta = station.deltaCm {
                    Text(delta >= 0 ? "+\(Int(delta.rounded())) cm" : "\(Int(delta.rounded())) cm")
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundStyle(delta > 0 ? palette.dangerText : palette.teal)
                }
                if let distanceMeters {
                    Text("\(Int(distanceMeters.rounded())) m dari rute")
                        .font(.caption2.weight(.medium).monospacedDigit())
                        .foregroundStyle(palette.muted)
                }
            }

            if let river = station.river, !river.isEmpty {
                Text("Sungai \(river) · \(station.area ?? "-")")
                    .font(.caption)
                    .foregroundStyle(palette.muted)
            }

            if let thresholds = station.thresholds, !thresholds.isEmpty {
                HStack(spacing: 8) {
                    ForEach(Array(thresholds.enumerated()), id: \.offset) { _, threshold in
                        Text("\(threshold.label.capitalized): \(Int(threshold.cm.rounded()))")
                            .font(.caption2.monospacedDigit())
                            .foregroundStyle(palette.muted)
                    }
                }
            }

            HStack {
                if let owner = station.owner, !owner.isEmpty {
                    Text(owner)
                        .font(.caption2)
                        .foregroundStyle(palette.muted)
                }
                Spacer()
                if let readAt = station.readAt, !readAt.isEmpty {
                    Text(readAt)
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(palette.muted)
                }
            }
        }
        .padding(12)
        .navilCard(palette: palette)
        .overlay(
            RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
                .stroke(isHighlighted ? statusColor : .clear, lineWidth: 2)
        )
    }

    private func badgeColor(for status: String) -> Color {
        switch status {
        case "bahaya", "siaga": return palette.danger
        case "waspada": return palette.warning
        case "normal": return palette.teal
        default: return palette.muted
        }
    }
}

private struct CctvPreviewSheet: View {
    let palette: NavilPalette
    let cameras: [MyRoutesCctvRecord]
    let initialCamera: MyRoutesCctvRecord
    @Environment(\.dismiss) private var dismiss
    @State private var currentIndex: Int = 0
    @State private var player: AVPlayer?
    @State private var reloadToken: Int = 0

    private var camera: MyRoutesCctvRecord {
        guard !cameras.isEmpty else { return initialCamera }
        return cameras[min(max(currentIndex, 0), cameras.count - 1)]
    }

    private var proxyUrl: URL? {
        MyRoutesClient.proxyStreamURL(for: camera.streamUrl)
    }

    var body: some View {
        NavigationStack {
            VStack(alignment: .leading, spacing: 14) {
                ZStack {
                    RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
                        .fill(palette.surfaceMuted)

                    if let proxyUrl {
                        if camera.isHls {
                            if let player {
                                VideoPlayer(player: player)
                                    .clipShape(RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous))
                            } else {
                                ProgressView("Memuat stream...")
                                    .tint(palette.teal)
                            }
                        } else {
                            AsyncImage(url: proxyUrl) { phase in
                                switch phase {
                                case .empty:
                                    ProgressView("Memuat gambar...")
                                        .tint(palette.teal)
                                case .success(let image):
                                    image
                                        .resizable()
                                        .scaledToFit()
                                        .clipShape(RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous))
                                case .failure:
                                    unavailablePlaceholder
                                @unknown default:
                                    unavailablePlaceholder
                                }
                            }
                            .id("\(camera.id)-\(reloadToken)")
                        }
                    } else {
                        unavailablePlaceholder
                    }
                }
                .frame(maxWidth: .infinity)
                .frame(height: 220)
                .overlay(
                    RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
                        .stroke(palette.border, lineWidth: 1)
                )

                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text(camera.name)
                            .font(.headline)
                            .foregroundStyle(palette.ink)
                        Spacer()
                        Text(camera.online == false ? "OFFLINE" : "LIVE")
                            .font(.caption2.bold())
                            .padding(.horizontal, 10)
                            .padding(.vertical, 4)
                            .background(
                                (camera.online == false ? palette.danger : palette.teal),
                                in: Capsule()
                            )
                            .foregroundStyle(Color.white)
                    }
                    if let area = camera.area, !area.isEmpty {
                        Text(area)
                            .font(.subheadline)
                            .foregroundStyle(palette.muted)
                    }
                    if let angle = camera.angleLabel, !angle.isEmpty {
                        Text(angle)
                            .font(.caption)
                            .foregroundStyle(palette.muted)
                    }
                    if let owner = camera.owner, !owner.isEmpty {
                        Text("Sumber: \(owner)")
                            .font(.caption2)
                            .foregroundStyle(palette.muted)
                    }
                }
                .padding(12)
                .navilCard(palette: palette)

                HStack(spacing: 8) {
                    if cameras.count > 1 {
                        Button("‹ Prev") {
                            currentIndex = (currentIndex - 1 + cameras.count) % cameras.count
                            reloadToken += 1
                            setupPlayerIfNeeded()
                        }
                        .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

                        Button("Next ›") {
                            currentIndex = (currentIndex + 1) % cameras.count
                            reloadToken += 1
                            setupPlayerIfNeeded()
                        }
                        .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                    }

                    Spacer()

                    Button("Coba lagi") {
                        reloadToken += 1
                        setupPlayerIfNeeded()
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

                    if let openUrl = proxyUrl ?? camera.sourceUrl.flatMap(URL.init(string:)),
                       let scheme = openUrl.scheme?.lowercased(),
                       scheme == "https" || scheme == "http" {
                        Link("Browser", destination: openUrl)
                            .font(.caption.weight(.semibold))
                            .padding(.horizontal, 14)
                            .frame(minHeight: 38)
                            .foregroundStyle(palette.onTeal)
                            .background(
                                palette.teal,
                                in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                            )
                    }
                }

                Spacer()
            }
            .padding(16)
            .background(palette.pageBg)
            .navigationTitle("CCTV")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Tutup") { dismiss() }
                        .foregroundStyle(palette.teal)
                }
            }
            .onAppear {
                if let idx = cameras.firstIndex(where: { $0.id == initialCamera.id }) {
                    currentIndex = idx
                }
                setupPlayerIfNeeded()
            }
            .onDisappear {
                player?.pause()
                player = nil
            }
        }
        .presentationDragIndicator(.visible)
    }

    private var unavailablePlaceholder: some View {
        VStack(spacing: 8) {
            Image(systemName: "video.slash")
                .font(.title2)
                .foregroundStyle(palette.muted)
            Text("Stream tidak tersedia")
                .font(.caption)
                .foregroundStyle(palette.muted)
        }
    }

    private func setupPlayerIfNeeded() {
        player?.pause()
        player = nil
        guard camera.isHls, let proxyUrl else { return }
        let newPlayer = AVPlayer(url: proxyUrl)
        player = newPlayer
        newPlayer.play()
    }
}

private struct AnyButtonStyle: ButtonStyle {
    private let makeBodyClosure: (Configuration) -> AnyView

    init<S: ButtonStyle>(_ style: S) {
        makeBodyClosure = { configuration in
            AnyView(style.makeBody(configuration: configuration))
        }
    }

    func makeBody(configuration: Configuration) -> some View {
        makeBodyClosure(configuration)
    }
}

private struct BandPreviewSheet: View {
    let palette: NavilPalette
    let image: UIImage?
    let byteCount: Int
    let isRendering: Bool
    let onRefresh: () -> Void
    let onSend: () -> Void
    let onSendMap: () -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                ZStack {
                    RoundedRectangle(cornerRadius: 28, style: .continuous)
                        .fill(NavilPalette.bandBg)
                        .frame(width: 204, height: 357)
                        .overlay(
                            RoundedRectangle(cornerRadius: 28, style: .continuous)
                                .stroke(Color(white: 0.2), lineWidth: 2)
                        )

                    if let image {
                        Image(uiImage: image)
                            .resizable()
                            .scaledToFit()
                            .frame(width: 192, height: 345)
                            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
                    } else if isRendering {
                        ProgressView("Rendering map...")
                            .tint(.white)
                            .foregroundStyle(.white)
                    } else {
                        Text("GPS unavailable")
                            .font(.caption)
                            .foregroundStyle(Color.white.opacity(0.7))
                    }
                }

                Text(byteCount > 0 ? String(format: "JPEG size: %.1f KB", Double(byteCount) / 1024.0) : "JPEG size: -")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(palette.muted)

                HStack(spacing: 10) {
                    Button("Refresh", action: onRefresh)
                        .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                        .frame(maxWidth: .infinity)
                    Button("Send HUD", action: onSend)
                        .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                        .frame(maxWidth: .infinity)
                    Button("Send Map", action: onSendMap)
                        .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
                        .frame(maxWidth: .infinity)
                }
            }
            .padding(20)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(palette.pageBg)
            .navigationTitle("Band Preview")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                        .foregroundStyle(palette.teal)
                }
            }
        }
    }
}

private struct SavedPlacesBar: View {
    @ObservedObject var store: SavedPlacesStore
    let palette: NavilPalette
    let activeDestination: SavedPlaceEntry?
    let onSelectPlace: (SavedPlaceEntry) -> Void
    let onShowFavorites: () -> Void
    let onShowRecents: () -> Void
    let onHint: (String?) -> Void

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                slotChip(
                    title: "Home",
                    icon: "house.fill",
                    saved: store.model.home,
                    save: { store.setHome($0) }
                )
                slotChip(
                    title: "Work",
                    icon: "briefcase.fill",
                    saved: store.model.work,
                    save: { store.setWork($0) }
                )
                Button {
                    onHint(nil)
                    onShowFavorites()
                } label: {
                    Label(
                        store.model.favorites.isEmpty ? "Favorites" : "Favorites (\(store.model.favorites.count))",
                        systemImage: "star.fill"
                    )
                    .font(.caption2.weight(.semibold))
                    .padding(.horizontal, 10)
                    .frame(minHeight: 32)
                    .foregroundStyle(palette.ink)
                    .background(palette.surface, in: Capsule())
                    .overlay(Capsule().stroke(palette.border, lineWidth: 1))
                }
                .buttonStyle(.plain)

                Button {
                    onHint(nil)
                    onShowRecents()
                } label: {
                    Label("Recents", systemImage: "clock.arrow.circlepath")
                        .font(.caption2.weight(.semibold))
                        .padding(.horizontal, 10)
                        .frame(minHeight: 32)
                        .foregroundStyle(palette.ink)
                        .background(palette.surface, in: Capsule())
                        .overlay(Capsule().stroke(palette.border, lineWidth: 1))
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 12)
        }
    }

    private func slotChip(
        title: String,
        icon: String,
        saved: SavedPlaceEntry?,
        save: @escaping (SavedPlaceEntry?) -> Void
    ) -> some View {
        Button {
            if let saved {
                onHint(nil)
                onSelectPlace(saved)
            } else if let activeDestination {
                save(activeDestination)
                onHint("Saved \(activeDestination.name) as \(title).")
            } else {
                onHint("Start a route first, then tap \(title) to save it.")
            }
        } label: {
            Label(title, systemImage: icon)
                .font(.caption2.weight(.semibold))
                .padding(.horizontal, 10)
                .frame(minHeight: 32)
                .foregroundStyle(saved != nil ? palette.teal : palette.ink)
                .background(saved != nil ? palette.tealSoft : palette.surface, in: Capsule())
                .overlay(Capsule().stroke(saved != nil ? palette.teal : palette.border, lineWidth: 1))
        }
        .buttonStyle(.plain)
        .contextMenu {
            if let activeDestination {
                Button("Save \(activeDestination.name) as \(title)") {
                    save(activeDestination)
                    onHint("Saved \(activeDestination.name) as \(title).")
                }
            }
            if saved != nil {
                Button("Clear \(title)", role: .destructive) {
                    save(nil)
                    onHint(nil)
                }
            }
        }
    }
}

private struct FavoriteToggleButton: View {
    @ObservedObject var store: SavedPlacesStore
    let place: SavedPlaceEntry
    let activeTint: Color

    var body: some View {
        let saved = store.isFavorite(place)
        Button {
            store.toggleFavorite(place)
        } label: {
            Image(systemName: saved ? "star.fill" : "star")
                .font(.subheadline.bold())
                .foregroundStyle(saved ? activeTint : Color.white.opacity(0.85))
                .frame(width: 44, height: 44)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(saved ? "Remove favorite" : "Save favorite")
    }
}

private struct SavedPlacesSheet: View {
    enum Mode {
        case favorites
        case recents
    }

    let title: String
    let palette: NavilPalette
    @ObservedObject var store: SavedPlacesStore
    let mode: Mode
    let onSelect: (SavedPlaceEntry) -> Void
    @Environment(\.dismiss) private var dismiss

    private var entries: [SavedPlaceEntry] {
        mode == .favorites ? store.model.favorites : store.model.recents
    }

    var body: some View {
        NavigationStack {
            Group {
                if entries.isEmpty {
                    Text(mode == .favorites ? "No saved favorites yet." : "No recent searches yet.")
                        .font(.subheadline)
                        .foregroundStyle(palette.muted)
                        .padding(32)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(palette.pageBg)
                } else {
                    List(entries) { entry in
                        Button {
                            onSelect(entry)
                        } label: {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(entry.name)
                                    .font(.subheadline.weight(.semibold))
                                    .foregroundStyle(palette.ink)
                                if !entry.subtitle.isEmpty {
                                    Text(entry.subtitle)
                                        .font(.caption)
                                        .foregroundStyle(palette.muted)
                                        .lineLimit(1)
                                }
                            }
                            .frame(minHeight: 40)
                        }
                        .listRowBackground(palette.surface)
                        .listRowSeparatorTint(palette.border)
                        .swipeActions(edge: .trailing) {
                            if mode == .favorites {
                                Button("Remove", role: .destructive) {
                                    store.toggleFavorite(entry)
                                }
                            }
                        }
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)
                    .background(palette.pageBg)
                }
            }
            .navigationTitle(title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                        .foregroundStyle(palette.teal)
                }
            }
        }
    }
}
