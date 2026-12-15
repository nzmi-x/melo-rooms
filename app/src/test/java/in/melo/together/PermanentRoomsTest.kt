/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Permanent rooms, knocks and friends as the app speaks them: request building and parsing, no network. */
class PermanentRoomsTest {
    private val server = "https://together.example.com"
    private val token = "host-token-1"

    private fun parse(body: String?): JsonObject = Json.parseToJsonElement(body!!).jsonObject

    // The shape handleFriends writes: one friend listening, one live but idle with an invite, one offline, one without a room.
    private val friendsFixture = """
        {"friends":[
          {"userId":"u-ana","displayName":"Ana","room":{"code":"ABC234","policy":"public","invited":false,"live":true,"memberCount":2,
            "listening":{"playing":true,"title":"Song","artist":"Band"}}},
          {"userId":"u-bo","displayName":"Bo","room":{"code":"DEF567","policy":"private","invited":true,"live":true,"memberCount":0,"listening":null}},
          {"userId":"u-cy","displayName":"Cy","room":{"code":"GHJ789","policy":"private","invited":false,"live":false,"memberCount":0,"listening":null}},
          {"userId":"u-di","displayName":"Di","room":null, "extra":"ignored"}
        ]}
    """.trimIndent()

    @Test fun friendsPayloadParses() {
        val friends = parseFriends(200, friendsFixture)
        assertEquals(listOf("u-ana", "u-bo", "u-cy", "u-di"), friends.map(Friend::userId))
        val ana = friends[0].room!!
        assertEquals("ABC234", ana.code)
        assertEquals(RoomPolicy.PUBLIC, ana.policy)
        assertFalse(ana.invited)
        assertTrue(ana.live)
        assertEquals(2, ana.memberCount)
        assertEquals(FriendListening(playing = true, title = "Song", artist = "Band"), ana.listening)

        val bo = friends[1].room!!
        assertTrue(bo.invited)
        assertNull(bo.listening)
        assertNull(friends[3].room)
    }

    @Test fun friendAccessFollowsPolicyAndInvite() {
        val friends = parseFriends(200, friendsFixture)
        assertEquals(listOf(FriendAccess.KNOCK, FriendAccess.KNOCK, FriendAccess.INVITE_ONLY, FriendAccess.NO_ROOM), friends.map(::friendAccess))
        assertEquals(FriendAccess.KNOCK, friendAccess(Friend("x", room = FriendRoom(code = "AAA222", policy = RoomPolicy.ASK))))
    }

    @Test fun emptyAndUnknownFriends() {
        assertEquals(emptyList<Friend>(), parseFriends(200, """{"friends":[]}"""))
        try {
            parseFriends(404, """{"error":"unknown_user","message":"That user is not registered."}"""); fail()
        } catch (e: Together.TogetherException) {
            assertEquals("unknown_user", e.code); assertEquals(404, e.status)
        }
    }

    @Test fun registrationParses() {
        val room = parseMyRoom(200, """{"userId":"me","code":"XYZ234","policy":"ask","invited":["u-bo"]}""")
        assertEquals(MyRoom("me", "XYZ234", RoomPolicy.ASK, invited = listOf("u-bo")), room)
        // A Go nil slice arrives as null.
        assertEquals(emptyList<String>(), parseMyRoom(200, """{"userId":"me","code":"XYZ234","policy":"private","invited":null}""").invited)
    }

    @Test fun registrationSendsTheJoinBody() {
        val request = registerRequest("$server/", JoinRequest(userId = "dev-1", deviceId = "dev-1", displayName = "Me"))
        assertEquals("$server/api/users/register", request.url)
        assertNull(request.bearer)
        assertEquals(mapOf("userId" to "dev-1", "deviceId" to "dev-1", "displayName" to "Me"),
            parse(request.body).mapValues { it.value.jsonPrimitive.content })
    }

    @Test fun friendsAndStatusAreGetsWithTheUserInTheQuery() {
        val friends = friendsRequest(server, "a b&c")
        assertEquals("$server/api/friends?userId=a+b%26c", friends.url)
        assertNull(friends.body); assertNull(friends.bearer)
        val status = knockStatusRequest(server, "abc234", "dev-1")
        assertEquals("$server/api/parties/ABC234/knock/status?userId=dev-1", status.url)
        assertNull(status.body)
    }

    @Test fun policyInviteRevokeCarryTheHostTokenAndExactFields() {
        val policy = policyRequest(server, token, RoomPolicy.PRIVATE)
        assertEquals("$server/api/rooms/mine/policy", policy.url)
        assertEquals(token, policy.bearer)
        assertEquals("""{"policy":"private"}""", policy.body)

        val invite = inviteRequest(server, token, "u-bo")
        assertEquals("$server/api/rooms/mine/invite", invite.url)
        assertEquals(token, invite.bearer)
        assertEquals("""{"userId":"u-bo"}""", invite.body)

        val revoke = revokeRequest(server, token, "u-bo")
        assertEquals("$server/api/rooms/mine/revoke", revoke.url)
        assertEquals(token, revoke.bearer)
        assertEquals("""{"userId":"u-bo"}""", revoke.body)
    }

    @Test fun answerCarriesTheKnockerAndABoolean() {
        for (accept in listOf(true, false)) {
            val answer = knockAnswerRequest(server, "abc234", token, "u-ana", accept)
            assertEquals("$server/api/parties/ABC234/knock/answer", answer.url)
            assertEquals(token, answer.bearer)
            val body = parse(answer.body)
            assertEquals(setOf("knockUserId", "accept"), body.keys)
            assertEquals("u-ana", body.getValue("knockUserId").jsonPrimitive.content)
            assertFalse(body.getValue("accept").jsonPrimitive.isString)
            assertEquals(accept, body.getValue("accept").jsonPrimitive.boolean)
        }
    }

    @Test fun knockCarriesTheJoinBodyAndAnOptionalRejoinToken() {
        val join = JoinRequest(userId = "dev-1", deviceId = "dev-1", displayName = "Me")
        val fresh = knockRequest(server, "abc234", join, null)
        assertEquals("$server/api/parties/ABC234/knock", fresh.url)
        assertNull(fresh.bearer)
        assertEquals("dev-1", parse(fresh.body).getValue("userId").jsonPrimitive.content)
        assertEquals("held", knockRequest(server, "ABC234", join, "held").bearer)
    }

    @Test fun policyAndInvitedResponsesParse() {
        assertEquals("public", parsePolicy(200, """{"policy":"public"}"""))
        assertEquals(listOf("a", "b"), parseInvited(200, """{"invited":["a","b"]}"""))
        assertEquals(emptyList<String>(), parseInvited(200, """{"invited":[]}"""))
        for ((status, code) in listOf(401 to "bad_token", 403 to "host_only", 404 to "no_room", 422 to "invalid_policy")) {
            try {
                parsePolicy(status, """{"error":"$code","message":"m"}"""); fail()
            } catch (e: Together.TogetherException) {
                assertEquals(code, e.code); assertEquals(status, e.status)
            }
        }
    }

    private val membership = """"code":"ABC234","token":"tok","you":{"memberId":"m1","userId":"dev-1","displayName":"Me","isHost":false},
        "party":{"code":"ABC234","name":"","members":[{"memberId":"m1","userId":"dev-1"}],"maxMembers":5}"""

    @Test fun knockAnswersParse() {
        val joined = parseKnock(200, """{"status":"joined",$membership}""")
        assertTrue(joined is KnockResult.Joined)
        assertEquals("tok", (joined as KnockResult.Joined).membership.token)
        assertEquals("ABC234", joined.membership.code)
        assertEquals(KnockResult.Pending(""), parseKnock(200, """{"status":"pending"}"""))
        assertEquals(KnockResult.Denied, parseKnock(403, """{"status":"denied","error":"denied"}"""))
        assertEquals(KnockResult.HostOffline, parseKnock(409, """{"status":"host_offline","error":"host_offline"}"""))
    }

    @Test fun knockRefusalsThatAreNotAnswersThrow() {
        for ((status, body, code) in listOf(
            Triple(404, """{"error":"no_such_party","message":"No party with that code."}""", "no_such_party"),
            Triple(409, """{"error":"party_full","message":"This party is full (5 devices)."}""", "party_full"),
            Triple(429, """{"error":"too_many_knocks","message":"Too many."}""", "too_many_knocks"),
            Triple(502, "<html>bad gateway</html>", "http_502"),
        )) {
            try {
                parseKnock(status, body); fail("$status should throw")
            } catch (e: Together.TogetherException) {
                assertEquals(code, e.code); assertEquals(status, e.status)
            }
        }
    }

    @Test fun knockStatusParsesAllFourShapes() {
        assertEquals(KnockStatus.Pending, parseKnockStatus(200, """{"status":"pending"}"""))
        val accepted = parseKnockStatus(200, """{"status":"accepted",$membership}""")
        assertTrue(accepted is KnockStatus.Accepted)
        assertEquals("tok", (accepted as KnockStatus.Accepted).membership.token)
        assertEquals(KnockStatus.Denied, parseKnockStatus(200, """{"status":"denied"}"""))
        assertEquals(KnockStatus.None, parseKnockStatus(200, """{"status":"none"}"""))
        try {
            parseKnockStatus(404, """{"error":"no_such_party","message":"x"}"""); fail()
        } catch (e: Together.TogetherException) { assertEquals("no_such_party", e.code) }
    }

    private fun knockFrame(userId: String?, name: String?) = buildJsonObject {
        put("type", "knock"); userId?.let { put("userId", it) }; name?.let { put("displayName", it) }
    }

    @Test fun knockFramesDedupeByUser() {
        var knocks = emptyList<Knock>()
        knocks = addKnock(knocks, knockFrame("u-ana", "Ana"))
        knocks = addKnock(knocks, knockFrame("u-bo", "Bo"))
        knocks = addKnock(knocks, knockFrame("u-ana", "Ana B"))
        assertEquals(listOf(Knock("u-ana", "Ana B"), Knock("u-bo", "Bo")), knocks)
        // A repeat without a name keeps the one known; a frame without a user adds nothing.
        knocks = addKnock(knocks, knockFrame("u-bo", null))
        assertEquals(Knock("u-bo", "Bo"), knocks[1])
        assertEquals(knocks, addKnock(knocks, knockFrame(null, "Ghost")))
        assertEquals(knocks, addKnock(knocks, knockFrame("  ", "Blank")))
    }

    @Test fun knocksClearOnceTheUserIsInTheRoom() {
        val knocks = listOf(Knock("u-ana", "Ana"), Knock("u-bo", "Bo"))
        val members = listOf(RoomMember(memberId = "m1", userId = "host"), RoomMember(memberId = "m2", userId = "u-ana"))
        assertEquals(listOf(Knock("u-bo", "Bo")), pruneKnocks(knocks, members))
        assertEquals(emptyList<Knock>(), pruneKnocks(emptyList(), members))
    }

    @Test fun secretHeadersAreBuiltOnlyWhenHeld() {
        val req = RoomRequest("https://x", "tok", null, userSecret = "u-secret", knockSecret = "k-secret")
        assertEquals("Bearer tok", req.headers()["Authorization"])
        assertEquals("u-secret", req.headers()[USER_SECRET_HEADER])
        assertEquals("k-secret", req.headers()[KNOCK_SECRET_HEADER])
        val bare = RoomRequest("https://x", null, null, userSecret = " ", knockSecret = null)
        assertTrue(bare.headers().isEmpty())
        val join = JoinRequest(userId = "dev-1", deviceId = "dev-1", displayName = "Me")
        assertEquals("u-secret", registerRequest(server, join, "u-secret").headers()[USER_SECRET_HEADER])
        assertEquals("u-secret", knockRequest(server, "ABC234", join, null, "u-secret").headers()[USER_SECRET_HEADER])
        assertEquals("k-secret", knockStatusRequest(server, "ABC234", "dev-1", "k-secret").headers()[KNOCK_SECRET_HEADER])
        assertEquals("u-secret", friendsRequest(server, "dev-1", "u-secret").headers()[USER_SECRET_HEADER])
    }

    @Test fun registrationParsesReturnedSecret() {
        val room = parseMyRoom(200, """{"userId":"me","code":"XYZ234","policy":"ask","secret":"abc123","invited":[]}""")
        assertEquals("abc123", room.secret)
        assertEquals("", parseMyRoom(200, """{"userId":"me","code":"XYZ234","policy":"ask"}""").secret)
    }

    @Test fun knockPendingCarriesKnockSecret() {
        val p = parseKnock(200, """{"status":"pending","knockSecret":"ks-1"}""")
        assertEquals(KnockResult.Pending("ks-1"), p)
        assertEquals("ks-1", knockSecretOf("""{"knockSecret":"ks-1"}"""))
        assertEquals("", knockSecretOf("""{"status":"pending"}"""))
    }

    @Test fun permanentParsesFromWireAndPreviewAndDefaultsFalse() {
        val snap = roomsJson.decodeFromString(RoomSnapshot.serializer(), """{"code":"ABC234","permanent":true}""")
        assertTrue(snap.permanent)
        assertFalse(roomsJson.decodeFromString(RoomSnapshot.serializer(), """{"code":"ABC234"}""").permanent)
        val prev = roomsJson.decodeFromString(RoomPreview.serializer(), """{"code":"ABC234","permanent":true,"memberCount":2}""")
        assertTrue(prev.permanent)
        assertFalse(roomsJson.decodeFromString(RoomPreview.serializer(), """{"code":"ABC234"}""").permanent)
        val joined = parseKnock(200, """{"status":"joined","code":"ABC234","token":"t","you":{"memberId":"m1","userId":"dev-1"},"party":{"code":"ABC234","permanent":true}}""")
        assertTrue((joined as KnockResult.Joined).membership.party.permanent)
    }

    @Test fun welcomeKnocksSeedDeduped() {
        val frame = buildJsonObject { put("type", "welcome"); put("knocks", kotlinx.serialization.json.buildJsonArray {
            add(buildJsonObject { put("userId", "u-a"); put("displayName", "Ana") })
            add(buildJsonObject { put("userId", "u-a"); put("displayName", "Ana B") })
            add(buildJsonObject { put("displayName", "Ghost") })
        }) }
        val seeded = seedKnocks(knocksFromFrame(frame))
        assertEquals(listOf(Knock("u-a", "Ana B")), seeded)
    }
}
