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

        let skippedExtensions = Set([
            "jpg", "jpeg", "png", "gif", "webp", "heic", "mp4", "mov", "mp3", "aac", "wav",
            "zip", "gz", "rpk", "ttf", "otf", "pdf", "lottie", "svga"
        ])
        var foundKey: String?
        var foundMac: String?
        var foundName: String?
        var sourceFile: String?
        var totalFiles = 0
        var scannedFiles = 0
        var extCounts: [String: Int] = [:]
        var dbFiles: [String] = []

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
            let ext = fileURL.pathExtension.lowercased()
            extCounts[ext.isEmpty ? "(none)" : ext, default: 0] += 1
            if ext.contains("db") || ext.contains("sqlite"), dbFiles.count < 12 {
                dbFiles.append(fileURL.lastPathComponent)
            }

            let fileSize = values?.fileSize ?? 0
            // Skip oversized files to keep scan fast on iPhone SE.
            guard fileSize > 0 && fileSize <= 32 * 1024 * 1024 else { continue }
            if skippedExtensions.contains(ext) { continue }

            guard let data = try? Data(contentsOf: fileURL, options: .mappedIfSafe) else { continue }
            scannedFiles += 1

            let text: String
            if data.starts(with: Data("bplist".utf8)),
               let plist = try? PropertyListSerialization.propertyList(from: data, options: [], format: nil) {
                text = String(describing: plist)
            } else {
                // Latin-1 keeps every byte, so ASCII hex inside SQLite/binary blobs stays searchable.
                text = String(data: data, encoding: .isoLatin1) ?? ""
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

        let topExts = extCounts.sorted { $0.value > $1.value }.prefix(8)
            .map { "\($0.key):\($0.value)" }.joined(separator: " ")
        let dbList = dbFiles.isEmpty ? "-" : dbFiles.joined(separator: ", ")
        throw ScanError(
            message: "encryptKey 32-hex tidak ada sebagai teks di folder ini (\(scannedFiles)/\(totalFiles) file dicek). Ekstensi: \(topExts). DB: \(dbList). Kemungkinan key terenkripsi/tidak disimpan lokal: pakai input authKey manual."
        )
    }
}
