import SwiftUI

struct BandSetupTabView: View {
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @AppStorage("identify_as_android") private var identifyAsAndroid: Bool = false
    @State private var showFolderPicker: Bool = false
    @State private var keyError: String?
    @State private var manualKeyInput: String = ""
    @State private var showDiagnosticLog: Bool = false

    private var palette: NavilPalette { NavilPalette(isDark: appDarkMode) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 10) {
                HStack(alignment: .firstTextBaseline) {
                    Text("Settings")
                        .font(.system(size: 28, weight: .bold))
                        .foregroundStyle(palette.ink)
                    Spacer()
                    Text("Mi Band 9")
                        .font(.caption.weight(.medium))
                        .foregroundStyle(palette.muted)
                }

                VStack(alignment: .leading, spacing: 6) {
                    NavilSectionHeader(title: "Device Setup", palette: palette)
                    VStack(spacing: 10) {
                        stepAuthKeyCard
                        stepPairBandCard
                        stepInstallRpkCard
                    }
                }

                preferencesCard
                diagnosticLogCard
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, NavilLayout.tabBarClearance)
        }
        .background(palette.pageBg)
        .sheet(isPresented: $showFolderPicker) {
            FolderPickerView { result in
                switch result {
                case .success(let url):
                    keyError = nil
                    bleManager.applyMiFitnessFolder(url: url)
                case .failure(let error):
                    keyError = error.localizedDescription
                }
            }
        }
    }

    private var stepAuthKeyCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                stepHeader(
                    step: 1,
                    title: "Auth Key",
                    done: bleManager.pairingInfo != nil
                )
                if bleManager.pairingInfo != nil {
                    Text("Verified")
                        .font(.caption2.weight(.bold))
                        .foregroundStyle(palette.success)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(palette.successSoft, in: Capsule())
                }
            }

            if let info = bleManager.pairingInfo {
                VStack(spacing: 0) {
                    infoRow(label: "Device", value: info.deviceName)
                    if let mac = info.macAddress {
                        infoRow(label: "MAC", value: mac, monospaced: true)
                    }
                    if let preview = info.encryptKeyPreview {
                        infoRow(label: "Key", value: preview, monospaced: true)
                    }
                    infoRow(label: "Source", value: info.sourceFile, showsDivider: false)
                }
            }

            Button {
                showFolderPicker = true
            } label: {
                Label("Select Mi Fitness Folder", systemImage: "folder")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))

            Text("Select Files > On My iPhone > Mi Fitness once. Or paste the 32-hex authKey from Android below.")
                .font(.caption)
                .foregroundStyle(palette.muted)

            NavilHairline(palette: palette)

            TextField("Paste 32-hex authKey", text: $manualKeyInput)
                .font(.caption.monospaced())
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .padding(.horizontal, 12)
                .frame(minHeight: 40)
                .background(
                    palette.surfaceMuted,
                    in: RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: NavilRadius.control, style: .continuous)
                        .stroke(palette.border, lineWidth: 1)
                )

            if let keyError {
                Text(keyError)
                    .font(.caption)
                    .foregroundStyle(palette.danger)
            }

            Button {
                let ok = bleManager.applyManualAuthKey(manualKeyInput)
                if ok {
                    keyError = nil
                    manualKeyInput = ""
                } else {
                    keyError = "authKey must be exactly 32 hex characters."
                }
            } label: {
                Text("Save Key & Connect")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
            .disabled(manualKeyInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
        }
        .padding(14)
        .navilCard(palette: palette)
    }

    private var stepPairBandCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            stepHeader(
                step: 2,
                title: "Pair Band",
                done: bleManager.isAuthenticated
            )

            VStack(spacing: 0) {
                infoRow(label: "Bluetooth", value: bleManager.bluetoothState)
                infoRow(
                    label: "Status",
                    value: bleManager.isAuthenticated ? "Connected" : bleManager.connectionStatus,
                    valueColor: bleManager.isAuthenticated ? palette.success : palette.ink,
                    showsDivider: bleManager.isAuthenticated
                )
                if bleManager.isAuthenticated {
                    infoRow(
                        label: "Device",
                        value: bleManager.connectedDeviceName ?? bleManager.pairingInfo?.deviceName ?? "Xiaomi Smart Band 9",
                        showsDivider: false
                    )
                }
            }

            if bleManager.isAuthenticated {
                Button {
                    bleManager.disconnect()
                } label: {
                    Text("Disconnect")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(NavilDangerButtonStyle(palette: palette, prominent: false, compact: true))
            } else {
                HStack(spacing: 8) {
                    Button {
                        bleManager.connectDirectly()
                    } label: {
                        Text("Connect")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))

                    Button {
                        if bleManager.isScanning {
                            bleManager.stopScan()
                        } else {
                            bleManager.startScan()
                        }
                    } label: {
                        Text(bleManager.isScanning ? "Stop Scan" : "Scan")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                }

                if !bleManager.devices.isEmpty {
                    NavilHairline(palette: palette)

                    VStack(spacing: 0) {
                        ForEach(Array(bleManager.devices.enumerated()), id: \.element.id) { index, device in
                            Button {
                                bleManager.connect(to: device)
                            } label: {
                                NavilRow(palette: palette, showsDivider: index < bleManager.devices.count - 1) {
                                    HStack {
                                        VStack(alignment: .leading, spacing: 2) {
                                            Text(device.name)
                                                .font(.subheadline.weight(device.isLikelyXiaomi ? .semibold : .regular))
                                                .foregroundStyle(palette.ink)
                                            Text(device.id.uuidString)
                                                .font(.caption2.monospaced())
                                                .foregroundStyle(palette.muted)
                                                .lineLimit(1)
                                        }
                                        Spacer()
                                        Text("\(device.rssi) dBm")
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(palette.muted)
                                    }
                                }
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
        }
        .padding(14)
        .navilCard(palette: palette)
    }

    private var stepInstallRpkCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            stepHeader(
                step: 3,
                title: "Install Quick App (.rpk)",
                done: false
            )

            Text("Transfer the bundled Navil quick app or watchface to your connected band.")
                .font(.caption)
                .foregroundStyle(palette.muted)

            HStack(spacing: 8) {
                Button {
                    Task { await bleManager.installBundledRpk() }
                } label: {
                    Text(bleManager.isInstallingRpk ? "Installing..." : "Install / Update RPK")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(NavilPrimaryButtonStyle(palette: palette, compact: true))
                .disabled(!bleManager.isAuthenticated || bleManager.isInstallingRpk)

                Button {
                    Task { await bleManager.installBundledWatchface() }
                } label: {
                    Text("Watchface")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(NavilSecondaryButtonStyle(palette: palette, compact: true))
                .disabled(!bleManager.isAuthenticated || bleManager.isInstallingRpk)
            }

            if let rpkStatus = bleManager.rpkStatus {
                Text(rpkStatus)
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(palette.muted)
            }
        }
        .padding(14)
        .navilCard(palette: palette)
    }

    private var preferencesCard: some View {
        VStack(alignment: .leading, spacing: 6) {
            NavilSectionHeader(title: "Preferences", palette: palette)

            VStack(spacing: 0) {
                NavilRow(palette: palette) {
                    HStack {
                        Text("Dark Mode")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(palette.ink)
                        Spacer()
                        Toggle("Dark Mode", isOn: $appDarkMode)
                            .labelsHidden()
                            .tint(palette.primary)
                    }
                }

                NavilRow(palette: palette, showsDivider: false) {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("Identify as Android")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(palette.ink)
                            Text("Keep off while pairing. Turn on afterwards, then disconnect and reconnect.")
                                .font(.caption)
                                .foregroundStyle(palette.muted)
                        }
                        Spacer()
                        Toggle("Identify as Android", isOn: $identifyAsAndroid)
                            .labelsHidden()
                            .tint(palette.primary)
                    }
                }
            }
            .padding(.horizontal, 14)
            .navilCard(palette: palette)
        }
    }

    private var diagnosticLogCard: some View {
        DisclosureGroup(isExpanded: $showDiagnosticLog) {
            VStack(alignment: .leading, spacing: 4) {
                if bleManager.logs.isEmpty {
                    Text("No diagnostic entries yet.")
                        .font(.caption.monospaced())
                        .foregroundStyle(palette.muted)
                        .padding(.top, 8)
                } else {
                    ForEach(Array(bleManager.logs.prefix(80).enumerated()), id: \.offset) { _, line in
                        Text(line)
                            .font(.caption2.monospaced())
                            .foregroundStyle(palette.muted)
                            .lineLimit(3)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, 4)
        } label: {
            HStack {
                Text("Diagnostic log")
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

    private func stepHeader(step: Int, title: String, done: Bool) -> some View {
        HStack(spacing: 10) {
            ZStack {
                Circle()
                    .fill(done ? palette.success : palette.surfaceMuted)
                    .frame(width: 26, height: 26)
                if done {
                    Image(systemName: "checkmark")
                        .font(.caption2.bold())
                        .foregroundStyle(palette.onSuccess)
                } else {
                    Text("\(step)")
                        .font(.caption.bold().monospacedDigit())
                        .foregroundStyle(palette.ink)
                }
            }
            Text("\(step). \(title)")
                .font(.headline)
                .foregroundStyle(palette.ink)
            Spacer()
        }
    }

    private func infoRow(
        label: String,
        value: String,
        valueColor: Color? = nil,
        monospaced: Bool = false,
        showsDivider: Bool = true
    ) -> some View {
        VStack(spacing: 0) {
            HStack {
                Text(label)
                    .font(.caption)
                    .foregroundStyle(palette.muted)
                Spacer()
                Text(value)
                    .font(monospaced ? .caption.monospaced() : .caption.weight(.medium).monospacedDigit())
                    .foregroundStyle(valueColor ?? palette.ink)
                    .lineLimit(1)
            }
            .frame(minHeight: 32)
            if showsDivider {
                NavilHairline(palette: palette)
            }
        }
    }
}
