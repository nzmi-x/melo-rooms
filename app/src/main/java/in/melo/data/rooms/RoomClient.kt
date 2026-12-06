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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import java.util.UUID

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

class KtorRoomConnector(private val http: HttpClient = HttpClient(OkHttp) { install(WebSockets) }) : RoomConnector {
    override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
        http.webSocket(urlString = url) {
            block(object : RoomSession {
                override suspend fun send(text: String) = this@webSocket.send(Frame.Text(text))
                override suspend fun receive(onText: suspend (String) -> Unit) {
                    for (frame in incoming) if (frame is Frame.Text) onText(frame.readText())
                }
            })
        }
    }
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
    /** Stable across reconnects (and ideally launches): it is how the server knows this member. */
    val clientId: String = newClientId(),
    private val connector: RoomConnector = KtorRoomConnector(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** The friends identity, sent as `user=` so the server can apply join policy. */
    private val userId: String? = null,
    /** The proof for [userId] (the friends identity's device token); without it no `user` is sent at all. */
    private val deviceToken: String? = null,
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
    @Volatile private var session: RoomSession? = null
    private var job: Job? = null

    /**
     * The address every attempt dials, first connect and every reconnect alike (this is the only place it is built).
     * `user` is sent only together with its `token`: the server rejects a bare user id as a bad device token.
     */
    fun url(): String {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        val identity = if (!userId.isNullOrBlank() && !deviceToken.isNullOrBlank()) "&user=${enc(userId)}&token=${enc(deviceToken)}" else ""
        return "${baseUrl.trimEnd('/')}/ws?room=${enc(room)}&name=${enc(name)}&client=${enc(clientId)}$identity"
    }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            var attempt = 0
            while (isActive) {
                try {
                    connector.connect(url()) { s ->
                        attempt = 0
                        session = s
                        _state.update { it.copy(connected = true) }
                        // Everything below happens because the socket opened, in this client's own scope.
                        s.send(RoomJson.encode(Hello(name)))
                        ping(s)
                        val keepAlive = launch {
                            while (isActive) { delay(PING_INTERVAL_MS); ping(s) }
                        }
                        try {
                            s.receive { text -> handle(text, s) }
                        } finally {
                            keepAlive.cancel()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    say("socket ended: ${e.javaClass.simpleName}: ${e.message}")
                    // Retried below; the UI sees connected = false.
                } finally {
                    session = null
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

    /** Fire and forget; false when there is no open socket (commands are not queued across outages). */
    fun send(message: ClientMessage): Boolean {
        val s = session ?: return false
        if (message is BotStart || message is BotRefresh || message is BotStop || message is BotVolume || message is BotMute) botCommandAt = clock()
        if (message is BotRefresh) {
            // Spinner until the next state, but never forever if the bot does not answer.
            _state.update { it.copy(botRefreshing = true) }
            scope.launch { delay(REFRESH_TIMEOUT_MS); _state.update { it.copy(botRefreshing = false) } }
        }
        scope.launch { runCatching { s.send(RoomJson.encode(message)) } }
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
                _state.update {
                it.copy(
                    queue = m.queue, index = m.index, playing = m.playing, positionMs = m.positionMs,
                    at = m.at, serverTime = m.serverTime, hostId = m.hostId, members = m.members, you = m.you,
                    roomName = m.name ?: it.roomName, bot = m.bot, botRefreshing = false,
                )
                }
            }
            is TrackMessage -> _state.update {
                val queue = if (m.index in it.queue.indices) it.queue.toMutableList().also { q -> q[m.index] = m.track } else it.queue
                it.copy(queue = queue, index = m.index, playing = true, positionMs = 0, at = m.at)
            }
            is TimelineMessage -> _state.update { it.copy(playing = m.playing, positionMs = m.positionMs, at = m.at) }
            is QueueMessage -> _state.update { it.copy(queue = m.queue, index = it.index.coerceAtMost(m.queue.lastIndex)) }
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

        private val TOKEN = Regex("""([?&](?:token|key)=)[^&\s"']*""")

        /** [text] with the value of any `token=` / `key=` query parameter replaced. */
        fun redact(text: String): String = TOKEN.replace(text) { it.groupValues[1] + "***" }

        fun newClientId(): String = UUID.randomUUID().toString()

        /** 1 s, 2 s, 4 s ... capped at 30 s. */
        fun backoffMs(attempt: Int): Long = (1000L shl attempt.coerceIn(0, 5)).coerceAtMost(30_000L)
    }
}
