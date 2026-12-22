import SwiftUI

struct BandSetupTabView: View {
    @EnvironmentObject private var bleManager: MiBandBLEManager

    @State private var showFolderPicker: Bool = false
    @State private var keyError: String?
    @State private var manualKeyInput: String = ""

    var body: some View {
        NavigationStack {
            List {
                // Section 1: Mi Fitness Folder Reader (zero manual MAC/token input!)
                Section {
                    Button {
                        showFolderPicker = true
                    } label: {
                        Label("Pilih Folder Mi Fitness", systemImage: "folder.badge.gearshape")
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
                    Text("1. Folder Mi Fitness")
                } footer: {
                    Text("Cukup pilih sekali: Files → On My iPhone → Mi Fitness. Bookmark folder disimpan lokal agar otomatis konek & auth tanpa input MAC atau token.")
                }

                // Fallback: manual 32-hex authKey (same key as Android / token extractor)
                Section {
                    TextField("Paste authKey 32-hex", text: $manualKeyInput)
                        .font(.caption.monospaced())
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()

                    Button("Simpan Key & Connect") {
                        let ok = bleManager.applyManualAuthKey(manualKeyInput)
                        if ok {
                            keyError = nil
                            manualKeyInput = ""
                        } else {
                            keyError = "authKey harus tepat 32 karakter hex."
                        }
                    }
                    .disabled(manualKeyInput.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                } header: {
                    Text("Fallback: Input authKey Manual")
                } footer: {
                    Text("Jika folder Mi Fitness di iOS tidak berisi encryptKey plaintext, tempel authKey 32-hex yang sama seperti di Android.")
                }

                // Section 2: Direct Auto-Connect BLE V2
                Section {
                    LabeledContent("Bluetooth", value: bleManager.bluetoothState)
                    LabeledContent("Status", value: bleManager.connectionStatus)

                    HStack {
                        Button("Auto Connect Mi Band 9") {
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
