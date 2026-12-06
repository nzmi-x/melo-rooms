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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RoomClockAndBotRoomTest {
    private class Ws : RoomConnector {
        val incoming = Channel<String>(Channel.UNLIMITED)
        override suspend fun connect(url: String, block: suspend (RoomSession) -> Unit) {
            block(object : RoomSession {
                override suspend fun send(text: String) = Unit // never answers a ping
                override suspend fun receive(onText: suspend (String) -> Unit) { for (f in incoming) onText(f) }
            })
        }
    }

    private val noPlayer = object : RoomPlayer {
        override fun currentPositionMs(): Long? = null
        override fun isBuffering() = false
        override fun seekToMs(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
    }

    private val emptyState = """{"type":"state","queue":[],"index":-1,"serverTime":7000,"hostId":"c1","members":[{"id":"c1","name":"naz"}],"you":"c1"}"""

    @Test fun theLineShowsAValueFromTheFirstStateWithNoPongAndNothingPlaying() = runTest {
        val ws = Ws()
        val client = RoomClient(backgroundScope, "wss://h", "R", "naz", "c1", ws, clock = { testScheduler.currentTime })
        val controller = RoomController(backgroundScope, client, noPlayer, clock = { testScheduler.currentTime })
        controller.start(); runCurrent()
        assertEquals(ClockLine.Measuring, controller.ui.value.clockLine) // before any state: measuring
        ws.incoming.trySend(emptyState); runCurrent()
        // No pong has arrived, no track plays (so there is no drift): the offset still shows, at once, without waiting a tick.
        assertEquals(0, client.clockOffset.sampleCount)
        assertEquals(ClockLine.Offset(7000), controller.ui.value.clockLine)
    }

    @Test fun driftTakesOverWhenATrackPlaysAndMeasuringNeverComesBack() {
        val seeded = RoomUiState(clockOffsetMs = 120)
        assertEquals(ClockLine.Offset(120), seeded.clockLine)
        assertEquals(ClockLine.Drift(-35), seeded.copy(driftMs = -35).clockLine)
        assertEquals(ClockLine.Measuring, RoomUiState().clockLine)
    }

    private val here = "ABC123"
    private val elsewhere = BotState(connected = false, room = "XYZ789", channels = listOf(BotChannel("1", "General", 2)))

    @Test fun botInAnotherRoomIsNamedAndTheHostCanMoveItHere() {
        val host = BotCardModel.of(elsewhere, isHost = true, currentRoom = here)
        assertEquals("XYZ789", host.elsewhereRoom)
        assertTrue(host.present && host.moveHere && host.startEnabled)
        assertEquals(BotCardModel.Toggle.Start, host.toggle)
        assertFalse(host.controlsVisible) // volume and mute are for a bot that is here
        assertNull(host.currentChannel)
        val guest = BotCardModel.of(elsewhere, isHost = false, currentRoom = here)
        assertEquals("XYZ789", guest.elsewhereRoom)
        assertNull(guest.toggle); assertFalse(guest.startEnabled); assertFalse(guest.moveHere)
    }

    @Test fun botRoomEqualToThisOneIsNotElsewhereWhateverTheCase() {
        val m = BotCardModel.of(BotState(connected = true, room = "abc123"), isHost = true, currentRoom = here)
        assertNull(m.elsewhereRoom); assertFalse(m.moveHere); assertEquals(BotCardModel.Toggle.Stop, m.toggle)
        // An older server without `room`: never "elsewhere".
        assertNull(BotCardModel.of(BotState(connected = false), isHost = true, currentRoom = here).elsewhereRoom)
    }

    @Test fun startIsEnabledOnlyForTheHostAndNotWhileTheBotIsAlreadyHere() {
        fun start(bot: BotState?, host: Boolean) = BotCardModel.of(bot, host, currentRoom = here).startEnabled
        assertTrue(start(null, true))                                   // no bot yet: the host may ask for one
        assertFalse(start(null, false))
        assertTrue(start(BotState(connected = false), true))            // idle bot: Start
        assertFalse(start(BotState(connected = true, room = here), true)) // already here: Stop instead
        assertTrue(start(elsewhere, true))                              // elsewhere: Move here
        assertFalse(start(BotState(connected = false), false))
        assertFalse(start(elsewhere, false))
    }

    @Test fun roomFieldIsParsed() {
        val m = RoomJson.decode("""{"type":"state","bot":{"connected":false,"room":"XYZ789"}}""") as StateMessage
        assertEquals("XYZ789", m.bot?.room)
    }
}
