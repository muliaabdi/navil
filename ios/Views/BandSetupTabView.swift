import SwiftUI

struct BandSetupTabView: View {
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @State private var showFolderPicker: Bool = false
    @State private var pairingInfo: BandPairingInfo?
    @State private var keyError: String?

    var body: some View {
        NavigationStack {
            List {
                // Section 1: Mi Fitness Folder Reader
                Section {
                    Button {
                        showFolderPicker = true
                    } label: {
                        Label("Pilih Folder Mi Fitness", systemImage: "folder.badge.gearshape")
                    }

                    if let info = pairingInfo {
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
                    Text("1. Pairing Key (Mi Fitness)")
                } footer: {
                    Text("Pilih Files → On My iPhone → Mi Fitness. Key hanya dibaca di memori, tidak disimpan atau dikirim ke server.")
                }

                // Section 2: BLE Scanner & GATT Inspection
                Section {
                    LabeledContent("Bluetooth", value: bleManager.bluetoothState)
                    LabeledContent("Status", value: bleManager.connectionStatus)

                    HStack {
                        Button(bleManager.isScanning ? "Stop Scan" : "Scan Mi Band 9") {
                            if bleManager.isScanning {
                                bleManager.stopScan()
                            } else {
                                bleManager.startScan()
                            }
                        }
                        .buttonStyle(.borderedProminent)

                        if bleManager.connectedDeviceName != nil {
                            Button("Disconnect", role: .destructive) {
                                bleManager.disconnect()
                            }
                            .buttonStyle(.bordered)
                        }
                    }

                    if !bleManager.discoveredServices.isEmpty {
                        Text("Services: \(bleManager.discoveredServices.joined(separator: ", "))")
                            .font(.caption.monospaced())
                            .foregroundStyle(.secondary)
                    }
                } header: {
                    Text("2. Koneksi BLE")
                }

                // Discovered devices
                if !bleManager.devices.isEmpty {
                    Section("Perangkat Ditemukan") {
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
                                    if device.isLikelyXiaomi {
                                        Text("Xiaomi")
                                            .font(.caption2.bold())
                                            .padding(.horizontal, 6)
                                            .padding(.vertical, 2)
                                            .background(Color.orange.opacity(0.2), in: Capsule())
                                            .foregroundStyle(.orange)
                                    }
                                    Text("\(device.rssi) dBm")
                                        .font(.caption.monospacedDigit())
                                        .foregroundStyle(.secondary)
                                }
                            }
                        }
                    }
                }

                // Logs
                Section("Log") {
                    if bleManager.logs.isEmpty {
                        Text("Belum ada log.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(bleManager.logs, id: \.self) { line in
                            Text(line)
                                .font(.caption2.monospaced())
                        }
                    }
                }
            }
            .navigationTitle("Mi Band 9 Setup")
            .sheet(isPresented: $showFolderPicker) {
                FolderPickerView { result in
                    switch result {
                    case .success(let url):
                        do {
                            pairingInfo = try MiFitnessKeyReader.scanFolder(url: url)
                            keyError = nil
                        } catch {
                            pairingInfo = nil
                            keyError = error.localizedDescription
                        }
                    case .failure(let error):
                        keyError = error.localizedDescription
                    }
                }
            }
        }
    }
}
