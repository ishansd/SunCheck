package com.ishansd.suncheck

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ishansd.suncheck.location.LocationState
import com.ishansd.suncheck.location.LocationTracker
import com.ishansd.suncheck.ui.AppScreen
import com.ishansd.suncheck.ui.HomeScreen
import com.ishansd.suncheck.ui.PanoramaScreen
import com.ishansd.suncheck.ui.ResultScreen
import com.ishansd.suncheck.ui.ScannerScreen
import com.ishansd.suncheck.ui.SunCheckViewModel
import com.ishansd.suncheck.ui.theme.SunCheckTheme
import com.ishansd.suncheck.vision.OrientationTracker

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SunCheckTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    SunCheckApp()
                }
            }
        }
    }
}

@Composable
fun SunCheckApp(vm: SunCheckViewModel = viewModel()) {
    val state by vm.uiState.collectAsState()
    val context = LocalContext.current
    val locationTracker = remember(context) { LocationTracker(context.applicationContext) }
    val orientationTracker = remember(context) { OrientationTracker(context.applicationContext) }

    var hasLocationPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val locOk = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (locOk) hasLocationPermission = true
    }

    val scanPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraOk = results[Manifest.permission.CAMERA] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        val locOk = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            hasLocationPermission
        if (locOk) hasLocationPermission = true

        if (cameraOk && locOk) {
            if (!vm.startLiveScan()) {
                Toast.makeText(
                    context,
                    "Waiting for live GPS fix — step near open sky so sun paths match your exact city.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else if (!cameraOk) {
            Toast.makeText(
                context,
                "Camera permission is needed to scan your terrace sky.",
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(
                context,
                "GPS location permission is required to calculate accurate sun paths for your city.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // Load on-device Apache-2.0 PP-MobileSeg-Base sky-segmentation model once in the background
    // and request GPS permission up front so device GPS locks automatically before scanning.
    LaunchedEffect(Unit) {
        vm.initAiSegmenter(context.applicationContext)
        if (!hasLocationPermission) {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    // Stream explicit GPS state updates once permitted
    LaunchedEffect(hasLocationPermission) {
        if (hasLocationPermission) {
            locationTracker.locationUpdates().collect { locState ->
                vm.onLocationStateUpdated(locState)
            }
        } else {
            vm.onLocationStateUpdated(LocationState.PermissionRequired)
        }
    }

    // Stream orientation & query real camera FOV only while actively scanning
    LaunchedEffect(state.screen) {
        if (state.screen == AppScreen.SCANNER) {
            vm.onCameraFovDetected(orientationTracker.queryBackCameraPortraitFov())
            orientationTracker.orientationUpdates { vm.uiState.value.location }.collect { pose ->
                vm.onPoseUpdated(pose)
            }
        }
    }

    val openLocationSettings = {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
        }
        Unit
    }

    when (state.screen) {
        AppScreen.HOME -> HomeScreen(
            location = state.location,
            locationState = state.locationState,
            hasLocationPermission = hasLocationPermission,
            onRequestLocationPermission = {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            },
            onOpenLocationSettings = openLocationSettings,
            onStartScan = {
                val cameraOk = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (!cameraOk || !hasLocationPermission) {
                    scanPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.CAMERA,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } else if (state.locationState is LocationState.ProvidersDisabled) {
                    openLocationSettings()
                } else if (!vm.startLiveScan()) {
                    Toast.makeText(
                        context,
                        "Still acquiring GPS fix — step near open sky for accurate sun paths.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            onTryDemo = vm::launchDemoTerrace
        )

        AppScreen.SCANNER -> ScannerScreen(
            state = state,
            onAnalyzeFrame = vm::analyzeCameraFrame,
            onRetryAiModel = { vm.initAiSegmenter(context.applicationContext, forceRetry = true) },
            onCalibrateOnSun = {
                val locked = vm.calibrateCompassOnSun()
                val msg = if (locked) {
                    "Compass locked to the Sun!"
                } else {
                    "Sun is below the horizon — point at the sun in daytime to calibrate."
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            },
            onReset = vm::resetScanHorizon,
            onFinish = vm::finishScanAndShowResults,
            onBack = vm::goHome
        )

        AppScreen.RESULT -> ResultScreen(
            state = state,
            onStandRaiseChange = vm::updateStandRaise,
            onObstacleDistanceChange = vm::updateObstacleDistance,
            onSystemSizeChange = vm::updateSystemSize,
            onCurrencyChange = vm::updateCurrency,
            onOpenPanorama = vm::openPanoramaViewer,
            onScanAgain = {
                val cameraOk = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (!cameraOk || !hasLocationPermission) {
                    scanPermissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.CAMERA,
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } else if (!vm.startLiveScan()) {
                    Toast.makeText(
                        context,
                        "Waiting for live GPS fix — step near open sky before scanning.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            },
            onBackHome = vm::goHome
        )

        AppScreen.PANORAMA -> PanoramaScreen(
            state = state,
            onBack = vm::closePanoramaViewer
        )
    }
}
