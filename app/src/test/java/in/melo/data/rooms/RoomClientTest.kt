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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomClientTest {
    private class FakeConnector(private val failures: Int, private val frames: List<String> = emptyList()) : RoomConnector {
        val urls = mutableListOf<String>()
        val sent = mutableListOf<String>()
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            urls += url
            if (urls.size <= failures) error("refused")
            block(object : RoomSession {
                override suspend fun send(text: String) { sent += text }
                override suspend fun receive(onText: suspend (String) -> Unit) {
                    frames.forEach { onText(it) }
                    kotlinx.coroutines.awaitCancellation()
                }
            })
        }
    }

    @Test fun reconnectKeepsTheSameClientId() = runTest {
        val connector = FakeConnector(failures = 2)
        val client = RoomClient(backgroundScope, "wss://h.example", "ABC", "naz", clientId = "client-1", connector = connector)
        client.start()
        advanceTimeBy(10_000); runCurrent()
        assertTrue(connector.urls.size >= 3)
        assertEquals(1, connector.urls.map { it.substringAfter("client=") }.toSet().size)
        assertTrue(connector.urls.all { it == "wss://h.example/ws?room=ABC&name=naz&client=client-1" })
    }

    @Test fun backoffIsExponentialAndCapped() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L), (0..6).map { RoomClient.backoffMs(it) })
    }

    @Test fun sendsHelloOnOpenAndPublishesState() = runTest {
        val frames = listOf(
            """{"type":"state","queue":[{"key":"qobuz:1","durationMs":1000}],"index":0,"playing":true,"positionMs":5,"at":10,"serverTime":11,"hostId":"h","members":[{"id":"h","name":"naz"}],"you":"client-1"}""",
            """{"type":"mystery","x":1}""",
            "not json",
            """{"type":"timeline","playing":false,"positionMs":77,"at":12}""",
        )
        val connector = FakeConnector(failures = 0, frames = frames)
        val client = RoomClient(backgroundScope, "wss://h.example", "ABC", "naz", clientId = "client-1", connector = connector)
        client.start(); runCurrent()
        assertEquals("""{"type":"hello","name":"naz"}""", connector.sent.first())
        val s = client.state.value
        assertTrue(s.connected)
        assertEquals("h", s.hostId)
        assertFalse(s.playing)
        assertEquals(77L, s.positionMs)
        assertEquals("qobuz:1", s.queue.single().key)
    }

    @Test fun clientMessagesMatchTheWire() {
        assertEquals("""{"type":"pause"}""", RoomJson.encode(Pause))
        assertEquals("""{"type":"claimHost"}""", RoomJson.encode(ClaimHost))
        assertEquals("""{"type":"seek","positionMs":42}""", RoomJson.encode(Seek(42)))
        assertEquals("""{"type":"ping","t0":7}""", RoomJson.encode(Ping(7)))
        assertEquals(
            """{"type":"queue.add","tracks":[{"key":"k","durationMs":9,"title":"T"}]}""",
            RoomJson.encode(QueueAdd(listOf(TrackRef("k", 9, title = "T")))),
        )
        assertTrue(RoomJson.decode("""{"type":"pong","t0":1,"serverTime":2}""") is PongMessage)
        // The deployed server echoes t0 as a float; seen in the live-server run.
        assertEquals(1796573487461L, (RoomJson.decode("""{"type":"pong","t0":1796573487461.0,"serverTime":1796573487471}""") as PongMessage).t0.toLong())
        assertNull(RoomJson.decode("""{"type":"nope"}"""))
    }
}
