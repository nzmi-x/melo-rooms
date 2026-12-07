/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import android.content.Context
import `in`.melo.data.addons.AddonMatcher
import `in`.melo.data.addons.AddonResolver
import `in`.melo.data.addons.AddonStore
import `in`.melo.data.addons.AddonUris
import `in`.melo.data.downloads.LosslessDownloadPolicy

/**
 * Resolves a room track the way a normal add-on playback request would: the origin add-on
 * first (its key is the room track's key), then every add-on the listener has, matched by
 * title, artist and length. Null when none has it.
 */
class AddonRoomTrackResolver(context: Context) : RoomTrackResolver {
    private val app = context.applicationContext
    private val policy = LosslessDownloadPolicy()

    override suspend fun resolve(track: TrackRef): ResolvedTrack? {
        AddonResolver.init(app)
        for (origin in AddonStore.get(app).enabled().filter(policy::isOrigin)) {
            if (AddonResolver.streamRow(origin.id, track.key) != null) return resolved(track, origin.id, track.key)
        }
        val title = track.title ?: return null
        val target = AddonMatcher.Target(
            title = title,
            artist = track.artist.orEmpty(),
            durationSec = ((track.durationMs ?: 0L) / 1000).toInt().takeIf { it > 0 },
            album = track.album?.ifBlank { null },
        )
        val found = AddonResolver.directStream(track.key, target) ?: return null
        return resolved(track, found.addonId, found.trackId, found.coverUrl)
    }

    private fun resolved(track: TrackRef, addonId: String, addonTrackId: String, rowCover: String? = null) = ResolvedTrack(
        mediaId = AddonUris.trackId(addonId, addonTrackId),
        title = track.title ?: track.key,
        artist = track.artist.orEmpty(),
        album = track.album.orEmpty(),
        coverUrl = track.cover ?: rowCover,
        durationMs = track.durationMs ?: 0L,
    )
}
