package com.bandnav.android.service

import android.util.Base64
import com.bandnav.android.protocol.MiWearProtocol
import org.json.JSONObject

/**
 * Streams maneuver vectors, and chunked JPEG frames to [com.bandnav.android.BandConstants.BAND_PACKAGE].
 */
internal class MiBandNavStreamer(private val transport: MiBandSppTransport) {
    private var frameCounter: Int = 1
    private var lastVector = ""
    private var lastVectorMs = 0L

    fun sendVector(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        vibrate: Boolean,
        vibrateMode: String = if (vibrate) "short" else "",
        orientation: String = "portrait",
        statusText: String = "",
        progress: Int = -1,
        sleep: Boolean = false,
        offRoute: Boolean = false,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            // Unchanged HUDs are skipped to spare the band; the periodic resend covers a reopened app.
            val state = "$speedKmh|$distance|$street|$maneuver|$orientation|$statusText|$progress|$sleep|$offRoute"
            val now = System.currentTimeMillis()
            if (!vibrate && vibrateMode.isEmpty() && state == lastVector && now - lastVectorMs < 5_000L) {
                return MiBandSppClient.AuthReport(true, "HUD unchanged")
            }
            markAppConnected(keys, packageName, fingerprint)

            val vibrateValue: Any = if (vibrateMode.isNotEmpty()) vibrateMode else false
            val json = JSONObject()
                .put("type", "vec")
                .put("speed", speedKmh)
                .put("distance", distance)
                .put("street", street)
                .put("maneuver", maneuver)
                .put("vibrate", vibrateValue)
                .put("orientation", orientation)
                .put("sleep", sleep)
                .put("offRoute", offRoute)
            if (statusText.isNotEmpty()) json.put("statusText", statusText)
            if (progress >= 0) json.put("progress", progress)
            val payload = json.toString().toByteArray(Charsets.UTF_8)

            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            lastVector = state
            lastVectorMs = now
            val msg = "Vector/HUD sent (${payload.size}B, $maneuver, $orientation, sleep=$sleep)"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to send vector map: ${e.message}")
        }
    }

    fun sendFrame(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        jpegBytes: ByteArray,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            // Keep chunks 480B (safe under Mi Band 9 MTU) the band only buffers them, so pacing is short.
            val chunkSize = 480
            val total = (b64.length + chunkSize - 1) / chunkSize
            val id = frameCounter++

            fun sendJson(obj: JSONObject) {
                val payload = obj.toString().toByteArray(Charsets.UTF_8)
                transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            }

            sendJson(JSONObject().put("type", "jb").put("id", id).put("n", total))
            Thread.sleep(40)

            for (i in 0 until total) {
                val start = i * chunkSize
                val end = minOf(start + chunkSize, b64.length)
                sendJson(
                    JSONObject()
                        .put("type", "jc")
                        .put("id", id)
                        .put("i", i)
                        .put("d", b64.substring(start, end))
                )
                Thread.sleep(40)
            }
            // Let Mi Band 9 finish flushing the final writeArrayBuffer chunk before HUD arrow swaps.
            Thread.sleep(60)

            val msg = "Frame #$id sent (${jpegBytes.size}B JPEG, $total chunks)"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to send frame: ${e.message}")
        }
    }

    fun sendIdle(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            lastVector = ""
            val payload = JSONObject().put("type", "idle").toString().toByteArray(Charsets.UTF_8)
            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            onLog("Band set to standby.")
            MiBandSppClient.AuthReport(true, "Standby")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to send standby: ${e.message}")
        }
    }

    fun launchApp(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        uri: String = "/pages/index",
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyLaunchApp(packageName, fingerprint, uri))
            onLog("Opening Navil on Mi Band 9 ($uri)...")
            MiBandSppClient.AuthReport(true, "Launched $packageName")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to launch band app: ${e.message}")
        }
    }

    private fun markAppConnected(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray
    ) {
        transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyAppStatus(packageName, fingerprint, status = 1))
        Thread.sleep(80)
    }
}
