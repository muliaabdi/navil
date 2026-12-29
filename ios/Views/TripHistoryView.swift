import SwiftUI

struct TripHistoryView: View {
    @ObservedObject var store: TripHistoryStore
    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @Environment(\.dismiss) private var dismiss

    private var palette: NavilPalette { NavilPalette(isDark: appDarkMode) }

    var body: some View {
        NavigationStack {
            Group {
                if store.trips.isEmpty {
                    VStack(spacing: 12) {
                        Image(systemName: "map")
                            .font(.system(size: 36, weight: .regular))
                            .foregroundStyle(palette.muted)
                            .accessibilityHidden(true)
                        Text("No recorded trips yet.")
                            .font(.headline)
                            .foregroundStyle(palette.ink)
                        Text("Tap Record on Navigate to save your first ride.")
                            .font(.subheadline)
                            .foregroundStyle(palette.muted)
                            .multilineTextAlignment(.center)
                    }
                    .padding(32)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(palette.pageBg)
                } else {
                    List {
                        ForEach(store.trips) { trip in
                            NavigationLink {
                                TripDetailView(trip: trip, store: store)
                            } label: {
                                tripRow(trip)
                            }
                            .listRowBackground(palette.surface)
                            .listRowSeparatorTint(palette.border)
                        }
                        .onDelete { offsets in
                            for index in offsets {
                                store.deleteTrip(tripId: store.trips[index].id)
                            }
                        }
                    }
                    .listStyle(.plain)
                    .scrollContentBackground(.hidden)
                    .background(palette.pageBg)
                }
            }
            .navigationTitle("Trip History")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                        .foregroundStyle(palette.teal)
                }
            }
        }
        .preferredColorScheme(appDarkMode ? .dark : .light)
    }

    private func tripRow(_ trip: TripRecord) -> some View {
        VStack(alignment: .leading, spacing: 6) {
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
                    .background(palette.tealSoft, in: Capsule())
                    .foregroundStyle(palette.teal)
            }
            HStack(spacing: 12) {
                Text(formatDistance(trip.distanceMeters))
                Text(TripHistoryStore.formatCompactDuration(trip.durationSeconds))
                Text(String(format: "%.1f km/h", trip.avgSpeedKmh))
                if trip.climbMeters > 0 {
                    Text("+\(trip.climbMeters) m")
                }
            }
            .font(.caption.monospacedDigit())
            .foregroundStyle(palette.muted)

            Text(formatDate(trip.startTimeMs))
                .font(.caption2)
                .foregroundStyle(palette.muted)
        }
        .padding(.vertical, 6)
    }

    private func formatDistance(_ meters: Double) -> String {
        if meters >= 1000 {
            return String(format: "%.2f km", meters / 1000.0)
        }
        return "\(Int(meters.rounded())) m"
    }

    private static let tripDateFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateStyle = .medium
        df.timeStyle = .short
        return df
    }()

    private func formatDate(_ ms: Int64) -> String {
        Self.tripDateFormatter.string(from: Date(timeIntervalSince1970: Double(ms) / 1000.0))
    }
}

struct TripDetailView: View {
    let trip: TripRecord
    @ObservedObject var store: TripHistoryStore
    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @State private var editedTitle: String
    @State private var showRenameAlert = false

    private var palette: NavilPalette { NavilPalette(isDark: appDarkMode) }

    init(trip: TripRecord, store: TripHistoryStore) {
        self.trip = trip
        self.store = store
        _editedTitle = State(initialValue: trip.title)
    }

    private var gpxShareURL: URL? {
        guard let gpx = TripRecorder.exportPointsToGpx(trip.points, title: trip.title) else { return nil }
        let safeName = trip.id.replacingOccurrences(of: "/", with: "_")
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("\(safeName).gpx")
        do {
            try gpx.write(to: url, atomically: true, encoding: .utf8)
            return url
        } catch {
            return nil
        }
    }

    var body: some View {
        let splits = TripHistoryStore.computeKmSplits(for: trip)
        let badges = TripHistoryStore.computeBadges(for: trip)

        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                summaryCard

                if !badges.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        NavilSectionHeader(title: "Highlights", palette: palette)
                        VStack(spacing: 0) {
                            ForEach(Array(badges.enumerated()), id: \.element.id) { index, badge in
                                NavilRow(palette: palette, showsDivider: index < badges.count - 1) {
                                    HStack(spacing: 12) {
                                        Image(systemName: symbolForBadge(badge.title))
                                            .font(.subheadline.weight(.semibold))
                                            .foregroundStyle(palette.teal)
                                            .frame(width: 32, height: 32)
                                            .background(palette.tealSoft, in: Circle())
                                            .accessibilityHidden(true)

                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(badge.title)
                                                .font(.caption)
                                                .foregroundStyle(palette.muted)
                                            Text(badge.value)
                                                .font(.subheadline.weight(.semibold).monospacedDigit())
                                                .foregroundStyle(palette.ink)
                                            Text(badge.subtitle)
                                                .font(.caption2)
                                                .foregroundStyle(palette.muted)
                                        }
                                        Spacer()
                                    }
                                }
                            }
                        }
                        .padding(.horizontal, 16)
                        .navilCard(palette: palette)
                    }
                }

                if !splits.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        NavilSectionHeader(title: "Kilometer Splits", palette: palette)
                        VStack(spacing: 0) {
                            ForEach(Array(splits.enumerated()), id: \.element.id) { index, split in
                                NavilRow(palette: palette, showsDivider: index < splits.count - 1) {
                                    HStack {
                                        Text("KM \(split.kmIndex)")
                                            .font(.caption.weight(.semibold).monospacedDigit())
                                            .foregroundStyle(palette.ink)
                                            .frame(width: 48, alignment: .leading)
                                        Text(String(format: "%.2f km", split.distanceMeters / 1000.0))
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(palette.muted)
                                        Spacer()
                                        Text(TripHistoryStore.formatCompactDuration(split.durationSeconds))
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(palette.muted)
                                        Text(String(format: "%.1f km/h", split.avgSpeedKmh))
                                            .font(.caption.weight(.semibold).monospacedDigit())
                                            .foregroundStyle(palette.ink)
                                            .frame(width: 68, alignment: .trailing)
                                        if split.climbMeters > 0 {
                                            Text("+\(split.climbMeters)m")
                                                .font(.caption2.monospacedDigit())
                                                .foregroundStyle(palette.warning)
                                                .frame(width: 44, alignment: .trailing)
                                        }
                                    }
                                }
                            }
                        }
                        .padding(.horizontal, 16)
                        .navilCard(palette: palette)
                    }
                }

                if let url = gpxShareURL {
                    ShareLink(item: url) {
                        Label("Export GPX 1.1", systemImage: "square.and.arrow.up")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilPrimaryButtonStyle(palette: palette))
                }
            }
            .padding(16)
        }
        .background(palette.pageBg)
        .navigationTitle(trip.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("Rename") {
                    editedTitle = trip.title
                    showRenameAlert = true
                }
                .foregroundStyle(palette.teal)
            }
        }
        .alert("Rename Trip", isPresented: $showRenameAlert) {
            TextField("Trip title", text: $editedTitle)
            Button("Save") {
                store.updateTitle(tripId: trip.id, newTitle: editedTitle)
            }
            Button("Cancel", role: .cancel) {}
        }
    }

    private var summaryCard: some View {
        let cols = [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)]
        return LazyVGrid(columns: cols, spacing: 12) {
            statCell(title: "Distance", value: String(format: "%.2f km", trip.distanceMeters / 1000.0))
            statCell(title: "Duration", value: TripHistoryStore.formatCompactDuration(trip.durationSeconds))
            statCell(title: "Avg Speed", value: String(format: "%.1f km/h", trip.avgSpeedKmh))
            statCell(title: "Max Speed", value: "\(trip.maxSpeedKmh) km/h")
            statCell(title: "Climb", value: "+\(trip.climbMeters) m")
            statCell(title: "Descent", value: "-\(trip.descentMeters) m")
        }
        .padding(16)
        .navilCard(palette: palette)
    }

    private func statCell(title: String, value: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title)
                .font(.caption)
                .foregroundStyle(palette.muted)
            Text(value)
                .font(.headline.monospacedDigit())
                .foregroundStyle(palette.ink)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func symbolForBadge(_ title: String) -> String {
        let lower = title.lowercased()
        if lower.contains("speed") || lower.contains("fast") { return "speedometer" }
        if lower.contains("climb") || lower.contains("elev") || lower.contains("hill") { return "mountain.2" }
        if lower.contains("dist") || lower.contains("long") { return "flag" }
        if lower.contains("time") || lower.contains("dur") { return "timer" }
        return "rosette"
    }
}
