/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scrobbling and Discord presence follow the service player's media-item changes, and the room
 * drives that same player. So "one play" means: exactly one item load per track change, and
 * seeks (drift correction, a restart of the same track, a reconnect) never load again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomListenEventsTest {
    private val t1 = TrackRef("qobuz:1", 200_000, title = "One", artist = "A", album = "Al", cover = "c")
    private val t2 = TrackRef("qobuz:2", 200_000, title = "Two", artist = "A")

    /** Counts what a media-item listener would see: loads are item changes, seeks are not. */
    private class CountingPlayer(private val clock: () -> Long) : RoomMediaPlayer {
        val loads = mutableListOf<ResolvedTrack>()
        var seeks = 0
        private var id: String? = null
        private var base = 0L; private var since = 0L; private var playing = false
        private fun pos() = if (playing) base + (clock() - since) else base
        override fun currentPositionMs(): Long? = id?.let { pos() }
        override fun isBuffering() = false
        override fun seekToMs(positionMs: Long) { seeks++; base = positionMs; since = clock() }
        override fun setSpeed(speed: Float) = Unit
        override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) { id = track.mediaId; loads += track; base = startMs; since = clock(); playing = play }
        override fun setPlaying(playing: Boolean) { base = pos(); since = clock(); this.playing = playing }
        override fun isPlaying() = playing
        override fun currentMediaId() = id
    }

    /** A connector the test feeds frames into, so odd server sequences can be replayed. */
    private class Scripted : RoomConnector {
        val frames = Channel<String>(Channel.UNLIMITED)
        fun trySend(text: String) = frames.trySend(text)
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            block(object : RoomSession {
                override suspend fun send(text: String) = Unit
                override suspend fun receive(onText: suspend (String) -> Unit) { for (f in frames) onText(f) }
            })
        }
    }

    private fun state(queue: List<TrackRef>, index: Int, playing: Boolean = true, at: Long, positionMs: Long = 0) =
        RoomJson.json.encodeToString(ServerMessage.serializer(), StateMessage(
            queue = queue, index = index, playing = playing, positionMs = positionMs, at = at, serverTime = at,
            hostId = "h", members = listOf(Member("h", "host"), Member("me", "me")), you = "me",
        ))

    private fun TestScope.rig(): Triple<Scripted, CountingPlayer, RoomPlaybackEngine> {
        val clock = { testScheduler.currentTime }
        val connector = Scripted()
        val client = RoomClient(backgroundScope, "wss://h", "R", "me", "me", connector, clock = clock)
        val player = CountingPlayer(clock)
        val resolver = RoomTrackResolver { ResolvedTrack("addon:o:${it.key}", it.title.orEmpty(), it.artist.orEmpty()) }
        val engine = RoomPlaybackEngine(backgroundScope, client, player, resolver, clock)
        engine.start()
        return Triple(connector, player, engine)
    }

    @Test fun eachTrackChangeIsOneLoadAndTheLoadedItemCarriesTheTrackMetadata() = runTest {
        val (frames, player, _) = rig(); runCurrent()
        frames.trySend(state(listOf(t1, t2), 0, at = 0)); runCurrent()
        frames.trySend(RoomJson.json.encodeToString(ServerMessage.serializer(), TrackMessage(t2, 1, at = 1_000))); runCurrent()
        assertEquals(listOf("addon:o:qobuz:1", "addon:o:qobuz:2"), player.loads.map { it.mediaId })
        // The item the app builds from it (title/artist/album/cover/length) is the one a normal queue entry gets.
        val music = RoomMedia.musicOf(ResolvedTrack("addon:o:qobuz:1", "One", "A", "Al", "c", 200_000))
        assertEquals("One", music.title); assertEquals("A", music.subtitle); assertEquals("Al", music.album)
        assertEquals("c", music.imageUrl); assertEquals(200_000, music.durationMs); assertEquals("addon:o:qobuz:1", music.id)
    }

    @Test fun driftCorrectionSeeksAndNeverLoadsAgain() = runTest {
        val (frames, player, engine) = rig(); runCurrent()
        frames.trySend(state(listOf(t1), 0, at = 0)); runCurrent()
        assertEquals(1, player.loads.size)
        // The room timeline says we are 5 s in while the player has barely moved: far past the seek threshold.
        frames.trySend(state(listOf(t1), 0, at = testScheduler.currentTime, positionMs = 5_000 + 60_000)); runCurrent()
        advanceTimeBy(RoomController.TICK_MS * 3); runCurrent()
        assertTrue("drift should have been corrected with a seek", player.seeks > 0)
        assertEquals(1, player.loads.size)
        engine.leave()
    }

    @Test fun theSameTrackStartedAgainOrAReconnectSnapshotIsNotASecondPlay() = runTest {
        val (frames, player, _) = rig(); runCurrent()
        frames.trySend(state(listOf(t1), 0, at = 0)); runCurrent()
        frames.trySend(RoomJson.json.encodeToString(ServerMessage.serializer(), TrackMessage(t1, 0, at = 500))); runCurrent() // restart
        frames.trySend(state(listOf(t1), 0, at = 600)); runCurrent() // snapshot after a reconnect
        assertEquals(1, player.loads.size)
    }

    @Test fun aTransientEmptySnapshotDoesNotReloadTheSameTrack() = runTest {
        val (frames, player, _) = rig(); runCurrent()
        frames.trySend(state(listOf(t1), 0, at = 0)); runCurrent()
        frames.trySend(state(emptyList(), 0, at = 100)); runCurrent() // what the live server sends right after queue.add
        frames.trySend(state(listOf(t1), 0, at = 200)); runCurrent()
        assertEquals(1, player.loads.size)
        assertEquals("addon:o:qobuz:1", player.currentMediaId())
        assertTrue(player.isPlaying())
    }
}
