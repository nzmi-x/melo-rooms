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
import org.junit.Assert.assertNull
import org.junit.Test

class FrameJankTest {
    private val ms = 1_000_000L

    @Test fun steadySixtyHertzCountsNoJank() {
        val meter = FrameJank()
        var t = 1_000 * ms
        var result: JankSecond? = null
        repeat(70) { result = meter.onFrame(t) ?: result; t += 16_667_000L }
        assertEquals(0, result!!.over16)
        assertEquals(0, result!!.over33)
    }

    @Test fun missedVsyncsAreCountedByDepth() {
        val meter = FrameJank()
        var t = 0L
        assertNull(meter.onFrame(1))
        t = 1 + 17 * ms; meter.onFrame(t)       // healthy
        t += 34 * ms; meter.onFrame(t)          // one missed vsync
        t += 50 * ms; meter.onFrame(t)          // three missed
        t += 920 * ms
        val second = meter.onFrame(t)!!
        assertEquals(4, second.frames)
        assertEquals(2 + 1, second.over16)
        assertEquals(1 + 1, second.over33)
        assertEquals(920, second.worstMs)
    }
}
