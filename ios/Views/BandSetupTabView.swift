import SwiftUI

struct BandSetupTabView: View {
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @AppStorage(NavilPalette.darkModeKey) private var appDarkMode: Bool = false
    @AppStorage("identify_as_android") private var identifyAsAndroid: Bool = false
    @State private var showFolderPicker: Bool = false
    @State private var keyError: String?
    @State private var manualKeyInput: String = ""

    var body: some View {
        NavigationStack {
            List {
                Section("Appearance") {
                    Toggle("Dark Mode", isOn: $appDarkMode)
                }

                Section {
                    Toggle("Identify as Android", isOn: $identifyAsAndroid)
                } header: {
                    Text("Experimental")
                } footer: {
                    Text("Keep off while pairing. Turn on afterwards, then disconnect and reconnect.")
                }

                if bleManager.isAuthenticated {
                    Section("Connection") {
                        LabeledContent("Device", value: bleManager.connectedDeviceName ?? bleManager.pairingInfo?.deviceName ?? "Xiaomi Smart Band 9")
                        LabeledContent("Status", value: "Connected")
                        Button {
                            Task { await bleManager.installBundledRpk() }
                        } label: {
                            Text(bleManager.isInstallingRpk ? "Installing RPK..." : "Install / Update RPK")
                        }
                        .disabled(bleManager.isInstallingRpk)
                        Button("Install Watchface") {
                            Task { await bleManager.installBundledWatchface() }
                        }
                        .disabled(bleManager.isInstallingRpk)
                        if let rpkStatus = bleManager.rpkStatus {
                            Text(rpkStatus)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Button("Disconnect", role: .destructive) {
                            bleManager.disconnect()
                        }
                    }
                } else {
                    Section {
                        Button {
                            showFolderPicker = true
                        } label: {
                            Label("Select Mi Fitness Folder", systemImage: "folder.badge.gearshape")
                        }

                        if let info = bleManager.pairingInfo {
                            LabeledContent("Device", value: info.deviceName)
                            if let mac = info.macAddress {
                                LabeledContent("MAC", value: mac)
                            }
                            if let preview = info.encryptKeyPreview {
                                LabeledContent("Key", value: preview)
                            }
                            LabeledContent("Source", value: info.sourceFile)
                        }

                        if let keyError {
                            Text(keyError)
                                .font(.caption)
                                .foregroundStyle(.red)
                        }
                    } header: {
                        Text("1. Mi Fitness Folder")
                    } footer: {
                        Text("Select Files > On My iPhone > Mi Fitness once. The bookmark is stored locally.")
                    }

                    Section {
                        TextField("Paste 32-hex authKey", text: $manualKeyInput)
                            .font(.caption.monospaced())
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()

                        Button("Save Key & Connect") {
                            let ok = bleManager.applyManualAuthKey(manualKeyInput)
                            if ok {
                                keyError = nil
                                manualKeyInput = ""
                            } else {
                                keyError = "authKey must be exactly 32 hex characters."
                            }
                        }
                        .disabled(manualKeyInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    } header: {
                        Text("Manual authKey")
                    } footer: {
                        Text("Paste the same 32-hex authKey used on Android if the Mi Fitness folder does not expose it.")
                    }

                    Section("2. BLE Connection") {
                        LabeledContent("Bluetooth", value: bleManager.bluetoothState)
                        LabeledContent("Status", value: bleManager.connectionStatus)

                        HStack {
                            Button("Connect") {
                                bleManager.connectDirectly()
                            }
                            .buttonStyle(.borderedProminent)

                            Button(bleManager.isScanning ? "Stop Scan" : "Scan") {
                                if bleManager.isScanning {
                                    bleManager.stopScan()
                                } else {
                                    bleManager.startScan()
                                }
                            }
                            .buttonStyle(.bordered)
                        }
                    }

                    if !bleManager.devices.isEmpty {
                        Section("Discovered Devices") {
                            ForEach(bleManager.devices) { device in
                                Button {
                                    bleManager.connect(to: device)
                                } label: {
                                    HStack {
                                        VStack(alignment: .leading) {
                                            Text(device.name)
                                                .font(.subheadline.weight(device.isLikelyXiaomi ? .bold : .regular))
                                            Text(device.id.uuidString)
                                                .font(.caption2.monospaced())
                                                .foregroundStyle(.secondary)
                                        }
                                        Spacer()
                                        Text("\(device.rssi) dBm")
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .navigationTitle("Settings")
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
    }
}
