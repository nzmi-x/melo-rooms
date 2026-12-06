/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BotChannelTest {
    private val general = BotChannel("1", "General", members = 3)
    private val oda = BotChannel("2", "Oda", members = 0)
    private val locked = BotChannel("3", "Staff", members = 5, joinable = false)
    private val all = listOf(general, oda, locked)

    @Test fun contractFieldsAreParsed() {
        val m = RoomJson.decode(
            """{"type":"state","bot":{"connected":true,"following":true,"volume":50,"muted":false,"channelId":"2","channelName":"Oda",
               "channels":[{"id":"1","name":"General","members":3,"joinable":true},{"id":"3","name":"Staff","members":5,"joinable":false}]}}""",
        ) as StateMessage
        val bot = m.bot!!
        assertEquals("2", bot.channelId); assertEquals("Oda", bot.channelName)
        assertEquals(listOf(BotChannel("1", "General", 3, true), BotChannel("3", "Staff", 5, false)), bot.channels)
        // An older server without the fields still parses.
        assertEquals(emptyList<BotChannel>(), (RoomJson.decode("""{"type":"state","bot":{"connected":true}}""") as StateMessage).bot!!.channels)
    }

    @Test fun startIncludesTheChannelIdAndOmitsItWhenNonePicked() {
        assertEquals("""{"type":"bot.start","channelId":"2"}""", RoomJson.encode(BotStart("2")))
        assertEquals("""{"type":"bot.start"}""", RoomJson.encode(BotStart()))
        assertEquals("""{"type":"bot.refresh"}""", RoomJson.encode(BotRefresh))
    }

    @Test fun pickerListsOnlyJoinableChannelsAndCountsTheRest() {
        val m = BotCardModel.of(BotState(channels = all), isHost = true)
        assertTrue(m.pickerVisible)
        assertEquals(listOf("General", "Oda"), m.channels.map { it.name })
        assertEquals(1, m.hiddenChannels)
    }

    @Test fun guestHasNoPickerNoStartNoRefreshButSeesTheChannelVolumeAndMute() {
        val bot = BotState(connected = true, following = true, volume = 65, muted = true, channelId = "2", channelName = "Oda", channels = all)
        val m = BotCardModel.of(bot, isHost = false)
        assertFalse(m.pickerVisible); assertNull(m.toggle); assertFalse(m.refreshVisible); assertFalse(m.controlsVisible)
        assertEquals("Oda", m.currentChannel?.name)
        assertEquals(65, m.volume); assertTrue(m.muted)
        // Disconnected guest: still no picker, even with channels listed.
        val idle = BotCardModel.of(BotState(channels = all), isHost = false)
        assertFalse(idle.pickerVisible); assertNull(idle.toggle)
    }

    @Test fun currentChannelLineComesFromChannelNameWithTheMemberCount() {
        val bot = BotState(connected = true, channelId = "1", channelName = "General", channels = all)
        assertEquals(BotCardModel.CurrentChannel("General", 3), BotCardModel.of(bot, true).currentChannel)
        // No list entry for it: the name alone.
        assertEquals(BotCardModel.CurrentChannel("Lounge", null),
            BotCardModel.of(BotState(connected = true, channelId = "9", channelName = "Lounge"), false).currentChannel)
        assertNull(BotCardModel.of(BotState(), true).currentChannel)
        // A connected host sees the channel and Stop, not the picker.
        assertFalse(BotCardModel.of(bot, true).pickerVisible)
        assertEquals(BotCardModel.Toggle.Stop, BotCardModel.of(bot, true).toggle)
    }

    @Test fun refreshIsOfferedToTheHostWhenThereIsABot() {
        assertTrue(BotCardModel.of(BotState(), isHost = true).refreshVisible)
        assertFalse(BotCardModel.of(BotState(), isHost = false).refreshVisible)
        assertFalse(BotCardModel.of(null, isHost = true).refreshVisible)
    }

    @Test fun selectionSurvivesARefreshWhileListedAndIsDroppedWhenItVanishes() {
        val sel = BotChannelSelection()
        assertTrue(sel.select("2", all)); assertEquals("2", sel.selectedId)
        sel.reconcile(listOf(general, oda.copy(members = 4), locked)) // refreshed list, new counts
        assertEquals("2", sel.selectedId)
        assertEquals("2", sel.startChannelId())
        sel.reconcile(listOf(general)) // Oda is gone
        assertNull(sel.selectedId)
        assertNull(sel.startChannelId())
    }

    @Test fun aChannelTheBotCannotJoinCannotBePickedAndALaterRejectionKeepsTheLastPick() {
        val sel = BotChannelSelection()
        sel.select("1", all)
        assertFalse(sel.select("3", all)); assertEquals("1", sel.selectedId) // not joinable: unchanged
        assertFalse(sel.select("404", all)); assertEquals("1", sel.selectedId)
        // The model also ignores a stale pick that is no longer joinable.
        assertNull(BotCardModel.of(BotState(channels = all), true, selectedChannelId = "3").selectedChannelId)
        assertEquals("1", BotCardModel.of(BotState(channels = all), true, selectedChannelId = "1").selectedChannelId)
    }

    private fun TestScope.peer(server: FakeSessionServer, id: String): RoomClient =
        RoomClient(backgroundScope, "wss://h", "R", id, "id-$id", server.connector, clock = { testScheduler.currentTime }).also { it.start() }

    @Test fun rejectedChannelIsASnackbarWithTheServerMessageAndNotARoomError() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime }); server.botChannels = all
        val host = peer(server, "host"); runCurrent()
        host.send(BotStart()); runCurrent()
        val failures = mutableListOf<BotFailure>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.botFailures.collect { failures += it } }
        host.send(BotStart("3")); runCurrent() // Staff: not joinable
        assertEquals(listOf(BotFailure.Kind.Rejected), failures.map { it.kind })
        assertEquals("the bot cannot join that channel", failures[0].serverMessage)
        assertNull(host.state.value.lastError)
        // A good one works, with the channel in the state.
        server.bot = null; runCurrent()
        host.send(BotStart("2")); runCurrent()
        assertEquals("Oda", host.state.value.bot?.channelName)
    }

    @Test fun errorMappingCoversRejectionOnlyAfterABotCommand() {
        assertEquals(BotFailure.Kind.Rejected, BotFailure.classify(ErrorMessage("channel_rejected", "no"), 0, 10)?.kind)
        assertNull(BotFailure.classify(ErrorMessage("channel_rejected", "no"), null, 10))
        assertNull(BotFailure.classify(ErrorMessage("bad_frame", "no"), 0, 10))
        assertEquals(BotFailure.Kind.NoBot, BotFailure.classify(ErrorMessage("no_bot", ""), null, 10)?.kind)
    }

    @Test fun refreshShowsASpinnerUntilTheNextStateAndTimesOutOtherwise() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime }); server.botChannels = all
        val host = peer(server, "host"); runCurrent()
        host.send(BotStart()); runCurrent()
        host.send(BotRefresh)
        assertTrue(host.state.value.botRefreshing)
        runCurrent() // the bot re-lists and a state comes back
        assertFalse(host.state.value.botRefreshing)
        assertEquals(1, server.refreshes)
        // No answer at all: the spinner still stops.
        val quiet = FakeSessionServer({ testScheduler.currentTime })
        val h2 = peer(quiet, "h2"); runCurrent()
        h2.send(BotRefresh); runCurrent()
        assertTrue("no bot: only an error came back, no state", h2.state.value.botRefreshing)
        advanceTimeBy(RoomClient.REFRESH_TIMEOUT_MS + 1); runCurrent()
        assertFalse(h2.state.value.botRefreshing)
    }

    @Test fun onlyTheHostEverSendsRefresh() = runTest {
        val server = FakeSessionServer({ testScheduler.currentTime }); server.botChannels = all
        val clock = { testScheduler.currentTime }
        val hostClient = peer(server, "host"); runCurrent()
        val guestClient = peer(server, "guest"); runCurrent()
        val noPlayer = object : RoomMediaPlayer {
            override fun currentPositionMs(): Long? = null
            override fun isBuffering() = false
            override fun seekToMs(positionMs: Long) = Unit
            override fun setSpeed(speed: Float) = Unit
            override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) = Unit
            override fun setPlaying(playing: Boolean) = Unit
            override fun isPlaying() = false
            override fun currentMediaId(): String? = null
        }
        val resolver = RoomTrackResolver { null }
        val hostEngine = RoomPlaybackEngine(backgroundScope, hostClient, noPlayer, resolver, clock)
        val guestEngine = RoomPlaybackEngine(backgroundScope, guestClient, noPlayer, resolver, clock)
        hostClient.send(BotStart()); runCurrent()
        assertFalse(guestEngine.botRefresh()); runCurrent()
        assertEquals(0, server.refreshes)
        assertFalse(guestClient.state.value.botRefreshing)
        assertTrue(hostEngine.botRefresh()); runCurrent()
        assertEquals(1, server.refreshes)
    }
}
