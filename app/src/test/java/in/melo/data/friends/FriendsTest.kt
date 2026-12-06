/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.ClientMessage
import `in`.melo.data.rooms.KnockAnswer
import `in`.melo.data.rooms.KnockQueue
import `in`.melo.data.rooms.RoomClient
import `in`.melo.data.rooms.RoomConnector
import `in`.melo.data.rooms.RoomController
import `in`.melo.data.rooms.RoomPlayer
import `in`.melo.data.rooms.RoomJson
import `in`.melo.data.rooms.RoomSession
import `in`.melo.data.rooms.StateMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class MemoryKv(val map: MutableMap<String, String> = mutableMapOf()) : KeyValueStore {
    override fun get(key: String) = map[key]
    override fun put(key: String, value: String) { map[key] = value }
}

private data class Call(val method: String, val url: String, val headers: Map<String, String>, val body: String?)

private class FakeTransport(val replies: (Call) -> HttpReply) : FriendsTransport {
    val calls = mutableListOf<Call>()
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
        val call = Call(method, url, headers, body); calls += call
        return replies(call)
    }
}

class FriendsClientTest {
    private val identity = """{"userId":"u1","deviceToken":"tok","name":"naz"}"""
    private fun client(store: FriendsStore, transport: FriendsTransport) = FriendsClient(store, transport, "https://h.example") { "naz" }

    private fun transport(vararg routes: Pair<String, String>) = FakeTransport { c ->
        val hit = routes.firstOrNull { (k, _) -> k == "${c.method} ${c.url.removePrefix("https://h.example")}" }
        if (hit != null) HttpReply(200, hit.second) else HttpReply(404, "")
    }

    @Test fun policyChipSendsTheRightRequestWithTheDeviceToken() = runBlocking {
        val store = FriendsStore(MemoryKv()).also { it.save(Identity("u1", "tok", "naz")) }
        val t = transport("POST /friends/f9/policy" to """{"ok":true}""")
        for (policy in FriendPolicy.entries) {
            assertTrue(client(store, t).setPolicy("f9", policy).isSuccess)
        }
        assertEquals(listOf("""{"policy":"always"}""", """{"policy":"ask"}""", """{"policy":"never"}"""), t.calls.map { it.body })
        assertTrue(t.calls.all { it.method == "POST" && it.headers["X-Device-Token"] == "tok" })
    }

    @Test fun registersLazilyOnFirstUseThenReuses() = runBlocking {
        val kv = MemoryKv()
        val store = FriendsStore(kv)
        val t = transport("POST /identity" to identity, "GET /friends" to """{"friends":[]}""")
        val c = client(store, t)
        assertNull(store.identity) // nothing happens until friends are used
        assertTrue(c.friends().isSuccess)
        assertTrue(c.friends().isSuccess)
        assertEquals(listOf("POST /identity", "GET /friends", "GET /friends"), t.calls.map { "${it.method} ${it.url.removePrefix("https://h.example")}" })
        assertEquals("""{"name":"naz"}""", t.calls[0].body)
        assertNull(t.calls[0].headers["X-Device-Token"])
        assertEquals("tok", t.calls[1].headers["X-Device-Token"])
    }

    @Test fun userIdAndDeviceTokenSurviveAStoreReload() = runBlocking {
        val kv = MemoryKv()
        client(FriendsStore(kv), transport("POST /identity" to identity, "GET /friends" to """{"friends":[]}""")).friends()
        val reloaded = FriendsStore(kv)
        assertEquals(Identity("u1", "tok", "naz"), reloaded.identity)
        val t = transport("GET /friends" to """{"friends":[]}""")
        client(reloaded, t).friends()
        assertEquals(listOf("GET"), t.calls.map { it.method }) // no second registration
    }

    @Test fun otherCallsMapToTheContractPaths() = runBlocking {
        val store = FriendsStore(MemoryKv()).also { it.save(Identity("u1", "tok", "naz")) }
        val t = transport(
            "POST /friends/invite" to """{"code":"ABCD2345","expiresAt":5}""",
            "POST /friends/accept" to """{"friend":{"userId":"f1","name":"mia"}}""",
            "DELETE /friends/f1" to """{"ok":true}""",
            "POST /rooms/R1/knock" to """{"status":"pending","token":null}""",
            "POST /rooms/R1/admit" to """{"type":"state","queue":[],"index":-1,"playing":false,"positionMs":0,"at":0,"serverTime":0,"hostId":"h","members":[],"you":"u1"}""",
        )
        val c = client(store, t)
        assertEquals("ABCD2345", c.invite().getOrThrow().code)
        assertEquals("mia", c.accept(" ABCD2345 ").getOrThrow().name)
        assertEquals("""{"code":"ABCD2345"}""", t.calls[1].body)
        assertTrue(c.remove("f1").isSuccess)
        assertEquals(KnockOutcome.Pending, c.knock("R1").getOrThrow())
        assertEquals("h", c.admit("R1", "tk").getOrThrow().hostId)
        assertEquals("""{"token":"tk"}""", t.calls.last().body)
    }

    @Test fun failuresAreValuesNotExceptions() = runBlocking {
        val store = FriendsStore(MemoryKv()).also { it.save(Identity("u1", "tok", "naz")) }
        val boom = FriendsTransport { _, _, _, _ -> error("offline") }
        assertTrue(client(store, boom).friends().isFailure)
        assertTrue(client(store, transport()).accept("nope").isFailure)
    }

    @Test fun joinIsOfferedOnlyWhenTheFriendIsListening() {
        val idle = Friend("a", "A", online = true)
        val live = Friend("b", "B", online = true, listening = Listening("R1", "Song", "Artist", "Album"))
        assertFalse(FriendsPresentation.canJoin(idle))
        assertTrue(FriendsPresentation.canJoin(live))
        assertEquals("Artist — Album", FriendsPresentation.listeningLine(live.listening))
        assertEquals("Song", FriendsPresentation.listeningLine(Listening("R", title = "Song")))
        assertNull(FriendsPresentation.listeningLine(null))
    }

    @Test fun friendsListParsesPoliciesAndPresence() = runBlocking {
        val store = FriendsStore(MemoryKv()).also { it.save(Identity("u1", "tok", "naz")) }
        val body = """{"friends":[{"userId":"a","name":"A","online":true,"policy":"never","listening":null},
            {"userId":"b","name":"B","online":true,"policy":"always","listening":{"roomCode":"R1","title":"T","artist":"X","album":"Y","positionMs":9}}]}"""
        val list = client(store, transport("GET /friends" to body)).friends().getOrThrow()
        assertEquals(FriendPolicy.Never, list[0].joinPolicy)
        assertNull(list[0].listening)
        assertEquals("R1", list[1].listening?.roomCode)
    }

    @Test fun repositoryRevertsAPolicyTheServerRefuses() = runBlocking {
        val store = FriendsStore(MemoryKv()).also { it.save(Identity("u1", "tok", "naz")) }
        val repo = FriendsRepository(client(store, transport("GET /friends" to """{"friends":[{"userId":"a","name":"A","policy":"ask"}]}""")))
        repo.refresh()
        repo.setPolicy("a", FriendPolicy.Always) // no route: 404
        assertEquals("ask", repo.state.value.friends.single().policy)
        assertTrue(repo.state.value.error)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class JoinFlowTest {
    private class FakeApi(var outcome: KnockOutcome, val admitFails: Boolean = false) : FriendsApi {
        val admitted = mutableListOf<String>()
        override suspend fun knock(roomCode: String) = Result.success(outcome)
        override suspend fun admit(roomCode: String, token: String): Result<StateMessage> {
            admitted += token
            return if (admitFails) Result.failure(Exception("x")) else Result.success(StateMessage(hostId = "h"))
        }
        override suspend fun invite() = error("unused")
        override suspend fun accept(code: String) = error("unused")
        override suspend fun friends() = error("unused")
        override suspend fun setPolicy(friendId: String, policy: FriendPolicy) = error("unused")
        override suspend fun remove(friendId: String) = error("unused")
        override suspend fun userId() = Result.success("u1")
    }

    @Test fun admittedKnockAdmitsWithTheTokenAndOpensTheRoom() = runTest {
        val api = FakeApi(KnockOutcome.Admitted("tok"))
        val flow = JoinFlow(backgroundScope, api, { null })
        flow.join("R1"); runCurrent()
        val s = flow.state.value as JoinState.Admitted
        assertEquals("R1", s.roomCode)
        assertEquals(listOf("tok"), api.admitted)
    }

    @Test fun pendingWaitsThenAdmitsWhenTheHostAllows() = runTest {
        val api = FakeApi(KnockOutcome.Pending)
        val gate = kotlinx.coroutines.CompletableDeferred<KnockResult?>()
        val flow = JoinFlow(backgroundScope, api, { gate.await() })
        flow.join("R1"); runCurrent()
        assertEquals(JoinState.Waiting("R1"), flow.state.value)
        gate.complete(KnockResult(true, "tok2")); runCurrent()
        assertTrue(flow.state.value is JoinState.Admitted)
        assertEquals(listOf("tok2"), api.admitted)
    }

    @Test fun deniedKnockShowsDenied() = runTest {
        val flow = JoinFlow(backgroundScope, FakeApi(KnockOutcome.Denied), { null })
        flow.join("R1"); runCurrent()
        assertEquals(JoinState.Denied, flow.state.value)
    }

    @Test fun hostDenyingWhilePendingShowsDenied() = runTest {
        val flow = JoinFlow(backgroundScope, FakeApi(KnockOutcome.Pending), { KnockResult(false, null) })
        flow.join("R1"); runCurrent()
        assertEquals(JoinState.Denied, flow.state.value)
    }

    @Test fun pendingTimesOutAfterSixtySeconds() = runTest {
        val flow = JoinFlow(backgroundScope, FakeApi(KnockOutcome.Pending), { kotlinx.coroutines.awaitCancellation() })
        flow.join("R1"); runCurrent()
        advanceTimeBy(59_000); runCurrent()
        assertEquals(JoinState.Waiting("R1"), flow.state.value)
        advanceTimeBy(1_500); runCurrent()
        assertEquals(JoinState.TimedOut, flow.state.value)
    }

    @Test fun cancelWhileWaitingReturnsToIdle() = runTest {
        val flow = JoinFlow(backgroundScope, FakeApi(KnockOutcome.Pending), { kotlinx.coroutines.awaitCancellation() })
        flow.join("R1"); runCurrent()
        flow.cancel(); runCurrent()
        assertEquals(JoinState.Idle, flow.state.value)
    }

    @Test fun admitFailureIsAFailureNotACrash() = runTest {
        val flow = JoinFlow(backgroundScope, FakeApi(KnockOutcome.Admitted("t"), admitFails = true), { null })
        flow.join("R1"); runCurrent()
        assertTrue(flow.state.value is JoinState.Failed)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HostKnockTest {
    @Test fun queueExpiresAKnockAfterSixtySeconds() {
        val q = KnockQueue()
        q.add("u2", "mia", now = 0)
        assertEquals("mia", q.current(59_999)?.name)
        assertNull(q.current(60_000))
    }

    @Test fun newerKnockFromTheSameFriendReplacesTheOlder() {
        val q = KnockQueue()
        q.add("u2", "mia", 0); q.add("u2", "mia", 30_000)
        assertNotNull(q.current(80_000))
        assertNull(q.current(90_000))
    }

    private class Sent : RoomConnector {
        val sent = mutableListOf<String>()
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            block(object : RoomSession {
                override suspend fun send(text: String) { sent += text }
                override suspend fun receive(onText: suspend (String) -> Unit) {
                    onText("""{"type":"state","queue":[],"index":-1,"playing":false,"positionMs":0,"at":0,"serverTime":0,"hostId":"h","members":[{"id":"h","name":"naz"}],"you":"h"}""")
                    onText("""{"type":"knock","from":{"userId":"u2","name":"mia"}}""")
                    kotlinx.coroutines.awaitCancellation()
                }
            })
        }
    }

    private object NoPlayer : RoomPlayer {
        override fun currentPositionMs(): Long? = null
        override fun isBuffering() = false
        override fun seekToMs(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
    }

    @Test fun hostSeesAKnockBannerAnswersItAndItExpires() = runTest {
        var now = 1_000L
        val connector = Sent()
        val client = RoomClient(backgroundScope, "wss://h", "R1", "naz", "c1", connector, clock = { now })
        val controller = RoomController(backgroundScope, client, NoPlayer, clock = { now })
        controller.start(); runCurrent()
        controller.tick(now)
        assertEquals("mia", controller.ui.value.knock?.name)

        now += 61_000
        controller.tick(now)
        assertNull(controller.ui.value.knock) // expired without an answer

        // A fresh knock answered with "always allow": sent as allow, not once.
        now += 1; client.send(KnockAnswer("u2", allow = true, once = false)); runCurrent()
        assertEquals("""{"type":"knockAnswer","to":"u2","allow":true,"once":false}""", connector.sent.last())
    }

    @Test fun answeringClearsTheBannerAndSendsTheAnswer() = runTest {
        val now = 1_000L
        val connector = Sent()
        val client = RoomClient(backgroundScope, "wss://h", "R1", "naz", "c1", connector, clock = { now })
        val controller = RoomController(backgroundScope, client, NoPlayer, clock = { now })
        controller.start(); runCurrent(); controller.tick(now)
        assertTrue(controller.answerKnock("u2", allow = false, once = true)); runCurrent()
        assertNull(controller.ui.value.knock)
        assertEquals("""{"type":"knockAnswer","to":"u2","allow":false,"once":true}""", connector.sent.last())
    }

    @Test fun knockWireFormatsRoundTrip() {
        assertTrue(RoomJson.decode("""{"type":"knockResult","status":"admitted","token":"t"}""") is `in`.melo.data.rooms.KnockResultMessage)
        val c: ClientMessage = KnockAnswer("u", true, true)
        assertEquals("""{"type":"knockAnswer","to":"u","allow":true,"once":true}""", RoomJson.encode(c))
    }
}
