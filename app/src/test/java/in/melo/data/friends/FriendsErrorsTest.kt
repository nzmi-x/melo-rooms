/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import `in`.melo.data.rooms.RoomIdentity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RoomIdentityTest {
    @Test fun signedInAccountNameWinsOverASavedOne() {
        assertEquals("Naz", RoomIdentity.resolve("  Naz ", "Old name"))
    }

    @Test fun signedOutUsesTheSavedName() {
        assertEquals("Mia", RoomIdentity.resolve(null, " Mia "))
        assertEquals("Mia", RoomIdentity.resolve("", "Mia"))
    }

    @Test fun nothingAtAllMeansThePromptIsNeededNeverADeviceName() {
        assertNull(RoomIdentity.resolve(null, ""))
        assertNull(RoomIdentity.resolve("  ", null))
    }
}

class FriendsErrorsTest {
    @Test fun httpFailuresShowStatusAndTheServersReason() {
        assertEquals("HTTP 404: code expired", FriendsErrors.describe(FriendsException(404, "HTTP 404", "code expired")))
        assertEquals("HTTP 401: identity missing or not recognised", FriendsErrors.describe(FriendsException(401, "HTTP 401")))
        assertEquals("HTTP 429: too many tries, wait a minute", FriendsErrors.describe(FriendsException(429, "HTTP 429")))
        assertEquals("HTTP 502: server error", FriendsErrors.describe(FriendsException(502, "HTTP 502")))
    }

    @Test fun reasonsAreReadFromJsonOrPlainTextButNotHtml() {
        assertEquals("invite expired", FriendsErrors.reasonOf("""{"error":"bad_code","message":"invite expired"}"""))
        assertEquals("bad_code", FriendsErrors.reasonOf("""{"error":"bad_code"}"""))
        assertEquals("no such code", FriendsErrors.reasonOf("no such code\nmore"))
        assertNull(FriendsErrors.reasonOf("<html>Bad gateway</html>"))
        assertNull(FriendsErrors.reasonOf(""))
    }

    @Test fun networkFailuresSayWhichKind() {
        assertEquals("network: cannot find the server", FriendsErrors.describe(UnknownHostException("h")))
        assertEquals("network: the server did not answer in time", FriendsErrors.describe(SocketTimeoutException()))
        assertEquals("network: connection refused", FriendsErrors.describe(ConnectException()))
        // wrapped by an engine
        assertEquals("network: cannot find the server", FriendsErrors.describe(RuntimeException("x", UnknownHostException("h"))))
    }

    @Test fun clientCarriesTheServersReasonThroughToTheRepository() = runBlocking {
        val store = FriendsStore(MemoryKv()).also { it.save(Identity("u1", "tok", "naz")) }
        val transport = FriendsTransport { _, _, _, _ -> HttpReply(404, """{"message":"code expired"}""") }
        val repo = FriendsRepository(FriendsClient(store, transport, "https://h.example") { "naz" })
        assertTrue(!repo.accept("ZZZZ"))
        assertEquals("HTTP 404: code expired", repo.state.value.addError)
        repo.createInvite()
        assertEquals("HTTP 404: code expired", repo.state.value.inviteError)
        repo.refresh()
        assertEquals("HTTP 404: code expired", repo.state.value.errorDetail)
    }

    @Test fun identityIsRegisteredWithTheDisplayNameBeforeAnyFriendCall() = runBlocking {
        val calls = mutableListOf<String>()
        val transport = FriendsTransport { method, url, _, body ->
            calls += "$method ${url.substringAfter("h.example")} $body"
            if (url.endsWith("/identity")) HttpReply(200, """{"userId":"u1","deviceToken":"t","name":"Nazmi"}""")
            else HttpReply(200, """{"friends":[]}""")
        }
        val client = FriendsClient(FriendsStore(MemoryKv()), transport, "https://h.example") { "Nazmi" }
        client.friends()
        assertEquals("POST /identity {\"name\":\"Nazmi\"}", calls.first())
        assertEquals(2, calls.size)
    }

    @Test fun withoutADisplayNameNothingIsSentAndTheCauseIsClear() = runBlocking {
        val calls = mutableListOf<String>()
        val client = FriendsClient(FriendsStore(MemoryKv()), { _, _, _, _ -> calls += "x"; HttpReply(200, "{}") }, "https://h.example") { "" }
        val failure = client.friends().exceptionOrNull()!!
        assertTrue(calls.isEmpty())
        assertEquals("a display name is needed first", FriendsErrors.describe(failure))
    }
}
