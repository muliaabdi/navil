package com.bandnav.android.protocol

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Clean Kotlin implementation of the Xiaomi Vela v5 framing, minimal Protobuf wire codec,
 * and MiWear authentication cryptography (references: AstroBox-Public / Soodok/xiaomi-band9-mcp).
 */
object MiWearProtocol {
    const val PKT_ACK: Int = 1
    const val PKT_SESSION_CONFIG: Int = 2
    const val PKT_DATA: Int = 3

    const val CH_PB: Int = 1
    const val CH_MASS: Int = 2

    const val OP_PLAIN: Int = 1
    const val OP_ENCRYPTED: Int = 2

    val MAGIC = byteArrayOf(0xA5.toByte(), 0xA5.toByte())

    // Hardcoded Vela v5 SessionConfig frame (verified on Mi Band 9 FW 3.1.32)
    val SESSION_CONFIG_FRAME: ByteArray = hexToBytes(
        "a5a5020016001d4d0101030001000002020000fc03020020000402001027"
    )

    data class Frame(
        val type: Int,
        val seq: Int,
        val body: ByteArray
    )

    data class DataPayload(
        val channel: Int,
        val opcode: Int,
        val payload: ByteArray
    )

    data class SessionKeys(
        val decKey: ByteArray,
        val encKey: ByteArray,
        val decNonce: ByteArray,
        val encNonce: ByteArray
    )

    fun crc16Arc(data: ByteArray): Int {
        var crc = 0x0000
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    fun encodeFrame(type: Int, seq: Int, body: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(8 + body.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put(MAGIC)
        out.put((type and 0x0F).toByte())
        out.put((seq and 0xFF).toByte())
        out.putShort(body.size.toShort())
        out.putShort(crc16Arc(body).toShort())
        out.put(body)
        return out.array()
    }

    fun encodeAck(seq: Int): ByteArray = encodeFrame(PKT_ACK, seq, ByteArray(0))

    fun encodeDataFrame(seq: Int, channel: Int, opcode: Int, payload: ByteArray): ByteArray {
        val body = ByteArray(2 + payload.size)
        body[0] = channel.toByte()
        body[1] = opcode.toByte()
        System.arraycopy(payload, 0, body, 2, payload.size)
        return encodeFrame(PKT_DATA, seq, body)
    }

    /**
     * Parses as many complete valid frames as available in [buffer], returning parsed frames
     * plus the remaining unread tail bytes.
     */
    fun parseFrames(buffer: ByteArray): Pair<List<Frame>, ByteArray> {
        val frames = mutableListOf<Frame>()
        var idx = 0
        while (idx <= buffer.size - 8) {
            if (buffer[idx] != MAGIC[0] || buffer[idx + 1] != MAGIC[1]) {
                idx++
                continue
            }
            val type = buffer[idx + 2].toInt() and 0x0F
            val seq = buffer[idx + 3].toInt() and 0xFF
            val len = ((buffer[idx + 5].toInt() and 0xFF) shl 8) or (buffer[idx + 4].toInt() and 0xFF)
            val crcGiven = ((buffer[idx + 7].toInt() and 0xFF) shl 8) or (buffer[idx + 6].toInt() and 0xFF)
            if (buffer.size - (idx + 8) < len) {
                break // incomplete frame
            }
            val body = buffer.copyOfRange(idx + 8, idx + 8 + len)
            if (crc16Arc(body) != crcGiven) {
                idx++
                continue
            }
            frames.add(Frame(type = type, seq = seq, body = body))
            idx += 8 + len
        }
        val tail = if (idx < buffer.size) buffer.copyOfRange(idx, buffer.size) else ByteArray(0)
        return frames to tail
    }

    fun unpackData(body: ByteArray): DataPayload? {
        if (body.size < 2) return null
        return DataPayload(
            channel = body[0].toInt() and 0xFF,
            opcode = body[1].toInt() and 0xFF,
            payload = body.copyOfRange(2, body.size)
        )
    }

    // ---------- Minimal Protobuf wire encoder / decoder ----------

    fun pbVarint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                out.write(b or 0x80)
            } else {
                out.write(b)
                return out.toByteArray()
            }
        }
    }

    fun pbUint(field: Int, value: Long): ByteArray =
        pbVarint(((field shl 3) or 0).toLong()) + pbVarint(value)

    fun pbBytes(field: Int, data: ByteArray): ByteArray =
        pbVarint(((field shl 3) or 2).toLong()) + pbVarint(data.size.toLong()) + data

    fun pbString(field: Int, value: String): ByteArray =
        pbBytes(field, value.toByteArray(Charsets.UTF_8))

    fun pbFloat(field: Int, value: Float): ByteArray {
        val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array()
        return pbVarint(((field shl 3) or 5).toLong()) + buf
    }

    data class PbMessage(
        val varints: Map<Int, List<Long>>,
        val bytes: Map<Int, List<ByteArray>>
    ) {
        fun firstVarint(field: Int): Long? = varints[field]?.firstOrNull()
        fun firstBytes(field: Int): ByteArray? = bytes[field]?.firstOrNull()
        fun firstString(field: Int): String? = firstBytes(field)?.toString(Charsets.UTF_8)
    }

    fun parsePb(data: ByteArray): PbMessage {
        val varints = mutableMapOf<Int, MutableList<Long>>()
        val bytesMap = mutableMapOf<Int, MutableList<ByteArray>>()
        var i = 0
        while (i < data.size) {
            val (key, nextIdx) = readVarint(data, i)
            i = nextIdx
            val field = (key ushr 3).toInt()
            val wire = (key and 0x07L).toInt()
            when (wire) {
                0 -> {
                    val (v, n) = readVarint(data, i)
                    i = n
                    varints.getOrPut(field) { mutableListOf() }.add(v)
                }
                1 -> {
                    bytesMap.getOrPut(field) { mutableListOf() }.add(data.copyOfRange(i, i + 8))
                    i += 8
                }
                2 -> {
                    val (len, n) = readVarint(data, i)
                    i = n
                    val end = (i + len.toInt()).coerceAtMost(data.size)
                    bytesMap.getOrPut(field) { mutableListOf() }.add(data.copyOfRange(i, end))
                    i = end
                }
                5 -> {
                    bytesMap.getOrPut(field) { mutableListOf() }.add(data.copyOfRange(i, i + 4))
                    i += 4
                }
                else -> break
            }
        }
        return PbMessage(varints, bytesMap)
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var i = start
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            i++
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        return result to i
    }

    // ---------- Auth commands & KDF ----------

    fun buildCommand(type: Int, subtype: Int, bodyField: Int? = null, body: ByteArray? = null): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(pbUint(1, type.toLong()))
        out.write(pbUint(2, subtype.toLong()))
        if (bodyField != null && body != null) {
            out.write(pbBytes(bodyField, body))
        }
        return out.toByteArray()
    }

    /**
     * Command{type=20, subtype=7, thirdparty_app(22){app_status(8){basic_info(1), status(2)=1(CONNECTED)}}}
     */
    fun buildThirdPartyAppStatus(packageName: String, fingerprint: ByteArray, status: Int = 1): ByteArray {
        val basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        val appStatus = pbBytes(1, basicInfo) + pbUint(2, status.toLong())
        val thirdParty = pbBytes(8, appStatus)
        return buildCommand(type = 20, subtype = 7, bodyField = 22, body = thirdParty)
    }

    /**
     * Command{type=20, subtype=8, thirdparty_app(22){message_content(9){basic_info(1), content(2)}}}
     * Delivers bytes directly to `@system.interconnect` `conn.onmessage` on Mi Band 9!
     */
    fun buildThirdPartyMessage(packageName: String, fingerprint: ByteArray, content: ByteArray): ByteArray {
        val basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        val msgContent = pbBytes(1, basicInfo) + pbBytes(2, content)
        val thirdParty = pbBytes(9, msgContent)
        return buildCommand(type = 20, subtype = 8, bodyField = 22, body = thirdParty)
    }

    /**
     * Command{type=20, subtype=3, thirdparty_app(22){basic_info(5){package_name(1), fingerprint(2)}}}
     */
    fun buildThirdPartyRemoveApp(packageName: String, fingerprint: ByteArray): ByteArray {
        val basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        val thirdParty = pbBytes(5, basicInfo)
        return buildCommand(type = 20, subtype = 3, bodyField = 22, body = thirdParty)
    }

    /**
     * Command{type=20, subtype=4, thirdparty_app(22){launch_info(6){basic_info(1), uri(2)}}}
     */
    fun buildThirdPartyLaunchApp(packageName: String, fingerprint: ByteArray, uri: String = "/pages/index"): ByteArray {
        val basicInfo = pbString(1, packageName) + pbBytes(2, fingerprint)
        val launchInfo = pbBytes(1, basicInfo) + pbString(2, uri)
        val thirdParty = pbBytes(6, launchInfo)
        return buildCommand(type = 20, subtype = 4, bodyField = 22, body = thirdParty)
    }

    /**
     * Command{type=20, subtype=1, rpkMessage(22){rpkInfo(2){id(1), unknown2(2)=3, size(3)}}}
     * Note: field 2 MUST be constant 3; file size MUST be in field 3.
     */
    fun buildRpkInstallRequest(packageId: String, fileSize: Int): ByteArray {
        val rpkInfo = pbString(1, packageId) + pbUint(2, 3L) + pbUint(3, fileSize.toLong())
        val rpkMsg = pbBytes(2, rpkInfo)
        return buildCommand(type = 20, subtype = 1, bodyField = 22, body = rpkMsg)
    }

    fun buildWatchfaceInstallStart(id: String, size: Int): ByteArray {
        val start = pbString(1, id) + pbUint(2, size.toLong())
        return buildCommand(type = 4, subtype = 4, bodyField = 6, body = pbBytes(6, start))
    }

    /** Set active (subtype 1) or delete (subtype 2) a watchface by id. */
    fun buildWatchfaceId(subtype: Int, id: String): ByteArray =
        buildCommand(type = 4, subtype = subtype, bodyField = 6, body = pbString(2, id))

    /**
     * Command{type=22, subtype=0, dataUpload(24){dataUploadRequest(1){type(1)=64, md5(2), size(3)}}}
     */
    fun buildDataUploadRequest(md5: ByteArray, fileSize: Int, dataType: Int = 64): ByteArray {
        val req = pbUint(1, dataType.toLong()) + pbBytes(2, md5) + pbUint(3, fileSize.toLong())
        val dataUpload = pbBytes(1, req)
        return buildCommand(type = 22, subtype = 0, bodyField = 24, body = dataUpload)
    }

    /**
     * Builds the Mass channel payload: 00 | type(64) | md5(16B) | len(4B LE) | data | crc32(4B LE).
     */
    fun buildMassBlob(data: ByteArray, dataType: Int = 64): Pair<ByteArray, ByteArray> {
        val md5 = md5Bytes(data)
        val inner = ByteArrayOutputStream()
        inner.write(0x00)
        inner.write(dataType and 0xFF)
        inner.write(md5)
        inner.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array())
        inner.write(data)
        val innerBytes = inner.toByteArray()

        val crc = java.util.zip.CRC32().apply { update(innerBytes) }.value.toInt()
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc).array()
        return (innerBytes + crcBytes) to md5
    }

    fun md5Bytes(data: ByteArray): ByteArray =
        MessageDigest.getInstance("MD5").digest(data)

    fun buildAuthStep1(phoneNonce: ByteArray): ByteArray {
        val phoneNonceMsg = pbBytes(1, phoneNonce)
        val authMsg = pbBytes(30, phoneNonceMsg)
        return buildCommand(type = 1, subtype = 26, bodyField = 3, body = authMsg)
    }

    fun buildAuthStep2(
        keys: SessionKeys,
        phoneNonce: ByteArray,
        watchNonce: ByteArray,
        phoneModel: String,
        region: String = "ID"
    ): ByteArray {
        val encryptedNonces = hmacSha256(keys.encKey, phoneNonce + watchNonce)
        val deviceInfo = pbUint(1, 0L) +
            pbFloat(2, 36.0f) +
            pbString(3, phoneModel) +
            pbUint(4, 25171686L) +
            pbString(5, region)
        val ccmNonce = keys.encNonce + ByteArray(8) // 4B encNonce + u32(0) + u32(0) = 12B
        val encryptedDeviceInfo = aes128CcmEncryptTag4(keys.encKey, ccmNonce, deviceInfo)
        val step3 = pbBytes(1, encryptedNonces) + pbBytes(2, encryptedDeviceInfo)
        val authMsg = pbBytes(32, step3)
        return buildCommand(type = 1, subtype = 27, bodyField = 3, body = authMsg)
    }

    fun deriveSessionKeys(authKey16: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): SessionKeys {
        val hmacKey = hmacSha256(phoneNonce + watchNonce, authKey16)
        val okm = ByteArrayOutputStream()
        var prev = ByteArray(0)
        for (counter in 1..3) {
            prev = hmacSha256(hmacKey, prev + "miwear-auth".toByteArray(Charsets.US_ASCII) + byteArrayOf(counter.toByte()))
            okm.write(prev)
        }
        val bytes = okm.toByteArray()
        return SessionKeys(
            decKey = bytes.copyOfRange(0, 16),
            encKey = bytes.copyOfRange(16, 32),
            decNonce = bytes.copyOfRange(32, 36),
            encNonce = bytes.copyOfRange(36, 40)
        )
    }

    fun verifyWatchHmac(decKey: ByteArray, watchNonce: ByteArray, phoneNonce: ByteArray, watchHmac: ByteArray): Boolean {
        val expected = hmacSha256(decKey, watchNonce + phoneNonce)
        return MessageDigest.isEqual(expected, watchHmac)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun aes128Ctr(key: ByteArray, data: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key))
        return cipher.doFinal(data)
    }

    /**
     * Minimal RFC 3610 AES-128-CCM encryption (12-byte nonce, empty AAD, 4-byte tag)
     * implemented directly over JDK AES/ECB/NoPadding so no BouncyCastle dependency is needed.
     */
    fun aes128CcmEncryptTag4(key: ByteArray, nonce12: ByteArray, plaintext: ByteArray): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

        // L = 15 - 12 = 3; M = 4 -> M' = (4-2)/2 = 1; L' = L - 1 = 2
        val flagsB0 = ((1 shl 3) or 2).toByte()
        val b0 = ByteArray(16)
        b0[0] = flagsB0
        System.arraycopy(nonce12, 0, b0, 1, 12)
        val pLen = plaintext.size
        b0[13] = ((pLen ushr 16) and 0xFF).toByte()
        b0[14] = ((pLen ushr 8) and 0xFF).toByte()
        b0[15] = (pLen and 0xFF).toByte()

        // CBC-MAC
        var x = ecb.doFinal(b0)
        var offset = 0
        while (offset < plaintext.size) {
            val block = ByteArray(16)
            val n = minOf(16, plaintext.size - offset)
            System.arraycopy(plaintext, offset, block, 0, n)
            for (j in 0..15) block[j] = (block[j].toInt() xor x[j].toInt()).toByte()
            x = ecb.doFinal(block)
            offset += 16
        }
        val tagFull = x

        // Counter blocks
        fun counterBlock(counter: Int): ByteArray {
            val a = ByteArray(16)
            a[0] = 2 // L' = 2
            System.arraycopy(nonce12, 0, a, 1, 12)
            a[13] = ((counter ushr 16) and 0xFF).toByte()
            a[14] = ((counter ushr 8) and 0xFF).toByte()
            a[15] = (counter and 0xFF).toByte()
            return ecb.doFinal(a)
        }

        val s0 = counterBlock(0)
        val tag4 = ByteArray(4)
        for (j in 0..3) tag4[j] = (tagFull[j].toInt() xor s0[j].toInt()).toByte()

        val ciphertext = ByteArray(plaintext.size)
        offset = 0
        var counter = 1
        while (offset < plaintext.size) {
            val s = counterBlock(counter++)
            val n = minOf(16, plaintext.size - offset)
            for (j in 0 until n) {
                ciphertext[offset + j] = (plaintext[offset + j].toInt() xor s[j].toInt()).toByte()
            }
            offset += 16
        }

        return ciphertext + tag4
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().lowercase().removePrefix("0x")
        require(clean.length % 2 == 0) { "Hex length must be even" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }
}
