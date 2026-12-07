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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** The three things the controller needs from a player, so tests need no Android player. */
interface RoomPlayer {
    /** Null while there is no player or nothing is loaded. */
    fun currentPositionMs(): Long?
    fun isBuffering(): Boolean
    fun seekToMs(positionMs: Long)
    fun setSpeed(speed: Float)
}

/** What to say about the connection above the room, if anything. */
enum class RoomBanner { None, Connecting, Reconnecting, ServerError }

data class RoomUiState(
    val joined: Boolean = false,
    val connected: Boolean = false,
    val roomCode: String = "",
    val isHost: Boolean = false,
    val hostName: String? = null,
    /** A private room is shown with a lock rather than a name for who may enter. */
    val isPrivate: Boolean = false,
    val hostId: String? = null,
    val you: String? = null,
    /** Where the room timeline is now (what a seek is relative to). */
    val positionMs: Long = 0,
    val members: List<Member> = emptyList(),
    val nowPlaying: TrackRef? = null,
    val playing: Boolean = false,
    val driftMs: Long? = null,
    /** Server clock minus this phone's, once known: seeded by the first state, refined by pongs. */
    val clockOffsetMs: Long? = null,
    val aligned: Boolean = false,
    val nudgeMs: Long = 0,
    /** The room's name: its own, else the host's. Never its code. */
    val title: String = "",
    /** The room's queue as the server holds it, for the queue list. */
    val queue: List<TrackRef> = emptyList(),
    val index: Int = -1,
    /** A track this phone could not resolve anywhere and so is not playing; the room carries on. */
    val skippedTitle: String? = null,
    /** Host only: the friend waiting to be let in, until it expires. */
    val knock: PendingKnock? = null,
    /** The room's Discord bot, null when it has none. */
    val bot: BotState? = null,
    val botRefreshing: Boolean = false,
    val banner: RoomBanner = RoomBanner.None,
    val errorMessage: String? = null,
)

/** What the sync line shows: measuring only until the first state, then drift (a track playing) or the offset. */
sealed interface ClockLine {
    data object Measuring : ClockLine
    data class Drift(val ms: Long) : ClockLine
    data class Offset(val ms: Long) : ClockLine
}

val RoomUiState.clockLine: ClockLine
    get() = when {
        driftMs != null -> ClockLine.Drift(driftMs)
        clockOffsetMs != null -> ClockLine.Offset(clockOffsetMs)
        else -> ClockLine.Measuring
    }

/**
 * Glue between a [RoomClient] and the local player: every [TICK_MS] it compares the
 * player with the room timeline and applies [SyncEngine.decision]. It never throws;
 * connection trouble shows up as [RoomUiState.banner].
 */
class RoomController(
    private val scope: CoroutineScope,
    private val client: RoomClient,
    private val player: RoomPlayer,
    private val clock: () -> Long = System::currentTimeMillis,
    initialNudgeMs: Long = 0,
    private val onNudgeChanged: (Long) -> Unit = {},
    /** False while a new track is being loaded, so the old one is not "corrected" toward the new timeline. */
    private val syncEnabled: () -> Boolean = { true },
) {
    private val _ui = MutableStateFlow(RoomUiState(roomCode = client.room, nudgeMs = initialNudgeMs))
    val ui: StateFlow<RoomUiState> = _ui.asStateFlow()

    private var ticker: Job? = null
    private var knockListener: Job? = null
    private val knocks = KnockQueue()
    private var seekIssuedAt: Long? = null
    private var speed = 1f
    @Volatile private var skippedTitle: String? = null
    @Volatile private var nudgeMs = initialNudgeMs

    fun start() {
        if (ticker?.isActive == true) return
        _ui.value = _ui.value.copy(joined = true)
        knockListener = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                if (event is KnockMessage) knocks.add(event.from.userId, event.from.name, clock())
                // The first state seeds the clock: show it now rather than at the next tick.
                if (event is StateMessage && _ui.value.clockOffsetMs == null && client.clockOffset.offsetMs != null) runCatching { tick(clock()) }
            }
        }
        client.start()
        ticker = scope.launch {
            while (isActive) {
                runCatching { tick(clock()) }
                delay(TICK_MS)
            }
        }
    }

    fun leave() {
        ticker?.cancel(); ticker = null
        knockListener?.cancel(); knockListener = null
        knocks.clear()
        client.stop()
        resetSpeed()
        _ui.value = RoomUiState(roomCode = client.room, nudgeMs = nudgeMs)
    }

    /** Positive plays the phone later in the track than the timeline (for a speaker that lags). */
    fun setNudge(ms: Long) {
        nudgeMs = ms.coerceIn(NUDGE_MIN_MS, NUDGE_MAX_MS)
        onNudgeChanged(nudgeMs)
        _ui.value = _ui.value.copy(nudgeMs = nudgeMs)
    }

    fun send(message: ClientMessage): Boolean = client.send(message)

    /** The engine moved the player itself: hold decisions until it settles. */
    fun noteSeek(localNow: Long) { seekIssuedAt = localNow; resetSpeed() }

    fun setSkipped(title: String?) {
        skippedTitle = title
        _ui.value = _ui.value.copy(skippedTitle = title)
    }

    /** Answers a knock. [once] false means the friend is now always allowed (the caller saves that policy). */
    fun answerKnock(userId: String, allow: Boolean, once: Boolean): Boolean {
        val sent = client.send(KnockAnswer(to = userId, allow = allow, once = once))
        knocks.remove(userId)
        _ui.value = _ui.value.copy(knock = knocks.current(clock()))
        return sent
    }

    /** One pass of the loop; public so tests drive time themselves. */
    fun tick(localNow: Long) {
        val room = client.state.value
        val host = room.hostId
        val offsetKnown = client.clockOffset.offsetMs != null
        val track = room.queue.getOrNull(room.index)

        var drift: Long? = null
        var aligned = false
        val actual = player.currentPositionMs()
        if (room.connected && offsetKnown && actual != null && track != null && syncEnabled()) {
            val target = SyncEngine.targetPosition(room, client.clockOffset.serverNow(localNow)) + nudgeMs
            drift = actual - target
            val inFlight = seekIssuedAt?.let { localNow - it < SEEK_SETTLE_MS } == true
            if (!room.playing) {
                // A frozen timeline is not chased.
                resetSpeed()
            } else if (!player.isBuffering()) {
                when (val d = SyncEngine.decision(actual, target, inFlight)) {
                    is Decision.Seek -> { player.seekToMs(d.positionMs); seekIssuedAt = localNow; resetSpeed() }
                    is Decision.Rate -> setSpeed(d.speed)
                    Decision.None -> resetSpeed()
                }
            }
            aligned = kotlin.math.abs(drift) < SyncEngine.NUDGE_THRESHOLD_MS
        }

        _ui.value = RoomUiState(
            joined = ticker?.isActive == true,
            connected = room.connected,
            roomCode = client.room,
            isHost = room.you != null && room.you == host,
            hostName = room.members.firstOrNull { it.id == host }?.name,
            isPrivate = room.policy.equals("private", ignoreCase = true),
            hostId = host,
            you = room.you,
            positionMs = if (offsetKnown) SyncEngine.targetPosition(room, client.clockOffset.serverNow(localNow)) else room.positionMs,
            members = room.members,
            nowPlaying = track,
            playing = room.playing,
            driftMs = drift,
            clockOffsetMs = client.clockOffset.offsetMs,
            aligned = aligned,
            nudgeMs = nudgeMs,
            title = room.roomName?.takeIf(String::isNotBlank) ?: room.members.firstOrNull { it.id == host }?.name.orEmpty(),
            queue = room.queue,
            index = room.index,
            skippedTitle = skippedTitle,
            knock = if (room.you != null && room.you == host) knocks.current(localNow) else null,
            bot = room.bot,
            botRefreshing = room.botRefreshing,
            banner = when {
                room.connected && room.lastError != null -> RoomBanner.ServerError
                room.connected -> RoomBanner.None // an open socket is never "Connecting", even before the first state
                room.hostId == null && room.you == null -> RoomBanner.Connecting
                else -> RoomBanner.Reconnecting
            },
            errorMessage = room.lastError?.message?.ifBlank { room.lastError.code },
        )
    }

    private fun setSpeed(value: Float) {
        if (value != speed) { speed = value; player.setSpeed(value) }
    }

    private fun resetSpeed() = setSpeed(1f)

    companion object {
        const val TICK_MS = 2_000L
        /** After a seek the player reports old positions for a moment; no decision is taken meanwhile. */
        const val SEEK_SETTLE_MS = 1_500L
        const val NUDGE_MIN_MS = -500L
        const val NUDGE_MAX_MS = 500L
    }
}
