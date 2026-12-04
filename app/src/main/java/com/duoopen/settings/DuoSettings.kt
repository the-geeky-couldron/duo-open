package com.duoopen.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What drives the frosted-glass effect.
 *
 * - [AUTO]: hinge angle on foldables that have a hinge sensor, phone tilt on
 *   non-foldables.
 * - [TILT]: always react to tilting the phone (works on any phone, including
 *   foldables when you want tilt instead of hinge).
 * - [HINGE]: always react to the foldable's hinge sensor.
 */
enum class InputMode(val key: String) {
    AUTO("auto"),
    TILT("tilt"),
    HINGE("hinge");

    companion object {
        fun fromKey(key: String?): InputMode = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/**
 * Tuning shared by the in-app preview, the live wallpaper and the overlay.
 *
 * @param intensity Multiplier on the pane tilt. 1 = physically faithful;
 *   higher makes the frost heavier and linger further into the open.
 * @param blurSpread Blur radius gained per px of glass/plane separation.
 * @param darkening Fraction of light lost per px of blur radius, authored at the
 *   original's 6 units/mm reference density (normalized per display at draw time).
 * @param eyeDistanceMm Viewer distance from the flat screen plane (perspective).
 * @param inputMode What drives the effect: auto, phone tilt, or foldable hinge.
 * @param tiltSensitivityDeg Phone tilt angle (degrees) at which full frost is
 *   reached in phone-tilt mode.
 * @param tiltAutoRecenter When on, holding the phone still at a new angle
 *   smoothly adapts the neutral pose so the screen clears again.
 * @param foldSplitsLong Whether the fold line splits the display's longer side.
 *   Learned from Jetpack WindowManager while the app is open, so the wallpaper
 *   (which can't query fold features) puts the hinge in the right place.
 * @param movingSide Which half swings while the other is held still:
 *   -1 = left (top when the fold is horizontal), +1 = right (bottom), 0 = both.
 * @param coverFrostFromRight On the cover screen, frost grows from the right
 *   edge (hinge on the left); false mirrors it.
 * @param liveBlur Full-screen fold draws with the system's window blur on the
 *   live screen instead of warping a screenshot. No capture, no delay, but a
 *   stepped frost and no perspective; ignored where cross-window blur is off.
 * @param instantStart After a panel switches on, start the whole-screen fold
 *   at once from that panel's last picture and swap in the fresh capture when
 *   it lands (~0.3 s), instead of showing nothing until then.
 * @param shizukuCapture With Shizuku authorised, capture through the shell
 *   helper (no rate limit, live frames under the frost) instead of the
 *   accessibility screenshot.
 * @param shizukuAngle With Shizuku authorised and Samsung's Fold interactive
 *   wallpaper set, read the continuous hinge angle from it.
 * @param imageVersion Bumped whenever the wallpaper image changes.
 */
data class DuoConfig(
    val intensity: Float = 1f,
    val blurSpread: Float = 0.12f,
    val darkening: Float = 0.015f,
    val eyeDistanceMm: Float = 450f,
    val inputMode: InputMode = InputMode.AUTO,
    val tiltSensitivityDeg: Float = 35f,
    val tiltAutoRecenter: Boolean = true,
    val foldSplitsLong: Boolean = false,
    val movingSide: Int = -1,
    val coverFrostFromRight: Boolean = true,
    val liveBlur: Boolean = false,
    val instantStart: Boolean = true,
    val shizukuCapture: Boolean = true,
    val shizukuAngle: Boolean = true,
    val imageVersion: Long = 0L,
) {
    /** True when the effect should be driven by tilting the phone rather than a hinge sensor. */
    fun useTilt(hasHingeSensor: Boolean): Boolean = when (inputMode) {
        InputMode.TILT -> true
        InputMode.HINGE -> !hasHingeSensor
        InputMode.AUTO -> !hasHingeSensor
    }
}

object DuoSettings {
    private const val PREFS = "duo_open"

    private lateinit var prefs: SharedPreferences
    private val _config = MutableStateFlow(DuoConfig())
    val config: StateFlow<DuoConfig> = _config.asStateFlow()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = DuoConfig()
        _config.value = DuoConfig(
            intensity = prefs.getFloat("intensity", d.intensity),
            blurSpread = prefs.getFloat("blurSpread", d.blurSpread),
            darkening = prefs.getFloat("darkening", d.darkening),
            eyeDistanceMm = prefs.getFloat("eyeDistanceMm", d.eyeDistanceMm),
            inputMode = InputMode.fromKey(prefs.getString("inputMode", d.inputMode.key)),
            tiltSensitivityDeg = prefs.getFloat("tiltSensitivityDeg", d.tiltSensitivityDeg).coerceIn(15f, 60f),
            tiltAutoRecenter = prefs.getBoolean("tiltAutoRecenter", d.tiltAutoRecenter),
            foldSplitsLong = prefs.getBoolean("foldSplitsLong", d.foldSplitsLong),
            movingSide = prefs.getInt("movingSide", d.movingSide),
            coverFrostFromRight = prefs.getBoolean("coverFrostFromRight", d.coverFrostFromRight),
            liveBlur = prefs.getBoolean("liveBlur", d.liveBlur),
            instantStart = prefs.getBoolean("instantStart", d.instantStart),
            shizukuCapture = prefs.getBoolean("shizukuCapture", d.shizukuCapture),
            shizukuAngle = prefs.getBoolean("shizukuAngle", d.shizukuAngle),
            imageVersion = prefs.getLong("imageVersion", d.imageVersion),
        )
    }

    fun update(transform: (DuoConfig) -> DuoConfig) {
        val next = transform(_config.value)
        if (next == _config.value) return
        _config.value = next
        prefs.edit {
            putFloat("intensity", next.intensity)
            putFloat("blurSpread", next.blurSpread)
            putFloat("darkening", next.darkening)
            putFloat("eyeDistanceMm", next.eyeDistanceMm)
            putString("inputMode", next.inputMode.key)
            putFloat("tiltSensitivityDeg", next.tiltSensitivityDeg)
            putBoolean("tiltAutoRecenter", next.tiltAutoRecenter)
            putBoolean("foldSplitsLong", next.foldSplitsLong)
            putInt("movingSide", next.movingSide)
            putBoolean("coverFrostFromRight", next.coverFrostFromRight)
            putBoolean("liveBlur", next.liveBlur)
            putBoolean("instantStart", next.instantStart)
            putBoolean("shizukuCapture", next.shizukuCapture)
            putBoolean("shizukuAngle", next.shizukuAngle)
            putLong("imageVersion", next.imageVersion)
        }
    }

    /** Restores the look defaults, keeping input mode, fold geometry, engine choice and the image. */
    fun resetTuning() = update {
        DuoConfig(
            inputMode = it.inputMode,
            tiltSensitivityDeg = it.tiltSensitivityDeg,
            tiltAutoRecenter = it.tiltAutoRecenter,
            foldSplitsLong = it.foldSplitsLong,
            movingSide = it.movingSide,
            coverFrostFromRight = it.coverFrostFromRight,
            liveBlur = it.liveBlur,
            instantStart = it.instantStart,
            shizukuCapture = it.shizukuCapture,
            shizukuAngle = it.shizukuAngle,
            imageVersion = it.imageVersion,
        )
    }
}
