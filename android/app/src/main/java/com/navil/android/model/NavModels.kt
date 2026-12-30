package com.navil.android.model

import kotlin.math.roundToInt

data class GeoCoord(
    val latitude: Double,
    val longitude: Double
)

enum class TurnManeuver(val label: String) {
    STRAIGHT("Straight"),
    TURN_LEFT("Turn left"),
    TURN_RIGHT("Turn right"),
    SLIGHT_LEFT("Slight left"),
    SLIGHT_RIGHT("Slight right"),
    SHARP_LEFT("Sharp left"),
    SHARP_RIGHT("Sharp right"),
    KEEP_LEFT("Keep left"),
    KEEP_RIGHT("Keep right"),
    FORK_LEFT("Fork left"),
    FORK_RIGHT("Fork right"),
    ROUNDABOUT("Roundabout"),
    U_TURN("U-turn"),
    ARRIVE("Arrive");

    companion object {
        // Valhalla DirectionsLeg.Maneuver.Type values.
        fun fromValhalla(type: Int): TurnManeuver = when (type) {
            4, 5, 6 -> ARRIVE
            9, 37 -> SLIGHT_RIGHT
            10 -> TURN_RIGHT
            11 -> SHARP_RIGHT
            12, 13 -> U_TURN
            14 -> SHARP_LEFT
            15 -> TURN_LEFT
            16, 38 -> SLIGHT_LEFT
            18, 23 -> KEEP_RIGHT
            19, 24 -> KEEP_LEFT
            20 -> FORK_RIGHT
            21 -> FORK_LEFT
            26, 27 -> ROUNDABOUT
            else -> STRAIGHT
        }

        fun fromOsrm(type: String, modifier: String?): TurnManeuver {
            val t = type.lowercase()
            val m = modifier.orEmpty().lowercase()
            return when {
                t == "arrive" -> ARRIVE
                t == "roundabout" || t == "rotary" || t.contains("roundabout") -> ROUNDABOUT
                m.contains("uturn") -> U_TURN
                m.contains("sharp left") -> SHARP_LEFT
                m.contains("sharp right") -> SHARP_RIGHT
                t == "fork" && m.contains("left") -> FORK_LEFT
                t == "fork" && m.contains("right") -> FORK_RIGHT
                (t == "off ramp" || t == "on ramp") && m.contains("left") -> KEEP_LEFT
                (t == "off ramp" || t == "on ramp") && m.contains("right") -> KEEP_RIGHT
                m.contains("slight left") -> SLIGHT_LEFT
                m.contains("slight right") -> SLIGHT_RIGHT
                m.contains("left") -> TURN_LEFT
                m.contains("right") -> TURN_RIGHT
                else -> STRAIGHT
            }
        }

        fun fromMyRoutes(type: String?, modifier: String?, exit: Int? = null): TurnManeuver {
            if (exit != null && exit > 0) return ROUNDABOUT
            val t = type?.trim().orEmpty()
            if (t.isEmpty() && modifier.isNullOrBlank()) return STRAIGHT
            return fromOsrm(t, modifier)
        }
    }
}

data class PlaceResult(
    val name: String,
    val subtitle: String,
    val coord: GeoCoord
)

data class NavStep(
    val maneuver: TurnManeuver,
    val distanceMeters: Double,
    val streetName: String,
    val endCoord: GeoCoord,
    val roundaboutExit: Int = 0
) {
    fun formattedDistance(): String = formatDistanceMeters(distanceMeters)
}

data class TrafficSegment(
    val coordinates: List<GeoCoord>,
    val congestion: String,
    val colorHex: String,
    val distanceMeters: Double = 0.0,
    val durationSeconds: Double = 0.0
)

data class RouteData(
    val destinationName: String,
    val geometry: List<GeoCoord>,
    val steps: List<NavStep>,
    val totalDistanceMeters: Double,
    val totalDurationSeconds: Double,
    val alternatives: List<RouteData> = emptyList(),
    val trafficSegments: List<TrafficSegment> = emptyList(),
    val engine: String? = null,
    val hasLiveTraffic: Boolean = false,
    val typicalDurationSeconds: Double? = null
)

data class NavUiState(
    val location: GeoCoord? = null,
    val predictedLocation: GeoCoord? = null,
    val speedKmh: Int = 0,
    val headingDegrees: Float = 0f,
    val isSearching: Boolean = false,
    val searchResults: List<PlaceResult> = emptyList(),
    val activeRoute: RouteData? = null,
    val currentStep: NavStep? = null,
    val nextStep: NavStep? = null,
    val isNavigating: Boolean = false,
    val isRerouting: Boolean = false,
    val errorMessage: String? = null,
    val remainingDistanceMeters: Double = 0.0,
    val etaSeconds: Double = 0.0,
    val turnProgress: Int = -1,
    val isOffRoute: Boolean = false,
    val offRouteMeters: Int = 0,
    val northUpLocked: Boolean = false,
    val viaPoints: List<PlaceResult> = emptyList(),
    val activeDestination: PlaceResult? = null,
    val sharedMarker: PlaceResult? = null,
    val phoneBatteryPct: Int = -1,
    val gpsOk: Boolean = false
)

data class BandDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val isLikelyXiaomi: Boolean
)

data class BandPairingKey(
    val keyHex: String,
    val macAddress: String?,
    val deviceName: String,
    val sourceLabel: String
) {
    val preview: String
        get() = "${keyHex.take(4)}••••${keyHex.takeLast(4)}"
}

data class BleUiState(
    val bluetoothEnabled: Boolean = false,
    val isScanning: Boolean = false,
    val filterXiaomiOnly: Boolean = true,
    val totalDiscoveredCount: Int = 0,
    val status: String = "Disconnected",
    val connectedDeviceName: String? = null,
    val discoveredDevices: List<BandDevice> = emptyList(),
    val discoveredServices: List<String> = emptyList(),
    val logs: List<String> = emptyList()
)

fun formatDistanceMeters(meters: Double, imperial: Boolean = false): String {
    if (imperial) {
        val feet = meters * 3.28084
        if (feet >= 528.0) {
            return String.format(java.util.Locale.US, "%.1f mi", meters / 1609.344)
        }
        val roundedFt = ((feet / 10.0).roundToInt() * 10).coerceAtLeast(0)
        return "$roundedFt ft"
    }
    if (meters >= 1000.0) {
        return String.format(java.util.Locale.US, "%.1f km", meters / 1000.0)
    }
    val rounded = ((meters / 5.0).roundToInt() * 5).coerceAtLeast(0)
    return "$rounded m"
}

fun formatSpeed(speedKmh: Int, imperial: Boolean = false): Int =
    if (imperial) (speedKmh * 0.621371).roundToInt().coerceAtLeast(0) else speedKmh.coerceAtLeast(0)

fun speedUnitLabel(imperial: Boolean = false): String = if (imperial) "mph" else "km/h"

fun formatHudStatus(
    etaSeconds: Double,
    remainingMeters: Double,
    isOffRoute: Boolean,
    offRouteMeters: Int,
    nowMillis: Long = System.currentTimeMillis(),
    timeZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    imperial: Boolean = false
): String {
    if (isOffRoute) {
        val dist = if (imperial) {
            formatDistanceMeters(offRouteMeters.coerceAtLeast(0).toDouble(), imperial = true)
        } else if (offRouteMeters >= 1000) {
            formatDistanceMeters(offRouteMeters.toDouble())
        } else {
            "${offRouteMeters.coerceAtLeast(0)} m"
        }
        return "Off route · $dist"
    }
    if (remainingMeters <= 0.0 && etaSeconds <= 0.0) return ""
    val arrival = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        .apply { this.timeZone = timeZone }
        .format(java.util.Date(nowMillis + (etaSeconds.coerceAtLeast(0.0) * 1000).toLong()))
    return "$arrival · ${formatDistanceMeters(remainingMeters.coerceAtLeast(0.0), imperial = imperial)}"
}
