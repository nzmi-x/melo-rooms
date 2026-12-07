/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.KnockResultMessage
import `in`.melo.data.rooms.RoomClient
import `in`.melo.data.rooms.RoomConnector
import `in`.melo.data.rooms.RoomJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.net.URLEncoder

/** The place a knock's answer arrives, open before the knock is made. */
interface KnockLobby {
    /** The host's final answer (never `pending`); throws if the lobby socket ends before one. */
    suspend fun answer(): KnockResult
    fun close()
}

/**
 * The lobby socket: `/ws?user=<uid>&token=<deviceToken>` with no room and no member identity.
 * [open] returns once the socket is up, so the server can address the `knockResult` to it the
 * moment the knock is made; it is closed as soon as the answer arrives.
 */
class LobbySocket(
    private val scope: CoroutineScope,
    private val baseUrl: String,
    private val identity: Identity,
    private val connector: RoomConnector,
    private val openTimeoutMs: Long = 10_000,
) : KnockLobby {
    private val opened = CompletableDeferred<Unit>()
    private val result = CompletableDeferred<KnockResult>()
    private var job: Job? = null

    fun url(): String {
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        return "${baseUrl.trimEnd('/')}/ws?user=${enc(identity.userId)}&token=${enc(identity.deviceToken)}"
    }

    suspend fun open(): LobbySocket {
        job = scope.launch {
            try {
                connector.connect(url()) { s ->
                    opened.complete(Unit)
                    s.receive { text ->
                        val m = RoomJson.decodeResult(text).getOrNull() as? KnockResultMessage ?: return@receive
                        if (m.status != "pending") {
                            result.complete(KnockResult(m.status == "admitted", m.token))
                            throw LobbyDone
                        }
                    }
                }
                if (!result.isCompleted) result.completeExceptionally(IllegalStateException("the lobby closed before an answer"))
            } catch (e: LobbyDone) {
                // answered; the socket closes with this
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                opened.completeExceptionally(e)
                result.completeExceptionally(e)
            }
        }
        try { withTimeout(openTimeoutMs) { opened.await() } } catch (e: Throwable) { close(); throw e }
        return this
    }

    override suspend fun answer(): KnockResult = result.await()
    override fun close() { job?.cancel(); job = null }

    private object LobbyDone : RuntimeException() { private fun readResolve(): Any = LobbyDone }
}
