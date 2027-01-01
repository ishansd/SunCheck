package com.ishansd.suncheck.ui

import android.content.Context
import androidx.camera.core.ImageProxy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ishansd.suncheck.location.LocationState
import com.ishansd.suncheck.solar.CurrencyMode
import com.ishansd.suncheck.solar.GeoLocation
import com.ishansd.suncheck.solar.HorizonProfile
import com.ishansd.suncheck.solar.SolarAstronomy
import com.ishansd.suncheck.solar.SolarPotentialEngine
import com.ishansd.suncheck.solar.SolarReport
import com.ishansd.suncheck.vision.CameraFov
import com.ishansd.suncheck.vision.CameraPose
import com.ishansd.suncheck.vision.OnnxSkySegmenter
import com.ishansd.suncheck.vision.OrientationSensorQuality
import com.ishansd.suncheck.vision.SkyDomePanorama
import com.ishansd.suncheck.vision.SkyDomePanoramaBuilder
import com.ishansd.suncheck.vision.SkyHorizonEngine
import com.ishansd.suncheck.vision.SkyOverlayFrame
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

/**
 * Explicit Vision AI lifecycle state — never silently downgrades to an inaccurate heuristic.
 */
sealed class AiModelState {
    data object Loading : AiModelState()
    data object Ready : AiModelState()
    data class Failed(val message: String) : AiModelState()
}

data class SunCheckUiState(
    val screen: AppScreen = AppScreen.HOME,
    val location: GeoLocation? = null,
    val locationState: LocationState = LocationState.PermissionRequired,
    val pose: CameraPose = CameraPose(),
    val fov: CameraFov = CameraFov(),
    val azimuthOffsetDeg: Float = 0f,
    val sunLocked: Boolean = false,
    val aiModelState: AiModelState = AiModelState.Loading,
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
    val isAiModelReady: Boolean
        get() = aiModelState is AiModelState.Ready

    val hasLiveGps: Boolean
        get() = location != null && location.isLiveGps

    /** True when the device has only a gyro (no magnetometer) and the user has not yet tapped Sun Lock. */
    val requiresSunLockForNorth: Boolean
        get() = pose.sensorQuality == OrientationSensorQuality.GYRO_ONLY_NO_COMPASS && !sunLocked

    /**
     * Returns live GPS coordinates, OR sample coordinates STRICTLY in Demo Terrace mode.
     * Live scans require real GPS and never silently substitute a hardcoded city.
     */
    val effectiveLocation: GeoLocation
        get() = location ?: if (isDemoScan) {
            GeoLocation(
                latitudeDeg = 12.9716,
                longitudeDeg = 77.5946,
                label = "Sample Terrace (12.97°N, 77.59°E)",
                isLiveGps = false
            )
        } else {
            error("Live scan/evaluation requires locked GPS coordinates")
        }

    val effectiveAzimuthDeg: Float
        get() = ((pose.azimuthDeg + azimuthOffsetDeg) % 360f + 360f) % 360f

    val solarArcCoverage: Float
        get() = location?.let { horizon.solarArcCoverageFraction(it.latitudeDeg) }
            ?: if (isDemoScan) horizon.solarArcCoverageFraction(12.9716) else 0f

    val upperDomeCoverage: Float
        get() = location?.let { horizon.upperDomeCoverageFraction(it.latitudeDeg) }
            ?: if (isDemoScan) horizon.upperDomeCoverageFraction(12.9716) else 0f
}

class SunCheckViewModel : ViewModel() {

    private val _uiState = MutableStateFlow(SunCheckUiState())
    val uiState: StateFlow<SunCheckUiState> = _uiState.asStateFlow()

    private val aiSegmenterRef = AtomicReference<OnnxSkySegmenter?>(null)
    private val aiInitInFlight = AtomicBoolean(false)
    private val scanGeneration = AtomicLong(0L)
    private val panoramaBuilder = SkyDomePanoramaBuilder()
    private var lastFrameAnalyzeMs: Long = 0L

    fun initAiSegmenter(appContext: Context, forceRetry: Boolean = false) {
        if (!forceRetry && (aiSegmenterRef.get() != null || !aiInitInFlight.compareAndSet(false, true))) {
            return
        }
        if (forceRetry && !aiInitInFlight.compareAndSet(false, true)) return

        _uiState.update { it.copy(aiModelState = AiModelState.Loading) }
        viewModelScope.launch(Dispatchers.Default) {
            try {
                OnnxSkySegmenter.create(appContext)
                    .onSuccess { seg ->
                        aiSegmenterRef.getAndSet(seg)?.close()
                        _uiState.update { it.copy(aiModelState = AiModelState.Ready) }
                    }
                    .onFailure { err ->
                        val reason = err.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: err.javaClass.simpleName
                        _uiState.update {
                            it.copy(aiModelState = AiModelState.Failed("Failed to load Vision AI model: $reason"))
                        }
                    }
            } finally {
                aiInitInFlight.set(false)
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        aiSegmenterRef.getAndSet(null)?.close()
    }

    fun onLocationStateUpdated(newState: LocationState) {
        _uiState.update { state ->
            val updated = when (newState) {
                is LocationState.Locked -> state.copy(
                    location = newState.location,
                    locationState = newState
                )
                else -> state.copy(locationState = newState)
            }
            if ((updated.screen == AppScreen.RESULT || updated.screen == AppScreen.PANORAMA) &&
                (updated.hasLiveGps || updated.isDemoScan)
            ) {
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

    /**
     * Starts a live terrace scan. Returns true if live GPS is locked and scan started,
     * or false if GPS is not yet locked (caller surfaces explicit guidance rather than faking a city).
     */
    fun startLiveScan(): Boolean {
        if (!_uiState.value.hasLiveGps) return false
        scanGeneration.incrementAndGet()
        panoramaBuilder.reset()
        _uiState.update {
            it.copy(
                screen = AppScreen.SCANNER,
                overlayFrame = null,
                horizon = HorizonProfile.empty(),
                panorama = null,
                isDemoScan = false,
                standRaiseMeters = 0f,
                baselineScore = null
            )
        }
        return true
    }

    fun resetScanHorizon() {
        scanGeneration.incrementAndGet()
        panoramaBuilder.reset()
        _uiState.update {
            it.copy(
                overlayFrame = null,
                horizon = HorizonProfile.empty(),
                panorama = null
            )
        }
    }

    /**
     * Optical True-North calibration: when user aims crosshair at the real sun and taps,
     * computes exact solar azimuth from live GPS + UTC clock and removes magnetic/gyro offset.
     * Returns true if locked, false if GPS is missing or the sun is currently below the horizon.
     */
    fun calibrateCompassOnSun(nowMillis: Long = System.currentTimeMillis()): Boolean {
        val state = _uiState.value
        val loc = state.location ?: return false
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
                horizon = HorizonProfile.empty(),
                panorama = null
            )
        }
        return true
    }

    /**
     * Processes a CameraX ImageProxy on the background analyzer thread via ONNX PP-MobileSeg-Base.
     * Never silently falls back to a legacy heuristic or fake compass when sensors/AI are unavailable.
     */
    fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val gen = scanGeneration.get()
        val state = _uiState.value
        if (state.screen != AppScreen.SCANNER) return
        val loc = state.location ?: return
        val aiSeg = aiSegmenterRef.get() ?: return

        val now = System.currentTimeMillis()
        if (now - lastFrameAnalyzeMs < 110L) return
        lastFrameAnalyzeMs = now

        val currentSun = SolarAstronomy.sunPositionAtUtc(
            loc.latitudeDeg,
            loc.longitudeDeg,
            now
        )
        val overlay = aiSeg.segment(
            image = imageProxy,
            pose = state.pose,
            fov = state.fov,
            azimuthOffsetDeg = state.azimuthOffsetDeg,
            currentSun = currentSun
        )

        // Discard frame if Reset, Sun Lock, or screen exit occurred while ONNX inference was in flight
        if (scanGeneration.get() != gen) return

        // Only fuse into the 3D sky dome & panorama if we have a valid True-North reference
        val canFuse = state.pose.hasSensor && !state.requiresSunLockForNorth
        if (canFuse) {
            panoramaBuilder.fuseFrame(
                image = imageProxy,
                pose = state.pose,
                fov = state.fov,
                azimuthOffsetDeg = state.azimuthOffsetDeg
            )
        }

        _uiState.update { cur ->
            if (scanGeneration.get() != gen || cur.screen != AppScreen.SCANNER) return@update cur
            val updatedHorizon = if (canFuse) {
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
        val currentLoc = _uiState.value.location ?: return
        val stitchedPano = panoramaBuilder.snapshot()
        _uiState.update { state ->
            val baseReport = SolarPotentialEngine.evaluate(
                horizon = state.horizon,
                location = currentLoc,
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
            val demoState = state.copy(isDemoScan = true)
            val baseReport = SolarPotentialEngine.evaluate(
                horizon = demoHorizon,
                location = demoState.effectiveLocation,
                systemSizeKw = state.systemSizeKw,
                currency = state.currency,
                standRaiseMeters = 0.0,
                obstacleDistanceMeters = 8.0
            )
            demoState.copy(
                screen = AppScreen.RESULT,
                horizon = demoHorizon,
                panorama = null,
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
        scanGeneration.incrementAndGet()
        _uiState.update { it.copy(screen = AppScreen.HOME) }
    }

    private fun recomputeReport(state: SunCheckUiState): SunCheckUiState {
        if (!state.hasLiveGps && !state.isDemoScan) return state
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
