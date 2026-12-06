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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomControllerTest {
    private class FakePlayer(var position: Long? = 0, var buffering: Boolean = false) : RoomPlayer {
        val seeks = mutableListOf<Long>()
        val speeds = mutableListOf<Float>()
        override fun currentPositionMs() = position
        override fun isBuffering() = buffering
        override fun seekToMs(positionMs: Long) { seeks += positionMs }
        override fun setSpeed(speed: Float) { speeds += speed }
    }

    private class Frames(private val frames: List<String>) : RoomConnector {
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            block(object : RoomSession {
                override suspend fun send(text: String) {}
                override suspend fun receive(onText: suspend (String) -> Unit) {
                    frames.forEach { onText(it) }
                    kotlinx.coroutines.awaitCancellation()
                }
            })
        }
    }

    private fun state(playing: Boolean = true) =
        """{"type":"state","queue":[{"key":"q:1","durationMs":300000,"title":"T"}],"index":0,"playing":$playing,"positionMs":10000,"at":1000,"serverTime":1000,"hostId":"h","members":[{"id":"h","name":"naz"},{"id":"m","name":"mia"}],"you":"m"}"""

    /** The room timeline is at 10 s when serverNow == 1000; offset 0, so at local 1000 + x the target is 10000 + x. */
    private fun TestScope.setup(player: FakePlayer, playing: Boolean = true, nudge: Long = 0): RoomController {
        val client = RoomClient(backgroundScope, "wss://h", "ABC", "mia", "c1", Frames(listOf(state(playing))), clock = { 0L })
        client.clockOffset.addSample(0, 10, 20) // offset 0
        val controller = RoomController(backgroundScope, client, player, clock = { 1000L }, initialNudgeMs = nudge)
        controller.start(); runCurrent()
        return controller
    }

    @Test fun farDriftSeeksToTheTarget() = runTest {
        val p = FakePlayer(position = 20_000)
        val c = setup(p)
        c.tick(1_000)
        assertEquals(listOf(10_000L), p.seeks)
        assertFalse(c.ui.value.aligned)
        assertEquals(10_000L, c.ui.value.driftMs)
    }

    @Test fun smallDriftNudgesSpeedAndAlignedResetsIt() = runTest {
        val p = FakePlayer(position = 9_900) // 100 ms behind
        val c = setup(p)
        c.tick(1_000)
        assertTrue(p.seeks.isEmpty())
        assertTrue(p.speeds.single() > 1f && p.speeds.single() <= 1.02f)
        p.position = 10_010
        c.tick(1_000)
        assertEquals(1f, p.speeds.last(), 0f)
        assertTrue(c.ui.value.aligned)
    }

    @Test fun nothingIsAppliedWhileBuffering() = runTest {
        val p = FakePlayer(position = 20_000, buffering = true)
        val c = setup(p)
        c.tick(1_000)
        assertTrue(p.seeks.isEmpty()); assertTrue(p.speeds.isEmpty())
    }

    @Test fun noSecondSeekWhileTheFirstIsInFlight() = runTest {
        val p = FakePlayer(position = 20_000)
        val c = setup(p)
        c.tick(1_000)
        c.tick(1_800) // player still reports the old position
        assertEquals(1, p.seeks.size)
        c.tick(1_000 + RoomController.SEEK_SETTLE_MS) // settled and still off: try again
        assertEquals(2, p.seeks.size)
    }

    @Test fun pausedTimelineIsNotChased() = runTest {
        val p = FakePlayer(position = 20_000)
        val c = setup(p, playing = false)
        c.tick(1_000)
        assertTrue(p.seeks.isEmpty())
        assertEquals(10_000L, c.ui.value.driftMs)
    }

    @Test fun nudgeShiftsTheTarget() = runTest {
        val p = FakePlayer(position = 10_300) // 300 ms ahead of the timeline, 0 ms off with a +300 nudge
        val c = setup(p, nudge = 300)
        c.tick(1_000)
        assertTrue(p.seeks.isEmpty() && p.speeds.isEmpty())
        assertTrue(c.ui.value.aligned)
    }

    @Test fun noPlayerOrNoClockSampleMeansNoDecisionAndNoCrash() = runTest {
        val p = FakePlayer(position = null)
        val c = setup(p)
        c.tick(1_000)
        assertNull(c.ui.value.driftMs)
        assertTrue(p.seeks.isEmpty())
    }

    @Test fun uiStateShowsHostMembersAndRole() = runTest {
        val c = setup(FakePlayer(position = 10_000))
        c.tick(1_000)
        val ui = c.ui.value
        assertEquals("naz", ui.hostName)
        assertFalse(ui.isHost)
        assertEquals(2, ui.members.size)
        assertEquals("q:1", ui.nowPlaying?.key)
        assertEquals(RoomBanner.None, ui.banner)
    }

    @Test fun disconnectedShowsABannerInsteadOfThrowing() = runTest {
        val client = RoomClient(backgroundScope, "wss://h", "ABC", "mia", "c1", RoomConnector { _, _ -> error("down") }, clock = { 0L })
        val c = RoomController(backgroundScope, client, FakePlayer())
        c.start(); runCurrent()
        c.tick(0)
        assertFalse(c.ui.value.connected)
        assertEquals(RoomBanner.Connecting, c.ui.value.banner)
    }

    @Test fun nudgeIsClampedAndReported() = runTest {
        var saved = 0L
        val client = RoomClient(backgroundScope, "wss://h", "ABC", "mia", "c1", Frames(emptyList()), clock = { 0L })
        val c = RoomController(backgroundScope, client, FakePlayer(), onNudgeChanged = { saved = it })
        c.setNudge(900)
        assertEquals(500L, saved)
        assertEquals(500L, c.ui.value.nudgeMs)
    }

    @Test fun createdRoomCodeIsParsedFromEitherKey() {
        assertEquals("ABC123", RoomEndpoint.parseCreated("""{"code":"ABC123"}"""))
        assertEquals("XYZ", RoomEndpoint.parseCreated("""{"room":"XYZ","x":1}"""))
        assertNull(RoomEndpoint.parseCreated("nope"))
        assertEquals("wss://h.example", RoomEndpoint.wsBase("https://h.example"))
    }
}
