package com.bandnav.android.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiWearProtocolTest {

    @Test
    fun crc16ArcMatchesStandardVector() {
        val crc = MiWearProtocol.crc16Arc("123456789".toByteArray(Charsets.US_ASCII))
        assertEquals(0xBB3D, crc)
    }

    @Test
    fun hexRoundTrip() {
        val raw = byteArrayOf(0x00, 0x0F, 0xA5.toByte(), 0x5A, 0xFF.toByte())
        val hex = MiWearProtocol.bytesToHex(raw)
        assertEquals("000fa55aff", hex)
        assertArrayEquals(raw, MiWearProtocol.hexToBytes(hex))
    }

    @Test
    fun encodeAndParseFramesHandlesGarbageAndTail() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val frame1 = MiWearProtocol.encodeDataFrame(
            seq = 7,
            channel = MiWearProtocol.CH_PB,
            opcode = MiWearProtocol.OP_PLAIN,
            payload = payload
        )
        val ack = MiWearProtocol.encodeAck(seq = 9)
        val garbage = byteArrayOf(0x11, 0x22, 0x33)
        val partial = frame1.copyOfRange(0, 4)

        val stream = garbage + frame1 + ack + partial
        val (frames, tail) = MiWearProtocol.parseFrames(stream)

        assertEquals(2, frames.size)
        assertEquals(MiWearProtocol.PKT_DATA, frames[0].type)
        assertEquals(7, frames[0].seq)
        val unpacked = MiWearProtocol.unpackData(frames[0].body)
        assertNotNull(unpacked)
        assertEquals(MiWearProtocol.CH_PB, unpacked!!.channel)
        assertEquals(MiWearProtocol.OP_PLAIN, unpacked.opcode)
        assertArrayEquals(payload, unpacked.payload)

        assertEquals(MiWearProtocol.PKT_ACK, frames[1].type)
        assertEquals(9, frames[1].seq)
        assertArrayEquals(partial, tail)
    }

    @Test
    fun protobufRoundTrip() {
        val encoded = MiWearProtocol.pbUint(1, 20) +
            MiWearProtocol.pbUint(2, 8) +
            MiWearProtocol.pbString(5, "com.bandnav.band")
        val parsed = MiWearProtocol.parsePb(encoded)
        assertEquals(20L, parsed.firstVarint(1))
        assertEquals(8L, parsed.firstVarint(2))
        assertEquals("com.bandnav.band", parsed.firstString(5))
    }

    @Test
    fun aes128CtrIsSymmetric() {
        val key = MiWearProtocol.hexToBytes("00112233445566778899aabbccddeeff")
        val plaintext = "Navil turn right 150m".toByteArray(Charsets.UTF_8)
        val cipher = MiWearProtocol.aes128Ctr(key, plaintext)
        val decrypted = MiWearProtocol.aes128Ctr(key, cipher)
        assertFalse(cipher.contentEquals(plaintext))
        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun authKeyDerivationAndHmacVerify() {
        val authKey = MiWearProtocol.hexToBytes("0102030405060708090a0b0c0d0e0f10")
        val phoneNonce = ByteArray(16) { (it + 1).toByte() }
        val watchNonce = ByteArray(16) { (0xA0 + it).toByte() }

        val keys = MiWearProtocol.deriveSessionKeys(authKey, phoneNonce, watchNonce)
        assertEquals(16, keys.encKey.size)
        assertEquals(16, keys.decKey.size)
        assertEquals(4, keys.encNonce.size)
        assertEquals(4, keys.decNonce.size)

        val expectedHmac = MiWearProtocol.hmacSha256(keys.decKey, watchNonce + phoneNonce)
        assertTrue(MiWearProtocol.verifyWatchHmac(keys.decKey, watchNonce, phoneNonce, expectedHmac))
        assertFalse(MiWearProtocol.verifyWatchHmac(keys.decKey, phoneNonce, watchNonce, expectedHmac))

        val step1 = MiWearProtocol.parsePb(MiWearProtocol.buildAuthStep1(phoneNonce))
        assertEquals(1L, step1.firstVarint(1))
        assertEquals(26L, step1.firstVarint(2))

        val step2 = MiWearProtocol.buildAuthStep2(keys, phoneNonce, watchNonce, "SM-X115", "ID")
        val step2Cmd = MiWearProtocol.parsePb(step2)
        assertEquals(1L, step2Cmd.firstVarint(1))
        assertEquals(27L, step2Cmd.firstVarint(2))
    }

    @Test
    fun buildMassBlobMatchesExpectedLengthAndMd5() {
        val data = "hello-rpk-payload".toByteArray(Charsets.UTF_8)
        val (blob, md5) = MiWearProtocol.buildMassBlob(data, dataType = 64)
        // Header: 1B (0x00) + 1B dataType + 16B md5 + 4B len + data + 4B crc32
        assertEquals(1 + 1 + 16 + 4 + data.size + 4, blob.size)
        assertEquals(16, md5.size)
        assertArrayEquals(MiWearProtocol.md5Bytes(data), md5)
    }

    @Test
    fun buildThirdPartyRemoveAppEncodesPackageAndFingerprint() {
        val command = MiWearProtocol.buildThirdPartyRemoveApp("com.bandnav.band", byteArrayOf(1, 2, 3))
        assertEquals("08141003b201192a170a10636f6d2e62616e646e61762e62616e641203010203", MiWearProtocol.bytesToHex(command))
    }

    @Test
    fun buildRpkInstallRequestPutsSizeInFieldThree() {
        val command = MiWearProtocol.buildRpkInstallRequest("com.bandnav.band", 300)
        assertEquals("08141001b2011912170a10636f6d2e62616e646e61762e62616e64100318ac02", MiWearProtocol.bytesToHex(command))
    }

    @Test
    fun buildDataUploadRequestEncodesTypeMd5AndSize() {
        val command = MiWearProtocol.buildDataUploadRequest(ByteArray(16) { it.toByte() }, 300)
        assertEquals("08161000c201190a1708401210000102030405060708090a0b0c0d0e0f18ac02", MiWearProtocol.bytesToHex(command))
    }
}
