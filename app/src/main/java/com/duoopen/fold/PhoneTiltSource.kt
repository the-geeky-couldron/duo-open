package com.duoopen.fold

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import kotlin.math.exp

/**
 * Reads the phone's motion sensors and delivers relative left/right phone roll
 * via [TiltTracker]. Works on any Android phone — foldable or slab — with zero
 * runtime permissions.
 *
 * Picks the best available sensor automatically:
 * 1. `TYPE_GAME_ROTATION_VECTOR` (gyro + accel, no magnetic interference, works
 *    even when holding the phone completely vertically);
 * 2. `TYPE_ROTATION_VECTOR` (with magnetometer);
 * 3. `TYPE_GRAVITY` (devices without a gyroscope);
 * 4. `TYPE_ACCELEROMETER` (low-pass filtered fallback).
 *
 * Callers must only keep this started while the surface/screen is active so
 * continuous IMU delivery uses zero battery when idle or asleep.
 */
class PhoneTiltSource(
    context: Context,
    private val displayRotation: () -> Int = { Surface.ROTATION_0 },
    private val recenterHoldS: Float = TiltTracker.DEFAULT_RECENTER_HOLD_S,
    private val onTilt: (TiltSample) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val tracker = TiltTracker(recenterHoldS = recenterHoldS)
    private val quatBuf = FloatArray(4)

    /** Selected motion sensor, or null on an emulator/device with no IMU. */
    val sensor: Sensor? = pickSensor()

    val hasSensor: Boolean get() = sensor != null

    /** True when using a gyroscope-fused quaternion sensor (works at all vertical angles). */
    val usesQuaternion: Boolean
        get() = sensor?.type == Sensor.TYPE_GAME_ROTATION_VECTOR || sensor?.type == Sensor.TYPE_ROTATION_VECTOR

    var autoRecenter: Boolean
        get() = tracker.autoRecenter
        set(value) {
            tracker.autoRecenter = value
        }

    var started: Boolean = false
        private set

    val lastSample: TiltSample get() = tracker.lastSample

    var rateHz: Float = 0f
        private set

    private var lastEventUptime = 0L
    private var rateWindowStart = 0L
    private var rateWindowCount = 0

    // Low-pass filter state for the raw accelerometer fallback.
    private var accelInit = false
    private var accelGx = 0f
    private var accelGy = 0f
    private var accelGz = 0f
    private var lastAccelNanos = 0L

    fun start() {
        if (started) return
        val s = sensor ?: return
        val sm = sensorManager ?: return
        tracker.reset()
        accelInit = false
        lastAccelNanos = 0L
        started = runCatching {
            sm.registerListener(this, s, SAMPLING_PERIOD_US)
        }.onFailure { Log.w(TAG, "register failed for ${s.name}: ${it.message}") }.getOrDefault(false)
        if (started) Log.i(TAG, "tilt sensor started: ${s.name} (type=${s.type})")
    }

    fun stop() {
        if (!started) return
        started = false
        sensorManager?.unregisterListener(this)
        rateHz = 0f
        rateWindowStart = 0L
        rateWindowCount = 0
        Log.i(TAG, "tilt sensor stopped")
    }

    /** Makes the phone's current holding pose the neutral/clear reference. */
    fun recenter() {
        tracker.recenter()
        onTilt(tracker.lastSample)
    }

    fun lastEventAgeMs(): Long =
        if (lastEventUptime == 0L) Long.MAX_VALUE else SystemClock.uptimeMillis() - lastEventUptime

    fun statusText(): String {
        val s = sensor ?: return "No motion sensor found on this device"
        val kind = if (usesQuaternion) "gyro + accel" else "gravity fallback"
        val rate = if (started && rateHz > 0f) "%.0f Hz".format(rateHz) else if (started) "starting" else "idle"
        val deg = "%.0f°".format(lastSample.angleDeg)
        return "${s.name.trim()} ($kind) · $rate · tilt $deg"
    }

    fun report(): String = buildString {
        appendLine("Duo Open phone tilt sensor report")
        appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) android=${Build.VERSION.RELEASE}")
        appendLine("selected=${sensor?.name ?: "none"} type=${sensor?.type ?: -1} quaternion=$usesQuaternion started=$started rate=${"%.1f".format(rateHz)}Hz")
        appendLine("last: angle=${"%.1f".format(lastSample.angleDeg)}° dir=(${"%.2f".format(lastSample.dirX)}, ${"%.2f".format(lastSample.dirY)}) speed=${"%.1f".format(lastSample.speedDps)}°/s")
        for (type in CANDIDATE_TYPES) {
            val s = sensorManager?.getDefaultSensor(type)
            appendLine("- type=$type: ${s?.let { "${it.name} vendor=${it.vendor} minDelay=${it.minDelay}us" } ?: "unavailable"}")
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val s = sensor ?: return
        if (event.sensor.type != s.type) return

        val now = SystemClock.uptimeMillis()
        tickRate(now)
        lastEventUptime = now

        val rot = runCatching { displayRotation() }.getOrDefault(Surface.ROTATION_0)
        val sample = when (s.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getQuaternionFromVector(quatBuf, event.values)
                // getQuaternionFromVector returns [w, x, y, z].
                tracker.onQuaternion(
                    qx = quatBuf[1],
                    qy = quatBuf[2],
                    qz = quatBuf[3],
                    qw = quatBuf[0],
                    timestampNanos = event.timestamp,
                    displayRotation = rot,
                )
            }
            Sensor.TYPE_GRAVITY -> {
                if (event.values.size < 3) return
                tracker.onGravity(event.values[0], event.values[1], event.values[2], event.timestamp, rot)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (event.values.size < 3) return
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                if (!accelInit || lastAccelNanos == 0L || event.timestamp - lastAccelNanos > 1_000_000_000L) {
                    accelGx = ax; accelGy = ay; accelGz = az
                    accelInit = true
                } else {
                    val dtS = ((event.timestamp - lastAccelNanos) / 1e9f).coerceIn(0.001f, 0.25f)
                    val alpha = 1f - exp(-dtS / ACCEL_LPF_TAU_S)
                    accelGx += (ax - accelGx) * alpha
                    accelGy += (ay - accelGy) * alpha
                    accelGz += (az - accelGz) * alpha
                }
                lastAccelNanos = event.timestamp
                tracker.onGravity(accelGx, accelGy, accelGz, event.timestamp, rot)
            }
            else -> return
        }
        onTilt(sample)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun pickSensor(): Sensor? {
        val sm = sensorManager ?: return null
        for (type in CANDIDATE_TYPES) {
            sm.getDefaultSensor(type)?.let { return it }
        }
        return null
    }

    private fun tickRate(now: Long) {
        if (rateWindowStart == 0L || now - lastEventUptime > 1_000L) {
            rateWindowStart = now
            rateWindowCount = 0
        }
        rateWindowCount++
        val elapsed = now - rateWindowStart
        if (elapsed >= 500L) {
            rateHz = rateWindowCount * 1000f / elapsed
            rateWindowStart = now
            rateWindowCount = 0
        }
    }

    private companion object {
        const val TAG = "DuoTilt"
        /** ~50 Hz: smooth for 60/120 Hz Choreographer ease, gentle on the sensor hub. */
        const val SAMPLING_PERIOD_US = 20_000
        const val ACCEL_LPF_TAU_S = 0.12f
        val CANDIDATE_TYPES = intArrayOf(
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GRAVITY,
            Sensor.TYPE_ACCELEROMETER,
        )
    }
}
