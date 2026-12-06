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
) {
    enum class Toggle { Start, Stop }

    companion object {
        fun of(bot: BotState?, isHost: Boolean): BotCardModel {
            if (bot == null) {
                // No bot: only the host can do something about it (start one).
                return BotCardModel(false, false, false, 100, false, controlsVisible = false, toggle = if (isHost) Toggle.Start else null)
            }
            return BotCardModel(
                present = true, connected = bot.connected, following = bot.following,
                volume = bot.volume.coerceIn(0, 100), muted = bot.muted,
                controlsVisible = isHost,
                toggle = if (!isHost) null else if (bot.connected) Toggle.Stop else Toggle.Start,
            )
        }
    }
}
