package com.lateral.beast

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceBulkTargetsTest {
    private fun task(id: Long, place: TaskPlacement, workspace: Int = 2, pinned: Boolean = false,
        display: Int = 7, resizeable: Boolean = true, real: Boolean = true) =
        BeastTask(id, "fixture", "Fixture", "Fixture", "F", androidTaskId = if (real) id.toInt() else null,
            placement = place, androidDisplayId = display, workspace = workspace, pinned = pinned,
            supportsMultiWindow = resizeable)

    private val fixtures = listOf(
        task(10, TaskPlacement.BEAST_VISIBLE), task(11, TaskPlacement.BEAST_MINIMIZED),
        task(12, TaskPlacement.PHONE, display = 0), task(13, TaskPlacement.BEAST_VISIBLE, workspace = 4),
        task(14, TaskPlacement.BEAST_MINIMIZED, workspace = 0), task(15, TaskPlacement.BEAST_VISIBLE, pinned = true),
        task(16, TaskPlacement.PENDING_BEAST), task(17, TaskPlacement.BEAST_MINIMIZED, resizeable = false),
        task(18, TaskPlacement.BEAST_MINIMIZED, display = 0), task(19, TaskPlacement.BEAST_VISIBLE, real = false),
        task(20, TaskPlacement.BEAST_MINIMIZED, pinned = true),
    )

    @Test fun showRestoresOnlyOrdinaryMinimizedWindowsOnTheWorkspace() {
        assertEquals(listOf(11L), workspaceBulkTargets(fixtures, 2, restore = true).map { it.id })
    }

    @Test fun closeNeverIncludesPhonePendingPinnedScratchpadOrOtherWorkspaceWindows() {
        assertEquals(listOf(10L, 11L, 17L), workspaceBulkTargets(fixtures, 2, restore = false).map { it.id })
    }

    @Test fun invalidNumberAndScratchpadCannotRunBulkActions() {
        for (scope in listOf(-1, 0, 11)) {
            assertEquals(emptyList<BeastTask>(), workspaceBulkTargets(fixtures, scope, restore = false))
            assertEquals(emptyList<BeastTask>(), workspaceBulkTargets(fixtures, scope, restore = true))
        }
    }
}
