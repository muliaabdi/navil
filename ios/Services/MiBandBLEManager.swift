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
    @Published var isInstallingRpk: Bool = false
    @Published var rpkStatus: String?
    @Published var latestDarkMapImage: UIImage?
    @Published var batteryPercent: Int?
    @Published var firmwareVersion: String?
    @Published var installedRpkVersionCode: Int = UserDefaults.standard.integer(forKey: "installed_rpk_version_code") {
        didSet { UserDefaults.standard.set(installedRpkVersionCode, forKey: "installed_rpk_version_code") }
    }
    @Published var installedRpkVersionName: String? = UserDefaults.standard.string(forKey: "installed_rpk_version_name") {
        didSet {
            if let installedRpkVersionName {
                UserDefaults.standard.set(installedRpkVersionName, forKey: "installed_rpk_version_name")
            } else {
                UserDefaults.standard.removeObject(forKey: "installed_rpk_version_name")
            }
        }
    }

    func markInstalledRpk(versionName: String, versionCode: Int) {
        installedRpkVersionName = versionName
        installedRpkVersionCode = versionCode
    }

    func clearInstalledRpkVersion() {
        installedRpkVersionName = nil
        installedRpkVersionCode = 0
    }

    private lazy var centralManager: CBCentralManager = {
        CBCentralManager(delegate: self, queue: nil)
    }()
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var activePeripheral: CBPeripheral?
    private var charRx5E: CBCharacteristic?
    private var charTx5F: CBCharacteristic?

    private var rxBuffer = Data()
    private static let maxRxBufferBytes = 64 * 1024
    private static let maxWriteQueueFrames = 96
    private static let maxReconnectBackoffSeconds: Double = 30.0
    private var loggedMaxWriteLength = false
    private var reconnectAttempt = 0
    private enum QueuedPayload {
        case raw(Data)
        case dataFrame(fixedSeq: UInt8?, channel: UInt8, opcode: UInt8, payload: Data)
    }
    private enum FrameTier: Int {
        case ack = 0
        case control = 1
        case bulk = 2
    }
    private struct QueuedFrame {
        let tier: FrameTier
        var payload: QueuedPayload?
        var chunks: [Data] = []
        var started: Bool = false
        var sentSeq: UInt8? = nil
        var onFrameSent: ((UInt8) -> Void)? = nil
        var onDropped: (() -> Void)? = nil
    }
    @MainActor
    private final class BulkPacketAckWaiter {
        let id = UUID()
        var assignedSeq: UInt8?
        private var continuation: CheckedContinuation<Bool, Never>?
        private var timeoutTask: Task<Void, Never>?
        private var finished = false
        private weak var owner: MiBandBLEManager?

        init(owner: MiBandBLEManager) {
            self.owner = owner
        }

        func armTimeout(nanoseconds: UInt64) {
            guard !finished, timeoutTask == nil else { return }
            timeoutTask = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: nanoseconds)
                guard !Task.isCancelled else { return }
                // Do not abort a whole map frame on a single missed BLE ACK notification; QuickApp ack.miss recovers lost chunks.
                self?.finish(true)
            }
        }

        func wait(enqueue: (BulkPacketAckWaiter) -> Void) async -> Bool {
            await withTaskCancellationHandler {
                await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
                    if finished || Task.isCancelled {
                        finished = true
                        owner?.removeBulkAckWaiter(id)
                        cont.resume(returning: false)
                        return
                    }
                    continuation = cont
                    enqueue(self)
                }
            } onCancel: {
                Task { @MainActor [weak self] in
                    self?.finish(false)
                }
            }
        }

        func finish(_ ok: Bool) {
            guard !finished else { return }
            finished = true
            timeoutTask?.cancel()
            timeoutTask = nil
            owner?.removeBulkAckWaiter(id)
            guard let pending = continuation else { return }
            continuation = nil
            pending.resume(returning: ok)
        }
    }
    private var writeQueue: [QueuedFrame] = []
    private var bulkAckWaiters: [UUID: BulkPacketAckWaiter] = [:]
    private var recentAckedSeqs: [UInt8] = []
    /// Band ACKs seen since the RPK installer last reset it.
    var ackCount = 0
    var hasPendingWrites: Bool { !writeQueue.isEmpty }
    var hasPendingBulkWrites: Bool { writeQueue.contains { $0.tier == .bulk } }
    private var sessionKeys: MiWearProtocol.SessionKeys?
    private var phoneNonce = Data()
    private var pendingAuthKey: Data?
    private var txSeq: UInt8 = 2
    private var handshakeTimeout: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?
    private var isScanningFolder = false
    private static let logTimeFormatter: DateFormatter = {
        let df = DateFormatter()
        df.dateFormat = "HH:mm:ss"
        return df
    }()
    /// Overrides the "Identify as Android" setting while revealing a freshly installed app.
    private var forceAndroid = false
    private var authStage: AuthStage = .idle
    // Persisted: Mi Band 9 does not answer the app list (20/0) while we identify as
    // Android, so streaming in that mode relies on fingerprints learned as iOS.
    var appFingerprints = UserDefaults.standard.dictionary(forKey: "band_app_fingerprints") as? [String: Data] ?? [:] {
        didSet { UserDefaults.standard.set(appFingerprints, forKey: "band_app_fingerprints") }
    }
    private lazy var installer = MiBandRpkInstaller(link: self)
    private lazy var streamer = MiBandNavStreamer(link: self)
    var onBandCommand: ((String) -> Void)?
    var onBandEvent: ((MiBandNavStreamer.BandProtocolEvent) -> Void)?
    private(set) var bandVisible: Bool = true
    private(set) var bandScreenWidth: Int = 192
    private(set) var bandScreenHeight: Int = 490

    var hasSessionKeys: Bool { sessionKeys != nil }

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
        _ = centralManager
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
            appendLog("Manual authKey loaded (\(info.encryptKeyPreview ?? ""))")
            connectDirectly()
            return
        }
        appendLog("Select the Mi Fitness folder or enter a 32-hex authKey in the Settings tab.")
    }

    @discardableResult
    func applyManualAuthKey(_ rawHex: String) -> Bool {
        guard let info = MiFitnessKeyReader.saveManualKey(rawHex),
              let keyHex = info.encryptKeyHex,
              let keyData = Data(hexString: keyHex),
              keyData.count == 16 else {
            appendLog("Invalid authKey (must be 32 hex characters).")
            return false
        }
        pairingInfo = info
        pendingAuthKey = keyData
        appendLog("Manual authKey saved (\(info.encryptKeyPreview ?? ""))")
        connectDirectly()
        return true
    }

    func applyMiFitnessFolder(url: URL) {
        guard !isScanningFolder else { return }
        isScanningFolder = true
        Task { @MainActor [weak self] in
            defer { self?.isScanningFolder = false }
            let result = await Task.detached(priority: .userInitiated) { () -> Result<BandPairingInfo, Error> in
                do {
                    return .success(try MiFitnessKeyReader.scanFolder(url: url))
                } catch {
                    return .failure(error)
                }
            }.value
            guard let self else { return }
            switch result {
            case .success(let info):
                self.pairingInfo = info
                if let keyHex = info.encryptKeyHex, let keyData = Data(hexString: keyHex), keyData.count == 16 {
                    self.pendingAuthKey = keyData
                    self.appendLog("Mi Fitness key OK (\(info.deviceName), \(info.encryptKeyPreview ?? ""))")
                    self.connectDirectly()
                }
            case .failure(let error):
                self.appendLog("Mi Fitness folder error: \(error.localizedDescription)")
            }
        }
    }

    /// Grabs the already-paired Mi Band 9 straight from iOS without asking for a MAC address!
    func connectDirectly() {
        guard centralManager.state == .poweredOn else {
            appendLog("Bluetooth is not on (\(bluetoothState))")
            return
        }
        // The stream loop calls this every tick: do not restart an attempt that is already running.
        if let p = activePeripheral, p.state != .disconnected { return }
        if pendingAuthKey == nil, let url = MiFitnessKeyReader.resolveSavedFolderURL() {
            applyMiFitnessFolder(url: url)
            return
        }
        guard pendingAuthKey != nil else {
            connectionStatus = "Select Mi Fitness Folder"
            appendLog("Select the Mi Fitness folder first to read the encryptKey.")
            return
        }

        let connected = centralManager.retrieveConnectedPeripherals(withServices: [svcFE95, svcBattery, svcDevInfo])
        if let band = connected.first(where: {
            let n = $0.name ?? ""
            return n.localizedCaseInsensitiveContains("band") || n.localizedCaseInsensitiveContains("xiaomi")
        }) ?? connected.first {
            appendLog("Found a band paired with iOS: \(band.name ?? "Xiaomi Band")")
            connect(peripheral: band)
        } else if let band = lastBand() {
            // A bonded band often stops advertising, so a scan would never find it.
            appendLog("Reconnecting to the last used band...")
            connect(peripheral: band)
            scanIfNotConnected(band, afterNs: 12_000_000_000)
        } else {
            appendLog("Band not in retrieveConnectedPeripherals, falling back to BLE scan...")
            startScan()
        }
    }

    private static let lastBandKey = "last_band_peripheral_id"

    private func lastBand() -> CBPeripheral? {
        guard let saved = UserDefaults.standard.string(forKey: Self.lastBandKey),
              let id = UUID(uuidString: saved) else { return nil }
        return centralManager.retrievePeripherals(withIdentifiers: [id]).first
    }

    /// Also scan if the band is slow to answer. The connect request stays pending, so
    /// CoreBluetooth still connects by itself once the band is reachable again.
    private func scanIfNotConnected(_ band: CBPeripheral, afterNs: UInt64) {
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: afterNs)
            guard let self, self.activePeripheral === band, band.state != .connected else { return }
            self.appendLog("Last used band has not answered yet, scanning too...")
            self.startScan()
        }
    }

    func startScan() {
        guard centralManager.state == .poweredOn else {
            appendLog("Bluetooth is not on (\(bluetoothState))")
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
        appendLog("BLE scan started...")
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
        reconnectTask?.cancel()
        reconnectTask = nil
        stopScan()
        if let pending = activePeripheral, pending !== peripheral {
            centralManager.cancelPeripheralConnection(pending)
        }
        activePeripheral = peripheral
        peripheral.delegate = self
        authStage = .idle
        isAuthenticated = false
        sessionKeys = nil
        rxBuffer = Data()
        dropAllQueuedWrites()
        connectionStatus = "Connecting..."
        centralManager.connect(peripheral, options: nil)
        appendLog("Connecting to \(peripheral.name ?? "Mi Band 9")...")
    }

    func disconnect() {
        reconnectTask?.cancel()
        reconnectTask = nil
        guard let peripheral = activePeripheral else { return }
        drop(peripheral)
        connectionStatus = "Band Disconnected"
        appendLog("Disconnected by user.")
    }

    /// Cancels without auto-reconnect: callbacks for anything but `activePeripheral` are ignored.
    private func drop(_ peripheral: CBPeripheral) {
        activePeripheral = nil
        centralManager.cancelPeripheralConnection(peripheral)
        resetLink()
    }

    private func resetLink() {
        connectedDeviceName = nil
        authStage = .idle
        isAuthenticated = false
        sessionKeys = nil
        rxBuffer = Data()
        loggedMaxWriteLength = false
        dropAllQueuedWrites()
        streamer.resetStatusKeepalive()
    }

    /// A connected but silent band would otherwise stay in "Authenticating..." forever.
    /// Cancelling ends in `didDisconnectPeripheral`, which connects again.
    private func watchHandshake(_ peripheral: CBPeripheral) {
        handshakeTimeout?.cancel()
        handshakeTimeout = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 15_000_000_000)
            guard !Task.isCancelled, let self,
                  self.activePeripheral === peripheral, !self.isAuthenticated else { return }
            self.appendLog("Handshake timed out, reconnecting...")
            self.centralManager.cancelPeripheralConnection(peripheral)
        }
    }

    // MARK: - Band App (streaming and installation)

    func sendNavVector(
        packageName: String = NavilConstants.bandPackage,
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        vibrate: Bool,
        vibrateMode: String? = nil,
        orientation: String = "portrait",
        statusText: String = "",
        progress: Int = -1,
        sleep: Bool = false,
        offRoute: Bool = false,
        unit: String = "km/h",
        overspeed: Bool = false,
        arrowsOnly: Bool = false,
        roundaboutExit: Int = 0,
        nextManeuver: String = "",
        nextDistance: String = "",
        phoneBat: Int = -1,
        gpsOk: Bool = false,
        ttsMuted: Bool = false
    ) {
        streamer.sendNavVector(
            packageName: packageName,
            speedKmh: speedKmh,
            distance: distance,
            street: street,
            maneuver: maneuver,
            vibrate: vibrate,
            vibrateMode: vibrateMode,
            orientation: orientation,
            statusText: statusText,
            progress: progress,
            sleep: sleep,
            offRoute: offRoute,
            unit: unit,
            overspeed: overspeed,
            arrowsOnly: arrowsOnly,
            roundaboutExit: roundaboutExit,
            nextManeuver: nextManeuver,
            nextDistance: nextDistance,
            phoneBat: phoneBat,
            gpsOk: gpsOk,
            ttsMuted: ttsMuted
        )
    }

    func sendNavIdle(phoneBat: Int = -1, gpsOk: Bool = false) {
        streamer.sendNavIdle(phoneBat: phoneBat, gpsOk: gpsOk)
    }

    func sendCallAlert(state: String, caller: String, app: String) {
        streamer.sendCallAlert(state: state, caller: caller, app: app)
    }

    func launchBandApp() {
        streamer.launchBandApp()
    }

    @discardableResult
    func sendNavFrame(jpegData: Data) async -> Bool {
        await streamer.sendNavFrame(jpegData: jpegData)
    }

    func retransmitFrameChunks(frameId: Int, missingIndices: [Int]) async {
        await streamer.retransmitFrameChunks(frameId: frameId, missingIndices: missingIndices)
    }

    func installBundledRpk() async {
        await installer.install()
        if rpkStatus?.hasPrefix("RPK OK") == true {
            await revealBandApp()
        }
    }

    /// Mi Band 9 FW 2.3.98 does not open an app installed by an "iOS" phone until it has seen
    /// one Android session, so authenticate as Android once and then switch back.
    private func revealBandApp() async {
        guard !UserDefaults.standard.bool(forKey: "identify_as_android") else { return }
        rpkStatus = "Activating Navil on band..."
        forceAndroid = true
        let seenAsAndroid = await reauthenticate()
        if seenAsAndroid { try? await Task.sleep(nanoseconds: 3_000_000_000) }
        forceAndroid = false
        let restored = await reauthenticate()
        guard seenAsAndroid, restored else {
            rpkStatus = "RPK installed, but activation failed. Toggle Identify as Android once."
            appendLog(rpkStatus ?? "")
            return
        }
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        launchBandApp()
        rpkStatus = "RPK OK, Navil activated"
    }

    /// Drops the link and waits for `didDisconnectPeripheral` to bring up a new session.
    private func reauthenticate() async -> Bool {
        guard let peripheral = activePeripheral else { return false }
        isAuthenticated = false
        centralManager.cancelPeripheralConnection(peripheral)
        for _ in 0..<200 {
            try? await Task.sleep(nanoseconds: 100_000_000)
            if isAuthenticated { return true }
        }
        return false
    }

    func installBundledWatchface() async {
        await installer.installWatchface()
    }

    // MARK: - Transport Helpers (BLE V2 005E/005F)

    private func removeBulkAckWaiter(_ id: UUID) {
        bulkAckWaiters.removeValue(forKey: id)
    }

    private func dropAllQueuedWrites() {
        let queued = writeQueue
        writeQueue.removeAll()
        for frame in queued {
            frame.onDropped?()
        }
        recentAckedSeqs.removeAll()
        let waiters = Array(bulkAckWaiters.values)
        bulkAckWaiters.removeAll()
        for waiter in waiters {
            waiter.finish(false)
        }
    }

    /// Drops unstarted bulk (map chunk) frames before sequencing so superseded frames never create a Vela v5 seq gap,
    /// and wakes any awaiting bulk sender immediately without truncating an already-started frame on the wire.
    func clearPendingBulkWrites() {
        var kept: [QueuedFrame] = []
        kept.reserveCapacity(writeQueue.count)
        for frame in writeQueue {
            if frame.tier == .bulk && !frame.started {
                frame.onDropped?()
            } else {
                kept.append(frame)
            }
        }
        writeQueue = kept
        let waiters = Array(bulkAckWaiters.values)
        for waiter in waiters {
            waiter.finish(false)
        }
    }

    private func enqueueFrame(_ frame: QueuedFrame) {
        guard activePeripheral != nil, charTx5F != nil else {
            frame.onDropped?()
            return
        }
        if frame.tier != .ack {
            while writeQueue.count >= Self.maxWriteQueueFrames {
                if let dropIdx = writeQueue.firstIndex(where: { $0.tier == .bulk && !$0.started }) {
                    let dropped = writeQueue.remove(at: dropIdx)
                    dropped.onDropped?()
                } else if frame.tier == .control,
                          let dropIdx = writeQueue.firstIndex(where: { $0.tier == .control && !$0.started }) {
                    let dropped = writeQueue.remove(at: dropIdx)
                    dropped.onDropped?()
                } else {
                    // Never drop an already-started frame or an unsequenced auth/control frame blindly; drop incoming bulk instead.
                    if frame.tier == .bulk {
                        frame.onDropped?()
                        return
                    }
                    break
                }
            }
        }
        if let insertIdx = writeQueue.firstIndex(where: { !$0.started && $0.tier.rawValue > frame.tier.rawValue }) {
            writeQueue.insert(frame, at: insertIdx)
        } else {
            writeQueue.append(frame)
        }
        flushWriteQueue()
    }

    private func writeRaw(_ data: Data, tier: FrameTier = .control) {
        guard !data.isEmpty else { return }
        enqueueFrame(QueuedFrame(tier: tier, payload: .raw(data)))
    }

    private func enqueueDataFrame(
        fixedSeq: UInt8? = nil,
        channel: UInt8,
        opcode: UInt8,
        payload: Data,
        tier: FrameTier,
        onFrameSent: ((UInt8) -> Void)? = nil,
        onDropped: (() -> Void)? = nil
    ) {
        enqueueFrame(QueuedFrame(
            tier: tier,
            payload: .dataFrame(fixedSeq: fixedSeq, channel: channel, opcode: opcode, payload: payload),
            onFrameSent: onFrameSent,
            onDropped: onDropped
        ))
    }

    /// CoreBluetooth silently drops write-without-response data when its buffer is full,
    /// so only write while it reports room; `peripheralIsReady` resumes the queue.
    /// Assigns `nextSeq()` at transmission start so priority reordering/drops never invert or skip Vela v5 sequence numbers.
    private func flushWriteQueue() {
        guard let peripheral = activePeripheral, let tx = charTx5F else { return }
        let writeType: CBCharacteristicWriteType = tx.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
        let mtu = max(20, peripheral.maximumWriteValueLength(for: .withoutResponse))
        while !writeQueue.isEmpty {
            if writeType == .withoutResponse && !peripheral.canSendWriteWithoutResponse { return }
            if !writeQueue[0].started {
                let rawBytes: Data
                switch writeQueue[0].payload {
                case let .raw(data):
                    rawBytes = data
                case let .dataFrame(fixedSeq, channel, opcode, payload):
                    let seq = fixedSeq ?? nextSeq()
                    writeQueue[0].sentSeq = seq
                    rawBytes = MiWearProtocol.encodeDataFrame(
                        seq: seq,
                        channel: channel,
                        opcode: opcode,
                        payload: payload
                    )
                case .none:
                    let empty = writeQueue.removeFirst()
                    empty.onDropped?()
                    continue
                }
                var chunks: [Data] = []
                var offset = 0
                while offset < rawBytes.count {
                    let end = min(offset + mtu, rawBytes.count)
                    chunks.append(rawBytes.subdata(in: offset..<end))
                    offset = end
                }
                guard !chunks.isEmpty else {
                    let empty = writeQueue.removeFirst()
                    empty.onDropped?()
                    continue
                }
                writeQueue[0].payload = nil
                writeQueue[0].chunks = chunks
                writeQueue[0].started = true
            }
            let chunk = writeQueue[0].chunks.removeFirst()
            var completedCallback: (() -> Void)?
            if writeQueue[0].chunks.isEmpty {
                let finishedFrame = writeQueue.removeFirst()
                if let seq = finishedFrame.sentSeq, let cb = finishedFrame.onFrameSent {
                    completedCallback = { cb(seq) }
                }
            }
            peripheral.writeValue(chunk, for: tx, type: writeType)
            completedCallback?()
        }
    }

    /// Sends one unencrypted fragment on the Mass channel (RPK upload).
    func sendMassPacket(_ packet: Data) {
        enqueueDataFrame(
            channel: MiWearProtocol.chMass,
            opcode: MiWearProtocol.opPlain,
            payload: packet,
            tier: .bulk
        )
    }

    private func nextSeq() -> UInt8 {
        let s = txSeq
        txSeq = txSeq &+ 1
        recentAckedSeqs.removeAll { $0 == s }
        return s
    }

    func sendEncryptedCommand(_ plain: Data, highPriority: Bool = false) {
        guard let keys = sessionKeys else { return }
        guard let encrypted = MiWearProtocol.aes128Ctr(key: keys.encKey, data: plain) else {
            appendLog("BLE V2: AES-128-CTR encryption failed, command dropped.")
            return
        }
        enqueueDataFrame(
            channel: MiWearProtocol.chPb,
            opcode: MiWearProtocol.opEncrypted,
            payload: encrypted,
            tier: highPriority ? .control : .bulk
        )
    }

    /// Enqueues one bulk Vela v5 encrypted command and waits for Mi Band 9's transport `pktAck(seq)`
    /// so iOS BLE `writeWithoutResponse` never overruns Vela's `miwear_ble` / `interconnect` heap.
    func sendEncryptedBulkAndAwaitAck(_ plain: Data, timeoutNs: UInt64 = 180_000_000) async -> Bool {
        guard isAuthenticated, activePeripheral != nil, charTx5F != nil, let keys = sessionKeys else {
            return false
        }
        guard let encrypted = MiWearProtocol.aes128Ctr(key: keys.encKey, data: plain) else {
            appendLog("BLE V2: AES-128-CTR encryption failed, bulk command dropped.")
            return false
        }
        let waiter = BulkPacketAckWaiter(owner: self)
        bulkAckWaiters[waiter.id] = waiter
        return await waiter.wait { [weak self] box in
            guard let self else {
                box.finish(false)
                return
            }
            self.enqueueDataFrame(
                channel: MiWearProtocol.chPb,
                opcode: MiWearProtocol.opEncrypted,
                payload: encrypted,
                tier: .bulk,
                onFrameSent: { [weak self, weak box] seq in
                    guard let self, let box else { return }
                    box.assignedSeq = seq
                    if self.recentAckedSeqs.contains(seq) {
                        self.recentAckedSeqs.removeAll { $0 == seq }
                        box.finish(true)
                    } else {
                        box.armTimeout(nanoseconds: timeoutNs)
                    }
                },
                onDropped: { [weak box] in
                    box?.finish(false)
                }
            )
        }
    }

    private func beginAuthHandshake() {
        guard pendingAuthKey != nil, charRx5E != nil, charTx5F != nil else { return }
        txSeq = 2
        authStage = .waitSessionConfig
        connectionStatus = "Authenticating..."
        appendLog("BLE V2: sending SessionConfig...")
        writeRaw(MiWearProtocol.sessionConfigFrame)
    }

    private func handleIncomingFrame(_ frame: MiWearProtocol.Frame) {
        if frame.type == MiWearProtocol.pktAck {
            ackCount += 1
            let matched = bulkAckWaiters.values.filter { $0.assignedSeq == frame.seq }
            if matched.isEmpty {
                if !recentAckedSeqs.contains(frame.seq) {
                    if recentAckedSeqs.count >= 16 {
                        recentAckedSeqs.removeFirst()
                    }
                    recentAckedSeqs.append(frame.seq)
                }
            } else {
                for waiter in matched {
                    waiter.finish(true)
                }
            }
            return
        }
        if isInstallingRpk && frame.type != MiWearProtocol.pktData {
            appendLog("RPK diag: frame type=\(frame.type) body=\(hex(frame.body))")
        }

        if frame.type == MiWearProtocol.pktData {
            // Auto-ACK every incoming data frame ahead of bulk map uploads so the band never floods retries
            writeRaw(MiWearProtocol.encodeAck(seq: frame.seq), tier: .ack)
        }

        switch authStage {
        case .waitSessionConfig:
            if frame.type == MiWearProtocol.pktSessionConfig {
                appendLog("BLE V2: SessionConfig reply \(hex(frame.body))")
                var rng = Data(count: 16)
                let rngStatus = rng.withUnsafeMutableBytes { buf -> OSStatus in
                    guard let base = buf.baseAddress else { return errSecMemoryError }
                    return SecRandomCopyBytes(kSecRandomDefault, 16, base)
                }
                guard rngStatus == errSecSuccess else {
                    if let peripheral = activePeripheral { drop(peripheral) }
                    connectionStatus = "Auth RNG Failed"
                    appendLog("BLE V2: SecRandomCopyBytes failed (\(rngStatus)).")
                    return
                }
                phoneNonce = rng
                let step1 = MiWearProtocol.buildAuthStep1(phoneNonce: phoneNonce)
                authStage = .waitWatchNonce
                appendLog("BLE V2: sending Auth Step 1 (seq=0)...")
                enqueueDataFrame(
                    fixedSeq: 0,
                    channel: MiWearProtocol.chPb,
                    opcode: MiWearProtocol.opPlain,
                    payload: step1,
                    tier: .control
                )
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
                // Retrying with the same key cannot succeed.
                if let peripheral = activePeripheral { drop(peripheral) }
                connectionStatus = "Auth Key Mismatch"
                appendLog("Watch HMAC mismatch, check the Mi Fitness folder.")
                return
            }
            sessionKeys = keys
            // Experiment: once the iOS bond exists, try identifying as Android (0).
            let asAndroid = forceAndroid || UserDefaults.standard.bool(forKey: "identify_as_android")
            appendLog("BLE V2: identifying as \(asAndroid ? "Android" : "iOS")")
            let step2 = MiWearProtocol.buildAuthStep2(
                keys: keys,
                phoneNonce: phoneNonce,
                watchNonce: watchNonce,
                phoneModel: UIDevice.current.model,
                region: "ID",
                deviceType: asAndroid ? 0 : 1
            )
            authStage = .waitConfirm
            appendLog("BLE V2: Watch HMAC VALID! Sending Auth Step 2 (seq=1)...")
            enqueueDataFrame(
                fixedSeq: 1,
                channel: MiWearProtocol.chPb,
                opcode: MiWearProtocol.opPlain,
                payload: step2,
                tier: .control
            )

        case .waitConfirm:
            guard frame.type == MiWearProtocol.pktData else { return }
            authStage = .authenticated
            isAuthenticated = true
            connectionStatus = "Mi Band 9 Connected"
            if let id = activePeripheral?.identifier {
                UserDefaults.standard.set(id.uuidString, forKey: Self.lastBandKey)
            }
            appendLog("BLE V2: AUTH OK! Fetching RpkList...")
            sendEncryptedCommand(MiWearProtocol.buildCommand(type: 20, subtype: 0))
            sendEncryptedCommand(MiWearProtocol.buildCommand(type: 2, subtype: 1))
            sendEncryptedCommand(MiWearProtocol.buildCommand(type: 2, subtype: 2))

        case .authenticated:
            guard frame.type == MiWearProtocol.pktData,
                  let data = MiWearProtocol.unpackData(frame.body),
                  let keys = sessionKeys else { return }
            let decoded: Data
            if data.opcode == MiWearProtocol.opEncrypted {
                guard let decrypted = MiWearProtocol.aes128Ctr(key: keys.decKey, data: data.payload) else {
                    appendLog("BLE V2: AES-128-CTR decryption failed, frame dropped.")
                    return
                }
                decoded = decrypted
            } else {
                decoded = data.payload
            }
            if let event = MiBandNavStreamer.parseBandProtocolEvent(from: decoded) {
                switch event {
                case let .command(action):
                    appendLog("Band cmd: \(action)")
                    onBandCommand?(action)
                    onBandEvent?(event)
                case let .hello(width, height, version):
                    bandScreenWidth = width
                    bandScreenHeight = height
                    appendLog("Band hello: \(width)x\(height) v\(version.isEmpty ? "?" : version)")
                    onBandEvent?(event)
                case let .visibility(visible):
                    bandVisible = visible
                    appendLog("Band visibility: \(visible ? "shown" : "hidden")")
                    onBandEvent?(event)
                case let .frameAck(frameId, ok, missing):
                    let handledInline = streamer.didReceiveFrameAck(frameId: frameId, ok: ok, missing: missing)
                    if ok || !handledInline {
                        onBandEvent?(event)
                    }
                case .pan, .recenter:
                    onBandEvent?(event)
                }
                return
            }
            let cmd = MiWearProtocol.parsePb(decoded)
            if isInstallingRpk, cmd.firstVarint(1) != 8 {
                appendLog("RPK diag: rx \(hex(decoded))")
            }
            if cmd.firstVarint(1) == 2 {
                readSystemInfo(cmd)
            }
            if cmd.firstVarint(1) == 20, let rpkMsg = cmd.firstBytes(22).map(MiWearProtocol.parsePb) {
                if let rpkList = rpkMsg.firstBytes(1).map(MiWearProtocol.parsePb) {
                    var seenPackages = Set<String>()
                    if let items = rpkList.bytes[1] {
                        for raw in items {
                            let item = MiWearProtocol.parsePb(raw)
                            if let pkg = item.firstString(1), let fp = item.firstBytes(2) {
                                appFingerprints[pkg] = fp
                                seenPackages.insert(pkg)
                            }
                        }
                    }
                    if !seenPackages.isEmpty && !seenPackages.contains(NavilConstants.bandPackage) {
                        clearInstalledRpkVersion()
                    }
                    appendLog("RpkList: \(appFingerprints.keys.sorted().joined(separator: ", "))")
                    installer.didReceiveRpkList()
                }
                if let startMsg = rpkMsg.firstBytes(3).map(MiWearProtocol.parsePb),
                   let cmdVal = startMsg.firstVarint(1) {
                    installer.didReceiveInstallStart(code: Int(cmdVal))
                }
            } else if cmd.firstVarint(1) == 22 {
                installer.didReceiveDataUploadAck()
            } else if cmd.firstVarint(1) == 4, let face = cmd.firstBytes(6).map(MiWearProtocol.parsePb) {
                if cmd.firstVarint(2) == 4 {
                    installer.didReceiveWatchfaceInstallStatus(Int(face.firstVarint(5) ?? 0))
                } else if let list = face.firstBytes(1).map(MiWearProtocol.parsePb) {
                    let ids = (list.bytes[1] ?? []).compactMap { MiWearProtocol.parsePb($0).firstString(1) }
                    installer.didReceiveWatchfaceList(ids)
                }
            }

        case .idle:
            break
        }
    }

    private func hex(_ data: Data) -> String {
        data.prefix(256).map { String(format: "%02x", $0) }.joined()
    }

    /// Battery (system 2/1) and firmware version (system 2/2) replies.
    private func readSystemInfo(_ cmd: MiWearProtocol.PbMessage) {
        guard let system = cmd.firstBytes(4).map(MiWearProtocol.parsePb) else { return }
        if cmd.firstVarint(2) == 1,
           let power = system.firstBytes(2).map(MiWearProtocol.parsePb),
           let battery = power.firstBytes(1).map(MiWearProtocol.parsePb),
           let level = battery.firstVarint(1), level <= 100 {
            batteryPercent = Int(level)
        }
        if cmd.firstVarint(2) == 2,
           let info = (system.firstBytes(3) ?? system.firstBytes(2)).map(MiWearProtocol.parsePb),
           let firmware = info.firstString(2) ?? info.firstString(3) {
            firmwareVersion = firmware
        }
    }

    func appendLog(_ message: String) {
        NSLog("NavilLog %@", message)
        logs.insert("[\(Self.logTimeFormatter.string(from: Date()))] \(message)", at: 0)
        if logs.count > 200 { logs.removeLast() }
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
            guard peripheral === activePeripheral else { return }
            reconnectAttempt = 0
            stopScan()
            watchHandshake(peripheral)
            connectedDeviceName = peripheral.name ?? "Xiaomi Band"
            connectionStatus = "Discovering GATT..."
            discoveredServices.removeAll()
            charRx5E = nil
            charTx5F = nil
            peripheral.discoverServices([svcFE95])
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor [weak self] in
            guard let self, peripheral === self.activePeripheral else { return }
            self.appendLog("Connection failed: \(error?.localizedDescription ?? "unknown")")
            self.activePeripheral = nil
            self.resetLink()
            self.connectionStatus = "Connect Failed"
            self.reconnectTask?.cancel()
            self.reconnectTask = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                guard !Task.isCancelled, let self, self.activePeripheral == nil else { return }
                self.connectDirectly()
            }
        }
    }

    nonisolated func centralManager(_ central: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: Error?) {
        Task { @MainActor in
            // Disconnects we asked for have already cleared `activePeripheral`.
            guard peripheral === activePeripheral else { return }
            appendLog("Band disconnected: \(error?.localizedDescription ?? "no error")")
            resetLink()
            connectionStatus = "Band Disconnected"
            // A pending connect never times out and also completes while the app is in the background.
            if centralManager.state == .poweredOn {
                let delaySeconds = min(Self.maxReconnectBackoffSeconds, pow(2.0, Double(reconnectAttempt)))
                reconnectAttempt = min(reconnectAttempt + 1, 6)
                appendLog("Reconnecting in \(Int(delaySeconds))s...")
                reconnectTask?.cancel()
                reconnectTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: UInt64(delaySeconds * 1_000_000_000))
                    guard !Task.isCancelled, let self,
                          self.activePeripheral === peripheral,
                          self.centralManager.state == .poweredOn else { return }
                    self.connect(peripheral: peripheral)
                }
            }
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
                    if !loggedMaxWriteLength {
                        loggedMaxWriteLength = true
                        appendLog("BLE TX maxWriteWithoutResponse=\(peripheral.maximumWriteValueLength(for: .withoutResponse))B")
                    }
                }
            }
            if charRx5E != nil && charTx5F != nil {
                beginAuthHandshake()
            }
        }
    }

    nonisolated func peripheralIsReady(toSendWriteWithoutResponse peripheral: CBPeripheral) {
        if Thread.isMainThread {
            MainActor.assumeIsolated {
                flushWriteQueue()
            }
        } else {
            Task { @MainActor in
                flushWriteQueue()
            }
        }
    }

    nonisolated func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: Error?) {
        guard error == nil, characteristic.uuid == char5EUUID, let chunk = characteristic.value else { return }
        Task { @MainActor in
            rxBuffer.append(chunk)
            let result = MiWearProtocol.parseFrames(from: rxBuffer)
            rxBuffer = result.remainder
            if rxBuffer.count > Self.maxRxBufferBytes {
                rxBuffer = Data(rxBuffer.suffix(Self.maxRxBufferBytes))
            }
            for frame in result.frames {
                handleIncomingFrame(frame)
            }
        }
    }
}
