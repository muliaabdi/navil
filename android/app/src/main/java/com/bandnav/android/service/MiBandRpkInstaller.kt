package com.bandnav.android.service

import com.bandnav.android.protocol.MiWearProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Installs and removes Xiaomi Vela Quick Apps (.rpk) over an authenticated SPP session.
 */
internal class MiBandRpkInstaller(
    private val transport: MiBandSppTransport,
    private val probe: (type: Int, subtype: Int, label: String, onLog: (String) -> Unit) -> String
) {
    fun install(
        keys: MiWearProtocol.SessionKeys,
        packageId: String,
        rpkBytes: ByteArray,
        getFingerprint: () -> ByteArray? = { null },
        onOldRemoved: (() -> Unit)? = null,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        if (rpkBytes.isEmpty()) {
            return MiBandSppClient.AuthReport(false, "RPK file is empty.")
        }

        var stage = "prewarm"
        return try {
            onLog("RPK: pre-warm list (${rpkBytes.size}B, pkg=$packageId)...")
            probe(20, 0, "RpkList", onLog)

            // Mi Band 9 FW 2.3.98 ignores in-place overwrites; remove the old RPK first.
            val oldFp = getFingerprint()
            if (oldFp != null) {
                stage = "remove_old"
                onLog("RPK: removing previous version ($packageId) to avoid a stale cache...")
                transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyRemoveApp(packageId, oldFp))
                Thread.sleep(1_500)
                onOldRemoved?.invoke()
                probe(20, 0, "RpkAfterRemove", onLog)
            }

            stage = "install_req"
            val (blob, md5) = MiWearProtocol.buildMassBlob(rpkBytes, dataType = 64)
            transport.sendEncrypted(keys, MiWearProtocol.buildRpkInstallRequest(packageId, rpkBytes.size))
            onLog("RPK: menunggu persetujuan rpkInstallStart...")

            stage = "wait_start"
            val approved = waitForRpkApproval(keys, timeoutMs = 10_000, onLog = onLog)
                ?: return MiBandSppClient.AuthReport(false, "Timeout menunggu rpkInstallStart.")
            if (approved != 0) {
                return MiBandSppClient.AuthReport(false, "Band menolak install RPK (cmd=$approved).")
            }

            stage = "upload_req"
            onLog("RPK: approved (cmd=0). Sending DataUploadRequest...")
            transport.sendEncrypted(keys, MiWearProtocol.buildDataUploadRequest(md5, rpkBytes.size, dataType = 64))

            stage = "wait_ack"
            if (!waitForDataUploadAck(keys, timeoutMs = 8_000, onLog = onLog)) {
                return MiBandSppClient.AuthReport(false, "Timeout menunggu DataUploadAck.")
            }

            val total = upload(blob, "RPK", onLog) { stage = it }

            stage = "verify"
            onLog("RPK: upload done. Waiting for band verification...")
            Thread.sleep(2_500)
            // Drop the cached entry so only the band's fresh app list can confirm the install.
            onOldRemoved?.invoke()
            val verify = probe(20, 0, "RpkVerify", onLog)
            if (getFingerprint() == null) {
                MiBandSppClient.AuthReport(false, "RPK failed: $packageId is not in the band app list after upload.")
            } else {
                MiBandSppClient.AuthReport(true, "RPK OK ($total chunks) | $verify")
            }
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "RPK error [$stage]: ${e.message}")
        }
    }

    fun installWatchface(
        keys: MiWearProtocol.SessionKeys,
        id: String,
        face: ByteArray,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            // Remove an older copy so the band accepts the new one.
            transport.sendEncrypted(keys, MiWearProtocol.buildWatchfaceId(subtype = 2, id = id))
            Thread.sleep(1_500)

            onLog("Watchface: requesting install (${face.size}B)...")
            transport.sendEncrypted(keys, MiWearProtocol.buildWatchfaceInstallStart(id, face.size))
            val status = waitForWatchface(keys, 10_000, onLog) { it.firstVarint(5)?.toInt() }
                ?: return MiBandSppClient.AuthReport(false, "Watchface failed: no reply to the install request.")
            if (status != 0) {
                return MiBandSppClient.AuthReport(false, "Watchface failed: band status $status. Switch to another watchface and retry.")
            }

            val (blob, md5) = MiWearProtocol.buildMassBlob(face, dataType = 16)
            transport.sendEncrypted(keys, MiWearProtocol.buildDataUploadRequest(md5, face.size, dataType = 16))
            if (!waitForDataUploadAck(keys, timeoutMs = 8_000, onLog = onLog)) {
                return MiBandSppClient.AuthReport(false, "Watchface failed: timeout waiting for DataUploadAck.")
            }
            upload(blob, "Watchface", onLog)

            Thread.sleep(2_500)
            transport.sendEncrypted(keys, MiWearProtocol.buildWatchfaceId(subtype = 1, id = id))
            Thread.sleep(1_000)
            transport.sendEncrypted(keys, MiWearProtocol.buildCommand(type = 4, subtype = 0))
            val ids = waitForWatchface(keys, 5_000, onLog) { watchface ->
                watchface.firstBytes(1)?.let { list ->
                    MiWearProtocol.parsePb(list).bytes[1].orEmpty().mapNotNull { MiWearProtocol.parsePb(it).firstString(1) }
                }
            }.orEmpty()
            if (id in ids) {
                MiBandSppClient.AuthReport(true, "Watchface OK")
            } else {
                MiBandSppClient.AuthReport(false, "Watchface failed: not in the band list after upload.")
            }
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Watchface error: ${e.message}")
        }
    }

    /** Sends a mass blob over ch=2. Frag size <= 512 stays under Mi Band 9's max packet (~609B). */
    private fun upload(
        blob: ByteArray,
        label: String,
        onLog: (String) -> Unit,
        onStage: (String) -> Unit = {}
    ): Int {
        val fragSize = 512
        val total = (blob.size + fragSize - 1) / fragSize
        onLog("$label: upload $total chunk (${blob.size}B, frag=$fragSize) via ch=2 Mass...")
        for (i in 0 until total) {
            onStage("chunk_${i + 1}_of_$total")
            val start = i * fragSize
            val part = blob.copyOfRange(start, minOf(start + fragSize, blob.size))
            val pkt = ByteBuffer.allocate(4 + part.size)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putShort(total.toShort())
                .putShort((i + 1).toShort())
                .put(part)
                .array()
            transport.writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = transport.nextSeq(),
                    channel = MiWearProtocol.CH_MASS,
                    opcode = MiWearProtocol.OP_PLAIN,
                    payload = pkt
                )
            )
            if (i == 0 || (i + 1) % 10 == 0 || i == total - 1) {
                onLog("$label: chunk ${i + 1}/$total")
            }
            Thread.sleep(90)
        }
        return total
    }

    /** Reads frames until a watchface (type 4) reply for which [pick] returns a value. */
    private fun <T : Any> waitForWatchface(
        keys: MiWearProtocol.SessionKeys,
        timeoutMs: Long,
        onLog: (String) -> Unit,
        pick: (MiWearProtocol.PbMessage) -> T?
    ): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val resp = transport.readNextDataFrame(remaining, onLog) ?: return null
            val cmd = MiWearProtocol.parsePb(decryptIfNeeded(keys, resp))
            if (cmd.firstVarint(1)?.toInt() == 4) {
                val value = cmd.firstBytes(6)?.let { pick(MiWearProtocol.parsePb(it)) }
                if (value != null) return value
            }
        }
        return null
    }

    fun uninstall(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        onRemoved: () -> Unit,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyRemoveApp(packageName, fingerprint))
            onLog("Remove RPK: sending REMOVE_APP ($packageName)...")
            Thread.sleep(1_500)
            onRemoved()
            val verify = probe(20, 0, "RpkVerify", onLog)
            MiBandSppClient.AuthReport(true, "Removed $packageName | $verify")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to remove $packageName: ${e.message}")
        }
    }

    private fun waitForRpkApproval(
        keys: MiWearProtocol.SessionKeys,
        timeoutMs: Long,
        onLog: (String) -> Unit
    ): Int? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val resp = transport.readNextDataFrame(remaining, onLog) ?: return null
            val decoded = decryptIfNeeded(keys, resp)
            val cmd = MiWearProtocol.parsePb(decoded)
            if (cmd.firstVarint(1)?.toInt() == 20) {
                val rpkMsg = cmd.firstBytes(22)?.let { MiWearProtocol.parsePb(it) }
                val startMsg = rpkMsg?.firstBytes(3)?.let { MiWearProtocol.parsePb(it) }
                val cmdVal = startMsg?.firstVarint(1)?.toInt()
                if (cmdVal != null) return cmdVal
            }
        }
        return null
    }

    private fun waitForDataUploadAck(
        keys: MiWearProtocol.SessionKeys,
        timeoutMs: Long,
        onLog: (String) -> Unit
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val resp = transport.readNextDataFrame(remaining, onLog) ?: return false
            val decoded = decryptIfNeeded(keys, resp)
            if (MiWearProtocol.parsePb(decoded).firstVarint(1)?.toInt() == 22) {
                return true
            }
        }
        return false
    }

    private fun decryptIfNeeded(
        keys: MiWearProtocol.SessionKeys,
        resp: MiWearProtocol.DataPayload
    ): ByteArray {
        return if (resp.opcode == MiWearProtocol.OP_ENCRYPTED) {
            MiWearProtocol.aes128Ctr(keys.decKey, resp.payload)
        } else {
            resp.payload
        }
    }
}
