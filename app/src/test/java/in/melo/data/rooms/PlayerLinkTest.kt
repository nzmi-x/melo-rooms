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
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ExecutionException

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerLinkTest {
    private val a = LocalTrack("ytm://track/a", "A", "x")
    private val b = LocalTrack("ytm://track/b", "B", "x")
    private fun snap(t: LocalTrack? = a, play: Boolean = true, pos: Long = 0, queue: List<LocalTrack> = listOfNotNull(t)) = PlayerSnapshot(t, play, pos, queue)

    @Test fun pollerEmitsItemStartedOnceForAChangeAndNotForTheSameId() {
        val s = PlayerEventSource()
        // first sight adopts what is playing: its start, play state and queue
        assertEquals(listOf<LocalEvent>(LocalEvent.ItemStarted(a), LocalEvent.Playing(true), LocalEvent.QueueChanged(listOf(a), a.mediaId)), s.poll(snap(a), 0))
        assertTrue(s.poll(snap(a, pos = 1000), 1000).isEmpty())
        assertEquals(listOf<LocalEvent>(LocalEvent.ItemStarted(b)), s.poll(snap(b), 2000).filterIsInstance<LocalEvent.ItemStarted>())
        assertTrue(s.poll(snap(b, pos = 1000), 3000).none { it is LocalEvent.ItemStarted })
    }

    @Test fun playingSeekAndQueueDiffsEmitOnce() {
        val s = PlayerEventSource()
        s.poll(snap(a), 0)
        assertEquals(listOf<LocalEvent>(LocalEvent.Playing(false)), s.poll(snap(a, play = false, pos = 1000), 1000))
        assertTrue(s.poll(snap(a, play = false, pos = 1000), 2000).isEmpty())
        // paused at 1000, jumps to 60 000
        assertEquals(listOf<LocalEvent>(LocalEvent.Seeked(60_000)), s.poll(snap(a, play = false, pos = 60_000), 3000))
        assertTrue(s.poll(snap(a, play = false, pos = 60_000), 4000).isEmpty())
        // a normal one-second advance is not a seek while playing
        s.poll(snap(a, play = true, pos = 60_000), 5000)
        assertTrue(s.poll(snap(a, play = true, pos = 61_000), 6000).isEmpty())
        val two = listOf(a, b)
        assertEquals(listOf<LocalEvent>(LocalEvent.QueueChanged(two, a.mediaId)), s.poll(snap(a, pos = 62_000, queue = two), 7000))
        assertTrue(s.poll(snap(a, pos = 63_000, queue = two), 8000).isEmpty())
    }

    @Test fun listenerAndPollerOverlapEmitOnce() {
        val s = PlayerEventSource()
        s.poll(snap(a), 0)
        assertNotNull(s.fromListener(LocalEvent.ItemStarted(b), 100)) // the listener saw it first…
        assertTrue(s.poll(snap(b), 1000).none { it is LocalEvent.ItemStarted }) // …the poll adds nothing
        s.poll(snap(b, pos = 1000), 1100)
        assertNotNull(s.fromListener(LocalEvent.Playing(false), 1200))
        assertTrue(s.poll(snap(b, play = false, pos = 1200), 2000).isEmpty())
        assertNull(s.fromListener(LocalEvent.Playing(false), 2100)) // a repeated listener report
        // the poll saw a seek first, the listener's report of the same seek is dropped
        assertEquals(1, s.poll(snap(b, play = false, pos = 90_000), 3000).count { it is LocalEvent.Seeked })
        assertNull(s.fromListener(LocalEvent.Seeked(90_000), 3050))
        // and the other way round
        assertNotNull(s.fromListener(LocalEvent.Seeked(10_000), 4000))
        assertTrue(s.poll(snap(b, play = false, pos = 10_000), 5000).isEmpty())
    }

    @Test fun theFirstSnapshotIsAnnouncedByThePumpNotDropped() = runTest {
        val got = mutableListOf<LocalEvent>()
        val job = backgroundScope.launch { PlayerEventSource().pump({ snap(a, pos = 90_000) }, { testScheduler.currentTime }) { got += it } }
        runCurrent()
        assertEquals(listOf<LocalEvent>(LocalEvent.ItemStarted(a, 90_000), LocalEvent.Playing(true), LocalEvent.QueueChanged(listOf(a), a.mediaId)), got)
        got.clear()
        advanceTimeBy(1_001); runCurrent() // a second identical poll (position moved on by a second of playing)
        assertTrue(got.isEmpty())
        job.cancel()
    }

    @Test fun noCurrentItemMeansNoItemStartedFromThePump() = runTest {
        val got = mutableListOf<LocalEvent>()
        val job = backgroundScope.launch { PlayerEventSource().pump({ snap(null, play = false, queue = emptyList()) }, { testScheduler.currentTime }) { got += it } }
        runCurrent(); advanceTimeBy(3_000); runCurrent()
        assertTrue(got.none { it is LocalEvent.ItemStarted })
        job.cancel()
    }

    @Test fun theSameItemRestartedFromTheStartIsASeekNotANewItem() {
        val s = PlayerEventSource()
        s.poll(snap(a, pos = 100_000), 0)
        val out = s.poll(snap(a, pos = 0), 1000)
        assertEquals(listOf<LocalEvent>(LocalEvent.Seeked(0)), out)
    }

    @Test fun noCurrentItemMeansNoEventsAndALaterItemIsAStart() {
        val s = PlayerEventSource()
        assertTrue(s.poll(snap(null, play = false, queue = emptyList()), 0).isEmpty())
        assertTrue(s.poll(snap(null, play = false, queue = emptyList()), 1000).isEmpty())
        assertEquals(1, s.poll(snap(a, play = true), 2000).count { it is LocalEvent.ItemStarted })
    }

    @Test fun aListenerReportBeforeTheFirstPollDoesNotHideTheItem() {
        val s = PlayerEventSource()
        assertNotNull(s.fromListener(LocalEvent.Playing(true), 0)) // a first callback that is not a transition
        assertEquals(1, s.poll(snap(a), 100).count { it is LocalEvent.ItemStarted })
    }

    @Test fun listenerFirstSeesTheItemEvenWithNoBaseline() {
        assertNotNull(PlayerEventSource().fromListener(LocalEvent.ItemStarted(a), 0))
    }

    @Test fun linkIsFailedWithTheReasonWhenTheFutureThrows() = runTest {
        val linker = ControllerLinker<String>(backgroundScope, backoffMs = { 1_000 }) {
            throw ExecutionException(IllegalStateException("service not allowed to start"))
        }
        linker.ensure(); runCurrent()
        assertEquals(LinkStatus.Failed("service not allowed to start"), linker.status.value)
        assertNull(linker.controller.value)
    }

    @Test fun aNullControllerIsRetriedUntilTheSessionAppears() = runTest {
        var tries = 0
        val linker = ControllerLinker<String>(backgroundScope, backoffMs = { 1_000 }) {
            if (++tries < 3) throw IllegalStateException("no session") else "controller"
        }
        linker.ensure(); runCurrent()
        assertTrue(linker.status.value is LinkStatus.Failed)
        advanceTimeBy(2_001); runCurrent()
        assertEquals("controller", linker.controller.value)
        assertEquals(LinkStatus.Ok, linker.status.value)
        assertEquals(3, tries)
    }

    @Test fun aLostConnectionIsReportedAndReconnected() = runTest {
        var n = 0
        val linker = ControllerLinker<String>(backgroundScope, backoffMs = { 1_000 }) { "c${++n}" }
        linker.ensure(); runCurrent()
        linker.lost("playback session disconnected")
        assertEquals(LinkStatus.Failed("playback session disconnected"), linker.status.value)
        assertNull(linker.controller.value)
        runCurrent()
        assertEquals("c2", linker.controller.value)
    }

    @Test fun debugLineFormat() {
        val line = RoomDebug.line("abcdefghijk", "12345678999", false, MirrorStats(sent = 2, seen = 5, last = "Playing"))
        assertEquals("you=abcdefgh host=12345678 host?=no mirror=2/5 last=Playing", line)
        assertEquals("you=- host=- host?=yes mirror=0/0 last=-", RoomDebug.line(null, null, true, MirrorStats()))
    }
}
