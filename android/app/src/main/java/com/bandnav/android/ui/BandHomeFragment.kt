package com.bandnav.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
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
import com.bandnav.android.model.TurnManeuver
import com.bandnav.android.service.BandPreferences
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        updateOrientationPills(app.preferences.bandOrientation)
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

        binding.orientPortraitPill.setOnClickListener {
            setBandOrientation(BandPreferences.ORIENTATION_PORTRAIT)
        }

        binding.orientLandscapePill.setOnClickListener {
            setBandOrientation(BandPreferences.ORIENTATION_LANDSCAPE)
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

    private fun setBandOrientation(orientation: String) {
        app.preferences.bandOrientation = orientation
        updateOrientationPills(orientation)
        renderBandPreview()

        val spp = app.sppClient
        val ble = app.bleManager
        if (spp.isAuthenticated) {
            val nav = app.navigationRepository.state.value
            val step = nav.currentStep
            viewLifecycleOwner.lifecycleScope.launch {
                spp.sendNavVector(
                    speedKmh = nav.speedKmh,
                    distance = step?.formattedDistance() ?: "-- m",
                    street = step?.streetName ?: "Menunggu HP...",
                    maneuver = step?.maneuver?.name ?: TurnManeuver.STRAIGHT.name,
                    points = emptyList(),
                    vibrate = false,
                    orientation = orientation,
                    onLog = { msg -> ble.logExternal(msg) }
                )
            }
        }
    }

    private fun updateOrientationPills(orientation: String) {
        val ctx = context ?: return
        val isLandscape = orientation == BandPreferences.ORIENTATION_LANDSCAPE
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        binding.orientPortraitPill.setBackgroundResource(
            if (!isLandscape) R.drawable.bg_pill_teal else R.drawable.bg_pill_outline
        )
        binding.orientPortraitPill.setTextColor(if (!isLandscape) Color.WHITE else ink)
        binding.orientLandscapePill.setBackgroundResource(
            if (isLandscape) R.drawable.bg_pill_teal else R.drawable.bg_pill_outline
        )
        binding.orientLandscapePill.setTextColor(if (isLandscape) Color.WHITE else ink)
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
                        renderBandPreview()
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
        binding.versionValueText.text = snap.firmware ?: "Navil 0.9.1"
    }

    /**
     * Renders a crisp 192x490 preview matching the actual Mi Band 9 2-segment UI (`v0.9.x`).
     * Rotates the rendered content 90 degrees when Landscape mode is selected.
     */
    private fun renderBandPreview() {
        val b = _binding ?: return
        val nav = app.navigationRepository.state.value
        val step = nav.currentStep
        val isLandscape = app.preferences.bandOrientation == BandPreferences.ORIENTATION_LANDSCAPE
        val connected = app.sppClient.isAuthenticated

        val distanceText = step?.formattedDistance() ?: "-- m"
        val streetText = step?.streetName ?: "Menunggu HP..."
        val speedText = "${nav.speedKmh} km/h"
        val statusText = if (nav.isNavigating) "Live" else if (connected) "Connected" else "Ready"
        val maneuver = step?.maneuver ?: TurnManeuver.STRAIGHT
        val clockText = SimpleDateFormat("HH:mm", Locale.US).format(Date())

        val w = 192
        val h = 490
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(9, 9, 11))

        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        if (!isLandscape) {
            // Segment 1: top arrow
            fill.color = Color.rgb(24, 24, 27)
            canvas.drawRoundRect(RectF(54f, 12f, 138f, 40f), 14f, 14f, fill)
            textPaint.color = Color.rgb(228, 228, 231)
            textPaint.textSize = 16f
            canvas.drawText(clockText, w / 2f, 32f, textPaint)

            drawArrow(canvas, w / 2f, 142f, 52f, maneuver)

            fill.color = Color.rgb(15, 118, 110)
            canvas.drawRoundRect(RectF(48f, 236f, 144f, 266f), 15f, 15f, fill)
            textPaint.color = Color.WHITE
            textPaint.textSize = 14f
            canvas.drawText(speedText, w / 2f, 256f, textPaint)

            // Segment 2: bottom card
            fill.color = Color.rgb(24, 24, 27)
            canvas.drawRoundRect(RectF(0f, 292f, w.toFloat(), h.toFloat()), 32f, 32f, fill)

            textPaint.color = Color.WHITE
            textPaint.textSize = 36f
            canvas.drawText(distanceText, w / 2f, 360f, textPaint)

            textPaint.color = Color.rgb(228, 228, 231)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.textSize = 15f
            canvas.drawText(streetText.take(18), w / 2f, 405f, textPaint)

            textPaint.color = Color.rgb(94, 234, 212)
            textPaint.textSize = 12f
            canvas.drawText(statusText, w / 2f, 452f, textPaint)
        } else {
            // Landscape: rotate virtual 490x192 layout 90 degrees onto 192x490 panel
            canvas.save()
            canvas.translate(w.toFloat(), 0f)
            canvas.rotate(90f)

            // Left segment (arrow + speed)
            drawArrow(canvas, 110f, 96f, 44f, maneuver)
            fill.color = Color.rgb(15, 118, 110)
            canvas.drawRoundRect(RectF(176f, 134f, 270f, 166f), 16f, 16f, fill)
            textPaint.color = Color.WHITE
            textPaint.textSize = 14f
            canvas.drawText(speedText, 223f, 155f, textPaint)

            // Right segment (card)
            fill.color = Color.rgb(24, 24, 27)
            canvas.drawRoundRect(RectF(210f, 10f, 478f, 182f), 26f, 26f, fill)

            textPaint.color = Color.WHITE
            textPaint.textSize = 42f
            canvas.drawText(distanceText, 344f, 82f, textPaint)

            textPaint.color = Color.rgb(228, 228, 231)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.textSize = 18f
            canvas.drawText(streetText.take(22), 344f, 122f, textPaint)

            textPaint.color = Color.rgb(94, 234, 212)
            textPaint.textSize = 13f
            canvas.drawText("$clockText · $statusText", 344f, 156f, textPaint)

            canvas.restore()
        }

        b.bandPreviewImage.setImageBitmap(bmp)
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, r: Float, maneuver: TurnManeuver) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 14f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        when (maneuver) {
            TurnManeuver.STRAIGHT -> {
                canvas.drawLine(cx, cy + r, cx, cy - r * 0.4f, paint)
                val head = Path().apply {
                    moveTo(cx, cy - r)
                    lineTo(cx - r * 0.6f, cy - r * 0.1f)
                    lineTo(cx + r * 0.6f, cy - r * 0.1f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.TURN_RIGHT -> {
                canvas.drawLine(cx - r * 0.4f, cy + r, cx - r * 0.4f, cy - r * 0.2f, paint)
                canvas.drawLine(cx - r * 0.4f, cy - r * 0.2f, cx + r * 0.45f, cy - r * 0.2f, paint)
                val head = Path().apply {
                    moveTo(cx + r, cy - r * 0.2f)
                    lineTo(cx + r * 0.2f, cy - r * 0.7f)
                    lineTo(cx + r * 0.2f, cy + r * 0.3f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.TURN_LEFT -> {
                canvas.drawLine(cx + r * 0.4f, cy + r, cx + r * 0.4f, cy - r * 0.2f, paint)
                canvas.drawLine(cx + r * 0.4f, cy - r * 0.2f, cx - r * 0.45f, cy - r * 0.2f, paint)
                val head = Path().apply {
                    moveTo(cx - r, cy - r * 0.2f)
                    lineTo(cx - r * 0.2f, cy - r * 0.7f)
                    lineTo(cx - r * 0.2f, cy + r * 0.3f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.SLIGHT_RIGHT -> {
                canvas.drawLine(cx - r * 0.3f, cy + r, cx + r * 0.45f, cy - r * 0.45f, paint)
                val head = Path().apply {
                    moveTo(cx + r * 0.85f, cy - r * 0.85f)
                    lineTo(cx - r * 0.05f, cy - r * 0.65f)
                    lineTo(cx + r * 0.65f, cy + r * 0.05f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.SLIGHT_LEFT -> {
                canvas.drawLine(cx + r * 0.3f, cy + r, cx - r * 0.45f, cy - r * 0.45f, paint)
                val head = Path().apply {
                    moveTo(cx - r * 0.85f, cy - r * 0.85f)
                    lineTo(cx + r * 0.05f, cy - r * 0.65f)
                    lineTo(cx - r * 0.65f, cy + r * 0.05f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.U_TURN -> {
                canvas.drawLine(cx + r * 0.45f, cy + r, cx + r * 0.45f, cy - r * 0.35f, paint)
                canvas.drawArc(RectF(cx - r * 0.45f, cy - r * 0.9f, cx + r * 0.45f, cy + r * 0.1f), 180f, 180f, false, paint)
                val head = Path().apply {
                    moveTo(cx - r * 0.45f, cy + r * 0.55f)
                    lineTo(cx - r * 0.9f, cy - r * 0.15f)
                    lineTo(cx, cy - r * 0.15f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.ARRIVE -> {
                canvas.drawCircle(cx, cy - r * 0.15f, r * 0.62f, paint)
                canvas.drawCircle(cx, cy - r * 0.15f, r * 0.25f, fill)
            }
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
