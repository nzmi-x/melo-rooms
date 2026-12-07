/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.KnockAnswer
import `in`.melo.data.rooms.KnockMessage
import `in`.melo.data.rooms.KtorRoomConnector
import `in`.melo.data.rooms.RoomClient
import `in`.melo.data.rooms.RoomConnector
import `in`.melo.data.rooms.RoomSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real Kotlin clients (`FriendsClient` over OkHttp, `RoomClient` and `LobbySocket` over the Ktor WebSocket) against
 * the real session server, started on 127.0.0.1 with a throwaway users file and no connection to anything else.
 * Nothing but this machine and a temp directory is touched, and every identity is made here, for this run.
 *
 * It needs the server's checkout and its virtualenv (`LISTEN_TOGETHER_SESSION`, default `~/Documents/listen-together/session`);
 * without them the class is skipped, not failed. It reads that checkout and never writes to it.
 */
class RoomContractLiveTest {
    private class LocalServer(val port: Int, private val process: Process, private val dir: File) {
        val http get() = "http://127.0.0.1:$port"
        val ws get() = "ws://127.0.0.1:$port"
        fun close() { process.destroy(); if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly(); dir.deleteRecursively() }

        companion object {
            fun start(): LocalServer? {
                val session = File(System.getenv("LISTEN_TOGETHER_SESSION") ?: "${System.getProperty("user.home")}/Documents/listen-together/session")
                val python = File(session, ".venv/bin/python")
                if (!File(session, "session/main.py").isFile || !python.canExecute()) return null
                val dir = Files.createTempDirectory("melo-live-").toFile()
                val port = ServerSocket(0).use { it.localPort }
                val script = File(dir, "serve.py").apply {
                    writeText(
                        """
                        import sys
                        sys.dont_write_bytecode = True
                        sys.path.insert(0, ${pyString(session.path)})
                        import uvicorn
                        from session.main import create_app
                        uvicorn.run(create_app(users_path=${pyString(File(dir, "users.json").path)}), host="127.0.0.1", port=$port, log_level="warning")
                        """.trimIndent(),
                    )
                }
                val log = File(dir, "server.log")
                val process = ProcessBuilder(python.path, "-I", "-B", script.path)
                    .directory(dir).redirectErrorStream(true).redirectOutput(log)
                    .also { it.environment()["PYTHONDONTWRITEBYTECODE"] = "1" }
                    .start()
                val end = System.currentTimeMillis() + 30_000
                while (System.currentTimeMillis() < end) {
                    if (!process.isAlive) error("the local session server exited: ${log.readText().take(2000)}")
                    if (runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200) } }.isSuccess) return LocalServer(port, process, dir)
                    Thread.sleep(100)
                }
                process.destroyForcibly()
                error("the local session server did not start: ${log.readText().take(2000)}")
            }
            private fun pyString(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
    }

    companion object {
        private var server: LocalServer? = null
        private val ids = AtomicInteger()

        @BeforeClass @JvmStatic fun up() {
            server = LocalServer.start()
            assumeTrue("no local session server checkout (set LISTEN_TOGETHER_SESSION)", server != null)
        }
        @AfterClass @JvmStatic fun down() { server?.close() }
    }

    private val srv get() = server!!
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private inner class Person(val name: String) {
        val store = FriendsStore(MemoryKv())
        fun client() = FriendsClient(store, KtorFriendsTransport(), srv.http) { name }
        /** A fresh process: new objects over the same identity on disk. */
        fun repository() = FriendsRepository(client()) { store.identity?.let { Me(it.userId, it.name) } }
        val id: String get() = store.identity!!.userId
        val token: String get() = store.identity!!.deviceToken
        val seats = mutableListOf<String>()
        fun room(connector: RoomConnector = KtorRoomConnector(), owner: String, admit: String? = null) =
            RoomClient(scope, srv.ws, owner, name, null, connector, userId = id, deviceToken = token, admit = admit, onSeat = { seats += it }, owner = owner, log = {})
    }

    private fun person(label: String) = Person("$label${ids.incrementAndGet()}").also { runBlocking { it.client().userId().getOrThrow() } }

    private suspend fun <T : Any> eventually(what: String, timeoutMs: Long = 10_000, probe: suspend () -> T?): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            probe()?.let { return it }
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
            delay(50)
        }
    }

    private suspend fun rowOf(viewer: Person, owner: Person): Friend {
        val repo = viewer.repository(); repo.refresh()
        return repo.state.value.friends.single { it.userId == owner.id }
    }

    private fun ownerOnline(owner: Person): RoomClient =
        owner.room(owner = owner.id).also { it.start() }

    private suspend fun RoomClient.inRoom() = eventually("a state with our own member id") { state.value.takeIf { it.you != null } }

    @Test fun policyAndInvitesSurviveAColdStartAndTheEntryFollowsThem() = runBlocking {
        val alice = person("Alice"); val bob = person("Bob")
        try {
            // A fresh user with no room: Ask by default, nobody could answer a knock, so no Join.
            val fresh = rowOf(bob, alice)
            assertEquals("knock", fresh.room?.entry); assertEquals(0, fresh.room?.members)
            assertFalse("an unanswerable Ask has no Join", FriendsPresentation.showsJoin(fresh))
            assertEquals(RoomPolicy.Ask, alice.repository().also { it.refresh() }.state.value.roomPolicy)

            // The owner's write, then a cold read-back from the server (new repository, same identity).
            alice.repository().setRoomPolicy(RoomPolicy.Private)
            val cold = alice.repository().also { it.refresh() }
            assertEquals(RoomPolicy.Private, cold.state.value.roomPolicy)
            val closed = rowOf(bob, alice)
            assertEquals("closed", closed.room?.entry); assertEquals(FriendStatus.Private, FriendsPresentation.status(closed))
            assertFalse(FriendsPresentation.showsJoin(closed))

            // An invite, read back cold, and what the guest then sees.
            alice.repository().invite(bob.id)
            assertEquals(setOf(bob.id), alice.repository().also { it.refresh() }.state.value.invited)
            val invited = rowOf(bob, alice)
            assertEquals("invite", invited.room?.entry); assertTrue(invited.room?.invited == true)
            assertEquals(FriendStatus.Private, FriendsPresentation.status(invited))
            assertTrue(FriendsPresentation.invitedMarker(invited, emptySet()))

            // The owner is in the room: the permanent state carries the policy, and now the guest can join.
            val host = ownerOnline(alice)
            assertEquals("private", host.inRoom().policy)
            val present = eventually("alice's room to show a member") { rowOf(bob, alice).takeIf { it.room?.members == 1 } }
            assertTrue(present.online); assertTrue(FriendsPresentation.canJoin(present))
            val guest = bob.room(owner = alice.id).also { it.start() }
            val state = guest.inRoom()
            eventually("the server's seat") { bob.seats.firstOrNull() }
            assertEquals("private", state.policy)
            guest.stop()

            // Revoke, as another device would: the owner's cold read-back loses it (replace, not union), the row closes.
            val revoke = KtorFriendsTransport().send("DELETE", "${srv.http}/rooms/${alice.id}/invite/${bob.id}", mapOf("X-Device-Token" to alice.token), null)
            assertEquals(200, revoke.code)
            assertTrue(alice.repository().also { it.refresh() }.state.value.invited.isEmpty())
            assertEquals("closed", rowOf(bob, alice).room?.entry)
            host.stop()
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]?.cancelChildren() }
    }

    @Test fun closesAreTerminalAndClassifiedByTheServersRealStatusAndReason() = runBlocking {
        val alice = person("Alice"); val bob = person("Bob")
        alice.repository().setRoomPolicy(RoomPolicy.Private)
        fun counting(counter: AtomicInteger) = RoomConnector { url, block -> counter.incrementAndGet(); KtorRoomConnector().connect(url, block) }
        suspend fun refusal(client: RoomClient, counter: AtomicInteger, label: String = ""): Pair<String?, String?> {
            client.start()
            try { eventually("a refusal $label") { client.state.value.lastError } } catch (e: AssertionError) {
                throw AssertionError("${e.message}; attempts=${counter.get()} state=${client.state.value}")
            }
            delay(1_500) // a retry would show up as a second attempt (the first back-off is under a second)
            client.stop()
            return client.state.value.lastError?.code to client.state.value.lastError?.message
        }
        // 4403 "invite only": a stranger at a private room
        val n1 = AtomicInteger()
        val (code1, reason1) = refusal(bob.room(counting(n1), owner = alice.id), n1, "invite only")
        assertEquals("invite_only", code1); assertEquals("invite only", reason1); assertEquals(1, n1.get())
        // 4404 "unknown owner"
        val n2 = AtomicInteger()
        val (code2, _) = refusal(bob.room(counting(n2), owner = "nobody-here"), n2, "unknown owner")
        assertEquals("unknown_room", code2); assertEquals(1, n2.get())
        // 4401 "bad device token"
        val n3 = AtomicInteger()
        val wrong = RoomClient(scope, srv.ws, alice.id, bob.name, null, counting(n3), userId = bob.id, deviceToken = "not-the-token", owner = alice.id, log = {})
        val (code3, reason3) = refusal(wrong, n3, "bad token")
        assertEquals("bad_identity", code3); assertEquals("bad device token", reason3); assertEquals(1, n3.get())
        // 4403 "admission required": an Ask room, no knock
        alice.repository().setRoomPolicy(RoomPolicy.Ask)
        val host = ownerOnline(alice); host.inRoom()
        val n4 = AtomicInteger()
        val (code4, _) = refusal(bob.room(counting(n4), owner = alice.id), n4, "admission")
        assertEquals("admission_required", code4); assertEquals(1, n4.get())
        host.stop()
    }

    @Test fun anAskKnockIsAnsweredThroughTheRealLobbyAndAdmittedByOwner() = runBlocking {
        val alice = person("Alice"); val bob = person("Bob"); val carol = person("Carol"); val dave = person("Dave")
        alice.repository().setRoomPolicy(RoomPolicy.Ask)
        // The host answers every knock: Bob is let in, Carol is refused.
        val host = ownerOnline(alice); host.inRoom()
        val answering = scope.launch {
            host.events.collect { e ->
                if (e is KnockMessage) host.send(KnockAnswer(to = e.from.userId, allow = e.from.userId == bob.id, once = true))
            }
        }
        val row = eventually("alice's row to be knockable") { rowOf(bob, alice).takeIf { it.room?.members == 1 } }
        assertTrue(FriendsPresentation.needsKnock(row)); assertFalse(FriendsPresentation.canJoin(row))

        fun flow(who: Person) = JoinFlow(scope, who.client(), openLobby = {
            LobbySocket(scope, srv.ws, who.store.identity!!, KtorRoomConnector()).open()
        })
        val bobFlow = flow(bob); bobFlow.join(alice.id)
        val admitted = eventually("an admission") { bobFlow.state.value as? JoinState.Admitted }
        assertEquals("admitted by the owner id, not a room code", alice.id, admitted.ownerId)
        assertNotNull(admitted.admitToken)
        val guest = bob.room(owner = alice.id, admit = admitted.admitToken).also { it.start() }
        assertTrue("two members now", eventually("both in the room") { guest.state.value.takeIf { it.members.size == 2 } }.members.size == 2)
        guest.stop()

        val carolFlow = flow(carol); carolFlow.join(alice.id)
        eventually("a refusal") { carolFlow.state.value.takeIf { it == JoinState.Denied } }

        // Dave has never opened a room: no Join is offered, and the server refuses a knock as well.
        val davesRow = rowOf(bob, dave)
        assertFalse(FriendsPresentation.showsJoin(davesRow))
        assertEquals(KnockOutcome.Denied, bob.client().knock(dave.id).getOrThrow())
        answering.cancel(); host.stop()
    }

    @Test fun theClientNeverUsesTheMineAliasTheServerDoesNotHave() = runBlocking {
        val alice = person("Alice")
        val mine = KtorFriendsTransport().send("POST", "${srv.http}/rooms/mine/invite", mapOf("X-Device-Token" to alice.token), """{"userId":"x"}""")
        assertEquals("the server has no such alias", 404, mine.code)
        // The client's own invite goes to the owner's real id; an unknown guest is the server's refusal, not a missing route.
        val failure = alice.client().invite("not-a-user").exceptionOrNull() as? FriendsException
        assertEquals("POST /rooms/${alice.id}/invite", failure?.path)
        assertTrue(failure?.code != 404 || failure.reason != "unknown owner")
    }
}
