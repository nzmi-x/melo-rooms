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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BotTest {
    private fun TestScope.client(server: FakeSessionServer, id: String): RoomClient {
        val c = RoomClient(backgroundScope, "wss://h", "R", id, "id-$id", server.connector, clock = { testScheduler.currentTime })
        c.start()
        return c
    }

    @Test fun snapshotWithBotIsParsedAndAbsentOrNullMeansNoBot() {
        val withBot = RoomJson.decode("""{"type":"state","bot":{"connected":true,"following":true,"volume":40,"muted":false}}""") as StateMessage
        assertEquals(BotState(connected = true, following = true, volume = 40, muted = false), withBot.bot)
        assertNull((RoomJson.decode("""{"type":"state"}""") as StateMessage).bot)
        assertNull((RoomJson.decode("""{"type":"state","bot":null}""") as StateMessage).bot)
    }

    @Test fun botCommandsUseTheWireNames() {
        assertEquals("""{"type":"bot.start"}""", RoomJson.encode(BotStart()))
        assertEquals("""{"type":"bot.stop"}""", RoomJson.encode(BotStop))
        assertEquals("""{"type":"bot.volume","percent":35}""", RoomJson.encode(BotVolume(35)))
        assertEquals("""{"type":"bot.mute","muted":false}""", RoomJson.encode(BotMute(false)))
        assertEquals("""{"type":"bot.mute","muted":true}""", RoomJson.encode(BotMute(true)))
    }

    @Test fun clientPublishesBotStateAndClearsItWhenTheBotGoes() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime })
        val host = client(server, "host"); runCurrent()
        assertNull(host.state.value.bot)
        host.send(BotStart()); runCurrent()
        assertEquals(BotState(connected = true, following = true), host.state.value.bot)
        server.bot = null; runCurrent()
        assertNull(host.state.value.bot)
    }

    @Test fun cardShowsControlsToTheHostOnlyAndStateToEveryone() {
        val bot = BotState(connected = true, following = true, volume = 70, muted = true)
        val host = BotCardModel.of(bot, isHost = true)
        val guest = BotCardModel.of(bot, isHost = false)
        assertTrue(host.controlsVisible); assertEquals(BotCardModel.Toggle.Stop, host.toggle)
        assertFalse(guest.controlsVisible); assertNull(guest.toggle)
        // Guests still see the state.
        assertTrue(guest.present && guest.connected && guest.following && guest.muted)
        assertEquals(70, guest.volume)
        assertEquals(BotCardModel.Toggle.Start, BotCardModel.of(bot.copy(connected = false), isHost = true).toggle)
    }

    @Test fun noBotOffersStartToTheHostOnly() {
        val host = BotCardModel.of(null, isHost = true)
        val guest = BotCardModel.of(null, isHost = false)
        assertFalse(host.present); assertEquals(BotCardModel.Toggle.Start, host.toggle); assertFalse(host.controlsVisible)
        assertFalse(guest.present); assertNull(guest.toggle)
    }

    @Test fun volumeReleasesCollapseIntoTheLastOne() = runTest {
        val sent = mutableListOf<Int>()
        val c = BotVolumeCoalescer(backgroundScope, { sent += it })
        c.submit(10); advanceTimeBy(100); c.submit(55); advanceTimeBy(100); c.submit(130)
        advanceTimeBy(BotVolumeCoalescer.WINDOW_MS + 1); runCurrent()
        assertEquals(listOf(100), sent) // last wins, clamped to 0..100
        c.submit(20); advanceTimeBy(BotVolumeCoalescer.WINDOW_MS + 1); runCurrent()
        assertEquals(listOf(100, 20), sent)
    }

    @Test fun guestCommandIsRefusedAsNotHostAndIsNotTheRoomBanner() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime })
        val host = client(server, "host"); runCurrent()
        val guest = client(server, "guest"); runCurrent()
        val failures = mutableListOf<BotFailure>()
        backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { guest.botFailures.collect { failures += it } }
        guest.send(BotStart()); runCurrent()
        assertEquals(1, failures.size)
        assertEquals(BotFailure.Kind.NotHost, failures[0].kind)
        assertEquals("only the host controls playback", failures[0].serverMessage)
        assertNull(guest.state.value.lastError) // no banner for a bot refusal
        assertNotNull(host.state.value)
    }

    @Test fun noBotErrorIsMappedAndNotHostOutsideABotCommandStaysARoomError() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime })
        val host = client(server, "host"); runCurrent()
        val guest = client(server, "guest"); runCurrent()
        val failures = mutableListOf<BotFailure>()
        backgroundScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { host.botFailures.collect { failures += it } }
        host.send(BotMute(true)); runCurrent() // no bot yet
        assertEquals(listOf(BotFailure.Kind.NoBot), failures.map { it.kind })
        assertNull(host.state.value.lastError)
        // A guest skipping is refused with the same code, but it is not a bot error.
        guest.send(Skip); runCurrent()
        assertEquals("not_host", guest.state.value.lastError?.code)
    }

    @Test fun classifyIgnoresUnrelatedAndStaleErrors() {
        assertNull(BotFailure.classify(ErrorMessage("bad_frame", "x"), 0, 0))
        assertNull(BotFailure.classify(ErrorMessage("not_host", "x"), null, 0))
        assertNull(BotFailure.classify(ErrorMessage("not_host", "x"), 0, BotFailure.RECENT_MS + 1))
        assertEquals(BotFailure(BotFailure.Kind.NoBot, null), BotFailure.classify(ErrorMessage("no_bot", ""), null, 0))
    }
}
