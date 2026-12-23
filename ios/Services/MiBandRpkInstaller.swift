import Foundation

/// Uploads the bundled .rpk over the BLE V2 Mass channel (ch=2), removing the old version first.
@MainActor
final class MiBandRpkInstaller {
    private unowned let link: MiBandBLEManager
    private var rpkListContinuation: CheckedContinuation<Bool, Never>?
    private var rpkApprovalContinuation: CheckedContinuation<Int?, Never>?
    private var dataUploadAckContinuation: CheckedContinuation<Bool, Never>?
    private var watchfaceStatusContinuation: CheckedContinuation<Int?, Never>?
    private var watchfaceListContinuation: CheckedContinuation<[String], Never>?

    init(link: MiBandBLEManager) {
        self.link = link
    }

    // MARK: - Replies routed in by MiBandBLEManager

    func didReceiveRpkList() {
        guard let pending = rpkListContinuation else { return }
        rpkListContinuation = nil
        pending.resume(returning: true)
    }

    func didReceiveInstallStart(code: Int) {
        guard let pending = rpkApprovalContinuation else { return }
        rpkApprovalContinuation = nil
        pending.resume(returning: code)
    }

    func didReceiveDataUploadAck() {
        guard let pending = dataUploadAckContinuation else { return }
        dataUploadAckContinuation = nil
        pending.resume(returning: true)
    }

    // MARK: - Install

    func install(packageId: String = NavilConstants.bandPackage, maxAttempts: Int = 2) async {
        guard link.isAuthenticated, link.hasSessionKeys else {
            let msg = "Connect Mi Band 9 first before installing RPK."
            link.rpkStatus = msg
            link.appendLog(msg)
            return
        }
        guard !link.isInstallingRpk else { return }
        guard let url = Bundle.main.url(forResource: NavilConstants.rpkResourceName, withExtension: "rpk"),
              let rpkData = try? Data(contentsOf: url),
              !rpkData.isEmpty else {
            let msg = "Bundled navil.rpk not found."
            link.rpkStatus = msg
            link.appendLog(msg)
            return
        }

        guard !UserDefaults.standard.bool(forKey: "identify_as_android") else {
            let msg = "Turn off Identify as Android and reconnect before installing."
            link.rpkStatus = msg
            link.appendLog(msg)
            return
        }

        link.isInstallingRpk = true
        link.rpkStatus = "Installing RPK..."
        defer { link.isInstallingRpk = false }

        let attempts = max(1, maxAttempts)
        for attempt in 1...attempts {
            if attempt > 1 {
                link.appendLog("RPK: retrying (\(attempt)/\(attempts))...")
                link.rpkStatus = "Retrying (\(attempt)/\(attempts))..."
                try? await Task.sleep(nanoseconds: 900_000_000)
                guard link.isAuthenticated, link.hasSessionKeys else { break }
            }

            link.appendLog("RPK: pre-warm list (\(rpkData.count)B, pkg=\(packageId))...")
            // Never remove anything unless the band is answering app commands.
            guard await refreshRpkListAndWait(timeoutNs: 5_000_000_000) else {
                let msg = "RPK failed: the band did not send its app list. Nothing was removed."
                link.rpkStatus = msg
                link.appendLog(msg)
                continue
            }

            // Clean up the diagnostic copy installed under a second package name.
            let testPackage = "com.bandnav.band2"
            if let testFp = link.appFingerprints[testPackage] {
                link.appendLog("RPK: removing test app (\(testPackage))...")
                link.sendEncryptedCommand(MiWearProtocol.buildThirdPartyRemoveApp(packageName: testPackage, fingerprint: testFp))
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                link.appFingerprints.removeValue(forKey: testPackage)
            }

            // Mi Band 9 FW 2.3.98 ignores in-place overwrites; remove the old RPK first.
            if let oldFp = link.appFingerprints[packageId] {
                link.appendLog("RPK: removing previous version (\(packageId))...")
                link.sendEncryptedCommand(MiWearProtocol.buildThirdPartyRemoveApp(packageName: packageId, fingerprint: oldFp))
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                link.appFingerprints.removeValue(forKey: packageId)
                await refreshRpkListAndWait(timeoutNs: 5_000_000_000)
            }

            let (blob, md5) = MiWearProtocol.buildMassBlob(data: rpkData, dataType: 64)
            link.sendEncryptedCommand(MiWearProtocol.buildRpkInstallRequest(packageId: packageId, fileSize: rpkData.count))
            link.appendLog("RPK: waiting for rpkInstallStart...")

            guard let approved = await waitForRpkApproval(timeoutNs: 10_000_000_000) else {
                let msg = "Timeout waiting for rpkInstallStart."
                link.rpkStatus = msg
                link.appendLog(msg)
                continue
            }
            guard approved == 0 else {
                let msg = "Band rejected RPK install (cmd=\(approved))."
                link.rpkStatus = msg
                link.appendLog(msg)
                continue
            }

            link.appendLog("RPK: approved (cmd=0). Sending DataUploadRequest...")
            link.sendEncryptedCommand(MiWearProtocol.buildDataUploadRequest(md5: md5, fileSize: rpkData.count, dataType: 64))

            guard await waitForDataUploadAck(timeoutNs: 8_000_000_000) else {
                let msg = "Timeout waiting for DataUploadAck."
                link.rpkStatus = msg
                link.appendLog(msg)
                continue
            }

            let total = await upload(blob: blob, label: "RPK")

            link.appendLog("RPK: upload done. Verifying on band...")
            defer { link.appendLog("RPK diag: band ACKs=\(link.ackCount) for \(total) chunks") }
            link.rpkStatus = "Verifying on band..."
            try? await Task.sleep(nanoseconds: 2_500_000_000)
            link.appFingerprints.removeValue(forKey: packageId)
            await refreshRpkListAndWait(timeoutNs: 5_000_000_000)
            guard link.appFingerprints[packageId] != nil else {
                let msg = "RPK failed: \(packageId) is not in the band app list after upload."
                link.rpkStatus = msg
                link.appendLog(msg)
                continue
            }
            let okMsg = "RPK OK (\(total) chunks) | Apps(\(link.appFingerprints.count))"
            link.rpkStatus = okMsg
            link.appendLog(okMsg)
            return
        }
    }

    /// Sends a mass blob in 512-byte chunks and returns the chunk count.
    private func upload(blob: Data, label: String) async -> Int {
        let fragSize = 512
        let total = (blob.count + fragSize - 1) / fragSize
        link.appendLog("\(label): uploading \(total) chunks (\(blob.count)B, frag=\(fragSize)) via ch=2...")
        link.ackCount = 0
        for i in 0..<total {
            let start = i * fragSize
            let end = min(start + fragSize, blob.count)
            let part = blob.subdata(in: start..<end)

            var pkt = Data(capacity: 4 + part.count)
            var totalLE = UInt16(total).littleEndian
            var seqLE = UInt16(i + 1).littleEndian
            pkt.append(Data(bytes: &totalLE, count: 2))
            pkt.append(Data(bytes: &seqLE, count: 2))
            pkt.append(part)

            link.sendMassPacket(pkt)
            while link.hasPendingWrites && link.isAuthenticated {
                try? await Task.sleep(nanoseconds: 10_000_000)
            }
            guard link.isAuthenticated else { break }
            if i == 0 || (i + 1) % 10 == 0 || i == total - 1 {
                link.rpkStatus = "Uploading \(i + 1)/\(total)..."
                link.appendLog("\(label): chunk \(i + 1)/\(total)")
            }
            try? await Task.sleep(nanoseconds: 90_000_000)
        }
        return total
    }

    // MARK: - Watchface

    func didReceiveWatchfaceInstallStatus(_ status: Int) {
        guard let pending = watchfaceStatusContinuation else { return }
        watchfaceStatusContinuation = nil
        pending.resume(returning: status)
    }

    func didReceiveWatchfaceList(_ ids: [String]) {
        guard let pending = watchfaceListContinuation else { return }
        watchfaceListContinuation = nil
        pending.resume(returning: ids)
    }

    /// Uploads the bundled navil.face and makes it the active watchface.
    func installWatchface() async {
        guard link.isAuthenticated, link.hasSessionKeys else {
            report("Connect Mi Band 9 first before installing the watchface.")
            return
        }
        guard !link.isInstallingRpk else { return }
        guard let url = Bundle.main.url(forResource: "navil", withExtension: "face"),
              let face = try? Data(contentsOf: url), !face.isEmpty else {
            report("Bundled navil.face not found.")
            return
        }

        // Like the app list, watchface commands get no reply in Android mode.
        guard !UserDefaults.standard.bool(forKey: "identify_as_android") else {
            report("Turn off Identify as Android and reconnect before installing.")
            return
        }

        link.isInstallingRpk = true
        defer { link.isInstallingRpk = false }
        let id = NavilConstants.watchfaceId

        // Remove an older copy so the band accepts the new one.
        link.sendEncryptedCommand(MiWearProtocol.buildWatchfaceId(subtype: 2, id: id))
        try? await Task.sleep(nanoseconds: 1_500_000_000)

        report("Watchface: requesting install (\(face.count)B)...")
        link.sendEncryptedCommand(MiWearProtocol.buildWatchfaceInstallStart(id: id, size: face.count))
        guard let status = await waitForWatchfaceStatus(timeoutNs: 10_000_000_000) else {
            report("Watchface failed: no reply to the install request.")
            return
        }
        guard status == 0 else {
            report("Watchface failed: band status \(status). Switch to another watchface and retry.")
            return
        }

        let (blob, md5) = MiWearProtocol.buildMassBlob(data: face, dataType: 16)
        link.sendEncryptedCommand(MiWearProtocol.buildDataUploadRequest(md5: md5, fileSize: face.count, dataType: 16))
        guard await waitForDataUploadAck(timeoutNs: 8_000_000_000) else {
            report("Watchface failed: timeout waiting for DataUploadAck.")
            return
        }
        _ = await upload(blob: blob, label: "Watchface")

        link.rpkStatus = "Verifying on band..."
        try? await Task.sleep(nanoseconds: 2_500_000_000)
        link.sendEncryptedCommand(MiWearProtocol.buildWatchfaceId(subtype: 1, id: id))
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        let ids = await requestWatchfaceList(timeoutNs: 5_000_000_000)
        report(ids.contains(id) ? "Watchface OK" : "Watchface failed: not in the band list after upload.")
    }

    private func report(_ message: String) {
        link.rpkStatus = message
        link.appendLog(message)
    }

    private func waitForWatchfaceStatus(timeoutNs: UInt64) async -> Int? {
        await withCheckedContinuation { (cont: CheckedContinuation<Int?, Never>) in
            watchfaceStatusContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: timeoutNs)
                guard let self, let pending = self.watchfaceStatusContinuation else { return }
                self.watchfaceStatusContinuation = nil
                pending.resume(returning: nil)
            }
        }
    }

    private func requestWatchfaceList(timeoutNs: UInt64) async -> [String] {
        link.sendEncryptedCommand(MiWearProtocol.buildCommand(type: 4, subtype: 0))
        return await withCheckedContinuation { (cont: CheckedContinuation<[String], Never>) in
            watchfaceListContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: timeoutNs)
                guard let self, let pending = self.watchfaceListContinuation else { return }
                self.watchfaceListContinuation = nil
                pending.resume(returning: [])
            }
        }
    }

    /// True when the band answered with its app list before the timeout.
    @discardableResult
    private func refreshRpkListAndWait(timeoutNs: UInt64) async -> Bool {
        link.sendEncryptedCommand(MiWearProtocol.buildCommand(type: 20, subtype: 0))
        return await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            rpkListContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: timeoutNs)
                guard let self, let pending = self.rpkListContinuation else { return }
                self.rpkListContinuation = nil
                pending.resume(returning: false)
            }
        }
    }

    private func waitForRpkApproval(timeoutNs: UInt64) async -> Int? {
        await withCheckedContinuation { (cont: CheckedContinuation<Int?, Never>) in
            rpkApprovalContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: timeoutNs)
                guard let self, let pending = self.rpkApprovalContinuation else { return }
                self.rpkApprovalContinuation = nil
                pending.resume(returning: nil)
            }
        }
    }

    private func waitForDataUploadAck(timeoutNs: UInt64) async -> Bool {
        await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            dataUploadAckContinuation = cont
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: timeoutNs)
                guard let self, let pending = self.dataUploadAckContinuation else { return }
                self.dataUploadAckContinuation = nil
                pending.resume(returning: false)
            }
        }
    }
}
