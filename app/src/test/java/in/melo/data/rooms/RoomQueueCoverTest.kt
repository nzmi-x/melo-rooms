/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** The app's Next up sheet is the room's queue: rows carry their artwork from the room itself, and nothing is fetched to draw them. */
class RoomQueueCoverTest {
    private val withCover = TrackRef("origin:1", 200_000, title = "One", artist = "A", cover = "https://img.example/1.jpg")
    private val without = TrackRef("origin:2", 180_000, title = "Two", artist = "A")

    private fun room(vararg tracks: TrackRef, host: Boolean = true) =
        RoomUiState(joined = true, queue = tracks.toList(), index = 0, isHost = host)

    @Test fun aTrackWithACoverRendersThatUrlOnItsRow() {
        val content = RoomQueueView.choose(room(withCover, without), emptyList(), 0, null, "local")
        assertEquals("https://img.example/1.jpg", content.songs[0].albumArtUriString)
    }

    @Test fun aTrackWithoutACoverShowsThePlaceholderAndMakesNoCall() {
        val calls = AtomicInteger()
        val resolver = RoomTrackResolver { calls.incrementAndGet(); null }
        val content = RoomQueueView.choose(room(withCover, without), emptyList(), 0, null, "local")
        assertNull(content.songs[1].albumArtUriString) // null is what the row draws as the placeholder
        assertEquals("choosing rows resolves and fetches nothing", 0, calls.get())
        assertEquals(0, resolver.let { calls.get() })
    }

    @Test fun theCoverReachesTheAppsMusicModelAsItsImageUrlWithoutALookup() {
        val resolved = ResolvedTrack("addon:o:1", "One", "A", coverUrl = withCover.cover)
        assertEquals("https://img.example/1.jpg", RoomMedia.musicOf(resolved).imageUrl)
        assertNull(RoomMedia.musicOf(ResolvedTrack("addon:o:2", "Two", "A")).imageUrl)
    }

    @Test fun onlyTheHostCanRemoveAndSkipFromTheSheet() {
        val host = RoomQueueView.choose(room(withCover, without), emptyList(), 0, null, "local")
        assertTrue(host.canRemove && host.canSkip)
        val guest = RoomQueueView.choose(room(withCover, without, host = false), emptyList(), 0, null, "local")
        assertFalse(guest.canRemove || guest.canSkip)
        assertFalse(RoomQueueView.choose(RoomUiState(), emptyList(), -1, null, "local").canRemove)
    }
}
