/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.StateMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class FriendsUiState(
    val friends: List<Friend> = emptyList(),
    val loaded: Boolean = false,
    val error: Boolean = false,
    /** What went wrong, in the server's terms (status and reason, or the network problem). */
    val errorDetail: String? = null,
    /** This device's own identity, for the empty state ("you are registered as ..."). */
    val me: Me? = null,
    /** Who may walk into this listener's own room, as the server holds it; null until the first answer (no guess is shown before). */
    val roomPolicy: RoomPolicy? = null,
    /** Friends this listener has invited to their room: exactly what the server last reported. */
    val invited: Set<String> = emptySet(),
    val actionError: String? = null,
)

data class Me(val userId: String, val name: String)

/** The friends list and its actions, over any [FriendsApi]. Nothing here throws. */
class FriendsRepository(
    private val api: FriendsApi,
    /** This device's identity once it exists; it is left out of the list. */
    private val me: () -> Me? = { null },
) {
    private val _state = MutableStateFlow(FriendsUiState())
    val state: StateFlow<FriendsUiState> = _state.asStateFlow()

    suspend fun refresh() {
        api.overview()
            .onSuccess { answer ->
                // After the call: it registers the identity on first use, so `me` exists by now.
                val self = me()
                _state.update {
                    it.copy(
                        friends = FriendsPresentation.others(answer.friends, self?.userId), me = self, loaded = true, error = false, errorDetail = null,
                        // Replaced, not merged: a revoke from another device must disappear here too.
                        roomPolicy = answer.room?.let { r -> RoomPolicy.fromWire(r.policy) } ?: it.roomPolicy,
                        invited = answer.room?.invited?.toSet() ?: it.invited,
                    )
                }
            }
            .onFailure { e -> _state.update { it.copy(loaded = true, error = true, errorDetail = FriendsErrors.describe(e)) } }
    }

    /** Refreshes every [intervalMs] until cancelled: the Listen tab runs this only while it is visible (and so again on return to the foreground). */
    suspend fun poll(intervalMs: Long = POLL_MS) {
        while (true) { refresh(); kotlinx.coroutines.delay(intervalMs) }
    }

    /** Sets who may walk into this listener's own room: shown at once, put back if the server refuses. */
    suspend fun setRoomPolicy(policy: RoomPolicy) {
        val before = _state.value.roomPolicy
        _state.update { it.copy(roomPolicy = policy, actionError = null) }
        api.setRoomPolicy(policy)
            .onSuccess { refresh() } // the chip then shows what the server holds
            .onFailure { e -> _state.update { it.copy(roomPolicy = before, actionError = FriendsErrors.describe(e)) } }
    }

    /** Invites [friendId]; the marker is whatever the server then lists (this friend alone if it cannot be read back). */
    suspend fun invite(friendId: String) {
        api.invite(friendId)
            .onSuccess {
                val held = api.invites().getOrNull()
                _state.update { it.copy(invited = held?.toSet() ?: (it.invited + friendId), actionError = null) }
            }
            .onFailure { e -> _state.update { it.copy(actionError = FriendsErrors.describe(e)) } }
    }

    /** Shows the new policy at once and puts it back if the server refuses. */
    suspend fun setPolicy(friendId: String, policy: FriendPolicy) {
        val before = _state.value.friends
        _state.update { s -> s.copy(friends = s.friends.map { if (it.userId == friendId) it.copy(policy = policy.wire) else it }) }
        api.setPolicy(friendId, policy).onFailure { e ->
            _state.update { it.copy(friends = before, error = true, errorDetail = FriendsErrors.describe(e)) }
        }
    }

    companion object { const val POLL_MS = 5_000L }
}

sealed interface JoinState {
    data object Idle : JoinState
    data object Knocking : JoinState
    /** Asked the host; waiting for the answer. */
    data class Waiting(val ownerId: String) : JoinState
    /** [admitToken] is the grant the room socket presents (`admit=`) to be let in. */
    data class Admitted(val ownerId: String, val snapshot: StateMessage, val admitToken: String? = null) : JoinState
    data object Denied : JoinState
    data object TimedOut : JoinState
    data class Failed(val message: String?) : JoinState
}

/** The answer to a pending knock, as the room socket reports it. */
data class KnockResult(val admitted: Boolean, val token: String?)

/**
 * The joiner's side of a friend's room: open the lobby socket, knock, and on `pending` wait up
 * to [timeoutMs] for the host's answer on that socket. [openLobby] returns once the socket is
 * open, so the answer cannot be sent before anyone is listening.
 */
class JoinFlow(
    private val scope: CoroutineScope,
    private val api: FriendsApi,
    private val openLobby: suspend (ownerId: String) -> KnockLobby,
    private val timeoutMs: Long = 60_000,
) {
    private val _state = MutableStateFlow<JoinState>(JoinState.Idle)
    val state: StateFlow<JoinState> = _state.asStateFlow()
    private var job: Job? = null

    /** Knocks on [ownerId]'s room and, once admitted, takes the admission on the same owner: no room code is involved. */
    fun join(ownerId: String) {
        job?.cancel()
        _state.value = JoinState.Knocking
        job = scope.launch {
            try {
                _state.value = run(ownerId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = JoinState.Failed(e.message)
            }
        }
    }

    /** Stops waiting; the knock simply expires on the server. */
    fun cancel() {
        job?.cancel(); job = null
        _state.value = JoinState.Idle
    }

    fun dismiss() { if (_state.value !is JoinState.Waiting && _state.value !is JoinState.Knocking) _state.value = JoinState.Idle }

    private suspend fun run(ownerId: String): JoinState {
        // First the lobby, then the knock: an answer sent in between would have nobody to receive it.
        val lobby = try { openLobby(ownerId) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return JoinState.Failed(e.message ?: "could not open the lobby")
        }
        try {
            val outcome = api.knock(ownerId).getOrElse { return JoinState.Failed(it.message) }
            return when (outcome) {
                KnockOutcome.Denied -> JoinState.Denied
                is KnockOutcome.Admitted -> admit(ownerId, outcome.token)
                KnockOutcome.Pending -> {
                    _state.value = JoinState.Waiting(ownerId)
                    val answer = withTimeoutOrNull(timeoutMs) { lobby.answer() } ?: return JoinState.TimedOut
                    if (answer.admitted) admit(ownerId, answer.token) else JoinState.Denied
                }
            }
        } finally {
            lobby.close()
        }
    }

    private suspend fun admit(ownerId: String, token: String?): JoinState {
        if (token == null) return JoinState.Failed("admitted without a token")
        return api.admit(ownerId, token).fold({ JoinState.Admitted(ownerId, it, token) }, { JoinState.Failed(it.message) })
    }
}
