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

@Serializable data class IdentityRequest(val name: String)
@Serializable data class IdentityResponse(val userId: String, val deviceToken: String, val name: String = "")
@Serializable data class InviteResponse(val code: String, val expiresAt: Long = 0)
@Serializable data class AcceptRequest(val code: String)
@Serializable data class FriendRef(val userId: String, val name: String = "")
@Serializable data class AcceptResponse(val friend: FriendRef)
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

@Serializable
data class Friend(
    val userId: String,
    val name: String = "",
    val online: Boolean = false,
    val policy: String = "ask",
    val listening: Listening? = null,
) {
    val joinPolicy: FriendPolicy get() = FriendPolicy.fromWire(policy)
}

@Serializable data class FriendsResponse(val friends: List<Friend> = emptyList())

@Serializable
data class KnockResponse(val status: String, val token: String? = null)

/** The friends list as the screen shows it. */
object FriendsPresentation {
    /** Join is offered only to a friend who is in a room right now. */
    fun canJoin(friend: Friend): Boolean = friend.listening != null

    /** "artist — album", falling back to the title; null when there is nothing to say. */
    fun listeningLine(listening: Listening?): String? {
        listening ?: return null
        val parts = listOfNotNull(listening.artist?.takeIf(String::isNotBlank), listening.album?.takeIf(String::isNotBlank))
        return parts.joinToString(" — ").ifEmpty { listening.title?.takeIf(String::isNotBlank) }
    }
}
