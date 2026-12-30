package com.navil.android.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import com.navil.android.BandConstants
import android.os.Build
import com.navil.android.protocol.MiWearProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import org.json.JSONObject

/**
 * Facade for Xiaomi Smart Band 9 Classic Bluetooth SPP (RFCOMM channel 5).
 * Delegates socket I/O, RPK management, and navigation streaming to focused helpers.
 */
class MiBandSppClient(context: Context) {
    private val assets = context.applicationContext.assets
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager?.adapter

    private val transport = MiBandSppTransport()
    private val installer = MiBandRpkInstaller(transport, ::sendEncryptedProbe)
    private val streamer = MiBandNavStreamer(transport)

    sealed class BandProtocolEvent {
        data class Command(val action: String) : BandProtocolEvent()
        data class Hello(val width: Int, val height: Int, val version: String = "") : BandProtocolEvent()
        data class Visibility(val visible: Boolean) : BandProtocolEvent()
        data class FrameAck(val frameId: Int, val ok: Boolean, val missing: List<Int> = emptyList()) : BandProtocolEvent()
        data class Pan(val dx: Int, val dy: Int) : BandProtocolEvent()
        object Recenter : BandProtocolEvent()
    }

    @Volatile var onBandCommand: ((String) -> Unit)? = null
    @Volatile var onBandEvent: ((BandProtocolEvent) -> Unit)? = null
    @Volatile var bandVisible: Boolean = true
        private set
    @Volatile var bandScreenWidth: Int = 192
        private set
    @Volatile var bandScreenHeight: Int = 490
        private set

    init {
        transport.onIncomingData = { payload ->
            val keys = sessionKeys
            if (keys != null && payload.opcode == MiWearProtocol.OP_ENCRYPTED) {
                runCatching {
                    val decoded = MiWearProtocol.aes128Ctr(keys.decKey, payload.payload)
                    when (val event = parseBandProtocolEvent(decoded)) {
                        is BandProtocolEvent.Command -> {
                            onBandCommand?.invoke(event.action)
                            onBandEvent?.invoke(event)
                        }
                        is BandProtocolEvent.Hello -> {
                            bandScreenWidth = event.width
                            bandScreenHeight = event.height
                            onBandEvent?.invoke(event)
                        }
                        is BandProtocolEvent.Visibility -> {
                            bandVisible = event.visible
                            onBandEvent?.invoke(event)
                        }
                        is BandProtocolEvent.FrameAck -> onBandEvent?.invoke(event)
                        is BandProtocolEvent.Pan -> onBandEvent?.invoke(event)
                        is BandProtocolEvent.Recenter -> onBandEvent?.invoke(event)
                        null -> Unit
                    }
                }.onFailure { err ->
                    runCatching { android.util.Log.w("NavilSPP", "Failed to decode incoming band command: ${err.message}") }
                }
            }
        }
    }

    @Volatile private var sessionKeys: MiWearProtocol.SessionKeys? = null
    private val appFingerprints = ConcurrentHashMap<String, ByteArray>()
    private val appDisplayNames = ConcurrentHashMap<String, String>()
    private val connectMutex = Mutex()
    private val streamMutex = Mutex()
    private val frameMutex = Mutex()
    private val installDepth = AtomicInteger(0)

    private val _authState = MutableStateFlow(false)
    val authState: StateFlow<Boolean> = _authState

    private val _statusText = MutableStateFlow("Band Disconnected")
    val statusText: StateFlow<String> = _statusText

    private val _batteryPercent = MutableStateFlow<Int?>(null)
    val batteryPercent: StateFlow<Int?> = _batteryPercent

    private val _installedAppCount = MutableStateFlow<Int?>(null)
    val installedAppCount: StateFlow<Int?> = _installedAppCount

    private val _firmwareVersion = MutableStateFlow<String?>(null)
    val firmwareVersion: StateFlow<String?> = _firmwareVersion

    private val _isNavilRpkInstalled = MutableStateFlow<Boolean?>(null)
    val isNavilRpkInstalled: StateFlow<Boolean?> = _isNavilRpkInstalled

    val bundledRpkVersion: RpkVersionInfo? by lazy { readBundledRpkVersion() }

    data class RpkVersionInfo(
        val versionName: String,
        val versionCode: Int
    )

    val isAuthenticated: Boolean
        get() = sessionKeys != null && transport.isConnected

    val isInstallingRpk: Boolean
        get() = installDepth.get() > 0

    data class AuthReport(
        val authenticated: Boolean,
        val details: String
    )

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
            delay(350)
        }
        val mac = prefs.macAddress ?: return@withLock AuthReport(false, "No saved MAC address.")
        val key = prefs.authKeyHex ?: return@withLock AuthReport(false, "No saved authKey.")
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

    suspend fun sendNavVector(
        packageName: String = BandConstants.BAND_PACKAGE,
        speedKmh: Int,
        distance: String,
        street: String,
        maneuver: String,
        vibrate: Boolean = false,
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
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated, or fingerprint for $packageName is not available yet.")
        streamMutex.withLock {
            streamer.sendVector(
                keys = keys,
                packageName = packageName,
                fingerprint = fp,
                speedKmh = speedKmh,
                distance = distance,
                street = street,
                maneuver = maneuver,
                vibrate = vibrate,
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
                gpsOk = gpsOk,
                onLog = onLog
            )
        }
    }

    suspend fun sendCallAlert(
        packageName: String = BandConstants.BAND_PACKAGE,
        state: String,
        caller: String,
        app: String,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated.")
        streamMutex.withLock {
            streamer.sendCallAlert(keys, packageName, fp, state, caller, app, onLog)
        }
    }

    suspend fun sendNavFrame(
        packageName: String = BandConstants.BAND_PACKAGE,
        jpegBytes: ByteArray,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated, or fingerprint for $packageName is not available yet.")
        // Bump generation before acquiring frameMutex so an in-flight frame/retransmit aborts immediately.
        val gen = streamer.nextFrameGeneration()
        frameMutex.withLock {
            streamer.sendFrame(keys, packageName, fp, jpegBytes, gen, onLog)
        }
    }

    suspend fun retransmitFrameChunks(
        packageName: String = BandConstants.BAND_PACKAGE,
        frameId: Int,
        missingIndices: List<Int>,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated.")
        frameMutex.withLock {
            streamer.retransmitChunks(keys, packageName, fp, frameId, missingIndices, onLog)
        }
    }

    suspend fun sendNavIdle(
        packageName: String = BandConstants.BAND_PACKAGE,
        phoneBat: Int = -1,
        gpsOk: Boolean = false,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated.")
        streamMutex.withLock {
            streamer.sendIdle(keys, packageName, fp, phoneBat, gpsOk, onLog)
        }
    }

    suspend fun launchBandApp(
        packageName: String = BandConstants.BAND_PACKAGE,
        uri: String = "/pages/index",
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated, or fingerprint for $packageName is not available yet.")
        streamMutex.withLock {
            streamer.launchApp(keys, packageName, fp, uri, onLog)
        }
    }

    suspend fun fetchInstalledRpks(onLog: (String) -> Unit): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        if (!isAuthenticated) return@withContext emptyList()
        sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
        appFingerprints.keys.sorted().map { pkg -> pkg to (appDisplayNames[pkg] ?: pkg) }
    }

    suspend fun uninstallRpk(
        packageName: String,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val (keys, fp) = requireSessionAndFingerprint(packageName, onLog)
            ?: return@withContext AuthReport(false, "Not authenticated, or fingerprint for $packageName not found.")
        installer.uninstall(
            keys = keys,
            packageName = packageName,
            fingerprint = fp,
            onRemoved = {
                appFingerprints.remove(packageName)
                appDisplayNames.remove(packageName)
                if (packageName == BandConstants.BAND_PACKAGE) {
                    _isNavilRpkInstalled.value = false
                }
            },
            onLog = onLog
        )
    }

    suspend fun installRpk(
        packageId: String,
        rpkBytes: ByteArray,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        val keys = sessionKeys ?: return@withContext AuthReport(false, "SPP not authenticated.")
        installDepth.incrementAndGet()
        try {
            installer.install(
                keys = keys,
                packageId = packageId,
                rpkBytes = rpkBytes,
                getFingerprint = { appFingerprints[packageId] },
                onOldRemoved = {
                    appFingerprints.remove(packageId)
                    appDisplayNames.remove(packageId)
                },
                onLog = onLog
            )
        } finally {
            installDepth.decrementAndGet()
        }
    }

    /** Installs the band app shipped in the APK assets. */
    suspend fun installBundledRpk(prefs: BandPreferences, onLog: (String) -> Unit): AuthReport {
        val bytes = withContext(Dispatchers.IO) {
            runCatching { assets.open(BandConstants.RPK_ASSET).use { it.readBytes() } }.getOrNull()
        }
        if (bytes == null || bytes.isEmpty()) return AuthReport(false, "Bundled RPK not found.")
        val report = installRpkWithRetry(prefs, BandConstants.BAND_PACKAGE, bytes, onLog = onLog)
        if (report.authenticated) {
            bundledRpkVersion?.let { v ->
                prefs.installedRpkVersionCode = v.versionCode
                prefs.installedRpkVersionName = v.versionName
            }
            _isNavilRpkInstalled.value = true
        }
        return report
    }

    /** Installs the watchface shipped in the APK assets. */
    suspend fun installBundledWatchface(prefs: BandPreferences, onLog: (String) -> Unit): AuthReport =
        withContext(Dispatchers.IO) {
            val face = runCatching { assets.open(BandConstants.WATCHFACE_ASSET).use { it.readBytes() } }.getOrNull()
            if (face == null || face.isEmpty()) return@withContext AuthReport(false, "Bundled watchface not found.")
            installDepth.incrementAndGet()
            try {
                val conn = ensureConnected(prefs, forceFresh = true, onLog = onLog)
                val keys = sessionKeys
                if (!conn.authenticated || keys == null) return@withContext conn
                installer.installWatchface(keys, BandConstants.WATCHFACE_ID, face, onLog)
            } finally {
                installDepth.decrementAndGet()
            }
        }

    /**
     * Guards the entire reconnect + upload sequence under [isInstallingRpk] so the background
     * HUD/map loop cannot interrupt the socket, and retries once on transient band/SPP errors.
     */
    suspend fun installRpkWithRetry(
        prefs: BandPreferences,
        packageId: String,
        rpkBytes: ByteArray,
        maxAttempts: Int = 2,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        installDepth.incrementAndGet()
        try {
            var lastReport = AuthReport(false, "RPK install failed.")
            for (attempt in 1..maxAttempts.coerceAtLeast(1)) {
                if (attempt > 1) {
                    onLog("RPK: retrying ($attempt/$maxAttempts)...")
                    delay(900)
                }
                val conn = ensureConnected(prefs, forceFresh = true, onLog = onLog)
                if (!conn.authenticated) {
                    lastReport = conn
                    continue
                }
                val keys = sessionKeys
                if (keys == null) {
                    lastReport = AuthReport(false, "SPP session missing after auth.")
                    continue
                }
                lastReport = installer.install(
                    keys = keys,
                    packageId = packageId,
                    rpkBytes = rpkBytes,
                    getFingerprint = { appFingerprints[packageId] },
                    onOldRemoved = {
                        appFingerprints.remove(packageId)
                        appDisplayNames.remove(packageId)
                    },
                    onLog = onLog
                )
                if (lastReport.authenticated) return@withContext lastReport
            }
            lastReport
        } finally {
            installDepth.decrementAndGet()
        }
    }

    fun close() {
        sessionKeys = null
        _authState.value = false
        _statusText.value = "Band Disconnected"
        _batteryPercent.value = null
        _installedAppCount.value = null
        _firmwareVersion.value = null
        _isNavilRpkInstalled.value = null
        transport.close()
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndAuthInternal(
        macAddress: String,
        authKeyHex: String,
        onLog: (String) -> Unit
    ): AuthReport = withContext(Dispatchers.IO) {
        close()
        delay(250)
        val bt = adapter ?: return@withContext AuthReport(false, "Bluetooth adapter not available.")
        if (!bt.isEnabled) return@withContext AuthReport(false, "Bluetooth is off.")

        val authKey = runCatching { MiWearProtocol.hexToBytes(authKeyHex) }.getOrNull()
        if (authKey == null || authKey.size != 16) {
            return@withContext AuthReport(false, "authKey must be 16 bytes (32 hex).")
        }

        val device = runCatching { bt.getRemoteDevice(macAddress.uppercase()) }.getOrNull()
            ?: return@withContext AuthReport(false, "Invalid MAC: $macAddress")

        onLog("SPP: connecting to $macAddress (ch 5)...")
        try {
            transport.open(bt, device, onLog)
        } catch (e: Exception) {
            return@withContext AuthReport(false, "SPP connect failed: ${e.message}")
        }

        try {
            onLog("SPP: sending SessionConfig...")
            transport.writeRaw(MiWearProtocol.SESSION_CONFIG_FRAME)
            val cfgResp = transport.readNextFrame(timeoutMs = 5_000)
                ?: return@withContext AuthReport(false, "No SessionConfig reply from the band.")
            onLog("SPP: SessionConfig OK (type=${cfgResp.type}, seq=${cfgResp.seq}, len=${cfgResp.body.size})")

            // Auth Step 1 MUST use seq = 0 per vela-v5 SPP sequence.
            val phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val step1Frame = MiWearProtocol.encodeDataFrame(
                seq = 0,
                channel = MiWearProtocol.CH_PB,
                opcode = MiWearProtocol.OP_PLAIN,
                payload = MiWearProtocol.buildAuthStep1(phoneNonce)
            )
            onLog("SPP: sending Auth Step 1 (seq=0, ${step1Frame.size}B)...")
            transport.writeRaw(step1Frame)

            val watchResp = transport.readNextDataFrame(timeoutMs = 10_000, onLog = onLog)
                ?: return@withContext AuthReport(false, "No WatchNonce reply.")
            val cmd1 = MiWearProtocol.parsePb(watchResp.payload)
            val auth1 = cmd1.firstBytes(3)?.let { MiWearProtocol.parsePb(it) }
            val watchNonceMsg = auth1?.firstBytes(31)?.let { MiWearProtocol.parsePb(it) }
            val watchNonce = watchNonceMsg?.firstBytes(1)
            val watchHmac = watchNonceMsg?.firstBytes(2)

            if (watchNonce == null || watchHmac == null) {
                return@withContext AuthReport(false, "Empty WatchNonce.")
            }

            val keys = MiWearProtocol.deriveSessionKeys(authKey, phoneNonce, watchNonce)
            if (!MiWearProtocol.verifyWatchHmac(keys.decKey, watchNonce, phoneNonce, watchHmac)) {
                return@withContext AuthReport(false, "Watch HMAC mismatch, check the encryptKey/authKey.")
            }
            onLog("SPP: Watch HMAC VALID! Sending Auth Step 2 (seq=1)...")

            val step2Frame = MiWearProtocol.encodeDataFrame(
                seq = 1,
                channel = MiWearProtocol.CH_PB,
                opcode = MiWearProtocol.OP_PLAIN,
                payload = MiWearProtocol.buildAuthStep2(
                    keys = keys,
                    phoneNonce = phoneNonce,
                    watchNonce = watchNonce,
                    phoneModel = Build.MODEL ?: "Android",
                    region = "ID"
                )
            )
            transport.writeRaw(step2Frame)

            val confirmResp = transport.readNextDataFrame(timeoutMs = 10_000, onLog = onLog)
                ?: return@withContext AuthReport(false, "No Auth Confirm reply.")
            if (confirmResp.opcode == MiWearProtocol.OP_PLAIN) {
                val confirmCmd = MiWearProtocol.parsePb(confirmResp.payload)
                val confirmType = confirmCmd.firstVarint(1)?.toInt()
                if (confirmType != null && confirmType != 1) {
                    return@withContext AuthReport(
                        false,
                        "Unexpected Auth Confirm reply (type=$confirmType)."
                    )
                }
            }

            sessionKeys = keys
            transport.autoAckEnabled = true
            _authState.value = true
            _statusText.value = "Mi Band 9 Connected"
            onLog("SPP: AUTH OK! (resp len=${confirmResp.payload.size})")

            val batSummary = sendEncryptedProbe(type = 2, subtype = 1, label = "Battery", onLog = onLog)
            val infoSummary = sendEncryptedProbe(type = 2, subtype = 2, label = "DeviceInfo", onLog = onLog)
            val rpkSummary = sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)

            AuthReport(true, "AUTH OK | $batSummary | $infoSummary | $rpkSummary")
        } catch (e: Exception) {
            AuthReport(false, "Auth error: ${e.message}")
        }
    }

    private fun requireSessionAndFingerprint(
        packageName: String,
        onLog: (String) -> Unit
    ): Pair<MiWearProtocol.SessionKeys, ByteArray>? {
        val keys = sessionKeys ?: return null
        var fp = appFingerprints[packageName]
        if (fp == null) {
            sendEncryptedProbe(type = 20, subtype = 0, label = "RpkList", onLog = onLog)
            fp = appFingerprints[packageName]
        }
        return fp?.let { keys to it }
    }

    private fun sendEncryptedProbe(
        type: Int,
        subtype: Int,
        label: String,
        onLog: (String) -> Unit
    ): String {
        val keys = sessionKeys ?: return "$label=no-keys"
        transport.sendEncrypted(keys, MiWearProtocol.buildCommand(type = type, subtype = subtype))
        return transport.awaitCommand(keys, timeoutMs = 3_500, onLog = onLog) { cmd, decoded ->
            val respType = cmd.firstVarint(1)?.toInt() ?: -1
            val respSub = cmd.firstVarint(2)?.toInt() ?: -1
            if (respType == type && respSub == subtype) {
                val summary = formatDecodedProbe(type, subtype, cmd, decoded)
                onLog("SPP $label ($respType/$respSub, ${decoded.size}B): $summary")
                summary
            } else {
                null
            }
        } ?: "$label=timeout"
    }

    private fun formatDecodedProbe(
        type: Int,
        subtype: Int,
        cmd: MiWearProtocol.PbMessage,
        raw: ByteArray
    ): String {
        if (type == 2 && subtype == 1) {
            val sys = cmd.firstBytes(4)?.let { MiWearProtocol.parsePb(it) }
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
            if (fw != null) _firmwareVersion.value = fw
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
            _isNavilRpkInstalled.value = appFingerprints.containsKey(BandConstants.BAND_PACKAGE)
            if (apps.isNotEmpty()) {
                return "Apps(${apps.size})=${apps.take(5).joinToString(",")}"
            }
            return "Apps(0)"
        }
        return MiWearProtocol.bytesToHex(raw.take(24).toByteArray())
    }

    private fun readBundledRpkVersion(): RpkVersionInfo? = runCatching {
        assets.open(BandConstants.RPK_ASSET).use { input ->
            ZipInputStream(input).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (entry.name == "manifest.json" || entry.name.endsWith("/manifest.json")) {
                        val text = zip.readBytes().toString(Charsets.UTF_8)
                        return@runCatching parseRpkManifestVersion(text)
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
                null
            }
        }
    }.getOrNull()

    internal companion object {
        private val CMD_ACTION_REGEX = Regex("\"action\"\\s*:\\s*\"([a-z_]+)\"")

        fun parseRpkManifestVersion(manifestJson: String): RpkVersionInfo? = runCatching {
            val obj = JSONObject(manifestJson)
            val name = obj.optString("versionName", "").trim()
            val code = obj.optInt("versionCode", 0)
            if (name.isEmpty() || code <= 0) null else RpkVersionInfo(name, code)
        }.getOrNull()

        fun extractBandCommandAction(decodedBytes: ByteArray): String? {
            return (parseBandProtocolEvent(decodedBytes) as? BandProtocolEvent.Command)?.action
        }

        fun parseBandProtocolEvent(decodedBytes: ByteArray): BandProtocolEvent? {
            val text = decodedBytes.toString(Charsets.UTF_8)
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            val jsonStr = text.substring(start, end + 1)
            val obj = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null
            return when (obj.optString("type", obj.optString("t", ""))) {
                "cmd" -> {
                    val action = obj.optString("action", "").trim()
                    if (action.matches(Regex("[a-z_]+"))) BandProtocolEvent.Command(action) else null
                }
                "hi" -> {
                    val w = obj.optInt("w", 0).coerceIn(120, 600)
                    val h = obj.optInt("h", 0).coerceIn(120, 800)
                    if (obj.has("w") && obj.has("h") && obj.optInt("w", 0) > 0 && obj.optInt("h", 0) > 0) {
                        BandProtocolEvent.Hello(w, h, obj.optString("ver", "").trim())
                    } else {
                        null
                    }
                }
                "vis" -> {
                    if (obj.has("on")) BandProtocolEvent.Visibility(obj.optBoolean("on", true)) else null
                }
                "ack" -> {
                    if (!obj.has("id")) return null
                    val id = obj.optInt("id", -1)
                    if (id < 0) return null
                    val ok = obj.optBoolean("ok", true)
                    val missArr = obj.optJSONArray("miss")
                    val missing = buildList {
                        if (missArr != null) {
                            for (i in 0 until missArr.length()) {
                                val idx = missArr.optInt(i, -1)
                                if (idx >= 0) add(idx)
                            }
                        }
                    }
                    BandProtocolEvent.FrameAck(id, ok, missing)
                }
                "pan" -> {
                    if (!obj.has("dx") && !obj.has("dy")) return null
                    val dx = obj.optInt("dx", 0).coerceIn(-240, 240)
                    val dy = obj.optInt("dy", 0).coerceIn(-240, 240)
                    BandProtocolEvent.Pan(dx, dy)
                }
                "recenter" -> BandProtocolEvent.Recenter
                else -> null
            }
        }
    }
}
