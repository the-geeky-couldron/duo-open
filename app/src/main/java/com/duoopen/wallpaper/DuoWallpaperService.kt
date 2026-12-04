package com.duoopen.wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.duoopen.fold.DuoShader
import com.duoopen.fold.HingeAngleSource
import com.duoopen.fold.PhoneTiltSource
import com.duoopen.fold.TiltFollower
import com.duoopen.fold.TiltSample
import com.duoopen.fold.VectorTiltFollower
import com.duoopen.fold.isInnerPanel
import com.duoopen.overlay.OverlayState
import com.duoopen.settings.DuoConfig
import com.duoopen.settings.DuoSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Live wallpaper that plays the Duo frosted-glass effect driven either by a
 * foldable's hinge angle (on the inner panel) or by tilting the phone in any
 * direction (on any phone — slab or foldable).
 *
 * Draws only on motion / surface changes (no idle frames), stops the motion
 * sensor whenever the wallpaper isn't visible, and steps aside while the
 * full-screen overlay is running so nothing is frosted twice.
 */
class DuoWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = DuoEngine()

    private inner class DuoEngine : Engine() {
        private val scope = MainScope()
        private val context = this@DuoWallpaperService
        private val hinge = HingeAngleSource(context, ::onHingeAngle)
        private val phoneTilt = PhoneTiltSource(
            context = context,
            displayRotation = { displayContext?.display?.rotation ?: Surface.ROTATION_0 },
            onTilt = ::onPhoneTilt,
        )
        private val foldShader: RuntimeShader? = DuoShader.create(context)
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val follower = TiltFollower { draw() }
        private val vectorFollower = VectorTiltFollower { draw() }

        private var config: DuoConfig = DuoSettings.config.value
        private var useTilt = config.useTilt(hinge.sensor != null)
        private var bitmap: Bitmap? = null
        private var bitmapVersion = -1L
        private var imageShader: BitmapShader? = null
        private var pxPerMm = DuoShader.pxPerMm(context)

        private var surfaceReady = false
        private var width = 0f
        private var height = 0f

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setOffsetNotificationsEnabled(false)
            displayContext?.let { pxPerMm = DuoShader.pxPerMm(it) }
            syncSensors()
            scope.launch {
                DuoSettings.config.collect { c ->
                    config = c
                    if (c.imageVersion != bitmapVersion) loadImage(c.imageVersion)
                    syncSensors()
                    if (!useTilt) follower.snap(tiltFor(hinge.lastAngle))
                    draw()
                }
            }
            scope.launch {
                OverlayState.running.collect {
                    syncSensors()
                    draw()
                }
            }
        }

        override fun onDestroy() {
            hinge.stop()
            phoneTilt.stop()
            follower.cancel()
            vectorFollower.cancel()
            scope.cancel()
            super.onDestroy()
        }

        override fun onVisibilityChanged(visible: Boolean) {
            syncSensors()
            if (visible) {
                if (useTilt) {
                    vectorFollower.snapFlat()
                    phoneTilt.recenter()
                } else {
                    follower.snap(follower.target)
                }
                draw()
            } else {
                follower.cancel()
                vectorFollower.cancel()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
            super.onSurfaceChanged(holder, format, w, h)
            surfaceReady = true
            width = w.toFloat()
            height = h.toFloat()
            displayContext?.let { pxPerMm = DuoShader.pxPerMm(it) }
            rebuildImageShader()
            syncSensors()
            // Folded -> unfolding swaps panels: start from the current hinge
            // pose instead of animating in from a stale value.
            if (useTilt) {
                vectorFollower.snapFlat()
            } else {
                follower.snap(follower.target)
            }
            draw()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            follower.cancel()
            vectorFollower.cancel()
            phoneTilt.stop()
            super.onSurfaceDestroyed(holder)
        }

        private fun syncSensors() {
            val wantTilt = config.useTilt(hinge.sensor != null)
            phoneTilt.autoRecenter = config.tiltAutoRecenter
            if (wantTilt != useTilt) {
                useTilt = wantTilt
                follower.snap(0f)
                vectorFollower.snapFlat()
            }
            if (useTilt) {
                hinge.stop()
                if (isVisible && surfaceReady && !OverlayState.running.value) {
                    phoneTilt.start()
                } else {
                    phoneTilt.stop()
                    vectorFollower.snapFlat()
                }
            } else {
                phoneTilt.stop()
                // Listen for the engine's whole life in hinge mode: the
                // OnePlus Open's hinge HAL sends nothing on registration, so a
                // listener started at unfold time would miss a fast open.
                hinge.start()
            }
        }

        private fun onHingeAngle(angle: Float) {
            if (useTilt) return
            if (isInner() && isVisible && surfaceReady) {
                // Re-read the hinge every frame: a little lead on a fine
                // sensor, the tracked glide between a sparse source's readings.
                follower.follow { now -> tiltFor(hinge.estimate(now)) }
            } else {
                follower.snap(tiltFor(angle))
            }
        }

        private fun onPhoneTilt(sample: TiltSample) {
            if (!useTilt || !isVisible || !surfaceReady || OverlayState.running.value) return
            val tilt = DuoShader.tiltForPhoneTilt(sample.angleDeg, config)
            vectorFollower.setTarget(tilt, sample.dirX, sample.dirY)
        }

        private fun tiltFor(angle: Float): Float =
            if (angle.isNaN()) 0f else DuoShader.tiltForHinge(angle, config)

        private fun isInner(): Boolean = displayContext?.display.isInnerPanel()

        private fun loadImage(version: Long) {
            bitmapVersion = version
            scope.launch {
                val bmp = withContext(Dispatchers.IO) { WallpaperImage.load(context, version) }
                if (version != bitmapVersion) return@launch
                bitmap = bmp
                rebuildImageShader()
                draw()
            }
        }

        private fun rebuildImageShader() {
            val bmp = bitmap ?: return
            if (width <= 0f || height <= 0f) return
            val (scale, dx, dy) = WallpaperImage.centerCrop(bmp.width, bmp.height, width, height)
            // DECAL: samples outside the image are transparent, so the frost
            // fades to black at the edges like the original instead of smearing.
            imageShader = BitmapShader(bmp, Shader.TileMode.DECAL, Shader.TileMode.DECAL).apply {
                filterMode = BitmapShader.FILTER_MODE_LINEAR
                setLocalMatrix(Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(dx, dy)
                })
            }
        }

        private fun draw() {
            if (!surfaceReady) return
            val holder = surfaceHolder
            val canvas = try {
                holder.lockHardwareCanvas()
            } catch (e: Exception) {
                Log.w(TAG, "lockHardwareCanvas failed", e)
                null
            } ?: return
            try {
                canvas.drawColor(Color.BLACK)
                val image = imageShader ?: return
                val shader = foldShader
                val overlayActive = OverlayState.running.value
                if (shader == null || overlayActive) {
                    paint.shader = image
                } else if (useTilt) {
                    val st = vectorFollower.current
                    if (st.tiltDegrees < DuoShader.FLAT_EPSILON) {
                        paint.shader = image
                    } else {
                        DuoShader.setTiltUniforms(shader, width, height, st, config, pxPerMm)
                        shader.setInputShader("content", image)
                        paint.shader = shader
                    }
                } else {
                    val tilt = if (isInner()) follower.current else 0f
                    if (tilt < DuoShader.FLAT_EPSILON) {
                        paint.shader = image
                    } else {
                        val fold = DuoShader.centeredFold(width, height, config.foldSplitsLong)
                        DuoShader.setUniforms(shader, width, height, tilt, config, pxPerMm, fold)
                        shader.setInputShader("content", image)
                        paint.shader = shader
                    }
                }
                canvas.drawRect(0f, 0f, width, height, paint)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
        }
    }

    private companion object {
        const val TAG = "DuoWallpaper"
    }
}
