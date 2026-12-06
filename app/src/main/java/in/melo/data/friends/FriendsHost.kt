/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import android.content.Context
import `in`.melo.data.rooms.KnockResultMessage
import `in`.melo.data.rooms.RoomIdentity
import `in`.melo.data.rooms.RoomClient
import `in`.melo.data.rooms.RoomEndpoint
import `in`.melo.data.rooms.RoomPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Process-wide friends wiring: the repository and the join flow the screens share. */
object FriendsHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wired: Wired? = null

    class Wired(val api: FriendsClient, val repository: FriendsRepository, val join: JoinFlow)

    @Synchronized
    fun get(context: Context): Wired = wired ?: run {
        val app = context.applicationContext
        val prefs = RoomPrefs.get(app)
        val api = FriendsClient(FriendsStore.get(app), displayName = { RoomIdentity.current(app).orEmpty() })
        Wired(
            api, FriendsRepository(api) { FriendsStore.get(app).identity?.let { Me(it.userId, it.name) } },
            JoinFlow(scope, api, awaitResult = { code ->
                // userId() registers the identity if there is none yet, so the store has the token after it.
                api.userId().getOrNull()?.let { FriendsStore.get(app).identity }
                    ?.let { awaitKnockResult(it, RoomIdentity.current(app).orEmpty(), code, prefs.clientId) }
            }),
        ).also { wired = it }
    }

    /**
     * Waits on the room socket for the host's answer to this friend's knock. The socket is
     * closed again as soon as the answer (or the caller's timeout) arrives.
     */
    suspend fun awaitKnockResult(identity: Identity, name: String, code: String, clientId: String): KnockResult? {
        val own = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = RoomClient(own, RoomEndpoint.wsBase(), code, name, clientId, userId = identity.userId, deviceToken = identity.deviceToken)
        val answer = CompletableDeferred<KnockResult>()
        own.launch(start = CoroutineStart.UNDISPATCHED) {
            val m = client.events.filterIsInstance<KnockResultMessage>().first { it.status != "pending" }
            answer.complete(KnockResult(m.status == "admitted", m.token))
        }
        client.start()
        return try { answer.await() } finally { client.stop(); own.cancel() }
    }
}
