package com.sensorlab.android.sensor.imu

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Quaternion / Euler / rotation matrix conversions for the system fused attitude
 * (TYPE_ROTATION_VECTOR family). Pure Kotlin, unit testable (owner: IMU module).
 *
 * Coordinate system (Android device frame, right handed):
 *  +X points to the right of the screen, +Y points up, +Z points out of the screen towards the user.
 *
 * The rotation vector / quaternion reported by SensorManager maps the device frame into the
 * East-North-Up (ENU) world frame: for a vector v, `v_ENU = R(q) * v_device`, and q is the identity
 * when the device lies flat on the table with its screen facing up and its top edge pointing north.
 * This is the convention documented by SensorManager.getRotationMatrix ("R is the identity matrix
 * when the device is aligned with the world's coordinate system, i.e. device X points East, device
 * Y points North and the device faces the sky").
 *
 * Euler angles use the Z-Y-X intrinsic (Tait-Bryan) sequence, in radians:
 * yaw (azimuth) psi about the world +Z (up) axis, pitch theta about the world +Y (north) axis and
 * roll phi about the world +X (east) axis, i.e. R = Rz(psi) * Ry(theta) * Rx(phi).
 *  - psi  in (-pi, pi]
 *  - theta in [-pi/2, pi/2]
 *  - phi  in (-pi, pi]
 * Pitch is limited by the asin() extraction; when |theta| approaches 90 degrees the device is in
 * gimbal lock and psi/phi are no longer independent.
 *
 * Rotation sense: psi is measured counter clockwise around the up axis (mathematical convention).
 * A compass style heading ("0 = North, 90 = East") is therefore `-psi` normalised to [0, 360);
 * see [compassHeadingDeg]. SensorManager.getOrientation() uses its own naming for the other axes
 * (its "pitch" is a rotation about X and its "roll" about Y) and its azimuth is only identical to
 * -psi for a level device, so [androidAzimuthDeg] reproduces the AOSP azimuth formula directly from
 * the rotation matrix instead of silently mixing the two conventions.
 */
data class EulerAngles(
    val azimuthRad: Double,
    val pitchRad: Double,
    val rollRad: Double,
) {
    val azimuthDeg: Double get() = Math.toDegrees(azimuthRad)
    val pitchDeg: Double get() = Math.toDegrees(pitchRad)
    val rollDeg: Double get() = Math.toDegrees(rollRad)
}

data class Quaternion(val w: Double, val x: Double, val y: Double, val z: Double) {
    fun norm(): Double = sqrt(w * w + x * x + y * y + z * z)

    fun normSquared(): Double = w * w + x * x + y * y + z * z

    fun isFinite(): Boolean = w.isFinite() && x.isFinite() && y.isFinite() && z.isFinite()

    fun normalized(): Quaternion {
        val n = norm()
        return if (!n.isFinite() || n <= 1e-12) Quaternion(1.0, 0.0, 0.0, 0.0) else Quaternion(w / n, x / n, y / n, z / n)
    }

    /** Conjugate (= inverse for a unit quaternion). */
    fun conjugate(): Quaternion = Quaternion(w, -x, -y, -z)

    /** Hamilton product: result rotates like (this * other), i.e. other is applied first. */
    fun times(other: Quaternion): Quaternion = Quaternion(
        w * other.w - x * other.x - y * other.y - z * other.z,
        w * other.x + x * other.w + y * other.z - z * other.y,
        w * other.y - x * other.z + y * other.w + z * other.x,
        w * other.z + x * other.y - y * other.x + z * other.w,
    )
}

object AttitudeMath {

    /** |q| deviation tolerated before a rotation vector is rejected as corrupt. */
    private const val NORM_TOLERANCE = 0.1

    /**
     * Builds the quaternion from a Sensor.TYPE_ROTATION_VECTOR value array.
     *
     * Android delivers (x*sin(theta/2), y*sin(theta/2), z*sin(theta/2), cos(theta/2)[, heading
     * accuracy rad]). Returns null when the array is too short, contains non finite values or is not
     * close to unit length, so a corrupt sample can never be silently displayed as a valid attitude.
     */
    fun fromRotationVector(values: DoubleArray): Quaternion? {
        if (values.size < 4) return null
        val x = values[0]
        val y = values[1]
        val z = values[2]
        val w = values[3]
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || !w.isFinite()) return null
        val q = Quaternion(w, x, y, z)
        val n = q.norm()
        if (!n.isFinite() || n <= 1e-6 || abs(n - 1.0) > NORM_TOLERANCE) return null
        return q.normalized()
    }

    /** Z-Y-X intrinsic Euler extraction from the quaternion (see class documentation). */
    fun toEuler(q: Quaternion): EulerAngles {
        val qn = q.normalized()
        val w = qn.w
        val x = qn.x
        val y = qn.y
        val z = qn.z
        // R[2][0] = 2 * (x*z - w*y) = -sin(theta); asin needs its argument in [-1, 1].
        val sinPitch = (2.0 * (w * y - z * x)).coerceIn(-1.0, 1.0)
        val pitch = asin(sinPitch)
        val roll = atan2(2.0 * (w * x + y * z), 1.0 - 2.0 * (x * x + y * y))
        val azimuth = atan2(2.0 * (w * z + x * y), 1.0 - 2.0 * (y * y + z * z))
        return EulerAngles(azimuth, pitch, roll)
    }

    /** Inverse of [toEuler]: builds the unit quaternion of Rz(psi) Ry(theta) Rx(phi). */
    fun fromEulerZyx(azimuthRad: Double, pitchRad: Double, rollRad: Double): Quaternion {
        val cy = cos(azimuthRad * 0.5)
        val sy = sin(azimuthRad * 0.5)
        val cp = cos(pitchRad * 0.5)
        val sp = sin(pitchRad * 0.5)
        val cr = cos(rollRad * 0.5)
        val sr = sin(rollRad * 0.5)
        return Quaternion(
            w = cy * cp * cr + sy * sp * sr,
            x = cy * cp * sr - sy * sp * cr,
            y = cy * sp * cr + sy * cp * sr,
            z = sy * cp * cr - cy * sp * sr,
        ).normalized()
    }

    /** Row major 3x3 rotation matrix of q (device -> ENU when q comes from the rotation vector). */
    fun toRotationMatrix(q: Quaternion): DoubleArray {
        val qn = q.normalized()
        val w = qn.w
        val x = qn.x
        val y = qn.y
        val z = qn.z
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
            2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
            2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y),
        )
    }

    /**
     * Heading accuracy estimate in radians, only present when the platform delivered a 5 element
     * rotation vector (values[4]). Null means "the platform did not provide an estimate".
     */
    fun rotationVectorAccuracy(values: DoubleArray): Double? =
        if (values.size >= 5 && values[4].isFinite()) values[4] else null

    /**
     * Gravity direction in the device frame given a quaternion mapping device -> ENU.
     *
     * The world gravity acceleration is (0, 0, -g) in ENU, so the returned vector points "down" in
     * the device frame (screen facing up => approximately (0, 0, -9.80665)). Note that
     * Sensor.TYPE_GRAVITY reports the opposite sign (the reaction of the accelerometer, about
     * (0, 0, +9.80665) for a flat device); the two are never mixed.
     */
    fun gravityDeviceFrame(q: Quaternion): DoubleArray {
        val r = toRotationMatrix(q)
        val gx = r[0] * 0.0 + r[3] * 0.0 + r[6] * -9.80665
        val gy = r[1] * 0.0 + r[4] * 0.0 + r[7] * -9.80665
        val gz = r[2] * 0.0 + r[5] * 0.0 + r[8] * -9.80665
        return doubleArrayOf(gx, gy, gz)
    }

    /** Normalises an angle in degrees into [0, 360). */
    fun normalizeDegrees(deg: Double): Double {
        if (!deg.isFinite()) return Double.NaN
        val wrapped = deg % 360.0
        return if (wrapped < 0.0) wrapped + 360.0 else wrapped
    }

    /**
     * Compass style heading derived from the Z-Y-X yaw: 0 = North, 90 = East, normalised to
     * [0, 360). This is -psi because a compass heading grows clockwise, while psi grows counter
     * clockwise around the up axis.
     */
    fun compassHeadingDeg(euler: EulerAngles): Double = normalizeDegrees(-euler.azimuthDeg)

    /**
     * AOSP SensorManager.getOrientation() azimuth in degrees, computed directly from the rotation
     * matrix (atan2(R[1], R[4]) of the row major 3x3 matrix, exactly like the platform code).
     *
     * Provided as a cross check only: it is reported next to the Z-Y-X angles, never substituted
     * for them, because the platform names/rotates the other two axes differently.
     */
    fun androidAzimuthDeg(q: Quaternion): Double? {
        val r = toRotationMatrix(q)
        for (v in r) if (!v.isFinite()) return null
        return normalizeDegrees(Math.toDegrees(atan2(r[1], r[4])))
    }

    /** Row major rotation matrix element accessor (row / column in 0..2), kept for diagnostics. */
    fun matrixElement(q: Quaternion, row: Int, column: Int): Double {
        if (row !in 0..2 || column !in 0..2) return Double.NaN
        return toRotationMatrix(q)[row * 3 + column]
    }
}
