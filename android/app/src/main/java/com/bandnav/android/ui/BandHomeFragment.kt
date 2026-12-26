package com.bandnav.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
import com.bandnav.android.model.formatHudStatus
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.GoogleMapsNotificationListener
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BandHomeFragment : Fragment() {
    private var _binding: FragmentBandHomeBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication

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
        binding.googleMapsSwitch.isChecked = app.preferences.googleMapsBridge
        binding.autoScreenOffSwitch.isChecked = app.preferences.autoScreenOff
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
                showStatus("SPP connection released.", isError = false)
                return@setOnClickListener
            }
            if (prefs.macAddress == null || prefs.authKeyHex == null) {
                showStatus("Set MAC & authKey in Settings first.", isError = true)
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

        binding.autoScreenOffSwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.autoScreenOff = checked
        }

        binding.googleMapsSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !GoogleMapsNotificationListener.isEnabled(requireContext())) {
                binding.googleMapsSwitch.isChecked = false
                app.preferences.googleMapsBridge = false
                (activity as? MainActivity)?.updateNavigationTabVisibility(false)
                showStatus("Enable Notification Access for Navil in Android Settings.", isError = true)
                GoogleMapsNotificationListener.openSettings(requireContext())
                return@setOnCheckedChangeListener
            }
            app.preferences.googleMapsBridge = checked
            (activity as? MainActivity)?.updateNavigationTabVisibility(checked)
            showStatus(
                if (checked) "Google Maps Mode enabled. Start navigation in Google Maps."
                else "Google Maps Mode disabled.",
                isError = false
            )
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
            if (!app.preferences.googleMapsBridge) {
                (activity as? MainActivity)?.openTab(R.id.menu_navigation)
            }
        }

        binding.installRpkRow.setOnClickListener {
            installBundledRpk()
        }

        binding.installWatchfaceRow.setOnClickListener {
            installBundledWatchface()
        }

        binding.howToConnectRow.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("How to connect Mi Band 9")
                .setMessage(
                    "1. Make sure Mi Fitness is not running in the background.\n" +
                        "2. Open Settings, paste your 32-hex authKey, and tap Validate.\n" +
                        "3. Tap Scan Mi Band 9 and select your band.\n" +
                        "4. Tap Connect here, then install the latest Navil RPK."
                )
                .setPositiveButton("Close", null)
                .show()
        }
    }

    private fun setBandOrientation(orientation: String) {
        app.preferences.bandOrientation = orientation
        updateOrientationPills(orientation)
        renderBandPreview()

        val spp = app.sppClient
        val ble = app.bleManager
        // A vector packet takes the band out of standby, so only send one while streaming.
        val streaming = app.navigationRepository.state.value.isNavigating || app.preferences.hudWithoutRoute
        if (streaming && spp.isAuthenticated && !spp.isInstallingRpk) {
            val nav = app.navigationRepository.state.value
            val step = nav.currentStep
            val hudStatus = formatHudStatus(
                etaSeconds = nav.etaSeconds,
                remainingMeters = nav.remainingDistanceMeters,
                isOffRoute = nav.isOffRoute,
                offRouteMeters = nav.offRouteMeters
            )
            viewLifecycleOwner.lifecycleScope.launch {
                spp.sendNavVector(
                    speedKmh = nav.speedKmh,
                    distance = step?.formattedDistance() ?: "-- m",
                    street = step?.streetName ?: "Waiting for phone...",
                    maneuver = step?.maneuver?.name ?: TurnManeuver.STRAIGHT.name,
                    vibrate = false,
                    orientation = orientation,
                    statusText = hudStatus,
                    progress = nav.turnProgress,
                    offRoute = nav.isOffRoute,
                    onLog = { msg -> ble.logExternal(msg) }
                )
            }
        }
    }

    private fun updateOrientationPills(orientation: String) {
        val ctx = context ?: return
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        val isLandscape = orientation == BandPreferences.ORIENTATION_LANDSCAPE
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
                    app.latestDarkMap.collect {
                        renderBandPreview()
                    }
                }
                launch {
                    app.navigationRepository.state.collect {
                        renderBandPreview()
                    }
                }
                launch {
                    app.bleManager.state.collect { bleState ->
                        val lines = bleState.logs.take(18)
                        _binding?.recentLogText?.text = if (lines.isEmpty()) {
                            "No activity yet."
                        } else {
                            lines.joinToString("\n")
                        }
                    }
                }
                launch {
                    app.externalNavState.collect { ext ->
                        if (app.preferences.googleMapsBridge) {
                            _binding?.googleMapsSubText?.text = if (ext.active) {
                                "Active: ${ext.distance} · ${ext.maneuver.label}"
                            } else {
                                "Waiting for Google Maps navigation..."
                            }
                        }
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
            snap.authenticated && savedMac != null -> "Connected · $savedMac"
            savedMac != null -> "Saved · $savedMac"
            else -> "No device configured"
        }

        val teal = ContextCompat.getColor(ctx, R.color.navil_teal)
        val muted = ContextCompat.getColor(ctx, R.color.navil_muted)
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        val surface = ContextCompat.getColor(ctx, R.color.navil_surface)
        val surfaceMuted = ContextCompat.getColor(ctx, R.color.navil_surface_muted)

        if (snap.authenticated) {
            binding.statusPill.text = "Connected"
            binding.statusPill.setTextColor(teal)
            binding.connectButton.text = "Disconnect"
            binding.connectButton.setBackgroundColor(surfaceMuted)
            binding.connectButton.setTextColor(ink)
        } else {
            binding.statusPill.text = if (snap.status == "Connecting...") "Connecting..." else "Disconnected"
            binding.statusPill.setTextColor(muted)
            binding.connectButton.text = "Connect"
            binding.connectButton.setBackgroundColor(teal)
            binding.connectButton.setTextColor(surface)
        }

        binding.batteryValueText.text = snap.battery?.let { "$it%" } ?: "-"
        binding.appsValueText.text = snap.apps?.toString() ?: "-"
        binding.versionValueText.text = snap.firmware ?: "-"
    }

    private fun renderBandPreview() {
        val b = _binding ?: return
        val nav = app.navigationRepository.state.value
        val ext = app.externalNavState.value
        val useExt = app.preferences.googleMapsBridge && ext.active
        val step = nav.currentStep
        val connected = app.sppClient.isAuthenticated

        val distanceText = if (useExt) ext.distance else (step?.formattedDistance() ?: "-- m")
        val speedText = "${nav.speedKmh} km/h"
        val liveHud = formatHudStatus(nav.etaSeconds, nav.remainingDistanceMeters, nav.isOffRoute, nav.offRouteMeters)
        val statusText = when {
            useExt -> "GMaps"
            nav.isNavigating -> liveHud.ifEmpty { "Live" }
            connected -> "Connected"
            else -> "Ready"
        }
        val maneuver = if (useExt) ext.maneuver else (step?.maneuver ?: TurnManeuver.STRAIGHT)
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

        val isLandscape = app.preferences.bandOrientation == BandPreferences.ORIENTATION_LANDSCAPE
        val darkMap = app.latestDarkMap.value
        // Same rule as the band: idle screen unless something is being streamed.
        val isStandby = !useExt && !nav.isNavigating && !(app.preferences.hudWithoutRoute && connected)

        if (isStandby) {
            fill.color = Color.rgb(24, 24, 27)
            canvas.drawCircle(w / 2f, 140f, 40f, fill)
            drawArrow(canvas, w / 2f, 140f, 22f, TurnManeuver.STRAIGHT)
            textPaint.color = Color.WHITE
            textPaint.textSize = 52f
            canvas.drawText(clockText, w / 2f, 250f, textPaint)
            textPaint.textSize = 20f
            canvas.drawText("Navil", w / 2f, 290f, textPaint)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.color = Color.rgb(161, 161, 170)
            textPaint.textSize = 14f
            canvas.drawText("Ready to navigate", w / 2f, 314f, textPaint)
            fill.color = Color.rgb(24, 24, 27)
            canvas.drawRoundRect(RectF(52f, 340f, 140f, 368f), 14f, 14f, fill)
            textPaint.color = Color.rgb(94, 234, 212)
            textPaint.textSize = 12f
            canvas.drawText(if (connected) "Connected" else "Standby", w / 2f, 358f, textPaint)
        } else if (!isLandscape) {
            if (darkMap != null) {
                canvas.drawBitmap(darkMap, 0f, 0f, null)
            }
            fill.color = Color.argb(215, 9, 9, 11)
            canvas.drawRoundRect(RectF(54f, 12f, 138f, 40f), 14f, 14f, fill)
            textPaint.color = Color.rgb(228, 228, 231)
            textPaint.textSize = 16f
            canvas.drawText(clockText, w / 2f, 32f, textPaint)

            drawArrow(canvas, w / 2f, 120f, 44f, maneuver)

            fill.color = Color.argb(240, 15, 118, 110)
            canvas.drawRoundRect(RectF(20f, 206f, 172f, 270f), 32f, 32f, fill)
            textPaint.color = Color.WHITE
            textPaint.textSize = 30f
            canvas.drawText(speedText, w / 2f, 249f, textPaint)

            fill.color = Color.rgb(24, 24, 27)
            canvas.drawRoundRect(RectF(0f, 320f, w.toFloat(), h.toFloat()), 32f, 32f, fill)

            textPaint.color = Color.WHITE
            textPaint.textSize = 42f
            canvas.drawText(distanceText, w / 2f, 400f, textPaint)

            textPaint.color = Color.rgb(94, 234, 212)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.textSize = 12f
            canvas.drawText(statusText, w / 2f, 452f, textPaint)
        } else {
            if (darkMap != null) {
                canvas.drawBitmap(darkMap, 0f, 0f, null)
            }
            // Mirror the true-sprite 90deg CW Landscape layout of the band app.
            canvas.save()
            canvas.translate(w.toFloat(), 0f)
            canvas.rotate(90f)

            drawArrow(canvas, 108f, 96f, 44f, maneuver)

            fill.color = Color.rgb(24, 24, 27)
            canvas.drawRoundRect(RectF(202f, 10f, 480f, 182f), 28f, 28f, fill)

            textPaint.color = Color.WHITE
            textPaint.textSize = 44f
            canvas.drawText(distanceText, 341f, 78f, textPaint)

            textPaint.color = Color.rgb(94, 234, 212)
            textPaint.textSize = 26f
            canvas.drawText(speedText, 341f, 124f, textPaint)

            textPaint.color = Color.rgb(161, 161, 170)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.textSize = 18f
            canvas.drawText(clockText, 341f, 158f, textPaint)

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

    private fun installBundledRpk() {
        val ble = app.bleManager
        val spp = app.sppClient
        val prefs = app.preferences
        binding.installRpkRow.isEnabled = false
        binding.installRpkText.text = "Installing RPK..."
        viewLifecycleOwner.lifecycleScope.launch {
            val report = spp.installBundledRpk(prefs) { msg -> ble.logExternal(msg) }
            ble.logExternal(report.details)
            _binding?.let { b ->
                b.installRpkRow.isEnabled = true
                b.installRpkText.text = "Install / Update RPK"
            }
            showStatus(report.details, isError = !report.authenticated)
        }
    }

    private fun installBundledWatchface() {
        val ble = app.bleManager
        val spp = app.sppClient
        val prefs = app.preferences
        binding.installWatchfaceRow.isEnabled = false
        binding.installWatchfaceText.text = "Installing watchface..."
        viewLifecycleOwner.lifecycleScope.launch {
            val report = spp.installBundledWatchface(prefs) { msg -> ble.logExternal(msg) }
            _binding?.let { b ->
                b.installWatchfaceRow.isEnabled = true
                b.installWatchfaceText.text = "Install Watchface"
            }
            showStatus(report.details, isError = !report.authenticated)
        }
    }

    private fun showStatus(text: String, isError: Boolean) {
        // Status messages are shown inside the Recent activity card instead of a separate green line.
        app.bleManager.logExternal(if (isError) "ERR: $text" else text)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // A shared place can turn the bridge off while this tab is hidden.
        if (!hidden) {
            _binding?.googleMapsSwitch?.isChecked = app.preferences.googleMapsBridge
            _binding?.autoScreenOffSwitch?.isChecked = app.preferences.autoScreenOff
        }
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
