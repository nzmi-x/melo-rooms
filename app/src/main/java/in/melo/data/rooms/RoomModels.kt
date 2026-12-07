/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonClassDiscriminator

/*
 * Wire models of the Listen Together session protocol (v1), mirrored from the
 * server's protocol table: JSON text frames discriminated by `type`.
 */

/** The canonical track object. The server stores it verbatim; nothing else belongs here. */
@Serializable
data class TrackRef(
    val key: String,
    /** Null when the source does not state a length; progress maths reads that as 0, and the frame is never dropped for it. */
    val durationMs: Long? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val isrc: String? = null,
    val cover: String? = null,
)

@Serializable
data class Member(val id: String = "", val name: String = "")

/** A percentage read whether the server writes `40` or `40.0`, and never a reason to drop the whole frame. */
object LenientPercent : KSerializer<Int> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("LenientPercent", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: Int) = encoder.encodeInt(value)
    override fun deserialize(decoder: Decoder): Int =
        ((decoder as? JsonDecoder)?.decodeJsonElement() as? JsonPrimitive)?.doubleOrNull?.toInt() ?: 100
}

/** The Discord bot's state in a room; absent from the snapshot (null in [StateMessage]) when the room has none. */
@Serializable
data class BotState(
    val connected: Boolean = false,
    val following: Boolean = false,
    @Serializable(with = LenientPercent::class) val volume: Int = 100,
    val muted: Boolean = false,
    /** The voice channel the bot is in, if any. */
    val channelId: String? = null,
    val channelName: String? = null,
    /** The room the bot is attached to; when it is not this one, `connected` is false. */
    val room: String? = null,
    /** `elsewhere`: the bot follows another room, so this room's controls must not act on it. */
    val reason: String? = null,
    /** Channels the bot has listed (see `bot.refresh`). */
    val channels: List<BotChannel> = emptyList(),
) {
    val isElsewhere: Boolean get() = reason.equals("elsewhere", ignoreCase = true)
}

@Serializable
data class BotChannel(
    val id: String,
    val name: String = "",
    val members: Int = 0,
    val joinable: Boolean = true,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface ServerMessage

@Serializable @SerialName("state")
data class StateMessage(
    val queue: List<TrackRef> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val at: Long = 0,
    val serverTime: Long = 0,
    val hostId: String? = null,
    val members: List<Member> = emptyList(),
    val you: String? = null,
    /** The server-issued seat of this member in the room; sent back as `seat=` on reconnect. */
    val seat: String? = null,
    /** `public`, `ask` or `private`, when the server says. */
    val policy: String? = null,
    /** The room's own name, when the server has one. */
    val name: String? = null,
    val bot: BotState? = null,
) : ServerMessage

@Serializable @SerialName("track")
data class TrackMessage(val track: TrackRef, val index: Int, val at: Long) : ServerMessage

@Serializable @SerialName("timeline")
data class TimelineMessage(val playing: Boolean, val positionMs: Long, val at: Long) : ServerMessage

@Serializable @SerialName("queue")
data class QueueMessage(
    val queue: List<TrackRef> = emptyList(),
    /** The current index after the change, as the server computed it (null only from a server that predates it). */
    val index: Int? = null,
) : ServerMessage

@Serializable @SerialName("pong")
data class PongMessage(
    /** The server echoes our `t0` as a float (`1796573487461.0`), so it is read as one. */
    val t0: Double,
    val serverTime: Long,
) : ServerMessage

@Serializable @SerialName("error")
data class ErrorMessage(val code: String = "", val message: String = "") : ServerMessage

/** A friend asking to join; only the host receives it. */
@Serializable
data class KnockFrom(val userId: String, val name: String = "")

@Serializable @SerialName("knock")
data class KnockMessage(val from: KnockFrom) : ServerMessage

/** Outcome of this client's own knock: `admitted` (with a token), `pending`, or `denied`. */
@Serializable @SerialName("knockResult")
data class KnockResultMessage(val status: String, val token: String? = null) : ServerMessage

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("type")
sealed interface ClientMessage

@Serializable @SerialName("hello")
data class Hello(val name: String) : ClientMessage

@Serializable @SerialName("queue.add")
data class QueueAdd(val tracks: List<TrackRef>) : ClientMessage

@Serializable @SerialName("queue.remove")
data class QueueRemove(val index: Int) : ClientMessage

@Serializable @SerialName("play")
data class Play(val index: Int) : ClientMessage

@Serializable @SerialName("pause")
data object Pause : ClientMessage

@Serializable @SerialName("resume")
data object Resume : ClientMessage

@Serializable @SerialName("seek")
data class Seek(val positionMs: Long) : ClientMessage

@Serializable @SerialName("skip")
data object Skip : ClientMessage

@Serializable @SerialName("ping")
data class Ping(val t0: Long) : ClientMessage

@Serializable @SerialName("claimHost")
data object ClaimHost : ClientMessage

/** The host's answer to a knock. `once` is always sent: false means the friend is now always allowed. */
@Serializable @SerialName("knockAnswer")
data class KnockAnswer(val to: String, val allow: Boolean, val once: Boolean) : ClientMessage

/** Host-only bot commands; anyone else is answered with `not_host`, a room without a bot with `no_bot`. */
/** [channelId] picks the voice channel to join; left out, the bot chooses. */
@Serializable @SerialName("bot.start")
data class BotStart(val channelId: String? = null) : ClientMessage

/** Asks the bot to list its channels again; the answer is the next `state`. */
@Serializable @SerialName("bot.refresh")
data object BotRefresh : ClientMessage

@Serializable @SerialName("bot.stop")
data object BotStop : ClientMessage

@Serializable @SerialName("bot.volume")
data class BotVolume(val percent: Int) : ClientMessage

@Serializable @SerialName("bot.mute")
data class BotMute(val muted: Boolean) : ClientMessage

object RoomJson {
    val json = Json {
        ignoreUnknownKeys = true
        // A null or unknown value for a field that has a default (a bot member without a name, say) must not drop the frame.
        coerceInputValues = true
        explicitNulls = false
        encodeDefaults = false
    }

    fun encode(message: ClientMessage): String = json.encodeToString(ClientMessage.serializer(), message)

    /** Null for a frame that is not valid JSON or has a type this client does not know. */
    fun decode(text: String): ServerMessage? = decodeResult(text).getOrNull()

    /** Like [decode], keeping why a frame was refused so it can be logged. */
    fun decodeResult(text: String): Result<ServerMessage> =
        runCatching { json.decodeFromString(ServerMessage.serializer(), text) }
}
