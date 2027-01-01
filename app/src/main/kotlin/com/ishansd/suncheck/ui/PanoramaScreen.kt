package com.ishansd.suncheck.ui

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Typeface
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PanoramaHorizontal
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.ObstructionKind
import com.ishansd.suncheck.solar.SolarAstronomy
import com.ishansd.suncheck.solar.SunAngle
import com.ishansd.suncheck.ui.theme.LeafGreen
import com.ishansd.suncheck.ui.theme.SunGold
import com.ishansd.suncheck.vision.SkyDomePanorama
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private enum class DomeViewMode {
    POLAR_DOME,
    EQUIRECTANGULAR_PANORAMA
}

@Composable
fun PanoramaScreen(
    state: SunCheckUiState,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)

    val report = state.report ?: return
    val horizon = report.effectiveHorizon
    val panorama = state.panorama
    val hasPhotos = panorama?.hasCapturedPixels == true

    var viewMode by remember { mutableStateOf(DomeViewMode.POLAR_DOME) }
    var showAiMask by remember { mutableStateOf(true) }
    var showSunPaths by remember { mutableStateOf(true) }

    val summerArc = remember(state.effectiveLocation.latitudeDeg) {
        val doy = SolarAstronomy.summerSolsticeDoy(state.effectiveLocation.latitudeDeg)
        SolarAstronomy.daySunArcWithHours(state.effectiveLocation.latitudeDeg, doy, stepMinutes = 15)
    }
    val equinoxArc = remember(state.effectiveLocation.latitudeDeg) {
        SolarAstronomy.daySunArcWithHours(state.effectiveLocation.latitudeDeg, 80, stepMinutes = 15)
    }
    val winterArc = remember(state.effectiveLocation.latitudeDeg) {
        val doy = SolarAstronomy.winterSolsticeDoy(state.effectiveLocation.latitudeDeg)
        SolarAstronomy.daySunArcWithHours(state.effectiveLocation.latitudeDeg, doy, stepMinutes = 15)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0F172A))
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = Color.White
                    )
                }
                Column {
                    Text(
                        text = "360° Sky Dome Panorama",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = if (hasPhotos) {
                            "Stitched camera sky dome • ${state.effectiveLocation.label}"
                        } else {
                            "Demo sky dome • Scan live to stitch your photos"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
        }

        // Mode Switcher (Polar Sky Dome vs. 360° Unwrapped Panorama)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FilterChip(
                selected = viewMode == DomeViewMode.POLAR_DOME,
                onClick = { viewMode = DomeViewMode.POLAR_DOME },
                label = { Text("Sky Dome") },
                leadingIcon = { Icon(Icons.Rounded.Public, contentDescription = null, modifier = Modifier.size(18.dp)) },
                modifier = Modifier.weight(1f),
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = Color(0xFF1E293B),
                    labelColor = Color(0xFFCBD5E1),
                    iconColor = Color(0xFFCBD5E1),
                    selectedContainerColor = Color(0xFF0284C7),
                    selectedLabelColor = Color.White,
                    selectedLeadingIconColor = Color.White
                )
            )
            FilterChip(
                selected = viewMode == DomeViewMode.EQUIRECTANGULAR_PANORAMA,
                onClick = { viewMode = DomeViewMode.EQUIRECTANGULAR_PANORAMA },
                label = { Text("360° Panorama") },
                leadingIcon = { Icon(Icons.Rounded.PanoramaHorizontal, contentDescription = null, modifier = Modifier.size(18.dp)) },
                modifier = Modifier.weight(1f),
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = Color(0xFF1E293B),
                    labelColor = Color(0xFFCBD5E1),
                    iconColor = Color(0xFFCBD5E1),
                    selectedContainerColor = Color(0xFF0284C7),
                    selectedLabelColor = Color.White,
                    selectedLeadingIconColor = Color.White
                )
            )
        }

        // Main Interactive Dome / Panorama Canvas
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            when (viewMode) {
                DomeViewMode.POLAR_DOME -> {
                    PolarSkyDomeView(
                        panorama = panorama,
                        horizon = horizon,
                        showAiMask = showAiMask,
                        showSunPaths = showSunPaths,
                        summerArc = summerArc,
                        equinoxArc = equinoxArc,
                        winterArc = winterArc,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                    )
                }

                DomeViewMode.EQUIRECTANGULAR_PANORAMA -> {
                    EquirectangularPanoramaView(
                        panorama = panorama,
                        horizon = horizon,
                        isNorthernHemisphere = state.effectiveLocation.latitudeDeg >= 0.0,
                        showAiMask = showAiMask,
                        showSunPaths = showSunPaths,
                        summerArc = summerArc,
                        equinoxArc = equinoxArc,
                        winterArc = winterArc,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        // Caption / Orientation note
        Text(
            text = if (viewMode == DomeViewMode.POLAR_DOME) {
                "Looking straight up: Center = Overhead (90°) • Rim = Horizon (0°). North is top; East is left."
            } else {
                "Drag sideways to pan all 360° (N → E → S → W → N). Top = Overhead (90°) • Bottom = Horizon (0°)."
            },
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF94A3B8)
        )

        // Overlay Toggle Controls & Legend
        Surface(
            color = Color(0xFF1E293B),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilterChip(
                        selected = showAiMask,
                        onClick = { showAiMask = !showAiMask },
                        label = { Text("AI Mask") },
                        leadingIcon = { Icon(Icons.Rounded.Layers, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color(0xFF0F172A),
                            labelColor = Color(0xFFCBD5E1),
                            iconColor = Color(0xFFCBD5E1),
                            selectedContainerColor = LeafGreen.copy(alpha = 0.28f),
                            selectedLabelColor = Color(0xFF86EFAC),
                            selectedLeadingIconColor = Color(0xFF86EFAC)
                        )
                    )
                    FilterChip(
                        selected = showSunPaths,
                        onClick = { showSunPaths = !showSunPaths },
                        label = { Text("Sun Paths") },
                        leadingIcon = { Icon(Icons.Rounded.WbSunny, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color(0xFF0F172A),
                            labelColor = Color(0xFFCBD5E1),
                            iconColor = Color(0xFFCBD5E1),
                            selectedContainerColor = SunGold.copy(alpha = 0.25f),
                            selectedLabelColor = SunGold,
                            selectedLeadingIconColor = SunGold
                        )
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    DomeLegendItem(SunGold, "Summer")
                    DomeLegendItem(Color(0xFF38BDF8), "Equinox")
                    DomeLegendItem(Color(0xFFFB923C), "Winter")
                    DomeLegendItem(Color(0xFFF59E0B), "Trees")
                    DomeLegendItem(Color(0xFFEF4444), "Walls")
                }
            }
        }
    }
}

@Composable
private fun PolarSkyDomeView(
    panorama: SkyDomePanorama?,
    horizon: HorizonProfile,
    showAiMask: Boolean,
    showSunPaths: Boolean,
    summerArc: List<Pair<Double, SunAngle>>,
    equinoxArc: List<Pair<Double, SunAngle>>,
    winterArc: List<Pair<Double, SunAngle>>,
    modifier: Modifier = Modifier
) {
    val domeBitmap = remember(panorama, horizon, showAiMask) {
        renderPolarDomeBitmap(panorama, horizon, showAiMask, sizePx = 380).asImageBitmap()
    }

    Canvas(modifier = modifier.padding(14.dp)) {
        val side = minOf(size.width, size.height)
        val cx = size.width / 2f
        val cy = size.height / 2f
        val radius = side / 2f - 18.dp.toPx()
        val left = (cx - radius).roundToInt()
        val top = (cy - radius).roundToInt()
        val diam = (radius * 2f).roundToInt().coerceAtLeast(1)

        // 1. Stitched Polar Sky Dome Photo (+ optional AI tint)
        drawImage(
            image = domeBitmap,
            dstOffset = IntOffset(left, top),
            dstSize = IntSize(diam, diam)
        )

        // 2. Elevation Rings (0°, 30°, 60°) & Cardinal Spokes
        listOf(1.0f, 2f / 3f, 1f / 3f).forEachIndexed { idx, frac ->
            drawCircle(
                color = Color.White.copy(alpha = if (idx == 0) 0.55f else 0.25f),
                radius = radius * frac,
                center = Offset(cx, cy),
                style = Stroke(width = if (idx == 0) 2.dp.toPx() else 1.dp.toPx())
            )
        }
        drawLine(
            color = Color.White.copy(alpha = 0.20f),
            start = Offset(cx - radius, cy),
            end = Offset(cx + radius, cy),
            strokeWidth = 1.dp.toPx()
        )
        drawLine(
            color = Color.White.copy(alpha = 0.20f),
            start = Offset(cx, cy - radius),
            end = Offset(cx, cy + radius),
            strokeWidth = 1.dp.toPx()
        )

        // Helper: sky-looking-up polar projection (N = top, E = left, S = bottom, W = right)
        fun projectPolar(azDeg: Double, elDeg: Double): Offset {
            val rNorm = ((90.0 - elDeg.coerceIn(0.0, 90.0)) / 90.0).toFloat()
            val rad = Math.toRadians(azDeg)
            val px = cx - (radius * rNorm * sin(rad)).toFloat()
            val py = cy - (radius * rNorm * cos(rad)).toFloat()
            return Offset(px, py)
        }

        // 3. Summer, Equinox & Winter Sun Curves + Hour Labels
        if (showSunPaths) {
            fun drawPolarArc(
                arc: List<Pair<Double, SunAngle>>,
                color: Color,
                dashed: Boolean,
                drawHourDots: Boolean
            ) {
                val path = Path()
                var started = false
                for ((_, pt) in arc) {
                    val off = projectPolar(pt.azimuthDeg, pt.elevationDeg)
                    if (!started) {
                        path.moveTo(off.x, off.y)
                        started = true
                    } else {
                        path.lineTo(off.x, off.y)
                    }
                }
                if (started) {
                    drawPath(
                        path = path,
                        color = color,
                        style = Stroke(
                            width = 2.6.dp.toPx(),
                            cap = StrokeCap.Round,
                            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null
                        )
                    )
                }
                if (drawHourDots) {
                    val labelPaint = Paint().apply {
                        isAntiAlias = true
                        this.color = android.graphics.Color.WHITE
                        textSize = 10.dp.toPx()
                        typeface = Typeface.DEFAULT_BOLD
                        textAlign = Paint.Align.CENTER
                        setShadowLayer(4f, 0f, 1f, android.graphics.Color.BLACK)
                    }
                    for ((hr, pt) in arc) {
                        val wholeHr = hr.roundToInt()
                        if (kotlin.math.abs(hr - wholeHr) < 0.01 && wholeHr in listOf(7, 9, 12, 15, 17)) {
                            val off = projectPolar(pt.azimuthDeg, pt.elevationDeg)
                            drawCircle(color = color, radius = 3.5.dp.toPx(), center = off)
                            val txt = when {
                                wholeHr == 12 -> "12p"
                                wholeHr < 12 -> "${wholeHr}a"
                                else -> "${wholeHr - 12}p"
                            }
                            drawContext.canvas.nativeCanvas.drawText(txt, off.x, off.y - 6.dp.toPx(), labelPaint)
                        }
                    }
                }
            }

            drawPolarArc(equinoxArc, Color(0xFF38BDF8).copy(alpha = 0.85f), dashed = false, drawHourDots = false)
            drawPolarArc(summerArc, SunGold, dashed = false, drawHourDots = true)
            drawPolarArc(winterArc, Color(0xFFFB923C), dashed = true, drawHourDots = true)
        }

        // 4. Cardinal Rim Labels (Sky-Looking-Up: N top, E left, S bottom, W right)
        val cardinalPaint = Paint().apply {
            isAntiAlias = true
            color = android.graphics.Color.WHITE
            textSize = 13.dp.toPx()
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        val nc = drawContext.canvas.nativeCanvas
        val pad = 12.dp.toPx()
        nc.drawText("N", cx, cy - radius - 5.dp.toPx(), cardinalPaint)
        nc.drawText("S", cx, cy + radius + pad + 2.dp.toPx(), cardinalPaint)
        nc.drawText("E", cx - radius - pad, cy + 4.dp.toPx(), cardinalPaint)
        nc.drawText("W", cx + radius + pad, cy + 4.dp.toPx(), cardinalPaint)
    }
}

@Composable
private fun EquirectangularPanoramaView(
    panorama: SkyDomePanorama?,
    horizon: HorizonProfile,
    isNorthernHemisphere: Boolean,
    showAiMask: Boolean,
    showSunPaths: Boolean,
    summerArc: List<Pair<Double, SunAngle>>,
    equinoxArc: List<Pair<Double, SunAngle>>,
    winterArc: List<Pair<Double, SunAngle>>,
    modifier: Modifier = Modifier
) {
    val panoBitmap = remember(panorama, horizon, showAiMask) {
        renderEquirectangularBitmap(panorama, horizon, showAiMask).asImageBitmap()
    }
    // Density-aware initial scroll centered on South (180° -> 360.dp) in North, or North (0°) in South
    val density = LocalDensity.current
    val initialScrollPx = remember(density, isNorthernHemisphere) {
        if (isNorthernHemisphere) with(density) { 360.dp.roundToPx() } else 0
    }
    val scrollState = rememberScrollState(initial = initialScrollPx)

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(300.dp)
                .horizontalScroll(scrollState)
        ) {
            Canvas(
                modifier = Modifier
                    .width(1080.dp)
                    .height(300.dp)
            ) {
                val w = size.width
                val h = size.height - 26.dp.toPx()

                drawImage(
                    image = panoBitmap,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(w.roundToInt(), h.roundToInt())
                )

                // Horizontal elevation gridlines (30°, 60°)
                listOf(30.0, 60.0).forEach { el ->
                    val y = (h * (1.0 - el / 90.0)).toFloat()
                    drawLine(
                        color = Color.White.copy(alpha = 0.25f),
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = 1.dp.toPx()
                    )
                }

                // Vertical compass gridlines every 45°
                val compassLabels = listOf("N", "NE", "E", "SE", "S", "SW", "W", "NW", "N")
                val labelPaint = Paint().apply {
                    isAntiAlias = true
                    color = android.graphics.Color.WHITE
                    textSize = 12.dp.toPx()
                    typeface = Typeface.DEFAULT_BOLD
                    textAlign = Paint.Align.CENTER
                }
                for (i in 0..8) {
                    val x = (i / 8f) * w
                    drawLine(
                        color = Color.White.copy(alpha = 0.22f),
                        start = Offset(x, 0f),
                        end = Offset(x, h),
                        strokeWidth = 1.dp.toPx()
                    )
                    val tx = x.coerceIn(14.dp.toPx(), w - 14.dp.toPx())
                    drawContext.canvas.nativeCanvas.drawText(compassLabels[i], tx, h + 18.dp.toPx(), labelPaint)
                }

                if (showSunPaths) {
                    fun drawPanoArc(
                        arc: List<Pair<Double, SunAngle>>,
                        color: Color,
                        dashed: Boolean,
                        drawHourLabels: Boolean
                    ) {
                        val path = Path()
                        var prevX: Float? = null
                        for ((_, pt) in arc) {
                            val x = ((pt.azimuthDeg / 360.0) * w).toFloat()
                            val y = (h * (1.0 - pt.elevationDeg.coerceIn(0.0, 90.0) / 90.0)).toFloat()
                            if (prevX == null || kotlin.math.abs(x - prevX) > w * 0.45f) {
                                path.moveTo(x, y)
                            } else {
                                path.lineTo(x, y)
                            }
                            prevX = x
                        }
                        drawPath(
                            path = path,
                            color = color,
                            style = Stroke(
                                width = 2.8.dp.toPx(),
                                cap = StrokeCap.Round,
                                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null
                            )
                        )
                        if (drawHourLabels) {
                            val hrPaint = Paint().apply {
                                isAntiAlias = true
                                this.color = android.graphics.Color.WHITE
                                textSize = 10.dp.toPx()
                                typeface = Typeface.DEFAULT_BOLD
                                textAlign = Paint.Align.CENTER
                                setShadowLayer(4f, 0f, 1f, android.graphics.Color.BLACK)
                            }
                            for ((hr, pt) in arc) {
                                val wholeHr = hr.roundToInt()
                                if (kotlin.math.abs(hr - wholeHr) < 0.01 && wholeHr in listOf(7, 9, 12, 15, 17)) {
                                    val x = ((pt.azimuthDeg / 360.0) * w).toFloat()
                                    val y = (h * (1.0 - pt.elevationDeg.coerceIn(0.0, 90.0) / 90.0)).toFloat()
                                    drawCircle(color = color, radius = 3.5.dp.toPx(), center = Offset(x, y))
                                    val txt = when {
                                        wholeHr == 12 -> "12p"
                                        wholeHr < 12 -> "${wholeHr}a"
                                        else -> "${wholeHr - 12}p"
                                    }
                                    drawContext.canvas.nativeCanvas.drawText(txt, x, (y - 6.dp.toPx()).coerceAtLeast(12f), hrPaint)
                                }
                            }
                        }
                    }

                    drawPanoArc(equinoxArc, Color(0xFF38BDF8).copy(alpha = 0.85f), dashed = false, drawHourLabels = false)
                    drawPanoArc(summerArc, SunGold, dashed = false, drawHourLabels = true)
                    drawPanoArc(winterArc, Color(0xFFFB923C), dashed = true, drawHourLabels = true)
                }
            }
        }
    }
}

@Composable
private fun DomeLegendItem(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .background(color, RoundedCornerShape(3.dp))
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
    }
}

private fun sampleDomePixelArgb(
    panorama: SkyDomePanorama?,
    horizon: HorizonProfile,
    azDeg: Double,
    elDeg: Double,
    showAiMask: Boolean
): Int {
    val normAz = ((azDeg % 360.0) + 360.0) % 360.0
    val clampedEl = elDeg.coerceIn(0.0, 89.9)
    val ab = HorizonProfile.azimuthToBin(normAz)
    val eb = (clampedEl / HorizonProfile.ELEV_STEP_DEG).toInt().coerceIn(0, HorizonProfile.ELEV_BINS - 1)
    val blocked = horizon.isCellBlocked(ab, eb)
    val kind = horizon.cellObstructionKind(ab, eb)

    // Base color: real stitched camera photo if captured, otherwise clean sky/obstruction matte
    var baseArgb = 0
    if (panorama != null) {
        val px = normAz.toInt().coerceIn(0, panorama.width - 1)
        val py = (panorama.height - 1 - clampedEl.toInt()).coerceIn(0, panorama.height - 1)
        baseArgb = panorama.pixels[py * panorama.width + px]
    }

    val hasPhoto = (baseArgb ushr 24) != 0
    if (!hasPhoto) {
        baseArgb = if (!blocked) {
            // Soft sky gradient from pale horizon to deep zenith blue
            val t = (clampedEl / 90.0).toFloat()
            val r = (140 * (1f - t) + 30 * t).toInt()
            val g = (195 * (1f - t) + 100 * t).toInt()
            val b = (240 * (1f - t) + 190 * t).toInt()
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        } else if (kind == ObstructionKind.TREE) {
            0xFF2D4F2E.toInt() // deep foliage green
        } else {
            0xFF253041.toInt() // matte dark slate wall/roof
        }
    }

    if (!showAiMask) return baseArgb

    val overlay = when {
        !blocked -> 0x3016A34A // subtle green sky tint
        kind == ObstructionKind.TREE -> 0x62F59E0B // amber tree tint
        else -> 0x62DC2626 // red wall/roof tint
    }
    return alphaBlend(baseArgb, overlay)
}

private fun renderPolarDomeBitmap(
    panorama: SkyDomePanorama?,
    horizon: HorizonProfile,
    showAiMask: Boolean,
    sizePx: Int
): Bitmap {
    val pixels = IntArray(sizePx * sizePx)
    val half = sizePx / 2.0
    for (y in 0 until sizePx) {
        val dy = (y + 0.5 - half) / half
        val rowOff = y * sizePx
        for (x in 0 until sizePx) {
            val dx = (x + 0.5 - half) / half
            val r = sqrt(dx * dx + dy * dy)
            if (r > 1.0) {
                pixels[rowOff + x] = 0x00000000
                continue
            }
            val elDeg = (1.0 - r) * 90.0
            // Sky-looking-up polar convention: N = top (dy < 0), E = left (dx < 0)
            val azDeg = (Math.toDegrees(atan2(-dx, -dy)) + 360.0) % 360.0
            pixels[rowOff + x] = sampleDomePixelArgb(panorama, horizon, azDeg, elDeg, showAiMask)
        }
    }
    return Bitmap.createBitmap(pixels, sizePx, sizePx, Bitmap.Config.ARGB_8888)
}

private fun renderEquirectangularBitmap(
    panorama: SkyDomePanorama?,
    horizon: HorizonProfile,
    showAiMask: Boolean
): Bitmap {
    val w = SkyDomePanorama.WIDTH
    val h = SkyDomePanorama.HEIGHT
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
        val elDeg = (h - 1 - y).toDouble() + 0.5
        val rowOff = y * w
        for (x in 0 until w) {
            val azDeg = x.toDouble() + 0.5
            pixels[rowOff + x] = sampleDomePixelArgb(panorama, horizon, azDeg, elDeg, showAiMask)
        }
    }
    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
}

private fun alphaBlend(baseOpaque: Int, overlayArgb: Int): Int {
    val a = ((overlayArgb ushr 24) and 0xFF) / 255f
    val inv = 1f - a
    val r = (((baseOpaque shr 16) and 0xFF) * inv + ((overlayArgb shr 16) and 0xFF) * a).toInt().coerceIn(0, 255)
    val g = (((baseOpaque shr 8) and 0xFF) * inv + ((overlayArgb shr 8) and 0xFF) * a).toInt().coerceIn(0, 255)
    val b = ((baseOpaque and 0xFF) * inv + (overlayArgb and 0xFF) * a).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
