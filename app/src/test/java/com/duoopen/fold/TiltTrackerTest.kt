package com.duoopen.fold

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class TiltTrackerTest {

    private fun ms(v: Long) = v * 1_000_000L

    private data class Q(val x: Float, val y: Float, val z: Float, val w: Float)

    private fun rotAxis(ax: Float, ay: Float, az: Float, deg: Float): Q {
        val half = (deg * PI / 360.0).toFloat()
        val s = sin(half)
        return Q(ax * s, ay * s, az * s, cos(half))
    }

    private fun mul(a: Q, b: Q) = Q(
        x = a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
        y = a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
        z = a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
        w = a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z,
    )

    private fun feed(tracker: TiltTracker, q: Q, tMs: Long, rot: Int = 0): TiltSample =
        tracker.onQuaternion(q.x, q.y, q.z, q.w, ms(tMs), displayRotation = rot)

    @Test
    fun `first quaternion establishes neutral at zero`() {
        val tracker = TiltTracker(autoRecenter = false)
        val upright = rotAxis(1f, 0f, 0f, 60f)
        val s = feed(tracker, upright, 0)
        assertEquals(0f, s.angleDeg, 0.01f)
    }

    @Test
    fun `roll right and left map to +X and -X screen edges`() {
        val tracker = TiltTracker(autoRecenter = false)
        val base = rotAxis(1f, 0f, 0f, 45f)
        feed(tracker, base, 0)

        val right = feed(tracker, mul(base, rotAxis(0f, 1f, 0f, 25f)), 50)
        assertEquals(25f, right.angleDeg, 0.2f)
        assertEquals(1f, right.dirX, 0.02f)
        assertEquals(0f, right.dirY, 0.02f)

        val left = feed(tracker, mul(base, rotAxis(0f, 1f, 0f, -30f)), 100)
        assertEquals(30f, left.angleDeg, 0.2f)
        assertEquals(-1f, left.dirX, 0.02f)
        assertEquals(0f, left.dirY, 0.02f)
    }

    @Test
    fun `topwise and bottomwise pitch is ignored and does not affect subsequent roll`() {
        val tracker = TiltTracker(autoRecenter = false)
        val base = rotAxis(1f, 0f, 0f, 50f)
        feed(tracker, base, 0)

        // Pitch top away by 35° -> ignored (0°).
        val pitchedTop = mul(base, rotAxis(1f, 0f, 0f, -35f))
        val topAway = feed(tracker, pitchedTop, 50)
        assertEquals(0f, topAway.angleDeg, 0.2f)
        assertEquals(0f, topAway.dirY, 0.01f)

        // Pitch bottom away by 30° -> ignored (0°).
        val pitchedBottom = mul(base, rotAxis(1f, 0f, 0f, 30f))
        val bottomAway = feed(tracker, pitchedBottom, 100)
        assertEquals(0f, bottomAway.angleDeg, 0.2f)
        assertEquals(0f, bottomAway.dirY, 0.01f)

        // Now roll right by 25° from the pitched orientation -> exact 25° right.
        val rolled = feed(tracker, mul(pitchedBottom, rotAxis(0f, 1f, 0f, 25f)), 150)
        assertEquals(25f, rolled.angleDeg, 0.2f)
        assertEquals(1f, rolled.dirX, 0.02f)
        assertEquals(0f, rolled.dirY, 0.02f)
    }

    @Test
    fun `works at full magnitude even when held completely vertically`() {
        val tracker = TiltTracker(autoRecenter = false)
        // Phone standing 90° upright: screen vertical, facing horizontally.
        val vertical = rotAxis(1f, 0f, 0f, 90f)
        feed(tracker, vertical, 0)

        // Turning left/right around the vertical screen axis is still 100% detected.
        val s = feed(tracker, mul(vertical, rotAxis(0f, 1f, 0f, 32f)), 50)
        assertEquals(32f, s.angleDeg, 0.2f)
        assertEquals(1f, s.dirX, 0.02f)
        assertEquals(0f, s.dirY, 0.02f)
    }

    @Test
    fun `in-plane Z spin is stripped and does not trigger false tilt`() {
        val tracker = TiltTracker(autoRecenter = false)
        val base = rotAxis(1f, 0f, 0f, 45f)
        feed(tracker, base, 0)

        // Spin 60° like a steering wheel around screen normal (+Z).
        var t = 20L
        var last = TiltSample()
        for (deg in 10..60 step 10) {
            last = feed(tracker, mul(base, rotAxis(0f, 0f, 1f, deg.toFloat())), t)
            t += 20L
        }
        assertEquals(0f, last.angleDeg, 0.2f)
    }

    @Test
    fun `landscape rotations track left and right roll while ignoring topwise pitch`() {
        // ROTATION_90 (phone rotated 90° CCW, top of phone is on the left):
        // Rolling screen's left edge away (-X_dev rotation) frosts LEFT (-X_screen).
        val tracker90 = TiltTracker(autoRecenter = false)
        val base = Q(0f, 0f, 0f, 1f)
        feed(tracker90, base, 0, rot = 1)
        val s90 = feed(tracker90, mul(base, rotAxis(1f, 0f, 0f, -25f)), 40, rot = 1)
        assertEquals(25f, s90.angleDeg, 0.2f)
        assertEquals(-1f, s90.dirX, 0.02f)
        assertEquals(0f, s90.dirY, 0.02f)

        // Pitching top/bottom in landscape (around device Y) is ignored.
        val pitch90 = feed(tracker90, mul(base, rotAxis(0f, 1f, 0f, 30f)), 80, rot = 1)
        assertEquals(0f, pitch90.angleDeg, 0.2f)

        // ROTATION_270 (phone rotated 90° CW, top of phone is on the right):
        // Rolling screen's right edge away (-X_dev rotation) frosts RIGHT (+X_screen).
        val tracker270 = TiltTracker(autoRecenter = false)
        feed(tracker270, base, 0, rot = 3)
        val s270 = feed(tracker270, mul(base, rotAxis(1f, 0f, 0f, -25f)), 40, rot = 3)
        assertEquals(25f, s270.angleDeg, 0.2f)
        assertEquals(1f, s270.dirX, 0.02f)
        assertEquals(0f, s270.dirY, 0.02f)
    }

    @Test
    fun `active tilt and return upright settles cleanly to zero without opposite overshoot`() {
        val tracker = TiltTracker(autoRecenter = true, recenterHoldS = 1.8f)
        val base = rotAxis(1f, 0f, 0f, 50f)
        feed(tracker, base, 0)

        var t = 20L
        // Tilt smoothly out to 30° over 300ms.
        for (i in 1..15) {
            feed(tracker, mul(base, rotAxis(0f, 1f, 0f, i * 2f)), t)
            t += 20L
        }
        // Return smoothly to upright over 300ms.
        var last = TiltSample()
        for (i in 14 downTo 0) {
            last = feed(tracker, mul(base, rotAxis(0f, 1f, 0f, i * 2f)), t)
            t += 20L
        }
        assertTrue("returned near 0°: ${last.angleDeg}", last.angleDeg < 1.5f)
    }

    @Test
    fun `holding still at a new tilted angle auto-recenters after hold delay`() {
        val tracker = TiltTracker(autoRecenter = true, recenterHoldS = 1.0f)
        val base = Q(0f, 0f, 0f, 1f)
        val tilted = rotAxis(0f, 1f, 0f, 30f)
        feed(tracker, base, 0)

        // Tilt quickly to 30° and hold still for 4 seconds.
        feed(tracker, tilted, 40)
        var t = 80L
        var atHalfSecond = TiltSample()
        var atEnd = TiltSample()
        while (t <= 4_000L) {
            val s = feed(tracker, tilted, t)
            if (t == 520L) atHalfSecond = s
            atEnd = s
            t += 40L
        }
        assertTrue("stays tilted before hold expires: ${atHalfSecond.angleDeg}", atHalfSecond.angleDeg > 28f)
        assertTrue("smoothly recenters after holding still: ${atEnd.angleDeg}", atEnd.angleDeg < 2f)
    }

    @Test
    fun `autoRecenter false keeps angle steady while held`() {
        val tracker = TiltTracker(autoRecenter = false, recenterHoldS = 0.5f)
        val base = Q(0f, 0f, 0f, 1f)
        val tilted = rotAxis(0f, 1f, 0f, 28f)
        feed(tracker, base, 0)

        var last = TiltSample()
        var t = 40L
        while (t <= 3_000L) {
            last = feed(tracker, tilted, t)
            t += 40L
        }
        assertEquals(28f, last.angleDeg, 0.2f)
    }

    @Test
    fun `large timestamp gap resets neutral pose on wake`() {
        val tracker = TiltTracker(autoRecenter = false)
        feed(tracker, Q(0f, 0f, 0f, 1f), 0)
        feed(tracker, rotAxis(0f, 1f, 0f, 30f), 40)

        // 2 second gap (screen off / hidden) -> new pose becomes 0°.
        val afterWake = feed(tracker, rotAxis(1f, 0f, 0f, 60f), 2_500)
        assertEquals(0f, afterWake.angleDeg, 0.01f)
    }

    @Test
    fun `gravity fallback reports side roll accurately and ignores topwise pitch`() {
        val tracker = TiltTracker(autoRecenter = false)
        // Start flat face-up: world UP in device frame is (0, 0, 9.81).
        tracker.onGravity(0f, 0f, 9.81f, ms(0))

        // Right edge down by 30°: world UP leans toward -X.
        val rad = (30.0 * PI / 180.0).toFloat()
        val right = tracker.onGravity(-sin(rad) * 9.81f, 0f, cos(rad) * 9.81f, ms(40))
        assertEquals(30f, right.angleDeg, 0.2f)
        assertEquals(1f, right.dirX, 0.02f)
        assertEquals(0f, right.dirY, 0.02f)

        // Start upright portrait: tip top edge away by 25° -> ignored (0°).
        val g2 = TiltTracker(autoRecenter = false)
        g2.onGravity(0f, 9.81f, 0f, ms(0))
        val pRad = (25.0 * PI / 180.0).toFloat()
        val topAway = g2.onGravity(0f, cos(pRad) * 9.81f, sin(pRad) * 9.81f, ms(40))
        assertEquals(0f, topAway.angleDeg, 0.2f)
        assertEquals(0f, topAway.dirY, 0.01f)
    }
}
