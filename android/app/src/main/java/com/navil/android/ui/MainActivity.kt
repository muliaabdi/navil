package com.navil.android.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.navil.android.BandNavApplication
import com.navil.android.R
import com.navil.android.databinding.ActivityMainBinding
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val app get() = application as BandNavApplication

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        val hasLocation = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (hasLocation) {
            app.navigationRepository.startLocationUpdates()
        }
        app.bleManager.refreshBluetoothState()
    }

    private val fragments = mutableMapOf<Int, Fragment>()
    private var activeTabId: Int = R.id.menu_home

    override fun onCreate(savedInstanceState: Bundle?) {
        // Switch cleanly from Splash theme to app theme before inflating views.
        setTheme(R.style.Theme_Navil)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (savedInstanceState != null) {
            activeTabId = savedInstanceState.getInt(KEY_ACTIVE_TAB, R.id.menu_home)
            listOf(R.id.menu_home, R.id.menu_navigation, R.id.menu_band).forEach { id ->
                supportFragmentManager.findFragmentByTag(tagFor(id))?.let { fragments[id] = it }
            }
        }

        binding.bottomNav.onTabSelected = { tabId ->
            showTab(tabId)
        }

        val baseBottomMargin = (6 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { view, insets ->
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                lp.bottomMargin = baseBottomMargin + bottomInset
                view.layoutParams = lp
            }
            insets
        }

        val hideNavTab = app.preferences.googleMapsBridge
        binding.bottomNav.setCenterTabVisible(!hideNavTab)
        if (hideNavTab && activeTabId == R.id.menu_navigation) {
            activeTabId = R.id.menu_home
        }

        binding.bottomNav.selectTab(activeTabId, notify = false)
        showTab(activeTabId)

        requestNeededPermissions()

        // Skip recreation and relaunch from Recents, which replay the old share.
        val replayed = savedInstanceState != null ||
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (!replayed) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val rawText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val text = rawText.trim().take(MAX_SHARED_TEXT_LENGTH)
        if (text.isEmpty() || text.none { !it.isISOControl() && !it.isWhitespace() }) return
        // Navil routes a shared place itself, which the Google Maps bridge would hide.
        if (app.preferences.googleMapsBridge) {
            app.preferences.googleMapsBridge = false
            updateNavigationTabVisibility(false)
        }
        openTab(R.id.menu_navigation)
        lifecycleScope.launch { app.navigationRepository.searchSharedPlace(text) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_ACTIVE_TAB, activeTabId)
        super.onSaveInstanceState(outState)
    }

    fun openTab(menuItemId: Int) {
        if (menuItemId == R.id.menu_navigation && app.preferences.googleMapsBridge) return
        binding.bottomNav.selectTab(menuItemId, notify = true)
    }

    fun updateNavigationTabVisibility(hide: Boolean) {
        binding.bottomNav.setCenterTabVisible(!hide)
        if (hide && activeTabId == R.id.menu_navigation) {
            binding.bottomNav.selectTab(R.id.menu_home, notify = true)
        }
    }

    private fun showTab(menuItemId: Int) {
        val target = fragments.getOrPut(menuItemId) {
            when (menuItemId) {
                R.id.menu_navigation -> NavigationFragment()
                R.id.menu_band -> BandSetupFragment()
                else -> BandHomeFragment()
            }
        }
        val tx = supportFragmentManager.beginTransaction()
        fragments.values.forEach { frag ->
            if (frag != target && frag.isAdded && !frag.isHidden) {
                tx.hide(frag)
            }
        }
        if (target.isAdded) {
            tx.show(target)
        } else {
            tx.add(R.id.fragmentContainer, target, tagFor(menuItemId))
        }
        tx.commit()
        activeTabId = menuItemId
    }

    private fun tagFor(menuItemId: Int): String = "tab_$menuItemId"

    private fun requestNeededPermissions() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            app.navigationRepository.startLocationUpdates()
            app.bleManager.refreshBluetoothState()
            autoConnectBandIfSaved()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun autoConnectBandIfSaved() {
        val prefs = app.preferences
        val spp = app.sppClient
        val ble = app.bleManager
        if (prefs.macAddress == null || prefs.authKeyHex == null) return
        lifecycleScope.launch {
            val report = spp.ensureConnected(prefs) { msg -> ble.logExternal(msg) }
            ble.logExternal("Auto-connect: ${report.details}")
        }
    }

    private companion object {
        const val KEY_ACTIVE_TAB = "active_tab_id"
        const val MAX_SHARED_TEXT_LENGTH = 512
    }
}
