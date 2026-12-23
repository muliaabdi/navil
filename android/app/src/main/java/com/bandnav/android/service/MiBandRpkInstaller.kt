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

            // Keep fragSize <= 512 to stay safely under Mi Band 9's negotiated max packet size (~609B).
            val fragSize = 512
            val total = (blob.size + fragSize - 1) / fragSize
            onLog("RPK: upload $total chunk (${blob.size}B, frag=$fragSize) via ch=2 Mass...")
            for (i in 0 until total) {
                stage = "chunk_${i + 1}_of_$total"
                val start = i * fragSize
                val end = minOf(start + fragSize, blob.size)
                val part = blob.copyOfRange(start, end)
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
                    onLog("RPK: chunk ${i + 1}/$total")
                }
                Thread.sleep(90)
            }

            stage = "verify"
            onLog("RPK: upload done. Waiting for band verification...")
            Thread.sleep(2_500)
            val verify = probe(20, 0, "RpkVerify", onLog)
            MiBandSppClient.AuthReport(true, "RPK OK ($total chunks) | $verify")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "RPK error [$stage]: ${e.message}")
        }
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
