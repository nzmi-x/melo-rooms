/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class FriendPolicy(val wire: String) {
    Always("always"), Ask("ask"), Never("never");

    companion object {
        /** Unknown or missing means the server default, ask. */
        fun fromWire(value: String?): FriendPolicy = entries.firstOrNull { it.wire == value } ?: Ask
    }
}

/** Who may walk into your own room. */
enum class RoomPolicy(val wire: String) {
    Public("public"), Ask("ask"), Private("private");

    companion object {
        /** Unknown or missing means the server default, ask first. */
        fun fromWire(value: String?): RoomPolicy = entries.firstOrNull { it.wire == value?.lowercase() } ?: Ask
    }
}

@Serializable data class RoomPolicyRequest(val policy: String)
@Serializable data class InviteRequest(val userId: String)

/** What this listener's own room is like, as the server reports it with the friends list. */
@Serializable
data class MyRoom(val policy: String = "ask", val invited: List<String> = emptyList())

@Serializable data class IdentityRequest(val name: String)
@Serializable data class IdentityResponse(val userId: String, val deviceToken: String, val name: String = "")
@Serializable data class PolicyRequest(val policy: String)
@Serializable data class AdmitRequest(val token: String)
@Serializable data class OkResponse(val ok: Boolean = true)
/** `GET /rooms/mine`: this listener's own room. */
@Serializable data class MineResponse(val policy: String? = null, val members: Int = 0)
@Serializable data class InviteEntry(val userId: String, val name: String = "")
/** `POST|GET /rooms/{me}/invite`: everyone invited to this listener's room. */
@Serializable data class InvitesResponse(val invites: List<InviteEntry> = emptyList())

/**
 * The server's `joinable` field: a string (`open`, `knock`, `invite`, `closed`), or, from older servers, a bool
 * (true reads as `open`, false as `closed`). Anything else reads as absent, and never fails the friends list.
 */
object EntrySerializer : kotlinx.serialization.KSerializer<String?> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor("entry", kotlinx.serialization.descriptors.PrimitiveKind.STRING)
    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): String? {
        val element = (decoder as? kotlinx.serialization.json.JsonDecoder)?.decodeJsonElement() ?: return decoder.decodeString()
        val primitive = element as? kotlinx.serialization.json.JsonPrimitive ?: return null
        if (primitive is kotlinx.serialization.json.JsonNull) return null
        primitive.booleanOrNull?.let { return if (it) "open" else "closed" }
        return primitive.content.trim().lowercase().takeIf { it.isNotEmpty() }
    }
    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: String?) {
        if (value == null) encoder.encodeString("") else encoder.encodeString(value)
    }
    private val kotlinx.serialization.json.JsonPrimitive.booleanOrNull: Boolean?
        get() = if (isString) null else content.toBooleanStrictOrNull()
}

/** What is playing in a friend's room, as the server's `room.listening` carries it. */
@Serializable
data class RoomListening(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val positionMs: Long = 0,
    val playing: Boolean = false,
)

/**
 * A friend's own room as this listener sees it: `{policy, joinable, members, listening, invited}`. No room code travels
 * here; a room is entered by its owner.
 */
@Serializable
data class FriendRoom(
    /** `public`, `ask` or `private`. The chip follows [entry]; this is the fallback when there is none. */
    val policy: String? = null,
    /** How this listener gets in, from the server's `joinable`: `open` and `invite` join directly, `knock` asks first, `closed` cannot. */
    @Serializable(with = EntrySerializer::class)
    @SerialName("joinable")
    val entry: String? = null,
    /** Who is in the room now; 0 means nobody could answer a knock. */
    val members: Int = 0,
    val listening: RoomListening? = null,
    /** This listener has been invited to that room. */
    val invited: Boolean = false,
)

@Serializable
data class Friend(
    val userId: String,
    val name: String = "",
    val online: Boolean = false,
    val policy: String = "ask",
    val room: FriendRoom? = null,
) {
    val joinPolicy: FriendPolicy get() = FriendPolicy.fromWire(policy)
}

@Serializable data class FriendsResponse(val friends: List<Friend> = emptyList(), val room: MyRoom? = null)

@Serializable
data class KnockResponse(val status: String, val token: String? = null)

/** How a room can be entered. Whether it is playing is separate: see [FriendsPresentation.playing]. */
enum class FriendStatus { Open, AskFirst, Private }

/** The friends list as the screen shows it. */
object FriendsPresentation {
    /** The server lists everyone who has the app; the screen shows everyone but this device's own identity. */
    fun others(all: List<Friend>, selfId: String?): List<Friend> =
        if (selfId == null) all else all.filterNot { it.userId == selfId }

    /**
     * A Join that enters the room directly (`open`, `invite`; an older server's bool true reads as open). It needs somebody
     * there or the owner online, or the join would only make an empty room. Never for `knock` or `closed`.
     */
    fun canJoin(friend: Friend): Boolean {
        val room = friend.room ?: return false
        return (room.entry == "open" || room.entry == "invite") && (friend.online || room.members > 0)
    }

    /** `knock`: Join asks first. Hidden when nobody is in the room, since no host could answer (the server refuses it too). */
    fun needsKnock(friend: Friend): Boolean {
        val room = friend.room ?: return false
        return room.entry == "knock" && room.members > 0
    }

    /** Whether the row shows a Join button at all. */
    fun showsJoin(friend: Friend): Boolean = canJoin(friend) || needsKnock(friend)

    /** The row's "invited" marker: they invited this listener (`room.invited`), or this listener invited them (the read-back list). */
    fun invitedMarker(friend: Friend, sent: Set<String>): Boolean = friend.room?.invited == true || friend.userId in sent

    /**
     * The access chip, from how this listener gets in; the room's `policy` when the server sent no `joinable`. Music
     * playing never changes it: a private room that plays is still Private. Null for a friend with no room.
     */
    fun status(friend: Friend): FriendStatus? {
        val room = friend.room ?: return null
        return when (room.entry) {
            "invite", "closed" -> FriendStatus.Private
            "knock" -> FriendStatus.AskFirst
            "open" -> FriendStatus.Open
            else -> when (room.policy?.lowercase()) {
                "private" -> FriendStatus.Private
                "public" -> FriendStatus.Open
                "ask" -> FriendStatus.AskFirst
                else -> null
            }
        }
    }

    /** Music is on in their room (the server's `room.listening.playing`), not merely that they sit in one. */
    fun playing(friend: Friend): Boolean = friend.room?.listening?.playing == true

    /** "title — artist" of their room's track while it plays; null when nothing does. */
    fun nowPlaying(friend: Friend): String? {
        val l = friend.room?.listening?.takeIf { it.playing } ?: return null
        val parts = listOfNotNull(l.title?.takeIf(String::isNotBlank), l.artist?.takeIf(String::isNotBlank))
        return parts.joinToString(" — ").ifEmpty { null }
    }
}
