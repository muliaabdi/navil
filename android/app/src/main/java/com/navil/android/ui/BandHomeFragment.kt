package com.navil.android.ui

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
import com.navil.android.BandConstants
import com.navil.android.BandNavApplication
import com.navil.android.R
import com.navil.android.databinding.FragmentBandHomeBinding
import com.navil.android.model.TurnManeuver
import com.navil.android.model.formatHudStatus
import com.navil.android.service.BandPreferences
import com.navil.android.service.GoogleMapsNotificationListener
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BandHomeFragment : Fragment() {
    private var _binding: FragmentBandHomeBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication
    private val previewWidth = 192
    private val previewHeight = 490
    private var previewBitmap: Bitmap? = null
    private var previewCanvas: Canvas? = null
    private var lastPreviewKey: PreviewKey? = null
    private val clockFormat = SimpleDateFormat("HH:mm", Locale.US)
    private val previewFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val previewTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 14f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val arrowHeadPath = Path()
    private val scratchRect = RectF()
    private val boldTypeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)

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
        binding.voiceGuidanceSwitch.isChecked = app.preferences.voiceGuidanceEnabled
        binding.universalNotifSwitch.isChecked = app.preferences.universalNotifEnabled
        binding.callSyncSwitch.isChecked = app.preferences.callSyncEnabled
        binding.arrowsOnlySwitch.isChecked = app.preferences.arrowsOnly
        binding.directionalBuzzSwitch.isChecked = app.preferences.directionalVibration
        updateOrientationPills(app.preferences.bandOrientation)
        updateRidingPrefsSummary()
        updateRpkVersionUi(app.sppClient.isNavilRpkInstalled.value)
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

        binding.voiceGuidanceSwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.voiceGuidanceEnabled = checked
        }

        binding.universalNotifSwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.universalNotifEnabled = checked
        }

        binding.callSyncSwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.callSyncEnabled = checked
        }

        binding.arrowsOnlySwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.arrowsOnly = checked
            if (!checked) app.resetMapSync()
        }

        binding.directionalBuzzSwitch.setOnCheckedChangeListener { _, checked ->
            app.preferences.directionalVibration = checked
        }

        binding.ridingPrefsRow.setOnClickListener {
            showRidingPreferencesDialog()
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
            setBandOrientation(app.preferences.preferredLandscapeOrientation())
        }

        binding.wristLeftPill.setOnClickListener {
            setBandOrientation(BandPreferences.ORIENTATION_LANDSCAPE)
        }

        binding.wristRightPill.setOnClickListener {
            setBandOrientation(BandPreferences.ORIENTATION_LANDSCAPE_RIGHT)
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

        binding.recentActivityToggle.setOnClickListener {
            val showing = binding.recentLogText.visibility == View.VISIBLE
            binding.recentLogText.visibility = if (showing) View.GONE else View.VISIBLE
            binding.recentActivityToggle.text =
                if (showing) "Recent activity (show)" else "Recent activity (hide)"
        }
    }

    private fun updateRidingPrefsSummary() {
        val prefs = app.preferences
        val units = if (prefs.imperialUnits) "Imperial" else "Metric"
        val limit = when (prefs.speedLimitMode) {
            BandConstants.SPEED_LIMIT_OFF -> "Limit off"
            BandConstants.SPEED_LIMIT_AUTO -> "Auto OSM"
            else -> "${prefs.speedLimitMode} km/h"
        }
        binding.ridingPrefsSummary.text =
            "Zoom ${prefs.bandMapZoom} · $units · $limit · ${prefs.vibrateShortMeters}/${prefs.vibrateLongMeters} m"
    }

    private fun showRidingPreferencesDialog() {
        val prefs = app.preferences
        val items = arrayOf(
            "Map zoom: ${prefs.bandMapZoom}",
            "Units: ${if (prefs.imperialUnits) "Imperial (mph/ft)" else "Metric (km/h/m)"}",
            "Speed limit: ${
                when (prefs.speedLimitMode) {
                    BandConstants.SPEED_LIMIT_OFF -> "Off"
                    BandConstants.SPEED_LIMIT_AUTO -> "Auto (OSM maxspeed)"
                    else -> "${prefs.speedLimitMode} km/h"
                }
            }",
            "Buzz distance: ${prefs.vibrateShortMeters} m / ${prefs.vibrateLongMeters} m"
        )
        AlertDialog.Builder(requireContext())
            .setTitle("Zoom, units & alerts")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickMapZoom()
                    1 -> {
                        prefs.imperialUnits = !prefs.imperialUnits
                        updateRidingPrefsSummary()
                    }
                    2 -> pickSpeedLimit()
                    3 -> pickBuzzDistance()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun pickMapZoom() {
        val options = arrayOf("16 (wide)", "17 (default)", "18 (close)")
        val values = intArrayOf(16, 17, 18)
        val current = values.indexOf(app.preferences.bandMapZoom).coerceAtLeast(1)
        AlertDialog.Builder(requireContext())
            .setTitle("Band map zoom")
            .setSingleChoiceItems(options, current) { dialog, which ->
                app.preferences.bandMapZoom = values[which]
                app.resetMapSync()
                updateRidingPrefsSummary()
                dialog.dismiss()
            }
            .show()
    }

    private fun pickSpeedLimit() {
        val options = arrayOf("Off", "Auto (OSM maxspeed)", "40 km/h", "60 km/h", "80 km/h", "100 km/h")
        val values = intArrayOf(BandConstants.SPEED_LIMIT_OFF, BandConstants.SPEED_LIMIT_AUTO, 40, 60, 80, 100)
        val current = values.indexOf(app.preferences.speedLimitMode).coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle("Overspeed alert")
            .setSingleChoiceItems(options, current) { dialog, which ->
                app.preferences.speedLimitMode = values[which]
                updateRidingPrefsSummary()
                dialog.dismiss()
            }
            .show()
    }

    private fun pickBuzzDistance() {
        val options = arrayOf("30 m / 15 m (walking)", "50 m / 30 m (default)", "80 m / 45 m (fast road)", "100 m / 50 m (highway)")
        val pairs = arrayOf(30 to 15, 50 to 30, 80 to 45, 100 to 50)
        val current = pairs.indexOfFirst { it.first == app.preferences.vibrateShortMeters }.coerceAtLeast(1)
        AlertDialog.Builder(requireContext())
            .setTitle("Turn vibration distance")
            .setSingleChoiceItems(options, current) { dialog, which ->
                app.preferences.vibrateShortMeters = pairs[which].first
                app.preferences.vibrateLongMeters = pairs[which].second
                updateRidingPrefsSummary()
                dialog.dismiss()
            }
            .show()
    }

    private fun setBandOrientation(orientation: String) {
        val normalized = BandPreferences.normalizeOrientation(orientation)
        app.preferences.bandOrientation = normalized
        app.resetMapSync()
        updateOrientationPills(normalized)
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
                    orientation = normalized,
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
        val onPrimary = ContextCompat.getColor(ctx, R.color.navil_on_primary)
        val isLandscape = BandPreferences.isLandscapeOrientation(orientation)
        val isRightWrist = BandPreferences.isRightWristLandscape(orientation)

        binding.appsValueText.text = BandPreferences.orientationDisplayLabel(orientation)

        if (!isLandscape) {
            binding.orientPortraitPill.setBackgroundResource(R.drawable.bg_navil_pill_primary)
            binding.orientPortraitPill.setTextColor(onPrimary)
            binding.orientLandscapePill.setBackgroundResource(0)
            binding.orientLandscapePill.setTextColor(ink)
            binding.landscapeWristContainer.visibility = View.GONE
        } else {
            binding.orientPortraitPill.setBackgroundResource(0)
            binding.orientPortraitPill.setTextColor(ink)
            binding.orientLandscapePill.setBackgroundResource(R.drawable.bg_navil_pill_primary)
            binding.orientLandscapePill.setTextColor(onPrimary)
            binding.landscapeWristContainer.visibility = View.VISIBLE

            if (!isRightWrist) {
                binding.wristLeftPill.setBackgroundResource(R.drawable.bg_navil_pill_primary)
                binding.wristLeftPill.setTextColor(onPrimary)
                binding.wristRightPill.setBackgroundResource(0)
                binding.wristRightPill.setTextColor(ink)
            } else {
                binding.wristLeftPill.setBackgroundResource(0)
                binding.wristLeftPill.setTextColor(ink)
                binding.wristRightPill.setBackgroundResource(R.drawable.bg_navil_pill_primary)
                binding.wristRightPill.setTextColor(onPrimary)
            }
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
                        renderBandPreview()
                    }
                }
                launch {
                    app.sppClient.isNavilRpkInstalled.collect { installed ->
                        updateRpkVersionUi(installed)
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

        val primary = ContextCompat.getColor(ctx, R.color.navil_primary)
        val onPrimary = ContextCompat.getColor(ctx, R.color.navil_on_primary)
        val success = ContextCompat.getColor(ctx, R.color.navil_success)
        val muted = ContextCompat.getColor(ctx, R.color.navil_muted)
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        val surfaceMuted = ContextCompat.getColor(ctx, R.color.navil_surface_muted)

        if (snap.authenticated) {
            binding.statusPillContainer.setBackgroundResource(R.drawable.bg_navil_pill_success)
            binding.statusDot.setBackgroundResource(R.drawable.bg_dot_status_on)
            binding.statusPill.text = "Connected"
            binding.statusPill.setTextColor(success)
            binding.connectButton.text = "Disconnect"
            binding.connectButton.backgroundTintList = android.content.res.ColorStateList.valueOf(surfaceMuted)
            binding.connectButton.setTextColor(ink)
        } else {
            binding.statusPillContainer.setBackgroundResource(R.drawable.bg_navil_pill_secondary)
            binding.statusDot.setBackgroundResource(R.drawable.bg_dot_status_off)
            binding.statusPill.text = if (snap.status == "Connecting...") "Connecting..." else "Disconnected"
            binding.statusPill.setTextColor(muted)
            binding.connectButton.text = "Connect"
            binding.connectButton.backgroundTintList = android.content.res.ColorStateList.valueOf(primary)
            binding.connectButton.setTextColor(onPrimary)
        }

        binding.batteryValueText.text = snap.battery?.let { "$it%" } ?: "-"
        binding.appsValueText.text = BandPreferences.orientationDisplayLabel(app.preferences.bandOrientation)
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
        val clockText = clockFormat.format(Date())

        val orientation = app.preferences.bandOrientation
        val isLandscape = BandPreferences.isLandscapeOrientation(orientation)
        val isRightWrist = BandPreferences.isRightWristLandscape(orientation)
        val darkMap = app.latestDarkMap.value
        // Same rule as the band: idle screen unless something is being streamed.
        val isStandby = !useExt && !nav.isNavigating && !(app.preferences.hudWithoutRoute && connected)

        val key = PreviewKey(
            distanceText = distanceText,
            speedText = speedText,
            statusText = statusText,
            maneuver = maneuver,
            clockText = clockText,
            orientation = orientation,
            isStandby = isStandby,
            connected = connected,
            darkMapId = System.identityHashCode(darkMap)
        )
        if (key == lastPreviewKey && previewBitmap != null) return
        lastPreviewKey = key

        val w = previewWidth
        val h = previewHeight
        val bmp = previewBitmap ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            previewBitmap = it
            previewCanvas = Canvas(it)
        }
        val canvas = previewCanvas ?: Canvas(bmp).also { previewCanvas = it }
        canvas.drawColor(Color.rgb(9, 9, 11))

        val fill = previewFillPaint
        val textPaint = previewTextPaint
        textPaint.typeface = boldTypeface

        if (isStandby) {
            val cx = w / 2f
            val cy = 165f
            val r = 22f
            fill.color = Color.rgb(22, 104, 243)
            canvas.drawCircle(cx, cy, 44f, fill)
            // Crisp tilted ↗ paper-plane navigation arrow inside the royal-blue circle.
            arrowHeadPath.reset()
            arrowHeadPath.apply {
                moveTo(cx + r * 0.90f, cy - r * 0.90f)
                lineTo(cx - r * 0.95f, cy - r * 0.12f)
                lineTo(cx - r * 0.10f, cy + r * 0.10f)
                lineTo(cx + r * 0.12f, cy + r * 0.95f)
                close()
            }
            canvas.drawPath(arrowHeadPath, arrowFillPaint)
            textPaint.color = Color.WHITE
            textPaint.textSize = 24f
            canvas.drawText("Navil", w / 2f, 254f, textPaint)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.color = Color.rgb(161, 161, 170)
            textPaint.textSize = 14f
            canvas.drawText("Ready to navigate", w / 2f, 282f, textPaint)
            fill.color = if (connected) Color.rgb(16, 46, 28) else Color.rgb(21, 21, 24)
            canvas.drawRoundRect(RectF(48f, 314f, 144f, 344f), 15f, 15f, fill)
            textPaint.color = if (connected) Color.rgb(34, 197, 94) else Color.rgb(59, 130, 246)
            textPaint.typeface = boldTypeface
            textPaint.textSize = 12f
            canvas.drawText(if (connected) "Connected" else "Standby", w / 2f, 333f, textPaint)
        } else if (!isLandscape) {
            // Concept C: Tactile Bento Stack (3 rounded tiles on pure black)
            canvas.drawColor(Color.BLACK)
            val pad = 4f
            val rTile = 22f

            // Tile 1: Electric blue turn header (#1668F3)
            fill.color = Color.rgb(22, 104, 243)
            canvas.drawRoundRect(RectF(pad, pad, w - pad, 158f), rTile, rTile, fill)
            drawArrow(canvas, w / 2f, 52f, 24f, maneuver)
            textPaint.color = Color.WHITE
            textPaint.typeface = boldTypeface
            textPaint.textSize = 28f
            canvas.drawText(distanceText, w / 2f, 114f, textPaint)
            val streetLine = (if (useExt) ext.rawText else (step?.streetName ?: "")).take(22)
            if (streetLine.isNotEmpty()) {
                textPaint.color = Color.rgb(219, 234, 254)
                textPaint.typeface = Typeface.DEFAULT
                textPaint.textSize = 11f
                canvas.drawText(streetLine, w / 2f, 140f, textPaint)
            }

            // Tile 2: Dark square map tile (#0F141C)
            val mapRect = RectF(pad, 164f, w - pad, 348f)
            fill.color = Color.rgb(15, 20, 28)
            canvas.drawRoundRect(mapRect, rTile, rTile, fill)
            if (darkMap != null) {
                canvas.save()
                arrowHeadPath.reset()
                arrowHeadPath.addRoundRect(mapRect, rTile, rTile, Path.Direction.CW)
                canvas.clipPath(arrowHeadPath)
                canvas.drawBitmap(darkMap, null, mapRect, null)
                canvas.restore()
            }

            // Tile 3: Graphite telemetry tile (#16181D)
            fill.color = Color.rgb(22, 24, 29)
            canvas.drawRoundRect(RectF(pad, 354f, w - pad, h - pad), rTile, rTile, fill)

            textPaint.textAlign = Paint.Align.LEFT
            textPaint.color = Color.WHITE
            textPaint.typeface = boldTypeface
            textPaint.textSize = 24f
            canvas.drawText("${nav.speedKmh}", 20f, 412f, textPaint)
            textPaint.color = Color.rgb(161, 161, 170)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.textSize = 11f
            canvas.drawText("km/h", 20f, 430f, textPaint)

            textPaint.textAlign = Paint.Align.RIGHT
            textPaint.color = Color.rgb(59, 130, 246)
            textPaint.typeface = boldTypeface
            textPaint.textSize = 12f
            canvas.drawText(statusText.take(14), w - 20f, 418f, textPaint)
            textPaint.textAlign = Paint.Align.CENTER

            // Horizontal progress bar
            fill.color = Color.rgb(39, 39, 42)
            canvas.drawRoundRect(RectF(20f, 452f, w - 20f, 460f), 4f, 4f, fill)
            val pct = if (nav.isNavigating && nav.turnProgress >= 0) nav.turnProgress.coerceIn(5, 100) else 35
            fill.color = if (nav.isOffRoute) Color.rgb(220, 38, 38) else Color.rgb(59, 130, 246)
            val barW = (w - 40f) * (pct / 100f)
            canvas.drawRoundRect(RectF(20f, 452f, 20f + barW, 460f), 4f, 4f, fill)
        } else {
            // Concept C 3-tile Landscape Bento Stack:
            // Left wrist ("landscape", top-edge-left) -> rotated +90 deg CW in 192x490 panel coords.
            // Right wrist ("landscape_right", top-edge-right) -> rotated -90 deg CCW (180 deg opposite).
            canvas.drawColor(Color.BLACK)
            canvas.save()
            if (isRightWrist) {
                canvas.translate(0f, h.toFloat())
                canvas.rotate(-90f)
            } else {
                canvas.translate(w.toFloat(), 0f)
                canvas.rotate(90f)
            }
            // Virtual landscape canvas is 490 wide x 192 high, upright for rider's wrist view!
            val pad = 4f
            val rTile = 22f

            // Tile 1 (reading-left): Electric blue turn tile (x: 4..156)
            fill.color = Color.rgb(22, 104, 243)
            canvas.drawRoundRect(RectF(pad, pad, 156f, 188f), rTile, rTile, fill)
            drawArrow(canvas, 80f, 64f, 24f, maneuver)
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.color = Color.WHITE
            textPaint.typeface = boldTypeface
            textPaint.textSize = 26f
            canvas.drawText(distanceText, 80f, 146f, textPaint)

            // Tile 2 (center): Dark square map tile (x: 162..338)
            val mapRect = RectF(162f, pad, 338f, 188f)
            fill.color = Color.rgb(15, 20, 28)
            canvas.drawRoundRect(mapRect, rTile, rTile, fill)

            // Tile 3 (reading-right): Graphite speed tile (x: 344..486)
            fill.color = Color.rgb(22, 24, 29)
            canvas.drawRoundRect(RectF(344f, pad, 490f - pad, 188f), rTile, rTile, fill)
            textPaint.color = Color.WHITE
            textPaint.typeface = boldTypeface
            textPaint.textSize = 36f
            canvas.drawText("${nav.speedKmh}", 415f, 100f, textPaint)
            textPaint.color = Color.rgb(161, 161, 170)
            textPaint.typeface = Typeface.DEFAULT
            textPaint.textSize = 14f
            canvas.drawText(if (app.preferences.imperialUnits) "mph" else "km/h", 415f, 132f, textPaint)

            canvas.restore()

            // Draw the pre-rotated darkMap directly in physical 192x490 panel coordinates
            if (darkMap != null) {
                val panelMapTop = if (isRightWrist) 490f - 338f else 162f
                val panelMapRect = RectF(4f, panelMapTop, 188f, panelMapTop + 176f)
                canvas.save()
                arrowHeadPath.reset()
                arrowHeadPath.addRoundRect(panelMapRect, 22f, 22f, Path.Direction.CW)
                canvas.clipPath(arrowHeadPath)
                canvas.drawBitmap(darkMap, null, panelMapRect, null)
                canvas.restore()
            }
        }

        b.bandPreviewImage.setImageBitmap(bmp)
    }

    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, r: Float, maneuver: TurnManeuver) {
        val paint = arrowStrokePaint
        val fill = arrowFillPaint
        val head = arrowHeadPath
        head.reset()

        when (maneuver) {
            TurnManeuver.STRAIGHT -> {
                canvas.drawLine(cx, cy + r, cx, cy - r * 0.4f, paint)
                head.apply {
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
                head.apply {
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
                head.apply {
                    moveTo(cx - r, cy - r * 0.2f)
                    lineTo(cx - r * 0.2f, cy - r * 0.7f)
                    lineTo(cx - r * 0.2f, cy + r * 0.3f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.SLIGHT_LEFT, TurnManeuver.KEEP_LEFT, TurnManeuver.FORK_LEFT -> {
                canvas.drawLine(cx + r * 0.3f, cy + r, cx - r * 0.45f, cy - r * 0.45f, paint)
                head.apply {
                    moveTo(cx - r * 0.85f, cy - r * 0.85f)
                    lineTo(cx + r * 0.05f, cy - r * 0.65f)
                    lineTo(cx - r * 0.65f, cy + r * 0.05f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.SLIGHT_RIGHT, TurnManeuver.KEEP_RIGHT, TurnManeuver.FORK_RIGHT -> {
                canvas.drawLine(cx - r * 0.3f, cy + r, cx + r * 0.45f, cy - r * 0.45f, paint)
                head.apply {
                    moveTo(cx + r * 0.85f, cy - r * 0.85f)
                    lineTo(cx - r * 0.05f, cy - r * 0.65f)
                    lineTo(cx + r * 0.65f, cy + r * 0.05f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.SHARP_LEFT -> {
                canvas.drawLine(cx + r * 0.4f, cy + r, cx + r * 0.4f, cy - r * 0.3f, paint)
                canvas.drawLine(cx + r * 0.4f, cy - r * 0.3f, cx - r * 0.4f, cy + r * 0.3f, paint)
                head.apply {
                    moveTo(cx - r * 0.85f, cy + r * 0.65f)
                    lineTo(cx - r * 0.55f, cy - r * 0.2f)
                    lineTo(cx + r * 0.05f, cy + r * 0.45f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.SHARP_RIGHT -> {
                canvas.drawLine(cx - r * 0.4f, cy + r, cx - r * 0.4f, cy - r * 0.3f, paint)
                canvas.drawLine(cx - r * 0.4f, cy - r * 0.3f, cx + r * 0.4f, cy + r * 0.3f, paint)
                head.apply {
                    moveTo(cx + r * 0.85f, cy + r * 0.65f)
                    lineTo(cx + r * 0.55f, cy - r * 0.2f)
                    lineTo(cx - r * 0.05f, cy + r * 0.45f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.ROUNDABOUT -> {
                canvas.drawCircle(cx, cy - r * 0.05f, r * 0.45f, paint)
                canvas.drawLine(cx, cy + r, cx, cy + r * 0.4f, paint)
                canvas.drawLine(cx, cy - r * 0.5f, cx, cy - r * 0.85f, paint)
                head.apply {
                    moveTo(cx, cy - r)
                    lineTo(cx - r * 0.35f, cy - r * 0.55f)
                    lineTo(cx + r * 0.35f, cy - r * 0.55f)
                    close()
                }
                canvas.drawPath(head, fill)
            }
            TurnManeuver.U_TURN -> {
                canvas.drawLine(cx + r * 0.45f, cy + r, cx + r * 0.45f, cy - r * 0.35f, paint)
                scratchRect.set(cx - r * 0.45f, cy - r * 0.9f, cx + r * 0.45f, cy + r * 0.1f)
                canvas.drawArc(scratchRect, 180f, 180f, false, paint)
                head.apply {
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
        val currentApp = app
        val spp = currentApp.sppClient
        binding.installRpkRow.isEnabled = false
        binding.installRpkText.text = "Installing RPK..."
        viewLifecycleOwner.lifecycleScope.launch {
            val report = currentApp.installBundledRpkWithLog()
            _binding?.let { b ->
                b.installRpkRow.isEnabled = true
                updateRpkVersionUi(spp.isNavilRpkInstalled.value)
            }
            showStatus(report.details, isError = !report.authenticated)
        }
    }

    private fun updateRpkVersionUi(isNavilInstalled: Boolean?) {
        val b = _binding ?: return
        val ctx = context ?: return
        val bundled = app.sppClient.bundledRpkVersion
        if (bundled == null) {
            b.rpkVersionText.text = "-"
            b.installRpkText.text = "Install RPK"
            return
        }
        val prefs = app.preferences
        val installedCode = if (isNavilInstalled == false) 0 else prefs.installedRpkVersionCode
        val primary = ContextCompat.getColor(ctx, R.color.navil_primary)
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        val warning = ContextCompat.getColor(ctx, R.color.navil_warning_text)

        b.rpkVersionText.visibility = View.VISIBLE
        when {
            isNavilInstalled == false -> {
                b.rpkVersionText.text = "Missing"
                b.rpkVersionText.setTextColor(warning)
                b.installRpkText.text = "Install RPK"
            }
            installedCode > 0 && bundled.versionCode > installedCode -> {
                b.rpkVersionText.text = "Update"
                b.rpkVersionText.setTextColor(warning)
                b.installRpkText.text = "Update RPK"
            }
            isNavilInstalled == true && installedCode == 0 -> {
                b.rpkVersionText.text = "Update"
                b.rpkVersionText.setTextColor(warning)
                b.installRpkText.text = "Update RPK"
            }
            installedCode >= bundled.versionCode -> {
                b.rpkVersionText.text = "v${bundled.versionName}"
                b.rpkVersionText.setTextColor(primary)
                b.installRpkText.text = "Install RPK"
            }
            else -> {
                b.rpkVersionText.text = "v${bundled.versionName}"
                b.rpkVersionText.setTextColor(ink)
                b.installRpkText.text = "Install RPK"
            }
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
                b.installWatchfaceText.text = "Watchface"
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
            _binding?.voiceGuidanceSwitch?.isChecked = app.preferences.voiceGuidanceEnabled
            _binding?.universalNotifSwitch?.isChecked = app.preferences.universalNotifEnabled
            _binding?.callSyncSwitch?.isChecked = app.preferences.callSyncEnabled
            updateOrientationPills(app.preferences.bandOrientation)
            renderBandPreview()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        lastPreviewKey = null
        previewCanvas = null
        previewBitmap?.recycle()
        previewBitmap = null
        _binding = null
    }

    private data class PreviewKey(
        val distanceText: String,
        val speedText: String,
        val statusText: String,
        val maneuver: TurnManeuver,
        val clockText: String,
        val orientation: String,
        val isStandby: Boolean,
        val connected: Boolean,
        val darkMapId: Int
    )

    private data class BandSnapshot(
        val authenticated: Boolean,
        val status: String,
        val battery: Int?,
        val apps: Int?,
        val firmware: String?
    )
}
