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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder

/*
 * Permanent rooms, admission and friends: the pure seams. Every request is built, and every answer
 * read, here, so the wire contract (backend/permanent_rooms.go) is checked on the JVM with no network.
 */

/** Lenient reading: unknown fields pass, and a `null` where a list or a default stands takes the default. */
internal val roomsJson = Json { ignoreUnknownKeys = true; coerceInputValues = true; encodeDefaults = false; explicitNulls = false }

/** One call to the Together server's room API, fully built before anything touches the network. */
internal data class RoomRequest(
    val url: String, val bearer: String?, val body: String?,
    val userSecret: String? = null, val knockSecret: String? = null,
) {
    /** Headers for this call: the room token, and the per-user / knock secrets when held. */
    fun headers(): Map<String, String> = buildMap {
        bearer?.let { put("Authorization", "Bearer $it") }
        userSecret?.takeIf(String::isNotBlank)?.let { put("X-User-Secret", it) }
        knockSecret?.takeIf(String::isNotBlank)?.let { put("X-Knock-Secret", it) }
    }
}

internal const val USER_SECRET_HEADER = "X-User-Secret"
internal const val KNOCK_SECRET_HEADER = "X-Knock-Secret"

private fun base(server: String) = server.trim().trimEnd('/')
private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")

internal fun registerRequest(server: String, join: JoinRequest, userSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/users/register", null, roomsJson.encodeToString(JoinRequest.serializer(), join), userSecret = userSecret)

internal fun friendsRequest(server: String, userId: String, userSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/friends?userId=${encode(userId)}", null, null, userSecret = userSecret)

internal fun policyRequest(server: String, token: String?, policy: String, userSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/rooms/mine/policy", token, buildJsonObject { put("policy", policy) }.toString(), userSecret = userSecret)

internal fun inviteRequest(server: String, token: String?, userId: String, userSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/rooms/mine/invite", token, guestBody(userId).toString(), userSecret = userSecret)

internal fun revokeRequest(server: String, token: String?, userId: String, userSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/rooms/mine/revoke", token, guestBody(userId).toString(), userSecret = userSecret)

private fun guestBody(userId: String): JsonObject = buildJsonObject { put("userId", userId) }

/** A knock carries the same body as a join; [rejoinToken] is this device's token when it is already in the room. */
internal fun knockRequest(server: String, code: String, join: JoinRequest, rejoinToken: String?, userSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/parties/${code.uppercase()}/knock", rejoinToken, roomsJson.encodeToString(JoinRequest.serializer(), join), userSecret = userSecret)

internal fun knockStatusRequest(server: String, code: String, userId: String, knockSecret: String? = null): RoomRequest =
    RoomRequest("${base(server)}/api/parties/${code.uppercase()}/knock/status?userId=${encode(userId)}", null, null, knockSecret = knockSecret)

internal fun knockAnswerRequest(server: String, code: String, token: String, knockUserId: String, accept: Boolean): RoomRequest =
    RoomRequest(
        "${base(server)}/api/parties/${code.uppercase()}/knock/answer", token,
        buildJsonObject { put("knockUserId", knockUserId); put("accept", accept) }.toString(),
    )

/** The server's `{error, message}` refusal as an exception, whatever the body held. */
internal fun roomFailure(status: Int, body: String): Together.TogetherException {
    val error = runCatching { roomsJson.decodeFromString(ApiError.serializer(), body) }.getOrNull()
    return Together.TogetherException(
        error?.code?.takeIf(String::isNotBlank) ?: "http_$status",
        error?.message?.takeIf(String::isNotBlank) ?: "The Together server said $status.",
        status,
    )
}

private fun isSuccess(status: Int) = status in 200..299

internal fun parseMyRoom(status: Int, body: String): MyRoom {
    if (!isSuccess(status)) throw roomFailure(status, body)
    return roomsJson.decodeFromString(MyRoom.serializer(), body)
}

internal fun parseFriends(status: Int, body: String): List<Friend> {
    if (!isSuccess(status)) throw roomFailure(status, body)
    return roomsJson.decodeFromString(FriendsPage.serializer(), body).friends
}

internal fun parsePolicy(status: Int, body: String): String {
    if (!isSuccess(status)) throw roomFailure(status, body)
    return roomsJson.parseToJsonElement(body).jsonObject["policy"]?.jsonPrimitive?.content
        ?: throw Together.TogetherException("bad_response", "The Together server sent no policy.", status)
}

internal fun parseInvited(status: Int, body: String): List<String> {
    if (!isSuccess(status)) throw roomFailure(status, body)
    val invited = roomsJson.parseToJsonElement(body).jsonObject["invited"]
    return runCatching { invited?.jsonArray?.map { it.jsonPrimitive.content } }.getOrNull().orEmpty()
}

/** What a knock came to. A refusal that is no answer of the room's own (no such room, full) is thrown instead. */
sealed interface KnockResult {
    data class Joined(val membership: RoomMembership) : KnockResult
    data class Pending(val knockSecret: String = "") : KnockResult
    data object Denied : KnockResult
    data object HostOffline : KnockResult
}

internal fun knockSecretOf(body: String): String =
    runCatching { roomsJson.parseToJsonElement(body).jsonObject["knockSecret"]?.jsonPrimitive?.content }.getOrNull().orEmpty()

/** Where an earlier knock stands. Accepted/denied are retained until the knock TTL, so re-reading them is safe. */
sealed interface KnockStatus {
    data object Pending : KnockStatus
    data class Accepted(val membership: RoomMembership) : KnockStatus
    data object Denied : KnockStatus
    data object None : KnockStatus
}

private fun statusOf(body: String): String? =
    runCatching { roomsJson.parseToJsonElement(body).jsonObject["status"]?.jsonPrimitive?.content }.getOrNull()

internal fun parseKnock(status: Int, body: String): KnockResult {
    val said = statusOf(body)
    return when {
        isSuccess(status) && said == "joined" -> KnockResult.Joined(roomsJson.decodeFromString(RoomMembership.serializer(), body))
        isSuccess(status) && said == "pending" -> KnockResult.Pending(knockSecretOf(body))
        status == 403 && said == "denied" -> KnockResult.Denied
        status == 409 && said == "host_offline" -> KnockResult.HostOffline
        isSuccess(status) -> throw Together.TogetherException("bad_response", "The Together server sent an unknown answer.", status)
        else -> throw roomFailure(status, body)
    }
}

internal fun parseKnockStatus(status: Int, body: String): KnockStatus {
    if (!isSuccess(status)) throw roomFailure(status, body)
    return when (statusOf(body)) {
        "pending" -> KnockStatus.Pending
        "accepted" -> KnockStatus.Accepted(roomsJson.decodeFromString(RoomMembership.serializer(), body))
        "denied" -> KnockStatus.Denied
        else -> KnockStatus.None
    }
}

/** A `knock` socket frame added to those waiting: one per user, the newest name kept, first come first. */
internal fun addKnock(knocks: List<Knock>, frame: JsonObject): List<Knock> {
    val userId = frame["userId"]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotEmpty) ?: return knocks
    val name = frame["displayName"]?.jsonPrimitive?.content.orEmpty()
    val at = knocks.indexOfFirst { it.userId == userId }
    return if (at < 0) knocks + Knock(userId, name) else knocks.toMutableList().also { it[at] = Knock(userId, name.ifBlank { knocks[at].displayName }) }
}

/** Knocks from a welcome frame's `knocks[]` (host of a permanent room), deduped by user. */
internal fun seedKnocks(frameKnocks: List<Knock>): List<Knock> {
    val out = mutableListOf<Knock>()
    for (k in frameKnocks) {
        val at = out.indexOfFirst { it.userId == k.userId }
        if (at < 0) out += k else out[at] = Knock(k.userId, k.displayName.ifBlank { out[at].displayName })
    }
    return out
}

/** Parse welcome-frame knocks entries; malformed entries are skipped. */
internal fun knocksFromFrame(frame: JsonObject): List<Knock> = runCatching {
    frame["knocks"]?.jsonArray?.mapNotNull { el ->
        val o = el.jsonObject
        val userId = o["userId"]?.jsonPrimitive?.content?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        Knock(userId, o["displayName"]?.jsonPrimitive?.content.orEmpty())
    }.orEmpty()
}.getOrDefault(emptyList())

/** Knocks no longer waiting once [members] is the room: whoever is in it now came in, by this host's answer or another way. */
internal fun pruneKnocks(knocks: List<Knock>, members: List<RoomMember>): List<Knock> {
    if (knocks.isEmpty()) return knocks
    val inside = members.mapTo(HashSet(), RoomMember::userId)
    return knocks.filter { it.userId !in inside }
}

/** How a friend's row behaves when tapped. */
enum class FriendAccess { KNOCK, INVITE_ONLY, NO_ROOM }

fun friendAccess(friend: Friend): FriendAccess {
    val room = friend.room ?: return FriendAccess.NO_ROOM
    if (room.code.isBlank()) return FriendAccess.NO_ROOM
    return if (room.policy == RoomPolicy.PRIVATE && !room.invited) FriendAccess.INVITE_ONLY else FriendAccess.KNOCK
}
