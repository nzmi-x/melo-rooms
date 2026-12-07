/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.BotCardModel
import `in`.melo.data.rooms.BotState
import `in`.melo.data.rooms.RoomClient
import `in`.melo.data.rooms.RoomJson
import `in`.melo.data.rooms.RoomRefusal
import `in`.melo.data.rooms.RoomRejectedException
import `in`.melo.data.rooms.StateMessage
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

/**
 * Rooms belong to users: status chips, joining by owner, the room policy switch, invites, and no room code anywhere in
 * the UI. Every payload below has the shape the server really sends (see the golden files in the server's
 * tests/fixtures); [RoomContractLiveTest] runs the same client against that server.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnerRoomsTest {
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; explicitNulls = false; coerceInputValues = true }

    /** One `/friends` row as the server sends it: the friend-level `listening` is the legacy block and is ignored. */
    private fun row(
        joinable: String, members: Int = 1, policy: String = "ask", invited: Boolean = false, online: Boolean = true,
        listening: String = "null", legacy: String = "null",
    ) = json.decodeFromString(
        Friend.serializer(),
        """{"userId":"u2","name":"Mia","online":$online,"policy":"ask","listening":$legacy,"room":{"joinable":$joinable,"policy":"$policy","members":$members,"listening":$listening,"invited":$invited}}""",
    )

    private val playingNow = """{"title":"Weird Fishes","artist":"Radiohead","album":"In Rainbows","positionMs":1500,"playing":true}"""
    private val pausedNow = """{"title":"Weird Fishes","artist":"Radiohead","album":"In Rainbows","positionMs":1500,"playing":false}"""

    // The chip: access, never playback

    @Test fun theChipIsHowYouGetIn() {
        assertEquals(FriendStatus.Open, FriendsPresentation.status(row("\"open\"", policy = "public")))
        assertEquals(FriendStatus.AskFirst, FriendsPresentation.status(row("\"knock\"")))
        assertEquals(FriendStatus.Private, FriendsPresentation.status(row("\"invite\"", policy = "private", invited = true)))
        assertEquals(FriendStatus.Private, FriendsPresentation.status(row("\"closed\"", policy = "private")))
        assertNull(FriendsPresentation.status(Friend("f", "F")))
    }

    @Test fun playingNeverReplacesTheAccessChip() {
        val open = row("\"open\"", policy = "public", listening = playingNow)
        val ask = row("\"knock\"", listening = playingNow)
        val private = row("\"invite\"", policy = "private", invited = true, listening = playingNow)
        assertEquals(FriendStatus.Open, FriendsPresentation.status(open))
        assertEquals(FriendStatus.AskFirst, FriendsPresentation.status(ask))
        assertEquals("a private room that plays is still Private", FriendStatus.Private, FriendsPresentation.status(private))
        listOf(open, ask, private).forEach { assertTrue(FriendsPresentation.playing(it)) }
    }

    @Test fun sittingInARoomIsNotPlaying() {
        // an idle host, a paused room, and the legacy friend-level block that points at whatever room they sit in
        assertFalse(FriendsPresentation.playing(row("\"knock\"")))
        assertFalse(FriendsPresentation.playing(row("\"knock\"", listening = pausedNow)))
        val guest = row("\"knock\"", legacy = """{"roomCode":"XYZ789","title":null,"artist":null,"album":null,"positionMs":0}""")
        assertFalse("another person's room code in the old block says nothing", FriendsPresentation.playing(guest))
        assertNull(FriendsPresentation.nowPlaying(guest))
        assertNull(FriendsPresentation.nowPlaying(row("\"knock\"", listening = pausedNow)))
    }

    @Test fun theNowPlayingLineComesFromTheRoomsListening() {
        assertEquals("Weird Fishes — Radiohead", FriendsPresentation.nowPlaying(row("\"open\"", policy = "public", listening = playingNow)))
    }

    // Join

    @Test fun anAskRoomNobodyIsInHasNoJoin() {
        val empty = row("\"knock\"", members = 0)
        assertFalse(FriendsPresentation.needsKnock(empty)); assertFalse(FriendsPresentation.showsJoin(empty))
        val staffed = row("\"knock\"", members = 2)
        assertTrue(FriendsPresentation.needsKnock(staffed)); assertTrue(FriendsPresentation.showsJoin(staffed))
        assertFalse("a knock is never a direct join", FriendsPresentation.canJoin(staffed))
    }

    @Test fun anOpenRoomNeedsSomebodyThere() {
        assertFalse(FriendsPresentation.showsJoin(row("\"open\"", members = 0, online = false)))
        assertTrue(FriendsPresentation.canJoin(row("\"open\"", members = 0, online = true)))
        assertTrue(FriendsPresentation.canJoin(row("\"open\"", members = 1, online = false)))
        assertTrue(FriendsPresentation.canJoin(row("\"invite\"", invited = true, policy = "private")))
    }

    @Test fun aClosedRoomHasNoJoin() {
        val f = row("\"closed\"", policy = "private")
        assertFalse(FriendsPresentation.canJoin(f)); assertFalse(FriendsPresentation.needsKnock(f)); assertFalse(FriendsPresentation.showsJoin(f))
    }

    @Test fun theInvitedMarkerIsTheServersInvitedFlagOrYourOwnReadBackInvites() {
        assertTrue(FriendsPresentation.invitedMarker(row("\"open\"", policy = "public", invited = true), emptySet()))
        assertFalse(FriendsPresentation.invitedMarker(row("\"open\"", policy = "public"), emptySet()))
        assertTrue(FriendsPresentation.invitedMarker(row("\"closed\"", policy = "private"), setOf("u2")))
    }

    @Test fun aLegacyBooleanStillDecodesAndOddRowsDoNotBreakTheList() {
        assertEquals("open", row("true").room?.entry); assertEquals("closed", row("false").room?.entry)
        assertNull(row("null").room?.entry); assertNull(row("[1,2]").room?.entry)
        assertEquals("knock", row("\" Knock \"").room?.entry)
        val list = json.decodeFromString(FriendsResponse.serializer(), """{"friends":[{"userId":"a","room":{"joinable":"knock"}},{"userId":"b","room":{"joinable":true}}]}""")
        assertEquals(listOf("knock", "open"), list.friends.map { it.room?.entry })
    }

    @Test fun theWholeFriendsAnswerDecodes() {
        val r = json.decodeFromString(FriendsResponse.serializer(),
            """{"friends":[{"userId":"u2","name":"Mia","online":true,"policy":"ask","listening":null,"room":{"joinable":"open","policy":"public","members":1,"listening":$playingNow,"invited":true}}],"room":{"policy":"private","invited":["u2"]}}""")
        val room = r.friends.single().room!!
        assertEquals("public", room.policy); assertEquals(1, room.members); assertTrue(room.invited)
        assertEquals(true, room.listening?.playing); assertEquals("Weird Fishes", room.listening?.title)
        assertEquals("private", r.room?.policy); assertEquals(listOf("u2"), r.room?.invited)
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

    // The server holds the policy and the invites; the client reads them back

    /** The new server: `/friends` carries `room:{policy,invited}`. [policy] and [invites] are the server's state. */
    private class Server(var policy: String = "ask", val invites: MutableList<String> = mutableListOf(), var withRoom: Boolean = true, var failWith: Int? = null) : FriendsTransport {
        val calls = mutableListOf<Triple<String, String, String?>>()
        override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
            val path = url.substringAfter("h.example")
            calls += Triple(method, path, body)
            if (path == "/identity") return HttpReply(200, """{"userId":"me","deviceToken":"t","name":"Naz"}""")
            failWith?.let { if (path != "/friends") return HttpReply(it, """{"message":"nope"}""") }
            val list = invites.joinToString(",") { "\"$it\"" }
            return when {
                path == "/friends" -> HttpReply(200, """{"friends":[]${if (withRoom) ""","room":{"policy":"$policy","invited":[$list]}""" else ""}}""")
                path == "/rooms/mine" -> HttpReply(200, """{"code":"AB12CD","policy":"$policy","members":0,"listening":null}""")
                path == "/rooms/mine/policy" -> { policy = Regex("\"policy\":\"(\\w+)\"").find(body.orEmpty())!!.groupValues[1]; HttpReply(200, """{"ok":true,"policy":"$policy"}""") }
                path == "/rooms/me/invite" && method == "POST" -> { invites += Regex("\"userId\":\"(\\w+)\"").find(body.orEmpty())!!.groupValues[1]; HttpReply(200, invitesBody()) }
                path == "/rooms/me/invite" -> HttpReply(200, invitesBody())
                else -> HttpReply(404, """{"detail":"unknown owner"}""")
            }
        }
        fun invitesBody() = """{"invites":[${invites.joinToString(",") { """{"userId":"$it","name":"N"}""" }}]}"""
    }

    private fun repo(t: FriendsTransport, store: FriendsStore = FriendsStore(MemoryKv())) =
        FriendsRepository(FriendsClient(store, t, "https://h.example") { "Naz" })

    @Test fun beforeTheFirstAnswerNoPolicyIsGuessed() {
        assertNull(repo(Server()).state.value.roomPolicy)
    }

    @Test fun aColdStartReadsThePolicyAndInvitesTheServerHolds() = runBlocking {
        val server = Server(policy = "private", invites = mutableListOf("u9"))
        val cold = repo(server) // a fresh process: nothing is remembered locally
        cold.refresh()
        assertEquals(RoomPolicy.Private, cold.state.value.roomPolicy)
        assertEquals(setOf("u9"), cold.state.value.invited)
        assertEquals("one call is enough when the answer carries the room", listOf("GET /friends"), server.calls.filter { it.second != "/identity" }.map { "${it.first} ${it.second}" })
    }

    @Test fun aServerThatLeavesTheRoomOutIsAskedForItInstead() = runBlocking {
        val server = Server(policy = "public", invites = mutableListOf("u3"), withRoom = false)
        val cold = repo(server)
        cold.refresh()
        assertEquals(RoomPolicy.Public, cold.state.value.roomPolicy)
        assertEquals(setOf("u3"), cold.state.value.invited)
        assertEquals(listOf("GET /friends", "GET /rooms/mine", "GET /rooms/me/invite"), server.calls.filter { it.second != "/identity" }.map { "${it.first} ${it.second}" })
    }

    @Test fun invitesAreReplacedByEachReadNotAccumulated() = runBlocking {
        val server = Server(policy = "private", invites = mutableListOf("a", "b")); val r = repo(server)
        r.refresh(); assertEquals(setOf("a", "b"), r.state.value.invited)
        server.invites.remove("a") // revoked from another device
        r.refresh(); assertEquals(setOf("b"), r.state.value.invited)
        server.invites.clear()
        r.refresh(); assertTrue(r.state.value.invited.isEmpty())
    }

    @Test fun thePolicySwitchPostsTheChosenValueAndReadsItBack() = runBlocking {
        val server = Server(); val r = repo(server)
        for ((policy, wire) in listOf(RoomPolicy.Public to "public", RoomPolicy.Ask to "ask", RoomPolicy.Private to "private")) {
            r.setRoomPolicy(policy)
            assertEquals(Triple("POST", "/rooms/mine/policy", """{"policy":"$wire"}"""), server.calls.last { it.first == "POST" && it.second != "/identity" })
            assertEquals(policy, r.state.value.roomPolicy)
            assertEquals("what the server holds", wire, server.policy)
        }
    }

    @Test fun aRefusedPolicyIsPutBackAndSaysWhy() = runBlocking {
        val server = Server(); val r = repo(server)
        r.setRoomPolicy(RoomPolicy.Public)
        server.failWith = 403
        r.setRoomPolicy(RoomPolicy.Private)
        assertEquals(RoomPolicy.Public, r.state.value.roomPolicy)
        assertTrue(r.state.value.actionError!!.contains("403"))
    }

    @Test fun invitingUsesTheAuthenticatedOwnIdAndTakesTheServersList() = runBlocking {
        val server = Server(policy = "private", invites = mutableListOf("u1")); val r = repo(server)
        r.invite("u2") // a fresh client: the identity is registered first, so the path can name the owner
        val posted = server.calls.last { it.first == "POST" && it.second != "/identity" }
        assertEquals(Triple("POST", "/rooms/me/invite", """{"userId":"u2"}"""), posted)
        assertEquals("the server's list, not a local guess", setOf("u1", "u2"), r.state.value.invited)
        assertTrue(server.calls.none { it.second.contains("mine/invite") })
    }

    @Test fun aFailedInviteDoesNotMarkAnyone() = runBlocking {
        val server = Server(failWith = 500); val r = repo(server)
        r.invite("u2")
        assertTrue(r.state.value.invited.isEmpty())
        assertTrue(r.state.value.actionError != null)
    }

    @Test fun theListRefreshesEveryFewSecondsWhilePolled() = runTest {
        var refreshes = 0
        val api = object : FriendsApi {
            override suspend fun friends() = Result.success(emptyList<Friend>()).also { refreshes++ }
            override suspend fun setPolicy(friendId: String, policy: FriendPolicy) = Result.success(Unit)
            override suspend fun knock(ownerId: String) = error("unused")
            override suspend fun admit(ownerId: String, token: String) = error("unused")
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
        val banned = listOf("roomCode", "rooms_code_hint", "rooms_join_title", "R.string.rooms_join,", "R.string.rooms_create", "RoomSessionHost.create", "lastRoom", "friends_identity_code", "bot_in_room", "elsewhereRoom", "joinRoom(")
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

    // The routes

    private fun client(t: FriendsTransport) = FriendsClient(FriendsStore(MemoryKv()), t, "https://h.example") { "Naz" }

    @Test fun everyCallHitsTheExactRoute() = runBlocking {
        val server = Server(); val seen = mutableListOf<Pair<String, String>>()
        val t = FriendsTransport { m, u, h, b ->
            seen += m to u.substringAfter("h.example")
            when {
                u.endsWith("/knock") -> HttpReply(200, """{"status":"pending","token":null}""")
                u.endsWith("/admit") -> HttpReply(200, """{"type":"state","hostId":"h"}""")
                else -> server.send(m, u, h, b)
            }
        }
        val c = client(t)
        c.setRoomPolicy(RoomPolicy.Private)
        c.invite("u2")
        c.knock("owner-7")
        c.admit("owner-7", "tok")
        c.overview()
        assertEquals(
            listOf(
                "POST" to "/identity", "POST" to "/rooms/mine/policy", "POST" to "/rooms/me/invite",
                "POST" to "/rooms/owner-7/knock", "POST" to "/rooms/owner-7/admit", "GET" to "/friends",
            ),
            seen,
        )
    }

    @Test fun thereIsNoMineAliasForInvites() {
        assertEquals("/rooms/u1/invite", Routes.invite("u1"))
        assertTrue(Routes.invite("u1") != "/rooms/mine/invite")
    }

    @Test fun admitAndKnockNameTheOwnerNotARoomCode() = runTest {
        val knocked = mutableListOf<String>(); val admitted = mutableListOf<String>()
        val api = object : FriendsApi {
            override suspend fun friends() = Result.success(emptyList<Friend>())
            override suspend fun setPolicy(friendId: String, policy: FriendPolicy) = Result.success(Unit)
            override suspend fun knock(ownerId: String): Result<KnockOutcome> { knocked += ownerId; return Result.success(KnockOutcome.Pending) }
            override suspend fun admit(ownerId: String, token: String): Result<StateMessage> { admitted += ownerId; return Result.success(StateMessage(hostId = "h")) }
            override suspend fun userId() = Result.success("me")
        }
        val flow = JoinFlow(backgroundScope, api, { LobbySocket(backgroundScope, "wss://h", Identity("me", "t", "Naz"), RoomConnector { _, block ->
            block(object : `in`.melo.data.rooms.RoomSession {
                override suspend fun send(text: String) = Unit
                override suspend fun receive(onText: suspend (String) -> Unit) { onText("""{"type":"knockResult","status":"admitted","token":"tok"}""") }
            })
        }).open() })
        flow.join("owner-7"); runCurrent()
        assertEquals(listOf("owner-7"), knocked)
        assertEquals("admission is taken on the same owner", listOf("owner-7"), admitted)
        assertEquals("owner-7", (flow.state.value as JoinState.Admitted).ownerId)
    }

    @Test fun aNotFoundSaysTheStatusAndThePath() = runBlocking {
        val server = Server(); val r = repo(server)
        r.refresh()
        server.failWith = 404
        r.setRoomPolicy(RoomPolicy.Private)
        val message = r.state.value.actionError!!
        assertTrue(message, message.contains("404") && message.contains("POST /rooms/mine/policy"))
        val failure = client(server).invite("u2").exceptionOrNull()!!
        assertTrue(FriendsErrors.describe(failure).contains("POST /rooms/me/invite"))
    }

    @Test fun aRefusedPolicyDoesNotRefresh() = runBlocking {
        val server = Server(); val r = repo(server)
        r.refresh()
        val before = server.calls.count { it.second == "/friends" }
        server.failWith = 404
        r.setRoomPolicy(RoomPolicy.Public)
        assertEquals(before, server.calls.count { it.second == "/friends" })
    }

    // Terminal closes, by status and reason

    @Test fun closesAreClassifiedByStatusAndReason() {
        fun of(code: Int, reason: String) = RoomRefusal.of(code, reason)
        assertEquals(RoomRefusal.SeatTaken, of(4403, "seat taken"))
        assertEquals(RoomRefusal.AdmissionRequired, of(4403, "admission required"))
        assertEquals(RoomRefusal.InviteOnly, of(4403, "invite only"))
        assertEquals("an owner who made the room private while you were in it", RoomRefusal.InviteOnly, of(4403, "room is private"))
        assertEquals(RoomRefusal.RoomFull, of(4403, "room is full"))
        assertEquals(RoomRefusal.BadIdentity, of(4401, "bad device token"))
        assertEquals(RoomRefusal.UnknownRoom, of(4404, "unknown owner"))
        assertEquals(RoomRefusal.UnknownRoom, of(4404, "unknown room"))
        assertEquals(RoomRefusal.BadRequest, of(4400, "room or user required"))
        assertEquals(RoomRefusal.Rejected, of(4403, "something new"))
        assertEquals(setOf(4400, 4401, 4403, 4404), RoomRefusal.TERMINAL_CODES)
        assertFalse("4000 (replaced by a newer connection) is retried", RoomRefusal.terminal(4000))
    }

    @Test fun everyTerminalCloseStopsTheClientAndSaysWhich() = runTest {
        for ((code, reason, wire) in listOf(
            Triple(4401, "bad device token", "bad_identity"), Triple(4404, "unknown owner", "unknown_room"),
            Triple(4400, "room or user required", "bad_request"), Triple(4403, "invite only", "invite_only"),
            Triple(4403, "admission required", "admission_required"), Triple(4403, "room is full", "room_full"), Triple(4403, "seat taken", "seat_taken"),
        )) {
            var attempts = 0
            val c = RoomClient(backgroundScope, "wss://h", "u2", "naz", null, RoomConnector { _, _ -> attempts++; throw RoomRejectedException(code, reason) }, owner = "u2", log = {})
            c.start(); runCurrent(); advanceTimeBy(120_000); runCurrent()
            assertEquals("$code $reason is not retried", 1, attempts)
            assertEquals(wire, c.state.value.lastError?.code)
            assertEquals(reason, c.state.value.lastError?.message)
        }
    }

    @Test fun aReplacedSocketIsStillRetried() = runTest {
        var attempts = 0
        val c = RoomClient(backgroundScope, "wss://h", "u2", "naz", null, RoomConnector { _, _ -> attempts++; error("closed 4000") }, owner = "u2", log = {})
        c.start(); runCurrent(); advanceTimeBy(5_000); runCurrent()
        assertTrue(attempts >= 2)
    }

    // The permanent room's state and the bot

    @Test fun thePermanentRoomsStateCarriesItsPolicy() {
        val state = RoomJson.decodeResult(
            """{"type":"state","at":1,"bot":null,"hostId":"m1","hostName":"Naz","index":-1,"members":[{"id":"m1","name":"Naz"}],"name":"Naz","playing":false,"policy":"private","positionMs":0,"queue":[],"seat":"s_x","serverTime":5,"you":"m1"}""",
        ).getOrThrow() as StateMessage
        assertEquals("private", state.policy)
    }

    @Test fun anElsewhereBotNeverShowsHereControls() {
        val wire = json.decodeFromString(BotState.serializer(),
            """{"connected":false,"following":false,"volume":100,"muted":false,"channelId":null,"channelName":"General","channels":[],"room":"ZZZ999","reason":"elsewhere"}""")
        assertTrue(wire.isElsewhere)
        val host = BotCardModel.of(wire, isHost = true) // no room code of our own is known, or needed
        assertTrue(host.elsewhere)
        assertFalse("no stop, volume or mute for a bot that is not here", host.controlsVisible)
        assertTrue(host.moveHere)
        assertNull("the channel of another room is not ours", host.currentChannel)
        val guest = BotCardModel.of(wire, isHost = false)
        assertTrue(guest.elsewhere); assertFalse(guest.controlsVisible); assertNull(guest.toggle)
    }

    @Test fun aBotHereKeepsItsControls() {
        val here = json.decodeFromString(BotState.serializer(),
            """{"connected":true,"following":true,"volume":80,"muted":false,"channelId":"1","channelName":"General","channels":[],"room":"AB12CD","reason":null}""")
        val host = BotCardModel.of(here, isHost = true)
        assertFalse(host.elsewhere); assertTrue(host.controlsVisible); assertEquals(BotCardModel.Toggle.Stop, host.toggle)
    }
}
