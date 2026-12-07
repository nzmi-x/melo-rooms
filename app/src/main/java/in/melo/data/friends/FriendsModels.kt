/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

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

/** A friend's own room, by owner: no code is needed to join it (the code, if sent, is an internal fallback). */
@Serializable
data class FriendRoom(
    val code: String? = null,
    /** `public`, `ask` or `private`. */
    val policy: String? = null,
    val playing: Boolean = false,
    /** The server's word on whether this listener may join now (private rooms: only when invited). */
    val joinable: Boolean? = null,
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

    /** Join is offered when the server says the room is joinable (older servers: when the friend is in a room). */
    fun canJoin(friend: Friend): Boolean = friend.room?.joinable ?: (friend.room != null || friend.listening != null)

    /** The chip: Private, else Playing when music is on, else Open or Ask first; null for a friend with no room. */
    fun status(friend: Friend): FriendStatus? {
        val room = friend.room
        if (room == null) return if (friend.listening != null) FriendStatus.Playing else null
        return when {
            RoomPolicy.fromWire(room.policy) == RoomPolicy.Private -> FriendStatus.Private
            room.playing -> FriendStatus.Playing
            RoomPolicy.fromWire(room.policy) == RoomPolicy.Public -> FriendStatus.Open
            else -> FriendStatus.AskFirst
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
