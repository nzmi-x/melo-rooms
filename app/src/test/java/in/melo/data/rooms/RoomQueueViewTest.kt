/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import `in`.melo.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomQueueViewTest {
    private val local = listOf(Song("local:1", "Mine", "Me"), Song("local:2", "Mine 2", "Me"))
    private val a = TrackRef("qobuz:1", 1000, title = "A", artist = "X")
    private val b = TrackRef("qobuz:2", 2000, title = "B", artist = "Y")

    private fun choose(room: RoomUiState) = RoomQueueView.choose(room, local, 1, "local:2", "My playlist")

    @Test fun outsideARoomTheLocalQueueIsShownUntouched() {
        val c = choose(RoomUiState(joined = false, queue = listOf(a)))
        assertSame(local, c.songs)
        assertEquals(1, c.currentIndex); assertEquals("local:2", c.currentSongId); assertEquals("My playlist", c.sourceName)
        assertFalse(c.readOnly); assertFalse(c.canSkip); assertFalse(c.fromRoom)
    }

    @Test fun insideARoomTheSheetShowsTheRoomQueueReadOnly() {
        val c = choose(RoomUiState(joined = true, title = "Friday", queue = listOf(a, b), index = 0, isHost = false))
        assertEquals(listOf("A", "B"), c.songs.map { it.title })
        assertEquals(listOf("room:qobuz:1", "room:qobuz:2"), c.songs.map { it.id })
        assertEquals(0, c.currentIndex); assertEquals("room:qobuz:1", c.currentSongId); assertEquals("Friday", c.sourceName)
        assertTrue(c.readOnly && c.fromRoom)
        assertFalse(c.canSkip) // a guest only reads
    }

    @Test fun onlyTheHostGetsSkipAndNotOnTheLastTrack() {
        val room = RoomUiState(joined = true, queue = listOf(a, b), index = 0, isHost = true)
        assertTrue(choose(room).canSkip)
        assertFalse(choose(room.copy(index = 1)).canSkip)
    }

    @Test fun leavingGoesBackToTheSameLocalListInstance() {
        val inRoom = choose(RoomUiState(joined = true, queue = listOf(a), index = 0))
        val left = choose(RoomUiState())
        assertTrue(inRoom.fromRoom)
        assertSame(local, left.songs)
        assertEquals(2, local.size) // never modified
    }
}
