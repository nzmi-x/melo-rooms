/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** A player whose position runs with the (virtual) clock, so convergence can be measured. */
private class SimPlayer(private val clock: () -> Long) : RoomMediaPlayer {
    var mediaId: String? = null
    private var base = 0L
    private var since = 0L
    private var playing = false
    private var speed = 1f
    val loads = mutableListOf<String>()

    private fun pos(): Long = if (playing) base + ((clock() - since) * speed).toLong() else base
    private fun rebase() { base = pos(); since = clock() }

    override fun currentPositionMs(): Long? = mediaId?.let { pos() }
    override fun isBuffering() = false
    override fun seekToMs(positionMs: Long) { base = positionMs; since = clock() }
    override fun setSpeed(speed: Float) { rebase(); this.speed = speed }
    override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) {
        mediaId = track.mediaId; loads += track.mediaId; base = startMs; since = clock(); playing = play; speed = 1f
    }
    override fun setPlaying(playing: Boolean) { rebase(); this.playing = playing }
    override fun isPlaying() = playing
    override fun currentMediaId() = mediaId
}

@OptIn(ExperimentalCoroutinesApi::class)
class RoomPlaybackEngineTest {
    private val t1 = TrackRef("qobuz:1", 200_000, title = "One", artist = "A")
    private val t2 = TrackRef("qobuz:2", 200_000, title = "Two", artist = "A")
    private val bad = TrackRef("nowhere:9", 200_000, title = "Ghost", artist = "A")

    private class Peer(val client: RoomClient, val engine: RoomPlaybackEngine, val player: SimPlayer)

    private val resolver = RoomTrackResolver { t ->
        if (t.key.startsWith("nowhere")) null else ResolvedTrack("addon:origin:${t.key}", t.title.orEmpty(), t.artist.orEmpty())
    }

    /** [skewMs]: how far this phone's clock is from the server's. */
    private fun TestScope.peer(server: FakeSessionServer, name: String, skewMs: Long = 0, scope: CoroutineScope = backgroundScope): Peer {
        val clock = { testScheduler.currentTime + skewMs }
        val client = RoomClient(scope, "wss://h", "ROOM", name, "id-$name", server.connector, clock = clock)
        val player = SimPlayer(clock)
        val engine = RoomPlaybackEngine(scope, client, player, resolver, clock)
        engine.start()
        return Peer(client, engine, player)
    }

    private fun TestScope.server() = FakeSessionServer({ testScheduler.currentTime }, roomName = "Friday")

    @Test fun hostPlayingStartsTheSameTrackOnBothAndPositionsConverge() = runTest {
        val server = server()
        val host = peer(server, "host")
        val guest = peer(server, "guest", skewMs = 700)
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1, t2)))
        host.engine.transport(Play(0))
        advanceTimeBy(6_000); runCurrent()
        assertEquals("addon:origin:qobuz:1", host.player.mediaId)
        assertEquals("addon:origin:qobuz:1", guest.player.mediaId)
        assertTrue(host.player.isPlaying() && guest.player.isPlaying())
        val gap = abs(host.player.currentPositionMs()!! - guest.player.currentPositionMs()!!)
        assertTrue("positions differ by $gap ms", gap < 250)
    }

    @Test fun hostSkipSwitchesBoth() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest", skewMs = -400)
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1, t2))); host.engine.transport(Play(0))
        advanceTimeBy(4_000); runCurrent()
        host.engine.transport(Skip)
        advanceTimeBy(4_000); runCurrent()
        assertEquals("addon:origin:qobuz:2", host.player.mediaId)
        assertEquals("addon:origin:qobuz:2", guest.player.mediaId)
        assertTrue(abs(host.player.currentPositionMs()!! - guest.player.currentPositionMs()!!) < 250)
        assertTrue(guest.player.currentPositionMs()!! in 3_000..6_000) // restarted, not carried over
    }

    @Test fun hostPausePausesBothAndResumeContinues() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest")
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1))); host.engine.transport(Play(0))
        advanceTimeBy(5_000); runCurrent()
        host.engine.transport(Pause)
        advanceTimeBy(3_000); runCurrent()
        assertFalse(host.player.isPlaying()); assertFalse(guest.player.isPlaying())
        val frozen = guest.player.currentPositionMs()!!
        advanceTimeBy(5_000); runCurrent()
        assertEquals(frozen, guest.player.currentPositionMs()!!)
        assertTrue(abs(host.player.currentPositionMs()!! - frozen) < 250)
        host.engine.transport(Resume)
        advanceTimeBy(5_000); runCurrent()
        assertTrue(host.player.isPlaying() && guest.player.isPlaying())
        assertTrue(abs(host.player.currentPositionMs()!! - guest.player.currentPositionMs()!!) < 250)
    }

    @Test fun hostSeekMovesBoth() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest", skewMs = 250)
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1))); host.engine.transport(Play(0))
        advanceTimeBy(3_000); runCurrent()
        host.engine.transport(Seek(120_000))
        advanceTimeBy(3_000); runCurrent()
        assertTrue(guest.player.currentPositionMs()!! in 121_000..125_000)
        assertTrue(abs(host.player.currentPositionMs()!! - guest.player.currentPositionMs()!!) < 250)
    }

    @Test fun aJoinerEnteringMidTrackSeeksToTheRightPosition() = runTest {
        val server = server()
        val host = peer(server, "host")
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1))); host.engine.transport(Play(0))
        advanceTimeBy(42_000); runCurrent()
        val late = peer(server, "late", skewMs = 1_300)
        advanceTimeBy(3_000); runCurrent()
        assertEquals("addon:origin:qobuz:1", late.player.mediaId)
        assertTrue(late.player.isPlaying())
        val gap = abs(host.player.currentPositionMs()!! - late.player.currentPositionMs()!!)
        assertTrue("late joiner is $gap ms off", gap < 250)
        assertTrue(late.player.currentPositionMs()!! > 44_000)
        assertEquals(1, late.player.loads.size) // later join/leave broadcasts did not reload it
    }

    @Test fun anUnresolvableTrackIsSkippedLocallyAndTheRoomLivesOn() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest")
        runCurrent()
        host.engine.transport(QueueAdd(listOf(bad, t2))); host.engine.transport(Play(0))
        advanceTimeBy(3_000); runCurrent()
        assertNull(guest.player.mediaId)
        assertEquals("Ghost", guest.engine.ui.value.skippedTitle)
        assertEquals("Ghost", host.engine.ui.value.skippedTitle)
        assertTrue(guest.client.state.value.connected)
        assertEquals(2, server.memberCount)

        host.engine.transport(Skip)
        advanceTimeBy(4_000); runCurrent()
        assertEquals("addon:origin:qobuz:2", guest.player.mediaId)
        assertNull(guest.engine.ui.value.skippedTitle)
        assertTrue(abs(host.player.currentPositionMs()!! - guest.player.currentPositionMs()!!) < 250)
    }

    @Test fun onlyTheHostActsLocallyOnItsOwnTransport() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest")
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1))); host.engine.transport(Play(0))
        advanceTimeBy(3_000); runCurrent()
        guest.engine.transport(Pause) // the server refuses a non-host
        runCurrent()
        assertTrue(guest.player.isPlaying()) // not acted on locally
        assertTrue(host.player.isPlaying()) // and the room did not pause
        assertEquals("not_host", guest.client.state.value.lastError?.code)
    }

    @Test fun membersAndTitleComeFromTheFullStateBroadcasts() = runTest {
        val server = server()
        val host = peer(server, "host")
        runCurrent()
        advanceTimeBy(2_500); runCurrent()
        assertEquals(listOf("host"), host.engine.ui.value.members.map { it.name })
        assertEquals("Friday", host.engine.ui.value.title)
        val guest = peer(server, "guest")
        advanceTimeBy(2_500); runCurrent()
        assertEquals(listOf("host", "guest"), host.engine.ui.value.members.map { it.name })
        assertEquals(listOf("host", "guest"), guest.engine.ui.value.members.map { it.name })
        assertEquals("host", guest.engine.ui.value.hostName)
        guest.engine.leave()
        advanceTimeBy(2_500); runCurrent()
        assertEquals(listOf("host"), host.engine.ui.value.members.map { it.name })
    }

    @Test fun theQueueIsMirroredForTheQueueList() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest")
        runCurrent()
        host.engine.transport(QueueAdd(listOf(t1, t2)))
        advanceTimeBy(2_500); runCurrent()
        assertEquals(listOf("qobuz:1", "qobuz:2"), guest.engine.ui.value.queue.map { it.key })
    }

    @Test fun aRemoveBelowTheCurrentIndexKeepsTheLoadedTrack() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest")
        runCurrent()
        val t3 = TrackRef("qobuz:3", 200_000, title = "Three", artist = "A")
        host.engine.transport(QueueAdd(listOf(t1, t2, t3))); host.engine.transport(Play(1))
        advanceTimeBy(3_000); runCurrent()
        assertEquals("addon:origin:qobuz:2", guest.player.mediaId)
        host.engine.transport(QueueRemove(0))
        advanceTimeBy(3_000); runCurrent()
        // The server moved the index to 0 with the queue; the track that was playing is still the one loaded, once.
        assertEquals(0, guest.client.state.value.index)
        assertEquals(listOf("addon:origin:qobuz:2"), guest.player.loads)
        assertEquals(listOf("addon:origin:qobuz:2"), host.player.loads)
        assertEquals("addon:origin:qobuz:2", guest.player.mediaId)
    }
}
