/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import `in`.melo.data.addons.AddonConfig
import `in`.melo.data.addons.AddonPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LosslessDownloadPolicyTest {
    private fun addon(id: String, url: String, enabled: Boolean = true, downloads: Boolean = true) =
        AddonConfig(id = id, url = url, name = id, enabled = enabled, allowDownloads = downloads)

    private val monochrome = addon("mono", "https://bitchord-monochrome-addon.onrender.com")
    private val rezen = addon("rezen", "https://rezenonance.onrender.com")
    private val origin = addon("origin", AddonPresets.ORIGIN_URL + "/")
    private val policy = LosslessDownloadPolicy()

    @Test fun originIsAskedFirstEvenWhenListedLast() {
        val order = policy.order(listOf(monochrome, rezen, origin))
        assertEquals(listOf("origin", "mono", "rezen"), order.map { it.id })
        assertEquals("origin", policy.next(listOf(monochrome, rezen, origin), asked = emptySet())?.id)
    }

    @Test fun fallsBackToPublicAddonWhenOriginLacksTheTrack() {
        val all = listOf(origin, monochrome, rezen)
        assertEquals("mono", policy.next(all, asked = setOf("origin"))?.id)
        assertEquals("rezen", policy.next(all, asked = setOf("origin", "mono"))?.id)
        assertNull(policy.next(all, asked = setOf("origin", "mono", "rezen")))
    }

    @Test fun skipsDisabledAndDownloadBlockedAddons() {
        val all = listOf(origin.copy(enabled = false), monochrome.copy(allowDownloads = false), rezen)
        assertEquals(listOf("rezen"), policy.order(all).map { it.id })
    }

    @Test fun losslessNeedsFlacWithDepthAndRate() {
        assertTrue(policy.isLossless(DownloadedQuality("flac", 24, 96_000)))
        assertTrue(policy.isLossless(DownloadedQuality("FLAC", 16, 44_100)))
        assertFalse(policy.isLossless(DownloadedQuality("flac", null, 44_100)))
        assertFalse(policy.isLossless(DownloadedQuality("flac", 16, null)))
        assertFalse(policy.isLossless(DownloadedQuality("aac", 16, 44_100)))
        assertFalse(policy.isLossless(DownloadedQuality(null, null, null)))
    }

    @Test fun lossyResultIsFlaggedUpgradeableAndLosslessIsNot() {
        assertTrue(policy.isUpgradeable(DownloadedQuality("aac", null, null)))
        assertTrue(policy.isUpgradeable(DownloadedQuality("flac", null, null)))
        assertFalse(policy.isUpgradeable(DownloadedQuality("flac", 24, 88_200)))
    }
}
