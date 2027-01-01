package com.ishansd.suncheck.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apartment
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Height
import androidx.compose.material.icons.rounded.Park
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.ishansd.suncheck.solar.CurrencyMode
import com.ishansd.suncheck.solar.GeoLocation
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.ObstructionKind
import com.ishansd.suncheck.solar.SolarAstronomy
import com.ishansd.suncheck.solar.SolarPotentialEngine
import com.ishansd.suncheck.solar.SolarReport
import com.ishansd.suncheck.solar.SunAngle
import com.ishansd.suncheck.ui.theme.LeafGreen
import com.ishansd.suncheck.ui.theme.ShadeRed
import com.ishansd.suncheck.ui.theme.SkyBlue
import com.ishansd.suncheck.ui.theme.SunAmber
import com.ishansd.suncheck.ui.theme.SunAmberDark
import com.ishansd.suncheck.ui.theme.SunCheckTheme
import com.ishansd.suncheck.ui.theme.SunGold
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ResultScreen(
    state: SunCheckUiState,
    onStandRaiseChange: (Float) -> Unit,
    onObstacleDistanceChange: (Float) -> Unit,
    onSystemSizeChange: (Double) -> Unit,
    onCurrencyChange: (CurrencyMode) -> Unit,
    onOpenPanorama: () -> Unit,
    onScanAgain: () -> Unit,
    onBackHome: () -> Unit
) {
    val report = state.report ?: return
    val context = LocalContext.current

    val scoreColor = when {
        report.solarScore >= 85 -> LeafGreen
        report.solarScore >= 70 -> SunAmberDark
        report.solarScore >= 50 -> Color(0xFFEA580C)
        else -> ShadeRed
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF8FAFC))
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBackHome) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Home")
                }
                Column {
                    Text(
                        text = if (state.isDemoScan) "Sample Terrace Result" else "Your Terrace Solar Score",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = state.effectiveLocation.label,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // 1. Hero Score Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier.size(152.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val stroke = 14.dp.toPx()
                        val pad = stroke / 2f
                        val arcSize = Size(size.width - stroke, size.height - stroke)
                        drawArc(
                            color = Color(0xFFE2E8F0),
                            startAngle = 140f,
                            sweepAngle = 260f,
                            useCenter = false,
                            topLeft = Offset(pad, pad),
                            size = arcSize,
                            style = Stroke(width = stroke, cap = StrokeCap.Round)
                        )
                        drawArc(
                            color = scoreColor,
                            startAngle = 140f,
                            sweepAngle = 260f * (report.solarScore / 100f),
                            useCenter = false,
                            topLeft = Offset(pad, pad),
                            size = arcSize,
                            style = Stroke(width = stroke, cap = StrokeCap.Round)
                        )
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "${report.solarScore}",
                            style = MaterialTheme.typography.displayMedium,
                            fontWeight = FontWeight.ExtraBold,
                            color = scoreColor
                        )
                        Text(
                            text = "out of 100",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Text(
                    text = report.verdict.title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = report.verdict.subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Quick Plain-English Summary Chips
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    MiniStatChip("Summer Sun", "${report.summerSunPercent}%", SunAmberDark)
                    MiniStatChip("Winter Sun", "${report.winterSunPercent}%", SkyBlue)
                    MiniStatChip("Open Sky", "${report.skyViewFactorPercent}%", LeafGreen)
                }

                if (!state.isDemoScan && state.solarArcCoverage < 0.85f) {
                    val covPct = (state.solarArcCoverage * 100f).roundToInt()
                    val arcLabel = if (state.effectiveLocation.latitudeDeg >= 0.0) {
                        "East–South–West"
                    } else {
                        "East–North–West"
                    }
                    Surface(
                        color = Color(0xFFFEF3C7),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Partial scan ($covPct% of $arcLabel path). Rescan the full sun arc for best accuracy.",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF92400E),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }
        }

        // 2. #1 Shadow Culprit Callout Card
        val culprit = report.primaryCulprit
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (culprit != null) Color(0xFFFFF7ED) else Color(0xFFF0FDF4)
            ),
            shape = RoundedCornerShape(18.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = when (culprit?.obstructionKind) {
                        ObstructionKind.TREE -> Icons.Rounded.Park
                        ObstructionKind.BUILDING -> Icons.Rounded.Apartment
                        ObstructionKind.NONE -> Icons.Rounded.Park
                        null -> Icons.Rounded.CheckCircle
                    },
                    contentDescription = null,
                    tint = if (culprit != null) Color(0xFFEA580C) else LeafGreen,
                    modifier = Modifier.size(28.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (culprit != null) {
                            val kindTitle = when (culprit.obstructionKind) {
                                ObstructionKind.TREE -> "Tree"
                                ObstructionKind.BUILDING -> "Building / Wall"
                                ObstructionKind.NONE -> "Obstruction"
                            }
                            "Biggest Shadow: ${culprit.directionLabel} $kindTitle (${culprit.shortCode})"
                        } else {
                            "No Major Tree or Wall Shadows!"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (culprit != null) {
                            val advice = when (culprit.obstructionKind) {
                                ObstructionKind.TREE -> " Trimming this tree or raising the panel stand can recover most of it."
                                ObstructionKind.BUILDING -> " Try raising the panel stand or shifting panels away from this wall."
                                ObstructionKind.NONE -> ""
                            }
                            "Blocks about ${culprit.percentAnnualLoss}% of your yearly solar power (reaches ~${culprit.peakElevationDeg}° high — worst in ${culprit.worstMonthsLabel}, around ${culprit.timeWindowLabel}).$advice"
                        } else {
                            "Your sky view is ${report.skyViewFactorPercent}% open. You don't need to trim anything or build a tall frame."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF334155)
                    )
                }
            }
        }

        // 3. Interactive "What If I Raise the Panel Stand?" Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Height, contentDescription = null, tint = SkyBlue)
                        Text(
                            text = "What if you raise the stand?",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    val base = state.baselineScore ?: report.solarScore
                    val gain = report.solarScore - base
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (gain > 0) Color(0xFFDCFCE7) else Color(0xFFF1F5F9)
                    ) {
                        Text(
                            text = if (gain > 0) "+$gain pts" else "+${"%.1f".format(state.standRaiseMeters)} m",
                            color = if (gain > 0) LeafGreen else Color(0xFF475569),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                Text(
                    text = "Panel frame height above scan spot: +${"%.1f".format(state.standRaiseMeters)} meters",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = state.standRaiseMeters,
                    onValueChange = onStandRaiseChange,
                    valueRange = 0f..3.0f,
                    steps = 5,
                    colors = SliderDefaults.colors(thumbColor = SkyBlue, activeTrackColor = SkyBlue)
                )

                Text(
                    text = "How far away is the main tree or wall?",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(4f to "Close (4m)", 8f to "Tree (8m)", 18f to "Far (18m)").forEach { (dist, lbl) ->
                        FilterChip(
                            selected = state.obstacleDistanceMeters == dist,
                            onClick = { onObstacleDistanceChange(dist) },
                            label = { Text(lbl, style = MaterialTheme.typography.labelMedium) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // 4. Yearly Output & Money Saved Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Bolt, contentDescription = null, tint = SunAmberDark)
                        Text(
                            text = "Estimated Yearly Power",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CurrencyMode.entries.forEach { mode ->
                            FilterChip(
                                selected = state.currency == mode,
                                onClick = { onCurrencyChange(mode) },
                                label = { Text(mode.symbol, fontWeight = FontWeight.Bold) }
                            )
                        }
                    }
                }

                // kW Size Selector
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(1.0, 3.0, 5.0, 10.0).forEach { kw ->
                        FilterChip(
                            selected = state.systemSizeKw == kw,
                            onClick = { onSystemSizeChange(kw) },
                            label = { Text("${kw.toInt()} kW") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                val intFmt = NumberFormat.getIntegerInstance(
                    if (report.currency == CurrencyMode.INR) Locale.forLanguageTag("en-IN") else Locale.US
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFFFFFBEB), RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "${intFmt.format(report.annualKwh.roundToInt())} units / year",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF0F172A)
                        )
                        Text(
                            text = "Unshaded max: ${intFmt.format(report.unshadedAnnualKwh.roundToInt())} kWh/yr",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF64748B)
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "${report.currency.symbol}${intFmt.format(report.annualSavings.roundToInt())}/yr",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.ExtraBold,
                            color = LeafGreen
                        )
                        Text(
                            text = "@ ${report.currency.symbol}${report.currency.defaultTariffPerKwh}/unit",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF64748B)
                        )
                    }
                }

                Text(
                    text = "Includes typical cloud/monsoon, heat, dust & inverter losses.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // 5. Visual Sky Horizon Silhouette vs Sun Arcs Chart
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.WbSunny, contentDescription = null, tint = SunAmber)
                    Text(
                        text = "Your Trees & Walls vs. Sun Path",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "Anywhere the dark tree/wall silhouette climbs above the orange Winter line is shade.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HorizonVsSunChart(
                    report = report,
                    latitudeDeg = state.effectiveLocation.latitudeDeg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(185.dp)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    listOf("5 AM", "8 AM", "12 PM", "4 PM", "7 PM").forEach {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LegendDot(SunGold, "Summer")
                    LegendDot(Color(0xFFEA580C), "Winter")
                    LegendDot(Color(0xFFB45309), "Trees")
                    LegendDot(Color(0xFF1E293B), "Walls/Roofs")
                }

                OutlinedButton(
                    onClick = onOpenPanorama,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Rounded.Public, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (state.panorama?.hasCapturedPixels == true) {
                            "View Stitched 360° Sky Dome Panorama"
                        } else {
                            "View 360° Sky Dome Visualization"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // 6. 12-Month Sun Access Bars
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            shape = RoundedCornerShape(18.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Month-by-Month Sun Access",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(110.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    report.monthlyStats.forEach { m ->
                        val barColor = when {
                            m.sunAccessPercent >= 85 -> LeafGreen
                            m.sunAccessPercent >= 65 -> SunAmber
                            else -> Color(0xFFEA580C)
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom
                        ) {
                            Text(
                                text = "${m.sunAccessPercent}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF475569)
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.72f)
                                    .height((72f * (m.sunAccessPercent / 100f)).coerceAtLeast(4f).dp)
                                    .background(barColor, RoundedCornerShape(topStart = 5.dp, topEnd = 5.dp))
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = m.monthShort.take(1),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }

        // 7. Bottom Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(
                        ClipData.newPlainText("PVGIS Horizon", report.effectiveHorizon.toPvgisHorizonText())
                    )
                    Toast.makeText(context, "Copied PVGIS horizon table!", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Copy PVGIS", fontWeight = FontWeight.SemiBold)
            }

            Button(
                onClick = onScanAgain,
                modifier = Modifier
                    .weight(1.2f)
                    .height(52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = SunAmberDark)
            ) {
                Icon(Icons.Rounded.CameraAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Scan New Spot", fontWeight = FontWeight.Bold)
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun MiniStatChip(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = color
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .background(color, RoundedCornerShape(3.dp))
        )
        Text(text = label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun HorizonVsSunChart(
    report: SolarReport,
    latitudeDeg: Double,
    modifier: Modifier = Modifier
) {
    val summerWithHours = androidx.compose.runtime.remember(latitudeDeg) {
        val doy = SolarAstronomy.summerSolsticeDoy(latitudeDeg)
        SolarAstronomy.daySunArcWithHours(latitudeDeg, doy, stepMinutes = 15)
    }
    val winterWithHours = androidx.compose.runtime.remember(latitudeDeg) {
        val doy = SolarAstronomy.winterSolsticeDoy(latitudeDeg)
        SolarAstronomy.daySunArcWithHours(latitudeDeg, doy, stepMinutes = 15)
    }
    val timeCols = 56 // 15-minute columns across 5:00 AM .. 7:00 PM (14 hours)
    val startHour = 5.0
    val endHour = 19.0
    val spanHours = endHour - startHour
    val timeColSuns = androidx.compose.runtime.remember(latitudeDeg) {
        val monthMidDoy = intArrayOf(15, 46, 74, 105, 135, 166, 196, 227, 258, 288, 319, 349)
        Array(timeCols) { c ->
            val hour = startHour + ((c + 0.5) / timeCols.toDouble()) * spanHours
            Array(12) { m -> SolarAstronomy.sunPositionSolarTime(latitudeDeg, monthMidDoy[m], hour) }
        }
    }

    Canvas(
        modifier = modifier
            .background(Color(0xFFE0F2FE), RoundedCornerShape(12.dp))
    ) {
        val w = size.width
        val h = size.height

        fun hourToX(hour: Double): Float? {
            if (hour < startHour || hour > endHour) return null
            return (((hour - startHour) / spanHours) * w).toFloat()
        }

        fun elToY(elDeg: Double): Float = (h * (1.0 - (elDeg.coerceIn(0.0, 90.0) / 90.0))).toFloat()

        // Horizontal elevation gridlines at 30° and 60°
        listOf(30.0, 60.0).forEach { el ->
            val y = elToY(el)
            drawLine(
                color = Color(0xFF93C5FD).copy(alpha = 0.6f),
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1.dp.toPx()
            )
        }

        // Draw 2D Sky Dome obstructions mapped to exact Time of Day (5 AM..7 PM) x Elevation (0°..90°).
        // Bounded to the sun's actual annual elevation envelope at each hour (plus ground below winter arc),
        // and aggregates all months passing through a tropical double-valued (hour, el) cell so opposite
        // North/South summer/autumn visits never cause false 160° azimuth jumps.
        val elBins = HorizonProfile.ELEV_BINS
        val cellW = w / timeCols.toFloat()
        val cellH = h / elBins.toFloat()

        for (c in 0 until timeCols) {
            val monthSuns = timeColSuns[c]
            var minDayEl = 90.0
            var maxDayEl = -1.0
            for (sun in monthSuns) {
                if (sun.elevationDeg > 0.0) {
                    if (sun.elevationDeg < minDayEl) minDayEl = sun.elevationDeg
                    if (sun.elevationDeg > maxDayEl) maxDayEl = sun.elevationDeg
                }
            }
            if (maxDayEl <= 0.0) continue

            val x0 = c * cellW
            for (eb in 0 until elBins) {
                val elMid = (eb + 0.5) * HorizonProfile.ELEV_STEP_DEG
                // Do not extrapolate obstructions far above the highest annual sun height at this hour
                if (elMid > maxDayEl + 10.0) continue

                var matchedMonths = 0
                var blockedMonths = 0
                var treeBlocked = 0
                var bldgBlocked = 0

                if (elMid >= minDayEl - 5.0) {
                    // Check every month whose sun at this hour passes within ±7.5° of elMid
                    for (sun in monthSuns) {
                        if (sun.elevationDeg > 0.0 && kotlin.math.abs(sun.elevationDeg - elMid) <= 7.5) {
                            matchedMonths++
                            val ab = HorizonProfile.azimuthToBin(sun.azimuthDeg)
                            if (report.effectiveHorizon.isCellBlocked(ab, eb)) {
                                blockedMonths++
                                if (report.effectiveHorizon.cellObstructionKind(ab, eb) == ObstructionKind.TREE) {
                                    treeBlocked++
                                } else {
                                    bldgBlocked++
                                }
                            }
                        }
                    }
                }

                // Below the lowest seasonal curve (down to 0° horizon) or if no month within ±7.5°,
                // use the single month closest in elevation to keep ground-rising walls continuous
                if (matchedMonths == 0) {
                    var bestSun = monthSuns[2]
                    var bestDiff = Double.MAX_VALUE
                    for (sun in monthSuns) {
                        if (sun.elevationDeg <= 0.0) continue
                        val diff = kotlin.math.abs(sun.elevationDeg - elMid)
                        if (diff < bestDiff) {
                            bestDiff = diff
                            bestSun = sun
                        }
                    }
                    val ab = HorizonProfile.azimuthToBin(bestSun.azimuthDeg)
                    if (report.effectiveHorizon.isCellBlocked(ab, eb)) {
                        matchedMonths = 1
                        blockedMonths = 1
                        if (report.effectiveHorizon.cellObstructionKind(ab, eb) == ObstructionKind.TREE) {
                            treeBlocked = 1
                        } else {
                            bldgBlocked = 1
                        }
                    }
                }

                if (blockedMonths == 0) continue

                // Scale opacity slightly if only part of the year is blocked in a tropical double-valued cell
                val blockFrac = (blockedMonths.toFloat() / matchedMonths.coerceAtLeast(1)).coerceIn(0.45f, 1f)
                val yTop = h - (eb + 1) * cellH
                val fillColor = if (treeBlocked > bldgBlocked) {
                    Color(0xFFB45309).copy(alpha = 0.82f * blockFrac)
                } else {
                    Color(0xFF1E293B).copy(alpha = 0.84f * blockFrac)
                }
                drawRect(
                    color = fillColor,
                    topLeft = Offset(x0, yTop),
                    size = Size(cellW + 0.8f, cellH + 0.8f)
                )
            }
        }

        // Draw Summer & Winter Sun Arcs by exact Time of Day (cleanly skipped outside 5 AM..7 PM)
        fun drawSunCurve(arc: List<Pair<Double, SunAngle>>, color: Color, dashed: Boolean) {
            val path = Path()
            var started = false
            for ((hr, pt) in arc) {
                val x = hourToX(hr)
                if (x == null) {
                    started = false
                    continue
                }
                val y = elToY(pt.elevationDeg)
                if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                }
            }
            if (started) {
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(
                        width = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                        pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null
                    )
                )
            }
        }

        drawSunCurve(summerWithHours, SunGold, dashed = false)
        drawSunCurve(winterWithHours, Color(0xFFEA580C), dashed = true)
    }
}

@Preview(showBackground = true)
@Composable
private fun ResultScreenPreview() {
    SunCheckTheme {
        val demoHorizon = HorizonProfile.demoTerraceWithTrees()
        val report = SolarPotentialEngine.evaluate(demoHorizon, GeoLocation.BENGALURU)
        ResultScreen(
            state = SunCheckUiState(
                screen = AppScreen.RESULT,
                location = GeoLocation.BENGALURU,
                horizon = demoHorizon,
                isDemoScan = true,
                report = report,
                baselineScore = report.solarScore
            ),
            onStandRaiseChange = {},
            onObstacleDistanceChange = {},
            onSystemSizeChange = {},
            onCurrencyChange = {},
            onOpenPanorama = {},
            onScanAgain = {},
            onBackHome = {}
        )
    }
}
