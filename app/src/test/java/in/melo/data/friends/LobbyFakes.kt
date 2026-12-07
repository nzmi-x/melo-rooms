/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import kotlinx.coroutines.awaitCancellation

/** An opener whose lobby answers with [block] (null: never answers). Records nothing. */
internal fun lobbyOf(block: suspend () -> KnockResult?): suspend (String) -> KnockLobby = {
    object : KnockLobby {
        override suspend fun answer(): KnockResult = block() ?: awaitCancellation()
        override fun close() = Unit
    }
}
