package com.steadymotion.camera.stab

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * "Steady" digital stabilisation: fuses the gyroscope with the accelerometer
 * into a horizon-levelling roll correction plus a counter-pan shake term,
 * applied as a GL crop/rotate transform on top of the phone's hardware
 * OIS + gyro-EIS.
 *
 * Method (complementary filter in screen space, portrait-locked app):
 *
 *  - The phone rotates about the view axis (device +Z for the back camera in
 *    portrait) at rate wz (rad/s). The displayed horizon tilt therefore is
 *    theta_display = -integral(wz dt). Integrated gyro gives a fast, but
 *    slowly drifting tilt; the accelerometer gives an absolute, drift-free
 *    tilt via atan2 of its low-passed gravity projection. A complementary
 *    blend (tau ~ 1.5 s) combines both: instant response, no drift.
 *
 *  - Lateral shake is tracked as low-passed gyro rates about device X/Y and
 *    converted into a small counter-translation of the sampling window.
 *
 *  - Everything is amplitude-limited and smoothed; cropScale grows with the
 *    instantaneous correction so the sampling rectangle never leaves the
 *    frame (no black edges, no "breathing" artefacts).
 *
 * Per-frame cost is a handful of float ops at gyro rate (200 Hz) - negligible
 * even at the iQOO Z10's little-cluster frequency.
 */
class Stabilizer(
    @Suppress("unused") private val sensorOrientation: Int,
    steadyEnabled: Boolean
) : SensorEventListener {

    /** Toggled from the UI (Steady chip); read on every frame. */
    @Volatile
    private var steady = steadyEnabled

    fun setSteadyEnabled(enabled: Boolean) {
        steady = enabled
    }

    private val neutral = floatArrayOf(0f, 0f, 0f, 1.0f)

    private companion object {
        const val RAD2DEG = 57.29577951308232f

        // Roll levelling.
        const val MAX_ROLL_CORRECTION_DEG = 5.0f
        const val ACCEL_TAU_S = 1.5f          // time constant of accel correction
        const val ROLL_SMOOTH_ALPHA = 0.25f   // per-20ms smoothing of output

        // Counter-pan (translation).
        const val MAX_PAN_CORRECTION = 0.045f // fraction of frame dimension
        const val PAN_LP_TAU_S = 0.25f
        const val PAN_GAIN = 0.9f             // rad/s of pan shake -> 1.0 offset unit

        // Crop.
        const val BASE_CROP = 1.05f
        const val MAX_CROP = 1.24f
    }

    private var sensorManager: SensorManager? = null

    // Roll state.
    private var lastGyroTs = 0L
    private var rollIntegratedDeg = 0f   // gyro-integrated horizon tilt
    private val gravityLp = floatArrayOf(0f, 0f, -9.81f)
    private var haveGravity = false
    private var rollCorrectionDeg = 0f   // smoothed output correction

    // Pan state.
    private val panLp = FloatArray(2)    // low-passed gyro x/y rates
    private var panX = 0f
    private var panY = 0f

    // Output snapshot [rollDeg, tx, ty, cropScale].
    @Volatile
    private var output = floatArrayOf(0f, 0f, 0f, if (steadyEnabled) BASE_CROP else 1.0f)

    fun start(manager: SensorManager) {
        stop() // never register twice across activity restarts
        sensorManager = manager
        manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
        sensorManager = null
    }

    /** Latest correction snapshot for the current frame. */
    fun sample(): FloatArray = if (!steady) neutral else output

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> onGyro(event)
            Sensor.TYPE_ACCELEROMETER -> onAccel(event)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onAccel(event: SensorEvent) {
        val a = 0.15f
        gravityLp[0] += a * (event.values[0] - gravityLp[0])
        gravityLp[1] += a * (event.values[1] - gravityLp[1])
        gravityLp[2] += a * (event.values[2] - gravityLp[2])
        if (!haveGravity && abs(gravityLp[1]) + abs(gravityLp[0]) > 2f) {
            haveGravity = true
            // Seed the integrated roll from the accelerometer so the first
            // frames are already level.
            rollIntegratedDeg = accelTiltDeg()
        }
    }

    private fun accelTiltDeg(): Float {
        // Horizon tilt as seen on the portrait screen (CCW positive).
        return Math.toDegrees(atan2(gravityLp[0], -gravityLp[1]).toDouble()).toFloat()
    }

    private fun onGyro(event: SensorEvent) {
        if (!steady || !haveGravity) return
        val ts = event.timestamp
        val wz = event.values[2]
        val wx = event.values[0]
        val wy = event.values[1]

        if (lastGyroTs != 0L) {
            val dt = (ts - lastGyroTs) * 1e-9f
            if (dt in 1e-5f..0.5f) {
                // 1) Gyro integration of displayed tilt (opposite of phone roll).
                rollIntegratedDeg -= wz * dt * RAD2DEG

                // 2) Complementary pull toward the drift-free accelerometer tilt.
                val accelDeg = accelTiltDeg()
                var diff = accelDeg - rollIntegratedDeg
                while (diff > 180f) diff -= 360f
                while (diff < -180f) diff += 360f
                rollIntegratedDeg += diff * (dt / ACCEL_TAU_S)

                // 3) Smoothed, clamped correction applied to the image.
                val target = (-rollIntegratedDeg).coerceIn(-MAX_ROLL_CORRECTION_DEG, MAX_ROLL_CORRECTION_DEG)
                val alpha = ROLL_SMOOTH_ALPHA * (dt / 0.02f).coerceIn(0.1f, 1f)
                rollCorrectionDeg += alpha * (target - rollCorrectionDeg)

                // 4) Counter-pan from low-passed lateral rotation rates.
                val k = exp(-dt / PAN_LP_TAU_S)
                panLp[0] = panLp[0] * k + wx * (1f - k)
                panLp[1] = panLp[1] * k + wy * (1f - k)
                val txTarget = (-panLp[1] * PAN_GAIN).coerceIn(-MAX_PAN_CORRECTION, MAX_PAN_CORRECTION)
                val tyTarget = (panLp[0] * PAN_GAIN).coerceIn(-MAX_PAN_CORRECTION, MAX_PAN_CORRECTION)
                panX += alpha * (txTarget - panX)
                panY += alpha * (tyTarget - panY)

                // 5) Crop margin that always covers roll + pan.
                val rad = Math.toRadians(abs(rollCorrectionDeg).toDouble()).toFloat()
                val cover = cos(rad) + abs(sin(rad)) * 1.4142f
                var crop = BASE_CROP * cover
                crop += (abs(panX) + abs(panY)) * 0.6f
                crop = crop.coerceAtMost(MAX_CROP)

                val out = output
                out[0] = rollCorrectionDeg
                out[1] = panX
                out[2] = panY
                out[3] = crop
            }
        }
        lastGyroTs = ts
    }
}
