/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * The Together server's wire format, one for one. The server speaks camelCase, so these carry no
 * @SerialName. The protocol is documented in backend/README.md, and that document is the contract.
 */

/**
 * A song as a room knows it: which track, and enough to show it. How each device gets the audio
 * stays its own business, so two listeners on different qualities are still in the same place.
 *
 * [videoId] is the track's Melo id (`spotify:track:…` or a YouTube Music id); the server treats it
 * as an opaque key.
 */
@Serializable
data class RoomTrack(
    val videoId: String,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val thumbnailUrl: String? = null,
    val durationMs: Long? = null,
    val fromAutoplay: Boolean = false,
    /** Who put the song in the room's queue; set by the server, empty for filler. */
    val addedBy: String? = null,
)

/**
 * The song's picture: the one the room sent, else a YouTube Music track's own thumbnail, so a song
 * that arrived without art (an older client, a track with none) still shows something.
 */
val RoomTrack.artwork: String?
    get() = thumbnailUrl?.takeIf(String::isNotBlank)
        ?: videoId.removePrefix(`in`.melo.data.youtube.YTM_TRACK_PREFIX)
            .takeIf { videoId.startsWith(`in`.melo.data.youtube.YTM_TRACK_PREFIX) && it.isNotBlank() }
            ?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }

/** One device in the room, as every other device sees it. */
@Serializable
data class RoomMember(
    val memberId: String,
    val userId: String = "",
    val displayName: String = "",
    val avatarUrl: String? = null,
    val isHost: Boolean = false,
    /** Whether it holds a socket right now; a member stays in the room for a grace period without one. */
    val connected: Boolean = false,
    val joinedAtMs: Long = 0,
    val lastSeenMs: Long = 0,
)

/**
 * Where the room is, as of a server timestamp. [positionMs] is the position at [anchorMs]; it becomes
 * a current position only once the time since is added (see [Together.roomPositionMs]). So a frame
 * delayed by 300 ms carries an anchor 300 ms older and still lands a device in the right place.
 */
@Serializable
data class RoomPlayback(
    /** Bumped on every change; a state whose seq is lower than the one applied is dropped. */
    val seq: Long = 0,
    val track: RoomTrack? = null,
    /** The queue travels separately; this says which version of it the state goes with. */
    val queueSeq: Long = 0,
    val queueLength: Int = 0,
    val queueIndex: Int = -1,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    val anchorMs: Long = 0,
    /** The server's own reading of the position when it sent the frame. */
    val effectivePositionMs: Long = 0,
    val updatedBy: String? = null,
    val startedBy: String? = null,
    val startedByName: String? = null,
    val updatedAtMs: Long = 0,
)

/** The room's running order. [seq] tells a device its copy is stale. */
@Serializable
data class RoomQueue(
    val seq: Long = 0,
    val index: Int = -1,
    val items: List<RoomTrack> = emptyList(),
)

@Serializable
data class RoomSnapshot(
    val code: String = "",
    val name: String = "",
    val discoverable: Boolean = false,
    val createdAtMs: Long = 0,
    val maxMembers: Int = 5,
    val hostOnlyControl: Boolean = true,
    val guestsCanQueue: Boolean = true,
    val members: List<RoomMember> = emptyList(),
    val playback: RoomPlayback = RoomPlayback(),
    val queue: RoomQueue = RoomQueue(),
    val serverMs: Long = 0,
    val permanent: Boolean = false,
)

/** The answer to a create or a join: the code, and this device's key to the room. */
@Serializable
data class RoomMembership(
    val code: String,
    val token: String,
    val you: RoomMember,
    val party: RoomSnapshot,
)

/** Who is in a room, for someone deciding whether to join it. */
@Serializable
data class RoomPreview(
    val code: String = "",
    val hostName: String = "",
    val memberCount: Int = 0,
    val maxMembers: Int = 5,
    val isFull: Boolean = false,
    val name: String = "",
    val isPlaying: Boolean = false,
    val trackTitle: String? = null,
    val trackArtist: String? = null,
    val thumbnailUrl: String? = null,
    val members: List<PreviewMember> = emptyList(),
    val permanent: Boolean = false,
)

/** A member as a preview shows them: a name and a face, nothing to act on. */
@Serializable
data class PreviewMember(
    val displayName: String = "",
    val avatarUrl: String? = null,
    val isHost: Boolean = false,
)

/** A discoverable room as the list shows it. */
@Serializable
data class RoomListing(
    val code: String,
    val name: String = "",
    val hostName: String = "",
    val memberCount: Int = 0,
    val maxMembers: Int = 5,
    val isPlaying: Boolean = false,
    val trackTitle: String? = null,
    val trackArtist: String? = null,
    val thumbnailUrl: String? = null,
)

@Serializable
internal data class RoomListingPage(val rooms: List<RoomListing> = emptyList())

@Serializable
internal data class JoinRequest(
    val userId: String,
    val deviceId: String,
    val displayName: String,
    val avatarUrl: String? = null,
    val name: String? = null,
    val discoverable: Boolean? = null,
    val guestsCanQueue: Boolean? = null,
    val maxMembers: Int? = null,
    /** Asks for the room under this code: a host bringing its room back after the server restarted. */
    val code: String? = null,
)

@Serializable
internal data class ApiError(
    @SerialName("error") val code: String = "",
    val message: String = "",
)

// ------------------------------------------------------------------ permanent rooms and friends --

/** The admission policies a permanent room can have, as the server spells them. */
object RoomPolicy {
    const val PUBLIC = "public"
    const val ASK = "ask"
    const val PRIVATE = "private"
    val ALL = listOf(PUBLIC, ASK, PRIVATE)
}

/** This install's own permanent room, as registration answers it. */
@Serializable
data class MyRoom(
    val userId: String = "",
    val code: String = "",
    val policy: String = RoomPolicy.ASK,
    val secret: String = "",
    /** The userIds let into the room while it is private. */
    val invited: List<String> = emptyList(),
)

/** What a friend's room is playing; [playing] is false while it is paused. */
@Serializable
data class FriendListening(
    val playing: Boolean = false,
    val title: String = "",
    val artist: String = "",
)

/** A friend's permanent room, as the roster shows it to this user. */
@Serializable
data class FriendRoom(
    val code: String = "",
    val policy: String = RoomPolicy.ASK,
    /** Whether this user is on the room's invite list. */
    val invited: Boolean = false,
    /** Whether the room is up on the server right now. */
    val live: Boolean = false,
    val memberCount: Int = 0,
    val listening: FriendListening? = null,
)

/** Another registered user, and their room when they have one. */
@Serializable
data class Friend(
    val userId: String,
    val displayName: String = "",
    val room: FriendRoom? = null,
)

@Serializable
internal data class FriendsPage(val friends: List<Friend> = emptyList())

/** Somebody asking to come into the room this device is in; only the host can answer. */
data class Knock(val userId: String, val displayName: String = "")
