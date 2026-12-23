import CryptoKit
import XCTest
@testable import Navil

/// Same vectors as android/app/src/test/.../protocol/MiWearProtocolTest.kt.
final class MiWearProtocolTests: XCTestCase {

    func testCrc16ArcMatchesStandardVector() {
        XCTAssertEqual(MiWearProtocol.crc16Arc(Data("123456789".utf8)), 0xBB3D)
    }

    func testCrc32MatchesStandardVector() {
        XCTAssertEqual(MiWearProtocol.crc32(Data("123456789".utf8)), 0xCBF4_3926)
    }

    func testEncodeAndParseFramesHandlesGarbageAndTail() {
        let payload = Data([1, 2, 3, 4, 5])
        let frame1 = MiWearProtocol.encodeDataFrame(
            seq: 7,
            channel: MiWearProtocol.chPb,
            opcode: MiWearProtocol.opPlain,
            payload: payload
        )
        let ack = MiWearProtocol.encodeAck(seq: 9)
        let partial = Data(frame1.prefix(4))

        let stream = Data([0x11, 0x22, 0x33]) + frame1 + ack + partial
        let (frames, tail) = MiWearProtocol.parseFrames(from: stream)

        XCTAssertEqual(frames.count, 2)
        guard frames.count == 2 else { return }
        XCTAssertEqual(frames[0].type, MiWearProtocol.pktData)
        XCTAssertEqual(frames[0].seq, 7)
        let unpacked = MiWearProtocol.unpackData(frames[0].body)
        XCTAssertEqual(unpacked?.channel, MiWearProtocol.chPb)
        XCTAssertEqual(unpacked?.opcode, MiWearProtocol.opPlain)
        XCTAssertEqual(unpacked?.payload, payload)

        XCTAssertEqual(frames[1].type, MiWearProtocol.pktAck)
        XCTAssertEqual(frames[1].seq, 9)
        XCTAssertEqual(tail, partial)
    }

    func testProtobufRoundTrip() {
        let encoded = MiWearProtocol.pbUint(1, 20)
            + MiWearProtocol.pbUint(2, 8)
            + MiWearProtocol.pbString(5, "com.bandnav.band")
        let parsed = MiWearProtocol.parsePb(encoded)
        XCTAssertEqual(parsed.firstVarint(1), 20)
        XCTAssertEqual(parsed.firstVarint(2), 8)
        XCTAssertEqual(parsed.firstString(5), "com.bandnav.band")
    }

    func testAes128CtrIsSymmetric() {
        let key = data(hex: "00112233445566778899aabbccddeeff")
        let plaintext = Data("Navil turn right 150m".utf8)
        let cipher = MiWearProtocol.aes128Ctr(key: key, data: plaintext)
        XCTAssertNotEqual(cipher, plaintext)
        XCTAssertEqual(MiWearProtocol.aes128Ctr(key: key, data: cipher), plaintext)
    }

    func testAuthKeyDerivationAndHmacVerify() {
        let authKey = data(hex: "0102030405060708090a0b0c0d0e0f10")
        let phoneNonce = Data((1...16).map { UInt8($0) })
        let watchNonce = Data((0..<16).map { UInt8(0xA0 + $0) })

        let keys = MiWearProtocol.deriveSessionKeys(authKey16: authKey, phoneNonce: phoneNonce, watchNonce: watchNonce)
        XCTAssertEqual(keys.encKey.count, 16)
        XCTAssertEqual(keys.decKey.count, 16)
        XCTAssertEqual(keys.encNonce.count, 4)
        XCTAssertEqual(keys.decNonce.count, 4)

        let expected = MiWearProtocol.hmacSha256(key: keys.decKey, data: watchNonce + phoneNonce)
        XCTAssertTrue(MiWearProtocol.verifyWatchHmac(decKey: keys.decKey, watchNonce: watchNonce, phoneNonce: phoneNonce, watchHmac: expected))
        XCTAssertFalse(MiWearProtocol.verifyWatchHmac(decKey: keys.decKey, watchNonce: phoneNonce, phoneNonce: watchNonce, watchHmac: expected))

        let step1 = MiWearProtocol.parsePb(MiWearProtocol.buildAuthStep1(phoneNonce: phoneNonce))
        XCTAssertEqual(step1.firstVarint(1), 1)
        XCTAssertEqual(step1.firstVarint(2), 26)

        let step2 = MiWearProtocol.parsePb(MiWearProtocol.buildAuthStep2(
            keys: keys,
            phoneNonce: phoneNonce,
            watchNonce: watchNonce,
            phoneModel: "SM-X115",
            region: "ID"
        ))
        XCTAssertEqual(step2.firstVarint(1), 1)
        XCTAssertEqual(step2.firstVarint(2), 27)
    }

    func testBuildMassBlobMatchesExpectedLengthAndMd5() {
        let payload = Data("hello-rpk-payload".utf8)
        let (blob, md5) = MiWearProtocol.buildMassBlob(data: payload, dataType: 64)
        XCTAssertEqual(blob.count, 1 + 1 + 16 + 4 + payload.count + 4)
        XCTAssertEqual(md5, Data(Insecure.MD5.hash(data: payload)))
    }

    func testBuildThirdPartyRemoveAppEncodesPackageAndFingerprint() {
        let command = MiWearProtocol.buildThirdPartyRemoveApp(packageName: "com.bandnav.band", fingerprint: Data([1, 2, 3]))
        XCTAssertEqual(command, data(hex: "08141003b201192a170a10636f6d2e62616e646e61762e62616e641203010203"))
    }

    func testBuildRpkInstallRequestPutsSizeInFieldThree() {
        let command = MiWearProtocol.buildRpkInstallRequest(packageId: "com.bandnav.band", fileSize: 300)
        XCTAssertEqual(command, data(hex: "08141001b2011912170a10636f6d2e62616e646e61762e62616e64100318ac02"))
    }

    func testBuildDataUploadRequestEncodesTypeMd5AndSize() {
        let md5 = Data((0..<16).map { UInt8($0) })
        let command = MiWearProtocol.buildDataUploadRequest(md5: md5, fileSize: 300)
        XCTAssertEqual(command, data(hex: "08161000c201190a1708401210000102030405060708090a0b0c0d0e0f18ac02"))
    }

    private func data(hex: String) -> Data {
        let chars = Array(hex)
        return Data(stride(from: 0, to: chars.count, by: 2).map {
            UInt8(String(chars[$0...($0 + 1)]), radix: 16)!
        })
    }
}
