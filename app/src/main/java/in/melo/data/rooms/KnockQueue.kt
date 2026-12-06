/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

/** A friend waiting for the host's answer. */
data class PendingKnock(val userId: String, val name: String, val expiresAt: Long)

/**
 * The host's knocks: each is answerable for [ttlMs] (the server's token window), then it
 * is dropped. The newest knock from the same friend replaces the older one.
 */
class KnockQueue(private val ttlMs: Long = TTL_MS) {
    private val pending = LinkedHashMap<String, PendingKnock>()

    fun add(userId: String, name: String, now: Long) {
        pending.remove(userId)
        pending[userId] = PendingKnock(userId, name.ifBlank { userId }, now + ttlMs)
    }

    fun remove(userId: String) { pending.remove(userId) }

    /** The oldest knock still answerable at [now]. */
    fun current(now: Long): PendingKnock? {
        pending.values.removeAll { it.expiresAt <= now }
        return pending.values.firstOrNull()
    }

    fun clear() = pending.clear()

    companion object { const val TTL_MS = 60_000L }
}
