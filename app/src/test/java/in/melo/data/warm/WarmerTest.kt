/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.warm

import `in`.melo.data.Music
import `in`.melo.data.MusicKind
import `in`.melo.data.friends.HttpReply
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WarmerTest {
    private class Api(var fail: Boolean = false) : WarmApi {
        val batches = mutableListOf<List<WarmTrack>>()
        override suspend fun warm(batch: List<WarmTrack>) { if (fail) error("offline"); batches += batch }
        override suspend fun status(): WarmStatus? = null
        val sent get() = batches.flatten()
    }

    private fun songs(n: Int, from: Int = 0) = (from until from + n).map { WarmTrack("Song $it", "Artist", "Album", 200_000L + it) }
    private fun TestScope.warmer(api: Api, enabled: () -> Boolean = { true }, online: () -> Boolean = { true }) =
        Warmer(backgroundScope, api, enabled, online)

    @Test fun openingAPlaylistSendsOneBatchOfAtMostAHundred() = runTest {
        val api = Api(); val w = warmer(api)
        w.opened(songs(250)); runCurrent()
        assertEquals(1, api.batches.size)
        assertEquals(100, api.batches[0].size)
        assertEquals("Song 0", api.batches[0].first().title)
    }

    @Test fun reopeningSendsNothingNew() = runTest {
        val api = Api(); val w = warmer(api)
        w.opened(songs(30)); runCurrent()
        w.opened(songs(30)); runCurrent()
        assertEquals(1, api.batches.size)
        w.opened(songs(40)); runCurrent() // only the ten it had not sent
        assertEquals(10, api.batches.last().size)
    }

    @Test fun theNextTwentyAreSentOncePerTrackChange() = runTest {
        val api = Api(); val w = warmer(api)
        val queue = songs(60)
        w.lookAhead("a", queue.subList(1, 40)); runCurrent()
        assertEquals(20, api.sent.size)
        w.lookAhead("a", queue.subList(1, 40)); runCurrent() // the same song again: nothing
        assertEquals(20, api.sent.size)
        w.lookAhead("b", queue.subList(2, 50)); runCurrent() // the next song: only the new ones count
        assertEquals(21, api.sent.size)
    }

    @Test fun withTheToggleOffNothingIsSent() = runTest {
        val api = Api(); var on = false
        val w = warmer(api, enabled = { on })
        w.opened(songs(10)); w.lookAhead("a", songs(10)); w.sweep(songs(10)); runCurrent()
        assertTrue(api.batches.isEmpty())
        on = true
        w.sweep(songs(10)); runCurrent() // the off sweep did not use up the launch's one
        assertEquals(10, api.sent.size)
    }

    @Test fun offlineSendsNothing() = runTest {
        val api = Api(); val w = warmer(api, online = { false })
        w.opened(songs(10)); w.sweep(songs(10)); runCurrent()
        assertTrue(api.batches.isEmpty())
    }

    @Test fun theLibrarySweepIsBoundedAt500AndRunsOncePerLaunch() = runTest {
        val api = Api(); val w = warmer(api)
        w.sweep(songs(900)); runCurrent()
        assertEquals(500, api.sent.size)
        assertTrue(api.batches.all { it.size <= 100 })
        w.sweep(songs(900, from = 1000)); runCurrent()
        assertEquals(500, api.sent.size)
    }

    @Test fun aFailureIsCountedNeverThrownAndTheSongsCanBeSentLater() = runTest {
        val api = Api(fail = true); val w = warmer(api)
        w.opened(songs(5)); runCurrent()
        assertEquals(1, w.failures)
        api.fail = false
        w.opened(songs(5)); runCurrent()
        assertEquals(5, api.sent.size)
        assertEquals(1, w.failures)
    }

    @Test fun callsReturnAtOnceWithoutWaitingForTheServer() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : WarmApi {
            override suspend fun warm(batch: List<WarmTrack>) { gate.await() }
            override suspend fun status(): WarmStatus? = null
        }
        val w = Warmer(backgroundScope, slow, { true }, { true })
        w.opened(songs(5)); w.lookAhead("a", songs(5, 10)) // would hang if it waited
        runCurrent()
        gate.complete(Unit)
    }

    @Test fun blankTitlesAreNotSent() = runTest {
        val api = Api(); val w = warmer(api)
        w.opened(listOf(WarmTrack("", "A", "B", 1000), WarmTrack("Real", "A", "B", 1000))); runCurrent()
        assertEquals(listOf("Real"), api.sent.map { it.title })
    }
}

class HttpWarmApiTest {
    private fun reply(code: Int, body: String = "{}") = HttpReply(code, body)

    @Test fun postsMetadataOnlyToTheOriginWarmEndpoint() = kotlinx.coroutines.runBlocking {
        var seen: List<Any?> = emptyList()
        val api = HttpWarmApi({ method, url, headers, body -> seen = listOf(method, url, headers, body); reply(202) })
        api.warm(listOf(WarmTrack("T", "A", "Al", 123_000, isrc = "GBAAA0000001"), WarmTrack("U", "B", "", 1000)))
        assertEquals("POST", seen[0])
        assertEquals(`in`.melo.data.addons.AddonPresets.ORIGIN_URL + "/warm", seen[1])
        assertEquals(emptyMap<String, String>(), seen[2])
        val tracks = ((Json.parseToJsonElement(seen[3] as String) as JsonObject)["tracks"] as JsonArray).map { it as JsonObject }
        assertEquals(setOf("title", "artist", "album", "durationMs", "isrc"), tracks[0].keys)
        assertEquals(setOf("title", "artist", "album", "durationMs"), tracks[1].keys) // no isrc unless there is one
        assertTrue(tracks.none { it.keys.any { k -> k in setOf("key", "url", "id", "uri", "mediaId") } })
    }

    @Test fun aRefusedBatchThrows() = kotlinx.coroutines.runBlocking {
        val failure = runCatching { HttpWarmApi({ _, _, _, _ -> reply(500) }).warm(listOf(WarmTrack("T", "A", "", 1))) }.exceptionOrNull()
        assertNotNull(failure)
    }

    @Test fun statusIsReadFromWarmStatus() = kotlinx.coroutines.runBlocking {
        var url = ""
        val api = HttpWarmApi({ _, u, _, _ -> url = u; reply(200, """{"queued":3,"active":1,"done":40,"failed":2}""") })
        assertEquals(WarmStatus(3, 1, 40, 2), api.status())
        assertEquals(`in`.melo.data.addons.AddonPresets.ORIGIN_URL + "/warm/status", url)
        assertNull(HttpWarmApi({ _, _, _, _ -> reply(500) }).status())
        assertNull(HttpWarmApi({ _, _, _, _ -> error("offline") }).status())
    }
}

class WarmHostMappingTest {
    @Test fun onlyRealTracksBecomeMetadata() {
        assertEquals(WarmTrack("T", "A", "Al", 1000), WarmHost.warmTrack(Music("ytm://x", "T", "A", MusicKind.Track, album = "Al", durationMs = 1000)))
        assertNull(WarmHost.warmTrack(Music("spotify:playlist:1", "P", "me", MusicKind.Playlist)))
        assertNull(WarmHost.warmTrack(Music("local:track:1", "L", "me", MusicKind.Track)))
    }
}
