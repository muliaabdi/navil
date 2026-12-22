import SwiftUI
import MapKit

struct NavigationTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @State private var query: String = ""
    @State private var cameraPosition: MapCameraPosition = .userLocation(followsHeading: true, fallback: .automatic)
    @State private var bandFrameImage: UIImage?
    @State private var bandFrameBytes: Int = 0
    @State private var showBandPreview: Bool = false
    @State private var isRenderingFrame: Bool = false

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                // Search bar
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundStyle(.secondary)
                    TextField("Cari tujuan...", text: $query)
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
                                Text(item.name ?? "Tanpa nama")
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
            .navigationTitle("BandNav")
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $showBandPreview) {
                BandPreviewSheet(
                    image: bandFrameImage,
                    byteCount: bandFrameBytes,
                    isRendering: isRenderingFrame,
                    onRefresh: { Task { await refreshBandFrame() } },
                    onSend: {
                        if let img = bandFrameImage, let jpeg = img.jpegData(compressionQuality: 0.72) {
                            bleManager.sendNavigationFramePreview(jpeg)
                        }
                    }
                )
            }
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
                        ProgressView("Merender peta...")
                            .tint(.white)
                            .foregroundStyle(.white)
                    } else {
                        Text("GPS belum tersedia")
                            .font(.caption)
                            .foregroundStyle(.white.opacity(0.7))
                    }
                }

                Text(byteCount > 0 ? String(format: "Ukuran JPEG: %.1f KB", Double(byteCount) / 1024.0) : "Ukuran JPEG: -")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(.secondary)

                HStack(spacing: 12) {
                    Button("Refresh Frame", action: onRefresh)
                        .buttonStyle(.bordered)
                    Button("Kirim (Test)", action: onSend)
                        .buttonStyle(.borderedProminent)
                }
            }
            .padding()
        }
    }
}
