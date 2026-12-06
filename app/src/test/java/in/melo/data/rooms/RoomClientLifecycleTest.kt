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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The socket's lifecycle against a fake websocket: no network, no Android. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomClientLifecycleTest {
    /** One scripted socket per connect; the test pushes frames and can close it from the "server". */
    private class FakeWs : RoomConnector {
        class Conn { val sent = mutableListOf<String>(); val incoming = Channel<String>(Channel.UNLIMITED) }
        val conns = mutableListOf<Conn>()
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            val c = Conn().also { conns += it }
            block(object : RoomSession {
                override suspend fun send(text: String) { c.sent += text }
                override suspend fun receive(onText: suspend (String) -> Unit) { for (f in c.incoming) onText(f) }
            })
        }
        fun frames(i: Int, type: String) = conns[i].sent.filter { it.contains("\"type\":\"$type\"") }
    }

    private fun TestScope.client(ws: FakeWs, scope: CoroutineScope = backgroundScope, log: (String) -> Unit = {}) =
        RoomClient(scope, "wss://h", "R", "naz", "c1", ws, clock = { testScheduler.currentTime }, log = log)

    private val stateFrame = """{"type":"state","queue":[],"index":-1,"playing":false,"positionMs":0,"at":0,"serverTime":5000,"hostId":"c1","members":[{"id":"c1","name":"naz"}],"you":"c1","bot":{"connected":true,"following":true,"volume":40.0,"muted":false}}"""

    @Test fun openSendsHelloOnceAndMarksConnectedBeforeAnyState() = runTest {
        val ws = FakeWs(); val c = client(ws)
        assertFalse(c.state.value.connected)
        c.start(); runCurrent()
        assertTrue(c.state.value.connected)
        assertEquals(1, ws.frames(0, "hello").size)
        assertEquals("""{"type":"hello","name":"naz"}""", ws.frames(0, "hello")[0])
        assertTrue(ws.frames(0, "ping").isNotEmpty()) // the ping loop started on open too
        assertNull(c.state.value.hostId) // and still no state: connected comes from the socket, not from a frame
    }

    @Test fun readerAppliesStateThenPongAndTheClockMoves() = runTest {
        val ws = FakeWs(); val c = client(ws)
        c.start(); runCurrent()
        assertNull(c.clockOffset.offsetMs)
        ws.conns[0].incoming.trySend(stateFrame); runCurrent()
        assertEquals("c1", c.state.value.hostId)
        val seeded = c.clockOffset.offsetMs
        assertEquals(5000L, seeded) // seeded from the state's serverTime (local time 0), "Measuring..." has a value
        assertEquals(0, c.clockOffset.sampleCount)
        // A pong for the ping sent at t=0, answered with a server clock 4 s ahead of the seed, 40 ms round trip.
        advanceTimeBy(40)
        ws.conns[0].incoming.trySend("""{"type":"pong","t0":0.0,"serverTime":9020}"""); runCurrent()
        assertEquals(1, c.clockOffset.sampleCount)
        assertTrue(c.clockOffset.offsetMs != seeded)
        assertEquals(9020L + 20 - 40, c.clockOffset.offsetMs)
    }

    @Test fun pingKeepsGoingEveryFiveSecondsAfterTheClockWindowIsFull() = runTest {
        val ws = FakeWs(); val c = client(ws)
        c.start(); runCurrent()
        val before = ws.frames(0, "ping").size
        advanceTimeBy(RoomClient.PING_INTERVAL_MS * 3 + 1); runCurrent()
        assertEquals(before + 3, ws.frames(0, "ping").size)
    }

    @Test fun cancellingAScreenScopeDoesNotStopTheClient() = runTest {
        val ws = FakeWs()
        val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val screenScope = CoroutineScope(Job() + StandardTestDispatcher(testScheduler))
        val c = client(ws, scope = appScope)
        screenScope.launchIn(c) // a "screen" that observes the client...
        runCurrent()
        screenScope.coroutineContext[Job]!!.cancel() // ...and goes away
        runCurrent()
        ws.conns[0].incoming.trySend(stateFrame); runCurrent()
        assertEquals("c1", c.state.value.hostId) // the reader is still running
        assertTrue(c.state.value.connected)
        c.stop(); runCurrent()
        assertFalse("leaving closes the socket", c.state.value.connected)
        appScope.coroutineContext[Job]!!.cancel()
    }

    /** A "screen": observes the client from its own scope (and starts it, as opening the screen does). */
    private fun CoroutineScope.launchIn(c: RoomClient) { c.start(); launch { c.state.collect { } } }

    @Test fun aServerCloseReconnectsWithBackoffAndSaysHelloAgain() = runTest {
        val ws = FakeWs(); val c = client(ws)
        c.start(); runCurrent()
        ws.conns[0].incoming.close(); runCurrent() // the server closes
        assertFalse(c.state.value.connected)
        advanceTimeBy(RoomClient.backoffMs(0) + 1); runCurrent()
        assertEquals(2, ws.conns.size)
        assertTrue(c.state.value.connected)
        assertEquals(1, ws.frames(1, "hello").size)
        assertEquals(1, ws.frames(0, "hello").size) // not re-sent on the old socket
    }

    @Test fun aMalformedOrUnknownFrameIsLoggedAndTheReaderCarriesOn() = runTest {
        val ws = FakeWs(); val logs = mutableListOf<String>()
        val c = client(ws, log = { logs += it })
        c.start(); runCurrent()
        val inbox = ws.conns[0].incoming
        inbox.trySend("not json"); inbox.trySend("""{"type":"state","queue":"oops"}"""); inbox.trySend(stateFrame); runCurrent()
        assertEquals(2, logs.count { it.startsWith("unreadable frame") })
        assertEquals("c1", c.state.value.hostId) // the frame after the bad ones still applied
        assertTrue(c.state.value.connected)
    }

    @Test fun nullOrOddFieldsInAnOtherwiseGoodFrameDoNotDropIt() {
        // A bot member with no name, and a float volume.
        val m = RoomJson.decode("""{"type":"state","members":[{"id":"b","name":null}],"you":"x","bot":{"connected":true,"volume":12.0}}""") as StateMessage
        assertEquals("", m.members[0].name)
        assertEquals(12, m.bot?.volume)
    }

    @Test fun botFromAStateFrameReachesTheUiModelAndNoBannerIsShownForAnOpenSocket() = runTest {
        val ws = FakeWs(); val c = client(ws)
        val controller = RoomController(backgroundScope, c, object : RoomPlayer {
            override fun currentPositionMs(): Long? = null
            override fun isBuffering() = false
            override fun seekToMs(positionMs: Long) = Unit
            override fun setSpeed(speed: Float) = Unit
        }, clock = { testScheduler.currentTime })
        controller.start(); runCurrent()
        // Open socket, no state yet: not "Connecting", and no bot card claim to make.
        assertEquals(RoomBanner.None, controller.ui.value.banner)
        assertNull(controller.ui.value.bot)
        ws.conns[0].incoming.trySend(stateFrame); runCurrent()
        controller.tick(testScheduler.currentTime)
        val ui = controller.ui.value
        assertEquals(BotState(connected = true, following = true, volume = 40, muted = false), ui.bot)
        assertTrue(ui.isHost)
        val card = BotCardModel.of(ui.bot, ui.isHost)
        assertTrue(card.present && card.connected && card.following)
    }
}
