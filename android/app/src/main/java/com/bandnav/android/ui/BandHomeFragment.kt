package com.bandnav.android.ui

import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bandnav.android.BandNavApplication
import com.bandnav.android.R
import com.bandnav.android.databinding.FragmentBandHomeBinding
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.service.MapFrameRenderer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BandHomeFragment : Fragment() {
    private var _binding: FragmentBandHomeBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication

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
        _binding = FragmentBandHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.hudNoRouteSwitch.isChecked = app.preferences.hudWithoutRoute
        setupListeners()
        observeState()
        renderBandPreview()
    }

    private fun setupListeners() {
        binding.connectButton.setOnClickListener {
            val spp = app.sppClient
            val ble = app.bleManager
            val prefs = app.preferences
            if (spp.isAuthenticated) {
                spp.close()
                showStatus("Koneksi SPP dilepas.", isError = false)
                return@setOnClickListener
            }
            if (prefs.macAddress == null || prefs.authKeyHex == null) {
                showStatus("Atur MAC & authKey di tab Pengaturan dulu.", isError = true)
                (activity as? MainActivity)?.openTab(R.id.menu_band)
                return@setOnClickListener
            }
            binding.connectButton.isEnabled = false
            ble.disconnect()
            viewLifecycleOwner.lifecycleScope.launch {
                val report = spp.ensureConnected(prefs) { msg -> ble.logExternal(msg) }
                ble.logExternal(report.details)
                _binding?.connectButton?.isEnabled = true
                showStatus(report.details, isError = !report.authenticated)
            }
        }

        binding.hudNoRouteSwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.hudWithoutRoute = checked
        }

        binding.bandPreviewContainer.setOnClickListener {
            renderBandPreview()
        }

        binding.tilePreview.setOnClickListener {
            (activity as? MainActivity)?.openTab(R.id.menu_navigation)
        }

        binding.installRpkRow.setOnClickListener {
            rpkPicker.launch(arrayOf("*/*"))
        }

        binding.howToConnectRow.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("Cara connect Mi Band 9")
                .setMessage(
                    "1. Pastikan Mi Fitness tidak berjalan di background.\n" +
                        "2. Buka tab Pengaturan, tempel authKey 32-hex lalu Validasi.\n" +
                        "3. Ketuk Scan BLE dan pilih Xiaomi Smart Band 9.\n" +
                        "4. Ketuk Connect di halaman ini, lalu Install / Update Navil RPK."
                )
                .setPositiveButton("Tutup", null)
                .show()
        }
    }

    private fun observeState() {
        val spp = app.sppClient
        val prefs = app.preferences
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        spp.authState,
                        spp.statusText,
                        spp.batteryPercent,
                        spp.installedAppCount,
                        spp.firmwareVersion
                    ) { authenticated, status, battery, apps, firmware ->
                        BandSnapshot(authenticated, status, battery, apps, firmware)
                    }.collect { snap ->
                        renderBandState(snap, prefs.deviceName, prefs.macAddress)
                    }
                }
                launch {
                    app.navigationRepository.state.collect {
                        renderBandPreview()
                    }
                }
            }
        }
    }

    private fun renderBandState(snap: BandSnapshot, savedName: String?, savedMac: String?) {
        val ctx = context ?: return
        binding.deviceNameText.text = savedName ?: "Xiaomi Smart Band 9"
        binding.deviceSubText.text = when {
            snap.authenticated && savedMac != null -> "Terhubung · $savedMac"
            savedMac != null -> "Tersimpan · $savedMac"
            else -> "Perangkat belum diatur"
        }

        val teal = ContextCompat.getColor(ctx, R.color.navil_teal)
        val muted = ContextCompat.getColor(ctx, R.color.navil_muted)
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        val surface = ContextCompat.getColor(ctx, R.color.navil_surface)
        val surfaceMuted = ContextCompat.getColor(ctx, R.color.navil_surface_muted)

        if (snap.authenticated) {
            binding.statusPill.text = "Terhubung"
            binding.statusPill.setTextColor(teal)
            binding.connectButton.text = "Putus"
            binding.connectButton.setBackgroundColor(surfaceMuted)
            binding.connectButton.setTextColor(ink)
        } else {
            binding.statusPill.text = if (snap.status == "Connecting...") "Menghubung..." else "Terputus"
            binding.statusPill.setTextColor(muted)
            binding.connectButton.text = "Connect"
            binding.connectButton.setBackgroundColor(teal)
            binding.connectButton.setTextColor(surface)
        }

        binding.batteryValueText.text = snap.battery?.let { "$it%" } ?: "-"
        binding.appsValueText.text = snap.apps?.toString() ?: "-"
        binding.versionValueText.text = snap.firmware ?: "Navil 0.8.2"
    }

    private fun renderBandPreview() {
        val nav = app.navigationRepository.state.value
        val center = nav.location ?: GeoCoord(-6.9175, 107.6191)
        val heading = nav.headingDegrees
        val speed = nav.speedKmh
        val route = nav.activeRoute
        val step = nav.currentStep

        viewLifecycleOwner.lifecycleScope.launch {
            val frame = withContext(Dispatchers.Default) {
                MapFrameRenderer.render(
                    center = center,
                    headingDegrees = heading,
                    speedKmh = speed,
                    route = route,
                    step = step,
                    jpegQuality = 75
                )
            }
            _binding?.bandPreviewImage?.setImageBitmap(frame.bitmap)
        }
    }

    private fun installSelectedRpk(uri: Uri) {
        val bytes = runCatching {
            requireContext().contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
        if (bytes == null || bytes.isEmpty()) {
            showStatus("Gagal membaca file RPK.", isError = true)
            return
        }
        val ble = app.bleManager
        val spp = app.sppClient
        val prefs = app.preferences
        binding.installRpkRow.isEnabled = false
        binding.installRpkText.text = "Memasang RPK..."
        viewLifecycleOwner.lifecycleScope.launch {
            val conn = spp.ensureConnected(prefs, forceFresh = true) { msg -> ble.logExternal(msg) }
            if (!conn.authenticated) {
                ble.logExternal(conn.details)
                _binding?.let { b ->
                    b.installRpkRow.isEnabled = true
                    b.installRpkText.text = "Install / Update Navil RPK"
                }
                showStatus(conn.details, isError = true)
                return@launch
            }
            val report = spp.installRpk(
                packageId = "com.bandnav.band",
                rpkBytes = bytes,
                onLog = { msg -> ble.logExternal(msg) }
            )
            ble.logExternal(report.details)
            _binding?.let { b ->
                b.installRpkRow.isEnabled = true
                b.installRpkText.text = "Install / Update Navil RPK"
            }
            showStatus(report.details, isError = !report.authenticated)
        }
    }

    private fun showStatus(text: String, isError: Boolean) {
        val b = _binding ?: return
        val ctx = context ?: return
        b.actionStatusText.visibility = View.VISIBLE
        b.actionStatusText.setTextColor(
            ContextCompat.getColor(ctx, if (isError) R.color.navil_danger else R.color.navil_teal)
        )
        b.actionStatusText.text = text
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private data class BandSnapshot(
        val authenticated: Boolean,
        val status: String,
        val battery: Int?,
        val apps: Int?,
        val firmware: String?
    )
}
