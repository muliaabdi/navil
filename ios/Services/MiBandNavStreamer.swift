import Foundation

/// Streams maneuver vectors and chunked JPEG frames to the band app.
@MainActor
final class MiBandNavStreamer {
    private unowned let link: MiBandBLEManager
    private var frameCounter: Int = 1
    private var lastVector = ""
    private var lastVectorDate = Date.distantPast
    private var lastStatusDate = Date.distantPast
    private static let statusKeepaliveInterval: TimeInterval = 20.0
    private var lastSentFullState: [String: Any]?
    private var deltaTickCount: Int = 0
    private static let fullSnapshotInterval = 10
    private static let stickyKeys = [
        "street", "orientation", "unit", "phoneBat", "gpsOk",
        "ttsMuted", "arrowsOnly", "nextManeuver", "nextDistance",
        "roundaboutExit", "statusText"
    ]
    enum BandProtocolEvent: Equatable {
        case command(String)
        case hello(width: Int, height: Int, version: String)
        case visibility(Bool)
        case frameAck(frameId: Int, ok: Bool, missing: [Int])
        case pan(dx: Int, dy: Int)
        case recenter
    }

    private enum FrameWriteAckResult {
        case confirmed
        case missing([Int])
        case timedOut
        case cancelled
    }

    @MainActor
    private final class FrameWriteAckWaiter {
        let frameId: Int
        private var continuation: CheckedContinuation<FrameWriteAckResult, Never>?
        private var timeoutTask: Task<Void, Never>?
        private var finished = false

        init(frameId: Int) {
            self.frameId = frameId
        }

        func wait(timeoutNs: UInt64) async -> FrameWriteAckResult {
            await withTaskCancellationHandler {
                await withCheckedContinuation { (cont: CheckedContinuation<FrameWriteAckResult, Never>) in
                    if finished || Task.isCancelled {
                        finished = true
                        cont.resume(returning: .cancelled)
                        return
                    }
                    continuation = cont
                    timeoutTask = Task { @MainActor [weak self] in
                        try? await Task.sleep(nanoseconds: timeoutNs)
                        guard !Task.isCancelled else { return }
                        self?.finish(.timedOut)
                    }
                }
            } onCancel: {
                Task { @MainActor [weak self] in
                    self?.finish(.cancelled)
                }
            }
        }

        func finish(_ result: FrameWriteAckResult) {
            guard !finished else { return }
            finished = true
            timeoutTask?.cancel()
            timeoutTask = nil
            guard let pending = continuation else { return }
            continuation = nil
            pending.resume(returning: result)
        }
    }

    private var frameGeneration: Int = 0
    private var lastUploadedJpeg: Data?
    private var lastFrameId: Int = -1
    private var lastFrameChunks: [String] = []
    private var isTransmittingFrame = false
    private var frameWriteAckWaiter: FrameWriteAckWaiter?
    private static let maxRetransmitChunks = 8
    private static let maxInlineRetransmitAttempts = 2
    private static let minBulkChunkIntervalSeconds: TimeInterval = 0.035

    func resetStatusKeepalive() {
        lastStatusDate = .distantPast
        lastSentFullState = nil
        deltaTickCount = 0
        lastUploadedJpeg = nil
        frameGeneration += 1
        cancelFrameWriteAckWaiter()
    }

    private func cancelFrameWriteAckWaiter() {
        let active = frameWriteAckWaiter
        frameWriteAckWaiter = nil
        active?.finish(.cancelled)
    }

    /// Routes band `{ type: "ack", id, ok, miss }` into any active upload awaiting post-write confirmation.
    /// Returns `true` when consumed by an active `sendNavFrame` waiter.
    @discardableResult
    func didReceiveFrameAck(frameId: Int, ok: Bool, missing: [Int]) -> Bool {
        guard let waiter = frameWriteAckWaiter, waiter.frameId == frameId else {
            return false
        }
        frameWriteAckWaiter = nil
        waiter.finish(ok ? .confirmed : .missing(missing))
        return true
    }

    init(link: MiBandBLEManager) {
        self.link = link
    }

    private static let cmdActionRegex = try? NSRegularExpression(pattern: #""action"\s*:\s*"([a-z_]+)""#)

    static func buildVectorPayload(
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
    ) -> [String: Any] {
        let vibValue: Any = vibrateMode ?? (vibrate ? "short" : false)
        var obj: [String: Any] = [
            "type": "vec",
            "speed": speedKmh,
            "distance": distance,
            "street": street,
            "maneuver": maneuver,
            "vibrate": vibValue,
            "orientation": orientation,
            "sleep": sleep,
            "offRoute": offRoute,
            "unit": unit,
            "overspeed": overspeed,
            "arrowsOnly": arrowsOnly,
            "phoneBat": phoneBat,
            "gpsOk": gpsOk,
            "ttsMuted": ttsMuted
        ]
        if !statusText.isEmpty {
            obj["statusText"] = statusText
        }
        if progress >= 0 {
            obj["progress"] = progress
        }
        if roundaboutExit > 0 {
            obj["roundaboutExit"] = roundaboutExit
        }
        if !nextManeuver.isEmpty {
            obj["nextManeuver"] = nextManeuver
        }
        if !nextDistance.isEmpty {
            obj["nextDistance"] = nextDistance
        }
        return obj
    }

    static func buildIdlePayload(phoneBat: Int = -1, gpsOk: Bool = false) -> [String: Any] {
        [
            "type": "idle",
            "phoneBat": phoneBat,
            "gpsOk": gpsOk
        ]
    }

    static func buildCallPayload(state: String, caller: String, app: String) -> [String: Any] {
        [
            "type": "call",
            "state": state,
            "caller": caller,
            "app": app
        ]
    }

    static func extractBandCommandAction(from decodedData: Data) -> String? {
        if case let .command(action) = parseBandProtocolEvent(from: decodedData) {
            return action
        }
        return nil
    }

    static func parseBandProtocolEvent(from decodedData: Data) -> BandProtocolEvent? {
        guard let text = String(data: decodedData, encoding: .utf8),
              let start = text.firstIndex(of: "{"),
              let end = text.lastIndex(of: "}"),
              start < end,
              let jsonData = text[start...end].data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: jsonData) as? [String: Any] else {
            return nil
        }
        let type = (obj["type"] as? String) ?? (obj["t"] as? String) ?? ""
        switch type {
        case "cmd":
            guard let action = (obj["action"] as? String)?.trimmingCharacters(in: .whitespaces),
                  !action.isEmpty,
                  action.range(of: #"^[a-z_]+$"#, options: .regularExpression) != nil else {
                return nil
            }
            return .command(action)
        case "hi":
            guard let rawW = obj["w"] as? Int, rawW > 0,
                  let rawH = obj["h"] as? Int, rawH > 0 else {
                return nil
            }
            let w = min(max(rawW, 120), 600)
            let h = min(max(rawH, 120), 800)
            let ver = (obj["ver"] as? String)?.trimmingCharacters(in: .whitespaces) ?? ""
            return .hello(width: w, height: h, version: ver)
        case "vis":
            guard let on = obj["on"] as? Bool else { return nil }
            return .visibility(on)
        case "ack":
            guard let id = obj["id"] as? Int, id >= 0 else { return nil }
            let ok = (obj["ok"] as? Bool) ?? true
            let miss = (obj["miss"] as? [Int])?.filter { $0 >= 0 } ?? []
            return .frameAck(frameId: id, ok: ok, missing: miss)
        case "pan":
            guard obj["dx"] != nil || obj["dy"] != nil else { return nil }
            let dx = min(max((obj["dx"] as? Int) ?? 0, -240), 240)
            let dy = min(max((obj["dy"] as? Int) ?? 0, -240), 240)
            return .pan(dx: dx, dy: dy)
        case "recenter":
            return .recenter
        default:
            return nil
        }
    }

    static func dedupSignature(
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        orientation: String,
        statusText: String,
        progress: Int,
        sleep: Bool,
        offRoute: Bool,
        unit: String = "km/h",
        overspeed: Bool = false,
        arrowsOnly: Bool = false,
        roundaboutExit: Int = 0,
        nextManeuver: String = "",
        nextDistance: String = "",
        phoneBat: Int = -1,
        gpsOk: Bool = false,
        ttsMuted: Bool = false
    ) -> String {
        "\(speedKmh)|\(distance)|\(street)|\(maneuver)|\(orientation)|\(statusText)|\(progress)|\(sleep)|\(offRoute)|\(unit)|\(overspeed)|\(arrowsOnly)|\(roundaboutExit)|\(nextManeuver)|\(nextDistance)|\(phoneBat)|\(gpsOk)|\(ttsMuted)"
    }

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
        guard link.isAuthenticated, !link.isInstallingRpk else {
            if !link.isAuthenticated { link.connectDirectly() }
            return
        }
        guard let fp = link.appFingerprints[packageName] else {
            link.sendEncryptedCommand(MiWearProtocol.buildCommand(type: 20, subtype: 0))
            link.appendLog("Fetching fingerprint for \(packageName)...")
            return
        }

        // Unchanged HUDs are skipped to spare BLE airtime; periodic resend covers a reopened band app.
        let state = Self.dedupSignature(
            speedKmh: speedKmh,
            distance: distance,
            street: street,
            maneuver: maneuver,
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
        if !vibrate && state == lastVector && Date().timeIntervalSince(lastVectorDate) < 5 { return }
        lastVector = state
        lastVectorDate = Date()

        let now = Date()
        if now.timeIntervalSince(lastStatusDate) >= Self.statusKeepaliveInterval {
            let statusCmd = MiWearProtocol.buildThirdPartyAppStatus(packageName: packageName, fingerprint: fp, status: 1)
            link.sendEncryptedCommand(statusCmd, highPriority: true)
            lastStatusDate = now
        }

        let fullObj = Self.buildVectorPayload(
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
        let obj: [String: Any]
        if let prev = lastSentFullState, !vibrate, deltaTickCount < Self.fullSnapshotInterval {
            var delta = fullObj
            for key in Self.stickyKeys {
                let prevVal = prev[key]
                let curVal = fullObj[key]
                if Self.valuesEqual(prevVal, curVal) {
                    delta.removeValue(forKey: key)
                } else if curVal == nil && prevVal != nil {
                    if key == "roundaboutExit" {
                        delta[key] = 0
                    } else {
                        delta[key] = ""
                    }
                }
            }
            obj = delta
            deltaTickCount += 1
        } else {
            obj = fullObj
            deltaTickCount = 1
        }
        lastSentFullState = fullObj
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        link.sendEncryptedCommand(msgCmd, highPriority: true)
    }

    private static func valuesEqual(_ a: Any?, _ b: Any?) -> Bool {
        switch (a, b) {
        case (nil, nil): return true
        case let (x as String, y as String): return x == y
        case let (x as Int, y as Int): return x == y
        case let (x as Bool, y as Bool): return x == y
        default: return false
        }
    }

    func sendNavIdle(packageName: String = NavilConstants.bandPackage, phoneBat: Int = -1, gpsOk: Bool = false) {
        link.latestDarkMapImage = nil
        lastVector = ""
        lastSentFullState = nil
        deltaTickCount = 0
        lastUploadedJpeg = nil
        frameGeneration += 1
        cancelFrameWriteAckWaiter()
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return }
        let obj = Self.buildIdlePayload(phoneBat: phoneBat, gpsOk: gpsOk)
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        link.sendEncryptedCommand(msgCmd, highPriority: true)
        link.appendLog("Band set to standby.")
    }

    func sendCallAlert(packageName: String = NavilConstants.bandPackage, state: String, caller: String, app: String) {
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return }
        let obj = Self.buildCallPayload(state: state, caller: caller, app: app)
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        link.sendEncryptedCommand(msgCmd, highPriority: true)
        link.appendLog("Call alert (\(state)): \(app) - \(caller)")
    }

    func launchBandApp(packageName: String = NavilConstants.bandPackage, uri: String = "/pages/index") {
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return }
        lastStatusDate = .distantPast
        lastSentFullState = nil
        deltaTickCount = 0
        lastUploadedJpeg = nil
        let cmd = MiWearProtocol.buildThirdPartyLaunchApp(packageName: packageName, fingerprint: fp, uri: uri)
        link.sendEncryptedCommand(cmd, highPriority: true)
        link.appendLog("Opening Navil on Mi Band 9 (\(uri))...")
    }

    func sendNavFrame(packageName: String = NavilConstants.bandPackage, jpegData: Data) async -> Bool {
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return false }
        if jpegData.count > NavilConstants.mapMaxBytes {
            link.appendLog("Map skipped: \(jpegData.count)B exceeds \(NavilConstants.mapMaxBytes)B cap")
            return false
        }
        if jpegData == lastUploadedJpeg { return true }
        frameGeneration += 1
        let gen = frameGeneration
        cancelFrameWriteAckWaiter()
        // Drop any unsequenced map chunks still queued from the superseded frame.
        link.clearPendingBulkWrites()
        while isTransmittingFrame && link.isAuthenticated && !Task.isCancelled && frameGeneration == gen {
            try? await Task.sleep(nanoseconds: 15_000_000)
        }
        while link.hasPendingBulkWrites && link.isAuthenticated && !Task.isCancelled && frameGeneration == gen {
            try? await Task.sleep(nanoseconds: 15_000_000)
        }
        guard frameGeneration == gen, !Task.isCancelled, link.isAuthenticated, !link.isInstallingRpk else { return false }
        isTransmittingFrame = true
        defer { isTransmittingFrame = false }

        let b64 = jpegData.base64EncodedString()
        let chunkSize = 480
        let total = (b64.count + chunkSize - 1) / chunkSize
        let id = frameCounter
        let started = Date()
        frameCounter += 1

        var chunks: [String] = []
        chunks.reserveCapacity(total)
        let utf8 = b64.utf8
        var chunkStart = utf8.startIndex
        for _ in 0..<total {
            let chunkEnd = utf8.index(chunkStart, offsetBy: chunkSize, limitedBy: utf8.endIndex) ?? utf8.endIndex
            chunks.append(String(b64[chunkStart..<chunkEnd]))
            chunkStart = chunkEnd
        }
        lastFrameId = id
        lastFrameChunks = chunks

        func sendPacedBulkJson(_ obj: [String: Any], minFloorSeconds: TimeInterval) async -> Bool {
            guard let data = try? JSONSerialization.data(withJSONObject: obj) else { return false }
            let packetStarted = Date()
            let cmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: data)
            let acked = await link.sendEncryptedBulkAndAwaitAck(cmd)
            guard acked, link.isAuthenticated, !link.isInstallingRpk, !Task.isCancelled, frameGeneration == gen else {
                return false
            }
            let elapsed = Date().timeIntervalSince(packetStarted)
            if elapsed < minFloorSeconds {
                try? await Task.sleep(nanoseconds: UInt64((minFloorSeconds - elapsed) * 1_000_000_000))
            }
            return link.isAuthenticated && !link.isInstallingRpk && !Task.isCancelled && frameGeneration == gen
        }

        // Arm the QuickApp post-write ACK waiter before the final chunk so fast replies never race.
        let initialWaiter = FrameWriteAckWaiter(frameId: id)
        frameWriteAckWaiter = initialWaiter

        guard await sendPacedBulkJson(["type": "jb", "id": id, "n": total], minFloorSeconds: 0.045) else {
            cancelFrameWriteAckWaiter()
            link.clearPendingBulkWrites()
            return false
        }

        for i in 0..<total {
            guard await sendPacedBulkJson(
                ["type": "jc", "id": id, "i": i, "d": chunks[i]],
                minFloorSeconds: Self.minBulkChunkIntervalSeconds
            ) else {
                cancelFrameWriteAckWaiter()
                link.clearPendingBulkWrites()
                return false
            }
        }

        // Wait for the band QuickApp to finish `file.writeArrayBuffer` (or request missing chunk retransmit)
        // before marking the frame complete and starting the post-upload cooldown.
        var activeWaiter = initialWaiter
        var retransmitAttempt = 0
        while true {
            let outcome = await activeWaiter.wait(timeoutNs: 1_500_000_000)
            guard frameGeneration == gen, !Task.isCancelled, link.isAuthenticated, !link.isInstallingRpk else {
                cancelFrameWriteAckWaiter()
                link.clearPendingBulkWrites()
                return false
            }
            switch outcome {
            case .confirmed, .timedOut:
                lastUploadedJpeg = jpegData
                try? await Task.sleep(nanoseconds: 50_000_000)
                link.appendLog("Map #\(id): \(String(format: "%.2f", Date().timeIntervalSince(started))) s, \(jpegData.count)B, \(total) chunks")
                return true
            case let .missing(missingIndices):
                guard retransmitAttempt < Self.maxInlineRetransmitAttempts else {
                    return false
                }
                retransmitAttempt += 1
                let valid = Array(Set(missingIndices.filter { $0 >= 0 && $0 < chunks.count }))
                    .sorted()
                    .prefix(Self.maxRetransmitChunks)
                guard !valid.isEmpty else { return false }
                let retryWaiter = FrameWriteAckWaiter(frameId: id)
                frameWriteAckWaiter = retryWaiter
                for idx in valid {
                    guard await sendPacedBulkJson(
                        ["type": "jc", "id": id, "i": idx, "d": chunks[idx]],
                        minFloorSeconds: Self.minBulkChunkIntervalSeconds
                    ) else {
                        cancelFrameWriteAckWaiter()
                        link.clearPendingBulkWrites()
                        return false
                    }
                }
                link.appendLog("Retransmitted \(valid.count) chunk(s) inline for frame #\(id): \(Array(valid))")
                activeWaiter = retryWaiter
            case .cancelled:
                return false
            }
        }
    }

    func retransmitFrameChunks(
        packageName: String = NavilConstants.bandPackage,
        frameId: Int,
        missingIndices: [Int]
    ) async {
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return }
        guard frameId == lastFrameId, !lastFrameChunks.isEmpty else { return }
        let gen = frameGeneration
        guard !isTransmittingFrame, !link.hasPendingBulkWrites else { return }
        let valid = Array(Set(missingIndices.filter { $0 >= 0 && $0 < lastFrameChunks.count })).sorted().prefix(Self.maxRetransmitChunks)
        guard !valid.isEmpty else { return }
        isTransmittingFrame = true
        defer { isTransmittingFrame = false }

        for i in valid {
            guard link.isAuthenticated, !link.isInstallingRpk, !Task.isCancelled, frameGeneration == gen, frameId == lastFrameId else {
                link.clearPendingBulkWrites()
                return
            }
            let obj: [String: Any] = ["type": "jc", "id": frameId, "i": i, "d": lastFrameChunks[i]]
            guard let data = try? JSONSerialization.data(withJSONObject: obj) else { continue }
            let packetStarted = Date()
            let cmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: data)
            let acked = await link.sendEncryptedBulkAndAwaitAck(cmd)
            guard acked, link.isAuthenticated, !link.isInstallingRpk, !Task.isCancelled, frameGeneration == gen, frameId == lastFrameId else {
                link.clearPendingBulkWrites()
                return
            }
            let elapsed = Date().timeIntervalSince(packetStarted)
            if elapsed < Self.minBulkChunkIntervalSeconds {
                try? await Task.sleep(nanoseconds: UInt64((Self.minBulkChunkIntervalSeconds - elapsed) * 1_000_000_000))
            }
        }
        link.appendLog("Retransmitted \(valid.count) chunk(s) for frame #\(frameId): \(Array(valid))")
    }
}
