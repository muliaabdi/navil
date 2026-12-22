import Foundation
import CoreBluetooth
import Combine

@MainActor
final class MiBandBLEManager: NSObject, ObservableObject {
    @Published var bluetoothState: String = "Checking..."
    @Published var isScanning: Bool = false
    @Published var devices: [DiscoveredBandDevice] = []
    @Published var connectedDeviceName: String?
    @Published var connectionStatus: String = "Disconnected"
    @Published var discoveredServices: [String] = []
    @Published var logs: [String] = []

    private var centralManager: CBCentralManager!
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?

    // Common Xiaomi / Mi Band BLE service UUIDs (for prioritization & logging)
    private let xiaomiServiceUUIDs: Set<CBUUID> = [
        CBUUID(string: "FE95"), // Xiaomi Inc.
        CBUUID(string: "FEE0"), // Legacy Wearable service
        CBUUID(string: "FEE1")  // Legacy Auth service
    ]

    override init() {
        super.init()
        centralManager = CBCentralManager(delegate: self, queue: nil)
    }

    func startScan() {
        guard centralManager.state == .poweredOn else {
            appendLog("Bluetooth belum aktif (\(bluetoothState))")
            return
        }
        devices.removeAll()
        peripherals.removeAll()
        isScanning = true
        connectionStatus = "Scanning..."
        centralManager.scanForPeripherals(
            withServices: nil,
            options: [CBCentralManagerScanOptionAllowDuplicatesKey: false]
        )
        appendLog("Scan BLE dimulai...")
    }

    func stopScan() {
        centralManager.stopScan()
        isScanning = false
        if activePeripheral == nil {
            connectionStatus = "Disconnected"
        }
        appendLog("Scan BLE dihentikan.")
    }

    func connect(to device: DiscoveredBandDevice) {
        guard let peripheral = peripherals[device.id] else { return }
        stopScan()
        activePeripheral = peripheral
        peripheral.delegate = self
        connectionStatus = "Connecting to \(device.name)..."
        centralManager.connect(peripheral, options: nil)
        appendLog("Menghubungkan ke \(device.name)...")
    }

    func disconnect() {
        guard let peripheral = activePeripheral else { return }
        centralManager.cancelPeripheralConnection(peripheral)
        appendLog("Memutus koneksi...")
    }

    /// Placeholder for Phase 2: send compressed 192x490 frame over Xiaomi Protobuf / Vela Interconnect.
    func sendNavigationFramePreview(_ data: Data) {
        guard activePeripheral != nil else {
            appendLog("Frame siap (\(data.count) bytes) — belum ada band terkoneksi.")
            return
        }
        appendLog("Frame siap (\(data.count) bytes). Protokol Xiaomi Protobuf / RPK Interconnect menyusul di Phase 2.")
    }

    private func appendLog(_ message: String) {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        let line = "[\(df.string(from: Date()))] \(message)"
        logs.insert(line, at: 0)
        if logs.count > 40 {
            logs.removeLast()
        }
    }
}

extension MiBandBLEManager: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        Task { @MainActor in
            switch central.state {
            case .poweredOn: bluetoothState = "Powered On"
            case .poweredOff: bluetoothState = "Powered Off"
            case .unauthorized: bluetoothState = "Unauthorized"
            case .unsupported: bluetoothState = "Unsupported"
            case .resetting: bluetoothState = "Resetting"
            case .unknown: bluetoothState = "Unknown"
            @unknown default: bluetoothState = "Unknown"
            }
            appendLog("BLE state: \(bluetoothState)")
        }
    }

    nonisolated func centralManager(
        _ central: CBCentralManager,
        didDiscover peripheral: CBPeripheral,
        advertisementData: [String: Any],
        rssi RSSI: NSNumber
    ) {
        let name = peripheral.name
            ?? (advertisementData[CBAdvertisementDataLocalNameKey] as? String)
            ?? "Unknown Device"
        let serviceUUIDs = (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? [CBUUID]) ?? []
        let hasXiaomiUUID = serviceUUIDs.contains { xiaomiServiceUUIDs.contains($0) }
        let nameMatches = name.localizedCaseInsensitiveContains("xiaomi")
            || name.localizedCaseInsensitiveContains("mi band")
            || name.localizedCaseInsensitiveContains("smart band")
        let likelyXiaomi = hasXiaomiUUID || nameMatches

        Task { @MainActor in
            peripherals[peripheral.identifier] = peripheral
            let entry = DiscoveredBandDevice(
                id: peripheral.identifier,
                name: name,
                rssi: RSSI.intValue,
                isLikelyXiaomi: likelyXiaomi
            )
            if let idx = devices.firstIndex(where: { $0.id == peripheral.identifier }) {
                devices[idx] = entry
            } else {
                devices.append(entry)
            }
            devices.sort { lhs, rhs in
                if lhs.isLikelyXiaomi != rhs.isLikelyXiaomi {
                    return lhs.isLikelyXiaomi
                }
                return lhs.rssi > rhs.rssi
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Task { @MainActor in
            connectedDeviceName = peripheral.name ?? "Xiaomi Band"
            connectionStatus = "Connected"
            discoveredServices.removeAll()
            appendLog("Terhubung ke \(connectedDeviceName ?? "Band"). Mencari GATT services...")
            peripheral.discoverServices(nil)
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            activePeripheral = nil
            connectedDeviceName = nil
            connectionStatus = "Failed to connect"
            appendLog("Gagal konek: \(error?.localizedDescription ?? "unknown")")
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            activePeripheral = nil
            connectedDeviceName = nil
            connectionStatus = "Disconnected"
            appendLog("Terputus dari band.")
        }
    }
}

extension MiBandBLEManager: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        Task { @MainActor in
            if let error {
                appendLog("Error service: \(error.localizedDescription)")
                return
            }
            let list = peripheral.services ?? []
            discoveredServices = list.map { $0.uuid.uuidString }
            appendLog("Ditemukan \(list.count) GATT services.")
            for service in list {
                peripheral.discoverCharacteristics(nil, for: service)
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        Task { @MainActor in
            if let error {
                appendLog("Error char \(service.uuid.uuidString): \(error.localizedDescription)")
                return
            }
            let chars = (service.characteristics ?? []).map { $0.uuid.uuidString }.joined(separator: ", ")
            appendLog("Svc \(service.uuid.uuidString) -> [\(chars)]")
        }
    }
}
