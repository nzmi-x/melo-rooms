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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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

    /** The next queue entry, resolved in the background: one entry, keyed by track key. */
    private class Warm(val key: String, val at: Long, val result: Deferred<ResolvedTrack?>)
    private var warm: Warm? = null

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
        dropWarm()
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

    /** Asks the bot to re-list channels: the host's alone, so a guest's call sends nothing. */
    fun botRefresh(): Boolean {
        val room = client.state.value
        if (room.you == null || room.you != room.hostId) return false
        return client.send(BotRefresh)
    }

    private fun reconcile(event: ServerMessage) {
        val room = client.state.value
        val track = room.queue.getOrNull(room.index)
        if (track == null) {
            if (loadedKey != null) {
                loadJob?.cancel(); ready = false; loadedKey = null
                player.setPlaying(false)
            }
            dropWarm()
            return
        }
        when {
            track.key != loadedKey -> load(track)
            event is TrackMessage -> if (track.key in unresolvable) load(track) else restart(room)
            else -> applyTransport(room)
        }
        if (ready) prefetchNext(room) // a queue change can change what is next
    }

    private fun dropWarm() { warm?.result?.cancel(); warm = null }

    /** Starts resolving the entry after the current one, unless it already is (or is being) resolved. */
    private fun prefetchNext(room: RoomState) {
        val next = room.queue.getOrNull(room.index + 1)
        if (next == null || next.key == room.queue.getOrNull(room.index)?.key) { dropWarm(); return }
        val now = clock()
        warm?.let { if (it.key == next.key && now - it.at < WARM_TTL_MS) return }
        dropWarm()
        warm = Warm(next.key, now, scope.async { safeResolve(next) })
    }

    private suspend fun safeResolve(track: TrackRef): ResolvedTrack? = try {
        resolver.resolve(track)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The warm result when it is for [track] and still fresh (consumed either way), else a resolve now. */
    private suspend fun resolveOrWarm(track: TrackRef): ResolvedTrack? {
        val w = warm
        if (w != null && w.key == track.key) {
            warm = null
            if (clock() - w.at < WARM_TTL_MS) w.result.await()?.let { return it }
        }
        return safeResolve(track)
    }

    private fun load(track: TrackRef) {
        loadJob?.cancel()
        loadedKey = track.key
        ready = false
        loadJob = scope.launch {
            val resolved = resolveOrWarm(track)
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
            if (player.currentMediaId() == resolved.mediaId) {
                // Already the loaded item (e.g. a transient empty snapshot cleared our key): a seek, not a
                // new item, so scrobbling and presence, which follow item changes, see no second play.
                player.seekToMs(target)
                player.setPlaying(room.playing)
            } else {
                player.load(resolved, target, room.playing)
            }
            controller.noteSeek(now)
            ready = true
            prefetchNext(room)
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

    companion object {
        /** Resolved stream addresses go stale; a warm entry older than this is resolved again. */
        const val WARM_TTL_MS = 10 * 60_000L
    }
}
