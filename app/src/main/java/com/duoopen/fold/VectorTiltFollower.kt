package com.duoopen.fold

import android.view.Choreographer
import kotlin.math.exp
import kotlin.math.hypot

/**
 * Eases a 2D [ScreenTilt] toward a goal one vsync at a time and idles once it
 * has arrived. Main thread only.
 *
 * Smooths the Cartesian vector `(tilt * dirX, tilt * dirY)` rather than polar
 * `(tilt, angle)` separately: tilting left through upright to right passes
 * cleanly through `(0, 0)` with zero direction snap, and rotating a tilt from
 * right to forward sweeps smoothly around the corner.
 */
class VectorTiltFollower(private val onFrame: (ScreenTilt) -> Unit) : Choreographer.FrameCallback {

    var tauS: Float = DEFAULT_TAU_S

    private var curX = 0f
    private var curY = 0f
    private var targetX = 0f
    private var targetY = 0f
    private var lastDirX = 1f
    private var lastDirY = 0f

    private var scheduled = false
    private var lastFrameNanos = 0L

    val current: ScreenTilt
        get() {
            val mag = hypot(curX, curY)
            return if (mag >= DIR_EPSILON) {
                ScreenTilt(tiltDegrees = mag, dirX = curX / mag, dirY = curY / mag)
            } else {
                ScreenTilt(tiltDegrees = mag, dirX = lastDirX, dirY = lastDirY)
            }
        }

    val targetTilt: Float get() = hypot(targetX, targetY)

    fun setTarget(tiltDegrees: Float, dirX: Float, dirY: Float) {
        val len = hypot(dirX, dirY)
        val ux = if (len > 1e-4f) dirX / len else lastDirX
        val uy = if (len > 1e-4f) dirY / len else lastDirY
        if (tiltDegrees >= DIR_EPSILON) {
            lastDirX = ux
            lastDirY = uy
        }
        targetX = tiltDegrees * ux
        targetY = tiltDegrees * uy
        if (curX != targetX || curY != targetY) schedule()
    }

    fun setTarget(goal: ScreenTilt) = setTarget(goal.tiltDegrees, goal.dirX, goal.dirY)

    /** Jumps immediately to [value] with no animation or callback. */
    fun snap(value: ScreenTilt) {
        val len = hypot(value.dirX, value.dirY)
        val ux = if (len > 1e-4f) value.dirX / len else lastDirX
        val uy = if (len > 1e-4f) value.dirY / len else lastDirY
        lastDirX = ux
        lastDirY = uy
        curX = value.tiltDegrees * ux
        curY = value.tiltDegrees * uy
        targetX = curX
        targetY = curY
        cancel()
    }

    fun snapFlat() = snap(ScreenTilt(0f, lastDirX, lastDirY))

    fun cancel() {
        if (!scheduled) return
        scheduled = false
        lastFrameNanos = 0L
        Choreographer.getInstance().removeFrameCallback(this)
    }

    private fun schedule() {
        if (scheduled) return
        scheduled = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        scheduled = false
        val dt = if (lastFrameNanos == 0L) 1f / 60f
        else ((frameTimeNanos - lastFrameNanos) / 1e9f).coerceIn(0f, 0.1f)
        lastFrameNanos = frameTimeNanos

        val alpha = 1f - exp(-dt / tauS)
        curX += (targetX - curX) * alpha
        curY += (targetY - curY) * alpha

        if (hypot(targetX - curX, targetY - curY) < SETTLED) {
            curX = targetX
            curY = targetY
        }

        val state = current
        if (state.tiltDegrees >= DIR_EPSILON) {
            lastDirX = state.dirX
            lastDirY = state.dirY
        }
        onFrame(state)

        if (curX != targetX || curY != targetY) schedule() else lastFrameNanos = 0L
    }

    companion object {
        const val DEFAULT_TAU_S = 0.045f
        private const val DIR_EPSILON = 0.02f
        private const val SETTLED = 0.02f
    }
}
