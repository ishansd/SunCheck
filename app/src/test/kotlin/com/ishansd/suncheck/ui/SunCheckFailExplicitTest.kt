package com.ishansd.suncheck.ui

import com.ishansd.suncheck.location.LocationState
import com.ishansd.suncheck.solar.GeoLocation
import com.ishansd.suncheck.vision.CameraPose
import com.ishansd.suncheck.vision.OrientationSensorQuality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SunCheckFailExplicitTest {

    @Test
    fun liveScanRefusesToStartWithoutLockedGps() {
        val vm = SunCheckViewModel()
        assertFalse("Fresh state must not claim live GPS", vm.uiState.value.hasLiveGps)
        assertFalse("startLiveScan must refuse to start without live GPS", vm.startLiveScan())
        assertEquals("Screen must remain HOME when GPS is missing", AppScreen.HOME, vm.uiState.value.screen)
    }

    @Test(expected = IllegalStateException::class)
    fun effectiveLocationThrowsOutsideDemoWhenGpsNotLocked() {
        val state = SunCheckUiState(location = null, isDemoScan = false)
        state.effectiveLocation
    }

    @Test
    fun liveScanStartsOnceRealGpsLocks() {
        val vm = SunCheckViewModel()
        val delhiGps = GeoLocation(28.6139, 77.2090, "28.61°N, 77.21°E", isLiveGps = true)
        vm.onLocationStateUpdated(LocationState.Locked(delhiGps))

        assertTrue("Live GPS should now be locked", vm.uiState.value.hasLiveGps)
        assertTrue("startLiveScan should succeed with live GPS", vm.startLiveScan())
        assertEquals(AppScreen.SCANNER, vm.uiState.value.screen)
        assertEquals(28.6139, vm.uiState.value.effectiveLocation.latitudeDeg, 1e-4)
    }

    @Test
    fun gyroOnlyDeviceRequiresSunLockForTrueNorth() {
        val gyroOnlyPose = CameraPose(
            azimuthDeg = 42f,
            pitchDeg = 10f,
            rollDeg = 0f,
            hasSensor = true,
            sensorQuality = OrientationSensorQuality.GYRO_ONLY_NO_COMPASS
        )
        val unlocked = SunCheckUiState(pose = gyroOnlyPose, sunLocked = false)
        assertTrue("Gyro-only phone without Sun Lock must require calibration", unlocked.requiresSunLockForNorth)

        val locked = unlocked.copy(sunLocked = true)
        assertFalse("Gyro-only phone after Sun Lock should be ready to scan", locked.requiresSunLockForNorth)
    }
}
