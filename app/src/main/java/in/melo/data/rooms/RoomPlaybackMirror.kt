/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.math.abs

/** One track as the app's player knows it, before it becomes a room [TrackRef]. */
data class LocalTrack(
    val mediaId: String,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0,
) {
    /**
     * The room key: an add-on row's own track id (what the origin add-on lists it under, so
     * every phone resolves it first), otherwise the item's id as it is.
     */
    fun key(): String = `in`.melo.data.addons.AddonUris.split(mediaId)?.second ?: mediaId

    fun ref(key: String = key()) = TrackRef(
        key = key, durationMs = durationMs,
        title = title.ifBlank { null }, artist = artist.ifBlank { null }, album = album.ifBlank { null },
    )
}

/** What happened in the app-wide player, wherever it was started from. */
sealed interface LocalEvent {
    /** A different item became current (a tap, next, previous, an auto-advance). Repeats of one item are not sent. */
    data class ItemStarted(val track: LocalTrack, val positionMs: Long = 0) : LocalEvent
    /** Play-when-ready changed. */
    data class Playing(val playing: Boolean) : LocalEvent
    /** A user seek inside the current item. */
    data class Seeked(val positionMs: Long) : LocalEvent
    /** The player's queue changed; [current] is the playing item's id. */
    data class QueueChanged(val items: List<LocalTrack>, val current: String?) : LocalEvent
}

/**
 * What this phone itself just told its player to do, so the player's report of it is not sent
 * back to the room as if the listener had done it. Each expectation is used up by its first
 * matching event and lapses after [WINDOW_MS].
 */
class PlaybackEcho(private val clock: () -> Long) {
    private class Expect<T>(val value: T, val until: Long)
    private var playing: Expect<Boolean>? = null
    private var seek: Expect<Long>? = null
    private var item: Expect<String>? = null

    fun expectPlaying(p: Boolean) { playing = Expect(p, clock() + WINDOW_MS) }
    fun expectSeek(positionMs: Long) { seek = Expect(positionMs, clock() + WINDOW_MS) }
    fun expectItem(mediaId: String) { item = Expect(mediaId, clock() + ITEM_WINDOW_MS) }

    fun consumePlaying(p: Boolean): Boolean {
        val e = playing ?: return false
        if (clock() > e.until) { playing = null; return false }
        if (e.value != p) return false
        playing = null; return true
    }

    fun consumeSeek(positionMs: Long): Boolean {
        val e = seek ?: return false
        if (clock() > e.until) { seek = null; return false }
        if (abs(e.value - positionMs) > SEEK_TOLERANCE_MS) return false
        seek = null; return true
    }

    fun consumeItem(mediaId: String): Boolean {
        val e = item ?: return false
        if (clock() > e.until) { item = null; return false }
        if (e.value != mediaId) return false
        item = null; return true
    }

    fun clear() { playing = null; seek = null; item = null }

    companion object {
        const val WINDOW_MS = 1_500L
        const val ITEM_WINDOW_MS = 5_000L
        const val SEEK_TOLERANCE_MS = 1_000L
    }
}

/**
 * While this phone hosts a room, what the listener does in the app (play a song from Home,
 * pause, seek, skip, queue something) is sent to the room whatever screen it came from.
 *
 *  - item started → `queue.add` when its key is not in the room, then `play(index)`; a key
 *    already current sends nothing, one already queued sends `play(index)`;
 *  - pause / resume → `pause` / `resume`, only when the room is not already in that state;
 *  - seek more than [SEEK_JUMP_MS] from where the room is → `seek`;
 *  - items inserted into (or removed from) the player's queue around the current one → `queue.add` / `queue.remove`.
 *
 * Nothing is sent by a guest, for an echo of this phone's own player commands ([PlaybackEcho]),
 * or after [stop]. A guest's local controls stay direct play.
 */
class RoomPlaybackMirror(
    private val scope: CoroutineScope,
    private val client: RoomClient,
    private val events: Flow<LocalEvent>,
    private val echo: PlaybackEcho,
    /** The room key of an item this engine loaded itself (its media id differs from the key). */
    private val keyOfApplied: (String) -> String?,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _stats = kotlinx.coroutines.flow.MutableStateFlow(MirrorStats())
    /** Commands queued to the socket and events seen, for the room screen's debug line. */
    val stats: kotlinx.coroutines.flow.StateFlow<MirrorStats> = _stats

    private fun send(message: ClientMessage): Boolean =
        client.send(message).also { ok -> if (ok) _stats.value = _stats.value.let { it.copy(sent = it.sent + 1) } }

    private var job: Job? = null
    private var startJob: Job? = null
    private var lastKey: String? = null
    private var lastStartAt = Long.MIN_VALUE
    private var localKey: String? = null
    /** The item the app's player has now and whether it is playing, kept whoever asks (guest, or before the room's state arrived). */
    private var current: LocalTrack? = null
    private var currentPos = 0L
    private var currentPosAt = 0L
    private var localPlaying: Boolean? = null
    private var stateJob: Job? = null
    private var adopted = false
    private var previous: List<LocalTrack> = emptyList()

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { events.collect { runCatching { handle(it) } } }
        // The room's state can arrive after the player's first report: once this phone turns out to host an
        // empty room while something plays, that item is the room's start (tried once per room).
        stateJob = scope.launch {
            client.state.collect { room ->
                if (!adopted && isHost(room)) {
                    adopted = true
                    val c = current
                    if (c != null && localPlaying == true && room.index !in room.queue.indices) runCatching { itemStarted(c, room, currentPositionNow()) }
                }
            }
        }
    }

    fun stop() {
        job?.cancel(); job = null
        stateJob?.cancel(); stateJob = null
        current = null; localPlaying = null; adopted = false
        startJob?.cancel(); startJob = null
        lastKey = null; lastStartAt = Long.MIN_VALUE; localKey = null; previous = emptyList()
    }

    private fun room() = client.state.value
    private fun isHost(r: RoomState) = r.you != null && r.you == r.hostId

    private fun handle(event: LocalEvent) {
        _stats.value = _stats.value.let { it.copy(seen = it.seen + 1, last = event::class.simpleName ?: "?") }
        val room = room()
        when (event) {
            is LocalEvent.ItemStarted -> { current = event.track; currentPos = event.positionMs; currentPosAt = clock() }
            is LocalEvent.Playing -> localPlaying = event.playing
            else -> Unit
        }
        if (!isHost(room)) {
            if (event is LocalEvent.QueueChanged) previous = event.items // stay current for when this phone becomes host
            return
        }
        when (event) {
            is LocalEvent.ItemStarted -> itemStarted(event.track, room, event.positionMs)
            is LocalEvent.Playing -> playing(event.playing, room)
            is LocalEvent.Seeked -> seeked(event.positionMs, room)
            is LocalEvent.QueueChanged -> queueChanged(event, room)
        }
    }

    private fun keyOf(track: LocalTrack) = keyOfApplied(track.mediaId) ?: track.key()

    /** Where the current local item is now, from its last known position. */
    private fun currentPositionNow() = currentPos + if (localPlaying == true) clock() - currentPosAt else 0L

    private fun itemStarted(track: LocalTrack, room: RoomState, positionMs: Long = 0) {
        if (echo.consumeItem(track.mediaId)) { localKey = keyOf(track); return }
        val key = keyOf(track)
        localKey = key
        val now = clock()
        if (key == lastKey && now - lastStartAt < DEDUPE_MS) return
        lastKey = key; lastStartAt = now
        if (room.queue.getOrNull(room.index)?.key == key) return // the room is already on it
        val at = room.queue.indexOfFirst { it.key == key }
        startJob?.cancel()
        if (at >= 0) { send(Play(at)); seekIfPartWay(positionMs); return }
        send(QueueAdd(listOf(track.ref(key))))
        // Play it where the server put it: wait for the queue that holds it, so rapid skips cannot aim at a stale index.
        startJob = scope.launch {
            try {
                val queued = withTimeout(ADD_WAIT_MS) { client.state.first { s -> s.queue.any { it.key == key } } }
                send(Play(queued.queue.indexOfLast { it.key == key }))
                seekIfPartWay(positionMs) // after the play, never before it
            } catch (_: TimeoutCancellationException) {
                lastKey = null // nothing came back; let the next start try again
            }
        }
    }

    /** An adopted item that is already part-way through puts the room at the same place, not at the start. */
    private fun seekIfPartWay(positionMs: Long) { if (positionMs > ADOPT_SEEK_MIN_MS) send(Seek(positionMs)) }

    private fun playing(playing: Boolean, room: RoomState) {
        if (echo.consumePlaying(playing)) return
        if (startJob?.isActive == true) return // the pending play answers this
        if (room.index !in room.queue.indices) {
            // Playing with nothing in the room's queue: start the room from the local track (dedupe makes this a no-op after an ItemStarted).
            if (playing) current?.let { itemStarted(it, room, currentPositionNow()) }
            return
        }
        if (localKey != room.queue[room.index].key) return // not a room track
        if (room.playing == playing) return
        send(if (playing) Resume else Pause)
    }

    private fun seeked(positionMs: Long, room: RoomState) {
        if (echo.consumeSeek(positionMs)) return
        val current = room.queue.getOrNull(room.index) ?: return
        if (localKey != current.key) return
        val target = SyncEngine.targetPosition(room, client.clockOffset.serverNow(clock()))
        if (abs(positionMs - target) <= SEEK_JUMP_MS) return
        send(Seek(positionMs))
    }

    private fun queueChanged(event: LocalEvent.QueueChanged, room: RoomState) {
        val old = previous
        previous = event.items
        // Only a pure insertion or pure removal around the same current item is a queue edit; a
        // replaced list is a new playback, which the item-start path covers for its first item.
        if (old.isEmpty() || event.items.isEmpty()) return
        val oldIds = old.map { it.mediaId }
        val newIds = event.items.map { it.mediaId }
        when {
            newIds.size > oldIds.size && newIds.containsAll(oldIds) && isSubsequence(oldIds, newIds) -> {
                val known = room.queue.mapTo(HashSet()) { it.key }
                val added = event.items.filter { it.mediaId !in oldIds && keyOf(it) !in known }
                if (added.isNotEmpty()) send(QueueAdd(added.map { it.ref(keyOf(it)) }))
            }
            newIds.size < oldIds.size && isSubsequence(newIds, oldIds) -> {
                val at = old.filter { it.mediaId !in newIds }
                    .map { gone -> room.queue.indexOfFirst { it.key == keyOf(gone) } }
                    .filter { it >= 0 && it != room.index }
                for (i in at.sortedDescending()) send(QueueRemove(i)) // highest first, so indices stay true
            }
        }
    }

    private fun isSubsequence(small: List<String>, big: List<String>): Boolean {
        var i = 0
        for (x in big) if (i < small.size && small[i] == x) i++
        return i == small.size
    }

    companion object {
        const val DEDUPE_MS = 1_000L
        const val ADOPT_SEEK_MIN_MS = 2_000L
        const val SEEK_JUMP_MS = 1_000L
        const val ADD_WAIT_MS = 3_000L
    }
}
