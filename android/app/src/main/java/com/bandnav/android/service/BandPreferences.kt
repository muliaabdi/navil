package com.bandnav.android.service

import android.content.Context

/**
 * Local-only SharedPreferences storage for the user's Mi Band 9 pairing metadata
 * so rebuilding or restarting the app does not require re-scanning or re-pasting every time.
 * Stored strictly inside app-private storage (`MODE_PRIVATE`).
 */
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

    var bandOrientation: String
        get() = prefs.getString(KEY_BAND_ORIENTATION, ORIENTATION_PORTRAIT) ?: ORIENTATION_PORTRAIT
        set(value) = prefs.edit().putString(KEY_BAND_ORIENTATION, value).apply()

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
        private const val KEY_BAND_ORIENTATION = "band_orientation"
    }
}
