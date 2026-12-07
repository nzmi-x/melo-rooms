/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.StateMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Everyone with the app is a friend: the list is the server's full user list, minus this device. */
@OptIn(ExperimentalCoroutinesApi::class)
class FriendsEveryoneTest {
    private class Recorder(val everyone: String) : FriendsTransport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
            calls += Triple(method, url.substringAfter("h.example"), body)
            return if (method == "GET" && url.endsWith("/friends")) HttpReply(200, everyone) else HttpReply(200, """{"ok":true}""")
        }
    }

    private val everyone = """{"friends":[
        {"userId":"me","name":"Naz","online":true,"policy":"ask"},
        {"userId":"a","name":"Ayu","online":true,"policy":"always","listening":{"roomCode":"R1","title":"Song","artist":"X","album":"Y"}},
        {"userId":"b","name":"Budi","online":false,"policy":"never","listening":null},
        {"userId":"c","name":"Cici","online":true}]}"""

    private fun repo(t: FriendsTransport, store: FriendsStore = FriendsStore(MemoryKv()).also { it.save(Identity("me", "tok", "Naz")) }) =
        FriendsRepository(FriendsClient(store, t, "https://h.example") { "Naz" }) { store.identity?.let { Me(it.userId, it.name) } }

    @Test fun listIsEveryoneFromGetFriendsExceptYourself() = runBlocking {
        val t = Recorder(everyone); val r = repo(t)
        r.refresh()
        assertEquals(listOf("Ayu", "Budi", "Cici"), r.state.value.friends.map { it.name })
        assertTrue(r.state.value.friends.none { it.userId == "me" })
        // Policy defaults to ask when the server leaves it out.
        assertEquals(FriendPolicy.Ask, r.state.value.friends.last().joinPolicy)
        // And only the list is asked for: no invite or accept handshake exists any more.
        assertEquals(listOf("GET /friends"), t.calls.map { "${it.first} ${it.second}" })
    }

    @Test fun joinIsOfferedOnlyToSomeoneInARoomAndKnocksOnThatRoom() {
        val (a, b, c) = RoomsOf.three()
        assertTrue(FriendsPresentation.canJoin(a)); assertEquals("R1", FriendsPresentation.joinRoom(a))
        assertFalse(FriendsPresentation.canJoin(b)); assertNull(FriendsPresentation.joinRoom(b))
        assertFalse(FriendsPresentation.canJoin(c)); assertNull(FriendsPresentation.joinRoom(c))
    }

    private object RoomsOf {
        fun three() = Triple(
            Friend("a", "Ayu", true, "always", Listening("R1", "Song", "X", "Y")),
            Friend("b", "Budi", false, "never", null),
            Friend("c", "Cici", true),
        )
    }

    @Test fun policyChipsSendTheRightRequestForThatPerson() = runBlocking {
        val t = Recorder(everyone); val r = repo(t)
        r.refresh()
        r.setPolicy("b", FriendPolicy.Always)
        r.setPolicy("a", FriendPolicy.Ask)
        r.setPolicy("c", FriendPolicy.Never)
        val posts = t.calls.filter { it.first == "POST" }
        assertEquals(listOf("/friends/b/policy", "/friends/a/policy", "/friends/c/policy"), posts.map { it.second })
        assertEquals(listOf("""{"policy":"always"}""", """{"policy":"ask"}""", """{"policy":"never"}"""), posts.map { it.third })
        assertEquals("always", r.state.value.friends.first { it.userId == "b" }.policy)
    }

    @Test fun emptyStateWhenNoOneElseHasTheAppShowsYourNameAndCode() = runBlocking {
        val r = repo(Recorder("""{"friends":[{"userId":"me","name":"Naz","online":true}]}"""))
        r.refresh()
        val s = r.state.value
        assertTrue(s.loaded && !s.error && s.friends.isEmpty())
        assertEquals(Me("me", "Naz"), s.me) // what the empty state prints so a friend can confirm they registered
    }

    @Test fun beforeTheFirstAnswerNothingIsClaimedAndAFailureKeepsTheError() = runBlocking {
        val r = repo(FriendsTransport { _, _, _, _ -> error("offline") })
        assertFalse(r.state.value.loaded); assertNull(r.state.value.me)
        r.refresh()
        assertTrue(r.state.value.error && r.state.value.friends.isEmpty())
    }

    private class KnockApi : FriendsApi {
        val knocked = mutableListOf<String>()
        override suspend fun knock(roomCode: String): Result<KnockOutcome> { knocked += roomCode; return Result.success(KnockOutcome.Pending) }
        override suspend fun admit(roomCode: String, token: String) = Result.success(StateMessage(hostId = "h"))
        override suspend fun friends() = Result.success(emptyList<Friend>())
        override suspend fun setPolicy(friendId: String, policy: FriendPolicy) = Result.success(Unit)
        override suspend fun userId() = Result.success("me")
    }

    @Test fun tappingJoinStillKnocksThroughTheSameJoinFlow() = runTest {
        val api = KnockApi()
        val gate = kotlinx.coroutines.CompletableDeferred<KnockResult?>()
        val flow = JoinFlow(backgroundScope, api, lobbyOf { gate.await() })
        val (a, _, _) = RoomsOf.three()
        flow.join(FriendsPresentation.joinRoom(a)!!); runCurrent()
        assertEquals(listOf("R1"), api.knocked)
        assertEquals(JoinState.Waiting("R1"), flow.state.value) // the default (ask): the host is asked, and the banner shows there
        gate.complete(KnockResult(true, "t")); runCurrent()
        assertTrue(flow.state.value is JoinState.Admitted)
    }
}
