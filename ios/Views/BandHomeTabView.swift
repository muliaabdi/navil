import SwiftUI

struct BandHomeTabView: View {
    @EnvironmentObject private var navEngine: NavigationEngine
    @EnvironmentObject private var bleManager: MiBandBLEManager
    let onOpenTab: (NavilTab) -> Void

    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @AppStorage("hud_without_route") private var hudWithoutRoute: Bool = false
    @AppStorage("auto_screen_off") private var autoScreenOff: Bool = false
    @AppStorage(VoiceGuidanceService.enabledKey) private var voiceGuidanceEnabled: Bool = false
    @AppStorage("arrows_only") private var arrowsOnly: Bool = false
    @AppStorage("directional_vibration") private var directionalVibration: Bool = true
    @AppStorage("call_sync_enabled") private var callSyncEnabled: Bool = false
    @AppStorage("imperial_units") private var imperialUnits: Bool = false
    @AppStorage("band_map_zoom") private var bandMapZoom: Int = NavilConstants.bandMapZoomDefault
    @AppStorage("speed_limit_kmh") private var speedLimitKmh: Int = 0
    @AppStorage(BandOrientation.storageKey) private var bandOrientation: String = BandOrientation.portrait
    @AppStorage(BandOrientation.landscapeHandKey) private var bandLandscapeHand: String = BandOrientation.handLeft
    @State private var showHowToConnect: Bool = false
    @State private var showActivityLog: Bool = false

    private var palette: NavilPalette { NavilPalette(isDark: appDarkMode) }
    private let bandBg = NavilPalette.bandBg
    private let bandCard = NavilPalette.bandCard
    private let bandMint = NavilPalette.bandMint

    private var isLandscapeMode: Bool {
        BandOrientation.isLandscape(bandOrientation)
    }

    private var activeLandscapeHand: String {
        BandOrientation.hand(forOrientation: bandOrientation, fallback: bandLandscapeHand)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                bandHeader

                heroCard

                actionStrip

                if hasRpkUpdate {
                    HStack(spacing: 8) {
                        Image(systemName: "arrow.triangle.2.circlepath.circle.fill")
                            .font(.subheadline)
                            .foregroundStyle(palette.warning)
                        Text(rpkUpdateNoticeText)
                            .font(.caption.weight(.medium))
                            .foregroundStyle(palette.ink)
                        Spacer(minLength: 0)
                    }
                    .padding(.horizontal, 14)
                    .padding(.vertical, 10)
                    .background(palette.warningSoft, in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous))
                }

                VStack(alignment: .leading, spacing: 6) {
                    NavilSectionHeader(title: "Navigation", palette: palette)
                    navigationSettingsCard
                }

                VStack(alignment: .leading, spacing: 6) {
                    NavilSectionHeader(title: "Alerts & Calls", palette: palette)
                    alertsSettingsCard
                }

                VStack(alignment: .leading, spacing: 6) {
                    NavilSectionHeader(title: "Appearance", palette: palette)
                    appearanceCard
                }

                activityLogCard
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, NavilLayout.tabBarClearance)
        }
        .background(palette.pageBg)
        .onAppear {
            if bandOrientation == BandOrientation.landscapeRight, bandLandscapeHand != BandOrientation.handRight {
                bandLandscapeHand = BandOrientation.handRight
            } else if bandOrientation == BandOrientation.landscapeLeft, bandLandscapeHand != BandOrientation.handLeft {
                bandLandscapeHand = BandOrientation.handLeft
            }
        }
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

    private var bandHeader: some View {
        HStack(spacing: 12) {
            Text("Navil")
                .font(.system(size: 28, weight: .bold))
                .foregroundStyle(palette.ink)

            Spacer()

            HStack(spacing: 6) {
                Circle()
                    .fill(bleManager.isAuthenticated ? palette.success : palette.muted)
                    .frame(width: 7, height: 7)
                Text(bleManager.isAuthenticated ? "Connected" : "Disconnected")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(bleManager.isAuthenticated ? palette.success : palette.muted)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 6)
            .background(
                bleManager.isAuthenticated ? palette.successSoft : palette.surfaceMuted,
                in: Capsule()
            )
        }
    }

    private var heroCard: some View {
        HStack(alignment: .center, spacing: 14) {
            bandPreview
                .frame(width: 104, height: 252)

            VStack(alignment: .leading, spacing: 0) {
                Text(bleManager.connectedDeviceName ?? bleManager.pairingInfo?.deviceName ?? "Xiaomi Smart Band 9")
                    .font(.subheadline.weight(.bold))
                    .foregroundStyle(palette.ink)
                    .lineLimit(1)

                Text(telemetryLine)
                    .font(.caption2.monospacedDigit())
                    .foregroundStyle(palette.muted)
                    .lineLimit(1)
                    .padding(.top, 1)

                // 2x2 Telemetry Grid
                HStack(spacing: 8) {
                    telemetryCell(
                        label: "Battery",
                        value: bleManager.isAuthenticated
                            ? bleManager.batteryPercent.map { "\($0)%" } ?? "-"
                            : "-"
                    )
                    telemetryCell(
                        label: "Firmware",
                        value: bleManager.isAuthenticated
                            ? bleManager.firmwareVersion ?? "-"
                            : "-"
                    )
                }
                .padding(.top, 10)

                HStack(spacing: 8) {
                    telemetryCell(
                        label: "Display",
                        value: BandOrientation.shortLabel(bandOrientation)
                    )
                    telemetryCell(
                        label: "RPK",
                        value: rpkShortVersionText,
                        valueColor: rpkVersionColor
                    )
                }
                .padding(.top, 8)

                Spacer(minLength: 8)

                Button {
                    bleManager.launchBandApp()
                } label: {
                    Text("Open on band")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
                .disabled(!bleManager.isAuthenticated)

                HStack(spacing: 4) {
                    orientModeSegment(label: "Portrait", isActive: !isLandscapeMode) {
                        applyOrientation(BandOrientation.portrait)
                    }
                    orientModeSegment(label: "Landscape", isActive: isLandscapeMode) {
                        applyOrientation(BandOrientation.value(forHand: activeLandscapeHand))
                    }
                }
                .padding(3)
                .background(palette.surfaceMuted, in: Capsule())
                .padding(.top, 6)

                if isLandscapeMode {
                    HStack(spacing: 4) {
                        wristSegment(label: "Left Wrist", hand: BandOrientation.handLeft)
                        wristSegment(label: "Right Wrist", hand: BandOrientation.handRight)
                    }
                    .padding(3)
                    .background(palette.surfaceMuted, in: Capsule())
                    .padding(.top, 5)
                }
            }
            .frame(maxWidth: .infinity, minHeight: 252, alignment: .top)
        }
        .padding(14)
        .navilCard(palette: palette)
    }

    private var actionStrip: some View {
        VStack(spacing: 4) {
            HStack(spacing: 8) {
                if bleManager.isAuthenticated {
                    Button {
                        bleManager.disconnect()
                    } label: {
                        Text("Disconnect")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                } else {
                    Button {
                        if bleManager.pairingInfo != nil {
                            bleManager.connectDirectly()
                        } else {
                            onOpenTab(.settings)
                        }
                    } label: {
                        Text("Connect")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
                }

                Button {
                    if bleManager.isAuthenticated {
                        Task { await bleManager.installBundledRpk() }
                    } else {
                        onOpenTab(.settings)
                    }
                } label: {
                    Text(rpkButtonLabel)
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                .disabled(bleManager.isInstallingRpk)
            }

            Button {
                showHowToConnect = true
            } label: {
                Text("How to connect")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(palette.muted)
                    .frame(minHeight: 22)
            }
            .buttonStyle(.plain)
        }
    }

    private var isBandAppInstalled: Bool {
        bleManager.appFingerprints[NavilConstants.bandPackage] != nil
    }

    private var hasRpkUpdate: Bool {
        isBandAppInstalled && bleManager.installedRpkVersionCode < NavilConstants.bundledRpkVersionCode
    }

    private var rpkShortVersionText: String {
        if !isBandAppInstalled { return "Missing" }
        if bleManager.installedRpkVersionCode >= NavilConstants.bundledRpkVersionCode {
            return "v\(bleManager.installedRpkVersionName ?? NavilConstants.bundledRpkVersionName)"
        }
        return "Update"
    }

    private var rpkVersionColor: Color {
        if hasRpkUpdate { return palette.warning }
        return isBandAppInstalled ? palette.primary : palette.muted
    }

    private var rpkButtonLabel: String {
        if bleManager.isInstallingRpk { return "Installing..." }
        return hasRpkUpdate ? "Update RPK" : "Install RPK"
    }

    private var rpkUpdateNoticeText: String {
        if let installed = bleManager.installedRpkVersionName, !installed.isEmpty {
            return "New RPK v\(NavilConstants.bundledRpkVersionName) available (installed v\(installed))."
        }
        return "New RPK v\(NavilConstants.bundledRpkVersionName) available. Tap Update RPK."
    }

    private func telemetryCell(
        label: String,
        value: String,
        valueColor: Color? = nil
    ) -> some View {
        VStack(alignment: .leading, spacing: 1) {
            Text(label)
                .font(.caption2)
                .foregroundStyle(palette.muted)
            Text(value)
                .font(.subheadline.weight(.bold).monospacedDigit())
                .foregroundStyle(valueColor ?? palette.ink)
                .lineLimit(1)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var navigationSettingsCard: some View {
        VStack(spacing: 0) {
            settingToggleRow(
                title: "HUD without route",
                subtitle: "Speed & heading without active route",
                isOn: $hudWithoutRoute
            )
            settingToggleRow(
                title: "Auto screen-off",
                subtitle: "Sleep on straight roads, wake <= 120 m before turns",
                isOn: $autoScreenOff
            )
            settingToggleRow(
                title: "Arrows only",
                subtitle: "Skip band map uploads to save battery",
                isOn: $arrowsOnly
            )
            settingToggleRow(
                title: "Voice guidance",
                subtitle: "Spoken turn and off-route alerts",
                isOn: $voiceGuidanceEnabled
            )

            NavilRow(palette: palette) {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("Band map zoom")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(palette.ink)
                        Text("Higher values show tighter street detail")
                            .font(.caption)
                            .foregroundStyle(palette.muted)
                    }
                    Spacer()
                    Picker("Zoom", selection: $bandMapZoom) {
                        Text("16").tag(16)
                        Text("17").tag(17)
                        Text("18").tag(18)
                    }
                    .pickerStyle(.segmented)
                    .frame(maxWidth: 132)
                }
            }

            NavilRow(palette: palette) {
                HStack(spacing: 12) {
                    Text("Speed units")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(palette.ink)
                    Spacer()
                    Toggle("Use mph", isOn: $imperialUnits)
                        .labelsHidden()
                        .tint(palette.primary)
                    Text(imperialUnits ? "mph" : "km/h")
                        .font(.caption.weight(.semibold).monospacedDigit())
                        .foregroundStyle(palette.muted)
                        .frame(width: 38, alignment: .trailing)
                }
            }

            NavilRow(palette: palette, showsDivider: false) {
                HStack(spacing: 12) {
                    Text("Speed limit alert")
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(palette.ink)
                    Spacer()
                    Menu {
                        Button("Off") { speedLimitKmh = 0 }
                        Button("40 km/h") { speedLimitKmh = 40 }
                        Button("60 km/h") { speedLimitKmh = 60 }
                        Button("80 km/h") { speedLimitKmh = 80 }
                        Button("100 km/h") { speedLimitKmh = 100 }
                    } label: {
                        HStack(spacing: 6) {
                            Text(speedLimitKmh > 0 ? "\(speedLimitKmh) km/h" : "Off")
                                .font(.subheadline.weight(.medium).monospacedDigit())
                                .foregroundStyle(palette.ink)
                            Image(systemName: "chevron.up.chevron.down")
                                .font(.caption2)
                                .foregroundStyle(palette.muted)
                        }
                        .padding(.horizontal, 12)
                        .frame(minHeight: 36)
                        .background(
                            palette.surfaceMuted,
                            in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                        )
                    }
                }
            }
        }
        .padding(.horizontal, 14)
        .navilCard(palette: palette)
    }

    private var alertsSettingsCard: some View {
        VStack(spacing: 0) {
            settingToggleRow(
                title: "Directional buzz",
                subtitle: "2x left, long right, 3x U-turn",
                isOn: $directionalVibration
            )

            NavilRow(palette: palette, showsDivider: false) {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Call alert sync")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(palette.ink)
                            Text("iOS sandboxing blocks reading 3rd-party call notifications automatically.")
                                .font(.caption)
                                .foregroundStyle(palette.muted)
                        }
                        Spacer()
                        Toggle("Call alert sync", isOn: $callSyncEnabled)
                            .labelsHidden()
                            .tint(palette.primary)
                    }

                    Button {
                        bleManager.sendCallAlert(state: "ringing", caller: "Test Caller", app: "Phone")
                        Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 2_500_000_000)
                            bleManager.sendCallAlert(state: "end", caller: "Test Caller", app: "Phone")
                        }
                    } label: {
                        Label("Test Call Alert", systemImage: "phone.arrow.down.left")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                    .disabled(!bleManager.isAuthenticated)
                }
            }
        }
        .padding(.horizontal, 14)
        .navilCard(palette: palette)
    }

    private var appearanceCard: some View {
        VStack(spacing: 0) {
            settingToggleRow(
                title: "Dark Mode",
                subtitle: "High-contrast dark interface for night rides",
                isOn: $appDarkMode,
                showsDivider: false
            )
        }
        .padding(.horizontal, 14)
        .navilCard(palette: palette)
    }

    private var activityLogCard: some View {
        DisclosureGroup(isExpanded: $showActivityLog) {
            VStack(alignment: .leading, spacing: 4) {
                if bleManager.logs.isEmpty {
                    Text("No activity yet.")
                        .font(.caption.monospaced())
                        .foregroundStyle(palette.muted)
                        .padding(.top, 8)
                } else {
                    ForEach(Array(bleManager.logs.prefix(60).enumerated()), id: \.offset) { _, line in
                        Text(line)
                            .font(.caption2.monospaced())
                            .foregroundStyle(palette.muted)
                            .lineLimit(2)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, 4)
        } label: {
            HStack {
                Text("Recent activity")
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(palette.ink)
                Spacer()
                Text("\(bleManager.logs.count)")
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(palette.muted)
            }
            .frame(minHeight: 32)
        }
        .tint(palette.muted)
        .padding(14)
        .navilCard(palette: palette)
    }

    private func settingToggleRow(
        title: String,
        subtitle: String,
        isOn: Binding<Bool>,
        showsDivider: Bool = true
    ) -> some View {
        NavilRow(palette: palette, showsDivider: showsDivider) {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(palette.ink)
                    Text(subtitle)
                        .font(.caption)
                        .foregroundStyle(palette.muted)
                }
                Spacer()
                Toggle(title, isOn: isOn)
                    .labelsHidden()
                    .tint(palette.primary)
            }
        }
    }

    private var bandPreview: some View {
        let isLandscape = isLandscapeMode
        let isRightWrist = BandOrientation.isLandscapeRight(bandOrientation)
        let rotDegrees: Double = isRightWrist ? -90 : 90
        let rawSpeed = navEngine.speedKmh
        let speed = imperialUnits ? Int((Double(rawSpeed) * 0.621371).rounded()) : rawSpeed
        let speedUnit = imperialUnits ? "mph" : "km/h"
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
        let previewBlue = Color(red: 0x3B / 255, green: 0x82 / 255, blue: 0xF6 / 255)
        let turnBlue = Color(red: 0x16 / 255, green: 0x68 / 255, blue: 0xF3 / 255)
        let previewGreen = Color(red: 0x22 / 255, green: 0xC5 / 255, blue: 0x5E / 255)
        let previewGreenSoft = Color(red: 0x10 / 255, green: 0x2E / 255, blue: 0x1C / 255)
        let statusColor = (navEngine.isNavigating && navEngine.isOffRoute)
            ? Color(red: 0xF8 / 255, green: 0x71 / 255, blue: 0x71 / 255)
            : previewBlue

        let isStandby = !navEngine.isNavigating && !(hudWithoutRoute && bleManager.isAuthenticated)

        return ZStack {
            RoundedRectangle(cornerRadius: 38, style: .continuous)
                .fill(bandBg)
                .overlay(
                    RoundedRectangle(cornerRadius: 38, style: .continuous)
                        .stroke(Color(white: 0.20), lineWidth: 2.5)
                )

            if isStandby {
                if !isLandscape {
                    VStack(spacing: 9) {
                        Image(systemName: "location.fill")
                            .font(.system(size: 22, weight: .bold))
                            .foregroundStyle(.white)
                            .frame(width: 48, height: 48)
                            .background(turnBlue, in: Circle())
                        Text("Navil")
                            .font(.system(size: 15, weight: .bold))
                            .foregroundStyle(.white)
                        Text("Ready to navigate")
                            .font(.system(size: 8.5))
                            .foregroundStyle(Color(white: 0.65))
                        Text(bleManager.isAuthenticated ? "Connected" : "Standby")
                            .font(.system(size: 8.5, weight: .semibold))
                            .foregroundStyle(bleManager.isAuthenticated ? previewGreen : previewBlue)
                            .padding(.horizontal, 9)
                            .padding(.vertical, 3.5)
                            .background(bleManager.isAuthenticated ? previewGreenSoft : bandCard, in: Capsule())
                    }
                } else {
                    ZStack {
                        HStack(spacing: 10) {
                            Image(systemName: "location.fill")
                                .font(.system(size: 18, weight: .bold))
                                .foregroundStyle(.white)
                                .frame(width: 40, height: 40)
                                .background(turnBlue, in: Circle())

                            VStack(alignment: .leading, spacing: 3) {
                                Text("Navil")
                                    .font(.system(size: 14, weight: .bold))
                                    .foregroundStyle(.white)
                                Text(isRightWrist ? "Right wrist · Ready" : "Left wrist · Ready")
                                    .font(.system(size: 8.5, weight: .medium))
                                    .foregroundStyle(Color(white: 0.68))
                                Text(bleManager.isAuthenticated ? "Connected" : "Standby")
                                    .font(.system(size: 8, weight: .semibold))
                                    .foregroundStyle(bleManager.isAuthenticated ? previewGreen : previewBlue)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 2.5)
                                    .background(bleManager.isAuthenticated ? previewGreenSoft : bandCard, in: Capsule())
                            }
                        }
                        .frame(width: 196, height: 78)
                        .rotationEffect(.degrees(rotDegrees))
                    }
                    .frame(width: 88, height: 232)
                    .clipped()
                }
            } else if !isLandscape {
                // Concept C: Tactile Bento Stack (3 rounded tiles on pure black)
                VStack(spacing: 4) {
                    // Tile 1: Electric blue turn header (#1668F3)
                    VStack(spacing: 2) {
                        Image(systemName: arrowIcon)
                            .font(.system(size: 22, weight: .bold))
                            .foregroundStyle(.white)
                        Text(dist)
                            .font(.system(size: 15, weight: .bold).monospacedDigit())
                            .foregroundStyle(.white)
                            .lineLimit(1)
                        if let street = navEngine.currentStep?.streetName, !street.isEmpty {
                            Text(street)
                                .font(.system(size: 7, weight: .medium))
                                .foregroundStyle(Color(red: 0xDB / 255, green: 0xEA / 255, blue: 0xFE / 255))
                                .lineLimit(1)
                                .padding(.horizontal, 6)
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(turnBlue, in: RoundedRectangle(cornerRadius: 15, style: .continuous))

                    // Tile 2: Dark square map tile (#0F141C)
                    ZStack {
                        Color(red: 0x0F / 255, green: 0x14 / 255, blue: 0x1C / 255)
                        if let mapImg = bleManager.latestDarkMapImage {
                            Image(uiImage: mapImg)
                                .resizable()
                                .scaledToFill()
                        }
                    }
                    .frame(width: 88, height: 88)
                    .clipShape(RoundedRectangle(cornerRadius: 15, style: .continuous))

                    // Tile 3: Graphite telemetry tile (#16181D)
                    VStack(spacing: 4) {
                        HStack(alignment: .lastTextBaseline) {
                            VStack(alignment: .leading, spacing: 0) {
                                Text("\(speed)")
                                    .font(.system(size: 14, weight: .bold).monospacedDigit())
                                    .foregroundStyle(.white)
                                Text(speedUnit)
                                    .font(.system(size: 6.5, weight: .medium))
                                    .foregroundStyle(Color(white: 0.65))
                            }
                            Spacer(minLength: 4)
                            Text(statusLine)
                                .font(.system(size: 6.5, weight: .semibold).monospacedDigit())
                                .foregroundStyle(statusColor)
                                .lineLimit(1)
                        }
                        .padding(.horizontal, 8)

                        GeometryReader { bar in
                            let pct = (navEngine.isNavigating && navEngine.turnProgress >= 0)
                                ? max(5, min(100, navEngine.turnProgress))
                                : 35
                            ZStack(alignment: .leading) {
                                Capsule()
                                    .fill(Color(white: 0.18))
                                Capsule()
                                    .fill(navEngine.isOffRoute ? palette.danger : previewBlue)
                                    .frame(width: max(5, bar.size.width * CGFloat(pct) / 100.0))
                            }
                        }
                        .frame(height: 3.5)
                        .padding(.horizontal, 8)
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(
                        Color(red: 0x16 / 255, green: 0x18 / 255, blue: 0x1D / 255),
                        in: RoundedRectangle(cornerRadius: 15, style: .continuous)
                    )
                }
                .padding(7)
                .background(Color.black)
                .clipShape(RoundedRectangle(cornerRadius: 34, style: .continuous))
            } else {
                landscapeBentoPreview(
                    isRightWrist: isRightWrist,
                    rotDegrees: rotDegrees,
                    arrowIcon: arrowIcon,
                    dist: dist,
                    speed: speed,
                    speedUnit: speedUnit,
                    statusLine: statusLine,
                    statusColor: statusColor,
                    turnBlue: turnBlue
                )
            }
        }
    }

    private func landscapeBentoPreview(
        isRightWrist: Bool,
        rotDegrees: Double,
        arrowIcon: String,
        dist: String,
        speed: Int,
        speedUnit: String,
        statusLine: String,
        statusColor: Color,
        turnBlue: Color
    ) -> some View {
        let turnTile = ZStack {
            VStack(spacing: 2) {
                Image(systemName: arrowIcon)
                    .font(.system(size: 18, weight: .bold))
                    .foregroundStyle(.white)
                Text(dist)
                    .font(.system(size: 12, weight: .bold).monospacedDigit())
                    .foregroundStyle(.white)
                    .lineLimit(1)
            }
            .frame(width: 64, height: 80)
            .rotationEffect(.degrees(rotDegrees))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(turnBlue, in: RoundedRectangle(cornerRadius: 15, style: .continuous))

        let mapTile = ZStack {
            Color(red: 0x0F / 255, green: 0x14 / 255, blue: 0x1C / 255)
            if let mapImg = bleManager.latestDarkMapImage {
                Image(uiImage: mapImg)
                    .resizable()
                    .scaledToFill()
            }
        }
        .frame(width: 88, height: 88)
        .clipShape(RoundedRectangle(cornerRadius: 15, style: .continuous))

        let speedTile = ZStack {
            VStack(spacing: 2) {
                HStack(alignment: .firstTextBaseline, spacing: 2) {
                    Text("\(speed)")
                        .font(.system(size: 14, weight: .bold).monospacedDigit())
                        .foregroundStyle(.white)
                    Text(speedUnit)
                        .font(.system(size: 6.5, weight: .medium))
                        .foregroundStyle(Color(white: 0.65))
                }
                Text(statusLine)
                    .font(.system(size: 6.5, weight: .semibold).monospacedDigit())
                    .foregroundStyle(statusColor)
                    .lineLimit(1)
            }
            .frame(width: 64, height: 80)
            .rotationEffect(.degrees(rotDegrees))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(
            Color(red: 0x16 / 255, green: 0x18 / 255, blue: 0x1D / 255),
            in: RoundedRectangle(cornerRadius: 15, style: .continuous)
        )

        return VStack(spacing: 4) {
            if isRightWrist {
                speedTile
                mapTile
                turnTile
            } else {
                turnTile
                mapTile
                speedTile
            }
        }
        .padding(7)
        .background(Color.black)
        .clipShape(RoundedRectangle(cornerRadius: 34, style: .continuous))
    }

    private func applyOrientation(_ newValue: String) {
        bandOrientation = newValue
        if newValue == BandOrientation.landscapeRight {
            bandLandscapeHand = BandOrientation.handRight
        } else if newValue == BandOrientation.landscapeLeft {
            bandLandscapeHand = BandOrientation.handLeft
        }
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
                orientation: newValue,
                statusText: statusText,
                progress: navEngine.isNavigating ? navEngine.turnProgress : -1,
                offRoute: navEngine.isOffRoute
            )
        }
    }

    private func orientModeSegment(label: String, isActive: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .font(.caption.weight(.semibold))
                .foregroundStyle(isActive ? palette.onPrimary : palette.ink)
                .frame(maxWidth: .infinity, minHeight: 32)
                .background(
                    isActive ? palette.primary : Color.clear,
                    in: Capsule()
                )
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(isActive ? .isSelected : [])
    }

    private func wristSegment(label: String, hand: String) -> some View {
        let active = activeLandscapeHand == hand
        return Button {
            bandLandscapeHand = hand
            applyOrientation(BandOrientation.value(forHand: hand))
        } label: {
            Text(label)
                .font(.caption2.weight(.semibold))
                .foregroundStyle(active ? palette.activeModePillFg : palette.muted)
                .frame(maxWidth: .infinity, minHeight: 28)
                .background(
                    active ? palette.activeModePillBg : Color.clear,
                    in: Capsule()
                )
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(active ? .isSelected : [])
    }

    private static let clockFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateFormat = "HH:mm"
        return df
    }()

    private var currentClock: String {
        Self.clockFormatter.string(from: Date())
    }

    private var telemetryLine: String {
        if bleManager.isAuthenticated {
            var parts: [String] = []
            if let bat = bleManager.batteryPercent {
                parts.append("\(bat)%")
            }
            if let fw = bleManager.firmwareVersion, !fw.isEmpty {
                parts.append("FW \(fw)")
            }
            if !parts.isEmpty {
                return parts.joined(separator: " · ")
            }
            if let mac = bleManager.pairingInfo?.macAddress {
                return mac
            }
            return "Ready"
        }
        if let mac = bleManager.pairingInfo?.macAddress {
            return "Saved · \(mac)"
        }
        return bleManager.connectionStatus
    }
}
