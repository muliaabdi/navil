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
    private var currentPlaces: List<PlaceResult> = emptyList()
    private var routeOverlay: Polyline? = null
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
        binding.previewButton.setOnClickListener { showBandPreviewSheet() }
        binding.stopButton.setOnClickListener { app.navigationRepository.stopNavigation() }
    }

    private fun runSearch() {
        val query = binding.searchInput.text.toString()
        viewLifecycleOwner.lifecycleScope.launch {
            app.navigationRepository.searchPlaces(query)
        }
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.navigationRepository.state.collect { state -> renderState(state) }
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
        } else {
            binding.hudCard.visibility = View.GONE
            binding.stopButton.visibility = View.GONE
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

        fun renderNow() {
            val s = app.navigationRepository.state.value
            val center = s.location ?: GeoCoord(-6.2088, 106.8456)
            val frame = MapFrameRenderer.render(
                center = center,
                headingDegrees = s.headingDegrees,
                speedKmh = s.speedKmh,
                route = s.activeRoute,
                step = s.currentStep
            )
            lastFrame = frame
            sheetBinding.bandPreviewImage.setImageBitmap(frame.bitmap)
            sheetBinding.bandPreviewMeta.text = String.format(
                Locale.US,
                "192x490 · JPEG %.1f KB",
                frame.jpegBytes.size / 1024.0
            )
        }

        renderNow()
        sheetBinding.refreshFrameButton.setOnClickListener { renderNow() }
        val ble = app.bleManager
        val spp = app.sppClient
        val navRepo = app.navigationRepository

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
            val pts = MapFrameRenderer.projectRoutePoints(center, s.headingDegrees, s.activeRoute)

            if (spp.isAuthenticated) {
                viewLifecycleOwner.lifecycleScope.launch {
                    val report = spp.sendNavVector(
                        speedKmh = speed,
                        distance = dist,
                        street = street,
                        maneuver = maneuver,
                        points = pts,
                        vibrate = true,
                        onLog = { msg -> ble.logExternal(msg) }
                    )
                    ble.logExternal(report.details)
                }
            } else {
                lastFrame?.let { ble.sendFramePreview(it.jpegBytes) }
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
