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
import `in`.melo.data.youtube.YouTubeAccount

/**
 * The name the listener goes by in rooms and with friends: their signed-in YouTube account's
 * name, else the one they typed in once. Null means a dialog must ask first. Never the device name.
 */
object RoomIdentity {
    fun resolve(accountName: String?, savedName: String?): String? =
        accountName?.trim()?.takeIf(String::isNotEmpty) ?: savedName?.trim()?.takeIf(String::isNotEmpty)

    fun current(context: Context): String? =
        resolve(YouTubeAccount.info.value?.name, RoomPrefs.get(context).displayName)

    fun needsPrompt(context: Context): Boolean = current(context) == null

    /** Remembers a typed name; false for a blank one. */
    fun save(context: Context, name: String): Boolean {
        val clean = name.trim()
        if (clean.isEmpty()) return false
        RoomPrefs.get(context).displayName = clean
        return true
    }
}
