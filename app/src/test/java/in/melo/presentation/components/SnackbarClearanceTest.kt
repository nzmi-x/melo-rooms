/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SnackbarClearanceTest {
    /** The mini player's collapsed top, measured up from the bottom, by the same function that places it. */
    private fun miniPlayerTopFromBottom(container: Float, margin: Float): Float =
        container - calculatePlayerSheetCollapsedTargetY(container, MiniPlayerHeight.value, margin, MiniPlayerBottomSpacer.value)

    @Test fun snackbarSitsAboveTheMiniPlayersTopUsingTheSameConstants() {
        for (margin in listOf(0f, 24f, 80f, 112f)) {
            val top = miniPlayerTopFromBottom(900f, margin)
            val clearance = SnackbarClearance.bottom(margin.dp, hasMiniPlayer = true).value
            assertEquals("one spacer of air above the mini player", top + MiniPlayerBottomSpacer.value, clearance, 0.001f)
            assertTrue(clearance > top)
        }
    }

    @Test fun withoutAMiniPlayerItStillClearsTheBar() {
        val margin = 80.dp
        assertEquals(margin.value + MiniPlayerBottomSpacer.value, SnackbarClearance.bottom(margin, false).value, 0.001f)
        assertTrue(SnackbarClearance.bottom(margin, true) > SnackbarClearance.bottom(margin, false))
    }

    @Test fun theMarginThatMovesTheMiniPlayerMovesTheSnackbarByTheSameAmount() {
        val a = SnackbarClearance.bottom(60.dp, true).value
        val b = SnackbarClearance.bottom(100.dp, true).value
        assertEquals(40f, b - a, 0.001f)
        assertEquals(miniPlayerTopFromBottom(900f, 100f) - miniPlayerTopFromBottom(900f, 60f), b - a, 0.001f)
    }
}
