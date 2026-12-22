package com.bandnav.android.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import com.bandnav.android.protocol.MiWearProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.UUID

/**
 * Direct Classic Bluetooth SPP (RFCOMM channel 5) client for Xiaomi Smart Band 9 (vela-v5).
 * Runs SessionConfig + 3-step MiWear auth handshake + encrypted system commands.
 */
class MiBandSppClient(context: Context) {
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter
    private val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var sessionKeys: MiWearProtocol.SessionKeys? = null
    private var txSeq: Int = 2
    private var rxBuffer: ByteArray = ByteArray(0)
    @Volatile private var autoAckEnabled: Boolean = false
    private val appFingerprints = mutableMapOf<String, ByteArray>()
    private val appDisplayNames = mutableMapOf<String, String>()
    private var frameCounter: Int = 1
    private val connectMutex = Mutex()

    private val _authState = kotlinx.coroutines.flow.MutableStateFlow(false)
    val authState: kotlinx.coroutines.flow.StateFlow<Boolean> = _authState

    private val _statusText = kotlinx.coroutines.flow.MutableStateFlow("Band Disconnected")
    val statusText: kotlinx.coroutines.flow.StateFlow<String> = _statusText

    private val _batteryPercent = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)
    val batteryPercent: kotlinx.coroutines.flow.StateFlow<Int?> = _batteryPercent

    private val _installedAppCount = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)
    val installedAppCount: kotlinx.coroutines.flow.StateFlow<Int?> = _installedAppCount

    private val _firmwareVersion = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val firmwareVersion: kotlinx.coroutines.flow.StateFlow<String?> = _firmwareVersion

    val isAuthenticated: Boolean
        get() = sessionKeys != null && socket?.isConnected == true

    data class AuthReport(
        val authenticated: Boolean,
        val details: String
    )

    /**
     * Reuses the active SPP session or automatically reconnects + authenticates
     * using locally saved pairing metadata (1-tap / zero-tab-switch UX).
     */
    suspend fun ensureConnected(
        prefs: BandPreferences,
        forceFresh: Boolean = false,
        onLog: (String) -> Unit
    ): AuthReport = connectMutex.withLock {
        if (!forceFresh && isAuthenticated) {
            return@withLock AuthReport(true, "Already connected")
        }
        if (forceFresh) {
            close()
            kotlinx.coroutines.delay(350)
        }
        val mac = prefs.macAddress
            ?: return@withLock AuthReport(false, "MAC belum tersimpan.")
        val key = prefs.authKeyHex
            ?: return@withLock AuthReport(false, "authKey belum tersimpan.")
        _statusText.value = "Connecting..."
        val report = connectAndAuthInternal(mac, key, onLog)
        if (!report.authenticated) {
            _statusText.value = "Disconnected"
        }
        report
    }

    @SuppressLint("MissingPermission")
    suspend fun connectAndAuth(
        macAddress: String,
        authKeyHex: String,
        onLog: (String) -> Unit
    ): AuthReport = connectMutex.withLock {
        connectAndAuthInternal(macAddress, authKeyHex, onLog)
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndAuthInternal(
        macAddress: String,
        authKeyHex: String,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        close()
        Thread.sleep(250)
        val bt = adapter ?: return@withContext AuthReport(false, "Bluetooth adapter tidak tersedia.")
        if (!bt.isEnabled) return@withContext AuthReport(false, "Bluetooth nonaktif.")

        val authKey = runCatching { MiWearProtocol.hexToBytes(authKeyHex) }.getOrNull()
        if (authKey == null || authKey.size != 16) {
            return@withContext AuthReport(false, "authKey harus 16 byte (32 hex).")
        }

        val device = runCatching { bt.getRemoteDevice(macAddress.uppercase()) }.getOrNull()
            ?: return@withContext AuthReport(false, "MAC tidak valid: $macAddress")

        onLog("SPP: menghubungkan ke $macAddress (ch 5)...")
        val sock = openRfcommSocket(device)
        try {
            bt.cancelDiscovery()
            sock.connect()
        } catch (e: Exception) {
            runCatching { sock.close() }
            return@withContext AuthReport(false, "SPP connect gagal: ${e.message}")
        }

        socket = sock
        input = sock.inputStream
        output = sock.outputStream
        txSeq = 2
        startReaderLoop(sock.inputStream, onLog)

        try {
            // 1. Send SessionConfig (NEVER send legacy BA DC FE hello)
            onLog("SPP: kirim SessionConfig...")
            writeRaw(MiWearProtocol.SESSION_CONFIG_FRAME)
            val cfgResp = readNextFrame(timeoutMs = 5_000, onLog = onLog)
                ?: return@withContext AuthReport(false, "Tidak ada balasan SessionConfig dari band.")
            onLog("SPP: SessionConfig OK (type=${cfgResp.type}, seq=${cfgResp.seq}, len=${cfgResp.body.size}, hex=${MiWearProtocol.bytesToHex(cfgResp.body)})")

            // 2. Auth Step 1 (PhoneNonce) — MUST use seq = 0 per vela-v5 SPP sequence!
            val phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val step1Payload = MiWearProtocol.buildAuthStep1(phoneNonce)
            val step1Frame = MiWearProtocol.encodeDataFrame(
                seq = 0,
                channel = MiWearProtocol.CH_PB,
                opcode = MiWearProtocol.OP_PLAIN,
                payload = step1Payload
            )
            onLog("SPP: kirim Auth Step 1 (seq=0, ${step1Frame.size}B)...")
            writeRaw(step1Frame)

            val watchResp = readNextDataFrame(timeoutMs = 10_000, onLog = onLog)
                ?: return@withContext AuthReport(false, "Tidak ada balasan WatchNonce.")
            val cmd1 = MiWearProtocol.parsePb(watchResp.payload)
            val auth1 = cmd1.firstBytes(3)?.let { MiWearProtocol.parsePb(it) }
            val watchNonceMsg = auth1?.firstBytes(31)?.let { MiWearProtocol.parsePb(it) }
            val watchNonce = watchNonceMsg?.firstBytes(1)
            val watchHmac = watchNonceMsg?.firstBytes(2)

            if (watchNonce == null || watchHmac == null) {
                return@withContext AuthReport(
                    false,
                    "WatchNonce kosong (hex=${MiWearProtocol.bytesToHex(watchResp.payload.take(32).toByteArray())})"
                )
            }

            // 3. Derive keys & verify watch HMAC
            val keys = MiWearProtocol.deriveSessionKeys(authKey, phoneNonce, watchNonce)
            if (!MiWearProtocol.verifyWatchHmac(keys.decKey, watchNonce, phoneNonce, watchHmac)) {
                return@withContext AuthReport(false, "HMAC watch tidak cocok — cek kembali encryptKey/authKey.")
            }
            onLog("SPP: Watch HMAC VALID! Mengirim Auth Step 2 (seq=1)...")

            // 4. Auth Step 2 (HMAC + AES-CCM encrypted DeviceInfo) — seq = 1
            val step2Payload = MiWearProtocol.buildAuthStep2(
                keys = keys,
                phoneNonce = phoneNonce,
                watchNonce = watchNonce,
                phoneModel = Build.MODEL ?: "Android",
                region = "ID"
            )
            val step2Frame = MiWearProtocol.encodeDataFrame(
                seq = 1,
                channel = MiWearProtocol.CH_PB,
                opcode = MiWearProtocol.OP_PLAIN,
                payload = step2Payload
            )
            writeRaw(step2Frame)

            val confirmResp = readNextDataFrame(timeoutMs = 10_000, onLog = onLog)
                ?: return@withContext AuthReport(false, "Tidak ada balasan Auth Confirm.")

            sessionKeys = keys
            autoAckEnabled = true
            _authState.value = true
            _statusText.value = "Mi Band 9 Connected"
            onLog("SPP: AUTH SUKSES! (resp len=${confirmResp.payload.size})")

            // 5. Probe battery (type=2, subtype=1) + device info (type=2, subtype=2) + rpk list (type=20, subtype=0)
            val batSummary = sendEncryptedProbe(type = 2, subtype = 1, label = "Battery", onLog = onLog)
            val infoSummary = sendEncryptedProbe(type = 2, subtype = 2, label = "DeviceInfo", onLog = onLog)
            val rpkSummary = sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)

            AuthReport(true, "AUTH OK | $batSummary | $infoSummary | $rpkSummary")
        } catch (e: Exception) {
            AuthReport(false, "Auth error: ${e.message}")
        }
    }

    /**
     * Sends a live navigation HUD JSON packet directly to `com.bandnav.band` via
     * ThirdpartyApp SEND_PHONE_MESSAGE (Command{type=20, subtype=8}).
     */
    suspend fun sendNavHud(
        packageName: String = "com.bandnav.band",
        speedKmh: Int,
        distance: String,
        street: String,
        vibrate: Boolean = true,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val keys = sessionKeys
            ?: return@withContext AuthReport(false, "Belum auth SPP — jalankan Auth & Tes (SPP) dulu.")

        var fp = appFingerprints[packageName]
        if (fp == null) {
            sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
            fp = appFingerprints[packageName]
        }
        if (fp == null) {
            return@withContext AuthReport(false, "Fingerprint $packageName tidak ditemukan di RpkList.")
        }

        try {
            // 1. Mark companion app CONNECTED (triggers conn.onopen)
            val statusCmd = MiWearProtocol.buildThirdPartyAppStatus(packageName, fp, status = 1)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, statusCmd)
                )
            )
            Thread.sleep(80)

            // 2. Send JSON payload (triggers conn.onmessage)
            val json = org.json.JSONObject()
                .put("type", "nav")
                .put("speed", speedKmh)
                .put("distance", distance)
                .put("street", street)
                .put("vibrate", vibrate)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val msgCmd = MiWearProtocol.buildThirdPartyMessage(packageName, fp, json)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, msgCmd)
                )
            )
            onLog("HUD terkirim ke $packageName (${json.size}B): $speedKmh km/h, $distance, $street")
            AuthReport(true, "HUD terkirim ke Mi Band 9 ($distance · $street)")
        } catch (e: Exception) {
            AuthReport(false, "Gagal kirim HUD: ${e.message}")
        }
    }

    /**
     * Sends a single compact vector map packet (~250B JSON, 1 SPP frame!) directly to
     * `com.bandnav.band` v0.3.0 `<canvas>` renderer. Zero base64, zero JPEG decoder, zero reboot.
     */
    suspend fun sendNavVector(
        packageName: String = "com.bandnav.band",
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        points: List<Pair<Int, Int>>,
        roads: List<List<Pair<Int, Int>>> = emptyList(),
        vibrate: Boolean = false,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val keys = sessionKeys
            ?: return@withContext AuthReport(false, "Belum auth SPP — jalankan Auth & Tes (SPP) dulu.")

        var fp = appFingerprints[packageName]
        if (fp == null) {
            sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
            fp = appFingerprints[packageName]
        }
        if (fp == null) {
            return@withContext AuthReport(false, "Fingerprint $packageName tidak ditemukan.")
        }

        try {
            // 1. Mark companion app CONNECTED (triggers conn.onopen, required before 20/8)
            val statusCmd = MiWearProtocol.buildThirdPartyAppStatus(packageName, fp, status = 1)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, statusCmd)
                )
            )
            Thread.sleep(80)

            // 2. Send compact vector map JSON
            val ptsArr = org.json.JSONArray()
            points.take(14).forEach { (x, y) ->
                ptsArr.put(org.json.JSONArray().put(x).put(y))
            }
            val roadsArr = org.json.JSONArray()
            roads.take(6).forEach { poly ->
                val line = org.json.JSONArray()
                poly.take(6).forEach { (x, y) ->
                    line.put(org.json.JSONArray().put(x).put(y))
                }
                if (line.length() >= 2) roadsArr.put(line)
            }
            val payload = org.json.JSONObject()
                .put("type", "vec")
                .put("speed", speedKmh)
                .put("distance", distance)
                .put("street", street)
                .put("maneuver", maneuver)
                .put("vibrate", vibrate)
                .put("pts", ptsArr)
                .put("roads", roadsArr)
                .toString()
                .toByteArray(Charsets.UTF_8)

            val cmd = MiWearProtocol.buildThirdPartyMessage(packageName, fp, payload)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, cmd)
                )
            )
            val msg = "Vector map terkirim (${payload.size}B, ${points.size} titik)"
            onLog(msg)
            AuthReport(true, msg)
        } catch (e: Exception) {
            AuthReport(false, "Gagal kirim vector map: ${e.message}")
        }
    }

    /**
     * Streams a 192x490 JPEG frame to `com.bandnav.band` as chunked Base64 JSON messages
     * over ThirdpartyApp SEND_PHONE_MESSAGE (Command{type=20, subtype=8}).
     */
    suspend fun sendNavFrame(
        packageName: String = "com.bandnav.band",
        jpegBytes: ByteArray,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val keys = sessionKeys
            ?: return@withContext AuthReport(false, "Belum auth SPP — jalankan Auth & Tes (SPP) dulu.")

        var fp = appFingerprints[packageName]
        if (fp == null) {
            sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
            fp = appFingerprints[packageName]
        }
        if (fp == null) {
            return@withContext AuthReport(false, "Fingerprint $packageName tidak ditemukan.")
        }

        try {
            val b64 = android.util.Base64.encodeToString(jpegBytes, android.util.Base64.NO_WRAP)
            // Keep chunks 480B (safe under Mi Band 9 MTU) and 130ms pacing for direct flash append.
            val chunkSize = 480
            val total = (b64.length + chunkSize - 1) / chunkSize
            val id = frameCounter++

            fun sendJson(obj: org.json.JSONObject) {
                val payload = obj.toString().toByteArray(Charsets.UTF_8)
                val cmd = MiWearProtocol.buildThirdPartyMessage(packageName, fp, payload)
                writeRaw(
                    MiWearProtocol.encodeDataFrame(
                        seq = nextSeq(),
                        channel = MiWearProtocol.CH_PB,
                        opcode = MiWearProtocol.OP_ENCRYPTED,
                        payload = MiWearProtocol.aes128Ctr(keys.encKey, cmd)
                    )
                )
            }

            // Begin frame (`jb` / `jc` streams directly to internal://files/nav_a|b.jpg on Mi Band 9)
            sendJson(org.json.JSONObject().put("type", "jb").put("id", id).put("n", total))
            Thread.sleep(160)

            for (i in 0 until total) {
                val start = i * chunkSize
                val end = minOf(start + chunkSize, b64.length)
                val part = b64.substring(start, end)
                sendJson(
                    org.json.JSONObject()
                        .put("type", "jc")
                        .put("id", id)
                        .put("i", i)
                        .put("d", part)
                )
                Thread.sleep(130)
            }

            val msg = "Frame #$id terkirim (${jpegBytes.size}B JPEG, $total chunks)"
            onLog(msg)
            AuthReport(true, msg)
        } catch (e: Exception) {
            AuthReport(false, "Gagal kirim frame: ${e.message}")
        }
    }

    /**
     * Returns installed third-party RPK apps (packageId -> displayName) from the last RpkList query.
     */
    suspend fun fetchInstalledRpks(onLog: (String) -> Unit): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        if (!isAuthenticated) return@withContext emptyList()
        sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
        appFingerprints.keys.sorted().map { pkg ->
            pkg to (appDisplayNames[pkg] ?: pkg)
        }
    }

    /**
     * Uninstalls a third-party RPK app via Command{type=20, subtype=3} (REMOVE_APP).
     */
    suspend fun uninstallRpk(
        packageName: String,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val keys = sessionKeys
            ?: return@withContext AuthReport(false, "Belum auth SPP.")
        var fp = appFingerprints[packageName]
        if (fp == null) {
            sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
            fp = appFingerprints[packageName]
        }
        if (fp == null) {
            return@withContext AuthReport(false, "Fingerprint $packageName tidak ditemukan.")
        }
        try {
            val cmd = MiWearProtocol.buildThirdPartyRemoveApp(packageName, fp)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, cmd)
                )
            )
            onLog("Hapus RPK: mengirim REMOVE_APP ($packageName)...")
            Thread.sleep(1_500)
            appFingerprints.remove(packageName)
            appDisplayNames.remove(packageName)
            val verify = sendEncryptedProbe(type = 20, subtype = 0, label = "RpkVerify", onLog = onLog)
            AuthReport(true, "Berhasil hapus $packageName | $verify")
        } catch (e: Exception) {
            AuthReport(false, "Gagal hapus $packageName: ${e.message}")
        }
    }

    /**
     * Installs a Xiaomi Vela Quick App (.rpk) over the already-authenticated SPP session
     * using Command{type=20} + Command{type=22} + Mass channel (ch=2, 963B chunks, ~70ms pacing).
     */
    suspend fun installRpk(
        packageId: String,
        rpkBytes: ByteArray,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val keys = sessionKeys
            ?: return@withContext AuthReport(false, "Belum auth SPP — jalankan Auth & Tes (SPP) dulu.")
        if (rpkBytes.isEmpty()) {
            return@withContext AuthReport(false, "File RPK kosong.")
        }

        var stage = "init"
        try {
            // 1. Pre-warm RPK service on band
            stage = "prewarm"
            onLog("RPK: pre-warm list (${rpkBytes.size}B, pkg=$packageId)...")
            sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)

            // 2. Request install (type=20, subtype=1)
            stage = "install_req"
            val (blob, md5) = MiWearProtocol.buildMassBlob(rpkBytes, dataType = 64)
            val cmdInstall = MiWearProtocol.buildRpkInstallRequest(packageId, rpkBytes.size)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, cmdInstall)
                )
            )
            onLog("RPK: menunggu persetujuan rpkInstallStart...")

            stage = "wait_start"
            val approved = waitForRpkApproval(keys, timeoutMs = 10_000, onLog = onLog)
                ?: return@withContext AuthReport(false, "Timeout menunggu rpkInstallStart.")
            if (approved != 0) {
                return@withContext AuthReport(false, "Band menolak install RPK (cmd=$approved).")
            }

            // 3. Immediately send DataUploadRequest (type=22, subtype=0)
            stage = "upload_req"
            onLog("RPK: disetujui (cmd=0)! Kirim DataUploadRequest...")
            val cmdDu = MiWearProtocol.buildDataUploadRequest(md5, rpkBytes.size, dataType = 64)
            writeRaw(
                MiWearProtocol.encodeDataFrame(
                    seq = nextSeq(),
                    channel = MiWearProtocol.CH_PB,
                    opcode = MiWearProtocol.OP_ENCRYPTED,
                    payload = MiWearProtocol.aes128Ctr(keys.encKey, cmdDu)
                )
            )

            stage = "wait_ack"
            val gotAck = waitForDataUploadAck(keys, timeoutMs = 8_000, onLog = onLog)
            if (!gotAck) {
                return@withContext AuthReport(false, "Timeout menunggu DataUploadAck.")
            }

            // 4. Stream chunks over Mass channel (ch=2, opcode=1 Plain)
            // Keep fragSize <= 512 to stay safely under Mi Band 9's negotiated max packet size (~609B).
            val fragSize = 512
            val total = (blob.size + fragSize - 1) / fragSize
            onLog("RPK: upload $total chunk (${blob.size}B, frag=$fragSize) via ch=2 Mass...")
            for (i in 0 until total) {
                stage = "chunk_${i + 1}_of_$total"
                val start = i * fragSize
                val end = minOf(start + fragSize, blob.size)
                val part = blob.copyOfRange(start, end)
                val pkt = java.nio.ByteBuffer.allocate(4 + part.size)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .putShort(total.toShort())
                    .putShort((i + 1).toShort())
                    .put(part)
                    .array()
                writeRaw(
                    MiWearProtocol.encodeDataFrame(
                        seq = nextSeq(),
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
            onLog("RPK: upload selesai. Menunggu verifikasi band...")
            Thread.sleep(2_500)
            val verify = sendEncryptedProbe(type = 20, subtype = 0, label = "RpkVerify", onLog = onLog)
            AuthReport(true, "RPK OK ($total chunks) | $verify")
        } catch (e: Exception) {
            AuthReport(false, "RPK error [$stage]: ${e.message}")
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
            val resp = readNextDataFrame(timeoutMs = remaining, onLog = onLog) ?: return null
            val decoded = if (resp.opcode == MiWearProtocol.OP_ENCRYPTED) {
                MiWearProtocol.aes128Ctr(keys.decKey, resp.payload)
            } else {
                resp.payload
            }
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
            val resp = readNextDataFrame(timeoutMs = remaining, onLog = onLog) ?: return false
            val decoded = if (resp.opcode == MiWearProtocol.OP_ENCRYPTED) {
                MiWearProtocol.aes128Ctr(keys.decKey, resp.payload)
            } else {
                resp.payload
            }
            val cmd = MiWearProtocol.parsePb(decoded)
            if (cmd.firstVarint(1)?.toInt() == 22) {
                return true
            }
        }
        return false
    }

    private fun sendEncryptedProbe(
        type: Int,
        subtype: Int,
        label: String,
        onLog: (String) -> Unit
    ): String {
        val keys = sessionKeys ?: return "$label=no-keys"
        val plain = MiWearProtocol.buildCommand(type = type, subtype = subtype)
        val encrypted = MiWearProtocol.aes128Ctr(keys.encKey, plain)
        val frame = MiWearProtocol.encodeDataFrame(
            seq = nextSeq(),
            channel = MiWearProtocol.CH_PB,
            opcode = MiWearProtocol.OP_ENCRYPTED,
            payload = encrypted
        )
        writeRaw(frame)
        // Wait for a response matching the requested Command.type (ignore async event pushes).
        val deadline = System.currentTimeMillis() + 3_500
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val resp = readNextDataFrame(timeoutMs = remaining, onLog = onLog) ?: break
            val decoded = if (resp.opcode == MiWearProtocol.OP_ENCRYPTED) {
                MiWearProtocol.aes128Ctr(keys.decKey, resp.payload)
            } else {
                resp.payload
            }
            val cmd = MiWearProtocol.parsePb(decoded)
            val respType = cmd.firstVarint(1)?.toInt() ?: -1
            val respSub = cmd.firstVarint(2)?.toInt() ?: -1
            if (respType == type && respSub == subtype) {
                val summary = formatDecodedProbe(type, subtype, cmd, decoded)
                onLog("SPP $label ($respType/$respSub, ${decoded.size}B): $summary")
                return summary
            } else {
                onLog("SPP async ($respType/$respSub, ${decoded.size}B): ${MiWearProtocol.bytesToHex(decoded.take(16).toByteArray())}")
            }
        }
        return "$label=timeout"
    }

    private fun formatDecodedProbe(type: Int, subtype: Int, cmd: MiWearProtocol.PbMessage, raw: ByteArray): String {
        if (type == 2 && subtype == 1) {
            val sys = cmd.firstBytes(4)?.let { MiWearProtocol.parsePb(it) }
            // system(4) -> power(2) -> battery(1) -> level(1)
            val power = sys?.firstBytes(2)?.let { MiWearProtocol.parsePb(it) }
            val battery = power?.firstBytes(1)?.let { MiWearProtocol.parsePb(it) }
            val level = battery?.firstVarint(1)
            if (level != null && level in 0..100) {
                _batteryPercent.value = level.toInt()
                return "Bat=${level}%"
            }
        }
        if (type == 2 && subtype == 2) {
            val sys = cmd.firstBytes(4)?.let { MiWearProtocol.parsePb(it) }
            val devInfo = sys?.firstBytes(3)?.let { MiWearProtocol.parsePb(it) }
                ?: sys?.firstBytes(2)?.let { MiWearProtocol.parsePb(it) }
            val serial = devInfo?.firstString(1)
            val fw = devInfo?.firstString(2) ?: devInfo?.firstString(3)
            if (fw != null) {
                _firmwareVersion.value = fw
            }
            if (serial != null || fw != null) {
                return listOfNotNull(serial, fw).joinToString(" / ")
            }
        }
        if (type == 20) {
            val rpkMsg = cmd.firstBytes(22)?.let { MiWearProtocol.parsePb(it) }
            val rpkList = rpkMsg?.firstBytes(1)?.let { MiWearProtocol.parsePb(it) }
            val apps = rpkList?.bytes?.get(1).orEmpty().mapNotNull { entry ->
                val item = MiWearProtocol.parsePb(entry)
                val pkg = item.firstString(1)
                val fp = item.firstBytes(2)
                val displayName = item.firstString(5) ?: pkg
                if (pkg != null && fp != null) {
                    appFingerprints[pkg] = fp
                    if (displayName != null) appDisplayNames[pkg] = displayName
                }
                displayName
            }
            _installedAppCount.value = apps.size
            if (apps.isNotEmpty()) {
                return "Apps(${apps.size})=${apps.take(5).joinToString(",")}"
            }
            return "Apps(0)"
        }
        return MiWearProtocol.bytesToHex(raw.take(24).toByteArray())
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: android.bluetooth.BluetoothDevice): BluetoothSocket {
        // Prefer direct insecure RFCOMM channel 5 (matches Mi Band 9 vela-v5), fallback to standard UUID.
        return runCatching {
            val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            method.invoke(device, 5) as BluetoothSocket
        }.getOrElse {
            device.createInsecureRfcommSocketToServiceRecord(sppUuid)
        }
    }

    private fun nextSeq(): Int {
        val s = txSeq and 0xFF
        txSeq = (txSeq + 1) and 0xFF
        return s
    }

    private val writeLock = Any()

    private fun writeRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            output?.write(bytes)
            output?.flush()
        }
    }

    private val frameQueue = java.util.concurrent.LinkedBlockingQueue<MiWearProtocol.Frame>()
    private var readerThread: Thread? = null

    private fun startReaderLoop(inp: InputStream, onLog: (String) -> Unit) {
        readerThread?.interrupt()
        frameQueue.clear()
        rxBuffer = ByteArray(0)
        readerThread = Thread {
            val tmp = ByteArray(2048)
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val n = inp.read(tmp)
                    if (n < 0) {
                        onLog("SPP RX: remote closed (EOF)")
                        break
                    }
                    if (n > 0) {
                        val chunk = tmp.copyOf(n)
                        val merged = ByteArrayOutputStream()
                        merged.write(rxBuffer)
                        merged.write(chunk)
                        val (frames, tail) = MiWearProtocol.parseFrames(merged.toByteArray())
                        rxBuffer = tail
                        if (frames.isEmpty()) {
                            onLog("SPP RX raw (${n}B): ${MiWearProtocol.bytesToHex(chunk.take(24).toByteArray())}")
                        }
                        for (f in frames) {
                            if (f.type == MiWearProtocol.PKT_DATA && autoAckEnabled) {
                                // Always ACK incoming Data frames immediately to stop band retry floods.
                                runCatching { writeRaw(MiWearProtocol.encodeAck(f.seq)) }
                            } else if (f.type != MiWearProtocol.PKT_ACK) {
                                onLog("SPP RX frame: type=${f.type} seq=${f.seq} len=${f.body.size}")
                            }
                            frameQueue.offer(f)
                        }
                    }
                }
            } catch (e: Exception) {
                if (!Thread.currentThread().isInterrupted) {
                    onLog("SPP RX stopped: ${e.message}")
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun readNextFrame(timeoutMs: Long, onLog: (String) -> Unit): MiWearProtocol.Frame? {
        return frameQueue.poll(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun readNextDataFrame(timeoutMs: Long, onLog: (String) -> Unit): MiWearProtocol.DataPayload? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val frame = readNextFrame(remaining, onLog) ?: return null
            if (frame.type == MiWearProtocol.PKT_ACK) {
                continue
            }
            if (frame.type == MiWearProtocol.PKT_DATA) {
                if (!autoAckEnabled) {
                    writeRaw(MiWearProtocol.encodeAck(frame.seq))
                }
                val data = MiWearProtocol.unpackData(frame.body)
                if (data != null) return data
            } else {
                onLog("SPP: skip frame type=${frame.type} seq=${frame.seq}")
            }
        }
        return null
    }

    fun close() {
        autoAckEnabled = false
        sessionKeys = null
        _authState.value = false
        _statusText.value = "Band Disconnected"
        _batteryPercent.value = null
        _installedAppCount.value = null
        _firmwareVersion.value = null
        readerThread?.interrupt()
        readerThread = null
        frameQueue.clear()
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }
}
