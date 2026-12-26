import Foundation

/// Streams maneuver vectors and chunked JPEG frames to the band app.
@MainActor
final class MiBandNavStreamer {
    private unowned let link: MiBandBLEManager
    private var frameCounter: Int = 1
    private var lastVector = ""
    private var lastVectorDate = Date.distantPast
    private var isSendingFrame: Bool = false

    init(link: MiBandBLEManager) {
        self.link = link
    }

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
        offRoute: Bool = false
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
            "offRoute": offRoute
        ]
        if !statusText.isEmpty {
            obj["statusText"] = statusText
        }
        if progress >= 0 {
            obj["progress"] = progress
        }
        return obj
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
        offRoute: Bool
    ) -> String {
        "\(speedKmh)|\(distance)|\(street)|\(maneuver)|\(orientation)|\(statusText)|\(progress)|\(sleep)|\(offRoute)"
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
        offRoute: Bool = false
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
            offRoute: offRoute
        )
        if !vibrate && state == lastVector && Date().timeIntervalSince(lastVectorDate) < 5 { return }
        lastVector = state
        lastVectorDate = Date()

        let statusCmd = MiWearProtocol.buildThirdPartyAppStatus(packageName: packageName, fingerprint: fp, status: 1)
        link.sendEncryptedCommand(statusCmd)

        let obj = Self.buildVectorPayload(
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
            offRoute: offRoute
        )
        guard let json = try? JSONSerialization.data(withJSONObject: obj) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        link.sendEncryptedCommand(msgCmd)
    }

    func sendNavIdle(packageName: String = NavilConstants.bandPackage) {
        link.latestDarkMapImage = nil
        lastVector = ""
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return }
        guard let json = try? JSONSerialization.data(withJSONObject: ["type": "idle"]) else { return }
        let msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: json)
        link.sendEncryptedCommand(msgCmd)
        link.appendLog("Band set to standby.")
    }

    func launchBandApp(packageName: String = NavilConstants.bandPackage, uri: String = "/pages/index") {
        guard link.isAuthenticated, !link.isInstallingRpk, let fp = link.appFingerprints[packageName] else { return }
        let cmd = MiWearProtocol.buildThirdPartyLaunchApp(packageName: packageName, fingerprint: fp, uri: uri)
        link.sendEncryptedCommand(cmd)
        link.appendLog("Opening Navil on Mi Band 9 (\(uri))...")
    }

    func sendNavFrame(packageName: String = NavilConstants.bandPackage, jpegData: Data) async {
        guard link.isAuthenticated, !link.isInstallingRpk, !isSendingFrame, let fp = link.appFingerprints[packageName] else { return }
        isSendingFrame = true
        defer { isSendingFrame = false }
        let b64 = jpegData.base64EncodedString()
        let chunkSize = 480
        let total = (b64.count + chunkSize - 1) / chunkSize
        let id = frameCounter
        let started = Date()
        frameCounter += 1

        func sendJson(_ obj: [String: Any]) {
            guard let data = try? JSONSerialization.data(withJSONObject: obj) else { return }
            link.sendEncryptedCommand(MiWearProtocol.buildThirdPartyMessage(packageName: packageName, fingerprint: fp, content: data))
        }

        sendJson(["type": "jb", "id": id, "n": total])
        try? await Task.sleep(nanoseconds: 40_000_000)

        let chars = Array(b64)
        for i in 0..<total {
            guard link.isAuthenticated, !link.isInstallingRpk, !Task.isCancelled else { return }
            let start = i * chunkSize
            let end = min(start + chunkSize, chars.count)
            sendJson(["type": "jc", "id": id, "i": i, "d": String(chars[start..<end])])
            try? await Task.sleep(nanoseconds: 40_000_000)
            // Sleeping alone lets chunks pile up on a slow link and reach the band in a burst.
            while link.hasPendingWrites && link.isAuthenticated && !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
        }
        try? await Task.sleep(nanoseconds: 60_000_000)
        link.appendLog("Frame #\(id) sent (\(jpegData.count)B JPEG, \(total) chunks, \(String(format: "%.1f", Date().timeIntervalSince(started))) s)")
    }
}
