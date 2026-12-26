package com.bandnav.android.model

enum class TravelMode {
    MOTOR, CAR, BIKE, HIKE, WALK;

    val isOnFoot: Boolean get() = this == HIKE || this == WALK
}
