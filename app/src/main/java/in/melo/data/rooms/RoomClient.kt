/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/** One open socket, whatever carries it. */
interface RoomSession {
    suspend fun send(text: String)

    /** Suspends reading frames until the socket closes; returns or throws when it does. */
    suspend fun receive(onText: suspend (String) -> Unit)
}

fun interface RoomConnector {
    /** Opens [url], runs [block] while it is open, and throws if it cannot open. */
    suspend fun connect(url: String, block: suspend (RoomSession) -> Unit)
}

/** The server closed the socket for a reason a retry cannot fix (see [RoomRefusal.terminal]); [code] is the close status. */
class RoomRejectedException(val code: Int, message: String) : Exception(message) {
    val refusal: RoomRefusal get() = RoomRefusal.of(code, message.orEmpty())
}

/** Why the server refused a socket, from its close status and reason (never from the status alone: 4403 means five things). */
enum class RoomRefusal(val wire: String) {
    SeatTaken("seat_taken"), AdmissionRequired("admission_required"), InviteOnly("invite_only"), RoomFull("room_full"),
    BadIdentity("bad_identity"), UnknownRoom("unknown_room"), BadRequest("bad_request"), Rejected("rejected");

    companion object {
        /** Closes a retry cannot fix: bad request, bad device token, refused entry, unknown owner or room. */
        val TERMINAL_CODES = setOf(4400, 4401, 4403, 4404)
        fun terminal(code: Int) = code in TERMINAL_CODES

        fun of(code: Int, reason: String): RoomRefusal {
            val r = reason.lowercase()
            return when (code) {
                4400 -> BadRequest
                4401 -> BadIdentity
                4404 -> UnknownRoom
                4403 -> when {
                    "seat" in r -> SeatTaken
                    "admission" in r -> AdmissionRequired
                    "invite" in r || "private" in r -> InviteOnly
                    "full" in r -> RoomFull
                    else -> Rejected
                }
                else -> Rejected
            }
        }
    }
}

class KtorRoomConnector(private val http: HttpClient = HttpClient(OkHttp) { install(WebSockets) }) : RoomConnector {
    override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
        val caller = currentCoroutineContext()[Job]
        http.webSocket(urlString = url) {
            /** The server's close status and reason, when it closed the socket on us for a reason a retry cannot fix. */
            suspend fun refusal(wait: Long): RoomRejectedException? = withContext(NonCancellable) {
                val reason = withTimeoutOrNull(wait) { runCatching { closeReason.await() }.getOrNull() } ?: return@withContext null
                if (RoomRefusal.terminal(reason.code.toInt())) RoomRejectedException(reason.code.toInt(), reason.message.ifBlank { "closed ${reason.code}" }) else null
            }
            try {
                block(object : RoomSession {
                    override suspend fun send(text: String) = this@webSocket.send(Frame.Text(text))
                    override suspend fun receive(onText: suspend (String) -> Unit) {
                        for (frame in incoming) if (frame is Frame.Text) onText(frame.readText())
                    }
                })
            } catch (e: Throwable) {
                // Our own cancellation passes through; a session that was closed under us also cancels its scope.
                if (e is CancellationException && caller?.isActive == false) throw e
                // A server that refuses the socket closes it at once, so our first send can fail before any frame is read:
                // the close reason, not that send error, says what happened.
                throw refusal(CLOSE_WAIT_MS) ?: e
            }
            throw refusal(CLOSE_WAIT_MS) ?: return@webSocket
        }
    }

    private companion object { const val CLOSE_WAIT_MS = 1_000L }
}

/**
 * The listener's end of a room: keeps one socket open with exponential backoff,
 * says hello on every open, and publishes the timeline as [state].
 * Nothing here throws into the caller; failures end up in [state] or are retried.
 */
class RoomClient(
    private val scope: CoroutineScope,
    private val baseUrl: String,
    val room: String,
    private val name: String,
    /** The seat the server issued for this room (saved between launches); null on a first join. It is the only identity claim sent. */
    seat: String? = null,
    private val connector: RoomConnector = KtorRoomConnector(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** The friends identity, sent as `user=` so the server can apply join policy. */
    private val userId: String? = null,
    /** The proof for [userId] (the friends identity's device token); without it no `user` is sent at all. */
    private val deviceToken: String? = null,
    /** The one-time grant from an admitted knock; sent as `admit=` until a connection opens with it. */
    admit: String? = null,
    /** Called with each seat the server issues, so it can be kept for the next launch. */
    private val onSeat: (String) -> Unit = {},
    /** Join this friend's own room by owner (`owner=<userId>`) instead of by [room]; the code is then only an internal key. */
    private val owner: String? = null,
    /** Where refused frames and dropped sockets are reported; the default is the Android log. */
    log: (String) -> Unit = { runCatching { android.util.Log.w("RoomClient", it) } },
) {
    /** Every log line passes through here, so a token can never reach a log (errors often quote the URL). */
    private val say: (String) -> Unit = { log(redact(it)) }

    private val _state = MutableStateFlow(RoomState())
    val state: StateFlow<RoomState> = _state.asStateFlow()
    val clockOffset = ClockOffset()

    private val _events = MutableSharedFlow<ServerMessage>(extraBufferCapacity = 32)
    /** Every decoded server message, for listeners that care about events (knocks) rather than state. */
    val events: SharedFlow<ServerMessage> = _events.asSharedFlow()

    private val _botFailures = MutableSharedFlow<BotFailure>(extraBufferCapacity = 8)
    /** Refusals of bot commands (`not_host`, `no_bot`); they never become the room's error banner. */
    val botFailures: SharedFlow<BotFailure> = _botFailures.asSharedFlow()

    @Volatile private var botCommandAt: Long? = null
    @Volatile private var outbox: Channel<ClientMessage>? = null
    @Volatile private var seat: String? = seat
    @Volatile private var admit: String? = admit
    private val dropped = AtomicInteger()
    /** Sends refused because the outgoing queue was full. */
    val droppedSends: Int get() = dropped.get()
    private var job: Job? = null

    /**
     * The address every attempt dials, first connect and every reconnect alike (this is the only place it is built).
     * `user` is sent only together with its `token`: the server rejects a bare user id as a bad device token.
     */
    fun url(): String {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val identity = if (!userId.isNullOrBlank() && !deviceToken.isNullOrBlank()) "&user=${enc(userId)}&token=${enc(deviceToken)}" else ""
        val seatPart = seat?.takeIf { it.isNotBlank() }?.let { "&seat=${enc(it)}" }.orEmpty()
        val admitPart = admit?.takeIf { it.isNotBlank() }?.let { "&admit=${enc(it)}" }.orEmpty()
        val target = owner?.takeIf { it.isNotBlank() }?.let { "owner=${enc(it)}" } ?: "room=${enc(room)}"
        return "${baseUrl.trimEnd('/')}/ws?$target&name=${enc(name)}$seatPart$admitPart$identity"
    }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            var attempt = 0
            while (isActive) {
                try {
                    connector.connect(url()) { s ->
                        attempt = 0
                        admit = null // a grant is for one entry; reconnects present the seat
                        val box = Channel<ClientMessage>(OUTBOX_CAPACITY)
                        outbox = box
                        _state.update { it.copy(connected = true) }
                        // Everything below happens because the socket opened, in this client's own scope.
                        s.send(RoomJson.encode(Hello(name)))
                        ping(s)
                        val keepAlive = launch {
                            while (isActive) { delay(PING_INTERVAL_MS); ping(s) }
                        }
                        // The one writer: commands leave in the order they were sent.
                        val writer = launch { for (m in box) runCatching { s.send(RoomJson.encode(m)) } }
                        try {
                            s.receive { text -> handle(text, s) }
                        } finally {
                            keepAlive.cancel(); writer.cancel(); box.close()
                        }
                    }
                } catch (e: CancellationException) {
                    if (!isActive) throw e // stopped; anything else is the session ending under us, which is retried below
                    say("socket cancelled: ${e.message}")
                } catch (e: RoomRejectedException) {
                    // Not retried: the same seat would be refused again. The UI shows it once.
                    say("room refused the connection: ${e.code} ${e.message}")
                    _state.update { it.copy(lastError = ErrorMessage(e.refusal.wire, e.message.orEmpty())) }
                    return@launch
                } catch (e: Throwable) {
                    say("socket ended: ${e.javaClass.simpleName}: ${e.message}")
                    // Retried below; the UI sees connected = false.
                } finally {
                    outbox = null
                    _state.update { it.copy(connected = false) }
                }
                delay(backoffMs(attempt++))
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * Queues [message] behind earlier ones and returns at once; true means "enqueued", not "delivered".
     * False when there is no open socket (commands are not kept across outages) or the queue is full (counted in [droppedSends]).
     */
    fun send(message: ClientMessage): Boolean {
        val box = outbox ?: return false
        if (box.trySend(message).isFailure) { dropped.incrementAndGet(); say("send queue full, dropped ${message::class.simpleName}"); return false }
        if (message is BotStart || message is BotRefresh || message is BotStop || message is BotVolume || message is BotMute) botCommandAt = clock()
        if (message is BotRefresh) {
            // Spinner until the next state, but never forever if the bot does not answer.
            _state.update { it.copy(botRefreshing = true) }
            scope.launch { delay(REFRESH_TIMEOUT_MS); _state.update { it.copy(botRefreshing = false) } }
        }
        return true
    }

    private suspend fun ping(s: RoomSession) {
        runCatching { s.send(RoomJson.encode(Ping(clock()))) }
    }

    private suspend fun handle(text: String, s: RoomSession) {
        val message = RoomJson.decodeResult(text).getOrElse {
            // Never ends the reading loop: this frame is skipped and the next one is read.
            say("unreadable frame (${it.javaClass.simpleName}: ${it.message?.take(160)}): ${text.take(200)}")
            return
        }
        when (val m = message) {
            is StateMessage -> {
                // A first clock estimate before any pong; pongs replace it.
                if (m.serverTime > 0) clockOffset.seed(m.serverTime, clock())
                m.seat?.takeIf { it.isNotBlank() }?.let { if (it != seat) { seat = it; onSeat(it) } }
                _state.update {
                it.copy(
                    queue = m.queue, index = m.index, playing = m.playing, positionMs = m.positionMs,
                    at = m.at, serverTime = m.serverTime, hostId = m.hostId, members = m.members, you = m.you,
                    roomName = m.name ?: it.roomName, policy = m.policy ?: it.policy, bot = m.bot, botRefreshing = false,
                )
                }
            }
            is TrackMessage -> _state.update {
                val queue = if (m.index in it.queue.indices) it.queue.toMutableList().also { q -> q[m.index] = m.track } else it.queue
                it.copy(queue = queue, index = m.index, playing = true, positionMs = 0, at = m.at)
            }
            is TimelineMessage -> _state.update { it.copy(playing = m.playing, positionMs = m.positionMs, at = m.at) }
            // The index is the server's; only a server that omits it gets the old clamp.
            is QueueMessage -> _state.update { it.copy(queue = m.queue, index = m.index ?: it.index.coerceAtMost(m.queue.lastIndex)) }
            is PongMessage -> {
                clockOffset.addSample(m.t0.toLong(), m.serverTime, clock())
                if (clockOffset.sampleCount < ClockOffset.WINDOW) ping(s)
            }
            is ErrorMessage -> {
                val bot = BotFailure.classify(m, botCommandAt, clock())
                if (bot != null) _botFailures.tryEmit(bot) else _state.update { it.copy(lastError = m) }
            }
            is KnockMessage, is KnockResultMessage -> Unit // surfaced through [events]
        }
        // After the state is updated, so a listener reacting to an event reads the state it describes.
        _events.tryEmit(message)
    }

    companion object {
        /** The cadence of the keep-alive ping that also keeps refining the clock. */
        const val PING_INTERVAL_MS = 5_000L
        const val REFRESH_TIMEOUT_MS = 10_000L
        const val OUTBOX_CAPACITY = 64
        /** The close code the server uses for "this seat is already connected". */
        const val SEAT_TAKEN = 4403

        private val TOKEN = Regex("""([?&](?:token|key)=)[^&\s"']*""")

        /** [text] with the value of any `token=` / `key=` query parameter replaced. */
        fun redact(text: String): String = TOKEN.replace(text) { it.groupValues[1] + "***" }

        /** 1 s, 2 s, 4 s ... capped at 30 s. */
        fun backoffMs(attempt: Int): Long = (1000L shl attempt.coerceIn(0, 5)).coerceAtMost(30_000L)
    }
}
