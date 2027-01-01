package com.ishansd.suncheck.ui

import android.graphics.Bitmap
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview as CameraPreview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.rounded.Brightness6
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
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
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun ScannerScreen(
    state: SunCheckUiState,
    onAnalyzeFrame: (ImageProxy) -> Unit,
    onManualSkyCalibrate: () -> Unit,
    onCalibrateOnSun: () -> Unit,
    onSensitivityChange: (Float) -> Unit,
    onCycleExposure: () -> Unit,
    onReset: () -> Unit,
    onFinish: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val analyzerExecutor = remember { Executors.newSingleThreadExecutor() }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }

    // Apply hardware CameraX exposure compensation (Anti-Glare -1.5 / -2.5 EV prevents sky white-out)
    LaunchedEffect(boundCamera, state.exposureEv) {
        val cam = boundCamera ?: return@LaunchedEffect
        runCatching {
            val expState = cam.cameraInfo.exposureState
            if (expState.isExposureCompensationSupported) {
                val step = expState.exposureCompensationStep.toFloat()
                if (step > 0f) {
                    val range = expState.exposureCompensationRange
                    val idx = (state.exposureEv / step).roundToInt().coerceIn(range.lower, range.upper)
                    cam.cameraControl.setExposureCompensationIndex(idx)
                }
            }
        }
    }

    val summerArc = remember(state.location.latitudeDeg) {
        SolarAstronomy.daySunArc(state.location.latitudeDeg, 172, stepMinutes = 30)
    }
    val winterArc = remember(state.location.latitudeDeg) {
        SolarAstronomy.daySunArc(state.location.latitudeDeg, 355, stepMinutes = 30)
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
                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                cameraProviderFuture.addListener({
                    runCatching {
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = CameraPreview.Builder().build().also {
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
            modifier = Modifier.fillMaxSize()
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
                        HorizonCoverageRing(
                            horizon = state.horizon,
                            currentAzimuthDeg = state.effectiveAzimuthDeg,
                            modifier = Modifier.size(56.dp)
                        )
                        val pct = (state.solarArcCoverage * 100f).roundToInt()
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (pct < 85) {
                                        "Slowly turn in a circle ($pct%)"
                                    } else {
                                        "Great scan! Ready for your score"
                                    },
                                    color = if (pct < 85) Color.White else Color(0xFF4ADE80),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                if (state.isAiModelReady) {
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
                            Text(
                                text = when {
                                    state.isAiModelReady && (state.overlayFrame?.clearSkyRatio ?: 1f) < 0.05f ->
                                        "Wall/roof blocks top — tilt up if sky is above, or keep turning."
                                    state.isAiModelReady ->
                                        "Sweep East → South → West. Green = Sky • Amber = Trees • Red = Walls/Roofs."
                                    else ->
                                        "Sweep East → South → West. Green = Clear Sky • Red = Trees & Walls."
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

                    // 1-Tap Anti-Glare Hardware Exposure Control (-1.5 EV / -2.5 EV / Auto 0 EV)
                    Surface(
                        onClick = onCycleExposure,
                        shape = RoundedCornerShape(14.dp),
                        color = if (state.exposureEv < -0.5f) {
                            SunAmber.copy(alpha = 0.25f)
                        } else {
                            Color.White.copy(alpha = 0.14f)
                        },
                        modifier = Modifier.height(50.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Brightness6,
                                contentDescription = "Exposure Anti-Glare",
                                tint = if (state.exposureEv < -0.5f) SunGold else Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = when {
                                    state.exposureEv <= -2.0f -> "-2.5 EV"
                                    state.exposureEv < -0.5f -> "-1.5 EV"
                                    else -> "Auto EV"
                                },
                                color = if (state.exposureEv < -0.5f) SunGold else Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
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

        // 1. Draw translucent Green (Sky) and Red (Trees/Walls/Buildings) overlay
        if (skyCalibrated && maskBitmap != null) {
            drawImage(
                image = maskBitmap,
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(w.roundToInt(), h.roundToInt())
            )
        } else if (skyCalibrated && overlay != null && overlay.horizonYNormalized.isNotEmpty()) {
            val cols = overlay.horizonYNormalized.size
            val skyPath = Path().apply {
                moveTo(0f, 0f)
                lineTo(w, 0f)
                for (c in cols - 1 downTo 0) {
                    val x = (c.toFloat() / (cols - 1).coerceAtLeast(1)) * w
                    val y = overlay.horizonYNormalized[c].coerceIn(0f, 1f) * h
                    lineTo(x, y)
                }
                close()
            }
            val obsPath = Path().apply {
                moveTo(0f, h)
                for (c in 0 until cols) {
                    val x = (c.toFloat() / (cols - 1).coerceAtLeast(1)) * w
                    val y = overlay.horizonYNormalized[c].coerceIn(0f, 1f) * h
                    lineTo(x, y)
                }
                lineTo(w, h)
                close()
            }
            val linePath = Path().apply {
                for (c in 0 until cols) {
                    val x = (c.toFloat() / (cols - 1).coerceAtLeast(1)) * w
                    val y = overlay.horizonYNormalized[c].coerceIn(0f, 1f) * h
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

        // 2. Project Summer (Jun 21) & Winter (Dec 21) sun paths into camera view
        if (pose.hasSensor) {
            val camAz = ((pose.azimuthDeg + azimuthOffsetDeg) % 360f + 360f) % 360f
            drawProjectedSunArc(
                arc = summerArc,
                camAzDeg = camAz,
                camPitchDeg = pose.pitchDeg,
                fov = fov,
                color = SunGold.copy(alpha = 0.9f),
                dashed = false
            )
            drawProjectedSunArc(
                arc = winterArc,
                camAzDeg = camAz,
                camPitchDeg = pose.pitchDeg,
                fov = fov,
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
    camAzDeg: Float,
    camPitchDeg: Float,
    fov: CameraFov,
    color: Color,
    dashed: Boolean
) {
    if (arc.size < 2) return
    val path = Path()
    var penDown = false
    val pitchScale = cos(Math.toRadians(camPitchDeg.toDouble())).coerceAtLeast(0.35)

    for (pt in arc) {
        var dAz = pt.azimuthDeg - camAzDeg
        while (dAz > 180.0) dAz -= 360.0
        while (dAz < -180.0) dAz += 360.0
        val dEl = pt.elevationDeg - camPitchDeg

        val x = size.width * (0.5f + ((dAz * pitchScale) / fov.horizontalDeg).toFloat())
        val y = size.height * (0.5f - (dEl / fov.verticalDeg).toFloat())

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

@Composable
private fun HorizonCoverageRing(
    horizon: HorizonProfile,
    currentAzimuthDeg: Float,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val stroke = 6.dp.toPx()
        val radius = (size.minDimension - stroke) / 2f
        val topLeft = Offset((size.width - radius * 2f) / 2f, (size.height - radius * 2f) / 2f)
        val arcSize = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f)

        for (i in 0 until HorizonProfile.BIN_COUNT) {
            val startAngle = (i * 5f) - 90f
            val color = if (horizon.scannedMask[i]) Color(0xFF4ADE80) else Color.White.copy(alpha = 0.22f)
            drawArc(
                color = color,
                startAngle = startAngle,
                sweepAngle = 4.2f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Butt)
            )
        }

        // Current pointing wedge
        val rad = Math.toRadians((currentAzimuthDeg - 90f).toDouble())
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawLine(
            color = SunGold,
            start = Offset(cx, cy),
            end = Offset(
                cx + (radius * 0.85f * cos(rad)).toFloat(),
                cy + (radius * 0.85f * sin(rad)).toFloat()
            ),
            strokeWidth = 3.dp.toPx(),
            cap = StrokeCap.Round
        )
    }
}

private fun cardinalDirection(azDeg: Int): String {
    val dirs = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
    val idx = (((azDeg + 22) % 360) / 45).coerceIn(0, 7)
    return dirs[idx]
}
