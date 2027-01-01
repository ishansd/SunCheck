package com.ishansd.suncheck.ui

import android.graphics.Bitmap
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview as CameraPreview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.SolarAstronomy
import com.ishansd.suncheck.solar.SunAngle
import com.ishansd.suncheck.ui.theme.LeafGreen
import com.ishansd.suncheck.ui.theme.ShadeRed
import com.ishansd.suncheck.ui.theme.SunAmber
import com.ishansd.suncheck.ui.theme.SunGold
import com.ishansd.suncheck.vision.CameraFov
import com.ishansd.suncheck.vision.CameraPose
import com.ishansd.suncheck.vision.SkyOverlayFrame
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

@Composable
fun ScannerScreen(
    state: SunCheckUiState,
    onAnalyzeFrame: (ImageProxy) -> Unit,
    onManualSkyCalibrate: () -> Unit,
    onCalibrateOnSun: () -> Unit,
    onSensitivityChange: (Float) -> Unit,
    onReset: () -> Unit,
    onFinish: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var boundPreviewView by remember { mutableStateOf<PreviewView?>(null) }
    var isCameraOpen by remember { mutableStateOf(false) }

    // Wait for Camera2 capture session to actually OPEN before issuing AE controls (avoids silent drops)
    DisposableEffect(boundCamera, lifecycleOwner) {
        val cam = boundCamera
        if (cam == null) {
            isCameraOpen = false
            onDispose {}
        } else {
            val observer = Observer<CameraState> { cs ->
                isCameraOpen = (cs.type == CameraState.Type.OPEN)
            }
            cam.cameraInfo.cameraState.observe(lifecycleOwner, observer)
            onDispose {
                cam.cameraInfo.cameraState.removeObserver(observer)
            }
        }
    }

    // Automatic highlight Spot-AE (FLAG_AE only, never pumps AF) + adaptive EV compensation.
    // Meters directly on the brightest sky patch instead of dark balcony walls, dropping shutter speed
    // 5-6 stops automatically with zero manual camera controls for the user.
    val aeState = remember {
        object {
            var lastMeterMs: Long = 0L
            var manualOverrideUntilMs: Long = 0L
            var lastMeterX: Float = -1f
            var lastMeterY: Float = -1f
            var spotAeActive: Boolean = false
            var darkSinceMs: Long = 0L
            var lastEvIndex: Int = Int.MIN_VALUE
            var lastEvChangeMs: Long = 0L
        }
    }

    LaunchedEffect(isCameraOpen, state.overlayFrame) {
        if (!isCameraOpen) return@LaunchedEffect
        val cam = boundCamera ?: return@LaunchedEffect
        val pv = boundPreviewView ?: return@LaunchedEffect
        val overlay = state.overlayFrame ?: return@LaunchedEffect
        if (pv.width <= 0 || pv.height <= 0) return@LaunchedEffect

        val now = System.currentTimeMillis()
        val mainExec = ContextCompat.getMainExecutor(context)

        // 1. Hardware Spot-AE metering targeted at the brightest sky/glare region
        if (now >= aeState.manualOverrideUntilMs) {
            if (overlay.hasAeMeterTarget) {
                aeState.darkSinceMs = 0L
                val moved = if (aeState.lastMeterX < 0f) {
                    1f
                } else {
                    hypot(overlay.aeMeterX - aeState.lastMeterX, overlay.aeMeterY - aeState.lastMeterY)
                }
                val due = (now - aeState.lastMeterMs) >= 750L
                val shouldUpdate = due && (!aeState.spotAeActive || moved >= 0.13f || overlay.glareRatio >= 0.08f)
                if (shouldUpdate) {
                    aeState.lastMeterMs = now
                    aeState.lastMeterX = overlay.aeMeterX
                    aeState.lastMeterY = overlay.aeMeterY
                    aeState.spotAeActive = true
                    runCatching {
                        val pvW = pv.width.toFloat()
                        val pvH = pv.height.toFloat()
                        val fillScale = maxOf(pvW / 3f, pvH / 4f)
                        val rectW = 3f * fillScale
                        val rectH = 4f * fillScale
                        val rectLeft = (pvW - rectW) * 0.5f
                        val rectTop = (pvH - rectH) * 0.5f
                        val pt = pv.meteringPointFactory.createPoint(
                            (rectLeft + overlay.aeMeterX * rectW).coerceIn(0f, pvW),
                            (rectTop + overlay.aeMeterY * rectH).coerceIn(0f, pvH),
                            0.14f
                        )
                        val action = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AE)
                            .disableAutoCancel()
                            .build()
                        val future = cam.cameraControl.startFocusAndMetering(action)
                        future.addListener({
                            runCatching { future.get() }.onFailure { err ->
                                Log.d("SunCheckAE", "Spot-AE skipped: ${err.message}")
                            }
                        }, mainExec)
                    }
                }
            } else {
                // Facing solid dark wall with no bright sky: restore full-frame AE after 1.5s
                if (aeState.darkSinceMs == 0L) aeState.darkSinceMs = now
                if (aeState.spotAeActive && (now - aeState.darkSinceMs) >= 1500L) {
                    aeState.spotAeActive = false
                    aeState.lastMeterX = -1f
                    aeState.lastMeterY = -1f
                    runCatching { cam.cameraControl.cancelFocusAndMetering() }
                }
            }
        }

        // 2. Smooth adaptive EV bias (-2.0 EV heavy glare -> -1.2 EV moderate glare -> -0.7 EV bright sky -> 0 EV dark)
        val expState = cam.cameraInfo.exposureState
        if (expState.isExposureCompensationSupported && (now - aeState.lastEvChangeMs) >= 850L) {
            val step = expState.exposureCompensationStep.toFloat()
            if (step > 0f) {
                val targetEv = when {
                    overlay.glareRatio >= 0.12f -> -2.0f
                    overlay.glareRatio >= 0.04f -> -1.2f
                    overlay.hasAeMeterTarget -> -0.7f
                    else -> 0.0f
                }
                val range = expState.exposureCompensationRange
                val targetIdx = (targetEv / step).roundToInt().coerceIn(range.lower, range.upper)
                val minDeltaIdx = (0.4f / step).roundToInt().coerceAtLeast(1)
                if (aeState.lastEvIndex == Int.MIN_VALUE || abs(targetIdx - aeState.lastEvIndex) >= minDeltaIdx) {
                    aeState.lastEvIndex = targetIdx
                    aeState.lastEvChangeMs = now
                    val evFuture = cam.cameraControl.setExposureCompensationIndex(targetIdx)
                    evFuture.addListener({
                        runCatching { evFuture.get() }.onFailure { err ->
                            Log.d("SunCheckAE", "EV comp skipped: ${err.message}")
                        }
                    }, mainExec)
                }
            }
        }
    }

    val summerArc = remember(state.effectiveLocation.latitudeDeg) {
        val doy = SolarAstronomy.summerSolsticeDoy(state.effectiveLocation.latitudeDeg)
        SolarAstronomy.daySunArc(state.effectiveLocation.latitudeDeg, doy, stepMinutes = 30)
    }
    val winterArc = remember(state.effectiveLocation.latitudeDeg) {
        val doy = SolarAstronomy.winterSolsticeDoy(state.effectiveLocation.latitudeDeg)
        SolarAstronomy.daySunArc(state.effectiveLocation.latitudeDeg, doy, stepMinutes = 30)
    }

    DisposableEffect(Unit) {
        onDispose {
            analyzerExecutor.shutdown()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // 1. Live CameraX Preview
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val previewView = PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                }
                boundPreviewView = previewView
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    runCatching {
                        val cameraProvider = cameraProviderFuture.get()
                        val previewSelector = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .build()
                        val preview = CameraPreview.Builder()
                            .setResolutionSelector(previewSelector)
                            .build()
                            .also {
                                it.surfaceProvider = previewView.surfaceProvider
                            }
                        val resolutionSelector = ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()
                        val analysis = ImageAnalysis.Builder()
                            .setResolutionSelector(resolutionSelector)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                            .also { imageAnalysis ->
                                imageAnalysis.setAnalyzer(analyzerExecutor) { imageProxy ->
                                    try {
                                        onAnalyzeFrame(imageProxy)
                                    } finally {
                                        imageProxy.close()
                                    }
                                }
                            }
                        cameraProvider.unbindAll()
                        boundCamera = cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analysis
                        )
                    }
                }, ContextCompat.getMainExecutor(ctx))
                previewView
            }
        )

        // 2. Live AR Sky-vs-Obstruction Overlay (2D AI Mask or 1D Fallback) + Projected Sun Arcs
        val readyToScan = state.isAiModelReady || state.skySignature != null
        SkyArOverlayCanvas(
            overlay = state.overlayFrame,
            pose = state.pose,
            azimuthOffsetDeg = state.azimuthOffsetDeg,
            fov = state.fov,
            summerArc = summerArc,
            winterArc = winterArc,
            skyCalibrated = readyToScan,
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(boundCamera, boundPreviewView, isCameraOpen) {
                    detectTapGestures { offset ->
                        val cam = boundCamera ?: return@detectTapGestures
                        val pv = boundPreviewView ?: return@detectTapGestures
                        if (!isCameraOpen || pv.width <= 0 || pv.height <= 0) return@detectTapGestures
                        aeState.manualOverrideUntilMs = System.currentTimeMillis() + 2500L
                        aeState.spotAeActive = true
                        runCatching {
                            val pt = pv.meteringPointFactory.createPoint(offset.x, offset.y, 0.14f)
                            val action = FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AE)
                                .disableAutoCancel()
                                .build()
                            cam.cameraControl.startFocusAndMetering(action)
                        }
                    }
                }
        )

        // 3. Top Guidance HUD
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = Color.White
                    )
                }

                // Live Compass Heading + Pitch Pill
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = Color.Black.copy(alpha = 0.62f)
                ) {
                    val az = state.effectiveAzimuthDeg.roundToInt()
                    val dir = cardinalDirection(az)
                    val pitch = state.pose.pitchDeg.roundToInt()
                    Text(
                        text = "$dir $az°  •  Tilt ${pitch}°",
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                    )
                }

                // 1-Tap Optical Sun Lock Chip (fixes RCC steel rebar compass drift)
                Surface(
                    onClick = onCalibrateOnSun,
                    shape = RoundedCornerShape(20.dp),
                    color = if (state.sunLocked) LeafGreen.copy(alpha = 0.85f) else SunAmber.copy(alpha = 0.9f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WbSunny,
                            contentDescription = "Calibrate on Sun",
                            tint = Color.Black,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = if (state.sunLocked) "Sun OK" else "Sun Lock",
                            color = Color.Black,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Step Instruction Card + 360° Ring
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = Color.Black.copy(alpha = 0.72f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (!state.isAiModelReady && state.skySignature == null) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Step 1: Tilt phone UP at open sky",
                                color = SunGold,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Hold tilted up for 1 second so SunCheck learns today's sky color.",
                                color = Color.White.copy(alpha = 0.88f),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Button(
                            onClick = onManualSkyCalibrate,
                            colors = ButtonDefaults.buttonColors(containerColor = SunAmber),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Use Sky", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        LiveSkyDomeRadar(
                            horizon = state.horizon,
                            currentAzimuthDeg = state.effectiveAzimuthDeg,
                            currentPitchDeg = state.pose.pitchDeg,
                            modifier = Modifier.size(66.dp)
                        )
                        val horizonPct = (state.solarArcCoverage * 100f).roundToInt()
                        val upperPct = (state.upperDomeCoverage * 100f).roundToInt()
                        val phase2 = horizonPct >= 75 && upperPct < 55
                        val allDone = horizonPct >= 75 && upperPct >= 55
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = when {
                                        allDone -> "Full Sky Dome Ready ✓"
                                        phase2 -> "Step 2: Tilt UP ↑ ($upperPct%)"
                                        else -> "Step 1: Horizon ($horizonPct%)"
                                    },
                                    color = when {
                                        allDone -> Color(0xFF4ADE80)
                                        phase2 -> SunGold
                                        else -> Color.White
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                if (phase2 && state.pose.pitchDeg < 35f) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = SunAmber.copy(alpha = 0.85f)
                                    ) {
                                        Text(
                                            text = "↑ Tilt Up",
                                            color = Color.Black,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                } else if (state.isAiModelReady) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = LeafGreen.copy(alpha = 0.35f)
                                    ) {
                                        Text(
                                            text = "Vision AI",
                                            color = Color(0xFF86EFAC),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                if ((state.overlayFrame?.glareRatio ?: 0f) >= 0.08f) {
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = SunAmber.copy(alpha = 0.35f)
                                    ) {
                                        Text(
                                            text = "Anti-Glare",
                                            color = SunGold,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                                val sweepDir = if (state.effectiveLocation.latitudeDeg >= 0.0) {
                                    "East → South → West"
                                } else {
                                    "East → North → West"
                                }
                                Text(
                                    text = when {
                                        allDone ->
                                            "Horizon & overhead sky captured! Tap See My Solar Score."
                                        phase2 ->
                                            "Tilt ~50° up & pan to check balcony roof or high trees (or finish now if open sky)."
                                        state.isAiModelReady && (state.overlayFrame?.clearSkyRatio ?: 1f) < 0.05f ->
                                            "Wall/roof blocks view — tilt up if sky is above, or keep turning."
                                        state.isAiModelReady ->
                                            "Sweep $sweepDir. Green = Sky • Amber = Trees • Red = Walls/Roofs."
                                        else ->
                                            "Sweep $sweepDir. Green = Clear Sky • Red = Trees & Walls."
                                    },
                                    color = Color.White.copy(alpha = 0.82f),
                                    style = MaterialTheme.typography.bodySmall
                                )
                        }
                    }
                }
            }
        }

        // 4. Bottom Controls Bar
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            shape = RoundedCornerShape(22.dp),
            color = Color.Black.copy(alpha = 0.78f)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!state.isAiModelReady && state.skySignature != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Tree Detect",
                            color = Color.White.copy(alpha = 0.85f),
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = state.skySensitivity,
                            onValueChange = onSensitivityChange,
                            valueRange = 0.5f..1.7f,
                            modifier = Modifier.weight(1f),
                            colors = SliderDefaults.colors(
                                thumbColor = SunAmber,
                                activeTrackColor = SunAmber
                            )
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    IconButton(
                        onClick = onReset,
                        modifier = Modifier
                            .size(50.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White.copy(alpha = 0.14f))
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Reset Scan",
                            tint = Color.White
                        )
                    }

                    val canFinish = (state.isAiModelReady || state.skySignature != null) &&
                        (state.solarArcCoverage >= 0.65f || state.horizon.totalCoverageFraction >= 0.60f)
                    Button(
                        onClick = onFinish,
                        enabled = canFinish,
                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = LeafGreen,
                            contentColor = Color.White,
                            disabledContainerColor = Color.White.copy(alpha = 0.22f),
                            disabledContentColor = Color.White.copy(alpha = 0.78f)
                        )
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (canFinish) "See My Solar Score" else "Sweep Sky to Unlock",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SkyArOverlayCanvas(
    overlay: SkyOverlayFrame?,
    pose: CameraPose,
    azimuthOffsetDeg: Float,
    fov: CameraFov,
    summerArc: List<SunAngle>,
    winterArc: List<SunAngle>,
    skyCalibrated: Boolean,
    modifier: Modifier = Modifier
) {
    val maskBitmap = remember(overlay?.mask2d, overlay?.maskWidth, overlay?.maskHeight) {
        val m = overlay?.mask2d ?: return@remember null
        val mw = overlay.maskWidth
        val mh = overlay.maskHeight
        if (mw <= 0 || mh <= 0 || m.size < mw * mh) return@remember null
        val pixels = IntArray(mw * mh) { idx ->
            when (m[idx].toInt()) {
                2 -> 0xE6FFFFFF.toInt() // crisp white sky/obstruction contour
                1 -> 0x3316A34A          // translucent green clear sky
                3 -> 0x52F59E0B          // translucent amber trimmable tree/foliage
                else -> 0x48DC2626       // translucent red building/wall/structure
            }
        }
        Bitmap.createBitmap(pixels, mw, mh, Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        // Exact FILL_CENTER rendered rect of the upright 3:4 camera stream inside PreviewView
        val fillScale = maxOf(w / 3f, h / 4f)
        val rectW = 3f * fillScale
        val rectH = 4f * fillScale
        val rectLeft = (w - rectW) * 0.5f
        val rectTop = (h - rectH) * 0.5f

        // 1. Draw translucent Green (Sky), Amber (Trees), Red (Walls) aligned 1:1 with FILL_CENTER preview
        if (skyCalibrated && maskBitmap != null) {
            drawImage(
                image = maskBitmap,
                dstOffset = IntOffset(rectLeft.roundToInt(), rectTop.roundToInt()),
                dstSize = IntSize(rectW.roundToInt(), rectH.roundToInt())
            )
        } else if (skyCalibrated && overlay != null && overlay.horizonYNormalized.isNotEmpty()) {
            val cols = overlay.horizonYNormalized.size
            val skyPath = Path().apply {
                moveTo(rectLeft, rectTop)
                lineTo(rectLeft + rectW, rectTop)
                for (c in cols - 1 downTo 0) {
                    val x = rectLeft + (c.toFloat() / (cols - 1).coerceAtLeast(1)) * rectW
                    val y = rectTop + overlay.horizonYNormalized[c].coerceIn(0f, 1f) * rectH
                    lineTo(x, y)
                }
                close()
            }
            val obsPath = Path().apply {
                moveTo(rectLeft, rectTop + rectH)
                for (c in 0 until cols) {
                    val x = rectLeft + (c.toFloat() / (cols - 1).coerceAtLeast(1)) * rectW
                    val y = rectTop + overlay.horizonYNormalized[c].coerceIn(0f, 1f) * rectH
                    lineTo(x, y)
                }
                lineTo(rectLeft + rectW, rectTop + rectH)
                close()
            }
            val linePath = Path().apply {
                for (c in 0 until cols) {
                    val x = rectLeft + (c.toFloat() / (cols - 1).coerceAtLeast(1)) * rectW
                    val y = rectTop + overlay.horizonYNormalized[c].coerceIn(0f, 1f) * rectH
                    if (c == 0) moveTo(x, y) else lineTo(x, y)
                }
            }

            drawPath(skyPath, color = LeafGreen.copy(alpha = 0.20f))
            drawPath(obsPath, color = ShadeRed.copy(alpha = 0.26f))
            drawPath(
                linePath,
                color = Color.White.copy(alpha = 0.92f),
                style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
            )
        }

        // 2. Project Summer & Winter sun paths via exact 3x3 rotation matrix into the exact 3:4 preview rect
        if (pose.hasSensor) {
            drawProjectedSunArc(
                arc = summerArc,
                pose = pose,
                azimuthOffsetDeg = azimuthOffsetDeg,
                fov = fov,
                rectLeft = rectLeft,
                rectTop = rectTop,
                rectW = rectW,
                rectH = rectH,
                color = SunGold.copy(alpha = 0.9f),
                dashed = false
            )
            drawProjectedSunArc(
                arc = winterArc,
                pose = pose,
                azimuthOffsetDeg = azimuthOffsetDeg,
                fov = fov,
                rectLeft = rectLeft,
                rectTop = rectTop,
                rectW = rectW,
                rectH = rectH,
                color = Color(0xFFFB923C).copy(alpha = 0.95f),
                dashed = true
            )
        }

        // 3. Subtle center crosshair (for Aiming at Sky or 1-tap Sun Lock)
        val cx = w / 2f
        val cy = h / 2f
        val r = 18.dp.toPx()
        drawCircle(
            color = Color.White.copy(alpha = 0.7f),
            radius = r,
            center = Offset(cx, cy),
            style = Stroke(width = 2.dp.toPx())
        )
        drawCircle(
            color = SunGold,
            radius = 3.dp.toPx(),
            center = Offset(cx, cy)
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawProjectedSunArc(
    arc: List<SunAngle>,
    pose: CameraPose,
    azimuthOffsetDeg: Float,
    fov: CameraFov,
    rectLeft: Float,
    rectTop: Float,
    rectW: Float,
    rectH: Float,
    color: Color,
    dashed: Boolean
) {
    if (arc.size < 2) return
    val rMat = pose.trueNorthRotationMatrix()
    val tanHalfH = tan(Math.toRadians(fov.horizontalDeg * 0.5))
    val tanHalfV = tan(Math.toRadians(fov.verticalDeg * 0.5))
    val path = Path()
    var penDown = false

    for (pt in arc) {
        val azRad = Math.toRadians(pt.azimuthDeg - azimuthOffsetDeg)
        val elRad = Math.toRadians(pt.elevationDeg)
        val cosEl = cos(elRad)
        val sx = cosEl * sin(azRad)
        val sy = cosEl * cos(azRad)
        val sz = sin(elRad)

        // World ENU -> Device coordinates via R^T * sun_world
        val vx = rMat[0] * sx + rMat[3] * sy + rMat[6] * sz
        val vy = rMat[1] * sx + rMat[4] * sy + rMat[7] * sz
        val vz = rMat[2] * sx + rMat[5] * sy + rMat[8] * sz

        // Back camera looks along -z_dev, so point is in front iff vz < -0.05
        if (vz >= -0.05) {
            penDown = false
            continue
        }

        val depth = -vz
        val uNorm = (vx / depth) / (2.0 * tanHalfH)
        val vNorm = (vy / depth) / (2.0 * tanHalfV)
        val x = rectLeft + rectW * (0.5f + uNorm.toFloat())
        val y = rectTop + rectH * (0.5f - vNorm.toFloat())

        val inBounds = x in -size.width * 0.4f..size.width * 1.4f &&
            y in -size.height * 0.4f..size.height * 1.4f
        if (inBounds) {
            if (!penDown) {
                path.moveTo(x, y)
                penDown = true
            } else {
                path.lineTo(x, y)
            }
            drawCircle(color = color, radius = 3.5.dp.toPx(), center = Offset(x, y))
        } else {
            penDown = false
        }
    }

    drawPath(
        path = path,
        color = color,
        style = Stroke(
            width = 2.5.dp.toPx(),
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(14f, 10f)) else null
        )
    )
}

/**
 * Live mini 2D top-down Sky Dome Radar (sky-looking-up orientation matching PolarSkyDomeView:
 * N = top, E = left, S = bottom, W = right) showing both:
 * - Outer ring (0°..45°): horizon buildings & trees
 * - Inner ring (45°..90°): overhead sky / balcony ceiling / canopy
 * Aggregates every cell in each 2x3 block so no horizon band is skipped.
 */
@Composable
private fun LiveSkyDomeRadar(
    horizon: HorizonProfile,
    currentAzimuthDeg: Float,
    currentPitchDeg: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val radius = (size.minDimension / 2f) - 2.dp.toPx()
        val cx = size.width / 2f
        val cy = size.height / 2f

        drawCircle(
            color = Color.White.copy(alpha = 0.12f),
            radius = radius,
            center = Offset(cx, cy)
        )

        // Draw 2D dome sectors counter-clockwise from North (N=top, E=left, S=bottom, W=right)
        val azStep = 2 // 10° sectors (2 x 5° bins)
        val elStep = 3 // 15° rings (3 x 5° bands)
        for (az in 0 until HorizonProfile.BIN_COUNT step azStep) {
            val azCenterDeg = (az + 0.5) * HorizonProfile.BIN_STEP_DEG
            // Counter-clockwise sky-looking-up arc angle: 0°(N) -> -90°, 90°(E) -> -180°, 270°(W) -> 0°
            val startAngle = (-90.0 - (azCenterDeg + 5.0)).toFloat()
            for (eb in 0 until HorizonProfile.ELEV_BINS step elStep) {
                // Aggregate all 2x3 cells in this block, prioritizing direct observations over inferred/unseen
                var obsSky = 0; var obsTree = 0; var obsBldg = 0
                var infSky = 0; var infBlk = 0
                for (da in 0 until azStep) {
                    for (de in 0 until elStep) {
                        when (horizon.cellAt(az + da, eb + de)) {
                            HorizonProfile.DOME_SKY -> obsSky++
                            HorizonProfile.DOME_TREE -> obsTree++
                            HorizonProfile.DOME_BUILDING -> obsBldg++
                            HorizonProfile.DOME_INFERRED_SKY -> infSky++
                            HorizonProfile.DOME_INFERRED_BLOCKED -> infBlk++
                        }
                    }
                }
                val color = when {
                    obsSky + obsTree + obsBldg > 0 -> when {
                        obsSky >= obsTree + obsBldg -> Color(0xFF4ADE80).copy(alpha = 0.85f)
                        obsTree > obsBldg -> Color(0xFFF59E0B).copy(alpha = 0.85f)
                        else -> Color(0xFFEF4444).copy(alpha = 0.85f)
                    }
                    infBlk > 0 -> Color(0xFFEF4444).copy(alpha = 0.25f)
                    infSky > 0 -> Color(0xFF4ADE80).copy(alpha = 0.22f)
                    else -> continue
                }
                val rOuter = radius * (1f - eb / HorizonProfile.ELEV_BINS.toFloat())
                val rInner = radius * (1f - (eb + elStep) / HorizonProfile.ELEV_BINS.toFloat())
                val rMid = (rOuter + rInner) / 2f
                val bandStroke = (rOuter - rInner).coerceAtLeast(1.5f)
                drawArc(
                    color = color,
                    startAngle = startAngle,
                    sweepAngle = 10.5f,
                    useCenter = false,
                    topLeft = Offset(cx - rMid, cy - rMid),
                    size = androidx.compose.ui.geometry.Size(rMid * 2f, rMid * 2f),
                    style = Stroke(width = bandStroke, cap = StrokeCap.Butt)
                )
            }
        }

        // Outer rim (0° horizon) + dashed 45° ring separating Horizon vs Overhead sky
        drawCircle(
            color = Color.White.copy(alpha = 0.45f),
            radius = radius,
            center = Offset(cx, cy),
            style = Stroke(width = 1.2.dp.toPx())
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.45f),
            radius = radius * 0.5f,
            center = Offset(cx, cy),
            style = Stroke(
                width = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f))
            )
        )

        // Live camera pointing dot (sky-looking-up: N=top, E=left, S=bottom, W=right)
        val rNorm = ((90f - currentPitchDeg.coerceIn(0f, 90f)) / 90f)
        val rad = Math.toRadians(currentAzimuthDeg.toDouble())
        val dotX = cx - (radius * rNorm * sin(rad)).toFloat()
        val dotY = cy - (radius * rNorm * cos(rad)).toFloat()
        drawCircle(
            color = Color.White,
            radius = 5.dp.toPx(),
            center = Offset(dotX, dotY)
        )
        drawCircle(
            color = SunGold,
            radius = 3.2.dp.toPx(),
            center = Offset(dotX, dotY)
        )
    }
}

private fun cardinalDirection(azDeg: Int): String {
    val dirs = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    val idx = (((azDeg + 22) % 360) / 45).coerceIn(0, 7)
    return dirs[idx]
}
