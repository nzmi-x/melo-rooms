/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

/**
 * When this phone's "Mute app" switch makes sense. It silences only the local output, so it is
 * offered, and kept, only while the Discord bot is following this room: otherwise nobody would
 * hear the room at all. Pure, so it is tested without a screen.
 */
object AppMute {
    /** The switch is offered: the bot is present, following, and attached to this room (null [currentRoom] = this one). */
    fun available(bot: BotState?, currentRoom: String? = null): Boolean {
        if (bot == null || !bot.following) return false
        val elsewhere = bot.room?.takeIf { it.isNotBlank() && currentRoom != null && !it.equals(currentRoom, ignoreCase = true) }
        return elsewhere == null
    }

    /**
     * Whether a mute that is on must be dropped for this state. Only an open socket (banner None)
     * can say the bot stopped following; a reconnect or the wait for the first state keeps the mute.
     */
    fun mustClear(ui: RoomUiState, currentRoom: String? = null): Boolean =
        ui.banner == RoomBanner.None && !available(ui.bot, currentRoom)

    /** What the switch really becomes when asked for [requested]: on only inside a joined room whose bot follows it. */
    fun effective(requested: Boolean, inRoom: Boolean, bot: BotState?, currentRoom: String? = null): Boolean =
        requested && inRoom && available(bot, currentRoom)
}
