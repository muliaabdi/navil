package com.navil.android.service

import android.util.Base64
import com.navil.android.protocol.MiWearProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Streams maneuver vectors, and chunked JPEG frames to [com.navil.android.BandConstants.BAND_PACKAGE].
 */
internal class MiBandNavStreamer(private val transport: MiBandSppTransport) {
    private val frameCounter = AtomicInteger(1)
    private val frameGeneration = AtomicInteger(0)
    @Volatile private var lastFrameBytes: ByteArray? = null
    @Volatile private var lastFrameId: Int = -1
    @Volatile private var lastFrameChunks: List<String> = emptyList()
    private var lastVector = ""
    private var lastVectorMs = 0L
    private var lastAppConnectedMs = 0L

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
        unit: String = "km/h",
        overspeed: Boolean = false,
        arrowsOnly: Boolean = false,
        roundaboutExit: Int = 0,
        nextManeuver: String = "",
        nextDistance: String = "",
        ttsMuted: Boolean = false,
        phoneBat: Int = -1,
        gpsOk: Boolean = false,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            // Unchanged HUDs are skipped to spare the band; the periodic resend covers a reopened app.
            val state = "$speedKmh|$distance|$street|$maneuver|$orientation|$statusText|$progress|$sleep|$offRoute|$unit|$overspeed|$arrowsOnly|$roundaboutExit|$nextManeuver|$nextDistance|$ttsMuted|$phoneBat|$gpsOk"
            val now = System.currentTimeMillis()
            if (!vibrate && vibrateMode.isEmpty() && state == lastVector && now - lastVectorMs < 5_000L) {
                return MiBandSppClient.AuthReport(true, "HUD unchanged")
            }
            if (now - lastAppConnectedMs >= APP_CONNECTED_KEEPALIVE_MS) {
                markAppConnected(keys, packageName, fingerprint, now)
            }

            val payload = buildVectorJson(
                speedKmh = speedKmh,
                distance = distance,
                street = street,
                maneuver = maneuver,
                vibrateMode = vibrateMode,
                orientation = orientation,
                statusText = statusText,
                progress = progress,
                sleep = sleep,
                offRoute = offRoute,
                unit = unit,
                overspeed = overspeed,
                arrowsOnly = arrowsOnly,
                roundaboutExit = roundaboutExit,
                nextManeuver = nextManeuver,
                nextDistance = nextDistance,
                ttsMuted = ttsMuted,
                phoneBat = phoneBat,
                gpsOk = gpsOk
            ).toString().toByteArray(Charsets.UTF_8)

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

    fun sendCallAlert(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        state: String,
        caller: String,
        app: String,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            val payload = buildCallAlertJson(state, caller, app).toString().toByteArray(Charsets.UTF_8)
            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            val msg = "Call alert sent ($state, $app)"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to send call alert: ${e.message}")
        }
    }

    suspend fun sendFrame(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        jpegBytes: ByteArray,
        frameGenerationToken: Int = frameGeneration.incrementAndGet(),
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            if (lastFrameBytes?.contentEquals(jpegBytes) == true) {
                return MiBandSppClient.AuthReport(true, "Frame unchanged")
            }
            if (frameGeneration.get() != frameGenerationToken) {
                return MiBandSppClient.AuthReport(true, "Frame aborted (superseded)")
            }
            val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            // Keep chunks 480B (safe under Mi Band 9 MTU) the band only buffers them, so pacing is short.
            val chunkSize = 480
            val total = (b64.length + chunkSize - 1) / chunkSize
            val id = frameCounter.getAndIncrement()
            val chunks = ArrayList<String>(total)
            for (i in 0 until total) {
                val start = i * chunkSize
                val end = minOf(start + chunkSize, b64.length)
                chunks.add(b64.substring(start, end))
            }
            lastFrameId = id
            lastFrameChunks = chunks

            fun sendJson(obj: JSONObject) {
                val payload = obj.toString().toByteArray(Charsets.UTF_8)
                transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
            }

            sendJson(JSONObject().put("type", "jb").put("id", id).put("n", total))
            delay(20)

            for (i in 0 until total) {
                if (frameGeneration.get() != frameGenerationToken) {
                    onLog("Frame #$id aborted at chunk $i/$total (superseded)")
                    return MiBandSppClient.AuthReport(true, "Frame #$id aborted")
                }
                sendJson(
                    JSONObject()
                        .put("type", "jc")
                        .put("id", id)
                        .put("i", i)
                        .put("d", chunks[i])
                )
                delay(25)
            }
            if (frameGeneration.get() != frameGenerationToken) {
                return MiBandSppClient.AuthReport(true, "Frame #$id aborted")
            }
            // Let Mi Band 9 finish flushing the final writeArrayBuffer chunk before HUD arrow swaps.
            delay(20)
            lastFrameBytes = jpegBytes.copyOf()

            val msg = "Frame #$id sent (${jpegBytes.size}B JPEG, $total chunks)"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to send frame: ${e.message}")
        }
    }

    fun nextFrameGeneration(): Int = frameGeneration.incrementAndGet()

    suspend fun retransmitChunks(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        frameId: Int,
        missingIndices: List<Int>,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        val myGen = frameGeneration.get()
        val cachedId = lastFrameId
        val chunks = lastFrameChunks
        if (frameId != cachedId || chunks.isEmpty()) {
            return MiBandSppClient.AuthReport(false, "No cached chunks for frame #$frameId")
        }
        val valid = missingIndices.filter { it in chunks.indices }.distinct().take(MAX_RETRANSMIT_CHUNKS)
        if (valid.isEmpty()) {
            return MiBandSppClient.AuthReport(true, "No valid missing chunks")
        }
        return try {
            for (i in valid) {
                if (frameGeneration.get() != myGen || lastFrameId != frameId) {
                    onLog("Retransmit for frame #$frameId aborted (superseded)")
                    return MiBandSppClient.AuthReport(true, "Retransmit aborted")
                }
                val payload = JSONObject()
                    .put("type", "jc")
                    .put("id", frameId)
                    .put("i", i)
                    .put("d", chunks[i])
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyMessage(packageName, fingerprint, payload))
                delay(25)
            }
            val msg = "Retransmitted ${valid.size} chunk(s) for frame #$frameId: $valid"
            onLog(msg)
            MiBandSppClient.AuthReport(true, msg)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to retransmit chunks: ${e.message}")
        }
    }

    fun sendIdle(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        phoneBat: Int = -1,
        gpsOk: Boolean = false,
        onLog: (String) -> Unit
    ): MiBandSppClient.AuthReport {
        return try {
            frameGeneration.incrementAndGet()
            lastFrameBytes = null
            lastVector = ""
            lastAppConnectedMs = 0L
            val payload = buildIdleJson(phoneBat, gpsOk).toString().toByteArray(Charsets.UTF_8)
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
            lastFrameBytes = null
            transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyLaunchApp(packageName, fingerprint, uri))
            lastAppConnectedMs = System.currentTimeMillis()
            onLog("Opening Navil on Mi Band 9 ($uri)...")
            MiBandSppClient.AuthReport(true, "Launched $packageName")
        } catch (e: Exception) {
            MiBandSppClient.AuthReport(false, "Failed to launch band app: ${e.message}")
        }
    }

    private fun markAppConnected(
        keys: MiWearProtocol.SessionKeys,
        packageName: String,
        fingerprint: ByteArray,
        nowMs: Long
    ) {
        transport.sendEncrypted(keys, MiWearProtocol.buildThirdPartyAppStatus(packageName, fingerprint, status = 1))
        lastAppConnectedMs = nowMs
    }

    companion object {
        private const val APP_CONNECTED_KEEPALIVE_MS = 20_000L
        private const val MAX_RETRANSMIT_CHUNKS = 8
        internal fun buildVectorJson(
            speedKmh: Int,
            distance: String,
            street: String,
            maneuver: String,
            vibrateMode: String = "",
            orientation: String = "portrait",
            statusText: String = "",
            progress: Int = -1,
            sleep: Boolean = false,
            offRoute: Boolean = false,
            unit: String = "km/h",
            overspeed: Boolean = false,
            arrowsOnly: Boolean = false,
            roundaboutExit: Int = 0,
            nextManeuver: String = "",
            nextDistance: String = "",
            ttsMuted: Boolean = false,
            phoneBat: Int = -1,
            gpsOk: Boolean = false
        ): JSONObject {
            val vibrateValue: Any = if (vibrateMode.isNotEmpty()) vibrateMode else false
            return JSONObject()
                .put("type", "vec")
                .put("speed", speedKmh)
                .put("distance", distance)
                .put("street", street)
                .put("maneuver", maneuver)
                .put("vibrate", vibrateValue)
                .put("orientation", orientation)
                .put("sleep", sleep)
                .put("offRoute", offRoute)
                .put("unit", unit)
                .put("overspeed", overspeed)
                .put("arrowsOnly", arrowsOnly)
                .put("ttsMuted", ttsMuted)
                .put("phoneBat", if (phoneBat in 0..100) phoneBat else -1)
                .put("gpsOk", gpsOk)
                .apply {
                    if (statusText.isNotEmpty()) put("statusText", statusText)
                    if (progress >= 0) put("progress", progress)
                    if (roundaboutExit > 0) put("roundaboutExit", roundaboutExit)
                    if (nextManeuver.isNotEmpty()) put("nextManeuver", nextManeuver)
                    if (nextDistance.isNotEmpty()) put("nextDistance", nextDistance)
                }
        }

        internal fun buildIdleJson(phoneBat: Int = -1, gpsOk: Boolean = false): JSONObject =
            JSONObject()
                .put("type", "idle")
                .put("phoneBat", if (phoneBat in 0..100) phoneBat else -1)
                .put("gpsOk", gpsOk)

        internal fun buildCallAlertJson(state: String, caller: String, app: String): JSONObject =
            JSONObject()
                .put("type", "call")
                .put("state", state)
                .put("caller", caller)
                .put("app", app)
    }
}
