package com.navil.android.service

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import com.navil.android.BandConstants
import com.navil.android.model.TravelMode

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
        get() {
            val raw = prefs.getString(KEY_BAND_ORIENTATION, ORIENTATION_PORTRAIT) ?: ORIENTATION_PORTRAIT
            return normalizeOrientation(raw)
        }
        set(value) {
            val normalized = normalizeOrientation(value)
            val editor = prefs.edit().putString(KEY_BAND_ORIENTATION, normalized)
            if (normalized == ORIENTATION_LANDSCAPE) {
                editor.putString(KEY_BAND_LANDSCAPE_HAND, LANDSCAPE_HAND_LEFT)
            } else if (normalized == ORIENTATION_LANDSCAPE_RIGHT) {
                editor.putString(KEY_BAND_LANDSCAPE_HAND, LANDSCAPE_HAND_RIGHT)
            }
            editor.apply()
        }

    var bandLandscapeHand: String
        get() {
            val raw = prefs.getString(KEY_BAND_LANDSCAPE_HAND, null)
            return when {
                raw == LANDSCAPE_HAND_RIGHT -> LANDSCAPE_HAND_RIGHT
                raw == LANDSCAPE_HAND_LEFT -> LANDSCAPE_HAND_LEFT
                bandOrientation == ORIENTATION_LANDSCAPE_RIGHT -> LANDSCAPE_HAND_RIGHT
                else -> LANDSCAPE_HAND_LEFT
            }
        }
        set(value) {
            val hand = if (value == LANDSCAPE_HAND_RIGHT) LANDSCAPE_HAND_RIGHT else LANDSCAPE_HAND_LEFT
            prefs.edit().putString(KEY_BAND_LANDSCAPE_HAND, hand).apply()
        }

    fun preferredLandscapeOrientation(): String =
        if (bandLandscapeHand == LANDSCAPE_HAND_RIGHT) ORIENTATION_LANDSCAPE_RIGHT else ORIENTATION_LANDSCAPE

    var darkMode: Boolean
        get() = prefs.getBoolean(KEY_DARK_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_DARK_MODE, value).apply()

    var autoScreenOff: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SCREEN_OFF, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SCREEN_OFF, value).apply()

    var northUpLocked: Boolean
        get() = prefs.getBoolean(KEY_NORTH_UP_LOCKED, false)
        set(value) = prefs.edit().putBoolean(KEY_NORTH_UP_LOCKED, value).apply()

    var avoidTolls: Boolean
        get() = prefs.getBoolean(KEY_AVOID_TOLLS, false)
        set(value) = prefs.edit().putBoolean(KEY_AVOID_TOLLS, value).apply()

    var voiceGuidanceEnabled: Boolean
        get() = prefs.getBoolean(KEY_VOICE_GUIDANCE, false)
        set(value) = prefs.edit().putBoolean(KEY_VOICE_GUIDANCE, value).apply()

    var universalNotifEnabled: Boolean
        get() = prefs.getBoolean(KEY_UNIVERSAL_NOTIF, false)
        set(value) = prefs.edit().putBoolean(KEY_UNIVERSAL_NOTIF, value).apply()

    var imperialUnits: Boolean
        get() = prefs.getBoolean(KEY_IMPERIAL_UNITS, false)
        set(value) = prefs.edit().putBoolean(KEY_IMPERIAL_UNITS, value).apply()

    var bandMapZoom: Int
        get() = prefs.getInt(KEY_BAND_MAP_ZOOM, BandConstants.BAND_MAP_ZOOM_DEFAULT)
            .coerceIn(BandConstants.BAND_MAP_ZOOM_MIN, BandConstants.BAND_MAP_ZOOM_MAX)
        set(value) = prefs.edit()
            .putInt(KEY_BAND_MAP_ZOOM, value.coerceIn(BandConstants.BAND_MAP_ZOOM_MIN, BandConstants.BAND_MAP_ZOOM_MAX))
            .apply()

    var arrowsOnly: Boolean
        get() = prefs.getBoolean(KEY_ARROWS_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_ARROWS_ONLY, value).apply()

    var speedLimitMode: Int
        get() = prefs.getInt(KEY_SPEED_LIMIT_MODE, 0)
        set(value) = prefs.edit().putInt(KEY_SPEED_LIMIT_MODE, value).apply()

    var vibrateShortMeters: Int
        get() = prefs.getInt(KEY_VIBRATE_SHORT_M, BandConstants.VIBRATE_SHORT_METERS.toInt()).coerceIn(20, 150)
        set(value) = prefs.edit().putInt(KEY_VIBRATE_SHORT_M, value.coerceIn(20, 150)).apply()

    var vibrateLongMeters: Int
        get() = prefs.getInt(KEY_VIBRATE_LONG_M, BandConstants.VIBRATE_LONG_METERS.toInt()).coerceIn(10, 80)
        set(value) = prefs.edit().putInt(KEY_VIBRATE_LONG_M, value.coerceIn(10, 80)).apply()

    var directionalVibration: Boolean
        get() = prefs.getBoolean(KEY_DIRECTIONAL_VIBRATION, true)
        set(value) = prefs.edit().putBoolean(KEY_DIRECTIONAL_VIBRATION, value).apply()

    var callSyncEnabled: Boolean
        get() = prefs.getBoolean(KEY_CALL_SYNC_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_CALL_SYNC_ENABLED, value).apply()

    var installedRpkVersionCode: Int
        get() = prefs.getInt(KEY_INSTALLED_RPK_VERSION_CODE, 0)
        set(value) = prefs.edit().putInt(KEY_INSTALLED_RPK_VERSION_CODE, value).apply()

    var installedRpkVersionName: String?
        get() = prefs.getString(KEY_INSTALLED_RPK_VERSION_NAME, null)?.takeIf { it.isNotBlank() }
        set(value) {
            if (value.isNullOrBlank()) prefs.edit().remove(KEY_INSTALLED_RPK_VERSION_NAME).apply()
            else prefs.edit().putString(KEY_INSTALLED_RPK_VERSION_NAME, value).apply()
        }

    var myRoutesBaseUrl: String
        get() = prefs.getString(KEY_MYROUTES_BASE_URL, DEFAULT_MYROUTES_BASE_URL)
            ?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: DEFAULT_MYROUTES_BASE_URL
        set(value) = prefs.edit()
            .putString(KEY_MYROUTES_BASE_URL, value.trim().trimEnd('/').ifBlank { DEFAULT_MYROUTES_BASE_URL })
            .apply()

    var myRoutesEnabled: Boolean
        get() = prefs.getBoolean(KEY_MYROUTES_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_MYROUTES_ENABLED, value).apply()

    var showTrafficLayer: Boolean
        get() = prefs.getBoolean(KEY_SHOW_TRAFFIC_LAYER, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_TRAFFIC_LAYER, value).apply()

    var showWeatherLayer: Boolean
        get() = prefs.getBoolean(KEY_SHOW_WEATHER_LAYER, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_WEATHER_LAYER, value).apply()

    var showFloodLayer: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FLOOD_LAYER, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FLOOD_LAYER, value).apply()

    var showCctvLayer: Boolean
        get() = prefs.getBoolean(KEY_SHOW_CCTV_LAYER, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_CCTV_LAYER, value).apply()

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
        const val ORIENTATION_LANDSCAPE_RIGHT = "landscape_right"
        const val LANDSCAPE_HAND_LEFT = "left"
        const val LANDSCAPE_HAND_RIGHT = "right"
        const val DEFAULT_MYROUTES_BASE_URL = "https://myroutes.muliaabdi.net"

        fun normalizeOrientation(orientation: String?): String = when (orientation) {
            ORIENTATION_LANDSCAPE, "landscape_left" -> ORIENTATION_LANDSCAPE
            ORIENTATION_LANDSCAPE_RIGHT -> ORIENTATION_LANDSCAPE_RIGHT
            else -> ORIENTATION_PORTRAIT
        }

        fun isLandscapeOrientation(orientation: String?): Boolean {
            val norm = normalizeOrientation(orientation)
            return norm == ORIENTATION_LANDSCAPE || norm == ORIENTATION_LANDSCAPE_RIGHT
        }

        fun isRightWristLandscape(orientation: String?): Boolean =
            normalizeOrientation(orientation) == ORIENTATION_LANDSCAPE_RIGHT

        fun orientationDisplayLabel(orientation: String?): String = when (normalizeOrientation(orientation)) {
            ORIENTATION_LANDSCAPE -> "Land. L"
            ORIENTATION_LANDSCAPE_RIGHT -> "Land. R"
            else -> "Port."
        }

        /**
         * Returns the clockwise rotation in degrees applied to the 176x176 map tile for the band:
         * +90 deg CW for left-wrist `"landscape"` (top edge left),
         * -90 deg CCW (270 deg) for right-wrist `"landscape_right"` (top edge right),
         * 0 deg for `"portrait"`.
         */
        fun mapRotationDegrees(orientation: String?): Float = when (normalizeOrientation(orientation)) {
            ORIENTATION_LANDSCAPE -> 90f
            ORIENTATION_LANDSCAPE_RIGHT -> -90f
            else -> 0f
        }

        /**
         * Un-rotates band touch deltas `(dx, dy)` in physical 192x490 panel coordinates
         * into upright 176x176 map canvas offset deltas `(mapDx, mapDy)`.
         */
        fun mapPanDelta(orientation: String?, dx: Int, dy: Int): Pair<Float, Float> =
            when (normalizeOrientation(orientation)) {
                ORIENTATION_LANDSCAPE -> dy.toFloat() to -dx.toFloat()
                ORIENTATION_LANDSCAPE_RIGHT -> -dy.toFloat() to dx.toFloat()
                else -> dx.toFloat() to dy.toFloat()
            }

        private const val PREFS_NAME = "bandnav_pairing_prefs"
        private const val KEY_MAC = "mac_address"
        private const val KEY_NAME = "device_name"
        private const val KEY_AUTH = "auth_key_hex"
        private const val KEY_HUD_WITHOUT_ROUTE = "hud_without_route"
        private const val KEY_TRAVEL_MODE = "travel_mode"
        private const val KEY_GOOGLE_MAPS_BRIDGE = "google_maps_bridge"
        private const val KEY_BAND_ORIENTATION = "band_orientation"
        private const val KEY_BAND_LANDSCAPE_HAND = "band_landscape_hand"
        private const val KEY_DARK_MODE = "dark_mode"
        private const val KEY_AUTO_SCREEN_OFF = "auto_screen_off"
        private const val KEY_NORTH_UP_LOCKED = "north_up_locked"
        private const val KEY_AVOID_TOLLS = "avoid_tolls"
        private const val KEY_VOICE_GUIDANCE = "voice_guidance_enabled"
        private const val KEY_UNIVERSAL_NOTIF = "universal_notif_enabled"
        private const val KEY_IMPERIAL_UNITS = "imperial_units"
        private const val KEY_BAND_MAP_ZOOM = "band_map_zoom"
        private const val KEY_ARROWS_ONLY = "arrows_only"
        private const val KEY_SPEED_LIMIT_MODE = "speed_limit_mode"
        private const val KEY_VIBRATE_SHORT_M = "vibrate_short_meters"
        private const val KEY_VIBRATE_LONG_M = "vibrate_long_meters"
        private const val KEY_DIRECTIONAL_VIBRATION = "directional_vibration"
        private const val KEY_CALL_SYNC_ENABLED = "call_sync_enabled"
        private const val KEY_INSTALLED_RPK_VERSION_CODE = "installed_rpk_version_code"
        private const val KEY_INSTALLED_RPK_VERSION_NAME = "installed_rpk_version_name"
        private const val KEY_MYROUTES_BASE_URL = "myroutes_base_url"
        private const val KEY_MYROUTES_ENABLED = "myroutes_enabled"
        private const val KEY_SHOW_TRAFFIC_LAYER = "show_traffic_layer"
        private const val KEY_SHOW_WEATHER_LAYER = "show_weather_layer"
        private const val KEY_SHOW_FLOOD_LAYER = "show_flood_layer"
        private const val KEY_SHOW_CCTV_LAYER = "show_cctv_layer"
    }
}
