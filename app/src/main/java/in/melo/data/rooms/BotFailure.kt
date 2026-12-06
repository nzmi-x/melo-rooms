/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

/** Why the server refused a bot command, with its own wording when it gave one. */
data class BotFailure(val kind: Kind, val serverMessage: String?) {
    enum class Kind { NotHost, NoBot }

    companion object {
        /** `not_host` only counts as a bot refusal shortly after a bot command; otherwise it is some other command's. */
        const val RECENT_MS = 5_000L

        /** Null when [error] is not the answer to a bot command. */
        fun classify(error: ErrorMessage, lastBotCommandAt: Long?, now: Long): BotFailure? {
            val kind = when (error.code) {
                "no_bot" -> Kind.NoBot
                "not_host" -> if (lastBotCommandAt != null && now - lastBotCommandAt <= RECENT_MS) Kind.NotHost else return null
                else -> return null
            }
            return BotFailure(kind, error.message.takeIf { it.isNotBlank() })
        }
    }
}
