package com.bandnav.android.ui

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bandnav.android.BandNavApplication
import com.bandnav.android.databinding.FragmentNavigationBinding
import com.bandnav.android.databinding.SheetBandPreviewBinding
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavUiState
import com.bandnav.android.model.PlaceResult
import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.RenderedFrame
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.launch
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Polyline
import java.util.Locale

class NavigationFragment : Fragment() {
    private var _binding: FragmentNavigationBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication
    private val nearbyRoadsService = com.bandnav.android.data.NearbyRoadsService()
    private var currentPlaces: List<PlaceResult> = emptyList()
    private var routeOverlay: Polyline? = null
    private var centeredOnce = false
    private var streamJob: kotlinx.coroutines.Job? = null
    private var lastVibrateStreet: String? = null
    private var lastMapCoord: GeoCoord? = null
    private var lastMapSentMs: Long = 0L
    @Volatile private var isSendingMap: Boolean = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentNavigationBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupMap()
        setupListeners()
        observeState()
    }

    private fun setupMap() {
        binding.mapView.setTileSource(TileSourceFactory.MAPNIK)
        binding.mapView.setMultiTouchControls(true)
        binding.mapView.controller.setZoom(16.0)
        // Default center (Indonesia) until GPS fix arrives
        binding.mapView.controller.setCenter(GeoPoint(-6.2088, 106.8456))
    }

    private fun setupListeners() {
        binding.searchButton.setOnClickListener { runSearch() }
        binding.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch()
                true
            } else {
                false
            }
        }
        binding.resultsList.setOnItemClickListener { _, _, position, _ ->
            val place = currentPlaces.getOrNull(position) ?: return@setOnItemClickListener
            binding.searchInput.setText(place.name)
            viewLifecycleOwner.lifecycleScope.launch {
                app.navigationRepository.startRouteTo(place)
            }
        }
        binding.modeMotorPill.setOnClickListener { updateVehicleMode(isMotor = true) }
        binding.modeCarPill.setOnClickListener { updateVehicleMode(isMotor = false) }
        binding.previewButton.setOnClickListener { showBandPreviewSheet() }
        binding.stopButton.setOnClickListener {
            stopAutoStream()
            app.navigationRepository.stopNavigation()
            // Release SPP so Mi Fitness automatically reconnects after the trip.
            app.sppClient.close()
            app.bleManager.logExternal("SPP dilepas — Mi Fitness dapat tersambung kembali.")
        }
        binding.bandPill.setOnClickListener {
            val spp = app.sppClient
            val prefs = app.preferences
            val ble = app.bleManager
            if (spp.isAuthenticated && !app.navigationRepository.state.value.isNavigating) {
                spp.close()
                ble.logExternal("SPP dilepas manual untuk Mi Fitness.")
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val report = spp.ensureConnected(prefs) { msg -> ble.logExternal(msg) }
                ble.logExternal(report.details)
            }
        }
    }

    private fun updateVehicleMode(isMotor: Boolean) {
        val activeBg = com.bandnav.android.R.drawable.bg_pill_teal
        val inactiveBg = com.bandnav.android.R.drawable.bg_pill_outline
        binding.modeMotorPill.setBackgroundResource(if (isMotor) activeBg else inactiveBg)
        binding.modeMotorPill.setTextColor(if (isMotor) Color.WHITE else Color.rgb(24, 24, 27))
        binding.modeCarPill.setBackgroundResource(if (!isMotor) activeBg else inactiveBg)
        binding.modeCarPill.setTextColor(if (!isMotor) Color.WHITE else Color.rgb(24, 24, 27))
    }

    private fun runSearch() {
        val query = binding.searchInput.text.toString()
        viewLifecycleOwner.lifecycleScope.launch {
            app.navigationRepository.searchPlaces(query)
        }
    }

    private fun observeState() {
        val navRepo = app.navigationRepository
        val spp = app.sppClient
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    navRepo.state.collect { state -> renderState(state) }
                }
                launch {
                    spp.statusText.collect { text ->
                        _binding?.let { b ->
                            val connected = spp.isAuthenticated
                            b.bandPill.text = if (connected) "● Band" else "○ Band"
                            b.bandPill.setBackgroundResource(
                                if (connected) com.bandnav.android.R.drawable.bg_pill_teal
                                else com.bandnav.android.R.drawable.bg_pill_outline
                            )
                            b.bandPill.setTextColor(
                                if (connected) Color.WHITE else Color.rgb(24, 24, 27)
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startAutoStreamIfNeeded() {
        if (streamJob?.isActive == true) return
        val spp = app.sppClient
        val prefs = app.preferences
        val navRepo = app.navigationRepository
        val ble = app.bleManager

        streamJob = viewLifecycleOwner.lifecycleScope.launch {
            while (navRepo.state.value.isNavigating) {
                val s = navRepo.state.value
                val step = s.currentStep
                val center = s.location
                if (center != null && step != null) {
                    if (!spp.isAuthenticated) {
                        spp.ensureConnected(prefs) { msg -> ble.logExternal(msg) }
                    }
                    if (spp.isAuthenticated) {
                        // Do not interleave HUD packets while a map file transfer is in flight.
                        if (!isSendingMap) {
                            val shouldVibrate = step.distanceMeters <= 50.0 && lastVibrateStreet != step.streetName
                            if (shouldVibrate) lastVibrateStreet = step.streetName
                            spp.sendNavVector(
                                speedKmh = s.speedKmh,
                                distance = step.formattedDistance(),
                                street = step.streetName,
                                maneuver = step.maneuver.name,
                                points = emptyList(),
                                vibrate = shouldVibrate,
                                onLog = { msg -> ble.logExternal(msg) }
                            )

                            // Auto-refresh heading-up OSM raster map on start, >=35m movement, or every 25s
                            val now = System.currentTimeMillis()
                            val movedEnough = lastMapCoord?.let { approxMeters(it, center) >= 35.0 } ?: true
                            if (movedEnough || now - lastMapSentMs >= 25_000L) {
                                isSendingMap = true
                                try {
                                    val mapFrame = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        MapFrameRenderer.renderMapBackgroundOnly(center, s.headingDegrees, s.activeRoute, jpegQuality = 30)
                                    }
                                    spp.sendNavFrame(
                                        jpegBytes = mapFrame.jpegBytes,
                                        onLog = { msg -> ble.logExternal(msg) }
                                    )
                                    lastMapCoord = center
                                    lastMapSentMs = now
                                } finally {
                                    isSendingMap = false
                                }
                            }
                        }
                    }
                }
                kotlinx.coroutines.delay(2_000L)
            }
        }
    }

    private fun stopAutoStream() {
        streamJob?.cancel()
        streamJob = null
        lastVibrateStreet = null
        lastMapCoord = null
        lastMapSentMs = 0L
    }

    private fun approxMeters(a: GeoCoord, b: GeoCoord): Double {
        val dLat = (a.latitude - b.latitude) * 111_320.0
        val dLon = (a.longitude - b.longitude) * 111_320.0 * kotlin.math.cos(Math.toRadians(a.latitude))
        return kotlin.math.sqrt(dLat * dLat + dLon * dLon)
    }

    private fun renderState(state: NavUiState) {
        currentPlaces = state.searchResults
        if (state.searchResults.isNotEmpty()) {
            val labels = state.searchResults.map { "${it.name}\n${it.subtitle}" }
            binding.resultsList.adapter = ArrayAdapter(
                requireContext(),
                android.R.layout.simple_list_item_1,
                labels
            )
            binding.resultsList.visibility = View.VISIBLE
        } else {
            binding.resultsList.visibility = View.GONE
        }

        if (state.errorMessage != null) {
            binding.errorBanner.text = state.errorMessage
            binding.errorBanner.visibility = View.VISIBLE
        } else {
            binding.errorBanner.visibility = View.GONE
        }

        state.location?.let { loc ->
            if (!centeredOnce) {
                binding.mapView.controller.setCenter(GeoPoint(loc.latitude, loc.longitude))
                centeredOnce = true
            }
        }

        val step = state.currentStep
        if (step != null && state.isNavigating) {
            binding.hudCard.visibility = View.VISIBLE
            binding.stopButton.visibility = View.VISIBLE
            binding.hudDistance.text = step.formattedDistance()
            binding.hudStreet.text = "${step.maneuver.label} · ${step.streetName}"
            binding.hudSpeed.text = "${state.speedKmh} km/h"
            startAutoStreamIfNeeded()
        } else {
            binding.hudCard.visibility = View.GONE
            binding.stopButton.visibility = View.GONE
            stopAutoStream()
        }

        updateRouteOverlay(state)
    }

    private fun updateRouteOverlay(state: NavUiState) {
        routeOverlay?.let { binding.mapView.overlays.remove(it) }
        routeOverlay = null
        val route = state.activeRoute ?: return
        if (route.geometry.size < 2) return

        val line = Polyline().apply {
            setPoints(route.geometry.map { GeoPoint(it.latitude, it.longitude) })
            outlinePaint.color = Color.rgb(20, 92, 245)
            outlinePaint.strokeWidth = 12f
        }
        binding.mapView.overlays.add(line)
        routeOverlay = line
        binding.mapView.invalidate()
    }

    private fun showBandPreviewSheet() {
        val dialog = BottomSheetDialog(requireContext())
        val sheetBinding = SheetBandPreviewBinding.inflate(layoutInflater)
        dialog.setContentView(sheetBinding.root)

        var lastFrame: RenderedFrame? = null
        val ble = app.bleManager
        val spp = app.sppClient
        val navRepo = app.navigationRepository
        val prefs = app.preferences

        fun renderNow() {
            val s = navRepo.state.value
            val center = s.location ?: GeoCoord(-6.2088, 106.8456)
            sheetBinding.bandPreviewMeta.text = "Memuat peta OSM..."
            viewLifecycleOwner.lifecycleScope.launch {
                val frame = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val mapBg = MapFrameRenderer.renderMapBackgroundOnly(
                        center = center,
                        headingDegrees = s.headingDegrees,
                        route = s.activeRoute,
                        jpegQuality = 55
                    )
                    mapBg
                }
                lastFrame = frame
                sheetBinding.bandPreviewImage.setImageBitmap(frame.bitmap)
                sheetBinding.bandPreviewMeta.text = String.format(
                    Locale.US,
                    "192x490 · OSM JPEG %.1f KB",
                    frame.jpegBytes.size / 1024.0
                )
            }
        }

        renderNow()
        sheetBinding.refreshFrameButton.setOnClickListener { renderNow() }

        sheetBinding.sendFrameButton.setOnClickListener {
            val s = navRepo.state.value
            val speed = if (s.speedKmh > 0) s.speedKmh else 42
            val dist = s.currentStep?.formattedDistance() ?: "50 m"
            val street = s.currentStep?.streetName ?: "Jl. Simpang Pahlawan 2"
            if (spp.isAuthenticated) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val hudReport = spp.sendNavHud(
                        speedKmh = speed,
                        distance = dist,
                        street = street,
                        vibrate = true,
                        onLog = { msg -> ble.logExternal(msg) }
                    )
                    ble.logExternal(hudReport.details)
                }
            } else {
                lastFrame?.let { ble.sendFramePreview(it.jpegBytes) }
            }
            dialog.dismiss()
        }

        sheetBinding.sendMapImageButton.setOnClickListener {
            val s = navRepo.state.value
            val center = s.location ?: GeoCoord(-6.2088, 106.8456)
            val speed = if (s.speedKmh > 0) s.speedKmh else 42
            val dist = s.currentStep?.formattedDistance() ?: "50 m"
            val street = s.currentStep?.streetName ?: "Jl. Simpang Pahlawan 2"
            val maneuver = s.currentStep?.maneuver?.name ?: "TURN_RIGHT"

            viewLifecycleOwner.lifecycleScope.launch {
                val conn = spp.ensureConnected(prefs = prefs) { msg -> ble.logExternal(msg) }
                if (!conn.authenticated) {
                    ble.logExternal(conn.details)
                    return@launch
                }
                // 1. Update native HUD (arrow PNG, distance, street, speed, vibrate)
                spp.sendNavVector(
                    speedKmh = speed,
                    distance = dist,
                    street = street,
                    maneuver = maneuver,
                    points = emptyList(),
                    vibrate = true,
                    onLog = { msg -> ble.logExternal(msg) }
                )
                // 2. Render & push heading-up OSM raster map to internal://files/nav.jpg
                val mapFrame = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    MapFrameRenderer.renderMapBackgroundOnly(center, s.headingDegrees, s.activeRoute, jpegQuality = 30)
                }
                val report = spp.sendNavFrame(
                    jpegBytes = mapFrame.jpegBytes,
                    onLog = { msg -> ble.logExternal(msg) }
                )
                ble.logExternal(report.details)
            }
            dialog.dismiss()
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
    }

    override fun onPause() {
        binding.mapView.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
