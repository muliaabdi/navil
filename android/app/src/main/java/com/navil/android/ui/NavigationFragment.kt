package com.navil.android.ui

import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.navil.android.BandNavApplication
import com.navil.android.R
import com.navil.android.data.CctvRecord
import com.navil.android.data.FloodStation
import com.navil.android.data.MyRoutesClient
import com.navil.android.data.RouteWeatherResponse
import com.navil.android.data.SavedPlacesModel
import com.navil.android.data.TripHistoryManager
import com.navil.android.data.TripRecord
import com.navil.android.data.TripRecorder
import java.io.File
import com.navil.android.databinding.FragmentNavigationBinding
import com.navil.android.databinding.SheetBandPreviewBinding
import com.navil.android.model.GeoCoord
import com.navil.android.model.NavUiState
import com.navil.android.model.PlaceResult
import com.navil.android.model.TravelMode
import com.navil.android.model.TurnManeuver
import com.navil.android.model.formatDistanceMeters
import com.navil.android.model.formatHudStatus
import com.navil.android.service.BandPreferences
import com.navil.android.service.CompassMath
import com.navil.android.service.MapFrameRenderer
import com.navil.android.service.RenderedFrame
import com.navil.android.service.SharedTileModuleProvider
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import org.osmdroid.views.overlay.infowindow.InfoWindow
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class NavigationFragment : Fragment() {
    private var _binding: FragmentNavigationBinding? = null
    private val binding get() = _binding!!

    private val app get() = requireActivity().application as BandNavApplication
    private var currentPlaces: List<PlaceResult> = emptyList()
    private var lastSearchLabels: List<String> = emptyList()
    private var lastRouteGeometry: List<GeoCoord> = emptyList()
    private var lastTrafficLayerShown: Boolean = true
    private var routeOverlays: MutableList<Polyline> = mutableListOf()
    private var floodMarkers: MutableList<Marker> = mutableListOf()
    private var cctvMarkers: MutableList<Marker> = mutableListOf()
    private var markersOverlay: RouteMarkersOverlay? = null
    private var sharedMarkerOverlay: Marker? = null
    private var lastSharedMarker: PlaceResult? = null
    private var weatherData: RouteWeatherResponse? = null
    private var floodStations: List<FloodStation> = emptyList()
    private var cctvRecords: List<CctvRecord> = emptyList()
    private var filteredCctvRecords: List<CctvRecord> = emptyList()
    private var lastCctvRouteGeometry: List<GeoCoord> = emptyList()
    private var lastCctvShown: Boolean = false
    private var weatherFetchJob: Job? = null
    private var floodFetchJob: Job? = null
    private var cctvFetchJob: Job? = null
    private var lastWeatherRouteKey: String? = null
    private var centeredOnce = false
    private var pendingAddStop = false
    private var defaultSearchHint: CharSequence? = null
    private val arrivalFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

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
        defaultSearchHint = binding.searchInput.hint
        val surfaceColor = ContextCompat.getColor(requireContext(), R.color.navil_surface)
        val pillRadius = 999f * resources.displayMetrics.density
        binding.searchPillContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = pillRadius
            setColor(surfaceColor)
        }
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
            onSearchResultPicked(place)
        }
        binding.resultsList.setOnItemLongClickListener { _, _, position, _ ->
            val place = currentPlaces.getOrNull(position) ?: return@setOnItemLongClickListener false
            if (app.navigationRepository.state.value.activeDestination != null) {
                addStopPlace(place)
                true
            } else {
                false
            }
        }
        binding.homeChip.setOnClickListener { onSlotChipClick(isHome = true) }
        binding.homeChip.setOnLongClickListener { onSlotChipLongClick(isHome = true); true }
        binding.workChip.setOnClickListener { onSlotChipClick(isHome = false) }
        binding.workChip.setOnLongClickListener { onSlotChipLongClick(isHome = false); true }
        binding.favoritesChip.setOnClickListener { showFavoritesDialog() }
        binding.recentChip.setOnClickListener { showRecentsDialog() }
        binding.addStopChip.setOnClickListener {
            pendingAddStop = true
            binding.searchInput.text?.clear()
            binding.searchInput.hint = "Search stop to add..."
            binding.searchInput.requestFocus()
        }
        binding.savePlaceButton.setOnClickListener {
            val dest = app.navigationRepository.state.value.activeDestination ?: return@setOnClickListener
            app.navigationRepository.savedPlacesStore.toggleFavorite(dest)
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
        setupMyRoutesLayerChips()
        binding.altRouteButton.setOnClickListener { app.navigationRepository.useAlternativeRoute() }
        binding.recordTripButton.setOnClickListener { toggleTripRecording() }
        binding.tripHistoryButton.setOnClickListener { toggleHistoryExpanded() }
        setupSheetHandlePullUp()
        updateRecordButton()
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
        val ctx = context ?: return
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val selectedBg = Color.parseColor(if (isNight) "#F4F4F5" else "#0B0B0D")
        val selectedFg = Color.parseColor(if (isNight) "#0B0B0D" else "#FFFFFF")
        val unselectedBg = ContextCompat.getColor(ctx, R.color.navil_surface)
        val unselectedFg = ContextCompat.getColor(ctx, R.color.navil_ink)
        val radius = 999f * resources.displayMetrics.density
        modeButtons().forEach { (mode, button) ->
            val isSelected = mode == selected
            button.isSelected = isSelected
            button.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radius
                setColor(if (isSelected) selectedBg else unselectedBg)
            }
            val fg = if (isSelected) selectedFg else unselectedFg
            for (i in 0 until button.childCount) {
                when (val child = button.getChildAt(i)) {
                    is ImageView -> child.setColorFilter(fg)
                    is TextView -> child.setTextColor(fg)
                }
            }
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
                    navRepo.savedPlacesStore.state.collect { saved ->
                        renderSavedPlaces(saved, navRepo.state.value)
                    }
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
                        val ctx = context ?: return@collect
                        _binding?.let { b ->
                            val connected = spp.isAuthenticated
                            b.bandPill.text = if (connected) "Band connected" else "Band offline"
                            b.bandPill.setBackgroundResource(
                                if (connected) R.drawable.bg_navil_pill_success
                                else R.drawable.bg_navil_pill_secondary
                            )
                            b.bandPill.setTextColor(
                                ContextCompat.getColor(
                                    ctx,
                                    if (connected) R.color.navil_success else R.color.navil_ink
                                )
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
            if (labels != lastSearchLabels) {
                lastSearchLabels = labels
                val ctx = context ?: return
                binding.resultsList.adapter = ArrayAdapter(
                    ctx,
                    android.R.layout.simple_list_item_1,
                    labels
                )
            }
            binding.resultsList.visibility = View.VISIBLE
        } else {
            lastSearchLabels = emptyList()
            binding.resultsList.visibility = View.GONE
        }

        binding.searchLoadingPill.visibility = if (state.isSearching) View.VISIBLE else View.GONE

        if (state.errorMessage != null) {
            binding.errorBanner.text = state.errorMessage
            binding.errorBanner.visibility = View.VISIBLE
        } else {
            binding.errorBanner.visibility = View.GONE
        }

        state.location?.let { loc ->
            if (!centeredOnce || state.isNavigating) {
                if (state.sharedMarker == null || state.isNavigating) {
                    binding.mapView.controller.setCenter(GeoPoint(loc.latitude, loc.longitude))
                    centeredOnce = true
                }
            }
        }
        updateSharedMarkerOverlay(state.sharedMarker, state.isNavigating)

        binding.compassLockPill.setText(
            if (state.northUpLocked) R.string.compass_north_up else R.string.compass_heading_up
        )
        binding.compassLockPill.setBackgroundResource(
            if (state.northUpLocked) R.drawable.bg_navil_pill_secondary else R.drawable.bg_navil_pill_primary
        )
        binding.compassLockPill.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (state.northUpLocked) R.color.navil_ink else R.color.navil_on_primary
            )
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
        val activeNav = step != null && state.isNavigating
        binding.searchCard.visibility = if (activeNav) View.GONE else View.VISIBLE
        binding.secondaryToolsRow.visibility = if (activeNav) View.GONE else View.VISIBLE
        if (activeNav) {
            if (isHistoryExpanded || binding.navBottomSheet.expansionFraction > 0f) {
                binding.navBottomSheet.setExpanded(false, animate = false)
            }
            binding.resultsList.visibility = View.GONE
            binding.hudCard.visibility = View.VISIBLE
            binding.etaCard.visibility = View.VISIBLE
            binding.stopButton.visibility = View.VISIBLE
            binding.hudDistance.text = step!!.formattedDistance()
            binding.hudStreet.text = if (state.isRerouting) {
                "Rerouting... · ${step.streetName}"
            } else {
                "${step.maneuver.label} · ${step.streetName}"
            }
            if (state.isOffRoute) {
                val hudStatus = formatHudStatus(
                    etaSeconds = state.etaSeconds,
                    remainingMeters = state.remainingDistanceMeters,
                    isOffRoute = true,
                    offRouteMeters = state.offRouteMeters
                )
                binding.hudMeta.text = hudStatus
                binding.hudMeta.setTextColor(ContextCompat.getColor(requireContext(), R.color.navil_danger))
                binding.hudMeta.visibility = View.VISIBLE
            } else {
                binding.hudMeta.visibility = View.GONE
            }
            val remainingMeters = state.remainingDistanceMeters.coerceAtLeast(0.0)
            val etaSeconds = state.etaSeconds.coerceAtLeast(0.0)
            val arrivalMs = System.currentTimeMillis() + (etaSeconds * 1000.0).toLong()
            val etaMins = ((etaSeconds + 30.0) / 60.0).toInt().coerceAtLeast(if (remainingMeters > 20.0) 1 else 0)
            binding.etaArrivalTime.text = arrivalFormat.format(Date(arrivalMs))
            binding.etaMinutes.text = etaMins.toString()
            if (remainingMeters >= 1000.0) {
                binding.etaDistanceValue.text = String.format(Locale.US, "%.1f", remainingMeters / 1000.0)
                binding.etaDistanceUnit.text = "km"
            } else {
                binding.etaDistanceValue.text = remainingMeters.roundToInt().toString()
                binding.etaDistanceUnit.text = "m"
            }
            val totalMeters = state.activeRoute?.totalDistanceMeters ?: 0.0
            val progressPct = if (totalMeters > 0.0) {
                (((totalMeters - remainingMeters) / totalMeters) * 100.0).toInt().coerceIn(0, 100)
            } else {
                0
            }
            binding.etaProgressBar.progress = progressPct
            binding.hudSpeed.text = "${state.speedKmh} km/h"
            binding.hudArrow.setImageResource(step.maneuver.arrowIcon())
            val next = state.nextStep
            if (next != null) {
                val exitSuffix = if (next.roundaboutExit > 0) " (exit ${next.roundaboutExit})" else ""
                binding.hudNextTurn.text = "Then: ${next.maneuver.label}$exitSuffix · ${next.formattedDistance()}"
                binding.hudNextTurn.visibility = View.VISIBLE
            } else {
                binding.hudNextTurn.visibility = View.GONE
            }
        } else {
            binding.hudCard.visibility = View.GONE
            binding.etaCard.visibility = View.GONE
            binding.hudMeta.visibility = View.GONE
            binding.hudNextTurn.visibility = View.GONE
            binding.stopButton.visibility = View.GONE
        }

        renderSavedPlaces(app.navigationRepository.savedPlacesStore.state.value, state)
        renderViaStops(state)
        binding.addStopChip.visibility =
            if ((state.activeDestination != null && state.isNavigating) || state.viaPoints.isNotEmpty()) {
                View.VISIBLE
            } else {
                View.GONE
            }

        updateRouteOverlay(state)
        refreshMyRoutesLayers(state)
    }

    private fun onSearchResultPicked(place: PlaceResult) {
        if (pendingAddStop) {
            pendingAddStop = false
            binding.searchInput.hint = defaultSearchHint
            addStopPlace(place)
            return
        }
        val hasActiveDest = app.navigationRepository.state.value.activeDestination != null
        if (!hasActiveDest) {
            routeToPlace(place)
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(place.name)
            .setItems(arrayOf("Route here", "Add as stop")) { _, which ->
                if (which == 0) routeToPlace(place) else addStopPlace(place)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun routeToPlace(place: PlaceResult) {
        pendingAddStop = false
        binding.searchInput.hint = defaultSearchHint
        binding.searchInput.setText(place.name)
        viewLifecycleOwner.lifecycleScope.launch {
            app.navigationRepository.startRouteTo(place)
        }
    }

    private fun addStopPlace(place: PlaceResult) {
        binding.searchInput.text?.clear()
        app.appScope.launch {
            app.navigationRepository.addViaStop(place)
        }
    }

    private fun onSlotChipClick(isHome: Boolean) {
        val label = if (isHome) "Home" else "Work"
        val saved = app.navigationRepository.savedPlacesStore.state.value
        val existing = if (isHome) saved.home else saved.work
        if (existing != null) {
            routeToPlace(existing)
            return
        }
        showAssignSlotDialog(label = label, isHome = isHome, hasExisting = false)
    }

    private fun onSlotChipLongClick(isHome: Boolean) {
        val label = if (isHome) "Home" else "Work"
        val saved = app.navigationRepository.savedPlacesStore.state.value
        val existing = if (isHome) saved.home else saved.work
        showAssignSlotDialog(label = label, isHome = isHome, hasExisting = existing != null)
    }

    private fun showAssignSlotDialog(label: String, isHome: Boolean, hasExisting: Boolean) {
        val navState = app.navigationRepository.state.value
        val store = app.navigationRepository.savedPlacesStore
        val options = mutableListOf<Pair<String, () -> Unit>>()
        navState.activeDestination?.let { dest ->
            options += "Save active destination (${dest.name})" to {
                if (isHome) store.setHome(dest) else store.setWork(dest)
            }
        }
        navState.location?.let { loc ->
            val current = PlaceResult(label, "Saved from current location", loc)
            options += "Save current location" to {
                if (isHome) store.setHome(current) else store.setWork(current)
            }
        }
        options += "Search place" to {
            binding.searchInput.requestFocus()
        }
        if (hasExisting) {
            options += "Clear $label" to {
                if (isHome) store.setHome(null) else store.setWork(null)
            }
        }
        AlertDialog.Builder(requireContext())
            .setTitle(if (hasExisting) "Edit $label" else "Set $label")
            .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                options[which].second()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFavoritesDialog() {
        val store = app.navigationRepository.savedPlacesStore
        val favorites = store.state.value.favorites
        if (favorites.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle("Favorites")
                .setMessage("No favorite places yet. Tap Save while navigating to add one.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = favorites.map { "${it.name} · ${it.subtitle}" }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("Favorites")
            .setItems(labels) { _, which -> routeToPlace(favorites[which]) }
            .setNeutralButton("Remove...") { _, _ ->
                AlertDialog.Builder(requireContext())
                    .setTitle("Remove favorite")
                    .setItems(favorites.map { it.name }.toTypedArray()) { _, which ->
                        store.removeFavorite(favorites[which])
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showRecentsDialog() {
        val store = app.navigationRepository.savedPlacesStore
        val recents = store.state.value.recents
        if (recents.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle("Recent")
                .setMessage("No recent destinations yet.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = recents.map { "${it.name} · ${it.subtitle}" }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("Recent")
            .setItems(labels) { _, which -> routeToPlace(recents[which]) }
            .setNeutralButton("Clear") { _, _ -> store.clearRecents() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun renderSavedPlaces(saved: SavedPlacesModel, state: NavUiState) {
        val b = _binding ?: return
        val ctx = context ?: return
        b.homeChip.text = if (saved.home != null) "Home ✓" else "Home"
        b.workChip.text = if (saved.work != null) "Work ✓" else "Work"
        b.favoritesChip.text = if (saved.favorites.isNotEmpty()) {
            "Favorites (${saved.favorites.size})"
        } else {
            "Favorites"
        }
        val dest = state.activeDestination
        if (dest != null && state.isNavigating) {
            val isFav = saved.isFavorite(dest)
            b.savePlaceButton.visibility = View.VISIBLE
            b.savePlaceButton.text = if (isFav) "Saved" else "Save"
            b.savePlaceButton.setBackgroundResource(
                if (isFav) R.drawable.bg_navil_pill_primary else R.drawable.bg_navil_pill_secondary
            )
            b.savePlaceButton.setTextColor(
                ContextCompat.getColor(ctx, if (isFav) R.color.navil_on_primary else R.color.navil_ink)
            )
        } else {
            b.savePlaceButton.visibility = View.GONE
        }
    }

    private fun renderViaStops(state: NavUiState) {
        val b = _binding ?: return
        val ctx = context ?: return
        val container = b.viaStopsContainer
        container.removeAllViews()
        if (state.viaPoints.isEmpty()) {
            b.viaStopsRow.visibility = View.GONE
            return
        }
        b.viaStopsRow.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (5 * density).toInt()
        val gap = (6 * density).toInt()
        val ink = ContextCompat.getColor(ctx, R.color.navil_ink)
        state.viaPoints.forEachIndexed { index, stop ->
            val chip = TextView(ctx).apply {
                text = "Stop ${index + 1} · ${stop.name} ×"
                textSize = 11f
                setTextColor(ink)
                setBackgroundResource(R.drawable.bg_navil_pill_secondary)
                setPadding(padH, padV, padH, padV)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    app.appScope.launch { app.navigationRepository.removeViaStop(index) }
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (index > 0) marginStart = gap
            }
            container.addView(chip, lp)
        }
    }

    private fun updateRouteOverlay(state: NavUiState) {
        val ctx = context ?: return
        val overlays = binding.mapView.overlays
        val route = state.activeRoute
        val geometry = route?.geometry.orEmpty()
        val showTraffic = app.preferences.showTrafficLayer && route?.trafficSegments?.isNotEmpty() == true
        if (geometry != lastRouteGeometry || showTraffic != lastTrafficLayerShown) {
            lastRouteGeometry = geometry
            lastTrafficLayerShown = showTraffic
            routeOverlays.forEach { overlays.remove(it) }
            routeOverlays.clear()
            if (showTraffic && route != null) {
                route.trafficSegments.forEach { seg ->
                    if (seg.coordinates.size > 1) {
                        val color = runCatching { Color.parseColor(seg.colorHex) }
                            .getOrElse { ContextCompat.getColor(ctx, R.color.navil_primary) }
                        val line = buildRoutePolyline(seg.coordinates, color)
                        routeOverlays.add(line)
                        overlays.add(0, line)
                    }
                }
            } else if (geometry.size > 1) {
                val line = buildRoutePolyline(geometry, ContextCompat.getColor(ctx, R.color.navil_primary))
                routeOverlays.add(line)
                overlays.add(0, line)
            }
        }
        val marker = markersOverlay ?: RouteMarkersOverlay(scale = markerScale).also {
            markersOverlay = it
            overlays.add(it)
        }
        marker.update(geometry, state.location, state.headingDegrees)
        binding.mapView.invalidate()
    }

    private fun updateSharedMarkerOverlay(shared: PlaceResult?, isNavigating: Boolean) {
        val overlays = binding.mapView.overlays
        if (shared == null) {
            sharedMarkerOverlay?.let {
                it.closeInfoWindow()
                overlays.remove(it)
            }
            sharedMarkerOverlay = null
            lastSharedMarker = null
            return
        }
        val existing = sharedMarkerOverlay
        if (shared == lastSharedMarker && existing != null) {
            if (isNavigating && existing.isInfoWindowShown) {
                existing.closeInfoWindow()
                binding.mapView.invalidate()
            } else if (!isNavigating && !existing.isInfoWindowShown) {
                binding.mapView.controller.setCenter(existing.position)
                existing.showInfoWindow()
                binding.mapView.invalidate()
            }
            return
        }
        lastSharedMarker = shared
        existing?.let {
            it.closeInfoWindow()
            overlays.remove(it)
        }
        val ctx = context ?: return
        val point = GeoPoint(shared.coord.latitude, shared.coord.longitude)
        val overlay = Marker(binding.mapView).apply {
            position = point
            icon = ContextCompat.getDrawable(ctx, R.drawable.ic_shared_place_pin)
            // Anchor teardrop tip (y≈40/46) onto the coordinate.
            setAnchor(Marker.ANCHOR_CENTER, 40f / 46f)
            setInfoWindowAnchor(Marker.ANCHOR_CENTER, 0.05f)
            infoWindow = SharedPlaceInfoWindow(
                mapView = binding.mapView,
                place = shared,
                onNavigate = { onSearchResultPicked(shared) },
                onDismiss = { app.navigationRepository.clearSharedMarker() }
            )
            setOnMarkerClickListener { clicked, _ ->
                if (clicked.isInfoWindowShown) {
                    onSearchResultPicked(shared)
                } else {
                    clicked.showInfoWindow()
                }
                true
            }
        }
        overlays.add(overlay)
        sharedMarkerOverlay = overlay
        if (!isNavigating) {
            binding.mapView.controller.setCenter(point)
            if (binding.mapView.zoomLevelDouble < 15.0) {
                binding.mapView.controller.setZoom(16.0)
            }
            overlay.showInfoWindow()
            centeredOnce = true
        }
        binding.mapView.invalidate()
    }

    private fun buildRoutePolyline(points: List<GeoCoord>, color: Int): Polyline =
        Polyline().apply {
            setPoints(points.map { GeoPoint(it.latitude, it.longitude) })
            outlinePaint.color = color
            outlinePaint.strokeWidth = 8f * markerScale
            outlinePaint.strokeCap = Paint.Cap.ROUND
            outlinePaint.strokeJoin = Paint.Join.ROUND
        }

    private fun setupMyRoutesLayerChips() {
        val prefs = app.preferences
        binding.layerTrafficChip.setOnClickListener {
            prefs.showTrafficLayer = !prefs.showTrafficLayer
            listOf(
            binding.layerTrafficChip,
            binding.layerWeatherChip,
            binding.layerFloodChip,
            binding.layerCctvChip,
            binding.recordTripButton,
            binding.tripHistoryButton,
            binding.previewButton,
            binding.simulateButton,
            binding.stopButton
        ).forEach { applyPressScale(it) }
        renderMyRoutesChips(app.navigationRepository.state.value)
            updateRouteOverlay(app.navigationRepository.state.value)
        }
        binding.layerWeatherChip.setOnClickListener {
            prefs.showWeatherLayer = !prefs.showWeatherLayer
            val state = app.navigationRepository.state.value
            renderMyRoutesChips(state)
            refreshMyRoutesLayers(state)
        }
        binding.layerFloodChip.setOnClickListener {
            val state = app.navigationRepository.state.value
            if (prefs.showFloodLayer && floodStations.isNotEmpty()) {
                showFloodStationsSheet(state)
            } else {
                prefs.showFloodLayer = !prefs.showFloodLayer
                renderMyRoutesChips(state)
                refreshMyRoutesLayers(state)
            }
        }
        binding.layerFloodChip.setOnLongClickListener {
            prefs.showFloodLayer = !prefs.showFloodLayer
            val state = app.navigationRepository.state.value
            renderMyRoutesChips(state)
            refreshMyRoutesLayers(state)
            true
        }
        binding.layerCctvChip.setOnClickListener {
            prefs.showCctvLayer = !prefs.showCctvLayer
            val state = app.navigationRepository.state.value
            renderMyRoutesChips(state)
            refreshMyRoutesLayers(state)
        }
        listOf(
            binding.layerTrafficChip,
            binding.layerWeatherChip,
            binding.layerFloodChip,
            binding.layerCctvChip,
            binding.recordTripButton,
            binding.tripHistoryButton,
            binding.previewButton,
            binding.simulateButton,
            binding.stopButton
        ).forEach { applyPressScale(it) }
        renderMyRoutesChips(app.navigationRepository.state.value)
    }

    private fun renderMyRoutesChips(state: NavUiState) {
        val b = _binding ?: return
        val ctx = context ?: return
        val prefs = app.preferences

        val route = state.activeRoute
        val trafficLabel = if (prefs.showTrafficLayer && route?.hasLiveTraffic == true && route.typicalDurationSeconds != null) {
            val deltaMin = ((route.totalDurationSeconds - route.typicalDurationSeconds) / 60.0).toInt()
            if (deltaMin > 0) "Traffic +${deltaMin}m" else "Traffic"
        } else "Traffic"
        b.layerTrafficChip.text = trafficLabel
        styleLayerChip(b.layerTrafficChip, prefs.showTrafficLayer, ctx)

        val destWeather = weatherData?.checkpoints?.lastOrNull()
        val weatherLabel = if (prefs.showWeatherLayer && destWeather?.temperature != null) {
            "Weather ${destWeather.temperature.toInt()}°"
        } else "Weather"
        b.layerWeatherChip.text = weatherLabel
        styleLayerChip(b.layerWeatherChip, prefs.showWeatherLayer, ctx)

        val nearAlerts = if (route != null) {
            MyRoutesClient.filterFloodStationsNearRoute(floodStations, route.geometry)
                .count { it.first.isAlert }
        } else 0
        b.layerFloodChip.text = if (nearAlerts > 0) "Flood ($nearAlerts)" else "Flood"
        if (nearAlerts > 0 && prefs.showFloodLayer) {
            b.layerFloodChip.setBackgroundResource(R.drawable.bg_button_danger)
            b.layerFloodChip.setTextColor(ContextCompat.getColor(ctx, R.color.navil_on_danger))
        } else {
            styleLayerChip(b.layerFloodChip, prefs.showFloodLayer, ctx)
        }

        styleLayerChip(b.layerCctvChip, prefs.showCctvLayer, ctx)
    }

    private fun styleLayerChip(chip: TextView, active: Boolean, ctx: android.content.Context) {
        chip.setBackgroundResource(if (active) R.drawable.bg_pill_teal else R.drawable.bg_pill_outline)
        chip.setTextColor(ContextCompat.getColor(ctx, if (active) R.color.navil_on_teal else R.color.navil_ink))
    }

    private fun refreshMyRoutesLayers(state: NavUiState) {
        val prefs = app.preferences
        val route = state.activeRoute

        if (prefs.myRoutesEnabled && prefs.showWeatherLayer && route != null && route.geometry.isNotEmpty()) {
            val key = "${route.geometry.first().latitude.toInt()},${route.geometry.last().latitude.toInt()},${route.geometry.size}"
            if (key != lastWeatherRouteKey && weatherFetchJob?.isActive != true) {
                lastWeatherRouteKey = key
                weatherFetchJob = viewLifecycleOwner.lifecycleScope.launch {
                    val checkpoints = MyRoutesClient.buildWeatherCheckpoints(route)
                    val result = withContext(Dispatchers.IO) { app.myRoutesClient.fetchWeather(checkpoints) }
                    if (result != null) {
                        weatherData = result
                        renderWeatherStrip(state)
                        renderMyRoutesChips(state)
                    }
                }
            }
        }
        renderWeatherStrip(state)

        if (prefs.myRoutesEnabled && prefs.showFloodLayer) {
            if (floodStations.isEmpty() && floodFetchJob?.isActive != true) {
                floodFetchJob = viewLifecycleOwner.lifecycleScope.launch {
                    val fetched = withContext(Dispatchers.IO) { app.myRoutesClient.fetchFloodStations() }
                    if (fetched != null) {
                        floodStations = fetched
                        renderFloodMarkers(app.navigationRepository.state.value)
                        listOf(
            binding.layerTrafficChip,
            binding.layerWeatherChip,
            binding.layerFloodChip,
            binding.layerCctvChip,
            binding.recordTripButton,
            binding.tripHistoryButton,
            binding.previewButton,
            binding.simulateButton,
            binding.stopButton
        ).forEach { applyPressScale(it) }
        renderMyRoutesChips(app.navigationRepository.state.value)
                    }
                }
            } else {
                renderFloodMarkers(state)
            }
        } else {
            clearMarkers(floodMarkers)
        }

        if (prefs.myRoutesEnabled && prefs.showCctvLayer) {
            if (cctvRecords.isEmpty() && cctvFetchJob?.isActive != true) {
                cctvFetchJob = viewLifecycleOwner.lifecycleScope.launch {
                    val fetched = withContext(Dispatchers.IO) { app.myRoutesClient.fetchCctvs() }
                    if (fetched != null) {
                        cctvRecords = fetched
                        if (app.preferences.myRoutesEnabled && app.preferences.showCctvLayer) {
                            renderCctvMarkers(app.navigationRepository.state.value, force = true)
                        }
                    }
                }
            } else {
                renderCctvMarkers(state)
            }
        } else {
            filteredCctvRecords = emptyList()
            lastCctvRouteGeometry = emptyList()
            lastCctvShown = false
            clearMarkers(cctvMarkers)
        }
    }

    private fun renderWeatherStrip(state: NavUiState) {
        val b = _binding ?: return
        val ctx = context ?: return
        val data = weatherData
        if (!app.preferences.showWeatherLayer || state.activeRoute == null || data == null) {
            b.weatherStripCard.visibility = View.GONE
            return
        }
        b.weatherStripCard.visibility = View.VISIBLE
        b.weatherStripHeadline.text = MyRoutesClient.weatherHeadline(data)
        val headlineColor = when (data.overallSeverity.lowercase(Locale.US)) {
            "severe" -> R.color.navil_danger_text
            "rain" -> R.color.navil_warning_text
            else -> R.color.navil_ink
        }
        b.weatherStripHeadline.setTextColor(ContextCompat.getColor(ctx, headlineColor))
        b.weatherStripCheckpoints.text = data.checkpoints.joinToString("  →  ") { cp ->
            val temp = cp.temperature?.let { "${it.toInt()}°C" } ?: "--"
            val rain = cp.precipitationProbability?.let { " $it%" }.orEmpty()
            "${cp.label}: $temp$rain"
        }
    }

    private fun renderFloodMarkers(state: NavUiState) {
        if (context == null) return
        clearMarkers(floodMarkers)
        val geom = state.activeRoute?.geometry.orEmpty()
        val displayList = if (geom.size >= 2) {
            MyRoutesClient.filterFloodStationsNearRoute(floodStations, geom).map { it.first }
        } else {
            floodStations
        }
        val overlays = binding.mapView.overlays
        for (station in displayList) {
            val statusLower = station.status.lowercase(Locale.US)
            val marker = Marker(binding.mapView).apply {
                position = GeoPoint(station.lat, station.lng)
                title = "${station.name} (${MyRoutesClient.floodStatusLabel(station.status)})"
                snippet = "${station.cm.toInt()} cm"
                icon = getFloodMarkerIcon(statusLower)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                setOnMarkerClickListener { _, _ ->
                    showFloodStationDetailSheet(station)
                    true
                }
            }
            floodMarkers.add(marker)
            overlays.add(marker)
        }
        binding.mapView.invalidate()
    }

    private fun splitPlaceLabel(raw: String): Pair<String, String?> {
        val trimmed = raw.trim()
        val commaIndex = trimmed.indexOf(',')
        if (commaIndex <= 0 || commaIndex >= trimmed.length - 1) {
            return trimmed to null
        }
        val title = trimmed.substring(0, commaIndex).trim()
        val subtitle = trimmed.substring(commaIndex + 1).trim().takeIf { it.isNotEmpty() }
        return title to subtitle
    }

    private inner class SharedPlaceInfoWindow(
        mapView: MapView,
        private val place: PlaceResult,
        private val onNavigate: () -> Unit,
        private val onDismiss: () -> Unit
    ) : InfoWindow(R.layout.view_shared_marker_info, mapView) {
        override fun onOpen(item: Any?) {
            val (shortTitle, parsedSubtitle) = splitPlaceLabel(place.name)
            val fallbackSubtitle = place.subtitle
                .trim()
                .takeIf { it.isNotEmpty() && !it.equals(place.name.trim(), ignoreCase = true) }
            val subtitleText = parsedSubtitle ?: fallbackSubtitle

            val card = mView.findViewById<View>(R.id.shared_marker_card)
            val titleView = mView.findViewById<TextView>(R.id.shared_marker_title)
            val subtitleView = mView.findViewById<TextView>(R.id.shared_marker_subtitle)
            val coordsView = mView.findViewById<TextView>(R.id.shared_marker_coords)
            val navigateButton = mView.findViewById<TextView>(R.id.shared_marker_navigate)
            val dismissButton = mView.findViewById<ImageButton>(R.id.shared_marker_dismiss)

            titleView.text = shortTitle
            if (subtitleText != null) {
                subtitleView.text = subtitleText
                subtitleView.visibility = View.VISIBLE
            } else {
                subtitleView.visibility = View.GONE
            }
            coordsView.text = String.format(Locale.US, "%.5f, %.5f", place.coord.latitude, place.coord.longitude)

            card.setOnClickListener { onNavigate() }
            navigateButton.setOnClickListener { onNavigate() }
            dismissButton.setOnClickListener {
                close()
                onDismiss()
            }
        }

        override fun onClose() = Unit
    }

    private fun renderCctvMarkers(state: NavUiState, force: Boolean = false) {
        val geom = state.activeRoute?.geometry.orEmpty()
        if (!force && lastCctvShown && geom == lastCctvRouteGeometry) return
        if (context == null) return
        lastCctvRouteGeometry = geom
        lastCctvShown = true
        clearMarkers(cctvMarkers)
        if (geom.size < 2) {
            filteredCctvRecords = emptyList()
            return
        }
        filteredCctvRecords = MyRoutesClient.filterCctvAlongRoute(cctvRecords, geom)
        val overlays = binding.mapView.overlays
        for (cam in filteredCctvRecords) {
            val isOnline = cam.online == true
            val marker = Marker(binding.mapView).apply {
                position = GeoPoint(cam.lat, cam.lng)
                title = cam.name
                snippet = if (isOnline) "Online" else "Offline"
                icon = getCctvMarkerIcon(isOnline)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                setOnMarkerClickListener { _, _ ->
                    showCctvDetailSheet(cam)
                    true
                }
            }
            cctvMarkers.add(marker)
            overlays.add(marker)
        }
        binding.mapView.invalidate()
    }

    private val cctvIconCache = mutableMapOf<Boolean, android.graphics.drawable.BitmapDrawable>()
    private val floodIconCache = mutableMapOf<String, android.graphics.drawable.BitmapDrawable>()

    private fun getCctvMarkerIcon(online: Boolean): android.graphics.drawable.BitmapDrawable =
        cctvIconCache.getOrPut(online) {
            val d = resources.displayMetrics.density
            val size = (26 * d).toInt()
            val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            val c = size / 2f
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            // Outer shadow/ring
            paint.color = if (online) 0xFF14B8A6.toInt() else 0xFF71717A.toInt()
            canvas.drawCircle(c, c, c - 1f * d, paint)
            // Inner dark fill
            paint.color = 0xFF18181B.toInt()
            canvas.drawCircle(c, c, c - 2.8f * d, paint)
            // Camera body + lens cone
            paint.color = if (online) 0xFF5EEAD4.toInt() else 0xFFA1A1AA.toInt()
            val rect = android.graphics.RectF(c - 6.2f * d, c - 4f * d, c + 1.8f * d, c + 4f * d)
            canvas.drawRoundRect(rect, 1.5f * d, 1.5f * d, paint)
            val path = android.graphics.Path().apply {
                moveTo(c + 1.8f * d, c - 1.6f * d)
                lineTo(c + 6.2f * d, c - 4f * d)
                lineTo(c + 6.2f * d, c + 4f * d)
                lineTo(c + 1.8f * d, c + 1.6f * d)
                close()
            }
            canvas.drawPath(path, paint)
            android.graphics.drawable.BitmapDrawable(resources, bmp)
        }

    private fun getFloodMarkerIcon(statusLower: String): android.graphics.drawable.BitmapDrawable {
        val key = when (statusLower) {
            "bahaya" -> "bahaya"
            "siaga" -> "siaga"
            "waspada" -> "waspada"
            else -> "normal"
        }
        return floodIconCache.getOrPut(key) {
            val d = resources.displayMetrics.density
            val size = (28 * d).toInt()
            val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bmp)
            val c = size / 2f
            val (fill, ring, glyph) = when (key) {
                "bahaya" -> Triple(0xFF991B1B.toInt(), 0xFFEF4444.toInt(), "!")
                "siaga" -> Triple(0xFFB45309.toInt(), 0xFFFBBF24.toInt(), "!")
                "waspada" -> Triple(0xFF92400E.toInt(), 0xFFF59E0B.toInt(), "!")
                else -> Triple(0xFF0F766E.toInt(), 0xFF5EEAD4.toInt(), "~")
            }
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            paint.color = ring
            canvas.drawCircle(c, c, c - 1f * d, paint)
            paint.color = fill
            canvas.drawCircle(c, c, c - 3f * d, paint)
            paint.color = android.graphics.Color.WHITE
            paint.textSize = 14f * d
            paint.typeface = android.graphics.Typeface.DEFAULT_BOLD
            paint.textAlign = android.graphics.Paint.Align.CENTER
            val fm = paint.fontMetrics
            canvas.drawText(glyph, c, c - (fm.ascent + fm.descent) / 2f, paint)
            android.graphics.drawable.BitmapDrawable(resources, bmp)
        }
    }

    private fun clearMarkers(list: MutableList<Marker>) {
        val overlays = _binding?.mapView?.overlays ?: return
        list.forEach { overlays.remove(it) }
        list.clear()
        _binding?.mapView?.invalidate()
    }

    private fun createDotDrawable(color: Int, sizeDp: Int): GradientDrawable {
        val px = (sizeDp * resources.displayMetrics.density).toInt()
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(px, px)
            setColor(color)
            setStroke((2 * resources.displayMetrics.density).toInt(), Color.WHITE)
        }
    }

    private fun showFloodStationsSheet(state: NavUiState) {
        val ctx = requireContext()
        val geom = state.activeRoute?.geometry.orEmpty()
        val near = MyRoutesClient.filterFloodStationsNearRoute(floodStations, geom)
        val nearIds = near.map { it.first.id }.toSet()
        val others = floodStations.filter { it.id !in nearIds }
        val ordered = near.map { it.first to "< 1 km" } + others.map { it to it.area }

        val dialog = BottomSheetDialog(ctx)
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.navil_surface))
            setPadding(pad, pad, pad, pad)
        }
        container.addView(TextView(ctx).apply {
            text = "Water level stations (Flood)"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(ctx, R.color.navil_ink))
        })
        ordered.take(20).forEach { (station, badge) ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card_hairline)
                val innerPad = (12 * density).toInt()
                setPadding(innerPad, innerPad, innerPad, innerPad)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * density).toInt() }
                setOnClickListener {
                    dialog.dismiss()
                    showFloodStationDetailSheet(station)
                }
            }
            val deltaText = station.deltaCm?.let { d -> if (d >= 0) "+${d.toInt()} cm" else "${d.toInt()} cm" }.orEmpty()
            row.addView(TextView(ctx).apply {
                text = "${station.name} · ${MyRoutesClient.floodStatusLabel(station.status)}"
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(ctx, R.color.navil_ink))
            })
            row.addView(TextView(ctx).apply {
                text = "${station.cm.toInt()} cm $deltaText · $badge"
                textSize = 12f
                setTextColor(ContextCompat.getColor(ctx, R.color.navil_muted))
            })
            container.addView(row)
        }
        val scroll = android.widget.ScrollView(ctx).apply { addView(container) }
        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun applyPressScale(view: View, downScale: Float = 0.965f) {
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN ->
                    v.animate().scaleX(downScale).scaleY(downScale).setDuration(90L).start()
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
            }
            false
        }
    }

    private fun makeRoundedSheet(ctx: android.content.Context): BottomSheetDialog {
        return BottomSheetDialog(ctx).apply {
            setOnShowListener {
                findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
                    ?.setBackgroundColor(Color.TRANSPARENT)
            }
        }
    }

    private fun showFloodStationDetailSheet(station: FloodStation) {
        val ctx = requireContext()
        val dialog = makeRoundedSheet(ctx)
        val view = layoutInflater.inflate(R.layout.sheet_flood_detail, null)
        val statusLower = station.status.lowercase(Locale.US)

        view.findViewById<TextView>(R.id.floodTitle).text = station.name
        view.findViewById<TextView>(R.id.floodSubtitle).text = listOfNotNull(
            station.river?.takeIf { it.isNotBlank() },
            station.area.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank { "Greater Bandung" }

        val pill = view.findViewById<TextView>(R.id.floodStatusPill)
        pill.text = MyRoutesClient.floodStatusLabel(station.status)
        val pillColor = when (statusLower) {
            "bahaya", "siaga" -> ContextCompat.getColor(ctx, R.color.navil_danger)
            "waspada" -> ContextCompat.getColor(ctx, R.color.navil_warning_text)
            else -> ContextCompat.getColor(ctx, R.color.navil_teal)
        }
        pill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f
            setColor(pillColor)
        }

        view.findViewById<TextView>(R.id.floodLevelValue).text = "${station.cm.toInt()} cm"
        val deltaView = view.findViewById<TextView>(R.id.floodDeltaValue)
        val delta = station.deltaCm?.toInt()
        deltaView.text = when {
            delta == null -> "-"
            delta > 0 -> "+$delta cm"
            else -> "$delta cm"
        }
        if (delta != null && delta > 0) {
            deltaView.setTextColor(ContextCompat.getColor(ctx, R.color.navil_danger_text))
        }

        val siaga = station.thresholds.firstOrNull {
            it.label.lowercase(Locale.US).contains("siaga")
        } ?: station.thresholds.lastOrNull()
        view.findViewById<TextView>(R.id.floodThresholdValue).text =
            siaga?.let { "${it.cm.toInt()} cm" } ?: "-"

        view.findViewById<TextView>(R.id.floodFooter).text = listOfNotNull(
            station.readAt.takeIf { it.isNotBlank() }?.let { "Update: $it" },
            station.owner.takeIf { it.isNotBlank() }?.let { "Source: $it" }
        ).joinToString(" · ").ifBlank { "Source: MyRoutes /api/flood" }

        dialog.setContentView(view)
        dialog.show()
    }

    private fun showCctvDetailSheet(cam: CctvRecord) {
        val ctx = requireContext()
        val dialog = makeRoundedSheet(ctx)
        val view = layoutInflater.inflate(R.layout.sheet_cctv_detail, null)

        val titleView = view.findViewById<TextView>(R.id.cctvTitle)
        val subtitleView = view.findViewById<TextView>(R.id.cctvSubtitle)
        val statusPill = view.findViewById<TextView>(R.id.cctvStatusPill)
        val playerView = view.findViewById<androidx.media3.ui.PlayerView>(R.id.cctvPlayerView)
        val snapshotView = view.findViewById<android.widget.ImageView>(R.id.cctvSnapshotView)
        val statusOverlay = view.findViewById<TextView>(R.id.cctvStreamStatus)
        val prevBtn = view.findViewById<TextView>(R.id.cctvPrevBtn)
        val nextBtn = view.findViewById<TextView>(R.id.cctvNextBtn)
        val retryBtn = view.findViewById<TextView>(R.id.cctvRetryBtn)
        val browserBtn = view.findViewById<TextView>(R.id.cctvOpenBrowserBtn)

        listOf(prevBtn, nextBtn, retryBtn, browserBtn).forEach { applyPressScale(it) }

        val orderedCams = if (filteredCctvRecords.isNotEmpty()) filteredCctvRecords else listOf(cam)
        var currentIndex = orderedCams.indexOfFirst { it.id == cam.id }.takeIf { it >= 0 } ?: 0
        var activePlayer: androidx.media3.exoplayer.ExoPlayer? = null

        fun releasePlayer() {
            playerView.player = null
            activePlayer?.release()
            activePlayer = null
        }

        fun bindCamera(target: CctvRecord) {
            releasePlayer()
            titleView.text = target.name
            val online = target.online == true
            subtitleView.text = listOf(target.area, MyRoutesClient.cameraAngleLabel(target.angleLabel))
                .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { target.owner.ifBlank { "CCTV" } }
            statusPill.text = if (online) "LIVE" else "OFFLINE"
            statusPill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f
                setColor(ContextCompat.getColor(ctx, if (online) R.color.navil_teal else R.color.navil_muted))
            }

            val proxyUrl = if (target.streamUrl.isNotBlank()) {
                MyRoutesClient.buildProxyStreamUrl(app.preferences.myRoutesBaseUrl, target.streamUrl)
            } else ""
            val streamType = target.streamType.lowercase(Locale.US)
            val isHls = streamType == "hls" || target.streamUrl.lowercase(Locale.US).contains(".m3u8")

            retryBtn.visibility = View.GONE
            statusOverlay.visibility = View.VISIBLE
            statusOverlay.text = "Loading stream…"

            val targetOpenUrl = proxyUrl.ifBlank { target.sourceUrl }
            browserBtn.visibility = if (targetOpenUrl.isNotBlank()) View.VISIBLE else View.GONE
            browserBtn.setOnClickListener {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetOpenUrl))) }
            }

            if (proxyUrl.isNotBlank() && isHls) {
                snapshotView.visibility = View.GONE
                playerView.visibility = View.VISIBLE
                val player = androidx.media3.exoplayer.ExoPlayer.Builder(ctx).build().apply {
                    val mediaItem = androidx.media3.common.MediaItem.Builder()
                        .setUri(Uri.parse(proxyUrl))
                        .setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                        .build()
                    setMediaItem(mediaItem)
                    playWhenReady = true
                    addListener(object : androidx.media3.common.Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            when (playbackState) {
                                androidx.media3.common.Player.STATE_READY -> {
                                    statusOverlay.visibility = View.GONE
                                    retryBtn.visibility = View.GONE
                                }
                                androidx.media3.common.Player.STATE_BUFFERING -> {
                                    statusOverlay.text = "Loading stream…"
                                    statusOverlay.visibility = View.VISIBLE
                                }
                                else -> Unit
                            }
                        }

                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            statusOverlay.text = "Stream offline / failed to load"
                            statusOverlay.visibility = View.VISIBLE
                            retryBtn.visibility = View.VISIBLE
                        }
                    })
                    prepare()
                }
                playerView.player = player
                activePlayer = player
                retryBtn.setOnClickListener { bindCamera(target) }
            } else if (proxyUrl.isNotBlank() && streamType in setOf("image", "frame")) {
                playerView.visibility = View.GONE
                snapshotView.visibility = View.VISIBLE
                snapshotView.setImageDrawable(null)
                viewLifecycleOwner.lifecycleScope.launch {
                    val bitmap = withContext(Dispatchers.IO) {
                        runCatching {
                            val conn = (URL(proxyUrl).openConnection() as HttpURLConnection).apply {
                                connectTimeout = MyRoutesClient.TIMEOUT_MS
                                readTimeout = MyRoutesClient.TIMEOUT_MS
                            }
                            try {
                                if (conn.responseCode in 200..299 &&
                                    conn.contentType?.startsWith("image/") == true
                                ) {
                                    conn.inputStream.use { BitmapFactory.decodeStream(it) }
                                } else null
                            } finally {
                                conn.disconnect()
                            }
                        }.getOrNull()
                    }
                    if (bitmap != null) {
                        snapshotView.setImageBitmap(bitmap)
                        statusOverlay.visibility = View.GONE
                    } else {
                        statusOverlay.text = "Snapshot failed to load"
                        retryBtn.visibility = View.VISIBLE
                        retryBtn.setOnClickListener { bindCamera(target) }
                    }
                }
            } else {
                playerView.visibility = View.GONE
                snapshotView.visibility = View.GONE
                statusOverlay.text = "Stream unavailable"
            }
        }

        val hasMultiple = orderedCams.size > 1
        prevBtn.visibility = if (hasMultiple) View.VISIBLE else View.GONE
        nextBtn.visibility = if (hasMultiple) View.VISIBLE else View.GONE
        prevBtn.setOnClickListener {
            currentIndex = (currentIndex - 1 + orderedCams.size) % orderedCams.size
            bindCamera(orderedCams[currentIndex])
        }
        nextBtn.setOnClickListener {
            currentIndex = (currentIndex + 1) % orderedCams.size
            bindCamera(orderedCams[currentIndex])
        }

        dialog.setOnDismissListener { releasePlayer() }
        bindCamera(orderedCams[currentIndex])
        dialog.setContentView(view)
        dialog.show()
    }

    private val markerScale get() = resources.displayMetrics.density * 1.2f

    private fun TurnManeuver.arrowIcon(): Int = when (this) {
        TurnManeuver.STRAIGHT -> R.drawable.nav_straight
        TurnManeuver.TURN_LEFT, TurnManeuver.SHARP_LEFT -> R.drawable.nav_left
        TurnManeuver.TURN_RIGHT, TurnManeuver.SHARP_RIGHT -> R.drawable.nav_right
        TurnManeuver.SLIGHT_LEFT, TurnManeuver.KEEP_LEFT, TurnManeuver.FORK_LEFT -> R.drawable.nav_slight_left
        TurnManeuver.SLIGHT_RIGHT, TurnManeuver.KEEP_RIGHT, TurnManeuver.FORK_RIGHT -> R.drawable.nav_slight_right
        TurnManeuver.U_TURN, TurnManeuver.ROUNDABOUT -> R.drawable.nav_uturn
        TurnManeuver.ARRIVE -> R.drawable.nav_arrive
    }

    private fun updateRecordButton() {
        val recording = TripRecorder.isRecording
        binding.recordTripButton.text = if (recording) "Stop Rec" else "Record Trip"
        val tintRes = if (recording) R.color.navil_danger else R.color.navil_surface_muted
        binding.recordTripButton.setBackgroundColor(ContextCompat.getColor(requireContext(), tintRes))
        binding.recordTripButton.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (recording) android.R.color.white else R.color.navil_ink
            )
        )
    }

    private fun toggleTripRecording() {
        val ctx = requireContext()
        if (!TripRecorder.isRecording) {
            TripRecorder.start()
            updateRecordButton()
            Toast.makeText(ctx, "Trip recording started", Toast.LENGTH_SHORT).show()
            return
        }
        TripRecorder.stop()
        updateRecordButton()
        val destName = app.navigationRepository.state.value.activeDestination?.name
        val title = destName?.takeIf { it.isNotBlank() }?.let { "Trip to $it" } ?: "Navil Trip"
        val record = TripRecorder.buildTripRecord(title, app.preferences.travelMode.name)
        if (record == null) {
            Toast.makeText(ctx, "Not enough GPS points to save trip", Toast.LENGTH_SHORT).show()
            return
        }
        TripHistoryManager.saveTrip(ctx, record)
        Toast.makeText(ctx, "Trip saved (${formatDistanceMeters(record.distanceMeters)})", Toast.LENGTH_SHORT).show()
        AlertDialog.Builder(ctx)
            .setTitle("Trip Saved")
            .setMessage("${record.title} · ${formatDistanceMeters(record.distanceMeters)} · ${TripHistoryManager.formatCompactDuration(record.durationSeconds)}")
            .setPositiveButton("Open Report") { _, _ -> openTripReport(record.id) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTripHistoryDialog() {
        val ctx = requireContext()
        val trips = TripHistoryManager.loadTrips(ctx)
        if (trips.isEmpty()) {
            AlertDialog.Builder(ctx)
                .setTitle("Trip History")
                .setMessage("No saved trips yet.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = trips.map { rec ->
            "${rec.title} · ${formatDistanceMeters(rec.distanceMeters)} · ${TripHistoryManager.formatCompactDuration(rec.durationSeconds)}"
        }.toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("Trip History")
            .setItems(labels) { _, which -> showTripActionsDialog(trips[which]) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTripActionsDialog(record: TripRecord) {
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(record.title)
            .setItems(arrayOf("Open Report", "Share GPX")) { _, which ->
                if (which == 0) openTripReport(record.id) else shareTripGpx(record)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openTripReport(tripId: String) {
        val intent = Intent(requireContext(), TripReportActivity::class.java)
            .putExtra(TripReportActivity.EXTRA_TRIP_ID, tripId)
        startActivity(intent)
    }

    private fun shareTripGpx(record: TripRecord) {
        val ctx = context ?: return
        val gpx = TripRecorder.exportPointsToGpx(record.points, record.title)
        if (gpx == null) {
            Toast.makeText(ctx, "No track points to export", Toast.LENGTH_SHORT).show()
            return
        }
        val safeName = record.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val appContext = ctx.applicationContext
        val cacheDir = appContext.cacheDir
        val authority = "${appContext.packageName}.fileprovider"
        viewLifecycleOwner.lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                try {
                    val dir = File(cacheDir, "shared_gpx").apply { mkdirs() }
                    dir.listFiles()?.forEach { old -> old.delete() }
                    val file = File(dir, "$safeName.gpx")
                    file.writeText(gpx, Charsets.UTF_8)
                    FileProvider.getUriForFile(appContext, authority, file)
                } catch (_: Exception) {
                    null
                }
            }
            val liveCtx = context ?: return@launch
            if (uri == null) {
                Toast.makeText(liveCtx, "Failed to export GPX file", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/gpx+xml"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "${record.title}.gpx")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share GPX"))
        }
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
            val orient = prefs.bandOrientation
            return MapFrameRenderer.renderDarkSegmentMap(
                center = s.predictedLocation ?: s.location ?: GeoCoord(-6.2088, 106.8456),
                headingDegrees = s.headingDegrees,
                route = s.activeRoute,
                landscape = BandPreferences.isLandscapeOrientation(orient),
                orientation = orient,
                jpegQuality = jpegQuality
            )
        }

        suspend fun sendArrow(vibrate: Boolean) {
            val s = navRepo.state.value
            val report = spp.sendNavVector(
                speedKmh = s.speedKmh.coerceAtLeast(0),
                distance = s.currentStep?.formattedDistance() ?: "--",
                street = s.currentStep?.streetName ?: "--",
                maneuver = s.currentStep?.maneuver?.name ?: TurnManeuver.STRAIGHT.name,
                vibrate = vibrate,
                orientation = prefs.bandOrientation,
                onLog = { msg -> ble.logExternal(msg) }
            )
            ble.logExternal(report.details)
        }

        fun renderNow() {
            sheetBinding.bandPreviewMeta.text = "Loading map..."
            viewLifecycleOwner.lifecycleScope.launch {
                val frame = withContext(Dispatchers.IO) { renderSegment(jpegQuality = 62) }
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
                app.appScope.launch { sendArrow(vibrate = true) }
            } else {
                lastFrame?.let { ble.sendFramePreview(it.jpegBytes) }
            }
            dialog.dismiss()
        }

        sheetBinding.sendMapImageButton.setOnClickListener {
            app.appScope.launch {
                val conn = spp.ensureConnected(prefs = prefs) { msg -> ble.logExternal(msg) }
                if (!conn.authenticated) {
                    ble.logExternal(conn.details)
                    return@launch
                }
                val mapFrame = withContext(Dispatchers.IO) { renderSegment(jpegQuality = 62) }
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

    private var isHistoryExpanded = false

    private fun setupSheetHandlePullUp() {
        val targetHeightPx = 264f * resources.displayMetrics.density
        val sheet = binding.navBottomSheet
        val section = binding.sheetHistorySection

        sheet.targetExpandedHeightPx = targetHeightPx
        sheet.canCollapse = {
            !binding.sheetHistoryScroll.canScrollVertically(-1)
        }
        sheet.onBeforeExpand = {
            renderInlineTripHistory()
            val lp = section.layoutParams
            lp.height = (targetHeightPx * sheet.expansionFraction).toInt()
            section.layoutParams = lp
            section.alpha = sheet.expansionFraction.coerceIn(0f, 1f)
            section.visibility = View.VISIBLE
        }
        sheet.onExpansionChanged = { fraction ->
            val clamped = fraction.coerceIn(0f, 1f)
            val lp = section.layoutParams
            lp.height = (targetHeightPx * clamped).toInt()
            section.layoutParams = lp
            section.alpha = clamped
            if (clamped > 0f && section.visibility != View.VISIBLE) {
                section.visibility = View.VISIBLE
            }
        }
        sheet.onSettled = { expanded ->
            isHistoryExpanded = expanded
            if (!expanded) {
                section.visibility = View.GONE
                val lp = section.layoutParams
                lp.height = 0
                section.layoutParams = lp
                section.alpha = 0f
            } else {
                section.alpha = 1f
            }
        }
        binding.sheetHandleArea.setOnClickListener { sheet.toggleExpanded() }
        binding.sheetHistoryCollapse.setOnClickListener { sheet.setExpanded(false, animate = true) }
    }

    private fun toggleHistoryExpanded() {
        binding.navBottomSheet.toggleExpanded()
    }

    private fun renderInlineTripHistory() {
        val ctx = context ?: return
        val container = binding.sheetHistoryList
        container.removeAllViews()
        val density = resources.displayMetrics.density
        val trips = TripHistoryManager.loadTrips(ctx)
        if (trips.isEmpty()) {
            val emptyBox = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_navil_card_muted)
                val pad = (16 * density).toInt()
                setPadding(pad, pad, pad, pad)
            }
            emptyBox.addView(TextView(ctx).apply {
                text = "No saved trips yet"
                setTextColor(ContextCompat.getColor(ctx, R.color.navil_ink))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            emptyBox.addView(TextView(ctx).apply {
                text = "Tap Record Trip to save a ride."
                setTextColor(ContextCompat.getColor(ctx, R.color.navil_muted))
                textSize = 12f
                setPadding(0, (4 * density).toInt(), 0, 0)
            })
            container.addView(emptyBox)
            return
        }
        trips.forEachIndexed { idx, rec ->
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_navil_card_muted)
                val padH = (14 * density).toInt()
                val padV = (10 * density).toInt()
                setPadding(padH, padV, padH, padV)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = (8 * density).toInt()
                }
                setOnClickListener { openTripReport(rec.id) }
            }
            card.addView(TextView(ctx).apply {
                text = rec.title
                setTextColor(ContextCompat.getColor(ctx, R.color.navil_ink))
                textSize = 13.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
            })
            card.addView(TextView(ctx).apply {
                text = "${formatDistanceMeters(rec.distanceMeters)} · ${TripHistoryManager.formatCompactDuration(rec.durationSeconds)}"
                setTextColor(ContextCompat.getColor(ctx, R.color.navil_muted))
                textSize = 12f
                setPadding(0, (2 * density).toInt(), 0, 0)
            })
            container.addView(card)
        }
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
        weatherFetchJob?.cancel()
        floodFetchJob?.cancel()
        cctvFetchJob?.cancel()
        weatherFetchJob = null
        floodFetchJob = null
        cctvFetchJob = null
        binding.mapView.onDetach()
        routeOverlays.clear()
        floodMarkers.clear()
        cctvMarkers.clear()
        markersOverlay = null
        sharedMarkerOverlay = null
        lastSharedMarker = null
        lastRouteGeometry = emptyList()
        filteredCctvRecords = emptyList()
        lastCctvRouteGeometry = emptyList()
        lastCctvShown = false
        lastSearchLabels = emptyList()
        lastWeatherRouteKey = null
        super.onDestroyView()
        _binding = null
    }
}
