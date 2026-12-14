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
import `in`.melo.data.addons.AddonPresets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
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

    private fun songs(n: Int, from: Int = 0) = (from until from + n).map { WarmTrack("Song $it", "Artist", "Album", 200_000L + it * 1000L) }
    private fun TestScope.warmer(api: Api, enabled: () -> Boolean = { true }, online: () -> Boolean = { true }) =
        Warmer(backgroundScope, api, enabled, online)

    @Test fun openingAPlaylistSendsOneBatchOfAtMostAHundred() = runTest {
        val api = Api(); val w = warmer(api)
        w.opened(songs(250)); runCurrent()
        assertEquals(1, api.batches.size)
        assertEquals(100, api.batches[0].size)
        assertEquals("Song 0", api.batches[0].first().title)
    }

    @Test fun reopeningSendsOnlyWhatWasNotSentThisLaunch() = runTest {
        val api = Api(); val w = warmer(api)
        w.opened(songs(30)); runCurrent()
        w.opened(songs(30)); runCurrent()
        assertEquals(1, api.batches.size)
        w.opened(songs(40)); runCurrent()
        assertEquals(10, api.batches.last().size)
    }

    @Test fun theSavedSongsSweepIsBoundedRunsOnceAndSplitsIntoBatchesOfAHundred() = runTest {
        val api = Api(); val w = warmer(api)
        w.sweep(songs(900)); runCurrent()
        assertEquals(Warmer.SWEEP_LIMIT, api.sent.size)
        assertEquals(5, api.batches.size)
        assertTrue(api.batches.all { it.size <= Warmer.BATCH })
        w.sweep(songs(900, from = 1000)); runCurrent()
        assertEquals(Warmer.SWEEP_LIMIT, api.sent.size)
    }

    @Test fun withTheSwitchOffNothingIsSentAndTheSweepIsNotUsedUp() = runTest {
        val api = Api(); var on = false
        val w = warmer(api, enabled = { on })
        w.opened(songs(10)); w.sweep(songs(10)); runCurrent()
        assertTrue(api.batches.isEmpty())
        on = true
        w.sweep(songs(10)); runCurrent()
        assertEquals(10, api.sent.size)
    }

    @Test fun offlineSendsNothing() = runTest {
        val api = Api(); val w = warmer(api, online = { false })
        w.opened(songs(10)); w.sweep(songs(10)); runCurrent()
        assertTrue(api.batches.isEmpty())
    }

    @Test fun aFailureIsCountedNeverThrownAndTheSongsMayBeSentLater() = runTest {
        val api = Api(fail = true); val w = warmer(api)
        w.opened(songs(5)); runCurrent()
        assertEquals(1, w.failures)
        api.fail = false
        w.opened(songs(5)); runCurrent()
        assertEquals(5, api.sent.size)
    }

    @Test fun callsReturnAtOnceWithoutWaitingForTheServer() = runTest {
        val gate = CompletableDeferred<Unit>()
        val slow = object : WarmApi {
            override suspend fun warm(batch: List<WarmTrack>) { gate.await() }
            override suspend fun status(): WarmStatus? = null
        }
        val w = Warmer(backgroundScope, slow, { true }, { true })
        w.opened(songs(5)); w.sweep(songs(5, 10)) // would hang here if either waited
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
    @Test fun postsMetadataOnlyToTheOriginWarmEndpoint() = runBlocking {
        var seen: Triple<String, String, String?>? = null
        val api = HttpWarmApi({ method, url, body -> seen = Triple(method, url, body); 202 to "" })
        api.warm(listOf(WarmTrack("T", "A", "Al", 123_000), WarmTrack("U", "B", "", 1000)))
        val (method, url, body) = checkNotNull(seen)
        assertEquals("POST", method)
        assertEquals(AddonPresets.ORIGIN_URL + "/warm", url)
        val tracks = ((Json.parseToJsonElement(checkNotNull(body)) as JsonObject)["tracks"] as JsonArray).map { it as JsonObject }
        assertEquals(2, tracks.size)
        assertTrue(tracks.all { it.keys == setOf("title", "artist", "album", "durationMs") })
    }

    @Test fun aRefusedBatchThrows() = runBlocking {
        assertNotNull(runCatching { HttpWarmApi({ _, _, _ -> 500 to "" }).warm(listOf(WarmTrack("T", "A", "", 1))) }.exceptionOrNull())
    }

    @Test fun statusIsReadFromWarmStatusAndNeverThrows() = runBlocking {
        var url = ""
        val api = HttpWarmApi({ _, u, _ -> url = u; 200 to """{"queued":3,"active":1,"done":40,"failed":2}""" })
        assertEquals(WarmStatus(3, 1, 40, 2), api.status())
        assertEquals(AddonPresets.ORIGIN_URL + "/warm/status", url)
        assertNull(HttpWarmApi({ _, _, _ -> 500 to "" }).status())
        assertNull(HttpWarmApi({ _, _, _ -> 200 to "not json" }).status())
        assertNull(HttpWarmApi({ _, _, _ -> error("offline") }).status())
    }
}

class WarmHostMappingTest {
    @Test fun onlyRealTracksBecomeMetadata() {
        assertEquals(WarmTrack("T", "A", "Al", 1000), WarmHost.warmTrack(Music("ytm://x", "T", "A", MusicKind.Track, album = "Al", durationMs = 1000)))
        assertNull(WarmHost.warmTrack(Music("spotify:playlist:1", "P", "me", MusicKind.Playlist)))
        assertNull(WarmHost.warmTrack(Music("spotify:track:1", " ", "A", MusicKind.Track)))
        assertNull(WarmHost.warmTrack(Music(`in`.melo.data.LOCAL_TRACK_PREFIX + "1", "L", "me", MusicKind.Track)))
    }
}
