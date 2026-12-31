package com.ishansd.suncheck.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.Park
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.ishansd.suncheck.solar.GeoLocation
import com.ishansd.suncheck.ui.theme.LeafGreen
import com.ishansd.suncheck.ui.theme.SkyBlue
import com.ishansd.suncheck.ui.theme.SunAmber
import com.ishansd.suncheck.ui.theme.SunAmberDark
import com.ishansd.suncheck.ui.theme.SunCheckTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    location: GeoLocation,
    onStartScan: () -> Unit,
    onTryDemo: () -> Unit,
    onSelectPreset: (GeoLocation) -> Unit
) {
    var showCityPicker by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFFFFFBEB),
                        MaterialTheme.colorScheme.background
                    )
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // Brand Header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(SunAmber),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.WbSunny,
                    contentDescription = "SunCheck",
                    tint = Color.White,
                    modifier = Modifier.size(30.dp)
                )
            }
            Column {
                Text(
                    text = "SunCheck",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "10-Second Terrace Solar Checker",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Plain-English Value Card
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
            shape = RoundedCornerShape(20.dp)
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Will trees or walls block your solar panels?",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Stand on your terrace, point your phone at the sky, and turn slowly in a circle. SunCheck sees your exact trees, parapet walls, and water tanks — and gives you a simple 0–100 Solar Score.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // GPS Pill + Optional City Picker
        Surface(
            onClick = { showCityPicker = !showCityPicker },
            shape = RoundedCornerShape(14.dp),
            color = if (location.isLiveGps) Color(0xFFDCFCE7) else Color(0xFFE0F2FE)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LocationOn,
                        contentDescription = null,
                        tint = if (location.isLiveGps) LeafGreen else SkyBlue,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = if (location.isLiveGps) "Live GPS Locked" else "Location (Tap to change)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = location.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Text(
                    text = if (showCityPicker) "Hide" else "Change",
                    style = MaterialTheme.typography.labelMedium,
                    color = SkyBlue,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        if (showCityPicker) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                GeoLocation.PRESETS.forEach { preset ->
                    FilterChip(
                        selected = location.label == preset.label,
                        onClick = {
                            onSelectPreset(preset)
                            showCityPicker = false
                        },
                        label = { Text(preset.label) }
                    )
                }
            }
        }

        // Dead-Simple 3-Step Visual Guide
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "How it works",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            StepRow(
                stepNumber = "1",
                icon = Icons.Rounded.WbSunny,
                tint = SunAmberDark,
                title = "Aim straight up at the sky (1 sec)",
                subtitle = "Learns today's sky color — works on sunny or cloudy days."
            )
            StepRow(
                stepNumber = "2",
                icon = Icons.Rounded.Explore,
                tint = SkyBlue,
                title = "Turn slowly around your terrace",
                subtitle = "Green = clear sky, Red = trees, walls & water tanks."
            )
            StepRow(
                stepNumber = "3",
                icon = Icons.Rounded.CheckCircle,
                tint = LeafGreen,
                title = "Get your Solar Score & savings",
                subtitle = "See which tree blocks winter sun + test raising the panel stand."
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Primary CTA
        Button(
            onClick = onStartScan,
            modifier = Modifier
                .fillMaxWidth()
                .height(58.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = SunAmberDark)
        ) {
            Icon(Icons.Rounded.CameraAlt, contentDescription = null)
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "Start Terrace Scan",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        }

        // Secondary Indoor Preview CTA
        OutlinedButton(
            onClick = onTryDemo,
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Icon(Icons.Rounded.Park, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Try Sample Terrace (No Camera)",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun StepRow(
    stepNumber: String,
    icon: ImageVector,
    tint: Color,
    title: String,
    subtitle: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = "Step $stepNumber",
                tint = tint,
                modifier = Modifier.size(20.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "$stepNumber. $title",
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun HomeScreenPreview() {
    SunCheckTheme {
        HomeScreen(
            location = GeoLocation.BENGALURU,
            onStartScan = {},
            onTryDemo = {},
            onSelectPreset = {}
        )
    }
}
