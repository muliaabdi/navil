import Foundation

/// Reads Xiaomi pairing metadata (`encryptKey`, MAC address, device name) from a
/// user-selected `Mi Fitness` folder in the iOS Files app.
/// Read-only: never modifies files, never persists keys, never transmits keys externally.
enum MiFitnessKeyReader {
    private static let bookmarkDefaultsKey = "mi_fitness_folder_bookmark"
    private static let manualKeyDefaultsKey = "navil_manual_auth_key_hex"

    static func saveManualKey(_ rawHex: String) -> BandPairingInfo? {
        let cleaned = rawHex
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
            .filter { $0.isHexDigit }
        guard cleaned.count == 32 else { return nil }
        UserDefaults.standard.set(cleaned, forKey: manualKeyDefaultsKey)
        let preview = "\(cleaned.prefix(4))••••\(cleaned.suffix(4))"
        return BandPairingInfo(
            deviceName: "Xiaomi Smart Band 9",
            macAddress: nil,
            hasEncryptKey: true,
            encryptKeyHex: cleaned,
            encryptKeyPreview: preview,
            sourceFile: "Manual"
        )
    }

    static func loadManualKey() -> BandPairingInfo? {
        guard let key = UserDefaults.standard.string(forKey: manualKeyDefaultsKey), key.count == 32 else {
            return nil
        }
        let preview = "\(key.prefix(4))••••\(key.suffix(4))"
        return BandPairingInfo(
            deviceName: "Xiaomi Smart Band 9",
            macAddress: nil,
            hasEncryptKey: true,
            encryptKeyHex: key,
            encryptKeyPreview: preview,
            sourceFile: "Manual"
        )
    }

    struct ScanError: LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }

    /// Saves a security-scoped bookmark to the user-selected `Mi Fitness` folder
    /// (does NOT store the encryptKey itself — re-reads cleanly each connection).
    static func saveFolderBookmark(for url: URL) {
        let granted = url.startAccessingSecurityScopedResource()
        defer { if granted { url.stopAccessingSecurityScopedResource() } }
        if let bookmark = try? url.bookmarkData(
            options: [],
            includingResourceValuesForKeys: nil,
            relativeTo: nil
        ) {
            UserDefaults.standard.set(bookmark, forKey: bookmarkDefaultsKey)
        }
    }

    static func resolveSavedFolderURL() -> URL? {
        guard let bookmark = UserDefaults.standard.data(forKey: bookmarkDefaultsKey) else { return nil }
        var isStale = false
        guard let url = try? URL(
            resolvingBookmarkData: bookmark,
            options: [],
            relativeTo: nil,
            bookmarkDataIsStale: &isStale
        ) else {
            return nil
        }
        if isStale {
            saveFolderBookmark(for: url)
        }
        return url
    }

    static func clearSavedFolderBookmark() {
        UserDefaults.standard.removeObject(forKey: bookmarkDefaultsKey)
    }

    static func scanFolder(url: URL) throws -> BandPairingInfo {
        let accessGranted = url.startAccessingSecurityScopedResource()
        defer {
            if accessGranted {
                url.stopAccessingSecurityScopedResource()
            }
        }

        let fm = FileManager.default
        guard let enumerator = fm.enumerator(
            at: url,
            includingPropertiesForKeys: [.isRegularFileKey, .fileSizeKey],
            options: []
        ) else {
            throw ScanError(message: "Tidak bisa membuka folder Mi Fitness.")
        }

        let allowedExtensions = Set([
            "json", "txt", "plist", "log", "cfg", "db", "sqlite", "sqlite3",
            "db-wal", "xml", "dat", "bak", "csv", "ini", "xlog", "bin"
        ])
        var foundKey: String?
        var foundMac: String?
        var foundName: String?
        var sourceFile: String?
        var totalFiles = 0
        var scannedFiles = 0
        var sampleNames: [String] = []

        let keyPattern = try NSRegularExpression(
            pattern: #"(?:encrypt[_-]?key|auth[_-]?key|bind[_-]?key|enc[_-]?key|device[_-]?key|token|secret)[^A-Fa-f0-9]{0,20}([A-Fa-f0-9]{32})|"key"\s*:\s*"([A-Fa-f0-9]{32})""#,
            options: [.caseInsensitive]
        )
        let macPattern = try NSRegularExpression(
            pattern: #"\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b"#,
            options: []
        )

        for case let fileURL as URL in enumerator {
            let values = try? fileURL.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey])
            guard values?.isRegularFile == true else { continue }
            totalFiles += 1
            if sampleNames.count < 8 {
                sampleNames.append(fileURL.lastPathComponent)
            }

            let fileSize = values?.fileSize ?? 0
            // Skip oversized files to keep scan fast on iPhone SE.
            guard fileSize > 0 && fileSize <= 16 * 1024 * 1024 else { continue }

            let ext = fileURL.pathExtension.lowercased()
            let isNumericExt = !ext.isEmpty && ext.allSatisfy { $0.isNumber }
            if !ext.isEmpty && !isNumericExt && !allowedExtensions.contains(ext) {
                continue
            }

            guard let data = try? Data(contentsOf: fileURL, options: .mappedIfSafe) else { continue }
            scannedFiles += 1

            let text: String
            if data.starts(with: Data("bplist".utf8)),
               let plist = try? PropertyListSerialization.propertyList(from: data, options: [], format: nil) {
                text = String(describing: plist)
            } else {
                text = String(decoding: data, as: UTF8.self)
            }
            let range = NSRange(text.startIndex..., in: text)

            if foundKey == nil,
               let match = keyPattern.firstMatch(in: text, options: [], range: range) {
                let captureRange = match.range(at: 1).location != NSNotFound
                    ? match.range(at: 1)
                    : match.range(at: 2)
                if let keyRange = Range(captureRange, in: text) {
                    foundKey = String(text[keyRange]).lowercased()
                    sourceFile = fileURL.lastPathComponent
                }
            }

            if foundMac == nil,
               let match = macPattern.firstMatch(in: text, options: [], range: range),
               let macRange = Range(match.range(at: 1), in: text) {
                foundMac = String(text[macRange]).uppercased()
            }

            if foundName == nil {
                if text.localizedCaseInsensitiveContains("Smart Band 9") {
                    foundName = "Xiaomi Smart Band 9"
                } else if text.localizedCaseInsensitiveContains("Mi Band 9") {
                    foundName = "Xiaomi Mi Band 9"
                }
            }

            if foundKey != nil && foundMac != nil {
                break
            }
        }

        if let key = foundKey {
            saveFolderBookmark(for: url)
            let preview = "\(key.prefix(4))••••\(key.suffix(4))"
            return BandPairingInfo(
                deviceName: foundName ?? "Xiaomi Smart Band 9",
                macAddress: foundMac,
                hasEncryptKey: true,
                encryptKeyHex: key,
                encryptKeyPreview: preview,
                sourceFile: sourceFile ?? url.lastPathComponent
            )
        }

        let sample = sampleNames.isEmpty ? "folder kosong" : sampleNames.joined(separator: ", ")
        throw ScanError(
            message: "encryptKey 32-hex belum ditemukan (\(scannedFiles)/\(totalFiles) file dicek: \(sample)). Kamu bisa input authKey 32-hex manual di bawah."
        )
    }
}
