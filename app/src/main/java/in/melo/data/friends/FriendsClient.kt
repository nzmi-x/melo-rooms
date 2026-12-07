/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.RoomEndpoint
import `in`.melo.data.rooms.StateMessage
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json

data class HttpReply(val code: Int, val body: String)

/** One HTTP call, so tests can see exactly what the client sends. */
fun interface FriendsTransport {
    suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply
}

class KtorFriendsTransport(private val http: HttpClient = HttpClient(OkHttp)) : FriendsTransport {
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
        val response = http.request(url) {
            this.method = HttpMethod.parse(method)
            headers.forEach { (k, v) -> header(k, v) }
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        return HttpReply(response.status.value, response.bodyAsText())
    }
}

/** [code] is the HTTP status, or 0 when the failure was not an HTTP answer; [reason] is the server's own words, if any. */
class FriendsException(val code: Int, message: String, val reason: String? = null, val path: String? = null) : Exception(message)

sealed interface KnockOutcome {
    data class Admitted(val token: String?) : KnockOutcome
    data object Pending : KnockOutcome
    data object Denied : KnockOutcome

    companion object {
        fun of(response: KnockResponse): KnockOutcome? = when (response.status) {
            "admitted" -> Admitted(response.token)
            "pending" -> Pending
            "denied" -> Denied
            else -> null
        }
    }
}

/** What the friends screen and the join flow need from the server. Every call returns a [Result]. */
interface FriendsApi {
    suspend fun friends(): Result<List<Friend>>
    suspend fun setPolicy(friendId: String, policy: FriendPolicy): Result<Unit>
    /** Asks to enter [ownerId]'s room (the server also takes a room code here). */
    suspend fun knock(ownerId: String): Result<KnockOutcome>
    suspend fun admit(roomCode: String, token: String): Result<StateMessage>
    /** The friends identity, registered on first use. */
    suspend fun userId(): Result<String>
    /** Who may walk into this listener's own room. */
    suspend fun setRoomPolicy(policy: RoomPolicy): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** Lets [userId] into this listener's private room. */
    suspend fun invite(userId: String): Result<Unit> = Result.failure(UnsupportedOperationException())
    /** The full friends answer, with this listener's own room settings. */
    suspend fun overview(): Result<FriendsResponse> = friends().map { FriendsResponse(it) }
}

/** Every path the friends client calls, in one table. */
object Routes {
    const val FRIENDS = "/friends"
    fun policy() = "/rooms/mine/policy"
    fun invite(ownerId: String?) = "/rooms/${ownerId?.takeIf(String::isNotBlank) ?: "mine"}/invite"
    fun knock(ownerId: String) = "/rooms/$ownerId/knock"
    fun admit(roomCode: String) = "/rooms/$roomCode/admit"
}

class FriendsClient(
    private val store: FriendsStore,
    private val transport: FriendsTransport = KtorFriendsTransport(),
    private val baseUrl: String = RoomEndpoint.HTTP_BASE,
    private val displayName: () -> String = { store.displayName },
) : FriendsApi {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val registering = Mutex()

    private fun url(path: String) = baseUrl.trimEnd('/') + path

    private suspend fun identity(): Identity = store.identity ?: registering.withLock {
        store.identity ?: run {
            val name = displayName().trim().ifEmpty { throw FriendsException(0, "a display name is needed first") }
            val reply = transport.send("POST", url("/identity"), emptyMap(), json.encodeToString(IdentityRequest.serializer(), IdentityRequest(name)))
            if (reply.code !in 200..299) throw FriendsException(reply.code, "identity: HTTP ${reply.code}", FriendsErrors.reasonOf(reply.body))
            val made = json.decodeFromString(IdentityResponse.serializer(), reply.body)
            Identity(made.userId, made.deviceToken, made.name.ifBlank { name }).also(store::save)
        }
    }

    private suspend fun <T> call(method: String, path: String, body: String?, parse: (String) -> T): Result<T> = try {
        val id = identity()
        val reply = transport.send(method, url(path), mapOf("X-Device-Token" to id.deviceToken), body)
        if (reply.code !in 200..299) throw FriendsException(reply.code, "HTTP ${reply.code}", FriendsErrors.reasonOf(reply.body), "$method $path")
        Result.success(parse(reply.body))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun <T> parseWith(serializer: KSerializer<T>): (String) -> T = { json.decodeFromString(serializer, it) }
    private fun <R> body(serializer: KSerializer<R>, value: R) = json.encodeToString(serializer, value)

    override suspend fun userId() = runCatching { identity().userId }.onFailure { if (it is CancellationException) throw it }

    override suspend fun overview() = call("GET", Routes.FRIENDS, null, parseWith(FriendsResponse.serializer()))

    override suspend fun friends() = overview().map { it.friends }

    // The routes, as the server exposes them (see [Routes]).
    override suspend fun setRoomPolicy(policy: RoomPolicy) =
        call("POST", Routes.policy(), body(RoomPolicyRequest.serializer(), RoomPolicyRequest(policy.wire)), parseWith(OkResponse.serializer())).map { }

    /** Into this listener's own room: by their own user id when it is known, else `mine`. */
    override suspend fun invite(userId: String) =
        call("POST", Routes.invite(store.identity?.userId), body(InviteRequest.serializer(), InviteRequest(userId)), parseWith(OkResponse.serializer())).map { }

    override suspend fun setPolicy(friendId: String, policy: FriendPolicy) =
        call("POST", "/friends/$friendId/policy", body(PolicyRequest.serializer(), PolicyRequest(policy.wire)), parseWith(OkResponse.serializer())).map { }

    override suspend fun knock(ownerId: String) =
        call("POST", Routes.knock(ownerId), null, parseWith(KnockResponse.serializer())).mapCatching {
            KnockOutcome.of(it) ?: throw FriendsException(0, "unknown knock status ${it.status}")
        }

    override suspend fun admit(roomCode: String, token: String) =
        call("POST", Routes.admit(roomCode), body(AdmitRequest.serializer(), AdmitRequest(token)), parseWith(StateMessage.serializer()))
}
