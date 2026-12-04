package com.duoopen.fold

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Instantaneous relative side-to-side phone tilt in screen pixel coordinates.
 *
 * @param angleDeg tilt magnitude in degrees away from the neutral holding pose.
 * @param dirX unit vector X in screen pixel coords (`+1` = right edge tilting away, `-1` = left).
 * @param dirY unit vector Y in screen pixel coords (`0` for horizontal-only roll).
 * @param speedDps smoothed angular roll speed in degrees per second.
 */
data class TiltSample(
    val angleDeg: Float = 0f,
    val dirX: Float = 1f,
    val dirY: Float = 0f,
    val speedDps: Float = 0f,
)

/**
 * Tracks side-to-side (left/right roll) phone tilt away from the user's neutral
 * holding pose. Pure Kotlin, no Android dependencies.
 *
 * Uses orientation quaternions (`TYPE_GAME_ROTATION_VECTOR` / `TYPE_ROTATION_VECTOR`)
 * whenever available so rolling the phone left/right works identically whether
 * it is flat on a desk, held at 45°, or held completely vertically (where
 * gravity alone cannot observe rotation around the vertical screen axis). Falls
 * back cleanly to gravity vectors (`TYPE_GRAVITY` / low-pass accelerometer) on
 * phones without a gyroscope.
 *
 * Key properties:
 * - **Roll-only decomposition**: both forward/backward pitch (top/bottom tilt)
 *   and in-plane Z-spin (steering-wheel rotation) are absorbed into the
 *   reference pose via swing-twist decomposition, so raising/lowering the phone
 *   never triggers false frost or drifts the roll baseline.
 * - **Two-speed adaptive baseline** (when [autoRecenter] is true): tiny drifts
 *   inside the deadzone are absorbed slowly; active tilting locks the neutral
 *   pose so returning upright hits 0° cleanly with no opposite-side overshoot;
 *   holding still at a new posture past [recenterHoldS] smoothly adopts that
 *   new angle as neutral.
 */
class TiltTracker(
    var autoRecenter: Boolean = true,
    /** Seconds held still at a tilted posture before smoothly recentering. */
    var recenterHoldS: Float = DEFAULT_RECENTER_HOLD_S,
) {
    private data class Quat(val x: Float, val y: Float, val z: Float, val w: Float)
    private data class Vec3(val x: Float, val y: Float, val z: Float)

    private var refQ: Quat? = null
    private var curQ: Quat? = null

    private var refG: Vec3? = null
    private var curG: Vec3? = null

    private var lastNanos = Long.MIN_VALUE
    private var lastRotation = -1
    private var stillSinceNanos = Long.MIN_VALUE

    private var speedDps = 0f
    private var dirX = 1f

    var lastSample: TiltSample = TiltSample()
        private set

    /** Makes the latest pose the new flat/clear baseline immediately. */
    fun recenter() {
        refQ = curQ
        refG = curG
        stillSinceNanos = Long.MIN_VALUE
        speedDps = 0f
        lastSample = TiltSample(angleDeg = 0f, dirX = dirX, dirY = 0f, speedDps = 0f)
    }

    /** Clears all state (the next sample establishes a fresh neutral pose). */
    fun reset() {
        refQ = null
        curQ = null
        refG = null
        curG = null
        lastNanos = Long.MIN_VALUE
        lastRotation = -1
        stillSinceNanos = Long.MIN_VALUE
        speedDps = 0f
        lastSample = TiltSample(angleDeg = 0f, dirX = dirX, dirY = 0f, speedDps = 0f)
    }

    /**
     * Feeds a device orientation quaternion `(x, y, z, w)` from
     * `TYPE_GAME_ROTATION_VECTOR` or `TYPE_ROTATION_VECTOR`.
     *
     * @param displayRotation Android `Surface.ROTATION_*` (0, 1, 2, or 3).
     */
    fun onQuaternion(
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        timestampNanos: Long,
        displayRotation: Int = 0,
    ): TiltSample {
        val cur = normalize(qx, qy, qz, qw) ?: return lastSample
        val prevCur = curQ
        curQ = cur

        val gap = if (lastNanos == Long.MIN_VALUE) Long.MAX_VALUE else timestampNanos - lastNanos
        val rotationChanged = lastRotation != -1 && lastRotation != displayRotation
        val existingRef = refQ
        if (existingRef == null || gap > WAKE_GAP_NANOS || gap < 0L || rotationChanged) {
            refQ = cur
            lastNanos = timestampNanos
            lastRotation = displayRotation
            stillSinceNanos = Long.MIN_VALUE
            speedDps = 0f
            return TiltSample(0f, dirX, 0f, 0f).also { lastSample = it }
        }

        val dtS = (gap / 1e9f).coerceIn(MIN_DT_S, MAX_DT_S)
        lastNanos = timestampNanos
        lastRotation = displayRotation

        val landscape = displayRotation == 1 || displayRotation == 3

        // Physical angular speed around the screen's roll axis (independent of refQ drift).
        val physRollDeltaDeg = if (prevCur != null) {
            val dQ = canonical(mul(conj(prevCur), cur))
            val axisComp = kotlin.math.abs(if (landscape) dQ.x else dQ.y)
            2f * atan2(axisComp, dQ.w) * RAD_TO_DEG
        } else 0f

        // Relative rotation in the device frame: cur = ref * qRel.
        val qRel = canonical(mul(conj(existingRef), cur))

        // Decompose qRel = qSwing * qRoll where qRoll is pure rotation around
        // the screen's vertical roll axis (device Y in portrait, device X in
        // landscape). Absorb qSwing (top/bottom pitch + in-plane Z-spin) into
        // ref so only side-to-side roll remains.
        val (qSwing, rollRad) = splitRoll(qRel, landscape)
        val ref = normalizeQuat(mul(existingRef, qSwing))

        val signedScreenRollRad = rollSign(displayRotation) * rollRad
        val sample = finishSample(signedScreenRollRad, physRollDeltaDeg, dtS, timestampNanos)

        // Adaptive recentering of refQ toward cur along the remaining roll.
        val recenterTau = recenterTau(sample.angleDeg, timestampNanos)
        refQ = if (recenterTau > 0f) {
            val alpha = 1f - exp(-dtS / recenterTau)
            slerp(ref, cur, alpha)
        } else {
            ref
        }

        lastSample = sample
        return sample
    }

    /**
     * Fallback for devices without a gyroscope: feeds the gravity vector
     * `(gx, gy, gz)` in Android sensor coordinates (world UP in device frame).
     */
    fun onGravity(
        gx: Float,
        gy: Float,
        gz: Float,
        timestampNanos: Long,
        displayRotation: Int = 0,
    ): TiltSample {
        val len = sqrt(gx * gx + gy * gy + gz * gz)
        if (!len.isFinite() || len < 1e-3f) return lastSample
        val cur = Vec3(gx / len, gy / len, gz / len)
        val prevCur = curG
        curG = cur

        val gap = if (lastNanos == Long.MIN_VALUE) Long.MAX_VALUE else timestampNanos - lastNanos
        val rotationChanged = lastRotation != -1 && lastRotation != displayRotation
        val existingRef = refG
        if (existingRef == null || gap > WAKE_GAP_NANOS || gap < 0L || rotationChanged) {
            refG = cur
            lastNanos = timestampNanos
            lastRotation = displayRotation
            stillSinceNanos = Long.MIN_VALUE
            speedDps = 0f
            return TiltSample(0f, dirX, 0f, 0f).also { lastSample = it }
        }

        val dtS = (gap / 1e9f).coerceIn(MIN_DT_S, MAX_DT_S)
        lastNanos = timestampNanos
        lastRotation = displayRotation

        val landscape = displayRotation == 1 || displayRotation == 3

        val physRollDeltaDeg = if (prevCur != null) {
            val dQ = gravityDeltaQuat(prevCur, cur)
            val axisComp = kotlin.math.abs(if (landscape) dQ.x else dQ.y)
            2f * atan2(axisComp, dQ.w) * RAD_TO_DEG
        } else 0f

        val qRel = gravityDeltaQuat(existingRef, cur)
        val (qSwing, rollRad) = splitRoll(qRel, landscape)
        // Absorb pitch + Z-spin into refG so top/bottom tilting never triggers frost.
        val ref = rotateVec(conj(qSwing), existingRef)

        val signedScreenRollRad = rollSign(displayRotation) * rollRad
        val sample = finishSample(signedScreenRollRad, physRollDeltaDeg, dtS, timestampNanos)

        val recenterTau = recenterTau(sample.angleDeg, timestampNanos)
        refG = if (recenterTau > 0f) {
            val alpha = 1f - exp(-dtS / recenterTau)
            val nx = ref.x + (cur.x - ref.x) * alpha
            val ny = ref.y + (cur.y - ref.y) * alpha
            val nz = ref.z + (cur.z - ref.z) * alpha
            val nLen = sqrt(nx * nx + ny * ny + nz * nz)
            if (nLen > 1e-5f) Vec3(nx / nLen, ny / nLen, nz / nLen) else cur
        } else {
            ref
        }

        lastSample = sample
        return sample
    }

    private fun finishSample(
        signedRollRad: Float,
        physRollDeltaDeg: Float,
        dtS: Float,
        timestampNanos: Long,
    ): TiltSample {
        val signedDeg = signedRollRad * RAD_TO_DEG
        val magDeg = kotlin.math.abs(signedDeg).coerceIn(0f, MAX_ANGLE_DEG)

        val instSpeed = physRollDeltaDeg / dtS
        val smooth = 1f - exp(-dtS / SPEED_TAU_S)
        speedDps += (instSpeed - speedDps) * smooth

        if (magDeg >= DIR_MIN_DEG) {
            dirX = if (signedDeg >= 0f) 1f else -1f
        }

        if (magDeg < IDLE_RECENTER_DEG || speedDps >= STILL_SPEED_DPS) {
            stillSinceNanos = Long.MIN_VALUE
        } else if (stillSinceNanos == Long.MIN_VALUE) {
            stillSinceNanos = timestampNanos
        }

        return TiltSample(angleDeg = magDeg, dirX = dirX, dirY = 0f, speedDps = speedDps)
    }

    private fun recenterTau(angleDeg: Float, timestampNanos: Long): Float {
        if (!autoRecenter) return 0f
        if (angleDeg < IDLE_RECENTER_DEG && speedDps < STILL_SPEED_DPS) return IDLE_RECENTER_TAU_S
        if (stillSinceNanos != Long.MIN_VALUE && (timestampNanos - stillSinceNanos) >= (recenterHoldS * 1e9f).toLong()) {
            return HOLD_RECENTER_TAU_S
        }
        return 0f
    }

    /**
     * Decomposes [qRel] into `qSwing * qRoll`, where `qRoll` is a pure rotation
     * around the screen's roll axis (device Y in portrait, device X in landscape)
     * and `qSwing` contains all top/bottom pitch and in-plane Z-spin.
     */
    private fun splitRoll(qRel: Quat, landscape: Boolean): Pair<Quat, Float> {
        val axisComp = if (landscape) qRel.x else qRel.y
        val norm = hypot(axisComp, qRel.w)
        if (norm <= 1e-5f) return Quat(0f, 0f, 0f, 1f) to 0f
        val qRoll = if (landscape) {
            Quat(axisComp / norm, 0f, 0f, qRel.w / norm)
        } else {
            Quat(0f, axisComp / norm, 0f, qRel.w / norm)
        }
        val qSwing = normalizeQuat(mul(qRel, conj(qRoll)))
        val rollRad = 2f * atan2(axisComp, qRel.w)
        return qSwing to rollRad
    }

    /** Maps positive rotation around the roll axis to `+1` = screen right edge tilting away. */
    private fun rollSign(displayRotation: Int): Float = when (displayRotation) {
        1 -> 1f   // ROTATION_90: +X_dev rotation tips right edge away
        2 -> -1f  // ROTATION_180: +Y_dev rotation tips left edge away
        3 -> -1f  // ROTATION_270: +X_dev rotation tips left edge away
        else -> 1f // ROTATION_0: +Y_dev rotation tips right edge away
    }

    /** Device rotation quaternion that carries gravity direction [from] to [to]. */
    private fun gravityDeltaQuat(from: Vec3, to: Vec3): Quat {
        // Device rotation axis is to × from.
        val cx = to.y * from.z - to.z * from.y
        val cy = to.z * from.x - to.x * from.z
        val cz = to.x * from.y - to.y * from.x
        val sinA = sqrt(cx * cx + cy * cy + cz * cz)
        val cosA = (to.x * from.x + to.y * from.y + to.z * from.z).coerceIn(-1f, 1f)
        if (sinA <= 1e-6f) return Quat(0f, 0f, 0f, 1f)
        val half = 0.5f * atan2(sinA, cosA)
        val s = sin(half) / sinA
        return normalizeQuat(Quat(cx * s, cy * s, cz * s, cos(half)))
    }

    private fun rotateVec(q: Quat, v: Vec3): Vec3 {
        val tx = 2f * (q.y * v.z - q.z * v.y)
        val ty = 2f * (q.z * v.x - q.x * v.z)
        val tz = 2f * (q.x * v.y - q.y * v.x)
        val rx = v.x + q.w * tx + (q.y * tz - q.z * ty)
        val ry = v.y + q.w * ty + (q.z * tx - q.x * tz)
        val rz = v.z + q.w * tz + (q.x * ty - q.y * tx)
        val len = sqrt(rx * rx + ry * ry + rz * rz)
        return if (len > 1e-5f) Vec3(rx / len, ry / len, rz / len) else v
    }

    private fun normalize(x: Float, y: Float, z: Float, w: Float): Quat? {
        val len = sqrt(x * x + y * y + z * z + w * w)
        if (!len.isFinite() || len < 1e-5f) return null
        return Quat(x / len, y / len, z / len, w / len)
    }

    private fun normalizeQuat(q: Quat): Quat = normalize(q.x, q.y, q.z, q.w) ?: Quat(0f, 0f, 0f, 1f)

    private fun conj(q: Quat) = Quat(-q.x, -q.y, -q.z, q.w)

    private fun canonical(q: Quat) = if (q.w < 0f) Quat(-q.x, -q.y, -q.z, -q.w) else q

    private fun mul(a: Quat, b: Quat) = Quat(
        x = a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
        y = a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
        z = a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
        w = a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
    )

    private fun slerp(a: Quat, b: Quat, t: Float): Quat {
        var bx = b.x
        var by = b.y
        var bz = b.z
        var bw = b.w
        var dot = a.x * bx + a.y * by + a.z * bz + a.w * bw
        if (dot < 0f) {
            dot = -dot
            bx = -bx; by = -by; bz = -bz; bw = -bw
        }
        if (dot > 0.9995f) {
            return normalizeQuat(
                Quat(
                    a.x + (bx - a.x) * t,
                    a.y + (by - a.y) * t,
                    a.z + (bz - a.z) * t,
                    a.w + (bw - a.w) * t,
                ),
            )
        }
        val theta = acos(dot.coerceIn(-1f, 1f))
        val sinT = sin(theta)
        val w0 = sin((1f - t) * theta) / sinT
        val w1 = sin(t * theta) / sinT
        return normalizeQuat(
            Quat(
                w0 * a.x + w1 * bx,
                w0 * a.y + w1 * by,
                w0 * a.z + w1 * bz,
                w0 * a.w + w1 * bw,
            ),
        )
    }

    companion object {
        private const val RAD_TO_DEG = (180.0 / PI).toFloat()
        private const val MAX_ANGLE_DEG = 90f
        /** Minimum tilt magnitude before updating the left/right direction sign. */
        private const val DIR_MIN_DEG = 1.0f
        /** Inside this angle around neutral, gently absorb slow drift. */
        private const val IDLE_RECENTER_DEG = 5.5f
        private const val IDLE_RECENTER_TAU_S = 1.2f
        /** Angular speed below this counts as "held still" at a new posture. */
        private const val STILL_SPEED_DPS = 5f
        const val DEFAULT_RECENTER_HOLD_S = 1.8f
        private const val HOLD_RECENTER_TAU_S = 0.5f
        private const val SPEED_TAU_S = 0.08f
        private const val MIN_DT_S = 0.001f
        private const val MAX_DT_S = 0.25f
        /** Pause longer than this (screen off / hidden) resets neutral on wake. */
        private const val WAKE_GAP_NANOS = 1_000_000_000L
    }
}
