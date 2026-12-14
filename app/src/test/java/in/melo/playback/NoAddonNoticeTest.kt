/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NoAddonNoticeTest {
    private val warnings = mutableListOf<String>()

    @Before fun capture() {
        NoAddonNotice.resetForTest()
        NoAddonNotice.warn = { warnings += it }
        NoAddonNotice.diagnostics = {}
    }

    @After fun reset() = NoAddonNotice.resetForTest()

    @Test fun withASourceNothingIsSaid() = runTest(UnconfinedTestDispatcher()) {
        val shown = mutableListOf<Unit>()
        val job = launch { NoAddonNotice.events.collect { shown += it } }
        assertTrue(NoAddonNotice.check(true, "lossless playback"))
        assertTrue(warnings.isEmpty() && shown.isEmpty())
        job.cancel()
    }

    @Test fun withoutOneTheRequestStopsLoggedEveryTimeAndShownOnce() = runTest(UnconfinedTestDispatcher()) {
        val shown = mutableListOf<Unit>()
        val job = launch { NoAddonNotice.events.collect { shown += it } }
        assertFalse(NoAddonNotice.check(false, "lossless playback"))
        assertFalse(NoAddonNotice.check(false, "lossless download"))
        assertEquals(2, warnings.size)
        assertTrue(warnings[1].startsWith("lossless download"))
        assertEquals(1, shown.size)
        job.cancel()
    }
}
