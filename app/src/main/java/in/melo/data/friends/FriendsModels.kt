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

@Serializable
data class Listening(
    val roomCode: String,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val positionMs: Long = 0,
)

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

/** A friend's own room, by owner: no code is needed to join it (the code, if sent, is an internal fallback). */
@Serializable
data class FriendRoom(
    val code: String? = null,
    /** `public`, `ask` or `private`. */
    val policy: String? = null,
    val playing: Boolean = false,
    /** How this listener gets in, from the server's `joinable`: `open` and `invite` join directly, `knock` asks first, `closed` cannot. */
    @Serializable(with = EntrySerializer::class)
    @SerialName("joinable")
    val entry: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val positionMs: Long = 0,
)

@Serializable
data class Friend(
    val userId: String,
    val name: String = "",
    val online: Boolean = false,
    val policy: String = "ask",
    val listening: Listening? = null,
    val room: FriendRoom? = null,
) {
    val joinPolicy: FriendPolicy get() = FriendPolicy.fromWire(policy)
}

@Serializable data class FriendsResponse(val friends: List<Friend> = emptyList(), val room: MyRoom? = null)

@Serializable
data class KnockResponse(val status: String, val token: String? = null)

enum class FriendStatus { Open, AskFirst, Private, Playing }

/** The friends list as the screen shows it. */
object FriendsPresentation {
    /** The server lists everyone who has the app; the screen shows everyone but this device's own identity. */
    fun others(all: List<Friend>, selfId: String?): List<Friend> =
        if (selfId == null) all else all.filterNot { it.userId == selfId }

    /** Internal only: the code a knock is made on when the friend's room asks first. Never shown. */
    fun joinRoom(friend: Friend): String? = friend.room?.code?.takeIf(String::isNotBlank) ?: friend.listening?.roomCode

    /** A Join that enters the room directly: `open` and `invite` (and an older server's bool true, read as open). Never `knock`. */
    fun canJoin(friend: Friend): Boolean {
        val room = friend.room ?: return friend.listening != null // an older server: a friend in a room
        return when (room.entry) { null, "open", "invite" -> true; else -> false }
    }

    /** `knock`: Join is shown but the room must be asked first (the knock flow), not entered. */
    fun needsKnock(friend: Friend): Boolean = friend.room?.entry == "knock"

    /** Whether the row shows a Join button at all: a direct join or a knock; never for `closed`. */
    fun showsJoin(friend: Friend): Boolean = canJoin(friend) || needsKnock(friend)

    /** The row's "invited" marker: the server's `invite` entry for this listener, or an invite this listener sent. */
    fun invitedMarker(friend: Friend, sent: Set<String>): Boolean = friend.room?.entry == "invite" || friend.userId in sent

    /**
     * The chip: a room that is `invite`/`closed` is Private; music on (a `listening` block, or the room playing) is Playing;
     * then `knock` is Ask first and `open` is Open. Null for a friend with no room.
     */
    fun status(friend: Friend): FriendStatus? {
        val room = friend.room
        val entry = room?.entry
        return when {
            entry == "invite" || entry == "closed" || (entry == null && room?.policy.equals("private", true)) -> FriendStatus.Private
            friend.listening != null || room?.playing == true -> FriendStatus.Playing
            room == null -> null
            entry == "knock" -> FriendStatus.AskFirst
            entry == "open" -> FriendStatus.Open
            else -> when (RoomPolicy.fromWire(room.policy)) {
                RoomPolicy.Private -> FriendStatus.Private
                RoomPolicy.Public -> FriendStatus.Open
                RoomPolicy.Ask -> FriendStatus.AskFirst
            }
        }
    }

    /** The now-playing line of a friend's room, else of their older `listening` block. */
    fun nowPlaying(friend: Friend): String? {
        val room = friend.room
        if (room != null) {
            val parts = listOfNotNull(room.title?.takeIf(String::isNotBlank), room.artist?.takeIf(String::isNotBlank))
            if (parts.isNotEmpty()) return parts.joinToString(" — ")
        }
        return listeningLine(friend.listening)
    }

    /** "artist — album", falling back to the title; null when there is nothing to say. */
    fun listeningLine(listening: Listening?): String? {
        listening ?: return null
        val parts = listOfNotNull(listening.artist?.takeIf(String::isNotBlank), listening.album?.takeIf(String::isNotBlank))
        return parts.joinToString(" — ").ifEmpty { listening.title?.takeIf(String::isNotBlank) }
    }
}
