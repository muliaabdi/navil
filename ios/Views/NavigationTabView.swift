import AVFoundation
import AVKit
import SwiftUI
import MapKit

struct NavigationTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @AppStorage(BandOrientation.storageKey) private var bandOrientation: String = BandOrientation.portrait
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
    @State private var historyProgress: CGFloat = 0
    @State private var historyDragStart: CGFloat? = nil
    @State private var selectedTrip: TripRecord?
    private static let historyExpandedHeight: CGFloat = 280
    @State private var lastSavedTripMessage: String?
    @State private var placeHintMessage: String?
    @State private var routeWeather: MyRoutesWeatherResponse?
    @State private var floodStations: [MyRoutesFloodStation] = []
    @State private var cctvCameras: [MyRoutesCctvRecord] = []
    @State private var showFloodSheet: Bool = false
    @State private var selectedFloodStation: MyRoutesFloodStation?
    @State private var selectedCctv: MyRoutesCctvRecord?

    private var palette: NavilPalette { NavilPalette(isDark: darkMode) }
    private var isActiveNav: Bool { navEngine.isNavigating || navEngine.isSimulating }
    private static let arrivalFormatter: DateFormatter = {
        let f = DateFormatter()
        f.dateFormat = "HH:mm"
        return f
    }()
    private static let displayedModes: [TravelMode] = [.motor, .car, .walk]

    private static func splitPlaceLabel(_ raw: String) -> (title: String, subtitle: String?) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let comma = trimmed.firstIndex(of: ",") else {
            return (trimmed, nil)
        }
        let title = String(trimmed[..<comma]).trimmingCharacters(in: .whitespacesAndNewlines)
        let after = trimmed.index(after: comma)
        let rest = String(trimmed[after...]).trimmingCharacters(in: .whitespacesAndNewlines)
        if title.isEmpty {
            return (trimmed, nil)
        }
        return (title, rest.isEmpty ? nil : rest)
    }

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

    private var routeCctvCameras: [MyRoutesCctvRecord] {
        guard let route = navEngine.activeRoute else { return [] }
        let coords = MyRoutesClient.coordinates(from: route.polyline)
        return MyRoutesClient.filterCctvAlongRoute(cctvCameras, route: coords)
    }

    var body: some View {
        NavigationStack {
            ZStack {
                mapCanvas
                    .ignoresSafeArea(edges: .top)

                VStack(spacing: 0) {
                    floatingTopOverlay
                    Spacer(minLength: 12)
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
                    orientation: bandOrientation,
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
            .sheet(item: $selectedTrip) { trip in
                NavigationStack {
                    TripDetailView(trip: trip, store: navEngine.tripHistory)
                }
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
                let corridor = routeCctvCameras
                CctvPreviewSheet(palette: palette, cameras: corridor.isEmpty ? [camera] : corridor, initialCamera: camera)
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
                        .background(palette.primary, in: Circle())
                        .rotationEffect(.degrees(navEngine.headingDegrees - mapHeading))
                        .accessibilityLabel("Simulated position")
                }
            } else {
                UserAnnotation()
            }
            if let marker = navEngine.sharedMarker {
                Annotation("", coordinate: marker.coordinate, anchor: .bottom) {
                    let parts = Self.splitPlaceLabel(marker.name)
                    VStack(spacing: 6) {
                        VStack(alignment: .leading, spacing: 10) {
                            HStack(alignment: .top, spacing: 8) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(parts.title)
                                        .font(.subheadline.weight(.bold))
                                        .foregroundStyle(palette.ink)
                                        .lineLimit(1)
                                    if let subtitle = parts.subtitle {
                                        Text(subtitle)
                                            .font(.caption)
                                            .foregroundStyle(palette.muted)
                                            .lineLimit(1)
                                    }
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)

                                Button {
                                    navEngine.clearSharedMarker()
                                } label: {
                                    Image(systemName: "xmark")
                                        .font(.system(size: 11, weight: .bold))
                                        .foregroundStyle(palette.muted)
                                        .frame(width: 24, height: 24)
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel("Dismiss marker")
                            }

                            HStack(spacing: 8) {
                                Text(String(format: "%.5f, %.5f", marker.coordinate.latitude, marker.coordinate.longitude))
                                    .font(.caption2.monospaced())
                                    .foregroundStyle(palette.muted)
                                    .lineLimit(1)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(palette.surfaceMuted, in: RoundedRectangle(cornerRadius: 8, style: .continuous))

                                Spacer(minLength: 4)

                                Button {
                                    Task {
                                        query = marker.name
                                        await navEngine.calculateRoute(to: marker.mapItem)
                                        await refreshBandFrame()
                                    }
                                } label: {
                                    Text("Navigate")
                                        .font(.caption.weight(.bold))
                                        .foregroundStyle(palette.onPrimary)
                                        .padding(.horizontal, 14)
                                        .padding(.vertical, 7)
                                        .background(palette.primary, in: Capsule())
                                }
                                .buttonStyle(.plain)
                            }
                        }
                        .padding(12)
                        .frame(width: 256)
                        .background(
                            palette.surface,
                            in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                        )
                        .overlay(
                            RoundedRectangle(cornerRadius: 16, style: .continuous)
                                .stroke(palette.border, lineWidth: 1)
                        )
                        .shadow(color: .black.opacity(palette.isDark ? 0.35 : 0.14), radius: 10, x: 0, y: 4)

                        SharedPlacePinView(color: palette.primary)
                            .accessibilityLabel("\(parts.title)")
                    }
                }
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
                        .stroke(palette.primary, lineWidth: 6)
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
                ForEach(routeCctvCameras) { camera in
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
            // Disabled here so MapKit's top-right buttons never overlap the floating search button.
        }
        // Arrowheads are screen views, so they counter the map's rotation.
        .onMapCameraChange(frequency: .continuous) { context in
            mapHeading = context.camera.heading
        }
        .onChange(of: navEngine.sharedMarker) { _, marker in
            guard let marker else { return }
            cameraPosition = .region(MKCoordinateRegion(
                center: marker.coordinate,
                span: MKCoordinateSpan(latitudeDelta: 0.008, longitudeDelta: 0.008)
            ))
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
        VStack(spacing: 6) {
            if isActiveNav, let step = navEngine.currentStep {
                activeTurnBanner(step: step)
                    .padding(.horizontal, 12)
            } else {
                floatingSearchRow
                combinedPillRow
                if !navEngine.searchResults.isEmpty {
                    searchResultsCard
                }
            }

            routeOptionsBar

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
                        .tint(palette.primary)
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
        .padding(.top, 6)
    }

    private var floatingSearchRow: some View {
        HStack(spacing: 10) {
            HStack(spacing: 10) {
                Image(systemName: "magnifyingglass")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(palette.muted)

                TextField("Search places...", text: $query)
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
                        navEngine.clearSharedMarker()
                    } label: {
                        Image(systemName: "xmark.circle.fill")
                            .font(.subheadline)
                            .foregroundStyle(palette.muted)
                            .frame(width: 32, height: 32)
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Clear search")
                }
            }
            .padding(.horizontal, 16)
            .frame(height: 52)
            .background(palette.surface, in: Capsule())
            .overlay(
                Capsule()
                    .stroke(palette.border, lineWidth: 1)
            )
            .shadow(color: Color.black.opacity(palette.isDark ? 0.35 : 0.12), radius: 10, x: 0, y: 4)

            Button {
                Task { await navEngine.searchPlaces(query: query) }
            } label: {
                Group {
                    if navEngine.isSearching {
                        ProgressView()
                            .controlSize(.small)
                            .tint(palette.primary)
                    } else {
                        Image(systemName: "magnifyingglass")
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(palette.ink)
                    }
                }
                .frame(width: 52, height: 52)
                .background(palette.surface, in: Circle())
                .overlay(
                    Circle()
                        .stroke(palette.border, lineWidth: 1)
                )
                .shadow(color: Color.black.opacity(palette.isDark ? 0.35 : 0.12), radius: 10, x: 0, y: 4)
            }
            .buttonStyle(.plain)
            .disabled(query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || navEngine.isSearching)
            .accessibilityLabel(navEngine.isSearching ? "Searching" : "Search")
        }
        .padding(.horizontal, 12)
    }

    private var searchResultsCard: some View {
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
                                    .background(palette.primarySoft, in: Capsule())
                                    .foregroundStyle(palette.primary)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 6)

                    if index < navEngine.searchResults.count - 1 {
                        NavilHairline(palette: palette)
                            .padding(.leading, 14)
                    }
                }
            }
        }
        .frame(maxHeight: 220)
        .navilCard(palette: palette, elevated: true)
        .padding(.horizontal, 12)
    }

    private var combinedPillRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(Self.displayedModes) { mode in
                    let isSelected = navEngine.travelMode == mode
                    Button {
                        Task {
                            await navEngine.setTravelMode(mode)
                            await refreshBandFrame()
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: mode.symbolName)
                                .font(.caption.weight(.semibold))
                            Text(mode.label)
                                .font(.caption.weight(.semibold))
                        }
                        .padding(.horizontal, 14)
                        .frame(height: 40)
                        .foregroundStyle(isSelected ? palette.activeModePillFg : palette.ink)
                        .background(isSelected ? palette.activeModePillBg : palette.surface, in: Capsule())
                        .overlay {
                            if !isSelected {
                                Capsule()
                                    .stroke(palette.border, lineWidth: 1)
                            }
                        }
                        .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 6, x: 0, y: 2)
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(isSelected ? .isSelected : [])
                }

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

                if myRoutesEnabled {
                    myRoutesLayerPills
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 2)
        }
    }

    private var floatingBottomOverlay: some View {
        VStack(spacing: 6) {
            if isActiveNav {
                activeEtaCard
                    .padding(.horizontal, 12)
            }

            if let msg = lastSavedTripMessage {
                Text(msg)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(palette.onPrimary)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 6)
                    .background(palette.primary, in: Capsule())
            }

            bottomSheet
        }
        .onChange(of: isActiveNav) { _, active in
            if active && historyProgress > 0 {
                historyProgress = 0
                historyDragStart = nil
            }
        }
    }

    private func activeTurnBanner(step: NavStepInfo) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .center, spacing: 14) {
                Image(systemName: step.maneuver.systemImageName)
                    .font(.system(size: 34, weight: .bold))
                    .foregroundStyle(palette.onTurnBanner)
                    .frame(width: 46, height: 46)
                    .accessibilityHidden(true)

                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 8) {
                        Text(step.formattedDistance)
                            .font(.system(size: 28, weight: .bold).monospacedDigit())
                            .foregroundStyle(palette.onTurnBanner)
                        if step.roundaboutExit > 0 {
                            Text("Exit \(step.roundaboutExit)")
                                .font(.caption2.bold())
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(palette.primary, in: Capsule())
                                .foregroundStyle(palette.onPrimary)
                        }
                    }

                    Text("\(navEngine.isRerouting ? "Rerouting..." : step.maneuver.label) · \(step.streetName)")
                        .font(.subheadline)
                        .foregroundStyle(Color.white.opacity(0.84))
                        .lineLimit(1)
                }

                Spacer(minLength: 4)

                HStack(alignment: .lastTextBaseline, spacing: 2) {
                    Text("\(navEngine.speedKmh)")
                        .font(.subheadline.bold().monospacedDigit())
                    Text("km/h")
                        .font(.caption2.weight(.semibold))
                }
                .foregroundStyle(palette.onPrimary)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(palette.primary, in: Capsule())
            }

            if navEngine.isOffRoute || navEngine.nextStep != nil || navEngine.activeDestinationPlace != nil {
                HStack(spacing: 8) {
                    if navEngine.isOffRoute {
                        Text(HudFormatter.formatStatus(
                            etaSeconds: navEngine.etaSeconds,
                            remainingMeters: navEngine.remainingDistanceMeters,
                            isOffRoute: true,
                            offRouteMeters: navEngine.offRouteMeters
                        ))
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundStyle(palette.dangerText)
                        .lineLimit(1)
                    } else if let next = navEngine.nextStep {
                        HStack(spacing: 5) {
                            Text("Then")
                                .foregroundStyle(Color.white.opacity(0.6))
                            Image(systemName: next.maneuver.systemImageName)
                                .foregroundStyle(Color.white.opacity(0.85))
                                .accessibilityHidden(true)
                            Text(next.formattedDistance)
                                .monospacedDigit()
                                .foregroundStyle(Color.white.opacity(0.9))
                            Text(next.streetName)
                                .foregroundStyle(Color.white.opacity(0.7))
                                .lineLimit(1)
                        }
                        .font(.caption.weight(.medium))
                    }

                    Spacer()

                    if let activePlace = navEngine.activeDestinationPlace {
                        FavoriteToggleButton(
                            store: navEngine.savedPlaces,
                            place: activePlace,
                            activeTint: NavilPalette.bandMint
                        )
                    }
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
        .background(
            palette.turnBannerBg,
            in: RoundedRectangle(cornerRadius: NavilRadius.card, style: .continuous)
        )
        .shadow(color: Color.black.opacity(0.28), radius: 12, x: 0, y: 4)
    }

    private var activeEtaCard: some View {
        let remaining = max(0, navEngine.remainingDistanceMeters)
        let etaSec = max(0, navEngine.etaSeconds)
        let arrivalDate = Date().addingTimeInterval(etaSec)
        let etaMinutes = max(remaining > 20 ? 1 : 0, Int((etaSec + 30.0) / 60.0))
        let isKm = remaining >= 1000.0
        let distValue = isKm ? String(format: "%.1f", remaining / 1000.0) : "\(Int(remaining.rounded()))"
        let distUnit = isKm ? "km" : "m"
        let total = navEngine.activeRoute?.totalDistanceMeters ?? 0
        let progress = total > 0 ? min(1, max(0, (total - remaining) / total)) : 0

        return VStack(spacing: 10) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(Self.arrivalFormatter.string(from: arrivalDate))
                        .font(.title3.bold().monospacedDigit())
                        .foregroundStyle(palette.ink)
                    Text("arrival")
                        .font(.caption2)
                        .foregroundStyle(palette.muted)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                VStack(spacing: 2) {
                    Text("\(etaMinutes)")
                        .font(.title3.bold().monospacedDigit())
                        .foregroundStyle(palette.ink)
                    Text("min")
                        .font(.caption2)
                        .foregroundStyle(palette.muted)
                }
                .frame(maxWidth: .infinity)

                VStack(alignment: .trailing, spacing: 2) {
                    Text(distValue)
                        .font(.title3.bold().monospacedDigit())
                        .foregroundStyle(palette.ink)
                    Text(distUnit)
                        .font(.caption2)
                        .foregroundStyle(palette.muted)
                }
                .frame(maxWidth: .infinity, alignment: .trailing)
            }

            GeometryReader { bar in
                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(palette.border)
                    Capsule()
                        .fill(palette.primary)
                        .frame(width: max(progress > 0 ? 6 : 0, bar.size.width * progress))
                }
            }
            .frame(height: 6)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .navilCard(palette: palette, elevated: true)
    }

    private var bottomSheet: some View {
        VStack(spacing: 6) {
            if !isActiveNav {
                ZStack {
                    Capsule()
                        .fill(palette.border)
                        .frame(width: 36, height: 4)
                }
                .frame(maxWidth: .infinity)
                .frame(height: 18)
                .contentShape(Rectangle())
                .onTapGesture {
                    setHistoryExpanded(historyProgress < 0.5)
                }
                .accessibilityLabel("Trip history")
                .accessibilityHint("Tap or pull up to expand trip history")
            }

            HStack(spacing: 8) {
                Button {
                    if navEngine.isSimulating {
                        navEngine.stopSimulation()
                    } else {
                        navEngine.startSimulation()
                    }
                } label: {
                    Text(navEngine.isSimulating ? "Stop Sim" : "Simulate")
                        .lineLimit(1)
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(NavilPrimaryButtonStyle(palette: palette))

                if navEngine.isNavigating {
                    Button {
                        navEngine.stopNavigation()
                    } label: {
                        Text("Stop")
                            .lineLimit(1)
                            .padding(.horizontal, 4)
                    }
                    .buttonStyle(NavilDangerButtonStyle(palette: palette, prominent: true))
                }
            }

            if !isActiveNav {
                HStack(spacing: 6) {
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
                        .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(
                        navEngine.isRecordingTrip
                            ? AnyButtonStyle(NavilDangerButtonStyle(palette: palette, prominent: true, compact: true))
                            : AnyButtonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                    )

                    Button {
                        setHistoryExpanded(historyProgress < 0.5)
                    } label: {
                        Text("History")
                            .lineLimit(1)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                    .accessibilityLabel("Trip history")

                    Button {
                        showBandPreview = true
                        Task { await refreshBandFrame() }
                    } label: {
                        Text("Preview")
                            .lineLimit(1)
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                }
            }

            if !isActiveNav && historyProgress > 0.001 {
                inlineTripHistorySection
                    .frame(height: Self.historyExpandedHeight * historyProgress, alignment: .top)
                    .opacity(Double(min(1, max(0, historyProgress * 1.15))))
                    .clipped()
                    .allowsHitTesting(historyProgress > 0.5)
            }
        }
        .padding(.horizontal, 16)
        .padding(.top, isActiveNav ? 12 : 2)
        .padding(.bottom, NavilLayout.tabBarClearance)
        .background {
            UnevenRoundedRectangle(
                topLeadingRadius: NavilRadius.sheet,
                bottomLeadingRadius: 0,
                bottomTrailingRadius: 0,
                topTrailingRadius: NavilRadius.sheet,
                style: .continuous
            )
            .fill(palette.surface)
            .ignoresSafeArea(edges: .bottom)
        }
        .shadow(color: Color.black.opacity(palette.isDark ? 0.40 : 0.10), radius: 14, x: 0, y: -4)
        .simultaneousGesture(
            DragGesture(minimumDistance: 12)
                .onChanged { value in
                    guard !isActiveNav else { return }
                    let dy = value.translation.height
                    let dx = value.translation.width
                    guard abs(dy) > abs(dx) else { return }
                    let start = historyDragStart ?? historyProgress
                    if historyDragStart == nil {
                        historyDragStart = start
                    }
                    let next = min(1, max(0, start + (-dy / Self.historyExpandedHeight)))
                    historyProgress = next
                }
                .onEnded { value in
                    guard !isActiveNav else {
                        historyDragStart = nil
                        return
                    }
                    let start = historyDragStart ?? historyProgress
                    historyDragStart = nil
                    let predicted = start + (-value.predictedEndTranslation.height / Self.historyExpandedHeight)
                    setHistoryExpanded(predicted >= 0.45)
                }
        )
    }

    private func setHistoryExpanded(_ expanded: Bool) {
        withAnimation(.interactiveSpring(response: 0.32, dampingFraction: 0.88)) {
            historyProgress = expanded ? 1 : 0
        }
    }

    private var inlineTripHistorySection: some View {
        VStack(alignment: .leading, spacing: 10) {
            NavilHairline(palette: palette)
                .padding(.top, 4)

            HStack {
                Text("Trip History")
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(palette.ink)
                Spacer()
                Button {
                    setHistoryExpanded(false)
                } label: {
                    Image(systemName: "chevron.down")
                        .font(.caption.weight(.bold))
                        .foregroundStyle(palette.muted)
                        .frame(width: 28, height: 28)
                        .background(palette.surfaceMuted, in: Circle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Collapse trip history")
            }

            if navEngine.tripHistory.trips.isEmpty {
                VStack(spacing: 4) {
                    Text("No saved trips yet")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(palette.ink)
                    Text("Tap Record to save a ride.")
                        .font(.caption)
                        .foregroundStyle(palette.muted)
                }
                .frame(maxWidth: .infinity)
                .padding(.vertical, 20)
                .background(
                    palette.surfaceMuted,
                    in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                )
            } else {
                ScrollView(showsIndicators: false) {
                    VStack(spacing: 8) {
                        ForEach(navEngine.tripHistory.trips) { trip in
                            Button {
                                selectedTrip = trip
                            } label: {
                                VStack(alignment: .leading, spacing: 4) {
                                    HStack(spacing: 8) {
                                        Text(trip.title)
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundStyle(palette.ink)
                                            .lineLimit(1)
                                        Spacer()
                                        Text(trip.modeLabel)
                                            .font(.caption2.weight(.semibold))
                                            .padding(.horizontal, 8)
                                            .padding(.vertical, 3)
                                            .background(palette.primarySoft, in: Capsule())
                                            .foregroundStyle(palette.primary)
                                    }
                                    HStack(spacing: 10) {
                                        Text(String(format: "%.1f km", trip.distanceMeters / 1000.0))
                                        Text(TripHistoryStore.formatCompactDuration(trip.durationSeconds))
                                        Text(String(format: "%.1f km/h", trip.avgSpeedKmh))
                                    }
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(palette.muted)
                                }
                                .padding(12)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(
                                    palette.surfaceMuted,
                                    in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                                )
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
                .frame(maxHeight: 260)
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

    private var routeOptionsBar: some View {
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                Button {
                    if !bleManager.isAuthenticated {
                        bleManager.connectDirectly()
                    }
                } label: {
                    HStack(spacing: 5) {
                        Circle()
                            .fill(bleManager.isAuthenticated ? palette.success : palette.muted)
                            .frame(width: 7, height: 7)
                        Text(bleManager.isAuthenticated ? "Band connected" : "Band offline")
                    }
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 12)
                    .frame(height: 34)
                    .foregroundStyle(bleManager.isAuthenticated ? palette.success : palette.ink)
                    .background(bleManager.isAuthenticated ? palette.successSoft : palette.surface, in: Capsule())
                    .overlay(
                        Capsule()
                            .stroke(bleManager.isAuthenticated ? palette.success.opacity(0.28) : palette.border, lineWidth: 1)
                    )
                    .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 5, x: 0, y: 2)
                }
                .buttonStyle(.plain)
                .accessibilityLabel(bleManager.isAuthenticated ? "Band connected" : "Connect band")

                Spacer(minLength: 8)

                Button {
                    navEngine.setNorthUpLocked(!navEngine.northUpLocked)
                    Task { await refreshBandFrame() }
                } label: {
                    Label(
                        navEngine.northUpLocked ? "North-up" : "Heading-up",
                        systemImage: navEngine.northUpLocked ? "safari" : "location.north.line.fill"
                    )
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 12)
                    .frame(height: 34)
                    .foregroundStyle(navEngine.northUpLocked ? palette.ink : palette.onPrimary)
                    .background(navEngine.northUpLocked ? palette.surface : palette.primary, in: Capsule())
                    .overlay {
                        if navEngine.northUpLocked {
                            Capsule()
                                .stroke(palette.border, lineWidth: 1)
                        }
                    }
                    .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 5, x: 0, y: 2)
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
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 12)
                        .frame(height: 34)
                        .foregroundStyle(navEngine.avoidTolls ? palette.onPrimary : palette.ink)
                        .background(navEngine.avoidTolls ? palette.primary : palette.surface, in: Capsule())
                        .overlay {
                            if !navEngine.avoidTolls {
                                Capsule()
                                    .stroke(palette.border, lineWidth: 1)
                            }
                        }
                        .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 5, x: 0, y: 2)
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
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .lineLimit(1)
                        .padding(.horizontal, 12)
                        .frame(height: 34)
                        .foregroundStyle(palette.onTurnBanner)
                        .background(palette.turnBannerBg, in: Capsule())
                        .shadow(color: Color.black.opacity(0.24), radius: 6, x: 0, y: 2)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 2)

            if navEngine.isSearching {
                HStack(spacing: 8) {
                    ProgressView()
                        .controlSize(.small)
                        .tint(palette.primary)
                    Text("Loading location...")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(palette.ink)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 8)
                .background(palette.surface, in: Capsule())
                .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 5, x: 0, y: 2)
            }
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
        guard let loc = (navEngine.predictedLocation ?? navEngine.userLocation)?.coordinate else { return }
        isRenderingFrame = true
        defer { isRenderingFrame = false }

        let jpeg = await MapFrameRenderer.renderDarkSegmentMap(
            center: loc,
            headingDegrees: navEngine.headingDegrees,
            route: navEngine.activeRoute,
            orientation: bandOrientation
        )
        bandFrameData = jpeg
        bandFrameImage = jpeg.flatMap { UIImage(data: $0) }
        bandFrameBytes = jpeg?.count ?? 0
    }

    @ViewBuilder
    private var myRoutesLayerPills: some View {
        layerChip(
            title: trafficChipTitle,
            systemImage: "car.fill",
            isActive: showTrafficLayer,
            activeBg: palette.primary,
            activeFg: palette.onPrimary
        ) {
            showTrafficLayer.toggle()
        }

        let weatherSeverity = (routeWeather?.summary?.overallSeverity ?? "").lowercased()
        let weatherActiveBg: Color = switch weatherSeverity {
        case "severe": palette.danger
        case "rain": palette.warning
        default: palette.primary
        }
        let weatherActiveFg: Color = (weatherSeverity == "severe" || weatherSeverity == "rain") ? .white : palette.onPrimary

        layerChip(
            title: weatherChipTitle,
            systemImage: "cloud.sun.fill",
            isActive: showWeatherLayer,
            activeBg: weatherActiveBg,
            activeFg: weatherActiveFg
        ) {
            showWeatherLayer.toggle()
        }

        layerChip(
            title: nearbyAlertFloodCount > 0 ? "Flood (\(nearbyAlertFloodCount))" : "Flood",
            systemImage: "drop.fill",
            isActive: showFloodLayer,
            activeBg: nearbyAlertFloodCount > 0 ? palette.danger : palette.primary,
            activeFg: nearbyAlertFloodCount > 0 ? .white : palette.onPrimary
        ) {
            if showFloodLayer && !floodStations.isEmpty {
                selectedFloodStation = nil
                showFloodSheet = true
            } else {
                showFloodLayer.toggle()
            }
        }
        .contextMenu {
            Button(showFloodLayer ? "Hide Flood" : "Show Flood") {
                showFloodLayer.toggle()
            }
            if !floodStations.isEmpty {
                Button("View Flood & Water Levels") {
                    selectedFloodStation = nil
                    showFloodSheet = true
                }
            }
        }

        layerChip(
            title: "CCTV",
            systemImage: "video.fill",
            isActive: showCctvLayer,
            activeBg: palette.primary,
            activeFg: palette.onPrimary
        ) {
            showCctvLayer.toggle()
        }
    }

    private var trafficChipTitle: String {
        guard showTrafficLayer,
              let route = navEngine.activeRoute,
              route.hasLiveTraffic,
              let typical = route.typicalDurationSeconds,
              typical > 0 else {
            return "Traffic"
        }
        let deltaMinutes = Int(((route.totalDurationSeconds - typical) / 60.0).rounded())
        if deltaMinutes > 0 { return "Traffic +\(deltaMinutes)m" }
        return "Traffic"
    }

    private var weatherChipTitle: String {
        if showWeatherLayer, let temp = routeWeather?.checkpoints.last?.displayTemperature {
            return "Weather \(Int(temp.rounded()))°"
        }
        return "Weather"
    }

    private func layerChip(
        title: String,
        systemImage: String,
        isActive: Bool,
        activeBg: Color,
        activeFg: Color,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack(spacing: 6) {
                Image(systemName: systemImage)
                    .font(.caption.weight(.semibold))
                Text(title)
                    .font(.caption.weight(.semibold))
                    .lineLimit(1)
            }
            .padding(.horizontal, 14)
            .frame(height: 40)
            .foregroundStyle(isActive ? activeFg : palette.ink)
            .background(isActive ? activeBg : palette.surface, in: Capsule())
            .overlay {
                if !isActive {
                    Capsule()
                        .stroke(palette.border, lineWidth: 1)
                }
            }
            .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 6, x: 0, y: 2)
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
                        NavilSectionHeader(title: "Near Route (< 1 km)", palette: palette)
                        ForEach(nearbyStations) { item in
                            stationCard(item.station, distanceMeters: item.distanceMeters)
                        }
                    }

                    NavilSectionHeader(title: "Greater Bandung Stations", palette: palette)
                    if otherStations.isEmpty && nearbyStations.isEmpty {
                        Text("No water level data yet.")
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
            .navigationTitle("Flood & Water Levels")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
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
                Text(MyRoutesClient.floodStatusLabel(station.status))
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
                    Text("\(Int(distanceMeters.rounded())) m from route")
                        .font(.caption2.weight(.medium).monospacedDigit())
                        .foregroundStyle(palette.muted)
                }
            }

            if let river = station.river, !river.isEmpty {
                Text("River \(river) · \(station.area ?? "-")")
                    .font(.caption)
                    .foregroundStyle(palette.muted)
            }

            if let thresholds = station.thresholds, !thresholds.isEmpty {
                HStack(spacing: 8) {
                    ForEach(Array(thresholds.enumerated()), id: \.offset) { _, threshold in
                        Text("\(MyRoutesClient.thresholdLabel(threshold.label)): \(Int(threshold.cm.rounded()))")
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
                                ProgressView("Loading stream...")
                                    .tint(palette.teal)
                            }
                        } else {
                            AsyncImage(url: proxyUrl) { phase in
                                switch phase {
                                case .empty:
                                    ProgressView("Loading image...")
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
                        Text(MyRoutesClient.cameraAngleLabel(angle))
                            .font(.caption)
                            .foregroundStyle(palette.muted)
                    }
                    if let owner = camera.owner, !owner.isEmpty {
                        Text("Source: \(owner)")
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

                    Button("Retry") {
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
                    Button("Close") { dismiss() }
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
            Text("Stream unavailable")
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
    let orientation: String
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

                Text(
                    (byteCount > 0
                        ? String(format: "JPEG size: %.1f KB", Double(byteCount) / 1024.0)
                        : "JPEG size: -")
                        + " · \(BandOrientation.shortLabel(orientation))"
                )
                .font(.caption.monospacedDigit())
                .foregroundStyle(palette.muted)

                HStack(spacing: 10) {
                    Button(action: onRefresh) {
                        Text("Refresh")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

                    Button(action: onSend) {
                        Text("Send HUD")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

                    Button(action: onSendMap) {
                        Text("Send Map")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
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
        HStack(spacing: 8) {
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
                .font(.caption.weight(.semibold))
                .padding(.horizontal, 14)
                .frame(height: 40)
                .foregroundStyle(palette.ink)
                .background(palette.surface, in: Capsule())
                .overlay(
                    Capsule()
                        .stroke(palette.border, lineWidth: 1)
                )
                .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 6, x: 0, y: 2)
            }
            .buttonStyle(.plain)

            Button {
                onHint(nil)
                onShowRecents()
            } label: {
                Label("Recent", systemImage: "clock.arrow.circlepath")
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 14)
                    .frame(height: 40)
                    .foregroundStyle(palette.ink)
                    .background(palette.surface, in: Capsule())
                    .overlay(
                        Capsule()
                            .stroke(palette.border, lineWidth: 1)
                    )
                    .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 6, x: 0, y: 2)
            }
            .buttonStyle(.plain)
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
                .font(.caption.weight(.semibold))
                .padding(.horizontal, 14)
                .frame(height: 40)
                .foregroundStyle(saved != nil ? palette.primary : palette.ink)
                .background(saved != nil ? palette.primarySoft : palette.surface, in: Capsule())
                .overlay(
                    Capsule()
                        .stroke(saved != nil ? palette.primary.opacity(0.28) : palette.border, lineWidth: 1)
                )
                .shadow(color: Color.black.opacity(palette.isDark ? 0.30 : 0.08), radius: 6, x: 0, y: 2)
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

private struct SharedPlacePinView: View {
    let color: Color

    var body: some View {
        ZStack(alignment: .bottom) {
            Ellipse()
                .fill(Color.black.opacity(0.18))
                .frame(width: 14, height: 5)
                .offset(y: 1)

            ZStack(alignment: .top) {
                TeardropPinShape()
                    .fill(color)
                    .overlay(
                        TeardropPinShape()
                            .stroke(Color.white, lineWidth: 2.4)
                    )
                    .frame(width: 28, height: 38)
                    .shadow(color: .black.opacity(0.18), radius: 3, x: 0, y: 2)

                Circle()
                    .fill(Color.white)
                    .frame(width: 10, height: 10)
                    .offset(y: 9)
            }
            .padding(.bottom, 2)
        }
        .frame(width: 34, height: 42)
    }
}

private struct TeardropPinShape: Shape {
    func path(in rect: CGRect) -> Path {
        let w = rect.width
        let h = rect.height
        let cx = rect.midX
        let r = w / 2
        var path = Path()
        path.move(to: CGPoint(x: cx, y: h))
        path.addCurve(
            to: CGPoint(x: rect.minX, y: r),
            control1: CGPoint(x: cx - w * 0.28, y: h * 0.72),
            control2: CGPoint(x: rect.minX, y: r + h * 0.16)
        )
        path.addArc(
            center: CGPoint(x: cx, y: r),
            radius: r,
            startAngle: .degrees(180),
            endAngle: .degrees(0),
            clockwise: false
        )
        path.addCurve(
            to: CGPoint(x: cx, y: h),
            control1: CGPoint(x: rect.maxX, y: r + h * 0.16),
            control2: CGPoint(x: cx + w * 0.28, y: h * 0.72)
        )
        path.closeSubpath()
        return path
    }
}
