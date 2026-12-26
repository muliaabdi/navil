package com.bandnav.android.service

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.bandnav.android.BandConstants
import kotlin.math.abs

object CompassMath {
    fun normalizeDegrees(deg: Float): Float = ((deg % 360f) + 360f) % 360f

    fun smoothAzimuthDegrees(
        currentDeg: Float,
        targetDeg: Float,
        alpha: Float = BandConstants.COMPASS_SMOOTH_ALPHA
    ): Float {
        val cur = normalizeDegrees(currentDeg)
        val tgt = normalizeDegrees(targetDeg)
        val delta = ((tgt - cur + 540f) % 360f) - 180f
        return normalizeDegrees(cur + alpha.coerceIn(0f, 1f) * delta)
    }

    fun angularDeltaDegrees(a: Float, b: Float): Float {
        val cur = normalizeDegrees(a)
        val tgt = normalizeDegrees(b)
        return abs(((tgt - cur + 540f) % 360f) - 180f)
    }
}

/**
 * Low-rate smoothed compass listener for walking and stationary heading-up orientation.
 * Prefers [Sensor.TYPE_ROTATION_VECTOR] and falls back to accelerometer + magnetometer fusion.
 */
class CompassHeadingTracker(
    context: Context,
    private val onHeadingChanged: (Float) -> Unit
) {
    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasMagnetic = false
    private var running = false
    private var smoothedDeg: Float? = null
    private var lastPushedDeg: Float? = null
    private var lastPushMs = 0L

    val latestAzimuthDegrees: Float?
        get() = smoothedDeg

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val rawAzimuth = when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    SensorManager.getOrientation(rotationMatrix, orientationAngles)
                    CompassMath.normalizeDegrees(Math.toDegrees(orientationAngles[0].toDouble()).toFloat())
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    System.arraycopy(event.values, 0, gravity, 0, minOf(3, event.values.size))
                    hasGravity = true
                    computeFallbackAzimuth() ?: return
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    System.arraycopy(event.values, 0, geomagnetic, 0, minOf(3, event.values.size))
                    hasMagnetic = true
                    computeFallbackAzimuth() ?: return
                }
                else -> return
            }

            val next = smoothedDeg?.let { CompassMath.smoothAzimuthDegrees(it, rawAzimuth) } ?: rawAzimuth
            smoothedDeg = next
            val nowMs = SystemClock.elapsedRealtime()
            val prev = lastPushedDeg
            if (
                nowMs - lastPushMs >= BandConstants.COMPASS_MIN_PUSH_INTERVAL_MS &&
                (prev == null || CompassMath.angularDeltaDegrees(prev, next) >= MIN_HEADING_SHIFT_DEG)
            ) {
                lastPushedDeg = next
                lastPushMs = nowMs
                onHeadingChanged(next)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun start() {
        if (running) return
        val sm = sensorManager ?: return
        runCatching {
            val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val registered = if (rot != null) {
                sm.registerListener(listener, rot, SensorManager.SENSOR_DELAY_UI)
            } else {
                val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
                accel != null && mag != null &&
                    sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI) &&
                    sm.registerListener(listener, mag, SensorManager.SENSOR_DELAY_UI)
            }
            running = registered
        }
    }

    fun stop() {
        if (!running) return
        running = false
        hasGravity = false
        hasMagnetic = false
        smoothedDeg = null
        lastPushedDeg = null
        runCatching { sensorManager?.unregisterListener(listener) }
    }

    private fun computeFallbackAzimuth(): Float? {
        if (!hasGravity || !hasMagnetic) return null
        if (!SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) return null
        SensorManager.getOrientation(rotationMatrix, orientationAngles)
        return CompassMath.normalizeDegrees(Math.toDegrees(orientationAngles[0].toDouble()).toFloat())
    }

    private companion object {
        const val MIN_HEADING_SHIFT_DEG = 6f
    }
}
