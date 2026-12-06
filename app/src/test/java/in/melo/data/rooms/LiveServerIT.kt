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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Opt-in: drives the deployed session server with the app's own client code, to prove the models
 * match it. Skipped unless `-Dlisten.it=1` (or LISTEN_IT=1) is set. Prints every raw frame.
 */
class LiveServerIT {
    private val base = "https://listen.tinymong.dev"

    /** Wraps the real connector and prints each frame in both directions. */
    private class Logging(private val log: MutableList<String>) : RoomConnector {
        private val real = KtorRoomConnector()
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            record("connect $url")
            real.connect(url) { s ->
                block(object : RoomSession {
                    override suspend fun send(text: String) { record("-> $text"); s.send(text) }
                    override suspend fun receive(onText: suspend (String) -> Unit) = s.receive { record("<- $it"); onText(it) }
                })
            }
        }
        private fun record(line: String) { log += line; println("[live] $line") }
    }

    @Test fun createJoinQueuePlayAndPingAgainstTheLiveServer() = runBlocking {
        assumeTrue("set -Dlisten.it=1 to run against $base", System.getProperty("listen.it") != null)
        val frames = CopyOnWriteArrayList<String>()
        val decoded = CopyOnWriteArrayList<ServerMessage>()
        val name = "it-" + UUID.randomUUID().toString().take(6)
        val clientId = UUID.randomUUID().toString()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val code = RoomEndpoint.create(base).getOrThrow()
            println("[live] created room $code")
            val client = RoomClient(scope, RoomEndpoint.wsBase(base), code, name, clientId, Logging(frames))
            scope.launch(start = CoroutineStart.UNDISPATCHED) { client.events.collect { decoded += it } }
            client.start()

            suspend fun <T> awaitNotNull(what: String, millis: Long = 15_000, probe: () -> T?): T = try {
                withTimeout(millis) { var v = probe(); while (v == null) { delay(25); v = probe() }; v }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                throw AssertionError("timed out waiting for $what; frames so far:\n" + frames.joinToString("\n"))
            }

            // hello is sent on open; the server answers with a state snapshot.
            val state = awaitNotNull("state with this client as the only member and host") {
                client.state.value.takeIf { it.connected && it.members.size == 1 && it.you != null && it.hostId == it.you }
            }
            assertEquals(1, state.members.size)
            assertEquals(state.you, state.hostId)

            val lucky = TrackRef("qobuz:8767428", 247_630, "Get Lucky (Radio Edit)", "Daft Punk", "Get Lucky")
            assertTrue(client.send(QueueAdd(listOf(lucky))))
            awaitNotNull("queue with the track") { client.state.value.queue.firstOrNull { it.key == lucky.key } }

            assertTrue(client.send(Play(0)))
            val track = awaitNotNull("track event") { decoded.filterIsInstance<TrackMessage>().firstOrNull() }
            assertEquals(lucky.key, track.track.key)
            assertEquals(0, track.index)

            val t0 = System.currentTimeMillis()
            assertTrue(client.send(Ping(t0)))
            val pong = awaitNotNull("pong for our ping") { decoded.filterIsInstance<PongMessage>().firstOrNull { it.t0.toLong() == t0 } }
            assertNotNull(pong.serverTime)
            assertTrue("serverTime ${pong.serverTime} is not plausible", kotlin.math.abs(pong.serverTime - System.currentTimeMillis()) < 10 * 60_000)
            println("[live] event types: " + decoded.joinToString(" -> ") { it::class.simpleName.orEmpty() })
        } finally {
            scope.cancel()
        }
    }
}
