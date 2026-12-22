package com.bandnav.android.ui

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bandnav.android.BandNavApplication
import com.bandnav.android.databinding.FragmentBandSetupBinding
import com.bandnav.android.model.BleUiState
import com.bandnav.android.service.MiFitnessKeyStore
import kotlinx.coroutines.launch

class BandSetupFragment : Fragment() {
    private var _binding: FragmentBandSetupBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication
    private var validatedKeyHex: String? = null
    private var validatedMac: String? = null

    private val rpkPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            installSelectedRpk(uri)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBandSetupBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        restoreSavedPairing()
        setupListeners()
        observeBle()
    }

    private fun restoreSavedPairing() {
        val savedKey = app.preferences.authKeyHex
        val savedMac = app.preferences.macAddress
        if (savedKey != null) {
            validatedKeyHex = savedKey
            binding.keyInput.setText(savedKey)
        }
        if (savedMac != null) {
            validatedMac = savedMac
        }
        if (savedKey != null || savedMac != null) {
            val parts = buildList {
                savedMac?.let { add("MAC $it") }
                savedKey?.let { add("Key ${it.take(4)}••••${it.takeLast(4)}") }
            }
            binding.keyStatusText.setTextColor(Color.rgb(22, 130, 62))
            binding.keyStatusText.text = "Saved: ${parts.joinToString(" · ")}"
        }
    }

    private fun setupListeners() {
        binding.parseKeyButton.setOnClickListener {
            val raw = binding.keyInput.text.toString()
            MiFitnessKeyStore.parse(raw)
                .onSuccess { info ->
                    validatedKeyHex = info.keyHex
                    app.preferences.authKeyHex = info.keyHex
                    if (info.macAddress != null) {
                        validatedMac = info.macAddress
                        app.preferences.macAddress = info.macAddress
                    }
                    val macDisplay = validatedMac ?: app.preferences.macAddress
                    val macPart = macDisplay?.let { " · MAC $it" }.orEmpty()
                    binding.keyStatusText.setTextColor(Color.rgb(22, 130, 62))
                    binding.keyStatusText.text =
                        "Saved: ${info.deviceName} · Key ${info.preview}$macPart"
                }
                .onFailure { err ->
                    validatedKeyHex = null
                    binding.keyStatusText.setTextColor(Color.rgb(198, 40, 40))
                    binding.keyStatusText.text = err.message ?: "Invalid key."
                }
        }

        binding.authSppButton.setOnClickListener {
            val parsed = MiFitnessKeyStore.parse(binding.keyInput.text.toString()).getOrNull()
            val keyHex = parsed?.keyHex ?: validatedKeyHex ?: app.preferences.authKeyHex
            val mac = parsed?.macAddress ?: validatedMac ?: app.bleManager.lastConnectedAddress ?: app.preferences.macAddress
            if (keyHex == null) {
                binding.keyStatusText.setTextColor(Color.rgb(198, 40, 40))
                binding.keyStatusText.text = "Paste your 32-hex authKey first."
                return@setOnClickListener
            }
            if (mac == null) {
                binding.keyStatusText.setTextColor(Color.rgb(198, 40, 40))
                binding.keyStatusText.text = "No MAC address yet. Scan and select your Mi Band 9 first."
                return@setOnClickListener
            }
            // Persist locally so subsequent rebuilds/restarts can Auth in 1 tap.
            app.preferences.authKeyHex = keyHex
            app.preferences.macAddress = mac
            validatedKeyHex = keyHex
            validatedMac = mac
            // Capture app-scoped singletons before entering background thread / coroutine
            // so switching tabs never triggers requireActivity() on a detached fragment.
            val ble = app.bleManager
            val spp = app.sppClient
            val prefs = app.preferences

            // Disconnect BLE GATT first so the band accepts SPP RFCOMM cleanly.
            ble.disconnect()
            binding.authSppButton.isEnabled = false
            binding.keyStatusText.setTextColor(Color.rgb(26, 84, 235))
            binding.keyStatusText.text = "Authenticating SPP with $mac..."

            viewLifecycleOwner.lifecycleScope.launch {
                val report = spp.connectAndAuth(
                    macAddress = mac,
                    authKeyHex = keyHex,
                    onLog = { msg -> ble.logExternal(msg) }
                )
                prefs.authKeyHex = keyHex
                prefs.macAddress = mac
                ble.logExternal(report.details)
                _binding?.let { b ->
                    b.authSppButton.isEnabled = true
                    b.keyStatusText.setTextColor(
                        if (report.authenticated) Color.rgb(22, 130, 62) else Color.rgb(198, 40, 40)
                    )
                    b.keyStatusText.text = report.details
                }
            }
        }

        binding.installRpkButton.setOnClickListener { openRpkPicker() }
        binding.summaryInstallRpkButton.setOnClickListener { openRpkPicker() }
        binding.summaryDisconnectButton.setOnClickListener {
            app.sppClient.close()
            app.bleManager.logExternal("SPP released from Settings.")
        }

        binding.scanButton.setOnClickListener {
            if (app.bleManager.state.value.isScanning) {
                app.bleManager.stopScan()
            } else {
                app.bleManager.startScan()
            }
        }

        binding.disconnectButton.setOnClickListener {
            app.bleManager.disconnect()
        }
    }

    private fun openRpkPicker() {
        val prefs = app.preferences
        if (!app.sppClient.isAuthenticated && (prefs.macAddress == null || prefs.authKeyHex == null)) {
            binding.keyStatusText.setTextColor(Color.rgb(198, 40, 40))
            binding.keyStatusText.text = "Run Auth SPP first before installing RPK."
            return
        }
        rpkPicker.launch(arrayOf("*/*"))
    }

    private fun observeBle() {
        app.bleManager.refreshBluetoothState()
        app.bleManager.setFilterXiaomiOnly(true)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    app.bleManager.state.collect { state -> renderBleState(state) }
                }
                launch {
                    app.sppClient.authState.collect { connected ->
                        renderConnectionVisibility(connected)
                    }
                }
            }
        }
    }

    private fun renderConnectionVisibility(connected: Boolean) {
        val b = _binding ?: return
        b.connectedSummaryCard.visibility = if (connected) View.VISIBLE else View.GONE
        b.pairingKeyCard.visibility = if (connected) View.GONE else View.VISIBLE
        b.bleScannerCard.visibility = if (connected) View.GONE else View.VISIBLE
        if (connected) {
            val name = app.preferences.deviceName ?: "Xiaomi Smart Band 9"
            val mac = app.preferences.macAddress.orEmpty()
            b.connectedSummaryTitle.text = "Connected · $name"
            b.connectedSummarySub.text = if (mac.isNotEmpty()) mac else "Active SPP session"
        }
    }

    private fun renderBleState(state: BleUiState) {
        val btLabel = if (state.bluetoothEnabled) "ON" else "OFF"
        binding.bleStatusText.text = "BT: $btLabel · Status: ${state.status}"
        binding.scanButton.text = if (state.isScanning) "Stop Scan" else "Scan Mi Band 9"
        binding.disconnectButton.visibility =
            if (state.connectedDeviceName != null) View.VISIBLE else View.GONE
        binding.deviceCountText.text =
            "Showing ${state.discoveredDevices.size} / ${state.totalDiscoveredCount} devices"

        binding.servicesText.text = if (state.discoveredServices.isNotEmpty()) {
            "Services: ${state.discoveredServices.joinToString(", ")}"
        } else {
            ""
        }

        binding.deviceContainer.removeAllViews()
        state.discoveredDevices.forEach { device ->
            val tag = if (device.isLikelyXiaomi) "[Xiaomi] " else ""
            val btn = Button(requireContext()).apply {
                isAllCaps = false
                text = "$tag${device.name} (${device.rssi} dBm)\n${device.address}"
                setOnClickListener {
                    validatedMac = device.address
                    app.preferences.macAddress = device.address
                    app.preferences.deviceName = device.name
                    app.bleManager.connect(device.address)
                }
            }
            binding.deviceContainer.addView(btn)
        }
    }

    private fun installSelectedRpk(uri: Uri) {
        val bytes = runCatching {
            requireContext().contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            binding.keyStatusText.setTextColor(Color.rgb(198, 40, 40))
            binding.keyStatusText.text = "Failed to read RPK file."
            return
        }
        val ble = app.bleManager
        val spp = app.sppClient
        val prefs = app.preferences
        binding.installRpkButton.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            // Always open a fresh SPP session before RPK upload because BluetoothSocket.isConnected
            // can stay true after the band closes an idle channel ("Broken pipe").
            val conn = spp.ensureConnected(prefs, forceFresh = true) { msg -> ble.logExternal(msg) }
            if (!conn.authenticated) {
                ble.logExternal(conn.details)
                _binding?.let { b ->
                    b.installRpkButton.isEnabled = true
                    b.keyStatusText.setTextColor(Color.rgb(198, 40, 40))
                    b.keyStatusText.text = conn.details
                }
                return@launch
            }
            val report = spp.installRpk(
                packageId = "com.bandnav.band",
                rpkBytes = bytes,
                onLog = { msg -> ble.logExternal(msg) }
            )
            ble.logExternal(report.details)
            _binding?.let { b ->
                b.installRpkButton.isEnabled = true
                b.keyStatusText.setTextColor(
                    if (report.authenticated) Color.rgb(22, 130, 62) else Color.rgb(198, 40, 40)
                )
                b.keyStatusText.text = report.details
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
