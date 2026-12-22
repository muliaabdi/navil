package com.bandnav.android.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import com.bandnav.android.model.BandDevice
import com.bandnav.android.model.BleUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MiBandBleManager(context: Context) {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _state = MutableStateFlow(BleUiState())
    val state: StateFlow<BleUiState> = _state.asStateFlow()

    private val deviceMap = LinkedHashMap<String, BluetoothDevice>()
    private val discoveredMap = LinkedHashMap<String, BandDevice>()
    private var activeGatt: BluetoothGatt? = null
    var lastConnectedAddress: String? = null
        private set

    private val xiaomiUuidPrefixes = listOf("0000fe95", "0000fee0", "0000fee1")
    private val xiaomiManufacturerIds = setOf(0x038F, 0x0157) // Xiaomi Inc., Huami

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val address = device.address ?: return
            val record = result.scanRecord
            val name = record?.deviceName ?: device.name ?: "Unknown Device"
            val uuids = record?.serviceUuids.orEmpty().map { it.uuid.toString().lowercase() }
            val serviceDataUuids = record?.serviceData?.keys.orEmpty().map { it.uuid.toString().lowercase() }
            val hasXiaomiUuid = (uuids + serviceDataUuids).any { uuid ->
                xiaomiUuidPrefixes.any { uuid.startsWith(it) }
            }
            val mfgData = record?.manufacturerSpecificData
            val hasXiaomiMfg = mfgData != null && xiaomiManufacturerIds.any { mfgData.get(it) != null }
            val nameMatch = name.contains("xiaomi", true) ||
                name.contains("mi band", true) ||
                name.contains("smart band", true) ||
                name.contains("band 9", true) ||
                name.contains("redmi", true)

            deviceMap[address] = device
            discoveredMap[address] = BandDevice(
                address = address,
                name = name,
                rssi = result.rssi,
                isLikelyXiaomi = hasXiaomiUuid || hasXiaomiMfg || nameMatch
            )

            publishDevices()
        }

        override fun onScanFailed(errorCode: Int) {
            _state.update { it.copy(isScanning = false, status = "Scan gagal ($errorCode)") }
            appendLog("Scan BLE gagal, kode=$errorCode")
        }
    }

    fun setFilterXiaomiOnly(enabled: Boolean) {
        _state.update { it.copy(filterXiaomiOnly = enabled) }
        publishDevices()
    }

    private fun publishDevices() {
        val onlyXiaomi = _state.value.filterXiaomiOnly
        val filtered = discoveredMap.values
            .filter { !onlyXiaomi || it.isLikelyXiaomi }
            .sortedWith(
                compareByDescending<BandDevice> { it.isLikelyXiaomi }
                    .thenByDescending { it.rssi }
            )
        _state.update {
            it.copy(
                totalDiscoveredCount = discoveredMap.size,
                discoveredDevices = filtered
            )
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val label = gatt.device?.name ?: gatt.device?.address ?: "Xiaomi Band"
                _state.update { it.copy(status = "Connected", connectedDeviceName = label) }
                appendLog("Terhubung ke $label. Discovering GATT services...")
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                activeGatt = null
                _state.update {
                    it.copy(status = "Disconnected", connectedDeviceName = null)
                }
                appendLog("Terputus dari band (status=$status).")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                appendLog("Discover services gagal (status=$status)")
                return
            }
            val serviceUuids = gatt.services.map { it.uuid.toString() }
            _state.update { it.copy(discoveredServices = serviceUuids) }
            appendLog("Ditemukan ${serviceUuids.size} GATT services.")
            gatt.services.forEach { svc ->
                val chars = svc.characteristics.joinToString(", ") { it.uuid.toString().take(8) }
                appendLog("Svc ${svc.uuid.toString().take(8)} -> [$chars]")
            }
        }
    }

    fun refreshBluetoothState() {
        val enabled = adapter?.isEnabled == true
        _state.update { it.copy(bluetoothEnabled = enabled) }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        val bt = adapter
        if (bt == null || !bt.isEnabled) {
            _state.update { it.copy(bluetoothEnabled = false, status = "Bluetooth nonaktif") }
            appendLog("Bluetooth belum aktif.")
            return
        }
        val scanner = bt.bluetoothLeScanner ?: run {
            appendLog("BLE scanner tidak tersedia.")
            return
        }
        discoveredMap.clear()
        deviceMap.clear()
        _state.update {
            it.copy(
                bluetoothEnabled = true,
                isScanning = true,
                totalDiscoveredCount = 0,
                status = "Scanning...",
                discoveredDevices = emptyList()
            )
        }
        scanner.startScan(scanCallback)
        appendLog("Scan BLE dimulai...")
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        _state.update {
            it.copy(
                isScanning = false,
                status = if (activeGatt == null) "Disconnected" else it.status
            )
        }
        appendLog("Scan BLE dihentikan.")
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        val device = deviceMap[address] ?: return
        stopScan()
        activeGatt?.close()
        lastConnectedAddress = address
        _state.update { it.copy(status = "Connecting...") }
        appendLog("Menghubungkan ke ${device.name ?: address}...")
        activeGatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        activeGatt?.disconnect()
        activeGatt?.close()
        activeGatt = null
        _state.update { it.copy(status = "Disconnected", connectedDeviceName = null) }
        appendLog("Koneksi diputus.")
    }

    /**
     * Phase 2 seam: stream rendered 192x490 JPEG bytes over Xiaomi Protobuf / Vela Interconnect.
     */
    fun sendFramePreview(jpegBytes: ByteArray) {
        if (activeGatt == null) {
            appendLog("Frame siap (${jpegBytes.size} bytes) — belum ada band terkoneksi.")
            return
        }
        appendLog("Frame siap (${jpegBytes.size} bytes). Kirim ke Mi Band 9 via Protobuf/Interconnect (Phase 2).")
    }

    fun logExternal(message: String) {
        appendLog(message)
    }

    private fun appendLog(message: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$ts] $message"
        android.util.Log.d("NavilSPP", message)
        _state.update { current ->
            val updated = (listOf(line) + current.logs).take(40)
            current.copy(logs = updated)
        }
    }
}
