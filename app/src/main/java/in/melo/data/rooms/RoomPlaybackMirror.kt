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
import kotlinx.coroutines.async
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
    val isrc: String? = null,
    /** The artwork address the item carries; only a web address is sent on (a device file means nothing to the others). */
    val cover: String? = null,
) {
    /**
     * The room key when the item already has one: an add-on row's own track id (what the origin
     * add-on lists it under, so every phone resolves it first). A YouTube item (`ytm://`, `yt:`),
     * a device file or anything else is not a provider key: null, and it must be matched first.
     */
    fun providerKey(): String? = `in`.melo.data.addons.AddonUris.split(mediaId)?.let { (addon, track) ->
        // A bare add-on track id has no scheme; the add-on's own id is the natural one.
        RoomKeys.normalize(if (':' in track) track else "$addon:$track")
    }

    /** This item's own id as a valid room key, for when nothing better is known. */
    fun rawKey(): String = RoomKeys.normalize(mediaId)

    fun ref(key: String) = TrackRef(
        key = key, durationMs = durationMs, isrc = isrc,
        title = title.ifBlank { null }, artist = artist.ifBlank { null }, album = album.ifBlank { null },
        cover = cover?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") },
    )
}

/** Room keys as the server accepts them: `^[a-z0-9_-]+:.+$`. */
object RoomKeys {
    const val MAX_LENGTH = 256

    /**
     * Always `scheme:rest`: the scheme lowercased with anything outside `[a-z0-9_-]` turned into `-`
     * (the server's pattern has no dot), the body stripped of whitespace, a bare id given `local:`,
     * the whole key capped at [MAX_LENGTH].
     */
    fun normalize(raw: String): String {
        val text = raw.trim()
        val colon = text.indexOf(':')
        val (scheme, body) = if (colon > 0) text.substring(0, colon) to text.substring(colon + 1) else "local" to text
        val cleanScheme = scheme.lowercase().replace(Regex("[^a-z0-9_-]"), "-").ifEmpty { "local" }
        val cleanBody = body.replace(Regex("\\s+"), "").ifEmpty { "unknown" }
        return "$cleanScheme:$cleanBody".take(MAX_LENGTH)
    }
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
    /** Finds the provider key for an item that has none (see [LocalTrack.providerKey]); never blocks playback. */
    private val matcher: RoomKeyMatcher = RoomKeyMatcher { null },
    /** Told once when [matcher] found nothing: the raw media id is sent as the key and this phone keeps playing its own stream. */
    private val onUnmatched: (key: String, mediaId: String) -> Unit = { _, _ -> },
) {
    private val _stats = kotlinx.coroutines.flow.MutableStateFlow(MirrorStats())
    /** Commands queued to the socket and events seen, for the room screen's debug line. */
    val stats: kotlinx.coroutines.flow.StateFlow<MirrorStats> = _stats

    private fun send(message: ClientMessage): Boolean {
        if (message is QueueAdd) lastAdd = message.tracks.map { it.key } to clock()
        return client.send(message).also { ok -> if (ok) _stats.value = _stats.value.let { it.copy(sent = it.sent + 1) } }
    }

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
    /** Canonical room key per media id, as resolved this session. */
    private val keys = HashMap<String, String>()
    /** Keys the server refused this session; never sent again. */
    private val unusable = HashSet<String>()
    private var lastAdd: Pair<List<String>, Long>? = null
    private val _rejections = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** The server's words for a refused track, once per refused key, for a snackbar. */
    val rejections: kotlinx.coroutines.flow.SharedFlow<String> = _rejections
    private var errorJob: Job? = null

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { events.collect { runCatching { handle(it) } } }
        // The room's state can arrive after the player's first report: once this phone turns out to host an
        // empty room while something plays, that item is the room's start (tried once per room).
        errorJob = scope.launch { client.events.collect { if (it is ErrorMessage) runCatching { rejected(it) } } }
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
        errorJob?.cancel(); errorJob = null
        unusable.clear(); lastAdd = null
        current = null; localPlaying = null; adopted = false
        startJob?.cancel(); startJob = null
        lastKey = null; lastStartAt = Long.MIN_VALUE; localKey = null; previous = emptyList(); keys.clear()
    }

    /** An error right after a queue.add is the server refusing that track: remember its key, stop retrying, say so once. */
    private fun rejected(error: ErrorMessage) {
        val (refused, at) = lastAdd ?: return
        if (clock() - at > BotFailure.RECENT_MS) return
        if (error.code == "no_bot" || error.code.contains("channel") || error.code.startsWith("bot")) return // the bot's, not a track's
        lastAdd = null
        startJob?.cancel(); startJob = null
        if (unusable.addAll(refused)) _rejections.tryEmit(error.message.ifBlank { error.code })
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

    private fun knownKey(track: LocalTrack): String? = keyOfApplied(track.mediaId) ?: track.providerKey() ?: keys[track.mediaId]

    /** The room key for [track]: known, else matched (cached by the matcher), else the raw media id with [onUnmatched] told once. */
    private suspend fun canonicalKey(track: LocalTrack): String {
        knownKey(track)?.let { return it }
        val matched = try {
            matcher.match(track)
        } catch (_: MatchUnavailable) {
            // Not an answer: the room still gets an entry, this phone keeps its stream, and the next start asks again.
            onUnmatched(track.rawKey(), track.mediaId)
            return track.rawKey()
        }
        val key = matched?.let(RoomKeys::normalize) ?: track.rawKey().also { onUnmatched(it, track.mediaId) }
        keys[track.mediaId] = key
        return key
    }

    /** Where the current local item is now, from its last known position. */
    private fun currentPositionNow() = currentPos + if (localPlaying == true) clock() - currentPosAt else 0L

    private fun itemStarted(track: LocalTrack, room: RoomState, positionMs: Long = 0) {
        if (echo.consumeItem(track.mediaId)) { localKey = knownKey(track) ?: track.rawKey(); return }
        val dedupeId = knownKey(track) ?: track.rawKey()
        localKey = dedupeId
        val now = clock()
        if (dedupeId == lastKey && now - lastStartAt < DEDUPE_MS) return
        lastKey = dedupeId; lastStartAt = now
        val key0 = knownKey(track)
        if (key0 != null && room.queue.getOrNull(room.index)?.key == key0) return // the room is already on it
        startJob?.cancel()
        val startedAt = clock()
        // The local song keeps playing meanwhile: only the room's commands wait for the match.
        startJob = scope.launch {
            try {
                val key = canonicalKey(track)
                localKey = key
                if (key in unusable) return@launch // the server refused it already this session
                // Part-way through when the match lands (it takes time): the room gets the position as it is now.
                val position = positionMs + if (localPlaying == true) clock() - startedAt else 0L
                val r = client.state.value
                if (r.queue.getOrNull(r.index)?.key == key) return@launch
                val at = r.queue.indexOfFirst { it.key == key }
                if (at >= 0) { send(Play(at)); seekIfPartWay(position); return@launch }
                send(QueueAdd(listOf(track.ref(key))))
                // Play it where the server put it: wait for the queue that holds it, so rapid skips cannot aim at a stale index.
                val queued = withTimeout(ADD_WAIT_MS) { client.state.first { s -> s.queue.any { it.key == key } } }
                send(Play(queued.queue.indexOfLast { it.key == key }))
                seekIfPartWay(positionMs + if (localPlaying == true) clock() - startedAt else 0L) // after the play, never before it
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
                val inserted = event.items.filter { it.mediaId !in oldIds }
                scope.launch {
                    val added = inserted.map { it to canonicalKey(it) }.filter { (_, k) -> k !in known && k !in unusable }
                    if (added.isNotEmpty()) send(QueueAdd(added.map { (t, k) -> t.ref(k) }))
                }
            }
            newIds.size < oldIds.size && isSubsequence(newIds, oldIds) -> {
                val at = old.filter { it.mediaId !in newIds }
                    .map { gone -> knownKey(gone)?.let { k -> room.queue.indexOfFirst { it.key == k } } ?: -1 }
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

/** Asks the session service which provider key an item is, so every phone and the bot can resolve it. */
fun interface RoomKeyMatcher {
    /** The provider key, or null when none matches (or the service cannot say). */
    suspend fun match(track: LocalTrack): String?
}

/** The match service could not answer (not "no match"): a failure to retry, never to remember. */
class MatchUnavailable(message: String) : Exception(message)

/** What the origin add-on's `/match` answers. */
data class OriginMatch(val key: String, val quality: String? = null, val matchedBy: String? = null)

/**
 * `POST {origin add-on}/match {title, artist, durationMs, isrc?}` answers `{key, quality, matchedBy}`.
 * A 404 is "no match" (null). Any other failure (5xx, 429, a dropped connection, an unreadable
 * answer on a 2xx) throws [MatchUnavailable]. No device token is sent: this is the origin add-on,
 * not the session service; [transport] carries the add-on client's own headers.
 */
class HttpRoomKeyMatcher(
    private val transport: `in`.melo.data.friends.FriendsTransport,
    private val originBase: String = `in`.melo.data.addons.AddonPresets.ORIGIN_URL,
) : RoomKeyMatcher {
    override suspend fun match(track: LocalTrack): String? {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("title", kotlinx.serialization.json.JsonPrimitive(track.title))
            put("artist", kotlinx.serialization.json.JsonPrimitive(track.artist))
            put("durationMs", kotlinx.serialization.json.JsonPrimitive(track.durationMs))
            track.isrc?.takeIf { it.isNotBlank() }?.let { put("isrc", kotlinx.serialization.json.JsonPrimitive(it)) }
        }.toString()
        val reply = try {
            transport.send("POST", url(originBase), emptyMap(), body)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw MatchUnavailable(e.message ?: e::class.simpleName ?: "request failed")
        }
        return when {
            reply.code == 404 -> null
            reply.code in 200..299 -> parse(reply.body)?.key ?: throw MatchUnavailable("unreadable /match answer")
            else -> throw MatchUnavailable("HTTP ${reply.code}")
        }
    }

    companion object {
        fun url(originBase: String) = "${originBase.trimEnd('/')}/match"

        fun parse(body: String): OriginMatch? = runCatching {
            val obj = kotlinx.serialization.json.Json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject
            fun text(name: String) = (obj[name] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(String::isNotBlank)
            OriginMatch(text("key") ?: return null, text("quality"), text("matchedBy"))
        }.getOrNull()
    }
}

/**
 * Remembers each answer per media id for the session: a hit, and a "no match" too. A
 * [MatchUnavailable] is not remembered, so the next item start asks again, but only once more:
 * a second failure for the same id is remembered as no match. Joins a match already in flight.
 */
class CachingKeyMatcher(private val scope: CoroutineScope, private val delegate: RoomKeyMatcher) : RoomKeyMatcher {
    private val answers = HashMap<String, kotlinx.coroutines.Deferred<Result<String?>>>()
    private val failures = HashMap<String, Int>()

    override suspend fun match(track: LocalTrack): String? {
        val d = synchronized(answers) { answers.getOrPut(track.mediaId) {
            // The failure is carried as a value so it cannot cancel the scope the match runs in.
            scope.async { try { Result.success(delegate.match(track)) } catch (e: MatchUnavailable) { Result.failure(e) } }
        } }
        try {
            return d.await().getOrThrow()
        } catch (e: MatchUnavailable) {
            synchronized(answers) {
                val n = (failures[track.mediaId] ?: 0) + 1
                failures[track.mediaId] = n
                if (n >= 2) answers[track.mediaId] = kotlinx.coroutines.CompletableDeferred(Result.success<String?>(null)) else answers.remove(track.mediaId)
            }
            throw e
        }
    }
}
