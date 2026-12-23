import Foundation
import CryptoKit
import CommonCrypto

/// Native Swift port of the verified Xiaomi Vela v5 framing, Protobuf wire codec,
/// and MiWear cryptography (verified against real Mi Band 9 hardware on Android).
/// Zero external dependencies: uses Apple CryptoKit + CommonCrypto only.
enum MiWearProtocol {
    static let pktAck: UInt8 = 1
    static let pktSessionConfig: UInt8 = 2
    static let pktData: UInt8 = 3

    static let chPb: UInt8 = 1
    static let chMass: UInt8 = 2

    static let opPlain: UInt8 = 1
    static let opEncrypted: UInt8 = 2

    static let magic: [UInt8] = [0xA5, 0xA5]

    static let sessionConfigFrame = Data(hexString:
        "a5a5020016001d4d0101030001000002020000fc03020020000402001027"
    )!

    struct Frame {
        let type: UInt8
        let seq: UInt8
        let body: Data
    }

    struct DataPayload {
        let channel: UInt8
        let opcode: UInt8
        let payload: Data
    }

    struct SessionKeys {
        let decKey: Data
        let encKey: Data
        let decNonce: Data
        let encNonce: Data
    }

    struct PbMessage {
        let varints: [Int: [UInt64]]
        let bytes: [Int: [Data]]

        func firstVarint(_ field: Int) -> UInt64? { varints[field]?.first }
        func firstBytes(_ field: Int) -> Data? { bytes[field]?.first }
        func firstString(_ field: Int) -> String? {
            guard let data = firstBytes(field) else { return nil }
            return String(data: data, encoding: .utf8)
        }
    }

    // MARK: - CRC16-ARC & Framing

    static func crc16Arc(_ data: Data) -> UInt16 {
        var crc: UInt16 = 0x0000
        for b in data {
            crc ^= UInt16(b)
            for _ in 0..<8 {
                if (crc & 1) != 0 {
                    crc = (crc >> 1) ^ 0xA001
                } else {
                    crc >>= 1
                }
            }
        }
        return crc
    }

    static func encodeFrame(type: UInt8, seq: UInt8, body: Data) -> Data {
        var out = Data(capacity: 8 + body.count)
        out.append(contentsOf: magic)
        out.append(type & 0x0F)
        out.append(seq)
        var len = UInt16(body.count).littleEndian
        var crc = crc16Arc(body).littleEndian
        out.append(Data(bytes: &len, count: 2))
        out.append(Data(bytes: &crc, count: 2))
        out.append(body)
        return out
    }

    static func encodeAck(seq: UInt8) -> Data {
        encodeFrame(type: pktAck, seq: seq, body: Data())
    }

    static func encodeDataFrame(seq: UInt8, channel: UInt8, opcode: UInt8, payload: Data) -> Data {
        var body = Data(capacity: 2 + payload.count)
        body.append(channel)
        body.append(opcode)
        body.append(payload)
        return encodeFrame(type: pktData, seq: seq, body: body)
    }

    static func parseFrames(from buffer: Data) -> (frames: [Frame], remainder: Data) {
        let bytes = [UInt8](buffer)
        var frames: [Frame] = []
        var idx = 0

        while idx <= bytes.count - 8 {
            if bytes[idx] != 0xA5 || bytes[idx + 1] != 0xA5 {
                idx += 1
                continue
            }
            let type = bytes[idx + 2] & 0x0F
            let seq = bytes[idx + 3]
            let len = Int(UInt16(bytes[idx + 4]) | (UInt16(bytes[idx + 5]) << 8))
            let crcGiven = UInt16(bytes[idx + 6]) | (UInt16(bytes[idx + 7]) << 8)
            if bytes.count - (idx + 8) < len {
                break
            }
            let body = Data(bytes[(idx + 8)..<(idx + 8 + len)])
            if crc16Arc(body) != crcGiven {
                idx += 1
                continue
            }
            frames.append(Frame(type: type, seq: seq, body: body))
            idx += 8 + len
        }

        let remainder = idx < bytes.count ? Data(bytes[idx..<bytes.count]) : Data()
        return (frames, remainder)
    }

    static func unpackData(_ body: Data) -> DataPayload? {
        guard body.count >= 2 else { return nil }
        let bytes = [UInt8](body)
        return DataPayload(
            channel: bytes[0],
            opcode: bytes[1],
            payload: Data(bytes[2..<bytes.count])
        )
    }

    // MARK: - Minimal Protobuf Wire Codec

    static func pbVarint(_ value: UInt64) -> Data {
        var v = value
        var out = Data()
        while true {
            var b = UInt8(v & 0x7F)
            v >>= 7
            if v != 0 {
                b |= 0x80
                out.append(b)
            } else {
                out.append(b)
                return out
            }
        }
    }

    static func pbUint(_ field: Int, _ value: UInt64) -> Data {
        pbVarint(UInt64((field << 3) | 0)) + pbVarint(value)
    }

    static func pbBytes(_ field: Int, _ data: Data) -> Data {
        pbVarint(UInt64((field << 3) | 2)) + pbVarint(UInt64(data.count)) + data
    }

    static func pbString(_ field: Int, _ value: String) -> Data {
        pbBytes(field, Data(value.utf8))
    }

    static func pbFloat(_ field: Int, _ value: Float) -> Data {
        var bits = value.bitPattern.littleEndian
        return pbVarint(UInt64((field << 3) | 5)) + Data(bytes: &bits, count: 4)
    }

    static func parsePb(_ data: Data) -> PbMessage {
        let arr = [UInt8](data)
        var varints: [Int: [UInt64]] = [:]
        var bytesMap: [Int: [Data]] = [:]
        var i = 0

        func readVarint() -> UInt64 {
            var result: UInt64 = 0
            var shift: UInt64 = 0
            while i < arr.count {
                let b = arr[i]
                i += 1
                result |= UInt64(b & 0x7F) << shift
                if (b & 0x80) == 0 { break }
                shift += 7
            }
            return result
        }

        while i < arr.count {
            let key = readVarint()
            let field = Int(key >> 3)
            let wire = Int(key & 0x07)
            switch wire {
            case 0:
                varints[field, default: []].append(readVarint())
            case 1:
                guard i + 8 <= arr.count else { i = arr.count; break }
                bytesMap[field, default: []].append(Data(arr[i..<(i + 8)]))
                i += 8
            case 2:
                let len = Int(readVarint())
                let end = min(i + len, arr.count)
                bytesMap[field, default: []].append(Data(arr[i..<end]))
                i = end
            case 5:
                guard i + 4 <= arr.count else { i = arr.count; break }
                bytesMap[field, default: []].append(Data(arr[i..<(i + 4)]))
                i += 4
            default:
                i = arr.count
            }
        }
        return PbMessage(varints: varints, bytes: bytesMap)
    }

    // MARK: - Command Builders

    static func buildCommand(type: Int, subtype: Int, bodyField: Int? = nil, body: Data? = nil) -> Data {
        var out = pbUint(1, UInt64(type)) + pbUint(2, UInt64(subtype))
        if let bodyField, let body {
            out += pbBytes(bodyField, body)
        }
        return out
    }

    static func buildAuthStep1(phoneNonce: Data) -> Data {
        let inner = pbBytes(1, phoneNonce)
        let auth = pbBytes(30, inner)
        return buildCommand(type: 1, subtype: 26, bodyField: 3, body: auth)
    }

    static func buildAuthStep2(
        keys: SessionKeys,
        phoneNonce: Data,
        watchNonce: Data,
        phoneModel: String = "iPhone",
        region: String = "ID",
        deviceType: UInt64 = 1
    ) -> Data {
        let encryptedNonces = hmacSha256(key: keys.encKey, data: phoneNonce + watchNonce)
        // Pair as iOS (1): with Android (0), Mi Band 9 FW 2.3.98 drops the link while pairing.
        let deviceInfo = pbUint(1, deviceType)
            + pbFloat(2, 36.0)
            + pbString(3, phoneModel)
            + pbUint(4, 25171686)
            + pbString(5, region)
        let nonce12 = keys.encNonce + Data(count: 8)
        let encryptedDeviceInfo = aes128CcmEncryptTag4(key: keys.encKey, nonce12: nonce12, plaintext: deviceInfo)
        let step3 = pbBytes(1, encryptedNonces) + pbBytes(2, encryptedDeviceInfo)
        let auth = pbBytes(32, step3)
        return buildCommand(type: 1, subtype: 27, bodyField: 3, body: auth)
    }

    static func buildThirdPartyAppStatus(packageName: String, fingerprint: Data, status: Int = 1) -> Data {
        let basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        let appStatus = pbBytes(1, basicInfo) + pbUint(2, UInt64(status))
        let thirdParty = pbBytes(8, appStatus)
        return buildCommand(type: 20, subtype: 7, bodyField: 22, body: thirdParty)
    }

    static func buildThirdPartyMessage(packageName: String, fingerprint: Data, content: Data) -> Data {
        let basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        let msgContent = pbBytes(1, basicInfo) + pbBytes(2, content)
        let thirdParty = pbBytes(9, msgContent)
        return buildCommand(type: 20, subtype: 8, bodyField: 22, body: thirdParty)
    }

    static func buildThirdPartyRemoveApp(packageName: String, fingerprint: Data) -> Data {
        let basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        let thirdParty = pbBytes(5, basicInfo)
        return buildCommand(type: 20, subtype: 3, bodyField: 22, body: thirdParty)
    }

    static func buildThirdPartyLaunchApp(packageName: String, fingerprint: Data, uri: String = "/pages/index") -> Data {
        let basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        let launchInfo = pbBytes(1, basicInfo) + pbString(2, uri)
        let thirdParty = pbBytes(6, launchInfo)
        return buildCommand(type: 20, subtype: 4, bodyField: 22, body: thirdParty)
    }

    /// Command{type=20, subtype=1, rpkMessage(22){rpkInfo(2){id(1), unknown2(2)=3, size(3)}}}
    static func buildRpkInstallRequest(packageId: String, fileSize: Int) -> Data {
        let rpkInfo = pbString(1, packageId) + pbUint(2, 3) + pbUint(3, UInt64(fileSize))
        let rpkMsg = pbBytes(2, rpkInfo)
        return buildCommand(type: 20, subtype: 1, bodyField: 22, body: rpkMsg)
    }

    /// Command{type=4, subtype=4, watchface(6){installStart(6){id(1), size(2)}}}
    static func buildWatchfaceInstallStart(id: String, size: Int) -> Data {
        let start = pbString(1, id) + pbUint(2, UInt64(size))
        return buildCommand(type: 4, subtype: 4, bodyField: 6, body: pbBytes(6, start))
    }

    /// Set active (subtype 1) or delete (subtype 2) a watchface by id.
    static func buildWatchfaceId(subtype: Int, id: String) -> Data {
        buildCommand(type: 4, subtype: subtype, bodyField: 6, body: pbString(2, id))
    }

    /// Command{type=22, subtype=0, dataUpload(24){dataUploadRequest(1){type(1)=64, md5(2), size(3)}}}
    static func buildDataUploadRequest(md5: Data, fileSize: Int, dataType: Int = 64) -> Data {
        let req = pbUint(1, UInt64(dataType)) + pbBytes(2, md5) + pbUint(3, UInt64(fileSize))
        let dataUpload = pbBytes(1, req)
        return buildCommand(type: 22, subtype: 0, bodyField: 24, body: dataUpload)
    }

    /// Builds the Mass channel payload: 00 | type(64) | md5(16B) | len(4B LE) | data | crc32(4B LE).
    static func buildMassBlob(data: Data, dataType: Int = 64) -> (blob: Data, md5: Data) {
        let md5 = Data(Insecure.MD5.hash(data: data))
        var inner = Data(capacity: 1 + 1 + 16 + 4 + data.count)
        inner.append(0x00)
        inner.append(UInt8(dataType & 0xFF))
        inner.append(md5)
        var sizeLE = UInt32(data.count).littleEndian
        inner.append(Data(bytes: &sizeLE, count: 4))
        inner.append(data)

        var crcLE = crc32(inner).littleEndian
        inner.append(Data(bytes: &crcLE, count: 4))
        return (inner, md5)
    }

    static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc ^= UInt32(byte)
            for _ in 0..<8 {
                crc = (crc & 1) != 0 ? (crc >> 1) ^ 0xEDB8_8320 : (crc >> 1)
            }
        }
        return ~crc
    }

    // MARK: - Crypto (HKDF miwear-auth, HMAC-SHA256, AES-128-CTR, AES-128-CCM tag=4B)

    static func deriveSessionKeys(authKey16: Data, phoneNonce: Data, watchNonce: Data) -> SessionKeys {
        let hmacKey = hmacSha256(key: phoneNonce + watchNonce, data: authKey16)
        var okm = Data()
        var prev = Data()
        let info = Data("miwear-auth".utf8)
        for counter: UInt8 in 1...3 {
            prev = hmacSha256(key: hmacKey, data: prev + info + Data([counter]))
            okm.append(prev)
        }
        return SessionKeys(
            decKey: okm.subdata(in: 0..<16),
            encKey: okm.subdata(in: 16..<32),
            decNonce: okm.subdata(in: 32..<36),
            encNonce: okm.subdata(in: 36..<40)
        )
    }

    static func verifyWatchHmac(decKey: Data, watchNonce: Data, phoneNonce: Data, watchHmac: Data) -> Bool {
        hmacSha256(key: decKey, data: watchNonce + phoneNonce) == watchHmac
    }

    static func hmacSha256(key: Data, data: Data) -> Data {
        let symKey = SymmetricKey(data: key)
        let mac = HMAC<SHA256>.authenticationCode(for: data, using: symKey)
        return Data(mac)
    }

    static func aes128Ctr(key: Data, data: Data) -> Data {
        var cryptor: CCCryptorRef?
        let status = key.withUnsafeBytes { keyPtr in
            key.withUnsafeBytes { ivPtr in
                CCCryptorCreateWithMode(
                    CCOperation(kCCEncrypt),
                    CCMode(kCCModeCTR),
                    CCAlgorithm(kCCAlgorithmAES),
                    CCPadding(ccNoPadding),
                    ivPtr.baseAddress,
                    keyPtr.baseAddress,
                    kCCKeySizeAES128,
                    nil, 0, 0,
                    CCModeOptions(kCCModeOptionCTR_BE),
                    &cryptor
                )
            }
        }
        guard status == kCCSuccess, let cryptor else { return data }
        defer { CCCryptorRelease(cryptor) }

        var out = Data(count: data.count + kCCBlockSizeAES128)
        var outLen = 0
        let updateStatus = out.withUnsafeMutableBytes { outPtr in
            data.withUnsafeBytes { dataPtr in
                CCCryptorUpdate(
                    cryptor,
                    dataPtr.baseAddress, data.count,
                    outPtr.baseAddress, outPtr.count,
                    &outLen
                )
            }
        }
        guard updateStatus == kCCSuccess else { return data }
        out.count = outLen
        return out
    }

    private static func aes128EcbBlock(key: Data, block16: [UInt8]) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: 16)
        var outLen = 0
        key.withUnsafeBytes { keyPtr in
            block16.withUnsafeBytes { inPtr in
                out.withUnsafeMutableBytes { outPtr in
                    CCCrypt(
                        CCOperation(kCCEncrypt),
                        CCAlgorithm(kCCAlgorithmAES),
                        CCOptions(kCCOptionECBMode),
                        keyPtr.baseAddress, kCCKeySizeAES128,
                        nil,
                        inPtr.baseAddress, 16,
                        outPtr.baseAddress, 16,
                        &outLen
                    )
                }
            }
        }
        return out
    }

    static func aes128CcmEncryptTag4(key: Data, nonce12: Data, plaintext: Data) -> Data {
        let nonceBytes = [UInt8](nonce12)
        let plainBytes = [UInt8](plaintext)

        // B0: L=3 (L'=2), M=4 (M'=1)
        var b0 = [UInt8](repeating: 0, count: 16)
        b0[0] = (1 << 3) | 2
        for i in 0..<12 { b0[1 + i] = nonceBytes[i] }
        let pLen = plainBytes.count
        b0[13] = UInt8((pLen >> 16) & 0xFF)
        b0[14] = UInt8((pLen >> 8) & 0xFF)
        b0[15] = UInt8(pLen & 0xFF)

        var x = aes128EcbBlock(key: key, block16: b0)
        var offset = 0
        while offset < pLen {
            var block = [UInt8](repeating: 0, count: 16)
            let n = min(16, pLen - offset)
            for j in 0..<n { block[j] = plainBytes[offset + j] }
            for j in 0..<16 { block[j] ^= x[j] }
            x = aes128EcbBlock(key: key, block16: block)
            offset += 16
        }

        func counterBlock(_ counter: Int) -> [UInt8] {
            var a = [UInt8](repeating: 0, count: 16)
            a[0] = 2
            for i in 0..<12 { a[1 + i] = nonceBytes[i] }
            a[13] = UInt8((counter >> 16) & 0xFF)
            a[14] = UInt8((counter >> 8) & 0xFF)
            a[15] = UInt8(counter & 0xFF)
            return aes128EcbBlock(key: key, block16: a)
        }

        let s0 = counterBlock(0)
        var tag4 = [UInt8](repeating: 0, count: 4)
        for j in 0..<4 { tag4[j] = x[j] ^ s0[j] }

        var ciphertext = [UInt8](repeating: 0, count: pLen)
        offset = 0
        var counter = 1
        while offset < pLen {
            let s = counterBlock(counter)
            counter += 1
            let n = min(16, pLen - offset)
            for j in 0..<n {
                ciphertext[offset + j] = plainBytes[offset + j] ^ s[j]
            }
            offset += 16
        }
        return Data(ciphertext + tag4)
    }
}

extension Data {
    init?(hexString: String) {
        let clean = hexString.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard clean.count % 2 == 0 else { return nil }
        var data = Data(capacity: clean.count / 2)
        var index = clean.startIndex
        while index < clean.endIndex {
            let nextIndex = clean.index(index, offsetBy: 2)
            guard let byte = UInt8(clean[index..<nextIndex], radix: 16) else { return nil }
            data.append(byte)
            index = nextIndex
        }
        self = data
    }
}
