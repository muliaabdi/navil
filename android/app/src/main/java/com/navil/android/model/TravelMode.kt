package com.navil.android.model

enum class TravelMode {
    MOTOR, CAR, BIKE, HIKE, WALK;

    val isOnFoot: Boolean get() = this == HIKE || this == WALK

    fun toMyRoutesMode(): String? = when (this) {
        MOTOR -> "motorcycle"
        CAR -> "car"
        BIKE, HIKE, WALK -> null
    }
}
