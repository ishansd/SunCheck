package com.ishansd.suncheck.ui

import androidx.camera.core.ImageProxy
import androidx.lifecycle.ViewModel
import com.ishansd.suncheck.solar.CurrencyMode
import com.ishansd.suncheck.solar.GeoLocation
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.SolarAstronomy
import com.ishansd.suncheck.solar.SolarPotentialEngine
import com.ishansd.suncheck.solar.SolarReport
import com.ishansd.suncheck.vision.CameraFov
import com.ishansd.suncheck.vision.CameraPose
import com.ishansd.suncheck.vision.SkyHorizonEngine
import com.ishansd.suncheck.vision.SkyOverlayFrame
import com.ishansd.suncheck.vision.SkySignature
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class AppScreen {
    HOME,
    SCANNER,
    RESULT
}

data class SunCheckUiState(
    val screen: AppScreen = AppScreen.HOME,
    val location: GeoLocation = GeoLocation.BENGALURU,
    val pose: CameraPose = CameraPose(),
    val fov: CameraFov = CameraFov(),
    val azimuthOffsetDeg: Float = 0f,
    val sunLocked: Boolean = false,
    val skySignature: SkySignature? = null,
    val skySensitivity: Float = 1.0f,
    val overlayFrame: SkyOverlayFrame? = null,
    val horizon: HorizonProfile = HorizonProfile.empty(),
    val isDemoScan: Boolean = false,
    // Interactive What-If controls on Result screen
    val standRaiseMeters: Float = 0f,
    val obstacleDistanceMeters: Float = 8f,
    val systemSizeKw: Double = 3.0,
    val currency: CurrencyMode = CurrencyMode.INR,
    val report: SolarReport? = null,
    val baselineScore: Int? = null
) {
    val effectiveAzimuthDeg: Float
        get() = ((pose.azimuthDeg + azimuthOffsetDeg) % 360f + 360f) % 360f

    val solarArcCoverage: Float
        get() = horizon.solarArcCoverageFraction(location.latitudeDeg)
}

class SunCheckViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(SunCheckUiState())
    val uiState: StateFlow<SunCheckUiState> = _uiState.asStateFlow()

    private val pendingManualSkyCapture = AtomicBoolean(false)
    private val latestYuvRef = AtomicReference<Triple<FloatArray, FloatArray, FloatArray>?>(null)
    private var lastFrameAnalyzeMs: Long = 0L
    private var upwardSteadyFrames: Int = 0

    fun onLocationUpdated(location: GeoLocation) {
        _uiState.update { state ->
            val updated = state.copy(location = location)
            if (updated.screen == AppScreen.RESULT) recomputeReport(updated) else updated
        }
    }

    fun selectPresetLocation(preset: GeoLocation) {
        _uiState.update { state ->
            val updated = state.copy(location = preset)
            if (updated.screen == AppScreen.RESULT) recomputeReport(updated) else updated
        }
    }

    fun onCameraFovDetected(fov: CameraFov) {
        _uiState.update { it.copy(fov = fov) }
    }

    fun onPoseUpdated(pose: CameraPose) {
        _uiState.update { it.copy(pose = pose) }
    }

    fun startLiveScan() {
        upwardSteadyFrames = 0
        pendingManualSkyCapture.set(false)
        _uiState.update {
            it.copy(
                screen = AppScreen.SCANNER,
                skySignature = null,
                overlayFrame = null,
                horizon = HorizonProfile.empty(),
                isDemoScan = false,
                standRaiseMeters = 0f,
                baselineScore = null
            )
        }
    }

    fun resetScanHorizon() {
        upwardSteadyFrames = 0
        _uiState.update {
            it.copy(
                skySignature = null,
                overlayFrame = null,
                horizon = HorizonProfile.empty()
            )
        }
    }

    fun requestManualSkyCalibration() {
        val cached = latestYuvRef.get()
        if (cached != null) {
            val sig = SkyHorizonEngine.calibrateSkySignature(cached.first, cached.second, cached.third)
            _uiState.update { it.copy(skySignature = sig) }
        } else {
            pendingManualSkyCapture.set(true)
        }
    }

    fun updateSkySensitivity(value: Float) {
        _uiState.update { it.copy(skySensitivity = value.coerceIn(0.45f, 1.75f)) }
    }

    /**
     * Optical True-North calibration: when user aims crosshair at the real sun and taps,
     * computes exact solar azimuth from GPS + UTC clock and removes RCC rebar magnetic offset.
     * Returns true if locked, false if the sun is currently below the horizon.
     */
    fun calibrateCompassOnSun(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val state = _uiState.value
        val sun = SolarAstronomy.sunPositionAtUtc(
            state.location.latitudeDeg,
            state.location.longitudeDeg,
            nowMillis
        )
        if (sun.elevationDeg < 2.0) return false
        val offset = ((sun.azimuthDeg.toFloat() - state.pose.azimuthDeg) % 360f + 360f) % 360f
        _uiState.update {
            it.copy(
                azimuthOffsetDeg = offset,
                sunLocked = true,
                // Clear pre-calibration bins so the sweep starts with exact True North
                horizon = HorizonProfile.empty()
            )
        }
        return true
    }

    /**
     * Processes a CameraX ImageProxy at ~12-15 Hz on the background analyzer thread.
     */
    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastFrameAnalyzeMs < 75L) return
        lastFrameAnalyzeMs = now

        val state = _uiState.value
        if (state.screen != AppScreen.SCANNER) return

        val yuv = SkyHorizonEngine.downsampleImageProxyToUprightYuv(imageProxy)
        latestYuvRef.set(yuv)

        // Step 1: Calibrate sky signature automatically when tilted up toward open sky (>= 42°)
        // or immediately when user taps "Lock Sky Now".
        var sky = state.skySignature
        if (sky == null) {
            if (pendingManualSkyCapture.getAndSet(false)) {
                sky = SkyHorizonEngine.calibrateSkySignature(yuv.first, yuv.second, yuv.third)
            } else if (state.pose.hasSensor && state.pose.pitchDeg >= 42f) {
                upwardSteadyFrames++
                if (upwardSteadyFrames >= 5) {
                    sky = SkyHorizonEngine.calibrateSkySignature(yuv.first, yuv.second, yuv.third)
                }
            } else {
                upwardSteadyFrames = 0
            }
            if (sky != null) {
                _uiState.update { it.copy(skySignature = sky) }
            }
            return
        }

        // Step 2: Segment sky vs trees/obstructions & fuse into 360° horizon
        val overlay = SkyHorizonEngine.extractHorizonLine(
            yGrid = yuv.first,
            uGrid = yuv.second,
            vGrid = yuv.third,
            sky = sky,
            sensitivity = state.skySensitivity
        )

        val updatedHorizon = if (state.pose.hasSensor) {
            SkyHorizonEngine.fuseHorizonIntoProfile(
                current = state.horizon,
                overlay = overlay,
                pose = state.pose,
                fov = state.fov,
                azimuthOffsetDeg = state.azimuthOffsetDeg
            )
        } else {
            state.horizon
        }

        _uiState.update {
            it.copy(
                overlayFrame = overlay,
                horizon = updatedHorizon
            )
        }
    }

    fun finishScanAndShowResults() {
        _uiState.update { state ->
            val baseReport = SolarPotentialEngine.evaluate(
                horizon = state.horizon,
                location = state.location,
                systemSizeKw = state.systemSizeKw,
                currency = state.currency,
                standRaiseMeters = 0.0,
                obstacleDistanceMeters = state.obstacleDistanceMeters.toDouble()
            )
            state.copy(
                screen = AppScreen.RESULT,
                standRaiseMeters = 0f,
                report = baseReport,
                baselineScore = baseReport.solarScore
            )
        }
    }

    fun launchDemoTerrace() {
        val demoHorizon = HorizonProfile.demoTerraceWithTrees()
        _uiState.update { state ->
            val baseReport = SolarPotentialEngine.evaluate(
                horizon = demoHorizon,
                location = state.location,
                systemSizeKw = state.systemSizeKw,
                currency = state.currency,
                standRaiseMeters = 0.0,
                obstacleDistanceMeters = 8.0
            )
            state.copy(
                screen = AppScreen.RESULT,
                horizon = demoHorizon,
                isDemoScan = true,
                standRaiseMeters = 0f,
                obstacleDistanceMeters = 8f,
                report = baseReport,
                baselineScore = baseReport.solarScore
            )
        }
    }

    fun updateStandRaise(meters: Float) {
        _uiState.update { state ->
            recomputeReport(state.copy(standRaiseMeters = meters.coerceIn(0f, 3f)))
        }
    }

    fun updateObstacleDistance(meters: Float) {
        _uiState.update { state ->
            recomputeReport(state.copy(obstacleDistanceMeters = meters.coerceIn(3f, 30f)))
        }
    }

    fun updateSystemSize(kw: Double) {
        _uiState.update { state ->
            recomputeReport(state.copy(systemSizeKw = kw))
        }
    }

    fun updateCurrency(currency: CurrencyMode) {
        _uiState.update { state ->
            recomputeReport(state.copy(currency = currency))
        }
    }

    fun goHome() {
        _uiState.update { it.copy(screen = AppScreen.HOME) }
    }

    private fun recomputeReport(state: SunCheckUiState): SunCheckUiState {
        val report = SolarPotentialEngine.evaluate(
            horizon = state.horizon,
            location = state.location,
            systemSizeKw = state.systemSizeKw,
            currency = state.currency,
            standRaiseMeters = state.standRaiseMeters.toDouble(),
            obstacleDistanceMeters = state.obstacleDistanceMeters.toDouble()
        )
        return state.copy(report = report)
    }
}
