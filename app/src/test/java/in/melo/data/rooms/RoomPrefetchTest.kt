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
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomPrefetchTest {
    private val t1 = TrackRef("qobuz:1", 200_000, title = "One")
    private val t2 = TrackRef("qobuz:2", 200_000, title = "Two")
    private val t3 = TrackRef("qobuz:3", 200_000, title = "Three")

    private class Player : RoomMediaPlayer {
        val loads = mutableListOf<Pair<String, Long>>()
        private var id: String? = null
        override fun currentPositionMs(): Long? = id?.let { 0 }
        override fun isBuffering() = false
        override fun seekToMs(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) { id = track.mediaId; loads += track.mediaId to startMs }
        override fun setPlaying(playing: Boolean) = Unit
        override fun isPlaying() = true
        override fun currentMediaId() = id
    }

    /** Each resolve takes 3 s of (virtual) time and is counted per key. */
    private class SlowResolver : RoomTrackResolver {
        val calls = mutableListOf<String>()
        override suspend fun resolve(track: TrackRef): ResolvedTrack? {
            calls += track.key
            delay(3_000)
            return ResolvedTrack("addon:o:${track.key}", track.title.orEmpty(), "")
        }
    }

    private class Rig(val host: RoomClient, val engine: RoomPlaybackEngine, val player: Player, val resolver: SlowResolver)

    private fun TestScope.rig(): Rig {
        val server = FakeSessionServer({ testScheduler.currentTime })
        val clock = { testScheduler.currentTime }
        val client = RoomClient(backgroundScope, "wss://h", "R", "host", "id-host", server.connector, clock = clock)
        val player = Player()
        val resolver = SlowResolver()
        val engine = RoomPlaybackEngine(backgroundScope, client, player, resolver, clock)
        engine.start()
        return Rig(client, engine, player, resolver)
    }

    @Test fun nextEntryIsResolvedInTheBackgroundOnceTheCurrentOneIsPlaying() = runTest {
        val r = rig(); runCurrent()
        r.engine.transport(QueueAdd(listOf(t1, t2, t3))); r.engine.transport(Play(0))
        advanceTimeBy(3_100); runCurrent()
        assertEquals(listOf("addon:o:qobuz:1"), r.player.loads.map { it.first })
        advanceTimeBy(3_100); runCurrent()
        // t2 was resolved while t1 played; t3 (two ahead) was not touched.
        assertEquals(listOf("qobuz:1", "qobuz:2"), r.resolver.calls)
    }

    @Test fun prefetchHitAvoidsASecondResolveAndAdvanceHasNoGap() = runTest {
        val r = rig(); runCurrent()
        r.engine.transport(QueueAdd(listOf(t1, t2))); r.engine.transport(Play(0))
        advanceTimeBy(7_000); runCurrent() // t1 loaded and t2 warm
        val before = testScheduler.currentTime
        r.engine.transport(Skip)
        runCurrent() // no time advances: a cold resolve would need 3 s
        assertEquals(before, testScheduler.currentTime)
        assertEquals("addon:o:qobuz:2", r.player.loads.last().first)
        assertEquals(1, r.resolver.calls.count { it == "qobuz:2" })
    }

    @Test fun withoutAWarmEntryAdvanceStillResolvesNormally() = runTest {
        val r = rig(); runCurrent()
        r.engine.transport(QueueAdd(listOf(t1))); r.engine.transport(Play(0))
        advanceTimeBy(3_100); runCurrent()
        r.engine.transport(QueueAdd(listOf(t2)))
        advanceTimeBy(100); runCurrent() // the queue event starts t2's prefetch, 3 s long
        r.engine.transport(Play(1)) // arrives mid-prefetch: it joins the running resolve
        advanceTimeBy(3_100); runCurrent()
        assertEquals("addon:o:qobuz:2", r.player.loads.last().first)
        assertEquals(1, r.resolver.calls.count { it == "qobuz:2" })
    }

    @Test fun staleWarmEntryIsResolvedAgain() = runTest {
        val r = rig(); runCurrent()
        r.engine.transport(QueueAdd(listOf(t1, t2))); r.engine.transport(Play(0))
        advanceTimeBy(7_000); runCurrent()
        advanceTimeBy(RoomPlaybackEngine.WARM_TTL_MS); runCurrent()
        r.engine.transport(Skip)
        advanceTimeBy(3_100); runCurrent()
        assertEquals(2, r.resolver.calls.count { it == "qobuz:2" })
        assertEquals("addon:o:qobuz:2", r.player.loads.last().first)
    }

    @Test fun leavingMidPrefetchStopsEverything() = runTest {
        val r = rig(); runCurrent()
        r.engine.transport(QueueAdd(listOf(t1, t2))); r.engine.transport(Play(0))
        advanceTimeBy(3_500); runCurrent() // t1 loaded, t2's prefetch under way
        r.engine.leave()
        advanceTimeBy(20_000); runCurrent()
        assertEquals(listOf("addon:o:qobuz:1"), r.player.loads.map { it.first }) // nothing was loaded after leaving
    }
}
