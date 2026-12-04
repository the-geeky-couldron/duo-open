package com.duoopen.overlay

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import com.duoopen.fold.HingeAngleSource
import com.duoopen.fold.PhoneTiltSource
import com.duoopen.fold.TiltSample
import com.duoopen.fold.isLivePanel
import com.duoopen.settings.DuoSettings
import com.duoopen.shell.ShizukuBridge
import com.duoopen.shell.SamsungAngleFeed
import com.duoopen.fold.DeviceStateFeed
import kotlinx.coroutines.launch
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel

/**
 * System-wide frosted-glass effect. Accessibility services may screenshot any
 * display and draw above every other window, which lets the effect cover the
 * launcher, lock screen and apps — not just the wallpaper.
 *
 * Works in two input modes:
 * - **Hinge mode** (foldables): runs one [PanelEngine] per lit built-in panel
 *   tracking the hinge angle (and display swaps on one-panel-at-a-time phones).
 * - **Phone tilt mode** (any phone — slab or foldable): tracks relative
 *   left/right phone tilt while the screen is on and stops the motion sensor
 *   the instant the screen switches off.
 */
class FoldOverlayService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private lateinit var hinge: HingeAngleSource
    private lateinit var phoneTilt: PhoneTiltSource
    private lateinit var displayManager: DisplayManager
    private lateinit var powerManager: PowerManager
    private val engines = LinkedHashMap<Int, PanelEngine>()
    private val snapshots = SnapshotCache(maxAgeMs = SNAPSHOT_MAX_AGE_MS)
    private var angleFeed: SamsungAngleFeed? = null
    private var deviceState: DeviceStateFeed? = null
    /** The first display sync has run; later additions are panels that lit up. */
    private var initialSyncDone = false
    private var screenInteractive = true

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = syncDisplays()
        override fun onDisplayRemoved(displayId: Int) = syncDisplays()
        override fun onDisplayChanged(displayId: Int) = syncDisplays()
    }

    /** `adb shell am broadcast -a com.duoopen.DEMO` plays the effect over whatever is on screen. */
    private val demoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = playDemo()
    }
    private var receiverRegistered = false

    /** Gates the continuous motion sensor to screen-on time so idle/sleep draws zero battery. */
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive = false
                    syncInputMode()
                    for (e in engines.values.toList()) e.onScreenOff()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    screenInteractive = true
                    syncInputMode()
                    if (useTiltMode()) phoneTilt.recenter()
                }
            }
        }
    }
    private var screenReceiverRegistered = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        if (!receiverRegistered) {
            registerReceiver(demoReceiver, IntentFilter(ACTION_DEMO), RECEIVER_EXPORTED)
            receiverRegistered = true
        }
        if (!screenReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(screenReceiver, filter, RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
        displayManager = getSystemService(DisplayManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        screenInteractive = runCatching { powerManager.isInteractive }.getOrDefault(true)
        displayManager.registerDisplayListener(displayListener, handler)
        hinge = HingeAngleSource(this) { onHinge(it) }
        phoneTilt = PhoneTiltSource(
            context = this,
            displayRotation = { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0 },
            onTilt = ::onPhoneTilt,
        )
        // The system's own fold posture: earliest news of a fold on a Z Fold,
        // and the one reliable "shut" everywhere. Best effort (hidden API).
        deviceState = DeviceStateFeed(this, mainExecutor) { posture ->
            hinge.feedPosture(posture)
            syncDisplays()
        }.also {
            it.start()
            hinge.deviceStates = it.supportedStates
        }
        ShizukuBridge.init(this)
        angleFeed = SamsungAngleFeed(this, handler, hinge)
        scope.launch { ShizukuBridge.state.collect { syncAngleFeed() } }
        scope.launch {
            DuoSettings.config.collect {
                syncInputMode()
                syncAngleFeed()
            }
        }
        syncInputMode()
        syncDisplays()
        Log.i(TAG, "connected; tiltMode=${useTiltMode()} hinge=${hinge.sensor?.name} tiltSensor=${phoneTilt.sensor?.name} posture=${deviceState?.active} live displays=${engines.keys}")
    }

    override fun onDestroy() {
        instance = null
        angleFeed?.stop()
        deviceState?.stop()
        if (receiverRegistered) unregisterReceiver(demoReceiver)
        if (screenReceiverRegistered) unregisterReceiver(screenReceiver)
        hinge.stop()
        phoneTilt.stop()
        displayManager.unregisterDisplayListener(displayListener)
        for (e in engines.values) e.destroy()
        engines.clear()
        OverlayState.setRunning(false)
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private fun useTiltMode(): Boolean = DuoSettings.config.value.useTilt(hinge.sensor != null)

    private fun syncInputMode() {
        val tiltMode = useTiltMode()
        phoneTilt.autoRecenter = DuoSettings.config.value.tiltAutoRecenter
        if (tiltMode) {
            hinge.stop()
            if (screenInteractive) phoneTilt.start() else phoneTilt.stop()
        } else {
            phoneTilt.stop()
            hinge.start()
        }
        for (e in engines.values.toList()) e.setTiltMode(tiltMode)
    }

    private fun onHinge(angle: Float) {
        if (useTiltMode()) return
        syncDisplays()
        for (e in engines.values.toList()) e.onHinge(angle)
    }

    private fun onPhoneTilt(sample: TiltSample) {
        if (!useTiltMode()) return
        for (e in engines.values.toList()) e.onPhoneTilt(sample)
    }

    /** Resets the neutral holding pose for phone-tilt mode. */
    fun recenterTilt() {
        if (::phoneTilt.isInitialized) phoneTilt.recenter()
    }

    /** Starts engines for panels that lit up, stops those that went dark, then lets each re-evaluate. */
    private fun syncDisplays() {
        // `adb shell settings put global duoopen_test_displays 1` lets a
        // simulated secondary display stand in for a second panel (see Panels.kt).
        val testDisplays = Settings.Global.getInt(contentResolver, TEST_DISPLAYS_SETTING, 0) != 0
        val defaultName = runCatching { displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.name }.getOrNull()
        val live = displayManager.displays
            .filter { it.isLivePanel(defaultDisplayName = defaultName, includePresentation = testDisplays) }
            .associateBy { it.displayId }
        val gone = engines.keys.filter { it !in live }
        for (id in gone) {
            engines.remove(id)?.destroy()
        }
        val tiltMode = useTiltMode()
        for ((id, display) in live) {
            if (id !in engines) {
                engines[id] = PanelEngine(
                    service = this,
                    display = display,
                    hinge = hinge,
                    handler = handler,
                    scope = scope,
                    hasLiveInnerElsewhere = { engines.values.any { it !== engines[id] && it.innerPanel } },
                    onShowingChanged = ::updateRunning,
                    cache = snapshots,
                    justLit = initialSyncDone,
                    initialTiltMode = tiltMode,
                    onTiltStalled = { phoneTilt.recenter() },
                )
            }
        }
        initialSyncDone = true
        if (gone.isNotEmpty()) updateRunning()
        for (e in engines.values.toList()) e.evaluate()
        angleFeed?.onDisplayChanged()
    }

    /** Samsung continuous angle via Shizuku (sensor HAL log, plus the fold wallpaper when it's set). */
    private fun syncAngleFeed() {
        val feed = angleFeed ?: return
        val want = !useTiltMode() && DuoSettings.config.value.shizukuAngle && ShizukuBridge.ready
        if (want && !feed.active) feed.start() else if (!want && feed.active) feed.stop()
    }

    fun angleFeedStatus(): String = angleFeed?.status ?: "Idle"

    private fun updateRunning() {
        OverlayState.setRunning(engines.values.any { it.showing })
    }

    /** Replays the effect on every lit panel — the default display is the one you're looking at. */
    fun playDemo() {
        syncDisplays()
        (engines[Display.DEFAULT_DISPLAY]?.let { listOf(it) } ?: engines.values.toList())
            .forEach { it.playDemo() }
    }

    companion object {
        private const val TAG = "DuoOverlay"
        const val ACTION_DEMO = "com.duoopen.DEMO"
        private const val TEST_DISPLAYS_SETTING = "duoopen_test_displays"
        /** How old a panel's last picture may be and still bridge the next fold. */
        private const val SNAPSHOT_MAX_AGE_MS = 15 * 60_000L

        /** The connected service, for in-process control from the app. */
        @Volatile
        var instance: FoldOverlayService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            val am = context.getSystemService(AccessibilityManager::class.java) ?: return false
            val self = ComponentName(context, FoldOverlayService::class.java)
            return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.let { s -> ComponentName(s.packageName, s.name) } == self }
        }
    }
}
