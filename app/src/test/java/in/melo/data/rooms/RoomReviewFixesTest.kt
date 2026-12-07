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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The client side of the review's critical and high findings: seat, admit grant, ordered sends, server index, null length. */
@OptIn(ExperimentalCoroutinesApi::class)
class RoomReviewFixesTest {
    private class FakeWs : RoomConnector {
        class Conn { val sent = mutableListOf<String>(); val incoming = Channel<String>(Channel.UNLIMITED) }
        val conns = mutableListOf<Conn>()
        val urls = mutableListOf<String>()
        var failWith: Throwable? = null
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            urls += url
            failWith?.let { throw it }
            val c = Conn().also { conns += it }
            block(object : RoomSession {
                override suspend fun send(text: String) { c.sent += text }
                override suspend fun receive(onText: suspend (String) -> Unit) { for (f in c.incoming) onText(f) }
            })
        }
        fun commands(i: Int) = conns[i].sent.filter { !it.contains("\"hello\"") && !it.contains("\"ping\"") }
    }

    private fun TestScope.client(ws: FakeWs, seat: String? = null, admit: String? = null, onSeat: (String) -> Unit = {}, logs: MutableList<String>? = null) =
        RoomClient(backgroundScope, "wss://h", "R", "naz", seat, ws, clock = { testScheduler.currentTime }, admit = admit, onSeat = onSeat, log = { logs?.add(it) })

    private fun state(seat: String?, index: Int = -1, queue: String = "[]") =
        """{"type":"state","queue":$queue,"index":$index,"playing":false,"positionMs":0,"at":0,"serverTime":5000,"hostId":"m1","members":[{"id":"m1","name":"naz"}],"you":"m1"${seat?.let { ""","seat":"$it"""" }.orEmpty()}}"""

    // C2: seat

    @Test fun noClientParameterIsEverSent() = runTest {
        val ws = FakeWs(); val c = client(ws, seat = "S0")
        assertFalse(c.url().contains("client="))
        assertTrue(c.url().contains("&seat=S0"))
        assertFalse(client(FakeWs()).url().contains("seat="))
    }

    @Test fun theSeatFromTheStateIsKeptAndSentOnReconnect() = runTest {
        val ws = FakeWs(); val saved = mutableListOf<String>()
        val c = client(ws, onSeat = { saved += it })
        c.start(); runCurrent()
        assertFalse(ws.urls[0].contains("seat="))
        ws.conns[0].incoming.trySend(state("S1")); ws.conns[0].incoming.trySend(state("S1")); runCurrent()
        assertEquals("seat reported once", listOf("S1"), saved)
        assertEquals("m1", c.state.value.you) // the server's `you` is the member id
        ws.conns[0].incoming.close(); runCurrent()
        advanceTimeBy(RoomClient.backoffMs(0) + 1); runCurrent()
        assertEquals(2, ws.urls.size)
        assertTrue(ws.urls[1], ws.urls[1].contains("&seat=S1"))
        assertFalse(ws.urls[1].contains("client="))
    }

    @Test fun aSavedSeatIsPresentedOnTheFirstConnect() = runTest {
        val ws = FakeWs(); client(ws, seat = "SAVED").start(); runCurrent()
        assertTrue(ws.urls[0].contains("&seat=SAVED"))
    }

    @Test fun aTakenSeatIsSurfacedOnceAndNotRetried() = runTest {
        val ws = FakeWs(); ws.failWith = RoomRejectedException(RoomClient.SEAT_TAKEN, "seat taken")
        val c = client(ws, seat = "S1")
        c.start(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals("no retry loop", 1, ws.urls.size)
        assertEquals("seat_taken", c.state.value.lastError?.code)
        assertFalse(c.state.value.connected)
    }

    // C1: admit grant

    @Test fun theAdmitGrantIsSentOnTheFirstEntryOnlyAndTheSeatTakesOverAfter() = runTest {
        val ws = FakeWs()
        val c = client(ws, admit = "grant-1")
        c.start(); runCurrent()
        assertTrue(ws.urls[0], ws.urls[0].contains("&admit=grant-1"))
        ws.conns[0].incoming.trySend(state("S9")); ws.conns[0].incoming.close(); runCurrent()
        advanceTimeBy(RoomClient.backoffMs(0) + 1); runCurrent()
        assertFalse(ws.urls[1], ws.urls[1].contains("admit="))
        assertTrue(ws.urls[1].contains("&seat=S9"))
    }

    @Test fun anAdmitGrantSurvivesAFailedHandshake() = runTest {
        val ws = FakeWs(); ws.failWith = java.io.IOException("down")
        val c = client(ws, admit = "grant-1")
        c.start(); runCurrent()
        advanceTimeBy(RoomClient.backoffMs(0) + 1); runCurrent()
        assertEquals(2, ws.urls.size)
        assertTrue(ws.urls.all { it.contains("admit=grant-1") })
    }

    // H2: ordered sends

    @Test fun sendsLeaveInTheOrderTheyWereMade() = runTest {
        val ws = FakeWs(); val c = client(ws)
        c.start(); runCurrent()
        assertTrue(c.send(Play(2))); assertTrue(c.send(Seek(45_000))); assertTrue(c.send(QueueRemove(5))); assertTrue(c.send(QueueRemove(3)))
        runCurrent()
        assertEquals(
            listOf("""{"type":"play","index":2}""", """{"type":"seek","positionMs":45000}""", """{"type":"queue.remove","index":5}""", """{"type":"queue.remove","index":3}"""),
            ws.commands(0),
        )
    }

    @Test fun aFullQueueDropsAndCounts() = runTest {
        val ws = FakeWs(); val c = client(ws)
        c.start(); runCurrent()
        val results = (1..100).map { c.send(Seek(it.toLong())) } // the writer has not run yet
        val accepted = results.count { it }
        // The idle writer takes the first one straight from the channel, so the buffer plus that one.
        assertTrue(accepted in RoomClient.OUTBOX_CAPACITY..RoomClient.OUTBOX_CAPACITY + 1)
        assertEquals(100 - accepted, c.droppedSends)
        assertTrue("accepted ones are the earliest", results.take(accepted).all { it } && results.drop(accepted).none { it })
        runCurrent()
        assertEquals(accepted, ws.commands(0).size)
        assertEquals("""{"type":"seek","positionMs":1}""", ws.commands(0).first()) // the oldest survived, in order
    }

    @Test fun nothingIsSentWithoutAnOpenSocketAndNothingIsKeptForTheNextOne() = runTest {
        val ws = FakeWs(); val c = client(ws)
        assertFalse(c.send(Pause))
        c.start(); runCurrent()
        ws.conns[0].incoming.close(); runCurrent()
        assertFalse(c.send(Pause))
        advanceTimeBy(RoomClient.backoffMs(0) + 1); runCurrent()
        assertTrue(ws.commands(1).isEmpty())
    }

    // H1: index from the server

    @Test fun theQueueIndexIsTheServersNotALocalClamp() = runTest {
        val ws = FakeWs(); val c = client(ws)
        c.start(); runCurrent()
        val three = """[{"key":"a:1"},{"key":"a:2"},{"key":"a:3"}]"""
        ws.conns[0].incoming.trySend(state("S", index = 2, queue = three)); runCurrent()
        assertEquals(2, c.state.value.index)
        ws.conns[0].incoming.trySend("""{"type":"queue","queue":[{"key":"a:2"},{"key":"a:3"}],"index":1}"""); runCurrent()
        assertEquals(1, c.state.value.index) // a clamp would have said 1 here too, so the next frame separates them
        ws.conns[0].incoming.trySend("""{"type":"queue","queue":[{"key":"a:1"},{"key":"a:2"},{"key":"a:3"}],"index":0}"""); runCurrent()
        assertEquals(0, c.state.value.index)
        assertEquals(3, c.state.value.queue.size)
    }

    // M1: nullable lengths

    @Test fun aTrackWithANullLengthDecodesAndTheFrameIsKept() = runTest {
        val m = RoomJson.decode("""{"type":"state","queue":[{"key":"a:1","durationMs":null,"title":"T"},{"key":"a:2"}],"index":0}""") as StateMessage
        assertNull(m.queue[0].durationMs); assertNull(m.queue[1].durationMs)
        assertEquals("T", m.queue[0].title)

        val ws = FakeWs(); val logs = mutableListOf<String>(); val c = client(ws, logs = logs)
        c.start(); runCurrent()
        ws.conns[0].incoming.trySend(state("S", index = 0, queue = """[{"key":"a:1","durationMs":null}]""")); runCurrent()
        assertEquals(listOf("a:1"), c.state.value.queue.map { it.key })
        assertNotNull(c.state.value.you)
        assertTrue(logs.toString(), logs.none { it.startsWith("unreadable frame") })
        // And it travels back without a length rather than as a null.
        assertEquals("""{"type":"queue.add","tracks":[{"key":"a:1"}]}""", RoomJson.encode(QueueAdd(listOf(TrackRef("a:1")))))
    }
}
