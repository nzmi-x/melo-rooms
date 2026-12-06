/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEngineTest {
    private val none = Decision.None

    @Test fun thresholdsAtTheEdges() {
        assertEquals(none, SyncEngine.decision(10_039, 10_000, false))
        assertTrue(SyncEngine.decision(10_040, 10_000, false) is Decision.Rate)
        assertTrue(SyncEngine.decision(10_250, 10_000, false) is Decision.Rate)
        assertEquals(Decision.Seek(10_000), SyncEngine.decision(10_251, 10_000, false))
        assertEquals(none, SyncEngine.decision(9_961, 10_000, false))
        assertTrue(SyncEngine.decision(9_960, 10_000, false) is Decision.Rate)
        assertEquals(Decision.Seek(10_000), SyncEngine.decision(9_749, 10_000, false))
    }

    @Test fun rateNudgesTowardTargetAndClampsAtTwoPercent() {
        val behind = SyncEngine.decision(9_900, 10_000, false) as Decision.Rate
        assertTrue(behind.speed > 1f)
        val ahead = SyncEngine.decision(10_100, 10_000, false) as Decision.Rate
        assertTrue(ahead.speed < 1f)
        for (drift in listOf(40L, 100L, 250L)) {
            val up = (SyncEngine.decision(10_000 - drift, 10_000, false) as Decision.Rate).speed
            val down = (SyncEngine.decision(10_000 + drift, 10_000, false) as Decision.Rate).speed
            assertTrue(up in 1f..1.02f)
            assertTrue(down in 0.98f..1f)
        }
        assertEquals(1.02f, (SyncEngine.decision(9_750, 10_000, false) as Decision.Rate).speed, 1e-6f)
        assertEquals(0.98f, (SyncEngine.decision(10_250, 10_000, false) as Decision.Rate).speed, 1e-6f)
    }

    @Test fun neverActsWhileSeekInFlight() {
        assertEquals(none, SyncEngine.decision(10_100, 10_000, true))
        assertEquals(none, SyncEngine.decision(20_000, 10_000, true))
    }

    private val track = TrackRef("qobuz:1", durationMs = 200_000)

    @Test fun playingTargetAdvancesWithServerTime() {
        val s = RoomState(queue = listOf(track), index = 0, playing = true, positionMs = 5_000, at = 1_000)
        assertEquals(8_500, SyncEngine.targetPosition(s, 4_500))
    }

    @Test fun pausedTargetIsFrozen() {
        val s = RoomState(queue = listOf(track), index = 0, playing = false, positionMs = 5_000, at = 1_000)
        assertEquals(5_000, SyncEngine.targetPosition(s, 1_000))
        assertEquals(5_000, SyncEngine.targetPosition(s, 999_999))
    }

    @Test fun targetStaysInsideTheTrack() {
        val s = RoomState(queue = listOf(track), index = 0, playing = true, positionMs = 199_000, at = 0)
        assertEquals(200_000, SyncEngine.targetPosition(s, 50_000))
    }

    @Test fun offsetIgnoresTheWorstRttSample() {
        val c = ClockOffset()
        // True offset +1000: server = local + 1000. Symmetric 20 ms RTT samples.
        repeat(4) { i -> val t0 = i * 1000L; c.addSample(t0, t0 + 10 + 1000, t0 + 20) }
        // One sample with a huge, asymmetric RTT would skew the estimate if kept.
        c.addSample(5_000, 5_000 + 900 + 1000, 5_000 + 1_000)
        assertEquals(1000L, c.offsetMs)
    }

    @Test fun offsetIsMedianAndNullWhenEmpty() {
        val c = ClockOffset()
        assertNull(c.offsetMs)
        assertEquals(500L, c.serverNow(500)) // no samples: local clock
        c.addSample(0, 110, 20) // offset 100
        assertEquals(100L, c.offsetMs)
        assertEquals(1_100L, c.serverNow(1_000))
        for (i in 1..7) c.addSample(i * 100L, i * 100L + 10 + 300, i * 100L + 20) // offset 300; window keeps last 5
        assertEquals(300L, c.offsetMs)
        assertEquals(ClockOffset.WINDOW, c.sampleCount)
    }
}
