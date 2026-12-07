/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data

import `in`.melo.data.addons.AddonCalls
import `in`.melo.data.addons.AddonTraffic
import `in`.melo.data.friends.FriendsTransport
import `in`.melo.data.friends.HttpReply
import `in`.melo.data.warm.HttpWarmApi
import `in`.melo.data.warm.WarmTrack
import `in`.melo.data.warm.Warmer
import `in`.melo.playback.LosslessUpgrade
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The background work a track change or a scroll can cause, counted the way the app counts it
 * ([AddonTraffic], fed by every add-on and origin request). A simulation: the numbers below
 * come from fakes standing in for the player and the lists, not from a device.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LookAheadLoadTest {
    @Before fun fresh() = AddonTraffic.reset()

    private fun songs(n: Int, from: Int = 0) = (from until from + n).map { WarmTrack("Song $it", "Artist", "Album", 200_000L + it) }

    /** The origin's transport as the app has it: every request is counted before it goes out. */
    private val transport = FriendsTransport { _, url, _, _ -> AddonTraffic.record(url); HttpReply(200, "{}") }
    private val origin = "https://origin.example"

    private fun TestScopeWarmer(scope: kotlinx.coroutines.CoroutineScope, gate: ScrollGate, playing: Boolean = true) =
        Warmer(scope, HttpWarmApi(transport, origin), { true }, { true }, idle = { !gate.scrolling })

    @Test fun theCounterSortsRequestsByKind() {
        listOf(
            "https://a.example/tok/all/search?q=x", "https://a.example/tok/all/stream/mono:1?quality=LOSSLESS",
            "https://a.example/tok/all/manifest.json", "https://origin.example/match", "https://origin.example/warm",
            "https://origin.example/warm/status", "https://elsewhere.example/ping",
        ).forEach(AddonTraffic::record)
        assertEquals(AddonCalls(search = 1, stream = 1, manifest = 1, match = 1, warm = 2, other = 1), AddonTraffic.calls.value)
        assertEquals(7, AddonTraffic.calls.value.total)
        AddonTraffic.reset()
        assertEquals(AddonCalls(), AddonTraffic.calls.value)
    }

    @Test fun aTenSecondScrollOfA51TrackPlaylistMakesNoCalls() = runTest {
        val gate = ScrollGate()
        val warmer = TestScopeWarmer(backgroundScope, gate)
        // A song is playing and has been warmed once; then the list is flung for ten seconds, with the player
        // reporting the same song again and again (state updates, progress, queue refreshes).
        warmer.lookAhead("playing", songs(20)); runCurrent()
        val baseline = AddonTraffic.calls.value.total
        gate.setScrolling(true)
        repeat(100) {
            warmer.lookAhead("playing", songs(20), playing = true)
            advanceTimeBy(100); runCurrent()
        }
        gate.setScrolling(false); runCurrent()
        val during = AddonTraffic.calls.value.total - baseline
        println("[load] 10 s scroll of 51 tracks: add-on/origin calls = $during (before the scroll: $baseline)")
        assertEquals(0, during)
    }

    @Test fun aTrackChangeDuringAScrollWaitsAndSendsOneLookAheadWhenItStops() = runTest {
        val gate = ScrollGate()
        val warmer = TestScopeWarmer(backgroundScope, gate)
        gate.onIdle { warmer.flush() }
        gate.setScrolling(true)
        warmer.lookAhead("a", songs(20, 1)); warmer.lookAhead("b", songs(20, 2)); warmer.lookAhead("c", songs(20, 3)); runCurrent()
        assertEquals("nothing while the list moves", 0, AddonTraffic.calls.value.warm)
        gate.setScrolling(false); runCurrent()
        assertEquals("one look-ahead, for the song that is playing now", 1, AddonTraffic.calls.value.warm)
        gate.setScrolling(true); gate.setScrolling(false); runCurrent() // more scrolling afterwards sends nothing new
        assertEquals(1, AddonTraffic.calls.value.warm)
    }

    @Test fun oneTrackChangeMakesAtMostOneLookAheadHoweverOftenItIsReported() = runTest {
        val gate = ScrollGate()
        val warmer = TestScopeWarmer(backgroundScope, gate)
        repeat(10) { warmer.lookAhead("a", songs(20, 1)); runCurrent() }
        assertEquals(1, AddonTraffic.calls.value.warm)
        warmer.lookAhead("b", songs(20, 2)); runCurrent()
        assertEquals(2, AddonTraffic.calls.value.warm) // a second change, a second one
    }

    @Test fun nothingIsWarmedWhileNothingPlaysAndItGoesWhenPlaybackStarts() = runTest {
        val gate = ScrollGate()
        val warmer = TestScopeWarmer(backgroundScope, gate)
        warmer.lookAhead("a", songs(20), playing = false); runCurrent()
        assertEquals(0, AddonTraffic.calls.value.warm)
        warmer.lookAhead("a", songs(20), playing = true); runCurrent()
        assertEquals(1, AddonTraffic.calls.value.warm)
    }

    // The upgrade search: the decision, driven through the events that can reach it.

    private fun look(
        id: String? = "t1", playingId: String? = "t1", asked: Set<String> = emptySet(), inFlight: String? = null,
        byHand: Boolean = false, playing: Boolean = true, scrolling: Boolean = false, enabled: Boolean = true, rung: Boolean = true,
    ) = LosslessUpgrade.shouldLook(byHand, enabled, playing, rung, scrolling, id, playingId, asked, emptySet(), inFlight)

    @Test fun noCopyIsSearchedForATrackThatIsNotPlaying() {
        assertFalse(look(id = "next", playingId = "t1"))
        assertFalse(look(id = null))
        assertFalse(look(byHand = true, id = "next", playingId = "t1"))
        assertFalse(look(playing = false))
    }

    @Test fun nothingIsSearchedWhileAListScrollsOrOffTheLosslessRung() {
        assertFalse(look(scrolling = true))
        assertFalse(look(rung = false))
        assertFalse(look(enabled = false))
        assertTrue(look(byHand = true, scrolling = true)) // the listener asked
    }

    @Test fun oneTrackChangeStartsAtMostOneSearchAcrossEveryEventThatCanTriggerIt() {
        val asked = mutableSetOf<String>()
        var inFlight: String? = null
        var searches = 0
        fun event(scrolling: Boolean = false) {
            if (look(asked = asked, inFlight = inFlight, scrolling = scrolling)) { searches++; inFlight = "t1"; asked += "t1" }
        }
        // transition, isPlaying toggles, settings emissions, a metered change, scroll flicker, the idle callback
        event(scrolling = true); event(); event(); event(scrolling = true); event(); event()
        assertEquals(1, searches)
        // the next track is a new play and gets its own, once
        asked.clear(); inFlight = null
        event(); event()
        assertEquals(2, searches)
    }
}
