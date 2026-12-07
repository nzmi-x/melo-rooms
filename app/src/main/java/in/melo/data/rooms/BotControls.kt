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
import kotlinx.coroutines.launch

/**
 * Sends the bot volume once the slider has settled: releases closer together than [windowMs]
 * collapse into the last one, so dragging back and forth is not a burst of commands.
 */
class BotVolumeCoalescer(
    private val scope: CoroutineScope,
    private val send: (percent: Int) -> Unit,
    private val windowMs: Long = WINDOW_MS,
) {
    private var pending: Job? = null

    fun submit(percent: Int) {
        val value = percent.coerceIn(0, 100)
        pending?.cancel()
        pending = scope.launch {
            delay(windowMs)
            send(value)
        }
    }

    companion object { const val WINDOW_MS = 250L }
}

/** The host's channel pick for the next Start. Only a joinable channel can be picked. */
class BotChannelSelection {
    var selectedId: String? = null
        private set

    /** False (and the pick unchanged) when [id] is not a joinable channel in [channels]. */
    fun select(id: String, channels: List<BotChannel>): Boolean {
        if (channels.none { it.id == id && it.joinable }) return false
        selectedId = id
        return true
    }

    /** After a new list arrives: the pick stays while it is still listed and joinable, else it is dropped. */
    fun reconcile(channels: List<BotChannel>) {
        val id = selectedId ?: return
        if (channels.none { it.id == id && it.joinable }) selectedId = null
    }

    fun clear() { selectedId = null }

    /** What goes in `bot.start`'s `channelId`: the pick, or null to let the bot choose. */
    fun startChannelId(): String? = selectedId
}

/** What the bot card shows and lets the viewer do; pure so it can be tested without a screen. */
data class BotCardModel(
    val present: Boolean,
    val connected: Boolean,
    val following: Boolean,
    val volume: Int,
    val muted: Boolean,
    /** Slider, mute switch and Start/Stop are only offered to the host. */
    val controlsVisible: Boolean,
    /** What the Start/Stop button would do; null when it is hidden. */
    val toggle: Toggle?,
    /** "Oda · 3 in the channel": where the bot is, for everyone. Null when it is in none. */
    val currentChannel: CurrentChannel? = null,
    /** Host only, bot not yet in a channel: the channels it can join (joinable ones only). */
    val pickerVisible: Boolean = false,
    val channels: List<BotChannel> = emptyList(),
    /** How many listed channels are left out because the bot cannot join them. */
    val hiddenChannels: Int = 0,
    val selectedChannelId: String? = null,
    /** The header's refresh action: host only. */
    val refreshVisible: Boolean = false,
    /** The bot follows another room (the server's `reason: "elsewhere"`): no controls here, only "Move here". Never shown as a code. */
    val elsewhere: Boolean = false,
    /** The code of that room, for logs only; null otherwise. */
    val elsewhereRoom: String? = null,
    /** The Start button is shown as "Move here" because the bot is in another room. */
    val moveHere: Boolean = false,
    /** Host only, and only while the bot is not already here; the Start/Stop button is [toggle]. */
    val startEnabled: Boolean = false,
) {
    enum class Toggle { Start, Stop }

    data class CurrentChannel(val name: String, val members: Int?)

    companion object {
        fun of(bot: BotState?, isHost: Boolean, selectedChannelId: String? = null, currentRoom: String? = null): BotCardModel {
            if (bot == null) {
                // No bot: only the host can do something about it (start one).
                return BotCardModel(false, false, false, 100, false, controlsVisible = false, toggle = if (isHost) Toggle.Start else null, startEnabled = isHost)
            }
            val joinable = bot.channels.filter { it.joinable }
            // The server says so (`reason`); comparing room codes is only for a server that does not.
            val other = bot.room?.takeIf { bot.isElsewhere || (it.isNotBlank() && currentRoom != null && !it.equals(currentRoom, ignoreCase = true)) }
            val isElsewhere = bot.isElsewhere || other != null
            val here = !isElsewhere
            val current = (bot.channelName ?: bot.channels.firstOrNull { it.id == bot.channelId }?.name)
                ?.takeIf { it.isNotBlank() && (bot.connected || bot.channelId != null) }
                ?.let { name -> CurrentChannel(name, bot.channels.firstOrNull { it.id == bot.channelId }?.members) }
            return BotCardModel(
                present = true, connected = bot.connected, following = bot.following,
                volume = bot.volume.coerceIn(0, 100), muted = bot.muted,
                controlsVisible = isHost && here,
                toggle = if (!isHost) null else if (bot.connected && here) Toggle.Stop else Toggle.Start,
                currentChannel = if (here) current else null,
                elsewhere = isElsewhere, elsewhereRoom = other,
                moveHere = isHost && !here,
                startEnabled = isHost && !(bot.connected && here),
                pickerVisible = isHost && !(bot.connected && here) && bot.channels.isNotEmpty(),
                channels = joinable,
                hiddenChannels = bot.channels.size - joinable.size,
                selectedChannelId = selectedChannelId?.takeIf { id -> joinable.any { it.id == id } },
                refreshVisible = isHost,
            )
        }
    }
}
