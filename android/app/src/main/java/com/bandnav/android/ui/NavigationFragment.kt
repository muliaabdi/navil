package com.bandnav.android.ui

import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bandnav.android.BandNavApplication
import com.bandnav.android.R
import com.bandnav.android.databinding.FragmentNavigationBinding
import com.bandnav.android.databinding.SheetBandPreviewBinding
import com.bandnav.android.model.GeoCoord
import com.bandnav.android.model.NavUiState
import com.bandnav.android.model.PlaceResult
import com.bandnav.android.model.TravelMode
import com.bandnav.android.model.TurnManeuver
import com.bandnav.android.model.formatDistanceMeters
import com.bandnav.android.model.formatHudStatus
import com.bandnav.android.service.BandPreferences
import com.bandnav.android.service.CompassMath
import com.bandnav.android.service.MapFrameRenderer
import com.bandnav.android.service.RenderedFrame
import com.bandnav.android.service.SharedTileModuleProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.overlay.Polyline
import java.util.Locale

class NavigationFragment : Fragment() {
    private var _binding: FragmentNavigationBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication
    private var currentPlaces: List<PlaceResult> = emptyList()
    private var routeOverlay: Polyline? = null
    private var markersOverlay: RouteMarkersOverlay? = null
    private var centeredOnce = false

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
        SharedTileModuleProvider.attachTo(binding.mapView, app.preferences.darkMode)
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
        modeButtons().forEach { (mode, button) ->
            button.setOnClickListener { selectTravelMode(mode) }
        }
        renderTravelMode(app.navigationRepository.travelMode)
        binding.compassLockPill.setOnClickListener {
            val locked = !app.navigationRepository.state.value.northUpLocked
            app.navigationRepository.setNorthUpLocked(locked)
        }
        renderTollPill()
        binding.tollPill.setOnClickListener {
            val avoid = !app.navigationRepository.avoidTolls
            app.appScope.launch { app.navigationRepository.setAvoidTolls(avoid) }
            renderTollPill(avoid)
        }
        binding.altRouteButton.setOnClickListener { app.navigationRepository.useAlternativeRoute() }
        binding.previewButton.setOnClickListener { showBandPreviewSheet() }
        binding.simulateButton.setOnClickListener {
            val navRepo = app.navigationRepository
            if (navRepo.isSimulating.value) {
                navRepo.stopSimulation()
            } else {
                navRepo.startSimulation(app.appScope)
            }
        }
        binding.stopButton.setOnClickListener {
            app.navigationRepository.stopNavigation()
            val spp = app.sppClient
            val ble = app.bleManager
            if (spp.isAuthenticated) {
                viewLifecycleOwner.lifecycleScope.launch {
                    spp.sendNavIdle { msg -> ble.logExternal(msg) }
                    spp.close()
                    ble.logExternal("SPP released so Mi Fitness can reconnect.")
                }
            } else {
                spp.close()
                ble.logExternal("SPP released so Mi Fitness can reconnect.")
            }
        }
        binding.bandPill.setOnClickListener {
            val spp = app.sppClient
            val prefs = app.preferences
            val ble = app.bleManager
            if (spp.isAuthenticated && !app.navigationRepository.state.value.isNavigating) {
                spp.close()
                ble.logExternal("SPP released manually for Mi Fitness.")
                return@setOnClickListener
            }
            viewLifecycleOwner.lifecycleScope.launch {
                val report = spp.ensureConnected(prefs) { msg -> ble.logExternal(msg) }
                ble.logExternal(report.details)
            }
        }
    }

    private fun modeButtons() = listOf(
        TravelMode.MOTOR to binding.modeMotorPill,
        TravelMode.CAR to binding.modeCarPill,
        TravelMode.BIKE to binding.modeBikePill,
        TravelMode.HIKE to binding.modeHikePill,
        TravelMode.WALK to binding.modeWalkPill
    )

    private fun selectTravelMode(mode: TravelMode) {
        renderTravelMode(mode)
        // App scope: the recalculation must finish even if the user switches tabs.
        app.appScope.launch { app.navigationRepository.setTravelMode(mode) }
    }

    private fun renderTravelMode(selected: TravelMode) {
        modeButtons().forEach { (mode, button) ->
            button.isSelected = mode == selected
        }
        binding.tollPill.visibility = if (selected == TravelMode.CAR) View.VISIBLE else View.GONE
    }

    private fun renderTollPill(avoid: Boolean = app.navigationRepository.avoidTolls) {
        binding.tollPill.setText(if (avoid) R.string.tolls_avoided else R.string.tolls_allowed)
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
                    navRepo.isSimulating.collect { active ->
                        _binding?.simulateButton?.setText(
                            if (active) R.string.stop_sim else R.string.simulate_nav
                        )
                    }
                }
                launch {
                    spp.statusText.collect { _ ->
                        _binding?.let { b ->
                            val connected = spp.isAuthenticated
                            b.bandPill.text = if (connected) "● Band" else "○ Band"
                            b.bandPill.setBackgroundResource(
                                if (connected) R.drawable.bg_pill_teal
                                else R.drawable.bg_pill_outline
                            )
                            val ink = ContextCompat.getColor(requireContext(), R.color.navil_ink)
                            b.bandPill.setTextColor(
                                if (connected) Color.WHITE else ink
                            )
                        }
                    }
                }
            }
        }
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
            if (!centeredOnce || state.isNavigating) {
                binding.mapView.controller.setCenter(GeoPoint(loc.latitude, loc.longitude))
                centeredOnce = true
            }
        }

        binding.compassLockPill.setText(
            if (state.northUpLocked) R.string.compass_north_up else R.string.compass_heading_up
        )
        binding.compassLockPill.setBackgroundResource(
            if (state.northUpLocked) R.drawable.bg_pill_outline else R.drawable.bg_pill_teal
        )
        binding.compassLockPill.setTextColor(
            if (state.northUpLocked) {
                ContextCompat.getColor(requireContext(), R.color.navil_ink)
            } else {
                Color.WHITE
            }
        )

        val targetOrientation = if (state.northUpLocked || !state.isNavigating) 0f else -state.headingDegrees
        if (
            (targetOrientation == 0f && binding.mapView.mapOrientation != 0f) ||
            CompassMath.angularDeltaDegrees(binding.mapView.mapOrientation, targetOrientation) >= 0.5f
        ) {
            binding.mapView.mapOrientation = targetOrientation
        }

        val routeDest = state.activeRoute?.destinationName
        if (!routeDest.isNullOrBlank() && binding.searchInput.text.isNullOrBlank()) {
            binding.searchInput.setText(routeDest)
        }

        val alternative = state.activeRoute?.alternatives?.firstOrNull()
        binding.altRouteButton.visibility =
            if (alternative != null && state.isNavigating) View.VISIBLE else View.GONE
        alternative?.let {
            binding.altRouteButton.text = getString(
                R.string.alt_route,
                (it.totalDurationSeconds / 60).toInt(),
                formatDistanceMeters(it.totalDistanceMeters)
            )
        }

        val step = state.currentStep
        if (step != null && state.isNavigating) {
            binding.hudCard.visibility = View.VISIBLE
            binding.stopButton.visibility = View.VISIBLE
            binding.hudDistance.text = step.formattedDistance()
            binding.hudStreet.text = if (state.isRerouting) {
                "Rerouting... · ${step.streetName}"
            } else {
                "${step.maneuver.label} · ${step.streetName}"
            }
            val hudStatus = formatHudStatus(
                etaSeconds = state.etaSeconds,
                remainingMeters = state.remainingDistanceMeters,
                isOffRoute = state.isOffRoute,
                offRouteMeters = state.offRouteMeters
            )
            if (hudStatus.isNotEmpty()) {
                binding.hudMeta.text = hudStatus
                binding.hudMeta.setTextColor(
                    ContextCompat.getColor(
                        requireContext(),
                        if (state.isOffRoute) R.color.navil_danger else R.color.navil_teal
                    )
                )
                binding.hudMeta.visibility = View.VISIBLE
            } else {
                binding.hudMeta.visibility = View.GONE
            }
            binding.hudSpeed.text = "${state.speedKmh} km/h"
            binding.hudArrow.setImageResource(step.maneuver.arrowIcon())
        } else {
            binding.hudCard.visibility = View.GONE
            binding.hudMeta.visibility = View.GONE
            binding.stopButton.visibility = View.GONE
        }

        updateRouteOverlay(state)
    }

    private fun updateRouteOverlay(state: NavUiState) {
        val overlays = binding.mapView.overlays
        listOfNotNull(routeOverlay, markersOverlay).forEach { overlays.remove(it) }

        val geometry = state.activeRoute?.geometry.orEmpty()
        routeOverlay = geometry.takeIf { it.size > 1 }?.let { points ->
            Polyline().apply {
                setPoints(points.map { GeoPoint(it.latitude, it.longitude) })
                outlinePaint.color = ContextCompat.getColor(requireContext(), R.color.navil_teal)
                outlinePaint.strokeWidth = 8f * markerScale
                outlinePaint.strokeCap = Paint.Cap.ROUND
                outlinePaint.strokeJoin = Paint.Join.ROUND
            }.also { overlays.add(it) }
        }
        markersOverlay = RouteMarkersOverlay(geometry, state.location, state.headingDegrees, markerScale)
            .also { overlays.add(it) }
        binding.mapView.invalidate()
    }

    private val markerScale get() = resources.displayMetrics.density * 1.2f

    private fun TurnManeuver.arrowIcon(): Int = when (this) {
        TurnManeuver.STRAIGHT -> R.drawable.nav_straight
        TurnManeuver.TURN_LEFT -> R.drawable.nav_left
        TurnManeuver.TURN_RIGHT -> R.drawable.nav_right
        TurnManeuver.SLIGHT_LEFT -> R.drawable.nav_slight_left
        TurnManeuver.SLIGHT_RIGHT -> R.drawable.nav_slight_right
        TurnManeuver.U_TURN -> R.drawable.nav_uturn
        TurnManeuver.ARRIVE -> R.drawable.nav_arrive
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

        fun renderSegment(jpegQuality: Int): RenderedFrame {
            val s = navRepo.state.value
            return MapFrameRenderer.renderDarkSegmentMap(
                center = s.location ?: GeoCoord(-6.2088, 106.8456),
                headingDegrees = s.headingDegrees,
                route = s.activeRoute,
                landscape = prefs.bandOrientation == BandPreferences.ORIENTATION_LANDSCAPE,
                jpegQuality = jpegQuality
            )
        }

        suspend fun sendArrow(vibrate: Boolean) {
            val s = navRepo.state.value
            val report = spp.sendNavVector(
                speedKmh = if (s.speedKmh > 0) s.speedKmh else 42,
                distance = s.currentStep?.formattedDistance() ?: "50 m",
                street = s.currentStep?.streetName ?: "Jl. Simpang Pahlawan 2",
                maneuver = s.currentStep?.maneuver?.name ?: "TURN_RIGHT",
                vibrate = vibrate,
                orientation = prefs.bandOrientation,
                onLog = { msg -> ble.logExternal(msg) }
            )
            ble.logExternal(report.details)
        }

        fun renderNow() {
            sheetBinding.bandPreviewMeta.text = "Loading map..."
            viewLifecycleOwner.lifecycleScope.launch {
                val frame = withContext(Dispatchers.IO) { renderSegment(jpegQuality = 55) }
                lastFrame = frame
                sheetBinding.bandPreviewImage.setImageBitmap(frame.bitmap)
                sheetBinding.bandPreviewMeta.text = String.format(
                    Locale.US,
                    "%dx%d · JPEG %.1f KB",
                    frame.bitmap.width,
                    frame.bitmap.height,
                    frame.jpegBytes.size / 1024.0
                )
            }
        }

        renderNow()
        sheetBinding.refreshFrameButton.setOnClickListener { renderNow() }

        sheetBinding.sendFrameButton.setOnClickListener {
            if (spp.isAuthenticated) {
                viewLifecycleOwner.lifecycleScope.launch { sendArrow(vibrate = true) }
            } else {
                lastFrame?.let { ble.sendFramePreview(it.jpegBytes) }
            }
            dialog.dismiss()
        }

        sheetBinding.sendMapImageButton.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val conn = spp.ensureConnected(prefs = prefs) { msg -> ble.logExternal(msg) }
                if (!conn.authenticated) {
                    ble.logExternal(conn.details)
                    return@launch
                }
                val mapFrame = withContext(Dispatchers.IO) { renderSegment(jpegQuality = 36) }
                val report = spp.sendNavFrame(
                    jpegBytes = mapFrame.jpegBytes,
                    onLog = { msg -> ble.logExternal(msg) }
                )
                ble.logExternal(report.details)
                sendArrow(vibrate = true)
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
