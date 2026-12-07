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
    /** Who may walk into this listener's own room. */
    val roomPolicy: RoomPolicy = RoomPolicy.Ask,
    /** Friends this listener has invited to their private room (also what the server reports). */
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
                        roomPolicy = answer.room?.let { r -> RoomPolicy.fromWire(r.policy) } ?: it.roomPolicy,
                        invited = it.invited + answer.room?.invited.orEmpty(),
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

    /** Invites [friendId] to the private room; they carry an "invited" marker once the server has it. */
    suspend fun invite(friendId: String) {
        api.invite(friendId)
            .onSuccess { _state.update { it.copy(invited = it.invited + friendId, actionError = null) } }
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
    data class Waiting(val roomCode: String) : JoinState
    /** [admitToken] is the grant the room socket presents (`admit=`) to be let in. */
    data class Admitted(val roomCode: String, val snapshot: StateMessage, val admitToken: String? = null) : JoinState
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
    private val openLobby: suspend (roomCode: String) -> KnockLobby,
    private val timeoutMs: Long = 60_000,
) {
    private val _state = MutableStateFlow<JoinState>(JoinState.Idle)
    val state: StateFlow<JoinState> = _state.asStateFlow()
    private var job: Job? = null

    /** Knocks on [ownerId]'s room; [roomCode] (from the list, never shown) is what admission names when the room has one. */
    fun join(ownerId: String, roomCode: String? = null) {
        job?.cancel()
        _state.value = JoinState.Knocking
        job = scope.launch {
            try {
                _state.value = run(ownerId, roomCode ?: ownerId)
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

    private suspend fun run(ownerId: String, code: String): JoinState {
        // First the lobby, then the knock: an answer sent in between would have nobody to receive it.
        val lobby = try { openLobby(code) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return JoinState.Failed(e.message ?: "could not open the lobby")
        }
        try {
            val outcome = api.knock(ownerId).getOrElse { return JoinState.Failed(it.message) }
            return when (outcome) {
                KnockOutcome.Denied -> JoinState.Denied
                is KnockOutcome.Admitted -> admit(code, outcome.token)
                KnockOutcome.Pending -> {
                    _state.value = JoinState.Waiting(code)
                    val answer = withTimeoutOrNull(timeoutMs) { lobby.answer() } ?: return JoinState.TimedOut
                    if (answer.admitted) admit(code, answer.token) else JoinState.Denied
                }
            }
        } finally {
            lobby.close()
        }
    }

    private suspend fun admit(code: String, token: String?): JoinState {
        if (token == null) return JoinState.Failed("admitted without a token")
        return api.admit(code, token).fold({ JoinState.Admitted(code, it, token) }, { JoinState.Failed(it.message) })
    }
}
