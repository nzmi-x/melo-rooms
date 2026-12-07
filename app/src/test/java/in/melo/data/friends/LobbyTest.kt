/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.RoomConnector
import `in`.melo.data.rooms.RoomSession
import `in`.melo.data.rooms.StateMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The knock's answer arrives on a room-less lobby socket that is open before the knock is made. */
@OptIn(ExperimentalCoroutinesApi::class)
class LobbyTest {
    private val identity = Identity("u1", "tok1", "naz")

    private class Lobbies(val events: MutableList<String>) : RoomConnector {
        val urls = mutableListOf<String>()
        val incoming = Channel<String>(Channel.UNLIMITED)
        var closed = false
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            urls += url; events += "lobby-open"
            try {
                block(object : RoomSession {
                    override suspend fun send(text: String) = Unit
                    override suspend fun receive(onText: suspend (String) -> Unit) { for (f in incoming) onText(f) }
                })
            } finally { closed = true }
        }
    }

    private class Api(val events: MutableList<String>, val outcome: KnockOutcome) : FriendsApi {
        val admitted = mutableListOf<String>()
        override suspend fun knock(roomCode: String): Result<KnockOutcome> { events += "knock"; return Result.success(outcome) }
        override suspend fun admit(roomCode: String, token: String): Result<StateMessage> { admitted += token; return Result.success(StateMessage(hostId = "h")) }
        override suspend fun friends() = error("unused")
        override suspend fun setPolicy(friendId: String, policy: FriendPolicy) = error("unused")
        override suspend fun userId() = Result.success("u1")
    }

    @Test fun theLobbyIsOpenBeforeTheKnockIsMade() = runTest {
        val events = mutableListOf<String>()
        val lobbies = Lobbies(events)
        val flow = JoinFlow(backgroundScope, Api(events, KnockOutcome.Pending), { LobbySocket(backgroundScope, "wss://h", identity, lobbies).open() })
        flow.join("R1"); runCurrent()
        assertEquals(listOf("lobby-open", "knock"), events)
        assertEquals(JoinState.Waiting("R1"), flow.state.value)
    }

    @Test fun theLobbyAddressHasNoRoomAndNoMemberIdentity() = runTest {
        val lobbies = Lobbies(mutableListOf())
        LobbySocket(backgroundScope, "wss://h/", identity, lobbies).open()
        assertEquals("wss://h/ws?user=u1&token=tok1", lobbies.urls.single())
    }

    @Test fun anAdmittedAnswerOnTheLobbyAdmitsWithItsTokenAndClosesTheLobby() = runTest {
        val events = mutableListOf<String>()
        val lobbies = Lobbies(events); val api = Api(events, KnockOutcome.Pending)
        val flow = JoinFlow(backgroundScope, api, { LobbySocket(backgroundScope, "wss://h", identity, lobbies).open() })
        flow.join("R1"); runCurrent()
        lobbies.incoming.trySend("""{"type":"knockResult","status":"pending"}"""); runCurrent()
        assertEquals(JoinState.Waiting("R1"), flow.state.value) // pending is not an answer
        lobbies.incoming.trySend("""{"type":"knockResult","status":"admitted","token":"grant-7"}"""); runCurrent()
        val s = flow.state.value as JoinState.Admitted
        assertEquals("grant-7", s.admitToken) // what the room socket presents as admit=
        assertEquals(listOf("grant-7"), api.admitted)
        assertTrue(lobbies.closed)
    }

    @Test fun aDeniedAnswerEndsTheJoin() = runTest {
        val events = mutableListOf<String>()
        val lobbies = Lobbies(events)
        val flow = JoinFlow(backgroundScope, Api(events, KnockOutcome.Pending), { LobbySocket(backgroundScope, "wss://h", identity, lobbies).open() })
        flow.join("R1"); runCurrent()
        lobbies.incoming.trySend("""{"type":"knockResult","status":"denied"}"""); runCurrent()
        assertEquals(JoinState.Denied, flow.state.value)
        assertTrue(lobbies.closed)
    }

    @Test fun anImmediateOutcomeStillClosesTheLobby() = runTest {
        val events = mutableListOf<String>()
        val lobbies = Lobbies(events)
        val flow = JoinFlow(backgroundScope, Api(events, KnockOutcome.Denied), { LobbySocket(backgroundScope, "wss://h", identity, lobbies).open() })
        flow.join("R1"); runCurrent()
        assertEquals(JoinState.Denied, flow.state.value)
        assertTrue(lobbies.closed)
    }

    @Test fun aLobbyThatCannotOpenFailsTheJoinWithoutKnocking() = runTest {
        val events = mutableListOf<String>()
        val down = RoomConnector { _, _ -> throw java.io.IOException("refused") }
        val flow = JoinFlow(backgroundScope, Api(events, KnockOutcome.Pending), { LobbySocket(backgroundScope, "wss://h", identity, down).open() })
        flow.join("R1"); runCurrent()
        assertTrue(flow.state.value is JoinState.Failed)
        assertFalse("knock" in events)
    }
}
