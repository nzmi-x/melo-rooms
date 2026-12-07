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
import `in`.melo.data.rooms.KtorRoomConnector
import `in`.melo.data.rooms.RoomIdentity
import `in`.melo.data.rooms.RoomEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide friends wiring: the repository and the join flow the screens share. */
object FriendsHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wired: Wired? = null

    class Wired(val api: FriendsClient, val repository: FriendsRepository, val join: JoinFlow)

    @Synchronized
    fun get(context: Context): Wired = wired ?: run {
        val app = context.applicationContext
        val api = FriendsClient(FriendsStore.get(app), displayName = { RoomIdentity.current(app).orEmpty() })
        Wired(
            api, FriendsRepository(api) { FriendsStore.get(app).identity?.let { Me(it.userId, it.name) } },
            JoinFlow(scope, api, openLobby = {
                // userId() registers the identity if there is none yet, so the store has the token after it.
                val identity = api.userId().getOrNull()?.let { FriendsStore.get(app).identity }
                    ?: error("no friends identity")
                LobbySocket(CoroutineScope(SupervisorJob() + Dispatchers.Default), RoomEndpoint.wsBase(), identity, KtorRoomConnector()).open()
            }),
        ).also { wired = it }
    }
}
