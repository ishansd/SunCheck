package com.ishansd.suncheck.vision

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import com.ishansd.suncheck.solar.GeoLocation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Smoothed camera pointing direction in local East-North-Up world coordinates.
 * - [azimuthDeg]: True North = 0°, East = 90°, South = 180°, West = 270°.
 * - [pitchDeg]: Horizon = 0°, Straight Up (Zenith) = +90°, Straight Down = -90°.
 * - [rollDeg]: Level portrait = 0°, tilted right > 0, tilted left < 0.
 */
data class CameraPose(
    val azimuthDeg: Float = 180f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val hasSensor: Boolean = false
)

data class CameraFov(
    val horizontalDeg: Float = 52f,
    val verticalDeg: Float = 66f
)

/**
 * Streams 50-60 Hz fused orientation from TYPE_ROTATION_VECTOR, remapped for portrait
 * camera viewing (back camera looking out along -Z into the sky/horizon) with True-North
 * magnetic declination correction.
 */
class OrientationTracker(private val context: Context) {

    fun queryBackCameraPortraitFov(): CameraFov {
        return runCatching {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    if (sensorSize != null && focals != null && focals.isNotEmpty() && focals[0] > 0f) {
                        val f = focals[0]
                        // Physical sensor width is typically the long edge (vertical in portrait)
                        val longEdge = maxOf(sensorSize.width, sensorSize.height)
                        val shortEdge = minOf(sensorSize.width, sensorSize.height)
                        val vFov = Math.toDegrees(2.0 * atan((longEdge / (2.0 * f)))).toFloat()
                        val hFov = Math.toDegrees(2.0 * atan((shortEdge / (2.0 * f)))).toFloat()
                        return CameraFov(
                            horizontalDeg = hFov.coerceIn(35f, 95f),
                            verticalDeg = vFov.coerceIn(45f, 110f)
                        )
                    }
                }
            }
            CameraFov()
        }.getOrDefault(CameraFov())
    }

    fun orientationUpdates(locationProvider: () -> GeoLocation): Flow<CameraPose> = callbackFlow {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

        if (sm == null || sensor == null) {
            trySend(CameraPose(hasSensor = false))
            awaitClose {}
            return@callbackFlow
        }

        val rotMatrix = FloatArray(9)
        val remapped = FloatArray(9)
        val angles = FloatArray(3)

        var initialized = false
        var smoothSinAz = 0.0
        var smoothCosAz = 1.0
        var smoothPitch = 0.0
        var smoothRoll = 0.0
        val alpha = 0.22 // responsive yet steady for hand-held sky scanning

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                // Remap so when phone is held upright in portrait facing the horizon,
                // camera forward (-Z_device) becomes world azimuth with pitch = 0° at horizon,
                // +90° at zenith (pointing straight up at the sky).
                SensorManager.remapCoordinateSystem(
                    rotMatrix,
                    SensorManager.AXIS_X,
                    SensorManager.AXIS_Z,
                    remapped
                )
                SensorManager.getOrientation(remapped, angles)

                val loc = locationProvider()
                val declination = runCatching {
                    GeomagneticField(
                        loc.latitudeDeg.toFloat(),
                        loc.longitudeDeg.toFloat(),
                        0f,
                        System.currentTimeMillis()
                    ).declination
                }.getOrDefault(0f)

                val rawAzRad = angles[0].toDouble() + Math.toRadians(declination.toDouble())
                // After AXIS_X/AXIS_Z remap: angles[1] is -elevation (negative when tilting top back to look up)
                val rawPitchDeg = (-Math.toDegrees(angles[1].toDouble())).coerceIn(-90.0, 90.0)
                val rawRollDeg = Math.toDegrees(angles[2].toDouble()).coerceIn(-90.0, 90.0)

                if (!initialized) {
                    smoothSinAz = sin(rawAzRad)
                    smoothCosAz = cos(rawAzRad)
                    smoothPitch = rawPitchDeg
                    smoothRoll = rawRollDeg
                    initialized = true
                } else {
                    smoothSinAz = (1.0 - alpha) * smoothSinAz + alpha * sin(rawAzRad)
                    smoothCosAz = (1.0 - alpha) * smoothCosAz + alpha * cos(rawAzRad)
                    smoothPitch = (1.0 - alpha) * smoothPitch + alpha * rawPitchDeg
                    smoothRoll = (1.0 - alpha) * smoothRoll + alpha * rawRollDeg
                }

                val azDeg = ((Math.toDegrees(atan2(smoothSinAz, smoothCosAz)) % 360.0) + 360.0) % 360.0
                trySend(
                    CameraPose(
                        azimuthDeg = azDeg.toFloat(),
                        pitchDeg = smoothPitch.toFloat(),
                        rollDeg = smoothRoll.toFloat(),
                        hasSensor = true
                    )
                )
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        awaitClose {
            sm.unregisterListener(listener)
        }
    }
}
