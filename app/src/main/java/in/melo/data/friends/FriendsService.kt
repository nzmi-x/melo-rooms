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
    val inviteCode: String? = null,
    val inviteFailed: Boolean = false,
    val inviteError: String? = null,
    val addFailed: Boolean = false,
    val addError: String? = null,
)

/** The friends list and its actions, over any [FriendsApi]. Nothing here throws. */
class FriendsRepository(private val api: FriendsApi) {
    private val _state = MutableStateFlow(FriendsUiState())
    val state: StateFlow<FriendsUiState> = _state.asStateFlow()

    suspend fun refresh() {
        api.friends()
            .onSuccess { list -> _state.update { it.copy(friends = list, loaded = true, error = false, errorDetail = null) } }
            .onFailure { e -> _state.update { it.copy(loaded = true, error = true, errorDetail = FriendsErrors.describe(e)) } }
    }

    /** Shows the new policy at once and puts it back if the server refuses. */
    suspend fun setPolicy(friendId: String, policy: FriendPolicy) {
        val before = _state.value.friends
        _state.update { s -> s.copy(friends = s.friends.map { if (it.userId == friendId) it.copy(policy = policy.wire) else it }) }
        api.setPolicy(friendId, policy).onFailure { e ->
            _state.update { it.copy(friends = before, error = true, errorDetail = FriendsErrors.describe(e)) }
        }
    }

    suspend fun remove(friendId: String) {
        api.remove(friendId)
            .onSuccess { _state.update { s -> s.copy(friends = s.friends.filterNot { it.userId == friendId }) } }
            .onFailure { e -> _state.update { it.copy(error = true, errorDetail = FriendsErrors.describe(e)) } }
    }

    suspend fun createInvite() {
        api.invite()
            .onSuccess { r -> _state.update { it.copy(inviteCode = r.code, inviteFailed = false, inviteError = null) } }
            .onFailure { e -> _state.update { it.copy(inviteFailed = true, inviteError = FriendsErrors.describe(e)) } }
    }

    /** True when the code was accepted. */
    suspend fun accept(code: String): Boolean {
        val result = api.accept(code)
        _state.update { it.copy(addFailed = result.isFailure, addError = result.exceptionOrNull()?.let(FriendsErrors::describe)) }
        if (result.isSuccess) refresh()
        return result.isSuccess
    }

    fun clearInvite() = _state.update { it.copy(inviteCode = null, inviteFailed = false, inviteError = null, addFailed = false, addError = null) }
}

sealed interface JoinState {
    data object Idle : JoinState
    data object Knocking : JoinState
    /** Asked the host; waiting for the answer. */
    data class Waiting(val roomCode: String) : JoinState
    data class Admitted(val roomCode: String, val snapshot: StateMessage) : JoinState
    data object Denied : JoinState
    data object TimedOut : JoinState
    data class Failed(val message: String?) : JoinState
}

/** The answer to a pending knock, as the room socket reports it. */
data class KnockResult(val admitted: Boolean, val token: String?)

/**
 * The joiner's side of a friend's room: knock, and on `pending` wait up to [timeoutMs] for
 * the host. [awaitResult] reports the host's answer (the room socket's knockResult).
 */
class JoinFlow(
    private val scope: CoroutineScope,
    private val api: FriendsApi,
    private val awaitResult: suspend (roomCode: String) -> KnockResult?,
    private val timeoutMs: Long = 60_000,
) {
    private val _state = MutableStateFlow<JoinState>(JoinState.Idle)
    val state: StateFlow<JoinState> = _state.asStateFlow()
    private var job: Job? = null

    fun join(roomCode: String) {
        job?.cancel()
        _state.value = JoinState.Knocking
        job = scope.launch {
            try {
                _state.value = run(roomCode)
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

    private suspend fun run(code: String): JoinState {
        val outcome = api.knock(code).getOrElse { return JoinState.Failed(it.message) }
        return when (outcome) {
            KnockOutcome.Denied -> JoinState.Denied
            is KnockOutcome.Admitted -> admit(code, outcome.token)
            KnockOutcome.Pending -> {
                _state.value = JoinState.Waiting(code)
                val answer = withTimeoutOrNull(timeoutMs) { awaitResult(code) } ?: return JoinState.TimedOut
                if (answer.admitted) admit(code, answer.token) else JoinState.Denied
            }
        }
    }

    private suspend fun admit(code: String, token: String?): JoinState {
        if (token == null) return JoinState.Failed("admitted without a token")
        return api.admit(code, token).fold({ JoinState.Admitted(code, it) }, { JoinState.Failed(it.message) })
    }
}
