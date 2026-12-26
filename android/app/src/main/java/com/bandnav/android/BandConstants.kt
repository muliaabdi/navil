package com.bandnav.android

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
    /** Cues fire this much travel time early to cover the delay until the band updates. */
    const val VIBRATE_LEAD_SECONDS = 2.0
    const val VIBRATE_REARM_METERS = 80.0
    const val TURN_REACHED_METERS = 10.0
    const val TURN_NEARBY_METERS = 30.0
    const val TURN_PASSED_MARGIN_METERS = 10.0

    const val MAP_REFRESH_METERS = 25f
    // Every 360 bytes of JPEG add one chunk to the upload.
    const val MAP_MAX_BYTES = 2_000
    const val MAP_REFRESH_HEADING_DEGREES = 15f
    const val MAP_REFRESH_INTERVAL_MS = 12_000L

    const val STREAM_INTERVAL_MS = 1_500L

    const val AUTO_SLEEP_WAKE_TURN_METERS = 120.0
    const val AUTO_SLEEP_GRACE_MS = 10_000L
    const val COMPASS_MAX_SPEED_MS = 1.5f
    const val COMPASS_MIN_PUSH_INTERVAL_MS = 1_200L
    const val COMPASS_SMOOTH_ALPHA = 0.18f
    const val OFF_ROUTE_ALERT_METERS = 45.0
}
