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
import `in`.melo.data.addons.AddonStream
import `in`.melo.data.addons.ResolvedStream
import `in`.melo.data.addons.StreamFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LosslessDownloadPolicyTest {
    private fun addon(id: String, url: String, enabled: Boolean = true, downloads: Boolean = true) =
        AddonConfig(id = id, url = url, name = id, enabled = enabled, allowDownloads = downloads)

    private val first = addon("first", "https://first.example")
    private val second = addon("second", "https://second.example")
    private val origin = addon("origin", AddonPresets.ORIGIN_URL + "/")
    private val policy = LosslessDownloadPolicy()

    @Test fun theOriginIsAskedFirstEvenWhenListedLast() {
        assertEquals(listOf("origin", "first", "second"), policy.order(listOf(first, second, origin)).map { it.id })
    }

    @Test fun onlyEnabledAddonsThatAllowDownloadsAreAsked() {
        val all = listOf(origin.copy(enabled = false), first.copy(allowDownloads = false), second)
        assertEquals(listOf("second"), policy.order(all).map { it.id })
    }

    @Test fun losslessNeedsALosslessFormatWithDepthAndRateStated() {
        assertTrue(policy.isLossless(DownloadedQuality("flac", 24, 96_000)))
        assertTrue(policy.isLossless(DownloadedQuality("FLAC", 16, 44_100)))
        assertTrue(policy.isLossless(DownloadedQuality("alac", 16, 44_100)))
        assertFalse(policy.isLossless(DownloadedQuality("flac", null, 44_100)))
        assertFalse(policy.isLossless(DownloadedQuality("flac", 16, null)))
        assertFalse(policy.isLossless(DownloadedQuality("aac", 16, 44_100)))
        assertFalse(policy.isLossless(DownloadedQuality("opus", 16, 48_000)))
        assertFalse(policy.isLossless(DownloadedQuality(null, null, null)))
    }

    @Test fun aLossyFallbackIsNeverRecordedAsLossless() {
        // An add-on answering with Opus while the rung is Lossless: whatever depth it claims is not kept.
        val lossy = policy.qualityOf(StreamFormat(isLossless = false, bitDepth = 24, sampleRateHz = 48_000, kbps = 160), "opus")
        assertEquals(DownloadedQuality("opus", null, null), lossy)
        assertFalse(DownloadQualityRecord.of("a", lossy, policy).lossless)
        // Unstated is not lossless either.
        assertFalse(DownloadQualityRecord.of("a", policy.qualityOf(StreamFormat(null, null, null, null), null), policy).lossless)
        // The YouTube Music file states nothing.
        val youtube = DownloadQualityRecord.of(null, policy.qualityOf(null), policy)
        assertFalse(youtube.lossless)
        assertNull(youtube.addonId)
    }

    @Test fun aStatedLosslessAnswerIsRecordedAsLossless() {
        val stream = ResolvedStream("o", "Origin", "t1", AddonStream(url = "https://x/y.flac", codec = "FLAC", bitDepth = 24.0, sampleRate = 96.0), 200)
        assertEquals(DownloadedQuality("flac", 24, 96_000), policy.qualityOf(stream))
        val record = DownloadQualityRecord.of("o", policy.qualityOf(stream), policy)
        assertTrue(record.lossless)
        assertFalse(policy.isUpgradeable(record.quality))
        // "Lossless" in the label with nothing measured stays upgradeable.
        val claimed = ResolvedStream("o", "Origin", "t2", AddonStream(url = "https://x/z", quality = "LOSSLESS"), 200)
        assertEquals(DownloadedQuality("lossless", null, null), policy.qualityOf(claimed))
        assertFalse(DownloadQualityRecord.of("o", policy.qualityOf(claimed), policy).lossless)
    }
}

class DownloadQualityStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun recordsSurviveARestartAndRemovalsAreKept() {
        val file = File(folder.root, "q.json")
        val store = DownloadQualityStore(file)
        store.put("a", DownloadQualityRecord("o", "flac", 24, 96_000, lossless = true))
        store.put("b", DownloadQualityRecord(null))
        store.put("c", DownloadQualityRecord("o", "opus"))
        assertEquals(setOf("b", "c"), store.upgradeable())
        store.remove(listOf("c"))
        val reread = DownloadQualityStore(file)
        assertEquals(setOf("a", "b"), reread.all().keys)
        assertTrue(reread.get("a")!!.lossless)
        reread.clear()
        assertTrue(DownloadQualityStore(file).all().isEmpty())
    }

    @Test fun anUnreadableFileStartsEmpty() {
        val file = File(folder.root, "bad.json").apply { writeText("{not json") }
        assertTrue(DownloadQualityStore(file).all().isEmpty())
    }
}
