import Foundation
import CoreBluetooth
import Combine
import Security
import UIKit

/// Native iOS BLE V2 client for Xiaomi Smart Band 9 (`FE95` -> `005E` RX notify / `005F` TX write).
/// Auto-connects directly to an already-paired Mi Band 9 via `retrieveConnectedPeripherals`
/// using the `encryptKey` read from the user-selected `Mi Fitness` folder (zero manual MAC/token).
@MainActor
final class MiBandBLEManager: NSObject, ObservableObject {
    @Published var bluetoothState: String = "Checking..."
    @Published var isScanning: Bool = false
    @Published var isAuthenticated: Bool = false
    @Published var devices: [DiscoveredBandDevice] = []
    @Published var connectedDeviceName: String?
    @Published var connectionStatus: String = "Band Disconnected"
    @Published var pairingInfo: BandPairingInfo?
    @Published var discoveredServices: [String] = []
    @Published var logs: [String] = []

    private var centralManager: CBCentralManager!
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?
    private var charRx5E: CBCharacteristic?
    private var charTx5F: CBCharacteristic?

    private var rxBuffer = Data()
    private var sessionKeys: MiWearProtocol.SessionKeys?
    private var phoneNonce = Data()
    private var pendingAuthKey: Data?
    private var txSeq: UInt8 = 2
    private var authStage: AuthStage = .idle
    private var appFingerprints: [String: Data] = [:]

    private enum AuthStage {
        case idle
        case waitSessionConfig
        case waitWatchNonce
        case waitConfirm
        case authenticated
    }

    private let svcFE95 = CBUUID(string: "FE95")
    private let svcBattery = CBUUID(string: "180F")
    private let svcDevInfo = CBUUID(string: "180A")
    private let char5EUUID = CBUUID(string: "0000005E-0000-1000-8000-00805F9B34FB")
    private let char5FUUID = CBUUID(string: "0000005F-0000-1000-8000-00805F9B34FB")

    override init() {
        super.init()
        centralManager = CBCentralManager(delegate: self, queue: nil)
    }

    // MARK: - Zero-Input Folder Auto-Connect

    func loadSavedMiFitnessFolderAndConnect() {
        if let url = MiFitnessKeyReader.resolveSavedFolderURL() {
            applyMiFitnessFolder(url: url)
            return
        }
        if let info = MiFitnessKeyReader.loadManualKey(),
           let keyHex = info.encryptKeyHex,
           let keyData = Data(hexString: keyHex),
           keyData.count == 16 {
            pairingInfo = info
            pendingAuthKey = keyData
            appendLog("Manual authKey dimuat (\(info.encryptKeyPreview ?? ""))")
            connectDirectly()
            return
        }
        appendLog("Pilih folder Mi Fitness atau input authKey 32-hex di tab Pengaturan.")
    }

    @discardableResult
    func applyManualAuthKey(_ rawHex: String) -> Bool {
        guard let info = MiFitnessKeyReader.saveManualKey(rawHex),
              let keyHex = info.encryptKeyHex,
              let keyData = Data(hexString: keyHex),
              keyData.count == 16 else {
            appendLog("authKey tidak valid (harus 32 karakter hex).")
            return false
        }
        pairingInfo = info
        pendingAuthKey = keyData
        appendLog("Manual authKey tersimpan (\(info.encryptKeyPreview ?? ""))")
        connectDirectly()
        return true
    }

    func applyMiFitnessFolder(url: URL) {
        do {
            let info = try MiFitnessKeyReader.scanFolder(url: url)
            pairingInfo = info
            if let keyHex = info.encryptKeyHex, let keyData = Data(hexString: keyHex), keyData.count == 16 {
                pendingAuthKey = keyData
                appendLog("Mi Fitness key OK (\(info.deviceName), \(info.encryptKeyPreview ?? ""))")
                connectDirectly()
            }
        } catch {
            appendLog("Folder Mi Fitness error: \(error.localizedDescription)")
        }
    }

    /// Grabs the already-paired Mi Band 9 straight from iOS without asking for a MAC address!
    func connectDirectly() {
        guard centralManager.state == .poweredOn else {
            appendLog("Bluetooth belum aktif (\(bluetoothState))")
            return
        }
        if pendingAuthKey == nil, let url = MiFitnessKeyReader.resolveSavedFolderURL() {
            if let info = try? MiFitnessKeyReader.scanFolder(url: url),
               let keyHex = info.encryptKeyHex,
               let keyData = Data(hexString: keyHex) {
                pairingInfo = info
                pendingAuthKey = keyData
            }
        }
        guard pendingAuthKey != nil else {
            connectionStatus = "Pilih Folder Mi Fitness"
            appendLog("Pilih folder Mi Fitness dulu untuk membaca encryptKey.")
            return
        }

        let connected = centralManager.retrieveConnectedPeripherals(withServices: [svcFE95, svcBattery, svcDevInfo])
        if let band = connected.first(where: {
            let n = $0.name ?? ""
            return n.localizedCaseInsensitiveContains("band") || n.localizedCaseInsensitiveContains("xiaomi")
        }) ?? connected.first {
            appendLog("Menemukan band ter-pair di iOS: \(band.name ?? "Xiaomi Band")")
            connect(peripheral: band)
        } else {
            appendLog("Band belum di retrieveConnectedPeripherals — fallback scan BLE...")
            startScan()
        }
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
            connectionStatus = "Band Disconnected"
        }
    }

    func connect(to device: DiscoveredBandDevice) {
        guard let peripheral = peripherals[device.id] else { return }
        stopScan()
        connect(peripheral: peripheral)
    }

    private func connect(peripheral: CBPeripheral) {
        stopScan()
        activePeripheral = peripheral
        peripheral.delegate = self
        authStage = .idle
        isAuthenticated = false
        sessionKeys = nil
        rxBuffer = Data()
        connectionStatus = "Connecting..."
        centralManager.connect(peripheral, options: nil)
        appendLog("Menghubungkan ke \(peripheral.name ?? "Mi Band 9")...")
    }

    func disconnect() {
        guard let peripheral = activePeripheral else { return }
        centralManager.cancelPeripheralConnection(peripheral)
        authStage = .idle
        isAuthenticated = false
        sessionKeys = nil
        connectionStatus = "Band Disconnected"
        appendLog("Koneksi diputus.")
    }

    // MARK: - Live Vector Map Push (Com.bandnav.band v0.4.0)

    func sendNavVector(
        packageName: String = "com.bandnav.band",
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        points: [[Int]],
        vibrate: Bool,
        vibrateMode: String? = nil,
        orientation: String = "portrait"
    ) {
        guard isAuthenticated, let _ = sessionKeys else {
            connectDirectly()
            return
        }
        guard let fp = appFingerprints[packageName] else {
            sendEncryptedCommand(MiWearProtocol.buildCommand(type: 20, subtype: 0))
            appendLog("Mengambil fingerprint \(packageName)...")
            return
        }

        let statusCmd = MiWearProtocol.buildThirdPartyAppStatus(packageName: packageName, fingerprint: fp, status: 1)
        sendEncryptedCommand(statusCmd)

        let vibValue: Any = vibrateMode ?? (vibrate ? "short" : false)
        let obj: [String: Any] = [
            "type": "vec",
            "speed": speedKmh,
            "distance": distance,
            "street": street,
            "maneuver": maneuver,
            "vibrate": vibValue,
            "orientation": orientation,
            "pts": points
        ]
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        sendEncryptedCommand(msgCmd)
    }

    func sendNavIdle(packageName: String = "com.bandnav.band") {
        guard isAuthenticated, let fp = appFingerprints[packageName] else { return }
        guard let json = try? JSONSerialization.data(withJSONObject: ["type": "idle"]) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        sendEncryptedCommand(msgCmd)
        appendLog("Band disetel ke tampilan standby.")
    }

    // MARK: - Transport Helpers (BLE V2 005E/005F)

    private func writeRaw(_ data: Data) {
        guard let peripheral = activePeripheral, let tx = charTx5F else { return }
        let mtu = max(20, peripheral.maximumWriteValueLength(for: .withoutResponse))
        var offset = 0
        while offset < data.count {
            let end = min(offset + mtu, data.count)
            let slice = data.subdata(in: offset..<end)
            let writeType: CBCharacteristicWriteType = tx.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
            peripheral.writeValue(slice, for: tx, type: writeType)
            offset = end
        }
    }

    private func nextSeq() -> UInt8 {
        let s = txSeq
        txSeq = txSeq &+ 1
        return s
    }

    private func sendEncryptedCommand(_ plain: Data) {
        guard let keys = sessionKeys else { return }
        let encrypted = MiWearProtocol.aes128Ctr(key: keys.encKey, data: plain)
        let frame = MiWearProtocol.encodeDataFrame(
            seq: nextSeq(),
            channel: MiWearProtocol.chPb,
            opcode: MiWearProtocol.opEncrypted,
            payload: encrypted
        )
        writeRaw(frame)
    }

    private func beginAuthHandshake() {
        guard pendingAuthKey != nil, charRx5E != nil, charTx5F != nil else { return }
        txSeq = 2
        authStage = .waitSessionConfig
        connectionStatus = "Authenticating..."
        appendLog("BLE V2: kirim SessionConfig...")
        writeRaw(MiWearProtocol.sessionConfigFrame)
    }

    private func handleIncomingFrame(_ frame: MiWearProtocol.Frame) {
        if frame.type == MiWearProtocol.pktAck { return }

        if frame.type == MiWearProtocol.pktData {
            // Auto-ACK every incoming data frame
            writeRaw(MiWearProtocol.encodeAck(seq: frame.seq))
        }

        switch authStage {
        case .waitSessionConfig:
            if frame.type == MiWearProtocol.pktSessionConfig {
                var rng = Data(count: 16)
                _ = rng.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
                phoneNonce = rng
                let step1 = MiWearProtocol.buildAuthStep1(phoneNonce: phoneNonce)
                let pkt = MiWearProtocol.encodeDataFrame(seq: 0, channel: MiWearProtocol.chPb, opcode: MiWearProtocol.opPlain, payload: step1)
                authStage = .waitWatchNonce
                appendLog("BLE V2: kirim Auth Step 1 (seq=0)...")
                writeRaw(pkt)
            }

        case .waitWatchNonce:
            guard frame.type == MiWearProtocol.pktData,
                  let data = MiWearProtocol.unpackData(frame.body),
                  let authKey = pendingAuthKey else { return }
            let cmd = MiWearProtocol.parsePb(data.payload)
            let auth = cmd.firstBytes(3).map(MiWearProtocol.parsePb)
            let wnMsg = auth?.firstBytes(31).map(MiWearProtocol.parsePb)
            guard let watchNonce = wnMsg?.firstBytes(1),
                  let watchHmac = wnMsg?.firstBytes(2) else { return }

            let keys = MiWearProtocol.deriveSessionKeys(authKey16: authKey, phoneNonce: phoneNonce, watchNonce: watchNonce)
            guard MiWearProtocol.verifyWatchHmac(decKey: keys.decKey, watchNonce: watchNonce, phoneNonce: phoneNonce, watchHmac: watchHmac) else {
                authStage = .idle
                connectionStatus = "Auth Key Mismatch"
                appendLog("Watch HMAC tidak cocok — cek folder Mi Fitness.")
                return
            }
            sessionKeys = keys
            let step2 = MiWearProtocol.buildAuthStep2(
                keys: keys,
                phoneNonce: phoneNonce,
                watchNonce: watchNonce,
                phoneModel: UIDevice.current.model,
                region: "ID"
            )
            let pkt = MiWearProtocol.encodeDataFrame(seq: 1, channel: MiWearProtocol.chPb, opcode: MiWearProtocol.opPlain, payload: step2)
            authStage = .waitConfirm
            appendLog("BLE V2: Watch HMAC VALID! Kirim Auth Step 2 (seq=1)...")
            writeRaw(pkt)

        case .waitConfirm:
            guard frame.type == MiWearProtocol.pktData else { return }
            authStage = .authenticated
            isAuthenticated = true
            connectionStatus = "Mi Band 9 Connected"
            appendLog("BLE V2: AUTH SUKSES! Mengambil RpkList...")
            sendEncryptedCommand(MiWearProtocol.buildCommand(type: 20, subtype: 0))

        case .authenticated:
            guard frame.type == MiWearProtocol.pktData,
                  let data = MiWearProtocol.unpackData(frame.body),
                  let keys = sessionKeys else { return }
            let decoded = data.opcode == MiWearProtocol.opEncrypted
                ? MiWearProtocol.aes128Ctr(key: keys.decKey, data: data.payload)
                : data.payload
            let cmd = MiWearProtocol.parsePb(decoded)
            if cmd.firstVarint(1) == 20,
               let rpkMsg = cmd.firstBytes(22).map(MiWearProtocol.parsePb),
               let rpkList = rpkMsg.firstBytes(1).map(MiWearProtocol.parsePb),
               let items = rpkList.bytes[1] {
                for raw in items {
                    let item = MiWearProtocol.parsePb(raw)
                    if let pkg = item.firstString(1), let fp = item.firstBytes(2) {
                        appFingerprints[pkg] = fp
                    }
                }
                appendLog("RpkList: \(appFingerprints.keys.sorted().joined(separator: ", "))")
            }

        case .idle:
            break
        }
    }

    private func appendLog(_ message: String) {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        logs.insert("[\(df.string(from: Date()))] \(message)", at: 0)
        if logs.count > 40 { logs.removeLast() }
    }
}

// MARK: - CBCentralManagerDelegate

extension MiBandBLEManager: CBCentralManagerDelegate {
    nonisolated func centralManagerDidUpdateState(_ central: CBCentralManager) {
        Task { @MainActor in
            switch central.state {
            case .poweredOn:
                bluetoothState = "Powered On"
                loadSavedMiFitnessFolderAndConnect()
            case .poweredOff: bluetoothState = "Powered Off"
            case .unauthorized: bluetoothState = "Unauthorized"
            case .unsupported: bluetoothState = "Unsupported"
            case .resetting: bluetoothState = "Resetting"
            case .unknown: bluetoothState = "Unknown"
            @unknown default: bluetoothState = "Unknown"
            }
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
        let hasXiaomiUUID = serviceUUIDs.contains { ["FE95", "FEE0", "FEE1"].contains($0.uuidString.uppercased()) }
        let nameMatches = name.localizedCaseInsensitiveContains("xiaomi")
            || name.localizedCaseInsensitiveContains("mi band")
            || name.localizedCaseInsensitiveContains("smart band")
        let likelyXiaomi = hasXiaomiUUID || nameMatches
        guard likelyXiaomi else { return }

        Task { @MainActor in
            peripherals[peripheral.identifier] = peripheral
            let entry = DiscoveredBandDevice(
                id: peripheral.identifier,
                name: name,
                rssi: RSSI.intValue,
                isLikelyXiaomi: true
            )
            if let idx = devices.firstIndex(where: { $0.id == peripheral.identifier }) {
                devices[idx] = entry
            } else {
                devices.append(entry)
            }
            devices.sort { $0.rssi > $1.rssi }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) {
        Task { @MainActor in
            connectedDeviceName = peripheral.name ?? "Xiaomi Band"
            connectionStatus = "Discovering GATT..."
            discoveredServices.removeAll()
            charRx5E = nil
            charTx5F = nil
            peripheral.discoverServices([svcFE95])
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            activePeripheral = nil
            connectedDeviceName = nil
            isAuthenticated = false
            connectionStatus = "Connect Failed"
            appendLog("Gagal konek: \(error?.localizedDescription ?? "unknown")")
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            activePeripheral = nil
            connectedDeviceName = nil
            isAuthenticated = false
            sessionKeys = nil
            authStage = .idle
            connectionStatus = "Band Disconnected"
            appendLog("Terputus dari band.")
        }
    }
}

// MARK: - CBPeripheralDelegate

extension MiBandBLEManager: CBPeripheralDelegate {
    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
        Task { @MainActor in
            guard error == nil, let services = peripheral.services else { return }
            discoveredServices = services.map { $0.uuid.uuidString }
            for service in services where service.uuid == svcFE95 {
                peripheral.discoverCharacteristics([char5EUUID, char5FUUID], for: service)
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        Task { @MainActor in
            guard error == nil, let chars = service.characteristics else { return }
            for ch in chars {
                if ch.uuid == char5EUUID {
                    charRx5E = ch
                    peripheral.setNotifyValue(true, for: ch)
                } else if ch.uuid == char5FUUID {
                    charTx5F = ch
                }
            }
            if charRx5E != nil && charTx5F != nil {
                beginAuthHandshake()
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.uuid == char5EUUID, let chunk = characteristic.value else { return }
        Task { @MainActor in
            rxBuffer.append(chunk)
            let result = MiWearProtocol.parseFrames(from: rxBuffer)
            rxBuffer = result.remainder
            for frame in result.frames {
                handleIncomingFrame(frame)
            }
        }
    }
}
