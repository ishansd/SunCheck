package com.ishansd.suncheck.vision

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import com.ishansd.suncheck.solar.GeoLocation
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Smoothed camera pointing direction in local East-North-Up world coordinates,
 * plus an optional hardware 3x3 device-to-world rotation matrix for exact distortion-free
 * 3D ray projection all the way through the 90° zenith pole.
 *
 * - [azimuthDeg]: True North = 0°, East = 90°, South = 180°, West = 270°.
 * - [pitchDeg]: Horizon = 0°, Straight Up (Zenith) = +90°, Straight Down = -90°.
 * - [rollDeg]: Level portrait = 0°, tilted right > 0, tilted left < 0.
 * - [rotationMatrix]: Row-major 3x3 orthonormal matrix mapping device (x_right, y_up, z_out_of_screen)
 *   to True-North East-North-Up world (E, N, U). When null (e.g. unit tests), synthesized cleanly
 *   from (azimuthDeg, pitchDeg, rollDeg).
 */
enum class OrientationSensorQuality {
    /** Waiting for first sensor reading during scanner startup. */
    INITIALIZING,
    /** Full 9-axis TYPE_ROTATION_VECTOR (gyro + accel + magnetometer True North). */
    FULL_COMPASS,
    /** 6-axis TYPE_GAME_ROTATION_VECTOR (no magnetometer — requires Sun Lock for True North!). */
    GYRO_ONLY_NO_COMPASS,
    /** Device lacks orientation sensors required for 3D sky scanning. */
    UNAVAILABLE
}

data class CameraPose(
    val azimuthDeg: Float = 180f,
    val pitchDeg: Float = 0f,
    val rollDeg: Float = 0f,
    val hasSensor: Boolean = false,
    val sensorQuality: OrientationSensorQuality = if (hasSensor) {
        OrientationSensorQuality.FULL_COMPASS
    } else {
        OrientationSensorQuality.INITIALIZING
    },
    val rotationMatrix: FloatArray? = null
) {
    /**
     * Returns a row-major 3x3 orthonormal matrix mapping device coordinates
     * (x=right, y=top, z=out-of-screen so camera forward is -z) into True-North ENU world (E, N, U).
     */
    fun trueNorthRotationMatrix(): FloatArray {
        val m = rotationMatrix
        if (m != null && m.size == 9) return m
        return buildEnuRotationMatrix(azimuthDeg.toDouble(), pitchDeg.toDouble(), rollDeg.toDouble())
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraPose) return false
        return azimuthDeg == other.azimuthDeg &&
            pitchDeg == other.pitchDeg &&
            rollDeg == other.rollDeg &&
            hasSensor == other.hasSensor &&
            sensorQuality == other.sensorQuality &&
            (rotationMatrix?.contentEquals(other.rotationMatrix) ?: (other.rotationMatrix == null))
    }

    override fun hashCode(): Int {
        var result = azimuthDeg.hashCode()
        result = 31 * result + pitchDeg.hashCode()
        result = 31 * result + rollDeg.hashCode()
        result = 31 * result + hasSensor.hashCode()
        result = 31 * result + sensorQuality.hashCode()
        result = 31 * result + (rotationMatrix?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        /**
         * Builds the exact right-handed 3x3 device->ENU rotation matrix matching Android's
         * SensorManager convention for a portrait phone pointing at ([azimuthDeg], [pitchDeg], [rollDeg]).
         */
        fun buildEnuRotationMatrix(
            azimuthDeg: Double,
            pitchDeg: Double,
            rollDeg: Double
        ): FloatArray {
            val az = Math.toRadians(azimuthDeg)
            val p = Math.toRadians(pitchDeg.coerceIn(-89.99, 89.99))
            val r = Math.toRadians(rollDeg)

            val sinAz = sin(az)
            val cosAz = cos(az)
            val sinP = sin(p)
            val cosP = cos(p)
            val sinR = sin(r)
            val cosR = cos(r)

            // Camera forward (-z_dev) in ENU
            val fx = cosP * sinAz
            val fy = cosP * cosAz
            val fz = sinP

            // Unrolled screen right (r0) and screen up (u0) in ENU
            val r0x = cosAz
            val r0y = -sinAz
            val r0z = 0.0

            val u0x = -sinP * sinAz
            val u0y = -sinP * cosAz
            val u0z = cosP

            // Apply clockwise screen roll around forward axis
            val xx = r0x * cosR - u0x * sinR
            val xy = r0y * cosR - u0y * sinR
            val xz = r0z * cosR - u0z * sinR

            val yx = r0x * sinR + u0x * cosR
            val yy = r0y * sinR + u0y * cosR
            val yz = r0z * sinR + u0z * cosR

            // z_dev = -forward
            val zx = -fx
            val zy = -fy
            val zz = -fz

            // Row-major: columns are (x_dev, y_dev, z_dev) expressed in (E, N, U)
            return floatArrayOf(
                xx.toFloat(), yx.toFloat(), zx.toFloat(),
                xy.toFloat(), yy.toFloat(), zy.toFloat(),
                xz.toFloat(), yz.toFloat(), zz.toFloat()
            )
        }

        /**
         * Rotates a magnetic-North ENU 3x3 matrix horizontally around the Up axis by [declinationDeg]
         * clockwise so its columns are in True-North ENU.
         */
        fun applyDeclinationToEnuMatrix(magR: FloatArray, declinationDeg: Double): FloatArray {
            val d = Math.toRadians(declinationDeg)
            val c = cos(d).toFloat()
            val s = sin(d).toFloat()
            // Clockwise rotation around +U in (E, N, U):
            //   E' =  E*cos(d) + N*sin(d)
            //   N' = -E*sin(d) + N*cos(d)
            //   U' =  U
            return floatArrayOf(
                magR[0] * c + magR[3] * s, magR[1] * c + magR[4] * s, magR[2] * c + magR[5] * s,
                -magR[0] * s + magR[3] * c, -magR[1] * s + magR[4] * c, -magR[2] * s + magR[5] * c,
                magR[6], magR[7], magR[8]
            )
        }
    }
}

data class CameraFov(
    val horizontalDeg: Float = 52f,
    val verticalDeg: Float = 66f
)

/**
 * Streams 50-60 Hz fused orientation from TYPE_ROTATION_VECTOR, remapped for portrait
 * camera viewing (back camera looking out along -Z into the sky/horizon) with True-North
 * magnetic declination correction and exact 3x3 device->ENU rotation matrix.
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
            Log.w(TAG, "No back camera physical FOV metadata found; using approximate 52°x66° FOV")
            CameraFov()
        }.onFailure { err ->
            Log.w(TAG, "Failed to query back camera FOV; using approximate 52°x66° FOV", err)
        }.getOrDefault(CameraFov())
    }

    fun orientationUpdates(locationProvider: () -> GeoLocation?): Flow<CameraPose> = callbackFlow {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val compassSensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val gyroOnlySensor = if (compassSensor == null) {
            sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        } else {
            null
        }
        val sensor = compassSensor ?: gyroOnlySensor
        val quality = when {
            compassSensor != null -> OrientationSensorQuality.FULL_COMPASS
            gyroOnlySensor != null -> OrientationSensorQuality.GYRO_ONLY_NO_COMPASS
            else -> OrientationSensorQuality.UNAVAILABLE
        }

        if (sm == null || sensor == null) {
            Log.e(TAG, "Device has neither TYPE_ROTATION_VECTOR nor TYPE_GAME_ROTATION_VECTOR")
            trySend(CameraPose(hasSensor = false, sensorQuality = OrientationSensorQuality.UNAVAILABLE))
            awaitClose {}
            return@callbackFlow
        }
        if (quality == OrientationSensorQuality.GYRO_ONLY_NO_COMPASS) {
            Log.w(TAG, "Magnetometer unavailable (TYPE_GAME_ROTATION_VECTOR); True North requires Sun Lock")
        }

        val rotMatrix = FloatArray(9)
        val remapped = FloatArray(9)
        val angles = FloatArray(3)
        val smoothR = FloatArray(9)

        var initialized = false
        val alpha = 0.25f
        var cachedLatKey = Int.MIN_VALUE
        var cachedLonKey = Int.MIN_VALUE
        var cachedDeclination = 0.0

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)

                val loc = locationProvider()
                if (loc != null && quality == OrientationSensorQuality.FULL_COMPASS) {
                    val latKey = (loc.latitudeDeg * 10.0).toInt()
                    val lonKey = (loc.longitudeDeg * 10.0).toInt()
                    if (latKey != cachedLatKey || lonKey != cachedLonKey) {
                        cachedLatKey = latKey
                        cachedLonKey = lonKey
                        cachedDeclination = runCatching {
                            GeomagneticField(
                                loc.latitudeDeg.toFloat(),
                                loc.longitudeDeg.toFloat(),
                                0f,
                                System.currentTimeMillis()
                            ).declination.toDouble()
                        }.onFailure { err ->
                            Log.w(TAG, "GeomagneticField failed for (${loc.latitudeDeg}, ${loc.longitudeDeg})", err)
                        }.getOrDefault(0.0)
                    }
                }

                val trueR = CameraPose.applyDeclinationToEnuMatrix(rotMatrix, cachedDeclination)

                // Smooth the 3x3 rotation matrix directly (gimbal-lock free even at 90° zenith!)
                // and re-orthonormalize via Gram-Schmidt on columns.
                if (!initialized) {
                    trueR.copyInto(smoothR)
                    initialized = true
                } else {
                    for (i in 0 until 9) {
                        smoothR[i] = (1f - alpha) * smoothR[i] + alpha * trueR[i]
                    }
                    orthonormalizeColumns(smoothR)
                }

                // Derive human-readable (azimuth, pitch, roll) directly from the smoothed matrix
                // Camera forward = -col2 = (-smoothR[2], -smoothR[5], -smoothR[8])
                val fx = -smoothR[2].toDouble()
                val fy = -smoothR[5].toDouble()
                val fz = -smoothR[8].toDouble()
                val horiz = sqrt(fx * fx + fy * fy)
                val pitchDeg = Math.toDegrees(atan2(fz, horiz)).coerceIn(-90.0, 90.0)

                // Near zenith (> 85°) or nadir (< -85°), derive azimuth from ±y_dev consistently
                val azDeg = if (horiz > 0.08) {
                    ((Math.toDegrees(atan2(fx, fy)) % 360.0) + 360.0) % 360.0
                } else {
                    val sign = if (fz >= 0.0) -1.0 else 1.0
                    ((Math.toDegrees(atan2(sign * smoothR[1].toDouble(), sign * smoothR[4].toDouble())) % 360.0) + 360.0) % 360.0
                }

                SensorManager.remapCoordinateSystem(
                    smoothR,
                    SensorManager.AXIS_X,
                    SensorManager.AXIS_Z,
                    remapped
                )
                SensorManager.getOrientation(remapped, angles)
                val rollDeg = Math.toDegrees(angles[2].toDouble()).coerceIn(-90.0, 90.0)

                trySend(
                    CameraPose(
                        azimuthDeg = azDeg.toFloat(),
                        pitchDeg = pitchDeg.toFloat(),
                        rollDeg = rollDeg.toFloat(),
                        hasSensor = true,
                        sensorQuality = quality,
                        rotationMatrix = smoothR.copyOf()
                    )
                )
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        val registered = sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        if (!registered) {
            Log.e(TAG, "SensorManager.registerListener failed for ${sensor.name}")
            trySend(CameraPose(hasSensor = false, sensorQuality = OrientationSensorQuality.UNAVAILABLE))
        }
        awaitClose {
            sm.unregisterListener(listener)
        }
    }

    /** Gram-Schmidt re-orthonormalization on the 3 columns of a row-major 3x3 matrix. */
    private fun orthonormalizeColumns(m: FloatArray) {
        // Normalize col 2 (z_dev)
        val zLen = sqrt(m[2] * m[2] + m[5] * m[5] + m[8] * m[8]).coerceAtLeast(1e-6f)
        val zx = m[2] / zLen
        val zy = m[5] / zLen
        val zz = m[8] / zLen

        // Make col 0 (x_dev) orthogonal to col 2 and normalize
        val dotXZ = m[0] * zx + m[3] * zy + m[6] * zz
        var xx = m[0] - dotXZ * zx
        var xy = m[3] - dotXZ * zy
        var xz = m[6] - dotXZ * zz
        val xLen = sqrt(xx * xx + xy * xy + xz * xz).coerceAtLeast(1e-6f)
        xx /= xLen; xy /= xLen; xz /= xLen

        // col 1 (y_dev) = z_dev x x_dev (right-handed: x cross y = z => y = z cross x)
        val yx = zy * xz - zz * xy
        val yy = zz * xx - zx * xz
        val yz = zx * xy - zy * xx

        m[0] = xx; m[1] = yx; m[2] = zx
        m[3] = xy; m[4] = yy; m[5] = zy
        m[6] = xz; m[7] = yz; m[8] = zz
    }

    companion object {
        private const val TAG = "OrientationTracker"
    }
}
