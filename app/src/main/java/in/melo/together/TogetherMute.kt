/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import android.content.Context
import androidx.core.content.edit
import `in`.melo.playback.audio.LocalOutputMute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The "Mute this phone" switch of a Together room, as pure logic: the mute belongs to one room.
 * It is remembered by that room's code, so it lasts while this phone stays in the room (a
 * reconnect or a restart that restores the membership keeps it), and it is dropped the moment
 * the phone leaves or moves to another room. It never touches the room's playback, the player
 * volume or the system volume: [Output] is [LocalOutputMute].
 */
class RoomMute(private val memory: Memory, private val output: Output) {
    /** Which room the mute was asked for; null when it is off. */
    interface Memory { var room: String? }

    interface Output {
        /** A room is open: formats the gate cannot silence are kept off the sink. */
        fun arm(armed: Boolean)
        /** Returns what the mute really became (an encoded stream refuses it). */
        fun set(muted: Boolean): Boolean
    }

    private var current: String? = null

    /** This phone is now in room [code] (null: in none). */
    @Synchronized fun roomChanged(code: String?) {
        current = code
        output.arm(code != null)
        val remembered = memory.room
        if (remembered != null && remembered != code) memory.room = null
        val want = effective(memory.room, code)
        if (!output.set(want) && want) memory.room = null
        else if (!want && memory.room != null && memory.room != code) memory.room = null
    }

    /** Drops the remembered room, so a forced-off mute (encoded stream / refused set) cannot resurrect. */
    @Synchronized fun clearMemory() { memory.room = null }

    /** Asks for the mute on or off in the current room. Returns what it is now; always off outside a room. */
    @Synchronized fun request(on: Boolean): Boolean {
        val code = current
        val now = output.set(on && code != null)
        memory.room = if (now) code else null
        return now
    }

    companion object {
        /** The mute holds only inside the room it was asked for. */
        fun effective(mutedRoom: String?, currentRoom: String?): Boolean = currentRoom != null && mutedRoom == currentRoom
    }
}

/** The app's one [RoomMute], following [Together.state]. */
object TogetherMute {
    private const val PREFS = "melo_together_mute"
    private const val KEY_ROOM = "muted_room"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var mute: RoomMute? = null

    /** The room identity as "server|code": the same code on another server is another room. */
    private fun roomKey(): String? {
        val s = Together.state.value
        return s.code?.let { "${s.server.orEmpty()}|$it" }
    }

    private fun roomKeyOf(s: Together.State): String? = s.code?.let { "${s.server.orEmpty()}|$it" }

    /** Whether this phone's output is silenced. */
    val muted: StateFlow<Boolean> get() = LocalOutputMute.muted

    /** After [Together.init], so a restored membership is seen before any "left the room". */
    fun init(context: Context) {
        if (mute != null) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val memory = object : RoomMute.Memory {
            override var room: String?
                get() = prefs.getString(KEY_ROOM, null)
                set(value) = prefs.edit { if (value == null) remove(KEY_ROOM) else putString(KEY_ROOM, value) }
        }
        val output = object : RoomMute.Output {
            override fun arm(armed: Boolean) = LocalOutputMute.arm(armed)
            override fun set(muted: Boolean) = LocalOutputMute.set(muted)
        }
        val created = RoomMute(memory, output)
        mute = created
        scope.launch { Together.state.map { roomKeyOf(it) }.distinctUntilChanged().collect(created::roomChanged) }
        scope.launch {
            LocalOutputMute.muted.collect { muted -> if (!muted) created.clearMemory() }
        }
    }

    fun set(on: Boolean): Boolean {
        val m = mute ?: return false
        m.roomChanged(roomKey()) // live read: never act on the collector's stale room
        return m.request(on)
    }
}
