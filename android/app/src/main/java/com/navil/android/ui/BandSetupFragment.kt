package com.navil.android.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navil.android.BandNavApplication
import com.navil.android.R
import com.navil.android.databinding.FragmentBandSetupBinding
import com.navil.android.model.BleUiState
import com.navil.android.service.MiFitnessKeyStore
import kotlinx.coroutines.launch

class BandSetupFragment : Fragment() {
    private var _binding: FragmentBandSetupBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication
    private var validatedKeyHex: String? = null
    private var validatedMac: String? = null
    private var lastDeviceKey: List<Triple<String, String, Int>> = emptyList()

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
        binding.darkModeSwitch.isChecked = app.preferences.darkMode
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
            binding.authKeyVerifiedBadge.visibility = if (savedKey != null) View.VISIBLE else View.GONE
            binding.keyStatusText.setTextColor(
                ContextCompat.getColor(requireContext(), if (savedKey != null) R.color.navil_success else R.color.navil_primary)
            )
            binding.keyStatusText.text = "Saved: ${parts.joinToString(" · ")}"
        } else {
            binding.authKeyVerifiedBadge.visibility = View.GONE
        }
    }

    private fun setupListeners() {
        binding.darkModeSwitch.setOnCheckedChangeListener { _, checked ->
            if (app.preferences.darkMode != checked) {
                app.preferences.darkMode = checked
                app.preferences.applyAppTheme()
            }
        }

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
                    binding.authKeyVerifiedBadge.visibility = View.VISIBLE
                    binding.keyStatusText.setTextColor(ContextCompat.getColor(requireContext(), R.color.navil_success))
                    binding.keyStatusText.text =
                        "Saved: ${info.deviceName} · Key ${info.preview}$macPart"
                }
                .onFailure { err ->
                    validatedKeyHex = null
                    binding.authKeyVerifiedBadge.visibility = View.GONE
                    binding.keyStatusText.setTextColor(ContextCompat.getColor(requireContext(), R.color.navil_danger_text))
                    binding.keyStatusText.text = err.message ?: "Invalid key."
                }
        }

        binding.authSppButton.setOnClickListener {
            val parsed = MiFitnessKeyStore.parse(binding.keyInput.text.toString()).getOrNull()
            val keyHex = parsed?.keyHex ?: validatedKeyHex ?: app.preferences.authKeyHex
            val mac = parsed?.macAddress ?: validatedMac ?: app.bleManager.lastConnectedAddress ?: app.preferences.macAddress
            if (keyHex == null) {
                binding.keyStatusText.setTextColor(ContextCompat.getColor(requireContext(), R.color.navil_danger_text))
                binding.keyStatusText.text = "Paste your 32-hex authKey first."
                return@setOnClickListener
            }
            if (mac == null) {
                binding.keyStatusText.setTextColor(ContextCompat.getColor(requireContext(), R.color.navil_danger_text))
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
            binding.keyStatusText.setTextColor(ContextCompat.getColor(requireContext(), R.color.navil_primary))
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
                    b.authKeyVerifiedBadge.visibility = if (report.authenticated) View.VISIBLE else View.GONE
                    val colorRes = if (report.authenticated) R.color.navil_success else R.color.navil_danger_text
                    b.keyStatusText.setTextColor(ContextCompat.getColor(requireContext(), colorRes))
                    b.keyStatusText.text = report.details
                }
            }
        }

        binding.diagnosticsToggle.setOnClickListener {
            val showing = binding.diagnosticsContainer.visibility == View.VISIBLE
            binding.diagnosticsContainer.visibility = if (showing) View.GONE else View.VISIBLE
            binding.diagnosticsToggle.text = if (showing) "Show diagnostics" else "Hide diagnostics"
        }

        binding.installRpkButton.setOnClickListener { installBundledRpk() }
        binding.summaryInstallRpkButton.setOnClickListener { installBundledRpk() }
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

        val deviceKey = state.discoveredDevices.map { Triple(it.address, it.name, it.rssi) }
        if (deviceKey != lastDeviceKey) {
            lastDeviceKey = deviceKey
            val ctx = context ?: return
            binding.deviceContainer.removeAllViews()
            state.discoveredDevices.forEach { device ->
                val tag = if (device.isLikelyXiaomi) "[Xiaomi] " else ""
                val btn = Button(ctx).apply {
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
    }

    private fun installBundledRpk() {
        val currentApp = app
        binding.installRpkButton.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch {
            val report = currentApp.installBundledRpkWithLog()
            val ctx = context ?: return@launch
            _binding?.let { b ->
                b.installRpkButton.isEnabled = true
                val colorRes = if (report.authenticated) R.color.navil_success else R.color.navil_danger_text
                b.keyStatusText.setTextColor(ContextCompat.getColor(ctx, colorRes))
                b.keyStatusText.text = report.details
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        lastDeviceKey = emptyList()
        _binding = null
    }
}
