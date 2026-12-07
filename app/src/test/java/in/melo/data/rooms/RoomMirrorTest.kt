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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app-wide player: what the listener does anywhere in the app, and what the room engine does to it, both reported as events. */
private class AppPlayer(private val clock: () -> Long, private val startWith: List<LocalEvent> = emptyList()) : RoomMediaPlayer {
    val bus = MutableSharedFlow<LocalEvent>(extraBufferCapacity = 64)
    /** What the player reports the moment it is listened to (the poller's first sight of what already plays). */
    override val events get() = kotlinx.coroutines.flow.flow { startWith.forEach { emit(it) }; bus.collect { emit(it) } }
    var mediaId: String? = null
    val loads = mutableListOf<String>()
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
        mediaId = track.mediaId; loads += track.mediaId; base = startMs; since = clock(); playing = play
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

    private val resolver = RoomTrackResolver { t -> ResolvedTrack("addon:origin:${t.key}", t.title.orEmpty(), t.artist.orEmpty(), durationMs = t.durationMs ?: 0L) }

    private fun TestScope.peer(server: FakeSessionServer, name: String, startWith: List<LocalEvent> = emptyList(), matcher: RoomKeyMatcher = RoomKeyMatcher { null }): Peer {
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
        val engine = RoomPlaybackEngine(backgroundScope, client, player, resolver, clock, matcher = matcher)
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

    @Test fun theArtworkOfAWebItemTravelsWithTheQueueAdd() = runTest {
        val server = server(); val host = peer(server, "host"); runCurrent()
        host.player.userPlays(ytm1.copy(cover = "https://img.example/a.jpg")); settle()
        assertEquals("https://img.example/a.jpg", (host.sent[0] as QueueAdd).tracks.single().cover)
        assertEquals("https://img.example/a.jpg", host.client.state.value.queue.single().cover)
    }

    @Test fun aDeviceFileArtworkIsNotSentAndNoCoverMeansNone() {
        assertEquals(null, ytm1.copy(cover = "content://media/external/albumart/7").ref("k:1").cover)
        assertEquals(null, ytm1.copy(cover = "file:///sdcard/a.jpg").ref("k:1").cover)
        assertEquals(null, ytm1.ref("k:1").cover)
        assertEquals("http://img.example/a.jpg", ytm1.copy(cover = " http://img.example/a.jpg ").ref("k:1").cover)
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
        assertEquals("qobuz:123", (host.sent[0] as QueueAdd).tracks.single().key)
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
        assertEquals(listOf<ClientMessage>(QueueAdd(listOf(ytm2.ref(ytm2.mediaId)))), host.sent); host.sent.clear()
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

@OptIn(ExperimentalCoroutinesApi::class)
class RoomKeyMatchTest {
    private val yt = LocalTrack("ytm://track/aaa", "There She Goes", "The La's", durationMs = 160_000)
    private val resolver = RoomTrackResolver { t -> if (t.key.startsWith("ytm:")) null else ResolvedTrack("addon:origin:${t.key}", t.title.orEmpty(), t.artist.orEmpty(), durationMs = t.durationMs ?: 0L) }

    private class Peer(val client: RoomClient, val engine: RoomPlaybackEngine, val player: AppPlayer, val sent: MutableList<ClientMessage>)

    private fun TestScope.peer(server: FakeSessionServer = FakeSessionServer({ testScheduler.currentTime }), matcher: RoomKeyMatcher): Peer {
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
        val client = RoomClient(backgroundScope, "wss://h", "ROOM", "host", "id-host", recording, clock = clock)
        val player = AppPlayer(clock)
        val engine = RoomPlaybackEngine(backgroundScope, client, player, resolver, clock, matcher = matcher)
        engine.start()
        return Peer(client, engine, player, sent)
    }

    private fun TestScope.settle(ms: Long = 2_000) { advanceTimeBy(ms); runCurrent() }

    @Test fun aYoutubeIdIsMatchedAndSentAsTheProviderKey() = runTest {
        var asked: LocalTrack? = null
        val host = peer { asked = it; "qobuz:77" }
        runCurrent(); host.player.userPlays(yt); settle()
        assertEquals("There She Goes", asked?.title)
        assertEquals("qobuz:77", (host.sent.filterIsInstance<QueueAdd>().single()).tracks.single().key)
        assertEquals(1, host.sent.count { it is Play })
    }

    @Test fun theSameIdTwiceAsksOnceForAnAnswerAndForANoAnswer() = runTest {
        var asks = 0
        val matcher = CachingKeyMatcher(backgroundScope, { asks++; if (it.mediaId.endsWith("aaa")) "qobuz:1" else null })
        val host = peer(matcher = matcher); runCurrent()
        val other = LocalTrack("ytm://track/zzz", "Nope", "X", durationMs = 1000)
        host.player.userPlays(yt); settle(); host.player.userPlays(other); settle(5_000)
        host.player.userPlays(yt); settle(5_000); host.player.userPlays(other); settle(5_000)
        assertEquals(2, asks) // one per media id, the miss included
    }

    @Test fun aMissMarksTheKeyUnresolvableAndTheEngineNeverReloadsIt() = runTest {
        val host = peer { null }
        runCurrent(); host.player.userPlays(yt); settle(15_000)
        assertEquals("ytm://track/aaa", (host.sent.filterIsInstance<QueueAdd>().single()).tracks.single().key) // the raw key at least gives the room an entry
        assertTrue(host.player.loads.isEmpty()) // no load, so no retry loop
        assertEquals("ytm://track/aaa", host.player.mediaId) // still its own stream
        assertTrue(host.player.isPlaying())
        assertNull(host.engine.ui.value.skippedTitle)
        assertEquals(1, host.sent.count { it is QueueAdd })
    }

    @Test fun aTransientFailureIsAskedAgainOnTheNextStart() = runTest {
        var asks = 0
        val host = peer { asks++; if (asks == 1) throw MatchUnavailable("HTTP 500") else "qobuz:3" }
        runCurrent(); host.player.userPlays(yt); settle(5_000)
        assertEquals("ytm://track/aaa", host.sent.filterIsInstance<QueueAdd>().single().tracks.single().key) // the room has an entry, the phone its own stream
        host.sent.clear()
        host.player.userPlays(LocalTrack("ytm://track/other", "O", "A", durationMs = 1000)); settle(5_000)
        host.player.userPlays(yt); settle(5_000) // next start of the same item
        assertTrue(asks >= 2)
        assertTrue(host.sent.filterIsInstance<QueueAdd>().any { it.tracks.single().key == "qobuz:3" })
    }

    @Test fun aMatchResultIsNormalisedBeforeUse() = runTest {
        val host = peer { "  Qobuz Hi:12 34 " }
        runCurrent(); host.player.userPlays(yt); settle()
        assertEquals("qobuz-hi:1234", host.sent.filterIsInstance<QueueAdd>().single().tracks.single().key)
    }

    @Test fun aServerErrorFrameMarksTheKeyUnusableAndStopsRetries() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime }).also { it.rejectKey = { k -> k.startsWith("bad:") } }
        val host = peer(server) { if (it.mediaId.endsWith("aaa")) "bad:1" else "good:2" }
        val said = mutableListOf<String>()
        backgroundScope.launch { host.engine.trackRejections.collect { said += it } }
        runCurrent(); host.player.userPlays(yt); settle(4_000)
        assertEquals(1, said.size)
        assertTrue(said.single().startsWith("String should match pattern"))
        assertEquals(1, host.sent.count { it is QueueAdd })
        host.player.userPlays(LocalTrack("ytm://track/other", "O", "A", durationMs = 1000)); settle(4_000)
        host.player.userPlays(yt); settle(6_000) // the refused one again, well outside the dedupe window
        assertEquals(2, host.sent.count { it is QueueAdd }) // only the good one was added; the bad key was never resent
        assertEquals(1, said.size) // and said once
        assertTrue(host.client.state.value.queue.none { it.key == "bad:1" })
    }

    @Test fun aProviderKeyIsSentUnchangedWithoutAsking() = runTest {
        var asks = 0
        val host = peer { asks++; "never" }
        runCurrent(); host.player.userPlays(LocalTrack("addon:qobuz:123", "Q", "A", durationMs = 1000)); settle()
        assertEquals(0, asks)
        assertEquals("qobuz:123", host.sent.filterIsInstance<QueueAdd>().single().tracks.single().key)
    }

    @Test fun localPlaybackKeepsPlayingWhileTheMatchIsPending() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<String?>()
        val host = peer { gate.await() }
        runCurrent(); host.player.userPlays(yt, atMs = 0); settle(3_000)
        assertTrue(host.player.isPlaying())
        assertTrue(host.sent.isEmpty()) // nothing to the room yet
        gate.complete("qobuz:9"); settle()
        assertEquals(listOf("QueueAdd", "Play", "Seek"), host.sent.map { it::class.simpleName }) // 3 s in by now
        assertTrue(host.player.isPlaying())
    }
}

class HttpRoomKeyMatcherTest {
    private val t = LocalTrack("ytm://track/a", "Title", "Artist", durationMs = 123_000, isrc = "GBAAA0000001")
    private fun reply(code: Int, body: String = "{}") = `in`.melo.data.friends.HttpReply(code, body)

    @Test fun postsToTheOriginAddonWithNoDeviceTokenAndReadsTheKey() = kotlinx.coroutines.runBlocking {
        var seen: List<Any?> = emptyList()
        val m = HttpRoomKeyMatcher({ method, url, headers, body -> seen = listOf(method, url, headers, body); reply(200, """{"key":"qobuz:5","quality":"LOSSLESS","matchedBy":"isrc"}""") })
        assertEquals("qobuz:5", m.match(t))
        assertEquals("POST", seen[0])
        assertEquals(`in`.melo.data.addons.AddonPresets.ORIGIN_URL + "/match", seen[1])
        assertEquals(emptyMap<String, String>(), seen[2]) // nothing of ours: no device token to the origin
        val body = kotlinx.serialization.json.Json.parseToJsonElement(seen[3] as String) as kotlinx.serialization.json.JsonObject
        assertEquals("Title", (body["title"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("123000", (body["durationMs"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("GBAAA0000001", (body["isrc"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test fun theAnswerCarriesKeyQualityAndMatchedBy() {
        assertEquals(OriginMatch("k", "LOSSLESS", "title"), HttpRoomKeyMatcher.parse("""{"key":"k","quality":"LOSSLESS","matchedBy":"title"}"""))
        assertEquals(OriginMatch("k"), HttpRoomKeyMatcher.parse("""{"key":"k"}"""))
        assertNull(HttpRoomKeyMatcher.parse("<html>"))
    }

    @Test fun a404IsNoMatchAndEverythingElseIsUnavailable() = kotlinx.coroutines.runBlocking {
        assertNull(HttpRoomKeyMatcher({ _, _, _, _ -> reply(404) }, "https://h").match(t))
        for (code in listOf(500, 502, 429, 401)) {
            val failure = runCatching { HttpRoomKeyMatcher({ _, _, _, _ -> reply(code) }, "https://h").match(t) }.exceptionOrNull()
            assertTrue("HTTP $code", failure is MatchUnavailable)
        }
        assertTrue(runCatching { HttpRoomKeyMatcher({ _, _, _, _ -> error("offline") }, "https://h").match(t) }.exceptionOrNull() is MatchUnavailable)
        assertTrue(runCatching { HttpRoomKeyMatcher({ _, _, _, _ -> reply(200, "<html>") }, "https://h").match(t) }.exceptionOrNull() is MatchUnavailable)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class CachingKeyMatcherTest {
    private val t = LocalTrack("ytm://track/a", "T", "A", durationMs = 1000)

    @Test fun a404IsCachedAsANegative() = runTest {
        var asks = 0
        val m = CachingKeyMatcher(backgroundScope, HttpRoomKeyMatcher({ _, _, _, _ -> asks++; `in`.melo.data.friends.HttpReply(404, "{}") }, "https://h"))
        assertNull(m.match(t)); assertNull(m.match(t))
        assertEquals(1, asks)
    }

    @Test fun a500IsNotCachedAndIsRetriedOnceMore() = runTest {
        var asks = 0
        val m = CachingKeyMatcher(backgroundScope, HttpRoomKeyMatcher({ _, _, _, _ -> asks++; `in`.melo.data.friends.HttpReply(500, "") }, "https://h"))
        assertTrue(runCatching { m.match(t) }.exceptionOrNull() is MatchUnavailable)
        assertTrue(runCatching { m.match(t) }.exceptionOrNull() is MatchUnavailable) // the retry on the next start
        assertEquals(2, asks)
        assertNull(m.match(t)); assertNull(m.match(t)) // then it stops asking
        assertEquals(2, asks)
    }

    @Test fun aFailureThenASuccessReturnsTheKey() = runTest {
        var asks = 0
        val m = CachingKeyMatcher(backgroundScope, HttpRoomKeyMatcher({ _, _, _, _ ->
            if (asks++ == 0) `in`.melo.data.friends.HttpReply(500, "") else `in`.melo.data.friends.HttpReply(200, """{"key":"qobuz:1"}""")
        }, "https://h"))
        assertTrue(runCatching { m.match(t) }.exceptionOrNull() is MatchUnavailable)
        assertEquals("qobuz:1", m.match(t)); assertEquals("qobuz:1", m.match(t))
        assertEquals(2, asks)
    }
}

class RoomKeysTest {
    private fun n(s: String) = RoomKeys.normalize(s)
    @Test fun theSchemeIsLowercased() = assertEquals("youtube:abc", n("YouTube:abc"))
    @Test fun aValidKeyIsUnchanged() { assertEquals("ytm:track:x", n("ytm:track:x")); assertEquals("ytm://track/aaa", n("ytm://track/aaa")) }
    @Test fun aBareIdGetsLocal() = assertEquals("local:abc123", n("abc123"))
    @Test fun spacesAndOddCharactersInTheSchemeAreNormalised() = assertEquals("you-tube-x:abc", n("You Tube.X:abc"))
    @Test fun whitespaceInTheBodyIsDroppedAndTheBodyTrimmed() = assertEquals("qobuz:1234", n("  qobuz:  12 34\t "))
    @Test fun anEmptyBodyStillMatchesThePattern() = assertTrue(Regex("^[a-z0-9_-]+:.+$").matches(n("qobuz:")))
    @Test fun aVeryLongKeyIsCappedAt256() { val k = n("ytm:" + "x".repeat(400)); assertEquals(256, k.length); assertTrue(k.startsWith("ytm:xxx")) }
    @Test fun everyResultMatchesTheServersPattern() {
        val pattern = Regex("^[a-z0-9_-]+:.+$")
        for (raw in listOf("", " ", ":", ":x", "A B:c d", "Ünï:code", "http://x/y z", "a".repeat(500))) assertTrue(raw, pattern.matches(n(raw)))
    }
    @Test fun anAddonRowWithABareTrackIdGetsItsAddonAsScheme() =
        assertEquals("qobuz:123", LocalTrack("addon:qobuz:123").providerKey())
}
