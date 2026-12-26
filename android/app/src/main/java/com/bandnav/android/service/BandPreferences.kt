package com.bandnav.android.service

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.bandnav.android.model.TravelMode

class BandPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var macAddress: String?
        get() = prefs.getString(KEY_MAC, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_MAC, value?.uppercase()).apply()

    var deviceName: String?
        get() = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_NAME, value).apply()

    var authKeyHex: String?
        get() = prefs.getString(KEY_AUTH, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_AUTH, value?.lowercase()).apply()

    var hudWithoutRoute: Boolean
        get() = prefs.getBoolean(KEY_HUD_WITHOUT_ROUTE, false)
        set(value) = prefs.edit().putBoolean(KEY_HUD_WITHOUT_ROUTE, value).apply()

    var travelMode: TravelMode
        get() = TravelMode.entries.firstOrNull { it.name == prefs.getString(KEY_TRAVEL_MODE, null) } ?: TravelMode.MOTOR
        set(value) = prefs.edit().putString(KEY_TRAVEL_MODE, value.name).apply()

    var googleMapsBridge: Boolean
        get() = prefs.getBoolean(KEY_GOOGLE_MAPS_BRIDGE, false)
        set(value) = prefs.edit().putBoolean(KEY_GOOGLE_MAPS_BRIDGE, value).apply()

    var bandOrientation: String
        get() = prefs.getString(KEY_BAND_ORIENTATION, ORIENTATION_PORTRAIT) ?: ORIENTATION_PORTRAIT
        set(value) = prefs.edit().putString(KEY_BAND_ORIENTATION, value).apply()

    var darkMode: Boolean
        get() = prefs.getBoolean(KEY_DARK_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DARK_MODE, value).apply()

    var autoScreenOff: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCREEN_OFF, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SCREEN_OFF, value).apply()

    var northUpLocked: Boolean
        get() = prefs.getBoolean(KEY_NORTH_UP_LOCKED, false)
        set(value) = prefs.edit().putBoolean(KEY_NORTH_UP_LOCKED, value).apply()

    var avoidTolls: Boolean
        get() = prefs.getBoolean(KEY_AVOID_TOLLS, false)
        set(value) = prefs.edit().putBoolean(KEY_AVOID_TOLLS, value).apply()

    fun applyAppTheme() {
        AppCompatDelegate.setDefaultNightMode(
            if (darkMode) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        const val ORIENTATION_PORTRAIT = "portrait"
        const val ORIENTATION_LANDSCAPE = "landscape"

        private const val PREFS_NAME = "bandnav_pairing_prefs"
        private const val KEY_MAC = "mac_address"
        private const val KEY_NAME = "device_name"
        private const val KEY_AUTH = "auth_key_hex"
        private const val KEY_HUD_WITHOUT_ROUTE = "hud_without_route"
        private const val KEY_TRAVEL_MODE = "travel_mode"
        private const val KEY_GOOGLE_MAPS_BRIDGE = "google_maps_bridge"
        private const val KEY_BAND_ORIENTATION = "band_orientation"
        private const val KEY_DARK_MODE = "dark_mode"
        private const val KEY_AUTO_SCREEN_OFF = "auto_screen_off"
        private const val KEY_NORTH_UP_LOCKED = "north_up_locked"
        private const val KEY_AVOID_TOLLS = "avoid_tolls"
    }
}
