import SwiftUI

struct BandHomeTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager
    let onOpenTab: (NavilTab) -> Void

    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @AppStorage("hud_without_route") private var hudWithoutRoute: Bool = false
    @AppStorage("auto_screen_off") private var autoScreenOff: Bool = true
    @AppStorage("band_orientation") private var bandOrientation: String = "portrait"
    @State private var showHowToConnect: Bool = false

    private var palette: NavilPalette { NavilPalette(isDark: appDarkMode) }
    private var pageBg: Color { palette.pageBg }
    private var surface: Color { palette.surface }
    private var surfaceMuted: Color { palette.surfaceMuted }
    private var border: Color { palette.border }
    private var ink: Color { palette.ink }
    private var onInk: Color { palette.onInk }
    private var muted: Color { palette.muted }
    private var teal: Color { palette.teal }
    private var tealSoft: Color { palette.tealSoft }
    private let bandBg = NavilPalette.bandBg
    private let bandCard = NavilPalette.bandCard
    private let bandMint = NavilPalette.bandMint

    var body: some View {
        GeometryReader { geo in
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    Image(systemName: "location.north.fill")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(onInk)
                        .frame(width: 28, height: 28)
                        .background(ink, in: RoundedRectangle(cornerRadius: 8))

                    Text("Navil")
                        .font(.title3.bold())
                        .foregroundStyle(ink)

                    Spacer()

                    Text(bleManager.isAuthenticated ? "Connected" : "Disconnected")
                        .font(.caption2.bold())
                        .foregroundStyle(bleManager.isAuthenticated ? teal : muted)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 14))
                        .overlay(
                            RoundedRectangle(cornerRadius: 14)
                                .stroke(border, lineWidth: 1)
                        )
                }

                HStack(alignment: .center, spacing: 12) {
                    VStack(alignment: .leading, spacing: 1) {
                        Text(bleManager.connectedDeviceName ?? bleManager.pairingInfo?.deviceName ?? "Xiaomi Smart Band 9")
                            .font(.subheadline.bold())
                            .foregroundStyle(ink)

                        Text(deviceSubtitle)
                            .font(.caption)
                            .foregroundStyle(muted)
                            .lineLimit(1)
                    }

                    Spacer()

                    Button {
                        if bleManager.isAuthenticated {
                            bleManager.disconnect()
                        } else if bleManager.pairingInfo != nil {
                            bleManager.connectDirectly()
                        } else {
                            onOpenTab(.settings)
                        }
                    } label: {
                        Text(bleManager.isAuthenticated ? "Disconnect" : "Connect")
                            .font(.caption.bold())
                            .foregroundStyle(bleManager.isAuthenticated ? ink : .white)
                            .padding(.horizontal, 18)
                            .frame(height: 36)
                            .background(bleManager.isAuthenticated ? surfaceMuted : teal, in: Capsule())
                    }
                }

                VStack(spacing: 0) {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 1) {
                            Text("HUD without route")
                                .font(.caption.bold())
                                .foregroundStyle(ink)
                            Text("Speed & heading without active route")
                                .font(.caption2)
                                .foregroundStyle(muted)
                        }
                        Spacer()
                        Toggle("", isOn: $hudWithoutRoute)
                            .labelsHidden()
                            .tint(teal)
                    }
                    .padding(.vertical, 8)

                    Divider()

                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 1) {
                            Text("Auto screen-off")
                                .font(.caption.bold())
                                .foregroundStyle(ink)
                            Text("Sleep on straight roads, wake <= 120 m before turns")
                                .font(.caption2)
                                .foregroundStyle(muted)
                        }
                        Spacer()
                        Toggle("", isOn: $autoScreenOff)
                            .labelsHidden()
                            .tint(teal)
                    }
                    .padding(.vertical, 8)

                    Divider()

                    HStack(spacing: 8) {
                        Text("Band orientation")
                            .font(.caption.bold())
                            .foregroundStyle(ink)
                        Spacer()
                        orientPill(label: "Portrait", value: "portrait")
                        orientPill(label: "Landscape", value: "landscape")
                    }
                    .padding(.vertical, 8)

                    Divider()

                    Button {
                        bleManager.launchBandApp()
                    } label: {
                        Text("Open Navil on band")
                            .font(.caption.bold())
                            .frame(maxWidth: .infinity)
                    }
                    .tint(teal)
                    .disabled(!bleManager.isAuthenticated)
                    .padding(.vertical, 12)
                }
                .padding(.horizontal, 14)
                .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 16))
                .overlay(
                    RoundedRectangle(cornerRadius: 16)
                        .stroke(border, lineWidth: 1)
                )

                HStack(alignment: .top, spacing: 10) {
                    bandPreview
                        .frame(width: 132, height: 312)

                    VStack(spacing: 8) {
                        HStack(spacing: 8) {
                            tileCard(
                                icon: "bolt.horizontal.circle",
                                iconTint: ink,
                                iconBg: border,
                                label: "Status",
                                value: bleManager.isAuthenticated ? "Active" : "-"
                            )

                            Button {
                                onOpenTab(.navigation)
                            } label: {
                                tileCard(
                                    icon: "map",
                                    iconTint: teal,
                                    iconBg: tealSoft,
                                    label: "Display",
                                    value: "192x490"
                                )
                            }
                            .buttonStyle(.plain)
                        }

                        HStack(spacing: 8) {
                            tileCard(
                                icon: "battery.75percent",
                                iconTint: teal,
                                iconBg: tealSoft,
                                label: "Battery",
                                value: bleManager.isAuthenticated ? bleManager.batteryPercent.map { "\($0)%" } ?? "-" : "-"
                            )

                            tileCard(
                                icon: "info.circle",
                                iconTint: ink,
                                iconBg: border,
                                label: "Firmware",
                                value: bleManager.isAuthenticated ? bleManager.firmwareVersion ?? "-" : "-"
                            )
                        }
                    }
                    .frame(height: 312)
                }

                HStack(spacing: 8) {
                    Button {
                        if bleManager.isAuthenticated {
                            Task { await bleManager.installBundledRpk() }
                        } else {
                            onOpenTab(.settings)
                        }
                    } label: {
                        actionButton(
                            icon: "arrow.up.to.line",
                            tint: teal,
                            title: bleManager.isInstallingRpk ? "Installing RPK..." : "Install / Update RPK"
                        )
                    }
                    .buttonStyle(.plain)
                    .disabled(bleManager.isInstallingRpk)

                    Button {
                        showHowToConnect = true
                    } label: {
                        actionButton(
                            icon: "questionmark.circle",
                            tint: ink,
                            title: "How to connect"
                        )
                    }
                    .buttonStyle(.plain)
                }

                    VStack(alignment: .leading, spacing: 4) {
                        Text("Recent activity")
                            .font(.caption.bold())
                            .foregroundStyle(ink)

                        if bleManager.logs.isEmpty {
                            Text("No activity yet.")
                                .font(.caption2.monospaced())
                                .foregroundStyle(muted)
                        } else {
                            ForEach(bleManager.logs.prefix(60), id: \.self) { line in
                                Text(line)
                                    .font(.caption2.monospaced())
                                    .foregroundStyle(muted)
                                    .lineLimit(1)
                            }
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: 120, maxHeight: .infinity, alignment: .topLeading)
                    .padding(12)
                    .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 16))
                    .overlay(
                        RoundedRectangle(cornerRadius: 16)
                            .stroke(border, lineWidth: 1)
                    )
                }
                .padding(14)
                .frame(minHeight: geo.size.height, alignment: .top)
            }
        }
        .background(pageBg)
        .alert("How to use on iOS", isPresented: $showHowToConnect) {
            Button("Close", role: .cancel) {}
        } message: {
            Text(
                "1. Paste your 32-hex authKey in Settings once.\n" +
                    "2. Tap Connect here.\n" +
                    "3. Search a place or paste a Google Maps link in Navigate.\n" +
                    "4. Tap Install / Update RPK to install the bundled Navil RPK."
            )
        }
    }

    private var bandPreview: some View {
        let isLandscape = bandOrientation == "landscape"
        let speed = navEngine.speedKmh
        let dist = navEngine.currentStep?.formattedDistance ?? "-- m"
        let arrowIcon = navEngine.currentStep?.maneuver.systemImageName ?? "arrow.up"
        let status = navEngine.isNavigating
            ? HudFormatter.formatStatus(
                etaSeconds: navEngine.etaSeconds,
                remainingMeters: navEngine.remainingDistanceMeters,
                isOffRoute: navEngine.isOffRoute,
                offRouteMeters: navEngine.offRouteMeters
            )
            : (bleManager.isAuthenticated ? "Connected" : "Standby")
        let statusLine = status.isEmpty ? "Live" : status
        let statusColor = (navEngine.isNavigating && navEngine.isOffRoute)
            ? Color(red: 0xF8 / 255, green: 0x71 / 255, blue: 0x71 / 255)
            : bandMint

        // Same rule as the band: idle screen unless a route or free ride is streaming.
        let isStandby = !navEngine.isNavigating && !(hudWithoutRoute && bleManager.isAuthenticated)

        return ZStack {
            RoundedRectangle(cornerRadius: 46)
                .fill(bandBg)
                .overlay(
                    RoundedRectangle(cornerRadius: 46)
                        .stroke(Color(white: 0.16), lineWidth: 3)
                )

            if isStandby {
                VStack(spacing: 8) {
                    Image(systemName: "location.north.fill")
                        .font(.system(size: 24, weight: .bold))
                        .foregroundStyle(.white)
                        .frame(width: 52, height: 52)
                        .background(bandCard, in: Circle())
                    Text(currentClock)
                        .font(.system(size: 34, weight: .bold))
                        .foregroundStyle(.white)
                    Text("Navil")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(Color(white: 0.9))
                    Text("Ready to navigate")
                        .font(.system(size: 9))
                        .foregroundStyle(Color(white: 0.65))
                    Text(bleManager.isAuthenticated ? "Connected" : "Standby")
                        .font(.system(size: 9))
                        .foregroundStyle(bandMint)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(bandCard, in: Capsule())
                }
            } else if !isLandscape {
                ZStack(alignment: .top) {
                    if let mapImg = bleManager.latestDarkMapImage {
                        Image(uiImage: mapImg)
                            .resizable()
                            .scaledToFill()
                            .frame(width: 122, height: 205)
                            .clipped()
                    }

                    VStack(spacing: 0) {
                        Text(currentClock)
                            .font(.system(size: 10, weight: .bold))
                            .foregroundStyle(Color(white: 0.9))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 4)
                            .background(bandBg.opacity(0.84), in: Capsule())
                            .padding(.top, 14)

                        Spacer()

                        Image(systemName: arrowIcon)
                            .font(.system(size: 46, weight: .bold))
                            .foregroundStyle(.white)

                        Spacer()

                        HStack(alignment: .lastTextBaseline, spacing: 5) {
                            Text("\(speed)")
                                .font(.system(size: 20, weight: .bold))
                                .foregroundStyle(.white)
                            Text("km/h")
                                .font(.system(size: 11, weight: .bold))
                                .foregroundStyle(Color(red: 0xCC / 255, green: 0xFB / 255, blue: 0xF1 / 255))
                        }
                        .padding(.horizontal, 16)
                        .padding(.vertical, 8)
                        .background(teal.opacity(0.94), in: Capsule())
                        .padding(.bottom, 12)

                        VStack(spacing: 6) {
                            if navEngine.isNavigating && navEngine.turnProgress >= 0 {
                                GeometryReader { bar in
                                    ZStack(alignment: .leading) {
                                        Capsule()
                                            .fill(Color(white: 0.16))
                                        Capsule()
                                            .fill(navEngine.isOffRoute ? Color.red : teal)
                                            .frame(width: max(6, bar.size.width * CGFloat(navEngine.turnProgress) / 100.0))
                                    }
                                }
                                .frame(height: 3)
                                .padding(.horizontal, 14)
                            }
                            Text(dist)
                                .font(.system(size: 24, weight: .bold))
                                .foregroundStyle(.white)
                            Text(statusLine)
                                .font(.system(size: 9))
                                .foregroundStyle(statusColor)
                                .lineLimit(1)
                        }
                        .frame(maxWidth: .infinity)
                        .frame(height: 104)
                        .background(bandCard, in: RoundedRectangle(cornerRadius: 24))
                    }
                }
                .padding(5)
                .clipShape(RoundedRectangle(cornerRadius: 42))
            } else {
                ZStack(alignment: .top) {
                    if let mapImg = bleManager.latestDarkMapImage {
                        Image(uiImage: mapImg)
                            .resizable()
                            .scaledToFill()
                            .frame(width: 122, height: 132)
                            .clipped()
                    }

                    VStack(spacing: 8) {
                        Image(systemName: arrowIcon)
                            .font(.system(size: 40, weight: .bold))
                            .foregroundStyle(.white)
                            .rotationEffect(.degrees(90))
                            .frame(height: 112)

                        VStack(spacing: 6) {
                            Text(dist)
                                .font(.system(size: 20, weight: .bold))
                                .foregroundStyle(.white)
                            Text("\(speed) km/h")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(bandMint)
                            Text(currentClock)
                                .font(.system(size: 10))
                                .foregroundStyle(Color(white: 0.65))
                        }
                        .rotationEffect(.degrees(90))
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .background(bandCard, in: RoundedRectangle(cornerRadius: 24))
                    }
                }
                .padding(5)
                .clipShape(RoundedRectangle(cornerRadius: 42))
            }
        }
    }

    private func orientPill(label: String, value: String) -> some View {
        let active = bandOrientation == value
        return Button {
            bandOrientation = value
            // A vector packet takes the band out of standby, so only send one while streaming.
            if bleManager.isAuthenticated && (navEngine.isNavigating || hudWithoutRoute) {
                let statusText = navEngine.isNavigating
                    ? HudFormatter.formatStatus(
                        etaSeconds: navEngine.etaSeconds,
                        remainingMeters: navEngine.remainingDistanceMeters,
                        isOffRoute: navEngine.isOffRoute,
                        offRouteMeters: navEngine.offRouteMeters
                    )
                    : ""
                bleManager.sendNavVector(
                    speedKmh: navEngine.speedKmh,
                    distance: navEngine.currentStep?.formattedDistance ?? "-- m",
                    street: navEngine.currentStep?.streetName ?? "",
                    maneuver: navEngine.currentStep?.maneuver.velaKey ?? "STRAIGHT",
                    vibrate: false,
                    orientation: value,
                    statusText: statusText,
                    progress: navEngine.isNavigating ? navEngine.turnProgress : -1,
                    offRoute: navEngine.isOffRoute
                )
            }
        } label: {
            Text(label)
                .font(.caption2.bold())
                .foregroundStyle(active ? .white : ink)
                .padding(.horizontal, 12)
                .frame(height: 30)
                .background(active ? teal : surface, in: Capsule())
                .overlay(
                    Capsule()
                        .stroke(active ? Color.clear : border, lineWidth: 1)
                )
        }
        .buttonStyle(.plain)
    }

    private var currentClock: String {
        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        return df.string(from: Date())
    }

    private var deviceSubtitle: String {
        if bleManager.isAuthenticated, let mac = bleManager.pairingInfo?.macAddress {
            return "Connected · \(mac)"
        }
        if let mac = bleManager.pairingInfo?.macAddress {
            return "Saved · \(mac)"
        }
        return bleManager.connectionStatus
    }

    private func tileCard(
        icon: String,
        iconTint: Color,
        iconBg: Color,
        label: String,
        value: String
    ) -> some View {
        VStack(alignment: .leading) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(iconTint)
                .frame(width: 34, height: 34)
                .background(iconBg, in: Circle())

            Spacer()

            Text(label)
                .font(.caption)
                .foregroundStyle(muted)

            Text(value)
                .font(.headline)
                .foregroundStyle(ink)
                .lineLimit(1)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .padding(12)
        .background(surfaceMuted, in: RoundedRectangle(cornerRadius: 16))
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .stroke(border, lineWidth: 1)
        )
    }

    private func actionButton(icon: String, tint: Color, title: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(tint)

            Text(title)
                .font(.caption.bold())
                .foregroundStyle(tint)
                .lineLimit(1)
        }
        .frame(maxWidth: .infinity)
        .frame(height: 46)
        .background(surface, in: RoundedRectangle(cornerRadius: 14))
        .overlay(
            RoundedRectangle(cornerRadius: 14)
                .stroke(border, lineWidth: 1)
        )
    }
}
