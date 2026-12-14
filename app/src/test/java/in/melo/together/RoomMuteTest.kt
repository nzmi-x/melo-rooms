/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import `in`.melo.playback.audio.LocalOutputMute
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Together room's "Mute this phone": scope and lifetime, with the real process-wide gate as its output. */
class RoomMuteTest {
    @After fun reset() = LocalOutputMute.resetForTest()

    private class Memory : RoomMute.Memory { override var room: String? = null }

    private val realOutput = object : RoomMute.Output {
        override fun arm(armed: Boolean) = LocalOutputMute.arm(armed)
        override fun set(muted: Boolean) = LocalOutputMute.set(muted)
    }

    @Test fun refusedOutsideARoom() {
        val mute = RoomMute(Memory(), realOutput)
        mute.roomChanged(null)
        assertFalse(mute.request(true))
        assertFalse(LocalOutputMute.muted.value)
        assertFalse(LocalOutputMute.armed.value)
    }

    @Test fun onInsideARoomAndRememberedByItsCode() {
        val memory = Memory()
        val mute = RoomMute(memory, realOutput)
        mute.roomChanged("ABCD")
        assertTrue(LocalOutputMute.armed.value)
        assertTrue(mute.request(true))
        assertTrue(LocalOutputMute.muted.value)
        assertEquals("ABCD", memory.room)
        assertFalse(mute.request(false))
        assertNull(memory.room)
    }

    @Test fun leavingClearsItAndDisarms() {
        val memory = Memory()
        val mute = RoomMute(memory, realOutput)
        mute.roomChanged("ABCD"); mute.request(true)
        mute.roomChanged(null)
        assertFalse(LocalOutputMute.muted.value)
        assertFalse(LocalOutputMute.armed.value)
        assertNull(memory.room)
    }

    @Test fun switchingRoomsClearsIt() {
        val memory = Memory()
        val mute = RoomMute(memory, realOutput)
        mute.roomChanged("ABCD"); mute.request(true)
        mute.roomChanged("WXYZ")
        assertFalse(LocalOutputMute.muted.value)
        assertTrue(LocalOutputMute.armed.value)
        assertNull(memory.room)
        // And coming back to the first room does not bring it back.
        mute.roomChanged("ABCD")
        assertFalse(LocalOutputMute.muted.value)
    }

    @Test fun aRestoredMembershipOfTheSameRoomKeepsTheMute() {
        // The process restarted; the membership was restored before the mute was told of it.
        val memory = Memory().apply { room = "ABCD" }
        RoomMute(memory, realOutput).roomChanged("ABCD")
        assertTrue(LocalOutputMute.muted.value)
        assertEquals("ABCD", memory.room)
    }

    @Test fun aMuteTheGateRefusesIsNotRemembered() {
        // An encoded stream is playing: the gate cannot silence it, so the switch stays off.
        LocalOutputMute.noteEncoded(this, true)
        val memory = Memory()
        val mute = RoomMute(memory, realOutput)
        mute.roomChanged("ABCD")
        assertFalse(mute.request(true))
        assertNull(memory.room)
    }

    @Test fun theMuteNeverTouchesAnythingButTheGate() {
        val calls = mutableListOf<String>()
        val output = object : RoomMute.Output {
            override fun arm(armed: Boolean) { calls += "arm:$armed" }
            override fun set(muted: Boolean): Boolean { calls += "set:$muted"; return muted }
        }
        val mute = RoomMute(Memory(), output)
        mute.roomChanged("R"); mute.request(true); mute.roomChanged(null)
        assertEquals(listOf("arm:true", "set:false", "set:true", "arm:false", "set:false"), calls)
    }

    @Test fun effectiveOnlyInTheRoomItWasAskedFor() {
        assertTrue(RoomMute.effective("R", "R"))
        assertFalse(RoomMute.effective("R", "S"))
        assertFalse(RoomMute.effective("R", null))
        assertFalse(RoomMute.effective(null, "R"))
    }
}
