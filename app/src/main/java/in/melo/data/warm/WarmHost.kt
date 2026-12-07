/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.warm

import android.content.Context
import `in`.melo.data.Music
import `in`.melo.data.MusicKind
import `in`.melo.data.NetworkMonitor
import `in`.melo.data.addons.AddonHttpTransport
import `in`.melo.data.isLocalTrack
import `in`.melo.data.rooms.RoomPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The app's one [Warmer], on a background scope of its own, and the "Prefetch my playlists" setting. */
object WarmHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api = HttpWarmApi(AddonHttpTransport())
    private var prefs: RoomPrefs? = null
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val warmer = Warmer(scope, api, { _enabled.value }, { NetworkMonitor.online.value }, idle = { !`in`.melo.data.ScrollGate.shared.scrolling })
    @Volatile private var playing = false
    init { `in`.melo.data.ScrollGate.shared.onIdle { warmer.flush(playing) } }

    @Synchronized fun init(context: Context) {
        if (prefs != null) return
        prefs = RoomPrefs.get(context).also { _enabled.value = it.prefetchPlaylists }
    }

    fun setEnabled(on: Boolean) { prefs?.prefetchPlaylists = on; _enabled.value = on }

    /** The origin's own status line; null when it cannot say. */
    suspend fun status(): WarmStatus? = api.status()

    fun opened(tracks: List<Music>) = warmer.opened(tracks.mapNotNull(::warmTrack))
    fun sweep(saved: List<Music>) = warmer.sweep(saved.mapNotNull(::warmTrack))
    /** [current] became the playing song; [queue] is the player's queue. */
    fun lookAhead(current: Music?, queue: List<Music>, isPlaying: Boolean = true) {
        playing = isPlaying
        current ?: return
        val at = queue.indexOfFirst { it.id == current.id }
        if (at < 0) return
        warmer.lookAhead(current.id, queue.drop(at + 1).mapNotNull(::warmTrack), isPlaying)
    }

    fun warmTrack(m: Music): WarmTrack? =
        if (m.kind != MusicKind.Track || m.isLocalTrack || m.title.isBlank()) null
        else WarmTrack(m.title, m.subtitle, m.album, m.durationMs.toLong())
}
