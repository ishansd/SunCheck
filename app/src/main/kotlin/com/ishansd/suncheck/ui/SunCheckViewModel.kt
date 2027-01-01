package com.ishansd.suncheck.ui

import android.content.Context
import androidx.camera.core.ImageProxy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
import com.ishansd.suncheck.vision.OnnxSkySegmenter
import com.ishansd.suncheck.vision.SkyDomePanorama
import com.ishansd.suncheck.vision.SkyDomePanoramaBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class AppScreen {
    HOME,
    SCANNER,
    RESULT,
    PANORAMA
}

data class SunCheckUiState(
    val screen: AppScreen = AppScreen.HOME,
    val location: GeoLocation? = null,
    val pose: CameraPose = CameraPose(),
    val fov: CameraFov = CameraFov(),
    val azimuthOffsetDeg: Float = 0f,
    val sunLocked: Boolean = false,
    val isAiModelReady: Boolean = false,
    val skySignature: SkySignature? = null,
    val skySensitivity: Float = 1.0f,
    val overlayFrame: SkyOverlayFrame? = null,
    val horizon: HorizonProfile = HorizonProfile.empty(),
    val panorama: SkyDomePanorama? = null,
    val isDemoScan: Boolean = false,
    // Interactive What-If controls on Result screen
    val standRaiseMeters: Float = 0f,
    val obstacleDistanceMeters: Float = 8f,
    val systemSizeKw: Double = 3.0,
    val currency: CurrencyMode = CurrencyMode.INR,
    val report: SolarReport? = null,
    val baselineScore: Int? = null
) {
    /**
     * Live GPS coordinates when locked; falls back to demo coordinates only while previewing
     * the sample terrace or briefly while waiting for the first GPS fix.
     */
    val effectiveLocation: GeoLocation
        get() = location ?: GeoLocation(
            latitudeDeg = 12.9716,
            longitudeDeg = 77.5946,
            label = if (isDemoScan) "Sample Terrace (12.97°N, 77.59°E)" else "Acquiring GPS…",
            isLiveGps = false
        )

    val effectiveAzimuthDeg: Float
        get() = ((pose.azimuthDeg + azimuthOffsetDeg) % 360f + 360f) % 360f

    val solarArcCoverage: Float
        get() = horizon.solarArcCoverageFraction(effectiveLocation.latitudeDeg)

    val upperDomeCoverage: Float
        get() = horizon.upperDomeCoverageFraction(effectiveLocation.latitudeDeg)
}

class SunCheckViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(SunCheckUiState())
    val uiState: StateFlow<SunCheckUiState> = _uiState.asStateFlow()

    private val pendingManualSkyCapture = AtomicBoolean(false)
    private val latestYuvRef = AtomicReference<Triple<FloatArray, FloatArray, FloatArray>?>(null)
    private val aiSegmenterRef = AtomicReference<OnnxSkySegmenter?>(null)
    private val aiInitStarted = AtomicBoolean(false)
    private val scanGeneration = AtomicLong(0L)
    private val panoramaBuilder = SkyDomePanoramaBuilder()
    private var lastFrameAnalyzeMs: Long = 0L
    private var upwardSteadyFrames: Int = 0

    fun initAiSegmenter(appContext: Context) {
        if (!aiInitStarted.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.Default) {
            val seg = OnnxSkySegmenter.createOrNull(appContext)
            if (seg != null) {
                aiSegmenterRef.set(seg)
                _uiState.update { it.copy(isAiModelReady = true) }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        aiSegmenterRef.getAndSet(null)?.close()
    }

    fun onLocationUpdated(location: GeoLocation) {
        _uiState.update { state ->
            val updated = state.copy(location = location)
            if (updated.screen == AppScreen.RESULT || updated.screen == AppScreen.PANORAMA) {
                recomputeReport(updated)
            } else {
                updated
            }
        }
    }

    fun onCameraFovDetected(fov: CameraFov) {
        _uiState.update { it.copy(fov = fov) }
    }

    fun onPoseUpdated(pose: CameraPose) {
        _uiState.update { it.copy(pose = pose) }
    }

    fun startLiveScan() {
        scanGeneration.incrementAndGet()
        upwardSteadyFrames = 0
        pendingManualSkyCapture.set(false)
        panoramaBuilder.reset()
        _uiState.update {
            it.copy(
                screen = AppScreen.SCANNER,
                skySignature = null,
                overlayFrame = null,
                horizon = HorizonProfile.empty(),
                panorama = null,
                isDemoScan = false,
                standRaiseMeters = 0f,
                baselineScore = null
            )
        }
    }

    fun resetScanHorizon() {
        scanGeneration.incrementAndGet()
        upwardSteadyFrames = 0
        panoramaBuilder.reset()
        _uiState.update {
            it.copy(
                skySignature = null,
                overlayFrame = null,
                horizon = HorizonProfile.empty(),
                panorama = null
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
        val loc = state.effectiveLocation
        val sun = SolarAstronomy.sunPositionAtUtc(
            loc.latitudeDeg,
            loc.longitudeDeg,
            nowMillis
        )
        if (sun.elevationDeg < 2.0) return false
        scanGeneration.incrementAndGet()
        val offset = ((sun.azimuthDeg.toFloat() - state.pose.azimuthDeg) % 360f + 360f) % 360f
        panoramaBuilder.reset()
        _uiState.update {
            it.copy(
                azimuthOffsetDeg = offset,
                sunLocked = true,
                // Clear pre-calibration bins so the sweep starts with exact True North
                horizon = HorizonProfile.empty(),
                panorama = null
            )
        }
        return true
    }

    /**
     * Processes a CameraX ImageProxy on the background analyzer thread.
     * Uses on-device Apache-2.0 PP-MobileSeg-Base ADE20K (ONNX Runtime) when available
     * (zero calibration, 150-class Sky/Tree/Building mask); gracefully falls back to
     * v1.0 zenith-calibrated YUV heuristic if model is unavailable.
     */
    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val gen = scanGeneration.get()
        val state = _uiState.value
        if (state.screen != AppScreen.SCANNER) return

        val now = System.currentTimeMillis()
        val aiSeg = aiSegmenterRef.get()
        val throttleMs = if (aiSeg != null) 110L else 75L
        if (now - lastFrameAnalyzeMs < throttleMs) return
        lastFrameAnalyzeMs = now

        val overlay: SkyOverlayFrame = if (aiSeg != null) {
            val loc = state.effectiveLocation
            val currentSun = SolarAstronomy.sunPositionAtUtc(
                loc.latitudeDeg,
                loc.longitudeDeg,
                now
            )
            aiSeg.segment(
                image = imageProxy,
                pose = state.pose,
                fov = state.fov,
                azimuthOffsetDeg = state.azimuthOffsetDeg,
                currentSun = currentSun
            )
        } else {
            val yuv = SkyHorizonEngine.downsampleImageProxyToUprightYuv(imageProxy)
            latestYuvRef.set(yuv)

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
                if (sky != null && scanGeneration.get() == gen) {
                    _uiState.update { it.copy(skySignature = sky) }
                }
                return
            }

            SkyHorizonEngine.extractHorizonLine(
                yGrid = yuv.first,
                uGrid = yuv.second,
                vGrid = yuv.third,
                sky = sky,
                sensitivity = state.skySensitivity
            )
        }

        // Discard frame if Reset, Sun Lock, or screen exit occurred while ONNX inference was in flight
        if (scanGeneration.get() != gen) return

        if (state.pose.hasSensor) {
            panoramaBuilder.fuseFrame(
                image = imageProxy,
                pose = state.pose,
                fov = state.fov,
                azimuthOffsetDeg = state.azimuthOffsetDeg
            )
        }

        _uiState.update { cur ->
            if (scanGeneration.get() != gen || cur.screen != AppScreen.SCANNER) return@update cur
            val updatedHorizon = if (state.pose.hasSensor) {
                SkyHorizonEngine.fuseHorizonIntoProfile(
                    current = cur.horizon,
                    overlay = overlay,
                    pose = state.pose,
                    fov = state.fov,
                    azimuthOffsetDeg = state.azimuthOffsetDeg
                )
            } else {
                cur.horizon
            }
            cur.copy(
                overlayFrame = overlay,
                horizon = updatedHorizon
            )
        }
    }

    fun finishScanAndShowResults() {
        val stitchedPano = panoramaBuilder.snapshot()
        _uiState.update { state ->
            val baseReport = SolarPotentialEngine.evaluate(
                horizon = state.horizon,
                location = state.effectiveLocation,
                systemSizeKw = state.systemSizeKw,
                currency = state.currency,
                standRaiseMeters = 0.0,
                obstacleDistanceMeters = state.obstacleDistanceMeters.toDouble()
            )
            state.copy(
                screen = AppScreen.RESULT,
                panorama = stitchedPano,
                standRaiseMeters = 0f,
                report = baseReport,
                baselineScore = baseReport.solarScore
            )
        }
    }

    fun openPanoramaViewer() {
        _uiState.update { it.copy(screen = AppScreen.PANORAMA) }
    }

    fun closePanoramaViewer() {
        _uiState.update { it.copy(screen = AppScreen.RESULT) }
    }

    fun launchDemoTerrace() {
        val demoHorizon = HorizonProfile.demoTerraceWithTrees()
        panoramaBuilder.reset()
        _uiState.update { state ->
            val baseReport = SolarPotentialEngine.evaluate(
                horizon = demoHorizon,
                location = state.effectiveLocation,
                systemSizeKw = state.systemSizeKw,
                currency = state.currency,
                standRaiseMeters = 0.0,
                obstacleDistanceMeters = 8.0
            )
            state.copy(
                screen = AppScreen.RESULT,
                horizon = demoHorizon,
                panorama = null,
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
            location = state.effectiveLocation,
            systemSizeKw = state.systemSizeKw,
            currency = state.currency,
            standRaiseMeters = state.standRaiseMeters.toDouble(),
            obstacleDistanceMeters = state.obstacleDistanceMeters.toDouble()
        )
        return state.copy(report = report)
    }
}
