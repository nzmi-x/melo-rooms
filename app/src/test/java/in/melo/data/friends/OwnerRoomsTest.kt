/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.RoomClient
import `in`.melo.data.rooms.RoomConnector
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Rooms belong to users: status chips, joining by owner, the room policy switch, invites, and no room code anywhere in the UI. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnerRoomsTest {
    private fun friend(id: String, room: FriendRoom? = null, online: Boolean = true) = Friend(id, "Name $id", online, room = room)

    // The list

    @Test fun theFourStatusesAreReadFromTheRoom() {
        assertEquals(FriendStatus.Open, FriendsPresentation.status(friend("a", FriendRoom(policy = "public"))))
        assertEquals(FriendStatus.AskFirst, FriendsPresentation.status(friend("b", FriendRoom(policy = "ask"))))
        assertEquals(FriendStatus.Private, FriendsPresentation.status(friend("c", FriendRoom(policy = "private"))))
        assertEquals(FriendStatus.Playing, FriendsPresentation.status(friend("d", FriendRoom(policy = "public", playing = true))))
        assertEquals("a private room stays Private even while it plays", FriendStatus.Private,
            FriendsPresentation.status(friend("e", FriendRoom(policy = "private", playing = true))))
        assertNull(FriendsPresentation.status(friend("f")))
    }

    @Test fun theRowCarriesTheNowPlayingLineAndJoinOnlyWhenTheServerSaysJoinable() {
        val playing = friend("a", FriendRoom(policy = "public", playing = true, joinable = true, title = "Song", artist = "Artist"))
        assertEquals("Song — Artist", FriendsPresentation.nowPlaying(playing))
        assertTrue(FriendsPresentation.canJoin(playing))
        assertFalse(FriendsPresentation.canJoin(friend("b", FriendRoom(policy = "private", joinable = false))))
        assertFalse(FriendsPresentation.canJoin(friend("c")))
        assertTrue("older servers: a friend in a room", FriendsPresentation.canJoin(Friend("d", listening = Listening("XYZ", "T", "A"))))
    }

    @Test fun theListDecodesTheRoomBlockAndMyRoom() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; explicitNulls = false }
        val r = json.decodeFromString(FriendsResponse.serializer(),
            """{"friends":[{"userId":"u2","name":"Mia","online":true,"room":{"policy":"ask","playing":false,"joinable":true,"title":"T","artist":"A"}}],"room":{"policy":"private","invited":["u2"]}}""")
        assertEquals("ask", r.friends[0].room?.policy)
        assertEquals(RoomPolicy.Private, RoomPolicy.fromWire(r.room?.policy))
        assertEquals(listOf("u2"), r.room?.invited)
    }

    // Joining by owner

    @Test fun joiningDialsTheOwnerAndNeverTheCode() = runTest {
        val urls = mutableListOf<String>()
        val connector = RoomConnector { url, _ -> urls += url; error("closed") }
        val c = RoomClient(backgroundScope, "wss://h", "u2", "naz", null, connector, owner = "u2", userId = "me", deviceToken = "tok")
        c.start(); runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertTrue(urls.size >= 2)
        assertTrue(urls.all { it.startsWith("wss://h/ws?owner=u2&name=naz") })
        assertTrue(urls.none { it.contains("room=") })
    }

    @Test fun theCodeFallbackStillDialsByRoom() = runTest {
        val c = RoomClient(backgroundScope, "wss://h", "ABC", "naz", null, RoomConnector { _, _ -> }, log = {})
        assertTrue(c.url().startsWith("wss://h/ws?room=ABC&"))
        assertFalse(c.url().contains("owner="))
    }

    // Policy and invites

    private class Recorder(var failWith: Int? = null) : FriendsTransport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
            calls += Triple(method, url.substringAfter("h.example"), body)
            if (url.endsWith("/identity")) return HttpReply(200, """{"userId":"me","deviceToken":"t","name":"Naz"}""")
            failWith?.let { if (!url.endsWith("/friends")) return HttpReply(it, """{"message":"nope"}""") }
            return HttpReply(200, if (url.endsWith("/friends")) """{"friends":[],"room":{"policy":"ask"}}""" else """{"ok":true}""")
        }
    }

    private fun repo(t: Recorder) = FriendsRepository(FriendsClient(FriendsStore(MemoryKv()), t, "https://h.example") { "Naz" })

    @Test fun thePolicySwitchPostsTheChosenValue() = runBlocking {
        val t = Recorder(); val r = repo(t)
        for ((policy, wire) in listOf(RoomPolicy.Public to "public", RoomPolicy.Ask to "ask", RoomPolicy.Private to "private")) {
            r.setRoomPolicy(policy)
            assertEquals(Triple("POST", "/me/room/policy", """{"policy":"$wire"}"""), t.calls.last())
            assertEquals(policy, r.state.value.roomPolicy)
        }
    }

    @Test fun aRefusedPolicyIsPutBackAndSaysWhy() = runBlocking {
        val t = Recorder(); val r = repo(t)
        r.setRoomPolicy(RoomPolicy.Public)
        t.failWith = 403
        r.setRoomPolicy(RoomPolicy.Private)
        assertEquals(RoomPolicy.Public, r.state.value.roomPolicy)
        assertTrue(r.state.value.actionError!!.contains("403"))
    }

    @Test fun invitingPostsTheFriendAndMarksThemInvited() = runBlocking {
        val t = Recorder(); val r = repo(t)
        r.invite("u2")
        assertEquals(Triple("POST", "/me/room/invite", """{"userId":"u2"}"""), t.calls.last())
        assertEquals(setOf("u2"), r.state.value.invited)
    }

    @Test fun aFailedInviteDoesNotMarkAnyone() = runBlocking {
        val t = Recorder(failWith = 500); val r = repo(t)
        r.invite("u2")
        assertTrue(r.state.value.invited.isEmpty())
        assertTrue(r.state.value.actionError != null)
    }

    @Test fun theServersOwnInvitedListIsKept() = runBlocking {
        val t = Recorder()
        val r = FriendsRepository(FriendsClient(FriendsStore(MemoryKv()), { m, u, h, b ->
            if (u.endsWith("/friends")) HttpReply(200, """{"friends":[],"room":{"policy":"private","invited":["u9"]}}""") else t.send(m, u, h, b)
        }, "https://h.example") { "Naz" })
        r.refresh()
        assertEquals(setOf("u9"), r.state.value.invited)
        assertEquals(RoomPolicy.Private, r.state.value.roomPolicy)
    }

    @Test fun theListRefreshesEveryFewSecondsWhilePolled() = runTest {
        var refreshes = 0
        val api = object : FriendsApi {
            override suspend fun friends() = Result.success(emptyList<Friend>()).also { refreshes++ }
            override suspend fun setPolicy(friendId: String, policy: FriendPolicy) = Result.success(Unit)
            override suspend fun knock(roomCode: String) = error("unused")
            override suspend fun admit(roomCode: String, token: String) = error("unused")
            override suspend fun userId() = Result.success("me")
        }
        val r = FriendsRepository(api)
        backgroundScope.launch { r.poll() }
        runCurrent()
        assertEquals(1, refreshes)
        advanceTimeBy(FriendsRepository.POLL_MS * 3 + 1); runCurrent()
        assertEquals(4, refreshes)
    }

    // The UI never shows or asks for a code

    @Test fun noComposableReferencesARoomCode() {
        val root = listOf("src/main/java/in/melo/presentation", "app/src/main/java/in/melo/presentation").map(::File).first { it.exists() }
        val banned = listOf("roomCode", "rooms_code_hint", "rooms_join_title", "R.string.rooms_join,", "R.string.rooms_create", "RoomSessionHost.create", "lastRoom", "friends_identity_code", "bot_in_room")
        val hits = root.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            val text = f.readText()
            banned.filter { it in text }.map { "${f.name}: $it" }
        }.toList()
        assertEquals(emptyList<String>(), hits)
    }

    @Test fun theRoomTitleNeverFallsBackToTheCode() {
        val ui = `in`.melo.data.rooms.RoomUiState(roomCode = "ABCD")
        assertEquals("", ui.title) // set from the room's name or the host's; the code is not a title
    }
}
