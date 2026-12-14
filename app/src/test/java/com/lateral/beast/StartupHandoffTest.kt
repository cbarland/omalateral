package com.lateral.beast

import com.lateral.privileged.PrivilegedService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupHandoffTest {
    private val old = BeastTask(
        -2L, "dev.test", "FirstRun", "Document", "DOC",
        placement = TaskPlacement.PENDING_BEAST, initialDesktopDisplayId = 5, beastRequestUntil = 100L,
    )
    private val live = PrivilegedService.TaskSnapshot(
        80, 0, 0L, true, true, 6, true, true, 1, false, true, "dev.test", "Editor", "", true,
    )
    private val inventory = PrivilegedService.RunningTaskInventory(setOf(80), setOf(6))

    @Test fun expiredEmptyExplicitLaunchWithOneVisibleReplacementCanWithdraw() {
        assertTrue(shouldWithdrawEmptyLaunch(old, inventory, listOf(live), 100L))
        assertTrue(shouldWithdrawEmptyLaunch(old.copy(androidTaskId = 79, placement = TaskPlacement.BEAST_VISIBLE),
            inventory, listOf(live), 100L))
    }

    @Test fun activeOrAmbiguousLaunchesAndMinimizedWindowsStay() {
        assertFalse(shouldWithdrawEmptyLaunch(old, inventory, listOf(live), 99L))
        assertFalse(shouldWithdrawEmptyLaunch(old, inventory.copy(displayIds = setOf(5, 6)), listOf(live), 100L))
        assertFalse(shouldWithdrawEmptyLaunch(old.copy(androidTaskId = 79),
            inventory.copy(taskIds = setOf(79, 80)), listOf(live), 100L))
        assertFalse(shouldWithdrawEmptyLaunch(old.copy(placement = TaskPlacement.BEAST_MINIMIZED), inventory, listOf(live), 100L))
        assertFalse(shouldWithdrawEmptyLaunch(old.copy(initialDesktopDisplayId = null), inventory, listOf(live), 100L))
        assertFalse(shouldWithdrawEmptyLaunch(old, inventory, emptyList(), 100L))
        assertFalse(shouldWithdrawEmptyLaunch(old, inventory, listOf(live.copy(activityName = "FirstRun")), 100L))
        assertFalse(shouldWithdrawEmptyLaunch(old, inventory, listOf(live, live.copy(taskId = 81)), 100L))
    }
}
