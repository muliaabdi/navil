package com.bandnav.android.service

import android.util.Base64
import com.bandnav.android.protocol.MiWearProtocol
import org.json.JSONArray
import org.json.JSONObject

/**
 * Streams navigation HUD, maneuver vectors, and chunked JPEG frames to `com.bandnav.band`.
 */
internal class MiBandNavStreamer(private val transport: MiBandSppTransport) {
    private var frameCounter: Int = 1

    fun sendHud(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        speedKmh: Int,
        distance: String,
        street: String,
        vibrate: Boolean,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            markAppConnected(keys, packageName, fingerprint)
            val json = JSONObject()
                .put("type", "nav")
                .put("speed", speedKmh)
                .put("distance", distance)
                .put("street", street)
                .put("vibrate", vibrate)
                .toString()
                .toByteArray(Charsets.UTF_8)

            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, json))
            onLog("HUD terkirim ke $packageName (${json.size}B): $speedKmh km/h, $distance, $street")
            MiBandSppClient.AuthReport(true, "HUD terkirim ke Mi Band 9 ($distance · $street)")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Gagal kirim HUD: ${e.message}")
        }
    }

    fun sendVector(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        points: List<Pair<Int, Int>>,
        roads: List<List<Pair<Int, Int>>>,
        vibrate: Boolean,
        vibrateMode: String = if (vibrate) "short" else "",
        orientation: String = "portrait",
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            markAppConnected(keys, packageName, fingerprint)

            val ptsArr = JSONArray()
            points.take(14).forEach { (x, y) ->
                ptsArr.put(JSONArray().put(x).put(y))
            }
            val roadsArr = JSONArray()
            roads.take(6).forEach { poly ->
                val line = JSONArray()
                poly.take(6).forEach { (x, y) ->
                    line.put(JSONArray().put(x).put(y))
                }
                if (line.length() >= 2) roadsArr.put(line)
            }
            val vibrateValue: Any = if (vibrateMode.isNotEmpty()) vibrateMode else false
            val payload = JSONObject()
                .put("type", "vec")
                .put("speed", speedKmh)
                .put("distance", distance)
                .put("street", street)
                .put("maneuver", maneuver)
                .put("vibrate", vibrateValue)
                .put("orientation", orientation)
                .put("pts", ptsArr)
                .put("roads", roadsArr)
                .toString()
                .toByteArray(Charsets.UTF_8)

            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            val msg = "Vector/HUD terkirim (${payload.size}B, $maneuver, $orientation)"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Gagal kirim vector map: ${e.message}")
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
            // Keep chunks 480B (safe under Mi Band 9 MTU) with 90ms pacing for faster sync.
            val chunkSize = 480
            val total = (b64.length + chunkSize - 1) / chunkSize
            val id = frameCounter++

            fun sendJson(obj: JSONObject) {
                val payload = obj.toString().toByteArray(Charsets.UTF_8)
                transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            }

            sendJson(JSONObject().put("type", "jb").put("id", id).put("n", total))
            Thread.sleep(140)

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
                Thread.sleep(110)
            }
            // Let Mi Band 9 finish flushing the final writeArrayBuffer chunk before HUD arrow swaps.
            Thread.sleep(220)

            val msg = "Frame #$id terkirim (${jpegBytes.size}B JPEG, $total chunks)"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Gagal kirim frame: ${e.message}")
        }
    }

    fun sendIdle(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            val payload = JSONObject().put("type", "idle").toString().toByteArray(Charsets.UTF_8)
            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            onLog("Band disetel ke tampilan standby.")
            MiBandSppClient.AuthReport(true, "Standby")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Gagal kirim standby: ${e.message}")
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
