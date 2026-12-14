package com.lateral

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/** Pose-relative screen fractions; independent of resolution and the phone sensor backend. */
internal class GyroAim {
    private data class Vec(val x: Float, val y: Float, val z: Float) {
        fun dot(other: Vec) = x * other.x + y * other.y + z * other.z
        fun cross(other: Vec) = Vec(y * other.z - z * other.y, z * other.x - x * other.z, x * other.y - y * other.x)
        fun unit(): Vec? {
            val length = sqrt(dot(this))
            return if (!length.isFinite() || length < .0001f) null else Vec(x / length, y / length, z / length)
        }
    }
    private data class Reference(val forward: Vec, val right: Vec, val up: Vec)
    private var reference: Reference? = null
    private var screenRotation = -1
    private var x = .5f
    private var y = .5f

    fun reset() {
        reference = null
        x = .5f
        y = .5f
    }

    // Aim the top edge of the displayed phone UI (not its camera) at the desktop.
    fun update(matrix: FloatArray, rotation: Int): Pair<Float, Float>? {
        if (matrix.size != 9) return null
        if (screenRotation != rotation) {
            screenRotation = rotation
            reset()
        }
        val column = if (rotation == 1 || rotation == 3) 0 else 1
        val sign = if (rotation == 1 || rotation == 2) -1f else 1f
        val direction = Vec(matrix[column] * sign, matrix[column + 3] * sign, matrix[column + 6] * sign).unit()
            ?: return null
        val basis = reference ?: run {
            val gravityUp = Vec(0f, 0f, 1f)
            // At vertical, compass-like left/right is undefined. Wait for a usable aim.
            if (abs(direction.dot(gravityUp)) > .98f) return null
            val right = direction.cross(gravityUp).unit() ?: return null
            return (.5f to .5f).also { reference = Reference(direction, right, right.cross(direction)) }
        }
        val front = direction.dot(basis.forward)
        // Clamp rather than allowing a 180° wrap to jump to the other screen edge.
        if (front <= 0f) return null
        val across = direction.dot(basis.right)
        val yaw = atan2(across, front)
        val pitch = atan2(direction.dot(basis.up), hypot(across, front))
        val nx = (.5f + .5f * withDeadZone(yaw, .38f)).coerceIn(0f, 1f)
        val ny = (.5f - .5f * withDeadZone(pitch, .28f)).coerceIn(0f, 1f)
        x += (nx - x) * .38f
        y += (ny - y) * .38f
        return x to y
    }

    private fun withDeadZone(angle: Float, limit: Float): Float {
        val deadZone = .005f
        val magnitude = ((abs(angle) - deadZone) / (limit - deadZone)).coerceIn(0f, 1f)
        return if (angle < 0f) -magnitude else magnitude
    }
}

/** Sensor registration is owned by the visible PhoneUI and never requests a permission. */
internal class GyroPointer(
    context: Context,
    private val rotation: () -> Int,
    private val onAim: (Float, Float) -> Unit,
    private val onAimReady: () -> Unit,
) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        ?: manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val aim = GyroAim()
    private val matrix = FloatArray(9)
    private var centerRotation: Int? = null
    private var lastPose: Pair<Int, FloatArray>? = null
    val needsCenter: Boolean get() = centerRotation != rotation()
    var ready = false
        private set
    val available: Boolean get() = sensor != null
    var active = false
        private set

    fun setActive(enabled: Boolean): Boolean {
        if (enabled == active) return active
        if (enabled) {
            val source = sensor ?: return false
            aim.reset()
            active = manager.registerListener(this, source, SensorManager.SENSOR_DELAY_GAME)
        } else {
            active = false
            ready = false
            centerRotation = null
            lastPose = null
            manager.unregisterListener(this)
            aim.reset()
        }
        return active
    }

    fun invalidateCenter() {
        ready = false
        centerRotation = null
        lastPose = null
        aim.reset()
    }

    fun recenter() {
        ready = false
        aim.reset()
        if (active) {
            val centeredAt = rotation()
            centerRotation = centeredAt
            lastPose?.takeIf { it.first == centeredAt }?.let { aim.update(it.second, centeredAt) }
                ?.let(::publishAim)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!active || event.values.size < 3) return
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        acceptPose(matrix)
    }

    internal fun acceptPose(matrix: FloatArray) {
        if (!active) return
        val orientation = rotation()
        val cache = lastPose
        if (cache?.first == orientation) matrix.copyInto(cache.second)
        else lastPose = orientation to matrix.copyOf()
        val centeredAt = centerRotation ?: return
        if (orientation != centeredAt) return
        aim.update(matrix, centeredAt)?.let(::publishAim)
    }

    private fun publishAim(point: Pair<Float, Float>) {
        onAim(point.first, point.second)
        if (!ready) {
            ready = true
            onAimReady()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
