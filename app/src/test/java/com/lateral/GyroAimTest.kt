package com.lateral

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class GyroAimTest {
    private fun yaw(degrees: Float): FloatArray {
        val r = Math.toRadians(degrees.toDouble())
        val c = cos(r).toFloat()
        val s = sin(r).toFloat()
        return floatArrayOf(c, -s, 0f, s, c, 0f, 0f, 0f, 1f)
    }
    private fun pitch(degrees: Float): FloatArray {
        val r = Math.toRadians(degrees.toDouble())
        val c = cos(r).toFloat()
        val s = sin(r).toFloat()
        return floatArrayOf(1f, 0f, 0f, 0f, c, -s, 0f, s, c)
    }

    @Test fun aimingStaysRelativeToTheChosenCenter() {
        val aim = GyroAim()
        assertEquals(.5f to .5f, aim.update(yaw(0f), 0))
        val right = aim.update(yaw(-12f), 0)!!
        assertTrue(right.first > .5f)
        assertEquals(.5f, right.second, .001f)
        val up = aim.update(pitch(10f), 0)!!
        assertTrue(up.second < .5f)
        aim.reset()
        assertEquals(.5f to .5f, aim.update(yaw(-12f), 0))
    }

    @Test fun jitterAndAmbiguousPoseDoNotJumpTheCursor() {
        val aim = GyroAim()
        assertNull(aim.update(pitch(90f), 0))
        assertEquals(.5f to .5f, aim.update(yaw(0f), 0))
        assertEquals(.5f to .5f, aim.update(yaw(.1f), 0))
        assertNull(aim.update(yaw(180f), 0))
        assertNull(aim.update(FloatArray(9) { Float.NaN }, 0))
    }

    @Test fun layoutRotationAndEdgeClampingAreDeterministic() {
        val aim = GyroAim()
        assertEquals(.5f to .5f, aim.update(yaw(0f), 1))
        repeat(25) { aim.update(yaw(-65f), 1) }
        assertEquals(1f, aim.update(yaw(-65f), 1)!!.first, .0001f)
        assertEquals(.5f to .5f, aim.update(yaw(-65f), 2))
    }
}
