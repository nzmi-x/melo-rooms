/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray

/** Where a counted coroutine launch came from. */
enum class LaunchSite { SWIPE, HEADER, IMAGE, OTHER }

/** What one second of counting found. */
data class PerfSecond(val rows: Int = 0, val launches: Int = 0, val bySite: List<Int> = List(LaunchSite.entries.size) { 0 })

/**
 * Row compositions and coroutine launches by our own components, for the pipeline sheet. Nothing is
 * counted unless [enabled] (set only while a capture runs), so the call sites cost one volatile read.
 * Launches made inside libraries (such as the one behind collectAsStateWithLifecycle) are not seen.
 */
object PerfCounters {
    @Volatile var enabled = false
    private val rows = AtomicInteger()
    private val launches = AtomicIntegerArray(LaunchSite.entries.size)

    fun rowComposed() { if (enabled) rows.incrementAndGet() }
    fun launched(site: LaunchSite) { if (enabled) launches.incrementAndGet(site.ordinal) }

    /** Takes the counts since the last call and starts over. */
    fun drain(): PerfSecond {
        val by = LaunchSite.entries.map { launches.getAndSet(it.ordinal, 0) }
        return PerfSecond(rows.getAndSet(0), by.sum(), by)
    }
}
