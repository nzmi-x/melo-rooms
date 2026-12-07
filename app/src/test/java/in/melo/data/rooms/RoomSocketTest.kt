/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.queryString
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The Ktor connector against a real websocket server on localhost: what the fake connectors cannot show. */
class RoomSocketTest {
    @Test fun clientConnectsSaysHelloAndReadsStateOverARealSocket() = runBlocking {
        val received = CopyOnWriteArrayList<String>()
        val queries = CopyOnWriteArrayList<String>()
        val server = embeddedServer(CIO, port = 0) {
            install(WebSockets)
            routing {
                webSocket("/ws") {
                    queries += call.request.queryString()
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val text = frame.readText()
                        received += text
                        if (text.contains("\"hello\"")) {
                            send(Frame.Text("""{"type":"state","queue":[{"key":"q:1","durationMs":1000}],"index":0,"playing":true,"positionMs":5,"at":1,"serverTime":2,"hostId":"id-1","members":[{"id":"id-1","name":"naz"}],"you":"id-1","name":"Friday"}"""))
                        }
                        if (text.contains("\"ping\"")) send(Frame.Text("""{"type":"pong","t0":${Regex("\"t0\":(\\d+)").find(text)!!.groupValues[1]},"serverTime":42}"""))
                    }
                }
            }
        }.start(wait = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val port = server.engine.resolvedConnectors().first().port
            val client = RoomClient(scope, "ws://127.0.0.1:$port", "ROOM", "naz", "id-1", userId = "u-9", deviceToken = "tok-9")
            client.start()
            withTimeout(10_000) { while (client.state.value.roomName == null || client.clockOffset.sampleCount == 0) delay(20) }
            val s = client.state.value
            assertTrue(s.connected)
            assertEquals("Friday", s.roomName)
            assertEquals("q:1", s.queue.single().key)
            assertEquals("naz", s.members.single().name)
            assertTrue(received.first().contains("\"hello\"") && received.first().contains("naz"))
            assertTrue(queries.single().contains("room=ROOM") && queries.single().contains("seat=id-1") && !queries.single().contains("client=") && queries.single().contains("user=u-9") && queries.single().contains("token=tok-9"))
        } finally {
            scope.cancel()
            server.stop(100, 500)
        }
    }
}
