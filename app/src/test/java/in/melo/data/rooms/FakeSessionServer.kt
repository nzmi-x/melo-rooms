/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.channels.Channel
import java.net.URI
import java.net.URLDecoder

/**
 * A session server implementing the room protocol (members, host, queue, timeline, pong) for
 * tests. [now] is the server clock; clients reach it through [connector] with no real sockets.
 */
class FakeSessionServer(private val now: () -> Long, private val roomName: String? = null) {
    private class Member(val id: String, var name: String, val out: Channel<String>)

    private val members = LinkedHashMap<String, Member>()
    private val queue = mutableListOf<TrackRef>()
    private var index = -1
    private var playing = false
    private var positionMs = 0L
    private var at = 0L
    private var hostId: String? = null

    /** The room's bot; null until a host starts one. */
    var bot: BotState? = null
        set(value) { field = value; broadcastState() }

    /** What the bot would list on `bot.refresh`, and how many refreshes it was asked for. */
    /** Keys the server's TrackRef validation refuses (error frame, nothing stored). */
    var rejectKey: (String) -> Boolean = { false }
    var botChannels: List<BotChannel> = emptyList()
    var refreshes = 0

    val memberCount: Int get() = members.size

    /** Every address dialled, in order. */
    val urls = mutableListOf<String>()
    private var seatCounter = 0
    private fun assertNoClientIdentity(params: Map<String, String>) {
        check("client" !in params) { "client= is no identity proof and must not be sent" }
    }

    private fun position(): Long = if (playing) positionMs + (now() - at) else positionMs

    val connector = RoomConnector { url, block ->
        val params = URI(url).rawQuery.split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
        }
        assertNoClientIdentity(params)
        // The server issues seats: a presented one is that member's again (and refused while it is live), a missing one is new.
        val id = params["seat"]?.takeIf { it.isNotBlank() } ?: "seat-${++seatCounter}"
        if (members.containsKey(id)) throw RoomRejectedException(RoomClient.SEAT_TAKEN, "seat taken")
        urls += url
        val out = Channel<String>(Channel.UNLIMITED)
        members[id] = Member(id, params["name"].orEmpty(), out)
        try {
            block(object : RoomSession {
                override suspend fun send(text: String) = handle(id, text)
                override suspend fun receive(onText: suspend (String) -> Unit) {
                    for (frame in out) onText(frame)
                }
            })
        } finally {
            members.remove(id)?.out?.close()
            if (hostId == id) hostId = members.keys.firstOrNull()
            broadcastState()
        }
    }

    private fun encode(m: ServerMessage) = RoomJson.json.encodeToString(ServerMessage.serializer(), m)

    private fun stateFor(id: String) = StateMessage(
        queue = queue.toList(), index = index, playing = playing, positionMs = positionMs, at = at,
        serverTime = now(), hostId = hostId, members = members.values.map { Member(it.id, it.name) }, you = id, seat = id, name = roomName, bot = bot,
    )

    private fun Member(id: String, name: String) = `in`.melo.data.rooms.Member(id, name)

    private fun broadcastState() = members.values.forEach { it.out.trySend(encode(stateFor(it.id))) }
    private fun broadcast(m: ServerMessage) = members.values.forEach { it.out.trySend(encode(m)) }

    private fun handle(id: String, text: String) {
        val me = members[id] ?: return
        val message = RoomJson.json.decodeFromString(ClientMessage.serializer(), text)
        val isHost = hostId == id
        fun hostOnly(block: () -> Unit) {
            if (isHost) block() else me.out.trySend(encode(ErrorMessage("not_host", "only the host controls playback")))
        }
        when (message) {
            is Hello -> {
                me.name = message.name
                if (hostId == null) hostId = id
                broadcastState()
            }
            is Ping -> me.out.trySend(encode(PongMessage(message.t0.toDouble(), now())))
            ClaimHost -> if (hostId == null) { hostId = id; broadcastState() }
            is QueueAdd -> hostOnly {
                if (message.tracks.any { rejectKey(it.key) }) me.out.trySend(encode(ErrorMessage("invalid_track", "String should match pattern ^[a-z0-9_-]+:.+$")))
                else { queue += message.tracks; broadcast(QueueMessage(queue.toList(), index)) }
            }
            is QueueRemove -> hostOnly {
                queue.removeAt(message.index)
                if (message.index < index) index--
                broadcast(QueueMessage(queue.toList(), index))
            }
            is Play -> hostOnly { startTrack(message.index) }
            Skip -> hostOnly { if (index + 1 < queue.size) startTrack(index + 1) }
            Pause -> hostOnly { positionMs = position(); playing = false; at = now(); broadcast(TimelineMessage(false, positionMs, at)) }
            Resume -> hostOnly { playing = true; at = now(); broadcast(TimelineMessage(true, positionMs, at)) }
            is Seek -> hostOnly { positionMs = message.positionMs; at = now(); broadcast(TimelineMessage(playing, positionMs, at)) }
            is KnockAnswer -> Unit
            is BotStart -> hostOnly {
                val wanted = message.channelId
                val ch = botChannels.firstOrNull { it.id == wanted }
                if (wanted != null && (ch == null || !ch.joinable)) {
                    me.out.trySend(encode(ErrorMessage("channel_rejected", "the bot cannot join that channel")))
                } else {
                    bot = BotState(connected = true, following = true, channelId = ch?.id, channelName = ch?.name, channels = botChannels)
                }
            }
            BotRefresh -> hostOnly { if (bot == null) noBot(me) else { refreshes++; bot = bot?.copy(channels = botChannels) } }
            BotStop -> hostOnly { if (bot == null) noBot(me) else bot = bot?.copy(connected = false, following = false) }
            is BotVolume -> hostOnly { if (bot == null) noBot(me) else bot = bot?.copy(volume = message.percent) }
            is BotMute -> hostOnly { if (bot == null) noBot(me) else bot = bot?.copy(muted = message.muted) }
        }
    }

    private fun noBot(me: Member) { me.out.trySend(encode(ErrorMessage("no_bot", "this room has no bot"))) }

    private fun startTrack(i: Int) {
        if (i !in queue.indices) return
        index = i; playing = true; positionMs = 0; at = now()
        broadcast(TrackMessage(queue[i], i, at))
    }
}
