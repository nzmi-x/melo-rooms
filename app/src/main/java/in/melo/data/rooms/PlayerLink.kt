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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Whether this phone is connected to the app's playback session, for the room screen. */
sealed interface LinkStatus {
    data object Connecting : LinkStatus
    data object Ok : LinkStatus
    data class Failed(val reason: String) : LinkStatus
}

/**
 * Connects to something (the playback session's controller) and keeps trying until it does:
 * every failure is kept as a reason in [status] rather than swallowed, and a lost connection
 * ([lost]) starts the attempts again. Nothing here is tied to a screen.
 */
class ControllerLinker<C : Any>(
    private val scope: CoroutineScope,
    private val backoffMs: (attempt: Int) -> Long = { minOf(15_000L, 1_000L shl minOf(it, 4)) },
    private val connect: suspend () -> C,
) {
    private val _status = MutableStateFlow<LinkStatus>(LinkStatus.Connecting)
    val status: StateFlow<LinkStatus> = _status.asStateFlow()
    private val _controller = MutableStateFlow<C?>(null)
    val controller: StateFlow<C?> = _controller.asStateFlow()
    private var job: Job? = null

    /** Starts connecting unless connected or already trying; safe to call whenever the controller is wanted. */
    @Synchronized fun ensure() {
        if (_controller.value != null || job?.isActive == true) return
        job = scope.launch {
            var attempt = 0
            while (true) {
                _status.value = LinkStatus.Connecting
                try {
                    _controller.value = connect()
                    _status.value = LinkStatus.Ok
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    _status.value = LinkStatus.Failed(describe(e))
                    delay(backoffMs(attempt++))
                }
            }
        }
    }

    /** The connection dropped: forget it, say why, and reconnect. */
    fun lost(reason: String) {
        _controller.value = null
        _status.value = LinkStatus.Failed(reason)
        ensure()
    }

    fun stop() { job?.cancel(); job = null; _controller.value = null }

    companion object {
        fun describe(e: Throwable): String {
            val root = generateSequence(e) { it.cause }.last()
            return root.message?.takeIf { it.isNotBlank() } ?: root::class.simpleName ?: "unknown error"
        }
    }
}

/** What the player is doing right now, as one poll reads it. */
data class PlayerSnapshot(
    val track: LocalTrack?,
    val playWhenReady: Boolean,
    val positionMs: Long,
    val queue: List<LocalTrack> = emptyList(),
)

/**
 * Turns the player's listener callbacks and 1 s polls into one stream of [LocalEvent]s, each
 * change once: both read and write the same last-seen state, so whichever notices first emits
 * and the other sees nothing new. A field is seen for the first time silently (what was already
 * playing is not "started").
 */
class PlayerEventSource {
    private var mediaId: String? = null
    private var playWhenReady: Boolean? = null
    private var queueIds: List<String>? = null
    private var pos = 0L
    private var posAt = 0L
    private var posKnown = false

    private fun expected(now: Long) = if (playWhenReady == true) pos + (now - posAt) else pos

    @Synchronized fun fromListener(event: LocalEvent, now: Long): LocalEvent? = when (event) {
        is LocalEvent.ItemStarted ->
            if (event.track.mediaId == mediaId) null else { mediaId = event.track.mediaId; posKnown = false; event }
        is LocalEvent.Playing ->
            if (event.playing == playWhenReady) null else { playWhenReady = event.playing; pos = expected(now).takeIf { posKnown } ?: pos; posAt = now; event }
        is LocalEvent.Seeked ->
            if (posKnown && abs(event.positionMs - expected(now)) <= LISTENER_SEEK_SLACK_MS) null
            else { pos = event.positionMs; posAt = now; posKnown = true; event }
        is LocalEvent.QueueChanged -> {
            val ids = event.items.map { it.mediaId }
            if (ids == queueIds) null else { queueIds = ids; event }
        }
    }

    private var polled = false

    /**
     * The first poll adopts what is already playing: a current item is an [LocalEvent.ItemStarted]
     * (with its play state and queue), so a room joined mid-song picks the song up. With nothing
     * playing the first poll is only a baseline, and an item that appears later is a start.
     */
    @Synchronized fun poll(s: PlayerSnapshot, now: Long): List<LocalEvent> {
        val out = mutableListOf<LocalEvent>()
        val initial = !polled
        polled = true
        val silent = initial && s.track == null
        val id = s.track?.mediaId
        if (id != null && id != mediaId) {
            mediaId = id; pos = s.positionMs; posAt = now; posKnown = true
            out += LocalEvent.ItemStarted(s.track, s.positionMs)
        } else if (id != null) {
            if (posKnown && abs(s.positionMs - expected(now)) > POLL_SEEK_JUMP_MS) out += LocalEvent.Seeked(s.positionMs)
            pos = s.positionMs; posAt = now; posKnown = true
        }
        if (playWhenReady != s.playWhenReady) {
            playWhenReady = s.playWhenReady
            if (!silent) out += LocalEvent.Playing(s.playWhenReady)
        }
        val ids = s.queue.map { it.mediaId }
        if (ids != queueIds) {
            queueIds = ids
            if (!silent) out += LocalEvent.QueueChanged(s.queue, id)
        }
        return out
    }

    companion object {
        const val POLL_SEEK_JUMP_MS = 1_500L
        const val LISTENER_SEEK_SLACK_MS = 300L
        const val POLL_INTERVAL_MS = 1_000L
    }
}

/**
 * Polls the player forever: the first snapshot is announced (what already plays is the room's
 * start, so its events are emitted, never dropped), then one diff per [PlayerEventSource.POLL_INTERVAL_MS].
 */
suspend fun PlayerEventSource.pump(snapshot: () -> PlayerSnapshot, now: () -> Long, emit: (LocalEvent) -> Unit): Nothing {
    poll(snapshot(), now()).forEach(emit)
    while (true) {
        delay(PlayerEventSource.POLL_INTERVAL_MS)
        poll(snapshot(), now()).forEach(emit)
    }
}

/** The debug line on the room screen, and the mirror's counters behind it. */
data class MirrorStats(val sent: Int = 0, val seen: Int = 0, val last: String = "-")

object RoomDebug {
    /** On for this build; flip to hide the line. */
    @Volatile var enabled = true

    fun line(you: String?, hostId: String?, isHost: Boolean, stats: MirrorStats) =
        "you=${you?.take(8) ?: "-"} host=${hostId?.take(8) ?: "-"} host?=${if (isHost) "yes" else "no"} " +
            "mirror=${stats.sent}/${stats.seen} last=${stats.last}"
}
