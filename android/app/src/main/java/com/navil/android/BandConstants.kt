package com.navil.android

/** Values shared across the Android app; keep in step with ios/Services/NavilConstants.swift. */
object BandConstants {
    /** Must match `package` in band-app/src/manifest.json. */
    const val BAND_PACKAGE = "com.bandnav.band"
    const val RPK_ASSET = "navil.rpk"
    const val WATCHFACE_ASSET = "navil.face"
    const val WATCHFACE_ID = "920260001"

    const val VIBRATE_SHORT_METERS = 50.0
    const val VIBRATE_LONG_METERS = 30.0
    const val VIBRATE_REPEAT_MIN_SPEED_KMH = 3
    /** `distanceMeters` is already projected 2.0 s forward via `LOOKAHEAD_SECONDS = 2.0`; keep at 0.0 to avoid double-counting. */
    const val VIBRATE_LEAD_SECONDS = 0.0
    const val VIBRATE_REARM_METERS = 80.0
    const val LOOKAHEAD_SECONDS = 2.0
    const val LOOKAHEAD_MIN_SPEED_MS = 2.0
    const val LOOKAHEAD_MAX_METERS = 36.0
    const val LOOKAHEAD_MAX_ACCURACY_METERS = 25.0
    const val ARRIVAL_RADIUS_METERS = 20.0
    const val TURN_REACHED_METERS = 10.0
    const val TURN_NEARBY_METERS = 30.0
    const val TURN_PASSED_MARGIN_METERS = 10.0

    const val MAP_REFRESH_METERS = 12f
    // Cap at 2,800 B (~7-8 chunks) of metadata-free baseline sRGB JPEG to keep Mi Band 9 FW 2.3.98 stable over multi-km rides.
    const val MAP_MAX_BYTES = 2_800
    const val MAP_REFRESH_HEADING_DEGREES = 12f
    const val MAP_MIN_INTERVAL_MS = 1_800L
    const val MAP_REFRESH_INTERVAL_MS = 7_000L

    const val STREAM_INTERVAL_MS = 800L

    const val AUTO_SLEEP_WAKE_TURN_METERS = 200.0
    const val AUTO_SLEEP_GRACE_MS = 10_000L
    const val COMPASS_MAX_SPEED_MS = 1.5f
    const val COMPASS_MIN_PUSH_INTERVAL_MS = 500L
    const val COMPASS_SMOOTH_ALPHA = 0.30f
    const val OFF_ROUTE_ALERT_METERS = 45.0

    const val BAND_MAP_ZOOM_MIN = 16
    const val BAND_MAP_ZOOM_DEFAULT = 17
    const val BAND_MAP_ZOOM_MAX = 18
    const val SPEED_LIMIT_OFF = 0
    const val SPEED_LIMIT_AUTO = -1
    const val OVERSPEED_TOLERANCE_KMH = 2
    const val OVERSPEED_COOLDOWN_MS = 15_000L
}
