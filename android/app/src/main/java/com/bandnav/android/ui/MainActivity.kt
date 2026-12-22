package com.bandnav.android.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.bandnav.android.BandNavApplication
import com.bandnav.android.R
import com.bandnav.android.databinding.ActivityMainBinding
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

    override fun onCreate(savedInstanceState: Bundle?) {
        // Switch cleanly from Splash theme to app theme before inflating views.
        setTheme(R.style.Theme_Navil)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.menu_home -> {
                    swapFragment(BandHomeFragment())
                    true
                }
                R.id.menu_navigation -> {
                    swapFragment(NavigationFragment())
                    true
                }
                R.id.menu_band -> {
                    swapFragment(BandSetupFragment())
                    true
                }
                else -> false
            }
        }

        if (savedInstanceState == null) {
            swapFragment(BandHomeFragment())
        }

        requestNeededPermissions()
    }

    fun openTab(menuItemId: Int) {
        binding.bottomNav.selectedItemId = menuItemId
    }

    private fun swapFragment(fragment: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_CONNECT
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
}
