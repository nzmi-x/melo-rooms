/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PerfCountersTest {
    @Test fun countsNothingUntilEnabledThenDrainsPerSecond() {
        PerfCounters.enabled = false
        PerfCounters.drain()
        PerfCounters.rowComposed(); PerfCounters.launched(LaunchSite.IMAGE)
        assertEquals(PerfSecond(), PerfCounters.drain())
        PerfCounters.enabled = true
        try {
            repeat(3) { PerfCounters.rowComposed() }
            PerfCounters.launched(LaunchSite.SWIPE); PerfCounters.launched(LaunchSite.IMAGE); PerfCounters.launched(LaunchSite.IMAGE)
            val second = PerfCounters.drain()
            assertEquals(3, second.rows)
            assertEquals(3, second.launches)
            assertEquals(listOf(1, 0, 2, 0), second.bySite)
            assertEquals(PerfSecond(), PerfCounters.drain())
        } finally { PerfCounters.enabled = false }
    }
}
