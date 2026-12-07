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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-wide player: what the listener does anywhere in the app, and what the room engine does to it, both reported as events. */
private class AppPlayer(private val clock: () -> Long, private val startWith: List<LocalEvent> = emptyList()) : RoomMediaPlayer {
    val bus = MutableSharedFlow<LocalEvent>(extraBufferCapacity = 64)
    /** What the player reports the moment it is listened to (the poller's first sight of what already plays). */
    override val events get() = kotlinx.coroutines.flow.flow { startWith.forEach { emit(it) }; bus.collect { emit(it) } }
    var mediaId: String? = null
    private var base = 0L
    private var since = 0L
    private var playing = false
    private fun pos() = if (playing) base + (clock() - since) else base

    override fun currentPositionMs(): Long? = mediaId?.let { pos() }
    override fun isBuffering() = false
    override fun setSpeed(speed: Float) = Unit
    override fun currentMediaId() = mediaId
    override fun isPlaying() = playing

    // Engine-driven: the real player reports these too.
    override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) {
        mediaId = track.mediaId; base = startMs; since = clock(); playing = play
        bus.tryEmit(LocalEvent.ItemStarted(LocalTrack(track.mediaId, track.title, track.artist, durationMs = track.durationMs)))
        bus.tryEmit(LocalEvent.Playing(play))
        bus.tryEmit(LocalEvent.Seeked(startMs))
    }
    override fun setPlaying(playing: Boolean) { base = pos(); since = clock(); this.playing = playing; bus.tryEmit(LocalEvent.Playing(playing)) }
    override fun seekToMs(positionMs: Long) { base = positionMs; since = clock(); bus.tryEmit(LocalEvent.Seeked(positionMs)) }

    // Listener-driven, from anywhere in the app.
    fun userPlays(track: LocalTrack, atMs: Long = 0) {
        mediaId = track.mediaId; base = atMs; since = clock(); playing = true
        bus.tryEmit(LocalEvent.ItemStarted(track)); bus.tryEmit(LocalEvent.Playing(true))
    }
    fun userPause() = setPlaying(false)
    fun userResume() = setPlaying(true)
    fun userSeek(ms: Long) = seekToMs(ms)
}

@OptIn(ExperimentalCoroutinesApi::class)
class RoomMirrorTest {
    private val ytm1 = LocalTrack("ytm://track/aaa", "One", "A", durationMs = 200_000)
    private val ytm2 = LocalTrack("ytm://track/bbb", "Two", "A", durationMs = 180_000)

    private class Peer(val client: RoomClient, val engine: RoomPlaybackEngine, val player: AppPlayer, val sent: MutableList<ClientMessage>)

    private val resolver = RoomTrackResolver { t -> ResolvedTrack("addon:origin:${t.key}", t.title.orEmpty(), t.artist.orEmpty(), durationMs = t.durationMs) }

    private fun TestScope.peer(server: FakeSessionServer, name: String, startWith: List<LocalEvent> = emptyList()): Peer {
        val sent = mutableListOf<ClientMessage>()
        val recording = RoomConnector { url, block ->
            server.connector.connect(url) { s ->
                block(object : RoomSession {
                    override suspend fun send(text: String) {
                        runCatching { RoomJson.json.decodeFromString(ClientMessage.serializer(), text) }.getOrNull()
                            ?.takeIf { it !is Ping && it !is Hello }?.let { sent += it }
                        s.send(text)
                    }
                    override suspend fun receive(onText: suspend (String) -> Unit) = s.receive(onText)
                })
            }
        }
        val clock = { testScheduler.currentTime }
        val client = RoomClient(backgroundScope, "wss://h", "ROOM", name, "id-$name", recording, clock = clock)
        val player = AppPlayer(clock, startWith)
        val engine = RoomPlaybackEngine(backgroundScope, client, player, resolver, clock)
        engine.start()
        return Peer(client, engine, player, sent)
    }

    private fun TestScope.server() = FakeSessionServer({ testScheduler.currentTime })
    private fun TestScope.settle(ms: Long = 2_000) { advanceTimeBy(ms); runCurrent() }
    private fun Peer.types() = sent.map { it::class.simpleName }

    @Test fun startingATrackOutsideTheRoomScreenAddsAndPlaysIt() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle()
        assertEquals(listOf("QueueAdd", "Play"), host.types())
        assertEquals("ytm://track/aaa", (host.sent[0] as QueueAdd).tracks.single().key)
        assertEquals("One", (host.sent[0] as QueueAdd).tracks.single().title)
        assertEquals(Play(0), host.sent[1])
        assertEquals(0, host.client.state.value.index)
        assertTrue(host.client.state.value.playing)
    }

    @Test fun joiningWhileASongPlaysSendsAddAndPlayOnce() = runTest {
        val server = server()
        // The player reports the song that was already playing as soon as it is listened to, before the room's state arrives.
        val host = peer(server, "host", startWith = listOf(LocalEvent.ItemStarted(ytm1), LocalEvent.Playing(true)))
        settle()
        assertEquals(listOf("QueueAdd", "Play"), host.types())
        assertEquals(0, host.client.state.value.index)
    }

    @Test fun playingTrueWithAnEmptyRoomQueueAndAKnownTrackSendsAddAndPlay() = runTest {
        val server = server()
        // The player reported the item but not that it plays (and never again): the item start alone sends nothing.
        val host = peer(server, "host", startWith = listOf(LocalEvent.ItemStarted(ytm1), LocalEvent.Playing(false)))
        settle()
        assertTrue(host.sent.isEmpty())
        host.player.bus.tryEmit(LocalEvent.Playing(true)); settle()
        assertEquals(listOf("QueueAdd", "Play"), host.types())
        assertEquals(listOf(ytm1.mediaId), host.client.state.value.queue.map { it.key })
    }

    @Test fun adoptingATrackPartWayInSendsAddPlayThenSeekInThatOrder() = runTest {
        val server = server()
        val host = peer(server, "host", startWith = listOf(LocalEvent.ItemStarted(ytm1, 90_000), LocalEvent.Playing(true)))
        settle()
        assertEquals(listOf("QueueAdd", "Play", "Seek"), host.types())
        assertEquals(Seek(90_000), host.sent[2])
    }

    @Test fun adoptingNearTheStartSendsNoSeek() = runTest {
        val server = server()
        val host = peer(server, "host", startWith = listOf(LocalEvent.ItemStarted(ytm1, 300), LocalEvent.Playing(true)))
        settle()
        assertEquals(listOf("QueueAdd", "Play"), host.types())
    }

    @Test fun firstSightAndTheStateTimeAdoptionTogetherSendOneAddOnePlayOneSeek() = runTest {
        val server = server()
        val host = peer(server, "host", startWith = listOf(LocalEvent.ItemStarted(ytm1, 90_000), LocalEvent.Playing(true)))
        settle(5_000)
        assertEquals(1, host.sent.count { it is QueueAdd })
        assertEquals(1, host.sent.count { it is Play })
        assertEquals(1, host.sent.count { it is Seek })
    }

    @Test fun bothPathsTogetherSendExactlyOneAddAndOnePlay() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.bus.tryEmit(LocalEvent.ItemStarted(ytm1)); host.player.bus.tryEmit(LocalEvent.Playing(true)); settle()
        assertEquals(1, host.sent.count { it is QueueAdd })
        assertEquals(1, host.sent.count { it is Play })
    }

    @Test fun aPlayingEventWithNoKnownLocalTrackSendsNothing() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.bus.tryEmit(LocalEvent.Playing(true)); settle()
        assertTrue(host.sent.isEmpty())
    }

    @Test fun anAddonRowIsKeyedByItsOwnTrackId() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(LocalTrack("addon:qobuz:123", "Q", "A", durationMs = 100_000)); settle()
        assertEquals("123", (host.sent[0] as QueueAdd).tracks.single().key)
    }

    @Test fun pauseResumeSeekAndSkipEachMirrorOnce() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle(); host.sent.clear()

        host.player.userPause(); settle()
        assertEquals(listOf<ClientMessage>(Pause), host.sent); host.sent.clear()

        host.player.userResume(); settle()
        assertEquals(listOf<ClientMessage>(Resume), host.sent); host.sent.clear()

        host.player.userSeek(90_000); settle()
        assertEquals(listOf<ClientMessage>(Seek(90_000)), host.sent); host.sent.clear()

        host.player.userPlays(ytm2); settle() // next
        assertEquals(listOf("QueueAdd", "Play"), host.types()); host.sent.clear()
        assertEquals(1, host.client.state.value.index)

        host.player.userPlays(ytm1); settle() // previous: already queued at 0
        assertEquals(listOf<ClientMessage>(Play(0)), host.sent)
    }

    @Test fun aSeekWithinASecondOfTheRoomIsNotSent() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle(); host.sent.clear()
        val here = host.player.currentPositionMs()!!
        host.player.userSeek(here + 500); settle(0)
        assertTrue(host.sent.none { it is Seek })
    }

    @Test fun theSameItemStartingTwiceInASecondSendsOnePlay() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); runCurrent()
        host.player.userPlays(ytm1); settle()
        assertEquals(1, host.sent.count { it is Play })
        assertEquals(1, host.sent.count { it is QueueAdd })
    }

    @Test fun aKeyAlreadyAtTheRoomIndexIsNotAddedAgain() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle(); host.sent.clear()
        advanceTimeBy(5_000); runCurrent() // outside the dedupe window
        host.player.userPlays(ytm1); settle()
        assertTrue(host.sent.isEmpty())
    }

    @Test fun applyingTheRoomsStateSendsNothing() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest"); runCurrent()
        host.engine.transport(QueueAdd(listOf(TrackRef("k1", 200_000, title = "One"), TrackRef("k2", 200_000, title = "Two"))))
        host.engine.transport(Play(0)); settle(4_000)
        host.sent.clear(); guest.sent.clear()
        // The screen controls act on the player here and are answered by the room: no second command from the mirror.
        host.engine.transport(Pause); settle(3_000)
        host.engine.transport(Resume); settle(3_000)
        host.engine.transport(Seek(60_000)); settle(3_000)
        host.engine.transport(Skip); settle(4_000)
        assertEquals(listOf<ClientMessage>(Pause, Resume, Seek(60_000), Skip), host.sent)
        assertEquals("addon:origin:k2", host.player.mediaId) // and the engine loaded the next track (the echo of that load sent nothing)
        assertTrue(guest.sent.isEmpty())
    }

    @Test fun aGuestsPlaybackSendsNothing() = runTest {
        val server = server()
        val host = peer(server, "host"); val guest = peer(server, "guest"); runCurrent()
        guest.player.userPlays(ytm1); guest.player.userPause(); guest.player.userResume(); guest.player.userSeek(50_000)
        settle()
        assertTrue(guest.sent.isEmpty())
        assertTrue(host.client.state.value.queue.isEmpty())
    }

    @Test fun leavingStopsMirroring() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle(); host.sent.clear()
        host.engine.leave()
        host.player.userPlays(ytm2); host.player.userPause(); host.player.userSeek(70_000); settle()
        assertTrue(host.sent.isEmpty())
        assertEquals("ytm://track/bbb", host.player.mediaId) // local playback untouched
    }

    @Test fun anInsertedQueueItemIsAddedAndARemovedOneIsRemoved() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle()
        host.player.bus.tryEmit(LocalEvent.QueueChanged(listOf(ytm1), ytm1.mediaId)); runCurrent()
        host.sent.clear()
        host.player.bus.tryEmit(LocalEvent.QueueChanged(listOf(ytm1, ytm2), ytm1.mediaId)); settle()
        assertEquals(listOf<ClientMessage>(QueueAdd(listOf(ytm2.ref()))), host.sent); host.sent.clear()
        host.player.bus.tryEmit(LocalEvent.QueueChanged(listOf(ytm1), ytm1.mediaId)); settle()
        assertEquals(listOf<ClientMessage>(QueueRemove(1)), host.sent)
    }

    @Test fun aReplacedQueueIsNotATearDownOfTheRoomsQueue() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1); settle()
        host.player.bus.tryEmit(LocalEvent.QueueChanged(listOf(ytm1), ytm1.mediaId)); runCurrent()
        host.sent.clear()
        host.player.bus.tryEmit(LocalEvent.QueueChanged(listOf(ytm2), ytm2.mediaId)); settle()
        assertTrue(host.sent.none { it is QueueRemove })
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class RoomMirrorStatsTest {
    @Test fun countsEventsSeenAndCommandsSentAndNamesTheLast() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime })
        val clock = { testScheduler.currentTime }
        val client = RoomClient(backgroundScope, "wss://h", "ROOM", "host", "id-host", server.connector, clock = clock)
        val bus = MutableSharedFlow<LocalEvent>(extraBufferCapacity = 8)
        val mirror = RoomPlaybackMirror(backgroundScope, client, bus, PlaybackEcho(clock), { null }, clock)
        client.start(); mirror.start(); runCurrent()
        bus.tryEmit(LocalEvent.ItemStarted(LocalTrack("ytm://track/z", "Z", "A", durationMs = 1000))); advanceTimeBy(500); runCurrent()
        assertEquals(1, mirror.stats.value.seen)
        assertEquals("ItemStarted", mirror.stats.value.last)
        assertEquals(2, mirror.stats.value.sent) // queue.add, then play
        bus.tryEmit(LocalEvent.Playing(true)); runCurrent()
        assertEquals(2, mirror.stats.value.seen)
        assertEquals("Playing", mirror.stats.value.last)
    }

    @Test fun aGuestSeesEventsButSendsNothing() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime })
        val clock = { testScheduler.currentTime }
        val host = RoomClient(backgroundScope, "wss://h", "ROOM", "host", "id-host", server.connector, clock = clock)
        val guest = RoomClient(backgroundScope, "wss://h", "ROOM", "guest", "id-guest", server.connector, clock = clock)
        val bus = MutableSharedFlow<LocalEvent>(extraBufferCapacity = 8)
        val mirror = RoomPlaybackMirror(backgroundScope, guest, bus, PlaybackEcho(clock), { null }, clock)
        host.start(); runCurrent(); guest.start(); mirror.start(); runCurrent()
        bus.tryEmit(LocalEvent.Playing(false)); bus.tryEmit(LocalEvent.Seeked(5000)); runCurrent()
        assertEquals(MirrorStats(sent = 0, seen = 2, last = "Seeked"), mirror.stats.value)
    }
}
