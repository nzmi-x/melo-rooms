/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scope of the local "Mute app" switch. Pure policy plus the host's guard; no sockets, no service. */
class AppMuteTest {
    private val following = BotState(connected = true, following = true, room = "R")

    @Test fun offeredOnlyWhileTheBotFollowsThisRoom() {
        assertTrue(AppMute.available(following, "R"))
        assertTrue(AppMute.available(following, null))
        assertFalse(AppMute.available(null))
        assertFalse(AppMute.available(following.copy(following = false)))
        assertFalse(AppMute.available(following, currentRoom = "OTHER"))
    }

    @Test fun clearedOnlyByAnOpenSocketThatSaysTheBotStopped() {
        val here = RoomUiState(bot = following, banner = RoomBanner.None)
        assertFalse(AppMute.mustClear(here))
        assertTrue(AppMute.mustClear(here.copy(bot = following.copy(following = false))))
        assertTrue(AppMute.mustClear(here.copy(bot = null)))
        assertTrue(AppMute.mustClear(here.copy(bot = following.copy(room = "OTHER")), currentRoom = "R"))
        // A reconnect, or the wait for the first state, is not a definitive stop.
        assertFalse(AppMute.mustClear(RoomUiState(bot = null, banner = RoomBanner.Reconnecting)))
        assertFalse(AppMute.mustClear(RoomUiState(bot = null, banner = RoomBanner.Connecting)))
    }

    @Test fun requestIsRefusedOutsideARoomOrWithoutAFollowingBot() {
        assertTrue(AppMute.effective(true, inRoom = true, bot = following))
        assertFalse(AppMute.effective(true, inRoom = false, bot = following))
        assertFalse(AppMute.effective(true, inRoom = true, bot = null))
        assertFalse(AppMute.effective(false, inRoom = true, bot = following))
    }
}
