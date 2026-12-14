package com.lateral.beast

import org.junit.Assert.*
import org.junit.Test

class DesktopWindowMotionTest {
    @Test fun minimizingAndRestoringUseExplicitPlacement() {
        val minimize = windowMotionPlan(listOf(3L, 1L, 2L), listOf(3L), emptySet(), setOf(1L, 2L))
        assertEquals(setOf(1L, 2L), minimize.minimized)
        assertFalse(minimize.reordered)
        val restore = windowMotionPlan(listOf(3L), listOf(1L, 2L, 3L), setOf(1L, 2L), emptySet())
        assertEquals(setOf(1L, 2L), restore.restored)
        assertFalse(restore.reordered)
    }

    @Test fun swappingReordersOnlySurvivingWindows() {
        val swap = windowMotionPlan(listOf(1L, 2L, 3L), listOf(3L, 2L, 1L), emptySet(), emptySet())
        assertTrue(swap.reordered)
        assertTrue(swap.minimized.isEmpty() && swap.restored.isEmpty())
    }

    @Test fun launchCloseAndUnrelatedStateUpdatesHaveNoMotion() {
        assertFalse(windowMotionPlan(listOf(1L), listOf(2L), emptySet(), setOf(9L)).hasMotion)
        assertFalse(windowMotionPlan(listOf(1L), listOf(1L), setOf(2L), emptySet()).hasMotion)
    }
}
