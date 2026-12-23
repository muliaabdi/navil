package com.bandnav.android

/** Values shared across the Android app; keep in step with ios/Services/NavilConstants.swift. */
object BandConstants {
    /** Must match `package` in band-app/src/manifest.json. */
    const val BAND_PACKAGE = "com.bandnav.band"
    const val RPK_ASSET = "navil.rpk"

    const val VIBRATE_SHORT_METERS = 50.0
    const val VIBRATE_LONG_METERS = 25.0

    const val MAP_REFRESH_METERS = 25f
    const val MAP_REFRESH_HEADING_DEGREES = 15f
    const val MAP_REFRESH_INTERVAL_MS = 12_000L

    const val STREAM_INTERVAL_MS = 1_500L
}
