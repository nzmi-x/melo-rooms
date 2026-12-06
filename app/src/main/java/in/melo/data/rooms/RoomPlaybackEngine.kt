/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** A room track resolved to something the player can open. */
data class ResolvedTrack(
    val mediaId: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val coverUrl: String? = null,
    val durationMs: Long = 0,
)

/** Finds where a room track can be played from on this phone, or null when nowhere has it. */
fun interface RoomTrackResolver {
    suspend fun resolve(track: TrackRef): ResolvedTrack?
}

/** A [RoomPlayer] that can also be told what to play and whether to play. */
interface RoomMediaPlayer : RoomPlayer {
    /** Replaces what is playing with [track], starting at [startMs]. */
    fun load(track: ResolvedTrack, startMs: Long, play: Boolean)
    fun setPlaying(playing: Boolean)
    fun isPlaying(): Boolean
    fun currentMediaId(): String?
}

/**
 * Makes the room's playback this phone's: it loads the room's current track into the player
 * (at the position the room is at), switches when the room switches, mirrors pause, resume and
 * seeks, and lets [RoomController] keep drift in check. A track nothing can resolve is skipped
 * locally with a reason; the room carries on and the next track plays normally.
 */
class RoomPlaybackEngine(
    private val scope: CoroutineScope,
    private val client: RoomClient,
    private val player: RoomMediaPlayer,
    private val resolver: RoomTrackResolver,
    private val clock: () -> Long = System::currentTimeMillis,
    initialNudgeMs: Long = 0,
    onNudgeChanged: (Long) -> Unit = {},
) {
    /** True once the room's current track is in the player; drift is only corrected from then on. */
    @Volatile private var ready = false
    private var loadedKey: String? = null
    private var loadJob: Job? = null
    private var eventJob: Job? = null
    private val unresolvable = HashSet<String>()

    val controller = RoomController(scope, client, player, clock, initialNudgeMs, onNudgeChanged, syncEnabled = { ready })
    val ui: StateFlow<RoomUiState> get() = controller.ui
    val botFailures get() = client.botFailures

    fun start() {
        if (eventJob?.isActive == true) return
        // Listening before the socket opens, so the first snapshot is not missed.
        eventJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                if (event is StateMessage || event is TrackMessage || event is TimelineMessage || event is QueueMessage) {
                    runCatching { reconcile(event) }
                }
            }
        }
        controller.start()
    }

    fun leave() {
        eventJob?.cancel(); eventJob = null
        loadJob?.cancel(); loadJob = null
        ready = false; loadedKey = null; unresolvable.clear()
        runCatching { player.setPlaying(false) }
        controller.leave()
    }

    /**
     * A transport action from the screen: always sent to the room, and acted on here at once only
     * by the host. Anyone else waits for the room's answer, as the server decides who may.
     */
    fun transport(command: ClientMessage) {
        client.send(command)
        val room = client.state.value
        if (room.you == null || room.you != room.hostId || !ready) return
        when (command) {
            Pause -> player.setPlaying(false)
            Resume -> player.setPlaying(true)
            is Seek -> { player.seekToMs(command.positionMs); controller.noteSeek(clock()) }
            else -> Unit // play and skip are answered by a track event
        }
    }

    private fun reconcile(event: ServerMessage) {
        val room = client.state.value
        val track = room.queue.getOrNull(room.index)
        if (track == null) {
            if (loadedKey != null) {
                loadJob?.cancel(); ready = false; loadedKey = null
                player.setPlaying(false)
            }
            return
        }
        when {
            track.key != loadedKey -> load(track)
            event is TrackMessage -> if (track.key in unresolvable) load(track) else restart(room)
            else -> applyTransport(room)
        }
    }

    private fun load(track: TrackRef) {
        loadJob?.cancel()
        loadedKey = track.key
        ready = false
        loadJob = scope.launch {
            val resolved = try {
                resolver.resolve(track)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (resolved == null) {
                unresolvable += track.key
                controller.setSkipped(track.title ?: track.key)
                player.setPlaying(false) // not the previous track's audio under this track's name
                return@launch
            }
            unresolvable -= track.key
            controller.setSkipped(null)
            val room = client.state.value
            if (room.queue.getOrNull(room.index)?.key != track.key) return@launch // the room moved on while resolving
            val now = clock()
            val target = SyncEngine.targetPosition(room, client.clockOffset.serverNow(now))
            player.load(resolved, target, room.playing)
            controller.noteSeek(now)
            ready = true
        }
    }

    /** The same track started again from the top. */
    private fun restart(room: RoomState) {
        if (!ready) return
        player.seekToMs(0)
        controller.noteSeek(clock())
        player.setPlaying(room.playing)
    }

    private fun applyTransport(room: RoomState) {
        if (!ready) return
        val now = clock()
        if (room.playing != player.isPlaying()) player.setPlaying(room.playing)
        val actual = player.currentPositionMs() ?: return
        val target = SyncEngine.targetPosition(room, client.clockOffset.serverNow(now))
        (SyncEngine.decision(actual, target, seekInFlight = false) as? Decision.Seek)?.let {
            player.seekToMs(it.positionMs)
            controller.noteSeek(now)
        }
    }
}
