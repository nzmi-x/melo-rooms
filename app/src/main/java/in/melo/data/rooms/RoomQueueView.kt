/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import `in`.melo.data.model.Song

/** What the app's queue sheet lists: the local queue, or the joined room's (read-only). */
data class QueueSheetContent(
    val songs: List<Song>,
    val currentIndex: Int,
    val currentSongId: String?,
    val sourceName: String,
    val readOnly: Boolean,
    /** Only the room's host may skip; null elsewhere. */
    val canSkip: Boolean,
    val fromRoom: Boolean,
    /** Only the host may take upcoming songs out of the room's queue. */
    val canRemove: Boolean = false,
)

object RoomQueueView {
    const val ID_PREFIX = "room:"

    fun songOf(track: TrackRef) = Song(
        id = ID_PREFIX + track.key,
        title = track.title ?: track.key,
        artist = track.artist.orEmpty(),
        album = track.album.orEmpty(),
        albumArtUriString = track.cover,
        duration = track.durationMs ?: 0L,
    )

    /**
     * The room's queue while a room is joined, otherwise exactly the local queue handed in
     * (the same list instance: leaving the room changes nothing about it).
     */
    fun choose(
        room: RoomUiState,
        local: List<Song>,
        localIndex: Int,
        localSongId: String?,
        localSourceName: String,
        roomSourceName: String = room.title,
    ): QueueSheetContent {
        if (!room.joined) {
            return QueueSheetContent(local, localIndex, localSongId, localSourceName, readOnly = false, canSkip = false, fromRoom = false)
        }
        val songs = room.queue.map(::songOf)
        val current = room.index.takeIf { it in songs.indices } ?: -1
        return QueueSheetContent(
            songs = songs, currentIndex = current, currentSongId = songs.getOrNull(current)?.id,
            sourceName = roomSourceName, readOnly = true, canSkip = room.isHost && current + 1 < songs.size, fromRoom = true, canRemove = room.isHost,
        )
    }
}
