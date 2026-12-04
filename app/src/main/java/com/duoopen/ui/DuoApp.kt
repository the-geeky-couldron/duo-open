package com.duoopen.ui

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.Surface
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.duoopen.DualScreen
import com.duoopen.fold.DuoShader
import com.duoopen.fold.FoldLine
import com.duoopen.fold.HingeAngleSource
import com.duoopen.fold.PhoneTiltSource
import com.duoopen.fold.ScreenTilt
import com.duoopen.fold.TiltSample
import com.duoopen.fold.isInnerPanel
import com.duoopen.overlay.OverlayFeature
import com.duoopen.overlay.OverlayState
import com.duoopen.settings.DuoSettings
import com.duoopen.wallpaper.DuoWallpaperService
import com.duoopen.wallpaper.WallpaperImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

@Composable
fun DuoApp(foldLineFlow: StateFlow<FoldLine?>, dualScreen: DualScreen? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config by DuoSettings.config.collectAsStateWithLifecycle()
    val foldLine by foldLineFlow.collectAsStateWithLifecycle()

    var hingeAngle by remember { mutableFloatStateOf(Float.NaN) }
    val hinge = remember { HingeAngleSource(context.applicationContext) { hingeAngle = it } }
    var tiltSample by remember { mutableStateOf(TiltSample()) }
    val phoneTilt = remember {
        PhoneTiltSource(
            context = context.applicationContext,
            displayRotation = { runCatching { context.display?.rotation }.getOrNull() ?: Surface.ROTATION_0 },
            onTilt = { tiltSample = it },
        )
    }

    val hasHingeSensor = hinge.sensor != null
    val hasTiltSensor = phoneTilt.hasSensor
    val useTilt = config.useTilt(hasHingeSensor)

    // Only default to simulation when neither hinge nor motion sensors exist.
    var simulate by rememberSaveable { mutableStateOf(!hasHingeSensor && !hasTiltSensor) }
    var simulatedAngle by rememberSaveable { mutableFloatStateOf(120f) }
    var simulatedTilt by rememberSaveable { mutableFloatStateOf(20f) }

    LaunchedEffect(config.tiltAutoRecenter) {
        phoneTilt.autoRecenter = config.tiltAutoRecenter
    }

    DisposableEffect(hinge, useTilt) {
        if (!useTilt && hasHingeSensor) hinge.start() else hinge.stop()
        onDispose { hinge.stop() }
    }

    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(phoneTilt, useTilt, simulate) {
        resumeTick++
        if (useTilt && !simulate && hasTiltSensor) phoneTilt.start()
        onPauseOrDispose { phoneTilt.stop() }
    }

    // Re-read the panel on every configuration change (the fold swaps panels).
    LocalConfiguration.current
    val angle = if (simulate || !hasHingeSensor) simulatedAngle else hingeAngle
    val onCover = !useTilt && !simulate && hasHingeSensor && !context.display.isInnerPanel()
    val targetHingeTilt = if (useTilt || angle.isNaN() || onCover) 0f else DuoShader.tiltForHinge(angle, config)
    val paneTilt by animateFloatAsState(
        targetValue = targetHingeTilt,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 900f),
        label = "paneTilt",
    )

    val rawPhoneTiltDeg = if (simulate || !hasTiltSensor) abs(simulatedTilt) else tiltSample.angleDeg
    val rawDirX = if (simulate || !hasTiltSensor) (if (simulatedTilt >= 0f) 1f else -1f) else tiltSample.dirX
    val rawDirY = if (simulate || !hasTiltSensor) 0f else tiltSample.dirY
    val targetPhoneTilt = if (useTilt) DuoShader.tiltForPhoneTilt(rawPhoneTiltDeg, config) else 0f
    val animTiltVec by animateOffsetAsState(
        targetValue = Offset(targetPhoneTilt * rawDirX, targetPhoneTilt * rawDirY),
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 900f),
        label = "phoneTiltVec",
    )
    val screenTilt = remember(animTiltVec, rawDirX, rawDirY) {
        val mag = hypot(animTiltVec.x, animTiltVec.y)
        if (mag >= 0.02f) ScreenTilt(mag, animTiltVec.x / mag, animTiltVec.y / mag)
        else ScreenTilt(mag, rawDirX, rawDirY)
    }

    val shader = remember { DuoShader.create(context) }
    val pxPerMm = remember(context) { DuoShader.pxPerMm(context) }
    val image by produceState<ImageBitmap?>(null, config.imageVersion) {
        value = withContext(Dispatchers.IO) {
            WallpaperImage.load(context.applicationContext, config.imageVersion).asImageBitmap()
        }
    }

    val wallpaperActive = remember(resumeTick) { isWallpaperActive(context) }
    val overlayEnabled = remember(resumeTick) { OverlayFeature.isEnabled(context) }
    val liveBlurSupported = remember(resumeTick) { OverlayFeature.liveBlurSupported(context) }
    val overlayRunning by OverlayState.running.collectAsStateWithLifecycle()
    val shizukuStatus by OverlayFeature.shizukuStatus.collectAsStateWithLifecycle()
    LaunchedEffect(resumeTick) { OverlayFeature.refreshShizuku() }
    val foldWallpaper = remember(resumeTick) { OverlayFeature.foldWallpaperActive(context) }
    val dualStatus by (dualScreen?.status ?: kotlinx.coroutines.flow.MutableStateFlow("")).collectAsStateWithLifecycle()
    val dualActive by (dualScreen?.active ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsStateWithLifecycle()

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { WallpaperImage.import(context.applicationContext, uri) }.isSuccess
                }
                if (!ok) Toast.makeText(context, "Couldn't load that image", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val setWallpaper = { openWallpaperPicker(context) }
    val recenter = {
        phoneTilt.recenter()
        OverlayFeature.recenterTilt()
    }

    var showSheet by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HomePreview(
            image = image,
            useTilt = useTilt,
            hingeAngle = angle,
            paneTilt = paneTilt,
            phoneTiltAngle = rawPhoneTiltDeg,
            screenTilt = screenTilt,
            simulated = simulate || (useTilt && !hasTiltSensor) || (!useTilt && !hasHingeSensor),
            wallpaperActive = wallpaperActive,
            onSetWallpaper = setWallpaper,
            onRecenter = recenter,
            onTune = { showSheet = true },
            modifier = if (shader != null && !overlayRunning) {
                if (useTilt) Modifier.tiltEffect(shader, { screenTilt }, config, pxPerMm)
                else Modifier.foldEffect(shader, { paneTilt }, config, pxPerMm, foldLine)
            } else {
                Modifier
            },
        )

        if (showSheet) {
            ControlSheet(
                config = config,
                hinge = hinge,
                phoneTilt = phoneTilt,
                useTilt = useTilt,
                hingeAngle = angle,
                paneTilt = paneTilt,
                phoneTiltAngle = rawPhoneTiltDeg,
                screenTilt = screenTilt,
                simulate = simulate,
                onSimulateChange = { simulate = it },
                simulatedAngle = simulatedAngle,
                onSimulatedAngleChange = { simulatedAngle = it },
                simulatedTilt = simulatedTilt,
                onSimulatedTiltChange = { simulatedTilt = it },
                onRecenter = recenter,
                onPickImage = {
                    pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onDefaultImage = { WallpaperImage.reset(context.applicationContext) },
                onSetWallpaper = setWallpaper,
                wallpaperActive = wallpaperActive,
                overlayAvailable = OverlayFeature.AVAILABLE,
                overlayEnabled = overlayEnabled,
                liveBlurSupported = liveBlurSupported,
                dualStatus = dualStatus,
                shizukuAvailable = OverlayFeature.SHIZUKU_AVAILABLE,
                shizukuStatus = shizukuStatus,
                shizukuReady = OverlayFeature.shizukuReady(),
                shizukuInstalled = OverlayFeature.shizukuInstalled(),
                onShizukuAuthorize = { OverlayFeature.requestShizuku() },
                onOpenShizuku = { openShizuku(context) },
                foldWallpaperActive = foldWallpaper,
                angleFeedStatus = { OverlayFeature.angleFeedStatus() },
                onOpenWallpaperSettings = { openWallpaperSettings(context) },
                dualActive = dualActive,
                onDualChange = { on -> if (on) dualScreen?.start() else dualScreen?.stop() },
                onEnableOverlay = { openAccessibilitySettings(context) },
                onTestOverlay = {
                    showSheet = false
                    // Let the sheet finish closing so it isn't in the snapshot.
                    scope.launch {
                        kotlinx.coroutines.delay(450)
                        if (!OverlayFeature.playDemo()) {
                            Toast.makeText(context, "Turn on the whole-screen effect first", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onDismiss = { showSheet = false },
            )
        }
    }
}

private fun wallpaperComponent(context: Context) =
    ComponentName(context, DuoWallpaperService::class.java)

private fun isWallpaperActive(context: Context): Boolean =
    WallpaperManager.getInstance(context).wallpaperInfo?.component == wallpaperComponent(context)

private fun openShizuku(context: Context) {
    val launch = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
    val intent = launch ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/"))
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(intent) }.isFailure) {
        Toast.makeText(context, "Couldn't open Shizuku", Toast.LENGTH_SHORT).show()
    }
}

private fun openWallpaperSettings(context: Context) {
    val intent = Intent(Intent.ACTION_SET_WALLPAPER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(intent) }.isFailure) {
        Toast.makeText(context, "Couldn't open wallpaper settings", Toast.LENGTH_SHORT).show()
    }
}

private fun openAccessibilitySettings(context: Context) {
    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (runCatching { context.startActivity(intent) }.isFailure) {
        Toast.makeText(context, "Couldn't open Accessibility settings", Toast.LENGTH_SHORT).show()
    }
}

private fun openWallpaperPicker(context: Context) {
    val direct = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
        .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, wallpaperComponent(context))
    val chooser = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
    for (intent in listOf(direct, chooser)) {
        if (runCatching { context.startActivity(intent) }.isSuccess) return
    }
    Toast.makeText(context, "No live wallpaper picker found", Toast.LENGTH_SHORT).show()
}
