/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomClientUrlTest {
    private fun client(connector: RoomConnector, scope: kotlinx.coroutines.CoroutineScope, userId: String? = null, token: String? = null,
                       log: (String) -> Unit = {}) =
        RoomClient(scope, "wss://h.example", "ABC", "naz", "c1", connector, userId = userId, deviceToken = token, log = log)

    private val noop = RoomConnector { _, _ -> }

    @Test fun identityAddsUserAndTokenTogether() = runTest {
        val url = client(noop, backgroundScope, "u-1", "abcdef0123").url()
        assertEquals("wss://h.example/ws?room=ABC&name=naz&client=c1&user=u-1&token=abcdef0123", url)
    }

    @Test fun noIdentityMeansNeitherUserNorToken() = runTest {
        val url = client(noop, backgroundScope).url()
        assertFalse(url.contains("user=")); assertFalse(url.contains("token="))
    }

    @Test fun neverAUserWithoutProof() = runTest {
        for ((u, t) in listOf("u-1" to null, "u-1" to "", "u-1" to "  ", null to "tok", "" to "tok")) {
            val url = client(noop, backgroundScope, u, t).url()
            assertFalse("user without token or token without user: $u/$t", url.contains("user=") || url.contains("token="))
        }
    }

    @Test fun tokenAndUserAreUrlEncoded() = runTest {
        val url = client(noop, backgroundScope, "u 1&x", "a+b/c=d&e").url()
        assertTrue(url, url.endsWith("&user=u+1%26x&token=a%2Bb%2Fc%3Dd%26e"))
    }

    @Test fun everyReconnectDialsTheSameUrlWithTheToken() = runTest {
        val urls = mutableListOf<String>()
        val connector = RoomConnector { url, _ -> urls += url; error("closed") }
        val c = client(connector, backgroundScope, "u-1", "tok-1")
        c.start(); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertTrue(urls.size >= 3)
        assertEquals(setOf(c.url()), urls.toSet())
        assertTrue(urls.all { it.contains("&user=u-1&token=tok-1") })
    }

    @Test fun theTokenNeverReachesALogEvenWhenAnErrorQuotesTheUrl() = runTest {
        val logs = mutableListOf<String>()
        val connector = RoomConnector { url, _ -> error("handshake failed for $url (bad device token)") }
        val c = client(connector, backgroundScope, "u-1", "s3cr3ttoken", log = { logs += it })
        c.start(); runCurrent()
        assertTrue(logs.isNotEmpty())
        assertTrue(logs.joinToString("\n"), logs.none { it.contains("s3cr3ttoken") })
        assertTrue(logs.any { it.contains("token=***") })
    }

    @Test fun redactCoversTokenAndKeyAnywhereInALine() {
        assertEquals("GET /ws?room=R&token=*** [x]", RoomClient.redact("GET /ws?room=R&token=abc123 [x]"))
        assertEquals("a?x=1&key=***&y=2", RoomClient.redact("a?x=1&key=zzz&y=2"))
        assertEquals("nothing to hide", RoomClient.redact("nothing to hide"))
    }
}
