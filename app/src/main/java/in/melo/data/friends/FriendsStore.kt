/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import android.content.Context

/** Where the identity is kept; SharedPreferences on the device, a map in tests. */
interface KeyValueStore {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

class PrefsKeyValueStore(context: Context) : KeyValueStore {
    private val prefs = context.applicationContext.getSharedPreferences("melo_friends", Context.MODE_PRIVATE)
    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
}

data class Identity(val userId: String, val deviceToken: String, val name: String)

/** The friends identity (userId + deviceToken + display name), registered lazily by [FriendsClient]. */
class FriendsStore(private val kv: KeyValueStore) {
    var displayName: String
        get() = kv.get("name").orEmpty()
        set(value) = kv.put("name", value)

    val identity: Identity?
        get() {
            val id = kv.get("userId") ?: return null
            val token = kv.get("deviceToken") ?: return null
            return Identity(id, token, displayName)
        }

    fun save(identity: Identity) {
        kv.put("userId", identity.userId)
        kv.put("deviceToken", identity.deviceToken)
        if (identity.name.isNotBlank()) displayName = identity.name
    }

    companion object {
        @Volatile private var instance: FriendsStore? = null
        fun get(context: Context): FriendsStore =
            instance ?: synchronized(this) { instance ?: FriendsStore(PrefsKeyValueStore(context)).also { instance = it } }
    }
}
