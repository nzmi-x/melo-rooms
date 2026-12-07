/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import android.content.Context

/** What the listener keeps between launches: who they are to the server, the last room, and a nudge per room. */
class RoomPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("melo_rooms", Context.MODE_PRIVATE)

    /** The seat the server issued for [room]; presenting it again is how a reconnect or relaunch is the same member. */
    fun seat(room: String): String? = prefs.getString("seat.${room.uppercase()}", null)?.takeIf { it.isNotBlank() }
    fun setSeat(room: String, seat: String) { prefs.edit().putString("seat.${room.uppercase()}", seat).apply() }

    /** The name the listener typed in, or empty. Never the device's name. */
    var displayName: String
        get() = prefs.getString("name", null).orEmpty().trim()
        set(value) { prefs.edit().putString("name", value).apply() }

    var lastRoom: String
        get() = prefs.getString("lastRoom", null).orEmpty()
        set(value) { prefs.edit().putString("lastRoom", value).apply() }

    /** "Prefetch my playlists": songs of an opened playlist or album are made lossless on the server ahead of the tap. */
    var prefetchPlaylists: Boolean
        get() = prefs.getBoolean("prefetch", true)
        set(value) { prefs.edit().putBoolean("prefetch", value).apply() }

    fun nudgeMs(room: String): Long = prefs.getLong("nudge.${room.uppercase()}", 0L)
    fun setNudgeMs(room: String, ms: Long) { prefs.edit().putLong("nudge.${room.uppercase()}", ms).apply() }

    companion object {
        @Volatile private var instance: RoomPrefs? = null
        fun get(context: Context): RoomPrefs = instance ?: synchronized(this) { instance ?: RoomPrefs(context).also { instance = it } }
    }
}
